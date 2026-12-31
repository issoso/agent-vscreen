package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.core.ExecAllowlist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pure JVM tests for [AccessibilityServicesList]: fail-closed parsing, Unicode Java class names,
 * anchored package names, short vs full component matching, order preservation, `accessibility_enabled`
 * 1->0 vs 1->1 transitions, malformed/injection rejection, and [ExecAllowlist] compliance.
 */
class AccessibilityServicesListTest {
    private val pkg = "com.kilon.agentvscreen"
    private val cls = "com.kilon.agentvscreen.host.VScreenAccessibilityService"
    private val full = "$pkg/$cls"
    private val shortForm = "$pkg/.host.VScreenAccessibilityService"
    private val otherShort = "com.other.app/.OtherService"
    private val otherFull = "net.third.party/net.third.party.Inner\$Service"
    private val unicodeShort = "com.taiwan.helper/.無障礙服務"
    private val unicodeFull = "org.intl.app/org.intl.app.СервисДоступа"
    private val ownApk = "/data/app/~~abc/com.kilon.agentvscreen-xyz/base.apk"

    @Test
    fun parseStrictHandlesNullBlankColonsAndUnicodeValidEntries() {
        assertEquals(emptyList<String>(), AccessibilityServicesList.parseStrict(null))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parseStrict(""))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parseStrict("   "))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parseStrict("null"))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parseStrict("NULL\n"))
        assertEquals(emptyList<String>(), AccessibilityServicesList.parseStrict(":::"))

        val parsed = AccessibilityServicesList.parseStrict("  $otherShort :: null : $otherFull : $unicodeShort : $unicodeFull ")
        assertEquals(listOf(otherShort, otherFull, unicodeShort, unicodeFull), parsed)
    }

    @Test
    fun parseStrictFailsClosedOnMultilineGarbageShellMetacharsAndEdgeCases() {
        val badInputs = listOf(
            "WARNING: something\n$otherShort",
            "$otherShort\n$otherFull",
            "$otherShort\r$otherFull",
            "$otherShort\u0000$otherFull",
            "cmd: Can't find service: settings",
            "$otherShort:com.evil.app/.Svc;id",
            "$otherShort:com.evil.app/\$(id)",
            "$otherShort:com.evil.app/`id`",
            "$otherShort:com.evil.app/..Evil",
            "$otherShort:no-slash",
            "$otherShort:/leading",
            "$otherShort:trailing/",
            "$otherShort:com.evil.app/a/b",
            "-leading.dash/.Svc",
            ".leading.dot/.Svc",
            "com.example.app/.TrailingDot.",
            "com.example.app/." + "A".repeat(513),
        )
        for (raw in badInputs) {
            assertNull("Expected fail-closed null for: $raw", AccessibilityServicesList.parseStrict(raw))
            assertNull("Expected withEnabled fail-closed null for: $raw", AccessibilityServicesList.withEnabled(raw, pkg, cls))
            assertNull("Expected withDisabled fail-closed null for: $raw", AccessibilityServicesList.withDisabled(raw, pkg, cls))
        }
        assertNull(AccessibilityServicesList.canonicalize("com.example.app/." + "A".repeat(513)))
    }

    @Test
    fun invalidTargetComponentThrowsIllegalArgumentException() {
        for ((badPkg, badCls) in listOf(
            "" to cls,
            "singleword" to cls,
            "com.evil;id" to cls,
            pkg to "",
            pkg to "..Bad",
            pkg to ".Svc;id",
        )) {
            try {
                AccessibilityServicesList.withEnabled(null, badPkg, badCls)
                fail("Expected IllegalArgumentException for withEnabled($badPkg, $badCls)")
            } catch (_: IllegalArgumentException) {
                // expected
            }
            try {
                AccessibilityServicesList.withDisabled(null, badPkg, badCls)
                fail("Expected IllegalArgumentException for withDisabled($badPkg, $badCls)")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun canonicalMatchingTreatsShortAndFullComponentFormsAsEqual() {
        assertEquals(full, AccessibilityServicesList.canonicalize(shortForm))
        assertEquals(full, AccessibilityServicesList.canonicalize(full))
        assertEquals("com.taiwan.helper/com.taiwan.helper.無障礙服務", AccessibilityServicesList.canonicalize(unicodeShort))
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
    fun withEnabledAppendsOnlyWhenAbsentPreservesUnicodeAndCollapsesDuplicatesInOrder() {
        val fromEmpty = AccessibilityServicesList.withEnabled(null, pkg, cls)!!
        assertTrue(fromEmpty.changed)
        assertTrue(fromEmpty.accessibilityEnabled)
        assertEquals(listOf(full), fromEmpty.services)
        assertEquals(full, fromEmpty.settingValue)

        val fromOthers = AccessibilityServicesList.withEnabled("$otherShort:$unicodeShort:$unicodeFull", pkg, cls)!!
        assertTrue(fromOthers.changed)
        assertTrue(fromOthers.accessibilityEnabled)
        assertEquals(listOf(otherShort, unicodeShort, unicodeFull, full), fromOthers.services)
        assertEquals("$otherShort:$unicodeShort:$unicodeFull:$full", fromOthers.settingValue)

        // Already present in full form: no duplicate, unchanged.
        val alreadyFull = AccessibilityServicesList.withEnabled("$otherShort:$full:$otherFull", pkg, cls)!!
        assertFalse(alreadyFull.changed)
        assertTrue(alreadyFull.accessibilityEnabled)
        assertEquals(listOf(otherShort, full, otherFull), alreadyFull.services)

        // Already present in short form: canonical match prevents duplicate, keeps original order.
        val alreadyShort = AccessibilityServicesList.withEnabled("$otherShort:$shortForm:$otherFull", pkg, cls)!!
        assertFalse(alreadyShort.changed)
        assertTrue(alreadyShort.accessibilityEnabled)
        assertEquals(listOf(otherShort, shortForm, otherFull), alreadyShort.services)

        // Pre-existing duplicate ($shortForm:$full) collapses to first-seen form ($shortForm).
        val shortFirst = AccessibilityServicesList.withEnabled("$otherShort:$shortForm:$full:$otherFull", pkg, cls)!!
        assertTrue(shortFirst.changed)
        assertTrue(shortFirst.accessibilityEnabled)
        assertEquals(listOf(otherShort, shortForm, otherFull), shortFirst.services)

        // Pre-existing duplicate ($full:$shortForm) collapses to first-seen form ($full).
        val fullFirst = AccessibilityServicesList.withEnabled("$otherShort:$full:$shortForm:$otherFull", pkg, cls)!!
        assertTrue(fullFirst.changed)
        assertTrue(fullFirst.accessibilityEnabled)
        assertEquals(listOf(otherShort, full, otherFull), fullFirst.services)
    }

    @Test
    fun withDisabledRemovesBothFormsPreservesUnicodeAndTransitionsAccessibilityEnabledZeroVsOne() {
        // Sole service (full form) -> empty list + delete + accessibility_enabled=0.
        val soleFull = AccessibilityServicesList.withDisabled(full, pkg, cls)!!
        assertTrue(soleFull.changed)
        assertFalse(soleFull.accessibilityEnabled)
        assertEquals(emptyList<String>(), soleFull.services)
        assertNull(soleFull.settingValue)
        val soleCmds = soleFull.commands()
        assertEquals(listOf("settings", "delete", "secure", "enabled_accessibility_services"), soleCmds[0].toList())
        assertEquals(listOf("settings", "put", "secure", "accessibility_enabled", "0"), soleCmds[1].toList())

        // Sole service (short form) -> empty list + delete + accessibility_enabled=0.
        val soleShort = AccessibilityServicesList.withDisabled(shortForm, pkg, cls)!!
        assertTrue(soleShort.changed)
        assertFalse(soleShort.accessibilityEnabled)
        assertEquals(emptyList<String>(), soleShort.services)

        // Multiple services including Unicode third-party services -> removes only ours, keeps accessibility_enabled=1.
        val mixed = AccessibilityServicesList.withDisabled("$shortForm:$otherShort:$unicodeShort:$full:$unicodeFull", pkg, cls)!!
        assertTrue(mixed.changed)
        assertTrue(mixed.accessibilityEnabled)
        assertEquals(listOf(otherShort, unicodeShort, unicodeFull), mixed.services)
        assertEquals("$otherShort:$unicodeShort:$unicodeFull", mixed.settingValue)
        val mixedCmds = mixed.commands()
        assertEquals(listOf("settings", "put", "secure", "enabled_accessibility_services", "$otherShort:$unicodeShort:$unicodeFull"), mixedCmds[0].toList())
        assertEquals(listOf("settings", "put", "secure", "accessibility_enabled", "1"), mixedCmds[1].toList())

        // Absent while other services exist -> unchanged, accessibility_enabled remains 1.
        val absentWithOthers = AccessibilityServicesList.withDisabled("$otherShort:$otherFull", pkg, cls)!!
        assertFalse(absentWithOthers.changed)
        assertTrue(absentWithOthers.accessibilityEnabled)
        assertEquals(listOf(otherShort, otherFull), absentWithOthers.services)

        // Already empty -> unchanged, accessibility_enabled=0.
        val alreadyEmpty = AccessibilityServicesList.withDisabled("null", pkg, cls)!!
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
            addAll(AccessibilityServicesList.withEnabled(null, pkg, cls)!!.commands())
            addAll(AccessibilityServicesList.withEnabled("$otherShort:$unicodeShort", pkg, cls)!!.commands())
            addAll(AccessibilityServicesList.withDisabled(full, pkg, cls)!!.commands())
            addAll(AccessibilityServicesList.withDisabled("$otherShort:$shortForm", pkg, cls)!!.commands())
        }
        assertNotNull(allCmds.firstOrNull())
        for (argv in allCmds) {
            val denied = ExecAllowlist.check(argv, null, null, pkg, ownApk)
            assertNull("Expected allowlist permit for ${argv.joinToString(" ")} but got: $denied", denied)
        }
    }
}
