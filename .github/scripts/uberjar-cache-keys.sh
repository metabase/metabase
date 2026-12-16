#!/usr/bin/env bash
# Content-addressed cache specs for uberjar build stages (translations, CLJS release, frontend bundles, AOT classes).
# Kept separate from cache-keys.sh so non-uberjar jobs do not hash the source tree.
#
# Emits `name=value` lines in $GITHUB_OUTPUT format, or prints one named output when passed an argument:
#
#   MB_EDITION=ee .github/scripts/uberjar-cache-keys.sh
#   MB_EDITION=ee .github/scripts/uberjar-cache-keys.sh frontend-key

set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

OS="${RUNNER_OS:-$(uname -s)}"
[ "$OS" = "Darwin" ] && OS="macOS"

EDITION="${MB_EDITION:-}"
case "$EDITION" in
  ee|oss) ;;
  *)
    echo "::error::uberjar-cache-keys.sh: MB_EDITION must be 'ee' or 'oss', got '$EDITION'" >&2
    exit 1
    ;;
esac

JAVA_VERSION="${JAVA_VERSION:-25}"
NODE_VERSION="${NODE_VERSION:-22}"
EMIT_BUNDLE_STATS="${EMIT_BUNDLE_STATS:-false}"
INSTRUMENT_COVERAGE="${INSTRUMENT_COVERAGE:-false}"
CLOJURE_VERSION="$(.github/scripts/cache-keys.sh clojure-version)"

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$@" | cut -d' ' -f1
  else
    shasum -a 256 "$@" | cut -d' ' -f1
  fi
}

# Hash tracked git index entries for one or more pathspecs. Fails loudly if nothing matches.
tree_hash() {
  local listing
  listing="$(git ls-files --stage -- "$@")"
  if [ -z "$listing" ]; then
    echo "::error::uberjar-cache-keys.sh: no tracked files matched: $*" >&2
    exit 1
  fi
  printf '%s\n' "$listing" | sha256
}

lockfile_entry() {
  local pkg="$1" lines matches
  lines="$(sed -n "/^ *\"$pkg\": \\[\"$pkg@/p" bun.lock)"
  matches="$(printf '%s\n' "$lines" | grep -c . || true)"
  if [ "$matches" != "1" ]; then
    echo "::error::uberjar-cache-keys.sh: expected exactly one resolved $pkg entry in bun.lock, found $matches" >&2
    exit 1
  fi
  printf '%s\n' "$lines"
}

SELF_HASH="$(sha256 .github/scripts/uberjar-cache-keys.sh)"
SHADOW_CLJS_ENTRY="$(lockfile_entry shadow-cljs)"

TRANSLATIONS_HASH="$({
  printf 'self=%s\n' "$SELF_HASH"
  tree_hash \
    locales/translations.pin \
    bin/i18n \
    bin/build/src/i18n \
    bin/build/src/metabuild_common \
    deps.edn
} | sha256)"

CLJS_RELEASE_HASH="$({
  printf 'self=%s\njava=%s\nclojure=%s\nshadow=%s\n' \
    "$SELF_HASH" "$JAVA_VERSION" "$CLOJURE_VERSION" "$SHADOW_CLJS_ENTRY"
  tree_hash \
    shadow-cljs.edn \
    deps.edn \
    resources/data_readers.clj \
    dev/shadow \
    ':(glob)src/**/*.cljs' \
    ':(glob)src/**/*.cljc' \
    src/metabase/classloader \
    src/metabase/config \
    src/metabase/legacy_mbql/schema \
    src/metabase/lib \
    src/metabase/util
} | sha256)"

FRONTEND_PATHSPECS=(
  frontend
  ':(exclude)frontend/test'
  ':(glob,exclude)**/*.unit.spec.*'
  ':(glob,exclude)**/*.stories.*'
  resources/frontend_client
  docs/embedding/sdk/snippets
  patches
  package.json
  bun.lock
  postcss.config.js
  babel.config.json
  ':(glob)rspack*.js'
  ':(glob)tsconfig*.json'
  bin/build/src/build.clj
)
if [ "$EDITION" = "ee" ]; then
  FRONTEND_PATHSPECS+=(enterprise/frontend)
fi

FRONTEND_HASH="$({
  printf 'self=%s\nedition=%s\nnode=%s\nstats=%s\ncov=%s\ntranslations=%s\ncljs=%s\n' \
    "$SELF_HASH" "$EDITION" "$NODE_VERSION" "$EMIT_BUNDLE_STATS" "$INSTRUMENT_COVERAGE" \
    "$TRANSLATIONS_HASH" "$CLJS_RELEASE_HASH"
  tree_hash "${FRONTEND_PATHSPECS[@]}"
} | sha256)"

CLASSES_PATHSPECS=(
  deps.edn
  resources/data_readers.clj
  src
  modules/drivers
  ':(glob,exclude)modules/drivers/*/test/**'
  bin/build/src/build/uberjar.clj
)
if [ "$EDITION" = "ee" ]; then
  CLASSES_PATHSPECS+=(enterprise/backend/src)
fi

CLASSES_HASH="$({
  printf 'self=%s\nedition=%s\njava=%s\nclojure=%s\n' \
    "$SELF_HASH" "$EDITION" "$JAVA_VERSION" "$CLOJURE_VERSION"
  tree_hash "${CLASSES_PATHSPECS[@]}"
} | sha256)"

emit_multiline() {
  local name="$1"
  shift
  printf '%s<<UBERJAR_CACHE_KEYS_EOF\n' "$name"
  printf '%s\n' "$@"
  printf 'UBERJAR_CACHE_KEYS_EOF\n'
}

spec() {
  emit_multiline translations-path \
    resources/locales.clj \
    resources/i18n \
    resources/frontend_client/app/locales
  echo "translations-key=uberjar-translations-$OS-$TRANSLATIONS_HASH"
  echo "translations-prune-prefix=uberjar-translations-$OS-"

  echo "cljs-release-path=target/cljs_release"
  echo "cljs-release-key=uberjar-cljs-release-$OS-$CLJS_RELEASE_HASH"
  echo "cljs-release-prune-prefix=uberjar-cljs-release-$OS-"

  local frontend_paths=(
    resources/frontend_client/app/dist
    resources/frontend_client/app/embed.js
    resources/frontend_client/app/embed.js.br
    resources/frontend_client/app/embed.js.gz
    resources/frontend_client/index.html
    resources/frontend_client/public.html
    resources/frontend_client/embed.html
    resources/frontend_client/embed-sdk.html
    resources/frontend_client/embed-mcp.html
  )
  if [ "$EDITION" = "ee" ]; then
    frontend_paths+=(
      resources/frontend_client/app/embedding-sdk
      resources/frontend_client/data-app.html
    )
  fi
  if [ "$EMIT_BUNDLE_STATS" = "true" ]; then
    frontend_paths+=(target/bundle-stats)
  fi
  emit_multiline frontend-path "${frontend_paths[@]}"
  echo "frontend-key=uberjar-frontend-$OS-$EDITION-$FRONTEND_HASH"
  echo "frontend-prune-prefix=uberjar-frontend-$OS-$EDITION-"

  echo "classes-path=target/classes"
  echo "classes-key=uberjar-classes-$OS-$EDITION-$CLASSES_HASH"
  echo "classes-prune-prefix=uberjar-classes-$OS-$EDITION-"
}

query() {
  local want="$1" line delim found=0 in_block=0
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
$(spec)
EOF
  if [ "$found" = 0 ]; then
    echo "::error::uberjar-cache-keys.sh: no output named '$want'" >&2
    exit 1
  fi
}

if [ "$#" -eq 0 ]; then
  spec
else
  query "$1"
fi
