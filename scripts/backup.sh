#!/usr/bin/env bash
# Backs up a docker compose deployment: PostgreSQL (pg_dump), the object storage (S3 sync) and .env.
# Usage: scripts/backup.sh [output-dir]       (default backups/<UTC timestamp>)
# The output contains every secret and every message: store it encrypted.
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; . ./.env; set +a
out="${1:-backups/$(date -u +%Y%m%dT%H%M%SZ)}"
mkdir -p "$out/s3"
network=$(docker inspect "$(docker compose ps -q seaweedfs)" -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}')

docker compose exec -T postgres pg_dump -U orbits -d orbits -Fc > "$out/postgres.dump"
docker run --rm --network "$network" -u "$(id -u):$(id -g)" -v "$PWD/$out/s3:/backup" \
  -e AWS_ACCESS_KEY_ID="$ORBITS_S3_ACCESS_KEY" -e AWS_SECRET_ACCESS_KEY="$ORBITS_S3_SECRET_KEY" -e HOME=/tmp \
  amazon/aws-cli --only-show-errors --endpoint-url http://seaweedfs:8333 s3 sync "s3://${ORBITS_S3_BUCKET:-orbits}" /backup
cp .env "$out/env"
echo "backup written to $out ($(du -sh "$out" | cut -f1))"
