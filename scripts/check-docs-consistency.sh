#!/usr/bin/env bash
# Deterministic, offline documentation truth check for eru-http.
#
# Usage: ./scripts/check-docs-consistency.sh [--root DIR]
#
# Invariants:
#   1. Hostile spec inventory, gate status, Layout listings, and coverage tables
#      in docs-src/HOSTILE_TESTING.md match the test tree.
#   2. Backticked spec and source-file citations in docs-src/SECURITY.md resolve
#      to existing files.
#   3. Toolchain and dependency claims (Scala, sbt, JDK) match build.sbt,
#      project/build.properties, project/Dependencies.scala, and workflow pins.
#   4. Relative markdown links and narrow backticked repository paths in
#      docs-src/*.md resolve to existing repository paths.
#   5. docsCopyRoot's rootFiles list and the CI drift-check list agree, the
#      drift list is the four stable files, and each stable docs-src copy is
#      byte-identical to its root copy.
#
# Deferred by design: whole-file equality for README.md, CONTRIBUTING.md,
# API.md, and QUICKSTART.md is deferred to `sbt docs` and the existing local
# convention because those files contain mdoc placeholders, executed samples,
# or REPL/port noise. This check covers only their stable version tokens.
# The four drift-checked files contain no mdoc placeholders today; if a future
# change adds placeholders, update this check deliberately.
#
# Manual-review limits: the sbt-ghoula plugin default for `ghoulaJdkFloor` and
# the exact build that actions/setup-java resolves from a three-part
# `java-version` input are not visible in repository files. The check verifies
# the documented floor values agree across docs and that the workflow pin is a
# prefix of the documented security floor; it does not prove the plugin default
# or the setup-java resolution.
#
# CHANGELOG.md is historical for dependency version equality and is excluded
# from that scan.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

while [ "$#" -gt 0 ]; do
  case "$1" in
    --root)
      if [ "$#" -lt 2 ]; then
        echo "usage: $0 [--root DIR]" >&2
        exit 2
      fi
      if [ ! -d "$2" ]; then
        echo "FAIL $2:1: --root directory does not exist" >&2
        exit 2
      fi
      ROOT="$(cd "$2" && pwd)"
      shift 2
      ;;
    --help|-h)
      sed -n '2,40p' "$0"
      exit 0
      ;;
    *)
      echo "unknown option: $1" >&2
      echo "usage: $0 [--root DIR]" >&2
      exit 2
      ;;
  esac
done

TMP="$(mktemp -d "${TMPDIR:-/tmp}/eru-docs-check.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

FAIL_COUNT=0
INV_FAIL=0

fail() {
  local loc="$1"
  shift
  echo "FAIL $loc: $*"
  FAIL_COUNT=$((FAIL_COUNT + 1))
  INV_FAIL=$((INV_FAIL + 1))
}

begin_inv() {
  INV_FAIL=0
}

end_inv() {
  if [ "$INV_FAIL" -eq 0 ]; then
    echo "PASS $1"
  fi
}

first_line() {
  # first_line <relative-file> <awk-regex>
  awk -v re="$2" '$0 ~ re { print FNR; exit }' "$ROOT/$1" 2>/dev/null || true
}

require_file() {
  local rel="$1"
  if [ ! -f "$ROOT/$rel" ]; then
    fail "$rel:1" "required file is missing"
    return 1
  fi
  return 0
}

for required in \
  build.sbt \
  project/build.properties \
  project/Dependencies.scala \
  .github/workflows/ci.yml \
  docs-src/README.md \
  docs-src/CONTRIBUTING.md \
  docs-src/SECURITY.md \
  docs-src/HOSTILE_TESTING.md; do
  require_file "$required" || true
done
if [ "$FAIL_COUNT" -ne 0 ]; then
  echo "SUMMARY $FAIL_COUNT failure(s)"
  exit 1
fi

# Repository file index, excluding VCS, dependency caches, and build outputs.
(
  cd "$ROOT"
  find . \
    \( -path ./.git -o -path ./.bsp -o -path ./.coursier -o -path ./.ivy2 -o -name target \) -prune \
    -o -type f -print
) | sed 's|^\./||' | LC_ALL=C sort > "$TMP/files.txt"

file_exists_path() {
  grep -qxF -- "$1" "$TMP/files.txt"
}

file_exists_basename() {
  awk -F/ -v b="$1" '$NF == b { found = 1; exit } END { exit !found }' "$TMP/files.txt"
}

extract_inline_spans() {
  # extract_inline_spans <relative md file>: emits rel<TAB>line<TAB>token
  local rel="$1"
  awk -v rel="$rel" '
    /^[[:space:]]*(```|~~~)/ { in_fence = !in_fence; next }
    in_fence { next }
    {
      line = $0
      while (match(line, /`[^`]+`/)) {
        tok = substr(line, RSTART + 1, RLENGTH - 2)
        print rel "\t" FNR "\t" tok
        line = substr(line, RSTART + RLENGTH)
      }
    }
  ' "$ROOT/$rel"
}

# =====================================================================
# Spec inventory index
# =====================================================================
grep -E '/src/test/.*Spec\.scala$' "$TMP/files.txt" > "$TMP/specs.txt" || true

: > "$TMP/spec_index.tsv"
while IFS= read -r spec_path; do
  [ -n "$spec_path" ] || continue
  spec_name="$(basename "$spec_path" .scala)"
  case "$spec_path" in
    eru-http-core/*) spec_module="core" ;;
    eru-http-server/*) spec_module="server" ;;
    eru-http-client/*) spec_module="client" ;;
    *) spec_module="other" ;;
  esac
  if grep -qE 'requireHostileMode|HostileTestBase' "$ROOT/$spec_path"; then
    spec_gated=1
  else
    spec_gated=0
  fi
  printf '%s\t%s\t%s\t%s\n' "$spec_name" "$spec_path" "$spec_module" "$spec_gated" >> "$TMP/spec_index.tsv"
done < "$TMP/specs.txt"

: > "$TMP/hostile_gated.tsv"
while IFS=$'\t' read -r spec_name spec_path spec_module spec_gated; do
  if [ "$spec_gated" = "1" ]; then
    printf '%s\t%s\t%s\n' "$spec_module" "$spec_name" "$spec_path" >> "$TMP/hostile_gated.tsv"
  fi
done < "$TMP/spec_index.tsv"

hostile_total="$(wc -l < "$TMP/hostile_gated.tsv" | tr -d ' ')"
hostile_core="$(grep -c '^core	' "$TMP/hostile_gated.tsv" || true)"
hostile_server="$(grep -c '^server	' "$TMP/hostile_gated.tsv" || true)"
hostile_client="$(grep -c '^client	' "$TMP/hostile_gated.tsv" || true)"
hostile_other="$(grep -c '^other	' "$TMP/hostile_gated.tsv" || true)"

# =====================================================================
# Invariant 1: hostile spec inventory and gate matrix
# =====================================================================
begin_inv

# Every spec under a /hostile/ directory must reference the gate.
while IFS= read -r spec_path; do
  [ -n "$spec_path" ] || continue
  case "$spec_path" in
    */hostile/*)
      if ! grep -qE 'requireHostileMode|HostileTestBase' "$ROOT/$spec_path"; then
        fail "$spec_path:1" "spec under a /hostile/ directory is not hostile-gated (missing requireHostileMode or HostileTestBase)"
      fi
      ;;
  esac
done < "$TMP/specs.txt"

# Parse the three hostile coverage tables.
awk '
  /^### Core hostile specs/ { sec = "core"; next }
  /^### Server hostile specs/ { sec = "server"; next }
  /^### Client hostile specs/ { sec = "client"; next }
  /^## / { sec = "" }
  sec != "" && /^\|/ {
    if ($0 ~ /^\|[[:space:]]*Spec[[:space:]]*\|/) next
    if ($0 ~ /^\|[[:space:]]*[-:]+[[:space:]]*\|/) next
    n = split($0, a, "|")
    if (n >= 3) {
      name = a[2]
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", name)
      gsub(/`/, "", name)
      if (name != "") print sec "\t" name "\t" FNR
    }
  }
' "$ROOT/docs-src/HOSTILE_TESTING.md" > "$TMP/doc_hostile_tables.tsv"

while IFS=$'\t' read -r table_module table_name table_line; do
  [ -n "$table_name" ] || continue
  index_line="$(awk -F'\t' -v n="$table_name" '$1 == n { print $0; exit }' "$TMP/spec_index.tsv")"
  if [ -z "$index_line" ]; then
    fail "docs-src/HOSTILE_TESTING.md:$table_line" "$table_module hostile table lists '$table_name', which does not resolve to an existing *Spec.scala"
    continue
  fi
  IFS=$'\t' read -r _i_name _i_path _i_module _i_gated <<< "$index_line"
  if [ "$_i_gated" != "1" ]; then
    fail "docs-src/HOSTILE_TESTING.md:$table_line" "$table_module hostile table lists '$table_name', which is not hostile-gated"
  fi
  if [ "$_i_module" != "$table_module" ]; then
    fail "docs-src/HOSTILE_TESTING.md:$table_line" "$table_name is listed in the $table_module hostile table but lives in module '$_i_module'"
  fi
done < "$TMP/doc_hostile_tables.tsv"

# Every hostile-gated spec must appear in its module's hostile coverage table.
if [ "$hostile_other" -ne 0 ]; then
  while IFS=$'\t' read -r spec_module spec_name spec_path; do
    if [ "$spec_module" = "other" ]; then
      fail "$spec_path:1" "hostile-gated spec '$spec_name' is outside core, server, and client; no hostile coverage table covers it"
    fi
  done < "$TMP/hostile_gated.tsv"
fi
while IFS=$'\t' read -r g_module g_name g_path; do
  [ "$g_module" = "other" ] && continue
  if ! grep -qxF -- "$g_module	$g_name" <(cut -f1,2 "$TMP/doc_hostile_tables.tsv"); then
    fail "docs-src/HOSTILE_TESTING.md:1" "hostile-gated spec '$g_name' ($g_path) is missing from the $g_module hostile coverage table"
  fi
done < "$TMP/hostile_gated.tsv"

# Prose counts: "The test tree contains N hostile-gated specs (A core, B server, C client)".
prose_line="$(first_line docs-src/HOSTILE_TESTING.md 'The test tree contains [0-9]+ hostile-gated specs')"
if [ -n "$prose_line" ]; then
  prose_text="$(sed -n "${prose_line}p" "$ROOT/docs-src/HOSTILE_TESTING.md")"
  if [[ "$prose_text" =~ ([0-9]+)[[:space:]]+hostile-gated[[:space:]]+specs[[:space:]]+\(([0-9]+)[[:space:]]+core,[[:space:]]+([0-9]+)[[:space:]]+server,[[:space:]]+([0-9]+)[[:space:]]+client\) ]]; then
    doc_total="${BASH_REMATCH[1]}"
    doc_core="${BASH_REMATCH[2]}"
    doc_server="${BASH_REMATCH[3]}"
    doc_client="${BASH_REMATCH[4]}"
    if [ "$doc_total" != "$hostile_total" ] || [ "$doc_core" != "$hostile_core" ] || [ "$doc_server" != "$hostile_server" ] || [ "$doc_client" != "$hostile_client" ]; then
      fail "docs-src/HOSTILE_TESTING.md:$prose_line" "prose counts ${doc_total} total (${doc_core} core, ${doc_server} server, ${doc_client} client) do not match tree counts ${hostile_total} total (${hostile_core} core, ${hostile_server} server, ${hostile_client} client)"
    fi
  else
    fail "docs-src/HOSTILE_TESTING.md:$prose_line" "could not parse prose hostile-spec counts"
  fi
else
  fail "docs-src/HOSTILE_TESTING.md:1" "missing prose hostile-spec count sentence"
fi

# Parse Layout code block(s).
awk '
  /^## Layout/ { in_layout = 1; next }
  in_layout && /^## / { in_layout = 0 }
  in_layout && /^```/ { in_code = !in_code; next }
  in_layout && in_code {
    if ($0 ~ /^[^[:space:]]+\/$/) {
      dir = $0
      sub(/\/$/, "", dir)
      next
    }
    if (dir != "" && $0 ~ /^[[:space:]]+[A-Za-z0-9_.-]+\.scala([[:space:]]|$)/) {
      name = $1
      print dir "\t" name "\t" FNR
    }
  }
' "$ROOT/docs-src/HOSTILE_TESTING.md" > "$TMP/layout_files.tsv"

if [ ! -s "$TMP/layout_files.tsv" ]; then
  fail "docs-src/HOSTILE_TESTING.md:1" "Layout section lists no files"
fi

: > "$TMP/layout_module_names.tsv"
while IFS=$'\t' read -r layout_dir layout_name layout_line; do
  [ -n "$layout_name" ] || continue
  if [ ! -e "$ROOT/$layout_dir/$layout_name" ]; then
    fail "docs-src/HOSTILE_TESTING.md:$layout_line" "Layout entry $layout_dir/$layout_name does not exist"
  fi
  case "$layout_dir" in
    eru-http-core/*) layout_module="core" ;;
    eru-http-server/*) layout_module="server" ;;
    eru-http-client/*) layout_module="client" ;;
    *) layout_module="other" ;;
  esac
  layout_base="${layout_name%.scala}"
  printf '%s\t%s\n' "$layout_module" "$layout_base" >> "$TMP/layout_module_names.tsv"
done < "$TMP/layout_files.tsv"

# Each hostile coverage table name must appear in its module's Layout section.
while IFS=$'\t' read -r table_module table_name table_line; do
  [ -n "$table_name" ] || continue
  if ! grep -qxF -- "$table_module	$table_name" "$TMP/layout_module_names.tsv"; then
    fail "docs-src/HOSTILE_TESTING.md:$table_line" "$table_name is in the $table_module hostile table but not in the $table_module Layout section"
  fi
done < "$TMP/doc_hostile_tables.tsv"

# Parse the Related contract and security specs table.
awk '
  /^## Related contract and security specs/ { in_rel = 1; next }
  in_rel && /^## / { in_rel = 0 }
  in_rel && /^\|/ {
    if ($0 ~ /^\|[[:space:]]*Spec[[:space:]]*\|/) next
    if ($0 ~ /^\|[[:space:]]*[-:]+/) next
    n = split($0, a, "|")
    if (n >= 5) {
      name = a[2]; gate = a[4]
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", name)
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", gate)
      gsub(/`/, "", name)
      if (name != "") print FNR "\t" name "\t" gate
    }
  }
' "$ROOT/docs-src/HOSTILE_TESTING.md" > "$TMP/related_specs.tsv"

cut -f2 "$TMP/doc_hostile_tables.tsv" | LC_ALL=C sort -u > "$TMP/doc_hostile_names.txt"
if [ ! -s "$TMP/related_specs.tsv" ]; then
  fail "docs-src/HOSTILE_TESTING.md:1" "Related contract and security specs table has no rows"
fi
while IFS=$'\t' read -r rel_line rel_name rel_gate; do
  [ -n "$rel_name" ] || continue
  index_line="$(awk -F'\t' -v n="$rel_name" '$1 == n { print $0; exit }' "$TMP/spec_index.tsv")"
  if [ -z "$index_line" ]; then
    fail "docs-src/HOSTILE_TESTING.md:$rel_line" "Related specs table lists '$rel_name', which does not resolve to an existing *Spec.scala"
    continue
  fi
  IFS=$'\t' read -r _i_name _i_path _i_module _i_gated <<< "$index_line"
  case "$rel_gate" in
    Hostile-gated)
      if [ "$_i_gated" != "1" ]; then
        fail "docs-src/HOSTILE_TESTING.md:$rel_line" "'$rel_name' is marked Hostile-gated but does not reference requireHostileMode or HostileTestBase"
      fi
      if ! grep -qxF -- "$rel_name" "$TMP/doc_hostile_names.txt"; then
        fail "docs-src/HOSTILE_TESTING.md:$rel_line" "'$rel_name' is marked Hostile-gated but does not appear in the hostile coverage tables"
      fi
      ;;
    Always-run)
      if [ "$_i_gated" = "1" ]; then
        fail "docs-src/HOSTILE_TESTING.md:$rel_line" "'$rel_name' is marked Always-run but references requireHostileMode or HostileTestBase"
      fi
      ;;
    *)
      fail "docs-src/HOSTILE_TESTING.md:$rel_line" "'$rel_name' has unknown Gate value '$rel_gate' (expected Hostile-gated or Always-run)"
      ;;
  esac
done < "$TMP/related_specs.tsv"

end_inv "hostile inventory and gate matrix"

# =====================================================================
# Invariant 2: security-test and source-file citations in SECURITY.md
# =====================================================================
begin_inv

extract_inline_spans "docs-src/SECURITY.md" > "$TMP/security_inline.tsv"
: > "$TMP/security_spec_citations.txt"
while IFS=$'\t' read -r rel line tok; do
  if [[ "$tok" =~ ^[A-Z][A-Za-z0-9]*Spec$ ]]; then
    printf '%s\n' "$tok" >> "$TMP/security_spec_citations.txt"
    if ! awk -F'\t' -v n="$tok" '$1 == n { found = 1; exit } END { exit !found }' "$TMP/spec_index.tsv"; then
      fail "docs-src/SECURITY.md:$line" "spec citation '$tok' does not resolve to an existing *Spec.scala"
    fi
  fi
  if [[ "$tok" == *"..."* ]]; then
    continue
  fi
  if [[ "$tok" =~ ^[A-Za-z0-9_.-]+\.(scala|md)$ ]]; then
    if ! file_exists_basename "$tok"; then
      fail "docs-src/SECURITY.md:$line" "source citation '$tok' does not resolve to an existing file by basename"
    fi
  elif [[ "$tok" =~ ^[A-Za-z0-9_./-]+/[A-Za-z0-9_.-]+\.(scala|md)$ ]]; then
    if ! file_exists_path "$tok"; then
      fail "docs-src/SECURITY.md:$line" "source citation '$tok' does not resolve to an existing repository path"
    fi
  fi
done < "$TMP/security_inline.tsv"

security_spec_count="$(LC_ALL=C sort -u "$TMP/security_spec_citations.txt" | wc -l | tr -d ' ')"
if [ "$security_spec_count" -eq 0 ]; then
  fail "docs-src/SECURITY.md:1" "no backticked *Spec citations found"
fi

end_inv "security citations resolve (${security_spec_count} distinct specs)"

# =====================================================================
# Invariant 3: toolchain and version claims
# =====================================================================
begin_inv

scala_version="$(sed -nE 's/^[[:space:]]*ThisBuild[[:space:]]*\/[[:space:]]*scalaVersion[[:space:]]*:=[[:space:]]*"([^"]+)".*/\1/p' "$ROOT/build.sbt" | head -n1)"
ghoula_sbt_version="$(sed -nE 's/^[[:space:]]*ThisBuild[[:space:]]*\/[[:space:]]*ghoulaSbtVersion[[:space:]]*:=[[:space:]]*"([^"]+)".*/\1/p' "$ROOT/build.sbt" | head -n1)"
eru_version="$(sed -nE 's/^[[:space:]]*val[[:space:]]+eruVersion[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$ROOT/build.sbt" | head -n1)"
sbt_version="$(sed -nE 's/^[[:space:]]*sbt\.version[[:space:]]*=[[:space:]]*([^[:space:]]+).*/\1/p' "$ROOT/project/build.properties" | head -n1)"

dep_version() {
  sed -nE "s/^[[:space:]]*val[[:space:]]+$1[[:space:]]*=[[:space:]]*\"([^\"]+)\".*/\1/p" "$ROOT/project/Dependencies.scala" | head -n1
}
munit_version="$(dep_version munitVersion)"
brotli4j_version="$(dep_version brotli4jVersion)"
caffeine_version="$(dep_version caffeineVersion)"

[ -n "$scala_version" ] || fail "build.sbt:1" "could not derive scalaVersion"
[ -n "$ghoula_sbt_version" ] || fail "build.sbt:1" "could not derive ghoulaSbtVersion"
[ -n "$eru_version" ] || fail "build.sbt:1" "could not derive eruVersion"
[ -n "$sbt_version" ] || fail "project/build.properties:1" "could not derive sbt.version"
[ -n "$munit_version" ] || fail "project/Dependencies.scala:1" "could not derive munitVersion"
[ -n "$brotli4j_version" ] || fail "project/Dependencies.scala:1" "could not derive brotli4jVersion"
[ -n "$caffeine_version" ] || fail "project/Dependencies.scala:1" "could not derive caffeineVersion"

scala_line="$(first_line build.sbt 'ThisBuild[[:space:]]*/[[:space:]]*scalaVersion')"
[ -n "$scala_line" ] || scala_line=1
if [ -n "$scala_version" ] && ! [[ "$scala_version" =~ ^3\.9\.[0-9]+$ ]]; then
  fail "build.sbt:$scala_line" "scalaVersion '$scala_version' does not match the Scala 3.9 policy cap (^3\\.9\\.[0-9]+$)"
fi

if [ -n "$sbt_version" ] && [ -n "$ghoula_sbt_version" ] && [ "$sbt_version" != "$ghoula_sbt_version" ]; then
  fail "project/build.properties:1" "sbt.version '$sbt_version' disagrees with build.sbt ghoulaSbtVersion '$ghoula_sbt_version'"
fi

# Parse workflow assertions.
: > "$TMP/workflow_java.tsv"
: > "$TMP/workflow_sbt.tsv"
for wf_path in "$ROOT"/.github/workflows/*.yml; do
  [ -f "$wf_path" ] || continue
  wf_rel=".github/workflows/$(basename "$wf_path")"
  wf_has_setup_java=0
  wf_java_count=0
  grep -qE 'actions/setup-java|scala-setup' "$wf_path" && wf_has_setup_java=1
  job=""
  ln=0
  while IFS= read -r wline || [ -n "$wline" ]; do
    ln=$((ln + 1))
    if [[ "$wline" =~ ^\ \ ([A-Za-z0-9_-]+):[[:space:]]*$ ]]; then
      job="${BASH_REMATCH[1]}"
    fi
    if [[ "$wline" =~ java-version:[[:space:]]*[\'\"]?([^\'\"[:space:]]+)[\'\"]? ]]; then
      val="${BASH_REMATCH[1]}"
      printf '%s\t%s\t%s\t%s\n' "$wf_rel" "$ln" "$job" "$val" >> "$TMP/workflow_java.tsv"
      wf_java_count=$((wf_java_count + 1))
    fi
    if [[ "$wline" =~ sbt-runner-version:[[:space:]]*[\'\"]?([^\'\"[:space:]]+)[\'\"]? ]]; then
      val="${BASH_REMATCH[1]}"
      printf '%s\t%s\t%s\t%s\n' "$wf_rel" "$ln" "$job" "$val" >> "$TMP/workflow_sbt.tsv"
    fi
  done < "$wf_path"
  if [ "$wf_has_setup_java" -eq 1 ] && [ "$wf_java_count" -eq 0 ]; then
    fail "$wf_rel:1" "workflow uses a Java setup action but declares no java-version input"
  fi
done

: > "$TMP/pinned_java_values.txt"
: > "$TMP/jdk_latest_entries.tsv"
while IFS=$'\t' read -r wf_rel wf_line wf_job wf_val; do
  if ! [[ "$wf_val" =~ ^25(\.[0-9]+)*$ ]]; then
    fail "$wf_rel:$wf_line" "java-version '$wf_val' is not a JDK 25 value"
    continue
  fi
  if [ "$wf_val" = "25" ]; then
    if [ "$wf_job" != "jdk-latest" ]; then
      fail "$wf_rel:$wf_line" "major-only java-version '25' is only allowed in the jdk-latest canary, not job '$wf_job'"
    else
      printf '%s\t%s\t%s\n' "$wf_rel" "$wf_line" "$wf_val" >> "$TMP/jdk_latest_entries.tsv"
    fi
    continue
  fi
  if ! [[ "$wf_val" =~ ^25\.[0-9]+\.[0-9]+$ ]]; then
    fail "$wf_rel:$wf_line" "pinned java-version '$wf_val' is not a three-part 25.x.y value"
    continue
  fi
  printf '%s\n' "$wf_val" >> "$TMP/pinned_java_values.txt"
done < "$TMP/workflow_java.tsv"

: > "$TMP/pinned_java_entries.tsv"
while IFS=$'\t' read -r wf_rel wf_line wf_job wf_val; do
  if [ "$wf_val" != "25" ] && [[ "$wf_val" =~ ^25\.[0-9]+\.[0-9]+$ ]]; then
    printf '%s\t%s\t%s\n' "$wf_rel" "$wf_line" "$wf_val" >> "$TMP/pinned_java_entries.tsv"
  fi
done < "$TMP/workflow_java.tsv"

LC_ALL=C sort -u "$TMP/pinned_java_values.txt" > "$TMP/pinned_java_unique.txt"
pinned_count="$(wc -l < "$TMP/pinned_java_unique.txt" | tr -d ' ')"
if [ "$pinned_count" -eq 0 ]; then
  fail ".github/workflows/ci.yml:1" "no pinned three-part java-version found in workflows"
  pinned_java=""
elif [ "$pinned_count" -gt 1 ]; then
  first_pin_file="$(head -n1 "$TMP/pinned_java_entries.tsv" | cut -f1)"
  first_pin_line="$(head -n1 "$TMP/pinned_java_entries.tsv" | cut -f2)"
  fail "$first_pin_file:$first_pin_line" "pinned workflow java-version values disagree: $(tr '\n' ' ' < "$TMP/pinned_java_unique.txt")"
  pinned_java="$(head -n1 "$TMP/pinned_java_unique.txt")"
else
  pinned_java="$(head -n1 "$TMP/pinned_java_unique.txt")"
fi

if [ ! -s "$TMP/jdk_latest_entries.tsv" ]; then
  fail ".github/workflows/conformance.yml:1" "expected a jdk-latest job with major-only java-version '25'"
  canary_java=""
else
  canary_java="$(head -n1 "$TMP/jdk_latest_entries.tsv" | cut -f3)"
fi

# All sbt-runner-version pins must match project sbt.version and ghoulaSbtVersion.
if [ ! -s "$TMP/workflow_sbt.tsv" ]; then
  fail ".github/workflows/ci.yml:1" "no sbt-runner-version input found in workflows"
fi
while IFS=$'\t' read -r wf_rel wf_line wf_job wf_val; do
  if [ -n "$sbt_version" ] && [ "$wf_val" != "$sbt_version" ]; then
    fail "$wf_rel:$wf_line" "sbt-runner-version '$wf_val' disagrees with project/build.properties sbt.version '$sbt_version'"
  fi
  if [ -n "$ghoula_sbt_version" ] && [ "$wf_val" != "$ghoula_sbt_version" ]; then
    fail "$wf_rel:$wf_line" "sbt-runner-version '$wf_val' disagrees with build.sbt ghoulaSbtVersion '$ghoula_sbt_version'"
  fi
done < "$TMP/workflow_sbt.tsv"

# Scala docs use @SCALA_VERSION@ and generated root copies state scalaVersion.
for doc in docs-src/README.md docs-src/CONTRIBUTING.md; do
  if ! grep -qF -- 'Scala @SCALA_VERSION@' "$ROOT/$doc"; then
    fail "$doc:1" "expected 'Scala @SCALA_VERSION@' placeholder"
  fi
  while IFS=: read -r ln _rest; do
    [ -n "$ln" ] || continue
    fail "$doc:$ln" "literal Scala version in docs-src; use @SCALA_VERSION@ so mdoc substitutes it"
  done < <(grep -nE 'Scala [0-9]+\.[0-9]+\.[0-9]+' "$ROOT/$doc" || true)
done
for doc in README.md CONTRIBUTING.md; do
  found_scala=0
  while IFS=: read -r ln _rest; do
    [ -n "$ln" ] || continue
    matched_line="$(sed -n "${ln}p" "$ROOT/$doc")"
    if [[ "$matched_line" =~ Scala[[:space:]]+([0-9]+\.[0-9]+\.[0-9]+) ]]; then
      found_scala=1
      if [ -n "$scala_version" ] && [ "${BASH_REMATCH[1]}" != "$scala_version" ]; then
        fail "$doc:$ln" "root copy states Scala ${BASH_REMATCH[1]}, build.sbt scalaVersion is '$scala_version'"
      fi
    fi
  done < <(grep -nE 'Scala [0-9]+\.[0-9]+\.[0-9]+' "$ROOT/$doc" || true)
  if [ "$found_scala" -eq 0 ]; then
    fail "$doc:1" "root copy does not state the literal Scala version '$scala_version'"
  fi
  while IFS=: read -r ln _rest; do
    [ -n "$ln" ] || continue
    fail "$doc:$ln" "root copy contains unresolved @SCALA_VERSION@ placeholder"
  done < <(grep -nF '@SCALA_VERSION@' "$ROOT/$doc" || true)
done

# Current-claim sbt statement in docs-src/CONTRIBUTING.md and root CONTRIBUTING.md.
for doc in docs-src/CONTRIBUTING.md CONTRIBUTING.md; do
  if ! grep -qE 'build uses sbt [0-9]+\.[0-9]+\.[0-9]+' "$ROOT/$doc"; then
    fail "$doc:1" "missing 'build uses sbt X' claim"
    continue
  fi
  while IFS= read -r match_line; do
    ln="${match_line%%:*}"
    text="${match_line#*:}"
    if [[ "$text" =~ build\ uses\ sbt\ ([0-9]+\.[0-9]+\.[0-9]+) ]]; then
      claimed_sbt="${BASH_REMATCH[1]}"
      if [ -n "$sbt_version" ] && [ "$claimed_sbt" != "$sbt_version" ]; then
        fail "$doc:$ln" "claimed sbt '$claimed_sbt' disagrees with project/build.properties sbt.version '$sbt_version'"
      fi
    fi
  done < <(grep -nE 'build uses sbt [0-9]+\.[0-9]+\.[0-9]+' "$ROOT/$doc" || true)
done

# java-version citations in SECURITY.md and README.md match workflow pins.
sec_pinned_citations=0
sec_canary_citations=0
for doc in docs-src/SECURITY.md docs-src/README.md; do
  ln=0
  while IFS= read -r line || [ -n "$line" ]; do
    ln=$((ln + 1))
    rest="$line"
    jv_re="java-version:[[:space:]]*['\"]([^'\"]+)['\"]"
    while [[ "$rest" =~ $jv_re ]]; do
      cited="${BASH_REMATCH[1]}"
      whole="${BASH_REMATCH[0]}"
      if [ -n "$canary_java" ] && [ "$cited" = "$canary_java" ]; then
        if [ "$doc" = "docs-src/SECURITY.md" ]; then
          sec_canary_citations=$((sec_canary_citations + 1))
        fi
      elif [ -n "$pinned_java" ] && [ "$cited" = "$pinned_java" ]; then
        if [ "$doc" = "docs-src/SECURITY.md" ]; then
          sec_pinned_citations=$((sec_pinned_citations + 1))
        fi
      else
        fail "$doc:$ln" "java-version citation '$cited' does not match workflow pin '$pinned_java' or canary '$canary_java'"
      fi
      rest="${rest#*"$whole"}"
    done
  done < "$ROOT/$doc"
done
if [ "$sec_pinned_citations" -eq 0 ]; then
  fail "docs-src/SECURITY.md:1" "missing java-version citation for pinned workflow input '$pinned_java'"
fi
if [ "$sec_canary_citations" -eq 0 ]; then
  fail "docs-src/SECURITY.md:1" "missing java-version citation for jdk-latest canary '$canary_java'"
fi

# JDK floors: cross-doc agreement and machine-checkable relation to workflow pins.
: > "$TMP/jdk_floors.tsv"
extract_floor_claims() {
  local doc="$1"
  local re="$2"
  local ln=0
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    ln=$((ln + 1))
    if [[ "$line" =~ $re ]]; then
      printf '%s\t%s\t%s\n' "$doc" "$ln" "${BASH_REMATCH[1]}" >> "$TMP/jdk_floors.tsv"
    fi
  done < "$ROOT/$doc"
}
extract_floor_claims "docs-src/SECURITY.md" 'security floor is ([0-9]+(\.[0-9]+)+)'
extract_floor_claims "docs-src/SECURITY.md" 'ghoulaJdkFloor = ([0-9]+(\.[0-9]+)+)'
extract_floor_claims "docs-src/SECURITY.md" 'runtime floor ([0-9]+(\.[0-9]+)+)'
extract_floor_claims "docs-src/README.md" 'require JDK ([0-9]+(\.[0-9]+)+) or later'
extract_floor_claims "docs-src/README.md" 'Build runtime gate JDK ([0-9]+(\.[0-9]+)+)'

if [ ! -s "$TMP/jdk_floors.tsv" ]; then
  fail "docs-src/SECURITY.md:1" "no documented security floor claim found"
  floor_version=""
  floor_loc="docs-src/SECURITY.md:1"
else
  floor_version="$(head -n1 "$TMP/jdk_floors.tsv" | cut -f3)"
  floor_loc="$(head -n1 "$TMP/jdk_floors.tsv" | awk -F'\t' '{print $1 ":" $2}')"
  while IFS=$'\t' read -r floor_doc floor_line floor_val; do
    if [ "$floor_val" != "$floor_version" ]; then
      fail "$floor_doc:$floor_line" "documented security floor '$floor_val' disagrees with '$floor_version'"
    fi
  done < "$TMP/jdk_floors.tsv"
  if [ -n "$pinned_java" ]; then
    if [ "$floor_version" != "$pinned_java" ] && [[ "$floor_version" != "$pinned_java".* ]]; then
      fail "$floor_loc" "workflow java-version pin '$pinned_java' is not a prefix of documented security floor '$floor_version'"
    fi
  fi
fi

: > "$TMP/load_floors.tsv"
extract_load_floor() {
  local doc="$1"
  local ln=0
  local line
  while IFS= read -r line || [ -n "$line" ]; do
    ln=$((ln + 1))
    if [[ "$line" =~ loads\ on\ JDK\ ([0-9]+(\.[0-9]+)+) ]]; then
      printf '%s\t%s\t%s\n' "$doc" "$ln" "${BASH_REMATCH[1]}" >> "$TMP/load_floors.tsv"
    fi
  done < "$ROOT/$doc"
}
extract_load_floor "docs-src/SECURITY.md"
extract_load_floor "docs-src/README.md"

ver_cmp() {
  # ver_cmp <a> <b>: prints -1, 0, or 1
  local a="$1" b="$2" i x y n
  local -a A B
  IFS=. read -r -a A <<< "$a"
  IFS=. read -r -a B <<< "$b"
  n=${#A[@]}
  if [ "${#B[@]}" -gt "$n" ]; then n=${#B[@]}; fi
  for ((i = 0; i < n; i++)); do
    x="${A[i]:-0}"
    y="${B[i]:-0}"
    if ((10#$x < 10#$y)); then echo -1; return; fi
    if ((10#$x > 10#$y)); then echo 1; return; fi
  done
  echo 0
}

if [ ! -s "$TMP/load_floors.tsv" ]; then
  fail "docs-src/README.md:1" "no documented JDK load-floor claim found"
else
  load_version="$(head -n1 "$TMP/load_floors.tsv" | cut -f3)"
  while IFS=$'\t' read -r load_doc load_line load_val; do
    if [ "$load_val" != "$load_version" ]; then
      fail "$load_doc:$load_line" "documented JDK load floor '$load_val' disagrees with '$load_version'"
    fi
  done < "$TMP/load_floors.tsv"
  if [ -n "$floor_version" ]; then
    cmp_result="$(ver_cmp "$load_version" "$floor_version")"
    if [ "$cmp_result" = "1" ]; then
      fail "docs-src/README.md:1" "documented JDK load floor '$load_version' is above the security floor '$floor_version'"
    fi
  fi
  if [[ ! "$load_version" =~ ^25(\.|$) ]]; then
    fail "docs-src/README.md:1" "documented JDK load floor '$load_version' is not a JDK 25 value"
  fi
fi

# Direct dependency names claimed in README's security bullet must be declared.
dep_files="$(cat "$ROOT/build.sbt" "$ROOT/project/Dependencies.scala")"
claim_found=0
ln=0
while IFS= read -r line || [ -n "$line" ]; do
  ln=$((ln + 1))
  if [[ "$line" =~ direct\ runtime\ dependencies\ are\ ([^.]+)\. ]]; then
    claim_found=1
    claim="${BASH_REMATCH[1]}"
    normalized="${claim//,/;}"
    normalized="${normalized// and /;}"
    IFS=';' read -r -a raw_parts <<< "$normalized"
    for part in "${raw_parts[@]}"; do
      part="$(printf '%s' "$part" | sed -E 's/^[[:space:]]+//; s/[[:space:]]+$//; s/^and[[:space:]]+//')"
      [ -n "$part" ] || continue
      lower="$(printf '%s' "$part" | tr '[:upper:]' '[:lower:]')"
      case "$lower" in
        "eru core") dep_token="eru-core" ;;
        "eru runtime"|"runtime") dep_token="eru-runtime" ;;
        "caffeine") dep_token="caffeine" ;;
        "brotli4j") dep_token="brotli4j" ;;
        *)
          dep_token="${lower// /-}"
          ;;
      esac
      if ! printf '%s\n' "$dep_files" | grep -qiF -- "$dep_token"; then
        fail "docs-src/README.md:$ln" "claimed direct dependency '$part' ($dep_token) is not declared in build.sbt or project/Dependencies.scala"
      fi
    done
  fi
done < "$ROOT/docs-src/README.md"
if [ "$claim_found" -eq 0 ]; then
  fail "docs-src/README.md:1" "missing direct runtime dependencies claim in the security bullet"
fi

# No current-claim doc may state a dependency version that disagrees with build files.
current_docs=(
  "docs-src/README.md"
  "docs-src/SECURITY.md"
  "docs-src/API.md"
  "docs-src/CONTRIBUTING.md"
  "docs-src/QUICKSTART.md"
  "docs-src/MANIFESTO.md"
)
expected_dep_version() {
  case "$1" in
    eru-core|eru-runtime) printf '%s' "$eru_version" ;;
    brotli4j) printf '%s' "$brotli4j_version" ;;
    caffeine) printf '%s' "$caffeine_version" ;;
    munit) printf '%s' "$munit_version" ;;
  esac
}
# A dependency version claim requires direct adjacency in a claim form
# (name V, name version V, name@V, or V name / V@name). The version token is a
# three-part version with an optional prerelease; the trailing boundary check
# rejects a fourth numeric component so a JDK version such as 25.0.5.1 is not
# read as 25.0.5.
dep_claim_tail_ok() {
  local tail="$1" c next
  [ -z "$tail" ] && return 0
  c="${tail:0:1}"
  case "$c" in
    [0-9A-Za-z_+-]) return 1 ;;
    .)
      next="${tail:1:1}"
      if [[ "$next" =~ ^[0-9]$ ]]; then
        return 1
      fi
      return 0
      ;;
    *) return 0 ;;
  esac
}

shopt -s nocasematch
for doc in "${current_docs[@]}"; do
  [ -f "$ROOT/$doc" ] || continue
  ln=0
  while IFS= read -r line || [ -n "$line" ]; do
    ln=$((ln + 1))
    rest="$line"
    fwd_re='(^|[^A-Za-z0-9_-])(eru-core|eru-runtime|brotli4j|caffeine|munit)(@|[[:space:]]+(version[[:space:]]+)?)([0-9]+\.[0-9]+\.[0-9]+([-+][A-Za-z0-9]+(\.[A-Za-z0-9]+)*)?)'
    while [[ "$rest" =~ $fwd_re ]]; do
      dep="${BASH_REMATCH[2],,}"
      ver="${BASH_REMATCH[5]}"
      whole="${BASH_REMATCH[0]}"
      tail="${rest#*"$whole"}"
      if dep_claim_tail_ok "$tail"; then
        expected="$(expected_dep_version "$dep")"
        if [ -n "$expected" ] && [ "$ver" != "$expected" ]; then
          fail "$doc:$ln" "claimed $dep version '$ver' disagrees with build version '$expected'"
        fi
      fi
      rest="$tail"
    done
    rest="$line"
    rev_re='(^|[^0-9A-Za-z.+-])([0-9]+\.[0-9]+\.[0-9]+([-+][A-Za-z0-9]+(\.[A-Za-z0-9]+)*)?)(@|[[:space:]]+)(eru-core|eru-runtime|brotli4j|caffeine|munit)'
    while [[ "$rest" =~ $rev_re ]]; do
      ver="${BASH_REMATCH[2]}"
      dep="${BASH_REMATCH[6],,}"
      expected="$(expected_dep_version "$dep")"
      if [ -n "$expected" ] && [ "$ver" != "$expected" ]; then
        fail "$doc:$ln" "claimed $dep version '$ver' disagrees with build version '$expected'"
      fi
      whole="${BASH_REMATCH[0]}"
      rest="${rest#*"$whole"}"
    done
  done < "$ROOT/$doc"
done
shopt -u nocasematch

end_inv "toolchain and version claims"

# =====================================================================
# Invariant 4: relative links and backticked repo paths in docs-src/*.md
# =====================================================================
begin_inv

link_count=0
path_token_count=0
for doc_path in "$ROOT"/docs-src/*.md; do
  [ -f "$doc_path" ] || continue
  rel="docs-src/$(basename "$doc_path")"

  awk -v rel="$rel" '
    /^[[:space:]]*(```|~~~)/ { in_fence = !in_fence; next }
    in_fence { next }
    {
      line = $0
      while (match(line, /`[^`]*`/)) {
        line = substr(line, 1, RSTART - 1) " " substr(line, RSTART + RLENGTH)
      }
      while (match(line, /\]\([^)]*\)/)) {
        target = substr(line, RSTART + 2, RLENGTH - 3)
        print rel "\t" FNR "\t" target
        line = substr(line, RSTART + RLENGTH)
      }
    }
  ' "$doc_path" > "$TMP/links.tsv"

  while IFS=$'\t' read -r link_rel link_line target; do
    [ -n "$target" ] || continue
    target="${target#"${target%%[![:space:]]*}"}"
    target="${target%"${target##*[![:space:]]}"}"
    if [[ "$target" == "<"*">" ]]; then
      target="${target:1:${#target}-2}"
    else
      target="${target%% *}"
    fi
    if [[ "$target" =~ ^(https?://|mailto:) ]]; then
      continue
    fi
    if [[ "$target" == \#* ]]; then
      continue
    fi
    path="${target%%#*}"
    if [ -z "$path" ]; then
      continue
    fi
    path="${path#/}"
    link_count=$((link_count + 1))
    if [ ! -e "$ROOT/$path" ]; then
      fail "$link_rel:$link_line" "relative link target '$target' does not exist at repository-root path '$path'"
    fi
  done < "$TMP/links.tsv"

  extract_inline_spans "$rel" > "$TMP/doc_inline.tsv"
  while IFS=$'\t' read -r in_rel in_line tok; do
    if [[ "$tok" == *"..."* ]]; then
      continue
    fi
    if [[ "$tok" =~ ^(\.github/|scripts/|autobahn/|docs-src/|eru-http-[a-z]+/)[A-Za-z0-9_./-]+$ ]]; then
      path_token_count=$((path_token_count + 1))
      if [ ! -e "$ROOT/$tok" ]; then
        fail "$in_rel:$in_line" "backticked repository path '$tok' does not exist"
      fi
    fi
  done < "$TMP/doc_inline.tsv"
done

if [ "$link_count" -eq 0 ]; then
  fail "docs-src/README.md:1" "no relative markdown links found in docs-src"
fi

end_inv "relative links (${link_count}) and repo paths (${path_token_count})"

# =====================================================================
# Invariant 5: generated-copy consistency
# =====================================================================
begin_inv

awk '
  /val rootFiles = Seq\(/ { in_list = 1; next }
  in_list && /^[[:space:]]*\)/ { in_list = 0; next }
  in_list {
    line = $0
    while (match(line, /"[^"]+"/)) {
      print substr(line, RSTART + 1, RLENGTH - 2)
      line = substr(line, RSTART + RLENGTH)
    }
  }
' "$ROOT/build.sbt" > "$TMP/root_files.txt"

if [ ! -s "$TMP/root_files.txt" ]; then
  fail "build.sbt:1" "could not parse docsCopyRoot rootFiles list"
fi

: > "$TMP/drift_files.txt"
drift_found=0
drift_line_no=1
while IFS=: read -r ci_line ci_text; do
  if [[ "$ci_text" == *"git diff --exit-code -- "* ]]; then
    drift_found=1
    drift_line_no="$ci_line"
    rest="${ci_text#*git diff --exit-code -- }"
    rest="${rest%%#*}"
    for tok in $rest; do
      printf '%s\n' "$tok" >> "$TMP/drift_files.txt"
    done
  fi
done < <(grep -nE 'git diff --exit-code -- ' "$ROOT/.github/workflows/ci.yml" || true)

if [ "$drift_found" -eq 0 ]; then
  fail ".github/workflows/ci.yml:1" "could not parse documentation drift-check file list"
fi

LC_ALL=C sort -u "$TMP/root_files.txt" -o "$TMP/root_files_sorted.txt"
LC_ALL=C sort -u "$TMP/drift_files.txt" -o "$TMP/drift_files_sorted.txt"

while IFS= read -r drift_file; do
  [ -n "$drift_file" ] || continue
  if ! grep -qxF -- "$drift_file" "$TMP/root_files_sorted.txt"; then
    fail ".github/workflows/ci.yml:$drift_line_no" "drift-check file '$drift_file' is not listed in docsCopyRoot rootFiles"
  fi
done < "$TMP/drift_files_sorted.txt"

expected_stable="$(printf '%s\n' CHANGELOG.md HOSTILE_TESTING.md MANIFESTO.md SECURITY.md | LC_ALL=C sort)"
actual_drift="$(cat "$TMP/drift_files_sorted.txt")"
if [ "$actual_drift" != "$expected_stable" ]; then
  fail ".github/workflows/ci.yml:$drift_line_no" "drift-check list '$(tr '\n' ' ' < "$TMP/drift_files_sorted.txt")' is not the four stable files 'CHANGELOG.md HOSTILE_TESTING.md MANIFESTO.md SECURITY.md'"
fi

for stable in CHANGELOG.md HOSTILE_TESTING.md MANIFESTO.md SECURITY.md; do
  if [ ! -f "$ROOT/docs-src/$stable" ]; then
    fail "docs-src/$stable:1" "stable documentation source is missing"
    continue
  fi
  if [ ! -f "$ROOT/$stable" ]; then
    fail "$stable:1" "generated root copy is missing"
    continue
  fi
  if ! cmp -s "$ROOT/docs-src/$stable" "$ROOT/$stable"; then
    fail "$stable:1" "docs-src/$stable and root $stable differ; run sbt docs"
  fi
done

end_inv "generated-copy consistency"

if [ "$FAIL_COUNT" -ne 0 ]; then
  echo "SUMMARY $FAIL_COUNT failure(s)"
  exit 1
fi
echo "SUMMARY all invariants passed"
exit 0
