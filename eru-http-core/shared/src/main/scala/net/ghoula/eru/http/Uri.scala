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

  /** Creates a URI from components.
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
    * including the same messages and RFC tags. The validation scope matches [[parse]]: scheme,
    * authority, IPv6 literal brackets, port range, and path/query/fragment extraction, with no
    * additional character or percent-encoding checks.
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
          schemeOpt = Some(potentialScheme.toLowerCase)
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

      authorityResult.map { case (authorityOpt, afterAuthority) =>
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

        Components(schemeOpt, authorityOpt, path, queryOpt, fragmentOpt)
      }
    }
  }

  /** Parses a URI string per RFC 3986.
    *
    * URI = scheme ":" hier-part [ "?" query ] [ "#" fragment ] hier-part = "//" authority
    * path-abempty / path-absolute / path-rootless / path-empty
    *
    * Delegates to [[parseEither]] through `Eru.fromEither`, so both entry points share one parser
    * and the same validation scope, values, and errors.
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

      if hostPortStr.startsWith("[") then {
        val closeIdx = hostPortStr.indexOf(']')
        if closeIdx < 0 then {
          Left(InvalidUri(originalUri, "Unclosed IPv6 literal bracket"))
        } else {
          val host = hostPortStr.substring(0, closeIdx + 1)
          if !IpLiteral.isBracketedIpv6(host) then {
            Left(InvalidUri(originalUri, s"Invalid IPv6 literal: $host"))
          } else {
            val tail = hostPortStr.substring(closeIdx + 1)
            val portResult: Either[InvalidUri, Option[Port]] =
              if tail.isEmpty then Right(None)
              else if tail.startsWith(":") then parsePort(tail.substring(1), originalUri).map(Some(_))
              else Left(InvalidUri(originalUri, s"Unexpected characters after IPv6 literal: $tail"))

            portResult.map(portOpt => Authority(userInfoOpt, host, portOpt))
          }
        }
      } else {
        val colonIdx = hostPortStr.lastIndexOf(':')
        val hostPortResult: Either[InvalidUri, (String, Option[Port])] = if colonIdx >= 0 then {
          val hostPart = hostPortStr.substring(0, colonIdx)
          val portStr = hostPortStr.substring(colonIdx + 1)

          if hostPart.contains(':') then {
            Left(InvalidUri(originalUri, "IPv6 literals must be bracketed"))
          } else {
            parsePort(portStr, originalUri).map(port => (hostPart, Some(port)))
          }
        } else {
          Right((hostPortStr, None))
        }

        hostPortResult.flatMap { case (host, portOpt) =>
          if host.isEmpty then {
            Left(InvalidUri(originalUri, "Host cannot be empty"))
          } else {
            Right(Authority(userInfoOpt, host, portOpt))
          }
        }
      }
    }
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

  /** Creates an HTTP URI.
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

  /** Creates an HTTPS URI.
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

    /** Adds or replaces the path with validation.
      */
    def withPath(newPath: String): Eru[InvalidUri, Uri] = {
      if newPath.isEmpty then {
        Eru.fail(InvalidUri(newPath, "Path cannot be empty"))
      } else {
        val normalizedPath = if newPath.startsWith("/") then newPath else "/" + newPath
        Eru.succeed(uri.copy(path = normalizedPath))
      }
    }

    /** Adds a path segment with validation. Segment should not contain '/' characters.
      */
    def /(segment: String): Eru[InvalidUri, Uri] = {
      if segment.isEmpty then {
        Eru.fail(InvalidUri(segment, "Path segment cannot be empty"))
      } else if segment.contains("/") then {
        Eru.fail(InvalidUri(segment, "Path segment cannot contain '/' - use withPath for full paths"))
      } else {
        val newPath = if path.endsWith("/") then path + segment else path + "/" + segment
        Eru.succeed(uri.copy(path = newPath))
      }
    }

    /** Sets the query string directly (use withQueryParam for validated parameters).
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
      * Validates that the scheme is non-empty and contains only scheme characters (letters, digits,
      * '+', '-', '.'), then lowercases it. This is weaker than the RFC 3986 scheme grammar, which
      * requires the first character to be a letter (Section 3.1).
      */
    def withScheme(newScheme: String): Eru[InvalidUri, Uri] = {
      if newScheme.isEmpty then {
        Eru.fail(InvalidUri(newScheme, "Scheme cannot be empty"))
      } else if !newScheme.forall(c => c.isLetterOrDigit || c == '+' || c == '-' || c == '.') then {
        Eru.fail(InvalidUri(newScheme, "Scheme contains invalid characters"))
      } else {
        Eru.succeed(uri.copy(scheme = Some(newScheme.toLowerCase)))
      }
    }

    /** Changes the host with validation.
      */
    def withHost(newHost: String): Eru[InvalidUri, Uri] = {
      if newHost.isEmpty then {
        Eru.fail(InvalidUri(newHost, "Host cannot be empty"))
      } else {
        val newAuthority = uri.authority match {
          case Some(auth) => auth.copy(host = newHost)
          case None => Authority(None, newHost, None)
        }
        Eru.succeed(uri.copy(authority = Some(newAuthority)))
      }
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
    * Unreserved characters (A-Z, a-z, 0-9, -, ., _, ~) are not encoded. All other characters are
    * percent-encoded byte-by-byte from their UTF-8 encoding; the underlying byte array is read
    * without copying (hoisted once rather than per nibble).
    */
  private def encode(s: String): String = {
    val result = new StringBuilder
    s.foreach { c =>
      if isUnreserved(c) then {
        result.append(c)
      } else {
        val arr = Bytes.fromString(c.toString, Charset.UTF8).unsafeArray
        var i = 0
        while i < arr.length do {
          result.append('%')
          result.append(toHex((arr(i) >> 4) & 0x0f))
          result.append(toHex(arr(i) & 0x0f))
          i += 1
        }
      }
    }
    result.toString
  }

  /** Checks if a character is unreserved per RFC 3986. unreserved = ALPHA / DIGIT / "-" / "." / "_"
    * / "~" — ALPHA and DIGIT are ASCII-only, so non-ASCII letters and digits are percent-encoded
    * from their UTF-8 encoding.
    */
  private def isUnreserved(c: Char): Boolean =
    (c.isLetterOrDigit && c < 0x80) || c == '-' || c == '.' || c == '_' || c == '~'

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
