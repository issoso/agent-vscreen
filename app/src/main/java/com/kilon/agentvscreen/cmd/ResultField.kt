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
 * remain visible. A new candidate must prove its identity from the current page on every read. */
internal data class FieldRule(
    val activity: String, val page: String, val label: String, val numeric: Boolean, val unit: String,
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
 * Identical visual/tree words at one place count once. On disagreement, keep the current visible
 * words, not a stale accessibility label, unit or sign. Never split a single visual line into cells.
 */
private val El.privateField: Boolean
    get() = password || editable || search || kind == ElKind.LINK

internal fun fieldElements(height: Int, nodes: List<El>, ocr: List<VScreenOcr.Item>?): List<El> {
    val masks = nodes.filter { it.privateField }
    fun allowed(b: Rect) = !b.isEmpty && b.top >= 0 && b.bottom <= height &&
        masks.none { Rect.intersects(it.box, b) }
    val words = ocr.orEmpty().filter { allowed(it.box) && !VScreenOcr.isJunk(it) }.map {
        val (kind, text) = tidy(it.text)
        El(0, if (kind == ElKind.TEXT) text else "", Rect(it.box), false, kind = kind)
    }
    val consumed = HashSet<El>()
    val tree = nodes.filter { node ->
        !node.privateField && !node.placeholder && !node.scrollable && !node.iconButton &&
            !node.detected && allowed(node.box) && node.text.isNotBlank()
    }
    val accepted = tree.filter { node ->
        val b = node.box
        // A labelled container is not an extra column, nor an alternative stable page marker.
        if (tree.any { it !== node && b != it.box && b.contains(it.box) }) return@filter false
        val drawn = words.filter { word ->
            b.contains(word.box.centerX(), word.box.centerY()) || word.box.contains(b.centerX(), b.centerY())
        }
        if (drawn.isEmpty()) return@filter true
        val visual = drawn.sortedBy { it.box.left }.joinToString("") { it.text }.filterNot(Char::isWhitespace)
        val same = visual == ScreenText.clean(node.text, maxLen = 0).filterNot(Char::isWhitespace)
        if (same) consumed += drawn
        same
    }
    // Only rectangles and the exclusion flag survive for private inputs; never keep their content.
    return accepted + words.filterNot { it in consumed } + masks.map {
        El(0, "", Rect(it.box), true, kind = ElKind.NO_TEXT, password = true)
    }
}

/** A single immutable observation. The picker and later reads run exactly the same resolver. */
internal class FieldPage(
    val activity: String, elements: List<El>, val version: Long, val checkedAt: Long,
) {
    private val excluded = elements.filter { el ->
        el.privateField || el.text.length > 80 || el.text.endsWith("…") || el.text.endsWith("...") ||
            ShotStore.REF in ScreenText.clean(el.text, maxLen = 0)
    }.map { Rect(it.box) }
    private val cells = elements.filter { el ->
        !el.placeholder && !el.iconButton && !el.detected && !el.scrollable && !el.box.isEmpty &&
            el.text.isNotBlank() && excluded.none { Rect.intersects(it, el.box) }
    }.map { it.copy(text = ScreenText.clean(it.text), box = Rect(it.box)) }.filter { it.text.isNotBlank() }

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
        val target = unique(cells.filter { it.text == step.target })
        if (!marker.fromA11y || !marker.plain || !target.fromA11y || !target.clickable ||
            target.checked != null || target.privateField || Rect.intersects(marker.box, target.box) ||
            excluded.any { Rect.intersects(it, target.box) })
            throw QueryRefusal("UNSAFE_STEP", tr(S.local_query_not_a_button))
        return target
    }

    internal fun routeContext(): List<El> = cells
    internal fun containsMarker(text: String): Boolean = cells.any { it.text == text }

    fun pick(bounds: Rect): El = unique(cells.filter {
        if (bounds.width() == 1 && bounds.height() == 1) it.box.contains(bounds.left, bounds.top)
        else bounds.contains(it.box.centerX(), it.box.centerY())
    })

    fun select(value: El, label: El, page: El): FieldMatch {
        val parsed = FieldValue.parse(value.text)
        val rule = FieldRule(activity, page.text, label.text, parsed.number != null, parsed.unit)
        val match = resolve(rule)
        if (match.value != value || match.label != label || match.page != page) fieldChanged()
        return match
    }

    fun resolve(rule: FieldRule): FieldMatch {
        if (activity != rule.activity) fieldChanged()
        val page = unique(cells.filter { it.text == rule.page })
        val label = unique(cells.filter { it.text == rule.label })
        if (page.box.bottom > label.box.top) fieldChanged()
        // Count all right-hand cells before testing type. A second column, even of a different type,
        // must not silently replace the cell the user selected.
        val a = label.box
        fun beside(b: Rect) = b.left >= a.right &&
            abs(b.centerY() - a.centerY()) * 2 <= minOf(a.height(), b.height())
        // Do not let an inaccessible or truncated cell redirect a read to a different column.
        if (excluded.any(::beside)) throw ActionError("NOT_FOUND", tr(S.field_missing))
        val value = unique(cells.filter { beside(it.box) })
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
internal data class QueryRevision(val number: Int, val taps: List<QueryTap>, val outputs: List<FieldRule>, val parent: Int = 0)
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
    private val unitPattern = Regex("[\\p{L}%℃°]{0,8}")
    private val signerPattern = Regex("[a-f0-9]{64}(?::[a-f0-9]{64}){0,3}")
    private val uuidPattern = Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")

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
                o.numeric == first.numeric && o.unit == first.unit &&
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

    private fun store(ctx: android.content.Context) =
        android.util.AtomicFile(java.io.File(ctx.noBackupFilesDir, "vscreen-local-queries.json"))

    // Read leniently only about absence. A broken/unknown store is never treated as an empty one
    // and overwritten. The file is private and excluded from Android backup/import.
    private fun read(file: android.util.AtomicFile): List<LocalQuery> {
        val source = try { file.openRead() } catch (e: java.io.FileNotFoundException) {
            val base = file.baseFile
            if (base.exists() || java.io.File(base.path + ".new").exists() || java.io.File(base.path + ".bak").exists()) throw e
            return emptyList()
        }
        val bytes = source.use { source ->
            val data = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                check(n > 0 && data.size() + n <= MAX_BYTES)
                data.write(buf, 0, n)
            }
            data.toByteArray()
        }
        return decode(JSONObject(bytes.toString(Charsets.UTF_8)))
    }

    private fun write(file: android.util.AtomicFile, ls: List<LocalQuery>) {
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
        check(read(file) == expected)
    }

    @Synchronized fun list(ctx: android.content.Context): List<LocalQuery> = read(store(ctx))

    @Synchronized fun create(
        ctx: android.content.Context, name: String, pkg: String, signer: String,
        taps: List<QueryTap>, outputs: List<FieldRule>,
    ): LocalQuery {
        val file = store(ctx)
        val ls = read(file)
        require(text(name, 40) && ls.size < MAX_QUERIES && signerPattern.matches(signer))
        require(ls.none { it.pkg == pkg && it.name == name })
        verify(pkg, taps, outputs)
        val item = LocalQuery(UUID.randomUUID().toString(), name, pkg, signer, 1L, 1,
            listOf(QueryRevision(1, taps.toList(), outputs.toList())))
        write(file, ls + item)
        return item
    }

    /** Build precisely one changed step. The result carries the original revision for comparison. */
    internal fun repairPlan(item: LocalQuery, step: Int, replacement: QueryTap): QueryRevision {
        val before = item.current
        require(step in before.taps.indices && replacement != before.taps[step])
        require(replacement.activity == before.taps[step].activity)
        val taps = before.taps.toMutableList().also { it[step] = replacement }.toList()
        verify(item.pkg, taps, before.outputs)
        require(item.revisions.size < MAX_REVISIONS)
        return before.copy(number = item.revisions.last().number + 1, taps = taps, parent = before.number)
    }

    @Synchronized fun repair(ctx: android.content.Context, expected: LocalQuery, step: Int, replacement: QueryTap): LocalQuery =
        change(ctx, expected) { current ->
            val next = repairPlan(current, step, replacement)
            current.copy(serial = current.serial + 1, active = next.number, revisions = current.revisions + next)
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
        JSONObject().put("schema", 1).put("queries", org.json.JSONArray(ls.map { it.json() }))

    private fun LocalQuery.json() = JSONObject().put("id", id).put("name", name).put("package", pkg)
        .put("signer", signer).put("serial", serial).put("active", active)
        .put("revisions", org.json.JSONArray(revisions.map { r ->
            JSONObject().put("number", r.number).put("parent", r.parent)
                .put("taps", org.json.JSONArray(r.taps.map { tap ->
                    JSONObject().put("activity", tap.activity).put("marker", tap.marker).put("target", tap.target)
                }))
                .put("outputs", org.json.JSONArray(r.outputs.map { rule ->
                    JSONObject().put("activity", rule.activity).put("page", rule.page).put("label", rule.label)
                        .put("numeric", rule.numeric).put("unit", rule.unit)
                }))
        }))

    internal fun decode(o: JSONObject): List<LocalQuery> {
        fun JSONObject.str(k: String): String = get(k) as? String ?: error(k)
        fun JSONObject.int(k: String): Int = get(k) as? Int ?: error(k)
        fun JSONObject.seq(k: String, max: Int): List<JSONObject> = getJSONArray(k).let { a ->
            require(a.length() <= max)
            List(a.length()) { a.getJSONObject(it) }
        }
        fun JSONObject.only(vararg keys: String) { require(this.keys().asSequence().toSet() == keys.toSet()) }
        o.only("schema", "queries")
        require(o.int("schema") == 1)
        return o.seq("queries", MAX_QUERIES).map { q ->
            q.only("id", "name", "package", "signer", "serial", "active", "revisions")
            val pkg = q.str("package")
            val revs = q.seq("revisions", MAX_REVISIONS).map { r ->
                r.only("number", "parent", "taps", "outputs")
                val taps = r.seq("taps", MAX_TAPS).map {
                    it.only("activity", "marker", "target")
                    QueryTap(it.str("activity"), it.str("marker"), it.str("target"))
                }
                val outputs = r.seq("outputs", MAX_OUTPUTS).map {
                    it.only("activity", "page", "label", "numeric", "unit")
                    FieldRule(it.str("activity"), it.str("page"), it.str("label"), it.get("numeric") as? Boolean ?: error("numeric"), it.str("unit"))
                }
                verify(pkg, taps, outputs)
                QueryRevision(r.int("number"), taps, outputs, r.int("parent"))
            }
            require(revs.map { it.number } == (1..revs.size).toList())
            require(revs.first().parent == 0)
            for (rev in revs.drop(1)) {
                require(rev.parent in 1 until rev.number)
                val base = revs[rev.parent - 1]
                require(base.outputs == rev.outputs && base.taps.size == rev.taps.size)
                val delta = base.taps.zip(rev.taps).filter { (a, b) -> a != b }
                require(delta.size == 1 && delta.single().let { (a, b) -> a.activity == b.activity })
            }
            val serial = q.get("serial").let { if (it is Int || it is Long) (it as Number).toLong() else error("serial") }
            LocalQuery(q.str("id"), q.str("name"), pkg, q.str("signer"), serial, q.int("active"), revs).also {
                require(uuidPattern.matches(it.id) && text(it.name, 40) && signerPattern.matches(it.signer) &&
                    serial in revs.size.toLong() until Long.MAX_VALUE && revs.any { r -> r.number == it.active })
            }
        }.also { ls ->
            require(ls.map { it.id }.distinct().size == ls.size)
            require(ls.map { it.pkg to it.name }.distinct().size == ls.size)
        }
    }
}
