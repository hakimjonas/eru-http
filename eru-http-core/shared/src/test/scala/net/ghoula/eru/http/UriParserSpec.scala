package net.ghoula.eru.http

import munit.FunSuite

import net.ghoula.eru.*

import TestHelpers.*

class UriParserSpec extends FunSuite {

  private def assertParseRejected(input: String, expectedReason: String)(using loc: munit.Location): Unit = {
    val result = Uri.parse(input)
    assert(result.isFailure, s"expected parse failure for '$input'")
    val error = result.assertFailure
    assertEquals(error.reason, expectedReason)
    assertEquals(error.value, input)
    assertEquals(error.rfc, "RFC 3986")
    Uri.parseEither(input) match {
      case Left(e) => assertEquals(e, error)
      case Right(uri) => fail(s"expected parseEither failure for '$input', got ${uri.value}")
    }
  }

  private def assertParseAccepted(input: String)(using loc: munit.Location): Uri = {
    val uri = Uri.parse(input).assertSuccess
    Uri.parseEither(input) match {
      case Right(e) => assertEquals(e, uri)
      case Left(error) => fail(s"expected parseEither success for '$input', got ${error.message}")
    }
    uri
  }

  test("Uri.parse - simple HTTP URI") {
    val uri = Uri.parse("http://example.com/path").assertSuccess

    assertEquals(uri.scheme, Some("http"))
    assertEquals(uri.host, Some("example.com"))
    assertEquals(uri.port, None)
    assertEquals(uri.path, "/path")
    assertEquals(uri.query, None)
    assertEquals(uri.fragment, None)
  }

  test("Uri.parse - HTTPS with port") {
    val uri = Uri.parse("https://example.com:8443/path").assertSuccess

    assertEquals(uri.scheme, Some("https"))
    assertEquals(uri.host, Some("example.com"))
    val portValue = uri.port.map(_.value)
    assertEquals(portValue, Some(8443))
    assertEquals(uri.path, "/path")
  }

  test("Uri.parse - with query string") {
    val uri = Uri.parse("https://api.example.com/users?page=1&limit=10").assertSuccess

    assertEquals(uri.scheme, Some("https"))
    assertEquals(uri.host, Some("api.example.com"))
    assertEquals(uri.path, "/users")
    assertEquals(uri.query, Some("page=1&limit=10"))
  }

  test("Uri.parse - with fragment") {
    val uri = Uri.parse("https://example.com/docs#section-1").assertSuccess

    assertEquals(uri.scheme, Some("https"))
    assertEquals(uri.path, "/docs")
    assertEquals(uri.fragment, Some("section-1"))
  }

  test("Uri.parse - with query and fragment") {
    val uri = Uri.parse("https://example.com/search?q=test#results").assertSuccess

    assertEquals(uri.path, "/search")
    assertEquals(uri.query, Some("q=test"))
    assertEquals(uri.fragment, Some("results"))
  }

  test("Uri.parse - with userinfo") {
    val uri = Uri.parse("https://user:pass@example.com/path").assertSuccess

    assertEquals(uri.host, Some("example.com"))
    val userInfo = uri.authority.flatMap(_.userInfo)
    assertEquals(userInfo, Some("user:pass"))
  }

  test("Uri.parse - path only") {
    val uri = Uri.parse("/relative/path").assertSuccess

    assertEquals(uri.scheme, None)
    assertEquals(uri.host, None)
    assertEquals(uri.path, "/relative/path")
    assert(uri.isRelative)
  }

  test("Uri.parse - scheme with valid characters") {
    val uri1 = Uri.parse("git+ssh://example.com").assertSuccess
    assertEquals(uri1.scheme, Some("git+ssh"))

    val uri2 = Uri.parse("custom-scheme://example.com").assertSuccess
    assertEquals(uri2.scheme, Some("custom-scheme"))

    val uri3 = Uri.parse("scheme.with.dots://example.com").assertSuccess
    assertEquals(uri3.scheme, Some("scheme.with.dots"))
  }

  test("Uri.parse - empty path with authority") {
    val uri = Uri.parse("http://example.com").assertSuccess
    assertEquals(uri.path, "")
  }

  test("Uri.parse - root path") {
    val uri = Uri.parse("http://example.com/").assertSuccess
    assertEquals(uri.path, "/")
  }

  test("Uri.parse - complex path") {
    val uri = Uri.parse("http://example.com/api/v1/users/123/profile").assertSuccess
    assertEquals(uri.path, "/api/v1/users/123/profile")
  }

  test("Uri.parse - port 80 explicit") {
    val uri = Uri.parse("http://example.com:80/path").assertSuccess
    val portValue = uri.port.map(_.value)
    assertEquals(portValue, Some(80))
  }

  test("Uri.parse - port 443 explicit") {
    val uri = Uri.parse("https://example.com:443/path").assertSuccess
    val portValue = uri.port.map(_.value)
    assertEquals(portValue, Some(443))
  }

  test("Uri.parse - fails on empty URI") {
    val result = Uri.parse("")
    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("cannot be empty"))
  }

  test("Uri.parse - fails on invalid port (too high)") {
    val result = Uri.parse("http://example.com:99999/path")
    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("Invalid port"))
  }

  test("Uri.parse - fails on invalid port (zero)") {
    val result = Uri.parse("http://example.com:0/path")
    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("Invalid port"))
  }

  test("Uri.parse - fails on invalid port (negative)") {
    val result = Uri.parse("http://example.com:-1/path")
    assert(result.isFailure)
  }

  test("Uri.parse - fails on invalid port (not a number)") {
    val result = Uri.parse("http://example.com:abc/path")
    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("not a number"))
  }

  test("Uri.value - reconstructs URI correctly") {
    val original = "https://user@example.com:8080/path?query=1#frag"
    val uri = Uri.parse(original).assertSuccess
    val reconstructed = uri.value

    assert(reconstructed.contains("https://"))
    assert(reconstructed.contains("user@"))
    assert(reconstructed.contains("example.com"))
    assert(reconstructed.contains("8080"))
    assert(reconstructed.contains("/path"))
    assert(reconstructed.contains("?query=1"))
    assert(reconstructed.contains("#frag"))
  }

  test("Uri.value - omits default port for HTTP") {
    val uri = Uri.parse("http://example.com:80/path").assertSuccess
    val value = uri.value

    assert(!value.contains(":80"))
    assertEquals(value, "http://example.com/path")
  }

  test("Uri.value - omits default port for HTTPS") {
    val uri = Uri.parse("https://example.com:443/path").assertSuccess
    val value = uri.value

    assert(!value.contains(":443"))
    assertEquals(value, "https://example.com/path")
  }

  test("Uri.value - includes non-default port") {
    val uri = Uri.parse("https://example.com:8443/path").assertSuccess
    val value = uri.value

    assert(value.contains(":8443"))
  }

  test("URL encoding - unreserved characters not encoded") {
    val uri = Uri.http("example.com")
    val result = uri.withQueryParam("key", "azAZ09-._~").assertSuccess

    assert(result.query.get.contains("azAZ09-._~"))
    assert(!result.query.get.contains("%"))
  }

  test("URL encoding - spaces encoded as %20") {
    val uri = Uri.http("example.com")
    val result = uri.withQueryParam("q", "hello world").assertSuccess

    assert(result.query.get.contains("%20"))
  }

  test("URL encoding - special characters encoded") {
    val uri = Uri.http("example.com")
    val result = uri.withQueryParam("data", "a+b=c&d").assertSuccess

    assert(result.query.get.contains("%"))
  }

  test("URI round-trip - parse and reconstruct") {
    val uris = List(
      "http://example.com/path",
      "https://example.com:8080/path?q=1",
      "https://user@example.com/path#frag",
      "ftp://files.example.com:21/download"
    )

    uris.foreach { original =>
      val parsed = Uri.parse(original).assertSuccess
      val reconstructed = parsed.value

      assert(reconstructed.contains(parsed.host.get))
      assert(reconstructed.contains(parsed.path))
    }
  }

  test("resolve - absolute reference replaces the base") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    val resolved = base.resolve("https://other/x?y").assertSuccess
    assertEquals(resolved.value, "https://other/x?y")
  }

  test("resolve - network-path reference inherits the scheme") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    val resolved = base.resolve("//g/x").assertSuccess
    assertEquals(resolved.scheme, Some("http"))
    assertEquals(resolved.host, Some("g"))
    assertEquals(resolved.path, "/x")
  }

  test("resolve - absolute-path reference replaces the path") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    val resolved = base.resolve("/g").assertSuccess
    assertEquals(resolved.value, "http://a/g")
  }

  test("resolve - relative path merges against the base path") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    assertEquals(base.resolve("g").assertSuccess.value, "http://a/b/c/g")
    assertEquals(base.resolve("./g").assertSuccess.value, "http://a/b/c/g")
    assertEquals(base.resolve("g/").assertSuccess.value, "http://a/b/c/g/")
    assertEquals(base.resolve("/g/").assertSuccess.value, "http://a/g/")
  }

  test("resolve - dot segments are removed") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    assertEquals(base.resolve("../g").assertSuccess.value, "http://a/b/g")
    assertEquals(base.resolve("../../g").assertSuccess.value, "http://a/g")
    assertEquals(base.resolve("g/./h").assertSuccess.value, "http://a/b/c/g/h")
    assertEquals(base.resolve("g/../h").assertSuccess.value, "http://a/b/c/h")
    assertEquals(base.resolve("../../../../g").assertSuccess.value, "http://a/g")
  }

  test("resolve - empty reference returns the base") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    val resolved = base.resolve("").assertSuccess
    assertEquals(resolved.value, "http://a/b/c/d;p?q")
  }

  test("resolve - query-only reference replaces the query") {
    val base = Uri.parse("http://a/b/c/d;p?q").assertSuccess
    assertEquals(base.resolve("?y").assertSuccess.value, "http://a/b/c/d;p?y")
  }

  test("resolve - fragment is taken from the reference") {
    val base = Uri.parse("http://a/b/c/d;p?q#old").assertSuccess
    val resolved = base.resolve("g#new").assertSuccess
    assertEquals(resolved.fragment, Some("new"))
  }

  test("resolve - unparsable reference fails") {
    val base = Uri.parse("http://a/b").assertSuccess
    base.resolve("http://").assertFailure
  }

  test("withQueryParam percent-encodes non-ASCII - RFC 3986 unreserved set is ASCII-only") {
    val base = Uri.parse("https://example.com/search").assertSuccess
    val uri = base.withQueryParam("q", "é").assertSuccess
    assertEquals(uri.query, Some("q=%C3%A9"))
  }

  test("withQueryParam leaves the RFC 3986 unreserved characters alone") {
    val base = Uri.parse("https://example.com/search").assertSuccess
    val uri = base.withQueryParam("key_1.x~y", "a-b.c_d~e").assertSuccess
    assertEquals(uri.query, Some("key_1.x~y=a-b.c_d~e"))
  }

  test("withQueryParam percent-encodes reserved and space characters") {
    val base = Uri.parse("https://example.com/search").assertSuccess
    val uri = base.withQueryParam("q", "a b&c").assertSuccess
    assertEquals(uri.query, Some("q=a%20b%26c"))
  }

  test("withQueryParam percent-encodes non-BMP characters as one UTF-8 code point sequence") {
    val base = Uri.http("example.com")
    val uri = base.withQueryParam("emoji", "\ud83d\ude00").assertSuccess
    assertEquals(uri.query, Some("emoji=%F0%9F%98%80"))
  }

  test("Uri.parse - bracketed IPv6 literal round-trips") {
    val uri = Uri.parse("http://[::1]/").assertSuccess

    assertEquals(uri.scheme, Some("http"))
    assertEquals(uri.host, Some("[::1]"))
    assertEquals(uri.port, None)
    assertEquals(uri.path, "/")
    assertEquals(uri.value, "http://[::1]/")
  }

  test("Uri.parse - bracketed IPv6 literal with port") {
    val uri = Uri.parse("http://[::1]:8080/").assertSuccess

    assertEquals(uri.host, Some("[::1]"))
    assertEquals(uri.port.map(_.value), Some(8080))
    assertEquals(uri.value, "http://[::1]:8080/")
  }

  test("Uri.parse - userinfo with bracketed IPv6 literal and port") {
    val uri = Uri.parse("http://user:pass@[::1]:8080/path").assertSuccess

    assertEquals(uri.authority.flatMap(_.userInfo), Some("user:pass"))
    assertEquals(uri.host, Some("[::1]"))
    assertEquals(uri.port.map(_.value), Some(8080))
    assertEquals(uri.value, "http://user:pass@[::1]:8080/path")
  }

  test("Uri.parse - unclosed IPv6 bracket fails") {
    val error = Uri.parse("http://[::1/").assertFailure
    assert(error.reason.contains("Unclosed IPv6 literal"), error.reason)
  }

  test("Uri.parse - invalid IPv6 literal fails") {
    val error = Uri.parse("http://[:::]/").assertFailure
    assert(error.reason.contains("Invalid IPv6 literal"), error.reason)
  }

  test("Uri.parse - trailing junk after IPv6 bracket fails") {
    val error = Uri.parse("http://[::1]junk/").assertFailure
    assert(error.reason.contains("Unexpected characters after IPv6 literal"), error.reason)
  }

  test("Uri.parse - unbracketed IPv6 is rejected") {
    val error = Uri.parse("http://::1/").assertFailure
    assert(error.reason.contains("IPv6 literals must be bracketed"), error.reason)
  }

  test("Uri.parse - IPv4 and DNS hosts are unchanged") {
    val ipv4 = Uri.parse("http://127.0.0.1:8080/").assertSuccess
    assertEquals(ipv4.host, Some("127.0.0.1"))
    assertEquals(ipv4.port.map(_.value), Some(8080))

    val dns = Uri.parse("http://example.com/").assertSuccess
    assertEquals(dns.host, Some("example.com"))
  }

  test("Uri.parse - rejects malformed percent-encoding in path, query, and fragment") {
    assertParseRejected("/bad%", "Invalid percent-encoding in path: %")
    assertParseRejected("/bad%2", "Invalid percent-encoding in path: %2")
    assertParseRejected("/bad%ZZ", "Invalid percent-encoding in path: %ZZ")
    assertParseRejected("/?q=%G0", "Invalid percent-encoding in query: %G0")
    assertParseRejected("/#%0", "Invalid percent-encoding in fragment: %0")
  }

  test("Uri.parse - rejects raw spaces in path, query, and fragment") {
    assertParseRejected("/bad path", "Invalid character in path: U+0020")
    assertParseRejected("/?q=a b", "Invalid character in query: U+0020")
    assertParseRejected("/#a b", "Invalid character in fragment: U+0020")
  }

  test("Uri.parse - rejects raw non-ASCII characters in path, query, and fragment") {
    assertParseRejected("/caf\u00e9", "Invalid character in path: U+00E9")
    assertParseRejected("/?q=\u4e2d\u6587", "Invalid character in query: U+4E2D")
    assertParseRejected("/#\u00e9", "Invalid character in fragment: U+00E9")
  }

  test("Uri.parse - rejects disallowed printable characters in path, query, and fragment") {
    assertParseRejected("/a[b]", "Invalid character in path: U+005B")
    assertParseRejected("/a\\b", "Invalid character in path: U+005C")
    assertParseRejected("/?q=<x>", "Invalid character in query: U+003C")
    assertParseRejected("/#f{", "Invalid character in fragment: U+007B")
  }

  test("Uri.parse - rejects control characters in query and fragment") {
    assertParseRejected("/?q=a\u0000b", "Invalid character in query: U+0000")
    assertParseRejected("/?q=a\rb", "Invalid character in query: U+000D")
    assertParseRejected("/#a\u0000b", "Invalid character in fragment: U+0000")
    assertParseRejected("/#a\u0007b", "Invalid character in fragment: U+0007")
  }

  test("Uri.parse - accepts RFC 3986 path, query, and fragment characters and percent-encoding") {
    val inputs = List(
      "/a-b._~!$&'()*+,;=:@/%20",
      "/?q=a/b?c&x=1%2F",
      "/#f/c?d%20",
      "/foo%00bar",
      "/%00%2f%FF",
      "/?#"
    )
    inputs.foreach { input =>
      assertParseAccepted(input)
    }
    val emptyQueryFragment = assertParseAccepted("/?#")
    assertEquals(emptyQueryFragment.query, Some(""))
    assertEquals(emptyQueryFragment.fragment, Some(""))
  }

  test("Uri.parse - accepts control characters in the path as the bounded exception") {
    val nul = assertParseAccepted("/foo\u0000bar")
    assertEquals(nul.path, "/foo\u0000bar")
    val del = assertParseAccepted("/foo\u007fbar")
    assertEquals(del.path, "/foo\u007fbar")
  }

  // Parity tests pin both entry points to the shared parser. If either path ignores the shared
  // result or changes error text, the equality assertions below fail.
  test("Uri.parseEither - matches parse for valid URIs") {
    val inputs = List(
      "http://example.com/path",
      "https://example.com:8443/path",
      "https://api.example.com/users?page=1&limit=10",
      "https://example.com/docs#section-1",
      "https://user:pass@example.com/path",
      "/relative/path",
      "http://[::1]/",
      "http://[::1]:8080/",
      "http://user:pass@[::1]:8080/path",
      "http://127.0.0.1:8080/",
      "http://example.com:65535/path"
    )

    inputs.foreach { input =>
      Uri.parseEither(input) match {
        case Right(pureUri) =>
          assertEquals(pureUri, Uri.parse(input).assertSuccess)
        case Left(error) =>
          fail(s"Expected success for '$input' but got ${error.message}")
      }
    }
  }

  test("Uri.parseEither - matches parse for invalid URIs") {
    val cases = List(
      "" -> "URI cannot be empty",
      "http://example.com:99999/path" -> "Invalid port: 99999 (must be 1-65535)",
      "http://example.com:0/path" -> "Invalid port: 0 (must be 1-65535)",
      "http://example.com:-1/path" -> "Invalid port: -1 (must be 1-65535)",
      "http://example.com:abc/path" -> "Invalid port: abc (not a number)",
      "http://example.com:65536/" -> "Invalid port: 65536 (must be 1-65535)",
      "http://[::1/" -> "Unclosed IPv6 literal bracket",
      "http://[:::]/" -> "Invalid IPv6 literal: [:::]",
      "http://[::1]junk/" -> "Unexpected characters after IPv6 literal: junk",
      "http://::1/" -> "IPv6 literals must be bracketed",
      "http://" -> "Authority cannot be empty"
    )

    cases.foreach { case (input, expectedReason) =>
      Uri.parseEither(input) match {
        case Left(error) =>
          assertEquals(error, Uri.parse(input).assertFailure)
          assertEquals(error.value, input)
          assertEquals(error.reason, expectedReason)
          assertEquals(error.rfc, "RFC 3986")
        case Right(uri) =>
          fail(s"Expected failure for '$input' but got ${uri.value}")
      }
    }
  }

  test("Uri.parseEither - pure synchronous result needs no runtime or effect execution") {
    val valid = Uri.parseEither("https://example.com:8443/path?q=1#frag")
    val invalid = Uri.parseEither("http://example.com:0/path")

    valid match {
      case Right(uri) =>
        assertEquals(uri.scheme, Some("https"))
        assertEquals(uri.host, Some("example.com"))
        assertEquals(uri.port.map(_.value), Some(8443))
        assertEquals(uri.path, "/path")
        assertEquals(uri.query, Some("q=1"))
        assertEquals(uri.fragment, Some("frag"))
      case Left(error) =>
        fail(s"Unexpected failure: ${error.message}")
    }

    invalid match {
      case Left(error) =>
        assertEquals(error, Uri.InvalidUri("http://example.com:0/path", "Invalid port: 0 (must be 1-65535)"))
      case Right(uri) =>
        fail(s"Unexpected success: ${uri.value}")
    }
  }

  test("Uri.parseEither - boundary values and empty query/fragment match parse") {
    val validInputs = List(
      "http://example.com:65535/path",
      "https://example.com:1/path"
    )
    validInputs.foreach { input =>
      Uri.parseEither(input) match {
        case Right(pureUri) =>
          assertEquals(pureUri, Uri.parse(input).assertSuccess)
        case Left(error) =>
          fail(s"Expected success for '$input' but got ${error.message}")
      }
    }

    val emptyQueryFragment = "http://example.com/?#"
    Uri.parseEither(emptyQueryFragment) match {
      case Right(pureUri) =>
        assertEquals(pureUri.query, Some(""))
        assertEquals(pureUri.fragment, Some(""))
        assertEquals(pureUri, Uri.parse(emptyQueryFragment).assertSuccess)
      case Left(error) =>
        fail(s"Unexpected failure: ${error.message}")
    }
  }

  test("Uri.defaultPort - scheme-aware defaults with Locale.ROOT folding") {
    assertEquals(Uri.defaultPort(Some("http")), Some(80))
    assertEquals(Uri.defaultPort(Some("https")), Some(443))
    assertEquals(Uri.defaultPort(Some("HTTP")), Some(80))
    assertEquals(Uri.defaultPort(Some("FTP")), None)
    assertEquals(Uri.defaultPort(None), None)
  }

  test("Uri.hostHeader - omits only the scheme default port") {
    assertEquals(Uri.hostHeader(Some("http"), "example.com", Some(80)), "example.com")
    assertEquals(Uri.hostHeader(Some("http"), "example.com", Some(443)), "example.com:443")
    assertEquals(Uri.hostHeader(Some("https"), "example.com", Some(443)), "example.com")
    assertEquals(Uri.hostHeader(Some("https"), "example.com", Some(80)), "example.com:80")
    assertEquals(Uri.hostHeader(Some("http"), "example.com", None), "example.com")
    assertEquals(Uri.hostHeader(Some("HTTP"), "example.com", Some(80)), "example.com")
    assertEquals(Uri.hostHeader(Some("ftp"), "example.com", Some(21)), "example.com:21")
    assertEquals(Uri.hostHeader(None, "example.com", Some(80)), "example.com:80")
    assertEquals(Uri.hostHeader(None, "example.com", None), "example.com")
    assertEquals(Uri.hostHeader(Some("http"), "[::1]", Some(443)), "[::1]:443")
    assertEquals(Uri.hostHeader(Some("https"), "[::1]", Some(443)), "[::1]")
  }
}
