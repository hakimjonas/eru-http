package net.ghoula.eru.http

import munit.*

import TestHelpers.*

/** Tests for ETag parsing and generation.
  *
  * The `*` wildcard parses to an empty list, which represents "match all". SHA-256 produces 32
  * bytes (64 hex characters).
  */
class ETagSpec extends FunSuite {

  test("parse strong ETag") {
    val result = ETag.parse("\"abc123\"").assertSuccess
    assertEquals(result.value, "abc123")
    assertEquals(result.weak, false)
  }

  test("parse weak ETag with W/ prefix") {
    val result = ETag.parse("W/\"abc123\"").assertSuccess
    assertEquals(result.value, "abc123")
    assertEquals(result.weak, true)
  }

  test("parse weak ETag with lowercase w/ prefix") {
    val result = ETag.parse("w/\"abc123\"").assertSuccess
    assertEquals(result.value, "abc123")
    assertEquals(result.weak, true)
  }

  test("parse ETag with special characters") {
    val result = ETag.parse("\"abc-123_xyz.html\"").assertSuccess
    assertEquals(result.value, "abc-123_xyz.html")
  }

  test("parse fails on unquoted value") {
    assert(ETag.parse("abc123").isFailure)
  }

  test("parse fails on empty string") {
    assert(ETag.parse("").isFailure)
  }

  test("parse fails on missing closing quote") {
    assert(ETag.parse("\"abc123").isFailure)
  }

  test("parse fails on missing opening quote") {
    assert(ETag.parse("abc123\"").isFailure)
  }

  test("parseMultiple handles single ETag") {
    val result = ETag.parseMultiple("\"abc123\"").assertSuccess
    assertEquals(result.length, 1)
    assertEquals(result.head.value, "abc123")
  }

  test("parseMultiple handles multiple ETags") {
    val result = ETag.parseMultiple("\"abc123\", \"def456\", W/\"ghi789\"").assertSuccess
    assertEquals(result.length, 3)
    assertEquals(result(0).value, "abc123")
    assertEquals(result(0).weak, false)
    assertEquals(result(1).value, "def456")
    assertEquals(result(1).weak, false)
    assertEquals(result(2).value, "ghi789")
    assertEquals(result(2).weak, true)
  }

  test("parseMultiple handles wildcard *") {
    val result = ETag.parseMultiple("*").assertSuccess
    assertEquals(result.length, 0)
  }

  test("parseMultiple handles whitespace") {
    val result = ETag.parseMultiple("  \"abc123\"  ,  \"def456\"  ").assertSuccess
    assertEquals(result.length, 2)
  }

  test("strong constructor creates strong ETag") {
    val etag = ETag.of("test123").assertSuccess
    assertEquals(etag.value, "test123")
    assertEquals(etag.weak, false)
  }

  test("weak constructor creates weak ETag") {
    val etag = ETag.of("test123", weak = true).assertSuccess
    assertEquals(etag.value, "test123")
    assertEquals(etag.weak, true)
  }

  test("headerValue formats strong ETag") {
    val etag = ETag.of("abc123").assertSuccess
    assertEquals(etag.headerValue, "\"abc123\"")
  }

  test("headerValue formats weak ETag") {
    val etag = ETag.of("abc123", weak = true).assertSuccess
    assertEquals(etag.headerValue, "W/\"abc123\"")
  }

  test("matches: strong ETags match with weak comparison") {
    val etag1 = ETag.of("abc123").assertSuccess
    val etag2 = ETag.of("abc123").assertSuccess
    assert(etag1.matches(etag2, strongComparison = false))
  }

  test("matches: strong ETags match with strong comparison") {
    val etag1 = ETag.of("abc123").assertSuccess
    val etag2 = ETag.of("abc123").assertSuccess
    assert(etag1.matches(etag2, strongComparison = true))
  }

  test("matches: weak and strong ETags match with weak comparison") {
    val etag1 = ETag.of("abc123", weak = true).assertSuccess
    val etag2 = ETag.of("abc123").assertSuccess
    assert(etag1.matches(etag2, strongComparison = false))
  }

  test("matches: weak and strong ETags don't match with strong comparison") {
    val etag1 = ETag.of("abc123", weak = true).assertSuccess
    val etag2 = ETag.of("abc123").assertSuccess
    assert(!etag1.matches(etag2, strongComparison = true))
  }

  test("matches: two weak ETags match with weak comparison") {
    val etag1 = ETag.of("abc123", weak = true).assertSuccess
    val etag2 = ETag.of("abc123", weak = true).assertSuccess
    assert(etag1.matches(etag2, strongComparison = false))
  }

  test("matches: two weak ETags don't match with strong comparison") {
    val etag1 = ETag.of("abc123", weak = true).assertSuccess
    val etag2 = ETag.of("abc123", weak = true).assertSuccess
    assert(!etag1.matches(etag2, strongComparison = true))
  }

  test("matches: different values don't match") {
    val etag1 = ETag.of("abc123").assertSuccess
    val etag2 = ETag.of("def456").assertSuccess
    assert(!etag1.matches(etag2, strongComparison = false))
    assert(!etag1.matches(etag2, strongComparison = true))
  }

  test("matchesAny: finds matching ETag in list") {
    val etag = ETag.of("abc123").assertSuccess
    val others = List(
      ETag.of("def456").assertSuccess,
      ETag.of("abc123").assertSuccess,
      ETag.of("ghi789").assertSuccess
    )
    assert(etag.matchesAny(others, strongComparison = false))
  }

  test("matchesAny: returns false when no match") {
    val etag = ETag.of("xyz999").assertSuccess
    val others = List(
      ETag.of("def456").assertSuccess,
      ETag.of("abc123").assertSuccess,
      ETag.of("ghi789").assertSuccess
    )
    assert(!etag.matchesAny(others, strongComparison = false))
  }

  test("fromBytes generates consistent ETag") {
    val bytes = Bytes.fromString("Hello, World!", Charset.UTF8)
    val etag1 = ETag.fromBytes(bytes)
    val etag2 = ETag.fromBytes(bytes)

    assertEquals(etag1.value, etag2.value)
    assertEquals(etag1.weak, false)
  }

  test("fromBytes generates different ETags for different content") {
    val bytes1 = Bytes.fromString("Hello, World!", Charset.UTF8)
    val bytes2 = Bytes.fromString("Goodbye, World!", Charset.UTF8)

    val etag1 = ETag.fromBytes(bytes1)
    val etag2 = ETag.fromBytes(bytes2)

    assert(etag1.value != etag2.value)
  }

  test("fromContent generates ETag from Text body") {
    val body = Body.Text("Hello, World!", None, Charset.UTF8)
    val etag = ETag.fromContent(body).assertSuccess

    assertEquals(etag.weak, false)
    assert(etag.value.nonEmpty)
  }

  test("fromContent generates ETag from Binary body") {
    val bytes = Bytes.fromString("Binary content", Charset.UTF8)
    val body = Body.Binary(bytes, None)
    val etag = ETag.fromContent(body).assertSuccess

    assertEquals(etag.weak, false)
    assert(etag.value.nonEmpty)
  }

  test("fromContent generates ETag \"0\" for Empty body") {
    val body = Body.Empty
    val etag = ETag.fromContent(body).assertSuccess

    assertEquals(etag.value, "0")
    assertEquals(etag.weak, false)
  }

  test("fromContentWeak generates weak ETag") {
    val body = Body.Text("Test content", None, Charset.UTF8)
    val etag = ETag.fromContentWeak(body).assertSuccess

    assertEquals(etag.weak, true)
  }

  test("round-trip: parse and serialize strong ETag") {
    val original = "\"abc123def456\""
    val parsed = ETag.parse(original).assertSuccess
    val serialized = parsed.headerValue

    assertEquals(serialized, original)
  }

  test("round-trip: parse and serialize weak ETag") {
    val original = "W/\"abc123def456\""
    val parsed = ETag.parse(original).assertSuccess
    val serialized = parsed.headerValue

    assertEquals(serialized, original)
  }

  test("SHA-256 hash is 64 hex characters") {
    val bytes = Bytes.fromString("test", Charset.UTF8)
    val etag = ETag.fromBytes(bytes)

    assertEquals(etag.value.length, 64)
    assert(etag.value.forall(c => c.isDigit || (c >= 'a' && c <= 'f')))
  }

  test("ETag handles Unicode content") {
    val bytes = Bytes.fromString("Hello 世界 🌍", Charset.UTF8)
    val etag = ETag.fromBytes(bytes)

    assert(etag.value.length == 64)
    assert(etag.value.forall(c => c.isDigit || (c >= 'a' && c <= 'f')))
  }

  test("parseMultiple handles empty string") {
    val result = ETag.parseMultiple("").assertSuccess
    assertEquals(result.length, 0)
  }

  test("parse handles ETag with spaces in value") {
    val result = ETag.parse("\"value with spaces\"")
    assert(result.isFailure)
  }

  test("of rejects DQUOTE, control characters, empty, and a W/ prefix") {
    val invalid = List("", "a\"b", "a\tb", "a\nb", "a\u0000b", "a\u007fb", "W/abc", "w/abc", "a b")
    invalid.foreach { value =>
      assert(ETag.of(value).isFailure, s"value should be rejected: $value")
      assert(ETag.of(value, weak = true).isFailure, s"weak value should be rejected: $value")
    }
  }

  test("of accepts the opaque-tag characters") {
    val valid = List("abc123", "abc-123_xyz.html", "!ok", "~ok", "é")
    valid.foreach { value =>
      val etag = ETag.of(value).assertSuccess
      assertEquals(etag.value, value)
      assertEquals(etag.weak, false)
    }
  }

  test("round-trip: of, headerValue, and parse for strong and weak") {
    val strong = ETag.of("abc123").assertSuccess
    assertEquals(ETag.parse(strong.headerValue).assertSuccess.value, strong.value)
    assertEquals(ETag.parse(strong.headerValue).assertSuccess.weak, strong.weak)

    val weak = ETag.of("abc123", weak = true).assertSuccess
    assertEquals(ETag.parse(weak.headerValue).assertSuccess.value, weak.value)
    assertEquals(ETag.parse(weak.headerValue).assertSuccess.weak, weak.weak)
  }
}
