package net.ghoula.eru.http.server.hostile

import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory}
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.h2.HpackDecoder
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.server.*
import net.ghoula.eru.http.server.TestHelpers.*
import net.ghoula.eru.prelude.*

/** Hostile tests for HTTP/2 streaming responses (AUDIT C-02).
  *
  * A handler returning `Response.sse`, `Response.withSSE`, or a direct `Body.Stream` over HTTP/2
  * must fail closed with a 500 Internal Server Error until HTTP/2 DATA streaming is implemented.
  * The handler runs once, its stream chunks are not pulled, and no stream DATA reaches the client.
  * Fixed `Body.Text` and `Body.Binary` responses over HTTP/2 stay 200 with their body.
  */
class H2StreamingResponseSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val streamId = 1

  private val FrameData = 0x0
  private val FrameHeaders = 0x1
  private val FrameRstStream = 0x3
  private val FrameSettings = 0x4
  private val FrameGoAway = 0x7
  private val FlagEndStream = 0x1
  private val FlagEndHeaders = 0x4

  private val clientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes("US-ASCII")

  private val maxFrames = 64
  private val expectedErrorBody = "Internal Server Error"

  private final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte])

  private final case class ObservedResponse(frames: List[RawFrame]) {
    val streamFrames: List[RawFrame] =
      frames.filter(f => f.streamId == streamId && (f.frameType == FrameHeaders || f.frameType == FrameData))
    val decodedHeaders: List[(String, String)] =
      streamFrames
        .find(_.frameType == FrameHeaders)
        .map(f =>
          new HpackDecoder()
            .decode(ByteBuffer.wrap(f.payload))
            .assertSuccess
            .map { case (name, value, _) => name -> value }
        )
        .getOrElse(Nil)
    def header(name: String): Option[String] =
      decodedHeaders.collectFirst { case (`name`, value) => value }
    def status: Option[Int] = header(":status").flatMap(_.toIntOption)
    def dataFrames: List[RawFrame] = streamFrames.filter(_.frameType == FrameData)
    def bodyBytes: Array[Byte] =
      dataFrames.foldLeft(Array.emptyByteArray)((acc, frame) => acc ++ frame.payload)
    def bodyText: String = new String(bodyBytes, UTF_8)
  }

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

  private def requestHeaders(address: ServerAddress): Array[Byte] =
    Array.concat(
      literalHeader(":method", "GET"),
      literalHeader(":scheme", "https"),
      literalHeader(":path", "/"),
      literalHeader(":authority", s"${address.host}:${address.port}")
    )

  private def isTerminal(frame: RawFrame): Boolean =
    frame.frameType == FrameGoAway ||
      (frame.streamId == streamId && (
        frame.frameType == FrameRstStream ||
          ((frame.frameType == FrameHeaders || frame.frameType == FrameData) &&
            (frame.flags & FlagEndStream) != 0)
      ))

  /** Read frames until the stream ends or a connection error arrives, bounded by a frame count and
    * the 5-second socket timeout so a missing response cannot hang the suite.
    */
  private def readFramesUntilTerminal(in: DataInputStream): List[RawFrame] = {
    val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
    var terminal = false
    while !terminal && frames.length < maxFrames do {
      try {
        val frame = readFrame(in)
        frames += frame
        if isTerminal(frame) then terminal = true
      } catch {
        case _: EOFException => terminal = true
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

  private def withTlsH2Server[A](handler: RequestHandler)(body: ServerAddress => A): Eru[HttpError, A] = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val tlsConfig = TlsConfig.default.copy(
      keyStorePath = Some(keystorePath.toString),
      keyStorePassword = Some(password)
    )
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withTls(tlsConfig)
      .withHttp2(true)
      .copy(acceptorThreads = 1)

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(body(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .ensure(Eru.effect(Files.deleteIfExists(keystorePath)).attempt.map(_ => ()))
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

  private def performGet(handler: RequestHandler): ObservedResponse =
    withTlsH2Server(handler) { address =>
      withRawH2(address) { (_, out, in) =>
        writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, streamId, requestHeaders(address))
        out.flush()
        ObservedResponse(readFramesUntilTerminal(in))
      }
    }.assertSuccess

  private def assertFailClosed(resp: ObservedResponse): Unit = {
    assertEquals(resp.status, Some(500), s"expected 500 Internal Server Error; frames: ${describe(resp.frames)}")
    assertEquals(
      resp.header("content-type"),
      Some("text/plain; charset=utf-8"),
      s"unexpected content-type; headers: ${resp.decodedHeaders}"
    )
    assertEquals(
      resp.header("content-length"),
      Some(expectedErrorBody.getBytes(UTF_8).length.toString),
      s"content-length must match the error body; headers: ${resp.decodedHeaders}"
    )
    assertEquals(
      resp.bodyText,
      expectedErrorBody,
      s"expected the 500 error body; frames: ${describe(resp.frames)}"
    )
    val forbiddenPayloads = List("text/event-stream", "data:", "hello", "streamed body")
    forbiddenPayloads.foreach { marker =>
      assert(
        !resp.bodyText.contains(marker),
        s"response DATA carried stream content '$marker'; body: ${resp.bodyText}"
      )
    }
    assert(
      !resp.decodedHeaders.exists { case (name, value) => name == "connection" || value.contains("event-stream") },
      s"500 response kept handler streaming headers: ${resp.decodedHeaders}"
    )
  }

  test("Response.sse over HTTP/2 fails closed with 500 and no stream DATA") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler: RequestHandler = _ => {
      calls.incrementAndGet(): Unit
      Response
        .sse(ServerSentEvent.toChunkStream(List(ServerSentEvent.data("hello"))))
        .mapError(e =>
          HttpError.InvalidResponse(InvalidResponse(s"SSE header setup failed: $e", "RFC 9110 Section 15.6.1"))
        )
    }

    val resp = performGet(handler)
    assertFailClosed(resp)
    assertEquals(calls.get(), 1, "handler must run exactly once")
    assert(
      !resp.dataFrames.exists(frame => new String(frame.payload, UTF_8).contains("data: hello")),
      "server emitted SSE bytes as DATA"
    )
  }

  test("direct Body.Stream over HTTP/2 fails closed with 500 and no stream DATA") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val streamPulls = new AtomicInteger(0)
    val stream = ChunkStream.fromString("streamed body").map { chunk =>
      streamPulls.incrementAndGet(): Unit
      chunk
    }
    val handler: RequestHandler = _ => {
      calls.incrementAndGet(): Unit
      Eru.succeed(Response.ok(Body.Stream(Eru.succeed(stream), None)))
    }

    val resp = performGet(handler)
    assertFailClosed(resp)
    assertEquals(calls.get(), 1, "handler must run exactly once")
    assertEquals(streamPulls.get(), 0, "handler stream chunks must not be pulled")
    assertEquals(resp.dataFrames.length, 1, s"expected only the 500 body DATA frame; frames: ${describe(resp.frames)}")
    assertEquals(resp.bodyText, expectedErrorBody)
  }

  test("fixed Body.Text over HTTP/2 returns 200 with its body") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler: RequestHandler = _ => {
      calls.incrementAndGet(): Unit
      Eru.succeed(Response.ok(Body.text("fixed body")))
    }

    val resp = performGet(handler)
    assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
    assertEquals(resp.bodyText, "fixed body", s"unexpected body; frames: ${describe(resp.frames)}")
    assertEquals(calls.get(), 1, "handler must run exactly once")
  }

  test("fixed Body.Binary over HTTP/2 returns 200 with its body") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler: RequestHandler = _ => {
      calls.incrementAndGet(): Unit
      Eru.succeed(Response.ok(Body.binary(Bytes.fromArray("fixed binary".getBytes(UTF_8)))))
    }

    val resp = performGet(handler)
    assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
    assertEquals(resp.bodyText, "fixed binary", s"unexpected body; frames: ${describe(resp.frames)}")
    assertEquals(calls.get(), 1, "handler must run exactly once")
  }
}
