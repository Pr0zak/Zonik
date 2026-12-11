#!/bin/bash
# Zonik watchdog, run every minute by zonik-watchdog.timer.
#
# Restarts zonik-web and zonik-worker when the database stops answering: /api/health fails
# (it runs a query on a fresh connection and checks for a deleted WAL file), or the worker
# holds descriptors of a deleted zonik.db-wal. Three failed checks in a row (3 minutes) are needed, and a
# service that started less than 3 minutes ago is left alone, so a deploy or a slow start
# does not trigger a restart. Each restart is logged to the journal (tag zonik-watchdog) and
# to /opt/zonik/data/watchdog.log.
#
# Background: incident 2026-12-10/11, see backend/services/db_watch.py.
set -u

URL="http://127.0.0.1:3000/api/health"
STATE=/run/zonik-watchdog.fails
LOG=/opt/zonik/data/watchdog.log
NEEDED=3
GRACE_S=180

say() {
    logger -t zonik-watchdog "$*"
    echo "$(date -u +%FT%TZ) $*" >> "$LOG"
}

started_s_ago() {
    local ts
    ts=$(systemctl show -p ActiveEnterTimestampMonotonic --value "$1")
    [ -z "$ts" ] || [ "$ts" = 0 ] && { echo 0; return; }
    echo $(( ( $(awk '{print int($1*1000000)}' /proc/uptime) - ts ) / 1000000 ))
}

for svc in zonik-web zonik-worker; do
    systemctl is-active -q "$svc" || exit 0           # stopped on purpose or restarting
    [ "$(started_s_ago "$svc")" -lt "$GRACE_S" ] && exit 0
done

problem=""
body=$(curl -s -m 30 -w '\n%{http_code}' "$URL" 2>/dev/null)
code=${body##*$'\n'}
if [ "$code" != "200" ]; then
    problem="health check returned ${code:-no answer}: $(echo "${body%$'\n'*}" | head -c 300)"
fi

worker_pid=$(systemctl show -p MainPID --value zonik-worker)
if [ -z "$problem" ] && [ -n "$worker_pid" ] && [ "$worker_pid" != 0 ]; then
    deleted=$(ls -l "/proc/$worker_pid/fd" 2>/dev/null | grep -c -- '-wal (deleted)')
    [ "$deleted" -gt 0 ] && problem="zonik-worker holds $deleted descriptor(s) of a deleted WAL file"
fi

if [ -z "$problem" ]; then
    rm -f "$STATE"
    exit 0
fi

fails=$(( $(cat "$STATE" 2>/dev/null || echo 0) + 1 ))
echo "$fails" > "$STATE"
if [ "$fails" -lt "$NEEDED" ]; then
    say "check failed ($fails of $NEEDED): $problem"
    exit 0
fi

say "restarting zonik-web and zonik-worker: $problem"
rm -f "$STATE"
systemctl restart zonik-web zonik-worker
