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

/** A raw HTTP/2 server must not be able to grow client state with streams the client never opened.
  *
  * Two paths are covered: DATA on an idle stream (RFC 9113 Section 5.1) and HEADERS on a
  * peer-initiated stream while push is disabled (Section 8.4). Both are connection errors, and
  * neither leaves a response entry behind.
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

  private def readFrameBytes(channel: ReadableByteChannel): Array[Byte] = {
    val header = readFully(channel, H2Frame.HeaderSize)
    val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
    header ++ readFully(channel, length)
  }

  /** Run a raw TLS H2 server that waits for the client request, writes `writeAfterRequest`, then
    * closes. The request is drained first so the server's close does not reset unread data.
    */
  private def withRawServer(
    writeAfterRequest: SSLSocketChannel => Unit
  )(client: (Int, SSLContext, CountDownLatch) => Unit): Unit = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val serverSocket = ServerSocketChannel.open()
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort
      val sslContext = createSSLContext(keystorePath, password)
      val requestSent = new CountDownLatch(1)
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(clientSocket, sslContext, SSLSocketChannel.Http2Protocols)
          serverSsl.doHandshake()

          val preface = readFully(serverSsl, H2Frame.ConnectionPreface.length)
          assert(preface.sameElements(H2Frame.ConnectionPreface), "client preface mismatch")
          readFrameBytes(serverSsl): Unit

          val settings = H2FrameCodec.encode(H2FrameCodec.settingsFrame(Nil))
          while settings.hasRemaining do serverSsl.write(settings): Unit

          requestSent.await(5, TimeUnit.SECONDS): Unit
          var sawRequest = false
          while !sawRequest do {
            val frame = readFrameBytes(serverSsl)
            if frame(3) == H2Frame.FrameType.Headers then sawRequest = true
          }

          writeAfterRequest(serverSsl)
          serverSsl.close()
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.start()

      try client(port, sslContext, requestSent)
      finally {
        requestSent.countDown(): Unit
        serverThread.join(5000)
        serverSocket.close()
      }

      serverError.foreach(error => throw error)
    } finally Files.deleteIfExists(keystorePath): Unit
  }

  private def connectClient(port: Int, sslContext: SSLContext): SSLSocketChannel = {
    val clientSocket = SocketChannel.open(new InetSocketAddress("localhost", port))
    val clientSsl = SSLSocketChannel.client(
      clientSocket,
      sslContext,
      "localhost",
      port,
      verifyHostname = false,
      alpnProtocols = SSLSocketChannel.Http2Protocols
    )
    clientSsl.doHandshake()
    clientSsl
  }

  test("D150: DATA on an unknown stream fails the connection and leaves no buffered response") {
    withRawServer { serverSsl =>
      val frame = H2FrameCodec.encode(
        H2FrameCodec.dataFrame(99, "phantom".getBytes("UTF-8"), endStream = true)
      )
      while frame.hasRemaining do serverSsl.write(frame): Unit
    } { (port, sslContext, requestSent) =>
      val clientSsl = connectClient(port, sslContext)
      try {
        val connection = H2ClientConnection.connect(clientSsl).assertSuccess
        val streamId = connection.sendRequest("GET", "/", "localhost").assertSuccess
        requestSent.countDown(): Unit

        connection.receiveResponse(streamId, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
            assert(message.contains("99"), message)
          case other =>
            fail(s"expected a PROTOCOL_ERROR for DATA on the unknown stream, got: $other")
        }

        // If the phantom body had been buffered, receiveResponse would return it from
        // completedResponses instead of reading the (now closed) socket.
        connection.receiveResponse(99, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(_) => ()
          case Result.Success(response) => fail(s"phantom response reached completedResponses: $response")
        }
      } finally clientSsl.close()
    }
  }

  test("D151: HEADERS on a peer-initiated stream fails the connection and leaves no buffered response") {
    withRawServer { serverSsl =>
      val status200 = Array(0x88.toByte) // HPACK static-table index 8: :status: 200
      val headers = H2FrameCodec.encode(
        H2FrameCodec.headersFrame(2, status200, endStream = false, endHeaders = true)
      )
      val data = H2FrameCodec.encode(
        H2FrameCodec.dataFrame(2, "phantom".getBytes("UTF-8"), endStream = true)
      )
      while headers.hasRemaining do serverSsl.write(headers): Unit
      while data.hasRemaining do serverSsl.write(data): Unit
    } { (port, sslContext, requestSent) =>
      val clientSsl = connectClient(port, sslContext)
      try {
        val connection = H2ClientConnection.connect(clientSsl).assertSuccess
        val streamId = connection.sendRequest("GET", "/", "localhost").assertSuccess
        requestSent.countDown(): Unit

        connection.receiveResponse(streamId, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
            assert(message.contains("peer-initiated stream 2"), message)
          case other =>
            fail(s"expected a PROTOCOL_ERROR for HEADERS on a peer-initiated stream, got: $other")
        }

        connection.receiveResponse(2, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(_) => ()
          case Result.Success(response) => fail(s"peer-initiated response reached completedResponses: $response")
        }
      } finally clientSsl.close()
    }
  }
}
