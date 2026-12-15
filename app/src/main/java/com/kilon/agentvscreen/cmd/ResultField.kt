package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenOcr
import com.kilon.agentvscreen.tr
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/** A selector has no coordinates, element numbers, pictures or previous result. Both anchors must
 * remain visible. A new candidate must prove its identity from the current page on every read.
 * [between] counts the standalone lines (section headings) between the page marker and the label when
 * the field was chosen; a heading that appears between them later means the label now belongs to
 * another section. Rules saved by 2.1.0 alphas did not record it (null). */
internal data class FieldRule(
    val activity: String, val page: String, val label: String, val numeric: Boolean, val unit: String,
    val between: Int? = null,
)

internal class FieldValue private constructor(val raw: String, val number: Double?, val unit: String) {
    companion object {
        // Deliberately narrow. A date, range, room number, localized decimal or ambiguous grouping
        // stays text. Never strip arbitrary characters to turn an error message into a number.
        private val decimal = Regex("""([+-]?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?)\s*([\p{L}%℃°]*)""")
        fun parse(text: String): FieldValue {
            val parts = decimal.matchEntire(text)
            if (parts != null) {
                val (_, literal, unit) = parts.groupValues
                val number = literal.toDoubleOrNull()
                if (unit.length <= 8 && literal.count(Char::isDigit) <= 15 && number != null && number.isFinite())
                    return FieldValue(text, number, unit)
            }
            return FieldValue(text, null, "")
        }
    }
}

internal data class FieldMatch(
    val rule: FieldRule, val value: El, val label: El, val page: El,
    val frameVersion: Long, val checkedAt: Long,
) {
    /** The Send tap applies to exactly the reviewed rule and value. A refresh is never consent. */
    fun confirms(reviewed: FieldMatch): Boolean = rule == reviewed.rule && value.text == reviewed.value.text

    /** The three boxes whose pixels must stay exactly as reviewed. */
    val anchors: List<Rect> get() = listOf(value.box, label.box, page.box)

    // Page marker and activity stay local. Only the approved label and value leave this reader.
    fun result(id: String): JSONObject {
        val parsed = FieldValue.parse(value.text)
        return JSONObject().put("id", id).put("label", rule.label).put("value", parsed.raw)
            .put("type", if (rule.numeric) "number" else "text")
            .put("source", if (value.fromA11y) "accessibility" else "ocr")
            .put("frame_version", frameVersion).put("checked_at_ms", checkedAt).apply {
                if (parsed.number != null) put("number", parsed.number).put("unit", parsed.unit)
            }
    }
}

/**
 * Independent cells only. The general tap-target merger deliberately uses fuzzy word containment
 * ("8" in "18", "Room" in "Rooms") and may absorb whole rows. Neither is proof of the same field.
 * Identical visual/tree words at one place count once. A tree cell must also be drawn: words the
 * picture does not show (a stale or hidden label) are not a field. When the drawn words and the
 * tree disagree, neither is trusted and the place is excluded, so a read fails rather than guess.
 * Never split a single visual line into cells. Clickable containers that take their words from
 * the plain text inside them ([El.textBoxes]) pass through for routing only.
 */
private val El.privateField: Boolean
    get() = password || editable || search || kind == ElKind.LINK

private fun fieldMask(b: Rect) = El(0, "", Rect(b), true, kind = ElKind.NO_TEXT, password = true)

internal fun fieldElements(height: Int, nodes: List<El>, ocr: List<VScreenOcr.Item>?, pkg: String? = null): List<El> {
    // Without the drawn words nothing can be cross-checked; never fall back to the tree alone.
    if (ocr == null) throw ActionError("NO_FRAME", tr(S.field_unavailable))
    // Another app's window (a system dialog, a floating bubble) is never part of the page.
    val masks = nodes.filter { it.privateField || (pkg != null && it.pkg != null && it.pkg != pkg) }
    fun allowed(b: Rect) = !b.isEmpty && b.top >= 0 && b.bottom <= height &&
        masks.none { Rect.intersects(it.box, b) }
    val words = ocr.filter { allowed(it.box) && !VScreenOcr.isJunk(it) }.map {
        val (kind, text) = tidy(it.text)
        El(0, if (kind == ElKind.TEXT) text else "", Rect(it.box), false, kind = kind)
    }
    val consumed = HashSet<El>()
    val disputed = ArrayList<Rect>()
    val tree = nodes.filter { node ->
        node !in masks && !node.placeholder && !node.scrollable && !node.iconButton &&
            !node.detected && allowed(node.box) && node.text.isNotBlank()
    }
    val routes = tree.filter { it.textBoxes.isNotEmpty() && it.clickable }
    val own = tree.filter { it.textBoxes.isEmpty() }
    val accepted = own.filter { node ->
        val b = node.box
        // A labelled container is not an extra column, nor an alternative stable page marker.
        if (own.any { it !== node && b != it.box && b.contains(it.box) }) return@filter false
        val drawn = words.filter { word ->
            b.contains(word.box.centerX(), word.box.centerY()) || word.box.contains(b.centerX(), b.centerY())
        }
        if (drawn.isEmpty()) return@filter false
        val visual = drawn.sortedBy { it.box.left }.joinToString("") { it.text }.filterNot(Char::isWhitespace)
        val same = visual == ScreenText.clean(node.text, maxLen = 0).filterNot(Char::isWhitespace)
        consumed += drawn
        if (!same) disputed += Rect(b).apply { drawn.forEach { union(it.box) } }
        same
    }
    // Only rectangles and the exclusion flag survive for private inputs; never keep their content.
    return accepted + routes + words.filterNot { it in consumed } + masks.map { fieldMask(it.box) } +
        disputed.map(::fieldMask)
}

/** True when the first strong character of [text] reads right to left (Arabic, Hebrew, …). */
internal fun rightToLeft(text: String): Boolean {
    for (c in text) when (Character.getDirectionality(c)) {
        Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
        Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
    }
    return false
}

private fun sameRow(a: Rect, b: Rect) = abs(b.centerY() - a.centerY()) * 2 <= minOf(a.height(), b.height())

/** A single immutable observation. The picker and later reads run exactly the same resolver. */
internal class FieldPage(
    val activity: String, elements: List<El>, val version: Long, val checkedAt: Long,
) {
    private val excluded = elements.filter { el ->
        el.privateField || el.text.length > 80 || el.text.endsWith("…") || el.text.endsWith("...") ||
            ShotStore.REF in ScreenText.clean(el.text, maxLen = 0)
    }.map { Rect(it.box) }
    private fun usable(el: El) = !el.placeholder && !el.iconButton && !el.detected && !el.scrollable && !el.box.isEmpty &&
        el.text.isNotBlank() && excluded.none { Rect.intersects(it, el.box) }
    private val cells = elements.filter { it.textBoxes.isEmpty() && usable(it) }
        .map { it.copy(text = ScreenText.clean(it.text), box = Rect(it.box)) }.filter { it.text.isNotBlank() }
    /** Clickable rows and cards named by the plain words inside them. Never a field or a marker. */
    private val containers = elements.filter { it.textBoxes.isNotEmpty() && it.clickable && it.fromA11y && usable(it) }
        .map { it.copy(box = Rect(it.box)) }

    private fun unique(matches: List<El>): El = when (matches.size) {
        0 -> throw ActionError("NOT_FOUND", tr(S.field_missing))
        1 -> matches.single()
        else -> throw ActionError("AMBIGUOUS", tr(S.field_ambiguous))
    }

    /** Routing pages are stricter than result pages: both anchors must be independent of input
     * masks, and the button must be a node. An OCR-only result is fine; an OCR-only tap is not. */
    internal fun routeTarget(step: QueryTap): El {
        if (activity != step.activity) throw ActionError("NOT_AT_START", tr(S.local_query_wrong_page))
        val marker = unique(cells.filter { it.text == step.marker })
        val target = unique((cells + containers).filter { it.text == step.target })
        if (!marker.fromA11y || !marker.plain || !target.fromA11y || !target.clickable ||
            target.checked != null || target.privateField || Rect.intersects(marker.box, target.box) ||
            excluded.any { Rect.intersects(it, target.box) } || (target.textBoxes.isNotEmpty() && !innerShown(target)))
            throw QueryRefusal("UNSAFE_STEP", tr(S.local_query_not_a_button))
        return target
    }

    /** Every word a container is named by is its own, drawn and cross-checked cell. */
    internal fun innerShown(container: El): Boolean {
        val inner = container.textBoxes.map { b -> cells.singleOrNull { it.box == b && it.fromA11y && it.plain } ?: return false }
        return containerWords(inner.map { it.text }) == container.text
    }

    internal fun routeContext(): List<El> = cells
    internal fun routeTargets(): List<El> = cells + containers
    internal fun containsMarker(text: String): Boolean = cells.any { it.text == text }
    /** The page a route step or a result is on: the same activity and its marker. */
    internal fun shows(activity: String, marker: String): Boolean = this.activity == activity && containsMarker(marker)

    fun pick(bounds: Rect): El = unique(cells.filter {
        if (bounds.width() == 1 && bounds.height() == 1) it.box.contains(bounds.left, bounds.top)
        else bounds.contains(it.box.centerX(), it.box.centerY())
    })

    fun select(value: El, label: El, page: El): FieldMatch {
        val parsed = FieldValue.parse(value.text)
        val rule = FieldRule(activity, page.text, label.text, parsed.number != null, parsed.unit,
            between(page, label, value))
        val match = resolve(rule)
        if (match.value != value || match.label != label || match.page != page) fieldChanged()
        return match
    }

    /** Lines alone on their row (headings) between the marker and the label, over the label's columns. */
    private fun between(page: El, label: El, value: El): Int {
        val left = minOf(label.box.left, value.box.left)
        val right = maxOf(label.box.right, value.box.right)
        return cells.count { c ->
            c !== page && c.box.top >= page.box.bottom && c.box.bottom <= label.box.top &&
                c.box.right > left && c.box.left < right && cells.none { it !== c && sameRow(it.box, c.box) }
        }
    }

    fun resolve(rule: FieldRule): FieldMatch {
        if (activity != rule.activity) fieldChanged()
        val page = unique(cells.filter { it.text == rule.page })
        val label = unique(cells.filter { it.text == rule.label })
        if (page.box.bottom > label.box.top) fieldChanged()
        // Count all cells beside the label before testing type. A second column, even of a different
        // type, must not silently replace the cell the user selected. Right-to-left labels read leftwards.
        val a = label.box
        val rtl = rightToLeft(label.text)
        fun beside(b: Rect) = (if (rtl) b.right <= a.left else b.left >= a.right) && sameRow(a, b)
        // Do not let an inaccessible, disputed or truncated cell redirect a read to a different column.
        if (excluded.any(::beside)) throw ActionError("NOT_FOUND", tr(S.field_missing))
        val value = unique(cells.filter { beside(it.box) })
        if (rule.between != null && between(page, label, value) != rule.between)
            throw ActionError("NOT_FOUND", tr(S.field_page_section))
        val parsed = FieldValue.parse(value.text)
        if ((parsed.number != null) != rule.numeric || parsed.unit != rule.unit) fieldChanged()
        return FieldMatch(rule, value, label, page, version, checkedAt)
    }
}

internal fun fieldChanged(): Nothing = throw ActionError("STALE_ELEMENT", tr(S.field_changed))

/** Lives only with the answered question. The random suffix also prevents collisions after restart.
 * The expiry is absolute on the monotonic clock. Reading cannot renew it. */
internal class FieldTicket(
    askId: Int, private val owner: String, private val token: String, private val session: String,
    private val generation: Long, private val rule: FieldRule,
) {
    val id = "f$askId-" + UUID.randomUUID()
    private val issued = Clock.monoMs()
    fun requireRule(key: String, caller: Call, sid: String, currentGeneration: Long): FieldRule {
        if (key != id || caller.runOwner != owner || caller.tokenId != token || caller.session != session ||
            sid != session || generation != currentGeneration || Clock.monoMs() - issued !in 0L until TTL_MS)
            fieldChanged()
        return rule
    }

    companion object {
        const val TTL_MS = 10 * 60_000L
    }
}

// ── Local taught queries (2.1 alpha 2) ─────────────────────────────────
//
// This is deliberately not a VScreenMap segment. Shared notes, KeptPack, remote use/teach,
// tools/list and run history never see these records. The on-phone user reviews one typed
// route before using it. No command source, coordinates, bitmap, token or previous value
// is required to find the result.

internal data class QueryTap(val activity: String, val marker: String, val target: String)
/** [appVersion]: the app's versionCode when the route was taught or repaired (0 = not recorded by an alpha). */
internal data class QueryRevision(
    val number: Int, val taps: List<QueryTap>, val outputs: List<FieldRule>, val parent: Int = 0, val appVersion: Long = 0L,
)
internal data class LocalQuery(
    val id: String,
    val name: String,
    val pkg: String,
    val signer: String,
    val serial: Long,
    val active: Int,
    val revisions: List<QueryRevision>,
) {
    val current: QueryRevision get() = revisions.single { it.number == active }
}

internal object LocalQueries {
    const val MAX_TAPS = 4
    const val MAX_OUTPUTS = 3
    const val MAX_REVISIONS = 8
    private const val MAX_QUERIES = 16
    private const val MAX_BYTES = 512 * 1024
    private const val SCHEMA = 2
    private val unitPattern = Regex("[\\p{L}%℃°]{0,8}")
    private val signerPattern = Regex("[a-f0-9]{64}(?::[a-f0-9]{64}){0,3}")
    private val uuidPattern = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

    /**
     * Entries the last read could not use, moved aside into vscreen-local-queries.broken.json (never shown,
     * never sent). The page says how many; the rest keep working. Reset when the page has shown it.
     */
    @Volatile var setAside: Int = 0
        private set
    fun seenSetAside() { setAside = 0 }

    internal fun text(s: String, max: Int = 64): Boolean = s.length in 1..max &&
        s == ScreenText.clean(s, maxLen = 0).trim() &&
        s.none { Character.isISOControl(it) } && !s.endsWith("…") && !s.endsWith("...") && ShotStore.REF !in s

    internal fun activity(pkg: String, a: String): Boolean =
        com.kilon.agentvscreen.core.PackageNames.isValid(pkg) && a.substringBefore('/') == pkg &&
            a.length <= 255 && a.substringAfter('/', "").matches(Regex("[A-Za-z0-9_.$]+"))

    internal fun verify(pkg: String, taps: List<QueryTap>, outputs: List<FieldRule>) {
        require(taps.size <= MAX_TAPS && outputs.size in 1..MAX_OUTPUTS)
        val first = outputs.first()
        require(outputs.all { o ->
            activity(pkg, o.activity) && text(o.page) && text(o.label) && o.page != o.label &&
                o.activity == first.activity && o.page == first.page &&
                o.numeric == first.numeric && o.unit == first.unit && (o.between ?: 0) in 0..64 &&
                if (o.numeric) unitPattern.matches(o.unit) else o.unit.isEmpty()
        })
        require(outputs.map { it.label }.distinct().size == outputs.size)
        taps.forEachIndexed { i, step ->
            require(activity(pkg, step.activity) && text(step.marker) && text(step.target) && step.marker != step.target)
            val (nextActivity, nextMarker) = taps.getOrNull(i + 1)?.let { it.activity to it.marker } ?: (first.activity to first.page)
            // A successful readback must witness a different approved page, not just the presence
            // of the same button after it was touched. A no-op cannot count as navigation.
            require(step.activity != nextActivity || step.marker != nextMarker)
        }
    }

    internal fun signer(ctx: android.content.Context, pkg: String): String? = runCatching {
        @Suppress("DEPRECATION")
        val list = ctx.packageManager.getPackageInfo(pkg, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
            .signingInfo?.apkContentsSigners.orEmpty()
        list.map { cert ->
            java.security.MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 255) }
        }.distinct().sorted().joinToString(":").takeIf(signerPattern::matches)
    }.getOrNull()

    /** The installed versionCode of [pkg]; 0 when it cannot be read. */
    internal fun appVersion(ctx: android.content.Context, pkg: String): Long =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0).longVersionCode }.getOrDefault(0L)

    /** The app was updated since this revision was taught or repaired: a stop is likelier a changed page. */
    internal fun appUpdated(ctx: android.content.Context, item: LocalQuery): Boolean =
        item.current.appVersion > 0L && appVersion(ctx, item.pkg).let { it > 0L && it != item.current.appVersion }

    private fun store(ctx: android.content.Context) =
        android.util.AtomicFile(java.io.File(ctx.noBackupFilesDir, "vscreen-local-queries.json"))

    private fun bytesOf(source: java.io.InputStream): ByteArray = source.use {
        val data = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = it.read(buf)
            if (n < 0) break
            check(n > 0 && data.size() + n <= MAX_BYTES)
            data.write(buf, 0, n)
        }
        data.toByteArray()
    }

    /**
     * A missing file is an empty list. A write that never finished (only the ".new" file) never replaced
     * anything, so it is dropped. A file or an entry that cannot be read is moved aside, not overwritten in
     * place and not fatal for the others: the rest stay usable and the page says how many were set aside.
     */
    private fun read(file: android.util.AtomicFile): List<LocalQuery> {
        val base = file.baseFile
        val source = try { file.openRead() } catch (e: java.io.FileNotFoundException) {
            val pending = java.io.File(base.path + ".new")
            if (base.exists() || java.io.File(base.path + ".bak").exists()) throw e
            if (pending.exists()) pending.delete()
            return emptyList()
        }
        val bytes = runCatching { bytesOf(source) }.getOrNull()
        val (items, bad) = bytes?.let { runCatching { decodeLenient(JSONObject(it.toString(Charsets.UTF_8))) }.getOrNull() }
            ?: (emptyList<LocalQuery>() to -1)
        if (bad != 0) {
            // Keep the unreadable original for a later fix, then store only what could be read.
            // If even that copy fails, nothing is replaced: the list stays unavailable, as before.
            base.copyTo(java.io.File(base.parentFile, "vscreen-local-queries.broken.json"), overwrite = true)
            write(file, items, verifyAfter = false)
            setAside = if (bad < 0) maxOf(1, setAside) else setAside + bad
        }
        return items
    }

    private fun write(file: android.util.AtomicFile, ls: List<LocalQuery>, verifyAfter: Boolean = true) {
        val json = encode(ls)
        val expected = decode(json) // enforce all bounds before replacing the previous file
        require(expected == ls)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_BYTES)
        val out = file.startWrite()
        try {
            out.write(bytes)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        if (verifyAfter) check(read(file) == expected)
    }

    @Synchronized fun list(ctx: android.content.Context): List<LocalQuery> = read(store(ctx))

    @Synchronized fun create(
        ctx: android.content.Context, name: String, pkg: String, signer: String,
        taps: List<QueryTap>, outputs: List<FieldRule>,
    ): LocalQuery {
        val file = store(ctx)
        val ls = read(file)
        require(text(name, 40) && signerPattern.matches(signer))
        // The two refusals a user can fix get their own words on the save card.
        if (ls.any { it.pkg == pkg && it.name == name }) throw QueryRefusal("NAME_TAKEN", tr(S.local_query_name_taken, name))
        if (ls.size >= MAX_QUERIES) throw QueryRefusal("FULL", tr(S.local_query_full, MAX_QUERIES))
        verify(pkg, taps, outputs)
        val item = LocalQuery(UUID.randomUUID().toString(), name, pkg, signer, 1L, 1,
            listOf(QueryRevision(1, taps.toList(), outputs.toList(), 0, appVersion(ctx, pkg))))
        write(file, ls + item)
        return item
    }

    /** Build precisely one changed step. The result carries the original revision for comparison. */
    internal fun repairPlan(item: LocalQuery, step: Int, replacement: QueryTap, appVersion: Long = 0L): QueryRevision {
        val before = item.current
        require(step in before.taps.indices && replacement != before.taps[step])
        require(replacement.activity == before.taps[step].activity)
        val taps = before.taps.toMutableList().also { it[step] = replacement }.toList()
        verify(item.pkg, taps, before.outputs)
        return before.copy(number = item.revisions.last().number + 1, taps = taps, parent = before.number, appVersion = appVersion)
    }

    /** Full history: the oldest revision that is not in use and not the parent of the new one makes room. */
    internal fun keep(revisions: List<QueryRevision>, active: Int): List<QueryRevision> {
        if (revisions.size <= MAX_REVISIONS) return revisions
        val parent = revisions.last().parent
        val drop = revisions.first { it.number != active && it.number != parent && it !== revisions.last() }
        return keep(revisions - drop, active)
    }

    @Synchronized fun repair(ctx: android.content.Context, expected: LocalQuery, step: Int, replacement: QueryTap): LocalQuery =
        change(ctx, expected) { current ->
            val next = repairPlan(current, step, replacement, appVersion(ctx, current.pkg))
            current.copy(serial = current.serial + 1, active = next.number, revisions = keep(current.revisions + next, next.number))
        }!!

    @Synchronized fun activate(ctx: android.content.Context, expected: LocalQuery, revision: Int): LocalQuery =
        change(ctx, expected) { current ->
            require(current.revisions.any { it.number == revision })
            if (revision == current.active) current else current.copy(serial = current.serial + 1, active = revision)
        }!!

    @Synchronized fun delete(ctx: android.content.Context, expected: LocalQuery) { change(ctx, expected) { null } }

    internal fun sameRevision(ctx: android.content.Context, item: LocalQuery): Boolean =
        list(ctx).firstOrNull { it.id == item.id } == item

    private fun change(ctx: android.content.Context, expected: LocalQuery, action: (LocalQuery) -> LocalQuery?): LocalQuery? {
        val file = store(ctx)
        val ls = read(file).toMutableList()
        val at = ls.indexOfFirst { it.id == expected.id && it.serial == expected.serial }
        check(at >= 0 && ls[at] == expected)
        val next = action(ls[at])
        if (next != null) ls[at] = next else ls.removeAt(at)
        write(file, ls)
        return next
    }

    internal fun encode(ls: List<LocalQuery>): JSONObject =
        JSONObject().put("schema", SCHEMA).put("queries", org.json.JSONArray(ls.map { it.json() }))

    private fun LocalQuery.json() = JSONObject().put("id", id).put("name", name).put("package", pkg)
        .put("signer", signer).put("serial", serial).put("active", active)
        .put("revisions", org.json.JSONArray(revisions.map { r ->
            JSONObject().put("number", r.number).put("parent", r.parent).put("app_version", r.appVersion)
                .put("taps", org.json.JSONArray(r.taps.map { tap ->
                    JSONObject().put("activity", tap.activity).put("marker", tap.marker).put("target", tap.target)
                }))
                .put("outputs", org.json.JSONArray(r.outputs.map { rule ->
                    JSONObject().put("activity", rule.activity).put("page", rule.page).put("label", rule.label)
                        .put("numeric", rule.numeric).put("unit", rule.unit)
                        .apply { rule.between?.let { put("between", it) } }
                }))
        }))

    /** Strict: every entry must be valid (used before each write). */
    internal fun decode(o: JSONObject): List<LocalQuery> =
        decodeLenient(o).also { (_, bad) -> require(bad == 0) }.first

    /** The entries that are valid, and how many were not. The file's frame itself must be valid. */
    internal fun decodeLenient(o: JSONObject): Pair<List<LocalQuery>, Int> {
        fun JSONObject.str(k: String): String = get(k) as? String ?: error(k)
        fun JSONObject.int(k: String): Int = get(k) as? Int ?: error(k)
        fun JSONObject.long(k: String): Long = get(k).let { if (it is Int || it is Long) (it as Number).toLong() else error(k) }
        fun JSONObject.seq(k: String, max: Int): List<JSONObject> = getJSONArray(k).let { a ->
            require(a.length() <= max)
            List(a.length()) { a.getJSONObject(it) }
        }
        fun JSONObject.only(required: Set<String>, optional: Set<String> = emptySet()) {
            val keys = this.keys().asSequence().toSet()
            require(keys.containsAll(required) && (required + optional).containsAll(keys))
        }
        o.only(setOf("schema", "queries"))
        val schema = o.int("schema")
        require(schema in 1..SCHEMA)
        val entries = o.getJSONArray("queries")
        require(entries.length() <= MAX_QUERIES)
        var bad = 0
        val out = ArrayList<LocalQuery>()
        for (n in 0 until entries.length()) {
            val item = runCatching {
                val q = entries.getJSONObject(n)
                q.only(setOf("id", "name", "package", "signer", "serial", "active", "revisions"))
                val pkg = q.str("package")
                val revs = q.seq("revisions", MAX_REVISIONS).map { r ->
                    r.only(setOf("number", "parent", "taps", "outputs"), if (schema >= 2) setOf("app_version") else emptySet())
                    val taps = r.seq("taps", MAX_TAPS).map {
                        it.only(setOf("activity", "marker", "target"))
                        QueryTap(it.str("activity"), it.str("marker"), it.str("target"))
                    }
                    val outputs = r.seq("outputs", MAX_OUTPUTS).map {
                        it.only(setOf("activity", "page", "label", "numeric", "unit"), if (schema >= 2) setOf("between") else emptySet())
                        FieldRule(it.str("activity"), it.str("page"), it.str("label"), it.get("numeric") as? Boolean ?: error("numeric"),
                            it.str("unit"), if (it.has("between")) it.int("between") else null)
                    }
                    verify(pkg, taps, outputs)
                    QueryRevision(r.int("number"), taps, outputs, r.int("parent"), if (r.has("app_version")) r.long("app_version") else 0L)
                        .also { require(it.appVersion >= 0L) }
                }
                // Numbers only grow; older revisions may have been pruned, so a parent can be gone.
                require(revs.isNotEmpty() && revs.zipWithNext().all { (a, b) -> a.number < b.number } && revs.first().number >= 1)
                for (rev in revs) {
                    require(rev.parent in 0 until rev.number)
                    val base = revs.firstOrNull { it.number == rev.parent } ?: continue
                    require(base.outputs == rev.outputs && base.taps.size == rev.taps.size)
                    val delta = base.taps.zip(rev.taps).filter { (a, b) -> a != b }
                    require(delta.size == 1 && delta.single().let { (a, b) -> a.activity == b.activity })
                }
                val serial = q.long("serial")
                LocalQuery(q.str("id"), q.str("name"), pkg, q.str("signer"), serial, q.int("active"), revs).also {
                    require(uuidPattern.matches(it.id) && text(it.name, 40) && signerPattern.matches(it.signer) &&
                        serial in 1L until Long.MAX_VALUE && revs.any { r -> r.number == it.active })
                }
            }.getOrNull()
            if (item == null || out.any { it.id == item.id || (it.pkg == item.pkg && it.name == item.name) }) bad++
            else out += item
        }
        return out to bad
    }
}
