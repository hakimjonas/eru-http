package net.ghoula.eru.http

import munit.FunSuite

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, SocketChannel}
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.util.Try

import net.ghoula.eru.http.TestHelpers.*

/** Tests for the public bounded response-reading API over a ReadableByteChannel. */
class ResponseReaderSpec extends FunSuite {

  /** Mock channel for feeding raw HTTP bytes to the parser. */
  private class MockChannel(data: Array[Byte]) extends ReadableByteChannel {
    private var offset = 0
    override def read(dst: ByteBuffer): Int = {
      if offset >= data.length then -1
      else {
        val toRead = math.min(dst.remaining, data.length - offset)
        dst.put(data, offset, toRead)
        offset += toRead
        toRead
      }
    }
    override def isOpen: Boolean = true
    override def close(): Unit = ()
  }

  private def responseReader(bytes: String): ResponseReader =
    ResponseReader(new MockChannel(bytes.getBytes("UTF-8")))

  /** Channel whose reads are gated by offered byte chunks or an EOF marker. */
  private final class GatedChannel extends ReadableByteChannel {
    private val queue = new java.util.concurrent.LinkedBlockingQueue[Option[Array[Byte]]]()
    private var current: Array[Byte] = Array.emptyByteArray
    private var offset = 0
    private var eof = false
    private val reads = new AtomicInteger(0)

    def offer(bytes: Array[Byte]): Unit = queue.put(Some(bytes))
    def finish(): Unit = queue.put(None)
    def readCalls: Int = reads.get()

    override def read(dst: ByteBuffer): Int = {
      reads.incrementAndGet()
      if !eof && offset >= current.length then {
        queue.take() match {
          case Some(bytes) =>
            current = bytes
            offset = 0
          case None =>
            eof = true
            current = Array.emptyByteArray
            offset = 0
        }
      }
      if eof && offset >= current.length then -1
      else {
        val count = math.min(dst.remaining(), current.length - offset)
        dst.put(current, offset, count)
        offset += count
        count
      }
    }

    override def isOpen: Boolean = true
    override def close(): Unit = ()
  }

  /** Runs a local loopback server that writes `partial`, flushes, and holds the connection open
    * until the test releases it (or a bounded fallback delay elapses). The fallback closes the
    * connection so a missing timeout surfaces as EOF/NetworkError instead of hanging the suite.
    */
  private def withStallingServer(
    partial: String
  )(body: (ResponseReader, SocketChannel) => Unit)(using munit.Location): Unit = {
    val server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val written = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val serverThread = new Thread(
      () => {
        val client =
          try Some(server.accept())
          catch { case _: Exception => None }
        client.foreach { accepted =>
          try {
            val out = accepted.getOutputStream
            out.write(partial.getBytes("US-ASCII"))
            out.flush()
            written.countDown()
            release.await(3, TimeUnit.SECONDS): Unit
          } catch { case _: Exception => () }
          finally Try(accepted.close()): Unit
        }
      },
      "response-reader-stalling-server"
    )
    serverThread.setDaemon(true)
    serverThread.start()
    val channel = SocketChannel.open(
      new InetSocketAddress(InetAddress.getLoopbackAddress, server.getLocalPort)
    )
    try {
      assert(written.await(5, TimeUnit.SECONDS), "server did not send the partial response")
      body(ResponseReader(channel), channel)
    } finally {
      release.countDown()
      Try(channel.close()): Unit
      Try(server.close()): Unit
      serverThread.join(5000)
      if serverThread.isAlive then serverThread.interrupt()
    }
  }

  // ===== Valid channel parsing =====

  test("ResponseReader parses a Content-Length response with status, headers, and body") {
    val raw =
      "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello"
    val reader = ResponseReader(new MockChannel(raw.getBytes("UTF-8")), bufferSize = 128, maxLineLength = 256)
    assertEquals(reader.readTimeoutMillis, 0)
    val response = reader.parseResponse().assertSuccess
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(response.headers.getFirst(HeaderNames.ContentType).map(_.value), Some("text/plain"))
    response.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "hello")
      case other => fail(s"Expected Body.Binary, got $other")
    }
    assertEquals(reader.hasBufferedData, false)
  }

  test("ResponseReader consumes seed bytes before the channel") {
    val seed = "HTTP/1.1 204 No Content\r\n\r\n".getBytes("UTF-8")
    val reader = ResponseReader(new MockChannel(Array.emptyByteArray), seedBytes = seed)
    val response = reader.parseResponse().assertSuccess
    assertEquals(response.status, StatusCode.NoContent)
    assertEquals(response.body, Body.Empty)
  }

  test("ResponseReader treats HEAD, 204, and 304 responses as bodyless regardless of Content-Length") {
    val head = responseReader("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n")
      .parseResponse(requestMethod = Some(Method.HEAD))
      .assertSuccess
    assertEquals(head.status, StatusCode.Ok)
    assertEquals(head.body, Body.Empty)

    val noContent = responseReader("HTTP/1.1 204 No Content\r\nContent-Length: 100\r\n\r\n")
      .parseResponse()
      .assertSuccess
    assertEquals(noContent.status, StatusCode.NoContent)
    assertEquals(noContent.body, Body.Empty)

    val notModified = responseReader("HTTP/1.1 304 Not Modified\r\nContent-Length: 100\r\n\r\n")
      .parseResponse()
      .assertSuccess
    assertEquals(notModified.status, StatusCode.NotModified)
    assertEquals(notModified.body, Body.Empty)
  }

  // ===== Raw parser non-validation contract =====

  // Contract falsifier: if the parser started validating, the raw-parse assertions below fail;
  // if Response.validate stopped rejecting a 201 without Location, the validate assertion fails.
  test("raw parse accepts 201 without Location while Response.validate rejects it") {
    val raw = "HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok"
    val response = responseReader(raw).parseResponse().assertSuccess
    assertEquals(response.status, StatusCode.Created)
    assertEquals(response.headers.getFirst(HeaderNames.Location), None)
    response.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "ok")
      case other => fail(s"Expected Body.Binary, got $other")
    }

    val error = response.validate.assertFailure
    assertEquals(error.reason, "Status 201 requires headers: Location")
    assertEquals(error.rfc, "RFC 9110 Section 15")
  }

  test("parseResponseStreaming raw-parses 201 without Location as a Body.Stream") {
    val raw = "HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok"
    val response = responseReader(raw).parseResponseStreaming().assertSuccess
    assertEquals(response.status, StatusCode.Created)
    assertEquals(response.headers.getFirst(HeaderNames.Location), None)
    val stream = response.body match {
      case streamBody: Body.Stream => streamBody.chunks.assertSuccess
      case other => fail(s"Expected Body.Stream, got $other")
    }
    val (chunk, rest) = stream.pull.assertSuccess.getOrElse(fail("Expected the fixed body chunk"))
    assertEquals(chunk.asString(Charset.UTF8), "ok")
    assertEquals(rest.pull.assertSuccess, None)
  }

  test("201 with Location parses raw and passes Response.validate") {
    val raw = "HTTP/1.1 201 Created\r\nLocation: /items/1\r\nContent-Length: 2\r\n\r\nok"
    val response = responseReader(raw).parseResponse().assertSuccess
    assertEquals(response.status, StatusCode.Created)
    assertEquals(response.headers.getFirst(HeaderNames.Location).map(_.value), Some("/items/1"))
    response.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "ok")
      case other => fail(s"Expected Body.Binary, got $other")
    }
    assertEquals(response.validate.assertSuccess.status, StatusCode.Created)
  }

  // ===== Body cap boundaries =====

  test("ResponseReader accepts a Content-Length body exactly at maxBodySize") {
    val raw = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello"
    val response = responseReader(raw).parseResponse(maxBodySize = 5).assertSuccess
    response.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "hello")
      case other => fail(s"Expected Body.Binary, got $other")
    }
  }

  test("ResponseReader rejects Content-Length cap+1 before reading the body") {
    // No body bytes follow the header. If the cap check were removed or moved after the read,
    // the parser would hit EOF and return NetworkError instead of PayloadTooLarge.
    val raw = "HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\n"
    val error = responseReader(raw).parseResponse(maxBodySize = 5).assertFailure
    error match {
      case HttpError.PayloadTooLarge(declared, max) =>
        assertEquals(declared, 6L)
        assertEquals(max, 5)
      case other => fail(s"Expected PayloadTooLarge, got $other")
    }
  }

  test("ResponseReader accepts a chunked body exactly at maxBodySize") {
    val raw =
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n"
    val response = responseReader(raw).parseResponse(maxBodySize = 5).assertSuccess
    response.body match {
      case stream: Body.Stream =>
        assertEquals(stream.toBytes.assertSuccess.asString(Charset.UTF8), "hello")
      case other => fail(s"Expected Body.Stream, got $other")
    }
  }

  test("ResponseReader enforces the cumulative cap on each chunked pull") {
    val raw =
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"
    val response = responseReader(raw).parseResponse(maxBodySize = 5).assertSuccess
    val stream = response.body match {
      case stream: Body.Stream => stream.chunks.assertSuccess
      case other => fail(s"Expected Body.Stream, got $other")
    }
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("Expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.PayloadTooLarge(total, max) =>
        assertEquals(total, 6L)
        assertEquals(max, 5)
      case other => fail(s"Expected PayloadTooLarge on second pull, got $other")
    }
  }

  test("ResponseReader fails a chunked stream that crosses the cap on toBytes") {
    val raw =
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"
    val response = responseReader(raw).parseResponse(maxBodySize = 5).assertSuccess
    val stream = response.body match {
      case stream: Body.Stream => stream
      case other => fail(s"Expected Body.Stream, got $other")
    }
    stream.toBytes.assertFailure match {
      case HttpError.PayloadTooLarge(total, max) =>
        assertEquals(total, 6L)
        assertEquals(max, 5)
      case other => fail(s"Expected PayloadTooLarge, got $other")
    }
  }

  // ===== Timeouts over a real loopback SocketChannel =====

  test("header read timeout fails with TimeoutError and leaves the channel open") {
    withStallingServer("HTTP/1.1 200 OK\r\nContent-Len") { (reader, channel) =>
      reader.readTimeoutMillis = 200
      assertEquals(reader.readTimeoutMillis, 200)
      val error = reader.parseResponse().assertFailure
      error match {
        case HttpError.TimeoutError(_) => ()
        case other => fail(s"Expected TimeoutError, got $other")
      }
      assert(channel.isOpen, "socket-level timeout must leave the channel open")
    }
  }

  test("fixed-body read timeout fails with TimeoutError and leaves the channel open") {
    withStallingServer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nab") { (reader, channel) =>
      reader.readTimeoutMillis = 200
      val error = reader.parseResponse().assertFailure
      error match {
        case HttpError.TimeoutError(_) => ()
        case other => fail(s"Expected TimeoutError, got $other")
      }
      assert(channel.isOpen, "socket-level timeout must leave the channel open")
    }
  }

  test("streaming chunk-size-line timeout updates between pulls and leaves the channel open") {
    val raw =
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n"
    withStallingServer(raw) { (reader, channel) =>
      val response = reader.parseResponse().assertSuccess
      val stream = response.body match {
        case stream: Body.Stream => stream.chunks.assertSuccess
        case other => fail(s"Expected Body.Stream, got $other")
      }
      val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("Expected first chunk"))
      assertEquals(first.asString(Charset.UTF8), "hello")

      reader.readTimeoutMillis = 200
      val error = rest.pull.assertFailure
      error match {
        case HttpError.TimeoutError(_) => ()
        case other => fail(s"Expected TimeoutError on next chunk-size line, got $other")
      }
      assert(channel.isOpen, "socket-level timeout must leave the channel open")
    }
  }

  test("streaming chunk-payload read timeout fails with TimeoutError, not NetworkError") {
    val raw =
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhe"
    withStallingServer(raw) { (reader, channel) =>
      reader.readTimeoutMillis = 200
      val response = reader.parseResponse().assertSuccess
      val stream = response.body match {
        case stream: Body.Stream => stream.chunks.assertSuccess
        case other => fail(s"Expected Body.Stream, got $other")
      }
      val error = stream.pull.assertFailure
      error match {
        case HttpError.TimeoutError(_) => ()
        case other => fail(s"Expected TimeoutError during chunk payload read, got $other")
      }
      assert(channel.isOpen, "socket-level timeout must leave the channel open")
    }
  }

  // ===== Connection reuse and reset =====

  test("reset preserves the next Content-Length response and keeps the timeout") {
    val raw =
      "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nfirst" +
        "HTTP/1.1 201 Created\r\nContent-Length: 6\r\n\r\nsecond"
    val reader = responseReader(raw)
    reader.readTimeoutMillis = 123

    val first = reader.parseResponse().assertSuccess
    assertEquals(first.status, StatusCode.Ok)
    first.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "first")
      case other => fail(s"Expected Body.Binary, got $other")
    }
    assert(reader.hasBufferedData, "second response bytes should remain buffered")

    reader.reset()
    assertEquals(reader.readTimeoutMillis, 123, "reset must not clear the read timeout")

    val second = reader.parseResponse().assertSuccess
    assertEquals(second.status, StatusCode.Created)
    second.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "second")
      case other => fail(s"Expected Body.Binary, got $other")
    }
    assertEquals(reader.hasBufferedData, false)
  }

  test("reset preserves the next response after a chunked body with trailers is fully consumed") {
    val firstRaw =
      "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nX-Trailer: v\r\n\r\n"
    val secondRaw = "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nworld"
    val reader = responseReader(firstRaw + secondRaw)

    val first = reader.parseResponse().assertSuccess
    val firstBody = first.body match {
      case stream: Body.Stream => stream
      case other => fail(s"Expected Body.Stream, got $other")
    }
    assertEquals(firstBody.toBytes.assertSuccess.asString(Charset.UTF8), "hello")
    assert(reader.hasBufferedData, "second response bytes should remain buffered after trailers")

    reader.reset()

    val second = reader.parseResponse().assertSuccess
    assertEquals(second.status, StatusCode.Ok)
    second.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "world")
      case other => fail(s"Expected Body.Binary, got $other")
    }
  }

  // ===== Opt-in fixed-length streaming =====

  test("parseResponseStreaming returns a fixed body stream before body bytes arrive") {
    val channel = new GatedChannel
    channel.offer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n".getBytes("US-ASCII"))
    val reader = ResponseReader(channel)

    val response = reader.parseResponseStreaming().assertSuccess
    assertEquals(channel.readCalls, 1, "parse must read headers only and not consume body bytes")
    val stream = response.body match {
      case streamBody: Body.Stream => streamBody
      case other => fail(s"Expected Body.Stream, got $other")
    }
    assertEquals(stream.contentLength, Some(5L))
    assertEquals(stream.mediaType, None)

    channel.offer("hello".getBytes("US-ASCII"))
    val chunks = stream.chunks.assertSuccess
    val (chunk, rest) = chunks.pull.assertSuccess.getOrElse(fail("Expected the fixed body chunk"))
    assertEquals(chunk.asString(Charset.UTF8), "hello")
    assertEquals(rest.pull.assertSuccess, None)
  }

  test("parseResponseStreaming delivers a split fixed body incrementally in bounded chunks") {
    val remainder = Array.tabulate[Byte](20000)(i => (i % 251).toByte)
    val totalLength = 3 + remainder.length
    val channel = new GatedChannel
    val reader = ResponseReader(channel, bufferSize = 64, maxLineLength = 256)
    channel.offer(
      s"HTTP/1.1 200 OK\r\nContent-Length: $totalLength\r\n\r\n".getBytes("US-ASCII")
    )

    val response = reader.parseResponseStreaming().assertSuccess
    val stream = response.body match {
      case streamBody: Body.Stream => streamBody
      case other => fail(s"Expected Body.Stream, got $other")
    }
    assertEquals(stream.contentLength, Some(totalLength.toLong))

    val chunks = stream.chunks.assertSuccess
    channel.offer("abc".getBytes("US-ASCII"))
    val (first, rest) = chunks.pull.assertSuccess.getOrElse(fail("Expected the first fixed chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")

    channel.offer(remainder)
    val out = new java.io.ByteArrayOutputStream()
    out.write(first.bytes.toArray)
    var sizes = List(first.bytes.length)
    var cursor = rest
    var done = false
    while !done do {
      cursor.pull.assertSuccess match {
        case Some((chunk, next)) =>
          assert(chunk.bytes.length <= 8192, s"chunk exceeded bound: ${chunk.bytes.length}")
          sizes = chunk.bytes.length :: sizes
          out.write(chunk.bytes.toArray)
          cursor = next
        case None => done = true
      }
    }

    val expected = "abc".getBytes("US-ASCII") ++ remainder
    assert(java.util.Arrays.equals(out.toByteArray, expected), "streamed fixed body bytes diverged")
    assert(sizes.length > 1, "body larger than the reader buffer must span multiple pulls")
    assert(sizes.forall(_ <= 8192), s"pull sizes exceeded bound: $sizes")
  }

  test("parseResponseStreaming keeps HEAD, 204, 304, and Content-Length 0 bodyless") {
    val head = responseReader("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n")
      .parseResponseStreaming(requestMethod = Some(Method.HEAD))
      .assertSuccess
    assertEquals(head.body, Body.Empty)
    val noContent = responseReader("HTTP/1.1 204 No Content\r\nContent-Length: 100\r\n\r\n")
      .parseResponseStreaming()
      .assertSuccess
    assertEquals(noContent.body, Body.Empty)
    val notModified = responseReader("HTTP/1.1 304 Not Modified\r\nContent-Length: 100\r\n\r\n")
      .parseResponseStreaming()
      .assertSuccess
    assertEquals(notModified.body, Body.Empty)
    val zero = responseReader("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
      .parseResponseStreaming()
      .assertSuccess
    assertEquals(zero.body, Body.Empty)
  }

  test("parseResponseStreaming stops at the declared length and reset preserves the next response") {
    val raw =
      "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello" +
        "HTTP/1.1 201 Created\r\nContent-Length: 6\r\n\r\nsecond"
    val reader = responseReader(raw)
    reader.readTimeoutMillis = 123

    val first = reader.parseResponseStreaming().assertSuccess
    val stream = first.body match {
      case streamBody: Body.Stream => streamBody
      case other => fail(s"Expected Body.Stream, got $other")
    }
    assertEquals(stream.contentLength, Some(5L))
    assertEquals(stream.toBytes.assertSuccess.asString(Charset.UTF8), "hello")
    assert(reader.hasBufferedData, "next response bytes must remain buffered after the declared body")

    reader.reset()
    assertEquals(reader.readTimeoutMillis, 123, "reset must not clear the read timeout")

    val second = reader.parseResponse().assertSuccess
    assertEquals(second.status, StatusCode.Created)
    second.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "second")
      case other => fail(s"Expected Body.Binary, got $other")
    }
    assertEquals(reader.hasBufferedData, false)
  }

  test("parseResponseStreaming rejects over-cap Content-Length before reading or allocating") {
    val headerChannel = new GatedChannel
    headerChannel.offer("HTTP/1.1 200 OK\r\nContent-Length: 6\r\n\r\n".getBytes("US-ASCII"))
    val error = ResponseReader(headerChannel).parseResponseStreaming(maxBodySize = 5).assertFailure
    error match {
      case HttpError.PayloadTooLarge(declared, max) =>
        assertEquals(declared, 6L)
        assertEquals(max, 5)
      case other => fail(s"Expected PayloadTooLarge, got $other")
    }
    assertEquals(headerChannel.readCalls, 1, "over-cap parse must not read body bytes")

    val largeChannel = new GatedChannel
    largeChannel.offer("HTTP/1.1 200 OK\r\nContent-Length: 2147483648\r\n\r\n".getBytes("US-ASCII"))
    val largeError = ResponseReader(largeChannel).parseResponseStreaming(maxBodySize = 5).assertFailure
    largeError match {
      case HttpError.PayloadTooLarge(declared, max) =>
        assertEquals(declared, 2147483648L)
        assertEquals(max, 5)
      case other => fail(s"Expected PayloadTooLarge for > Int.MaxValue length, got $other")
    }
    assertEquals(largeChannel.readCalls, 1, "over-cap parse must not read body bytes")
  }

  test("parseResponseStreaming fails a truncated fixed body with NetworkError and caches the failure") {
    val channel = new GatedChannel
    channel.offer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n".getBytes("US-ASCII"))
    val reader = ResponseReader(channel)
    val response = reader.parseResponseStreaming().assertSuccess
    val stream = response.body match {
      case streamBody: Body.Stream => streamBody.chunks.assertSuccess
      case other => fail(s"Expected Body.Stream, got $other")
    }

    channel.offer("ab".getBytes("US-ASCII"))
    channel.finish()
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("Expected the partial fixed chunk"))
    assertEquals(first.asString(Charset.UTF8), "ab")
    val firstFailure = rest.pull.assertFailure
    firstFailure match {
      case _: HttpError.NetworkError => ()
      case other => fail(s"Expected NetworkError on truncated fixed body, got $other")
    }
    val readsAfterFailure = channel.readCalls
    val secondFailure = rest.pull.assertFailure
    assertEquals(secondFailure, firstFailure)
    assertEquals(channel.readCalls, readsAfterFailure, "cached fixed failure must not read further bytes")
  }

  test("fixed-body streaming pull timeout fails with TimeoutError and leaves the channel open") {
    withStallingServer("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nab") { (reader, channel) =>
      val response = reader.parseResponseStreaming().assertSuccess
      val stream = response.body match {
        case streamBody: Body.Stream => streamBody.chunks.assertSuccess
        case other => fail(s"Expected Body.Stream, got $other")
      }
      val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("Expected the partial fixed chunk"))
      assertEquals(first.asString(Charset.UTF8), "ab")

      reader.readTimeoutMillis = 200
      val error = rest.pull.assertFailure
      error match {
        case _: HttpError.TimeoutError => ()
        case other => fail(s"Expected TimeoutError during fixed pull, got $other")
      }
      assert(channel.isOpen, "socket-level timeout must leave the channel open")
    }
  }
}
