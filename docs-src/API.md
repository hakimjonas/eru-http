# eru-http API reference

The public surface of @VERSION@. Types marked opaque have validating constructors; there is no public unvalidated constructor. All I/O returns `Eru[E, A]`.

## Core (`net.ghoula.eru.http`)

### Request model

| Type | Description |
|------|-------------|
| `Method` | Opaque HTTP method. `Method.GET`, `POST`, `PUT`, `DELETE`, `HEAD`, `OPTIONS`, `TRACE`, `CONNECT`, `PATCH`, `QUERY`; `Method.parse(String)` validates per RFC 9110 token rules. Extensions: `isSafe`, `isIdempotent`, `isCacheable`, `allowsRequestBody`. QUERY (RFC 10008) is safe, idempotent, and cacheable, and allows a body. |
| `Uri` | Opaque RFC 3986 URI. `Uri.parse(String)`. Accessors: `scheme`, `host`, `port`, `path`, `query`, `fragment`. Builders: `withPath`, `withQuery`, `withQueryParam`, `withScheme`, `withPort`. `resolve(String)` resolves a relative reference per RFC 3986 Section 5.2. |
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
| `ChunkStream` | Lazy chunk stream with backpressure. `fromString`, `fromBytes`, `fromChunks`, `fromIterator`, `eval`, `single`, `++`, `map`, `filter`, `take`, `drop`, `fold`, `toBytes`. |
| `BodyEncoder[A]` / `BodyDecoder[A]` | Typeclasses with givens for `String`, `Bytes`, `Unit`, `Body`. |
| `Charset` / `Bytes` | Opaque charset and immutable byte arrays. |
| `ContentEncoding` | `Gzip`, `Deflate`, `Brotli`, `Identity`, `Compress`, `Custom`. |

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
| `ResponseReader` | Public bounded response reader over a `ReadableByteChannel`. `ResponseReader(channel, bufferSize, maxLineLength, seedBytes)`; `parseResponse(maxBodySize, requestMethod)`; `readTimeoutMillis` (per-read socket-level deadline in milliseconds, `0` disables it); `reset()`; `hasBufferedData`. Bounds the body in bytes (`Content-Length` rejected before reading, chunked cumulative cap enforced per pull), returns `Body.Stream` for chunked bodies, and maps timeout expiry to `HttpError.TimeoutError`. `HttpParser.parseResponse(SocketChannel)` and `parseResponseWithReader` remain available with unchanged defaults. |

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
cumulative cap is checked on each `ChunkStream.pull`.

`readTimeoutMillis` applies to every read through the handle: the status line, headers, a fixed
body, and each later `Body.Stream.pull` read (chunk-size line, chunk payload, trailers). Expiry
surfaces as `HttpError.TimeoutError`. The timeout stays set after `parseResponse` returns, and
changing `readTimeoutMillis` between pulls updates the live stream deadline. Timeout enforcement
uses socket-level timeouts for `SocketChannel` and `SSLSocketChannel`; an arbitrary blocking
`ReadableByteChannel` read cannot be interrupted.

`ResponseReader` does not close the channel. A timeout leaves the channel open, but the consumed
partial message is not at a message boundary, so callers must close or discard the connection and
must not call `reset()` or reuse the reader after a timeout. Call `reset()` only between complete
responses, after a fixed body is fully read or a `Body.Stream` is fully consumed through its
terminating chunk and trailers. `reset()` preserves unread bytes of the next response, clears line
state, and leaves `readTimeoutMillis` unchanged; `hasBufferedData` reports whether unread bytes are
buffered.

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
| `HttpClient` | The client. `create`, `scoped`; `send[A](Request[A])` returns `Response[Bytes]`, `execute[A, B](Request[A])` returns a decoded `Response[B]`; `queryFormats(uri)` probes a resource's `Accept-Query` field via OPTIONS; `shutdown`; `withRequestInterceptor`, `withResponseInterceptor`. Redirect handling per RFC 9110 Section 15.4 and RFC 10008 Section 2.5 (303 on QUERY switches to GET; other statuses repeat the QUERY with its content). |
| `HttpClientConfig` | Timeouts, pool limits, redirect policy, HTTP/2 switch, default User-Agent, cookie jar, compression, TLS. Presets: `default`, `lowLatency`, `highThroughput`. |
| `Interceptor` | Request and response interceptors: `addHeader`, `addHeaders`, `bearerAuth`, `basicAuth`, `userAgent`, `logRequest`, `logResponse`, `logging`, `when`. |
| `CookieJar` | RFC 6265 cookie storage. `inMemory`; `add`, `getCookies`, `remove`, `clear`. |
| `WebSocketClient` / `WebSocketConnection` | RFC 6455 client. `create`, `scoped`; `connect`, `sendText`, `sendBinary`, `sendPing`, `receive`, `close`, `isOpen`, `subprotocol`. |
| `WebSocketClientConfig` | Connect and handshake timeouts, message and frame size limits, TLS, requested subprotocols. |

## Server (`net.ghoula.eru.http.server`)

| Type | Description |
|------|-------------|
| `RequestHandler` | `Request[Body] => Eru[HttpError, Response[Body]]`. |
| `HttpServer` | The server. `create(config, handler)`, `scoped`; `start` returns `ServerAddress`; `shutdown`; `isRunning`. |
| `HttpServerConfig` | Host, port, backlog, connection caps, idle and header timeouts, request size limit, HTTP/2, graceful shutdown timeout, TLS, acceptors, PROXY protocol, trusted proxies, per-IP governance, watchdog interval, server observer. Presets: `default`, `localhost`, `highThroughput`, `microservice`. |
| `ServerAddress` | The bound `host:port`. |
| `Middleware` | Handler transforms: `logging`, `loggingSimple`, `cors`, `corsPermissive`, `auth`, `bearerAuth`, `requestId`, `errorHandler`, `errorHandlerDefault`, `compression`, `when`, `forPath`, `forMethod`, `combine`. Composition via `andThen` and `apply`. |
| `CORSConfig` / `CompressionConfig` | Configuration for the `cors` and `compression` middleware. |
| `UnauthorizedHandler` | Factory for the 401 handler used by `auth` middleware. |
| `ProxyProtocolMode` | `Off`, `Optional`, `Required` — PROXY protocol v2 handling. |
| `WebSocketServer` / `WebSocketHandler` | Upgrade handling. `create`, `upgradeHandler`; server-side connections expose `receive`, `sendText`, `sendBinary`, `close`. |
| `WebSocketServerConfig` | Message and frame size limits, ping/pong watchdog intervals, allowed subprotocols and origins. |

## HTTP/2 and WebSocket internals

`net.ghoula.eru.http.h2` contains the frame codec, HPACK codec, and connection state machines (`H2FrameCodec`, `HpackEncoder`, `HpackDecoder`, `H2Connection`, `H2Stream`). `net.ghoula.eru.http.websocket` contains `WebSocketHandshake`, `WebSocketFrameParser`, `WebSocketFrameWriter`, and the frame and error types. These packages are public because the client and server depend on them across modules; applications rarely use them directly.
