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

  test("HEADERS with CONTINUATION completes while a reset stream stays Closed") {
    requireHostileMode()

    val channel = new MockChannel
    val server = H2ServerConnection(channel).assertSuccess

    val encoder = HpackEncoder()
    val buffer = ByteBuffer.allocate(4096)
    val _ = encoder
      .encode(
        List(
          ":method" -> "GET",
          ":scheme" -> "https",
          ":path" -> "/",
          ":authority" -> "localhost"
        ),
        buffer
      )
      .assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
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
}
