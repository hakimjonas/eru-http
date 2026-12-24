package net.ghoula.eru.http.client

import net.ghoula.eru.*
import net.ghoula.eru.http.*

/** HTTP client built on Eru effects.
  *
  * Operations carry a typed `HttpError` error channel and implement RFC 9110 semantics, with RFC
  * 9112/9113 messaging and RFC 10008 QUERY support.
  */
trait HttpClient {

  /** Executes an HTTP request and decodes the response body.
    *
    * @param request
    *   The HTTP request to execute
    * @tparam A
    *   Request body type
    * @tparam B
    *   Response body type
    * @return
    *   An Eru effect containing the response or an HTTP error
    */
  def execute[A, B](
    request: Request[A]
  )(using encoder: BodyEncoder[A], decoder: BodyDecoder[B]): Eru[HttpError, Response[B]]

  /** Executes an HTTP request and returns the raw response.
    *
    * @param request
    *   The HTTP request to execute
    * @tparam A
    *   Request body type
    * @return
    *   An Eru effect containing the response with raw bytes or an HTTP error
    */
  def send[A](request: Request[A])(using encoder: BodyEncoder[A]): Eru[HttpError, Response[Bytes]]

  /** Executes an HTTP request and gives `use` access to the response headers and body while the
    * connection is still owned by the scope.
    *
    * The default implementation is materializing: it delegates to [[send]] and invokes `use` with
    * the already-received body wrapped in `Body.Binary`. [[NativeHttpClient]] overrides it with a
    * live path for HTTP/1.1 and HTTPS HTTP/2 (ALPN `h2`), so external implementations keep source
    * compatibility.
    *
    * In the live path:
    *
    *   - Request preparation matches [[send]]: standard headers, validation (`InvalidRequest`),
    *     body encoding (`BodyEncodeError`), and request interceptors run once before redirect
    *     following and before any connection is acquired or `use` is invoked. Request interceptors
    *     run inside the scope while the connection is held.
    *   - For HTTP/1.1 chunked and fixed `Content-Length` responses, the parser returns after the
    *     status line and headers, and `use` receives `Response[Body]` whose body is a live
    *     `Body.Stream` before body bytes are pulled. Pulling a chunked stream decodes chunked
    *     frames incrementally; pulling a fixed stream reads bounded chunks of the declared body
    *     with `contentLength = Some(declared)` until exactly that many bytes have been delivered.
    *     HEAD, 204, 304, and `Content-Length: 0` responses arrive as `Body.Empty`.
    *     `Response.version` is the final hop's HTTP/1.1 version.
    *   - For HTTP/2 responses, `use` receives `Response[Body]` with `version = HTTP_2_0` after the
    *     final HEADERS block, with a live `Body.Stream` and `contentLength = None` before DATA is
    *     pulled, or `Body.Empty` when final HEADERS carry END_STREAM (for example bodyless HEAD,
    *     204, and 304). DATA delivery is pull-driven with the existing flow-control credit release
    *     and cumulative `maxResponseBytes` cap; trailers are validated and not exposed. A valid
    *     declared `Content-Length` above `maxResponseBytes`, or a duplicate, non-decimal, or
    *     negative `Content-Length`, fails before `use`. In-memory request bodies are supported;
    *     `Body.Stream` request bodies remain rejected with `HttpError.InvalidRequest` before `use`.
    *   - The existing redirect policy runs before `use`. Intermediate redirect responses are not
    *     passed to `use`; each hop's connection is removed (closing any unread body), the cookie
    *     jar is updated as in [[send]], and the next request uses the existing 303, credential, and
    *     content-header rules. `use` runs exactly once, for the final response, which is also the
    *     redirect response when `followRedirects` is false or `maxRedirects` is reached.
    *   - Response interceptors run in FIFO order on the final `Response[Body]` after response
    *     parsing and decompression setup and before `use`. A failing interceptor removes the
    *     connection and `use` is not invoked.
    *   - Automatic decompression of streaming responses wraps the live stream with
    *     `Compression.decompressChunks` bounded by `maxDecompressedBytes`; `Content-Encoding` and
    *     `Content-Length` are removed and the body's `contentLength` becomes `None` before `use`.
    *     Unsupported encodings, `identity`, and decompression-disabled responses pass through with
    *     headers preserved and, for HTTP/1.1 fixed bodies, the declared `contentLength` kept;
    *     HTTP/2 stream bodies report `contentLength = None` in the pass-through case. Raw body
    *     reads remain bounded by `maxResponseBytes`, with HTTP/1.1 fixed declared lengths and
    *     HTTP/2 declared lengths checked before `use`.
    *   - `requestTimeout` bounds each HTTP/1.1 live stream read through the pooled reader's
    *     per-read deadline. For HTTP/2 it bounds response headers, each stream pull, and the final
    *     await of the request send fiber; a timeout maps to `HttpError.TimeoutError`. The HTTP/1.1
    *     reader deadline is restored before a connection returns to the pool; a removed connection
    *     is closed instead.
    *   - The scope owns the pooled connection and any active decompressor until cleanup completes.
    *     An HTTP/1.1 connection returns to the pool only when `use` succeeds, the underlying parser
    *     stream completed cleanly to `None` (or the parser produced a bodyless or zero-length
    *     response), any decompressor completed, the response is keep-alive eligible, and no unread
    *     bytes remain. An HTTP/2 connection is released to the pool only when `use` succeeds, the
    *     underlying stream completed cleanly to `None` (or the response was bodyless), the
    *     decompressor completed, the request send fiber completed with the expected stream ID, and
    *     no connection or GOAWAY failure occurred. Every other exit, including callback failure, an
    *     early return without consuming the stream, a stream pull failure, a send-fiber failure or
    *     stream-ID mismatch, a redirect hop, or `Connection: close`, removes and closes the
    *     connection (sending GOAWAY for HTTP/2) and closes any active decompressor. If a cleanly
    *     completed HTTP/1.1 body leaves extra bytes in the reader, the scope removes the connection
    *     and fails with `HttpError.ProtocolError`.
    *   - Plain HTTP and HTTPS whose ALPN selects `http/1.1`, or any connection when `enableHttp2`
    *     is false, use the HTTP/1.1 path. HTTPS selected as HTTP/2 by ALPN uses the HTTP/2 path.
    *     Server-side HTTP/2 handler streaming (`Body.Stream` and SSE responses) remains fail-closed
    *     with a 500 response and no stream DATA; this client feature does not change the server
    *     response-streaming boundary.
    *   - A connection permit is held for the whole callback duration, so long-lived streams occupy
    *     global and per-host pool slots. Redirect hops briefly acquire their own connections, and
    *     cleanup frees a permit on every exit path.
    *
    * @param request
    *   The HTTP request to execute
    * @param use
    *   A function that observes the final response and returns the scoped result
    * @tparam A
    *   Request body type
    * @tparam B
    *   Scoped result type
    * @return
    *   An Eru effect containing the callback result or an HTTP error
    */
  def withStreamingResponse[A, B](request: Request[A])(
    use: Response[Body] => Eru[HttpError, B]
  )(using encoder: BodyEncoder[A]): Eru[HttpError, B] =
    send(request).flatMap { response =>
      use(response.copy(body = Body.Binary(response.body)))
    }

  /** Discovers the query media types a resource accepts for QUERY requests (RFC 10008 Section 3) by
    * sending an OPTIONS request and reading the Accept-Query response field.
    *
    * Returns None when the response carries no Accept-Query field; fails with a ProtocolError when
    * the field is present but malformed.
    *
    * @param uri
    *   the target resource URI
    * @return
    *   the parsed Accept-Query value, or None if the resource does not advertise one
    */
  def queryFormats(uri: Uri): Eru[HttpError, Option[AcceptQuery]]

  /** Shuts down the client gracefully, closing all connections.
    *
    * @return
    *   An Eru effect that completes when shutdown is finished
    */
  def shutdown: Eru[Nothing, Unit]

  /** Apply a request interceptor to this client.
    *
    * Interceptors are applied in the order they are added (FIFO).
    *
    * @param interceptor
    *   The request interceptor to apply
    * @return
    *   A new client with the interceptor applied
    */
  def withRequestInterceptor(interceptor: RequestInterceptor): HttpClient

  /** Apply a response interceptor to this client.
    *
    * @param interceptor
    *   The response interceptor to apply
    * @return
    *   A new client with the interceptor applied
    */
  def withResponseInterceptor(interceptor: ResponseInterceptor): HttpClient

  /** Apply both request and response interceptors.
    *
    * @example
    *   {{{ val (reqLog, respLog) = Interceptor.logging(println) client.withInterceptor(reqLog,
    *   respLog) }}}
    */
  inline def withInterceptor(
    request: RequestInterceptor,
    response: ResponseInterceptor
  ): HttpClient =
    withRequestInterceptor(request).withResponseInterceptor(response)
}

object HttpClient {

  /** Creates a new HTTP client with default configuration.
    *
    * @return
    *   An Eru effect containing the created client or an error
    */
  def create(using runtime: EruRuntime): Eru[HttpError, HttpClient] =
    create(HttpClientConfig.default)

  /** Creates a new HTTP client with the specified configuration.
    *
    * @param config
    *   The client configuration
    * @return
    *   An Eru effect containing the created client or an error
    */
  def create(config: HttpClientConfig)(using runtime: EruRuntime): Eru[HttpError, HttpClient] =
    NativeHttpClient.create(config)

  /** Executes a request using a scoped client that is automatically cleaned up.
    *
    * Example: {{{HttpClient.scoped { client => client.send(Request.get(uri)) }}}}
    *
    * @param use
    *   A function that uses the client
    * @tparam A
    *   The result type
    * @return
    *   An Eru effect containing the result or an error
    */
  def scoped[A](use: HttpClient => Eru[HttpError, A])(using runtime: EruRuntime): Eru[HttpError, A] =
    scoped(HttpClientConfig.default)(use)

  /** Executes a request using a scoped client with custom configuration.
    *
    * @param config
    *   The client configuration
    * @param use
    *   A function that uses the client
    * @tparam A
    *   The result type
    * @return
    *   An Eru effect containing the result or an error
    */
  def scoped[A](
    config: HttpClientConfig
  )(use: HttpClient => Eru[HttpError, A])(using runtime: EruRuntime): Eru[HttpError, A] =
    for {
      client <- create(config)
      result <- use(client)
      _ <- client.shutdown
    } yield result
}
