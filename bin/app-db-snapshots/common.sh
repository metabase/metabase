#!/usr/bin/env bash
snapshot_root() {
  cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd
}

cache_dir() {
  printf '%s\n' "${MB_APP_DB_SNAPSHOT_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/metabase/app-db-snapshots}"
}

die() {
  echo "$*" >&2
  exit 1
}

checksum() {
  if command -v sha256sum > /dev/null; then
    sha256sum | cut -d ' ' -f 1
  else
    shasum -a 256 | cut -d ' ' -f 1
  fi
}

object_key() {
  local name=$1 digest=$2
  [[ $name =~ ^v[0-9]+/[a-z0-9_]+\.sql$ && $digest =~ ^[0-9a-f]{64}$ ]] || die "Invalid snapshot pin: $digest $name"
  printf 'app-db-snapshots/%s/%s/%s.gz\n' "${name%/*}" "$digest" "${name##*/}"
}
