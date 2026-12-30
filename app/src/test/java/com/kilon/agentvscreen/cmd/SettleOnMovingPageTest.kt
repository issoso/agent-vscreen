package com.kilon.agentvscreen.cmd

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import com.kilon.agentvscreen.core.MotionTrack
import com.kilon.agentvscreen.core.VScreenActivity
import com.kilon.agentvscreen.core.VScreenDisplay
import com.kilon.agentvscreen.core.VScreenPerception
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.core.withTestDisplay
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.Random

/**
 * #161: on a page that is animated all over, a settle wait begun right after the page had opened ran out every time, and
 * the steps after it were not done. What moves by itself was asked for once, before the action, when nobody could know.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SettleOnMovingPageTest {
    private val source = VScreenShell.taskSource
    @Before fun setUp() { VScreenShell.taskSource = { emptyList() } }
    @After fun tearDown() { VScreenShell.taskSource = source }

    /** A screen whose frames are drawn here, with the perception's track of them and no reader. */
    private class Page(val d: VScreenDisplay, opened: String? = null) {
        private val record = VScreenDisplay::class.java.getDeclaredField("latestRecord").apply { isAccessible = true }
        private val versions = VScreenDisplay::class.java.getDeclaredField("_frameVersion").apply { isAccessible = true }.get(d) as kotlinx.coroutines.flow.MutableStateFlow<Long>
        private val rows: Int
        val motion: MotionTrack
        private var last = Bitmap.createBitmap(d.width, d.height, Bitmap.Config.ARGB_8888).apply { eraseColor(0xffffffff.toInt()) }
        private val rnd = Random(4)

        init {
            val w = VScreenPerception::class.java.declaredClasses.first { it.simpleName == "Watcher" }.declaredConstructors.first().apply { isAccessible = true }.newInstance(d)
            rows = VScreenActivity.rowsFor(d.width, d.height)
            @Suppress("UNCHECKED_CAST")
            (VScreenPerception::class.java.getDeclaredField("watchers").apply { isAccessible = true }.get(VScreenPerception) as HashMap<Int, Any>)[d.displayId] = w
            // A launch onto a new screen is noted before the first frame, and so before there is a track.
            if (opened != null) VScreenPerception.noteLaunch(d.displayId, opened)
            motion = w.javaClass.getDeclaredMethod("track", Int::class.java).apply { isAccessible = true }.invoke(w, rows) as MotionTrack
        }

        /** 100 ms later; the squares in the first [share] of the page's height have other colours. */
        fun next(share: Double) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            val b = last.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(b); val p = Paint()
            for (y in 0 until (d.height * share).toInt() step 20) for (x in 0 until d.width step 20) if (rnd.nextInt(8) != 0) {
                p.color = 0xff000000.toInt() or rnd.nextInt(0xffffff); c.drawRect(x.toFloat(), y.toFloat(), x + 20f, y + 20f, p)
            }
            last = b
            val kind = record.type.declaredConstructors.first { it.parameterCount == 4 }.apply { isAccessible = true }
            record.set(d, kind.newInstance(b, versions.value + 1, SystemClock.elapsedRealtime(), 0)); versions.value++
            // The cells as the perception would find them: small pictures are drawn only in part by the test's graphics.
            motion.feed(SystemClock.elapsedRealtime(), BooleanArray(VScreenActivity.COLS * rows) { it / VScreenActivity.COLS < rows * share && rnd.nextInt(8) != 0 })
        }
    }
    private fun page(opened: String? = null, block: (Page, VScreenOffloadHandler) -> Unit) = withTestDisplay("s") { d ->
        ShadowSystemClock.advanceBy(Duration.ofSeconds(100))
        try { block(Page(d, opened), VScreenOffloadHandler(RuntimeEnvironment.getApplication())) } finally { VScreenPerception.stop(d.displayId) }
    }
    private val stable = listOf(Cond("stable", CondKind.STABLE))
    /** How long it took, and what was said; null = it ran out. */
    private fun waited(p: Page, probe: Probe, share: Double, maxMs: Int = 5_000): Pair<Int, String>? {
        for (ms in 100..maxMs step 100) { p.next(share); probe.poll()?.let { return ms to it } }
        return null
    }

    @Test fun aPageThatHadJustOpenedDoesNotHoldTheTapForEver() = page { p, h ->
        // The page opens by a tap of ours; 0.5 s later its popup is closed by the next one.
        p.motion.action(SystemClock.elapsedRealtime())
        repeat(5) { p.next(1.0) }
        val probe = Probe(h, p.d, stable, afterAction = true)
        p.motion.action(SystemClock.elapsedRealtime()); probe.acted(StepKind.TAP)
        val got = waited(p, probe, 1.0)
        assertNotNull("it never came", got)
        assertTrue("$got", got!!.first <= 3_500 && "自己" in got.second)
        assertTrue(probe.moving!!.mostly)
        probe.close()
    }

    @Test fun aPartThatPlaysIsLeftOutOnceItIsKnown() = page { p, h ->
        val probe = Probe(h, p.d, stable, afterAction = true)
        p.motion.action(SystemClock.elapsedRealtime()); probe.acted(StepKind.TAP)
        val got = waited(p, probe, 0.35)
        assertTrue("$got", got != null && got.first <= 4_000)
        probe.close()
    }

    @Test fun aPageThatIsStillArrivingIsWaitedFor() = page { p, h ->
        repeat(5) { p.next(0.0) }
        val probe = Probe(h, p.d, stable, afterAction = true)
        p.motion.action(SystemClock.elapsedRealtime()); probe.acted(StepKind.TAP)
        assertNull("1.5 s of a page change are no animation", waited(p, probe, 1.0, 1_500))
        val got = waited(p, probe, 0.0)
        assertTrue("then it rests: $got", got != null && got.first <= 700 && "自己" !in got.second)
        probe.close()
    }

    @Test fun aLaunchOntoAnAnimatedHomePageDoesNotTakeItsWholeTime() = page { p, h ->
        VScreenPerception.noteLaunch(p.d.displayId, "example.game")
        val probe = Probe(h, p.d, stable)
        val got = waited(p, probe, 1.0, 10_000)
        assertTrue("$got", got != null && got.first <= 3_500)
        probe.close()
    }

    @Test fun theOpeningOfAnAppOnANewScreenIsNoAnimation() = page("example.shop") { p, h ->
        val probe = Probe(h, p.d, stable)
        assertNull("the app is still opening", waited(p, probe, 1.0, 1_400))
        val got = waited(p, probe, 0.0)
        assertTrue("then it rests: $got", got != null && got.first <= 700 && "自己" !in got.second)
        probe.close()
    }

    @Test fun whatMovedOnAnotherPageIsNotLookedAt() {
        val t = MotionTrack(10, 10)
        for (k in 0 until 14) t.feed(k * 100L, BooleanArray(100) { true })
        assertNotNull(t.moving(1_300L, MotionTrack.LOOK_SPAN_MS))
        for (k in 14 until 30) t.feed(k * 100L, BooleanArray(100))
        assertNull(t.moving(2_900L, MotionTrack.LOOK_SPAN_MS, sinceMs = 1_400L))
    }
}
