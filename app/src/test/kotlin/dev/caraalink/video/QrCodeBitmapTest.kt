package dev.caraalink.video

import org.junit.Assert.assertEquals
import org.junit.Test

class QrCodeBitmapTest {

    @Test
    fun wifiPayload_formatsPlainAndEscapedFields() {
        assertEquals(
            "WIFI:T:WPA;S:Geely-AA;P:geely2024;;",
            QrCodeBitmap.wifiPayload("Geely-AA", "geely2024"),
        )
        assertEquals(
            """WIFI:T:WPA;S:My\;Car\:AP;P:p\,a\\s\;s;;""",
            QrCodeBitmap.wifiPayload("My;Car:AP", "p,a\\s;s"),
        )
    }
}
