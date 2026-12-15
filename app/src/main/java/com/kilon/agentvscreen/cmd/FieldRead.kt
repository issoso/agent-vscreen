package com.kilon.agentvscreen.cmd

import android.graphics.Bitmap
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Change
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.Guard
import com.kilon.agentvscreen.core.VScreenDisplay
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.host.UserAsk
import com.kilon.agentvscreen.tr
import org.json.JSONObject

/** A borrowed, immutable display bitmap. Only the open picker holds it across interactions. */
internal class FieldCapture(
    val frame: Bitmap, val page: FieldPage, val generation: Long,
    private val words: List<com.kilon.agentvscreen.core.VScreenOcr.Item>? = null,
) {
    fun verify(sid: String, match: FieldMatch) {
        if (match.frameVersion != page.version) fieldChanged()
        verify(sid)
    }

    internal fun visualContains(cell: El): Boolean {
        fun normalized(text: String) = ScreenText.clean(text, maxLen = 0).filterNot(Char::isWhitespace)
        val found = words.orEmpty().filter { item ->
            cell.box.contains(item.box.centerX(), item.box.centerY())
        }.sortedBy { it.box.left }.joinToString("") { it.text }
        return found.isNotBlank() && normalized(found) == normalized(cell.text)
    }

    internal fun visualProof(step: QueryTap, hit: El): Boolean = visualContains(hit) &&
        page.routeContext().singleOrNull { it.text == step.marker }?.let { visualContains(it) } == true

    internal fun visualContext(): List<El> = words.orEmpty().map {
        El(0, ScreenText.clean(it.text, maxLen = 0), it.box, false)
    }

    fun verify(sid: String) {
        val d = fieldDisplay(sid, generation)
        if (page.activity != checkedActivity(d, sid)) fieldChanged()
        d.catchUp()
        if (fieldDisplay(sid, generation) !== d) fieldChanged()
        // The entire observation must remain valid: a new duplicate label elsewhere matters
        // even if every pixel in the original three boxes is unchanged.
        if (!Change.identical(frame, d.latestFrame()) ||
            d.hasPendingFrame || fieldDisplay(sid, generation) !== d) fieldChanged()
    }
}

private fun fieldDisplay(sid: String, generation: Long): VScreenDisplay {
    val d = BackgroundOperation.previewDisplayFor(sid) ?: fieldChanged()
    val state = BackgroundOperation.state.value
    if (d.displayId <= 0 || d.generation != generation || state.displayId != d.displayId ||
        state.generation != generation || d.parked || state.powerSaving || state.userStopped ||
        com.kilon.agentvscreen.host.ThermalGuard.ocrPaused) fieldChanged()
    return d
}

private fun checkedActivity(d: VScreenDisplay, sid: String): String {
    val activity = VScreenShell.topActivity(d.displayId)?.takeIf { '/' in it } ?: fieldChanged()
    Guard.require(Guard.Act.READ, activity.substringBefore('/'), sid)
    if (VScreenShell.secureWindowOn(d.displayId) != false)
        throw ActionError("NO_FRAME", tr(S.field_unavailable))
    return activity
}

internal fun VScreenOffloadHandler.captureField(sid: String, generation: Long, onlyPackage: String? = null): FieldCapture {
    val d = fieldDisplay(sid, generation)
    val before = checkedActivity(d, sid)
    if (onlyPackage != null && before.substringBefore('/') != onlyPackage)
        throw QueryRefusal("APP_CHANGED", tr(S.local_query_wrong_page))
    d.catchUp()
    val snap = snapshot(d, fields = true)
    val frame = snap.frame ?: throw ActionError("NO_FRAME", tr(S.field_unavailable))
    if (snap.staleNote != null || before != snap.activity || before != checkedActivity(d, sid) ||
        fieldDisplay(sid, generation) !== d) fieldChanged()
    val latest = d.latestFrame() ?: fieldChanged()
    if (!Change.identical(frame, latest) || d.hasPendingFrame) fieldChanged()
    return FieldCapture(frame, FieldPage(before, snap.els, snap.version, Clock.wallMs()), generation, snap.items.takeIf { onlyPackage != null })
}

internal fun fieldKey(args: OffloadArgs): String {
    val key = args.getAll("field").singleOrNull()
    val pictureOptions = CommandSpec.of("look")!!.allOpts.any {
        it.name != "field" && (args.get(it.name) != null || args.hasFlag(it.name))
    }
    if (args.hasFlag("field") || key.isNullOrBlank() || args.positional.isNotEmpty() || pictureOptions)
        throw ActionError("INVALID_ARGS", tr(S.field_usage))
    return key
}

internal fun VScreenOffloadHandler.readField(sid: String?, args: OffloadArgs): NativeOffloadResult {
    val key = fieldKey(args)
    val id = key.removePrefix("f").substringBefore('-').toIntOrNull() ?: fieldChanged()
    val question = UserAsk.byId(id) ?: fieldChanged()
    val ticket = question.fieldTicket ?: fieldChanged()
    val call = Call.current() ?: fieldChanged()
    val session = sid ?: fieldChanged()
    val generation = question.fieldGeneration ?: fieldChanged()
    ticket.requireRule(key, call, session, generation)
    fieldDisplay(session, generation)
    return BackgroundOperation.agentAction(session, generation, isRead = true, describe = tr(S.field_read)) { d ->
        val rule = ticket.requireRule(key, call, session, d.generation)
        val captured = captureField(session, d.generation)
        val match = captured.page.resolve(rule)
        captured.verify(session, match)
        if (call.cancelled) throw ActionError("CANCELLED", tr(S.mcp_tasks_task_cancelled))
        if (question.fieldTicket !== ticket) fieldChanged()
        ticket.requireRule(key, call, session, d.generation)
        ok(args, JSONObject().put("field", match.result(key)))
    }
}

/** Data shown only in the phone UI. A saved query never issues an alpha1 ticket. */
internal data class QueryReading(val label: String, val value: String, val checkedAt: Long, val source: String)

/** A refusal for the local dialog, never a public command or wire-level result code. */
internal class QueryRefusal(val code: String, message: String) : RuntimeException(message)
internal sealed interface QueryRun {
    data class Read(val value: QueryReading, val dispatched: Int) : QueryRun
    data class Halt(val code: String, val step: Int?, val dispatched: Int, val canRepair: Boolean) : QueryRun
}

internal interface QueryPort {
    fun check()
    fun sample(): FieldPage
    fun authorizeTap(step: QueryTap, hit: El)
    fun tap(hit: El)
    fun verifyRead(match: FieldMatch)
    fun settledWait()
}

/** No hidden routes, generative choices, arbitrary scripts, or continuation after a failed input. */
internal object LocalQueryEngine {
    fun run(revision: QueryRevision, option: Int, port: QueryPort): QueryRun {
        var index: Int? = null
        var sent = 0
        var locating = false
        val output = revision.outputs.getOrNull(option) ?: return QueryRun.Halt("INVALID_ARGS", null, 0, false)
        val pkg = output.activity.substringBefore('/')
        try { LocalQueries.verify(pkg, revision.taps, revision.outputs) }
        catch (_: IllegalArgumentException) { return QueryRun.Halt("INVALID_ARGS", null, 0, false) }
        try {
            fun <T> resolve(previous: QueryTap?, expected: String, read: (FieldPage) -> T): T {
                // Only observations may retry after a tap. If anything explicitly refuses
                // input (scope, Stop, auth, secure content, ambiguity), never treat it as loading.
                val attempts = if (previous == null) 1 else 3
                repeat(attempts) { i ->
                    port.check()
                    val page = try { port.sample() } catch (e: ActionError) {
                        // The picture can still be settling just after a confirmed input. Retry
                        // capture only, never a stale value/type decision or an uncertain gesture.
                        if (e.code != "STALE_ELEMENT" || i + 1 >= attempts) throw e
                        port.settledWait()
                        return@repeat
                    }
                    if (page.activity.substringBefore('/') != pkg)
                        throw QueryRefusal("APP_CHANGED", tr(S.local_query_wrong_page))
                    try {
                        if (page.activity != expected ||
                            (previous != null && previous.activity == expected && page.containsMarker(previous.marker)))
                            throw ActionError("NOT_AT_START", tr(S.local_query_wrong_page))
                        return read(page)
                    } catch (e: ActionError) {
                        if (i + 1 >= attempts || e.code !in setOf("NOT_AT_START", "NOT_FOUND")) throw e
                    }
                    port.settledWait()
                }
                error("unreachable")
            }
            var previous: QueryTap? = null
            for ((i, step) in revision.taps.withIndex()) {
                index = i
                locating = true
                val hit = resolve(previous, step.activity) { it.routeTarget(step) }
                locating = false
                port.authorizeTap(step, hit)
                port.check()
                // A dispatch that throws may have reached Android. Count the attempt and never retry it.
                sent++
                port.tap(hit)
                previous = step
            }
            index = null
            locating = false
            val match = resolve(previous, output.activity) { it.resolve(output) }
            port.verifyRead(match)
            port.check()
            return QueryRun.Read(QueryReading(output.label, match.value.text, match.checkedAt,
                if (match.value.fromA11y) "accessibility" else "ocr"), sent)
        } catch (e: QueryRefusal) {
            return QueryRun.Halt(e.code, index, sent, locating && index != null && e.code == "UNSAFE_STEP")
        } catch (e: ActionError) {
            val repair = locating && index != null && e.code in setOf("NOT_FOUND", "AMBIGUOUS", "NOT_AT_START")
            return QueryRun.Halt(e.code, index, sent, repair)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return QueryRun.Halt("CANCELLED", index, sent, false)
        } catch (_: Exception) {
            return QueryRun.Halt("QUERY_FAILED", index, sent, false)
        }
    }
}

private fun refuseQuery(code: String, text: Int): Nothing = throw QueryRefusal(code, tr(text))

/** Only a local foreground dialog calls this function; the shared queue still admits one screen writer. */
internal fun runLocalQuery(
    context: android.content.Context, item: LocalQuery, option: Int, generation: Long, epoch: Long,
    cancelled: () -> Boolean,
): QueryRun {
    if (Call.current() != null) return QueryRun.Halt("SCOPE_DENIED", null, 0, false)
    val sid = com.kilon.agentvscreen.core.ManualScreen.SESSION
    val control = com.kilon.agentvscreen.core.Control
    val handler = VScreenOffloadHandler(context.applicationContext)
    val wait = Clock.Wait(30_000L)
    return try {
        VScreenOffloadHandler.localQueryQueue(cancelled) {
            if (cancelled()) refuseQuery("CANCELLED", S.local_query_cancelled)
            if (!LocalQueries.sameRevision(context, item) || LocalQueries.signer(context, item.pkg) != item.signer)
                refuseQuery("STALE_QUERY", S.local_query_stale)
            BackgroundOperation.withManualQuery(generation, epoch) { plan ->
                val isRead = item.current.taps.isEmpty()
                BackgroundOperation.agentAction(sid, generation, isRead = isRead, describe = tr(S.local_query_title), recordAction = false) { d ->
                    var sampled: FieldCapture? = null
                    var allowed: QueryTap? = null
                    val port = object : QueryPort {
                        override fun check() {
                            if (cancelled() || Thread.currentThread().isInterrupted) refuseQuery("CANCELLED", S.local_query_cancelled)
                            if (wait.remainingMs() == 0L) refuseQuery("QUERY_TIMEOUT", S.local_query_timeout)
                            if (!BackgroundOperation.manualQueryReady(BackgroundOperation.state.value, generation, plan, held = false))
                                refuseQuery("CONTROL_CHANGED", S.local_query_own_screen)
                            if (!LocalQueries.sameRevision(context, item) || LocalQueries.signer(context, item.pkg) != item.signer)
                                refuseQuery("STALE_QUERY", S.local_query_stale)
                            control.admitInput()
                        }
                        override fun sample(): FieldPage {
                            val capture = with(handler) { captureField(sid, generation, item.pkg) }
                            sampled = capture
                            allowed = null
                            return capture.page
                        }
                        override fun authorizeTap(step: QueryTap, hit: El) {
                            val capture = checkNotNull(sampled)
                            val pkg = item.pkg
                            if (Guard.require(Guard.Act.INPUT, pkg, sid) is Guard.Verdict.Ask)
                                refuseQuery("CONFIRM_PENDING", S.local_query_needs_manual)
                            verifyLocalButton(context, d, capture, step, hit)
                            capture.verify(sid)
                            allowed = step
                        }
                        override fun tap(hit: El) {
                            val step = checkNotNull(allowed)
                            val frame = checkNotNull(sampled)
                            allowed = null
                            check()
                            // Recheck app rules at injection, after the visual proof and any disk/binder work.
                            if (Guard.require(Guard.Act.INPUT, item.pkg, sid) is Guard.Verdict.Ask)
                                refuseQuery("CONFIRM_PENDING", S.local_query_needs_manual)
                            frame.verify(sid)
                            control.admitInput()
                            if (cancelled()) refuseQuery("CANCELLED", S.local_query_cancelled)
                            if (VScreenShell.topActivity(d.displayId) != step.activity) fieldChanged()
                            val outcome = VScreenShell.tap(d.displayId, hit.box.centerX(), hit.box.centerY())
                            if (!outcome.ok) throw ActionError(outcome.code, tr(S.local_query_unknown_effect))
                        }
                        override fun verifyRead(match: FieldMatch) = checkNotNull(sampled).verify(sid, match)
                        override fun settledWait() {
                            val n = wait.remainingMs(260L)
                            if (n <= 0L) refuseQuery("QUERY_TIMEOUT", S.local_query_timeout)
                            Thread.sleep(n)
                        }
                    }
                    LocalQueryEngine.run(item.current, option, port)
                }
            }
        }
    } catch (e: QueryRefusal) {
        QueryRun.Halt(e.code, null, 0, false)
    } catch (e: ActionError) {
        QueryRun.Halt(e.code, null, 0, false)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        QueryRun.Halt("CANCELLED", null, 0, false)
    } catch (_: Exception) {
        QueryRun.Halt("QUERY_FAILED", null, 0, false)
    }
}

/** Fail closed rather than tapping in an unverified app, room, dialog, input or risk decision. */
private fun verifyLocalButton(
    context: android.content.Context, d: VScreenDisplay, capture: FieldCapture, step: QueryTap, hit: El,
) {
    val pkg = step.activity.substringBefore('/')
    if (!capture.visualProof(step, hit) || VScreenShell.isProtected(pkg))
        refuseQuery("UNSAFE_STEP", S.local_query_not_a_button)
    val tree = com.kilon.agentvscreen.core.A11yTree.snapshot(d.displayId)
    if (!tree.readable || tree.nodes.any { n ->
        n.children.size != n.info.childCount ||
            n.visible && (n.editable || n.password || (n.info.packageName?.toString() != pkg &&
                android.graphics.Rect.intersects(d.toFrame(n.box), hit.box)))
        }) refuseQuery("UNSAFE_STEP", S.local_query_not_a_button)
    fun exact(text: CharSequence?) = text?.toString()?.let { ScreenText.clean(it, maxLen = 0).trim() }
    val candidates = tree.nodes.filter { n -> n.visible && n.info.packageName?.toString() == pkg && exact(n.info.text) == step.target }
    val n = candidates.singleOrNull() ?: refuseQuery("UNSAFE_STEP", S.local_query_not_a_button)
    if (!n.info.refresh() || !n.info.isVisibleToUser || !n.info.isEnabled || !n.info.isClickable ||
        n.info.isEditable || n.info.isPassword || n.info.isCheckable || n.info.isScrollable ||
        n.info.packageName?.toString() != pkg || exact(n.info.text) != step.target ||
        d.toFrame(android.graphics.Rect().also { n.info.getBoundsInScreen(it) }) != hit.box)
        refuseQuery("UNSAFE_STEP", S.local_query_not_a_button)
    // Classify in the same live window. Query execution cannot itself answer a new consent.
    val contextEls = capture.page.routeContext() + capture.visualContext()
    if (evaluatePayGuardContext(context, pkg, step.target, hit.box.centerY(), contextEls) != null)
        refuseQuery("CONFIRM_PENDING", S.local_query_needs_manual)
}


internal data class QueryRepairChoices(val markers: List<String>, val targets: List<String>)

private fun requireRepairScreen(context: android.content.Context, item: LocalQuery, generation: Long, epoch: Long) {
    check(Call.current() == null)
    if (!BackgroundOperation.manualQueryReady(BackgroundOperation.state.value, generation, epoch, held = true))
        refuseQuery("CONTROL_CHANGED", S.local_query_own_screen)
    if (!LocalQueries.sameRevision(context, item) || LocalQueries.signer(context, item.pkg) != item.signer)
        refuseQuery("STALE_QUERY", S.local_query_stale)
}

internal fun previewQueryRepair(
    context: android.content.Context, item: LocalQuery, index: Int, generation: Long, epoch: Long,
): QueryRepairChoices = VScreenOffloadHandler.localQueryQueue({ Thread.currentThread().isInterrupted }) {
    requireRepairScreen(context, item, generation, epoch)
    val existing = item.current.taps.getOrNull(index) ?: refuseQuery("INVALID_ARGS", S.local_query_not_a_button)
    val sid = com.kilon.agentvscreen.core.ManualScreen.SESSION
    val capture = with(VScreenOffloadHandler(context.applicationContext)) { captureField(sid, generation, item.pkg) }
    if (existing.activity != capture.page.activity) refuseQuery("NOT_AT_START", S.local_query_wrong_page)
    val cells = capture.page.routeContext().groupBy { it.text }.values.mapNotNull { it.singleOrNull() }
        .filter { it.fromA11y && LocalQueries.text(it.text) && capture.visualContains(it) }
    capture.verify(sid)
    requireRepairScreen(context, item, generation, epoch)
    QueryRepairChoices(cells.filter { it.plain }.map { it.text }.take(24),
        cells.filter { it.clickable && it.checked == null && !it.editable }.map { it.text }.take(24))
}

internal fun saveQueryRepair(
    context: android.content.Context, item: LocalQuery, index: Int, step: QueryTap, generation: Long, epoch: Long,
): LocalQuery = VScreenOffloadHandler.localQueryQueue({ Thread.currentThread().isInterrupted }) {
    requireRepairScreen(context, item, generation, epoch)
    LocalQueries.repairPlan(item, index, step)
    val sid = com.kilon.agentvscreen.core.ManualScreen.SESSION
    val d = fieldDisplay(sid, generation)
    if (Guard.require(Guard.Act.INPUT, item.pkg, sid) is Guard.Verdict.Ask) refuseQuery("CONFIRM_PENDING", S.local_query_needs_manual)
    val capture = with(VScreenOffloadHandler(context.applicationContext)) { captureField(sid, generation, item.pkg) }
    verifyLocalButton(context, d, capture, step, capture.page.routeTarget(step))
    capture.verify(sid)
    requireRepairScreen(context, item, generation, epoch)
    LocalQueries.repair(context, item, index, step)
}


/** The lesson's draft stays a lesson. Saving a query stores only the explicitly reviewed literals. */
internal fun saveLocalQueryFromLesson(
    context: android.content.Context, lesson: Teach.Result, name: String,
    markers: List<String>, rules: List<FieldRule>, reviewedEpoch: Long, cancelled: () -> Boolean,
): LocalQuery = VScreenOffloadHandler.localQueryQueue(cancelled) {
    fun checkReview() {
        if (cancelled()) refuseQuery("CANCELLED", S.local_query_cancelled)
        if (Teach.result !== lesson || com.kilon.agentvscreen.core.Control.epoch != reviewedEpoch ||
            lesson.session != com.kilon.agentvscreen.core.ManualScreen.SESSION || lesson.ask != null || lesson.askId != null)
            refuseQuery("CONTROL_CHANGED", S.local_query_stale)
    }
    checkReview()
    val pkg = checkNotNull(lesson.app)
    val proof = checkNotNull(lesson.query)
    val taps = proof.reviewed(markers)
    LocalQueries.verify(pkg, taps, rules)
    require(rules.all { it.activity == proof.activity })
    val signer = LocalQueries.signer(context, pkg) ?: refuseQuery("STALE_QUERY", S.local_query_stale)
    val captured = with(VScreenOffloadHandler(context.applicationContext)) { captureField(lesson.session, proof.generation, pkg) }
    rules.forEach { captured.page.resolve(it) }
    captured.verify(lesson.session)
    checkReview()
    LocalQueries.create(context, name, pkg, signer, taps, rules)
}
