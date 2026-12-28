# eru-http

> **Archived.** Development moved to
> [`ardaproject/arda-scala`](https://github.com/ardaproject/arda-scala).
> Published artifacts are now under `org.ardaproject` at version `1.1.0-alpha.2`
> (`eru-http-core_3`, `eru-http-client_3`, `eru-http-server_3`, `eru-http-acme_3`); the old `net.ghoula` releases
> remain on Maven Central as historical versions.

eru-http is a standards-compliant HTTP client and server for Scala 3, built on the [Eru effect system](https://github.com/hakimjonas/eru). Requests, responses, headers, URIs, and bodies are validated types; every I/O operation is a value of type `Eru[E, A]` with a typed error channel. The client and server run on Java virtual threads over blocking NIO, one fiber per connection.

Read the [Manifesto](MANIFESTO.md) for the design principles.

## Installation

The modules are published to Maven Central:

```scala
libraryDependencies ++= Seq(
  "net.ghoula" %% "eru-http-core" % "1.0.0-alpha.9",
  "net.ghoula" %% "eru-http-client" % "1.0.0-alpha.9",
  "net.ghoula" %% "eru-http-server" % "1.0.0-alpha.9"
)
```

## Requirements

The published artifact loads on JDK 25.0.0 or later (load floor; no runtime version check). Hybrid
key exchange (X25519MLKEM768) and the October 2026 CPU fixes require JDK 25.0.5.1 or later (security
floor); `TlsCapabilities.hybridKeyExchange` reports the runtime capability programmatically.

eru-http builds against Scala 3.9.0.

## Quick start

The following program starts a server on an ephemeral port, sends it a request with the client, and prints the response. This sample is compiled and executed by mdoc against the published API, so it reflects the current signatures.

```scala
import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.server.*
import net.ghoula.eru.prelude.*

given runtime: EruRuntime = EruRuntime.create()

val handler: RequestHandler = req =>
  Eru.succeed(
    Response(
      status = StatusCode.Ok,
      headers = Headers.empty,
      body = Body.text(s"hello from ${req.uri.path}")
    )
  )

val program: Eru[HttpError, Unit] =
  HttpServer.scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
    for {
      address <- server.start
      uri <- Uri.parse(s"http://${address.host}:${address.port}/greeting").mapError(HttpError.InvalidUri.apply)
      response <- HttpClient.scoped { client => client.send(Request.get(uri)) }
    } yield println(s"${response.status.value} ${response.body.asString(Charset.UTF8)}")
  }

program.unsafeRunSync()
```

## Design

The core module contains the validated HTTP model. `Method`, `StatusCode`, `HeaderName`, `HeaderValue`, `Uri`, and `Port` are opaque types with constructors that reject invalid values; there is no unvalidated way to build them outside the `private[http]` boundary. `Request` and `Response` validate method/body combinations and forbidden header combinations before transmission.

The client and server are thin layers over the model. The server accepts connections on virtual threads, frames HTTP/1.1 and HTTP/2 (over TLS with ALPN), and hands each request to a `RequestHandler`. Middleware transforms handlers: `Middleware.compression`, `cors`, `auth`, `bearerAuth`, `requestId`, `errorHandlerDefault`, and conditional application via `when`, `forPath`, and `forMethod`. The client pools connections per scheme, host, and port, reuses TLS sessions and HTTP/2 connections across requests, and applies request and response interceptors.

Streaming bodies are `ChunkStream` values with backpressure, shared by client and server. WebSocket support (RFC 6455) covers both sides, including the server-side ping/pong watchdog.

## Security

AI-assisted vulnerability discovery can shorten the time between a defect and its exploitation, and AI-assisted code generation can increase the volume of code that needs review. The release process assumes both. The project does not claim immunity; it aims to make failures bounded and detectable.

- Build runtime gate JDK 25.0.5.1: `sbt check` and the release publish job run `ghoulaCheckVersions`, which rejects an older build JVM; the published artifact does not check the runtime version, and its `-release:25` bytecode loads on JDK 25.0.0+. The `jdk-latest` canary runs weekly in the conformance workflow.
- Validated opaque types with no public unvalidated constructor; errors are typed through Eru.
- The hostile suite runs in CI on every pull request and in the tag release test job; h2spec and Autobahn run in the conformance workflow.
- Response and decompression sizes are bounded; TLS supports a named-group allowlist and enables hybrid X25519MLKEM768 on the supported runtime.
- GitHub Actions are pinned by commit SHA, the h2spec binary is verified against a SHA-256 checksum, the Autobahn test image is pinned by digest, and the HPACK test vectors are pinned to a commit; the direct runtime dependencies are Eru core and runtime, Caffeine, and brotli4j.
- ACME key files are written 0600 in 0700 directories where POSIX attributes are available; renewal follows ARI when the CA advertises it.

The full inventory, assumptions, patch policy, and disclosure process are in [SECURITY.md](SECURITY.md).

## Documentation

- [Quick Start](QUICKSTART.md)
- [API reference](API.md)
- [Manifesto](MANIFESTO.md)
- [Security](SECURITY.md)
- [Hostile test suite](HOSTILE_TESTING.md)
- [Contributing](CONTRIBUTING.md)

## Status

eru-http is at version 1.0.0-alpha.9. The API may change before 1.0.0.

## Contributing

eru-http is designed and developed by Hakim Jonas Ghoula and licensed under the GNU Lesser General Public License v3.0 or later. See [CONTRIBUTING.md](CONTRIBUTING.md) for the development workflow and build commands.
