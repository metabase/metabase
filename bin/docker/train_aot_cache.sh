#!/bin/bash
# Build an AOT cache (JEP 483, 514, 515) for /app/metabase.jar at image build time. run_metabase.sh starts the
# JVM from the cache, which loads and links Metabase's classes from it instead of from the jar.
#
# A training run starts Metabase on a throwaway H2 app DB, waits until it is up, and stops it. The JVM records
# the classes it loaded, then a second step turns the recording into /app/metabase.aot. We don't use the
# single-step -XX:AOTCacheOutput: it forks the second JVM while the first still holds its heap, and in a 6 GB
# container that got the first one OOM-killed. Nothing from the run is left behind: the app DB, logs and
# extracted plugins are deleted with the work directory.
#
# Run it in the same image as the runtime, with the same JVM options (java_opts.sh), or the JVM won't use
# the cache.
set -euo pipefail

JAR=/app/metabase.jar
CACHE=/app/metabase.aot
# Under emulation (CI builds the arm64 image with QEMU) startup took about 5 minutes, against 15 s native.
STARTUP_TIMEOUT_SECONDS=1200

JAVA_OPTS=""
# shellcheck source=SCRIPTDIR/java_opts.sh
source "$(dirname "$0")/java_opts.sh"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

export MB_DB_TYPE=h2
export MB_DB_FILE="$work/metabase.db"
export MB_PLUGINS_DIR="$work/plugins"
export MB_JETTY_HOST=127.0.0.1
export MB_JETTY_PORT=3000
export MB_CHECK_FOR_UPDATES=false
export MB_ANON_TRACKING_ENABLED=false

# JAVA_OPTS is split into words on purpose, as in run_metabase.sh.
# shellcheck disable=SC2086
java $JAVA_OPTS -XX:AOTMode=record -XX:AOTConfiguration="$work/metabase.aotconf" -jar "$JAR" > "$work/train.log" 2>&1 &
pid=$!

started=false
for _ in $(seq 1 "$STARTUP_TIMEOUT_SECONDS"); do
    if grep -q "Metabase Initialization COMPLETE" "$work/train.log"; then
        started=true
        break
    fi
    kill -0 "$pid" 2>/dev/null || break
    sleep 1
done

if [ "$started" != "true" ]; then
    echo "Metabase did not start for AOT cache training. Last log lines:" >&2
    tail -n 50 "$work/train.log" >&2
    kill -KILL "$pid" 2>/dev/null || true
    exit 1
fi

# Serve a couple of requests so the classes the first page load needs are in the cache too.
curl -fsS -o /dev/null "http://127.0.0.1:3000/api/health"
curl -fsS -o /dev/null "http://127.0.0.1:3000/api/session/properties"

# The JVM writes the recording when it exits, so stop it cleanly.
kill -TERM "$pid"
wait "$pid" || true

if [ ! -s "$work/metabase.aotconf" ]; then
    echo "The AOT training run did not write a configuration. Last log lines:" >&2
    tail -n 50 "$work/train.log" >&2
    exit 1
fi

# shellcheck disable=SC2086
java $JAVA_OPTS -XX:AOTMode=create -XX:AOTConfiguration="$work/metabase.aotconf" -XX:AOTCache="$CACHE" -jar "$JAR"
chmod a+r "$CACHE"

# Fail the build if the JVM can't use the cache with the runtime options. AOTMode=on makes that an error.
# shellcheck disable=SC2086
java $JAVA_OPTS -XX:AOTMode=on -XX:AOTCache="$CACHE" -jar "$JAR" version > /dev/null
