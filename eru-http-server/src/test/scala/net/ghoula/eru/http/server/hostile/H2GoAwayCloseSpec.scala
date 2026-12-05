package net.ghoula.eru.http.server.hostile

import java.io.{DataInputStream, EOFException, OutputStream}
import java.net.{Socket, SocketException}
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.{SSLContext, SSLSocket, SSLSocketFactory}
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.h2.H2ErrorCode
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.server.*
import net.ghoula.eru.http.server.TestHelpers.*
import net.ghoula.eru.prelude.*

/** Raw-client tests for the peer GOAWAY close path.
  *
  * A peer sends GOAWAY and then a PING. The server must record the GOAWAY, answer with
  * GOAWAY(NoError), drain the queued input, and close cleanly. The client must see EOF, not RST,
  * and the server's GOAWAY must never echo the peer's code.
  */
class H2GoAwayCloseSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val handler: RequestHandler =
    _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("ok")))

  private def trustAllSocketFactory: SSLSocketFactory = {
    val trustAll = new javax.net.ssl.X509TrustManager {
      override def checkClientTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def checkServerTrusted(chain: Array[X509Certificate], authType: String): Unit = ()
      override def getAcceptedIssuers: Array[X509Certificate] = Array.empty
    }
    val ctx = SSLContext.getInstance("TLS")
    // scalafix:off DisableSyntax.null
    ctx.init(null, Array(trustAll), SecureRandom.getInstanceStrong)
    // scalafix:on DisableSyntax.null
    ctx.getSocketFactory
  }

  private val clientPreface = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes("US-ASCII")

  private final case class RawFrame(frameType: Int, flags: Int, streamId: Int, payload: Array[Byte])

  private def writeFrame(
    out: OutputStream,
    frameType: Int,
    flags: Int,
    streamId: Int,
    payload: Array[Byte]
  ): Unit = {
    val header = new Array[Byte](9)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType.toByte
    header(4) = flags.toByte
    header(5) = ((streamId >>> 24) & 0x7f).toByte
    header(6) = ((streamId >>> 16) & 0xff).toByte
    header(7) = ((streamId >>> 8) & 0xff).toByte
    header(8) = (streamId & 0xff).toByte
    out.write(header)
    out.write(payload)
  }

  private def readFrame(in: DataInputStream): RawFrame = {
    val header = new Array[Byte](9)
    in.readFully(header)
    val length = ((header(0) & 0xff) << 16) | ((header(1) & 0xff) << 8) | (header(2) & 0xff)
    val frameType = header(3) & 0xff
    val flags = header(4) & 0xff
    val streamId =
      ((header(5) & 0x7f) << 24) | ((header(6) & 0xff) << 16) | ((header(7) & 0xff) << 8) | (header(8) & 0xff)
    val payload = new Array[Byte](length)
    if length > 0 then in.readFully(payload)
    RawFrame(frameType, flags, streamId, payload)
  }

  private def withTlsH2Server[A](body: ServerAddress => Eru[HttpError, A]): Eru[HttpError, A] = {
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    val tlsConfig = TlsConfig.default.copy(
      keyStorePath = Some(keystorePath.toString),
      keyStorePassword = Some(password)
    )
    val cfg = HttpServerConfig.localhost
      .withPort(0)
      .withTls(tlsConfig)
      .copy(acceptorThreads = 1, enableHttp2 = true)

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap(body)
      }
      .ensure(Eru.effect(Files.deleteIfExists(keystorePath)).attempt.map(_ => ()))
  }

  private def sendGoawayAndPing(out: OutputStream, peerErrorCode: Int): Unit = {
    val goawayPayload = ByteBuffer.allocate(8).putInt(0).putInt(peerErrorCode).array()
    writeFrame(out, 0x7, 0, 0, goawayPayload)
    val pingData = Array[Byte]('h', '2', 's', 'p', 'e', 'c', 0, 0)
    writeFrame(out, 0x6, 0, 0, pingData)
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

  private def sendMidBodyRequest(out: OutputStream, host: String, port: Int): Unit = {
    val headers = Array.concat(
      literalHeader(":method", "POST"),
      literalHeader(":scheme", "https"),
      literalHeader(":path", "/"),
      literalHeader(":authority", s"$host:$port")
    )
    writeFrame(out, 0x1, 0x04, 1, headers) // HEADERS, END_HEADERS, no END_STREAM
    writeFrame(out, 0x0, 0, 1, Array[Byte]('x')) // DATA, no END_STREAM
  }

  private def runGoawayTest(
    host: String,
    port: Int,
    peerErrorCode: Int,
    script: OutputStream => Unit
  ): Unit = {
    val raw = new Socket(host, port)
    try {
      trustAllSocketFactory.createSocket(raw, host, port, true) match {
        case tls: SSLSocket =>
          try {
            val params = tls.getSSLParameters
            params.setApplicationProtocols(Array("h2"))
            tls.setSSLParameters(params)
            tls.setSoTimeout(5000)
            tls.startHandshake()

            val out = tls.getOutputStream
            out.write(clientPreface)
            writeFrame(out, 0x4, 0, 0, Array.emptyByteArray)
            script(out)
            out.flush()

            val in = new DataInputStream(tls.getInputStream)
            var frames = List.empty[RawFrame]
            var cleanEof = false
            while !cleanEof do {
              try frames = frames :+ readFrame(in)
              catch {
                case _: EOFException => cleanEof = true
                case e: SocketException => fail(s"expected clean EOF, got: ${e.getMessage}")
                case e: java.io.IOException => fail(s"expected clean EOF, got: ${e.getMessage}")
              }
            }

            assert(cleanEof, "expected a clean EOF")
            assert(!frames.exists(_.frameType == 0x3), s"server sent RST_STREAM: ${frames.map(_.frameType)}")
            val goaways = frames.filter(_.frameType == 0x7)
            assert(goaways.nonEmpty, s"server sent no GOAWAY; frames: ${frames.map(_.frameType)}")
            val serverCodes = goaways.map(f => ByteBuffer.wrap(f.payload, 4, 4).getInt)
            assert(
              serverCodes.forall(_ == H2ErrorCode.NoError.value),
              s"server GOAWAY carried a code other than NoError: $serverCodes"
            )
            if peerErrorCode != H2ErrorCode.NoError.value then {
              assert(!serverCodes.contains(peerErrorCode), s"server echoed peer code $peerErrorCode: $serverCodes")
            }
          } finally Try(tls.close()): Unit
        case other =>
          fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
      }
    } finally Try(raw.close()): Unit
  }

  test("unknown peer GOAWAY code closes cleanly and the server answers NoError") {
    requireHostileMode()
    withTlsH2Server { address =>
      Eru.effect {
        runGoawayTest(address.host, address.port, 0xffffffff, out => sendGoawayAndPing(out, 0xffffffff))
      }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
    }.assertSuccess
  }

  test("known peer GOAWAY code closes cleanly and the server answers NoError") {
    requireHostileMode()
    withTlsH2Server { address =>
      Eru.effect {
        runGoawayTest(
          address.host,
          address.port,
          H2ErrorCode.ProtocolError.value,
          out => sendGoawayAndPing(out, H2ErrorCode.ProtocolError.value)
        )
      }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
    }.assertSuccess
  }

  test("peer GOAWAY during the request body closes cleanly and the server answers NoError") {
    requireHostileMode()
    withTlsH2Server { address =>
      Eru.effect {
        runGoawayTest(
          address.host,
          address.port,
          0xffffffff,
          out => {
            sendMidBodyRequest(out, address.host, address.port)
            sendGoawayAndPing(out, 0xffffffff)
          }
        )
      }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
    }.assertSuccess
  }

  test("SETTINGS initial-window overflow produces GOAWAY(FLOW_CONTROL_ERROR)") {
    requireHostileMode()
    withTlsH2Server { address =>
      Eru.effect {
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
                writeFrame(out, 0x4, 0, 0, Array.emptyByteArray)

                val headers = Array.concat(
                  literalHeader(":method", "POST"),
                  literalHeader(":scheme", "https"),
                  literalHeader(":path", "/"),
                  literalHeader(":authority", s"${address.host}:${address.port}")
                )
                writeFrame(out, 0x1, 0x04, 1, headers)

                // Raise stream 1's send window to Int.MaxValue, then a SETTINGS delta of +1 overflows.
                writeFrame(out, 0x8, 0, 1, ByteBuffer.allocate(4).putInt(Int.MaxValue - 65535).array())
                writeFrame(out, 0x4, 0, 0, ByteBuffer.allocate(6).putShort(0x4).putInt(65536).array())
                out.flush()

                val in = new DataInputStream(tls.getInputStream)
                var frames = List.empty[RawFrame]
                var cleanEof = false
                while !cleanEof do {
                  try frames = frames :+ readFrame(in)
                  catch {
                    case _: EOFException => cleanEof = true
                    case e: SocketException => fail(s"expected EOF, got: ${e.getMessage}")
                    case e: java.io.IOException => fail(s"expected EOF, got: ${e.getMessage}")
                  }
                }

                assert(cleanEof, "expected a clean EOF")
                val goaways = frames.filter(_.frameType == 0x7)
                assert(goaways.nonEmpty, s"server sent no GOAWAY; frames: ${frames.map(_.frameType)}")
                val codes = goaways.map(f => ByteBuffer.wrap(f.payload, 4, 4).getInt)
                assert(
                  codes.contains(H2ErrorCode.FlowControlError.value),
                  s"expected FLOW_CONTROL_ERROR, got $codes"
                )
                val lastStreamIds = goaways.map(f => ByteBuffer.wrap(f.payload, 0, 4).getInt & 0x7fffffff)
                assert(
                  lastStreamIds.forall(id => id >= 0 && id <= 1),
                  s"GOAWAY last stream ID must not exceed the peer stream: $lastStreamIds"
                )
              } finally Try(tls.close()): Unit
            case other =>
              fail(s"expected an SSLSocket, got: ${other.getClass.getName}")
          }
        } finally Try(raw.close()): Unit
      }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
    }.assertSuccess
  }
}
