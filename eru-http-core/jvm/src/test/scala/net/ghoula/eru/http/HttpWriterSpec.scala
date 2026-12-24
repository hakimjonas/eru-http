package net.ghoula.eru.http

import munit.FunSuite

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.WritableByteChannel
import java.nio.charset.StandardCharsets

import net.ghoula.eru.*
import net.ghoula.eru.http.TestHelpers.*

class HttpWriterSpec extends FunSuite {

  /** Runs a request through both writer paths and asserts the bytes agree. The pooled-buffer writer
    * (writeRequestWithBuffer) is what production uses; the plain writer encodes via
    * getBytes(UTF-8). They must produce identical output for any request the model can represent.
    */
  test("request target is origin-form for absolute URIs across both writers") {
    val cases = List(
      "http://example.com:8080/users?id=1" -> "GET /users?id=1 HTTP/1.1",
      "http://example.com?q=1" -> "GET /?q=1 HTTP/1.1"
    )
    cases.foreach { case (target, expectedRequestLine) =>
      val uri = Uri.parse(target).assertSuccess
      val request = Request.get(uri)

      val plain = new ByteArrayOutputStream()
      HttpWriter.writeRequest(Channels.newChannel(plain), request).assertSuccess

      val buffered = new ByteArrayOutputStream()
      HttpWriter.writeRequestWithBuffer(Channels.newChannel(buffered), request, ByteBuffer.allocate(8192)).assertSuccess

      val plainRequestLine = new String(plain.toByteArray, StandardCharsets.ISO_8859_1).split("\r\n", 2).head
      val bufferedRequestLine = new String(buffered.toByteArray, StandardCharsets.ISO_8859_1).split("\r\n", 2).head

      assertEquals(plainRequestLine, expectedRequestLine, s"writeRequest request line for $target")
      assertEquals(bufferedRequestLine, expectedRequestLine, s"writeRequestWithBuffer request line for $target")
      assertEquals(plainRequestLine, bufferedRequestLine)
      assert(!plainRequestLine.contains("://"), s"request line carries scheme: $plainRequestLine")
      assert(!plainRequestLine.contains("example.com"), s"request line carries authority: $plainRequestLine")
    }
  }

  test("buffered and unbuffered request writers produce identical bytes for non-ASCII targets") {
    val uri = Uri.parse("http://example.com/").assertSuccess
    val request = Request.get(uri.withQuery("q=中文"))

    val plain = new ByteArrayOutputStream()
    HttpWriter.writeRequest(Channels.newChannel(plain), request).assertSuccess

    val buffered = new ByteArrayOutputStream()
    HttpWriter.writeRequestWithBuffer(Channels.newChannel(buffered), request, ByteBuffer.allocate(8192)).assertSuccess

    assertEquals(buffered.toByteArray.toSeq, plain.toByteArray.toSeq)
    // The target must carry the UTF-8 encoding of 中 (E4 B8 AD), not a truncated low byte.
    assert(plain.toByteArray.contains(0xe4.toByte))
    assert(plain.toByteArray.contains(0xb8.toByte))
    assert(plain.toByteArray.contains(0xad.toByte))
  }

  test("Latin-1 range chars in header values are written byte-faithfully (obs-text)") {
    val headers = Headers.empty.add("X-Obs", "café").assertSuccess
    val request = Request(Method.GET, Uri.parse("http://example.com/").assertSuccess, headers, Body.Empty)

    val plain = new ByteArrayOutputStream()
    HttpWriter.writeRequest(Channels.newChannel(plain), request).assertSuccess

    val buffered = new ByteArrayOutputStream()
    HttpWriter.writeRequestWithBuffer(Channels.newChannel(buffered), request, ByteBuffer.allocate(8192)).assertSuccess

    assertEquals(buffered.toByteArray.toSeq, plain.toByteArray.toSeq)
    assert(plain.toByteArray.contains(0xe9.toByte)) // é as a single obs-text byte, not UTF-8 0xC3 0xA9
  }

  private def fixedLengthStream(chunks: Seq[String], contentLength: Long): Body = {
    val chunkList = chunks.map(s => Chunk.fromString(s))
    Body.Stream(Eru.succeed(ChunkStream.fromChunks(chunkList*)), contentLength = Some(contentLength))
  }

  private def bodyBytes(wire: Array[Byte]): String = {
    val marker = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
    var found = -1
    var i = 0
    while found < 0 && i <= wire.length - marker.length do {
      var j = 0
      while j < marker.length && wire(i + j) == marker(j) do j += 1
      if j == marker.length then found = i
      i += 1
    }
    if found < 0 then fail("missing header terminator in written message")
    new String(wire, found + marker.length, wire.length - found - marker.length, StandardCharsets.ISO_8859_1)
  }

  private def writeVia[A](
    write: (WritableByteChannel, A) => Eru[HttpError, Unit],
    value: A
  ): (String, Option[HttpError]) = {
    val out = new ByteArrayOutputStream()
    val result = write(Channels.newChannel(out), value).attempt.unsafeRunSync()
    val emitted = bodyBytes(out.toByteArray)
    result match {
      case Result.Success(_) => (emitted, None)
      case Result.Failure(error) => (emitted, Some(error))
    }
  }

  private def writeRequestBody(body: Body): (String, Option[HttpError]) = {
    val request = Request.get(Uri.parse("http://example.com/").assertSuccess).withBody(body)
    writeVia((channel, req: Request[Body]) => HttpWriter.writeRequest(channel, req), request)
  }

  private def writeRequestStream(chunks: Seq[String], contentLength: Long): (String, Option[HttpError]) =
    writeRequestBody(fixedLengthStream(chunks, contentLength))

  private def assertStreamExhausted(error: Option[HttpError], expectedMessage: String): Unit = {
    error match {
      case Some(HttpError.NetworkError(message, cause)) =>
        assertEquals(message, expectedMessage)
        assertEquals(cause, None)
      case other =>
        fail(s"Expected HttpError.NetworkError, got $other")
    }
  }

  test("fixed-length stream above Int.MaxValue writes chunks and fails at stream end") {
    val (emitted, error) = writeRequestStream(Seq("abc", "de"), Int.MaxValue.toLong + 1L)
    assertEquals(emitted, "abcde")
    assertStreamExhausted(error, "Stream exhausted after 5 bytes, expected 2147483648")
  }

  test("fixed-length stream clamps write amounts around Int.MaxValue") {
    val cases = List(
      Int.MaxValue.toLong - 1L -> 2147483646L,
      Int.MaxValue.toLong -> 2147483647L,
      Int.MaxValue.toLong + 1L -> 2147483648L,
      Int.MaxValue.toLong + 4L -> 2147483651L
    )
    cases.foreach { case (declared, expected) =>
      val (emitted, error) = writeRequestStream(Seq("abc"), declared)
      assertEquals(emitted, "abc", s"declared $declared")
      assertStreamExhausted(error, s"Stream exhausted after 3 bytes, expected $expected")
    }
  }

  test("fixed-length stream writes only the declared prefix and does not pull past it") {
    var pulledPastLength = false
    val continuation = ChunkStream.eval(Eru.effectTotal {
      pulledPastLength = true
      ChunkStream.fail(HttpError.NetworkError("unexpected pull past declared length", None))
    })
    val stream = ChunkStream.fromChunks(
      Chunk.fromString("abc"),
      Chunk.fromString(""),
      Chunk.fromString("defgh")
    ) ++ continuation
    val body = Body.Stream(Eru.succeed(stream), contentLength = Some(5L))

    val (emitted, error) = writeRequestBody(body)
    assertEquals(emitted, "abcde")
    assertEquals(error, None)
    assert(!pulledPastLength)
  }

  test("fixed-length stream succeeds at exact length and fails short streams") {
    val (exactBytes, exactError) = writeRequestStream(Seq("ab", "cd"), 4L)
    assertEquals(exactBytes, "abcd")
    assertEquals(exactError, None)

    val (shortBytes, shortError) = writeRequestStream(Seq("abc"), 5L)
    assertEquals(shortBytes, "abc")
    assertStreamExhausted(shortError, "Stream exhausted after 3 bytes, expected 5")
  }

  test("fixed-length stream with zero declared length writes nothing and pulls no chunks") {
    var chunkPulled = false
    val stream = ChunkStream.eval(Eru.effectTotal {
      chunkPulled = true
      ChunkStream.fromString("unexpected")
    })
    val body = Body.Stream(Eru.succeed(stream), contentLength = Some(0L))

    val (emitted, error) = writeRequestBody(body)
    assertEquals(emitted, "")
    assertEquals(error, None)
    assert(!chunkPulled)
  }

  test("fixed-length stream overflow behavior matches across request and response writers") {
    val body = fixedLengthStream(Seq("abc", "de"), Int.MaxValue.toLong + 1L)
    val request = Request.get(Uri.parse("http://example.com/").assertSuccess).withBody(body)
    val response = Response.ok(body)
    val outcomes = List(
      "writeRequest" -> writeVia((ch, req: Request[Body]) => HttpWriter.writeRequest(ch, req), request),
      "writeRequestWithBuffer" -> writeVia(
        (ch, req: Request[Body]) => HttpWriter.writeRequestWithBuffer(ch, req, ByteBuffer.allocate(8192)),
        request
      ),
      "writeResponse" -> writeVia((ch, resp: Response[Body]) => HttpWriter.writeResponse(ch, resp), response),
      "writeResponseWithBuffer" -> writeVia(
        (ch, resp: Response[Body]) => HttpWriter.writeResponseWithBuffer(ch, resp, ByteBuffer.allocate(8192)),
        response
      )
    )

    outcomes.foreach { case (name, (emitted, error)) =>
      assertEquals(emitted, "abcde", s"$name emitted body")
      error match {
        case Some(HttpError.NetworkError(message, cause)) =>
          assertEquals(message, "Stream exhausted after 5 bytes, expected 2147483648", s"$name message")
          assertEquals(cause, None, s"$name cause")
        case other =>
          fail(s"$name expected HttpError.NetworkError, got $other")
      }
    }
  }
}
