#!/usr/bin/env bash
# Entrypoint of the power-cut drill image: mounts LazyFS on /data (backed by /lazyfs-root) and
# waits. scripts/drill-powercut.sh starts and kills the edge-agent with `docker exec`.
set -euo pipefail
mkdir -p /lazyfs-root /data
/opt/lazyfs/lazyfs/build/lazyfs /data --config-path /etc/lazyfs.toml \
    -o allow_other -o modules=subdir -o subdir=/lazyfs-root -f &
lazyfs=$!
for _ in $(seq 1 50); do
    mountpoint -q /data && break
    sleep 0.1
done
mountpoint -q /data || { echo "LazyFS didn't mount /data" >&2; exit 1; }
echo "LazyFS mounted on /data"
wait "$lazyfs"
