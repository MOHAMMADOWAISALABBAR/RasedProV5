package com.rasedpro.astro

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONObject

class NativeCamera2Bridge(
    private val activity: MainActivity,
    private val cameraEngine: AstroCamera2Engine,
    private val sensorManager: AstroSensorManager
) {

    @JavascriptInterface
    fun isNativeApk(): Boolean = true

    @JavascriptInterface
    fun getDeviceInfoJson(): String {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("androidRelease", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("totalRamGb", "%.2f".format(mi.totalMem / (1024.0 * 1024.0 * 1024.0)))
            put("availRamGb", "%.2f".format(mi.availMem / (1024.0 * 1024.0 * 1024.0)))
            put("appVersion", "5.0.0")
            put("saveFolder", "Pictures/RasedProV5")
            put("logsFolder", "Downloads/RasedProV5/Logs")
            put("declinationDeg", sensorManager.getDeclinationDeg())
            put("magAccuracy", sensorManager.getMagAccuracy())
        }.toString()
    }

    @JavascriptInterface
    fun getCameraInfoJson(): String = cameraEngine.getCurrentCameraInfoJson()

    @JavascriptInterface
    fun hasPermissions(): String = activity.getPermissionsStatusJson()

    @JavascriptInterface
    fun requestAllPermissions() {
        activity.runOnUiThread {
            activity.requestAllAppPermissions()
        }
    }

    @JavascriptInterface
    fun startCamera(cameraId: String) {
        activity.runOnUiThread {
            activity.startNativeCamera(cameraId.ifBlank { null })
        }
    }

    @JavascriptInterface
    fun stopCamera() {
        activity.runOnUiThread {
            cameraEngine.stopCamera()
            activity.setPreviewBoxVisible(false)
        }
    }

    @JavascriptInterface
    fun setParams(json: String) {
        try {
            val o = JSONObject(json)
            val p = AstroCamera2Engine.Params(
                shutterSec = o.optDouble("shutterSec", 15.0),
                iso = o.optInt("iso", 1600),
                focusPercent = o.optDouble("focus", 100.0).toFloat(),
                ev = o.optDouble("ev", 0.0).toFloat(),
                wbKelvin = o.optInt("wbKelvin", 4200),
                zoom = o.optDouble("zoom", 1.0).toFloat(),
                rGain = o.optDouble("rGain", 1.0).toFloat(),
                gGain = o.optDouble("gGain", 1.0).toFloat(),
                bGain = o.optDouble("bGain", 1.0).toFloat(),
                rawBypass = o.optBoolean("rawBypass", false),
                frameType = o.optString("frameType", "LIGHT")
            )
            cameraEngine.updateParams(p)
        } catch (_: Throwable) {
        }
    }

    @JavascriptInterface
    fun captureFrame(json: String) {
        try {
            val o = JSONObject(json)
            val p = AstroCamera2Engine.Params(
                shutterSec = o.optDouble("shutterSec", 15.0),
                iso = o.optInt("iso", 1600),
                focusPercent = o.optDouble("focus", 100.0).toFloat(),
                ev = o.optDouble("ev", 0.0).toFloat(),
                wbKelvin = o.optInt("wbKelvin", 4200),
                zoom = o.optDouble("zoom", 1.0).toFloat(),
                rGain = o.optDouble("rGain", 1.0).toFloat(),
                gGain = o.optDouble("gGain", 1.0).toFloat(),
                bGain = o.optDouble("bGain", 1.0).toFloat(),
                rawBypass = o.optBoolean("rawBypass", false),
                frameType = o.optString("frameType", "LIGHT")
            )
            cameraEngine.captureFrame(
                format = o.optString("format", "dng"),
                filename = o.optString("filename", "LIGHT_${System.currentTimeMillis()}.dng"),
                frameType = o.optString("frameType", "LIGHT"),
                overrideParams = p,
                az = o.optDouble("az", 0.0),
                alt = o.optDouble("alt", 0.0),
                roll = o.optDouble("roll", 0.0),
                ra = o.optString("ra", "--"),
                dec = o.optString("dec", "--")
            )
        } catch (t: Throwable) {
            activity.evalJs(
                "window.onNativeCaptureComplete && window.onNativeCaptureComplete(${
                    JSONObject.quote(
                        JSONObject().apply {
                            put("success", false)
                            put("error", t.message ?: "خطأ قراءة إعدادات الالتقاط")
                        }.toString()
                    )
                });"
            )
        }
    }

    @JavascriptInterface
    fun captureRawDng(filename: String) {
        // Backward compatibility with the original V5 HTML call site
        val req = JSONObject().apply {
            put("format", "dng")
            put("filename", filename)
            put("frameType", filename.substringBefore("_", "LIGHT"))
        }
        captureFrame(req.toString())
    }

    @JavascriptInterface
    fun cancelCapture() {
        cameraEngine.cancelCapture()
    }

    @JavascriptInterface
    fun updatePreviewRect(
        leftCss: Double,
        topCss: Double,
        widthCss: Double,
        heightCss: Double,
        dpr: Double,
        visible: Boolean
    ) {
        activity.runOnUiThread {
            activity.updatePreviewBounds(leftCss, topCss, widthCss, heightCss, dpr, visible)
        }
    }

    @JavascriptInterface
    fun setNightRedBackground(enabled: Boolean) {
        activity.runOnUiThread {
            activity.setNightRedTheme(enabled)
        }
    }

    @JavascriptInterface
    fun setKeepScreenOn(enabled: Boolean) {
        activity.runOnUiThread {
            activity.setKeepScreenOn(enabled)
        }
    }

    @JavascriptInterface
    fun setWakeLock(hold: Boolean) {
        activity.runOnUiThread {
            activity.setWakeLockHeld(hold)
        }
    }

    @JavascriptInterface
    fun requestGpsUpdate() {
        activity.runOnUiThread {
            activity.requestGpsOrPermission()
        }
    }

    @JavascriptInterface
    fun setManualLocation(lat: Double, lon: Double) {
        sensorManager.setManualLocation(lat, lon)
    }

    @JavascriptInterface
    fun setLoupeEnabled(enabled: Boolean, zoom: Int) {
        cameraEngine.loupeEnabled = enabled
        cameraEngine.loupeZoom = zoom
    }

    @JavascriptInterface
    fun setAnalysisEnabled(enabled: Boolean) {
        cameraEngine.analysisEnabled = enabled
    }

    @JavascriptInterface
    fun saveBase64File(
        filename: String,
        mimeType: String,
        base64Data: String,
        subfolder: String,
        useDownloads: Boolean
    ): String {
        return try {
            val clean = if (base64Data.contains(",")) base64Data.substringAfter(",") else base64Data
            val bytes = Base64.decode(clean, Base64.DEFAULT)
            val saved = AstroStorageHelper.saveStreamToMediaStore(
                context = activity,
                filename = filename,
                mimeType = mimeType,
                subfolder = subfolder,
                preferDownloads = useDownloads
            ) { out -> out.write(bytes) }
            JSONObject().apply {
                put("success", saved.success)
                put("path", saved.displayPath)
                put("uri", saved.uriString)
                put("bytes", saved.bytesWritten)
                put("error", saved.error ?: "")
            }.toString()
        } catch (t: Throwable) {
            JSONObject().apply {
                put("success", false)
                put("error", t.message ?: "Save failed")
            }.toString()
        }
    }
}
