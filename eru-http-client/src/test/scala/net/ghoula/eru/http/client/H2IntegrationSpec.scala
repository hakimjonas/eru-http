package net.ghoula.eru.http.client

import munit.FunSuite

import java.nio.file.Files
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.duration.*

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.TestHelpers.*
import net.ghoula.eru.http.server.*

/** HTTP/2 client integration tests over the library's own TLS + ALPN server.
  *
  * These were pointed at https://httpbin.org, which made CI dependent on a third-party site's
  * availability (a run failed with 503s while httpbin was down). They now run against a local
  * `HttpServer` with the same TLS + ALPN h2 negotiation, so the suite is hermetic and
  * deterministic.
  */
class H2IntegrationSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private val (keystorePath, keystorePassword) = {
    val generated = TestKeystores.generateSelfSignedKeystore()
    sys.addShutdownHook { Files.deleteIfExists(generated._1): Unit }
    generated
  }

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    Files.deleteIfExists(keystorePath): Unit
    super.afterAll()
  }

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri
      .parse(url)
      .mapError(e =>
        HttpError.InvalidRequest(
          InvalidRequest(s"Invalid URI: ${e.reason}", e.rfc)
        )
      )

  private val tlsConfig = TlsConfig.default.copy(
    keyStorePath = Some(keystorePath.toString),
    keyStorePassword = Some(keystorePassword)
  )

  private def serverConfig: HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .withTls(tlsConfig)
      .copy(enableHttp2 = true, acceptorThreads = 1)

  private val httpHandler: RequestHandler = req => {
    val path = req.uri.path
    val bodyE: Eru[HttpError, Body] =
      if req.method == Method.POST then
        BodyDecoder[String]
          .decode(req.body)
          .mapError(HttpError.BodyDecodeError.apply)
          .flatMap(text => Eru.succeed(Body.text(s"""{"echoed": "$text"}""")))
      else if path == "/get" then Eru.succeed(Body.text(s"""{"url": "https://localhost$path"}"""))
      else if path == "/large" then Eru.succeed(Body.text(("x" * 1100) + s"""{"gzipped": true, "path": "$path"}"""))
      else if path == "/huge" then Eru.succeed(Body.text("x" * (128 * 1024)))
      else Eru.succeed(Body.text("ok"))
    bodyE.map(body => Response.ok(body))
  }

  private def withH2Server[A](
    wrapHandler: Middleware = identity
  )(
    body: (String, Int, HttpClientConfig) => Eru[HttpError, A]
  ): Eru[HttpError, A] =
    HttpServer.scoped(serverConfig)(wrapHandler.apply(httpHandler)) { server =>
      server.start.flatMap { address =>
        body(address.host, address.port, HttpClientConfig.default.withTls(TlsConfig.insecure))
      }
    }

  private def clientSend(config: HttpClientConfig, request: Request[Body]): Eru[HttpError, Response[Bytes]] =
    HttpClient.scoped(config) { client => client.send(request) }

  private def streamText(response: Response[Body]): Eru[HttpError, String] =
    response.body match {
      case Body.Stream(chunks, _, _) => chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
      case Body.Binary(bytes, _) => Eru.succeed(bytes.asString(Charset.UTF8))
      case Body.Text(value, _, _) => Eru.succeed(value)
      case Body.Empty => Eru.succeed("")
    }

  test("HTTP/2 - simple GET request with HTTP/2") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/status/200")
        response <- clientSend(clientConfig, Request.get(uri))
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - GET request returning JSON with HTTP/2") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/get")
        response <- clientSend(clientConfig, Request.get(uri))
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")

        val bodyText = response.body.asString(Charset.UTF8)
        assert(bodyText.contains("\"url\""), "Body should contain JSON with url field")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - POST request with body") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/post")
        request <- Request
          .post(uri, Body.Text("hello http2", Some(MediaType.textPlain)))
          .addHeader("Content-Type", "text/plain")
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
        response <- clientSend(clientConfig, request)
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")

        val bodyText = response.body.asString(Charset.UTF8)
        assert(bodyText.contains("hello http2"), "Body should contain echoed data")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - POST with empty Body.Text completes") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/post")
        request <- Request
          .post(uri, Body.Text("", Some(MediaType.textPlain)))
          .addHeader("Content-Type", "text/plain")
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
        response <- clientSend(clientConfig.copy(requestTimeout = 2.seconds), request)
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")
        assertEquals(response.body.asString(Charset.UTF8), """{"echoed": ""}""")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - POST with empty Body.Binary completes") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/post")
        request <- Request
          .post(uri, Body.Binary(Bytes.empty, Some(MediaType.applicationOctetStream)))
          .addHeader("Content-Type", "application/octet-stream")
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
        response <- clientSend(clientConfig.copy(requestTimeout = 2.seconds), request)
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")
        assertEquals(response.body.asString(Charset.UTF8), """{"echoed": ""}""")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - POST with Body.Empty completes") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/post")
        response <- clientSend(
          clientConfig.copy(requestTimeout = 2.seconds),
          Request.post(uri, Body.Empty)
        )
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")
        assertEquals(response.body.asString(Charset.UTF8), """{"echoed": ""}""")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - multiple requests on same connection") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri1 <- parseUri(s"https://$host:$port/status/200")
        uri2 <- parseUri(s"https://$host:$port/get")
        response1 <- clientSend(clientConfig, Request.get(uri1))
        response2 <- clientSend(clientConfig, Request.get(uri2))
      } yield {
        assert(response1.status.isSuccessful, s"Request 1: Expected 2xx, got ${response1.status.value}")
        assert(response2.status.isSuccessful, s"Request 2: Expected 2xx, got ${response2.status.value}")

        assertEquals(response1.version, HttpVersion.HTTP_2_0, "Request 1 should use HTTP/2")
        assertEquals(response2.version, HttpVersion.HTTP_2_0, "Request 2 should use HTTP/2")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - handles compressed response") {
    val testProgram = withH2Server(Middleware.compression()) { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/large")
        response <- clientSend(clientConfig, Request.get(uri))
      } yield {
        assert(response.status.isSuccessful, s"Expected 2xx, got ${response.status.value}")
        assertEquals(response.version, HttpVersion.HTTP_2_0, "Expected HTTP/2 response")

        val bodyText = response.body.asString(Charset.UTF8)
        assert(bodyText.contains("\"gzipped\""), "Body should contain gzipped field")
      }
    }

    testProgram.assertSuccess
  }

  test("HTTP/2 - response body over maxResponseBytes fails before assembly") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/huge")
        outcome <- clientSend(
          clientConfig.withMaxResponseBytes(64L * 1024),
          Request.get(uri)
        ).attempt
      } yield outcome
    }

    testProgram.assertSuccess match {
      case Result.Failure(HttpError.NetworkError(message, _)) =>
        assert(message.contains("maxResponseBytes"), message)
        assert(message.contains("65536"), message)
      case Result.Failure(other) => fail(s"expected a network error, got $other")
      case Result.Success(response) => fail(s"expected the body cap to fail, got ${response.status}")
    }
  }

  test("HTTP/2 - duplicate request headers reach the server in order") {
    val handler: RequestHandler = req => {
      val dup = req.headers.get("X-Dup").map(_.map(_.value)).getOrElse(Nil)
      val tag = req.headers.get("X-Tag").map(_.map(_.value)).getOrElse(Nil)
      Eru.succeed(Response.ok(Body.text(s"${dup.mkString(",")}|${tag.mkString(",")}")))
    }

    val testProgram = HttpServer.scoped(serverConfig)(handler) { server =>
      for {
        address <- server.start
        uri <- parseUri(s"https://${address.host}:${address.port}/dup")
        headers = Headers.empty
          .add("X-Dup", "first")
          .assertSuccess
          .add("X-Dup", "second")
          .assertSuccess
          .add("X-Tag", "alpha")
          .assertSuccess
          .add("X-Tag", "beta")
          .assertSuccess
        request = Request.get(uri).copy(headers = headers)
        response <- clientSend(HttpClientConfig.default.withTls(TlsConfig.insecure), request)
      } yield response
    }

    val response = testProgram.assertSuccess
    assertEquals(response.version, HttpVersion.HTTP_2_0)
    assertEquals(response.body.asString(Charset.UTF8), "first,second|alpha,beta")
  }

  test("HTTP/2 - handler sees Host synthesized from :authority when absent") {
    val handler: RequestHandler = req => {
      val host = req.headers.get("Host").map(_.map(_.value).mkString(",")).getOrElse("missing")
      Eru.succeed(Response.ok(Body.text(host)))
    }

    val testProgram = HttpServer.scoped(serverConfig)(handler) { server =>
      for {
        address <- server.start
        uri <- parseUri(s"https://${address.host}:${address.port}/host")
        response <- clientSend(HttpClientConfig.default.withTls(TlsConfig.insecure), Request.get(uri))
      } yield (response, address)
    }

    val (response, address) = testProgram.assertSuccess
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(response.version, HttpVersion.HTTP_2_0)
    assertEquals(response.body.asString(Charset.UTF8), s"${address.host}:${address.port}")
  }

  test("HTTP/2 - server validates handler responses and answers 500 for invalid ones") {
    val handler: RequestHandler = req =>
      req.uri.path match {
        case "/no-content-body" =>
          Eru.succeed(Response(StatusCode.NoContent, Headers.empty, Body.Text("invalid")))
        case "/created-no-location" =>
          Eru.succeed(Response(StatusCode.Created, Headers.empty, Body.Text("created")))
        case "/valid-created" =>
          Uri
            .parse("/items/1")
            .mapError(HttpError.InvalidUri.apply)
            .flatMap(location =>
              Response
                .created(location, Body.text("created"))
                .mapError(e =>
                  HttpError.InvalidResponse(InvalidResponse(s"invalid 201 response: $e", "RFC 9110 Section 15"))
                )
            )
        case "/valid-no-content" =>
          Eru.succeed(Response.noContent)
        case _ =>
          Eru.succeed(Response.ok(Body.text("ok")))
      }

    val clientConfig = HttpClientConfig.default.withTls(TlsConfig.insecure)
    val testProgram = HttpServer.scoped(serverConfig)(handler) { server =>
      for {
        address <- server.start
        base = s"https://${address.host}:${address.port}"
        invalidNoContentUri <- parseUri(s"$base/no-content-body")
        invalidNoContent <- clientSend(clientConfig, Request.get(invalidNoContentUri))
        missingLocationUri <- parseUri(s"$base/created-no-location")
        missingLocation <- clientSend(clientConfig, Request.get(missingLocationUri))
        validCreatedUri <- parseUri(s"$base/valid-created")
        validCreated <- clientSend(clientConfig, Request.get(validCreatedUri))
        validNoContentUri <- parseUri(s"$base/valid-no-content")
        validNoContent <- clientSend(clientConfig, Request.get(validNoContentUri))
      } yield (invalidNoContent, missingLocation, validCreated, validNoContent)
    }

    val (invalidNoContent, missingLocation, validCreated, validNoContent) = testProgram.assertSuccess

    assertEquals(invalidNoContent.status, StatusCode.InternalServerError)
    assertEquals(invalidNoContent.version, HttpVersion.HTTP_2_0)
    assertEquals(invalidNoContent.body.asString(Charset.UTF8), "Internal Server Error")

    assertEquals(missingLocation.status, StatusCode.InternalServerError)
    assertEquals(missingLocation.version, HttpVersion.HTTP_2_0)
    assertEquals(missingLocation.body.asString(Charset.UTF8), "Internal Server Error")

    assertEquals(validCreated.status, StatusCode.Created)
    assertEquals(validCreated.version, HttpVersion.HTTP_2_0)
    assertEquals(validCreated.headers.getFirst(HeaderNames.Location).map(_.value), Some("/items/1"))
    assertEquals(validCreated.body.asString(Charset.UTF8), "created")

    assertEquals(validNoContent.status, StatusCode.NoContent)
    assertEquals(validNoContent.version, HttpVersion.HTTP_2_0)
    assertEquals(validNoContent.body.asString(Charset.UTF8), "")
  }

  test("HTTP/2 - scoped streaming GET, POST, and large in-memory responses deliver Body.Stream") {
    val largeChunkCount = new AtomicInteger(0)
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        getUri <- parseUri(s"https://$host:$port/get")
        postUri <- parseUri(s"https://$host:$port/post")
        hugeUri <- parseUri(s"https://$host:$port/huge")
        outcome <- HttpClient.scoped(clientConfig.withMaxConnections(1)) { client =>
          for {
            getResponse <- client.withStreamingResponse(Request.get(getUri)) { response =>
              assertEquals(response.version, HttpVersion.HTTP_2_0)
              response.body match {
                case streamBody: Body.Stream =>
                  assertEquals(streamBody.contentLength, None)
                  streamText(response)
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            postRequest <- Request
              .post(postUri, Body.text("hello h2", MediaType.textPlain))
              .addHeader("Content-Type", "text/plain")
              .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
            postResponse <- client.withStreamingResponse(postRequest) { response =>
              assertEquals(response.version, HttpVersion.HTTP_2_0)
              response.body match {
                case streamBody: Body.Stream =>
                  assertEquals(streamBody.contentLength, None)
                  streamText(response)
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            hugeResponse <- client.withStreamingResponse(Request.get(hugeUri)) { response =>
              assertEquals(response.version, HttpVersion.HTTP_2_0)
              response.body match {
                case streamBody: Body.Stream =>
                  assertEquals(streamBody.contentLength, None)
                  streamBody.chunks.flatMap { stream =>
                    def loop(current: ChunkStream, acc: String, count: Int): Eru[HttpError, (String, Int)] =
                      current.pull.flatMap {
                        case None => Eru.succeed((acc, count))
                        case Some((chunk, rest)) =>
                          loop(rest, acc + chunk.asString(Charset.UTF8), count + 1)
                      }
                    loop(stream, "", 0).map { case (body, count) =>
                      largeChunkCount.set(count)
                      body
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
          } yield (getResponse, postResponse, hugeResponse)
        }
      } yield outcome
    }

    val (getBody, postBody, hugeBody) = testProgram.assertSuccess
    assert(getBody.contains("\"url\""), getBody)
    assert(postBody.contains("hello h2"), postBody)
    assertEquals(hugeBody, "x" * (128 * 1024))
    assert(largeChunkCount.get() > 1, s"expected multiple streamed chunks, got ${largeChunkCount.get()}")
  }

  test("HTTP/2 - scoped streaming maps bodyless HEAD, 204, and 304 responses to Body.Empty") {
    val handler: RequestHandler = req =>
      req.uri.path match {
        case "/head" => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Empty))
        case "/no-content" => Eru.succeed(Response.noContent)
        case "/not-modified" => Eru.succeed(Response(StatusCode.NotModified, Headers.empty, Body.Empty))
        case _ => Eru.succeed(Response.ok(Body.text("ok")))
      }

    val testProgram = HttpServer.scoped(serverConfig)(handler) { server =>
      for {
        address <- server.start
        base = s"https://${address.host}:${address.port}"
        headUri <- parseUri(s"$base/head")
        noContentUri <- parseUri(s"$base/no-content")
        notModifiedUri <- parseUri(s"$base/not-modified")
        okUri <- parseUri(s"$base/ok")
        outcome <- HttpClient.scoped(HttpClientConfig.default.withTls(TlsConfig.insecure).withMaxConnections(1)) {
          client =>
            def bodyKind(request: Request[Body]): Eru[HttpError, String] =
              client.withStreamingResponse(request) { response =>
                assertEquals(response.version, HttpVersion.HTTP_2_0)
                response.body match {
                  case Body.Empty => Eru.succeed("Empty")
                  case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Empty, got $other", "test"))
                }
              }
            for {
              head <- bodyKind(Request[Body](Method.HEAD, headUri, Headers.empty, Body.Empty))
              noContent <- bodyKind(Request.get(noContentUri))
              notModified <- bodyKind(Request.get(notModifiedUri))
              ok <- client.withStreamingResponse(Request.get(okUri)) { response => streamText(response) }
            } yield (head, noContent, notModified, ok)
        }
      } yield outcome
    }

    assertEquals(testProgram.assertSuccess, ("Empty", "Empty", "Empty", "ok"))
  }

  test("HTTP/2 - scoped streaming decompresses a compressed response and strips encoding headers") {
    val testProgram = withH2Server(Middleware.compression()) { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/large")
        outcome <- HttpClient.scoped(clientConfig) { client =>
          client.withStreamingResponse(Request.get(uri)) { response =>
            assertEquals(response.version, HttpVersion.HTTP_2_0)
            assertEquals(response.headers.getFirst(HeaderNames.ContentEncoding).map(_.value), None)
            assertEquals(response.headers.getFirst(HeaderNames.ContentLength).map(_.value), None)
            response.body match {
              case streamBody: Body.Stream =>
                assertEquals(streamBody.contentLength, None)
                streamText(response)
              case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
            }
          }
        }
      } yield outcome
    }

    val body = testProgram.assertSuccess
    assert(body.contains("\"gzipped\": true"), body)
  }

  test("HTTP/2 - request and response interceptors run once and see the scoped stream") {
    val requestCalls = new AtomicInteger(0)
    val responseCalls = new AtomicInteger(0)
    val seenHeader = new AtomicReference[Option[String]](None)
    val seenKind = new AtomicReference[String]("")
    val seenLength = new AtomicReference[Option[Long]](Some(-1L))

    val handler: RequestHandler = req => {
      seenHeader.set(req.headers.getFirst("X-H2-Intercepted").map(_.value))
      Eru.succeed(Response.ok(Body.text("intercepted")))
    }
    val requestInterceptor: RequestInterceptor = request => {
      requestCalls.incrementAndGet(): Unit
      request
        .addHeader("X-H2-Intercepted", "yes")
        .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
    }
    val responseInterceptor: ResponseInterceptor = response => {
      responseCalls.incrementAndGet(): Unit
      seenKind.set(response.body.getClass.getSimpleName)
      seenLength.set(response.body match {
        case streamBody: Body.Stream => streamBody.contentLength
        case _ => None
      })
      Eru.succeed(response)
    }

    val testProgram = HttpServer.scoped(serverConfig)(handler) { server =>
      for {
        address <- server.start
        uri <- parseUri(s"https://${address.host}:${address.port}/intercept")
        outcome <- HttpClient.scoped(HttpClientConfig.default.withTls(TlsConfig.insecure)) { client =>
          client
            .withRequestInterceptor(requestInterceptor)
            .withResponseInterceptor(responseInterceptor)
            .withStreamingResponse(Request.get(uri)) { response => streamText(response) }
        }
      } yield outcome
    }

    assertEquals(testProgram.assertSuccess, "intercepted")
    assertEquals(requestCalls.get(), 1)
    assertEquals(responseCalls.get(), 1)
    assertEquals(seenHeader.get(), Some("yes"))
    assertEquals(seenKind.get(), "Stream")
    assertEquals(seenLength.get(), None)
  }

  test("HTTP/2 - whole-body send and execute remain unchanged alongside scoped streaming") {
    val testProgram = withH2Server() { (host, port, clientConfig) =>
      for {
        uri <- parseUri(s"https://$host:$port/get")
        outcome <- HttpClient.scoped(clientConfig.withMaxConnections(1)) { client =>
          for {
            streamed <- client.withStreamingResponse(Request.get(uri)) { response => streamText(response) }
            sent <- client.send(Request.get(uri))
            executed <- client.execute[Body, String](Request.get(uri))
          } yield (streamed, sent, executed)
        }
      } yield outcome
    }

    val (streamed, sent, executed) = testProgram.assertSuccess
    assert(streamed.contains("\"url\""), streamed)
    assertEquals(sent.status, StatusCode.Ok)
    assertEquals(sent.version, HttpVersion.HTTP_2_0)
    assert(sent.body.asString(Charset.UTF8).contains("\"url\""))
    assertEquals(executed.status, StatusCode.Ok)
    assertEquals(executed.version, HttpVersion.HTTP_2_0)
    assert(executed.body.contains("\"url\""), executed.body)
  }

  test("HTTP/2 - large request and response header blocks split across HEADERS and CONTINUATION") {
    val largeValue = "~" * (24 * 1024)

    val handler: RequestHandler = req => {
      val received = req.headers.getFirst("x-large-request").map(_.value)
      val bodyText = if received.contains(largeValue) then "matched" else "mismatch"
      Response
        .ok(Body.text(bodyText))
        .addHeader("x-large-response", largeValue)
        .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
    }

    val testProgram = HttpServer.scoped(serverConfig)(handler) { server =>
      for {
        address <- server.start
        uri <- parseUri(s"https://${address.host}:${address.port}/large-headers")
        headers <- Headers.empty
          .add("x-large-request", largeValue)
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Header error: $e", "RFC 9110")))
        request = Request.get(uri).copy(headers = headers)
        response <- clientSend(HttpClientConfig.default.withTls(TlsConfig.insecure), request)
      } yield response
    }

    val response = testProgram.assertSuccess
    assertEquals(response.version, HttpVersion.HTTP_2_0)
    assertEquals(response.status.value, 200)
    assertEquals(response.body.asString(Charset.UTF8), "matched")
    assertEquals(response.headers.getFirst("x-large-response").map(_.value), Some(largeValue))
  }
}
