# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- **Documentation consistency check** — `scripts/check-docs-consistency.sh` checks the hostile spec inventory and gate matrix in `HOSTILE_TESTING.md`, the spec and source citations in `SECURITY.md`, the Scala, sbt, JDK, and dependency version claims against the build and workflow pins, relative links and repository paths in `docs-src/*.md`, and the generated-copy drift list and stable-file equality. `scripts/test-check-docs-consistency.sh` runs a clean fixture and targeted failure mutations. The CI `build` job runs both before `sbt check`.
- `Uri.parseEither(String): Either[Uri.InvalidUri, Uri]` — pure synchronous URI validation entry
  point. `Uri.parse(String)` delegates to it through `Eru.fromEither`, so both entry points share one
  parser and return the same `Uri` values, `Uri.InvalidUri` errors, messages, RFC tags, and
  validation scope: scheme, authority, IPv6 literal brackets, port range, and RFC 3986
  path/query/fragment character and percent-encoding checks, with raw control characters accepted in
  the path as the documented exception and rejected in the query and fragment. `parseEither` needs
  no `Eru` runtime or effect execution and catches no defects.
- `HttpClient.withStreamingResponse[A, B](Request[A])(Response[Body] => Eru[HttpError, B])` — scoped,
  headers-first streaming response API for HTTP/1.1 and HTTPS HTTP/2 (ALPN `h2`). The trait default
  delegates to `send` and materializes `Body.Binary` for source compatibility; `NativeHttpClient`
  overrides it with live HTTP/1.1 and HTTP/2 paths. Chunked and fixed `Content-Length` HTTP/1.1
  responses deliver a live `Body.Stream` after headers before body bytes are pulled; fixed streams
  report `contentLength = Some(declared)` and `mediaType = None`, pull bounded chunks of available
  bytes, end cleanly only after exactly the declared bytes, map truncation to
  `HttpError.NetworkError` and fixed-pull timeout to `HttpError.TimeoutError`, and cache a terminal
  failure per stream step. HTTP/1.1 HEAD/204/304/`Content-Length: 0` responses arrive as
  `Body.Empty`. HTTP/2 responses deliver `Response.version = HTTP_2_0` after the final HEADERS block
  with a live pull-driven `Body.Stream` and `contentLength = None` before DATA, or `Body.Empty` when
  final HEADERS carry END_STREAM (including bodyless HEAD/204/304); 1xx blocks are skipped and split
  final HEADERS/CONTINUATION blocks are assembled. HTTP/2 DATA streaming uses the core client's
  pull-driven flow-control credit and cumulative `maxResponseBytes` cap, validates trailers without
  exposing them, rejects duplicate, non-decimal, or negative `Content-Length` with
  `HttpError.ProtocolError` before `use`, and rejects a valid declared length over
  `maxResponseBytes` before `use` with the `maxResponseBytes=<limit>` shape. HTTP/2 in-memory request
  bodies are supported; HTTP/2 request `Body.Stream` bodies remain rejected with
  `HttpError.InvalidRequest` before `use`. Request preparation, validation/encoding failures,
  redirects, FIFO interceptors, caps, and timeouts match `send`; live HTTP/1.1 stream reads use the
  pooled reader's per-read timeout, and HTTP/2 headers, per-pull reads, and the final bounded
  send-fiber await map expiry to `HttpError.TimeoutError`. Automatic decompression wraps streaming
  responses with `Compression.decompressChunks` bounded by `maxDecompressedBytes`, strips
  `Content-Encoding` and `Content-Length`, and sets the adapted body's `contentLength` to `None`;
  raw and decompressed cap failures keep the `maxResponseBytes` and `maxDecompressedBytes` shapes.
  The scope owns the connection, decompressor, and HTTP/2 send fiber on every exit path, reusing an
  HTTP/1.1 connection only after a cleanly completed, keep-alive-eligible response and an HTTP/2
  connection only after clean stream completion, decompressor completion, a successful send fiber
  with the expected stream ID, and no GOAWAY or protocol failure; callback failure, early return,
  stream failure, send-fiber failure or stream-ID mismatch, redirect hops, unconsumed interceptor
  bodies, and `Connection: close` remove the connection and send GOAWAY for HTTP/2. Server-side
  HTTP/2 handler streaming (`Body.Stream`, `Response.sse`, `Response.withSSE`) remains fail-closed
  with 500 and no stream DATA.
- `HttpParser.parseResponseWithReaderStreaming` and `ResponseReader.parseResponseStreaming` — additive
  opt-in response parsers that return a non-zero fixed `Content-Length` body within the cap as
  `Body.Stream` with `contentLength = Some(declared)` and `mediaType = None` without reading the body
  during parse. Each pull allocates at most a bounded chunk and returns available bytes immediately;
  the stream returns `None` only after exactly the declared bytes, never reads past the declared
  length, maps truncation or I/O failure to `HttpError.NetworkError` and fixed-pull timeout to
  `HttpError.TimeoutError`, and caches terminal failures per stream step. Declared lengths over
  `maxBodySize` fail with `HttpError.PayloadTooLarge` before any read or allocation, and bodyless
  HEAD/204/304 and `Content-Length: 0` handling is unchanged. `parseResponse` and
  `parseResponseWithReader` keep the materializing fixed-body default, and `Response.validate`
  remains at the client boundary.
- `TlsConfig.namedGroups` — an optional JSSE named-group allowlist, honored by
  `HttpServerConfig`, `HttpClientConfig`, and `WebSocketClientConfig`. Unknown names, and a runtime
  that exposes no named groups, throw `IllegalArgumentException` at connection setup.
- `TlsCapabilities` — `hybridKeyExchange`, `runtimeVersion`, and the one-time warning text emitted
  by `SSLContextFactory` on runtimes without X25519MLKEM768.
- `SECURITY.md` — assumption inventory and runtime patch policy.
- `ResponseReader` — public bounded response reader over a `ReadableByteChannel` with an explicit
  body cap, optional request method, per-read timeout, and connection reuse via
  `reset()`/`hasBufferedData`. A `Content-Length` over the cap fails with `HttpError.PayloadTooLarge`
  before the body is read, chunked bodies enforce the cumulative cap on each `ChunkStream.pull`,
  and timeout expiry (including chunk payload reads) surfaces as `HttpError.TimeoutError`. The
  additive `parseResponseStreaming` opts into live fixed-body streaming with the same cap, timeout,
  bounded pull, terminal-failure, and reset contract. Existing `HttpParser.parseResponse(SocketChannel)`
  and `parseResponseWithReader` behavior is unchanged.
- `Compression.decompressChunks` / `Compression.compressChunks` with `Compression.ChunkDecompressor`
  and `Compression.ChunkCompressor` — incremental pull-driven gzip, deflate, brotli, and identity
  codecs over `ChunkStream`. Each non-identity pull emits one non-empty chunk of at most 8192 bytes;
  gzip, deflate, and brotli stream incrementally with per-pull flush semantics and release resources
  on completion, failure, or idempotent `close()`. `decompressChunks` enforces a cumulative
  `maxBytes` cap while decoding (exact-cap bodies succeed, over-cap pulls fail with the existing
  limit error), verifies gzip CRC32/ISIZE, decodes concatenated gzip members in order, and rejects
  trailing bytes after the final stream for gzip, deflate, and brotli; the whole-body helpers keep
  their existing trailing-byte behavior. Truncated, corrupt, or empty compressed input fails naming
  the encoding; source failures map to `CompressionError`. `Identity` passes chunks through
  unchanged, including empty chunks, and ignores a non-negative `maxBytes` cap (negative values fail
  in the constructor). Unsupported codecs and unavailable brotli fail in the constructor before any
  source pull. `compressStream` and `decompressStream` remain materializing compatibility APIs that
  point new callers to the chunk methods.
- `ServerSentEvent.parseChunks(stream, onEvent, charset)` — incremental SSE parsing over
  `ChunkStream`. Pulls one chunk at a time, decodes UTF-8/`charset` across chunk boundaries, emits
  each event when its terminating blank line arrives, supports CRLF/LF/CR endings including split
  CRLF, and stops immediately when `onEvent` returns `false` without pulling another chunk. Stream
  failures map to `ParseError("stream", ...)` after earlier events; SSE parse errors fail
  immediately. `parse(text)` now supports WHATWG CRLF/LF/CR endings; `parseStream` remains the
  whole-stream compatibility API. Data-less blocks still dispatch and `id`/`retry` still reset per
  event.

### Changed

- **Test determinism** — `WatchdogSpec` deletes its temporary notify socket path directly and
  asserts the socket and temporary directory are gone before returning, replacing a NUL-less FFM
  `unlink` whose result was discarded. `AcceptorResilienceSpec` gates its `Eru.forever` mechanism
  test with `requireHostileMode()`, so every hostile spec test is skipped under normal `sbt testAll`;
  both tests still run under `HOSTILE=true`.
- **Streaming body error contract** — parser-produced chunked request and response streams surface
  typed `HttpError` values through `ChunkStream.pull` (`PayloadTooLarge`, `TimeoutError`,
  `InvalidRequest`, `NetworkError`), with earlier chunks delivered and clean end reported as `None`.
  A failed parser stream step caches its terminal failure, so pulling that same stream value again
  returns the same `HttpError` without reading further bytes; stale comments claiming silent
  truncation are corrected in `HttpParser` and `QueryMethodSpec`. On the server, a chunked request
  body stream that the handler leaves untouched, stops consuming, or observes as failed forces
  `Connection: close` and ends the keep-alive loop, including handler-mapped and rate-limited
  responses, without changing response status or body mapping. Scoped client tests cover truncated
  bodies, sticky mapped failures, corrupt decompression, and abandoned streams with malformed
  trailing chunks. `ChunkStream` and `Body.Stream` scaladoc and `API.md` document the contract.
- **HTTP/2 server** — `H2ServerConnection.receiveRequest` is now `private[http]`; the peer GOAWAY
  control signal is internal. The request lifecycle is unchanged.
- **Runtime** — minimum supported runtime is JDK 25.0.5.1 or later; the published artifact loads on
  JDK 25.0.0+ and has no runtime version check. TLS 1.3 hybrid post-quantum key exchange
  (X25519MLKEM768) is on by default. No API change.
- **TLS configuration** — an unknown cipher suite or named-group name throws
  `IllegalArgumentException` at connection setup instead of falling back silently;
  `TlsConfig.cipherSuites = Some(Nil)` still means the JVM defaults.
- **ACME** — `keyStorePassword` is required and must be non-blank (source-breaking); key files are
  written 0600 in a 0700 directory where POSIX attributes are available.
- **ACME renewal** — renewal triggers at two-thirds of the leaf lifetime, with `renewBefore` as a
  floor that can only move it earlier. The default `renewBefore` is now 1 day. On a 90-day
  certificate both rules give day 60; on a 45-day certificate the new rule gives day 30 instead of
  day 15.
- **ACME ARI** — renewal uses RFC 9773 `renewalInfo` when the directory advertises it, persists the
  chosen renewal instant and the Retry-After next check under `storePath/<primary>/`, sends
  `replaces` on renewal, and falls back to the two-thirds rule when ARI is unavailable.
- **TLS contexts** — use a DRBG `SecureRandom` instead of the blocking `getInstanceStrong`.
- **Response size limits** — the two-argument decompression helpers now enforce a 64 MiB output
  limit; `HttpClientConfig.maxResponseBytes` and `maxDecompressedBytes` bound raw and decompressed
  response bodies (64 MiB each by default).
- **License** — moved from GPL-3.0-or-later to LGPL-3.0-or-later across the LICENSE file,
  build metadata, and documentation. LGPL keeps the copyleft protection of the source while
  permitting applications to link and use the libraries without license obligations on
  application code.
- **Dependency** — `eru-core`/`eru-runtime` moved to 1.0.0-alpha.2 (license-metadata-only
  upstream release; no API change).
- **eru runtime** — updated to 1.0.0-alpha.8. A raced `Throwable` now fails through the error
  channel, so `attempt`, `mapError`, and `ensure` observe it; defects have a first-class
  `Eru.defect` path. No API change in this project.

- **WebSocket fragmentation state** — `WebSocketFrameParser.FragmentationState` now carries the
  growable message buffer instead of an `Array[Byte]`, so an interleaved control frame no longer
  copies the fragments received so far. The `accumulatedData` accessor still returns a snapshot
  copy for callers that read it, but the parser does not use it. Code that constructs the state
  from an array or pattern-matches its `accumulatedData` field must be updated; the client and
  server receive loops are unchanged.
- **Cookie and ETag** — `Cookie` and `ETag` are opaque types with validated `of` constructors. The
  public `Cookie` case-class `copy`, `ETag.strong`, and `ETag.weak` are removed; use `Cookie.of`,
  `ETag.of`, the wire parsers, or the validated
  `withName`/`withValue`/`withDomain`/`withPath` builders. Source-breaking alpha change.
- **URI** — `Uri.parse` accepts bracketed IPv6 authority literals (`http://[::1]/`,
  `http://[::1]:8080/`, and userinfo forms), rejects unclosed brackets, invalid literals, trailing
  junk, and unbracketed IPv6. Literal validation is shared with cookies and uses
  `InetAddress.ofLiteral` with no DNS lookup.
- **Blocking sleeps** — the HTTP/2 GOAWAY path and the accept-failure backoff use the Eru runtime
  sleep instead of `Thread.sleep`, so they do not pin a virtual-thread carrier.

### Fixed

- **Scheme-qualified connection pool keys** — idle pooled connections are keyed by scheme, host, and port (`PoolKey`), so `http://host:port` and `https://host:port` do not share a pooled connection; per-host connection permits keep the host:port `HostKey` so `maxConnectionsPerHost` bounds both schemes together. The scheme folds with `Locale.ROOT`.
- **Binary decompression Content-Length** — automatic decompression of binary responses now replaces `Content-Length` with the decompressed byte length instead of appending a second value, so the response carries one value that matches the body; the previous duplicate kept the compressed length as the first value.
- **ACME store path mode** — `AcmeProvisioner` now creates and tightens `storePath` with the POSIX 0700 directory helper before writing the account and server keys; previously the first creation used the default umask and the 0700 mode applied only to the per-domain directory under `storePath`.
- **Default User-Agent** — the default `HttpClientConfig.userAgent` is now `eru-http/1.0.0-alpha.9`, matching the current artifact version line (previously `eru-http/0.1.0`); the value is a constant and is updated with the release tag.
- **Locale-safe wire case folding** — header names, header values, URI schemes, media types, cookie attributes, cache-control directives, and HTTP/2/WebSocket token checks fold with `Locale.ROOT`, so a Turkish default locale no longer produces `ı`-bearing wire names or mismatches for values such as `If-None-Match`, `GZIP`, or `IDENTITY`.
- **Default error response mapping** — `Middleware.errorHandlerDefault` now shares the server's `HttpError`-to-response mapping: `TimeoutError` answers 408, `PayloadTooLarge` answers 413 with the payload message, `BodyDecodeError` answers 400 with the decode message bounded by `take(200)`, `InvalidMethod`, `InvalidUri`, and `InvalidRequest` answer 400 with generic messages, and other errors answer 500 with `Internal Server Error`. Both paths set `Content-Type: text/plain; charset=utf-8` and `Content-Length` from the UTF-8 message bytes. Middleware responses no longer echo `InvalidRequest` reasons or `NetworkError` messages.
- **URI validation and encoding** — `Uri.parse` and `Uri.parseEither` reject malformed
  percent-encoding, raw spaces, raw non-ASCII characters, and printable characters outside the RFC
  3986 path/query/fragment sets, and reject raw control characters in the query and fragment; raw
  control characters remain accepted in the path as the documented exception so the server's
  default `strictPathValidation` check and its explicit opt-out keep their behavior. `Uri.encode`
  iterates Unicode code points, so a surrogate pair is percent-encoded as one UTF-8 sequence.
  `withScheme`, `withHost`, `withPath`, and `/` use the shared parser validators and return
  `Eru[InvalidUri, Uri]`; `withQuery`, `Uri.apply`, `Uri.http`, and `Uri.https` remain relaxed raw
  constructors.
- **Server response validation** — the HTTP/1.1 and HTTP/2 server write paths call
  `Response.validate` on every handler response before writing. A response body on 1xx, 204, 304,
  or 205, a missing required header such as `Location` on 201 or `Allow` on 405, and
  `Content-Length` together with `Transfer-Encoding` answer 500 through the existing
  `errorToResponse` mapping; valid responses keep their status, headers, body, keep-alive behavior,
  and HTTP/2 framing. The `CompleteApp` POST `/articles` 201 response now sets `Location`.
- **Client response validation** — the HTTP/1.1 and HTTP/2 client parse paths call
  `Response.validate` on every parsed response before decompression, response interceptors, or
  body decoding. A missing required header such as `Location` on 201 or `Allow` on 405, a response
  body on 1xx, 204, 205, or 304, and `Content-Length` together with `Transfer-Encoding` fail with
  `HttpError.InvalidResponse` and remove the connection. `ResponseReader` and `HttpParser` remain
  raw parsers, and valid 204/304 responses with `Content-Length` and 201 responses with `Location`
  still pass.
- **HTTP/1.1 response framing** — the server derives HTTP/1.1 framing from the response body and rejects explicit framing headers that disagree with that body framing before writing. A handler-set `Content-Length` on `Body.Stream` without a declared content length, a mismatched, malformed, or duplicate `Content-Length`, `Content-Length` together with `Transfer-Encoding`, a duplicate or non-`chunked` `Transfer-Encoding`, and `Transfer-Encoding: chunked` on a fixed-length body answer 500 before writing; matching explicit fixed and chunked framing, automatic framing for fixed, chunked, and empty bodies, and HTTP/2 response handling are unchanged.
- **`Headers.toList` duplicate values** — `Headers.toList` now emits every stored value for a
  duplicate field name, in insertion order, with distinct field names in the underlying
  case-insensitive `TreeMap` order and the original stored field-name casing. Previously the
  intermediate `TreeMap.flatMap` rebuilt a map keyed by field name, so duplicate values collapsed
  to the last one. HTTP/1.1 writers already used `Headers.foreach` and are unchanged; HTTP/2 server
  responses preserve duplicate allowed headers (such as multiple `Set-Cookie` fields) on the wire,
  the response-header filter sees every duplicate `Connection` and `te` value, HTTP/2 client
  requests send duplicate request fields in order, and `Headers.toString` renders every duplicate
  value.
- **HTTP/2 response headers** — `H2ServerConnection.sendResponse` filters connection-specific
  response headers before HPACK encoding per RFC 9113 Section 8.2.2. It removes `connection`,
  `keep-alive`, `proxy-connection`, `transfer-encoding`, and `upgrade`, every field named by a
  comma-separated token in any response `Connection` header, and any `te` field whose trimmed value
  is not `trailers` (case-insensitive), including multi-token values such as `trailers, deflate`.
  Filtering is silent: handler responses that carry forbidden fields no longer emit them over
  HTTP/2, while `:status`, allowed headers, body framing, and HTTP/1.1 behavior are unchanged.
- **HTTP/2 empty request bodies** — `H2ClientConnection.sendRequest` sends `END_STREAM` on the
  request `HEADERS` frame and no `DATA` frames when the body is absent or a present-but-empty byte
  array. HTTP/2 requests whose body is `Body.Text("")` or an empty `Body.Binary`, such as a `POST`
  with no content, now complete instead of leaving the stream open until the request timeout.
- **HTTP/2 framing** — an encoded header block larger than the peer's `SETTINGS_MAX_FRAME_SIZE` is
  split across a `HEADERS` frame and `CONTINUATION` frames on both client and server;
  `END_HEADERS` is set only on the final frame, and the 64 KiB header-list limit remains the
  encode bound.
- **Fixed-length stream writes** — `HttpWriter.writeStreamWithLength` computes the remaining
  declared length in `Long` and clamps each chunk's write amount before converting to `Int`, so a
  `Body.Stream` with a declared `contentLength` above `Int.MaxValue` writes the chunk bytes, stops
  at the declared length, and reports exact positive byte counts on stream-end failure instead of
  truncating the remaining length to a negative or zero write size.
- **HTTP client 303 redirects** — a 303 See Other converts any method other than GET or HEAD to a
  bodyless GET, removes the request body and content headers (`Content-Length`, `Content-Type`,
  `Content-Encoding`, `Transfer-Encoding`, and content metadata fields), and preserves other
  headers subject to the existing same-origin and cross-origin credential policy. A 303 after GET
  or HEAD keeps that method without a body; 301, 302, 307, and 308 keep their existing method,
  body, and header replay.
- **HTTP/2 request rate** — HTTP/2 requests pass through the same per-IP request-rate check as
  HTTP/1.1 before the handler runs. Over-budget streams return 429 with `Retry-After`,
  `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset`, and the same body as HTTP/1.1,
  without closing the connection.
- **HTTP/2 streaming responses** — a handler response with `Body.Stream` (including `Response.sse`
  and `Response.withSSE`) fails closed with `500 Internal Server Error`,
  `Content-Type: text/plain; charset=utf-8`, a matching `Content-Length`, and body
  `Internal Server Error`; stream chunks are not pulled and no DATA is emitted. HTTP/1.1 streaming
  responses are unchanged.
- **HTTP/2 request bodies** — the server enforces `HttpServerConfig.maxRequestSize` while
  accumulating DATA frames and rejects a declared `Content-Length` above the cap before buffering.
  Oversized streams are reset with `RST_STREAM(ENHANCE_YOUR_CALM)` without invoking the handler.
- **TLS reads** — `SSLSocketChannel.read` returns application bytes produced before a coalesced
  TLS close_notify or a truncated-record EOF, and returns `-1` only after those bytes drain. A
  truncated record at EOF is discarded instead of leaving the network buffer in write mode for
  later reads.
- **HTTP/1.1 parser** — header field names are no longer trimmed: whitespace before the colon and
  obsolete line folding are rejected (RFC 9112 §5.1, §5.2). Content-Length accepts digits only
  (RFC 9110 §8.6), chunk sizes accept hex digits only (RFC 9112 §7.1), and a bare-LF line ending is
  a framing error mapped to 400 with Connection: close (RFC 9112 §2.2).
- **HTTP/2 SETTINGS** — a SETTINGS initial-window delta that overflows an active stream's send
  window is a connection FLOW_CONTROL_ERROR; the server sends GOAWAY instead of silently ignoring
  it.
- **Cookie jar** — host-only cookies for IPv6 and IPv4 origins are stored and returned; a bracketed
  IPv6 domain literal is validated syntactically without a DNS lookup.
- **HTTP/2 peer GOAWAY** — the server records a peer GOAWAY, answers with GOAWAY(NoError), drains
  queued input for up to 250 ms, and closes without RST. Unknown peer error codes are normalized to
  NoError and never echoed; h2spec 7.1 passes.

- **HTTP/2 client** — a DATA frame on a stream the client never opened, a PUSH_PROMISE, or a
  HEADERS frame on a peer-initiated stream is a connection `PROTOCOL_ERROR` (RFC 9113 Sections
  5.1, 6.6, 8.4). The client advertises `ENABLE_PUSH=0` and caps the completed-response buffer at
  `maxConcurrentStreams`; a hostile server can no longer grow client memory with phantom or
  pushed streams.
- **Client response caps** — a `Body.Text`, `Body.Binary`, or `Body.Stream` installed by a response
  interceptor is checked against `maxResponseBytes` before decoding; a stream is collected chunk by
  chunk and the check fails before appending a chunk that would cross the cap.
- **HTTP/2 client frames** — a header block split across CONTINUATION frames is assembled, and a
  frame interleaved between HEADERS and CONTINUATION is a connection `PROTOCOL_ERROR`. Peer
  SETTINGS and PING floods are bounded at 50 and 20 per 10 seconds; a frame larger than the
  advertised `maxFrameSize`, or a header list larger than `maxHeaderListSize`, is rejected.
- **HTTP/1.1 client** — interim 1xx responses are skipped before the final response, capped at 10;
  bytes left in the reader after a response body fail the request instead of desyncing the next
  keep-alive request.
- **WebSocket client** — a second non-final data frame during a fragmented message is a protocol
  error instead of restarting assembly and discarding the fragments already received.
- **Cookie jar** — bounded to 180 cookies per domain, 4096 bytes per cookie, and 3000 cookies
  total; expired entries are removed first, then the oldest are evicted, and a cookie that does not
  fit is dropped. `CookieJar.inMemory(...)` accepts explicit bounds. A `Domain` attribute that does
  not match the request host, or names a public suffix such as `.com`, is not stored.
- **HTTP/1.1 responses** — HEAD, 204, and 304 responses are bodyless regardless of
  `Content-Length`; duplicate `Content-Length` values, non-numeric status codes, and bytes after a
  body are rejected. Only 301, 302, 303, 307, and 308 are followed; 304 is returned, and redirects
  to a non-HTTP scheme or from https to http are refused.
- **HTTP/2 responses** — a trailer section completes the response with the initial headers and
  body; a server `SETTINGS_ENABLE_PUSH`, an unknown pseudo-header, a pseudo-header after a regular
  field, a duplicate `:status`, or an uppercase field name is a connection error; a zero
  `WINDOW_UPDATE` increment is rejected.
- **HTTP/2 trailers** — trailer `HEADERS` blocks split across `CONTINUATION` frames are assembled
  and validated on the server and client connections. Interleaved or wrong-stream `CONTINUATION`
  sequences are connection protocol errors, a trailer block without `END_STREAM` or with a
  pseudo-header fails the stream or connection with a protocol error, and continuation bytes are
  bounded by `maxHeaderListSize` (RFC 9113 Sections 6.10 and 8.1).
- **HTTP/1.1 transfer coding** — a response carrying both `Transfer-Encoding` and `Content-Length`,
  or a transfer coding other than `chunked`, is rejected with a protocol error instead of trusting
  the ambiguous framing (RFC 9112 Section 6.1).
- **Cookie jar** — common two-level public suffixes such as `co.uk` and `com.au` are rejected; the
  full Public Suffix List is not bundled and the residual is recorded in `SECURITY.md`.
- **HTTP/2 Host parity and scheme-aware default ports** — HTTP/2 request conversion synthesizes
  `Host` from `:authority` when no regular `Host` field is present, rejects duplicate `Host` fields
  and a `Host` that conflicts with `:authority`, and validates the synthesized field through the
  same `Headers.add` path as other fields. Client `Host` generation, HTTP/2 `:authority`, and
  HTTP/1.1 absolute-form `Host` replacement share one scheme-aware default-port rule (`http` 80,
  `https` 443), so `http://host:443` and `https://host:80` retain their explicit ports while true
  scheme defaults are omitted.

### Build

- **Toolchain** — sbt updated to 2.1.4, and `ThisBuild / ghoulaSbtVersion := "2.1.4"` advances the
  `ghoulaCheckVersions` expectation to match. Workflows pin the sbt runner to 2.1.4 and
  `sbt/setup-sbt` to v1.6.1.
- **Action and tool pins** — `hakimjonas/.github/.github/actions/scala-setup` moved from
  `7e0a1344c78d4fbe441a2fc82598644113ebd51e` to `59207cd94304ddcad0e5f75fe247baa881a9ce71`. The
  Autobahn runner image is pinned to
  `crossbario/autobahn-testsuite:25.10.1@sha256:519915fb568b04c9383f70a1c405ae3ff44ab9e35835b085239c258b6fac3074`,
  and `scripts/run-hpack-vectors.sh` checks out the HPACK test vectors at commit
  `8a1406e7d14bfcb6c046021f13cc15cfb162726d` and verifies `HEAD` against it.

## [1.0.0-alpha.2] - 2026-09

Ecosystem findings from the melian work (`ecosystem-findings-from-melian.md`), items 1-8. Adds a
fourth module: `eru-http-acme`.

### Core (`eru-http-core`)

- Full RFC status registry: every registered status code (1xx-5xx, RFC 9110 plus 102/207/208/226/
  421/422/423/424/425/428/431/451/505/506/507/508/510/511), with `requiredHeaders(426) = {Upgrade}`
  and 205 excluded from body-allowing statuses. 203/206/300/407/408/416 gained their missing reason
  phrases.
- `Response.tooManyRequests(retryAfter: Duration, body)` and a `Retry-After` HTTP-date overload —
  renders non-negative `delay-seconds`, fails on negative delays (RFC 9110 Sections 15.5.14, 14.2).
- `Response.addCookie(cookie)` — appends to `Set-Cookie`, the one field RFC 9110 Section 5.5 exempts
  from list combination, so cookie-issuing middlewares no longer clobber each other.
- Client address mechanism (both surfaces): a typed attributes channel
  (`Request.AttributeKey[A]` + `Request.withAttribute`/`attribute`) and
  `Request.clientAddress: Option[ClientAddress]` carrying the resolved address with its
  provenance (`TcpPeer`, `ProxyProtocol`, `ForwardedFor`).
- `CanEqual` givens next to the comparable value types (`Method`, `StatusCode`, `Port`, `Uri`,
  `HeaderName`, `HeaderValue`, `MediaType`, `Cookie`, `ETag`, `SameSite`, `HttpVersion`,
  `ContentEncoding`, `StatusClass`, `WebSocketCloseCode`) for `-language:strictEquality` consumers.

### Server (`eru-http-server`)

- `Request.clientAddress` is populated for HTTP/1.1 and HTTP/2 requests from the same resolution
  `PerIpGovernor` uses: TCP peer, PROXY-v2-derived, or leftmost-untrusted `X-Forwarded-For` behind
  `trustedProxies` — rate limiting and this surface can never disagree.
- WebSocket pending-handler registry leak fixed: entries are inserted only after the handshake
  validates, claimed before the 101 is written, and reclaimed (`dropPendingFor`) when a wrapping
  middleware discards a marked 101; a bounded registry (`MaxPendingHandlers`) caps pathological
  composition. Covered by the new hostile `PendingHandlerRegistrySpec` (mid-handshake abort bursts).
- `HttpServer.shutdown` doc states the CAS idempotency contract ("safe to call multiple times and
  concurrently").
- Hostile tests run again: sbt 2 forks test JVMs with a clean environment, so `HOSTILE=true` was
  silently ignored; the build now forwards the opt-in flag to forked JVMs.

### ACME (`eru-http-acme`, new module)

- RFC 8555 client (ES256 JWS, embedded-JWK account creation, `kid` references, nonce management
  with badNonce retry, POST-as-GET) producing `TlsConfig` from a persisted PKCS12 keystore.
- HTTP-01 challenge responder (`AcmeHttp01`) as a handler wrapper, plus a redirect helper.
- Provisioner (`AcmeProvisioner.start`) with cached-cert reuse and a renewal-before-expiry daemon
  loop; staging/production/stub directory URLs via `AcmeConfig`.
- Hand-rolled PKCS#10 CSR (SAN via `extensionRequest`) — validated by the JDK's own parser; PEM
  encode/decode; minimal JSON for the protocol. No new external dependencies.

### Dependencies

- Eru bumped to `1.0.0-alpha.1` (was `1.0.0-alpha`), matching the published pairing.

## [1.0.0-alpha] - 2026-09

Initial public release. The library ships in three modules.

### Core (`eru-http-core`)

- Validated HTTP model: `Method`, `StatusCode`, `Uri`, `Port`, `HeaderName`, `HeaderValue`, `Headers`, `Request`, `Response`, `HttpVersion`, `MediaType`, `Body`, `Chunk`, `ChunkStream`, `Bytes`, `Charset`.
- `BodyEncoder` / `BodyDecoder` typeclasses with givens for `String`, `Bytes`, `Unit`, and `Body`.
- HTTP semantics per RFC 9110: method/body validation, required headers, forbidden header combinations, cacheable statuses, and the QUERY method (RFC 10008) — a safe, idempotent method whose request content carries the query, framed like POST with a required `Content-Type`, and the `Accept-Query` response field (RFC 9651 Structured Fields) with client-side discovery.
- RFC 9111 `CacheControl` and `CacheDirective` with parse/serialize round-trips; `ETag` and `HttpDate`.
- RFC 6265 `Cookie` parsing and serialization; RFC 7578 `Multipart` and `Part`.
- `ServerSentEvent` construction, parsing, and serialization.
- `ContentEncoding` (gzip, deflate, brotli) with `Compression` codecs.
- TLS configuration (`TlsConfig`, `TlsVersion`) and `SSLContextFactory`, `SSLSocketChannel`.
- HTTP/1.1 parser and writer with smuggling-class defenses: duplicate `Content-Length`, conflicting `Content-Length`/`Transfer-Encoding`, duplicate `Host`/`Transfer-Encoding`, missing `Host`, and body-bearing safe methods are rejected with 400 before dispatch.
- HTTP/2 (RFC 9113): frame codec, HPACK encoder/decoder, client and server connection state machines.
- WebSocket (RFC 6455): frame parser/writer, handshake, error model.

### Client (`eru-http-client`)

- `HttpClient` with `send` and decoded `execute`, redirect handling, request/response interceptors.
- Connection pooling with per-host limits, pooled buffers and readers, TLS session and HTTP/2 connection reuse.
- `CookieJar` with domain/path matching and expiration.
- Automatic decompression (gzip, deflate, brotli).
- `WebSocketClient` with subprotocol negotiation and connect/handshake timeouts.

### Server (`eru-http-server`)

- `HttpServer` on blocking NIO with one virtual thread per connection; `SO_REUSEPORT` multi-acceptor mode.
- Per-connection timeouts: idle keep-alive bound and Slowloris-defeating header read timeout.
- `Middleware` library: logging, CORS, auth, request IDs, error handling, compression, conditional application.
- Per-IP governance: connection caps, accept-rate and request-rate token buckets with a fail-closed tracked-IP cap.
- PROXY protocol v2 parsing (`Off` / `Optional` / `Required`) with trusted-proxy CIDR allowlisting.
- TLS with ALPN-based HTTP/2 negotiation; graceful shutdown bounded by `gracefulShutdownTimeout`.
- Per-phase socket-level read deadlines: the header phase of every request is bounded by `readHeaderTimeout` and answers 408; the keep-alive gap is bounded by `idleTimeout`.
- PROXY protocol v2 over TLS: the preamble is parsed on the raw socket before the handshake, so a PROXY-emitting LB works with TLS termination at the server.
- WebSocket `closeTimeout` is enforced: a peer that ignores the server-initiated Close is force-closed at TCP level.
- `Middleware.bodyLimit` answers 413 with per-content-type limits before the handler runs.
- Body-stream framing failures (malformed chunk size, forbidden trailer, over-limit chunked bodies) surface as 400 instead of silently truncating; strict path validation is on by default; `HttpServerConfig.edge` ships per-IP governance for edge-exposed deployments.
- systemd watchdog integration (`READY=1`, `WATCHDOG=1`, `STOPPING=1`).
- WebSocket server with a ping/pong watchdog that closes silent peers.

### Tests

The release suite covers unit and integration tests per module, plus an opt-in hostile suite (`HOSTILE=true sbt testAll`) covering request smuggling, slowloris, connection floods, oversized frames, TLS handshake stalls, and rate-limit abuse. Compliance harnesses: Autobahn 247/247, h2spec 145 passed / 1 skipped, HPACK vector suite. See [HOSTILE_TESTING.md](HOSTILE_TESTING.md).

### Security hardening

Request validation runs on the HTTP/2 path as well as HTTP/1.1 (QUERY without `Content-Type` and bodyless-method violations answer 400 on the stream); credentials are stripped on cross-origin redirects per RFC 9110 Section 11.5; absolute-form request targets are normalized per RFC 9112 Section 3.2.2; PROXY v2 payload bounds are enforced; client streaming bodies declare their framing (Content-Length or Transfer-Encoding: chunked). QUERY carries its own matrix: framing edges, 413 size limits, chunked truncation pinning, trailers, 301/302/303/307 redirect semantics with credential hygiene, redirect-budget bounds, streaming bodies, and large-body flow control over HTTP/2. See [SECURITY.md](SECURITY.md) for the advisory cross-check.
