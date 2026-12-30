package com.kilon.agentvscreen.live

import android.content.Context
import com.kilon.agentvscreen.host.AppLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

/** The conversations, the last used first. Kept on the phone only. */
object LiveLog {
    /** [at]: when it began (wall clock, ms); also its id. [last]: when it was last used. [open]: the user has not left it. */
    data class Entry(val at: Long, val provider: String, val seconds: Int, val voice: Boolean, val lines: List<Live.Line>, val fault: String? = null,
                     val last: Long = at, val open: Boolean = false) {
        /** What it was about: the first thing asked, as the model understood it when it was said aloud, or what came of it. Empty: nobody wrote a word. */
        val title: String get() = (lines.firstOrNull { it.asks && it.text.isNotEmpty() } ?: lines.lastOrNull { it.who == Live.Who.MODEL } ?: lines.first()).text
        val answer: String? get() = lines.lastOrNull { it.who == Live.Who.MODEL }?.text
    }

    private const val KEEP = 50
    private val _entries = MutableStateFlow<List<Entry>?>(null)
    /** Null until read. */
    val entries = _entries.asStateFlow()
    internal val disk: ScheduledExecutorService by lazy { Executors.newSingleThreadScheduledExecutor { Thread(it, "vscreen-live-log").apply { isDaemon = true } } }

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, "live/sessions.json")

    private fun memories(ctx: Context) = File(ctx.applicationContext.filesDir, "live/memory")
    /** What the vendor's model remembers of the conversation [at]: goes when it goes. */
    fun memory(ctx: Context, at: Long) = File(memories(ctx), "$at.json")

    /** What [clear] deletes: every conversation but the one going on. */
    internal fun files(ctx: Context): List<File> =
        (listOf(file(ctx)) + memories(ctx).listFiles().orEmpty().filter { it.name.substringBefore('.') != "${Live.state.value.id}" }).filter { it.isFile }

    fun load(ctx: Context) { if (_entries.value == null) disk.execute { read(ctx) } }

    fun put(ctx: Context, e: Entry) = change(ctx) { all -> (listOf(e) + all.filterNot { it.at == e.at }.map { if (e.open && it.open) it.copy(open = false) else it }).sortedByDescending { it.last }.take(KEEP) }
    /** The user left them all. */
    fun close(ctx: Context) = change(ctx) { all -> all.map { if (it.open) it.copy(open = false) else it } }
    fun remove(ctx: Context, at: Long) = change(ctx) { all -> all.filterNot { it.at == at } }
    fun clear(ctx: Context) = change(ctx) { emptyList() }

    private fun change(ctx: Context, how: (List<Entry>) -> List<Entry>) = disk.execute {
        try {
            val next = how(read(ctx))
            _entries.value = next
            val kept = next.mapTo(HashSet()) { "${it.at}" } + "${Live.state.value.id}"
            memories(ctx).listFiles()?.forEach { if (it.name.substringBefore('.') !in kept) it.delete() }
            val f = file(ctx)
            if (next.isEmpty()) { f.delete(); return@execute }
            f.parentFile?.mkdirs()
            val part = File(f.path + ".part")
            part.writeText(write(next))
            if (!part.renameTo(f)) part.delete()
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            AppLogger.warning("Live", "sessions not kept: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun read(ctx: Context): List<Entry> = _entries.value ?: run {
        val f = file(ctx)
        val all = if (!f.isFile) emptyList() else runCatching { parse(f.readText()) }.onFailure { AppLogger.warning("Live", "sessions unreadable: ${it.message}") }.getOrDefault(emptyList())
        all.also { _entries.value = it }
    }

    internal fun write(all: List<Entry>): String = JSONArray().also { a ->
        all.forEach { e ->
            val lines = JSONArray().also { l -> e.lines.forEach { l.put(JSONObject().put("who", it.who.name).put("text", it.text).putOpt("by", it.by).putOpt("ms", it.clip?.ms).putOpt("bars", it.clip?.let { c -> JSONArray(c.bars) })
                .putOpt("deeds", it.deeds.takeIf { d -> d.isNotEmpty() }?.let { d -> JSONObject(d.mapKeys { (k, _) -> k.name }) })) } }
            a.put(JSONObject().put("at", e.at).put("provider", e.provider).put("seconds", e.seconds).put("voice", e.voice).put("lines", lines).putOpt("fault", e.fault)
                .put("last", e.last).put("open", e.open))
        }
    }.toString()

    private fun clip(o: JSONObject): Live.Clip? = o.optJSONArray("bars")?.let { b -> Live.Clip(o.optInt("ms"), (0 until b.length()).map { b.optInt(it).coerceIn(0, 100) }) }

    private fun deeds(o: JSONObject): Map<Live.Deed, Int> = o.optJSONObject("deeds")?.let { d -> Live.Deed.entries.associateWith { d.optInt(it.name) }.filterValues { it > 0 } }.orEmpty()

    /** Up to 2.1.1-beta10 what the model made of the user's speech was kept as their own words. */
    private fun apart(l: Live.Line) = if (l.who == Live.Who.USER && l.clip != null && l.text.isNotEmpty()) listOf(l.copy(text = ""), Live.Line(Live.Who.TASK, l.text)) else listOf(l)

    internal fun parse(text: String): List<Entry> {
        val a = JSONArray(text)
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val l = o.optJSONArray("lines") ?: return@mapNotNull null
            val lines = (0 until l.length()).mapNotNull { n -> l.optJSONObject(n)?.let { x -> Live.Who.entries.firstOrNull { it.name == x.optString("who") }?.let { Live.Line(it, x.optString("text"), clip = clip(x), by = x.optString("by").ifEmpty { null }, deeds = deeds(x)) } } }.flatMap(::apart)
            if (lines.isEmpty()) null else Entry(o.optLong("at"), o.optString("provider"), o.optInt("seconds"), o.optBoolean("voice"), lines, o.optString("fault").ifEmpty { null },
                o.optLong("last", o.optLong("at")), o.optBoolean("open"))
        }
    }
}
