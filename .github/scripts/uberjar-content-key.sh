#!/usr/bin/env bash
# Prints a content hash of the tracked files that can change the uberjar for an edition (`ee` or `oss`).
#
# Two commits with the same hash build the same uberjar apart from the commit hash and date in
# `version.properties`, so `uberjar.yml` reuses an existing JAR instead of building it again.
#
# Every tracked file counts unless excluded below, so a file this list misses only costs a rebuild.
# Only exclude paths that never enter the uberjar and never change how it is built.
set -euo pipefail

edition="${1:-}"
case "$edition" in
  ee|oss) ;;
  *)
    echo "Usage: $0 <ee|oss>" >&2
    exit 1
    ;;
esac

cd "$(git rev-parse --show-toplevel)"

{
  printf 'edition=%s\n' "$edition"

  git ls-files --stage -- . \
    ':(exclude)e2e' \
    ':(exclude)test' \
    ':(exclude)test_resources' \
    ':(exclude)test_modules' \
    ':(exclude)enterprise/backend/test' \
    ':(glob,exclude)modules/drivers/*/test/**' \
    ':(exclude)frontend/test' \
    ':(exclude)docs' \
    ':(exclude)dev' \
    ':(exclude)release' \
    ':(exclude).clj-kondo' \
    ':(exclude).storybook' \
    ':(exclude).claude' \
    ':(exclude).github' \
    ':(glob,exclude)**/*.unit.spec.*' \
    ':(glob,exclude)**/*.stories.*' \
    ':(glob,exclude)*.md'

  # Files under excluded directories that enter the uberjar or control how it is built:
  # - `.clj-kondo/config/modules/config.edn` is copied into the JAR as `resources/metabase/config/modules.edn`
  # - `dev/shadow` holds `shadow-cljs` release build hooks (`shadow-cljs.edn`)
  # - `docs/embedding/sdk/snippets` is imported into both EE and OSS frontend bundles (`rspack.main.config.js`)
  # - `.github` build workflow, setup actions, and key scripts decide how the JAR is built
  git ls-files --stage -- \
    .clj-kondo/config/modules/config.edn \
    dev/shadow \
    docs/embedding/sdk/snippets \
    .github/workflows/uberjar.yml \
    .github/actions/prepare-frontend \
    .github/actions/prepare-backend \
    .github/actions/prepare-node-bun \
    .github/scripts/cache-keys.sh \
    .github/scripts/uberjar-content-key.sh

  # EE uberjars bundle Markdown files from `docs/` (excluding `node_modules/`), see `build.bundled-docs`.
  if [ "$edition" = "ee" ]; then
    git ls-files --stage -- \
      ':(glob)docs/**/*.md' \
      ':(glob,exclude)docs/**/node_modules/**'
  fi
} | if command -v sha256sum >/dev/null 2>&1; then
  sha256sum | cut -d ' ' -f 1
else
  shasum -a 256 | cut -d ' ' -f 1
fi
