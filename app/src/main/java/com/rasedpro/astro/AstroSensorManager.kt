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
import kotlin.math.abs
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
            accuracy: Int,
            magFieldUt: Double,
            magExpectedUt: Double,
            magInterference: Boolean,
            compassMode: String
        )

        fun onMotion(vibrationMs2: Double)

        fun onLocation(lat: Double, lon: Double, altMeters: Double, accuracyMeters: Float, provider: String)
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    private val rotMatrix = FloatArray(9)
    private val gameRotMatrix = FloatArray(9)
    private val accelValues = FloatArray(3)
    private val magValues = FloatArray(3)
    private var hasAccel = false
    private var hasMag = false
    private var hasGameRot = false
    private var hasFullRot = false

    private val gravityFallback = FloatArray(3)
    private var gravityInit = false

    private var activeOrientationSource = "غير متوفر"
    private var magAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM
    private var lastMagFieldUt = 0.0
    private var expectedFieldUt = 45.0

    // Modes: "AUTO" (fusion + interference warning), "GYRO" (GameRotationVector — immune to Redmi/steel bugs!), "FUSION"
    @Volatile
    private var compassMode: String = "AUTO"

    @Volatile
    private var gyroAzOffsetDeg: Double = 0.0

    @Volatile
    private var lastRawAzDeg: Double = 0.0

    @Volatile
    private var lastRawAltDeg: Double = 0.0

    @Volatile
    private var lastRawRollDeg: Double = 0.0

    private var refLat = 33.4586
    private var refLon = 36.2326
    private var refAlt = 690.0
    private var declinationDeg = 0.0

    @Volatile
    var lastLocation: Location? = null
        private set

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
    private var hasGameRotSensor = false

    init {
        hasGameRotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null
        recomputeDeclination()
    }

    fun start() {
        if (running) return
        running = true

        val rotVec = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val gameRotVec = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val geoRotVec = sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
        hasGameRotSensor = gameRotVec != null

        // Register BOTH RotationVector (magnetic true-north) AND GameRotationVector (pure gyro+accel, zero magnetic drift!)
        if (gameRotVec != null) {
            sensorManager.registerListener(this, gameRotVec, SensorManager.SENSOR_DELAY_GAME)
        }
        when {
            rotVec != null -> {
                usingRotationVector = true
                activeOrientationSource = "RotationVector (شمال حقيقي)"
                sensorManager.registerListener(this, rotVec, SensorManager.SENSOR_DELAY_GAME)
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
                    sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
                }
            }
        }

        // Always monitor magnetometer field strength (µT) to detect roof steel / Redmi compass distortion
        sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)?.let {
            sensorManager.registerListener(
                this,
                it,
                if (usingRotationVector) SensorManager.SENSOR_DELAY_NORMAL else SensorManager.SENSOR_DELAY_UI
            )
        }

        val linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (linearAccel != null) {
            sensorManager.registerListener(this, linearAccel, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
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

    fun setCompassMode(mode: String) {
        val m = mode.uppercase()
        compassMode = when (m) {
            "GYRO" -> if (hasGameRotSensor) "GYRO" else "AUTO"
            "FUSION" -> "FUSION"
            else -> "AUTO"
        }
        hasSmooth = false
    }

    fun getCompassMode(): String = compassMode
    fun isGyroAvailable(): Boolean = hasGameRotSensor
    fun getExpectedFieldUt(): Double = expectedFieldUt
    fun isMagneticInterference(): Boolean =
        lastMagFieldUt > 0.0 && (abs(lastMagFieldUt - expectedFieldUt) > 16.0 || magAccuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW)

    /**
     * One-tap sky-target lock: snaps current orientation to a known true azimuth (e.g., Sirius / M42 / Moon / Polaris / Qibla)
     * and switches cleanly to pure GYRO mode when available so Redmi's compass cannot drift away!
     */
    fun calibrateToAzimuth(targetTrueAzDeg: Double): Double {
        if (hasGameRotSensor && compassMode != "FUSION") {
            compassMode = "GYRO"
        }
        val baseAz = if (compassMode == "GYRO" && hasGameRot) {
            extractAzAltRoll(gameRotMatrix, applyDeclination = false).first
        } else {
            lastRawAzDeg
        }
        val offset = norm180(targetTrueAzDeg - baseAz)
        gyroAzOffsetDeg = offset
        hasSmooth = false
        return offset
    }

    fun resetGyroOffset() {
        gyroAzOffsetDeg = 0.0
        hasSmooth = false
    }

    fun setManualLocation(lat: Double, lon: Double, altMeters: Double = refAlt) {
        refLat = lat
        refLon = lon
        refAlt = altMeters
        recomputeDeclination()
    }

    fun getDeclinationDeg(): Double = declinationDeg
    fun getMagAccuracy(): Int = magAccuracy
    fun getMagFieldUt(): Double = lastMagFieldUt

    private fun recomputeDeclination() {
        try {
            val field = GeomagneticField(
                refLat.toFloat(),
                refLon.toFloat(),
                refAlt.toFloat(),
                System.currentTimeMillis()
            )
            declinationDeg = field.declination.toDouble()
            // GeomagneticField.fieldStrength is in nanotesla (nT) -> divide by 1000 for microtesla (µT)
            val expUt = field.fieldStrength.toDouble() / 1000.0
            if (expUt in 20.0..70.0) expectedFieldUt = expUt
        } catch (_: Throwable) {
            declinationDeg = 0.0
        }
    }

    @SuppressLint("MissingPermission")
    fun startLocationUpdates() {
        val fine = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return

        try {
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
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(gameRotMatrix, event.values)
                hasGameRot = true
                if (compassMode == "GYRO") {
                    emitFromActiveMatrix(gameRotMatrix, applyDeclination = false, srcLabel = "جيروسكوب فقط (مضاد لتشويش Redmi)")
                }
            }

            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                hasFullRot = true
                if (compassMode != "GYRO") {
                    emitFromActiveMatrix(rotMatrix, applyDeclination = true, srcLabel = activeOrientationSource)
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                System.arraycopy(event.values, 0, accelValues, 0, 3)
                hasAccel = true
                if (!usingRotationVector && !hasGameRot && hasMag && compassMode != "GYRO") {
                    if (SensorManager.getRotationMatrix(rotMatrix, null, accelValues, magValues)) {
                        emitFromActiveMatrix(rotMatrix, applyDeclination = true, srcLabel = "Accel+Mag")
                    }
                }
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
                val mx = event.values[0].toDouble()
                val my = event.values[1].toDouble()
                val mz = event.values[2].toDouble()
                lastMagFieldUt = sqrt(mx * mx + my * my + mz * mz)
                if (!usingRotationVector && !hasFullRot && hasAccel && compassMode != "GYRO") {
                    if (SensorManager.getRotationMatrix(rotMatrix, null, accelValues, magValues)) {
                        emitFromActiveMatrix(rotMatrix, applyDeclination = true, srcLabel = "Accel+Mag")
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

    private fun extractAzAltRoll(matrix: FloatArray, applyDeclination: Boolean): Triple<Double, Double, Double> {
        val camX = -matrix[2].toDouble()
        val camY = -matrix[5].toDouble()
        val camZ = -matrix[8].toDouble()

        val topX = matrix[1].toDouble()
        val topY = matrix[4].toDouble()

        val altDeg = Math.toDegrees(asin(camZ.coerceIn(-1.0, 1.0)))
        val camHoriz = hypot(camX, camY)
        val rawAzMag = when {
            camHoriz > 0.25 -> Math.toDegrees(atan2(camX, camY))
            camZ < 0.0 -> Math.toDegrees(atan2(topX, topY))
            else -> Math.toDegrees(atan2(-topX, -topY))
        }
        val az = norm360(if (applyDeclination) rawAzMag + declinationDeg else rawAzMag)
        val rightZ = matrix[6].toDouble().coerceIn(-1.0, 1.0)
        val rollDeg = Math.toDegrees(asin(-rightZ))
        return Triple(az, altDeg, rollDeg)
    }

    private fun emitFromActiveMatrix(matrix: FloatArray, applyDeclination: Boolean, srcLabel: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastOrientEmitMs < 50L) return
        lastOrientEmitMs = now

        val (rawAz, altDeg, rollDeg) = extractAzAltRoll(matrix, applyDeclination)
        lastRawAzDeg = rawAz
        lastRawAltDeg = altDeg
        lastRawRollDeg = rollDeg

        val outAzRaw = if (compassMode == "GYRO") norm360(rawAz + gyroAzOffsetDeg) else rawAz

        val azRad = Math.toRadians(outAzRaw)
        val s = sin(azRad)
        val c = cos(azRad)
        if (!hasSmooth) {
            smoothAzSin = s
            smoothAzCos = c
            smoothAlt = altDeg
            smoothRoll = rollDeg
            hasSmooth = true
        } else {
            val k = if (compassMode == "GYRO") 0.36 else 0.26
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
            source = srcLabel,
            accuracy = if (compassMode == "GYRO") SensorManager.SENSOR_STATUS_ACCURACY_HIGH else magAccuracy,
            magFieldUt = lastMagFieldUt,
            magExpectedUt = expectedFieldUt,
            magInterference = isMagneticInterference(),
            compassMode = compassMode
        )
    }

    private fun emitMotion(mag: Double) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastMotionEmitMs < 60L) return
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
    private fun norm180(deg: Double): Double {
        var d = ((deg + 180.0) % 360.0)
        if (d < 0) d += 360.0
        return d - 180.0
    }
}
