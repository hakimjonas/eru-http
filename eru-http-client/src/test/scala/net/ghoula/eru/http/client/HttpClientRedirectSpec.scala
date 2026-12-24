package net.ghoula.eru.http.client

import munit.FunSuite

import java.util.concurrent.atomic.AtomicReference

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.server.{HttpServer, HttpServerConfig, RequestHandler}

import TestHelpers.*

class HttpClientRedirectSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try {
      EruRuntime.shared.cleanup()
    } catch {
      case _: Exception => ()
    }
    super.afterAll()
  }

  private val contentHeaderNames = List(
    "content-length",
    "content-type",
    "content-encoding",
    "transfer-encoding",
    "content-language",
    "content-location",
    "content-range",
    "content-md5",
    "content-disposition"
  )

  private val contentHeaders = List(
    HeaderNames.ContentEncoding -> "identity",
    HeaderNames.ContentLanguage -> "en",
    HeaderNames.ContentLocation -> "/source",
    HeaderNames.ContentRange -> "bytes 0-11/12",
    HeaderNames.ContentMD5 -> "aGVsbG8=",
    HeaderNames.ContentDisposition -> "inline"
  )

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri
      .parse(url)
      .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid URI: ${e.reason}", e.rfc)))

  private def addHeaders(
    request: Request[Body],
    headers: List[(String, String)]
  ): Eru[HttpError, Request[Body]] =
    headers.foldLeft(Eru.succeed(request): Eru[HttpError, Request[Body]]) { case (acc, (name, value)) =>
      acc.flatMap(req =>
        req
          .addHeader(name, value)
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110")))
      )
    }

  private def summarize(req: Request[Body]): String = {
    val bodyText = req.body match {
      case Body.Empty => ""
      case Body.Text(text, _, _) => text
      case Body.Binary(bytes, _) => bytes.asString(Charset.UTF8)
      case Body.Stream(_, _, _) => "<stream>"
    }

    val contentFields = List(
      "content-length" -> HeaderNames.ContentLength,
      "content-type" -> HeaderNames.ContentType,
      "content-encoding" -> HeaderNames.ContentEncoding,
      "transfer-encoding" -> HeaderNames.TransferEncoding,
      "content-language" -> HeaderNames.ContentLanguage,
      "content-location" -> HeaderNames.ContentLocation,
      "content-range" -> HeaderNames.ContentRange,
      "content-md5" -> HeaderNames.ContentMD5,
      "content-disposition" -> HeaderNames.ContentDisposition
    )

    val preservedFields = List(
      "authorization" -> HeaderNames.Authorization,
      "proxy-authorization" -> HeaderNames.ProxyAuthorization,
      "cookie" -> HeaderNames.Cookie,
      "x-custom" -> "X-Custom",
      "accept" -> HeaderNames.Accept,
      "host" -> HeaderNames.Host
    )

    def render(fields: List[(String, String)]): String =
      fields.map { case (label, name) =>
        val value = req.headers.getFirst(name).map(_.value).getOrElse("absent")
        s"$label=$value"
      }
        .mkString(";")

    s"method=${req.method.value};body=$bodyText;content=${render(contentFields)};preserved=${render(preservedFields)}"
  }

  private def redirectHandler(
    status: StatusCode,
    target: String,
    observed: AtomicReference[String]
  ): RequestHandler = req =>
    req.uri.path match {
      case "/start" =>
        Response[Body](status = status, headers = Headers.empty, body = Body.Empty)
          .withLocation(Uri.parse(target).unsafeRunSync())
          .mapError(e => HttpError.InvalidResponse(InvalidResponse(s"Invalid Location: $e", "RFC 9110")))
      case "/final" =>
        val summary = summarize(req)
        observed.set(summary)
        if req.method == Method.HEAD then Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Empty))
        else Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text(summary)))
      case _ =>
        Eru.succeed(Response(StatusCode.NotFound, Headers.empty, Body.text("Not Found")))
    }

  private def scopedSameOrigin[A](status: StatusCode, observed: AtomicReference[String])(
    use: Uri => Eru[HttpError, A]
  ): A = {
    val handler = redirectHandler(status, "/final", observed)
    HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          uri <- parseUri(s"http://localhost:${address.port}/start")
          result <- use(uri)
        } yield result
      }
      .assertSuccess
  }

  private def assertNoContentHeaders(summary: String): Unit =
    contentHeaderNames.foreach { name =>
      assert(summary.contains(s"$name=absent"), s"expected $name=absent at target, got: $summary")
    }

  test("HttpClient - 303 on POST becomes a bodyless GET with content headers removed (same-origin)") {
    val observed = new AtomicReference[String]("")
    val response = scopedSameOrigin(StatusCode.SeeOther, observed) { uri =>
      for {
        request <- addHeaders(
          Request.post(uri, Body.text("post-payload", MediaType.textPlain)),
          contentHeaders ++ List(
            HeaderNames.Authorization -> "Bearer keepme",
            HeaderNames.ProxyAuthorization -> "Basic abc",
            HeaderNames.Cookie -> "session=abc",
            "X-Custom" -> "kept",
            HeaderNames.Accept -> "text/plain"
          )
        )
        response <- HttpClient.scoped(_.send(request))
      } yield response
    }

    val summary = response.body.asString(Charset.UTF8)
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(summary, observed.get())
    assert(summary.startsWith("method=GET;body=;"), s"expected bodyless GET at target, got: $summary")
    assertNoContentHeaders(summary)
    assert(summary.contains("authorization=Bearer keepme"), s"same-origin Authorization lost: $summary")
    assert(summary.contains("proxy-authorization=Basic abc"), s"same-origin Proxy-Authorization lost: $summary")
    assert(summary.contains("cookie=session=abc"), s"same-origin Cookie lost: $summary")
    assert(summary.contains("x-custom=kept"), s"custom header lost: $summary")
    assert(summary.contains("accept=text/plain"), s"Accept header lost: $summary")
    assert(summary.contains("host=localhost:"), s"Host not regenerated from target URI: $summary")
  }

  test("HttpClient - 303 on PUT becomes a bodyless GET with content headers removed (same-origin)") {
    val observed = new AtomicReference[String]("")
    val response = scopedSameOrigin(StatusCode.SeeOther, observed) { uri =>
      for {
        request <- addHeaders(
          Request.put(uri, Body.text("put-payload", MediaType.textPlain)),
          List(HeaderNames.ContentEncoding -> "identity", "X-Custom" -> "kept")
        )
        response <- HttpClient.scoped(_.send(request))
      } yield response
    }

    val summary = response.body.asString(Charset.UTF8)
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(summary, observed.get())
    assert(summary.startsWith("method=GET;body=;"), s"expected bodyless GET after PUT 303, got: $summary")
    assertNoContentHeaders(summary)
    assert(summary.contains("x-custom=kept"), s"custom header lost: $summary")
  }

  test("HttpClient - 303 on POST across origins sends a bodyless GET without credentials or content headers") {
    val target = TestHttpServer.echoWithHeaders()
    val redirector = TestHttpServer.create(handler =
      (_, _) =>
        TestHttpServer.ResponseConfig(
          redirectTo = Some(target.url("/final")),
          redirectStatus = StatusCode.SeeOther
        )
    )

    try {
      val (status, echoed) = HttpClient
        .scoped(HttpClientConfig.default) { client =>
          for {
            uri <- parseUri(redirector.url("/start"))
            request <- addHeaders(
              Request.post(uri, Body.text("post-payload", MediaType.textPlain)),
              contentHeaders ++ List(
                HeaderNames.Authorization -> "Bearer secret",
                HeaderNames.ProxyAuthorization -> "Basic abc",
                HeaderNames.Cookie -> "session=abc",
                "X-Custom" -> "kept",
                HeaderNames.Accept -> "text/plain"
              )
            )
            response <- client.send(request)
          } yield (response.status, response.body.asString(Charset.UTF8))
        }
        .assertSuccess

      assertEquals(status, StatusCode.Ok)
      assert(echoed.contains(""""method":"GET""""), s"expected GET at cross-origin target, got: $echoed")
      assert(!echoed.contains(""""body""""), s"request body replayed cross-origin on 303: $echoed")
      contentHeaderNames.foreach { name =>
        assert(!echoed.contains(s""""$name""""), s"$name leaked to cross-origin 303 target: $echoed")
      }
      List("authorization", "proxy-authorization", "cookie").foreach { name =>
        assert(!echoed.contains(s""""$name""""), s"credential $name leaked cross-origin on 303: $echoed")
      }
      assert(echoed.contains(""""x-custom":"kept""""), s"custom header lost on cross-origin 303: $echoed")
      assert(echoed.contains(""""accept":"text/plain""""), s"Accept header lost on cross-origin 303: $echoed")
      assert(
        echoed.contains(s""""host":"localhost:${target.port}""""),
        s"Host not regenerated from cross-origin target URI: $echoed"
      )
    } finally {
      redirector.shutdown()
      target.shutdown()
    }
  }

  test("HttpClient - 303 on GET keeps GET with no body") {
    val observed = new AtomicReference[String]("")
    val response = scopedSameOrigin(StatusCode.SeeOther, observed) { uri =>
      for {
        request <- addHeaders(Request.get(uri), List("X-Custom" -> "kept"))
        response <- HttpClient.scoped(_.send(request))
      } yield response
    }

    val summary = response.body.asString(Charset.UTF8)
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(summary, observed.get())
    assert(summary.startsWith("method=GET;body=;"), s"expected bodyless GET after GET 303, got: $summary")
    assertNoContentHeaders(summary)
    assert(summary.contains("x-custom=kept"), s"custom header lost: $summary")
  }

  test("HttpClient - 303 on HEAD keeps HEAD with no body") {
    val observed = new AtomicReference[String]("")
    val response = scopedSameOrigin(StatusCode.SeeOther, observed) { uri =>
      for {
        request <- addHeaders(
          Request[Body](Method.HEAD, uri, Headers.empty, Body.Empty),
          List("X-Custom" -> "kept")
        )
        response <- HttpClient.scoped(_.send(request))
      } yield response
    }

    assertEquals(response.status, StatusCode.Ok)
    val summary = observed.get()
    assert(summary.startsWith("method=HEAD;body=;"), s"expected bodyless HEAD after HEAD 303, got: $summary")
    assertNoContentHeaders(summary)
    assert(summary.contains("x-custom=kept"), s"custom header lost: $summary")
  }

  test("HttpClient - 307 on POST replays method and body") {
    val observed = new AtomicReference[String]("")
    val response = scopedSameOrigin(StatusCode.TemporaryRedirect, observed) { uri =>
      for {
        request <- addHeaders(
          Request.post(uri, Body.text("post-payload", MediaType.textPlain)),
          List("X-Custom" -> "kept")
        )
        response <- HttpClient.scoped(_.send(request))
      } yield response
    }

    val summary = response.body.asString(Charset.UTF8)
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(summary, observed.get())
    assert(summary.startsWith("method=POST;body=post-payload;"), s"307 did not replay POST body: $summary")
    assert(summary.contains("content-length=12"), s"307 did not replay Content-Length: $summary")
    assert(summary.contains("content-type=text/plain"), s"307 did not replay Content-Type: $summary")
    assert(summary.contains("x-custom=kept"), s"custom header lost on 307: $summary")
  }

  test("HttpClient - 308 on POST replays method and body") {
    val observed = new AtomicReference[String]("")
    val response = scopedSameOrigin(StatusCode.PermanentRedirect, observed) { uri =>
      for {
        request <- addHeaders(
          Request.post(uri, Body.text("post-payload", MediaType.textPlain)),
          List("X-Custom" -> "kept")
        )
        response <- HttpClient.scoped(_.send(request))
      } yield response
    }

    val summary = response.body.asString(Charset.UTF8)
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(summary, observed.get())
    assert(summary.startsWith("method=POST;body=post-payload;"), s"308 did not replay POST body: $summary")
    assert(summary.contains("content-length=12"), s"308 did not replay Content-Length: $summary")
    assert(summary.contains("content-type=text/plain"), s"308 did not replay Content-Type: $summary")
    assert(summary.contains("x-custom=kept"), s"custom header lost on 308: $summary")
  }
}
