package net.ghoula.eru.http.h2

import munit.FunSuite

import net.ghoula.eru.*
import net.ghoula.eru.http.TestHelpers.*

/** A raw HTTP/2 server must not be able to grow client state with streams the client never opened.
  *
  * Two paths are covered: DATA on an idle stream (RFC 9113 Section 5.1) and HEADERS on a
  * peer-initiated stream while push is disabled (Section 8.4). Both are connection errors, and
  * neither leaves a response entry behind.
  */
class H2PhantomDataSpec extends FunSuite {

  given EruRuntime = EruRuntime.shared

  test("D150: DATA on an unknown stream fails the connection and leaves no buffered response") {
    RawH2Server.withServer { wire =>
      wire.data(99, "phantom".getBytes("UTF-8"), endStream = true)
    } { handle =>
      val clientSsl = RawH2Server.openClient(handle)
      try {
        val connection = H2ClientConnection.connect(clientSsl).assertSuccess
        val streamId = connection.sendRequest("GET", "/", "localhost").assertSuccess
        handle.signalRequestSent()

        connection.receiveResponse(streamId, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
            assert(message.contains("99"), message)
          case other =>
            fail(s"expected a PROTOCOL_ERROR for DATA on the unknown stream, got: $other")
        }

        // If the phantom body had been buffered, receiveResponse would return it from
        // completedResponses instead of reading the (now closed) socket.
        handle.close()
        connection.receiveResponse(99, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(_) => ()
          case Result.Success(response) => fail(s"phantom response reached completedResponses: $response")
        }
      } finally clientSsl.close()
    }
  }

  test("D151: HEADERS on a peer-initiated stream fails the connection and leaves no buffered response") {
    RawH2Server.withServer { wire =>
      val status200 = Array(0x88.toByte) // HPACK static-table index 8: :status: 200
      wire.headers(2, status200, endStream = false)
      wire.data(2, "phantom".getBytes("UTF-8"), endStream = true)
    } { handle =>
      val clientSsl = RawH2Server.openClient(handle)
      try {
        val connection = H2ClientConnection.connect(clientSsl).assertSuccess
        val streamId = connection.sendRequest("GET", "/", "localhost").assertSuccess
        handle.signalRequestSent()

        connection.receiveResponse(streamId, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(H2Error.ProtocolViolation(message, H2ErrorCode.ProtocolError)) =>
            assert(message.contains("peer-initiated stream 2"), message)
          case other =>
            fail(s"expected a PROTOCOL_ERROR for HEADERS on a peer-initiated stream, got: $other")
        }

        handle.close()
        connection.receiveResponse(2, 1024).attempt.unsafeRunSync() match {
          case Result.Failure(_) => ()
          case Result.Success(response) => fail(s"peer-initiated response reached completedResponses: $response")
        }
      } finally clientSsl.close()
    }
  }
}
