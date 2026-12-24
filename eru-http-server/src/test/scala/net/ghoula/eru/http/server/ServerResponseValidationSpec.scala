package net.ghoula.eru.http.server

import munit.FunSuite

import java.io.{ByteArrayOutputStream, EOFException, InputStream}
import java.net.Socket
import java.nio.charset.StandardCharsets
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.prelude.*

import TestHelpers.*

/** HTTP/1.1 server response validation tests (AUDIT C-10).
  *
  * Every handler response is validated with `Response.validate` before writing. Bodies on
  * 1xx/204/304/205, missing required headers, and conflicting framing answer 500 through
  * `errorToResponse` with valid framing, while valid responses keep their status, headers, and
  * body.
  */
class ServerResponseValidationSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private final case class RawResponse(
    statusLine: String,
    headers: List[(String, String)],
    body: String
  ) {
    def status: Int = statusLine.split(" ", 3)(1).toInt
    def headerValues(name: String): List[String] =
      headers.collect { case (n, v) if n.equalsIgnoreCase(name) => v }
    def header(name: String): Option[String] = headerValues(name).headOption
  }

  private def parseRaw(raw: String): RawResponse = {
    val headerEnd = raw.indexOf("\r\n\r\n")
    if headerEnd < 0 then throw new EOFException(s"missing header terminator in response: $raw")
    val lines = raw.substring(0, headerEnd).split("\r\n", -1).toList
    val statusLine = lines.headOption.getOrElse(throw new EOFException("no response status line"))
    val headers = lines.tail.flatMap { line =>
      val colon = line.indexOf(':')
      if colon > 0 then Some(line.substring(0, colon).trim -> line.substring(colon + 1).trim)
      else None
    }
    RawResponse(statusLine, headers, raw.substring(headerEnd + 4))
  }

  private def exchange(address: ServerAddress, path: String, connection: String): RawResponse = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      val out = socket.getOutputStream
      val request = s"GET $path HTTP/1.1\r\nHost: x\r\nConnection: $connection\r\n\r\n"
      out.write(request.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      val raw = new String(socket.getInputStream.readAllBytes(), StandardCharsets.ISO_8859_1)
      parseRaw(raw)
    } finally Try(socket.close()): Unit
  }

  private def fetch(response: Response[Body]): RawResponse =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.succeed(response)) { server =>
        server.start.map(address => exchange(address, "/", "close"))
      }
      .assertSuccess

  private def fetchHandler(handler: RequestHandler): RawResponse =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        server.start.map(address => exchange(address, "/", "close"))
      }
      .assertSuccess

  private def fetchError(error: HttpError): RawResponse =
    fetchHandler(_ => Eru.fail(error))

  private def assertErrorRaw(
    response: RawResponse,
    expectedStatusLine: String,
    expectedBody: String
  ): Unit = {
    assertEquals(response.statusLine, expectedStatusLine)
    assertEquals(response.header("Content-Type"), Some("text/plain; charset=utf-8"))
    assertEquals(
      response.header("Content-Length"),
      Some(expectedBody.getBytes(StandardCharsets.UTF_8).length.toString)
    )
    assertEquals(response.body, expectedBody)
  }

  private def assertErrorPathParity(error: HttpError): Unit = {
    val failing: RequestHandler = _ => Eru.fail(error)
    val bare = fetchHandler(failing)
    val wrapped = fetchHandler(Middleware.errorHandlerDefault.apply(failing))
    assertEquals(wrapped.statusLine, bare.statusLine)
    assertEquals(wrapped.header("Content-Type"), bare.header("Content-Type"))
    assertEquals(wrapped.header("Content-Length"), bare.header("Content-Length"))
    assertEquals(wrapped.body, bare.body)
  }

  private def withHeaders(entries: (String, String)*): Headers =
    entries.foldLeft(Headers.empty) { case (headers, (name, value)) =>
      headers.add(name, value).assertSuccess
    }

  private def assert500(response: RawResponse): Unit = {
    assertEquals(response.statusLine, "HTTP/1.1 500 Internal Server Error")
    assertEquals(response.header("Content-Length"), Some("21"))
    assertEquals(response.body, "Internal Server Error")
  }

  private def readFramedResponse(in: InputStream): RawResponse = {
    val headerOut = new ByteArrayOutputStream()
    var tail = 0
    var complete = false
    while !complete do {
      val b = in.read()
      if b == -1 then complete = true
      else {
        headerOut.write(b)
        tail = (tail << 8) | (b & 0xff)
        if headerOut.size() >= 4 && tail == 0x0d0a0d0a then complete = true
      }
    }
    val headerText = new String(headerOut.toByteArray, StandardCharsets.ISO_8859_1)
    val head = parseRaw(headerText)
    val length = head.header(HeaderNames.ContentLength).map(_.toInt).getOrElse(0)
    val bodyBytes = new Array[Byte](length)
    var read = 0
    while read < length do {
      val n = in.read(bodyBytes, read, length - read)
      if n == -1 then read = length else read += n
    }
    head.copy(body = new String(bodyBytes, StandardCharsets.ISO_8859_1))
  }

  private def exchangeKeepAlive(address: ServerAddress): (RawResponse, RawResponse) = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      val out = socket.getOutputStream
      val in = socket.getInputStream
      out.write(
        "GET /bad HTTP/1.1\r\nHost: x\r\nConnection: keep-alive\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
      )
      out.flush()
      val first = readFramedResponse(in)
      out.write(
        "GET /ok HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
      )
      out.flush()
      val second = readFramedResponse(in)
      (first, second)
    } finally Try(socket.close()): Unit
  }

  private val keepAliveHandler: RequestHandler = req =>
    req.uri.path match {
      case "/bad" =>
        Eru.succeed(Response(StatusCode.NoContent, Headers.empty, Body.Text("invalid")))
      case _ =>
        Eru.succeed(Response.ok(Body.text("ok")))
    }

  test("rejects a 204 response with a body as 500") {
    val response = fetch(Response(StatusCode.NoContent, Headers.empty, Body.Text("invalid")))
    assert500(response)
    assert(!response.body.contains("invalid"))
    assertNotEquals(response.status, 204)
  }

  test("rejects a 201 response without Location as 500") {
    val response = fetch(Response(StatusCode.Created, Headers.empty, Body.Text("created")))
    assert500(response)
    assert(!response.body.contains("created"))
    assertNotEquals(response.status, 201)
  }

  test("rejects a 405 response without Allow as 500") {
    val response = fetch(Response(StatusCode.MethodNotAllowed, Headers.empty, Body.Empty))
    assert500(response)
    assertNotEquals(response.status, 405)
  }

  test("rejects Content-Length combined with Transfer-Encoding as 500") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "2", HeaderNames.TransferEncoding -> "chunked"),
        Body.Text("ok")
      )
    )
    assert500(response)
    assert(!response.body.contains("ok"))
  }

  test("accepts valid 204, 201 with Location, 405 with Allow, and 200 responses") {
    val noContent = fetch(Response.noContent)
    assertEquals(noContent.statusLine, "HTTP/1.1 204 No Content")
    assertEquals(noContent.header(HeaderNames.ContentLength), Some("0"))
    assertEquals(noContent.body, "")

    val created = fetch(
      Response(StatusCode.Created, withHeaders(HeaderNames.Location -> "/items/1"), Body.Text("created"))
    )
    assertEquals(created.statusLine, "HTTP/1.1 201 Created")
    assertEquals(created.header(HeaderNames.Location), Some("/items/1"))
    assertEquals(created.header(HeaderNames.ContentLength), Some("7"))
    assertEquals(created.body, "created")

    val notAllowed = fetch(
      Response(StatusCode.MethodNotAllowed, withHeaders(HeaderNames.Allow -> "GET"), Body.Empty)
    )
    assertEquals(notAllowed.statusLine, "HTTP/1.1 405 Method Not Allowed")
    assertEquals(notAllowed.header(HeaderNames.Allow), Some("GET"))
    assertEquals(notAllowed.header(HeaderNames.ContentLength), Some("0"))
    assertEquals(notAllowed.body, "")

    val ok = fetch(Response.ok(Body.text("ok")))
    assertEquals(ok.statusLine, "HTTP/1.1 200 OK")
    assertEquals(ok.header(HeaderNames.ContentLength), Some("2"))
    assertEquals(ok.body, "ok")
  }

  test("keeps the connection usable after an invalid response answers 500") {
    val (first, second) =
      HttpServer
        .scoped(HttpServerConfig.localhost.withPort(0))(keepAliveHandler) { server =>
          server.start.map(address => exchangeKeepAlive(address))
        }
        .assertSuccess

    assert500(first)
    assertEquals(first.header(HeaderNames.Connection), Some("keep-alive"))
    assertEquals(second.statusLine, "HTTP/1.1 200 OK")
    assertEquals(second.header(HeaderNames.ContentLength), Some("2"))
    assertEquals(second.body, "ok")
  }

  test("server errorToResponse maps TimeoutError to 408") {
    val response = fetchError(HttpError.TimeoutError("request timed out"))
    assertErrorRaw(response, "HTTP/1.1 408 Request Timeout", "Request Timeout")
  }

  test("server errorToResponse maps PayloadTooLarge to 413") {
    val error = HttpError.PayloadTooLarge(20L, 10)
    val response = fetchError(error)
    assertErrorRaw(response, "HTTP/1.1 413 Content Too Large", error.message)
  }

  test("server errorToResponse maps BodyDecodeError to 400") {
    val response = fetchError(HttpError.BodyDecodeError(DecodeError("bad json")))
    assertErrorRaw(response, "HTTP/1.1 400 Bad Request", "Bad Request: bad json")
  }

  test("server errorToResponse bounds the BodyDecodeError message to 200 characters") {
    val response = fetchError(HttpError.BodyDecodeError(DecodeError("x" * 250)))
    assertErrorRaw(response, "HTTP/1.1 400 Bad Request", "Bad Request: " + ("x" * 200))
  }

  test("server error path and errorHandlerDefault agree on TimeoutError") {
    assertErrorPathParity(HttpError.TimeoutError("request timed out"))
  }

  test("server error path and errorHandlerDefault agree on PayloadTooLarge") {
    assertErrorPathParity(HttpError.PayloadTooLarge(20L, 10))
  }

  test("server error path and errorHandlerDefault agree on BodyDecodeError") {
    assertErrorPathParity(HttpError.BodyDecodeError(DecodeError("bad json")))
  }

  test("server error path and errorHandlerDefault agree on NetworkError") {
    assertErrorPathParity(HttpError.NetworkError("secret internal detail", None))
  }
}
