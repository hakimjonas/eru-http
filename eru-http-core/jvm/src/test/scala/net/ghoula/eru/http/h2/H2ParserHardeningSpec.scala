package net.ghoula.eru.http.h2

import net.ghoula.eru.*
import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.prelude.*

/** Round-3 parser hardening: malformed HPACK blocks and illegal frame headers. */
class H2ParserHardeningSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  private val status200 = Array(0x88.toByte)

  private sealed trait Outcome[+A]
  private object Outcome {
    final case class Ok[A](value: A) extends Outcome[A]
    final case class H2(error: H2Error) extends Outcome[Nothing]
    final case class Other(error: Throwable) extends Outcome[Nothing]
  }

  private def receive(
    conn: H2ClientConnection
  ): Outcome[(List[(String, String)], Option[Array[Byte]])] =
    conn.receiveResponse(1, 1024).timeout(java.time.Duration.ofSeconds(2)).attempt.unsafeRunSync() match {
      case Result.Success(value) => Outcome.Ok(value)
      case Result.Failure(error) =>
        error match {
          case h2: H2Error => Outcome.H2(h2)
          case throwable: Throwable => Outcome.Other(throwable)
        }
    }

  private def withConnection(script: RawH2Server.Wire => Unit)(body: H2ClientConnection => Unit): Unit =
    RawH2Server.withServer(script) { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel).assertSuccess
        conn.sendRequest("GET", "/", "localhost").assertSuccess
        body(conn)
      } finally channel.close()
    }

  private def compressionFailure(block: Array[Byte], expected: String): Unit =
    withConnection(wire => wire.headers(1, block, endStream = true)) { conn =>
      receive(conn) match {
        case Outcome.H2(H2Error.CompressionError(message)) =>
          assert(message.toLowerCase.contains(expected.toLowerCase), message)
        case other => fail(s"expected COMPRESSION_ERROR containing '$expected', got $other")
      }
    }

  private def rawFrame(
    frameType: Byte,
    flags: Byte,
    streamIdBits: Int,
    payload: Array[Byte]
  ): Array[Byte] = {
    val header = new Array[Byte](H2Frame.HeaderSize)
    header(0) = ((payload.length >>> 16) & 0xff).toByte
    header(1) = ((payload.length >>> 8) & 0xff).toByte
    header(2) = (payload.length & 0xff).toByte
    header(3) = frameType
    header(4) = flags
    header(5) = ((streamIdBits >>> 24) & 0xff).toByte
    header(6) = ((streamIdBits >>> 16) & 0xff).toByte
    header(7) = ((streamIdBits >>> 8) & 0xff).toByte
    header(8) = (streamIdBits & 0xff).toByte
    header ++ payload
  }

  private def expectProtocolError(script: RawH2Server.Wire => Unit, expected: String): Unit =
    withConnection(script) { conn =>
      receive(conn) match {
        case Outcome.H2(error) =>
          assert(error.errorMessage.toLowerCase.contains(expected.toLowerCase), error.errorMessage)
        case other => fail(s"expected a connection error containing '$expected', got $other")
      }
    }

  test("HPACK: invalid Huffman padding is a compression error") {
    requireHostileMode()
    // literal without indexing, new name "x", Huffman value of one byte 0xFF (EOS prefix).
    compressionFailure(Array[Byte](0x00, 0x01, 'x', 0x81.toByte, 0xff.toByte), "huffman")
  }

  test("HPACK: an EOS symbol inside a Huffman string is a compression error") {
    requireHostileMode()
    // 32 one-bits: the 30-bit EOS followed by two padding bits.
    val block = Array[Byte](0x00, 0x01, 'x', 0x84.toByte) ++ Array.fill[Byte](4)(0xff.toByte)
    compressionFailure(block, "huffman")
  }

  test("HPACK: a dynamic table size update above the advertised limit is rejected") {
    requireHostileMode()
    // 001 prefix, value 4097 (max advertised is 4096).
    compressionFailure(Array[Byte](0x3f, 0xe2.toByte, 0x1f), "table")
  }

  test("HPACK: a dynamic table size update after a header field is rejected") {
    requireHostileMode()
    compressionFailure(status200 ++ Array[Byte](0x20), "beginning")
  }

  test("HPACK: index 0 is rejected") {
    requireHostileMode()
    compressionFailure(Array[Byte](0x80.toByte), "index 0")
  }

  test("HPACK: an overflowing string-length prefix is a compression error") {
    requireHostileMode()
    // Literal new name with an unterminated 7-bit varint length.
    val block = Array[Byte](0x00, 0x7f) ++ Array.fill[Byte](12)(0xff.toByte)
    compressionFailure(block, "integer")
  }

  test("framing: DATA on stream 0 is a connection error") {
    requireHostileMode()
    expectProtocolError(wire => wire.send(rawFrame(0x0, 0, 0, Array[Byte](0x61))), "stream 0")
  }

  test("framing: HEADERS on stream 0 is a connection error") {
    requireHostileMode()
    expectProtocolError(wire => wire.send(rawFrame(0x1, 0x4, 0, status200)), "stream 0")
  }

  test("framing: RST_STREAM on stream 0 is a connection error") {
    requireHostileMode()
    expectProtocolError(wire => wire.send(rawFrame(0x3, 0, 0, Array.fill[Byte](4)(0))), "stream 0")
  }

  test("framing: PRIORITY on stream 0 is a connection error") {
    requireHostileMode()
    expectProtocolError(wire => wire.send(rawFrame(0x2, 0, 0, Array.fill[Byte](5)(0))), "stream 0")
  }

  test("framing: WINDOW_UPDATE on stream 0 is legal") {
    requireHostileMode()
    withConnection { wire =>
      wire.send(rawFrame(0x8, 0, 0, Array[Byte](0, 0, 0, 1)))
      wire.headers(1, status200, endStream = true)
    } { conn =>
      receive(conn) match {
        case Outcome.Ok((headers, _)) => assert(headers.exists(_._1 == ":status"))
        case other => fail(s"WINDOW_UPDATE on stream 0 must be legal, got $other")
      }
    }
  }

  test("framing: PRIORITY on a stream is ignored") {
    requireHostileMode()
    withConnection { wire =>
      wire.send(rawFrame(0x2, 0, 1, Array.fill[Byte](5)(0)))
      wire.headers(1, status200, endStream = true)
    } { conn =>
      receive(conn) match {
        case Outcome.Ok(_) => ()
        case other => fail(s"PRIORITY must be ignored, got $other")
      }
    }
  }

  test("framing: the reserved bit in a frame header is ignored") {
    requireHostileMode()
    withConnection { wire =>
      // HEADERS on stream 1 with the reserved bit set (0x80000001); END_STREAM | END_HEADERS.
      wire.send(rawFrame(0x1, 0x5, 0x80000001, status200))
    } { conn =>
      receive(conn) match {
        case Outcome.Ok((headers, _)) => assert(headers.exists(_._1 == ":status"))
        case other => fail(s"the reserved bit must be ignored, got $other")
      }
    }
  }

  test("framing: an unsolicited SETTINGS ACK is ignored") {
    requireHostileMode()
    withConnection { wire =>
      wire.send(rawFrame(0x4, 0x1, 0, Array.emptyByteArray))
      wire.headers(1, status200, endStream = true)
    } { conn =>
      receive(conn) match {
        case Outcome.Ok(_) => ()
        case other => fail(s"an unsolicited SETTINGS ACK must be ignored, got $other")
      }
    }
  }

  test("framing: a SETTINGS ACK storm is bounded by cheap O(1) handling") {
    // An ACK sets a flag and writes nothing, so it does not need the non-ACK SETTINGS budget.
    requireHostileMode()
    withConnection { wire =>
      (1 to 500).foreach(_ => wire.send(rawFrame(0x4, 0x1, 0, Array.emptyByteArray)))
      wire.headers(1, status200, endStream = true)
    } { conn =>
      receive(conn) match {
        case Outcome.Ok(_) => ()
        case other => fail(s"an ACK storm must not fail the connection, got $other")
      }
    }
  }
}
