#!/system/bin/sh
# Cleanly stop AWDL/owly services on module uninstall.
MODDIR="${0%/*}"

if [ -x "$MODDIR/bin/airdropctl" ]; then
  "$MODDIR/bin/airdropctl" stop >/dev/null 2>&1 || true
fi

if [ -f /data/local/tmp/awdl/airdropd.pid ]; then
  kill "$(cat /data/local/tmp/awdl/airdropd.pid 2>/dev/null)" 2>/dev/null || true
fi

rm -rf /data/local/tmp/awdl
