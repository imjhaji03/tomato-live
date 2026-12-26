#!/bin/sh
set -eu
run_name=${SIM_RUN_NAME:-${SIM_PROFILE:-default}}
case "$run_name" in
    ''|*[!A-Za-z0-9_-]*) echo "Invalid run name" >&2; exit 2 ;;
esac
directory="/reports/$run_name"
export SIM_MANIFEST="$directory/manifest.json"
test -r "$SIM_MANIFEST"
export PGOPTIONS='-c default_transaction_read_only=on'
# Preserve JSON on failed invariant checks as well as successful runs.
if printf '%s\n' '\set manifest `cat "$SIM_MANIFEST"`' |
    psql -X -qAt --set=ON_ERROR_STOP=1 -f - -f /scripts/verify.sql > "$directory/database.json"; then
    cat "$directory/database.json"
else
    cat "$directory/database.json"
    exit 1
fi
