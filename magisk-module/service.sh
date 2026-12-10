#!/system/bin/sh
# Xiaomi 15 (dada) Native AirDrop - KernelSU / Magisk late_start service (hardened)
# Strictly RAM-only: never modifies /vendor, /vendor_dlkm, or /boot.
#
# By default this does NOT touch the Wi-Fi driver at boot. The patched driver is
# only loaded when you start AirDrop (app / tile / airdropctl), or at boot if you
# explicitly enable LOAD_AT_BOOT=1 or AUTO_START=1.

MODDIR="${0%/*}"
RUN_DIR="/data/local/tmp/awdl"
CFG_DIR="/data/adb/xiaomi15-airdrop"
LOG="$RUN_DIR/service.log"
CTL="$MODDIR/bin/airdropctl"

mkdir -p "$RUN_DIR" "$CFG_DIR"
chmod 0700 "$RUN_DIR" "$CFG_DIR"
rm -rf "$RUN_DIR/ipc" "$RUN_DIR/cmd.req" "$RUN_DIR/cmd.resp" 2>/dev/null
ln -sfn "$CTL" "$RUN_DIR/airdropctl" 2>/dev/null || true
[ -d /data/adb/ksu/bin ] && ln -sfn "$CTL" /data/adb/ksu/bin/airdropctl 2>/dev/null || true
[ -d /data/adb/ap/bin ] && ln -sfn "$CTL" /data/adb/ap/bin/airdropctl 2>/dev/null || true

log() {
  echo "$(date '+%Y-%m-%d %H:%M:%S') [service] $*" >> "$LOG"
}

# 0. Boot-loop guard: a leftover marker means the last driver swap never
#    finished (crash / forced reboot). Disable every automatic load.
GUARD_TRIPPED=0
if [ -f "$CFG_DIR/.load_pending" ]; then
  mv -f "$CFG_DIR/.load_pending" "$CFG_DIR/.load_crashed"
  GUARD_TRIPPED=1
  log "Boot-loop guard: previous driver swap did not complete; disabling LOAD_AT_BOOT/AUTO_START"
fi

# 1. Wait for Android boot completion
i=0
while [ "$(getprop sys.boot_completed)" != "1" ]; do
  sleep 2
  i=$((i + 1))
  [ "$i" -ge 90 ] && break
done
log "Boot completed (waited $((i * 2))s)"

if [ "$GUARD_TRIPPED" = "1" ]; then
  "$CTL" set-config --auto-start 0 --load-at-boot 0 >/dev/null 2>&1 || true
fi

# 1b. Install bundled companion APK once if not yet installed
if [ -f "$MODDIR/xiaomi15-airdrop.apk" ] && [ ! -f "$CFG_DIR/.apk_installed" ]; then
  log "Installing/updating bundled xiaomi15-airdrop.apk"
  out="$(pm install -r "$MODDIR/xiaomi15-airdrop.apk" 2>&1)"
  echo "$out" >> "$LOG"
  case "$out" in
    *Success*) touch "$CFG_DIR/.apk_installed" ;;
    *UPDATE_INCOMPATIBLE*|*signatures*)
      pm uninstall com.th0rgal.razrairdrop >> "$LOG" 2>&1
      pm install "$MODDIR/xiaomi15-airdrop.apk" 2>&1 | grep -q Success && touch "$CFG_DIR/.apk_installed"
      ;;
  esac
fi

# 2. Supervisor daemon (airdropd) is started strictly on-demand by airdropctl
#    whenever AirDrop starts or sends, and exits when AirDrop is Off so zero
#    background shell loops or wakeups run while idle.

# 3. Read user config (only from the root-only config dir)
AUTO_START=0
LOAD_AT_BOOT=0
RECEIVE_MODE=off
if [ -f "$CFG_DIR/config.env" ]; then
  # shellcheck disable=SC1090
  . "$CFG_DIR/config.env"
fi

if [ "$GUARD_TRIPPED" = "1" ]; then
  log "Skipping driver load this boot (boot-loop guard)"
elif [ "${AUTO_START:-0}" = "1" ] && [ "${RECEIVE_MODE:-off}" != "off" ]; then
  # Give the stock driver time to settle first
  i=0
  while ! grep -q '^qca_cld3_peach_v2 ' /proc/modules 2>/dev/null; do
    sleep 1; i=$((i + 1)); [ "$i" -ge 30 ] && break
  done
  sleep 20
  log "AUTO_START=1 (mode=${RECEIVE_MODE}); starting AirDrop"
  "$CTL" start "$RECEIVE_MODE" >> "$LOG" 2>&1 || log "WARN: auto-start returned $?"
elif [ "${LOAD_AT_BOOT:-0}" = "1" ]; then
  i=0
  while ! grep -q '^qca_cld3_peach_v2 ' /proc/modules 2>/dev/null; do
    sleep 1; i=$((i + 1)); [ "$i" -ge 30 ] && break
  done
  sleep 20
  log "LOAD_AT_BOOT=1; loading patched driver"
  "$CTL" load >> "$LOG" 2>&1 || log "WARN: module load returned $?"
else
  log "Patched driver not loaded at boot (default). Start AirDrop from the app/tile, or: su -c $CTL load"
fi

"$CTL" status > /dev/null 2>&1 || true
