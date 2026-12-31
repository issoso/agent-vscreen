package com.kilon.agentvscreen.host

import android.os.Binder
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.api.AgentLedger
import com.kilon.agentvscreen.api.ApiConfig
import com.kilon.agentvscreen.api.Tokens
import com.kilon.agentvscreen.cmd.OffloadArgs
import com.kilon.agentvscreen.cmd.VScreenOffloadHandler
import com.kilon.agentvscreen.cmd.capabilities
import com.kilon.agentvscreen.cmd.fixOne
import com.kilon.agentvscreen.cmd.status
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenDisplayService
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.tr
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive Robolectric tests for [A11yOnDemand], [A11yHeal], [Heal.accessibility],
 * [BackgroundOperation] lifecycle wiring, [Readiness], [Setup], [DiagTriage], and [VScreenOffloadHandler].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class A11yOnDemandTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val ownPkg get() = app.packageName
    private val ownCls = VScreenAccessibilityService::class.java.name
    private val ownFull get() = "$ownPkg/$ownCls"
    private val ownShort get() = "$ownPkg/.host.VScreenAccessibilityService"

    private lateinit var prevShellRunner: (Array<String>, Long) -> ShizukuManager.ProcessResult
    private lateinit var prevBgState: BackgroundOperation.State

    @Before
    fun setUp() {
        AppLogger.init(app)
        I18n.init(app)
        ApiConfig.init(app)
        Tokens.init(app)
        AgentLedger.init(app)
        StrongConfirm.init(app)
        Tailnet.init(app)
        PublicAccess.init(app)
        ThermalGuard.init(app)
        Privileged.init(app)
        BackgroundOperation.init(app)
        BackgroundOperation.setAppContextForTest(app)
        prevBgState = BackgroundOperation.state.value
        prevShellRunner = VScreenShell.runner
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        A11yOnDemand.resetForTest()
        A11yHeal.resetForTest()
        Heal.connectWaitMsForTest = 10L
        Heal.restartSleepMsForTest = 0L
        Heal.connectedCheckForTest = null
        BackgroundOperation.stopAndRelease("test setup")
        while (BackgroundOperation.holding() > 0) BackgroundOperation.hold(false)
        BackgroundOperation.liveDisplayOverrideForTest = null
        RootBackend.resetForTest(clearAppCtx = true)
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
        Prefs.setServiceOn(app, true)
        Prefs.setBlocked(app, false)
        HostService.setAliveForTest(false)
        // Run A11yOnDemand & A11yHeal async blocks synchronously by default to eliminate daemon thread races.
        A11yOnDemand.asyncRunner = { _, block -> block() }
        A11yHeal.asyncRunner = { _, block -> block() }
    }

    @After
    fun tearDown() {
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        A11yOnDemand.resetForTest()
        A11yHeal.resetForTest()
        Heal.connectWaitMsForTest = null
        Heal.restartSleepMsForTest = null
        Heal.connectedCheckForTest = null
        BackgroundOperation.stopAndRelease("test teardown")
        while (BackgroundOperation.holding() > 0) BackgroundOperation.hold(false)
        BackgroundOperation.liveDisplayOverrideForTest = null
        BackgroundOperation.updateStateForTest { prevBgState }
        VScreenShell.runner = prevShellRunner
        RootBackend.resetForTest(clearAppCtx = true)
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
        HostService.setAliveForTest(false)
    }

    private fun okRes(stdout: String = "") = ShizukuManager.ProcessResult(0, stdout, "")

    private fun makeRootReady() {
        RootBackend.onBinder(Binder(), 2000, VScreenDisplayService.PROTOCOL)
        Privileged.setViaForTest(Privileged.Via.ROOT)
        assertTrue(Privileged.isReady())
    }

    // ── Defaults, toggles, canToggleOn, isHiddenIdleCheck, OFF→ON & ON→OFF ──

    @Test
    fun defaultsToOffCanToggleOnAndHiddenIdleCheckStates() {
        assertFalse(A11yOnDemand.isEnabled(app))
        assertFalse(A11yOnDemand.enabled.value)

        assertFalse(A11yOnDemand.canToggleOn(privilegeReady = false, rootSleeping = false))
        assertTrue(A11yOnDemand.canToggleOn(privilegeReady = true, rootSleeping = false))
        assertTrue(A11yOnDemand.canToggleOn(privilegeReady = false, rootSleeping = true))
        assertTrue(A11yOnDemand.canToggleOn(privilegeReady = true, rootSleeping = true))

        // R2-4: isHiddenIdleCheck returns true for HIDDEN & BLOCKED when HostService is not alive, false for ON or alive.
        Prefs.setServiceOn(app, false)
        Prefs.setBlocked(app, false)
        HostService.setAliveForTest(false)
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))
        assertTrue(A11yOnDemand.isHiddenIdleCheck(app))

        Prefs.setBlocked(app, true)
        assertEquals(ServiceControl.State.BLOCKED, ServiceControl.now(app))
        assertTrue(A11yOnDemand.isHiddenIdleCheck(app))

        Prefs.setServiceOn(app, true)
        Prefs.setBlocked(app, false)
        assertEquals(ServiceControl.State.ON, ServiceControl.now(app))
        assertFalse(A11yOnDemand.isHiddenIdleCheck(app))

        Prefs.setServiceOn(app, false)
        HostService.setAliveForTest(true)
        assertFalse(A11yOnDemand.isHiddenIdleCheck(app))
        HostService.setAliveForTest(false)

        val calls = mutableListOf<List<String>>()
        A11yOnDemand.shellRunner = { argv, _ -> calls += argv.toList(); okRes() }
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { false }
        A11yOnDemand.neededCheck = { false }

        assertFalse(A11yOnDemand.ensureEnabled(app, "test_off", waitMs = 10L))
        assertFalse(A11yOnDemand.disableIfIdle(app, "test_off"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun runtimeToggleOffToOnAndOnToOffWithSleepingRootHealsSynchronouslyBeforeResleep() {
        // Configure ON-DEMAND service mode (HIDDEN) with Root sleeping.
        Prefs.setServiceOn(app, false)
        Prefs.setBlocked(app, false)
        HostService.setAliveForTest(false)
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))

        var privReady = false
        var rootSleeping = true
        var wakeCount = 0
        var sleepCount = 0
        val calls = mutableListOf<List<String>>()

        A11yOnDemand.privilegeReady = { privReady }
        A11yOnDemand.isRootSleepingCheck = { rootSleeping }
        A11yOnDemand.connectedCheck = { false }
        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.rootWaker = { _, _ ->
            wakeCount++
            privReady = true
            rootSleeping = false
            true
        }
        A11yOnDemand.rootSleeper = {
            sleepCount++
            privReady = false
            rootSleeping = true
        }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }

        // 1) OFF -> ON while idle & Root sleeping: wakes Root, deletes & sets accessibility_enabled=0, then re-sleeps Root.
        A11yOnDemand.setEnabled(app, true)
        assertTrue(A11yOnDemand.isEnabled(app))
        assertEquals(1, wakeCount)
        assertEquals(1, sleepCount)
        assertTrue(rootSleeping)
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "delete", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "accessibility_enabled", "0"),
            ),
            calls,
        )

        // 2) R2-1: ON -> OFF while Root is sleeping MUST heal synchronously strictly BEFORE rootSleeper() runs!
        //    Fail immediately if restoreAfterOptOutAsync dispatches onto A11yHeal.asyncRunner instead of healSync.
        val order = mutableListOf<String>()
        var a11yLive = false
        rootSleeping = true
        RootBackend.stop(sleeping = false)
        RootBackend.onBinder(Binder(), 2000, VScreenDisplayService.PROTOCOL)
        Privileged.setViaForTest(Privileged.Via.ROOT)
        RootBackend.stop(sleeping = true)
        assertTrue(Privileged.isRootSleeping())

        A11yHeal.asyncRunner = { _, _ -> fail("restoreAfterOptOutAsync must use A11yHeal.healSync before rootSleeper") }
        Heal.connectedCheckForTest = { a11yLive }
        A11yOnDemand.privilegeReady = { Privileged.isReady() }
        A11yOnDemand.isRootSleepingCheck = { Privileged.isRootSleeping() }
        A11yOnDemand.rootWaker = { _, _ ->
            order += "wake"
            RootBackend.onBinder(Binder(), 2000, VScreenDisplayService.PROTOCOL)
            Privileged.setViaForTest(Privileged.Via.ROOT)
            rootSleeping = false
            true
        }
        A11yOnDemand.rootSleeper = {
            order += "sleep"
            RootBackend.stop(sleeping = true)
            rootSleeping = true
        }
        VScreenShell.runner = { argv, _ ->
            assertFalse("Root must still be awake during opt-out heal write", rootSleeping)
            assertTrue("Privileged must be ready during opt-out heal write", Privileged.isReady())
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> {
                    order += "shell_get"
                    okRes("null\n")
                }
                argv[1] == "put" && argv[3] == "enabled_accessibility_services" -> {
                    order += "shell_put_list"
                    assertEquals(ownFull, argv[4])
                    okRes()
                }
                argv[1] == "put" && argv[3] == "accessibility_enabled" -> {
                    order += "shell_put_flag"
                    assertEquals("1", argv[4])
                    a11yLive = true
                    okRes()
                }
                else -> okRes()
            }
        }

        A11yOnDemand.setEnabled(app, false)
        assertFalse(A11yOnDemand.isEnabled(app))
        assertTrue(A11yHeal.wanted(app))
        assertFalse("Opt-out heal must not trip a11y_blocked", A11yHeal.blocked(app))
        assertTrue("Root should re-sleep after opt-out heal in HIDDEN idle mode", rootSleeping)
        assertEquals(listOf("wake", "shell_get", "shell_put_list", "shell_put_flag", "sleep"), order)
    }

    // ── ensureEnabled: happy path, fast path, write-fail short-circuit, concurrent teardown ──

    @Test
    fun ensureEnabledHandlesWritePreservationShortCircuitAndMidEnableTeardownRace() {
        val calls = mutableListOf<List<String>>()
        var connected = false
        var needed = true
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { connected }
        A11yOnDemand.neededCheck = { needed }
        A11yOnDemand.setEnabled(app, true)

        // 1) Needed = false before write -> zero shell calls.
        needed = false
        A11yOnDemand.shellRunner = { argv, _ -> calls += argv.toList(); okRes() }
        assertFalse(A11yOnDemand.ensureEnabled(app, "already_idle", waitMs = 500L))
        assertTrue(calls.isEmpty())

        // 2) Privilege not ready -> zero shell calls.
        needed = true
        A11yOnDemand.privilegeReady = { false }
        assertFalse(A11yOnDemand.ensureEnabled(app, "no_priv", waitMs = 500L))
        assertTrue(calls.isEmpty())
        A11yOnDemand.privilegeReady = { true }

        // 3) Happy path preserving other services + fast path when already connected.
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes("com.other.app/.Svc\n")
                argv[0] == "settings" && argv[1] == "put" && argv[3] == "accessibility_enabled" -> {
                    connected = true
                    okRes()
                }
                else -> okRes()
            }
        }
        assertTrue(A11yOnDemand.ensureEnabled(app, "session_open", waitMs = 500L))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc:$ownFull"),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )
        calls.clear()
        assertTrue(A11yOnDemand.ensureEnabled(app, "already_connected", waitMs = 500L))
        assertTrue(calls.isEmpty())

        // 4) R2-5: Write failure on cmds[0] short-circuits cmds[1] AND returns fast (real System.nanoTime < 1s vs 5s waitMs).
        connected = false
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("null")
            else ShizukuManager.ProcessResult(1, "", "write denied")
        }
        val t0 = System.nanoTime()
        assertFalse(A11yOnDemand.ensureEnabled(app, "write_fail_list", waitMs = 5_000L))
        val elapsed0Ms = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Expected fast return on cmds[0] failure, took ${elapsed0Ms}ms", elapsed0Ms < 1_000L)
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", ownFull),
            ),
            calls,
        )

        // 4b) R2-5: Write failure on cmds[1] (accessibility_enabled) also returns fast without waiting waitMs.
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes("null")
                argv[1] == "put" && argv[3] == "accessibility_enabled" -> ShizukuManager.ProcessResult(1, "", "flag denied")
                else -> okRes()
            }
        }
        val t1 = System.nanoTime()
        assertFalse(A11yOnDemand.ensureEnabled(app, "write_fail_flag", waitMs = 5_000L))
        val elapsed1Ms = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("Expected fast return on cmds[1] failure, took ${elapsed1Ms}ms", elapsed1Ms < 1_000L)
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", ownFull),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )

        // 5) Mid-enable teardown race (sole service): needed flips true -> false during enable -> immediately deletes + sets 0.
        calls.clear()
        var currentList = "null"
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes(currentList)
                argv[0] == "settings" && argv[1] == "put" && argv[3] == "enabled_accessibility_services" -> {
                    currentList = argv[4]
                    okRes()
                }
                argv[0] == "settings" && argv[1] == "put" && argv[3] == "accessibility_enabled" && argv[4] == "1" -> {
                    connected = true
                    needed = false // concurrent teardown!
                    okRes()
                }
                argv[0] == "settings" && argv[1] == "delete" -> {
                    currentList = "null"
                    okRes()
                }
                else -> okRes()
            }
        }
        assertFalse(A11yOnDemand.ensureEnabled(app, "race_sole", waitMs = 200L))
        assertEquals("null", currentList)
        assertEquals(listOf("settings", "put", "secure", "accessibility_enabled", "0"), calls.last())

        // 6) Mid-enable teardown race (with other service): removes only ours and keeps accessibility_enabled=1.
        calls.clear()
        connected = false
        needed = true
        currentList = "com.other.app/.Svc"
        assertFalse(A11yOnDemand.ensureEnabled(app, "race_with_other", waitMs = 200L))
        assertEquals("com.other.app/.Svc", currentList)
        assertEquals(listOf("settings", "put", "secure", "accessibility_enabled", "1"), calls.last())
    }

    // ── R2-3 + R1-3: disableIfIdle full matrix, fail-closed parse, short-circuit, clock boundary ──

    @Test
    fun disableIfIdleCoversStaleFlagAlreadyCleanOtherServicesForceFailClosedAndClockExpiry() {
        val calls = mutableListOf<List<String>>()
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.shellRunner = { _, _ -> okRes("null") }
        A11yOnDemand.setEnabled(app, true)

        // R2-3(a): Stale accessibility_enabled=1 when list is "null" -> clears flag to "0".
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes("null\n")
                argv.contentEquals(AccessibilityServicesList.getEnabledFlagCommand()) -> okRes("1\n")
                else -> okRes()
            }
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "stale_flag"))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "get", "secure", "accessibility_enabled"),
                listOf("settings", "put", "secure", "accessibility_enabled", "0"),
            ),
            calls,
        )

        // R2-3(b): Already clean ("null" + accessibility_enabled="0") -> zero writes.
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes("null\n")
                argv.contentEquals(AccessibilityServicesList.getEnabledFlagCommand()) -> okRes("0\n")
                else -> okRes()
            }
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "already_clean"))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "get", "secure", "accessibility_enabled"),
            ),
            calls,
        )

        // R2-3(c): Direct disableIfIdle preserving third-party services -> removes only ours, keeps accessibility_enabled=1.
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("com.other.app/.Svc:$ownShort") else okRes()
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "preserve_others"))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc"),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )

        // R2-3(d): force=true overrides needed=true (while force=false skips).
        calls.clear()
        A11yOnDemand.neededCheck = { true }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }
        assertFalse(A11yOnDemand.disableIfIdle(app, "skip_needed", force = false))
        assertTrue(calls.isEmpty())
        assertTrue(A11yOnDemand.disableIfIdle(app, "force_block", force = true))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "delete", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "accessibility_enabled", "0"),
            ),
            calls,
        )

        // Fail-closed: exitCode=0 with multi-line warning stdout aborts BOTH ensureEnabled and disableIfIdle with zero writes.
        calls.clear()
        val multiLine = "WARNING: binder slow\ncom.other.app/.Svc:$ownFull"
        A11yOnDemand.shellRunner = { argv, _ -> calls += argv.toList(); okRes(multiLine) }
        A11yOnDemand.neededCheck = { true }
        assertFalse(A11yOnDemand.ensureEnabled(app, "multiline_enable", waitMs = 50L))
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)

        calls.clear()
        A11yOnDemand.neededCheck = { false }
        assertFalse(A11yOnDemand.disableIfIdle(app, "multiline_disable"))
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)

        // Failed settings read aborts without writes.
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ -> calls += argv.toList(); ShizukuManager.ProcessResult(1, "", "denied") }
        assertFalse(A11yOnDemand.disableIfIdle(app, "read_fail"))
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)

        // cmds[0] failure in disableIfIdle short-circuits cmds[1].
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull)
            else ShizukuManager.ProcessResult(1, "", "delete refused")
        }
        assertFalse(A11yOnDemand.disableIfIdle(app, "delete_fail"))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "delete", "secure", "enabled_accessibility_services"),
            ),
            calls,
        )

        // wasRecentlyDisabledByUs expiry boundary via Clock.withSourcesForTest.
        var mono = 100_000L
        Clock.withSourcesForTest(mono = { mono }, wall = { 1_700_000_000_000L }) {
            A11yOnDemand.shellRunner = { argv, _ ->
                if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
            }
            assertTrue(A11yOnDemand.disableIfIdle(app, "clock_test"))
            assertTrue(A11yOnDemand.wasRecentlyDisabledByUs(15_000L))
            mono += 15_000L
            assertTrue("Exact boundary 15_000ms must still be inside window", A11yOnDemand.wasRecentlyDisabledByUs(15_000L))
            mono += 1L
            assertFalse("15_001ms must be outside window", A11yOnDemand.wasRecentlyDisabledByUs(15_000L))
        }
    }

    @Test
    fun concurrentEnsureEnabledAndDisableIfIdleSerializeUnderSettingsLock() {
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { false }
        A11yOnDemand.neededCheck = { true }
        A11yOnDemand.shellRunner = { _, _ -> okRes("null") }
        A11yOnDemand.setEnabled(app, true)

        val insideFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val concurrentOverlap = AtomicInteger(0)
        val activeCalls = AtomicInteger(0)

        A11yOnDemand.shellRunner = { argv, _ ->
            if (activeCalls.incrementAndGet() > 1) concurrentOverlap.incrementAndGet()
            try {
                if (argv[1] == "get") {
                    insideFirst.countDown()
                    releaseFirst.await(2, TimeUnit.SECONDS)
                }
                okRes(ownFull)
            } finally {
                activeCalls.decrementAndGet()
            }
        }

        val t1 = Thread { A11yOnDemand.ensureEnabled(app, "t1", waitMs = 10L) }.apply { start() }
        assertTrue(insideFirst.await(2, TimeUnit.SECONDS))
        val t2 = Thread { A11yOnDemand.disableIfIdle(app, "t2", force = true) }.apply { start() }
        Thread.sleep(50)
        releaseFirst.countDown()
        t1.join(3_000)
        t2.join(3_000)
        assertEquals("Shell read-modify-write must never overlap across threads", 0, concurrentOverlap.get())
    }

    // ── R1-6: Idle crash recovery in ServiceControl.State.HIDDEN ───────────

    @Test
    fun crashRecoveryCleansStaleEntryInHiddenOnDemandModeWithoutStartingHostService() {
        Prefs.setServiceOn(app, false)
        Prefs.setBlocked(app, false)
        HostService.setAliveForTest(false)
        assertEquals(ServiceControl.State.HIDDEN, ServiceControl.now(app))

        val calls = mutableListOf<List<String>>()
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownShort) else okRes()
        }
        // Persist pref directly (simulating process restart after crash while a11y was left ON).
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("a11y_on_demand", true).commit()

        A11yOnDemand.cleanupStaleOnStartAsync(app, "app_start", waitPrivMs = 50L)

        assertFalse("Crash recovery must not start HostService", HostService.isAlive)
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "delete", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "accessibility_enabled", "0"),
            ),
            calls,
        )
    }

    // ── R1-2: Non-hollow A11yHeal mutation-checked baseline + suppression ──

    @Test
    fun a11yHealControlPassesWhenOffAndIsSuppressedWhenOnDemandOrRecentlyDisabled() {
        makeRootReady()
        val calls = mutableListOf<List<String>>()
        VScreenShell.runner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("null") else okRes()
        }

        // BASELINE CONTROL (on-demand OFF):
        // 1) onLost within USER_OFF_WINDOW_MS MUST set userOff = true.
        A11yHeal.want(app)
        A11yHeal.setHealedAtForTest(1_000L)
        A11yHeal.clockMono = { 2_000L }
        A11yHeal.onLost(app)
        assertTrue("Baseline control: onLost must trip userOff when on-demand is OFF", A11yHeal.userOff(app))

        // 2) maybeHeal when wanted + privileged + not userOff MUST invoke VScreenShell.runner.
        A11yHeal.resetForTest()
        A11yHeal.asyncRunner = { _, block -> block() }
        A11yHeal.clockMono = { 100_000L }
        A11yHeal.want(app)
        A11yHeal.maybeHeal(app, "baseline_control")
        assertTrue("Baseline control: maybeHeal must write settings when on-demand is OFF", calls.isNotEmpty())

        // SUPPRESSED (on-demand ON):
        // Deleting the guard in A11yHeal.onLost or A11yHeal.shouldAttemptHeal MUST fail these assertions!
        calls.clear()
        A11yHeal.resetForTest()
        A11yHeal.asyncRunner = { _, block -> block() }
        A11yHeal.want(app)
        A11yHeal.setHealedAtForTest(1_000L)
        A11yHeal.clockMono = { 2_000L }
        A11yOnDemand.neededCheck = { true } // avoid toggle cleanup writing shell
        A11yOnDemand.setEnabled(app, true)

        A11yHeal.onLost(app)
        assertFalse("onLost must NOT set userOff when on-demand is ON", A11yHeal.userOff(app))

        A11yHeal.maybeHeal(app, "command")
        assertTrue("maybeHeal must NOT touch shell when on-demand is ON", calls.isEmpty())

        // SUPPRESSED (on-demand OFF, but within wasRecentlyDisabledByUs() grace window):
        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.shellRunner = { argv, _ ->
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "managed_off"))
        assertTrue(A11yOnDemand.wasRecentlyDisabledByUs())
        // Flip pref back OFF without triggering restore.
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("a11y_on_demand", false).commit()
        assertFalse(A11yOnDemand.isEnabled(app))

        A11yHeal.setHealedAtForTest(1_000L)
        A11yHeal.clockMono = { 2_000L }
        A11yHeal.onLost(app)
        assertFalse("onLost must ignore unbind inside wasRecentlyDisabledByUs window", A11yHeal.userOff(app))
    }

    // ── R1-3, R1-10, R1-12, R1-13: Heal.accessibility coverage ──────────────

    @Test
    fun healAccessibilityCoversReadFailFailClosedShortDedupRestartAndShortCircuit() {
        makeRootReady()
        val calls = mutableListOf<List<String>>()

        // 1) Read failure aborts with zero writes.
        VScreenShell.runner = { argv, _ ->
            calls += argv.toList()
            ShizukuManager.ProcessResult(1, "", "read boom")
        }
        val (okRead, _) = Heal.accessibility(app)
        assertFalse(okRead)
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)

        // 2) Fail-closed on multi-line stdout aborts with zero writes.
        calls.clear()
        VScreenShell.runner = { argv, _ -> calls += argv.toList(); okRes("WARN\ncom.other/.Svc") }
        val (okParse, _) = Heal.accessibility(app)
        assertFalse(okParse)
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)

        // 3) Short-form existing entry is NOT duplicated.
        calls.clear()
        VScreenShell.runner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("com.other.app/.Svc:$ownShort") else okRes()
        }
        Heal.accessibility(app, restart = false)
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc:$ownShort"),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )

        // 4) restart = true removes BOTH short & full forms first, then re-adds single canonical full form.
        calls.clear()
        VScreenShell.runner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("$ownShort:com.other.app/.Svc:$ownFull") else okRes()
        }
        Heal.accessibility(app, restart = true)
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc:$ownFull"),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )

        // 5) cmds[0] failure short-circuits cmds[1]; cmds[1] failure returns false.
        calls.clear()
        VScreenShell.runner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("null")
            else ShizukuManager.ProcessResult(1, "", "put refused")
        }
        assertFalse(Heal.accessibility(app).first)
        assertEquals(2, calls.size)

        calls.clear()
        VScreenShell.runner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes("null")
                argv[3] == "accessibility_enabled" -> ShizukuManager.ProcessResult(1, "", "flag refused")
                else -> okRes()
            }
        }
        assertFalse(Heal.accessibility(app).first)
        assertEquals(3, calls.size)

        // 6) When on-demand is managed idle and restart=false, Heal.accessibility skips enabling.
        calls.clear()
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.shellRunner = { _, _ -> okRes("null") }
        A11yOnDemand.setEnabled(app, true)
        assertTrue(Heal.accessibility(app, restart = false).first)
        assertTrue(calls.isEmpty())
    }

    // ── R1-1, R1-5, R2-2: BackgroundOperation truth table, passive reads (same/observer/overlapping), rebuild ──

    @Test
    fun backgroundOperationAccessibilityNeededPassiveReadsAndRebuildCleanup() {
        // Complete 6-input truth table for isAccessibilityNeeded.
        assertTrue(BackgroundOperation.isAccessibilityNeeded(rebuilding = true, hasLiveDisplay = false, idle = true, takeoverSessionId = null, holds = 0, activeTurnsCount = 0))
        assertFalse(BackgroundOperation.isAccessibilityNeeded(rebuilding = false, hasLiveDisplay = false, idle = false, takeoverSessionId = "u", holds = 1, activeTurnsCount = 1))
        assertFalse(BackgroundOperation.isAccessibilityNeeded(rebuilding = false, hasLiveDisplay = true, idle = true, takeoverSessionId = null, holds = 0, activeTurnsCount = 0))
        assertTrue(BackgroundOperation.isAccessibilityNeeded(rebuilding = false, hasLiveDisplay = true, idle = false, takeoverSessionId = null, holds = 0, activeTurnsCount = 0))
        assertTrue(BackgroundOperation.isAccessibilityNeeded(rebuilding = false, hasLiveDisplay = true, idle = true, takeoverSessionId = "u", holds = 0, activeTurnsCount = 0))
        assertTrue(BackgroundOperation.isAccessibilityNeeded(rebuilding = false, hasLiveDisplay = true, idle = true, takeoverSessionId = null, holds = 1, activeTurnsCount = 0))
        assertTrue(BackgroundOperation.isAccessibilityNeeded(rebuilding = false, hasLiveDisplay = true, idle = true, takeoverSessionId = null, holds = 0, activeTurnsCount = 1))

        val calls = mutableListOf<List<String>>()
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.neededCheck = { BackgroundOperation.isAccessibilityNeeded() }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }
        BackgroundOperation.liveDisplayOverrideForTest = true
        BackgroundOperation.updateStateForTest { it.copy(enabled = true, ownerSessionId = "s1", idle = false, takeoverSessionId = null) }
        A11yOnDemand.setEnabled(app, true)
        assertTrue("Active screen should prevent toggle-time disable", calls.isEmpty())

        // 1) Same-session passive read finishes -> restores idle=true and disables a11y.
        BackgroundOperation.finishPassiveRead("s1")
        assertTrue(BackgroundOperation.state.value.idle)
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })
        assertTrue(calls.any { it == listOf("settings", "put", "secure", "accessibility_enabled", "0") })

        // 2) R2-2(a): Look-only "observer-1" finishes passive read on "agent-A"'s idle screen -> restores idle=true and disables a11y.
        calls.clear()
        BackgroundOperation.updateStateForTest { it.copy(ownerSessionId = "agent-A", idle = false, takeoverSessionId = null) }
        BackgroundOperation.finishPassiveRead("observer-1")
        assertTrue(BackgroundOperation.state.value.idle)
        assertFalse(BackgroundOperation.isTaskActive("observer-1"))
        assertFalse(BackgroundOperation.isTaskActive("agent-A"))
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })

        // 3) R2-2(b): Passive read by "A" while "B" has an active turn, followed by onTaskFinished("B").
        calls.clear()
        BackgroundOperation.onTaskStarted("B")
        BackgroundOperation.updateStateForTest { it.copy(ownerSessionId = "A", idle = false, takeoverSessionId = null) }
        BackgroundOperation.finishPassiveRead("A")
        assertFalse("Passive reader A must not remain in tasks", BackgroundOperation.isTaskActive("A"))
        assertTrue("Owner A has no active turn so idle must restore to true", BackgroundOperation.state.value.idle)
        assertTrue("Unrelated active turn B keeps a11y alive until B finishes", BackgroundOperation.isAccessibilityNeeded())
        assertTrue("Must not disable while B's turn is active", calls.isEmpty())
        BackgroundOperation.onTaskFinished("B")
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })

        // 4) hold(true) keeps needed=true; hold(false) when idle triggers disable.
        calls.clear()
        BackgroundOperation.hold(true)
        assertTrue(BackgroundOperation.isAccessibilityNeeded())
        BackgroundOperation.hold(false)
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })

        // 5) backgroundDone restores idle and triggers disable.
        calls.clear()
        BackgroundOperation.updateStateForTest { it.copy(ownerSessionId = "s1", idle = false) }
        BackgroundOperation.backgroundDone("s1")
        assertTrue(BackgroundOperation.state.value.idle)
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })

        // 6) rebuild() exception leaves rebuilding=false and triggers disable in finally.
        calls.clear()
        BackgroundOperation.liveDisplayOverrideForTest = false
        BackgroundOperation.updateStateForTest { it.copy(enabled = false, userStopped = false, takeoverSessionId = null) }
        val rebuildErr = runCatching { BackgroundOperation.rebuild("s1", landscape = true) }.exceptionOrNull()
        assertNotNull("Expected rebuild to fail while BackgroundOperation is disabled", rebuildErr)
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })

        // 7) status passive adoption (tryAdoptForStatus) never enables accessibility when no screen exists.
        calls.clear()
        runCatching { BackgroundOperation.tryAdoptForStatus("s1") }
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue(calls.none { it.size >= 4 && it[1] == "put" && it[3] == "accessibility_enabled" && it[4] == "1" })
    }

    // ── R1-8: Shared isManagedIdle across Setup, Readiness, DiagTriage, VScreenScreenCommands ──

    @Test
    fun sharedManagedIdlePredicateIsConsistentAcrossSetupReadinessDiagTriageAndCommands() {
        // 1) On-demand ON + idle + Root sleeping (privileged) -> managed idle = TRUE everywhere.
        makeRootReady()
        RootBackend.stop(sleeping = true)
        assertTrue(Privileged.isRootSleeping())

        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.rootWaker = { _, _ -> false } // avoid touching real su during toggle
        A11yOnDemand.setEnabled(app, true)
        assertTrue(A11yOnDemand.isManagedIdle(app))

        // Setup.check marks accessibility ok.
        assertTrue(Setup.check(app).first { it.key == "accessibility" }.ok)

        // Readiness.full suppresses no_accessibility warning.
        assertTrue(Readiness.full(app, null).none { it.code == "no_accessibility" })

        // DiagTriage.collect + diagnose suppresses ACCESSIBILITY_OFF.
        val managedFacts = DiagTriage.collect(app, emptyList())
        assertTrue(managedFacts.a11yManagedIdle)
        assertTrue(DiagTriage.diagnose(managedFacts).none { it.code == "ACCESSIBILITY_OFF" })

        // VScreenScreenCommands: status, capabilities, and fixOne("no_accessibility") reflect standby without enabling.
        val handler = VScreenOffloadHandler(app)
        val statusResult = handler.status("s1", OffloadArgs(emptyList())).data!!.getJSONObject("result")
        assertTrue(statusResult.getBoolean("accessibility_on_demand"))
        assertEquals(tr(S.vscreen_screen_commands_a11y_on_demand_auto), statusResult.getString("accessibility_auto"))
        val caps = handler.capabilities(null)
        assertEquals(tr(S.vscreen_screen_commands_a11y_on_demand_standby), caps.getString("accessibility"))
        val (fixOk, fixMsg) = handler.fixOne("s1", "no_accessibility", OffloadArgs(emptyList()))
        assertTrue(fixOk)
        assertEquals(tr(S.vscreen_screen_commands_a11y_on_demand_standby), fixMsg)

        // 2) On-demand ON + idle + UNPRIVILEGED -> managed idle = FALSE everywhere!
        RootBackend.setPhaseForTest(RootBackend.Phase.DENIED)
        assertFalse(Privileged.isReady())
        assertFalse(Privileged.isRootSleeping())
        assertFalse(A11yOnDemand.isManagedIdle(app))

        assertFalse(Setup.check(app).first { it.key == "accessibility" }.ok)
        assertTrue(Readiness.full(app, null).any { it.code == "no_accessibility" })
        val unprivFacts = DiagTriage.collect(app, emptyList())
        assertFalse(unprivFacts.a11yManagedIdle)
        assertTrue(DiagTriage.diagnose(unprivFacts).any { it.code == "ACCESSIBILITY_OFF" })
        assertEquals(tr(S.vscreen_screen_commands_not_connected_ocr_vision_only), handler.capabilities(null).getString("accessibility"))
        assertFalse(handler.fixOne("s1", "no_accessibility", OffloadArgs(emptyList())).first)

        // 3) Setup.grantAll skips Heal.accessibility when on-demand is ON, and calls it when OFF.
        makeRootReady()
        val grantCalls = mutableListOf<List<String>>()
        VScreenShell.runner = { argv, _ -> grantCalls += argv.toList(); okRes("null") }
        Setup.grantAll(app)
        assertTrue(
            "grantAll must NOT write enabled_accessibility_services when on-demand is ON",
            grantCalls.none { it.size >= 4 && it[3] == "enabled_accessibility_services" },
        )

        grantCalls.clear()
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("a11y_on_demand", false).commit()
        Setup.grantAll(app)
        assertTrue(
            "grantAll MUST enable accessibility when on-demand is OFF",
            grantCalls.any { it.size >= 4 && it[1] == "put" && it[3] == "enabled_accessibility_services" },
        )
    }

    // ── #71 real-device freeze & race regressions ──────────────────────────

    @Test
    fun ensureEnabledDoesNotFastReturnWhileDisabledPendingUnbindAndBacksOffPerGeneration() {
        val calls = mutableListOf<List<String>>()
        var connected = true
        var needed = false
        var gen = 1L
        var mono = 10_000L

        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { connected }
        A11yOnDemand.neededCheck = { needed }
        A11yOnDemand.displayGenProvider = { gen }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }
        A11yOnDemand.setEnabled(app, true)

        // 1) disableIfIdle wrote removal, setting disabledPendingUnbind = true, while system onUnbind hasn't fired yet (connected == true).
        calls.clear()
        assertTrue(A11yOnDemand.disableIfIdle(app, "idle_before_rebind"))
        assertTrue(calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") })

        // New action arrives BEFORE onUnbind fires: connectedCheck() is still true, but ensureEnabled MUST re-write settings!
        calls.clear()
        needed = true
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("null") else okRes()
        }
        assertTrue(A11yOnDemand.ensureEnabled(app, "re_enable_before_unbind", waitMs = 20L))
        assertTrue(
            "ensureEnabled must re-write enabled_accessibility_services while disabledPendingUnbind is true",
            calls.any { it == listOf("settings", "put", "secure", "enabled_accessibility_services", ownFull) },
        )

        // After re-enable cleared disabledPendingUnbind (or after onServiceUnbound/onServiceConnected), fast-return works again.
        calls.clear()
        assertTrue(A11yOnDemand.ensureEnabled(app, "fast_return_after_reenable", waitMs = 20L))
        assertTrue("Expected zero shell calls on fast-return", calls.isEmpty())

        // Verify onServiceUnbound also clears disabledPendingUnbind.
        needed = false
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "idle_before_unbind_cb"))
        A11yOnDemand.onServiceUnbound()
        calls.clear()
        needed = true
        assertTrue(A11yOnDemand.ensureEnabled(app, "fast_return_after_unbind_cb", waitMs = 20L))
        assertTrue(calls.isEmpty())

        // 2) Per-generation bind timeout backoff: when bind times out, same-gen calls within 10s skip shell writes.
        connected = false
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("null") else okRes()
        }
        Clock.withSourcesForTest(mono = { mono }, wall = { 1_700_000_000_000L }) {
            calls.clear()
            assertFalse(A11yOnDemand.ensureEnabled(app, "step_1_timeout", waitMs = 5L))
            assertTrue("First attempt should have written settings", calls.isNotEmpty())

            // Same generation, 2s later -> backed off immediately with ZERO shell calls.
            calls.clear()
            mono += 2_000L
            assertFalse(A11yOnDemand.ensureEnabled(app, "step_2_backed_off", waitMs = 500L))
            assertTrue("Same-gen call inside 10s backoff must make zero shell calls", calls.isEmpty())

            // Display generation bumps -> backoff is bypassed immediately.
            gen = 2L
            assertFalse(A11yOnDemand.ensureEnabled(app, "new_gen_retries", waitMs = 5L))
            assertTrue("New display generation must retry immediately", calls.isNotEmpty())

            // Same gen 2, inside backoff -> skipped.
            calls.clear()
            mono += 5_000L
            assertFalse(A11yOnDemand.ensureEnabled(app, "gen2_backed_off", waitMs = 500L))
            assertTrue(calls.isEmpty())

            // Advance past 10s backoff -> retries again.
            mono += 5_000L
            assertFalse(A11yOnDemand.ensureEnabled(app, "after_backoff_window", waitMs = 5L))
            assertTrue("Call after 10s backoff window must retry", calls.isNotEmpty())

            // onServiceConnected clears backoff immediately.
            calls.clear()
            A11yOnDemand.onServiceConnected()
            assertFalse(A11yOnDemand.ensureEnabled(app, "after_connected_cb", waitMs = 5L))
            assertTrue("onServiceConnected must clear timeout backoff", calls.isNotEmpty())
        }
    }

    @Test
    fun cleanupStaleOnStartAsyncCoalescesConcurrentCalls() {
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.neededCheck = { false }
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("a11y_on_demand", true).commit()

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workersSpawned = AtomicInteger(0)
        val threads = mutableListOf<Thread>()
        A11yOnDemand.asyncRunner = { name, block ->
            workersSpawned.incrementAndGet()
            val t = Thread(block, name).apply { isDaemon = true; start() }
            synchronized(threads) { threads += t }
        }
        A11yOnDemand.shellRunner = { argv, _ ->
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                okRes("null")
            } else okRes("0")
        }

        A11yOnDemand.cleanupStaleOnStartAsync(app, "first", waitPrivMs = 50L)
        assertTrue(started.await(2, TimeUnit.SECONDS))
        A11yOnDemand.cleanupStaleOnStartAsync(app, "second_coalesced", waitPrivMs = 50L)
        A11yOnDemand.cleanupStaleOnStartAsync(app, "third_coalesced", waitPrivMs = 50L)
        assertEquals("Concurrent startup recoveries must coalesce into 1 worker", 1, workersSpawned.get())

        release.countDown()
        synchronized(threads) { threads.toList() }.forEach { it.join(3_000) }

        // After first finishes, recoveryInFlight is cleared so a subsequent recovery can run.
        A11yOnDemand.cleanupStaleOnStartAsync(app, "after_finish", waitPrivMs = 50L)
        synchronized(threads) { threads.toList() }.forEach { it.join(3_000) }
        assertEquals("Subsequent recovery after completion must run", 2, workersSpawned.get())

        // If waitPrivMs expires while privilege is still not ready, mark pendingDisableCleanup for later recovery flush.
        A11yOnDemand.privilegeReady = { false }
        A11yOnDemand.cleanupStaleOnStartAsync(app, "priv_timeout", waitPrivMs = 10L)
        synchronized(threads) { threads.toList() }.forEach { it.join(3_000) }
        assertTrue("Expired startup recovery wait must set pendingDisableCleanup", A11yOnDemand.hasPendingDisableCleanupForTest())
    }

    @Test
    fun postNotConnectedDoneRestoresIdleAndPrivilegedRecoveryFlushesPendingDisableCleanup() {
        val calls = mutableListOf<List<String>>()
        A11yOnDemand.neededCheck = { BackgroundOperation.isAccessibilityNeeded() }
        A11yOnDemand.privilegeReady = { false }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownFull) else okRes()
        }
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("a11y_on_demand", true).commit()

        // 1) Negative guard: onTaskFinished("s1") MUST NOT flip idle=true while another owner ("other-sess") has an active turn.
        BackgroundOperation.liveDisplayOverrideForTest = true
        BackgroundOperation.onTaskStarted("other-sess")
        BackgroundOperation.updateStateForTest { it.copy(enabled = true, ownerSessionId = "other-sess", idle = false, takeoverSessionId = null) }
        BackgroundOperation.onTaskFinished("s1")
        assertFalse("onTaskFinished(s1) must NOT prematurely flip idle=true while other-sess turn is active", BackgroundOperation.state.value.idle)
        assertTrue(BackgroundOperation.isAccessibilityNeeded())

        // End other-sess turn, then simulate post-NOT_CONNECTED `done`: display is gone (liveDisplayOverrideForTest = false),
        // ownerSessionId differs, idle was stuck false, and privilege is momentarily NOT ready.
        BackgroundOperation.liveDisplayOverrideForTest = false
        BackgroundOperation.onTaskFinished("other-sess")
        BackgroundOperation.updateStateForTest { it.copy(enabled = true, ownerSessionId = "other-sess", idle = false, takeoverSessionId = null) }
        BackgroundOperation.onTaskFinished("s1")

        assertTrue("onTaskFinished must restore idle=true even when display is gone or owner differs", BackgroundOperation.state.value.idle)
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertTrue("Failed/unprivileged idle disable must set pendingDisableCleanup", A11yOnDemand.hasPendingDisableCleanupForTest())
        assertTrue("No shell calls while privilege is down", calls.isEmpty())

        // 2) Privilege recovers -> Privileged.recompute() triggers A11yOnDemand.flushPendingDisableAsync automatically.
        A11yOnDemand.privilegeReady = { Privileged.isReady() }
        makeRootReady()
        assertFalse("Pending disable cleanup must be cleared after privilege recovery flush", A11yOnDemand.hasPendingDisableCleanupForTest())
        assertTrue(
            "Expected settings delete after privilege recovery",
            calls.any { it == listOf("settings", "delete", "secure", "enabled_accessibility_services") },
        )
        assertTrue(
            "Expected accessibility_enabled=0 after privilege recovery",
            calls.any { it == listOf("settings", "put", "secure", "accessibility_enabled", "0") },
        )
    }

    @Test
    fun serviceControlShouldProceedAfterA11yCleanupGuardsToctou() {
        val gen = ServiceControl.currentSleepGenForTest()
        assertTrue(ServiceControl.shouldProceedAfterA11yCleanup(gen, ServiceControl.State.HIDDEN, alive = false, a11yNeeded = false))
        assertFalse("Must abort sleep when a11y became needed during cleanup", ServiceControl.shouldProceedAfterA11yCleanup(gen, ServiceControl.State.HIDDEN, alive = false, a11yNeeded = true))
        assertFalse("Must abort sleep when HostService came alive", ServiceControl.shouldProceedAfterA11yCleanup(gen, ServiceControl.State.HIDDEN, alive = true, a11yNeeded = false))
        assertFalse("Must abort sleep when mode changed to ON", ServiceControl.shouldProceedAfterA11yCleanup(gen, ServiceControl.State.ON, alive = false, a11yNeeded = false))
        assertFalse("Must abort sleep when sleepGen advanced", ServiceControl.shouldProceedAfterA11yCleanup(gen + 1L, ServiceControl.State.HIDDEN, alive = false, a11yNeeded = false))
    }

    @Test
    fun interleavedLookActAndKeysKeepA11yEnabledUntilDone() {
        var currentList = "null"
        var connected = false
        val enableCalls = AtomicInteger(0)
        val disableCalls = AtomicInteger(0)

        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { connected }
        A11yOnDemand.neededCheck = { BackgroundOperation.isAccessibilityNeeded() }
        A11yOnDemand.shellRunner = { argv, _ ->
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes(currentList)
                argv.contentEquals(AccessibilityServicesList.getEnabledFlagCommand()) -> okRes(if (connected) "1" else "0")
                argv[0] == "settings" && argv[1] == "put" && argv[3] == "enabled_accessibility_services" -> {
                    currentList = argv[4]
                    if (ownFull in currentList) enableCalls.incrementAndGet()
                    okRes()
                }
                argv[0] == "settings" && argv[1] == "put" && argv[3] == "accessibility_enabled" && argv[4] == "1" -> {
                    connected = true
                    A11yOnDemand.onServiceConnected()
                    okRes()
                }
                argv[0] == "settings" && argv[1] == "delete" && argv[3] == "enabled_accessibility_services" -> {
                    currentList = "null"
                    disableCalls.incrementAndGet()
                    okRes()
                }
                argv[0] == "settings" && argv[1] == "put" && argv[3] == "accessibility_enabled" && argv[4] == "0" -> {
                    connected = false
                    A11yOnDemand.onServiceUnbound()
                    okRes()
                }
                else -> okRes()
            }
        }

        // Start session with live virtual display and active turn.
        BackgroundOperation.liveDisplayOverrideForTest = true
        BackgroundOperation.onTaskStarted("s1")
        BackgroundOperation.updateStateForTest { it.copy(enabled = true, ownerSessionId = "s1", idle = false, takeoverSessionId = null) }
        A11yOnDemand.setEnabled(app, true)

        assertTrue(A11yOnDemand.ensureEnabled(app, "display_created", waitMs = 50L))
        assertEquals(1, enableCalls.get())
        assertEquals(0, disableCalls.get())

        // Interleave passive look reads, act steps, and repeated key enter / ctrl+a actions throughout the session.
        repeat(5) { idx ->
            BackgroundOperation.finishPassiveRead("observer-$idx")
            assertTrue("Turn s1 must remain active after observer look #$idx", BackgroundOperation.isAccessibilityNeeded())
            assertTrue(A11yOnDemand.ensureEnabled(app, "act_step_$idx", waitMs = 50L))
            assertTrue(A11yOnDemand.ensureEnabled(app, "key_ctrl_a_$idx", waitMs = 50L))
            assertTrue(A11yOnDemand.ensureEnabled(app, "key_enter_$idx", waitMs = 50L))
            assertEquals("A11y must only be enabled once across entire chain", 1, enableCalls.get())
            assertEquals("A11y must never be disabled mid-session", 0, disableCalls.get())
        }

        // Session ends (`done` -> onTaskFinished while virtual display is STILL live):
        // onTaskFinished("s1") must flip idle=true and disable a11y strictly once even before display teardown!
        BackgroundOperation.onTaskFinished("s1")
        assertTrue("onTaskFinished(s1) must flip idle=true even while display is still live", BackgroundOperation.state.value.idle)
        assertFalse(BackgroundOperation.isAccessibilityNeeded())
        assertEquals(1, enableCalls.get())
        assertEquals("A11y must disable exactly once after done", 1, disableCalls.get())

        BackgroundOperation.liveDisplayOverrideForTest = false
    }
}
