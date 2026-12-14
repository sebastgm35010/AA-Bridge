package dev.caraalink.video

import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import dev.caraalink.diagnostics.DiagnosticLogger
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager

/**
 * Owns what the car sees. One private virtual display (never seen by DeX)
 * renders into the encoder's surface and shows Android Auto or a status screen.
 * All work happens on the main thread.
 */
class CarDisplay(
    private val context: Context,
    private val onOpenAa: () -> Unit,
) {
    enum class Mode { STATUS, AA }

    private val main = Handler(Looper.getMainLooper())
    private val logger = DiagnosticLogger(context, "car-display")
    private var carDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    @Volatile var mode = Mode.STATUS
        private set
    /** Last status screen shown; stays put while Android Auto is on screen. */
    @Volatile var screen = CarScreen.STARTING
        private set
    private var touchDownAt = 0L
    @Volatile private var displayWidth = 0
    @Volatile private var displayHeight = 0
    @Volatile private var lastDirectMoveAt = 0L

    /** Point the car display at a (new) encoder surface of [w]x[h]. */
    fun attach(surface: Surface, w: Int, h: Int) {
        displayWidth = w
        displayHeight = h
        main.post {
            displayWidth = w
            displayHeight = h
            val dpi = (minOf(w, h) / 720f * 213).toInt().coerceIn(120, 320)
            val existing = carDisplay
            if (existing == null) {
                val dm = context.getSystemService(DisplayManager::class.java)
                carDisplay = dm.createVirtualDisplay("CarAALink", w, h, dpi, surface, 0)
                if (carDisplay == null) logger.log("createVirtualDisplay returned null -- the car gets no picture")
            } else {
                existing.resize(w, h, dpi)
                existing.surface = surface
            }
            showCurrent()
        }
    }

    fun showStatus(screen: CarScreen) = main.post {
        this.screen = screen
        mode = Mode.STATUS
        showCurrent()
    }

    /**
     * Shows a live Android Auto session at [videoWidth]x[videoHeight] (the
     * resolution actually negotiated with the phone -- see
     * AaServiceDiscovery.configFromSettings()). [onSurface]/[onTouch] wire
     * the decoder and touch forwarding; the caller (CarSession) owns the
     * actual AaSessionProbe/AaVideoDecoder/AaAudioPlayer.
     */
    fun showAa(
        videoWidth: Int,
        videoHeight: Int,
        widthMargin: Int = 0,
        heightMargin: Int = 0,
        onSurface: (Surface?) -> Unit,
        onTouch: (pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit,
    ) {
        aaVideoSize = videoWidth to videoHeight
        aaMargin = widthMargin to heightMargin
        aaFillMode = dev.caraalink.settings.AppSettings.aaFillMode(context)
        aaOnSurface = onSurface
        aaOnTouch = onTouch
        main.post {
            aaVideoSize = videoWidth to videoHeight
            aaMargin = widthMargin to heightMargin
            aaOnSurface = onSurface
            aaOnTouch = onTouch
            mode = Mode.AA
            showCurrent()
        }
    }

    @Volatile private var aaVideoSize: Pair<Int, Int>? = null
    @Volatile private var aaMargin: Pair<Int, Int> = 0 to 0
    @Volatile private var aaFillMode = dev.caraalink.settings.AppSettings.AaFillMode.FIT
    @Volatile private var aaOnSurface: ((Surface?) -> Unit)? = null
    @Volatile private var aaOnTouch: ((pointers: List<Triple<Int, Int, Int>>, actionIndex: Int, action: Int) -> Unit)? = null

    private fun showCurrent() {
        val display = carDisplay?.display ?: return
        presentation?.dismiss()
        presentation = try {
            when {
                mode == Mode.AA && aaVideoSize != null -> aaPresentation(display)
                else -> {
                    mode = Mode.STATUS
                    CarStatusPresentation(context, display, screen, onOpenAa)
                }
            }.also { it.show() }
        } catch (e: WindowManager.InvalidDisplayException) {
            logger.log("presentation failed: $e")
            null
        }
    }

    private fun aaPresentation(display: Display): Presentation {
        val (w, h) = aaVideoSize!!
        val (wm, hm) = aaMargin
        return AaCarPresentation(
            context, display, w, h, wm, hm,
            onSurface = { s -> aaOnSurface?.invoke(s) },
            onTouch = { pointers, actionIndex, action -> aaOnTouch?.invoke(pointers, actionIndex, action) },
        )
    }

    /** Car touch in car-display pixels, delivered to AA directly when active or via UI View on status screens. */
    fun touch(action: Int, x: Float, y: Float) {
        if (mode == Mode.AA) {
            val video = aaVideoSize
            val onTouch = aaOnTouch
            val dw = displayWidth
            val dh = displayHeight
            if (video != null && onTouch != null && dw > 0 && dh > 0) {
                val aaAction = when (action) {
                    MotionEvent.ACTION_DOWN -> 0
                    MotionEvent.ACTION_UP -> 1
                    MotionEvent.ACTION_MOVE -> {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastDirectMoveAt < DIRECT_MOVE_THROTTLE_MS) return
                        lastDirectMoveAt = now
                        2
                    }
                    else -> return
                }
                val (wm, hm) = aaMargin
                val mapped = mapAaTouch(
                    x = x,
                    y = y,
                    displayWidth = dw,
                    displayHeight = dh,
                    videoWidth = video.first,
                    videoHeight = video.second,
                    widthMargin = wm,
                    heightMargin = hm,
                    fillMode = aaFillMode == dev.caraalink.settings.AppSettings.AaFillMode.FILL,
                ) ?: return
                onTouch(listOf(Triple(mapped.first, mapped.second, 0)), 0, aaAction)
                return
            }
        }
        main.post {
            val view = presentation?.window?.decorView ?: return@post
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) touchDownAt = now
            val ev = MotionEvent.obtain(touchDownAt, now, action, x, y, 0)
            view.dispatchTouchEvent(ev)
            ev.recycle()
        }
    }

    /** Draws the current screen again, so a still picture still gives the encoder a fresh frame. */
    fun redraw() = main.post { presentation?.window?.decorView?.invalidate() }

    fun release() = main.post {
        presentation?.dismiss()
        presentation = null
        carDisplay?.release()
        carDisplay = null
    }

    companion object {
        private const val DIRECT_MOVE_THROTTLE_MS = 16L

        /** Maps car-display pixels into AA's content coordinate space, matching [AaCarPresentation]. */
        internal fun mapAaTouch(
            x: Float,
            y: Float,
            displayWidth: Int,
            displayHeight: Int,
            videoWidth: Int,
            videoHeight: Int,
            widthMargin: Int,
            heightMargin: Int,
            fillMode: Boolean,
        ): Pair<Int, Int>? {
            if (displayWidth <= 0 || displayHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return null
            val contentW = (videoWidth - widthMargin).coerceAtLeast(1)
            val contentH = (videoHeight - heightMargin).coerceAtLeast(1)
            val scale = if (fillMode) {
                maxOf(displayWidth.toFloat() / contentW, displayHeight.toFloat() / contentH)
            } else {
                minOf(displayWidth.toFloat() / contentW, displayHeight.toFloat() / contentH)
            }
            val viewW = (videoWidth * scale).toInt().coerceAtLeast(1)
            val viewH = (videoHeight * scale).toInt().coerceAtLeast(1)
            val left = (displayWidth - viewW) / 2f
            val top = (displayHeight - viewH) / 2f
            val fullX = ((x - left) / viewW * videoWidth).toInt()
            val fullY = ((y - top) / viewH * videoHeight).toInt()
            val mappedX = (fullX - widthMargin / 2).coerceIn(0, contentW - 1)
            val mappedY = (fullY - heightMargin / 2).coerceIn(0, contentH - 1)
            return mappedX to mappedY
        }
    }
}
