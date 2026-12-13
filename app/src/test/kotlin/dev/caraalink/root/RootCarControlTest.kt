package dev.caraalink.root

import org.junit.Assert.assertEquals
import org.junit.Test

class RootCarControlTest {

    @Test
    fun parseNeighborIps_keepsActiveClientsAndExcludesSelfLoopbackAndTailscale() {
        val sample = """
            192.168.43.1 dev wlan0 lladdr 11:22:33:44:55:66 REACHABLE
            192.168.43.25 dev wlan0 lladdr aa:bb:cc:dd:ee:01 REACHABLE
            192.168.43.88 dev ap0 lladdr aa:bb:cc:dd:ee:02 STALE
            192.168.43.99 dev ap0 FAILED
            192.168.43.100 dev ap0 lladdr 00:00:00:00:00:00 INCOMPLETE
            100.120.153.72 dev tailscale0 REACHABLE
            127.0.0.1 dev lo REACHABLE
            fe80::1 dev wlan0 lladdr aa:bb:cc:dd:ee:ff REACHABLE
            192.168.43.25 dev wlan0 lladdr aa:bb:cc:dd:ee:01 DELAY
        """.trimIndent()

        val result = RootCarControl.parseNeighborIps(sample, selfIp = "192.168.43.1")
        assertEquals(listOf("192.168.43.25", "192.168.43.88"), result)
    }

    @Test
    fun parseHotspotIp_ignoresLoopbackAndTailscale() {
        val sample = """
            1: lo: <LOOPBACK,UP>
                inet 127.0.0.1/8 scope host lo
            16: tailscale0: <POINTOPOINT,UP>
                inet 100.96.32.27/32 scope global tailscale0
            17: ap0: <BROADCAST,MULTICAST,UP>
                inet 192.168.43.1/24 brd 192.168.43.255 scope global ap0
        """.trimIndent()

        assertEquals("192.168.43.1", RootCarControl.parseHotspotIp(sample))
    }

    @Test
    fun parseBluetoothAddress_extractsUppercaseMac() {
        val sample = """
            Bluetooth Status
              enabled: true
              state: ON
              address: 48:59:a4:85:64:1a
              name: Geely-AA
        """.trimIndent()

        assertEquals("48:59:A4:85:64:1A", RootCarControl.parseBluetoothAddress(sample))
    }

    @Test
    fun parseHostapdSsid_decodesHexSsid2WithAndWithoutQuotes() {
        assertEquals("\"Geely-AA\"", RootCarControl.parseHostapdSsid("ssid2=224765656c792d414122"))
        assertEquals("Geely-AA", RootCarControl.parseHostapdSsid("ssid2=4765656c792d4141"))
        assertEquals("Geely-AA", RootCarControl.parseHostapdSsid("\tssid Geely-AA"))
    }

    @Test
    fun parseGatewayIp_andConnectedWifiSsid_extractValues() {
        val route = """
            default via 192.168.49.1 dev wlan0 proto dhcp metric 600
            192.168.49.0/24 dev wlan0 proto kernel scope link src 192.168.49.42
        """.trimIndent()
        assertEquals("192.168.49.1", RootCarControl.parseGatewayIp(route))

        val wifiStatus = """
            Wifi is enabled
            Wifi is connected to "DIRECT-GE-POCO"
        """.trimIndent()
        assertEquals("DIRECT-GE-POCO", RootCarControl.parseConnectedWifiSsid(wifiStatus))
        assertEquals(null, RootCarControl.parseConnectedWifiSsid("Wifi is disabled"))
    }

    @Test
    fun parsePilotStatusJson_extractsDriverAndAaReadyState() {
        assertEquals(
            "Sebastian" to true,
            RootCarControl.parsePilotStatusJson("""{"driver":"Sebastian","aaReady":true,"ssid":"DIRECT-GE-Sebastian"}"""),
        )
        assertEquals(
            "Papá" to false,
            RootCarControl.parsePilotStatusJson("""{ "driver": "Papá", "aaReady": false }"""),
        )
        assertEquals(null, RootCarControl.parsePilotStatusJson("""{"ok":true}"""))
    }

    @Test
    fun parseWifiScanResults_filters24GhzSortsByRssiAndHandlesSpaces() {
        val sample = """
                BSSID              Frequency      RSSI           Age(sec)     SSID                                 Flags
              a0:8a:06:0b:92:5f       2412        -58            1.100      MOVISTAR-WIFI6-4DF0_EXT           [WPA2-PSK-CCMP][ESS]
              de:c2:c9:6d:e1:bc       2422        -45            0.500      DIRECT-muBC-G3070series           [WPA2-PSK-CCMP][ESS]
              11:22:33:44:55:66       5180        -30            0.400      POCO X6 Pro                       [WPA2-PSK-CCMP][ESS]
              11:22:33:44:55:67       2437        -42            0.300      POCO X6 Pro                       [WPA2-PSK-CCMP][ESS]
              11:22:33:44:55:68       2412        -60            0.900      POCO X6 Pro                       [WPA2-PSK-CCMP][ESS]
              28:ee:52:c7:80:d1       2462        -74            2.000      Vecino 2G                         [WPA2-PSK-CCMP][ESS]
        """.trimIndent()

        val parsed = RootCarControl.parseWifiScanResults(sample)
        assertEquals(listOf("POCO X6 Pro", "MOVISTAR-WIFI6-4DF0_EXT", "Vecino 2G"), parsed.map { it.ssid })
        assertEquals(-42, parsed.first().rssi)
        assertEquals(2437, parsed.first().freqMhz)
    }

    @Test
    fun parseSavedWifiSsids_andShellSingleQuote_handleSpacesAndQuotes() {
        val networks = """
            Network Id      SSID                         Security type
            0            MOVISTAR-WIFI6-4DF0_EXT          wpa2
            1            POCO X6 Pro                      wpa2
            2            DIRECT-GE-24069PC21G             wpa2
        """.trimIndent()
        val map = RootCarControl.parseSavedWifiSsids(networks)
        assertEquals(0, map["MOVISTAR-WIFI6-4DF0_EXT"])
        assertEquals(1, map["POCO X6 Pro"])
        assertEquals(2, map["DIRECT-GE-24069PC21G"])

        assertEquals("'POCO X6 Pro'", RootCarControl.shellSingleQuote("POCO X6 Pro"))
        assertEquals("'a'\\''b'", RootCarControl.shellSingleQuote("a'b"))
    }
}
