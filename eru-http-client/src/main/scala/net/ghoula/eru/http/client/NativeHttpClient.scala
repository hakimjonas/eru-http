package net.ghoula.eru.http.client

import java.nio.channels.SocketChannel
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLContext
import scala.util.control.NonFatal

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.h2.{H2ClientConnection, H2Error}
import net.ghoula.eru.prelude.*

/** Native HTTP client implementation using blocking NIO + Virtual Threads.
  *
  *   - Each request runs on its own Virtual Thread
  *   - Blocking I/O parks the virtual thread cheaply; thread stacks grow on demand instead of
  *     reserving a fixed large stack per request (JEP 444)
  *   - Connection pooling with Eru Ref for structured concurrency
  *   - Simple blocking code with no event loops or callbacks
  */
private[client] final class NativeHttpClient(
  config: HttpClientConfig,
  sslContext: Option[SSLContext],
  pool: ConnectionPool,
  requestInterceptors: List[RequestInterceptor] = List.empty,
  responseInterceptors: List[ResponseInterceptor] = List.empty
)(using runtime: EruRuntime)
    extends HttpClient {

  /** Execute a request and decode the response body.
    *
    * A `Body.Stream` installed by a response interceptor is collected under `maxResponseBytes`
    * before decoding; collection fails before appending a chunk that would cross the cap.
    */
  override def execute[A, B](
    request: Request[A]
  )(using encoder: BodyEncoder[A], decoder: BodyDecoder[B]): Eru[HttpError, Response[B]] =
    for {
      interceptedRequest <- prepareRequest(request)

      response <- sendInternal(interceptedRequest, redirectCount = 0)

      responseAsBody: Response[Body] = response.copy(body = Body.Binary(response.body))
      interceptedResponse <- interceptResponse(responseAsBody)

      boundedBody <- interceptedResponse.body match {
        case t: Body.Text if t.bytes.length > config.maxResponseBytes =>
          Eru.fail(bodyTooLarge("maxResponseBytes", config.maxResponseBytes, t.bytes.length))
        case Body.Binary(b, _) if b.length > config.maxResponseBytes =>
          Eru.fail(bodyTooLarge("maxResponseBytes", config.maxResponseBytes, b.length))
        case stream: Body.Stream =>
          collectStreamBounded(stream, config.maxResponseBytes, "maxResponseBytes")
            .map(bytes => Body.Binary(bytes, stream.mediaType))
        case other => Eru.succeed(other)
      }

      decoded <- decoder.decode(boundedBody).mapError(HttpError.BodyDecodeError.apply)

    } yield interceptedResponse.copy(body = decoded)

  override def queryFormats(uri: Uri): Eru[HttpError, Option[AcceptQuery]] =
    for {
      requestWithHeaders <- addStandardHeaders(Request(Method.OPTIONS, uri, Headers.empty, Body.Empty))
      _ <- requestWithHeaders.validate.mapError(HttpError.InvalidRequest.apply)
      response <- sendInternal(requestWithHeaders, redirectCount = 0)
      result <- response.headers.getFirst(HeaderNames.AcceptQuery) match {
        case None => Eru.succeed(None)
        case Some(value) =>
          AcceptQuery
            .parse(value.value)
            .map(Some(_))
            .mapError(e => HttpError.ProtocolError(e.message, "RFC 10008 Section 3"))
      }
    } yield result

  override def send[A](request: Request[A])(using encoder: BodyEncoder[A]): Eru[HttpError, Response[Bytes]] =
    for {
      interceptedRequest <- prepareRequest(request)

      response <- sendInternal(interceptedRequest, redirectCount = 0)

      responseAsBody: Response[Body] = response.copy(body = Body.Binary(response.body))
      interceptedResponse <- interceptResponse(responseAsBody)

      responseBytes <- convertBodyToBytes(
        interceptedResponse,
        config.maxResponseBytes,
        "maxResponseBytes"
      )
    } yield responseBytes

  override def withStreamingResponse[A, B](request: Request[A])(
    use: Response[Body] => Eru[HttpError, B]
  )(using encoder: BodyEncoder[A]): Eru[HttpError, B] = {
    val state = new ScopedState
    val program =
      for {
        interceptedRequest <- prepareRequest(request)
        result <- sendStreamingInternal(interceptedRequest, redirectCount = 0, state, use)
      } yield result
    program.ensure(cleanupScopedState(state))
  }

  /** Prepare a request for sending: standard headers, validation, body encoding, and request
    * interceptors, in the order `send` and `execute` apply them.
    */
  private def prepareRequest[A](request: Request[A])(using
    encoder: BodyEncoder[A]
  ): Eru[HttpError, Request[Body]] =
    for {
      requestWithHeaders <- addStandardHeaders(request)

      _ <- requestWithHeaders.validate.mapError(HttpError.InvalidRequest.apply)

      encodedBody <- encoder.encode(requestWithHeaders.body).mapError(HttpError.BodyEncodeError.apply)
      encodedRequest = requestWithHeaders.copy(body = encodedBody)

      interceptedRequest <- requestInterceptors.foldLeft(
        Eru.succeed(encodedRequest): Eru[HttpError, Request[Body]]
      ) { (req, interceptor) =>
        req.flatMap(interceptor)
      }
    } yield interceptedRequest

  /** Apply response interceptors in FIFO order. */
  private def interceptResponse(response: Response[Body]): Eru[HttpError, Response[Body]] =
    responseInterceptors.foldLeft(Eru.succeed(response): Eru[HttpError, Response[Body]]) { (resp, interceptor) =>
      resp.flatMap(interceptor)
    }

  /** Add the configured default User-Agent when the request does not set one. */
  private def applyDefaultUserAgent(request: Request[Body]): Eru[HttpError, Request[Body]] =
    config.userAgent match {
      case Some(agent) if !request.headers.contains(HeaderNames.UserAgent) =>
        request.addHeader(HeaderNames.UserAgent, agent).mapError {
          case e: HeaderName.InvalidHeaderName =>
            HttpError.InvalidRequest(InvalidRequest(s"Invalid header name: ${e.message}", "RFC 9110"))
          case e: HeaderValue.InvalidHeaderValue =>
            HttpError.InvalidRequest(InvalidRequest(s"Invalid header value: ${e.message}", "RFC 9110"))
        }
      case _ => Eru.succeed(request)
    }

  /** Store any Set-Cookie response headers in the configured cookie jar. */
  private def updateCookieJar(uri: Uri, headers: Headers): Eru[HttpError, Unit] =
    config.cookieJar match {
      case Some(jar) =>
        val setCookieHeaders = headers.get(HeaderNames.SetCookie).getOrElse(List.empty)
        Eru
          .foreach(setCookieHeaders) { headerValue =>
            Cookie
              .parseSetCookie(headerValue.value)
              .mapError(HttpError.InvalidCookie.apply)
              .flatMap(cookie => jar.add(uri, cookie))
          }
          .map(_ => ())
      case None =>
        Eru.succeed(())
    }

  /** Internal request execution with redirect handling. */
  private def sendInternal(request: Request[Body], redirectCount: Int): Eru[HttpError, Response[Bytes]] =
    for {
      host <- Eru.fromOption(
        request.uri.host,
        HttpError.InvalidRequest(InvalidRequest("Missing host in URI", "RFC 9110"))
      )
      port <- getPort(request.uri)

      requestWithDefaults <- applyDefaultUserAgent(request)

      response <- executeRequest(host, port, requestWithDefaults)

      _ <- updateCookieJar(request.uri, response.headers)

      result <-
        if config.followRedirects && isRedirect(response.status) && redirectCount < config.maxRedirects then {
          handleRedirect(request, response, redirectCount)
        } else {
          Eru.succeed(response)
        }
    } yield result

  /** Statuses that name a new location. 304 is a cache validation result, not a redirect. */
  private def isRedirect(status: StatusCode): Boolean =
    status == StatusCode.MovedPermanently ||
      status == StatusCode.Found ||
      status == StatusCode.SeeOther ||
      status == StatusCode.TemporaryRedirect ||
      status == StatusCode.PermanentRedirect

  /** RFC 9113 Section 8.3: exactly one `:status`, pseudo-headers before regular fields, only known
    * pseudo-headers, and lowercase field names.
    */
  private def validateH2ResponseHeaders(headers: List[(String, String)]): Eru[HttpError, Unit] = {
    val pseudoHeaders = headers.takeWhile(_._1.startsWith(":"))
    val regularHeaders = headers.drop(pseudoHeaders.length)
    val statusCount = headers.count(_._1 == ":status")

    if regularHeaders.exists(_._1.startsWith(":")) then
      Eru.fail(HttpError.ProtocolError("Pseudo-header after a regular header", "RFC 9113 Section 8.3"))
    else if statusCount != 1 then
      Eru.fail(
        HttpError
          .ProtocolError(s"Expected exactly one :status pseudo-header, got $statusCount", "RFC 9113 Section 8.3.2")
      )
    else {
      val unknownPseudoHeaders = pseudoHeaders.map(_._1).filterNot(_ == ":status")
      val uppercaseNames = regularHeaders.map(_._1).filter(_.exists(_.isUpper))

      if unknownPseudoHeaders.nonEmpty then
        Eru.fail(
          HttpError.ProtocolError(
            s"Unknown pseudo-header(s): ${unknownPseudoHeaders.mkString(", ")}",
            "RFC 9113 Section 8.3"
          )
        )
      else if uppercaseNames.nonEmpty then
        Eru.fail(
          HttpError.ProtocolError(
            s"Uppercase header name(s): ${uppercaseNames.mkString(", ")}",
            "RFC 9113 Section 8.2.1"
          )
        )
      else Eru.unit
    }
  }

  /** Obtain the cached HTTP/2 connection for the socket or create one after the TLS channel
    * completed ALPN negotiation.
    */
  private def obtainH2Connection(
    conn: PooledConnection,
    sslChannel: SSLSocketChannel
  ): Eru[HttpError, H2ClientConnection] =
    pool.getH2Connection(conn).flatMap {
      case Some(existingH2) =>
        Eru.succeed(existingH2)
      case None =>
        H2ClientConnection
          .connect(sslChannel)
          .mapError(h2ErrorToHttpError)
          .flatMap { newH2 =>
            pool.setH2Connection(conn, newH2).map(_ => newH2)
          }
    }

  /** Build the HTTP/2 `:path` value from the request URI. */
  private def h2RequestPath(uri: Uri): String = {
    val p = uri.path
    val pathStr = if p.isEmpty then "/" else p
    uri.query.map(q => s"$pathStr?$q").getOrElse(pathStr)
  }

  /** Convert request headers to lowercase HTTP/2 field names, dropping connection-specific fields
    * forbidden by RFC 9113 Section 8.2.2.
    */
  private def h2RequestHeaders(request: Request[Body]): List[(String, String)] =
    request.headers.toList.filter { case (name, _) =>
      val nameLower = name.toLowerCase(java.util.Locale.ROOT)
      nameLower != "host" &&
      nameLower != "connection" &&
      nameLower != "keep-alive" &&
      nameLower != "proxy-connection" &&
      nameLower != "transfer-encoding" &&
      nameLower != "upgrade"
    }.map { case (name, value) => (name.toLowerCase(java.util.Locale.ROOT), value) }

  /** Convert an in-memory request body to optional bytes. HTTP/2 request streams are not
    * implemented and remain rejected.
    */
  private def h2RequestBodyBytes(request: Request[Body]): Eru[HttpError, Option[Array[Byte]]] =
    request.body match {
      case Body.Empty => Eru.succeed(Option.empty[Array[Byte]])
      case t: Body.Text => Eru.succeed(Some(t.bytes.unsafeArray))
      case Body.Binary(bytes, _) => Eru.succeed(Some(bytes.unsafeArray))
      case Body.Stream(_, _, _) =>
        Eru.fail(
          HttpError.InvalidRequest(InvalidRequest("Streaming bodies not yet supported for HTTP/2", "RFC 9113"))
        )
    }

  /** Validate HTTP/2 response headers and convert the status and regular fields. */
  private def validateH2StatusAndHeaders(
    responseHeaders: List[(String, String)]
  ): Eru[HttpError, (StatusCode, Headers)] =
    for {
      _ <- validateH2ResponseHeaders(responseHeaders)
      statusValue <- Eru.fromOption(
        responseHeaders.find(_._1 == ":status").map(_._2),
        HttpError.ProtocolError("Missing :status pseudo-header in HTTP/2 response", "RFC 9113 Section 8.3.2")
      )
      statusInt <- Eru.fromOption(
        statusValue.toIntOption,
        HttpError.ProtocolError(s"Invalid :status value: $statusValue", "RFC 9113 Section 8.3.2")
      )
      statusCode <- StatusCode(statusInt).mapError(e =>
        HttpError.ProtocolError(s"Invalid status code $statusInt: ${e.reason}", "RFC 9113 Section 8.3.2")
      )
      httpHeaders <- responseHeaders.filter { case (name, _) => !name.startsWith(":") }
        .foldLeft(Eru.succeed(List.empty[(String, HeaderValue)]): Eru[HttpError, List[(String, HeaderValue)]]) {
          case (accEru, (name, value)) =>
            accEru.flatMap { acc =>
              HeaderName
                .parse(name)
                .flatMap(_ => HeaderValue.parse(value))
                .mapError(e => HttpError.ProtocolError(s"Invalid header: $e", "RFC 9113"))
                .map(hv => acc :+ (name, hv))
            }
        }
        .map(Headers.fromValidatedPairs)
    } yield (statusCode, httpHeaders)

  /** Validate a declared HTTP/2 `Content-Length` before `use`: duplicate, non-decimal, or negative
    * values fail with `ProtocolError`; a valid length above `maxResponseBytes` fails with the
    * `maxResponseBytes` `NetworkError` shape.
    */
  private def validateH2ContentLength(
    responseHeaders: List[(String, String)]
  ): Eru[HttpError, Unit] = {
    val values = responseHeaders.collect { case ("content-length", value) => value }
    values match {
      case Nil => Eru.unit
      case _ :: _ :: _ =>
        Eru.fail(
          HttpError.ProtocolError("Duplicate Content-Length header in HTTP/2 response", "RFC 9113 Section 8.1.1")
        )
      case value :: Nil =>
        if value.isEmpty || !value.forall(ch => ch >= '0' && ch <= '9') then
          Eru.fail(
            HttpError.ProtocolError(
              s"Invalid Content-Length value in HTTP/2 response: $value",
              "RFC 9113 Section 8.1.1"
            )
          )
        else {
          val declared = BigInt(value)
          if declared > BigInt(config.maxResponseBytes) then
            Eru.fail(bodyTooLarge("maxResponseBytes", config.maxResponseBytes))
          else Eru.unit
        }
    }
  }

  /** Execute a single HTTP request using connection pooling.
    *
    * Connection pooling approach:
    *   1. Acquire connection from pool (may reuse existing)
    *   2. Use connection for request/response
    *   3. Release (for reuse) or remove (on error or close)
    */
  private def executeRequest(
    host: String,
    port: Int,
    request: Request[Body]
  ): Eru[HttpError, Response[Bytes]] = {
    for {
      conn <- pool.acquire(host, port, poolScheme(request))
      result <- useConnection(conn, request).attempt
      _ <- handleConnectionResult(conn, result)
      response <- fromResult(result)
    } yield response
  }

  private def handleConnectionResult(
    conn: PooledConnection,
    result: Result[HttpError, Response[Bytes]]
  ): Eru[HttpError, Unit] = {
    result match {
      case Result.Success(response) =>
        if shouldReuseConnection(response) then pool.release(conn)
        else pool.remove(conn)

      case Result.Failure(_) =>
        pool.remove(conn)
    }
  }

  private def fromResult[E, A](result: Result[E, A]): Eru[E, A] = {
    result match {
      case Result.Success(a) => Eru.succeed(a)
      case Result.Failure(e) => Eru.fail(e)
    }
  }

  /** Type alias for channels that support both reading and writing. */
  private type RWChannel = java.nio.channels.ReadableByteChannel & java.nio.channels.WritableByteChannel

  /** Use a pooled connection for a single request/response cycle.
    *
    * Routes to HTTP/2 or HTTP/1.1 based on ALPN negotiation result. The TLS channel and its ALPN
    * result are cached per connection: the first HTTPS request creates and stores the
    * `SSLSocketChannel`, later requests reuse it. Plain HTTP is always HTTP/1.1. Plain HTTP and
    * HTTPS never share a pool key on the same host:port.
    */
  private def useConnection(
    conn: PooledConnection,
    request: Request[Body]
  ): Eru[HttpError, Response[Bytes]] = {
    for {
      channelAndProtocol <- acquireChannel(conn, request)
      (channel, isHttp2) = channelAndProtocol
      response <- channel match {
        case ssl: SSLSocketChannel if isHttp2 =>
          useH2Connection(conn, request, ssl)
        case _ =>
          useHttp1Connection(conn, request, channel)
      }
    } yield response
  }

  /** Pool key scheme for a request; matches the TLS decision in `acquireChannel`.
    */
  private def poolScheme(request: Request[Body]): String =
    if request.uri.scheme.contains("https") then "https" else "http"

  /** Negotiate the channel and protocol for a pooled connection. Plain HTTP is always HTTP/1.1;
    * HTTPS reuses the cached SSL channel or performs the TLS handshake with the configured ALPN
    * protocols.
    */
  private def acquireChannel(
    conn: PooledConnection,
    request: Request[Body]
  ): Eru[HttpError, (RWChannel, Boolean)] =
    if request.uri.scheme.contains("https") then {
      sslContext match {
        case Some(ctx) =>
          pool.getSSLChannel(conn).flatMap {
            case Some(existingChannel) =>
              Eru.succeed((existingChannel: RWChannel, existingChannel.isHttp2))
            case None =>
              wrapWithTLS(conn.socket, request.uri.host.getOrElse(""), conn.port, ctx).flatMap { newChannel =>
                pool.setSSLChannel(conn, newChannel).map(_ => (newChannel: RWChannel, newChannel.isHttp2))
              }
          }
        case None => Eru.fail(HttpError.NetworkError("HTTPS requested but no SSL context configured", None))
      }
    } else {
      Eru.succeed((conn.socket: RWChannel, false))
    }

  /** Use HTTP/2 for the request/response cycle.
    *
    * Handles connection preface exchange on first use, then sends request and receives response.
    * Request headers are converted for HTTP/2: Host is replaced by the `:authority` pseudo-header
    * and connection-specific headers are filtered out (forbidden in HTTP/2 per RFC 9113 Section
    * 8.2.2). The body is converted to bytes via the zero-copy `unsafeArray`; the H2 client only
    * reads these bytes to serialize DATA frames. Streaming bodies over HTTP/2 are not implemented
    * and are rejected.
    *
    * The send is forked and the response is received concurrently: for large request bodies (over
    * ~65KB) `sendRequest` may block waiting for WINDOW_UPDATE frames; receiving concurrently
    * ensures WINDOW_UPDATE frames are processed (in the receive loop), which unblocks the send —
    * preventing a flow-control deadlock. The expected stream ID is captured before sending, and the
    * send fiber's reported stream ID is checked against it.
    *
    * The parsed response is validated with `Response.validate` before decompression or body
    * conversion; a validation failure maps to `HttpError.InvalidResponse` and the connection is
    * removed through the existing request failure path.
    */
  private def useH2Connection(
    conn: PooledConnection,
    request: Request[Body],
    sslChannel: SSLSocketChannel
  ): Eru[HttpError, Response[Bytes]] = {
    for {
      h2conn <- obtainH2Connection(conn, sslChannel)

      requestWithCookies <- addCookiesIfNeeded(request)

      requestWithType <- addContentTypeIfNeeded(requestWithCookies)

      method = requestWithType.method.value
      authority = NativeHttpClient.h2Authority(requestWithType.uri)
      scheme = requestWithType.uri.scheme.getOrElse("https")
      path = h2RequestPath(requestWithType.uri)
      headers = h2RequestHeaders(requestWithType)
      bodyBytes <- h2RequestBodyBytes(requestWithType)

      expectedStreamId <- h2conn.connection.nextStreamId

      sendFiber <- runtime.fork(
        h2conn
          .sendRequest(method, path, authority, scheme, headers, bodyBytes)
          .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
          .mapError {
            case _: TimeoutException => HttpError.TimeoutError(s"H2 request timeout after ${config.requestTimeout}")
            case e: H2Error => h2ErrorToHttpError(e)
            case e: Throwable => HttpError.NetworkError(s"H2 request error: ${e.getMessage}", Some(e))
          }
      )

      (responseHeaders, responseBody) <- h2conn
        .receiveResponse(expectedStreamId, config.maxResponseBytes)
        .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
        .mapError {
          case _: TimeoutException => HttpError.TimeoutError(s"H2 response timeout after ${config.requestTimeout}")
          case e: H2Error => h2ErrorToHttpError(e)
          case e: Throwable => HttpError.NetworkError(s"H2 response error: ${e.getMessage}", Some(e))
        }

      sendExit <- sendFiber.await
      actualStreamId <- sendExit match {
        case Exit.Success(id) => Eru.succeed(id)
        case Exit.Failure(error) => Eru.fail(error)
        case Exit.Die(throwable) =>
          Eru.fail(HttpError.NetworkError(s"Send fiber died: ${throwable.getMessage}", Some(throwable)))
        case Exit.Interrupt(_, _) => Eru.fail(HttpError.NetworkError("Send fiber was interrupted", None))
      }
      _ <-
        if actualStreamId != expectedStreamId then
          Eru.fail(
            HttpError.ProtocolError(s"Stream ID mismatch: expected $expectedStreamId, got $actualStreamId", "RFC 9113")
          )
        else Eru.unit

      (statusCode, httpHeaders) <- validateH2StatusAndHeaders(responseHeaders)

      bodyBytes = responseBody.getOrElse(Array.empty[Byte])
      _ <-
        if bodyBytes.length.toLong > config.maxResponseBytes then
          Eru.fail(bodyTooLarge("maxResponseBytes", config.maxResponseBytes, bodyBytes.length.toLong))
        else Eru.unit
      response = Response(
        status = statusCode,
        headers = httpHeaders,
        body = Body.Binary(Bytes.fromArray(bodyBytes), None),
        version = HttpVersion.HTTP_2_0
      )

      validated <- response.validate.mapError(HttpError.InvalidResponse.apply)

      encoded = hadSupportedEncoding(validated)

      decompressedResponse <-
        if config.automaticDecompression then decompressResponse(validated)
        else Eru.succeed(validated)

      responseBytes <- convertBodyToBytes(
        decompressedResponse,
        if config.automaticDecompression && encoded then config.maxDecompressedBytes else config.maxResponseBytes,
        if config.automaticDecompression && encoded then "maxDecompressedBytes" else "maxResponseBytes"
      )

    } yield responseBytes
  }

  /** Use HTTP/1.1 for the request/response cycle.
    *
    * Streamed bodies without a known length are sent with chunked transfer coding: the wire writer
    * emits chunked framing, so the request must declare `Transfer-Encoding: chunked` (RFC 9112
    * Section 6.3) — without it a compliant server treats the request as bodyless. Reads and writes
    * go through pooled per-connection buffers and readers.
    */
  private def useHttp1Connection(
    conn: PooledConnection,
    request: Request[Body],
    channel: RWChannel
  ): Eru[HttpError, Response[Bytes]] = {
    for {
      requestWithFraming <- prepareHttp1Request(request)

      isHttps = request.uri.scheme.contains("https")

      buffer <- pool.getBuffer(conn)

      _ <- writeHttp1Request(channel, requestWithFraming, buffer)

      reader <- getHttp1Reader(conn, channel, isHttps)

      response <- parseHttp1Response(reader, request.method)

      encoded = hadSupportedEncoding(response)

      decompressedResponse <-
        if config.automaticDecompression then decompressResponse(response)
        else Eru.succeed(response)

      responseBytes <- convertBodyToBytes(
        decompressedResponse,
        if config.automaticDecompression && encoded then config.maxDecompressedBytes else config.maxResponseBytes,
        if config.automaticDecompression && encoded then "maxDecompressedBytes" else "maxResponseBytes"
      )

      // A response ends at its declared body. Bytes left in the reader belong to no message;
      // reusing this connection would feed them to the next response parse (RFC 9112 Section 6).
      _ <-
        if reader.hasBufferedData then
          Eru.fail(
            HttpError.ProtocolError(
              "Unexpected bytes after the response body; the connection cannot be reused",
              "RFC 9112 Section 6"
            )
          )
        else Eru.unit

    } yield responseBytes
  }

  /** Per-connection streaming state for one `withStreamingResponse` scope. */
  private final class ScopedState {
    private var activeConn: Option[PooledConnection] = None
    private var activeDecompressor: Option[Compression.ChunkDecompressor] = None
    private var activeH2Send: Option[(Fiber[HttpError, Int], Int)] = None
    private var underlyingCompleted: Boolean = false
    private var underlyingError: Option[HttpError] = None
    private var decompressorCreated: Boolean = false
    private var decompressorCompleted: Boolean = false
    private var decompressorError: Option[HttpError] = None

    def beginHop(conn: PooledConnection): Unit = synchronized {
      activeConn = Some(conn)
      activeDecompressor = None
      activeH2Send = None
      underlyingCompleted = false
      underlyingError = None
      decompressorCreated = false
      decompressorCompleted = false
      decompressorError = None
    }

    def registerH2Send(fiber: Fiber[HttpError, Int], expectedStreamId: Int): Unit = synchronized {
      activeH2Send = Some((fiber, expectedStreamId))
    }

    def claimH2Send(): Option[(Fiber[HttpError, Int], Int)] = synchronized {
      val current = activeH2Send
      activeH2Send = None
      current
    }

    def claimConnection(): Option[PooledConnection] = synchronized {
      val conn = activeConn
      activeConn = None
      conn
    }

    def registerDecompressor(decompressor: Compression.ChunkDecompressor): Unit = synchronized {
      activeDecompressor = Some(decompressor)
      decompressorCreated = true
      decompressorCompleted = false
    }

    def closeDecompressor(): Unit = {
      val decompressor = synchronized {
        val current = activeDecompressor
        activeDecompressor = None
        current
      }
      decompressor.foreach { codec =>
        try codec.close()
        catch { case NonFatal(_) => () }
      }
    }

    def markUnderlyingCompleted(): Unit = synchronized {
      underlyingCompleted = true
    }

    def markUnderlyingFailure(error: HttpError): Unit = synchronized {
      underlyingError = Some(error)
      underlyingCompleted = false
    }

    def underlyingFailure: Option[HttpError] = synchronized(underlyingError)

    def markDecompressorCompleted(): Unit = synchronized {
      decompressorCompleted = true
    }

    def markDecompressorFailure(error: HttpError): Unit = synchronized {
      decompressorError = Some(error)
    }

    def decompressorFailure: Option[HttpError] = synchronized(decompressorError)

    def isUnderlyingClean: Boolean = synchronized {
      underlyingCompleted && underlyingError.isEmpty && (!decompressorCreated || decompressorCompleted)
    }
  }

  private def perReadTimeoutMillis: Int = {
    val millis = config.requestTimeout.toMillis
    if millis <= 0 then 0 else math.min(millis, Int.MaxValue.toLong).toInt
  }

  private def sendFiberCleanupDeadlineMillis: Long = {
    val millis = config.requestTimeout.toMillis
    if millis <= 0 then 1000L else math.max(200L, math.min(millis, 1000L))
  }

  private def interruptAndAwaitH2Send(fiber: Fiber[HttpError, Int]): Eru[Nothing, Unit] =
    fiber.interrupt(InterruptCause.Cancelled(Some("Scoped HTTP/2 streaming cleanup"))).attempt.flatMap { _ =>
      fiber.await
        .timeout(java.time.Duration.ofMillis(sendFiberCleanupDeadlineMillis))
        .attempt
        .map(_ => ())
    }

  private def cancelH2Send(state: ScopedState): Eru[Nothing, Unit] =
    state.claimH2Send() match {
      case None => Eru.unit
      case Some((fiber, _)) => interruptAndAwaitH2Send(fiber)
    }

  private def cleanupScopedState(state: ScopedState): Eru[Nothing, Unit] =
    Eru.defer {
      state.closeDecompressor()
      cancelH2Send(state).flatMap { _ =>
        state.claimConnection() match {
          case None => Eru.unit
          case Some(conn) => pool.remove(conn).attempt.map(_ => ())
        }
      }
    }

  private def cleanupHopAfterFailure(state: ScopedState): Eru[HttpError, Unit] = {
    state.closeDecompressor()
    cancelH2Send(state).flatMap { _ =>
      state.claimConnection() match {
        case None => Eru.unit
        case Some(conn) => pool.remove(conn).attempt.map(_ => ())
      }
    }
  }

  private def sendStreamingInternal[B](
    request: Request[Body],
    redirectCount: Int,
    state: ScopedState,
    use: Response[Body] => Eru[HttpError, B]
  ): Eru[HttpError, B] =
    for {
      host <- Eru.fromOption(
        request.uri.host,
        HttpError.InvalidRequest(InvalidRequest("Missing host in URI", "RFC 9110"))
      )
      port <- getPort(request.uri)
      requestWithDefaults <- applyDefaultUserAgent(request)
      result <- executeStreamingRequest(host, port, request, requestWithDefaults, redirectCount, state, use)
    } yield result

  private def executeStreamingRequest[B](
    host: String,
    port: Int,
    originalRequest: Request[Body],
    requestWithDefaults: Request[Body],
    redirectCount: Int,
    state: ScopedState,
    use: Response[Body] => Eru[HttpError, B]
  ): Eru[HttpError, B] =
    pool.acquire(host, port, poolScheme(requestWithDefaults)).flatMap { conn =>
      state.beginHop(conn)
      val hopWork: Eru[HttpError, B] =
        for {
          channelAndProtocol <- acquireChannel(conn, requestWithDefaults)
          (channel, isHttp2) = channelAndProtocol
          result <- (channel, isHttp2) match {
            case (ssl: SSLSocketChannel, true) =>
              runH2StreamingHop(
                conn,
                ssl,
                originalRequest,
                requestWithDefaults,
                redirectCount,
                state,
                use
              )
            case _ =>
              runHttp1StreamingHop(
                conn,
                channel,
                originalRequest,
                requestWithDefaults,
                redirectCount,
                state,
                use
              )
          }
        } yield result
      hopWork.attempt
        .flatMap(outcome => cleanupHopAfterFailure(state).flatMap(_ => fromResult(outcome)))
    }

  private def runHttp1StreamingHop[B](
    conn: PooledConnection,
    channel: RWChannel,
    originalRequest: Request[Body],
    requestWithDefaults: Request[Body],
    redirectCount: Int,
    state: ScopedState,
    use: Response[Body] => Eru[HttpError, B]
  ): Eru[HttpError, B] =
    for {
      requestWithFraming <- prepareHttp1Request(requestWithDefaults)
      isHttps = requestWithDefaults.uri.scheme.contains("https")
      buffer <- pool.getBuffer(conn)
      _ <- writeHttp1Request(channel, requestWithFraming, buffer)
      reader <- getHttp1Reader(conn, channel, isHttps)
      _ <- Eru.effect { reader.readTimeoutMillis = perReadTimeoutMillis }
        .mapError(e => HttpError.NetworkError(s"Failed to set read timeout: ${e.getMessage}", Some(e)))
      parsed <- parseHttp1StreamingResponse(reader, requestWithDefaults.method)
      _ <- updateCookieJar(requestWithDefaults.uri, parsed.headers)
      result <-
        if config.followRedirects && isRedirect(parsed.status) && redirectCount < config.maxRedirects then {
          buildRedirectRequest(originalRequest, parsed.status, parsed.headers).flatMap { nextRequest =>
            cleanupHopAfterFailure(state).flatMap { _ =>
              sendStreamingInternal(nextRequest, redirectCount + 1, state, use)
            }
          }
        } else {
          handleStreamingFinalResponse(reader, parsed, state, use)
        }
    } yield result

  private def runH2StreamingHop[B](
    conn: PooledConnection,
    sslChannel: SSLSocketChannel,
    originalRequest: Request[Body],
    requestWithDefaults: Request[Body],
    redirectCount: Int,
    state: ScopedState,
    use: Response[Body] => Eru[HttpError, B]
  ): Eru[HttpError, B] =
    for {
      h2conn <- obtainH2Connection(conn, sslChannel)
      requestWithCookies <- addCookiesIfNeeded(requestWithDefaults)
      requestWithType <- addContentTypeIfNeeded(requestWithCookies)
      bodyBytes <- h2RequestBodyBytes(requestWithType)
      headers = h2RequestHeaders(requestWithType)
      method = requestWithType.method.value
      authority = NativeHttpClient.h2Authority(requestWithType.uri)
      scheme = requestWithType.uri.scheme.getOrElse("https")
      path = h2RequestPath(requestWithType.uri)
      expectedStreamId <- h2conn.connection.nextStreamId
      sendFiber <- runtime.fork(
        h2conn
          .sendRequest(method, path, authority, scheme, headers, bodyBytes)
          .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
          .mapError {
            case _: TimeoutException => HttpError.TimeoutError(s"H2 request timeout after ${config.requestTimeout}")
            case e: H2Error => h2ErrorToHttpError(e)
            case e: Throwable => HttpError.NetworkError(s"H2 request error: ${e.getMessage}", Some(e))
          }
      )
      _ <- Eru.effect { state.registerH2Send(sendFiber, expectedStreamId) }
        .mapError(e => HttpError.NetworkError(s"Failed to register H2 send fiber: ${e.getMessage}", Some(e)))
      responseData <- h2conn
        .receiveResponseStreaming(expectedStreamId, config.maxResponseBytes)
        .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
        .mapError {
          case _: TimeoutException => HttpError.TimeoutError(s"H2 response timeout after ${config.requestTimeout}")
          case e: H2Error => h2ErrorToHttpError(e)
          case e: Throwable => HttpError.NetworkError(s"H2 response error: ${e.getMessage}", Some(e))
        }
      (responseHeaders, responseChunkStream) = responseData
      (statusCode, httpHeaders) <- validateH2StatusAndHeaders(responseHeaders)
      _ <- validateH2ContentLength(responseHeaders)
      body: Body = responseChunkStream match {
        case None => Body.Empty
        case Some(chunks) => Body.Stream(Eru.succeed(withH2ReadTimeout(chunks)), None, None)
      }
      parsed = Response(statusCode, httpHeaders, body, HttpVersion.HTTP_2_0)
      validated <- parsed.validate.mapError(HttpError.InvalidResponse.apply)
      _ <- updateCookieJar(requestWithDefaults.uri, validated.headers)
      result <-
        if config.followRedirects && isRedirect(validated.status) && redirectCount < config.maxRedirects then {
          buildRedirectRequest(originalRequest, validated.status, validated.headers).flatMap { nextRequest =>
            cleanupHopAfterFailure(state).flatMap { _ =>
              sendStreamingInternal(nextRequest, redirectCount + 1, state, use)
            }
          }
        } else {
          handleH2StreamingFinalResponse(h2conn, validated, state, use)
        }
    } yield result

  private def withH2ReadTimeout(stream: ChunkStream): ChunkStream =
    ChunkStream.eval {
      stream.pull
        .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
        .attempt
        .map {
          case Result.Success(None) => ChunkStream.Empty
          case Result.Success(Some((chunk, rest))) =>
            ChunkStream.single(chunk) ++ withH2ReadTimeout(rest)
          case Result.Failure(_: TimeoutException) =>
            ChunkStream.fail(HttpError.TimeoutError(s"Read timeout after ${config.requestTimeout}"))
          case Result.Failure(error: HttpError) =>
            ChunkStream.fail(error)
          case Result.Failure(error: Throwable) =>
            ChunkStream.fail(HttpError.NetworkError(s"Read error: ${error.getMessage}", Some(error)))
        }
    }

  private def handleH2StreamingFinalResponse[B](
    h2conn: H2ClientConnection,
    parsed: Response[Body],
    state: ScopedState,
    use: Response[Body] => Eru[HttpError, B]
  ): Eru[HttpError, B] =
    for {
      decodedResponse <- prepareStreamingBody(parsed, state)
      interceptedResponse <- interceptResponse(decodedResponse)
      useOutcome <- use(interceptedResponse).attempt
      result <- finalizeH2FinalResponse(h2conn, state, useOutcome)
    } yield result

  private def h2SendFailure(exit: Exit[HttpError, Int], expectedStreamId: Int): Option[HttpError] =
    exit match {
      case Exit.Success(streamId) if streamId == expectedStreamId => None
      case Exit.Success(streamId) =>
        Some(HttpError.ProtocolError(s"Stream ID mismatch: expected $expectedStreamId, got $streamId", "RFC 9113"))
      case Exit.Failure(error) => Some(error)
      case Exit.Die(throwable) =>
        Some(HttpError.NetworkError(s"Send fiber died: ${throwable.getMessage}", Some(throwable)))
      case Exit.Interrupt(_, _) => Some(HttpError.NetworkError("Send fiber was interrupted", None))
    }

  private def awaitH2SendForReuse(
    fiber: Fiber[HttpError, Int],
    expectedStreamId: Int
  ): Eru[Nothing, Option[HttpError]] =
    fiber.await
      .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
      .map(exit => h2SendFailure(exit, expectedStreamId))
      .mapError {
        case _: TimeoutException => HttpError.TimeoutError(s"H2 request timeout after ${config.requestTimeout}")
        case e: Throwable => HttpError.NetworkError(s"H2 request error: ${e.getMessage}", Some(e))
      }
      .attempt
      .flatMap {
        case Result.Success(failure) => Eru.succeed(failure)
        case Result.Failure(timeoutError) =>
          interruptAndAwaitH2Send(fiber).map(_ => Some(timeoutError))
      }

  private def settleH2SendForCleanup(
    fiber: Fiber[HttpError, Int],
    expectedStreamId: Int
  ): Eru[Nothing, Option[HttpError]] =
    fiber.await
      .timeout(java.time.Duration.ofMillis(1))
      .attempt
      .flatMap {
        case Result.Success(exit) => Eru.succeed(h2SendFailure(exit, expectedStreamId))
        case Result.Failure(_) => interruptAndAwaitH2Send(fiber).map(_ => None)
      }

  private def finalizeH2FinalResponse[B](
    h2conn: H2ClientConnection,
    state: ScopedState,
    useOutcome: Result[HttpError, B]
  ): Eru[HttpError, B] = {
    val callbackSucceeded = useOutcome match {
      case Result.Success(_) => true
      case Result.Failure(_) => false
    }
    state.closeDecompressor()
    val completedClean = state.isUnderlyingClean
    val underlyingFailure = state.underlyingFailure
    val decompressionFailure = state.decompressorFailure
    val reusableNeedsSend = callbackSucceeded && completedClean
    val sendOutcome: Eru[Nothing, Option[HttpError]] =
      state.claimH2Send() match {
        case None => Eru.succeed(None)
        case Some((fiber, expectedStreamId)) =>
          if reusableNeedsSend then awaitH2SendForReuse(fiber, expectedStreamId)
          else settleH2SendForCleanup(fiber, expectedStreamId)
      }
    for {
      sendFailure <- sendOutcome
      goingAway <- h2conn.connection.isGoingAway
      reusable = callbackSucceeded && completedClean && sendFailure.isEmpty && !goingAway
      _ <- state.claimConnection() match {
        case None => Eru.unit
        case Some(claimedConn) =>
          if reusable then pool.release(claimedConn).attempt.map(_ => ())
          else pool.remove(claimedConn).attempt.map(_ => ())
      }
      result <- useOutcome match {
        case Result.Failure(error) => Eru.fail(error)
        case Result.Success(value) =>
          sendFailure.orElse(underlyingFailure).orElse(decompressionFailure) match {
            case Some(error) => Eru.fail(error)
            case None => Eru.succeed(value)
          }
      }
    } yield result
  }

  private def handleStreamingFinalResponse[B](
    reader: BufferedSocketReader,
    parsed: Response[Body],
    state: ScopedState,
    use: Response[Body] => Eru[HttpError, B]
  ): Eru[HttpError, B] =
    for {
      decodedResponse <- prepareStreamingBody(parsed, state)
      interceptedResponse <- interceptResponse(decodedResponse)
      useOutcome <- use(interceptedResponse).attempt
      result <- finalizeFinalResponse(reader, decodedResponse, state, useOutcome)
    } yield result

  private def prepareStreamingBody(
    response: Response[Body],
    state: ScopedState
  ): Eru[HttpError, Response[Body]] =
    response.body match {
      case streamBody: Body.Stream =>
        for {
          rawStream <- streamBody.chunks
          tracked = trackRawChunkStream(rawStream, state)
          result <-
            streamingContentEncoding(response.headers) match {
              case Some(encoding) if config.automaticDecompression && Compression.isSupported(encoding) =>
                Compression
                  .decompressChunks(tracked, encoding, config.maxDecompressedBytes)
                  .mapError(decompressionFailure)
                  .map { decompressor =>
                    state.registerDecompressor(decompressor)
                    val adapted = decompressorChunkStream(decompressor, state)
                    val headersWithoutEncoding = response.headers.remove(HeaderNames.ContentEncoding)
                    val updatedHeaders = headersWithoutEncoding.remove(HeaderNames.ContentLength)
                    response.copy(
                      headers = updatedHeaders,
                      body = Body.Stream(Eru.succeed(adapted), None, streamBody.mediaType)
                    )
                  }
              case _ =>
                Eru.succeed(
                  response.copy(
                    body = Body.Stream(Eru.succeed(tracked), streamBody.contentLength, streamBody.mediaType)
                  )
                )
            }
        } yield result

      case _ =>
        state.markUnderlyingCompleted()
        if config.automaticDecompression then decompressResponse(response) else Eru.succeed(response)
    }

  private def streamingContentEncoding(headers: Headers): Option[ContentEncoding] =
    headers.getFirst(HeaderNames.ContentEncoding).flatMap(header => parseContentEncoding(header.value))

  private def trackRawChunkStream(raw: ChunkStream, state: ScopedState): ChunkStream =
    ChunkStream.eval {
      raw.pull.attempt.map {
        case Result.Success(None) =>
          state.markUnderlyingCompleted()
          ChunkStream.Empty
        case Result.Success(Some((chunk, rest))) =>
          ChunkStream.single(chunk) ++ trackRawChunkStream(rest, state)
        case Result.Failure(error) =>
          state.markUnderlyingFailure(error)
          ChunkStream.fail(mapRawStreamError(error))
      }
    }

  private def mapRawStreamError(error: HttpError): HttpError = error match {
    case _: HttpError.PayloadTooLarge => bodyTooLarge("maxResponseBytes", config.maxResponseBytes)
    case other => other
  }

  private def decompressorChunkStream(
    decompressor: Compression.ChunkDecompressor,
    state: ScopedState
  ): ChunkStream =
    ChunkStream.eval {
      decompressor.pull.attempt.map {
        case Result.Success(None) =>
          state.markDecompressorCompleted()
          closeDecompressorQuietly(decompressor)
          ChunkStream.Empty
        case Result.Success(Some(chunk)) =>
          ChunkStream.single(chunk) ++ decompressorChunkStream(decompressor, state)
        case Result.Failure(error) =>
          val mapped = mapCompressionError(error, state)
          state.markDecompressorFailure(mapped)
          closeDecompressorQuietly(decompressor)
          ChunkStream.fail(mapped)
      }
    }

  private def closeDecompressorQuietly(decompressor: Compression.ChunkDecompressor): Unit =
    try decompressor.close()
    catch { case NonFatal(_) => () }

  private def mapCompressionError(error: Compression.CompressionError, state: ScopedState): HttpError =
    state.underlyingFailure match {
      case Some(_: HttpError.PayloadTooLarge) => bodyTooLarge("maxResponseBytes", config.maxResponseBytes)
      case Some(failure) => failure
      case None => decompressionFailure(error)
    }

  private def finalizeFinalResponse[B](
    reader: BufferedSocketReader,
    responseForReuse: Response[Body],
    state: ScopedState,
    useOutcome: Result[HttpError, B]
  ): Eru[HttpError, B] = {
    val completedClean = state.isUnderlyingClean
    val hasExtraBytes = completedClean && reader.hasBufferedData
    val callbackSucceeded = useOutcome match {
      case Result.Success(_) => true
      case Result.Failure(_) => false
    }
    val reusable =
      callbackSucceeded && completedClean && !hasExtraBytes && shouldReuseConnection(responseForReuse)
    state.closeDecompressor()
    val cleanup: Eru[HttpError, Unit] =
      state.claimConnection() match {
        case None => Eru.unit
        case Some(claimedConn) =>
          if reusable then {
            Eru.effect { reader.readTimeoutMillis = 0 }.attempt.flatMap { _ =>
              pool.release(claimedConn).attempt.map(_ => ())
            }
          } else {
            pool.remove(claimedConn).attempt.map(_ => ())
          }
      }
    cleanup.flatMap { _ =>
      if hasExtraBytes then
        Eru.fail(
          HttpError.ProtocolError(
            "Unexpected bytes after the response body; the connection cannot be reused",
            "RFC 9112 Section 6"
          )
        )
      else fromResult(useOutcome)
    }
  }

  /** Apply cookies, Content-Type, Content-Length, and chunked framing to an HTTP/1.1 request. */
  private def prepareHttp1Request(request: Request[Body]): Eru[HttpError, Request[Body]] =
    for {
      requestWithCookies <- addCookiesIfNeeded(request)

      requestWithType <- addContentTypeIfNeeded(requestWithCookies)

      requestWithContentLength <-
        if !requestWithType.headers.contains(HeaderNames.ContentLength) then {
          requestWithType.body match {
            case Body.Empty => Eru.succeed(requestWithType)
            case t: Body.Text =>
              requestWithType.headers
                .add(HeaderNames.ContentLength, t.bytes.length.toString)
                .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid Content-Length: $e", "RFC 9110")))
                .map(newHeaders => requestWithType.copy(headers = newHeaders))
            case Body.Binary(bytes, _) =>
              requestWithType.headers
                .add(HeaderNames.ContentLength, bytes.length.toString)
                .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid Content-Length: $e", "RFC 9110")))
                .map(newHeaders => requestWithType.copy(headers = newHeaders))
            case Body.Stream(_, contentLength, _) =>
              contentLength match {
                case Some(length) =>
                  requestWithType.headers
                    .add(HeaderNames.ContentLength, length.toString)
                    .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid Content-Length: $e", "RFC 9110")))
                    .map(newHeaders => requestWithType.copy(headers = newHeaders))
                case None =>
                  Eru.succeed(requestWithType)
              }
          }
        } else {
          Eru.succeed(requestWithType)
        }

      requestWithFraming <-
        requestWithContentLength.body match {
          case Body.Stream(_, None, _) if !requestWithContentLength.headers.contains(HeaderNames.TransferEncoding) =>
            requestWithContentLength.headers
              .add(HeaderNames.TransferEncoding, "chunked")
              .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid Transfer-Encoding: $e", "RFC 9110")))
              .map(newHeaders => requestWithContentLength.copy(headers = newHeaders))
          case _ => Eru.succeed(requestWithContentLength)
        }
    } yield requestWithFraming

  private def writeHttp1Request(
    channel: RWChannel,
    request: Request[Body],
    buffer: java.nio.ByteBuffer
  ): Eru[HttpError, Unit] =
    HttpWriter
      .writeRequestWithBuffer(channel, request, buffer)
      .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
      .mapError {
        case _: TimeoutException => HttpError.TimeoutError(s"Write timeout after ${config.requestTimeout}")
        case e: HttpError => e
        case e: Throwable => HttpError.NetworkError(s"Write error: ${e.getMessage}", Some(e))
      }

  private def getHttp1Reader(
    conn: PooledConnection,
    channel: RWChannel,
    isHttps: Boolean
  ): Eru[HttpError, BufferedSocketReader] =
    if isHttps then {
      pool.getSSLReader(conn).flatMap {
        case Some(existingReader) =>
          Eru.succeed(existingReader)
        case None =>
          val newReader = new BufferedSocketReader(channel)
          pool.setSSLReader(conn, newReader).map(_ => newReader)
      }
    } else {
      pool.getReader(conn)
    }

  /** Parse an HTTP/1.1 response and validate it with `Response.validate`.
    *
    * A validation failure maps to `HttpError.InvalidResponse`; the connection is removed through
    * the existing request failure path. Validation runs before decompression, redirect handling,
    * response interceptors, or body decoding.
    */
  private def parseHttp1Response(
    reader: BufferedSocketReader,
    method: Method
  ): Eru[HttpError, Response[Body]] =
    parseHttp1ResponseWith(reader, method, streamFixedBodies = false)

  /** Parse an HTTP/1.1 response for the scoped streaming path, returning a fixed `Content-Length`
    * body as a live `Body.Stream` before the full body is read, then validate it with
    * `Response.validate`. Raw and decompressed caps, timeouts, and failures follow the same mapped
    * shapes as the materializing path.
    */
  private def parseHttp1StreamingResponse(
    reader: BufferedSocketReader,
    method: Method
  ): Eru[HttpError, Response[Body]] =
    parseHttp1ResponseWith(reader, method, streamFixedBodies = true)

  private def parseHttp1ResponseWith(
    reader: BufferedSocketReader,
    method: Method,
    streamFixedBodies: Boolean
  ): Eru[HttpError, Response[Body]] = {
    val parsed =
      if streamFixedBodies then
        HttpParser.parseResponseWithReaderStreaming(reader, maxBodySize = parserBodyLimit, requestMethod = Some(method))
      else HttpParser.parseResponseWithReader(reader, maxBodySize = parserBodyLimit, requestMethod = Some(method))
    parsed
      .timeout(java.time.Duration.ofMillis(config.requestTimeout.toMillis))
      .mapError {
        case _: TimeoutException => HttpError.TimeoutError(s"Read timeout after ${config.requestTimeout}")
        case _: HttpError.PayloadTooLarge =>
          bodyTooLarge("maxResponseBytes", config.maxResponseBytes)
        case e: HttpError => e
        case e: Throwable => HttpError.NetworkError(s"Read error: ${e.getMessage}", Some(e))
      }
      .flatMap(response => response.validate.mapError(HttpError.InvalidResponse.apply))
  }

  /** Add Content-Type from the body's declared media type if the header is not already set.
    *
    * Body variants carry an optional MediaType; without this header servers cannot know how to
    * parse the payload (RFC 9110 Section 8.3). An explicitly set Content-Type header always wins.
    */
  private def addContentTypeIfNeeded(request: Request[Body]): Eru[HttpError, Request[Body]] = {
    request.body.mediaType match {
      case Some(mediaType) if !request.headers.contains(HeaderNames.ContentType) =>
        request.headers
          .add(HeaderNames.ContentType, mediaType.value)
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid Content-Type: $e", "RFC 9110")))
          .map(newHeaders => request.copy(headers = newHeaders))
      case _ => Eru.succeed(request)
    }
  }

  /** Add cookies from cookie jar if configured. */
  private def addCookiesIfNeeded(request: Request[Body]): Eru[HttpError, Request[Body]] = {
    config.cookieJar match {
      case Some(jar) =>
        jar.getCookies(request.uri).flatMap { cookies =>
          if cookies.nonEmpty then {
            val cookieHeader = cookies.map(_.toCookieHeader).mkString("; ")
            request.headers
              .add(HeaderNames.Cookie, cookieHeader)
              .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid cookie: $e", "RFC 6265")))
              .map(newHeaders => request.copy(headers = newHeaders))
          } else {
            Eru.succeed(request)
          }
        }
      case None => Eru.succeed(request)
    }
  }

  /** Convert H2Error to HttpError. */
  private def h2ErrorToHttpError(e: H2Error): HttpError = e match {
    case H2Error.ConnectionError(code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 connection error ($code): ${msg.getOrElse("")}", "RFC 9113")
    case H2Error.StreamError(streamId, code, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId error ($code): ${msg.getOrElse("")}", "RFC 9113")
    case H2Error.InvalidFrame(msg, _) =>
      HttpError.ProtocolError(s"HTTP/2 invalid frame: $msg", "RFC 9113")
    case H2Error.InvalidPreface(msg) =>
      HttpError.ProtocolError(s"HTTP/2 invalid preface: $msg", "RFC 9113 Section 3.4")
    case H2Error.FlowControlViolation(_, msg) =>
      HttpError.ProtocolError(s"HTTP/2 flow control error: $msg", "RFC 9113 Section 5.2")
    case H2Error.StreamStateViolation(streamId, msg) =>
      HttpError.ProtocolError(s"HTTP/2 stream $streamId state error: $msg", "RFC 9113 Section 5.1")
    case H2Error.SettingsError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 settings error: $msg", "RFC 9113 Section 6.5")
    case H2Error.CompressionError(msg) =>
      HttpError.ProtocolError(s"HTTP/2 compression error: $msg", "RFC 7541")
    case H2Error.ProtocolViolation(msg, code) =>
      HttpError.ProtocolError(s"HTTP/2 protocol violation ($code): $msg", "RFC 9113")
    case H2Error.BodyTooLarge(_, size, limit) =>
      bodyTooLarge("maxResponseBytes", limit, size)
    case H2Error.NetworkError(msg, cause) =>
      HttpError.NetworkError(s"HTTP/2 network error: $msg", cause)
  }

  /** Parser caps are Int; values above Int.MaxValue are enforced when the body is materialized. */
  private def parserBodyLimit: Int =
    math.min(config.maxResponseBytes, Int.MaxValue.toLong).toInt

  private def bodyTooLarge(key: String, limit: Long, actual: Long = -1): HttpError =
    HttpError.NetworkError(
      if actual >= 0 then s"Response body exceeds $key=$limit bytes (received $actual)"
      else s"Response body exceeds $key=$limit bytes",
      None
    )

  private def decompressionFailure(error: Compression.CompressionError): HttpError =
    HttpError.NetworkError(
      s"Decompression failed (maxDecompressedBytes=${config.maxDecompressedBytes}): ${error.message}",
      None
    )

  /** Automatically decompress response body based on Content-Encoding header.
    *
    * If Content-Encoding header is present and matches a supported encoding (gzip, deflate, br),
    * decompress the body and remove the Content-Encoding header. For binary bodies the
    * Content-Length header is replaced with the decompressed length; for streams it is removed
    * because the length becomes unknown. `identity` and unsupported encodings return the body
    * unchanged.
    */
  private def decompressResponse(response: Response[Body]): Eru[HttpError, Response[Body]] = {
    response.headers.getFirst(HeaderNames.ContentEncoding) match {
      case None =>
        Eru.succeed(response)

      case Some(encodingHeader) =>
        parseContentEncoding(encodingHeader.value) match {
          case Some(enc) =>
            response.body match {
              case Body.Empty => Eru.succeed(response)

              case Body.Text(text, mediaType, charset) =>
                val bytes = Bytes.fromString(text, charset)
                Compression
                  .decompress(bytes, enc, config.maxDecompressedBytes)
                  .flatMap { decompressed =>
                    val decompressedText = decompressed.asString(charset)
                    val headersWithoutEncoding = response.headers.remove(HeaderNames.ContentEncoding)
                    Eru.succeed(
                      response.copy(
                        headers = headersWithoutEncoding,
                        body = Body.Text(decompressedText, mediaType, charset)
                      )
                    )
                  }
                  .mapError(decompressionFailure)

              case Body.Binary(bytes, mediaType) =>
                Compression
                  .decompress(bytes, enc, config.maxDecompressedBytes)
                  .flatMap { decompressed =>
                    val headersWithoutEncoding = response.headers.remove(HeaderNames.ContentEncoding)
                    val updatedHeaders =
                      response.headers.getFirst(HeaderNames.ContentLength) match {
                        case Some(_) =>
                          headersWithoutEncoding
                            .set(HeaderNames.ContentLength, decompressed.length.toString)
                            .attempt
                            .map {
                              case Result.Success(h) => h
                              case Result.Failure(_) => headersWithoutEncoding
                            }
                        case None => Eru.succeed(headersWithoutEncoding)
                      }
                    updatedHeaders.map { headers =>
                      response.copy(
                        headers = headers,
                        body = Body.Binary(decompressed, mediaType)
                      )
                    }
                  }
                  .mapError(decompressionFailure)

              case Body.Stream(chunks, _, mediaType) =>
                chunks.flatMap { stream =>
                  Compression
                    .decompressStream(stream, enc, config.maxDecompressedBytes)
                    .flatMap { decompressedStream =>
                      val headersWithoutEncoding = response.headers.remove(HeaderNames.ContentEncoding)
                      val updatedHeaders = headersWithoutEncoding.remove(HeaderNames.ContentLength)
                      Eru.succeed(
                        response.copy(
                          headers = updatedHeaders,
                          body = Body.Stream(Eru.succeed(decompressedStream), None, mediaType)
                        )
                      )
                    }
                    .mapError(decompressionFailure)
                }
            }

          case None =>
            Eru.succeed(response)
        }
    }
  }

  private def parseContentEncoding(value: String): Option[ContentEncoding] =
    value.toLowerCase(java.util.Locale.ROOT).trim match {
      case "gzip" => Some(ContentEncoding.Gzip)
      case "deflate" => Some(ContentEncoding.Deflate)
      case "br" => Some(ContentEncoding.Brotli)
      case "identity" => None
      case _ => None
    }

  /** Determine if a connection should be reused based on HTTP/1.1 keep-alive semantics.
    *
    * Connection is reused if:
    *   - Response doesn't have Connection: close
    *   - HTTP/1.1 (keep-alive is default) OR has Connection: keep-alive
    */
  private def shouldReuseConnection(response: Response[?]): Boolean = {
    val connHeader = response.headers
      .getFirst(HeaderNames.Connection)
      .map(_.value.toLowerCase(java.util.Locale.ROOT))

    val hasClose = connHeader.contains("close")
    val isHttp11 = response.version == HttpVersion.HTTP_1_1
    val hasKeepAlive = connHeader.contains("keep-alive")

    !hasClose && (isHttp11 || hasKeepAlive)
  }

  /** Wrap socket with TLS/SSL
    *
    * Creates an SSLSocketChannel that encrypts/decrypts data transparently. The handshake is
    * performed synchronously (fine on Virtual Threads).
    */
  private def wrapWithTLS(
    socket: SocketChannel,
    host: String,
    port: Int,
    ctx: SSLContext
  ): Eru[HttpError, SSLSocketChannel] =
    Eru.effect {
      val alpnProtocols =
        if config.enableHttp2 then SSLSocketChannel.Http2Protocols else SSLSocketChannel.Http1Protocols
      val sslChannel = SSLSocketChannel.client(
        socket,
        ctx,
        host,
        port,
        verifyHostname = config.tlsConfig.verifyHostname,
        alpnProtocols = alpnProtocols,
        protocols = config.tlsConfig.protocols,
        cipherSuites = config.tlsConfig.cipherSuites,
        namedGroups = config.tlsConfig.namedGroups
      )
      sslChannel.doHandshake()
      sslChannel
    }.mapError(e => HttpError.NetworkError(s"TLS handshake failed: ${e.getMessage}", Some(e)))

  private def hadSupportedEncoding(response: Response[Body]): Boolean =
    response.headers.getFirst(HeaderNames.ContentEncoding).exists { header =>
      header.value.toLowerCase(java.util.Locale.ROOT).trim match {
        case "gzip" | "deflate" | "br" => true
        case _ => false
      }
    }

  /** Convert response body to Bytes, enforcing the materialization cap.
    *
    * With automatic decompression enabled, the post-decompression limit applies; otherwise the raw
    * limit applies. The check also covers an in-memory body installed by a response interceptor.
    * Streams are accumulated with the check on each chunk, before the append.
    */
  private def convertBodyToBytes(
    response: Response[Body],
    limit: Long,
    key: String
  ): Eru[HttpError, Response[Bytes]] = {

    def checked(bytes: Bytes): Eru[HttpError, Response[Bytes]] =
      if bytes.length > limit then Eru.fail(bodyTooLarge(key, limit, bytes.length))
      else Eru.succeed(response.copy(body = bytes))

    response.body match {
      case Body.Empty =>
        Eru.succeed(response.copy(body = Bytes.empty))
      case t: Body.Text =>
        checked(t.bytes)
      case Body.Binary(b, _) =>
        checked(b)
      case stream: Body.Stream =>
        collectStreamBounded(stream, limit, key).map(bytes => response.copy(body = bytes))
    }
  }

  /** Collect a stream under a byte cap, sharing the error mapping between `send` and `execute`.
    */
  private def collectStreamBounded(stream: Body.Stream, limit: Long, key: String): Eru[HttpError, Bytes] =
    stream.chunks
      .flatMap(chunks => collectBounded(chunks, limit, key))
      .mapError {
        case _: HttpError.PayloadTooLarge => bodyTooLarge(key, limit)
        case e: HttpError => e
      }

  /** Collect a chunk stream into Bytes, failing before a chunk would cross the cap. */
  private def collectBounded(stream: ChunkStream, limit: Long, key: String): Eru[HttpError, Bytes] = {
    def loop(
      acc: java.io.ByteArrayOutputStream,
      total: Long,
      remaining: ChunkStream
    ): Eru[HttpError, Bytes] =
      remaining.pull.flatMap {
        case None => Eru.succeed(Bytes.fromArray(acc.toByteArray))
        case Some((chunk, rest)) =>
          val next = total + chunk.bytes.length
          if next > limit then Eru.fail(bodyTooLarge(key, limit, next))
          else {
            acc.write(chunk.bytes.unsafeArray, 0, chunk.bytes.length)
            loop(acc, next, rest)
          }
      }
    loop(new java.io.ByteArrayOutputStream(), 0L, stream)
  }

  /** Add standard request headers (Host, Connection, Accept-Encoding) in a single TreeMap update.
    *
    * Collects all headers to add, validates them, then builds one updated Headers via
    * fromValidatedPairs. Host is always added for HTTP/1.1 when the request does not set it (RFC
    * 9110 §7.2: a client MUST send Host in every HTTP/1.1 request). Content-Type is added from the
    * body's declared media type (RFC 9110 Section 8.3); an explicitly set Content-Type header
    * always wins. Content-Type is applied before validation so a QUERY with a typed body satisfies
    * its Content-Type requirement (RFC 10008 Section 2).
    */
  private def addStandardHeaders[A](request: Request[A]): Eru[HttpError, Request[A]] = {
    for {
      hostPair <-
        if request.headers.contains(HeaderNames.Host) then Eru.succeed(List.empty[(String, String)])
        else {
          for {
            host <- Eru.fromOption(
              request.uri.host,
              HttpError.InvalidRequest(InvalidRequest("Missing host in URI", "RFC 9110"))
            )
            hostValue = Uri.hostHeader(request.uri.scheme, host, request.uri.port.map(_.value))
          } yield List((HeaderNames.Host, hostValue))
        }

      connectionPair =
        if request.headers.contains(HeaderNames.Connection) then List.empty
        else List((HeaderNames.Connection, "keep-alive"))

      encodingPair =
        if !config.automaticDecompression || request.headers.contains(HeaderNames.AcceptEncoding) then List.empty
        else {
          val encodings = config.acceptEncoding.map(_.value).mkString(", ")
          if encodings.nonEmpty then List((HeaderNames.AcceptEncoding, encodings)) else List.empty
        }

      contentTypePair =
        if request.headers.contains(HeaderNames.ContentType) then List.empty
        else {
          @scala.annotation.nowarn("msg=pattern selector should be an instance of Matchable")
          val mediaType: Option[MediaType] = request.body match {
            case b: Body => b.mediaType
            case _ => None
          }
          mediaType.map(mt => (HeaderNames.ContentType, mt.value)).toList
        }

      allPairs = hostPair ++ connectionPair ++ encodingPair ++ contentTypePair

      result <-
        if allPairs.isEmpty then Eru.succeed(request)
        else {
          allPairs
            .foldLeft(Eru.succeed(List.empty[(String, HeaderValue)]): Eru[HttpError, List[(String, HeaderValue)]]) {
              case (accEru, (name, value)) =>
                accEru.flatMap { acc =>
                  HeaderName
                    .parse(name)
                    .flatMap(_ => HeaderValue.parse(value))
                    .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110")))
                    .map(hv => acc :+ (name, hv))
                }
            }
            .map { validatedPairs =>
              val extra = Headers.fromValidatedPairs(validatedPairs)
              request.copy(headers = request.headers ++ extra)
            }
        }
    } yield result
  }

  /** Get port from URI
    */
  private def getPort(uri: Uri): Eru[HttpError, Int] =
    Eru.succeed(uri.port.map(_.value).orElse(Uri.defaultPort(uri.scheme)).getOrElse(80))

  /** Handle HTTP redirect.
    *
    * Location carries a URI reference; it is resolved against the effective request URI (RFC 9110
    * Section 10.2.2, RFC 3986 Section 5.2). On a 303 See Other response, any method other than GET
    * or HEAD becomes GET, the request body and content headers are removed, and other headers are
    * preserved subject to the credential policy (RFC 9110 Section 15.4.4); a 303 after GET or HEAD
    * keeps that method and carries no body. Per RFC 10008 Section 2.5, this also converts a QUERY
    * to a GET on the new target URI without the query content. For 301, 302, 307, and 308, the
    * request method, body, and headers are repeated unchanged (the POST-to-GET exceptions of RFC
    * 9110 Section 15.4.2 do not apply to QUERY). On a cross-origin redirect, origin-scoped
    * credentials (Authorization, Proxy-Authorization, and an explicitly set Cookie) are dropped,
    * following the RFC 9110 Section 11.5 protection-space reasoning (a protection space cannot
    * extend outside its server); jar-managed cookies are re-evaluated against the target URI with
    * RFC 6265 domain matching, so a cookie whose domain spans both origins (for example
    * Domain=example.com set from www.example.com) may still be attached after a redirect to a
    * sibling subdomain. The copied request carries the old Host header, so standard headers are
    * regenerated from the new target URI (RFC 9110 Section 7.2).
    */
  private def handleRedirect(
    originalRequest: Request[Body],
    response: Response[Bytes],
    redirectCount: Int
  ): Eru[HttpError, Response[Bytes]] =
    for {
      requestWithHeaders <- buildRedirectRequest(originalRequest, response.status, response.headers)
      result <- sendInternal(requestWithHeaders, redirectCount + 1)
    } yield result

  /** Build the next-hop request from a redirect response using the shared redirect policy. */
  private def buildRedirectRequest(
    originalRequest: Request[Body],
    status: StatusCode,
    headers: Headers
  ): Eru[HttpError, Request[Body]] =
    for {
      locationHeader <- Eru.fromOption(
        headers.getFirst(HeaderNames.Location).map(_.value),
        HttpError.ProtocolError("Redirect response missing Location header", "RFC 9110 Section 15.4")
      )
      newUri <- originalRequest.uri.resolve(locationHeader).mapError(HttpError.InvalidUri.apply)

      _ <- {
        val scheme = newUri.scheme.map(_.toLowerCase(java.util.Locale.ROOT))
        val originalScheme = originalRequest.uri.scheme.map(_.toLowerCase(java.util.Locale.ROOT))
        if !scheme.exists(s => s == "http" || s == "https") then
          Eru.fail(
            HttpError.ProtocolError(
              s"Redirect to a non-HTTP scheme: ${newUri.scheme.getOrElse("")}",
              "RFC 9110 Section 10.2.2"
            )
          )
        else if originalScheme.contains("https") && scheme.contains("http") then
          Eru.fail(
            HttpError.ProtocolError(
              "Refusing to follow a redirect from https to http",
              "RFC 9110 Section 10.2.2"
            )
          )
        else Eru.unit
      }

      newRequest =
        if status == StatusCode.SeeOther then {
          val redirectMethod =
            if originalRequest.method == Method.GET || originalRequest.method == Method.HEAD then originalRequest.method
            else Method.GET
          val contentHeaders = List(
            HeaderNames.ContentLength,
            HeaderNames.ContentType,
            HeaderNames.ContentEncoding,
            HeaderNames.TransferEncoding,
            HeaderNames.ContentLanguage,
            HeaderNames.ContentLocation,
            HeaderNames.ContentRange,
            HeaderNames.ContentMD5,
            HeaderNames.ContentDisposition
          )
          val headersWithoutContent =
            contentHeaders.foldLeft(originalRequest.headers)((headers, name) => headers.remove(name))
          originalRequest.copy(
            method = redirectMethod,
            uri = newUri,
            headers = headersWithoutContent,
            body = Body.Empty
          )
        } else originalRequest.copy(uri = newUri)

      requestWithoutCredentials =
        if sameOrigin(originalRequest.uri, newUri) then newRequest
        else {
          newRequest.copy(
            headers = newRequest.headers
              .remove(HeaderNames.Authorization)
              .remove(HeaderNames.ProxyAuthorization)
              .remove(HeaderNames.Cookie)
          )
        }

      stripped = requestWithoutCredentials.copy(headers = requestWithoutCredentials.headers.remove(HeaderNames.Host))
      requestWithHeaders <- addStandardHeaders(stripped)
      _ <- requestWithHeaders.validate.mapError(HttpError.InvalidRequest.apply)
    } yield requestWithHeaders

  /** RFC 6454 origin comparison: scheme, host, and port, with default ports normalized to the
    * scheme defaults.
    */
  private def sameOrigin(a: Uri, b: Uri): Boolean = {
    def effectivePort(uri: Uri): Option[Int] =
      uri.port.map(_.value).orElse(Uri.defaultPort(uri.scheme))

    a.scheme == b.scheme && a.host == b.host && effectivePort(a) == effectivePort(b)
  }

  def shutdown: Eru[Nothing, Unit] =
    pool.shutdown.attempt.map(_ => ())

  def withRequestInterceptor(interceptor: RequestInterceptor): HttpClient =
    new NativeHttpClient(
      config,
      sslContext,
      pool,
      requestInterceptors :+ interceptor,
      responseInterceptors
    )

  def withResponseInterceptor(interceptor: ResponseInterceptor): HttpClient =
    new NativeHttpClient(
      config,
      sslContext,
      pool,
      requestInterceptors,
      responseInterceptors :+ interceptor
    )
}

private[client] object NativeHttpClient {

  /** Build the HTTP/2 `:authority` value for a URI using the shared scheme-aware default-port rule.
    *
    * The scheme defaults to `https` and the host to `localhost` when absent.
    */
  private[client] def h2Authority(uri: Uri): String =
    Uri.hostHeader(
      Some(uri.scheme.getOrElse("https")),
      uri.host.getOrElse("localhost"),
      uri.port.map(_.value)
    )

  /** Create a native HTTP client. */
  def create(config: HttpClientConfig)(using runtime: EruRuntime): Eru[HttpError, NativeHttpClient] =
    for {
      sslContext <-
        if config.tlsConfig.enabled then {
          createSSLContext(config.tlsConfig).map(Some(_))
        } else {
          Eru.succeed(None)
        }
      pool <- ConnectionPool.create(config)
    } yield new NativeHttpClient(config, sslContext, pool)

  /** Create SSL context from TLS configuration
    *
    * Configures trust managers and protocol settings based on TlsConfig.
    */
  private def createSSLContext(tlsConfig: TlsConfig): Eru[HttpError, SSLContext] =
    Eru.effect {
      SSLContextFactory.createClientContext(tlsConfig)
    }.mapError(e => HttpError.NetworkError(s"Failed to create SSL context: ${e.getMessage}", Some(e)))
}
