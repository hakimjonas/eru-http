package net.ghoula.eru.http

import munit.FunSuite

import java.net.{InetAddress, InetSocketAddress, ServerSocket}
import java.nio.ByteBuffer
import java.nio.channels.{ReadableByteChannel, SocketChannel}
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.util.Try

import net.ghoula.eru.http.TestHelpers.*

/** Contract tests for typed chunk-stream failures, sticky failure on retry, and clean-end behavior.
  *
  * The matrix covers parser-produced response streams (`ResponseReader`/`HttpParser`) and request
  * streams (`HttpParser.parseRequest`) through `ChunkStream.pull` and `Body.Stream` helpers.
  */
class ChunkStreamContractSpec extends FunSuite {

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

  private def parseChunkedResponse(bytes: String, maxBodySize: Int = Int.MaxValue): Body.Stream = {
    val response = responseReader(bytes).parseResponse(maxBodySize).assertSuccess
    response.body match {
      case stream: Body.Stream => stream
      case other => fail(s"Expected Body.Stream, got $other")
    }
  }

  private def parseChunkedRequest(bytes: String, maxBodySize: Int = Int.MaxValue): Body.Stream = {
    val reader = new BufferedSocketReader(new MockChannel(bytes.getBytes("UTF-8")))
    val request = HttpParser.parseRequest(reader, maxBodySize).assertSuccess
    request.body match {
      case stream: Body.Stream => stream
      case other => fail(s"Expected Body.Stream, got $other")
    }
  }

  private def streamOf(body: Body.Stream): ChunkStream = body.chunks.assertSuccess

  private def pullError(stream: ChunkStream): HttpError = stream.pull.assertFailure

  private def isInvalidRequest(error: HttpError): Boolean = error match {
    case _: HttpError.InvalidRequest => true
    case _ => false
  }

  private def chunkedHeaders = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"

  private def requestHeaders =
    "POST /upload HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"

  // ===== Clean end and terminal primitives =====

  test("clean chunked response delivers all chunks then None") {
    val body = parseChunkedResponse(
      chunkedHeaders + "3\r\nabc\r\n3\r\ndef\r\n0\r\nX-Checksum: ok\r\n\r\n"
    )
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    val (second, rest2) = rest.pull.assertSuccess.getOrElse(fail("expected second chunk"))
    assertEquals(second.asString(Charset.UTF8), "def")
    assertEquals(rest2.pull.assertSuccess, None)
  }

  test("ChunkStream.Empty.pull returns None repeatedly") {
    assertEquals(ChunkStream.Empty.pull.assertSuccess, None)
    assertEquals(ChunkStream.Empty.pull.assertSuccess, None)
  }

  test("ChunkStream.Fail.pull returns the same error repeatedly") {
    val error = HttpError.InvalidRequest(InvalidRequest("Invalid chunk size: ZZZ", "RFC 9112 Section 7.1"))
    val stream = ChunkStream.fail(error)
    assertEquals(stream.pull.assertFailure, error)
    assertEquals(stream.pull.assertFailure, error)
  }

  test("Body.Stream.toBytes and asString propagate the same typed failure as pull") {
    val raw = chunkedHeaders + "ZZZ\r\n"
    val fromPull = pullError(streamOf(parseChunkedResponse(raw)))
    val fromAsString = parseChunkedResponse(raw).asString().assertFailure
    val fromToBytes = parseChunkedResponse(raw).toBytes.assertFailure
    assert(isInvalidRequest(fromPull))
    assertEquals(fromAsString, fromPull)
    assertEquals(fromToBytes, fromPull)
  }

  // ===== Malformed chunk framing =====

  test("invalid chunk size fails with InvalidRequest after earlier chunks remain delivered") {
    List("+5", "-5", "0x5", "ZZZ").foreach { size =>
      val body = parseChunkedResponse(chunkedHeaders + s"3\r\nabc\r\n$size\r\nhello\r\n0\r\n\r\n")
      val stream = streamOf(body)
      val (first, rest) = stream.pull.assertSuccess.getOrElse(fail(s"$size: expected first chunk"))
      assertEquals(first.asString(Charset.UTF8), "abc")
      rest.pull.assertFailure match {
        case HttpError.InvalidRequest(e) =>
          assert(e.message.contains("Invalid chunk size"), s"$size: ${e.message}")
          assertEquals(e.rfc, "RFC 9112 Section 7.1")
        case other => fail(s"$size: expected InvalidRequest, got $other")
      }
    }
  }

  test("bare-LF chunk line fails with InvalidRequest Bare LF line ending") {
    val body = parseChunkedResponse(chunkedHeaders + "3\r\nabc\r\n\n0\r\n\r\n")
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Bare LF line ending")
        assertEquals(e.rfc, "RFC 9112 Section 2.2")
      case other => fail(s"expected InvalidRequest, got $other")
    }
  }

  test("malformed trailer line fails with InvalidRequest after chunks are delivered") {
    val body = parseChunkedResponse(chunkedHeaders + "3\r\nabc\r\n0\r\nBadTrailer\r\n\r\n")
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Malformed trailer line: BadTrailer")
        assertEquals(e.rfc, "RFC 9112 Section 7.1.2")
      case other => fail(s"expected InvalidRequest, got $other")
    }
  }

  test("forbidden trailers fail with InvalidRequest after chunks are delivered") {
    List(
      "Content-Length: 5" -> "content-length",
      "Transfer-Encoding: chunked" -> "transfer-encoding",
      "Host: x" -> "host"
    ).foreach { case (field, lowerName) =>
      val body = parseChunkedResponse(chunkedHeaders + s"3\r\nabc\r\n0\r\n$field\r\n\r\n")
      val stream = streamOf(body)
      val (first, rest) = stream.pull.assertSuccess.getOrElse(fail(s"$field: expected first chunk"))
      assertEquals(first.asString(Charset.UTF8), "abc")
      rest.pull.assertFailure match {
        case HttpError.InvalidRequest(e) =>
          assertEquals(e.reason, s"Trailer field '$lowerName' is forbidden in the trailer section")
          assertEquals(e.rfc, "RFC 9112 Section 7.1.3")
        case other => fail(s"$field: expected InvalidRequest, got $other")
      }
    }
  }

  test("trailer flood fails with InvalidRequest after chunks are delivered") {
    val trailers = (1 to 65).map(i => s"X-T$i: v\r\n").mkString
    val body = parseChunkedResponse(chunkedHeaders + s"3\r\nabc\r\n0\r\n$trailers\r\n")
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Chunked trailer section exceeds 64 fields")
        assertEquals(e.rfc, "RFC 9112 Section 7.1.2")
      case other => fail(s"expected InvalidRequest, got $other")
    }
  }

  // ===== Cumulative cap =====

  test("exact cumulative chunked cap is accepted and cap+1 fails on the crossing pull") {
    val exact = parseChunkedResponse(
      chunkedHeaders + "3\r\nabc\r\n2\r\nde\r\n0\r\n\r\n",
      maxBodySize = 5
    )
    assertEquals(exact.toBytes.assertSuccess.asString(Charset.UTF8), "abcde")

    val over = parseChunkedResponse(
      chunkedHeaders + "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n",
      maxBodySize = 5
    )
    val stream = streamOf(over)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.PayloadTooLarge(total, max) =>
        assertEquals(total, 6L)
        assertEquals(max, 5)
      case other => fail(s"expected PayloadTooLarge, got $other")
    }
  }

  // ===== Truncation and EOF =====

  test("truncated chunk-size line fails with NetworkError after earlier chunks are delivered") {
    val body = parseChunkedResponse(chunkedHeaders + "3\r\nabc\r\n")
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("Connection closed"), message)
      case other => fail(s"expected NetworkError, got $other")
    }
  }

  test("truncated chunk payload fails with NetworkError and returns no clean None") {
    val body = parseChunkedResponse(chunkedHeaders + "5\r\nhe")
    val stream = streamOf(body)
    stream.pull.assertFailure match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("Error reading chunk"), message)
      case other => fail(s"expected NetworkError, got $other")
    }
    body.toBytes.assertFailure match {
      case _: HttpError.NetworkError => ()
      case other => fail(s"expected NetworkError from toBytes, got $other")
    }
  }

  test("truncated trailer fails with NetworkError after earlier chunks are delivered") {
    val body = parseChunkedResponse(chunkedHeaders + "3\r\nabc\r\n0\r\nX-Trailer: v\r\n")
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("Connection closed"), message)
      case other => fail(s"expected NetworkError, got $other")
    }
  }

  test("socket EOF mid-chunked body fails with NetworkError after earlier chunks are delivered") {
    val server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val written = new CountDownLatch(1)
    val thread = new Thread(
      () => {
        val client =
          try Some(server.accept())
          catch { case _: Exception => None }
        client.foreach { accepted =>
          try {
            val out = accepted.getOutputStream
            out.write((chunkedHeaders + "3\r\nabc\r\n5\r\nhe").getBytes("US-ASCII"))
            out.flush()
            written.countDown()
          } catch { case _: Exception => () }
          finally Try(accepted.close()): Unit
        }
      },
      "chunk-stream-eof-server"
    )
    thread.setDaemon(true)
    thread.start()
    val channel = SocketChannel.open(
      new InetSocketAddress(InetAddress.getLoopbackAddress, server.getLocalPort)
    )
    try {
      assert(written.await(5, TimeUnit.SECONDS), "server did not write the truncated response")
      val response = ResponseReader(channel).parseResponse().assertSuccess
      val stream = response.body match {
        case s: Body.Stream => s.chunks.assertSuccess
        case other => fail(s"Expected Body.Stream, got $other")
      }
      val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
      assertEquals(first.asString(Charset.UTF8), "abc")
      rest.pull.assertFailure match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("Error reading chunk"), message)
        case other => fail(s"expected NetworkError on socket EOF, got $other")
      }
    } finally {
      Try(channel.close()): Unit
      Try(server.close()): Unit
      thread.join(2000)
    }
  }

  // ===== Request streams =====

  test("malformed parseRequest chunked body surfaces InvalidRequest through pull, toBytes, and asString") {
    val raw = requestHeaders + "3\r\nabc\r\nZZZ\r\n5\r\nworld\r\n0\r\n\r\n"
    val stream = streamOf(parseChunkedRequest(raw))
    val first = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first._1.asString(Charset.UTF8), "abc")
    val fromPull = first._2.pull.assertFailure
    val fromAsString = parseChunkedRequest(raw).asString().assertFailure
    val fromToBytes = parseChunkedRequest(raw).toBytes.assertFailure
    assert(isInvalidRequest(fromPull))
    assertEquals(fromAsString, fromPull)
    assertEquals(fromToBytes, fromPull)
  }

  test("parseRequest chunked cap failure surfaces PayloadTooLarge through pull and toBytes") {
    val raw = requestHeaders + "3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n"
    val stream = streamOf(parseChunkedRequest(raw, maxBodySize = 5))
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")
    rest.pull.assertFailure match {
      case HttpError.PayloadTooLarge(total, max) =>
        assertEquals(total, 6L)
        assertEquals(max, 5)
      case other => fail(s"expected PayloadTooLarge from pull, got $other")
    }
    parseChunkedRequest(raw, maxBodySize = 5).toBytes.assertFailure match {
      case HttpError.PayloadTooLarge(total, max) =>
        assertEquals(total, 6L)
        assertEquals(max, 5)
      case other => fail(s"expected PayloadTooLarge from toBytes, got $other")
    }
  }

  test("truncated parseRequest chunked body surfaces NetworkError through pull and asString") {
    val raw = requestHeaders + "5\r\nhe"
    streamOf(parseChunkedRequest(raw)).pull.assertFailure match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("Error reading chunk"), message)
      case other => fail(s"expected NetworkError from pull, got $other")
    }
    parseChunkedRequest(raw).asString().assertFailure match {
      case _: HttpError.NetworkError => ()
      case other => fail(s"expected NetworkError from asString, got $other")
    }
  }

  // ===== Sticky failure per stream step =====

  test("sticky failure on malformed framing returns the same InvalidRequest without reading further") {
    val body = parseChunkedResponse(
      chunkedHeaders + "3\r\nabc\r\nZZZ\r\n5\r\nworld\r\n0\r\n\r\n"
    )
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")

    val firstError = rest.pull.assertFailure
    val secondError = rest.pull.assertFailure
    assert(isInvalidRequest(firstError), s"expected InvalidRequest, got $firstError")
    assertEquals(secondError, firstError)
  }

  test("sticky failure on the cumulative cap returns the same PayloadTooLarge without reading further") {
    val body = parseChunkedResponse(
      chunkedHeaders + "3\r\nabc\r\n3\r\nzzz\r\n0\r\n\r\n",
      maxBodySize = 5
    )
    val stream = streamOf(body)
    val (first, rest) = stream.pull.assertSuccess.getOrElse(fail("expected first chunk"))
    assertEquals(first.asString(Charset.UTF8), "abc")

    val firstError = rest.pull.assertFailure
    val secondError = rest.pull.assertFailure
    firstError match {
      case HttpError.PayloadTooLarge(total, max) =>
        assertEquals(total, 6L)
        assertEquals(max, 5)
      case other => fail(s"expected PayloadTooLarge, got $other")
    }
    assertEquals(secondError, firstError)
  }

  test("sticky failure on the first failing pull of the root stream value") {
    val body = parseChunkedResponse(chunkedHeaders + "ZZZ\r\n5\r\nworld\r\n0\r\n\r\n")
    val stream = streamOf(body)
    val firstError = stream.pull.assertFailure
    val secondError = stream.pull.assertFailure
    assert(isInvalidRequest(firstError), s"expected InvalidRequest, got $firstError")
    assertEquals(secondError, firstError)
  }
}
