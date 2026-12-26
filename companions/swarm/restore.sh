#!/usr/bin/env bash
set -euo pipefail
: "${RESTORE_DATABASE_URL:?set RESTORE_DATABASE_URL to an empty target database}"
: "${1:?provide an input archive path}"
pg_restore --exit-on-error --single-transaction --no-owner --no-acl --dbname="$RESTORE_DATABASE_URL" "$1"
