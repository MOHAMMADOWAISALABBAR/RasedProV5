package com.rasedpro.astro

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

class AstroSensorManager(
    private val context: Context,
    private val listener: Listener
) : SensorEventListener, LocationListener {

    interface Listener {
        fun onOrientation(
            azimuthTrueDeg: Double,
            altitudeDeg: Double,
            rollDeg: Double,
            declinationDeg: Double,
            source: String,
            accuracy: Int
        )

        fun onMotion(vibrationMs2: Double)

        fun onLocation(lat: Double, lon: Double, altMeters: Double, accuracyMeters: Float, provider: String)
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val rotMatrix = FloatArray(9)
    private val accelValues = FloatArray(3)
    private val magValues = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false

    private val gravityFallback = FloatArray(3)
    private var gravityInit = false

    private var activeOrientationSource = "غير متوفر"
    private var magAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM

    // Default reference (updated immediately by GPS or user manual input)
    private var refLat = 33.4586
    private var refLon = 36.2326
    private var refAlt = 690.0
    private var declinationDeg = 0.0

    @Volatile
    var lastLocation: Location? = null
        private set

    // Exponential smoothing state
    private var hasSmooth = false
    private var smoothAzSin = 0.0
    private var smoothAzCos = 1.0
    private var smoothAlt = 0.0
    private var smoothRoll = 0.0

    private var lastOrientEmitMs = 0L
    private var lastMotionEmitMs = 0L
    private var running = false
    private var gpsListening = false
    private var usingRotationVector = false

    init {
        recomputeDeclination()
    }

    fun start() {
        if (running) return
        running = true

        val rotVec = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val geoRotVec = sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        when {
            rotVec != null -> {
                usingRotationVector = true
                activeOrientationSource = "RotationVector (شمال حقيقي)"
                sensorManager.registerListener(this, rotVec, SensorManager.SENSOR_DELAY_UI)
            }
            geoRotVec != null -> {
                usingRotationVector = true
                activeOrientationSource = "GeomagneticRV (شمال حقيقي)"
                sensorManager.registerListener(this, geoRotVec, SensorManager.SENSOR_DELAY_UI)
            }
            else -> {
                usingRotationVector = false
                activeOrientationSource = "Accel+Mag"
                sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
                }
                sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
                }
            }
        }

        val linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (linearAccel != null) {
            sensorManager.registerListener(this, linearAccel, SensorManager.SENSOR_DELAY_UI)
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
            }
        }

        // Also listen to magnetometer accuracy changes if using rotation vector
        if (usingRotationVector) {
            sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }

        startLocationUpdates()
    }

    fun stop() {
        if (!running) return
        running = false
        sensorManager.unregisterListener(this)
        stopLocationUpdates()
    }

    fun setManualLocation(lat: Double, lon: Double, altMeters: Double = refAlt) {
        refLat = lat
        refLon = lon
        refAlt = altMeters
        recomputeDeclination()
    }

    fun getDeclinationDeg(): Double = declinationDeg
    fun getMagAccuracy(): Int = magAccuracy

    private fun recomputeDeclination() {
        declinationDeg = try {
            val field = GeomagneticField(
                refLat.toFloat(),
                refLon.toFloat(),
                refAlt.toFloat(),
                System.currentTimeMillis()
            )
            field.declination.toDouble()
        } catch (_: Throwable) {
            0.0
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocationUpdates() {
        val fine = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return

        try {
            // Emit cached last known location immediately for fast Qibla & declination
            val bestLast = listOfNotNull(
                if (fine) locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) else null,
                locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            ).maxByOrNull { it.time }
            if (bestLast != null) {
                onLocationChanged(bestLast)
            }

            if (gpsListening) return
            if (fine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    3000L,
                    5f,
                    this,
                    Looper.getMainLooper()
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    5000L,
                    15f,
                    this,
                    Looper.getMainLooper()
                )
            }
            gpsListening = true
        } catch (_: Throwable) {
        }
    }

    private fun stopLocationUpdates() {
        if (!gpsListening) return
        try {
            locationManager.removeUpdates(this)
        } catch (_: Throwable) {
        }
        gpsListening = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                emitOrientationFromMatrix()
            }

            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, accelValues, 0, 3)
                hasAccel = true
                if (!usingRotationVector && hasMag) {
                    if (SensorManager.getRotationMatrix(rotMatrix, null, accelValues, magValues)) {
                        emitOrientationFromMatrix()
                    }
                }
                // Fallback vibration if TYPE_LINEAR_ACCELERATION isn't available
                if (sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) == null) {
                    val alpha = 0.85f
                    if (!gravityInit) {
                        System.arraycopy(event.values, 0, gravityFallback, 0, 3)
                        gravityInit = true
                    } else {
                        for (i in 0..2) {
                            gravityFallback[i] = alpha * gravityFallback[i] + (1f - alpha) * event.values[i]
                        }
                    }
                    val lx = event.values[0] - gravityFallback[0]
                    val ly = event.values[1] - gravityFallback[1]
                    val lz = event.values[2] - gravityFallback[2]
                    emitMotion(sqrt((lx * lx + ly * ly + lz * lz).toDouble()))
                }
            }

            Sensor.TYPE_MAGNETIC_FIELD -> {
                System.arraycopy(event.values, 0, magValues, 0, 3)
                hasMag = true
                magAccuracy = event.accuracy
                if (!usingRotationVector && hasAccel) {
                    if (SensorManager.getRotationMatrix(rotMatrix, null, accelValues, magValues)) {
                        emitOrientationFromMatrix()
                    }
                }
            }

            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val x = event.values[0].toDouble()
                val y = event.values[1].toDouble()
                val z = event.values[2].toDouble()
                emitMotion(sqrt(x * x + y * y + z * z))
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        if (sensor.type == Sensor.TYPE_MAGNETIC_FIELD ||
            sensor.type == Sensor.TYPE_ROTATION_VECTOR ||
            sensor.type == Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR
        ) {
            magAccuracy = accuracy
        }
    }

    private fun emitOrientationFromMatrix() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastOrientEmitMs < 60L) return
        lastOrientEmitMs = now

        // Android world frame: X = East, Y = Magnetic North, Z = Up
        // Device frame: x = Right, y = Top, z = Out of screen (Back camera = [0, 0, -1])
        // rotMatrix is row-major 3x3 transforming device vector -> world vector:
        val camX = -rotMatrix[2].toDouble()
        val camY = -rotMatrix[5].toDouble()
        val camZ = -rotMatrix[8].toDouble()

        val topX = rotMatrix[1].toDouble()
        val topY = rotMatrix[4].toDouble()

        val altDeg = Math.toDegrees(asin(camZ.coerceIn(-1.0, 1.0)))

        val camHoriz = hypot(camX, camY)
        val rawAzMag = when {
            camHoriz > 0.25 -> Math.toDegrees(atan2(camX, camY))
            camZ < 0.0 -> Math.toDegrees(atan2(topX, topY))     // flat screen UP (Qibla mode)
            else -> Math.toDegrees(atan2(-topX, -topY))          // flat screen DOWN (Zenith mode)
        }
        val azTrue = norm360(rawAzMag + declinationDeg)

        // Roll for artificial horizon line (right edge tilt)
        val rightZ = rotMatrix[6].toDouble().coerceIn(-1.0, 1.0)
        val rollDeg = Math.toDegrees(asin(-rightZ))

        val azRad = Math.toRadians(azTrue)
        val s = sin(azRad)
        val c = cos(azRad)
        if (!hasSmooth) {
            smoothAzSin = s
            smoothAzCos = c
            smoothAlt = altDeg
            smoothRoll = rollDeg
            hasSmooth = true
        } else {
            val k = 0.28
            smoothAzSin += k * (s - smoothAzSin)
            smoothAzCos += k * (c - smoothAzCos)
            smoothAlt += k * (altDeg - smoothAlt)
            smoothRoll += k * (rollDeg - smoothRoll)
        }

        val outAz = norm360(Math.toDegrees(atan2(smoothAzSin, smoothAzCos)))
        listener.onOrientation(
            azimuthTrueDeg = outAz,
            altitudeDeg = smoothAlt,
            rollDeg = smoothRoll,
            declinationDeg = declinationDeg,
            source = activeOrientationSource,
            accuracy = magAccuracy
        )
    }

    private fun emitMotion(mag: Double) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMotionEmitMs < 65L) return
        lastMotionEmitMs = now
        listener.onMotion(mag)
    }

    override fun onLocationChanged(location: Location) {
        lastLocation = location
        refLat = location.latitude
        refLon = location.longitude
        if (location.hasAltitude()) refAlt = location.altitude
        recomputeDeclination()
        listener.onLocation(
            lat = location.latitude,
            lon = location.longitude,
            altMeters = if (location.hasAltitude()) location.altitude else 0.0,
            accuracyMeters = location.accuracy,
            provider = location.provider ?: "GPS"
        )
    }

    @Deprecated("Deprecated in Android API")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    private fun norm360(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0
}
