#!/usr/bin/env bash
# Restores a backup made by scripts/backup.sh into the running docker compose deployment, replacing its data.
# Usage: scripts/restore.sh <backup-dir>
# The deployment must use the same secrets as the backup (copy <backup-dir>/env to .env before `docker compose up`).
set -euo pipefail
cd "$(dirname "$0")/.."
backup="${1:?usage: scripts/restore.sh <backup-dir>}"
set -a; . ./.env; set +a
network=$(docker inspect "$(docker compose ps -q seaweedfs)" -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}')
bucket="${ORBITS_S3_BUCKET:-orbits}"

docker compose stop orbits
docker compose exec -T postgres pg_restore -U orbits -d orbits --clean --if-exists --no-owner < "$backup/postgres.dump"
aws() {
  docker run --rm --network "$network" -v "$PWD/$backup/s3:/backup:ro" \
    -e AWS_ACCESS_KEY_ID="$ORBITS_S3_ACCESS_KEY" -e AWS_SECRET_ACCESS_KEY="$ORBITS_S3_SECRET_KEY" -e HOME=/tmp \
    amazon/aws-cli --only-show-errors --endpoint-url http://seaweedfs:8333 "$@"
}
aws s3 mb "s3://$bucket" 2>/dev/null || true
aws s3 sync /backup "s3://$bucket"
docker compose start orbits
echo "restored $backup"
