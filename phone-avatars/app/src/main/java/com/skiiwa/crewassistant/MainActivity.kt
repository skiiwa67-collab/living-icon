package com.skiiwa.crewassistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.MotionEvent
import android.view.WindowManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView

/**
 * Screen layout (Chris, Dec 28 2026): the avatars float on their own over everything (AvatarStageView, transparent).
 * Underneath: status chips, the scrollable conversation, and all controls. Drag an avatar out of the way to read;
 * tap it to wake that bot. Touches that miss the avatars reach the text and buttons. Menus are collapsed by default.
 * Wide screens (tablets, landscape, unfolded) get two panes: conversation left, controls right.
 */
class MainActivity : Activity(), CrewService.Listener, CrewService.UiListener, TextureView.SurfaceTextureListener, AvatarStageView.Callbacks {

    private val gold = Color.parseColor("#E8C36A")
    private val violet = Color.parseColor("#7C5CFF")
    private val ink = Color.parseColor("#0C0A14")
    private val card = Color.parseColor("#1A1530")
    private val card2 = Color.parseColor("#231C40")
    private val dim = Color.parseColor("#A79FC4")

    private var service: CrewService? = null
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var stage: AvatarStageView
    private lateinit var chips: LinearLayout
    private lateinit var headsUp: LinearLayout
    private lateinit var headsUpText: TextView
    private lateinit var convo: LinearLayout
    private lateinit var convoScroll: ScrollView
    private lateinit var hearing: TextView
    private lateinit var preview: TextureView
    private lateinit var previewBox: FrameLayout
    private lateinit var camBadge: TextView
    private lateinit var muteBtn: Button
    private lateinit var camBtn: Button
    private lateinit var sectionBox: ScrollView
    private lateinit var sectionBody: LinearLayout
    private val sectionHeaders = LinkedHashMap<String, Button>()
    private var openSection: String? = null
    private var turnSig = ""
    private var stageSig = -1
    private lateinit var input: EditText
    private lateinit var root: FrameLayout
    private lateinit var marker: MarkerView
    private lateinit var sketchPanel: LinearLayout
    private lateinit var sketch: SketchView
    private lateinit var sketchTitle: TextView
    private var sketchMode = "sketch"
    private var lastTouch = SystemClock.uptimeMillis()
    private var dimmedNow = false
    private var pendingShare: Intent? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as CrewService.LocalBinder).service
            service = s
            s.listener = this@MainActivity
            s.uiListener = this@MainActivity
            stageSig = -1
            pendingShare?.let { pendingShare = null; handleShare(it) }
            s.moodListener = { slug, mood -> stage.setMood(slug, mood) }
            s.reactListener = { slug, style, energy -> stage.react(slug, style, energy) }
            s.rollListener = { deg -> stage.setBodyRoll(deg) }
            if (preview.isAvailable) s.attachPreview(preview.surfaceTexture)
            refresh()
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radiusDp: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** One line, never broken mid-word or clipped: uses maxLines=1 (NOT isSingleLine, which disables auto-size). */
    private fun fit(v: TextView, maxSp: Int = 13, minSp: Int = 9) {
        v.minWidth = 0; v.minimumWidth = 0
        v.maxLines = 1; v.ellipsize = null; v.includeFontPadding = false
        v.setHorizontallyScrolling(false)
        v.setAutoSizeTextTypeUniformWithConfiguration(minSp, maxSp, 1, TypedValue.COMPLEX_UNIT_SP)
    }

    private fun pill(label: String, accent: Int = violet, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 13f
        fit(this, 13, 9)
        setTextColor(Color.WHITE)
        background = round(Color.argb(70, Color.red(accent), Color.green(accent), Color.blue(accent)), 22, accent)
        minHeight = dp(46); minimumHeight = dp(46)
        setPadding(dp(5), 0, dp(5), 0)
        setOnClickListener { onClick() }
    }

    private fun lp(w: Int, h: Int, weight: Float = 0f, m: Int = 4) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(m), dp(m), dp(m), dp(m)) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ink
        window.navigationBarColor = ink
        val wide = resources.configuration.screenWidthDp >= 600

        root = FrameLayout(this)
        root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.parseColor("#1B1236"), ink, Color.parseColor("#07060C")))

        // ---- header ----
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(4)) }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(text(22f, Color.WHITE, true).apply { text = "Living Icons" })
        titleRow.addView(text(13f, gold).apply { text = "  Phone Avatars · v" + appVersion() })
        header.addView(titleRow)
        chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }, lp(-1, -2, 0f, 0))

        headsUp = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            background = round(Color.parseColor("#3A2A08"), 14, Color.parseColor("#FFB300")); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        headsUpText = text(14f, Color.parseColor("#FFE082"))
        headsUp.addView(headsUpText)
        val huRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        huRow.addView(pill("Wi-Fi settings", Color.parseColor("#FFB300")) { openWifiPanel() }, lp(0, -2, 1f))
        huRow.addView(pill("Try again", Color.parseColor("#FFB300")) { service?.testLink() }, lp(0, -2, 1f))
        headsUp.addView(huRow)

        // ---- camera ----
        previewBox = FrameLayout(this).apply { visibility = View.GONE; background = round(Color.BLACK, 16, Color.parseColor("#EF5350")); setPadding(dp(2), dp(2), dp(2), dp(2)) }
        preview = TextureView(this).apply { surfaceTextureListener = this@MainActivity }
        previewBox.addView(preview, FrameLayout.LayoutParams(-1, -1))
        camBadge = text(12f, Color.WHITE, true).apply { background = round(Color.parseColor("#C62828"), 10); setPadding(dp(8), dp(3), dp(8), dp(3)) }
        marker = MarkerView(this)
        previewBox.addView(marker, FrameLayout.LayoutParams(-1, -1))
        previewBox.addView(camBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })

        // ---- conversation ----
        convo = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        hearing = text(14f, dim).apply { setTypeface(typeface, Typeface.ITALIC); setPadding(dp(16), 0, dp(16), dp(6)) }
        convoScroll = ScrollView(this).apply { addView(convo); isFillViewport = true }
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), 0, dp(8), 0) }
        input = EditText(this).apply {
            hint = "Type to the active bot…"; setHintTextColor(dim); setTextColor(Color.WHITE); textSize = 15f
            background = round(card, 22, Color.parseColor("#3B3160")); setPadding(dp(14), dp(10), dp(14), dp(10))
            imeOptions = EditorInfo.IME_ACTION_SEND; setSingleLine(true)
            setOnEditorActionListener { _, _, _ -> sendTyped(); true }
        }
        inputRow.addView(input, lp(0, -2, 1f))
        inputRow.addView(pill("Send") { sendTyped() }, lp(-2, -2))

        // ---- controls ----
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(8)) }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        muteBtn = pill("Mute mic", Color.parseColor("#EF5350")) { service?.toggleMute() }
        row1.addView(muteBtn, lp(0, -2, 1f, 2))
        row1.addView(pill("Talk now", gold) { service?.talkNow() }, lp(0, -2, 1f, 2))
        row1.addView(pill("Stop") { service?.command("stop") }, lp(0, -2, 1f, 2))
        row1.addView(pill("Privacy", Color.parseColor("#90A4AE")) { service?.let { it.setPrivacy(!it.privacy) } }, lp(0, -2, 1f, 2))
        controls.addView(row1)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        camBtn = pill("Camera", Color.parseColor("#42A5F5")) { cameraButton() }
        row2.addView(camBtn, lp(0, -2, 1f, 2))
        row2.addView(pill("Flip", Color.parseColor("#42A5F5")) { service?.switchCamera() }, lp(0, -2, 1f, 2))
        row2.addView(pill("Photo", Color.parseColor("#42A5F5")) { if (needCamera()) service?.let { it.takePhoto(it.useFront) } }, lp(0, -2, 1f, 2))
        row2.addView(pill("Show", Color.parseColor("#42A5F5")) { service?.showCrew() }, lp(0, -2, 1f, 2))
        controls.addView(row2)
        // collapsible menus (collapsed by default, one open at a time)
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (name in listOf("Bots", "Bot chat", "Tools", "Senses", "Settings")) {
            val b = Button(this).apply {
                text = "▸ $name"; isAllCaps = false; textSize = 12f; setTextColor(gold)
                background = round(card, 12, Color.parseColor("#3B3160")); minHeight = dp(42); minimumHeight = dp(42)
                setPadding(dp(2), 0, dp(2), 0); fit(this, 12, 9)
                setOnClickListener { toggleSection(name) }
            }
            sectionHeaders[name] = b
            tabs.addView(b, lp(0, -2, 1f, 2))
        }
        controls.addView(tabs)
        sectionBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(6), dp(8), dp(6)) }
        sectionBox = ScrollView(this).apply { visibility = View.GONE; background = round(card, 14); addView(sectionBody) }
        val maxH = (resources.displayMetrics.heightPixels * (if (wide) 0.45f else 0.26f)).toInt() // smaller menu = bigger conversation (vc5)
        controls.addView(sectionBox, LinearLayout.LayoutParams(-1, maxH).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })

        // ---- assemble ----
        val convoCard = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = round(Color.argb(150, 26, 21, 48), 18) }
        convoCard.addView(convoScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        convoCard.addView(hearing)
        convoCard.addView(inputRow, lp(-1, -2, 0f, 4))
        val camH = if (wide) dp(220) else dp(180)
        if (wide) {
            val panes = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            left.addView(header); left.addView(headsUp, lp(-1, -2, 0f, 8)); left.addView(convoCard, lp(-1, 0, 1f, 8))
            val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            right.addView(previewBox, lp(-1, camH, 0f, 8)); right.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f)); right.addView(controls)
            panes.addView(left, LinearLayout.LayoutParams(0, -1, 1.25f)); panes.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
            root.addView(panes, FrameLayout.LayoutParams(-1, -1))
        } else {
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(header); col.addView(headsUp, lp(-1, -2, 0f, 8)); col.addView(previewBox, lp(-1, camH, 0f, 8))
            col.addView(convoCard, lp(-1, 0, 1f, 8)); col.addView(controls)
            root.addView(col, FrameLayout.LayoutParams(-1, -1))
        }
        // ---- sketch / compare panel (covers the screen while open; avatars step aside) ----
        sketchPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; setBackgroundColor(Color.parseColor("#F00C0A14")); setPadding(dp(10), dp(10), dp(10), dp(10)) }
        sketchTitle = text(16f, gold, true)
        sketchPanel.addView(sketchTitle)
        sketch = SketchView(this)
        sketchPanel.addView(sketch, LinearLayout.LayoutParams(-1, 0, 1f).apply { setMargins(0, dp(6), 0, dp(6)) })
        val colors = listOf("Red" to "#FF5252", "Gold" to "#E8C36A", "White" to "#FFFFFF", "Cyan" to "#4DD0E1")
        sketchPanel.addView(row(*(colors.map { (n, c) -> pill(n, Color.parseColor(c)) { sketch.color = Color.parseColor(c) } } + listOf(pill("Undo") { sketch.undo() })).toTypedArray()))
        sketchPanel.addView(row(pill("Send to bot", gold) { sendSketch() }, pill("Save") { saveSketch() }, pill("Close", Color.parseColor("#EF5350")) { closeSketch() }))
        root.addView(sketchPanel, FrameLayout.LayoutParams(-1, -1))

        stage = AvatarStageView(this)
        stage.callbacks = this
        root.addView(stage, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        if (intent?.action == Intent.ACTION_SEND) pendingShare = intent

        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else startCrew()
    }

    private fun appVersion(): String = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    private fun startCrew() {
        val i = Intent(this, CrewService::class.java)
        startForegroundService(i)
        bindService(i, conn, Context.BIND_AUTO_CREATE)
    }

    private fun needCamera(): Boolean {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { requestPermissions(arrayOf(Manifest.permission.CAMERA), 2); return false }
        return true
    }

    private fun cameraButton() { val s = service ?: return; if (!needCamera()) return; s.setCameraOn(!s.cameraOn) }

    private fun sendTyped() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        input.setText("")
        service?.command(t)
    }

    private fun openWifiPanel() {
        try { startActivity(Intent(if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
    }

    // ---------- collapsible sections ----------

    private fun toggleSection(name: String) {
        openSection = if (openSection == name) null else name
        for ((n, b) in sectionHeaders) b.text = (if (n == openSection) "▾ " else "▸ ") + n
        sectionBox.visibility = if (openSection == null) View.GONE else View.VISIBLE
        buildSection()
    }

    private fun row(vararg views: View): LinearLayout {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (v in views) r.addView(v, lp(0, -2, 1f, 3))
        return r
    }

    private fun toggleLabel(label: String, on: Boolean) = (if (on) "● " else "○ ") + label

    private fun buildSection() {
        sectionBody.removeAllViews()
        val s = service ?: return
        when (openSection) {
            "Bots" -> {
                val stageSet = s.stageSet()
                sectionBody.addView(text(13f, gold, true).apply { text = "On stage (" + stageSet.size + "/" + CrewService.MAX_STAGE_AVATARS + " max) · Moto G cap for smooth 3D" })
                sectionBody.addView(text(13f, dim).apply { text = "Tap a bot to talk to it. Hold to add/remove it on screen. Drag avatars anywhere; they stay put." })
                for (chunk in s.slots.chunked(2)) {
                    val views = chunk.map { b ->
                        pill((if (b.slug == s.activeSlug) "★ " else if (b.slug in stageSet) "● " else "○ ") + b.shortName + (if (b.provisional) " ·p" else ""), b.accent) { s.setActive(b.slug, announce = true, byChris = true); buildSection() }
                            .apply { setOnLongClickListener { s.toggleOnStage(b.slug); buildSection(); true } }
                    }
                    sectionBody.addView(row(*views.toTypedArray()))
                }
                sectionBody.addView(row(pill("3 on screen (max)") { s.stageAll(); buildSection() }, pill("Only active") { s.stageOnlyActive(); buildSection() }))
                sectionBody.addView(row(pill("Free all avatars") { stage.unpinAll() }))
                sectionBody.addView(text(12f, dim).apply { text = "·p = provisional art from Da Vinci. New bots appear here automatically when their slot is added." })
            }
            "Bot chat" -> {
                sectionBody.addView(text(13f, dim).apply { text = "Two bots talk through the dictation relay: each reply becomes the other bot's input. Max " + CrewService.MAX_BOT_CHAT_TURNS + " turns. Say \"Hey Crew, stop\" any time." })
                val others = s.slots.filter { it.slug != s.activeSlug }.take(8)
                for (chunk in others.chunked(2)) {
                    sectionBody.addView(row(*chunk.map { b -> pill(s.activeName() + " + " + b.shortName, b.accent) { s.startBotChat(s.activeSlug, b.slug, "whatever is on your mind today") } }.toTypedArray()))
                }
                sectionBody.addView(row(pill("Stop bot chat", Color.parseColor("#EF5350")) { s.endBotChat() }))
            }
            "Tools" -> {
                sectionBody.addView(text(13f, dim).apply { text = "Everything here stays on this phone unless you send it to a bot. Saved files go in each project's own folder." })
                sectionBody.addView(row(pill("Sketch on last photo") { s.lastPhoto?.let { openSketch(it, "sketch") } ?: s.command("take a picture with the back camera") },
                    pill("Pick image to sketch") { pickImages(10, false) }))
                sectionBody.addView(row(pill("Compare two designs") { pickImages(11, true) }, pill("Look at this") { if (needCamera()) s.command("look at this") }))
                sectionBody.addView(row(pill("Reference photo") { if (needCamera()) s.startProjectFlow("reference", "") }, pill("Scan document") { if (needCamera()) s.startProjectFlow("scan", "") }))
                sectionBody.addView(row(pill("Borrow camera colors") { if (needCamera()) s.command("palette") }, pill("Clear colors") { s.command("clear the palette") }))
                sectionBody.addView(row(pill("Report a bug") { s.startBugReport() }, pill("Backup status") { s.backupStatus() }))
                sectionBody.addView(row(pill("Quiet notes (" + s.quietNotes.size + ")") { s.readQuietNotes(); buildSection() }, pill("Call the team") { s.callTeam() }))
                sectionBody.addView(row(pill(toggleLabel("Driving mode", s.driving)) { s.setDriving(!s.driving); buildSection() }, pill(toggleLabel("Private mode", s.privateMode)) { s.setPrivateMode(!s.privateMode); buildSection() }))
                sectionBody.addView(row(pill(toggleLabel("Low power", s.lowPower)) { s.setLowPower(!s.lowPower); buildSection() },
                    pill(toggleLabel(s.activeName() + " as dot", s.dotMode(s.activeSlug))) { s.setDotMode(s.activeSlug, !s.dotMode(s.activeSlug)); buildSection() }))
                sectionBody.addView(text(12f, dim).apply { text = "Long-press an avatar for a gentle touch. Pinch an avatar to resize it. Tilt the phone to turn the active avatar." })
            }
            "Senses" -> {
                val avail = s.senses.available
                sectionBody.addView(text(13f, dim).apply { text = "This phone's body: " + avail.keys.joinToString(", ") })
                sectionBody.addView(text(14f, Color.WHITE).apply { tag = "live"; text = liveSenses() })
                sectionBody.addView(row(
                    pill(toggleLabel("Share senses", s.shareSenses)) { s.setShareSenses(!s.shareSenses); buildSection() },
                    pill(toggleLabel("Body reactions", s.reactionsOn)) { s.setReactions(!s.reactionsOn); buildSection() }))
                sectionBody.addView(row(
                    pill(toggleLabel("Location", s.shareLocation)) {
                        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 3)
                        else { s.setShareLocation(!s.shareLocation); buildSection() }
                    },
                    pill(toggleLabel("Flashlight", s.torchOn)) { s.setTorch(!s.torchOn); buildSection() }))
                if (Build.VERSION.SDK_INT >= 29 && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED)
                    sectionBody.addView(row(pill("Allow step counting") { requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), 4) }))
                sectionBody.addView(text(12f, dim).apply { text = "Nothing here is recorded or streamed. A small snapshot rides along with a question only while Share senses is on; location only when Location is on." })
            }
            "Settings" -> {
                sectionBody.addView(text(14f, Color.WHITE).apply { text = "Link: " + s.relay.state + "\nAddress: " + s.relay.current + "\nPaired for Wi-Fi: " + (if (s.relay.paired) "yes" else "no") })
                sectionBody.addView(row(pill("Pair (USB once)") { s.pairNow() }, pill("Test link") { s.testLink() }))
                val url = EditText(this).apply { setText(s.relay.current); setTextColor(Color.WHITE); setSingleLine(true); textSize = 14f }
                sectionBody.addView(url)
                sectionBody.addView(row(pill("Use this address") { s.setManualUrl(url.text.toString().trim().trimEnd('/')) }))
                sectionBody.addView(row(
                    pill(toggleLabel("Continuous listening", s.continuous)) { s.setContinuous(!s.continuous); buildSection() },
                    pill(toggleLabel("Bot voices from MiniME", s.neuralVoices)) { s.setNeuralVoices(!s.neuralVoices); buildSection() }))
                sectionBody.addView(text(12f, dim).apply { text = "Wake word runs on this phone (Vosk, offline). Mute releases the microphone completely. Voice requests never approve money, deletions, publishing or outside messages." })
            }
        }
    }

    private fun liveSenses(): String {
        val s = service ?: return ""
        val j = s.senses.snapshot(s.shareLocation)
        return j.keys().asSequence().joinToString("\n") { k -> k.replace('_', ' ') + ": " + j.get(k) }
    }

    private val sensesTick = object : Runnable {
        override fun run() {
            if (openSection == "Senses") sectionBody.findViewWithTag<TextView>("live")?.text = liveSenses()
            ui.postDelayed(this, 1000)
        }
    }

    // ---------- avatar callbacks ----------

    override fun onAvatarLongPress(slug: String) { service?.touched(slug) }

    override fun onAvatarScaled(slug: String, scale: Float) { getSharedPreferences("crew", Context.MODE_PRIVATE).edit().putFloat("scale-$slug", scale).apply() }

    // ---------- UiListener (screen effects requested by the service) ----------

    override fun onMarker(box: FloatArray?, label: String) { ui.post { marker.show(box, label); ui.postDelayed({ marker.show(null, "") }, 10000) } }
    override fun onDesign(bytes: ByteArray, bot: String) { ui.post { openSketch(bytes, "sketch", (service?.slot(bot)?.shortName ?: bot) + "'s design: draw on it and send it back") } }
    override fun onPalette(slug: String, colors: IntArray?) { ui.post { stage.setPalette(slug, colors) } }
    override fun onGather(seconds: Float) { ui.post { stage.gather(seconds) } }
    override fun onDotMode(slug: String, on: Boolean) { ui.post { stage.setUseDot(slug, on) } }
    override fun openTool(name: String) { ui.post { if (name == "compare") pickImages(11, true) else service?.lastPhoto?.let { openSketch(it, "sketch") } ?: pickImages(10, false) } }

    /** App screenshot for bug reports (the 3D avatar layer is a separate surface and may appear empty). */
    override fun captureScreen(): ByteArray? = try {
        val v = root
        val b = Bitmap.createBitmap((v.width / 2).coerceAtLeast(1), (v.height / 2).coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(b); c.scale(0.5f, 0.5f); v.draw(c)
        Images.png(b)
    } catch (_: Exception) { null }

    // ---------- sketch / compare ----------

    private fun openSketch(bytes: ByteArray, mode: String, title: String? = null) {
        val b = Images.decode(bytes) ?: return
        sketchMode = mode
        sketch.setBase(b)
        sketchTitle.text = title ?: if (mode == "compare") "Compare: A (left) and B (right). Mark them up, then send." else "Draw on it with your finger, then send it to " + (service?.activeName() ?: "the bot") + "."
        sketchPanel.visibility = View.VISIBLE
        stage.visibility = View.GONE
    }

    private fun closeSketch() { sketchPanel.visibility = View.GONE; stage.visibility = View.VISIBLE; sketch.setBase(null) }

    private fun sendSketch() {
        val b = sketch.export() ?: return
        val jpg = Images.jpeg(b)
        if (sketchMode == "compare") service?.sendDesign(jpg, "compare", "Chris wants you to compare design A (left) and design B (right). His marks, if any, are drawn on them. Which works better and why? Keep it short.")
        else service?.sendDesign(jpg, "design", "Chris drew on this design with his finger. Look at his marks and respond briefly.")
        closeSketch()
    }

    private fun saveSketch() {
        val b = sketch.export() ?: return
        val w = Store.saveBytes(this, "Pictures/LivingIcons/Sketches", "sketch_" + Store.stamp() + ".png", "image/png", Images.png(b))
        service?.let { if (w != null) Haptics.play(this, "success") }
        sketchTitle.text = if (w != null) "Saved: $w" else "Saving failed"
    }

    private fun pickImages(code: Int, multiple: Boolean) {
        try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*"; putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple) }, code) } catch (_: Exception) {}
    }

    private fun readUri(u: Uri): ByteArray? = try { contentResolver.openInputStream(u)?.use { it.readBytes() } } catch (_: Exception) { null }

    @Deprecated("deprecated")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris.add(cd.getItemAt(i).uri) } ?: data.data?.let { uris.add(it) }
        if (requestCode == 10) uris.firstOrNull()?.let { u -> readUri(u)?.let { openSketch(it, "sketch") } }
        if (requestCode == 11) {
            if (uris.size < 2) { AlertDialog.Builder(this).setMessage("Pick two images to compare (hold to select several).").setPositiveButton("OK", null).show(); return }
            val a = readUri(uris[0])?.let { Images.decode(it, 1000) }; val b = readUri(uris[1])?.let { Images.decode(it, 1000) }
            if (a != null && b != null) openSketch(Images.jpeg(Images.sideBySide(a, b)), "compare")
        }
    }

    // ---------- share into the app: copy to a chosen project's folder ----------

    override fun onNewIntent(i: Intent?) { super.onNewIntent(i); if (i?.action == Intent.ACTION_SEND) { if (service != null) handleShare(i) else pendingShare = i } }

    @Suppress("DEPRECATION")
    private fun handleShare(i: Intent) {
        val uri = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)) ?: return
        val mime = i.type ?: contentResolver.getType(uri) ?: "application/octet-stream"
        var name = "shared_" + Store.stamp()
        try { contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) name = c.getString(0) ?: name } } catch (_: Exception) {}
        val projects = Projects.known.toTypedArray()
        val opts = if (mime.startsWith("image/")) projects + "Sketch on it (don't save)" else projects
        AlertDialog.Builder(this).setTitle("Copy \"$name\" to which project?")
            .setItems(opts) { _, w ->
                if (w < projects.size) service?.copyShared(uri, mime, name, projects[w])
                else readUri(uri)?.let { openSketch(it, "sketch") }
            }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------- idle dimming ----------

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean { lastTouch = SystemClock.uptimeMillis(); if (dimmedNow) setDim(false); return super.dispatchTouchEvent(ev) }

    private fun setDim(on: Boolean) {
        dimmedNow = on; stage.dimmed = on
        window.attributes = window.attributes.apply { screenBrightness = if (on) 0.15f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    }

    private val idleTick = object : Runnable {
        override fun run() {
            val s = service
            val busy = s != null && (s.speaking || s.thinking || s.botChat != null || s.hearing.isNotEmpty() || s.micState.contains("listening to you"))
            if (busy) lastTouch = SystemClock.uptimeMillis()
            val idle = SystemClock.uptimeMillis() - lastTouch > 120_000 && sketchPanel.visibility != View.VISIBLE
            if (idle != dimmedNow) setDim(idle)
            ui.postDelayed(this, 3000)
        }
    }

    override fun onAvatarTap(slug: String) { val s = service ?: return; s.setActive(slug, announce = true, byChris = true); s.talkNow() }

    override fun onDotTap() { service?.talkNow() }

    override fun onAvatarMoved(slug: String, fx: Float, fy: Float, pinned: Boolean) {
        getSharedPreferences("crew", Context.MODE_PRIVATE).edit().putString("pos-$slug", "$fx,$fy,$pinned").apply()
    }

    private fun savedPositions(): Map<String, Triple<Float, Float, Boolean>> {
        val p = getSharedPreferences("crew", Context.MODE_PRIVATE)
        val out = HashMap<String, Triple<Float, Float, Boolean>>()
        for ((k, v) in p.all) if (k.startsWith("pos-") && v is String) {
            val parts = v.split(",")
            if (parts.size == 3) out[k.removePrefix("pos-")] = Triple(parts[0].toFloatOrNull() ?: continue, parts[1].toFloatOrNull() ?: continue, parts[2] == "true")
        }
        return out
    }

    // ---------- refresh ----------

    override fun onStateChanged() { ui.post { refresh() } }

    private fun chip(label: String, color: Int) = text(12f, Color.WHITE, true).apply {
        text = label; isSingleLine = true; background = round(Color.argb(90, Color.red(color), Color.green(color), Color.blue(color)), 14, color)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    private fun refresh() {
        val s = service ?: return
        // stage
        if (s.stageChanged != stageSig) {
            stageSig = s.stageChanged
            val set = s.stageSet()
            stage.setStage(s.slots.filter { it.slug in set }, s.activeSlug, savedPositions())
            val pr = getSharedPreferences("crew", Context.MODE_PRIVATE)
            for (b in s.slots) { stage.setUseDot(b.slug, s.dotMode(b.slug)); stage.setScale(b.slug, pr.getFloat("scale-" + b.slug, 1f)) }
            for (b in s.slots) s.mood(b.slug)?.let { stage.setMood(b.slug, it) }
            if (openSection == "Bots") buildSection()
        }
        stage.setActive(s.activeSlug)
        stage.faceState = when {
            s.muted -> AvatarStageView.IDLE
            s.speaking -> AvatarStageView.SPEAKING
            s.thinking -> AvatarStageView.THINKING
            s.micState.contains("listening to you") || s.micState.contains("continuous") -> AvatarStageView.LISTENING
            else -> AvatarStageView.IDLE
        }
        stage.ringColor = when {
            s.privacy || s.userMuted -> Color.parseColor("#EF5350")
            s.micBusy -> Color.parseColor("#FF9800")
            s.congestionMuted -> Color.parseColor("#FFB300")
            s.thinking -> Color.parseColor("#FFB300")
            s.speaking -> null
            s.micState.contains("listening to you") || s.micState.contains("continuous") -> Color.parseColor("#66BB6A")
            else -> null
        }
        stage.chatSpeaker = s.chatSpeaker; stage.chatListener = s.chatListener
        stage.eyesClosed = s.privacy; stage.micBusy = s.micBusy; stage.calm = s.driving; stage.warm = s.lowPower || s.hot
        // vc9 voice print: mic level is forced flat while muted, congested, or mic-busy.
        stage.micSilenced = s.userMuted || s.congestionMuted || s.micBusy
        stage.micLevel = if (stage.micSilenced) 0f else s.micLevel
        stage.speakingBotSlug = s.speakingBotSlug
        stage.speakLevel = if (s.speaking) s.speakLevel else 0f
        // chips
        chips.removeAllViews()
        fun add(v: View) { chips.addView(v, LinearLayout.LayoutParams(-2, -2).apply { setMargins(0, dp(4), dp(6), dp(4)) }) }
        when {
            s.userMuted -> add(chip("MIC OFF", Color.parseColor("#EF5350")))
            s.micBusy -> add(chip("MIC BUSY", Color.parseColor("#FF9800")))
            s.congestionMuted -> add(chip("CONGESTED · WAITING FOR FLOOR", Color.parseColor("#FFB300")))
            else -> add(chip("MIC ON", Color.parseColor("#66BB6A")))
        }
        add(chip(if (s.cameraOn) "CAMERA " + (if (s.useFront) "FRONT" else "REAR") else "CAMERA OFF", if (s.cameraOn) Color.parseColor("#EF5350") else Color.parseColor("#546E7A")))
        add(chip(s.relay.state, if (s.relay.state.startsWith("connected")) Color.parseColor("#26A69A") else Color.parseColor("#FFB300")))
        add(chip(if (s.continuous) "CONTINUOUS" else "WAKE: HEY CREW", violet))
        val slot = s.slot()
        val mood = s.mood(s.activeSlug)
        add(chip((slot?.shortName ?: "Crew") + (if (mood != null) " · " + mood + (if (s.moodStale(s.activeSlug)) " (stale)" else "") else ""), slot?.accent ?: gold))
        s.botChat?.let { add(chip("BOT CHAT " + it, gold)) }
        add(chip(s.floorState(), if (s.floorState() == "FLOOR OPEN") Color.parseColor("#546E7A") else gold)) // vc7 floor control
        s.watchingBy?.let { add(chip("WATCHING: " + (s.slot(it)?.shortName ?: it), Color.parseColor("#EF5350"))) }
        if (s.privacy) add(chip("PRIVACY: MIC + CAMERA OFF", Color.parseColor("#90A4AE")))
        if (s.privateMode) add(chip("PRIVATE MODE", Color.parseColor("#AB47BC")))
        if (s.driving) add(chip("DRIVING", Color.parseColor("#29B6F6")))
        if (s.lowPower) add(chip("LOW POWER", Color.parseColor("#8D6E63")))
        if (s.hot) add(chip("PHONE WARM", Color.parseColor("#FF7043")))
        if (s.faceDown) add(chip("FACE DOWN · SILENT", Color.parseColor("#78909C")))
        if (s.quietNotes.isNotEmpty()) add(chip("✉ " + s.quietNotes.size + " quiet", gold).apply { setOnClickListener { s.readQuietNotes() } })
        add(chip("mic: " + s.micState, Color.parseColor("#455A64")))
        // heads-up
        val hu = s.relay.headsUp
        headsUp.visibility = if (hu != null) View.VISIBLE else View.GONE
        headsUpText.text = hu ?: ""
        // camera
        previewBox.visibility = if (s.cameraOn) View.VISIBLE else View.GONE
        camBadge.text = "● CAMERA " + (if (s.useFront) "FRONT" else "REAR") + " · " + s.cameraState + (s.watchingBy?.let { " · " + (s.slot(it)?.shortName ?: it) + " watching" } ?: "")
        muteBtn.text = if (s.muted) "Unmute mic" else "Mute mic"
        camBtn.text = if (s.cameraOn) "Camera off" else "Camera"
        hearing.text = if (s.hearing.isNotEmpty()) "hearing: " + s.hearing else ""
        // conversation
        val sig = s.turns.size.toString() + "|" + s.turns.joinToString("|") { it.status + it.source + (it.reaction ?: "") }
        if (sig != turnSig) {
            turnSig = sig
            convo.removeAllViews()
            if (s.turns.isEmpty()) convo.addView(text(15f, dim).apply {
                text = "Say \"Hey Crew\" or a bot's name (\"Ada, …\"), tap an avatar, or tap the bouncing dot.\nTry: \"Ada, turn on continuous listening\" · \"Da Vinci, take a picture with the back camera\" · \"let Ada and Da Vinci talk about the dock\"."
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            for (t in s.turns) convo.addView(bubble(t, s))
            convoScroll.post { convoScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun bubble(t: CrewService.Turn, s: CrewService): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val isChris = t.kind == "chris"
        val isNote = t.kind == "note"
        val accent = s.slots.find { it.shortName == t.speaker }?.accent ?: gold
        val meta = text(11f, if (isNote) dim else accent).apply {
            text = when { isChris -> "You" + (if (t.status.isNotEmpty()) " · " + t.status else ""); isNote -> ""; else -> t.source + (if (t.kind == "reaction") " · body reaction" else if (t.kind == "bot-chat") " · bot chat" else "") }
            visibility = if (isNote) View.GONE else View.VISIBLE
        }
        val body = text(16f, if (isNote) dim else Color.WHITE).apply {
            text = t.text
            // vc10: selectable text swallows long-press, so bubbles use long-press for emoji tapbacks.
            setTextIsSelectable(isNote)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = when { isChris -> round(Color.parseColor("#3A2C7A"), 16); isNote -> null; else -> round(card2, 16, accent) }
            if (isNote) { textSize = 13f; gravity = Gravity.CENTER; ellipsize = TextUtils.TruncateAt.END }
        }
        if (t.quiet) meta.text = meta.text.toString() + " · quiet note"
        t.signal?.let { meta.text = meta.text.toString() + " · " + it }
        wrap.addView(meta)
        wrap.addView(body, LinearLayout.LayoutParams(-2, -2))
        // vc10: long-press a chat bubble for a compact emoji tapback picker.
        if (!isNote) {
            val openPicker = View.OnLongClickListener { showReactionPicker(body, t, s); true }
            body.setOnLongClickListener(openPicker)
            wrap.setOnLongClickListener(openPicker)
        }
        t.reaction?.let { emoji ->
            val pillView = text(14f, Color.WHITE).apply {
                text = emoji
                setPadding(dp(8), dp(2), dp(8), dp(2))
                background = round(Color.parseColor("#3A3358"), 12, accent)
                setOnClickListener { s.reactToTurn(t, emoji) } // tap the pill to toggle it off
            }
            wrap.addView(pillView, LinearLayout.LayoutParams(-2, -2).apply { gravity = if (isChris) Gravity.END else Gravity.START; setMargins(dp(6), dp(2), dp(6), 0) })
        }
        for ((title, url) in t.cards) wrap.addView(pill("↗ " + title, accent) { try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {} }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.START; setMargins(0, dp(4), 0, 0) })
        wrap.gravity = when { isChris -> Gravity.END; isNote -> Gravity.CENTER_HORIZONTAL; else -> Gravity.START }
        wrap.layoutParams = LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(4), 0, dp(4)) }
        (body.layoutParams as LinearLayout.LayoutParams).gravity = wrap.gravity
        (meta.layoutParams as LinearLayout.LayoutParams).gravity = wrap.gravity
        return wrap
    }

    private var reactionPopup: PopupWindow? = null

    /** vc10: compact floating emoji row, Grok Bot tapback style. */
    private fun showReactionPicker(anchor: View, t: CrewService.Turn, s: CrewService) {
        reactionPopup?.dismiss()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            // vc11: solid opaque dark surface so chat text behind the picker never bleeds through.
            background = round(Color.parseColor("#FF181426"), 22, Color.parseColor("#FF6E63A6"))
        }
        val popup = PopupWindow(row, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.parseColor("#FF181426")))
        }
        for (emoji in listOf("👍", "❤️", "🎉", "😂", "✅", "👀")) {
            row.addView(text(22f, Color.WHITE).apply {
                text = emoji
                setPadding(dp(8), dp(4), dp(8), dp(4))
                if (t.reaction == emoji) background = round(Color.parseColor("#553A2C7A"), 14)
                setOnClickListener { s.reactToTurn(t, emoji); popup.dismiss() }
            })
        }
        reactionPopup = popup
        popup.showAsDropDown(anchor, 0, -anchor.height - dp(52))
    }

    override fun onResume() { super.onResume(); stage.onResume(); stage.startTicking(); ui.post(sensesTick); lastTouch = SystemClock.uptimeMillis(); ui.post(idleTick); ui.post(voiceTick) }

    override fun onPause() { stage.stopTicking(); stage.onPause(); ui.removeCallbacks(sensesTick); ui.removeCallbacks(idleTick); ui.removeCallbacks(voiceTick); if (dimmedNow) setDim(false); super.onPause() }

    /** vc9: copy live mic and bot-speech levels onto the stage about 25 times a second, without rebuilding the screen. */
    private val voiceTick = object : Runnable {
        override fun run() {
            val s = service
            if (s != null) {
                stage.micSilenced = s.userMuted || s.congestionMuted || s.micBusy
                stage.micLevel = if (stage.micSilenced) 0f else s.micLevel
                stage.speakingBotSlug = s.speakingBotSlug
                stage.speakLevel = if (s.speaking) s.speakLevel else 0f
            }
            ui.postDelayed(this, 40)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val ok = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            1 -> { if (service == null) startCrew() else service?.permissionsChanged() }
            2 -> if (ok) service?.setCameraOn(true)
            3 -> if (ok) { service?.setShareLocation(true); buildSection() }
            4 -> { service?.permissionsChanged(); buildSection() }
        }
    }

    override fun onDestroy() {
        service?.uiListener = null
        service?.listener = null; service?.moodListener = null; service?.reactListener = null; service?.rollListener = null
        try { unbindService(conn) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { service?.attachPreview(st) }
    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { service?.attachPreview(null); return true }
    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
}
