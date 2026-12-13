package dev.caraalink.wireless

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import dev.caraalink.aa.AaProtobuf
import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.root.RootCarControl
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Temporary Android Auto Wireless Bluetooth RFCOMM bootstrapper (Option B).
 * Enables BT briefly while waiting for a paired phone, exchanges Wi-Fi AP credentials
 * over UUID 4de17a00-52cb-11e6-bdf4-0800200c9a66, and shuts BT right back off
 * once AA video begins on Wi-Fi so the car's Bluetooth stays free for calls/audio.
 */
class AaWirelessBtServer(private val context: Context) {

    companion object {
        val AA_WIRELESS_UUID: UUID = UUID.fromString("4de17a00-52cb-11e6-bdf4-0800200c9a66")
        val HFP_HANDS_FREE_UUID: UUID = UUID.fromString("0000111e-0000-1000-8000-00805f9b34fb")
        val HFP_AUDIO_GATEWAY_UUID: UUID = UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb")

        internal val HFP_SLC_COMMANDS = listOf(
            "AT+BRSF=20",
            "AT+CIND=?",
            "AT+CIND?",
            "AT+CMER=3,0,0,1",
            "AT+CHLD=?",
        )

        const val MSG_WIFI_START_REQUEST = 1
        const val MSG_WIFI_INFO_REQUEST = 2
        const val MSG_WIFI_INFO_RESPONSE = 3
        const val MSG_WIFI_CONNECT_STATUS = 6
        const val MSG_WIFI_START_RESPONSE = 7

        const val SECURITY_WPA2_PERSONAL = 8
        const val AP_TYPE_STATIC = 0

        internal fun encodeFrame(msgId: Int, payload: ByteArray): ByteArray {
            val len = payload.size
            val out = ByteArray(4 + len)
            out[0] = ((len ushr 8) and 0xFF).toByte()
            out[1] = (len and 0xFF).toByte()
            out[2] = ((msgId ushr 8) and 0xFF).toByte()
            out[3] = (msgId and 0xFF).toByte()
            if (len > 0) System.arraycopy(payload, 0, out, 4, len)
            return out
        }

        internal fun buildWifiStartRequest(ipAddress: String, port: Int): ByteArray =
            AaProtobuf.Writer()
                .string(1, ipAddress)
                .int(2, port)
                .build()

        internal fun buildWifiInfoResponse(ssid: String, password: String, bssid: String): ByteArray =
            AaProtobuf.Writer()
                .string(1, ssid)
                .string(2, password)
                .string(3, bssid.uppercase())
                .int(4, SECURITY_WPA2_PERSONAL)
                .int(5, AP_TYPE_STATIC)
                .build()
    }

    private val logger = DiagnosticLogger(context, "aa-bt-trigger")
    private val running = AtomicBoolean(false)
    @Volatile var isDiscoverable: Boolean = false
        private set
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var clientSocket: BluetoothSocket? = null
    @Volatile private var hfpServerSocket: BluetoothServerSocket? = null
    @Volatile private var hfpClientSocket: BluetoothSocket? = null
    private var acceptThread: Thread? = null
    private var hfpAcceptThread: Thread? = null
    private var pokeThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(
        ssid: String,
        password: String,
        apIp: String,
        bssid: String,
        tcpPort: Int = 5288,
        apIpProvider: () -> String = { apIp },
        onStatus: (String) -> Unit = {},
    ) {
        if (!running.compareAndSet(false, true)) return
        isDiscoverable = false
        val cleanBtName = ssid.trim('"').ifBlank { "Geely-AA" }
        val btOk = RootCarControl.enableBluetoothForTrigger(cleanBtName)
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: BluetoothAdapter.getDefaultAdapter()
        if (!btOk || adapter == null || !adapter.isEnabled) {
            logger.log("Bluetooth enable failed (btOk=$btOk, adapter=$adapter)")
            running.set(false)
            return
        }
        runCatching {
            if (adapter.name != cleanBtName) adapter.name = cleanBtName
        }
        enableDiscoverable(adapter, durationSec = 300)
        isDiscoverable = (adapter.scanMode == BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE)
        logger.log(
            "BT adapter ON name=${adapter.name} scanMode=${adapter.scanMode} " +
                "discoverable=$isDiscoverable; ap=${apIpProvider()}:$tcpPort bssid=$bssid",
        )

        acceptThread = Thread({
            try {
                val ss = adapter.listenUsingRfcommWithServiceRecord("AA Wireless", AA_WIRELESS_UUID)
                serverSocket = ss
                logger.log("RFCOMM listening on $AA_WIRELESS_UUID")
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    } ?: continue
                    logger.log("RFCOMM accepted ${sock.remoteDevice?.address}")
                    handleClient(sock, ssid, password, apIpProvider, bssid, tcpPort, onStatus)
                }
            } catch (e: Exception) {
                if (running.get()) logger.log("RFCOMM accept error: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { serverSocket?.close() }
                serverSocket = null
            }
        }, "AA-BT-Accept").apply { isDaemon = true; start() }

        hfpAcceptThread = Thread({
            try {
                val ss = adapter.listenUsingRfcommWithServiceRecord("Hands-Free", HFP_HANDS_FREE_UUID)
                hfpServerSocket = ss
                logger.log("HFP HF listening on $HFP_HANDS_FREE_UUID")
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    } ?: continue
                    logger.log("HFP HF accepted ${sock.remoteDevice?.address}")
                    handleHfpSlc(sock, onStatus)
                }
            } catch (e: Exception) {
                if (running.get()) logger.log("HFP HF accept error: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                runCatching { hfpServerSocket?.close() }
                hfpServerSocket = null
            }
        }, "AA-HFP-Accept").apply { isDaemon = true; start() }

        // Establish HFP Audio Gateway SLC so Android Auto on the phone detects a car head unit and initiates RFCOMM 4de17a00.
        pokeThread = Thread({
            var lastLoggedBondedCount = -1
            while (running.get()) {
                if (hfpClientSocket != null || clientSocket != null) {
                    try {
                        Thread.sleep(2_000L)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                val bonded = runCatching { adapter.bondedDevices?.toList().orEmpty() }.getOrDefault(emptyList())
                if (bonded.size != lastLoggedBondedCount) {
                    lastLoggedBondedCount = bonded.size
                    logger.log("BT bonded count=${bonded.size}; probing HFP AG UUID")
                }
                for (dev in bonded) {
                    if (!running.get() || hfpClientSocket != null || clientSocket != null) break
                    var sock: BluetoothSocket? = null
                    try {
                        sock = dev.createRfcommSocketToServiceRecord(HFP_AUDIO_GATEWAY_UUID)
                        sock.connect()
                        logger.log("HFP AG outbound connected ${dev.address} (${dev.name})")
                        handleHfpSlc(sock, onStatus)
                    } catch (e: Exception) {
                        if (running.get()) {
                            logger.log("HFP AG connect failed ${dev.address}: ${e.message}")
                        }
                        runCatching { sock?.close() }
                    }
                }
                try {
                    Thread.sleep(6_000L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "AA-BT-HFP").apply { isDaemon = true; start() }
    }

    @SuppressLint("MissingPermission")
    private fun handleHfpSlc(sock: BluetoothSocket, onStatus: (String) -> Unit) {
        hfpClientSocket = sock
        try {
            val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.US_ASCII))
            val output = sock.outputStream

            fun sendAtAndWaitOk(cmd: String) {
                output.write("$cmd\r".toByteArray(Charsets.US_ASCII))
                output.flush()
                val replies = ArrayList<String>(4)
                for (i in 0 until 20) {
                    val line = reader.readLine()?.trim() ?: break
                    if (line.isEmpty()) continue
                    replies.add(line)
                    if (line == "OK" || line == "ERROR" || line.startsWith("+CME ERROR")) break
                }
                logger.log("HFP TX $cmd -> ${replies.joinToString(" | ")}")
            }

            for (cmd in HFP_SLC_COMMANDS) {
                if (!running.get()) break
                sendAtAndWaitOk(cmd)
            }
            if (running.get()) {
                logger.log("HFP SLC established with ${sock.remoteDevice?.address} — awaiting AA Wireless RFCOMM")
                onStatus("Manos libres HFP conectado — esperando Android Auto inalámbrico...")
            }
            while (running.get()) {
                reader.readLine() ?: break
            }
        } catch (e: Exception) {
            if (running.get()) logger.log("HFP SLC ended: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { sock.close() }
            if (hfpClientSocket === sock) hfpClientSocket = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableDiscoverable(adapter: BluetoothAdapter, durationSec: Int = 300): Boolean {
        val discoverable = BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE
        try {
            val m2 = BluetoothAdapter::class.java.getMethod(
                "setScanMode",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            val res = m2.invoke(adapter, discoverable, durationSec) as? Boolean ?: false
            logger.log("setScanMode(23, $durationSec) -> $res (scanMode=${adapter.scanMode})")
            if (res || adapter.scanMode == discoverable) return true
        } catch (_: NoSuchMethodException) {
            try {
                val m1 = BluetoothAdapter::class.java.getMethod("setScanMode", Int::class.javaPrimitiveType)
                val res = m1.invoke(adapter, discoverable) as? Boolean ?: false
                runCatching {
                    val setTimeout = BluetoothAdapter::class.java.getMethod(
                        "setDiscoverableTimeout",
                        Int::class.javaPrimitiveType,
                    )
                    setTimeout.invoke(adapter, durationSec)
                }
                logger.log("setScanMode(23) -> $res (scanMode=${adapter.scanMode})")
                if (res || adapter.scanMode == discoverable) return true
            } catch (e: Exception) {
                logger.log("setScanMode(23) failed: ${e.javaClass.simpleName}: ${e.cause?.message ?: e.message}")
            }
        } catch (e: Exception) {
            logger.log("setScanMode(23, $durationSec) failed: ${e.javaClass.simpleName}: ${e.cause?.message ?: e.message}")
        }
        return adapter.scanMode == discoverable
    }

    @SuppressLint("MissingPermission")
    private fun handleClient(
        sock: BluetoothSocket,
        ssid: String,
        password: String,
        apIpProvider: () -> String,
        bssid: String,
        tcpPort: Int,
        onStatus: (String) -> Unit,
    ) {
        clientSocket = sock
        try {
            val input = DataInputStream(sock.inputStream)
            val output: OutputStream = sock.outputStream

            val currentApIp = apIpProvider()
            val startPayload = buildWifiStartRequest(currentApIp, tcpPort)
            output.write(encodeFrame(MSG_WIFI_START_REQUEST, startPayload))
            output.flush()
            logger.log("BT TX WifiStartRequest ip=$currentApIp port=$tcpPort")

            while (running.get()) {
                val len = try {
                    input.readUnsignedShort()
                } catch (_: EOFException) {
                    break
                }
                val msgId = input.readUnsignedShort()
                val body = if (len in 1..16_384) ByteArray(len).also { input.readFully(it) } else ByteArray(0)
                logger.log("BT RX msgId=$msgId len=$len")
                when (msgId) {
                    MSG_WIFI_INFO_REQUEST -> {
                        val infoPayload = buildWifiInfoResponse(ssid, password, bssid)
                        output.write(encodeFrame(MSG_WIFI_INFO_RESPONSE, infoPayload))
                        output.flush()
                        logger.log("BT TX WifiInfoResponse ssid=[$ssid] len=${ssid.length} bssid=$bssid")
                        onStatus("Credenciales Wi-Fi enviadas por BT — esperando :$tcpPort...")
                    }
                    MSG_WIFI_START_RESPONSE -> {
                        val hex = body.take(24).joinToString(" ") { "%02x".format(it) }
                        val fields = AaProtobuf.parse(body)
                        val status = fields.firstOrNull { it.number == 1 }?.varint
                            ?: fields.firstOrNull { it.number == 3 }?.varint
                            ?: fields.firstOrNull { it.number == 2 }?.varint
                        logger.log("BT WifiStartResponse status=$status hex=[$hex]")
                    }
                    MSG_WIFI_CONNECT_STATUS -> {
                        val hex = body.take(24).joinToString(" ") { "%02x".format(it) }
                        val fields = AaProtobuf.parse(body)
                        val status = fields.firstOrNull { it.number == 1 }?.varint
                        logger.log("BT WifiConnectStatus status=$status hex=[$hex]")
                    }
                    else -> {
                        val hex = body.take(24).joinToString(" ") { "%02x".format(it) }
                        logger.log("BT RX unknown msgId=$msgId body=[$hex]")
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) logger.log("BT client loop ended: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runCatching { sock.close() }
            if (clientSocket === sock) clientSocket = null
        }
    }

    fun stop(disableBluetooth: Boolean = true) {
        isDiscoverable = false
        if (!running.compareAndSet(true, false)) {
            if (disableBluetooth) {
                Thread { RootCarControl.disableBluetooth() }.start()
            }
            return
        }
        logger.log("Stopping BT RFCOMM trigger (disableBluetooth=$disableBluetooth)")
        runCatching { clientSocket?.close() }
        clientSocket = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { hfpClientSocket?.close() }
        hfpClientSocket = null
        runCatching { hfpServerSocket?.close() }
        hfpServerSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        hfpAcceptThread?.interrupt()
        hfpAcceptThread = null
        pokeThread?.interrupt()
        pokeThread = null
        if (disableBluetooth) {
            Thread { RootCarControl.disableBluetooth() }.start()
        }
    }
}
