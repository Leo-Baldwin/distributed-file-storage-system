#!/bin/bash
# Join drill: everything from the packaged download, as real processes, using only settings files:
# a coordinator, an invite, two nodes joined with it (started with just DFS_CONFIG_FILE), and a
# client joined with it that checks status (no flags), backs up a generated folder and restores it.
# Uses a fresh temp directory and ports 19301 / 19311-19312. systemd isn't involved.
# Usage: scripts/join-drill.sh   (builds the package first)
set -u -o pipefail
cd "$(dirname "$0")/.."
PKG=$(scripts/package.sh 2>/dev/null | tail -1) || { echo "FAIL: package"; exit 1; }
D=$(mktemp -d -t dfs-join-drill)
echo "drill dir: $D"
tar -C $D -xzf "$PKG"
DFS=$(ls -d $D/dfs-*)/bin/dfs
PIDS=""
stop_all() { for p in $PIDS; do kill $p 2>/dev/null; done; }
trap stop_all EXIT
fail() { echo "FAIL: $*"; echo "DRILL FAILED (logs kept in $D)"; exit 1; }

# A coordinator, configured only by its settings file
mkdir -p $D/coord
$DFS cluster-token --out $D/coord/cluster.token >/dev/null 2>&1
printf 'DFS_PORT=19301\nDFS_DATA_DIR=%s/coord/data\nDFS_CLUSTER_TOKEN_FILE=%s/coord/cluster.token\n' $D $D > $D/coord/coordinator.env
DFS_CONFIG_FILE=$D/coord/coordinator.env $DFS coordinator > $D/coord.log 2>&1 & PIDS="$PIDS $!"
for t in $(seq 1 30); do grep -q 'listening on port' $D/coord.log && break; sleep 1; done

printf 'usb stick passphrase\n' > $D/invite-pass; chmod 600 $D/invite-pass
$DFS invite --coordinator 127.0.0.1:19301 --cluster-token-file $D/coord/cluster.token --out $D/invite.dfs \
    --invite-passphrase-file $D/invite-pass 2>/dev/null || fail "invite"

for i in 1 2; do
  $DFS join $D/invite.dfs --role node --config-dir $D/n$i --data-dir $D/n$i/data --port 1931$i \
      --failure-domain machine-$i --invite-passphrase-file $D/invite-pass 2>$D/join-n$i.err || fail "join node $i: $(tail -1 $D/join-n$i.err)"
  DFS_CONFIG_FILE=$D/n$i/node.env $DFS node > $D/n$i.log 2>&1 & PIDS="$PIDS $!"
done
$DFS join $D/invite.dfs --role client --config-dir $D/client --invite-passphrase-file $D/invite-pass 2>/dev/null || fail "join client"
export DFS_CONFIG_FILE=$D/client/dfs.env   # from here on the client uses only its settings file

for t in $(seq 1 30); do [ "$($DFS status 2>/dev/null | grep -c '^UP')" = 2 ] && break; sleep 1; done
[ "$($DFS status 2>/dev/null | grep -c '^UP')" = 2 ] || fail "both joined nodes should be up"
echo "two nodes joined from the invite are up"

printf 'drill passphrase for testing only\n' > $D/pass; chmod 600 $D/pass
$DFS init --key-file $D/client/key --passphrase-file $D/pass >/dev/null 2>&1
mkdir -p $D/folder/sub; head -c 2000000 /dev/urandom > $D/folder/sub/a.bin; printf 'hello\n' > $D/folder/b.txt
ID=$($DFS backup --key-file $D/client/key --passphrase-file $D/pass $D/folder 2>/dev/null) || fail "backup"
$DFS restore --key-file $D/client/key --passphrase-file $D/pass $ID --target $D/restored 2>/dev/null || fail "restore"
diff -r $D/folder $D/restored >/dev/null || fail "restored folder differs"
echo "backup and restore through the joined machines: identical"
echo "DRILL PASSED"; stop_all; trap - EXIT; sleep 1; rm -rf "$D"
