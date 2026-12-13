package dev.caraalink.wireless

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

data class PilotHandoverOffer(
    val driver: String,
    val ssid: String = "",
    val password: String,
    val ip: String = "",
    val port: Int = 5277,
    val receivedAt: Long = System.currentTimeMillis(),
)

/**
 * Minimal local HTTP server (:5299) active during Dongle Mode so driver phones on the
 * temporary ZTE AP can share their persistent Wi-Fi Direct (or Hotspot) credentials once,
 * allowing the ZTE to drop its no-internet AP and connect to the driver with native 4G/5G intact.
 */
class HandoverServer(
    private val port: Int = PORT,
    private val onOffersChanged: (List<PilotHandoverOffer>) -> Unit,
) {
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val offersLock = Any()
    private val offersBySsid = LinkedHashMap<String, PilotHandoverOffer>()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread({
            try {
                val ss = ServerSocket(port, 8, InetAddress.getByName("0.0.0.0"))
                serverSocket = ss
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    } ?: continue
                    Thread({ handleClient(client) }, "Handover-req").apply { isDaemon = true; start() }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }, "Handover-HTTP").apply { isDaemon = true; start() }
    }

    fun currentOffers(): List<PilotHandoverOffer> = synchronized(offersLock) {
        offersBySsid.values.sortedByDescending { it.receivedAt }
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.soTimeout = 4_000
            val input = BufferedInputStream(sock.getInputStream())
            val reqBuf = ByteArrayOutputStream()
            val headerEnd = readHeadersAndBody(input, reqBuf)
            val requestText = reqBuf.toString(Charsets.UTF_8.name())
            val head = if (headerEnd >= 0) requestText.substring(0, headerEnd) else requestText
            val firstLine = head.lineSequence().firstOrNull().orEmpty()
            val body = if (headerEnd in 0 until requestText.length) requestText.substring(headerEnd) else ""

            if (firstLine.startsWith("GET /ping")) {
                writeResponse(sock, 200, """{"ok":true}""")
                return
            }
            if (firstLine.startsWith("POST /handover")) {
                val offer = parseOfferJson(body)
                if (offer != null) {
                    val offerKey = offer.ssid.ifBlank { "auto:${offer.driver.lowercase()}" }
                    val snapshot = synchronized(offersLock) {
                        offersBySsid[offerKey] = offer
                        while (offersBySsid.size > MAX_OFFERS) {
                            val oldestKey = offersBySsid.entries.minByOrNull { it.value.receivedAt }?.key ?: break
                            offersBySsid.remove(oldestKey)
                        }
                        offersBySsid.values.sortedByDescending { it.receivedAt }
                    }
                    onOffersChanged(snapshot)
                    writeResponse(sock, 200, """{"ok":true}""")
                } else {
                    writeResponse(sock, 400, """{"ok":false,"error":"invalid handover payload"}""")
                }
                return
            }
            writeResponse(sock, 404, """{"ok":false}""")
        } catch (_: Exception) {
        } finally {
            runCatching { sock.close() }
        }
    }

    private fun readHeadersAndBody(input: BufferedInputStream, out: ByteArrayOutputStream): Int {
        val raw = ByteArray(4096)
        var headerEnd = -1
        var contentLength = 0
        while (out.size() < 16_384) {
            val n = input.read(raw)
            if (n <= 0) break
            out.write(raw, 0, n)
            val current = out.toByteArray()
            if (headerEnd < 0) {
                val idx = findHeaderEnd(current)
                if (idx >= 0) {
                    headerEnd = idx
                    val hdrStr = String(current, 0, idx, Charsets.UTF_8)
                    val lenMatch = Regex("""(?im)^Content-Length:\s*(\d+)""").find(hdrStr)
                    contentLength = lenMatch?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(0, 8192) ?: 0
                }
            }
            if (headerEnd >= 0 && current.size >= headerEnd + contentLength) {
                break
            }
        }
        return headerEnd
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i + 4
            }
        }
        return -1
    }

    private fun writeResponse(sock: Socket, code: Int, jsonBody: String) {
        val bodyBytes = jsonBody.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "200 OK"
            400 -> "400 Bad Request"
            else -> "404 Not Found"
        }
        val hdr = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
        val os = sock.getOutputStream()
        os.write(hdr.toByteArray(Charsets.UTF_8))
        os.write(bodyBytes)
        os.flush()
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        synchronized(offersLock) { offersBySsid.clear() }
    }

    companion object {
        const val PORT = 5299
        private const val MAX_OFFERS = 5
        private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")

        internal fun parseOfferJson(body: String): PilotHandoverOffer? {
            val trimmed = body.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            val fields = parseFlatJsonMap(trimmed)
            val ssid = (fields["ssid"] ?: "").trim()
            val pass = (fields["pass"] ?: fields["password"] ?: "").trim()
            if (pass.length < 8) return null
            val ip = (fields["ip"] ?: "").trim()
            if (ip.isNotEmpty() && !isValidIpv4(ip)) return null
            val port = fields["port"]?.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 5277
            val driver = (fields["driver"] ?: "").trim().ifBlank { ssid.ifBlank { "Piloto" } }
            return PilotHandoverOffer(driver = driver, ssid = ssid, password = pass, ip = ip, port = port)
        }

        private fun parseFlatJsonMap(json: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            val entryRegex = Regex(""""([A-Za-z0-9_]+)"\s*:\s*(?:"((?:\\.|[^"\\])*)"|(-?\d+))""")
            for (m in entryRegex.findAll(json)) {
                val key = m.groupValues[1]
                val rawStr = m.groups[2]?.value
                val rawNum = m.groups[3]?.value
                val value = when {
                    rawStr != null -> unescapeJsonString(rawStr)
                    rawNum != null -> rawNum
                    else -> continue
                }
                map[key] = value
            }
            return map
        }

        private fun unescapeJsonString(s: String): String =
            s.replace("\\\"", "\"").replace("\\\\", "\\").replace("\\/", "/")

        private fun isValidIpv4(ip: String): Boolean {
            val m = IPV4_REGEX.matchEntire(ip) ?: return false
            return (1..4).all { (m.groupValues[it].toIntOrNull() ?: -1) in 0..255 }
        }
    }
}
