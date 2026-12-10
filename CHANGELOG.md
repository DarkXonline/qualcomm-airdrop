# Changelog

All notable changes for the **Xiaomi 15 (`dada`)** port of `qualcomm-airdrop` are documented here.
Upstream `v1.0.0` (`Th0rgal/qualcomm-airdrop`) provides the original Motorola Razr 60 Ultra SM8750/WCN7851 implementation.

---

## [v1.9.1] — On-Demand `airdropd` (Zero Idle Battery Drain)
- **On-Demand Supervisor Lifecycle (`service.sh`, `airdropctl`, `airdropd`):**
  - Removed unconditional boot-time startup of `airdropd` when `AUTO_START=0`.
  - `airdropctl` now starts `airdropd` automatically when starting AirDrop (`start`, `ensure-radio`, `send`) and stops it cleanly when AirDrop turns Off or after an ephemeral send/release finishes.
  - `airdropd` also exits cleanly after ~16 seconds of complete inactivity (and skips periodic 60s `airdropctl status` wakeups while idle), resulting in **0 wakeups and 0 RAM** whenever AirDrop is Off or the stock Wi-Fi driver is restored.

## [v1.9.0] — Mi Share-Style Super Island & History Cancel
- **Super Island Cancel Button:** Added a Mi Share-style circular progress ring (12-o'clock clockwise blue arc on dark-gray track) wrapping a white `X` cancel button on both sending and receiving HyperOS Super Island cards, plus a standard `Cancel` action in the Android notification shade.
- **History Page Cancel:** Active incoming and outgoing transfers on the History screen now show a red-tinted `X` cancel button directly on the row (and a **Cancel transfer** overflow menu item).
- **Real Backend Cancellation:**
  - `airdropctl cancel-send` tracks `send.pid`, terminates in-flight `owly send`, marks `tx_status.tsv` as `cancelled`, cleans up staging/Live Photo temp folders, releases ephemeral radio, and records the transfer as `Cancelled` in History.
  - `airdropctl cancel-receive` cleanly declines pending Ask prompts or aborts active `owly receive` transfers, removes partial `.owly-staging-*` directories, suppresses stale progress broadcasts, and restarts the receiver in the active `ask`/`auto` mode so AirDrop stays discoverable.

## [v1.8.2] — Bidirectional Live Photos (Motion Photo → Apple Live Photo)
- **Xiaomi Motion Photo → Apple Live Photo (`.pvt`):** `LivePhotoEncoder` splits Xiaomi `MVIMG_*.jpg` Motion Photos, strips MotionPhoto XMP, injects an Apple `MakerNote` content-identifier UUID into EXIF, remuxes the embedded video into a QuickTime `.MOV` with a `mebx` `still-image-time` metadata track and movie-level `com.apple.quicktime.content.identifier`, and generates `metadata.plist`.
- **Audio Support (v1.8.1):** Decodes outgoing Motion Photo AAC audio into native Apple QuickTime v2 `lpcm` (4096-frame chunks) so iOS/iPadOS Photos plays Live Photo sound natively.
- **Settings Toggle & Per-Share Checkbox (v1.8.2):** Added a global **Send Motion Photos as Live Photos** switch in Settings (default on) plus a per-share **Send as Live Photo** checkbox directly in the Share sheet whenever Motion Photos are selected.
- **`owly` Sender Support:** Maps `.pvt` bundle directories to `com.apple.private.live-photo-bundle`.

## [v1.7.5] — Incoming Apple Live Photo → Xiaomi Motion Photo with Audio
- **Live Photo Capability Advertisement (`0008-owly-live-photo-capabilities.patch`):** Updated `owly` mDNS flags to `0x3f9` (`SupportsIris` + `SupportsAssetBundle` + gzip upload), added `IsAirDropable: true`, `ReceiverModelName`, and Apple `PFMediaCapabilities` JSON so iOS/iPadOS sends full `.pvt` Live Photo bundles instead of flat JPEGs.
- **Bundle Extraction Fixes:** Skips macOS/iOS AppleDouble directory sidecars (`./._IMG_*.pvt`), supports hardlinked bundle entries, and reports accurate total size for directory bundles.
- **Motion Photo Conversion (`MotionPhotoConverter.kt`):** Converts received `.pvt` / `.photosasset` bundles into Xiaomi Gallery-compatible `MVIMG_*.jpg` Motion Photos, including a pure-Kotlin QuickTime `soun`/`lpcm` (v0/v1/v2) fallback parser + `MediaCodec` AAC LC encoder for Live Photo audio and unmodified HEVC B-frame (`ctts`) timestamps for smooth iPad playback.

## [v1.6.1] — Restore-on-Off & Stability Polish
- Added `--restore-on-off` (`Restore stock Wi-Fi driver when off`) setting to automatically swap back to the stock Xiaomi `.ko` whenever AirDrop is turned off.
- Improved `airdropd` idle/active polling, receiver restart reliability, and Settings/Share sheet UI polish.

## [v1.4.0] — HyperOS Super Island & Transfer History
- **HyperOS Super Island (`AirDropIsland.kt`):** Replaced the legacy `SYSTEM_ALERT_WINDOW` overlay (`AirDropIslandOverlay.kt`) with native Xiaomi HyperOS Focus Notification / Super Island live activities (`miui.focus.param` protocol v3) with Accept/Decline actions and live progress rings.
- **Transfer History (`HistoryScreen.kt`, `HistoryStore.kt`):** Added a persistent transfer history screen with thumbnails, file details, open-in-app / open-folder actions, and MediaStore app-ownership indexing in `airdropd` (no broad storage permissions needed).
- **Security Hardening:** Protected `AirDropBroadcastReceiver` with a signature-level permission (`com.th0rgal.razrairdrop.permission.CONTROL`).

## [v1.2.0] — Live Speed Profiles & Accurate Progress Reporting
- **`owly` Progress & Large Transfers (`0007-owly-android-progress-and-large-transfers.patch`):** Emits machine-readable `rx_status.tsv` / `tx_status.tsv` progress updates consumed by `airdropd`, replacing log scraping.
- **Live Speed Profiles:** Added switchable `max` (HT MCS7 65 Mbps + A-MSDU), `fast` (HT MCS4 39 Mbps + A-MSDU), and `compatible` (legacy OFDM 6 Mbps) TX profiles via `airdropctl set-config --speed`.

## [v1.1.0] — Xiaomi 15 (`dada`) Hardened Port
- Ported RAM-only concurrent AWDL driver (`qca_cld3_peach_v2-awdl.ko`, `5.2.1.119O`) to **Xiaomi 15 (`dada`)** running `xiaomi.eu OS3.0.307.0.WOCCNXM` on kernel `6.6.118-android15-Wild` (KernelSU / Magisk).
- Added device-specific patch (`patches/dada/0002-qca-wifi-host-cmn-peach-awdl-mon-coexist-5.2.1.119O.patch`), ABI verification receipts (`docs/abi-receipts/dada/`), stock config artifacts, and reproducible build scripts (`scripts/build/build_dada_*.sh`, `package_dada_magisk.sh`).
- Hardened module architecture: root-only `/data/local/tmp/awdl` & `/data/adb/xiaomi15-airdrop` (`0700`), strict preflight checks (device, kernel, stock `.ko` SHA-256, dependency modules, SoftAP guard), opt-in boot driver loading, boot-loop marker, and automatic rollback to stock Wi-Fi on any insmod/bring-up failure.
