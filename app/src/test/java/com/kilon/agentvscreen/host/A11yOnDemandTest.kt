package com.kilon.agentvscreen.host

import android.os.Binder
import com.kilon.agentvscreen.core.VScreenDisplayService
import com.kilon.agentvscreen.core.VScreenShell
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Robolectric tests for [A11yOnDemand] lifecycle transitions, preference defaults,
 * [A11yHeal] interaction, [Readiness.evaluate], [Setup.check], and [Heal.accessibility] deduplication.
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

    @Before
    fun setUp() {
        AppLogger.init(app)
        app.getSharedPreferences("agent_vscreen", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        A11yOnDemand.resetForTest()
        prevShellRunner = VScreenShell.runner
        RootBackend.resetForTest()
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
    }

    @After
    fun tearDown() {
        A11yOnDemand.resetForTest()
        VScreenShell.runner = prevShellRunner
        RootBackend.resetForTest()
        Privileged.setViaForTest(Privileged.Via.SHIZUKU)
    }

    private fun okRes(stdout: String = "") = ShizukuManager.ProcessResult(0, stdout, "")

    @Test
    fun defaultsToOffAndPersistsToggleCleanly() {
        assertFalse(A11yOnDemand.isEnabled(app))
        assertFalse(A11yOnDemand.enabled.value)

        // With feature OFF, ensureEnabled and disableIfIdle are strict no-ops with zero shell calls.
        val calls = mutableListOf<List<String>>()
        A11yOnDemand.shellRunner = { argv, _ -> calls += argv.toList(); okRes() }
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { false }
        A11yOnDemand.neededCheck = { false }

        assertFalse(A11yOnDemand.ensureEnabled(app, "test_off", waitMs = 10L))
        assertFalse(A11yOnDemand.disableIfIdle(app, "test_off"))
        assertTrue(calls.isEmpty())

        // Enabling persists and updates StateFlow.
        A11yOnDemand.neededCheck = { true } // avoid background thread shell write during toggle test
        A11yOnDemand.setEnabled(app, true)
        assertTrue(A11yOnDemand.isEnabled(app))
        assertTrue(A11yOnDemand.enabled.value)

        A11yOnDemand.setEnabled(app, false)
        assertFalse(A11yOnDemand.isEnabled(app))
        assertFalse(A11yOnDemand.enabled.value)
    }

    @Test
    fun ensureEnabledWritesServicesPreservingOthersAndWaitsBoundedly() {
        val calls = mutableListOf<List<String>>()
        var connected = false
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { connected }
        A11yOnDemand.neededCheck = { true }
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
        A11yOnDemand.setEnabled(app, true)

        assertTrue(A11yOnDemand.ensureEnabled(app, "session_open", waitMs = 500L))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc:$ownFull"),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )

        // Already connected -> fast path makes zero additional shell calls.
        calls.clear()
        assertTrue(A11yOnDemand.ensureEnabled(app, "already_connected", waitMs = 500L))
        assertTrue(calls.isEmpty())

        // Bounded timeout when service never binds returns false cleanly.
        connected = false
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes(ownShort) else okRes()
        }
        assertFalse(A11yOnDemand.ensureEnabled(app, "never_binds", waitMs = 50L))
        // Short form matched canonically, so list write did not duplicate our service.
        assertTrue(calls.any { it == listOf("settings", "put", "secure", "enabled_accessibility_services", ownShort) })
    }

    @Test
    fun disableIfIdleHandlesSoleServiceOtherServicesStaleFlagAndActiveScreen() {
        val calls = mutableListOf<List<String>>()
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.neededCheck = { true }
        A11yOnDemand.setEnabled(app, true)

        // 1) Active screen (needed=true, force=false) -> skips disable completely.
        A11yOnDemand.shellRunner = { argv, _ -> calls += argv.toList(); okRes(ownFull) }
        assertFalse(A11yOnDemand.disableIfIdle(app, "active_session"))
        assertTrue(calls.isEmpty())

        // 2) Active screen with force=true (service block) -> disables and sets accessibility_enabled=0.
        assertTrue(A11yOnDemand.disableIfIdle(app, "service_block", force = true))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "delete", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "accessibility_enabled", "0"),
            ),
            calls,
        )
        assertTrue(A11yOnDemand.wasRecentlyDisabledByUs())

        // 3) Idle with other services present -> removes only our short form and keeps accessibility_enabled=1.
        calls.clear()
        A11yOnDemand.neededCheck = { false }
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            if (argv.contentEquals(AccessibilityServicesList.getServicesCommand())) okRes("com.other.app/.Svc:$ownShort")
            else okRes()
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "turn_finished"))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "put", "secure", "enabled_accessibility_services", "com.other.app/.Svc"),
                listOf("settings", "put", "secure", "accessibility_enabled", "1"),
            ),
            calls,
        )

        // 4) Idle, list already empty, but stale accessibility_enabled=1 -> clears flag to 0.
        calls.clear()
        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            when {
                argv.contentEquals(AccessibilityServicesList.getServicesCommand()) -> okRes("null\n")
                argv.contentEquals(AccessibilityServicesList.getEnabledFlagCommand()) -> okRes("1\n")
                else -> okRes()
            }
        }
        assertTrue(A11yOnDemand.disableIfIdle(app, "crash_recovery"))
        assertEquals(
            listOf(
                listOf("settings", "get", "secure", "enabled_accessibility_services"),
                listOf("settings", "get", "secure", "accessibility_enabled"),
                listOf("settings", "put", "secure", "accessibility_enabled", "0"),
            ),
            calls,
        )

        // 5) Idle, list already empty and accessibility_enabled=0 -> zero writes.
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
    }

    @Test
    fun a11yHealIgnoresManagedDisablesAndDoesNotHealWhenOnDemandIsOn() {
        A11yHeal.want(app)
        assertTrue(A11yHeal.wanted(app))
        assertFalse(A11yHeal.userOff(app))

        A11yOnDemand.neededCheck = { true }
        A11yOnDemand.setEnabled(app, true)

        // onLost must never trip a11y_user_off when on-demand mode is active.
        A11yHeal.onLost(app)
        assertFalse(A11yHeal.userOff(app))

        // maybeHeal must not invoke shell when on-demand mode is active.
        val calls = mutableListOf<List<String>>()
        VScreenShell.runner = { argv, _ -> calls += argv.toList(); okRes() }
        A11yHeal.maybeHeal(app, "command")
        Thread.sleep(50)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun readinessAndSetupReflectOnDemandManagedIdleStateAccurately() {
        val base = Readiness.Inputs(
            serviceOn = true,
            serviceAlive = true,
            foreground = true,
            privilege = "READY",
            connection = "READY",
            needsReconnect = false,
            userStopped = false,
            frozen = false,
            remoteMode = "off",
            remoteUp = true,
            a11yOn = false,
        )

        // Normal mode: a11yOn=false reports no_accessibility warning.
        val normalItems = Readiness.evaluate(base.copy(a11yManagedIdle = false))
        assertTrue(normalItems.any { it.code == "no_accessibility" && !it.blocking })

        // On-demand idle: a11yOn=false must NOT report no_accessibility warning.
        val managedIdleItems = Readiness.evaluate(base.copy(a11yManagedIdle = true))
        assertTrue(managedIdleItems.none { it.code == "no_accessibility" })
        assertTrue(Readiness.ready(managedIdleItems))

        // Setup marks accessibility ok when on-demand is enabled and Root is sleeping on demand.
        Privileged.setViaForTest(Privileged.Via.ROOT)
        RootBackend.onBinder(Binder(), 2000, VScreenDisplayService.PROTOCOL)
        RootBackend.stop(sleeping = true)
        assertTrue(Privileged.isRootSleeping())

        A11yOnDemand.neededCheck = { true }
        A11yOnDemand.setEnabled(app, true)
        val a11ySetup = Setup.check(app).first { it.key == "accessibility" }
        assertTrue(a11ySetup.ok)
    }

    @Test
    fun failedSettingsReadAbortsSafelyWithoutOverwritingOtherServices() {
        val calls = mutableListOf<List<String>>()
        A11yOnDemand.privilegeReady = { true }
        A11yOnDemand.connectedCheck = { false }
        A11yOnDemand.neededCheck = { true }
        A11yOnDemand.setEnabled(app, true)

        A11yOnDemand.shellRunner = { argv, _ ->
            calls += argv.toList()
            ShizukuManager.ProcessResult(1, "", "permission denied")
        }

        // Failed read during enable must NOT write enabled_accessibility_services (would wipe other services).
        assertFalse(A11yOnDemand.ensureEnabled(app, "read_fail", waitMs = 50L))
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)

        // Failed read during disable must NOT delete or flip accessibility_enabled=0.
        calls.clear()
        A11yOnDemand.neededCheck = { false }
        assertFalse(A11yOnDemand.disableIfIdle(app, "read_fail"))
        assertEquals(listOf(listOf("settings", "get", "secure", "enabled_accessibility_services")), calls)
    }
}
