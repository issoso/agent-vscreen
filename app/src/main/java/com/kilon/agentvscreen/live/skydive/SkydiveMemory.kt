package com.kilon.agentvscreen.live.skydive

import com.kilon.agentvscreen.host.AppLogger
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * What Skydive remembers of one conversation. The service keeps nothing itself, not even between two steps: it hands every
 * piece to its client ([Reader.update]), goes on once it is told that the piece is kept, and gets everything back with the
 * next connection ([offer]). What the model thought and did is sealed by the service; only the user's words are readable.
 *
 * The rules of this archive were learned from skydive-linux-niri-dms, freefall and ripcord (all MIT).
 */
internal class SkydiveMemory(private val file: File, private val account: String, private val disk: ScheduledExecutorService, private val now: () -> Long = System::currentTimeMillis) {
    /** One record as it came. [created]: seconds; [cites]: the items a file stands on. */
    private class Record(val id: String, val json: String, val created: Double, val expires: Double, val kind: String, val owner: Long, val cites: List<String>) {
        /** Pictures and their kind are only worth keeping while a file refers to them. */
        val loose get() = kind == "observation" || kind == "image_header" || kind == "system_prompt"
        val words get() = kind == "user_text" || kind == "assistant_text"
    }
    /** What the user asked for. [heard]: it was said aloud, and [request] is the model's summary of it ("spoken_summary"), never a transcript. */
    class Task(val id: Long, val title: String, val request: String, val heard: Boolean, val done: Boolean)

    private var number = 0L
    private var revision = 0L
    private var nextTask = 1L
    private var last: String? = null
    private var tasks = LinkedHashMap<String, Record>()
    private var files = LinkedHashMap<String, Record>()
    private var items = LinkedHashMap<String, Record>()
    private var reader: Reader? = null
    private var dirty = false
    private var queued = false

    init { load() }

    /** Whether there is anything to go on with. */
    val empty: Boolean @Synchronized get() = revision == 0L

    private fun record(o: JSONObject, id: String) = Record(id, o.toString(), o.optDouble("created", 0.0), o.optDouble("expires_at", Double.MAX_VALUE), o.optString("kind"),
        o.optLong("owner_task_id", -1), o.optJSONArray("referenced_item_ids")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty())

    /** Everything kept, for a new connection. Each one is a session of its own to the service: going on under an old name got no reply. */
    @Synchronized fun offer(): Reader {
        val sec = now() / 1000.0
        val cited = files.values.flatMapTo(HashSet()) { it.cites }
        items.values.removeAll { it.id !in cited && (it.loose || it.expires <= sec || it.words && it.created <= sec - KEEP_DAYS * 86_400) }
        number++
        save()
        val newest = items.values.sortedWith(compareByDescending<Record> { it.created }.thenBy { it.id })
        var size = 0
        val inline = newest.takeWhile { size += it.json.length + 1; size <= INLINE }
        val pages = ArrayList<List<Record>>()
        var page = ArrayList<Record>()
        size = 2
        for (r in newest.drop(inline.size)) {
            if (page.isNotEmpty() && size + r.json.length + 1 > PAGE) { pages += page; page = ArrayList(); size = 2 }
            page += r; size += r.json.length + 1
        }
        if (page.isNotEmpty()) pages += page
        val snapshot = JSONObject().put("version", 1).put("revision", revision).put("next_task_id", nextTask)
            .put("tasks", array(tasks.values)).put("files", array(files.values)).put("items", array(inline))
        last?.let { snapshot.put("last_update_id", it) }
        val history = JSONObject().put("id", UUID.randomUUID().toString()).put("number", number).put("resume", false)
            .put("retention_days", KEEP_DAYS).put("remaining_items", newest.size - inline.size)
        return Reader(snapshot, history, revision, pages.map { p -> p.joinToString(",", "[", "]") { it.json } }).also { reader = it }
    }

    private fun array(all: Collection<Record>) = JSONArray().also { a -> all.forEach { a.put(JSONObject(it.json)) } }

    /** One connection's view: what it was given, and what it hands over. Used by one thread. */
    inner class Reader(val snapshot: JSONObject, val history: JSONObject, private val origin: Long, private val pages: List<String>) {
        private var partsOf: String? = null
        private val parts = ByteArrayOutputStream()
        private var part = 0

        /** Keeps a "memory.update"; [told] hears of the tasks in it. Returns the answer, null while more pieces of it are to come. */
        fun update(e: JSONObject, told: (List<Task>) -> Unit): JSONObject? {
            val piece = e.optJSONObject("chunk")
            var id = (piece ?: e.optJSONObject("update"))?.optString("update_id").orEmpty()
            val why = try {
                val u = if (piece == null) e.getJSONObject("update") else JSONObject(whole(piece, id) ?: return null)
                id = u.getString("update_id")
                keep(this, u, told)
            } catch (x: JSONException) { AppLogger.warning("Live", "skydive memory: ${x.javaClass.simpleName}"); "storage_failure" }
            catch (x: IllegalArgumentException) { "storage_failure" }
            return JSONObject().put("type", "memory.updated").put("update_id", id).put("outcome", if (why == null) "committed" else "rejected")
                .put("revision", synchronized(this@SkydiveMemory) { revision }).putOpt("reason", why)
        }

        private fun whole(c: JSONObject, id: String): String? {
            if (partsOf != id || c.getInt("index") == 0) { partsOf = id; parts.reset(); part = 0 }
            if (c.getInt("index") != part++) { partsOf = null; throw JSONException("chunk") }
            parts.write(Base64.getDecoder().decode(c.getString("data")))
            if (parts.size() > MOST) { partsOf = null; throw JSONException("size") }
            if (part < c.getInt("count")) return null
            partsOf = null
            return parts.toByteArray().decodeToString()
        }

        /**
         * What did not fit into the offer, for a "memory.history.request": as binary frames, all pages at once, or as events,
         * one page for each request.
         */
        fun history(e: JSONObject, frame: (ByteArray) -> Unit, event: (JSONObject) -> Unit) {
            val from = e.optInt("page_index", -1)
            if (e.optLong("origin_revision", -1) != origin || from !in pages.indices) { AppLogger.warning("Live", "skydive asks for page $from of ${pages.size}"); return }
            val packed = e.optString("stream") == "gzip-binary-v1"
            for (n in from..if (packed) pages.lastIndex else from) {
                val raw = pages[n].toByteArray()
                val data = if (packed) ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(raw) } }.toByteArray() else raw
                val count = (data.size + CHUNK - 1) / CHUNK
                for (i in 0 until count) {
                    val bytes = data.copyOfRange(i * CHUNK, minOf(data.size, (i + 1) * CHUNK))
                    if (packed) frame(ByteBuffer.allocate(24 + bytes.size).putLong(origin).putLong(n.toLong()).putInt(i).putInt(count).put(bytes).array())
                    else event(JSONObject().put("type", "memory.history.page").put("origin_revision", origin).put("page_index", n).put("chunk_index", i).put("chunk_count", count).put("data", Base64.getEncoder().encodeToString(bytes)))
                }
            }
        }
    }

    /** Applies [u] as a whole or not at all; returns why not. */
    @Synchronized private fun keep(from: Reader, u: JSONObject, told: (List<Task>) -> Unit): String? {
        val id = u.getString("update_id")
        if (id == last) return null
        if (from !== reader || u.getLong("base_revision") != revision) return "revision_conflict"
        fun ids(name: String) = u.optJSONArray(name)?.let { a -> (0 until a.length()).map { a.get(it).toString() } }.orEmpty()
        fun rows(name: String) = u.optJSONArray(name)?.let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { record(it, it.get("id").toString()) } } }.orEmpty()
        val newTasks = LinkedHashMap(tasks); val newFiles = LinkedHashMap(files); val newItems = LinkedHashMap(items)
        val gone = ids("delete_task_ids")
        val changed = rows("upsert_tasks")
        newTasks -= gone.toSet(); changed.forEach { newTasks[it.id] = it }
        newFiles -= ids("delete_file_ids").toSet()
        newFiles.values.removeAll { it.owner.toString() in gone }
        rows("upsert_files").forEach { newFiles[it.id] = it }
        newItems -= ids("delete_item_ids").toSet(); rows("upsert_items").forEach { newItems[it.id] = it }
        val cited = newFiles.values.flatMapTo(HashSet()) { it.cites }
        newItems.values.removeAll { it.loose && it.id !in cited }
        if (newTasks.values.sumOf { it.json.length } + newFiles.values.sumOf { it.json.length } > MOST) return "storage_failure"
        val before = changed.associate { r -> r.id to tasks[r.id]?.let { task(it) } }
        tasks = newTasks; files = newFiles; items = newItems
        nextTask = maxOf(nextTask, u.optLong("next_task_id", nextTask))
        revision++; last = id
        save()
        told(changed.map(::task).filter { t -> before[t.id.toString()].let { it == null || it.done != t.done || it.request != t.request || it.title != t.title } })
        return null
    }

    private fun task(r: Record) = JSONObject(r.json).let { Task(it.optLong("id"), it.optString("title"), it.optString("request"), it.optString("source") == "spoken_summary", it.optString("state") == "done") }

    // ── on disk ───────────────────────────────────────────────────────────

    /** Soon, and many changes at once: the service waits for its answer, not for the disk. */
    private fun save() {
        dirty = true
        if (queued) return
        queued = true
        disk.schedule({ synchronized(this) { queued = false }; write() }, SAVE_MS, TimeUnit.MILLISECONDS)
    }

    /** The connection is over: write what is left to write. */
    fun flush() { disk.execute(::write) }

    private fun write() {
        val text = synchronized(this) {
            if (!dirty) return
            dirty = false
            fun all(m: Map<String, Record>) = m.values.joinToString(",", "[", "]") { it.json }
            """{"v":1,"account":${JSONObject.quote(account)},"number":$number,"revision":$revision,"next_task_id":$nextTask,"last":${last?.let(JSONObject::quote) ?: "null"},"tasks":${all(tasks)},"files":${all(files)},"items":${all(items)}}"""
        }
        try {
            file.parentFile?.mkdirs()
            val part = File(file.path + ".part")
            part.writeText(text)
            if (!part.renameTo(file)) part.delete()
        } catch (e: java.io.IOException) { AppLogger.warning("Live", "skydive memory not kept: ${e.message}") }
    }

    private fun load() {
        if (!file.isFile) return
        try {
            val o = JSONObject(file.readText())
            // Sealed for another account: this one could not read it.
            if (o.optString("account") != account) return
            fun all(name: String) = o.getJSONArray(name).let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).let { record(it, it.get("id").toString()) } } }.associateByTo(LinkedHashMap()) { it.id }
            tasks = all("tasks"); files = all("files"); items = all("items")
            number = o.getLong("number"); revision = o.getLong("revision"); nextTask = o.getLong("next_task_id"); last = o.opt("last") as? String
        } catch (e: Exception) {
            AppLogger.warning("Live", "skydive memory unreadable: ${e.javaClass.simpleName}")
            tasks.clear(); files.clear(); items.clear(); number = 0; revision = 0; nextTask = 1; last = null
        }
    }

    private companion object {
        const val KEEP_DAYS = 30
        /** As much as goes with the offer itself; the rest is fetched while the model already works. */
        const val INLINE = 1 shl 20
        const val PAGE = 256 * 1024
        const val CHUNK = 32 * 1024
        const val MOST = 7 shl 20
        const val SAVE_MS = 2_000L
    }
}
