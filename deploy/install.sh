#!/bin/sh
# Installs dfs on a Linux machine with systemd. Run as root from the unpacked download:
#   sudo ./install.sh
# Puts the program in /opt/dfs (and the dfs command on the PATH), creates /etc/dfs for settings,
# /var/lib/dfs for data and a 'dfs' system user for the services, and copies the systemd units.
# It starts nothing: next, run 'dfs join <invite>' (or see docs/DEPLOYMENT.md for a first cluster).
set -eu
[ "$(id -u)" = 0 ] || { echo "Run as root: sudo $0" >&2; exit 1; }
HERE=$(cd "$(dirname "$0")" && pwd -P)

if ! command -v java >/dev/null 2>&1; then
  echo "warning: Java not found; install Java 21 or newer (e.g. 'apt install openjdk-21-jre-headless')" >&2
fi
install -d -m 755 /opt/dfs/bin /opt/dfs/lib
install -m 644 "$HERE/lib/dfs.jar" /opt/dfs/lib/dfs.jar
install -m 755 "$HERE/bin/dfs" /opt/dfs/bin/dfs
ln -sf /opt/dfs/bin/dfs /usr/local/bin/dfs

NOLOGIN=$(command -v nologin || echo /sbin/nologin)
if ! id dfs >/dev/null 2>&1; then
  if command -v useradd >/dev/null 2>&1; then
    useradd --system --home-dir /var/lib/dfs --shell "$NOLOGIN" dfs
  elif command -v adduser >/dev/null 2>&1; then
    adduser -S -D -H -h /var/lib/dfs -s "$NOLOGIN" dfs   # BusyBox/Alpine style
  else
    echo "Can't create the 'dfs' system user (no useradd or adduser); create it, then run this again" >&2
    exit 1
  fi
fi
install -d -m 750 -o root -g dfs /etc/dfs
install -d -m 750 -o dfs -g dfs /var/lib/dfs

if [ -d /etc/systemd/system ]; then
  install -m 644 "$HERE"/systemd/*.service "$HERE"/systemd/*.timer /etc/systemd/system/
  systemctl daemon-reload
fi
echo "dfs installed. Next: 'dfs join <invite file>' to join a cluster, or see DEPLOYMENT.md to start one."
