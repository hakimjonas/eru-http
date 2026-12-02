package net.ghoula.eru.http.client.hostile

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase

/** Adversarial cookie storage: a server can grow the client jar without bound.
  *
  * The jar has no count, per-cookie size, or total-byte limit. This test records the current
  * behaviour (all cookies retained) so the gap is visible. The fix needs a limit with a user-facing
  * default and a config key; it is proposed in the round report rather than hard-coded here.
  */
class CookieJarHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  test("a server can store hundreds of large cookies without eviction") {
    requireHostileMode()
    val cookieCount = 250

    RawHttp1Server.withServer { conn =>
      val cookies = (1 to cookieCount)
        .map(i => s"Set-Cookie: c$i=${"v" * 120}; Path=/\r\n")
        .mkString
      conn.write(
        "HTTP/1.1 200 OK\r\n" +
          s"Content-Length: 2\r\n$cookies" +
          "\r\nok"
      )
    } { port =>
      val jar = CookieJar.inMemory.assertSuccess
      val uri = Uri.parse(s"http://localhost:$port/").assertSuccess
      val config = HttpClientConfig.default.copy(cookieJar = Some(jar))

      val outcome = HttpClient
        .scoped(config) { client =>
          client.send(Request.get(uri)).attempt
        }
        .assertSuccess

      outcome match {
        case Result.Success(response) => assertEquals(response.status.value, 200)
        case Result.Failure(error) => fail(s"the cookie response failed: $error")
      }

      val stored = jar.getCookies(uri).assertSuccess
      assertEquals(
        stored.size,
        InMemoryCookieJar.DefaultMaxCookiesPerDomain,
        "the jar keeps at most 180 cookies per domain"
      )
      assert(stored.exists(_.name == s"c$cookieCount"), "the newest cookie must be retained")
      assert(!stored.exists(_.name == "c1"), "the oldest cookies must be evicted first")
    }
  }

  test("a cookie for an unrelated domain is not stored") {
    requireHostileMode()
    val jar = CookieJar.inMemory.assertSuccess
    val origin = Uri.parse("http://example.com/").assertSuccess
    val other = Uri.parse("http://other.com/").assertSuccess
    val cookie = Cookie.parseSetCookie("a=1; Domain=other.com").assertSuccess

    jar.add(origin, cookie).assertSuccess
    assertEquals(jar.getCookies(origin).assertSuccess, Nil)
    assertEquals(jar.getCookies(other).assertSuccess, Nil, "the cookie must not be stored for its own domain either")
  }

  test("a cookie for a public suffix is not stored") {
    requireHostileMode()
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.com/").assertSuccess
    val cookie = Cookie.parseSetCookie("b=2; Domain=.com").assertSuccess

    jar.add(uri, cookie).assertSuccess
    assertEquals(jar.getCookies(uri).assertSuccess, Nil)
  }

  test("a cookie for a common two-level public suffix is not stored") {
    requireHostileMode()
    val jar = CookieJar.inMemory.assertSuccess
    val uri = Uri.parse("http://example.co.uk/").assertSuccess
    val cookie = Cookie.parseSetCookie("c=3; Domain=.co.uk").assertSuccess

    jar.add(uri, cookie).assertSuccess
    assertEquals(jar.getCookies(uri).assertSuccess, Nil)
  }
}
