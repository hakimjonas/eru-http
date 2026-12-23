package net.ghoula.eru.http.server.hostile

import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.{Socket, SocketTimeoutException}
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory}
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.h2.{H2ErrorCode, HpackDecoder}
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.server.*
import net.ghoula.eru.http.server.TestHelpers.*
import net.ghoula.eru.prelude.*

/** Hostile tests for the HTTP/2 request-body cap (AUDIT C-01).
  *
  * A peer sends DATA frames whose total exceeds `HttpServerConfig.maxRequestSize`. The server must
  * reject the stream with `RST_STREAM(ENHANCE_YOUR_CALM)` before appending the offending frame,
  * must not replenish receive windows for it, and must not dispatch the handler. A body exactly at
  * the cap must still reach the handler and receive a 200 response.
  */
class H2BodyCapSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val maxRequestSize = 1024
  private val streamId = 1

  private val FrameData = 0x0
  private val FrameHeaders = 0x1
  private val FrameRstStream = 0x3
  private val FrameSettings = 0x4
  private val FrameGoAway = 0x7
  private val FrameWindowUpdate = 0x8
  private val FlagEndStream = 0x1
  private val FlagEndHeaders = 0x4

  private val clientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes("US-ASCII")

  private final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte])

  private def trustAllSocketFactory: SSLSocketFactory = {
    val trustAll = new javax.net.ssl.X509TrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    }
    val ctx = SSLContext.getInstance("TLS")
    // scalafix:off DisableSyntax.null
    ctx.init(null, Array(trustAll), new SecureRandom())
    // scalafix:on DisableSyntax.null
    ctx.getSocketFactory
  }

  private def writeFrame(
    out: OutputStream,
    frameType: Int,
    flags: Int,
    frameStreamId: Int,
    payload: Array[Byte]
  ): Unit = {
    val header = new Array[Byte](9)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType.toByte
    header(4) = flags.toByte
    header(5) = ((frameStreamId >>> 24) & 0x7f).toByte
    header(6) = ((frameStreamId >>> 16) & 0xff).toByte
    header(7) = ((frameStreamId >>> 8) & 0xff).toByte
    header(8) = (frameStreamId & 0xff).toByte
    out.write(header)
    out.write(payload)
  }

  private def readFrame(in: DataInputStream): RawFrame = {
    val header = new Array[Byte](9)
    in.readFully(header)
    val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
    val frameType = header(3) & 0xff
    val flags = header(4) & 0xff
    val frameStreamId =
      ((header(5) & 0x7f) << 24) | ((header(6) & 0xff) << 16) | ((header(7) & 0xff) << 8) | (header(8) & 0xff)
    val payload = new Array[Byte](length)
    if length > 0 then in.readFully(payload)
    RawFrame(frameType, flags, frameStreamId, payload)
  }

  /** HPACK literal header field without indexing, new name, no Huffman. */
  private def literalHeader(name: String, value: String): Array[Byte] = {
    def string(s: String): Array[Byte] = {
      val bytes = s.getBytes("US-ASCII")
      val out = new Array[Byte](1 + bytes.length)
      out(0) = bytes.length.toByte
      System.arraycopy(bytes, 0, out, 1, bytes.length)
      out
    }
    val out = new Array[Byte](1)
    out(0) = 0x00.toByte
    out ++ string(name) ++ string(value)
  }

  private def requestHeaderBlock(address: ServerAddress, extra: List[(String, String)] = Nil): Array[Byte] = {
    val headers = List(
      (":method", "POST"),
      (":scheme", "https"),
      (":path", "/"),
      (":authority", s"${address.host}:${address.port}")
    ) ++ extra
    headers.map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
  }

  private def bodyLength(body: Body): Int = body match {
    case Body.Empty => 0
    case Body.Text(value, _, _) => value.length
    case Body.Binary(bytes, _) => bytes.length
    case Body.Stream(_, _, _) => -1
  }

  private def isResponseOrReset(frame: RawFrame): Boolean =
    (frame.streamId == streamId && (frame.frameType == FrameHeaders || frame.frameType == FrameRstStream)) ||
      frame.frameType == FrameGoAway

  private def readFramesUntil(in: DataInputStream, stop: RawFrame => Boolean): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    var done = false
    while !done && frames.length < 64 do {
      try {
        val frame = readFrame(in)
        frames += frame
        if stop(frame) then done = true
      } catch {
        case _: EOFException => done = true
      }
    }
    frames.toList
  }

  private def describe(frames: List[RawFrame]): String =
    frames
      .map(f =>
        s"type=0x${f.frameType.toHexString} stream=${f.streamId} flags=0x${f.flags.toHexString} len=${f.payload.length}"
      )
      .mkString("[", ", ", "]")

  private def decodeStatus(frame: RawFrame): Option[String] = {
    val decoded = new HpackDecoder().decode(ByteBuffer.wrap(frame.payload)).assertSuccess
    decoded.collectFirst { case (name, value, _) if name == ":status" => value }
  }

  private def withTlsH2Server[A](handler: RequestHandler)(body: ServerAddress => A): Unit = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val tlsConfig = TlsConfig.default.copy(
      keyStorePath = Some(keystorePath.toString),
      keyStorePassword = Some(password)
    )
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withTls(tlsConfig)
      .withHttp2(true)
      .withMaxRequestSize(maxRequestSize)
      .copy(acceptorThreads = 1)

    val _ = HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(body(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .ensure(Eru.effect(Files.deleteIfExists(keystorePath)).attempt.map(_ => ()))
      .assertSuccess
  }

  private def withRawH2[A](address: ServerAddress)(script: (SSLSocket, OutputStream, DataInputStream) => A): A = {
    val raw = new Socket(address.host, address.port)
    try {
      trustAllSocketFactory.createSocket(raw, address.host, address.port, true) match {
        case tls: SSLSocket =>
          try {
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(5000)
            tls.startHandshake()

            val out = tls.getOutputStream
            out.write(clientPreface)
            writeFrame(out, FrameSettings, 0, 0, Array.emptyByteArray)
            val in = new DataInputStream(tls.getInputStream)
            script(tls, out, in)
          } finally Try(tls.close()): Unit
        case other =>
          fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
      }
    } finally Try(raw.close()): Unit
  }

  private def countingHandler(calls: AtomicInteger, observedBodySize: AtomicInteger): RequestHandler = req => {
    calls.incrementAndGet(): Unit
    observedBodySize.set(bodyLength(req.body)): Unit
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Empty))
  }

  test("HTTP/2 body exactly at maxRequestSize reaches the handler and answers 200") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observedBodySize = new AtomicInteger(-1)
    val handler = countingHandler(calls, observedBodySize)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, requestHeaderBlock(address))
        writeFrame(out, FrameData, FlagEndStream, streamId, new Array[Byte](maxRequestSize))
        out.flush()

        val frames = readFramesUntil(in, isResponseOrReset)
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameRstStream),
          s"server reset the stream: ${describe(frames)}"
        )
        val responseHeaders = frames.find(f => f.streamId == streamId && f.frameType == FrameHeaders)
        assert(responseHeaders.isDefined, s"no response HEADERS received: ${describe(frames)}")
        assertEquals(decodeStatus(responseHeaders.get), Some("200"))
        assertEquals(calls.get(), 1, "handler must run for an at-cap body")
        assertEquals(observedBodySize.get(), maxRequestSize, "handler must receive the full at-cap body")
      }
    }
  }

  test("HTTP/2 DATA frame above maxRequestSize is rejected with RST_STREAM(EnhanceYourCalm)") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observedBodySize = new AtomicInteger(-1)
    val handler = countingHandler(calls, observedBodySize)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, requestHeaderBlock(address))
        writeFrame(out, FrameData, FlagEndStream, streamId, new Array[Byte](2 * maxRequestSize))
        out.flush()

        val frames = readFramesUntil(in, isResponseOrReset)
        val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
        assert(
          rst.isDefined,
          s"expected RST_STREAM(EnhanceYourCalm) on stream $streamId; got ${describe(frames)}; " +
            s"handler calls=${calls.get()}"
        )
        val errorCode = ByteBuffer.wrap(rst.get.payload).getInt
        assertEquals(
          errorCode,
          H2ErrorCode.EnhanceYourCalm.value,
          s"expected ENHANCE_YOUR_CALM (0x${H2ErrorCode.EnhanceYourCalm.value.toHexString}); got ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
          s"server delivered a response HEADERS frame for an oversized body: ${describe(frames)}"
        )
        assertEquals(calls.get(), 0, "handler must not run for an oversized body")
      }
    }
  }

  test("HTTP/2 body crossing maxRequestSize across frames is rejected on accumulation without window credit") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observedBodySize = new AtomicInteger(-1)
    val handler = countingHandler(calls, observedBodySize)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, requestHeaderBlock(address))
        // Four 256-byte frames fill the cap exactly; the final 1024-byte frame is at the cap on its
        // own but pushes the accumulated total to 2048, so only accumulation catches the overflow.
        (1 to 4).foreach { _ =>
          writeFrame(out, FrameData, 0, streamId, new Array[Byte](256))
        }
        writeFrame(out, FrameData, FlagEndStream, streamId, new Array[Byte](maxRequestSize))
        out.flush()

        val frames = readFramesUntil(in, isResponseOrReset)
        val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
        assert(
          rst.isDefined,
          s"expected RST_STREAM(EnhanceYourCalm) on stream $streamId; got ${describe(frames)}; " +
            s"handler calls=${calls.get()}"
        )
        val errorCode = ByteBuffer.wrap(rst.get.payload).getInt
        assertEquals(
          errorCode,
          H2ErrorCode.EnhanceYourCalm.value,
          s"expected ENHANCE_YOUR_CALM; got ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
          s"server delivered a response HEADERS frame for an oversized body: ${describe(frames)}"
        )

        def windowIncrement(frame: RawFrame): Long =
          ByteBuffer.wrap(frame.payload).getInt.toLong & 0x7fffffffL
        val windowUpdates = frames.filter(_.frameType == FrameWindowUpdate)
        val streamCredit = windowUpdates.filter(_.streamId == streamId).map(windowIncrement).sum
        val connectionCredit = windowUpdates.filter(_.streamId == 0).map(windowIncrement).sum
        assertEquals(
          streamCredit,
          maxRequestSize.toLong,
          s"stream receive window must be replenished only for accepted frames; got ${describe(frames)}"
        )
        assertEquals(
          connectionCredit,
          maxRequestSize.toLong,
          s"connection receive window must be replenished only for accepted frames; got ${describe(frames)}"
        )
        assertEquals(calls.get(), 0, "handler must not run for an oversized body")
      }
    }
  }

  test("HTTP/2 declared Content-Length above maxRequestSize is rejected before DATA buffering") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val observedBodySize = new AtomicInteger(-1)
    val handler = countingHandler(calls, observedBodySize)

    withTlsH2Server(handler) { address =>
      withRawH2(address) { (tls, out, in) =>
        val headers = requestHeaderBlock(address, List("content-length" -> (maxRequestSize + 1).toString))
        writeFrame(out, FrameHeaders, FlagEndHeaders, streamId, headers)
        out.flush()

        // The fixed server rejects at HEADERS. A server without the precheck waits for DATA; the
        // short timeout lets that case send the terminating DATA frame and fail on the error code.
        tls.setSoTimeout(1500)
        var frames =
          try readFramesUntil(in, isResponseOrReset)
          catch { case _: SocketTimeoutException => Nil }
        if !frames.exists(isResponseOrReset) then {
          tls.setSoTimeout(5000)
          writeFrame(out, FrameData, FlagEndStream, streamId, Array[Byte](0x61))
          out.flush()
          frames = frames ++ readFramesUntil(in, isResponseOrReset)
        }

        val rst = frames.find(f => f.streamId == streamId && f.frameType == FrameRstStream)
        assert(
          rst.isDefined,
          s"expected RST_STREAM(EnhanceYourCalm) on stream $streamId; got ${describe(frames)}; " +
            s"handler calls=${calls.get()}"
        )
        val errorCode = ByteBuffer.wrap(rst.get.payload).getInt
        assertEquals(
          errorCode,
          H2ErrorCode.EnhanceYourCalm.value,
          s"expected ENHANCE_YOUR_CALM; got ${describe(frames)}"
        )
        assert(
          !frames.exists(f => f.streamId == streamId && f.frameType == FrameHeaders),
          s"server delivered a response HEADERS frame for an oversized declared body: ${describe(frames)}"
        )
        assertEquals(calls.get(), 0, "handler must not run for an oversized declared body")
      }
    }
  }
}
