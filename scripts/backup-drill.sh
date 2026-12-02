#!/bin/bash
# Backup drill: a coordinator and 3 storage nodes as real processes on this machine, then the whole
# backup cycle on a generated folder: backup, change, backup again, restore both snapshots and
# compare, forget the older one, garbage-collect (2-second grace period), check and restore again.
# Uses generated data in a fresh temp directory and ports 19201 / 19211-19213.
# Usage: mvn -q package -DskipTests && scripts/backup-drill.sh
set -u -o pipefail
JAR="$(cd "$(dirname "$0")/.." && pwd)/target/dfs.jar"
D=$(mktemp -d -t dfs-backup-drill)
echo "drill dir: $D"
DFS() { java -jar "$JAR" "$@"; }
fail() { echo "FAIL: $*"; echo "DRILL FAILED (logs kept in $D)"; exit 1; }  # the EXIT trap stops the processes
DFS cluster-token --out $D/token >/dev/null 2>&1
printf 'drill passphrase for testing only\n' > $D/pass; chmod 600 $D/pass
DFS init --key-file $D/key --passphrase-file $D/pass > /dev/null 2>&1
COMMON="--coordinator 127.0.0.1:19201 --cluster-token-file $D/token --key-file $D/key --passphrase-file $D/pass"
java -jar "$JAR" coordinator --port 19201 --data-dir $D/c --cluster-token-file $D/token --gc-grace-seconds 2 > $D/c.log 2>&1 &
echo $! > $D/pids
for i in 1 2 3; do java -jar "$JAR" node --port 1921$i --data-dir $D/n$i --coordinator 127.0.0.1:19201 \
    --failure-domain d$i --cluster-token-file $D/token > $D/n$i.log 2>&1 & echo $! >> $D/pids; done
PIDS=""
stop_all() { for p in $(cat $D/pids 2>/dev/null) $PIDS; do kill $p 2>/dev/null; done; }
trap stop_all EXIT
for t in $(seq 1 60); do DFS status $COMMON 2>/dev/null | grep -q '3 up' && break; sleep 1; done

# A generated folder: nested directories, small and large files, an empty file, a link
SRC=$D/project
mkdir -p $SRC/src/lib $SRC/assets $SRC/empty
for i in $(seq 1 20); do head -c $((RANDOM * 4)) /dev/urandom > $SRC/src/lib/f$i.bin; done
head -c 8000000 /dev/urandom > $SRC/assets/big.bin
printf '# drill\n' > $SRC/README.md; : > $SRC/empty.txt; ln -s README.md $SRC/link
chmod 600 $SRC/src/lib/f1.bin

ID1=$(DFS backup $COMMON --host drill $SRC 2>$D/b1.err) && [ -n "$ID1" ] || fail "first backup: $(tail -2 $D/b1.err)"
echo "backup 1: $(tail -1 $D/b1.err)"
cp -Rp $SRC $D/at-backup-1

# Change: edit one file, add one, delete one, insert bytes into the middle of the big file
printf 'edited\n' >> $SRC/README.md
head -c 50000 /dev/urandom > $SRC/src/new.bin
rm $SRC/src/lib/f2.bin
python3 - "$SRC/assets/big.bin" <<'PY'
import sys, os
p = sys.argv[1]; d = open(p, 'rb').read()
open(p, 'wb').write(d[:4000000] + os.urandom(100) + d[4000000:])
PY
ID2=$(DFS backup $COMMON --host drill $SRC 2>$D/b2.err) && [ -n "$ID2" ] || fail "second backup: $(tail -2 $D/b2.err)"
echo "backup 2: $(tail -1 $D/b2.err)"
read_count=$(grep -o 'read [0-9]* file' $D/b2.err | grep -o '[0-9]*')
[ "$read_count" -le 3 ] || fail "the second backup re-read $read_count files; only the 3 changed or new ones should be read"

[ "$(DFS snapshots $COMMON 2>/dev/null | grep -c drill)" = 2 ] || fail "expected 2 snapshots"
DFS restore $COMMON $ID1 --target $D/r1 2>/dev/null && diff -r $D/at-backup-1 $D/r1 >/dev/null || fail "snapshot 1 doesn't restore identically"
DFS restore $COMMON $ID2 --target $D/r2 2>/dev/null && diff -r $SRC $D/r2 >/dev/null || fail "snapshot 2 doesn't restore identically"
[ "$(stat -f %Lp $D/r1/src/lib/f1.bin 2>/dev/null || stat -c %a $D/r1/src/lib/f1.bin)" = 600 ] || fail "permissions not restored"
[ "$(readlink $D/r2/link)" = README.md ] || fail "symlink not restored"
echo "both snapshots restore identically (contents, permissions, links)"

before=$(du -sk $D/n1/chunks $D/n2/chunks $D/n3/chunks | awk '{s+=$1} END {print s}')
DFS forget $COMMON --keep-last 1 >/dev/null 2>&1 || fail "forget"
sleep 3   # past the 2-second grace period
DFS gc $COMMON 2>/dev/null | tee $D/gc.out; grep -q 'Freeing [1-9]' $D/gc.out || fail "gc freed nothing"
# Nodes receive their deletes with their next heartbeat (every 5 s by default)
for w in $(seq 1 20); do
  after=$(du -sk $D/n1/chunks $D/n2/chunks $D/n3/chunks | awk '{s+=$1} END {print s}')
  [ "$after" -lt "$before" ] && break; sleep 1
done
[ "$after" -lt "$before" ] || fail "node storage didn't shrink ($before KiB -> $after KiB)"
echo "storage on the nodes: $before KiB -> $after KiB"

DFS check $COMMON --read-data latest > $D/check.out 2>/dev/null || { cat $D/check.out; fail "check"; }
grep -E 'damaged|problem' $D/check.out | head -2
DFS restore $COMMON latest --target $D/r3 2>/dev/null && diff -r $SRC $D/r3 >/dev/null || fail "the kept snapshot doesn't restore after gc"
echo "DRILL PASSED"; stop_all; trap - EXIT; sleep 1; rm -rf "$D"
