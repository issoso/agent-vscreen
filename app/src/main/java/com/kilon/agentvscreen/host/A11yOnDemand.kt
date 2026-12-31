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
 * - Cleans up any stale entry left from a previous crash when `HostService` starts idle or when the user
 *   switches this option on while idle.
 */
object A11yOnDemand {
    private const val TAG = "A11yOnDemand"
    private const val PREF_FILE = "agent_vscreen"
    private const val KEY_ENABLED = "a11y_on_demand"
    private const val CONNECT_WAIT_MS = 2_500L
    private const val RECOVER_WAIT_PRIV_MS = 5_000L
    private const val MANAGED_DISABLE_WINDOW_MS = 15_000L

    private val opsLock = Any()
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile var lastEvent: String? = null; private set
    @Volatile private var lastManagedDisableMonoMs: Long = 0L

    // Test seams (default to production implementations).
    @Volatile internal var shellRunner: (Array<String>, Long) -> ShizukuManager.ProcessResult =
        { argv, timeoutMs -> VScreenShell.run(argv, timeoutMs) }
    @Volatile internal var privilegeReady: () -> Boolean = { Privileged.isReady() }
    @Volatile internal var connectedCheck: () -> Boolean = { VScreenAccessibilityService.getInstance() != null }
    @Volatile internal var neededCheck: () -> Boolean = { BackgroundOperation.isAccessibilityNeeded() }

    internal fun resetForTest() {
        shellRunner = { argv, timeoutMs -> VScreenShell.run(argv, timeoutMs) }
        privilegeReady = { Privileged.isReady() }
        connectedCheck = { VScreenAccessibilityService.getInstance() != null }
        neededCheck = { BackgroundOperation.isAccessibilityNeeded() }
        _enabled.value = false
        lastEvent = null
        lastManagedDisableMonoMs = 0L
    }

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    fun load(ctx: Context): Boolean {
        val on = prefs(ctx).getBoolean(KEY_ENABLED, false)
        _enabled.value = on
        return on
    }

    fun isEnabled(ctx: Context): Boolean = load(ctx)

    fun setEnabled(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        prefs(app).edit().putBoolean(KEY_ENABLED, on).apply()
        _enabled.value = on
        lastEvent = if (on) "enabled by user" else "disabled by user"
        AppLogger.info(TAG, "on-demand accessibility set to $on")
        if (on) disableIfIdleAsync(app, "setting_enabled")
    }

    /** True shortly after this class intentionally turned accessibility off (so [A11yHeal.onLost] ignores it). */
    fun wasRecentlyDisabledByUs(windowMs: Long = MANAGED_DISABLE_WINDOW_MS): Boolean {
        val at = lastManagedDisableMonoMs
        if (at <= 0L) return false
        val elapsed = Clock.monoMs() - at
        return elapsed in 0L..windowMs
    }

    /**
     * Ensure Agent-VScreen's accessibility service is enabled and connected for an active background screen.
     * No-op returning `false` when on-demand mode is OFF. Returns `true` when connected.
     */
    fun ensureEnabled(ctx: Context, why: String, waitMs: Long = CONNECT_WAIT_MS): Boolean {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return false
        if (connectedCheck()) return true
        synchronized(opsLock) {
            if (!isEnabled(app)) return false
            if (connectedCheck()) return true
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
            val cmds = plan.commands()
            val listRes = shellRunner(cmds[0], 5_000L)
            val flagRes = shellRunner(cmds[1], 5_000L)
            if (listRes.exitCode != 0 || flagRes.exitCode != 0) {
                val err = (if (listRes.exitCode != 0) listRes else flagRes).combined.take(120)
                lastEvent = "enable failed ($why): $err"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val ok = waitConnected(waitMs)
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
    fun disableIfIdle(ctx: Context, why: String, force: Boolean = false): Boolean {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return false
        synchronized(opsLock) {
            if (!isEnabled(app)) return false
            if (!force && neededCheck()) {
                lastEvent = "disable skipped ($why): screen active"
                return false
            }
            if (!privilegeReady()) {
                lastEvent = "disable skipped ($why): privilege not ready"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val getRes = shellRunner(AccessibilityServicesList.getServicesCommand(), 5_000L)
            if (getRes.exitCode != 0) {
                lastEvent = "disable aborted ($why): failed to read settings (${getRes.combined.take(80)})"
                AppLogger.warning(TAG, lastEvent!!)
                return false
            }
            val plan = AccessibilityServicesList.withDisabled(getRes.stdout, app.packageName, VScreenAccessibilityService::class.java.name)
            if (plan.changed) {
                lastManagedDisableMonoMs = Clock.monoMs()
                val cmds = plan.commands()
                val listRes = shellRunner(cmds[0], 5_000L)
                val flagRes = shellRunner(cmds[1], 5_000L)
                val ok = listRes.exitCode == 0 && flagRes.exitCode == 0
                lastEvent = if (ok) "disabled ($why): remaining=${plan.services.size}" else "disable failed ($why): ${listRes.combined.take(80)}"
                AppLogger.info(TAG, lastEvent!!)
                return ok
            }
            if (plan.services.isEmpty()) {
                val flagGetRes = shellRunner(AccessibilityServicesList.getEnabledFlagCommand(), 5_000L)
                if (flagGetRes.exitCode == 0 && flagGetRes.stdout.trim() == "1") {
                    lastManagedDisableMonoMs = Clock.monoMs()
                    val flagRes = shellRunner(AccessibilityServicesList.disableFlagCommand(), 5_000L)
                    val ok = flagRes.exitCode == 0
                    lastEvent = if (ok) "cleared stale accessibility_enabled ($why)" else "clear flag failed ($why): ${flagRes.combined.take(80)}"
                    AppLogger.info(TAG, lastEvent!!)
                    return ok
                }
            }
            lastEvent = "already off ($why): remaining=${plan.services.size}"
            return true
        }
    }

    fun disableIfIdleAsync(ctx: Context, why: String, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return
        Thread({
            quiet("a11y-on-demand-off:$why") { disableIfIdle(app, why, force) }
        }, "a11y-on-demand-off").apply { isDaemon = true }.start()
    }

    /**
     * Crash-recovery cleanup when [HostService] starts idle with on-demand accessibility enabled.
     * Waits briefly for privilege (e.g. Shizuku binder or Root startup) before cleaning up any stale entry.
     */
    fun cleanupStaleOnStartAsync(ctx: Context, why: String = "service_start") {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return
        Thread({
            quiet("a11y-on-demand-recover:$why") {
                val wait = Clock.Wait(RECOVER_WAIT_PRIV_MS)
                while (!privilegeReady() && !neededCheck()) {
                    val left = wait.remainingMs(250L)
                    if (left == 0L) break
                    Thread.sleep(left)
                }
                if (isEnabled(app) && !neededCheck() && privilegeReady()) {
                    disableIfIdle(app, why)
                }
            }
        }, "a11y-on-demand-recover").apply { isDaemon = true }.start()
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
