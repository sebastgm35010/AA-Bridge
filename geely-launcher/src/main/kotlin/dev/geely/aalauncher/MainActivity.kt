package dev.geely.aalauncher

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL

/**
 * Geely AA — App del Piloto.
 * Pantalla única, ligera, sin permisos sensibles ni servicios invasivos:
 * - Uso diario: 2 botones grandes ("Encender Zona Wi-Fi (2.4 GHz)" + "Iniciar Android Auto").
 * - Día 1 (cuando detecta el QR Geely-AA en :5299/ping): pide solo nombre y clave del Hotspot
 *   (sin pedir SSID); el ZTE auto-descubre la red en 2.4 GHz y la recuerda para siempre.
 */
class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private var nameInput: EditText? = null
    private var passInput: EditText? = null

    @Volatile private var ztePingOk: Boolean = false
    @Volatile private var zteGatewayIp: String? = null
    @Volatile private var vpnActive: Boolean = false
    @Volatile private var showQrGuide: Boolean = false
    @Volatile private var pairingBusy: Boolean = false
    @Volatile private var pairingMessage: String? = null

    @Volatile private var statusServerSocket: ServerSocket? = null
    @Volatile private var statusServerThread: Thread? = null

    private val probePoll = object : Runnable {
        override fun run() {
            probeZteAsync()
            main.postDelayed(this, 3_500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        render()
    }

    override fun onStart() {
        super.onStart()
        startForegroundStatusServer()
        probeZteAsync()
        main.removeCallbacks(probePoll)
        main.postDelayed(probePoll, 3_500L)
    }

    override fun onStop() {
        main.removeCallbacks(probePoll)
        stopForegroundStatusServer()
        super.onStop()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        stopForegroundStatusServer()
        super.onDestroy()
    }

    // =========================================================================
    // DATA / NETWORK HELPERS
    // =========================================================================

    private fun driverName(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DRIVER_NAME, null)?.trim()?.ifBlank { "Conductor" } ?: "Conductor"
    }

    private fun saveDriverName(raw: String?): String {
        val clean = raw?.trim().orEmpty().ifBlank { driverName() }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DRIVER_NAME, clean)
            .apply()
        return clean
    }

    private fun activeWifiNetwork(): Network? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun isVpnActive(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        return cm.allNetworks.any { net ->
            cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun currentWifiGateway(): String? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp: LinkProperties = cm.getLinkProperties(net) ?: continue
            for (route in lp.routes) {
                if (route.isDefaultRoute) {
                    val gw = route.gateway?.hostAddress
                    if (gw != null && GatewayUtils.isValidIpv4(gw)) return gw
                }
            }
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        @Suppress("DEPRECATION")
        val ipInt = wm.dhcpInfo?.gateway ?: 0
        return GatewayUtils.intToIpv4(ipInt)?.takeIf { GatewayUtils.isValidIpv4(it) }
    }

    private fun <T> executeHttpWithFallback(
        wifiNet: Network?,
        url: URL,
        block: (HttpURLConnection) -> T,
    ): T {
        if (wifiNet != null) {
            var conn: HttpURLConnection? = null
            try {
                conn = wifiNet.openConnection(url) as HttpURLConnection
                return block(conn)
            } catch (_: IOException) {
            } catch (_: SecurityException) {
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        val direct = url.openConnection() as HttpURLConnection
        return try {
            block(direct)
        } finally {
            runCatching { direct.disconnect() }
        }
    }

    private fun probeZteAsync() {
        val gw = currentWifiGateway()
        val vpn = isVpnActive()
        if (gw == null) {
            if (ztePingOk || zteGatewayIp != null || vpnActive != vpn) {
                ztePingOk = false
                zteGatewayIp = null
                vpnActive = vpn
                render()
            }
            return
        }
        Thread({
            val wifiNet = activeWifiNetwork()
            val ok = try {
                val url = URL("http://$gw:5299/ping")
                val code = executeHttpWithFallback(wifiNet, url) { conn ->
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 1_400
                    conn.readTimeout = 1_400
                    conn.responseCode
                }
                code in 200..299
            } catch (_: Exception) {
                false
            }
            runOnUiThread {
                val changed = ztePingOk != ok || zteGatewayIp != gw || vpnActive != vpn
                ztePingOk = ok
                zteGatewayIp = gw
                vpnActive = vpn
                if (changed) render()
            }
        }, "Zte-ping").start()
    }

    // =========================================================================
    // LIGHTWEIGHT FOREGROUND STATUS SERVER (:5298/status)
    // =========================================================================

    private fun startForegroundStatusServer() {
        stopForegroundStatusServer()
        statusServerThread = Thread({
            val ss = runCatching {
                ServerSocket(STATUS_PORT, 4, InetAddress.getByName("0.0.0.0")).apply {
                    reuseAddress = true
                }
            }.getOrNull() ?: return@Thread
            statusServerSocket = ss
            while (!ss.isClosed) {
                val sock = try {
                    ss.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    break
                }
                Thread({
                    sock.use { client ->
                        runCatching {
                            client.soTimeout = 1_000
                            client.getInputStream().bufferedReader(Charsets.UTF_8).readLine()
                            val payload = JSONObject()
                                .put("driver", driverName())
                                .put("aaReady", false)
                                .toString()
                            val bytes = payload.toByteArray(Charsets.UTF_8)
                            val hdr = "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${bytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            client.getOutputStream().apply {
                                write(hdr.toByteArray(Charsets.US_ASCII))
                                write(bytes)
                                flush()
                            }
                        }
                    }
                }, "Pilot-status-client").start()
            }
        }, "Pilot-status-server").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun stopForegroundStatusServer() {
        runCatching { statusServerSocket?.close() }
        statusServerSocket = null
        statusServerThread?.interrupt()
        statusServerThread = null
    }

    // =========================================================================
    // SINGLE CLEAN SCREEN RENDERING
    // =========================================================================

    private fun render() {
        val pendingName = nameInput?.text?.toString()
        val pendingPass = passInput?.text?.toString()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(22), dp(26), dp(22), dp(26))
        }

        // Clean header
        root.addView(text("Geely AA", 28f, TEXT, bold = true))
        root.addView(
            text("4G real por tu Zona Wi-Fi • Audio directo al auto", 14f, MUTED),
            marginTop(dp(4)),
        )

        // Day 1 Auto-visible card ONLY when connected to ZTE's QR AP (:5299/ping ok)
        if (ztePingOk) {
            val pairCard = card(highlight = true)
            pairCard.addView(text("🔗 Auto listo para vincular (1 sola vez)", 17f, ACCENT, bold = true))
            pairCard.addView(
                text(
                    "No escribas el nombre de tu red. Solo pon tu clave de Zona Wi-Fi y el auto la encontrará.",
                    13f,
                    TEXT,
                ),
                marginTop(dp(6)),
            )

            nameInput = editBox(pendingName ?: driverName(), "Tu nombre (ej. Sebastian)").also {
                pairCard.addView(it, fullTop(dp(12)))
            }
            val savedPass = pendingPass ?: prefs.getString(KEY_HOTSPOT_PASS, "").orEmpty()
            passInput = editBox(savedPass, "Clave de tu Zona Wi-Fi (mín. 8)").also {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                pairCard.addView(it, fullTop(dp(8)))
            }

            pairCard.addView(
                text("Ver mi clave en Ajustes →", 13f, ACCENT, bold = true).apply {
                    setPadding(0, dp(8), 0, dp(2))
                    setOnClickListener { openHotspotSettings() }
                },
                fullTop(dp(4)),
            )

            pairingMessage?.let { msg ->
                pairCard.addView(text(msg, 13f, AMBER), marginTop(dp(6)))
            }

            pairCard.addView(
                actionBtn(
                    if (pairingBusy) "Enviando al auto..." else "⚡  Vincular y abrir Zona Wi-Fi",
                    BRAND,
                    Color.WHITE,
                    padV = 16,
                ) {
                    if (!pairingBusy) sendHotspotPairingAndOpenSettings()
                },
                fullTop(dp(12)),
            )
            root.addView(pairCard, fullTop(dp(18)))
        }

        // Daily main card (Day 2+): 2 crisp giant buttons
        val dailyCard = card()
        dailyCard.addView(text("Al subir al auto", 17f, TEXT, bold = true))
        dailyCard.addView(
            actionBtn("1. Encender Zona Wi-Fi (2.4 GHz)", BRAND, Color.WHITE, padV = 18) {
                openHotspotSettings()
            },
            fullTop(dp(14)),
        )
        dailyCard.addView(
            actionBtn("2. Iniciar Android Auto", HIGHLIGHT, ACCENT, strokeColor = ACCENT, padV = 18) {
                openAaSettings()
            },
            fullTop(dp(12)),
        )
        dailyCard.addView(
            text("Luego toca tu nombre en la pantalla del Geely.", 13f, MUTED, center = true),
            fullTop(dp(12)),
        )
        root.addView(dailyCard, fullTop(dp(18)))

        // Bottom subtle link for Day 1 QR setup (when ZTE isn't paired on current Wi-Fi)
        if (!ztePingOk) {
            root.addView(
                actionBtn(
                    if (showQrGuide) "▾  Ocultar guía de primera vinculación" else "➕  Vincular auto nuevo (Día 1 por QR)",
                    BG,
                    MUTED,
                    strokeColor = BORDER,
                    padV = 12,
                ) {
                    showQrGuide = !showQrGuide
                    render()
                },
                fullTop(dp(20)),
            )

            if (showQrGuide) {
                val guideCard = card()
                guideCard.addView(
                    text(
                        "1. En el ZTE toca 'Vincular nuevo piloto (QR)'.\n" +
                            "2. Conecta tu Wi-Fi al QR 'Geely-AA' y vuelve aquí.\n" +
                            "Arriba aparecerá automáticamente el formulario de vinculación.",
                        13f,
                        TEXT,
                    ),
                )
                if (vpnActive) {
                    guideCard.addView(
                        text(
                            "⚠ Tienes una VPN activa. Si no aparece el cuadro al conectarte al QR, páusala un segundo.",
                            13f,
                            AMBER,
                        ),
                        marginTop(dp(8)),
                    )
                }
                guideCard.addView(
                    actionBtn("📷  Abrir Wi-Fi (escanear QR Geely-AA)", HIGHLIGHT, ACCENT, strokeColor = ACCENT, padV = 14) {
                        openWifiPicker()
                    },
                    fullTop(dp(12)),
                )
                root.addView(guideCard, fullTop(dp(10)))
            }
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
    }

    // =========================================================================
    // USER ACTIONS
    // =========================================================================

    private fun sendHotspotPairingAndOpenSettings() {
        val driver = saveDriverName(nameInput?.text?.toString())
        val pass = passInput?.text?.toString()?.trim().orEmpty()
        val gw = zteGatewayIp
        if (pass.length < 8) {
            pairingMessage = "Escribe la clave de tu Zona Wi-Fi (mínimo 8 caracteres)."
            render()
            return
        }
        if (!ztePingOk || gw == null || !GatewayUtils.isValidIpv4(gw)) {
            pairingMessage = "Conéctate primero al QR Geely-AA."
            render()
            return
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_HOTSPOT_PASS, pass)
            .apply()
        pairingBusy = true
        pairingMessage = null
        render()

        Thread({
            val wifiNet = activeWifiNetwork()
            val err: String? = try {
                val url = URL("http://$gw:5299/handover")
                val payload = JSONObject()
                    .put("driver", driver)
                    .put("ssid", "")
                    .put("pass", pass)
                    .put("ip", "")
                    .put("port", 5277)
                    .toString()
                val code = executeHttpWithFallback(wifiNet, url) { conn ->
                    conn.requestMethod = "POST"
                    conn.connectTimeout = 4_000
                    conn.readTimeout = 4_000
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                    conn.responseCode
                }
                if (code in 200..299) null else "HTTP $code"
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }

            runOnUiThread {
                pairingBusy = false
                if (err == null) {
                    pairingMessage = "✓ Listo. Enciende tu Zona Wi-Fi en 2.4 GHz ahora."
                    render()
                    Toast.makeText(
                        this,
                        "Enciende tu Zona Wi-Fi en 2.4 GHz. El auto se conectará solo.",
                        Toast.LENGTH_LONG,
                    ).show()
                    openHotspotSettings()
                } else {
                    pairingMessage = if (vpnActive) {
                        "No respondió ($err). Pausa tu VPN un segundo e inténtalo otra vez."
                    } else {
                        "No se pudo enviar ($err). Revisa la conexión al QR Geely-AA."
                    }
                    render()
                }
            }
        }, "Send-hotspot-pairing").start()
    }

    private fun openHotspotSettings() {
        val candidates = listOf(
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.TetherSettings")),
            Intent().setComponent(ComponentName("com.android.settings", "com.android.settings.Settings\$TetherSettingsActivity")),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
    }

    private fun openAaSettings() {
        val candidates = listOfNotNull(
            Intent().setClassName(GEARHEAD_PKG, "$GEARHEAD_PKG.companion.settings.DefaultSettingsActivity"),
            Intent().setClassName(GEARHEAD_PKG, "$GEARHEAD_PKG.companion.DeveloperHeadUnitNetworkActivity"),
            packageManager.getLaunchIntentForPackage(GEARHEAD_PKG),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$GEARHEAD_PKG")),
        )
        for (intent in candidates) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        Toast.makeText(this, "No se encontró Android Auto en este teléfono.", Toast.LENGTH_LONG).show()
    }

    private fun openWifiPicker() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }
        runCatching { startActivity(intent) }
    }

    // =========================================================================
    // UI PRIMITIVES
    // =========================================================================

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun card(highlight: Boolean = false): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = GradientDrawable().apply {
            setColor(if (highlight) HIGHLIGHT else SURFACE)
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), if (highlight) ACCENT else BORDER)
        }
    }

    private fun text(
        value: String,
        sp: Float,
        color: Int,
        bold: Boolean = false,
        center: Boolean = false,
    ): TextView = TextView(this).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        if (center) gravity = Gravity.CENTER_HORIZONTAL
    }

    private fun editBox(initial: String, hintText: String): EditText = EditText(this).apply {
        setText(initial)
        hint = hintText
        setTextColor(TEXT)
        setHintTextColor(MUTED)
        textSize = 15f
        isSingleLine = true
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            setColor(BG)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), BORDER)
        }
    }

    private fun actionBtn(
        label: String,
        bgColor: Int,
        fgColor: Int,
        strokeColor: Int? = null,
        padV: Int = 14,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(fgColor)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(padV), dp(16), dp(padV))
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(14).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }
        setOnClickListener { onClick() }
    }

    private fun marginTop(px: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = px }

    private fun fullTop(px: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = px }

    companion object {
        private const val GEARHEAD_PKG = "com.google.android.projection.gearhead"
        private const val STATUS_PORT = 5298

        private const val PREFS_NAME = "geely_pilot_prefs"
        private const val KEY_DRIVER_NAME = "driver_name"
        private const val KEY_HOTSPOT_PASS = "hotspot_pass"

        private val BG = Color.parseColor("#0B1115")
        private val SURFACE = Color.parseColor("#131D24")
        private val BORDER = Color.parseColor("#24343D")
        private val TEXT = Color.parseColor("#EEF2F5")
        private val MUTED = Color.parseColor("#9AAAB5")
        private val BRAND = Color.parseColor("#0D9488")
        private val HIGHLIGHT = Color.parseColor("#113438")
        private val ACCENT = Color.parseColor("#2DD4BF")
        private val AMBER = Color.parseColor("#F59E0B")
    }
}
