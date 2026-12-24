# Contributing

eru-http is developed by Hakim Jonas Ghoula and licensed under the GNU Lesser General Public License v3.0 or later.

## Build

The build uses sbt 2.1.4, Scala @SCALA_VERSION@, and JDK 25.

- `sbt check` — scalafix and scalafmt checks
- `./scripts/check-docs-consistency.sh` — check docs against the hostile test inventory, security citations, toolchain pins, relative links, and generated root copies
- `./scripts/test-check-docs-consistency.sh` — run the checker's fixture self-test
- `sbt fmt` — apply formatting
- `sbt testAll` — run every test suite (sbt 2 caches test runs; `testAll` forces them)
- `sbt docs` — compile and run the documentation samples in `docs-src/` with mdoc, then copy the generated files to the repository root

## Documentation

`sbt docs` compiles the samples in `docs-src/` and copies the generated files to the repository
root. The version in the generated dependency snippets comes from git tags; a shallow clone has no
tags, so `sbt docs` writes `0.0.0` into those files. Use a full clone when regenerating docs.
Regenerating also rewrites the REPL identity hashes and the ephemeral port in `README.md` and
`QUICKSTART.md`; those hunks are noise. `sbt docsWatch` serves the preview without copying to the
root, so run `sbt docs` before committing.

## Workflow

1. Branch from `main`.
2. Write the change with tests. Public API additions need a caller and a test.
3. Run `sbt check testAll docs` before pushing.
4. CI runs the same checks on every push and pull request.

## Hostile test suite

The hostile specs send deliberately malformed traffic at the server. They are opt-in:

```
HOSTILE=true sbt testAll
```

See [HOSTILE_TESTING.md](HOSTILE_TESTING.md) for what the suite covers.

## Security review cadence

A weekly pass covers six checks:

1. Canary status — the `jdk-latest` job in the Conformance run list.
2. Oracle Java SE advisories published in the window.
3. Dependabot alerts and OSV for the four dependencies.
4. OpenJDK and SunJSSE advisories published in the window.
5. Scheduled conformance runs.
6. The assumption table in `SECURITY.md` — any published result that breaks a row.

Record the pass in an issue from the security review template and link the charter when a check
raises work. A monthly deeper pass revisits the full assumption table and the hostile coverage
against it.

Review out of cycle when:

- an Oracle Critical Patch Update date falls;
- a SunJSSE advisory is published;
- a published result breaks a row in the assumption table;
- a scheduled conformance run is red.

## Repository layout

- `eru-http-core` — the validated HTTP model, parser, writer, codecs
- `eru-http-client` — the client and connection pool
- `eru-http-server` — the server and middleware
- `examples` — compliance test servers (h2spec, Autobahn) and integration tests
- `docs-src` — the mdoc sources for the root documentation

## Releasing

Releases are published from tags. Pushing a `v*` tag runs the release workflow: `sbt check`, the full test suite, and `publishSigned` + `sonaRelease` to Maven Central. Version numbers follow early-semver. Before tagging a release, update the default `userAgent` in `eru-http-client/src/main/scala/net/ghoula/eru/http/client/HttpClientConfig.scala` and the assertion in `HttpClientConfigSpec` to `eru-http/<version>` so the default header matches the released artifact; the build does not generate a runtime version constant.
