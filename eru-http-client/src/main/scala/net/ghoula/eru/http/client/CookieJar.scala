package net.ghoula.eru.http.client

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

import net.ghoula.eru.*
import net.ghoula.eru.http.*

/** Cookie storage for HTTP clients following RFC 6265.
  *
  * A CookieJar stores cookies received from servers and provides them back in subsequent requests
  * according to domain and path matching rules.
  *
  * Implementations must be thread-safe for concurrent access.
  */
trait CookieJar {

  /** Adds a cookie to the jar for the given URI.
    *
    * The cookie's domain and path attributes will be used to determine which requests should
    * include this cookie. If the cookie has no domain, it will be associated with the URI's host.
    *
    * @param uri
    *   The URI from which the cookie was received
    * @param cookie
    *   The cookie to add
    * @return
    *   Success or an error
    */
  def add(uri: Uri, cookie: Cookie): Eru[HttpError, Unit]

  /** Retrieves all cookies that should be sent with a request to the given URI.
    *
    * This method applies domain matching and path matching rules per RFC 6265 to determine which
    * cookies are applicable. Expired cookies are filtered out.
    *
    * @param uri
    *   The URI for which to retrieve cookies
    * @return
    *   A list of cookies to include in the request
    */
  def getCookies(uri: Uri): Eru[HttpError, List[Cookie]]

  /** Removes a specific cookie from the jar.
    *
    * @param name
    *   The cookie name
    * @param domain
    *   The cookie domain (optional)
    * @param path
    *   The cookie path (optional)
    * @return
    *   Success or an error
    */
  def remove(name: String, domain: Option[String], path: Option[String]): Eru[HttpError, Unit]

  /** Removes all cookies from the jar.
    *
    * @return
    *   Success or an error
    */
  def clear(): Eru[HttpError, Unit]
}

object CookieJar {

  /** Creates an in-memory cookie jar with the default bounds (180 cookies per domain, 4096 bytes
    * per cookie, 3000 cookies total).
    *
    * This implementation stores cookies in memory and is thread-safe for concurrent access using
    * ConcurrentHashMap.
    *
    * @return
    *   A new in-memory cookie jar
    */
  def inMemory: Eru[HttpError, CookieJar] =
    Eru.succeed(new InMemoryCookieJar())

  /** Creates an in-memory cookie jar with explicit bounds.
    *
    * @param maxCookiesPerDomain
    *   cookies retained per domain; the oldest is evicted first
    * @param maxCookieBytes
    *   maximum name plus value bytes for one cookie; larger cookies are dropped
    * @param maxTotalCookies
    *   cookies retained across all domains; the oldest is evicted first
    */
  def inMemory(
    maxCookiesPerDomain: Int,
    maxCookieBytes: Int,
    maxTotalCookies: Int
  ): Eru[HttpError, CookieJar] =
    Eru.succeed(new InMemoryCookieJar(maxCookiesPerDomain, maxCookieBytes, maxTotalCookies))
}

/** In-memory implementation of CookieJar using ConcurrentHashMap for thread safety.
  *
  * Cookies are stored in a map keyed by (domain, path, name) to allow efficient lookup and removal.
  * The jar is bounded: a new cookie is admitted only after expired entries are removed and, if
  * needed, the oldest entries in its domain and then the oldest entries overall are evicted. A
  * cookie that still does not fit is dropped.
  */
private[client] final class InMemoryCookieJar(
  maxCookiesPerDomain: Int = InMemoryCookieJar.DefaultMaxCookiesPerDomain,
  maxCookieBytes: Int = InMemoryCookieJar.DefaultMaxCookieBytes,
  maxTotalCookies: Int = InMemoryCookieJar.DefaultMaxTotalCookies
) extends CookieJar {

  import InMemoryCookieJar.Stored

  private val cookies = new ConcurrentHashMap[CookieKey, Stored]()
  private val sequence = new java.util.concurrent.atomic.AtomicLong(0L)

  override def add(uri: Uri, cookie: Cookie): Eru[HttpError, Unit] = {
    val effectiveDomain = cookie.domain.getOrElse(uri.host.getOrElse(""))
    val effectivePath = cookie.path.getOrElse(defaultPath(uri.path))

    cookie
      .withDomain(Some(effectiveDomain))
      .flatMap(_.withPath(Some(effectivePath)))
      .mapError(HttpError.InvalidCookie.apply)
      .flatMap { normalizedCookie =>
        Eru.effectTotal {
          val key = CookieKey(effectiveDomain, effectivePath, cookie.name)

          val host = uri.host.getOrElse("")
          val domainAllowed = cookie.domain.forall { domain =>
            val bare = domain.stripPrefix(".").toLowerCase(java.util.Locale.ROOT)
            bare.contains(".") &&
            !InMemoryCookieJar.PublicSuffixes.contains(bare) &&
            (host.equalsIgnoreCase(bare) || host.toLowerCase(java.util.Locale.ROOT).endsWith("." + bare))
          }

          val bytes = normalizedCookie.name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length +
            normalizedCookie.value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length

          this.synchronized {
            if domainAllowed && bytes <= maxCookieBytes && maxCookiesPerDomain > 0 && maxTotalCookies > 0 then {
              val replaced = Option(cookies.remove(key)).isDefined

              if !replaced then {
                evictExpired()
                while domainCount(effectiveDomain) >= maxCookiesPerDomain && evictOldestIn(effectiveDomain) do ()
                while cookies.size() >= maxTotalCookies && evictOldest() do ()
              }

              val fits = replaced ||
                (domainCount(effectiveDomain) < maxCookiesPerDomain && cookies.size() < maxTotalCookies)

              if fits then { cookies.put(key, Stored(normalizedCookie, sequence.incrementAndGet())); () }
            }
          }
          ()
        }
      }
  }

  override def getCookies(uri: Uri): Eru[HttpError, List[Cookie]] = {
    Eru.effectTotal {
      val now = Instant.now()
      val requestDomain = uri.host.getOrElse("")
      val requestPath = uri.path

      cookies.values().asScala.toList.map(_.cookie).filter { cookie =>
        !cookie.isExpired(now) &&
        cookie.domainMatches(requestDomain) &&
        cookie.pathMatches(requestPath)
      }
    }
  }

  private def domainCount(domain: String): Int =
    cookies.keySet().asScala.count(_.domain == domain)

  private def evictExpired(): Unit = {
    val now = Instant.now()
    { cookies.entrySet().removeIf(entry => entry.getValue.cookie.isExpired(now)); () }
  }

  /** Remove the oldest cookie in `domain`; returns true when one was removed. */
  private def evictOldestIn(domain: String): Boolean =
    cookies
      .entrySet()
      .asScala
      .filter(_.getKey.domain == domain)
      .minByOption(_.getValue.sequence)
      .exists { entry =>
        cookies.remove(entry.getKey)
        true
      }

  /** Remove the oldest cookie in the jar; returns true when one was removed. */
  private def evictOldest(): Boolean =
    cookies
      .entrySet()
      .asScala
      .minByOption(_.getValue.sequence)
      .exists { entry =>
        cookies.remove(entry.getKey)
        true
      }

  override def remove(name: String, domain: Option[String], path: Option[String]): Eru[HttpError, Unit] = {
    Eru.effectTotal {
      domain match {
        case Some(d) =>
          path match {
            case Some(p) =>
              cookies.remove(CookieKey(d, p, name))
            case None =>
              val keysToRemove = cookies.keySet().asScala.filter { key =>
                key.domain == d && key.name == name
              }
              keysToRemove.foreach(cookies.remove)
          }
        case None =>
          val keysToRemove = cookies.keySet().asScala.filter(_.name == name)
          keysToRemove.foreach(cookies.remove)
      }
      ()
    }
  }

  override def clear(): Eru[HttpError, Unit] = {
    Eru.effectTotal {
      cookies.clear()
      ()
    }
  }

  /** Computes the default path for a cookie per RFC 6265 Section 5.1.4.
    *
    * Rules:
    *   1. If the uri-path is empty or does not start with "/", return "/"
    *   2. If the uri-path contains only a single "/", return "/"
    *   3. Return the uri-path up to (but not including) the last "/"
    */
  private def defaultPath(uriPath: String): String = {
    if uriPath.isEmpty || !uriPath.startsWith("/") then {
      "/"
    } else {
      val lastSlash = uriPath.lastIndexOf('/')
      if lastSlash == 0 then {
        "/"
      } else {
        uriPath.substring(0, lastSlash)
      }
    }
  }
}

private[client] object InMemoryCookieJar {
  val DefaultMaxCookiesPerDomain = 180
  val DefaultMaxCookieBytes = 4096
  val DefaultMaxTotalCookies = 3000

  final case class Stored(cookie: Cookie, sequence: Long)

  /** Common two-level public suffixes. This is not the full Public Suffix List; an unlisted suffix
    * can still be set, which is recorded as a documented gap in SECURITY.md.
    */
  val PublicSuffixes: Set[String] = Set(
    "co.uk",
    "org.uk",
    "ac.uk",
    "gov.uk",
    "com.au",
    "net.au",
    "org.au",
    "co.nz",
    "co.jp",
    "ne.jp",
    "or.jp",
    "com.br",
    "com.cn",
    "co.in",
    "co.za",
    "com.mx",
    "com.tr",
    "co.kr",
    "com.sg",
    "com.tw",
    "com.hk",
    "com.my"
  )
}

/** Key for storing cookies in the jar.
  *
  * Cookies are uniquely identified by (domain, path, name) tuple.
  *
  * @param domain
  *   the cookie domain
  * @param path
  *   the cookie path
  * @param name
  *   the cookie name
  */
private[client] final case class CookieKey(
  domain: String,
  path: String,
  name: String
)
