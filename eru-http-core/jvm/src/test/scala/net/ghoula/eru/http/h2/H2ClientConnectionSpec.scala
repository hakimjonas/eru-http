package net.ghoula.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}

import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.prelude.*
import net.ghoula.eru.{EruRuntime, Result}

/** Tests for HTTP/2 client connection. */
class H2ClientConnectionSpec extends FunSuite {

  // Runtime needed for H2ClientConnection/H2Stream creation
  given EruRuntime = EruRuntime.shared

  // ============================================================================
  // Mock Channel for Testing
  // ============================================================================

  /** A mock channel that allows us to control what's read and capture what's written. */
  class MockChannel extends WritableByteChannel with ReadableByteChannel {
    private val writtenData = scala.collection.mutable.ArrayBuffer[Byte]()
    private var readData: Array[Byte] = Array.empty
    private var readOffset = 0
    private var _isOpen = true

    def setReadData(data: Array[Byte]): Unit = {
      readData = data
      readOffset = 0
    }

    def getWrittenData: Array[Byte] = writtenData.toArray

    override def read(dst: ByteBuffer): Int = {
      if readOffset >= readData.length then {
        -1 // EOF
      } else {
        val available = readData.length - readOffset
        val toRead = math.min(available, dst.remaining)
        dst.put(readData, readOffset, toRead)
        readOffset += toRead
        toRead
      }
    }

    override def write(src: ByteBuffer): Int = {
      val bytes = new Array[Byte](src.remaining)
      src.get(bytes)
      writtenData ++= bytes
      bytes.length
    }

    override def isOpen: Boolean = _isOpen

    override def close(): Unit = _isOpen = false
  }

  private val status200Block = Array(0x88.toByte)

  private def encodeHeaderBlock(headers: List[(String, String)]): Array[Byte] = {
    val buffer = ByteBuffer.allocate(4096)
    val _ = new HpackEncoder().encode(headers, buffer).assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  private def encodeHeaderChunks(chunks: List[List[(String, String)]]): List[Array[Byte]] = {
    val encoder = new HpackEncoder()
    chunks.map { headers =>
      val buffer = ByteBuffer.allocate(4096)
      val _ = encoder.encode(headers, buffer).assertSuccess
      buffer.flip()
      val block = new Array[Byte](buffer.remaining)
      buffer.get(block)
      block
    }
  }

  private def encodeFrames(frames: List[H2ParsedFrame]): Array[Byte] = {
    val encoded = frames.map(H2FrameCodec.encode)
    val buffer = ByteBuffer.allocate(encoded.map(_.remaining).sum)
    encoded.foreach(buffer.put)
    buffer.flip()
    val bytes = new Array[Byte](buffer.remaining)
    buffer.get(bytes)
    bytes
  }

  // ============================================================================
  // Connection Creation
  // ============================================================================

  test("H2ClientConnection creates with default settings") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    assertEquals(conn.connection.isClient, true)
    assertEquals(conn.connection.activeStreamCount.assertSuccess, 0)
  }

  test("H2ClientConnection creates with custom settings") {
    val channel = new MockChannel()
    val settings = H2Settings.client(maxConcurrentStreams = 50).assertSuccess
    val conn = H2ClientConnection(channel, settings).assertSuccess

    assertEquals(conn.connection.localSettings.maxConcurrentStreams, 50)
  }

  test("H2ClientConnection advertises ENABLE_PUSH=0") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel, H2Settings.default).assertSuccess

    assertEquals(conn.connection.localSettings.enablePush, false)

    conn.sendConnectionPreface().assertSuccess
    val written = channel.getWrittenData
    val settingsBuffer = ByteBuffer.wrap(written.drop(H2Frame.ConnectionPreface.length))
    H2FrameCodec.parseFrame(settingsBuffer).assertSuccess match {
      case settings: SettingsFrame =>
        assert(
          settings.settings.contains(SettingsEntry(H2Frame.SettingsParam.EnablePush, 0)),
          s"SETTINGS must carry ENABLE_PUSH=0, got ${settings.settings}"
        )
      case other => fail(s"expected a SETTINGS frame, got ${other.getClass.getSimpleName}")
    }
  }

  test("completed responses beyond maxConcurrentStreams fail the connection") {
    val channel = new MockChannel()
    val settings = H2Settings.client(maxConcurrentStreams = 1).assertSuccess
    val conn = H2ClientConnection(channel, settings).assertSuccess

    // Reserve streams 1 (target), 3, and 5 so the peer's responses target streams the client owns.
    conn.sendRequest("GET", "/", "localhost").assertSuccess
    conn.sendRequest("GET", "/", "localhost").assertSuccess
    conn.sendRequest("GET", "/", "localhost").assertSuccess

    // HPACK static-table index 8 is `:status: 200`.
    val status200 = Array(0x88.toByte)
    val encoded = List(3, 5)
      .map(sid => H2FrameCodec.headersFrame(sid, status200, endStream = true, endHeaders = true))
      .map(H2FrameCodec.encode)
    val buffer = ByteBuffer.allocate(encoded.map(_.remaining).sum)
    encoded.foreach(buffer.put)
    buffer.flip()
    val data = new Array[Byte](buffer.remaining)
    buffer.get(data)
    channel.setReadData(data)

    conn.receiveResponse(1, 1024).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ConnectionError(H2ErrorCode.EnhanceYourCalm, _)) => ()
      case other => fail(s"expected the completed-response bound to fail the connection, got: $other")
    }
  }

  // ============================================================================
  // Request body framing
  // ============================================================================

  private def parseFrames(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val frames = List.newBuilder[H2ParsedFrame]
    while buffer.hasRemaining do {
      frames += H2FrameCodec.parseFrame(buffer).assertSuccess
    }
    frames.result()
  }

  test("sendRequest with an empty body array sets END_STREAM on HEADERS and sends no DATA") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    val streamId = conn.sendRequest("POST", "/", "localhost", body = Some(Array.emptyByteArray)).assertSuccess
    assertEquals(streamId, 1)

    parseFrames(channel.getWrittenData) match {
      case List(headers: HeadersFrame) =>
        assertEquals(headers.streamId, 1)
        assert(headers.isEndStream, "HEADERS must carry END_STREAM for a present-but-empty body")
        assert(headers.isEndHeaders, "HEADERS must carry END_HEADERS")
      case other =>
        fail(s"expected exactly one HEADERS frame, got ${other.map(_.getClass.getSimpleName)}")
    }
  }

  test("sendRequest with no body sets END_STREAM on HEADERS and sends no DATA") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    val streamId = conn.sendRequest("POST", "/", "localhost", body = None).assertSuccess
    assertEquals(streamId, 1)

    parseFrames(channel.getWrittenData) match {
      case List(headers: HeadersFrame) =>
        assertEquals(headers.streamId, 1)
        assert(headers.isEndStream, "HEADERS must carry END_STREAM when body is None")
        assert(headers.isEndHeaders, "HEADERS must carry END_HEADERS")
      case other =>
        fail(s"expected exactly one HEADERS frame, got ${other.map(_.getClass.getSimpleName)}")
    }
  }

  test("sendRequest with a non-empty body sends DATA after open HEADERS") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val payload = "hello".getBytes("UTF-8")

    val streamId = conn.sendRequest("POST", "/", "localhost", body = Some(payload)).assertSuccess
    assertEquals(streamId, 1)

    parseFrames(channel.getWrittenData) match {
      case List(initial: HeadersFrame, data: DataFrame) =>
        assertEquals(initial.streamId, 1)
        assert(!initial.isEndStream, "HEADERS must not carry END_STREAM when DATA follows")
        assert(initial.isEndHeaders, "HEADERS must carry END_HEADERS")
        assertEquals(data.streamId, 1)
        assert(data.data.sameElements(payload), "DATA payload mismatch")
        assert(data.isEndStream, "final DATA must carry END_STREAM")
      case other =>
        fail(s"expected HEADERS and DATA frames, got ${other.map(_.getClass.getSimpleName)}")
    }
  }

  test("sendRequest with a multi-frame body ends only the last DATA frame") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val payload = Array.fill[Byte](20000)(0x61.toByte)

    val streamId = conn.sendRequest("POST", "/", "localhost", body = Some(payload)).assertSuccess
    assertEquals(streamId, 1)

    parseFrames(channel.getWrittenData) match {
      case List(initial: HeadersFrame, first: DataFrame, last: DataFrame) =>
        assert(!initial.isEndStream, "HEADERS must not carry END_STREAM when DATA follows")
        assertEquals(first.data.length, H2Frame.DefaultMaxFrameSize)
        assert(first.data.forall(_ == 0x61.toByte), "first DATA payload mismatch")
        assert(!first.isEndStream, "non-final DATA must not carry END_STREAM")
        assertEquals(last.data.length, payload.length - H2Frame.DefaultMaxFrameSize)
        assert(last.data.forall(_ == 0x61.toByte), "last DATA payload mismatch")
        assert(last.isEndStream, "final DATA must carry END_STREAM")
      case other =>
        fail(s"expected HEADERS and two DATA frames, got ${other.map(_.getClass.getSimpleName)}")
    }
  }

  test("sendRequest splits a large header block across HEADERS and CONTINUATION frames") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val largeValue = "~" * (24 * 1024)
    val allHeaders = List(
      (":method", "GET"),
      (":scheme", "https"),
      (":authority", "localhost"),
      (":path", "/"),
      ("x-large", largeValue)
    )

    val probeBuffer = ByteBuffer.allocate(H2Frame.DefaultSettings.MaxHeaderListSize)
    val encodedLength = new HpackEncoder().encode(allHeaders, probeBuffer).assertSuccess
    assert(
      encodedLength > H2Frame.DefaultMaxFrameSize && encodedLength <= H2Frame.DefaultSettings.MaxHeaderListSize,
      s"fixture header block length $encodedLength must exceed ${H2Frame.DefaultMaxFrameSize} and stay within ${H2Frame.DefaultSettings.MaxHeaderListSize}"
    )

    val streamId = conn.sendRequest("GET", "/", "localhost", headers = List(("x-large", largeValue))).assertSuccess
    assertEquals(streamId, 1)

    val frames = parseFrames(channel.getWrittenData)
    val headerFrame = frames.headOption match {
      case Some(headers: HeadersFrame) => headers
      case other => fail(s"expected first frame to be HEADERS, got ${other.map(_.getClass.getSimpleName)}")
    }
    assertEquals(headerFrame.streamId, 1)
    assert(!headerFrame.isEndHeaders, "HEADERS must not carry END_HEADERS when CONTINUATION follows")
    assert(headerFrame.isEndStream, "bodyless GET must carry END_STREAM on HEADERS")
    assert(
      headerFrame.header.length <= H2Frame.DefaultMaxFrameSize,
      s"HEADERS payload ${headerFrame.header.length} exceeds maxFrameSize"
    )

    val continuations = frames.tail.map {
      case cont: ContinuationFrame => cont
      case other => fail(s"expected CONTINUATION frames after HEADERS, got ${other.getClass.getSimpleName}")
    }
    assert(continuations.nonEmpty, "expected at least one CONTINUATION frame")
    assert(continuations.forall(_.streamId == 1), "all CONTINUATION frames must target stream 1")
    assert(continuations.forall(cont => !cont.header.isEndStream), "CONTINUATION must not carry END_STREAM")
    assert(
      continuations.forall(_.header.length <= H2Frame.DefaultMaxFrameSize),
      "every CONTINUATION payload must stay within maxFrameSize"
    )
    assert(continuations.dropRight(1).forall(cont => !cont.isEndHeaders), "only the final frame sets END_HEADERS")
    assert(continuations.last.isEndHeaders, "final CONTINUATION must carry END_HEADERS")

    val assembled = (List(headerFrame.headerBlock) ++ continuations.map(_.headerBlock))
      .foldLeft(Array.emptyByteArray)(_ ++ _)
    assertEquals(assembled.length, encodedLength, "assembled header block length mismatch")
    val decoded = new HpackDecoder()
      .decode(ByteBuffer.wrap(assembled))
      .assertSuccess
      .map { case (name, value, _) => (name, value) }
      .toMap
    assertEquals(decoded.get("x-large"), Some(largeValue))
    assertEquals(decoded.get(":method"), Some("GET"))
    assertEquals(decoded.get(":path"), Some("/"))
    assert(
      !frames.exists {
        case _: DataFrame => true
        case _ => false
      },
      "no DATA frame expected for a bodyless GET"
    )
  }

  test("sendRequest with an empty body array sets END_STREAM on the wire") {
    val status200 = Array(0x88.toByte) // HPACK static-table index 8: :status: 200
    RawH2Server.withServerObservingRequest { (wire, requestFrames) =>
      wire.headers(1, status200, endStream = true)
      val parsed = requestFrames.map(frame => H2FrameCodec.parseFrame(ByteBuffer.wrap(frame)).assertSuccess)
      val headersFrames = parsed.collect { case headers: HeadersFrame => headers }
      assertEquals(
        headersFrames.length,
        1,
        s"expected one request HEADERS frame, got ${parsed.map(_.getClass.getSimpleName)}"
      )
      val requestHeaders = headersFrames.head
      assertEquals(requestHeaders.streamId, 1)
      assert(requestHeaders.isEndStream, "request HEADERS must carry END_STREAM for an empty body")
      assert(requestHeaders.isEndHeaders, "request HEADERS must carry END_HEADERS")
      val dataFrames = parsed.collect { case data: DataFrame => data }
      assert(dataFrames.isEmpty, s"no DATA frame expected for an empty body, got ${dataFrames.length}")
    } { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel).assertSuccess
        val streamId = conn.sendRequest("POST", "/", "localhost", body = Some(Array.emptyByteArray)).assertSuccess
        assertEquals(streamId, 1)
        val response = conn.receiveResponse(1, 1024L).timeout(java.time.Duration.ofSeconds(2)).assertSuccess
        assertEquals(response._1.find(_._1 == ":status").map(_._2), Some("200"))
      } finally channel.close()
    }
  }

  // ============================================================================
  // Connection Preface
  // ============================================================================

  test("sendConnectionPreface sends magic and SETTINGS") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    conn.sendConnectionPreface().assertSuccess

    val written = channel.getWrittenData

    // Should start with connection preface magic (24 bytes)
    val prefaceBytes = H2Frame.ConnectionPreface
    assert(
      written.length >= prefaceBytes.length,
      s"Expected at least ${prefaceBytes.length} bytes, got ${written.length}"
    )
    assert(written.take(prefaceBytes.length).sameElements(prefaceBytes), "Connection preface magic mismatch")

    // Should be followed by a SETTINGS frame
    val settingsStart = prefaceBytes.length
    assert(written.length >= settingsStart + H2Frame.HeaderSize, "Should have SETTINGS frame after preface")

    // Parse SETTINGS frame header
    val settingsBuffer = ByteBuffer.wrap(written.drop(settingsStart))
    val header = H2FrameCodec.parseHeader(settingsBuffer).assertSuccess

    assertEquals(header.frameType, H2Frame.FrameType.Settings)
    assertEquals(header.streamId, 0)
  }

  test("receiveConnectionPreface accepts server SETTINGS") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    // Prepare server SETTINGS frame
    val serverSettings = List(
      SettingsEntry(H2Frame.SettingsParam.MaxConcurrentStreams, 100),
      SettingsEntry(H2Frame.SettingsParam.MaxFrameSize, 32768)
    )
    val settingsFrame = H2FrameCodec.settingsFrame(serverSettings)
    val encodedSettings = H2FrameCodec.encode(settingsFrame)

    // Set up channel to return server SETTINGS
    val data = new Array[Byte](encodedSettings.remaining)
    encodedSettings.get(data)
    channel.setReadData(data)

    // Receive the preface
    conn.receiveConnectionPreface().assertSuccess

    // Verify peer settings were applied
    val peerSettings = conn.connection.peerSettings.assertSuccess
    assertEquals(peerSettings.maxConcurrentStreams, 100)
    assertEquals(peerSettings.maxFrameSize, 32768)

    // Verify SETTINGS ACK was sent
    val written = channel.getWrittenData
    assert(written.length >= H2Frame.HeaderSize, "Should have sent SETTINGS ACK")

    val ackBuffer = ByteBuffer.wrap(written)
    val ackHeader = H2FrameCodec.parseHeader(ackBuffer).assertSuccess
    assertEquals(ackHeader.frameType, H2Frame.FrameType.Settings)
    assert(ackHeader.isAck, "Should be SETTINGS ACK")
  }

  // ============================================================================
  // Frame I/O
  // ============================================================================

  test("readFrame parses PING frame") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    // Prepare a PING frame
    val pingData = Array[Byte](1, 2, 3, 4, 5, 6, 7, 8)
    val pingFrame = H2FrameCodec.pingFrame(pingData)
    val encoded = H2FrameCodec.encode(pingFrame)

    val data = new Array[Byte](encoded.remaining)
    encoded.get(data)
    channel.setReadData(data)

    conn.readFrame().assertSuccess match {
      case ping: PingFrame =>
        assert(ping.data.sameElements(pingData), "PING data mismatch")
      case other =>
        fail(s"Expected PingFrame, got ${other.getClass}")
    }
  }

  test("writeFrame sends GOAWAY") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    val goawayFrame = H2FrameCodec.goAwayFrame(10, H2ErrorCode.NoError, "goodbye".getBytes("UTF-8"))
    conn.writeFrame(goawayFrame).assertSuccess

    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case goaway: GoAwayFrame =>
        assertEquals(goaway.lastStreamId, 10)
        assertEquals(goaway.errorCode, H2ErrorCode.NoError.value)
        assertEquals(new String(goaway.debugData, "UTF-8"), "goodbye")
      case other =>
        fail(s"Expected GoAwayFrame, got ${other.getClass}")
    }
  }

  // ============================================================================
  // Shutdown
  // ============================================================================

  test("shutdown sends GOAWAY frame") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    conn.shutdown(H2ErrorCode.NoError, "graceful shutdown").assertSuccess

    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case goaway: GoAwayFrame =>
        assertEquals(goaway.errorCode, H2ErrorCode.NoError.value)
        assertEquals(new String(goaway.debugData, "UTF-8"), "graceful shutdown")
      case other =>
        fail(s"Expected GoAwayFrame, got ${other.getClass}")
    }
  }

  // ============================================================================
  // ALPN Protocol Constants
  // ============================================================================

  test("SSLSocketChannel.Http2Protocols contains h2 and http/1.1") {
    import net.ghoula.eru.http.SSLSocketChannel

    val protocols = SSLSocketChannel.Http2Protocols
    assert(protocols.contains("h2"), "Should contain h2")
    assert(protocols.contains("http/1.1"), "Should contain http/1.1")
    assertEquals(protocols.head, "h2") // h2 should be preferred
  }

  test("SSLSocketChannel.Http1Protocols contains only http/1.1") {
    import net.ghoula.eru.http.SSLSocketChannel

    val protocols = SSLSocketChannel.Http1Protocols
    assertEquals(protocols.length, 1)
    assertEquals(protocols.head, "http/1.1")
  }

  // ============================================================================
  // Trailer HEADERS across CONTINUATION frames
  // ============================================================================

  test("receiveResponse assembles a trailer HEADERS block split across CONTINUATION frames") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 3)

    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val first = trailer.length / 3
    val second = (2 * trailer.length) / 3
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer.take(first), endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.slice(first, second), endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(second), endHeaders = true),
      H2FrameCodec.headersFrame(3, status200Block, endStream = true, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (headers, body) = conn.receiveResponse(1, 1024L).assertSuccess
    assertEquals(headers.find(_._1 == ":status").map(_._2), Some("200"))
    assertEquals(body.map(bytes => new String(bytes, "UTF-8")), Some("body"))
    val secondResponse = conn.receiveResponse(3, 1024L).assertSuccess
    assertEquals(secondResponse._1.find(_._1 == ":status").map(_._2), Some("200"))
  }

  test("receiveResponse rejects a trailer HEADERS without END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer, endStream = false, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
        assert(message.contains("without END_STREAM"), message)
      case other => fail(s"Expected ProtocolViolation(PROTOCOL_ERROR), got $other")
    }
  }

  test("receiveResponse rejects a split trailer HEADERS without END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = false, endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
        assert(message.contains("without END_STREAM"), message)
      case other => fail(s"Expected ProtocolViolation(PROTOCOL_ERROR), got $other")
    }
  }

  test("receiveResponse rejects a pseudo-header in a single-frame trailer block") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value"), (":path", "/evil")))
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer, endStream = true, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
        assert(message.contains("Pseudo-header"), message)
      case other => fail(s"Expected ProtocolViolation(PROTOCOL_ERROR), got $other")
    }
  }

  test("receiveResponse rejects a pseudo-header in a split trailer CONTINUATION fragment") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val fragments = encodeHeaderChunks(List(List(("x-trailer", "value")), List((":path", "/evil"))))
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, fragments.head, endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, fragments(1), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
        assert(message.contains("Pseudo-header"), message)
      case other => fail(s"Expected ProtocolViolation(PROTOCOL_ERROR), got $other")
    }
  }

  test("receiveResponse rejects a frame interleaved in a split trailer block") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
      H2FrameCodec.pingFrame(Array.fill[Byte](8)(0), ack = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
        assert(message.toLowerCase(java.util.Locale.ROOT).contains("interleaved"), message)
      case other => fail(s"Expected ProtocolViolation(PROTOCOL_ERROR), got $other")
    }
  }

  test("receiveResponse rejects a wrong-stream CONTINUATION during a split trailer block") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(3, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
        assert(message.contains("CONTINUATION"), message)
      case other => fail(s"Expected ProtocolViolation(PROTOCOL_ERROR), got $other")
    }
  }

  test("receiveResponse rejects a split trailer block exceeding maxHeaderListSize") {
    val channel = new MockChannel()
    val settings = H2Settings.create(maxHeaderListSize = 100).assertSuccess
    val conn = H2ClientConnection(channel, settings).assertSuccess
    val _ = conn.sendRequest("GET", "/", "localhost").assertSuccess
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, new Array[Byte](60), endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, new Array[Byte](60), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveResponse(1, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.EnhanceYourCalm)) =>
        assert(message.contains("maxHeaderListSize"), message)
      case other => fail(s"Expected ProtocolViolation(ENHANCE_YOUR_CALM), got $other")
    }
  }
}
