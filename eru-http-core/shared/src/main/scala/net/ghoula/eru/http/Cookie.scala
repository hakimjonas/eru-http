package net.ghoula.eru.http

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

import net.ghoula.eru.*
import net.ghoula.eru.prelude.*

/** HTTP Cookie as defined in RFC 6265.
  *
  * A cookie with all its attributes as specified in the Set-Cookie header. Values are validated by
  * [[Cookie.of]]; the wire parsers [[Cookie.parseSetCookie]] and [[Cookie.parseCookie]] are the
  * entry points for untrusted input.
  */
opaque type Cookie = Cookie.Data

object Cookie {

  /** Internal representation. Only [[Cookie.of]] and the wire parsers build it. */
  private[http] final case class Data(
    name: String,
    value: String,
    domain: Option[String] = None,
    path: Option[String] = None,
    expires: Option[Instant] = None,
    maxAge: Option[Long] = None,
    secure: Boolean = false,
    httpOnly: Boolean = false,
    sameSite: Option[SameSite] = None
  )

  given CanEqual[Cookie, Cookie] = CanEqual.derived

  extension (cookie: Cookie) {

    /** Cookie name (case-sensitive). */
    def name: String = cookie.name

    /** Cookie value. */
    def value: String = cookie.value

    /** Optional domain attribute (RFC 6265 Section 5.2.3). */
    def domain: Option[String] = cookie.domain

    /** Optional path attribute (RFC 6265 Section 5.2.4). */
    def path: Option[String] = cookie.path

    /** Optional expiration time (RFC 6265 Section 5.2.1). */
    def expires: Option[Instant] = cookie.expires

    /** Optional max-age in seconds (RFC 6265 Section 5.2.2). */
    def maxAge: Option[Long] = cookie.maxAge

    /** Secure flag - cookie only sent over HTTPS. */
    def secure: Boolean = cookie.secure

    /** HttpOnly flag - cookie not accessible via JavaScript. */
    def httpOnly: Boolean = cookie.httpOnly

    /** SameSite attribute for CSRF protection. */
    def sameSite: Option[SameSite] = cookie.sameSite

    /** Replaces the name after validating it as an RFC 6265 token. */
    def withName(name: String): Eru[InvalidCookie, Cookie] =
      if isValidCookieName(name) then Eru.succeed(cookie.copy(name = name))
      else Eru.fail(InvalidCookie(name, "Invalid cookie name"))

    /** Replaces the value after validating it as an RFC 6265 cookie-value. */
    def withValue(value: String): Eru[InvalidCookie, Cookie] =
      if isValidCookieValue(value) then Eru.succeed(cookie.copy(value = value))
      else Eru.fail(InvalidCookie(value, "Invalid cookie value"))

    /** Replaces or clears the domain, normalizing a leading dot. */
    def withDomain(domain: Option[String]): Eru[InvalidCookie, Cookie] = {
      val normalized = domain.map(_.stripPrefix("."))
      if normalized.forall(isValidDomain) then Eru.succeed(cookie.copy(domain = normalized))
      else Eru.fail(InvalidCookie(domain.getOrElse(""), "Invalid cookie domain"))
    }

    /** Replaces the domain after validating it and normalizing a leading dot. */
    def withDomain(domain: String): Eru[InvalidCookie, Cookie] = withDomain(Some(domain))

    /** Replaces or clears the path after validating it as an RFC 6265 path-value. */
    def withPath(path: Option[String]): Eru[InvalidCookie, Cookie] =
      if path.forall(isValidPath) then Eru.succeed(cookie.copy(path = path))
      else Eru.fail(InvalidCookie(path.getOrElse(""), "Invalid cookie path"))

    /** Replaces the path after validating it as an RFC 6265 path-value. */
    def withPath(path: String): Eru[InvalidCookie, Cookie] = withPath(Some(path))

    /** Replaces or clears the expiration time. */
    def withExpires(expires: Option[Instant]): Cookie = cookie.copy(expires = expires)

    /** Replaces or clears the max-age in seconds. */
    def withMaxAge(maxAge: Option[Long]): Cookie = cookie.copy(maxAge = maxAge)

    /** Sets or clears the Secure flag. */
    def withSecure(secure: Boolean): Cookie = cookie.copy(secure = secure)

    /** Sets or clears the HttpOnly flag. */
    def withHttpOnly(httpOnly: Boolean): Cookie = cookie.copy(httpOnly = httpOnly)

    /** Replaces or clears the SameSite attribute. */
    def withSameSite(sameSite: Option[SameSite]): Cookie = cookie.copy(sameSite = sameSite)

    /** Converts this cookie to a Set-Cookie header value per RFC 6265 Section 4.1.
      *
      * Format: name=value; Domain=example.com; Path=/; Expires=...; Max-Age=...; Secure; HttpOnly;
      * SameSite=Lax
      */
    def toSetCookieHeader: String = {
      val parts = scala.collection.mutable.ArrayBuffer[String]()

      parts += s"$name=$value"

      domain.foreach(d => parts += s"Domain=$d")
      path.foreach(p => parts += s"Path=$p")
      expires.foreach { exp =>
        val formatted = DateTimeFormatter.RFC_1123_DATE_TIME
          .withZone(ZoneOffset.UTC)
          .format(exp)
        parts += s"Expires=$formatted"
      }
      maxAge.foreach(ma => parts += s"Max-Age=$ma")
      if secure then parts += "Secure"
      if httpOnly then parts += "HttpOnly"
      sameSite.foreach(ss => parts += s"SameSite=${ss.value}")

      parts.mkString("; ")
    }

    /** Converts this cookie to a Cookie header value per RFC 6265 Section 4.2.
      *
      * Format: name=value (only name and value, no attributes)
      */
    def toCookieHeader: String = s"$name=$value"

    /** Checks if this cookie has expired.
      *
      * @param now
      *   the current time to compare against (defaults to Instant.now())
      * @return
      *   true if the cookie has expired
      */
    def isExpired(now: Instant = Instant.now()): Boolean = {
      expires.exists(exp => now.isAfter(exp)) ||
      maxAge.exists(_ <= 0)
    }

    /** Checks if this cookie matches the given domain per RFC 6265 Section 5.1.3.
      *
      * Domain matching rules:
      *   - Cookie domain must be a suffix of the request domain
      *   - Request domain must domain-match the cookie domain
      *
      * @param requestDomain
      *   the domain to match against
      * @return
      *   true if the cookie matches the request domain
      */
    def domainMatches(requestDomain: String): Boolean = {
      domain match {
        case None => true
        case Some(cookieDomain) =>
          val reqDomain = requestDomain.toLowerCase
          val ckDomain = cookieDomain.toLowerCase.stripPrefix(".")

          reqDomain == ckDomain || reqDomain.endsWith(s".$ckDomain")
      }
    }

    /** Checks if this cookie matches the given path per RFC 6265 Section 5.1.4.
      *
      * Path matching rules:
      *   - Cookie path must be a prefix of the request path
      *   - Request path must path-match the cookie path (a prefix only matches at a `/` boundary:
      *     either the cookie path ends with `/` or the next request-path character is `/`)
      *
      * @param requestPath
      *   the path to match against
      * @return
      *   true if the cookie matches the request path
      */
    def pathMatches(requestPath: String): Boolean = {
      path match {
        case None => true
        case Some(cookiePath) =>
          if requestPath == cookiePath then true
          else if requestPath.startsWith(cookiePath) then
            cookiePath.endsWith("/") || requestPath.charAt(cookiePath.length) == '/'
          else false
      }
    }
  }

  /** Creates a cookie after validating every field.
    *
    * The name and value must satisfy the RFC 6265 grammar. The optional domain and path reject
    * control characters and the separators that would break the Set-Cookie grammar; a leading dot
    * on the domain is removed.
    *
    * @return
    *   the cookie, or an InvalidCookie naming the first invalid field
    */
  def of(
    name: String,
    value: String,
    domain: Option[String] = None,
    path: Option[String] = None,
    expires: Option[Instant] = None,
    maxAge: Option[Long] = None,
    secure: Boolean = false,
    httpOnly: Boolean = false,
    sameSite: Option[SameSite] = None
  ): Eru[InvalidCookie, Cookie] = {
    val normalizedDomain = domain.map(_.stripPrefix("."))

    if !isValidCookieName(name) then {
      Eru.fail(InvalidCookie(name, "Invalid cookie name"))
    } else if !isValidCookieValue(value) then {
      Eru.fail(InvalidCookie(value, "Invalid cookie value"))
    } else if !normalizedDomain.forall(isValidDomain) then {
      Eru.fail(InvalidCookie(domain.getOrElse(""), "Invalid cookie domain"))
    } else if !path.forall(isValidPath) then {
      Eru.fail(InvalidCookie(path.getOrElse(""), "Invalid cookie path"))
    } else {
      Eru.succeed(
        Data(
          name,
          value,
          normalizedDomain,
          path,
          expires,
          maxAge,
          secure,
          httpOnly,
          sameSite
        )
      )
    }
  }

  /** Builds a cookie without validation.
    *
    * Internal only: used for constants and tests. Untrusted input goes through [[of]] or the wire
    * parsers.
    */
  private[http] def unsafe(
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
    Data(name, value, domain.map(_.stripPrefix(".")), path, expires, maxAge, secure, httpOnly, sameSite)

  /** Parses a Set-Cookie header value per RFC 6265 Section 4.1.
    *
    * Format: name=value; attribute1=value1; attribute2; ...
    *
    * Per RFC 6265, malformed `Expires`/`Max-Age` values and unknown attributes are silently
    * ignored.
    *
    * @param setCookieHeader
    *   The Set-Cookie header value to parse
    * @return
    *   A parsed Cookie or an InvalidCookie error
    */
  def parseSetCookie(setCookieHeader: String): Eru[InvalidCookie, Cookie] = {
    val trimmed = setCookieHeader.trim
    if trimmed.isEmpty then {
      Eru.fail(InvalidCookie(setCookieHeader, "Set-Cookie header cannot be empty"))
    } else {
      val parts = trimmed.split(';').map(_.trim)
      if parts.isEmpty then {
        Eru.fail(InvalidCookie(setCookieHeader, "Invalid Set-Cookie format"))
      } else {
        val nameValue = parts(0)
        val eqIdx = nameValue.indexOf('=')
        if eqIdx < 0 then {
          Eru.fail(InvalidCookie(setCookieHeader, "Cookie must have name=value format"))
        } else {
          val name = nameValue.substring(0, eqIdx).trim
          val value = nameValue.substring(eqIdx + 1).trim

          val attributes = parts.tail.foldLeft(Map.empty[String, Option[String]]) { (acc, part) =>
            val attrEqIdx = part.indexOf('=')
            val (attrName, attrValue) =
              if attrEqIdx >= 0 then
                (part.substring(0, attrEqIdx).trim.toLowerCase, Some(part.substring(attrEqIdx + 1).trim))
              else (part.trim.toLowerCase, None)

            attrName match {
              case "domain" | "path" | "expires" | "max-age" | "samesite" | "secure" | "httponly" =>
                acc.updated(attrName, attrValue)
              case _ =>
                acc
            }
          }

          val domain = attributes.get("domain").flatten.map(_.stripPrefix("."))
          val path = attributes.get("path").flatten
          val expires = attributes
            .get("expires")
            .flatten
            .flatMap { exp =>
              try {
                Some(Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(exp)))
              } catch {
                case _ =>
                  None
              }
            }
          val maxAge = attributes
            .get("max-age")
            .flatten
            .flatMap { ma =>
              try {
                Some(ma.toLong)
              } catch {
                case _: NumberFormatException =>
                  None
              }
            }
          val secure = attributes.contains("secure")
          val httpOnly = attributes.contains("httponly")
          val sameSite = attributes.get("samesite").flatten.flatMap(SameSite.parseOption)

          of(name, value, domain, path, expires, maxAge, secure, httpOnly, sameSite)
        }
      }
    }
  }

  /** Parses a Cookie header value per RFC 6265 Section 4.2.
    *
    * Format: name1=value1; name2=value2; ...
    *
    * @param cookieHeader
    *   The Cookie header value to parse
    * @return
    *   A list of parsed Cookies or an InvalidCookie error
    */
  def parseCookie(cookieHeader: String): Eru[InvalidCookie, List[Cookie]] = {
    val trimmed = cookieHeader.trim
    if trimmed.isEmpty then {
      Eru.succeed(List.empty[Cookie])
    } else {
      val parts = trimmed.split(';').map(_.trim).toList
      Eru.foreach(parts) { part =>
        val eqIdx = part.indexOf('=')
        if eqIdx < 0 then {
          Eru.fail(InvalidCookie(part, "Cookie must have name=value format"))
        } else {
          val name = part.substring(0, eqIdx).trim
          val value = part.substring(eqIdx + 1).trim
          of(name, value)
        }
      }
    }
  }

  /** Validates cookie name per RFC 6265 Section 4.1.1.
    *
    * cookie-name = token (no control chars, separators, etc.), using the token production from RFC
    * 2616.
    */
  private def isValidCookieName(name: String): Boolean = {
    name.nonEmpty && name.forall(isCookieNameChar)
  }

  private def isCookieNameChar(c: Char): Boolean = {
    c match {
      case c if c <= 31 || c >= 127 => false
      case '(' | ')' | '<' | '>' | '@' | ',' | ';' | ':' | '\\' | '"' | '/' | '[' | ']' | '?' | '=' | '{' | '}' | ' ' |
          '\t' =>
        false
      case _ => true
    }
  }

  /** Validates cookie value per RFC 6265 Section 4.1.1.
    *
    * cookie-value = *cookie-octet / ( DQUOTE *cookie-octet DQUOTE ) cookie-octet = %x21 / %x23-2B /
    * %x2D-3A / %x3C-5B / %x5D-7E
    *
    * An empty value is allowed. A value wrapped in DQUOTEs is validated on its inner content.
    */
  private def isValidCookieValue(value: String): Boolean = {
    if value.isEmpty then {
      true
    } else if value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") then {
      val inner = value.substring(1, value.length - 1)
      inner.forall(isCookieOctet)
    } else {
      value.forall(isCookieOctet)
    }
  }

  private def isCookieOctet(c: Char): Boolean = {
    c match {
      case c if c == 0x21 => true
      case c if c >= 0x23 && c <= 0x2b => true
      case c if c >= 0x2d && c <= 0x3a => true
      case c if c >= 0x3c && c <= 0x5b => true
      case c if c >= 0x5d && c <= 0x7e => true
      case _ => false
    }
  }

  /** Validates a domain-value as a DNS name or an IP literal (RFC 6265 Section 4.1.1).
    *
    * The caller strips one leading dot first. Control characters, separators, empty labels, and
    * labels that start or end with a hyphen are rejected. A bracketed IPv6 literal is accepted by
    * syntax only; no DNS lookup is performed.
    */
  private def isValidDomain(domain: String): Boolean =
    isValidBracketedIpv6Literal(domain) || isValidDnsName(domain)

  private def isValidBracketedIpv6Literal(domain: String): Boolean = {
    if domain.length >= 3 && domain.startsWith("[") && domain.endsWith("]") then {
      val inner = domain.substring(1, domain.length - 1)
      inner.nonEmpty && inner.contains(':') && inner.forall(isIpv6LiteralChar)
    } else false
  }

  private def isIpv6LiteralChar(c: Char): Boolean = {
    (c >= '0' && c <= '9') ||
    (c >= 'a' && c <= 'f') ||
    (c >= 'A' && c <= 'F') ||
    c == ':' ||
    c == '.'
  }

  private def isValidDnsName(domain: String): Boolean = {
    domain.nonEmpty &&
    domain.length <= 253 &&
    !domain.startsWith(".") &&
    !domain.endsWith(".") &&
    domain.forall(isDomainChar) &&
    domain.split("\\.", -1).forall { label =>
      label.nonEmpty && !label.startsWith("-") && !label.endsWith("-")
    }
  }

  private def isDomainChar(c: Char): Boolean = {
    (c >= 'a' && c <= 'z') ||
    (c >= 'A' && c <= 'Z') ||
    (c >= '0' && c <= '9') ||
    c == '-' ||
    c == '.'
  }

  /** Validates a path-value per RFC 6265 Section 4.1.1.
    *
    * path-value = *av-octet, av-octet = %x20-3A / %x3C-7E. An empty value is allowed.
    */
  private def isValidPath(path: String): Boolean = {
    path.forall { c =>
      (c >= 0x20 && c <= 0x3a) || (c >= 0x3c && c <= 0x7e)
    }
  }

  /** Error for invalid cookies.
    *
    * @param value
    *   the invalid cookie value
    * @param reason
    *   the reason the cookie is invalid
    * @param rfc
    *   the RFC specification violated (defaults to RFC 6265)
    */
  final case class InvalidCookie(
    value: String,
    reason: String,
    rfc: String = "RFC 6265"
  ) {
    def message: String = s"Invalid cookie '$value': $reason ($rfc)"
  }
}

/** SameSite attribute for cookies as defined in RFC 6265bis.
  *
  * The SameSite attribute controls whether cookies are sent with cross-site requests, providing
  * protection against CSRF attacks.
  */
enum SameSite(val value: String) derives CanEqual {

  /** Strict mode: Cookie only sent with same-site requests.
    */
  case Strict extends SameSite("Strict")

  /** Lax mode: Cookie sent with same-site requests and top-level navigations.
    */
  case Lax extends SameSite("Lax")

  /** None mode: Cookie sent with all requests (requires Secure flag).
    */
  case None extends SameSite("None")
}

object SameSite {

  /** Parses a SameSite value from a string (case-insensitive).
    *
    * @param value
    *   the string to parse (accepts "Strict", "Lax", or "None")
    * @return
    *   the parsed SameSite value or an InvalidCookie error
    */
  def parse(value: String): Eru[Cookie.InvalidCookie, SameSite] = {
    value.toLowerCase match {
      case "strict" => Eru.succeed(Strict)
      case "lax" => Eru.succeed(Lax)
      case "none" => Eru.succeed(None)
      case _ => Eru.fail(Cookie.InvalidCookie(value, "Invalid SameSite value (must be Strict, Lax, or None)"))
    }
  }

  /** Pure parsing that returns Option instead of Eru.
    *
    * Used internally for cookie attribute parsing where invalid values are silently ignored per RFC
    * 6265.
    */
  private[http] def parseOption(value: String): Option[SameSite] = {
    value.toLowerCase match {
      case "strict" => Some(Strict)
      case "lax" => Some(Lax)
      case "none" => Some(None)
      case _ => scala.None
    }
  }
}
