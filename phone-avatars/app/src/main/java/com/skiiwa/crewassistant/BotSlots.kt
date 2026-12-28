package com.skiiwa.crewassistant

import android.content.Context
import android.graphics.Color
import org.json.JSONObject
import java.io.File

/**
 * Bot slot = one folder with bot.json + avatar.glb + dot.glb (format: docs/BOT-SLOT-FORMAT.md).
 * Slots are discovered at start from the APK (assets/bots/<slug>/) and from files/bots/<slug>/
 * (slots pulled from the MiniME relay), so a new bot needs no code change.
 */
class BotSlot(
    val id: String,
    val slug: String,
    val name: String,
    val shortName: String,
    val aliases: List<String>,
    val accent: Int,
    val blinkParts: Set<String>,
    val mouthPart: String?,
    val provisional: Boolean,
    val animStyle: String,
    val animEnergy: Float,
    val pitch: Float,
    val rate: Float,
    val json: JSONObject,
    private val loader: (String) -> ByteArray,
    private val avatarFile: String,
    private val dotFile: String,
) {
    fun avatarBytes(): ByteArray = loader(avatarFile)
    fun dotBytes(): ByteArray = loader(dotFile)
}

object BotSlots {
    private var cache: List<BotSlot>? = null

    @Synchronized
    fun all(context: Context, reload: Boolean = false): List<BotSlot> {
        if (!reload) cache?.let { return it }
        val found = LinkedHashMap<String, BotSlot>()
        val am = context.assets
        for (slug in (am.list("bots") ?: emptyArray()).sorted()) {
            try {
                val text = am.open("bots/$slug/bot.json").use { it.readBytes().toString(Charsets.UTF_8) }
                parse(JSONObject(text)) { f -> am.open("bots/$slug/$f").use { it.readBytes() } }?.let { found[it.slug] = it }
            } catch (_: Exception) {}
        }
        val extra = File(context.filesDir, "bots")
        for (dir in (extra.listFiles() ?: emptyArray()).sortedBy { it.name }) {
            try {
                val j = JSONObject(File(dir, "bot.json").readText())
                parse(j) { f -> File(dir, f).readBytes() }?.let { if (!found.containsKey(it.slug)) found[it.slug] = it }
            } catch (_: Exception) {}
        }
        // Ada and Da Vinci first (the original pair), then the rest by name.
        val order = listOf("da-vinci", "ada")
        val list = found.values.sortedWith(compareBy({ val i = order.indexOf(it.slug); if (i < 0) 99 else i }, { it.name }))
        cache = list
        return list
    }

    fun parse(j: JSONObject, loader: (String) -> ByteArray): BotSlot? {
        if (j.optString("schema") != "living-icons-bot-slot/v1") return null
        val art = j.optJSONObject("art") ?: return null
        val react = j.optJSONObject("reactions") ?: JSONObject()
        val anim = react.optJSONObject("animation") ?: JSONObject()
        val voice = j.optJSONObject("voice") ?: JSONObject()
        val aliases = ArrayList<String>()
        j.optJSONArray("aliases")?.let { for (i in 0 until it.length()) aliases.add(it.getString(i).lowercase()) }
        val shortName = j.optString("short_name", j.optString("name"))
        if (aliases.isEmpty()) aliases.add(shortName.lowercase())
        val blink = HashSet<String>()
        art.optJSONArray("blink_parts")?.let { for (i in 0 until it.length()) blink.add(it.getString(i)) }
        val accent = try { Color.parseColor(art.optString("accent", "#E8C36A")) } catch (_: Exception) { Color.parseColor("#E8C36A") }
        val slug = j.optString("slug").ifEmpty { return null }
        return BotSlot(
            id = j.optString("id"), slug = slug, name = j.optString("name", shortName), shortName = shortName,
            aliases = aliases, accent = accent, blinkParts = blink,
            mouthPart = if (art.isNull("mouth_part")) null else art.optString("mouth_part").ifEmpty { null },
            provisional = art.optBoolean("provisional", true),
            animStyle = anim.optString("style", "sway"), animEnergy = anim.optDouble("energy", 0.5).toFloat(),
            pitch = voice.optDouble("pitch", 1.0).toFloat(), rate = voice.optDouble("rate", 1.0).toFloat(),
            json = j, loader = loader,
            avatarFile = art.optString("avatar", "avatar.glb"), dotFile = art.optString("dot", "dot.glb"),
        )
    }

    /** Saves a slot pulled from the relay into files/bots/<slug>/ (validated before it is written). */
    fun install(context: Context, botJson: JSONObject, avatar: ByteArray, dot: ByteArray): Boolean {
        val slug = botJson.optString("slug")
        if (!Regex("[a-z0-9-]{1,40}").matches(slug)) return false
        if (parse(botJson) { f -> if (f == botJson.getJSONObject("art").optString("avatar", "avatar.glb")) avatar else dot } == null) return false
        try { GlbModel.parse(avatar); GlbModel.parse(dot) } catch (_: Exception) { return false }
        val dir = File(File(context.filesDir, "bots"), slug)
        dir.mkdirs()
        val art = botJson.getJSONObject("art")
        File(dir, art.optString("avatar", "avatar.glb")).writeBytes(avatar)
        File(dir, art.optString("dot", "dot.glb")).writeBytes(dot)
        File(dir, "bot.json").writeText(botJson.toString())
        cache = null
        return true
    }

    // ---------- voice name matching ----------

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim()

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (k in 1..b.length) {
                val t = d[k]
                d[k] = minOf(d[k] + 1, d[k - 1] + 1, prev + if (a[i - 1] == b[k - 1]) 0 else 1)
                prev = t
            }
        }
        return d[b.length]
    }

    /** Finds a bot named at position [start] of the words. Returns the bot and how many words its name used. */
    fun matchAt(slots: List<BotSlot>, words: List<String>, start: Int): Pair<BotSlot, Int>? {
        var best: Triple<BotSlot, Int, Int>? = null
        for (s in slots) for (alias in s.aliases) {
            val aw = norm(alias).split(" ").filter { it.isNotEmpty() }
            if (aw.isEmpty() || start + aw.size > words.size) continue
            val heard = words.subList(start, start + aw.size).joinToString(" ")
            val target = aw.joinToString(" ")
            val dist = lev(heard, target)
            val allowed = if (target.length <= 4) 0 else if (target.length <= 7) 1 else 2
            if (dist <= allowed) {
                val score = dist * 10 - aw.size
                if (best == null || score < best.third) best = Triple(s, aw.size, score)
            }
        }
        return best?.let { it.first to it.second }
    }

    fun words(text: String) = norm(text).split(" ").filter { it.isNotEmpty() }
}
