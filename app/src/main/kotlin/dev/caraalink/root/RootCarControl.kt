package dev.caraalink.root

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.link.CarSession
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Root-backed control helpers for the dedicated car ZTE phone:
 * silent Android Auto Head Unit Server startup/restart, Wi-Fi Hotspot Dongle mode,
 * neighbor client discovery, and persistent performance tuning.
 */
object RootCarControl {

    data class ConnectedPilotInfo(
        val ssid: String,
        val gatewayIp: String,
        val driverName: String,
        val aaReady: Boolean,
    )

    data class ScannedWifi(
        val ssid: String,
        val freqMhz: Int,
        val rssi: Int,
        val security: String,
    )

    private const val GEARHEAD_PKG = "com.google.android.projection.gearhead"
    private const val DHU_SERVICE = "$GEARHEAD_PKG/.companion.DeveloperHeadUnitNetworkService"
    private const val PERF_SCRIPT = "/data/adb/modules/zte_car_perf/apply_perf.sh"

    private val SAFE_SHELL_CHARS = Regex("[^A-Za-z0-9_.-]")
    private val IPV4_REGEX = Regex("""^(\d{1,3}\.){3}\d{1,3}$""")

    @Volatile private var cachedFallbackGw: String? = null
    @Volatile private var cachedFallbackSsid: String? = null
    @Volatile private var perfBoostApplied: Boolean = false

    fun runSu(cmd: String, timeoutMs: Long = 5_000L): Pair<Int, String> = runCatching {
        val proc = ProcessBuilder("su", "-c", cmd)
            .redirectErrorStream(true)
            .start()
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val output = proc.inputStream.bufferedReader().readText()
        if (!finished) {
            proc.destroyForcibly()
            -1 to output
        } else {
            proc.exitValue() to output
        }
    }.getOrElse { -1 to (it.message ?: it.javaClass.simpleName) }

    fun startLocalAaServer(): Boolean {
        if (CarSession.isListening(AndroidAutoServer.PORT)) return true
        runSu("am start-foreground-service -n $DHU_SERVICE || am startservice -n $DHU_SERVICE")
        return waitForPort(timeoutMs = 4_000L)
    }

    fun restartLocalAaServer(): Boolean {
        runSu("am force-stop $GEARHEAD_PKG")
        Thread.sleep(1_000L)
        return startLocalAaServer()
    }

    private fun waitForPort(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (CarSession.isListening(AndroidAutoServer.PORT)) return true
            Thread.sleep(250L)
        }
        return CarSession.isListening(AndroidAutoServer.PORT)
    }

    fun startDongleHotspot(ssid: String, pass: String): String? {
        val cleanSsid = SAFE_SHELL_CHARS.replace(ssid, "").ifBlank { "Geely-AA" }
        val cleanPass = SAFE_SHELL_CHARS.replace(pass, "").let {
            if (it.length >= 8) it else "geely2024"
        }
        runSu(
            "am force-stop $GEARHEAD_PKG; " +
                "am force-stop com.google.android.apps.maps; " +
                "am kill-all; " +
                "service call bluetooth_manager 8 s16 com.android.shell; " +
                "cmd wifi stop-softap; " +
                "cmd wifi set-wifi-enabled disabled; " +
                "sleep 1; " +
                "cmd wifi start-softap $cleanSsid wpa2 $cleanPass -b 2",
            timeoutMs = 9_000L,
        )
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            getHotspotIp()?.let { return it }
            Thread.sleep(300L)
        }
        return null
    }

    fun stopDongleHotspot() {
        runSu("cmd wifi stop-softap; service call bluetooth_manager 8 s16 com.android.shell; settings put global bluetooth_on 0; sleep 1; cmd wifi set-wifi-enabled enabled", timeoutMs = 6_000L)
    }

    /**
     * Leaves SoftAP mode, keeps Bluetooth OFF, connects as a normal Wi-Fi STA client to the
     * driver's 2.4 GHz Hotspot (supporting spaces and special characters in SSID/password) and
     * saves the network for automatic Day 2+ reconnection. Returns (zteIp, gatewayIp).
     */
    fun connectToPilotWifi(ssid: String, pass: String): Pair<String?, String?> =
        connectToHotspotAndVerify(ssid, pass, timeoutMs = 14_000L, forgetOnFailure = false)

    fun connectToHotspotAndVerify(
        ssid: String,
        pass: String,
        timeoutMs: Long = 10_000L,
        forgetOnFailure: Boolean = false,
    ): Pair<String?, String?> {
        val cleanSsid = ssid.replace('\n', ' ').replace('\r', ' ').trim()
        val cleanPass = pass.replace('\n', ' ').replace('\r', ' ').trim()
        if (cleanSsid.isBlank() || cleanPass.length < 8) return null to null
        val qSsid = shellSingleQuote(cleanSsid)
        val qPass = shellSingleQuote(cleanPass)
        runSu(
            "service call bluetooth_manager 8 s16 com.android.shell; " +
                "cmd wifi stop-softap; " +
                "cmd wifi set-wifi-enabled enabled; " +
                "sleep 1; " +
                "cmd wifi connect-network $qSsid wpa2 $qPass",
            timeoutMs = 10_000L,
        )
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val status = getConnectedWifiGateway()
            val zteIp = getHotspotIp()
            if (status != null && status.first.equals(cleanSsid, ignoreCase = true) && zteIp != null) {
                return zteIp to status.second
            }
            Thread.sleep(400L)
        }
        val finalStatus = getConnectedWifiGateway()
        val finalIp = getHotspotIp()
        if (finalStatus != null && finalStatus.first.equals(cleanSsid, ignoreCase = true)) {
            return finalIp to finalStatus.second
        }
        if (forgetOnFailure) {
            val (_, listOut) = runSu("cmd wifi list-networks", timeoutMs = 2_000L)
            val savedId = parseSavedWifiSsids(listOut).entries
                .firstOrNull { it.key.equals(cleanSsid, ignoreCase = true) }?.value
            if (savedId != null) {
                runSu("cmd wifi forget-network $savedId", timeoutMs = 2_000L)
            }
        }
        return null to null
    }

    internal fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    internal fun parseWifiScanResults(output: String): List<ScannedWifi> {
        val lineRegex = Regex("""^\s*([0-9a-fA-F:]{17})\s+(\d+)\s+(-?\d+)\s+[\d.]+\s+(.+?)\s+(\[.*)$""")
        val bySsid = LinkedHashMap<String, ScannedWifi>()
        for (line in output.lineSequence()) {
            val m = lineRegex.matchEntire(line) ?: continue
            val freq = m.groupValues[2].toIntOrNull() ?: continue
            if (freq !in 2400..2500) continue
            val rssi = m.groupValues[3].toIntOrNull() ?: continue
            val ssid = m.groupValues[4].trim()
            if (ssid.isBlank() || ssid.startsWith("DIRECT-", ignoreCase = true)) continue
            val security = m.groupValues[5].trim()
            val existing = bySsid[ssid]
            if (existing == null || rssi > existing.rssi) {
                bySsid[ssid] = ScannedWifi(ssid = ssid, freqMhz = freq, rssi = rssi, security = security)
            }
        }
        return bySsid.values.sortedByDescending { it.rssi }
    }

    internal fun parseSavedWifiSsids(output: String): Map<String, Int> {
        val lineRegex = Regex("""^\s*(\d+)\s+(.+?)\s+(\S+)\s*$""")
        val result = LinkedHashMap<String, Int>()
        for (line in output.lineSequence()) {
            val m = lineRegex.matchEntire(line) ?: continue
            val id = m.groupValues[1].toIntOrNull() ?: continue
            val ssid = m.groupValues[2].trim()
            if (ssid.isNotBlank()) result[ssid] = id
        }
        return result
    }

    fun scanNearby24GhzNetworks(): List<ScannedWifi> {
        runSu("cmd wifi start-scan", timeoutMs = 3_000L)
        Thread.sleep(2_200L)
        val (rc, out) = runSu("cmd wifi list-scan-results", timeoutMs = 3_000L)
        if (rc != 0 || out.isBlank()) return emptyList()
        return parseWifiScanResults(out)
    }

    fun autoDiscoverAndConnectPilotHotspot(
        driverName: String,
        password: String,
        excludedSsids: Set<String> = emptySet(),
        onProgress: (String) -> Unit = {},
    ): Pair<Triple<String, String, String>?, List<ScannedWifi>> {
        stopDongleHotspot()
        val (_, listOut) = runSu("cmd wifi list-networks", timeoutMs = 2_000L)
        val savedSsids = parseSavedWifiSsids(listOut).keys
        val triedFailed = HashSet<String>()
        var lastScanned: List<ScannedWifi> = emptyList()

        for (round in 1..4) {
            onProgress("Buscando Zona Wi-Fi 2.4 GHz de $driverName (intento $round/4)...")
            lastScanned = scanNearby24GhzNetworks()
            val candidates = lastScanned.filter { scan ->
                scan.rssi >= -65 &&
                    excludedSsids.none { it.equals(scan.ssid, ignoreCase = true) } &&
                    !triedFailed.contains(scan.ssid.lowercase())
            }.take(3)

            for (cand in candidates) {
                onProgress("Probando red cercana: ${cand.ssid} (${cand.rssi} dBm)...")
                val wasSaved = savedSsids.any { it.equals(cand.ssid, ignoreCase = true) }
                val (zteIp, gwIp) = connectToHotspotAndVerify(
                    ssid = cand.ssid,
                    pass = password,
                    timeoutMs = 8_000L,
                    forgetOnFailure = !wasSaved,
                )
                if (gwIp != null) {
                    return Triple(cand.ssid, zteIp ?: "", gwIp) to lastScanned
                }
                triedFailed.add(cand.ssid.lowercase())
            }
            if (round < 4) Thread.sleep(2_000L)
        }
        return null to lastScanned
    }

    /**
     * Zero-`su` normal path: reads gateway IP via ConnectivityManager and SSID via WifiManager.
     * Falls back at most once per gateway IP to `su -c cmd wifi status` only if WifiManager returns `<unknown ssid>`.
     */
    fun getConnectedWifiGateway(context: Context): Pair<String, String>? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION")
        val wifiNet = cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        val lp = wifiNet?.let { cm.getLinkProperties(it) }
        val gw = lp?.routes?.firstOrNull { it.isDefaultRoute }?.gateway?.hostAddress?.takeIf {
            IPV4_REGEX.matches(it) && !it.startsWith("127.")
        }
        if (gw == null) {
            cachedFallbackGw = null
            cachedFallbackSsid = null
            return null
        }

        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val rawSsid = wm?.connectionInfo?.ssid?.trim()?.removeSurrounding("\"")
        if (!rawSsid.isNullOrBlank() && rawSsid != "<unknown ssid>" && rawSsid != "null") {
            cachedFallbackGw = gw
            cachedFallbackSsid = rawSsid
            return rawSsid to gw
        }

        if (cachedFallbackGw == gw && !cachedFallbackSsid.isNullOrBlank()) {
            return cachedFallbackSsid!! to gw
        }

        val (_, statusOut) = runSu("cmd wifi status", timeoutMs = 2_500L)
        val parsed = parseConnectedWifiSsid(statusOut) ?: return null
        cachedFallbackGw = gw
        cachedFallbackSsid = parsed
        return parsed to gw
    }

    /** Returns (connectedSsid, gatewayIp) when Wi-Fi STA is active (not SoftAP). */
    fun getConnectedWifiGateway(): Pair<String, String>? {
        val (rc, statusOut) = runSu("cmd wifi status", timeoutMs = 2_500L)
        if (rc != 0 || statusOut.isBlank()) return null
        val ssid = parseConnectedWifiSsid(statusOut) ?: return null
        val (rRc, routeOut) = runSu("ip route show table all dev wlan0 2>/dev/null || ip route show dev wlan0", timeoutMs = 2_000L)
        if (rRc != 0 || routeOut.isBlank()) return null
        val gw = parseGatewayIp(routeOut) ?: return null
        return ssid to gw
    }

    /**
     * Detects only a real Geely Pilot peer on the current STA Wi-Fi connection
     * (either matching a known paired pilot SSID or responding to GET :5298/status),
     * preventing home/office routers from showing up as projection buttons without spawning `su`.
     */
    fun detectConnectedPilot(
        context: Context,
        knownPilots: Map<String, String> = emptyMap(),
    ): ConnectedPilotInfo? {
        val (ssid, gw) = getConnectedWifiGateway(context) ?: return null
        val knownName = knownPilots.entries.firstOrNull { it.key.equals(ssid, ignoreCase = true) }?.value
        if (!knownName.isNullOrBlank()) {
            return ConnectedPilotInfo(
                ssid = ssid,
                gatewayIp = gw,
                driverName = knownName,
                aaReady = false,
            )
        }
        val status = probePilotStatus(gw)
        if (status != null) {
            return ConnectedPilotInfo(
                ssid = ssid,
                gatewayIp = gw,
                driverName = status.first,
                aaReady = status.second,
            )
        }
        return null
    }

    internal fun probePilotStatus(gatewayIp: String): Pair<String, Boolean>? {
        if (!IPV4_REGEX.matches(gatewayIp)) return null
        return runCatching {
            val url = URL("http://$gatewayIp:5298/status")
            val conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 450
            conn.readTimeout = 450
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                parsePilotStatusJson(body)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    internal fun parsePilotStatusJson(json: String): Pair<String, Boolean>? {
        val driverMatch = Regex(""""driver"\s*:\s*"([^"\\]*(?:\\.[^"\\]*)*)"""").find(json) ?: return null
        val driver = driverMatch.groupValues[1]
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .trim()
            .ifBlank { return null }
        val aaReadyMatch = Regex(""""aaReady"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE).find(json)
        val aaReady = aaReadyMatch?.groupValues?.get(1)?.equals("true", ignoreCase = true) == true
        return driver to aaReady
    }

    internal fun parseConnectedWifiSsid(statusOutput: String): String? {
        if (statusOutput.contains("Wifi is disabled", ignoreCase = true) ||
            statusOutput.contains("not connected", ignoreCase = true)
        ) {
            return null
        }
        val patterns = listOf(
            Regex("""connected to\s+"([^"]+)"""", RegexOption.IGNORE_CASE),
            Regex("""SSID:\s*"([^"]+)""""),
            Regex("""SSID:\s*([^\s,]+)"""),
        )
        for (p in patterns) {
            val m = p.find(statusOutput)
            val valStr = m?.groupValues?.get(1)?.trim()
            if (!valStr.isNullOrBlank() && valStr != "<unknown ssid>" && valStr != "null") {
                return valStr
            }
        }
        return null
    }

    internal fun parseGatewayIp(routeOutput: String): String? {
        val match = Regex("""\bdefault\s+via\s+(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})\b""").find(routeOutput)
            ?: return null
        val ip = match.groupValues[1]
        return if (IPV4_REGEX.matches(ip) && !ip.startsWith("127.")) ip else null
    }

    fun getHotspotBssid(): String? {
        val (rc, out) = runSu(
            "for f in /sys/class/net/ap0/address /sys/class/net/swlan0/address /sys/class/net/wlan0/address; do [ -r \"\$f\" ] && cat \"\$f\" && break; done",
            timeoutMs = 2_000L,
        )
        if (rc != 0) return null
        val mac = out.lineSequence().firstOrNull()?.trim()?.uppercase() ?: return null
        return if (Regex("""^([0-9A-F]{2}:){5}[0-9A-F]{2}$""").matches(mac)) mac else null
    }

    fun enableBluetoothForTrigger(name: String = "Geely-AA"): Boolean {
        val cleanName = SAFE_SHELL_CHARS.replace(name, "").ifBlank { "Geely-AA" }
        runSu("settings put global bluetooth_on 1; service call bluetooth_manager 6 s16 com.android.shell", timeoutMs = 3_500L)
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            val (_, st) = runSu("dumpsys bluetooth_manager | grep -E 'enabled:|state:' | head -n 4", timeoutMs = 1_500L)
            if (st.contains("enabled: true") || st.contains("state: ON")) {
                runSu("settings put secure bluetooth_name \"$cleanName\"", timeoutMs = 1_500L)
                return true
            }
            Thread.sleep(250L)
        }
        return false
    }

    fun disableBluetooth() {
        runSu("service call bluetooth_manager 8 s16 com.android.shell; settings put global bluetooth_on 0", timeoutMs = 3_000L)
    }

    fun getBluetoothAddress(): String? {
        val (rc, out) = runSu("dumpsys bluetooth_manager | grep -m1 'address:'", timeoutMs = 2_000L)
        if (rc != 0 || out.isBlank()) return null
        return parseBluetoothAddress(out)
    }

    internal fun parseBluetoothAddress(dumpsysOutput: String): String? {
        val match = Regex("""address:\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})""").find(dumpsysOutput) ?: return null
        return match.groupValues[1].uppercase()
    }

    fun getActualHotspotSsid(): String? {
        val (rc, out) = runSu(
            "cat /data/vendor/wifi/hostapd/hostapd_wlan0.conf 2>/dev/null || " +
                "cat /data/vendor/wifi/hostapd/hostapd.conf 2>/dev/null || " +
                "iw dev wlan0 info 2>/dev/null",
            timeoutMs = 2_000L,
        )
        if (rc != 0 || out.isBlank()) return null
        return parseHostapdSsid(out)
    }

    internal fun parseHostapdSsid(output: String): String? {
        val hexRegex = Regex("""^ssid2=([0-9A-Fa-f]+)$""")
        val quotedRegex = Regex("""^ssid2="(.*)"$""")
        val plainRegex = Regex("""^ssid=(.+)$""")
        val iwRegex = Regex("""^\s*ssid\s+(.+)$""")
        val lines = output.lineSequence().map { it.trimEnd() }.toList()
        for (rawLine in lines) {
            val line = rawLine.trim()
            val m = hexRegex.find(line) ?: continue
            val hex = m.groupValues[1]
            if (hex.length >= 2 && hex.length % 2 == 0) {
                val bytes = ByteArray(hex.length / 2) { i ->
                    hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
                return String(bytes, Charsets.UTF_8)
            }
        }
        for (rawLine in lines) {
            val line = rawLine.trim()
            quotedRegex.find(line)?.let { return it.groupValues[1] }
            plainRegex.find(line)?.let { return it.groupValues[1] }
        }
        for (rawLine in lines) {
            iwRegex.find(rawLine)?.let { return it.groupValues[1].trim() }
        }
        return null
    }

    fun getHotspotIp(): String? {
        val (rc, out) = runSu("ip -4 addr show", timeoutMs = 2_500L)
        if (rc != 0 || out.isBlank()) return null
        return parseHotspotIp(out)
    }

    internal fun parseHotspotIp(ipAddrOutput: String): String? {
        var currentIface = ""
        for (rawLine in ipAddrOutput.lineSequence()) {
            val line = rawLine.trim()
            val ifaceMatch = Regex("""^\d+:\s+([^:@]+)[@:]""").find(line)
            if (ifaceMatch != null) {
                currentIface = ifaceMatch.groupValues[1]
                continue
            }
            if (currentIface == "lo" || currentIface.startsWith("tailscale") || currentIface.startsWith("tun")) {
                continue
            }
            if (currentIface.startsWith("ap") || currentIface.startsWith("swlan") || currentIface.startsWith("wlan")) {
                val inetMatch = Regex("""^inet\s+(\d+\.\d+\.\d+\.\d+)/\d+""").find(line) ?: continue
                val ip = inetMatch.groupValues[1]
                if (ip.startsWith("192.168.") || ip.startsWith("10.")) {
                    return ip
                }
            }
        }
        return null
    }

    fun listHotspotClients(selfIp: String? = null): List<String> {
        val (rc, out) = runSu("ip neigh show", timeoutMs = 2_500L)
        if (rc != 0 || out.isBlank()) return emptyList()
        return parseNeighborIps(out, selfIp)
    }

    internal fun parseNeighborIps(output: String, selfIp: String?): List<String> {
        val activeStates = setOf("REACHABLE", "STALE", "DELAY", "PROBE")
        val seen = LinkedHashSet<String>()
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val tokens = line.split(Regex("""\s+"""))
            val ip = tokens.firstOrNull() ?: continue
            if (!IPV4_REGEX.matches(ip)) continue
            if (ip == selfIp || ip.startsWith("127.") || ip.startsWith("100.")) continue
            if (tokens.any { it in activeStates }) {
                seen.add(ip)
            }
        }
        return seen.toList()
    }

    fun applyCarPerformanceBoost() {
        if (perfBoostApplied) return
        perfBoostApplied = true
        runSu("[ -x $PERF_SCRIPT ] && /system/bin/sh $PERF_SCRIPT || true", timeoutMs = 5_000L)
    }
}
