package net.ghoula.eru.http.h2

import java.io.EOFException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, ServerSocketChannel, SocketChannel}
import java.nio.file.Files
import java.security.{KeyStore, SecureRandom}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import javax.net.ssl.{KeyManagerFactory, SSLContext, TrustManagerFactory}

import net.ghoula.eru.http.{SSLSocketChannel, TestKeystores}

/** A raw HTTP/2 server over TLS for client adversarial tests.
  *
  * The server accepts one connection, negotiates ALPN h2, consumes the client preface and SETTINGS,
  * sends its own SETTINGS, waits for the client's request, then runs the test's script with a
  * [[RawH2Server.Wire]]. The script sends frames in whatever order the case needs. The server stays
  * open until the client calls [[RawH2Server.Handle.close]], so the client can finish reading and
  * writing (ACKs, WINDOW_UPDATE) without racing a close.
  *
  * The client body receives a [[RawH2Server.Handle]] with the port, SSL context, and the signal
  * that releases the server to run the script.
  */
object RawH2Server {

  /** Frame-sending surface available to a script. */
  trait Wire {
    def send(frame: H2ParsedFrame): Unit
    def send(raw: Array[Byte]): Unit
    def settings(entries: List[SettingsEntry] = Nil): Unit
    def headers(
      streamId: Int,
      headerBlock: Array[Byte],
      endStream: Boolean = false,
      endHeaders: Boolean = true
    ): Unit
    def data(streamId: Int, bytes: Array[Byte], endStream: Boolean = false): Unit
    def rst(streamId: Int, error: H2ErrorCode): Unit
    def pushPromise(streamId: Int, promisedStreamId: Int, headerBlock: Array[Byte]): Unit
    def goAway(lastStreamId: Int, error: H2ErrorCode, debug: String = ""): Unit
    def continuation(streamId: Int, headerBlock: Array[Byte], endHeaders: Boolean = true): Unit
    def windowUpdate(streamId: Int, increment: Int): Unit
  }

  /** A live server handle. */
  final class Handle private[RawH2Server] (
    val port: Int,
    val sslContext: SSLContext,
    private[RawH2Server] val closeRequested: CountDownLatch
  ) {
    private val observed = scala.collection.mutable.ListBuffer.empty[H2ParsedFrame]

    private[RawH2Server] def recordFrame(frame: H2ParsedFrame): Unit = observed.synchronized {
      observed += frame
      observed.notifyAll()
    }

    /** Client frames read after the request HEADERS by the interactive observer. */
    def observedFrames: List[H2ParsedFrame] = observed.synchronized(observed.toList)

    /** Wait until the observed client frames satisfy `condition`, or the timeout expires. */
    def awaitObserved(timeoutMillis: Long)(condition: List[H2ParsedFrame] => Boolean): List[H2ParsedFrame] = {
      val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
      observed.synchronized {
        var snapshot = observed.toList
        while !condition(snapshot) && System.nanoTime() < deadline do {
          val remaining = (deadline - System.nanoTime()) / 1_000_000L
          if remaining > 0 then observed.wait(math.max(1L, remaining))
          snapshot = observed.toList
        }
        snapshot
      }
    }

    /** Ask the server to close the TLS connection. */
    def close(): Unit = closeRequested.countDown()
  }

  /** Open a TLS client channel to this server with ALPN h2. */
  def openClient(handle: Handle): SSLSocketChannel = {
    val socket = SocketChannel.open(new InetSocketAddress("localhost", handle.port))
    val channel = SSLSocketChannel.client(
      socket,
      handle.sslContext,
      "localhost",
      handle.port,
      verifyHostname = false,
      alpnProtocols = SSLSocketChannel.Http2Protocols
    )
    channel.doHandshake()
    channel
  }

  /** Start the server, run `script` once the client's request is read, and hand the client a
    * handle. The connection is closed after the client body returns (or when the body calls
    * `close`).
    */
  def withServer[A](script: Wire => Unit)(client: Handle => A): A =
    withServerObservingRequest((wire, _) => script(wire))(client)

  /** Like [[withServer]], but after the first request HEADERS a background observer records every
    * client frame on the [[Handle]] and can optionally replenish request flow-control windows while
    * `script` drives the response. The script receives the handle so it can gate on observed client
    * frames.
    */
  def withInteractiveServer[A](
    autoReplenishRequestData: Boolean = false,
    initialServerSettings: List[SettingsEntry] = Nil
  )(
    script: (Wire, Handle) => Unit
  )(client: Handle => A): A = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val serverSocket = ServerSocketChannel.open()

    try {
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort
      val sslContext = createSSLContext(keystorePath, password)
      val handle = new Handle(port, sslContext, new CountDownLatch(1))
      @volatile var serverError: Option[Throwable] = None
      @volatile var observing = true

      val serverThread = new Thread(() => {
        var readerThread: Option[Thread] = None
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(clientSocket, sslContext, SSLSocketChannel.Http2Protocols)
          serverSsl.doHandshake()
          serverSsl.readTimeoutMillis = 5000

          val preface = readFully(serverSsl, H2Frame.ConnectionPreface.length)
          if !preface.sameElements(H2Frame.ConnectionPreface) then
            throw new IllegalStateException("client H2 preface mismatch")
          readFrameBytes(serverSsl): Unit

          val wire = new WireImpl(serverSsl)
          wire.settings(initialServerSettings)

          var sawRequest = false
          while !sawRequest do {
            val frame = readFrameBytes(serverSsl)
            if frame(3) == H2Frame.FrameType.Headers then sawRequest = true
          }

          // The observer blocks on reads without a socket timeout; closing the client channel
          // ends it with EOF/reset when the test exits.
          serverSsl.readTimeoutMillis = 0
          val observer = new Thread(() => {
            try {
              while observing do {
                val bytes = readFrameBytes(serverSsl)
                val parsed = H2FrameCodec.parseFrame(ByteBuffer.wrap(bytes)).unsafeRunSync()
                handle.recordFrame(parsed)
                parsed match {
                  case data: DataFrame if autoReplenishRequestData && data.data.nonEmpty =>
                    wire.windowUpdate(0, data.data.length)
                    if !data.isEndStream then wire.windowUpdate(data.streamId, data.data.length)
                  case _ => ()
                }
              }
            } catch {
              case _: EOFException => ()
              case _: java.io.IOException => ()
              case _: Throwable => ()
            }
          })
          observer.setDaemon(true)
          observer.start()
          readerThread = Some(observer)

          script(wire, handle)
          handle.closeRequested.await(10, TimeUnit.SECONDS): Unit
          observing = false
          serverSsl.close()
          readerThread.foreach(_.join(2000))
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.setDaemon(true)
      serverThread.start()

      val result =
        try client(handle)
        finally {
          handle.close()
          serverThread.join(10000)
          serverSocket.close()
        }

      serverError.foreach(error => throw error)
      result
    } finally Files.deleteIfExists(keystorePath): Unit
  }

  /** Like [[withInteractiveServer]], but accepts `connectionCount` sequential connections and
    * passes each connection index to `script`. A connection is closed and the next one is accepted
    * after the client closes the previous connection (observed by the frame observer). This covers
    * scoped cleanup tests that assert a later request opens a fresh connection after the previous
    * connection was removed.
    */
  def withSequentialInteractiveServer[A](connectionCount: Int)(
    script: (Int, Wire, Handle) => Unit
  )(client: Handle => A): A = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val serverSocket = ServerSocketChannel.open()

    try {
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort
      val sslContext = createSSLContext(keystorePath, password)
      val handle = new Handle(port, sslContext, new CountDownLatch(1))
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          var index = 0
          while index < connectionCount do {
            val clientSocket = serverSocket.accept()
            val serverSsl = SSLSocketChannel.server(clientSocket, sslContext, SSLSocketChannel.Http2Protocols)
            serverSsl.doHandshake()
            serverSsl.readTimeoutMillis = 5000

            val preface = readFully(serverSsl, H2Frame.ConnectionPreface.length)
            if !preface.sameElements(H2Frame.ConnectionPreface) then
              throw new IllegalStateException("client H2 preface mismatch")
            readFrameBytes(serverSsl): Unit

            val wire = new WireImpl(serverSsl)
            wire.settings()

            var sawRequest = false
            while !sawRequest do {
              val frame = readFrameBytes(serverSsl)
              if frame(3) == H2Frame.FrameType.Headers then sawRequest = true
            }

            serverSsl.readTimeoutMillis = 0
            val observing = new java.util.concurrent.atomic.AtomicBoolean(true)
            val observer = new Thread(() => {
              try {
                while observing.get() do {
                  val bytes = readFrameBytes(serverSsl)
                  val parsed = H2FrameCodec.parseFrame(ByteBuffer.wrap(bytes)).unsafeRunSync()
                  handle.recordFrame(parsed)
                }
              } catch {
                case _: EOFException => ()
                case _: java.io.IOException => ()
                case _: Throwable => ()
              }
            })
            observer.setDaemon(true)
            observer.start()

            script(index, wire, handle)

            val deadline = System.nanoTime() + 10_000_000_000L
            while observer.isAlive && handle.closeRequested.getCount > 0 && System.nanoTime() < deadline do {
              observer.join(20)
            }
            observing.set(false)
            serverSsl.close()
            observer.join(2000)
            index += 1
          }
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.setDaemon(true)
      serverThread.start()

      val result =
        try client(handle)
        finally {
          handle.close()
          serverThread.join(10000)
          serverSocket.close()
        }

      serverError.foreach(error => throw error)
      result
    } finally Files.deleteIfExists(keystorePath): Unit
  }

  /** Like [[withServer]], but `script` also receives the raw client frames read before and
    * including the first request HEADERS frame (for example the SETTINGS ACK and the HEADERS
    * bytes). Each element is one complete frame: the 9-byte header plus its payload.
    */
  def withServerObservingRequest[A](
    script: (Wire, List[Array[Byte]]) => Unit
  )(client: Handle => A): A = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val serverSocket = ServerSocketChannel.open()

    try {
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort
      val sslContext = createSSLContext(keystorePath, password)
      val handle = new Handle(port, sslContext, new CountDownLatch(1))
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(clientSocket, sslContext, SSLSocketChannel.Http2Protocols)
          serverSsl.doHandshake()
          serverSsl.readTimeoutMillis = 5000

          val preface = readFully(serverSsl, H2Frame.ConnectionPreface.length)
          if !preface.sameElements(H2Frame.ConnectionPreface) then
            throw new IllegalStateException("client H2 preface mismatch")
          readFrameBytes(serverSsl): Unit

          val wire = new WireImpl(serverSsl)
          wire.settings()

          // Wait for the client's request HEADERS (draining the SETTINGS ACK on the way) before
          // the script writes. A close with unread client data sends RST, which can discard the
          // frames the test just sent.
          val requestFrames = scala.collection.mutable.ListBuffer[Array[Byte]]()
          var sawRequest = false
          while !sawRequest do {
            val frame = readFrameBytes(serverSsl)
            requestFrames += frame
            if frame(3) == H2Frame.FrameType.Headers then sawRequest = true
          }

          script(wire, requestFrames.toList)
          handle.closeRequested.await(10, TimeUnit.SECONDS): Unit
          serverSsl.close()
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.setDaemon(true)
      serverThread.start()

      val result =
        try client(handle)
        finally {
          handle.close()
          serverThread.join(10000)
          serverSocket.close()
        }

      serverError.foreach(error => throw error)
      result
    } finally Files.deleteIfExists(keystorePath): Unit
  }

  private final class WireImpl(channel: SSLSocketChannel) extends Wire {
    def send(frame: H2ParsedFrame): Unit = write(H2FrameCodec.encode(frame))

    def send(raw: Array[Byte]): Unit = write(ByteBuffer.wrap(raw))

    private def write(buffer: ByteBuffer): Unit =
      while buffer.hasRemaining do channel.write(buffer): Unit

    def settings(entries: List[SettingsEntry]): Unit =
      send(H2FrameCodec.settingsFrame(entries))

    def headers(
      streamId: Int,
      headerBlock: Array[Byte],
      endStream: Boolean,
      endHeaders: Boolean
    ): Unit = send(H2FrameCodec.headersFrame(streamId, headerBlock, endStream, endHeaders))

    def data(streamId: Int, bytes: Array[Byte], endStream: Boolean): Unit =
      send(H2FrameCodec.dataFrame(streamId, bytes, endStream))

    def rst(streamId: Int, error: H2ErrorCode): Unit =
      send(H2FrameCodec.rstStreamFrame(streamId, error))

    def pushPromise(streamId: Int, promisedStreamId: Int, headerBlock: Array[Byte]): Unit = {
      val header = H2FrameHeader(
        4 + headerBlock.length,
        H2Frame.FrameType.PushPromise,
        H2Frame.Flags.EndHeaders,
        streamId
      )
      send(PushPromiseFrame(header, promisedStreamId, headerBlock))
    }

    def goAway(lastStreamId: Int, error: H2ErrorCode, debug: String): Unit =
      send(H2FrameCodec.goAwayFrame(lastStreamId, error, debug.getBytes("UTF-8")))

    def continuation(streamId: Int, headerBlock: Array[Byte], endHeaders: Boolean): Unit =
      send(H2FrameCodec.continuationFrame(streamId, headerBlock, endHeaders))

    def windowUpdate(streamId: Int, increment: Int): Unit =
      send(H2FrameCodec.windowUpdateFrame(streamId, increment))
  }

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
}
