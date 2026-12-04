#!/system/bin/sh
# KernelSU / Magisk module installer - Xiaomi 15 (dada) Native AirDrop (hardened, RAM-only)
SKIPUNZIP=0

STOCK_KO="/vendor_dlkm/lib/modules/qca_cld3_peach_v2.ko"
STOCK_KO_SHA256="592a1169bbfd6103b40e0887a5786748b386b46ac03f929bd861cf3eab73f325"

ui_print "*************************************************"
ui_print " Xiaomi 15 (dada) - Native AirDrop (AWDL / owly)"
ui_print " Target: OS3.0.307.0.WOCCNXM / kernel 6.6.118"
ui_print " RAM-only: zero /vendor or /boot edits"
ui_print "*************************************************"

DEV="$(getprop ro.product.device 2>/dev/null)"
if [ "$DEV" != "dada" ]; then
  abort "! This module is only for Xiaomi 15 (dada). Detected: '$DEV'"
fi

KVER="$(cut -d' ' -f3 /proc/version 2>/dev/null)"
ui_print "- Kernel: $KVER"
case "$KVER" in
  6.6.118*) ;;
  *) abort "! Kernel must be 6.6.118 (found '$KVER')" ;;
esac

if [ ! -f "$STOCK_KO" ]; then
  abort "! Stock Wi-Fi driver not found at $STOCK_KO"
fi
if [ "$(sha256sum "$STOCK_KO" | cut -d' ' -f1)" != "$STOCK_KO_SHA256" ]; then
  abort "! Stock Wi-Fi driver differs from OS3.0.307.0.WOCCNXM - this build would not match. Aborting."
fi
ui_print "- Stock Wi-Fi driver matches OS3.0.307.0 (ABI-verified)"

for f in qca_cld3_peach_v2-awdl.ko bin/owly bin/airdropctl bin/airdropd SHA256SUMS.txt; do
  [ -f "$MODPATH/$f" ] || abort "! Missing $f in module zip"
done

ui_print "- Verifying module file checksums"
while read -r want file; do
  [ -z "$file" ] && continue
  got="$(sha256sum "$MODPATH/$file" 2>/dev/null | cut -d' ' -f1)"
  [ "$got" = "$want" ] || abort "! Checksum mismatch for $file (corrupt download?)"
done < "$MODPATH/SHA256SUMS.txt"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/bin/owly" 0 0 0755
set_perm "$MODPATH/bin/airdropctl" 0 0 0755
set_perm "$MODPATH/bin/airdropd" 0 0 0755

TARGET_CTL="/data/adb/modules/xiaomi15-airdrop/bin/airdropctl"
if [ -d /data/adb/ksu/bin ]; then
  ln -sfn "$TARGET_CTL" /data/adb/ksu/bin/airdropctl
  ui_print "- CLI installed: /data/adb/ksu/bin/airdropctl"
elif [ -d /data/adb/ap/bin ]; then
  ln -sfn "$TARGET_CTL" /data/adb/ap/bin/airdropctl
  ui_print "- CLI installed: /data/adb/ap/bin/airdropctl"
else
  mkdir -p "$MODPATH/system/bin"
  cat > "$MODPATH/system/bin/airdropctl" <<EOF
#!/system/bin/sh
exec "$TARGET_CTL" "\$@"
EOF
  set_perm_recursive "$MODPATH/system" 0 0 0755 0755
  ui_print "- CLI wrapper installed: /system/bin/airdropctl"
fi

mkdir -p /data/adb/xiaomi15-airdrop
chmod 0700 /data/adb/xiaomi15-airdrop
# Never carry over auto-load settings from older installs: start safe.
if [ -f /data/adb/xiaomi15-airdrop/config.env ]; then
  sed -i -e "s/^AUTO_START=.*/AUTO_START='0'/" -e "s/^LOAD_AT_BOOT=.*/LOAD_AT_BOOT='0'/" /data/adb/xiaomi15-airdrop/config.env
fi
rm -f /data/adb/xiaomi15-airdrop/.load_pending

rm -f /data/adb/xiaomi15-airdrop/.apk_installed
if [ -f "$MODPATH/xiaomi15-airdrop.apk" ] && [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ]; then
  ui_print "- Installing companion app..."
  out="$(pm install -r "$MODPATH/xiaomi15-airdrop.apk" 2>&1)"
  case "$out" in
    *Success*)
      ui_print "- Companion app installed/updated"
      touch /data/adb/xiaomi15-airdrop/.apk_installed
      ;;
    *UPDATE_INCOMPATIBLE*|*signatures*)
      ui_print "- Old app has a different signature: replacing it"
      pm uninstall com.th0rgal.razrairdrop >/dev/null 2>&1
      if pm install "$MODPATH/xiaomi15-airdrop.apk" 2>&1 | grep -q Success; then
        ui_print "- Companion app installed"
        touch /data/adb/xiaomi15-airdrop/.apk_installed
      else
        ui_print "- Companion app install deferred to next boot"
      fi
      ;;
    *)
      ui_print "- Companion app install deferred to next boot"
      ;;
  esac
fi

ui_print "- Installed. The Wi-Fi driver is NOT swapped at boot by default."
ui_print "- Grant root to the 'AirDrop' app in KernelSU when asked."
ui_print "- Terminal CLI (as root): su -c 'airdropctl status' (or 'airdropctl help')"
