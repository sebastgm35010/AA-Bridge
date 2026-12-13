package dev.geely.aalauncher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayUtilsTest {

    @Test
    fun intToIpv4_convertsLittleEndianGateway() {
        assertNull(GatewayUtils.intToIpv4(0))
        // 192.168.191.78 in little-endian: (78 << 24) | (191 << 16) | (168 << 8) | 192
        val le = (78 shl 24) or (191 shl 16) or (168 shl 8) or 192
        assertEquals("192.168.191.78", GatewayUtils.intToIpv4(le))
    }

    @Test
    fun isValidIpv4_checksOctets() {
        assertTrue(GatewayUtils.isValidIpv4("192.168.43.1"))
        assertTrue(GatewayUtils.isValidIpv4(" 10.0.0.1 "))
        assertFalse(GatewayUtils.isValidIpv4("192.168.1.999"))
        assertFalse(GatewayUtils.isValidIpv4("abc"))
        assertFalse(GatewayUtils.isValidIpv4(""))
    }

    @Test
    fun buildPersistentP2pSsid_andPassphrase_followAndroidDirectSpec() {
        val ssid = GatewayUtils.buildPersistentP2pSsid("2311DRK48G / Poco")
        assertTrue(ssid.startsWith("DIRECT-GE-"))
        assertTrue(ssid.length <= 24)
        val pass = GatewayUtils.generatePassphrase()
        assertTrue(pass.startsWith("geely") && pass.length == 10)
    }
}
