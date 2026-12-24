package net.ghoula.eru.http.h2

import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, WritableByteChannel}

import net.ghoula.eru.*
import net.ghoula.eru.http.{Bytes, ChunkStream, HttpError}

/** HTTP/2 client connection handler.
  *
  * Manages a single HTTP/2 connection including:
  *   - Connection preface exchange
  *   - Frame reading/writing
  *   - Request/response mapping to streams
  *   - HPACK encoding/decoding
  *   - Flow control
  *
  * Server push is disabled: the client advertises `ENABLE_PUSH=0`, rejects PUSH_PROMISE, and
  * rejects HEADERS on a peer-initiated stream as connection errors.
  *
  * Uses Eru's effect-based Ref for all state management, ensuring thread-safe and fiber-safe
  * concurrent access without mutable variables.
  *
  * @param channel
  *   the underlying channel (raw or TLS-wrapped)
  * @param connection
  *   the H2Connection state manager
  * @see
  *   [[https://www.rfc-editor.org/rfc/rfc9113#section-3.4 RFC 9113 Section 3.4]]
  */
final class H2ClientConnection private (
  channel: WritableByteChannel & ReadableByteChannel,
  val connection: H2Connection
) {

  /** Read buffer for incoming frames (large enough for max frame + header). */
  private val readBuffer = ByteBuffer.allocate(H2Frame.DefaultMaxFrameSize + H2Frame.HeaderSize)

  /** Pending headers for streams (accumulated before complete response). */
  private val pendingHeaders = new java.util.concurrent.ConcurrentHashMap[Int, List[(String, String)]]()

  /** Pending body chunks for streams (accumulated before END_STREAM). */
  private val pendingBodyChunks =
    new java.util.concurrent.ConcurrentHashMap[Int, scala.collection.mutable.ArrayBuffer[Array[Byte]]]()
  private val pendingBodySizes = new java.util.concurrent.ConcurrentHashMap[Int, java.lang.Long]()

  /** Completed responses ready to be retrieved (headers, optional body). */
  private val completedResponses =
    new java.util.concurrent.ConcurrentHashMap[Int, (List[(String, String)], Option[Array[Byte]])]()

  /** Header block being assembled across CONTINUATION frames.
    *
    * Tuple fields: stream ID, END_STREAM, whether the block is a trailer or informational block,
    * accumulated bytes.
    */
  private var pendingHeaderBlock: Option[(Int, Boolean, Boolean, java.io.ByteArrayOutputStream)] = None

  private val SettingsBudget = 50
  private val SettingsWindowNanos = 10L * 1_000_000_000L
  private val PingBudget = 20
  private val PingWindowNanos = 10L * 1_000_000_000L

  private val settingsBudget = new RingBudget(SettingsBudget, SettingsWindowNanos)
  private val pingBudget = new RingBudget(PingBudget, PingWindowNanos)

  /** Per-frame-type rolling-window budget, mirroring the server's anti-flood guard.
    *
    * A peer SETTINGS frame costs an ACK write; a PING costs a PONG. Without a rate cap a malicious
    * server can flood either and keep the client's receive loop busy indefinitely. Only
    * peer-initiated frames count; the budget is observed on the single frame-read path.
    */
  private final class RingBudget(capacity: Int, windowNanos: Long) {
    private val timestamps = new Array[Long](capacity)
    private var nextIdx = 0
    private var filled = false

    def recordAndCheck(): Boolean = {
      val now = System.nanoTime()
      timestamps(nextIdx) = now
      nextIdx = (nextIdx + 1) % capacity
      if nextIdx == 0 then filled = true

      if !filled then false
      else (now - timestamps(nextIdx)) < windowNanos
    }
  }

  /** A chunk queued for a target stream before or during its header phase. */
  private final case class PendingChunk(bytes: Array[Byte], endStream: Boolean, creditOwed: Boolean)

  /** Single-consumer state for the target stream's incremental response delivery. */
  private final class TargetStream(val streamId: Int, val maxBodyBytes: Long) {
    var headers: Option[List[(String, String)]] = None
    var receivedBytes: Long = 0L
    var ended: Boolean = false
    var terminalError: Option[H2Error] = None
    val pending: scala.collection.mutable.Queue[PendingChunk] = scala.collection.mutable.Queue.empty
  }

  /** Outcome of processing one frame for the current target stream. */
  private sealed trait StreamStep
  private object StreamStep {
    case object Continue extends StreamStep
    final case class HeadersReady(headers: List[(String, String)], hasBody: Boolean) extends StreamStep
    final case class DataChunk(bytes: Array[Byte], endStream: Boolean) extends StreamStep
    case object EndOfBody extends StreamStep
  }

  /** Send the client connection preface.
    *
    * Per RFC 9113 Section 3.4, client must send:
    *   1. Connection preface magic string (24 bytes)
    *   2. SETTINGS frame (may be empty)
    *
    * @return
    *   Eru effect that succeeds if preface was sent
    */
  def sendConnectionPreface(): Eru[H2Error, Unit] = {
    Eru.effect {
      val prefaceBuffer = ByteBuffer.wrap(H2Frame.ConnectionPreface)
      while prefaceBuffer.hasRemaining do {
        channel.write(prefaceBuffer): Unit
      }

      val settingsEntries = connection.localSettings.toEntries()
      val settingsFrame = H2FrameCodec.settingsFrame(settingsEntries)
      val encoded = H2FrameCodec.encode(settingsFrame)
      while encoded.hasRemaining do {
        channel.write(encoded): Unit
      }
    }.mapError(e => H2Error.NetworkError(s"Failed to send connection preface: ${e.getMessage}", Some(e)))
  }

  /** Receive and validate the server's connection preface (SETTINGS frame).
    *
    * @return
    *   Eru effect that succeeds if server SETTINGS were received
    */
  def receiveConnectionPreface(): Eru[H2Error, Unit] = {
    readFrame().flatMap {
      case settings: SettingsFrame if !settings.isAck =>
        connection.applyPeerSettings(settings.settings).flatMap { _ =>
          sendSettingsAck()
        }
      case other =>
        Eru.fail(H2Error.InvalidPreface(s"Expected SETTINGS frame, got ${other.getClass.getSimpleName}"))
    }
  }

  /** Send SETTINGS ACK frame. */
  private def sendSettingsAck(): Eru[H2Error, Unit] = {
    Eru.effect {
      val ackFrame = H2FrameCodec.settingsAckFrame()
      val encoded = H2FrameCodec.encode(ackFrame)
      while encoded.hasRemaining do {
        channel.write(encoded): Unit
      }
    }.mapError(e => H2Error.NetworkError(s"Failed to send SETTINGS ACK: ${e.getMessage}", Some(e)))
  }

  /** Read a single frame from the connection.
    *
    * @return
    *   Eru effect with the parsed frame
    */
  def readFrame(): Eru[H2Error, H2ParsedFrame] = {
    readFrameBytes().flatMap { buffer =>
      H2FrameCodec.parseFrame(buffer, connection.localSettings.maxFrameSize)
    }
  }

  /** Read frame bytes from the channel.
    *
    * The peer must not send a frame larger than the maximum we advertised in our SETTINGS. The
    * check runs before the read buffer's limit is raised, so an oversized frame is a typed protocol
    * error rather than a capacity exception.
    *
    * @return
    *   Eru effect with a ByteBuffer containing the complete frame
    */
  private def readFrameBytes(): Eru[H2Error, ByteBuffer] = {
    Eru.effect {
      readBuffer.clear()
      readBuffer.limit(H2Frame.HeaderSize)
      readExactly(H2Frame.HeaderSize)

      ((readBuffer.get(0) & 0xff) << 16) |
        ((readBuffer.get(1) & 0xff) << 8) |
        (readBuffer.get(2) & 0xff)
    }
      .mapError(e => H2Error.NetworkError(s"Failed to read frame header: ${e.getMessage}", Some(e)))
      .flatMap { length =>
        val max = connection.localSettings.maxFrameSize
        if length > max then
          Eru.fail(
            H2Error.InvalidFrame(
              s"Server frame payload $length exceeds the advertised maxFrameSize $max",
              "RFC 9113 Section 4.2"
            )
          )
        else
          Eru.effect {
            if length > 0 then {
              readBuffer.limit(H2Frame.HeaderSize + length)
              readExactly(H2Frame.HeaderSize + length)
            }

            readBuffer.flip()
            readBuffer
          }.mapError(e => H2Error.NetworkError(s"Failed to read frame: ${e.getMessage}", Some(e)))
      }
  }

  /** Read exactly n bytes from the channel. */
  private def readExactly(n: Int): Unit = {
    while readBuffer.position < n do {
      val bytesRead = channel.read(readBuffer)
      if bytesRead < 0 then {
        throw new java.io.EOFException("Connection closed while reading frame")
      }
    }
  }

  /** Write a frame to the connection.
    *
    * @param frame
    *   the frame to write
    * @return
    *   Eru effect that succeeds if the frame was written
    */
  def writeFrame(frame: H2ParsedFrame): Eru[H2Error, Unit] = {
    Eru.effect {
      val encoded = H2FrameCodec.encode(frame)
      while encoded.hasRemaining do {
        channel.write(encoded): Unit
      }
    }.mapError(e => H2Error.NetworkError(s"Failed to write frame: ${e.getMessage}", Some(e)))
  }

  /** Write a frame sequence inside one effect so another fiber cannot interleave frames between
    * HEADERS and its CONTINUATION frames (RFC 9113 Section 6.10).
    */
  private def writeFrames(frames: List[H2ParsedFrame]): Eru[H2Error, Unit] = {
    Eru.effect {
      frames.foreach { frame =>
        val encoded = H2FrameCodec.encode(frame)
        while encoded.hasRemaining do {
          channel.write(encoded): Unit
        }
      }
    }.mapError(e => H2Error.NetworkError(s"Failed to write frames: ${e.getMessage}", Some(e)))
  }

  /** Send a request on a new stream.
    *
    * @param method
    *   HTTP method
    * @param path
    *   request path
    * @param authority
    *   host:port or host
    * @param scheme
    *   the :scheme pseudo-header value, "https" by default
    * @param headers
    *   additional headers
    * @param body
    *   optional request body; an absent body or a present-but-empty array is sent with END_STREAM
    *   on the request HEADERS frame and no DATA frames
    * @return
    *   Eru effect with the stream ID
    */
  def sendRequest(
    method: String,
    path: String,
    authority: String,
    scheme: String = "https",
    headers: List[(String, String)] = Nil,
    body: Option[Array[Byte]] = None
  ): Eru[H2Error, Int] = {
    connection.createStream().flatMap { stream =>
      val streamId = stream.streamId

      val pseudoHeaders = List(
        (":method", method),
        (":scheme", scheme),
        (":authority", authority),
        (":path", path)
      )

      val allHeaders = pseudoHeaders ++ headers

      connection.peerSettings.flatMap { peerSettings =>
        val headerBuffer = ByteBuffer.allocate(H2Frame.DefaultSettings.MaxHeaderListSize)

        connection.encodeHeaders(allHeaders, headerBuffer).mapError(_.toH2Error).flatMap { _ =>
          headerBuffer.flip()
          val headerBlock = new Array[Byte](headerBuffer.remaining)
          headerBuffer.get(headerBlock)

          val endStream = body.forall(_.isEmpty)
          val headerFrames =
            H2FrameCodec.headersFrames(streamId, headerBlock, peerSettings.maxFrameSize, endStream)

          writeFrames(headerFrames).flatMap { _ =>
            stream.sendHeaders(endStream).flatMap { _ =>
              body match {
                case Some(data) if data.nonEmpty =>
                  sendData(stream, data, endStream = true)
                case _ =>
                  Eru.succeed(streamId)
              }
            }
          }
        }
      }
    }
  }

  /** Send DATA frames for request body.
    *
    * Implements flow control per RFC 9113 Section 5.2. When the flow control window is exhausted,
    * waits for WINDOW_UPDATE frames to replenish it before continuing. This requires the caller to
    * ensure frames are being read concurrently (via receiveResponse) to process WINDOW_UPDATE. When
    * both windows are exhausted, the wait uses the stream window as primary since it is per-stream
    * and more likely to be the bottleneck.
    *
    * @param stream
    *   the stream to send on
    * @param data
    *   the data to send
    * @param endStream
    *   whether this is the last data
    * @return
    *   Eru effect with the stream ID
    */
  private def sendData(stream: H2Stream, data: Array[Byte], endStream: Boolean): Eru[H2Error, Int] = {
    connection.peerSettings.flatMap { peerSettings =>
      val maxDataSize = peerSettings.maxFrameSize

      def sendChunks(offset: Int): Eru[H2Error, Int] = {
        if offset >= data.length then {
          Eru.succeed(stream.streamId)
        } else {
          for {
            streamWindow <- stream.sendWindow
            connWindow <- connection.connectionSendWindow
            remaining = data.length - offset
            allowedByFlow = math.min(math.max(0, streamWindow), math.max(0, connWindow))
            chunkSize = math.min(math.min(remaining, maxDataSize), allowedByFlow)
            result <-
              if chunkSize == 0 then {
                val waitEffect = if streamWindow <= 0 && connWindow <= 0 then {
                  stream.waitForWindowAvailable.eru
                } else if streamWindow <= 0 then {
                  stream.waitForWindowAvailable.eru
                } else {
                  connection.waitForConnectionWindowAvailable.eru
                }
                waitEffect.flatMap { _ =>
                  sendChunks(offset)
                }
              } else {
                val isLast = offset + chunkSize >= data.length
                val chunk = java.util.Arrays.copyOfRange(data, offset, offset + chunkSize)

                connection.consumeConnectionSendWindow(chunkSize).flatMap { _ =>
                  stream.consumeSendWindow(chunkSize).flatMap { _ =>
                    val dataFrame = H2FrameCodec.dataFrame(stream.streamId, chunk, endStream = isLast && endStream)
                    writeFrame(dataFrame).flatMap { _ =>
                      stream.sendData(isLast && endStream).flatMap { _ =>
                        sendChunks(offset + chunkSize)
                      }
                    }
                  }
                }
              }
          } yield result
        }
      }

      sendChunks(0)
    }
  }

  /** Receive a response for a stream (multiplexing-aware).
    *
    * The whole body is collected through the target-stream pipeline used by
    * [[receiveResponseStreaming]], preserving the response tuple and error shapes.
    *
    * @param streamId
    *   the stream ID to receive response for
    * @param maxBodyBytes
    *   maximum cumulative DATA bytes for the stream
    * @return
    *   Eru effect with headers and optional body
    */
  def receiveResponse(
    streamId: Int,
    maxBodyBytes: Long
  ): Eru[H2Error, (List[(String, String)], Option[Array[Byte]])] = {
    Option(completedResponses.remove(streamId)) match {
      case Some((_, Some(body))) if body.length.toLong > maxBodyBytes =>
        Eru.fail(H2Error.BodyTooLarge(streamId, body.length.toLong, maxBodyBytes))
      case Some(response) => Eru.succeed(response)
      case None =>
        val target = newTarget(streamId, maxBodyBytes)
        receiveTargetHeaders(target).flatMap {
          case (headers, false) => Eru.succeed((headers, None))
          case (headers, true) => collectTargetBody(target).map(body => (headers, Some(body)))
        }
    }
  }

  /** Receive response headers and expose the body as a pull-driven [[ChunkStream]].
    *
    * Returns after the target stream's final response HEADERS block is complete. `None` means the
    * final HEADERS carried END_STREAM (no body); `Some(stream)` delivers response DATA
    * incrementally and releases flow-control credit only as chunks are pulled. Chunk stream
    * failures map [[H2Error]] to [[HttpError]] the same way the whole-body client boundary does.
    */
  private[http] def receiveResponseStreaming(
    streamId: Int,
    maxBodyBytes: Long
  ): Eru[H2Error, (List[(String, String)], Option[ChunkStream])] = {
    Option(completedResponses.remove(streamId)) match {
      case Some((_, Some(body))) if body.length.toLong > maxBodyBytes =>
        Eru.fail(H2Error.BodyTooLarge(streamId, body.length.toLong, maxBodyBytes))
      case Some((headers, None)) => Eru.succeed((headers, None))
      case Some((headers, Some(body))) =>
        val stream = if body.isEmpty then ChunkStream.empty else ChunkStream.fromBytes(Bytes.fromArray(body))
        Eru.succeed((headers, Some(stream)))
      case None =>
        val target = newTarget(streamId, maxBodyBytes)
        receiveTargetHeaders(target).map {
          case (headers, false) => (headers, None)
          case (headers, true) => (headers, Some(targetChunkStream(target)))
        }
    }
  }

  /** Create a target-stream consumer, taking over any partially buffered response state. */
  private def newTarget(streamId: Int, maxBodyBytes: Long): TargetStream = {
    val target = new TargetStream(streamId, maxBodyBytes)
    target.headers = Option(pendingHeaders.get(streamId))
    val bufferedChunks = Option(pendingBodyChunks.remove(streamId)).map(_.toList).getOrElse(Nil)
    bufferedChunks.foreach { bytes =>
      if bytes.nonEmpty then target.pending.enqueue(PendingChunk(bytes, endStream = false, creditOwed = false))
    }
    target.receivedBytes = Option(pendingBodySizes.remove(streamId)).map(_.longValue()).getOrElse(0L)
    target
  }

  /** Clean up per-stream bookkeeping once the target stream completes or fails. */
  private def cleanupTarget(target: TargetStream): Unit = {
    pendingHeaders.remove(target.streamId): Unit
    pendingBodyChunks.remove(target.streamId): Unit
    pendingBodySizes.remove(target.streamId): Unit
  }

  /** Read frames until the target stream's final response HEADERS block is complete. */
  private def receiveTargetHeaders(
    target: TargetStream
  ): Eru[H2Error, (List[(String, String)], Boolean)] = {
    target.headers match {
      case Some(headers) => Eru.succeed((headers, true))
      case None =>
        def loop(): Eru[H2Error, (List[(String, String)], Boolean)] =
          readFrame().flatMap { frame =>
            processFrame(frame, target).flatMap {
              case StreamStep.HeadersReady(headers, hasBody) =>
                target.headers = Some(headers)
                if !hasBody then cleanupTarget(target)
                Eru.succeed((headers, hasBody))
              case StreamStep.DataChunk(bytes, endStream) =>
                if bytes.nonEmpty then
                  target.pending.enqueue(PendingChunk(bytes, endStream = endStream, creditOwed = true))
                if endStream then {
                  target.ended = true
                  cleanupTarget(target)
                  Eru.succeed((Nil, true))
                } else loop()
              case StreamStep.EndOfBody =>
                target.ended = true
                cleanupTarget(target)
                Eru.succeed((Nil, false))
              case StreamStep.Continue => loop()
            }
          }
        loop()
    }
  }

  /** Pull one target-stream body chunk, caching terminal failures on the target state. */
  private def pullTargetBody(target: TargetStream): Eru[H2Error, Option[Array[Byte]]] =
    Eru.defer {
      target.terminalError match {
        case Some(error) => Eru.fail(error)
        case None =>
          computeTargetPull(target).attempt.flatMap {
            case Result.Success(value) => Eru.succeed(value)
            case Result.Failure(error) =>
              target.terminalError = Some(error)
              Eru.fail(error)
          }
      }
    }

  private def computeTargetPull(target: TargetStream): Eru[H2Error, Option[Array[Byte]]] = {
    def takePending(): Option[PendingChunk] =
      if target.pending.isEmpty then None
      else {
        val next = target.pending.dequeue()
        if next.bytes.isEmpty then takePending() else Some(next)
      }

    takePending() match {
      case Some(pending) =>
        deliverChunk(target, pending.bytes, pending.endStream, pending.creditOwed)
          .map(_ => Some(pending.bytes))
      case None =>
        if target.ended then {
          cleanupTarget(target)
          Eru.succeed(None)
        } else readTargetBodyLoop(target)
    }
  }

  private def readTargetBodyLoop(target: TargetStream): Eru[H2Error, Option[Array[Byte]]] =
    readFrame().flatMap { frame =>
      processFrame(frame, target).flatMap {
        case StreamStep.Continue => readTargetBodyLoop(target)
        case StreamStep.HeadersReady(_, _) =>
          Eru.fail(
            H2Error.ProtocolViolation(
              s"Unexpected response headers on stream ${target.streamId}",
              H2ErrorCode.ProtocolError
            )
          )
        case StreamStep.EndOfBody =>
          target.ended = true
          cleanupTarget(target)
          Eru.succeed(None)
        case StreamStep.DataChunk(bytes, endStream) =>
          if endStream then {
            target.ended = true
            cleanupTarget(target)
          }
          deliverChunk(target, bytes, endStream, creditOwed = true).map(_ => Some(bytes))
      }
    }

  /** Release receive-window credit for a delivered chunk. Connection credit is always released;
    * stream credit is released only while the stream has not received END_STREAM.
    */
  private def deliverChunk(
    target: TargetStream,
    bytes: Array[Byte],
    endStream: Boolean,
    creditOwed: Boolean
  ): Eru[H2Error, Unit] = {
    val increment = bytes.length
    if !creditOwed || increment == 0 then Eru.unit
    else {
      val connUpdate = H2FrameCodec.windowUpdateFrame(0, increment)
      writeFrame(connUpdate).flatMap { _ =>
        connection.replenishConnectionReceiveWindow(increment).flatMap { _ =>
          if endStream then Eru.unit
          else {
            val streamUpdate = H2FrameCodec.windowUpdateFrame(target.streamId, increment)
            writeFrame(streamUpdate).flatMap { _ =>
              connection.getStream(target.streamId).flatMap {
                case Some(stream) => stream.replenishReceiveWindow(increment).map(_ => ())
                case None => Eru.unit
              }
            }
          }
        }
      }
    }
  }

  /** Collect the target body through the streaming pipeline for the whole-body API. */
  private def collectTargetBody(target: TargetStream): Eru[H2Error, Array[Byte]] = {
    val out = new java.io.ByteArrayOutputStream()
    def loop(): Eru[H2Error, Array[Byte]] =
      pullTargetBody(target).flatMap {
        case None => Eru.succeed(out.toByteArray)
        case Some(bytes) =>
          out.write(bytes, 0, bytes.length)
          loop()
      }
    loop()
  }

  /** Wrap the internal target stream as a [[ChunkStream]], mapping typed errors at the boundary. */
  private def targetChunkStream(target: TargetStream): ChunkStream =
    ChunkStream.eval(nextChunk(target))

  private def nextChunk(target: TargetStream): Eru[Nothing, ChunkStream] =
    pullTargetBody(target).attempt.map {
      case Result.Success(None) => ChunkStream.Empty
      case Result.Success(Some(bytes)) =>
        ChunkStream.fromBytes(Bytes.fromArray(bytes)) ++ ChunkStream.eval(nextChunk(target))
      case Result.Failure(error) => ChunkStream.Fail(h2BodyErrorToHttpError(error))
    }

  /** Map internal HTTP/2 errors to the shared [[HttpError]] surface of [[ChunkStream]]. */
  private def h2BodyErrorToHttpError(error: H2Error): HttpError = error match {
    case H2Error.ConnectionError(code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 connection error ($code): ${msg.getOrElse("")}", "RFC 9113")
    case H2Error.StreamError(streamId, code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId error ($code): ${msg.getOrElse("")}", "RFC 9113")
    case H2Error.InvalidFrame(msg, _) =>
      HttpError.ProtocolError(s"HTTP/2 invalid frame: $msg", "RFC 9113")
    case H2Error.InvalidPreface(msg) =>
      HttpError.ProtocolError(s"HTTP/2 invalid preface: $msg", "RFC 9113 Section 3.4")
    case H2Error.FlowControlViolation(_, msg) =>
      HttpError.ProtocolError(s"HTTP/2 flow control error: $msg", "RFC 9113 Section 5.2")
    case H2Error.StreamStateViolation(streamId, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId state error: $msg", "RFC 9113 Section 5.1")
    case H2Error.SettingsError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 settings error: $msg", "RFC 9113 Section 6.5")
    case H2Error.CompressionError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 compression error: $msg", "RFC 7541")
    case H2Error.ProtocolViolation(msg, code) =>
      HttpError.ProtocolError(s"HTTP/2 protocol violation ($code): $msg", "RFC 9113")
    case H2Error.BodyTooLarge(_, size, limit) =>
      HttpError.NetworkError(s"Response body exceeds maxResponseBytes=$limit bytes (received $size)", None)
    case H2Error.NetworkError(msg, cause) =>
      HttpError.NetworkError(s"HTTP/2 network error: $msg", cause)
  }

  /** Buffer a completed response for a stream other than the current target.
    *
    * The map is bounded by the client's advertised `maxConcurrentStreams`. A peer that completes
    * more responses than that without the caller consuming them fails the connection instead of
    * growing the map without limit.
    */
  private def storeCompleted(
    sid: Int,
    response: (List[(String, String)], Option[Array[Byte]])
  ): Eru[H2Error, Option[(List[(String, String)], Option[Array[Byte]])]] = {
    val limit = connection.localSettings.maxConcurrentStreams
    val exceeded = completedResponses.synchronized {
      if completedResponses.size >= limit then true
      else {
        completedResponses.put(sid, response)
        false
      }
    }
    if exceeded then
      Eru.fail(
        H2Error.ConnectionError(
          H2ErrorCode.EnhanceYourCalm,
          Some(s"Completed response buffer exceeded $limit entries")
        )
      )
    else Eru.succeed(None)
  }

  /** Decode and apply one complete initial header block for a stream. */
  private def handleInitialHeaders(
    sid: Int,
    headerBlock: Array[Byte],
    isEndStream: Boolean,
    target: TargetStream
  ): Eru[H2Error, StreamStep] = {
    val buffer = ByteBuffer.wrap(headerBlock)
    connection.decodeHeaders(buffer).mapError(_.toH2Error).flatMap { decoded =>
      val headerList = decoded.map { case (name, value, _) => (name, value) }
      headerList.find(_._1 == ":status") match {
        case Some((":status", value)) if value.startsWith("1") =>
          connection.getOrCreateStream(sid).flatMap { stream =>
            stream.canReceive(H2Frame.FrameType.Headers).map(_ => StreamStep.Continue)
          }
        case _ =>
          connection.getOrCreateStream(sid).flatMap { stream =>
            stream.receiveHeaders(isEndStream).flatMap { _ =>
              if isEndStream then {
                if sid == target.streamId then Eru.succeed(StreamStep.HeadersReady(headerList, false))
                else storeCompleted(sid, (headerList, None)).map(_ => StreamStep.Continue)
              } else {
                pendingHeaders.put(sid, headerList)
                pendingBodyChunks.putIfAbsent(sid, scala.collection.mutable.ArrayBuffer[Array[Byte]]())
                if sid == target.streamId then Eru.succeed(StreamStep.HeadersReady(headerList, true))
                else Eru.succeed(StreamStep.Continue)
              }
            }
          }
      }
    }
  }

  /** Decode and apply a trailer or informational header block for a stream. */
  private def handleTrailerHeaders(
    sid: Int,
    headerBlock: Array[Byte],
    isEndStream: Boolean,
    target: TargetStream
  ): Eru[H2Error, StreamStep] = {
    val buffer = ByteBuffer.wrap(headerBlock)
    connection.decodeHeaders(buffer).mapError(_.toH2Error).flatMap { decoded =>
      val headerList = decoded.map { case (name, value, _) => (name, value) }
      headerList.find(_._1 == ":status") match {
        case Some((":status", value)) if value.startsWith("1") =>
          Eru.succeed(StreamStep.Continue)
        case Some(_) =>
          Eru.fail(
            H2Error.ProtocolViolation(
              s"Second final header block on stream $sid",
              H2ErrorCode.ProtocolError
            )
          )
        case None =>
          if headerList.exists { case (name, _) => name.startsWith(":") } then
            Eru.fail(
              H2Error.ProtocolViolation(
                "Pseudo-header in trailers",
                H2ErrorCode.ProtocolError
              )
            )
          else if isEndStream then {
            if sid == target.streamId then Eru.succeed(StreamStep.EndOfBody)
            else completeBufferedResponse(sid).map(_ => StreamStep.Continue)
          } else
            Eru.fail(
              H2Error.ProtocolViolation(
                s"Trailer block on stream $sid without END_STREAM",
                H2ErrorCode.ProtocolError
              )
            )
      }
    }
  }

  /** Assemble a buffered response for a stream other than the current target. */
  private def completeBufferedResponse(sid: Int): Eru[H2Error, Unit] = {
    val chunks = Option(pendingBodyChunks.remove(sid)).map(_.toList).getOrElse(Nil)
    val totalSize = chunks.map(_.length).sum
    val body = new Array[Byte](totalSize)
    var offset = 0
    chunks.foreach { chunk =>
      System.arraycopy(chunk, 0, body, offset, chunk.length)
      offset += chunk.length
    }

    val headersList = Option(pendingHeaders.remove(sid)).getOrElse(Nil)
    pendingBodySizes.remove(sid): Unit

    storeCompleted(sid, (headersList, Some(body))).map(_ => ())
  }

  /** Process one frame for the current target stream, buffering other streams as before. */
  private def processFrame(frame: H2ParsedFrame, target: TargetStream): Eru[H2Error, StreamStep] = {
    frame match {
      case cont: ContinuationFrame =>
        pendingHeaderBlock match {
          case Some((sid, endStream, isTrailer, block)) if sid == cont.streamId =>
            val max = connection.localSettings.maxHeaderListSize
            if block.size().toLong + cont.headerBlock.length > max then
              Eru.fail(
                H2Error.ProtocolViolation(
                  s"Header block on stream $sid exceeds maxHeaderListSize $max",
                  H2ErrorCode.EnhanceYourCalm
                )
              )
            else {
              block.write(cont.headerBlock)
              if cont.isEndHeaders then {
                pendingHeaderBlock = None
                if isTrailer then handleTrailerHeaders(sid, block.toByteArray, endStream, target)
                else handleInitialHeaders(sid, block.toByteArray, endStream, target)
              } else Eru.succeed(StreamStep.Continue)
            }
          case Some((sid, _, _, _)) =>
            Eru.fail(
              H2Error.ProtocolViolation(
                s"CONTINUATION on stream ${cont.streamId} while stream $sid has an open header block",
                H2ErrorCode.ProtocolError
              )
            )
          case None =>
            Eru.fail(
              H2Error.ProtocolViolation(
                s"CONTINUATION on stream ${cont.streamId} without a preceding HEADERS",
                H2ErrorCode.ProtocolError
              )
            )
        }

      case _ if pendingHeaderBlock.isDefined =>
        Eru.fail(
          H2Error.ProtocolViolation(
            "Frame interleaved between HEADERS and CONTINUATION",
            H2ErrorCode.ProtocolError
          )
        )

      case headers: HeadersFrame if pendingHeaders.containsKey(headers.streamId) =>
        if headers.isEndHeaders then
          handleTrailerHeaders(headers.streamId, headers.headerBlock, headers.isEndStream, target)
        else if headers.headerBlock.length.toLong > connection.localSettings.maxHeaderListSize then
          Eru.fail(
            H2Error.ProtocolViolation(
              s"Header block on stream ${headers.streamId} exceeds maxHeaderListSize " +
                s"${connection.localSettings.maxHeaderListSize}",
              H2ErrorCode.EnhanceYourCalm
            )
          )
        else {
          val block = new java.io.ByteArrayOutputStream()
          block.write(headers.headerBlock)
          pendingHeaderBlock = Some((headers.streamId, headers.isEndStream, true, block))
          Eru.succeed(StreamStep.Continue)
        }

      case headers: HeadersFrame if headers.streamId % 2 == 0 =>
        Eru.fail(
          H2Error.ProtocolViolation(
            s"HEADERS on peer-initiated stream ${headers.streamId}; the client disables push",
            H2ErrorCode.ProtocolError
          )
        )

      case headers: HeadersFrame =>
        if headers.isEndHeaders then
          handleInitialHeaders(headers.streamId, headers.headerBlock, headers.isEndStream, target)
        else if headers.headerBlock.length.toLong > connection.localSettings.maxHeaderListSize then
          Eru.fail(
            H2Error.ProtocolViolation(
              s"Header block on stream ${headers.streamId} exceeds maxHeaderListSize " +
                s"${connection.localSettings.maxHeaderListSize}",
              H2ErrorCode.EnhanceYourCalm
            )
          )
        else {
          val block = new java.io.ByteArrayOutputStream()
          block.write(headers.headerBlock)
          pendingHeaderBlock = Some((headers.streamId, headers.isEndStream, false, block))
          Eru.succeed(StreamStep.Continue)
        }

      case data: DataFrame =>
        val sid = data.streamId
        val length = data.data.length
        val sizeCheck =
          if sid == target.streamId then {
            val next = target.receivedBytes + length
            if next > target.maxBodyBytes then Eru.fail(H2Error.BodyTooLarge(sid, next, target.maxBodyBytes))
            else Eru.effectTotal { target.receivedBytes = next }.map(_ => ())
          } else checkOtherFrameSize(sid, length, target.maxBodyBytes)
        sizeCheck.flatMap { _ =>
          connection.getStream(sid).flatMap {
            case None =>
              Eru.fail(
                H2Error.ProtocolViolation(
                  s"DATA frame on unknown stream $sid",
                  H2ErrorCode.ProtocolError
                )
              )
            case Some(stream) if sid == target.streamId =>
              connection.consumeConnectionReceiveWindow(length).flatMap { _ =>
                stream.consumeReceiveWindow(length).flatMap { _ =>
                  stream.receiveData(data.isEndStream).flatMap { _ =>
                    if length == 0 then
                      if data.isEndStream then Eru.succeed(StreamStep.EndOfBody)
                      else Eru.succeed(StreamStep.Continue)
                    else Eru.succeed(StreamStep.DataChunk(data.data, data.isEndStream))
                  }
                }
              }
            case Some(stream) =>
              connection.consumeConnectionReceiveWindow(length).flatMap { _ =>
                stream.consumeReceiveWindow(length).flatMap { _ =>
                  val chunks = Option(pendingBodyChunks.get(sid)).getOrElse {
                    val newChunks = scala.collection.mutable.ArrayBuffer[Array[Byte]]()
                    pendingBodyChunks.put(sid, newChunks)
                    newChunks
                  }
                  chunks += data.data

                  stream.receiveData(data.isEndStream).flatMap { _ =>
                    if data.isEndStream then completeBufferedResponse(sid).map(_ => StreamStep.Continue)
                    else if length == 0 then Eru.succeed(StreamStep.Continue)
                    else {
                      val connWindowUpdate = H2FrameCodec.windowUpdateFrame(0, length)
                      val streamWindowUpdate = H2FrameCodec.windowUpdateFrame(sid, length)
                      writeFrame(connWindowUpdate).flatMap { _ =>
                        writeFrame(streamWindowUpdate).flatMap { _ =>
                          connection.replenishConnectionReceiveWindow(length).flatMap { _ =>
                            stream.replenishReceiveWindow(length).map(_ => StreamStep.Continue)
                          }
                        }
                      }
                    }
                  }
                }
              }
          }
        }

      case settings: SettingsFrame if settings.isAck =>
        connection.acknowledgeSettings().map(_ => StreamStep.Continue)

      case settings: SettingsFrame =>
        if settingsBudget.recordAndCheck() then
          Eru.fail(
            H2Error.ConnectionError(
              H2ErrorCode.EnhanceYourCalm,
              Some(
                s"SETTINGS flood: more than $SettingsBudget peer SETTINGS frames within " +
                  s"${SettingsWindowNanos / 1_000_000}ms"
              )
            )
          )
        else
          connection.applyPeerSettings(settings.settings).flatMap { _ =>
            sendSettingsAck().map(_ => StreamStep.Continue)
          }

      case ping: PingFrame if !ping.isAck =>
        if pingBudget.recordAndCheck() then
          Eru.fail(
            H2Error.ConnectionError(
              H2ErrorCode.EnhanceYourCalm,
              Some(
                s"PING flood: more than $PingBudget peer PINGs within ${PingWindowNanos / 1_000_000}ms"
              )
            )
          )
        else {
          val pongFrame = H2FrameCodec.pingFrame(ping.data, ack = true)
          writeFrame(pongFrame).map(_ => StreamStep.Continue)
        }

      case windowUpdate: WindowUpdateFrame =>
        if windowUpdate.windowSizeIncrement == 0 then
          Eru.fail(
            H2Error.ProtocolViolation(
              "WINDOW_UPDATE with a zero increment",
              H2ErrorCode.ProtocolError
            )
          )
        else if windowUpdate.streamId == 0 then
          connection.replenishConnectionSendWindow(windowUpdate.windowSizeIncrement).map(_ => StreamStep.Continue)
        else
          connection
            .getStream(windowUpdate.streamId)
            .flatMap {
              case Some(stream) => stream.replenishSendWindow(windowUpdate.windowSizeIncrement).map(_ => ())
              case None => Eru.unit
            }
            .map(_ => StreamStep.Continue)

      case goaway: GoAwayFrame =>
        connection.receiveGoaway(goaway.lastStreamId, H2ErrorCode.fromValueOrNoError(goaway.errorCode)).flatMap { _ =>
          Eru.fail(
            H2Error.ConnectionError(
              H2ErrorCode.fromValueOrNoError(goaway.errorCode),
              Some(
                s"GOAWAY received: lastStreamId=${goaway.lastStreamId}, debug=${new String(goaway.debugData, "UTF-8")}"
              )
            )
          )
        }

      case rst: RstStreamFrame if rst.streamId == target.streamId =>
        Eru.fail(
          H2Error.StreamError(
            target.streamId,
            H2ErrorCode.fromValueOrNoError(rst.errorCode),
            Some("Stream reset by peer")
          )
        )

      case rst: RstStreamFrame =>
        pendingHeaders.remove(rst.streamId)
        pendingBodyChunks.remove(rst.streamId)
        pendingBodySizes.remove(rst.streamId)
        Eru.succeed(StreamStep.Continue)

      case push: PushPromiseFrame =>
        Eru.fail(
          H2Error.ProtocolViolation(
            s"PUSH_PROMISE on stream ${push.streamId} while push is disabled",
            H2ErrorCode.ProtocolError
          )
        )

      case _ =>
        Eru.succeed(StreamStep.Continue)
    }
  }

  /** Enforce the per-stream cap for a DATA frame on a non-target stream before buffering. */
  private def checkOtherFrameSize(streamId: Int, length: Int, maxBodyBytes: Long): Eru[H2Error, Unit] = {
    val previous = Option(pendingBodySizes.get(streamId)).map(_.longValue()).getOrElse(0L)
    val next = previous + length
    if next > maxBodyBytes then Eru.fail(H2Error.BodyTooLarge(streamId, next, maxBodyBytes))
    else Eru.effectTotal(pendingBodySizes.put(streamId, java.lang.Long.valueOf(next))).map(_ => ())
  }

  /** Send GOAWAY and close the connection.
    *
    * @param errorCode
    *   the error code (NoError for graceful shutdown)
    * @param debugData
    *   optional debug message
    * @return
    *   Eru effect that succeeds when GOAWAY is sent
    */
  def shutdown(errorCode: H2ErrorCode = H2ErrorCode.NoError, debugData: String = ""): Eru[H2Error, Unit] = {
    connection.initiateGoaway().flatMap { lastStreamId =>
      val goawayFrame = H2FrameCodec.goAwayFrame(lastStreamId, errorCode, debugData.getBytes("UTF-8"))
      writeFrame(goawayFrame)
    }
  }
}

object H2ClientConnection {

  /** Client defaults. Push is disabled because this client has no use for it and rejects every push
    * frame; advertising ENABLE_PUSH=0 is the other half of that contract.
    */
  private val defaultLocalSettings: H2Settings = H2Settings.default.withEnablePush(false)

  /** Create a new HTTP/2 client connection.
    *
    * @param channel
    *   the underlying channel (should be TLS-wrapped for h2, raw for h2c)
    * @param localSettings
    *   settings to send to server; ENABLE_PUSH is forced to 0
    * @return
    *   Eru effect with a new H2ClientConnection
    */
  def apply(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings = defaultLocalSettings
  )(using EruRuntime): Eru[Nothing, H2ClientConnection] = {
    H2Connection.client(localSettings.withEnablePush(false)).map { connection =>
      new H2ClientConnection(channel, connection)
    }
  }

  /** Create and initialize an HTTP/2 client connection.
    *
    * Sends the connection preface and waits for server's SETTINGS.
    *
    * @param channel
    *   the underlying channel
    * @param localSettings
    *   settings to send to server; ENABLE_PUSH is forced to 0
    * @return
    *   Eru effect with the initialized connection
    */
  def connect(
    channel: WritableByteChannel & ReadableByteChannel,
    localSettings: H2Settings = defaultLocalSettings
  )(using EruRuntime): Eru[H2Error, H2ClientConnection] = {
    apply(channel, localSettings).flatMap { conn =>
      conn.sendConnectionPreface().flatMap { _ =>
        conn.receiveConnectionPreface().map { _ =>
          conn
        }
      }
    }
  }
}
