package net.ghoula.eru.http.h2

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}

import net.ghoula.eru.EruRuntime
import net.ghoula.eru.http.TestHelpers.*

/** Tests for HTTP/2 server connection. */
class H2ServerConnectionSpec extends FunSuite {

  // Runtime needed for H2ServerConnection/H2Stream creation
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

    def appendReadData(data: Array[Byte]): Unit = {
      readData = readData ++ data
    }

    def getWrittenData: Array[Byte] = writtenData.toArray

    def clearWrittenData(): Unit = writtenData.clear()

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

  private def parseFrames(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val frames = List.newBuilder[H2ParsedFrame]
    while buffer.remaining >= H2Frame.HeaderSize do {
      frames += H2FrameCodec.parseFrame(buffer).assertSuccess
    }
    frames.result()
  }

  private val getRequestHeaders = List(
    (":method", "GET"),
    (":scheme", "https"),
    (":authority", "localhost"),
    (":path", "/")
  )

  private def requestPrefix(): List[H2ParsedFrame] = List(
    H2FrameCodec.headersFrame(1, encodeHeaderBlock(getRequestHeaders), endStream = false, endHeaders = true),
    H2FrameCodec.dataFrame(1, "body".getBytes("UTF-8"), endStream = false)
  )

  // ============================================================================
  // Connection Creation
  // ============================================================================

  test("H2ServerConnection creates with default settings") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    assertEquals(conn.connection.isClient, false)
    assertEquals(conn.connection.activeStreamCount.assertSuccess, 0)
  }

  test("H2ServerConnection creates with custom settings") {
    val channel = new MockChannel()
    val settings = H2Settings.server(maxConcurrentStreams = 200).assertSuccess
    val conn = H2ServerConnection(channel, settings).assertSuccess

    assertEquals(conn.connection.localSettings.maxConcurrentStreams, 200)
  }

  // ============================================================================
  // Connection Preface
  // ============================================================================

  test("sendConnectionPreface sends SETTINGS frame") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    conn.sendConnectionPreface().assertSuccess

    val written = channel.getWrittenData

    // Server connection preface is just SETTINGS (no magic)
    assert(written.length >= H2Frame.HeaderSize, "Should have sent SETTINGS frame")

    // Parse SETTINGS frame header
    val buffer = ByteBuffer.wrap(written)
    val header = H2FrameCodec.parseHeader(buffer).assertSuccess

    assertEquals(header.frameType, H2Frame.FrameType.Settings)
    assertEquals(header.streamId, 0)
    assert(!header.isAck, "Server SETTINGS should not be ACK")
  }

  test("receiveConnectionPreface validates client magic and SETTINGS") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    // Prepare client preface: magic + SETTINGS
    val clientSettings = List(
      SettingsEntry(H2Frame.SettingsParam.MaxConcurrentStreams, 50),
      SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, 32768)
    )
    val settingsFrame = H2FrameCodec.settingsFrame(clientSettings)
    val encodedSettings = H2FrameCodec.encode(settingsFrame)

    // Client preface = magic + SETTINGS
    val settingsBytes = new Array[Byte](encodedSettings.remaining)
    encodedSettings.get(settingsBytes)
    val clientPreface = H2Frame.ConnectionPreface ++ settingsBytes
    channel.setReadData(clientPreface)

    // Receive the preface
    conn.receiveConnectionPreface().assertSuccess

    // Verify peer settings were applied
    val peerSettings = conn.connection.peerSettings.assertSuccess
    assertEquals(peerSettings.maxConcurrentStreams, 50)
    assertEquals(peerSettings.initialWindowSize, 32768)

    // Verify SETTINGS ACK was sent
    val written = channel.getWrittenData
    assert(written.length >= H2Frame.HeaderSize, "Should have sent SETTINGS ACK")

    val ackBuffer = ByteBuffer.wrap(written)
    val ackHeader = H2FrameCodec.parseHeader(ackBuffer).assertSuccess
    assertEquals(ackHeader.frameType, H2Frame.FrameType.Settings)
    assert(ackHeader.isAck, "Should be SETTINGS ACK")
  }

  test("receiveConnectionPreface rejects invalid magic") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    // Send invalid magic
    val invalidPreface = "HTTP/1.1 400 Bad Request".getBytes("UTF-8")
    channel.setReadData(invalidPreface ++ new Array[Byte](24 - invalidPreface.length))

    val result = conn.receiveConnectionPreface()
    assert(result.isFailure, "Should reject invalid magic")
  }

  // ============================================================================
  // Frame I/O
  // ============================================================================

  test("readFrame parses HEADERS frame") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    // Prepare a HEADERS frame (stream 1, from client)
    val headerBlock = Array[Byte](0x82.toByte) // :method = GET (HPACK static index)
    val headersFrame = H2FrameCodec.headersFrame(1, headerBlock, endStream = true, endHeaders = true)
    val encoded = H2FrameCodec.encode(headersFrame)

    val data = new Array[Byte](encoded.remaining)
    encoded.get(data)
    channel.setReadData(data)

    conn.readFrame().assertSuccess match {
      case headers: HeadersFrame =>
        assertEquals(headers.streamId, 1)
        assert(headers.isEndStream, "Should have END_STREAM")
        assert(headers.isEndHeaders, "Should have END_HEADERS")
      case other =>
        fail(s"Expected HeadersFrame, got ${other.getClass}")
    }
  }

  test("writeFrame sends HEADERS frame") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    val headerBlock = Array[Byte](0x88.toByte) // :status = 200 (HPACK static index)
    val headersFrame = H2FrameCodec.headersFrame(1, headerBlock, endStream = true, endHeaders = true)
    conn.writeFrame(headersFrame).assertSuccess

    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case headers: HeadersFrame =>
        assertEquals(headers.streamId, 1)
        assert(headers.isEndStream, "Should have END_STREAM")
      case other =>
        fail(s"Expected HeadersFrame, got ${other.getClass}")
    }
  }

  // ============================================================================
  // Response Sending
  // ============================================================================

  test("sendResponse sends HEADERS with status") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    // Manually create a stream (simulating a received request)
    conn.connection.registerPeerStream(1).assertSuccess

    // Mark stream as having received headers (as if client sent request)
    conn.connection.getStream(1).assertSuccess.get.receiveHeaders(endStream = true).assertSuccess

    // Send response
    conn.sendResponse(1, 200, List(("content-type", "text/plain"))).assertSuccess

    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case headers: HeadersFrame =>
        assertEquals(headers.streamId, 1)
        assert(headers.isEndStream, "Empty body should set END_STREAM")
        assert(headers.isEndHeaders, "Should have END_HEADERS")

        // Decode headers to verify :status
        val headerBuffer = ByteBuffer.wrap(headers.headerBlock)
        val decoded = conn.connection.decodeHeaders(headerBuffer).assertSuccess
        val headerMap = decoded.map { case (name, value, _) => (name, value) }.toMap

        assertEquals(headerMap.get(":status"), Some("200"))
        assertEquals(headerMap.get("content-type"), Some("text/plain"))
      case other =>
        fail(s"Expected HeadersFrame, got ${other.getClass}")
    }
  }

  test("sendResponse sends HEADERS and DATA for body") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    // Manually create and prepare stream
    conn.connection.registerPeerStream(1).assertSuccess
    conn.connection.getStream(1).assertSuccess.get.receiveHeaders(endStream = true).assertSuccess

    val body = "Hello, HTTP/2!".getBytes("UTF-8")
    conn.sendResponse(1, 200, List(("content-length", body.length.toString)), Some(body)).assertSuccess

    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    // First frame should be HEADERS (without END_STREAM)
    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case headers: HeadersFrame =>
        assertEquals(headers.streamId, 1)
        assert(!headers.isEndStream, "HEADERS should not have END_STREAM when body follows")
      case other =>
        fail(s"Expected HeadersFrame, got ${other.getClass}")
    }

    // Second frame should be DATA with END_STREAM
    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case data: DataFrame =>
        assertEquals(data.streamId, 1)
        assert(data.isEndStream, "DATA should have END_STREAM")
        assertEquals(new String(data.data, "UTF-8"), "Hello, HTTP/2!")
      case other =>
        fail(s"Expected DataFrame, got ${other.getClass}")
    }
  }

  test("sendResponse filters connection-specific response headers and preserves allowed headers") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    conn.connection.registerPeerStream(1).assertSuccess
    conn.connection.getStream(1).assertSuccess.get.receiveHeaders(endStream = true).assertSuccess

    val body = "filtered body".getBytes("UTF-8")
    conn
      .sendResponse(
        1,
        200,
        List(
          ("Connection", "keep-alive"),
          ("Keep-Alive", "timeout=5"),
          ("Proxy-Connection", "keep-alive"),
          ("Transfer-Encoding", "chunked"),
          ("Upgrade", "websocket"),
          ("Connection", "X-Hop, close"),
          ("X-Hop", "secret"),
          ("te", "trailers"),
          ("te", "gzip"),
          ("content-type", "text/plain"),
          ("x-allowed", "yes"),
          ("x-custom", "kept")
        ),
        Some(body)
      )
      .assertSuccess

    val buffer = ByteBuffer.wrap(channel.getWrittenData)
    val frames = scala.collection.mutable.ListBuffer[H2ParsedFrame]()
    while buffer.remaining >= H2Frame.HeaderSize do {
      frames += H2FrameCodec.parseFrame(buffer).assertSuccess
    }

    frames.head match {
      case headers: HeadersFrame =>
        assert(!headers.isEndStream, "HEADERS must not end the stream when a body follows")
        val decoded = new HpackDecoder()
          .decode(ByteBuffer.wrap(headers.headerBlock))
          .assertSuccess
          .map { case (name, value, _) => (name, value) }

        assertEquals(decoded.head, (":status", "200"))
        assertEquals(
          decoded.tail,
          List(
            ("te", "trailers"),
            ("content-type", "text/plain"),
            ("x-allowed", "yes"),
            ("x-custom", "kept")
          )
        )
      case other =>
        fail(s"Expected HeadersFrame, got ${other.getClass}")
    }

    assertEquals(frames.length, 2, s"expected HEADERS and DATA frames, got ${frames.map(_.getClass.getSimpleName)}")
    frames.lift(1) match {
      case Some(data: DataFrame) =>
        assert(data.isEndStream, "DATA should end the stream")
        assertEquals(new String(data.data, "UTF-8"), "filtered body")
      case other =>
        fail(s"Expected one DATA frame, got $other")
    }
  }

  test("sendResponse matches forbidden headers case-insensitively and nominates all Connection tokens") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    conn.connection.registerPeerStream(1).assertSuccess
    conn.connection.getStream(1).assertSuccess.get.receiveHeaders(endStream = true).assertSuccess

    val body = "hello".getBytes("UTF-8")
    conn
      .sendResponse(
        1,
        200,
        List(
          ("Connection", "X-Hop, , X-Other"),
          ("connection", "x-third"),
          ("KEEP-ALIVE", "timeout=5"),
          ("X-Hop", "drop-1"),
          ("x-other", "drop-2"),
          ("X-Third", "drop-3"),
          ("TE", "TRAILERS"),
          ("te", "trailers, deflate"),
          ("X-Note", "connection: keep-alive"),
          ("content-length", body.length.toString),
          ("x-allowed", "yes")
        ),
        Some(body)
      )
      .assertSuccess

    val buffer = ByteBuffer.wrap(channel.getWrittenData)
    val frames = scala.collection.mutable.ListBuffer[H2ParsedFrame]()
    while buffer.remaining >= H2Frame.HeaderSize do {
      frames += H2FrameCodec.parseFrame(buffer).assertSuccess
    }

    frames.head match {
      case headers: HeadersFrame =>
        val decoded = new HpackDecoder()
          .decode(ByteBuffer.wrap(headers.headerBlock))
          .assertSuccess
          .map { case (name, value, _) => (name, value) }

        assertEquals(decoded.head, (":status", "200"))
        assertEquals(
          decoded.tail,
          List(
            ("te", "TRAILERS"),
            ("x-note", "connection: keep-alive"),
            ("content-length", body.length.toString),
            ("x-allowed", "yes")
          )
        )
        val forbidden = Set("connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade")
        assert(
          decoded.tail.forall { case (name, _) =>
            val lower = name.toLowerCase(java.util.Locale.ROOT)
            !forbidden.contains(lower) && lower != "x-hop" && lower != "x-other" && lower != "x-third"
          },
          s"forbidden or nominated headers survived: ${decoded.tail}"
        )
      case other =>
        fail(s"Expected HeadersFrame, got ${other.getClass}")
    }

    assertEquals(frames.length, 2, s"expected HEADERS and DATA frames, got ${frames.map(_.getClass.getSimpleName)}")
    frames.lift(1) match {
      case Some(data: DataFrame) =>
        assertEquals(new String(data.data, "UTF-8"), "hello")
      case other =>
        fail(s"Expected one DATA frame, got $other")
    }
  }

  test("sendResponse splits a large header block across HEADERS and CONTINUATION frames") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val largeValue = "~" * (24 * 1024)

    conn.connection.registerPeerStream(1).assertSuccess
    conn.connection.getStream(1).assertSuccess.get.receiveHeaders(endStream = true).assertSuccess

    val probeHeaders = List((":status", "200"), ("x-large", largeValue), ("content-type", "text/plain"))
    val probeBuffer = ByteBuffer.allocate(H2Frame.DefaultSettings.MaxHeaderListSize)
    val encodedLength = new HpackEncoder().encode(probeHeaders, probeBuffer).assertSuccess
    assert(
      encodedLength > H2Frame.DefaultMaxFrameSize && encodedLength <= H2Frame.DefaultSettings.MaxHeaderListSize,
      s"fixture header block length $encodedLength must exceed ${H2Frame.DefaultMaxFrameSize} and stay within ${H2Frame.DefaultSettings.MaxHeaderListSize}"
    )

    val body = "ok".getBytes("UTF-8")
    conn
      .sendResponse(1, 200, List(("x-large", largeValue), ("content-type", "text/plain")), Some(body))
      .assertSuccess

    val frames = scala.collection.mutable.ListBuffer[H2ParsedFrame]()
    val buffer = ByteBuffer.wrap(channel.getWrittenData)
    while buffer.hasRemaining do {
      frames += H2FrameCodec.parseFrame(buffer, H2Frame.DefaultMaxFrameSize).assertSuccess
    }
    val frameList = frames.toList

    val headerFrame = frameList.headOption match {
      case Some(headers: HeadersFrame) => headers
      case other => fail(s"expected first frame to be HEADERS, got ${other.map(_.getClass.getSimpleName)}")
    }
    assertEquals(headerFrame.streamId, 1)
    assert(!headerFrame.isEndHeaders, "HEADERS must not carry END_HEADERS when CONTINUATION follows")
    assert(!headerFrame.isEndStream, "HEADERS must not carry END_STREAM when DATA follows")
    assert(
      headerFrame.header.length <= H2Frame.DefaultMaxFrameSize,
      s"HEADERS payload ${headerFrame.header.length} exceeds maxFrameSize"
    )

    val (continuationFrames, tail) = frameList.tail.span {
      case _: ContinuationFrame => true
      case _ => false
    }
    val continuations = continuationFrames.collect { case cont: ContinuationFrame => cont }
    assert(continuations.nonEmpty, "expected at least one CONTINUATION frame")
    assert(continuations.forall(_.streamId == 1), "all CONTINUATION frames must target stream 1")
    assert(continuations.forall(cont => !cont.header.isEndStream), "CONTINUATION must not carry END_STREAM")
    assert(
      continuations.forall(_.header.length <= H2Frame.DefaultMaxFrameSize),
      "every CONTINUATION payload must stay within maxFrameSize"
    )
    assert(continuations.dropRight(1).forall(cont => !cont.isEndHeaders), "only the final frame sets END_HEADERS")
    assert(continuations.last.isEndHeaders, "final CONTINUATION must carry END_HEADERS")

    tail match {
      case List(data: DataFrame) =>
        assert(data.isEndStream, "DATA after the final CONTINUATION must carry END_STREAM")
        assertEquals(new String(data.data, "UTF-8"), "ok")
      case other =>
        fail(s"expected a single DATA frame after the final CONTINUATION, got ${other.map(_.getClass.getSimpleName)}")
    }

    val assembled = (List(headerFrame.headerBlock) ++ continuations.map(_.headerBlock))
      .foldLeft(Array.emptyByteArray)(_ ++ _)
    assertEquals(assembled.length, encodedLength, "assembled header block length mismatch")
    val decoded = new HpackDecoder()
      .decode(ByteBuffer.wrap(assembled))
      .assertSuccess
      .map { case (name, value, _) => (name, value) }
      .toMap
    assertEquals(decoded.get(":status"), Some("200"))
    assertEquals(decoded.get("x-large"), Some(largeValue))
    assertEquals(decoded.get("content-type"), Some("text/plain"))
  }

  // ============================================================================
  // Shutdown
  // ============================================================================

  test("shutdown sends GOAWAY frame") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    conn.shutdown(H2ErrorCode.NoError, "server shutting down").assertSuccess

    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case goaway: GoAwayFrame =>
        assertEquals(goaway.errorCode, H2ErrorCode.NoError.value)
        assertEquals(new String(goaway.debugData, "UTF-8"), "server shutting down")
      case other =>
        fail(s"Expected GoAwayFrame, got ${other.getClass}")
    }
  }

  test("peer GOAWAY with an unknown code is recorded and stops the request loop") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    val goaway = GoAwayFrame(H2FrameHeader(8, H2Frame.FrameType.GoAway, 0, 0), 0, 0xffffffff, Array.emptyByteArray)
    val encodedGoaway = H2FrameCodec.encode(goaway)
    val goawayBytes = new Array[Byte](encodedGoaway.remaining)
    encodedGoaway.get(goawayBytes)

    val ping = H2FrameCodec.pingFrame(Array[Byte]('h', '2', 's', 'p', 'e', 'c', 0, 0), ack = false)
    val encodedPing = H2FrameCodec.encode(ping)
    val pingBytes = new Array[Byte](encodedPing.remaining)
    encodedPing.get(pingBytes)

    channel.setReadData(goawayBytes ++ pingBytes)

    conn.receiveRequest().assertFailure match {
      case H2ServerConnection.PeerGoaway => ()
      case other => fail(s"Expected PeerGoaway, got $other")
    }
    assert(conn.connection.isGoingAway.assertSuccess)
    assertEquals(conn.connection.goawayErrorCode.assertSuccess, H2ErrorCode.NoError)
  }

  test("peer GOAWAY with a known code records that code and stops the request loop") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    val goaway = H2FrameCodec.goAwayFrame(0, H2ErrorCode.ProtocolError, Array.emptyByteArray)
    val encodedGoaway = H2FrameCodec.encode(goaway)
    val goawayBytes = new Array[Byte](encodedGoaway.remaining)
    encodedGoaway.get(goawayBytes)
    channel.setReadData(goawayBytes)

    conn.receiveRequest().assertFailure match {
      case H2ServerConnection.PeerGoaway => ()
      case other => fail(s"Expected PeerGoaway, got $other")
    }
    assert(conn.connection.isGoingAway.assertSuccess)
    assertEquals(conn.connection.goawayErrorCode.assertSuccess, H2ErrorCode.ProtocolError)
  }

  // ============================================================================
  // Full Accept Flow
  // ============================================================================

  // ============================================================================
  // CONTINUATION Flood Protection (CVE-2024-27316)
  // ============================================================================

  test("readContinuationFrames rejects header list exceeding maxHeaderListSize") {
    val channel = new MockChannel()
    val settings = H2Settings.create(maxHeaderListSize = 64).assertSuccess
    val conn = H2ServerConnection(channel, settings).assertSuccess

    // Build a HEADERS frame WITHOUT END_HEADERS (triggers CONTINUATION reading)
    val initialBlock = new Array[Byte](32)
    val headersFrame = H2FrameCodec.headersFrame(1, initialBlock, endStream = true, endHeaders = false)
    val headersEncoded = H2FrameCodec.encode(headersFrame)
    val headersBytes = new Array[Byte](headersEncoded.remaining)
    headersEncoded.get(headersBytes)

    // Build a CONTINUATION frame that pushes total over the limit (32 + 50 = 82 > 64)
    val contBlock = new Array[Byte](50)
    val contFrame = H2FrameCodec.continuationFrame(1, contBlock, endHeaders = false)
    val contEncoded = H2FrameCodec.encode(contFrame)
    val contBytes = new Array[Byte](contEncoded.remaining)
    contEncoded.get(contBytes)

    channel.setReadData(headersBytes ++ contBytes)

    // receiveRequest should fail — either size limit or stream error
    val result = conn.receiveRequest()
    assert(result.isFailure, "Should reject oversized header list")

    // Verify GOAWAY was sent (connection-level error response)
    val written = channel.getWrittenData
    val buffer = java.nio.ByteBuffer.wrap(written)
    var foundGoaway = false
    while buffer.remaining >= H2Frame.HeaderSize && !foundGoaway do {
      val pos = buffer.position
      val length =
        ((buffer.get(pos) & 0xff) << 16) | ((buffer.get(pos + 1) & 0xff) << 8) | (buffer.get(pos + 2) & 0xff)
      val frameType = buffer.get(pos + 3) & 0xff
      if frameType == H2Frame.FrameType.GoAway then foundGoaway = true
      buffer.position(pos + H2Frame.HeaderSize + length): Unit
    }
    assert(foundGoaway, "Server should have sent GOAWAY frame")
  }

  test("default maxHeaderListSize is 64KB") {
    assertEquals(H2Frame.DefaultSettings.MaxHeaderListSize, 65536)
  }

  // ============================================================================
  // Full Accept Flow
  // ============================================================================

  test("H2ServerConnection.accept performs full handshake") {
    val channel = new MockChannel()

    // Prepare client preface
    val clientSettings = List(SettingsEntry(H2Frame.SettingsParam.MaxConcurrentStreams, 100))
    val settingsFrame = H2FrameCodec.settingsFrame(clientSettings)
    val encodedSettings = H2FrameCodec.encode(settingsFrame)
    val settingsBytes = new Array[Byte](encodedSettings.remaining)
    encodedSettings.get(settingsBytes)

    val clientPreface = H2Frame.ConnectionPreface ++ settingsBytes
    channel.setReadData(clientPreface)

    // Accept connection
    val conn = H2ServerConnection.accept(channel).assertSuccess

    // Verify handshake completed
    val peerSettings = conn.connection.peerSettings.assertSuccess
    assertEquals(peerSettings.maxConcurrentStreams, 100)

    // Verify server sent SETTINGS and SETTINGS ACK
    val written = channel.getWrittenData
    val buffer = ByteBuffer.wrap(written)

    // First frame: server SETTINGS
    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case settings: SettingsFrame =>
        assert(!settings.isAck, "First should be server SETTINGS")
      case other =>
        fail(s"Expected SettingsFrame, got ${other.getClass}")
    }

    // Second frame: SETTINGS ACK
    H2FrameCodec.parseFrame(buffer).assertSuccess match {
      case settings: SettingsFrame =>
        assert(settings.isAck, "Second should be SETTINGS ACK")
      case other =>
        fail(s"Expected SettingsFrame ACK, got ${other.getClass}")
    }
  }

  test("SETTINGS initial-window overflow sends GOAWAY(FLOW_CONTROL_ERROR)") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess

    val stream = conn.connection.registerPeerStream(1).assertSuccess
    stream.receiveHeaders(endStream = false).assertSuccess
    stream.replenishSendWindow(Int.MaxValue - 65535).assertSuccess
    assertEquals(stream.sendWindow.assertSuccess, Int.MaxValue)

    val settings = H2FrameCodec.settingsFrame(
      List(SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, 65536))
    )
    val encoded = H2FrameCodec.encode(settings)
    val bytes = new Array[Byte](encoded.remaining)
    encoded.get(bytes)
    channel.setReadData(bytes)

    conn.receiveRequest().assertFailure match {
      case H2Error.ConnectionError(H2ErrorCode.FlowControlError, _) => ()
      case other => fail(s"Expected ConnectionError(FlowControlError), got $other")
    }

    val written = ByteBuffer.wrap(channel.getWrittenData)
    val frames = scala.collection.mutable.ListBuffer[H2ParsedFrame]()
    while written.remaining >= H2Frame.HeaderSize do {
      frames += H2FrameCodec.parseFrame(written).assertSuccess
    }

    frames.collectFirst { case goaway: GoAwayFrame => goaway } match {
      case Some(goaway) =>
        assertEquals(goaway.errorCode, H2ErrorCode.FlowControlError.value)
        assert(goaway.lastStreamId >= 0, s"negative last stream ID ${goaway.lastStreamId}")
        assert(goaway.lastStreamId <= 1, s"last stream ID ${goaway.lastStreamId} beyond the peer stream")
      case None => fail(s"Expected a GOAWAY frame, got ${frames.map(_.getClass.getSimpleName)}")
    }
  }

  // ============================================================================
  // Trailer HEADERS across CONTINUATION frames
  // ============================================================================

  test("receiveRequest accepts a single-frame trailer HEADERS block") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val frames = requestPrefix() :+ H2FrameCodec.headersFrame(
      1,
      trailer,
      endStream = true,
      endHeaders = true
    )
    channel.setReadData(encodeFrames(frames))

    val (streamId, headers, body) = conn.receiveRequest().assertSuccess
    assertEquals(streamId, 1)
    assertEquals(headers.find(_._1 == ":method").map(_._2), Some("GET"))
    assertEquals(body.map(bytes => new String(bytes, "UTF-8")), Some("body"))
    val written = parseFrames(channel.getWrittenData)
    assert(!written.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST_STREAM: $written")
    assert(!written.exists { case _: GoAwayFrame => true; case _ => false }, s"unexpected GOAWAY: $written")
  }

  test("receiveRequest accepts a trailer HEADERS block split across one CONTINUATION frame") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = requestPrefix() ++ List(
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (streamId, _, body) = conn.receiveRequest().assertSuccess
    assertEquals(streamId, 1)
    assertEquals(body.map(bytes => new String(bytes, "UTF-8")), Some("body"))
    val written = parseFrames(channel.getWrittenData)
    assert(!written.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST_STREAM: $written")
    assert(!written.exists { case _: GoAwayFrame => true; case _ => false }, s"unexpected GOAWAY: $written")
  }

  test("receiveRequest accepts a trailer HEADERS block split across two CONTINUATION frames") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val first = trailer.length / 3
    val second = (2 * trailer.length) / 3
    val frames = requestPrefix() ++ List(
      H2FrameCodec.headersFrame(1, trailer.take(first), endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.slice(first, second), endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(second), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    val (streamId, _, body) = conn.receiveRequest().assertSuccess
    assertEquals(streamId, 1)
    assertEquals(body.map(bytes => new String(bytes, "UTF-8")), Some("body"))
    val written = parseFrames(channel.getWrittenData)
    assert(!written.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST_STREAM: $written")
    assert(!written.exists { case _: GoAwayFrame => true; case _ => false }, s"unexpected GOAWAY: $written")
  }

  test("receiveRequest rejects a pseudo-header carried in a trailer CONTINUATION fragment") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val fragments = encodeHeaderChunks(List(List(("x-trailer", "value")), List((":path", "/evil"))))
    val frames = requestPrefix() ++ List(
      H2FrameCodec.headersFrame(1, fragments.head, endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, fragments(1), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveRequest().assertFailure match {
      case H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some(message)) =>
        assert(message.contains("Pseudo-header in trailers"), message)
      case other => fail(s"Expected StreamError(PROTOCOL_ERROR, Pseudo-header in trailers), got $other")
    }
    val written = parseFrames(channel.getWrittenData)
    val rst = written.collectFirst { case rst: RstStreamFrame => rst }
    assert(
      rst.exists(frame => frame.streamId == 1 && frame.errorCode == H2ErrorCode.ProtocolError.value),
      s"expected RST_STREAM(PROTOCOL_ERROR) on stream 1, got $written"
    )
    assert(!written.exists { case _: GoAwayFrame => true; case _ => false }, s"unexpected GOAWAY: $written")
  }

  test("receiveRequest rejects an interleaved frame during a split trailer block with GOAWAY(PROTOCOL_ERROR)") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = requestPrefix() ++ List(
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = true, endHeaders = false),
      H2FrameCodec.pingFrame(Array.fill[Byte](8)(0), ack = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveRequest().assertFailure match {
      case H2Error.ConnectionError(H2ErrorCode.ProtocolError, Some(message)) =>
        assert(message.contains("Expected CONTINUATION"), message)
      case other => fail(s"Expected ConnectionError(PROTOCOL_ERROR), got $other")
    }
    val written = parseFrames(channel.getWrittenData)
    val goaway = written.collectFirst { case goaway: GoAwayFrame => goaway }
    assert(
      goaway.exists(_.errorCode == H2ErrorCode.ProtocolError.value),
      s"expected GOAWAY(PROTOCOL_ERROR), got $written"
    )
  }

  test("receiveRequest rejects a trailer HEADERS without END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val frames = requestPrefix() :+ H2FrameCodec.headersFrame(
      1,
      trailer,
      endStream = false,
      endHeaders = true
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveRequest().assertFailure match {
      case H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some(message)) =>
        assert(message.contains("Second HEADERS without END_STREAM"), message)
      case other => fail(s"Expected StreamError(PROTOCOL_ERROR), got $other")
    }
    val written = parseFrames(channel.getWrittenData)
    val rst = written.collectFirst { case rst: RstStreamFrame => rst }
    assert(
      rst.exists(frame => frame.streamId == 1 && frame.errorCode == H2ErrorCode.ProtocolError.value),
      s"expected RST_STREAM(PROTOCOL_ERROR), got $written"
    )
  }

  test("receiveRequest rejects a split trailer HEADERS without END_STREAM") {
    val channel = new MockChannel()
    val conn = H2ServerConnection(channel).assertSuccess
    val trailer = encodeHeaderBlock(List(("x-trailer", "value")))
    val split = trailer.length / 2
    val frames = requestPrefix() ++ List(
      H2FrameCodec.headersFrame(1, trailer.take(split), endStream = false, endHeaders = false),
      H2FrameCodec.continuationFrame(1, trailer.drop(split), endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveRequest().assertFailure match {
      case H2Error.StreamError(1, H2ErrorCode.ProtocolError, Some(message)) =>
        assert(message.contains("Second HEADERS without END_STREAM"), message)
      case other => fail(s"Expected StreamError(PROTOCOL_ERROR), got $other")
    }
    val written = parseFrames(channel.getWrittenData)
    val rst = written.collectFirst { case rst: RstStreamFrame => rst }
    assert(
      rst.exists(frame => frame.streamId == 1 && frame.errorCode == H2ErrorCode.ProtocolError.value),
      s"expected RST_STREAM(PROTOCOL_ERROR), got $written"
    )
  }

  test("receiveRequest rejects oversized trailer continuation bytes with GOAWAY(COMPRESSION_ERROR)") {
    val channel = new MockChannel()
    val settings = H2Settings.create(maxHeaderListSize = 200).assertSuccess
    val conn = H2ServerConnection(channel, settings).assertSuccess
    val initialFragment = new Array[Byte](100)
    val continuationFragment = new Array[Byte](150)
    val frames = requestPrefix() ++ List(
      H2FrameCodec.headersFrame(1, initialFragment, endStream = true, endHeaders = false),
      H2FrameCodec.continuationFrame(1, continuationFragment, endHeaders = true)
    )
    channel.setReadData(encodeFrames(frames))

    conn.receiveRequest().assertFailure match {
      case H2Error.ConnectionError(H2ErrorCode.CompressionError, Some(message)) =>
        assert(message.contains("exceeds limit"), message)
      case other => fail(s"Expected ConnectionError(COMPRESSION_ERROR), got $other")
    }
    val written = parseFrames(channel.getWrittenData)
    val goaway = written.collectFirst { case goaway: GoAwayFrame => goaway }
    assert(
      goaway.exists(_.errorCode == H2ErrorCode.CompressionError.value),
      s"expected GOAWAY(COMPRESSION_ERROR), got $written"
    )
    assert(!written.exists { case _: RstStreamFrame => true; case _ => false }, s"unexpected RST_STREAM: $written")
  }
}
