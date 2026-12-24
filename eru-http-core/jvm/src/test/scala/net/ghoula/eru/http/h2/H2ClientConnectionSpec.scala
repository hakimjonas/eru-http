package net.ghoula.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, TimeUnit}

import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.{Bytes, Chunk, ChunkStream, HttpError}
import net.ghoula.eru.prelude.*
import net.ghoula.eru.{EruRuntime, Exit, Result}

/** Tests for HTTP/2 client connection. */
class H2ClientConnectionSpec extends FunSuite {

  // Runtime needed for H2ClientConnection/H2Stream creation
  given runtime: EruRuntime = EruRuntime.shared

  // ============================================================================
  // Mock Channel for Testing
  // ============================================================================

  /** A mock channel that allows us to control what's read and capture what's written. */
  class MockChannel extends WritableByteChannel with ReadableByteChannel {
    private val writtenData = scala.collection.mutable.ArrayBuffer[Byte]()
    private var readData: Array[Byte] = Array.empty
    private var readOffset = 0
    private var _isOpen = true
    var readCalls: Int = 0

    def setReadData(data: Array[Byte]): Unit = {
      readData = data
      readOffset = 0
    }

    def getWrittenData: Array[Byte] = writtenData.toArray

    override def read(dst: ByteBuffer): Int = {
      readCalls += 1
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

  private def pullChunk(
    stream: ChunkStream,
    timeout: java.time.Duration = java.time.Duration.ofSeconds(5)
  ): Option[(Chunk, ChunkStream)] =
    stream.pull.timeout(timeout).assertSuccess

  private def drainChunks(stream: ChunkStream): List[Array[Byte]] = {
    val chunks = List.newBuilder[Array[Byte]]
    var current = stream
    var done = false
    while !done do {
      pullChunk(current) match {
        case None => done = true
        case Some((chunk, rest)) =>
          chunks += chunk.bytes.toArray
          current = rest
      }
    }
    chunks.result()
  }

  private def pullFailure(stream: ChunkStream): HttpError =
    stream.pull.timeout(java.time.Duration.ofSeconds(5)).attempt.unsafeRunSync() match {
      case Result.Failure(error: HttpError) => error
      case other => fail(s"expected an HttpError from pull, got: $other")
    }

  private def windowUpdateIncrements(frames: List[H2ParsedFrame], streamId: Int): List[Int] =
    frames.collect {
      case update: WindowUpdateFrame if update.streamId == streamId => update.windowSizeIncrement
    }

  private final class CountingChannel(
    delegate: ReadableByteChannel & WritableByteChannel
  ) extends WritableByteChannel
      with ReadableByteChannel {
    private val readCalls = new AtomicInteger(0)
    def reads: Int = readCalls.get()
    override def read(dst: ByteBuffer): Int = {
      readCalls.incrementAndGet()
      delegate.read(dst)
    }
    override def write(src: ByteBuffer): Int = delegate.write(src)
    override def isOpen: Boolean = delegate.isOpen
    override def close(): Unit = delegate.close()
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

  // ============================================================================
  // Target-stream response streaming
  // ============================================================================

  test("receiveResponseStreaming returns headers before DATA and delivers chunks as pulled") {
    val headersReturned = new CountDownLatch(1)
    val serverDone = new CountDownLatch(1)
    RawH2Server.withInteractiveServer() { (wire, handle) =>
      wire.headers(1, status200Block, endStream = false)
      headersReturned.await(5, TimeUnit.SECONDS): Unit
      wire.data(1, "first".getBytes("UTF-8"), endStream = false)
      handle.awaitObserved(3000) { frames =>
        windowUpdateIncrements(frames, 0).sum >= 5 && windowUpdateIncrements(frames, 1).sum >= 5
      }
      wire.data(1, "second".getBytes("UTF-8"), endStream = true)
      serverDone.countDown()
    } { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel).assertSuccess
        assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
        val (headers, maybeStream) =
          conn.receiveResponseStreaming(1, 1024L).timeout(java.time.Duration.ofSeconds(2)).assertSuccess
        assertEquals(headers.find(_._1 == ":status").map(_._2), Some("200"))
        val stream = maybeStream.getOrElse(fail("expected a live body stream"))
        headersReturned.countDown()
        val (chunk1, rest1) = pullChunk(stream).getOrElse(fail("expected the first chunk"))
        assertEquals(new String(chunk1.bytes.toArray, "UTF-8"), "first")
        val (chunk2, rest2) = pullChunk(rest1).getOrElse(fail("expected the second chunk"))
        assertEquals(new String(chunk2.bytes.toArray, "UTF-8"), "second")
        assertEquals(pullChunk(rest2), None)
        assert(serverDone.await(3, TimeUnit.SECONDS), "server did not finish scripting")
        assertEquals(pullChunk(rest2), None)
      } finally channel.close()
    }
  }

  test("receiveResponseStreaming skips 1xx and assembles split final HEADERS") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val blocks = encodeHeaderChunks(
      List(
        List((":status", "100")),
        List((":status", "200"), ("x-final", "value"))
      )
    )
    val finalBlock = blocks(1)
    val split = finalBlock.length / 2
    val frames = List(
      H2FrameCodec.headersFrame(1, blocks(0), endStream = false, endHeaders = true),
      H2FrameCodec.headersFrame(1, finalBlock.take(split), endStream = false, endHeaders = false),
      H2FrameCodec.continuationFrame(1, finalBlock.drop(split), endHeaders = true),
      H2FrameCodec.dataFrame(1, "ok".getBytes("UTF-8"), endStream = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (headers, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    assertEquals(headers.find(_._1 == ":status").map(_._2), Some("200"))
    assertEquals(headers.find(_._1 == "x-final").map(_._2), Some("value"))
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    assertEquals(drainChunks(stream).map(bytes => new String(bytes, "UTF-8")), List("ok"))
  }

  test("receiveResponseStreaming defers credit for DATA read during the header phase until the first pull") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val blocks = encodeHeaderChunks(List(List((":status", "100")), List((":status", "200"))))
    val frames = List(
      H2FrameCodec.headersFrame(1, blocks(0), endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "early".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, blocks(1), endStream = false, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (headers, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    assertEquals(headers.find(_._1 == ":status").map(_._2), Some("200"))
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val beforePull = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(beforePull, 0), Nil)
    assertEquals(windowUpdateIncrements(beforePull, 1), Nil)

    val (chunk, _) = pullChunk(stream).getOrElse(fail("expected the buffered early chunk"))
    assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "early")
    val afterPull = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(afterPull, 0), List(5))
    assertEquals(windowUpdateIncrements(afterPull, 1), List(5))
  }

  test("receiveResponseStreaming returns None body for header-only END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    channel.setReadData(
      encodeFrames(List(H2FrameCodec.headersFrame(1, status200Block, endStream = true, endHeaders = true)))
    )

    val (headers, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    assertEquals(headers.find(_._1 == ":status").map(_._2), Some("200"))
    assertEquals(maybeStream, None)
  }

  test("receiveResponseStreaming delivers a single DATA END_STREAM chunk then clean end") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "abc".getBytes("UTF-8"), endStream = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (chunk, rest) = pullChunk(stream).getOrElse(fail("expected one chunk"))
    assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "abc")
    assertEquals(pullChunk(rest), None)
    assertEquals(pullChunk(rest), None)

    val written = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(written, 0), List(3))
    assertEquals(windowUpdateIncrements(written, 1), Nil)
    assertEquals(conn.connection.snapshot.assertSuccess.receiveWindow, H2Stream.DefaultInitialWindowSize)
  }

  test("receiveResponseStreaming completes cleanly on a single trailer HEADERS with END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "ab".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.dataFrame(1, "cd".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer, endStream = true, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val chunks = drainChunks(stream).map(bytes => new String(bytes, "UTF-8"))
    assertEquals(chunks, List("ab", "cd"))
    val written = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(written, 0), List(2, 2))
    assertEquals(windowUpdateIncrements(written, 1), List(2, 2))
    assertEquals(conn.connection.snapshot.assertSuccess.receiveWindow, H2Stream.DefaultInitialWindowSize)
  }

  test("receiveResponseStreaming assembles a split trailer CONTINUATION and ends cleanly") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "x".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    assertEquals(drainChunks(stream).map(bytes => new String(bytes, "UTF-8")), List("x"))
  }

  test("receiveResponseStreaming skips zero-length DATA frames without zero WINDOW_UPDATE") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, Array.emptyByteArray, endStream = false),
      H2FrameCodec.dataFrame(1, "ok".getBytes("UTF-8"), endStream = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    assertEquals(drainChunks(stream).map(bytes => new String(bytes, "UTF-8")), List("ok"))
    val written = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(written, 0), List(2))
    assertEquals(windowUpdateIncrements(written, 1), Nil)
  }

  test("streaming body larger than window completes with delivery-deferred credit and no final stream update") {
    val window = 1024
    val settings = H2Settings.create(initialWindowSize = window).assertSuccess
    val headersReturned = new CountDownLatch(1)
    val chunk1Sent = new CountDownLatch(1)
    val serverDone = new CountDownLatch(1)
    @volatile var firstSnapshot: List[H2ParsedFrame] = Nil
    @volatile var finalSnapshot: List[H2ParsedFrame] = Nil
    val chunks = List(
      Array.fill[Byte](window)(0x61.toByte),
      Array.fill[Byte](window)(0x62.toByte),
      Array.fill[Byte](700)(0x63.toByte)
    )
    RawH2Server.withInteractiveServer() { (wire, handle) =>
      wire.headers(1, status200Block, endStream = false)
      headersReturned.await(5, TimeUnit.SECONDS): Unit
      wire.data(1, chunks(0), endStream = false)
      chunk1Sent.countDown()
      firstSnapshot = handle.awaitObserved(3000) { frames =>
        windowUpdateIncrements(frames, 0).sum >= window && windowUpdateIncrements(frames, 1).sum >= window
      }
      wire.data(1, chunks(1), endStream = false)
      handle.awaitObserved(3000) { frames =>
        windowUpdateIncrements(frames, 0).sum >= 2 * window &&
        windowUpdateIncrements(frames, 1).sum >= 2 * window
      }
      wire.data(1, chunks(2), endStream = true)
      finalSnapshot = handle.awaitObserved(3000) { frames =>
        windowUpdateIncrements(frames, 0).sum >= chunks.map(_.length).sum
      }
      serverDone.countDown()
    } { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel, settings).assertSuccess
        assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
        val initialStreamWindow = conn.connection.getStream(1).assertSuccess.get.receiveWindow.assertSuccess
        val (_, maybeStream) =
          conn.receiveResponseStreaming(1, 10_000L).timeout(java.time.Duration.ofSeconds(2)).assertSuccess
        val stream = maybeStream.getOrElse(fail("expected a live body stream"))
        headersReturned.countDown()
        assert(chunk1Sent.await(3, TimeUnit.SECONDS), "server did not send the first chunk")
        assertEquals(windowUpdateIncrements(handle.observedFrames, 0), Nil)
        assertEquals(windowUpdateIncrements(handle.observedFrames, 1), Nil)

        val delivered = scala.collection.mutable.ListBuffer.empty[Array[Byte]]
        var current: ChunkStream = stream
        var done = false
        while !done do {
          pullChunk(current) match {
            case None => done = true
            case Some((chunk, rest)) =>
              delivered += chunk.bytes.toArray
              current = rest
          }
        }
        assertEquals(delivered.toList.map(_.length), chunks.map(_.length))
        delivered.zip(chunks).foreach { case (actual, expected) => assert(actual.sameElements(expected)) }
        assert(serverDone.await(5, TimeUnit.SECONDS), "server did not finish scripting")

        assertEquals(windowUpdateIncrements(firstSnapshot, 0), List(window))
        assertEquals(windowUpdateIncrements(firstSnapshot, 1), List(window))
        assertEquals(windowUpdateIncrements(finalSnapshot, 0).sum, chunks.map(_.length).sum)
        assertEquals(
          windowUpdateIncrements(finalSnapshot, 1),
          List(window, window),
          "no stream WINDOW_UPDATE after END_STREAM"
        )
        assertEquals(conn.connection.snapshot.assertSuccess.receiveWindow, window)
        val streamWindow = conn.connection.getStream(1).assertSuccess.get.receiveWindow.assertSuccess
        assertEquals(streamWindow, initialStreamWindow - chunks.last.length)
      } finally channel.close()
    }
  }

  test("receiveResponseStreaming delivers cap-bounded chunks and caches the BodyTooLarge failure") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "1234".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.dataFrame(1, "5678".getBytes("UTF-8"), endStream = false),
      H2FrameCodec.dataFrame(1, "9".getBytes("UTF-8"), endStream = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 5L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (first, rest) = pullChunk(stream).getOrElse(fail("expected the first chunk within the cap"))
    assertEquals(new String(first.bytes.toArray, "UTF-8"), "1234")

    val failure = pullFailure(rest) match {
      case HttpError.NetworkError(message, _) => message
      case other => fail(s"expected a mapped cap failure, got: $other")
    }
    assert(failure.contains("maxResponseBytes=5"), failure)
    assert(failure.contains("received 8"), failure)
    val readsAfterFailure = channel.readCalls
    val repeated = pullFailure(rest) match {
      case HttpError.NetworkError(message, _) => message
      case other => fail(s"expected the cached cap failure, got: $other")
    }
    assertEquals(repeated, failure)
    assertEquals(channel.readCalls, readsAfterFailure, "repeated pull must not read more frames")
    val written = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(written, 0).sum, 4)
    assertEquals(windowUpdateIncrements(written, 1).sum, 4)
  }

  test("receiveResponseStreaming rejects a single DATA frame larger than maxBodyBytes before returning bytes") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "1234".getBytes("UTF-8"), endStream = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 3L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val failure = pullFailure(stream) match {
      case HttpError.NetworkError(message, _) => message
      case other => fail(s"expected a mapped cap failure, got: $other")
    }
    assert(failure.contains("maxResponseBytes=3"), failure)
    assert(failure.contains("received 4"), failure)
    val written = parseFrames(channel.getWrittenData)
    assertEquals(windowUpdateIncrements(written, 0), Nil)
    assertEquals(windowUpdateIncrements(written, 1), Nil)
  }

  test("receiveResponseStreaming caches a truncated-stream network failure without further reads") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val frames = List(
      H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
      H2FrameCodec.dataFrame(1, "part".getBytes("UTF-8"), endStream = false)
    )
    channel.setReadData(encodeFrames(frames))

    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (chunk, rest) = pullChunk(stream).getOrElse(fail("expected the first chunk"))
    assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "part")
    val firstFailure = pullFailure(rest)
    firstFailure match {
      case HttpError.NetworkError(message, _) => assert(message.contains("HTTP/2 network error"), message)
      case other => fail(s"expected a mapped network error, got: $other")
    }
    val readsAfterFailure = channel.readCalls
    assertEquals(pullFailure(rest), firstFailure)
    assertEquals(channel.readCalls, readsAfterFailure, "repeated pull must not read after truncation")
  }

  test("receiveResponse keeps whole-body shapes, trailer completion, and cap errors through the shared pipeline") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess

    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    channel.setReadData(
      encodeFrames(List(H2FrameCodec.headersFrame(1, status200Block, endStream = true, endHeaders = true)))
    )
    val (headerOnly, noBody) = conn.receiveResponse(1, 1024L).assertSuccess
    assertEquals(headerOnly.find(_._1 == ":status").map(_._2), Some("200"))
    assertEquals(noBody, None)

    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 3)
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(3, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(3, "body".getBytes("UTF-8"), endStream = true)
        )
      )
    )
    val (dataHeaders, dataBody) = conn.receiveResponse(3, 1024L).assertSuccess
    assertEquals(dataHeaders.find(_._1 == ":status").map(_._2), Some("200"))
    assertEquals(dataBody.map(bytes => new String(bytes, "UTF-8")), Some("body"))

    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 5)
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(5, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(5, "cd".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(5, trailer, endStream = true, endHeaders = true)
        )
      )
    )
    val (trailerHeaders, trailerBody) = conn.receiveResponse(5, 1024L).assertSuccess
    assertEquals(trailerHeaders.find(_._1 == ":status").map(_._2), Some("200"))
    assertEquals(trailerBody.map(bytes => new String(bytes, "UTF-8")), Some("cd"))

    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 7)
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(7, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(7, "1234".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.dataFrame(7, "5678".getBytes("UTF-8"), endStream = true)
        )
      )
    )
    conn.receiveResponse(7, 5L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.BodyTooLarge(7, 8L, 5L)) => ()
      case other => fail(s"expected H2Error.BodyTooLarge(7, 8, 5), got: $other")
    }
  }

  test("request upload larger than the peer window runs concurrently with streaming response pulls") {
    val payload = Array.fill[Byte](100000)(0x7a.toByte)
    val uploadComplete = new java.util.concurrent.atomic.AtomicBoolean(false)
    RawH2Server.withInteractiveServer(autoReplenishRequestData = true) { (wire, handle) =>
      wire.headers(1, status200Block, endStream = false)
      val observed = handle.awaitObserved(8000) { frames =>
        frames.collect { case d: DataFrame if d.streamId == 1 => d.data.length }.sum >= payload.length
      }
      val requestFrames = observed.collect { case d: DataFrame if d.streamId == 1 => d }
      uploadComplete.set(
        requestFrames.map(_.data.length).sum == payload.length && requestFrames.exists(_.isEndStream)
      )
      wire.data(1, "response-".getBytes("UTF-8"), endStream = false)
      wire.data(1, "ok".getBytes("UTF-8"), endStream = true)
    } { handle =>
      val channel = RawH2Server.openClient(handle)
      try {
        val conn = H2ClientConnection.connect(channel).assertSuccess
        assertEquals(conn.connection.nextStreamId.assertSuccess, 1)
        val sendFiber = runtime.fork(conn.sendRequest("POST", "/", "localhost", body = Some(payload))).assertSuccess
        val (headers, maybeStream) =
          conn.receiveResponseStreaming(1, 1_000_000L).timeout(java.time.Duration.ofSeconds(8)).assertSuccess
        assertEquals(headers.find(_._1 == ":status").map(_._2), Some("200"))
        val stream = maybeStream.getOrElse(fail("expected a live body stream"))
        val body = drainChunks(stream).map(bytes => new String(bytes, "UTF-8")).mkString
        assertEquals(body, "response-ok")
        val sendExit = sendFiber.await.timeout(java.time.Duration.ofSeconds(8)).assertSuccess
        sendExit match {
          case Exit.Success(streamId) => assertEquals(streamId, 1)
          case other => fail(s"expected the request upload to succeed, got: $other")
        }
        assert(uploadComplete.get(), "server did not observe the complete request body")
      } finally channel.close()
    }
  }

  test("early abandonment of a stream stops reads and sends no credit for the unconsumed suffix") {
    val headersReturned = new CountDownLatch(1)
    val chunksSent = new CountDownLatch(1)
    RawH2Server.withInteractiveServer() { (wire, _) =>
      wire.headers(1, status200Block, endStream = false)
      headersReturned.await(5, TimeUnit.SECONDS): Unit
      wire.data(1, "part".getBytes("UTF-8"), endStream = false)
      wire.data(1, "suffix".getBytes("UTF-8"), endStream = false)
      chunksSent.countDown()
    } { handle =>
      val inner = RawH2Server.openClient(handle)
      val channel = new CountingChannel(inner)
      try {
        val conn = H2ClientConnection.connect(channel).assertSuccess
        assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
        val (_, maybeStream) =
          conn.receiveResponseStreaming(1, 1024L).timeout(java.time.Duration.ofSeconds(2)).assertSuccess
        val stream = maybeStream.getOrElse(fail("expected a live body stream"))
        headersReturned.countDown()
        assert(chunksSent.await(3, TimeUnit.SECONDS), "server did not send both chunks")
        val (chunk, _) = pullChunk(stream).getOrElse(fail("expected the first chunk"))
        assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "part")
        val observed = handle.awaitObserved(3000) { frames =>
          windowUpdateIncrements(frames, 0).sum >= 4 && windowUpdateIncrements(frames, 1).sum >= 4
        }
        val readsAfterFirstPull = channel.reads
        assertEquals(windowUpdateIncrements(observed, 0).sum, 4)
        assertEquals(windowUpdateIncrements(observed, 1).sum, 4)
        assertEquals(conn.connection.streamCount.assertSuccess, 1)
        assertEquals(channel.reads, readsAfterFirstPull, "no frame read without another pull")
        assertEquals(windowUpdateIncrements(handle.observedFrames, 0).sum, 4)
        assertEquals(windowUpdateIncrements(handle.observedFrames, 1).sum, 4)
      } finally channel.close()
    }
  }

  test("receiveResponseStreaming rejects a trailer HEADERS without END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(1, trailer, endStream = false, endHeaders = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (chunk, rest) = pullChunk(stream).getOrElse(fail("expected the body chunk"))
    assertEquals(new String(chunk.bytes.toArray, "UTF-8"), "body")
    pullFailure(rest) match {
      case HttpError.ProtocolError(message, _) => assert(message.contains("without END_STREAM"), message)
      case other => fail(s"expected ProtocolError(without END_STREAM), got: $other")
    }
  }

  test("receiveResponseStreaming rejects a pseudo-header in a split trailer CONTINUATION") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val fragments = encodeHeaderChunks(List(List(("x-trailer", "value")), List((":path", "/evil"))))
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(1, fragments.head, endStream = true, endHeaders = false),
          H2FrameCodec.continuationFrame(1, fragments(1), endHeaders = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (_, rest) = pullChunk(stream).getOrElse(fail("expected the body chunk"))
    pullFailure(rest) match {
      case HttpError.ProtocolError(message, _) => assert(message.contains("Pseudo-header"), message)
      case other => fail(s"expected ProtocolError(Pseudo-header), got: $other")
    }
  }

  test("receiveResponseStreaming rejects a frame interleaved in a split trailer block") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
          H2FrameCodec.pingFrame(Array.fill[Byte](8)(0), ack = false),
          H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (_, rest) = pullChunk(stream).getOrElse(fail("expected the body chunk"))
    pullFailure(rest) match {
      case HttpError.ProtocolError(message, _) =>
        assert(message.toLowerCase(java.util.Locale.ROOT).contains("interleaved"), message)
      case other => fail(s"expected ProtocolError(interleaved), got: $other")
    }
  }

  test("receiveResponseStreaming rejects a wrong-stream CONTINUATION during a split trailer block") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
          H2FrameCodec.continuationFrame(3, trailer.drop(split), endHeaders = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (_, rest) = pullChunk(stream).getOrElse(fail("expected the body chunk"))
    pullFailure(rest) match {
      case HttpError.ProtocolError(message, _) => assert(message.contains("CONTINUATION"), message)
      case other => fail(s"expected ProtocolError(CONTINUATION), got: $other")
    }
  }

  test("receiveResponseStreaming rejects a split trailer block exceeding maxHeaderListSize") {
    val channel = new MockChannel()
    val settings = H2Settings.create(maxHeaderListSize = 100).assertSuccess
    val conn = H2ClientConnection(channel, settings).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(1, new Array[Byte](60), endStream = true, endHeaders = false),
          H2FrameCodec.continuationFrame(1, new Array[Byte](60), endHeaders = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (_, rest) = pullChunk(stream).getOrElse(fail("expected the body chunk"))
    pullFailure(rest) match {
      case HttpError.ProtocolError(message, _) => assert(message.contains("maxHeaderListSize"), message)
      case other => fail(s"expected ProtocolError(maxHeaderListSize), got: $other")
    }
  }

  test("receiveResponseStreaming rejects a second final header block") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false),
          H2FrameCodec.headersFrame(1, status200Block, endStream = true, endHeaders = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    val (_, rest) = pullChunk(stream).getOrElse(fail("expected the body chunk"))
    pullFailure(rest) match {
      case HttpError.ProtocolError(message, _) => assert(message.contains("Second final header block"), message)
      case other => fail(s"expected ProtocolError(Second final header block), got: $other")
    }
  }

  test("receiveResponseStreaming rejects DATA after END_STREAM on a later receive") {
    val channel = new MockChannel()
    val conn = H2ClientConnection(channel).assertSuccess
    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 1)
    channel.setReadData(
      encodeFrames(
        List(
          H2FrameCodec.headersFrame(1, status200Block, endStream = false, endHeaders = true),
          H2FrameCodec.dataFrame(1, "ok".getBytes("UTF-8"), endStream = true)
        )
      )
    )
    val (_, maybeStream) = conn.receiveResponseStreaming(1, 1024L).assertSuccess
    val stream = maybeStream.getOrElse(fail("expected a live body stream"))
    assertEquals(drainChunks(stream).map(bytes => new String(bytes, "UTF-8")), List("ok"))

    assertEquals(conn.sendRequest("GET", "/", "localhost").assertSuccess, 3)
    channel.setReadData(
      encodeFrames(List(H2FrameCodec.dataFrame(1, "late".getBytes("UTF-8"), endStream = true)))
    )
    conn.receiveResponseStreaming(3, 1024L).attempt.unsafeRunSync() match {
      case Result.Failure(H2Error.StreamStateViolation(1, _)) => ()
      case other => fail(s"expected StreamStateViolation(1), got: $other")
    }
  }
}
