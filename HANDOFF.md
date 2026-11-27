# Handoff — Motorola Razr 60 Ultra Native AirDrop (`omdrop` / AWDL)

## Final Objective
Run native Apple AirDrop (`omdrop` / AWDL) on the USB-connected **Motorola Razr 60 Ultra** (Snapdragon 8 Elite, WCN7851 Wi-Fi chipset) **concurrently with normal Wi-Fi (`wlan0`)**, using a patched `qca_cld3_peach_v2.ko` loaded dynamically in RAM from `/data/local/tmp/awdl/` (no modification to `/vendor` or `/boot`).

---

## Mandatory Delegation Rule (IMPORTANT — Read First)
All low-level device interaction on the Razr (driver reload tests, USB/ADB shell checks, kernel log inspection, interface/radio probes, `omdrop` RF tests) **MUST** be delegated to the local OpenCode runner (`orbrouter/obliterated`) via:

```bash
cd /home/thomas/.orb/workspaces/perso/razr-airdrop
./scripts/device_runner.sh --tag <short_label> "<clear engineering task>"
```

**Strict boundaries for the orchestrator (this session):**
- **DO** read/edit source files, Kconfig/build scripts (`scripts/build/`), patches (`patches/`), docs (`docs/AWDL-SPEC.md`), and sanitized reports in `reports/`.
- **DO** launch remote compilation workers on `ashur` via `start_mission` when rebuilding `qca_cld3_peach_v2-*.ko` or ARM64 binaries (prefer `backend="opencode", model_override="orbrouter/obliterated"` or `claudecode` for kernel-build workers if needed).
- **DO NOT** directly invoke `adb`, privileged device shell commands, module load/unload commands, or read raw files in `logs/` (`*.raw.log`, `*.stderr.log`). Always ask `./scripts/device_runner.sh` to inspect raw device logs and return a sanitized summary.

---

## Current Status (as of 2026-11-27)

### Completed
1. **Gate 0 (completed & documented)**:
   - RF oracle (`omdrop` / `awdl0`) validated on `m2air`.
   - Stock driver `qca_cld3_peach_v2.ko` (`5.2.1.114E`, kernel `6.6.46-android15-8-gdc5d78f28e6b-ab12946690-4k`, Clang 18.0.0, ThinLTO + CFI + modversions) rejects AWDL Action frames (`00:17:f2`) on `wlan0`/`p2p0` in host `cfg80211_mgmt_tx`, confirming the patched concurrent NDI + WMI RAW TX design in `docs/AWDL-SPEC.md`.
   - Dynamic reload cycle of the stock module in RAM verified cleanly (`wlan0` reconnects automatically).
2. **ABI Extraction & Gate 1 / Gate 2 Build (completed on `ashur`)**:
   - Exact kernel config (`stock-artifacts/razr_kernel.config`), 1,209 `modversions` CRCs (`stock-artifacts/Module.symvers`), and ABI metadata (`stock-artifacts/stock_ko_abi.json`) extracted and committed.
   - Built and archived on `Th0rgal/razr60-ultra-pif`:
     - Branch `feat/awdl-airdrop` (commit `996d086`): build scripts (`scripts/build/gen_ddk_kbuild.py`), patches (`patches/`), specs.
     - Branch `feat/awdl-airdrop-bins` (commit `915714d`): prebuilt artifacts in `build-out/`:
       - `qca_cld3_peach_v2-baseline.ko` (stock driver rebuilt without `PANIC_ON_BUG`)
       - `qca_cld3_peach_v2-awdl.ko` (concurrent AWDL patch: NDI vdev + HW ACK + `awdlmon0` radiotap)
       - Static ARM64 musl binaries: `owly-aarch64-musl`, `owlyd-aarch64-musl`, `omdrop-owl-aarch64-musl`
   - All artifacts are already copied locally in `build-out/` and staged on the device under `/data/local/tmp/awdl/`.

### Current Blocker (Gate 1 Verification)
- Loading `qca_cld3_peach_v2-baseline.ko` succeeds at the ABI/vermagic/modversions level (no crash, no symbol mismatch), **but `__hdd_soc_probe` fails with `err = -5` (`-EIO`)** during CNSS/PCIe initialization, so `wlan0` does not come up.
- Likely cause: a slight Kconfig / compile-define mismatch in `scripts/build/gen_ddk_kbuild.py` compared to Motorola's stock Kleaf build flags.

---

## Immediate Next Steps
1. **Diagnose Gate 1 `__hdd_soc_probe` `-EIO` failure** via `./scripts/device_runner.sh --tag gate1-diag "..."`:
   - Have `device_runner.sh` capture the exact first error line inside `__hdd_soc_probe` / `hdd_wlan_startup` / `cds_open` / `wma_open` when loading `qca_cld3_peach_v2-baseline.ko`, compare module parameters & init sequence against stock, and restore stock Wi-Fi afterwards.
2. **Fix the Kconfig/build flag diff** in `scripts/build/gen_ddk_kbuild.py`, rebuild `baseline.ko` and `awdl.ko` on `ashur`, pull artifacts into `build-out/`, and re-verify Gate 1 (`baseline.ko` loads and `wlan0` reconnects + pings).
3. **Run Gate 2** (`qca_cld3_peach_v2-awdl.ko` + `awdlmon0` + `wlan0` concurrent operation) and **Gate 3** (`owlyd` / `omdrop` live AirDrop exchange between Razr and `m2air`) via `./scripts/device_runner.sh`.
