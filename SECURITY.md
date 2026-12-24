# Security posture

This document is the operator-facing reference for `eru-http`'s security
surface. Each defense is listed with:

- **Status** — enforced by default, opt-in, or documented gap.
- **Config knob** (if any) — the `HttpServerConfig` /
  `WebSocketServerConfig` / `TlsConfig` field that controls it.
- **Defended by** — the test or spec that exercises the mitigation,
  whether always-run or hostile-gated. Hostile-gated specs use
  `HostileTestBase` and require `HOSTILE=true`; most live under
  `**/hostile/`, and two (`H2ClientHostileSpec`, `H2ParserHardeningSpec`)
  live under `eru-http-core/.../h2/`. See `HOSTILE_TESTING.md` for the full
  inventory and gate status.
- **RFC / CVE** — the standards citation or CVE class the defense
  addresses.

---

## Transport layer

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| TLS 1.2 + 1.3 only; TLS ≤ 1.1 rejected at the engine | Enforced | `TlsConfig.protocols` | `TlsProtocolDowngradeSpec`, `TlsHardeningSpec` | RFC 8446 |
| AEAD-only cipher allowlist (no CBC / RC4 / 3DES / NULL / EXPORT) | Enforced | `TlsConfig.cipherSuites` | `TlsProtocolDowngradeSpec` | — |
| Hostname verification on client | Enforced | `TlsConfig.verifyHostname` (default `true`) | `TlsHostnameMismatchSpec` (trust-all trust store, `verifyHostname = true`: matching `localhost` cert succeeds; wrong-host cert fails handshake before the handler runs); `SSLSocketChannel.scala` | RFC 9110 §4.3.4 |
| SNI + ALPN (`h2`, `http/1.1`) | Enforced | (automatic) | `H2IntegrationSpec` | RFC 7301, 6066 |
| TLS handshake timeout | Enforced (default 10s) | `HttpServerConfig.tlsHandshakeTimeout` | `TlsHandshakeTimeoutSpec` | — (Slowloris-over-TLS) |
| TLS 1.3 hybrid key exchange (X25519MLKEM768) | Enforced by runtime default (JDK 25.0.5+) | `TlsConfig.namedGroups`, honored by `HttpServerConfig`, `HttpClientConfig`, and `WebSocketClientConfig` (JVM property `jdk.tls.namedGroups` remains a fallback) | `PostQuantumKeyExchangeSpec` | JDK-8314323 / JEP 527 |

### ACME key material

`AcmeConfig.keyStorePassword` is required; there is no default, so the generated PKCS12 keystores
and PEM private keys are never protected by a published password. Key files are created with mode
0600 and their directory with mode 0700 where POSIX attributes are available. The ACME account key
is ECDSA P-256 with JWS ES256. `AcmeConfig.staging` defaults to true; production issuance is
opt-in.

Renewal uses RFC 9773 ARI when the directory advertises `renewalInfo`: the provisioner queries
`renewalInfo/<certID>` with an unauthenticated GET, persists `renewal-at` and `ari-next-check` under
`storePath/<primary>/`, and sends `replaces` on renewal. If ARI is absent, 404, malformed, or
outside the leaf window, it falls back to the two-thirds rule and retries after 6 hours.

---

## Post-quantum boundary

JDK 25.0.5 enables the X25519MLKEM768 hybrid group by default and lists it as the most preferred
group (JDK-8314323, which implements JEP 527).

Hybrid key exchange protects the TLS 1.3 session key against harvest-now-decrypt-later: the
session key is derived from X25519 and ML-KEM-768, so recovering it requires breaking both.

What the default does not cover:

- Certificate signatures remain ECDSA or RSA. A recorded handshake can be authenticated later if
  the certificate's signature algorithm is broken, independently of the key exchange.
- TLS 1.2 peers negotiate classical groups only; X25519MLKEM768 requires TLS 1.3.
- As of 2026-11-30, no published result breaks RSA-2048, ECDLP, ML-KEM, or ML-DSA. The 2026
  AI-assisted results target RSA-1024 and proposals outside the NIST set (HAWK, LOCKER, ROLLO,
  SBC-VOLE).
- Named-group control is exposed through `TlsConfig.namedGroups` and honoured by
  `HttpServerConfig`, `HttpClientConfig`, and `WebSocketClientConfig`; an unknown name throws at
  connection setup. When the field is unset, the JVM default group list applies.

---

## HTTP/1.1 framing

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Pre-allocation `Content-Length` bound (OOM-safe) | Enforced | `HttpServerConfig.maxRequestSize` (default 10 MB) | `ContentLengthAttackSpec` | Memory-exhaustion class |
| Chunked cumulative-size cap | Enforced | `maxRequestSize` | `ContentLengthAttackSpec` | RFC 9112 §7.1 |
| CL + TE co-presence → 400 | Enforced | (always) | `RequestSmugglingSpec` | RFC 9112 §6.1 |
| Duplicate `Content-Length` → 400 | Enforced | (always) | `RequestSmugglingSpec` | RFC 9112 §6.2 |
| Duplicate `Host` / `Transfer-Encoding` → 400 | Enforced | (always) | `RequestSmugglingSpec` | RFC 9110 §7.2, RFC 9112 §6.1 |
| Comma-joined `Content-Length` → 400 | Enforced | (always) | `RequestSmugglingSpec` | RFC 9112 §6.2 |
| HTTP/1.1 without `Host` → 400 | Enforced | (always) | `RequestValidateSpec` | RFC 9110 §7.2 |
| GET/HEAD/DELETE/TRACE with body → 400 | Enforced | (always) | `RequestValidateSpec` | RFC 9110 §9 |
| Chunked trailer section fully consumed | Enforced | (always) | `ChunkedTrailerSpec` | RFC 9112 §7.1.2 |
| Forbidden trailer headers (CL, TE, Host, etc.) → parser rejects | Enforced — the rejection surfaces as a 400 (body-stream failure semantics); pipeline stays aligned | (always) | `ChunkedTrailerSpec` | RFC 9112 §7.1.3 |
| Unconsumed or failed chunked request body stream → response `Connection: close` | Enforced — untouched, partially consumed, or failed request streams close the connection and end keep-alive | (always) | `BodyStreamContractSpec` | RFC 9112 §7.1 |
| Parse errors return `400` + `Connection: close` (not silent TCP close) | Enforced | (always) | `ParseErrorResponseSpec` | — |
| Max header-block size 64 KiB; max line 8 KiB | Enforced | `HttpParser.MAX_HEADERS_SIZE` (64 KiB total header-line bytes including CRLF); `BufferedSocketReader` `maxLineLength` default (8192 bytes, CRLF counted) | `HttpParserSpec` (header-block and default line-cap boundaries); `BufferedSocketReaderSpec` (line-length boundary) | — |
| CRLF injection blocked on inbound header-value parse | Enforced | (always) | `CoreTypesSpec` | RFC 9110 §5.5 |
| CRLF injection blocked on outbound via `Headers.add` / `.parse` | Enforced | (always) | `CoreTypesSpec` | RFC 9110 §5.5 |
| `Headers.unsafeApply` / `unsafeAdd` inaccessible from user code | Enforced (`private[http]`) | — | Compile-time | — |
| Strict path validation — reject control chars (0x00–0x1F, 0x7F) | **Enforced (default)** — byte-faithful delivery unchanged; opt out with `withStrictPathValidation(false)` | `HttpServerConfig.strictPathValidation` (default `true`) | `StrictPathSpec` | RFC 9110 §4 |

**Byte-faithful path contract** (default). The server does NOT
percent-decode or normalize request paths; they reach handlers exactly
as parsed from the wire. Handlers that dereference the path for
file-system or DB lookups MUST normalize themselves (e.g.
`Path.of(p).normalize().startsWith(base)`). Strict-mode rejects the
clearly-invalid byte sequences (control chars, `\0`, `\r`) but still
does not decode.

---

## HTTP/1.1 timeouts

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Per-read header deadline (Slowloris) | Enforced (default 15s) | `readHeaderTimeout` | `SlowlorisAttackSpec`, `KeepAliveHeaderTimeoutSpec` | Slowloris class |
| Keep-alive idle gap deadline | Enforced (default 60s) | `idleTimeout` | `KeepAlivePipelineSpec`, `KeepAliveHeaderTimeoutSpec` | Resource-hold class |
| Connection-count ceiling | Enforced (default 1024) | `maxConnections` | `ConnectionFloodSpec` | Resource-exhaustion class |
| Graceful shutdown (handler-fiber drain) | Enforced | (automatic) | `ConcurrentShutdownSpec` | — |

---

## HTTP/2 specifics

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Preface validated byte-for-byte | Enforced | (automatic) | `H2ServerConnectionSpec` | RFC 9113 §3.4 |
| HPACK header-list size cap (default 64 KiB) | Enforced | `H2Settings.maxHeaderListSize` | `H2ContinuationFloodSpec` | RFC 9113 §6.5.2 |
| CONTINUATION flood bounded + GOAWAY | Enforced | `maxHeaderListSize` | `H2ContinuationFloodSpec` | CVE-2024-27316 |
| Cross-stream CONTINUATION rejected | Enforced | (automatic) | `H2ContinuationFloodSpec` | RFC 9113 §6.10 |
| Trailer HEADERS across CONTINUATION assembled and validated; interleaved or wrong-stream CONTINUATION and trailer pseudo-headers rejected | Enforced | `maxHeaderListSize` | `H2ServerConnectionSpec`, `H2ClientHostileSpec` | RFC 9113 §§6.10, 8.1 |
| Rapid-reset budget (100 RST/10s) + GOAWAY(ENHANCE_YOUR_CALM) | Enforced | `H2ServerConnection.Reset{Budget,WindowNanos}` | `H2RapidResetSpec` | CVE-2023-44487 |
| Reset streams removed from state map (not just marked Closed) | Enforced | (automatic) | `H2RapidResetSpec` | CVE-2023-44487 |
| Max concurrent streams default (128) | Enforced | `H2Settings.maxConcurrentStreams` | `H2StreamExhaustionSpec` | Stream-exhaustion class |
| SETTINGS flood budget (50/10s) | Enforced | `H2ServerConnection.Settings{Budget,WindowNanos}` | `H2SettingsFloodSpec` | CVE-2019-9515 |
| PING flood budget (20/10s) | Enforced | `H2ServerConnection.Ping{Budget,WindowNanos}` | `H2PingFloodSpec` | CVE-2019-9512 |
| Frame-size bounds enforced at read time | Enforced | (automatic, from peer settings) | `H2ServerConnectionSpec` | RFC 9113 §4.2 |
| Pseudo-header validation (required + uniqueness + position) | Enforced | (automatic) | `H2ServerConnectionSpec` | RFC 9113 §8.3 |
| Connection-specific request headers in H2 rejected | Enforced | (automatic) | `H2ServerConnectionSpec` | RFC 9113 §8.2.2 |
| Connection-specific response headers filtered before HPACK; only exact `te: trailers` preserved | Enforced (silent filter) | (automatic) | `H2ServerConnectionSpec`, `H2ResponseHeadersSpec` | RFC 9113 §8.2.2 |
| Server rejects client PUSH_PROMISE | Enforced | (automatic) | `H2ServerConnectionSpec` | RFC 9113 §8.4 |
| Client advertises ENABLE_PUSH=0; PUSH_PROMISE and peer-initiated HEADERS are connection errors | Enforced | (automatic) | `H2PhantomDataSpec` | RFC 9113 §§6.6, 8.4 |
| Content-Length vs DATA mismatch → RST_STREAM | Enforced | (automatic) | `H2ServerConnectionSpec` | RFC 9113 §8.1.1 |
| Request body cap enforced on DATA accumulation and declared Content-Length | Enforced — declared Content-Length above cap rejected before DATA buffering; a DATA frame crossing the cap gets RST_STREAM(ENHANCE_YOUR_CALM) without replenishing the receive window | `HttpServerConfig.maxRequestSize` (default 10 MB) | `H2BodyCapSpec` | Memory-exhaustion class |
| Per-IP request-rate bucket → 429 | Enforced when per-IP governance is enabled | `requestsPerSecondPerIp`, `burstSizePerIp` (default 10/20) | `H2RateLimitSpec` | — |

---

## Per-IP governance

**On by default in the `edge` preset** (`HttpServerConfig.edge`) and opt-in otherwise via
`HttpServerConfig.perIpGovernanceEnabled = true`. The default config keeps it off because a library
cannot know whether it sits directly on untrusted traffic; an edge-exposed deployment should use
`HttpServerConfig.edge` or enable it explicitly. When enabled:

| Defense | Status | Config | Defended by |
|---|---|---|---|
| Per-IP concurrent connection cap | Enforced | `maxConnectionsPerIp` (default 10) | `IpConnectionLimitSpec` |
| Per-IP accept-rate bucket | Enforced | `acceptRatePerIp`, `acceptBurstPerIp` (default 20/20) | `IpConnectionLimitSpec` |
| Per-IP request-rate bucket → 429 | Enforced on HTTP/1.1 and HTTP/2 | `requestsPerSecondPerIp`, `burstSizePerIp` (default 10/20) | `RateLimitSpec`, `H2RateLimitSpec` |
| Tracking-map hard cap, fail-closed | Enforced | `trackedIpCap` (default 100,000) | `PerIpGovernorSpec` |
| PROXY v2 preamble (Off / Optional / Required) | Configurable | `proxyProtocolMode` (default `Off`) | `ProxyProtocolSpec`, `ProxyProtocolIntegrationSpec` |
| `X-Forwarded-For` with trusted-proxies allowlist | Configurable | `trustedProxies: List[Cidr]` (default empty) | `XForwardedForSpec` |

429 responses include `Retry-After`, `X-RateLimit-Limit`,
`X-RateLimit-Remaining`, `X-RateLimit-Reset`. 429 does NOT close the
TCP connection for bodyless or in-memory request bodies — keep-alive is
preserved across rate-limited requests. A chunked request body stream
left unconsumed by the rate-limit rejection forces `Connection: close`
under the request-stream rule.

PROXY-protocol + XFF resolution rules:
- PROXY v2 preamble is parsed on the raw socket before the TLS handshake
  for both plain and TLS connections (a PROXY-emitting LB sends the
  preamble first, so no LB-side TLS termination is required). With
  Optional mode and a non-PROXY TLS peer, the peeked ClientHello bytes are
  replayed into the TLS stream untouched.
- XFF is trusted only when the TCP peer falls inside a configured
  trusted-proxies CIDR; the leftmost **untrusted** value in the chain
  is the subject. Malformed / all-trusted chains fall back to TCP peer.

---

## WebSocket

| Defense | Status | Config | Defended by | RFC / CVE |
|---|---|---|---|---|
| Handshake byte-level validation (method, version, Host, key, Sec-WebSocket-Version: 13) | Enforced | (automatic) | `WebSocketHandshakeSpec` | RFC 6455 §4 |
| Inbound frame masking required | Enforced | (automatic) | `WebSocketFrameParserSpec`, Autobahn 247/247 | RFC 6455 §5.3 |
| RSV-bit rejection (no extensions negotiated) | Enforced | (automatic) | `WebSocketFrameParserSpec`, Autobahn | RFC 6455 §5.2 |
| Control-frame max payload (125 bytes) + FIN required | Enforced | (automatic) | `WebSocketFrameParserSpec`, Autobahn | RFC 6455 §5.5 |
| UTF-8 validation on reassembled text + close reason | Enforced | (automatic) | `WebSocketFrameParserSpec`, Autobahn | RFC 6455 §5.6, §7.1.6 |
| Close-code validation on receive | Enforced | (automatic) | `WebSocketFrameParserSpec`, Autobahn | RFC 6455 §7.4 |
| Max message size cap | Enforced | `WebSocketServerConfig.maxMessageSize` (default 10 MiB) | `WebSocketFrameParserSpec` | — |
| Origin-header allowlist | **Opt-in** | `WebSocketServerConfig.allowedOrigins: Option[List[String]]` (default `None`) | `WebSocketOriginSpec` | RFC 6455 §10.2 |
| Per-message-deflate (RFC 7692) | **Not implemented** — RSV rejects deflate | — | `WebSocketFrameParserSpec` | — (no decompression-bomb possible) |
| Proactive Ping on inbound silence | Enforced (default 30s) | `WebSocketServerConfig.pingInterval: Option[Duration]` | `WebSocketPongTimeoutSpec` | RFC 6455 §5.5.2 |
| Pong-timeout server-initiated close | Enforced (default 10s) | `WebSocketServerConfig.pongTimeout: Option[Duration]` | `WebSocketPongTimeoutSpec` | — (NAT/proxy idle-drop defense) |
| Per-connection frame write-lock | Enforced | (automatic when watchdog forked) | `WebSocketPongTimeoutSpec` | — (serializes writer + watchdog) |
| Autobahn conformance | 247/247 on cat. 1–7 + 10 | — | `autobahn/AUTOBAHN_RESULTS.md` | — |

---

## Client-side

| Defense | Status | Config | Defended by |
|---|---|---|---|
| Bounded direct-buffer pool (cap: `maxConnections` × 4 KB) | Enforced | `HttpClientConfig.maxConnections` | `ConnectionPoolSpec` (buffer reuse); `ConnectionPool` sizes the pool from `maxConnections` |
| Per-host connection semaphore + global semaphore (FIFO fair) | Enforced | `maxConnections`, `maxConnectionsPerHost` | `HttpClientPoolingSpec` (per-host and global limits), `RefContentionStressSpec` (contention stress) |
| TLS hostname verification on by default | Enforced | `TlsConfig.verifyHostname` | `TlsHostnameMismatchSpec` (matching `localhost` cert succeeds; wrong-host cert fails handshake before the handler runs); `SSLSocketChannel.scala` |
| Bounded response bodies, raw and decompressed (64 MiB each by default); HTTP/1.1 fixed and chunked and HTTP/2 scoped streaming declared cap checks before allocation/use, cumulative streaming caps, truncation/protocol/trailer failures, headers/per-pull/send-fiber timeouts, and failed, early-return, or unconsumed stream cleanup and reuse rules | Enforced | `HttpClientConfig.maxResponseBytes`, `maxDecompressedBytes`, `requestTimeout` | `CompressionSpec`, `ResponseSizeLimitSpec`, `ResponseReaderSpec`, `HttpClientStreamingSpec`, `H2IntegrationSpec`, `H2ResponseValidationSpec` |
| Credentials stripped on cross-origin redirects (`Authorization`, `Proxy-Authorization`, explicit `Cookie`) | Enforced | (automatic) | `HttpClientSpec`, `HttpClientRedirectSpec` redirect tests |
| Redirected requests regenerate Host from the new target URI | Enforced | (automatic) | `HttpClientSpec`, `HttpClientRedirectSpec` redirect tests |

The redirect policy follows RFC 9110 Section 11.5: a protection space cannot
extend outside the scope of its server, so credentials are dropped when a
redirect resolves to a different origin (scheme, host, or port, with default
ports normalized per RFC 6454). Same-origin redirects keep them. QUERY content
is replayed on 301/302/307/308 per RFC 10008 Section 2.5 — query content
follows redirects exactly like POST bodies; treat query content that must not
leave an origin accordingly.

---

## 2026 advisory cross-check

Cross-check against the nginx 2026 advisory list (the classes most likely to
surface in general-purpose HTTP servers). Non-applicable entries are classes
that cannot arise in this codebase: it has no HTTP/3 implementation as of
1.0.0, no
mp4/SSI/slice/charset/rewrite/resolver modules, and all parsing runs on a
memory-safe runtime with explicit bounds (no C-style buffers).

| Advisory class | Verdict | Notes |
|---|---|---|
| CVE-2026-42055 — nginx upstream HTTP/2 proxying heap overflow | Mitigated | Heap overflow in nginx's upstream HTTP/2 proxying path (`proxy_http_version 2` with `proxy_set_body`). eru-http has no upstream proxy module; the PROXY v2 parser bounds the declared payload at 1 KB and reads exactly (`ProxyProtocolIntegrationSpec`). |
| CVE-2026-42926 — HTTP/2 request injection | Mitigated | Regular H2 headers are added through `Headers.add`, which routes values through `HeaderValue.parse` (CR/LF rejected); `:scheme` is restricted to http/https; control characters in `:path`/`:authority` are rejected by the HTTP/2 conversion check before URI construction (`NativeHttpServer.convertH2RequestToRequest`, RFC 9113 §8.3.1). `:path` rejection is pinned by `H2ValidationSpec`. |
| CVE-2026-28753 — auth header injection | Mitigated | All auth/CORS middleware writes headers through validated setters; CR/LF-bearing CORS origins fail response construction (`MiddlewareSpec`). |
| CVE-2026-83376 — JSSE | Fixed by the runtime floor 25.0.5.1 | October 2026 Oracle CPU, CVSS 3.7. Every pinned job sets `java-version: '25.0.5'`; `setup-java` resolves the 25.0.5.1+2 build. |
| CVE-2026-83374 — `java.security` | Fixed by the runtime floor 25.0.5.1 | October 2026 Oracle CPU, CVSS 5.9. Every pinned job sets `java-version: '25.0.5'`; `setup-java` resolves the 25.0.5.1+2 build. |
| CVE-2026-114938 — Java4Shell | Fixed by the runtime floor 25.0.5.1 | Affects JDK 25 up to 25.0.5.0.3; fixed in 25.0.5.1. The security floor is 25.0.5.1; `ghoulaCheckVersions` (run by `sbt check` and the release publish job, not by the published artifact) rejects an older build JVM. |
| CVE-2025-23419 — TLS session reuse | Not applicable | One SSLContext per listener (single identity, no second vhost to confuse); the client keys pooled connections by scheme, host, and port and JSSE only resumes sessions for the same peer. `verifyHostname=false` is opt-in, testing-only. |
| CVE-2026-42530 / HTTP/3 CVEs | Not applicable | No HTTP/3 implementation as of 1.0.0; a QUIC transport is planned for after the first stable release (see MANIFESTO.md). |
| CVE-2026-60005, CVE-2026-56434, CVE-2026-9256, CVE-2026-42945, mp4/charset/resolver classes | Not applicable | No such modules; JVM memory safety. |
| CVE-2013-4547 / §7.3 class — absolute-form request targets | Handled per spec | Accepted and normalized per RFC 9112 §3.2.2: the received Host is ignored and replaced with the request-target's authority; a missing Host still answers 400. Pinned by `RequestValidateSpec` and `HttpParserSpec`. |

---

## Documented gaps

- Server-side HTTP/2 response streaming (`Body.Stream`, including `Response.sse` and
  `Response.withSSE`) remains rejected with `500 Internal Server Error` and no stream DATA; HTTP/1.1
  server streaming responses are unchanged. Client-side HTTP/2 scoped response streaming is
  supported through `HttpClient.withStreamingResponse` with pull-driven flow control, cumulative
  `maxResponseBytes` caps, HTTP/2 headers/per-pull/send-fiber timeouts, decompression, trailer
  validation, and connection reuse or removal cleanup (`HttpClientStreamingSpec`, `H2IntegrationSpec`,
  `H2ResponseValidationSpec`).
- Revocation checking is off by default (JSSE default, `com.sun.net.ssl.checkRevocation` unset).
- The default `HttpServerConfig` listener is plaintext on `0.0.0.0:8080`.
- A trusted response interceptor can install a `Body.Stream`; `execute` collects the stream under
  `maxResponseBytes`, and the decompression output cap is not re-applied to an installed stream.
- The cookie jar rejects a `Domain` attribute that does not match the request host, single-label
  suffixes, and a short deny-list of common two-level suffixes. It does not bundle the full Public
  Suffix List, so an unlisted multi-label suffix can still be set.

---

## Assumption lifetime

As surveyed 2026-11-30.

| Primitive | Where it is used | Swap path | Time to swap |
|---|---|---|---|
| X25519 + ML-KEM-768 | TLS 1.3 key exchange; default on JDK 25.0.5+ | `TlsConfig.namedGroups` or the JDK floor | minutes |
| ECDSA P-256 | ACME account key, JWS ES256, CSR | `AcmeClient.generateKeyPair` | one release |
| ECDSA or RSA chains | certificate authentication | certificate authority support; operator action | months, external |
| AES-256-GCM, ChaCha20-Poly1305 | TLS record layer | `TlsConfig.cipherSuites` or `jdk.tls.disabledAlgorithms` | minutes |
| SHA-256/384, HMAC, HKDF | TLS 1.3 key schedule, HPACK, cookies | JVM security properties | one JDK update |

The watch list, each entry naming the action it forces:

- A published factoring result for RSA-2048, or an ECDLP result for secp256r1 or X25519: change
  `TlsConfig.namedGroups`, the certificate chain, or the JDK floor.
- A break of ML-KEM-768 or ML-DSA-65 below NIST level 1: move to the next NIST parameter set in
  the JDK floor.
- Public CA issuance of ML-DSA certificates: add the hybrid certificate path and reissue chains.
- A SunJSSE advisory touching the hybrid path: advance the runtime patch pin.
- A change to the default named groups in 25.0.x: re-run the capability probe and re-survey this
  table.
- A Lean-verified claim against a deployed primitive: re-derive that primitive's swap path.
- Any publication that reorders factoring or ECDLP difficulty: re-survey this table.

---

## Runtime patch policy

Pinned jobs use an exact three-part version and advance only after the weekly `jdk-latest` canary
is green on that version. Advisories naming SunJSSE or `java.security` skip the soak once the
canary is green. The security floor is 25.0.5.1 for CVE-2026-114938. The build gate is the
`sbt-ghoula` plugin's `ghoulaCheckVersions` task, using its default `ghoulaJdkFloor = 25.0.5.1`
(the repository does not override it); it runs in `sbt check` and as `sbt ghoulaCheckVersions` in
the release publish job, and rejects a build JVM below the floor. The published artifact performs
no runtime version check, and its `-release:25` bytecode target fixes the class file version to
Java 25 (so it loads on JDK 25.0.0+) without setting the minimum patch release. The CI,
conformance, and release jobs pin `java-version: '25.0.5'`, and the `jdk-latest` canary sets
`java-version: '25'`; `setup-java` resolves the 25.0.5.1+2 build from the pinned input.

---

## Design decisions

The security surface closed before 1.0.0: body-stream framing failures now
answer 400 instead of silently truncating, the PROXY v2 preamble is parsed
on the raw socket before the TLS handshake, header-read deadlines answer
408 on plain and TLS paths, `Middleware.bodyLimit` bounds uploads per
content type, and WebSocket `closeTimeout` is enforced. What follows are
the remaining deliberate design decisions.

1. **Byte-faithful URI path contract** — see "HTTP/1.1 framing" above.
   Strict mode (default as of 1.0.0) rejects control characters; it does
   NOT decode or normalize. Handlers that do filesystem / DB lookups MUST
   normalize themselves.

2. **Per-IP governance is off in the default config, on in `edge`.** The
   default config cannot know whether it faces untrusted traffic directly.
   Edge-exposed deployments should use `HttpServerConfig.edge` or enable
   governance explicitly; behind a trusted LB it stays optional. Dropped
   connections at the connection cap get a TCP close with no HTTP
   response — that is deliberate DoS economics for accept floods, while
   request-rate overruns do answer 429 with `Retry-After`.

3. **Per-read header deadlines, not a total-header deadline.** The header
   phase is bounded per read operation (nginx `client_header_timeout`
   semantics): a client whose inter-read gap exceeds `readHeaderTimeout`
   is cut with a 408, and each deadline fires at socket level so the
   channel stays open for that 408. A client that keeps sending header
   bytes faster than the deadline is making legitimate progress.

---

## Running the hostile suite

```sh
HOSTILE=true sbt testAll
```

Gated behind `HOSTILE=true` so it doesn't slow the default dev loop. `testAll` forces the run; a plain `test` skips suites whose cached results are fresh. All hostile specs call `requireHostileMode()` and are skipped under normal `testAll`; see `HOSTILE_TESTING.md`.
All scenarios are expected to pass on HEAD; any failure is either a
regression or a tightened invariant that requires spec updates.

See `HOSTILE_TESTING.md` for the test-writing conventions.

---

## Reporting a vulnerability

Open a security advisory on the repo rather than a public issue.
