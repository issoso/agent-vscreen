package com.kilon.agentvscreen.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 2.0.2-beta2 (rainbow: import, export and share what was kept). One portable file for everything [VScreenMap] keeps
 * per app, whoever made it: lessons the user taught, routines an agent saved with `note save`, notes and habits.
 *
 * Format `agent-vscreen.pack`, version [VERSION], plain JSON (`*.avspack.json`):
 * ```
 * { "format": "agent-vscreen.pack", "version": 1, "made_by": "Agent-VScreen 2.0.2", "made_at": 1764400000000,
 *   "apps": [ { "package": "com.example", "label": "Example",
 *               "segments": [ { "name": "…", "steps": "…", "start": {…}?, "taught": true?, "at": 0 } ],
 *               "notes": [ { "text": "…", "at": 0, "app_version": "…"? } ],
 *               "habits": { "before": "…", "after": "…", "human": "true" } } ],
 *   "sha256": "<hex sha256 of the canonical apps array>" }
 * ```
 * A reader accepts any version up to its own and ignores fields it does not know, so later versions only add fields;
 * a change older readers would misread bumps [VERSION]. The checksum covers `apps` with keys sorted (canonical), so it
 * does not depend on the JSON library's key order. A pack without `sha256` (written by hand) is accepted.
 *
 * Never in a pack: tokens or pairing state, which agent made something (`by`, a local token id), use counts, the teach
 * request a lesson answered, contact sheets and saved icons (pictures of the user's screen; steps that tap an icon
 * name it, and the phone that imports them says which icons it has to be shown). Text that looks like a secret (an
 * app token, a long key, an email address, the user's own public host, a non-local IP) is replaced by [HIDDEN] and
 * counted, so the person sharing it is told.
 *
 * Import is checked item by item (package name, step syntax via Steps.parseAll, lengths, habit values); bad items are
 * dropped and counted, never half-written. It never pushes out what is already on the phone: past the per-app limits
 * the rest is skipped. A routine with the same name and the same steps is already there; same name with other steps
 * is a conflict, settled by one [Policy] for the whole import.
 */
internal object KeptPack {
    const val FORMAT = "agent-vscreen.pack"
    const val VERSION = 1
    const val MIME = "application/json"
    const val EXT = ".avspack.json"
    const val MAX_BYTES = 2_000_000
    const val HIDDEN = "<hidden>"
    private const val MAX_APPS = 200
    private const val MAX_NAME = 60
    private const val MAX_STEPS_CHARS = 6_000
    private val HABITS = listOf("before", "after", "human")

    // ── export ───────────────────────────────────────────────────────

    /** What to put in: one app, its routines ([segments] null = all of them), and whether its notes and habits go too. */
    class Pick(val pkg: String, val segments: Set<String>? = null, val notes: Boolean = true, val habits: Boolean = true)

    class Built(val json: String, val apps: Int, val segments: Int, val notes: Int, val habits: Int, val hidden: Int) {
        val empty get() = segments + notes + habits == 0
    }

    /** Everything kept, every app. */
    fun everything(): List<Pick> = VScreenMap.allKept().map { Pick(it.pkg) }

    fun build(picks: List<Pick>, appVersion: String, label: (String) -> String? = { null }, userHosts: Collection<String> = emptyList(),
              now: Long = System.currentTimeMillis()): Built {
        val scrub = Scrub(userHosts)
        val apps = JSONArray()
        var nSeg = 0; var nNote = 0; var nHab = 0
        for (p in picks.distinctBy { it.pkg }) {
            val m = VScreenMap.load(p.pkg)
            val segs = JSONArray()
            m.segments.filter { p.segments == null || it.name in p.segments }.forEach { s ->
                segs.put(JSONObject().put("name", s.name).put("steps", scrub(s.steps)).put("at", s.at).also { o ->
                    s.start?.let { o.put("start", scrubStart(it, scrub)) }
                    if (VScreenMap.isTaught(p.pkg, s)) o.put("taught", true)
                })
            }
            val notes = JSONArray()
            if (p.notes) m.notes.forEach { n -> notes.put(JSONObject().put("text", scrub(n.text)).put("at", n.at).also { o -> n.appVersion?.let { o.put("app_version", it) } }) }
            val habits = JSONObject()
            if (p.habits) HABITS.forEach { k -> m.profile[k]?.let { habits.put(k, scrub(it)) } }
            if (segs.length() + notes.length() + habits.length() == 0) continue
            nSeg += segs.length(); nNote += notes.length(); nHab += habits.length()
            apps.put(JSONObject().put("package", p.pkg).also { o -> label(p.pkg)?.takeIf { it != p.pkg }?.let { o.put("label", it.take(80)) } }
                .put("segments", segs).put("notes", notes).put("habits", habits))
        }
        val root = JSONObject().put("format", FORMAT).put("version", VERSION).put("made_by", "Agent-VScreen $appVersion").put("made_at", now)
            .put("apps", apps).put("sha256", sha256(canonical(apps)))
        return Built(root.toString(1), apps.length(), nSeg, nNote, nHab, scrub.count)
    }

    private fun scrubStart(start: JSONObject, scrub: Scrub): JSONObject {
        val o = JSONObject()
        start.optString("app").takeIf { it.isNotEmpty() && it != "null" }?.let { o.put("app", it) }
        start.optString("activity").takeIf { it.isNotEmpty() && it != "null" }?.let { o.put("activity", it) }
        val words = start.optJSONArray("words")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            .map { scrub(it) }.filter { it.isNotEmpty() && !it.contains(HIDDEN) }
        return o.put("words", JSONArray(words))
    }

    /** Replaces what looks like a secret; counts how many it hid. */
    class Scrub(userHosts: Collection<String>) {
        var count = 0; private set
        private val hosts = userHosts.map { it.trim() }.filter { it.contains('.') }
        operator fun invoke(text: String): String {
            var s = text
            hosts.forEach { h -> if (s.contains(h, ignoreCase = true)) { count++; s = s.replace(h, HIDDEN, ignoreCase = true) } }
            for (r in SECRETS) s = r.replace(s) { m -> if (keep(m.value)) m.value else { count++; HIDDEN } }
            return s
        }
        private fun keep(v: String) = v == "127.0.0.1" || v == "0.0.0.0" || v.startsWith("192.168.") || v.startsWith("10.")
    }

    private val SECRETS = listOf(
        Regex("avs_[a-z0-9]{4,12}_[A-Za-z0-9]{16,64}"),
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}"""),
        Regex("""\b(?=[A-Za-z0-9_\-]*\d)(?=[A-Za-z0-9_\-]*[A-Za-z])[A-Za-z0-9_\-]{24,}\b"""),
        Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b"""),
    )

    // ── read ─────────────────────────────────────────────────────────

    class Seg(val name: String, val steps: String, val start: JSONObject?, val taught: Boolean, val at: Long)
    class Note(val text: String, val at: Long, val appVersion: String?)
    class App(val pkg: String, val label: String?, val segments: List<Seg>, val notes: List<Note>, val habits: Map<String, String>)
    class Pack(val version: Int, val madeBy: String?, val madeAt: Long, val apps: List<App>, val dropped: Int) {
        val segments get() = apps.sumOf { it.segments.size }
        val notes get() = apps.sumOf { it.notes.size }
        val habits get() = apps.sumOf { it.habits.size }
    }

    enum class Problem { NOT_A_PACK, NEWER, DAMAGED, EMPTY, TOO_BIG }

    sealed class Read {
        class Ok(val pack: Pack) : Read()
        class Bad(val problem: Problem) : Read()
    }

    private val PKG = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    fun read(text: String): Read {
        if (text.length > MAX_BYTES) return Read.Bad(Problem.TOO_BIG)
        val root = runCatching { JSONObject(text.trim().removePrefix("\uFEFF")) }.getOrNull() ?: return Read.Bad(Problem.NOT_A_PACK)
        if (root.optString("format") != FORMAT) return Read.Bad(Problem.NOT_A_PACK)
        val version = root.optInt("version", 0)
        if (version < 1) return Read.Bad(Problem.NOT_A_PACK)
        if (version > VERSION) return Read.Bad(Problem.NEWER)
        val apps = root.optJSONArray("apps") ?: return Read.Bad(Problem.NOT_A_PACK)
        root.optString("sha256").takeIf { it.isNotEmpty() }?.let { if (!it.equals(sha256(canonical(apps)), ignoreCase = true)) return Read.Bad(Problem.DAMAGED) }
        var dropped = 0
        val out = LinkedHashMap<String, App>()
        for (i in 0 until minOf(apps.length(), MAX_APPS)) {
            val a = apps.optJSONObject(i) ?: run { dropped++; null } ?: continue
            val pkg = a.optString("package").trim()
            if (!PKG.matches(pkg) || pkg.length > 200) { dropped++; continue }
            val segs = LinkedHashMap<String, Seg>()
            a.optJSONArray("segments")?.let { arr -> for (j in 0 until arr.length()) {
                val s = arr.optJSONObject(j)?.let { seg(it, pkg) }
                if (s == null) dropped++ else segs[s.name] = s
            } }
            val notes = LinkedHashMap<String, Note>()
            a.optJSONArray("notes")?.let { arr -> for (j in 0 until arr.length()) {
                val o = arr.optJSONObject(j)
                val t = o?.optString("text")?.trim().orEmpty()
                if (t.isEmpty() || t.length > 400) dropped++ else notes[t] = Note(t, o!!.optLong("at"), o.optString("app_version").ifEmpty { null }?.take(40))
            } }
            val habits = LinkedHashMap<String, String>()
            a.optJSONObject("habits")?.let { h -> h.keys().forEach { k ->
                val v = if (k in HABITS) VScreenMap.PROFILE_KEYS[k]?.invoke(h.optString(k)) else null
                if (v == null || (k != "human" && !stepsOk(v))) dropped++ else habits[k] = v
            } }
            if (segs.isEmpty() && notes.isEmpty() && habits.isEmpty()) continue
            val prev = out[pkg]
            out[pkg] = App(pkg, a.optString("label").trim().take(80).ifEmpty { null } ?: prev?.label,
                (prev?.segments.orEmpty() + segs.values).distinctBy { it.name }, (prev?.notes.orEmpty() + notes.values).distinctBy { it.text },
                (prev?.habits.orEmpty()) + habits)
        }
        if (apps.length() > MAX_APPS) dropped += apps.length() - MAX_APPS
        if (out.isEmpty()) return Read.Bad(Problem.EMPTY)
        return Read.Ok(Pack(version, root.optString("made_by").take(80).ifEmpty { null }, root.optLong("made_at"), out.values.toList(), dropped))
    }

    private fun seg(o: JSONObject, pkg: String): Seg? {
        val name = o.optString("name").trim()
        val steps = o.optString("steps").trim()
        if (name.isEmpty() || name.length > MAX_NAME || name.any { it == '\n' || it == '\r' }) return null
        if (steps.isEmpty() || steps.length > MAX_STEPS_CHARS || !stepsOk(steps)) return null
        val start = o.optJSONObject("start")?.let { st ->
            val app = st.optString("app").takeIf { it.isNotEmpty() && it != "null" }
            if (app != null && app != pkg) null
            else JSONObject().put("app", app ?: pkg).put("activity", st.optString("activity").takeIf { it.isNotEmpty() && it != "null" } ?: JSONObject.NULL)
                .put("words", JSONArray(st.optJSONArray("words")?.let { a -> (0 until minOf(a.length(), 5)).map { a.optString(it).take(60) } }.orEmpty().filter { it.isNotBlank() }))
        }
        return Seg(name, steps, start, o.optBoolean("taught"), o.optLong("at"))
    }

    private fun stepsOk(steps: String): Boolean = runCatching { com.kilon.agentvscreen.cmd.Steps.parseAll(steps).isNotEmpty() }.getOrDefault(false)

    // ── import ───────────────────────────────────────────────────────

    /** What to do with a routine whose name is taken by different steps (and a habit set to something else). */
    enum class Policy { KEEP_BOTH, REPLACE, SKIP }

    class Preview(val fresh: Int, val same: Int, val conflicts: List<String>, val full: Int)

    /** What [apply] would do, without writing. */
    fun preview(p: Pack): Preview {
        var fresh = 0; var same = 0; var full = 0
        val conflicts = ArrayList<String>()
        synchronized(VScreenMap) {
            for (a in p.apps) {
                val m = VScreenMap.load(a.pkg)
                var room = VScreenMap.MAX_SEGMENTS - m.segments.size
                for (s in a.segments) {
                    val old = m.segments.firstOrNull { it.name == s.name }
                    when {
                        old == null -> if (room > 0) { fresh++; room-- } else full++
                        sameSteps(old.steps, s.steps) -> same++
                        else -> conflicts += s.name
                    }
                }
                var noteRoom = VScreenMap.MAX_NOTES - m.notes.size
                for (n in a.notes) when {
                    m.notes.any { it.text == n.text } -> same++
                    noteRoom > 0 -> { fresh++; noteRoom-- }
                    else -> full++
                }
                for ((k, v) in a.habits) when (m.profile[k]) { null -> fresh++; v -> same++; else -> conflicts += k }
            }
        }
        return Preview(fresh, same, conflicts, full)
    }

    class Result(val added: Int, val replaced: Int, val renamed: Int, val skipped: Int, val same: Int, val full: Int,
                 /** Icons the imported routines tap that are not on this phone: such a routine refuses to start until they are shown. */
                 val icons: Int = 0)

    fun apply(p: Pack, policy: Policy, now: Long = System.currentTimeMillis()): Result {
        var added = 0; var replaced = 0; var renamed = 0; var skipped = 0; var same = 0; var full = 0
        synchronized(VScreenMap) {
            for (a in p.apps) {
                val m = VScreenMap.load(a.pkg)
                var changed = false
                for (s in a.segments) {
                    val i = m.segments.indexOfFirst { it.name == s.name }
                    fun make(name: String) = VScreenMap.Segment(name, s.steps, now, 0, s.start, null, s.taught, null, 0L, imported = true)
                    when {
                        i < 0 -> if (m.segments.size < VScreenMap.MAX_SEGMENTS) { m.segments += make(s.name); added++; changed = true } else full++
                        sameSteps(m.segments[i].steps, s.steps) -> same++
                        policy == Policy.SKIP -> skipped++
                        policy == Policy.REPLACE -> { VScreenMap.pictureFile(a.pkg, s.name)?.delete(); m.segments[i] = make(s.name); replaced++; changed = true }
                        else -> if (m.segments.size < VScreenMap.MAX_SEGMENTS) { m.segments += make(freeName(s.name) { n -> m.segments.any { it.name == n } }); renamed++; changed = true } else full++
                    }
                }
                for (n in a.notes) when {
                    m.notes.any { it.text == n.text } -> same++
                    m.notes.size >= VScreenMap.MAX_NOTES -> full++
                    else -> { m.notes += VScreenMap.Note(++m.seq, n.text, if (n.at in 1..now) n.at else now, null, n.appVersion); added++; changed = true }
                }
                for ((k, v) in a.habits) when (m.profile[k]) {
                    null -> { m.profile[k] = v; added++; changed = true }
                    v -> same++
                    else -> if (policy == Policy.REPLACE) { m.profile[k] = v; replaced++; changed = true } else skipped++
                }
                if (changed) VScreenMap.save(m)
            }
        }
        val icons = p.apps.sumOf { a -> a.segments.flatMap { VScreenMap.missingIcons(a.pkg, it.steps) }.distinctBy { it.lowercase() }.size }
        return Result(added, replaced, renamed, skipped, same, full, icons)
    }

    /** "name (2)", "name (3)" … the first one not taken. */
    internal fun freeName(name: String, taken: (String) -> Boolean): String {
        var n = 2
        while (true) {
            val suffix = " ($n)"
            val c = name.take(MAX_NAME - suffix.length) + suffix
            if (!taken(c)) return c
            n++
        }
    }

    private fun sameSteps(a: String, b: String) = a.trim().replace(Regex("\\s+"), " ") == b.trim().replace(Regex("\\s+"), " ")

    // ── checksum ─────────────────────────────────────────────────────

    /** JSON with object keys sorted, recursively: the same bytes whichever library wrote or read it. */
    internal fun canonical(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> v.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { k -> JSONObject.quote(k) + ":" + canonical(v.opt(k)) }
        is JSONArray -> (0 until v.length()).joinToString(",", "[", "]") { canonical(v.opt(it)) }
        is String -> JSONObject.quote(v)
        is Boolean -> v.toString()
        is Int, is Long -> v.toString()
        is Number -> if (v.toDouble() == Math.floor(v.toDouble()) && !v.toDouble().isInfinite()) v.toLong().toString() else v.toString()
        else -> JSONObject.quote(v.toString())
    }

    internal fun sha256(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** A file name for a pack: what is in it, and the day. */
    fun fileName(apps: List<String>, now: Long = System.currentTimeMillis()): String {
        val day = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.ROOT).format(java.util.Date(now))
        val what = apps.singleOrNull()?.substringAfterLast('.')?.let { VScreenStore.safeName(it).take(24) } ?: "all"
        return "agent-vscreen-$what-$day$EXT"
    }
}
