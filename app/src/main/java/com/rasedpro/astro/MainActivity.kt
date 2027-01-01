package com.rasedpro.astro

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: FrameLayout
    private lateinit var previewLayer: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var webView: WebView
    private lateinit var cameraEngine: AstroCamera2Engine
    private lateinit var sensorManager: AstroSensorManager
    private lateinit var assetLoader: WebViewAssetLoader

    private var wakeLock: PowerManager.WakeLock? = null
    private var pendingCameraStartId: String? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingTempPhotoUri: Uri? = null

    private var lastRectW = -1
    private var lastRectH = -1
    private var nightRedEnabled = false

    @Volatile
    var volumeShutterEnabled = true

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val camGranted = hasCameraPermission()
        val locGranted = hasLocationPermission()
        if (locGranted) {
            sensorManager.startLocationUpdates()
        }
        if (camGranted && pendingCameraStartId != null) {
            val id = pendingCameraStartId
            pendingCameraStartId = null
            cameraEngine.startCamera(if (id == "__AUTO__") null else id)
        } else if (camGranted && results.containsKey(Manifest.permission.CAMERA)) {
            cameraEngine.startCamera(null)
        }
        evalJs("window.onNativePermissionsResult && window.onNativePermissionsResult(${getPermissionsStatusJson()});")
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        val uris = mutableListOf<Uri>()
        if (res.resultCode == RESULT_OK) {
            val dataUri = res.data?.data
            if (dataUri != null) {
                uris.add(dataUri)
            } else {
                pendingTempPhotoUri?.let { uris.add(it) }
            }
        }
        pendingTempPhotoUri = null
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val bgColor = Color.parseColor("#060913")
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(bgColor)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Layer 1: Native Camera2 TextureView sitting behind the transparent WebView cutout
        previewLayer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            clipChildren = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        textureView = TextureView(this).apply {
            visibility = View.INVISIBLE
            layoutParams = FrameLayout.LayoutParams(1, 1, Gravity.TOP or Gravity.START)
        }
        previewLayer.addView(textureView)
        rootLayout.addView(previewLayer)

        // Layer 2: Transparent WebView rendering راصد برو V5 UI + HUD overlays
        webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.addView(webView)

        setContentView(rootLayout)

        // Safe system bar / cutout insets handling for Vivo V23e Android 14
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            insets
        }

        // Initialize native sensors (RotationVector + GameRotationVector Gyro-Only + LinearAccel + GPS)
        sensorManager = AstroSensorManager(this, object : AstroSensorManager.Listener {
            override fun onOrientation(
                azimuthTrueDeg: Double,
                altitudeDeg: Double,
                rollDeg: Double,
                declinationDeg: Double,
                source: String,
                accuracy: Int,
                magFieldUt: Double,
                magExpectedUt: Double,
                magInterference: Boolean,
                compassMode: String
            ) {
                val js = StringBuilder(240)
                    .append("window.onNativeOrientation && window.onNativeOrientation(")
                    .append(azimuthTrueDeg).append(',')
                    .append(altitudeDeg).append(',')
                    .append(rollDeg).append(',')
                    .append(declinationDeg).append(',')
                    .append(JSONObject.quote(source)).append(',')
                    .append(accuracy).append(',')
                    .append(magFieldUt).append(',')
                    .append(magExpectedUt).append(',')
                    .append(magInterference).append(',')
                    .append(JSONObject.quote(compassMode)).append(");")
                    .toString()
                evalJs(js)
            }

            override fun onMotion(vibrationMs2: Double) {
                evalJs("window.onNativeMotion && window.onNativeMotion($vibrationMs2);")
            }

            override fun onLocation(
                lat: Double,
                lon: Double,
                altMeters: Double,
                accuracyMeters: Float,
                provider: String
            ) {
                evalJs(
                    "window.onNativeLocation && window.onNativeLocation($lat,$lon,$altMeters,$accuracyMeters,${
                        JSONObject.quote(provider)
                    });"
                )
            }
        })

        // Initialize native Camera2 RAW DNG engine
        cameraEngine = AstroCamera2Engine(
            context = this,
            textureView = textureView,
            locationProvider = { sensorManager.lastLocation },
            callback = object : AstroCamera2Engine.Callback {
                override fun onCameraInfo(infoJson: String) {
                    evalJs("window.onNativeCameraInfo && window.onNativeCameraInfo(${JSONObject.quote(infoJson)});")
                }

                override fun onCameraState(state: String, message: String) {
                    evalJs(
                        "window.onNativeCameraState && window.onNativeCameraState(${JSONObject.quote(state)},${
                            JSONObject.quote(message)
                        });"
                    )
                }

                override fun onCaptureProgress(elapsedSec: Double, totalSec: Double, phase: String) {
                    evalJs(
                        "window.onNativeCaptureProgress && window.onNativeCaptureProgress($elapsedSec,$totalSec,${
                            JSONObject.quote(phase)
                        });"
                    )
                }

                override fun onCaptureComplete(resultJson: String) {
                    evalJs("window.onNativeCaptureComplete && window.onNativeCaptureComplete(${JSONObject.quote(resultJson)});")
                }

                override fun onHistogram(
                    rBins: IntArray,
                    gBins: IntArray,
                    bBins: IntArray,
                    medianLuma: Int,
                    clipPct: Double
                ) {
                    val rJson = JSONArray(rBins.toList()).toString()
                    val gJson = JSONArray(gBins.toList()).toString()
                    val bJson = JSONArray(bBins.toList()).toString()
                    evalJs("window.onNativeHistogram && window.onNativeHistogram($rJson,$gJson,$bJson,$medianLuma,$clipPct);")
                }

                override fun onLoupeFrame(dataUrl: String, sharpness: Int) {
                    evalJs("window.onNativeLoupeFrame && window.onNativeLoupeFrame(${JSONObject.quote(dataUrl)},$sharpness);")
                }

                override fun onFocusLocked(diopter: Double, focusPercent: Double, locked: Boolean, message: String) {
                    evalJs(
                        "window.onNativeFocusLocked && window.onNativeFocusLocked($diopter,$focusPercent,$locked,${
                            JSONObject.quote(message)
                        });"
                    )
                }

                override fun onLiveTelemetry(expSec: Double, iso: Int, focusDiopter: Double) {
                    evalJs("window.onNativeLiveTelemetry && window.onNativeLiveTelemetry($expSec,$iso,$focusDiopter);")
                }
            }
        )

        // Secure local HTTPS asset loader (gives real Secure Context without file:// limitations)
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        configureWebView()
        webView.addJavascriptInterface(
            NativeCamera2Bridge(this, cameraEngine, sensorManager),
            "NativeCamera2Bridge"
        )
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        // Let back button close modals / blackout overlay first
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return window.onAndroidBackPressed ? window.onAndroidBackPressed() : false; })()"
                ) { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.setGeolocationEnabled(true)
        ws.mediaPlaybackRequiresUserGesture = false
        ws.allowFileAccess = false
        ws.allowContentAccess = true
        ws.cacheMode = WebSettings.LOAD_NO_CACHE
        ws.builtInZoomControls = false
        ws.displayZoomControls = false
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true
        ws.textZoom = 100

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                // Push initial camera enumeration & device permissions
                evalJs("window.onNativeCameraInfo && window.onNativeCameraInfo(${JSONObject.quote(cameraEngine.getCurrentCameraInfoJson())});")
                evalJs("window.onNativePermissionsResult && window.onNativePermissionsResult(${getPermissionsStatusJson()});")
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                if (hasCameraPermission()) {
                    request.grant(request.resources)
                } else {
                    request.deny()
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                callback.invoke(origin, hasLocationPermission(), false)
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                return try {
                    val tempFile = AstroStorageHelper.createTempCameraFile(this@MainActivity)
                    val photoUri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        tempFile
                    )
                    pendingTempPhotoUri = photoUri

                    val camIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                        putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
                        addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }

                    if (fileChooserParams.isCaptureEnabled) {
                        fileChooserLauncher.launch(camIntent)
                    } else {
                        val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                        }
                        val chooser = Intent(Intent.ACTION_CHOOSER).apply {
                            putExtra(Intent.EXTRA_INTENT, pickIntent)
                            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camIntent))
                            putExtra(Intent.EXTRA_TITLE, "اختر صورة أو افتح كاميرا الهاتف")
                        }
                        fileChooserLauncher.launch(chooser)
                    }
                    true
                } catch (_: Throwable) {
                    this@MainActivity.filePathCallback = null
                    pendingTempPhotoUri = null
                    false
                }
            }
        }
    }

    fun startNativeCamera(cameraId: String?) {
        if (!hasCameraPermission()) {
            pendingCameraStartId = cameraId ?: "__AUTO__"
            requestAllAppPermissions()
            return
        }
        setPreviewBoxVisible(true)
        cameraEngine.startCamera(cameraId)
    }

    fun setPreviewBoxVisible(visible: Boolean) {
        // Keep INVISIBLE (never GONE) so TextureView's SurfaceTexture stays valid across tabs & blackout
        textureView.visibility = if (visible) View.VISIBLE else View.INVISIBLE
    }

    fun updatePreviewBounds(
        leftCss: Double,
        topCss: Double,
        widthCss: Double,
        heightCss: Double,
        dpr: Double,
        visible: Boolean
    ) {
        if (!visible || widthCss <= 2.0 || heightCss <= 2.0) {
            textureView.visibility = View.INVISIBLE
            return
        }
        val scale = if (dpr > 0.5 && dpr < 6.0) dpr else resources.displayMetrics.density.toDouble()
        val xPx = (leftCss * scale).toFloat()
        val yPx = (topCss * scale).toFloat()
        val wPx = max(1, (widthCss * scale).roundToInt())
        val hPx = max(1, (heightCss * scale).roundToInt())

        if (wPx != lastRectW || hPx != lastRectH) {
            lastRectW = wPx
            lastRectH = hPx
            val lp = textureView.layoutParams as FrameLayout.LayoutParams
            lp.width = wPx
            lp.height = hPx
            textureView.layoutParams = lp
            cameraEngine.configureTransform(wPx, hPx)
        }
        textureView.translationX = xPx
        textureView.translationY = yPx
        textureView.visibility = View.VISIBLE
    }

    fun setNightRedTheme(enabled: Boolean) {
        nightRedEnabled = enabled
        val color = Color.parseColor(if (enabled) "#080000" else "#060913")
        rootLayout.setBackgroundColor(color)
        previewLayer.setBackgroundColor(if (enabled) Color.parseColor("#080000") else Color.BLACK)
        window.statusBarColor = color
        window.navigationBarColor = color
    }

    fun setKeepScreenOn(enabled: Boolean) {
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun setOledBlackoutDim(enabled: Boolean) {
        try {
            val lp = window.attributes
            lp.screenBrightness = if (enabled) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        } catch (_: Throwable) {
        }
    }

    fun openBatteryOptimizationSettings() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("WakelockTimeout")
    fun setWakeLockHeld(hold: Boolean) {
        try {
            if (hold) {
                if (wakeLock == null) {
                    val pm = getSystemService(POWER_SERVICE) as PowerManager
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RasedProV5::AstroSeqLock")
                    wakeLock?.setReferenceCounted(false)
                }
                if (wakeLock?.isHeld != true) {
                    // Safety cap of 4 hours max
                    wakeLock?.acquire(4L * 60L * 60L * 1000L)
                }
            } else {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun getPermissionsStatusJson(): String {
        return JSONObject().apply {
            put("camera", hasCameraPermission())
            put("location", hasLocationPermission())
        }.toString()
    }

    fun requestAllAppPermissions() {
        val needed = mutableListOf<String>()
        if (!hasCameraPermission()) needed.add(Manifest.permission.CAMERA)
        if (!hasLocationPermission()) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        } else {
            sensorManager.startLocationUpdates()
            evalJs("window.onNativePermissionsResult && window.onNativePermissionsResult(${getPermissionsStatusJson()});")
        }
    }

    fun requestGpsOrPermission() {
        if (hasLocationPermission()) {
            sensorManager.startLocationUpdates()
        } else {
            permLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    fun evalJs(script: String) {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (volumeShutterEnabled &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val k = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) "UP" else "DOWN"
                evalJs("window.onNativeVolumeShutter && window.onNativeVolumeShutter('$k');")
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        sensorManager.start()
        if (nightRedEnabled) setNightRedTheme(true)
    }

    override fun onPause() {
        super.onPause()
        sensorManager.stop()
    }

    override fun onDestroy() {
        setWakeLockHeld(false)
        sensorManager.stop()
        cameraEngine.release()
        webView.destroy()
        super.onDestroy()
    }
}
