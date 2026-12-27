#!/usr/bin/env bash
# Requires a disposable PostgreSQL database, psql, OpenSSL, Go, and the usual Gradle toolchain.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${SWARM_TEST_DATABASE:?set SWARM_TEST_DATABASE to a test database connection string}"
export MIKA_SWARM_TEST_DIR
MIKA_SWARM_TEST_DIR=$(mktemp -d)
tmp=$MIKA_SWARM_TEST_DIR
schema=swarm_test_$(openssl rand -hex 8)
cleanup() {
  if [[ -n ${pid:-} ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
  psql "$SWARM_TEST_DATABASE" -X -q -c "DROP SCHEMA IF EXISTS $schema CASCADE" >/dev/null
  rm -rf "$tmp"
}
trap cleanup EXIT
(cd companions/swarm && go test -race -count=1 ./... && go build -o "$tmp/server" .)
psql "$SWARM_TEST_DATABASE" -X -q -v ON_ERROR_STOP=1 -c "CREATE SCHEMA $schema"
export PGOPTIONS="-c search_path=$schema"
export DATABASE_URL="$SWARM_TEST_DATABASE"
export TLS_KEY="$tmp/key.pem" TLS_CERT="$tmp/test.pem"
openssl req -x509 -newkey rsa:2048 -nodes -days 1 -subj /CN=localhost -addext "subjectAltName=IP:127.0.0.1" \
  -keyout "$TLS_KEY" -out "$TLS_CERT" 2>"$tmp/openssl.log"
"$tmp/server" -bootstrap >"$tmp/owner"
port=$(python3 -c 'import socket
with socket.socket() as sock:
    sock.bind(("127.0.0.1",0))
    print(sock.getsockname()[1])')
echo "https://127.0.0.1:$port" >"$tmp/url"
"$tmp/server" -listen "127.0.0.1:$port" &
pid=$!
./gradlew :core:test --tests '*SwarmContractTest' --tests '*SwarmStoreTest' -PswarmContract="$schema"
./gradlew :companions:worker:test :companions:worker:installDist
python3 companions/worker/exercise_worker.py
