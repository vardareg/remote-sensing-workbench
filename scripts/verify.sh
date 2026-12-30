#!/usr/bin/env bash
# Use an ephemeral PostGIS database and a fresh, private artifact directory.
set -euo pipefail
cd "$(dirname "$0")/.."
export IYTE_ARTIFACT_ROOT
IYTE_ARTIFACT_ROOT=$(mktemp -d)
export IYTE_DB_USER=iyte
export IYTE_DB_PASSWORD
IYTE_DB_PASSWORD=$(node -p 'crypto.randomUUID()')
export POSTGRES_PASSWORD="$IYTE_DB_PASSWORD"
db=$(docker run -d --rm --tmpfs /var/lib/postgresql/data -p 127.0.0.1::5432 \
  -e POSTGRES_DB=verification -e POSTGRES_USER=iyte -e POSTGRES_PASSWORD \
  postgis/postgis:17-3.5-alpine)
finish() {
  docker stop "$db" >/dev/null
  echo "Test files retained at $IYTE_ARTIFACT_ROOT"
}
trap finish EXIT
endpoint=$(docker port "$db" 5432/tcp)
[[ "$endpoint" =~ ^127\.0\.0\.1:[0-9]+$ ]]
export IYTE_DB_URL="jdbc:postgresql://$endpoint/verification"
for attempt in {1..60}; do
  if docker exec "$db" pg_isready -h 127.0.0.1 -U iyte -d verification >/dev/null; then break; fi
  sleep 1
done
docker exec "$db" pg_isready -h 127.0.0.1 -U iyte -d verification
for variable in ${!SPRING_@} ${!SERVER_@} ${!IYTE_EXECUTION_@} ${!IYTE_MOCK_@} IYTE_ARTIFACTS_ROOT; do
  unset "$variable"
done
export SPRING_CONFIG_LOCATION=classpath:/
(cd backend && ./mvnw --batch-mode --no-transfer-progress "$@" clean verify)
(cd frontend && npm ci && npm run lint && npm test && npm run build)
