#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
  echo 'Usage: bash bin/build/compact-ee-parallel.sh OUTPUT_JAR (from repo root, JDK 25, output outside target)' >&2
  exit 2
fi
exec python3 bin/build/compact-ee-parallel.py "$1"
