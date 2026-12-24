package net.ghoula.eru.http

import munit.FunSuite

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, SocketChannel}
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
}
