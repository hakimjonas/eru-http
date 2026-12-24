#!/usr/bin/env bash
# Fixture self-test for scripts/check-docs-consistency.sh.
#
# Builds a minimal clean repository fixture, asserts the checker passes, then
# applies one targeted mutation per invariant class and asserts the checker
# fails with the expected diagnostic. No network access; all temp trees are
# removed on exit.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECKER="$SCRIPT_DIR/check-docs-consistency.sh"
TMP="$(mktemp -d "${TMPDIR:-/tmp}/eru-docs-selftest.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT
BASE="$TMP/fixture-clean"

make_fixture() {
  local d="$1"
  mkdir -p "$d"

  mkdir -p "$d/project" "$d/.github/workflows" "$d/docs-src"
  mkdir -p "$d/eru-http-core/jvm/src/main/scala/net/ghoula/eru/http"
  mkdir -p "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/hostile"
  mkdir -p "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/h2"
  mkdir -p "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http"
  mkdir -p "$d/eru-http-server/src/test/scala/net/ghoula/eru/http/server/hostile"
  mkdir -p "$d/eru-http-client/src/test/scala/net/ghoula/eru/http/client/hostile"
  mkdir -p "$d/autobahn" "$d/scripts"

  cat > "$d/build.sbt" <<'EOF'
ThisBuild / scalaVersion := "3.9.0"
ThisBuild / ghoulaSbtVersion := "2.1.4"
val eruVersion = "1.0.0-alpha.8"
libraryDependencies ++= Seq(
  "net.ghoula" % "eru-core_3" % eruVersion,
  "net.ghoula" % "eru-runtime_3" % eruVersion,
  brotli4j
)
libraryDependencies += caffeine
val rootFiles = Seq(
  "README.md",
  "QUICKSTART.md",
  "MANIFESTO.md",
  "API.md",
  "CONTRIBUTING.md",
  "SECURITY.md",
  "HOSTILE_TESTING.md",
  "CHANGELOG.md"
)
EOF

  cat > "$d/project/build.properties" <<'EOF'
sbt.version=2.1.4
EOF

  cat > "$d/project/Dependencies.scala" <<'EOF'
object Dependencies {
  val munitVersion = "1.3.7"
  val brotli4jVersion = "1.24.0"
  val caffeineVersion = "3.3.1"
  val munit = "org.scalameta" %% "munit" % munitVersion
  val brotli4j = "com.aayushatharva.brotli4j" % "brotli4j" % brotli4jVersion
  val caffeine = "com.github.ben-manes.caffeine" % "caffeine" % caffeineVersion
}
EOF

  cat > "$d/.github/workflows/ci.yml" <<'EOF'
name: CI
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@abc
      - uses: hakimjonas/.github/.github/actions/scala-setup@abc
        with:
          java-version: '25.0.5'
          sbt-runner-version: '2.1.4'
      - name: Check documentation drift
        run: git diff --exit-code -- SECURITY.md CHANGELOG.md MANIFESTO.md HOSTILE_TESTING.md
EOF

  cat > "$d/.github/workflows/conformance.yml" <<'EOF'
name: Conformance
jobs:
  h2spec:
    steps:
      - uses: actions/setup-java@abc
        with:
          java-version: '25.0.5'
      - uses: sbt/setup-sbt@abc
        with:
          sbt-runner-version: '2.1.4'
  jdk-latest:
    steps:
      - uses: actions/setup-java@abc
        with:
          java-version: '25'
      - uses: sbt/setup-sbt@abc
        with:
          sbt-runner-version: '2.1.4'
EOF

  cat > "$d/.github/workflows/release.yml" <<'EOF'
name: Release
jobs:
  test:
    steps:
      - uses: actions/setup-java@abc
        with:
          java-version: '25.0.5'
      - uses: sbt/setup-sbt@abc
        with:
          sbt-runner-version: '2.1.4'
EOF

  cat > "$d/eru-http-core/jvm/src/main/scala/net/ghoula/eru/http/SSLSocketChannel.scala" <<'EOF'
object SSLSocketChannel
EOF

  cat > "$d/autobahn/AUTOBAHN_RESULTS.md" <<'EOF'
# Autobahn results
EOF

  cat > "$d/scripts/run-hpack-vectors.sh" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF
  chmod +x "$d/scripts/run-hpack-vectors.sh"

  cat > "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/hostile/HostileTestBase.scala" <<'EOF'
trait HostileTestBase
EOF

  cat > "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/hostile/CoreFloodSpec.scala" <<'EOF'
class CoreFloodSpec extends HostileTestBase {
  test("flood") { requireHostileMode() }
}
EOF

  cat > "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/h2/H2ClientHostileSpec.scala" <<'EOF'
class H2ClientHostileSpec extends HostileTestBase {
  test("client") { requireHostileMode() }
}
EOF

  cat > "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/h2/H2ParserHardeningSpec.scala" <<'EOF'
class H2ParserHardeningSpec extends HostileTestBase {
  test("parser") { requireHostileMode() }
}
EOF

  cat > "$d/eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/CoreTypesSpec.scala" <<'EOF'
class CoreTypesSpec {
  test("types") { assert(true) }
}
EOF

  cat > "$d/eru-http-server/src/test/scala/net/ghoula/eru/http/server/hostile/ServerAttackSpec.scala" <<'EOF'
class ServerAttackSpec extends HostileTestBase {
  test("attack") { requireHostileMode() }
}
EOF

  cat > "$d/eru-http-client/src/test/scala/net/ghoula/eru/http/client/hostile/ClientAttackSpec.scala" <<'EOF'
class ClientAttackSpec extends HostileTestBase {
  test("attack") { requireHostileMode() }
}
EOF

  cat > "$d/docs-src/HOSTILE_TESTING.md" <<'EOF'
# Hostile testing guide

The test tree contains 5 hostile-gated specs (3 core, 1 server, 1 client);
support files are not gated specs.

## Layout

```
eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/hostile/
  HostileTestBase.scala — support
  CoreFloodSpec.scala — core attack
eru-http-core/jvm/src/test/scala/net/ghoula/eru/http/h2/
  H2ClientHostileSpec.scala — hostile client path
  H2ParserHardeningSpec.scala — hostile parser path
eru-http-server/src/test/scala/net/ghoula/eru/http/server/hostile/
  ServerAttackSpec.scala — hostile server attack
eru-http-client/src/test/scala/net/ghoula/eru/http/client/hostile/
  ClientAttackSpec.scala — hostile client attack
```

## Hostile coverage

### Core hostile specs

| Spec | Notes |
|------|-------|
| CoreFloodSpec | core flood |
| H2ClientHostileSpec | client path |
| H2ParserHardeningSpec | parser path |

### Server hostile specs

| Spec | Notes |
|------|-------|
| ServerAttackSpec | server attack |

### Client hostile specs

| Spec | Notes |
|------|-------|
| ClientAttackSpec | client attack |

## Related contract and security specs

| Spec | Module / package | Gate | Notes |
|------|------------------|------|-------|
| CoreTypesSpec | core `net.ghoula.eru.http` | Always-run | core types |
| CoreFloodSpec | core `hostile` | Hostile-gated | core flood |
EOF

  cat > "$d/docs-src/SECURITY.md" <<'EOF'
# Security posture

See [HOSTILE_TESTING.md](HOSTILE_TESTING.md).

Client TLS path (`SSLSocketChannel.scala`); Autobahn results
(`autobahn/AUTOBAHN_RESULTS.md`); vector runner `scripts/run-hpack-vectors.sh`.

`CoreFloodSpec`, `H2ClientHostileSpec`, `H2ParserHardeningSpec`,
`ServerAttackSpec`, and `ClientAttackSpec` cover the hostile surface.

Pinned jobs set `java-version: '25.0.5'`, and `jdk-latest` sets
`java-version: '25'`.

The security floor is 25.0.5.1. `ghoulaJdkFloor = 25.0.5.1`. The published
artifact loads on JDK 25.0.0+.
EOF

  cat > "$d/docs-src/README.md" <<'EOF'
# eru-http

eru-http builds against Scala @SCALA_VERSION@.

The artifact loads on JDK 25.0.0 or later. Hybrid key exchange and the CPU
fixes require JDK 25.0.5.1 or later.

- Build runtime gate JDK 25.0.5.1: `sbt check` runs the version gate; the
  direct runtime dependencies are Eru core and runtime, Caffeine, and brotli4j.

Caffeine integrates with JDK 25.0.5.1 deployments.
Deployments on JDK 25.0.5.1 Caffeine runtimes are supported.

See [SECURITY.md](SECURITY.md).
EOF

  cat > "$d/docs-src/CONTRIBUTING.md" <<'EOF'
# Contributing

The build uses sbt 2.1.4, Scala @SCALA_VERSION@, and JDK 25.

- `sbt check` — style checks
EOF

  cat > "$d/docs-src/API.md" <<'EOF'
# API reference
EOF

  cat > "$d/docs-src/QUICKSTART.md" <<'EOF'
# Quick start

See [README.md](README.md).
EOF

  cat > "$d/docs-src/MANIFESTO.md" <<'EOF'
# Manifesto
EOF

  cat > "$d/docs-src/CHANGELOG.md" <<'EOF'
# Changelog

## [Unreleased]
EOF

  cp "$d/docs-src/SECURITY.md" "$d/SECURITY.md"
  cp "$d/docs-src/HOSTILE_TESTING.md" "$d/HOSTILE_TESTING.md"
  cp "$d/docs-src/MANIFESTO.md" "$d/MANIFESTO.md"
  cp "$d/docs-src/CHANGELOG.md" "$d/CHANGELOG.md"
  cp "$d/docs-src/API.md" "$d/API.md"
  cp "$d/docs-src/QUICKSTART.md" "$d/QUICKSTART.md"
  sed 's/@SCALA_VERSION@/3.9.0/g' "$d/docs-src/README.md" > "$d/README.md"
  sed 's/@SCALA_VERSION@/3.9.0/g' "$d/docs-src/CONTRIBUTING.md" > "$d/CONTRIBUTING.md"
}

# --- positive fixture -------------------------------------------------
make_fixture "$BASE"
if out="$("$CHECKER" --root "$BASE" 2>&1)"; then
  positive_rc=0
else
  positive_rc=$?
fi
if [ "$positive_rc" -ne 0 ]; then
  echo "FAIL self-test positive fixture exited $positive_rc" >&2
  printf '%s\n' "$out" >&2
  exit 1
fi
if printf '%s\n' "$out" | grep -q '^FAIL '; then
  echo "FAIL self-test positive fixture reported FAIL lines" >&2
  printf '%s\n' "$out" >&2
  exit 1
fi
pass_count="$(printf '%s\n' "$out" | grep -c '^PASS ' || true)"
if [ "$pass_count" -ne 5 ]; then
  echo "FAIL self-test positive fixture printed $pass_count PASS lines, expected 5" >&2
  printf '%s\n' "$out" >&2
  exit 1
fi
echo "ok positive fixture (5 PASS invariants)"

# --- negative mutations -----------------------------------------------
mut_bogus_hostile() {
  local d="$1"
  sed -i '/| H2ParserHardeningSpec |/a | GhostHostileSpec | bogus |' "$d/docs-src/HOSTILE_TESTING.md"
  sed -i '/| H2ParserHardeningSpec |/a | GhostHostileSpec | bogus |' "$d/HOSTILE_TESTING.md"
}

mut_unlisted_hostile() {
  local d="$1"
  cat > "$d/eru-http-server/src/test/scala/net/ghoula/eru/http/server/hostile/UnlistedAttackSpec.scala" <<'EOF'
class UnlistedAttackSpec extends HostileTestBase {
  test("unlisted") { requireHostileMode() }
}
EOF
}

mut_ungated_hostile() {
  local d="$1"
  cat > "$d/eru-http-client/src/test/scala/net/ghoula/eru/http/client/hostile/UngatedSpec.scala" <<'EOF'
class UngatedSpec {
  test("no gate") { assert(true) }
}
EOF
}

mut_security_spec() {
  local d="$1"
  printf '\n`GhostSecuritySpec`\n' >> "$d/docs-src/SECURITY.md"
  printf '\n`GhostSecuritySpec`\n' >> "$d/SECURITY.md"
}

mut_wrong_sbt_doc() {
  local d="$1"
  sed -i 's/build uses sbt 2\.1\.4/build uses sbt 9.9.9/' "$d/docs-src/CONTRIBUTING.md"
}

mut_wrong_sbt_runner() {
  local d="$1"
  sed -i "0,/sbt-runner-version: '2.1.4'/s//sbt-runner-version: '9.9.9'/" "$d/.github/workflows/conformance.yml"
}

mut_wrong_scala() {
  local d="$1"
  sed -i 's/scalaVersion := "3\.9\.0"/scalaVersion := "3.10.0"/' "$d/build.sbt"
}

mut_wrong_jdk() {
  local d="$1"
  sed -i "s/java-version: '25\.0\.5'/java-version: '25.0.4'/" "$d/.github/workflows/conformance.yml"
}

mut_dep_version() {
  local d="$1"
  printf '\n- brotli4j 9.9.9 is pinned.\n' >> "$d/docs-src/README.md"
}

mut_dep_version_reverse() {
  local d="$1"
  printf '\n- 9.9.9 brotli4j is pinned.\n' >> "$d/docs-src/README.md"
}

mut_broken_link() {
  local d="$1"
  printf '\n[Missing](MISSING_DOC.md)\n' >> "$d/docs-src/QUICKSTART.md"
}

mut_broken_path() {
  local d="$1"
  printf '\n`scripts/no-such-script.sh`\n' >> "$d/docs-src/CONTRIBUTING.md"
}

mut_root_copy() {
  local d="$1"
  printf '\nstale root copy\n' >> "$d/SECURITY.md"
}

mut_drift_list() {
  local d="$1"
  sed -i 's/git diff --exit-code -- SECURITY\.md CHANGELOG\.md MANIFESTO\.md HOSTILE_TESTING\.md/git diff --exit-code -- SECURITY.md MANIFESTO.md HOSTILE_TESTING.md/' "$d/.github/workflows/ci.yml"
}

run_negative() {
  local name="$1" mutator="$2" expected="$3"
  local dir="$TMP/case-$name"
  cp -a "$BASE" "$dir"
  "$mutator" "$dir"
  local out rc
  if out="$("$CHECKER" --root "$dir" 2>&1)"; then
    rc=0
  else
    rc=$?
  fi
  if [ "$rc" -eq 0 ]; then
    echo "FAIL self-test $name: expected non-zero exit, got 0" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi
  if ! printf '%s\n' "$out" | grep -q '^FAIL '; then
    echo "FAIL self-test $name: no FAIL line in output" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi
  if ! printf '%s\n' "$out" | grep -qF -- "$expected"; then
    echo "FAIL self-test $name: expected diagnostic containing '$expected'" >&2
    printf '%s\n' "$out" >&2
    exit 1
  fi
  echo "ok negative: $name"
  rm -rf "$dir"
}

run_negative bogus-hostile mut_bogus_hostile "does not resolve to an existing *Spec.scala"
run_negative unlisted-hostile mut_unlisted_hostile "missing from the server hostile coverage table"
run_negative ungated-hostile mut_ungated_hostile "not hostile-gated"
run_negative security-spec mut_security_spec "spec citation 'GhostSecuritySpec' does not resolve"
run_negative wrong-sbt-doc mut_wrong_sbt_doc "claimed sbt '9.9.9'"
run_negative wrong-sbt-runner mut_wrong_sbt_runner "sbt-runner-version '9.9.9'"
run_negative wrong-scala mut_wrong_scala "does not match the Scala 3.9 policy cap"
run_negative wrong-jdk mut_wrong_jdk "pinned workflow java-version values disagree"
run_negative dependency-version mut_dep_version "claimed brotli4j version '9.9.9'"
run_negative dependency-version-reverse mut_dep_version_reverse "claimed brotli4j version '9.9.9'"
run_negative broken-link mut_broken_link "relative link target 'MISSING_DOC.md'"
run_negative broken-path mut_broken_path "backticked repository path 'scripts/no-such-script.sh'"
run_negative root-copy mut_root_copy "docs-src/SECURITY.md and root SECURITY.md differ"
run_negative drift-list mut_drift_list "drift-check list"

echo "PASS self-test: 1 positive fixture and 14 negative mutations"
