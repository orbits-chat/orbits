#!/usr/bin/env bash
# Runs the test suite in Docker against a throwaway PostgreSQL and SeaweedFS (S3). Only Docker is required.
set -euo pipefail
cd "$(dirname "$0")/.."

net=orbits-test-$$
docker network create "$net" >/dev/null
cleanup() { docker rm -f "$net-pg" "$net-s3" >/dev/null 2>&1 || true; docker network rm "$net" >/dev/null 2>&1 || true; }
trap cleanup EXIT

docker run -d --name "$net-pg" --network "$net" \
  -e POSTGRES_USER=orbits -e POSTGRES_PASSWORD=orbits -e POSTGRES_DB=orbits postgres:17 >/dev/null
docker run -d --name "$net-s3" --network "$net" -v "$PWD/deploy/seaweedfs-s3.test.json:/etc/s3.json:ro" \
  chrislusf/seaweedfs:4.57 server -dir=/data -s3 -s3.config=/etc/s3.json -master.volumeSizeLimitMB=1024 >/dev/null
until docker exec "$net-pg" pg_isready -U orbits -d orbits -q; do sleep 0.5; done

mkdir -p "${GRADLE_CACHE:=$HOME/.cache/orbits-gradle}"
docker run --rm --network "$net" -u "$(id -u):$(id -g)" \
  -e GRADLE_USER_HOME=/cache -v "$GRADLE_CACHE:/cache" -v "$PWD:/w" -w /w \
  -e ORBITS_TEST_DB_URL="jdbc:postgresql://$net-pg:5432/orbits" \
  -e ORBITS_TEST_S3_ENDPOINT="http://$net-s3:8333" \
  gradle:9.9.4-jdk21 gradle --no-daemon -q test "$@"
