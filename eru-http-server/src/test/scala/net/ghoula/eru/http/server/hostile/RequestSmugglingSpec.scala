package net.ghoula.eru.http.server.hostile

import java.io.{BufferedReader, InputStreamReader}
import java.net.Socket
import scala.collection.mutable.ListBuffer
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.server.*
import net.ghoula.eru.http.server.TestHelpers.*
import net.ghoula.eru.prelude.*

/** HTTP/1.1 request-smuggling rejection.
  *
  * RFC 9112 §6.1 requires that a receiver reject any request with BOTH `Content-Length` and
  * `Transfer-Encoding` headers — if a front proxy and origin disagree about which wins, an attacker
  * can smuggle a second request through the connection. RFC 9112 §6.2 requires rejection of
  * duplicate `Content-Length` with conflicting values. RFC 9110 §7.2 requires rejection of
  * duplicate `Host` headers.
  *
  * Policy is conservative on framing headers: RFC 9112 §6.2 permits accepting a single comma-joined
  * equal value (e.g. "10, 10"), but any duplicate framing header — even with equal values — is
  * rejected. This eliminates a whole class of parser-divergence smuggling.
  *
  * This spec drives the server with raw-socket requests, each representing a classic smuggling
  * payload, and asserts a 400 Bad Request response before the connection closes (parse failures
  * produce 400 before close).
  */
class RequestSmugglingSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("ok")))

  private val cfg = HttpServerConfig.localhost
    .withPort(0)
    .copy(maxConnections = 64, acceptorThreads = 1)

  private def sendRawAndReadStatus(host: String, port: Int, raw: Array[Byte]): Option[Int] = {
    val s = new Socket(host, port)
    try {
      s.setSoTimeout(2000)
      s.getOutputStream.write(raw)
      s.getOutputStream.flush()
      val in = new BufferedReader(new InputStreamReader(s.getInputStream))
      val statusLine = Option(in.readLine())
      statusLine.flatMap { line =>
        val parts = line.split(" ", 3)
        if parts.length >= 2 then parts(1).toIntOption else None
      }
    } finally Try(s.close()): Unit
  }

  test("smuggling: Content-Length + Transfer-Encoding co-presence returns 400 (RFC 9112 §6.1)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 5\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "0\r\n\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"CL+TE must be rejected with 400, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: duplicate Content-Length with different values returns 400 (RFC 9112 §6.2)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 10\r\n" +
                "Content-Length: 20\r\n" +
                "\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"duplicate CL must be rejected with 400, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: duplicate Content-Length with SAME values returns 400 (conservative)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 10\r\n" +
                "Content-Length: 10\r\n" +
                "\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"duplicate CL (even same value) must be rejected, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: comma-separated Content-Length with different values returns 400") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 10, 20\r\n" +
                "\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"comma-joined CL with different values must be rejected, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: duplicate Host header returns 400 (RFC 9110 §7.2)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("GET / HTTP/1.1\r\n" +
                "Host: a\r\n" +
                "Host: b\r\n" +
                "\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"duplicate Host must be rejected, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: duplicate Transfer-Encoding header returns 400") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "\r\n" +
                "0\r\n\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"duplicate TE must be rejected, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: single Content-Length with body still works (regression check)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 5\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "hello").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(200), s"clean POST must still work, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: single Transfer-Encoding chunked still works (regression check)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("POST / HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "5\r\nhello\r\n0\r\n\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(200), s"clean chunked POST must still work, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: QUERY with Content-Length + Transfer-Encoding co-presence returns 400") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("QUERY /search HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 5\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "0\r\n\r\n").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"QUERY CL+TE must be rejected with 400, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: QUERY with duplicate Content-Length returns 400") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("QUERY /search HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Length: 5\r\n" +
                "Content-Length: 5\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "hello").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(400), s"duplicate CL on QUERY must be rejected with 400, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  test("smuggling: clean QUERY with Content-Length still works (regression check)") {
    requireHostileMode()

    HttpServer
      .scoped(cfg)(handler) { server =>
        server.start.flatMap { address =>
          Eru.effect {
            val raw =
              ("QUERY /search HTTP/1.1\r\n" +
                "Host: x\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: 5\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                "hello").getBytes("US-ASCII")
            val status = sendRawAndReadStatus(address.host, address.port, raw)
            assertEquals(status, Some(200), s"clean QUERY must still work, got $status")
          }.mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
        }
      }
      .assertSuccess
  }

  // ============================================================================
  // Framing matrix: every rejection asserts exactly one response, 400 + close.
  // ============================================================================

  private val echoHandler: RequestHandler = req =>
    req.body match {
      case stream: Body.Stream =>
        stream.asString().map(body => Response(StatusCode.Ok, Headers.empty, Body.Text(body)))
      case t: Body.Text => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text(t.value)))
      case Body.Binary(bytes, _) =>
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text(bytes.asString(Charset.UTF8))))
      case Body.Empty => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("")))
    }

  private final case class RawExchange(statuses: List[Int], connectionHeaders: List[String], bodyLines: List[String])

  private def sendRawAndReadAll(host: String, port: Int, raw: Array[Byte]): RawExchange = {
    val s = new Socket(host, port)
    try {
      s.setSoTimeout(2000)
      s.getOutputStream.write(raw)
      s.getOutputStream.flush()
      val in = new BufferedReader(new InputStreamReader(s.getInputStream))
      val statuses = ListBuffer.empty[Int]
      val connections = ListBuffer.empty[String]
      val bodies = ListBuffer.empty[String]
      var line = Option(in.readLine())
      while line.isDefined do {
        val current = line.get
        if current.startsWith("HTTP/") then {
          current.split(" ", 3).lift(1).flatMap(_.toIntOption).foreach(statuses += _)
        } else {
          val colon = current.indexOf(':')
          if colon > 0 && current.substring(0, colon).trim.equalsIgnoreCase("connection") then {
            connections += current.substring(colon + 1).trim
          } else if current.nonEmpty then {
            bodies += current
          }
        }
        line = Option(in.readLine())
      }
      RawExchange(statuses.toList, connections.toList, bodies.toList)
    } finally Try(s.close()): Unit
  }

  private def withServer[A](h: RequestHandler)(body: ServerAddress => Eru[HttpError, A]): Eru[HttpError, A] =
    HttpServer.scoped(cfg)(h)(server => server.start.flatMap(body))

  private def readAll(raw: String, h: RequestHandler = handler): RawExchange =
    withServer(h) { address =>
      Eru
        .effect(sendRawAndReadAll(address.host, address.port, raw.getBytes("US-ASCII")))
        .mapError(e => HttpError.NetworkError(s"test: ${e.getMessage}", Some(e)))
    }.assertSuccess

  private def assertRejected(raw: String, clue: String, h: RequestHandler = handler): Unit = {
    val result = readAll(raw, h)
    assertEquals(result.statuses, List(400), s"$clue: expected exactly one 400, got ${result.statuses}")
    assert(
      result.connectionHeaders.exists(_.equalsIgnoreCase("close")),
      s"$clue: expected Connection: close, got ${result.connectionHeaders}"
    )
  }

  test("smuggling: CRs before the request line return 400 with one response") {
    requireHostileMode()
    assertRejected("\r\r\rGET / HTTP/1.1\r\nHost: x\r\n\r\n", "leading CRs")
  }

  test("smuggling: CRs between headers return 400 with one response") {
    requireHostileMode()
    assertRejected(
      "GET / HTTP/1.1\r\nHost: x\r\n\r\r\rContent-Length: 0\r\n\r\n",
      "CRs between headers"
    )
  }

  test("smuggling: bare-LF request line returns 400 with one response") {
    requireHostileMode()
    assertRejected("GET / HTTP/1.1\nHost: x\n\n", "bare-LF request line")
  }

  test("smuggling: bare-LF headers return 400 with one response") {
    requireHostileMode()
    assertRejected("GET / HTTP/1.1\r\nHost: x\n\n", "bare-LF headers")
  }

  test("smuggling: signed and internally spaced Content-Length values return 400") {
    requireHostileMode()
    List("+5", "-5", "5 5").foreach { value =>
      assertRejected(
        s"POST / HTTP/1.1\r\nHost: x\r\nContent-Length: $value\r\n\r\nhello",
        s"Content-Length: $value"
      )
    }
  }

  test("smuggling: OWS-padded Content-Length is accepted and the body is read") {
    requireHostileMode()
    val result = readAll(
      "POST / HTTP/1.1\r\nHost: x\r\nContent-Length:   5   \r\nConnection: close\r\n\r\nhello",
      echoHandler
    )
    assertEquals(result.statuses, List(200))
    assert(!result.statuses.contains(400), s"padded Content-Length must not be rejected: ${result.statuses}")
    assert(result.bodyLines.contains("hello"), s"expected the echoed body, got ${result.bodyLines}")
  }

  test("smuggling: non-hex chunk sizes return 400") {
    requireHostileMode()
    List("+5", "-5", "0x5").foreach { size =>
      assertRejected(
        s"POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n$size\r\nhello\r\n0\r\n\r\n",
        s"chunk size $size",
        echoHandler
      )
    }
  }

  test("smuggling: chunk extensions are accepted") {
    requireHostileMode()
    List("5;foo=bar", "5;foo=\"a;b\"").foreach { extension =>
      val result = readAll(
        "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n" +
          s"$extension\r\nhello\r\n0\r\n\r\n",
        echoHandler
      )
      assertEquals(result.statuses, List(200), s"$extension: expected 200")
      assert(result.bodyLines.contains("hello"), s"$extension: expected echoed body, got ${result.bodyLines}")
    }
  }

  test("smuggling: duplicate Transfer-Encoding with mixed case returns 400") {
    requireHostileMode()
    assertRejected(
      "POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\ntransfer-encoding: chunked\r\n\r\n0\r\n\r\n",
      "duplicate Transfer-Encoding"
    )
  }

  test("smuggling: whitespace before the Content-Length colon returns 400") {
    requireHostileMode()
    assertRejected(
      "POST / HTTP/1.1\r\nHost: x\r\nContent-Length : 5\r\n\r\nhello",
      "Content-Length with space before colon"
    )
  }

  test("smuggling: folded Content-Length returns 400") {
    requireHostileMode()
    assertRejected(
      "POST / HTTP/1.1\r\nHost: x\r\n Content-Length: 5\r\n\r\nhello",
      "folded Content-Length"
    )
  }

  test("smuggling: keep-alive alignment rejects the CL+TE prefix and never serves the smuggled GET") {
    requireHostileMode()
    val raw =
      "POST /first HTTP/1.1\r\n" +
        "Host: x\r\n" +
        "Content-Length: 4\r\n" +
        "Transfer-Encoding: chunked\r\n" +
        "\r\n" +
        "0\r\n\r\n" +
        "GET /smuggled HTTP/1.1\r\n" +
        "Host: x\r\n" +
        "\r\n"
    val result = readAll(raw)
    assertEquals(result.statuses, List(400), s"expected exactly one 400, got ${result.statuses}")
    assert(!result.statuses.contains(200), s"the smuggled GET must not be served: ${result.statuses}")
    assert(
      result.connectionHeaders.exists(_.equalsIgnoreCase("close")),
      s"expected Connection: close, got ${result.connectionHeaders}"
    )
  }
}
