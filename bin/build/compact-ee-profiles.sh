#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 2 || $# -gt 3 || $1 != /* || $2 != /* || ! -f $1 || ! -d $2 || -n $(ls -A -- "$2") ]] ||
   [[ $# -eq 3 && ( $3 != /* || ! -f $3 ) ]]; then
  echo 'Usage: bash bin/build/compact-ee-profiles.sh STOCK WORKDIR [STAGED_CONTROL] (absolute paths; empty workdir; JDK 25)' >&2
  exit 2
fi

stock=$1
work=$2
shift 2
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."

TIMEFORMAT='Compact EE profiles dependency classpath resolution: %3R s'
time clojure -Srepro -Spath -A:ee:drivers > "$work/classpath"
mkdir -- "$work/classes"
TIMEFORMAT='Compact EE profiles javac: %3R s'
time javac -cp "$stock" -d "$work/classes" bin/build/CompactEe.java
classpath=$(<"$work/classpath")

for profile in medium medium-fast medium-lean; do
  echo "### Compact EE profile: $profile"
  candidate="$work/$profile"
  mkdir -- "$candidate"
  cp -- "$work/classpath" "$candidate/classpath"
  touch -- "$candidate/stock-ready"
  COMPACT_PROFILE="$profile" java -Djava.io.tmpdir="$candidate" --enable-native-access=ALL-UNNAMED \
    -cp "$work/classes:$classpath" CompactEe stage "$stock" "$candidate" "$work/classes"
  rm -- "$candidate/dependencies.zst"
done

python3 bin/build/compact-ee-benchmark.py --profiles "$stock" "$work" "$@"
