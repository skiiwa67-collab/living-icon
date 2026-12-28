package com.skiiwa.crewassistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.AudioAttributes
import android.media.ImageReader
import android.media.MediaPlayer
import android.media.audiofx.Visualizer
import android.media.ToneGenerator
import android.media.AudioManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Living Icons Phone Avatars service: the phone is the bots' body.
 * Ears: WakeEngine (always on, on-device "Hey Crew" + full transcription; never stops while talking; Mute releases the mic).
 * Voice: each bot's own neural voice from MiniME when reachable, else Android TextToSpeech with the bot's pitch/rate. One speech queue.
 * Eyes: front/rear camera. Senses: SenseHub. Brain: the crew relay on MiniME (team bots when wired, otherwise the local model, always labeled).
 */
class CrewService : Service(), WakeEngine.Listener, SenseHub.Listener {

    interface Listener { fun onStateChanged() }

    /** Screen-side effects the service asks for (the activity draws them). */
    interface UiListener {
        fun onMarker(box: FloatArray?, label: String)
        fun onDesign(bytes: ByteArray, bot: String)
        fun captureScreen(): ByteArray?
        fun onPalette(slug: String, colors: IntArray?)
        fun onGather(seconds: Float)
        fun onDotMode(slug: String, on: Boolean)
        fun openTool(name: String)
    }

    inner class LocalBinder : Binder() { val service: CrewService get() = this@CrewService }

    class Turn(val speaker: String, val text: String, var source: String, val kind: String, var status: String = "", val at: Long = System.currentTimeMillis()) {
        var cards: List<Pair<String, String>> = emptyList()
        var quiet = false
        var signal: String? = null
        // vc7 floor control: who spoke, to whom, and whether this was Chris talking or bots talking.
        var speakerType = if (kind == "chris") "human" else if (kind == "note") "app" else "bot"
        var speakerId = if (kind == "chris") "chris" else if (kind == "note") "app" else speaker
        var addressee = if (kind == "chris") "" else "chris"
        var exchangeKind = "human_to_bot"
        var reaction: String? = null   // vc10: Chris's long-press emoji tapback on this bubble
    }

    /** vc7 one-bot lock: an address tag opens it for one bot; the roger beep, silence, or Chris's stop releases it. */
    private class FloorLock(val ownerSlug: String, val addressee: String, val openedAtMs: Long)

    companion object {
        const val TAG = "CrewAssistant"
        const val MAX_BOT_CHAT_TURNS = 8
        const val MAX_STAGE_AVATARS = 3  // vc8: intentional 3-avatar cap for Moto G GPU & readability
        const val FLOOR_MAX_MS = 90_000L // silence / idle timeout: a lock can never wedge
        const val LATE_POLL_FAST_MS = 400L
        const val LATE_POLL_IDLE_MS = 2000L
        private val YES = Regex("^(yes|yeah|yep|sure|okay|ok|go ahead|do it|please|alright|all right|you can|go for it)\\b")
        private val NO = Regex("^(no|nope|not now|don'?t|nah|never mind|cancel)\\b")
        private val APPROVAL = Regex("\\b(pay|payment|buy|purchase|spend|transfer|withdraw|send money|delete|remove|erase|wipe|publish|post it|send (an |the )?(email|message|text)|approve|approval)\\b")
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val net = Executors.newSingleThreadExecutor()
    private val side = Executors.newSingleThreadExecutor()
    private val voiceNet = Executors.newSingleThreadExecutor()
    // vc6: messages go out in parallel (no waiting for the previous answer); late team answers are picked up on their own
    private val askNet = Executors.newCachedThreadPool() // sends return in well under a second; never a fixed-size queue
    private val sttNet = Executors.newSingleThreadExecutor() // vc12: one utterance at a time to MiniME Whisper
    /** vc12: MiniME Whisper (/v1/stt) is ready and is the hands-free transcriber; false = on-device Vosk fallback. */
    @Volatile var relaySttReady = false; private set
    var sttEngine = ""; private set
    private var sttProbes = 0
    private var inFlight = 0
    /** A message the team has, whose answer comes later: who it went to, Chris's words, and whether it was already a handoff. */
    private class Waiting(val turn: Turn?, val at: Long, val bot: String, val text: String, val hop: Int)
    private val waitingTurns = HashMap<String, Waiting>()
    private val lateAck = mutableSetOf<String>()
    private val lateSeen = HashSet<String>()
    private val latePoll = object : Runnable {
        override fun run() {
            val ack = lateAck.toList()
            side.execute {
                val r = relay.request("/v1/late" + (if (ack.isNotEmpty()) "?ack=" + ack.joinToString(",") else ""), null, 8000)
                main.post {
                    if (r != null && r.code == 200) {
                        lateAck.removeAll(ack.toSet())
                        val bodyJson = try { JSONObject(r.body) } catch (_: Exception) { null }
                        applySharedFloor(bodyJson?.optJSONObject("floor"))
                        val arr = bodyJson?.optJSONArray("late")
                        if (arr != null) for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val rid = o.optString("request_id"); lateAck.add(rid)
                            if (!lateSeen.add(rid)) continue
                            val w = waitingTurns.remove(rid)
                            w?.turn?.status = "answered by the team"
                            if (!o.has("source")) o.put("source", "team")
                            handleReply(o, o.optString("bot", w?.bot ?: activeSlug), "chat", w?.text, w?.hop ?: 1, late = true)
                        }
                    }
                    val cutoff = SystemClock.uptimeMillis() - 20 * 60_000L
                    waitingTurns.entries.removeAll { it.value.at < cutoff }
                    main.removeCallbacks(this)
                    if (waitingTurns.isNotEmpty() || lateAck.isNotEmpty()) main.postDelayed(this, LATE_POLL_FAST_MS)
                    else if (sharedFloorOwner != null) main.postDelayed(this, LATE_POLL_IDLE_MS)
                }
            }
        }
    }
    var listener: Listener? = null
    private val prefs by lazy { getSharedPreferences("crew", Context.MODE_PRIVATE) }

    lateinit var relay: RelayClient; private set
    lateinit var senses: SenseHub; private set
    private lateinit var wake: WakeEngine
    var slots: List<BotSlot> = emptyList(); private set

    var userMuted = true; private set // vc9: mic starts muted until Chris taps Unmute
    val muted: Boolean get() = userMuted
    var congestionMuted = false; private set
    var congestionReason = ""; private set
    var micBusy = false; private set
    var continuous = false; private set
    var micState = "starting"; private set
    var cameraOn = false; private set
    var cameraState = "off"; private set
    var useFront = false; private set
    var torchOn = false; private set
    var activeSlug = "da-vinci"; private set
    var speaking = false; private set
    @Volatile var micLevel = 0f; private set          // vc9: live mic RMS 0..1 for the voice print
    @Volatile var speakingBotSlug: String? = null; private set
    @Volatile var speakLevel = 0f; private set        // vc9: live bot-speech amplitude 0..1
    var thinking = false; private set
    var hearing = ""; private set
    var watchingBy: String? = null; private set
    var botChat: String? = null; private set
    var chatSpeaker: String? = null; private set
    var chatListener: String? = null; private set
    var driving = false; private set
    var privateMode = false; private set
    var privacy = false; private set
    var faceDown = false; private set
    var lowPower = false; private set
    var hot = false; private set
    val quietNotes = ArrayList<Turn>()
    var lastPhoto: ByteArray? = null; private set
    var uiListener: UiListener? = null
    private var interrupted: List<Pair<String, String>> = emptyList()
    private var pendingProjectKind: String? = null
    private var pendingProject: String? = null
    private var pendingBug: String? = null
    private var faceDownNoted = false
    private var lowBatterySent = false
    private var lightState = ""; private var lightCandidate = ""; private var lightCount = 0
    var shareSenses = true; private set
    var shareLocation = false; private set
    var reactionsOn = false; private set // vc11: unsolicited body/pickup/compass voice reactions default off
    var neuralVoices = true; private set
    val turns = ArrayList<Turn>()
    var stageChanged = 0; private set

    private var awaitUntil = 0L
    private var lastChrisAt = 0L
    private var lastPartialAt = 0L
    private var ttsText = ""
    private var lastSpoken: Pair<String, String>? = null
    private var speakEndAt = 0L
    private var pendingCamera: String? = null
    private var pendingCameraBot: String? = null
    private val conversationId = UUID.randomUUID().toString()
    private var chatA = ""; private var chatB = ""; private var chatTopic = ""; private var chatTurns = 0; private var chatLast = ""
    private val reactCooldown = HashMap<String, Long>()
    private var lastInteraction = 0L
    private var watchUntil = 0L
    private val speechQueue = ArrayDeque<Pair<String, String>>()

    // vc7/vc8 floor control (local lock + shared cross-device floor board)
    private var floorLock: FloorLock? = null
    private var sharedFloorOwner: String? = null
    private var sharedFloorTarget: String? = null
    private var sharedFloorPing: String? = null
    private var sharedFloorDevice: String? = null
    private var sharedFloorOpenedAtMs: Long = 0L
    private var floorBeeping = false
    private var currentAddressee = "chris"
    private var pendingAddressee = "chris"
    private val recentBotSpeech = ArrayList<Pair<String, Long>>() // what the phone's bots just said out loud (self-echo guard)
    // vc10: last ~2 spoken bot replies with the time each finished, for the post-speech echo-text guard.
    private val recentBotFinished = ArrayList<Pair<String, Long>>()
    private val echoGuardMs = 1200L
    private val releaseEchoGuard = Runnable { if (!speaking) wake.updatePlaybackGuard(false) }
    private val floorTimeout = Runnable { if (floorLock != null && !speaking && !floorBeeping) releaseFloor("silence") }
    private var player: MediaPlayer? = null

    // Accuracy (vc5): after "Hey Crew" (on its own) or Talk now, the request itself is transcribed by the phone's
    // standard Android speech recognizer; the offline wake engine pauses for those seconds and resumes right after.
    // Everything else (wake word, barge-in while talking, continuous mode) stays on the offline engine, whose
    // back-to-back fragments are joined into one sentence before they're used.
    private var sr: SpeechRecognizer? = null
    var dictating = false; private set
    private val joinBuf = StringBuilder()
    private val flushJoin = Runnable { val t = joinBuf.toString().trim(); joinBuf.setLength(0); if (t.isNotEmpty()) joinedUtterance(t) }

    // vc11: a finalized utterance that is only a short opener ("okay", "yeah", "hold on") is held ~3.5 s so it joins the rest of the sentence.
    private var openerHold: String? = null
    private val OPENER_HOLD_MS = 3500L
    private val shortOpeners = setOf("okay", "ok", "hey", "hi", "so", "well", "um", "uh", "wait", "hold on", "and", "but", "alright", "yeah")
    private val openerAffirm = setOf("okay", "ok", "yeah", "alright")
    private val openerRelease = Runnable { releaseOpener() }

    private fun isShortOpener(t: String): Boolean {
        val n = BotSlots.words(t).joinToString(" ")
        if (n.isEmpty() || n.contains("crew")) return false
        if (n in shortOpeners) return true
        val parts = n.split(" ")
        return parts.size <= 3 && parts.all { it in shortOpeners || ("hold " + it) == "hold on" } && parts.none { it == "stop" }
    }

    private fun joinedUtterance(t: String) {
        val held = openerHold
        if (held != null) {
            main.removeCallbacks(openerRelease)
            openerHold = null
            val w = BotSlots.words(t)
            val urgent = t.lowercase(Locale.US).contains("hey crew") || Regex("^(stop|quiet|be quiet|enough|stop talking|mute)\\b").containsMatchIn(t.lowercase())
            if (urgent) { heard(t); return }
            val joined = held.trimEnd(',', '.', ' ') + ", " + t
            if (isShortOpener(joined)) { holdOpener(joined); return }
            heard(joined)
            return
        }
        if (isShortOpener(t) && !Regex("^(stop|quiet|mute)\\b").containsMatchIn(t.lowercase())) { holdOpener(t); return }
        heard(t)
    }

    private fun holdOpener(t: String) {
        openerHold = t
        hearing = t; changed()
        main.removeCallbacks(openerRelease); main.postDelayed(openerRelease, OPENER_HOLD_MS)
    }

    private fun releaseOpener() {
        val held = openerHold ?: return
        openerHold = null
        hearing = ""
        val n = BotSlots.words(held).joinToString(" ")
        val pendingYesNo = pendingCamera != null || pendingProjectKind != null || pendingBug != null
        if (pendingYesNo && n in openerAffirm) { heard(held); return }
        // Pure filler with no follow-up: drop it, no bubble and no /v1/ask.
        Log.i(TAG, "vc11 dropped lone short opener")
        changed()
    }

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewTexture: SurfaceTexture? = null
    @Volatile private var latestJpeg: ByteArray? = null
    @Volatile private var latestJpegAt = 0L

    var moodListener: ((String, String) -> Unit)? = null
    var reactListener: ((String, String?, Float?) -> Unit)? = null
    var rollListener: ((Float) -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        relay = RelayClient(this)
        senses = SenseHub(this, this)
        wake = WakeEngine(this, this)
        slots = BotSlots.all(this)
        activeSlug = lastChrisBot()
        continuous = prefs.getBoolean("continuous", false)
        shareSenses = prefs.getBoolean("shareSenses", true)
        shareLocation = prefs.getBoolean("shareLocation", false)
        // vc11: new key so existing installs that stored the old "reactions"=true also start with motion chatter off.
        reactionsOn = prefs.getBoolean("reactions_vc11", false)
        neuralVoices = prefs.getBoolean("neuralVoices", true)
        driving = prefs.getBoolean("driving", false)
        privateMode = prefs.getBoolean("privateMode", false)
        lowPower = prefs.getBoolean("lowPower", false)
        registerReceiver(powerReceiver, IntentFilter().apply { addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED); addAction(Intent.ACTION_BATTERY_CHANGED) })
        main.postDelayed(lightTick, 5000)
        startInForeground()
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "crew:listen").apply { acquire() }
        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            tts?.language = Locale.US
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { main.post { speechDone() } }
                @Deprecated("deprecated") override fun onError(id: String?) { main.post { speechDone() } }
            })
        }
        senses.start()
        startEars()
        side.execute { relay.failover(); syncSlots(); syncMoods(); main.post { changed() } }
        main.postDelayed(healthTick, 30000)
        main.postDelayed(sttProbe, 1500) // vc12: find MiniME Whisper right away instead of waiting for the first health tick
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /** The bot Chris last talked to (survives restarts). Bot-to-bot chats never change it. */
    private fun lastChrisBot(): String =
        prefs.getString("lastChrisBot", prefs.getString("active", null))?.takeIf { s -> slots.any { it.slug == s } } ?: (slots.firstOrNull()?.slug ?: "da-vinci")

    private fun rememberChrisBot(slug: String) { prefs.edit().putString("lastChrisBot", slug).apply() }

    private val healthTick = object : Runnable {
        override fun run() {
            side.execute {
                noteSttHealth(relay.request("/v1/health", null, 6000))
                val fl = relay.request("/v1/floor", null, 4000)
                val flJson = if (fl != null && fl.code == 200) try { JSONObject(fl.body) } catch (_: Exception) { null } else null
                syncMoods()
                main.post { applySharedFloor(flJson); changed() }
            }
            if (waitingTurns.isEmpty()) main.post(latePoll) // also catches answers to messages sent before a restart
            main.postDelayed(this, 30000)
        }
    }

    private fun startInForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("crew", "Living Icons Phone Avatars", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = when {
            userMuted -> "Microphone off (muted)"
            micBusy -> "Microphone busy (held by another app)"
            congestionMuted -> "Congested · waiting for floor (" + congestionReason + ")"
            cameraOn -> "Listening for \"Hey Crew\" · camera " + (if (useFront) "FRONT" else "REAR") + " on"
            else -> "Listening for \"Hey Crew\""
        }
        val n: Notification = Notification.Builder(this, "crew")
            .setContentTitle("Living Icons Phone Avatars").setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(open).setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 30) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (cameraOn) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            try { startForeground(1, n, type) } catch (e: Exception) { Log.w(TAG, "fgs", e); startForeground(1, n) }
        } else startForeground(1, n)
    }

    private fun changed() { listener?.onStateChanged() }

    fun slot(slug: String = activeSlug): BotSlot? = slots.find { it.slug == slug }
    fun activeName(): String = slot()?.shortName ?: "Crew"
    fun mood(slug: String): String? = prefs.getString("mood-$slug", null)
    fun moodStale(slug: String): Boolean = prefs.getBoolean("moodStale-$slug", false)

    fun reloadSlots() { slots = BotSlots.all(this, reload = true); stageChanged++; changed() }

    // ---------- ears ----------

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startEars() {
        if (muted) { micState = "muted (microphone off)"; changed(); return }
        if (!hasMic()) { micState = "no microphone permission"; changed(); return }
        Thread { if (wake.prepare()) main.post { if (!muted) { wake.start(); updateMicState() } } }.start()
    }

    fun permissionsChanged() { if (!wake.isRunning && !muted) startEars(); senses.stop(); senses.start(); changed() }

    private fun updateMicState() {
        micState = when {
            userMuted -> "muted (microphone off)"
            micBusy -> "mic busy (held by another app)"
            congestionMuted -> "congested · waiting for floor (" + congestionReason + ")"
            dictating -> "on · listening to you (phone speech recognizer)"
            !wake.ready -> micState
            speaking -> "on · speaking (still listening for \"Hey Crew\")"
            thinking -> "on · waiting for " + activeName()
            botChat != null -> "on · bot chat (say \"Hey Crew, stop\")"
            SystemClock.uptimeMillis() < awaitUntil -> "on · listening to you" + earsTag()
            continuous -> "on · continuous (no wake word needed)" + earsTag()
            else -> "on · waiting for \"Hey Crew\" or a bot's name" + earsTag()
        }
        changed()
    }

    fun toggleMute() {
        userMuted = !userMuted
        if (!userMuted && privacy) privacy = false
        if (userMuted) {
            endDictation(resume = false); wake.stop(); stopSpeech(); awaitUntil = 0L; endBotChat()
            // vc9 mute flush: drop any half-buffered pre-mute phrase so it can never fire.
            main.removeCallbacks(flushJoin)
            joinBuf.setLength(0)
            main.removeCallbacks(openerRelease); openerHold = null
            hearing = ""
            micLevel = 0f
        } else startEars()
        updateMicState()
        startInForeground()
    }

    /** Same as tapping the dot or the Talk button: listen for a request without the wake word. */
    fun talkNow() {
        if (userMuted) return
        if (micBusy) { note("Microphone is busy (held by another app). End the other call first."); return }
        if (speaking) stopSpeech()
        awaitUntil = SystemClock.uptimeMillis() + 9000
        rememberChrisBot(activeSlug)
        senses.vibrate(30)
        updateMicState()
        startDictation()
    }

    private fun startDictation() {
        if (muted || privacy || dictating || !SpeechRecognizer.isRecognitionAvailable(this)) return
        if (speaking) stopSpeech(keep = true)
        main.removeCallbacks(flushJoin); joinBuf.setLength(0)
        dictating = true
        wake.stop() // the phone recognizer needs the microphone; the wake engine resumes when it's done
        try {
            sr = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(p: Bundle?) { updateMicState() }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(v: Float) {}
                    override fun onBufferReceived(b: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(code: Int) { endDictation(resume = true) }
                    override fun onResults(r: Bundle?) {
                        val t = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                        endDictation(resume = true)
                        if (t.isNotEmpty()) { awaitUntil = SystemClock.uptimeMillis() + 3000; heard(t) }
                    }
                    override fun onPartialResults(r: Bundle?) {
                        r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { hearing = it; changed() }
                    }
                    override fun onEvent(t: Int, b: Bundle?) {}
                })
                startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                })
            }
        } catch (e: Exception) { Log.w(TAG, "dictation", e); endDictation(resume = true) }
        updateMicState()
    }

    private fun endDictation(resume: Boolean) {
        if (!dictating) return
        dictating = false
        try { sr?.destroy() } catch (_: Exception) {}
        sr = null
        hearing = ""
        if (resume && !muted && !privacy) startEars()
        updateMicState()
    }

    override fun onEngineState(state: String) { main.post { if (dictating && state == "stopped") return@post; if (state != "listening") { micState = state; changed() } else updateMicState() } }

    override fun onMicLevel(level: Float) {
        micLevel = if (userMuted || congestionMuted || micBusy) 0f else level.coerceIn(0f, 1f)
    }

    override fun onMicBusyChanged(busy: Boolean) {
        main.post {
            if (micBusy == busy) return@post
            micBusy = busy
            if (busy) {
                main.removeCallbacks(flushJoin)
                joinBuf.setLength(0)
                hearing = ""
            }
            updateMicState()
            startInForeground()
        }
    }

    override fun onWake(heardPartial: String) {
        main.post {
            if (userMuted || dictating || micBusy) return@post
            // "Hey Crew" is never spoken by the app (replies are cleaned), so hearing it while talking means Chris.
            if (speaking) stopSpeech(keep = true)
            if (botChat != null) endBotChat()
            if (faceDown) faceDown = false
            val last = lastChrisBot()
            if (last != activeSlug) setActive(last, announce = false, byChris = true)
            awaitUntil = SystemClock.uptimeMillis() + 9000
            senses.vibrate(35)
            updateMicState()
        }
    }

    override fun onPartial(text: String) { main.post { if (userMuted || dictating || micBusy || echoGuardActive()) return@post; lastPartialAt = SystemClock.uptimeMillis(); if (SystemClock.uptimeMillis() < awaitUntil || continuous) { hearing = text; changed() } } }

    override fun onUtterance(text: String) { main.post { onVoskText(text) } }

    // ---------- vc12: MiniME Whisper speech-to-text ----------

    /** Reads stt.ready from a /v1/health answer (any status code; health is 503 when only Ollama is down). */
    private fun noteSttHealth(r: RelayClient.Resp?) {
        val stt = try { r?.let { JSONObject(it.body).optJSONObject("stt") } } catch (_: Exception) { null }
        val ready = stt?.optBoolean("ready") == true
        val engine = stt?.optString("engine").orEmpty()
        main.post { setRelayStt(ready, engine) }
    }

    private fun setRelayStt(on: Boolean, engine: String = sttEngine) {
        if (engine.isNotEmpty()) sttEngine = engine
        if (relaySttReady == on) return
        relaySttReady = on
        wake.relayStt = on
        Log.i(TAG, "vc12 hands-free transcriber: " + (if (on) "MiniME $sttEngine" else "on-device Vosk"))
        if (!on && hearing.startsWith("listening") || !on && hearing.startsWith("transcribing")) hearing = ""
        updateMicState()
    }

    /** Probes /v1/health every 6 s (up to ~1 min) until Whisper reports ready; the 30 s health tick keeps re-checking after. */
    private val sttProbe = object : Runnable {
        override fun run() {
            side.execute {
                noteSttHealth(relay.request("/v1/health", null, 5000))
                main.post { if (!relaySttReady && ++sttProbes < 10) main.postDelayed(this, 6000) }
            }
        }
    }

    override fun onVadState(state: String) {
        main.post {
            val vadLabel = hearing.startsWith("listening") || hearing.startsWith("transcribing")
            when (state) {
                "listening" -> if (!userMuted && !micBusy && !dictating && !echoGuardActive() && joinBuf.isEmpty() && openerHold == null) { hearing = "listening…"; changed() }
                "transcribing" -> if (!userMuted && !micBusy && !dictating && (vadLabel || hearing.isEmpty())) { hearing = "transcribing…"; changed() }
                else -> if (vadLabel) { hearing = ""; changed() }
            }
        }
    }

    override fun onUtteranceWav(wav: ByteArray) {
        main.post {
            val now = SystemClock.uptimeMillis()
            val vadLabel = hearing.startsWith("listening") || hearing.startsWith("transcribing")
            // Never transcribe while muted, while another app holds the mic, during Talk now, or during/just after bot speech.
            if (userMuted || micBusy || dictating || !relaySttReady || speaking || now - speakEndAt < 1200) {
                if (vadLabel) { hearing = ""; changed() }
                return@post
            }
            sttNet.execute {
                val text = relay.transcribeWav(wav)
                main.post {
                    if (hearing.startsWith("listening") || hearing.startsWith("transcribing")) hearing = ""
                    if (text == null) {
                        // MiniME unreachable (unplugged, relay down): fall back to on-device listening at once.
                        setRelayStt(false)
                        note("MiniME speech engine didn't answer, so I switched to on-device listening. Please say that again.")
                        changed(); return@post
                    }
                    if (text.isNotBlank()) onVoskText(text) else changed()
                }
            }
        }
    }

    /** vc12: which engine is transcribing hands-free speech, for the mic status line. */
    private fun earsTag(): String = if (relaySttReady) " · Whisper on MiniME" else " · on-device"

    /** Joins back-to-back offline fragments (short pauses) into one sentence. Barge-in while talking stays instant. */
    /** vc10: true while a bot is speaking and for ~1200 ms after it finishes. */
    private fun echoGuardActive(): Boolean = speaking || SystemClock.uptimeMillis() - speakEndAt < echoGuardMs

    private fun onVoskText(text: String) {
        if (userMuted || dictating || micBusy) return
        if (echoGuardActive()) { Log.i(TAG, "vc10 echo guard: dropped utterance during/after bot speech"); return }
        if (speaking || SystemClock.uptimeMillis() - speakEndAt < 1200) { heard(text); return }
        if (joinBuf.isNotEmpty()) joinBuf.append(' ')
        joinBuf.append(text)
        hearing = joinBuf.toString(); changed()
        main.removeCallbacks(flushJoin); main.postDelayed(flushJoin, 1100)
    }

    private fun similar(a: String, b: String): Boolean {
        val wa = BotSlots.words(a).toSet(); val wb = BotSlots.words(b).toSet()
        if (wa.isEmpty()) return false
        return wa.count { it in wb }.toFloat() / wa.size > 0.6f
    }

    private val ambientBlips = setOf("huh", "uh", "um", "hmm", "mm", "ah")
    private val echoStopWords = setOf("the", "a", "an", "and", "or", "to", "of", "i", "you", "it", "is", "that", "this", "in", "on", "for", "we", "me", "my", "your", "so", "be", "are")

    private fun contentWords(s: String) = BotSlots.words(s).filter { it !in echoStopWords }

    /** vc10: utterance within ~6 s of a bot finishing, with strong overlap or a near-echo substring of that reply. */
    private fun isRecentBotEcho(text: String, now: Long): Boolean {
        val heardWords = BotSlots.words(text)
        if (heardWords.isEmpty()) return false
        val heardNorm = heardWords.joinToString(" ")
        val heardContent = contentWords(text)
        for ((reply, finishedAt) in recentBotFinished.toList()) {
            if (now - finishedAt > 6000) continue
            val replyNorm = BotSlots.words(reply).joinToString(" ")
            if (heardNorm.length >= 6 && (replyNorm.contains(heardNorm) || heardNorm.contains(replyNorm))) return true
            if (heardContent.isEmpty()) continue
            val replySet = contentWords(reply).toSet()
            val overlap = heardContent.count { it in replySet }.toFloat() / heardContent.size
            if (overlap >= 0.55f) return true
        }
        return false
    }

    private fun heard(raw: String) {
        hearing = ""
        if (userMuted || micBusy) return
        val now = SystemClock.uptimeMillis()
        // vc12: display keeps Chris's own words (Whisper punctuation/capitals, leading bot name); text is for matching.
        val display = raw.trim()
        val text = display.lowercase(Locale.US)
        val oneWord = BotSlots.words(text)
        if (oneWord.size == 1 && oneWord[0] in ambientBlips) { Log.i(TAG, "vc10 dropped 1-word ambient blip"); return }
        if (!text.contains("hey crew") && isRecentBotEcho(text, now) &&
            !Regex("^(stop|quiet|be quiet|enough|stop talking|wait|hold on)\b").containsMatchIn(text)) {
            Log.i(TAG, "vc10 dropped acoustic echo of recent bot reply")
            return
        }
        // vc8 device-aware muting: during congestion (another device/bot holds the shared floor), stay quiet except for explicit stop / Hey Crew.
        if (congestionMuted && !text.contains("hey crew") && !Regex("^(stop|quiet|be quiet|enough|stop talking)\b").containsMatchIn(text)) return
        // vc7: a bot's own spoken playback (including its leading address tag) is never taken as Chris talking.
        if (!text.contains("hey crew") && recentBotSpeech.any { now - it.second < 15000 && similar(text, it.first) } &&
            !Regex("^(stop|quiet|be quiet|enough|stop talking|wait|hold on)\b").containsMatchIn(text)) return
        if (speaking || now - speakEndAt < 1200) {
            if (similar(text, ttsText) && !text.contains("hey crew")) return
            if (speaking) {
                if (Regex("^(stop|quiet|be quiet|enough|stop talking|wait|hold on)\\b").containsMatchIn(text) && !ttsText.lowercase().contains("stop")) { stopSpeech(keep = true); endBotChat(); releaseFloor("stop"); updateMicState() }
                return
            }
        }
        var words = BotSlots.words(text)
        var directed = now < awaitUntil || continuous
        val hc = words.indexOfFirst { it == "crew" || it == "cru" }
        if (hc >= 1 && words[hc - 1] == "hey") {
            words = words.drop(hc + 1); directed = true
            val last = lastChrisBot(); if (last != activeSlug) setActive(last, announce = false, byChris = true)
        } else if (words.firstOrNull() in setOf("hey", "okay", "ok", "hi")) { if (words.size > 1 && BotSlots.matchAt(slots, words, 1) != null) words = words.drop(1) }
        // vc7 name trigger: a leading "Chris" is an address to Chris, never a bot request.
        if (words.firstOrNull() == "chris" && words.size > 1 && BotSlots.matchAt(slots, words, 1) == null) { words = words.drop(1) }
        // vc11: "ask <bot> ..." at the very start is an explicit address to that bot.
        if (words.size > 1 && words[0] == "ask" && BotSlots.matchAt(slots, words, 1) != null) words = words.drop(1)
        val named = BotSlots.matchAt(slots, words, 0)
        if (named != null && (words.size > named.second || directed)) {
            // Only Chris naming a bot moves the floor. (Bot playback that opens with a name was dropped above as self-echo.)
            setActive(named.first.slug, announce = false, byChris = true)
            words = words.drop(named.second)
            directed = true
        }
        if ((pendingCamera != null || pendingProjectKind != null || pendingBug != null) && now - lastInteraction < 60000) directed = true
        if (!directed) return
        lastChrisAt = now
        lastInteraction = now
        awaitUntil = 0L
        rememberChrisBot(activeSlug)
        val cmd = words.joinToString(" ")
        if (cmd.isBlank()) { awaitUntil = now + 9000; senses.vibrate(25); updateMicState(); startDictation(); return }
        command(cmd, display)
    }

    // ---------- voice commands (to whichever bot is active or named) ----------

    private fun has(cmd: String, re: String) = Regex(re).containsMatchIn(cmd)

    private val SWITCH = Regex("\\b(switch|swap|change|hand|pass|transfer|put|connect|bring|go)\\b.*\\b(over|to|on|in|through|up)\\b|\\b(talk|speak|chat) (to|with)\\b|^(get|give) me\\b")
    // vc11: a switch only happens when the switch command opens the utterance (after an optional greeting / "please").
    // A bot name or "talk to <bot>" embedded mid-sentence ("yeah ada found the problem", "... I want to talk to ada ...") never switches or takes the floor.
    private val SWITCH_LEAD = setOf("hey", "hi", "okay", "ok", "please", "so", "well", "now", "can", "could", "would", "will", "you", "i", "want", "wanna", "to", "let", "lets", "let's", "me")
    private val SWITCH_START = Regex("^(switch|swap|change|hand|pass|transfer|put|connect|bring|go)\b.*\b(over|to|on|in|through|up)\b|^(talk|speak|chat) (to|with)\b|^(get|give) me\b")
    private fun switchAtStart(c: String): Boolean {
        if (!SWITCH.containsMatchIn(c)) return false
        val w = BotSlots.words(c).toMutableList()
        while (w.isNotEmpty() && w[0] in SWITCH_LEAD) w.removeAt(0)
        return SWITCH_START.containsMatchIn(w.joinToString(" "))
    }
    private val SWITCH_FILLER = setOf("on", "please", "now", "and", "then", "thanks", "thank", "you", "over", "in", "up", "here", "line", "the", "phone")

    /** Typed or spoken request. Local device commands run here; everything else goes to the bot. */
    fun command(cmd: String, display: String? = null) {
        val c = cmd.lowercase().trim()
        // vc12: the bubble and the text the bot receives keep Chris's own words ("Eve, how are you doing?");
        // local voice-command matching still uses the stripped lowercase cmd.
        val shown = display?.trim()?.takeIf { it.isNotEmpty() } ?: cmd
        lastInteraction = SystemClock.uptimeMillis()
        pendingBug?.let { st -> pendingBug = null; chris(shown, "done"); finishBugReport(st, cmd); return }
        pendingProjectKind?.let { kind ->
            val proj = pendingProject
            if (proj == null) {
                val m = Projects.match(c)
                if (m != null) { chris(shown, "done"); pendingProject = m; sayLocal("Save this " + label(kind) + " under " + m + "? Say yes or no."); return }
                if (NO.containsMatchIn(c)) { chris(shown, "done"); pendingProjectKind = null; note("Cancelled."); return }
            } else {
                if (YES.containsMatchIn(c)) { chris(shown, "done"); pendingProjectKind = null; pendingProject = null; doProjectCapture(kind, proj); return }
                if (NO.containsMatchIn(c)) { chris(shown, "done"); pendingProjectKind = null; pendingProject = null; note("Not saved."); return }
            }
        }
        pendingCamera?.let { facing ->
            if (YES.containsMatchIn(c)) { val bot = pendingCameraBot ?: activeSlug; pendingCamera = null; pendingCameraBot = null; chris(shown, "done"); setFacing(facing == "front"); setCameraOn(true); startWatch(bot); return }
            if (NO.containsMatchIn(c)) { pendingCamera = null; pendingCameraBot = null; ask(shown, null, "chat"); return }
        }
        when {
            has(c, "^(stop|quiet|be quiet|enough|cancel|stop talking)$|stop (the )?(bot )?chat|end (the )?chat") -> { chris(shown, "done"); stopSpeech(keep = true); endBotChat(); releaseFloor("stop"); note("Stopped. Say \"continue\" to hear the rest.") }
            has(c, "^(continue|go on|keep going|carry on|go ahead and finish)\\b|finish what you were saying") -> { chris(shown, "done"); resumeSpeech() }
            has(c, "^remember( that)? .+|^(please )?remember .+") -> { val m = c.replace(Regex("^(please )?remember( that)? "), ""); rememberIt(m) }
            has(c, "driving mode off|(done|stopped|finished) driving|not driving") -> { chris(shown, "done"); setDriving(false) }
            has(c, "driving mode|i'?m driving") -> { chris(shown, "done"); setDriving(true) }
            has(c, "private mode off|back on the record|end private mode") -> { chris(shown, "done"); setPrivateMode(false) }
            has(c, "private mode|off the record|go private") -> { chris(shown, "done"); setPrivateMode(true) }
            has(c, "privacy( mode)?( on)?$|go dark|(mic|microphone) and camera off|camera and (mic|microphone) off") -> { chris(shown, "done"); setPrivacy(true) }
            has(c, "(low power|power sav(er|ing))( mode)? off|normal power") -> { chris(shown, "done"); setLowPower(false) }
            has(c, "low power|power sav(er|ing)") -> { chris(shown, "done"); setLowPower(true) }
            has(c, "dismiss the team|end (the )?(team )?meeting|send (them|everyone) back") -> { chris(shown, "done"); uiListener?.onGather(0f); note("Team dismissed.") }
            has(c, "call the team|team meeting|gather (everyone|the team|the crew)|call everyone") -> { chris(shown, "done"); callTeam() }
            has(c, "(show|use) (your|the) dot|dot mode|become (a|your) dot|switch to (your )?dot") -> { chris(shown, "done"); setDotMode(activeSlug, true) }
            has(c, "(show|use) (your|the) avatar|avatar mode|back to (your )?avatar|switch to (your )?avatar") -> { chris(shown, "done"); setDotMode(activeSlug, false) }
            has(c, "^(look at (this|that)|what is (this|that)|what'?s (this|that)|what am i holding|can you see (this|that)|find (the|this|that) )") -> { chris(shown, "done"); lookAtThis(c) }
            has(c, "clear (the )?(palette|colou?rs)|remove (the )?(palette|colou?rs)|(palette|colou?rs) off") -> { chris(shown, "done"); uiListener?.onPalette(activeSlug, null); note("Palette removed; original colors back.") }
            has(c, "palette|(pick|grab|take|borrow|get) (the |some )?colou?rs") -> { chris(shown, "done"); borrowPalette() }
            has(c, "reference (photo|picture|pic|shot)") -> { chris(shown, "done"); startProjectFlow("reference", c) }
            has(c, "scan (this|the|a|my)? ?(document|whiteboard|white board|page|paper|board|sheet|receipt)") -> { chris(shown, "done"); startProjectFlow("scan", c) }
            has(c, "report (a|this)? ?bug|bug report|file a bug|log a bug") -> { chris(shown, "done"); startBugReport() }
            has(c, "backup status|how are (the|my) backups|backups? (ok|okay|status)") -> { chris(shown, "done"); backupStatus() }
            has(c, "quiet notes|read (me )?(my |the )?notes|any notes") -> { chris(shown, "done"); readQuietNotes() }
            has(c, "compare (the |these |two |both )*(designs|pictures|images|versions)") -> { chris(shown, "done"); uiListener?.openTool("compare") }
            has(c, "(draw|sketch|mark up|markup) (on )?(it|this|that|the design|the picture)|open (the )?sketch") -> { chris(shown, "done"); uiListener?.openTool("sketch") }
            has(c, "^(repeat|say) (that|it) again|^repeat( that)?$|^what did you say") -> { chris(shown, "done"); lastSpoken?.let { enqueueSpeech(it.first, it.second) } ?: note("Nothing to repeat yet.") }
            has(c, "continuous") && has(c, "\\b(off|stop|end|disable|no more)\\b") -> { chris(shown, "done"); setContinuous(false) }
            has(c, "continuous") -> { chris(shown, "done"); setContinuous(true) }
            has(c, "(picture|photo|screenshot|screen shot|snapshot|\\bpic\\b|selfie)") && has(c, "(take|snap|grab|get|capture|shoot)") -> {
                chris(shown, "done")
                takePhoto(if (has(c, "front|selfie")) true else if (has(c, "back|rear")) false else useFront)
            }
            has(c, "stop (watching|looking|observing)|quit watching") -> { chris(shown, "done"); stopWatch() }
            has(c, "(watch|observe|keep an eye on|look at) (what i'?m doing|me|what i am doing)|^watch this") -> { chris(shown, "done"); if (!cameraOn) setCameraOn(true); startWatch(activeSlug) }
            has(c, "(flash ?light|torch)") -> { chris(shown, "done"); setTorch(!has(c, "\\boff\\b")) }
            has(c, "(switch|flip|change) (the )?camera") -> { chris(shown, "done"); switchCamera() }
            has(c, "(use|turn on|open) (the )?(front|back|rear) camera") -> { chris(shown, "done"); setFacing(has(c, "front")); if (!cameraOn) setCameraOn(true) }
            has(c, "(turn|switch|shut) off (the )?camera|camera off|close (the )?camera") -> { chris(shown, "done"); setCameraOn(false) }
            has(c, "(turn|switch) on (the )?camera|camera on|open (the )?camera") -> { chris(shown, "done"); setCameraOn(true) }
            has(c, "^mute|(mute|turn off) (the )?(mic|microphone)") -> { chris(shown, "done"); toggleMute() }
            has(c, "(stop sharing|don'?t share|turn off) (my )?location") -> { chris(shown, "done"); setShareLocation(false) }
            has(c, "(share|send|use) (my )?location") -> { chris(shown, "done"); setShareLocation(true) }
            has(c, "(bring|show) (everyone|everybody|all (the )?bots|the whole (team|crew))") -> { chris(shown, "done"); stageAll() }
            has(c, "(talk to each other|bot chat|have a chat|chat with each other|talk together|start a chat)") || (has(c, "\\b(talk|chat)\\b") && botsIn(c).size >= 2) -> {
                chris(shown, "done")
                val found = botsIn(c)
                val a = found.getOrNull(0) ?: activeSlug
                val b = found.getOrNull(1) ?: (if (a != activeSlug) activeSlug else slots.firstOrNull { it.slug != a }?.slug) ?: return
                val topic = Regex("about (.+)$").find(c)?.groupValues?.get(1) ?: "whatever is on your mind today"
                startBotChat(a, b, topic)
            }
            switchAtStart(c) && botsIn(c).size == 1 -> {
                // "switch me over to Da Vinci", "put Tycho on", "hand me over to Eve", "I want to talk to Saxon (about ...)"
                val to = botsIn(c)[0]
                val w = BotSlots.words(c)
                var at = 0; var len = 0
                while (at < w.size) { val mm = BotSlots.matchAt(slots, w, at); if (mm != null && mm.first.slug == to) { len = mm.second; break }; at++ }
                val rest = w.drop(at + len).filterNot { it in SWITCH_FILLER }
                setActive(to, announce = rest.isEmpty(), byChris = true); rememberChrisBot(to)
                if (rest.isEmpty()) chris(shown, "done") else ask(shown, null, "chat", bot = to)
            }
            has(c, "where am i|my location|which way am i|what direction") -> senses.requestLocation { ask(shown, null, "chat", forceSenses = true) }
            else -> ask(shown, null, "chat")
        }
    }

    private fun chris(text: String, status: String): Turn {
        val t = Turn("Chris", text, "you", "chris", status)
        t.speakerType = "human"; t.speakerId = "chris"; t.addressee = activeSlug; t.exchangeKind = "human_to_bot"
        turns.add(t); trim(); changed(); return t
    }

    private fun botsIn(c: String): List<String> {
        val w = BotSlots.words(c)
        val out = ArrayList<String>()
        var i = 0
        while (i < w.size) {
            val m = BotSlots.matchAt(slots, w, i)
            if (m != null) { if (m.first.slug !in out) out.add(m.first.slug); i += m.second } else i++
        }
        return out
    }

    private fun note(text: String) { turns.add(Turn("App", text, "app", "note")); trim(); changed() }

    private fun trim() { while (turns.size > 80) turns.removeAt(0) }

    fun setContinuous(on: Boolean) {
        continuous = on; prefs.edit().putBoolean("continuous", on).apply()
        note(if (on) "Continuous listening on: just talk, no wake word needed." else "Continuous listening off: say \"Hey Crew\" or a bot's name first.")
        updateMicState()
    }

    fun setShareSenses(on: Boolean) { shareSenses = on; prefs.edit().putBoolean("shareSenses", on).apply(); changed() }
    fun setReactions(on: Boolean) { reactionsOn = on; prefs.edit().putBoolean("reactions_vc11", on).apply(); changed() }
    fun setNeuralVoices(on: Boolean) { neuralVoices = on; prefs.edit().putBoolean("neuralVoices", on).apply(); changed() }
    fun setShareLocation(on: Boolean) {
        if (on && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            note("Location needs a one-time permission: open Senses and tap Location."); return
        }
        shareLocation = on; prefs.edit().putBoolean("shareLocation", on).apply()
        if (on) senses.requestLocation { changed() }
        note(if (on) "Location sharing on (one fix per question)." else "Location sharing off.")
    }

    /** byChris = Chris chose this bot (tap, name, menu). Bot-to-bot turns pass false so Chris's last bot stays put. */
    fun setActive(slug: String, announce: Boolean, byChris: Boolean) {
        if (slots.none { it.slug == slug }) return
        val changedBot = slug != activeSlug
        activeSlug = slug
        prefs.edit().putString("active", slug).apply()
        if (byChris) rememberChrisBot(slug)
        val stage = stageSet().toMutableSet()
        if (stage.add(slug)) saveStage(stage)
        if (changedBot && announce) note("Now talking to " + activeName() + ".")
        stageChanged++
        changed()
    }

    private fun capStage(raw: Collection<String>): Set<String> {
        val valid = raw.filter { x -> slots.any { it.slug == x } }
        val ordered = LinkedHashSet<String>()
        if (slots.any { it.slug == activeSlug }) ordered.add(activeSlug)
        for (x in valid) {
            if (ordered.size >= MAX_STAGE_AVATARS) break
            ordered.add(x)
        }
        return ordered
    }

    fun stageSet(): Set<String> {
        val s = prefs.getStringSet("stage", null)?.toSet() ?: setOf("da-vinci", "ada")
        return capStage(s)
    }

    fun saveStage(s: Set<String>) { prefs.edit().putStringSet("stage", HashSet(capStage(s))).apply(); stageChanged++; changed() }
    fun toggleOnStage(slug: String) {
        val s = stageSet().toMutableSet()
        if (slug in s && slug != activeSlug) {
            s.remove(slug)
        } else if (slug !in s) {
            if (s.size >= MAX_STAGE_AVATARS) {
                val drop = s.firstOrNull { it != activeSlug }
                if (drop != null) {
                    s.remove(drop)
                    note("Stage cap is $MAX_STAGE_AVATARS avatars for smooth Moto G performance. Swapped " + (slot(drop)?.shortName ?: drop) + " out for " + (slot(slug)?.shortName ?: slug) + ".")
                }
            }
            s.add(slug)
        }
        saveStage(s)
    }
    fun stageAll() { saveStage(capStage(listOf(activeSlug) + slots.map { it.slug })) }
    fun stageOnlyActive() { saveStage(setOf(activeSlug)) }

    // ---------- speaking: one queue ----------

    private fun clean(text: String) = text.replace(Regex("(?i)\\bhey,?\\s+cr(ew|u)\\b"), "hey team").replace(Regex("[*#_\u0060]"), "")

    /** vc7: every spoken bot utterance opens with a named address tag ("Chris, ..." or "Da Vinci, ..."). */
    private fun addressed(text: String, addressee: String): String {
        val name = if (addressee == "chris") "Chris" else (slot(addressee)?.shortName ?: addressee)
        val w = BotSlots.words(text)
        if (addressee == "chris" && w.firstOrNull() == "chris") return text
        if (w.firstOrNull() == "chris" || BotSlots.matchAt(slots, w, 0) != null) return text // already opens with an address tag (repeat / continue)
        return name + ", " + text.trimStart()
    }

    private fun enqueueSpeech(text: String, botSlug: String) {
        if (text.isBlank()) return
        // vc7/vc8 one-bot lock: while another bot holds the local or shared floor, clamp silent (keep in history, do not speak or steal).
        // vc11: the bot Chris is talking to (activeSlug) is not held back by another bot's stale local floor lock.
        floorLock?.let { if (it.ownerSlug != botSlug && !(botSlug == activeSlug && botChat == null) && SystemClock.uptimeMillis() - it.openedAtMs < FLOOR_MAX_MS) { note((slot(botSlug)?.shortName ?: botSlug) + " waited: " + (slot(it.ownerSlug)?.shortName ?: it.ownerSlug) + " has the floor."); return } }
        otherBotHasSharedFloor(botSlug)?.let { owner ->
            // vc11: if this is the bot Chris is talking to on this phone, a shared floor held by another bot does not silence it.
            if (botSlug != activeSlug || botChat != null) {
            note((slot(botSlug)?.shortName ?: botSlug) + " clamped silent: " + (slot(owner)?.shortName ?: owner) + " holds shared floor.")
            return
            }
        }
        val spoken = addressed(clean(text), pendingAddressee)
        currentAddressee = pendingAddressee
        if (faceDown) {
            interrupted = interrupted + (spoken to botSlug)
            if (!faceDownNoted) { faceDownNoted = true; note("Speech is silenced while the phone is face down. Pick it up and say \"continue\" to hear it.") }
            return
        }
        speechQueue.addLast(spoken to botSlug)
        openFloor(botSlug, pendingAddressee)
        if (!speaking) playNext()
    }

    private fun playNext() {
        val (text, bot) = speechQueue.removeFirstOrNull() ?: return
        ttsText = text
        lastSpoken = text to bot
        speaking = true
        speakingBotSlug = bot
        main.removeCallbacks(releaseEchoGuard)
        wake.updatePlaybackGuard(true) // vc10: Vosk does not hear the bot's own speaker
        speakLevel = 0f
        speechCadence = true
        main.removeCallbacks(speakTick)
        main.post(speakTick)
        recentBotSpeech.add(text to SystemClock.uptimeMillis()); while (recentBotSpeech.size > 6) recentBotSpeech.removeAt(0)
        openFloor(bot, currentAddressee)
        updateMicState()
        val s = slot(bot)
        if (neuralVoices && s != null && s.json.optJSONObject("voice")?.optString("neural").orEmpty().isNotEmpty()) {
            voiceNet.execute {
                val r = try { relay.requestBytes("/v1/tts", JSONObject().put("bot", bot).put("text", text), 12000) } catch (_: Exception) { null }
                main.post { if (!speaking) return@post; if (r != null) playAudio(r) else androidSpeak(text, s) }
            }
        } else androidSpeak(text, s)
    }

    private fun androidSpeak(text: String, s: BotSlot?) {
        if (!ttsReady) { speechDone(); return }
        releaseSpeechViz()
        speechCadence = true // TextToSpeech does not expose raw PCM
        tts?.setPitch(s?.pitch ?: 1f)
        tts?.setSpeechRate(s?.rate ?: 1f)
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "crew-" + SystemClock.uptimeMillis())
    }

    private fun playAudio(bytes: ByteArray) {
        try {
            val f = File(cacheDir, "voice.mp3"); f.writeBytes(bytes)
            player?.release()
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setDataSource(f.absolutePath)
                setOnCompletionListener { main.post { speechDone() } }
                setOnErrorListener { _, _, _ -> main.post { speechDone() }; true }
                prepare(); start()
                attachSpeechViz(audioSessionId)
            }
        } catch (e: Exception) { Log.w(TAG, "voice", e); speechDone() }
    }

    private fun stopSpeech(keep: Boolean = false) {
        if (keep && speaking) interrupted = listOfNotNull(lastSpoken) + speechQueue.toList()
        speechQueue.clear()
        if (speaking && ttsText.isNotEmpty()) recentBotSpeech.add(ttsText to SystemClock.uptimeMillis())
        tts?.stop()
        try { player?.stop() } catch (_: Exception) {}
        clearSpeakingLevel()
        if (speaking) { speaking = false; speakEndAt = SystemClock.uptimeMillis(); noteBotFinished() }
        main.removeCallbacks(releaseEchoGuard)
        main.postDelayed(releaseEchoGuard, echoGuardMs)
    }

    private fun noteBotFinished() {
        if (ttsText.isEmpty()) return
        recentBotFinished.add(ttsText to SystemClock.uptimeMillis())
        while (recentBotFinished.size > 2) recentBotFinished.removeAt(0)
    }

    private fun speechDone() {
        val wasSpeaking = speaking
        speaking = false
        if (speechQueue.isEmpty()) clearSpeakingLevel()
        speakEndAt = SystemClock.uptimeMillis()
        if (wasSpeaking) noteBotFinished()
        if (speechQueue.isEmpty()) {
            main.removeCallbacks(releaseEchoGuard)
            main.postDelayed(releaseEchoGuard, echoGuardMs)
        }
        if (speechQueue.isNotEmpty()) { playNext(); return }
        // vc7: the roger beep closes the speaking bot's turn, then the floor opens.
        if (wasSpeaking && floorLock != null) rogerBeepThenRelease()
        if (botChat != null && wasSpeaking) main.postDelayed({ nextBotChatTurn() }, 1400)
        else if (wasSpeaking && botChat == null) awaitUntil = SystemClock.uptimeMillis() + (if (pendingCamera != null || ttsText.trim().endsWith("?")) 10000 else 5000) // short follow-up window
        updateMicState()
    }

    // ---------- asking the crew ----------


    // ---------- vc9 voice print ----------

    private var speechViz: Visualizer? = null
    private var speechCadence = true
    private val speakTick = object : Runnable {
        override fun run() {
            if (!speaking || speakingBotSlug == null) { speakLevel = 0f; return }
            if (speechCadence) {
                val tt = SystemClock.uptimeMillis() / 1000.0
                val cadence = abs(sin(tt * 8.6)) * (0.55 + 0.45 * abs(sin(tt * 3.1)))
                speakLevel = (0.22 + 0.70 * cadence).toFloat().coerceIn(0f, 1f)
            }
            main.postDelayed(this, 40)
        }
    }

    private fun clearSpeakingLevel() {
        speakingBotSlug = null
        speakLevel = 0f
        speechCadence = true
        main.removeCallbacks(speakTick)
        releaseSpeechViz()
    }

    private fun releaseSpeechViz() {
        try { speechViz?.enabled = false } catch (_: Exception) {}
        try { speechViz?.release() } catch (_: Exception) {}
        speechViz = null
    }

    /** Live amplitude from the MediaPlayer session. Falls back to the cadence envelope if Visualizer is unavailable. */
    private fun attachSpeechViz(session: Int) {
        releaseSpeechViz()
        speechCadence = true
        if (session == 0) return
        try {
            val v = Visualizer(session)
            val range = Visualizer.getCaptureSizeRange()
            v.captureSize = range[0]
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                    val w = waveform ?: return
                    if (w.isEmpty() || !speaking) return
                    var acc = 0.0
                    for (b in w) {
                        val sample = (b.toInt() and 0xFF) - 128
                        acc += sample * sample.toDouble()
                    }
                    val rms = sqrt(acc / w.size) / 128.0
                    val gated = if (rms < 0.015) 0f else ((rms - 0.015) / 0.32).toFloat().coerceIn(0f, 1f)
                    speakLevel = gated
                    speechCadence = false
                }
                override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {}
            }, (Visualizer.getMaxCaptureRate() / 2).coerceAtLeast(1000), true, false)
            v.enabled = true
            speechViz = v
        } catch (_: Exception) {
            releaseSpeechViz()
            speechCadence = true
        }
    }

    /** Deterministic per-bot acoustic signature: hue plus 17 bar-profile weights, carried beside the floor ping. */
    fun voicePrintTag(slug: String): String {
        var h = 0
        for (c in slug) h = 31 * h + c.code
        h = h and 0x7fffffff
        val hue = h % 360
        val bars = (0 until 17).joinToString("-") { i ->
            val w = 35 + ((h ushr (i % 13)) xor (i * 29) xor (h / (i + 5))) % 65
            w.toString()
        }
        return "vp:$slug:h$hue:$bars"
    }

    // ---------- vc7 floor control ----------

    private fun openFloor(owner: String, addressee: String) {
        val cur = floorLock
        val isNew = cur == null || cur.ownerSlug != owner || cur.addressee != addressee
        floorLock = FloorLock(owner, addressee, if (cur != null && cur.ownerSlug == owner) cur.openedAtMs else SystemClock.uptimeMillis())
        if (congestionMuted) { congestionMuted = false; congestionReason = "" }
        main.removeCallbacks(floorTimeout); main.postDelayed(floorTimeout, FLOOR_MAX_MS)
        if (isNew) {
            // vc8 floor-ping protocol: post "floor taken target <bot>" to shared board across devices
            side.execute {
                val r = relay.request("/v1/floor", JSONObject()
                    .put("action", "take")
                    .put("owner", owner)
                    .put("target", addressee)
                    .put("device", Build.MODEL)
                    .put("voice_print", voicePrintTag(owner)), 4000)
                if (r != null && r.code == 200) {
                    val fl = try { JSONObject(r.body).optJSONObject("floor") } catch (_: Exception) { null }
                    main.post { applySharedFloor(fl) }
                }
            }
        }
        changed()
    }

    private fun releaseFloor(why: String) {
        val prevOwner = floorLock?.ownerSlug ?: sharedFloorOwner
        val hadLocal = floorLock != null
        floorLock = null
        main.removeCallbacks(floorTimeout)
        if (hadLocal || why == "stop") {
            side.execute {
                val r = relay.request("/v1/floor", JSONObject()
                    .put("action", "release")
                    .put("owner", prevOwner ?: "")
                    .put("reason", why)
                    .put("device", Build.MODEL), 4000)
                if (r != null && r.code == 200) {
                    val fl = try { JSONObject(r.body).optJSONObject("floor") } catch (_: Exception) { null }
                    main.post { applySharedFloor(fl) }
                }
            }
        }
        if (hadLocal) changed()
    }

    private fun otherBotHasSharedFloor(botSlug: String): String? {
        val owner = sharedFloorOwner ?: return null
        if (owner.isEmpty() || owner == botSlug) return null
        if (floorLock?.ownerSlug == owner) return null
        if (SystemClock.uptimeMillis() - sharedFloorOpenedAtMs > FLOOR_MAX_MS) {
            sharedFloorOwner = null; sharedFloorTarget = null; sharedFloorPing = null
            if (congestionMuted) { congestionMuted = false; congestionReason = ""; updateMicState(); startInForeground() }
            return null
        }
        return owner
    }

    private fun applySharedFloor(fl: JSONObject?) {
        if (fl == null) return
        val st = fl.optString("state", "open")
        val owner = fl.optString("owner", "").trim()
        val target = fl.optString("target", "").trim()
        val ping = fl.optString("ping", "").trim()
        val dev = fl.optString("device", "").trim()
        val prevCong = congestionMuted
        if (st == "taken" && owner.isNotEmpty()) {
            if (sharedFloorOwner != owner) sharedFloorOpenedAtMs = SystemClock.uptimeMillis()
            sharedFloorOwner = owner
            sharedFloorTarget = target.ifEmpty { "chris" }
            sharedFloorPing = ping
            sharedFloorDevice = dev
            // Device-aware muting: if another bot/device holds the shared floor (not our local speech), enter congestion pause (NOT shutdown).
            val remoteHeld = floorLock == null || floorLock?.ownerSlug != owner
            congestionMuted = remoteHeld
            congestionReason = if (remoteHeld) (slot(owner)?.shortName ?: owner) else ""
            if (remoteHeld) {
                main.removeCallbacks(latePoll)
                main.postDelayed(latePoll, if (waitingTurns.isNotEmpty() || lateAck.isNotEmpty()) LATE_POLL_FAST_MS else LATE_POLL_IDLE_MS)
            }
        } else {
            sharedFloorOwner = null; sharedFloorTarget = null; sharedFloorPing = null; sharedFloorDevice = null
            congestionMuted = false; congestionReason = ""
        }
        if (prevCong != congestionMuted) {
            updateMicState()
            startInForeground()
        } else {
            changed()
        }
    }

    private fun rogerBeepThenRelease() {
        floorBeeping = true
        side.execute {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
                tg.startTone(ToneGenerator.TONE_PROP_ACK, 160)
                Thread.sleep(260)
                tg.release()
            } catch (e: Exception) { Log.w(TAG, "roger beep", e) }
            main.post { floorBeeping = false; if (!speaking && speechQueue.isEmpty()) releaseFloor("beep") }
        }
    }

    /** vc7: a handoff happens only when Chris himself named the target bot. */
    private fun chrisNamed(chrisText: String?, to: String): Boolean {
        if (chrisText == null) return false
        return botsIn(chrisText.lowercase()).contains(to)
    }

    /** Status-chip text: "FLOOR OPEN" or "FLOOR: Ada → Chris". */
    fun floorState(): String {
        val f = floorLock
        if (f != null) {
            val to = if (f.addressee == "chris") "Chris" else (slot(f.addressee)?.shortName ?: f.addressee)
            return "FLOOR: " + (slot(f.ownerSlug)?.shortName ?: f.ownerSlug) + " → " + to
        }
        val so = sharedFloorOwner
        if (!so.isNullOrEmpty()) {
            val st = sharedFloorTarget ?: "chris"
            val to = if (st == "chris") "Chris" else (slot(st)?.shortName ?: st)
            return "FLOOR: " + (slot(so)?.shortName ?: so) + " → " + to + " (shared)"
        }
        return "FLOOR OPEN"
    }

    /** vc10: toggle Chris's emoji tapback on a bubble and tell the relay, fire-and-forget. */
    fun reactToTurn(t: Turn, emoji: String) {
        val turningOff = t.reaction == emoji
        t.reaction = if (turningOff) null else emoji
        changed()
        if (turningOff || privateMode) return
        val bot = if (t.speakerType == "bot" && t.speakerId.isNotEmpty() && t.speakerId != "app") t.speakerId else activeSlug
        val body = JSONObject().put("bot", bot).put("emoji", emoji).put("message_text", t.text).put("at", t.at).put("tapback", true)
        side.execute { try { relay.request("/v1/react", body, 8000) } catch (_: Exception) {} }
    }

    private fun history(n: Int): JSONArray {
        val a = JSONArray()
        for (t in turns.filter { it.kind != "note" }.takeLast(n)) a.put(JSONObject().put("speaker", t.speaker).put("text", t.text)
            .put("speaker_type", t.speakerType).put("speaker_id", t.speakerId).put("addressee", t.addressee.ifEmpty { activeSlug })
            .put("exchange_kind", t.exchangeKind).put("channel_mode", t.exchangeKind)
            .put("voice_print", if (t.speakerType == "bot" && t.speakerId.isNotEmpty()) voicePrintTag(t.speakerId) else "")
            .also { o -> t.reaction?.let { e -> o.put("text", t.text + " [Chris reacted " + e + " to this]") } })
        return a
    }

    private fun baseBody(bot: String, kind: String): JSONObject {
        val j = JSONObject().put("bot", bot).put("kind", kind).put("request_id", UUID.randomUUID().toString())
            .put("conversation_id", conversationId).put("history", if (privateMode) JSONArray() else history(8))
            .put("driving", driving).put("private", privateMode)
        if (shareSenses && !privateMode) j.put("senses", senses.snapshot(shareLocation))
        j.put("mood", mood(bot) ?: JSONObject.NULL)
        // vc7 shared ears: every bot gets the full recent live exchange, human-to-bot and bot-to-bot, with speaker/addressee tags.
        if (!privateMode) j.put("shared_exchange", history(16))
        j.put("floor", floorLock?.let { JSONObject().put("state", "locked").put("owner", it.ownerSlug).put("addressee", it.addressee) } ?: JSONObject().put("state", "open"))
        return j
    }

    fun ask(text: String, image: ByteArray?, kind: String, forceSenses: Boolean = false, bot: String = activeSlug, speakerName: String = "Chris", path: String = "/v1/ask", extra: JSONObject? = null) {
        val turn = if (speakerName == "Chris" && kind !in setOf("watch", "photo", "look", "scan", "compare", "design")) chris(text, "queued") else null
        thinking = true
        updateMicState()
        val frame = image ?: if (cameraOn) latestJpeg else null
        val botToBot = kind == "bot-chat" && !speakerName.startsWith("Chris")
        val speakerIsBot = botToBot
        val addresseeForReply = if (botToBot) (if (bot == chatA) chatB else chatA) else "chris"
        turn?.let { it.addressee = bot }
        val body = baseBody(bot, kind).put("text", text).put("speaker", speakerName)
            .put("speaker_type", if (speakerIsBot) "bot" else "human")
            .put("speaker_id", if (speakerIsBot) (slots.find { it.shortName == speakerName }?.slug ?: speakerName) else "chris")
            .put("addressee", bot)
            .put("exchange_kind", if (botToBot) "bot_to_bot" else "human_to_bot")
            .put("channel_mode", if (botToBot) "bot_to_bot" else "human_to_bot")
            .put("floor_protocol", "vc7: open every spoken reply with the name of who you are talking to ('Chris, ...' or the other bot's name). Only the bot named by Chris takes the floor; never hand off unless Chris named the other bot. A short beep ends each turn.")
        if (kind != "watch") { pendingAddressee = addresseeForReply; openFloor(bot, addresseeForReply) } // camera watch never takes the floor
        if (APPROVAL.containsMatchIn(text.lowercase())) body.put("approval_request_by_voice", true)
        if (forceSenses && !body.has("senses")) body.put("senses", senses.snapshot(shareLocation))
        if (frame != null) body.put("image_jpeg_base64", Base64.encodeToString(frame, Base64.NO_WRAP))
        extra?.let { e -> for (k in e.keys()) body.put(k, e.get(k)) }
        if (kind != "bot-chat") body.put("late_poll", true) // relay answers at once; the reply arrives via /v1/late
        val rid = body.optString("request_id")
        inFlight++
        askNet.execute {
            main.post { turn?.status = "sending"; changed() }
            val r = relay.request(path, body)
            main.post {
                inFlight = (inFlight - 1).coerceAtLeast(0)
                thinking = inFlight > 0
                if (r == null) {
                    turn?.status = "failed"
                    note(relay.headsUp ?: "Can't reach MiniME.")
                    if (botChat != null) endBotChat()
                    if (!speaking) releaseFloor("failed")
                    updateMicState(); return@post
                }
                if (r.code !in 200..299) { turn?.status = "failed"; note("Crew link error " + r.code + (if (r.code == 401) ": pair this phone over USB in Settings." else ".")); if (botChat != null) endBotChat(); updateMicState(); return@post }
                val j = try { JSONObject(r.body) } catch (_: Exception) { JSONObject() }
                turn?.status = if (j.optString("source") == "team") "answered by the team" else "answered (local stand-in)"
                if (j.optBoolean("queued_for_team")) {
                    turn?.status = "delivered to team, waiting"
                    waitingTurns[rid] = Waiting(turn, SystemClock.uptimeMillis(), bot, text, extra?.optInt("hop", 0) ?: 0)
                    main.removeCallbacks(latePoll); main.postDelayed(latePoll, LATE_POLL_FAST_MS)
                }
                handleReply(j, bot, kind, if (speakerName.startsWith("Chris")) text else null, extra?.optInt("hop", 0) ?: 0)
            }
        }
    }

    private fun sourceLabel(j: JSONObject, bot: String): String {
        val name = slot(bot)?.shortName ?: bot
        if (j.optString("source") == "app") return "$name · app notice (no bot answered)"
        return if (j.optString("source") == "team") "$name · real team bot" else "$name · local stand-in model (" + j.optString("model", "local") + "), not the real $name"
    }

    private fun handleReply(j: JSONObject, bot: String, kind: String, chrisText: String? = null, hop: Int = 1, late: Boolean = false) {
        val reply = j.optString("reply").trim()
        // Handoff (vc6): the bot says this is another bot's job. Only when Chris is still talking to that bot (a late
        // answer never yanks the conversation elsewhere), only once (hop 0), and never into a bot chat.
        j.optJSONObject("action")?.takeIf { it.optString("type") == "handoff" }?.let { h ->
            val to = h.optString("to")
            // vc7: no transfer unless Chris names the bot. A bot's own handoff request no longer switches Chris to another bot.
            if (chrisNamed(chrisText, to) && to != bot && slot(to) != null && hop == 0 && chrisText != null && botChat == null && bot == activeSlug) {
                val fromName = slot(bot)?.shortName ?: bot
                main.post {
                    setActive(to, announce = false, byChris = true); rememberChrisBot(to)
                    note(fromName + " handed you to " + (slot(to)?.shortName ?: to) + ".")
                    ask(chrisText, null, "chat", bot = to, speakerName = "Chris (handed over from " + fromName + ")", extra = JSONObject().put("hop", 1).put("handoff_from", bot))
                }
            }
        }
        j.optString("mood").takeIf { it.isNotEmpty() }?.let { prefs.edit().putString("mood-$bot", it).putBoolean("moodStale-$bot", false).apply(); moodListener?.invoke(bot, it) }
        val action = j.optJSONObject("action")
        if (action != null && action.optString("type") == "request_camera" && !cameraOn) {
            pendingCamera = if (action.optString("facing") == "front") "front" else "rear"
            pendingCameraBot = bot
            lastInteraction = SystemClock.uptimeMillis()
        }
        val name = slot(bot)?.shortName ?: bot
        j.optJSONArray("box")?.takeIf { it.length() == 4 }?.let { b -> uiListener?.onMarker(FloatArray(4) { b.optDouble(it).toFloat() }, name + " found it") }
        j.optString("design_b64").takeIf { it.isNotEmpty() }?.let { d -> try { uiListener?.onDesign(Base64.decode(d, 0), bot) } catch (_: Exception) {} }
        val sig = j.optString("signal").takeIf { it in setOf("success", "finding", "decision") }
        if (sig != null) { Haptics.play(this, sig); reactListener?.invoke(bot, when (sig) { "success" -> "hop"; "finding" -> "pulse"; else -> "lean" }, 0.7f) }
        if (reply.isEmpty()) { updateMicState(); if (botChat != null) nextBotChatTurn() else if (!speaking && waitingTurns.isEmpty() && j.optString("source") != "app") releaseFloor("empty"); return }
        // vc7 one-bot lock: a reply from a bot that does not hold the floor is kept in the shared history but not spoken.
        floorLock?.let { f ->
            // vc11: the bot Chris is actually talking to (activeSlug) is never clamped as a quiet note by another bot's stale local floor.
            if (f.ownerSlug != bot && bot != activeSlug && SystemClock.uptimeMillis() - f.openedAtMs < FLOOR_MAX_MS && !j.optBoolean("queued_for_team")) {
                val held = Turn(name, reply, sourceLabel(j, bot), kind)
                held.speakerType = "bot"; held.speakerId = bot; held.addressee = if (kind == "bot-chat") (chatListener ?: "chris") else "chris"
                held.exchangeKind = if (kind == "bot-chat") "bot_to_bot" else "human_to_bot"
                held.quiet = true
                turns.add(held); trim(); changed()
                return
            }
        }
        val t = Turn(name, reply, sourceLabel(j, bot), kind)
        t.signal = sig
        val b2b = kind == "bot-chat"
        t.speakerType = "bot"; t.speakerId = bot
        t.addressee = if (b2b) (chatListener ?: "chris") else "chris"
        t.exchangeKind = if (b2b) "bot_to_bot" else "human_to_bot"
        pendingAddressee = t.addressee
        j.optJSONArray("cards")?.let { a -> t.cards = (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o -> o.optString("url").takeIf { u -> u.startsWith("https://") }?.let { u -> o.optString("title", u) to u } } } }
        if (j.optBoolean("quiet")) { t.quiet = true; quietNotes.add(t); turns.add(t); trim(); changed(); Haptics.play(this, "touch"); return }
        turns.add(t); trim()
        if (botChat != null) chatLast = reply
        changed()
        // vc11: mic mute only mutes the microphone. Bot replies (including late /v1/late) still speak aloud while the mic is muted.
        enqueueSpeech(reply, bot)
    }

    // ---------- bot-to-bot conversation (dictation relay) ----------

    fun startBotChat(a: String, b: String, topic: String) {
        if (muted) { note("Unmute first so you can stop the bot chat by voice."); return }
        chatA = a; chatB = b; chatTopic = topic; chatTurns = 0; chatLast = ""
        val s = stageSet().toMutableSet(); s.add(a); s.add(b); saveStage(s)
        botChat = (slot(a)?.shortName ?: a) + " ↔ " + (slot(b)?.shortName ?: b)
        note("Bot chat started: $botChat about \"$topic\". Up to $MAX_BOT_CHAT_TURNS turns. Say \"Hey Crew, stop\" or tap Stop.")
        nextBotChatTurn()
    }

    private fun nextBotChatTurn() {
        if (botChat == null) return
        if (chatTurns >= MAX_BOT_CHAT_TURNS) { endBotChat(); note("Bot chat finished ($MAX_BOT_CHAT_TURNS turns)."); return }
        val speakerBot = if (chatTurns % 2 == 0) chatA else chatB
        val other = if (speakerBot == chatA) chatB else chatA
        val otherName = slot(other)?.shortName ?: other
        chatTurns++
        chatSpeaker = speakerBot; chatListener = other
        pendingAddressee = if (chatLast.isEmpty()) "chris" else other
        setActive(speakerBot, announce = false, byChris = false)
        val text = if (chatLast.isEmpty()) "Chris asked you and $otherName to talk with each other about: $chatTopic. You go first. Say one short thing to $otherName." else chatLast
        ask(text, null, "bot-chat", bot = speakerBot, speakerName = if (chatLast.isEmpty()) "Chris (setting up the bot chat)" else otherName)
    }

    fun endBotChat() {
        chatSpeaker = null; chatListener = null
        if (botChat != null) {
            botChat = null
            val last = lastChrisBot(); if (last != activeSlug) setActive(last, announce = false, byChris = false)
            changed()
        }
    }

    // ---------- body reactions (personality, generated live by the bot's brain, never scripted) ----------

    override fun onBodyRoll(deg: Float) { rollListener?.invoke(deg) }

    override fun onBodyEvent(kind: String, detail: JSONObject) {
        if (kind == "face_down") { faceDown = true; faceDownNoted = false; if (speaking) stopSpeech(keep = true); changed() }
        else if (faceDown && kind in setOf("picked_up", "set_down", "tilted", "carried", "shaken")) { faceDown = false; changed() }
        reactTo(activeSlug, kind, detail, requireRecent = true)
    }

    /** Long-press on an avatar = a gentle touch. */
    fun touched(slug: String) {
        Haptics.play(this, "touch")
        reactListener?.invoke(slug, null, null)
        reactTo(slug, "touched", JSONObject().put("gesture", "Chris long-pressed your avatar gently"), requireRecent = false)
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_POWER_CONNECTED -> reactTo(activeSlug, "plugged_in", JSONObject().put("battery_percent", senses.battery().first), requireRecent = false)
                Intent.ACTION_POWER_DISCONNECTED -> reactTo(activeSlug, "unplugged", JSONObject().put("battery_percent", senses.battery().first), requireRecent = false)
                Intent.ACTION_BATTERY_CHANGED -> {
                    val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
                    val tempC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
                    val charging = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
                    if (!hot && tempC >= 42f) { hot = true; changed(); reactTo(activeSlug, "phone_running_hot", JSONObject().put("battery_temp_c", tempC).put("suggest", "offer Chris Low power mode (say \"low power mode\")"), requireRecent = false, cooldownMs = 20 * 60_000L) }
                    else if (hot && tempC < 39f) { hot = false; changed() }
                    if (!lowBatterySent && lvl in 0..15 && !charging) { lowBatterySent = true; reactTo(activeSlug, "battery_low", JSONObject().put("battery_percent", lvl).put("suggest", "offer Chris Low power mode or a charger"), requireRecent = false, cooldownMs = 20 * 60_000L) }
                    else if (lvl > 20 || charging) lowBatterySent = false
                }
            }
        }
    }

    /** Room got dark / bright (held for a few seconds so a passing hand doesn't count). */
    private val lightTick = object : Runnable {
        override fun run() {
            val lux = senses.lux
            if (!lux.isNaN()) {
                val st = when { lux < 6f -> "dark"; lux > 300f -> "bright"; else -> lightState }
                if (st != lightState) {
                    if (st == lightCandidate) lightCount++ else { lightCandidate = st; lightCount = 1 }
                    if (lightCount >= 2) {
                        val prev = lightState; lightState = st
                        if (prev.isNotEmpty()) reactTo(activeSlug, if (st == "dark") "room_got_dark" else "room_got_bright", JSONObject().put("light_lux", lux.toInt()), requireRecent = true)
                    }
                }
            }
            main.postDelayed(this, 3000)
        }
    }

    private fun reactTo(bot: String, kind: String, detail: JSONObject, requireRecent: Boolean, cooldownMs: Long? = null) {
        if (!reactionsOn || privacy) return
        val s = slot(bot) ?: return
        if (kind != "touched") reactListener?.invoke(bot, null, null)
        val now = SystemClock.uptimeMillis()
        val cooldown = cooldownMs ?: ((s.json.optJSONObject("reactions")?.optInt("cooldown_seconds", 45) ?: 45) * 1000L)
        val chatting = !requireRecent || now - lastInteraction < 15 * 60 * 1000L
        val quiet = !speaking && !thinking && botChat == null && !muted && !faceDown && now - lastChrisAt > 5000 && now - lastPartialAt > 1500 && now > awaitUntil
        val key = bot + (if (cooldownMs != null) ":$kind" else "")
        if (!chatting || !quiet || now - (reactCooldown[key] ?: 0L) < cooldown) return
        reactCooldown[key] = now
        val body = baseBody(bot, "reaction").put("event", kind).put("detail", detail)
        if (!body.has("senses")) body.put("senses", JSONObject().put("motion", senses.motionState()))
        side.execute {
            val r = relay.request("/v1/react", body, 45000) ?: return@execute
            if (r.code !in 200..299) return@execute
            val j = try { JSONObject(r.body) } catch (_: Exception) { return@execute }
            main.post {
                val anim = j.optJSONObject("animation")
                reactListener?.invoke(bot, anim?.optString("style")?.ifEmpty { null }, anim?.optDouble("energy", 0.6)?.toFloat())
                j.optString("mood").takeIf { it.isNotEmpty() }?.let { prefs.edit().putString("mood-$bot", it).putBoolean("moodStale-$bot", false).apply(); moodListener?.invoke(bot, it) }
                val say = j.optString("reply").trim()
                val t = SystemClock.uptimeMillis()
                val still = !speaking && !thinking && botChat == null && t - lastChrisAt > 5000 && t - lastPartialAt > 1500
                if (say.isNotEmpty() && still) {
                    turns.add(Turn(s.shortName, say, sourceLabel(j, bot), "reaction")); trim(); changed()
                    enqueueSpeech(say, bot)
                }
            }
        }
    }

    // ---------- modes ----------

    private fun sayLocal(text: String) {
        pendingAddressee = "chris"
        turns.add(Turn(activeName(), text, activeName() + " · app prompt on this phone", "prompt")); trim(); changed()
        enqueueSpeech(text, activeSlug)
    }

    fun setDriving(on: Boolean) { driving = on; prefs.edit().putBoolean("driving", on).apply(); note(if (on) "Driving mode on: short answers, calmer motion." else "Driving mode off."); changed() }
    fun setPrivateMode(on: Boolean) { privateMode = on; prefs.edit().putBoolean("privateMode", on).apply(); note(if (on) "Private mode on: no history, senses or location go to MiniME, and the relay doesn't log the words or keep pictures." else "Private mode off."); changed() }
    fun setLowPower(on: Boolean) { lowPower = on; prefs.edit().putBoolean("lowPower", on).apply(); if (on) stopWatch(); note(if (on) "Low power mode on: slower animation, no watching." else "Low power mode off."); changed() }

    /** One control: microphone AND camera off. The avatars close their eyes. Turn back on with the button (the mic is off). */
    fun setPrivacy(on: Boolean) {
        privacy = on
        if (on) { stopWatch(); if (cameraOn) setCameraOn(false); if (!muted) toggleMute(); privacy = true; note("Privacy on: microphone and camera are off. Tap Privacy or Unmute to come back.") }
        else { if (muted) toggleMute(); note("Privacy off: microphone back on (camera stays off until you turn it on).") }
        changed()
    }

    private fun resumeSpeech() {
        val list = interrupted; interrupted = emptyList()
        if (list.isEmpty()) { note("Nothing to continue."); return }
        faceDown = false
        for ((t, b) in list) enqueueSpeech(t, b)
    }

    private fun rememberIt(m: String) {
        if (m.isBlank()) return
        ask("Remember: " + m, null, "remember", path = "/v1/remember", extra = JSONObject().put("memory", m))
    }

    fun callTeam() { stageAll(); uiListener?.onGather(180f); note("Team called: everyone's gathered for 3 minutes. Say \"dismiss the team\" to send them back.") }

    fun dotMode(slug: String) = prefs.getBoolean("dot-$slug", false)
    fun setDotMode(slug: String, on: Boolean) { prefs.edit().putBoolean("dot-$slug", on).apply(); uiListener?.onDotMode(slug, on); changed() }

    /** Turns the camera on (front or rear), waits for a fresh frame, then hands it over. Turns the camera back off if it was off. */
    private fun withFreshFrame(front: Boolean, then: (ByteArray) -> Unit) {
        if (privacy) { note("Privacy is on: the camera stays off."); return }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { note("The camera needs a one-time permission: tap Camera once."); return }
        val wasOn = cameraOn
        setFacing(front)
        if (!cameraOn) setCameraOn(true)
        val since = SystemClock.uptimeMillis()
        fun attempt(tries: Int) {
            val jpg = latestJpeg
            if (jpg != null && latestJpegAt > since + 500) { then(jpg); if (!wasOn) main.postDelayed({ if (watchingBy == null) setCameraOn(false) }, 1500) }
            else if (tries > 0) main.postDelayed({ attempt(tries - 1) }, 250)
            else note("The camera didn't deliver a picture. Try again.")
        }
        main.postDelayed({ attempt(16) }, 400)
    }

    private fun lookAtThis(c: String) {
        val bot = activeSlug
        reactListener?.invoke(bot, "look", 0.7f)
        withFreshFrame(false) { jpg ->
            lastPhoto = jpg
            ask("Chris pointed the rear camera at something and said: \"" + c + "\". Say what it is in a sentence or two. Only give a box if you can clearly locate it.", jpg, "look", bot = bot, speakerName = "camera")
        }
    }

    private fun borrowPalette() {
        withFreshFrame(useFront) { jpg ->
            val colors = Palette.fromJpeg(jpg)
            if (colors.isEmpty()) note("Couldn't find clear colors in that view.")
            else { uiListener?.onPalette(activeSlug, colors); note("Borrowed " + colors.size + " colors from the camera for " + activeName() + "'s glow (temporary; the art isn't changed). Say \"clear the palette\" to remove.") }
        }
    }

    private fun label(kind: String) = if (kind == "scan") "scan" else "reference photo"

    fun startProjectFlow(kind: String, c: String) {
        pendingProjectKind = kind; pendingProject = Projects.match(c)
        lastInteraction = SystemClock.uptimeMillis()
        val p = pendingProject
        if (p == null) sayLocal("Which project is this " + label(kind) + " for? BugOutToolKit, Alarm Pro, Live Rocket Tracker, Living Icon, or Crew Assistant?")
        else sayLocal("Save this " + label(kind) + " under " + p + "? Say yes or no.")
    }

    /** Saved ONLY on the phone, in that project's own folder. Nothing is uploaded. */
    private fun doProjectCapture(kind: String, proj: String) {
        withFreshFrame(false) { jpg ->
            val dir = "Pictures/LivingIcons/Projects/" + Projects.folder(proj) + (if (kind == "scan") "/Scans" else "/References")
            val where = Store.saveBytes(this, dir, kind + "_" + Store.stamp() + ".jpg", "image/jpeg", jpg)
            if (where == null) { note("Saving failed."); return@withFreshFrame }
            Haptics.play(this, "success")
            note("Saved on this phone: " + where)
            lastPhoto = jpg
            if (kind == "scan") ask("Chris scanned this for the " + proj + " project. In one or two sentences, say what it contains.", jpg, "scan", speakerName = "camera")
        }
    }

    /** Copies a file shared into the app into that project's own folder. The original is never moved or deleted. */
    fun copyShared(uri: Uri, mime: String, name: String, proj: String) {
        side.execute {
            val isImage = mime.startsWith("image/")
            val dir = (if (isImage) "Pictures" else "Documents") + "/LivingIcons/Projects/" + Projects.folder(proj) + "/Shared"
            val safe = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifEmpty { "shared_" + Store.stamp() }
            val where = try { contentResolver.openInputStream(uri)?.let { Store.saveStream(this, dir, safe, mime, it) } } catch (e: Exception) { null }
            main.post { if (where != null) { Haptics.play(this, "success"); note("Copied to " + where + " (original untouched).") } else note("Couldn't copy that file.") }
        }
    }

    fun startBugReport() {
        val st = Store.stamp()
        val shot = uiListener?.captureScreen()
        val where = shot?.let { Store.saveBytes(this, "Pictures/LivingIcons/BugReports", "bug_" + st + ".png", "image/png", it) }
        pendingBug = st
        lastInteraction = SystemClock.uptimeMillis()
        sayLocal((if (where != null) "Screenshot saved. " else "I couldn't grab the screen, but I'll save your note. ") + "Tell me what went wrong?")
    }

    private fun finishBugReport(st: String, said: String) {
        val txt = "Living Icons Phone Avatars bug report\nTime: " + SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.US).format(Date()) +
            "\nApp: " + (try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }) + "\nActive bot: " + activeName() +
            "\nLink: " + relay.state + "\nScreenshot: Pictures/LivingIcons/BugReports/bug_" + st + ".png\n\nChris said:\n" + said + "\n"
        val where = Store.saveBytes(this, "Documents/LivingIcons/BugReports", "bug_" + st + ".txt", "text/plain", txt.toByteArray())
        if (where != null) { Haptics.play(this, "success"); note("Bug report saved on this phone: " + where) } else note("Saving the bug note failed.")
    }

    /** Only real data: newest files the relay can actually see on MiniME. */
    fun backupStatus() {
        side.execute {
            val r = relay.request("/v1/backup-status", null, 20000)
            val msg = if (r == null || r.code != 200) "Backup status unavailable: can't read it from MiniME right now." else try {
                val a = JSONObject(r.body).getJSONArray("sources")
                (0 until a.length()).joinToString("\n") { i -> val o = a.getJSONObject(i)
                    if (!o.optBoolean("readable")) o.optString("dir") + ": not readable"
                    else o.optString("dir") + ": newest " + o.optString("newest_file", "none") + " at " + o.optString("newest_at", "?") + " (" + o.optInt("files_scanned") + " files checked)" }
            } catch (_: Exception) { "Backup status unreadable." }
            main.post { note("Backup status (real files on MiniME):\n" + msg) }
        }
    }

    fun readQuietNotes() {
        if (quietNotes.isEmpty()) { note("No quiet notes."); return }
        val list = quietNotes.toList(); quietNotes.clear()
        for (t in list) enqueueSpeech(t.text, slots.find { it.shortName == t.speaker }?.slug ?: activeSlug)
        changed()
    }

    fun sendDesign(jpg: ByteArray, kind: String, text: String) { lastPhoto = jpg; ask(text, jpg, kind, speakerName = "Chris (with a picture)") }

    /** Mirrors each bot's own Living Icon mood (read-only) from the relay; marks it stale when old. */
    private fun syncMoods() {
        try {
            val r = relay.request("/v1/moods", null, 8000) ?: return
            if (r.code != 200) return
            val m = JSONObject(r.body).optJSONObject("moods") ?: return
            val e = prefs.edit()
            for (k in m.keys()) { val o = m.getJSONObject(k); o.optString("mood").takeIf { it.isNotEmpty() }?.let { e.putString("mood-$k", it).putBoolean("moodStale-$k", o.optBoolean("stale")) } }
            e.apply()
            main.post { for (k in m.keys()) mood(k)?.let { moodListener?.invoke(k, it) } }
        } catch (_: Exception) {}
    }

    // ---------- watching ----------

    private fun startWatch(bot: String) {
        watchingBy = bot
        watchUntil = SystemClock.uptimeMillis() + 10 * 60 * 1000L
        note((slot(bot)?.shortName ?: bot) + " is watching through the camera (10 minutes max). Say \"stop watching\" to end.")
        main.removeCallbacks(watchTick)
        main.postDelayed(watchTick, 4000)
        changed()
    }

    fun stopWatch() { if (watchingBy != null) { watchingBy = null; main.removeCallbacks(watchTick); note("Stopped watching.") } }

    private val watchTick = object : Runnable {
        override fun run() {
            val bot = watchingBy ?: return
            if (!cameraOn || SystemClock.uptimeMillis() > watchUntil) { stopWatch(); return }
            if (!speaking && !thinking && botChat == null && SystemClock.uptimeMillis() - lastPartialAt > 1500) {
                latestJpeg?.let { ask("Watching update: look at what Chris is doing right now. Speak only if something new or worth saying is happening; otherwise reply with an empty reply.", it, "watch", bot = bot, speakerName = "camera") }
            }
            main.postDelayed(this, 15000)
        }
    }

    // ---------- camera ----------

    fun attachPreview(st: SurfaceTexture?) { previewTexture = st; if (cameraOn) { closeCamera(); openCamera() } }

    fun setFacing(front: Boolean) { if (front != useFront) { useFront = front; if (cameraOn) { closeCamera(); openCamera() } }; changed() }

    fun switchCamera() { setFacing(!useFront); if (!cameraOn) setCameraOn(true); changed() }

    fun setCameraOn(on: Boolean) {
        if (on == cameraOn) return
        if (on && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraState = "needs camera permission (tap Camera once)"; changed(); return
        }
        cameraOn = on
        startInForeground()
        if (on) {
            if (camThread == null) { camThread = HandlerThread("crew-cam").also { it.start() }; camHandler = Handler(camThread!!.looper) }
            cameraState = "starting"
            openCamera()
        } else {
            closeCamera(); cameraState = "off"; latestJpeg = null
            if (watchingBy != null) stopWatch()
            if (torchOn) setTorch(true)
        }
        changed()
    }

    private fun cameraId(front: Boolean): String? {
        val cm = getSystemService(CAMERA_SERVICE) as CameraManager
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        return cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want } ?: cm.cameraIdList.firstOrNull()
    }

    @Suppress("MissingPermission")
    private fun openCamera() {
        val cm = getSystemService(CAMERA_SERVICE) as CameraManager
        try {
            val id = cameraId(useFront) ?: run { cameraState = "no camera found"; changed(); return }
            reader = ImageReader.newInstance(1280, 720, ImageFormat.JPEG, 2).also { r ->
                r.setOnImageAvailableListener({ rd ->
                    val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining()); buf.get(bytes)
                        latestJpeg = bytes; latestJpegAt = SystemClock.uptimeMillis()
                    } finally { img.close() }
                }, camHandler)
            }
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { camera = d; startSession(d) }
                override fun onDisconnected(d: CameraDevice) { d.close(); camera = null; main.post { cameraState = "disconnected"; changed() } }
                override fun onError(d: CameraDevice, error: Int) { d.close(); camera = null; main.post { cameraState = "camera error $error"; changed() } }
            }, camHandler)
        } catch (e: Exception) { cameraState = "camera error: " + e.message; changed() }
    }

    private fun startSession(device: CameraDevice) {
        try {
            val targets = ArrayList<Surface>()
            var previewSurface: Surface? = null
            previewTexture?.let { pt -> pt.setDefaultBufferSize(1280, 720); val sf = Surface(pt); previewSurface = sf; targets.add(sf) }
            val rs = reader!!.surface
            targets.add(rs)
            @Suppress("DEPRECATION")
            device.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { session = s; repeatRequest(device, previewSurface, rs) }
                override fun onConfigureFailed(s: CameraCaptureSession) { main.post { cameraState = "camera setup failed"; changed() } }
            }, camHandler)
        } catch (e: Exception) { main.post { cameraState = "camera error: " + e.message; changed() } }
    }

    private var lastPreview: Surface? = null; private var lastReaderSurface: Surface? = null
    private fun repeatRequest(device: CameraDevice, preview: Surface?, rs: Surface) {
        lastPreview = preview; lastReaderSurface = rs
        try {
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            preview?.let { req.addTarget(it) }
            req.addTarget(rs)
            if (torchOn && !useFront) req.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            session?.setRepeatingRequest(req.build(), null, camHandler)
            main.post { cameraState = (if (useFront) "FRONT" else "REAR") + " on, live"; changed() }
        } catch (e: Exception) { main.post { cameraState = "camera error: " + e.message; changed() } }
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        try {
            val d = camera
            val rs = lastReaderSurface
            if (cameraOn && !useFront && d != null && rs != null) repeatRequest(d, lastPreview, rs)
            else if (!cameraOn) { val cm = getSystemService(CAMERA_SERVICE) as CameraManager; cameraId(false)?.let { cm.setTorchMode(it, on) } }
            else if (on) note("The flashlight is next to the rear camera; switch to the rear camera to use it while the camera is on.")
        } catch (e: Exception) { note("Flashlight error: " + e.message) }
        changed()
    }

    /** Photo ("screenshot") through the front or rear camera: saved to Pictures/LivingIcons and shown to the active bot. */
    fun takePhoto(front: Boolean) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { note("The camera needs a one-time permission: tap Camera once."); return }
        val wasOn = cameraOn
        setFacing(front)
        if (!cameraOn) setCameraOn(true)
        val since = SystemClock.uptimeMillis()
        val bot = activeSlug
        fun attempt(tries: Int) {
            val jpg = latestJpeg
            if (jpg != null && latestJpegAt > since + 500) {
                val uri = savePhoto(jpg, front)
                note("Photo taken with the " + (if (front) "front" else "rear") + " camera" + (if (uri != null) ", saved to Pictures/LivingIcons." else " (saving failed)."))
                lastPhoto = jpg
                ask("Chris asked you to take this photo through the " + (if (front) "front" else "rear") + " camera. Say briefly what you see.", jpg, "photo", bot = bot, speakerName = "camera")
                if (!wasOn) main.postDelayed({ if (watchingBy == null) setCameraOn(false) }, 1500)
            } else if (tries > 0) main.postDelayed({ attempt(tries - 1) }, 250)
            else note("The camera didn't deliver a picture. Try again.")
        }
        main.postDelayed({ attempt(16) }, 400)
    }

    private fun savePhoto(jpg: ByteArray, front: Boolean): String? = try {
        val name = "LivingIcons_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + (if (front) "_front" else "_rear") + ".jpg"
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LivingIcons")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
        uri?.let { u -> contentResolver.openOutputStream(u)?.use { it.write(jpg) } }
        uri?.toString()
    } catch (e: Exception) { Log.w(TAG, "save", e); null }

    fun showCrew() {
        if (!cameraOn) { note("Turn the camera on first."); return }
        ask("Chris is holding something up to the camera. Describe what you see.", latestJpeg, "photo")
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null; camera = null; reader = null
    }

    // ---------- link + slots ----------

    fun pairNow() { side.execute { val msg = relay.pair(); relay.failover(); syncSlots(); main.post { note(msg) } } }

    fun testLink() { side.execute { val ok = relay.failover(); main.post { note(if (ok) "Link OK: " + relay.state else (relay.headsUp ?: "MiniME not reachable")) } } }

    fun setManualUrl(u: String) { relay.setManualUrl(u); testLink() }

    /** Pulls bot slots the relay has that this APK doesn't (new bots drop in without a new build). */
    private fun syncSlots() {
        try {
            val r = relay.request("/v1/bots", null, 10000) ?: return
            if (r.code != 200) return
            val list = JSONObject(r.body).optJSONArray("bots") ?: return
            val have = slots.map { it.slug }.toSet()
            var added = 0
            for (i in 0 until list.length()) {
                val slug = list.getJSONObject(i).optString("slug")
                if (slug.isEmpty() || slug in have) continue
                val d = relay.request("/v1/bots/$slug", null, 20000) ?: continue
                if (d.code != 200) continue
                val j = JSONObject(d.body)
                if (BotSlots.install(this, j.getJSONObject("bot"), Base64.decode(j.getString("avatar_b64"), 0), Base64.decode(j.getString("dot_b64"), 0))) added++
            }
            if (added > 0) main.post { reloadSlots(); note("$added new bot(s) joined from MiniME.") }
        } catch (e: Exception) { Log.w(TAG, "slots", e) }
    }

    override fun onDestroy() {
        main.removeCallbacks(healthTick); main.removeCallbacks(watchTick); main.removeCallbacks(lightTick); main.removeCallbacks(flushJoin); main.removeCallbacks(latePoll)
        main.removeCallbacks(sttProbe)
        endDictation(resume = false); askNet.shutdown(); sttNet.shutdown()
        try { unregisterReceiver(powerReceiver) } catch (_: Exception) {}
        wake.close()
        senses.stop()
        tts?.shutdown()
        try { player?.release() } catch (_: Exception) {}
        closeCamera()
        camThread?.quitSafely()
        net.shutdownNow(); side.shutdownNow(); voiceNet.shutdownNow()
        try { wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
