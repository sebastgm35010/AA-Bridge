package dev.caraalink.link

import dev.caraalink.aa.AaServiceDiscovery
import dev.caraalink.video.CarDisplay
import dev.caraalink.video.CarScreen
import dev.caraalink.video.CarVideoEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TimeZone

class CarSessionWatchdogTest {

    @Test
    fun safeBitrateLeavesCbrHeadroomUnderCarbitLimit() {
        assertEquals(2_516_582, CarSession.safeEncoderBitrate(carBitRate = 4_194_304, userBitRateKbps = 6_000))
        assertEquals(4_000_000, CarSession.safeEncoderBitrate(carBitRate = 0, userBitRateKbps = 4_000))
    }

    @Test
    fun releasedOrClosedNeverReopensByItself() {
        assertFalse(CarSession.mayAutoOpenAa(released = true, screen = CarScreen.STARTING))
        assertFalse(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.CLOSED))
        assertFalse(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.SUPPORT))
        assertTrue(CarSession.mayAutoOpenAa(released = false, screen = CarScreen.STARTING))
    }

    @Test
    fun aStillScreenThatAnswersIsNotStalled() {
        assertFalse(CarSession.aaStalled(silentMs = 5_000, videoStaleMs = 60_000, silentLimitMs = 10_000))
        assertTrue(CarSession.aaStalled(silentMs = 10_001, videoStaleMs = 10_001, silentLimitMs = 10_000))
        // The clock redraws every minute, so no frame for longer is a frozen picture.
        assertTrue(CarSession.aaStalled(silentMs = 0, videoStaleMs = 90_001, silentLimitMs = 10_000))
    }

    @Test
    fun serverCountsAsLostAfterThirtySecondsWithoutAConnection() {
        assertFalse(CarSession.lostServer(connectionActive = false, inactiveForMs = 29_999))
        assertTrue(CarSession.lostServer(connectionActive = false, inactiveForMs = 30_000))
        assertFalse(CarSession.lostServer(connectionActive = true, inactiveForMs = 60_000))
    }

    @Test
    fun noVideoStreamWatchdogFiresOnlyWhenActiveSessionHasNoDataStream() {
        assertTrue(CarSession.noVideoStreamTimedOut(released = false, hasDataStream = false, hasTransport = true))
        assertFalse(CarSession.noVideoStreamTimedOut(released = true, hasDataStream = false, hasTransport = true))
        assertFalse(CarSession.noVideoStreamTimedOut(released = false, hasDataStream = true, hasTransport = true))
        assertFalse(CarSession.noVideoStreamTimedOut(released = false, hasDataStream = false, hasTransport = false))
    }

    @Test
    fun pxcHeartbeatSkipsWhenBackloggedOrClosed() {
        val stream = FakeStream()
        assertTrue(PxcChannel.shouldSendHeartbeat(stream))
        stream.fakeBacklogBytes = 128
        assertFalse(PxcChannel.shouldSendHeartbeat(stream))
        stream.fakeBacklogBytes = 0
        stream.close()
        assertFalse(PxcChannel.shouldSendHeartbeat(stream))
    }

    @Test
    fun carbitMirrorCombinesSpsPpsAndIdrUnderOneLengthHeaderWhileQdSplits() {
        val cfg = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x28)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22)

        val combined = CarSession.buildMirrorFramePacket(cfg, idr, combineConfig = true)
        val singleLen = ByteBuffer.wrap(combined, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(cfg.size + idr.size, singleLen)
        assertEquals(4 + cfg.size + idr.size, combined.size)
        assertArrayEquals(cfg + idr, combined.copyOfRange(4, combined.size))

        val split = CarSession.buildMirrorFramePacket(cfg, idr, combineConfig = false)
        assertEquals(4 + cfg.size + 4 + idr.size, split.size)
        val firstLen = ByteBuffer.wrap(split, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(cfg.size, firstLen)
    }

    @Test
    fun pxcHeartbeatTimeoutRequiresBothThreeSentAndElapsedThreshold() {
        assertFalse(PxcChannel.isHeartbeatTimedOut(nowMs = 20_000L, lastReplyAtMs = 1_000L, heartbeatsSent = 2))
        assertFalse(PxcChannel.isHeartbeatTimedOut(nowMs = 10_999L, lastReplyAtMs = 1_000L, heartbeatsSent = 3))
        assertFalse(PxcChannel.isHeartbeatTimedOut(nowMs = 20_000L, lastReplyAtMs = 0L, heartbeatsSent = 5))
        assertTrue(PxcChannel.isHeartbeatTimedOut(nowMs = 11_000L, lastReplyAtMs = 1_000L, heartbeatsSent = 3))
        assertTrue(PxcChannel.isHeartbeatTimedOut(nowMs = 11_000L, lastReplyAtMs = 1_000L, heartbeatsSent = 1, awaitingReply = true))
    }

    @Test
    fun parsesH264SpsProfileAndLevelFromFourAndThreeByteStartCodes() {
        val annexB4 = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0xC0.toByte(), 0x28, 0x00)
        assertEquals(66 to 40, CarVideoEncoder.parseSpsProfileAndLevel(annexB4))

        val annexB3 = byteArrayOf(0, 0, 1, 0x67, 0x64, 0x00, 0x29)
        assertEquals(100 to 41, CarVideoEncoder.parseSpsProfileAndLevel(annexB3))

        val nonSps = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33)
        assertNull(CarVideoEncoder.parseSpsProfileAndLevel(nonSps))
    }

    private fun adbPacket(cmd: Int, arg0: Int, arg1: Int, payload: ByteArray): ByteArray {
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(AdbTransport.computeDataCheck(payload, skipChecksum = false))
            .putInt(cmd xor -1).array()
        return hdr + payload
    }

    @Test
    fun chunkLengthUsesExactMaxDataWithoutSplitting() {
        assertEquals(16384, AdbTransport.chunkLength(20_000, 16384))
        assertEquals(16384, AdbTransport.chunkLength(16384, 16384))
        assertEquals(4096, AdbTransport.chunkLength(10_000, 4096))
        assertEquals(512, AdbTransport.chunkLength(512, 16384))
        assertEquals(4, AdbTransport.chunkLength(4, 16384))
    }

    @Test
    fun computeDataCheckZeroesChecksumWhenSkipping() {
        val payload = byteArrayOf(10, 20, 30, 0xFF.toByte())
        assertEquals(0, AdbTransport.computeDataCheck(payload, skipChecksum = true))
        assertEquals(10 + 20 + 30 + 255, AdbTransport.computeDataCheck(payload, skipChecksum = false))
    }

    @Test
    fun readExactPacketReadsMultiPacketAndResyncsGarbage() {
        val p1Data = ByteArray(512) { (it and 0x7F).toByte() }
        val streamBytes = byteArrayOf(0x12, 0x34, 0x56) +
            adbPacket(AdbTransport.CMD_WRTE, 9, 1, p1Data) +
            adbPacket(AdbTransport.CMD_OKAY, 9, 1, ByteArray(0))
        val input = ByteArrayInputStream(streamBytes)
        val headerBuf = ByteArray(24)
        var skippedTotal = 0

        val pkt1 = AdbTransport.readExactPacket(input, headerBuf) { skippedTotal += it }
        assertNotNull(pkt1)
        assertEquals(3, skippedTotal)
        assertEquals(AdbTransport.CMD_WRTE, pkt1!!.cmd)
        assertEquals(9, pkt1.arg0)
        assertEquals(1, pkt1.arg1)
        assertArrayEquals(p1Data, pkt1.payload)

        val pkt2 = AdbTransport.readExactPacket(input, headerBuf) { skippedTotal += it }
        assertNotNull(pkt2)
        assertEquals(AdbTransport.CMD_OKAY, pkt2!!.cmd)
        assertEquals(0, pkt2.payload.size)
        assertNull(AdbTransport.readExactPacket(input, headerBuf))
    }

    @Test
    fun geely720pAutoCropAndTouchMapMatchDisplayEdges() {
        val (wm, hm) = AaServiceDiscovery.autoMargin(AaServiceDiscovery.AaResolution.R1280X720, carWidth = 1920, carHeight = 640)
        assertEquals(0, wm)
        assertEquals(294, hm)
        assertEquals(
            0 to 0,
            CarDisplay.mapAaTouch(
                x = 0f, y = 0f,
                displayWidth = 1920, displayHeight = 640,
                videoWidth = 1280, videoHeight = 720,
                widthMargin = wm, heightMargin = hm,
                fillMode = false,
            ),
        )
        assertEquals(
            1279 to 425,
            CarDisplay.mapAaTouch(
                x = 1919f, y = 639f,
                displayWidth = 1920, displayHeight = 640,
                videoWidth = 1280, videoHeight = 720,
                widthMargin = wm, heightMargin = hm,
                fillMode = false,
            ),
        )
    }

    @Test
    fun pullStreamStallWatchdogRequiresActiveRequestedStreamAndElapsedTimeout() {
        assertFalse(CarSession.pullStreamStalled(released = true, hasDataStream = true, frameRequests = 10, stalledMs = 15_000))
        assertFalse(CarSession.pullStreamStalled(released = false, hasDataStream = false, frameRequests = 10, stalledMs = 15_000))
        assertFalse(CarSession.pullStreamStalled(released = false, hasDataStream = true, frameRequests = 0, stalledMs = 15_000))
        assertFalse(CarSession.pullStreamStalled(released = false, hasDataStream = true, frameRequests = 10, stalledMs = 11_999))
        assertTrue(CarSession.pullStreamStalled(released = false, hasDataStream = true, frameRequests = 10, stalledMs = 12_000))
    }

    @Test
    fun qualcommEncoderDetectionMatchesQtiAndQcomOnly() {
        assertTrue(CarVideoEncoder.isQualcommEncoder("c2.qti.avc.encoder"))
        assertTrue(CarVideoEncoder.isQualcommEncoder("OMX.qcom.video.encoder.avc"))
        assertFalse(CarVideoEncoder.isQualcommEncoder("OMX.sprd.h264.encoder"))
        assertFalse(CarVideoEncoder.isQualcommEncoder("c2.android.avc.encoder"))
    }

    @Test
    fun mapsGeelyTouchesWithoutLooperHop() {
        assertEquals(
            680 to 252,
            CarDisplay.mapAaTouch(
                x = 680f, y = 252f,
                displayWidth = 1920, displayHeight = 640,
                videoWidth = 1920, videoHeight = 1080,
                widthMargin = 0, heightMargin = 440,
                fillMode = false,
            ),
        )
        assertEquals(
            0 to 0,
            CarDisplay.mapAaTouch(
                x = 0f, y = 0f,
                displayWidth = 1920, displayHeight = 640,
                videoWidth = 1920, videoHeight = 1080,
                widthMargin = 0, heightMargin = 440,
                fillMode = false,
            ),
        )
        assertEquals(
            1919 to 639,
            CarDisplay.mapAaTouch(
                x = 1919f, y = 639f,
                displayWidth = 1920, displayHeight = 640,
                videoWidth = 1920, videoHeight = 1080,
                widthMargin = 0, heightMargin = 440,
                fillMode = false,
            ),
        )
        assertEquals(
            1919 to 1079,
            CarDisplay.mapAaTouch(
                x = 2500f, y = 2000f,
                displayWidth = 1920, displayHeight = 640,
                videoWidth = 1920, videoHeight = 1080,
                widthMargin = 0, heightMargin = 0,
                fillMode = true,
            ),
        )
    }

    @Test
    fun buildsSyncTimePayloadWithTimezoneOffset() {
        val tz = TimeZone.getTimeZone("America/Lima")
        val fields = CarFeatures.syncTimeFields(nowMs = 1_700_000_000_000L, timeZone = tz)
        assertEquals(1_700_000_000_000L, fields.time)
        assertEquals(1_700_000_000_000L - 5 * 3_600_000L, fields.currentTime)
        assertEquals("America/Lima", fields.currentTimeZone)
    }
}
