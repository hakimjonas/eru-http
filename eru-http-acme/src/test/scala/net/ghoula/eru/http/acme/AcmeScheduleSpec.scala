package net.ghoula.eru.http.acme

import munit.FunSuite

import java.nio.file.Files
import java.time.Duration
import java.time.Instant

import net.ghoula.eru.http.TestHelpers.*

/** Persistence and fallback tests for the ARI renewal schedule. No network calls. */
class AcmeScheduleSpec extends FunSuite {

  private val now = Instant.parse("2026-01-01T00:00:00Z")
  private val day = Duration.ofDays(1)

  private def config(): AcmeConfig =
    AcmeConfig(
      domains = List("schedule.example.com"),
      contactEmail = "ops@example.com",
      storePath = Files.createTempDirectory("acme-schedule"),
      keyStorePassword = "test-password"
    )

  test("renewal-at round-trips through the store") {
    val cfg = config()
    val at = now.plus(Duration.ofDays(40))

    AcmeProvisioner.writeInstant(AcmeProvisioner.renewalAtPath(cfg), at).assertSuccess

    assertEquals(AcmeProvisioner.readInstant(AcmeProvisioner.renewalAtPath(cfg)), Some(at))
  }

  test("unparseable renewal-at is treated as absent") {
    val cfg = config()
    val path = AcmeProvisioner.renewalAtPath(cfg)
    Files.createDirectories(path.getParent)
    Files.writeString(path, "not-an-instant")

    assertEquals(AcmeProvisioner.readInstant(path), None)
  }

  test("an out-of-window stored renewal-at falls back to the C1 rule") {
    val notBefore = now
    val notAfter = now.plus(Duration.ofDays(90))
    val outside = notAfter.plusSeconds(1)

    assertEquals(
      AcmeProvisioner.effectiveRenewalAt(Some(outside), notBefore, notAfter, day),
      AcmeProvisioner.renewAt(notBefore, notAfter, day)
    )
  }

  test("an in-window stored renewal-at is kept") {
    val notBefore = now
    val notAfter = now.plus(Duration.ofDays(90))
    val inside = notBefore.plus(Duration.ofDays(70))

    assertEquals(
      AcmeProvisioner.effectiveRenewalAt(Some(inside), notBefore, notAfter, day),
      inside
    )
  }

  test("ari-next-check persists the Retry-After delay") {
    val cfg = config()
    val retryAfter = Ari.parseRetryAfter(Some("3600"), now)
    val nextCheck = now.plus(retryAfter)

    AcmeProvisioner.writeInstant(AcmeProvisioner.ariNextCheckPath(cfg), nextCheck).assertSuccess

    assertEquals(AcmeProvisioner.readInstant(AcmeProvisioner.ariNextCheckPath(cfg)), Some(nextCheck))
    assertEquals(retryAfter, Duration.ofSeconds(3600))
  }
}
