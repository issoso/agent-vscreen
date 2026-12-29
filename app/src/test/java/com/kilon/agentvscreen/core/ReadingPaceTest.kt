package com.kilon.agentvscreen.core

import com.kilon.agentvscreen.core.ReadingPace.Mode
import com.kilon.agentvscreen.core.ReadingPace.Need
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ReadingPaceTest {
    private val app = "a.b"
    @Before fun fresh() { ReadingPace.forgetForTests() }

    /** The picture changes in every look from [from] for [ms], then rests. Returns when the rest was seen. */
    private fun ReadingPace.move(from: Long, ms: Long, on: String = app): Long {
        var t = from
        while (t <= from + ms) { see(t, true, on); t += 100 }
        see(t + 200, false, on)
        return t + 200
    }

    @Test fun aPageOnItsWayInIsReadWhenItRests() {
        val p = ReadingPace()
        p.see(1_000, true, app)
        assertTrue(p.hold(1_100, Mode.AUTO, Need.PLAIN, app))
        p.see(1_300, true, app)
        assertTrue(p.hold(1_400, Mode.AUTO, Need.PLAIN, app))
        p.see(1_500, false, app)
        assertFalse("at rest", p.hold(1_500, Mode.AUTO, Need.PLAIN, app))
    }

    @Test fun aPageThatNeverRestsIsReadAllTheSame() {
        for ((mode, longest) in listOf(Mode.AUTO to 600L, Mode.SPARING to ReadingPace.LONGEST_MS)) {
            val p = ReadingPace()
            var t = 1_000L
            while (t < 1_000L + longest) { p.see(t, true, app); assertTrue("$mode $t", p.hold(t, mode, Need.PLAIN, app)); t += 100 }
            p.see(t, true, app)
            assertFalse("$mode", p.hold(t, mode, Need.PLAIN, app))
        }
    }

    @Test fun oftenAndWatchingNeverWait() {
        val p = ReadingPace()
        p.see(1_000, true, app)
        assertFalse(p.hold(1_000, Mode.OFTEN, Need.PLAIN, app))
        assertFalse(p.hold(1_000, Mode.OFTEN, Need.RAPID, app))
        assertFalse(p.hold(1_000, Mode.AUTO, Need.WATCHING, app))
        assertFalse(p.hold(1_000, Mode.SPARING, Need.WATCHING, app))
        assertTrue(p.hold(1_000, Mode.AUTO, Need.RAPID, app))
    }

    @Test fun theWaitFollowsHowLongTheAppUsuallyTakes() {
        val p = ReadingPace()
        p.move(1_000, 1_200)
        assertEquals(1_200L, ReadingPace.usualMs(app, false))
        assertNull(ReadingPace.usualMs("c.d", false))
        p.see(10_000, true, app); p.see(11_100, true, app)
        // Not looked at for 1.1 s: a new stretch begins.
        assertEquals(1L, p.restlessMs(11_100))
        var t = 20_000L
        while (t < 21_400) { p.see(t, true, app); assertTrue("$t", p.hold(t, Mode.AUTO, Need.PLAIN, app)); t += 100 }
        t = 30_000L
        while (t <= 30_700) { p.see(t, true, "c.d"); t += 100 }
        assertFalse("an app not known yet", p.hold(30_700, Mode.AUTO, Need.PLAIN, "c.d"))
    }

    @Test fun openingIsLearntApartAndUnderTheAppOpened() {
        val p = ReadingPace()
        p.open(1_000, app)
        // The perception thread still takes the app before for the front one.
        p.move(1_100, 1_800, on = "launcher")
        assertEquals(1_800L, ReadingPace.usualMs(app, true))
        assertNull(ReadingPace.usualMs(app, false))
        assertNull(ReadingPace.usualMs("launcher", false))
        p.move(10_000, 400)
        assertEquals(400L, ReadingPace.usualMs(app, false))
        assertEquals(1_800L, ReadingPace.usualMs(app, true))
    }

    @Test fun aLateLookIsNotARest() {
        val p = ReadingPace()
        for (t in 1_000L..4_000L step 500L) p.see(t, true, app)
        assertEquals(3_000L, p.restlessMs(4_000))
        p.see(4_100, false, app)
        assertTrue("too short for a rest", p.restlessMs(4_100) > 0)
        p.see(4_200, false, app)
        assertEquals(0L, p.restlessMs(4_200))
    }

    @Test fun aPageAllInMotionIsReadLessAndLessUnlessWatched() {
        assertTrue(ReadingPace.steady(Mode.AUTO, Need.PLAIN, allMoving = false))
        assertFalse(ReadingPace.steady(Mode.AUTO, Need.PLAIN, allMoving = true))
        assertTrue(ReadingPace.steady(Mode.OFTEN, Need.PLAIN, allMoving = true))
        assertFalse(ReadingPace.steady(Mode.SPARING, Need.PLAIN, allMoving = false))
        for (m in Mode.entries) assertTrue("$m", ReadingPace.steady(m, Need.WATCHING, allMoving = true))
    }

    @Test fun aPagePlayingByItselfTeachesNothing() {
        val p = ReadingPace()
        p.move(1_000, 8_000)
        assertNull(ReadingPace.usualMs(app, false))
    }

    @Test fun anUnknownSettingIsAutomatic() {
        assertEquals(Mode.AUTO, Mode.of(null)); assertEquals(Mode.AUTO, Mode.of("x")); assertEquals(Mode.SPARING, Mode.of("sparing"))
    }
}
