package net.ghoula.eru.http

import net.ghoula.eru.*

/** HTTP URI as defined in RFC 3986.
  *
  * This is an opaque type ensuring only valid URIs can be constructed.
  */
opaque type Uri = Uri.Components

object Uri {

  /** Enables `==` under `-language:strictEquality`. */
  given CanEqual[Uri, Uri] = CanEqual.derived

  /** Internal representation of URI components.
    */
  final case class Components(
    scheme: Option[String],
    authority: Option[Authority],
    path: String,
    query: Option[String],
    fragment: Option[String]
  )

  /** Authority component of a URI (user@host:port).
    *
    * @param userInfo
    *   optional user information (e.g., username)
    * @param host
    *   the hostname or IP address
    * @param port
    *   optional port number
    */
  final case class Authority(
    userInfo: Option[String],
    host: String,
    port: Option[Port]
  ) {

    /** Returns the string representation of this authority component.
      *
      * @return
      *   the authority as a string (e.g., "user@example.com:8080")
      */
    def value: String = {
      val userPart = userInfo.fold("")(_ + "@")
      val portPart = port.fold("")(p => ":" + p.value)
      s"$userPart$host$portPart"
    }
  }

  /** Creates a URI from components without running parser validation.
    *
    * This constructor is relaxed: components are stored as given and may not reparse through
    * [[parse]]. Use [[parse]] or the validating builders when input validation is required.
    *
    * @param scheme
    *   optional URI scheme (e.g., "http", "https")
    * @param authority
    *   optional authority component
    * @param path
    *   the path component
    * @param query
    *   optional query string
    * @param fragment
    *   optional fragment identifier
    * @return
    *   a constructed URI
    */
  def apply(
    scheme: Option[String] = None,
    authority: Option[Authority] = None,
    path: String = "",
    query: Option[String] = None,
    fragment: Option[String] = None
  ): Uri = Components(scheme, authority, path, query, fragment)

  /** Parses a URI string into an `Either` synchronously without constructing or running an `Eru`.
    *
    * This is the pure validation entry point for URI strings. It runs the same parser and
    * validation scope as [[parse]] and returns the same [[Uri]] values and [[InvalidUri]] errors,
    * including the same messages and RFC tags. The validation scope covers the scheme, authority,
    * IPv6 literal brackets, port range, and the RFC 3986 character and percent-encoding rules for
    * the path, query, and fragment. Valid percent-escapes are accepted without decoding. Raw
    * control characters (0x00-0x1F, 0x7F) are the documented exception: they are accepted in the
    * path but rejected in the query and fragment.
    *
    * Parser validation failures become `Left`. Exceptions are not caught, so defects propagate.
    *
    * @param uri
    *   the URI string to parse
    * @return
    *   a parsed URI or an InvalidUri error
    */
  def parseEither(uri: String): Either[InvalidUri, Uri] = {
    if uri.isEmpty then {
      Left(InvalidUri(uri, "URI cannot be empty"))
    } else {
      val len = uri.length
      var pos = 0

      var schemeOpt: Option[String] = None
      val colonIdx = uri.indexOf(':')
      if colonIdx > 0 then {
        val potentialScheme = uri.substring(0, colonIdx)
        if isValidScheme(potentialScheme) then {
          schemeOpt = Some(potentialScheme.toLowerCase(java.util.Locale.ROOT))
          pos = colonIdx + 1
        }
      }

      val authorityResult: Either[InvalidUri, (Option[Authority], Int)] =
        if pos < len - 1 && uri.charAt(pos) == '/' && uri.charAt(pos + 1) == '/' then {
          val authorityStart = pos + 2
          var authorityEnd = authorityStart
          while authorityEnd < len && uri.charAt(authorityEnd) != '/' && uri.charAt(authorityEnd) != '?' && uri.charAt(
              authorityEnd
            ) != '#'
          do {
            authorityEnd += 1
          }
          val authorityStr = uri.substring(authorityStart, authorityEnd)
          parseAuthority(authorityStr, uri).map(auth => (Some(auth), authorityEnd))
        } else {
          Right((None, pos))
        }

      authorityResult.flatMap { case (authorityOpt, afterAuthority) =>
        var p = afterAuthority

        val pathStart = p
        while p < len && uri.charAt(p) != '?' && uri.charAt(p) != '#' do { p += 1 }
        val path = if p > pathStart then uri.substring(pathStart, p) else ""

        var queryOpt: Option[String] = None
        if p < len && uri.charAt(p) == '?' then {
          p += 1
          val queryStart = p
          while p < len && uri.charAt(p) != '#' do { p += 1 }
          queryOpt = Some(uri.substring(queryStart, p))
        }

        var fragmentOpt: Option[String] = None
        if p < len && uri.charAt(p) == '#' then {
          p += 1
          fragmentOpt = Some(uri.substring(p))
        }

        val validation: Either[InvalidUri, Unit] =
          validateComponent("path", path, uri, isPathChar, allowControlChars = true)
            .flatMap(_ =>
              queryOpt.fold[Either[InvalidUri, Unit]](Right(())) { query =>
                validateComponent("query", query, uri, isQueryOrFragmentChar, allowControlChars = false)
              }
            )
            .flatMap(_ =>
              fragmentOpt.fold[Either[InvalidUri, Unit]](Right(())) { fragment =>
                validateComponent("fragment", fragment, uri, isQueryOrFragmentChar, allowControlChars = false)
              }
            )

        validation.map(_ => Components(schemeOpt, authorityOpt, path, queryOpt, fragmentOpt))
      }
    }
  }

  /** Parses a URI string per RFC 3986.
    *
    * URI = scheme ":" hier-part [ "?" query ] [ "#" fragment ] hier-part = "//" authority
    * path-abempty / path-absolute / path-rootless / path-empty
    *
    * Delegates to [[parseEither]] through `Eru.fromEither`, so both entry points share one parser
    * and the same validation scope, values, and errors: scheme, authority, IPv6 literal brackets,
    * port range, and RFC 3986 character and percent-encoding validation for path, query, and
    * fragment, with raw control characters accepted in the path as the documented exception.
    *
    * @param uri
    *   the URI string to parse
    * @return
    *   a parsed URI or an InvalidUri error
    */
  def parse(uri: String): Eru[InvalidUri, Uri] = Eru.fromEither(parseEither(uri))

  /** Default port for a URI scheme, case-insensitive.
    *
    * Returns 80 for `http`, 443 for `https`, and `None` for every other or absent scheme. An
    * unknown scheme has no default port.
    */
  private[http] def defaultPort(scheme: Option[String]): Option[Int] =
    scheme.map(_.toLowerCase(java.util.Locale.ROOT)) match {
      case Some("http") => Some(80)
      case Some("https") => Some(443)
      case _ => None
    }

  /** Build an HTTP `Host` header or HTTP/2 `:authority` value from a scheme, host, and optional
    * port.
    *
    * The port is omitted when it is absent or equals [[defaultPort]] for the scheme (`http` 80,
    * `https` 443). Any other port is kept, including for an unknown or absent scheme. The host is
    * returned unchanged, so a bracketed IPv6 literal keeps its brackets.
    */
  private[http] def hostHeader(scheme: Option[String], host: String, port: Option[Int]): String =
    port match {
      case Some(p) if !defaultPort(scheme).contains(p) => s"$host:$p"
      case _ => host
    }

  /** Validates a scheme per RFC 3986. scheme = ALPHA *( ALPHA / DIGIT / "+" / "-" / "." )
    */
  private def isValidScheme(s: String): Boolean = {
    s.nonEmpty && s.charAt(0).isLetter && s.forall(c => c.isLetterOrDigit || c == '+' || c == '-' || c == '.')
  }

  /** Validates a bare host (no port and no userinfo) with the same rules as [[parseAuthority]]
    * applies to the host portion, returning it unchanged with IPv6 brackets preserved.
    *
    * The only character-class rule is that a colon must be inside a bracketed IPv6 literal.
    */
  private def validateHost(host: String, errorValue: String): Either[InvalidUri, String] = {
    if host.isEmpty then {
      Left(InvalidUri(errorValue, "Host cannot be empty"))
    } else if host.startsWith("[") then {
      val closeIdx = host.indexOf(']')
      if closeIdx < 0 then {
        Left(InvalidUri(errorValue, "Unclosed IPv6 literal bracket"))
      } else {
        val literal = host.substring(0, closeIdx + 1)
        if !IpLiteral.isBracketedIpv6(literal) then {
          Left(InvalidUri(errorValue, s"Invalid IPv6 literal: $literal"))
        } else {
          val tail = host.substring(closeIdx + 1)
          if tail.isEmpty then Right(literal)
          else Left(InvalidUri(errorValue, s"Unexpected characters after IPv6 literal: $tail"))
        }
      }
    } else if host.contains(':') then {
      Left(InvalidUri(errorValue, "IPv6 literals must be bracketed"))
    } else {
      Right(host)
    }
  }

  /** Parses authority component. authority = [ userinfo "@" ] host [ ":" port ]
    *
    * Returns Either for pure error handling shared by the pure parser.
    */
  private def parseAuthority(authority: String, originalUri: String): Either[InvalidUri, Authority] = {
    if authority.isEmpty then {
      Left(InvalidUri(originalUri, "Authority cannot be empty"))
    } else {
      val atIdx = authority.indexOf('@')
      val (userInfoOpt, hostPortStr) = if atIdx >= 0 then {
        (Some(authority.substring(0, atIdx)), authority.substring(atIdx + 1))
      } else {
        (None, authority)
      }

      val hostPortResult: Either[InvalidUri, (String, Option[Port])] = if hostPortStr.startsWith("[") then {
        val closeIdx = hostPortStr.indexOf(']')
        if closeIdx < 0 then {
          Left(InvalidUri(originalUri, "Unclosed IPv6 literal bracket"))
        } else {
          val host = hostPortStr.substring(0, closeIdx + 1)
          val tail = hostPortStr.substring(closeIdx + 1)
          validateHost(host, originalUri).flatMap { validHost =>
            if tail.isEmpty then Right((validHost, None))
            else if tail.startsWith(":") then {
              parsePort(tail.substring(1), originalUri).map(port => (validHost, Some(port)))
            } else {
              Left(InvalidUri(originalUri, s"Unexpected characters after IPv6 literal: $tail"))
            }
          }
        }
      } else {
        val colonIdx = hostPortStr.lastIndexOf(':')
        if colonIdx >= 0 then {
          val hostPart = hostPortStr.substring(0, colonIdx)
          val portStr = hostPortStr.substring(colonIdx + 1)
          if hostPart.contains(':') then {
            Left(InvalidUri(originalUri, "IPv6 literals must be bracketed"))
          } else {
            parsePort(portStr, originalUri).flatMap(port =>
              validateHost(hostPart, originalUri).map(host => (host, Some(port)))
            )
          }
        } else {
          validateHost(hostPortStr, originalUri).map(host => (host, None))
        }
      }

      hostPortResult.map { case (host, portOpt) =>
        Authority(userInfoOpt, host, portOpt)
      }
    }
  }

  private def isHexDigit(c: Char): Boolean =
    (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F') || (c >= 'a' && c <= 'f')

  private def isSubDelim(c: Char): Boolean = c match {
    case '!' | '$' | '&' | '\'' | '(' | ')' | '*' | '+' | ',' | ';' | '=' => true
    case _ => false
  }

  private def isPchar(c: Char): Boolean = isUnreserved(c) || isSubDelim(c) || c == ':' || c == '@'

  private def isPathChar(c: Char): Boolean = isPchar(c) || c == '/'

  private def isQueryOrFragmentChar(c: Char): Boolean = isPchar(c) || c == '/' || c == '?'

  private def isControlChar(c: Char): Boolean = c < 0x20 || c == 0x7f

  /** Validates one URI component's characters and percent-encoding per RFC 3986.
    *
    * Every `%` must be followed by two ASCII hexadecimal digits; percent-escapes are accepted
    * without decoding. Characters must satisfy `isAllowed`, except raw control characters when
    * `allowControlChars` is set (the documented path exception).
    */
  private def validateComponent(
    component: String,
    value: String,
    originalUri: String,
    isAllowed: Char => Boolean,
    allowControlChars: Boolean
  ): Either[InvalidUri, Unit] = {
    var i = 0
    var error: Option[InvalidUri] = None
    while i < value.length && error.isEmpty do {
      val c = value.charAt(i)
      if c == '%' then {
        if i + 2 >= value.length || !isHexDigit(value.charAt(i + 1)) || !isHexDigit(value.charAt(i + 2)) then {
          val escape = value.substring(i, math.min(i + 3, value.length))
          error = Some(InvalidUri(originalUri, s"Invalid percent-encoding in $component: $escape"))
        } else {
          i += 3
        }
      } else {
        val cp = value.codePointAt(i)
        if cp < 0x80 && (isAllowed(cp.toChar) || (allowControlChars && isControlChar(cp.toChar))) then {
          i += 1
        } else {
          error = Some(InvalidUri(originalUri, f"Invalid character in $component: U+$cp%04X"))
        }
      }
    }
    error.toLeft(())
  }

  /** Parses a port number with the RFC 3986 1–65535 rule. */
  private def parsePort(portStr: String, originalUri: String): Either[InvalidUri, Port] = {
    portStr.toIntOption match {
      case Some(portNum) if portNum >= 1 && portNum <= 65535 =>
        Right(Port.unsafeFromInt(portNum))
      case Some(_) =>
        Left(InvalidUri(originalUri, s"Invalid port: $portStr (must be 1-65535)"))
      case None =>
        Left(InvalidUri(originalUri, s"Invalid port: $portStr (not a number)"))
    }
  }

  /** Creates an HTTP URI without running parser validation.
    *
    * This constructor is relaxed: components are stored as given and may not reparse through
    * [[parse]].
    *
    * @param host
    *   the hostname
    * @param port
    *   optional port (defaults to 80)
    * @param path
    *   the path (defaults to "/")
    * @return
    *   an HTTP URI
    */
  def http(host: String, port: Option[Port] = None, path: String = "/"): Uri =
    Components(
      scheme = Some("http"),
      authority = Some(Authority(None, host, port.orElse(Some(Port.HTTP)))),
      path = path,
      query = None,
      fragment = None
    )

  /** Creates an HTTPS URI without running parser validation.
    *
    * This constructor is relaxed: components are stored as given and may not reparse through
    * [[parse]].
    *
    * @param host
    *   the hostname
    * @param port
    *   optional port (defaults to 443)
    * @param path
    *   the path (defaults to "/")
    * @return
    *   an HTTPS URI
    */
  def https(host: String, port: Option[Port] = None, path: String = "/"): Uri =
    Components(
      scheme = Some("https"),
      authority = Some(Authority(None, host, port.orElse(Some(Port.HTTPS)))),
      path = path,
      query = None,
      fragment = None
    )

  extension (uri: Uri) {
    def scheme: Option[String] = uri.scheme
    def authority: Option[Authority] = uri.authority
    def host: Option[String] = uri.authority.map(_.host)
    def port: Option[Port] = uri.authority.flatMap(_.port)
    def path: String = uri.path
    def query: Option[String] = uri.query
    def fragment: Option[String] = uri.fragment

    /** Resolves a relative URI reference against this URI per RFC 3986 Section 5.2.
      *
      * Absolute references are returned as-is (modulo dot-segment removal). Relative references
      * inherit the base scheme, authority, and path as prescribed. Per Section 5.2, an empty
      * reference resolves to the base without its fragment.
      *
      * @param relative
      *   the URI reference to resolve
      * @return
      *   the resolved URI or an InvalidUri error when the reference does not parse
      */
    def resolve(relative: String): Eru[InvalidUri, Uri] =
      if relative.isEmpty then {
        Eru.succeed(Components(uri.scheme, uri.authority, uri.path, uri.query, None))
      } else {
        Uri.parse(relative).map { r =>
          r.scheme match {
            case Some(_) =>
              Components(r.scheme, r.authority, removeDotSegments(r.path), r.query, r.fragment)
            case None =>
              r.authority match {
                case Some(_) =>
                  Components(uri.scheme, r.authority, removeDotSegments(r.path), r.query, r.fragment)
                case None =>
                  if r.path.isEmpty then {
                    Components(uri.scheme, uri.authority, uri.path, r.query.orElse(uri.query), r.fragment)
                  } else {
                    val mergedPath =
                      if r.path.startsWith("/") then r.path
                      else mergePaths(uri, r.path)
                    Components(uri.scheme, uri.authority, removeDotSegments(mergedPath), r.query, r.fragment)
                  }
              }
          }
        }
      }

    /** The string representation of this URI.
      *
      * Default ports (80 for http, 443 for https) are omitted.
      */
    def value: String = {
      val schemePart = scheme.fold("")(_ + "://")
      val authorityPart = authority.fold("") { auth =>
        val shouldOmitPort = (scheme, auth.port) match {
          case (Some("http"), Some(port)) if port.value == 80 => true
          case (Some("https"), Some(port)) if port.value == 443 => true
          case _ => false
        }

        if shouldOmitPort then {
          val userPart = auth.userInfo.fold("")(_ + "@")
          s"$userPart${auth.host}"
        } else {
          auth.value
        }
      }
      val queryPart = query.fold("")("?" + _)
      val fragmentPart = fragment.fold("")("#" + _)
      s"$schemePart$authorityPart$path$queryPart$fragmentPart"
    }

    /** Adds or replaces the path with validation, normalizing a missing leading `/`.
      *
      * The normalized path is validated with the same RFC 3986 character and percent-encoding rules
      * as [[Uri.parse]], including the path control-character exception.
      */
    def withPath(newPath: String): Eru[InvalidUri, Uri] = {
      if newPath.isEmpty then {
        Eru.fail(InvalidUri(newPath, "Path cannot be empty"))
      } else {
        val normalizedPath = if newPath.startsWith("/") then newPath else "/" + newPath
        validateComponent("path", normalizedPath, newPath, isPathChar, allowControlChars = true) match {
          case Left(error) => Eru.fail(error)
          case Right(_) => Eru.succeed(uri.copy(path = normalizedPath))
        }
      }
    }

    /** Adds a path segment with validation.
      *
      * The segment must be non-empty, must not contain `/`, and must satisfy the same RFC 3986 path
      * character and percent-encoding rules as [[Uri.parse]], including the path control-character
      * exception.
      */
    def /(segment: String): Eru[InvalidUri, Uri] = {
      if segment.isEmpty then {
        Eru.fail(InvalidUri(segment, "Path segment cannot be empty"))
      } else if segment.contains("/") then {
        Eru.fail(InvalidUri(segment, "Path segment cannot contain '/' - use withPath for full paths"))
      } else {
        validateComponent("path segment", segment, segment, isPathChar, allowControlChars = true) match {
          case Left(error) => Eru.fail(error)
          case Right(_) =>
            val newPath = if path.endsWith("/") then path + segment else path + "/" + segment
            Eru.succeed(uri.copy(path = newPath))
        }
      }
    }

    /** Sets the query string directly without validation.
      *
      * This is the relaxed raw escape hatch: it accepts any string, so raw spaces, non-ASCII
      * characters, and malformed percent-encoding written here may not reparse through
      * [[Uri.parse]]. Use [[withQueryParam]] to add percent-encoded parameters.
      */
    def withQuery(newQuery: String): Uri =
      uri.copy(query = Some(newQuery))

    /** Adds a query parameter with validation. Keys and values are URL-encoded automatically.
      */
    def withQueryParam(key: String, value: String): Eru[InvalidUri, Uri] = {
      if key.isEmpty then {
        Eru.fail(InvalidUri(key, "Query parameter key cannot be empty"))
      } else {
        val encoded = s"${encode(key)}=${encode(value)}"
        val newQuery = uri.query match {
          case Some(existing) => s"$existing&$encoded"
          case None => encoded
        }
        Eru.succeed(uri.copy(query = Some(newQuery)))
      }
    }

    /** Changes the scheme.
      *
      * Validates the scheme with the same RFC 3986 grammar as [[Uri.parse]]:
      * `ALPHA *( ALPHA / DIGIT / "+" / "-" / "." )`, then lowercases it.
      */
    def withScheme(newScheme: String): Eru[InvalidUri, Uri] = {
      if newScheme.isEmpty then {
        Eru.fail(InvalidUri(newScheme, "Scheme cannot be empty"))
      } else if !newScheme.forall(c => c.isLetterOrDigit || c == '+' || c == '-' || c == '.') then {
        Eru.fail(InvalidUri(newScheme, "Scheme contains invalid characters"))
      } else if !isValidScheme(newScheme) then {
        Eru.fail(InvalidUri(newScheme, "Scheme must start with a letter"))
      } else {
        Eru.succeed(uri.copy(scheme = Some(newScheme.toLowerCase(java.util.Locale.ROOT))))
      }
    }

    /** Changes the host with validation.
      *
      * Uses the same host rules as [[Uri.parse]]: rejects empty hosts, unbracketed colons, invalid
      * bracketed IPv6 literals, and trailing characters after an IPv6 literal bracket.
      */
    def withHost(newHost: String): Eru[InvalidUri, Uri] =
      validateHost(newHost, newHost) match {
        case Left(error) => Eru.fail(error)
        case Right(validHost) =>
          val newAuthority = uri.authority match {
            case Some(auth) => auth.copy(host = validHost)
            case None => Authority(None, validHost, None)
          }
          Eru.succeed(uri.copy(authority = Some(newAuthority)))
      }

    /** Changes the port.
      */
    def withPort(newPort: Port): Uri = {
      val newAuthority = uri.authority match {
        case Some(auth) => auth.copy(port = Some(newPort))
        case None => Authority(None, "localhost", Some(newPort))
      }
      uri.copy(authority = Some(newAuthority))
    }

    /** Checks if this is an absolute URI.
      */
    def isAbsolute: Boolean = scheme.isDefined

    /** Checks if this is a relative URI.
      */
    def isRelative: Boolean = scheme.isEmpty

  }

  /** URL encodes a string per RFC 3986.
    *
    * Unreserved characters (A-Z, a-z, 0-9, -, ., _, ~) are not encoded. All other code points are
    * percent-encoded byte-by-byte from their UTF-8 encoding; a surrogate pair is encoded as one
    * UTF-8 sequence. The underlying byte array is read without copying (hoisted once rather than
    * per nibble).
    */
  private def encode(s: String): String = {
    val result = new StringBuilder
    var i = 0
    while i < s.length do {
      val cp = s.codePointAt(i)
      if cp < 0x80 && isUnreserved(cp.toChar) then {
        result.append(cp.toChar)
      } else {
        val arr = Bytes.fromString(new String(Character.toChars(cp)), Charset.UTF8).unsafeArray
        var j = 0
        while j < arr.length do {
          result.append('%')
          result.append(toHex((arr(j) >> 4) & 0x0f))
          result.append(toHex(arr(j) & 0x0f))
          j += 1
        }
      }
      i += Character.charCount(cp)
    }
    result.toString
  }

  /** Checks if a character is unreserved per RFC 3986. unreserved = ALPHA / DIGIT / "-" / "." / "_"
    * / "~"; ALPHA and DIGIT are ASCII-only, so non-ASCII letters and digits are percent-encoded
    * from their UTF-8 encoding.
    */
  private def isUnreserved(c: Char): Boolean =
    (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
      c == '-' || c == '.' || c == '_' || c == '~'

  /** Converts a nibble (0-15) to hex character.
    */
  private def toHex(n: Int): Char = {
    if n < 10 then ('0' + n).toChar
    else ('A' + (n - 10)).toChar
  }

  /** RFC 3986 Section 5.3: merge the base path with a relative path. */
  private def mergePaths(base: Uri, relativePath: String): String = {
    if base.authority.isDefined && base.path.isEmpty then "/" + relativePath
    else {
      val lastSlash = base.path.lastIndexOf('/')
      if lastSlash < 0 then relativePath
      else base.path.substring(0, lastSlash + 1) + relativePath
    }
  }

  /** RFC 3986 Section 5.2.4: remove dot segments from a path. */
  private def removeDotSegments(path: String): String = {
    val input = new StringBuilder(path)
    val output = new StringBuilder

    while input.nonEmpty do {
      val s = input.toString
      if s.startsWith("../") then input.delete(0, 3)
      else if s.startsWith("./") then input.delete(0, 2)
      else if s.startsWith("/./") then input.replace(0, 3, "/")
      else if s == "/." then input.replace(0, 2, "/")
      else if s.startsWith("/../") then {
        input.replace(0, 4, "/")
        removeLastSegment(output)
      } else if s == "/.." then {
        input.replace(0, 3, "/")
        removeLastSegment(output)
      } else if s == "." || s == ".." then input.clear()
      else {
        val slash = s.indexOf('/', 1)
        if slash < 0 then {
          output.append(s)
          input.clear()
        } else {
          output.append(s.substring(0, slash))
          input.delete(0, slash)
        }
      }
    }

    output.toString
  }

  private def removeLastSegment(output: StringBuilder): Unit = {
    val slash = output.lastIndexOf("/")
    if slash >= 0 then output.setLength(slash)
    else output.clear()
  }

  /** Error for invalid URIs.
    */
  final case class InvalidUri(
    value: String,
    reason: String,
    rfc: String = "RFC 3986"
  ) {
    def message: String = s"Invalid URI '$value': $reason ($rfc)"
  }
}
