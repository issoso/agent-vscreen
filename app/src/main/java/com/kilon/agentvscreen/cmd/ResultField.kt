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
 * Tappable wrappers are useful for operating the screen, but a row's unnamed wrapper must not
 * consume both cells. A fresh visual number wins over a lagging tree, including "8" vs "18".
 * Keep the input masks even when the normal merger would discard a duplicate wrapper.
 */
internal fun fieldElements(height: Int, nodes: List<El>, ocr: List<VScreenOcr.Item>?): List<El> {
    val (hidden, visible) = nodes.partition { it.password || it.editable || it.search || it.kind == ElKind.LINK }
    val words = ocr.orEmpty().filter { word ->
        !VScreenOcr.isJunk(word) && hidden.none { Rect.intersects(it.box, word.box) }
    }
    val cells = visible.filter { node ->
        !node.placeholder && !node.scrollable && !node.iconButton &&
            hidden.none { Rect.intersects(it.box, node.box) } &&
            !(node.text.any(Char::isDigit) && words.any { word ->
                node.box.contains(word.cx, word.cy) && word.text.any(Char::isDigit) &&
                    node.text.filter(Char::isDigit) != word.text.filter(Char::isDigit)
            })
    }
    return mergeElements(height, cells, words) + hidden
}

/** A single immutable observation. The picker and later reads run exactly the same resolver. */
internal class FieldPage(
    val activity: String, elements: List<El>, val version: Long, val checkedAt: Long,
) {
    private val privateBoxes = elements.filter { it.editable || it.password || it.search || it.kind == ElKind.LINK }.map { it.box }
    private val cells = elements.filter { el ->
        !el.placeholder && !el.iconButton && !el.detected && !el.scrollable && !el.box.isEmpty &&
            el.text.isNotBlank() && ShotStore.REF !in el.text && el.text.length <= 80 && !el.text.endsWith("…") &&
            privateBoxes.none { Rect.intersects(it, el.box) }
    }.map { it.copy(text = ScreenText.clean(it.text), box = Rect(it.box)) }.filter { it.text.isNotBlank() && ShotStore.REF !in it.text }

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
        val value = unique(cells.filter { el ->
            val a = label.box
            val b = el.box
            b.left >= a.right && abs(b.centerY() - a.centerY()) * 2 <= minOf(a.height(), b.height())
        })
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
