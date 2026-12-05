package net.ghoula.eru.http.h2

import munit.FunSuite

import scala.concurrent.duration.*
import scala.util.Random

import net.ghoula.eru.EruRuntime
import net.ghoula.eru.http.TestHelpers.*

/** Deterministic flow-control sequence test.
  *
  * Fixed seed, 2,000 operations over SETTINGS initial-window changes, stream and connection
  * WINDOW_UPDATE, DATA consumption, and reset. The expected window is tracked in Long so an Int
  * wrap in the implementation shows up as an inequality rather than a silent positive value.
  */
class H2FlowControlSequenceSpec extends FunSuite {

  given EruRuntime = EruRuntime.shared

  override def munitTimeout: Duration = 60.seconds

  private val increments = Array(
    1,
    2,
    1000,
    65535,
    70000,
    Int.MaxValue,
    Int.MaxValue - 1,
    -1,
    -2,
    -1000,
    -65535,
    -70000,
    Int.MinValue,
    Int.MinValue + 1
  )

  private val consumeSizes = Array(0, 1, 2, 1000, 65535, 70000, Int.MaxValue, Int.MaxValue - 1)

  private def probeStream(stream: H2Stream, current: Long): Unit = {
    if current < Int.MaxValue then {
      stream.consumeSendWindow(Int.MaxValue).assertFailure
      assertEquals(stream.sendWindow.assertSuccess.toLong, current, "failed stream consume must not move the window")
    }
    if current == Int.MaxValue then {
      stream.replenishSendWindow(1).assertFailure
      assertEquals(stream.sendWindow.assertSuccess.toLong, current, "failed stream overflow must not move the window")
    }
    if current == Int.MinValue then {
      stream.replenishSendWindow(-1).assertFailure
      assertEquals(stream.sendWindow.assertSuccess.toLong, current, "failed stream underflow must not move the window")
    }
  }

  private def probeConnection(conn: H2Connection, current: Long): Unit = {
    if current < Int.MaxValue then {
      conn.consumeConnectionSendWindow(Int.MaxValue).assertFailure
      assertEquals(
        conn.connectionSendWindow.assertSuccess.toLong,
        current,
        "failed connection consume must not move the window"
      )
    }
    if current == Int.MaxValue then {
      conn.replenishConnectionSendWindow(1).assertFailure
      assertEquals(
        conn.connectionSendWindow.assertSuccess.toLong,
        current,
        "failed connection overflow must not move the window"
      )
    }
    if current == Int.MinValue then {
      conn.replenishConnectionSendWindow(-1).assertFailure
      assertEquals(
        conn.connectionSendWindow.assertSuccess.toLong,
        current,
        "failed connection underflow must not move the window"
      )
    }
  }

  test("2,000 seeded flow-control operations stay in range and match the Long model") {
    val random = new Random(0xc0ffee)
    val conn = H2Connection.client().assertSuccess
    var stream = conn.createStream().assertSuccess
    stream.sendHeaders(endStream = false).assertSuccess

    var modelStream: Long = 65535L
    var modelConnection: Long = 65535L
    var modelPeerInitialWindow: Int = 65535
    var operations = 0

    while operations < 2000 do {
      random.nextInt(6) match {
        case 0 =>
          val increment = increments(random.nextInt(increments.length))
          val expected = modelStream + increment
          if expected > Int.MaxValue || expected < Int.MinValue then {
            stream.replenishSendWindow(increment).assertFailure
          } else {
            assertEquals(stream.replenishSendWindow(increment).assertSuccess.toLong, expected)
            modelStream = expected
          }

        case 1 =>
          val increment = increments(random.nextInt(increments.length))
          val expected = modelConnection + increment
          if expected > Int.MaxValue || expected < Int.MinValue then {
            conn.replenishConnectionSendWindow(increment).assertFailure
          } else {
            assertEquals(conn.replenishConnectionSendWindow(increment).assertSuccess.toLong, expected)
            modelConnection = expected
          }

        case 2 =>
          val size = consumeSizes(random.nextInt(consumeSizes.length))
          if size.toLong > modelStream then {
            stream.consumeSendWindow(size).assertFailure
          } else {
            assertEquals(stream.consumeSendWindow(size).assertSuccess.toLong, modelStream - size)
            modelStream = modelStream - size
          }

        case 3 =>
          val size = consumeSizes(random.nextInt(consumeSizes.length))
          if size.toLong > modelConnection then {
            conn.consumeConnectionSendWindow(size).assertFailure
          } else {
            assertEquals(conn.consumeConnectionSendWindow(size).assertSuccess.toLong, modelConnection - size)
            modelConnection = modelConnection - size
          }

        case 4 =>
          val newInitialWindow = random.nextInt(Int.MaxValue)
          val delta = newInitialWindow.toLong - modelPeerInitialWindow
          val expected = modelStream + delta
          if expected > Int.MaxValue || expected < Int.MinValue then {
            conn
              .applyPeerSettings(List(SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, newInitialWindow)))
              .assertFailure match {
              case H2Error.FlowControlViolation(streamId, _) => assertEquals(streamId, stream.streamId)
              case other => fail(s"Expected FlowControlViolation, got $other")
            }
          } else {
            conn
              .applyPeerSettings(List(SettingsEntry(H2Frame.SettingsParam.InitialWindowSize, newInitialWindow)))
              .assertSuccess
            modelStream = expected
          }
          // The peer settings reference is updated before stream windows are adjusted.
          modelPeerInitialWindow = newInitialWindow

        case _ =>
          stream.reset().assertSuccess
          assertEquals(stream.state.assertSuccess, H2StreamState.Closed)
          stream = conn.createStream().assertSuccess
          stream.sendHeaders(endStream = false).assertSuccess
          modelStream = modelPeerInitialWindow.toLong
      }

      val actualStream = stream.sendWindow.assertSuccess.toLong
      val actualConnection = conn.connectionSendWindow.assertSuccess.toLong

      assert(
        actualStream >= Int.MinValue && actualStream <= Int.MaxValue,
        s"stream window out of Int range: $actualStream"
      )
      assert(
        actualConnection >= Int.MinValue && actualConnection <= Int.MaxValue,
        s"connection window out of Int range: $actualConnection"
      )
      assertEquals(actualStream, modelStream, s"stream window diverged at operation $operations")
      assertEquals(actualConnection, modelConnection, s"connection window diverged at operation $operations")

      probeStream(stream, modelStream)
      probeConnection(conn, modelConnection)

      operations += 1
    }

    assertEquals(operations, 2000)
  }
}
