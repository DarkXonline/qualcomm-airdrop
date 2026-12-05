# qualcomm-airdrop (Xiaomi 15 `dada` Port)

**Native Apple AirDrop (AWDL) on rooted Qualcomm Android phones — stock Wi-Fi firmware, zero `/boot` or `/vendor` modifications, SELinux Enforcing, regular Wi-Fi stays connected.**

This fork extends [`Th0rgal/qualcomm-airdrop`](https://github.com/Th0rgal/qualcomm-airdrop) with a hardened **Xiaomi 15 (`dada`)** port featuring **HyperOS Super Island**, **bidirectional Apple Live Photo ↔ Xiaomi Motion Photo conversion (with audio)**, **Transfer History**, and **Mi Share-style transfer cancellation**.

![iPhone discovering Xiaomi 15 over native AirDrop](docs/assets/xiaomi15-airdrop-demo.jpg)

---

## Supported Devices

| Device | SoC / Wi-Fi Chip | OS / Kernel | Status | Notes |
|---|---|---|---|---|
| **Xiaomi 15** (`dada`) | SM8750 / WCN7851 (`peach_v2`, `5.2.1.119O`) | HyperOS 3 (`xiaomi.eu OS3.0.307.0.WOCCNXM`, `6.6.118`) | ✅ Working | [Prebuilt v1.9.0 release](../../releases) — HyperOS Super Island, Live↔Motion Photos, Cancel |
| **Motorola Razr 60 Ultra** (`leap_geuw`) | SM8750 / WCN7851 (`peach_v2`, `5.2.1.114E`) | Android 15 (`6.6.46`) | ✅ Working | Upstream [`Th0rgal/qualcomm-airdrop`](https://github.com/Th0rgal/qualcomm-airdrop) (`v1.0.0`) |
| *Your Qualcomm phone* | *WCN6855 / WCN7850 / WCN7851 (`qcacld-3.0`)* | *Android 13–16* | 🧪 Untested | Run Gate 0 below & adapt patches |

---

## Xiaomi 15 (`dada`) Highlights

- **Hardened RAM-only kernel swap:** Loads `qca_cld3_peach_v2-awdl.ko` strictly in RAM from `/data/adb/modules/xiaomi15-airdrop/` with strict preflight verification (device, kernel, stock `.ko` SHA-256, required modules, SoftAP check), opt-in boot loading, boot-loop guard, and automatic rollback to the stock Xiaomi driver on failure.
- **Native HyperOS Super Island (`miui.focus.param` v3):** Live Accept/Decline prompts, real-time transfer progress rings, and a **Mi Share-style circular progress-ring `X` cancel button** for both sending and receiving.
- **Bidirectional Live Photo ↔ Motion Photo (with audio):**
  - **iPhone / iPad → Xiaomi 15:** Advertises Apple Live Photo capabilities (`flags 0x3f9`, `SupportsIris`, `SupportsAssetBundle`, `PFMediaCapabilities`), receives full `.pvt` Live Photo bundles, transcodes QuickTime `lpcm` audio to AAC LC, preserves HEVC B-frames, and saves Xiaomi Gallery-compatible `MVIMG_*.jpg` Motion Photos.
  - **Xiaomi 15 → iPhone / iPad:** Splits `MVIMG_*.jpg` Motion Photos into `.pvt` bundles with Apple `MakerNote` UUIDs, QuickTime `.MOV` (`mebx` `still-image-time` + native Apple QuickTime v2 `lpcm` audio), and `metadata.plist` — with both a global Settings toggle and a per-share **Send as Live Photo** checkbox.
- **Transfer History & Active Cancel:** Persistent history screen with thumbnails (via MediaStore ownership handoff, no broad storage permissions), open/folder actions, and a one-tap Cancel button on in-flight transfers.
- **Live Speed Profiles:** Switch between `max` (HT MCS7 65 Mbps + A-MSDU), `fast` (HT MCS4 39 Mbps + A-MSDU), and `compatible` (OFDM 6 Mbps) on the fly.

See [`CHANGELOG.md`](CHANGELOG.md) for the full `v1.1.0` → `v1.9.0` revision history.

---

## Install (Xiaomi 15 `dada` — `xiaomi.eu OS3.0.307.0.WOCCNXM`, Kernel `6.6.118`)

> **Important:** The prebuilt `qca_cld3_peach_v2-awdl.ko` is ABI-matched specifically to `xiaomi.eu OS3.0.307.0.WOCCNXM` + kernel `6.6.118`. `airdropctl` verifies the stock driver SHA-256 before swapping and will refuse to load if your ROM/kernel differs.

1. Download `xiaomi15-dada-airdrop-v1.9.0-OS3.0.307.0-k6.6.118.zip` (and optionally `xiaomi15-airdrop-v1.9.0.apk`) from [Releases](../../releases) and verify `SHA256SUMS.txt`.
2. Flash the zip in **KernelSU** or **Magisk** and reboot.
3. Install the companion APK (also bundled inside the module zip), grant **Superuser**, **Notifications**, and **Nearby Devices** permissions.
4. *(Optional, for Super Island)* Ensure Focus Notifications / Super Island is allowed for the app if restricted by HyperOS region rules.
5. Add the **AirDrop** Quick Settings tile (*Off*, *Ask*, *Auto-accept*, *Send only*), or control via root CLI:

```sh
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl status"
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl set-mode ask"
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl set-config --channel 6 --speed max"
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl browse 10"
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl send --to 'iPhone' /sdcard/Download/photo.jpg"
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl cancel-send"
su -c "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl cancel-receive"
```

---

## How It Works

```
┌──────────────────────────────────────────────────────────────────────────┐
│  Android App  : HyperOS Super Island + BLE Continuity wake + QS Tile +   │
│                 Share Sheet + Live↔Motion Photo + Transfer History       │
├──────────────────────────────────────────────────────────────────────────┤
│  owly + airdropd/ctl : AWDL TAP (awdl0) + mDNS + HTTPS/TLS server :8771  │
├──────────────────────────────────────────────────────────────────────────┤
│  RAM-only qcacld-3.0 patches : awdlndi0 + awdlmon0 + raw TX bypass       │
│                                + HW RX MAC filter (WMI ACK)              │
├──────────────────────────────────────────────────────────────────────────┤
│  Stock Qualcomm Wi-Fi FW (unmodified) : wlan0 DBS stays connected        │
└──────────────────────────────────────────────────────────────────────────┘
```

Inspect the patches directly:
- [`patches/0001-qcacld-3.0-sm8750-concurrent-awdl.patch`](patches/0001-qcacld-3.0-sm8750-concurrent-awdl.patch) — concurrent NDI + monitor vdevs, raw `00:17:f2` Action + `0x0088` QoS Data TX bypass, `WMI_VDEV_ADD_MAC_ADDR_TO_RX_FILTER_CMDID` HW ACK filter, and `awdl_*` sysfs tunables.
- [`patches/dada/0002-qca-wifi-host-cmn-peach-awdl-mon-coexist-5.2.1.119O.patch`](patches/dada/0002-qca-wifi-host-cmn-peach-awdl-mon-coexist-5.2.1.119O.patch) — monitor-mode coexistence on Xiaomi 15 `peach_v2` (`5.2.1.119O`).
- [`patches/0003`–`0008`](patches/) — `omdrop-owl` static musl build, Android FUSE `renameat2` fallback, `owly standalone`, periodic mDNS re-announce, upload watchdog, TSV live progress, and Apple Live Photo (`0x3f9` / `.pvt`) support.

---

## Build from Source (Xiaomi 15 `dada`)

```sh
scripts/build/build_dada_ko.sh          # builds & ABI-verifies qca_cld3_peach_v2-awdl.ko
scripts/build/build_dada_userspace.sh   # patches omdrop-owl (0003..0008) & builds static aarch64-musl owly
cd android-app && ./gradlew assembleRelease
scripts/build/package_dada_magisk.sh    # assembles Magisk/KernelSU zip + SHA256SUMS.txt
```

### 2-Minute Gate 0 Quickstart (Porting to Another Qualcomm Phone)

Before compiling anything for a new device, verify over `adb` (root) that your phone runs `qcacld-3.0` and supports raw AWDL frames:

```sh
./scripts/gate0/razr_recon.sh
adb push scripts/gate0/nl80211_safe_probe.py /data/local/tmp/
adb shell 'su -c "python3 /data/local/tmp/nl80211_safe_probe.py --mode list"'
adb shell 'su -c "python3 /data/local/tmp/nl80211_safe_probe.py --iface wlan0 --mode action --freqs 5220,5745,2437 --count 10"'
adb shell 'su -c "python3 /data/local/tmp/nl80211_safe_probe.py --iface wlan0 --mode data   --freqs 5220,5745,2437 --count 10"'
```

See [`docs/NOTES.md`](docs/NOTES.md) and [`docs/AWDL-SPEC.md`](docs/AWDL-SPEC.md) for deep field notes and ABI porting guidance.

---

## Known Limitations

- **Fixed-channel discovery latency:** Announces on a single configured channel (Ch 6 / 44 / 149) rather than dynamically hopping the peer's AWDL channel sequence, so initial discovery can take a few seconds.
- **No simultaneous SoftAP hotspot:** WCN7851 cannot run SoftAP and the AWDL monitor vdev concurrently.
- **Kernel/ROM coupling:** Because `qca_cld3_peach_v2-awdl.ko` is an out-of-tree kernel module, it must be rebuilt after ROM or kernel OTA updates.

---

## Credits & License

- Original Qualcomm SM8750/WCN7851 port and upstream repository: **[`Th0rgal/qualcomm-airdrop`](https://github.com/Th0rgal/qualcomm-airdrop)** (MIT).
- AWDL / AirDrop userspace built on **[`t4t5/omdrop-owl`](https://github.com/t4t5/omdrop-owl)** (MIT) and the **[`seemoo-lab/owl`](https://github.com/seemoo-lab/owl)** / [Open Wireless Link](https://owlink.org/) research (SEEMOO, TU Darmstadt).
- Kernel patches modify Qualcomm `qcacld-3.0` / `qca-wifi-host-cmn` (GPL-2.0 / ISC dual-licensed source).
- **License:** Original scripts, Magisk module, and Android app in this repo are **MIT**; kernel patches are **GPL-2.0** matching the files they modify.
- Apple, AirDrop, and AWDL are trademarks of Apple Inc. Independent interoperability project, unaffiliated with Apple, Qualcomm, Motorola, or Xiaomi.
