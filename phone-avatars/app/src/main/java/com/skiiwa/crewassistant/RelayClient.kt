package com.skiiwa.crewassistant

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Link to the crew relay on MiniME, over USB (adb reverse, 127.0.0.1) or Wi-Fi / Tailscale.
 * - Pairing happens once over the USB cable: the relay only hands out its pairing token on its loopback address.
 *   After that the phone sends the token with every Wi-Fi request; the relay refuses requests without it.
 * - Failover: if the current address stops answering, every known MiniME address is tried in turn
 *   (USB, Ethernet, Wi-Fi, Tailscale and any addresses the relay reported) and the first that answers is used.
 * - Android 10+ does not let an ordinary app switch the phone to another saved Wi-Fi network. If no address answers,
 *   [headsUp] tells Chris the phone and MiniME may be on two different Wi-Fi networks.
 */
class RelayClient(private val context: Context) {

    companion object {
        const val USB = "http://127.0.0.1:8765"
        val DEFAULTS = listOf(USB, "http://192.168.0.5:8765", "http://192.168.0.6:8765", "http://100.108.161.56:8765")
    }

    private val prefs = context.getSharedPreferences("crew", Context.MODE_PRIVATE)
    @Volatile var current: String = prefs.getString("url", USB) ?: USB; private set
    @Volatile var state = "not checked"; private set
    @Volatile var headsUp: String? = null; private set
    @Volatile var paired = prefs.getString("token", null) != null; private set
    @Volatile var teamBots: Set<String> = emptySet(); private set

    private fun token(): String? = prefs.getString("token", null)

    fun candidates(): List<String> {
        val out = LinkedHashSet<String>()
        out.add(current)
        prefs.getString("url", null)?.let { out.add(it) }
        prefs.getString("endpoints", null)?.let { s -> try { val a = JSONArray(s); for (i in 0 until a.length()) out.add(a.getString(i)) } catch (_: Exception) {} }
        out.addAll(DEFAULTS)
        return out.toList()
    }

    fun setManualUrl(u: String) { if (u.startsWith("http")) { prefs.edit().putString("url", u).apply(); current = u } }

    class Resp(val code: Int, val body: String)

    /**
     * vc7 floor control: fills the exchange tags a request is missing so older callers stay compatible and every
     * request tells the receiving bot who spoke (speaker_type human|bot), to whom (addressee), and whether this is
     * human_to_bot (Chris talking to the bot) or bot_to_bot (another bot talking, Chris listening).
     */
    fun tagExchange(body: JSONObject): JSONObject {
        val kind = body.optString("kind", "chat")
        val speaker = body.optString("speaker", "Chris")
        val b2b = kind == "bot-chat" && !speaker.startsWith("Chris")
        if (!body.has("speaker_type")) body.put("speaker_type", if (b2b) "bot" else "human")
        if (!body.has("speaker_id")) body.put("speaker_id", if (b2b) speaker else "chris")
        if (!body.has("addressee")) body.put("addressee", body.optString("bot", ""))
        if (!body.has("exchange_kind")) body.put("exchange_kind", if (b2b) "bot_to_bot" else "human_to_bot")
        if (!body.has("channel_mode")) body.put("channel_mode", body.optString("exchange_kind"))
        return body
    }

    private fun call(base: String, path: String, body: JSONObject?, connectMs: Int, readMs: Int): Resp {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.connectTimeout = connectMs; c.readTimeout = readMs
        token()?.let { c.setRequestProperty("X-Crew-Token", it) }
        if (body != null) {
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        c.disconnect()
        return Resp(code, text)
    }

    /** Probes every known address; keeps the first that answers. Blocking: call off the main thread. */
    fun failover(): Boolean {
        val tried = ArrayList<String>()
        var needsPair = false
        for (base in candidates()) {
            tried.add(base)
            try {
                val r = call(base, "/v1/health", null, 2500, 5000)
                if (r.code == 200) {
                    current = base; state = "connected via " + label(base); headsUp = null
                    try { val j = JSONObject(r.body); j.optJSONArray("team_bots")?.let { a -> teamBots = (0 until a.length()).map { a.getString(it) }.toSet() } } catch (_: Exception) {}
                    return true
                }
                if (r.code == 401) needsPair = true
            } catch (_: Exception) {}
        }
        state = "MiniME not reachable"
        val ssid = wifiName()
        headsUp = if (needsPair) "MiniME answered but this phone isn't paired yet. Plug in the USB cable once and tap Pair in Settings."
        else "Can't reach MiniME on any address. The phone" + (if (ssid != null) " (on \"$ssid\")" else "") +
            " and MiniME may be on two separate Wi-Fi networks. Check that they share a network, or turn on Tailscale on the phone."
        return false
    }

    fun label(base: String) = when {
        base.contains("127.0.0.1") -> "USB cable"
        base.contains("://100.") -> "Tailscale"
        else -> "Wi-Fi " + base.substringAfter("://").substringBefore(":")
    }

    /** POST/GET with automatic failover on network errors. Returns null when MiniME can't be reached. */
    fun request(path: String, body: JSONObject?, readMs: Int = 120000): Resp? {
        if (body != null && (path.startsWith("/v1/ask") || path.startsWith("/v1/remember"))) tagExchange(body)
        try { return call(current, path, body, 4000, readMs).also { if (it.code != 401) { state = "connected via " + label(current); headsUp = null } } }
        catch (_: Exception) {}
        if (!failover()) return null
        return try { call(current, path, body, 4000, readMs) } catch (_: Exception) { null }
    }

    /** POST that returns raw bytes (each bot's neural voice from MiniME). Null on any failure; no failover here. */
    fun requestBytes(path: String, body: JSONObject, readMs: Int): ByteArray? {
        val c = URL(current + path).openConnection() as HttpURLConnection
        c.connectTimeout = 3000; c.readTimeout = readMs
        token()?.let { c.setRequestProperty("X-Crew-Token", it) }
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val ok = c.responseCode == 200
        val bytes = if (ok) c.inputStream.use { it.readBytes() } else null
        c.disconnect()
        return bytes?.takeIf { it.size > 200 }
    }

    /**
     * vc12: POSTs one utterance (16 kHz mono 16-bit WAV) to MiniME's local Whisper engine (/v1/stt) as raw audio/wav.
     * Returns the text ("" = no speech), or null on any failure / timeout so the caller falls back to on-device listening.
     */
    fun transcribeWav(wav: ByteArray, readMs: Int = 12000): String? {
        var c: HttpURLConnection? = null
        return try {
            c = URL(current + "/v1/stt").openConnection() as HttpURLConnection
            c.connectTimeout = 2500; c.readTimeout = readMs
            token()?.let { c.setRequestProperty("X-Crew-Token", it) }
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "audio/wav")
            c.setFixedLengthStreamingMode(wav.size)
            c.outputStream.use { it.write(wav) }
            if (c.responseCode != 200) null
            else {
                val j = JSONObject(c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8))
                if (j.optBoolean("ok")) j.optString("text").trim() else null
            }
        } catch (_: Exception) { null } finally { try { c?.disconnect() } catch (_: Exception) {} }
    }

    /** One-time pairing over the USB cable (adb reverse). Saves the token and the relay's Wi-Fi/Tailscale addresses. */
    fun pair(): String {
        return try {
            val r = call(USB, "/v1/pair", JSONObject().put("device", android.os.Build.MODEL), 4000, 8000)
            if (r.code != 200) return "Pairing refused (" + r.code + "). Pairing works only over the USB cable."
            val j = JSONObject(r.body)
            prefs.edit().putString("token", j.getString("token")).putString("endpoints", j.optJSONArray("endpoints")?.toString() ?: "[]").apply()
            paired = true
            "Paired with MiniME. Wi-Fi addresses saved: " + (j.optJSONArray("endpoints")?.length() ?: 0)
        } catch (e: Exception) { "Pairing needs the USB cable plugged in with the relay running (" + e.message + ")" }
    }

    @Suppress("DEPRECATION")
    fun wifiName(): String? = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) null
        else {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.connectionInfo?.ssid?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
        }
    } catch (_: Exception) { null }
}
