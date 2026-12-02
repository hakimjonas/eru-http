package net.ghoula.eru.http.h2

import munit.FunSuite

import java.io.EOFException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, ServerSocketChannel, SocketChannel}
import java.nio.file.Files
import java.security.{KeyStore, SecureRandom}
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.{KeyManagerFactory, SSLContext, TrustManagerFactory}

import net.ghoula.eru.*
import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.{SSLSocketChannel, TestKeystores}

/** A raw HTTP/2 server must not be able to grow client state with DATA on streams the client never
  * opened.
  *
  * RFC 9113 Section 5.1: a DATA frame on an idle stream is a connection error of type
  * PROTOCOL_ERROR. The client rejects the frame before it buffers the body, and no response entry
  * is left for the phantom stream.
  */
class H2PhantomDataSpec extends FunSuite {

  given EruRuntime = EruRuntime.shared

  private def createSSLContext(keystorePath: java.nio.file.Path, password: String): SSLContext = {
    val keyStore = KeyStore.getInstance("PKCS12")
    val fis = Files.newInputStream(keystorePath)
    try keyStore.load(fis, password.toCharArray)
    finally fis.close()

    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    kmf.init(keyStore, password.toCharArray)
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
    tmf.init(keyStore)

    val ctx = SSLContext.getInstance("TLSv1.3")
    ctx.init(kmf.getKeyManagers, tmf.getTrustManagers, SecureRandom.getInstanceStrong)
    ctx
  }

  private def readFully(channel: ReadableByteChannel, n: Int): Array[Byte] = {
    val buffer = ByteBuffer.allocate(n)
    while buffer.hasRemaining do {
      val read = channel.read(buffer)
      if read < 0 then throw new EOFException(s"EOF after ${buffer.position()} of $n bytes")
    }
    buffer.array()
  }

  test("D150: DATA on an unknown stream fails the connection and leaves no buffered response") {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val serverSocket = ServerSocketChannel.open()
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort
      val sslContext = createSSLContext(keystorePath, password)

      val responseRead = new CountDownLatch(1)
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(clientSocket, sslContext, SSLSocketChannel.Http2Protocols)
          serverSsl.doHandshake()

          // Consume the client preface and its SETTINGS frame.
          val preface = readFully(serverSsl, H2Frame.ConnectionPreface.length)
          assert(preface.sameElements(H2Frame.ConnectionPreface), "client preface mismatch")
          val header = readFully(serverSsl, H2Frame.HeaderSize)
          val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
          readFully(serverSsl, length): Unit

          // Server SETTINGS, then a bare DATA+END_STREAM on stream 99. Stream 99 is odd, so the
          // client treats it as locally initiated and never opened it.
          val settings = H2FrameCodec.encode(H2FrameCodec.settingsFrame(Nil))
          val phantom = H2FrameCodec.encode(
            H2FrameCodec.dataFrame(99, "phantom".getBytes("UTF-8"), endStream = true)
          )
          val out = ByteBuffer.allocate(settings.remaining + phantom.remaining)
          out.put(settings)
          out.put(phantom)
          out.flip()
          while out.hasRemaining do serverSsl.write(out): Unit

          responseRead.await(5, TimeUnit.SECONDS): Unit
          serverSsl.close()
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.start()

      val clientSocket = SocketChannel.open(new InetSocketAddress("localhost", port))
      val clientSsl = SSLSocketChannel.client(
        clientSocket,
        sslContext,
        "localhost",
        port,
        verifyHostname = false,
        alpnProtocols = SSLSocketChannel.Http2Protocols
      )
      try {
        clientSsl.doHandshake()
        val connection = H2ClientConnection.connect(clientSsl).assertSuccess
        val streamId = connection.sendRequest("GET", "/", "localhost").assertSuccess

        connection.receiveResponse(streamId, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
            assert(message.contains("99"), message)
          case other =>
            fail(s"expected a PROTOCOL_ERROR for DATA on the unknown stream, got: $other")
        }

        // If the phantom body had been buffered, receiveResponse would return it from
        // completedResponses instead of reading the (now closed) socket.
        responseRead.countDown(): Unit
        connection.receiveResponse(99, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(_) => ()
          case Result.Success(response) => fail(s"phantom response reached completedResponses: $response")
        }
      } finally {
        responseRead.countDown(): Unit
        clientSsl.close()
        serverThread.join(5000)
        serverSocket.close()
      }

      serverError.foreach(error => throw error)
    } finally Files.deleteIfExists(keystorePath): Unit
  }
}
