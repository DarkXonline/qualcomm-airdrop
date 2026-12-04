#!/system/bin/sh
# Stop AWDL/owly and put the stock Wi-Fi driver back when the module is removed.
MODDIR="${0%/*}"

if [ -x "$MODDIR/bin/airdropctl" ]; then
  "$MODDIR/bin/airdropctl" stop >/dev/null 2>&1 || true
  "$MODDIR/bin/airdropctl" unload >/dev/null 2>&1 || true
fi

if [ -f /data/local/tmp/awdl/airdropd.pid ]; then
  kill "$(cat /data/local/tmp/awdl/airdropd.pid 2>/dev/null)" 2>/dev/null || true
fi

rm -f /data/adb/ksu/bin/airdropctl /data/adb/ap/bin/airdropctl 2>/dev/null || true
rm -rf /data/local/tmp/awdl
