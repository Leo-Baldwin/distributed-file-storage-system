#!/bin/bash
# The Phase 8 demo: a small cluster on this machine (3 coordinators, 4 storage nodes standing in
# for 4 machines), watched on the dashboard while machines are "unplugged" (kill -9):
#   1. back up a folder of generated files
#   2. unplug the leading coordinator: another takes over within seconds
#   3. unplug a storage node: once it counts as lost, its copies are recreated on the others
#   4. restore the backup and compare: every file comes back byte-identical
# Uses generated data in a fresh temp directory only, and ports 19201-19203 / 19301-19304.
#
# Usage: mvn -q package -DskipTests && scripts/demo.sh
#   It pauses before each step (press Enter) and opens the dashboard in your browser.
#   DEMO_AUTO=1 runs straight through without pausing or opening a browser, and checks each step
#   (that's how the repo tests it). DEMO_PORT changes the dashboard port (default 9871, so it can't
#   clash with a real 'dfs dashboard' on 9800).
set -u -o pipefail
JAR="$(cd "$(dirname "$0")/.." && pwd)/target/dfs.jar"
AUTO=${DEMO_AUTO:-0}
PORT=${DEMO_PORT:-9871}
[ -f "$JAR" ] || { echo "Build it first: mvn -q package -DskipTests"; exit 1; }
D=$(mktemp -d "${TMPDIR:-/tmp}/dfs-demo.XXXXXX") && [ -d "$D" ] || { echo "Can't make a temp directory"; exit 1; }
CPID=(); NPID=(); DASH=""
cleanup() { kill $DASH ${CPID[@]+"${CPID[@]}"} ${NPID[@]+"${NPID[@]}"} 2>/dev/null; }
trap cleanup EXIT
trap 'exit 130' INT TERM   # Ctrl-C at any point still stops everything (via the EXIT trap)
DFS() { java -jar "$JAR" "$@"; }
say() { printf '\n\033[1m%s\033[0m\n' "$*"; }
pause() { if [ "$AUTO" = 1 ]; then sleep 1; else read -r -p "  (press Enter) " _; fi; }
fail() { echo "DEMO FAILED: $* (logs kept in $D)"; exit 1; }
COOKIE=""
state() { curl -s -H "Cookie: $COOKIE" "http://127.0.0.1:$PORT/api/state"; }
# Waits up to $1 seconds for the shell condition $2
await() { local n=$1; shift; for _ in $(seq 1 "$n"); do eval "$@" && return 0; sleep 1; done; return 1; }

MEMBERS=127.0.0.1:19201,127.0.0.1:19202,127.0.0.1:19203
DFS cluster-token --out "$D/token" >/dev/null 2>&1 && DFS cluster-token --out "$D/coordinator.key" >/dev/null 2>&1 \
  || fail "couldn't make the cluster token (is Java 21 installed?)"
printf 'demo passphrase for testing only\n' > "$D/pass"; chmod 600 "$D/pass"
DFS init --key-file "$D/key" --passphrase-file "$D/pass" >/dev/null 2>&1 || fail "couldn't make the data key"
COMMON="--cluster-token-file $D/token --key-file $D/key --passphrase-file $D/pass --coordinator $MEMBERS"

DOMAINS=(x shed loft office offsite)
for i in 1 2 3; do
  java -jar "$JAR" coordinator --port 1920$i --data-dir "$D/c$i" --cluster-token-file "$D/token" \
    --coordinator-key-file "$D/coordinator.key" --coordinators $MEMBERS --advertise 127.0.0.1:1920$i \
    --lost-after-minutes 0.25 > "$D/c$i.log" 2>&1 & CPID[$i]=$!
done
for i in 1 2 3 4; do
  java -jar "$JAR" node --port 1930$i --data-dir "$D/n$i" --coordinator $MEMBERS --failure-domain ${DOMAINS[$i]} \
    --cluster-token-file "$D/token" > "$D/n$i.log" 2>&1 & NPID[$i]=$!
done
java -jar "$JAR" dashboard --cluster-token-file "$D/token" --coordinator $MEMBERS --port $PORT \
  > "$D/dashboard.url" 2> "$D/dashboard.log" & DASH=$!
disown -a   # no "Killed" messages from the shell when we unplug machines

say "Starting 3 coordinators and 4 storage nodes (shed, loft, office, offsite)…"
await 60 'DFS status $COMMON 2>/dev/null | grep -c "^UP" | grep -q 4' || fail "the cluster didn't start"
await 15 'grep -q "^http" "$D/dashboard.url"' && kill -0 $DASH 2>/dev/null \
  || fail "the dashboard didn't start (is port $PORT free? set DEMO_PORT): $(tail -1 "$D/dashboard.log")"
URL=$(head -1 "$D/dashboard.url")
COOKIE="dfs_dashboard_$PORT=${URL##*key=}"
await 20 'state | grep -q "\"leader\":\"127.0.0.1:1920"' || fail "the dashboard isn't showing this demo's leader"
echo "  Dashboard: $URL"
if [ "$AUTO" != 1 ]; then
  if command -v open >/dev/null; then open "$URL"; elif command -v xdg-open >/dev/null; then xdg-open "$URL" >/dev/null 2>&1; fi
fi

say "1. Back up a folder (generated files: nothing from this Mac)"
mkdir -p "$D/folder/photos" "$D/folder/notes"
for i in $(seq 1 12); do head -c $((400000 + i * 50000)) /dev/urandom > "$D/folder/photos/img-$i.raw"; done
for i in $(seq 1 30); do printf 'note %s\n%s\n' $i "$(head -c 2000 /dev/urandom | base64)" > "$D/folder/notes/note-$i.txt"; done
pause
SNAP=$(DFS backup $COMMON "$D/folder" 2>"$D/backup.err") || { cat "$D/backup.err"; fail "backup"; }
echo "  Snapshot $SNAP: $(du -sh "$D/folder" | cut -f1) in 42 files, 3 copies of every piece, each on a different machine"
await 20 'DFS status $COMMON 2>/dev/null | grep -q " 0 under-replicated, 0 unavailable"' || fail "copies not complete"

LEADER=$(state | grep -o '"leader":"[^"]*"' | cut -d'"' -f4)
L=${LEADER: -1}
say "2. Unplug the leading coordinator ($LEADER)"
pause
kill -9 ${CPID[$L]}; t0=$(date +%s)
await 30 'NEW=$(state | grep -o "\"leader\":\"[^\"]*\"" | cut -d"\"" -f4); [ -n "$NEW" ] && [ "$NEW" != "$LEADER" ]' \
  || fail "no new leader on the dashboard"
echo "  $NEW took over; the dashboard showed it within $(( $(date +%s) - t0 )) s"

say "3. Unplug a storage node (offsite)"
pause
kill -9 ${NPID[4]}; t0=$(date +%s)
echo "  It's 'down' first (it may come back), then 'lost' after 15 s: its copies are then recreated on the others."
await 120 'DFS status $COMMON 2>/dev/null | grep -q "^LOST" && DFS status $COMMON 2>/dev/null | grep -q " 0 under-replicated, 0 unavailable"' \
  || fail "copies weren't recreated"
echo "  Every piece has 3 copies again on the 3 remaining machines, $(( $(date +%s) - t0 )) s after the unplug"
# Nothing was ever unreadable (every piece had other copies): the dashboard must not have said so
if state | grep -q "no reachable copy\|is back"; then fail "the dashboard raised a false alarm"; fi

say "4. Restore the backup and compare it with the original"
pause
DFS restore $COMMON --target "$D/restored" $SNAP >/dev/null 2>"$D/restore.err" || { cat "$D/restore.err"; fail "restore"; }
diff -r "$D/folder" "$D/restored" >/dev/null || fail "the restored folder differs"
echo "  All 42 files byte-identical, with one coordinator and one storage machine gone."

if [ "$AUTO" = 1 ]; then
  echo "DEMO PASSED"; cleanup; trap - EXIT; rm -rf "$D"
else
  say "Done. The cluster keeps running so you can look around the dashboard ($URL); press Enter to stop it."
  read -r _; cleanup; trap - EXIT; rm -rf "$D"
fi
