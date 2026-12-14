package dev.caraalink.link

import android.os.Process
import android.util.Log
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.usb.UsbAccessoryConnection
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

/**
 * Device side of the ADB-over-AOA link the head unit speaks. Wire behaviour
 * matches what was confirmed from CarbitLink's libjadbd (claude/roadmap.md):
 * a 24-byte zero write before reading, jadbd's exact CNXN reply, and header
 * and payload sent as separate writes. Streams follow the public ADB spec:
 * OPEN -> OKAY(local, remote), WRTE needs an OKAY before the next WRTE.
 */
class AdbTransport(
    private val conn: UsbAccessoryConnection,
    private val logger: DiagnosticLogger,
    private val handlerFor: (service: String) -> StreamHandler?,
    private val onClosed: (reason: String) -> Unit,
) : CarTransport {

    interface StreamHandler {
        fun onOpen(stream: MirrorStream) {}
        fun onData(stream: MirrorStream, data: ByteArray)
        fun onClose(stream: MirrorStream) {}
    }

    inner class Stream(override val localId: Int, val remoteId: Int, val service: String, val handler: StreamHandler) : MirrorStream {
        // Queue complete writes so clearBacklog() only drops whole unsent frames and never
        // truncates the tail of an already-started length-prefixed frame on the wire.
        private val pendingMessages = ArrayDeque<Queued>()
        private var activeMessage: Queued? = null
        private var activeOffset = 0
        private var queuedBytes = 0
        private var canSend = true
        private val closedFlag = AtomicBoolean(false)
        override val closed: Boolean get() = closedFlag.get()

        /** Queues [data] (split to maxdata chunks as it pumps); sent one WRTE per remote OKAY. */
        override fun write(data: ByteArray) {
            if (data.isEmpty()) return
            var dropped = false
            synchronized(this) {
                if (closedFlag.get()) return
                if (queuedBytes + data.size > MAX_STREAM_QUEUE_BYTES) {
                    dropped = true
                } else {
                    pendingMessages.add(Queued(data))
                    queuedBytes += data.size
                }
            }
            if (dropped) {
                logger.log("stream '$service' queue cap (${MAX_STREAM_QUEUE_BYTES}B) exceeded -- dropping ${data.size}B packet to protect head unit")
                return
            }
            pump()
        }

        override fun backlogAgeMs(): Long = synchronized(this) {
            activeMessage?.ageMs() ?: pendingMessages.peek()?.ageMs() ?: 0L
        }

        override fun backlogBytes(): Int = synchronized(this) { queuedBytes }

        override fun clearBacklog() = synchronized(this) {
            var dropped = 0
            while (pendingMessages.isNotEmpty()) {
                val msg = pendingMessages.poll() ?: break
                dropped += msg.bytes.size
            }
            queuedBytes = (queuedBytes - dropped).coerceAtLeast(0)
        }

        internal fun onRemoteOkay() {
            synchronized(this) { canSend = true }
            pump()
        }

        private fun pump() {
            val chunk = synchronized(this) {
                if (!canSend || closedFlag.get()) return
                var msg = activeMessage
                if (msg == null) {
                    msg = pendingMessages.poll() ?: return
                    activeMessage = msg
                    activeOffset = 0
                }
                val remaining = msg.bytes.size - activeOffset
                val n = safeUsbChunkLength(remaining, maxData)
                val slice = msg.bytes.copyOfRange(activeOffset, activeOffset + n)
                activeOffset += n
                if (activeOffset >= msg.bytes.size) {
                    activeMessage = null
                    activeOffset = 0
                }
                queuedBytes = (queuedBytes - n).coerceAtLeast(0)
                canSend = false
                slice
            }
            sendPacket(CMD_WRTE, localId, remoteId, chunk, highPriority = service != VIDEO_SERVICE)
        }

        fun close() {
            if (!closedFlag.compareAndSet(false, true)) return
            synchronized(this) {
                pendingMessages.clear()
                activeMessage = null
                activeOffset = 0
                queuedBytes = 0
            }
            sendPacket(CMD_CLSE, localId, remoteId, EMPTY)
            streams.remove(localId)
            handler.onClose(this)
        }

        internal fun closedByRemote() {
            if (!closedFlag.compareAndSet(false, true)) return
            synchronized(this) {
                pendingMessages.clear()
                activeMessage = null
                activeOffset = 0
                queuedBytes = 0
            }
            streams.remove(localId)
            handler.onClose(this)
        }
    }

    private class OutboundPacket(val header: ByteArray, val payload: ByteArray)

    private val running = AtomicBoolean(false)
    private val streams = ConcurrentHashMap<Int, Stream>()
    private val nextLocalId = AtomicInteger(1)
    private val writeLock = Any()
    private val queueLock = ReentrantLock()
    private val queueNotEmpty = queueLock.newCondition()
    private val controlOutbound = ArrayDeque<OutboundPacket>()
    private val videoOutbound = ArrayDeque<OutboundPacket>()
    @Volatile private var maxData = 4096
    private var readThread: Thread? = null
    @Volatile private var writeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        readThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            // One reversible experiment, not a confirmed fix (chatgpt-status.md
            // "External repo review for the EIO lead"): BLECarbitlink's own
            // protocol notes cite the *exact* EIO signature we keep hitting --
            // "a redundant set_configuration() on an already-configured
            // accessory makes the FIRST bulk write fail with EIO" -- from their
            // Linux host-side emulator, not proven against the real
            // CarbitLink dongle. A short settle delay before our own first
            // write can't fix a cause on CarbitLink's side, but if their host
            // stack is still finishing USB enumeration/configuration right as
            // we reopen (most likely right after our own reconnect retry),
            // writing the zero kick immediately is the worst possible timing
            // to land in that window. Cheap and reversible; revert if it
            // makes no measurable difference to EIO frequency.
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
                return@Thread // stop() interrupted the settle delay and already closed the transport.
            }
            // Confirmed real (owner-captured log, 2026-11-09): when the
            // accessory has already vanished (physical USB-C disconnect at
            // the port level, not an app-layer issue), every one of
            // sendZeroKick()'s 50 attempts fails and it used to just return
            // silently -- readLoop() then entered anyway and blocked forever
            // on conn.input.read(), a plain FileInputStream over the raw fd
            // with no read timeout. That dead thread never called stop(),
            // so scheduleTransportReconnect() never ran again and the only
            // way out was force-quitting the app. Skip readLoop() entirely
            // when the handshake write itself never got through.
            if (sendZeroKick()) {
                writeThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                    writeLoop()
                }, "AdbTransport-out").also { it.isDaemon = true; it.start() }
                readLoop()
            } else {
                // Phrasing matches UsbLinkForegroundService.isTransportIoFailure()
                // so this is treated as a retryable transport failure, not a
                // clean close -- otherwise this path would stop the service
                // outright instead of trying to reconnect.
                stop("write failed: device not responding after zero kick retries")
            }
        }, "AdbTransport").also { it.start() }
    }

    override fun stop(reason: String) {
        if (!running.compareAndSet(true, false)) return
        val openStreams = streams.values.toList()
        queueLock.lock()
        try {
            controlOutbound.clear()
            videoOutbound.clear()
            queueNotEmpty.signalAll()
        } finally {
            queueLock.unlock()
        }
        writeThread?.interrupt()
        // On graceful stop or watchdog reset, send best-effort CMD_CLSE + trailing 24-byte zero packet
        // (matching CarbitLink libjadbd) on a bounded daemon thread so a stalled USB OUT fd can never hang stop().
        if (reason == "stopped by user" || reason.startsWith("watchdog")) {
            val closer = Thread({
                runCatching {
                    synchronized(writeLock) {
                        openStreams.forEach { s -> sendCloseLocked(s.localId, s.remoteId) }
                        conn.output.write(ByteArray(24))
                        conn.output.flush()
                    }
                }
            }, "AdbTransport-close").apply { isDaemon = true; start() }
            runCatching { closer.join(CLOSE_FLUSH_TIMEOUT_MS) }
        }
        openStreams.forEach { it.closedByRemote() }
        conn.close()
        readThread?.interrupt()
        logger.log("Transport stopped: $reason")
        onClosed(reason)
    }

    private fun sendCloseLocked(localId: Int, remoteId: Int) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CMD_CLSE).putInt(localId).putInt(remoteId).putInt(0)
            .putInt(0).putInt(CMD_CLSE xor -1).array()
        conn.output.write(header)
        conn.output.flush()
    }

    private fun takeNextOutbound(): OutboundPacket? {
        queueLock.lock()
        try {
            while (running.get() && controlOutbound.isEmpty() && videoOutbound.isEmpty()) {
                queueNotEmpty.await()
            }
            if (!running.get()) return null
            return controlOutbound.poll() ?: videoOutbound.poll()
        } finally {
            queueLock.unlock()
        }
    }

    private fun writeLoop() {
        try {
            while (running.get()) {
                val pkt = takeNextOutbound() ?: break
                synchronized(writeLock) {
                    if (!running.get()) return
                    conn.output.write(pkt.header)
                    if (pkt.payload.isNotEmpty()) conn.output.write(pkt.payload)
                    conn.output.flush()
                }
            }
        } catch (_: InterruptedException) {
        } catch (e: IOException) {
            if (!running.get()) return
            logger.log("write failed: ${e.message}")
            Thread({ stop("write failed: ${e.message}") }, "AdbTransport-stop").start()
        }
    }

    /** Returns false if every attempt failed -- caller must not enter [readLoop] on that fd. */
    private fun sendZeroKick(): Boolean {
        var consecutiveEnodev = 0
        repeat(50) { attempt ->
            try {
                synchronized(writeLock) { conn.output.write(ByteArray(24)); conn.output.flush() }
                logger.log("zero kick sent (attempt ${attempt + 1}), waiting for CNXN")
                return true
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                logger.log("zero kick attempt ${attempt + 1} failed: $msg")
                if (msg.contains("ENODEV", ignoreCase = true)) {
                    consecutiveEnodev++
                    if (consecutiveEnodev >= ZERO_KICK_ENODEV_ABORT) {
                        logger.log("zero kick aborting early after $consecutiveEnodev ENODEV errors")
                        return false
                    }
                } else {
                    consecutiveEnodev = 0
                }
                try { Thread.sleep(20) } catch (_: InterruptedException) { return false } // stopped mid-retry
            }
        }
        return false
    }

    private fun readLoop() {
        // 16 KB = the accessory driver's bulk buffer; the probe that worked live used this size.
        val buffer = ByteArray(16 * 1024)
        var pending = ByteArray(0)
        var reason = "eof"
        try {
            while (running.get()) {
                val n = conn.input.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                pending += buffer.copyOfRange(0, n)
                while (true) {
                    var offset = 0
                    while (pending.size - offset >= 24 && !headerValid(pending, offset)) offset++
                    if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
                    if (pending.size < 24) break
                    val hb = ByteBuffer.wrap(pending, 0, 24).order(ByteOrder.LITTLE_ENDIAN)
                    val len = hb.getInt(12)
                    if (len < 0 || len > MAX_ADB_PAYLOAD) {
                        // Invalid payload length: advance past first byte to resync instead of wedging into OOM.
                        pending = pending.copyOfRange(1, pending.size)
                        continue
                    }
                    if (pending.size - 24 < len) break
                    val payload = pending.copyOfRange(24, 24 + len)
                    handlePacket(hb.getInt(0), hb.getInt(4), hb.getInt(8), payload)
                    pending = pending.copyOfRange(24 + len, pending.size)
                }
            }
        } catch (e: IOException) {
            reason = e.message ?: "io error"
        } catch (e: Exception) {
            Log.e(TAG, "readLoop crashed", e)
            reason = "crash: ${e.message}"
        }
        stop(reason)
    }

    private fun handlePacket(cmd: Int, arg0: Int, arg1: Int, payload: ByteArray) {
        when (cmd) {
            CMD_CNXN -> {
                // Values per libjadbd TransportBase::handleConn (claude/roadmap.md).
                val isNew = (arg0 == VERSION || arg0 == VERSION_SKIP_CHECKSUM) && arg1 != 0x1000
                maxData = if (isNew && arg1 > 0) arg1.coerceIn(4096, MAX_ADB_PAYLOAD) else 4096
                logger.log("CNXN from head unit v=0x${Integer.toHexString(arg0)} maxdata=$arg1 (using $maxData) '${ascii(payload)}'")
                // Old streams belong to the previous connection.
                streams.values.toList().forEach { it.closedByRemote() }
                sendPacket(CMD_CNXN, if (isNew) VERSION_SKIP_CHECKSUM else VERSION, maxData, BANNER)
            }
            CMD_OPEN -> {
                val service = ascii(payload).trimEnd('\u0000')
                val handler = handlerFor(service)
                if (handler == null) {
                    logger.log("OPEN '$service' remote=$arg0 -> refused")
                    sendPacket(CMD_CLSE, 0, arg0, EMPTY)
                    return
                }
                val stream = Stream(nextLocalId.getAndIncrement(), arg0, service, handler)
                streams[stream.localId] = stream
                logger.log("OPEN '$service' remote=$arg0 -> local=${stream.localId}")
                sendPacket(CMD_OKAY, stream.localId, arg0, EMPTY)
                if (!running.get() || stream.closed) {
                    streams.remove(stream.localId)
                    return
                }
                try {
                    handler.onOpen(stream)
                } catch (e: Exception) {
                    Log.e(TAG, "handler onOpen for $service threw", e)
                    logger.log("handler $service onOpen threw: $e")
                }
            }
            CMD_WRTE -> {
                val stream = streams[arg1]
                if (stream == null) {
                    sendPacket(CMD_CLSE, 0, arg0, EMPTY)
                    return
                }
                sendPacket(CMD_OKAY, stream.localId, stream.remoteId, EMPTY)
                try {
                    stream.handler.onData(stream, payload)
                } catch (e: Exception) {
                    Log.e(TAG, "handler for ${stream.service} threw", e)
                    logger.log("handler ${stream.service} threw: $e")
                }
            }
            CMD_OKAY -> streams[arg1]?.onRemoteOkay()
            CMD_CLSE -> {
                val stream = streams[arg1]
                if (stream != null) {
                    logger.log("CLSE '${stream.service}' local=${stream.localId}")
                    stream.closedByRemote()
                }
            }
            else -> logger.log("unhandled ADB cmd 0x${Integer.toHexString(cmd)}")
        }
    }

    private fun sendPacket(cmd: Int, arg0: Int, arg1: Int, payload: ByteArray, highPriority: Boolean = true) {
        if (!running.get()) return
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(arg0).putInt(arg1).putInt(payload.size)
            .putInt(payload.sumOf { it.toInt() and 0xFF })
            .putInt(cmd xor -1).array()
        queueLock.lock()
        try {
            if (!running.get()) return
            if (highPriority) controlOutbound.offer(OutboundPacket(header, payload))
            else videoOutbound.offer(OutboundPacket(header, payload))
            queueNotEmpty.signal()
        } finally {
            queueLock.unlock()
        }
    }

    internal fun headerValid(b: ByteArray, offset: Int = 0): Boolean {
        if (b.size - offset < 24) return false
        val bb = ByteBuffer.wrap(b, offset, 24).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.getInt(0)
        val len = bb.getInt(12)
        val magic = bb.getInt(20)
        if (magic != (cmd xor -1)) return false
        if (len < 0 || len > MAX_ADB_PAYLOAD) return false
        return cmd == CMD_CNXN || cmd == CMD_OPEN || cmd == CMD_OKAY ||
            cmd == CMD_CLSE || cmd == CMD_WRTE || cmd == CMD_AUTH
    }

    private fun ascii(b: ByteArray) = String(b, Charsets.US_ASCII)

    companion object {
        private const val TAG = "AdbTransport"
        private const val VIDEO_SERVICE = "tcp:10920"
        private const val ZERO_KICK_ENODEV_ABORT = 3
        private const val CLOSE_FLUSH_TIMEOUT_MS = 250L
        private const val VERSION = 0x01000000
        private const val VERSION_SKIP_CHECKSUM = 0x01000001
        internal const val MAX_ADB_PAYLOAD = 2 * 1024 * 1024
        internal const val MAX_STREAM_QUEUE_BYTES = 4 * 1024 * 1024

        /**
         * Avoids USB bulk writes whose payload length is an exact multiple of 64 bytes
         * (covers 64B/512B/1024B wMaxPacketSize). Android f_accessory does not emit a
         * trailing ZLP, so stepping back by 4 bytes guarantees a hardware short packet.
         */
        internal fun safeUsbChunkLength(remaining: Int, maxData: Int): Int {
            val capped = minOf(remaining, maxData.coerceAtLeast(1))
            return if (capped >= 64 && capped % 64 == 0) capped - 4 else capped
        }
        private val EMPTY = ByteArray(0)
        private val BANNER = "device::ro.product.name=jadbd".toByteArray(Charsets.US_ASCII)

        private fun cmd(s: String) = s[0].code or (s[1].code shl 8) or (s[2].code shl 16) or (s[3].code shl 24)
        val CMD_CNXN = cmd("CNXN")
        val CMD_OPEN = cmd("OPEN")
        val CMD_OKAY = cmd("OKAY")
        val CMD_CLSE = cmd("CLSE")
        val CMD_WRTE = cmd("WRTE")
        val CMD_AUTH = cmd("AUTH")
    }
}
