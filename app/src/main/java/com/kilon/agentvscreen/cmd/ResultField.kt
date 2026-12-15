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
