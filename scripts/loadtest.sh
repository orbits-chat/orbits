#!/usr/bin/env bash
# Runs the 10k-connection load test against a fresh compose stack. Only Docker is required.
# Knobs (env): USERS RAMP_SECONDS WARMUP_SECONDS LOAD_SEED STEADY_SECONDS MESSAGE_INTERVAL_SECONDS READ_DEBOUNCE_SECONDS ORBITS_DB_POOL
set -euo pipefail
cd "$(dirname "$0")/.."
project=spaceload
mkdir -p "${GRADLE_CACHE:=$HOME/.cache/orbits-gradle}" build/loadtest

docker run --rm -u "$(id -u):$(id -g)" -e GRADLE_USER_HOME=/cache -v "$GRADLE_CACHE:/cache" -v "$PWD:/w" -w /w \
  gradle:9.9.4-jdk21 gradle --no-daemon -q :loadtest:installDist

./scripts/setup.sh >/dev/null
docker compose -p $project down -v >/dev/null 2>&1 || true
ORBITS_DB_POOL="${ORBITS_DB_POOL:-20}" docker compose -p $project up -d --build >/dev/null
trap 'kill $stats_pid 2>/dev/null || true; docker compose -p '$project' down -v >/dev/null 2>&1' EXIT
for i in $(seq 1 120); do curl -sf localhost:8080/health >/dev/null && break; sleep 1; done
curl -sf localhost:8080/health >/dev/null || { echo 'server did not start'; docker compose -p $project logs orbits | tail -20; exit 1; }

# Resource samples every 5s, for the summary below.
( while true; do docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' | grep $project; sleep 5; done ) \
  > build/loadtest/stats.txt & stats_pid=$!

docker run --rm --network ${project}_default --ulimit nofile=65536:65536 \
  -e DB_PASSWORD="$(grep '^ORBITS_DB_PASSWORD=' .env | cut -d= -f2-)" \
  -e USERS -e RAMP_SECONDS -e WARMUP_SECONDS -e LOAD_SEED -e STEADY_SECONDS -e MESSAGE_INTERVAL_SECONDS -e READ_DEBOUNCE_SECONDS \
  -e JAVA_OPTS="-Xmx6g" \
  -v "$PWD/loadtest/build/install/loadtest:/app:ro" eclipse-temurin:21-jre /app/bin/loadtest | tee build/loadtest/result.txt

echo; echo "==== peak resource use (5s samples) ===="
for svc in orbits postgres seaweedfs; do
  grep "${project}-${svc}-" build/loadtest/stats.txt | awk -v s=$svc '
    { cpu=$2; sub("%","",cpu); if (cpu+0>maxc) maxc=cpu+0; mem=$3; if (mem ~ /GiB/) {sub("GiB","",mem); mem*=1024} else {sub("MiB","",mem)}; if (mem+0>maxm) maxm=mem+0 }
    END { printf "%-10s cpu max %6.1f%% (of 1600%%)   mem max %7.0f MiB\n", s, maxc, maxm }'
done
