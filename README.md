# qualcomm-airdrop

**Apple AirDrop (send *and* receive) on Android phones with a Qualcomm Wi-Fi chip**, without replacing the stock firmware and while normal Wi-Fi stays connected.

> **Tested on:** Motorola **Razr 60 Ultra** (`leap_geuw`), **Snapdragon 8 Elite** (SM8750), Qualcomm FastConnect 7900 / **WCN7851** (`peach_v2`) Wi-Fi 7, Android 15, kernel `6.6.46-android15-8`, rooted with Magisk, SELinux **Enforcing**.
> Interoperability verified with an iPhone Air, an iPhone 13 mini and an Apple-silicon MacBook Air.

Status: **experimental but working end to end.** The iPhone sees the Razr as an AirDrop target and sends photos and videos to it (they land in `Downloads/AirDrop` and show up in Gallery). The Razr also discovers Apple devices and sends files to them from the Android share sheet.

---

## How it works

Apple devices talk AirDrop over **AWDL** (Apple Wireless Direct Link), a proprietary 802.11 peer-to-peer protocol. Qualcomm firmware does not implement AWDL, but WCN7851 can (a) inject raw frames and (b) run a monitor/NDI virtual device alongside the normal station interface. This project uses that:

```
 iPhone ──AWDL action frames + QoS data (ch 6 / 149)──┐
                                                       ▼
 ┌──────────────── Qualcomm WCN7851 firmware (stock, unmodified) ───────────────┐
 │  wlan0 (normal Wi-Fi STA)          awdlndi0 (NDI vdev)   awdlmon0 (monitor)  │
 └───────────────────────────────────────────────────────────────────────────────┘
                     ▲  patched qca_cld3_peach_v2-awdl.ko (loaded from RAM)
                     │  - raw 00:17:f2 action-frame + QoS-data TX bypass
                     │  - HW ACK RX filter for the AWDL MAC
                     │  - concurrent STA + NDI + monitor (DBS)
 ┌───────────────────┴──────────── userspace (root) ────────────────────────────┐
 │ owly standalone  : AWDL state machine (sync, PSF/MIF, peers) ⇄ TAP awdl0      │
 │ owly receive     : AirDrop HTTPS/TLS server (/Discover /Ask /Upload) :8771    │
 │ owly browse/send : mDNS _airdrop._tcp discovery + sender                      │
 │ airdropd/ctl     : control daemon, state.json IPC, MediaScanner, SoftAP check │
 └──────────────────────────────────────────────────────────────────────────────┘
                     ▲
   Android app: Quick Settings tile, settings page, "AirDrop" share target,
   BLE AirDrop wake beacon (Apple 0x004C type 0x05) to wake nearby iPhones
```

Components:

| Path | What |
|---|---|
| `patches/0001-qcacld-3.0-sm8750-concurrent-awdl.patch` | qcacld-3.0 host driver: AWDL netdevs, raw TX bypass, RX filter, MAC-slot lifecycle, tunables (`awdl_*` module params) |
| `patches/0002-qca-wifi-host-cmn-peach-awdl-mon-coexist.patch` | qca-wifi-host-cmn: monitor-mode coexistence on Peach |
| `patches/0003`, `0004` (applied to [t4t5/omdrop-owl](https://github.com/t4t5/omdrop-owl), MIT) | static musl build, Android FUSE rename fallback, `owly standalone` (no D-Bus/nl80211), QoS-data framing, Android IPv6 policy routing |
| `scripts/build/` | reproducible builds: driver (`build_all.sh`, ABI check `verify_ko_abi.py`), `build_owly.sh`, `build_android_apk.sh`, `package_magisk_module.sh` |
| `magisk-module/` | RAM-only Magisk/KernelSU module: loads the patched `.ko` from `/data`, sepolicy rules, `airdropctl`/`airdropd` |
| `android-app/` | Kotlin/Compose companion app (QS tile, settings, share sheet, BLE wake) |
| `stock-artifacts/` | Razr stock kernel config, vendor config fragments, `Module.symvers`, stock `.ko` ABI dump |
| `scripts/gate0`, `scripts/gate2` | firmware feasibility probes and bring-up scripts |
| `docs/AWDL-SPEC.md`, `docs/NOTES.md`, `HANDOFF.md` | design spec, gate receipts, findings and limitations |

## Safety model

- **Nothing in `/vendor`, `/vendor_dlkm` or `/boot` is modified.** The patched driver is `rmmod`/`insmod`-ed from `/data/local/tmp/awdl/`. A reboot always brings back stock Wi-Fi.
- SELinux stays **Enforcing**. The module ships a minimal `sepolicy.rule`.
- `wlan0` keeps working at the same time (2.4/5 GHz DBS).

## Install (Razr 60 Ultra, stock Android 15 `V2VL35.42-*`)

1. Root with Magisk (or KernelSU).
2. Download `razr-airdrop-magisk-v1.0.0.zip` and `razr-airdrop.apk` from the [Releases](../../releases) page, and check `SHA256SUMS`.
3. Flash the zip in Magisk, reboot, and install the APK. Grant it Superuser and the Nearby/Bluetooth permissions.
4. Add the **AirDrop** Quick Settings tile. Modes: *Off*, *Ask*, *Auto-accept*, *Send only*.

CLI (root): `airdropctl status | set-mode auto | set-config --channel 149 | browse 10 | send --to <name> file…`

The **driver `.ko` only loads on the exact kernel/vendor build it was built against** (modversions + struct-layout checked). For any other build, rebuild it from source.

## Building

```sh
scripts/build/build_all.sh            # fetches clang-r510928 + Motorola MMI-V2VL35.42 sources, builds baseline + AWDL .ko, ABI-verifies
scripts/build/build_owly.sh           # clones omdrop-owl, applies patches 0003/0004, static aarch64-musl build
scripts/build/build_android_apk.sh
scripts/build/package_magisk_module.sh
```

## Porting to other Qualcomm devices

This should carry over to other phones that use the **qcacld-3.0** host driver (FastConnect 6900/7800/7900, e.g. WCN6855/WCN7850/WCN7851) and where you can root and load modules:

1. Get the exact vendor kernel tag (Motorola, Xiaomi, OnePlus etc. publish `qcacld-3.0` / `qca-wifi-host-cmn` sources) and the device's `/proc/config.gz`.
2. Rebuild the stock driver unmodified first, and get **byte-identical struct layouts / modversion CRCs** (`verify_ko_abi.py`). Vendor config fragments matter: on the Razr, a missing `CONFIG_NL80211_TESTMODE` shifted `cfg80211_ops` by 16 bytes and broke probing.
3. Apply `0001`/`0002`. Expect to adapt hunks to the driver version, chip (`peach`, `kiwi`, `hamilton`…) and DBS policy.
4. Run the Gate 0 probes (`scripts/gate0/`) to confirm the firmware transmits `00:17:f2` vendor action frames and unassociated QoS data. That's the go/no-go test.

Reports for other devices are welcome. Please include the chip, driver version and firmware string.

## Known limitations

- **Throughput is far below iPhone↔iPhone.** Data goes through a monitor interface plus a userspace TAP, so there is no Block-Ack/A-MPDU aggregation, and the Razr's reply frames go out at legacy rates. See `docs/NOTES.md` for the analysis and the roadmap (VHT TX rates, advertising HT/VHT capabilities, following the peer's channel sequence, moving data to the NDI vdev).
- **Discovery by iPhones can take several seconds.** The Razr announces on a fixed schedule (on a single channel) and doesn't follow the iPhone's AWDL channel sequence.
- Hotspot (SoftAP) and AWDL can't run at the same time on WCN7851.
- Built against one specific Motorola firmware build. An OTA update means rebuilding the `.ko`.

## Credits & license

- AWDL/AirDrop userspace: [t4t5/omdrop-owl](https://github.com/t4t5/omdrop-owl) (MIT), building on the [Open Wireless Link](https://owlink.org/) research (SEEMOO, TU Darmstadt).
- Driver patches modify Qualcomm qcacld-3.0 / qca-wifi-host-cmn (GPL-2.0 / ISC dual-licensed source as shipped by Motorola).
- Apple, AirDrop and AWDL are trademarks of Apple Inc. This is an independent interoperability project with no affiliation to Apple, Qualcomm or Motorola.

Original scripts and app in this repo: MIT. Kernel patches: GPL-2.0, matching the files they modify.
