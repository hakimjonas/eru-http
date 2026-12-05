package net.ghoula.eru.http

import java.security.MessageDigest

import net.ghoula.eru.*

/** HTTP ETag (Entity Tag) as defined in RFC 9110 Section 8.8.3.
  *
  * ETags are validators that enable efficient caching and conditional requests. They can be either
  * strong (exact match required) or weak (semantic equivalence). Values are validated by
  * [[ETag.of]] and by the wire parsers; a strong or weak tag cannot be built from an unvalidated
  * value.
  *
  * @see
  *   [[https://www.rfc-editor.org/rfc/rfc9110.html#section-8.8.3 RFC 9110 Section 8.8.3 - ETag]]
  */
opaque type ETag = ETag.Data

object ETag {

  /** Internal representation. Only [[ETag.of]], the wire parsers, and [[ETag.fromBytes]] build it.
    */
  private[http] final case class Data(value: String, weak: Boolean)

  given CanEqual[ETag, ETag] = CanEqual.derived

  extension (etag: ETag) {

    /** The ETag value (without quotes or W/ prefix). */
    def value: String = etag.value

    /** True if this is a weak ETag, false for strong. */
    def weak: Boolean = etag.weak

    /** Serializes this ETag to its header value format.
      *
      * Strong ETags are quoted: "abc123" Weak ETags have W/ prefix: W/"abc123"
      *
      * @return
      *   the ETag header value
      */
    def headerValue: String = {
      if weak then s"""W/"$value""""
      else s""""$value""""
    }

    /** Checks if this ETag matches another ETag.
      *
      * Per RFC 9110:
      *   - Strong ETags match only if both are strong and have identical values
      *   - Weak ETags match if both have identical values (regardless of strength)
      *
      * @param other
      *   the ETag to compare against
      * @param strongComparison
      *   if true, use strong comparison semantics
      * @return
      *   true if the ETags match
      */
    def matches(other: ETag, strongComparison: Boolean = false): Boolean = {
      if strongComparison then {
        !etag.weak && !other.weak && etag.value == other.value
      } else {
        etag.value == other.value
      }
    }

    /** Checks if this ETag matches any ETag in a list.
      *
      * @param others
      *   the list of ETags to check against
      * @param strongComparison
      *   if true, use strong comparison semantics
      * @return
      *   true if this ETag matches any in the list
      */
    def matchesAny(others: List[ETag], strongComparison: Boolean = false): Boolean = {
      others.exists(etag.matches(_, strongComparison))
    }
  }

  /** Creates an ETag after validating the opaque-tag.
    *
    * The value must consist of RFC 9110 etagc characters: no DQUOTE, no control characters, no
    * space, and no `W/` prefix. An empty value is rejected.
    *
    * @param value
    *   the opaque-tag (without quotes or W/ prefix)
    * @param weak
    *   true for a weak ETag, false for a strong ETag
    * @return
    *   the ETag, or a ParseError
    */
  def of(value: String, weak: Boolean = false): Eru[ParseError, ETag] = {
    if isValidETagValue(value) then Eru.succeed(Data(value, weak))
    else Eru.fail(ParseError(value, "ETag value contains invalid characters"))
  }

  /** Builds an ETag without validation.
    *
    * Internal only: used by the hash-based constructors.
    */
  private[http] def unsafe(value: String, weak: Boolean): ETag = Data(value, weak)

  /** Parses an ETag from a header value.
    *
    * Accepts formats:
    *   - Strong: "abc123"
    *   - Weak: W/"abc123"
    *
    * @param value
    *   the ETag header value
    * @return
    *   the parsed ETag or a ParseError
    */
  def parse(value: String): Eru[ParseError, ETag] = {
    val trimmed = value.trim

    if trimmed.isEmpty then {
      Eru.fail(ParseError(value, "ETag cannot be empty"))
    } else {
      val (weak, rest) = if trimmed.startsWith("W/") || trimmed.startsWith("w/") then {
        (true, trimmed.substring(2).trim)
      } else {
        (false, trimmed)
      }

      if rest.startsWith("\"") && rest.endsWith("\"") && rest.length >= 2 then {
        val etagValue = rest.substring(1, rest.length - 1)
        of(etagValue, weak).mapError(_ => ParseError(value, "ETag value contains invalid characters"))
      } else {
        Eru.fail(ParseError(value, "ETag must be quoted"))
      }
    }
  }

  /** Parses multiple ETags from a header value (e.g., If-None-Match).
    *
    * Handles comma-separated list of ETags and the special "*" value. The special "*" value maps to
    * an empty list, which represents "match all". Parsing fails fast on the first malformed ETag.
    *
    * @param value
    *   the header value containing multiple ETags
    * @return
    *   the list of parsed ETags or a ParseError
    */
  def parseMultiple(value: String): Eru[ParseError, List[ETag]] = {
    val trimmed = value.trim

    if trimmed == "*" then {
      Eru.succeed(List.empty)
    } else {
      val parts = splitETags(trimmed)
      if parts.isEmpty then {
        Eru.succeed(List.empty)
      } else {
        val parsed = parts.map(parse)
        Eru.foreach(parsed)(identity)
      }
    }
  }

  /** Generates a strong ETag from body content using SHA-256 hash.
    *
    * This provides a cryptographically strong validator for the content. The ETag is generated by:
    *   1. Converting the body to bytes
    *   1. Computing SHA-256 hash of the bytes
    *   1. Encoding the hash as hex string
    *
    * An empty body gets a consistent ETag. Streams are consumed to read their content.
    *
    * @param body
    *   the body to generate an ETag for
    * @return
    *   an Eru effect producing the generated ETag or an error
    */
  def fromContent(body: Body): Eru[HttpError, ETag] = {
    body match {
      case Body.Empty =>
        Eru.succeed(unsafe("0", weak = false))

      case Body.Text(value, _, charset) =>
        val bytes = Bytes.fromString(value, charset)
        Eru.succeed(fromBytes(bytes))

      case Body.Binary(bytes, _) =>
        Eru.succeed(fromBytes(bytes))

      case stream: Body.Stream =>
        stream.toBytes
          .map(fromBytes)
          .mapError(_ => HttpError.BodyEncodeError(EncodeError("Failed to generate ETag from stream")))
    }
  }

  /** Generates a strong ETag from bytes using SHA-256 hash.
    *
    * Hashes the underlying byte array directly (zero-copy).
    *
    * @param bytes
    *   the bytes to hash
    * @return
    *   a strong ETag with hex-encoded SHA-256 hash
    */
  def fromBytes(bytes: Bytes): ETag = {
    val digest = MessageDigest.getInstance("SHA-256")
    val hash = digest.digest(bytes.unsafeArray)
    val hexHash = hash.map("%02x".format(_)).mkString
    unsafe(hexHash, weak = false)
  }

  /** Generates a weak ETag from body content.
    *
    * Uses the same hashing approach as fromContent but produces a weak ETag.
    *
    * @param body
    *   the body to generate an ETag for
    * @return
    *   an Eru effect producing the generated weak ETag or an error
    */
  def fromContentWeak(body: Body): Eru[HttpError, ETag] = {
    fromContent(body).map(etag => unsafe(etag.value, weak = true))
  }

  /** Validates an ETag value against the RFC 9110 etagc grammar.
    *
    * etagc = %x21 / %x23-7E / obs-text. DQUOTE, space, control characters, and a `W/` prefix are
    * rejected. An empty value is rejected.
    *
    * @param s
    *   the value to validate
    * @return
    *   true if the value is valid for use in an ETag
    */
  private def isValidETagValue(s: String): Boolean = {
    s.nonEmpty &&
    !s.startsWith("W/") &&
    !s.startsWith("w/") &&
    s.forall { c =>
      (c >= 0x21 && c <= 0x7e && c != '"') ||
      c >= 0x80
    }
  }

  /** Splits a comma-separated list of ETags, respecting quoted strings.
    *
    * @param value
    *   the string containing multiple ETags
    * @return
    *   the list of individual ETag strings
    */
  private def splitETags(value: String): List[String] = {
    val result = scala.collection.mutable.ListBuffer[String]()
    val current = new StringBuilder
    var inQuotes = false
    var i = 0

    while i < value.length do {
      val c = value.charAt(i)
      c match {
        case '"' =>
          inQuotes = !inQuotes
          current.append(c)
        case ',' if !inQuotes =>
          val part = current.toString.trim
          if part.nonEmpty then result += part
          current.clear()
        case _ =>
          current.append(c)
      }
      i += 1
    }

    val part = current.toString.trim
    if part.nonEmpty then result += part

    result.toList
  }
}
