package net.ghoula.eru.http.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException, InputStream}
import java.net.{Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.prelude.*

import TestHelpers.*

/** Non-hostile contract tests for server-side chunked request body streams.
  *
  * Covers clean consumption (keep-alive and pipelined reuse), untouched/partial/failed request
  * streams forcing `Connection: close` and ending the keep-alive loop, preserved response status
  * and body, and replacement of an explicit `Connection: keep-alive` header with
  * `Connection: close`.
  */
class BodyStreamContractSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private final case class RawResponse(status: Int, headers: Map[String, String], body: String) {
    def connectionHeader: Option[String] = headers.get("connection")
  }

  private def runWithServer[A](
    handler: RequestHandler,
    config: HttpServerConfig = HttpServerConfig.localhost.withPort(0)
  )(test: ServerAddress => A): A =
    HttpServer
      .scoped(config)(handler) { server =>
        server.start.map(address => test(address))
      }
      .assertSuccess

  private def readLineOpt(in: InputStream): Option[String] = {
    val buffer = new ByteArrayOutputStream()
    var prev = -1
    var result: Option[String] = None
    var done = false
    var eofEmpty = false
    while !done do {
      val b = in.read()
      if b < 0 then {
        if buffer.size() == 0 then {
          eofEmpty = true
          done = true
        } else throw new EOFException("EOF in response status or header line")
      } else if b == '\n' && prev == '\r' then {
        val bytes = buffer.toByteArray
        result = Some(new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1))
        done = true
      } else {
        buffer.write(b)
        prev = b
      }
    }
    if eofEmpty then None else result
  }

  private def readResponse(in: InputStream): RawResponse = {
    val statusLine = readLineOpt(in).getOrElse(throw new EOFException("no response status line"))
    val status = statusLine.split(" ", 3)(1).toInt
    val headers = scala.collection.mutable.Map.empty[String, String]
    var line = readLineOpt(in)
    while line.exists(_.nonEmpty) do {
      val raw = line.get
      val colon = raw.indexOf(':')
      if colon > 0 then {
        headers(raw.substring(0, colon).trim.toLowerCase) = raw.substring(colon + 1).trim
      }
      line = readLineOpt(in)
    }
    val length = headers.get("content-length").flatMap(_.toIntOption).getOrElse(0)
    val body = new Array[Byte](length)
    var offset = 0
    while offset < length do {
      val n = in.read(body, offset, length - offset)
      if n < 0 then throw new EOFException(s"EOF after $offset of $length body bytes")
      offset += n
    }
    RawResponse(status, headers.toMap, new String(body, StandardCharsets.UTF_8))
  }

  private def expectSocketClosed(socket: Socket, in: InputStream): Unit = {
    socket.setSoTimeout(1500)
    val buffer = new Array[Byte](256)
    val read =
      try in.read(buffer)
      catch {
        case _: SocketTimeoutException =>
          throw new AssertionError("connection stayed open after response")
        case _: java.io.IOException => -1
      }
    assertEquals(
      read,
      -1,
      s"expected EOF after connection close, got bytes: ${
          if read > 0 then new String(buffer, 0, read, StandardCharsets.ISO_8859_1) else ""
        }"
    )
  }

  private def withSocket(address: ServerAddress, raw: String)(use: (Socket, InputStream) => Unit): Unit = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      val out = socket.getOutputStream
      out.write(raw.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      use(socket, socket.getInputStream)
    } finally Try(socket.close()): Unit
  }

  private def chunkedPost(bodyFrames: String): String =
    "POST /upload HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n" + bodyFrames

  private val secondGet =
    "GET /second HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"

  test("handler that consumes a chunked request body to None keeps the connection alive for a pipelined GET") {
    val observedChunks = new ConcurrentLinkedQueue[String]()
    val handler: RequestHandler = req =>
      req.body match {
        case streamBody: Body.Stream =>
          streamBody.chunks.flatMap { cs =>
            def loop(current: ChunkStream, acc: List[String]): Eru[HttpError, String] =
              current.pull.flatMap {
                case None => Eru.succeed(acc.reverse.mkString)
                case Some((chunk, rest)) =>
                  val text = chunk.asString(Charset.UTF8)
                  Eru.effect { observedChunks.add(text): Unit }
                    .mapError(e => HttpError.NetworkError(Option(e.getMessage).getOrElse("effect failed"), Some(e)))
                    .flatMap(_ => loop(rest, text :: acc))
              }
            loop(cs, Nil).map(text => Response(StatusCode.Ok, Headers.empty, Body.Text(text)))
          }
        case _ =>
          Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("second")))
      }

    runWithServer(handler) { address =>
      withSocket(address, chunkedPost("3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n") + secondGet) { (_, in) =>
        val first = readResponse(in)
        assertEquals(first.status, 200)
        assertEquals(first.body, "abcdef")
        assertEquals(first.connectionHeader, Some("keep-alive"))
        assertEquals(observedChunks.toArray.toList, List("abc", "def"))

        val second = readResponse(in)
        assertEquals(second.status, 200)
        assertEquals(second.body, "second")
        assertEquals(second.connectionHeader, Some("close"))
      }
    }
  }

  test("handler that ignores an untouched chunked request body closes the connection") {
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("ignored")))

    runWithServer(handler) { address =>
      withSocket(address, chunkedPost("5\r\nhello\r\n0\r\n\r\n") + secondGet) { (socket, in) =>
        val first = readResponse(in)
        assertEquals(first.status, 200)
        assertEquals(first.body, "ignored")
        assertEquals(first.connectionHeader, Some("close"))
        expectSocketClosed(socket, in)
      }
    }
  }

  test("handler that stops after one chunk closes the connection with the partial-consumption response") {
    val handler: RequestHandler = req =>
      req.body match {
        case streamBody: Body.Stream =>
          streamBody.chunks.flatMap(_.pull.map {
            case Some((chunk, _)) =>
              Response(StatusCode.Ok, Headers.empty, Body.Text(chunk.asString(Charset.UTF8)))
            case None =>
              Response(StatusCode.Ok, Headers.empty, Body.Text("empty"))
          })
        case _ =>
          Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("second")))
      }

    runWithServer(handler) { address =>
      withSocket(address, chunkedPost("3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n") + secondGet) { (socket, in) =>
        val first = readResponse(in)
        assertEquals(first.status, 200)
        assertEquals(first.body, "abc")
        assertEquals(first.connectionHeader, Some("close"))
        expectSocketClosed(socket, in)
      }
    }
  }

  test("handler-propagated PayloadTooLarge from a chunked request body keeps 413 status and closes") {
    val handler: RequestHandler = req =>
      req.body match {
        case streamBody: Body.Stream =>
          streamBody.asString().map(text => Response(StatusCode.Ok, Headers.empty, Body.Text(text)))
        case _ =>
          Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("no-stream")))
      }
    val config = HttpServerConfig.localhost.withPort(0).copy(maxRequestSize = 5)

    runWithServer(handler, config) { address =>
      withSocket(address, chunkedPost("3\r\nabc\r\n3\r\ndef\r\n0\r\n\r\n")) { (socket, in) =>
        val response = readResponse(in)
        assertEquals(response.status, 413)
        assert(response.body.contains("exceeds maximum 5 bytes"), response.body)
        assertEquals(response.connectionHeader, Some("close"))
        expectSocketClosed(socket, in)
      }
    }
  }

  test("rate-limited 429 for a chunked request with an untouched body closes the connection") {
    val handler: RequestHandler = req =>
      req.body match {
        case _: Body.Stream =>
          Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("handler-should-not-run")))
        case _ =>
          Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("ok")))
      }
    val config = HttpServerConfig.localhost
      .withPort(0)
      .withPerIpGovernance(true)
      .withMaxConnectionsPerIp(10)
      .withAcceptRatePerIp(ratePerSec = 1000, burst = 1000)
      .withRequestRatePerIp(ratePerSec = 1, burst = 1)
      .withTrackedIpCap(100)

    runWithServer(handler, config) { address =>
      withSocket(address, "GET /first HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\n\r\n") { (socket, in) =>
        val first = readResponse(in)
        assertEquals(first.status, 200)
        assertEquals(first.body, "ok")
        assertEquals(first.connectionHeader, Some("keep-alive"))

        val out = socket.getOutputStream
        out.write((chunkedPost("5\r\nhello\r\n0\r\n\r\n") + secondGet).getBytes(StandardCharsets.US_ASCII))
        out.flush()

        val second = readResponse(in)
        assertEquals(second.status, 429)
        assert(second.body.contains("Too Many Requests"), second.body)
        assertEquals(second.connectionHeader, Some("close"))
        expectSocketClosed(socket, in)
      }
    }
  }

  test("handler-mapped stream framing errors keep their response body and replace Connection: keep-alive") {
    val keepAliveHeaders = Headers(("Connection", "keep-alive")).assertSuccess
    val handler: RequestHandler = req =>
      req.body match {
        case streamBody: Body.Stream =>
          streamBody.asString().attempt.map {
            case Result.Success(text) =>
              Response(StatusCode.Ok, Headers.empty, Body.Text(text))
            case Result.Failure(error) =>
              Response(StatusCode.BadRequest, keepAliveHeaders, Body.Text(s"handler-400:${error.message}"))
          }
        case _ =>
          Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("no-stream")))
      }

    runWithServer(handler) { address =>
      List(
        "5\r\nhello\r\nZZZ\r\n\r\n" -> "Invalid chunk size",
        "5\r\nhello\r\n0\r\nContent-Length: 5\r\n\r\n" -> "forbidden in the trailer section"
      ).foreach { case (frames, expectedBodyFragment) =>
        withSocket(address, chunkedPost(frames)) { (socket, in) =>
          val response = readResponse(in)
          assertEquals(response.status, 400)
          assert(response.body.startsWith("handler-400:"), response.body)
          assert(response.body.contains(expectedBodyFragment), response.body)
          assertEquals(response.connectionHeader, Some("close"))
          expectSocketClosed(socket, in)
        }
      }
    }
  }
}
