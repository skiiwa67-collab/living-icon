package com.skiiwa.crewassistant

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Always-on, on-device listening (Vosk, Apache-2.0, no license key, no network).
 * One microphone stream feeds two recognizers at once:
 *  - a wake recognizer limited to the phrase "hey crew" (fires on partial results, so it reacts mid-sentence),
 *  - a full recognizer that turns every finished utterance into text (commands, bot names, continuous mode).
 * The stream never stops while the app talks. Only Mute stops it (the microphone is released).
 * Echo control: VOICE_COMMUNICATION source + AcousticEchoCanceler + NoiseSuppressor when the phone has them.
 * vc8: detects when another app holds the microphone exclusively (API 29+ AudioRecordingCallback isClientSilenced
 * and hard-zero silenced PCM) and skips recognizer parsing while mic-busy so garbled fragments are never sent.
 * vc12: when MiniME's Whisper engine is ready ([relayStt]), an adaptive RMS voice-activity detector cuts each spoken
 * utterance out of this same 16 kHz stream (with ~400 ms pre-roll so the first syllable is never clipped) and hands it
 * over as a WAV through [Listener.onUtteranceWav]. The Vosk full recognizer then rests; it is the offline fallback only.
 */
class WakeEngine(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onWake(heardPartial: String)
        fun onUtterance(text: String)
        fun onPartial(text: String)
        fun onEngineState(state: String)
        fun onMicBusyChanged(busy: Boolean) {}
        /** vc9: normalized mic level 0..1, smoothed and noise-gated, about 30 Hz. */
        fun onMicLevel(level: Float) {}
        /** vc12: one finished utterance (16 kHz mono 16-bit WAV) cut by the VAD, for MiniME Whisper. Audio thread. */
        fun onUtteranceWav(wav: ByteArray) {}
        /** vc12: VAD progress for live feedback: "listening", "transcribing" or "" (idle/discarded). Audio thread. */
        fun onVadState(state: String) {}
    }

    companion object {
        const val RATE = 16000
        const val MODEL_ASSET = "vosk-model-small-en-us"
        private const val TAG = "CrewWake"
        private const val SILENCED_FRAMES_THRESHOLD = 15 // ~1.5 s of hard-zero PCM (1600 samples = 0.1 s)
        // vc12 VAD, in 20 ms sub-frames
        const val VAD_SUB = 320
        const val VAD_SUB_MS = 20
        const val VAD_ONSET_SUBS = 6            // ~120 ms above the start threshold
        const val VAD_PREROLL = RATE * 4 / 10   // 400 ms kept before speech onset
        const val VAD_END_SILENCE_MS = 1250
        const val VAD_MIN_SPEECH_MS = 350
        const val VAD_MAX_SAMPLES = RATE * 20   // 20 s cap
        const val VAD_MIN_THRESHOLD = 0.012f
        const val VAD_START_RATIO = 2.8f
        const val VAD_CONT_RATIO = 1.8f
        const val VAD_MIN_CONT = 0.008f

        /** Wraps 16 kHz mono 16-bit PCM in a standard 44-byte RIFF/WAVE header. */
        fun pcmToWav(pcm: ShortArray, len: Int, rate: Int = RATE): ByteArray {
            val dataBytes = len * 2
            val b = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray(Charsets.US_ASCII)); b.putInt(36 + dataBytes)
            b.put("WAVE".toByteArray(Charsets.US_ASCII))
            b.put("fmt ".toByteArray(Charsets.US_ASCII)); b.putInt(16); b.putShort(1); b.putShort(1)
            b.putInt(rate); b.putInt(rate * 2); b.putShort(2); b.putShort(16)
            b.put("data".toByteArray(Charsets.US_ASCII)); b.putInt(dataBytes)
            for (i in 0 until len) b.putShort(pcm[i])
            return b.array()
        }
    }

    /** vc12: true while MiniME Whisper (/v1/stt) is the transcriber; false = on-device Vosk fallback. */
    @Volatile var relayStt = false

    // vc12 VAD state (audio thread only)
    private val vadPre = ShortArray(VAD_PREROLL)
    private var vadPrePos = 0
    private var vadPreFill = 0
    private val vadUtt = ShortArray(VAD_MAX_SAMPLES)
    private var vadLen = 0
    private var vadLastVoice = 0
    private var vadSpeaking = false
    private var vadOnset = 0
    private var vadSpeechMs = 0
    private var vadSilenceMs = 0
    private var vadNoise = 0.004f

    private fun vadReset(notify: Boolean) {
        val was = vadSpeaking
        vadSpeaking = false; vadOnset = 0; vadLen = 0; vadLastVoice = 0; vadSpeechMs = 0; vadSilenceMs = 0
        vadPrePos = 0; vadPreFill = 0
        if (notify && was) listener.onVadState("")
    }

    private fun vadPreAppend(buf: ShortArray, off: Int, n: Int) {
        for (i in off until off + n) {
            vadPre[vadPrePos] = buf[i]
            vadPrePos = (vadPrePos + 1) % VAD_PREROLL
            if (vadPreFill < VAD_PREROLL) vadPreFill++
        }
    }

    /** Feeds one 0.1 s frame to the VAD in 20 ms sub-frames. */
    private fun vadFeed(buf: ShortArray, n: Int) {
        var off = 0
        while (off < n) {
            val m = minOf(VAD_SUB, n - off)
            var acc = 0.0
            for (i in off until off + m) { val v = buf[i].toDouble(); acc += v * v }
            val rms = (sqrt(acc / m) / 32768.0).toFloat()
            val startThr = maxOf(vadNoise * VAD_START_RATIO, VAD_MIN_THRESHOLD)
            if (!vadSpeaking) {
                vadPreAppend(buf, off, m)
                if (rms >= startThr) {
                    vadOnset++
                    if (vadOnset >= VAD_ONSET_SUBS) {
                        // onset confirmed: the pre-roll (which already holds the onset itself) starts the utterance
                        vadSpeaking = true
                        vadLen = 0
                        val start = if (vadPreFill < VAD_PREROLL) 0 else vadPrePos
                        for (k in 0 until vadPreFill) vadUtt[vadLen++] = vadPre[(start + k) % VAD_PREROLL]
                        vadLastVoice = vadLen
                        vadSpeechMs = VAD_ONSET_SUBS * VAD_SUB_MS
                        vadSilenceMs = 0
                        listener.onVadState("listening")
                    }
                } else {
                    vadOnset = 0
                    // rolling noise floor from quiet frames only: quick to fall, slow to rise
                    vadNoise = if (rms < vadNoise) vadNoise + (rms - vadNoise) * 0.20f else vadNoise + (rms - vadNoise) * 0.03f
                    vadNoise = vadNoise.coerceIn(0.0008f, 0.08f)
                }
            } else {
                val room = VAD_MAX_SAMPLES - vadLen
                val take = minOf(m, room)
                System.arraycopy(buf, off, vadUtt, vadLen, take)
                vadLen += take
                val contThr = maxOf(vadNoise * VAD_CONT_RATIO, VAD_MIN_CONT)
                if (rms >= contThr) { vadSpeechMs += VAD_SUB_MS; vadSilenceMs = 0; vadLastVoice = vadLen }
                else vadSilenceMs += VAD_SUB_MS
                val full = vadLen >= VAD_MAX_SAMPLES
                if (vadSilenceMs >= VAD_END_SILENCE_MS || full) {
                    if (full && vadSilenceMs < VAD_END_SILENCE_MS) {
                        // 20 s of non-stop "speech" usually means steady noise: lift the floor toward it
                        vadNoise = (vadNoise + rms) / 2f
                    }
                    val keep = minOf(vadLen, vadLastVoice + RATE * 3 / 10) // trim trailing silence to ~300 ms
                    val speechMs = vadSpeechMs
                    val wav = if (speechMs >= VAD_MIN_SPEECH_MS) pcmToWav(vadUtt, keep) else null
                    vadReset(notify = false)
                    if (wav != null) { listener.onVadState("transcribing"); listener.onUtteranceWav(wav) }
                    else listener.onVadState("")
                }
            }
            off += m
        }
    }

    @Volatile private var running = false
    private var thread: Thread? = null
    private var model: Model? = null
    @Volatile var level = 0f; private set
    @Volatile var ready = false; private set
    @Volatile var echoCancel = false; private set
    @Volatile var micBusy = false; private set
    // vc10 post-TTS echo guard: while set, mic audio is not fed to Vosk; recognizers are reset when it lifts.
    @Volatile var playbackGuard = false
    @Volatile private var guardFlush = false
    fun updatePlaybackGuard(on: Boolean) {
        if (playbackGuard && !on) guardFlush = true
        playbackGuard = on
    }

    /** Copies the bundled model out of the APK once (version-stamped), then loads it. Call off the main thread. */
    fun prepare(): Boolean {
        if (model != null) return true
        return try {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val dest = File(context.filesDir, MODEL_ASSET)
            val stamp = File(dest, ".stamp")
            val want = context.assets.open("$MODEL_ASSET/uuid").use { it.readBytes().toString(Charsets.UTF_8).trim() }
            if (!stamp.exists() || stamp.readText().trim() != want) {
                listener.onEngineState("unpacking speech model (first run)")
                copyAssetDir(MODEL_ASSET, dest)
                stamp.writeText(want)
            }
            model = Model(dest.absolutePath)
            ready = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "model", e)
            listener.onEngineState("speech model failed: " + e.message)
            false
        }
    }

    private fun copyAssetDir(path: String, dest: File) {
        val am = context.assets
        val kids = am.list(path) ?: emptyArray()
        if (kids.isEmpty()) {
            dest.parentFile?.mkdirs()
            am.open(path).use { input -> dest.outputStream().use { input.copyTo(it) } }
            return
        }
        dest.mkdirs()
        for (k in kids) copyAssetDir("$path/$k", File(dest, k))
    }

    private fun setMicBusy(busy: Boolean) {
        if (micBusy == busy) return
        micBusy = busy
        listener.onMicBusyChanged(busy)
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        val m = model ?: return
        running = true
        thread = Thread({
            var rec: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var wake: Recognizer? = null
            var full: Recognizer? = null
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            var recCb: AudioManager.AudioRecordingCallback? = null
            val callbackSilenced = AtomicBoolean(false)
            try {
                val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, RATE))
                val mySession = rec.audioSessionId
                if (Build.VERSION.SDK_INT >= 29 && am != null) {
                    val cb = object : AudioManager.AudioRecordingCallback() {
                        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                            val list = configs ?: emptyList()
                            val mine = list.find { it.clientAudioSessionId == mySession }
                            val silenced = mine?.isClientSilenced == true
                            callbackSilenced.set(silenced)
                            if (silenced) setMicBusy(true)
                        }
                    }
                    recCb = cb
                    am.registerAudioRecordingCallback(cb, null)
                    val initial = am.activeRecordingConfigurations.find { it.clientAudioSessionId == mySession }
                    if (initial?.isClientSilenced == true) {
                        callbackSilenced.set(true)
                        setMicBusy(true)
                    }
                }
                if (AcousticEchoCanceler.isAvailable()) aec = AcousticEchoCanceler.create(mySession)?.also { it.enabled = true }
                if (NoiseSuppressor.isAvailable()) ns = NoiseSuppressor.create(mySession)?.also { it.enabled = true }
                echoCancel = aec?.enabled == true
                wake = Recognizer(m, RATE.toFloat(), "[\"hey crew\", \"hey cru\", \"[unk]\"]")
                full = Recognizer(m, RATE.toFloat())
                rec.startRecording()
                listener.onEngineState("listening")
                val buf = ShortArray(1600)
                var wakeFired = false
                var zeroFrames = 0
                var nonZeroFrames = 0
                var lastRelayStt = relayStt
                vadReset(notify = false)
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var sum = 0.0
                    var allZero = true
                    for (i in 0 until n) {
                        val s = buf[i]
                        if (s.toInt() != 0) allZero = false
                        sum += s * s.toDouble()
                    }
                    level = (sqrt(sum / n) / 32768.0).toFloat()
                    // vc9: live mic level for the per-bot voice print. Split this 0.1 s frame into thirds (~30 Hz).
                    emitMicLevels(buf, n, callbackSilenced.get() || allZero)
                    if (allZero) {
                        zeroFrames++
                        nonZeroFrames = 0
                    } else {
                        zeroFrames = 0
                        nonZeroFrames++
                    }
                    // vc10: drop audio captured while a bot is speaking and for the guard tail after it.
                    if (playbackGuard) {
                        guardFlush = true
                        vadReset(notify = true) // vc12: never record the bot's own speaker output
                        continue
                    }
                    if (guardFlush) {
                        guardFlush = false
                        try { wake.reset() } catch (_: Exception) {}
                        try { full.reset() } catch (_: Exception) {}
                        wakeFired = false
                        vadReset(notify = true)
                    }
                    val busyNow = callbackSilenced.get() || zeroFrames >= SILENCED_FRAMES_THRESHOLD
                    if (busyNow) {
                        setMicBusy(true)
                        wakeFired = false
                        vadReset(notify = true)
                        // Do NOT feed silenced/garbled audio into Vosk while another app holds the mic exclusively.
                        continue
                    } else if (micBusy && nonZeroFrames >= 2) {
                        // Recovered live audio from the mic: reset recognizers so stale partials never leak.
                        try { wake.reset() } catch (_: Exception) {}
                        try { full.reset() } catch (_: Exception) {}
                        setMicBusy(false)
                    }
                    // wake recognizer
                    if (wake.acceptWaveForm(buf, n)) {
                        val txt = JSONObject(wake.result).optString("text")
                        if (!wakeFired && isWake(txt)) listener.onWake(txt)
                        wakeFired = false
                    } else {
                        val p = JSONObject(wake.partialResult).optString("partial")
                        if (!wakeFired && isWake(p)) { wakeFired = true; listener.onWake(p) }
                    }
                    // vc12: MiniME Whisper path (VAD utterances) or the on-device Vosk fallback, never both.
                    val useRelay = relayStt
                    if (useRelay != lastRelayStt) {
                        lastRelayStt = useRelay
                        try { full.reset() } catch (_: Exception) {}
                        vadReset(notify = true)
                    }
                    if (useRelay) {
                        vadFeed(buf, n)
                        continue
                    }
                    // full recognizer
                    if (full.acceptWaveForm(buf, n)) {
                        val txt = JSONObject(full.result).optString("text").trim()
                        if (txt.isNotEmpty()) listener.onUtterance(txt)
                    } else {
                        val p = JSONObject(full.partialResult).optString("partial")
                        if (p.isNotEmpty()) listener.onPartial(p)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "audio loop", e)
                listener.onEngineState("microphone error: " + e.message)
            } finally {
                if (Build.VERSION.SDK_INT >= 29 && am != null && recCb != null) {
                    try { am.unregisterAudioRecordingCallback(recCb) } catch (_: Exception) {}
                }
                setMicBusy(false)
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { wake?.close() } catch (_: Exception) {}
                try { full?.close() } catch (_: Exception) {}
                vadReset(notify = true)
                level = 0f
                micSmooth = 0f
                listener.onMicLevel(0f)
                running = false
            }
        }, "crew-wake")
        thread!!.start()
    }


    private var micSmooth = 0f
    private var lastMicEmitAt = 0L

    /** vc9: normalized RMS from the PCM already read, noise-gated and smoothed, throttled to ~30 Hz. */
    private fun emitMicLevels(buf: ShortArray, n: Int, silenced: Boolean) {
        val parts = 3
        for (p in 0 until parts) {
            val a = n * p / parts
            val b = n * (p + 1) / parts
            if (b <= a) continue
            var acc = 0.0
            for (i in a until b) {
                val v = buf[i].toDouble()
                acc += v * v
            }
            val rms = (sqrt(acc / (b - a)) / 32768.0).toFloat()
            val now = SystemClock.uptimeMillis()
            if (now - lastMicEmitAt < 30L && p < parts - 1) continue
            lastMicEmitAt = now
            val gated = if (silenced || micBusy || rms < 0.010f) 0f else ((rms - 0.010f) / 0.11f).coerceIn(0f, 1f)
            micSmooth = if (gated > micSmooth) micSmooth + (gated - micSmooth) * 0.62f else micSmooth + (gated - micSmooth) * 0.30f
            if (micSmooth < 0.02f) micSmooth = 0f
            listener.onMicLevel(micSmooth)
        }
    }

    private fun isWake(t: String) = Regex("\\bhey (crew|cru)\\b").containsMatchIn(t)

    /** Releases the microphone completely (Mute). */
    fun stop() {
        running = false
        try { thread?.join(1500) } catch (_: Exception) {}
        thread = null
        setMicBusy(false)
        listener.onEngineState("stopped")
    }

    val isRunning get() = running

    fun close() { stop(); try { model?.close() } catch (_: Exception) {}; model = null; ready = false }
}
