#!/usr/bin/env bash

set -euo pipefail

: "${MYSQL_SERVICE_ID:?Expected the GitHub Actions mysql service container}"
test ! -e target/junit || { echo "First-pass JUnit survived the checkout"; exit 1; }
docker inspect "$MYSQL_SERVICE_ID" | jq -e '.[0].HostConfig.Tmpfs | has("/var/lib/mysql")' >/dev/null
query() {
  docker exec "$MYSQL_SERVICE_ID" mysql --protocol=TCP -h127.0.0.1 -uroot -N -B mb_test -e "$1"
}

before=$(query 'SELECT @@server_uuid')
docker restart "$MYSQL_SERVICE_ID" >/dev/null
for _ in {1..90}; do
  if after=$(query 'SELECT @@server_uuid' 2>/dev/null); then
    test -n "$after" && test "$before" != "$after" || { echo "MySQL datadir was not reset"; exit 1; }
    test "$(query 'SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()')" = 0
    echo "Fresh MySQL datadir and empty mb_test verified"
    exit 0
  fi
  sleep 1
done
echo "Reset MySQL did not become ready" >&2
exit 1
