package com.skiiwa.crewassistant

import android.content.Context
import android.graphics.PixelFormat
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Living Icons stage, drawn as a transparent overlay above the whole screen.
 * - Every bot on stage is a small 3D avatar that floats around. Grab one and drag it out of the way:
 *   it stays where you drop it (pinned). Tap an avatar to wake that bot.
 * - The active bot's dot is a separate 3D object that spins and bounces. Tapping it = Talk now.
 *   It pulses while the app is listening. It does not control the wake word.
 * - Touches that miss every avatar and the dot fall through to the text and buttons underneath.
 */
class AvatarStageView(context: Context) : GLSurfaceView(context), GLSurfaceView.Renderer {

    companion object {
        const val IDLE = 0
        const val LISTENING = 1
        const val SPEAKING = 2
        const val THINKING = 3
    }

    interface Callbacks {
        fun onAvatarTap(slug: String)
        fun onDotTap()
        fun onAvatarMoved(slug: String, fx: Float, fy: Float, pinned: Boolean)
        fun onAvatarLongPress(slug: String)
        fun onAvatarScaled(slug: String, scale: Float)
    }

    private val density = resources.displayMetrics.density
    var callbacks: Callbacks? = null
    @Volatile var faceState = IDLE

    private class Actor(val slot: BotSlot) {
        var x = -1f; var y = -1f          // center, UI px (origin top-left)
        var vx = 0f; var vy = 0f
        var pinned = false
        var fx = -1f; var fy = -1f        // saved fractional position, applied when size is known
        var reactStyle = ""; var reactEnergy = 0.5f; var reactAt = -100f
        var mood = "calm"
        var model: GlbModel? = null
        var dotModel: GlbModel? = null
        var userScale = 1f                // pinch size, 0.6..1.8
        var useDot = false                // "show your dot" voice switch
        var palette: IntArray? = null     // temporary colors from the camera (glow only; art unchanged)
        var preX = -1f; var preY = -1f    // position before "call the team"
    }

    private val lock = Any()
    private val actors = ArrayList<Actor>()
    @Volatile private var activeSlug = ""
    @Volatile private var insetTop = 0f
    @Volatile private var rollDeg = 0f // body tilt from the phone's gravity sensor
    @Volatile var ringColor: Int? = null      // state ring: listening / thinking / speaking / muted (null = bot accent)
    @Volatile var chatSpeaker: String? = null // bot chat: listeners turn toward the speaker and show a waiting ring
    @Volatile var chatListener: String? = null
    @Volatile var eyesClosed = false          // privacy: mic + camera off
    @Volatile var micBusy = false             // vc8: another app holds the mic exclusively
    @Volatile var micLevel = 0f               // vc9: live mic RMS 0..1
    @Volatile var speakingBotSlug: String? = null
    @Volatile var speakLevel = 0f             // vc9: live bot-speech amplitude 0..1
    @Volatile var micSilenced = false         // vc9: muted / congestion / mic-busy forces mic print flat
    @Volatile var calm = false                // driving mode: slower, calmer motion
    @Volatile var dimmed = false              // idle dimming
    @Volatile private var gatherUntil = -1f   // "call the team"

    private var program = 0
    private var aPos = 0; private var aNrm = 0; private var uMvp = 0; private var uModel = 0; private var uColor = 0
    @Volatile private var width = 1; @Volatile private var height = 1
    private val start = SystemClock.uptimeMillis()
    private var lastFrame = 0L
    private var ringPos: ByteBuffer? = null; private var ringNrm: ByteBuffer? = null; private var ringIdx: ByteBuffer? = null; private var ringCount = 0
    private var discPos: ByteBuffer? = null; private var discNrm: ByteBuffer? = null; private var discIdx: ByteBuffer? = null; private var discCount = 0
    private var barPos: ByteBuffer? = null; private var barNrm: ByteBuffer? = null; private var barIdx: ByteBuffer? = null; private var barCount = 0

    // dot (UI px, origin top-left)
    private var dotX = -1f; private var dotY = -1f; private var dotVX = 0f; private var dotVY = 0f
    @Volatile private var dotTapAt = -10f
    private val dotRadius = 28f * density
    private val dotModels = HashMap<String, GlbModel>()

    // touch
    private var dragging: Actor? = null
    private var downX = 0f; private var downY = 0f; private var grabDX = 0f; private var grabDY = 0f
    private var moved = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val proj = FloatArray(16); private val view = FloatArray(16); private val vp = FloatArray(16)
    private val model = FloatArray(16); private val mvp = FloatArray(16); private val ortho = FloatArray(16)

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        setZOrderOnTop(true)
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Frame pacing: ~30 fps while something is happening, ~15 fps idle, ~10 fps when the phone runs warm. Stops when paused (screen off). */
    @Volatile var warm = false
    private var ticking = false
    private val ticker = object : Runnable {
        override fun run() {
            if (!ticking) return
            requestRender()
            val busy = faceState != IDLE || dragging != null || micBusy || micLevel > 0.02f || speakLevel > 0.02f || (t() - lastReactAt) < 2f
            postDelayed(this, if (warm) 100L else if (busy) 33L else 66L)
        }
    }
    @Volatile private var lastReactAt = -100f

    fun startTicking() { if (!ticking) { ticking = true; post(ticker) } }
    fun stopTicking() { ticking = false; removeCallbacks(ticker) }

    private fun t() = (SystemClock.uptimeMillis() - start) / 1000f

    fun avatarHeight(active: Boolean) = (if (active) 150f else 104f) * density

    /** Puts these bots on stage (keeps positions of bots already there). */
    fun setStage(slots: List<BotSlot>, active: String, saved: Map<String, Triple<Float, Float, Boolean>>) {
        synchronized(lock) {
            val keep = actors.associateBy { it.slot.slug }
            actors.clear()
            val capped = slots.sortedByDescending { it.slug == active }.take(CrewService.MAX_STAGE_AVATARS)
            for (s in capped) {
                val a = keep[s.slug] ?: Actor(s).also { n ->
                    saved[s.slug]?.let { (fx, fy, p) -> n.fx = fx; n.fy = fy; n.pinned = p }
                }
                actors.add(a)
            }
            activeSlug = active
        }
    }

    fun setActive(slug: String) { activeSlug = slug }

    fun setInsetTop(px: Int) { insetTop = px.toFloat() }

    fun setBodyRoll(deg: Float) { rollDeg = deg.coerceIn(-25f, 25f) }

    fun setMood(slug: String, mood: String) { synchronized(lock) { actors.find { it.slot.slug == slug }?.mood = mood } }

    /** Plays the bot's own reaction animation (style + energy come from its slot or from its live reply). */
    fun react(slug: String, style: String?, energy: Float?) {
        val now = t()
        synchronized(lock) {
            actors.find { it.slot.slug == slug }?.let {
                it.reactStyle = style ?: it.slot.animStyle
                it.reactEnergy = (energy ?: it.slot.animEnergy).coerceIn(0.1f, 1f)
                it.reactAt = now
                lastReactAt = now
            }
        }
    }

    fun setScale(slug: String, scale: Float) { synchronized(lock) { actors.find { it.slot.slug == slug }?.userScale = scale.coerceIn(0.6f, 1.8f) } }
    fun setUseDot(slug: String, on: Boolean) { synchronized(lock) { actors.find { it.slot.slug == slug }?.useDot = on } }
    fun setPalette(slug: String, colors: IntArray?) { synchronized(lock) { actors.find { it.slot.slug == slug }?.palette = colors?.takeIf { it.isNotEmpty() } } }

    /** "Call the team": everyone gathers in a row near the top for a while; pinned avatars go back to their spots afterwards. */
    fun gather(seconds: Float) {
        synchronized(lock) {
            if (seconds > 0f) { for (a in actors) { a.preX = a.x; a.preY = a.y }; gatherUntil = t() + seconds }
            else endGather()
        }
    }
    private fun endGather() {
        gatherUntil = -1f
        for (a in actors) { if (a.pinned && a.preX >= 0f) { a.x = a.preX; a.y = a.preY }; a.preX = -1f; a.preY = -1f }
    }
    val gathering get() = gatherUntil > t()

    fun unpinAll() { synchronized(lock) { for (a in actors) { a.pinned = false; seedVelocity(a) } } }

    private fun seedVelocity(a: Actor) {
        val sp = (28f + 30f * a.slot.animEnergy) * density
        val ang = (a.slot.slug.hashCode() and 0xff) / 255.0 * 2 * PI
        a.vx = (sp * cos(ang)).toFloat(); a.vy = (sp * sin(ang)).toFloat()
        if (abs(a.vx) < 6f * density) a.vx = 12f * density
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val vs = """
            attribute vec3 aPos;
            attribute vec3 aNormal;
            uniform mat4 uMvp;
            uniform mat4 uModel;
            varying vec3 vN;
            void main() {
                vN = mat3(uModel[0].xyz, uModel[1].xyz, uModel[2].xyz) * aNormal;
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """.trimIndent()
        val fs = """
            precision mediump float;
            varying vec3 vN;
            uniform vec4 uColor;
            void main() {
                vec3 n = normalize(vN);
                vec3 l = normalize(vec3(0.35, 0.65, 0.8));
                float d = max(dot(n, l), 0.0);
                float rim = pow(1.0 - max(n.z, 0.0), 2.0) * 0.14;
                gl_FragColor = vec4((uColor.rgb * (0.42 + 0.58 * d) + rim) * uColor.a, uColor.a);
            }
        """.trimIndent()
        program = link(vs, fs)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aNrm = GLES20.glGetAttribLocation(program, "aNormal")
        uMvp = GLES20.glGetUniformLocation(program, "uMvp")
        uModel = GLES20.glGetUniformLocation(program, "uModel")
        uColor = GLES20.glGetUniformLocation(program, "uColor")
        synchronized(lock) { for (a in actors) a.model = null }
        dotModels.clear()
        buildRing()
        buildBadge()
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glClearColor(0f, 0f, 0f, 0f)
        lastFrame = 0L
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w.coerceAtLeast(1); height = h.coerceAtLeast(1)
    }

    override fun onDrawFrame(gl: GL10?) {
        val now = SystemClock.uptimeMillis()
        val t = (now - start) / 1000f
        val dt = if (lastFrame == 0L) 0f else ((now - lastFrame) / 1000f).coerceAtMost(0.1f)
        lastFrame = now
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glUseProgram(program)
        val list = synchronized(lock) { actors.toList() }
        for (a in list) {
            val active = a.slot.slug == activeSlug
            stepActor(a, dt, active)
            if (a.model == null) a.model = try { GlbModel.parse(a.slot.avatarBytes()) } catch (_: Exception) { null }
            drawActor(a, t, active)
        }
        val act = list.find { it.slot.slug == activeSlug }
        if (act != null) {
            val dm = dotModels.getOrPut(act.slot.slug) { try { GlbModel.parse(act.slot.dotBytes()) } catch (_: Exception) { GlbModel(emptyList()) } }
            drawDot(dm, t, dt)
        }
    }

    private fun bounds(a: Actor, active: Boolean): FloatArray {
        val h = avatarHeight(active) * a.userScale; val w = h * 0.8f
        return floatArrayOf(w / 2, insetTop + h / 2, width - w / 2, height - h / 2)
    }

    private fun stepActor(a: Actor, dt: Float, active: Boolean) {
        val b = bounds(a, active)
        if (b[2] <= b[0] || b[3] <= b[1]) return
        synchronized(lock) {
            if (a.x < 0f) {
                if (a.fx >= 0f) { a.x = b[0] + (b[2] - b[0]) * a.fx; a.y = b[1] + (b[3] - b[1]) * a.fy }
                else {
                    val i = actors.indexOf(a).coerceAtLeast(0)
                    a.x = b[0] + (b[2] - b[0]) * (if (i % 2 == 0) 0.85f else 0.15f)
                    a.y = b[1] + (b[3] - b[1]) * (0.1f + 0.22f * (i / 2 % 4))
                }
                seedVelocity(a)
            }
            if (gatherUntil > 0f && gatherUntil <= t()) endGather()
            if (gatherUntil > t() && a !== dragging) {
                val i = actors.indexOf(a).coerceAtLeast(0); val n = actors.size.coerceAtLeast(1)
                val tx = b[0] + (b[2] - b[0]) * (i + 0.5f) / n
                val ty = b[1] + (b[3] - b[1]) * (if (i % 2 == 0) 0.04f else 0.16f)
                val k = (dt * 3f).coerceAtMost(1f)
                a.x += (tx - a.x) * k; a.y += (ty - a.y) * k
            } else if (a !== dragging && !a.pinned) {
                val spd = if (calm) 0.35f else 1f
                a.x += a.vx * dt * spd; a.y += a.vy * dt * spd
                if (a.x < b[0]) { a.x = b[0]; a.vx = abs(a.vx) }
                if (a.x > b[2]) { a.x = b[2]; a.vx = -abs(a.vx) }
                if (a.y < b[1]) { a.y = b[1]; a.vy = abs(a.vy) }
                if (a.y > b[3]) { a.y = b[3]; a.vy = -abs(a.vy) }
            }
            a.x = a.x.coerceIn(b[0], b[2]); a.y = a.y.coerceIn(b[1], b[3])
        }
    }

    private fun drawActor(a: Actor, t: Float, active: Boolean) {
        val m = a.model ?: return
        val h = avatarHeight(active) * a.userScale; val w = h * 0.8f
        val vx = (a.x - w / 2).toInt(); val vy = (height - a.y - h / 2).toInt()
        GLES20.glViewport(vx, vy, w.toInt(), h.toInt())
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
        Matrix.perspectiveM(proj, 0, 30f, w / h, 0.1f, 50f)
        Matrix.setLookAtM(view, 0, 0f, 0.8f, 3.7f, 0f, 0.8f, 0f, 0f, 1f, 0f)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)

        val energy = (when (a.mood) { "excited", "thrilled" -> 1.5f; "somber" -> 0.6f; else -> 1f }) * (if (calm) 0.5f else 1f)
        val state = if (active) faceState else IDLE
        var bob = 0.025f * energy * sin(2.0 * PI * t * energy / 3.0 + a.slot.slug.length).toFloat()
        var yaw = 6f * sin(2.0 * PI * t / 7.0 + a.slot.slug.length).toFloat()
        var roll = if (active) -rollDeg * 0.6f else 0f
        var scale = if (state == LISTENING) 1.04f else 1f
        if (active) yaw += -rollDeg * 2.2f // tilt the phone to see other angles
        if (active && gatherUntil > t) scale *= 1.12f // highlight the speaker when the team is called
        val spk = chatSpeaker; val lis = chatListener
        if (spk != null && lis != null && (a.slot.slug == spk || a.slot.slug == lis)) {
            val other = synchronized(lock) { actors.find { it.slot.slug == (if (a.slot.slug == spk) lis else spk) } }
            if (other != null) yaw += if (other.x > a.x) 35f else -35f // turn toward whoever is talking
        }
        val since = t - a.reactAt
        if (a.reactStyle == "look" && since in 0f..3f) yaw += 160f * sin(PI * since / 3.0).toFloat()
        if (since in 0f..1.8f) {
            val k = 1f - since / 1.8f
            val e = a.reactEnergy
            when (a.reactStyle) {
                "spin" -> yaw += 360f * (since / 1.8f) * (0.5f + e)
                "hop" -> bob += 0.35f * e * abs(sin(PI * since * 3.0).toFloat()) * k
                "sway" -> roll += 18f * e * sin(2.0 * PI * since * 2.0).toFloat() * k
                "lean" -> { roll += 14f * e * k; scale *= 1f + 0.06f * k }
                "pulse" -> scale *= 1f + 0.14f * e * abs(sin(PI * since * 4.0).toFloat()) * k
                else -> scale *= 1f + 0.08f * k
            }
        }
        if (state == SPEAKING && a.slot.mouthPart == null) scale *= 1f + 0.03f * sin(2.0 * PI * 5.0 * t).toFloat()
        if (state == THINKING) yaw += 12f * sin(2.0 * PI * t / 1.6).toFloat()

        val pal = a.palette
        if (active) drawRing(ringColor ?: (pal?.get(((t / 1.5f).toInt()) % pal.size) ?: a.slot.accent), t)
        if (pal != null && pal.size > 1) drawRing(pal[1], t + 1.2f, 1.25f)
        if (lis != null && a.slot.slug == lis) drawRing(0xFF90A4AE.toInt(), t * 2f, 0.8f) // waiting its turn

        if (a.useDot) {
            drawDotAvatar(a, t, bob, active)
            drawVoicePrint(a, w, h, t, active)
            GLES20.glViewport(0, 0, width, height)
            return
        }
        val blink = eyesClosed || (t + a.slot.slug.length * 0.7f) % 4.5f < 0.12f
        val mouth = if (state == SPEAKING) 1.1f + 0.5f * sin(2.0 * PI * 6.0 * t).toFloat() else 1f
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, bob, 0f)
        Matrix.translateM(model, 0, 0f, 0.8f, 0f)
        Matrix.rotateM(model, 0, roll, 0f, 0f, 1f)
        Matrix.translateM(model, 0, 0f, -0.8f, 0f)
        Matrix.rotateM(model, 0, yaw, 0f, 1f, 0f)
        Matrix.scaleM(model, 0, scale, scale, scale)
        val root = model.copyOf()
        val alpha = (if (active) 1f else 0.92f) * (if (dimmed) 0.55f else 1f) * (if (eyesClosed) 0.8f else 1f)
        for (p in m.parts) {
            System.arraycopy(root, 0, model, 0, 16)
            val sy = when {
                blink && p.name in a.slot.blinkParts -> 0.1f
                a.slot.mouthPart != null && p.name == a.slot.mouthPart -> mouth
                else -> 1f
            }
            if (sy != 1f) {
                Matrix.translateM(model, 0, p.cx, p.cy, p.cz)
                Matrix.scaleM(model, 0, 1f, sy, 1f)
                Matrix.translateM(model, 0, -p.cx, -p.cy, -p.cz)
            }
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
            drawMesh(p.positions, p.normals, p.indices, p.indexCount, p.color, alpha)
        }
        if (active && micBusy) drawMicBusyBadge(w, h, t)
        if (!a.useDot) drawVoicePrint(a, w, h, t, active)
        GLES20.glViewport(0, 0, width, height)
    }


    private fun slugHash(slug: String): Int {
        var h = 0
        for (c in slug) h = 31 * h + c.code
        return h and 0x7fffffff
    }

    private fun hsv(hue: Float, sat: Float, value: Float): FloatArray {
        val hh = ((hue % 360f) + 360f) % 360f
        val c = value * sat
        val x = c * (1f - abs((hh / 60f) % 2f - 1f))
        val m = value - c
        val rgb = when {
            hh < 60f -> floatArrayOf(c, x, 0f)
            hh < 120f -> floatArrayOf(x, c, 0f)
            hh < 180f -> floatArrayOf(0f, c, x)
            hh < 240f -> floatArrayOf(0f, x, c)
            hh < 300f -> floatArrayOf(x, 0f, c)
            else -> floatArrayOf(c, 0f, x)
        }
        return floatArrayOf(rgb[0] + m, rgb[1] + m, rgb[2] + m)
    }

    /** vc9: Desktop-style capsule waveform under each staged avatar. */
    private fun drawVoicePrint(a: Actor, w: Float, h: Float, t: Float, active: Boolean) {
        val dp = discPos ?: return
        val dn = discNrm ?: return
        val di = discIdx ?: return
        val slug = a.slot.slug
        val speakingThis = speakingBotSlug == slug && speakLevel > 0.01f
        val micForThis = active && !speakingThis && !micSilenced && !micBusy
        val micAmt = if (micForThis) micLevel.coerceIn(0f, 1f) else 0f
        if (!speakingThis && !active) return

        val hash = slugHash(slug)
        val hue = (hash % 360).toFloat()
        val sig = hsv(hue, 0.72f, 1f)
        val level = if (speakingThis) speakLevel.coerceIn(0f, 1f) else micAmt
        val base = if (speakingThis) floatArrayOf(1f, 0.72f, 0.30f) else floatArrayOf(0.15f, 0.90f, 0.66f)
        val color = floatArrayOf(
            base[0] * 0.72f + sig[0] * 0.28f,
            base[1] * 0.72f + sig[1] * 0.28f,
            base[2] * 0.72f + sig[2] * 0.28f,
        )
        val alpha = when {
            speakingThis -> 1f
            micAmt > 0.02f -> 1f
            else -> 0.45f
        }

        Matrix.orthoM(ortho, 0, 0f, w, 0f, h, -10f, 10f)
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)

        val bars = 17
        val pillW = w * 0.62f
        // vc10: roughly 2x taller pill so the voice print reads from across the room.
        val pillH = (h * 0.26f).coerceIn(20f * density, 36f * density)
        val cx = w * 0.5f
        var cy = pillH * 0.85f
        // vc10 bottom-edge clamp: keep the whole pill inside the stage even when this avatar's
        // viewport hangs past the bottom (or top) edge of the stage.
        val vpBottom = (height - a.y - h / 2)
        val margin = 2f * density
        val pillBottom = vpBottom + cy - pillH * 0.5f
        if (pillBottom < margin) cy += margin - pillBottom
        val pillTop = vpBottom + cy + pillH * 0.5f
        if (pillTop > height - margin) cy -= pillTop - (height - margin)
        cy = cy.coerceIn(pillH * 0.5f + margin, (h - pillH * 0.5f - margin).coerceAtLeast(pillH * 0.5f + margin))

        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, cx, cy, 0f)
        Matrix.scaleM(model, 0, pillW * 0.5f, pillH * 0.5f, 1f)
        Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
        drawMesh(dp, dn, di, discCount, floatArrayOf(0.05f, 0.05f, 0.07f), if (speakingThis || micAmt > 0.02f) 0.62f else 0.28f)

        val span = pillW * 0.82f
        val step = span / (bars - 1)
        val left = cx - span / 2f
        val maxHalf = pillH * 0.44f
        // vc10: punchier curve so quiet-to-normal speech moves the bars clearly.
        val punch = if (level <= 0.01f) 0f else Math.pow(level.toDouble(), 0.45).toFloat().coerceIn(0f, 1f)
        val dot = (pillH * 0.09f).coerceAtLeast(1.1f * density)
        for (i in 0 until bars) {
            val edge = sin(PI * (i + 0.5) / bars).toFloat()
            val weight = 0.45f + 0.55f * (((hash ushr (i % 13)) xor (i * 29) xor (hash / (i + 5))) and 63) / 63f
            val wobble = 0.72f + 0.28f * abs(sin(t * (7.0 + (i % 5)) + i * 0.7 + (hash % 17))).toFloat()
            val energy = if (punch <= 0f) 0f else (punch * weight * wobble).coerceIn(0f, 1f)
            val halfH = (dot + (maxHalf - dot) * energy * edge).coerceAtLeast(dot)
            val halfW = (step * 0.28f).coerceAtLeast(dot)
            val x = left + step * i
            Matrix.setIdentityM(model, 0)
            Matrix.translateM(model, 0, x, cy, 0.2f)
            Matrix.scaleM(model, 0, halfW, halfH, 1f)
            Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
            val barAlpha = if (level <= 0.01f) alpha * 0.7f else alpha
            drawMesh(dp, dn, di, discCount, color, barAlpha)
        }
    }

    private fun buildBadge() {
        // Unit circle disc + unit quad bar for clean, subtle ortho mic-busy badge on the active avatar.
        val segs = 24
        val dPos = FloatArray((segs + 2) * 3); val dNrm = FloatArray((segs + 2) * 3); val dIdx = ShortArray(segs * 3)
        dNrm[2] = 1f
        for (i in 0..segs) {
            val a = 2.0 * PI * i / segs
            val o = (i + 1) * 3
            dPos[o] = cos(a).toFloat(); dPos[o + 1] = sin(a).toFloat(); dPos[o + 2] = 0f
            dNrm[o + 2] = 1f
        }
        for (i in 0 until segs) { dIdx[i * 3] = 0; dIdx[i * 3 + 1] = (i + 1).toShort(); dIdx[i * 3 + 2] = (i + 2).toShort() }
        discPos = fb(dPos); discNrm = fb(dNrm)
        discIdx = ByteBuffer.allocateDirect(dIdx.size * 2).order(ByteOrder.nativeOrder()).also { it.asShortBuffer().put(dIdx) }
        discCount = dIdx.size

        val qPos = floatArrayOf(-1f, -1f, 0f, 1f, -1f, 0f, 1f, 1f, 0f, -1f, 1f, 0f)
        val qNrm = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 1f)
        val qIdx = shortArrayOf(0, 1, 2, 0, 2, 3)
        barPos = fb(qPos); barNrm = fb(qNrm)
        barIdx = ByteBuffer.allocateDirect(qIdx.size * 2).order(ByteOrder.nativeOrder()).also { it.asShortBuffer().put(qIdx) }
        barCount = qIdx.size
    }

    /** vc8: clean pulsing amber/red mic-busy badge drawn at top-right of the active avatar. */
    private fun drawMicBusyBadge(w: Float, h: Float, t: Float) {
        val dp = discPos ?: return; val dn = discNrm ?: return; val di = discIdx ?: return
        val bp = barPos ?: return; val bn = barNrm ?: return; val bi = barIdx ?: return
        Matrix.orthoM(ortho, 0, 0f, w, 0f, h, -10f, 10f)
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
        val r = (minOf(w, h) * 0.135f).coerceIn(11f * density, 18f * density)
        val cx = w - r * 1.35f
        val cy = h - r * 1.35f
        val pulse = 1f + 0.08f * sin(2.0 * PI * t * 1.5).toFloat()
        // Outer amber halo
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, cx, cy, 0f)
        Matrix.scaleM(model, 0, r * 1.18f * pulse, r * 1.18f * pulse, 1f)
        Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
        drawMesh(dp, dn, di, discCount, floatArrayOf(1f, 0.6f, 0f), 0.92f)
        // Dark inner disc
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, cx, cy, 0.1f)
        Matrix.scaleM(model, 0, r * 0.88f, r * 0.88f, 1f)
        Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
        drawMesh(dp, dn, di, discCount, floatArrayOf(0.14f, 0.08f, 0.04f), 0.95f)
        // Simple mic capsule (vertical bar) in cream/white
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, cx, cy + r * 0.08f, 0.2f)
        Matrix.scaleM(model, 0, r * 0.19f, r * 0.34f, 1f)
        Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
        drawMesh(bp, bn, bi, barCount, floatArrayOf(1f, 0.95f, 0.85f), 0.95f)
        // Diagonal slash bar in coral-red to indicate mic busy / silenced
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, cx, cy, 0.3f)
        Matrix.rotateM(model, 0, -45f, 0f, 0f, 1f)
        Matrix.scaleM(model, 0, r * 0.68f, r * 0.11f, 1f)
        Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
        drawMesh(bp, bn, bi, barCount, floatArrayOf(1f, 0.32f, 0.25f), 1f)
    }

    private fun buildRing() {
        val seg = 64
        val pos = FloatArray((seg + 1) * 2 * 3); val nrm = FloatArray(pos.size); val idx = ShortArray(seg * 6)
        for (i in 0..seg) {
            val a = 2.0 * PI * i / seg
            val c = cos(a).toFloat(); val s = sin(a).toFloat()
            for ((k, r) in listOf(0.52f, 0.60f).withIndex()) {
                val o = (i * 2 + k) * 3
                pos[o] = c * r; pos[o + 1] = 0f; pos[o + 2] = s * r * 0.35f
                nrm[o] = 0f; nrm[o + 1] = 0.3f; nrm[o + 2] = 1f
            }
        }
        for (i in 0 until seg) {
            val b = (i * 2).toShort()
            val o = i * 6
            idx[o] = b; idx[o + 1] = (b + 1).toShort(); idx[o + 2] = (b + 2).toShort()
            idx[o + 3] = (b + 1).toShort(); idx[o + 4] = (b + 3).toShort(); idx[o + 5] = (b + 2).toShort()
        }
        ringPos = fb(pos); ringNrm = fb(nrm)
        ringIdx = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).also { it.asShortBuffer().put(idx) }
        ringCount = idx.size
    }

    private fun fb(a: FloatArray) = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).also { it.asFloatBuffer().put(a) }

    private fun drawDotAvatar(a: Actor, t: Float, bob: Float, active: Boolean) {
        val m = a.dotModel ?: (try { GlbModel.parse(a.slot.dotBytes()) } catch (_: Exception) { null })?.also { a.dotModel = it } ?: return
        val s = 3.2f * (if (active && faceState == LISTENING) 1.06f + 0.06f * sin(2.0 * PI * t).toFloat() else 1f)
        for (p in m.parts) {
            Matrix.setIdentityM(model, 0)
            Matrix.translateM(model, 0, 0f, 0.8f + bob * 4f, 0f)
            Matrix.rotateM(model, 0, (t * 40f) % 360f, 0f, 1f, 0f)
            Matrix.scaleM(model, 0, s, s, s)
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
            drawMesh(p.positions, p.normals, p.indices, p.indexCount, p.color, if (dimmed) 0.55f else 1f)
        }
    }

    private fun drawRing(color: Int, t: Float, size: Float = 1f) {
        val p = ringPos ?: return
        val glow = 0.75f + 0.25f * sin(2.0 * PI * t / 2.4).toFloat()
        val c = floatArrayOf(((color shr 16) and 255) / 255f * glow, ((color shr 8) and 255) / 255f * glow, (color and 255) / 255f * glow, 0.9f)
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, 0.02f, 0f)
        Matrix.scaleM(model, 0, size, 1f, size)
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
        drawMesh(p, ringNrm!!, ringIdx!!, ringCount, c, 0.9f)
    }

    private fun drawDot(m: GlbModel, t: Float, dt: Float) {
        val r = dotRadius
        val left = r + 4f * density; val right = width - r - 4f * density
        val top = insetTop + r + 4f * density; val bottom = height - r - 4f * density
        if (right <= left || bottom <= top) return
        if (dotX < 0f) {
            dotX = left + (right - left) * 0.3f; dotY = top + (bottom - top) * 0.55f
            val sp = 150f * density; val a = 35.0 * PI / 180.0
            dotVX = (sp * cos(a)).toFloat(); dotVY = (sp * sin(a)).toFloat()
        }
        val sinceTap = t - dotTapAt
        if (sinceTap > 0.3f) { dotX += dotVX * dt; dotY += dotVY * dt }
        if (dotX < left) { dotX = left; dotVX = abs(dotVX) }
        if (dotX > right) { dotX = right; dotVX = -abs(dotVX) }
        if (dotY < top) { dotY = top; dotVY = abs(dotVY) }
        if (dotY > bottom) { dotY = bottom; dotVY = -abs(dotVY) }
        var s = 1f
        if (faceState == LISTENING) s *= 1.06f + 0.06f * sin(2.0 * PI * t).toFloat()
        if (sinceTap in 0f..0.15f) s *= 0.9f + 0.1f * (sinceTap / 0.15f)
        if (sinceTap in 0.3f..0.6f) s *= 1f + 0.12f * sin(PI * (sinceTap - 0.3f) / 0.3f).toFloat()
        Matrix.orthoM(ortho, 0, 0f, width.toFloat(), 0f, height.toFloat(), -500f, 500f)
        GLES20.glClear(GLES20.GL_DEPTH_BUFFER_BIT)
        val scale = (r / 0.18f) * s
        for (p in m.parts) {
            Matrix.setIdentityM(model, 0)
            Matrix.translateM(model, 0, dotX, height - dotY, 0f)
            Matrix.rotateM(model, 0, (t * 40f) % 360f, 0f, 1f, 0f)
            Matrix.scaleM(model, 0, scale, scale, scale)
            Matrix.multiplyMM(mvp, 0, ortho, 0, model, 0)
            drawMesh(p.positions, p.normals, p.indices, p.indexCount, p.color, 1f)
        }
    }

    private fun drawMesh(pos: ByteBuffer, nrm: ByteBuffer, idx: ByteBuffer, count: Int, color: FloatArray, alpha: Float) {
        GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
        GLES20.glUniformMatrix4fv(uModel, 1, false, model, 0)
        GLES20.glUniform4f(uColor, color[0], color[1], color[2], alpha)
        pos.position(0); nrm.position(0); idx.position(0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, pos)
        GLES20.glEnableVertexAttribArray(aNrm)
        GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, 0, nrm)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, count, GLES20.GL_UNSIGNED_SHORT, idx)
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    // ---------- touch: avatars and dot take their own touches, everything else falls through ----------

    private fun hitActor(x: Float, y: Float): Actor? = synchronized(lock) {
        // top-most first: active bot is drawn last among equals, so check it first
        val order = actors.sortedBy { if (it.slot.slug == activeSlug) 0 else 1 }
        order.firstOrNull { a ->
            val active = a.slot.slug == activeSlug
            val h = avatarHeight(active) * a.userScale; val w = h * 0.8f
            a.x >= 0f && abs(x - a.x) <= w * 0.42f && abs(y - a.y) <= h * 0.48f
        }
    }

    private fun hitDot(x: Float, y: Float): Boolean {
        val dx = x - dotX; val dy = y - dotY
        val target = maxOf(dotRadius + 16f * density, 48f * density)
        return dotX >= 0f && sqrt(dx * dx + dy * dy) <= target
    }

    private var longPressed = false
    private var pinching = false
    private var pinchStartDist = 0f; private var pinchStartScale = 1f
    private val longPress = Runnable {
        val a = dragging ?: return@Runnable
        if (!moved && !pinching) { longPressed = true; callbacks?.onAvatarLongPress(a.slot.slug) }
    }
    private fun spread(e: MotionEvent): Float { val dx = e.getX(0) - e.getX(1); val dy = e.getY(0) - e.getY(1); return sqrt(dx * dx + dy * dy) }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                val a = dragging ?: return false
                if (e.pointerCount == 2) { pinching = true; pinchStartDist = spread(e).coerceAtLeast(1f); pinchStartScale = a.userScale; removeCallbacks(longPress) }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> return dragging != null
            MotionEvent.ACTION_DOWN -> {
                if (hitDot(e.x, e.y)) {
                    dotTapAt = t()
                    callbacks?.onDotTap()
                    performClick()
                    return true
                }
                val a = hitActor(e.x, e.y) ?: return false
                dragging = a; moved = false; longPressed = false; pinching = false
                downX = e.x; downY = e.y
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                synchronized(lock) { grabDX = a.x - e.x; grabDY = a.y - e.y }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val a = dragging ?: return false
                if (pinching && e.pointerCount >= 2) {
                    synchronized(lock) { a.userScale = (pinchStartScale * spread(e) / pinchStartDist).coerceIn(0.6f, 1.8f) }
                    return true
                }
                if (pinching) return true
                if (!moved && (abs(e.x - downX) > slop || abs(e.y - downY) > slop)) { moved = true; removeCallbacks(longPress) }
                if (moved) synchronized(lock) { a.x = e.x + grabDX; a.y = e.y + grabDY; a.pinned = true }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val a = dragging ?: return false
                dragging = null
                removeCallbacks(longPress)
                if (pinching) { pinching = false; callbacks?.onAvatarScaled(a.slot.slug, a.userScale); return true }
                if (longPressed) return true
                if (moved) {
                    val active = a.slot.slug == activeSlug
                    val b = bounds(a, active)
                    val fx = ((a.x - b[0]) / (b[2] - b[0]).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    val fy = ((a.y - b[1]) / (b[3] - b[1]).coerceAtLeast(1f)).coerceIn(0f, 1f)
                    callbacks?.onAvatarMoved(a.slot.slug, fx, fy, true)
                } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                    callbacks?.onAvatarTap(a.slot.slug)
                    performClick()
                }
                return true
            }
        }
        return dragging != null
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
