package com.rasedpro.astro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.location.Location
import android.media.ExifInterface as MediaExifInterface
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

class AstroCamera2Engine(
    private val context: Context,
    private val textureView: TextureView,
    private val locationProvider: () -> Location?,
    private val callback: Callback
) {

    interface Callback {
        fun onCameraInfo(infoJson: String)
        fun onCameraState(state: String, message: String)
        fun onCaptureProgress(elapsedSec: Double, totalSec: Double, phase: String)
        fun onCaptureComplete(resultJson: String)
        fun onHistogram(rBins: IntArray, gBins: IntArray, bBins: IntArray, medianLuma: Int, clipPct: Double)
        fun onLoupeFrame(dataUrl: String, sharpness: Int)
        fun onFocusLocked(diopter: Double, focusPercent: Double, locked: Boolean, message: String)
        fun onLiveTelemetry(expSec: Double, iso: Int, focusDiopter: Double)
        fun onFrameQuality(frameNum: Int, starCount: Int, rawMed: Int, skySigma: Double, clipPct: Double, frameType: String)
    }

    data class Params(
        val shutterSec: Double = 15.0,
        val iso: Int = 1600,
        val focusPercent: Float = 100f,
        val ev: Float = 0f,
        val wbKelvin: Int = 4200,
        val wbMode: String = "MANUAL", // MANUAL | AUTO | DAYLIGHT | CLOUDY | INCANDESCENT | FLUORESCENT | SHADE | TWILIGHT | WARM_FLUORESCENT
        val awbLock: Boolean = false,
        val aeLock: Boolean = false,
        val nrMode: String = "OFF",    // OFF | MINIMAL | FAST | HIGH_QUALITY
        val edgeMode: String = "OFF",  // OFF | FAST | HIGH_QUALITY
        val oisOff: Boolean = true,
        val zoom: Float = 1f,
        val rGain: Float = 1f,
        val gGain: Float = 1f,
        val bGain: Float = 1f,
        val rawBypass: Boolean = false,
        val frameType: String = "LIGHT"
    )

    data class CaptureTask(
        val id: Long,
        val format: String, // "dng" | "raw+jpeg" | "tiff" | "png" | "jpeg"
        val filename: String,
        val secondaryFilename: String,
        val frameType: String,
        val params: Params,
        val requestedExpNs: Long,
        val clampedExpNs: Long,
        val clampedIso: Int,
        val az: Double,
        val alt: Double,
        val roll: Double,
        val ra: String,
        val dec: String,
        val isRaw: Boolean,
        val isDual: Boolean,
        val fallbackPreviewUrl: String,
        val virtualCount: Int = 1
    ) {
        val lock = Any()
        var rawDone = false
        var jpegDone = false
        var rawSaved: AstroStorageHelper.SavedFile? = null
        var jpegSaved: AstroStorageHelper.SavedFile? = null
        var rawStats: RawStats? = null
        var actualExpSec: Double = clampedExpNs / 1_000_000_000.0
        var actualIso: Int = clampedIso
        var actualFocusDiopter: Double = 0.0
        var previewDataUrl: String = fallbackPreviewUrl
        var completedEmitted = false
        // Virtual Long Exposure RAW accumulator (super-pixel 2x2 RGB sum)
        var vWidth: Int = 0
        var vHeight: Int = 0
        var vDoneCount: Int = 0
        var vTotalExpNs: Long = 0L
        var vRSum: IntArray? = null
        var vGSum: IntArray? = null
        var vBSum: IntArray? = null
    }

    data class RawStats(
        val minVal: Int,
        val maxVal: Int,
        val medianVal: Int,
        val clipPct: Double,
        val blackPct: Double,
        val starCount: Int = 0,
        val skySigma: Double = 0.0
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var saveThread: HandlerThread? = null
    private var saveHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var currentCameraId: String? = null
    private var currentChars: CameraCharacteristics? = null
    private var previewSurface: Surface? = null
    private var rawReader: ImageReader? = null
    private var jpegReader: ImageReader? = null

    // Hardware characteristics
    private var hwLevelName = "UNKNOWN"
    private var supportsRaw = false
    private var supportsManualSensor = false
    private var supportsManualPostProc = false
    private var expRangeNs: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var isoRange: Range<Int> = Range(100, 3200)
    private var maxFrameDurationNs: Long = 0L
    private var minFocusDistance: Float = 0f
    private var sensorOrientation: Int = 90
    private var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
    private var cfaPattern: Int = CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
    private var maxZoom: Float = 1f
    private var focalLengthMm: Float = 0f
    private var apertureF: Float = 0f
    private var physWidthMm: Float = 0f
    private var physHeightMm: Float = 0f
    private var pixelArrayW: Int = 0
    private var pixelArrayH: Int = 0
    private var pixelPitchUm: Float = 0f
    private var eqFocal35mm: Float = 0f
    private var fovHDeg: Float = 0f
    private var fovVDeg: Float = 0f
    private var whiteLevel: Int = 1023
    private var blackLevelAvg: Int = 64
    private var activeArraySize: Rect? = null
    private var previewSize: Size = Size(1280, 960)
    private var jpegSize: Size = Size(4080, 3060)
    private var rawSize: Size? = null
    private var availableJpegSizes: List<Size> = emptyList()
    private var preferredPreviewMaxW: Int = 1280
    private var preferredJpegKey: String = "" // "" = max
    private var availableNrModes: IntArray = intArrayOf()
    private var availableEdgeModes: IntArray = intArrayOf()
    private var availableHotPixelModes: IntArray = intArrayOf()
    private var availableVideoStabModes: IntArray = intArrayOf()
    private var availableOisModes: IntArray = intArrayOf()
    private var availableAwbModes: IntArray = intArrayOf()
    private var availableAfModes: IntArray = intArrayOf()
    private var availableLensShadingMapModes: IntArray = intArrayOf()
    private var aeCompRange: Range<Int> = Range(0, 0)
    private var aeCompStepFloat: Float = 0.1f

    @Volatile
    private var lastColorTransform: ColorSpaceTransform? = null

    @Volatile
    private var params = Params()

    @Volatile
    private var isOpenRequested = false

    @Volatile
    private var isPreviewStreaming = false

    @Volatile
    private var activeCapture: CaptureTask? = null
    private var captureStartMs = 0L
    private var captureWatchdogRunnable: Runnable? = null
    private var captureTickerRunnable: Runnable? = null
    private val captureSeq = AtomicLong(0L)
    private val pendingSaves = AtomicInteger(0)
    private val turboShotCounter = AtomicInteger(0)

    @Volatile
    private var turboSequenceMode: Boolean = false

    private val isRedmiDevice: Boolean = run {
        val m = Build.MANUFACTURER.lowercase()
        val md = Build.MODEL.lowercase()
        m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") || md.contains("redmi") || md.contains("2409") || md.contains("2411")
    }

    fun setTurboSequenceMode(enabled: Boolean) {
        val changed = (turboSequenceMode != enabled)
        turboSequenceMode = enabled
        if (!enabled && changed && isOpenRequested && activeCapture == null) {
            // Ensure preview returns cleanly after a turbo burst sequence finishes!
            restartPreviewAfterCapture()
        }
        if (enabled) {
            turboShotCounter.set(0)
        }
    }

    private fun cfaPatternName(): String = when (cfaPattern) {
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
        else -> "UNKNOWN"
    }

    // AF lock state
    @Volatile
    private var afLockInProgress = false
    private var afTimeoutRunnable: Runnable? = null

    private val rawPairLock = Any()
    private val pendingRawImages = ConcurrentHashMap<Long, Image>()
    private val pendingRawResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private var activeRawTask: CaptureTask? = null

    @Volatile
    private var lastStillResult: TotalCaptureResult? = null

    private var lastTelemetryEmitMs = 0L

    @Volatile
    var analysisEnabled = true

    @Volatile
    var loupeEnabled = false

    @Volatile
    var loupeZoom = 4

    @Volatile
    var loupeTargetX = 0.5f

    @Volatile
    var loupeTargetY = 0.5f

    @Volatile
    var focusPeakingEnabled = false

    @Volatile
    var framingBoostEnabled = false

    private val analysisRunnable = object : Runnable {
        override fun run() {
            if (isPreviewStreaming && activeCapture == null && textureView.isAvailable) {
                if (analysisEnabled || loupeEnabled) {
                    runLiveAnalysis()
                }
            }
            mainHandler.postDelayed(this, 180L)
        }
    }

    init {
        startThreads()
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                configureTransform(width, height)
                if (isOpenRequested && cameraDevice == null) {
                    cameraHandler?.post { openInternal(currentCameraId) }
                } else if (isOpenRequested && cameraDevice != null && captureSession == null) {
                    cameraHandler?.post { createSessionInternal(supportsRaw) }
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                configureTransform(width, height)
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        mainHandler.post(analysisRunnable)
    }

    private fun startThreads() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("AstroCameraThread").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        if (saveThread == null) {
            saveThread = HandlerThread("AstroSaveThread").apply { start() }
            saveHandler = Handler(saveThread!!.looper)
        }
    }

    fun release() {
        mainHandler.removeCallbacks(analysisRunnable)
        stopCaptureTimers()
        stopAfTimeout()
        stopCamera()
        cameraThread?.quitSafely()
        saveThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        saveThread = null
        saveHandler = null
    }

    fun setFramingBoost(enabled: Boolean) {
        framingBoostEnabled = enabled
        cameraHandler?.post {
            if (isPreviewStreaming && activeCapture == null && !afLockInProgress) {
                applyPreviewRepeating()
            }
        }
    }

    fun setLoupeTarget(normX: Float, normY: Float) {
        loupeTargetX = normX.coerceIn(0.05f, 0.95f)
        loupeTargetY = normY.coerceIn(0.05f, 0.95f)
    }

    fun setStreamConfig(previewMaxW: Int, jpegSizeKey: String) {
        val clampedPreview = previewMaxW.coerceIn(960, 1920)
        val changed = (clampedPreview != preferredPreviewMaxW) || (jpegSizeKey != preferredJpegKey)
        preferredPreviewMaxW = clampedPreview
        preferredJpegKey = jpegSizeKey
        if (!changed) return
        cameraHandler?.post {
            val chars = currentChars ?: return@post
            if (cameraDevice == null || activeCapture != null) return@post
            inspectCharacteristics(chars)
            createSessionInternal(supportsRaw)
        }
    }

    /**
     * Triggers a genuine Camera2 one-shot AF lock at the tapped ROI (loupeTargetX, loupeTargetY),
     * reads the locked LENS_FOCUS_DISTANCE diopter, maps it back to focusPercent, and restores manual AF_OFF.
     */
    fun triggerAutoFocusLock() {
        cameraHandler?.post {
            val device = cameraDevice ?: run {
                mainHandler.post { callback.onFocusLocked(0.0, params.focusPercent.toDouble(), false, "شغّل الكاميرا أولاً.") }
                return@post
            }
            val session = captureSession ?: return@post
            if (activeCapture != null) {
                mainHandler.post { callback.onFocusLocked(0.0, params.focusPercent.toDouble(), false, "انتظر انتهاء التعريض الحالي.") }
                return@post
            }
            if (!availableAfModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) || minFocusDistance <= 0f) {
                mainHandler.post { callback.onFocusLocked(0.0, 100.0, false, "العدسة لا تدعم AF→MF.") }
                return@post
            }
            val pSurface = previewSurface ?: return@post
            afLockInProgress = true
            startAfTimeout()
            try {
                val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                builder.addTarget(pSurface)
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                computeAfRegion()?.let {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
                }
                session.setRepeatingRequest(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                            if (!afLockInProgress) return
                            val state = res.get(CaptureResult.CONTROL_AF_STATE)
                            if (state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                                state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                            ) {
                                val locked = state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                                val dist = (res.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f).coerceIn(0f, minFocusDistance)
                                val pct = ((1f - (dist / minFocusDistance)) * 100f).coerceIn(0f, 100f)
                                afLockInProgress = false
                                stopAfTimeout()
                                params = params.copy(focusPercent = pct)
                                applyPreviewRepeating()
                                val msg = if (locked) {
                                    if (dist < 0.05f) "تم قفل التركيز عند اللانهاية ∞ (${"%.2f".format(dist)}D)"
                                    else "تم قفل التركيز اليدوي عند ${"%.2f".format(dist)}D (${"%.1f".format(pct)}%)"
                                } else {
                                    "تعذّر قفل AF (السماء مظلمة؟) — حُفظ أقرب تقدير ${"%.2f".format(dist)}D"
                                }
                                mainHandler.post { callback.onFocusLocked(dist.toDouble(), pct.toDouble(), locked, msg) }
                            }
                        }
                    },
                    cameraHandler
                )
            } catch (t: Throwable) {
                afLockInProgress = false
                stopAfTimeout()
                applyPreviewRepeating()
                mainHandler.post { callback.onFocusLocked(0.0, params.focusPercent.toDouble(), false, "خطأ AF: ${t.message}") }
            }
        }
    }

    private fun computeAfRegion(): MeteringRectangle? {
        val rect = activeArraySize ?: return null
        // Map upright portrait tap (loupeTargetX, loupeTargetY) to sensor coordinates
        val sx: Float
        val sy: Float
        when (sensorOrientation) {
            90 -> {
                sx = loupeTargetY
                sy = 1f - loupeTargetX
            }
            270 -> {
                sx = 1f - loupeTargetY
                sy = loupeTargetX
            }
            180 -> {
                sx = 1f - loupeTargetX
                sy = 1f - loupeTargetY
            }
            else -> {
                sx = loupeTargetX
                sy = loupeTargetY
            }
        }
        val boxW = max(80, rect.width() / 6)
        val boxH = max(80, rect.height() / 6)
        val cx = rect.left + (sx * rect.width()).toInt()
        val cy = rect.top + (sy * rect.height()).toInt()
        val left = (cx - boxW / 2).coerceIn(rect.left, rect.right - boxW)
        val top = (cy - boxH / 2).coerceIn(rect.top, rect.bottom - boxH)
        return MeteringRectangle(left, top, boxW, boxH, MeteringRectangle.METERING_WEIGHT_MAX)
    }

    private fun startAfTimeout() {
        stopAfTimeout()
        val r = Runnable {
            if (!afLockInProgress) return@Runnable
            afLockInProgress = false
            cameraHandler?.post { applyPreviewRepeating() }
            callback.onFocusLocked(0.0, params.focusPercent.toDouble(), false, "انتهت مهلة AF (استخدم زر ∞ أو التكبير اليدوي للنجوم).")
        }
        afTimeoutRunnable = r
        mainHandler.postDelayed(r, 4000L)
    }

    private fun stopAfTimeout() {
        afTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        afTimeoutRunnable = null
    }

    fun enumerateCamerasJson(): JSONArray {
        val arr = JSONArray()
        try {
            for (id in cameraManager.cameraIdList) {
                val c = cameraManager.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING) ?: -1
                val facingLabel = when (facing) {
                    CameraCharacteristics.LENS_FACING_BACK -> "خلفية"
                    CameraCharacteristics.LENS_FACING_FRONT -> "أمامية"
                    else -> "خارجية"
                }
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                val hasRawCap = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
                val hasRaw = hasRawCap && !rawSizes.isNullOrEmpty()
                val focals = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val focalStr = if (focals != null && focals.isNotEmpty()) "${"%.1f".format(focals[0])}mm" else ""
                val apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                val apStr = if (apertures != null && apertures.isNotEmpty()) "f/${"%.2f".format(apertures[0])}" else ""
                val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val mfd = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L
                val rawMax = exp?.upper ?: 0L
                val effMax = if (mfd >= (exp?.lower ?: 0L) && mfd > 0L) min(rawMax, mfd) else rawMax
                val maxSec = effMax / 1_000_000_000.0
                val isPrimaryRaw = facing == CameraCharacteristics.LENS_FACING_BACK && hasRaw
                val obj = JSONObject().apply {
                    put("id", id)
                    put("facing", facing)
                    put(
                        "label",
                        "${if (isPrimaryRaw) "⭐ " else ""}عدسة #$id ($facingLabel ${if (focalStr.isNotEmpty()) focalStr else ""}${if (apStr.isNotEmpty()) " $apStr" else ""}${if (hasRaw) " • RAW DNG" else ""}${if (maxSec > 0) " • ${"%.2f".format(maxSec)}s" else ""})"
                    )
                    put("supportsRaw", hasRaw)
                    put("maxExpSec", maxSec)
                    put("hwLevel", hwLevelToString(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)))
                }
                arr.put(obj)
            }
        } catch (_: Throwable) {
        }
        return arr
    }

    fun getCurrentCameraInfoJson(): String {
        val jpegOpts = JSONArray().apply {
            availableJpegSizes.take(8).forEach { s ->
                put("${s.width}x${s.height}")
            }
        }
        val wbOpts = JSONArray().apply {
            put("MANUAL")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_AUTO)) put("AUTO")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)) put("DAYLIGHT")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT)) put("CLOUDY")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_TWILIGHT)) put("TWILIGHT")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)) put("INCANDESCENT")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT)) put("FLUORESCENT")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT)) put("WARM_FLUORESCENT")
            if (availableAwbModes.contains(CaptureRequest.CONTROL_AWB_MODE_SHADE)) put("SHADE")
        }
        val obj = JSONObject().apply {
            put("cameraId", currentCameraId ?: "")
            put("hwLevel", hwLevelName)
            put("supportsRaw", supportsRaw)
            put("supportsManualSensor", supportsManualSensor)
            put("supportsManualPostProc", supportsManualPostProc)
            put("minExpSec", expRangeNs.lower / 1_000_000_000.0)
            put("maxExpSec", effectiveMaxExposureNs() / 1_000_000_000.0)
            put("rawMaxExpSec", expRangeNs.upper / 1_000_000_000.0)
            put("maxFrameDurationSec", maxFrameDurationNs / 1_000_000_000.0)
            put("halCapped", expRangeNs.upper > effectiveMaxExposureNs() * 11L / 10L)
            put("cfaName", cfaPatternName())
            put("isRedmi", isRedmiDevice)
            put("oisAvailable", availableOisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF))
            put("turboSequenceMode", turboSequenceMode)
            put("pendingSaves", pendingSaves.get())
            put("minIso", isoRange.lower)
            put("maxIso", isoRange.upper)
            put("minFocusDistance", minFocusDistance.toDouble())
            put("sensorOrientation", sensorOrientation)
            put("lensFacing", lensFacing)
            put("maxZoom", maxZoom.toDouble())
            put("focalLengthMm", focalLengthMm.toDouble())
            put("apertureF", apertureF.toDouble())
            put("physWidthMm", physWidthMm.toDouble())
            put("physHeightMm", physHeightMm.toDouble())
            put("pixelArrayW", pixelArrayW)
            put("pixelArrayH", pixelArrayH)
            put("pixelPitchUm", pixelPitchUm.toDouble())
            put("eqFocal35mm", eqFocal35mm.toDouble())
            put("fovHDeg", fovHDeg.toDouble())
            put("fovVDeg", fovVDeg.toDouble())
            put("whiteLevel", whiteLevel)
            put("blackLevelAvg", blackLevelAvg)
            put("previewSize", "${previewSize.width}x${previewSize.height}")
            put("jpegSize", "${jpegSize.width}x${jpegSize.height}")
            put("rawSize", rawSize?.let { "${it.width}x${it.height}" } ?: "")
            put("jpegSizes", jpegOpts)
            put("wbModes", wbOpts)
            put("aeMinEv", (aeCompRange.lower * aeCompStepFloat).toDouble())
            put("aeMaxEv", (aeCompRange.upper * aeCompStepFloat).toDouble())
            put("availableCameras", enumerateCamerasJson())
            put("isStreaming", isPreviewStreaming)
        }
        return obj.toString()
    }

    fun startCamera(requestedCameraId: String? = null) {
        startThreads()
        isOpenRequested = true
        val targetId = chooseCameraId(requestedCameraId)
        if (targetId == null) {
            emitState("error", "لم يتم العثور على كاميرا في الجهاز.")
            return
        }
        currentCameraId = targetId
        cameraHandler?.post {
            if (cameraDevice != null && cameraDevice?.id == targetId && captureSession != null) {
                emitInfo()
                emitState("streaming", "الكاميرا تعمل بالفعل")
                return@post
            }
            closeCameraBlocking()
            if (textureView.isAvailable) openInternal(targetId)
            else emitState("opening", "جاري تهيئة سطح العرض للكاميرا #$targetId...")
        }
    }

    fun stopCamera() {
        isOpenRequested = false
        isPreviewStreaming = false
        afLockInProgress = false
        stopAfTimeout()
        stopCaptureTimers()
        cameraHandler?.post {
            closeCameraBlocking()
            clearPendingRaw()
            emitState("stopped", "الكاميرا: متوقفة")
        }
    }

    fun updateParams(newParams: Params) {
        params = newParams
        cameraHandler?.post {
            if (isPreviewStreaming && activeCapture == null && !afLockInProgress) {
                applyPreviewRepeating()
            }
        }
    }

    fun cancelCapture() {
        stopCaptureTimers()
        cameraHandler?.post {
            val task = activeCapture ?: return@post
            activeCapture = null
            activeRawTask = null
            clearPendingRaw()
            task.vRSum = null; task.vGSum = null; task.vBSum = null
            try {
                captureSession?.abortCaptures()
            } catch (_: Throwable) {
            }
            applyPreviewRepeating()
            val obj = JSONObject().apply {
                put("success", false)
                put("cancelled", true)
                put("filename", task.filename)
                put("error", "تم إلغاء التعريض يدوياً.")
            }
            mainHandler.post { callback.onCaptureComplete(obj.toString()) }
        }
    }

    fun captureFrame(
        format: String,
        filename: String,
        frameType: String,
        overrideParams: Params,
        virtualBurstCount: Int = 1,
        az: Double,
        alt: Double,
        roll: Double,
        ra: String,
        dec: String
    ) {
        params = overrideParams
        val vCount = virtualBurstCount.coerceIn(1, 300)
        mainHandler.post {
            var previewUrl = ""
            if (textureView.isAvailable) {
                try {
                    textureView.getBitmap(256, 192)?.let { shot ->
                        val baos = ByteArrayOutputStream()
                        shot.compress(Bitmap.CompressFormat.JPEG, 76, baos)
                        previewUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                        shot.recycle()
                    }
                } catch (_: Throwable) {
                }
            }
            cameraHandler?.post {
                submitStillCapture(format, filename, frameType, overrideParams, vCount, az, alt, roll, ra, dec, previewUrl)
            }
        }
    }

    private fun submitStillCapture(
        format: String,
        filename: String,
        frameType: String,
        overrideParams: Params,
        virtualBurstCount: Int,
        az: Double,
        alt: Double,
        roll: Double,
        ra: String,
        dec: String,
        fallbackPreviewUrl: String
    ) {
        val session = captureSession
        val device = cameraDevice
        val chars = currentChars
        if (session == null || device == null || chars == null) {
            emitCaptureError(filename, "شغّل الكاميرا الحقيقية أولاً قبل الالتقاط.")
            return
        }
        if (activeCapture != null) {
            emitCaptureError(filename, "يوجد تعريض آخر قيد التنفيذ حالياً.")
            return
        }
        if (afLockInProgress) {
            afLockInProgress = false
            stopAfTimeout()
        }

        val reqFmt = format.lowercase()
        val isVirtual = virtualBurstCount > 1 && supportsRaw && rawReader != null
        val wantsDual = !isVirtual && reqFmt == "raw+jpeg"
        val wantsDng = !isVirtual && (reqFmt == "dng" || wantsDual)
        val useRaw = isVirtual || (wantsDng && supportsRaw && rawReader != null)
        val useDual = wantsDual && useRaw
        val effectiveFormat = when {
            isVirtual -> "tiff16"
            useDual -> "raw+jpeg"
            wantsDng && !useRaw -> "tiff"
            else -> reqFmt
        }

        val baseNoExt = filename.replace(Regex("\\.[^.]+$"), "")
        val mainFilename = when (effectiveFormat) {
            "tiff16" -> "${baseNoExt}_VS${virtualBurstCount}x.tif"
            "raw+jpeg", "dng" -> "$baseNoExt.dng"
            "tiff" -> "$baseNoExt.tiff"
            "png" -> "$baseNoExt.png"
            else -> "$baseNoExt.jpeg"
        }
        val secFilename = if (useDual) "$baseNoExt.jpeg" else ""

        val evMul = if (overrideParams.ev != 0f) 2.0.pow(overrideParams.ev.toDouble()) else 1.0
        val effectiveSec = overrideParams.shutterSec * evMul
        val requestedNs = (effectiveSec * 1_000_000_000.0).toLong().coerceAtLeast(1_000L)
        val clampedExpNs = requestedNs.coerceIn(expRangeNs.lower, effectiveMaxExposureNs())
        val clampedIso = overrideParams.iso.coerceIn(isoRange.lower, isoRange.upper)

        val task = CaptureTask(
            id = captureSeq.incrementAndGet(),
            format = effectiveFormat,
            filename = mainFilename,
            secondaryFilename = secFilename,
            frameType = frameType,
            params = overrideParams,
            requestedExpNs = requestedNs,
            clampedExpNs = clampedExpNs,
            clampedIso = clampedIso,
            az = az,
            alt = alt,
            roll = roll,
            ra = ra,
            dec = dec,
            isRaw = useRaw,
            isDual = useDual,
            fallbackPreviewUrl = fallbackPreviewUrl,
            virtualCount = if (isVirtual) virtualBurstCount else 1
        )

        activeCapture = task
        if (useRaw) {
            clearPendingRaw()
            activeRawTask = task
        }
        captureStartMs = SystemClock.elapsedRealtime()
        startCaptureTimers(task)

        try {
            if (isVirtual || clampedExpNs >= 500_000_000L) {
                try { session.stopRepeating() } catch (_: Throwable) {}
                isPreviewStreaming = false
            }
            submitSingleRawOrStill(device, session, task)
        } catch (t: Throwable) {
            finishCaptureWithError(task, "خطأ Camera2: ${t.message ?: t::class.java.simpleName}")
        }
    }

    private fun submitSingleRawOrStill(device: CameraDevice, session: CameraCaptureSession, task: CaptureTask) {
        val request = buildStillRequest(device, task)
        session.capture(
            request,
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    if (task.virtualCount == 1) {
                        mainHandler.post {
                            callback.onCaptureProgress(0.0, task.clampedExpNs / 1_000_000_000.0, if (task.isDual) "فتح الغالق (DNG+JPEG)" else "فتح الغالق")
                        }
                    }
                }

                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastColorTransform = it }
                    val subExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs
                    task.actualExpSec = subExpNs / 1_000_000_000.0
                    task.actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso
                    task.actualFocusDiopter = (result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f).toDouble()

                    if (task.isRaw) {
                        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
                        synchronized(rawPairLock) { pendingRawResults[ts] = result }
                        tryPairAndSaveRaw(ts)
                    } else {
                        lastStillResult = result
                    }
                    if (task.virtualCount == 1 && isOpenRequested && activeCapture?.id == task.id && task.clampedExpNs >= 500_000_000L) {
                        mainHandler.post {
                            callback.onCaptureProgress(task.clampedExpNs / 1_000_000_000.0, task.clampedExpNs / 1_000_000_000.0, "معالجة وحفظ...")
                        }
                    }
                }

                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    if (activeCapture?.id == task.id) {
                        finishCaptureWithError(task, "فشل الالتقاط في Camera2 (رمز ${failure.reason})")
                    }
                }
            },
            cameraHandler
        )
    }

    private fun chooseCameraId(requestedId: String?): String? {
        val ids = try { cameraManager.cameraIdList } catch (_: Throwable) { return null }
        if (ids.isEmpty()) return null
        if (!requestedId.isNullOrEmpty() && ids.contains(requestedId)) return requestedId
        var fallbackBack: String? = null
        for (id in ids) {
            try {
                val c = cameraManager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    if (fallbackBack == null) fallbackBack = id
                    val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                    val rawSizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
                    if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) && !rawSizes.isNullOrEmpty()) return id
                }
            } catch (_: Throwable) {
            }
        }
        return fallbackBack ?: ids[0]
    }

    @SuppressLint("MissingPermission")
    private fun openInternal(cameraId: String?) {
        val id = chooseCameraId(cameraId) ?: run { emitState("error", "لا توجد كاميرا متاحة."); return }
        currentCameraId = id
        try {
            val chars = cameraManager.getCameraCharacteristics(id)
            currentChars = chars
            inspectCharacteristics(chars)
            emitInfo()
            emitState("opening", "جاري فتح المستشعر #$id (${if (supportsRaw) "RAW DNG" else "JPEG"})...")
            cameraManager.openCamera(
                id,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        cameraDevice = device
                        createSessionInternal(supportsRaw)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                        isPreviewStreaming = false
                        emitState("stopped", "تم فصل الكاميرا من النظام.")
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                        isPreviewStreaming = false
                        emitState("error", "خطأ فتح الكاميرا Camera2 (رمز $error).")
                    }
                },
                cameraHandler
            )
        } catch (_: SecurityException) {
            emitState("permission_denied", "يرجى منح إذن الكاميرا أولاً.")
        } catch (e: CameraAccessException) {
            emitState("error", "تعذر الوصول إلى الكاميرا: ${e.message}")
        } catch (t: Throwable) {
            emitState("error", "خطأ غير متوقع: ${t.message}")
        }
    }

    private fun inspectCharacteristics(c: CameraCharacteristics) {
        hwLevelName = hwLevelToString(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        supportsManualPostProc = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
        val hasRawCap = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)

        expRangeNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 1_000_000_000L)
        isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        maxFrameDurationNs = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L
        minFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        lensFacing = c.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        cfaPattern = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
        activeArraySize = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        maxZoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
        } else c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f

        focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        apertureF = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f

        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixArr = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (phys != null && phys.width > 0f && phys.height > 0f) {
            physWidthMm = phys.width; physHeightMm = phys.height
            if (focalLengthMm > 0f) {
                val diagMm = hypot(physWidthMm.toDouble(), physHeightMm.toDouble())
                eqFocal35mm = (focalLengthMm * (43.2666 / diagMm)).toFloat()
                fovHDeg = Math.toDegrees(2.0 * atan(physWidthMm / (2.0 * focalLengthMm))).toFloat()
                fovVDeg = Math.toDegrees(2.0 * atan(physHeightMm / (2.0 * focalLengthMm))).toFloat()
            }
        }
        if (pixArr != null && pixArr.width > 0 && pixArr.height > 0) {
            pixelArrayW = pixArr.width; pixelArrayH = pixArr.height
            if (physWidthMm > 0f) pixelPitchUm = (physWidthMm * 1000f) / pixelArrayW.toFloat()
        }

        whiteLevel = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val blp = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        blackLevelAvg = if (blp != null) { val a = IntArray(4); blp.copyTo(a, 0); (a[0] + a[1] + a[2] + a[3]) / 4 } else 0

        availableNrModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        availableEdgeModes = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        availableHotPixelModes = c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: intArrayOf()
        availableVideoStabModes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        availableOisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
        availableAwbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
        availableAfModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        availableLensShadingMapModes = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES) ?: intArrayOf()
        aeCompRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        aeCompStepFloat = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1f

        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        rawSize = rawSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        supportsRaw = hasRawCap && rawSize != null

        val jpegList = (map?.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(1920, 1440)))
            .sortedByDescending { it.width.toLong() * it.height.toLong() }
        availableJpegSizes = jpegList
        jpegSize = jpegList.firstOrNull { "${it.width}x${it.height}" == preferredJpegKey } ?: jpegList.first()

        val targetRatio = (rawSize ?: jpegSize).let { it.width.toDouble() / it.height.toDouble() }
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 960))
        previewSize = choosePreviewSize(previewSizes, targetRatio)
    }

    private fun choosePreviewSize(sizes: Array<Size>, targetRatio: Double): Size {
        val capW = preferredPreviewMaxW.coerceIn(960, 1920)
        val capH = (capW * 0.78).toInt().coerceAtLeast(768)
        val ratioMatches = sizes.filter {
            val r = it.width.toDouble() / it.height.toDouble()
            abs(r - targetRatio) < 0.06 && it.width in 640..capW && it.height in 480..capH
        }
        if (ratioMatches.isNotEmpty()) {
            return ratioMatches.minByOrNull { abs(it.width - capW) } ?: ratioMatches.first()
        }
        return sizes.filter { it.width <= capW && it.height <= capH }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.first()
    }

    private fun createSessionInternal(includeRaw: Boolean) {
        val device = cameraDevice ?: return
        val st = textureView.surfaceTexture ?: run {
            mainHandler.post { if (textureView.isAvailable) cameraHandler?.post { createSessionInternal(includeRaw) } }
            return
        }
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        previewSurface?.release()
        rawReader?.close(); jpegReader?.close()
        rawReader = null; jpegReader = null

        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val pSurface = Surface(st)
        previewSurface = pSurface

        val jReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        jReader.setOnImageAvailableListener({ reader ->
            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
            val task = activeCapture
            if (task == null || (task.isRaw && !task.isDual)) {
                img.close()
                return@setOnImageAvailableListener
            }
            val bytes = try {
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            } finally {
                img.close()
            }
            val result = lastStillResult
            lastStillResult = null
            if (!task.isDual) restartPreviewAfterCapture()
            saveHandler?.post { saveProcessedImage(task, bytes, result) }
        }, cameraHandler)
        jpegReader = jReader

        val surfaces = mutableListOf(pSurface, jReader.surface)
        if (includeRaw && rawSize != null) {
            val rSize = rawSize!!
            // Depth 4 lets sensor expose frame N+1 while saveThread writes frame N's 24MB DNG in parallel!
            val rReader = ImageReader.newInstance(rSize.width, rSize.height, ImageFormat.RAW_SENSOR, 4)
            rReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                val task = activeRawTask
                if (task == null) { img.close(); return@setOnImageAvailableListener }
                val ts = img.timestamp
                synchronized(rawPairLock) { pendingRawImages[ts] = img }
                tryPairAndSaveRaw(ts)
            }, cameraHandler)
            rawReader = rReader
            surfaces.add(rReader.surface)
        }

        mainHandler.post { configureTransform(textureView.width, textureView.height) }

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (cameraDevice !== device) { session.close(); return }
                captureSession = session
                supportsRaw = includeRaw && rawReader != null
                emitInfo()
                applyPreviewRepeating()
                emitState(
                    "streaming",
                    "Camera2 ${previewSize.width}×${previewSize.height} • ${if (supportsRaw) "RAW ${rawSize?.width}×${rawSize?.height}" else "JPEG ${jpegSize.width}×${jpegSize.height}"}"
                )
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (includeRaw) createSessionInternal(false)
                else emitState("error", "تعذر تهيئة جلسة Camera2.")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val configs = surfaces.map { OutputConfiguration(it) }
                val executor = Executor { cmd -> cameraHandler?.post(cmd) }
                device.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, executor, sessionCallback))
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, sessionCallback, cameraHandler)
            }
        } catch (t: Throwable) {
            if (includeRaw) createSessionInternal(false)
            else emitState("error", "خطأ إنشاء جلسة الكاميرا: ${t.message}")
        }
    }

    private fun applyPreviewRepeating() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(pSurface)
            builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)

            if (supportsManualSensor) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val evMul = if (params.ev != 0f) 2.0.pow(params.ev.toDouble()) else 1.0
                val requestedNs = (params.shutterSec * evMul * 1_000_000_000.0).toLong().coerceAtLeast(1_000L)
                val previewExpNs: Long
                val previewIso: Int
                if (framingBoostEnabled) {
                    val boostCapNs = min(effectiveMaxExposureNs(), 500_000_000L)
                    previewExpNs = max(requestedNs, 333_333_333L).coerceIn(expRangeNs.lower, max(expRangeNs.lower, boostCapNs))
                    previewIso = max(params.iso, 6400).coerceIn(isoRange.lower, isoRange.upper)
                } else {
                    val previewCapNs = min(effectiveMaxExposureNs(), 250_000_000L)
                    previewExpNs = requestedNs.coerceIn(expRangeNs.lower, max(expRangeNs.lower, previewCapNs))
                    previewIso = params.iso.coerceIn(isoRange.lower, isoRange.upper)
                }
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, previewExpNs)
                val frameDur = max(previewExpNs, 33_333_333L).let { if (maxFrameDurationNs > 0L) min(it, maxFrameDurationNs) else it }
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDur)
                builder.set(CaptureRequest.SENSOR_SENSITIVITY, previewIso)
            } else {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                if (aeCompRange.lower < aeCompRange.upper) {
                    val steps = (params.ev / aeCompStepFloat).roundToInt().coerceIn(aeCompRange.lower, aeCompRange.upper)
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                }
            }

            applyFocusAndWbAndZoom(builder, forStill = false)
            applyAstroProcessingModes(builder, params.frameType, isPreview = true)

            session.setRepeatingRequest(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastColorTransform = it }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTelemetryEmitMs >= 500L) {
                            lastTelemetryEmitMs = now
                            val expSec = (result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1_000_000_000.0
                            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
                            val fd = (result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f).toDouble()
                            mainHandler.post { callback.onLiveTelemetry(expSec, iso, fd) }
                        }
                    }
                },
                cameraHandler
            )
            isPreviewStreaming = true
        } catch (_: Throwable) {
            isPreviewStreaming = false
        }
    }

    private fun buildStillRequest(device: CameraDevice, task: CaptureTask): CaptureRequest {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        when {
            task.isDual -> {
                builder.addTarget(rawReader!!.surface)
                builder.addTarget(jpegReader!!.surface)
            }
            task.isRaw -> builder.addTarget(rawReader!!.surface)
            else -> builder.addTarget(jpegReader!!.surface)
        }

        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)

        if (supportsManualSensor) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, task.clampedExpNs)
            val desiredFrameDur = max(task.clampedExpNs, 33_333_333L)
            val frameDur = if (maxFrameDurationNs > 0L) min(desiredFrameDur, maxFrameDurationNs) else desiredFrameDur
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDur)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, task.clampedIso)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AE_LOCK, params.aeLock)
        }

        applyFocusAndWbAndZoom(builder, forStill = true)
        applyAstroProcessingModes(builder, task.frameType, isPreview = false)

        if (task.isRaw && availableLensShadingMapModes.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
            builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        if (!task.isRaw || task.isDual) {
            builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            builder.set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())
        }
        return builder.build()
    }

    private fun wbModeToConstant(key: String): Int = when (key.uppercase()) {
        "DAYLIGHT" -> CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        "CLOUDY" -> CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT
        "TWILIGHT" -> CaptureRequest.CONTROL_AWB_MODE_TWILIGHT
        "INCANDESCENT" -> CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT
        "FLUORESCENT" -> CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT
        "WARM_FLUORESCENT" -> CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT
        "SHADE" -> CaptureRequest.CONTROL_AWB_MODE_SHADE
        else -> CaptureRequest.CONTROL_AWB_MODE_AUTO
    }

    private fun applyFocusAndWbAndZoom(builder: CaptureRequest.Builder, forStill: Boolean) {
        if (minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            val dist = if (params.focusPercent >= 99.85f) 0f else ((100f - params.focusPercent) / 100f) * minFocusDistance
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, dist.coerceIn(0f, minFocusDistance))
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        }

        val savedCcm = lastColorTransform
        when {
            params.rawBypass -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, params.awbLock)
            }
            params.wbMode != "MANUAL" -> {
                val c = wbModeToConstant(params.wbMode)
                builder.set(
                    CaptureRequest.CONTROL_AWB_MODE,
                    if (availableAwbModes.contains(c)) c else CaptureRequest.CONTROL_AWB_MODE_AUTO
                )
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, params.awbLock)
            }
            !supportsManualPostProc || savedCcm == null -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AWB_LOCK, params.awbLock)
            }
            else -> {
                builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, savedCcm)
                builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(params.wbKelvin, params.rGain, params.gGain, params.bGain))
            }
        }

        val z = params.zoom.coerceIn(1f, maxZoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
        } else {
            activeArraySize?.let { rect ->
                if (z > 1.001f) {
                    val cropW = (rect.width() / z).toInt()
                    val cropH = (rect.height() / z).toInt()
                    val x = (rect.width() - cropW) / 2
                    val y = (rect.height() - cropH) / 2
                    builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(x, y, x + cropW, y + cropH))
                } else {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, rect)
                }
            }
        }
        builder.set(
            CaptureRequest.CONTROL_CAPTURE_INTENT,
            if (forStill) CaptureRequest.CONTROL_CAPTURE_INTENT_STILL_CAPTURE else CaptureRequest.CONTROL_CAPTURE_INTENT_PREVIEW
        )
    }

    private fun applyAstroProcessingModes(builder: CaptureRequest.Builder, frameType: String, isPreview: Boolean) {
        if (!isPreview) {
            val desiredNr = when (params.nrMode.uppercase()) {
                "MINIMAL" -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                "FAST" -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
                "HIGH_QUALITY" -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                else -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            }
            when {
                availableNrModes.contains(desiredNr) -> builder.set(CaptureRequest.NOISE_REDUCTION_MODE, desiredNr)
                availableNrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) -> builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                availableNrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) -> builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            }

            val desiredEdge = when (params.edgeMode.uppercase()) {
                "FAST" -> CaptureRequest.EDGE_MODE_FAST
                "HIGH_QUALITY" -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                else -> CaptureRequest.EDGE_MODE_OFF
            }
            if (availableEdgeModes.contains(desiredEdge)) {
                builder.set(CaptureRequest.EDGE_MODE, desiredEdge)
            } else if (availableEdgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }

            if ((frameType == "DARK" || frameType == "BIAS") && availableHotPixelModes.contains(CaptureRequest.HOT_PIXEL_MODE_OFF)) {
                builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
            }
        }
        if (availableVideoStabModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        }
        if (params.oisOff && availableOisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }
    }

    private fun tryPairAndSaveRaw(timestamp: Long) {
        val task: CaptureTask
        val img: Image
        val result: TotalCaptureResult
        synchronized(rawPairLock) {
            task = activeRawTask ?: return
            val directImg = pendingRawImages[timestamp]
            val directRes = pendingRawResults[timestamp]
            if (directImg != null && directRes != null) {
                img = pendingRawImages.remove(timestamp)!!
                result = pendingRawResults.remove(timestamp)!!
                activeRawTask = null
            } else if (pendingRawImages.size == 1 && pendingRawResults.size == 1) {
                val iKey = pendingRawImages.keys.first()
                val rKey = pendingRawResults.keys.first()
                img = pendingRawImages.remove(iKey)!!
                result = pendingRawResults.remove(rKey)!!
                activeRawTask = null
            } else {
                return
            }
        }
        val chars = currentChars ?: run {
            img.close()
            finishCaptureWithError(task, "تعذر قراءة خصائص المستشعر.")
            return
        }
        if (task.virtualCount > 1) {
            accumulateVirtualSubFrame(task, img, result)
            return
        }
        val useTurboPipe = turboSequenceMode && !task.isDual && task.isRaw
        if (useTurboPipe) {
            // Pipelined Turbo Burst for Redmi Note 14 Pro:
            // Skip preview restart & start exposing frame N+1 immediately while saveHandler writes frame N's DNG!
            val inflight = pendingSaves.incrementAndGet()
            val shotIdx = turboShotCounter.incrementAndGet()
            val makeThumb = (shotIdx == 1 || shotIdx % 6 == 0)
            if (activeCapture?.id == task.id) {
                activeCapture = null
                stopCaptureTimers()
            }
            // Wait-free emission if write queue has headroom (<= 2 pending DNGs ≈ 48 MB RAM max!)
            if (inflight <= 2) {
                val quickJson = JSONObject().apply {
                    put("success", true)
                    put("queued", true)
                    put("filename", task.filename)
                    put("format", "DNG")
                    put("actualExposureSec", (result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs) / 1_000_000_000.0)
                    put("actualIso", result.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso)
                    put("actualFocusDiopter", (result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f).toDouble())
                    put("pendingSaves", inflight)
                    put("error", "")
                }.toString()
                synchronized(task.lock) { task.completedEmitted = true }
                mainHandler.post { callback.onCaptureComplete(quickJson) }
            }
            saveHandler?.post {
                try {
                    saveRawDng(task, chars, img, result, makePreview = makeThumb)
                } finally {
                    pendingSaves.decrementAndGet()
                }
            }
        } else {
            restartPreviewAfterCapture()
            saveHandler?.post { saveRawDng(task, chars, img, result, makePreview = true) }
        }
    }

    private fun accumulateVirtualSubFrame(task: CaptureTask, image: Image, result: TotalCaptureResult) {
        try {
            val w = image.width
            val h = image.height
            val vw = w / 2
            val vh = h / 2
            val nPix = vw * vh
            if (task.vRSum == null) {
                task.vWidth = vw
                task.vHeight = vh
                task.vRSum = IntArray(nPix)
                task.vGSum = IntArray(nPix)
                task.vBSum = IntArray(nPix)
            }
            val rSum = task.vRSum!!
            val gSum = task.vGSum!!
            val bSum = task.vBSum!!

            val plane = image.planes[0]
            val buf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val rowStride = plane.rowStride
            val pixelStride = max(2, plane.pixelStride)
            val bufLimit = buf.limit()
            val bl = blackLevelAvg

            fun sampleAt(sx: Int, sy: Int): Int {
                val pos = sy * rowStride + sx * pixelStride
                if (pos < 0 || pos + 1 >= bufLimit) return 0
                return ((buf.getShort(pos).toInt() and 0xFFFF) - bl).coerceAtLeast(0)
            }

            for (y in 0 until vh) {
                val sy = y * 2
                val rowBase = y * vw
                for (x in 0 until vw) {
                    val sx = x * 2
                    val p00 = sampleAt(sx, sy)
                    val p10 = sampleAt(sx + 1, sy)
                    val p01 = sampleAt(sx, sy + 1)
                    val p11 = sampleAt(sx + 1, sy + 1)
                    val idx = rowBase + x
                    when (cfaPattern) {
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> {
                            bSum[idx] += p00; gSum[idx] += (p10 + p01) / 2; rSum[idx] += p11
                        }
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> {
                            gSum[idx] += (p00 + p11) / 2; rSum[idx] += p10; bSum[idx] += p01
                        }
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> {
                            gSum[idx] += (p00 + p11) / 2; bSum[idx] += p10; rSum[idx] += p01
                        }
                        else -> {
                            rSum[idx] += p00; gSum[idx] += (p10 + p01) / 2; bSum[idx] += p11
                        }
                    }
                }
            }

            val subExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs
            task.vTotalExpNs += subExpNs
            task.vDoneCount++
            task.actualExpSec = task.vTotalExpNs / 1_000_000_000.0
            task.actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso
            task.actualFocusDiopter = (result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f).toDouble()
        } catch (t: Throwable) {
            try { image.close() } catch (_: Throwable) {}
            finishCaptureWithError(task, "خطأ دمج التعريض الافتراضي: ${t.message}")
            return
        } finally {
            try { image.close() } catch (_: Throwable) {}
        }

        if (activeCapture?.id != task.id) return

        val totalTargetSec = (task.clampedExpNs * task.virtualCount) / 1_000_000_000.0
        val elapsedSec = task.vTotalExpNs / 1_000_000_000.0
        mainHandler.post {
            callback.onCaptureProgress(
                elapsedSec,
                totalTargetSec,
                "دمج خام ${task.vDoneCount}/${task.virtualCount}"
            )
        }

        if (task.vDoneCount < task.virtualCount) {
            val device = cameraDevice
            val session = captureSession
            if (device == null || session == null) {
                finishCaptureWithError(task, "انقطع اتصال الكاميرا أثناء الدمج.")
                return
            }
            synchronized(rawPairLock) { activeRawTask = task }
            try {
                submitSingleRawOrStill(device, session, task)
            } catch (t: Throwable) {
                finishCaptureWithError(task, "خطأ إرسال اللقطة الفرعية: ${t.message}")
            }
        } else {
            restartPreviewAfterCapture()
            saveHandler?.post { saveVirtualTiff16(task) }
        }
    }

    private fun saveVirtualTiff16(task: CaptureTask) {
        val rSum = task.vRSum
        val gSum = task.vGSum
        val bSum = task.vBSum
        val vw = task.vWidth
        val vh = task.vHeight
        if (rSum == null || gSum == null || bSum == null || vw <= 0 || vh <= 0) {
            finishCaptureWithError(task, "لا توجد بيانات مجمّعة للحفظ.")
            return
        }
        try {
            // Additive photon sum scaled into 16-bit full range with automatic highlight-protection
            // so 40s–120s Virtual Long Exposures never clip bright sky glow or stars.
            val span = max(255.0, (whiteLevel - blackLevelAvg).toDouble())
            val nPix = vw * vh
            val wbGain = if (!task.params.rawBypass && task.params.wbMode == "MANUAL") {
                kelvinToRggb(task.params.wbKelvin, task.params.rGain, task.params.gGain, task.params.bGain)
            } else null
            val rMul = wbGain?.red?.toDouble() ?: 1.0
            val gMul = wbGain?.greenEven?.toDouble() ?: 1.0
            val bMul = wbGain?.blue?.toDouble() ?: 1.0
            var peak = 1
            for (i in 0 until nPix) {
                val rv = if (wbGain != null) (rSum[i] * rMul).toInt().also { rSum[i] = it } else rSum[i]
                val gv = if (wbGain != null) (gSum[i] * gMul).toInt().also { gSum[i] = it } else gSum[i]
                val bv = if (wbGain != null) (bSum[i] * bMul).toInt().also { bSum[i] = it } else bSum[i]
                if (rv > peak) peak = rv
                if (gv > peak) peak = gv
                if (bv > peak) peak = bv
            }
            val baseScale = 65535.0 / span
            val scaleFactor = if (peak * baseScale > 65535.0) 65535.0 / peak.toDouble() else baseScale

            // Compute exact stats & auto-stretched upright preview
            var minV = Int.MAX_VALUE; var maxV = 0; var clip = 0; var cnt = 0
            val bins = IntArray(256)
            val maxScaled = 65535.0
            val step = max(1, nPix / 12000)
            var i = 0
            while (i < nPix) {
                val g = (gSum[i] * scaleFactor).toInt().coerceIn(0, 65535)
                if (g < minV) minV = g
                if (g > maxV) maxV = g
                if (g >= 64200) clip++
                bins[((g * 255) / 65535).coerceIn(0, 255)]++
                cnt++; i += step
            }
            var acc = 0; var medBin = 0; val half = cnt / 2
            for (b in 0..255) { acc += bins[b]; if (acc >= half) { medBin = b; break } }
            val stats = RawStats(minV, maxV, (medBin * 65535) / 255, (clip * 100.0) / max(1, cnt), 0.0)

            // Build 320px preview rotated upright
            val tw = 320; val th = max(16, (320 * vh) / vw)
            val prevR = FloatArray(tw * th); val prevG = FloatArray(tw * th); val prevB = FloatArray(tw * th)
            val lBins = IntArray(256)
            for (py in 0 until th) {
                val sy = (py * vh) / th
                for (px in 0 until tw) {
                    val sx = (px * vw) / tw
                    val si = sy * vw + sx
                    val di = py * tw + px
                    val rv = (rSum[si] * scaleFactor).coerceIn(0.0, maxScaled).toFloat()
                    val gv = (gSum[si] * scaleFactor).coerceIn(0.0, maxScaled).toFloat()
                    val bv = (bSum[si] * scaleFactor).coerceIn(0.0, maxScaled).toFloat()
                    prevR[di] = rv; prevG[di] = gv; prevB[di] = bv
                    val lum = (0.3f * rv + 0.59f * gv + 0.11f * bv)
                    lBins[((lum * 255f) / 65535f).toInt().coerceIn(0, 255)]++
                }
            }
            var lAcc = 0; var loBin = 0; var hiBin = 255
            val loT = (tw * th * 0.02).toInt(); val hiT = (tw * th * 0.996).toInt()
            for (b in 0..255) { lAcc += lBins[b]; if (lAcc <= loT) loBin = b; if (lAcc <= hiT) hiBin = b }
            val loV = (loBin / 255f) * 65535f; val hiV = max(loV + 120f, (hiBin / 255f) * 65535f)
            val inv = 1f / (hiV - loV)
            // Neutral gray-world auto-WB strictly for preview thumbnail (fixes HP3 GRBG neon-green cast!)
            var rs = 0.0; var gs = 0.0; var bs = 0.0; var wc = 0
            for (k in prevR.indices step 2) {
                if (prevG[k] > 100f && prevG[k] < 62000f) { rs += prevR[k]; gs += prevG[k]; bs += prevB[k]; wc++ }
            }
            val wbR = if (wc > 20 && rs > 1.0) (gs / rs).toFloat().coerceIn(0.65f, 2.35f) else 1f
            val wbB = if (wc > 20 && bs > 1.0) (gs / bs).toFloat().coerceIn(0.65f, 2.35f) else 1f
            val pxArr = IntArray(tw * th)
            for (k in pxArr.indices) {
                val rn = (((prevR[k] * wbR) - loV) * inv).coerceIn(0f, 1f).pow(0.45f)
                val gn = ((prevG[k] - loV) * inv).coerceIn(0f, 1f).pow(0.45f)
                val bn = (((prevB[k] * wbB) - loV) * inv).coerceIn(0f, 1f).pow(0.45f)
                pxArr[k] = Color.rgb((rn * 255f).toInt(), (gn * 255f).toInt(), (bn * 255f).toInt())
            }
            val rawBmp = Bitmap.createBitmap(pxArr, tw, th, Bitmap.Config.ARGB_8888)
            val rotated = if (sensorOrientation != 0) {
                Bitmap.createBitmap(rawBmp, 0, 0, tw, th, Matrix().apply { postRotate(sensorOrientation.toFloat()) }, true)
            } else rawBmp
            val prevUrl = makeCompactPreviewDataUrl(rotated, 360)
            if (rotated !== rawBmp) rawBmp.recycle()
            rotated.recycle()

            val honestName = task.filename.replace(
                Regex("_VS\\d+x\\.tif$"),
                "_VS${task.virtualCount}x_${String.format(Locale.US, "%.1f", task.actualExpSec)}s.tif"
            )
            val saved = AstroStorageHelper.saveStreamToMediaStore(
                context = context,
                filename = honestName,
                mimeType = "image/tiff",
                subfolder = task.frameType,
                preferDownloads = false
            ) { out ->
                AstroStorageHelper.writeTiff48FromRgb16(rSum, gSum, bSum, vw, vh, scaleFactor, out)
            }

            synchronized(task.lock) {
                task.rawDone = true
                task.rawSaved = saved
                task.rawStats = stats
                task.previewDataUrl = prevUrl
            }
            if (stats != null) {
                val fnNum = task.id.toInt()
                mainHandler.post {
                    callback.onFrameQuality(fnNum, stats.starCount, stats.medianVal, stats.skySigma, stats.clipPct, task.frameType)
                }
            }
            maybeCompleteTask(task)
        } catch (t: Throwable) {
            finishCaptureWithError(task, "فشل حفظ TIFF 16-bit المدموج: ${t.message}")
        } finally {
            task.vRSum = null; task.vGSum = null; task.vBSum = null
        }
    }

    private fun computeRawStats(image: Image): RawStats? {
        return try {
            val plane = image.planes[0]
            val buf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val pixelStride = max(2, plane.pixelStride)
            val totalShorts = buf.remaining() / pixelStride
            if (totalShorts < 100) return null
            val step = max(1, totalShorts / 8000)
            val wl = max(255, whiteLevel)
            val clipThreshold = (wl * 0.98).toInt()
            val bl = blackLevelAvg
            val exactHist = wl <= 16384
            val bins = IntArray(if (exactHist) wl + 1 else 256)
            var minV = Int.MAX_VALUE; var maxV = 0; var clipped = 0; var black = 0; var count = 0
            var i = 0
            while (i < totalShorts) {
                val pos = i * pixelStride
                if (pos + 1 >= buf.limit()) break
                val v = buf.getShort(pos).toInt() and 0xFFFF
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                if (v >= clipThreshold) clipped++
                if (v <= bl) black++
                if (exactHist) bins[v.coerceIn(0, wl)]++ else bins[((v * 255) / wl).coerceIn(0, 255)]++
                count++
                i += step
            }
            if (count == 0) return null
            val half = count / 2; var acc = 0; var medBin = 0
            for (b in bins.indices) { acc += bins[b]; if (acc >= half) { medBin = b; break } }
            val medVal = if (exactHist) medBin else (medBin * wl) / 255
            // Compute genuine point-star count & local sky noise sigma directly on a 256x192 sub-grid (<8ms CPU, zero hot-pixel bias!)
            var estStars = 0
            var skySig = 0.0
            try {
                val imgW = image.width
                val imgH = image.height
                val rowStride = plane.rowStride
                if (imgW >= 320 && imgH >= 240 && rowStride > 0) {
                    val gw = 200
                    val gh = 150
                    val gGrid = IntArray(gw * gh)
                    val gHist = IntArray(if (exactHist) wl + 1 else 256)
                    val pOff = if (cfaPattern == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG ||
                        cfaPattern == CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG
                    ) 0 else 1
                    for (gy in 0 until gh) {
                        val sy = (((gy * (imgH - 4)) / gh) and 0xFFFE)
                        for (gx in 0 until gw) {
                            val sx = (((gx * (imgW - 4)) / gw) and 0xFFFE) + pOff
                            val pos = sy * rowStride + sx * pixelStride
                            val v = if (pos in 0 until (buf.limit() - 1)) (buf.getShort(pos).toInt() and 0xFFFF) else bl
                            gGrid[gy * gw + gx] = v
                            if (exactHist) gHist[v.coerceIn(0, wl)]++ else gHist[((v * 255) / wl).coerceIn(0, 255)]++
                        }
                    }
                    // Median background & MAD sigma
                    val gHalf = (gw * gh) / 2; var gAcc = 0; var gMedBin = 0
                    for (b in gHist.indices) { gAcc += gHist[b]; if (gAcc >= gHalf) { gMedBin = b; break } }
                    val gMed = if (exactHist) gMedBin else (gMedBin * wl) / 255
                    val dBins = IntArray(min(512, wl + 1))
                    var dc = 0
                    for (k in gGrid.indices step 2) {
                        val ad = abs(gGrid[k] - gMed)
                        dBins[ad.coerceIn(0, dBins.lastIndex)]++
                        dc++
                    }
                    var dAcc = 0; var mad = 1
                    for (b in dBins.indices) { dAcc += dBins[b]; if (dAcc >= dc / 2) { mad = max(1, b); break } }
                    skySig = mad * 1.4826
                    val thrMain = gMed + max(4.0, 5.5 * skySig)
                    val thrNbr = gMed + max(2.0, 2.2 * skySig)
                    // Count local peaks that have at least 1 elevated neighbor (eliminates isolated single hot pixels!)
                    for (gy in 2 until gh - 2) {
                        for (gx in 2 until gw - 2) {
                            val idx = gy * gw + gx
                            val v = gGrid[idx]
                            if (v > thrMain && v < clipThreshold + 20) {
                                val n1 = gGrid[idx - 1]; val n2 = gGrid[idx + 1]
                                val n3 = gGrid[idx - gw]; val n4 = gGrid[idx + gw]
                                if (v >= n1 && v >= n2 && v >= n3 && v >= n4 &&
                                    (n1 > thrNbr || n2 > thrNbr || n3 > thrNbr || n4 > thrNbr)
                                ) {
                                    estStars++
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            RawStats(minV, maxV, medVal, (clipped * 100.0) / count, (black * 100.0) / count, estStars, skySig)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Generates a real auto-stretched color preview directly from the 16-bit Bayer RAW_SENSOR buffer
     * WITHOUT modifying the saved DNG data. Respects rowStride, pixelStride, CFA pattern, and sensorOrientation.
     */
    private fun renderRawPreviewBitmap(image: Image, targetMaxDim: Int = 320): Bitmap? {
        return try {
            val w = image.width
            val h = image.height
            if (w < 16 || h < 16) return null
            val plane = image.planes[0]
            val buf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val rowStride = plane.rowStride
            val pixelStride = max(2, plane.pixelStride)
            val bufLimit = buf.limit()

            val tw = if (w >= h) targetMaxDim else max(16, (targetMaxDim * w) / h)
            val th = if (w >= h) max(16, (targetMaxDim * h) / w) else targetMaxDim
            val nPix = tw * th
            val rArr = FloatArray(nPix)
            val gArr = FloatArray(nPix)
            val bArr = FloatArray(nPix)
            val lumaBins = IntArray(256)
            val wl = max(255f, whiteLevel.toFloat())
            val bl = blackLevelAvg.toFloat()

            fun sampleRaw(sx: Int, sy: Int): Float {
                val pos = sy * rowStride + sx * pixelStride
                if (pos < 0 || pos + 1 >= bufLimit) return 0f
                return ((buf.getShort(pos).toInt() and 0xFFFF) - bl).coerceAtLeast(0f)
            }

            for (py in 0 until th) {
                val sy = (((py.toLong() * (h - 2)) / th).toInt()) and 0xFFFE
                for (px in 0 until tw) {
                    val sx = (((px.toLong() * (w - 2)) / tw).toInt()) and 0xFFFE
                    val p00 = sampleRaw(sx, sy)
                    val p10 = sampleRaw(sx + 1, sy)
                    val p01 = sampleRaw(sx, sy + 1)
                    val p11 = sampleRaw(sx + 1, sy + 1)
                    val r: Float; val g: Float; val b: Float
                    when (cfaPattern) {
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> { b = p00; g = (p10 + p01) * 0.5f; r = p11 }
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> { g = (p00 + p11) * 0.5f; r = p10; b = p01 }
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> { g = (p00 + p11) * 0.5f; b = p10; r = p01 }
                        else -> { r = p00; g = (p10 + p01) * 0.5f; b = p11 } // RGGB
                    }
                    val idx = py * tw + px
                    rArr[idx] = r; gArr[idx] = g; bArr[idx] = b
                    val lum = (0.3f * r + 0.59f * g + 0.11f * b)
                    lumaBins[((lum * 255f) / wl).toInt().coerceIn(0, 255)]++
                }
            }

            // Percentile auto-stretch (2% black point, 99.5% white point) for visible stars/nebula
            var acc = 0; var loBin = 0; var hiBin = 255
            val loTarget = (nPix * 0.02).toInt()
            val hiTarget = (nPix * 0.995).toInt()
            for (i in 0..255) {
                acc += lumaBins[i]
                if (acc <= loTarget) loBin = i
                if (acc <= hiTarget) hiBin = i
            }
            val loVal = (loBin / 255f) * wl
            val hiVal = max(loVal + 20f, (hiBin / 255f) * wl)
            val invSpan = 1f / (hiVal - loVal)

            // Neutral gray-world WB strictly for the stretched preview bitmap (fixes Samsung HP3 GRBG neon-green preview;
            // saved DNG raw sensor pixels remain 100% untouched linear Bayer data!)
            var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var wCount = 0
            for (i in 0 until nPix step 2) {
                val gv = gArr[i]
                if (gv > 1f && gv < wl * 0.92f) {
                    sumR += rArr[i]; sumG += gv; sumB += bArr[i]; wCount++
                }
            }
            val wbR = if (wCount > 30 && sumR > 1.0) (sumG / sumR).toFloat().coerceIn(0.65f, 2.40f) else 1f
            val wbB = if (wCount > 30 && sumB > 1.0) (sumG / sumB).toFloat().coerceIn(0.65f, 2.40f) else 1f

            val pixels = IntArray(nPix)
            for (i in 0 until nPix) {
                val rn = (((rArr[i] * wbR) - loVal) * invSpan).coerceIn(0f, 1f).pow(0.45f)
                val gn = ((gArr[i] - loVal) * invSpan).coerceIn(0f, 1f).pow(0.45f)
                val bn = (((bArr[i] * wbB) - loVal) * invSpan).coerceIn(0f, 1f).pow(0.45f)
                pixels[i] = Color.rgb((rn * 255f).toInt(), (gn * 255f).toInt(), (bn * 255f).toInt())
            }
            val rawBmp = Bitmap.createBitmap(pixels, tw, th, Bitmap.Config.ARGB_8888)
            if (sensorOrientation == 0) return rawBmp
            val m = Matrix().apply { postRotate(sensorOrientation.toFloat()) }
            val rotated = Bitmap.createBitmap(rawBmp, 0, 0, tw, th, m, true)
            if (rotated !== rawBmp) rawBmp.recycle()
            rotated
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveRawDng(
        task: CaptureTask,
        chars: CameraCharacteristics,
        image: Image,
        result: TotalCaptureResult,
        makePreview: Boolean = true
    ) {
        var stretchedBmp: Bitmap? = null
        var thumbBmp: Bitmap? = null
        try {
            val actualExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs
            val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso
            val actualExpSec = actualExpNs / 1_000_000_000.0
            val actualFocus = (result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f).toDouble()
            val loc = locationProvider()
            val stats = computeRawStats(image)
            val realPreviewUrl = if (makePreview) {
                stretchedBmp = renderRawPreviewBitmap(image, 320)
                thumbBmp = stretchedBmp?.let { bmp ->
                    val maxD = 256f
                    val sc = min(1f, maxD / max(bmp.width, bmp.height))
                    Bitmap.createScaledBitmap(bmp, max(1, (bmp.width * sc).roundToInt()), max(1, (bmp.height * sc).roundToInt()), true)
                }
                stretchedBmp?.let { makeCompactPreviewDataUrl(it, 360) } ?: task.fallbackPreviewUrl
            } else {
                task.fallbackPreviewUrl
            }

            // ALWAYS stamp the HONEST achieved exposure time into the saved DNG filename (fixes Redmi 4.0s vs 0.90s bug!)
            val honestExpStr = String.format(Locale.US, if (actualExpSec < 1.0) "%.2f" else "%.1f", actualExpSec)
            val honestFilename = task.filename.replace(Regex("_[0-9]+\\.[0-9]+s_"), "_${honestExpStr}s_")
            val statsDesc = if (stats != null) "|rawMed=${stats.medianVal}|stars=${stats.starCount}|sig=${"%.2f".format(stats.skySigma)}|clip=${"%.2f".format(stats.clipPct)}%" else ""
            val desc = "RasedProV14|${cfaPatternName()}|${task.frameType}|exp=${"%.4f".format(actualExpSec)}s|ISO=$actualIso|fDist=${"%.2f".format(actualFocus)}D|WB=${params.wbMode}:${task.params.wbKelvin}K|Az=${"%.1f".format(task.az)}|Alt=${"%.1f".format(task.alt)}|RA=${task.ra}|Dec=${task.dec}$statsDesc"

            val saved = AstroStorageHelper.saveStreamToMediaStore(
                context = context,
                filename = honestFilename,
                mimeType = "image/x-adobe-dng",
                subfolder = task.frameType,
                preferDownloads = false
            ) { out ->
                val creator = DngCreator(chars, result)
                try {
                    creator.setOrientation(computeDngOrientation())
                    if (loc != null) creator.setLocation(loc)
                    creator.setDescription(desc)
                    thumbBmp?.let { t -> try { creator.setThumbnail(t) } catch (_: Throwable) {} }
                    creator.writeImage(out, image)
                } finally {
                    creator.close()
                }
            }

            synchronized(task.lock) {
                task.rawDone = true
                task.rawSaved = saved
                task.rawStats = stats
                task.actualExpSec = actualExpSec
                task.actualIso = actualIso
                task.actualFocusDiopter = actualFocus
                if (task.previewDataUrl == task.fallbackPreviewUrl && realPreviewUrl.isNotEmpty()) {
                    task.previewDataUrl = realPreviewUrl
                }
            }
            if (stats != null) {
                val fnNum = task.id.toInt()
                mainHandler.post {
                    callback.onFrameQuality(fnNum, stats.starCount, stats.medianVal, stats.skySigma, stats.clipPct, task.frameType)
                }
            }
            maybeCompleteTask(task)
        } catch (t: Throwable) {
            synchronized(task.lock) {
                task.rawDone = true
                task.rawSaved = AstroStorageHelper.SavedFile(false, "", "", 0L, t.message ?: "RAW save error")
            }
            maybeCompleteTask(task)
        } finally {
            if (thumbBmp != null && thumbBmp !== stretchedBmp) thumbBmp.recycle()
            stretchedBmp?.recycle()
            try { image.close() } catch (_: Throwable) {}
        }
    }

    private fun saveProcessedImage(task: CaptureTask, jpegBytes: ByteArray, result: TotalCaptureResult?) {
        try {
            val actualExpSec = (result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs) / 1_000_000_000.0
            val actualIso = result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso
            val actualFocus = (result?.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: task.actualFocusDiopter.toFloat()).toDouble()
            val loc = locationProvider()
            val comment = "RasedProV12|${cfaPatternName()}|${task.frameType}|exp=${"%.4f".format(actualExpSec)}s|ISO=$actualIso|fDist=${"%.2f".format(actualFocus)}D|WB=${params.wbMode}:${task.params.wbKelvin}K|Az=${"%.1f".format(task.az)}|Alt=${"%.1f".format(task.alt)}|RA=${task.ra}|Dec=${task.dec}"

            val outFilename = if (task.isDual) task.secondaryFilename else task.filename
            var realPreviewUrl = task.fallbackPreviewUrl

            val saved = when {
                task.isDual || task.format == "jpeg" -> {
                    try {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)?.let { small ->
                            realPreviewUrl = makeCompactPreviewDataUrl(small, 480)
                            small.recycle()
                        }
                    } catch (_: Throwable) {}
                    val withExif = AstroStorageHelper.attachJpegExif(context, jpegBytes, actualExpSec, actualIso, focalLengthMm, comment, loc)
                    AstroStorageHelper.saveStreamToMediaStore(context, outFilename, "image/jpeg", task.frameType, false) { it.write(withExif) }
                }

                task.format == "tiff" -> {
                    val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                        ?: throw IllegalStateException("فشل فك تشفير الإطار لتحويله إلى TIFF")
                    realPreviewUrl = makeCompactPreviewDataUrl(decoded, 480)
                    val needsGain = !task.params.rawBypass && task.params.wbMode == "MANUAL" &&
                        (abs(task.params.rGain - 1f) > 0.01f || abs(task.params.gGain - 1f) > 0.01f || abs(task.params.bGain - 1f) > 0.01f)
                    val processed = if (needsGain) AstroStorageHelper.applyRgbGainsRowByRow(decoded, task.params.rGain, task.params.gGain, task.params.bGain) else decoded
                    try {
                        AstroStorageHelper.saveStreamToMediaStore(context, outFilename, "image/tiff", task.frameType, false) {
                            AstroStorageHelper.writeTiff24FromBitmap(processed, it)
                        }
                    } finally {
                        if (processed !== decoded) processed.recycle()
                        decoded.recycle()
                    }
                }

                else -> {
                    val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                        ?: throw IllegalStateException("فشل فك تشفير الإطار لتحويله إلى PNG")
                    realPreviewUrl = makeCompactPreviewDataUrl(decoded, 480)
                    val needsGain = !task.params.rawBypass && task.params.wbMode == "MANUAL" &&
                        (abs(task.params.rGain - 1f) > 0.01f || abs(task.params.gGain - 1f) > 0.01f || abs(task.params.bGain - 1f) > 0.01f)
                    val processed = if (needsGain) AstroStorageHelper.applyRgbGainsRowByRow(decoded, task.params.rGain, task.params.gGain, task.params.bGain) else decoded
                    try {
                        AstroStorageHelper.saveStreamToMediaStore(context, outFilename, "image/png", task.frameType, false) {
                            processed.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                    } finally {
                        if (processed !== decoded) processed.recycle()
                        decoded.recycle()
                    }
                }
            }

            synchronized(task.lock) {
                task.jpegDone = true
                task.jpegSaved = saved
                task.actualExpSec = actualExpSec
                task.actualIso = actualIso
                task.actualFocusDiopter = actualFocus
                if (realPreviewUrl.isNotEmpty()) task.previewDataUrl = realPreviewUrl
            }
            maybeCompleteTask(task)
        } catch (t: Throwable) {
            synchronized(task.lock) {
                task.jpegDone = true
                task.jpegSaved = AstroStorageHelper.SavedFile(false, "", "", 0L, t.message ?: "JPEG save error")
            }
            maybeCompleteTask(task)
        }
    }

    private fun maybeCompleteTask(task: CaptureTask) {
        val emitJson: String?
        synchronized(task.lock) {
            if (task.completedEmitted) return
            val ready = when {
                task.isDual -> task.rawDone && task.jpegDone
                task.isRaw -> task.rawDone
                else -> task.jpegDone
            }
            if (!ready) return
            task.completedEmitted = true

            val primary = if (task.isRaw) task.rawSaved else task.jpegSaved
            val secondary = if (task.isDual) task.jpegSaved else null
            val totalBytes = (primary?.bytesWritten ?: 0L) + (secondary?.bytesWritten ?: 0L)
            val ok = (primary?.success == true) || (secondary?.success == true)
            val stats = task.rawStats
            val obj = JSONObject().apply {
                put("success", ok)
                put("filename", primary?.displayPath?.substringAfterLast('/') ?: task.filename)
                put("secondaryFilename", secondary?.let { task.secondaryFilename } ?: "")
                put("path", primary?.displayPath ?: secondary?.displayPath ?: "")
                put("uri", primary?.uriString ?: secondary?.uriString ?: "")
                put("secondaryUri", secondary?.uriString ?: "")
                put("format", task.format.uppercase())
                put("virtualBurstCount", task.virtualCount)
                put("bytes", totalBytes)
                put("actualExposureSec", task.actualExpSec)
                put("requestedExposureSec", task.requestedExpNs / 1_000_000_000.0)
                put("actualIso", task.actualIso)
                put("actualFocusDiopter", task.actualFocusDiopter)
                put("previewDataUrl", task.previewDataUrl)
                put("error", primary?.error ?: secondary?.error ?: "")
                if (stats != null) {
                    put("rawMin", stats.minVal)
                    put("rawMax", stats.maxVal)
                    put("rawMedian", stats.medianVal)
                    put("rawClipPct", stats.clipPct)
                    put("rawBlackPct", stats.blackPct)
                    put("rawStarCount", stats.starCount)
                    put("rawSkySigma", stats.skySigma)
                }
            }
            emitJson = obj.toString()
        }

        if (activeCapture?.id == task.id) {
            activeCapture = null
            stopCaptureTimers()
        }
        if (emitJson != null) mainHandler.post { callback.onCaptureComplete(emitJson) }
    }

    private fun makeCompactPreviewDataUrl(bitmap: Bitmap, maxDim: Int): String {
        return try {
            val w = bitmap.width; val h = bitmap.height
            val scale = if (w >= h) maxDim.toFloat() / w else maxDim.toFloat() / h
            val tw = max(1, (w * min(1f, scale)).roundToInt())
            val th = max(1, (h * min(1f, scale)).roundToInt())
            val scaled = if (tw != w || th != h) Bitmap.createScaledBitmap(bitmap, tw, th, true) else bitmap
            try {
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            } finally {
                if (scaled !== bitmap) scaled.recycle()
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun restartPreviewAfterCapture() {
        cameraHandler?.post {
            if (isOpenRequested && cameraDevice != null && captureSession != null) {
                applyPreviewRepeating()
            }
        }
    }

    private fun finishCaptureWithError(task: CaptureTask, message: String) {
        synchronized(task.lock) {
            if (task.completedEmitted) return
            task.completedEmitted = true
        }
        if (activeCapture?.id == task.id) {
            activeCapture = null
            activeRawTask = null
            stopCaptureTimers()
            clearPendingRaw()
            restartPreviewAfterCapture()
        }
        emitCaptureError(task.filename, message)
    }

    private fun emitCaptureError(filename: String, message: String) {
        val obj = JSONObject().apply {
            put("success", false)
            put("filename", filename)
            put("error", message)
        }
        mainHandler.post { callback.onCaptureComplete(obj.toString()) }
    }

    private fun startCaptureTimers(task: CaptureTask) {
        stopCaptureTimers()
        val totalSec = task.clampedExpNs / 1_000_000_000.0
        val ticker = object : Runnable {
            override fun run() {
                if (activeCapture?.id != task.id) return
                if (task.virtualCount == 1) {
                    val elapsed = (SystemClock.elapsedRealtime() - captureStartMs) / 1000.0
                    if (elapsed <= totalSec + 0.5) {
                        callback.onCaptureProgress(min(elapsed, totalSec), totalSec, if (task.isDual) "الغالق مفتوح (DNG+JPEG)" else "الغالق مفتوح")
                    } else {
                        callback.onCaptureProgress(totalSec, totalSec, "معالجة RAW/حفظ البيانات...")
                    }
                }
                mainHandler.postDelayed(this, 250L)
            }
        }
        captureTickerRunnable = ticker
        mainHandler.postDelayed(ticker, 150L)

        val timeoutMs = task.virtualCount * ((task.clampedExpNs / 1_000_000L) + 4000L) + 35_000L
        val watchdog = Runnable {
            if (activeCapture?.id == task.id) finishCaptureWithError(task, "انتهت مهلة انتظار استجابة المستشعر.")
        }
        captureWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, timeoutMs)
    }

    private fun stopCaptureTimers() {
        captureTickerRunnable?.let { mainHandler.removeCallbacks(it) }
        captureWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        captureTickerRunnable = null; captureWatchdogRunnable = null
    }

    private fun clearPendingRaw() {
        synchronized(rawPairLock) {
            pendingRawImages.values.forEach { try { it.close() } catch (_: Throwable) {} }
            pendingRawImages.clear(); pendingRawResults.clear()
        }
    }

    private fun closeCameraBlocking() {
        isPreviewStreaming = false
        activeCapture = null; activeRawTask = null
        try { captureSession?.close() } catch (_: Throwable) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Throwable) {}
        cameraDevice = null
        previewSurface?.release(); previewSurface = null
        rawReader?.close(); jpegReader?.close()
        rawReader = null; jpegReader = null
    }

    private fun effectiveMaxExposureNs(): Long {
        val hi = expRangeNs.upper
        return if (maxFrameDurationNs >= expRangeNs.lower) min(hi, maxFrameDurationNs) else hi
    }

    private fun computeDngOrientation(): Int = when ((sensorOrientation + 360) % 360) {
        90 -> MediaExifInterface.ORIENTATION_ROTATE_90
        180 -> MediaExifInterface.ORIENTATION_ROTATE_180
        270 -> MediaExifInterface.ORIENTATION_ROTATE_270
        else -> MediaExifInterface.ORIENTATION_NORMAL
    }

    private fun computeJpegOrientation(): Int = sensorOrientation % 360

    fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val contentW: Float; val contentH: Float
        if (sensorOrientation == 90 || sensorOrientation == 270) {
            contentW = previewSize.height.toFloat(); contentH = previewSize.width.toFloat()
        } else {
            contentW = previewSize.width.toFloat(); contentH = previewSize.height.toFloat()
        }
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val contentAspect = contentW / contentH
        var scaleX = 1f; var scaleY = 1f
        if (viewAspect > contentAspect) scaleY = viewAspect / contentAspect else scaleX = contentAspect / viewAspect
        textureView.setTransform(Matrix().apply { setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f) })
    }

    private fun runLiveAnalysis() {
        val sampleW = if (preferredPreviewMaxW >= 1600) 240 else 160
        val sampleH = (sampleW * 3) / 4
        val bmp = try { textureView.getBitmap(sampleW, sampleH) } catch (_: Throwable) { null } ?: return
        try {
            val w = bmp.width; val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)

            if (analysisEnabled) {
                val rBins = IntArray(32); val gBins = IntArray(32); val bBins = IntArray(32); val lumaBins = IntArray(256)
                var clipped = 0; var samples = 0; var i = 0
                val stride = max(4, (pixels.size / 4800))
                while (i < pixels.size) {
                    val c = pixels[i]
                    val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                    rBins[r shr 3]++; gBins[g shr 3]++; bBins[b shr 3]++
                    lumaBins[(r * 77 + g * 150 + b * 29) shr 8]++
                    if (r >= 250 || g >= 250 || b >= 250) clipped++
                    samples++; i += stride
                }
                val half = samples / 2; var acc = 0; var medLum = 0
                for (bin in 0..255) { acc += lumaBins[bin]; if (acc >= half) { medLum = bin; break } }
                callback.onHistogram(rBins, gBins, bBins, medLum, if (samples > 0) (clipped * 100.0) / samples else 0.0)
            }

            if (loupeEnabled) {
                val z = loupeZoom.coerceIn(2, 12)
                val cropW = max(16, w / z); val cropH = max(12, h / z)
                val sx = ((loupeTargetX * w) - cropW / 2f).toInt().coerceIn(0, max(0, w - cropW))
                val sy = ((loupeTargetY * h) - cropH / 2f).toInt().coerceIn(0, max(0, h - cropH))
                val cropped = Bitmap.createBitmap(bmp, sx, sy, cropW, cropH)
                val scaled = Bitmap.createScaledBitmap(cropped, 120, 96, false)
                val mutable = if (focusPeakingEnabled && !scaled.isMutable) scaled.copy(Bitmap.Config.ARGB_8888, true) else scaled
                try {
                    val lw = mutable.width; val lh = mutable.height
                    val lPix = IntArray(lw * lh)
                    mutable.getPixels(lPix, 0, lw, 0, 0, lw, lh)
                    var score = 0.0; var count = 0
                    val grads = if (focusPeakingEnabled) IntArray(lw * lh) else null
                    var y = 1
                    while (y < lh - 1) {
                        var x = 1
                        while (x < lw - 1) {
                            val idx = y * lw + x
                            val c = lPix[idx]; val cR = lPix[idx + 1]; val cD = lPix[idx + lw]
                            val lum = ((c shr 16) and 0xFF) * 0.3 + ((c shr 8) and 0xFF) * 0.59 + (c and 0xFF) * 0.11
                            val lumR = ((cR shr 16) and 0xFF) * 0.3 + ((cR shr 8) and 0xFF) * 0.59 + (cR and 0xFF) * 0.11
                            val lumD = ((cD shr 16) and 0xFF) * 0.3 + ((cD shr 8) and 0xFF) * 0.59 + (cD and 0xFF) * 0.11
                            val g = abs(lum - lumR) + abs(lum - lumD)
                            if (grads != null) grads[idx] = g.toInt()
                            if ((x and 1) == 1 && (y and 1) == 1) { score += g; count++ }
                            x++
                        }
                        y++
                    }
                    val avgGrad = score / max(1, count)
                    if (grads != null) {
                        val thresh = max(26.0, avgGrad * 2.5).toInt()
                        val peakColor = Color.rgb(34, 211, 238)
                        for (idx in grads.indices) if (grads[idx] >= thresh) lPix[idx] = peakColor
                        mutable.setPixels(lPix, 0, lw, 0, 0, lw, lh)
                    }
                    val baos = ByteArrayOutputStream()
                    mutable.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    callback.onLoupeFrame("data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP), (avgGrad * 10.0).roundToInt())
                } finally {
                    if (mutable !== scaled) mutable.recycle()
                    scaled.recycle()
                    if (cropped !== bmp) cropped.recycle()
                }
            }
        } catch (_: Throwable) {
        } finally {
            bmp.recycle()
        }
    }

    private fun kelvinToRggb(kelvin: Int, userR: Float, userG: Float, userB: Float): RggbChannelVector {
        val temp = kelvin.coerceIn(2000, 10000) / 100.0
        val r: Double; val g: Double; val b: Double
        if (temp <= 66.0) {
            r = 255.0
            g = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            b = if (temp <= 19.0) 1.0 else (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
        } else {
            r = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            g = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            b = 255.0
        }
        return RggbChannelVector(
            ((g / r).toFloat() * userR).coerceIn(0.4f, 4.0f),
            userG.coerceIn(0.4f, 4.0f),
            userG.coerceIn(0.4f, 4.0f),
            ((g / b).toFloat() * userB).coerceIn(0.4f, 4.0f)
        )
    }

    private fun hwLevelToString(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN"
    }

    private fun emitInfo() {
        val json = getCurrentCameraInfoJson()
        mainHandler.post { callback.onCameraInfo(json) }
    }

    private fun emitState(state: String, message: String) {
        mainHandler.post { callback.onCameraState(state, message) }
    }
}
