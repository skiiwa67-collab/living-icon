package com.skiiwa.crewassistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The phone as the bots' body. Reads only the sensors this phone really has (checked with SensorManager at start).
 * Nothing is streamed or stored: readings stay in memory; a small snapshot rides along with a question only while
 * "Share senses" is on, and location only when Chris turns location on (one fix, on demand).
 * Also detects body motion (picked up, carried, tilted, shaken, spun, face down, set down) for personality reactions.
 */
class SenseHub(private val context: Context, private val listener: Listener) : SensorEventListener {

    interface Listener {
        fun onBodyEvent(kind: String, detail: JSONObject)
        fun onBodyRoll(deg: Float)
    }

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val main = Handler(Looper.getMainLooper())
    val available = LinkedHashMap<String, String>() // key -> hardware name

    private val gravity = FloatArray(3); private val linear = FloatArray(3); private val gyro = FloatArray(3)
    private val rot = FloatArray(5); private var haveRot = false
    @Volatile var lux = Float.NaN; private set
    @Volatile var proximityCm = Float.NaN; private set
    private var proximityMax = 5f
    @Volatile var pressureHpa = Float.NaN; private set
    private var stepBase = -1f; @Volatile var steps = 0; private set
    @Volatile var lastLocation: Location? = null; private set
    var running = false; private set

    // motion state machine
    private var restSince = 0L; private var resting = false; private var restG = floatArrayOf(0f, 0f, 9.8f)
    private var moveSince = 0L; private var carriedSent = false; private var tiltSent = false; private var faceDownSince = 0L; private var faceDownSent = false
    private var spinAccum = 0f; private var spinStart = 0L; private var lastT = 0L
    private var lastRollSent = 0L

    fun start() {
        if (running) return
        running = true
        fun reg(type: Int, key: String, rate: Int = SensorManager.SENSOR_DELAY_UI) {
            val s = sm.getDefaultSensor(type) ?: return
            available[key] = s.name
            sm.registerListener(this, s, rate)
        }
        available.clear()
        reg(Sensor.TYPE_ACCELEROMETER, "accelerometer")
        reg(Sensor.TYPE_GYROSCOPE, "gyroscope")
        reg(Sensor.TYPE_MAGNETIC_FIELD, "magnetometer")
        reg(Sensor.TYPE_GRAVITY, "gravity")
        reg(Sensor.TYPE_LINEAR_ACCELERATION, "linear_acceleration")
        reg(Sensor.TYPE_ROTATION_VECTOR, "rotation_vector")
        reg(Sensor.TYPE_LIGHT, "light")
        reg(Sensor.TYPE_PROXIMITY, "proximity")
        reg(Sensor.TYPE_PRESSURE, "barometer", SensorManager.SENSOR_DELAY_NORMAL)
        sm.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let { proximityMax = it.maximumRange }
        if (context.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED) {
            reg(Sensor.TYPE_STEP_COUNTER, "step_counter", SensorManager.SENSOR_DELAY_NORMAL)
        }
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)) available["gps"] = "GPS + network location"
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) available["flashlight"] = "rear camera flash"
        if ((context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).hasVibrator()) available["vibration"] = "vibration motor"
        available["battery"] = "battery level"
    }

    fun stop() { if (running) sm.unregisterListener(this); running = false }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY -> { System.arraycopy(e.values, 0, gravity, 0, 3); roll() }
            Sensor.TYPE_LINEAR_ACCELERATION -> { System.arraycopy(e.values, 0, linear, 0, 3); motion() }
            Sensor.TYPE_GYROSCOPE -> System.arraycopy(e.values, 0, gyro, 0, 3)
            Sensor.TYPE_ROTATION_VECTOR -> { val n = minOf(e.values.size, 5); System.arraycopy(e.values, 0, rot, 0, n); haveRot = true }
            Sensor.TYPE_LIGHT -> lux = e.values[0]
            Sensor.TYPE_PROXIMITY -> proximityCm = e.values[0]
            Sensor.TYPE_PRESSURE -> pressureHpa = e.values[0]
            Sensor.TYPE_STEP_COUNTER -> { if (stepBase < 0) stepBase = e.values[0]; steps = (e.values[0] - stepBase).toInt() }
        }
    }

    private fun mag(v: FloatArray) = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun roll() {
        val now = SystemClock.uptimeMillis()
        if (now - lastRollSent < 50) return
        lastRollSent = now
        val deg = Math.toDegrees(atan2(gravity[0].toDouble(), gravity[1].toDouble())).toFloat()
        main.post { listener.onBodyRoll(if (abs(gravity[2]) > 8.5f) 0f else deg) }
    }

    private fun angleFromRest(): Float {
        val a = mag(gravity); val b = mag(restG)
        if (a < 1f || b < 1f) return 0f
        val d = (gravity[0] * restG[0] + gravity[1] * restG[1] + gravity[2] * restG[2]) / (a * b)
        return Math.toDegrees(acos(d.coerceIn(-1f, 1f).toDouble())).toFloat()
    }

    private fun motion() {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastT == 0L) 0f else (now - lastT) / 1000f
        lastT = now
        val lin = mag(linear); val gy = mag(gyro)
        val still = lin < 0.3f && gy < 0.1f
        if (still) {
            if (restSince == 0L) restSince = now
            if (!resting && now - restSince > 2500) {
                val wasMoving = moveSince != 0L
                resting = true; restG = gravity.copyOf(); tiltSent = false
                if (wasMoving && now - moveSince > 1500) fire("set_down", JSONObject().put("moved_seconds", (now - moveSince) / 1000))
                moveSince = 0L; carriedSent = false
            }
        } else restSince = 0L

        if (resting && (lin > 1.3f || gy > 1.0f)) {
            resting = false; moveSince = now
            fire("picked_up", JSONObject().put("lift_ms2", round1(lin)).put("turn_rads", round1(gy)))
        }
        if (!resting && moveSince != 0L && !carriedSent && now - moveSince > 6000 && (lin > 0.5f || steps > 0)) {
            carriedSent = true
            fire("carried", JSONObject().put("seconds", (now - moveSince) / 1000).put("steps", steps))
        }
        if (lin > 14f || gy > 6f) fire("shaken", JSONObject().put("peak_ms2", round1(lin)).put("peak_rads", round1(gy)))
        // spin around the screen axis
        if (abs(gyro[2]) > 2f) {
            if (spinStart == 0L || now - spinStart > 2000) { spinStart = now; spinAccum = 0f }
            spinAccum += Math.toDegrees((gyro[2] * dt).toDouble()).toFloat()
            if (abs(spinAccum) > 300f) { fire("spun", JSONObject().put("degrees", spinAccum.roundToInt())); spinAccum = 0f; spinStart = 0L }
        }
        // tilt away from where it was resting, held
        val ang = angleFromRest()
        if (!tiltSent && ang > 40f && lin < 1.5f && moveSince != 0L) {
            tiltSent = true
            val side = when {
                abs(gravity[0]) > abs(gravity[1]) -> if (gravity[0] > 0) "left" else "right"
                else -> if (gravity[1] > 0) "upright" else "upside down"
            }
            fire("tilted", JSONObject().put("degrees", ang.roundToInt()).put("toward", side))
        }
        // face down
        if (gravity[2] < -8.5f) {
            if (faceDownSince == 0L) faceDownSince = now
            if (!faceDownSent && now - faceDownSince > 1200) { faceDownSent = true; fire("face_down", JSONObject()) }
        } else { faceDownSince = 0L; faceDownSent = false }
    }

    private val lastFire = HashMap<String, Long>()
    private fun fire(kind: String, detail: JSONObject) {
        val now = SystemClock.uptimeMillis()
        if (now - (lastFire[kind] ?: 0L) < 4000) return
        lastFire[kind] = now
        detail.put("heading", headingText())
        main.post { listener.onBodyEvent(kind, detail) }
    }

    private fun round1(f: Float) = (f * 10).roundToInt() / 10.0

    private fun orientation(): FloatArray? {
        if (!haveRot) return null
        val r = FloatArray(9); val o = FloatArray(3)
        SensorManager.getRotationMatrixFromVector(r, rot.copyOf(4))
        SensorManager.getOrientation(r, o)
        return o
    }

    fun headingDeg(): Int? = orientation()?.let { ((Math.toDegrees(it[0].toDouble()) + 360) % 360).roundToInt() }

    fun headingText(): String {
        val h = headingDeg() ?: return "unknown"
        val dirs = arrayOf("north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest")
        return dirs[((h + 22) % 360) / 45] + " (" + h + "°)"
    }

    fun battery(): Pair<Int, Boolean> {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val sc = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return (if (lvl >= 0) lvl * 100 / sc else -1) to (st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
    }

    fun motionState(): String = when {
        resting && abs(gravity[2]) > 8.5f -> if (gravity[2] > 0) "lying flat, screen up" else "lying flat, screen down"
        resting -> "still, standing up"
        moveSince != 0L -> "moving (" + ((SystemClock.uptimeMillis() - moveSince) / 1000) + " s)"
        else -> "settling"
    }

    /** Compact snapshot for the bots. Location only when [withLocation]. */
    fun snapshot(withLocation: Boolean): JSONObject {
        val j = JSONObject()
        j.put("motion", motionState())
        headingDeg()?.let { j.put("facing", headingText()) }
        orientation()?.let {
            j.put("pitch_deg", Math.toDegrees(it[1].toDouble()).roundToInt())
            j.put("roll_deg", Math.toDegrees(it[2].toDouble()).roundToInt())
        }
        if (!lux.isNaN()) j.put("light_lux", lux.roundToInt()).put("light", when { lux < 10 -> "dark"; lux < 200 -> "dim"; lux < 2000 -> "indoor bright"; else -> "very bright" })
        if (!proximityCm.isNaN()) j.put("something_near_screen", proximityCm < proximityMax)
        if (!pressureHpa.isNaN()) j.put("pressure_hpa", (pressureHpa * 10).roundToInt() / 10.0)
        if (available.containsKey("step_counter")) j.put("steps_since_start", steps)
        val (b, ch) = battery()
        if (b >= 0) j.put("battery_pct", b).put("charging", ch)
        if (withLocation) lastLocation?.let { j.put("lat", (it.latitude * 1e4).roundToInt() / 1e4).put("lon", (it.longitude * 1e4).roundToInt() / 1e4).put("accuracy_m", it.accuracy.roundToInt()) }
        return j
    }

    /** One location fix, on demand only. */
    @SuppressLint("MissingPermission")
    fun requestLocation(done: (Location?) -> Unit) {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) { done(null); return }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val provider = if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                lm.getCurrentLocation(provider, null, context.mainExecutor) { loc -> lastLocation = loc ?: lastLocation; done(lastLocation) }
            } else {
                @Suppress("DEPRECATION")
                lm.requestSingleUpdate(provider, { loc -> lastLocation = loc; done(loc) }, Looper.getMainLooper())
            }
        } catch (_: Exception) { done(null) }
    }

    fun vibrate(ms: Long = 40) {
        val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (v.hasVibrator()) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
    }
}
