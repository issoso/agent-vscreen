package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.core.PackageNames

/**
 * Pure, JVM-testable parser and command planner for Android's colon-separated
 * `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` list and `accessibility_enabled` flag.
 *
 * Fail-closed on unexpected/multi-line/corrupted `settings get` output so a broken read never
 * overwrites or wipes third-party user accessibility services. Handles short (`pkg/.Sub`) and
 * full (`pkg/pkg.Sub`) component equivalence as well as valid Unicode Java class names, preserves
 * every other user service in its original order and formatting, and sets `accessibility_enabled=0`
 * when no services remain.
 */
object AccessibilityServicesList {
    private val COMPONENT_PKG_RE = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")

    data class Transition(
        val services: List<String>,
        val changed: Boolean,
        val accessibilityEnabled: Boolean,
    ) {
        /** Value for `settings put secure enabled_accessibility_services`, or `null` when the key should be deleted. */
        val settingValue: String? get() = services.takeIf { it.isNotEmpty() }?.joinToString(":")

        /**
         * Exact `argv` sequence for `VScreenShell.run` (directly executed without a shell interpreter and
         * permitted by `ExecAllowlist`).
         */
        fun commands(): List<Array<String>> {
            val v = settingValue
            val listCmd = if (v == null) {
                arrayOf("settings", "delete", "secure", "enabled_accessibility_services")
            } else {
                arrayOf("settings", "put", "secure", "enabled_accessibility_services", v)
            }
            val flagCmd = arrayOf("settings", "put", "secure", "accessibility_enabled", if (accessibilityEnabled) "1" else "0")
            return listOf(listCmd, flagCmd)
        }
    }

    fun getServicesCommand(): Array<String> =
        arrayOf("settings", "get", "secure", "enabled_accessibility_services")

    fun getEnabledFlagCommand(): Array<String> =
        arrayOf("settings", "get", "secure", "accessibility_enabled")

    fun disableFlagCommand(): Array<String> =
        arrayOf("settings", "put", "secure", "accessibility_enabled", "0")

    /**
     * Fail-closed parser for `settings get secure enabled_accessibility_services` stdout.
     *
     * Returns:
     * - `emptyList()` when unset (`null`, blank, or `"null"`).
     * - Ordered list of valid component strings (preserving original formatting) when every non-blank
     *   entry parses cleanly on a single line.
     * - `null` when stdout is multi-line, contains control characters, or contains any unparseable token
     *   (callers MUST abort without writing settings to avoid clobbering unknown third-party entries).
     */
    fun parseStrict(raw: String?): List<String>? {
        if (raw == null) return emptyList()
        if (raw.contains('\u0000')) return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("null", ignoreCase = true)) return emptyList()
        if (trimmed.contains('\n') || trimmed.contains('\r')) return null
        val out = ArrayList<String>()
        for (part in trimmed.split(':')) {
            val s = part.trim()
            if (s.isEmpty() || s.equals("null", ignoreCase = true)) continue
            if (canonicalize(s) == null) return null
            out += s
        }
        return out
    }

    /** Convenience lenient wrapper returning an empty list on parse failure; prefer [parseStrict] before writes. */
    fun parse(raw: String?): List<String> = parseStrict(raw).orEmpty()

    /**
     * Canonicalize a component string (`pkg/.Cls` or `pkg/full.Cls`) to `pkg/full.Cls`, or return `null`
     * if it is malformed or contains unsafe characters (whitespace, control chars, `..`, shell punctuation).
     */
    fun canonicalize(entry: String): String? {
        val s = entry.trim()
        if (s.isEmpty() || s.length > 512) return null
        if (s.contains("..")) return null
        val slash = s.indexOf('/')
        if (slash <= 0 || slash != s.lastIndexOf('/') || slash == s.lastIndex) return null
        val pkg = s.substring(0, slash)
        val cls = s.substring(slash + 1)
        if (!COMPONENT_PKG_RE.matches(pkg) || !isValidClassName(cls)) return null
        val fullCls = if (cls.startsWith(".")) pkg + cls else cls
        return "$pkg/$fullCls"
    }

    private fun isValidClassName(cls: String): Boolean {
        if (cls.isEmpty() || cls.endsWith(".") || cls.contains("..")) return false
        val body = if (cls.startsWith(".")) cls.substring(1) else cls
        if (body.isEmpty()) return false
        for (seg in body.split('.')) {
            if (seg.isEmpty()) return false
            var i = 0
            while (i < seg.length) {
                val cp = seg.codePointAt(i)
                if (Character.isISOControl(cp) || Character.isIdentifierIgnorable(cp) || Character.isWhitespace(cp)) {
                    return false
                }
                val ok = if (i == 0) Character.isJavaIdentifierStart(cp) else Character.isJavaIdentifierPart(cp)
                if (!ok) return false
                i += Character.charCount(cp)
            }
        }
        return true
    }

    /** Build the canonical `pkg/full.Cls` component string for a target package and class name. */
    fun canonicalComponent(pkg: String, cls: String): String? {
        val p = pkg.trim()
        val c = cls.trim()
        if (!PackageNames.isValid(p)) return null
        return canonicalize("$p/$c")
    }

    /** True when [entry] refers to the same accessibility service component as ([pkg], [cls]) in short or full form. */
    fun matches(entry: String, pkg: String, cls: String): Boolean {
        val target = canonicalComponent(pkg, cls) ?: return false
        val actual = canonicalize(entry) ?: return false
        return actual == target
    }

    /**
     * Plan enabling ([pkg], [cls]): appends the canonical component only if absent, collapses any duplicate
     * entries of our service, preserves all other services in exact order, and sets `accessibility_enabled=1`.
     * Returns `null` (fail-closed) if [raw] cannot be parsed cleanly.
     */
    fun withEnabled(raw: String?, pkg: String, cls: String): Transition? {
        val target = requireNotNull(canonicalComponent(pkg, cls)) { "Invalid accessibility component: $pkg/$cls" }
        val current = parseStrict(raw) ?: return null
        var matchCount = 0
        val deduped = ArrayList<String>(current.size + 1)
        for (entry in current) {
            if (matches(entry, pkg, cls)) {
                matchCount++
                if (matchCount == 1) deduped += entry
            } else {
                deduped += entry
            }
        }
        return if (matchCount == 0) {
            deduped += target
            Transition(services = deduped, changed = true, accessibilityEnabled = true)
        } else {
            Transition(services = deduped, changed = matchCount > 1, accessibilityEnabled = true)
        }
    }

    /**
     * Plan disabling ([pkg], [cls]): removes all matching forms (short and full) of our service while preserving
     * every other service in exact order. Sets `accessibilityEnabled = false` (`0`) when no services remain, or
     * `true` (`1`) when other services remain.
     * Returns `null` (fail-closed) if [raw] cannot be parsed cleanly.
     */
    fun withDisabled(raw: String?, pkg: String, cls: String): Transition? {
        requireNotNull(canonicalComponent(pkg, cls)) { "Invalid accessibility component: $pkg/$cls" }
        val current = parseStrict(raw) ?: return null
        val remaining = current.filterNot { matches(it, pkg, cls) }
        return Transition(
            services = remaining,
            changed = remaining.size != current.size,
            accessibilityEnabled = remaining.isNotEmpty(),
        )
    }
}
