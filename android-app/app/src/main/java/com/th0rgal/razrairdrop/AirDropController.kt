package com.th0rgal.razrairdrop

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.TileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Inferred device category used to pick the right icon in the UI. */
enum class DeviceKind { PHONE, LAPTOP, TABLET, OTHER }

/** Infer [DeviceKind] from a human-readable device name or model string. */
fun inferDeviceKind(name: String): DeviceKind {
    val lower = name.lowercase()
    return when {
        lower.contains("iphone") || lower.contains("razr") || lower.contains("pixel") ||
            lower.contains("xiaomi") || lower.contains("mi ") ||
            lower.contains("galaxy") || lower.contains("phone") -> DeviceKind.PHONE
        lower.contains("macbook") || lower.contains("imac") || lower.contains("mac") ||
            lower.contains("m2air") || lower.contains("laptop") -> DeviceKind.LAPTOP
        lower.contains("ipad") || lower.contains("tablet") -> DeviceKind.TABLET
        else -> DeviceKind.OTHER
    }
}

enum class ReceiveMode(val wire: String, val label: String) {
    OFF("off", "Off"),
    ASK("ask", "Ask"),
    AUTO("auto", "Auto-accept");

    companion object {
        fun fromWire(value: String?): ReceiveMode = when (value?.lowercase()) {
            "ask" -> ASK
            "auto" -> AUTO
            else -> OFF
        }
    }
}

data class AirDropPeer(
    val id: String,
    val name: String,
    val mac: String?,
    val rssi: Int?,
    val discoveredViaAirDrop: Boolean = false,
    val kind: DeviceKind = DeviceKind.OTHER,
) {
    /** Human name first; falls back to MAC then raw id — never leads with an address when a name is known. */
    val displayTitle: String
        get() = name.ifBlank { mac ?: id }

    /** Subtitle line: RSSI + MAC/status in a subtle secondary position. */
    val displaySubtitle: String
        get() = buildString {
            rssi?.let { append("${it} dBm") }
            mac?.let {
                if (isNotEmpty()) append("  ·  ")
                append(it)
            }
            if (isEmpty() && !discoveredViaAirDrop) append("AWDL only")
        }
}

data class AirDropState(
    val moduleInstalled: Boolean = true,
    val rootAvailable: Boolean = true,
    val driverLoaded: Boolean = false,
    val awdlEnabled: Boolean = false,
    val awdlStatus: String = "",
    val standaloneRunning: Boolean = false,
    val receiveRunning: Boolean = false,
    val daemonRunning: Boolean = false,
    val discoverable: Boolean = false,
    val mode: ReceiveMode = ReceiveMode.OFF,
    val preferredMode: ReceiveMode = ReceiveMode.ASK,
    val deviceName: String = "Xiaomi 15",
    val downloadDir: String = "/sdcard/Download/AirDrop",
    val channel: Int = 6,
    val freq: Int = 2437,
    val mac: String = "02:17:f2:60:00:02",
    val autoStart: Boolean = false,
    val loadAtBoot: Boolean = false,
    val restoreOnOff: Boolean = false,
    val speedProfile: String = "max",
    val pendingRequest: String = "",
    val lastError: String = "",
    val peers: List<AirDropPeer> = emptyList(),
)

data class SendResult(
    val ok: Boolean,
    val message: String,
)

object AirDropController {
    private val CTL_CANDIDATES = listOf(
        "/data/adb/modules/xiaomi15-airdrop/bin/airdropctl",
        "/data/adb/modules/razr-airdrop/bin/airdropctl",
        "/data/local/tmp/awdl/airdropctl",
    )

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun resolveCtlCommand(subcommand: String): String {
        val checks = CTL_CANDIDATES.joinToString(" || ") { path ->
            "[ -x $path ] && exec $path $subcommand"
        }
        return "$checks || { echo '{\"module_missing\":true}'; exit 127; }"
    }

    private data class ExecOutput(val exitCode: Int, val stdout: String, val stderr: String)

    // ── State cache (fed by airdropd broadcasts and by every successful status call) ──

    @Volatile private var appContext: Context? = null
    @Volatile private var cachedState: AirDropState? = null
    @Volatile private var cachedAt: Long = 0L
    private val _stateFlow = MutableStateFlow<AirDropState?>(null)
    /** Emits every time fresh state arrives (from a command result or a daemon broadcast). */
    val stateFlow: StateFlow<AirDropState?> = _stateFlow

    private const val PREFS = "airdrop_state"
    private const val KEY_JSON = "state_json"
    private const val KEY_AT = "state_at"

    fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    private fun storeState(state: AirDropState, raw: String?) {
        cachedState = state
        cachedAt = System.currentTimeMillis()
        _stateFlow.value = state
        if (raw != null) {
            appContext?.let { ctx ->
                runCatching {
                    ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString(KEY_JSON, raw).putLong(KEY_AT, cachedAt).apply()
                }
            }
        }
    }

    /** Parse + cache a state.json payload pushed by the daemon. */
    fun cacheStateJson(raw: String): AirDropState? =
        runCatching { parseStateJson(raw) }.getOrNull()?.also { storeState(it, raw) }

    /**
     * Last known state. [maxAgeMs] limits how stale it may be (default 20 s);
     * pass Long.MAX_VALUE for an instant first paint.
     */
    fun readCachedState(maxAgeMs: Long = 20_000L): AirDropState? {
        val now = System.currentTimeMillis()
        cachedState?.let { if (now - cachedAt <= maxAgeMs) return it }
        val ctx = appContext ?: return null
        return runCatching {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val at = prefs.getLong(KEY_AT, 0L)
            val raw = prefs.getString(KEY_JSON, null)
            if (raw == null || now - at > maxAgeMs) null else parseStateJson(raw)
        }.getOrNull()
    }

    // ── Root command execution ──

    private suspend fun runCtl(subcommand: String, timeoutMs: Long = 30_000L): ExecOutput =
        runRoot(resolveCtlCommand(subcommand), timeoutMs)

    /**
     * Run a command through KernelSU/Magisk `su`.
     *
     * airdropctl starts long-lived background daemons (owly, the receive FIFO holder).
     * Even when they redirect their output, any inherited pipe would keep stdout open
     * forever, so we never wait for EOF: we wait for the `su` process itself to exit
     * (bounded by [timeoutMs]), then collect whatever output has arrived and close the
     * pipes. This is what used to leave the UI stuck on "Updating Radio…".
     */
    private suspend fun runRoot(command: String, timeoutMs: Long = 30_000L): ExecOutput = withContext(Dispatchers.IO) {
        val proc = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (e: Exception) {
            return@withContext ExecOutput(-1, "", e.message ?: "Failed to invoke su")
        }
        runCatching { proc.outputStream.close() }
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val tOut = thread(isDaemon = true, name = "su-stdout") { runCatching { proc.inputStream.copyTo(out) } }
        val tErr = thread(isDaemon = true, name = "su-stderr") { runCatching { proc.errorStream.copyTo(err) } }
        val finished = runCatching { proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) runCatching { proc.destroy() }
        tOut.join(1_500)
        tErr.join(300)
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        val code = if (finished) runCatching { proc.exitValue() }.getOrDefault(1) else 124
        val stdout = synchronized(out) { out.toString(Charsets.UTF_8.name()) }.trim()
        val stderr = synchronized(err) { err.toString(Charsets.UTF_8.name()) }.trim()
        if (!finished) {
            ExecOutput(code, stdout, stderr.ifBlank { "Timed out waiting for airdropctl (${timeoutMs / 1000}s)" })
        } else {
            ExecOutput(code, stdout, stderr)
        }
    }

    suspend fun getStatus(): AirDropState {
        val res = runCtl("status")
        return parseCommandState(res)
    }

    suspend fun loadDriver(force: Boolean = false): AirDropState {
        val arg = if (force) "load --force" else "load"
        val res = runCtl(arg, timeoutMs = 120_000L)
        return parseCommandState(res)
    }

    suspend fun unloadDriver(): AirDropState {
        val res = runCtl("unload", timeoutMs = 120_000L)
        return parseCommandState(res)
    }

    suspend fun toggle(context: Context? = null): AirDropState {
        val res = runCtl("toggle", timeoutMs = 120_000L)
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun setMode(mode: ReceiveMode, context: Context? = null): AirDropState {
        val res = runCtl("set-mode ${mode.wire}", timeoutMs = 120_000L)
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun setConfig(
        deviceName: String,
        downloadDir: String,
        channel: Int,
        speedProfile: String = "max",
        autoStart: Boolean,
        restoreOnOff: Boolean = false,
        context: Context? = null,
    ): AirDropState {
        val cmd = buildString {
            append("set-config")
            append(" --name ").append(shellQuote(deviceName.trim().ifBlank { "Xiaomi 15" }))
            append(" --dir ").append(shellQuote(downloadDir.trim().ifBlank { "/sdcard/Download/AirDrop" }))
            append(" --channel ").append(channel)
            append(" --speed ").append(shellQuote(speedProfile))
            append(" --auto-start ").append(if (autoStart) "1" else "0")
            append(" --restore-on-off ").append(if (restoreOnOff) "1" else "0")
        }
        val res = runCtl(cmd, timeoutMs = 120_000L)
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun ensureRadio(): AirDropState {
        val res = runCtl("ensure-radio", timeoutMs = 120_000L)
        return parseCommandState(res)
    }

    suspend fun releaseRadio(): AirDropState {
        val res = runCtl("release-radio")
        return parseCommandState(res)
    }

    suspend fun browse(seconds: Int = 5): Pair<List<AirDropPeer>, String?> {
        val res = runCtl("browse $seconds", timeoutMs = (seconds + 15) * 1000L)
        if (res.exitCode == 127) {
            return emptyList<AirDropPeer>() to "Magisk module xiaomi15-airdrop is not installed."
        }
        if (res.exitCode == -1) {
            return emptyList<AirDropPeer>() to "Root (su) is unavailable."
        }
        val jsonLine = extractJsonLine(res.stdout) ?: return emptyList<AirDropPeer>() to (
            res.stderr.ifBlank { res.stdout.ifBlank { "No response from airdropctl browse" } }
        )
        return runCatching {
            val obj = JSONObject(jsonLine)
            val merged = linkedMapOf<String, AirDropPeer>()

            // 1. Parse owly browse output lines (AirDrop /Discover responders)
            val rawLines = obj.optJSONArray("raw_lines") ?: JSONArray()
            val macRegex = Regex("([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})")
            val ipv6LinkLocalRegex = Regex("\\[?(fe80::[0-9a-fA-F:]+)(?:%[^\\]\\s:]+)?\\]?(?::\\d+)?", RegexOption.IGNORE_CASE)
            // Noise prefixes that owly sometimes emits before or after the peer name
            val noiseLinePrefix = Regex("^(trying AWDL peer|using fixed-channel|waiting for|no AirDrop)", RegexOption.IGNORE_CASE)
            for (i in 0 until rawLines.length()) {
                val line = rawLines.optString(i).trim()
                if (line.isBlank()) continue
                if (noiseLinePrefix.containsMatchIn(line)) continue

                val explicitMac = macRegex.find(line)?.groupValues?.get(1)?.lowercase()
                val ipv6Match = ipv6LinkLocalRegex.find(line)?.groupValues?.get(1)
                val mac = explicitMac ?: ipv6Match?.let { eui64MacFromLinkLocal(it) }

                // owly browse lines: "<Name>\t[fe80::...]:port  flags=0x…"  OR
                //                   "<Name>  <fe80::…>  flags=0x…"
                // Strip addresses / flags; take the leading human-readable name.
                val cleanedName = line
                    .replace(ipv6LinkLocalRegex, "")
                    .replace(Regex("flags=0x[0-9a-fA-F]+", RegexOption.IGNORE_CASE), "")
                    .replace(macRegex, "")
                    // Split on first tab to isolate name in tab-separated formats
                    .substringBefore('\t')
                    .replace(Regex("\\s+"), " ")
                    .trim(' ', '\t', '-', '(', ')', ':', '[', ']')

                val name = cleanedName.ifBlank { mac ?: line }
                val key = mac ?: name
                merged[key] = AirDropPeer(
                    id = key,
                    name = name,
                    mac = mac,
                    rssi = null,
                    discoveredViaAirDrop = true,
                    kind = inferDeviceKind(name),
                )
            }

            // 2. Merge AWDL peers from peers.txt (enriches MAC / RSSI and ensures raw AWDL peers appear)
            val peersArr = obj.optJSONArray("peers") ?: JSONArray()
            for (i in 0 until peersArr.length()) {
                val p = peersArr.optJSONObject(i) ?: continue
                val mac = p.optString("mac").trim().lowercase()
                if (mac.isBlank()) continue
                val name = p.optString("name").trim()
                val rssi = if (p.isNull("rssi")) null else p.optInt("rssi")
                val existing = merged[mac]
                if (existing != null) {
                    // Prefer the AirDrop-discovered human name; enrich with RSSI from peers.txt
                    val bestName = existing.name.ifBlank { name }
                    merged[mac] = existing.copy(
                        name = bestName,
                        rssi = rssi ?: existing.rssi,
                        kind = inferDeviceKind(bestName),
                    )
                } else {
                    merged[mac] = AirDropPeer(
                        id = mac,
                        name = name,
                        mac = mac,
                        rssi = rssi,
                        discoveredViaAirDrop = false,
                        kind = inferDeviceKind(name),
                    )
                }
            }
            merged.values.toList() to null
        }.getOrElse { e ->
            emptyList<AirDropPeer>() to (e.message ?: "Failed to parse browse output")
        }
    }

    suspend fun sendFiles(peer: AirDropPeer, filePaths: List<String>): SendResult {
        if (filePaths.isEmpty()) return SendResult(false, "No files to send")
        val targetArgs = when {
            !peer.mac.isNullOrBlank() -> "--mac ${shellQuote(peer.mac)}"
            peer.name.isNotBlank() -> "--to ${shellQuote(peer.name)}"
            else -> ""
        }
        val quotedFiles = filePaths.joinToString(" ") { shellQuote(it) }
        val res = runCtl("send $targetArgs -- $quotedFiles", timeoutMs = 2 * 60 * 60_000L)
        return parseSendResult(res)
    }

    suspend fun sendUrl(peer: AirDropPeer, url: String): SendResult {
        val targetArgs = when {
            !peer.mac.isNullOrBlank() -> "--mac ${shellQuote(peer.mac)}"
            peer.name.isNotBlank() -> "--to ${shellQuote(peer.name)}"
            else -> ""
        }
        val res = runCtl("send $targetArgs --url ${shellQuote(url)}", timeoutMs = 10 * 60_000L)
        return parseSendResult(res)
    }

    suspend fun acceptIncoming(context: Context? = null): Boolean {
        val res = runCtl("accept")
        context?.let { requestTileSync(it) }
        return res.exitCode == 0
    }

    suspend fun declineIncoming(context: Context? = null): Boolean {
        val res = runCtl("decline")
        context?.let { requestTileSync(it) }
        return res.exitCode == 0
    }

    suspend fun cancelSend(): Boolean {
        val res = runCtl("cancel-send", timeoutMs = 15_000L)
        return res.exitCode == 0
    }

    suspend fun cancelReceive(context: Context? = null): Boolean {
        val res = runCtl("cancel-receive", timeoutMs = 15_000L)
        context?.let { requestTileSync(it) }
        return res.exitCode == 0
    }

    suspend fun readLogs(): String {
        val res = runCtl("logs")
        return res.stdout.ifBlank { res.stderr.ifBlank { "No logs yet." } }
    }

    fun requestTileSync(context: Context) {
        runCatching {
            TileService.requestListeningState(
                context,
                ComponentName(context, AirDropTileService::class.java),
            )
        }
    }

    private fun parseSendResult(res: ExecOutput): SendResult {
        val jsonLine = extractJsonLine(res.stdout)
        if (jsonLine != null) {
            runCatching {
                val obj = JSONObject(jsonLine)
                val ok = obj.optBoolean("ok", res.exitCode == 0)
                val msg = obj.optString("output")
                    .ifBlank { obj.optString("error") }
                    .ifBlank { if (ok) "Sent via AirDrop" else "Transfer failed (exit ${res.exitCode})" }
                return SendResult(ok, msg)
            }
        }
        val fallback = (res.stdout + "\n" + res.stderr).trim()
            .ifBlank { if (res.exitCode == 0) "Sent via AirDrop" else "Transfer failed (exit ${res.exitCode})" }
        return SendResult(res.exitCode == 0, fallback)
    }

    private fun parseCommandState(res: ExecOutput): AirDropState {
        if (res.exitCode == -1) {
            return (readCachedState(Long.MAX_VALUE) ?: AirDropState()).copy(
                rootAvailable = false,
                lastError = "Root access (su) required. Grant root in Magisk / KernelSU.",
            )
        }
        if (res.exitCode == 127 || res.stdout.contains("\"module_missing\":true")) {
            return AirDropState(
                moduleInstalled = false,
                rootAvailable = true,
                lastError = "Flash xiaomi15-dada-airdrop-magisk zip in Magisk / KernelSU and reboot.",
            )
        }
        val jsonLine = extractJsonLine(res.stdout)
        if (jsonLine != null) {
            return runCatching { parseStateJson(jsonLine).also { storeState(it, jsonLine) } }.getOrElse {
                AirDropState(lastError = "Malformed status JSON: ${it.message}")
            }
        }
        return (readCachedState(Long.MAX_VALUE) ?: AirDropState()).copy(
            lastError = res.stderr.ifBlank { res.stdout.ifBlank { "Command failed (exit ${res.exitCode})" } },
        )
    }

    private fun extractJsonLine(text: String): String? =
        text.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") && it.endsWith("}") }

    /**
     * Derive the 6-byte MAC address from an EUI-64 IPv6 link-local address
     * (e.g. fe80::1c57:dcff:fee0:54d7 -> 1e:57:dc:e0:54:d7).
     */
    private fun eui64MacFromLinkLocal(addr: String): String? = runCatching {
        val bytes = java.net.InetAddress.getByName(addr).address
        if (bytes.size != 16) return null
        if ((bytes[11].toInt() and 0xff) != 0xff || (bytes[12].toInt() and 0xff) != 0xfe) return null
        val b0 = (bytes[8].toInt() and 0xff) xor 0x02
        val b1 = bytes[9].toInt() and 0xff
        val b2 = bytes[10].toInt() and 0xff
        val b3 = bytes[13].toInt() and 0xff
        val b4 = bytes[14].toInt() and 0xff
        val b5 = bytes[15].toInt() and 0xff
        "%02x:%02x:%02x:%02x:%02x:%02x".format(b0, b1, b2, b3, b4, b5)
    }.getOrNull()

    private fun parseStateJson(raw: String): AirDropState {
        val obj = JSONObject(raw)
        val peersArr = obj.optJSONArray("peers") ?: JSONArray()
        val peers = buildList {
            for (i in 0 until peersArr.length()) {
                val p = peersArr.optJSONObject(i) ?: continue
                val mac = p.optString("mac").trim()
                if (mac.isNotBlank()) {
                    val name = p.optString("name").trim()
                    add(
                        AirDropPeer(
                            id = mac,
                            name = name,
                            mac = mac,
                            rssi = if (p.isNull("rssi")) null else p.optInt("rssi"),
                            kind = inferDeviceKind(name),
                        )
                    )
                }
            }
        }
        return AirDropState(
            moduleInstalled = true,
            rootAvailable = true,
            driverLoaded = obj.optBoolean("driver_loaded", false),
            awdlEnabled = obj.optBoolean("awdl_enabled", false),
            awdlStatus = obj.optString("awdl_status", ""),
            standaloneRunning = obj.optBoolean("standalone_running", false),
            receiveRunning = obj.optBoolean("receive_running", false),
            daemonRunning = obj.optBoolean("daemon_running", false),
            discoverable = obj.optBoolean("discoverable", false),
            mode = ReceiveMode.fromWire(obj.optString("mode", "off")),
            preferredMode = ReceiveMode.fromWire(obj.optString("preferred_mode", "ask")),
            deviceName = obj.optString("device_name", "Xiaomi 15"),
            downloadDir = obj.optString("download_dir", "/sdcard/Download/AirDrop"),
            channel = obj.optInt("channel", 6),
            freq = obj.optInt("freq", 2437),
            mac = obj.optString("mac", "02:17:f2:60:00:02"),
            autoStart = obj.optBoolean("auto_start", false),
            loadAtBoot = obj.optBoolean("load_at_boot", false),
            restoreOnOff = obj.optBoolean("restore_on_off", false),
            speedProfile = obj.optString("speed_profile", "max"),
            pendingRequest = obj.optString("pending_request", ""),
            lastError = obj.optString("last_error", ""),
            peers = peers,
        )
    }
}
