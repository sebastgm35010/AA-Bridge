package dev.caraalink.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import dev.caraalink.aa.AaServiceDiscovery
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.aa.AaVideoDecoder
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.diagnostics.PerfStats
import dev.caraalink.root.RootCarControl
import dev.caraalink.settings.AppSettings
import dev.caraalink.video.CarHubActions
import dev.caraalink.video.CarHubState
import dev.caraalink.video.CarHubViewBuilder
import dev.caraalink.video.CarScreen

/**
 * On-phone simulator for the Geely Azkarra screen: test the Control Hub, profile selector,
 * Wi-Fi STA cutover + SoftAP Geely-AA + scannable QR code, and live AA projection right on the ZTE.
 */
class CarHubPreviewActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private var decoder: AaVideoDecoder? = null
    @Volatile private var probe: AaSessionProbe? = null
    private val probeLock = Any()
    @Volatile private var btServer: dev.caraalink.wireless.AaWirelessBtServer? = null

    @Volatile private var currentScreen = CarScreen.CLOSED
    @Volatile private var inAaVideo = false
    @Volatile private var dongleActive = false
    @Volatile private var dongleReceiving = false
    @Volatile private var hotspotIp: String? = null
    @Volatile private var activeHotspotSsid: String? = null
    @Volatile private var hotspotClients: List<String> = emptyList()
    @Volatile private var btAddress: String? = null
    @Volatile private var btDiscoverable = false
    @Volatile private var handoverServer: dev.caraalink.wireless.HandoverServer? = null
    @Volatile private var handoverOffers: List<dev.caraalink.wireless.PilotHandoverOffer> = emptyList()
    @Volatile private var connectedPilotSsid: String? = null
    @Volatile private var connectedPilotGateway: String? = null
    @Volatile private var connectedPilotName: String? = null
    @Volatile private var connectedPilotAaReady: Boolean = false
    @Volatile private var preDongleSsid: String? = null
    @Volatile private var pendingAutoOffer: dev.caraalink.wireless.PilotHandoverOffer? = null
    @Volatile private var scannedHotspots: List<RootCarControl.ScannedWifi> = emptyList()
    @Volatile private var statusNote: String? = "Simulador local — prueba todo aquí antes de bajar al auto"
    @Volatile private var destroyed = false

    private val hubWifiPoll = object : Runnable {
        override fun run() {
            if (destroyed || dongleActive || inAaVideo || currentScreen == CarScreen.STARTING) return
            Thread({
                val pilot = RootCarControl.detectConnectedPilot(
                    this@CarHubPreviewActivity,
                    AppSettings.knownPilots(this@CarHubPreviewActivity),
                )
                main.post {
                    if (destroyed || dongleActive || inAaVideo || currentScreen == CarScreen.STARTING) return@post
                    val changed = connectedPilotSsid != pilot?.ssid ||
                        connectedPilotGateway != pilot?.gatewayIp ||
                        connectedPilotName != pilot?.driverName ||
                        connectedPilotAaReady != (pilot?.aaReady == true)
                    connectedPilotSsid = pilot?.ssid
                    connectedPilotGateway = pilot?.gatewayIp
                    connectedPilotName = pilot?.driverName
                    connectedPilotAaReady = pilot?.aaReady == true
                    if (changed) renderHub()
                }
            }, "Sim-wifi-poll").start()
            main.postDelayed(this, 6_000L)
        }
    }

    private val pollClients = object : Runnable {
        override fun run() {
            if (destroyed || !dongleActive) return
            Thread({
                val ip = RootCarControl.getHotspotIp() ?: hotspotIp
                val clients = RootCarControl.listHotspotClients(ip)
                main.post {
                    if (destroyed || !dongleActive) return@post
                    hotspotIp = ip
                    hotspotClients = clients
                    if (!inAaVideo) renderHub()
                }
            }, "Sim-clients-poll").start()
            main.postDelayed(this, 3_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        renderHub()
    }

    override fun onResume() {
        super.onResume()
        main.removeCallbacks(hubWifiPoll)
        main.removeCallbacks(pollClients)
        if (dongleActive) {
            main.post(pollClients)
        } else if (!inAaVideo && currentScreen != CarScreen.STARTING) {
            main.post(hubWifiPoll)
        }
    }

    override fun onPause() {
        main.removeCallbacks(hubWifiPoll)
        main.removeCallbacks(pollClients)
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        handoverServer?.stop()
        handoverServer = null
        btServer?.stop(disableBluetooth = true)
        btServer = null
        stopAaSession()
        if (dongleActive) {
            dongleActive = false
            dongleReceiving = false
            Thread { RootCarControl.stopDongleHotspot() }.start()
        }
        super.onDestroy()
    }

    private fun currentState(): CarHubState {
        val is720p = AppSettings.videoDownscale720p(this)
        val res = if (is720p) AaServiceDiscovery.AaResolution.R1280X720 else AaServiceDiscovery.AaResolution.R1920X1080
        return CarHubState(
            dongleActive = dongleActive,
            dongleReceiving = dongleReceiving,
            hotspotSsid = activeHotspotSsid ?: AppSettings.dongleSsid(this),
            hotspotPass = AppSettings.donglePassword(this),
            hotspotIp = hotspotIp,
            hotspotClients = hotspotClients,
            btAddress = btAddress,
            btDiscoverable = btDiscoverable,
            handoverOffers = handoverOffers,
            connectedPilotSsid = connectedPilotSsid,
            connectedPilotGateway = connectedPilotGateway,
            connectedPilotName = connectedPilotName,
            connectedPilotAaReady = connectedPilotAaReady,
            pendingAutoOffer = pendingAutoOffer,
            scannedHotspots = scannedHotspots,
            is720p = is720p,
            dpi = AppSettings.videoDpi(this, res.width, res.height),
            bitrateKbps = AppSettings.videoBitrateKbps(this),
            hudEnabled = AppSettings.debugOverlay(this),
            statusNote = statusNote,
        )
    }

    private fun hubActions() = CarHubActions(
        onOpenLocalAa = { startLocalAa() },
        onRestartLocalAa = { restartLocalAa() },
        onToggleDongle = { toggleDongle() },
        onStartDongleReceive = { startDongleReceive() },
        onStopDongleReceive = { stopDongleReceive() },
        onConnectClient = { ip -> connectToClient(ip) },
        onAcceptHandover = { offer -> acceptHandover(offer) },
        onSelectScannedHotspot = { chosenSsid ->
            val offer = pendingAutoOffer
            if (offer != null) {
                pendingAutoOffer = null
                scannedHotspots = emptyList()
                acceptHandover(offer.copy(ssid = chosenSsid))
            }
        },
        onDismissScannedHotspots = {
            pendingAutoOffer = null
            scannedHotspots = emptyList()
            statusNote = "Selección cancelada"
            renderHub()
        },
        onConnectGateway = { gw -> connectToClient(gw) },
        onSelectQuality = { downscale, dpi ->
            AppSettings.setVideoDownscale720p(this, downscale)
            AppSettings.setVideoDpiAuto(this, false)
            AppSettings.setManualVideoDpi(this, dpi)
            statusNote = if (downscale) "Perfil: 720p Fluido ($dpi dpi)" else "Perfil: 1920×640 Nítido ($dpi dpi)"
            renderHub()
        },
        onAdjustDpi = { delta ->
            val next = (AppSettings.manualVideoDpi(this) + delta).coerceIn(100, 320)
            AppSettings.setVideoDpiAuto(this, false)
            AppSettings.setManualVideoDpi(this, next)
            statusNote = "DPI ajustado a $next"
            renderHub()
        },
        onSelectBitrate = { kbps ->
            AppSettings.setVideoBitrateKbps(this, kbps)
            statusNote = "Bitrate fijado en ${kbps / 1000} Mbps"
            renderHub()
        },
        onToggleHud = {
            val next = !AppSettings.debugOverlay(this)
            AppSettings.setDebugOverlay(this, next)
            statusNote = if (next) "HUD de FPS activado" else "HUD de FPS desactivado"
            renderHub()
        },
        onCancelStarting = {
            btServer?.stop(disableBluetooth = true)
            btServer = null
            btDiscoverable = false
            stopAaSession()
            inAaVideo = false
            dongleReceiving = false
            currentScreen = if (dongleActive) CarScreen.DONGLE else CarScreen.CLOSED
            statusNote = "Cancelado"
            renderHub()
            if (dongleActive) main.postDelayed(pollClients, 1_000L) else main.postDelayed(hubWifiPoll, 1_000L)
        },
    )

    private fun renderHub() {
        inAaVideo = false
        setContentView(CarHubViewBuilder(this).buildScreen(currentScreen, currentState(), hubActions()))
    }

    private fun startLocalAa() {
        main.removeCallbacks(pollClients)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        if (dongleActive) {
            dongleActive = false
            dongleReceiving = false
            hotspotClients = emptyList()
            Thread { RootCarControl.stopDongleHotspot() }.start()
        }
        stopAaSession()
        AppSettings.setAaServerHost(this, "127.0.0.1")
        currentScreen = CarScreen.STARTING
        statusNote = "Verificando servidor AA en ZTE (:5277)..."
        renderHub()
        Thread({
            val ok = RootCarControl.startLocalAaServer()
            main.post {
                if (destroyed || currentScreen != CarScreen.STARTING) return@post
                if (!ok) {
                    currentScreen = CarScreen.WAITING
                    statusNote = "No arrancó :5277 — toca Reiniciar AA"
                    renderHub()
                } else {
                    showAaVideo(AaSessionProbe.Config(host = "127.0.0.1", port = AndroidAutoServer.PORT))
                }
            }
        }, "Sim-local-aa").start()
    }

    private fun restartLocalAa() {
        main.removeCallbacks(pollClients)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        if (dongleActive) {
            dongleActive = false
            dongleReceiving = false
            hotspotClients = emptyList()
            Thread { RootCarControl.stopDongleHotspot() }.start()
        }
        stopAaSession()
        AppSettings.setAaServerHost(this, "127.0.0.1")
        currentScreen = CarScreen.STARTING
        statusNote = "Reiniciando servidor AA en ZTE..."
        renderHub()
        Thread({
            val ok = RootCarControl.restartLocalAaServer()
            main.post {
                if (destroyed || currentScreen != CarScreen.STARTING) return@post
                if (!ok) {
                    currentScreen = CarScreen.NOT_RESPONDING
                    statusNote = "Servidor AA no respondió"
                    renderHub()
                } else {
                    showAaVideo(AaSessionProbe.Config(host = "127.0.0.1", port = AndroidAutoServer.PORT))
                }
            }
        }, "Sim-restart-aa").start()
    }

    private fun toggleDongle() {
        main.removeCallbacks(pollClients)
        main.removeCallbacks(hubWifiPoll)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        stopAaSession()
        if (dongleActive) {
            handoverServer?.stop()
            handoverServer = null
            handoverOffers = emptyList()
            dongleActive = false
            dongleReceiving = false
            hotspotClients = emptyList()
            currentScreen = CarScreen.CLOSED
            statusNote = "Apagando AP y restaurando Wi-Fi..."
            renderHub()
            Thread({
                RootCarControl.stopDongleHotspot()
                main.post {
                    if (destroyed) return@post
                    hotspotIp = null
                    activeHotspotSsid = null
                    statusNote = "AP apagado — Wi-Fi restaurado"
                    if (!inAaVideo) renderHub()
                    main.postDelayed(hubWifiPoll, 1_500L)
                }
            }, "Sim-dongle-stop").start()
            return
        }
        dongleActive = true
        dongleReceiving = false
        hotspotClients = emptyList()
        handoverOffers = emptyList()
        connectedPilotSsid = null
        connectedPilotGateway = null
        connectedPilotName = null
        connectedPilotAaReady = false
        pendingAutoOffer = null
        scannedHotspots = emptyList()
        val ssid = AppSettings.dongleSsid(this)
        val pass = AppSettings.donglePassword(this)
        activeHotspotSsid = ssid
        currentScreen = CarScreen.DONGLE
        statusNote = "Desconectando Wi-Fi y encendiendo AP '$ssid'..."
        renderHub()
        handoverServer?.stop()
        handoverServer = dev.caraalink.wireless.HandoverServer { offers ->
            main.post {
                if (destroyed || !dongleActive) return@post
                handoverOffers = offers
                if (offers.isNotEmpty()) {
                    val first = offers.first()
                    statusNote = if (first.ssid.isBlank()) {
                        "Piloto listo: ${first.driver} (auto-detectar Hotspot)"
                    } else {
                        "Piloto listo: ${first.driver} (${first.ssid})"
                    }
                }
                if (!inAaVideo) renderHub()
            }
        }.also { it.start() }
        Thread({
            val currentSsid = RootCarControl.getConnectedWifiGateway()?.first
            val known = AppSettings.knownPilots(this)
            preDongleSsid = if (currentSsid != null && known.keys.none { it.equals(currentSsid, ignoreCase = true) }) {
                currentSsid
            } else {
                null
            }
            val ip = RootCarControl.startDongleHotspot(ssid, pass)
            val realSsid = RootCarControl.getActualHotspotSsid() ?: ssid
            main.post {
                if (destroyed || !dongleActive) return@post
                hotspotIp = ip
                activeHotspotSsid = realSsid
                statusNote = "AP '$realSsid' activo — escanea QR o recibe enlace 4G en :5299"
                if (!inAaVideo) renderHub()
                main.postDelayed(pollClients, 1_500L)
            }
        }, "Sim-dongle-start").start()
    }

    private fun acceptHandover(offer: dev.caraalink.wireless.PilotHandoverOffer) {
        main.removeCallbacks(pollClients)
        main.removeCallbacks(hubWifiPoll)
        handoverServer?.stop()
        handoverServer = null
        handoverOffers = emptyList()
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        stopAaSession()
        dongleActive = false
        dongleReceiving = false
        hotspotIp = null
        activeHotspotSsid = null
        hotspotClients = emptyList()
        pendingAutoOffer = null
        scannedHotspots = emptyList()
        currentScreen = CarScreen.STARTING
        statusNote = if (offer.ssid.isBlank()) {
            "Apagando Geely-AA y buscando Zona Wi-Fi de ${offer.driver}..."
        } else {
            "Apagando AP Geely-AA y guardando/conectando a ${offer.driver} (${offer.ssid})..."
        }
        renderHub()
        Thread({
            val matchedSsid: String
            val zteIp: String?
            val gwIp: String?
            if (offer.ssid.isBlank()) {
                val excluded = setOfNotNull(preDongleSsid)
                val (found, scanned) = RootCarControl.autoDiscoverAndConnectPilotHotspot(
                    driverName = offer.driver,
                    password = offer.password,
                    excludedSsids = excluded,
                    onProgress = { msg ->
                        main.post {
                            if (!destroyed && currentScreen == CarScreen.STARTING) {
                                statusNote = msg
                                renderHub()
                            }
                        }
                    },
                )
                if (destroyed || currentScreen != CarScreen.STARTING) return@Thread
                if (found == null) {
                    main.post {
                        if (destroyed) return@post
                        pendingAutoOffer = offer
                        scannedHotspots = scanned
                        currentScreen = CarScreen.CLOSED
                        statusNote = if (scanned.isEmpty()) {
                            "No se detectaron redes 2.4 GHz. Enciende tu Zona Wi-Fi en 2.4 GHz."
                        } else {
                            "No se auto-detectó — toca tu Zona Wi-Fi abajo"
                        }
                        renderHub()
                        main.postDelayed(hubWifiPoll, 1_500L)
                    }
                    return@Thread
                }
                matchedSsid = found.first
                zteIp = found.second.ifBlank { null }
                gwIp = found.third
            } else {
                matchedSsid = offer.ssid
                val res = RootCarControl.connectToHotspotAndVerify(offer.ssid, offer.password)
                zteIp = res.first
                gwIp = res.second
            }
            if (destroyed || currentScreen != CarScreen.STARTING) return@Thread
            if (zteIp == null && gwIp == null) {
                main.post {
                    if (destroyed) return@post
                    currentScreen = CarScreen.CLOSED
                    statusNote = "No se pudo conectar a $matchedSsid — verifica clave y banda 2.4 GHz"
                    renderHub()
                    main.postDelayed(hubWifiPoll, 1_500L)
                }
                return@Thread
            }
            AppSettings.saveKnownPilot(this, matchedSsid, offer.driver)
            val targetIp = offer.ip.ifBlank { gwIp ?: "192.168.43.1" }
            AppSettings.setAaServerHost(this, targetIp)
            main.post {
                if (destroyed || currentScreen != CarScreen.STARTING) return@post
                connectedPilotSsid = matchedSsid
                connectedPilotGateway = targetIp
                connectedPilotName = offer.driver
                connectedPilotAaReady = false
                statusNote = "Conectado a ${offer.driver} ($matchedSsid • $targetIp) — abriendo AA..."
                renderHub()
            }
            synchronized(probeLock) {
                probe?.stopAndWait()
                probe = null
                if (destroyed || currentScreen != CarScreen.STARTING) return@Thread
                val p = AaSessionProbe(
                    this,
                    AaSessionProbe.Config(
                        host = targetIp,
                        port = offer.port,
                        maxAttempts = 6,
                        retryDelayMs = 2_000L,
                    ),
                )
                p.onFailureNote = { msg ->
                    main.post {
                        if (!destroyed && !inAaVideo) {
                            statusNote = msg
                            renderHub()
                        }
                    }
                }
                p.onEstablished = {
                    main.post {
                        if (!destroyed) showAaVideo(existingProbe = p)
                    }
                }
                p.onGaveUp = {
                    main.post {
                        if (destroyed || inAaVideo) return@post
                        currentScreen = CarScreen.CLOSED
                        statusNote = "Conectado a ${offer.driver} ($targetIp), pero :${offer.port} no respondió — inicia servidor AA en ese móvil y toca Proyectar"
                        renderHub()
                        main.postDelayed(hubWifiPoll, 1_500L)
                    }
                }
                probe = p
                p.start()
            }
        }, "Sim-handover-join").start()
    }

    private fun startDongleReceive() {
        if (!dongleActive) return
        val ssid = AppSettings.dongleSsid(this)
        dongleReceiving = true
        btDiscoverable = false
        statusNote = "Abriendo puerto :5288 (Wi-Fi puro, sin BT)..."
        renderHub()
        Thread({
            synchronized(probeLock) {
                if (destroyed || !dongleActive || !dongleReceiving) return@Thread
                probe?.stopAndWait()
                probe = null
                btServer?.stop(disableBluetooth = true)
                btServer = null

                var freshIp = RootCarControl.getHotspotIp()
                if (freshIp == null) {
                    val deadline = System.currentTimeMillis() + 4_000L
                    while (freshIp == null && System.currentTimeMillis() < deadline && !destroyed && dongleActive && dongleReceiving) {
                        Thread.sleep(300L)
                        freshIp = RootCarControl.getHotspotIp()
                    }
                }
                if (destroyed || !dongleActive || !dongleReceiving) return@Thread
                val resolvedIp = freshIp ?: hotspotIp ?: "192.168.43.1"
                val realSsid = RootCarControl.getActualHotspotSsid() ?: activeHotspotSsid ?: ssid

                val p = AaSessionProbe(
                    this,
                    AaSessionProbe.Config(listenPort = 5288, maxAttempts = 200, retryDelayMs = 1_500L),
                )
                p.onFailureNote = { msg ->
                    main.post {
                        if (!destroyed && dongleActive && !inAaVideo) {
                            statusNote = msg
                            renderHub()
                        }
                    }
                }
                p.onEstablished = {
                    main.post {
                        if (!destroyed && dongleActive) {
                            showAaVideo(existingProbe = p)
                        }
                    }
                }
                probe = p
                p.start()

                main.post {
                    if (!destroyed && dongleActive) {
                        hotspotIp = resolvedIp
                        activeHotspotSsid = realSsid
                        statusNote = "Esperando app Geely AA en $resolvedIp:5288 (o elige un móvil abajo)"
                        if (!inAaVideo) renderHub()
                    }
                }
            }
        }, "Sim-dongle-receive").start()
    }

    private fun stopDongleReceive() {
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dongleReceiving = false
        statusNote = "Escucha detenida — AP activo"
        renderHub()
        Thread {
            synchronized(probeLock) {
                probe?.stopAndWait()
                probe = null
            }
        }.start()
    }

    private fun connectToClient(ip: String) {
        main.removeCallbacks(pollClients)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dongleReceiving = false
        currentScreen = CarScreen.STARTING
        statusNote = "Conectando a $ip:5277..."
        renderHub()
        Thread({
            synchronized(probeLock) {
                probe?.stopAndWait()
                probe = null
                if (destroyed) return@Thread
                val p = AaSessionProbe(
                    this,
                    AaSessionProbe.Config(
                        host = ip,
                        port = AndroidAutoServer.PORT,
                        maxAttempts = 6,
                        retryDelayMs = 1_500L,
                    ),
                )
                p.onFailureNote = { msg ->
                    main.post {
                        if (!destroyed && !inAaVideo) {
                            statusNote = msg
                            renderHub()
                        }
                    }
                }
                p.onEstablished = {
                    main.post {
                        if (!destroyed) showAaVideo(existingProbe = p)
                    }
                }
                p.onGaveUp = {
                    main.post {
                        if (destroyed || inAaVideo) return@post
                        if (dongleActive) {
                            statusNote = "No respondió $ip:5277 — toca '2. Iniciar Android Auto' en tu móvil"
                            currentScreen = CarScreen.DONGLE
                            renderHub()
                            main.postDelayed(pollClients, 1_500L)
                        } else {
                            statusNote = "No respondió $ip:5277 — toca '2. Iniciar Android Auto' en tu móvil y pulsa Proyectar"
                            currentScreen = CarScreen.CLOSED
                            renderHub()
                            main.postDelayed(hubWifiPoll, 1_500L)
                        }
                    }
                }
                probe = p
                p.start()
            }
        }, "Sim-client-dial").start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showAaVideo(
        probeConfig: AaSessionProbe.Config? = null,
        existingProbe: AaSessionProbe? = null,
    ) {
        inAaVideo = true
        val config = AaServiceDiscovery.configFromSettings(this, preview = false)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        root.clipChildren = true
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val targetW = config.resolution.width.toFloat()
            val targetH = config.resolution.height.toFloat()
            val availW = v.width
            val availH = v.height
            if (availW <= 0 || availH <= 0) return@addOnLayoutChangeListener
            val scale = minOf(availW / targetW, availH / targetH)
            val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
            val newW = (targetW * scale).toInt()
            val newH = (targetH * scale).toInt()
            if (lp.width != newW || lp.height != newH) {
                lp.width = newW
                lp.height = newH
                surfaceView.layoutParams = lp
            }
        }

        var lastMoveAt = 0L
        surfaceView.setOnTouchListener { view, event ->
            val action = when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> 0
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> 1
                MotionEvent.ACTION_MOVE -> {
                    val now = System.currentTimeMillis()
                    if (now - lastMoveAt < 30) return@setOnTouchListener true
                    lastMoveAt = now
                    2
                }
                else -> return@setOnTouchListener false
            }
            val cw = (config.resolution.width - config.widthMargin).coerceAtLeast(1)
            val ch = (config.resolution.height - config.heightMargin).coerceAtLeast(1)
            val pointers = (0 until event.pointerCount).map { i ->
                val x = (event.getX(i) / view.width * cw).toInt().coerceIn(0, cw - 1)
                val y = (event.getY(i) / view.height * ch).toInt().coerceIn(0, ch - 1)
                Triple(x, y, event.getPointerId(i))
            }
            probe?.sendTouch(pointers, event.actionIndex, action)
            true
        }

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val dec = AaVideoDecoder(config.resolution.width, config.resolution.height)
                dec.start(holder.surface)
                decoder = dec
                val target = existingProbe ?: AaSessionProbe(this@CarHubPreviewActivity, probeConfig!!)
                target.attachVideoSink { ts, nal -> decoder?.feed(ts, nal) }
                probe = target
                if (existingProbe == null && AaSessionProbe.active !== target) target.start()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                decoder?.stop()
                decoder = null
            }
        })

        // Floating back-to-hub button
        val hubBtn = TextView(this).apply {
            text = "◀ Hub Geely"
            textSize = 13f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            val padH = dp(14)
            val padV = dp(8)
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 13, 148, 136))
                cornerRadius = dp(18).toFloat()
            }
            setOnClickListener {
                stopAaSession()
                dongleReceiving = false
                currentScreen = if (dongleActive) CarScreen.DONGLE else CarScreen.CLOSED
                statusNote = if (dongleActive) "AP activo" else "De vuelta en el Hub"
                renderHub()
                if (dongleActive) main.postDelayed(pollClients, 1_000L) else main.postDelayed(hubWifiPoll, 1_000L)
            }
        }
        root.addView(
            hubBtn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(12)
                marginEnd = dp(16)
            },
        )
        PerfStats.attachHud(this, root)
        setContentView(root)
    }

    private fun stopAaSession() {
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        probe?.stop()
        probe?.videoSink = null
        probe = null
        decoder?.stop()
        decoder = null
    }

    override fun onBackPressed() {
        if (inAaVideo) {
            stopAaSession()
            dongleReceiving = false
            currentScreen = if (dongleActive) CarScreen.DONGLE else CarScreen.CLOSED
            statusNote = null
            renderHub()
            if (dongleActive) main.postDelayed(pollClients, 1_000L) else main.postDelayed(hubWifiPoll, 1_000L)
        } else if (dongleActive) {
            toggleDongle()
        } else {
            super.onBackPressed()
        }
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics,
    ).toInt()
}
