package net.ghoula.eru.http.h2

import java.nio.ByteBuffer
import java.time.Duration

import net.ghoula.eru.*
import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase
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
        handle.signalRequestSent()
        body(conn, handle)
      } finally channel.close()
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
}
