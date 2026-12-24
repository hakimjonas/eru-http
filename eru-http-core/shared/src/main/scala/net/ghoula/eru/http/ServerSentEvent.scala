package net.ghoula.eru.http

import net.ghoula.eru.*

/** A Server-Sent Event as defined in the HTML5/WHATWG EventSource specification.
  *
  * Server-Sent Events (SSE) provide a standard way to push real-time updates from server to client
  * over HTTP. The SSE format is a simple text-based protocol where events are separated by blank
  * lines.
  *
  * Each event can have the following fields:
  *   - data: The payload of the event (can span multiple lines)
  *   - event: The event type name (optional, defaults to "message")
  *   - id: A unique identifier for the event (optional, used for reconnection)
  *   - retry: Reconnection time in milliseconds (optional)
  *
  * @param data
  *   the event payload
  * @param id
  *   optional unique identifier for this event
  * @param event
  *   optional event type name
  * @param retry
  *   optional reconnection time in milliseconds
  *
  * @see
  *   [[https://html.spec.whatwg.org/multipage/server-sent-events.html WHATWG Server-Sent Events]]
  */
final case class ServerSentEvent(
  data: String,
  id: Option[String] = None,
  event: Option[String] = None,
  retry: Option[Int] = None
) {

  /** Serializes this event to SSE text format.
    *
    * The format follows the WHATWG specification:
    *   - Each field on its own line: "field: value\n"
    *   - Multi-line data is split into multiple "data:" fields (trailing empty lines kept)
    *   - Event ends with blank line "\n"
    *   - Line endings are "\n" (not "\r\n")
    *
    * Example output:
    * {{{
    * event: update
    * data: First line
    * data: Second line
    * id: 42
    * retry: 5000
    *
    * }}}
    *
    * @return
    *   the SSE-formatted string
    */
  def toSSE: String = {
    val builder = new StringBuilder

    event.foreach { e =>
      builder.append("event: ").append(e).append('\n')
    }

    if data.isEmpty then {
      builder.append("data: \n")
    } else {
      val lines = data.split("\n", -1)
      lines.foreach { line =>
        builder.append("data: ").append(line).append('\n')
      }
    }

    id.foreach { i =>
      builder.append("id: ").append(i).append('\n')
    }

    retry.foreach { r =>
      builder.append("retry: ").append(r).append('\n')
    }

    builder.append('\n')

    builder.toString
  }

  /** Converts this event to a chunk for streaming.
    *
    * @param charset
    *   the character encoding to use (defaults to UTF-8)
    * @return
    *   a Chunk containing the SSE-formatted event
    */
  def toChunk(charset: Charset = Charset.UTF8): Chunk = {
    Chunk.fromString(toSSE, charset)
  }
}

object ServerSentEvent {

  /** Parses SSE events from text stream.
    *
    * This is the whole-text reference parser. [[parseChunks]] drives the same state machine over a
    * [[ChunkStream]].
    *
    * The parser handles the SSE text format per WHATWG spec:
    *   - Lines ending with CRLF, LF, or CR
    *   - Field format: "name: value"; the value starts after the colon, skipping one optional space
    *   - Comments start with ":"
    *   - Blank lines dispatch events
    *   - Multiple "data:" fields are concatenated with \n
    *   - Unknown fields and lines without a colon are ignored
    *   - ID fields must not contain the null character (that is a parse error)
    *   - Negative or invalid retry values are ignored
    *   - A trailing event without a final blank line is still dispatched
    *
    * Compatibility decisions that differ from WHATWG EventSource: a block with `event:`, `id:`, or
    * `retry:` and no `data:` dispatches an event with empty data, and `id`/`retry` state resets
    * after each dispatch instead of persisting for reconnection.
    *
    * @param text
    *   the SSE text to parse
    * @return
    *   a list of parsed events or a ParseError
    */
  def parse(text: String): Eru[ParseError, List[ServerSentEvent]] = {
    val events = scala.collection.mutable.ListBuffer[ServerSentEvent]()
    val parser = new SseParser(event => { events += event; true })
    val result = parser.feed(text) match {
      case FeedResult.Continue => parser.finish()
      case other => other
    }
    result match {
      case FeedResult.Continue | FeedResult.Stop => Eru.succeed(events.toList)
      case FeedResult.Failed(error) => Eru.fail(error)
    }
  }

  /** Creates a simple event with just data.
    *
    * @param text
    *   the event data
    * @return
    *   a ServerSentEvent with only data field set
    */
  def data(text: String): ServerSentEvent = {
    ServerSentEvent(data = text)
  }

  /** Creates a named event with data.
    *
    * @param name
    *   the event type name
    * @param data
    *   the event data
    * @return
    *   a ServerSentEvent with event and data fields set
    */
  def event(name: String, data: String): ServerSentEvent = {
    ServerSentEvent(data = data, event = Some(name))
  }

  /** Creates an SSE comment line (used for keep-alive).
    *
    * Comments are lines starting with ":" and are ignored by clients. They're commonly used as
    * heartbeat/keep-alive messages to prevent connection timeouts.
    *
    * @param text
    *   the comment text
    * @return
    *   the formatted comment line
    */
  def comment(text: String): String = {
    s":$text\n"
  }

  /** Converts a list of events to a ChunkStream for streaming.
    *
    * Each event is serialized to SSE format and emitted as a separate chunk. This is useful for
    * creating SSE response bodies.
    *
    * @param events
    *   the events to stream
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @return
    *   a ChunkStream of SSE-formatted events
    */
  def toChunkStream(events: List[ServerSentEvent], charset: Charset = Charset.UTF8): ChunkStream = {
    events match {
      case Nil => ChunkStream.empty
      case head :: tail =>
        val headChunk = head.toChunk(charset)
        val tailStream = toChunkStream(tail, charset)
        ChunkStream.fromChunks(headChunk) ++ tailStream
    }
  }

  /** Incrementally parses SSE events from a ChunkStream.
    *
    * Pulls one chunk at a time, decodes it incrementally with `charset`, and invokes `onEvent` as
    * soon as a blank line completes an event. Only the current incomplete line and event are
    * buffered; the stream is never materialized. Decoding preserves multi-byte characters split
    * across chunks and replaces malformed byte sequences using the charset decoder replacement
    * contract (the same outcome as [[Bytes.asString]]).
    *
    * Line endings CRLF, LF, and CR are supported, including a CRLF split across chunks. Field,
    * comment, ID, retry, trailing-event, and data-less-dispatch behavior matches [[parse(text)]].
    *
    * `onEvent` returns `true` to continue and `false` to stop. On `false`, parsing stops
    * immediately, discards buffered partial line and event state, does not deliver later events
    * from the current chunk, does not pull another chunk, and returns success.
    *
    * A `ChunkStream.pull` failure maps to `ParseError("stream", s"stream failed before the end:
    * ${error.message}")`; events delivered before the failure remain delivered. An SSE parse error
    * (an ID containing NUL) fails immediately without pulling further chunks; earlier events remain
    * delivered.
    *
    * @param stream
    *   the chunk stream to parse
    * @param onEvent
    *   callback invoked for each completed event; return `true` to continue or `false` to stop
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @return
    *   an Eru effect that succeeds on normal completion or early stop, or fails with ParseError
    */
  def parseChunks(
    stream: ChunkStream,
    onEvent: ServerSentEvent => Boolean,
    charset: Charset = Charset.UTF8
  ): Eru[ParseError, Unit] = {
    val parser = new SseParser(onEvent)
    val decoder = new IncrementalDecoder(charset)

    def finish(result: FeedResult): Eru[ParseError, Unit] = result match {
      case FeedResult.Continue | FeedResult.Stop => Eru.succeed(())
      case FeedResult.Failed(error) => Eru.fail(error)
    }

    def loop(current: ChunkStream): Eru[ParseError, Unit] = {
      current.pull
        .mapError(error => ParseError("stream", s"stream failed before the end: ${error.message}"))
        .flatMap {
          case None =>
            parser.feed(decoder.finish()) match {
              case FeedResult.Continue => finish(parser.finish())
              case other => finish(other)
            }
          case Some((chunk, rest)) =>
            val text = decoder.decode(chunk.bytes.unsafeArray)
            parser.feed(text) match {
              case FeedResult.Continue => loop(rest)
              case other => finish(other)
            }
        }
    }

    loop(stream)
  }

  /** Parses SSE events from a ChunkStream by materializing the whole stream.
    *
    * Compatibility API that consumes the entire stream with `toBytes` and delegates to [[parse]].
    * Retained for callers that need a list; use [[parseChunks]] for incremental parsing with
    * per-event delivery and early stop.
    *
    * @param stream
    *   the chunk stream to parse
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @return
    *   an Eru effect producing the list of parsed events or a ParseError
    */
  def parseStream(stream: ChunkStream, charset: Charset = Charset.UTF8): Eru[ParseError, List[ServerSentEvent]] = {
    stream.toBytes.attempt.flatMap {
      case Result.Success(bytes) =>
        val text = bytes.asString(charset)
        parse(text)
      case Result.Failure(e) =>
        Eru.fail(ParseError("stream", s"stream failed before the end: ${e.message}"))
    }
  }

  /** Creates a ChunkStream from a comment (for keep-alive).
    *
    * @param text
    *   the comment text
    * @param charset
    *   the character encoding (defaults to UTF-8)
    * @return
    *   a ChunkStream containing the comment
    */
  def commentStream(text: String, charset: Charset = Charset.UTF8): ChunkStream = {
    ChunkStream.single(Chunk.fromString(comment(text), charset))
  }

  private enum FeedResult {
    case Continue
    case Stop
    case Failed(error: ParseError)
  }

  private final class SseParser(onEvent: ServerSentEvent => Boolean) {
    private val currentLine = new StringBuilder
    private val currentData = scala.collection.mutable.ListBuffer[String]()
    private var currentEvent: Option[String] = None
    private var currentId: Option[String] = None
    private var currentRetry: Option[Int] = None
    private var lineNum = 0
    private var pendingCarriageReturn = false

    def feed(chars: CharSequence): FeedResult = {
      var i = 0
      var result = FeedResult.Continue
      while i < chars.length && result == FeedResult.Continue do {
        val ch = chars.charAt(i)
        if pendingCarriageReturn then {
          pendingCarriageReturn = false
          if ch != '\n' then result = handleChar(ch)
        } else {
          result = handleChar(ch)
        }
        i += 1
      }
      result
    }

    def finish(): FeedResult = {
      pendingCarriageReturn = false
      finishLine() match {
        case FeedResult.Continue => dispatchEvent()
        case other => other
      }
    }

    private def handleChar(ch: Char): FeedResult = {
      if ch == '\r' then {
        val result = finishLine()
        pendingCarriageReturn = true
        result
      } else if ch == '\n' then finishLine()
      else {
        currentLine.append(ch)
        FeedResult.Continue
      }
    }

    private def finishLine(): FeedResult = {
      lineNum += 1
      val line = currentLine.toString
      currentLine.clear()
      if line.isEmpty then dispatchEvent()
      else if line.startsWith(":") then FeedResult.Continue
      else {
        val colonIndex = line.indexOf(':')
        if colonIndex < 0 then FeedResult.Continue
        else {
          val fieldName = line.substring(0, colonIndex)
          val valueStart = colonIndex + 1
          val fieldValue =
            if valueStart < line.length && line.charAt(valueStart) == ' ' then line.substring(valueStart + 1)
            else if valueStart < line.length then line.substring(valueStart)
            else ""

          fieldName match {
            case "data" =>
              currentData += fieldValue
              FeedResult.Continue

            case "event" =>
              currentEvent = Some(fieldValue)
              FeedResult.Continue

            case "id" =>
              if fieldValue.contains('\u0000') then
                FeedResult.Failed(ParseError(line, s"ID field cannot contain null character (line $lineNum)"))
              else {
                currentId = Some(fieldValue)
                FeedResult.Continue
              }

            case "retry" =>
              try {
                val retryValue = fieldValue.toInt
                if retryValue >= 0 then currentRetry = Some(retryValue)
              } catch {
                case _: NumberFormatException => ()
              }
              FeedResult.Continue

            case _ => FeedResult.Continue
          }
        }
      }
    }

    private def dispatchEvent(): FeedResult = {
      if currentData.nonEmpty || currentEvent.isDefined || currentId.isDefined || currentRetry.isDefined then {
        val data = if currentData.isEmpty then "" else currentData.mkString("\n")
        val event = ServerSentEvent(
          data = data,
          id = currentId,
          event = currentEvent,
          retry = currentRetry
        )
        currentData.clear()
        currentEvent = None
        currentId = None
        currentRetry = None
        if onEvent(event) then FeedResult.Continue else FeedResult.Stop
      } else FeedResult.Continue
    }
  }

  private final class IncrementalDecoder(charset: Charset) {
    private val decoder = java.nio.charset.Charset
      .forName(charset.name)
      .newDecoder()
      .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
      .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
    private var leftover = Array.emptyByteArray

    def decode(bytes: Array[Byte]): String = {
      val input =
        if leftover.isEmpty then java.nio.ByteBuffer.wrap(bytes)
        else {
          val combined = java.nio.ByteBuffer.allocate(leftover.length + bytes.length)
          combined.put(leftover).put(bytes).flip()
          combined
        }
      val text = new StringBuilder
      decodeAvailable(input, endOfInput = false, text)
      val remaining = input.remaining()
      leftover =
        if remaining == 0 then Array.emptyByteArray
        else {
          val rest = new Array[Byte](remaining)
          input.get(rest)
          rest
        }
      text.toString
    }

    def finish(): String = {
      val input = java.nio.ByteBuffer.wrap(leftover)
      leftover = Array.emptyByteArray
      val text = new StringBuilder
      decodeAvailable(input, endOfInput = true, text)
      flush(text)
      text.toString
    }

    private def decodeAvailable(input: java.nio.ByteBuffer, endOfInput: Boolean, text: StringBuilder): Unit = {
      val output = java.nio.CharBuffer.allocate(math.max(16, input.remaining() + 8))
      var done = false
      while !done do {
        val result = decoder.decode(input, output, endOfInput)
        output.flip()
        text.append(output)
        output.clear()
        if result.isUnderflow then done = true
        else if result.isOverflow then ()
        else {
          result.throwException()
          done = true
        }
      }
    }

    private def flush(text: StringBuilder): Unit = {
      val output = java.nio.CharBuffer.allocate(16)
      var done = false
      while !done do {
        val result = decoder.flush(output)
        output.flip()
        text.append(output)
        output.clear()
        if result.isUnderflow then done = true
        else if result.isOverflow then ()
        else {
          result.throwException()
          done = true
        }
      }
    }
  }
}
