package net.ghoula.eru.http.acme

import munit.FunSuite

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.cert.{CertificateFactory, X509Certificate}
import java.time.format.DateTimeFormatter
import java.time.{Duration, Instant, ZoneOffset}
import java.util.concurrent.TimeUnit

/** RFC 9773 ARI protocol tests. No network calls. */
class AriSpec extends FunSuite {

  private val now = Instant.parse("2026-01-01T00:00:00Z")

  private def fixtureCertificate: X509Certificate = {
    val in = Option(getClass.getResourceAsStream("/rfc9773-appendix-a.pem"))
      .getOrElse(fail("missing RFC 9773 Appendix A fixture"))
    val pem =
      try scala.io.Source.fromInputStream(in, "US-ASCII").mkString
      finally in.close()
    Pem.decodeChain(pem) match {
      case Right(leaf :: _) => leaf
      case Right(Nil) => fail("fixture chain is empty")
      case Left(error) => fail(s"cannot decode fixture: $error")
    }
  }

  /** A keytool self-signed certificate has no AuthorityKeyIdentifier extension. */
  private def selfSignedWithoutAki: X509Certificate = {
    val dir = Files.createTempDirectory("ari-no-aki")
    val keyStore = dir.resolve("test.p12")
    val generate = ProcessBuilder(
      "keytool",
      "-genkeypair",
      "-alias",
      "test",
      "-keyalg",
      "EC",
      "-keysize",
      "256",
      "-dname",
      "CN=ari-test",
      "-validity",
      "1",
      "-storetype",
      "PKCS12",
      "-keystore",
      keyStore.toString,
      "-storepass",
      "changeit",
      "-keypass",
      "changeit"
    ).redirectErrorStream(true).start()
    val generateOutput = generate.getInputStream.readAllBytes()
    assert(generate.waitFor(60, TimeUnit.SECONDS), "keytool did not finish")
    assertEquals(generate.exitValue(), 0, new String(generateOutput))

    val der = dir.resolve("test.der")
    val exportProcess = ProcessBuilder(
      "keytool",
      "-exportcert",
      "-alias",
      "test",
      "-keystore",
      keyStore.toString,
      "-storepass",
      "changeit",
      "-file",
      der.toString
    ).redirectErrorStream(true).start()
    val exportOutput = exportProcess.getInputStream.readAllBytes()
    assert(exportProcess.waitFor(60, TimeUnit.SECONDS), "keytool export did not finish")
    assertEquals(exportProcess.exitValue(), 0, new String(exportOutput))

    val factory = CertificateFactory.getInstance("X.509")
    val bytes = Files.readAllBytes(der)
    factory.generateCertificate(new ByteArrayInputStream(bytes)) match {
      case cert: X509Certificate => cert
      case other => fail(s"expected X509Certificate, got ${other.getClass.getName}")
    }
  }

  test("RFC 9773 Appendix A certificate has the expected certID") {
    val cert = fixtureCertificate
    assertEquals(Ari.certId(cert), Some("aYhba4dGQEHhs3uEe6CuLN4ByNQ.AIdlQyE"))
  }

  test("a keytool self-signed certificate without AKI has no certID") {
    assertEquals(Ari.certId(selfSignedWithoutAki), None)
  }

  test("parseWindow accepts a valid suggested window") {
    val json = Json
      .parse(
        """{"suggestedWindow":{"start":"2026-01-01T00:00:00Z","end":"2026-01-02T00:00:00Z"}}"""
      )
      .toOption
      .get

    assertEquals(
      Ari.parseWindow(json),
      Some(Ari.Window(Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-02T00:00:00Z")))
    )
  }

  test("parseWindow rejects an end at or before start") {
    val equal = Json
      .parse(
        """{"suggestedWindow":{"start":"2026-01-01T00:00:00Z","end":"2026-01-01T00:00:00Z"}}"""
      )
      .toOption
      .get
    val reversed = Json
      .parse(
        """{"suggestedWindow":{"start":"2026-01-02T00:00:00Z","end":"2026-01-01T00:00:00Z"}}"""
      )
      .toOption
      .get

    assertEquals(Ari.parseWindow(equal), None)
    assertEquals(Ari.parseWindow(reversed), None)
  }

  test("Retry-After delay-seconds is clamped to 60 seconds") {
    assertEquals(Ari.parseRetryAfter(Some("30"), now), Duration.ofSeconds(60))
  }

  test("Retry-After HTTP-date is honored") {
    val date = DateTimeFormatter.RFC_1123_DATE_TIME
      .withZone(ZoneOffset.UTC)
      .format(now.plusSeconds(120))
    assertEquals(Ari.parseRetryAfter(Some(date), now), Duration.ofSeconds(120))
  }

  test("Retry-After absent defaults to 6 hours") {
    assertEquals(Ari.parseRetryAfter(None, now), Duration.ofHours(6))
  }

  test("Retry-After two days is clamped to 24 hours") {
    assertEquals(Ari.parseRetryAfter(Some("172800"), now), Duration.ofHours(24))
  }

  test("Retry-After invalid defaults to 6 hours") {
    assertEquals(Ari.parseRetryAfter(Some("not-a-date"), now), Duration.ofHours(6))
  }

  test("select stays inside the window and clamps the random source") {
    val start = Instant.parse("2026-01-01T00:00:00Z")
    val end = start.plusSeconds(100)
    val window = Ari.Window(start, end)

    assertEquals(Ari.select(window, 0.5), start.plusSeconds(50))
    assertEquals(Ari.select(window, -1.0), start)
    assertEquals(Ari.select(window, 2.0), end)
  }

  test("select returns start when the window is empty") {
    val start = Instant.parse("2026-01-01T00:00:00Z")
    assertEquals(Ari.select(Ari.Window(start, start), 0.5), start)
  }
}
