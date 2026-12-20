# shellcheck shell=bash
# JVM options for Metabase in Docker. run_metabase.sh sources this to start Metabase, and
# train_aot_cache.sh sources it to build the AOT cache at image build time.
#
# The JVM uses an AOT cache only if the module options (--add-opens, --enable-native-access and so on)
# are the same as when the cache was made. Otherwise it logs "Unable to map shared spaces" and starts
# without the cache. Add options here, not in one of the scripts, so that both runs use them.

JAVA_OPTS="${JAVA_OPTS} -XX:+IgnoreUnrecognizedVMOptions"
JAVA_OPTS="${JAVA_OPTS} -Dfile.encoding=UTF-8"
JAVA_OPTS="${JAVA_OPTS} -Dlogfile.path=target/log"
JAVA_OPTS="${JAVA_OPTS} -XX:+CrashOnOutOfMemoryError"
JAVA_OPTS="${JAVA_OPTS} -server"
JAVA_OPTS="${JAVA_OPTS} --add-opens java.base/java.nio=ALL-UNNAMED"
# CVE-2026-114938 mitigation
JAVA_OPTS="${JAVA_OPTS} -XX:-UseBASE64Intrinsics"
# Truffle (GraalJS/GraalPy) loads a native library; JDK 25+ warns and future JDKs
# will block it unless native access is enabled
JAVA_OPTS="${JAVA_OPTS} --enable-native-access=ALL-UNNAMED"
