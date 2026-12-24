package net.ghoula.eru.http

import munit.FunSuite

import net.ghoula.eru.*

import TestHelpers.*

class CoreTypesSpec extends FunSuite {

  test("Method properties are correct") {
    assert(Method.GET.isSafe)
    assert(Method.GET.isIdempotent)
    assert(Method.GET.isCacheable)
    assert(!Method.GET.allowsRequestBody)

    assert(!Method.POST.isSafe)
    assert(!Method.POST.isIdempotent)
    // RFC 9111 Section 3: POST responses are cacheable only with explicit freshness information,
    // so a method-only predicate cannot claim them as cacheable BY DEFAULT.
    assert(!Method.POST.isCacheable)
    assert(Method.POST.allowsRequestBody)

    assert(!Method.PUT.isSafe)
    assert(Method.PUT.isIdempotent)
    assert(!Method.PUT.isCacheable)
    assert(Method.PUT.allowsRequestBody)
  }

  test("QUERY method semantics per RFC 10008") {
    assert(Method.QUERY.isSafe, "QUERY is safe (RFC 10008 Section 2)")
    assert(Method.QUERY.isIdempotent, "QUERY is idempotent (RFC 10008 Section 2, IANA Table 2)")
    assert(Method.QUERY.isCacheable, "QUERY responses are cacheable (RFC 10008 Section 2.7)")
    assert(Method.QUERY.allowsRequestBody, "QUERY carries the query as request content")
    assertEquals(Method.QUERY.value, "QUERY")
  }

  test("Request.query builds a QUERY request whose body validates") {
    val uri = Uri.parse("http://example.com/search").assertSuccess
    val body = Body.text("query body", MediaType.textPlain)
    val request = Request
      .query(uri, body)
      .addHeader(HeaderNames.Host, "example.com")
      .assertSuccess
      .addHeader(HeaderNames.ContentType, "text/plain")
      .assertSuccess
    assertEquals(request.method, Method.QUERY)
    assertEquals(request.uri, uri)
    assertEquals(request.body, body)
    request.validate.assertSuccess
    Request
      .query(uri, Body.Empty)
      .addHeader(HeaderNames.Host, "example.com")
      .assertSuccess
      .addHeader(HeaderNames.ContentType, "text/plain")
      .assertSuccess
      .validate
      .assertSuccess
  }

  test("QUERY without a Content-Type header is invalid (RFC 10008 Section 2)") {
    val uri = Uri.parse("http://example.com/search").assertSuccess
    val request = Request
      .query(uri, Body.text("q"))
      .addHeader(HeaderNames.Host, "example.com")
      .assertSuccess
    val error = request.validate.assertFailure
    assert(error.reason.contains("Content-Type"), s"expected Content-Type requirement, got: ${error.reason}")
    assertEquals(error.rfc, "RFC 10008 Section 2")
  }

  test("Request attributes: typed channel round-trips, composes, and survives copy") {
    val traceKey = AttributeKey[String]("melian-trace-id")
    val depthKey = AttributeKey[Int]("melian-depth")

    val request = Request
      .get(Uri.https("example.com"))
      .withAttribute(traceKey, "abc-123")
      .withAttribute(depthKey, 7)

    assertEquals(request.attribute(traceKey), Some("abc-123"))
    assertEquals(request.attribute(depthKey), Some(7))

    // Attributes survive copy and the with* builders.
    val moved = request.withUri(Uri.https("other.example.com")).withMethod(Method.POST)
    assertEquals(moved.attribute(traceKey), Some("abc-123"))

    // Same name, different type: a different key, no collision.
    assertEquals(request.attribute(AttributeKey[Int]("melian-trace-id")), None)

    // Key equality is by (name, runtime class), not identity.
    assertEquals(AttributeKey[String]("melian-trace-id"), traceKey)

    // Re-attaching replaces.
    assertEquals(request.withAttribute(traceKey, "zzz").attribute(traceKey), Some("zzz"))

    // Client-constructed requests carry no client address and no attributes.
    assertEquals(request.clientAddress, None)
    assertEquals(Request.get(Uri.https("example.com")).attributes, Map.empty)
  }

  test("StatusCode categorization works") {
    assert(StatusCode.Continue.isInformational)
    assert(!StatusCode.Continue.isSuccessful)

    assert(StatusCode.Ok.isSuccessful)
    assert(!StatusCode.Ok.isError)

    assert(StatusCode.MovedPermanently.isRedirection)
    assert(!StatusCode.MovedPermanently.isError)

    assert(StatusCode.NotFound.isClientError)
    assert(StatusCode.NotFound.isError)

    assert(StatusCode.InternalServerError.isServerError)
    assert(StatusCode.InternalServerError.isError)
    assert(StatusCode.InternalServerError.isRetryable)
  }

  test("StatusCode required headers") {
    val created = StatusCode.Created.requiredHeaders
    assert(created.contains("Location"))

    val methodNotAllowed = StatusCode.MethodNotAllowed.requiredHeaders
    assert(methodNotAllowed.contains("Allow"))

    val unauthorized = StatusCode.Unauthorized.requiredHeaders
    assert(unauthorized.contains("WWW-Authenticate"))

    // RFC 9110 Section 15.5.15: a 426 MUST include Upgrade, mirroring 405 → Allow.
    val upgradeRequired = StatusCode.UpgradeRequired.requiredHeaders
    assert(upgradeRequired.contains("Upgrade"))
  }

  test("StatusCode registry covers the IANA HTTP status code registry") {
    val expected: Map[Int, String] = Map(
      100 -> "Continue",
      101 -> "Switching Protocols",
      102 -> "Processing",
      103 -> "Early Hints",
      200 -> "OK",
      201 -> "Created",
      202 -> "Accepted",
      203 -> "Non-Authoritative Information",
      204 -> "No Content",
      205 -> "Reset Content",
      206 -> "Partial Content",
      207 -> "Multi-Status",
      208 -> "Already Reported",
      226 -> "IM Used",
      300 -> "Multiple Choices",
      301 -> "Moved Permanently",
      302 -> "Found",
      303 -> "See Other",
      304 -> "Not Modified",
      305 -> "Use Proxy",
      307 -> "Temporary Redirect",
      308 -> "Permanent Redirect",
      400 -> "Bad Request",
      401 -> "Unauthorized",
      402 -> "Payment Required",
      403 -> "Forbidden",
      404 -> "Not Found",
      405 -> "Method Not Allowed",
      406 -> "Not Acceptable",
      407 -> "Proxy Authentication Required",
      408 -> "Request Timeout",
      409 -> "Conflict",
      410 -> "Gone",
      411 -> "Length Required",
      412 -> "Precondition Failed",
      413 -> "Content Too Large",
      414 -> "URI Too Long",
      415 -> "Unsupported Media Type",
      416 -> "Range Not Satisfiable",
      417 -> "Expectation Failed",
      418 -> "I'm a teapot",
      421 -> "Misdirected Request",
      422 -> "Unprocessable Content",
      423 -> "Locked",
      424 -> "Failed Dependency",
      425 -> "Too Early",
      426 -> "Upgrade Required",
      428 -> "Precondition Required",
      429 -> "Too Many Requests",
      431 -> "Request Header Fields Too Large",
      451 -> "Unavailable For Legal Reasons",
      500 -> "Internal Server Error",
      501 -> "Not Implemented",
      502 -> "Bad Gateway",
      503 -> "Service Unavailable",
      504 -> "Gateway Timeout",
      505 -> "HTTP Version Not Supported",
      506 -> "Variant Also Negotiates",
      507 -> "Insufficient Storage",
      508 -> "Loop Detected",
      510 -> "Not Extended",
      511 -> "Network Authentication Required"
    )

    expected.foreach { (code, phrase) =>
      val sc = StatusCode(code).assertSuccess
      assertEquals(sc.value, code)
      assertEquals(sc.reasonPhrase, phrase, s"reason phrase for $code")
    }

    // The three the frameworks were forced to derive by hand.
    assertEquals(StatusCode.NotAcceptable.value, 406)
    assertEquals(StatusCode.UnprocessableContent.value, 422)
    assertEquals(StatusCode.UpgradeRequired.value, 426)

    // RFC 9110 Section 15.3.6: a 205 cannot contain content.
    assert(!StatusCode.ResetContent.allowsResponseBody)
    // Unregistered codes stay constructible and render a generic phrase.
    assertEquals(StatusCode(599).assertSuccess.reasonPhrase, "Status 599")
  }

  test("Response.tooManyRequests renders delay-seconds and validates the delay") {
    val resp =
      Response.tooManyRequests(java.time.Duration.ofSeconds(30), Body.text("slow down")).assertSuccess
    assertEquals(resp.status, StatusCode.TooManyRequests)
    assertEquals(resp.headers.getFirst(HeaderNames.RetryAfter).map(_.value), Some("30"))
    resp.validate.assertSuccess

    // Sub-second precision truncates to whole seconds.
    val truncated = Response.tooManyRequests(java.time.Duration.ofMillis(1500), Body.Empty).assertSuccess
    assertEquals(truncated.headers.getFirst(HeaderNames.RetryAfter).map(_.value), Some("1"))

    // RFC 9110 Section 14.2: delay-seconds is non-negative.
    val negative = Response.tooManyRequests(java.time.Duration.ofSeconds(-5), Body.Empty).assertFailure
    negative match {
      case e: HeaderValue.InvalidHeaderValue => assert(e.reason.contains("cannot be negative"))
      case other => fail(s"expected InvalidHeaderValue, got: $other")
    }

    // The HTTP-date overload answers with an IMF-fixdate.
    val dated =
      Response.tooManyRequests(java.time.Instant.parse("2026-09-03T12:00:00Z"), Body.Empty).assertSuccess
    assertEquals(
      dated.headers.getFirst(HeaderNames.RetryAfter).map(_.value),
      Some("Thu, 03 Sep 2026 12:00:00 GMT")
    )
  }

  test("HeaderName accepts ASCII tokens and rejects non-ASCII letters") {
    assert(HeaderName.parse("X-Test").isSuccess)
    assert(HeaderName.parse("x_test").isSuccess)
    assert(HeaderName.parse("X-é").isFailure)
    assert(HeaderName.parse("X-世界").isFailure)
  }

  test("Headers are case-insensitive") {
    val headers = (for {
      h1 <- Headers.empty.add("Content-Type", "text/plain")
      h2 <- h1.add("content-type", "text/html")
    } yield h2).assertSuccess

    val values = headers.get("CONTENT-TYPE")
    assert(values.isDefined)
    assertEquals(values.get.size, 2)
    assertEquals(values.get.map(_.value), List("text/plain", "text/html"))
  }

  test("Uri construction and manipulation") {
    val uri = (for {
      u1 <- Uri.https("api.example.com", None, "/users").withQueryParam("page", "1")
      u2 <- u1.withQueryParam("limit", "10")
    } yield u2).assertSuccess

    assertEquals(uri.scheme, Some("https"))
    assertEquals(uri.host, Some("api.example.com"))
    assertEquals(uri.port, Some(Port.HTTPS))
    assertEquals(uri.path, "/users")
    assert(uri.query.isDefined)
    assert(uri.value.contains("page=1"))
    assert(uri.value.contains("limit=10"))
  }

  test("Uri path building") {
    val uri = (for {
      u1 <- Uri.https("api.example.com") / "users"
      u2 <- u1 / "123"
      u3 <- u2 / "profile"
    } yield u3).assertSuccess

    assertEquals(uri.path, "/users/123/profile")
  }

  test("MediaType parsing and matching") {
    val parsed = MediaType.parse("application/json; charset=utf-8")
    assert(parsed.isSuccess)

    val mediaType = parsed.assertSuccess
    assertEquals(mediaType.mainType, "application")
    assertEquals(mediaType.subType, "json")
    assertEquals(mediaType.charset, Some("utf-8"))
    assert(mediaType.isJson)
  }

  test("MediaType wildcard matching") {
    val json = MediaType.applicationJson
    assert(json.matches(MediaType.any))
    assert(json.matches(MediaType("application", "*")))
    assert(json.matches(MediaType.applicationJson))
    assert(!json.matches(MediaType.textHtml))
  }

  test("Request validation - GET with body should fail") {
    val request = Request
      .get(Uri.https("example.com"))
      .withBody("should not have body")

    val error = request.validate.assertFailure
    assert(error.reason.contains("does not allow a request body"))
  }

  test("Request validation - missing Host header in HTTP/1.1") {
    val request = Request(
      Method.GET,
      Uri.https("example.com"),
      Headers.empty,
      Body.Empty,
      HttpVersion.HTTP_1_1
    )

    val error = request.validate.assertFailure
    val hasHost = error.reason.contains("Host header is required")
    assert(hasHost)
  }

  test("Request builder methods") {
    val request = (for {
      r1 <- Request.post(Uri.https("api.example.com"), Body.Text("body")).withContentType(MediaType.applicationJson)
      r2 <- r1.withBearerToken("secret-token")
      r3 <- r2.addHeader("X-Custom", "value")
    } yield r3).assertSuccess

    val contentType = request.headers.getFirst(HeaderNames.ContentType).map(_.value)
    assertEquals(contentType, Some("application/json"))
    val authHeader = request.headers.getFirst(HeaderNames.Authorization).map(_.value)
    assertEquals(authHeader, Some("Bearer secret-token"))
    val customHeader = request.headers.getFirst("X-Custom").map(_.value)
    assertEquals(customHeader, Some("value"))
  }

  test("Response validation - 201 Created requires Location") {
    val response = Response(StatusCode.Created, Headers.empty, Body.Text("created"))

    val error = response.validate.assertFailure
    val hasLocation = error.reason.contains("requires headers: Location")
    assert(hasLocation)
  }

  test("Response builder methods") {
    val response = (for {
      r1 <- Response.ok(Body.Text("body")).withContentType(MediaType.applicationJson)
      r2 <- r1.withCacheControlString("public, max-age=3600")
      r3 <- r2.withETag(ETag.parse("\"123456\"").assertSuccess)
    } yield r3).assertSuccess

    assertEquals(response.status, StatusCode.Ok)
    val contentTypeRaw = response.headers.contentTypeRaw
    assertEquals(contentTypeRaw, Some("application/json"))
    val cacheControl = response.headers.getFirst(HeaderNames.CacheControl).map(_.value)
    assertEquals(cacheControl, Some("public, max-age=3600"))
    val etag = response.headers.getFirst(HeaderNames.ETag).map(_.value)
    assertEquals(etag, Some("\"123456\""))
  }

  test("Response convenience constructors") {
    val created = Response.created(Uri.https("example.com", None, "/resource/123"), Body.Text("created")).assertSuccess
    assertEquals(created.status, StatusCode.Created)
    val location = created.headers.getFirst(HeaderNames.Location).map(_.value)
    assertEquals(location, Some("https://example.com/resource/123"))

    val redirect = Response.movedPermanently(Uri.https("new.example.com")).assertSuccess
    assertEquals(redirect.status, StatusCode.MovedPermanently)
    assert(redirect.headers.contains(HeaderNames.Location))

    val notAllowed = Response.methodNotAllowed(Set(Method.GET, Method.POST)).assertSuccess
    assertEquals(notAllowed.status, StatusCode.MethodNotAllowed)
    assertEquals(notAllowed.headers.getFirst(HeaderNames.Allow).map(_.value), Some("GET, POST"))
  }

  test("HttpVersion enum") {
    assertEquals(HttpVersion.HTTP_1_1.value, "HTTP/1.1")
    assertEquals(HttpVersion.HTTP_2_0.value, "HTTP/2.0")
    assertEquals(HttpVersion.HTTP_3_0.value, "HTTP/3.0")
  }

  test("HttpError enum comprehensive coverage") {
    val methodError = HttpError.InvalidMethod(Method.InvalidMethod("INVALID", "reason"))
    assert(methodError.message.contains("Invalid HTTP method"))

    val networkError = HttpError.NetworkError("connection failed", Some(new Exception("cause")))
    assert(networkError.message == "connection failed")
    assert(Option(networkError.toException.getCause).isDefined)

    val timeoutError = HttpError.TimeoutError("request timed out")
    assert(timeoutError.toException.getMessage.contains("Timeout"))
  }

  test("Uri validation - path segment with slash fails") {
    val uri = Uri.https("example.com")
    val result = uri / "users/123"

    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("cannot contain '/'"))
  }

  test("Uri validation - empty path fails") {
    val uri = Uri.https("example.com")
    val result = uri.withPath("")

    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("Path cannot be empty"))
  }

  test("Uri validation - empty query parameter key fails") {
    val uri = Uri.https("example.com")
    val result = uri.withQueryParam("", "value")

    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("key cannot be empty"))
  }

  test("Uri validation - empty segment fails") {
    val uri = Uri.https("example.com")
    val result = uri / ""

    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("segment cannot be empty"))
  }

  test("Uri validation - withScheme enforces RFC 3986 scheme grammar") {
    val uri = Uri.https("example.com")
    val leadingDigit = uri.withScheme("1http").assertFailure
    assert(leadingDigit.reason.contains("must start with a letter"))
    val leadingPlus = uri.withScheme("+ssh").assertFailure
    assert(leadingPlus.reason.contains("must start with a letter"))
    assertEquals(uri.withScheme("git+ssh").assertSuccess.scheme, Some("git+ssh"))
    assertEquals(uri.withScheme("http").assertSuccess.scheme, Some("http"))
  }

  test("Uri validation - withHost uses the shared host syntax rules") {
    val uri = Uri.https("example.com")
    assert(uri.withHost("::1").assertFailure.reason.contains("IPv6 literals must be bracketed"))
    assert(uri.withHost("[:::]").assertFailure.reason.contains("Invalid IPv6 literal"))
    assert(uri.withHost("[::1]junk").assertFailure.reason.contains("Unexpected characters after IPv6 literal"))
    assertEquals(uri.withHost("example.com").assertSuccess.host, Some("example.com"))
    assertEquals(uri.withHost("[::1]").assertSuccess.host, Some("[::1]"))
  }

  test("Uri validation - withPath validates path characters and percent-encoding") {
    val uri = Uri.https("example.com")
    assertEquals(uri.withPath("/bad path").assertFailure.reason, "Invalid character in path: U+0020")
    assertEquals(uri.withPath("/bad%ZZ").assertFailure.reason, "Invalid percent-encoding in path: %ZZ")
    assertEquals(uri.withPath("/caf\u00e9").assertFailure.reason, "Invalid character in path: U+00E9")
    assertEquals(uri.withPath("/good%20path").assertSuccess.path, "/good%20path")
    assertEquals(uri.withPath("/users").assertSuccess.path, "/users")
    assertEquals(uri.withPath("/").assertSuccess.path, "/")
  }

  test("Uri validation - / segment validates path characters and percent-encoding") {
    val uri = Uri.https("example.com")
    assert((uri / "bad seg").isFailure)
    assert((uri / "bad%2G").isFailure)
    assert((uri / "caf\u00e9").isFailure)
    assertEquals((uri / "users").assertSuccess.path, "/users")
    assertEquals((uri / "good%20seg").assertSuccess.path, "/good%20seg")
  }

  test("Uri.withQuery accepts raw query strings as the relaxed escape hatch") {
    val uri = Uri.https("example.com")
    // HttpWriterSpec relies on withQuery accepting raw UTF-8 query text.
    val unicode = uri.withQuery("q=\u4e2d\u6587")
    assertEquals(unicode.query, Some("q=\u4e2d\u6587"))
    assertEquals(uri.withQuery("q=a b").query, Some("q=a b"))
    // Raw characters may not reparse through Uri.parse.
    assert(Uri.parse(unicode.value).isFailure)
    assert(Uri.parse(uri.withQuery("q=a b").value).isFailure)
  }

  test("Uri validation - invalid scheme fails") {
    val uri = Uri.https("example.com")
    val result = uri.withScheme("ht@tp")

    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("invalid characters"))
  }

  test("Uri validation - empty host fails") {
    val uri = Uri.https("example.com")
    val result = uri.withHost("")

    assert(result.isFailure)
    val error = result.assertFailure
    assert(error.reason.contains("Host cannot be empty"))
  }

  test("Headers parsed accessors work correctly") {
    val contentTypeResult = (for {
      headers <- Headers.empty.add("Content-Type", "application/json; charset=utf-8")
      mediaType <- headers.contentType
    } yield (headers, mediaType)).assertSuccess

    val (headers, mediaType) = contentTypeResult
    assert(mediaType.isDefined)
    assertEquals(mediaType.get.mainType, "application")
    assertEquals(mediaType.get.subType, "json")
    assertEquals(mediaType.get.charset, Some("utf-8"))

    val acceptResult = (for {
      h <- headers.add("Accept", "application/json, text/html")
      mediaTypes <- h.accept
    } yield mediaTypes).assertSuccess

    assertEquals(acceptResult.size, 2)
    assert(acceptResult.exists(_.isJson))
    assert(acceptResult.exists(mt => mt.mainType == "text" && mt.subType == "html"))
  }

  test("Port validation and properties") {
    val port = Port(8080).assertSuccess
    assertEquals(port.value, 8080)
    assert(!port.isWellKnown)
    assert(port.isRegistered)
    assert(!port.requiresPrivileges)
    assertEquals(port.category, "registered")

    assert(Port(0).isFailure)
    assert(Port(-1).isFailure)
    assert(Port(65536).isFailure)
    assert(Port(100000).isFailure)

    assert(Port.HTTP.isWellKnown)
    assert(Port.HTTP.requiresPrivileges)
    assertEquals(Port.HTTP.serviceName, Some("HTTP"))

    val dynamicPort = Port(50000).assertSuccess
    assert(dynamicPort.isDynamic)
    assert(!dynamicPort.isWellKnown)
    assert(!dynamicPort.isRegistered)

    assertEquals(Port.parse("8080"), Port(8080))
    assert(Port.parse("not-a-number").isFailure)
    assert(Port.parse("99999").isFailure)
  }

  test("HeaderValue.parse accepts obs-text per RFC 9110 field-vchar") {
    // field-vchar = VCHAR / obs-text, so bytes 0x80-0xFF are legal in field values.
    // CR/LF and other control characters stay rejected.
    assert(HeaderValue.parse("café").isSuccess)
    assert(HeaderValue.parse("naïve-ü").isSuccess)
    assert(HeaderValue.parse("bad\rvalue").isFailure)
    assert(HeaderValue.parse("bad\nvalue").isFailure)
    assert(HeaderValue.parse("bad\u0000value").isFailure)
  }

  test("Headers.add accepts obs-text values and preserves them") {
    val headers = Headers.empty.add("X-Obs", "café").assertSuccess
    assertEquals(headers.getFirst("X-Obs").map(_.value), Some("café"))
  }

  private def withTurkishLocale[A](body: => A): A = {
    val previous = java.util.Locale.getDefault
    java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
    try body
    finally java.util.Locale.setDefault(previous)
  }

  test("wire-facing case folds are locale-independent under Turkish default locale") {
    withTurkishLocale {
      assertEquals(CIString("If-None-Match").lowercased, "if-none-match")

      val headers = Headers.empty.add("If-None-Match", "\"v1\"").assertSuccess
      assert(headers.getFirst("if-none-match").isDefined)
      assert(headers.toList.contains(("If-None-Match", "\"v1\"")), s"casing lost: ${headers.toList}")

      val reverseHeaders = Headers.empty.add("if-none-match", "\"v1\"").assertSuccess
      assert(reverseHeaders.getFirst("If-None-Match").isDefined)
      assert(reverseHeaders.toList.contains(("if-none-match", "\"v1\"")), s"casing lost: ${reverseHeaders.toList}")

      val upperMediaType = MediaType.parse("IMAGE/PNG").assertSuccess
      val lowerMediaType = MediaType.parse("image/png").assertSuccess
      assertEquals(upperMediaType, lowerMediaType)
      assertEquals(upperMediaType.value, "image/png")

      assertEquals(ContentEncoding.parse("IDENTITY").assertSuccess, ContentEncoding.Identity)
      assertEquals(CacheControl.parse("PRIVATE").assertSuccess, CacheControl(List(CacheDirective.Private(None))))
      assertEquals(Uri.parse("GIT+SSH://example.com/").assertSuccess.scheme, Some("git+ssh"))
    }
  }
}
