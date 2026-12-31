package com.kilon.agentvscreen.core

import android.os.Binder
import com.kilon.agentvscreen.I18n
import com.kilon.agentvscreen.api.ApiConfig
import com.kilon.agentvscreen.api.ApiServer
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.HostService
import com.kilon.agentvscreen.host.Privileged
import com.kilon.agentvscreen.host.RootBackend
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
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
        VScreenRemoteDisplay.resetStuckForTest()
        RootBackend.resetForTest(clearAppCtx = true)
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
        HostService.setAliveForTest(false)
    }

    @After
    fun tearDown() {
        VScreenRemoteDisplay.resetStuckForTest()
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
}
