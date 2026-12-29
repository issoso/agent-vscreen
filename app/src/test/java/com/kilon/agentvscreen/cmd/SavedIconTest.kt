package com.kilon.agentvscreen.cmd

import android.graphics.Bitmap
import android.graphics.Rect
import com.kilon.agentvscreen.core.IconLook
import com.kilon.agentvscreen.core.KeptPack
import com.kilon.agentvscreen.core.VScreenMap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.hypot

/**
 * 2.1.1-beta9. A settings page kept 8 row icons; scrolled by half a screen, 7 of 8 were "found" on another row, and with
 * the icons scrolled away 12 of 12 were still "found". The rows here are alike in the same way: one ring, one ground,
 * another glyph.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavedIconTest {
    private val pkg = "com.example.settings"
    private val act = "$pkg/.Main"
    private val W = 720; private val H = 1600; private val ROW = 160; private val SIDE = 90; private val X = 40
    private val names = listOf("WLAN", "蓝牙", "移动网络", "荣耀互联", "更多连接", "桌面", "显示", "声音", "通知", "生物识别", "应用", "电池")

    @Before fun setUp() { VScreenMap.init(org.robolectric.RuntimeEnvironment.getApplication()); wipe() }
    @After fun tearDown() = wipe()
    private fun wipe() { VScreenMap.clearCache(); VScreenMap.icons(pkg).forEach { VScreenMap.deleteIcon(pkg, it.name) }
        VScreenMap.segments(pkg).forEach { VScreenMap.deleteSegment(pkg, it.name) }; VScreenMap.setProfile(pkg, mapOf("before" to "", "after" to "")) }

    /** The picture and the elements of the page scrolled down by [by]; [glyphs]: which glyph each row has. */
    private class Page(val frame: Bitmap, val els: List<El>)
    private fun page(by: Int, rows: List<String> = names, glyphs: List<Int> = names.indices.toList(), dark: Boolean = false, button: Boolean = false): Page {
        val px = IntArray(W * H) { if (dark) 0xff101014.toInt() else 0xfff4f4f8.toInt() }
        val els = ArrayList<El>()
        rows.forEachIndexed { i, t ->
            val top = 200 + i * ROW - by
            draw(px, X, top + (ROW - SIDE) / 2, glyphs[i], dark)
            val b = Rect(0, top, W, top + ROW)
            if (b.centerY() in 0 until H) {
                els += El(els.size + 1, "$t · 已开启", b, fromA11y = true, clickable = true)
                if (button) els += El(els.size + 1, "", Rect(X, top + (ROW - SIDE) / 2, X + SIDE, top + (ROW + SIDE) / 2), fromA11y = true, clickable = true, kind = ElKind.NO_TEXT, hint = "iv_icon")
            }
        }
        return Page(Bitmap.createBitmap(px, W, H, Bitmap.Config.ARGB_8888), els)
    }
    private fun draw(px: IntArray, left: Int, top: Int, glyph: Int, dark: Boolean = false) {
        for (y in 0 until SIDE) for (x in 0 until SIDE) {
            val r = hypot(x - SIDE / 2.0, y - SIDE / 2.0)
            // A small glyph (a bar pattern per number) on the same blue disc.
            val gx = (x - 27) / 9; val gy = (y - 27) / 9
            val on = x in 27..62 && y in 27..62 && ((glyph * 2654435761L ushr (gy * 4 + gx)) and 1L) == 1L
            val c = when { on -> 0xffffffff; r < 40 -> if (dark) 0xff20407f else 0xff2f7bff; r < 44 -> if (dark) 0xff30303a else 0xffd0dcf4; else -> 0L }.toInt()
            if (c != 0 && top + y in 0 until H) px[(top + y) * W + left + x] = c
        }
    }
    private fun iconBox(i: Int, by: Int) = Rect(X, 200 + i * ROW - by + (ROW - SIDE) / 2, X + SIDE, 200 + i * ROW - by + (ROW + SIDE) / 2)

    private fun keep(name: String, p: Page, box: Rect) = VScreenMap.saveIcon(pkg, name, IconDraft.of(p.frame, box, p.els, pkg, act)!!)!!
    private fun find(name: String, p: Page, wide: Boolean = true, byId: Boolean = true): IconHit {
        val m = VScreenMap.icon(pkg, name)!!
        return SavedIcon.find(m, SavedIcon.lookOf(pkg, m, W, H)!!, p.frame, p.els, act, wide, byId)
    }

    @Test fun `every row icon is found on its own row or not at all, wherever the page is scrolled to`() {
        val start = page(0)
        (0..7).forEach { keep(names[it], start, iconBox(it, 0)) }
        assertEquals("蓝牙", VScreenMap.icon(pkg, "蓝牙")!!.row)
        for (by in listOf(0, 3, 157, 500, 613, 1100)) {
            val p = page(by)
            for (i in 0..7) {
                val want = iconBox(i, by)
                val hit = find(names[i], p)
                if (want.top - (ROW - SIDE) / 2 >= 0) {
                    assertTrue("${names[i]} at $by: $hit", hit is IconHit.At)
                    assertTrue("${names[i]} at $by", IconLook.samePlace((hit as IconHit.At).box, want))
                    assertTrue(hit.words!!.startsWith(names[i]))
                } else assertFalse("${names[i]} at $by is not on the screen", hit is IconHit.At && !IconLook.samePlace(hit.box, want))
            }
        }
    }

    @Test fun `an icon that is not in the middle of its row is found too`() {
        val start = page(0)
        fun low(p: Page) = Page(p.frame, p.els.map { it.copy(box = Rect(it.box.left, it.box.top - 40, it.box.right, it.box.bottom)) })
        (0..7).forEach { keep(names[it], low(start), iconBox(it, 0)) }
        for (by in listOf(0, 157, 501)) for (i in 4..7) {
            val hit = find(names[i], low(page(by)))
            assertTrue("${names[i]} at $by: $hit", hit is IconHit.At && IconLook.samePlace(hit.box, iconBox(i, by)))
        }
    }

    @Test fun `without words to go by a lookalike is never taken for it`() {
        val start = page(0)
        fun bare(p: Page) = Page(p.frame, emptyList())
        (0..7).forEach { keep(names[it], bare(start), iconBox(it, 0)) }
        for (by in listOf(0, 41, 500, 1100)) for (i in 0..7) {
            val hit = find(names[i], bare(page(by)))
            val there = iconBox(i, by).top >= 0
            assertEquals("${names[i]} at $by: $hit", there, hit is IconHit.At)
            if (hit is IconHit.At) assertTrue(IconLook.samePlace(hit.box, iconBox(i, by)))
        }
    }

    @Test fun `the same button on every row goes by the row, and a row that went away is not replaced by the next`() {
        val files = listOf("报告.pdf", "照片.jpg", "合同.docx"); val bin = listOf(5, 5, 5)
        val p = page(0, files, bin)
        keep("bin", p, iconBox(1, 0))
        val scrolled = find("bin", page(160, files, bin))
        assertTrue(IconLook.samePlace((scrolled as IconHit.At).box, iconBox(1, 160)))
        // The second file was deleted and the third moved up to its place.
        val after = find("bin", page(0, listOf("报告.pdf", "合同.docx"), listOf(5, 5)))
        assertEquals(IconHit.Why.OTHER_WORDS, (after as IconHit.Unsure).why)
        // Two rows of that name: it cannot be told which.
        val twice = find("bin", page(0, listOf("照片.jpg", "报告.pdf", "照片.jpg"), bin))
        assertEquals(IconHit.Why.SEVERAL, (twice as IconHit.Unsure).why)
        assertEquals(2, twice.places.size)
    }

    @Test fun `an icon kept by an older version is not trusted on another row`() {
        val start = page(0)
        val d = IconDraft.of(start.frame, iconBox(1, 0), emptyList(), pkg, act)!!
        VScreenMap.saveIcon(pkg, "old", IconDraft(d.crop, d.box, W, H, null, false, null, null))
        assertTrue(find("old", page(0)) is IconHit.At)
        val moved = find("old", page(160))
        assertEquals(IconHit.Why.NO_WORDS_KEPT, (moved as IconHit.Unsure).why)
        assertTrue(moved.places[0].words!!.startsWith("蓝牙"))
        assertTrue(find("old", page(1100)) is IconHit.None)
    }

    @Test fun `another theme is another look, unless the app itself says which button it is`() {
        val start = page(0)
        keep("w", start, iconBox(0, 0))
        val dark = find("w", page(0, dark = true))
        assertTrue("$dark", dark is IconHit.None && dark.here)
        // One button of the page with its own id: enough for a tap, not for a condition about how it looks.
        val one = page(0, listOf("首页"), listOf(3), button = true); val night = page(0, listOf("首页"), listOf(3), dark = true, button = true)
        val kept = keep("one", one, iconBox(0, 0))
        assertEquals("iv_icon", kept.viewId)
        assertTrue(find("one", night) is IconHit.At)
        assertTrue(find("one", night, byId = false) is IconHit.None)
        // The same id on every row says nothing.
        assertNull(IconDraft.of(start.frame, iconBox(0, 0), page(0, button = true).els, pkg, act)!!.viewId)
    }

    @Test fun `the list names the thing itself and adds nothing twice`() {
        val p = page(0, listOf("首页", "我的"), listOf(1, 2), button = true)
        keep("cart", p, iconBox(1, 0))
        val named = SavedIcon.named(p.frame, pkg, act, p.els)
        assertEquals(p.els.size, named.size)
        assertEquals(listOf("cart"), named.mapNotNull { it.icon })
        val e = named.first { it.icon != null }
        assertEquals(ElKind.NO_TEXT, e.kind); assertEquals("iv_icon", e.hint); assertTrue(e.line().contains("icon:cart"))
        // On a page that is one picture there is no element to name: the place is added.
        keep("cart", Page(p.frame, emptyList()), iconBox(1, 0))
        val game = SavedIcon.named(p.frame, pkg, act, emptyList())
        assertEquals(1, game.size); assertTrue(IconLook.samePlace(game[0].box, iconBox(1, 0)))
        // Another page of the app: not looked for.
        assertTrue(SavedIcon.named(p.frame, pkg, "$pkg/.Other", p.els).none { it.icon != null })
    }

    @Test fun `the same drawing on another page is not the one that was shown`() {
        // The arrow of a settings page's title bar; the browser's front page has the same arrow at its bottom.
        fun arrow(top: Int, els: List<El>): Page { val px = IntArray(W * H) { 0xfff4f4f8.toInt() }; draw(px, X, top, 3); return Page(Bitmap.createBitmap(px, W, H, Bitmap.Config.ARGB_8888), els) }
        fun some(n: Int) = (1..n).map { El(it, "第$it", Rect(0, 300 + it * 100, W, 380 + it * 100), true, clickable = true) }
        val settings = arrow(20, some(5)); val home = arrow(1480, some(5))
        keep("back", settings, Rect(X, 20, X + SIDE, 20 + SIDE))
        val m = VScreenMap.icon(pkg, "back")!!; val look = SavedIcon.lookOf(pkg, m, W, H)!!
        assertTrue(SavedIcon.find(m, look, settings.frame, settings.els, act, true, true) is IconHit.At)
        val other = SavedIcon.find(m, look, settings.frame, settings.els, "$pkg/.Home", true, true)
        assertEquals(IconHit.Why.ELSEWHERE, (other as IconHit.Unsure).why)
        // One activity for every page: a title bar's button does not turn up at the bottom.
        assertEquals(IconHit.Why.ELSEWHERE, (SavedIcon.find(m, look, home.frame, home.els, act, true, true) as IconHit.Unsure).why)
        assertTrue(SavedIcon.named(home.frame, pkg, act, home.els).none { it.icon != null })
    }

    @Test fun `only an id somebody named says which button it is`() {
        for (id in listOf("iv_cart", "search_button", "toolbar")) assertTrue(id, SavedIcon.telling(id))
        for (id in listOf("obfuscated", "0_resource_name_obfuscated", "kbb", "a1", "ImageView")) assertFalse(id, SavedIcon.telling(id))
    }

    @Test fun `a lesson waits for words the page did not have before`() {
        val before = TeachSnap(pkg, listOf(El(1, "默认首页设置", Rect(100, 200, 500, 260), true, clickable = true)), "$pkg/.Home")
        val after = TeachSnap(pkg, listOf(El(1, "设置", Rect(150, 60, 300, 130), true), El(2, "密码管理", Rect(100, 400, 500, 460), true, clickable = true)), "$pkg/.Settings")
        assertEquals("text:密码管理", Teach.changeCond(before, after)!!.first)
    }

    @Test fun `a plain patch is not an icon`() {
        val p = page(0)
        assertNull(IconDraft.of(p.frame, Rect(300, 20, 400, 120), p.els, pkg, act))
    }

    @Test fun `words that name a row`() {
        assertEquals("购物车", SavedIcon.keyOf("3 · 购物车"))
        assertEquals("蓝牙", SavedIcon.keyOf("蓝牙 · 已开启"))
        assertNull(SavedIcon.keyOf("12:30"))
        fun t(s: String, l: Int, y: Int, title: Boolean = false) = El(0, s, Rect(l, y, l + 200, y + 60), true, toolbarTitle = title)
        val box = Rect(600, 800, 680, 880)
        // Beside it on the line; a title bar's words are not kept (they change from page to page).
        assertEquals("报告", SavedIcon.rowOf(listOf(t("报告", 100, 810), t("别的", 100, 1000)), box, W, H)!!.key)
        assertNull(SavedIcon.rowOf(listOf(t("设置", 100, 20)), Rect(10, 20, 80, 90), W, H))
    }

    // ── kept with the steps that use it ──

    private fun some(name: String) = keep(name, page(0), iconBox(0, 0))

    @Test fun `steps are read for icons wherever they stand`() {
        assertEquals(setOf("a", "b", "c", "d"), iconsIn("tap icon:a until gone:icon:b; repeat 3 { if icon:c { tap 确定 } else { try { press icon:d } } }"))
        assertEquals(emptySet<String>(), iconsIn("type 看 icon: 的说明"))
        assertEquals("tap icon:新 until gone:icon:新; tap icon:old2", renameIcon("tap icon:old until gone:icon:old; tap icon:old2", "old", "新"))
    }

    @Test fun `an icon a lesson uses is not pushed out, and a new name reaches the steps`() {
        some("first"); some("spare")
        VScreenMap.saveSegment(pkg, "课", "tap icon:first until icon:first; tap 确定")
        repeat(VScreenMap.MAX_ICONS - 2) { some("x$it") }
        some("one-more")
        assertNotNull(VScreenMap.icon(pkg, "first")); assertNull(VScreenMap.icon(pkg, "spare"))
        assertEquals(listOf("课"), VScreenMap.iconUsers(pkg, "FIRST"))
        assertTrue(VScreenMap.renameIcon(pkg, "first", "购物车"))
        assertEquals("tap icon:购物车 until icon:购物车; tap 确定", VScreenMap.segment(pkg, "课")!!.steps)
        assertNotNull(VScreenMap.iconBitmap(pkg, "购物车"))
        assertFalse(VScreenMap.renameIcon(pkg, "购物车", "x1"))
        VScreenMap.clearCache()
        VScreenMap.icon(pkg, "购物车")!!.let { assertEquals("WLAN", it.row); assertTrue(it.inRow); assertEquals(SIDE, it.pw) }
    }

    @Test fun `not recognised three times on its page says so, once recognised it is well again`() {
        some("a")
        repeat(3) { VScreenMap.iconAsked(pkg, "a", false) }
        assertTrue(VScreenMap.icon(pkg, "a")!!.stale)
        VScreenMap.iconAsked(pkg, "a", true)
        assertFalse(VScreenMap.icon(pkg, "a")!!.stale)
    }

    @Test fun `an app with only icons kept is recalled`() {
        some("cart")
        val lines = KeptRecall.lines("s-icons", pkg, act, { false }, false, VScreenMap.load(pkg))
        assertTrue(lines.toString(), lines.single().contains("icon:cart"))
    }

    @Test fun `imported steps say which icons this phone lacks`() {
        VScreenMap.saveSegment(pkg, "课", "tap icon:cart; tap icon:here")
        val json = KeptPack.build(listOf(KeptPack.Pick(pkg)), "t").json
        VScreenMap.deleteSegment(pkg, "课"); some("here")
        val r = KeptPack.apply((KeptPack.read(json) as KeptPack.Read.Ok).pack, KeptPack.Policy.SKIP)
        assertEquals(1, r.icons)
        assertEquals(listOf("cart"), VScreenMap.missingIcons(pkg, VScreenMap.segment(pkg, "课")!!.steps))
        assertTrue(noteLines(pkg).any { it.contains("课") && it.contains("icon:cart") })
    }

    // ── a lesson leaves its icons behind ──

    private fun touch(p: Page, x: Int, y: Int, t: Long) = TeachEv.Touch(t, x, y).apply { before = TeachSnap(pkg, p.els, act); frame = p.frame; end = t + 80 }

    @Test fun `a button without words shown in a lesson becomes an icon the steps tap`() {
        val p = page(0, listOf("首页", "我的"), listOf(1, 2), button = true)
        val c = iconBox(1, 0)
        val a = touch(p, c.centerX(), c.centerY(), 1_000); val b = touch(p, c.centerX() + 3, c.centerY(), 2_000)
        Teach.pointedAt(a); Teach.pointedAt(b)
        val lines = Teach.translate(listOf(a, b), null, W to H)
        val name = lines[0].iconName!!
        assertTrue(lines[0].head, lines[0].head == "tap icon:$name"); assertEquals(name, lines[1].iconName)
        val shown = Teach.withIconNames(lines, mapOf(name to "我"))
        val steps = Teach.keepIcons(pkg, Teach.build(shown, setOf(0, 1), emptySet()).first, shown, null)
        assertEquals("tap icon:我; tap icon:我", steps)
        VScreenMap.icon(pkg, "我")!!.let { assertTrue(it.taught); assertEquals("我的", it.row) }
        // Shown again later: it is known.
        val again = touch(p, c.centerX(), c.centerY(), 3_000); Teach.pointedAt(again)
        assertEquals("我", again.iconName); assertNull(again.icon)
        // A name that is taken gets a number instead of replacing the kept one.
        assertEquals("tap icon:我-1; tap icon:我-1", Teach.keepIcons(pkg, "tap icon:我; tap icon:我", shown, null))
    }

    @Test fun `a switch and a worded row stay what they were`() {
        val p = page(0, listOf("首页", "我的"), listOf(1, 2))
        val sw = El(9, "", Rect(600, 230, 690, 290), true, clickable = true, checked = false, kind = ElKind.NO_TEXT, hint = "Switch")
        val e = touch(Page(p.frame, p.els + sw), 640, 260, 1_000); Teach.pointedAt(e)
        assertNull(e.icon); assertNull(e.iconName); assertNull("the picture is let go", e.frame)
        val row = touch(p, 300, 280, 1_000).also { Teach.pointedAt(it) }
        assertNull(row.icon)
        // The same picture beside a row's words stays a place beside those words, never the row itself.
        val step = Teach.translate(listOf(touch(Page(p.frame, p.els + sw), 640, 260, 1_000)), null, W to H).single()
        assertTrue(step.head, step.head.startsWith("tap ") && step.words == null && step.iconName == null)
    }
}
