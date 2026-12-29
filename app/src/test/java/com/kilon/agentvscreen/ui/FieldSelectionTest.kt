package com.kilon.agentvscreen.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.kilon.agentvscreen.cmd.CondKind
import com.kilon.agentvscreen.cmd.El
import com.kilon.agentvscreen.cmd.FieldCapture
import com.kilon.agentvscreen.cmd.FieldLayout
import com.kilon.agentvscreen.cmd.FieldPage
import com.kilon.agentvscreen.cmd.PagePlacement
import com.kilon.agentvscreen.cmd.StepTarget
import com.kilon.agentvscreen.cmd.Steps
import com.kilon.agentvscreen.cmd.Teach
import com.kilon.agentvscreen.cmd.TeachSnap
import com.kilon.agentvscreen.core.VScreenGame
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class FieldSelectionTest {
    private val cells = listOf(El(0, "72%", Rect(80, 60, 120, 80), true),
        El(0, "Battery", Rect(10, 60, 70, 80), true), El(0, "Settings", Rect(10, 0, 80, 20), true))
    private val frame = FieldCapture(Bitmap.createBitmap(140, 100, Bitmap.Config.ARGB_8888),
        FieldPage("app/.Main", cells, 1, 1, 140, 100), 1)

    private fun sending(): FieldMarkState = FieldMarkState().apply {
        reset(42)
        accept(checkNotNull(pending), frame, null) { fail("initial load cannot send") }
        onBounds(cells.first().box)
        assertNotNull(match)
        requestRead(sendAfter = true)
    }

    @Test fun undoResetFindingOrAnotherAskInvalidatesInFlightSendAndLateFailure() {
        val changes = listOf<(FieldMarkState) -> Unit>({ it.undoPick() }, { it.clearPicks() },
            { it.find(true); it.find(false) }, { it.reset(43) }, { it.reset(42) })
        for (change in changes) {
            val state = sending()
            val old = checkNotNull(state.pending)
            change(state)
            val picks = state.picked
            val pending = state.pending
            assertTrue(state.selectionRevision > old.revision)
            state.accept(old, frame, old.earlier) { fail("obsolete send") }
            state.fail(old, IllegalStateException())
            assertNull(state.match)
            assertNull(state.problem)
            assertEquals(picks, state.picked)
            assertSame(pending, state.pending)
        }
    }

    @Test fun latestReadOnlyConfirmsOnceAndChangedValueNeedsAnotherTap() {
        val state = sending()
        val first = checkNotNull(state.pending)
        val changed = checkNotNull(first.earlier).copy(value = cells.first().copy(text = "73%"))
        state.accept(first, frame, changed) { fail("changed value") }
        assertEquals(changed, state.match)
        state.requestRead(sendAfter = true)
        val second = checkNotNull(state.pending)
        var calls = 0
        repeat(2) { state.accept(second, frame, changed) { calls++ } }
        assertEquals(1, calls)
    }

    @Test fun noteHeadlineSplitsTitleAndPreviewCleanly() {
        assertEquals(
            "浇水补记④" to "西侧沿广场外路往南，过圆叶顶和方草顶屋",
            noteHeadline("浇水补记④：西侧沿广场外路往南，过圆叶顶和方草顶屋"),
        )
        assertEquals(
            "Quick guide" to "Line 2 body",
            noteHeadline("Quick guide\nLine 2 body"),
        )
        assertEquals(
            "纯长段落没有标题冒号时保持整段预览，不会在奇怪位置截断。" to null,
            noteHeadline("纯长段落没有标题冒号时保持整段预览，不会在奇怪位置截断。"),
        )
    }

    @Test fun smartOneTapPickerHandlesSettingsCalculatorBottomTitleAndGameHud() {
        // 1) Classic Settings list + instant retargeting.
        val title = El(0, "设置", Rect(80, 100, 260, 160), true)
        val wlan = El(0, "WLAN", Rect(80, 300, 240, 350), true)
        val wlanVal = El(0, "已关闭", Rect(600, 300, 740, 350), true)
        val bt = El(0, "蓝牙", Rect(80, 460, 200, 510), true)
        val btVal = El(0, "已开启", Rect(600, 460, 740, 510), true)
        val cap = FieldCapture(
            Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888),
            FieldPage("settings/.Main", listOf(title, wlan, wlanVal, bt, btVal), 1, 1, 800, 800),
            1,
        )
        val s = FieldMarkState().apply {
            reset(1)
            accept(checkNotNull(pending), cap, null) { fail("initial load cannot send") }
        }
        s.onBounds(wlanVal.box)
        assertNotNull(s.match)
        assertEquals("已关闭", s.match!!.value.text)
        assertEquals("WLAN", s.match!!.label.text)
        assertEquals(PagePlacement.ABOVE, s.match!!.rule.pagePlacement)

        s.onBounds(bt.box)
        assertNotNull(s.match)
        assertEquals("已开启", s.match!!.value.text)
        assertEquals("蓝牙", s.match!!.label.text)

        // 2) Calculator: standalone top display "30" with NO top title and NO text label, keypad "AC" at bottom!
        val calcVal = El(0, "30", Rect(560, 120, 740, 220), true)
        val acBtn = El(0, "AC", Rect(60, 540, 180, 620), true, clickable = true)
        val calcPage = FieldPage("calc/.Main", listOf(calcVal, acBtn), 1, 1, 800, 800)
        val calcState = FieldMarkState().apply {
            reset(2)
            accept(checkNotNull(pending), FieldCapture(Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888), calcPage, 1), null) {}
        }
        calcState.onBounds(calcVal.box)
        assertNotNull("calculator display must succeed in 1 tap", calcState.match)
        assertEquals("30", calcState.match!!.value.text)
        assertEquals(FieldLayout.REGION, calcState.match!!.rule.layout)
        assertEquals(PagePlacement.BELOW, calcState.match!!.rule.pagePlacement)
        // Re-reads live updated calculator result "42" in the same display slot!
        val calcUpdated = FieldPage("calc/.Main", listOf(calcVal.copy(text = "42"), acBtn), 2, 2, 800, 800)
        assertEquals("42", calcUpdated.resolve(calcState.match!!.rule).value.text)

        // 3) Game HUD: pure OCR number "1280" next to an icon, ZERO text labels & ZERO text headers!
        val gold = El(0, "1280", Rect(640, 40, 760, 90), false)
        val hudPage = FieldPage("game/.Play", listOf(gold), 1, 1, 800, 800)
        val hudState = FieldMarkState().apply {
            reset(3)
            accept(checkNotNull(pending), FieldCapture(Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888), hudPage, 1), null) {}
        }
        hudState.onBounds(gold.box)
        assertNotNull("game HUD standalone number must succeed in 1 tap", hudState.match)
        assertEquals("1280", hudState.match!!.value.text)
        assertEquals(FieldLayout.REGION, hudState.match!!.rule.layout)
        assertEquals(PagePlacement.NONE, hudState.match!!.rule.pagePlacement)
        val hudNext = FieldPage("game/.Play", listOf(gold.copy(text = "1500")), 2, 2, 800, 800)
        assertEquals("1500", hudNext.resolve(hudState.match!!.rule).value.text)
    }

    @Test fun manualPickerAllowsBottomLandmarkAndRejectsBadStep2Cleanly() {
        val wlan = El(0, "WLAN", Rect(80, 140, 240, 190), true)
        val wlanVal = El(0, "已关闭", Rect(600, 140, 740, 190), true)
        val bottomTab = El(0, "我的", Rect(340, 720, 460, 770), true)
        val cap = FieldCapture(
            Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888),
            FieldPage("app/.BottomTab", listOf(wlan, wlanVal, bottomTab), 1, 1, 800, 800),
            1,
        )
        fun freshManual() = FieldMarkState().apply {
            reset(1)
            accept(checkNotNull(pending), cap, null) {}
            enterManualMode()
        }

        // Reversed horizontal pair rejected immediately at step 2.
        val s1 = freshManual()
        s1.onBounds(wlan.box)
        s1.onBounds(wlanVal.box)
        assertEquals(1, s1.picked.size)
        assertNotNull(s1.problem)

        // Step 3 with BOTTOM landmark ("我的") succeeds cleanly with PagePlacement.BELOW!
        val s2 = freshManual()
        s2.onBounds(wlanVal.box)
        s2.onBounds(wlan.box)
        s2.onBounds(bottomTab.box)
        assertNotNull(s2.match)
        assertEquals("已关闭", s2.match!!.value.text)
        assertEquals(PagePlacement.BELOW, s2.match!!.rule.pagePlacement)
    }

    @Test fun iconStepParsingTemplateMatchingAndCalculatorCleanStartGuard() {
        // 1) Step parser handles icon:<name> target and conditions cleanly.
        val tapStep = Steps.parse("tap icon:浇水 until gone:icon:浇水")
        assertEquals(StepTarget.Icon("浇水"), tapStep.target)
        assertEquals(CondKind.ICON_GONE, tapStep.until?.single()?.kind)
        assertEquals("浇水", tapStep.until?.single()?.text)

        val ifStep = Steps.parse("if icon:背包 { tap icon:背包 }")
        assertEquals(CondKind.ICON, ifStep.until?.single()?.kind)
        assertEquals("背包", ifStep.until?.single()?.text)

        // 2) A coloured icon is found where it moved to, and a disabled greyed-out copy is not taken for it.
        val tpl = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        Canvas(tpl).apply {
            drawColor(Color.rgb(30, 120, 230))
            drawCircle(24f, 24f, 14f, Paint().apply { color = Color.rgb(255, 220, 40) })
        }
        val scene = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        Canvas(scene).apply {
            drawColor(Color.rgb(240, 240, 240))
            drawBitmap(tpl, 180f, 160f, null)
        }
        val look = com.kilon.agentvscreen.core.IconLook.of(tpl)!!
        val hit = look.search(scene).first()
        assertTrue("shifted icon must match: ${hit.score}", hit.score >= com.kilon.agentvscreen.core.IconLook.SAME)
        assertEquals(Rect(180, 160, 228, 208), hit.box)

        val greyScene = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        Canvas(greyScene).apply {
            drawColor(Color.rgb(240, 240, 240))
            val g = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            Canvas(g).apply {
                drawColor(Color.rgb(120, 120, 120))
                drawCircle(24f, 24f, 14f, Paint().apply { color = Color.rgb(170, 170, 170) })
            }
            drawBitmap(g, 180f, 160f, null)
        }
        assertTrue("disabled grey icon must not falsely match active coloured icon",
            look.search(greyScene).none { it.score >= com.kilon.agentvscreen.core.IconLook.SAME })

        // 3) Calculator clean-display start guard catches leftover "30" or "12+18" even when Honor Calculator's
        // cleared display is absent from a11y and its dirty display TextView is clickable=true (tap-to-copy)!
        val keypad = listOf(
            El(1, "AC", Rect(60, 500, 200, 600), true, clickable = true),
            El(2, "+", Rect(700, 500, 840, 600), true, clickable = true),
            El(3, "=", Rect(700, 900, 840, 1000), true, clickable = true),
            El(4, "1", Rect(60, 650, 200, 750), true, clickable = true),
            El(5, "2", Rect(240, 650, 380, 750), true, clickable = true),
            El(6, "3", Rect(420, 650, 560, 750), true, clickable = true),
            El(7, "4", Rect(60, 780, 200, 880), true, clickable = true),
            El(8, "5", Rect(240, 780, 380, 880), true, clickable = true),
            El(9, "8", Rect(240, 900, 380, 1000), true, clickable = true),
        )
        val cleanSnap = TeachSnap("com.honor.calculator", keypad, "com.honor.calculator/.Calculator")
        val start = checkNotNull(Teach.startJson(cleanSnap))
        assertTrue("empty-display calculator start must still record clean_display", start.optBoolean("clean_display"))
        assertNull(Teach.atStart(start, "com.honor.calculator", "com.honor.calculator/.Calculator", { it == "AC" }, emptyList()))

        val dirtyEls = keypad + El(10, "30", Rect(620, 220, 900, 340), true, clickable = true)
        val liveDirty = Teach.dynamicDisplayState(dirtyEls).second
        assertEquals(listOf("30"), liveDirty)
        val blocked = Teach.atStart(start, "com.honor.calculator", "com.honor.calculator/.Calculator", { it == "AC" }, liveDirty)
        assertNotNull("dirty clickable calculator display must block blind use replay", blocked)
        assertTrue(blocked!!.contains("30"))
    }
}
