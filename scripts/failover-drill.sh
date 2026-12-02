#!/bin/bash
# Failover drill: 3 coordinators + 3 storage nodes as real processes on this machine, an
# encrypted upload, then the leader killed with kill -9 in the middle of a 60 MB upload.
# Checks: the upload completes (or a retry does), both files download byte-identical, the killed
# coordinator catches up after restarting, and all three catalogs end up identical.
# Uses generated data in a fresh temp directory and ports 19001-19003 / 19101-19103.
# Usage: mvn -q package -DskipTests && scripts/failover-drill.sh   (KILL_DELAY=0.5 to vary timing)
set -u -o pipefail
JAR="$(cd "$(dirname "$0")/.." && pwd)/target/dfs.jar"
D=$(mktemp -d -t dfs-drill)
echo "drill dir: $D"
DFS() { java -jar "$JAR" "$@"; }
MEMBERS=127.0.0.1:19001,127.0.0.1:19002,127.0.0.1:19003
DFS cluster-token --out $D/token >/dev/null 2>&1
DFS cluster-token --out $D/coordinator.key >/dev/null 2>&1   # only coordinators hold this
printf 'drill passphrase for testing only\n' > $D/pass; chmod 600 $D/pass
DFS init --key-file $D/key --passphrase-file $D/pass > /dev/null 2>&1
COMMON="--cluster-token-file $D/token --key-file $D/key --passphrase-file $D/pass --coordinator $MEMBERS"
declare -a CPID
start_coord() { local i=$1; java -jar "$JAR" coordinator --port 1900$i --data-dir $D/c$i --cluster-token-file $D/token \
    --coordinator-key-file $D/coordinator.key \
    --coordinators $MEMBERS --advertise 127.0.0.1:1900$i >> $D/c$i.log 2>&1 & CPID[$i]=$!; }
for i in 1 2 3; do start_coord $i; done
for i in 1 2 3; do java -jar "$JAR" node --port 1910$i --data-dir $D/n$i --coordinator $MEMBERS \
    --failure-domain d$i --cluster-token-file $D/token > $D/n$i.log 2>&1 & echo $! >> $D/node.pids; done
cleanup() { for i in 1 2 3; do kill ${CPID[$i]} 2>/dev/null; done; xargs kill < $D/node.pids 2>/dev/null; }
trap cleanup EXIT
for t in $(seq 1 60); do DFS status $COMMON 2>/dev/null | grep -q '3 up' && break; sleep 1; done

head -c 300000 /dev/urandom > $D/small.bin
SMALL=$(DFS put $COMMON $D/small.bin 2>$D/put-small.err | cut -d" " -f1) && [ -n "$SMALL" ] || { echo "FAIL: small upload"; cat $D/put-small.err; exit 1; }
L=$(grep -h 'now the leader' $D/c1.log $D/c2.log $D/c3.log | tail -1 | grep -o '1900[0-9]' | tail -c 2)
echo "leader: coordinator $L"

head -c 60000000 /dev/urandom > $D/big.bin
DFS put $COMMON $D/big.bin > $D/big.id 2> $D/put-big.err & PUT=$!
sleep "${KILL_DELAY:-1.5}"
kill -9 ${CPID[$L]} && echo "killed the leader (coordinator $L) with kill -9 during the 60 MB upload"
if wait $PUT; then BIG=$(cut -d" " -f1 $D/big.id); echo "upload completed despite the failover"
else echo "upload failed cleanly: $(tail -1 $D/put-big.err); retrying"
     BIG=$(DFS put $COMMON $D/big.bin 2>$D/put-big2.err | cut -d" " -f1) && [ -n "$BIG" ] || { echo "FAIL: retry"; tail -3 $D/put-big2.err; exit 1; }; fi

mkdir -p $D/out; ok=1
DFS get $COMMON -o $D/out $SMALL >/dev/null 2>&1 && cmp -s $D/small.bin $D/out/small.bin && echo "small file: byte-identical" || { echo "FAIL: small file"; ok=0; }
DFS get $COMMON -o $D/out $BIG >/dev/null 2>&1 && cmp -s $D/big.bin $D/out/big.bin && echo "big file: byte-identical" || { echo "FAIL: big file"; ok=0; }

start_coord $L
OTHER=$([ $L = 1 ] && echo 2 || echo 1)
for w in $(seq 1 30); do
  a=$(sqlite3 "file:$D/c$L/metadata.db?mode=ro" "SELECT applied_index FROM raft_state" 2>/dev/null || echo 0)
  b=$(sqlite3 "file:$D/c$OTHER/metadata.db?mode=ro" "SELECT applied_index FROM raft_state" 2>/dev/null || echo 1)
  [ -n "$a" ] && [ "$a" -ge "$b" ] 2>/dev/null && break; sleep 1; done
echo "restarted coordinator $L caught up after ~${w}s"
cleanup; trap - EXIT; sleep 2
for i in 1 2 3; do sqlite3 "file:$D/c$i/metadata.db?mode=ro" "SELECT f.file_id||' '||f.status||' '||COALESCE((SELECT group_concat(hash) FROM (SELECT hash FROM file_chunks c WHERE c.file_id=f.file_id ORDER BY chunk_index)),'') FROM files f ORDER BY 1" | shasum | cut -c1-16 > $D/cat$i.sum; done
if [ "$(sort -u $D/cat?.sum | wc -l | xargs)" = 1 ]; then echo "all three catalogs identical"; else echo "FAIL: catalogs differ"; ok=0; fi
[ $ok = 1 ] && { echo "DRILL PASSED"; rm -rf "$D"; } || { echo "DRILL FAILED (logs kept in $D)"; exit 1; }
