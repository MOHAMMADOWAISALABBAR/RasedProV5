package com.rasedpro.astro

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.webkit.JavascriptInterface
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

class NativeCamera2Bridge(
    private val activity: MainActivity,
    private val cameraEngine: AstroCamera2Engine,
    private val sensorManager: AstroSensorManager
) {

    @JavascriptInterface
    fun isNativeApk(): Boolean = true

    private fun isRedmiOrXiaomi(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        val md = Build.MODEL.lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") || md.contains("redmi") || md.contains("2409") || md.contains("2411")
    }

    @JavascriptInterface
    fun getDeviceInfoJson(): String {
        val am = activity.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return JSONObject().apply {
            put("manufacturer", Build.MANUFACTURER)
            put("model", Build.MODEL)
            put("isRedmi", isRedmiOrXiaomi())
            put("androidRelease", Build.VERSION.RELEASE)
            put("sdkInt", Build.VERSION.SDK_INT)
            put("totalRamGb", "%.2f".format(mi.totalMem / (1024.0 * 1024.0 * 1024.0)))
            put("availRamGb", "%.2f".format(mi.availMem / (1024.0 * 1024.0 * 1024.0)))
            put("appVersion", "16.0.0")
            put("saveFolder", "Pictures/RasedProV5")
            put("logsFolder", "Downloads/RasedProV5/Logs")
            put("declinationDeg", sensorManager.getDeclinationDeg())
            put("magAccuracy", sensorManager.getMagAccuracy())
            put("magFieldUt", sensorManager.getMagFieldUt())
            put("magExpectedUt", sensorManager.getExpectedFieldUt())
            put("magInterference", sensorManager.isMagneticInterference())
            put("gyroAvailable", sensorManager.isGyroAvailable())
            put("compassMode", sensorManager.getCompassMode())
        }.toString()
    }

    @JavascriptInterface
    fun getStorageInfoJson(): String {
        return try {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val target = if (dir.exists()) dir else activity.filesDir
            val sf = StatFs(target.absolutePath)
            val availBytes = sf.availableBytes
            val totalBytes = sf.totalBytes
            val availGb = availBytes / (1024.0 * 1024.0 * 1024.0)
            val totalGb = totalBytes / (1024.0 * 1024.0 * 1024.0)
            val estDngMb = if (isRedmiOrXiaomi()) 24.1 else 16.0
            val estFrames = ((availBytes / (1024.0 * 1024.0)) / estDngMb).toInt().coerceAtLeast(0)
            JSONObject().apply {
                put("availGb", "%.2f".format(availGb).toDouble())
                put("totalGb", "%.1f".format(totalGb).toDouble())
                put("estDngMb", estDngMb)
                put("estMaxFrames", estFrames)
            }.toString()
        } catch (_: Throwable) {
            JSONObject().apply {
                put("availGb", -1.0)
                put("totalGb", -1.0)
                put("estDngMb", 24.0)
                put("estMaxFrames", 0)
            }.toString()
        }
    }

    @JavascriptInterface
    fun getThermalInfoJson(): String {
        return try {
            val batIntent = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempC = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
            val statusCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.currentThermalStatus
            } else 0
            val label = when (statusCode) {
                0 -> "بارد/طبيعي"
                1 -> "دافئ خفيف"
                2 -> "متوسط"
                3 -> "مرتفع ⚠"
                4, 5, 6 -> "حرج! أوقف التصوير"
                else -> "طبيعي"
            }
            JSONObject().apply {
                put("tempC", tempC)
                put("statusCode", statusCode)
                put("statusLabel", label)
            }.toString()
        } catch (_: Throwable) {
            JSONObject().apply {
                put("tempC", 0.0)
                put("statusCode", 0)
                put("statusLabel", "غير متوفر")
            }.toString()
        }
    }

    @JavascriptInterface
    fun setTurboSequenceMode(enabled: Boolean) {
        cameraEngine.setTurboSequenceMode(enabled)
    }

    @JavascriptInterface
    fun setTurboThumbEvery(n: Int) {
        cameraEngine.setTurboThumbEvery(n)
    }

    @JavascriptInterface
    fun setVolumeShutterEnabled(enabled: Boolean) {
        activity.volumeShutterEnabled = enabled
    }

    @JavascriptInterface
    fun deleteMediaUri(uriString: String): Boolean {
        return try {
            if (uriString.isBlank()) return false
            val uri = Uri.parse(uriString)
            activity.contentResolver.delete(uri, null, null) > 0
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun setCompassMode(mode: String) {
        sensorManager.setCompassMode(mode)
    }

    @JavascriptInterface
    fun setOrientationMode(mode: String) {
        sensorManager.setOrientationMode(mode)
    }

    @JavascriptInterface
    fun calibrateCompassToAzimuth(targetAzDeg: Double): Double {
        return sensorManager.calibrateToAzimuth(targetAzDeg)
    }

    @JavascriptInterface
    fun calibrateCompassToAzAlt(targetAzDeg: Double, targetAltDeg: Double): Double {
        return sensorManager.calibrateToAzAlt(targetAzDeg, targetAltDeg)
    }

    @JavascriptInterface
    fun resetCompassGyroOffset() {
        sensorManager.resetGyroOffset()
    }

    @JavascriptInterface
    fun setOledBlackoutDim(enabled: Boolean) {
        activity.runOnUiThread { activity.setOledBlackoutDim(enabled) }
    }

    @JavascriptInterface
    fun openBatteryOptimizationSettings() {
        activity.runOnUiThread { activity.openBatteryOptimizationSettings() }
    }

    @JavascriptInterface
    fun getBatteryInfoJson(): String {
        return try {
            val intent = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            JSONObject().apply {
                put("pct", pct)
                put("tempC", tempTenths / 10.0)
                put("charging", charging)
            }.toString()
        } catch (_: Throwable) {
            JSONObject().apply {
                put("pct", -1)
                put("tempC", 0.0)
                put("charging", false)
            }.toString()
        }
    }

    @JavascriptInterface
    fun getCameraInfoJson(): String = cameraEngine.getCurrentCameraInfoJson()

    @JavascriptInterface
    fun hasPermissions(): String = activity.getPermissionsStatusJson()

    @JavascriptInterface
    fun requestAllPermissions() {
        activity.runOnUiThread { activity.requestAllAppPermissions() }
    }

    @JavascriptInterface
    fun startCamera(cameraId: String) {
        activity.runOnUiThread { activity.startNativeCamera(cameraId.ifBlank { null }) }
    }

    @JavascriptInterface
    fun stopCamera() {
        activity.runOnUiThread {
            cameraEngine.stopCamera()
            activity.setPreviewBoxVisible(false)
        }
    }

    private fun parseParams(o: JSONObject): AstroCamera2Engine.Params {
        return AstroCamera2Engine.Params(
            shutterSec = o.optDouble("shutterSec", 15.0),
            iso = o.optInt("iso", 1600),
            focusPercent = o.optDouble("focus", 100.0).toFloat(),
            ev = o.optDouble("ev", 0.0).toFloat(),
            wbKelvin = o.optInt("wbKelvin", 4200),
            wbMode = o.optString("wbMode", "MANUAL"),
            awbLock = o.optBoolean("awbLock", false),
            aeLock = o.optBoolean("aeLock", false),
            nrMode = o.optString("nrMode", "OFF"),
            edgeMode = o.optString("edgeMode", "OFF"),
            oisOff = o.optBoolean("oisOff", true),
            blackLevelLock = o.optBoolean("blackLevelLock", true),
            zoom = o.optDouble("zoom", 1.0).toFloat(),
            rawBypass = o.optBoolean("rawBypass", false),
            frameType = o.optString("frameType", "LIGHT")
        )
    }

    @JavascriptInterface
    fun setParams(json: String) {
        try {
            cameraEngine.updateParams(parseParams(JSONObject(json)))
        } catch (_: Throwable) {
        }
    }

    @JavascriptInterface
    fun captureFrame(json: String) {
        try {
            val o = JSONObject(json)
            val p = parseParams(o)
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
    fun setLoupeTarget(normX: Double, normY: Double) {
        cameraEngine.setLoupeTarget(normX.toFloat(), normY.toFloat())
    }

    @JavascriptInterface
    fun triggerAutoFocusLock() {
        cameraEngine.triggerAutoFocusLock()
    }

    @JavascriptInterface
    fun setStreamConfig(previewMaxW: Int, jpegSizeKey: String) {
        cameraEngine.setStreamConfig(previewMaxW, jpegSizeKey)
    }

    @JavascriptInterface
    fun captureRawDng(filename: String) {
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
        activity.runOnUiThread { activity.setNightRedTheme(enabled) }
    }

    @JavascriptInterface
    fun setKeepScreenOn(enabled: Boolean) {
        activity.runOnUiThread { activity.setKeepScreenOn(enabled) }
    }

    @JavascriptInterface
    fun setWakeLock(hold: Boolean) {
        activity.runOnUiThread { activity.setWakeLockHeld(hold) }
    }

    @JavascriptInterface
    fun requestGpsUpdate() {
        activity.runOnUiThread { activity.requestGpsOrPermission() }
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
    fun setFocusPeaking(enabled: Boolean) {
        cameraEngine.focusPeakingEnabled = enabled
    }

    @JavascriptInterface
    fun setFramingBoost(enabled: Boolean) {
        cameraEngine.setFramingBoost(enabled)
    }

    @JavascriptInterface
    fun setAnalysisEnabled(enabled: Boolean) {
        cameraEngine.analysisEnabled = enabled
    }

    @JavascriptInterface
    fun vibrateShort(ms: Long) {
        try {
            val dur = ms.coerceIn(10L, 400L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                val v = activity.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                v.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Throwable) {
        }
    }

    @JavascriptInterface
    fun playShutterBeep(kind: String) {
        try {
            val tone = when (kind) {
                "start" -> ToneGenerator.TONE_PROP_BEEP
                "done" -> ToneGenerator.TONE_PROP_ACK
                "warn" -> ToneGenerator.TONE_PROP_NACK
                else -> ToneGenerator.TONE_PROP_BEEP
            }
            val gen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 45)
            gen.startTone(tone, 90)
            Thread {
                try {
                    Thread.sleep(160L)
                    gen.release()
                } catch (_: Throwable) {
                }
            }.start()
        } catch (_: Throwable) {
        }
    }

    @JavascriptInterface
    fun openMediaUri(uriString: String, mimeType: String): Boolean {
        return try {
            val uri = Uri.parse(uriString)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType.ifBlank { "image/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun shareMediaUri(uriString: String, mimeType: String, title: String): Boolean {
        return try {
            val uri = Uri.parse(uriString)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, title.ifBlank { "مشاركة الملف" }).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(chooser)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @JavascriptInterface
    fun fetchWeatherJson(urlString: String, requestId: String) {
        Thread {
            try {
                val parsed = URL(urlString)
                if (parsed.protocol != "https" || parsed.host != "api.open-meteo.com") {
                    throw SecurityException("Disallowed weather endpoint")
                }
                val conn = (parsed.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "RasedProV16/16.0 Android")
                }
                try {
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code: ${body.take(180)}")
                    }
                    activity.evalJs(
                        "window.onNativeWeatherResponse && window.onNativeWeatherResponse(${
                            JSONObject.quote(requestId)
                        }, true, ${JSONObject.quote(body)}, \"\");"
                    )
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                activity.evalJs(
                    "window.onNativeWeatherResponse && window.onNativeWeatherResponse(${
                        JSONObject.quote(requestId)
                    }, false, \"\", ${JSONObject.quote(t.message ?: t::class.java.simpleName)});"
                )
            }
        }.start()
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
