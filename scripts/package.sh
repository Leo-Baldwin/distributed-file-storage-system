#!/bin/sh
# Builds the download: target/dfs-<version>.tar.gz with the program, the dfs command, the systemd
# units, the installer and the guides. Usage: scripts/package.sh   (runs the tests first)
set -eu
cd "$(dirname "$0")/.."
VERSION=$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' pom.xml | head -1)
mvn -q package
OUT=target/dfs-$VERSION
rm -rf "$OUT" "$OUT.tar.gz"
mkdir -p "$OUT/bin" "$OUT/lib" "$OUT/systemd" "$OUT/docs"
cp target/dfs.jar "$OUT/lib/"
cp deploy/bin/dfs "$OUT/bin/"
cp deploy/install.sh "$OUT/"
cp deploy/systemd/* "$OUT/systemd/"
cp README.md "$OUT/"
cp docs/DEPLOYMENT.md docs/BACKUPS.md "$OUT/docs/"
chmod 755 "$OUT/bin/dfs" "$OUT/install.sh"
tar -C target -czf "$OUT.tar.gz" "dfs-$VERSION"
echo "$OUT.tar.gz"
