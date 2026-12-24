package net.ghoula.eru.http.server

import munit.FunSuite

import java.io.EOFException
import java.net.Socket
import java.nio.charset.StandardCharsets
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.prelude.*

import TestHelpers.*

/** HTTP/1.1 response framing consistency tests (AUDIT C-11).
  *
  * The server derives framing from the response body before writing: explicit `Content-Length` or
  * `Transfer-Encoding` that disagrees with the body serialization is rejected with 500, while
  * matching explicit framing and automatic framing produce one consistent wire shape.
  */
class ResponseFramingSpec extends FunSuite {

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

  private val request =
    "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"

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

  private def exchange(address: ServerAddress): RawResponse = {
    val socket = new Socket(address.host, address.port)
    try {
      socket.setSoTimeout(3000)
      val out = socket.getOutputStream
      out.write(request.getBytes(StandardCharsets.US_ASCII))
      out.flush()
      val raw = new String(socket.getInputStream.readAllBytes(), StandardCharsets.ISO_8859_1)
      parseRaw(raw)
    } finally Try(socket.close()): Unit
  }

  private def fetch(response: Response[Body]): RawResponse =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(_ => Eru.succeed(response)) { server =>
        server.start.map(address => exchange(address))
      }
      .assertSuccess

  private def withHeaders(entries: (String, String)*): Headers =
    entries.foldLeft(Headers.empty) { case (headers, (name, value)) =>
      headers.add(name, value).assertSuccess
    }

  private def streamBody(contentLength: Option[Long]): Body =
    Body.Stream(Eru.succeed(ChunkStream.fromString("hello")), contentLength)

  private def assert500(response: RawResponse): Unit = {
    assertEquals(response.statusLine, "HTTP/1.1 500 Internal Server Error")
    assertEquals(response.header("Content-Length"), Some("21"))
    assertEquals(response.body, "Internal Server Error")
  }

  test("rejects handler-set Content-Length on Body.Stream without a declared content length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5"),
        streamBody(None)
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
    assertEquals(response.header("Transfer-Encoding"), None)
  }

  test("rejects handler-set Content-Length that differs from a fixed body length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "99"),
        Body.Text("hello")
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
  }

  test("rejects handler-set Transfer-Encoding chunked on a fixed-length body") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.TransferEncoding -> "chunked"),
        Body.Text("hello")
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
  }

  test("rejects duplicate Content-Length headers") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5", HeaderNames.ContentLength -> "5"),
        Body.Text("hello")
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
    assertEquals(response.headerValues(HeaderNames.ContentLength), List("21"))
  }

  test("rejects Content-Length together with Transfer-Encoding") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5", HeaderNames.TransferEncoding -> "chunked"),
        Body.Text("hello")
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
  }

  test("rejects signed Content-Length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "+5"),
        Body.Text("hello")
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
  }

  test("rejects non-numeric Content-Length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "abc"),
        Body.Text("hello")
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
  }

  test("rejects non-chunked Transfer-Encoding on a streaming body") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.TransferEncoding -> "gzip"),
        streamBody(None)
      )
    )
    assert500(response)
    assert(!response.body.contains("hello"))
  }

  test("keeps matching explicit Content-Length on Body.Text") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5"),
        Body.Text("hello")
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.headerValues(HeaderNames.ContentLength), List("5"))
    assertEquals(response.header(HeaderNames.TransferEncoding), None)
    assertEquals(response.body, "hello")
  }

  test("keeps matching explicit Content-Length on Body.Stream with a declared length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "5"),
        streamBody(Some(5L))
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.headerValues(HeaderNames.ContentLength), List("5"))
    assertEquals(response.header(HeaderNames.TransferEncoding), None)
    assertEquals(response.body, "hello")
  }

  test("adds chunked framing automatically for Body.Stream without a declared length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        Headers.empty,
        streamBody(None)
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.header(HeaderNames.ContentLength), None)
    assertEquals(response.headerValues(HeaderNames.TransferEncoding), List("chunked"))
    assertEquals(response.body, "5\r\nhello\r\n0\r\n\r\n")
  }

  test("keeps explicit Transfer-Encoding chunked on Body.Stream without a declared length") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.TransferEncoding -> "chunked"),
        streamBody(None)
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.header(HeaderNames.ContentLength), None)
    assertEquals(response.headerValues(HeaderNames.TransferEncoding), List("chunked"))
    assertEquals(response.body, "5\r\nhello\r\n0\r\n\r\n")
  }

  test("adds Content-Length 0 for Body.Empty") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        Headers.empty,
        Body.Empty
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.headerValues(HeaderNames.ContentLength), List("0"))
    assertEquals(response.header(HeaderNames.TransferEncoding), None)
    assertEquals(response.body, "")
  }

  test("keeps matching explicit Content-Length 0 on Body.Empty") {
    val response = fetch(
      Response(
        StatusCode.Ok,
        withHeaders(HeaderNames.ContentLength -> "0"),
        Body.Empty
      )
    )
    assertEquals(response.statusLine, "HTTP/1.1 200 OK")
    assertEquals(response.headerValues(HeaderNames.ContentLength), List("0"))
    assertEquals(response.header(HeaderNames.TransferEncoding), None)
    assertEquals(response.body, "")
  }
}
