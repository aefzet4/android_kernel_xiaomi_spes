package com.th0rgal.razrairdrop

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Inferred device category used to pick the right icon in the UI. */
enum class DeviceKind { PHONE, LAPTOP, TABLET, OTHER }

/** Infer [DeviceKind] from a human-readable device name or model string. */
fun inferDeviceKind(name: String): DeviceKind {
    val lower = name.lowercase()
    return when {
        lower.contains("iphone") || lower.contains("razr") || lower.contains("pixel") ||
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
    val deviceName: String = "Redmi Note 11",
    val downloadDir: String = "/sdcard/Download/AirDrop",
    val channel: Int = 6,
    val freq: Int = 2437,
    val mac: String = "02:17:f2:60:00:02",
    val autoStart: Boolean = false,
    val pendingRequest: String = "",
    val lastError: String = "",
    val peers: List<AirDropPeer> = emptyList(),
)

data class SendResult(
    val ok: Boolean,
    val message: String,
)

data class TransferProgress(
    val active: Boolean = false,
    val direction: String = "",
    val peer: String = "",
    val file: String = "",
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val percent: Int = -1,
    val speedBps: Long = 0L,
    val stage: String = "",
)

object AirDropController {
    private const val STATE_JSON_PATH = "/data/local/tmp/awdl/state.json"
    private const val TRANSFER_JSON_PATH = "/data/local/tmp/awdl/transfer.json"
    private const val IPC_DIR_PATH = "/data/local/tmp/awdl/ipc"
    private val CTL_CANDIDATES = listOf(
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

    /**
     * Rootless IPC via airdropd (/data/local/tmp/awdl/ipc/<id>.req -> .resp/.rc).
     * Returns null if the IPC directory is unavailable/unwritable or airdropd doesn't reply.
     */
    private suspend fun runViaIpc(subcommand: String, timeoutMs: Long = 20_000L): ExecOutput? =
        withContext(Dispatchers.IO) {
            val ipcDir = File(IPC_DIR_PATH)
            if (!ipcDir.isDirectory || !ipcDir.canWrite()) return@withContext null
            val id = "${System.currentTimeMillis()}-${(Math.random() * 1_000_000).toInt()}"
            val tmpFile = File(ipcDir, "$id.tmp")
            val reqFile = File(ipcDir, "$id.req")
            val respFile = File(ipcDir, "$id.resp")
            val rcFile = File(ipcDir, "$id.rc")
            try {
                tmpFile.writeText(subcommand)
                if (!tmpFile.renameTo(reqFile)) {
                    tmpFile.delete()
                    return@withContext null
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    if (respFile.exists()) {
                        val out = respFile.readText().trim()
                        val rc = runCatching { rcFile.readText().trim().toInt() }.getOrDefault(0)
                        respFile.delete()
                        rcFile.delete()
                        return@withContext ExecOutput(rc, out, "")
                    }
                    Thread.sleep(100)
                }
                reqFile.delete()
                null
            } catch (_: Exception) {
                tmpFile.delete()
                reqFile.delete()
                null
            }
        }

    private suspend fun runCtl(subcommand: String, timeoutMs: Long = 20_000L): ExecOutput {
        runViaIpc(subcommand, timeoutMs)?.let { return it }
        return runRoot(resolveCtlCommand(subcommand))
    }

    private suspend fun runRoot(command: String): ExecOutput = withContext(Dispatchers.IO) {
        try {
            val proc = ProcessBuilder("su", "-c", command).start()
            val stdout = proc.inputStream.bufferedReader().use { it.readText() }
            val stderr = proc.errorStream.bufferedReader().use { it.readText() }
            val code = proc.waitFor()
            ExecOutput(code, stdout.trim(), stderr.trim())
        } catch (e: Exception) {
            ExecOutput(-1, "", e.message ?: "Failed to invoke su")
        }
    }

    /** Fast non-root read of cached state.json written by airdropd/airdropctl. */
    fun readCachedState(): AirDropState? {
        val file = File(STATE_JSON_PATH)
        if (!file.canRead()) return null
        return runCatching { parseStateJson(file.readText()) }.getOrNull()
    }

    /** Fast non-root read of live transfer.json written by airdropd. */
    fun readTransferProgress(): TransferProgress? {
        val file = File(TRANSFER_JSON_PATH)
        if (!file.canRead()) return null
        return runCatching {
            val obj = JSONObject(file.readText())
            if (!obj.optBoolean("active", false)) {
                TransferProgress(active = false)
            } else {
                TransferProgress(
                    active = true,
                    direction = obj.optString("direction", ""),
                    peer = obj.optString("peer", ""),
                    file = obj.optString("file", ""),
                    bytesDone = obj.optLong("bytes_done", 0L),
                    bytesTotal = obj.optLong("bytes_total", 0L),
                    percent = obj.optInt("percent", -1),
                    speedBps = obj.optLong("speed_bps", 0L),
                    stage = obj.optString("stage", "transfer"),
                )
            }
        }.getOrNull()
    }

    suspend fun getStatus(): AirDropState {
        val res = runCtl("status")
        return parseCommandState(res)
    }

    suspend fun loadDriver(force: Boolean = false): AirDropState {
        val arg = if (force) "load --force" else "load"
        val res = runCtl(arg, timeoutMs = 30_000L)
        return parseCommandState(res)
    }

    suspend fun toggle(context: Context? = null): AirDropState {
        val res = runCtl("toggle")
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun setMode(mode: ReceiveMode, context: Context? = null): AirDropState {
        val res = runCtl("set-mode ${mode.wire}")
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun setConfig(
        deviceName: String,
        downloadDir: String,
        channel: Int,
        autoStart: Boolean,
        context: Context? = null,
    ): AirDropState {
        val cmd = buildString {
            append("set-config")
            append(" --name ").append(shellQuote(deviceName.trim().ifBlank { "Redmi Note 11" }))
            append(" --dir ").append(shellQuote(downloadDir.trim().ifBlank { "/sdcard/Download/AirDrop" }))
            append(" --channel ").append(channel)
            append(" --auto-start ").append(if (autoStart) "1" else "0")
        }
        val res = runCtl(cmd)
        context?.let { requestTileSync(it) }
        return parseCommandState(res)
    }

    suspend fun ensureRadio(): AirDropState {
        val res = runCtl("ensure-radio")
        return parseCommandState(res)
    }

    suspend fun releaseRadio(): AirDropState {
        val res = runCtl("release-radio")
        return parseCommandState(res)
    }

    suspend fun browse(seconds: Int = 5): Pair<List<AirDropPeer>, String?> {
        val res = runCtl("browse $seconds", timeoutMs = (seconds + 15) * 1000L)
        if (res.exitCode == 127) {
            return emptyList<AirDropPeer>() to "Magisk module razr-airdrop is not installed."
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
                    .trim(' ', '\t', '-', '(', ')', ':', '[', ']', '"')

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
        val res = runCtl("send $targetArgs -- $quotedFiles", timeoutMs = 900_000L)
        return parseSendResult(res)
    }

    suspend fun cancelTransfer(context: Context? = null): Boolean {
        val res = runCtl("cancel", timeoutMs = 15_000L)
        context?.let { requestTileSync(it) }
        return res.exitCode == 0
    }

    suspend fun sendUrl(peer: AirDropPeer, url: String): SendResult {
        val targetArgs = when {
            !peer.mac.isNullOrBlank() -> "--mac ${shellQuote(peer.mac)}"
            peer.name.isNotBlank() -> "--to ${shellQuote(peer.name)}"
            else -> ""
        }
        val res = runCtl("send $targetArgs --url ${shellQuote(url)}", timeoutMs = 45_000L)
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

    suspend fun readLogs(): String {
        val res = runCtl("logs")
        return res.stdout.ifBlank { res.stderr.ifBlank { "No logs yet." } }
    }

    fun requestTileSync(@Suppress("UNUSED_PARAMETER") context: Context) {
        // No custom QS tile: AirDrop is built into Quick Share and enabled by default.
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
            return (readCachedState() ?: AirDropState()).copy(
                rootAvailable = false,
                lastError = "Root access (su) required. Grant root in Magisk / KernelSU.",
            )
        }
        if (res.exitCode == 127 || res.stdout.contains("\"module_missing\":true")) {
            return AirDropState(
                moduleInstalled = false,
                rootAvailable = true,
                lastError = "Flash razr-airdrop-magisk zip in Magisk / KernelSU and reboot.",
            )
        }
        val jsonLine = extractJsonLine(res.stdout)
        if (jsonLine != null) {
            return runCatching { parseStateJson(jsonLine) }.getOrElse {
                AirDropState(lastError = "Malformed status JSON: ${it.message}")
            }
        }
        return (readCachedState() ?: AirDropState()).copy(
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
            deviceName = obj.optString("device_name", "Redmi Note 11"),
            downloadDir = obj.optString("download_dir", "/sdcard/Download/AirDrop"),
            channel = obj.optInt("channel", 6),
            freq = obj.optInt("freq", 2437),
            mac = obj.optString("mac", "02:17:f2:60:00:02"),
            autoStart = obj.optBoolean("auto_start", false),
            pendingRequest = obj.optString("pending_request", ""),
            lastError = obj.optString("last_error", ""),
            peers = peers,
        )
    }
}
