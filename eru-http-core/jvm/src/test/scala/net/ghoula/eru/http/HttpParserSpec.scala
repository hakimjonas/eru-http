package net.ghoula.eru.http

import munit.FunSuite

import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel

import net.ghoula.eru.http.TestHelpers.*

class HttpParserSpec extends FunSuite {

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

  private def reader(bytes: String): BufferedSocketReader =
    new BufferedSocketReader(new MockChannel(bytes.getBytes("UTF-8")))

  private def withTurkishLocale[A](body: => A): A = {
    val previous = java.util.Locale.getDefault
    java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
    try body
    finally java.util.Locale.setDefault(previous)
  }

  // ===== Baseline parsing =====

  test("parseRequest parses a simple GET") {
    val req = "GET /foo HTTP/1.1\r\nHost: example.com\r\n\r\n"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    assertEquals(request.method.value, "GET")
    assertEquals(request.uri.path, "/foo")
  }

  test("parseRequest parses POST with Content-Length body") {
    val body = "hello world"
    val req = s"POST /x HTTP/1.1\r\nHost: x\r\nContent-Length: ${body.length}\r\n\r\n$body"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    request.body match {
      case Body.Binary(bytes, _) =>
        assertEquals(bytes.asString(Charset.UTF8), "hello world")
      case other => fail(s"Expected Body.Binary, got $other")
    }
  }

  // ===== maxBodySize enforcement =====

  test("parseRequest rejects Content-Length above maxBodySize with PayloadTooLarge") {
    // Declare a large body but don't send it — the parser must reject BEFORE allocating
    val req = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 1000000\r\n\r\n"
    val error = HttpParser.parseRequest(reader(req), maxBodySize = 1024).assertFailure
    error match {
      case HttpError.PayloadTooLarge(declared, max) =>
        assertEquals(declared, 1000000L)
        assertEquals(max, 1024)
      case other => fail(s"Expected PayloadTooLarge, got $other")
    }
  }

  test("parseRequest accepts Content-Length exactly at maxBodySize") {
    val body = "a" * 100
    val req = s"POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 100\r\n\r\n$body"
    val request = HttpParser.parseRequest(reader(req), maxBodySize = 100).assertSuccess
    request.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.length, 100)
      case other => fail(s"Expected Body.Binary, got $other")
    }
  }

  test("parseRequest rejects negative Content-Length") {
    val req = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: -1\r\n\r\n"
    val error = HttpParser.parseRequest(reader(req)).assertFailure
    error match {
      case HttpError.InvalidRequest(e) =>
        assert(e.message.contains("Invalid"), s"Expected invalid CL error, got: ${e.message}")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseRequest rejects non-numeric Content-Length") {
    val req = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: abc\r\n\r\n"
    val error = HttpParser.parseRequest(reader(req)).assertFailure
    error match {
      case HttpError.InvalidRequest(e) =>
        assert(e.message.contains("Invalid"), s"Expected invalid CL error, got: ${e.message}")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseRequest does NOT allocate for Content-Length larger than Int.MaxValue") {
    // This test verifies rejection happens before any allocation attempt.
    // With maxBodySize = 1024, a 2GB Content-Length must be rejected with
    // PayloadTooLarge, not with "Content-Length too large" OOM-adjacent error.
    val req = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 2147483648\r\n\r\n"
    val error = HttpParser.parseRequest(reader(req), maxBodySize = 1024).assertFailure
    error match {
      case HttpError.PayloadTooLarge(_, _) => // expected — size check fires first
      case other => fail(s"Expected PayloadTooLarge for 2GB request, got $other")
    }
  }

  test("parseRequest default maxBodySize is Int.MaxValue (backwards compatible)") {
    // A moderate body size should be accepted when no limit is specified.
    val body = "a" * 10000
    val req = s"POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 10000\r\n\r\n$body"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    request.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.length, 10000)
      case other => fail(s"Expected Body.Binary, got $other")
    }
  }

  test("parseRequest handles absolute-form: Host is replaced by the target authority (RFC 9112 §3.2.2)") {
    val req = "GET http://real.example.com:8080/foo HTTP/1.1\r\nHost: attacker.example\r\n\r\n"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    assertEquals(request.uri.path, "/foo")
    assertEquals(request.uri.host, Some("real.example.com"))
    val hostHeader = request.headers.getFirst(HeaderNames.Host).map(_.value)
    assertEquals(hostHeader, Some("real.example.com:8080"), "Host must reflect the target authority")
  }

  test("parseRequest handles absolute-form with a default port: Host omits the port") {
    val req = "GET http://real.example.com/foo HTTP/1.1\r\nHost: attacker.example\r\n\r\n"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    val hostHeader = request.headers.getFirst(HeaderNames.Host).map(_.value)
    assertEquals(hostHeader, Some("real.example.com"))
  }

  test("parseRequest absolute-form keeps an explicit port that is not the scheme default") {
    val cases = List(
      "GET http://real.example.com:443/foo HTTP/1.1\r\nHost: attacker.example\r\n\r\n" -> "real.example.com:443",
      "GET https://real.example.com:80/foo HTTP/1.1\r\nHost: attacker.example\r\n\r\n" -> "real.example.com:80"
    )
    val observed = cases.map { case (req, _) =>
      HttpParser.parseRequest(reader(req)).assertSuccess.headers.getFirst(HeaderNames.Host).map(_.value)
    }
    assertEquals(observed, cases.map { case (_, expected) => Some(expected) })
  }

  test("parseRequest absolute-form omits the scheme default port") {
    val https443 = "GET https://real.example.com:443/foo HTTP/1.1\r\nHost: attacker.example\r\n\r\n"
    val http80 = "GET http://real.example.com:80/foo HTTP/1.1\r\nHost: attacker.example\r\n\r\n"
    assertEquals(
      HttpParser.parseRequest(reader(https443)).assertSuccess.headers.getFirst(HeaderNames.Host).map(_.value),
      Some("real.example.com")
    )
    assertEquals(
      HttpParser.parseRequest(reader(http80)).assertSuccess.headers.getFirst(HeaderNames.Host).map(_.value),
      Some("real.example.com")
    )
  }

  test("parseRequest leaves a missing Host header missing in absolute-form (server rejects it)") {
    val req = "GET http://real.example.com/foo HTTP/1.1\r\n\r\n"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    assertEquals(request.headers.getFirst(HeaderNames.Host), None)
  }

  test("parseRequest leaves origin-form requests untouched") {
    val req = "GET /foo HTTP/1.1\r\nHost: example.com\r\n\r\n"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    assertEquals(request.headers.getFirst(HeaderNames.Host).map(_.value), Some("example.com"))
  }

  test("parseRequest rejects whitespace between the header name and colon (RFC 9112 §5.1)") {
    val req = "GET / HTTP/1.1\r\nHost: x\r\nContent-Length : 5\r\n\r\nhello"
    HttpParser.parseRequest(reader(req)).assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Whitespace between header field name and colon")
        assertEquals(e.rfc, "RFC 9112 Section 5.1")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseRequest rejects obsolete line folding (RFC 9112 §5.2)") {
    val req = "GET / HTTP/1.1\r\nHost: x\r\n Content-Length: 5\r\n\r\nhello"
    HttpParser.parseRequest(reader(req)).assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Obsolete line folding")
        assertEquals(e.rfc, "RFC 9112 Section 5.2")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseRequest rejects signed and internally spaced Content-Length values") {
    List("+5", "-5", "5 5").foreach { value =>
      val req = s"POST / HTTP/1.1\r\nHost: x\r\nContent-Length: $value\r\n\r\nhello"
      HttpParser.parseRequest(reader(req)).assertFailure match {
        case HttpError.InvalidRequest(e) =>
          assert(e.message.contains("Invalid Content-Length"), s"$value: ${e.message}")
        case other => fail(s"$value: expected InvalidRequest, got $other")
      }
    }
  }

  test("parseRequest accepts OWS-padded Content-Length and reads the body") {
    val req = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length:   5   \r\n\r\nhello"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    request.body match {
      case Body.Binary(bytes, _) => assertEquals(bytes.asString(Charset.UTF8), "hello")
      case other => fail(s"Expected Body.Binary, got $other")
    }
  }

  test("parseRequest rejects non-hex chunk sizes (RFC 9112 §7.1)") {
    List("+5", "-5", "0x5").foreach { size =>
      val req =
        s"POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n$size\r\nhello\r\n0\r\n\r\n"
      val request = HttpParser.parseRequest(reader(req)).assertSuccess
      request.body match {
        case stream: Body.Stream =>
          stream.asString().assertFailure match {
            case HttpError.InvalidRequest(e) =>
              assert(e.message.contains("Invalid chunk size"), s"$size: ${e.message}")
            case other => fail(s"$size: expected InvalidRequest, got $other")
          }
        case other => fail(s"$size: expected Body.Stream, got $other")
      }
    }
  }

  test("parseRequest accepts chunk extensions") {
    List("5;foo=bar", "5;foo=\"a;b\"").foreach { extension =>
      val req =
        s"POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n$extension\r\nhello\r\n0\r\n\r\n"
      val request = HttpParser.parseRequest(reader(req)).assertSuccess
      request.body match {
        case stream: Body.Stream => assertEquals(stream.asString().assertSuccess, "hello")
        case other => fail(s"$extension: expected Body.Stream, got $other")
      }
    }
  }

  test("parseRequest rejects a bare-LF request line (RFC 9112 §2.2)") {
    val req = "GET / HTTP/1.1\nHost: x\n\n"
    HttpParser.parseRequest(reader(req)).assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Bare LF line ending")
        assertEquals(e.rfc, "RFC 9112 Section 2.2")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseRequest rejects bare-LF headers (RFC 9112 §2.2)") {
    val req = "GET / HTTP/1.1\r\nHost: x\n\n"
    HttpParser.parseRequest(reader(req)).assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Bare LF line ending")
        assertEquals(e.rfc, "RFC 9112 Section 2.2")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseResponse rejects a bare-LF status line as InvalidRequest (RFC 9112 §2.2)") {
    val response = "HTTP/1.1 200 OK\nContent-Length: 0\n\n"
    HttpParser.parseResponseWithReader(reader(response)).assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Bare LF line ending")
        assertEquals(e.rfc, "RFC 9112 Section 2.2")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  private def headerBlockRequest(totalHeaderBytes: Int): String = {
    val hostLine = "Host: x"
    val lines = scala.collection.mutable.ArrayBuffer(hostLine)
    var remaining = totalHeaderBytes - (hostLine.length + 2)
    var index = 0
    while remaining > 0 do {
      val prefix = s"X-Pad-$index: "
      val increment = math.min(remaining, 8192)
      val valueLength = increment - (prefix.length + 2)
      assert(valueLength >= 0, s"remaining $remaining too small for prefix $prefix")
      lines += (prefix + ("a" * valueLength))
      remaining -= increment
      index += 1
    }
    assertEquals(lines.map(_.length + 2).sum, totalHeaderBytes)
    s"GET / HTTP/1.1\r\n${lines.mkString("\r\n")}\r\n\r\n"
  }

  test("parseRequest accepts a header block at exactly 64 KiB") {
    val request = HttpParser.parseRequest(reader(headerBlockRequest(64 * 1024))).assertSuccess
    assertEquals(request.headers.getFirst(HeaderNames.Host).map(_.value), Some("x"))
  }

  test("parseRequest rejects a header block above 64 KiB") {
    val request = HttpParser.parseRequest(reader(headerBlockRequest(64 * 1024 + 2)))
    request.assertFailure match {
      case HttpError.InvalidRequest(e) =>
        assertEquals(e.reason, "Headers too large (max 65536 bytes)")
        assertEquals(e.rfc, "RFC 9112 Section 2.3")
      case other => fail(s"Expected InvalidRequest, got $other")
    }
  }

  test("parseRequest accepts a header line at the default 8192-byte line cap") {
    val value = "a" * (8190 - "X-Pad: ".length)
    val req = s"GET / HTTP/1.1\r\nHost: x\r\nX-Pad: $value\r\n\r\n"
    val request = HttpParser.parseRequest(reader(req)).assertSuccess
    assertEquals(request.headers.getFirst("X-Pad").map(_.value.length), Some(value.length))
  }

  test("parseRequest rejects a header line one byte above the default line cap") {
    val value = "a" * (8191 - "X-Pad: ".length)
    val req = s"GET / HTTP/1.1\r\nHost: x\r\nX-Pad: $value\r\n\r\n"
    HttpParser.parseRequest(reader(req)).assertFailure match {
      case HttpError.NetworkError(message, _) =>
        assertEquals(message, "Error reading line: Line length exceeded 8192 bytes")
      case other => fail(s"Expected NetworkError, got $other")
    }
  }

  test("parseRequest folds header names with Locale.ROOT under Turkish default locale") {
    withTurkishLocale {
      val req =
        "GET / HTTP/1.1\r\nHost: example.com\r\nIf-None-Match: \"v1\"\r\nX-Inline-ID: abc\r\n\r\n"
      val request = HttpParser.parseRequest(reader(req)).assertSuccess
      assert(request.headers.getFirst("if-none-match").exists(_.value == "\"v1\""))
      assert(request.headers.getFirst("x-inline-id").exists(_.value == "abc"))
      val names = request.headers.toList.map(_._1)
      assert(names.contains("If-None-Match"), s"stored header names: $names")
      assert(names.contains("X-Inline-ID"), s"stored header names: $names")
      assert(names.forall(_.forall(c => c < 128)), s"non-ASCII header name stored: $names")
    }
  }
}
