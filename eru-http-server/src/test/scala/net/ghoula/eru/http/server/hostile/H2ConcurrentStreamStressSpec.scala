package net.ghoula.eru.http.server.hostile

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}
import scala.concurrent.duration.*
import scala.util.Try

import net.ghoula.eru.EruRuntime
import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.h2.*
import net.ghoula.eru.http.hostile.HostileTestBase

/** Concurrent-stream stress over the HTTP/2 connection state machine.
  *
  * Sixteen peer streams are opened and then driven through HEADERS, DATA, RST_STREAM, and direct
  * stream/connection window calls in an interleaved order. The spec asserts that a reset stream is
  * Closed and rejects further DATA, that a received GOAWAY records a valid last stream ID, and that
  * no new stream is accepted after GOAWAY. A second case drives a HEADERS frame without
  * END_HEADERS, a CONTINUATION frame, and an RST_STREAM on another stream through the server
  * connection. The whole sequence must finish within five seconds.
  *
  * The state assertions are made directly on [[H2Connection]] and [[H2Stream]]. The raw TLS server
  * harness (`RawH2Server`) drives a client, not the server-side stream map this spec checks; the
  * server wire behavior is covered by `H2GoAwayCloseSpec`.
  */
class H2ConcurrentStreamStressSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def munitTimeout: Duration = 15.seconds

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  test("16 interleaved peer streams keep state and flow control consistent") {
    requireHostileMode()

    val startedAt = System.nanoTime()
    val connection = H2Connection.server().assertSuccess

    val streams = (0 until 16).map { index =>
      val streamId = index * 2 + 1
      val stream = connection.registerPeerStream(streamId).assertSuccess
      stream.receiveHeaders(endStream = false).assertSuccess
      (streamId, stream)
    }.toList

    streams.zipWithIndex.foreach { case ((streamId, stream), index) =>
      index % 4 match {
        case 0 =>
          stream.receiveData(endStream = false).assertSuccess
          assertEquals(stream.state.assertSuccess, H2StreamState.Open)

        case 1 =>
          stream.reset().assertSuccess
          assertEquals(stream.state.assertSuccess, H2StreamState.Closed)
          assert(
            !stream.canReceive(H2Frame.FrameType.Data).isSuccess,
            s"stream $streamId accepted DATA after RST"
          )

        case 2 =>
          stream.receiveData(endStream = true).assertSuccess
          assertEquals(stream.state.assertSuccess, H2StreamState.HalfClosedRemote)

        case _ =>
          stream.receiveHeaders(endStream = true).assertSuccess
          assertEquals(stream.state.assertSuccess, H2StreamState.HalfClosedRemote)
      }

      if stream.state.assertSuccess != H2StreamState.Closed then {
        connection.consumeConnectionReceiveWindow(1).assertSuccess
        connection.replenishConnectionReceiveWindow(1).assertSuccess
        stream.consumeReceiveWindow(0).assertSuccess
        stream.replenishReceiveWindow(0).assertSuccess
        ()
      }
    }

    val (resetStreamId, resetStream) =
      streams.find { case (_, stream) => stream.state.assertSuccess == H2StreamState.Closed }.get

    resetStream.receiveData(endStream = false).assertFailure match {
      case H2Error.StreamStateViolation(streamId, _) => assertEquals(streamId, resetStreamId)
      case other => fail(s"expected StreamStateViolation on reset stream, got $other")
    }

    val lastProcessed = streams.map(_._1).max
    connection.receiveGoaway(lastProcessed, H2ErrorCode.NoError).assertSuccess
    assertEquals(connection.receivedGoawayLastStreamId.assertSuccess, Some(lastProcessed))
    assert(connection.isGoingAway.assertSuccess, "connection must be going away after GOAWAY")
    assert(!connection.canCreateStreams.assertSuccess, "no new stream after GOAWAY")

    connection.registerPeerStream(lastProcessed + 2).assertFailure match {
      case H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError) =>
        assert(message.contains("GOAWAY"), s"expected GOAWAY rejection, got: $message")
      case other => fail(s"expected ProtocolViolation after GOAWAY, got $other")
    }

    val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L
    assert(elapsedMillis < 5000L, s"stress sequence took ${elapsedMillis}ms")
  }

  private final class MockChannel extends WritableByteChannel with ReadableByteChannel {
    private val writtenData = scala.collection.mutable.ArrayBuffer.empty[Byte]
    private var readData = Array.emptyByteArray
    private var readOffset = 0

    def setReadData(data: Array[Byte]): Unit = {
      readData = data
      readOffset = 0
    }

    def getWrittenData: Array[Byte] = writtenData.toArray

    override def read(dst: ByteBuffer): Int =
      if readOffset >= readData.length then -1
      else {
        val toRead = math.min(dst.remaining, readData.length - readOffset)
        dst.put(readData, readOffset, toRead)
        readOffset += toRead
        toRead
      }

    override def write(src: ByteBuffer): Int = {
      val bytes = new Array[Byte](src.remaining)
      src.get(bytes)
      writtenData ++= bytes
      bytes.length
    }

    override def isOpen: Boolean = true

    override def close(): Unit = ()
  }

  private def encodeAll(frames: List[H2ParsedFrame]): Array[Byte] = {
    val buffers = frames.map(H2FrameCodec.encode)
    val all = ByteBuffer.allocate(buffers.map(_.remaining).sum)
    buffers.foreach(all.put)
    all.flip()
    val bytes = new Array[Byte](all.remaining)
    all.get(bytes)
    bytes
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

  private def writtenFrames(bytes: Array[Byte]): List[H2ParsedFrame] = {
    val buffer = ByteBuffer.wrap(bytes)
    val frames = scala.collection.mutable.ListBuffer.empty[H2ParsedFrame]
    while buffer.remaining >= H2Frame.HeaderSize do {
      frames += H2FrameCodec.parseFrame(buffer).assertSuccess
    }
    frames.toList
  }

  test("HEADERS with CONTINUATION completes while a reset stream stays Closed") {
    requireHostileMode()

    val channel = new MockChannel
    val server = H2ServerConnection(channel).assertSuccess

    val block = headerBlock(
      List(
        ":method" -> "GET",
        ":scheme" -> "https",
        ":path" -> "/",
        ":authority" -> "localhost"
      )
    )
    val split = math.max(1, block.length / 2)

    channel.setReadData(
      encodeAll(
        List(
          H2FrameCodec.headersFrame(1, block.take(split), endStream = true, endHeaders = false),
          H2FrameCodec.continuationFrame(1, block.drop(split), endHeaders = true)
        )
      )
    )

    val (streamId, receivedHeaders, body) = server.receiveRequest().assertSuccess
    assertEquals(streamId, 1)
    assert(
      receivedHeaders.contains((":method", "GET")),
      s"header block did not complete across CONTINUATION: $receivedHeaders"
    )
    assertEquals(body, None)

    val resetTarget = server.connection.registerPeerStream(3).assertSuccess
    resetTarget.receiveHeaders(endStream = false).assertSuccess
    channel.setReadData(encodeAll(List(H2FrameCodec.rstStreamFrame(3, H2ErrorCode.Cancel))))

    // The RST is applied, then the reader hits EOF waiting for the next request.
    val _ = server.receiveRequest().attempt.unsafeRunSync()
    assertEquals(resetTarget.state.assertSuccess, H2StreamState.Closed)
    assertEquals(server.connection.getStream(3).assertSuccess, None)
  }

  test("WINDOW_UPDATE frames move the stream and connection send windows") {
    requireHostileMode()

    val channel = new MockChannel
    val server = H2ServerConnection(channel).assertSuccess
    val stream1 = server.connection.registerPeerStream(1).assertSuccess
    stream1.receiveHeaders(endStream = false).assertSuccess

    assertEquals(stream1.sendWindow.assertSuccess, 65535)
    assertEquals(server.connection.connectionSendWindow.assertSuccess, 65535)

    channel.setReadData(
      encodeAll(
        List(
          H2FrameCodec.windowUpdateFrame(1, 1000),
          H2FrameCodec.windowUpdateFrame(0, 1000),
          H2FrameCodec.headersFrame(
            3,
            headerBlock(
              List(
                ":method" -> "GET",
                ":scheme" -> "https",
                ":path" -> "/",
                ":authority" -> "localhost"
              )
            ),
            endStream = true,
            endHeaders = true
          )
        )
      )
    )

    val (streamId, _, _) = server.receiveRequest().assertSuccess
    assertEquals(streamId, 3)
    assertEquals(server.connection.getStream(1).assertSuccess.map(_.sendWindow.assertSuccess), Some(66535))
    assertEquals(server.connection.connectionSendWindow.assertSuccess, 66535)
  }

  test("connection WINDOW_UPDATE overflow sends GOAWAY(FLOW_CONTROL_ERROR)") {
    requireHostileMode()

    val channel = new MockChannel
    val server = H2ServerConnection(channel).assertSuccess
    val stream1 = server.connection.registerPeerStream(1).assertSuccess
    stream1.receiveHeaders(endStream = false).assertSuccess
    stream1.replenishSendWindow(Int.MaxValue - 500 - 65535).assertSuccess
    server.connection.replenishConnectionSendWindow(Int.MaxValue - 500 - 65535).assertSuccess

    assertEquals(stream1.sendWindow.assertSuccess, Int.MaxValue - 500)
    assertEquals(server.connection.connectionSendWindow.assertSuccess, Int.MaxValue - 500)

    channel.setReadData(encodeAll(List(H2FrameCodec.windowUpdateFrame(0, 1000))))
    server.receiveRequest().assertFailure match {
      case H2Error.ConnectionError(H2ErrorCode.FlowControlError, _) => ()
      case other => fail(s"expected ConnectionError(FlowControlError), got $other")
    }
    assertEquals(server.connection.connectionSendWindow.assertSuccess, Int.MaxValue - 500)
    assertEquals(stream1.sendWindow.assertSuccess, Int.MaxValue - 500)

    val goaways = writtenFrames(channel.getWrittenData).collect { case goaway: GoAwayFrame => goaway }
    assert(goaways.nonEmpty, "expected a GOAWAY frame")
    assert(
      goaways.exists(_.errorCode == H2ErrorCode.FlowControlError.value),
      s"expected FLOW_CONTROL_ERROR, got ${goaways.map(_.errorCode)}"
    )
  }

  test("stream WINDOW_UPDATE overflow sends RST_STREAM(FLOW_CONTROL_ERROR) and keeps the connection") {
    requireHostileMode()

    val channel = new MockChannel
    val server = H2ServerConnection(channel).assertSuccess
    val stream1 = server.connection.registerPeerStream(1).assertSuccess
    stream1.receiveHeaders(endStream = false).assertSuccess
    stream1.replenishSendWindow(Int.MaxValue - 500 - 65535).assertSuccess
    assertEquals(stream1.sendWindow.assertSuccess, Int.MaxValue - 500)

    channel.setReadData(
      encodeAll(
        List(
          H2FrameCodec.windowUpdateFrame(1, 1000),
          H2FrameCodec.headersFrame(
            3,
            headerBlock(
              List(
                ":method" -> "GET",
                ":scheme" -> "https",
                ":path" -> "/",
                ":authority" -> "localhost"
              )
            ),
            endStream = true,
            endHeaders = true
          )
        )
      )
    )

    // The stream overflow is a stream error; the connection continues and serves stream 3.
    val (streamId, _, _) = server.receiveRequest().assertSuccess
    assertEquals(streamId, 3)

    val frames = writtenFrames(channel.getWrittenData)
    val rsts = frames.collect { case rst: RstStreamFrame => rst }
    val goaways = frames.collect { case goaway: GoAwayFrame => goaway }

    assertEquals(rsts.size, 1, s"expected exactly one RST_STREAM, got $rsts")
    assertEquals(rsts.head.header.streamId, 1)
    assertEquals(rsts.head.errorCode, H2ErrorCode.FlowControlError.value)
    assert(goaways.isEmpty, s"stream overflow must not send GOAWAY: $goaways")

    assertEquals(server.connection.isGoingAway.assertSuccess, false)
    assertEquals(server.connection.connectionSendWindow.assertSuccess, 65535)
    assertEquals(stream1.sendWindow.assertSuccess, Int.MaxValue - 500)
  }
}
