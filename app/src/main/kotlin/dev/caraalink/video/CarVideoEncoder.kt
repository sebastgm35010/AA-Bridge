package dev.caraalink.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface

/**
 * Surface-input H.264 encoder. Whatever is drawn to [inputSurface] (our car
 * home screen or Android Auto) comes out as Annex-B NAL units,
 * which is what the head unit's mirror data channel carries.
 */
class CarVideoEncoder(
    val width: Int,
    val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val onFrame: (data: ByteArray, isConfig: Boolean, isKey: Boolean) -> Unit,
    /** The session log file; some phones (vivo) cut off the app's logcat seconds after launch. */
    private val log: (String) -> Unit,
) {
    private val thread = HandlerThread("CarVideoEncoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).also { it.start() }
    private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    lateinit var inputSurface: Surface
        private set
    @Volatile private var released = false
    @Volatile private var lastKeyFrameRequestAt = 0L
    @Volatile private var emittedNonConfigFrame = false

    private fun baseFormat(): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // Keep keyframes frequent enough for fast decoder recovery without flooding CBR spikes on idle.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }

    fun start() {
        val caps = runCatching { codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull()
        // 1920-wide frames exceed Level 3.1. QDLink 1.9.8 switches to 4.0 there too.
        val targetLevel = if (maxOf(width, height) >= 1920) {
            MediaCodecInfo.CodecProfileLevel.AVCLevel4
        } else {
            MediaCodecInfo.CodecProfileLevel.AVCLevel31
        }
        val qtiCandidate = isQualcommEncoder(codec.name) && !qtiLowLatencyDisabled
        val format = baseFormat().apply {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, targetLevel)
            if (caps?.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true) {
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
            ) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (qtiCandidate) {
                // Keep Qualcomm C2 encoders out of 4-frame batching/background priority; protected by 2.5s failsafe below.
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_LATENCY, 1)
                setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
            }
        }
        val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (released) return
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        val bytes = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(bytes)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        if (!isConfig) emittedNonConfigFrame = true
                        if (isConfig) {
                            parseSpsProfileAndLevel(bytes)?.let { (profile, level) ->
                                log("encoder SPS: profile_idc=$profile level_idc=$level")
                            }
                        }
                        onFrame(bytes, isConfig, isKey)
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (e: IllegalStateException) {
                    if (!released) log("encoder output failed: $e")
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                log("encoder error: $e ${e.diagnosticInfo} recoverable=${e.isRecoverable} transient=${e.isTransient}")
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                log("encoder format: $format")
            }
        }
        val handler = Handler(thread.looper)
        codec.setCallback(callback, handler)
        var appliedQtiLowLatency = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            appliedQtiLowLatency = qtiCandidate
        } catch (e: Exception) {
            // Preserve Baseline + Level cap when CBR/low-latency hints are rejected; only fall back to bare baseFormat if needed.
            log("encoder configure with hints failed, retrying level-capped format: $e")
            codec.reset()
            codec.setCallback(callback, handler)
            val levelSafeFormat = baseFormat().apply {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, targetLevel)
            }
            try {
                codec.configure(levelSafeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e2: Exception) {
                log("encoder configure with level cap failed, retrying plain: $e2")
                codec.reset()
                codec.setCallback(callback, handler)
                codec.configure(baseFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }
        inputSurface = codec.createInputSurface()
        codec.start()
        if (appliedQtiLowLatency) {
            handler.postDelayed({
                if (!released && !emittedNonConfigFrame) {
                    log("QTI low-latency produced no frame in ${FIRST_FRAME_TIMEOUT_MS}ms -- disabling for next restart")
                    qtiLowLatencyDisabled = true
                    requestKeyFrame(force = true)
                }
            }, FIRST_FRAME_TIMEOUT_MS)
        }
        log("encoder started: ${codec.name} ${width}x$height ${fps}fps ${bitRate}bps qtiLowLatency=$appliedQtiLowLatency")
    }

    fun requestKeyFrame(force: Boolean = false) {
        if (released) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastKeyFrameRequestAt < KEYFRAME_REQUEST_MIN_INTERVAL_MS) return
        lastKeyFrameRequestAt = now
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    fun release() {
        if (released) return
        released = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
        thread.quitSafely()
    }

    companion object {
        private const val KEYFRAME_REQUEST_MIN_INTERVAL_MS = 700L
        private const val FIRST_FRAME_TIMEOUT_MS = 2_500L
        @Volatile internal var qtiLowLatencyDisabled = false

        internal fun isQualcommEncoder(codecName: String): Boolean =
            codecName.contains("qti", ignoreCase = true) || codecName.contains("qcom", ignoreCase = true)

        /** Extracts H.264 SPS (profile_idc, level_idc) from an Annex-B codec config buffer, or null if absent. */
        internal fun parseSpsProfileAndLevel(annexB: ByteArray): Pair<Int, Int>? {
            var i = 0
            while (i <= annexB.size - 7) {
                val startLen = when {
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (startLen > 0) {
                    val nalIndex = i + startLen
                    if (nalIndex + 3 < annexB.size && (annexB[nalIndex].toInt() and 0x1F) == 7) {
                        val profileIdc = annexB[nalIndex + 1].toInt() and 0xFF
                        val levelIdc = annexB[nalIndex + 3].toInt() and 0xFF
                        return profileIdc to levelIdc
                    }
                    i += startLen
                } else {
                    i++
                }
            }
            return null
        }
    }
}
