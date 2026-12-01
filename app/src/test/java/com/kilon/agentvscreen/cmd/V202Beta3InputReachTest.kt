package com.kilon.agentvscreen.cmd

import android.app.Application
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.core.InputReach
import com.kilon.agentvscreen.core.InputRoute
import com.kilon.agentvscreen.core.VScreenAwake
import com.kilon.agentvscreen.core.VScreenStore
import com.kilon.agentvscreen.host.ShizukuManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 2.0.2-beta3 (#48, POCO F5 / HyperOS 3.0): with the phone screen off every injected touch was dropped, while the
 * display's power group said interactive and `dumpsys input` had no readable line, so input reach read "ok" and Wake
 * when needed never woke. Reach now rests on evidence: only InputDispatcher's list can say reachable up front, what our
 * own input showed fills the gap, and an awake power group alone is "unknown".
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class V202Beta3InputReachTest {

    private val noLine = { ShizukuManager.ProcessResult(0, "INPUT MANAGER (dumpsys input)\n", "") }

    private fun screenOffNoDumpLine() {
        InputReach.resetForTest()
        VScreenAwake.setScreenOffForTest(true)
        InputReach.dumpsysRunner = noLine
        InputReach.interactiveProbe = { true }
    }

    @Test
    fun awakePowerGroupAloneIsUnknownAndTouchesStillGoFirst() {
        try {
            screenOffNoDumpLine()
            val r = InputReach.probeResult(40, force = true)
            assertEquals(InputReach.Reach.UNKNOWN, r.reach)
            assertEquals("isInteractive", r.via)
            // Unknown still tries the touch first: most phones pass it on with the screen off.
            for (kind in InputRoute.Kind.entries) {
                assertEquals(InputRoute.Route.TOUCH, InputRoute.choose(InputReach.Reach.UNKNOWN, kind, hasNode = true, wakeEnabled = true))
            }
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun droppedInjectionMarksBlockedUntilTheScreenComesOn() {
        try {
            screenOffNoDumpLine()
            InputReach.noteInjection(40, dropped = false)
            assertEquals("a delivered report alone proves nothing", InputReach.Reach.UNKNOWN, InputReach.probe(40))
            InputReach.noteInjection(40, dropped = true)
            val r = InputReach.probeResult(40)
            assertEquals(InputReach.Reach.BLOCKED, r.reach)
            assertEquals("injection", r.via)
            assertTrue(InputReach.lastBlocked())
            // Other displays are not affected.
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(41, force = true))
            // Screen on, then off again: start over.
            VScreenAwake.setScreenOffForTest(false)
            assertEquals(InputReach.Reach.OK, InputReach.probe(40))
            VScreenAwake.setScreenOffForTest(true)
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40, force = true))
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun aVisibleReactionVouchesForAMinuteAndTheSystemListStillWins() {
        try {
            screenOffNoDumpLine()
            var now = 1_000_000L
            InputReach.clock = { now }
            InputReach.noteObserved(40, reached = true, via = "screen")
            assertEquals(InputReach.Reach.OK, InputReach.probe(40, force = true))
            now += InputReach.OBSERVED_OK_MS + 1
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40, force = true))

            // A sleeping power group beats an old "reached".
            InputReach.noteObserved(40, reached = true, via = "screen")
            InputReach.interactiveProbe = { false }
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40, force = true))

            // "Nothing changed" is tested again after a while (a tap on a dead spot changes nothing too).
            InputReach.interactiveProbe = { true }
            InputReach.noteObserved(40, reached = false, via = "screen")
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40, force = true))
            now += InputReach.OBSERVED_OK_MS + 1
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40, force = true))
            // A drop the system reported does not expire.
            InputReach.noteInjection(40, dropped = true)
            now += 10 * InputReach.OBSERVED_OK_MS
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40, force = true))

            // InputDispatcher's own list beats what we observed.
            InputReach.interactiveProbe = { true }
            InputReach.noteObserved(40, reached = false, via = "screen")
            InputReach.dumpsysRunner = { ShizukuManager.ProcessResult(0, "  Display not interactive: {0}\n", "") }
            assertEquals(InputReach.Reach.OK, InputReach.probe(40, force = true))
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun observationsWithTheScreenOnAreIgnored() {
        try {
            InputReach.resetForTest()
            VScreenAwake.setScreenOffForTest(false)
            InputReach.dumpsysRunner = noLine
            InputReach.noteObserved(40, reached = false, via = "screen")
            VScreenAwake.setScreenOffForTest(true)
            InputReach.dumpsysRunner = noLine
            InputReach.interactiveProbe = { true }
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40, force = true))
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun wakeIsReadyOnceTheMainScreenIsLitAndNothingSaysBlocked() {
        val ctx = RuntimeEnvironment.getApplication()
        val pm = ctx.getSystemService(android.os.PowerManager::class.java)!!
        try {
            assertEquals(5_000L, VScreenAwake.WAKE_TIMEOUT_MS)
            VScreenAwake.resetWakeForTest(ctx)
            screenOffNoDumpLine()
            VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.WAKE_WHEN_NEEDED)
            // The first touch was dropped: the display probes blocked.
            InputReach.noteInjection(40, dropped = true)
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40))
            var now = 500_000L
            VScreenAwake.monoClockMs = { now }
            VScreenAwake.sleepFn = { step -> now += step }
            VScreenAwake.wakeLockFactory = { _, flags, tag -> pm.newWakeLock(flags, tag) }
            // HyperOS: the main screen lights at once, the display's power group catches up after 3 s.
            var lit = false
            VScreenAwake.isInteractiveFn = { lit = true; true }
            val t0 = now
            InputReach.interactiveProbe = { now - t0 >= 3_000L }
            val err = VScreenAwake.wakePhoneForInputDisplay(40)
            assertNull("must wait past 2 s for the display, then go: $err", err)
            assertTrue(lit)
            assertTrue("waited for the power group", now - t0 >= 3_000L)
        } finally {
            VScreenAwake.resetWakeForTest()
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
            VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.ALLOW_SLEEP)
        }
    }

    @Test
    fun lastWakeIsWordedInTheReadersLanguage() {
        val w = VScreenAwake.LastWake("12:35:10", woken = true, was = "OFF", phoneOff = true)
        assertEquals("12:35:10 woken (was OFF, phone screen off)", I18n.with("en") { w.describe() })
        assertEquals("12:35:10 已唤醒（原状态 OFF，主屏熄屏中）", I18n.with("zh") { w.describe() })
        val f = VScreenAwake.LastWake("08:00:00", woken = false, was = "DOZE", phoneOff = false)
        assertEquals("08:00:00 wake failed (was DOZE)", I18n.with("en") { f.describe() })
    }

    @Test
    fun cachedScreenObservationExpiresWithoutForce() {
        try {
            screenOffNoDumpLine()
            var now = 2_000_000L
            InputReach.clock = { now }
            InputReach.noteObserved(40, reached = true, via = "screen")
            // Populate cache using default force=false (the production path in VScreenAct).
            assertEquals(InputReach.Reach.OK, InputReach.probe(40))
            assertEquals(InputReach.Reach.OK, InputReach.probe(40))
            // Past OBSERVED_OK_MS, cached screen observation must expire even without force=true.
            now += InputReach.OBSERVED_OK_MS + 1
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40))

            // System-reported injection drop still does not expire on cached probe().
            InputReach.noteInjection(40, dropped = true)
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40))
            now += 10 * InputReach.OBSERVED_OK_MS
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40))
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun forgetScreenObservedClearsAppScreenEvidenceButKeepsInjectionDrop() {
        try {
            screenOffNoDumpLine()
            // App 1 (e.g. Settings) visibly reacted to direct touch.
            InputReach.noteObserved(40, reached = true, via = "screen")
            assertEquals(InputReach.Reach.OK, InputReach.probe(40))

            // Launching App 2 (e.g. Chrome/LINE) on the same display clears screen-observed OK so it re-tests touch.
            InputReach.forgetScreenObserved(40)
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40))

            // Hard system-reported injection drop survives app launches until the phone screen turns on.
            InputReach.noteInjection(40, dropped = true)
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40))
            InputReach.forgetScreenObserved(40)
            assertEquals(InputReach.Reach.BLOCKED, InputReach.probe(40))
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun wasDroppedSinceTracksExplicitInjectionDropEvenWhenScreenIsOn() {
        try {
            InputReach.resetForTest()
            VScreenAwake.setScreenOffForTest(false)
            InputReach.dumpsysRunner = noLine
            InputReach.interactiveProbe = { true }
            var now = 3_000_000L
            InputReach.clock = { now }

            assertFalse(InputReach.wasDroppedSince(40, now))
            InputReach.noteInjection(40, dropped = false)
            assertFalse(InputReach.wasDroppedSince(40, now))

            InputReach.noteInjection(40, dropped = true)
            assertTrue(InputReach.wasDroppedSince(40, now))
            assertFalse(InputReach.wasDroppedSince(41, now))
            assertFalse(InputReach.wasDroppedSince(40, now + 1))

            // Screen-on probe contract stays unchanged; screen-off still starts clean when no screen-off drop occurred.
            assertEquals(InputReach.Reach.OK, InputReach.probe(40))
            VScreenAwake.setScreenOffForTest(true)
            assertEquals(InputReach.Reach.UNKNOWN, InputReach.probe(40, force = true))
        } finally {
            VScreenAwake.setScreenOffForTest(false)
            InputReach.resetForTest()
        }
    }

    @Test
    fun noReactionRecoveryCoversScreenOffOverrideAndScreenOnA11yFallback() {
        val screenOk = InputReach.ProbeResult(InputReach.Reach.OK, "screen")
        val dumpsysOk = InputReach.ProbeResult(InputReach.Reach.OK, "dumpsys")
        val naOk = InputReach.ProbeResult(InputReach.Reach.OK, "n/a")

        // Screen off + screen-observed OK from an earlier app + zero reaction -> downgrade and retry on blocked route.
        for (k in TOUCH_TEST_KINDS) {
            assertEquals(
                NoReactionRecovery.SCREEN_OFF_RETRY,
                chooseNoReactionRecovery(
                    screenOff = true,
                    reachBefore = screenOk,
                    stepKind = k,
                    usedVia = null,
                    timeoutCode = "STEP_MISSED",
                    noReaction = true,
                    alreadyTestedTouch = false,
                ),
            )
        }
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(true, screenOk, StepKind.KEY, null, "STEP_MISSED", noReaction = true, alreadyTestedTouch = false),
        )
        // Never override InputDispatcher dumpsys OK or loop after touchTest already ran.
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(true, dumpsysOk, StepKind.TAP, null, "STEP_MISSED", noReaction = true, alreadyTestedTouch = false),
        )
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(true, screenOk, StepKind.TAP, null, "STEP_MISSED", noReaction = true, alreadyTestedTouch = true),
        )

        // Screen on + zero reaction (e.g. lock screen / HyperOS virtual display touch ignored) -> a11y fallback for element actions.
        for (k in A11Y_FALLBACK_KINDS) {
            assertEquals(
                NoReactionRecovery.A11Y_FALLBACK,
                chooseNoReactionRecovery(false, naOk, k, null, "STEP_MISSED", noReaction = true, alreadyTestedTouch = false),
            )
        }
        for (k in listOf(StepKind.SWIPE, StepKind.DRAG, StepKind.TYPE, StepKind.KEY)) {
            assertEquals(
                NoReactionRecovery.NONE,
                chooseNoReactionRecovery(false, naOk, k, null, "STEP_MISSED", noReaction = true, alreadyTestedTouch = false),
            )
        }

        // Safety guards: never retry when app actually reacted, when a11y/wake was already used, or on NOT_READ.
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(false, naOk, StepKind.TAP, null, "STEP_MISSED", noReaction = false, alreadyTestedTouch = false),
        )
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(false, naOk, StepKind.TAP, "a11y", "STEP_MISSED", noReaction = true, alreadyTestedTouch = false),
        )
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(true, screenOk, StepKind.TAP, "wake", "STEP_MISSED", noReaction = true, alreadyTestedTouch = false),
        )
        assertEquals(
            NoReactionRecovery.NONE,
            chooseNoReactionRecovery(false, naOk, StepKind.TAP, null, "NOT_READ", noReaction = true, alreadyTestedTouch = false),
        )
    }
}
