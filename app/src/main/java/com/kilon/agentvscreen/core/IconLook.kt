package com.kilon.agentvscreen.core

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What a saved icon looks like, and how much a place on a frame looks like it.
 *
 * Icons of one app are alike (the same ring, the same ground, another glyph). On a settings page the best WRONG row
 * scored 0.97 and the right one 0.99 and up, wherever the page was scrolled to. So [SAME] is strict, there is no
 * shortcut at the place the icon was SAVED at, and whoever asks learns about every place that looks the same: a
 * picture alone does not say which of two rows is meant.
 *
 * The score is a correlation over all three colour channels with one mean, so colour counts. Cells are area averages
 * taken at exact pixel positions: a page scrolled by an odd number of pixels does not blur the comparison. Other
 * brightness or contrast (a button gone grey) is another look. Another theme or a redrawn icon scores below [SAME]:
 * not found, which is the safe answer; the limit is not to be lowered to find more.
 */
internal class IconLook private constructor(
    /** Size on the frame, in pixels. */
    val w: Int, val h: Int,
    private val fine: Cells, private val coarse: Cells,
) {
    private class Cells(val cols: Int, val rows: Int, val v: FloatArray, val norm: Float, val mean: FloatArray)

    /** Too plain to be told from its surroundings. */
    val plain: Boolean get() = fine.norm / sqrt(fine.v.size.toFloat()) < MIN_CONTRAST

    /** Sums of pixels over a part of a frame: any box's mean colour in four reads per channel. */
    private class Sums(val left: Int, val top: Int, val w: Int, val h: Int, px: IntArray) {
        val s = Array(3) { IntArray((w + 1) * (h + 1)) }
        init {
            val (r, g, b) = s
            for (y in 0 until h) {
                var sr = 0; var sg = 0; var sb = 0
                val up = y * (w + 1); val row = up + w + 1
                for (x in 0 until w) {
                    val c = px[y * w + x]
                    sr += (c shr 16) and 0xff; sg += (c shr 8) and 0xff; sb += c and 0xff
                    r[row + x + 1] = r[up + x + 1] + sr; g[row + x + 1] = g[up + x + 1] + sg; b[row + x + 1] = b[up + x + 1] + sb
                }
            }
        }
        fun mean(ch: Int, x0: Int, y0: Int, x1: Int, y1: Int): Float {
            val a = s[ch]; val k = w + 1
            return (a[y1 * k + x1] - a[y0 * k + x1] - a[y1 * k + x0] + a[y0 * k + x0]).toFloat() / ((x1 - x0) * (y1 - y0))
        }
    }

    /** The cells of one look laid on the frame: where each begins, in pixels from the corner. */
    private inner class Grid(val t: Cells) {
        private val ex = IntArray(t.cols + 1) { (it * w.toFloat() / t.cols).roundToInt() }
        private val ey = IntArray(t.rows + 1) { (it * h.toFloat() / t.rows).roundToInt() }
        private val buf = FloatArray(t.v.size)
        /** How much the box at ([x], [y]) of [s] looks like this icon, 0..1. */
        fun score(s: Sums, x: Int, y: Int): Double {
            var k = 0
            for (j in 0 until t.rows) for (i in 0 until t.cols) for (ch in 0..2)
                buf[k++] = s.mean(ch, x + ex[i], y + ey[j], x + ex[i + 1], y + ey[j + 1])
            return compare(t, buf)
        }
    }

    /** A hit: where, and how alike (0..1). */
    class Hit(val box: Rect, val score: Double)

    /**
     * The best place whose top left corner lies in [corners] (frame pixels), whatever its score; null when none fits.
     * Whoever asks knows about where it should be ([guess], else the middle): that place is tried first, and only when
     * it is not there are the rest compared, roughly and then closely at the best few.
     */
    fun bestIn(frame: Bitmap, corners: Rect, guess: Pair<Int, Int>? = null): Hit? {
        val x0 = max(0, corners.left); val y0 = max(0, corners.top)
        val x1 = min(frame.width - w, corners.right); val y1 = min(frame.height - h, corners.bottom)
        if (x1 < x0 || y1 < y0) return null
        val aw = x1 - x0 + w; val ah = y1 - y0 + h
        val px = IntArray(aw * ah)
        frame.getPixels(px, 0, aw, x0, y0, aw, ah)
        val s = Sums(x0, y0, aw, ah, px)
        val near = Grid(fine)
        val xs = x1 - x0; val ys = y1 - y0
        var bx = 0; var by = 0; var best = -1.0
        /** Up the hill from ([x], [y]), in steps of 4, 2 and 1 pixels. */
        fun climb(x: Int, y: Int) {
            var cx = x; var cy = y; var top = near.score(s, x, y)
            for (step in intArrayOf(4, 2, 1)) while (true) {
                val fx = cx; val fy = cy
                for (d in AROUND) {
                    val nx = fx + d[0] * step; val ny = fy + d[1] * step
                    if (nx !in 0..xs || ny !in 0..ys) continue
                    val v = near.score(s, nx, ny)
                    if (v > top) { top = v; cx = nx; cy = ny }
                }
                if (cx == fx && cy == fy) break
            }
            if (top > best) { best = top; bx = cx; by = cy }
        }
        climb(((guess?.first ?: (x0 + xs / 2)) - x0).coerceIn(0, xs), ((guess?.second ?: (y0 + ys / 2)) - y0).coerceIn(0, ys))
        if (best < SAME && (xs > 8 || ys > 8)) {
            val far = Grid(coarse)
            val step = max(2, max(w / coarse.cols, h / coarse.rows) / 2)
            val nx = xs / step + 1; val ny = ys / step + 1
            val rough = DoubleArray(nx * ny) { far.score(s, it % nx * step, it / nx * step) }
            var tried = 0
            for (i in rough.indices.sortedByDescending { rough[it] }) {
                val x = i % nx; val y = i / nx
                // Only the tops: a point beside a better one leads up the same hill.
                if ((-1..1).any { dy -> (-1..1).any { dx -> x + dx in 0 until nx && y + dy in 0 until ny && rough[(y + dy) * nx + x + dx] > rough[i] } }) continue
                climb(x * step, y * step)
                if (best >= SAME || ++tried >= 3) break
            }
        }
        return Hit(Rect(x0 + bx, y0 + by, x0 + bx + w, y0 + by + h), best.coerceAtLeast(0.0))
    }

    /** The places all over [frame] that look most like this, best first, each place once. */
    fun search(frame: Bitmap): List<Hit> {
        if (frame.width < w || frame.height < h) return emptyList()
        val cw = w.toFloat() / coarse.cols; val chh = h.toFloat() / coarse.rows
        val sw = (frame.width / cw).toInt(); val sh = (frame.height / chh).toInt()
        val small = shrink(frame, sw, sh, cw, chh)
        val n = coarse.v.size
        val win = FloatArray(n)
        val pw = sw - coarse.cols + 1; val ph = sh - coarse.rows + 1
        val score = FloatArray(pw * ph)
        for (y in 0 until ph) for (x in 0 until pw) {
            var k = 0
            for (j in 0 until coarse.rows) {
                var p = ((y + j) * sw + x) * 3
                repeat(coarse.cols * 3) { win[k++] = small[p++] }
            }
            score[y * pw + x] = compare(coarse, win).toFloat()
        }
        // Peaks, best first; a place within half an icon of a better one is the same place.
        val order = score.indices.filter { score[it] >= COARSE_MIN }.sortedByDescending { score[it] }
        val peaks = ArrayList<IntArray>()
        for (i in order) {
            val x = i % pw; val y = i / pw
            if (peaks.any { abs(it[0] - x) * 2 < coarse.cols && abs(it[1] - y) * 2 < coarse.rows }) continue
            peaks += intArrayOf(x, y)
            if (peaks.size >= MAX_PEAKS) break
        }
        val out = ArrayList<Hit>()
        for ((x, y) in peaks) {
            val l = (x * cw).roundToInt(); val t = (y * chh).roundToInt()
            val r = max(2, max(cw, chh).roundToInt())
            val hit = bestIn(frame, Rect(l - r, t - r, l + r, t + r)) ?: continue
            if (out.none { samePlace(it.box, hit.box) }) out += hit
        }
        return out.sortedByDescending { it.score }
    }

    companion object {
        private val AROUND = arrayOf(intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1), intArrayOf(-1, -1), intArrayOf(1, 1), intArrayOf(-1, 1), intArrayOf(1, -1))
        /** At least this alike to be called the same icon. Measured: right 0.99+, the best wrong one 0.97. */
        const val SAME = 0.985
        /** Two places this close in score cannot be told apart by the picture. */
        const val LEAD = 0.01
        private const val GRID = 32
        private const val COARSE_MIN = 0.45f
        private const val MAX_PEAKS = 20
        /** Mean difference from the mean colour, 0..255. */
        private const val MIN_CONTRAST = 6f

        /** Two boxes of one size that are the same place. */
        fun samePlace(a: Rect, b: Rect) = abs(a.centerX() - b.centerX()) * 2 < a.width() && abs(a.centerY() - b.centerY()) * 2 < a.height()

        /** The look of [picture], drawn [w] x [h] pixels big on the frame. */
        fun of(picture: Bitmap, w: Int = picture.width, h: Int = picture.height): IconLook? {
            if (picture.isRecycled || w < 8 || h < 8) return null
            val px = IntArray(picture.width * picture.height)
            picture.getPixels(px, 0, picture.width, 0, 0, picture.width, picture.height)
            val s = Sums(0, 0, picture.width, picture.height, px)
            val long = max(w, h)
            // A cell of the coarse look is at least 6 px, so a small icon does not make the whole-screen search slow.
            return IconLook(w, h, cells(s, w, h, min(GRID, long / 2)), cells(s, w, h, min(12, long / 6).coerceAtLeast(3)))
        }

        private fun cells(s: Sums, w: Int, h: Int, grid: Int): Cells {
            val long = max(w, h)
            val cols = (grid * w.toFloat() / long).roundToInt().coerceIn(2, w)
            val rows = (grid * h.toFloat() / long).roundToInt().coerceIn(2, h)
            val v = FloatArray(cols * rows * 3)
            // The same edges as on the frame ([ex]), as shares of the picture: exact when it was not made smaller.
            fun edge(i: Int, n: Int, size: Int, of: Int) = (i * size.toFloat() / n).roundToInt().toFloat() / size * of
            var k = 0
            for (j in 0 until rows) for (i in 0 until cols) for (ch in 0..2)
                v[k++] = area(s, ch, edge(i, cols, w, s.w), edge(j, rows, h, s.h), edge(i + 1, cols, w, s.w), edge(j + 1, rows, h, s.h))
            val mean = FloatArray(3) { c -> var t = 0f; var i = c; while (i < v.size) { t += v[i]; i += 3 }; t / (cols * rows) }
            val m = (mean[0] + mean[1] + mean[2]) / 3f
            var q = 0f
            for (i in v.indices) { v[i] -= m; q += v[i] * v[i] }
            return Cells(cols, rows, v, sqrt(q), mean)
        }

        /** Mean of a box with fractional edges: the sums read between pixels. */
        private fun area(s: Sums, ch: Int, x0: Float, y0: Float, x1: Float, y1: Float): Float {
            val a = s.s[ch]; val k = s.w + 1
            fun at(x: Float, y: Float): Double {
                val xi = min(x.toInt(), s.w - 1); val yi = min(y.toInt(), s.h - 1)
                val fx = (x - xi).toDouble(); val fy = (y - yi).toDouble()
                val p = yi * k + xi
                return (a[p] * (1 - fx) + a[p + 1] * fx) * (1 - fy) + (a[p + k] * (1 - fx) + a[p + k + 1] * fx) * fy
            }
            return ((at(x1, y1) - at(x0, y1) - at(x1, y0) + at(x0, y0)) / ((x1 - x0) * (y1 - y0))).toFloat()
        }

        private fun compare(t: Cells, v: FloatArray): Double {
            var r = 0f; var g = 0f; var b = 0f
            var i = 0
            while (i < v.size) { r += v[i]; g += v[i + 1]; b += v[i + 2]; i += 3 }
            val n = v.size / 3
            if (abs(r / n - t.mean[0]) > MAX_SHADE || abs(g / n - t.mean[1]) > MAX_SHADE || abs(b / n - t.mean[2]) > MAX_SHADE) return 0.0
            val m = (r + g + b) / v.size
            var dot = 0f; var q = 0f
            for (k in v.indices) { val d = v[k] - m; dot += d * t.v[k]; q += d * d }
            val norm = sqrt(q)
            if (t.norm <= 0f || norm < t.norm * 0.6f || norm > t.norm * 1.6f) return 0.0
            return (dot / (norm * t.norm)).toDouble().coerceIn(0.0, 1.0)
        }
        /** A mean colour further away than this is another state (greyed out, highlighted) or another icon. */
        private const val MAX_SHADE = 40f

        /** [frame] as [sw] x [sh] cells of [cw] x [ch] pixels, area averaged; r, g, b in turn. Read in strips. */
        private fun shrink(frame: Bitmap, sw: Int, sh: Int, cw: Float, ch: Float): FloatArray {
            val out = FloatArray(sw * sh * 3)
            val fw = frame.width
            val ex = IntArray(sw + 1) { min(fw, (it * cw).roundToInt()) }
            val strip = IntArray(fw * (ch.toInt() + 2))
            for (j in 0 until sh) {
                val y0 = min(frame.height - 1, (j * ch).roundToInt()); val y1 = min(frame.height, max(y0 + 1, ((j + 1) * ch).roundToInt()))
                frame.getPixels(strip, 0, fw, 0, y0, fw, y1 - y0)
                for (i in 0 until sw) {
                    var r = 0; var g = 0; var b = 0
                    for (y in 0 until y1 - y0) for (x in ex[i] until ex[i + 1]) {
                        val c = strip[y * fw + x]; r += (c shr 16) and 0xff; g += (c shr 8) and 0xff; b += c and 0xff
                    }
                    val n = ((y1 - y0) * (ex[i + 1] - ex[i])).coerceAtLeast(1).toFloat(); val p = (j * sw + i) * 3
                    out[p] = r / n; out[p + 1] = g / n; out[p + 2] = b / n
                }
            }
            return out
        }
    }
}
