package dev.caraalink.wireless

import dev.caraalink.aa.AaProtobuf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class AaWirelessBtServerTest {

    @Test
    fun encodeFrame_writesBigEndianLengthAndMessageId() {
        val frame = AaWirelessBtServer.encodeFrame(AaWirelessBtServer.MSG_WIFI_INFO_REQUEST, ByteArray(0))
        assertArrayEquals(byteArrayOf(0x00, 0x00, 0x00, 0x02), frame)

        val payloadFrame = AaWirelessBtServer.encodeFrame(AaWirelessBtServer.MSG_WIFI_START_REQUEST, byteArrayOf(0x0A, 0x01))
        assertArrayEquals(byteArrayOf(0x00, 0x02, 0x00, 0x01, 0x0A, 0x01), payloadFrame)
    }

    @Test
    fun buildWifiMessages_serializeExpectedFields() {
        val startFields = AaProtobuf.parse(AaWirelessBtServer.buildWifiStartRequest("192.168.43.1", 5288))
        assertEquals("192.168.43.1", String(startFields.first { it.number == 1 }.bytes!!))
        assertEquals(5288L, startFields.first { it.number == 2 }.varint)

        val infoFields = AaProtobuf.parse(
            AaWirelessBtServer.buildWifiInfoResponse("Geely-AA", "geely2024", "48:59:a4:85:64:1b"),
        )
        assertEquals("Geely-AA", String(infoFields.first { it.number == 1 }.bytes!!))
        assertEquals("geely2024", String(infoFields.first { it.number == 2 }.bytes!!))
        assertEquals("48:59:A4:85:64:1B", String(infoFields.first { it.number == 3 }.bytes!!))
        assertEquals(8L, infoFields.first { it.number == 4 }.varint)
        assertEquals(0L, infoFields.first { it.number == 5 }.varint)
    }

    @Test
    fun hfpUuidsAndSlcCommands_matchBluetoothSpec() {
        assertEquals("0000111e-0000-1000-8000-00805f9b34fb", AaWirelessBtServer.HFP_HANDS_FREE_UUID.toString())
        assertEquals("0000111f-0000-1000-8000-00805f9b34fb", AaWirelessBtServer.HFP_AUDIO_GATEWAY_UUID.toString())
        assertEquals(
            listOf("AT+BRSF=20", "AT+CIND=?", "AT+CIND?", "AT+CMER=3,0,0,1", "AT+CHLD=?"),
            AaWirelessBtServer.HFP_SLC_COMMANDS,
        )
    }
}
