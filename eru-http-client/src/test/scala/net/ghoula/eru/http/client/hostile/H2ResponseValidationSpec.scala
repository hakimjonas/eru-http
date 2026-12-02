package net.ghoula.eru.http.client.hostile

import java.nio.ByteBuffer

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.h2.*
import net.ghoula.eru.http.hostile.HostileTestBase

/** RFC 9113 Section 8.3 response-header validation, end to end through `HttpClient`. */
class H2ResponseValidationSpec extends HostileTestBase {

  given EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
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

  private def sendBlock(block: Array[Byte]): Result[HttpError, Response[Bytes]] =
    RawH2Server.withServer { wire =>
      wire.headers(1, block, endStream = true)
    } { handle =>
      HttpClient
        .scoped(HttpClientConfig.default.withTls(TlsConfig.insecure)) { client =>
          for {
            uri <- Uri
              .parse(s"https://localhost:${handle.port}/")
              .mapError(error => HttpError.InvalidUri.apply(error))
            result <- client.send(Request.get(uri)).attempt
          } yield result
        }
        .assertSuccess
    }

  private def send(headers: List[(String, String)]): Result[HttpError, Response[Bytes]] =
    sendBlock(headerBlock(headers))

  /** `:status: 200` plus a literal header whose name keeps uppercase; the HPACK encoder would
    * normalise it to lowercase, so build the block by hand.
    */
  private def uppercaseNameBlock: Array[Byte] = {
    val name = "Content-Type".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
    val value = "text/plain".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)
    val out = new java.io.ByteArrayOutputStream()
    out.write(0x88) // indexed static-table entry 8: :status: 200
    out.write(0x00) // literal without indexing, new name
    out.write(name.length)
    out.write(name)
    out.write(value.length)
    out.write(value)
    out.toByteArray
  }

  private def protocolFailure(
    headers: List[(String, String)],
    expected: String
  ): Unit =
    send(headers) match {
      case Result.Failure(HttpError.ProtocolError(message, _)) =>
        assert(message.toLowerCase.contains(expected.toLowerCase), message)
      case other => fail(s"expected a protocol error containing '$expected', got $other")
    }

  test("a duplicate :status pseudo-header is rejected") {
    requireHostileMode()
    protocolFailure(List((":status", "200"), (":status", "200")), ":status")
  }

  test("a missing :status pseudo-header is rejected") {
    requireHostileMode()
    protocolFailure(List(("content-type", "text/plain")), ":status")
  }

  test("an unknown pseudo-header is rejected") {
    requireHostileMode()
    protocolFailure(List((":status", "200"), (":path", "/")), "pseudo")
  }

  test("a pseudo-header after a regular header is rejected") {
    requireHostileMode()
    protocolFailure(List(("content-type", "text/plain"), (":status", "200")), "pseudo")
  }

  test("an uppercase header name is rejected") {
    requireHostileMode()
    sendBlock(uppercaseNameBlock) match {
      case Result.Failure(HttpError.ProtocolError(message, _)) =>
        assert(message.toLowerCase.contains("uppercase"), message)
      case other => fail(s"expected an uppercase-name protocol error, got $other")
    }
  }
}
