package com.kilon.agentvscreen.cmd

import android.content.Context
import android.graphics.Rect
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Control
import com.kilon.agentvscreen.core.ManualScreen
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalQueryTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val pkg = "com.kilon.avstorture"
    private val activity = "$pkg/.SceneActivity"
    private val sign = "a".repeat(64)
    private val a = QueryTap(activity, "自习服务入口", "选择馆区")
    private val b = QueryTap(activity, "请选择馆区", "东馆三层座位")
    private val rule = FieldRule(activity, "东馆三层", "靠窗区", true, "个")
    private val other = rule.copy(label = "安静区")
    private val rev = QueryRevision(1, listOf(a, b), listOf(rule, other))
    private fun cell(t: String, b: Rect, clickable: Boolean = false, tree: Boolean = true) =
        El(0, t, b, tree, clickable = clickable)
    private fun heading(text: String) = cell(text, Rect(8, 2, 250, 32))
    private fun button(text: String, y: Int = 40) = cell(text, Rect(20, y, 140, y + 20), clickable = true)
    private fun page(vararg cells: El, act: String = activity) = FieldPage(act, cells.toList(), 1L, 1234L)
    private fun first(s: QueryTap = a) = page(heading(s.marker), button(s.target))
    private fun second(s: QueryTap = b) = page(heading(s.marker), button(s.target))
    private fun result(v: String = "3个", secondValue: String = "12个", marker: String = rule.page, ocr: Boolean = false) = page(
        heading(marker).copy(fromA11y = !ocr),
        cell(rule.label, Rect(8, 48, 60, 67), tree = !ocr), cell(v, Rect(190, 48, 240, 67), tree = !ocr),
        cell(other.label, Rect(8, 75, 60, 95), tree = !ocr), cell(secondValue, Rect(180, 75, 240, 95), tree = !ocr),
    )
    private class FixturePort(fixture: List<FieldPage>) : QueryPort {
        private val pages = ArrayDeque(fixture)
        val attempted = mutableListOf<String>()
        var samples = 0
        val unstableSamples = mutableSetOf<Int>()
        var waits = 0
        var authCode: String? = null
        var inputError: String? = null
        var readError: String? = null
        var takeoverAfter: Int? = null
        var hide = false
        override fun check() {
            if (hide) throw ActionError("CANCELLED", "")
            if (takeoverAfter == attempted.size) throw ActionError("CONTROL_CHANGED", "")
        }
        override fun sample(): FieldPage {
            samples++
            if (samples in unstableSamples) throw ActionError("STALE_ELEMENT", "")
            // The last page stays on screen, as a real page does while nothing taps it.
            return if (pages.size > 1) pages.removeFirst() else pages.first()
        }
        override fun authorizeTap(step: QueryTap, hit: El) {
            assertEquals(step.target, hit.text)
            authCode?.let { throw ActionError(it, "") }
        }
        override fun tap(hit: El, dispatched: () -> Unit) {
            attempted += hit.text
            dispatched()
            inputError?.let { throw ActionError(it, "") }
        }
        override fun verifyRead(match: FieldMatch) { readError?.let { throw ActionError(it, "") } }
        override fun settledWait(look: Int) { waits++ }
    }

    @Test fun typedRouteReadsOnlyTheChosenResultFromFreshFinalPage() {
        val port = FixturePort(listOf(first(), second(), result("0个")))
        val done = LocalQueryEngine.run(rev, 0, port) as QueryRun.Read
        assertEquals(listOf(a.target, b.target), port.attempted)
        assertEquals(3, port.samples)
        assertEquals(2, done.dispatched)
        assertEquals(QueryReading(rule.label, "0个", 1234L, "accessibility"), done.value)
    }

    @Test fun secondChoiceIsBoundedAndOnlyTheChosenLabelLeavesTheResolver() {
        val port = FixturePort(listOf(first(), second(), result("8个", "2个", ocr = true)))
        val value = (LocalQueryEngine.run(rev, 1, port) as QueryRun.Read).value
        assertEquals(QueryReading(other.label, "2个", 1234L, "ocr"), value)
        val invalid = FixturePort(emptyList())
        assertEquals("INVALID_ARGS", (LocalQueryEngine.run(rev, 2, invalid) as QueryRun.Halt).code)
        assertEquals(0, invalid.samples)
    }

    @Test fun directReadDoesNotTakeAnyInputPath() {
        val port = FixturePort(listOf(result("18个", ocr = true)))
        val done = LocalQueryEngine.run(rev.copy(taps = emptyList()), 0, port) as QueryRun.Read
        assertEquals("18个", done.value.value)
        assertTrue(port.attempted.isEmpty())
    }

    @Test fun wrongStartStopsBeforeAnyTapAndNeverNavigatesToTheStartItself() {
        val port = FixturePort(listOf(second()))
        // Not on the start page: nothing to repair here, the user goes back to the start.
        assertEquals(QueryRun.Halt("NOT_AT_START", null, 0, false), LocalQueryEngine.run(rev, 0, port))
        assertEquals(LocalQueryEngine.LOOKS, port.samples)
        assertEquals(LocalQueryEngine.LOOKS - 1, port.waits)
        assertTrue(port.attempted.isEmpty())
    }

    @Test fun differentAppStopsEvenIfItHasIdenticalWordsAndDoesNotRetry() {
        val port = FixturePort(listOf(page(heading(a.marker), button(a.target), act = "org.example.elsewhere/.Home")))
        assertEquals(QueryRun.Halt("APP_CHANGED", 0, 0, false), LocalQueryEngine.run(rev, 0, port))
        assertTrue(port.attempted.isEmpty())
    }

    @Test fun duplicateTargetsAndAnOcrOnlyTargetNeverTurnIntoInput() {
        val duplicate = FixturePort(listOf(page(heading(a.marker), button(a.target), button(a.target, 90))))
        assertEquals(QueryRun.Halt("AMBIGUOUS", 0, 0, true), LocalQueryEngine.run(rev, 0, duplicate))
        val canvas = FixturePort(listOf(page(heading(a.marker), button(a.target).copy(fromA11y = false))))
        assertEquals(QueryRun.Halt("UNSAFE_STEP", 0, 0, true), LocalQueryEngine.run(rev, 0, canvas))
        assertTrue(duplicate.attempted.isEmpty() && canvas.attempted.isEmpty())
    }

    @Test fun aPrivateInputMaskCannotBecomeAButton() {
        val port = FixturePort(listOf(page(heading(a.marker), button(a.target),
            button("excluded").copy(editable = true, password = true))))
        assertEquals("NOT_FOUND", (LocalQueryEngine.run(rev, 0, port) as QueryRun.Halt).code)
        assertTrue(port.attempted.isEmpty())
    }

    @Test fun onlyObservationsRetryWhileTheNextPageLoads() {
        val port = FixturePort(listOf(first(), first(), second(), result("8个")))
        val done = LocalQueryEngine.run(rev, 0, port) as QueryRun.Read
        assertEquals("8个", done.value.value)
        assertEquals(1, port.waits)
        assertEquals(listOf(a.target, b.target), port.attempted)
    }

    @Test fun changingFrameIsResampledAndAFrameThatNeverSettlesIsNeverTapped() {
        val after = FixturePort(listOf(first(), second(), result())).apply { unstableSamples += 2 }
        assertTrue(LocalQueryEngine.run(rev, 0, after) is QueryRun.Read)
        assertEquals(listOf(a.target, b.target), after.attempted)
        assertEquals(1, after.waits)
        val before = FixturePort(listOf(first())).apply { unstableSamples += 1..LocalQueryEngine.LOOKS }
        assertEquals(QueryRun.Halt("STALE_ELEMENT", 0, 0, false), LocalQueryEngine.run(rev, 0, before))
        assertTrue(before.attempted.isEmpty())
    }

    @Test fun sameActivityWithBothPagesVisibleHasNotMadeAnApprovedTransition() {
        // The next title was already on the start page, and the start page never went away.
        val start = page(heading(a.marker), cell(b.marker, Rect(9, 65, 240, 86)), button(a.target, 100))
        val both = page(heading(a.marker), cell(b.marker, Rect(9, 65, 240, 86)), button(b.target))
        val port = FixturePort(listOf(start, both))
        assertEquals(QueryRun.Halt("PAGE_NOT_REACHED", 0, 1, false), LocalQueryEngine.run(rev, 0, port))
        assertEquals(listOf(a.target), port.attempted)
    }

    @Test fun missingConfirmationAndAnUncertainInputNeverAreRetried() {
        val blocked = FixturePort(listOf(first())).apply { authCode = "CONFIRM_PENDING" }
        assertEquals(QueryRun.Halt("CONFIRM_PENDING", 0, 0, false), LocalQueryEngine.run(rev, 0, blocked))
        assertTrue(blocked.attempted.isEmpty())
        val uncertain = FixturePort(listOf(first())).apply { inputError = "INPUT_FAILED" }
        assertEquals(QueryRun.Halt("INPUT_FAILED", 0, 1, false), LocalQueryEngine.run(rev, 0, uncertain))
        assertEquals(listOf(a.target), uncertain.attempted)
        assertEquals(0, uncertain.waits)
    }

    @Test fun userTakeoverStopsImmediatelyAndResultMustBeReverified() {
        val port = FixturePort(listOf(first(), second())).apply { takeoverAfter = 1 }
        assertEquals(QueryRun.Halt("CONTROL_CHANGED", 1, 1, false), LocalQueryEngine.run(rev, 0, port))
        assertEquals(1, port.samples)
        val stale = FixturePort(listOf(result())).apply { readError = "STALE_ELEMENT" }
        assertEquals(QueryRun.Halt("STALE_ELEMENT", null, 0, false), LocalQueryEngine.run(rev.copy(taps = emptyList()), 0, stale))
    }

    @Test fun differentUnitAndWrongEndPageNeverReturnPreviousValue() {
        val unit = FixturePort(listOf(first(), second(), result("5分钟")))
        assertEquals(QueryRun.Halt("STALE_ELEMENT", null, 2, false), LocalQueryEngine.run(rev, 0, unit))
        val gone = List(3) { result("8个", marker = "东馆四层") }
        val mismatch = FixturePort(listOf(first(), second()) + gone)
        assertEquals(QueryRun.Halt("PAGE_NOT_REACHED", 1, 2, false), LocalQueryEngine.run(rev, 0, mismatch))
        assertEquals(listOf(a.target, b.target), mismatch.attempted)
    }

    @Test fun selectionDoesNotSupportMixedOutputPagesTypesUnitsOrFreeFormSteps() {
        val invalid = listOf(
            listOf(rule, rule),
            listOf(rule, other.copy(unit = "分钟")),
            listOf(rule, other.copy(page = "西馆一层")),
            listOf(rule, other.copy(activity = "$pkg/.Other")),
            listOf(rule, other.copy(numeric = false)),
        )
        invalid.forEach { rules ->
            assertThrows(IllegalArgumentException::class.java) { LocalQueries.verify(pkg, rev.taps, rules) }
        }
        val unchanged = b.copy(marker = rule.page)
        assertThrows(IllegalArgumentException::class.java) { LocalQueries.verify(pkg, listOf(a, unchanged), rev.outputs) }
        assertThrows(IllegalArgumentException::class.java) { LocalQueries.verify(pkg, listOf(a.copy(target = a.marker)), rev.outputs) }
    }

    @Test fun lessonProofRequiresExactNamedTapNotLegacyFuzzyOrUnobservedSteps() {
        val line = TeachLine("tap something", "text:请选择馆区", "fixture", "tap", at = 28 to 52,
            words = a.target, snap = TeachSnap(pkg, listOf(heading(a.marker), button(a.target)), activity))
        val finish = TeachSnap(pkg, emptyList(), activity)
        assertEquals(listOf(a), queryLesson(41, pkg, finish, listOf(line))!!.reviewed(listOf(a.marker)))
        for (unsupported in listOf(line.copy(kind = "press"), line.copy(kind = "type"), line.copy(at = 999 to 999),
            line.copy(check = "check first"), line.copy(snap = null), line.copy(words = null),
            line.copy(snap = TeachSnap(pkg, listOf(heading(a.marker), button(a.target), button(a.target,90)), activity)))) {
            assertNull(queryLesson(41, pkg, finish, listOf(unsupported)))
        }
        assertNull(queryLesson(41, pkg, TeachSnap("net.other.fixture", emptyList(), "net.other.fixture/.Page"), listOf(line)))
    }

    @Test fun localStoreRoundTripsOnlyRulesAndKeepsLegacySharedSegmentUntouched() {
        val m = com.kilon.agentvscreen.core.VScreenMap
        m.init(ctx)
        val old = m.saveSegment(pkg, "old-route", "tap existing", taught = true)
        val item = LocalQueries.create(ctx, "图书馆余量", pkg, sign, rev.taps, rev.outputs)
        assertEquals(listOf(item), LocalQueries.list(ctx))
        val file = java.io.File(ctx.noBackupFilesDir, "vscreen-local-queries.json")
        val payload = file.readText()
        for (hidden in listOf("frame_version", "value", "checked_at", "token", "screenshot", "old-route", "tap existing", "coords")) {
            assertFalse(payload.contains(hidden))
        }
        assertEquals(old.json().toString(), m.segment(pkg, old.name)!!.json().toString())
        assertNull(m.segment(pkg, item.name))
        LocalQueries.delete(ctx, item)
        assertTrue(LocalQueries.list(ctx).isEmpty())
        assertNotNull(m.segment(pkg, old.name))
        assertTrue(m.deleteSegment(pkg, old.name))
    }

    @Test fun oneStepRepairCreatesNewRevisionAndOriginalRollbackDoesNotDiscardTheRepair() {
        val item = LocalQueries.create(ctx, "repair-fixture", pkg, sign, rev.taps, rev.outputs)
        val retarget = b.copy(target = "新东馆余量入口")
        val fixed = LocalQueries.repair(ctx, item, 1, retarget)
        assertEquals(2, fixed.active)
        assertEquals(1, fixed.current.parent)
        assertEquals(rev, fixed.revisions.first())
        assertEquals(listOf(a, retarget), fixed.current.taps)
        assertEquals(rev.outputs, fixed.current.outputs)
        assertThrows(IllegalStateException::class.java) { LocalQueries.repair(ctx, item, 0, a.copy(target = "another")) }
        val old = LocalQueries.activate(ctx, fixed, 1)
        assertEquals(rev, old.current)
        val repairA = LocalQueries.repair(ctx, old, 0, a.copy(target = "新馆区"))
        assertEquals(1, repairA.current.parent)
        assertEquals(listOf("新馆区", b.target), repairA.current.taps.map { it.target })
        assertEquals(listOf(a, retarget), repairA.revisions[1].taps)
        assertEquals(listOf(repairA), LocalQueries.list(ctx))
    }

    @Test fun earlierRunStopsAtChangedStepAndNewRevisionReadsTheSameResult() {
        val new = b.copy(target = "新东馆余量入口")
        val frames = List(3) { second(new) }
        val originalRun = FixturePort(listOf(first()) + frames)
        assertEquals(QueryRun.Halt("NOT_FOUND", 1, 1, true), LocalQueryEngine.run(rev, 0, originalRun))
        assertEquals(listOf(a.target), originalRun.attempted)
        val item = LocalQueries.create(ctx, "new-target-fixture", pkg, sign, rev.taps, rev.outputs)
        val fixed = LocalQueries.repair(ctx, item, 1, new)
        val fixedRun = FixturePort(listOf(first(), second(new), result("18个")))
        assertEquals("18个", (LocalQueryEngine.run(fixed.current, 0, fixedRun) as QueryRun.Read).value.value)
        assertEquals(listOf(a.target, new.target), fixedRun.attempted)
        val back = LocalQueries.activate(ctx, fixed, 1)
        assertEquals(rev, back.current)
    }

    @Test fun malformedStorageIsSetAsideAndNeverBlocksNewQueries() {
        val file = java.io.File(ctx.noBackupFilesDir, "vscreen-local-queries.json")
        val impossible = """{"schema":999,"queries":[]}"""
        file.writeText(impossible)
        LocalQueries.seenSetAside()
        assertTrue(LocalQueries.list(ctx).isEmpty())
        assertEquals(1, LocalQueries.setAside)
        assertEquals(impossible, java.io.File(ctx.noBackupFilesDir, "vscreen-local-queries.broken.json").readText())
        LocalQueries.seenSetAside()
        val item = LocalQueries.create(ctx, "after-broken", pkg, sign, rev.taps, rev.outputs)
        assertEquals(listOf(item), LocalQueries.list(ctx))
        assertEquals(0, LocalQueries.setAside)
        LocalQueries.delete(ctx, item)
    }

    @Test fun duplicateNameAndFullStoreAreRefusedWithTheirOwnCodes() {
        val first = LocalQueries.create(ctx, "same-name", pkg, sign, rev.taps, rev.outputs)
        val taken = assertThrows(QueryRefusal::class.java) { LocalQueries.create(ctx, "same-name", pkg, sign, rev.taps, rev.outputs) }
        assertEquals("NAME_TAKEN", taken.code)
        val more = (1..15).map { LocalQueries.create(ctx, "q$it", pkg, sign, rev.taps, rev.outputs) }
        val full = assertThrows(QueryRefusal::class.java) { LocalQueries.create(ctx, "q16", pkg, sign, rev.taps, rev.outputs) }
        assertEquals("FULL", full.code)
        (more + first).forEach { LocalQueries.delete(ctx, LocalQueries.list(ctx).first { q -> q.id == it.id }) }
    }

    @Test fun revisionHistoryKeepsTheActiveAndTheRepairedRevision() {
        val revs = (1..9).map { rev.copy(number = it, parent = if (it == 1) 0 else 1) }
        val kept = LocalQueries.keep(revs, 9)
        assertEquals(LocalQueries.MAX_REVISIONS, kept.size)
        assertTrue(kept.any { it.number == 1 } && kept.any { it.number == 9 })
        assertFalse(kept.any { it.number == 2 })
    }

    @Test fun storedRevisionCannotChangeTwoStepsOrTheOutput() {
        val orig = LocalQuery("126388dd-b14a-4992-8dfb-db0a915a787b", "fixture", pkg, sign, 2, 2, listOf(rev,
            rev.copy(number = 2, parent = 1, taps = listOf(a.copy(target = "one"), b.copy(target = "two")))))
        assertThrows(IllegalArgumentException::class.java) { LocalQueries.decode(LocalQueries.encode(listOf(orig))) }
        val changed = orig.copy(revisions = listOf(rev, rev.copy(number = 2, parent = 1, outputs = listOf(rule.copy(label = "new")))))
        assertThrows(IllegalArgumentException::class.java) { LocalQueries.decode(LocalQueries.encode(listOf(changed))) }
        val extra = LocalQueries.encode(emptyList()).put("command", "act anything")
        assertThrows(IllegalArgumentException::class.java) { LocalQueries.decode(extra) }
    }

    @Test fun callerHasNoLocalQueryToolOrQueueCapability() {
        assertNull(CommandSpec.of("local_query"))
        assertNull(CommandSpec.of("query"))
        val item = LocalQueries.create(ctx, "scope-fixture", pkg, sign, rev.taps, rev.outputs)
        val remote = Call("fixture-session", "fixture-token")
        Call.with(remote) {
            assertThrows(IllegalStateException::class.java) {
                VScreenOffloadHandler.localQueryQueue({ false }) { error("must not enter") }
            }
            assertEquals(QueryRun.Halt("SCOPE_DENIED", null, 0, false), runLocalQuery(ctx, item, 0, 1L, 1L) { false })
        }
    }

    @Test fun manualLeaseAdmissionRejectsOtherOwnersPressedStopOrObsoleteEpoch() {
        val s = BackgroundOperation.State(enabled = true, connection = BackgroundOperation.Connection.READY,
            ownerSessionId = ManualScreen.SESSION, takeoverSessionId = ManualScreen.SESSION, displayId = 7, generation = 8)
        val e = Control.epoch
        val ready = { st: BackgroundOperation.State -> BackgroundOperation.manualQueryReady(st, 8, e, held = true) }
        assertTrue(ready(s))
        for (st in listOf(s.copy(userStopped = true), s.copy(ownerSessionId = "agent"), s.copy(generation = 9),
            s.copy(displayId = 0), s.copy(enabled = false), s.copy(powerSaving = true), s.copy(idle = true),
            s.copy(takeoverSessionId = null))) assertFalse(ready(st))
        assertFalse(BackgroundOperation.manualQueryReady(s, 8, e - 1, held = true))
    }

    @Test fun cancelledQueueDoesNotEnter() {
        val e = assertThrows(ActionError::class.java) {
            VScreenOffloadHandler.localQueryQueue({ true }) { error("must not run") }
        }
        assertEquals("CANCELLED", e.code)
    }
}
