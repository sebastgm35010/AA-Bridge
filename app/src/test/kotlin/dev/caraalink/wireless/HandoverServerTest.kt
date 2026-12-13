package dev.caraalink.wireless

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HandoverServerTest {

    @Test
    fun parseOfferJson_acceptsValidPayloadAndRejectsInvalid() {
        val valid = """{"driver":"Sebas Poco","ssid":"DIRECT-GE-POCO","pass":"geely12345","ip":"192.168.49.1","port":5277}"""
        val parsed = HandoverServer.parseOfferJson(valid)!!
        assertEquals("Sebas Poco", parsed.driver)
        assertEquals("DIRECT-GE-POCO", parsed.ssid)
        assertEquals("geely12345", parsed.password)
        assertEquals("192.168.49.1", parsed.ip)
        assertEquals(5277, parsed.port)

        assertNull(HandoverServer.parseOfferJson("""{"ssid":"DIRECT-GE-POCO","pass":"short"}"""))
        assertNull(HandoverServer.parseOfferJson("""{"ssid":"DIRECT-GE-POCO","pass":"geely12345","ip":"999.1.1.1"}"""))
        assertNull(HandoverServer.parseOfferJson("not json"))

        val autoOffer = HandoverServer.parseOfferJson("""{"driver":"Sebas","ssid":"","pass":"geely12345","ip":""}""")!!
        assertEquals("Sebas", autoOffer.driver)
        assertEquals("", autoOffer.ssid)
        assertEquals("geely12345", autoOffer.password)
        assertEquals("", autoOffer.ip)
        assertEquals(5277, autoOffer.port)
    }
}
