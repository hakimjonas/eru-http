package net.ghoula.eru.http.server

import munit.FunSuite

import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.{ISO_8859_1, US_ASCII, UTF_8}
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory}
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.h2.HpackDecoder
import net.ghoula.eru.http.server.TestHelpers.*

/** HTTP/2 response-header filtering tests (AUDIT C-08).
  *
  * Connection-specific response fields and fields nominated by `Connection` are removed before
  * HPACK encoding on the raw HTTP/2 wire. Status, body framing, allowed fields, and `te: trailers`
  * stay intact. The filter is HTTP/2-only: HTTP/1.1 responses still carry `Connection`.
  */
class H2ResponseHeadersSpec extends FunSuite {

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

  private val forbiddenNames: Set[String] =
    Set("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")

  private final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte])

  private final case class ObservedResponse(frames: List[RawFrame]) {
    val streamFrames: List[RawFrame] =
      frames.filter(f => f.streamId == streamId && (f.frameType == FrameHeaders || f.frameType == FrameData))
    val headersFrame: Option[RawFrame] = streamFrames.find(_.frameType == FrameHeaders)
    val decodedHeaders: List[(String, String)] =
      headersFrame
        .map(f =>
          new HpackDecoder()
            .decode(ByteBuffer.wrap(f.payload))
            .assertSuccess
            .map { case (name, value, _) => name -> value }
        )
        .getOrElse(Nil)
    val regularHeaders: List[(String, String)] = decodedHeaders.filterNot(_._1.startsWith(":"))
    def headerValues(name: String): List[String] =
      decodedHeaders.collect { case (`name`, value) => value }
    def header(name: String): Option[String] = headerValues(name).headOption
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

  private def withTurkishLocale[A](body: => A): A = {
    val previous = java.util.Locale.getDefault
    java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
    try body
    finally java.util.Locale.setDefault(previous)
  }

  private def headersFrom(pairs: List[(String, String)]): Headers =
    pairs.foldLeft(Headers.empty: Headers) { case (headers, (name, value)) =>
      headers.add(name, value).assertSuccess
    }

  test("HTTP/2 response headers omit connection-specific fields and preserve allowed fields") {
    val body = "fixed body"
    val responseHeaders = headersFrom(
      List(
        "Connection" -> "keep-alive, X-Hop, X-Nominated",
        "Keep-Alive" -> "timeout=5",
        "Proxy-Connection" -> "keep-alive",
        "Transfer-Encoding" -> "chunked",
        "Upgrade" -> "websocket",
        "X-Hop" -> "secret",
        "X-Nominated" -> "hidden",
        "te" -> "trailers",
        "content-type" -> "text/plain",
        "cache-control" -> "no-cache",
        "x-allowed" -> "yes",
        "x-custom" -> "kept",
        "x-note" -> "connection: keep-alive"
      )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text(body)))

    val resp = performGet(handler)

    assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
    assert(
      resp.headersFrame.exists(frame => (frame.flags & FlagEndStream) == 0),
      s"HEADERS must not end the stream when a body follows; frames: ${describe(resp.frames)}"
    )
    assert(
      resp.dataFrames.lastOption.exists(frame => (frame.flags & FlagEndStream) != 0),
      s"last DATA frame must end the stream; frames: ${describe(resp.frames)}"
    )
    assertEquals(resp.bodyText, body, s"unexpected body; frames: ${describe(resp.frames)}")

    val forbiddenPresent = resp.regularHeaders.filter { case (name, _) =>
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      forbiddenNames.contains(lower) || lower == "x-hop" || lower == "x-nominated"
    }
    assert(forbiddenPresent.isEmpty, s"forbidden or nominated headers survived: $forbiddenPresent")
    assertEquals(resp.headerValues("te"), List("trailers"), s"unexpected te headers: ${resp.decodedHeaders}")
    assertEquals(
      resp.regularHeaders,
      List(
        ("cache-control", "no-cache"),
        ("content-type", "text/plain"),
        ("te", "trailers"),
        ("x-allowed", "yes"),
        ("x-custom", "kept"),
        ("x-note", "connection: keep-alive")
      ),
      s"unexpected regular headers: ${resp.decodedHeaders}"
    )
  }

  test("HTTP/2 response header names fold with Locale.ROOT under Turkish default locale") {
    val responseHeaders = headersFrom(List("If-None-Match" -> "\"v1\""))
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text("ok")))

    withTurkishLocale {
      val resp = performGet(handler)

      assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
      assertEquals(resp.header("if-none-match"), Some("\"v1\""), s"unexpected headers: ${resp.decodedHeaders}")
    }
  }

  test("HTTP/2 response preserves Content-Length on a valid fixed response") {
    val body = "fixed body"
    val responseHeaders = headersFrom(
      List(
        "content-length" -> body.getBytes(UTF_8).length.toString,
        "x-allowed" -> "yes"
      )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text(body)))

    val resp = performGet(handler)

    assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
    assertEquals(
      resp.header("content-length"),
      Some(body.getBytes(UTF_8).length.toString),
      s"unexpected headers: ${resp.decodedHeaders}"
    )
    assertEquals(resp.headerValues("x-allowed"), List("yes"), s"unexpected headers: ${resp.decodedHeaders}")
    assertEquals(resp.bodyText, body, s"unexpected body; frames: ${describe(resp.frames)}")
  }

  test("HTTP/2 response removes te headers whose trimmed value is not exactly trailers") {
    val cases = List("gzip", "trailers, deflate")
    cases.foreach { teValue =>
      val responseHeaders = headersFrom(List("te" -> teValue, "x-allowed" -> "yes"))
      val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text("ok")))

      val resp = performGet(handler)

      assertEquals(resp.status, Some(200), s"expected 200 for te=$teValue; frames: ${describe(resp.frames)}")
      assertEquals(resp.headerValues("te"), Nil, s"te=$teValue survived: ${resp.decodedHeaders}")
      assertEquals(resp.regularHeaders, List(("x-allowed", "yes")), s"unexpected headers for te=$teValue")
      assertEquals(resp.bodyText, "ok")
    }
  }

  test("Response.withSSE over HTTP/2 still fails closed with 500 and no forbidden headers") {
    val calls = new AtomicInteger(0)
    val handler: RequestHandler = _ => {
      calls.incrementAndGet(): Unit
      Response
        .ok(Body.Empty)
        .withSSE(ServerSentEvent.toChunkStream(List(ServerSentEvent.data("hello"))))
        .mapError(e =>
          HttpError.InvalidResponse(InvalidResponse(s"SSE header setup failed: $e", "RFC 9110 Section 15.6.1"))
        )
    }

    val resp = performGet(handler)

    assertEquals(resp.status, Some(500), s"expected 500; frames: ${describe(resp.frames)}")
    assertEquals(
      resp.header("content-type"),
      Some("text/plain; charset=utf-8"),
      s"unexpected content-type; headers: ${resp.decodedHeaders}"
    )
    assertEquals(
      resp.header("content-length"),
      Some("Internal Server Error".getBytes(UTF_8).length.toString),
      s"content-length must match the error body; headers: ${resp.decodedHeaders}"
    )
    assertEquals(resp.bodyText, "Internal Server Error")
    assert(!resp.bodyText.contains("data: hello"), s"SSE DATA reached the client: ${resp.bodyText}")
    assert(
      !resp.regularHeaders.exists { case (name, value) =>
        forbiddenNames.contains(name.toLowerCase(java.util.Locale.ROOT)) || value.contains("event-stream")
      },
      s"500 response kept forbidden or streaming headers: ${resp.decodedHeaders}"
    )
    assertEquals(calls.get(), 1, "handler must run exactly once")
  }

  test("HTTP/2 response preserves duplicate allowed header values in order") {
    val body = "duplicate body"
    val responseHeaders = headersFrom(
      List(
        "Set-Cookie" -> "a=1",
        "Set-Cookie" -> "b=2",
        "X-Dup" -> "first",
        "X-Dup" -> "second",
        "content-type" -> "text/plain",
        "content-length" -> body.getBytes(UTF_8).length.toString
      )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text(body)))

    val resp = performGet(handler)

    assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
    assertEquals(resp.bodyText, body, s"unexpected body; frames: ${describe(resp.frames)}")
    assertEquals(resp.headerValues("set-cookie"), List("a=1", "b=2"), s"unexpected headers: ${resp.decodedHeaders}")
    assertEquals(resp.headerValues("x-dup"), List("first", "second"), s"unexpected headers: ${resp.decodedHeaders}")
    assertEquals(
      resp.regularHeaders,
      List(
        ("content-length", body.getBytes(UTF_8).length.toString),
        ("content-type", "text/plain"),
        ("set-cookie", "a=1"),
        ("set-cookie", "b=2"),
        ("x-dup", "first"),
        ("x-dup", "second")
      ),
      s"unexpected regular headers: ${resp.decodedHeaders}"
    )
  }

  test("HTTP/2 response filter observes every duplicate Connection and te value") {
    val body = "filtered duplicate body"
    val responseHeaders = headersFrom(
      List(
        "Connection" -> "X-Hop",
        "Connection" -> "close",
        "X-Hop" -> "secret",
        "Keep-Alive" -> "timeout=5",
        "te" -> "trailers",
        "te" -> "gzip",
        "X-Allowed" -> "yes-1",
        "X-Allowed" -> "yes-2",
        "content-type" -> "text/plain",
        "content-length" -> body.getBytes(UTF_8).length.toString
      )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text(body)))

    val resp = performGet(handler)

    assertEquals(resp.status, Some(200), s"expected 200; frames: ${describe(resp.frames)}")
    assertEquals(resp.bodyText, body, s"unexpected body; frames: ${describe(resp.frames)}")
    val forbiddenOrNominated = resp.regularHeaders.filter { case (name, _) =>
      val lower = name.toLowerCase(java.util.Locale.ROOT)
      forbiddenNames.contains(lower) || lower == "x-hop"
    }
    assert(forbiddenOrNominated.isEmpty, s"forbidden or nominated headers survived: $forbiddenOrNominated")
    assertEquals(resp.headerValues("te"), List("trailers"), s"unexpected te headers: ${resp.decodedHeaders}")
    assertEquals(
      resp.regularHeaders,
      List(
        ("content-length", body.getBytes(UTF_8).length.toString),
        ("content-type", "text/plain"),
        ("te", "trailers"),
        ("x-allowed", "yes-1"),
        ("x-allowed", "yes-2")
      ),
      s"unexpected regular headers: ${resp.decodedHeaders}"
    )
  }

  private def rawHttp1Get(address: ServerAddress): String = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(5000)
      val out = socket.getOutputStream
      val request = s"GET / HTTP/1.1\r\nHost: ${address.host}:${address.port}\r\nConnection: close\r\n\r\n"
      out.write(request.getBytes(US_ASCII))
      out.flush()
      new String(socket.getInputStream.readAllBytes(), ISO_8859_1)
    } finally Try(socket.close()): Unit
  }

  test("HTTP/1.1 response keeps Connection and handler headers") {
    val body = "http1 body"
    val responseHeaders = headersFrom(
      List(
        "Connection" -> "keep-alive",
        "X-Custom" -> "kept",
        "Cache-Control" -> "no-cache"
      )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text(body)))

    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          _ <- Eru.effect {
            val response = SimpleHttpClient.get(s"http://${address.host}:${address.port}/", connectionClose = true)
            assertEquals(response.status, 200)
            assertEquals(
              response.headers.get("connection").map(_.toLowerCase(java.util.Locale.ROOT)),
              Some("keep-alive")
            )
            assertEquals(response.headers.get("x-custom"), Some("kept"))
            assertEquals(response.headers.get("cache-control"), Some("no-cache"))
            assertEquals(
              response.headers.get("content-length"),
              Some(body.getBytes(UTF_8).length.toString)
            )
            assertEquals(response.body, body)
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        } yield ()
      }
      .assertSuccess
  }

  test("HTTP/1.1 response emits duplicate header lines in order") {
    val body = "http1 duplicate body"
    val responseHeaders = headersFrom(
      List(
        "Set-Cookie" -> "a=1",
        "Set-Cookie" -> "b=2",
        "X-Dup" -> "first",
        "X-Dup" -> "second",
        "content-type" -> "text/plain"
      )
    )
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, responseHeaders, Body.text(body)))

    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw = rawHttp1Get(address)
            val markerIndex = raw.indexOf("\r\n\r\n")
            assert(markerIndex >= 0, s"missing header terminator in response: $raw")
            val lines = raw.substring(0, markerIndex).split("\r\n", -1).toList
            val rawBody = raw.substring(markerIndex + 4)

            assertEquals(lines.head, "HTTP/1.1 200 OK")
            assertEquals(
              lines.filter(_.regionMatches(true, 0, "set-cookie:", 0, "set-cookie:".length)),
              List("Set-Cookie: a=1", "Set-Cookie: b=2")
            )
            assertEquals(
              lines.filter(_.regionMatches(true, 0, "x-dup:", 0, "x-dup:".length)),
              List("X-Dup: first", "X-Dup: second")
            )
            assertEquals(
              lines.find(_.regionMatches(true, 0, "content-length:", 0, "content-length:".length)),
              Some(s"Content-Length: ${body.getBytes(UTF_8).length}")
            )
            assertEquals(rawBody, body)
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }
}
