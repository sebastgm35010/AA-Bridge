package dev.caraalink.video

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import dev.caraalink.R

enum class CarScreen { WAITING, STARTING, NOT_RESPONDING, CLOSED, SUPPORT, DONGLE }

data class CarHubState(
    val dongleActive: Boolean = false,
    val dongleReceiving: Boolean = false,
    val hotspotSsid: String = "Geely-AA",
    val hotspotPass: String = "geely2024",
    val hotspotIp: String? = null,
    val hotspotClients: List<String> = emptyList(),
    val btAddress: String? = null,
    val btDiscoverable: Boolean = false,
    val handoverOffers: List<dev.caraalink.wireless.PilotHandoverOffer> = emptyList(),
    val connectedPilotSsid: String? = null,
    val connectedPilotGateway: String? = null,
    val connectedPilotName: String? = null,
    val connectedPilotAaReady: Boolean = false,
    val pendingAutoOffer: dev.caraalink.wireless.PilotHandoverOffer? = null,
    val scannedHotspots: List<dev.caraalink.root.RootCarControl.ScannedWifi> = emptyList(),
    val is720p: Boolean = false,
    val dpi: Int = 180,
    val bitrateKbps: Int = 6000,
    val hudEnabled: Boolean = false,
    val statusNote: String? = null,
)

data class CarHubActions(
    val onOpenLocalAa: () -> Unit = {},
    val onRestartLocalAa: () -> Unit = {},
    val onToggleDongle: () -> Unit = {},
    val onStartDongleReceive: () -> Unit = {},
    val onStopDongleReceive: () -> Unit = {},
    val onConnectClient: (String) -> Unit = {},
    val onAcceptHandover: (dev.caraalink.wireless.PilotHandoverOffer) -> Unit = {},
    val onSelectScannedHotspot: (String) -> Unit = {},
    val onDismissScannedHotspots: () -> Unit = {},
    val onConnectGateway: (String) -> Unit = {},
    val onSelectQuality: (downscale720p: Boolean, dpi: Int) -> Unit = { _, _ -> },
    val onAdjustDpi: (delta: Int) -> Unit = {},
    val onSelectBitrate: (kbps: Int) -> Unit = {},
    val onToggleHud: () -> Unit = {},
    val onCancelStarting: () -> Unit = {},
)

/**
 * Builds the landscape Control Hub, 2-stage Dongle Wi-Fi + QR screen, and Starting screen.
 * Shared between CarStatusPresentation (Geely VirtualDisplay) and CarHubPreviewActivity (on-phone simulator).
 */
class CarHubViewBuilder(private val context: Context) {

    fun buildScreen(
        screen: CarScreen,
        state: CarHubState,
        actions: CarHubActions,
    ): View = when (screen) {
        CarScreen.STARTING -> buildStartingView(state, actions)
        CarScreen.DONGLE -> buildDongleQrView(state, actions)
        else -> buildControlHubView(screen, state, actions)
    }

    private fun buildStartingView(state: CarHubState, actions: CarHubActions): View {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(36), dp(20), dp(36), dp(20))
        }
        column.addView(
            rawText(context.getString(R.string.car_starting), 26f, TEXT, bold = true),
        )
        state.statusNote?.takeIf { it.isNotBlank() }?.let { note ->
            column.addView(rawText(note, 16f, ACCENT), spaced(top = dp(10)))
        }
        column.addView(
            ProgressBar(context).apply { indeterminateTintList = ColorStateList.valueOf(ACCENT) },
            spaced(dp(42), dp(42), top = dp(18)),
        )
        column.addView(
            actionButton("✕  Cancelar y Volver al Hub", SURFACE, TEXT, strokeColor = BORDER) {
                actions.onCancelStarting()
            },
            spaced(top = dp(20)),
        )
        return FrameLayout(context).apply {
            setBackgroundColor(BACKGROUND)
            addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun buildControlHubView(
        screen: CarScreen,
        state: CarHubState,
        actions: CarHubActions,
    ): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
            setBackgroundColor(BACKGROUND)
        }

        val leftCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, dp(12), 0)
        }
        val titleStr = when (screen) {
            CarScreen.WAITING -> "Esperando Android Auto (ZTE)"
            CarScreen.NOT_RESPONDING -> "Android Auto no respondió"
            else -> "Geely Control Hub (ZTE)"
        }
        val titleColor = if (screen == CarScreen.WAITING || screen == CarScreen.NOT_RESPONDING) AMBER else TEXT
        leftCol.addView(rawText(titleStr, 22f, titleColor, bold = true, gravity = Gravity.START))

        val subtitle = state.statusNote?.takeIf { it.isNotBlank() }
            ?: "Elige perfil o modo antes de proyectar • Pantalla ZTE apagable"
        leftCol.addView(rawText(subtitle, 14f, MUTED, gravity = Gravity.START), spaced(top = dp(4)))

        val pilotSsid = state.connectedPilotSsid
        val pilotGw = state.connectedPilotGateway
        if (!pilotSsid.isNullOrBlank() && !pilotGw.isNullOrBlank()) {
            val pilotLabel = state.connectedPilotName?.takeIf { it.isNotBlank() } ?: pilotSsid
            val btnText = if (state.connectedPilotAaReady) {
                "⚡  Proyectar desde $pilotLabel (Listo ✓)"
            } else {
                "⚡  Proyectar desde $pilotLabel (Hotspot 4G)"
            }
            leftCol.addView(
                actionButton(btnText, BRAND, Color.WHITE, padV = 14) {
                    actions.onConnectGateway(pilotGw)
                },
                matchWidth(top = dp(12)),
            )
        }

        val pendingOffer = state.pendingAutoOffer
        if (pendingOffer != null && state.scannedHotspots.isNotEmpty()) {
            val pickCard = cardLayout().apply {
                addView(
                    rawText(
                        "Toca la Zona Wi-Fi de ${pendingOffer.driver} (clave lista):",
                        13f,
                        ACCENT,
                        bold = true,
                        gravity = Gravity.START,
                    ),
                )
                for (w in state.scannedHotspots.take(5)) {
                    addView(
                        actionButton("📶  ${w.ssid} (${w.rssi} dBm)", HIGHLIGHT, TEXT, strokeColor = ACCENT, padV = 9) {
                            actions.onSelectScannedHotspot(w.ssid)
                        },
                        matchWidth(top = dp(6)),
                    )
                }
                addView(
                    actionButton("✕ Cancelar", SURFACE, MUTED, strokeColor = BORDER, padV = 8) {
                        actions.onDismissScannedHotspots()
                    },
                    matchWidth(top = dp(8)),
                )
            }
            leftCol.addView(pickCard, matchWidth(top = dp(10)))
        }

        leftCol.addView(
            actionButton(
                "📶  Vincular nuevo piloto (QR)",
                if (pilotGw == null) BRAND else HIGHLIGHT,
                if (pilotGw == null) Color.WHITE else ACCENT,
                strokeColor = if (pilotGw == null) null else ACCENT,
                padV = 13,
            ) {
                actions.onToggleDongle()
            },
            matchWidth(top = dp(10)),
        )
        leftCol.addView(
            actionButton("▶  Iniciar Android Auto (ZTE)", HIGHLIGHT, ACCENT, strokeColor = ACCENT, padV = 13) {
                actions.onOpenLocalAa()
            },
            matchWidth(top = dp(10)),
        )
        leftCol.addView(
            actionButton("↻  Reiniciar servidor AA (ZTE)", SURFACE, MUTED, strokeColor = BORDER, padV = 11) {
                actions.onRestartLocalAa()
            },
            matchWidth(top = dp(10)),
        )

        val rightScroll = ScrollView(context)
        val rightCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
        }

        val qualityCard = cardLayout().apply {
            val resLabel = if (state.is720p) "720p" else "1920×640"
            addView(
                rawText(
                    "Perfil de Video: $resLabel • ${state.dpi} dpi • ${state.bitrateKbps / 1000} Mbps",
                    15f,
                    TEXT,
                    bold = true,
                    gravity = Gravity.START,
                ),
            )

            val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val fluidoActive = state.is720p
            val nitidoActive = !state.is720p
            row1.addView(
                actionButton(
                    "720p Fluido (140)",
                    if (fluidoActive) HIGHLIGHT else BACKGROUND,
                    if (fluidoActive) ACCENT else TEXT,
                    strokeColor = if (fluidoActive) ACCENT else BORDER,
                    padV = 11,
                ) { actions.onSelectQuality(true, 140) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
            )
            row1.addView(
                actionButton(
                    "1920×640 Nítido (180)",
                    if (nitidoActive) HIGHLIGHT else BACKGROUND,
                    if (nitidoActive) ACCENT else TEXT,
                    strokeColor = if (nitidoActive) ACCENT else BORDER,
                    padV = 11,
                ) { actions.onSelectQuality(false, 180) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(row1, matchWidth(top = dp(10)))

            val row2 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row2.addView(
                actionButton("DPI -20", BACKGROUND, TEXT, strokeColor = BORDER, padV = 10) { actions.onAdjustDpi(-20) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
            )
            row2.addView(
                actionButton("DPI +20", BACKGROUND, TEXT, strokeColor = BORDER, padV = 10) { actions.onAdjustDpi(20) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
            )
            row2.addView(
                actionButton(
                    if (state.hudEnabled) "HUD: ON" else "HUD: OFF",
                    if (state.hudEnabled) HIGHLIGHT else BACKGROUND,
                    if (state.hudEnabled) ACCENT else MUTED,
                    strokeColor = if (state.hudEnabled) ACCENT else BORDER,
                    padV = 10,
                ) { actions.onToggleHud() },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(row2, matchWidth(top = dp(8)))

            val row3 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for ((idx, kbps) in listOf(3000, 4000, 6000).withIndex()) {
                val active = state.bitrateKbps == kbps
                row3.addView(
                    actionButton(
                        "${kbps / 1000} Mbps",
                        if (active) HIGHLIGHT else BACKGROUND,
                        if (active) ACCENT else MUTED,
                        strokeColor = if (active) ACCENT else BORDER,
                        padV = 9,
                    ) { actions.onSelectBitrate(kbps) },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < 2) marginEnd = dp(8)
                    },
                )
            }
            addView(row3, matchWidth(top = dp(8)))
        }
        rightCol.addView(qualityCard, matchWidth())
        rightScroll.addView(rightCol)

        root.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(rightScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f))
        return root
    }

    private fun buildDongleQrView(state: CarHubState, actions: CarHubActions): View {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
            setBackgroundColor(BACKGROUND)
        }

        // Left column: Wi-Fi QR Card
        val qrSizePx = dp(170).coerceIn(180, 340)
        val qrBitmap = QrCodeBitmap.generate(
            QrCodeBitmap.wifiPayload(state.hotspotSsid, state.hotspotPass),
            sizePx = qrSizePx,
        )
        val qrCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(SURFACE)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#24343D"))
            }
            addView(
                ImageView(context).apply {
                    setImageBitmap(qrBitmap)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(10).toFloat()
                    }
                },
                LinearLayout.LayoutParams(qrSizePx, qrSizePx),
            )
            addView(
                rawText("Red: ${state.hotspotSsid}   |   Clave: ${state.hotspotPass}", 14f, ACCENT, bold = true),
                spaced(top = dp(8)),
            )
            addView(
                rawText("IP AP: ${state.hotspotIp ?: "activando AP..."}", 13f, MUTED),
                spaced(top = dp(2)),
            )
        }

        // Right column: Step-by-step controls & detected clients
        val rightScroll = ScrollView(context)
        val rightCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }

        val headerTitle = if (state.dongleReceiving) {
            "● Escuchando proyección Wi-Fi (:5288)"
        } else {
            "AP Listo — Escanea el QR o elige tu móvil"
        }
        val headerColor = if (state.dongleReceiving) ACCENT else TEXT
        rightCol.addView(rawText(headerTitle, 19f, headerColor, bold = true, gravity = Gravity.START))

        val stepText = state.statusNote?.takeIf { it.isNotBlank() }
            ?: "Audio/llamadas van directo al Bluetooth del Geely • Elige quién proyecta abajo"
        rightCol.addView(rawText(stepText, 13f, MUTED, gravity = Gravity.START), spaced(top = dp(4)))

        if (!state.dongleReceiving) {
            rightCol.addView(
                actionButton("▶  Esperar app Geely AA (:5288 — sin BT)", BRAND, Color.WHITE, padV = 13) {
                    actions.onStartDongleReceive()
                },
                matchWidth(top = dp(12)),
            )
        } else {
            rightCol.addView(
                actionButton("⏹  Detener espera (:5288)", HIGHLIGHT, ACCENT, strokeColor = ACCENT, padV = 12) {
                    actions.onStopDongleReceive()
                },
                matchWidth(top = dp(10)),
            )
            rightCol.addView(
                rawText("En el móvil conectado: abre Geely AA o inicia servidor AA y tócalo abajo", 12f, MUTED, gravity = Gravity.START),
                spaced(top = dp(6)),
            )
        }

        if (state.handoverOffers.isNotEmpty()) {
            val handoverCard = cardLayout().apply {
                addView(
                    rawText(
                        "⚡ Pilotos listos con 4G real (toca para conectar y guardar):",
                        14f,
                        ACCENT,
                        bold = true,
                        gravity = Gravity.START,
                    ),
                )
                for (offer in state.handoverOffers) {
                    val offerLabel = if (offer.ssid.isBlank()) {
                        "⚡  Vincular a ${offer.driver} (auto-detectar Hotspot)"
                    } else {
                        "⚡  Conectar a ${offer.driver} (${offer.ssid})"
                    }
                    addView(
                        actionButton(offerLabel, BRAND, Color.WHITE, padV = 11) {
                            actions.onAcceptHandover(offer)
                        },
                        matchWidth(top = dp(8)),
                    )
                }
            }
            rightCol.addView(handoverCard, matchWidth(top = dp(10)))
        }

        val clientsCard = cardLayout().apply {
            addView(
                rawText("Dispositivos conectados al AP (${state.hotspotClients.size}):", 14f, TEXT, bold = true, gravity = Gravity.START),
            )
            if (state.hotspotClients.isEmpty()) {
                addView(
                    rawText("Ningún cliente detectado aún — aparecerán aquí automáticamente.", 12f, MUTED, gravity = Gravity.START),
                    spaced(top = dp(4)),
                )
            } else {
                for (clientIp in state.hotspotClients.take(5)) {
                    addView(
                        actionButton("📱  Conectar a $clientIp (:5277)", BRAND, Color.WHITE, padV = 10) {
                            actions.onConnectClient(clientIp)
                        },
                        matchWidth(top = dp(6)),
                    )
                }
            }
        }
        rightCol.addView(clientsCard, matchWidth(top = dp(10)))

        rightCol.addView(
            actionButton("✕  Apagar AP y Volver al Hub (Restaurar Wi-Fi)", SURFACE, AMBER, strokeColor = BORDER, padV = 11) {
                actions.onToggleDongle()
            },
            matchWidth(top = dp(10)),
        )
        rightScroll.addView(rightCol)

        root.addView(qrCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(rightScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        return root
    }

    private fun cardLayout() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            setColor(SURFACE)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), BORDER)
        }
    }

    private fun actionButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        strokeColor: Int? = null,
        padV: Int = 12,
        onClick: () -> Unit,
    ) = TextView(context).apply {
        text = label
        textSize = 14f
        setTextColor(fgColor)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(padV), dp(12), dp(padV))
        background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(12).toFloat()
            if (strokeColor != null) setStroke(dp(2), strokeColor)
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun rawText(value: String, size: Float, color: Int, bold: Boolean = false, gravity: Int = Gravity.CENTER) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            this.gravity = gravity
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun matchWidth(top: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
        }

    private fun spaced(width: Int = ViewGroup.LayoutParams.WRAP_CONTENT, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT, top: Int = dp(12)) =
        LinearLayout.LayoutParams(width, height).apply { topMargin = top }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
    ).toInt()

    private companion object {
        val BACKGROUND = Color.parseColor("#0A0E12")
        val SURFACE = Color.parseColor("#121A20")
        val HIGHLIGHT = Color.parseColor("#0F2A2E")
        val ACCENT = Color.parseColor("#5EEAD4")
        val BRAND = Color.parseColor("#0D9488")
        val MUTED = Color.parseColor("#8AA3A8")
        val TEXT = Color.parseColor("#E8F1F2")
        val AMBER = Color.parseColor("#FBBF24")
        val BORDER = Color.parseColor("#24343D")
    }
}
