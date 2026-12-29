package com.kilon.agentvscreen.cmd

import android.graphics.Bitmap
import android.graphics.Rect
import com.kilon.agentvscreen.core.IconLook
import com.kilon.agentvscreen.core.VScreenGame
import com.kilon.agentvscreen.core.VScreenMap
import com.kilon.agentvscreen.core.VScreenOcr
import com.kilon.agentvscreen.core.VScreenPerception
import com.kilon.agentvscreen.core.VScreenDisplay
import org.json.JSONObject
import kotlin.math.abs

/**
 * Saved icons: one more way to say WHICH thing is meant, for things without words. This is the only place that decides
 * whether a saved icon is on the screen and where; the element list, `tap icon:`, conditions and lessons all ask here.
 *
 * An icon is kept with what tells it apart ([IconDraft]): its picture, the words of the row it belongs to, the app's
 * own id for it when that id is on the page once, and the page. Finding it goes from the surest to the least sure:
 *  1. the row's words say which row, the picture confirms it there;
 *  2. the wordless places the app lays out are compared with the picture;
 *  3. only when the icon is asked for by name (or the page has no layout to read) the whole picture is searched.
 * What cannot be told is said ([IconHit.Unsure]) and never picked: no remembered coordinates, no "most alike".
 */
internal sealed class IconHit {
    /** Here, and nothing else on the screen could be meant. [el]: the listed element it is; [words]: the row's words now. */
    class At(val box: Rect, val el: El?, val words: String?) : IconHit()
    /** Something looks like it, but which one, or whether it still is that one, cannot be told. */
    class Unsure(val places: List<Place>, val why: Why) : IconHit()
    /** Not on the screen. [here]: its row is, so the icon itself looks different now. */
    class None(val here: Boolean = false) : IconHit()

    class Place(val box: Rect, val words: String?)
    enum class Why {
        /** Several places look the same. */ SEVERAL,
        /** It looks right, but the words beside it are not the ones it was saved with. */ OTHER_WORDS,
        /** Saved without the words of its row, and now it is in a row somewhere else. */ NO_WORDS_KEPT,
        /** The same drawing on another page, or a title bar's button seen elsewhere: apps use one arrow for many things. */ ELSEWHERE,
    }
}

/** An icon as it was pointed out, before it has a name. */
internal class IconDraft(
    val crop: Bitmap, val box: Rect, val frameW: Int, val frameH: Int,
    /** The words that name its row, and whether the icon lies inside that element (a list row) or beside it. */
    val row: String?, val inRow: Boolean,
    /** The app's own id, when only one place of the page has it. */
    val viewId: String?,
    /** The page, in the shape of a lesson's start (app / activity / words). */
    val page: JSONObject?,
) {
    companion object {
        /** [box] of [frame] with what [els] say around it; null when the picture there is too plain to be known again. */
        fun of(frame: Bitmap, box: Rect, els: List<El>, pkg: String?, activity: String?): IconDraft? {
            val b = Rect(box)
            if (!b.intersect(0, 0, frame.width, frame.height) || b.width() < SavedIcon.MIN_SIDE || b.height() < SavedIcon.MIN_SIDE) return null
            val crop = Bitmap.createBitmap(frame, b.left, b.top, b.width(), b.height())
                .let { if (it === frame) it.copy(Bitmap.Config.ARGB_8888, false) else it }
            if (IconLook.of(crop)?.plain != false) { crop.recycle(); return null }
            val row = SavedIcon.rowOf(els, b, frame.width, frame.height)
            return IconDraft(crop, b, frame.width, frame.height, row?.key, row?.inside == true, SavedIcon.idOf(els, b),
                Teach.startJson(TeachSnap(pkg, els, activity)))
        }
    }
}

internal object SavedIcon {
    const val MIN_SIDE = 12
    /** Fewer laid-out things than this and the page is a picture (a game, a canvas): there is nothing to go by but looks. */
    private const val FEW = 3

    class Row(val el: El, val key: String, val inside: Boolean)

    /** The part of a row's words that names it: the first that is a word, not a value ("蓝牙 · 已开启" → 蓝牙, "3 · 购物车" → 购物车). */
    internal fun keyOf(text: String): String? = text.split(" · ", "\n").map { it.trim() }
        .firstOrNull { t -> t.length >= 2 && t.any { it.isLetter() } && !VScreenGame.isValue(t) }?.take(40)

    /** The words of a page's elements, taken apart once however many icons are looked for. */
    class Said(els: List<El>) {
        private val parts: List<Pair<El, List<String>>> by lazy {
            els.filter { it.kind == ElKind.TEXT && !it.editable }.map { e -> e to e.text.split(" · ", "\n").map { VScreenOcr.norm(it.trim().take(40)) } }
        }
        fun rows(key: String): List<El> { val k = VScreenOcr.norm(key); return if (k.isEmpty()) emptyList() else parts.filter { k in it.second }.map { it.first } }
    }

    /**
     * What [box] belongs to: the smallest laid-out thing with words around it (a list row, a labelled button), else
     * the nearest words on the same line. Titles, input boxes and values name no row.
     */
    fun rowOf(els: List<El>, box: Rect, w: Int, h: Int): Row? {
        val cx = box.centerX(); val cy = box.centerY()
        val worded = els.filter { it.kind == ElKind.TEXT && !it.editable && !it.heading && !it.toolbarTitle }
        worded.filter { it.fromA11y && it.box.contains(cx, cy) && it.box.width().toLong() * it.box.height() <= w.toLong() * h / 4 }
            .sortedBy { it.box.width().toLong() * it.box.height() }
            .firstNotNullOfOrNull { e -> keyOf(e.text)?.let { return Row(e, it, true) } }
        // The strip at the top is the title bar: what is said there changes from page to page, the buttons stay.
        if (cy < h * TITLE_BAR) return null
        return worded.filter { it.box.centerY() in box.top..box.bottom && !it.box.contains(cx, cy) }
            .sortedBy { abs(it.box.centerX() - cx) }
            .firstNotNullOfOrNull { e -> keyOf(e.text)?.let { Row(e, it, false) } }
    }
    private const val TITLE_BAR = 0.09

    /** The listed wordless thing [box] is, if any. */
    fun elementOf(els: List<El>, box: Rect): El? = els.filter { !it.editable && (it.kind == ElKind.NO_TEXT || it.iconButton) && overlap(it.box, box) >= 0.4 }
        .maxByOrNull { overlap(it.box, box) }

    private fun overlap(a: Rect, b: Rect): Double {
        val i = Rect(a); if (!i.intersect(b)) return 0.0
        val x = i.width().toDouble() * i.height()
        return x / (a.width().toDouble() * a.height() + b.width().toDouble() * b.height() - x)
    }

    /** The app's id of the thing at [box], when nothing else on the page has it (a class name is not an id). */
    fun idOf(els: List<El>, box: Rect): String? = elementOf(els, box)?.takeIf { it.fromA11y && it.kind == ElKind.NO_TEXT }?.hint
        ?.takeIf { id -> telling(id) && els.count { it.kind == ElKind.NO_TEXT && it.hint == id } == 1 }

    /**
     * An id a person gave (iv_cart, search_button). A shrunk app has one word for all of them ("obfuscated"), or a few
     * letters that mean another thing after its next update.
     */
    internal fun telling(id: String) = id.first().isLowerCase() && id.length >= 5 && Regex("[a-z]{3}").containsMatchIn(id) && !id.contains("obfuscated")

    /** The page is a picture: next to nothing is laid out that could be read or compared. */
    fun drawn(els: List<El>): Boolean = els.count { it.fromA11y && (it.kind == ElKind.TEXT || it.clickable) } < FEW

    /** Compared pictures of saved icons, so a look does not read files. */
    private val looks = object : LinkedHashMap<String, IconLook?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IconLook?>?) = size > 60
    }
    fun lookOf(pkg: String, m: VScreenMap.IconMark, frameW: Int, frameH: Int): IconLook? {
        val b = m.boxIn(frameW, frameH)
        val key = "$pkg|${m.name}|${m.at}|${b.width()}x${b.height()}"
        synchronized(looks) { if (looks.containsKey(key)) return looks[key] }
        val look = VScreenMap.iconBitmap(pkg, m.name)?.let { bmp ->
            // Older icons say their size in thousandths only; a picture not made smaller (96 px then) has it exactly.
            val own = m.side <= 0 && maxOf(bmp.width, bmp.height) < 96 && abs(bmp.width - b.width()) <= 3 && abs(bmp.height - b.height()) <= 3
            try { if (own) IconLook.of(bmp) else IconLook.of(bmp, b.width(), b.height()) } finally { bmp.recycle() }
        }
        synchronized(looks) { looks[key] = look }
        return look
    }

    /**
     * Where [m] is on [frame], whose elements are [els]. [wide]: search the whole picture when the laid-out places
     * do not settle it. [byId]: the app's own id is enough when the page is the same (a tap; not a condition, which
     * may be about how the icon looks).
     */
    fun find(m: VScreenMap.IconMark, look: IconLook, frame: Bitmap, els: List<El>, activity: String?, wide: Boolean, byId: Boolean = false, said: Said = Said(els)): IconHit {
        val hit = seek(m, look, frame, els, activity, wide, byId, said)
        if (hit !is IconHit.At) return hit
        val barred = m.row == null && !drawn(els) && m.boxIn(frame.width, frame.height).centerY() < frame.height * TITLE_BAR && hit.box.centerY() > frame.height * TITLE_BAR * 2
        return if (m.onPage(activity) && !barred) hit else IconHit.Unsure(listOf(IconHit.Place(hit.box, hit.words)), IconHit.Why.ELSEWHERE)
    }

    private fun seek(m: VScreenMap.IconMark, look: IconLook, frame: Bitmap, els: List<El>, activity: String?, wide: Boolean, byId: Boolean, said: Said): IconHit {
        val was = m.boxIn(frame.width, frame.height)
        fun moved(b: Rect) = abs(b.centerY() - was.centerY()) > frame.height / 50 || abs(b.centerX() - was.centerX()) > frame.width / 25
        fun wordsAt(b: Rect) = rowOf(els, b, frame.width, frame.height)?.el?.text
        fun at(b: Rect) = IconHit.At(b, elementOf(els, b) ?: rowOf(els, b, frame.width, frame.height)?.takeIf { it.inside && it.el.clickable }?.el, wordsAt(b))
        fun same(hits: List<IconLook.Hit>): List<IconLook.Hit> {
            val good = hits.filter { it.score >= IconLook.SAME }.sortedByDescending { it.score }
            val out = ArrayList<IconLook.Hit>()
            for (h in good) if (out.none { IconLook.samePlace(it.box, h.box) }) out += h
            // One clearly better than the rest is the one; the rest are lookalikes.
            return out.filter { it.score >= out[0].score - IconLook.LEAD }
        }
        if (byId && m.viewId != null && m.onPage(activity)) {
            val own = els.filter { it.kind == ElKind.NO_TEXT && it.hint == m.viewId }
            val b = own.singleOrNull()?.box
            if (b != null && abs(b.width() - was.width()) <= was.width() / 4 && abs(b.height() - was.height()) <= was.height() / 4 &&
                (m.row == null || wordsAt(b)?.let { t -> VScreenOcr.norm(t).contains(VScreenOcr.norm(m.row)) } == true)) return at(b)
        }
        if (m.row != null) {
            val rows = said.rows(m.row).filter { !m.inRow || was.centerX() in it.box.left..it.box.right }
            val hits = same(rows.mapNotNull { e ->
                val x = maxOf(8, was.width() / 3)
                val ys = if (m.inRow) (e.box.top - was.height() / 4)..(e.box.bottom - was.height() * 3 / 4) else (e.box.centerY() - was.height())..e.box.centerY()
                look.bestIn(frame, Rect(was.left - x, ys.first, was.left + x, maxOf(ys.first, ys.last)), guess = was.left to e.box.centerY() - was.height() / 2)
            })
            if (hits.size == 1) return at(hits[0].box)
            if (hits.size > 1) return IconHit.Unsure(hits.map { IconHit.Place(it.box, wordsAt(it.box)) }, IconHit.Why.SEVERAL)
            if (rows.isNotEmpty()) return IconHit.None(here = true)
            // For the list that is all there is to say; whoever asks for it by name is told more.
            if (!wide) return IconHit.None()
            // Its words are gone. The same picture where it was: the row went away and another took its place, or the
            // words beside a fixed button changed. Only a look at the screen can tell.
            val there = look.bestIn(frame, Rect(was.left - 8, was.top - 8, was.left + 8, was.top + 8))
            return if (there != null && there.score >= IconLook.SAME) IconHit.Unsure(listOf(IconHit.Place(there.box, wordsAt(there.box))), IconHit.Why.OTHER_WORDS)
                else IconHit.None()
        }
        val places = els.filter { !it.editable && (it.kind == ElKind.NO_TEXT || it.iconButton) && fits(it.box, was) }
        var hits = same(places.mapNotNull { e ->
            val dx = abs(e.box.width() - was.width()) / 2 + 6; val dy = abs(e.box.height() - was.height()) / 2 + 6
            val l = e.box.centerX() - was.width() / 2; val t = e.box.centerY() - was.height() / 2
            look.bestIn(frame, Rect(l - dx, t - dy, l + dx, t + dy))
        })
        if (hits.isEmpty() && wide) hits = same(look.search(frame))
        if (hits.isEmpty()) return IconHit.None()
        if (hits.size > 1) return IconHit.Unsure(hits.map { IconHit.Place(it.box, wordsAt(it.box)) }, IconHit.Why.SEVERAL)
        val b = hits[0].box
        // Kept before icons kept their row's words, and now in a row somewhere else: it could be any row's.
        val row = rowOf(els, b, frame.width, frame.height)?.takeIf { it.inside && elementOf(els, b)?.box != it.el.box }
        if (row != null && moved(b)) return IconHit.Unsure(listOf(IconHit.Place(b, row.el.text)), IconHit.Why.NO_WORDS_KEPT)
        return at(b)
    }

    private fun fits(a: Rect, b: Rect) = a.width() * 10 in b.width() * 5..b.width() * 20 && a.height() * 10 in b.height() * 5..b.height() * 20

    /** [els] with the saved icons of this page named in them: a listed thing gets the name, one the app does not lay out is added. */
    fun named(frame: Bitmap, pkg: String?, activity: String?, els: List<El>): List<El> {
        val marks = pkg?.let { VScreenMap.icons(it) }.orEmpty().filter { it.onPage(activity) }
        if (marks.isEmpty()) return els
        val wide = drawn(els)
        val said = Said(els)
        val names = HashMap<El, String>()
        val more = ArrayList<El>()
        for (m in marks) {
            val look = lookOf(pkg!!, m, frame.width, frame.height) ?: continue
            val hit = find(m, look, frame, els, activity, wide, said = said) as? IconHit.At ?: continue
            val name = m.name + m.note.let { if (it.isBlank()) "" else "(${it.take(24)})" }
            val e = hit.el
            if (e != null) names[e] = names[e]?.let { "$it icon:$name" } ?: name
            else more += El(0, "", hit.box, fromA11y = false, clickable = true, kind = ElKind.NO_TEXT, icon = name)
        }
        if (names.isEmpty() && more.isEmpty()) return els
        val top = els.maxOfOrNull { it.n } ?: 0
        return els.map { e -> names[e]?.let { e.copy(icon = it) } ?: e } + more.mapIndexed { i, e -> e.copy(n = top + 1 + i) }
    }

    /** The elements to look for an icon among, without waiting for a new reading of the words. */
    fun elementsNow(d: VScreenDisplay): List<El> =
        mergeElements(d, runCatching { a11yRaw(d) }.getOrDefault(emptyList()), VScreenPerception.reading(d.displayId, 0L, 0)?.items)

    // ── what the user boxed (ask --area), until it is saved ──

    class Area(val n: Int, val generation: Long, val pkg: String, val draft: IconDraft, val at: Long)
    private const val KEEP_MS = 10 * 60_000L
    private val areas = LinkedHashMap<String, Area>()
    fun remember(key: String, a: Area) = synchronized(areas) {
        areas.remove(key)?.draft?.crop?.recycle(); areas[key] = a
        while (areas.size > 4) areas.remove(areas.keys.first())?.draft?.crop?.recycle()
    }
    fun area(key: String, n: Int, generation: Long, now: Long): Area? = synchronized(areas) {
        areas[key]?.takeIf { it.n == n && it.generation == generation && now - it.at <= KEEP_MS }
    }
}

/** The saved icons steps name, anywhere in them: targets and conditions, inside try / if / repeat too. */
internal fun iconsIn(steps: List<Step>): Set<String> = LinkedHashSet<String>().also { out ->
    fun walk(list: List<Step>) { for (s in list) {
        (s.target as? StepTarget.Icon)?.let { out += it.name }
        s.until.orEmpty().forEach { c -> if (c.kind == CondKind.ICON || c.kind == CondKind.ICON_GONE) c.text?.let { out += it } }
        walk(s.body); walk(s.alt)
    } }
    walk(steps)
}
internal fun iconsIn(body: String): Set<String> = if (!body.contains("icon:", ignoreCase = true)) emptySet()
    else runCatching { iconsIn(Steps.parseAll(body)) }.getOrDefault(emptySet())

/** [body] with `icon:[old]` written `icon:[new]`. */
internal fun renameIcon(body: String, old: String, new: String): String =
    Regex("(icon:)" + Regex.escape(old) + "(?=$|[\\s;；\"”'}|,，])", RegexOption.IGNORE_CASE).replace(body) { it.groupValues[1] + new }
