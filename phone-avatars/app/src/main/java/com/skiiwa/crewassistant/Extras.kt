package com.skiiwa.crewassistant

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.View
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Chris's projects get their own folders on the phone. Never mixed, never uploaded automatically. */
object Projects {
    val known = listOf("BugOutToolKit", "Alarm Pro", "Live Rocket Tracker", "Living Icon", "Crew Assistant")
    private val aliases = mapOf(
        "bugouttoolkit" to "BugOutToolKit", "bug out toolkit" to "BugOutToolKit", "bug out tool kit" to "BugOutToolKit", "bugout" to "BugOutToolKit", "bug out" to "BugOutToolKit",
        "alarm pro" to "Alarm Pro", "alarm weather" to "Alarm Pro", "alarm" to "Alarm Pro",
        "live rocket tracker" to "Live Rocket Tracker", "rocket tracker" to "Live Rocket Tracker", "rocket" to "Live Rocket Tracker", "lrt" to "Live Rocket Tracker",
        "living icon" to "Living Icon", "living icons" to "Living Icon",
        "crew assistant" to "Crew Assistant", "phone avatars" to "Crew Assistant", "crew app" to "Crew Assistant", "dock" to "Crew Assistant")

    /** Longest alias found in the text, or null. */
    fun match(text: String): String? {
        val t = " " + text.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ") + " "
        return aliases.entries.sortedByDescending { it.key.length }.firstOrNull { t.contains(" " + it.key + " ") }?.value
    }

    fun folder(name: String) = name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().ifEmpty { "Unsorted" }
}

/** Saves into shared phone storage (MediaStore). Only ever creates new files; never moves or deletes anything. */
object Store {
    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    /** relDir like "Pictures/LivingIcons/Projects/Alarm Pro/References" (images) or "Documents/LivingIcons/..." (anything). Returns a readable location. */
    fun save(ctx: Context, relDir: String, name: String, mime: String, write: (java.io.OutputStream) -> Unit): String? = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val isImage = mime.startsWith("image/") && relDir.startsWith("Pictures/")
            val coll = if (isImage) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Files.getContentUri("external")
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
            }
            val uri = ctx.contentResolver.insert(coll, cv) ?: throw IllegalStateException("no uri")
            ctx.contentResolver.openOutputStream(uri)?.use(write) ?: throw IllegalStateException("no stream")
            "$relDir/$name"
        } else {
            val dir = File(ctx.getExternalFilesDir(null), relDir).apply { mkdirs() }
            val f = File(dir, name)
            f.outputStream().use(write)
            f.absolutePath
        }
    } catch (e: Exception) { android.util.Log.w("CrewAssistant", "save", e); null }

    fun saveBytes(ctx: Context, relDir: String, name: String, mime: String, bytes: ByteArray) = save(ctx, relDir, name, mime) { it.write(bytes) }
    fun saveStream(ctx: Context, relDir: String, name: String, mime: String, input: InputStream) = save(ctx, relDir, name, mime) { out -> input.use { it.copyTo(out) } }
}

/** Distinct haptic signatures. */
object Haptics {
    fun play(ctx: Context, kind: String) {
        val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        if (!v.hasVibrator()) return
        val (t, a) = when (kind) {
            "success" -> longArrayOf(0, 35, 70, 35) to intArrayOf(0, 160, 0, 220)
            "finding" -> longArrayOf(0, 25, 60, 25, 60, 25) to intArrayOf(0, 140, 0, 140, 0, 140)
            "decision" -> longArrayOf(0, 120, 90, 40, 90, 120) to intArrayOf(0, 200, 0, 120, 0, 200)
            "touch" -> longArrayOf(0, 14) to intArrayOf(0, 70)
            else -> longArrayOf(0, 30) to intArrayOf(0, 150)
        }
        v.vibrate(VibrationEffect.createWaveform(t, a, -1))
    }
}

/** A few dominant colors from a camera frame (temporary avatar effect; the art itself is never changed). */
object Palette {
    fun fromJpeg(bytes: ByteArray): IntArray {
        val o = BitmapFactory.Options().apply { inSampleSize = 8 }
        val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return IntArray(0)
        val s = Bitmap.createScaledBitmap(b, 48, 48, true)
        val counts = HashMap<Int, Int>()
        val hsv = FloatArray(3)
        for (y in 0 until s.height) for (x in 0 until s.width) {
            val c = s.getPixel(x, y)
            Color.colorToHSV(c, hsv)
            if (hsv[2] < 0.15f || (hsv[1] < 0.12f && hsv[2] > 0.9f)) continue
            val key = ((Color.red(c) shr 5) shl 6) or ((Color.green(c) shr 5) shl 3) or (Color.blue(c) shr 5)
            counts[key] = (counts[key] ?: 0) + 1
        }
        val out = ArrayList<Int>()
        for ((k, _) in counts.entries.sortedByDescending { it.value }) {
            val c = Color.rgb(((k shr 6) and 7) * 36 + 18, ((k shr 3) and 7) * 36 + 18, (k and 7) * 36 + 18)
            if (out.none { dist(it, c) < 80 }) out.add(c)
            if (out.size == 3) break
        }
        return out.toIntArray()
    }
    private fun dist(a: Int, b: Int): Int = Math.abs(Color.red(a) - Color.red(b)) + Math.abs(Color.green(a) - Color.green(b)) + Math.abs(Color.blue(a) - Color.blue(b))
}

object Images {
    fun decode(bytes: ByteArray, maxSide: Int = 1600): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= maxSide) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    fun jpeg(b: Bitmap, q: Int = 85): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray()
    fun png(b: Bitmap): ByteArray = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    /** Two designs side by side, labeled A and B, for comparing. */
    fun sideBySide(a: Bitmap, b: Bitmap): Bitmap {
        val h = minOf(1000, maxOf(a.height, b.height))
        val wa = a.width * h / a.height; val wb = b.width * h / b.height
        val gap = 24
        val out = Bitmap.createBitmap(wa + wb + gap, h + 70, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.parseColor("#14102A"))
        c.drawBitmap(a, null, RectF(0f, 70f, wa.toFloat(), h + 70f), null)
        c.drawBitmap(b, null, RectF((wa + gap).toFloat(), 70f, (wa + gap + wb).toFloat(), h + 70f), null)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E8C36A"); textSize = 52f; isFakeBoldText = true }
        c.drawText("A", 16f, 54f, p); c.drawText("B", (wa + gap + 16).toFloat(), 54f, p)
        return out
    }
}

/** Finger drawing over a design (bot's design, a photo, or a picked image). Export = picture + Chris's marks. */
class SketchView(context: Context) : View(context) {
    private var base: Bitmap? = null
    private val strokes = ArrayList<Pair<Path, Int>>()
    private var current: Path? = null
    var color = Color.parseColor("#FF5252")
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val dst = RectF()

    fun setBase(b: Bitmap?) { base = b; strokes.clear(); invalidate() }
    fun undo() { if (strokes.isNotEmpty()) { strokes.removeAt(strokes.size - 1); invalidate() } }
    fun clear() { strokes.clear(); invalidate() }
    val hasBase get() = base != null

    private fun fit() {
        val b = base ?: return
        val s = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        val w = b.width * s; val h = b.height * s
        dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.parseColor("#0E0B1C"))
        val b = base ?: return
        fit()
        c.drawBitmap(b, null, dst, null)
        paint.strokeWidth = 6f * resources.displayMetrics.density
        for ((p, col) in strokes) { paint.color = col; c.drawPath(p, paint) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (base == null) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { current = Path().apply { moveTo(e.x, e.y) }.also { strokes.add(it to color) } }
            MotionEvent.ACTION_MOVE -> current?.lineTo(e.x, e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> current = null
        }
        invalidate(); return true
    }

    /** The design at its own resolution with the marks scaled onto it. */
    fun export(): Bitmap? {
        val b = base ?: return null
        fit()
        val out = b.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val k = b.width / dst.width()
        c.translate(-dst.left * k, -dst.top * k); c.scale(k, k)
        paint.strokeWidth = 6f * resources.displayMetrics.density
        for ((p, col) in strokes) { paint.color = col; c.drawPath(p, paint) }
        return out
    }
}

/** Box marker over the camera preview: drawn only when the vision model actually located the object. */
class MarkerView(context: Context) : View(context) {
    private var box: FloatArray? = null
    private var label = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.parseColor("#FFD54F") }
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD54F"); isFakeBoldText = true }
    fun show(b: FloatArray?, text: String) { box = b; label = text; invalidate() }
    override fun onDraw(c: Canvas) {
        val b = box ?: return
        val d = resources.displayMetrics.density
        p.strokeWidth = 3f * d; tp.textSize = 13f * d
        val r = RectF(b[0] * width, b[1] * height, (b[0] + b[2]) * width, (b[1] + b[3]) * height)
        c.drawRoundRect(r, 10f * d, 10f * d, p)
        c.drawText(label, r.left + 6f * d, (r.top - 6f * d).coerceAtLeast(14f * d), tp)
    }
}
