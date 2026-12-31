#!/usr/bin/env bash
# Single definition of every CI dependency cache: what it holds, what identifies it, what it falls back to.
#
# A GitHub cache entry is identified by its key, a hash of the declared path list, and the ref that saved
# it. A step declaring a different path list than the one a cache was saved with computes a different
# identity and can never match it, whatever its key says. So paths and keys are emitted together here and
# every cache step takes both from this script.
#
# Emits `name=value` lines in $GITHUB_OUTPUT format:
#
#   .github/scripts/cache-keys.sh >> "$GITHUB_OUTPUT"
#   .github/scripts/cache-keys.sh --cljs >> "$GITHUB_OUTPUT"
#   .github/scripts/cache-keys.sh --static-viz [--edition ee|oss] >> "$GITHUB_OUTPUT"
#
# Run it with no redirect to see a scheme, or pass one name to print a single value:
#
#   .github/scripts/cache-keys.sh
#   .github/scripts/cache-keys.sh m2-key
#   .github/scripts/cache-keys.sh --cljs cljs-release-key
#
# Completeness guards verify build outputs only read files covered by these keys:
#
#   .github/scripts/cache-keys.sh --verify-cljs-ana .shadow-cljs/builds/app/release/ana
#   .github/scripts/cache-keys.sh --verify-static-viz-manifest .github/static-viz-sources.yaml
#
# Hashes are computed here rather than with GitHub's hashFiles() so that a local run and a CI run of the
# same commit produce the same keys, and so that an empty match can fail loudly - a hashFiles() call that
# matches nothing silently yields "", collapsing the key onto its own restore prefix and pointing every
# dependency set at one entry.

set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

OS="${RUNNER_OS:-$(uname -s)}"
[ "$OS" = "Darwin" ] && OS="macOS"

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum | cut -d' ' -f1
  else
    shasum -a 256 | cut -d' ' -f1
  fi
}

# Digest of a set of files: hash each one, then hash the concatenation, so the result depends on every
# file's contents and on which files exist.
digest() {
  local f
  if [ "$#" -eq 0 ]; then
    echo "::error::cache-keys.sh: no files matched; refusing to emit a key that would collide across dependency sets" >&2
    exit 1
  fi
  for f in "$@"; do
    [ -f "$f" ] || { echo "::error::cache-keys.sh: $f does not exist" >&2; exit 1; }
    sha256 < "$f"
  done | sha256
}

shopt -s nullglob
DEPS_FILES=(deps.edn
            bb.edn
            bin/lint-migrations-file/deps.edn
            bin/load-namespaces/deps.edn
            modules/drivers/deps.edn
            modules/drivers/*/deps.edn)
shopt -u nullglob

DEPS_HASH="$(digest "${DEPS_FILES[@]}")"
LOCK_HASH="$(digest bun.lock)"

# Reading a version out of a lockfile with a regex is only safe while exactly one line matches. Insist
# on that rather than taking the first of several: a second match means the format moved under us, and
# picking one at random would key the cache under a version it is not.
read_lock_version() {
  local pkg="$1" versions matches
  versions="$(sed -n "s/.*\"${pkg}\": \\[\"${pkg}@\\([^\"]*\\)\".*/\\1/p" bun.lock)"
  matches="$(printf '%s\n' "$versions" | grep -c . || true)"
  if [ "$matches" != "1" ]; then
    echo "::error::cache-keys.sh: expected exactly one resolved ${pkg} version in bun.lock, found ${matches}" >&2
    exit 1
  fi
  printf '%s' "$versions"
}

# The Cypress binary depends on the Cypress version alone, so keying it on the whole lockfile would
# throw away a 200MB download every time any frontend dependency moved.
CYPRESS_VERSION="$(read_lock_version cypress)"

# Hash a newline-separated list of repo-relative files (both paths and contents) in one batched pass.
hash_file_list() {
  local files="$1"
  if [ -z "$files" ]; then
    echo "::error::cache-keys.sh: no files matched; refusing to emit an empty cache key" >&2
    exit 1
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    printf '%s\n' "$files" | tr '\n' '\0' | xargs -0 sha256sum | sha256
  else
    printf '%s\n' "$files" | tr '\n' '\0' | xargs -0 shasum -a 256 | sha256
  fi
}

# CLJS :app release inputs: all .cljs/.cljc sources, the 5 src/ directories containing JVM macros
# read during CLJS compilation, dev/shadow build hooks (excluding *_test.clj), and build config.
# Verified against .shadow-cljs/builds/app/release/ana via --verify-cljs-ana on every build.
cljs_input_files() {
  git ls-files -- \
    shadow-cljs.edn \
    deps.edn \
    resources/data_readers.clj \
    dev/shadow \
    ':(glob)src/**/*.cljs' \
    ':(glob)src/**/*.cljc' \
    ':(glob)src/metabase/classloader/**/*.clj' \
    ':(glob)src/metabase/config/**/*.clj' \
    ':(glob)src/metabase/legacy_mbql/**/*.clj' \
    ':(glob)src/metabase/lib/**/*.clj' \
    ':(glob)src/metabase/util/**/*.clj' \
    | grep -v '_test\.clj$' \
    | LC_ALL=C sort -u
}

# Non-test frontend inputs plus build config and patches (which patch bundled echarts).
# Verified against .github/static-viz-sources.yaml via --verify-static-viz-manifest on every build.
static_viz_input_files() {
  git ls-files -- \
    rspack.static-viz.config.js \
    package.json \
    bun.lock \
    .nvmrc \
    patches \
    frontend/build/shared \
    frontend/src \
    enterprise/frontend/src \
    | grep -Ev '(\.(unit|cy|tz|leak)\.spec\.|\.stories\.|/__mocks__/|/__support__/|/test/|/tests/)' \
    | LC_ALL=C sort -u
}

CLJS_CACHE_SCHEMA="v1"
STATIC_VIZ_CACHE_SCHEMA="v1"

compute_cljs_digest() {
  local shadow_version java_version files_hash
  shadow_version="$(read_lock_version shadow-cljs)"
  java_version="${JAVA_VERSION:-25}"
  files_hash="$(hash_file_list "$(cljs_input_files)")"
  printf 'schema:%s\nshadow-cljs:%s\nclojure:%s\njava:%s\nfiles:%s\n' \
    "$CLJS_CACHE_SCHEMA" "$shadow_version" "$CLOJURE_VERSION" "$java_version" "$files_hash" | sha256
}

cljs_spec() {
  local digest prefix
  digest="$(compute_cljs_digest)"
  prefix="cljs-release-$OS-$CLJS_CACHE_SCHEMA-"
  echo "cljs-release-path=target/cljs_release"
  echo "cljs-release-key=${prefix}${digest}"
  echo "cljs-release-prefix=$prefix"
}

static_viz_spec() {
  local edition="${1:-}" cljs_digest cljs_prefix sv_files_hash sv_base ee_digest oss_digest ee_prefix oss_prefix
  cljs_digest="$(compute_cljs_digest)"
  cljs_prefix="cljs-release-$OS-$CLJS_CACHE_SCHEMA-"
  sv_files_hash="$(hash_file_list "$(static_viz_input_files)")"
  sv_base="$(printf 'schema:%s\ncljs:%s\nfiles:%s\n' "$STATIC_VIZ_CACHE_SCHEMA" "$cljs_digest" "$sv_files_hash" | sha256)"
  ee_digest="$(printf 'edition:ee\n%s\n' "$sv_base" | sha256)"
  oss_digest="$(printf 'edition:oss\n%s\n' "$sv_base" | sha256)"
  ee_prefix="static-viz-ee-$OS-$STATIC_VIZ_CACHE_SCHEMA-"
  oss_prefix="static-viz-oss-$OS-$STATIC_VIZ_CACHE_SCHEMA-"

  emit_multiline static-viz-path 'resources/frontend_client/app/dist' '.github/static-viz-sources.yaml'
  echo "static-viz-ee-key=${ee_prefix}${ee_digest}"
  echo "static-viz-ee-prefix=$ee_prefix"
  echo "static-viz-oss-key=${oss_prefix}${oss_digest}"
  echo "static-viz-oss-prefix=$oss_prefix"
  if [ "$edition" = "ee" ]; then
    echo "static-viz-key=${ee_prefix}${ee_digest}"
    echo "static-viz-prefix=$ee_prefix"
  elif [ "$edition" = "oss" ]; then
    echo "static-viz-key=${oss_prefix}${oss_digest}"
    echo "static-viz-prefix=$oss_prefix"
  elif [ -n "$edition" ]; then
    echo "::error::cache-keys.sh: invalid --edition '$edition' (expected ee or oss)" >&2
    exit 1
  fi
  echo "cljs-release-path=target/cljs_release"
  echo "cljs-release-key=${cljs_prefix}${cljs_digest}"
  echo "cljs-release-prefix=$cljs_prefix"
}

verify_cljs_ana() {
  local ana_dir="$1"
  cljs_input_files | node -e '
const fs = require("node:fs");
const path = require("node:path");
const anaDir = path.resolve(process.argv[1]);
if (!fs.existsSync(anaDir)) {
  console.error(`::error::cache-keys.sh: analyzer directory does not exist: ${process.argv[1]}`);
  process.exit(1);
}
const covered = new Set(fs.readFileSync(0, "utf8").trim().split("\n").filter(Boolean));
const rootPrefix = `${process.cwd().split("\\").join("/")}/`;
const actual = new Set();
let transitCount = 0;
function walk(dir) {
  for (const e of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, e.name);
    if (e.isDirectory()) { walk(full); continue; }
    if (!e.name.endsWith(".cache.transit.json")) continue;
    transitCount++;
    const relSrc = path.relative(anaDir, full).split("\\").join("/").replace(/\.cache\.transit\.json$/, "");
    for (const srcDir of ["src", "dev/shadow", "resources"]) {
      const candidate = `${srcDir}/${relSrc}`;
      if (fs.existsSync(candidate)) actual.add(candidate);
    }
    const parsed = JSON.parse(fs.readFileSync(full, "utf8"));
    if (Array.isArray(parsed) && parsed[0] === "^ ") {
      for (let i = 1; i + 1 < parsed.length; i += 2) {
        if (parsed[i] !== "~:clj-info") continue;
        const info = parsed[i + 1];
        if (!Array.isArray(info) || info[0] !== "^ ") continue;
        for (let j = 1; j + 1 < info.length; j += 2) {
          const url = info[j];
          if (typeof url === "string" && url.startsWith("file:")) {
            const fp = decodeURIComponent(url.slice(5));
            if (fp.startsWith(rootPrefix)) {
              const rel = fp.slice(rootPrefix.length);
              if (fs.existsSync(rel)) actual.add(rel);
            }
          }
        }
      }
    }
  }
}
walk(anaDir);
if (transitCount === 0) {
  console.error(`::error::cache-keys.sh: no analyzer cache files found in ${process.argv[1]}`);
  process.exit(1);
}
const missing = [...actual].filter((f) => !covered.has(f)).sort();
if (missing.length > 0) {
  console.error(`::error::cache-keys.sh: ${missing.length} shadow-cljs input(s) missing from cljs_input_files:`);
  for (const f of missing) console.error(`  ${f}`);
  process.exit(1);
}
console.log(`Verified CLJS cache key covers all ${actual.size} shadow-cljs repo inputs (${covered.size} hashed).`);
' "$ana_dir"
}

verify_static_viz_manifest() {
  local manifest="$1"
  static_viz_input_files | node -e '
const fs = require("node:fs");
const manifestPath = process.argv[1];
if (!fs.existsSync(manifestPath)) {
  console.error(`::error::cache-keys.sh: manifest does not exist: ${manifestPath}`);
  process.exit(1);
}
const covered = new Set(fs.readFileSync(0, "utf8").trim().split("\n").filter(Boolean));
const lines = fs.readFileSync(manifestPath, "utf8").split(/\r?\n/);
const entries = [];
let inList = false;
for (let i = 0; i < lines.length; i++) {
  const line = lines[i];
  if (/^static_viz\s*:/.test(line)) { inList = true; continue; }
  if (!inList) continue;
  if (/^\S/.test(line) && line.trim() !== "") break;
  const m = line.match(/^\s*-\s+(.*)$/);
  if (!m) continue;
  const raw = m[1].trim();
  if (raw === ">-" || raw === ">") {
    const parts = [];
    while (i + 1 < lines.length && /^\s{4,}\S/.test(lines[i + 1])) {
      i++;
      parts.push(lines[i].trim());
    }
    if (parts.length > 0) entries.push(parts.join(" "));
  } else if (raw.length > 0) {
    entries.push(raw.replace(/^[\x27"]|[\x27"]$/g, ""));
  }
}
if (entries.length === 0) {
  console.error(`::error::cache-keys.sh: manifest contains no static_viz entries: ${manifestPath}`);
  process.exit(1);
}
const missing = [];
let checked = 0;
for (const entry of entries) {
  if (entry.startsWith("target/") || entry.startsWith("/")) continue;
  checked++;
  if (!covered.has(entry)) missing.push(entry);
}
if (missing.length > 0) {
  console.error(`::error::cache-keys.sh: ${missing.length} file(s) from ${manifestPath} missing from static_viz_input_files:`);
  for (const f of missing) console.error(`  ${f}`);
  process.exit(1);
}
console.log(`Verified static-viz cache key covers all ${checked} manifest repo files.`);
' "$manifest"
}

# The Clojure CLI version CI installs. It lives here rather than in prepare-backend so that the version
# and the key that identifies its cache entry cannot drift apart.
CLOJURE_VERSION="1.12.0.1488"

emit_multiline() {
  local name="$1"; shift
  printf '%s<<CACHE_KEYS_EOF\n' "$name"
  printf '%s\n' "$@"
  printf 'CACHE_KEYS_EOF\n'
}

# Paths under the home directory are emitted absolute rather than as `~/...`. actions/cache would expand
# a tilde, but a shell assigning one of these to a variable would not, and would go on to create a
# directory named `~`. Paths inside the checkout stay relative; actions/cache resolves those against the
# workspace.
spec() {
  emit_multiline m2-path "$HOME/.m2" "$HOME/.gitlibs" "$HOME/.deps.clj" 'bin/bb'
  echo "m2-key=M2-$OS-$DEPS_HASH"
  echo "m2-restore-key=M2-$OS-"

  # Pinned rather than discovered via `bun pm cache` so that the path is known before bun is installed;
  # prepare-frontend exports BUN_INSTALL_CACHE_DIR to match and fails if bun disagrees.
  echo "bun-store-path=$HOME/.bun/install/cache"
  echo "bun-store-key=bun-store-$OS-$LOCK_HASH"
  echo "bun-store-restore-key=bun-store-$OS-"

  # No restore-key: an entry from another version installs a working `clojure` of the wrong version, and
  # the freshness check in prepare-backend - running the binary - would accept it.
  #
  # The installer bakes this prefix into the clj/clojure shims, so the tree only works when restored to
  # the same absolute path it was built at; prepare-backend reinstalls when it is not.
  echo "clojure-path=$HOME/.clojure-cli"
  echo "clojure-key=clojure-cli-$OS-$CLOJURE_VERSION"
  echo "clojure-version=$CLOJURE_VERSION"

  echo "cypress-path=$HOME/.cache/Cypress"
  echo "cypress-key=cypress-$OS-$CYPRESS_VERSION"
  echo "cypress-restore-key=cypress-$OS-"
}

# Print one output's value, including the multiline form, and fail on a name that does not exist. A
# caller that silently received "" would go on to build a key with a hole in it.
query() {
  local want="$1" output="$2" line delim found=0 in_block=0
  while IFS= read -r line; do
    if [ "$in_block" = 1 ]; then
      if [ "$line" = "$delim" ]; then
        in_block=0
      else
        printf '%s\n' "$line"
      fi
      continue
    fi
    case "$line" in
      "$want="*)
        printf '%s\n' "${line#*=}"
        found=1
        ;;
      "$want<<"*)
        delim="${line#*<<}"
        in_block=1
        found=1
        ;;
    esac
  done <<EOF
$output
EOF
  if [ "$found" = 0 ]; then
    echo "::error::cache-keys.sh: no output named '$want'" >&2
    exit 1
  fi
}

case "${1:-}" in
  "")
    spec
    ;;
  --cljs)
    shift
    if [ "$#" -eq 0 ]; then
      cljs_spec
    else
      query "$1" "$(cljs_spec)"
    fi
    ;;
  --static-viz)
    shift
    edition=""
    if [ "${1:-}" = "--edition" ]; then
      [ "$#" -ge 2 ] || { echo "::error::cache-keys.sh: --edition requires a value" >&2; exit 1; }
      edition="$2"
      shift 2
    fi
    if [ "$#" -eq 0 ]; then
      static_viz_spec "$edition"
    else
      query "$1" "$(static_viz_spec "$edition")"
    fi
    ;;
  --verify-cljs-ana)
    [ "$#" -eq 2 ] || { echo "::error::cache-keys.sh: --verify-cljs-ana requires a directory" >&2; exit 1; }
    verify_cljs_ana "$2"
    ;;
  --verify-static-viz-manifest)
    [ "$#" -eq 2 ] || { echo "::error::cache-keys.sh: --verify-static-viz-manifest requires a file path" >&2; exit 1; }
    verify_static_viz_manifest "$2"
    ;;
  *)
    query "$1" "$(spec)"
    ;;
esac
