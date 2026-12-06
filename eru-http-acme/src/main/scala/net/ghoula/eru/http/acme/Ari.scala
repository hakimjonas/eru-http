package net.ghoula.eru.http.acme

import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import scala.util.Try

/** ACME Renewal Information (ARI, RFC 9773) protocol primitives.
  *
  * The certificate ID is the base64url-encoded Authority Key Identifier followed by a dot and the
  * base64url-encoded DER serial number. The DER reader below only implements the small subset
  * needed for the AuthorityKeyIdentifier extension.
  */
private[acme] object Ari {

  final case class Window(start: Instant, end: Instant) derives CanEqual
  final case class Info(window: Window, retryAfter: Duration, explanationUrl: Option[String]) derives CanEqual

  private val AuthorityKeyIdentifierOid = "2.5.29.35"
  private val DefaultRetryAfter = Duration.ofHours(6)
  private val MinRetryAfter = Duration.ofSeconds(60)
  private val MaxRetryAfter = Duration.ofHours(24)

  /** RFC 9773 certificate ID: base64url(AKI keyIdentifier) "." base64url(serial DER). */
  def certId(cert: X509Certificate): Option[String] =
    Option(cert.getExtensionValue(AuthorityKeyIdentifierOid))
      .flatMap(parseAuthorityKeyIdentifier)
      .map(keyId => Jose.b64u(keyId) + "." + Jose.b64u(cert.getSerialNumber.toByteArray))

  private def parseAuthorityKeyIdentifier(extensionValue: Array[Byte]): Option[Array[Byte]] =
    for {
      outer <- Der.read(extensionValue, 0)
      _ <- Option.when(outer.tag == 0x04)(())
      sequence <- Der.read(extensionValue, outer.contentStart)
      _ <- Option.when(sequence.tag == 0x30 && sequence.contentEnd == outer.contentEnd)(())
      keyId <- Der.find(extensionValue, sequence.contentStart, sequence.contentEnd, 0x80)
    } yield keyId

  /** Parses `suggestedWindow.start` and `.end`; an end at or before start is invalid. */
  def parseWindow(json: Json): Option[Window] =
    for {
      suggested <- json.field("suggestedWindow")
      startText <- suggested.stringField("start")
      endText <- suggested.stringField("end")
      start <- Try(Instant.parse(startText)).toOption
      end <- Try(Instant.parse(endText)).toOption
      if end.isAfter(start)
    } yield Window(start, end)

  /** Parses Retry-After as delay-seconds or an RFC 1123 HTTP-date, clamped to [60s, 24h].
    *
    * Absent or invalid values use the RFC 9773 Section 4.3.3 long-term-error default of 6 hours.
    */
  def parseRetryAfter(value: Option[String], now: Instant): Duration = {
    val parsed = value.flatMap { raw =>
      val trimmed = raw.trim
      trimmed.toLongOption
        .map(Duration.ofSeconds)
        .orElse(
          Try(Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(trimmed))).toOption
            .map(date => Duration.between(now, date))
        )
    }
    clamp(parsed.getOrElse(DefaultRetryAfter))
  }

  private def clamp(value: Duration): Duration =
    if value.compareTo(MinRetryAfter) < 0 then MinRetryAfter
    else if value.compareTo(MaxRetryAfter) > 0 then MaxRetryAfter
    else value

  /** Selects an instant in the window; `random` is clamped to [0, 1]. */
  def select(window: Window, random: Double): Instant = {
    if !window.start.isBefore(window.end) then window.start
    else {
      val clamped = if random.isNaN then 0.0 else math.max(0.0, math.min(1.0, random))
      val nanos = Duration.between(window.start, window.end).toNanos
      window.start.plusNanos(math.round(nanos.toDouble * clamped))
    }
  }

  /** Minimal DER reader for the AuthorityKeyIdentifier extension. */
  private object Der {
    final case class Tlv(tag: Int, contentStart: Int, contentEnd: Int)

    def read(bytes: Array[Byte], offset: Int): Option[Tlv] = {
      if offset < 0 || offset + 2 > bytes.length then None
      else {
        val tag = bytes(offset) & 0xff
        val first = bytes(offset + 1) & 0xff
        if (first & 0x80) == 0 then {
          val end = offset + 2 + first
          if end <= bytes.length then Some(Tlv(tag, offset + 2, end)) else None
        } else {
          val count = first & 0x7f
          if count == 0 || count > 4 || offset + 2 + count > bytes.length then None
          else {
            var length = 0L
            var i = 0
            while i < count do {
              length = (length << 8) | (bytes(offset + 2 + i) & 0xffL)
              i += 1
            }
            val start = offset + 2 + count
            val end = start + length
            if length >= 0 && end <= bytes.length then Some(Tlv(tag, start, end.toInt)) else None
          }
        }
      }
    }

    def find(bytes: Array[Byte], start: Int, end: Int, wantedTag: Int): Option[Array[Byte]] = {
      var offset = start
      var result: Option[Array[Byte]] = None
      var failed = false
      while result.isEmpty && !failed && offset < end do {
        read(bytes, offset) match {
          case Some(tlv) if tlv.contentEnd <= end =>
            if tlv.tag == wantedTag then {
              result = Some(java.util.Arrays.copyOfRange(bytes, tlv.contentStart, tlv.contentEnd))
            }
            offset = tlv.contentEnd
          case _ =>
            failed = true
        }
      }
      if failed then None else result
    }
  }
}
