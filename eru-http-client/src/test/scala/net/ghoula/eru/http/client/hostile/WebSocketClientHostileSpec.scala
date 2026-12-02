package net.ghoula.eru.http.client.hostile

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.websocket.*

/** Adversarial WebSocket server behaviour against the client's message assembler. */
class WebSocketClientHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  test("a fragmented message over maxMessageSize fails before the fragment is read") {
    requireHostileMode()
    RawWebSocketServer.withServer { conn =>
      conn.sendTextFragment("a" * 80, fin = false)
      conn.sendContinuation("b" * 80, fin = true)
    } { port =>
      val uri = Uri.parse(s"ws://localhost:$port/").assertSuccess
      val config = WebSocketClientConfig(maxMessageSize = 100)

      WebSocketClient
        .scoped(uri, config, Headers.empty) { conn =>
          for {
            outcome <- conn.receive().attempt
            _ <- Eru.effectTotal {
              outcome match {
                case Result.Failure(WebSocketError.MessageTooLarge(size, limit)) =>
                  assert(size > limit, s"size=$size limit=$limit")
                case other => fail(s"expected MessageTooLarge across fragments, got $other")
              }
            }
          } yield ()
        }
        .assertSuccess
    }
  }

  test("a second non-final data frame mid-fragmentation is a protocol error") {
    requireHostileMode()
    RawWebSocketServer.withServer { conn =>
      conn.sendTextFragment("hello", fin = false)
      conn.sendTextFragment("world", fin = false)
      conn.sendContinuation("!", fin = true)
    } { port =>
      val uri = Uri.parse(s"ws://localhost:$port/").assertSuccess

      WebSocketClient
        .scoped(uri, WebSocketClientConfig.default, Headers.empty) { conn =>
          for {
            outcome <- conn.receive().attempt
            _ <- Eru.effectTotal {
              outcome match {
                case Result.Failure(WebSocketError.ProtocolViolation(message, _)) =>
                  assert(message.toLowerCase.contains("continuation"), message)
                case other => fail(s"expected a protocol error for a second data frame, got $other")
              }
            }
          } yield ()
        }
        .assertSuccess
    }
  }

  test("an inbound frame over maxFrameSize is bounded by maxMessageSize, not maxFrameSize") {
    // maxFrameSize is documented as the outbound fragmentation size (WebSocketClientConfig), so an
    // inbound frame is bounded only by the remaining maxMessageSize budget. An inbound frame cap
    // would be a new contract; recorded as a proposal rather than changed here.
    requireHostileMode()
    RawWebSocketServer.withServer { conn =>
      conn.sendTextFragment("x" * 1000, fin = true)
    } { port =>
      val uri = Uri.parse(s"ws://localhost:$port/").assertSuccess
      val config = WebSocketClientConfig(maxMessageSize = 10000, maxFrameSize = 16)

      WebSocketClient
        .scoped(uri, config, Headers.empty) { conn =>
          for {
            message <- conn.receive()
            _ <- Eru.effectTotal {
              message match {
                case WebSocketMessage.Text(text) =>
                  assertEquals(text.length, 1000, "the message cap, not the outbound frame size, bounds it")
                case other => fail(s"expected a text message, got $other")
              }
            }
          } yield ()
        }
        .assertSuccess
    }
  }
}
