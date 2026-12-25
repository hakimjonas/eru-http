package net.ghoula.eru.http

import munit.FunSuite

import java.io.EOFException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.{ServerSocketChannel, SocketChannel}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{CountDownLatch, TimeUnit}
import javax.net.ssl.SSLEngineResult.{HandshakeStatus, Status}
import javax.net.ssl.{SSLContext, SSLEngine}

/** Delay used for every blocking read and latch wait in this spec, so a regression cannot hang the
  * suite.
  */
private object ReadSpecTimeouts {
  val millis: Long = 5000L
}

private object SpecDiagnostics {
  def millis(nanos: Long): String =
    if nanos < 0L then "unobserved" else s"${nanos / 1000000.0}ms"
}

/** Raw server-side TLS engine used to control the exact record framing written to the client.
  *
  * SSLSocketChannel owns its buffers, so tests that need coalesced records, separated reads, or a
  * truncated record cannot use it as the peer. This helper performs the server handshake and then
  * emits encrypted records on demand.
  */
private final class RawTlsServer(socket: SocketChannel, context: SSLContext) {
  private val engine: SSLEngine = context.createSSLEngine()
  engine.setUseClientMode(false)
  private val session = engine.getSession
  private val packetSize = session.getPacketBufferSize
  private val appSize = session.getApplicationBufferSize
  private val netIn = ByteBuffer.allocate(packetSize)
  netIn.flip(): Unit
  private val appIn = ByteBuffer.allocate(appSize)
  private val empty = ByteBuffer.allocate(0)

  @volatile private var writeCalls: Long = 0L
  @volatile private var writeTotalIterations: Long = 0L
  @volatile private var writeMaxIterations: Long = 0L
  @volatile private var writeZeroWrites: Long = 0L
  @volatile private var writeMaxElapsedNanos: Long = 0L

  private def writeAll(buffer: ByteBuffer): Unit = {
    val start = System.nanoTime()
    var iterations = 0L
    writeCalls += 1L
    try {
      while buffer.hasRemaining do {
        iterations += 1L
        val written = socket.write(buffer)
        if written == 0 then {
          writeZeroWrites += 1L
          Thread.`yield`()
        }
      }
    } finally {
      val elapsed = System.nanoTime() - start
      writeTotalIterations += iterations
      if iterations > writeMaxIterations then writeMaxIterations = iterations
      if elapsed > writeMaxElapsedNanos then writeMaxElapsedNanos = elapsed
    }
  }

  def writeDiagnostics: String =
    s"writeAllCalls=$writeCalls, writeAllIterations=$writeTotalIterations, " +
      s"writeAllMaxIterations=$writeMaxIterations, writeAllZeroWrites=$writeZeroWrites, " +
      s"writeAllMaxElapsed=${SpecDiagnostics.millis(writeMaxElapsedNanos)}"

  // scalafix:off DisableSyntax.null
  private def runTasks(): Unit = {
    var task = engine.getDelegatedTask
    while task != null do {
      task.run()
      task = engine.getDelegatedTask
    }
  }
  // scalafix:on DisableSyntax.null

  def handshake(): Unit = {
    engine.beginHandshake()
    var status = engine.getHandshakeStatus
    while status != HandshakeStatus.FINISHED && status != HandshakeStatus.NOT_HANDSHAKING do {
      status match {
        case HandshakeStatus.NEED_UNWRAP =>
          if !netIn.hasRemaining then {
            netIn.clear(): Unit
            val bytesRead = socket.read(netIn)
            if bytesRead < 0 then throw new EOFException("Connection closed during test handshake")
            netIn.flip(): Unit
          }
          appIn.clear(): Unit
          val result = engine.unwrap(netIn, appIn)
          result.getStatus match {
            case Status.OK => status = result.getHandshakeStatus
            case Status.BUFFER_UNDERFLOW =>
              netIn.compact(): Unit
              val bytesRead = socket.read(netIn)
              if bytesRead < 0 then throw new EOFException("Connection closed during test handshake")
              netIn.flip(): Unit
              status = result.getHandshakeStatus
            case Status.BUFFER_OVERFLOW =>
              throw new IllegalStateException("Application buffer overflow during test handshake")
            case Status.CLOSED =>
              throw new java.io.IOException("SSLEngine closed during test handshake")
          }
        case HandshakeStatus.NEED_WRAP =>
          val out = ByteBuffer.allocate(packetSize)
          val result = engine.wrap(empty, out)
          out.flip(): Unit
          writeAll(out)
          result.getStatus match {
            case Status.OK | Status.BUFFER_UNDERFLOW | Status.CLOSED => ()
            case Status.BUFFER_OVERFLOW =>
              throw new IllegalStateException("Network buffer overflow during test handshake")
          }
          status = result.getHandshakeStatus
        case HandshakeStatus.NEED_TASK =>
          runTasks()
          status = engine.getHandshakeStatus
        case _ =>
          status = engine.getHandshakeStatus
      }
    }
  }

  private def wrapRecord(source: ByteBuffer, allowClosed: Boolean): Array[Byte] = {
    val out = ByteBuffer.allocate(packetSize * 2)
    val result = engine.wrap(source, out)
    val status = result.getStatus
    if status != Status.OK && !(allowClosed && status == Status.CLOSED) then {
      throw new IllegalStateException(s"Unexpected wrap status $status")
    }
    out.flip(): Unit
    val bytes = new Array[Byte](out.remaining())
    out.get(bytes): Unit
    bytes
  }

  def applicationRecord(payload: Array[Byte]): Array[Byte] =
    wrapRecord(ByteBuffer.wrap(payload), allowClosed = false)

  def closeNotifyRecord(): Array[Byte] = {
    engine.closeOutbound()
    wrapRecord(empty.duplicate(), allowClosed = true)
  }

  /** Close the accepted server socket from the test thread. */
  def closeServerSide(): Unit = socket.close()

  /** Write every chunk in a single blocking write sequence so the peer can read them together. */
  def writeCombined(chunks: Array[Byte]*): Unit = {
    val total = chunks.map(_.length).sum
    val buffer = ByteBuffer.allocate(total)
    chunks.foreach(chunk => buffer.put(chunk): Unit)
    buffer.flip(): Unit
    writeAll(buffer)
  }
}

class SSLSocketChannelReadSpec extends FunSuite {

  private def withTlsClient(testBody: (SSLSocketChannel, RawTlsServer) => Unit): Unit = {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val serverConfig = TlsConfig(
      protocols = List(TlsVersion.TLSv1_3),
      keyStorePath = Some(keyStorePath.toString),
      keyStorePassword = Some(password)
    )
    val clientConfig = TlsConfig(trustAll = true)
    val serverContext = SSLContextFactory.createServerContext(serverConfig)
    val clientContext = SSLContextFactory.createClientContext(clientConfig)
    val serverSocket = ServerSocketChannel.open()
    serverSocket.bind(new InetSocketAddress("127.0.0.1", 0)): Unit
    val port = serverSocket.socket().getLocalPort
    val handshakeComplete = new CountDownLatch(1)
    val releaseServer = new CountDownLatch(1)
    val peerRef = new AtomicReference[RawTlsServer]()
    val serverError = new AtomicReference[Throwable]()

    val serverThread = new Thread(
      () => {
        try {
          val socket = serverSocket.accept()
          try {
            val peer = new RawTlsServer(socket, serverContext)
            peer.handshake()
            peerRef.set(peer)
            handshakeComplete.countDown()
            releaseServer.await()
          } finally socket.close()
        } catch {
          case error: Throwable =>
            serverError.set(error)
            handshakeComplete.countDown()
        }
      },
      "tls-read-spec-server"
    )
    serverThread.start()

    var client: Option[SSLSocketChannel] = None
    var clientSocket: Option[SocketChannel] = None
    var clientFailure: Option[Throwable] = None
    var handshakeFailure: Option[Throwable] = None
    try {
      val socket = SocketChannel.open(new InetSocketAddress("127.0.0.1", port))
      clientSocket = Some(socket)
      val channel = SSLSocketChannel.client(
        socket,
        clientContext,
        "localhost",
        port,
        verifyHostname = false,
        alpnProtocols = Array.empty
      )
      client = Some(channel)
      channel.readTimeoutMillis = ReadSpecTimeouts.millis.toInt
      channel.doHandshake()
      val handshakeCompleted = handshakeComplete.await(ReadSpecTimeouts.millis, TimeUnit.MILLISECONDS)
      val publishedError = Option(serverError.get())
      val publishedPeer = Option(peerRef.get())
      if !handshakeCompleted then {
        handshakeFailure = Some(
          new IllegalStateException(
            s"server TLS handshake did not complete within ${ReadSpecTimeouts.millis} ms (serverError=${publishedError
                .map(_.toString)
                .getOrElse("none")})"
          )
        )
      } else if publishedError.isEmpty then {
        publishedPeer match {
          case Some(peer) => testBody(channel, peer)
          case None =>
            handshakeFailure = Some(
              new IllegalStateException("server TLS handshake completed without publishing a peer")
            )
        }
      }
    } catch {
      case error: Throwable => clientFailure = Some(error)
    } finally {
      client.foreach(channel =>
        try channel.close()
        catch { case _: Exception => () }
      )
      clientSocket.foreach(socket =>
        try socket.close()
        catch { case _: Exception => () }
      )
      try serverSocket.close()
      catch { case _: Exception => () }
      releaseServer.countDown()
      serverThread.join(15000)
      Files.deleteIfExists(keyStorePath): Unit
    }

    val writeDiagnosticsText = Option(peerRef.get())
      .map(_.writeDiagnostics)
      .getOrElse("writeAllStats=unavailable")
    val serverFailure = Option(serverError.get()).map { error =>
      val errorMessage = Option(error.getMessage).getOrElse(error.getClass.getName)
      new RuntimeException(s"$errorMessage; diagnostics: $writeDiagnosticsText", error)
    }
    val aliveFailure =
      if serverThread.isAlive then {
        Some(
          new IllegalStateException(
            s"server thread ${serverThread.getName} still alive after 15000 ms join (state=${serverThread.getState}); diagnostics: $writeDiagnosticsText"
          )
        )
      } else None
    val failures = clientFailure.toList ++ serverFailure.toList ++ handshakeFailure.toList ++ aliveFailure.toList
    failures match {
      case Nil => ()
      case single :: Nil => throw single
      case first :: rest =>
        val descriptions = failures.map(error => s"${error.getClass.getName}: ${error.getMessage}").mkString("; ")
        val combined = new RuntimeException(descriptions, first)
        rest.foreach(error => combined.addSuppressed(error): Unit)
        throw combined
    }
  }

  private def drain(buffer: ByteBuffer): String = {
    buffer.flip(): Unit
    val bytes = new Array[Byte](buffer.remaining())
    buffer.get(bytes): Unit
    new String(bytes, StandardCharsets.UTF_8)
  }

  test("coalesced final application data and close-notify delivers data before EOF") {
    val payload = "final application bytes".getBytes(StandardCharsets.UTF_8)

    withTlsClient { (client, peer) =>
      val appRecord = peer.applicationRecord(payload)
      val closeNotify = peer.closeNotifyRecord()
      peer.writeCombined(appRecord, closeNotify)
      val dst = ByteBuffer.allocate(payload.length + 16)
      val first = client.read(dst)
      assertEquals(first, payload.length, "first read must deliver application bytes before close_notify")
      assertEquals(drain(dst), new String(payload, StandardCharsets.UTF_8))
      val second = client.read(ByteBuffer.allocate(16))
      assertEquals(second, -1)
    }
  }

  test("separated application record and close-notify returns payload then EOF") {
    val payload = "separated application bytes".getBytes(StandardCharsets.UTF_8)

    withTlsClient { (client, peer) =>
      peer.writeCombined(peer.applicationRecord(payload))
      val dst = ByteBuffer.allocate(payload.length + 16)
      val first = client.read(dst)
      assertEquals(first, payload.length)
      assertEquals(drain(dst), new String(payload, StandardCharsets.UTF_8))
      peer.writeCombined(peer.closeNotifyRecord())
      val second = client.read(ByteBuffer.allocate(16))
      assertEquals(second, -1)
    }
  }

  test("clean close-notify at a record boundary returns EOF without data or exception") {
    withTlsClient { (client, peer) =>
      peer.writeCombined(peer.closeNotifyRecord())
      val dst = ByteBuffer.allocate(64)
      val read = client.read(dst)
      assertEquals(read, -1)
      assertEquals(dst.position(), 0)
    }
  }

  test("partial-record EOF delivers complete bytes and leaves later reads at EOF") {
    val payload = "complete record before truncation".getBytes(StandardCharsets.UTF_8)
    val truncatedPayload = "truncated following record".getBytes(StandardCharsets.UTF_8)

    withTlsClient { (client, peer) =>
      val complete = peer.applicationRecord(payload)
      val next = peer.applicationRecord(truncatedPayload)
      val partial = next.take(5)
      peer.writeCombined(complete, partial)
      peer.closeServerSide()
      val dst = ByteBuffer.allocate(payload.length + 64)
      val first = client.read(dst)
      assertEquals(first, payload.length)
      assertEquals(drain(dst), new String(payload, StandardCharsets.UTF_8))
      val second = client.read(ByteBuffer.allocate(64))
      assertEquals(second, -1, "second read after truncated-record EOF must report EOF")
    }
  }
}
