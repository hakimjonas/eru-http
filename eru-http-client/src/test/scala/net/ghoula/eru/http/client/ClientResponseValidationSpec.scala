package net.ghoula.eru.http.client

import munit.FunSuite

import java.nio.ByteBuffer

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.client.hostile.RawHttp1Server
import net.ghoula.eru.http.h2.{HpackEncoder, RawH2Server}

/** Client parse-path response validation with `Response.validate`.
  *
  * Raw servers drive invalid responses past the server write-path validation so the client's own
  * validation is exercised end to end.
  */
class ClientResponseValidationSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  private def http1Send(rawResponse: String): Result[HttpError, Response[Bytes]] =
    RawHttp1Server.withServer { conn =>
      conn.write(rawResponse)
    } { port =>
      HttpClient
        .scoped(HttpClientConfig.default) { client =>
          for {
            uri <- Uri
              .parse(s"http://localhost:$port/")
              .mapError(error => HttpError.InvalidUri(error))
            result <- client.send(Request.get(uri)).attempt
          } yield result
        }
        .assertSuccess
    }

  private def headerBlock(headers: List[(String, String)]): Array[Byte] = {
    val encoder = HpackEncoder()
    val buffer = ByteBuffer.allocate(4096)
    val _ = encoder.encode(headers, buffer).assertSuccess
    buffer.flip()
    val block = new Array[Byte](buffer.remaining)
    buffer.get(block)
    block
  }

  private def http2Send(
    headers: List[(String, String)],
    body: Option[String] = None
  ): Result[HttpError, Response[Bytes]] = {
    val block = headerBlock(headers)
    RawH2Server.withServer { wire =>
      body match {
        case Some(text) =>
          wire.headers(1, block, endStream = false)
          wire.data(1, text.getBytes("UTF-8"), endStream = true)
        case None =>
          wire.headers(1, block, endStream = true)
      }
    } { handle =>
      HttpClient
        .scoped(HttpClientConfig.default.withTls(TlsConfig.insecure)) { client =>
          for {
            uri <- Uri
              .parse(s"https://localhost:${handle.port}/")
              .mapError(error => HttpError.InvalidUri(error))
            result <- client.send(Request.get(uri)).attempt
          } yield result
        }
        .assertSuccess
    }
  }

  private def invalidResponse(
    outcome: Result[HttpError, Response[Bytes]],
    expected: List[String]
  ): Unit =
    outcome match {
      case Result.Failure(HttpError.InvalidResponse(InvalidResponse(message, _))) =>
        expected.foreach(part => assert(message.contains(part), s"expected '$part' in '$message'"))
      case Result.Failure(other) => fail(s"expected InvalidResponse, got $other")
      case Result.Success(response) =>
        fail(
          s"expected InvalidResponse, got ${response.status.value} '${response.body.asString(Charset.UTF8)}'"
        )
    }

  private def successResponse(
    outcome: Result[HttpError, Response[Bytes]],
    status: Int,
    body: String
  ): Unit =
    outcome match {
      case Result.Success(response) =>
        assertEquals(response.status.value, status)
        assertEquals(response.body.asString(Charset.UTF8), body)
      case Result.Failure(error) => fail(s"expected success, got $error")
    }

  test("HTTP/1.1 201 without Location fails with InvalidResponse") {
    val outcome = http1Send("HTTP/1.1 201 Created\r\nContent-Length: 2\r\n\r\nok")
    invalidResponse(outcome, List("Location", "201"))
  }

  test("HTTP/1.1 405 without Allow fails with InvalidResponse") {
    val outcome = http1Send("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n")
    invalidResponse(outcome, List("Allow"))
  }

  test("HTTP/1.1 204 with a body fails") {
    val outcome = http1Send("HTTP/1.1 204 No Content\r\nContent-Length: 5\r\n\r\nhello")
    outcome match {
      case Result.Failure(_: HttpError.ProtocolError) => ()
      case Result.Failure(_: HttpError.InvalidResponse) => ()
      case Result.Failure(other) => fail(s"expected ProtocolError or InvalidResponse, got $other")
      case Result.Success(response) =>
        fail(
          s"expected failure, got ${response.status.value} '${response.body.asString(Charset.UTF8)}'"
        )
    }
  }

  test("HTTP/1.1 201 with Location succeeds") {
    val outcome = http1Send("HTTP/1.1 201 Created\r\nLocation: /items/1\r\nContent-Length: 2\r\n\r\nok")
    successResponse(outcome, 201, "ok")
  }

  test("HTTP/1.1 204 with Content-Length and no body succeeds bodyless") {
    val outcome = http1Send("HTTP/1.1 204 No Content\r\nContent-Length: 5\r\n\r\n")
    successResponse(outcome, 204, "")
  }

  test("HTTP/1.1 304 with Content-Length and no body succeeds bodyless") {
    val outcome = http1Send("HTTP/1.1 304 Not Modified\r\nContent-Length: 5\r\n\r\n")
    successResponse(outcome, 304, "")
  }

  test("HTTP/1.1 200 succeeds") {
    val outcome = http1Send("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    successResponse(outcome, 200, "ok")
  }

  test("HTTP/2 201 without Location fails with InvalidResponse") {
    val outcome = http2Send(List((":status", "201")))
    invalidResponse(outcome, List("Location"))
  }

  test("HTTP/2 204 with a body fails with InvalidResponse") {
    val outcome = http2Send(List((":status", "204")), body = Some("invalid"))
    invalidResponse(outcome, List("does not allow a response body"))
  }

  test("HTTP/2 200 with Content-Length and Transfer-Encoding fails with InvalidResponse") {
    val outcome = http2Send(
      List((":status", "200"), ("content-length", "2"), ("transfer-encoding", "chunked"))
    )
    invalidResponse(outcome, List("mutually exclusive"))
  }

  test("HTTP/2 201 with Location succeeds") {
    val outcome = http2Send(List((":status", "201"), ("location", "/items/1")))
    successResponse(outcome, 201, "")
  }

  test("HTTP/2 204 without a body succeeds") {
    val outcome = http2Send(List((":status", "204")))
    successResponse(outcome, 204, "")
  }

  test("HTTP/2 304 with Content-Length and no body succeeds bodyless") {
    val outcome = http2Send(List((":status", "304"), ("content-length", "5")))
    successResponse(outcome, 304, "")
  }

  test("HTTP/2 200 with a body succeeds") {
    val outcome = http2Send(List((":status", "200")), body = Some("ok"))
    successResponse(outcome, 200, "ok")
  }
}
