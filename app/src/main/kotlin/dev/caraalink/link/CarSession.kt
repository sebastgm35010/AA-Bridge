package dev.caraalink.link

import android.content.Context

import android.hardware.usb.UsbAccessory
import android.util.Log
import dev.caraalink.aa.AndroidAutoServer
import dev.caraalink.connection.ConnectionPhase
import dev.caraalink.connection.ConnectionStateHolder

import dev.caraalink.diagnostics.DiagnosticLogger
import dev.caraalink.usb.UsbAccessoryConnection
import dev.caraalink.video.CarDisplay
import dev.caraalink.video.CarScreen
import dev.caraalink.video.CarVideoEncoder
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * One connection to the head unit: ADB transport, PXC control, mirror
 * control/data, H.264 encoder and what's on the car screen.
 */
class CarSession(
    private val context: Context,
    private val accessory: UsbAccessory?,
    /** Wireless sessions hand the running Android Auto session to the next car link instead of closing it. */
    private val keepAndroidAuto: Boolean = false,
    /** Once a month, a fresh connection shows the support page before Android Auto. */
    private val showSupportPage: Boolean = false,
    private val onEnded: (String) -> Unit,
) : MirrorHost {

    private val logger = DiagnosticLogger(context, "car-session")
    private var transport: CarTransport? = null
    private var config: CaptureConfig? = null
    private var lastBitRate: Int = -1
    private var encoder: CarVideoEncoder? = null
    private var pxc: PxcChannel? = null
    private val features = CarFeatures(context)
    private val display = CarDisplay(context, onOpenAa = { openAndroidAuto() })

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
    @Volatile private var scannedHotspots: List<dev.caraalink.root.RootCarControl.ScannedWifi> = emptyList()
    @Volatile private var statusNote: String? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val probeLock = Any()
    @Volatile private var btServer: dev.caraalink.wireless.AaWirelessBtServer? = null

    private val hubWifiPollRunnable = object : Runnable {
        override fun run() {
            if (released || dongleActive || display.mode != CarDisplay.Mode.STATUS || display.screen == CarScreen.STARTING) return
            Thread({
                val pilot = dev.caraalink.root.RootCarControl.detectConnectedPilot(
                    context,
                    dev.caraalink.settings.AppSettings.knownPilots(context),
                )
                main.post {
                    if (released || dongleActive || display.mode != CarDisplay.Mode.STATUS || display.screen == CarScreen.STARTING) return@post
                    val changed = connectedPilotSsid != pilot?.ssid ||
                        connectedPilotGateway != pilot?.gatewayIp ||
                        connectedPilotName != pilot?.driverName ||
                        connectedPilotAaReady != (pilot?.aaReady == true)
                    connectedPilotSsid = pilot?.ssid
                    connectedPilotGateway = pilot?.gatewayIp
                    connectedPilotName = pilot?.driverName
                    connectedPilotAaReady = pilot?.aaReady == true
                    if (changed) refreshHub()
                }
            }, "Hub-wifi-poll").start()
            main.postDelayed(this, 6_000L)
        }
    }

    init {
        val known = dev.caraalink.settings.AppSettings.knownPilots(context)
        val initialPilot = runCatching {
            val status = dev.caraalink.root.RootCarControl.getConnectedWifiGateway(context)
            val ssid = status?.first
            val gw = status?.second
            val knownName = if (ssid != null) {
                known.entries.firstOrNull { it.key.equals(ssid, ignoreCase = true) }?.value
            } else {
                null
            }
            if (ssid != null && gw != null && !knownName.isNullOrBlank()) {
                dev.caraalink.root.RootCarControl.ConnectedPilotInfo(ssid, gw, knownName, aaReady = false)
            } else {
                null
            }
        }.getOrNull()
        connectedPilotSsid = initialPilot?.ssid
        connectedPilotGateway = initialPilot?.gatewayIp
        connectedPilotName = initialPilot?.driverName
        connectedPilotAaReady = false

        display.setHubActions(
            dev.caraalink.video.CarHubActions(
                onOpenLocalAa = { handleOpenLocalAa() },
                onRestartLocalAa = { handleRestartLocalAa() },
                onToggleDongle = { handleToggleDongle() },
                onStartDongleReceive = { handleStartDongleReceive() },
                onStopDongleReceive = { handleStopDongleReceive() },
                onConnectClient = { ip -> handleConnectClient(ip) },
                onAcceptHandover = { offer -> handleAcceptHandover(offer) },
                onSelectScannedHotspot = { chosenSsid -> handleSelectScannedHotspot(chosenSsid) },
                onDismissScannedHotspots = { handleDismissScannedHotspots() },
                onConnectGateway = { gw -> handleConnectClient(gw) },
                onSelectQuality = { downscale, dpi -> handleSelectQuality(downscale, dpi) },
                onAdjustDpi = { delta -> handleAdjustDpi(delta) },
                onSelectBitrate = { kbps -> handleSelectBitrate(kbps) },
                onToggleHud = { handleToggleHud() },
                onCancelStarting = { handleCancelStarting() },
            ),
        )
        display.updateHubState(currentHubState())
        main.postDelayed(hubWifiPollRunnable, 6_000L)
    }

    private fun currentHubState(): dev.caraalink.video.CarHubState {
        val is720p = dev.caraalink.settings.AppSettings.videoDownscale720p(context)
        val res = if (is720p) {
            dev.caraalink.aa.AaServiceDiscovery.AaResolution.R1280X720
        } else {
            dev.caraalink.aa.AaServiceDiscovery.AaResolution.R1920X1080
        }
        return dev.caraalink.video.CarHubState(
            dongleActive = dongleActive,
            dongleReceiving = dongleReceiving,
            hotspotSsid = activeHotspotSsid ?: dev.caraalink.settings.AppSettings.dongleSsid(context),
            hotspotPass = dev.caraalink.settings.AppSettings.donglePassword(context),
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
            dpi = dev.caraalink.settings.AppSettings.videoDpi(context, res.width, res.height),
            bitrateKbps = dev.caraalink.settings.AppSettings.videoBitrateKbps(context),
            hudEnabled = dev.caraalink.settings.AppSettings.debugOverlay(context),
            statusNote = statusNote,
        )
    }

    private fun refreshHub() {
        display.updateHubState(currentHubState())
    }

    private val donglePollRunnable = object : Runnable {
        override fun run() {
            if (released || !dongleActive) return
            Thread({
                val ip = dev.caraalink.root.RootCarControl.getHotspotIp() ?: hotspotIp
                val clients = dev.caraalink.root.RootCarControl.listHotspotClients(ip)
                main.post {
                    if (released || !dongleActive) return@post
                    hotspotIp = ip
                    hotspotClients = clients
                    refreshHub()
                }
            }, "Dongle-clients-poll").start()
            main.postDelayed(this, 3_000L)
        }
    }

    private fun handleOpenLocalAa() {
        if (released) return
        aaWatchdog.removeCallbacksAndMessages(null)
        main.removeCallbacks(donglePollRunnable)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        if (dongleActive) {
            dongleActive = false
            dongleReceiving = false
            hotspotClients = emptyList()
            Thread { dev.caraalink.root.RootCarControl.stopDongleHotspot() }.start()
        }
        dev.caraalink.aa.AaSessionProbe.active?.stop()
        dev.caraalink.settings.AppSettings.setAaServerHost(context, "127.0.0.1")
        statusNote = "Abriendo Android Auto en el ZTE..."
        openAndroidAuto()
    }

    private fun handleRestartLocalAa() {
        if (released) return
        aaWatchdog.removeCallbacksAndMessages(null)
        main.removeCallbacks(donglePollRunnable)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        if (dongleActive) {
            dongleActive = false
            dongleReceiving = false
            hotspotClients = emptyList()
            Thread { dev.caraalink.root.RootCarControl.stopDongleHotspot() }.start()
        }
        dev.caraalink.aa.AaSessionProbe.active?.stop()
        dev.caraalink.settings.AppSettings.setAaServerHost(context, "127.0.0.1")
        statusNote = "Reiniciando servidor AA en ZTE..."
        display.showStatus(CarScreen.STARTING, currentHubState())
        Thread({
            val ok = dev.caraalink.root.RootCarControl.restartLocalAaServer()
            main.post {
                if (released) return@post
                statusNote = if (ok) "Servidor AA listo" else "Servidor AA no respondió — toca AA o Modo Dongle"
                if (ok) openAndroidAuto() else display.showStatus(CarScreen.NOT_RESPONDING, currentHubState())
            }
        }, "AA-root-restart").start()
    }

    private fun handleToggleDongle() {
        if (released) return
        aaWatchdog.removeCallbacksAndMessages(null)
        main.removeCallbacks(donglePollRunnable)
        main.removeCallbacks(hubWifiPollRunnable)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dev.caraalink.aa.AaSessionProbe.active?.stop()
        if (dongleActive) {
            handoverServer?.stop()
            handoverServer = null
            handoverOffers = emptyList()
            dongleActive = false
            dongleReceiving = false
            hotspotClients = emptyList()
            statusNote = "Apagando AP y restaurando Wi-Fi..."
            display.showStatus(CarScreen.CLOSED, currentHubState())
            Thread({
                dev.caraalink.root.RootCarControl.stopDongleHotspot()
                main.post {
                    if (released) return@post
                    hotspotIp = null
                    activeHotspotSsid = null
                    statusNote = "Modo Dongle apagado (Wi-Fi normal restaurado)"
                    refreshHub()
                    main.postDelayed(hubWifiPollRunnable, 1_500L)
                }
            }, "Dongle-stop").start()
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
        val ssid = dev.caraalink.settings.AppSettings.dongleSsid(context)
        val pass = dev.caraalink.settings.AppSettings.donglePassword(context)
        activeHotspotSsid = ssid
        statusNote = "Desconectando Wi-Fi y encendiendo AP '$ssid'..."
        display.showStatus(CarScreen.DONGLE, currentHubState())
        handoverServer?.stop()
        handoverServer = dev.caraalink.wireless.HandoverServer { offers ->
            main.post {
                if (released || !dongleActive) return@post
                handoverOffers = offers
                if (offers.isNotEmpty()) {
                    val first = offers.first()
                    statusNote = if (first.ssid.isBlank()) {
                        "Piloto listo: ${first.driver} (auto-detectar Hotspot)"
                    } else {
                        "Piloto listo: ${first.driver} (${first.ssid})"
                    }
                }
                if (display.mode == CarDisplay.Mode.STATUS) refreshHub()
            }
        }.also { it.start() }
        Thread({
            val currentSsid = dev.caraalink.root.RootCarControl.getConnectedWifiGateway()?.first
            val known = dev.caraalink.settings.AppSettings.knownPilots(context)
            preDongleSsid = if (currentSsid != null && known.keys.none { it.equals(currentSsid, ignoreCase = true) }) {
                currentSsid
            } else {
                null
            }
            val ip = dev.caraalink.root.RootCarControl.startDongleHotspot(ssid, pass)
            val realSsid = dev.caraalink.root.RootCarControl.getActualHotspotSsid() ?: ssid
            main.post {
                if (released || !dongleActive) return@post
                hotspotIp = ip
                activeHotspotSsid = realSsid
                statusNote = "AP '$realSsid' activo — escanea QR o recibe enlace 4G en :5299"
                display.showStatus(CarScreen.DONGLE, currentHubState())
                main.postDelayed(donglePollRunnable, 1_500L)
            }
        }, "Dongle-start").start()
    }

    private fun handleSelectScannedHotspot(chosenSsid: String) {
        if (released) return
        val offer = pendingAutoOffer ?: return
        pendingAutoOffer = null
        scannedHotspots = emptyList()
        handleAcceptHandover(offer.copy(ssid = chosenSsid))
    }

    private fun handleDismissScannedHotspots() {
        if (released) return
        pendingAutoOffer = null
        scannedHotspots = emptyList()
        statusNote = "Selección cancelada"
        refreshHub()
    }

    private fun handleAcceptHandover(offer: dev.caraalink.wireless.PilotHandoverOffer) {
        if (released) return
        aaWatchdog.removeCallbacksAndMessages(null)
        main.removeCallbacks(donglePollRunnable)
        main.removeCallbacks(hubWifiPollRunnable)
        handoverServer?.stop()
        handoverServer = null
        handoverOffers = emptyList()
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dongleActive = false
        dongleReceiving = false
        hotspotIp = null
        activeHotspotSsid = null
        hotspotClients = emptyList()
        pendingAutoOffer = null
        scannedHotspots = emptyList()
        statusNote = if (offer.ssid.isBlank()) {
            "Apagando Geely-AA y buscando Zona Wi-Fi de ${offer.driver}..."
        } else {
            "Apagando AP Geely-AA y guardando/conectando a ${offer.driver} (${offer.ssid})..."
        }
        display.showStatus(CarScreen.STARTING, currentHubState())
        Thread({
            val matchedSsid: String
            val zteIp: String?
            val gwIp: String?
            if (offer.ssid.isBlank()) {
                val excluded = setOfNotNull(preDongleSsid)
                val (found, scanned) = dev.caraalink.root.RootCarControl.autoDiscoverAndConnectPilotHotspot(
                    driverName = offer.driver,
                    password = offer.password,
                    excludedSsids = excluded,
                    onProgress = { msg ->
                        main.post {
                            if (!released && display.screen == CarScreen.STARTING) {
                                statusNote = msg
                                refreshHub()
                            }
                        }
                    },
                )
                if (released || display.screen != CarScreen.STARTING) return@Thread
                if (found == null) {
                    main.post {
                        if (released) return@post
                        pendingAutoOffer = offer
                        scannedHotspots = scanned
                        statusNote = if (scanned.isEmpty()) {
                            "No se detectaron redes 2.4 GHz. Enciende tu Zona Wi-Fi en 2.4 GHz."
                        } else {
                            "No se auto-detectó — toca tu Zona Wi-Fi abajo"
                        }
                        display.showStatus(CarScreen.CLOSED, currentHubState())
                        main.postDelayed(hubWifiPollRunnable, 1_500L)
                    }
                    return@Thread
                }
                matchedSsid = found.first
                zteIp = found.second.ifBlank { null }
                gwIp = found.third
            } else {
                matchedSsid = offer.ssid
                val res = dev.caraalink.root.RootCarControl.connectToHotspotAndVerify(offer.ssid, offer.password)
                zteIp = res.first
                gwIp = res.second
            }
            if (released || display.screen != CarScreen.STARTING) return@Thread
            if (zteIp == null && gwIp == null) {
                main.post {
                    if (released) return@post
                    statusNote = "No se pudo conectar a $matchedSsid — verifica clave y banda 2.4 GHz"
                    display.showStatus(CarScreen.CLOSED, currentHubState())
                    main.postDelayed(hubWifiPollRunnable, 1_500L)
                }
                return@Thread
            }
            dev.caraalink.settings.AppSettings.saveKnownPilot(context, matchedSsid, offer.driver)
            val targetIp = offer.ip.ifBlank { gwIp ?: "192.168.43.1" }
            dev.caraalink.settings.AppSettings.setAaServerHost(context, targetIp)
            main.post {
                if (released || display.screen != CarScreen.STARTING) return@post
                connectedPilotSsid = matchedSsid
                connectedPilotGateway = targetIp
                connectedPilotName = offer.driver
                connectedPilotAaReady = false
                statusNote = "Conectado a ${offer.driver} ($matchedSsid • $targetIp) — abriendo AA..."
                refreshHub()
            }
            synchronized(probeLock) {
                dev.caraalink.aa.AaSessionProbe.active?.stopAndWait()
                if (released || display.screen != CarScreen.STARTING) return@Thread
                val probe = dev.caraalink.aa.AaSessionProbe(
                    context,
                    dev.caraalink.aa.AaSessionProbe.Config(
                        host = targetIp,
                        port = offer.port,
                        maxAttempts = 6,
                        retryDelayMs = 2_000L,
                    ),
                )
                probe.onFailureNote = { msg ->
                    main.post {
                        if (!released && display.mode == CarDisplay.Mode.STATUS) {
                            statusNote = msg
                            refreshHub()
                        }
                    }
                }
                probe.onEstablished = {
                    AndroidAutoServer.cancelNeedsTap(context)
                    main.post { if (!released) showAaSurface() }
                }
                probe.onGaveUp = {
                    main.post {
                        if (released) return@post
                        statusNote = "Conectado a ${offer.driver} ($targetIp), pero :${offer.port} no respondió — inicia servidor AA en ese móvil y toca Proyectar"
                        display.showStatus(CarScreen.CLOSED, currentHubState())
                        main.postDelayed(hubWifiPollRunnable, 1_500L)
                    }
                }
                probe.start()
            }
        }, "Dongle-handover-join").start()
    }

    private fun handleStartDongleReceive() {
        if (released || !dongleActive) return
        val ssid = dev.caraalink.settings.AppSettings.dongleSsid(context)
        dongleReceiving = true
        btDiscoverable = false
        statusNote = "Abriendo puerto :5288 (Wi-Fi puro, sin BT)..."
        display.showStatus(CarScreen.DONGLE, currentHubState())
        startDongleListener(ssid)
    }

    private fun handleStopDongleReceive() {
        if (released) return
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dongleReceiving = false
        statusNote = "Escucha detenida — AP activo"
        refreshHub()
        Thread {
            synchronized(probeLock) { dev.caraalink.aa.AaSessionProbe.active?.stopAndWait() }
        }.start()
    }

    private fun handleCancelStarting() {
        if (released) return
        aaWatchdog.removeCallbacksAndMessages(null)
        pollThread?.interrupt()
        pollThread = null
        openingAa = false
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dongleReceiving = false
        statusNote = "Cancelado"
        Thread {
            synchronized(probeLock) { dev.caraalink.aa.AaSessionProbe.active?.stopAndWait() }
        }.start()
        if (dongleActive) {
            display.showStatus(CarScreen.DONGLE, currentHubState())
            main.postDelayed(donglePollRunnable, 1_000L)
        } else {
            display.showStatus(CarScreen.CLOSED, currentHubState())
            main.postDelayed(hubWifiPollRunnable, 1_000L)
        }
    }

    private fun startDongleListener(ssid: String) {
        if (released || !dongleActive) return
        Thread({
            synchronized(probeLock) {
                if (released || !dongleActive || !dongleReceiving) return@Thread
                dev.caraalink.aa.AaSessionProbe.active?.stopAndWait()
                btServer?.stop(disableBluetooth = true)
                btServer = null

                var freshIp = dev.caraalink.root.RootCarControl.getHotspotIp()
                if (freshIp == null) {
                    val deadline = System.currentTimeMillis() + 4_000L
                    while (freshIp == null && System.currentTimeMillis() < deadline && !released && dongleActive && dongleReceiving) {
                        Thread.sleep(300L)
                        freshIp = dev.caraalink.root.RootCarControl.getHotspotIp()
                    }
                }
                if (released || !dongleActive || !dongleReceiving) return@Thread
                val resolvedIp = freshIp ?: hotspotIp ?: "192.168.43.1"
                val realSsid = dev.caraalink.root.RootCarControl.getActualHotspotSsid() ?: activeHotspotSsid ?: ssid

                val probe = dev.caraalink.aa.AaSessionProbe(
                    context,
                    dev.caraalink.aa.AaSessionProbe.Config(
                        listenPort = 5288,
                        maxAttempts = 200,
                        retryDelayMs = 1_500L,
                    ),
                )
                probe.onFailureNote = { msg ->
                    main.post {
                        if (!released && dongleActive && display.mode == CarDisplay.Mode.STATUS) {
                            statusNote = msg
                            refreshHub()
                        }
                    }
                }
                probe.onEstablished = {
                    AndroidAutoServer.cancelNeedsTap(context)
                    main.post { if (!released && dongleActive) showAaSurface() }
                }
                probe.start()

                main.post {
                    if (!released && dongleActive) {
                        hotspotIp = resolvedIp
                        activeHotspotSsid = realSsid
                        statusNote = "Esperando app Geely AA en $resolvedIp:5288 (o elige un móvil abajo)"
                        if (display.mode == CarDisplay.Mode.STATUS) refreshHub()
                    }
                }
            }
        }, "Dongle-listen-start").start()
    }

    private fun handleConnectClient(clientIp: String) {
        if (released) return
        aaWatchdog.removeCallbacksAndMessages(null)
        main.removeCallbacks(donglePollRunnable)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dongleReceiving = false
        dev.caraalink.settings.AppSettings.setAaServerHost(context, clientIp)
        statusNote = "Conectando a $clientIp:5277..."
        display.showStatus(CarScreen.STARTING, currentHubState())
        Thread({
            synchronized(probeLock) {
                dev.caraalink.aa.AaSessionProbe.active?.stopAndWait()
                if (released) return@Thread
                val probe = dev.caraalink.aa.AaSessionProbe(
                    context,
                    dev.caraalink.aa.AaSessionProbe.Config(
                        host = clientIp,
                        port = AndroidAutoServer.PORT,
                        maxAttempts = 6,
                        retryDelayMs = 1_500L,
                    ),
                )
                probe.onFailureNote = { msg ->
                    main.post {
                        if (!released && display.mode == CarDisplay.Mode.STATUS) {
                            statusNote = msg
                            refreshHub()
                        }
                    }
                }
                probe.onEstablished = {
                    AndroidAutoServer.cancelNeedsTap(context)
                    main.post { if (!released) showAaSurface() }
                }
                probe.onGaveUp = {
                    main.post {
                        if (released) return@post
                        if (dongleActive) {
                            statusNote = "No respondió $clientIp:5277 — toca '2. Iniciar Android Auto' en tu móvil"
                            display.showStatus(CarScreen.DONGLE, currentHubState())
                            main.postDelayed(donglePollRunnable, 1_500L)
                        } else {
                            statusNote = "No respondió $clientIp:5277 — toca '2. Iniciar Android Auto' en tu móvil y pulsa Proyectar"
                            display.showStatus(CarScreen.CLOSED, currentHubState())
                            main.postDelayed(hubWifiPollRunnable, 1_500L)
                        }
                    }
                }
                probe.start()
            }
        }, "Dongle-client-dial").start()
    }

    private fun handleSelectQuality(downscale720p: Boolean, dpi: Int) {
        dev.caraalink.settings.AppSettings.setVideoDownscale720p(context, downscale720p)
        dev.caraalink.settings.AppSettings.setVideoDpiAuto(context, false)
        dev.caraalink.settings.AppSettings.setManualVideoDpi(context, dpi)
        statusNote = if (downscale720p) "Perfil: 720p Fluido (${dpi} dpi)" else "Perfil: 1920×640 Nítido (${dpi} dpi)"
        refreshHub()
    }

    private fun handleAdjustDpi(delta: Int) {
        val next = (dev.caraalink.settings.AppSettings.manualVideoDpi(context) + delta).coerceIn(100, 320)
        dev.caraalink.settings.AppSettings.setVideoDpiAuto(context, false)
        dev.caraalink.settings.AppSettings.setManualVideoDpi(context, next)
        statusNote = "DPI ajustado a $next"
        refreshHub()
    }

    private fun handleToggleHud() {
        val next = !dev.caraalink.settings.AppSettings.debugOverlay(context)
        dev.caraalink.settings.AppSettings.setDebugOverlay(context, next)
        statusNote = if (next) "HUD de FPS activado" else "HUD de FPS desactivado"
        refreshHub()
    }

    private fun handleSelectBitrate(kbps: Int) {
        dev.caraalink.settings.AppSettings.setVideoBitrateKbps(context, kbps)
        statusNote = "Bitrate fijado en ${kbps / 1000} Mbps"
        refreshHub()
        if (display.mode == CarDisplay.Mode.STATUS) {
            this.config?.let { onCaptureConfig(it) }
        }
    }

    /** The driver left Android Auto on purpose; stay on Hub until they tap to reopen. */
    private fun closeAa() {
        aaWatchdog.removeCallbacksAndMessages(null)
        btServer?.stop(disableBluetooth = true)
        btServer = null
        btDiscoverable = false
        dev.caraalink.aa.AaSessionProbe.active?.stop()
        dongleReceiving = false
        if (dongleActive) {
            statusNote = "Modo Dongle listo"
            display.showStatus(CarScreen.DONGLE, currentHubState())
            main.postDelayed(donglePollRunnable, 1_000L)
        } else {
            statusNote = null
            display.showStatus(CarScreen.CLOSED, currentHubState())
            main.postDelayed(hubWifiPollRunnable, 1_000L)
        }
    }

    @Volatile private var released = false

    private val frameLock = Any()
    @Volatile private var dataStream: MirrorStream? = null
    private var codecConfig: ByteArray? = null
    private var configSent = false
    private val pullQueue = ArrayDeque<ByteArray>()
    private var framesSent = 0L
    private var framesEncoded = 0L
    private var frameRequests = 0L
    private var pendingRequests = 0
    private var waitingForKey = true

    fun start(): Boolean {
        val accessory = accessory ?: return false
        val conn = UsbAccessoryConnection.open(context, accessory) ?: run {
            logger.log("openAccessory() returned null")
            return false
        }
        logger.log("Opened accessory ${accessory.manufacturer}/${accessory.model}")
        ConnectionStateHolder.update {
            it.copy(phase = ConnectionPhase.ATTACHED, accessoryManufacturer = accessory.manufacturer,
                accessoryModel = accessory.model, lastError = null)
        }
        features.start()
        transport = if (accessory.manufacturer == QdTransport.MANUFACTURER) {
            QdTransport(conn, logger, this, ::onTransportClosed).also { it.start() }
        } else {
            AdbTransport(conn, logger, channels(), ::onTransportClosed).also { it.start() }
        }
        return true
    }

    /** The same channels over the car's Wi-Fi Direct TCP connections; the car shows up on its first CLIENT_INFO. */
    fun startWireless() {
        features.start()
        transport = SocketTransport(logger, channels(), ::onTransportClosed).also { it.start() }
    }

    private fun channels(): (String) -> AdbTransport.StreamHandler? {
        val pxc = PxcChannel(logger, { info -> onClientInfo(info) }, features::replyBody).also { this.pxc = it }
        val ctrl = MirrorControlChannel(logger, this, context)
        val data = MirrorDataChannel(logger, this)
        return { service ->
            when (service) {
                "tcp:10922" -> pxc
                "tcp:10921" -> ctrl
                "tcp:10920" -> data
                else -> null
            }
        }
    }

    private fun onTransportClosed(reason: String) {
        Log.i(TAG, "transport closed: $reason")
        release()
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.ERROR, lastError = reason) }
        onEnded(reason)
    }

    fun stop() {
        transport?.stop("stopped by user") ?: release()
    }

    private fun release() {
        released = true
        aaWatchdog.removeCallbacksAndMessages(null)
        main.removeCallbacks(donglePollRunnable)
        main.removeCallbacks(hubWifiPollRunnable)
        handoverServer?.stop()
        handoverServer = null
        pollThread?.interrupt()
        pollThread = null
        btServer?.stop(disableBluetooth = true)
        btServer = null
        if (dongleActive) {
            dongleActive = false
            Thread { dev.caraalink.root.RootCarControl.stopDongleHotspot() }.start()
        }
        AndroidAutoServer.cancelNeedsTap(context)
        dev.caraalink.aa.AaReconnectBus.onVideoSettingsChanged = null
        // Closing an Android Auto connection mid-handshake wedges its server ("Already connected" later).
        if (!keepAndroidAuto) dev.caraalink.aa.AaSessionProbe.active?.stop()
        aaDecoder?.stop()
        aaDecoder = null
        android.os.Handler(android.os.Looper.getMainLooper()).post { features.stop() }
        encoder?.release()
        encoder = null
        display.release()
        synchronized(frameLock) { dataStream = null; pullQueue.clear() }
    }

    private fun onClientInfo(info: JSONObject) {
        logger.log("Head unit: ${info.optString("HUName")} screenType=${info.optInt("screenType")} " +
            "mirror=${info.optBoolean("supportScreenMirroring")} touch=${info.optBoolean("supportScreenTouch")}")
        ConnectionStateHolder.update {
            val attached = if (it.phase == ConnectionPhase.DISCONNECTED || it.phase == ConnectionPhase.ERROR) ConnectionPhase.ATTACHED else it.phase
            it.copy(carName = info.optString("carBrand").ifBlank { null }, phase = attached, lastError = null)
        }
    }

    // --- car home screen actions ---

    private var aaDecoder: dev.caraalink.aa.AaVideoDecoder? = null

    /**
     * Starts the real AA receiver (dev.caraalink.aa.AaSessionProbe -- the
     * old AaTlsReceiver above this comment used to be wired here, but it's
     * a dead end that never got past a raw TLS handshake; superseded) and
     * shows its decoded video + live touch on the car's own screen, at
     * whatever resolution Settings > Video actually negotiates. Audio plays
     * on the *phone's* speaker -- CarbitLink's own wire protocol doesn't
     * carry audio to the car at all yet (not implemented anywhere, mirroring
     * included), so that's a separate, later piece of work.
     */
    // `active` is null between an old probe stopping and the new one starting on the thread
    // below, so two calls could race through; this flag closes that gap.
    @Volatile private var openingAa = false

    private fun openAndroidAuto() {
        if (released) return
        if (dev.caraalink.aa.AaSessionProbe.active != null) {
            showAaSurface()
            return
        }
        synchronized(this) {
            if (openingAa) {
                logger.log("openAndroidAuto: already opening -- ignoring concurrent call")
                return
            }
            openingAa = true
        }
        display.showStatus(CarScreen.STARTING, currentHubState())
        val aaHost = dev.caraalink.settings.AppSettings.aaServerHost(context)
        val isLocal = aaHost == "127.0.0.1" || aaHost == "localhost"
        logger.log("openAndroidAuto: target=$aaHost:5277 (local=$isLocal)")
        Thread({
            if (isLocal && !AndroidAutoServer.isRunning()) {
                logger.log("openAndroidAuto: server not listening -- trying silent root auto-start")
                val started = dev.caraalink.root.RootCarControl.startLocalAaServer()
                if (!started) {
                    logger.log("openAndroidAuto: root auto-start failed -- waiting for driver")
                    openingAa = false
                    main.post {
                        if (released) return@post
                        statusNote = "Auto-arranque falló — toca Reiniciar AA o abre AA en ZTE"
                        display.showStatus(CarScreen.WAITING, currentHubState())
                        AndroidAutoServer.notifyNeedsTap(context)
                        startServerPoll(SERVER_POLL_MS)
                    }
                    return@Thread
                }
            }
            // Gearhead tears down the previous session for ~2s after an exit; don't race it.
            if (isLocal) Thread.sleep(2000)
            if (!mayAutoOpenAa(released, display.screen)) {
                logger.log("openAndroidAuto: unplugged or closed while starting -- not opening")
                openingAa = false
                return@Thread
            }
            logger.log("openAndroidAuto: starting AA session probe (host=$aaHost)")
            val probe = dev.caraalink.aa.AaSessionProbe(
                context,
                dev.caraalink.aa.AaSessionProbe.Config(host = aaHost),
            )
            probe.onEstablished = { AndroidAutoServer.cancelNeedsTap(context) }
            probe.onGaveUp = { main.post { onAaNotResponding() } }
            probe.start()
            openingAa = false
            main.post { if (!released) showAaSurface() }
        }, "AA-server-check").start()
    }

    @Volatile private var pollThread: Thread? = null

    /** Server listening but every handshake failed: tell the driver, keep retrying. */
    private fun onAaNotResponding() {
        if (!mayAutoOpenAa(released, display.screen)) return
        logger.log("AA handshake retries used up -- server not responding")
        display.showStatus(CarScreen.NOT_RESPONDING)
        AndroidAutoServer.notifyNeedsTap(context, notResponding = true)
        startServerPoll(NOT_RESPONDING_RETRY_MS)
    }

    /** While the car waits on the server, check it off the main thread and reopen Android Auto once it's up. */
    private fun startServerPoll(intervalMs: Long) {
        if (released || pollThread?.isAlive == true) return
        pollThread = Thread({
            try {
                while (true) {
                    Thread.sleep(intervalMs)
                    val screen = display.screen
                    val waiting = screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING
                    if (display.mode != CarDisplay.Mode.STATUS || !waiting) return@Thread
                    val aaHost = dev.caraalink.settings.AppSettings.aaServerHost(context)
                    val serverReady = (aaHost != "127.0.0.1" && aaHost != "localhost") || AndroidAutoServer.isRunning()
                    if (AndroidAutoServer.shouldAutoOpen(screen, serverReady)) {
                        main.post {
                            if (!released && display.mode == CarDisplay.Mode.STATUS &&
                                AndroidAutoServer.shouldAutoOpen(display.screen, true)
                            ) openAndroidAuto()
                        }
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {
            }
        }, "AA-server-poll").also { it.isDaemon = true; it.start() }
    }

    /**
     * Auto-recovery for a frozen (not disconnected) AA session: the TCP
     * socket can stay open with no data ever arriving again (head unit
     * reboot on the AA side, a wedged gearhead service, etc.) without
     * throwing anything AaSessionProbe's own reconnect logic would catch --
     * that logic only fires on an actual socket/TLS error. This pings a
     * session whose video went quiet and, if [aaStalled] says it's dead while
     * the car is actually showing the AA screen, tears down and restarts the
     * whole session instead of leaving a dead picture up indefinitely.
     */
    private val aaWatchdog = android.os.Handler(android.os.Looper.getMainLooper())
    // Confirmed from a real log: when gearhead's own head-unit-server is
    // wedged/recovering, a fixed 10s stall timeout fires faster than it can
    // actually come back -- every restarted probe's FIRST attempt alone (TLS
    // handshake against an unresponsive peer) was eating most of that 10s,
    // so the watchdog kept killing and replacing the probe (always logging
    // "attempt 1/8", never getting to attempt 2) every ~10-15s for 42
    // straight seconds before one attempt happened to land. That's a worse,
    // self-inflicted version of "have to restart head unit server" -- back
    // off the stall threshold on each consecutive watchdog-triggered restart
    // instead of hammering it at the same fixed interval forever.
    private var watchdogRestartStreak = 0
    private var helpedMarked = false
    private var inactiveSince = 0L
    private var statsAt = Triple(0L, 0L, 0L)

    /** One line per watchdog tick so a drive log shows the rate at every stage. */
    private fun logStats() {
        val (req, sent, enc) = statsAt
        logger.log("stats 5s: requests=${frameRequests - req} sent=${framesSent - sent} encoded=${framesEncoded - enc} " +
            "queued=${pullQueue.size} pending=$pendingRequests | ${dev.caraalink.diagnostics.PerfStats.summary()}")
        statsAt = Triple(frameRequests, framesSent, framesEncoded)
    }

    private val aaWatchdogTick = object : Runnable {
        override fun run() {
            logStats()
            val probe = dev.caraalink.aa.AaSessionProbe.active
            if (!helpedMarked && display.mode == CarDisplay.Mode.AA && probe?.hasReceivedVideo == true) {
                helpedMarked = true
                dev.caraalink.settings.AppSettings.setSupportHelped(context)
            }
            if (display.mode == CarDisplay.Mode.AA) {
                if (probe == null) {
                    // Session ended on its own (AA's Exit sends SHUTDOWN_REQUEST); don't leave a frozen frame up.
                    logger.log("AA watchdog: session ended on its own -- showing Closed")
                    watchdogRestartStreak = 0
                    display.showStatus(CarScreen.CLOSED)
                } else {
                    val staleMs = System.currentTimeMillis() - probe.lastVideoFrameAt
                    if (probe.isConnectionActive) inactiveSince = 0L
                    if (probe.hasReceivedVideo && !probe.isConnectionActive) {
                        // The probe owns reconnect backoff, but if it lasts this long the server is gone:
                        // fall back to the Waiting flow instead of leaving the last frame frozen.
                        val now = System.currentTimeMillis()
                        if (inactiveSince == 0L) inactiveSince = now
                        if (lostServer(connectionActive = false, inactiveForMs = now - inactiveSince)) {
                            logger.log("AA watchdog: no connection for ${now - inactiveSince}ms -- server lost")
                            inactiveSince = 0L
                            probe.stop()
                            if (mayAutoOpenAa(released, display.screen)) openAndroidAuto()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    if (!probe.hasReceivedVideo) {
                        val startupMs = staleMs
                        if (startupMs > AA_WATCHDOG_STARTUP_MS) {
                            // The server accepts but never answers ("goes deaf"); say so instead of a black screen.
                            logger.log("AA watchdog: no video after ${startupMs}ms startup grace -- not responding")
                            dev.caraalink.diagnostics.PerfStats.aaReconnects++
                            probe.stop()
                            onAaNotResponding()
                            return
                        }
                        aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
                        return
                    }
                    val stallThreshold = (AA_WATCHDOG_STALL_MS * (1 shl watchdogRestartStreak.coerceAtMost(3)))
                        .coerceAtMost(AA_WATCHDOG_STALL_MAX_MS)
                    // Read before the ping goes out: its answer counts on the next tick.
                    val silentMs = System.currentTimeMillis() - probe.lastMessageAt
                    if (staleMs >= AA_WATCHDOG_CHECK_MS) probe.ping()
                    if (aaStalled(silentMs, staleMs, stallThreshold)) {
                        logger.log("AA watchdog: no video frame in ${staleMs}ms, silent for ${silentMs}ms (threshold ${stallThreshold}ms, " +
                            "streak $watchdogRestartStreak) -- restarting session")
                        dev.caraalink.diagnostics.PerfStats.aaReconnects++
                        watchdogRestartStreak++
                        probe.stop()
                        if (mayAutoOpenAa(released, display.screen)) openAndroidAuto()
                    } else if (staleMs < AA_WATCHDOG_CHECK_MS) {
                        // A frame actually arrived since the last tick -- the
                        // session is genuinely healthy again, not just early
                        // in its grace window. Reset the backoff.
                        watchdogRestartStreak = 0
                    }
                }
            }
            aaWatchdog.postDelayed(this, AA_WATCHDOG_CHECK_MS)
        }
    }

    private fun showAaSurface() {
        aaWatchdog.removeCallbacks(aaWatchdogTick)
        aaWatchdog.postDelayed(aaWatchdogTick, AA_WATCHDOG_CHECK_MS)
        // No mid-session resolution/DPI renegotiation exists in AA (confirmed,
        // see roadmap.md) -- the only way to apply a changed video setting is
        // a full reconnect, so arm the bus SettingsActivity signals through.
        dev.caraalink.aa.AaReconnectBus.onVideoSettingsChanged = {
            logger.log("AA video settings changed -- reconnecting session")
            // A tick before the reopen would take the stopped session for an exit and stay on Closed.
            aaWatchdog.removeCallbacks(aaWatchdogTick)
            dev.caraalink.aa.AaSessionProbe.active?.stop()
            // A warm restart needs a moment for gearhead to tear down the old session.
            aaWatchdog.postDelayed({ if (mayAutoOpenAa(released, display.screen)) openAndroidAuto() }, 1500)
        }
        val config = dev.caraalink.aa.AaServiceDiscovery.configFromSettings(context)
        val fillMode = dev.caraalink.settings.AppSettings.aaFillMode(context)
        logger.log(
            "AA config: resolution=${config.resolution.width}x${config.resolution.height} " +
                "fps=${config.frameRate} density=${config.density} " +
                "widthMargin=${config.widthMargin} heightMargin=${config.heightMargin} " +
                "autoCrop=${dev.caraalink.settings.AppSettings.aaAutoCrop(context)} fillMode=$fillMode " +
                "carScreen=${dev.caraalink.link.CarScreenInfo.width}x${dev.caraalink.link.CarScreenInfo.height}",
        )
        // A restart dismisses the old presentation while staying in AA; only a real exit
        // (showStatus sets mode away from AA first) should stop the probe in onSurface(null).
        val myProbe = dev.caraalink.aa.AaSessionProbe.active
        display.showAa(
            videoWidth = config.resolution.width,
            videoHeight = config.resolution.height,
            widthMargin = config.widthMargin,
            heightMargin = config.heightMargin,
            onSurface = { surface ->
                if (surface != null) {
                    val dec = dev.caraalink.aa.AaVideoDecoder(config.resolution.width, config.resolution.height)
                    dec.start(surface)
                    aaDecoder = dec
                    myProbe?.attachVideoSink { ts, nal -> aaDecoder?.feed(ts, nal) }
                } else {
                    // End the session for real when leaving AA, not on a restart's teardown.
                    if (display.mode != dev.caraalink.video.CarDisplay.Mode.AA &&
                        dev.caraalink.aa.AaSessionProbe.active === myProbe
                    ) {
                        myProbe?.stop()
                    }
                    aaDecoder?.stop()
                    aaDecoder = null
                }
            },
            onTouch = { pointers, actionIndex, action ->
                dev.caraalink.aa.AaSessionProbe.active?.sendTouch(pointers, actionIndex, action)
            },
        )
    }

    // --- MirrorHost ---

    override fun onCaptureConfig(config: CaptureConfig) {
        val previous = this.config
        this.config = config
        CarScreenInfo.update(config.width, config.height)
        val fps = if (config.wantFps > 0) config.wantFps else 30
        val userBitRate = dev.caraalink.settings.AppSettings.videoBitrateKbps(context) * 1000
        val bitRate = userBitRate.coerceIn(2_000_000, 6_000_000)
        // The dongle re-sends this CONFIG_CAPTURE control message on its own
        // periodically -- not just on an actual resolution/orientation change
        // -- confirmed from a real log: it showed up twice (~9s apart) during
        // a single unbroken AA session with nothing touched on either end.
        // Tearing down and reallocating the encoder/display on every one of
        // those stomped the surface AA's own video was actively streaming
        // into (BufferQueue abandoned, frames dropped), which is the visible
        // glitch/artifacting the owner reported -- and happened right before
        // that AA session died outright. Skip the rebuild when nothing the
        // encoder actually cares about changed.
        if (encoder != null && previous == config && bitRate == lastBitRate) {
            logger.log("CONFIG_CAPTURE repeated with no change -- not rebuilding encoder")
            return
        }
        lastBitRate = bitRate
        encoder?.release()
        val enc = CarVideoEncoder(config.encodeWidth, config.encodeHeight, fps, bitRate, ::onEncodedFrame, logger::log)
        try {
            enc.start()
        } catch (e: Exception) {
            logger.log("encoder start failed: $e")
            return
        }
        synchronized(frameLock) {
            codecConfig = null
            configSent = false
            pullQueue.clear()
        }
        encoder = enc
        display.attach(enc.inputSurface, config.encodeWidth, config.encodeHeight)
        // Always present the Control Hub selector first on USB connect so Android Auto
        // never hijacks the car screen before the user picks a profile or Dongle Wi-Fi mode.
        if (!autoLaunchedAa) {
            autoLaunchedAa = true
            main.postDelayed({
                if (!released) Thread({ dev.caraalink.root.RootCarControl.applyCarPerformanceBoost() }, "Car-perf-boost").start()
            }, 5_000L)
            if (showSupportPage && !dev.caraalink.settings.AppSettings.supported(context)) {
                logger.log("showing the monthly support page before Hub")
                dev.caraalink.settings.AppSettings.setSupportCarPageShownAt(context, System.currentTimeMillis())
                display.showStatus(CarScreen.SUPPORT, currentHubState())
            } else {
                statusNote = "Listo — elige modo o perfil en pantalla"
                display.showStatus(CarScreen.CLOSED, currentHubState())
            }
        }
    }

    @Volatile private var autoLaunchedAa = false

    override fun onStartVideo(): Boolean {
        encoder?.requestKeyFrame()
        return encoder != null
    }

    override fun onTouch(action: Int, x: Int, y: Int) {
        val c = config ?: return
        val enc = encoder ?: return
        // Car coordinates are in its own screen size; the encoder may be a few pixels smaller.
        val fx = x * enc.width.toFloat() / c.width
        val fy = y * enc.height.toFloat() / c.height
        display.touch(action, fx, fy)
    }

    override fun onKey(key: Int) {
        logger.log("car key $key")
        if (key == MirrorControlChannel.KEY_HOME || key == MirrorControlChannel.KEY_BACK) closeAa()
    }

    override fun onDataStreamOpen(stream: MirrorStream) {
        synchronized(frameLock) {
            dataStream = stream
            configSent = false
            waitingForKey = true
            pendingRequests = 0
            pullQueue.clear()
        }
        logger.log("data stream open; encoded so far=$framesEncoded, requesting keyframe")
        ConnectionStateHolder.update { it.copy(phase = ConnectionPhase.STREAMING) }
        encoder?.requestKeyFrame()
        display.redraw()
    }

    override fun onDataStreamClosed(stream: MirrorStream) {
        synchronized(frameLock) { if (dataStream === stream) dataStream = null }
        logger.log("data stream closed; requests=$frameRequests sent=$framesSent encoded=$framesEncoded")
    }

    override fun onFrameRequested(stream: MirrorStream) {
        frameRequests++
        if (frameRequests <= 3 || frameRequests % 100 == 0L) logger.log("frame request #$frameRequests (queued=${pullQueue.size})")
        synchronized(frameLock) {
            // CarbitLink waits up to 200 ms for the encoder instead of answering "none",
            // so hold the request and answer when the next frame lands.
            val next = pullQueue.poll()
            if (next == null) {
                pendingRequests++
                scheduleStarvationCheck(stream)
                return
            }
            sendFrameLocked(stream, next)
        }
    }

    private val watchdog = android.os.Handler(android.os.Looper.getMainLooper())

    /** If the encoder stalls, answer with an empty frame as CarbitLink does; replaying an old one jumps the picture back. */
    private fun scheduleStarvationCheck(stream: MirrorStream) {
        val sentBefore = framesSent
        watchdog.postDelayed({
            synchronized(frameLock) {
                // Anything sent since this request means the encoder is alive and the request will be answered.
                if (framesSent == sentBefore && pendingRequests > 0 && dataStream === stream) {
                    pendingRequests--
                    stream.write(MirrorDataChannel.NO_FRAME)
                    // A still screen gives the encoder nothing, so a waiting car never got a keyframe.
                    display.redraw()
                }
            }
        }, ENCODER_STALL_MS)
    }

    /** Caller holds [frameLock]. Codec config always precedes the first frame. */
    private fun sendFrameLocked(stream: MirrorStream, frame: ByteArray) {
        val cfg = codecConfig
        if (!configSent && cfg != null) {
            stream.write(MirrorDataChannel.frame(cfg) + MirrorDataChannel.frame(frame))
            configSent = true
        } else {
            stream.write(MirrorDataChannel.frame(frame))
        }
        framesSent++
        if (framesSent <= 3 || framesSent % 300 == 0L) logger.log("frame sent #$framesSent (${frame.size} bytes)")
    }

    private fun onEncodedFrame(data: ByteArray, isConfig: Boolean, isKey: Boolean) {
        framesEncoded++
        if (!isConfig) dev.caraalink.diagnostics.PerfStats.recordMirrorFrame(data.size)
        if (framesEncoded <= 2) logger.log("encoder output #$framesEncoded config=$isConfig key=$isKey ${data.size} bytes")
        val pull = (config?.wantFps ?: 0) == 0
        synchronized(frameLock) {
            if (isConfig) {
                codecConfig = data
                configSent = false
                return
            }
            val stream = dataStream ?: return
            // The car's decoder needs to start on a keyframe, and to restart on one after a dropped frame.
            if (waitingForKey) {
                if (!isKey) {
                    dev.caraalink.diagnostics.PerfStats.mirrorFramesDropped++
                    return
                }
                waitingForKey = false
            }
            if (pull) {
                if (pendingRequests > 0) {
                    pendingRequests--
                    sendFrameLocked(stream, data)
                    return
                }
                if (pullQueue.size >= MAX_PULL_QUEUE) {
                    // Every later P-frame references this dropped one, so hold them all until a keyframe.
                    if (!isKey) { waitingForKey = true; encoder?.requestKeyFrame(); return }
                    dev.caraalink.diagnostics.PerfStats.mirrorFramesDropped += pullQueue.size
                    pullQueue.clear()
                }
                pullQueue.add(data)
                return
            }
            if (stream.backlogAgeMs() > MAX_PUSH_LAG_MS) {
                if (!isKey) { waitingForKey = true; encoder?.requestKeyFrame(); return }
                stream.clearBacklog()
            }
            sendFrameLocked(stream, data)
        }
    }

    companion object {
        private const val TAG = "CarSession"
        private const val APPSTATUS_BACKGROUND = 0x20030
        private const val MAX_PULL_QUEUE = 3
        private const val ENCODER_STALL_MS = 200L
        /** A frame queued longer than this means the car fell behind: skip ahead to a fresh keyframe. */
        private const val MAX_PUSH_LAG_MS = 150L
        private const val AA_WATCHDOG_CHECK_MS = 5_000L
        private const val AA_WATCHDOG_STALL_MS = 10_000L
        private const val AA_WATCHDOG_STARTUP_MS = 60_000L
        private const val AA_WATCHDOG_STALL_MAX_MS = 60_000L
        private const val AA_VIDEO_STALL_MS = 90_000L
        private const val SERVER_POLL_MS = 2_000L
        private const val NOT_RESPONDING_RETRY_MS = 5_000L

        private const val LOST_SERVER_MS = 30_000L

        /** Automatic reopens (restarts, retries, polls) must not undo an unplug or a deliberate exit. */
        internal fun mayAutoOpenAa(released: Boolean, screen: CarScreen): Boolean =
            !released && screen != CarScreen.CLOSED && screen != CarScreen.SUPPORT

        /** A still screen is fine while Android Auto answers pings; its clock still redraws every minute. */
        internal fun aaStalled(silentMs: Long, videoStaleMs: Long, silentLimitMs: Long): Boolean =
            silentMs > silentLimitMs || videoStaleMs > AA_VIDEO_STALL_MS

        /** Reconnect backoff that long means Android Auto's server is gone, not just restarting. */
        internal fun lostServer(connectionActive: Boolean, inactiveForMs: Long): Boolean =
            !connectionActive && inactiveForMs >= LOST_SERVER_MS

        // AA's head unit server never answers again after a connection we close, so probe by bind, not connect.
        internal fun isListening(port: Int): Boolean = runCatching {
            java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).close()
            false
        }.getOrElse { it is java.net.BindException }
    }
}
