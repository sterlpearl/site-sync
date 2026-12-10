#!/usr/bin/env bash
# The intake eval against intake-kotlin (SPEC 6.9, M8.7.5). Starts the Kotlin service on a fresh
# pgvector container at INTAKE_AUTO_ACCEPT_THRESHOLD=0, as the eval needs, runs
# `npm run eval -- --url ... --label kotlin` against it, then stops both. Extra arguments go to the
# runner (--limit 5, --cases ..., --update-baseline).
#
# INTAKE_LLM picks the service's model: anthropic (default; real calls that cost money, with
# ANTHROPIC_API_KEY from the environment or .env) or fake (free, to check the plumbing). The gates
# judge INTAKE_AUTO_ACCEPT_THRESHOLD (default 0.90), as for the TypeScript run.
# Needs Docker, JDK 25 (JAVA_HOME, else java on the PATH) and Node 24.
# Exits with the runner's status: 1 if a gate fails.
set -euo pipefail
cd "$(dirname "$0")/.."

llm=${INTAKE_LLM:-anthropic}
operator_port=${EVAL_OPERATOR_PORT:-3100}
site_port=${EVAL_SITE_PORT:-3101}
log() { printf '[eval-kotlin %s] %s\n' "$(date +%H:%M:%S)" "$*" >&2; }

# The key, if the environment lacks it, from .env, without printing it.
if [[ $llm == anthropic && -z ${ANTHROPIC_API_KEY:-} && -f .env ]]; then
  ANTHROPIC_API_KEY=$(sed -n 's/^ANTHROPIC_API_KEY=//p' .env | tail -n 1)
  export ANTHROPIC_API_KEY
fi
if [[ $llm == anthropic && -z ${ANTHROPIC_API_KEY:-} ]]; then
  echo "ANTHROPIC_API_KEY isn't set; without it every line goes to review. Use INTAKE_LLM=fake for a free check." >&2
  exit 2
fi

container=""
service_pid=""
# Never changes the exit status: the service dies of the SIGTERM sent here, so its wait returns 143.
cleanup() {
  set +e
  if [[ -n $service_pid ]]; then kill "$service_pid" 2>/dev/null; wait "$service_pid" 2>/dev/null; fi
  if [[ -n $container ]]; then docker rm -f "$container" >/dev/null 2>&1; fi
}
trap cleanup EXIT

log "Building intake-kotlin and its embedding model"
./gradlew --quiet --console=plain :intake-kotlin:shadowJar :intake-kotlin:downloadEmbeddingModel

log "Starting a fresh pgvector database"
password=$(openssl rand -hex 16)
container=$(docker run -d --rm -e POSTGRES_DB=eval -e POSTGRES_USER=eval -e POSTGRES_PASSWORD="$password" \
  -p 127.0.0.1::5432 pgvector/pgvector:pg16)
db_port=$(docker port "$container" 5432/tcp | head -n 1 | sed 's/.*://')
for _ in $(seq 60); do
  docker exec "$container" pg_isready -U eval -d eval >/dev/null 2>&1 && break
  sleep 1
done

log "Starting intake-kotlin on 127.0.0.1:$operator_port (INTAKE_LLM=$llm, threshold 0)"
DATABASE_URL="jdbc:postgresql://127.0.0.1:$db_port/eval" DATABASE_USER=eval DATABASE_PASSWORD="$password" \
  INTAKE_LLM=$llm INTAKE_AUTO_ACCEPT_THRESHOLD=0 \
  INTAKE_OPERATOR_PORT=$operator_port INTAKE_SITE_PORT=$site_port \
  INTAKE_EMBEDDING_MODEL_DIR=intake-kotlin/build/embedding-model \
  "${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar "$(ls intake-kotlin/build/libs/*-all.jar)" >intake-kotlin/build/eval-service.log 2>&1 &
service_pid=$!
for _ in $(seq 120); do
  curl -sf "http://127.0.0.1:$operator_port/health" >/dev/null 2>&1 && break
  kill -0 "$service_pid" 2>/dev/null || { log "intake-kotlin exited; see intake-kotlin/build/eval-service.log"; exit 1; }
  sleep 1
done
curl -sf "http://127.0.0.1:$operator_port/health" >/dev/null || { log "intake-kotlin didn't start; see intake-kotlin/build/eval-service.log"; exit 1; }

log "Running the eval"
status=0
(cd intake-service && npm run --silent eval -- --url "http://127.0.0.1:$operator_port" --label kotlin "$@") || status=$?
exit "$status"
