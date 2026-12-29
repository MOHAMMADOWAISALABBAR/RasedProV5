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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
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
    }

    data class Params(
        val shutterSec: Double = 15.0,
        val iso: Int = 1600,
        val focusPercent: Float = 100f,
        val ev: Float = 0f,
        val wbKelvin: Int = 4200,
        val zoom: Float = 1f,
        val rGain: Float = 1f,
        val gGain: Float = 1f,
        val bGain: Float = 1f,
        val rawBypass: Boolean = false,
        val frameType: String = "LIGHT"
    )

    data class CaptureTask(
        val id: Long,
        val format: String,
        val filename: String,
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
        val dngThumb: Bitmap?,
        val previewDataUrl: String
    )

    data class RawStats(
        val minVal: Int,
        val maxVal: Int,
        val medianVal: Int,
        val clipPct: Double,
        val blackPct: Double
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
    private var availableNrModes: IntArray = intArrayOf()
    private var availableEdgeModes: IntArray = intArrayOf()
    private var availableHotPixelModes: IntArray = intArrayOf()
    private var availableVideoStabModes: IntArray = intArrayOf()
    private var availableOisModes: IntArray = intArrayOf()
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

    private val rawPairLock = Any()
    private val pendingRawImages = ConcurrentHashMap<Long, Image>()
    private val pendingRawResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private var activeRawTask: CaptureTask? = null

    @Volatile
    private var lastStillResult: TotalCaptureResult? = null

    @Volatile
    var analysisEnabled = true

    @Volatile
    var loupeEnabled = false

    @Volatile
    var loupeZoom = 4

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
            if (isPreviewStreaming && activeCapture == null) {
                applyPreviewRepeating()
            }
        }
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
                val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val maxSec = if (exp != null) exp.upper / 1_000_000_000.0 else 0.0
                val obj = JSONObject().apply {
                    put("id", id)
                    put("facing", facing)
                    put(
                        "label",
                        "عدسة #$id ($facingLabel ${if (focalStr.isNotEmpty()) focalStr else ""}${if (hasRaw) " • RAW DNG" else ""}${if (maxSec > 0) " • ${"%.1f".format(maxSec)}s" else ""})"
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
            if (textureView.isAvailable) {
                openInternal(targetId)
            } else {
                emitState("opening", "جاري تهيئة سطح العرض للكاميرا #$targetId...")
            }
        }
    }

    fun stopCamera() {
        isOpenRequested = false
        isPreviewStreaming = false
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
            if (isPreviewStreaming && activeCapture == null) {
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
            task.dngThumb?.recycle()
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
        az: Double,
        alt: Double,
        roll: Double,
        ra: String,
        dec: String
    ) {
        params = overrideParams
        // Capture a tiny preview thumbnail on the UI thread cleanly before stopping preview
        mainHandler.post {
            var thumbBmp: Bitmap? = null
            var previewUrl = ""
            if (textureView.isAvailable) {
                try {
                    val shot = textureView.getBitmap(256, 192)
                    if (shot != null) {
                        thumbBmp = shot
                        val baos = ByteArrayOutputStream()
                        shot.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                        previewUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    }
                } catch (_: Throwable) {
                }
            }
            cameraHandler?.post {
                submitStillCapture(format, filename, frameType, overrideParams, az, alt, roll, ra, dec, thumbBmp, previewUrl)
            }
        }
    }

    private fun submitStillCapture(
        format: String,
        filename: String,
        frameType: String,
        overrideParams: Params,
        az: Double,
        alt: Double,
        roll: Double,
        ra: String,
        dec: String,
        thumbBmp: Bitmap?,
        previewUrl: String
    ) {
        val session = captureSession
        val device = cameraDevice
        val chars = currentChars
        if (session == null || device == null || chars == null) {
            thumbBmp?.recycle()
            emitCaptureError(filename, "شغّل الكاميرا الحقيقية أولاً قبل الالتقاط.")
            return
        }
        if (activeCapture != null) {
            thumbBmp?.recycle()
            emitCaptureError(filename, "يوجد تعريض آخر قيد التنفيذ حالياً.")
            return
        }

        val wantsDng = format.equals("dng", ignoreCase = true)
        val useRaw = wantsDng && supportsRaw && rawReader != null
        val effectiveFormat = if (wantsDng && !useRaw) "tiff" else format.lowercase()

        val evMul = if (overrideParams.ev != 0f) 2.0.pow(overrideParams.ev.toDouble()) else 1.0
        val effectiveSec = overrideParams.shutterSec * evMul
        val requestedNs = (effectiveSec * 1_000_000_000.0).toLong().coerceAtLeast(1_000L)
        val clampedExpNs = requestedNs.coerceIn(expRangeNs.lower, effectiveMaxExposureNs())
        val clampedIso = overrideParams.iso.coerceIn(isoRange.lower, isoRange.upper)

        val task = CaptureTask(
            id = captureSeq.incrementAndGet(),
            format = effectiveFormat,
            filename = if (wantsDng && !useRaw) filename.replace(Regex("\\.dng$", RegexOption.IGNORE_CASE), ".tiff") else filename,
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
            dngThumb = if (useRaw) thumbBmp else { thumbBmp?.recycle(); null },
            previewDataUrl = previewUrl
        )

        activeCapture = task
        if (useRaw) {
            clearPendingRaw()
            activeRawTask = task
        }
        captureStartMs = SystemClock.elapsedRealtime()
        startCaptureTimers(task)

        try {
            val request = buildStillRequest(device, task)
            if (clampedExpNs >= 500_000_000L) {
                try {
                    session.stopRepeating()
                } catch (_: Throwable) {
                }
                isPreviewStreaming = false
            }
            session.capture(
                request,
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureStarted(
                        s: CameraCaptureSession,
                        r: CaptureRequest,
                        timestamp: Long,
                        frameNumber: Long
                    ) {
                        mainHandler.post {
                            callback.onCaptureProgress(
                                0.0,
                                clampedExpNs / 1_000_000_000.0,
                                "فتح الغالق"
                            )
                        }
                    }

                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        r: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let {
                            lastColorTransform = it
                        }
                        if (task.isRaw) {
                            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: -1L
                            synchronized(rawPairLock) {
                                pendingRawResults[ts] = result
                            }
                            tryPairAndSaveRaw(ts)
                        } else {
                            lastStillResult = result
                        }
                        if (isOpenRequested && activeCapture?.id == task.id && clampedExpNs >= 500_000_000L) {
                            mainHandler.post {
                                callback.onCaptureProgress(
                                    clampedExpNs / 1_000_000_000.0,
                                    clampedExpNs / 1_000_000_000.0,
                                    "حفظ الملف..."
                                )
                            }
                        }
                    }

                    override fun onCaptureFailed(
                        s: CameraCaptureSession,
                        r: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        if (activeCapture?.id == task.id) {
                            finishCaptureWithError(task, "فشل الالتقاط في Camera2 (رمز ${failure.reason})")
                        }
                    }
                },
                cameraHandler
            )
        } catch (t: Throwable) {
            finishCaptureWithError(task, "خطأ Camera2: ${t.message ?: t::class.java.simpleName}")
        }
    }

    private fun chooseCameraId(requestedId: String?): String? {
        val ids = try {
            cameraManager.cameraIdList
        } catch (_: Throwable) {
            return null
        }
        if (ids.isEmpty()) return null
        if (!requestedId.isNullOrEmpty() && ids.contains(requestedId)) return requestedId
        var fallbackBack: String? = null
        for (id in ids) {
            try {
                val c = cameraManager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    if (fallbackBack == null) fallbackBack = id
                    val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
                    val rawSizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        ?.getOutputSizes(ImageFormat.RAW_SENSOR)
                    if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) && !rawSizes.isNullOrEmpty()) {
                        return id
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return fallbackBack ?: ids[0]
    }

    @SuppressLint("MissingPermission")
    private fun openInternal(cameraId: String?) {
        val id = chooseCameraId(cameraId) ?: run {
            emitState("error", "لا توجد كاميرا متاحة.")
            return
        }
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

        expRangeNs = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(100_000L, 1_000_000_000L)
        isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: Range(100, 3200)
        maxFrameDurationNs = c.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L
        minFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        lensFacing = c.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
        activeArraySize = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        maxZoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper
                ?: (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
        } else {
            c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        }

        focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        apertureF = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f

        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixArr = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        if (phys != null && phys.width > 0f && phys.height > 0f) {
            physWidthMm = phys.width
            physHeightMm = phys.height
            if (focalLengthMm > 0f) {
                val diagMm = hypot(physWidthMm.toDouble(), physHeightMm.toDouble())
                val cropFactor = 43.2666 / diagMm
                eqFocal35mm = (focalLengthMm * cropFactor).toFloat()
                fovHDeg = Math.toDegrees(2.0 * atan((physWidthMm / (2.0 * focalLengthMm)))).toFloat()
                fovVDeg = Math.toDegrees(2.0 * atan((physHeightMm / (2.0 * focalLengthMm)))).toFloat()
            }
        }
        if (pixArr != null && pixArr.width > 0 && pixArr.height > 0) {
            pixelArrayW = pixArr.width
            pixelArrayH = pixArr.height
            if (physWidthMm > 0f) {
                pixelPitchUm = (physWidthMm * 1000f) / pixelArrayW.toFloat()
            }
        }

        whiteLevel = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val blp = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        if (blp != null) {
            val arr = IntArray(4)
            blp.copyTo(arr, 0)
            blackLevelAvg = (arr[0] + arr[1] + arr[2] + arr[3]) / 4
        } else {
            blackLevelAvg = 0
        }

        availableNrModes = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        availableEdgeModes = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        availableHotPixelModes = c.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: intArrayOf()
        availableVideoStabModes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        availableOisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
        aeCompRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        aeCompStepFloat = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1f

        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        rawSize = rawSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() }
        supportsRaw = hasRawCap && rawSize != null

        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
        jpegSize = jpegSizes?.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1920, 1440)

        val targetRatio = (rawSize ?: jpegSize).let { it.width.toDouble() / it.height.toDouble() }
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: arrayOf(Size(1280, 960))
        previewSize = choosePreviewSize(previewSizes, targetRatio)
    }

    private fun choosePreviewSize(sizes: Array<Size>, targetRatio: Double): Size {
        val ratioMatches = sizes.filter {
            val r = it.width.toDouble() / it.height.toDouble()
            abs(r - targetRatio) < 0.06 && it.width in 640..1440 && it.height in 480..1088
        }
        if (ratioMatches.isNotEmpty()) {
            return ratioMatches.minByOrNull { abs(it.width - 1280) } ?: ratioMatches.first()
        }
        return sizes.filter { it.width <= 1440 && it.height <= 1088 }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: sizes.first()
    }

    private fun createSessionInternal(includeRaw: Boolean) {
        val device = cameraDevice ?: return
        val st = textureView.surfaceTexture ?: run {
            mainHandler.post {
                if (textureView.isAvailable) {
                    cameraHandler?.post { createSessionInternal(includeRaw) }
                }
            }
            return
        }

        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null
        previewSurface?.release()
        rawReader?.close()
        jpegReader?.close()
        rawReader = null
        jpegReader = null

        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val pSurface = Surface(st)
        previewSurface = pSurface

        val jReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
        jReader.setOnImageAvailableListener({ reader ->
            val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
            val task = activeCapture
            if (task == null || task.isRaw) {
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
            restartPreviewAfterCapture()
            saveHandler?.post { saveProcessedImage(task, bytes, result) }
        }, cameraHandler)
        jpegReader = jReader

        val surfaces = mutableListOf(pSurface, jReader.surface)

        if (includeRaw && rawSize != null) {
            val rSize = rawSize!!
            val rReader = ImageReader.newInstance(rSize.width, rSize.height, ImageFormat.RAW_SENSOR, 2)
            rReader.setOnImageAvailableListener({ reader ->
                val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                val task = activeRawTask
                if (task == null) {
                    img.close()
                    return@setOnImageAvailableListener
                }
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
                if (cameraDevice !== device) {
                    session.close()
                    return
                }
                captureSession = session
                supportsRaw = includeRaw && rawReader != null
                emitInfo()
                applyPreviewRepeating()
                emitState(
                    "streaming",
                    "بث Camera2 حقيقي ${previewSize.width}×${previewSize.height} • ${if (supportsRaw) "RAW ${rawSize?.width}×${rawSize?.height}" else "JPEG ${jpegSize.width}×${jpegSize.height}"}"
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
                device.createCaptureSession(
                    SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, executor, sessionCallback)
                )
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
                    // Boost framing visibility up to 0.5s & ISO 6400 ONLY for preview (still shot keeps exact user values)
                    val boostCapNs = min(effectiveMaxExposureNs(), 500_000_000L)
                    previewExpNs = max(requestedNs, 333_333_333L).coerceIn(expRangeNs.lower, max(expRangeNs.lower, boostCapNs))
                    previewIso = max(params.iso, 6400).coerceIn(isoRange.lower, isoRange.upper)
                } else {
                    val previewCapNs = min(effectiveMaxExposureNs(), 250_000_000L)
                    previewExpNs = requestedNs.coerceIn(expRangeNs.lower, max(expRangeNs.lower, previewCapNs))
                    previewIso = params.iso.coerceIn(isoRange.lower, isoRange.upper)
                }

                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, previewExpNs)
                val frameDur = max(previewExpNs, 33_333_333L).let {
                    if (maxFrameDurationNs > 0L) min(it, maxFrameDurationNs) else it
                }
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
                    override fun onCaptureCompleted(
                        s: CameraCaptureSession,
                        r: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let {
                            lastColorTransform = it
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
        builder.addTarget(if (task.isRaw) rawReader!!.surface else jpegReader!!.surface)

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
        }

        applyFocusAndWbAndZoom(builder, forStill = true)
        applyAstroProcessingModes(builder, task.frameType, isPreview = false)

        if (!task.isRaw) {
            builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            builder.set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())
        }
        return builder.build()
    }

    private fun applyFocusAndWbAndZoom(builder: CaptureRequest.Builder, forStill: Boolean) {
        if (minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            val dist = if (params.focusPercent >= 98f) 0f else ((100f - params.focusPercent) / 100f) * minFocusDistance
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, dist.coerceIn(0f, minFocusDistance))
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        }

        val savedCcm = lastColorTransform
        if (params.rawBypass || !supportsManualPostProc || savedCcm == null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, savedCcm)
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(params.wbKelvin, params.rGain, params.gGain, params.bGain))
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

    private fun applyAstroProcessingModes(
        builder: CaptureRequest.Builder,
        frameType: String,
        isPreview: Boolean
    ) {
        if (!isPreview) {
            when {
                availableNrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) ->
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                availableNrModes.contains(CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL) ->
                    builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
            }
            if (availableEdgeModes.contains(CaptureRequest.EDGE_MODE_OFF)) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
            if ((frameType == "DARK" || frameType == "BIAS") &&
                availableHotPixelModes.contains(CaptureRequest.HOT_PIXEL_MODE_OFF)
            ) {
                builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_OFF)
            }
        }
        if (availableVideoStabModes.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        }
        if (availableOisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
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
            task.dngThumb?.recycle()
            finishCaptureWithError(task, "تعذر قراءة خصائص المستشعر.")
            return
        }
        restartPreviewAfterCapture()
        saveHandler?.post { saveRawDng(task, chars, img, result) }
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
            val bins = IntArray(256)
            var minV = Int.MAX_VALUE
            var maxV = 0
            var clipped = 0
            var black = 0
            var count = 0
            var i = 0
            while (i < totalShorts) {
                val pos = i * pixelStride
                if (pos + 1 >= buf.limit()) break
                val v = buf.getShort(pos).toInt() and 0xFFFF
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                if (v >= clipThreshold) clipped++
                if (v <= bl) black++
                bins[((v * 255) / wl).coerceIn(0, 255)]++
                count++
                i += step
            }
            if (count == 0) return null
            val half = count / 2
            var acc = 0
            var medBin = 0
            for (b in 0..255) {
                acc += bins[b]
                if (acc >= half) {
                    medBin = b
                    break
                }
            }
            val medVal = (medBin * wl) / 255
            RawStats(
                minVal = minV,
                maxVal = maxV,
                medianVal = medVal,
                clipPct = (clipped * 100.0) / count,
                blackPct = (black * 100.0) / count
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveRawDng(
        task: CaptureTask,
        chars: CameraCharacteristics,
        image: Image,
        result: TotalCaptureResult
    ) {
        try {
            val actualExpNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs
            val actualIso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso
            val actualExpSec = actualExpNs / 1_000_000_000.0
            val loc = locationProvider()
            val stats = computeRawStats(image)
            val statsDesc = if (stats != null) {
                "|rawMed=${stats.medianVal}|clip=${"%.2f".format(stats.clipPct)}%"
            } else ""
            val desc = "RasedProV6|${task.frameType}|exp=${"%.4f".format(actualExpSec)}s|ISO=$actualIso|WB=${task.params.wbKelvin}K|Az=${"%.1f".format(task.az)}|Alt=${"%.1f".format(task.alt)}|RA=${task.ra}|Dec=${task.dec}$statsDesc"

            val saved = AstroStorageHelper.saveStreamToMediaStore(
                context = context,
                filename = task.filename,
                mimeType = "image/x-adobe-dng",
                subfolder = task.frameType,
                preferDownloads = false
            ) { out ->
                val creator = DngCreator(chars, result)
                try {
                    creator.setOrientation(computeDngOrientation())
                    if (loc != null) creator.setLocation(loc)
                    creator.setDescription(desc)
                    task.dngThumb?.let { thumb ->
                        try {
                            creator.setThumbnail(thumb)
                        } catch (_: Throwable) {
                        }
                    }
                    creator.writeImage(out, image)
                } finally {
                    creator.close()
                }
            }

            finishCaptureResult(task, saved, actualExpSec, actualIso, "DNG", stats, task.previewDataUrl)
        } catch (t: Throwable) {
            finishCaptureWithError(task, "فشل حفظ DNG: ${t.message ?: t::class.java.simpleName}")
        } finally {
            task.dngThumb?.recycle()
            try {
                image.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun saveProcessedImage(
        task: CaptureTask,
        jpegBytes: ByteArray,
        result: TotalCaptureResult?
    ) {
        try {
            val actualExpNs = result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: task.clampedExpNs
            val actualIso = result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: task.clampedIso
            val actualExpSec = actualExpNs / 1_000_000_000.0
            val loc = locationProvider()
            val comment = "RasedProV6|${task.frameType}|exp=${"%.4f".format(actualExpSec)}s|ISO=$actualIso|WB=${task.params.wbKelvin}K|Az=${"%.1f".format(task.az)}|Alt=${"%.1f".format(task.alt)}|RA=${task.ra}|Dec=${task.dec}"

            var previewDataUrl = task.previewDataUrl
            val saved = when (task.format) {
                "tiff" -> {
                    val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                        ?: throw IllegalStateException("فشل فك تشفير الإطار لتحويله إلى TIFF")
                    previewDataUrl = makeCompactPreviewDataUrl(decoded)
                    val needsGain = !task.params.rawBypass &&
                        (abs(task.params.rGain - 1f) > 0.01f ||
                            abs(task.params.gGain - 1f) > 0.01f ||
                            abs(task.params.bGain - 1f) > 0.01f)
                    val processed = if (needsGain) {
                        AstroStorageHelper.applyRgbGainsRowByRow(decoded, task.params.rGain, task.params.gGain, task.params.bGain)
                    } else decoded
                    try {
                        AstroStorageHelper.saveStreamToMediaStore(
                            context = context,
                            filename = task.filename,
                            mimeType = "image/tiff",
                            subfolder = task.frameType,
                            preferDownloads = false
                        ) { out -> AstroStorageHelper.writeTiff24FromBitmap(processed, out) }
                    } finally {
                        if (processed !== decoded) processed.recycle()
                        decoded.recycle()
                    }
                }

                "png" -> {
                    val decoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
                        ?: throw IllegalStateException("فشل فك تشفير الإطار لتحويله إلى PNG")
                    previewDataUrl = makeCompactPreviewDataUrl(decoded)
                    val needsGain = !task.params.rawBypass &&
                        (abs(task.params.rGain - 1f) > 0.01f ||
                            abs(task.params.gGain - 1f) > 0.01f ||
                            abs(task.params.bGain - 1f) > 0.01f)
                    val processed = if (needsGain) {
                        AstroStorageHelper.applyRgbGainsRowByRow(decoded, task.params.rGain, task.params.gGain, task.params.bGain)
                    } else decoded
                    try {
                        AstroStorageHelper.saveStreamToMediaStore(
                            context = context,
                            filename = task.filename,
                            mimeType = "image/png",
                            subfolder = task.frameType,
                            preferDownloads = false
                        ) { out -> processed.compress(Bitmap.CompressFormat.PNG, 100, out) }
                    } finally {
                        if (processed !== decoded) processed.recycle()
                        decoded.recycle()
                    }
                }

                else -> {
                    try {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)?.let { small ->
                            previewDataUrl = makeCompactPreviewDataUrl(small)
                            small.recycle()
                        }
                    } catch (_: Throwable) {
                    }
                    val withExif = AstroStorageHelper.attachJpegExif(
                        context, jpegBytes, actualExpSec, actualIso, focalLengthMm, comment, loc
                    )
                    AstroStorageHelper.saveStreamToMediaStore(
                        context = context,
                        filename = task.filename,
                        mimeType = "image/jpeg",
                        subfolder = task.frameType,
                        preferDownloads = false
                    ) { out -> out.write(withExif) }
                }
            }
            finishCaptureResult(task, saved, actualExpSec, actualIso, task.format.uppercase(), null, previewDataUrl)
        } catch (t: Throwable) {
            finishCaptureWithError(task, "فشل حفظ الصورة: ${t.message ?: t::class.java.simpleName}")
        }
    }

    private fun makeCompactPreviewDataUrl(bitmap: Bitmap): String {
        return try {
            val maxDim = 480
            val w = bitmap.width
            val h = bitmap.height
            val scale = if (w >= h) maxDim.toFloat() / w else maxDim.toFloat() / h
            val tw = max(1, (w * min(1f, scale)).roundToInt())
            val th = max(1, (h * min(1f, scale)).roundToInt())
            val scaled = if (tw != w || th != h) Bitmap.createScaledBitmap(bitmap, tw, th, true) else bitmap
            try {
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, baos)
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

    private fun finishCaptureResult(
        task: CaptureTask,
        saved: AstroStorageHelper.SavedFile,
        actualExpSec: Double,
        actualIso: Int,
        formatLabel: String,
        rawStats: RawStats?,
        previewDataUrl: String
    ) {
        if (activeCapture?.id == task.id) {
            activeCapture = null
            stopCaptureTimers()
        }
        val obj = JSONObject().apply {
            put("success", saved.success)
            put("filename", task.filename)
            put("path", saved.displayPath)
            put("uri", saved.uriString)
            put("format", formatLabel)
            put("bytes", saved.bytesWritten)
            put("actualExposureSec", actualExpSec)
            put("requestedExposureSec", task.requestedExpNs / 1_000_000_000.0)
            put("actualIso", actualIso)
            put("previewDataUrl", previewDataUrl)
            put("error", saved.error ?: "")
            if (rawStats != null) {
                put("rawMin", rawStats.minVal)
                put("rawMax", rawStats.maxVal)
                put("rawMedian", rawStats.medianVal)
                put("rawClipPct", rawStats.clipPct)
                put("rawBlackPct", rawStats.blackPct)
            }
        }
        mainHandler.post { callback.onCaptureComplete(obj.toString()) }
    }

    private fun finishCaptureWithError(task: CaptureTask, message: String) {
        task.dngThumb?.recycle()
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
                val elapsed = (SystemClock.elapsedRealtime() - captureStartMs) / 1000.0
                if (elapsed <= totalSec + 0.5) {
                    callback.onCaptureProgress(min(elapsed, totalSec), totalSec, "الغالق مفتوح")
                } else {
                    callback.onCaptureProgress(totalSec, totalSec, "استلام وحفظ البيانات...")
                }
                mainHandler.postDelayed(this, 250L)
            }
        }
        captureTickerRunnable = ticker
        mainHandler.postDelayed(ticker, 150L)

        val timeoutMs = (task.clampedExpNs / 1_000_000L) + 30_000L
        val watchdog = Runnable {
            if (activeCapture?.id == task.id) {
                finishCaptureWithError(task, "انتهت مهلة انتظار استجابة المستشعر.")
            }
        }
        captureWatchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, timeoutMs)
    }

    private fun stopCaptureTimers() {
        captureTickerRunnable?.let { mainHandler.removeCallbacks(it) }
        captureWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        captureTickerRunnable = null
        captureWatchdogRunnable = null
    }

    private fun clearPendingRaw() {
        synchronized(rawPairLock) {
            pendingRawImages.values.forEach { img ->
                try {
                    img.close()
                } catch (_: Throwable) {
                }
            }
            pendingRawImages.clear()
            pendingRawResults.clear()
        }
    }

    private fun closeCameraBlocking() {
        isPreviewStreaming = false
        activeCapture?.dngThumb?.recycle()
        activeCapture = null
        activeRawTask = null
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
        previewSurface?.release()
        previewSurface = null
        rawReader?.close()
        rawReader = null
        jpegReader?.close()
        jpegReader = null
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
        val contentW: Float
        val contentH: Float
        if (sensorOrientation == 90 || sensorOrientation == 270) {
            contentW = previewSize.height.toFloat()
            contentH = previewSize.width.toFloat()
        } else {
            contentW = previewSize.width.toFloat()
            contentH = previewSize.height.toFloat()
        }
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val contentAspect = contentW / contentH
        var scaleX = 1f
        var scaleY = 1f
        if (viewAspect > contentAspect) scaleY = viewAspect / contentAspect
        else scaleX = contentAspect / viewAspect
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewWidth / 2f, viewHeight / 2f)
        textureView.setTransform(matrix)
    }

    private fun runLiveAnalysis() {
        val bmp = try {
            textureView.getBitmap(160, 120)
        } catch (_: Throwable) {
            null
        } ?: return

        try {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)

            if (analysisEnabled) {
                val rBins = IntArray(32)
                val gBins = IntArray(32)
                val bBins = IntArray(32)
                val lumaBins = IntArray(256)
                var clipped = 0
                var samples = 0
                var i = 0
                while (i < pixels.size) {
                    val c = pixels[i]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    rBins[r shr 3]++
                    gBins[g shr 3]++
                    bBins[b shr 3]++
                    val lum = (r * 77 + g * 150 + b * 29) shr 8
                    lumaBins[lum]++
                    if (r >= 250 || g >= 250 || b >= 250) clipped++
                    samples++
                    i += 4
                }
                val half = samples / 2
                var acc = 0
                var medLum = 0
                for (bin in 0..255) {
                    acc += lumaBins[bin]
                    if (acc >= half) {
                        medLum = bin
                        break
                    }
                }
                val clipPct = if (samples > 0) (clipped * 100.0) / samples else 0.0
                callback.onHistogram(rBins, gBins, bBins, medLum, clipPct)
            }

            if (loupeEnabled) {
                val z = loupeZoom.coerceIn(2, 12)
                val cropW = max(12, w / z)
                val cropH = max(10, h / z)
                val sx = (w - cropW) / 2
                val sy = (h - cropH) / 2
                val cropped = Bitmap.createBitmap(bmp, sx, sy, cropW, cropH)
                val scaled = Bitmap.createScaledBitmap(cropped, 120, 96, false)
                val mutable = if (focusPeakingEnabled && !scaled.isMutable) {
                    scaled.copy(Bitmap.Config.ARGB_8888, true)
                } else scaled
                try {
                    val lw = mutable.width
                    val lh = mutable.height
                    val lPix = IntArray(lw * lh)
                    mutable.getPixels(lPix, 0, lw, 0, 0, lw, lh)
                    var score = 0.0
                    var count = 0
                    val grads = if (focusPeakingEnabled) IntArray(lw * lh) else null
                    var y = 1
                    while (y < lh - 1) {
                        var x = 1
                        while (x < lw - 1) {
                            val idx = y * lw + x
                            val c = lPix[idx]
                            val cR = lPix[idx + 1]
                            val cD = lPix[idx + lw]
                            val lum = ((c shr 16) and 0xFF) * 0.3 + ((c shr 8) and 0xFF) * 0.59 + (c and 0xFF) * 0.11
                            val lumR = ((cR shr 16) and 0xFF) * 0.3 + ((cR shr 8) and 0xFF) * 0.59 + (cR and 0xFF) * 0.11
                            val lumD = ((cD shr 16) and 0xFF) * 0.3 + ((cD shr 8) and 0xFF) * 0.59 + (cD and 0xFF) * 0.11
                            val g = abs(lum - lumR) + abs(lum - lumD)
                            if (grads != null) grads[idx] = g.toInt()
                            if ((x and 1) == 1 && (y and 1) == 1) {
                                score += g
                                count++
                            }
                            x++
                        }
                        y++
                    }
                    val avgGrad = score / max(1, count)
                    if (grads != null) {
                        val thresh = max(26.0, avgGrad * 2.5).toInt()
                        val peakColor = Color.rgb(34, 211, 238)
                        for (idx in grads.indices) {
                            if (grads[idx] >= thresh) {
                                lPix[idx] = peakColor
                            }
                        }
                        mutable.setPixels(lPix, 0, lw, 0, 0, lw, lh)
                    }
                    val sharp = (avgGrad * 10.0).roundToInt()
                    val baos = ByteArrayOutputStream()
                    mutable.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                    val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                    callback.onLoupeFrame("data:image/jpeg;base64,$b64", sharp)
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
        val r: Double
        val g: Double
        val b: Double
        if (temp <= 66.0) {
            r = 255.0
            g = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            b = if (temp <= 19.0) 1.0 else (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
        } else {
            r = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            g = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            b = 255.0
        }
        val rGain = ((g / r).toFloat() * userR).coerceIn(0.4f, 4.0f)
        val gGain = userG.coerceIn(0.4f, 4.0f)
        val bGain = ((g / b).toFloat() * userB).coerceIn(0.4f, 4.0f)
        return RggbChannelVector(rGain, gGain, gGain, bGain)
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
