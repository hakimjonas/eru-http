# Hostile testing guide

This repo includes an opt-in suite of hostile tests: adversarial workloads that
subject the server and client to attack traffic (Slowloris, OOM floods, stream
exhaustion, malformed frames, fast shutdown under load, and related inputs) and
assert survival.

They are gated because they are expensive (many concurrent sockets, sustained
floods, resource snapshotting) and would slow the default development loop.

## Running

```bash
# All tests, all modules. The HOSTILE value is forwarded to the forked test JVM.
HOSTILE=true sbt testAll

# Hostile suites in the core, client, and server modules (the CI command)
HOSTILE=true sbt "coreJVM/Test/testFull;client/Test/testFull;server/Test/testFull"

# One spec by fully qualified class name
HOSTILE=true sbt 'server/Test/testOnly net.ghoula.eru.http.server.hostile.SlowlorisAttackSpec'
```

Without `HOSTILE=true`, tests that call `requireHostileMode()` are skipped
(MUnit reports "Skipped", not "Passed"). This keeps the signal honest: a green
run of `sbt testAll` does not imply hostile-suite coverage.

`HOSTILE_TESTING` is read from the forked test JVM's environment by
`HostileTestBase`; `build.sbt` forwards `HOSTILE` through `Test / envVars` and
forwards `-Dhostile` through `Test / javaOptions`. `HostileTestBase` also accepts
`-Dhostile=true`. If a long-running sbt server predates a change to the build's
environment forwarding, restart it with `sbt --client shutdown`.

## Layout

The test tree contains 44 hostile-gated specs (7 core, 31 server, 6 client);
`HostileTestBase` and the client raw-server helpers are support files, not
gated specs.

```
eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/hostile/
  HostileTestBase.scala              — FunSuite subclass with requireHostileMode() gate
  ResourceSnapshot.scala             — heap/FD/thread counts with GC hint before capture
  H2ContinuationFloodSpec.scala      — CVE-2024-27316 validation
  H2PingFloodSpec.scala              — CVE-2019-9512 validation
  H2RapidResetSpec.scala             — CVE-2023-44487 validation
  H2SettingsFloodSpec.scala          — CVE-2019-9515 validation
  H2StreamExhaustionSpec.scala       — HTTP/2 stream-count and per-stream memory bounds

eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/h2/
  H2ClientHostileSpec.scala          — hostile-gated; malformed server frames against the client
  H2ParserHardeningSpec.scala        — hostile-gated; malformed HPACK and frame headers
  RawH2Server.scala                  — raw TLS HTTP/2 server helper for the two specs above

eru-http-server/src/test/scala/net/ghoula/eru/http/server/hostile/
  AcceptorResilienceSpec.scala           — `Eru.forever` mechanism test and vanish-burst survival pin
  BodyReadTimeoutSpec.scala              — per-read body deadline
  ChunkedTrailerSpec.scala               — chunked trailer section and pipeline alignment
  ClientAddressSpec.scala                — resolved client address from peer, XFF, PROXY v2
  ConcurrentShutdownSpec.scala           — shutdown resource cleanup
  ConnectionFloodSpec.scala              — maxConnections actual bound
  ContentLengthAttackSpec.scala          — concurrent Content-Length OOM and chunked-over-limit
  H2BodyCapSpec.scala                    — HTTP/2 maxRequestSize enforcement
  H2ConcurrentStreamStressSpec.scala     — interleaved streams, flow control, GOAWAY
  H2GoAwayCloseSpec.scala                — peer GOAWAY close path
  H2RateLimitSpec.scala                  — HTTP/2 per-IP request-rate governance
  H2StreamingResponseSpec.scala          — HTTP/2 Body.Stream fails closed
  IpConnectionLimitSpec.scala            — per-IP concurrent connection cap
  KeepAliveHeaderTimeoutSpec.scala       — keep-alive header deadline and 408
  KeepAlivePipelineSpec.scala            — HTTP/1.1 pipelining via reset()
  ParseErrorResponseSpec.scala           — parse errors answer 400/408 before close
  PendingHandlerRegistrySpec.scala       — WebSocket pending-handler registry cleanup
  ProxyOverTlsH2Spec.scala               — PROXY v2 over TLS with ALPN h2
  ProxyOverTlsSpec.scala                 — PROXY v2 over TLS
  ProxyProtocolIntegrationSpec.scala     — PROXY v2 end-to-end
  ProxyProtocolStallSpec.scala           — stalled PROXY preamble does not park the acceptor
  RateLimitSpec.scala                    — per-IP request rate
  RequestSmugglingSpec.scala             — framing and smuggling rejections
  RequestValidateSpec.scala              — wire Request.validate rules
  SlowlorisAttackSpec.scala              — Slowloris stall and byte-drip attacks
  StrictPathSpec.scala                   — strict path control-character validation
  TlsHandshakeTimeoutSpec.scala          — TLS handshake deadline
  WebSocketCloseTimeoutSpec.scala        — WebSocket closeTimeout enforcement
  WebSocketOriginSpec.scala              — WebSocket Origin allowlist
  WebSocketPongTimeoutSpec.scala         — ping/pong watchdog and write lock
  XForwardedForSpec.scala                — XFF trusted-proxy resolution for rate limits

eru-http-client/src/test/scala/net/ghoula/eru/http/client/hostile/
  RawHttp1Server.scala               — raw HTTP/1.1 server helper for client tests
  RawWebSocketServer.scala           — raw WebSocket server helper for client tests
  CookieJarHostileSpec.scala         — cookie storage bounds and domain/suffix rejection
  H2ResponseValidationSpec.scala     — HTTP/2 response pseudo-header and header validation
  Http1ClientHostileSpec.scala       — malformed HTTP/1.1 responses against the client parser
  TlsProtocolDowngradeSpec.scala     — TLS protocol and cipher downgrade rejection
  TlsHostnameMismatchSpec.scala      — TLS hostname verification mismatch rejection
  WebSocketClientHostileSpec.scala   — malformed WebSocket frames against the client
```

Server-level specs import `HostileTestBase` and `ResourceSnapshot` from the
core test tree. This is enabled by `dependsOn(coreJVM % "compile->compile;test->test")`
in `build.sbt`. The two core `h2` specs live outside the `hostile` package but
extend `HostileTestBase` and call `requireHostileMode()` in every test.

## Hostile coverage

Every spec below is hostile-gated: its tests call `requireHostileMode()` and are
skipped unless `HOSTILE=true` or `-Dhostile=true`.

### Core hostile specs

| Spec | Notes |
|------|-------|
| H2ContinuationFloodSpec | CONTINUATION flood capped at `maxHeaderListSize` with GOAWAY(COMPRESSION_ERROR); wrong-stream CONTINUATION rejected with ProtocolError; valid multi-CONTINUATION under the limit succeeds. |
| H2PingFloodSpec | PING flood capped with GOAWAY(ENHANCE_YOUR_CALM); one legitimate keepalive PING is ACKed without GOAWAY. |
| H2RapidResetSpec | Rapid-reset budget capped with GOAWAY(ENHANCE_YOUR_CALM); one legitimate reset is accepted without GOAWAY. |
| H2SettingsFloodSpec | SETTINGS flood capped with GOAWAY(ENHANCE_YOUR_CALM); one legitimate SETTINGS update is accepted without GOAWAY. |
| H2StreamExhaustionSpec | Streams beyond `maxConcurrentStreams` get RST_STREAM(REFUSED_STREAM); per-stream memory overhead is bounded under attack. |
| H2ClientHostileSpec | Raw TLS servers drive malformed server behavior at the client: DATA after END_STREAM, HEADERS on a closed stream, RST_STREAM mid-body, split/interleaved CONTINUATION, SETTINGS and PING floods, frame and header-list limits, GOAWAY mid-body and new streams, response trailers including split trailer CONTINUATION, interleaved and wrong-stream sequences, missing `END_STREAM`, pseudo-headers, and the header-list cap, illegal server SETTINGS, WINDOW_UPDATE edges, DATA padding misuse, and unknown frame types. |
| H2ParserHardeningSpec | Malformed HPACK (invalid Huffman padding, EOS symbol, table-size updates, index 0, overflowing prefix) and framing errors (stream 0 frames, reserved bit, unsolicited SETTINGS ACK, ACK storm bound). |

### Server hostile specs

| Spec | Notes |
|------|-------|
| AcceptorResilienceSpec | `Eru.forever` stops on iteration failure (mechanism test); acceptor survives a burst of peers that vanish before socket setup (survival pin). Both tests are hostile-gated. |
| BodyReadTimeoutSpec | Chunked body stalled mid-body is cut by `bodyReadTimeout`; a body trickling faster than the timeout is served normally. |
| ChunkedTrailerSpec | Trailer field consumed with pipelined request aligned; multiple trailers; no trailers; forbidden trailer and malformed chunk size reach the client as 400. |
| ClientAddressSpec | `Request.clientAddress` for direct peer, trusted XFF leftmost untrusted, all-trusted fallback, untrusted XFF ignored, and PROXY v2 preamble source. |
| ConcurrentShutdownSpec | Shutdown after idle releases resources; shutdown closes idle keep-alive connections; repeated start/shutdown cycles do not leak. |
| ConnectionFloodSpec | Excess connections blocked until slots free; recovery after flood releases; FD count bounded under sustained load. |
| ContentLengthAttackSpec | 200 concurrent Content-Length attackers do not exhaust heap; connection closes after 413; chunked-over-limit answers 400 instead of silently truncating. |
| H2BodyCapSpec | Body exactly at `maxRequestSize` reaches the handler with 200; DATA above the cap gets RST_STREAM(ENHANCE_YOUR_CALM); cross-frame accumulation crossing the cap is rejected without window credit; declared Content-Length above the cap is rejected before DATA buffering. |
| H2ConcurrentStreamStressSpec | 16 interleaved peer streams keep state and flow control consistent; HEADERS with CONTINUATION completes while a reset stream stays Closed; WINDOW_UPDATE changes windows; connection window overflow sends GOAWAY(FLOW_CONTROL_ERROR); stream window overflow sends RST_STREAM(FLOW_CONTROL_ERROR) and keeps the connection. |
| H2GoAwayCloseSpec | Unknown and known peer GOAWAY codes close cleanly and the server answers NoError; peer GOAWAY during the request body closes cleanly; SETTINGS initial-window overflow sends GOAWAY(FLOW_CONTROL_ERROR). |
| H2RateLimitSpec | Within burst returns 200, over-burst returns 429 with headers and no handler call; trusted-proxy XFF subject isolation with connection reuse after 429; below-limit control returns 200 with the handler body. |
| H2StreamingResponseSpec | Server-side `Response.sse` and direct `Body.Stream` over HTTP/2 fail closed with 500 and no stream DATA; fixed `Body.Text` and `Body.Binary` return 200 with their body. Client-side HTTP/2 scoped streaming is covered in `HttpClientStreamingSpec` and `H2IntegrationSpec`. |
| IpConnectionLimitSpec | Excess connections from one IP are dropped via TCP close; other IPs unaffected; releasing connections lets new ones through. |
| KeepAliveHeaderTimeoutSpec | Keep-alive header drip beyond `readHeaderTimeout` is cut with 408; silent keep-alive connection is reaped by `idleTimeout`; header-phase stall answers 408 before close on plain and TLS connections. |
| KeepAlivePipelineSpec | 10 pipelined requests and 100 requests in chunked writes with jitter all deliver in order; partial next-request bytes survive `reset()` and complete on the next read. |
| ParseErrorResponseSpec | Invalid method, malformed request line, invalid URI, and invalid header name answer 400; header read timeout answers 408 then closes; a later connection still serves valid requests. |
| PendingHandlerRegistrySpec | Completed WebSocket upgrade claims its entry; mid-handshake aborts do not strand entries; a discarded marked 101 is reclaimed. |
| ProxyOverTlsH2Spec | Required mode PROXY preamble over TLS with ALPN h2 serves an HTTP/2 request; Optional mode plain TLS h2 without a preamble is served through seed replay. |
| ProxyOverTlsSpec | Required mode PROXY preamble over TLS is accepted and served; plain TLS without preamble is rejected; Optional mode replays the peeked ClientHello bytes and serves the plain TLS client. |
| ProxyProtocolIntegrationSpec | Valid preamble accepted and its client IP used for per-IP governance; missing preamble rejected; Optional fallback to TCP peer; Off mode treats preamble bytes as bad HTTP; payload over 1 KB and truncated payload rejected; TLV junk ignored. |
| ProxyProtocolStallSpec | A peer stalling mid-preamble does not starve well-behaved clients. |
| RateLimitSpec | First burst succeeds; excess returns 429 with Retry-After and X-RateLimit headers; 429 keeps the connection alive; a drip at half the sustained rate succeeds. |
| RequestSmugglingSpec | Rejects CL+TE co-presence, duplicate and comma-joined Content-Length, duplicate Host and Transfer-Encoding, QUERY framing conflicts, CRs, bare-LF lines, signed or spaced Content-Length, non-hex chunk sizes, mixed-case duplicate TE, whitespace before colon, and folded Content-Length; accepts OWS-padded Content-Length and chunk extensions; keep-alive alignment rejects the CL+TE prefix without serving the smuggled GET. |
| RequestValidateSpec | HTTP/1.1 without Host returns 400; GET and DELETE with a body return 400; valid GET and POST still work; QUERY without Content-Type returns 400 and valid QUERY works; absolute-form conflicting Host serves the target authority and absolute-form without Host returns 400. |
| SlowlorisAttackSpec | 1000 stalled half-requests are closed within `readHeaderTimeout`; legitimate clients stay responsive; byte-drip with gaps beyond the timeout is killed; resources are released after the attack. |
| StrictPathSpec | NUL and bare CR in path return 400; literal `..` and `%00` are accepted byte-faithfully; default config is strict; explicit opt-out accepts NUL; normal path returns 200 under strict mode. |
| TlsHandshakeTimeoutSpec | Stalled partial ClientHello is disconnected within `tlsHandshakeTimeout`; a legitimate client succeeds while another stalls; post-handshake reads are not bound by the handshake timeout. |
| WebSocketCloseTimeoutSpec | Client ignoring the server Close is force-closed within `closeTimeout`; client echoing Close closes cleanly without premature force-close. |
| WebSocketOriginSpec | Allowlisted Origin gets 101; mismatched Origin gets 403; missing Origin gets 403 when an allowlist is configured; default `None` accepts any or missing Origin; multi-entry allowlist matches any entry. |
| WebSocketPongTimeoutSpec | Silent client receives a server Ping within `pingInterval`; Pong reply keeps the connection open; missing Pong triggers Close and TCP close; `pingInterval=None` sends no frame; write lock serializes handler `sendText` with the watchdog Ping. |
| XForwardedForSpec | Trusted TCP peer uses the leftmost untrusted XFF entry as rate-limit subject; untrusted peer ignores XFF; malformed XFF falls back to TCP peer; all-trusted chain falls back to TCP peer; mixed chain uses the leftmost untrusted IP. |

### Client hostile specs

| Spec | Notes |
|------|-------|
| CookieJarHostileSpec | Jar keeps at most 180 cookies per domain with oldest eviction; cookies for an unrelated domain, a public suffix, or a common two-level public suffix are not stored. |
| H2ResponseValidationSpec | Rejects duplicate or missing `:status`, unknown pseudo-header, pseudo-header after a regular header, and uppercase header name; scoped streaming rejects malformed trailers (pseudo-header, missing `END_STREAM`, interleaved or wrong-stream `CONTINUATION`, oversized header block, second final headers) with `ProtocolError` and removes the connection with GOAWAY. |
| Http1ClientHostileSpec | Malformed HTTP/1.1 responses: absurd or missing chunked termination, oversized trailers, truncated Content-Length, bytes after body, 1xx skipping and flood bound, bodyless HEAD/204/304 reuse, duplicate Content-Length, obs-fold, invalid header names, status-line limits and numeric validation, chunk extensions, forbidden trailers, `Connection: close` with short body, redirect scheme/host and Location validation, CL+TE conflict, and non-chunked transfer coding. |
| TlsProtocolDowngradeSpec | Real TLS handshakes: TLS 1.3-only server rejects TLS 1.1; weak CBC cipher rejected by the allowlist. |
| TlsHostnameMismatchSpec | Matching `localhost` cert succeeds under trust-all plus `verifyHostname = true`; wrong-host cert fails the TLS handshake and the handler does not run. |
| WebSocketClientHostileSpec | Fragmented message over `maxMessageSize` fails before the fragment is read; second non-final data frame mid-fragmentation is a protocol error; inbound frame over `maxFrameSize` is bounded by `maxMessageSize`; interleaved control frame resumes assembly; invalid close code, non-UTF-8 close reason, and masked server frame are rejected. |

## Related contract and security specs

These specs exercise streaming, protocol, and security contracts related to the
hostile work. The Gate column states whether normal `sbt testAll` runs them or
whether they require `HOSTILE=true`. The three hostile-gated specs in this table
also appear in the hostile coverage tables above.

| Spec | Module / package | Gate | Notes |
|------|------------------|------|-------|
| H2BodyCapSpec | server `server.hostile` | Hostile-gated | HTTP/2 `maxRequestSize` cap, RST_STREAM, no window credit, declared Content-Length rejection, exact-cap acceptance. |
| H2StreamingResponseSpec | server `server.hostile` | Hostile-gated | Server-side HTTP/2 `Response.sse` and direct `Body.Stream` fail closed with 500 and no stream DATA; fixed bodies return 200. |
| H2RateLimitSpec | server `server.hostile` | Hostile-gated | HTTP/2 429 shape, XFF subject isolation, connection reuse after 429. |
| H2ResponseHeadersSpec | server `server` | Always-run | Connection-specific HTTP/2 response fields filtered before HPACK; `te` rule; SSE fails closed with 500; HTTP/1.1 headers unchanged. |
| ResponseFramingSpec | server `server` | Always-run | HTTP/1.1 response framing derived from the body: handler-set `Content-Length` on a stream without a declared length, mismatched, duplicate, malformed, and conflicting framing answer 500; matching fixed, chunked, and empty framing arms preserved. |
| ServerResponseValidationSpec | server `server` | Always-run | HTTP/1.1 handler response validation: body on 204, missing `Location` on 201, missing `Allow` on 405, and `Content-Length` plus `Transfer-Encoding` answer 500 with valid framing; valid 204, 201 with `Location`, 405 with `Allow`, 200, and keep-alive after 500 preserved. |
| ClientResponseValidationSpec | client `net.ghoula.eru.http.client` | Always-run | Client parse-path validation on raw HTTP/1.1 and HTTP/2 responses: missing `Location` on 201, missing `Allow` on 405, body on 204, and `Content-Length` plus `Transfer-Encoding` fail with `HttpError.InvalidResponse`; valid 201 with `Location`, 204/304 with `Content-Length` and no body, and 200 responses pass. |
| BodyStreamContractSpec | server `server` | Always-run | Server chunked request body streams: clean consumption keeps keep-alive; untouched, partial, and failed streams force `Connection: close`; handler status and body preserved. |
| ChunkStreamContractSpec | core `net.ghoula.eru.http` | Always-run | Typed `ChunkStream.pull` errors, sticky terminal failures, clean end, cumulative cap, framing failures, and `Body.Stream` propagation. |
| ResponseReaderSpec | core `net.ghoula.eru.http` | Always-run | Public bounded response reader: seed bytes, bodyless HEAD/204/304, Content-Length and chunked caps, read timeouts, `reset()`, and additive fixed streaming: headers-only parse without body read, bounded incremental pulls, no read past the declared length, over-cap rejection before allocation, truncation failure caching, and fixed pull timeout. |
| CompressionStreamSpec | core `net.ghoula.eru.http` | Always-run | Incremental `compressChunks`/`decompressChunks`: split input, incremental output, exact caps, bombs, concatenated gzip, trailing/corrupt/truncated input, identity, close semantics. |
| ServerSentEventStreamSpec | core shared `net.ghoula.eru.http` | Always-run | Incremental `parseChunks`: split frames and UTF-8, charsets, line endings, failure mapping, early stop, agreement with `parse`/`parseStream`. |
| HttpClientStreamingSpec | client `net.ghoula.eru.http.client` | Always-run | Scoped streaming responses: HTTP/1.1 headers-first chunked and fixed Content-Length delivery and cleanup; HTTP/2 headers-first delivery with 1xx and split headers, flow-control credit, single-frame and split trailers, pre-use and during-stream caps, headers/per-pull/send-fiber timeouts, early-return/abort/failure cleanup and fresh connections, clean reuse, redirects, interceptors, decompression, HTTP/2 request `Body.Stream` rejection, and the server fail-closed 500 boundary. |
| SSLSocketChannelReadSpec | core `net.ghoula.eru.http` | Always-run | Coalesced final data and close-notify, separated records, clean close-notify EOF, partial-record EOF. |
| H2ServerConnectionSpec | core `h2` | Always-run | Preface, frame bounds, header-list cap, response header filtering, split response HEADERS/CONTINUATION header blocks between the peer max frame size and 64 KiB, split trailer HEADERS/CONTINUATION assembly and rejections, GOAWAY, SETTINGS overflow. |
| H2IntegrationSpec | client `client` | Always-run | HTTP/2 GET/POST, empty bodies, multiple requests, compressed response, response cap, split request and response HEADERS/CONTINUATION header blocks between the peer max frame size and 64 KiB, Host synthesized from `:authority` when absent, invalid handler responses answering 500 while valid 201/204 pass; scoped HTTP/2 streaming GET/POST/large responses, bodyless HEAD/204/304, compressed streaming, request and response interceptors seeing `Body.Stream`, and unchanged whole-body `send`/`execute`. |
| H2ValidationSpec | examples `net.ghoula.eru.http` | Always-run | HTTP/2 wire validation: QUERY Content-Type, GET body, `:path` control characters, `:scheme`, Host synthesis from `:authority`, matching explicit Host, conflicting Host/`:authority`, and duplicate Host rejection. |
| HttpClientRedirectSpec | client `client` | Always-run | 303 method becomes bodyless GET with content headers removed; GET/HEAD retention; cross-origin credentials and content headers; 307/308 replay. |
| HttpClientSpec | client `client` | Always-run | QUERY redirects, credential stripping on cross-origin redirects, Host generation and scheme-aware default ports, HTTP/2 `:authority` formatting, cookie jar, decompression. |
| TlsHardeningSpec | core `net.ghoula.eru.http` | Always-run | Protocol and cipher parameters, AEAD allowlist, DRBG SecureRandom, unknown cipher rejection. |
| PostQuantumKeyExchangeSpec | core `net.ghoula.eru.http` | Always-run | X25519MLKEM768 default offer, pinned handshake, classical fallback, unknown named-group rejection. |
| CoreTypesSpec | core shared `net.ghoula.eru.http` | Always-run | Method, status, header, URI builder validation boundaries, request/response validation, QUERY semantics. |
| UriParserSpec | core shared `net.ghoula.eru.http` | Always-run | URI parsing and `parseEither` parity, path/query/fragment character and percent-encoding validation with the path control-character exception, IPv6 and authority rules, code-point query-parameter encoding, and resolution. |
| HttpParserSpec | core `net.ghoula.eru.http` | Always-run | Request/response framing, Content-Length bounds, absolute-form Host with scheme-aware default ports, header syntax rejections, chunk sizes. |
| MiddlewareSpec | server `server` | Always-run | CORS CR/LF rejection, auth, error mapping, compression, body limits. |
| PerIpGovernorSpec | server `server` | Always-run | Connection cap, accept-rate and request-rate buckets, fail-closed tracked-IP cap, concurrency. |
| ProxyProtocolSpec | server `server` | Always-run | PROXY v2 frame parsing, invalid/oversize/truncated rejection, signature bytes, already-peeked bytes. |
| WebSocketHandshakeSpec | core `websocket` | Always-run | Upgrade validation (Host, GET, version, key), accept computation, subprotocols. |
| WebSocketFrameParserSpec | core `websocket` | Always-run | Mask, RSV, opcode, control-frame, payload-size, UTF-8, fragmentation and large-message parsing rules. |
| CompressionSpec | core `net.ghoula.eru.http` | Always-run | Whole-buffer and materializing stream compression/decompression, decompression bomb limits, limit boundaries. |
| ResponseSizeLimitSpec | client `client` | Always-run | `maxResponseBytes` and `maxDecompressedBytes` for raw, decompressed, streamed, and interceptor bodies (interceptor bodies cover `Body.Text` and `Body.Stream`, including under-cap decode, exact-cap acceptance, and over-cap failure). |
| ConnectionPoolSpec | client `client` | Always-run | Scheme-separated pool keying, release/reuse, removal closes connection, per-connection buffer and reader reuse, per-host accounting across schemes, shutdown behavior. |
| HttpClientPoolingSpec | client `client` | Always-run | Connection reuse, per-host and global connection limits, concurrent and mixed-host load, shutdown cleanup. |
| RefContentionStressSpec | client `client` | Always-run | Ref acquire/release contention stress under concurrent load. |

## Writing new hostile tests

1. Extend `HostileTestBase`:

   ```scala
   import net.ghoula.eru.http.hostile.{HostileTestBase, ResourceSnapshot}

   class MyAttackSpec extends HostileTestBase {
     test("some attack") {
       requireHostileMode()  // Must be the first line in the test body
       // ... actual hostile workload ...
     }
   }
   ```

2. Always call `requireHostileMode()` before any setup. Otherwise the test runs
   under default `sbt test` and slows the dev loop.

3. Prefer exact assertions (specific stream IDs, specific byte counts) over
   "more than X%" thresholds. A hostile test that tolerates 10% attack success
   is not a hostile test.

4. When measuring resources with `ResourceSnapshot`:
   - Capture `baseline` after a warmup round so JIT and class-init noise is out.
   - Sleep briefly after the attack completes so virtual threads unwind before
     the `after` snapshot.
   - Bound heap assertions in MB, not bytes. Expected tolerance is `<50MB`
     over an attack, not `<1024`.

5. Tests that observe network behavior at the byte level build raw
   `java.net.Socket` connections in dedicated threads. Do not use
   `SimpleHttpClient` for attack traffic; it abstracts away the misbehavior the
   test exercises.

## CI integration

The hostile suite runs in CI and in the release test job:

- `.github/workflows/ci.yml` `build` job runs on push to `main`, pull requests,
  and `workflow_dispatch`: `sbt check`, `sbt testAll`, `sbt docs`, and the drift
  check `git diff --exit-code -- SECURITY.md CHANGELOG.md MANIFESTO.md HOSTILE_TESTING.md`.
- `.github/workflows/ci.yml` `hostile` job runs on pull requests and
  `workflow_dispatch` (not on push to `main`):
  `HOSTILE=true sbt "coreJVM/Test/testFull;client/Test/testFull;server/Test/testFull"`.
- `.github/workflows/conformance.yml` `hostile` job runs on the weekly schedule
  (Mondays 04:00 UTC) and `workflow_dispatch`: `HOSTILE=true sbt testAll`.
- `.github/workflows/release.yml` `test` job runs on tag pushes and
  `workflow_dispatch` in two commands:
  `HOSTILE=true sbt "coreJVM/Test/testFull;client/Test/testFull"` and
  `HOSTILE=true sbt "server/Test/testFull"`.

Local runs use `HOSTILE=true sbt testAll`; without `HOSTILE=true` the hostile-gated
tests are skipped.
