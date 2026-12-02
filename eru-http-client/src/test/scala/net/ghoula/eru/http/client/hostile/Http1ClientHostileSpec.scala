package net.ghoula.eru.http.client.hostile

import java.nio.file.Files
import scala.concurrent.duration.*

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.server.*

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

  /** Two requests on one client; the raw server accepts one connection, so success proves reuse. */
  private def twoResponses(
    port: Int,
    method: Method
  ): (Result[HttpError, Response[Bytes]], Result[HttpError, Response[Bytes]]) =
    HttpClient
      .scoped(HttpClientConfig.default.copy(requestTimeout = 2.seconds)) { client =>
        for {
          uri <- Uri
            .parse(s"http://localhost:$port/")
            .mapError(error => HttpError.InvalidUri(error))
          request: Request[Body] = Request(method, uri, Headers.empty, Body.Empty)
          first <- client.send(request).attempt
          second <- client.send(request).attempt
        } yield (first, second)
      }
      .assertSuccess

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

  test("HEAD with Content-Length is bodyless and the connection is reusable") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n")
      conn.readRequest(): Unit
      conn.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\n")
    } { port =>
      val (first, second) = twoResponses(port, Method.HEAD)
      first match {
        case Result.Success(response) =>
          assertEquals(response.status.value, 200)
          assertEquals(response.body.asString(Charset.UTF8), "")
        case Result.Failure(error) => fail(s"HEAD failed: $error")
      }
      second match {
        case Result.Success(response) =>
          assertEquals(response.status.value, 200)
          assertEquals(response.body.asString(Charset.UTF8), "")
        case Result.Failure(error) => fail(s"HEAD did not reuse the connection: $error")
      }
    }
  }

  test("204 with Content-Length is bodyless and the connection is reusable") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 204 No Content\r\nContent-Length: 5\r\n\r\n")
      conn.readRequest(): Unit
      conn.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { port =>
      val (first, second) = twoResponses(port, Method.GET)
      first match {
        case Result.Success(response) =>
          assertEquals(response.status.value, 204)
          assertEquals(response.body.asString(Charset.UTF8), "")
        case Result.Failure(error) => fail(s"204 failed: $error")
      }
      second match {
        case Result.Success(response) => assertEquals(response.body.asString(Charset.UTF8), "ok")
        case Result.Failure(error) => fail(s"204 did not reuse the connection: $error")
      }
    }
  }

  test("304 with Content-Length is bodyless and the connection is reusable") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 304 Not Modified\r\nContent-Length: 5\r\n\r\n")
      conn.readRequest(): Unit
      conn.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { port =>
      val (first, second) = twoResponses(port, Method.GET)
      first match {
        case Result.Success(response) =>
          assertEquals(response.status.value, 304)
          assertEquals(response.body.asString(Charset.UTF8), "")
        case Result.Failure(error) => fail(s"304 failed: $error")
      }
      second match {
        case Result.Success(response) => assertEquals(response.body.asString(Charset.UTF8), "ok")
        case Result.Failure(error) => fail(s"304 did not reuse the connection: $error")
      }
    }
  }

  test("duplicate Content-Length values are rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 2\r\n\r\nok")
    } { port =>
      failure(send(port), "duplicate Content-Length") match {
        case HttpError.ProtocolError(message, _) =>
          assert(message.toLowerCase.contains("content-length"), message)
        case other => fail(s"expected a Content-Length protocol error, got $other")
      }
    }
  }

  test("an obs-fold header line is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nX-Test: a\r\n folded\r\nContent-Length: 0\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "obs-fold")
    }
  }

  test("a header name with a space is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nBad Name: value\r\nContent-Length: 0\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "header name with space")
    }
  }

  test("a header name with a control character is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nBad\u0001Name: value\r\nContent-Length: 0\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "header name with control character")
    }
  }

  test("a status line beyond the line limit is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 " + ("A" * 9000) + "\r\nContent-Length: 0\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "oversized status line")
    }
  }

  test("a non-numeric status code is a typed failure") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 ABC OK\r\nContent-Length: 0\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "non-numeric status")
    }
  }

  test("an out-of-range status code is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 999 OK\r\nContent-Length: 0\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "out-of-range status")
    }
  }

  test("chunk extensions are accepted") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
          "5;ext=1\r\nhello\r\n0\r\n\r\n"
      )
    } { port =>
      send(port) match {
        case Result.Success(response) => assertEquals(response.body.asString(Charset.UTF8), "hello")
        case Result.Failure(error) => fail(s"chunk extensions must be accepted: $error")
      }
    }
  }

  test("forbidden trailer fields are rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" +
          "0\r\nContent-Length: 1\r\n\r\n"
      )
    } { port =>
      val _ = failure(send(port), "forbidden trailer")
    }
  }

  test("Connection: close with a short body fails") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: 5\r\n\r\nab")
    } { port =>
      val _ = failure(send(port), "short body with close")
    }
  }

  test("a redirect to a non-HTTP scheme is refused") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 302 Found\r\nLocation: ftp://example.com/\r\n\r\n")
    } { port =>
      failure(send(port), "non-http redirect") match {
        case HttpError.ProtocolError(message, _) =>
          assert(message.toLowerCase.contains("scheme"), message)
        case other => fail(s"expected a non-HTTP scheme to be refused, got $other")
      }
    }
  }

  test("a redirect from https to http is refused") {
    requireHostileMode()
    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val tls = TlsConfig.default.copy(
        keyStorePath = Some(keystorePath.toString),
        keyStorePassword = Some(password)
      )
      val handler: RequestHandler = _ =>
        Eru.succeed(
          Response(
            StatusCode.Found,
            Headers.empty.add(HeaderNames.Location, "http://localhost:1/").assertSuccess,
            Body.Empty
          )
        )

      val outcome = HttpServer
        .scoped(HttpServerConfig.localhost.withPort(0).withTls(tls).copy(enableHttp2 = false))(handler) { server =>
          for {
            address <- server.start
            result <- HttpClient.scoped(
              HttpClientConfig.default.withTls(TlsConfig.insecure).copy(enableHttp2 = false)
            ) { client =>
              for {
                uri <- Uri
                  .parse(s"https://localhost:${address.port}/")
                  .mapError(error => HttpError.InvalidUri(error))
                result <- client.send(Request.get(uri)).attempt
              } yield result
            }
          } yield result
        }
        .assertSuccess

      outcome match {
        case Result.Failure(HttpError.ProtocolError(message, _)) =>
          assert(message.toLowerCase.contains("https to http"), message)
        case other => fail(s"expected an https-to-http downgrade to be refused, got $other")
      }
    } finally Files.deleteIfExists(keystorePath): Unit
  }

  test("a Location with a control character is refused") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 302 Found\r\nLocation: http://exa\u0001mple.com/\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "invalid Location")
    }
  }

  test("an absurdly long Location is refused") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 302 Found\r\nLocation: http://example.com/" + ("a" * 9000) + "\r\n\r\n")
    } { port =>
      val _ = failure(send(port), "oversized Location")
    }
  }

  test("chunked Transfer-Encoding with Content-Length is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write(
        "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 5\r\n\r\n" +
          "5\r\nhello\r\n0\r\n\r\n"
      )
    } { port =>
      failure(send(port), "TE and Content-Length") match {
        case HttpError.ProtocolError(message, _) =>
          assert(
            message.toLowerCase.contains("transfer-encoding") || message.toLowerCase.contains("content-length"),
            message
          )
        case other => fail(s"expected TE+CL to be rejected, got $other")
      }
    }
  }

  test("a transfer coding other than chunked is rejected") {
    requireHostileMode()
    RawHttp1Server.withServer { conn =>
      conn.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: gzip\r\n\r\ngarbage")
    } { port =>
      failure(send(port), "non-chunked TE") match {
        case HttpError.ProtocolError(message, _) =>
          assert(message.toLowerCase.contains("transfer-encoding"), message)
        case other => fail(s"expected a non-chunked transfer coding to be rejected, got $other")
      }
    }
  }
}
