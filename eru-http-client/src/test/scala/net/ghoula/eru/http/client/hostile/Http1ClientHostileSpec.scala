package net.ghoula.eru.http.client.hostile

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase

/** Adversarial HTTP/1.1 server behaviour against the client's response parser. */
class Http1ClientHostileSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  private def send(port: Int): Result[HttpError, Response[Bytes]] =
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

  private def failure(outcome: Result[HttpError, Response[Bytes]], label: String): HttpError =
    outcome match {
      case Result.Failure(error) => error
      case Result.Success(response) =>
        fail(s"$label: expected a failure, got ${response.status.value} ${response.body.asString(Charset.UTF8)}")
    }

  test("chunked response with an absurd chunk size fails") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
          "FFFFFFFFFFFFFFFFFF\r\npayload\r\n0\r\n\r\n"
      )
    } { port =>
      val _ = failure(send(port), "absurd chunk size")
    }
  }

  test("chunked response missing the terminating chunk fails") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
          "5\r\nhello\r\n"
      )
    } { port =>
      val _ = failure(send(port), "missing terminator")
    }
  }

  test("chunked response with oversized trailers fails") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      val trailers = (1 to 70).map(i => s"X-Trailer-$i: value\r\n").mkString
      conn.write(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
          "0\r\n" + trailers + "\r\n"
      )
    } { port =>
      val _ = failure(send(port), "oversized trailers")
    }
  }

  test("Content-Length longer than the body fails") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nshort")
    } { port =>
      val _ = failure(send(port), "short body")
    }
  }

  test("bytes after a Content-Length body are a protocol error, not a desync") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok" +
          "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nstale"
      )
    } { port =>
      failure(send(port), "extra bytes") match {
        case HttpError.ProtocolError(message, _) =>
          assert(message.toLowerCase.contains("after"), message)
        case other => fail(s"expected a protocol error for trailing bytes, got $other")
      }
    }
  }

  test("1xx interim responses are skipped before the final response") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 100 Continue\r\n\r\n" +
          "HTTP/1.1 100 Continue\r\n\r\n" +
          "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"
      )
    } { port =>
      send(port) match {
        case Result.Success(response) =>
          assertEquals(response.status.value, 200)
          assertEquals(response.body.asString(Charset.UTF8), "ok")
        case Result.Failure(error) => fail(s"interim responses must be skipped, got $error")
      }
    }
  }

  test("a 1xx interim-response flood is bounded") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      val interim = "HTTP/1.1 100 Continue\r\n\r\n" * 20
      conn.write(interim + "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { port =>
      failure(send(port), "interim flood") match {
        case HttpError.ProtocolError(message, _) =>
          assert(message.toLowerCase.contains("interim"), message)
        case other => fail(s"expected a bounded interim failure, got $other")
      }
    }
  }
}
