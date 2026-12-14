package dev.caraalink.link

import dev.caraalink.video.CarScreen
import dev.caraalink.video.CarVideoEncoder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CarSessionWatchdogTest {

    @Test
    fun safeBitrateLeavesCbrHeadroomUnderCarbitLimit() {
        assertEquals(3_565_158, CarSession.safeEncoderBitrate(carBitRate = 4_194_304, userBitRateKbps = 6_000))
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
        assertFalse(PxcChannel.isHeartbeatTimedOut(nowMs = 8_999L, lastReplyAtMs = 1_000L, heartbeatsSent = 3))
        assertFalse(PxcChannel.isHeartbeatTimedOut(nowMs = 20_000L, lastReplyAtMs = 0L, heartbeatsSent = 5))
        assertTrue(PxcChannel.isHeartbeatTimedOut(nowMs = 9_000L, lastReplyAtMs = 1_000L, heartbeatsSent = 3))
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
}
