package net.ghoula.eru.http.server.hostile

import java.io.{DataInputStream, OutputStream}
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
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

/** Per-IP request-rate governance on the HTTP/2 path (AUDIT C-03).
  *
  * Validates that HTTP/2 requests pass through the same `checkRequestRate` gate and 429 response
  * shape as HTTP/1.1:
  *   1. The first `burstSizePerIp` requests on a connection return 200 and invoke the handler;
  *      further requests return 429 with `Retry-After`, `X-RateLimit-*`, the documented body, and
  *      no `Connection` header, without invoking the handler.
  *   2. With a trusted TCP peer, the leftmost untrusted `X-Forwarded-For` address selects the
  *      rate-limit subject; a distinct XFF address on the same connection still returns 200 after a
  *      429 stream.
  *   3. Below-limit HTTP/2 requests return 200 with the handler body.
  *
  * The client is a raw TLS/ALPN `h2` socket sending sequential requests on increasing odd stream
  * IDs, with a 5-second socket timeout and bounded frame reads.
  */
class H2RateLimitSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val FrameData = 0x0
  private val FrameHeaders = 0x1
  private val FrameSettings = 0x4
  private val FrameGoAway = 0x7
  private val FrameRstStream = 0x3
  private val FlagEndStream = 0x1
  private val FlagEndHeaders = 0x4

  private val clientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes("US-ASCII")

  private final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte])

  private final case class H2Response(
    status: Int,
    headers: Map[String, String],
    body: String,
    frames: List[RawFrame]
  )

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

  private def requestHeaderBlock(address: ServerAddress, xff: Option[String]): Array[Byte] = {
    val base = List(
      (":method", "GET"),
      (":scheme", "https"),
      (":path", "/"),
      (":authority", s"${address.host}:${address.port}")
    )
    val headers = base ++ xff.map(value => ("x-forwarded-for", value)).toList
    headers.map { case (name, value) => literalHeader(name, value) }.reduce(_ ++ _)
  }

  private def describe(frames: List[RawFrame]): String =
    frames
      .map(f =>
        s"type=0x${f.frameType.toHexString} stream=${f.streamId} flags=0x${f.flags.toHexString} len=${f.payload.length}"
      )
      .mkString("[", ", ", "]")

  /** Raw HTTP/2 client over one TLS connection. Streams are allocated sequentially as odd IDs and
    * one HPACK decoder persists across responses on the connection, matching the server encoder's
    * dynamic table.
    */
  private final class H2Client(out: OutputStream, in: DataInputStream) {
    private val decoder = new HpackDecoder()
    private var nextStreamId = 1

    def request(address: ServerAddress, xff: Option[String]): H2Response = {
      val streamId = nextStreamId
      nextStreamId += 2
      writeFrame(out, FrameHeaders, FlagEndHeaders | FlagEndStream, streamId, requestHeaderBlock(address, xff))
      out.flush()
      readResponse(streamId)
    }

    private def readResponse(streamId: Int): H2Response = {
      val frames = scala.collection.mutable.ListBuffer.empty[RawFrame]
      val headerPairs = scala.collection.mutable.ListBuffer.empty[(String, String)]
      val bodyChunks = scala.collection.mutable.ListBuffer.empty[Array[Byte]]
      var done = false
      var steps = 0
      while !done && steps < 128 do {
        val frame = readFrame(in)
        frames += frame
        steps += 1
        if frame.frameType == FrameGoAway then
          fail(s"server sent GOAWAY while waiting for stream $streamId: ${describe(frames.toList)}")
        if frame.streamId == streamId then {
          frame.frameType match {
            case FrameHeaders =>
              val decoded = decoder.decode(ByteBuffer.wrap(frame.payload)).assertSuccess
              headerPairs ++= decoded.map { case (name, value, _) => (name.toLowerCase, value) }
              if (frame.flags & FlagEndStream) != 0 then done = true
            case FrameData =>
              bodyChunks += frame.payload
              if (frame.flags & FlagEndStream) != 0 then done = true
            case FrameRstStream =>
              fail(s"server reset stream $streamId: ${describe(frames.toList)}")
            case _ => ()
          }
        }
      }
      assert(
        done,
        s"did not receive end of response on stream $streamId within bounded frame reads: ${describe(frames.toList)}"
      )
      val headers = headerPairs.toMap
      val status = headers
        .get(":status")
        .map(_.toInt)
        .getOrElse(fail(s"no :status header on stream $streamId: $headerPairs"))
      val bodyBytes = bodyChunks.foldLeft(Array.emptyByteArray)(_ ++ _)
      H2Response(status, headers, new String(bodyBytes, StandardCharsets.UTF_8), frames.toList)
    }
  }

  private def governanceConfig(trusted: List[Cidr] = Nil): HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .copy(maxConnections = 64, acceptorThreads = 1)
      .withPerIpGovernance(true)
      .withMaxConnectionsPerIp(100)
      .withAcceptRatePerIp(ratePerSec = 1000, burst = 1000)
      .withRequestRatePerIp(ratePerSec = 2, burst = 3)
      .withTrackedIpCap(1000)
      .withTrustedProxies(trusted)

  private def withTlsH2Server[A](config: HttpServerConfig, handler: RequestHandler)(body: ServerAddress => A): Unit = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val tlsConfig = TlsConfig.default.copy(
      keyStorePath = Some(keystorePath.toString),
      keyStorePassword = Some(password)
    )
    val cfg = config.withTls(tlsConfig).withHttp2(true)
    val _ = HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect(body(address)).mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .ensure(Eru.effect(Files.deleteIfExists(keystorePath)).attempt.map(_ => ()))
      .assertSuccess
    ()
  }

  private def withRawH2[A](address: ServerAddress)(script: H2Client => A): A = {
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
            out.flush()
            val in = new DataInputStream(tls.getInputStream)
            script(new H2Client(out, in))
          } finally Try(tls.close()): Unit
        case other =>
          fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
      }
    } finally Try(raw.close()): Unit
  }

  private def countingHandler(calls: AtomicInteger): RequestHandler = _ => {
    calls.incrementAndGet(): Unit
    Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("ok")))
  }

  test("HTTP/2 request rate: within burst 200, over-burst 429 with headers and no handler call") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler = countingHandler(calls)
    val cfg = governanceConfig()

    withTlsH2Server(cfg, handler) { address =>
      withRawH2(address) { client =>
        (1 to cfg.burstSizePerIp).foreach { i =>
          val response = client.request(address, None)
          assertEquals(response.status, 200, s"within-burst request $i must be 200, got ${response.status}")
          assertEquals(response.body, "ok", s"within-burst request $i must carry the handler body")
        }
        assertEquals(calls.get(), cfg.burstSizePerIp, "each within-burst request must invoke the handler")

        val rejected = (1 to 2).map { _ => client.request(address, None) }
        rejected.zipWithIndex.foreach { case (response, idx) =>
          assertEquals(
            response.status,
            429,
            s"over-burst request ${idx + 1} must be 429, got ${response.status}; " +
              s"body=${response.body}; handlerCalls=${calls.get()}; frames=${describe(response.frames)}"
          )
          assertEquals(response.headers.get("content-type"), Some("text/plain; charset=utf-8"))
          val retryAfter = response.headers
            .get("retry-after")
            .flatMap(_.toIntOption)
            .getOrElse(fail(s"missing or invalid Retry-After: ${response.headers}"))
          assert(retryAfter >= 1, s"Retry-After must be >= 1, got $retryAfter")
          val expectedBody = s"Too Many Requests - retry after ${retryAfter}s.\n"
          assertEquals(response.body, expectedBody)
          assertEquals(
            response.headers.get("content-length"),
            Some(expectedBody.getBytes(StandardCharsets.UTF_8).length.toString)
          )
          assertEquals(response.headers.get("x-ratelimit-limit"), Some(cfg.requestsPerSecondPerIp.toString))
          assertEquals(response.headers.get("x-ratelimit-remaining"), Some("0"))
          val reset = response.headers
            .get("x-ratelimit-reset")
            .flatMap(_.toLongOption)
            .getOrElse(fail(s"missing or invalid X-RateLimit-Reset: ${response.headers}"))
          val now = System.currentTimeMillis() / 1000L
          assert(
            reset >= now - 5 && reset <= now + retryAfter + 5,
            s"X-RateLimit-Reset $reset outside expected window around $now (Retry-After=$retryAfter)"
          )
          assert(
            !response.headers.contains("connection"),
            s"HTTP/2 429 must not carry a Connection header, got: ${response.headers.keys}"
          )
        }
        assertEquals(calls.get(), cfg.burstSizePerIp, "over-burst requests must not invoke the handler")
      }
    }
  }

  test("HTTP/2 XFF provenance: trusted proxy subject isolation and connection reuse after 429") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler = countingHandler(calls)
    val cfg = governanceConfig(trusted = List(Cidr.unsafeParse("127.0.0.0/8")))

    withTlsH2Server(cfg, handler) { address =>
      withRawH2(address) { client =>
        val firstIp = "1.2.3.4"
        (1 to cfg.burstSizePerIp).foreach { i =>
          val response = client.request(address, Some(firstIp))
          assertEquals(response.status, 200, s"within-burst XFF request $i must be 200, got ${response.status}")
          assertEquals(response.body, "ok")
        }
        assertEquals(calls.get(), cfg.burstSizePerIp, "each within-burst XFF request must invoke the handler")

        val exhausted = client.request(address, Some(firstIp))
        assertEquals(
          exhausted.status,
          429,
          s"exhausted XFF subject must be 429, got ${exhausted.status}; " +
            s"body=${exhausted.body}; handlerCalls=${calls.get()}"
        )
        assertEquals(calls.get(), cfg.burstSizePerIp, "rejected XFF-exhausted request must not invoke handler")

        val other = client.request(address, Some("5.6.7.8"))
        assertEquals(
          other.status,
          200,
          s"distinct XFF subject on the same connection must be 200, got ${other.status}; body=${other.body}"
        )
        assertEquals(other.body, "ok")
        assertEquals(calls.get(), cfg.burstSizePerIp + 1, "distinct XFF request must invoke handler once")
      }
    }
  }

  test("HTTP/2 control: below-limit requests return 200 with the handler body") {
    requireHostileMode()
    val calls = new AtomicInteger(0)
    val handler = countingHandler(calls)
    val cfg = governanceConfig()

    withTlsH2Server(cfg, handler) { address =>
      withRawH2(address) { client =>
        (1 to 2).foreach { i =>
          val response = client.request(address, None)
          assertEquals(response.status, 200, s"below-limit request $i must be 200, got ${response.status}")
          assertEquals(response.body, "ok", s"below-limit request $i must carry the handler body")
        }
        assertEquals(calls.get(), 2, "each below-limit request must invoke the handler")
      }
    }
  }
}
