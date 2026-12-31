package com.kilon.agentvscreen.core

import android.graphics.Rect
import android.os.Binder
import android.view.accessibility.AccessibilityNodeInfo
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.api.ApiConfig
import com.kilon.agentvscreen.api.ApiServer
import com.kilon.agentvscreen.cmd.attachStepProgressIfMulti
import com.kilon.agentvscreen.cmd.buildStepProgress
import com.kilon.agentvscreen.cmd.runWithSingleReconnect
import com.kilon.agentvscreen.cmd.shouldAttemptInChainReconnect
import com.kilon.agentvscreen.cmd.shouldPreferA11yTap
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.Audit
import com.kilon.agentvscreen.host.HostService
import com.kilon.agentvscreen.host.Privileged
import com.kilon.agentvscreen.host.RootBackend
import com.kilon.agentvscreen.host.VScreenAccessibilityService
import org.json.JSONObject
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Regression tests for the POCO F5 Root-mode real-device freeze & Gate recovery fixes:
 * - [VScreenRemoteDisplay.timed] stuckSince clearing on late completion & Gate/exec lane isolation
 * - [VScreenShell.again] non-retry on failure/timeout (prevents double-Enter)
 * - [ApiServer.reachable] strict Gate Binder status check (never falls through to raw TCP)
 * - [Gate.ensureAwake] fallback WakeReceiver broadcast & `beat_stale` in statusJson
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RemoteDisplayAndGateRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        AppLogger.init(app)
        I18n.init(app)
        ApiConfig.init(app)
        Privileged.init(app)
        BackgroundOperation.init(app)
        BackgroundOperation.updateStateForTest { it.copy(userStopped = false, takeoverSessionId = null) }
        VScreenRemoteDisplay.resetStuckForTest()
        VScreenRemoteDisplay.stalledKeyAbortHookForTest = null
        VScreenTyping.a11yKeyTestHook = null
        VScreenTyping.nodeRootsProviderForTest = null
        VScreenTyping.focusedNodeProviderForTest = null
        VScreenTyping.snapshotProviderForTest = null
        VScreenTyping.a11yRetrySleepMs = 150L
        VScreenTyping.a11yClickSettleMs = 250L
        VScreenTyping.a11yFocusSettleMs = 80L
        VScreenAwake.keyguardLockedFn = null
        VScreenAccessibilityService.setInstanceForTest(null)
        VScreenAccessibilityService.nodeDisplayIdOverrideForTest = null
        VScreenAccessibilityService.performActionOverrideForTest = null
        RootBackend.resetForTest(clearAppCtx = true)
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
        HostService.setAliveForTest(false)
    }

    @After
    fun tearDown() {
        VScreenRemoteDisplay.resetStuckForTest()
        VScreenRemoteDisplay.stalledKeyAbortHookForTest = null
        VScreenTyping.a11yKeyTestHook = null
        VScreenTyping.nodeRootsProviderForTest = null
        VScreenTyping.focusedNodeProviderForTest = null
        VScreenTyping.snapshotProviderForTest = null
        VScreenTyping.a11yRetrySleepMs = 150L
        VScreenTyping.a11yClickSettleMs = 250L
        VScreenTyping.a11yFocusSettleMs = 80L
        VScreenAwake.keyguardLockedFn = null
        VScreenAccessibilityService.setInstanceForTest(null)
        VScreenAccessibilityService.nodeDisplayIdOverrideForTest = null
        VScreenAccessibilityService.performActionOverrideForTest = null
        RootBackend.resetForTest(clearAppCtx = true)
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
        HostService.setAliveForTest(false)
    }

    private fun freePort(): Int = ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", 0)); it.localPort }

    // ── 1. VScreenRemoteDisplay.stuckSince clearing & pool/lane isolation ──

    @Test
    fun timedStuckSinceClearsWhenLateWorkerFinishesEvenAfterSchedulingDelay() {
        val mono = AtomicLong(1_000L)
        val workerEntered = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val workerDone = CountDownLatch(1)

        Clock.withSourcesForTest(mono = { mono.get() }, wall = { 1_700_000_000_000L }) {
            // Trigger a 40ms timeout on the normal call lane; worker advances clock by 5ms on entry
            // (reproducing the old t0 > start scheduling race that permanently latched stuckSince).
            try {
                VScreenRemoteDisplay.timed("slow-binder", extraMs = -(VScreenRemoteDisplay.CALL_TIMEOUT_MS - 40L)) {
                    mono.addAndGet(5L)
                    workerEntered.countDown()
                    try {
                        releaseWorker.await(5, TimeUnit.SECONDS)
                    } finally {
                        workerDone.countDown()
                    }
                    "late-ok"
                }
                fail("Expected ServiceFault on timeout")
            } catch (_: ServiceFault) {
                // expected
            }

            assertTrue("Worker must have started", workerEntered.await(2, TimeUnit.SECONDS))
            assertTrue("stuckSince must be latched while timed-out worker is still running", VScreenRemoteDisplay.isStuckForTest())

            // Advance monotonic clock past CALL_TIMEOUT_MS: normal calls must fail fast while worker is stuck.
            mono.addAndGet(VScreenRemoteDisplay.CALL_TIMEOUT_MS + 1_000L)
            try {
                VScreenRemoteDisplay.timed("blocked-while-stuck") { "should-not-run" }
                fail("Expected fast-fail ServiceFault while stuck")
            } catch (_: ServiceFault) {
                // expected
            }

            // Release the late worker: stuckSince MUST clear cleanly!
            releaseWorker.countDown()
            assertTrue(workerDone.await(3, TimeUnit.SECONDS))
            // Give worker's finally block a brief moment to release stuckLock.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (VScreenRemoteDisplay.isStuckForTest() && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse("stuckSince must clear once timed-out worker completes", VScreenRemoteDisplay.isStuckForTest())

            assertEquals("recovered", VScreenRemoteDisplay.timed("after-recovery") { "recovered" })
        }
    }

    @Test
    fun timedGateLaneAndIsolateStuckBypassStuckLatchAndNeverTripIt() {
        val mono = AtomicLong(5_000L)
        val stuckEntered = CountDownLatch(1)
        val releaseStuck = CountDownLatch(1)
        val stuckDone = CountDownLatch(1)

        Clock.withSourcesForTest(mono = { mono.get() }, wall = { 1_700_000_000_000L }) {
            // 1) Wedge the normal Binder lane past CALL_TIMEOUT_MS.
            try {
                VScreenRemoteDisplay.timed("wedged-normal", extraMs = -(VScreenRemoteDisplay.CALL_TIMEOUT_MS - 40L)) {
                    stuckEntered.countDown()
                    try {
                        releaseStuck.await(5, TimeUnit.SECONDS)
                    } finally {
                        stuckDone.countDown()
                    }
                }
                fail("Expected ServiceFault")
            } catch (_: ServiceFault) {
                // expected
            }
            assertTrue(stuckEntered.await(2, TimeUnit.SECONDS))
            assertTrue(VScreenRemoteDisplay.isStuckForTest())
            mono.addAndGet(VScreenRemoteDisplay.CALL_TIMEOUT_MS + 2_000L)

            // Gate lane (gateBeat/gateStatus) and exec lane (isolateStuck=true) MUST still succeed immediately!
            assertEquals(
                "beat-ok",
                VScreenRemoteDisplay.timed("gate-beat", controlMs = 1_500L, gateLane = true) { "beat-ok" },
            )
            assertEquals(
                "exec-ok",
                VScreenRemoteDisplay.timed("exec-settings", isolateStuck = true) { "exec-ok" },
            )

            // Release wedged normal worker and wait for latch clear.
            releaseStuck.countDown()
            assertTrue(stuckDone.await(3, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (VScreenRemoteDisplay.isStuckForTest() && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse(VScreenRemoteDisplay.isStuckForTest())

            // 2) A timed-out exec (isolateStuck = true) must NEVER trip stuckSince or block normal/Gate calls.
            val execEntered = CountDownLatch(1)
            val releaseExec = CountDownLatch(1)
            val execDone = CountDownLatch(1)
            try {
                VScreenRemoteDisplay.timed(
                    "slow-exec",
                    extraMs = -(VScreenRemoteDisplay.CALL_TIMEOUT_MS - 40L),
                    isolateStuck = true,
                ) {
                    execEntered.countDown()
                    try {
                        releaseExec.await(5, TimeUnit.SECONDS)
                    } finally {
                        execDone.countDown()
                    }
                }
                fail("Expected ServiceFault on isolated exec timeout")
            } catch (_: ServiceFault) {
                // expected
            }
            try {
                assertTrue(execEntered.await(2, TimeUnit.SECONDS))
                assertFalse("Isolated exec timeout must NEVER latch stuckSince", VScreenRemoteDisplay.isStuckForTest())
                mono.addAndGet(VScreenRemoteDisplay.CALL_TIMEOUT_MS + 2_000L)
                assertEquals("normal-still-ok", VScreenRemoteDisplay.timed("normal-call") { "normal-still-ok" })
                assertEquals("gate-still-ok", VScreenRemoteDisplay.timed("gate-beat", controlMs = 1_500L, gateLane = true) { "gate-still-ok" })
            } finally {
                releaseExec.countDown()
                assertTrue(execDone.await(3, TimeUnit.SECONDS))
            }
        }
    }

    // ── 2. VScreenShell.again(): retry ONLY explicit false, NEVER timeout/failure ──

    @Test
    fun vscreenShellAgainRetriesOnlyExplicitFalseNeverFailureOrTimeout() {
        val okCalls = AtomicInteger(0)
        val okRes = VScreenShell.again {
            okCalls.incrementAndGet()
            Result.success(true)
        }
        assertEquals(Result.success(true), okRes)
        assertEquals(1, okCalls.get())

        val falseCalls = AtomicInteger(0)
        val retryRes = VScreenShell.again {
            if (falseCalls.incrementAndGet() == 1) Result.success(false) else Result.success(true)
        }
        assertEquals(Result.success(true), retryRes)
        assertEquals("Explicit Result.success(false) must retry once", 2, falseCalls.get())

        val failCalls = AtomicInteger(0)
        val timeoutErr = TimeoutException("inject timed out")
        val failRes = VScreenShell.again {
            failCalls.incrementAndGet()
            Result.failure(timeoutErr)
        }
        assertTrue(failRes.isFailure)
        assertEquals("Result.failure/timeout must NEVER retry (prevents double-Enter)", 1, failCalls.get())
    }

    // ── 3. ApiServer.reachable(): strict Gate Binder check, no TCP fallthrough ──

    @Test
    fun apiServerReachableUsesGateBinderStatusAndDetectsDetachedDirectMode() {
        val srv = ApiServer(app)
        val ss = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        try {
            val port = ss.localPort
            srv.setGateStateForTest(ss, port, viaGate = true)
            HostService.setAliveForTest(true)

            // Even with a real listening ServerSocket on 127.0.0.1:port, usingGate=true MUST NOT fall through to TCP:
            srv.gateStatusProbeForTest = { null }
            assertFalse("null gateStatus must return false without TCP fallthrough", srv.reachable())

            srv.gateStatusProbeForTest = { """{"port":$port,"beat_stale":true}""" }
            assertFalse("stale Gate heartbeat while HostService is alive must return false", srv.reachable())

            // When HostService is asleep (!isAlive), expected stale beat must NOT churn/rebind on resume:
            HostService.setAliveForTest(false)
            assertTrue("stale Gate heartbeat while HostService is asleep should remain reachable", srv.reachable())
            HostService.setAliveForTest(true)

            srv.gateStatusProbeForTest = { """{"port":${port + 1},"beat_stale":false}""" }
            assertFalse("mismatched Gate port must return false", srv.reachable())

            srv.gateStatusProbeForTest = { """{"port":$port,"beat_stale":false}""" }
            assertTrue("matching Gate port with fresh beat must return true", srv.reachable())

            // Detached from Gate (usingGate=false) while Privileged is READY -> must report unreachable to trigger Gate re-attach.
            srv.gateStatusProbeForTest = null
            srv.setGateStateForTest(ss, port, viaGate = false)
            RootBackend.onBinder(Binder(), 2000, VScreenDisplayService.PROTOCOL)
            Privileged.setViaForTest(Privileged.Via.ROOT)
            assertTrue(Privileged.isReady())
            assertFalse("Direct socket while Privileged is ready must return false so heal() re-attaches via Gate", srv.reachable())

            // Unprivileged direct mode -> loopback TCP probe returns true.
            RootBackend.setPhaseForTest(RootBackend.Phase.DENIED)
            assertFalse(Privileged.isReady())
            assertTrue("Unprivileged direct socket should be reachable via loopback TCP", srv.reachable())
        } finally {
            srv.gateStatusProbeForTest = null
            srv.setGateStateForTest(null, 0, viaGate = false)
            runCatching { ss.close() }
        }
    }

    // ── 4. Gate.ensureAwake(): fallback WakeReceiver broadcast & beat_stale JSON ──

    @Test
    fun gateEnsureAwakeSendsFallbackBroadcastOnStartFailureOrDelayAndReportsBeatStale() {
        // Case A: start-foreground-service fails (rc=1) -> immediate fallback WakeReceiver broadcast.
        run {
            val now = AtomicLong(1_000L)
            val cmds = Collections.synchronizedList(ArrayList<List<String>>())
            lateinit var gate: Gate
            gate = Gate(
                service = null,
                clock = { now.get() },
                shell = { argv, _ ->
                    cmds += argv
                    when (argv.getOrNull(1)) {
                        "start-foreground-service" -> 1
                        "broadcast" -> { gate.beat(); 0 }
                        else -> 0
                    }
                },
                sleepFn = { ms -> now.addAndGet(ms) },
                startWatchThread = false,
            )
            try {
                assertTrue(gate.start(freePort(), 18775, "com.kilon.agentvscreen", "com.kilon.agentvscreen", 34) > 0)
                assertFalse(gate.statusJson().getBoolean("beat_stale"))
                now.addAndGet(Gate.BEAT_STALE_MS + 100L)
                assertTrue(gate.statusJson().getBoolean("beat_stale"))

                assertTrue("Fallback broadcast beat must succeed wake", gate.ensureAwake())
                assertFalse(gate.statusJson().getBoolean("beat_stale"))
                assertTrue(
                    "Expected fallback WakeReceiver broadcast after start-foreground-service failure",
                    cmds.any { it == listOf("am", "broadcast", "-a", "com.kilon.agentvscreen.WAKE", "-n", "com.kilon.agentvscreen/com.kilon.agentvscreen.host.WakeReceiver") },
                )
            } finally {
                gate.stop()
            }
        }

        // Case B: start-foreground-service returns 0, but no beat arrives -> fallback broadcast sent at FALLBACK_WAKE_AFTER_MS.
        run {
            val now = AtomicLong(1_000L)
            val cmds = Collections.synchronizedList(ArrayList<List<String>>())
            lateinit var gate: Gate
            gate = Gate(
                service = null,
                clock = { now.get() },
                shell = { argv, _ ->
                    cmds += argv
                    if (argv.getOrNull(1) == "broadcast") gate.beat()
                    0
                },
                sleepFn = { ms -> now.addAndGet(ms) },
                startWatchThread = false,
            )
            try {
                assertTrue(gate.start(freePort(), 18775, "com.kilon.agentvscreen", "com.kilon.agentvscreen", 34) > 0)
                now.addAndGet(Gate.BEAT_STALE_MS + 100L)
                assertTrue("Delayed fallback broadcast beat must succeed wake", gate.ensureAwake())
                assertEquals(
                    1,
                    cmds.count { it == listOf("am", "broadcast", "-a", "com.kilon.agentvscreen.WAKE", "-n", "com.kilon.agentvscreen/com.kilon.agentvscreen.host.WakeReceiver") },
                )
            } finally {
                gate.stop()
            }
        }

        // Case C: start-foreground-service returns 0 and beat arrives quickly -> NO fallback broadcast sent.
        run {
            val now = AtomicLong(1_000L)
            val cmds = Collections.synchronizedList(ArrayList<List<String>>())
            lateinit var gate: Gate
            gate = Gate(
                service = null,
                clock = { now.get() },
                shell = { argv, _ -> cmds += argv; 0 },
                sleepFn = { ms -> now.addAndGet(ms); gate.beat() },
                startWatchThread = false,
            )
            try {
                assertTrue(gate.start(freePort(), 18775, "com.kilon.agentvscreen", "com.kilon.agentvscreen", 34) > 0)
                now.addAndGet(Gate.BEAT_STALE_MS + 100L)
                assertTrue(gate.ensureAwake())
                assertTrue(
                    "Fast wake must NOT send fallback broadcast",
                    cmds.none { it.getOrNull(1) == "broadcast" },
                )
            } finally {
                gate.stop()
            }
        }
    }

    // ── 5. VScreenRemoteDisplay keyLane isolation & key/combo/text timeout budgets ──

    @Test
    fun keyLaneUsesDedicatedPoolNeverTripsStuckLatchAndEnforcesBudgetBounds() {
        assertEquals(6_000L, VScreenRemoteDisplay.INJECT_KEY_EXTRA_MS)
        assertEquals(16_000L, VScreenRemoteDisplay.injectComboExtraMs(0))
        assertEquals(16_000L, VScreenRemoteDisplay.injectComboExtraMs(1))
        assertEquals(26_000L, VScreenRemoteDisplay.injectComboExtraMs(2))
        assertEquals(26_000L, VScreenRemoteDisplay.injectComboExtraMs(5))
        assertEquals(5_000L, VScreenRemoteDisplay.injectTextExtraMs(0))
        assertEquals(10_000L, VScreenRemoteDisplay.injectTextExtraMs(20))
        assertEquals(20_000L, VScreenRemoteDisplay.injectTextExtraMs(60))
        assertEquals(20_000L, VScreenRemoteDisplay.injectTextExtraMs(200))

        val mono = AtomicLong(2_000L)
        Clock.withSourcesForTest(mono = { mono.get() }, wall = { 1_700_000_000_000L }) {
            // 1) keyLane call with INJECT_KEY_EXTRA_MS runs on dedicated vscreen-key pool and survives > CALL_TIMEOUT_MS mono time.
            var workerThreadName = ""
            val keyRes = VScreenRemoteDisplay.timed(
                "slow-key-enter",
                extraMs = VScreenRemoteDisplay.INJECT_KEY_EXTRA_MS,
                keyLane = true,
            ) {
                workerThreadName = Thread.currentThread().name
                mono.addAndGet(VScreenRemoteDisplay.CALL_TIMEOUT_MS + 1_500L)
                "key-ok"
            }
            assertEquals("key-ok", keyRes)
            assertEquals("vscreen-key", workerThreadName)
            assertFalse(VScreenRemoteDisplay.isStuckForTest())

            // 2) A timed-out keyLane call MUST NOT latch stuckSince, and normal-lane calls must keep succeeding immediately.
            val keyEntered = CountDownLatch(1)
            val releaseKey = CountDownLatch(1)
            val keyDone = CountDownLatch(1)
            try {
                VScreenRemoteDisplay.timed(
                    "wedged-key-combo",
                    extraMs = -(VScreenRemoteDisplay.CALL_TIMEOUT_MS - 40L),
                    keyLane = true,
                ) {
                    keyEntered.countDown()
                    try {
                        releaseKey.await(5, TimeUnit.SECONDS)
                    } finally {
                        keyDone.countDown()
                    }
                }
                fail("Expected ServiceFault on keyLane timeout")
            } catch (_: ServiceFault) {
                // expected
            }
            try {
                assertTrue(keyEntered.await(2, TimeUnit.SECONDS))
                assertFalse("keyLane timeout must NEVER latch stuckSince", VScreenRemoteDisplay.isStuckForTest())
                mono.addAndGet(VScreenRemoteDisplay.CALL_TIMEOUT_MS + 2_000L)
                assertEquals("normal-ok", VScreenRemoteDisplay.timed("follow-up-act") { "normal-ok" })
            } finally {
                releaseKey.countDown()
                assertTrue(keyDone.await(3, TimeUnit.SECONDS))
            }

            // 3) Saturating all 4 keyPool threads (MAX_KEY_THREADS = 4) fails a 5th keyLane call immediately
            //    with ServiceFault (RejectedExecutionException) WITHOUT latching stuckSince or blocking normal/gate lanes.
            val satEntered = CountDownLatch(4)
            val satRelease = CountDownLatch(1)
            val satDone = CountDownLatch(4)
            val holders = List(4) { idx ->
                Thread({
                    runCatching {
                        VScreenRemoteDisplay.timed("sat-key-$idx", keyLane = true) {
                            satEntered.countDown()
                            try {
                                satRelease.await(5, TimeUnit.SECONDS)
                            } finally {
                                satDone.countDown()
                            }
                        }
                    }
                }, "test-sat-key-$idx").apply { isDaemon = true; start() }
            }
            try {
                assertTrue("All 4 keyPool workers must be active", satEntered.await(3, TimeUnit.SECONDS))
                try {
                    VScreenRemoteDisplay.timed("overflow-key-5", keyLane = true) { "should-not-run" }
                    fail("Expected ServiceFault on keyPool saturation")
                } catch (_: ServiceFault) {
                    // expected
                }
                assertFalse("keyPool saturation must NEVER latch stuckSince", VScreenRemoteDisplay.isStuckForTest())
                assertEquals("normal-during-key-sat", VScreenRemoteDisplay.timed("normal-sat") { "normal-during-key-sat" })
                assertEquals("gate-during-key-sat", VScreenRemoteDisplay.timed("gate-sat", controlMs = 1_500L, gateLane = true) { "gate-during-key-sat" })
            } finally {
                satRelease.countDown()
                assertTrue(satDone.await(3, TimeUnit.SECONDS))
                holders.forEach { it.join(2_000) }
            }
        }
    }

    // ── 6. VScreenTyping.tryA11yKey & VScreenAccessibilityService.imeEnterNode ──

    @Test
    fun tryA11yKeyAndImeEnterNodeHonorDisplayAndPackageGuards() {
        Audit.init(app)
        // 1) Refuses displayId <= 0 and unsupported keys.
        assertFalse(VScreenTyping.tryA11yKey(0, "enter"))
        assertFalse(VScreenTyping.tryA11yKey(-1, "ctrl+a"))
        assertFalse(VScreenTyping.tryA11yKey(2, "back"))
        assertFalse(VScreenTyping.tryA11yKey(2, "tab"))

        // 2) Disconnected a11y service cleanly falls back to false for all supported keys.
        for (k in listOf("enter", "return", "numpad_enter", "ctrl+a", "control+a", " ENTER ", " CTRL+A ")) {
            assertFalse("Disconnected a11y must fall back for $k", VScreenTyping.tryA11yKey(2, k))
        }

        // 3) Live Robolectric VScreenAccessibilityService + focused editable node (NO a11yKeyTestHook bypass):
        val svc = Robolectric.buildService(VScreenAccessibilityService::class.java).get()
        VScreenAccessibilityService.setInstanceForTest(svc)

        var acceptAction = true
        val performed = AtomicInteger(0)
        var lastActionId = -1
        var lastSelStart = -1
        var lastSelEnd = -1
        VScreenAccessibilityService.performActionOverrideForTest = { _, actionId, args ->
            performed.incrementAndGet()
            lastActionId = actionId
            if (args != null) {
                lastSelStart = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1)
                lastSelEnd = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1)
            }
            acceptAction
        }

        val virtualNode = AccessibilityNodeInfo.obtain()
        val display0Node = AccessibilityNodeInfo.obtain()
        val ownPkgNode = AccessibilityNodeInfo.obtain()
        val emptyNode = AccessibilityNodeInfo.obtain()
        val hintOnlyNode = AccessibilityNodeInfo.obtain()
        try {
            virtualNode.packageName = "com.microsoft.bing"
            virtualNode.text = "bing rewards"
            virtualNode.isFocused = true
            display0Node.packageName = "com.microsoft.bing"
            display0Node.text = "secret"
            display0Node.isFocused = true
            ownPkgNode.packageName = BuildConfig.APPLICATION_ID
            ownPkgNode.text = "own"
            ownPkgNode.isFocused = true
            emptyNode.packageName = "com.microsoft.bing"
            emptyNode.text = ""
            emptyNode.isFocused = true
            hintOnlyNode.packageName = "com.microsoft.bing"
            hintOnlyNode.text = "Search"
            hintOnlyNode.hintText = "Search"
            hintOnlyNode.isFocused = true

            VScreenAccessibilityService.nodeDisplayIdOverrideForTest = { n ->
                if (n === display0Node) 0 else 2
            }
            VScreenTyping.nodeRootsProviderForTest = { listOf(virtualNode) }
            var currentFocused: AccessibilityNodeInfo? = virtualNode
            VScreenTyping.focusedNodeProviderForTest = { _, _ -> currentFocused }

            // (a) enter / return / numpad_enter execute ACTION_IME_ENTER through tryA11yKey.
            for (k in listOf("enter", "RETURN", " numpad_enter ")) {
                val before = performed.get()
                assertTrue("Expected tryA11yKey($k) to succeed via ACTION_IME_ENTER", VScreenTyping.tryA11yKey(2, k))
                assertEquals(before + 1, performed.get())
                assertEquals(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id, lastActionId)
            }
            // Rejected ACTION_IME_ENTER falls back to false.
            acceptAction = false
            assertFalse("Rejected ACTION_IME_ENTER must return false", VScreenTyping.tryA11yKey(2, "enter"))
            acceptAction = true

            // (b) ctrl+a / control+a with non-empty text calls ACTION_SET_SELECTION(0, len).
            val beforeSel = performed.get()
            assertTrue(VScreenTyping.tryA11yKey(2, "ctrl+a"))
            assertEquals(beforeSel + 1, performed.get())
            assertEquals(AccessibilityNodeInfo.ACTION_SET_SELECTION, lastActionId)
            assertEquals(0, lastSelStart)
            assertEquals("bing rewards".length, lastSelEnd)

            assertTrue(VScreenTyping.tryA11yKey(2, "control+a"))
            acceptAction = false
            assertFalse("Rejected ACTION_SET_SELECTION must return false", VScreenTyping.tryA11yKey(2, "ctrl+a"))
            acceptAction = true

            // (c) ctrl+a on empty / null / hint-only box MUST return false (never fabricated true via verifyNodeForAction!).
            val countBeforeEmpty = performed.get()
            currentFocused = emptyNode
            assertFalse("Empty text box must return false so KeyEvent fallback runs", VScreenTyping.tryA11yKey(2, "ctrl+a"))
            emptyNode.text = null
            assertFalse("Null text box must return false so KeyEvent fallback runs", VScreenTyping.tryA11yKey(2, "ctrl+a"))
            currentFocused = hintOnlyNode
            assertFalse("Hint-only text box must return false so KeyEvent fallback runs", VScreenTyping.tryA11yKey(2, "ctrl+a"))
            assertEquals("Empty/null/hint-only ctrl+a must not invoke performAction", countBeforeEmpty, performed.get())

            // (d) Display 0 & own-package nodes are blocked on BOTH tryA11yKey and direct imeEnterNode.
            val countBeforeBlocked = performed.get()
            currentFocused = display0Node
            assertFalse("Display 0 node must be blocked", VScreenTyping.tryA11yKey(2, "enter"))
            assertFalse("Display 0 node must be blocked on direct imeEnterNode", svc.imeEnterNode(display0Node))
            currentFocused = ownPkgNode
            assertFalse("Own package node must be blocked", VScreenTyping.tryA11yKey(2, "enter"))
            assertFalse("Own package node must be blocked on direct imeEnterNode", svc.imeEnterNode(ownPkgNode))
            assertEquals("Blocked nodes must never execute action", countBeforeBlocked, performed.get())
            assertTrue(Audit.tail(10).any { it.optString("what") == "a11y_action_blocked" })
        } finally {
            @Suppress("DEPRECATION")
            virtualNode.recycle()
            @Suppress("DEPRECATION")
            display0Node.recycle()
            @Suppress("DEPRECATION")
            ownPkgNode.recycle()
            @Suppress("DEPRECATION")
            emptyNode.recycle()
            @Suppress("DEPRECATION")
            hintOnlyNode.recycle()
        }
    }

    // ── 7. VScreenAct in-chain reconnect guard, runWithSingleReconnect & top-level step_progress ──

    @Test
    fun inChainReconnectGuardRunWithSingleReconnectAndStepProgressPayload() {
        assertTrue(shouldAttemptInChainReconnect("NOT_CONNECTED", serviceConnected = false, cancelled = false, alreadyRetried = false))
        assertFalse("Never retry timeout when service is still connected", shouldAttemptInChainReconnect("NOT_CONNECTED", serviceConnected = true, cancelled = false, alreadyRetried = false))
        assertFalse(shouldAttemptInChainReconnect("TIMEOUT", serviceConnected = false, cancelled = false, alreadyRetried = false))
        assertFalse(shouldAttemptInChainReconnect("NOT_CONNECTED", serviceConnected = false, cancelled = true, alreadyRetried = false))
        assertFalse(shouldAttemptInChainReconnect("NOT_CONNECTED", serviceConnected = false, cancelled = false, alreadyRetried = true))

        // runWithSingleReconnect (a): NOT_CONNECTED + disconnected -> reconnects ONCE, calls beforeRetry ONCE, succeeds on 2nd try.
        run {
            var connected = false
            var reconnects = 0
            var beforeRetries = 0
            var attempts = 0
            val out = runWithSingleReconnect(
                label = "2",
                isConnected = { connected },
                isCancelled = { false },
                reconnect = { reconnects++; connected = true },
                beforeRetry = { beforeRetries++ },
            ) {
                attempts++
                if (attempts == 1) throw BackgroundOperation.ActionError("NOT_CONNECTED", "dropped")
                "ok-after-reconnect"
            }
            assertEquals("ok-after-reconnect", out)
            assertEquals(1, reconnects)
            assertEquals(1, beforeRetries)
            assertEquals(2, attempts)
        }

        // runWithSingleReconnect (b): NOT_CONNECTED + disconnected + reconnect still disconnected -> throws original, 1 action call.
        run {
            var reconnects = 0
            var beforeRetries = 0
            var attempts = 0
            val err = runCatching {
                runWithSingleReconnect(
                    label = "2",
                    isConnected = { false },
                    isCancelled = { false },
                    reconnect = { reconnects++ },
                    beforeRetry = { beforeRetries++ },
                ) {
                    attempts++
                    throw BackgroundOperation.ActionError("NOT_CONNECTED", "still down")
                }
            }.exceptionOrNull() as? BackgroundOperation.ActionError
            assertNotNull(err)
            assertEquals("NOT_CONNECTED", err!!.code)
            assertEquals(1, reconnects)
            assertEquals(0, beforeRetries)
            assertEquals(1, attempts)
        }

        // runWithSingleReconnect (c): NOT_CONNECTED + isConnected()==true (timeout) -> NEVER reconnects, NEVER retries!
        run {
            var reconnects = 0
            var attempts = 0
            val err = runCatching {
                runWithSingleReconnect(
                    label = "2",
                    isConnected = { true },
                    isCancelled = { false },
                    reconnect = { reconnects++ },
                    beforeRetry = { fail("beforeRetry must not run on connected timeout") },
                ) {
                    attempts++
                    throw BackgroundOperation.ActionError("NOT_CONNECTED", "inject timed out")
                }
            }.exceptionOrNull() as? BackgroundOperation.ActionError
            assertNotNull(err)
            assertEquals(0, reconnects)
            assertEquals(1, attempts)
        }

        // runWithSingleReconnect (d): cancelled == true -> NEVER reconnects, NEVER retries!
        run {
            var reconnects = 0
            var attempts = 0
            val err = runCatching {
                runWithSingleReconnect(
                    label = "2",
                    isConnected = { false },
                    isCancelled = { true },
                    reconnect = { reconnects++ },
                    beforeRetry = { fail("beforeRetry must not run when cancelled") },
                ) {
                    attempts++
                    throw BackgroundOperation.ActionError("NOT_CONNECTED", "cancelled")
                }
            }.exceptionOrNull() as? BackgroundOperation.ActionError
            assertNotNull(err)
            assertEquals(0, reconnects)
            assertEquals(1, attempts)
        }

        // attachStepProgressIfMulti: single-step returns baseData unchanged (omits step_progress).
        assertNull(attachStepProgressIfMulti(null, listOf("key enter"), topAt = 1))
        val singleBase = JSONObject().put("continuation", JSONObject().put("kind", "act"))
        val singleOut = attachStepProgressIfMulti(singleBase, listOf("key enter"), topAt = 1)!!
        assertFalse("Single-step must omit step_progress", singleOut.has("step_progress"))

        // Multi-step failing at topAt=1 (even if beforeSteps/repeat already ran): completed=0, failed="1", remaining=2, preserves continuation!
        val multiBase = JSONObject().put("continuation", JSONObject().put("kind", "act").put("safe_resume", true))
        val at1Out = attachStepProgressIfMulti(multiBase, listOf("type hello", "key enter"), topAt = 1)!!
        assertFalse("attachStepProgressIfMulti must not mutate caller baseData", multiBase.has("step_progress"))
        assertEquals("act", at1Out.getJSONObject("continuation").getString("kind"))
        val p1 = at1Out.getJSONObject("step_progress")
        assertEquals(0, p1.getInt("completed_steps"))
        assertEquals("1", p1.getString("failed_step"))
        assertEquals(2, p1.getInt("total_steps"))
        assertEquals(2, p1.getJSONArray("remaining_steps").length())
        assertEquals(p1.getInt("total_steps"), p1.getInt("completed_steps") + p1.getJSONArray("remaining_steps").length())
        assertEquals("type hello; key enter", p1.getString("resume_steps"))

        // Multi-step failing at topAt=2: completed=1, failed="2", remaining=1.
        val at2Out = attachStepProgressIfMulti(null, listOf("type hello", "key enter"), topAt = 2)!!
        val p2 = at2Out.getJSONObject("step_progress")
        assertEquals(1, p2.getInt("completed_steps"))
        assertEquals("2", p2.getString("failed_step"))
        assertEquals(2, p2.getInt("total_steps"))
        assertEquals(1, p2.getJSONArray("remaining_steps").length())
        assertEquals("key enter", p2.getString("resume_steps"))

        val emptyProg = buildStepProgress(2, 2, "2", emptyList())
        assertEquals(0, emptyProg.getJSONArray("remaining_steps").length())
        assertFalse("Empty remainingSteps must omit resume_steps", emptyProg.has("resume_steps"))
    }

    // ── 8. Coordinate A11y tap (findNodeAt), shouldPreferA11yTap, shouldPreferPasteOverTypeKeys ──

    @Test
    fun a11yTreeFindNodeAtPrefersSmallestDirectNodeAndSkipsHugeBackdrop() {
        fun makeInfo(
            box: Rect,
            clickable: Boolean = false,
            editable: Boolean = false,
            visible: Boolean = true,
            focused: Boolean = false,
            pkg: String = "com.microsoft.bing",
            text: String? = null,
        ): AccessibilityNodeInfo = AccessibilityNodeInfo.obtain().apply {
            setBoundsInScreen(box)
            isClickable = clickable
            isEditable = editable
            isVisibleToUser = visible
            isFocused = focused
            packageName = pkg
            if (text != null) this.text = text
        }

        val rootInfo = makeInfo(Rect(0, 0, 1080, 2400))
        val backdropInfo = makeInfo(Rect(0, 0, 1080, 2300), clickable = true) // >70% full-screen non-editable backdrop
        val searchBarInfo = makeInfo(Rect(40, 20, 900, 120), clickable = true)
        val searchInputInfo = makeInfo(Rect(100, 30, 700, 110), clickable = true, editable = true)
        val searchIconLabelInfo = makeInfo(Rect(720, 40, 860, 100), clickable = false)

        try {
            val inputNode = A11yTree.Node(searchInputInfo, 3, emptyList())
            val labelNode = A11yTree.Node(searchIconLabelInfo, 3, emptyList())
            val barNode = A11yTree.Node(searchBarInfo, 2, listOf(inputNode, labelNode)).also {
                inputNode.parent = it
                labelNode.parent = it
            }
            val backdropNode = A11yTree.Node(backdropInfo, 1, listOf(barNode)).also {
                barNode.parent = it
            }
            val rootNode = A11yTree.Node(rootInfo, 0, listOf(backdropNode)).also {
                backdropNode.parent = it
            }
            val snap = A11yTree.Snapshot(listOf(rootNode))

            // Tightest direct clickable/editable node at (479, 66) wins over searchBar & backdrop.
            assertEquals(inputNode, snap.findNodeAt(479, 66) { it })

            // At (750, 66), direct clickable barNode wins over non-clickable child labelNode (direct-first ranking).
            val hitLabel = snap.findNodeAt(750, 66) { it }
            assertEquals(barNode, hitLabel)

            // Point covered ONLY by the >70% non-editable backdrop returns null.
            assertNull("Huge >70% non-editable backdrop must be skipped", snap.findNodeAt(500, 1500) { it })

            // Point outside all clickable nodes returns null.
            assertNull(snap.findNodeAt(500, 2350) { it })
        } finally {
            @Suppress("DEPRECATION")
            listOf(rootInfo, backdropInfo, searchBarInfo, searchInputInfo, searchIconLabelInfo).forEach { it.recycle() }
        }

        // A >70% EDITABLE node (e.g. full-screen note editor) MUST NOT be rejected as a backdrop.
        val editorRootInfo = makeInfo(Rect(0, 0, 1080, 2400))
        val fullEditorInfo = makeInfo(Rect(0, 0, 1080, 2200), clickable = true, editable = true)
        try {
            val editorNode = A11yTree.Node(fullEditorInfo, 1, emptyList())
            val editorRoot = A11yTree.Node(editorRootInfo, 0, listOf(editorNode)).also { editorNode.parent = it }
            val editorSnap = A11yTree.Snapshot(listOf(editorRoot))
            assertEquals(
                "Large >70% editable node must be retained by findNodeAt",
                editorNode,
                editorSnap.findNodeAt(500, 1000) { it },
            )
        } finally {
            @Suppress("DEPRECATION")
            editorRootInfo.recycle()
            @Suppress("DEPRECATION")
            fullEditorInfo.recycle()
        }
    }

    @Test
    fun shouldPreferA11yTapAndShouldPreferPasteOverTypeKeysCoverAllBranches() {
        // shouldPreferA11yTap
        assertTrue(shouldPreferA11yTap(InputReach.Reach.BLOCKED, screenOff = true, keyguardLocked = true))
        assertTrue(shouldPreferA11yTap(InputReach.Reach.BLOCKED, screenOff = false, keyguardLocked = false))
        assertTrue(shouldPreferA11yTap(InputReach.Reach.OK, screenOff = false, keyguardLocked = true))
        assertTrue(shouldPreferA11yTap(InputReach.Reach.UNKNOWN, screenOff = false, keyguardLocked = true))
        assertFalse(shouldPreferA11yTap(InputReach.Reach.OK, screenOff = false, keyguardLocked = false))
        assertFalse(shouldPreferA11yTap(InputReach.Reach.UNKNOWN, screenOff = false, keyguardLocked = false))
        assertFalse(shouldPreferA11yTap(InputReach.Reach.OK, screenOff = true, keyguardLocked = true))

        // shouldPreferPasteOverTypeKeys
        assertTrue(VScreenTyping.shouldPreferPasteOverTypeKeys(5, VScreenTyping.Via.AUTO, serviceConnected = true, screenOff = true, keyguardLocked = false))
        assertTrue(VScreenTyping.shouldPreferPasteOverTypeKeys(12, VScreenTyping.Via.AUTO, serviceConnected = true, screenOff = false, keyguardLocked = true))
        assertFalse("Short <=4 char ASCII keeps direct key path", VScreenTyping.shouldPreferPasteOverTypeKeys(4, VScreenTyping.Via.AUTO, serviceConnected = true, screenOff = true, keyguardLocked = true))
        assertFalse("Explicit Via.KEYS must not switch to paste", VScreenTyping.shouldPreferPasteOverTypeKeys(12, VScreenTyping.Via.KEYS, serviceConnected = true, screenOff = true, keyguardLocked = true))
        assertFalse("Disconnected service cannot use shell clipboard paste", VScreenTyping.shouldPreferPasteOverTypeKeys(12, VScreenTyping.Via.AUTO, serviceConnected = false, screenOff = true, keyguardLocked = true))
        assertFalse("Unlocked screen-on keeps normal key path", VScreenTyping.shouldPreferPasteOverTypeKeys(12, VScreenTyping.Via.AUTO, serviceConnected = true, screenOff = false, keyguardLocked = false))
    }

    // ── 9. Focus recovery in tryA11yKey & ensureEditableNode (ACTION_FOCUS, editable-only click, sole editable) ──

    @Test
    fun tryA11yKeyAndEnsureEditableNodeRecoverFocusSafelyWithoutClickingNonEditableButtons() {
        Audit.init(app)
        VScreenTyping.a11yRetrySleepMs = 0L
        VScreenTyping.a11yClickSettleMs = 0L
        VScreenTyping.a11yFocusSettleMs = 0L

        val svc = Robolectric.buildService(VScreenAccessibilityService::class.java).get()
        VScreenAccessibilityService.setInstanceForTest(svc)

        val actions = Collections.synchronizedList(ArrayList<Int>())
        VScreenAccessibilityService.nodeDisplayIdOverrideForTest = { 2 }
        VScreenAccessibilityService.performActionOverrideForTest = { _, actionId, _ ->
            actions += actionId
            true
        }

        // Case 1: Unfocused matched editable in tryA11yKey receives ACTION_FOCUS before ACTION_SET_SELECTION / ACTION_IME_ENTER.
        val unfocusedEdit = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.microsoft.bing"
            isEditable = true
            isVisibleToUser = true
            isFocused = false
            text = "weather taipei"
            setBoundsInScreen(Rect(100, 30, 700, 110))
        }
        try {
            VScreenTyping.nodeRootsProviderForTest = { listOf(unfocusedEdit) }
            VScreenTyping.focusedNodeProviderForTest = { _, _ -> unfocusedEdit }

            actions.clear()
            assertTrue(VScreenTyping.tryA11yKey(2, "ctrl+a"))
            assertEquals(
                listOf(AccessibilityNodeInfo.ACTION_FOCUS, AccessibilityNodeInfo.ACTION_SET_SELECTION),
                actions,
            )

            actions.clear()
            assertTrue(VScreenTyping.tryA11yKey(2, "enter"))
            assertEquals(
                listOf(AccessibilityNodeInfo.ACTION_FOCUS, AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id),
                actions,
            )

            // Unfocused EMPTY box on ctrl+a must return false with ZERO performAction calls (no spurious ACTION_FOCUS).
            unfocusedEdit.text = ""
            actions.clear()
            assertFalse("Unfocused empty box ctrl+a must return false", VScreenTyping.tryA11yKey(2, "ctrl+a"))
            assertTrue("Unfocused empty box ctrl+a must NOT invoke ACTION_FOCUS", actions.isEmpty())
        } finally {
            @Suppress("DEPRECATION")
            unfocusedEdit.recycle()
        }

        // Case 2: Non-editable button at tappedAt must NEVER be clicked by tryA11yKey or ensureEditableNode;
        //         editable node at tappedAt CAN be click-recovered by ensureEditableNode (typeFact path).
        VScreenTyping.focusedNodeProviderForTest = null
        val rootNodeInfo = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.microsoft.bing"
            isVisibleToUser = true
            setBoundsInScreen(Rect(0, 0, 1080, 2400))
        }
        val nonEditableButton = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.microsoft.bing"
            isClickable = true
            isEditable = false
            isVisibleToUser = true
            setBoundsInScreen(Rect(40, 20, 900, 120))
        }
        val focusedAfterClick = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.microsoft.bing"
            isEditable = true
            isClickable = true
            isVisibleToUser = true
            isFocused = true
            text = "rewards"
            setBoundsInScreen(Rect(40, 20, 900, 120))
        }
        try {
            val btnNode = A11yTree.Node(nonEditableButton, 1, emptyList())
            val btnRoot = A11yTree.Node(rootNodeInfo, 0, listOf(btnNode)).also { btnNode.parent = it }
            VScreenTyping.nodeRootsProviderForTest = { listOf(rootNodeInfo) }
            VScreenTyping.snapshotProviderForTest = { A11yTree.Snapshot(listOf(btnRoot)) }

            actions.clear()
            assertFalse("tryA11yKey must NOT click a non-editable button at tappedAt", VScreenTyping.tryA11yKey(2, "enter", tappedAt = 479 to 66))
            assertNull("ensureEditableNode must NOT click a non-editable button at tappedAt", VScreenTyping.ensureEditableNode(2, tappedAt = 479 to 66))
            assertTrue("Zero actions must fire for non-editable button", actions.isEmpty())

            // Clickable EDITABLE node at tappedAt -> ensureEditableNode clicks it and recovers focus.
            // (Outside tappedAt bounds in focusedEditable, or via child wrapper: use outer editable container containing tappedAt)
            var clicked = false
            VScreenAccessibilityService.performActionOverrideForTest = { _, actionId, _ ->
                actions += actionId
                if (actionId == AccessibilityNodeInfo.ACTION_CLICK) clicked = true
                true
            }
            val editContainer = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.microsoft.bing"
                isClickable = true
                isEditable = true
                isVisibleToUser = false // not in editables() directly, but clickableAncestor() of visible child is editable
                setBoundsInScreen(Rect(40, 20, 900, 120))
            }
            val innerText = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.microsoft.bing"
                isClickable = false
                isEditable = false
                isVisibleToUser = true
                setBoundsInScreen(Rect(100, 30, 800, 110))
            }
            try {
                val innerNode = A11yTree.Node(innerText, 2, emptyList())
                val containerNode = A11yTree.Node(editContainer, 1, listOf(innerNode)).also { innerNode.parent = it }
                val editRoot = A11yTree.Node(rootNodeInfo, 0, listOf(containerNode)).also { containerNode.parent = it }
                val focusedNode = A11yTree.Node(focusedAfterClick, 0, emptyList())

                VScreenTyping.snapshotProviderForTest = {
                    if (!clicked) A11yTree.Snapshot(listOf(editRoot))
                    else A11yTree.Snapshot(listOf(focusedNode))
                }
                actions.clear()
                assertEquals(focusedAfterClick, VScreenTyping.ensureEditableNode(2, tappedAt = 479 to 66))
                assertEquals(listOf(AccessibilityNodeInfo.ACTION_CLICK), actions)
            } finally {
                @Suppress("DEPRECATION")
                editContainer.recycle()
                @Suppress("DEPRECATION")
                innerText.recycle()
            }
        } finally {
            @Suppress("DEPRECATION")
            listOf(rootNodeInfo, nonEditableButton, focusedAfterClick).forEach { it.recycle() }
        }

        // Case 3: Sole visible unfocused editable:
        //   - tryA11yKey("enter", tappedAt=null) MUST NOT steal focus to an unfocused sole EditText;
        //   - ensureEditableNode(2, null) focuses sole external virtual-display editable, refuses 2 editables,
        //     and refuses display-0 / own-package sole editables.
        val soleEdit = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.microsoft.bing"
            isEditable = true
            isVisibleToUser = true
            isFocused = false
            setBoundsInScreen(Rect(40, 20, 900, 120))
        }
        val secondEdit = AccessibilityNodeInfo.obtain().apply {
            packageName = "com.microsoft.bing"
            isEditable = true
            isVisibleToUser = true
            isFocused = false
            setBoundsInScreen(Rect(40, 200, 900, 300))
        }
        val ownSoleEdit = AccessibilityNodeInfo.obtain().apply {
            packageName = BuildConfig.APPLICATION_ID
            isEditable = true
            isVisibleToUser = true
            isFocused = false
            setBoundsInScreen(Rect(40, 20, 900, 120))
        }
        try {
            VScreenAccessibilityService.performActionOverrideForTest = { _, actionId, _ ->
                actions += actionId
                true
            }
            VScreenTyping.nodeRootsProviderForTest = { listOf(soleEdit) }
            VScreenTyping.snapshotProviderForTest = { A11yTree.Snapshot(listOf(A11yTree.Node(soleEdit, 0, emptyList()))) }

            actions.clear()
            assertFalse("tryA11yKey must NOT steal focus to an unfocused sole EditText", VScreenTyping.tryA11yKey(2, "enter", tappedAt = null))
            assertTrue("tryA11yKey must perform zero actions when no editable has focus", actions.isEmpty())

            actions.clear()
            assertEquals(soleEdit, VScreenTyping.ensureEditableNode(2, tappedAt = null))
            assertEquals(listOf(AccessibilityNodeInfo.ACTION_FOCUS), actions)

            // Ambiguous 2 visible unfocused editables -> returns null without focusing.
            VScreenTyping.snapshotProviderForTest = {
                A11yTree.Snapshot(listOf(A11yTree.Node(soleEdit, 0, emptyList()), A11yTree.Node(secondEdit, 0, emptyList())))
            }
            actions.clear()
            assertNull(VScreenTyping.ensureEditableNode(2, tappedAt = null))
            assertTrue(actions.isEmpty())

            // Display-0 sole editable -> refused by verifyNodeForAction.
            VScreenTyping.snapshotProviderForTest = { A11yTree.Snapshot(listOf(A11yTree.Node(soleEdit, 0, emptyList()))) }
            VScreenAccessibilityService.nodeDisplayIdOverrideForTest = { 0 }
            actions.clear()
            assertNull("Display-0 sole editable must be refused", VScreenTyping.ensureEditableNode(2, tappedAt = null))
            assertTrue(actions.isEmpty())

            // Own-package sole editable on virtual display -> refused by verifyNodeForAction.
            VScreenAccessibilityService.nodeDisplayIdOverrideForTest = { 2 }
            VScreenTyping.snapshotProviderForTest = { A11yTree.Snapshot(listOf(A11yTree.Node(ownSoleEdit, 0, emptyList()))) }
            actions.clear()
            assertNull("Own-package sole editable must be refused", VScreenTyping.ensureEditableNode(2, tappedAt = null))
            assertTrue(actions.isEmpty())
        } finally {
            @Suppress("DEPRECATION")
            listOf(soleEdit, secondEdit, ownSoleEdit).forEach { it.recycle() }
        }
    }

    // ── 10. InputFence stale-epoch guard, maybeAbortStalledKey & disconnected abortStalledKeyInput ──

    @Test
    fun inputFenceIgnoresStaleEpochAndMaybeAbortStalledKeyGuardsErrorsAndDisconnect() {
        // 1) InputFence.set ignores stale older epoch so late FENCE(allowed=true) can never re-enable stopped/taken-over screen.
        val fence = InputFence()
        fence.set(18, 101L, agentAllowed = false)
        fence.set(18, 100L, agentAllowed = true)
        assertFalse("Stale older-epoch fence must NOT re-enable a stopped/taken-over display", fence.admits(18, 101L))
        assertFalse("Stale older-epoch fence must NOT admit newer epochs while agentAllowed is false", fence.admits(18, 102L))
        fence.set(18, 102L, agentAllowed = true)
        assertTrue(fence.admits(18, 102L))
        assertFalse(fence.admits(18, 101L))

        // 2) maybeAbortStalledKey fires on ServiceFault / TimeoutException when abort=true, never on IllegalStateException or abort=false.
        val abortedDisplays = mutableListOf<Int>()
        VScreenRemoteDisplay.stalledKeyAbortHookForTest = { abortedDisplays += it }

        VScreenRemoteDisplay.maybeAbortStalledKey(18, ServiceFault("timed out", "timed out"), abort = true)
        VScreenRemoteDisplay.maybeAbortStalledKey(19, TimeoutException("deadline"), abort = true)
        VScreenRemoteDisplay.maybeAbortStalledKey(20, IllegalStateException("non-timeout"), abort = true)
        VScreenRemoteDisplay.maybeAbortStalledKey(21, ServiceFault("short key timeout", "short key timeout"), abort = false)
        assertEquals(listOf(18, 19), abortedDisplays)

        // 3) Disconnected abortStalledKeyInput early-returns without bumping Control.epoch or spawning background work.
        VScreenRemoteDisplay.stalledKeyAbortHookForTest = null
        val epochBefore = Control.epoch
        VScreenRemoteDisplay.abortStalledKeyInput(18)
        assertEquals("Disconnected abortStalledKeyInput must NOT bump Control.epoch", epochBefore, Control.epoch)
        assertFalse("abortStalledKeyInput must not latch stuckSince", VScreenRemoteDisplay.isStuckForTest())
    }
}
