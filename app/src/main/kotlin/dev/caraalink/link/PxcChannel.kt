package dev.caraalink.link

import android.os.Build
import dev.caraalink.diagnostics.DiagnosticLogger
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PXC control protocol on tcp:10922 (claude/roadmap.md "PXC + mirror
 * protocol"): 16-byte LE head `cmd, totalLen, cmd^totalLen, extra` + body.
 * The first head on a stream opens a channel and is echoed with cmd+1; later
 * requests get reply cmd+1 (except the no-reply set). Only CLIENT_INFO gets a
 * real body; everything else is acknowledged empty and logged so the next
 * live test shows what the head unit expects.
 */
class PxcChannel(
    private val logger: DiagnosticLogger,
    private val onClientInfo: (JSONObject) -> Unit,
    /** Body for the reply to a car request, or null for an empty ack. */
    private val replyBody: (cmd: Int) -> ByteArray? = { null },
    private val onHeartbeatTimeout: () -> Unit = {},
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AdbTransport.StreamHandler {

    private val stateLock = Any()
    private val buffers = HashMap<Int, ByteArray>()
    private val channelOf = HashMap<Int, Int>()

    override fun onOpen(stream: MirrorStream) = synchronized(stateLock) {
        if (!stream.closed) buffers[stream.localId] = ByteArray(0)
    }

    override fun onClose(stream: MirrorStream) = synchronized(stateLock) {
        buffers.remove(stream.localId)
        val kind = channelOf.remove(stream.localId)
        if (kind == P2C_CHANNEL && p2cStream === stream) {
            p2cStream = null
            awaitingHeartbeatReply = false
            lastHeartbeatSentAtMs = 0L
            stopHeartbeat()
        }
    }

    private var heartbeat: Thread? = null
    @Volatile private var p2cStream: MirrorStream? = null
    @Volatile private var lastP2cReplyAtMs = 0L
    @Volatile private var lastHeartbeatSentAtMs = 0L
    @Volatile private var awaitingHeartbeatReply = false
    @Volatile private var heartbeatsSent = 0

    /** Sends a phone-to-car request on the P2C channel; false if it isn't open. */
    fun sendP2C(cmd: Int, body: ByteArray): Boolean {
        val s = p2cStream?.takeIf { !it.closed } ?: return false
        logger.log("PXC P2C send 0x${hex(cmd)} len=${body.size}" + preview(body))
        s.write(head(cmd, body, 0))
        return true
    }

    /**
     * Channel 0x20000 is phone-to-car (CarbitLink's PXCForCar-P2C): the phone
     * sends requests there, including the 0x70000000 keep-alive the car also
     * sends us. Without it the car drops the session ~5 s in.
     */
    private fun startHeartbeat(stream: MirrorStream) {
        heartbeat?.interrupt()
        lastP2cReplyAtMs = clockMs()
        lastHeartbeatSentAtMs = 0L
        awaitingHeartbeatReply = false
        heartbeatsSent = 0
        heartbeat = Thread({
            try {
                while (!stream.closed) {
                    val now = clockMs()
                    if (isHeartbeatTimedOut(now, lastP2cReplyAtMs, heartbeatsSent, awaitingReply = awaitingHeartbeatReply)) {
                        logger.log("PXC P2C heartbeat timeout (${now - lastP2cReplyAtMs}ms without reply after $heartbeatsSent heartbeats)")
                        onHeartbeatTimeout()
                        break
                    }
                    if (!awaitingHeartbeatReply && shouldSendHeartbeat(stream) && now - lastHeartbeatSentAtMs >= HEARTBEAT_INTERVAL_MS) {
                        awaitingHeartbeatReply = true
                        lastHeartbeatSentAtMs = now
                        heartbeatsSent++
                        stream.write(head(HEARTBEAT, ByteArray(0), 0))
                    }
                    Thread.sleep(HEARTBEAT_POLL_MS)
                }
            } catch (_: InterruptedException) {
            }
        }, "PxcHeartbeat").also { it.isDaemon = true; it.start() }
    }

    private fun stopHeartbeat() {
        heartbeat?.interrupt()
        heartbeat = null
    }

    override fun onData(stream: MirrorStream, data: ByteArray) {
        val packets = ArrayList<Triple<Int, Int, ByteArray>>()
        synchronized(stateLock) {
            if (stream.closed) return
            var buf = (buffers[stream.localId] ?: ByteArray(0)) + data
            while (buf.size >= 16) {
                val bb = ByteBuffer.wrap(buf, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
                val cmd = bb.getInt(0)
                val total = bb.getInt(4)
                if (cmd xor total != bb.getInt(8) || total < 16 || total > MAX_PACKET_BYTES) {
                    logger.log("PXC bad head on ${stream.localId} (total=$total), dropping ${buf.size} bytes")
                    buf = ByteArray(0)
                    break
                }
                if (buf.size < total) break
                val body = buf.copyOfRange(16, total)
                val extra = bb.getInt(12)
                buf = buf.copyOfRange(total, buf.size)
                packets.add(Triple(cmd, extra, body))
            }
            if (!stream.closed) {
                buffers[stream.localId] = buf
            } else {
                buffers.remove(stream.localId)
            }
        }
        for ((cmd, extra, body) in packets) {
            handle(stream, cmd, extra, body)
        }
    }

    private fun handle(stream: MirrorStream, cmd: Int, extra: Int, body: ByteArray) {
        val kind = synchronized(stateLock) {
            val existing = channelOf[stream.localId]
            if (existing == null) {
                channelOf[stream.localId] = cmd
                if (cmd == P2C_CHANNEL) {
                    p2cStream = stream
                    startHeartbeat(stream)
                }
                null
            } else {
                existing
            }
        }
        if (kind == null) {
            logger.log("PXC channel open 0x${hex(cmd)} on stream ${stream.localId}")
            stream.write(head(cmd + 1, ByteArray(0), extra))
            return
        }
        if (kind == P2C_CHANNEL) {
            // Replies to our requests; never answer these.
            lastP2cReplyAtMs = clockMs()
            awaitingHeartbeatReply = false
            if (cmd != HEARTBEAT + 1) logger.log("PXC P2C reply 0x${hex(cmd)} len=${body.size}" + preview(body))
            return
        }
        if (cmd != HEARTBEAT && cmd != 0x10750 && cmd != 0x10430) {
            val previewLimit = if (cmd == CLIENT_INFO) CLIENT_INFO_PREVIEW_LIMIT else DEFAULT_PREVIEW_LIMIT
            logger.log("PXC C2P 0x${hex(cmd)} len=${body.size}" + preview(body, previewLimit))
        }
        when {
            cmd == CLIENT_INFO -> {
                runCatching { onClientInfo(JSONObject(String(body, Charsets.UTF_8))) }
                stream.write(head(cmd + 1, clientInfoReply(), 0))
            }
            needsReply(cmd) -> stream.write(head(cmd + 1, replyBody(cmd) ?: ByteArray(0), 0))
        }
    }

    /** Key names from CarbitLink's CLIENT_INFO reply builder; RSA fields omitted. */
    private fun clientInfoReply(): ByteArray = JSONObject()
        .put("pxcVersion", "1.0.2")
        .put("phoneUUID", "caraalink-" + Build.MODEL.replace(' ', '_'))
        .put("phoneBrand", Build.BRAND)
        .put("phoneModel", Build.MODEL)
        .put("phoneOsVersion", Build.VERSION.SDK_INT.toString())
        .put("phoneOs", "android")
        .put("token", 0)
        .put("supportH264IFrame", true)
        .toString().toByteArray(Charsets.UTF_8)

    private fun head(cmd: Int, body: ByteArray, extra: Int): ByteArray {
        val total = 16 + body.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(total).putInt(cmd xor total).putInt(extra).put(body).array()
    }

    private fun needsReply(cmd: Int) = !(cmd == 0x40010 || cmd == 0x30030 || cmd == 0x30020 ||
        cmd == 0x30040 || cmd == 0x102B0 || (cmd and 0xFF000000.toInt()) == 0x60000000)

    private fun preview(body: ByteArray, maxChars: Int = DEFAULT_PREVIEW_LIMIT): String {
        if (body.isEmpty()) return ""
        val text = String(body, Charsets.UTF_8)
        return if (text.all { it == '\n' || it == '\r' || it == '\t' || it.code in 32..126 }) {
            " " + text.replace(Regex("\\s+"), " ").take(maxChars)
        } else {
            " hex=" + body.take(48).joinToString("") { "%02X".format(it) }
        }
    }

    private fun hex(v: Int) = "%08X".format(v)

    companion object {
        const val CLIENT_INFO = 0x10010
        const val P2C_CHANNEL = 0x20000
        const val HEARTBEAT = 0x70000000
        const val MAX_PACKET_BYTES = 1024 * 1024
        private const val DEFAULT_PREVIEW_LIMIT = 300
        private const val CLIENT_INFO_PREVIEW_LIMIT = 4096
        internal const val HEARTBEAT_ACK_TIMEOUT_MS = 8_000L
        private const val HEARTBEAT_INTERVAL_MS = 2_000L
        private const val HEARTBEAT_POLL_MS = 1_000L

        /** Avoid piling up stale heartbeats when the head unit's P2C stream is backed up. */
        internal fun shouldSendHeartbeat(stream: MirrorStream): Boolean = !stream.closed && stream.backlogBytes() == 0

        /** Detects a half-dead link where P2C heartbeats go unanswered without raising EIO. */
        internal fun isHeartbeatTimedOut(
            nowMs: Long,
            lastReplyAtMs: Long,
            heartbeatsSent: Int,
            timeoutMs: Long = HEARTBEAT_ACK_TIMEOUT_MS,
            awaitingReply: Boolean = false,
        ): Boolean = (heartbeatsSent >= 3 || (heartbeatsSent >= 1 && awaitingReply)) &&
            lastReplyAtMs > 0L &&
            (nowMs - lastReplyAtMs) >= timeoutMs
    }
}
