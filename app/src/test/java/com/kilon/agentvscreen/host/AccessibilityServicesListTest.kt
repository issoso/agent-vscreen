package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.core.ExecAllowlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM tests for [AccessibilityServicesList]: parsing edge cases, short vs full component matching,
 * order preservation, `accessibility_enabled` 1->0 vs 1->1 transitions, malformed/injection filtering,
 * and [ExecAllowlist] compliance of all generated commands.
 */
class AccessibilityServicesListTest {
    private val pkg = "com.kilon.agentvscreen"
    private val cls = "com.kilon.agentvscreen.host.VScreenAccessibilityService"
    private val full = "$pkg/$cls"
    private val shortForm = "$pkg/.host.VScreenAccessibilityService"
    private val otherShort = "com.other.app/.OtherService"
    private val otherFull = "net.third.party/net.third.party.Inner\$Service"
    private val ownApk = "/data/app/~~abc/com.kilon.agentvscreen-xyz/base.apk"

    @Test
    fun parseHandlesNullBlankWhitespaceColonsAndUnsafeEntries() {
        assertEquals(emptyList<String>(), AccessibilityServicesList.parse(null))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parse(""))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parse("   "))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parse("null"))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parse("NULL\n"))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parse(":::"))

        val parsed = AccessibilityServicesList.parse("  $otherShort :: null : $otherFull : ")
        assertEquals(listOf(otherShort, otherFull), parsed)

        // Control chars, shell metacharacters, path traversal, and malformed tokens are stripped.
        val dirty = listOf(
            otherShort,
            "com.evil.app/.Svc;id",
            "com.evil.app/\$(id)",
            "com.evil.app/`id`",
            "com.evil.app/.Svc\nfoo",
            "com.evil.app/.Svc\u0000bar",
            "com.evil.app/..Evil",
            "no-slash",
            "/leading",
            "trailing/",
            "com.evil.app/a/b",
            otherFull,
        ).joinToString(":")
        assertEquals(listOf(otherShort, otherFull), AccessibilityServicesList.parse(dirty))
    }

    @Test
    fun canonicalMatchingTreatsShortAndFullComponentFormsAsEqual() {
        assertEquals(full, AccessibilityServicesList.canonicalize(shortForm))
        assertEquals(full, AccessibilityServicesList.canonicalize(full))
        assertTrue(AccessibilityServicesList.matches(full, pkg, cls))
        assertTrue(AccessibilityServicesList.matches(shortForm, pkg, cls))
        assertFalse(AccessibilityServicesList.matches(otherShort, pkg, cls))
        assertFalse(AccessibilityServicesList.matches("$pkg/.host.OtherService", pkg, cls))

        // Debug package suffix with unchanged class package matches its own full form only.
        val debugPkg = "$pkg.debug"
        val debugFull = "$debugPkg/$cls"
        assertTrue(AccessibilityServicesList.matches(debugFull, debugPkg, cls))
        assertFalse(AccessibilityServicesList.matches(full, debugPkg, cls))
        assertFalse(AccessibilityServicesList.matches(shortForm, debugPkg, cls))
    }

    @Test
    fun withEnabledAppendsOnlyWhenAbsentAndNeverDuplicatesShortOrFullForm() {
        val fromEmpty = AccessibilityServicesList.withEnabled(null, pkg, cls)
        assertTrue(fromEmpty.changed)
        assertTrue(fromEmpty.accessibilityEnabled)
        assertEquals(listOf(full), fromEmpty.services)
        assertEquals(full, fromEmpty.settingValue)

        val fromOthers = AccessibilityServicesList.withEnabled("$otherShort:$otherFull", pkg, cls)
        assertTrue(fromOthers.changed)
        assertTrue(fromOthers.accessibilityEnabled)
        assertEquals(listOf(otherShort, otherFull, full), fromOthers.services)
        assertEquals("$otherShort:$otherFull:$full", fromOthers.settingValue)

        // Already present in full form: no duplicate, unchanged.
        val alreadyFull = AccessibilityServicesList.withEnabled("$otherShort:$full:$otherFull", pkg, cls)
        assertFalse(alreadyFull.changed)
        assertTrue(alreadyFull.accessibilityEnabled)
        assertEquals(listOf(otherShort, full, otherFull), alreadyFull.services)

        // Already present in short form: canonical match prevents duplicate, keeps original order.
        val alreadyShort = AccessibilityServicesList.withEnabled("$otherShort:$shortForm:$otherFull", pkg, cls)
        assertFalse(alreadyShort.changed)
        assertTrue(alreadyShort.accessibilityEnabled)
        assertEquals(listOf(otherShort, shortForm, otherFull), alreadyShort.services)

        // Pre-existing duplicate (both short and full): collapses cleanly to single entry.
        val duplicated = AccessibilityServicesList.withEnabled("$otherShort:$shortForm:$full:$otherFull", pkg, cls)
        assertTrue(duplicated.changed)
        assertTrue(duplicated.accessibilityEnabled)
        assertEquals(listOf(otherShort, shortForm, otherFull), duplicated.services)
    }

    @Test
    fun withDisabledRemovesBothFormsAndTransitionsAccessibilityEnabledZeroVsOne() {
        // Sole service (full form) -> empty list + delete + accessibility_enabled=0.
        val soleFull = AccessibilityServicesList.withDisabled(full, pkg, cls)
        assertTrue(soleFull.changed)
        assertFalse(soleFull.accessibilityEnabled)
        assertEquals(emptyList<String>(), soleFull.services)
        assertNull(soleFull.settingValue)
        val soleCmds = soleFull.commands()
        assertEquals(listOf("settings", "delete", "secure", "enabled_accessibility_services"), soleCmds[0].toList())
        assertEquals(listOf("settings", "put", "secure", "accessibility_enabled", "0"), soleCmds[1].toList())

        // Sole service (short form) -> empty list + delete + accessibility_enabled=0.
        val soleShort = AccessibilityServicesList.withDisabled(shortForm, pkg, cls)
        assertTrue(soleShort.changed)
        assertFalse(soleShort.accessibilityEnabled)
        assertEquals(emptyList<String>(), soleShort.services)

        // Multiple services (both short & full duplicates of ours mixed with others) -> removes only ours, keeps accessibility_enabled=1.
        val mixed = AccessibilityServicesList.withDisabled("$shortForm:$otherShort:$full:$otherFull", pkg, cls)
        assertTrue(mixed.changed)
        assertTrue(mixed.accessibilityEnabled)
        assertEquals(listOf(otherShort, otherFull), mixed.services)
        assertEquals("$otherShort:$otherFull", mixed.settingValue)
        val mixedCmds = mixed.commands()
        assertEquals(listOf("settings", "put", "secure", "enabled_accessibility_services", "$otherShort:$otherFull"), mixedCmds[0].toList())
        assertEquals(listOf("settings", "put", "secure", "accessibility_enabled", "1"), mixedCmds[1].toList())

        // Absent while other services exist -> unchanged, accessibility_enabled remains 1.
        val absentWithOthers = AccessibilityServicesList.withDisabled("$otherShort:$otherFull", pkg, cls)
        assertFalse(absentWithOthers.changed)
        assertTrue(absentWithOthers.accessibilityEnabled)
        assertEquals(listOf(otherShort, otherFull), absentWithOthers.services)

        // Already empty -> unchanged, accessibility_enabled=0.
        val alreadyEmpty = AccessibilityServicesList.withDisabled("null", pkg, cls)
        assertFalse(alreadyEmpty.changed)
        assertFalse(alreadyEmpty.accessibilityEnabled)
        assertEquals(emptyList<String>(), alreadyEmpty.services)
    }

    @Test
    fun allGeneratedCommandsArePermittedByExecAllowlist() {
        val allCmds = buildList {
            add(AccessibilityServicesList.getServicesCommand())
            add(AccessibilityServicesList.getEnabledFlagCommand())
            add(AccessibilityServicesList.disableFlagCommand())
            addAll(AccessibilityServicesList.withEnabled(null, pkg, cls).commands())
            addAll(AccessibilityServicesList.withEnabled("$otherShort:$otherFull", pkg, cls).commands())
            addAll(AccessibilityServicesList.withDisabled(full, pkg, cls).commands())
            addAll(AccessibilityServicesList.withDisabled("$otherShort:$shortForm", pkg, cls).commands())
        }
        for (argv in allCmds) {
            val denied = ExecAllowlist.check(argv, null, null, pkg, ownApk)
            assertNull("Expected allowlist permit for ${argv.joinToString(" ")} but got: $denied", denied)
        }
    }
}
