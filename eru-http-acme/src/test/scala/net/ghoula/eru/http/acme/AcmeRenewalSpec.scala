package net.ghoula.eru.http.acme

import munit.FunSuite

import java.time.Duration
import java.time.Instant

/** Pure renewal-point tests: two-thirds of the leaf lifetime, with `renewBefore` as a floor. */
class AcmeRenewalSpec extends FunSuite {

  private val day = Duration.ofDays(1)
  private val start = Instant.parse("2026-01-01T00:00:00Z")

  private def at(days: Long): Instant = start.plus(Duration.ofDays(days))

  private def renewsAt(lifetimeDays: Long, renewBefore: Duration, expectedDay: Long): Unit = {
    val notAfter = at(lifetimeDays)
    assertEquals(AcmeProvisioner.renewAt(start, notAfter, renewBefore), at(expectedDay))
  }

  test("90-day leaf renews at day 60") {
    renewsAt(lifetimeDays = 90, renewBefore = day, expectedDay = 60)
  }

  test("45-day leaf renews at day 30") {
    renewsAt(lifetimeDays = 45, renewBefore = day, expectedDay = 30)
  }

  test("6-day leaf renews at day 4") {
    renewsAt(lifetimeDays = 6, renewBefore = day, expectedDay = 4)
  }

  test("explicit 30-day floor on a 45-day leaf renews at day 15") {
    renewsAt(lifetimeDays = 45, renewBefore = Duration.ofDays(30), expectedDay = 15)
  }

  test("a leaf before its renewal point does not renew") {
    val notAfter = at(90)

    assert(!AcmeProvisioner.shouldRenew(start, notAfter, day, at(59)))
    assert(AcmeProvisioner.shouldRenew(start, notAfter, day, at(60)))
  }
}
