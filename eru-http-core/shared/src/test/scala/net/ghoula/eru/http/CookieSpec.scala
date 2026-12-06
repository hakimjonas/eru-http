package net.ghoula.eru.http

import munit.FunSuite

import java.time.Instant
import java.time.temporal.ChronoUnit

import TestHelpers.*

class CookieSpec extends FunSuite {

  private def makeCookie(
    name: String,
    value: String,
    domain: Option[String] = None,
    path: Option[String] = None,
    expires: Option[Instant] = None,
    maxAge: Option[Long] = None,
    secure: Boolean = false,
    httpOnly: Boolean = false,
    sameSite: Option[SameSite] = None
  ): Cookie =
    Cookie.of(name, value, domain, path, expires, maxAge, secure, httpOnly, sameSite).assertSuccess

  test("Cookie - parse simple Set-Cookie header") {
    val cookie = Cookie.parseSetCookie("sessionId=abc123").assertSuccess

    assertEquals(cookie.name, "sessionId")
    assertEquals(cookie.value, "abc123")
    assertEquals(cookie.domain, None)
    assertEquals(cookie.path, None)
    assertEquals(cookie.secure, false)
    assertEquals(cookie.httpOnly, false)
    assertEquals(cookie.sameSite, None)
  }

  test("Cookie - parse Set-Cookie with domain") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; Domain=example.com").assertSuccess

    assertEquals(cookie.name, "id")
    assertEquals(cookie.value, "a3fWa")
    assertEquals(cookie.domain, Some("example.com"))
  }

  test("Cookie - parse Set-Cookie with domain starting with dot") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; Domain=.example.com").assertSuccess

    assertEquals(cookie.domain, Some("example.com"))
  }

  test("Cookie - parse Set-Cookie with path") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; Path=/docs").assertSuccess

    assertEquals(cookie.path, Some("/docs"))
  }

  test("Cookie - parse Set-Cookie with Expires") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; Expires=Wed, 21 Oct 2015 07:28:00 GMT").assertSuccess

    assert(cookie.expires.isDefined)
  }

  test("Cookie - parse Set-Cookie with Max-Age") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; Max-Age=3600").assertSuccess

    assertEquals(cookie.maxAge, Some(3600L))
  }

  test("Cookie - parse Set-Cookie with Secure flag") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; Secure").assertSuccess

    assertEquals(cookie.secure, true)
  }

  test("Cookie - parse Set-Cookie with HttpOnly flag") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; HttpOnly").assertSuccess

    assertEquals(cookie.httpOnly, true)
  }

  test("Cookie - parse Set-Cookie with SameSite=Strict") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; SameSite=Strict").assertSuccess

    assertEquals(cookie.sameSite, Some(SameSite.Strict))
  }

  test("Cookie - parse Set-Cookie with SameSite=Lax") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; SameSite=Lax").assertSuccess

    assertEquals(cookie.sameSite, Some(SameSite.Lax))
  }

  test("Cookie - parse Set-Cookie with SameSite=None") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; SameSite=None").assertSuccess

    assertEquals(cookie.sameSite, Some(SameSite.None))
  }

  test("Cookie - parse Set-Cookie with all attributes") {
    val cookie = Cookie
      .parseSetCookie(
        "id=a3fWa; Domain=example.com; Path=/; Max-Age=3600; Secure; HttpOnly; SameSite=Strict"
      )
      .assertSuccess

    assertEquals(cookie.name, "id")
    assertEquals(cookie.value, "a3fWa")
    assertEquals(cookie.domain, Some("example.com"))
    assertEquals(cookie.path, Some("/"))
    assertEquals(cookie.maxAge, Some(3600L))
    assertEquals(cookie.secure, true)
    assertEquals(cookie.httpOnly, true)
    assertEquals(cookie.sameSite, Some(SameSite.Strict))
  }

  test("Cookie - parse Set-Cookie ignores unknown attributes") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; UnknownAttr=value").assertSuccess

    assertEquals(cookie.name, "id")
    assertEquals(cookie.value, "a3fWa")
  }

  test("Cookie - parse Set-Cookie with case-insensitive attributes") {
    val cookie = Cookie.parseSetCookie("id=a3fWa; SECURE; httponly; samesite=strict").assertSuccess

    assertEquals(cookie.secure, true)
    assertEquals(cookie.httpOnly, true)
    assertEquals(cookie.sameSite, Some(SameSite.Strict))
  }

  test("Cookie - fails on empty Set-Cookie header") {
    val result = Cookie.parseSetCookie("")
    assert(result.isFailure)
  }

  test("Cookie - fails on Set-Cookie without value") {
    val result = Cookie.parseSetCookie("sessionId")
    assert(result.isFailure)
  }

  test("Cookie - fails on invalid cookie name") {
    val result = Cookie.parseSetCookie("session id=abc123")
    assert(result.isFailure)
  }

  test("Cookie - parse simple Cookie header") {
    val cookies = Cookie.parseCookie("sessionId=abc123").assertSuccess

    assertEquals(cookies.length, 1)
    assertEquals(cookies(0).name, "sessionId")
    assertEquals(cookies(0).value, "abc123")
  }

  test("Cookie - parse Cookie header with multiple cookies") {
    val cookies = Cookie.parseCookie("sessionId=abc123; userId=xyz789").assertSuccess

    assertEquals(cookies.length, 2)
    assertEquals(cookies(0).name, "sessionId")
    assertEquals(cookies(0).value, "abc123")
    assertEquals(cookies(1).name, "userId")
    assertEquals(cookies(1).value, "xyz789")
  }

  test("Cookie - parse empty Cookie header") {
    val cookies = Cookie.parseCookie("").assertSuccess

    assertEquals(cookies.length, 0)
  }

  test("Cookie - fails on Cookie header without value") {
    val result = Cookie.parseCookie("sessionId")
    assert(result.isFailure)
  }

  test("Cookie - toSetCookieHeader simple") {
    val cookie = makeCookie("sessionId", "abc123")
    val header = cookie.toSetCookieHeader

    assertEquals(header, "sessionId=abc123")
  }

  test("Cookie - toSetCookieHeader with domain") {
    val cookie = makeCookie("sessionId", "abc123", domain = Some("example.com"))
    val header = cookie.toSetCookieHeader

    assert(header.contains("Domain=example.com"))
  }

  test("Cookie - toSetCookieHeader with path") {
    val cookie = makeCookie("sessionId", "abc123", path = Some("/docs"))
    val header = cookie.toSetCookieHeader

    assert(header.contains("Path=/docs"))
  }

  test("Cookie - toSetCookieHeader with Max-Age") {
    val cookie = makeCookie("sessionId", "abc123", maxAge = Some(3600))
    val header = cookie.toSetCookieHeader

    assert(header.contains("Max-Age=3600"))
  }

  test("Cookie - toSetCookieHeader with Secure") {
    val cookie = makeCookie("sessionId", "abc123", secure = true)
    val header = cookie.toSetCookieHeader

    assert(header.contains("Secure"))
  }

  test("Cookie - toSetCookieHeader with HttpOnly") {
    val cookie = makeCookie("sessionId", "abc123", httpOnly = true)
    val header = cookie.toSetCookieHeader

    assert(header.contains("HttpOnly"))
  }

  test("Cookie - toSetCookieHeader with SameSite") {
    val cookie = makeCookie("sessionId", "abc123", sameSite = Some(SameSite.Strict))
    val header = cookie.toSetCookieHeader

    assert(header.contains("SameSite=Strict"))
  }

  test("Cookie - toSetCookieHeader with all attributes") {
    val cookie = makeCookie(
      name = "sessionId",
      value = "abc123",
      domain = Some("example.com"),
      path = Some("/"),
      maxAge = Some(3600),
      secure = true,
      httpOnly = true,
      sameSite = Some(SameSite.Lax)
    )
    val header = cookie.toSetCookieHeader

    assert(header.startsWith("sessionId=abc123"))
    assert(header.contains("Domain=example.com"))
    assert(header.contains("Path=/"))
    assert(header.contains("Max-Age=3600"))
    assert(header.contains("Secure"))
    assert(header.contains("HttpOnly"))
    assert(header.contains("SameSite=Lax"))
  }

  test("Cookie - toCookieHeader") {
    val cookie = makeCookie(
      name = "sessionId",
      value = "abc123",
      domain = Some("example.com"),
      path = Some("/")
    )
    val header = cookie.toCookieHeader

    assertEquals(header, "sessionId=abc123")
  }

  test("Cookie - round-trip Set-Cookie parsing and serialization") {
    val original = "sessionId=abc123; Domain=example.com; Path=/; Secure; HttpOnly"
    val cookie = Cookie.parseSetCookie(original).assertSuccess
    val serialized = cookie.toSetCookieHeader

    val reparsed = Cookie.parseSetCookie(serialized).assertSuccess

    assertEquals(reparsed.name, cookie.name)
    assertEquals(reparsed.value, cookie.value)
    assertEquals(reparsed.domain, cookie.domain)
    assertEquals(reparsed.path, cookie.path)
    assertEquals(reparsed.secure, cookie.secure)
    assertEquals(reparsed.httpOnly, cookie.httpOnly)
  }

  test("Cookie - domainMatches exact match") {
    val cookie = makeCookie("id", "value", domain = Some("example.com"))

    assert(cookie.domainMatches("example.com"))
  }

  test("Cookie - domainMatches subdomain") {
    val cookie = makeCookie("id", "value", domain = Some("example.com"))

    assert(cookie.domainMatches("sub.example.com"))
    assert(cookie.domainMatches("deep.sub.example.com"))
  }

  test("Cookie - domainMatches does not match parent domain") {
    val cookie = makeCookie("id", "value", domain = Some("sub.example.com"))

    assert(!cookie.domainMatches("example.com"))
  }

  test("Cookie - domainMatches no domain restriction") {
    val cookie = makeCookie("id", "value", domain = None)

    assert(cookie.domainMatches("example.com"))
    assert(cookie.domainMatches("other.com"))
  }

  test("Cookie - domainMatches is case-insensitive") {
    val cookie = makeCookie("id", "value", domain = Some("Example.COM"))

    assert(cookie.domainMatches("example.com"))
    assert(cookie.domainMatches("EXAMPLE.COM"))
    assert(cookie.domainMatches("sub.EXAMPLE.com"))
  }

  test("Cookie - pathMatches exact match") {
    val cookie = makeCookie("id", "value", path = Some("/docs"))

    assert(cookie.pathMatches("/docs"))
  }

  test("Cookie - pathMatches subpath") {
    val cookie = makeCookie("id", "value", path = Some("/docs"))

    assert(cookie.pathMatches("/docs/"))
    assert(cookie.pathMatches("/docs/api"))
    assert(cookie.pathMatches("/docs/api/v1"))
  }

  test("Cookie - pathMatches does not match different path") {
    val cookie = makeCookie("id", "value", path = Some("/docs"))

    assert(!cookie.pathMatches("/other"))
    assert(!cookie.pathMatches("/documentation"))
  }

  test("Cookie - pathMatches no path restriction") {
    val cookie = makeCookie("id", "value", path = None)

    assert(cookie.pathMatches("/"))
    assert(cookie.pathMatches("/docs"))
    assert(cookie.pathMatches("/api/v1"))
  }

  test("Cookie - pathMatches root path") {
    val cookie = makeCookie("id", "value", path = Some("/"))

    assert(cookie.pathMatches("/"))
    assert(cookie.pathMatches("/docs"))
    assert(cookie.pathMatches("/api"))
  }

  test("Cookie - isExpired with Max-Age zero") {
    val cookie = makeCookie("id", "value", maxAge = Some(0))

    assert(cookie.isExpired())
  }

  test("Cookie - isExpired with negative Max-Age") {
    val cookie = makeCookie("id", "value", maxAge = Some(-1))

    assert(cookie.isExpired())
  }

  test("Cookie - isExpired with positive Max-Age") {
    val cookie = makeCookie("id", "value", maxAge = Some(3600))

    assert(!cookie.isExpired())
  }

  test("Cookie - isExpired with Expires in past") {
    val past = Instant.now().minus(1, ChronoUnit.DAYS)
    val cookie = makeCookie("id", "value", expires = Some(past))

    assert(cookie.isExpired())
  }

  test("Cookie - isExpired with Expires in future") {
    val future = Instant.now().plus(1, ChronoUnit.DAYS)
    val cookie = makeCookie("id", "value", expires = Some(future))

    assert(!cookie.isExpired())
  }

  test("Cookie - isExpired with no expiration") {
    val cookie = makeCookie("id", "value")

    assert(!cookie.isExpired())
  }

  test("Cookie - round-trip of, toSetCookieHeader, and parseSetCookie") {
    val expires = Instant.parse("2026-12-05T00:00:00Z")
    val original = makeCookie(
      "id",
      "a3fWa",
      domain = Some("example.com"),
      path = Some("/docs"),
      expires = Some(expires),
      maxAge = Some(3600),
      secure = true,
      httpOnly = true,
      sameSite = Some(SameSite.Lax)
    )

    val parsed = Cookie.parseSetCookie(original.toSetCookieHeader).assertSuccess

    assertEquals(parsed.name, original.name)
    assertEquals(parsed.value, original.value)
    assertEquals(parsed.domain, original.domain)
    assertEquals(parsed.path, original.path)
    assertEquals(parsed.expires, original.expires)
    assertEquals(parsed.maxAge, original.maxAge)
    assertEquals(parsed.secure, original.secure)
    assertEquals(parsed.httpOnly, original.httpOnly)
    assertEquals(parsed.sameSite, original.sameSite)
  }

  test("Cookie - round-trip toCookieHeader and parseCookie") {
    val original = makeCookie("id", "a3fWa")

    val parsed = Cookie.parseCookie(original.toCookieHeader).assertSuccess

    assertEquals(parsed, List(original))
  }

  test("Cookie - of rejects invalid names") {
    val invalid = List("", "session id", "a=b", "a;b", "a,b", "a\"b", "a\tb", "a\nb", "a\u0000b")
    invalid.foreach { name =>
      assert(Cookie.of(name, "value").isFailure, s"name should be rejected: $name")
    }
  }

  test("Cookie - of rejects invalid values") {
    val invalid = List("a;b", "a,b", "a\"b", "a\\b", "a\tb", "a\nb", "a\u0000b")
    invalid.foreach { value =>
      assert(Cookie.of("id", value).isFailure, s"value should be rejected: $value")
    }
  }

  test("Cookie - of accepts empty and quoted values") {
    assertEquals(Cookie.of("id", "").assertSuccess.value, "")
    assertEquals(Cookie.of("id", "\"quoted\"").assertSuccess.value, "\"quoted\"")
  }

  test("Cookie - of validates and normalizes the domain") {
    assertEquals(Cookie.of("id", "value", domain = Some(".example.com")).assertSuccess.domain, Some("example.com"))
    assertEquals(Cookie.of("id", "value", domain = Some("Example.COM")).assertSuccess.domain, Some("Example.COM"))
  }

  test("Cookie - accepts a bracketed IPv6 domain literal without DNS lookup") {
    val cookie = Cookie.of("id", "value", domain = Some("[::1]")).assertSuccess
    assertEquals(cookie.domain, Some("[::1]"))
    assert(cookie.domainMatches("[::1]"))
    assert(!cookie.domainMatches("[::2]"))

    val dns = Cookie.of("id", "value", domain = Some("example.com")).assertSuccess
    assert(dns.domainMatches("example.com"))
    assert(dns.domainMatches("sub.example.com"))
    assert(!dns.domainMatches("other.com"))
  }

  test("Cookie - rejects malformed bracketed IPv6 domain literals") {
    List("[:::]", "[1:2:3:4:5:6:7:8:9]", "[]", "[::1").foreach { domain =>
      assert(Cookie.of("id", "value", domain = Some(domain)).isFailure, s"domain should be rejected: $domain")
    }
  }

  test("Cookie - of rejects invalid domains") {
    val invalid = List(
      "",
      ".",
      "bad domain",
      "bad;domain",
      "bad,domain",
      "bad=domain",
      "-bad.com",
      "bad-.com",
      "bad..com",
      "bad.com.",
      "bad_domain.com"
    )
    invalid.foreach { domain =>
      assert(Cookie.of("id", "value", domain = Some(domain)).isFailure, s"domain should be rejected: $domain")
    }
  }

  test("Cookie - of rejects invalid paths") {
    val invalid = List("/a;b", "/a\tb", "/a\nb", "/a\u0000b", "/a\u007fb")
    invalid.foreach { path =>
      assert(Cookie.of("id", "value", path = Some(path)).isFailure, s"path should be rejected: $path")
    }
  }

  test("Cookie - of accepts path characters allowed by the grammar") {
    val valid = List("", "/", "/docs", "/a,b", "/a b")
    valid.foreach { path =>
      assertEquals(Cookie.of("id", "value", path = Some(path)).assertSuccess.path, Some(path))
    }
  }

  test("Cookie - withName and withValue validate") {
    val base = makeCookie("id", "value")

    assertEquals(base.withName("other").assertSuccess.name, "other")
    assert(base.withName("bad name").isFailure)
    assert(base.withName("").isFailure)

    assertEquals(base.withValue("other").assertSuccess.value, "other")
    assert(base.withValue("bad;value").isFailure)
    assert(base.withValue("bad,value").isFailure)
  }

  test("Cookie - withDomain and withPath validate") {
    val base = makeCookie("id", "value")

    assertEquals(base.withDomain(".example.com").assertSuccess.domain, Some("example.com"))
    assertEquals(base.withDomain(None).assertSuccess.domain, None)
    assert(base.withDomain("bad;domain").isFailure)
    assert(base.withDomain("bad..domain").isFailure)

    assertEquals(base.withPath("/docs").assertSuccess.path, Some("/docs"))
    assertEquals(base.withPath(None).assertSuccess.path, None)
    assert(base.withPath("/bad;path").isFailure)
  }

  test("Cookie - total withers replace attributes") {
    val now = Instant.now()
    val updated = makeCookie("id", "value")
      .withExpires(Some(now))
      .withMaxAge(Some(60))
      .withSecure(true)
      .withHttpOnly(true)
      .withSameSite(Some(SameSite.Lax))

    assertEquals(updated.expires, Some(now))
    assertEquals(updated.maxAge, Some(60L))
    assertEquals(updated.secure, true)
    assertEquals(updated.httpOnly, true)
    assertEquals(updated.sameSite, Some(SameSite.Lax))

    val cleared = updated
      .withExpires(None)
      .withMaxAge(None)
      .withSecure(false)
      .withHttpOnly(false)
      .withSameSite(None)

    assertEquals(cleared.expires, None)
    assertEquals(cleared.maxAge, None)
    assertEquals(cleared.secure, false)
    assertEquals(cleared.httpOnly, false)
    assertEquals(cleared.sameSite, None)
  }

  test("SameSite - parse Strict") {
    val sameSite = SameSite.parse("Strict").assertSuccess
    assertEquals(sameSite, SameSite.Strict)
  }

  test("SameSite - parse Lax") {
    val sameSite = SameSite.parse("Lax").assertSuccess
    assertEquals(sameSite, SameSite.Lax)
  }

  test("SameSite - parse None") {
    val sameSite = SameSite.parse("None").assertSuccess
    assertEquals(sameSite, SameSite.None)
  }

  test("SameSite - parse is case-insensitive") {
    assertEquals(SameSite.parse("strict").assertSuccess, SameSite.Strict)
    assertEquals(SameSite.parse("STRICT").assertSuccess, SameSite.Strict)
    assertEquals(SameSite.parse("lax").assertSuccess, SameSite.Lax)
    assertEquals(SameSite.parse("none").assertSuccess, SameSite.None)
  }

  test("SameSite - fails on invalid value") {
    val result = SameSite.parse("Invalid")
    assert(result.isFailure)
  }

  test("Response.addCookie appends and composes") {
    val session = makeCookie("sid", "abc123", httpOnly = true, sameSite = Some(SameSite.Lax))
    val csrf = makeCookie("__csrf", "token", secure = true)

    val response = (for {
      r1 <- Response.ok(Body.Empty).addCookie(session)
      r2 <- r1.addCookie(csrf)
    } yield r2).assertSuccess

    // Set-Cookie is exempt from list combination (RFC 9110 Section 5.5): both cookies must
    // coexist as separate values, in insertion order.
    assertEquals(
      response.headers.get(HeaderNames.SetCookie).map(_.map(_.value)),
      Some(List(session.toSetCookieHeader, csrf.toSetCookieHeader))
    )
    response.validate.assertSuccess
  }
}
