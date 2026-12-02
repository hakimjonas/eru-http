package net.ghoula.eru.http.client

import munit.FunSuite

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.server.*

/** Verifies the client-side response materialization caps.
  *
  * maxResponseBytes bounds the raw body; maxDecompressedBytes bounds the decoded body. The
  * compressed input is deliberately small, so only the decompression cap can reject it.
  */
class ResponseSizeLimitSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try {
      EruRuntime.shared.cleanup()
    } catch {
      case _: Exception => ()
    }
    super.afterAll()
  }

  private def encodingHeader(value: String): Headers =
    Headers.empty.add(HeaderNames.ContentEncoding, value).assertSuccess

  private def run(handler: RequestHandler, config: HttpClientConfig): Result[HttpError, Response[Bytes]] =
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          outcome <- HttpClient.scoped(config) { client =>
            for {
              uri <- Uri
                .parse(s"http://localhost:${address.port}/")
                .mapError(error => HttpError.InvalidUri(error))
              result <- client.send(Request.get(uri)).attempt
            } yield result
          }
        } yield outcome
      }
      .assertSuccess

  private def failure(outcome: Result[HttpError, Response[Bytes]]): HttpError =
    outcome match {
      case Result.Failure(error) => error
      case Result.Success(response) => fail(s"expected a failure, got ${response.status}")
    }

  test("Client - decompressed body over maxDecompressedBytes fails") {
    val compressed = Compression
      .compress(Bytes.fromArray(new Array[Byte](128 * 1024)), ContentEncoding.Gzip)
      .assertSuccess
    val handler: RequestHandler =
      _ => Eru.succeed(Response(StatusCode.Ok, encodingHeader("gzip"), Body.Binary(compressed)))
    val config = HttpClientConfig.default.withMaxDecompressedBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("maxDecompressedBytes"), message)
        assert(message.contains("65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - raw body over maxResponseBytes fails") {
    val raw = Bytes.fromArray(new Array[Byte](128 * 1024))
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Binary(raw)))
    val config = HttpClientConfig.default
      .withAutomaticDecompression(false)
      .withMaxResponseBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("maxResponseBytes"), message)
        assert(message.contains("65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - streamed compressed body over maxDecompressedBytes fails") {
    val compressed = Compression
      .compress(Bytes.fromArray(new Array[Byte](128 * 1024)), ContentEncoding.Gzip)
      .assertSuccess
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response(
          StatusCode.Ok,
          encodingHeader("gzip"),
          Body.Stream(Eru.succeed(ChunkStream.fromBytes(compressed)), None)
        )
      )
    val config = HttpClientConfig.default.withMaxDecompressedBytes(64L * 1024)

    failure(run(handler, config)) match {
      case HttpError.NetworkError(message, _) =>
        assert(message.contains("maxDecompressedBytes"), message)
        assert(message.contains("65536"), message)
      case other => fail(s"expected a network error, got $other")
    }
  }

  test("Client - an oversized interceptor body over maxResponseBytes fails") {
    val oversized = Body.Text("x" * (128 * 1024))
    val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
    val config = HttpClientConfig.default
      .withAutomaticDecompression(false)
      .withMaxResponseBytes(64L * 1024)
    val interceptor: ResponseInterceptor = response => Eru.succeed(response.copy(body = oversized))

    val (sendOutcome, executeOutcome) = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          outcomes <- HttpClient.scoped(config) { client =>
            for {
              uri <- Uri
                .parse(s"http://localhost:${address.port}/")
                .mapError(error => HttpError.InvalidUri(error))
              sendOutcome <- client.withResponseInterceptor(interceptor).send(Request.get(uri)).attempt
              executeOutcome <- client
                .withResponseInterceptor(interceptor)
                .execute[Body, String](Request.get(uri))
                .attempt
            } yield (sendOutcome, executeOutcome)
          }
        } yield outcomes
      }
      .assertSuccess

    def assertOversized[A](label: String, outcome: Result[HttpError, A]): Unit =
      outcome match {
        case Result.Failure(HttpError.NetworkError(message, _)) =>
          assert(message.contains("maxResponseBytes"), s"$label: $message")
          assert(message.contains("65536"), s"$label: $message")
        case other => fail(s"$label: expected a maxResponseBytes failure, got $other")
      }

    assertOversized("send", sendOutcome)
    assertOversized("execute", executeOutcome)
  }
}
