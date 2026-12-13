package dev.geely.aalauncher

import java.security.SecureRandom

/**
 * Pure IPv4 gateway formatting, validation, and persistent P2P credential helpers.
 */
object GatewayUtils {

    private val IPV4_REGEX = Regex("""^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$""")
    private val ALNUM_ONLY = Regex("[^A-Za-z0-9]")

    fun intToIpv4(ip: Int): String? {
        if (ip == 0) return null
        val b0 = ip and 0xFF
        val b1 = (ip ushr 8) and 0xFF
        val b2 = (ip ushr 16) and 0xFF
        val b3 = (ip ushr 24) and 0xFF
        return "$b0.$b1.$b2.$b3"
    }

    fun isValidIpv4(host: String): Boolean {
        val m = IPV4_REGEX.matchEntire(host.trim()) ?: return false
        return (1..4).all { idx ->
            val part = m.groupValues[idx].toIntOrNull() ?: return@all false
            part in 0..255
        }
    }

    /**
     * Builds a stable Android 10+ WifiP2pConfig SSID strictly starting with "DIRECT-GE-"
     * so every driver phone has a recognizable, saved Wi-Fi profile on the ZTE.
     */
    fun buildPersistentP2pSsid(deviceModel: String): String {
        val clean = ALNUM_ONLY.replace(deviceModel.uppercase(), "")
            .take(12)
            .ifBlank { "PILOTO" }
        return "DIRECT-GE-$clean"
    }

    fun generatePassphrase(random: SecureRandom = SecureRandom()): String {
        val digits = (0 until 5).joinToString("") { random.nextInt(10).toString() }
        return "geely$digits"
    }
}
