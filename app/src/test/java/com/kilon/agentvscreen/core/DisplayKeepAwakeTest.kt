package com.kilon.agentvscreen.core

import android.content.Context
import android.os.PowerManager
import android.view.Display
import com.kilon.agentvscreen.I18n
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DisplayKeepAwakeTest {
    private val displayId = 23
    private val ownGroupFlags = (1 shl 10) or (1 shl 11) // TRUSTED | OWN_DISPLAY_GROUP
    private val plainFlags = 1 shl 0 // PUBLIC only
    private lateinit var ctx: Context
    private var now = 100_000L
    /** When the phone was lit, and what that does to the displays. */
    private val lit = mutableListOf<Long>()
    private var onLit: () -> Unit = {}

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        VScreenAwake.resetWakeForTest(ctx)
        VScreenAwake.setScreenOffForTest(true)
        VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.WAKE_WHEN_NEEDED)
        VScreenAwake.monoClockMs = { now }
        VScreenAwake.sleepFn = { now += it }
        VScreenAwake.needsAwakeFn = { true }
        VScreenAwake.wakeDisplayFn = { false }
        VScreenAwake.keepDisplayAwakeFn = { false }
        VScreenAwake.isInteractiveFn = { !VScreenAwake.screenOff || lit.isNotEmpty() }
        VScreenAwake.wakeLockFactory = { _, flags, tag ->
            if (flags and PowerManager.ACQUIRE_CAUSES_WAKEUP != 0) { lit += now; onLit() }
            ctx.getSystemService(PowerManager::class.java)!!.newWakeLock(flags, tag)
        }
    }

    @After
    fun tearDown() {
        VScreenAwake.resetWakeForTest()
        VScreenAwake.setScreenOffForTest(false)
        VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.ALLOW_SLEEP)
    }

    @Test
    fun ensureRefreshesActiveOwnGroupDisplayWhenOnWithoutLoggingWake() {
        val kept = mutableListOf<Int>()
        VScreenAwake.stateOfFn = { Display.STATE_ON }
        VScreenAwake.keepDisplayAwakeFn = { id -> kept += id; true }

        val note = VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false)

        assertNull(note)
        assertEquals(listOf(displayId), kept)
    }

    /** Before the later releases of Android 15 the display draws on while its power group sleeps and takes no touches. */
    @Test
    fun aDisplayThatDrawsWhileItsGroupSleepsIsWokenForCommandsAlone() {
        var groupAwake = false
        var wakeCalls = 0
        VScreenAwake.stateOfFn = { Display.STATE_ON }
        VScreenAwake.wakeDisplayFn = { wakeCalls++; groupAwake = true; true }
        InputReach.interactiveProbe = { groupAwake }
        fun ensure() = VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false)
        try {
            val before = VScreenAwake.wakes
            assertNull("the picture was never old: nothing to tell", ensure())
            assertEquals(1, wakeCalls); assertEquals(before + 1, VScreenAwake.wakes)
            now += 10_000L; ensure()
            assertEquals("awake now", 1, wakeCalls)
            groupAwake = false; now += 10_000L
            VScreenAwake.needsAwakeFn = { false }; ensure()
            VScreenAwake.needsAwakeFn = { true }; VScreenAwake.setScreenOffForTest(false); ensure()
            assertEquals("only a read, or the phone is on", 1, wakeCalls)
            assertTrue(lit.isEmpty())
        } finally { InputReach.resetForTest() }
    }

    @Test
    fun passiveReadWhenScreenOffDoesNotWakeOrRefresh() {
        var wakeCalls = 0
        var keepCalls = 0
        VScreenAwake.needsAwakeFn = { false }
        VScreenAwake.wakeDisplayFn = { wakeCalls++; true }
        VScreenAwake.keepDisplayAwakeFn = { keepCalls++; true }

        VScreenAwake.stateOfFn = { Display.STATE_ON }
        assertNull(VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false))
        assertEquals(0, keepCalls)

        VScreenAwake.stateOfFn = { Display.STATE_OFF }
        val note = I18n.with("en") {
            VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false)
        }
        assertNotNull(note)
        assertTrue(note.orEmpty().contains("read-only command does not wake it"))
        assertEquals(0, wakeCalls)
        assertEquals(0, keepCalls)
    }

    @Test
    fun targetedWakeNeverLightsThePhoneAcrossRepeatedSleeps() {
        var displayState = Display.STATE_OFF
        var targetedWakes = 0
        var keepCalls = 0
        var freshFrames = 0
        VScreenAwake.stateOfFn = { displayState }
        VScreenAwake.wakeDisplayFn = { id ->
            assertEquals(displayId, id)
            targetedWakes++
            displayState = Display.STATE_ON
            true
        }
        VScreenAwake.keepDisplayAwakeFn = { keepCalls++; true }

        // Simulate 5 consecutive 10 s Keyguard-timeout sleeps within 60 s (far exceeding the 2/120 s phone budget).
        for (i in 1..5) {
            displayState = Display.STATE_OFF
            now += 10_000L
            val note = I18n.with("en") {
                VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false, onWoken = { freshFrames++ })
            }
            assertTrue("wake #$i should succeed without suppression, got: $note", note.orEmpty().contains("woken"))
        }

        assertEquals(5, targetedWakes)
        assertTrue(lit.isEmpty())
        assertEquals(5, keepCalls)
        assertEquals(5, freshFrames)
    }

    /** The phone goes off again; the wake lock object is made anew so that taking it is seen. */
    private fun phoneOffAgain() {
        ReflectionHelpers.setField(VScreenAwake, "wakeInputLock", null)
        lit.clear()
        VScreenAwake.setScreenOffForTest(true)
    }

    @Test
    fun whenTheDisplayCannotBeWokenAloneThePhoneIsLitWithinItsBudget() {
        var displayState = Display.STATE_OFF
        VScreenAwake.stateOfFn = { displayState }
        onLit = { displayState = Display.STATE_ON }
        fun ensure() = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false) }

        val woke = VScreenAwake.screenWokeCount
        assertTrue(ensure().orEmpty().contains("woken"))
        assertEquals(1, lit.size)
        assertEquals("status says that the phone was lit", woke + 1, VScreenAwake.screenWokeCount)
        assertFalse(VScreenAwake.screenOff)

        // Within 15 s it is not lit again, and the reply does not claim that the display is awake.
        displayState = Display.STATE_OFF; phoneOffAgain(); now += 10_000L
        assertFalse(ensure().orEmpty().endsWith("; woken"))
        assertTrue(lit.isEmpty())

        displayState = Display.STATE_OFF; now += 10_000L
        assertTrue(ensure().orEmpty().contains("woken"))
        assertEquals(1, lit.size)

        // Twice in two minutes is the limit.
        displayState = Display.STATE_OFF; phoneOffAgain(); now += 20_000L
        assertFalse(ensure().orEmpty().endsWith("; woken"))
        assertTrue(lit.isEmpty())
    }

    /** #158: the display follows the phone (Android 11/12, or a system that refuses it a group of its own). */
    @Test
    fun aDisplayThatSleepsWithThePhoneIsLitForACommandOnlyWhenTheUserChoseSo() {
        var displayState = Display.STATE_OFF
        var targeted = 0
        VScreenAwake.stateOfFn = { displayState }
        VScreenAwake.wakeDisplayFn = { targeted++; true }
        onLit = { displayState = Display.STATE_ON }
        fun ensure() = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, plainFlags, released = false, parked = false) }

        for (mode in listOf(VScreenStore.PhoneScreenMode.ALLOW_SLEEP, VScreenStore.PhoneScreenMode.KEEP_ON)) {
            VScreenStore.setPhoneScreenMode(mode)
            assertTrue(ensure().orEmpty().contains("it was not woken"))
        }
        assertTrue(lit.isEmpty())

        VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.WAKE_WHEN_NEEDED)
        assertTrue(ensure().orEmpty().contains("woken"))
        assertEquals(1, lit.size)
        assertEquals("there is no group of its own to wake", 0, targeted)
    }

    /** #158 on Android 13, 14 and the first releases of 15: such a display says ON while it sleeps with the phone, and shows black. */
    @Test
    fun aDisplayThatOnlySaysItIsOnIsLitTooAndTheReplySaysSo() {
        var awake: Boolean? = false
        VScreenAwake.stateOfFn = { Display.STATE_ON }
        InputReach.interactiveProbe = { awake }
        // The group follows a moment after the phone.
        VScreenAwake.sleepFn = { now += it; if (lit.isNotEmpty()) awake = true }
        fun ensure() = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, plainFlags, released = false, parked = false) }
        try {
            VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.ALLOW_SLEEP)
            assertTrue(ensure().orEmpty().contains("it was not woken"))
            VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.WAKE_WHEN_NEEDED)
            VScreenAwake.needsAwakeFn = { false }
            assertTrue("a read between turns", ensure().orEmpty().contains("a read-only command does not wake it"))
            VScreenAwake.needsAwakeFn = { true }
            awake = null
            assertNull("the system does not say: nothing is known to be wrong", ensure())
            assertTrue(lit.isEmpty())

            awake = false
            var fresh = 0
            val note = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, plainFlags, released = false, parked = false) { fresh++ } }.orEmpty()
            assertTrue(note, note.contains("ASLEEP") && note.contains("woken"))
            assertEquals(1, lit.size); assertEquals(true, awake); assertEquals(1, fresh)
            assertNull("the phone is on now", ensure())
            assertEquals(1, lit.size)
        } finally { InputReach.resetForTest() }
    }

    /** The user turns the phone off during a task: it stays off until a command needs the screen. */
    @Test
    fun keepingWatchNeverLightsThePhone() {
        VScreenAwake.stateOfFn = { Display.STATE_OFF }
        for (flags in listOf(ownGroupFlags, plainFlags)) {
            VScreenAwake.keeperStep(displayId, flags, released = false, parked = false)
            VScreenAwake.ensureDisplay(displayId, flags, released = false, parked = false, light = false)
            now += 60_000L
        }
        assertTrue(lit.isEmpty())
        assertTrue(VScreenAwake.screenOff)
    }

    @Test
    fun failedTargetedWakeAppliesCooldownAndFallsBackToThePhoneWhenAllowed() {
        var displayState = Display.STATE_OFF
        var targetedCalls = 0
        VScreenAwake.stateOfFn = { displayState }
        VScreenAwake.wakeDisplayFn = { targetedCalls++; true } // returns true, yet display never reaches STATE_ON
        onLit = { displayState = Display.STATE_ON }

        // Targeted wake times out after 2 s, then the phone is lit.
        val r1 = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false) }
        assertTrue(r1.orEmpty().contains("woken"))
        assertEquals(1, targetedCalls)
        assertEquals(1, lit.size)

        // Next call within 15 s cooldown skips targeted wake (and under ALLOW_SLEEP reports suppressed instead of spinning).
        VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.ALLOW_SLEEP)
        displayState = Display.STATE_OFF; phoneOffAgain()
        now += 5_000L
        val r2 = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false) }
        assertTrue("expected cooldown suppression, got: $r2", r2.orEmpty().contains("suppressed"))
        assertEquals(1, targetedCalls)
        assertTrue(lit.isEmpty())
    }

    @Test
    fun aFailedWakeSaysWhichSettingWouldHelp() {
        VScreenStore.setPhoneScreenMode(VScreenStore.PhoneScreenMode.ALLOW_SLEEP)
        VScreenAwake.stateOfFn = { Display.STATE_OFF }
        val note = I18n.with("en") { VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false) }
        assertTrue("$note", note.orEmpty().contains("waking it failed") && note.orEmpty().contains("Wake when needed"))
    }

    @Test
    fun ensureRefusesDefaultDisplayId() {
        VScreenAwake.stateOfFn = { Display.STATE_OFF }
        try {
            VScreenAwake.ensureDisplay(Display.DEFAULT_DISPLAY, ownGroupFlags, released = false, parked = false)
            fail("display 0 must throw IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun keeperStepUsesShortIntervalForAScreenOfItsOwnGroup() {
        var keepCalls = 0
        VScreenAwake.stateOfFn = { Display.STATE_ON }
        VScreenAwake.keepDisplayAwakeFn = { keepCalls++; true }

        // Own-group display + supported userActivity -> 5 s heartbeat (< 10 s Keyguard timeout).
        assertEquals(
            VScreenAwake.KEEP_AWAKE_MS,
            VScreenAwake.keeperStep(displayId, ownGroupFlags, released = false, parked = false),
        )
        assertEquals(1, keepCalls)

        // Refused: tried again as soon. 15 s later the screen would have been asleep for 5 s.
        VScreenAwake.keepDisplayAwakeFn = { keepCalls++; false }
        assertEquals(
            VScreenAwake.KEEP_AWAKE_MS,
            VScreenAwake.keeperStep(displayId, ownGroupFlags, released = false, parked = false),
        )

        // Display without OWN_DISPLAY_GROUP -> never calls keepDisplayAwake, uses 15 s check interval.
        val callsBefore = keepCalls
        assertEquals(
            VScreenAwake.CHECK_MS,
            VScreenAwake.keeperStep(displayId, plainFlags, released = false, parked = false),
        )
        assertEquals(callsBefore, keepCalls)

        // Released / parked / null -> 15 s check interval, no calls.
        assertEquals(VScreenAwake.CHECK_MS, VScreenAwake.keeperStep(null, ownGroupFlags, released = false, parked = false))
        assertEquals(VScreenAwake.CHECK_MS, VScreenAwake.keeperStep(displayId, ownGroupFlags, released = true, parked = false))
        assertEquals(VScreenAwake.CHECK_MS, VScreenAwake.keeperStep(displayId, ownGroupFlags, released = false, parked = true))
        assertEquals(callsBefore, keepCalls)
    }

    @Test
    fun keeperStepWakesSleepingDisplayAndStartsShortHeartbeatWithoutDoubleKeepCall() {
        var displayState = Display.STATE_OFF
        var keepCalls = 0
        VScreenAwake.stateOfFn = { displayState }
        VScreenAwake.wakeDisplayFn = { displayState = Display.STATE_ON; true }
        VScreenAwake.keepDisplayAwakeFn = { keepCalls++; true }

        val sleepMs = VScreenAwake.keeperStep(displayId, ownGroupFlags, released = false, parked = false)

        assertEquals(VScreenAwake.KEEP_AWAKE_MS, sleepMs)
        assertEquals(Display.STATE_ON, displayState)
        assertEquals("ensureDisplay calls keepDisplayAwake once; keeperStep must not duplicate it", 1, keepCalls)
    }

    /** #161: from the later releases of Android 16 on, a group of its own may be asked for, accepted and not given. */
    @Test
    fun aScreenPutIntoThePhonesGroupIsKnownToSleepWithIt() {
        assertTrue(VScreenAwake.canWakeAloneFlags(VScreenDisplayService.grantedFlags(ownGroupFlags, 3)))
        assertTrue("not known is not refused", VScreenAwake.canWakeAloneFlags(VScreenDisplayService.grantedFlags(ownGroupFlags, null)))
        val flags = VScreenDisplayService.grantedFlags(ownGroupFlags, 0)
        assertFalse(VScreenAwake.canWakeAloneFlags(flags))
        assertTrue(VScreenDisplayService.isTrusted(flags))
        // The phone is off and a command needs the screen: the phone is lit, and nothing else is tried first.
        var state = Display.STATE_OFF; var alone = 0
        VScreenAwake.stateOfFn = { state }
        VScreenAwake.wakeDisplayFn = { alone++; false }
        VScreenAwake.sleepFn = { now += it; state = Display.STATE_ON }
        VScreenAwake.ensureDisplay(displayId, flags, released = false, parked = false)
        assertEquals(1, lit.size); assertEquals(0, alone)
        // Just made, with the phone on: it comes on by itself and nothing is said.
        VScreenAwake.setScreenOffForTest(false); state = Display.STATE_UNKNOWN
        assertNull(VScreenAwake.ensureDisplay(displayId, flags, released = false, parked = false))
        assertEquals(1, lit.size)
    }

    /** A task that begins while the keeper of the last one is ending is kept awake too. */
    @Test
    fun workThatBeginsWhileTheKeeperEndsIsKeptAwake() {
        val keepers = java.util.Collections.synchronizedSet(HashSet<Thread>())
        val second = java.util.concurrent.CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        VScreenAwake.needsAwakeFn = {
            val t = Thread.currentThread()
            when {
                stop.get() -> false
                t.name != "vscreen-awake" -> true
                keepers.isEmpty() -> { keepers.add(t); Thread { VScreenAwake.kick("next task") }.apply { start(); join(5_000) }; false }
                else -> { if (t !in keepers) second.countDown(); true }
            }
        }
        try {
            VScreenAwake.kick("task")
            assertTrue("nobody keeps the screen awake", second.await(5, java.util.concurrent.TimeUnit.SECONDS))
        } finally { stop.set(true); VScreenAwake.reconcile("test over") }
    }

    @Test
    fun heartbeatOnlyWhileThePhoneIsLocked() {
        var keepCalls = 0
        VScreenAwake.stateOfFn = { Display.STATE_ON }
        VScreenAwake.keepDisplayAwakeFn = { keepCalls++; true }

        // Phone on and unlocked: the group follows the user's own timeout, no 5 s heartbeat.
        VScreenAwake.setScreenOffForTest(false)
        VScreenAwake.keyguardLockedFn = { false }
        assertNull(VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false))
        assertEquals(VScreenAwake.CHECK_MS, VScreenAwake.keeperStep(displayId, ownGroupFlags, released = false, parked = false))
        assertEquals(0, keepCalls)

        // Screen on but keyguard showing: the 10 s override applies, so the heartbeat runs.
        VScreenAwake.keyguardLockedFn = { true }
        assertEquals(VScreenAwake.KEEP_AWAKE_MS, VScreenAwake.keeperStep(displayId, ownGroupFlags, released = false, parked = false))
        assertEquals(1, keepCalls)
    }

    @Test
    fun targetedWakesAreLooselyCapped() {
        var displayState = Display.STATE_OFF
        var targetedWakes = 0
        VScreenAwake.stateOfFn = { displayState }
        VScreenAwake.wakeDisplayFn = { targetedWakes++; displayState = Display.STATE_ON; true }

        // A display that falls asleep every 3 s: ten targeted wakes in two minutes are fine, the eleventh is not.
        repeat(11) {
            displayState = Display.STATE_OFF
            now += 3_000L
            VScreenAwake.ensureDisplay(displayId, ownGroupFlags, released = false, parked = false)
        }
        assertEquals(10, targetedWakes)
        assertEquals("then the phone is the only way left", 1, lit.size)
    }
}
