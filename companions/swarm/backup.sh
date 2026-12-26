#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${DATABASE_URL:?set DATABASE_URL}"
: "${1:?provide an output archive path}"
[[ ! -e "$1" ]] || { echo "Output already exists" >&2; exit 1; }
file=$(mktemp "$1.tmp.XXXXXXXX")
trap 'rm -f "$file"' EXIT
pg_dump --format=custom --no-owner --no-acl --file="$file" "$DATABASE_URL"
pg_restore --list "$file" >/dev/null
ln "$file" "$1"
