#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 ]]; then
  echo 'Usage: [COMPACT_LAZY=true] bash bin/build/compact-ee.sh INPUT_JAR OUTPUT_JAR (JDK 25; output must not exist)' >&2
  exit 2
fi

src=$(dirname -- "${BASH_SOURCE[0]}")/CompactEe.java
classes=$(mktemp -d)
trap 'rm -rf -- "$classes"' EXIT
javac -cp "$1" -d "$classes" "$src"
java --enable-native-access=ALL-UNNAMED -cp "$classes:$1" CompactEe pack "$1" "$2" "$classes"
