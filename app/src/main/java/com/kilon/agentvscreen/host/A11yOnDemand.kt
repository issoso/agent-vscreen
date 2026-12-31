package com.kilon.agentvscreen.host

import android.content.Context
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenShell
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Opt-in session-scoped (on-demand) accessibility management.
 *
 * Default OFF: existing always-on accessibility behavior (`A11yHeal`) is untouched.
 * When enabled (requires Shizuku or Root):
 * - Automatically enables `VScreenAccessibilityService` when a background screen session opens/resumes,
 *   waiting boundedly for binding so the very first accessibility action works smoothly (including screen-off).
 * - Automatically disables ONLY Agent-VScreen's entry when the session goes idle or closes (and sets
 *   `accessibility_enabled=0` if no other accessibility services remain), preventing banking-app warnings
 *   while idle.
 * - Cleans up any stale entry left from a previous crash when the app or `HostService` starts idle, when
 *   `VScreenAccessibilityService` binds while idle, or when the user switches this option on while idle.
 */
object A11yOnDemand {
    private const val TAG = "A11yOnDemand"
    private const val PREF_FILE = "agent_vscreen"
    private const val KEY_ENABLED = "a11y_on_demand"
    private const val CONNECT_WAIT_MS = 2_500L
    private const val ENABLE_TIMEOUT_BACKOFF_MS = 10_000L
    private const val RECOVER_WAIT_PRIV_MS = 15_000L
    private const val MANAGED_DISABLE_WINDOW_MS = 15_000L

    /** Shared lock serializing settings read-modify-write across [A11yOnDemand] and [Heal.accessibility]. */
    internal val settingsLock = Any()

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile var lastEvent: String? = null; private set
    @Volatile private var lastManagedDisableMonoMs: Long = Long.MIN_VALUE
    /** Set when [disableLocked] writes settings removal; cleared on [onServiceUnbound] or successful re-enable. */
    @Volatile private var disabledPendingUnbind: Boolean = false
    /** Per-display-generation backoff after [ensureEnabled] bind timeout so batch steps never stall 2.5s each. */
    @Volatile private var lastEnableTimeoutMonoMs: Long = Long.MIN_VALUE
    @Volatile private var lastEnableTimeoutGen: Long = -1L
    /** Coalesces startup/reconnect recovery workers so at most one runs at a time. */
    private val recoveryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Remembers a failed/skipped idle disable so recovery flushes automatically once privilege returns. */
    private val pendingDisableCleanup = java.util.concurrent.atomic.AtomicBoolean(false)

    // Test seams (default to production implementations).
    @Volatile internal var shellRunner: (Array<String>, Long) -> ShizukuManager.ProcessResult =
        { argv, timeoutMs -> VScreenShell.run(argv, timeoutMs) }
    @Volatile internal var privilegeReady: () -> Boolean = { Privileged.isReady() }
    @Volatile internal var isRootSleepingCheck: () -> Boolean = { Privileged.isRootSleeping() }
    @Volatile internal var connectedCheck: () -> Boolean = { VScreenAccessibilityService.getInstance() != null }
    @Volatile internal var neededCheck: () -> Boolean = { BackgroundOperation.isAccessibilityNeeded() }
    @Volatile internal var displayGenProvider: () -> Long = { BackgroundOperation.state.value.generation }
    @Volatile internal var asyncRunner: (String, () -> Unit) -> Unit = { name, block ->
        Thread(block, name).apply { isDaemon = true }.start()
    }
    @Volatile internal var rootWaker: (Context, String) -> Boolean = { ctx, why ->
        Privileged.wakeRootIfNeeded(ctx, why)
        RootBackend.awaitBinder().isSuccess && Privileged.isReady()
    }
    @Volatile internal var rootSleeper: () -> Unit = { RootBackend.stop(sleeping = true) }
    @Volatile internal var isHiddenIdleCheck: (Context) -> Boolean = { ctx ->
        ServiceControl.now(ctx) != ServiceControl.State.ON && !HostService.isAlive
    }

    internal fun resetForTest() {
        shellRunner = { argv, timeoutMs -> VScreenShell.run(argv, timeoutMs) }
        privilegeReady = { Privileged.isReady() }
        isRootSleepingCheck = { Privileged.isRootSleeping() }
        connectedCheck = { VScreenAccessibilityService.getInstance() != null }
        neededCheck = { BackgroundOperation.isAccessibilityNeeded() }
        asyncRunner = { name, block -> Thread(block, name).apply { isDaemon = true }.start() }
        rootWaker = { ctx, why ->
            Privileged.wakeRootIfNeeded(ctx, why)
            RootBackend.awaitBinder().isSuccess && Privileged.isReady()
        }
        rootSleeper = { RootBackend.stop(sleeping = true) }
        isHiddenIdleCheck = { ctx ->
            ServiceControl.now(ctx) != ServiceControl.State.ON && !HostService.isAlive
        }
        displayGenProvider = { BackgroundOperation.state.value.generation }
        _enabled.value = false
        lastEvent = null
        lastManagedDisableMonoMs = Long.MIN_VALUE
        disabledPendingUnbind = false
        lastEnableTimeoutMonoMs = Long.MIN_VALUE
        lastEnableTimeoutGen = -1L
        recoveryInFlight.set(false)
        pendingDisableCleanup.set(false)
    }

    /** Called by [VScreenAccessibilityService.onServiceConnected]. */
    fun onServiceConnected() {
        disabledPendingUnbind = false
        lastEnableTimeoutMonoMs = Long.MIN_VALUE
    }

    /** Called by [VScreenAccessibilityService.onUnbind]. */
    fun onServiceUnbound() {
        disabledPendingUnbind = false
    }

    internal fun hasPendingDisableCleanupForTest(): Boolean = pendingDisableCleanup.get()

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun load(ctx: Context): Boolean {
        val on = prefs(ctx).getBoolean(KEY_ENABLED, false)
        _enabled.value = on
        return on
    }

    fun isEnabled(ctx: Context): Boolean = load(ctx)

    /** Pure gate predicate for whether on-demand accessibility can be toggled ON and operate automatically. */
    fun canToggleOn(privilegeReady: Boolean, rootSleeping: Boolean): Boolean =
        privilegeReady || rootSleeping

    /**
     * Single source of truth shared by [Setup], [Readiness], [DiagTriage], and `status`/`fix`:
     * true when on-demand accessibility is enabled, no background screen session currently needs it,
     * and privilege is available (or authorized Root is sleeping on demand).
     */
    fun isManagedIdle(ctx: Context): Boolean =
        isEnabled(ctx) && !neededCheck() && canToggleOn(privilegeReady(), isRootSleepingCheck())

    fun setEnabled(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean(KEY_ENABLED, on).apply()
        _enabled.value = on
        lastEvent = if (on) "enabled by user" else "disabled by user"
        AppLogger.info(TAG, "on-demand accessibility set to $on")
        if (on) {
            disableIfIdleAsync(app, "setting_enabled", wakeSleepingRoot = true)
        } else {
            pendingDisableCleanup.set(false)
            disabledPendingUnbind = false
            lastEnableTimeoutMonoMs = Long.MIN_VALUE
            restoreAfterOptOutAsync(app)
        }
    }

    /** True shortly after this class intentionally turned accessibility off (so [A11yHeal.onLost] ignores it). */
    fun wasRecentlyDisabledByUs(windowMs: Long = MANAGED_DISABLE_WINDOW_MS): Boolean {
        val at = lastManagedDisableMonoMs
        if (at == Long.MIN_VALUE) return false
        val elapsed = Clock.monoMs() - at
        return elapsed in 0L..windowMs
    }

    /**
     * Ensure Agent-VScreen's accessibility service is enabled and connected for an active background screen.
     * No-op returning `false` when on-demand mode is OFF. Returns `true` when connected and still needed.
     */
    fun ensureEnabled(ctx: Context, why: String, waitMs: Long = CONNECT_WAIT_MS): Boolean {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return false
        synchronized(settingsLock) {
            if (!isEnabled(app)) return false
            if (!neededCheck()) {
                lastEvent = "enable skipped ($why): no longer needed"
                return false
            }
            // Do NOT trust a pre-unbind connected instance while our own disable removal is still in flight.
            if (connectedCheck() && !disabledPendingUnbind) return true
            val curGen = displayGenProvider()
            val timeoutAt = lastEnableTimeoutMonoMs
            if (!disabledPendingUnbind &&
                timeoutAt != Long.MIN_VALUE &&
                lastEnableTimeoutGen == curGen &&
                (Clock.monoMs() - timeoutAt) in 0L until ENABLE_TIMEOUT_BACKOFF_MS
            ) {
                lastEvent = "enable backed off ($why)"
                return false
            }
            if (!privilegeReady()) {
                lastEvent = "enable skipped ($why): privilege not ready"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val getRes = shellRunner(AccessibilityServicesList.getServicesCommand(), 5_000L)
            if (getRes.exitCode != 0) {
                lastEvent = "enable aborted ($why): failed to read settings (${getRes.combined.take(80)})"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val plan = AccessibilityServicesList.withEnabled(getRes.stdout, app.packageName, VScreenAccessibilityService::class.java.name)
            if (plan == null) {
                lastEvent = "enable aborted ($why): unparseable accessibility settings"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val cmds = plan.commands()
            val listRes = shellRunner(cmds[0], 5_000L)
            if (listRes.exitCode != 0) {
                lastEvent = "enable failed ($why): ${listRes.combined.take(120)}"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val flagRes = shellRunner(cmds[1], 5_000L)
            if (flagRes.exitCode != 0) {
                lastEvent = "enable failed ($why): ${flagRes.combined.take(120)}"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            disabledPendingUnbind = false
            pendingDisableCleanup.set(false)
            val ok = waitConnected(waitMs)
            // Guard against concurrent teardown while we were enabling/waiting: never leave a11y stuck ON.
            if (isEnabled(app) && !neededCheck()) {
                disableLocked(app, "enable_raced_with_idle", force = true)
                return false
            }
            if (ok) {
                lastEnableTimeoutMonoMs = Long.MIN_VALUE
            } else {
                lastEnableTimeoutMonoMs = Clock.monoMs()
                lastEnableTimeoutGen = curGen
            }
            lastEvent = "enabled ($why): connected=$ok"
            AppLogger.info(TAG, lastEvent!!)
            return ok
        }
    }

    /**
     * Disable ONLY Agent-VScreen's accessibility entry when no active background screen needs it (or when [force] is true).
     * Preserves all other user accessibility services, and sets `accessibility_enabled=0` when no services remain.
     * No-op returning `false` when on-demand mode is OFF.
     */
    fun disableIfIdle(ctx: Context, why: String, force: Boolean = false, wakeSleepingRoot: Boolean = false): Boolean {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return false
        synchronized(settingsLock) {
            if (!isEnabled(app)) return false
            if (!force && neededCheck()) {
                lastEvent = "disable skipped ($why): screen active"
                return false
            }
            var wokeRoot = false
            if (!privilegeReady() && wakeSleepingRoot && isRootSleepingCheck()) {
                wokeRoot = rootWaker(app, "a11y-on-demand:$why")
            }
            try {
                if (!force && neededCheck()) {
                    lastEvent = "disable skipped ($why): screen active"
                    return false
                }
                return disableLocked(app, why, force)
            } finally {
                if (wokeRoot && !neededCheck() && isHiddenIdleCheck(app)) {
                    quiet("a11y-on-demand-resleep") { rootSleeper() }
                }
            }
        }
    }

    /** Caller holds [settingsLock]. */
    private fun disableLocked(app: Context, why: String, force: Boolean): Boolean {
        if (!force && neededCheck()) {
            lastEvent = "disable skipped ($why): screen active"
            return false
        }
        if (!privilegeReady()) {
            pendingDisableCleanup.set(true)
            lastEvent = "disable skipped ($why): privilege not ready"
            AppLogger.warning(TAG, lastEvent!!)
            return false
        }
        val getRes = shellRunner(AccessibilityServicesList.getServicesCommand(), 5_000L)
        if (getRes.exitCode != 0) {
            pendingDisableCleanup.set(true)
            lastEvent = "disable aborted ($why): failed to read settings (${getRes.combined.take(80)})"
            AppLogger.warning(TAG, lastEvent!!)
            return false
        }
        val plan = AccessibilityServicesList.withDisabled(getRes.stdout, app.packageName, VScreenAccessibilityService::class.java.name)
        if (plan == null) {
            lastEvent = "disable aborted ($why): unparseable accessibility settings"
            AppLogger.warning(TAG, lastEvent!!)
            return false
        }
        if (plan.changed) {
            lastManagedDisableMonoMs = Clock.monoMs()
            disabledPendingUnbind = true
            val cmds = plan.commands()
            val listRes = shellRunner(cmds[0], 5_000L)
            if (listRes.exitCode != 0) {
                disabledPendingUnbind = false
                pendingDisableCleanup.set(true)
                lastEvent = "disable failed ($why): ${listRes.combined.take(80)}"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val flagRes = shellRunner(cmds[1], 5_000L)
            val ok = flagRes.exitCode == 0
            if (ok) {
                pendingDisableCleanup.set(false)
                lastEnableTimeoutMonoMs = Long.MIN_VALUE
            } else {
                pendingDisableCleanup.set(true)
            }
            lastEvent = if (ok) "disabled ($why): remaining=${plan.services.size}" else "disable failed ($why): ${flagRes.combined.take(80)}"
            AppLogger.info(TAG, lastEvent!!)
            return ok
        }
        if (plan.services.isEmpty()) {
            val flagGetRes = shellRunner(AccessibilityServicesList.getEnabledFlagCommand(), 5_000L)
            if (flagGetRes.exitCode != 0) {
                pendingDisableCleanup.set(true)
                lastEvent = "disable aborted ($why): failed to read flag (${flagGetRes.combined.take(80)})"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            if (flagGetRes.stdout.trim() == "1") {
                lastManagedDisableMonoMs = Clock.monoMs()
                disabledPendingUnbind = true
                val flagRes = shellRunner(AccessibilityServicesList.disableFlagCommand(), 5_000L)
                val ok = flagRes.exitCode == 0
                if (ok) {
                    pendingDisableCleanup.set(false)
                    lastEnableTimeoutMonoMs = Long.MIN_VALUE
                } else {
                    disabledPendingUnbind = false
                    pendingDisableCleanup.set(true)
                }
                lastEvent = if (ok) "cleared stale accessibility_enabled ($why)" else "clear flag failed ($why): ${flagRes.combined.take(80)}"
                AppLogger.info(TAG, lastEvent!!)
                return ok
            }
        }
        pendingDisableCleanup.set(false)
        lastEvent = "already off ($why): remaining=${plan.services.size}"
        return true
    }

    fun disableIfIdleAsync(ctx: Context, why: String, force: Boolean = false, wakeSleepingRoot: Boolean = false) {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return
        asyncRunner("a11y-on-demand-off") {
            quiet("a11y-on-demand-off:$why") { disableIfIdle(app, why, force, wakeSleepingRoot) }
        }
    }

    /** When the user opts out (ON -> OFF) while idle, restore accessibility via [A11yHeal] if privileged. */
    private fun restoreAfterOptOutAsync(app: Context) {
        if (connectedCheck()) return
        if (!canToggleOn(privilegeReady(), isRootSleepingCheck())) return
        A11yHeal.want(app)
        asyncRunner("a11y-on-demand-restore") {
            quiet("a11y-on-demand-restore") {
                if (isEnabled(app) || connectedCheck()) return@quiet
                var wokeRoot = false
                if (!privilegeReady() && isRootSleepingCheck()) {
                    wokeRoot = rootWaker(app, "a11y-on-demand:setting_disabled")
                }
                try {
                    if (!isEnabled(app) && !connectedCheck() && privilegeReady()) {
                        A11yHeal.healSync(app, "setting_disabled", ignoreCooldown = true)
                    }
                } finally {
                    if (wokeRoot && !neededCheck() && isHiddenIdleCheck(app)) {
                        quiet("a11y-on-demand-restore-resleep") { rootSleeper() }
                    }
                }
            }
        }
    }

    /** Flush a deferred idle disable once privilege recovers after a transient `NOT_CONNECTED`. */
    fun flushPendingDisableAsync(ctx: Context, why: String = "privilege_recovered") {
        val app = ctx.applicationContext
        if (!pendingDisableCleanup.get() || !isEnabled(app)) return
        disableIfIdleAsync(app, why)
    }

    /**
     * Crash-recovery cleanup when the app or [HostService] starts idle (or [VScreenAccessibilityService] binds idle)
     * with on-demand accessibility enabled. Coalesced via [recoveryInFlight] so at most one worker runs at a time.
     */
    fun cleanupStaleOnStartAsync(ctx: Context, why: String = "service_start", waitPrivMs: Long = RECOVER_WAIT_PRIV_MS) {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return
        if (!recoveryInFlight.compareAndSet(false, true)) return
        asyncRunner("a11y-on-demand-recover") {
            try {
                quiet("a11y-on-demand-recover:$why") {
                    val wait = Clock.Wait(waitPrivMs)
                    while (!privilegeReady() && !neededCheck() && isEnabled(app)) {
                        val left = wait.remainingMs(250L)
                        if (left == 0L) break
                        Thread.sleep(left)
                    }
                    if (isEnabled(app) && !neededCheck() && privilegeReady()) {
                        disableIfIdle(app, why)
                    } else if (isEnabled(app) && !neededCheck()) {
                        pendingDisableCleanup.set(true)
                    }
                }
            } finally {
                recoveryInFlight.set(false)
            }
        }
    }

    private fun waitConnected(waitMs: Long): Boolean {
        val wait = Clock.Wait(waitMs)
        while (true) {
            if (connectedCheck()) return true
            val left = wait.remainingMs(100L)
            if (left == 0L) return false
            Thread.sleep(left)
        }
    }
}
