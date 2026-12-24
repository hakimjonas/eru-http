# eru-http API reference

The public surface of @VERSION@. Types marked opaque have validating constructors; there is no public unvalidated constructor. All I/O returns `Eru[E, A]`.

## Core (`net.ghoula.eru.http`)

### Request model

| Type | Description |
|------|-------------|
| `Method` | Opaque HTTP method. `Method.GET`, `POST`, `PUT`, `DELETE`, `HEAD`, `OPTIONS`, `TRACE`, `CONNECT`, `PATCH`, `QUERY`; `Method.parse(String)` validates per RFC 9110 token rules. Extensions: `isSafe`, `isIdempotent`, `isCacheable`, `allowsRequestBody`. QUERY (RFC 10008) is safe, idempotent, and cacheable, and allows a body. |
| `Uri` | Opaque RFC 3986 URI. `Uri.parse(String)` returns `Eru[Uri.InvalidUri, Uri]`; `Uri.parseEither(String)` returns `Either[Uri.InvalidUri, Uri]` synchronously with no `Eru` runtime or effect execution. Both use the same parser and validation scope and return the same values, error messages, and RFC tags. Parsing validates the scheme, authority, IPv6 literal brackets, port range, and RFC 3986 path/query/fragment characters and percent-encoding; raw control characters (0x00-0x1F, 0x7F) are accepted in the path as the documented exception and rejected in the query and fragment. Accessors: `scheme`, `host`, `port`, `path`, `query`, `fragment`. Builders: `withScheme`, `withHost`, `withPath`, and `/` validate with the shared rules and return `Eru[Uri.InvalidUri, Uri]`; `withQueryParam` percent-encodes keys and values code-point-safely; `withPort` returns `Uri`; `withQuery`, `Uri.apply`, `Uri.http`, and `Uri.https` are relaxed raw constructors that do not run parser validation. `resolve(String)` resolves a relative reference per RFC 3986 Section 5.2. |
| `Request[+A]` | Method, URI, headers, body, version. `Request.get`, `post`, `put`, `delete`, `query`; header builders `withContentType`, `withAuthorization`, `withBearerToken`, `addHeader`, `setHeader`; `validate` per RFC 9110 and RFC 10008 (QUERY requires `Content-Type`). |
| `Response[+A]` | Status, headers, body, version. Factories: `ok`, `created`, `noContent`, `movedPermanently`, `badRequest`, `unauthorized`, `methodNotAllowed`, `internalServerError`, `sse`. Builders: `withContentType`, `withLocation`, `withCacheControl`, `withETag`, `withSSE`. Checks: `isSuccess`, `isClientError`, `isServerError`, `isError`. `validate` per RFC 9110. |
| `HttpVersion` | `HTTP_1_0`, `HTTP_1_1`, `HTTP_2_0`, `HTTP_3_0`. |
| `StatusCode` | Opaque 100–599. Named constants for the common codes; `apply(Int)` validates. Extensions: `statusClass`, `isInformational`/`isSuccessful`/`isRedirection`/`isClientError`/`isServerError`/`isError`, `isRetryable`, `isCacheable`, `allowsResponseBody`, `requiredHeaders`, `reasonPhrase`. |
| `StatusClass` | `Informational`, `Successful`, `Redirection`, `ClientError`, `ServerError`. |

### Headers

| Type | Description |
|------|-------------|
| `Headers` | Case-insensitive header collection with validation. `Headers.empty`, `apply(pairs*)`, `add`, `set`, `remove`, `contains`, `get`, `getFirst`, `++`, `toList`, `foreach`. Typed accessors: `contentType`, `accept`, `contentTypeRaw`. |
| `HeaderName` / `HeaderValue` | Opaque validated header names and values. CR/LF is rejected at construction. |
| `HeaderNames` | String constants for standard header names. |

### Bodies

| Type | Description |
|------|-------------|
| `Body` | Sealed: `Empty`, `Text`, `Binary`, `Stream`. Factories: `Body.text`, `Body.binary`. |
| `Chunk` | Immutable byte chunk. `Chunk.fromString`, `fromBytes`. |
| `ChunkStream` | Lazy chunk stream with backpressure. `fromString`, `fromBytes`, `fromChunks`, `fromIterator`, `eval`, `single`, `++`, `map`, `filter`, `take`, `drop`, `fold`, `toBytes`, `pull`, `fail`; terminal cases `Empty` and `Fail`. `pull` returns `Eru[HttpError, Option[(Chunk, ChunkStream)]]`; see "Chunk stream error contract" below. |
| `BodyEncoder[A]` / `BodyDecoder[A]` | Typeclasses with givens for `String`, `Bytes`, `Unit`, `Body`. |
| `Charset` / `Bytes` | Opaque charset and immutable byte arrays. |
| `ContentEncoding` | `Gzip`, `Deflate`, `Brotli`, `Identity`, `Compress`, `Custom`. |

### Chunk stream error contract

`ChunkStream.pull` returns `Eru.succeed(Some((chunk, rest)))` for each next chunk, `Eru.succeed(None)` at the clean end of the framed body, and `Eru.fail(httpError)` on failure. `Body.Stream.toBytes`/`asString` and `ChunkStream.fold`/`toBytes` propagate that same typed failure unchanged. A stream is consumed linearly: each successful pull returns the continuation `rest`, and callers stop at `None` or failure. A failed pull terminates that stream, and callers must not continue consuming it. `ChunkStream.Empty.pull` returns `None` repeatedly, and `ChunkStream.Fail(error).pull` returns the same failure on repeated calls. A parser-produced chunk stream caches its terminal failure per stream step, so after a failed pull, pulling that same stream value again returns the same `HttpError` without reading more bytes or producing a different error. Previously pulled chunk steps and repeated pulls after a successful chunk are not cached; the linear continuation is the contract.

Fixed-length streams produced by `ResponseReader.parseResponseStreaming` / `HttpParser.parseResponseWithReaderStreaming` and delivered by `withStreamingResponse` follow the same linear contract: `None` arrives only after exactly the declared `Content-Length` bytes, each pull allocates at most a bounded chunk of currently available bytes, a truncated body fails with `HttpError.NetworkError`, a pull timeout fails with `HttpError.TimeoutError`, and earlier delivered chunks remain delivered. A declared length above `maxBodySize` fails with `HttpError.PayloadTooLarge` before any body read or allocation. The stream never reads past the declared length, so bytes for a following response remain buffered.

Errors are observed only when the stream is pulled. A consumer that stops at a chunk or leaves an untouched `Body.Stream` never observes a later framing, cap, or timeout failure and must discard the connection or message boundary instead of reusing it. On the server, a handler that returns without consuming a chunked request body to clean `None`, or whose request body stream fails, forces `Connection: close` and ends the keep-alive loop; a rate-limited 429 response to a chunked request with an unread body closes the same way. On the client scoped API, abandoning or failing a response stream removes the connection.

| Condition | `ChunkStream.pull` / `Body.Stream` error | Client scoped `withStreamingResponse` observation |
|---|---|---|
| Clean end after the terminating chunk and trailers, or after exactly the declared fixed `Content-Length` bytes | `None` (bodyless, HEAD, 204, 304, and `Content-Length: 0` responses arrive as `Body.Empty` before any pull) | Stream ends with `None`; keep-alive reuse only after clean completion |
| Cumulative request/response chunked cap exceeded (`maxRequestSize` / `maxBodySize`) | `HttpError.PayloadTooLarge(total, max)` at the pull that would cross the cap; earlier chunks remain delivered | Mapped to `HttpError.NetworkError` whose message contains `maxResponseBytes=<limit>`; connection removed |
| Fixed declared `Content-Length` over `maxBodySize` | `HttpError.PayloadTooLarge(declared, max)` before any body read or allocation | Mapped to `HttpError.NetworkError` whose message contains `maxResponseBytes=<limit>` before `use` runs; connection removed |
| Chunk-size line, payload, trailer, or fixed stream pull read timeout | `HttpError.TimeoutError` with the parser timeout message | `HttpError.TimeoutError`; connection removed |
| Malformed chunk framing: invalid chunk size, bare-LF line ending, malformed trailer line, forbidden trailer field, trailer flood | `HttpError.InvalidRequest` with the parser message and RFC | `HttpError.InvalidRequest`; connection removed |
| Truncated body or transport failure: EOF while reading a chunk-size line, chunk payload, trailer, or fixed body before the declared length, or socket/IO error | `HttpError.NetworkError` with the parser message and cause | `HttpError.NetworkError`; connection removed |
| Decompression failure or decompressed cap in the scoped client | Core `Compression.decompressChunks` exposes `CompressionError` on its own pull API | Mapped to `HttpError.NetworkError` containing `Decompression failed (maxDecompressedBytes=<limit>)`; raw `maxResponseBytes` cap during decompression keeps the `maxResponseBytes` shape; connection removed |

The parser keeps the existing server status mapping: handler-propagated `PayloadTooLarge` answers 413, `InvalidRequest` and `BodyDecodeError` answer 400, and `TimeoutError` answers 408 where that mapping applies. The server connection-close rule for unconsumed or failed request streams changes only `Connection: close` and keep-alive reuse, not response status or body.

### Compression

`Compression` provides whole-buffer `compress`/`decompress`, whole-stream compatibility methods
`compressStream`/`decompressStream`, and incremental pull-driven `compressChunks`/`decompressChunks`.

| Type / method | Description |
|------|-------------|
| `ChunkDecompressor` / `ChunkCompressor` | Pull-driven codecs over a `ChunkStream` returned by `decompressChunks` / `compressChunks`. `pull` returns `Eru[CompressionError, Option[Chunk]]` and `close()` releases codec resources. Each instance is not thread-safe: callers serialize pulls, and no background threads are used. |
| `Compression.decompressChunks(stream, encoding)` / `decompressChunks(stream, encoding, maxBytes)` | Opens an incremental decompressor; the two-argument overload uses `DefaultMaxBytes` (64 MiB). For gzip, deflate, and brotli, each `pull` returns a non-empty chunk of at most 8192 bytes or `None` once at clean completion; later pulls return `None`. Total delivered bytes never exceed `maxBytes`, and a pull that would cross the cap fails with the existing `"<encoding> output exceeds the <limit>-byte limit"` error and hint. Output of exactly `maxBytes` is delivered in full followed by `None`. Negative `maxBytes` fails in the constructor before any source pull; `0` accepts zero-byte output. |
| `Compression.compressChunks(stream, encoding)` | Opens an incremental compressor. Each `pull` returns one non-empty compressed chunk of at most 8192 bytes; gzip, deflate, and brotli flush incrementally so output is available before the source ends, then finish the stream at source end and return `None` on the following pull. A large source chunk is consumed in bounded slices across pulls. Compression has no output cap. |

Both chunk APIs support `Gzip`, `Deflate`, `Brotli`, and `Identity`. `Compress` and custom encodings fail
in the constructor effect with `Unsupported compression/decompression encoding: <value>` before any
source pull. Brotli when unavailable fails in the constructor effect with the existing "not available
on this platform" message and `"Native library failed to load"` hint before any source pull.

For gzip, deflate, and brotli, `decompressChunks` verifies gzip RFC 1952 CRC32 and ISIZE, decodes
concatenated gzip members in order, and rejects trailing bytes after the final valid stream with a
`CompressionError` naming the encoding. Truncated or corrupt input fails naming the encoding, and empty
compressed input fails. This trailing-byte policy is stricter than the whole-body `decompress` helpers,
which keep their current behavior. `ChunkStream.pull` failures map to a `CompressionError` containing
the encoding and source error message. After a codec or source failure, later pulls fail with the same
error without pulling the source; `pull` after `close()` fails without pulling the source. Resources
are released on clean completion, on failure, and by idempotent `close()`.

`Identity` is a pass-through for both chunk APIs: chunks are returned unchanged, including empty source
chunks, and a non-negative `maxBytes` is ignored for decompression, matching
`decompress(bytes, Identity, maxBytes)`. This is the exception to the non-empty and output-bound rules
for the non-identity codecs.

`compressStream` and `decompressStream` remain available as materializing compatibility APIs that
collect the stream with `toBytes` before compression or decompression; new streaming callers use
`compressChunks`/`decompressChunks`.

### Response parsing

| Type | Description |
|------|-------------|
| `ResponseReader` | Public bounded response reader over a `ReadableByteChannel`. `ResponseReader(channel, bufferSize, maxLineLength, seedBytes)`; `parseResponse(maxBodySize, requestMethod)`; additive `parseResponseStreaming(maxBodySize, requestMethod)` for live fixed `Content-Length` bodies; `readTimeoutMillis` (per-read socket-level deadline in milliseconds, `0` disables it); `reset()`; `hasBufferedData`. Bounds the body in bytes (`Content-Length` rejected before reading, chunked cumulative cap enforced per pull), returns `Body.Stream` for chunked bodies and for non-zero fixed bodies through `parseResponseStreaming`, and maps timeout expiry to `HttpError.TimeoutError`. Parsing is raw: `Response.validate` is not called by `ResponseReader` or `HttpParser`; client-side validation runs at the `NativeHttpClient` boundary. `HttpParser.parseResponse(SocketChannel)`, `parseResponseWithReader`, and the additive `parseResponseWithReaderStreaming` remain available; `parseResponse` and `parseResponseWithReader` keep the materializing fixed-body default. |

```scala mdoc:silent
import java.nio.channels.SocketChannel
import net.ghoula.eru._
import net.ghoula.eru.http._

def readTwoResponses(channel: SocketChannel): Eru[HttpError, (String, String)] = {
  val reader = ResponseReader(channel)
  reader.readTimeoutMillis = 5000 // per-read deadline in ms; 0 disables it

  def nextText: Eru[HttpError, String] =
    reader
      .parseResponse(maxBodySize = 1024 * 1024, requestMethod = Some(Method.GET))
      .flatMap { response =>
        response.body match {
          case Body.Stream(chunks, _, _) =>
            chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
          case body: Body.Binary => Eru.succeed(body.asString(Charset.UTF8))
          case Body.Text(value, _, _) => Eru.succeed(value)
          case Body.Empty => Eru.succeed("")
        }
      }

  for {
    first <- nextText
    _ = reader.reset() // preserves unread bytes of the next response
    second <- nextText
  } yield (first, second)
}
```

`maxBodySize` bounds the body in bytes: a body of exactly `maxBodySize` is accepted and
`maxBodySize + 1` fails with `HttpError.PayloadTooLarge`. A `Content-Length` over the cap fails
before the body is read or allocated; a chunked body is returned as `Body.Stream` and its
cumulative cap is checked on each `ChunkStream.pull`. `parseResponseStreaming` is the additive
opt-in for fixed bodies: a non-zero `Content-Length` within the cap returns `Body.Stream` with
`contentLength = Some(declared)` and `mediaType = None` after the headers without reading the body
during parse. Each pull returns at most a bounded chunk of available bytes, the stream returns
`None` only after exactly the declared bytes, truncation fails with `HttpError.NetworkError`, a
pull timeout fails with `HttpError.TimeoutError`, terminal failures are cached per stream step, and
the stream never reads past the declared length. `parseResponse` still materializes fixed bodies as
`Body.Binary`.

`readTimeoutMillis` applies to every read through the handle: the status line, headers, a
materialized fixed body, and each later `Body.Stream.pull` read (chunk-size line, chunk payload,
trailers, or a fixed streaming pull). Expiry surfaces as `HttpError.TimeoutError`. The timeout stays
set after parsing returns, and changing `readTimeoutMillis` between pulls updates the live stream
deadline. Timeout enforcement uses socket-level timeouts for `SocketChannel` and
`SSLSocketChannel`; an arbitrary blocking `ReadableByteChannel` read cannot be interrupted.

`ResponseReader` does not close the channel. A timeout leaves the channel open, but the consumed
partial message is not at a message boundary, so callers must close or discard the connection and
must not call `reset()` or reuse the reader after a timeout. Call `reset()` only between complete
responses, after a materialized fixed body is fully read, a fixed streaming body is consumed to
clean `None`, or a chunked `Body.Stream` is fully consumed through its terminating chunk and
trailers. `reset()` preserves unread bytes of the next response, clears line state, and leaves
`readTimeoutMillis` unchanged; `hasBufferedData` reports whether unread bytes are buffered.

### Server-sent events

`ServerSentEvent.parseChunks(stream, onEvent, charset)` reads a `ChunkStream` incrementally. It
pulls one chunk per step, decodes bytes with `charset` across chunk boundaries, and invokes
`onEvent` as soon as a blank line completes an event. Returning `false` stops immediately: later
events in the current chunk are not delivered and no further chunk is pulled. Returning `true`
continues to the end of the stream.

```scala mdoc:silent
import net.ghoula.eru._
import net.ghoula.eru.http._

def collectSse(
  stream: ChunkStream,
  charset: Charset = Charset.UTF8
): Eru[ParseError, List[ServerSentEvent]] = {
  var events = List.empty[ServerSentEvent]
  ServerSentEvent
    .parseChunks(
      stream,
      event => {
        events = events :+ event
        event.event != Some("disconnect")
      },
      charset
    )
    .map(_ => events)
}
```

The parser accepts WHATWG CRLF, LF, and CR line endings, including a CRLF split across two chunks,
and preserves multi-byte characters split across chunks. Malformed byte sequences are replaced by
the charset decoder, matching `Bytes.asString`. A stream failure maps to `ParseError("stream",
s"stream failed before the end: ${error.message}")` after any events already delivered; an SSE
parse error such as an ID containing NUL fails immediately without pulling more chunks. Two
compatibility choices match `parse(text)` and differ from WHATWG EventSource: a block with
`event`, `id`, or `retry` and no `data` dispatches an event with empty data, and `id`/`retry` reset
after each dispatch. `parseStream(stream, charset)` remains available as the whole-stream
compatibility API that materializes chunks before parsing.

### Semantics (RFC 9110, 9111, 6265)

| Type | Description |
|------|-------------|
| `MediaType` | Parsed MIME type with parameters. Constants: `applicationJson`, `textPlain`, `textHtml`, `textEventStream`, `multipartFormData`, and shortcuts `json`, `xml`, `html`, `text`, `binary`. |
| `CacheControl` / `CacheDirective` | RFC 9111 directives with parse/serialize round-trips. |
| `AcceptQuery` / `QueryMediaRange` | The `Accept-Query` response field (RFC 10008 Section 3): a validated Structured Fields List (RFC 9651) of query media ranges. `parse`, `value`, `fromMediaTypes`, `accepts`; emitted with `Response.withAcceptQuery`. |
| `ETag` | Opaque strong/weak entity tag. `ETag.of(value, weak)` validates the opaque-tag; `parse`, `parseMultiple`, `fromContent`, `fromContentWeak`, `fromBytes`; extensions `value`, `weak`, `headerValue`, `matches`, `matchesAny`. |
| `HttpDate` | RFC 9110 date parsing and formatting. |
| `Cookie` / `SameSite` | Opaque RFC 6265 cookie. `Cookie.of` validates every field; `parseSetCookie` and `parseCookie` are the wire parsers; extensions `name`, `value`, `domain`, `path`, `expires`, `maxAge`, `secure`, `httpOnly`, `sameSite`, `toSetCookieHeader`, `toCookieHeader`; validated `withName`, `withValue`, `withDomain`, `withPath`; total `withExpires`, `withMaxAge`, `withSecure`, `withHttpOnly`, `withSameSite`. |
| `Multipart` / `Part` | RFC 7578 form data. `Part.formField`, `Part.file`, `Part.fileFromBytes`; `Multipart.formData`, `toBody`, `contentType`. |
| `ServerSentEvent` | Event construction (`data`, `event`, `comment`), `parse`, `parseChunks`, `parseStream`, `toSSE`, `toChunkStream`, `commentStream`. `parseChunks(stream, onEvent, charset)` incrementally pulls one chunk at a time and invokes `onEvent` on each completed event; returning `false` stops immediately without pulling another chunk. Supports split frames and split multi-byte sequences, CRLF/LF/CR endings including split CRLF, and replaces malformed bytes per the charset decoder contract. Stream failures map to `ParseError("stream", ...)` after delivering earlier events; ID-NUL parse errors fail immediately. Like `parse`, blocks with `event`, `id`, or `retry` and no `data` dispatch an event with empty data, and `id`/`retry` reset after each dispatch. `parseStream` remains the whole-stream compatibility API. |
| `TlsConfig` / `TlsVersion` | TLS settings: `default`, `insecure`, `tls13Only`, `disabled`; versions `TLSv1_2`, `TLSv1_3`. |
| `Port` | Opaque 1–65535. `Port.HTTP`, `HTTPS`; `apply(Int)` validates. |
| `HttpError` | The shared error enum: `InvalidRequest`, `InvalidResponse`, `InvalidUri`, `InvalidMethod`, `InvalidStatusCode`, `InvalidMediaType`, `InvalidCookie`, `BodyEncodeError`, `BodyDecodeError`, `NetworkError`, `TimeoutError`, `ConnectionError`, `ProtocolError`, `PayloadTooLarge`. |

## Client (`net.ghoula.eru.http.client`)

| Type | Description |
|------|-------------|
| `HttpClient` | The client. `create`, `scoped`; `send[A](Request[A])` returns `Response[Bytes]`, `execute[A, B](Request[A])` returns a decoded `Response[B]`, `withStreamingResponse[A, B](Request[A])(Response[Body] => Eru[HttpError, B])` exposes the final response headers and a live body inside a connection-owning scope (HTTP/1.1 chunked or fixed-length stream, or HTTP/2 pull-driven stream); `queryFormats(uri)` probes a resource's `Accept-Query` field via OPTIONS; `shutdown`; `withRequestInterceptor`, `withResponseInterceptor`. Redirect handling per RFC 9110 Section 15.4 and RFC 10008 Section 2.5: a 303 converts any method other than GET or HEAD to a bodyless GET, removes the request body and content headers (`Content-Length`, `Content-Type`, `Content-Encoding`, `Transfer-Encoding`, and content metadata fields), and preserves other headers subject to the credential policy; a 303 after GET or HEAD keeps that method without a body; 301, 302, 307, and 308 repeat the method, body, and headers. A 303 on QUERY also switches to GET without its query content, and other statuses repeat the QUERY with its content. Cross-origin redirects strip `Authorization`, `Proxy-Authorization`, and an explicit `Cookie` and regenerate `Host` from the new target URI; same-origin redirects keep credentials. Redirects to non-HTTP schemes and from `https` to `http` are refused. Parsed HTTP/1.1 and HTTP/2 responses are validated with `Response.validate`; an invalid response fails with `HttpError.InvalidResponse` and the connection is removed. |
| `HttpClientConfig` | Timeouts, pool limits, redirect policy, HTTP/2 switch, default User-Agent, cookie jar, compression, TLS. Presets: `default`, `lowLatency`, `highThroughput`. |
| `Interceptor` | Request and response interceptors: `addHeader`, `addHeaders`, `bearerAuth`, `basicAuth`, `userAgent`, `logRequest`, `logResponse`, `logging`, `when`. |
| `CookieJar` | RFC 6265 cookie storage. `inMemory`; `add`, `getCookies`, `remove`, `clear`. |
| `WebSocketClient` / `WebSocketConnection` | RFC 6455 client. `create`, `scoped`; `connect`, `sendText`, `sendBinary`, `sendPing`, `receive`, `close`, `isOpen`, `subprotocol`. |
| `WebSocketClientConfig` | Connect and handshake timeouts, message and frame size limits, TLS, requested subprotocols. |

### Scoped streaming responses

`HttpClient.withStreamingResponse[A, B](request: Request[A])(use: Response[Body] => Eru[HttpError, B]): Eru[HttpError, B]` owns the connection and any active decompressor until the callback and cleanup finish. The trait default delegates to `send` and calls `use` with `Body.Binary(response.body)`, so external `HttpClient` implementations keep source compatibility; `NativeHttpClient` overrides it with live HTTP/1.1 and HTTPS HTTP/2 (ALPN `h2`) paths.

Both live paths prepare requests like `send`: standard headers, validation mapped to `HttpError.InvalidRequest`, body encoding mapped to `HttpError.BodyEncodeError`, and request interceptors in FIFO order. Validation and encoding failures occur before any connection acquire and before `use` runs. In-memory `Body.Empty`, `Body.Text`, and `Body.Binary` request bodies are supported on both paths. HTTP/1.1 uses the existing framing and request-streaming behavior is unchanged. HTTP/2 request `Body.Stream` bodies remain rejected with `HttpError.InvalidRequest` before `use`, and the acquired connection is removed.

For a chunked or fixed `Content-Length` HTTP/1.1 response, the streaming parser method returns after the status line and headers, and `use` receives `Response[Body]` with a live `Body.Stream` before body bytes are pulled. Pulling a chunked stream decodes chunked frames incrementally and follows the typed error contract above. Pulling a fixed stream reads bounded chunks of available bytes, carries `contentLength = Some(declared)` and `mediaType = None`, ends with `None` only after exactly the declared bytes, fails truncation with `HttpError.NetworkError`, fails a pull timeout with `HttpError.TimeoutError`, caches the terminal failure per stream step, and never reads past the declared length. HEAD, 204, 304, and `Content-Length: 0` responses arrive as `Body.Empty`. Status, headers, and version are the final hop's values.

For an HTTP/2 response, `use` receives `Response[Body]` with `Response.version = HTTP_2_0` after the final HEADERS block, with a live `Body.Stream` and `contentLength = None` before DATA is pulled, or `Body.Empty` when final HEADERS carry END_STREAM (including bodyless HEAD, 204, and 304). 1xx informational blocks are skipped and split final HEADERS/CONTINUATION blocks are assembled. DATA streaming uses the core HTTP/2 client's pull-driven flow-control credit and cumulative `maxResponseBytes` cap; trailers are validated and not exposed. HTTP/2 response headers, status, and `Response.validate` are checked before `use`. Before `use`, a valid declared `Content-Length` above `maxResponseBytes` fails with the `maxResponseBytes=<limit>` `HttpError.NetworkError` shape, and a duplicate, non-decimal, or negative `Content-Length` fails with `HttpError.ProtocolError` (RFC 9113 Section 8.1.1).

The existing redirect policy runs before `use`. Intermediate redirect responses are not delivered to `use`: each hop's connection is removed and closed (sending GOAWAY for HTTP/2, and closing any live HTTP/2 body without pulling it), the cookie jar is updated as in `send`, and the next request follows the existing 303, credential, and content-header rules. `use` runs exactly once, for the final response. When `followRedirects` is false or `maxRedirects` is reached, the redirect response is the final response and reaches `use` (with a live stream when chunked, fixed, or HTTP/2). Redirect errors fail the scope before `use` and remove the hop connection. Response interceptors run in FIFO order on the final `Response[Body]` after parsing and decompression setup and before `use`; a failing interceptor removes the connection and skips `use`. Interceptors run inside the scope while the connection is held, and see the live `Body.Stream` on both paths.

Raw HTTP/1.1 chunked reads enforce `maxResponseBytes` through the parser's cumulative cap, and fixed `Content-Length` responses over the parser cap fail before body allocation and before `use`. HTTP/2 DATA delivery enforces the cumulative `maxResponseBytes` cap through the core target-stream pipeline, and a declared HTTP/2 `Content-Length` over the cap fails before `use`. With `automaticDecompression` enabled, an HTTP/1.1 chunked or fixed response or an HTTP/2 stream whose `Content-Encoding` is a supported `gzip`, `deflate`, or `br` stream is wrapped with `Compression.decompressChunks` bounded by `maxDecompressedBytes`; `Content-Encoding` and `Content-Length` are removed before `use`, and the adapted body reports `contentLength = None`. Unsupported encodings, `identity`, and decompression-disabled responses pass through with headers preserved and an HTTP/1.1 fixed body's declared `contentLength` kept; HTTP/2 stream bodies report `contentLength = None` in the pass-through case. Raw cap violations surface as `HttpError.NetworkError` containing `maxResponseBytes=<limit>` (including when the raw compressed bytes exceed the cap); decompressed cap violations surface as `HttpError.NetworkError` containing `maxDecompressedBytes=<limit>` and `Decompression failed`; other decompression failures surface as `HttpError.NetworkError` with the `Decompression failed (maxDecompressedBytes=<limit>)` shape. Earlier chunks delivered before a failing pull remain delivered, and the callback observes the failure when it pulls the stream. Retrying the same failed stream continuation returns the same mapped error shape without additional source reads.

`connectTimeout` applies through pool acquisition. HTTP/1.1 request writes use `requestTimeout`, and each live stream read is also bounded by the pooled reader's per-read `requestTimeout` deadline (clamped to `Int.MaxValue`; `0` only for a non-positive config). HTTP/2 response headers, each stream pull, and the final bounded await of the request send fiber use `requestTimeout`. Timeout during headers, a materialized fixed body, a fixed, chunked, or HTTP/2 stream pull, or a final HTTP/2 send-fiber await maps to `HttpError.TimeoutError`; expiry removes the connection. The HTTP/1.1 reader deadline is restored to `0` before a connection returns to the pool and is not touched on a removed connection.

Cleanup runs inline on every exit path, with an Eru finalizer as the interruption safety net. An HTTP/1.1 connection returns to the pool only when `use` succeeds, the underlying parser stream completed cleanly to `None` (or the parser produced a bodyless or zero-length response), any decompressor completed, the response is keep-alive eligible under the existing HTTP/1.1 keep-alive rules, no unread bytes remain in the reader, and no response interceptor left the underlying parser stream unconsumed. An HTTP/2 connection returns to the pool only when `use` succeeds, the underlying stream completed cleanly to `None` (or the response was bodyless), any decompressor completed, the request send fiber completed with the expected stream ID, and no connection or GOAWAY failure occurred. Every other exit, including callback failure, early return before consuming the stream (fully or after one chunk), a stream pull failure (cap, timeout, decompression, framing, protocol, RST, GOAWAY, or network error), a send-fiber failure or stream-ID mismatch, `Connection: close`, a redirect hop, or an unconsumed interceptor body, removes and closes the connection (sending GOAWAY for HTTP/2) and closes any active decompressor. If a cleanly completed HTTP/1.1 body leaves buffered bytes, the scope removes the connection and fails with `HttpError.ProtocolError("Unexpected bytes after the response body; the connection cannot be reused", "RFC 9112 Section 6")`.

Plain HTTP is always HTTP/1.1. HTTPS uses HTTP/2 when ALPN selects `h2` and `HttpClientConfig.enableHttp2` is true; HTTPS uses HTTP/1.1 when ALPN selects `http/1.1` or `enableHttp2` is false. Server-side HTTP/2 handler streaming (`Body.Stream` and `Response.sse`/`Response.withSSE`) remains fail-closed with a 500 response and no stream DATA; this client feature does not implement or change server response streaming.

Pooling: a connection permit is held for the whole callback duration, so long-lived streams occupy global and per-host pool slots. Redirect hops briefly acquire their own connections, and cleanup frees a permit on every exit path. A stream that is not fully consumed closes its connection instead of returning it to keep-alive or HTTP/2 reuse. A consumer that returns early never observes a later framing or cap failure from the unconsumed suffix; the connection is removed, and no stale error carries into the next request.

## Server (`net.ghoula.eru.http.server`)

| Type | Description |
|------|-------------|
| `RequestHandler` | `Request[Body] => Eru[HttpError, Response[Body]]`. |
| `HttpServer` | The server. `create(config, handler)`, `scoped`; `start` returns `ServerAddress`; `shutdown`; `isRunning`. |
| `HttpServerConfig` | Host, port, backlog, connection caps, idle and header timeouts, request size limit, HTTP/2, graceful shutdown timeout, TLS, acceptors, PROXY protocol, trusted proxies, per-IP governance, watchdog interval, server observer. Presets: `default`, `localhost`, `highThroughput`, `microservice`, `edge`. |
| `ServerAddress` | The bound `host:port`. |
| `Middleware` | Handler transforms: `logging`, `loggingSimple`, `cors`, `corsPermissive`, `auth`, `bearerAuth`, `requestId`, `errorHandler`, `errorHandlerDefault`, `compression`, `when`, `forPath`, `forMethod`, `combine`. Composition via `andThen` and `apply`. |
| `CORSConfig` / `CompressionConfig` | Configuration for the `cors` and `compression` middleware. |
| `UnauthorizedHandler` | Factory for the 401 handler used by `auth` middleware. |
| `ProxyProtocolMode` | `Off`, `Optional`, `Required` — PROXY protocol v2 handling. |
| `WebSocketServer` / `WebSocketHandler` | Upgrade handling. `create`, `upgradeHandler`; server-side connections expose `receive`, `sendText`, `sendBinary`, `close`. |
| `WebSocketServerConfig` | Message and frame size limits, ping/pong watchdog intervals, allowed subprotocols and origins. |

## HTTP/2 and WebSocket internals

`net.ghoula.eru.http.h2` contains the frame codec, HPACK codec, and connection state machines (`H2FrameCodec`, `HpackEncoder`, `HpackDecoder`, `H2Connection`, `H2Stream`). `H2ServerConnection` and `H2ClientConnection` assemble trailer `HEADERS` blocks split across `CONTINUATION` frames, reject interleaved or wrong-stream continuation sequences, and bound the assembled block by `maxHeaderListSize`. `net.ghoula.eru.http.websocket` contains `WebSocketHandshake`, `WebSocketFrameParser`, `WebSocketFrameWriter`, and the frame and error types. These packages are public because the client and server depend on them across modules; applications rarely use them directly.
