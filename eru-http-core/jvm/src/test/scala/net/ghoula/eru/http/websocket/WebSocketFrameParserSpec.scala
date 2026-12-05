package net.ghoula.eru.http.websocket

import munit.FunSuite

import java.io.ByteArrayInputStream
import java.nio.channels.Channels
import scala.concurrent.duration.*

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.TestHelpers.*

class WebSocketFrameParserSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def munitTimeout: Duration = 60.seconds

  private def createReader(bytes: Array[Byte]): BufferedSocketReader = {
    val channel = Channels.newChannel(new ByteArrayInputStream(bytes))
    new BufferedSocketReader(channel)
  }

  private def mask(data: Array[Byte], key: Array[Byte]): Array[Byte] = {
    val result = new Array[Byte](data.length)
    var i = 0
    while i < data.length do {
      result(i) = (data(i) ^ key(i & 3)).toByte
      i += 1
    }
    result
  }

  test("parseFrame parses unmasked text frame") {
    val payload = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val frame = Array[Byte](
      0x81.toByte, // FIN=1, opcode=1 (text)
      payload.length.toByte // No mask, length=5
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Text(text, fin) =>
        assert(fin)
        assertEquals(text, "hello")
      case _ => fail("Expected Text frame")
    }
  }

  test("parseFrame parses masked text frame") {
    val payload = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val maskKey = Array[Byte](0x37, 0xfa.toByte, 0x21, 0x3d)
    val maskedPayload = mask(payload, maskKey)

    val frame = Array[Byte](
      0x81.toByte, // FIN=1, opcode=1 (text)
      (0x80 | payload.length).toByte // Mask=1, length=5
    ) ++ maskKey ++ maskedPayload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = true)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Text(text, fin) =>
        assert(fin)
        assertEquals(text, "hello")
      case _ => fail("Expected Text frame")
    }
  }

  test("parseFrame parses binary frame") {
    val payload = Array[Byte](0x01, 0x02, 0x03, 0x04, 0x05)
    val frame = Array[Byte](
      0x82.toByte, // FIN=1, opcode=2 (binary)
      payload.length.toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Binary(data, fin) =>
        assert(fin)
        assertEquals(data.toArray.toList, payload.toList)
      case _ => fail("Expected Binary frame")
    }
  }

  test("parseFrame parses Close frame with code and reason") {
    val closeCode = 1000 // Normal closure
    val reason = "goodbye"
    val reasonBytes = reason.getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val payload = Array[Byte](
      ((closeCode >> 8) & 0xff).toByte,
      (closeCode & 0xff).toByte
    ) ++ reasonBytes

    val frame = Array[Byte](
      0x88.toByte, // FIN=1, opcode=8 (close)
      payload.length.toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Close(code, reasonOpt) =>
        assertEquals(code.map(_.value), Some(1000))
        assertEquals(reasonOpt, Some("goodbye"))
      case _ => fail("Expected Close frame")
    }
  }

  test("parseFrame parses Ping frame") {
    val payload = "ping".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val frame = Array[Byte](
      0x89.toByte, // FIN=1, opcode=9 (ping)
      payload.length.toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Ping(data) =>
        assertEquals(data.toArray.toList, payload.toList)
      case _ => fail("Expected Ping frame")
    }
  }

  test("parseFrame parses Pong frame") {
    val payload = "pong".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val frame = Array[Byte](
      0x8a.toByte, // FIN=1, opcode=10 (pong)
      payload.length.toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Pong(data) =>
        assertEquals(data.toArray.toList, payload.toList)
      case _ => fail("Expected Pong frame")
    }
  }

  test("parseFrame parses 16-bit extended payload length") {
    val payloadSize = 1000 // > 125, needs 16-bit extended length
    val payload = new Array[Byte](payloadSize)
    java.util.Arrays.fill(payload, 0x41.toByte) // 'A'

    val frame = Array[Byte](
      0x82.toByte, // FIN=1, opcode=2 (binary)
      126.toByte, // Extended 16-bit length
      ((payloadSize >> 8) & 0xff).toByte,
      (payloadSize & 0xff).toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 10000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Binary(data, _) =>
        assertEquals(data.length, payloadSize)
      case _ => fail("Expected Binary frame")
    }
  }

  test("parseFrame rejects frame when mask expected but not present") {
    val payload = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val frame = Array[Byte](
      0x81.toByte,
      payload.length.toByte // No mask bit
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = true)
    val err = result.assertFailure
    err match {
      case WebSocketError.ProtocolViolation(msg, _) =>
        assert(msg.contains("must be masked"))
      case _ => fail(s"Expected ProtocolViolation, got $err")
    }
  }

  test("parseFrame rejects frame when mask not expected but present") {
    val payload = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val maskKey = Array[Byte](0x37, 0xfa.toByte, 0x21, 0x3d)
    val maskedPayload = mask(payload, maskKey)

    val frame = Array[Byte](
      0x81.toByte,
      (0x80 | payload.length).toByte // Mask bit set
    ) ++ maskKey ++ maskedPayload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.ProtocolViolation(msg, _) =>
        assert(msg.contains("must not be masked"))
      case _ => fail(s"Expected ProtocolViolation, got $err")
    }
  }

  test("parseFrame rejects unknown opcode") {
    val frame = Array[Byte](
      0x83.toByte, // FIN=1, opcode=3 (reserved)
      0x00.toByte
    )

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.InvalidFrame(msg, _) =>
        assert(msg.contains("Unknown opcode"))
      case _ => fail(s"Expected InvalidFrame, got $err")
    }
  }

  test("parseFrame rejects RSV bits set") {
    val frame = Array[Byte](
      0xc1.toByte, // FIN=1, RSV1=1, opcode=1
      0x00.toByte
    )

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.InvalidFrame(msg, _) =>
        assert(msg.contains("RSV"))
      case _ => fail(s"Expected InvalidFrame, got $err")
    }
  }

  test("parseFrame rejects control frame with payload > 125 bytes") {
    val payload = new Array[Byte](126) // Too large for control frame
    java.util.Arrays.fill(payload, 0x00.toByte)

    val frame = Array[Byte](
      0x89.toByte, // Ping
      126.toByte, // Extended length
      0x00.toByte,
      126.toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.InvalidFrame(msg, _) =>
        assert(msg.contains("Control frame payload too large"))
      case _ => fail(s"Expected InvalidFrame, got $err")
    }
  }

  test("parseFrame rejects fragmented control frame") {
    val frame = Array[Byte](
      0x09.toByte, // FIN=0, opcode=9 (ping) - fragmented!
      0x00.toByte
    )

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.InvalidFrame(msg, _) =>
        assert(msg.contains("must not be fragmented"))
      case _ => fail(s"Expected InvalidFrame, got $err")
    }
  }

  test("parseFrame rejects payload exceeding maxPayloadSize") {
    val payloadSize = 1000
    val payload = new Array[Byte](payloadSize)
    java.util.Arrays.fill(payload, 0x41.toByte)

    val frame = Array[Byte](
      0x82.toByte,
      126.toByte,
      ((payloadSize >> 8) & 0xff).toByte,
      (payloadSize & 0xff).toByte
    ) ++ payload

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 500, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.MessageTooLarge(size, max) =>
        assertEquals(size, payloadSize.toLong)
        assertEquals(max, 500L)
      case _ => fail(s"Expected MessageTooLarge, got $err")
    }
  }

  test("parseFrame validates UTF-8 in text frames") {
    val invalidUtf8 = Array[Byte](0xc0.toByte, 0x80.toByte) // Invalid UTF-8 sequence

    val frame = Array[Byte](
      0x81.toByte, // FIN=1, text
      invalidUtf8.length.toByte
    ) ++ invalidUtf8

    val result = WebSocketFrameParser.parseFrame(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.InvalidUTF8(_) => () // Expected
      case _ => fail(s"Expected InvalidUTF8, got $err")
    }
  }

  test("parseMessage handles fragmented text message") {
    val part1 = "hello ".getBytes(java.nio.charset.StandardCharsets.UTF_8)
    val part2 = "world".getBytes(java.nio.charset.StandardCharsets.UTF_8)

    val frames = Array[Byte](
      0x01.toByte, // FIN=0, opcode=1 (text, start of fragmentation)
      part1.length.toByte
    ) ++ part1 ++ Array[Byte](
      0x80.toByte, // FIN=1, opcode=0 (continuation, final)
      part2.length.toByte
    ) ++ part2

    val result = WebSocketFrameParser.parseMessage(createReader(frames), 1000, expectMasked = false)
    val f = result.assertSuccess
    f match {
      case WebSocketFrame.Text(text, fin) =>
        assert(fin)
        assertEquals(text, "hello world")
      case _ => fail("Expected Text frame")
    }
  }

  test("parseMessage rejects continuation without preceding data frame") {
    val frame = Array[Byte](
      0x80.toByte, // FIN=1, opcode=0 (continuation)
      0x00.toByte
    )

    val result = WebSocketFrameParser.parseMessage(createReader(frame), 1000, expectMasked = false)
    val err = result.assertFailure
    err match {
      case WebSocketError.ProtocolViolation(msg, _) =>
        assert(msg.contains("continuation frame without preceding"))
      case _ => fail(s"Expected ProtocolViolation, got $err")
    }
  }

  private def appendFrame(
    out: java.io.ByteArrayOutputStream,
    opcode: Int,
    fin: Boolean,
    payload: Array[Byte]
  ): Unit = {
    out.write(if fin then 0x80 | opcode else opcode)
    out.write(payload.length)
    out.write(payload, 0, payload.length)
  }

  private def headerWith64BitLength(declaredLength: Long): Array[Byte] = {
    val header = new Array[Byte](10)
    header(0) = 0x82.toByte // FIN=1, opcode=2 (binary)
    header(1) = 127.toByte // 64-bit extended payload length
    var i = 0
    while i < 8 do {
      header(2 + i) = ((declaredLength >>> (8 * (7 - i))) & 0xff).toByte
      i += 1
    }
    header
  }

  test("parseMessage reassembles a fragmented text message with 100,000 one-byte continuation frames") {
    val frames = new java.io.ByteArrayOutputStream()
    appendFrame(frames, 0x1, fin = false, Array('a'.toByte))

    var i = 0
    while i < 100000 do {
      appendFrame(frames, 0x0, fin = i == 99999, Array('a'.toByte))
      i += 1
    }

    val result = WebSocketFrameParser.parseMessage(createReader(frames.toByteArray), 100001, expectMasked = false)
    result.assertSuccess match {
      case WebSocketFrame.Text(text, fin) =>
        assert(fin)
        assertEquals(text.length, 100001)
        assert(text.forall(_ == 'a'))
      case other => fail(s"Expected Text frame, got $other")
    }
  }

  test("parseMessageWithState resumes a 10 MB message across 100,000 interleaved pings") {
    val fragmentSize = 100
    val continuationCount = 100000
    val totalPayloadSize = fragmentSize * (continuationCount + 1)
    val expected = new Array[Byte](totalPayloadSize)
    val frames = new java.io.ByteArrayOutputStream(totalPayloadSize + continuationCount * 4)
    var position = 0

    def writeFragment(opcode: Int, fin: Boolean): Unit = {
      val payload = new Array[Byte](fragmentSize)
      var j = 0
      while j < fragmentSize do {
        val value = ((position + j) % 251).toByte
        payload(j) = value
        expected(position + j) = value
        j += 1
      }
      position += fragmentSize
      appendFrame(frames, opcode, fin, payload)
    }

    writeFragment(0x2, fin = false)
    appendFrame(frames, 0x9, fin = true, Array.emptyByteArray)

    var i = 0
    while i < continuationCount do {
      val finalFragment = i == continuationCount - 1
      writeFragment(0x0, fin = finalFragment)
      if !finalFragment then {
        appendFrame(frames, 0x9, fin = true, Array.emptyByteArray)
      }
      i += 1
    }

    val reader = createReader(frames.toByteArray)
    var state: Option[WebSocketFrameParser.FragmentationState] = None
    var controlCount = 0
    var message: Option[WebSocketFrame] = None

    while message.isEmpty do {
      WebSocketFrameParser
        .parseMessageWithState(reader, totalPayloadSize.toLong, expectMasked = false, state)
        .assertSuccess match {
        case WebSocketFrameParser.ParseResult.Message(frame) =>
          message = Some(frame)
        case WebSocketFrameParser.ParseResult.ControlFrame(WebSocketFrame.Ping(_), nextState) =>
          controlCount += 1
          state = nextState
        case other =>
          fail(s"Unexpected parse result: $other")
      }
    }

    assertEquals(controlCount, 100000)
    message.get match {
      case WebSocketFrame.Binary(data, fin) =>
        assert(fin)
        val actual = data.toArray
        assertEquals(actual.length, totalPayloadSize)
        assert(java.util.Arrays.equals(actual, expected))
      case other => fail(s"Expected Binary frame, got $other")
    }
  }

  test("parseMessage reassembles a fragmented binary message with many frames") {
    val frameCount = 10000
    val frames = new java.io.ByteArrayOutputStream()
    appendFrame(frames, 0x2, fin = false, Array(0x2a.toByte))

    var i = 0
    while i < frameCount do {
      appendFrame(frames, 0x0, fin = i == frameCount - 1, Array((i & 0xff).toByte))
      i += 1
    }

    val result =
      WebSocketFrameParser.parseMessage(createReader(frames.toByteArray), frameCount + 1L, expectMasked = false)
    result.assertSuccess match {
      case WebSocketFrame.Binary(data, fin) =>
        assert(fin)
        val bytes = data.toArray
        assertEquals(bytes.length, frameCount + 1)
        assertEquals(bytes(0), 0x2a.toByte)
        var j = 0
        while j < frameCount do {
          assertEquals(bytes(j + 1), (j & 0xff).toByte)
          j += 1
        }
      case other => fail(s"Expected Binary frame, got $other")
    }
  }

  test("parseFrame rejects a declared payload length above Int.MaxValue before reading") {
    val declaredLength = 1L << 31

    val result =
      WebSocketFrameParser.parseFrame(
        createReader(headerWith64BitLength(declaredLength)),
        Long.MaxValue,
        expectMasked = false
      )
    result.assertFailure match {
      case WebSocketError.MessageTooLarge(size, max) =>
        assertEquals(size, declaredLength)
        assertEquals(max, Int.MaxValue.toLong)
      case other => fail(s"Expected MessageTooLarge, got $other")
    }
  }

  test("parseMessage rejects a declared payload length above Int.MaxValue before reading") {
    val declaredLength = 1L << 32

    val result =
      WebSocketFrameParser.parseMessage(
        createReader(headerWith64BitLength(declaredLength)),
        Long.MaxValue,
        expectMasked = false
      )
    result.assertFailure match {
      case WebSocketError.MessageTooLarge(size, max) =>
        assertEquals(size, declaredLength)
        assertEquals(max, Int.MaxValue.toLong)
      case other => fail(s"Expected MessageTooLarge, got $other")
    }
  }
}
