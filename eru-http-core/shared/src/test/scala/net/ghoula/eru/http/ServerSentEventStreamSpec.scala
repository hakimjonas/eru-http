package net.ghoula.eru.http

import munit.*

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer

import net.ghoula.eru.*

import TestHelpers.*

class ServerSentEventStreamSpec extends FunSuite {

  private def streamOf(chunks: List[String], charset: Charset = Charset.UTF8): ChunkStream = {
    ChunkStream.fromChunks(chunks.map(chunk => Chunk.fromString(chunk, charset))*)
  }

  private def streamOfBytes(chunks: List[Array[Byte]]): ChunkStream = {
    ChunkStream.fromChunks(chunks.map(bytes => Chunk.fromBytes(Bytes.fromArray(bytes)))*)
  }

  private def collectEvents(
    stream: ChunkStream,
    charset: Charset = Charset.UTF8
  )(using loc: Location): List[ServerSentEvent] = {
    val events = ListBuffer.empty[ServerSentEvent]
    ServerSentEvent.parseChunks(stream, event => { events += event; true }, charset).assertSuccess
    events.toList
  }

  test("parseStream fails before delivering events on a failing stream") {
    val stream = ChunkStream.fromString("data: one\n\n") ++
      ChunkStream.fail(HttpError.NetworkError("boom"))
    val error = ServerSentEvent.parseStream(stream).assertFailure
    assertEquals(error.value, "stream")
    assertEquals(error.reason, "stream failed before the end: boom")
  }

  test("parseChunks handles every two-chunk split of an LF frame") {
    val text = "event: update\ndata: line one\ndata: line two\nid: 7\n\n"
    val expected = List(
      ServerSentEvent(data = "line one\nline two", id = Some("7"), event = Some("update"))
    )
    for i <- 0 to text.length do {
      val events = collectEvents(streamOf(List(text.substring(0, i), text.substring(i))))
      assertEquals(events, expected, s"split at $i")
    }
  }

  test("parseChunks handles every two-chunk split of a CRLF frame") {
    val text = "event: update\r\ndata: line one\r\ndata: line two\r\nid: 7\r\n\r\n"
    val expected = List(
      ServerSentEvent(data = "line one\nline two", id = Some("7"), event = Some("update"))
    )
    for i <- 0 to text.length do {
      val events = collectEvents(streamOf(List(text.substring(0, i), text.substring(i))))
      assertEquals(events, expected, s"split at $i")
    }
  }

  test("parseChunks decodes UTF-8 sequences split across chunk boundaries") {
    val event = ServerSentEvent.data("Hello 世界 🌍")
    val text = event.toSSE
    val bytes = Bytes.fromString(text, Charset.UTF8).toArray
    val expected = List(event)
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)

    for i <- 0 to bytes.length do {
      val events = collectEvents(streamOfBytes(List(bytes.slice(0, i), bytes.slice(i, bytes.length))))
      assertEquals(events, expected, s"byte split at $i")
    }

    val singleByteChunks = bytes.toList.map(byte => Array(byte))
    assertEquals(collectEvents(streamOfBytes(singleByteChunks)), expected)
  }

  test("parseChunks replaces malformed UTF-8 bytes like whole-buffer decoding") {
    val prefix = Bytes.fromString("data: ", Charset.UTF8).toArray
    val malformed = Array(0xe4.toByte, 0xb8.toByte)
    val suffix = Bytes.fromString("x\n\n", Charset.UTF8).toArray
    val bytes = prefix ++ malformed ++ suffix
    val wholeText = Bytes.fromArray(bytes).asString(Charset.UTF8)
    val expected = ServerSentEvent.parse(wholeText).assertSuccess

    val beforeSecondByte = collectEvents(
      streamOfBytes(List(bytes.slice(0, 7), bytes.slice(7, bytes.length)))
    )
    assertEquals(beforeSecondByte, expected)

    val truncated = prefix ++ malformed ++ Bytes.fromString("\n\n", Charset.UTF8).toArray
    val truncatedText = Bytes.fromArray(truncated).asString(Charset.UTF8)
    val truncatedExpected = ServerSentEvent.parse(truncatedText).assertSuccess
    val truncatedEvents = collectEvents(
      streamOfBytes(List(truncated.slice(0, 7), truncated.slice(7, truncated.length)))
    )
    assertEquals(truncatedEvents, truncatedExpected)
  }

  test("parseChunks decodes non-UTF-8 charsets across chunk boundaries") {
    List(Charset.ISO_8859_1, Charset.UTF16).foreach { charset =>
      val event = ServerSentEvent.data("café")
      val text = event.toSSE
      val bytes = Bytes.fromString(text, charset).toArray
      val decodedText = Bytes.fromArray(bytes).asString(charset)
      val expected = List(event)
      assertEquals(ServerSentEvent.parse(decodedText).assertSuccess, expected)

      for i <- 0 to bytes.length do {
        val events = collectEvents(
          streamOfBytes(List(bytes.slice(0, i), bytes.slice(i, bytes.length))),
          charset
        )
        assertEquals(events, expected, s"${charset.name} byte split at $i")
      }
    }
  }

  test("parseChunks handles CRLF, LF, CR, and mixed line endings") {
    val text =
      ": comment\r\n" +
        "event: update\r\n" +
        "data: first line\r" +
        "data: second line\n" +
        "id: 7\r\n" +
        "retry: 1500\n" +
        "\r\n" +
        "data: third\r" +
        "\r" +
        "data: fourth\n\n"
    val expected = List(
      ServerSentEvent(
        data = "first line\nsecond line",
        id = Some("7"),
        event = Some("update"),
        retry = Some(1500)
      ),
      ServerSentEvent.data("third"),
      ServerSentEvent.data("fourth")
    )
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)
    assertEquals(collectEvents(streamOf(List(text))), expected)
    assertEquals(collectEvents(streamOf(text.grouped(3).toList)), expected)
  }

  test("parseChunks ignores unknown fields, comments, malformed retries, and colonless lines") {
    val text =
      "unknown: x\n" +
        ": comment\n" +
        "data: A\n" +
        "no colon here\n" +
        "retry: nope\n" +
        "retry: -5\n" +
        "\n"
    val expected = List(ServerSentEvent.data("A"))
    assertEquals(ServerSentEvent.parse(text).assertSuccess, expected)
    assertEquals(collectEvents(streamOf(List(text))), expected)

    val validRetryText = "data: A\nretry: 42\n\n"
    val validExpected = List(ServerSentEvent(data = "A", retry = Some(42)))
    assertEquals(ServerSentEvent.parse(validRetryText).assertSuccess, validExpected)
    assertEquals(collectEvents(streamOf(List(validRetryText))), validExpected)
  }

  test("parseChunks preserves data-less dispatch and per-event field reset") {
    val pingText = "event: ping\n\n"
    val pingExpected = List(ServerSentEvent(data = "", event = Some("ping")))
    assertEquals(ServerSentEvent.parse(pingText).assertSuccess, pingExpected)
    assertEquals(collectEvents(streamOf(List(pingText))), pingExpected)

    val idText = "id: 1\n\n"
    val idExpected = List(ServerSentEvent(data = "", id = Some("1")))
    assertEquals(ServerSentEvent.parse(idText).assertSuccess, idExpected)
    assertEquals(collectEvents(streamOf(List(idText))), idExpected)

    val resetText =
      "event: update\nid: 9\nretry: 100\ndata: first\n\ndata: second\n\n"
    val resetExpected = List(
      ServerSentEvent(data = "first", id = Some("9"), event = Some("update"), retry = Some(100)),
      ServerSentEvent.data("second")
    )
    assertEquals(ServerSentEvent.parse(resetText).assertSuccess, resetExpected)
    assertEquals(collectEvents(streamOf(List(resetText))), resetExpected)
  }

  test("parseChunks reports ID null character errors with line number") {
    val text = "data: ok\n\nid: bad\u0000id\n\n"
    val parseError = ServerSentEvent.parse(text).assertFailure
    assertEquals(parseError.value, "id: bad\u0000id")
    assertEquals(parseError.reason, "ID field cannot contain null character (line 3)")

    val events = ListBuffer.empty[ServerSentEvent]
    val chunksError = ServerSentEvent
      .parseChunks(ChunkStream.fromString(text), event => { events += event; true })
      .assertFailure
    assertEquals(chunksError, parseError)
    assertEquals(events.toList, List(ServerSentEvent.data("ok")))
  }

  test("parseChunks delivers events before a stream failure and maps the failure") {
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream.fromString("data: one\n\n") ++
      ChunkStream.fail(HttpError.NetworkError("boom"))
    val error = ServerSentEvent
      .parseChunks(stream, event => { events += event; true })
      .assertFailure
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    assertEquals(error.value, "stream")
    assertEquals(error.reason, "stream failed before the end: boom")
  }

  test("parseChunks fails on a parse error without pulling later chunks") {
    val tailPulls = new AtomicInteger(0)
    val tail = ChunkStream.eval(Eru.effectTotal {
      tailPulls.incrementAndGet()
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream.fromString("data: ok\n\nid: bad\u0000id\n\n") ++ tail
    val error = ServerSentEvent
      .parseChunks(stream, event => { events += event; true })
      .assertFailure
    assertEquals(events.toList, List(ServerSentEvent.data("ok")))
    assertEquals(error.value, "id: bad\u0000id")
    assertEquals(error.reason, "ID field cannot contain null character (line 3)")
    assertEquals(tailPulls.get(), 0)
  }

  test("parseChunks stops immediately when the callback returns false") {
    val tailPulls = new AtomicInteger(0)
    val tail = ChunkStream.eval(Eru.effectTotal {
      tailPulls.incrementAndGet()
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })
    val events = ListBuffer.empty[ServerSentEvent]
    val stream = ChunkStream
      .fromString("data: one\n\ndata: two\n\nid: bad\u0000id\n\n") ++ tail
    ServerSentEvent.parseChunks(stream, event => { events += event; false }).assertSuccess
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    assertEquals(tailPulls.get(), 0)
  }

  test("parseChunks early stop does not pull a latch-gated stream") {
    val events = ListBuffer.empty[ServerSentEvent]
    val tailPulls = new AtomicInteger(0)
    val timedOut = new AtomicBoolean(false)
    val release = new CountDownLatch(1)
    val tail = ChunkStream.eval(Eru.effectTotal {
      tailPulls.incrementAndGet()
      if !release.await(2, TimeUnit.SECONDS) then timedOut.set(true)
      ChunkStream.fail(HttpError.NetworkError("tail must not be pulled"))
    })
    val stream = ChunkStream.fromString("data: one\n\ndata: two\n\n") ++ tail
    ServerSentEvent.parseChunks(stream, event => { events += event; false }).assertSuccess
    assertEquals(events.toList, List(ServerSentEvent.data("one")))
    assertEquals(tailPulls.get(), 0)
    assertEquals(timedOut.get(), false)
  }

  test("parseChunks delivers an event before pulling the next chunk") {
    val events = ListBuffer.empty[ServerSentEvent]
    val secondPulls = new AtomicInteger(0)
    val timedOut = new AtomicBoolean(false)
    val releaseSecond = new CountDownLatch(1)
    val second = ChunkStream.eval(Eru.effectTotal {
      secondPulls.incrementAndGet()
      if releaseSecond.await(2, TimeUnit.SECONDS) then ChunkStream.fromString("data: two\n\n")
      else {
        timedOut.set(true)
        ChunkStream.fail(HttpError.NetworkError("second pull waited for a later event"))
      }
    })
    val stream = ChunkStream.fromString("data: one\n\n") ++ second
    val result = ServerSentEvent.parseChunks(
      stream,
      event => {
        events += event
        if event.data == "one" then releaseSecond.countDown()
        true
      }
    )
    result.assertSuccess
    assertEquals(secondPulls.get(), 1)
    assertEquals(timedOut.get(), false)
    assertEquals(
      events.toList,
      List(ServerSentEvent.data("one"), ServerSentEvent.data("two"))
    )
  }

  test("parseChunks agrees with parse(text) and parseStream on compatible inputs") {
    val inputs = List(
      "",
      "data: Hello\n\n",
      "event: update\ndata: New message\n\n",
      "data: Line 1\ndata: Line 2\ndata: Line 3\n\n",
      ": comment\ndata: Real\n\n",
      "id: 1\nretry: 1000\nevent: test\ndata: Message\n\n",
      "data: Last event",
      "event: ping\n\n",
      "id: 1\n\n",
      "data: first\r\n\r\ndata: second\r\n\r\n"
    )
    inputs.foreach { text =>
      val label = text.replace("\r", "\\r").replace("\n", "\\n")
      val expected = ServerSentEvent.parse(text).assertSuccess
      assertEquals(collectEvents(streamOf(List(text))), expected, s"parseChunks on $label")
      val streamEvents = ServerSentEvent.parseStream(ChunkStream.fromString(text)).assertSuccess
      assertEquals(streamEvents, expected, s"parseStream on $label")
    }
  }
}
