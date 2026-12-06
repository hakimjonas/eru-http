package net.ghoula.eru.http.client

import munit.{FunSuite, Location}

import java.time.Instant
import java.time.temporal.ChronoUnit

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.prelude.*

/** Tests for CookieJar domain/path matching, expiration, removal, and concurrency.
  *
  * The concurrent add/get test asserts 5 cookies remain after the writer/reader burst: each of the
  * 5 writers adds 20 cookies under the same name, and a per-name overwrite collapses each writer's
  * batch to a single cookie.
  */
class CookieJarSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try {
      EruRuntime.shared.cleanup()
    } catch {
      case _: Exception => ()
    }
    super.afterAll()
  }

  extension [E, A](eru: Eru[E, A]) {
    def assertSuccess(using loc: Location): A = {
      eru.attempt.unsafeRunSync() match {
        case Result.Success(value) => value
        case Result.Failure(error) =>
          fail(s"Expected success but got failure: $error")(using loc)
      }
    }
  }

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

  test("CookieJar - add and retrieve cookie") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie = makeCookie("sessionId", "abc123")

    jar.add(uri, cookie).assertSuccess
    val cookies = jar.getCookies(uri).assertSuccess

    assertEquals(cookies.length, 1)
    assertEquals(cookies(0).name, "sessionId")
    assertEquals(cookies(0).value, "abc123")
  }

  test("CookieJar - host-only cookies work for IPv6 and IPv4 origins") {
    val jar = CookieJar.inMemory.assertSuccess
    val ipv6 = Uri.parse("http://[::1]/").assertSuccess
    val ipv6Port = Uri.parse("http://[::1]:8080/").assertSuccess
    val ipv4 = Uri.parse("http://127.0.0.1/").assertSuccess

    jar.add(ipv6, makeCookie("v6", "one")).assertSuccess
    jar.add(ipv6Port, makeCookie("v6p", "two")).assertSuccess
    jar.add(ipv4, makeCookie("v4", "three")).assertSuccess

    assertEquals(jar.getCookies(ipv6).assertSuccess.map(_.name).sorted, List("v6", "v6p"))
    assertEquals(jar.getCookies(ipv6Port).assertSuccess.map(_.name).sorted, List("v6", "v6p"))
    assertEquals(jar.getCookies(ipv4).assertSuccess.map(_.name), List("v4"))
    assertEquals(jar.getCookies(Uri.parse("http://[::2]/").assertSuccess).assertSuccess, Nil)
  }

  test("CookieJar - add multiple cookies") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie1 = makeCookie("sessionId", "abc123")
    val cookie2 = makeCookie("userId", "xyz789")

    jar.add(uri, cookie1).assertSuccess
    jar.add(uri, cookie2).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess

    assertEquals(cookies.length, 2)
    assert(cookies.exists(_.name == "sessionId"))
    assert(cookies.exists(_.name == "userId"))
  }

  test("CookieJar - update cookie with same name") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie1 = makeCookie("sessionId", "old_value")
    val cookie2 = makeCookie("sessionId", "new_value")

    jar.add(uri, cookie1).assertSuccess
    jar.add(uri, cookie2).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess

    assertEquals(cookies.length, 1)
    assertEquals(cookies(0).value, "new_value")
  }

  test("CookieJar - domain matching exact") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie = makeCookie("id", "value", domain = Some("example.com"))

    jar.add(uri, cookie).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 1)
  }

  test("CookieJar - domain matching subdomain") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/").assertSuccess
    val getUri = Uri.parse("http://sub.example.com/").assertSuccess
    val cookie = makeCookie("id", "value", domain = Some("example.com"))

    jar.add(setUri, cookie).assertSuccess

    val cookies = jar.getCookies(getUri).assertSuccess
    assertEquals(cookies.length, 1)
  }

  test("CookieJar - domain matching does not match parent") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://sub.example.com/").assertSuccess
    val getUri = Uri.parse("http://example.com/").assertSuccess
    val cookie = makeCookie("id", "value", domain = Some("sub.example.com"))

    jar.add(setUri, cookie).assertSuccess

    val cookies = jar.getCookies(getUri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - domain matching different domain") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/").assertSuccess
    val getUri = Uri.parse("http://other.com/").assertSuccess
    val cookie = makeCookie("id", "value", domain = Some("example.com"))

    jar.add(setUri, cookie).assertSuccess

    val cookies = jar.getCookies(getUri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - uses host as default domain when cookie has no domain") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/").assertSuccess
    val getUriSame = Uri.parse("http://example.com/path").assertSuccess
    val getUriDifferent = Uri.parse("http://other.com/").assertSuccess
    val cookie = makeCookie("id", "value")

    jar.add(setUri, cookie).assertSuccess

    val cookiesSame = jar.getCookies(getUriSame).assertSuccess
    assertEquals(cookiesSame.length, 1)

    val cookiesDifferent = jar.getCookies(getUriDifferent).assertSuccess
    assertEquals(cookiesDifferent.length, 0)
  }

  test("CookieJar - path matching exact") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/docs").assertSuccess
    val cookie = makeCookie("id", "value", path = Some("/docs"))

    jar.add(uri, cookie).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 1)
  }

  test("CookieJar - path matching subpath") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/docs").assertSuccess
    val getUri = Uri.parse("http://example.com/docs/api").assertSuccess
    val cookie = makeCookie("id", "value", path = Some("/docs"))

    jar.add(setUri, cookie).assertSuccess

    val cookies = jar.getCookies(getUri).assertSuccess
    assertEquals(cookies.length, 1)
  }

  test("CookieJar - path matching does not match different path") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/docs").assertSuccess
    val getUri = Uri.parse("http://example.com/api").assertSuccess
    val cookie = makeCookie("id", "value", path = Some("/docs"))

    jar.add(setUri, cookie).assertSuccess

    val cookies = jar.getCookies(getUri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - uses default path when cookie has no path") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/docs/page.html").assertSuccess
    val getUri = Uri.parse("http://example.com/docs/other.html").assertSuccess
    val cookie = makeCookie("id", "value")

    jar.add(setUri, cookie).assertSuccess

    val cookies = jar.getCookies(getUri).assertSuccess
    assertEquals(cookies.length, 1)
  }

  test("CookieJar - default path for root URI") {
    val jar = CookieJar.inMemory.assertSuccess
    val setUri = Uri.parse("http://example.com/").assertSuccess
    val cookie = makeCookie("id", "value")

    jar.add(setUri, cookie).assertSuccess

    val cookies1 = jar.getCookies(Uri.parse("http://example.com/").assertSuccess).assertSuccess
    val cookies2 = jar.getCookies(Uri.parse("http://example.com/docs").assertSuccess).assertSuccess

    assertEquals(cookies1.length, 1)
    assertEquals(cookies2.length, 1)
  }

  test("CookieJar - filters out expired cookies (Max-Age)") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie = makeCookie("id", "value", maxAge = Some(-1))

    jar.add(uri, cookie).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - filters out expired cookies (Expires)") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val past = Instant.now().minus(1, ChronoUnit.DAYS)
    val cookie = makeCookie("id", "value", expires = Some(past))

    jar.add(uri, cookie).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - includes non-expired cookies") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val future = Instant.now().plus(1, ChronoUnit.DAYS)
    val cookie = makeCookie("id", "value", expires = Some(future))

    jar.add(uri, cookie).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 1)
  }

  test("CookieJar - remove cookie by name") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie = makeCookie("sessionId", "abc123")

    jar.add(uri, cookie).assertSuccess
    jar.remove("sessionId", None, None).assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - remove cookie by name and domain") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri1 = Uri.parse("http://example.com/").assertSuccess
    val uri2 = Uri.parse("http://other.com/").assertSuccess
    val cookie1 = makeCookie("id", "value1", domain = Some("example.com"))
    val cookie2 = makeCookie("id", "value2", domain = Some("other.com"))

    jar.add(uri1, cookie1).assertSuccess
    jar.add(uri2, cookie2).assertSuccess

    jar.remove("id", Some("example.com"), None).assertSuccess

    val cookies1 = jar.getCookies(uri1).assertSuccess
    val cookies2 = jar.getCookies(uri2).assertSuccess

    assertEquals(cookies1.length, 0)
    assertEquals(cookies2.length, 1)
  }

  test("CookieJar - remove cookie by name, domain, and path") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/docs").assertSuccess
    val cookie1 = makeCookie("id", "value1", domain = Some("example.com"), path = Some("/docs"))
    val cookie2 = makeCookie("id", "value2", domain = Some("example.com"), path = Some("/api"))

    jar.add(uri, cookie1).assertSuccess
    jar.add(uri, cookie2).assertSuccess

    jar.remove("id", Some("example.com"), Some("/docs")).assertSuccess

    val cookiesDocs = jar.getCookies(uri).assertSuccess
    val cookiesApi = jar.getCookies(Uri.parse("http://example.com/api").assertSuccess).assertSuccess

    assertEquals(cookiesDocs.length, 0)
    assertEquals(cookiesApi.length, 1)
  }

  test("CookieJar - clear all cookies") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri1 = Uri.parse("http://example.com/").assertSuccess
    val uri2 = Uri.parse("http://other.com/").assertSuccess
    val cookie1 = makeCookie("id1", "value1")
    val cookie2 = makeCookie("id2", "value2")

    jar.add(uri1, cookie1).assertSuccess
    jar.add(uri2, cookie2).assertSuccess

    jar.clear().assertSuccess

    val cookies1 = jar.getCookies(uri1).assertSuccess
    val cookies2 = jar.getCookies(uri2).assertSuccess

    assertEquals(cookies1.length, 0)
    assertEquals(cookies2.length, 0)
  }

  test("CookieJar - concurrent add operations") {
    val program = for {
      jar <- CookieJar.inMemory
      uri <- Uri.parse("http://example.com/").mapError(e => HttpError.InvalidRequest(InvalidRequest(e.reason, e.rfc)))

      fibers = (0 until 100).map { i =>
        jar.add(uri, makeCookie(s"cookie-$i", s"value-$i"))
      }.toList

      _ <- parSequence(fibers)

      cookies <- jar.getCookies(uri)
    } yield {
      assertEquals(cookies.length, 100)
      (0 until 100).foreach { i =>
        assert(cookies.exists(_.name == s"cookie-$i"))
      }
    }

    program.assertSuccess
  }

  test("CookieJar - concurrent add and get operations") {
    val program = for {
      jar <- CookieJar.inMemory
      uri <- Uri.parse("http://example.com/").mapError(e => HttpError.InvalidRequest(InvalidRequest(e.reason, e.rfc)))

      writers = (0 until 5).map { writerId =>
        Eru.foreach((0 until 20).toList) { i =>
          jar.add(uri, makeCookie(s"cookie-$writerId", s"value-$i"))
        }
      }.toList

      readers = (0 until 5).map { _ =>
        Eru.foreach((0 until 20).toList) { _ =>
          jar.getCookies(uri)
        }
      }.toList

      _ <- parSequence(writers ++ readers)

      cookies <- jar.getCookies(uri)
    } yield {
      assertEquals(cookies.length, 5)
      (0 until 5).foreach { writerId =>
        assert(cookies.exists(_.name == s"cookie-$writerId"))
      }
    }

    program.assertSuccess
  }

  test("CookieJar - getCookies returns empty list for unknown URI") {
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://unknown.com/").assertSuccess

    val cookies = jar.getCookies(uri).assertSuccess
    assertEquals(cookies.length, 0)
  }

  test("CookieJar - remove non-existent cookie does not fail") {
    val jar = CookieJar.inMemory.assertSuccess

    jar.remove("nonexistent", None, None).assertSuccess
  }

  test("CookieJar - clear empty jar does not fail") {
    val jar = CookieJar.inMemory.assertSuccess

    jar.clear().assertSuccess
  }

  test("CookieJar - enforces per-domain and per-cookie bounds") {
    val jar = CookieJar.inMemory(2, 16, 100).assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess

    jar.add(uri, makeCookie("a", "1")).assertSuccess
    jar.add(uri, makeCookie("b", "2")).assertSuccess
    jar.add(uri, makeCookie("c", "3")).assertSuccess

    assertEquals(jar.getCookies(uri).assertSuccess.map(_.name).sorted, List("b", "c"))

    jar.add(uri, makeCookie("huge", "v" * 20)).assertSuccess
    assertEquals(jar.getCookies(uri).assertSuccess.map(_.name).sorted, List("b", "c"))
  }

  test("CookieJar - total bound evicts the oldest across domains") {
    val jar = CookieJar.inMemory(10, 100, 2).assertSuccess
    val one = Uri.parse("http://example.com/").assertSuccess
    val two = Uri.parse("http://other.com/").assertSuccess

    jar.add(one, makeCookie("a", "1")).assertSuccess
    jar.add(two, makeCookie("b", "2")).assertSuccess
    jar.add(one, makeCookie("c", "3")).assertSuccess

    assertEquals(jar.getCookies(one).assertSuccess.map(_.name), List("c"))
    assertEquals(jar.getCookies(two).assertSuccess.map(_.name), List("b"))
  }
}
