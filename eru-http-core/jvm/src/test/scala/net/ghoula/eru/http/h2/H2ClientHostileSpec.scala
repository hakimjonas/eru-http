package net.ghoula.eru.http.h2

import java.nio.ByteBuffer
import java.time.Duration

import net.ghoula.eru.*
import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.{Chunk, ChunkStream, HttpError}
import net.ghoula.eru.prelude.*

/** Adversarial server behaviour against the HTTP/2 client.
  *
  * Each test drives a raw TLS server through [[RawH2Server]] and asserts the client's response. A
  * case that exposed a defect is noted in the test name or comment; the rest are regression guards.
  */
class H2ClientHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  private val status200 = Array(0x88.toByte) // HPACK static-table index 8: :status: 200
  private val contentType = Array(0x9f.toByte) // HPACK static-table index 31: content-type

  private sealed trait Outcome[+A]
  private object Outcome {
    final case class Ok[A](value: A) extends Outcome[A]
    final case class H2(error: H2Error) extends Outcome[Nothing]
    final case class Http(error: HttpError) extends Outcome[Nothing]
    final case class Other(error: Throwable) extends Outcome[Nothing]
  }

  private def receive(
    conn: H2ClientConnection,
    sid: Int,
    limit: Long = 1024L
  ): Outcome[(List[(String, String)], Option[Array[Byte]])] =
    conn.receiveResponse(sid, limit).timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(value) => Outcome.Ok(value)
      case Result.Failure(error) =>
        error match {
          case h2: H2Error => Outcome.H2(h2)
          case throwable: Throwable => Outcome.Other(throwable)
        }
    }

  private def receiveStreaming(
    conn: H2ClientConnection,
    sid: Int,
    limit: Long = 1024L
  ): Outcome[(List[(String, String)], Option[ChunkStream])] =
    conn.receiveResponseStreaming(sid, limit).timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(value) => Outcome.Ok(value)
      case Result.Failure(error) =>
        error match {
          case h2: H2Error => Outcome.H2(h2)
          case throwable: Throwable => Outcome.Other(throwable)
        }
    }

  private def pull(stream: ChunkStream): Outcome[Option[(Chunk, ChunkStream)]] =
    stream.pull.timeout(Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(value) => Outcome.Ok(value)
      case Result.Failure(error) =>
        error match {
          case http: HttpError => Outcome.Http(http)
          case throwable: Throwable => Outcome.Other(throwable)
        }
    }

  private def withConnection(
    settings: H2Settings = H2Settings.default
  )(script: RawH2Server.Wire => Unit)(
    body: (H2ClientConnection, RawH2Server.Handle) => Unit
  ): Unit =
    RawH2Server.withServer(script) { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel, settings).assertSuccess
        conn.sendRequest("GET", "/", "localhost").assertSuccess
        body(conn, handle)
      } finally channel.close()
    }

  private def headerBlock(headers: List[(String, String)]): Array[Byte] = {
    val encoder = HpackEncoder()
    val buffer = ByteBuffer.allocate(4096)
    val _ = encoder.encode(headers, buffer).assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  private def rawFrame(frameType: Byte, flags: Byte, streamId: Int, payload: Array[Byte]): Array[Byte] = {
    val header = new Array[Byte](H2Frame.HeaderSize)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType
    header(4) = flags
    header(8) = (streamId & 0xff).toByte
    header ++ payload
  }

  test("DATA after END_STREAM is rejected and produces no response") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "ok".getBytes("UTF-8"), endStream = true)
      wire.data(1, "late".getBytes("UTF-8"), endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.Ok((_, Some(body))) => assertEquals(new String(body, "UTF-8"), "ok")
        case other => fail(s"expected the first response, got $other")
      }
      val second = conn.sendRequest("GET", "/", "localhost").assertSuccess
      receive(conn, second) match {
        case Outcome.H2(H2Error.StreamStateViolation(1, _)) => ()
        case other => fail(s"expected STREAM_CLOSED for DATA after END_STREAM, got $other")
      }
    }
  }

  test("HEADERS on a closed stream is rejected") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "ok".getBytes("UTF-8"), endStream = true)
      wire.headers(1, status200, endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.Ok(_) => ()
        case other => fail(s"expected the first response, got $other")
      }
      val second = conn.sendRequest("GET", "/", "localhost").assertSuccess
      receive(conn, second) match {
        case Outcome.H2(H2Error.StreamStateViolation(1, _)) => ()
        case other => fail(s"expected STREAM_CLOSED for HEADERS on a closed stream, got $other")
      }
    }
  }

  test("RST_STREAM for the target stream mid-body fails with a stream error") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "part".getBytes("UTF-8"), endStream = false)
      wire.rst(1, H2ErrorCode.Cancel)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.StreamError(1, H2ErrorCode.Cancel, _)) => ()
        case other => fail(s"expected CANCEL for the target stream, got $other")
      }
    }
  }

  test("a header block split across CONTINUATION frames is assembled") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false, endHeaders = false)
      wire.continuation(1, contentType, endHeaders = true)
      wire.data(1, "ok".getBytes("UTF-8"), endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.Ok((headers, Some(body))) =>
          assert(headers.exists(_._1 == "content-type"), s"CONTINUATION block was dropped: $headers")
          assertEquals(new String(body, "UTF-8"), "ok")
        case other => fail(s"expected the assembled response, got $other")
      }
    }
  }

  test("CONTINUATION interleaved with another stream's frame is a connection error") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false, endHeaders = false)
      wire.data(3, "x".getBytes("UTF-8"), endStream = false)
      wire.continuation(1, contentType, endHeaders = true)
    } { (conn, _) =>
      val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.toLowerCase.contains("continuation") || message.toLowerCase.contains("interleaved"), message)
        case other => fail(s"expected PROTOCOL_ERROR for interleaved CONTINUATION, got $other")
      }
    }
  }

  test("a SETTINGS flood is bounded") {
    requireHostileMode()
    withConnection() { wire =>
      (1 to 55).foreach(_ => wire.settings())
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ConnectionError(H2ErrorCode.EnhanceYourCalm, _)) => ()
        case other => fail(s"expected ENHANCE_YOUR_CALM for a SETTINGS flood, got $other")
      }
    }
  }

  test("a PING flood is bounded") {
    requireHostileMode()
    withConnection() { wire =>
      (1 to 25).foreach(i => wire.send(H2FrameCodec.pingFrame(Array.fill[Byte](8)(i.toByte))))
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ConnectionError(H2ErrorCode.EnhanceYourCalm, _)) => ()
        case other => fail(s"expected ENHANCE_YOUR_CALM for a PING flood, got $other")
      }
    }
  }

  test("a frame larger than the advertised maxFrameSize is rejected as a protocol error") {
    requireHostileMode()
    withConnection() { wire =>
      wire.data(1, new Array[Byte](20000), endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.InvalidFrame(_, _)) => ()
        case Outcome.H2(H2Error.ProtocolViolation(_, H2ErrorCode.ProtocolError)) => ()
        case other => fail(s"expected a frame-size protocol error, got $other")
      }
    }
  }

  test("a peer exceeding the connection receive window is a flow-control violation") {
    requireHostileMode()
    val settings = H2Settings.create(initialWindowSize = 100).assertSuccess
    withConnection(settings) { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, new Array[Byte](200), endStream = false)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.FlowControlViolation(0, _)) => ()
        case other => fail(s"expected a connection flow-control violation, got $other")
      }
    }
  }

  test("a decoded header list larger than maxHeaderListSize is rejected") {
    requireHostileMode()
    val settings = H2Settings.create(maxHeaderListSize = 100).assertSuccess
    withConnection(settings) { wire =>
      val encoder = HpackEncoder()
      val buffer = ByteBuffer.allocate(4096)
      val _ = encoder.encode(List(("x-overlong", "v" * 400)), buffer).assertSuccess
      buffer.flip()
      val block = new Array[Byte](buffer.remaining)
      buffer.get(block)
      wire.headers(1, block, endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.Ok((headers, _)) => fail(s"the oversized header list was accepted: $headers")
        case Outcome.H2(_) => ()
        case other => fail(s"expected a header-list failure, got $other")
      }
    }
  }

  test("GOAWAY mid-body fails the response") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "part".getBytes("UTF-8"), endStream = false)
      wire.goAway(0, H2ErrorCode.NoError)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ConnectionError(_, Some(message))) =>
          assert(message.contains("GOAWAY"), message)
        case other => fail(s"expected GOAWAY to fail the response, got $other")
      }
    }
  }

  test("a new locally-initiated stream after GOAWAY is refused") {
    requireHostileMode()
    withConnection() { wire =>
      wire.goAway(0, H2ErrorCode.NoError)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(_: H2Error.ConnectionError) => ()
        case other => fail(s"expected GOAWAY to fail the response, got $other")
      }
      conn.sendRequest("GET", "/", "localhost").attempt.unsafeRunSync() match {
        case Result.Failure(H2Error.ConnectionError(H2ErrorCode.RefusedStream, _)) => ()
        case other => fail(s"expected a new stream after GOAWAY to be refused, got $other")
      }
    }
  }

  test("response trailers complete the response with the initial headers and body") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, headerBlock(List(("x-trailer", "v"))), endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.Ok((headers, Some(body))) =>
          assert(headers.exists(_._1 == ":status"), s"initial headers lost: $headers")
          assertEquals(new String(body, "UTF-8"), "body")
        case other => fail(s"expected the initial headers and body across trailers, got $other")
      }
    }
  }

  test("server SETTINGS with ENABLE_PUSH is rejected") {
    requireHostileMode()
    withConnection() { wire =>
      wire.settings(List(SettingsEntry(H2Frame.SettingsParam.EnablePush, 1)))
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.contains("ENABLE_PUSH"), message)
        case other => fail(s"expected ENABLE_PUSH from a server to be rejected, got $other")
      }
    }
  }

  test("server SETTINGS with an out-of-range initial window is rejected") {
    requireHostileMode()
    withConnection() { wire =>
      wire.settings(List(SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, -1)))
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(_: H2Error.SettingsError) => ()
        case other => fail(s"expected an invalid initial window to be rejected, got $other")
      }
    }
  }

  test("server SETTINGS with a max frame below 16384 is rejected") {
    requireHostileMode()
    withConnection() { wire =>
      wire.settings(List(SettingsEntry(H2Frame.SettingsParam.MaxFrameSize, 100)))
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(_: H2Error.SettingsError) => ()
        case other => fail(s"expected an invalid max frame size to be rejected, got $other")
      }
    }
  }

  test("WINDOW_UPDATE with a zero increment is rejected") {
    requireHostileMode()
    withConnection() { wire =>
      wire.send(rawFrame(0x08, 0, 0, Array[Byte](0, 0, 0, 0)))
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.contains("WINDOW_UPDATE"), message)
        case other => fail(s"expected a zero WINDOW_UPDATE to be rejected, got $other")
      }
    }
  }

  test("WINDOW_UPDATE on a closed stream is ignored") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = true)
      wire.windowUpdate(1, 10)
      wire.headers(3, status200, endStream = true)
    } { (conn, _) =>
      val second = conn.sendRequest("GET", "/", "localhost").assertSuccess
      receive(conn, 1) match {
        case Outcome.Ok(_) => ()
        case other => fail(s"expected the first response, got $other")
      }
      receive(conn, second) match {
        case Outcome.Ok((headers, _)) =>
          assert(headers.exists(_._1 == ":status"), s"expected a response on the new stream, got $headers")
        case other => fail(s"expected a closed-stream WINDOW_UPDATE to be ignored, got $other")
      }
    }
  }

  test("DATA padding that consumes the payload is rejected") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.send(rawFrame(0x0, 0x8, 1, Array[Byte](4, 'a', 'b', 'c')))
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, _)) =>
          assert(message.contains("Padding"), message)
        case other => fail(s"expected invalid DATA padding to be rejected, got $other")
      }
    }
  }

  test("unknown frame types are ignored") {
    requireHostileMode()
    withConnection() { wire =>
      wire.send(rawFrame(0x0b, 0, 0, Array.emptyByteArray))
      wire.headers(1, status200, endStream = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.Ok((headers, _)) =>
          assert(headers.exists(_._1 == ":status"), s"unknown frame broke the response: $headers")
        case other => fail(s"expected an unknown frame to be ignored, got $other")
      }
    }
  }

  test("a split trailer block with a pseudo-header in its CONTINUATION is rejected") {
    requireHostileMode()
    val regular = headerBlock(List(("x-trailer", "value")))
    val pseudo = headerBlock(List((":path", "/evil")))
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, regular, endStream = true, endHeaders = false)
      wire.continuation(1, pseudo, endHeaders = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.contains("Pseudo-header"), message)
        case other => fail(s"expected PROTOCOL_ERROR for a pseudo-header trailer, got $other")
      }
    }
  }

  test("a frame interleaved in a split trailer block is a connection protocol error") {
    requireHostileMode()
    val trailer = headerBlock(List(("x-trailer", "value")))
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, trailer.take(trailer.length / 2), endStream = true, endHeaders = false)
      wire.data(3, "x".getBytes("UTF-8"), endStream = false)
      wire.continuation(1, trailer.drop(trailer.length / 2), endHeaders = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.toLowerCase(java.util.Locale.ROOT).contains("interleaved"), message)
        case other => fail(s"expected PROTOCOL_ERROR for an interleaved trailer frame, got $other")
      }
    }
  }

  test("a wrong-stream CONTINUATION during a split trailer block is rejected") {
    requireHostileMode()
    val trailer = headerBlock(List(("x-trailer", "value")))
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, trailer, endStream = true, endHeaders = false)
      wire.continuation(3, Array(0x88.toByte), endHeaders = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.contains("CONTINUATION"), message)
        case other => fail(s"expected PROTOCOL_ERROR for a wrong-stream CONTINUATION, got $other")
      }
    }
  }

  test("a split trailer block without END_STREAM is rejected") {
    requireHostileMode()
    val trailer = headerBlock(List(("x-trailer", "value")))
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, trailer.take(trailer.length / 2), endStream = false, endHeaders = false)
      wire.continuation(1, trailer.drop(trailer.length / 2), endHeaders = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.contains("without END_STREAM"), message)
        case other => fail(s"expected PROTOCOL_ERROR for a trailer without END_STREAM, got $other")
      }
    }
  }

  test("a single-frame trailer block with a pseudo-header is rejected") {
    requireHostileMode()
    val trailer = headerBlock(List(("x-trailer", "value"), (":path", "/evil")))
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, trailer, endStream = true, endHeaders = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
          assert(message.contains("Pseudo-header"), message)
        case other => fail(s"expected PROTOCOL_ERROR for a pseudo-header trailer, got $other")
      }
    }
  }

  test("a split trailer block exceeding maxHeaderListSize fails without completing the response") {
    requireHostileMode()
    val settings = H2Settings.create(maxHeaderListSize = 100).assertSuccess
    withConnection(settings) { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "body".getBytes("UTF-8"), endStream = false)
      wire.headers(1, new Array[Byte](60), endStream = true, endHeaders = false)
      wire.continuation(1, new Array[Byte](60), endHeaders = true)
    } { (conn, _) =>
      receive(conn, 1) match {
        case Outcome.H2(H2Error.ProtocolViolation(message, H2ErrorCode.EnhanceYourCalm)) =>
          assert(message.contains("maxHeaderListSize"), message)
        case other => fail(s"expected ENHANCE_YOUR_CALM for an oversized trailer block, got $other")
      }
    }
  }

  test("streaming pull fails with a connection flow-control violation before payload or credit") {
    requireHostileMode()
    val settings = H2Settings.create(initialWindowSize = 100).assertSuccess
    RawH2Server.withInteractiveServer() { (wire, _) =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, new Array[Byte](200), endStream = false)
    } { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel, settings).assertSuccess
        assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
        receiveStreaming(conn, 1) match {
          case Outcome.Ok((_, Some(stream))) =>
            pull(stream) match {
              case Outcome.Http(HttpError.ProtocolError(message, _)) =>
                assert(message.contains("flow control error"), message)
                assert(message.contains("connection window"), message)
              case other => fail(s"expected a mapped connection flow-control error, got $other")
            }
          case other => fail(s"expected response headers, got $other")
        }
        assertEquals(handle.observedFrames.collect { case update: WindowUpdateFrame => update }, Nil)
      } finally channel.close()
    }
  }

  test("streaming pull fails with a stream flow-control violation before payload or credit") {
    requireHostileMode()
    RawH2Server.withInteractiveServer(
      initialServerSettings = List(SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, 100))
    ) { (wire, _) =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, new Array[Byte](200), endStream = false)
    } { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel).assertSuccess
        assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
        receiveStreaming(conn, 1) match {
          case Outcome.Ok((_, Some(stream))) =>
            pull(stream) match {
              case Outcome.Http(HttpError.ProtocolError(message, _)) =>
                assert(message.contains("flow control error"), message)
                assert(message.contains("window is 100"), message)
              case other => fail(s"expected a mapped stream flow-control error, got $other")
            }
          case other => fail(s"expected response headers, got $other")
        }
        assertEquals(handle.observedFrames.collect { case update: WindowUpdateFrame => update }, Nil)
      } finally channel.close()
    }
  }

  test("streaming pull fails on RST_STREAM mid-body and caches the terminal failure") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "part".getBytes("UTF-8"), endStream = false)
      wire.rst(1, H2ErrorCode.Cancel)
    } { (conn, _) =>
      val stream = receiveStreaming(conn, 1) match {
        case Outcome.Ok((_, Some(value))) => value
        case other => fail(s"expected a live stream, got $other")
      }
      val rest = pull(stream) match {
        case Outcome.Ok(Some((chunk, continuation))) =>
          assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "part")
          continuation
        case other => fail(s"expected the first chunk, got $other")
      }
      val firstFailure = pull(rest)
      firstFailure match {
        case Outcome.Http(HttpError.ProtocolError(message, _)) =>
          assert(message.contains("stream 1 error"), message)
          assert(message.contains("Cancel"), message)
        case other => fail(s"expected a mapped stream error, got $other")
      }
      assertEquals(pull(rest), firstFailure)
    }
  }

  test("streaming pull fails on GOAWAY mid-body and caches the terminal failure") {
    requireHostileMode()
    withConnection() { wire =>
      wire.headers(1, status200, endStream = false)
      wire.data(1, "part".getBytes("UTF-8"), endStream = false)
      wire.goAway(1, H2ErrorCode.NoError)
    } { (conn, _) =>
      val stream = receiveStreaming(conn, 1) match {
        case Outcome.Ok((_, Some(value))) => value
        case other => fail(s"expected a live stream, got $other")
      }
      val rest = pull(stream) match {
        case Outcome.Ok(Some((chunk, continuation))) =>
          assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "part")
          continuation
        case other => fail(s"expected the first chunk, got $other")
      }
      val firstFailure = pull(rest)
      firstFailure match {
        case Outcome.Http(HttpError.ProtocolError(message, _)) =>
          assert(message.contains("GOAWAY"), message)
        case other => fail(s"expected a mapped GOAWAY failure, got $other")
      }
      assertEquals(pull(rest), firstFailure)
    }
  }
}
