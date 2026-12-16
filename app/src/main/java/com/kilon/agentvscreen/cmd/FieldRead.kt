package com.kilon.agentvscreen.cmd

import android.graphics.Bitmap
import android.graphics.Rect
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
        verify(sid, match.anchors)
    }

    internal fun visualContains(cell: El): Boolean {
        fun normalized(text: String) = ScreenText.clean(text, maxLen = 0).filterNot(Char::isWhitespace)
        val found = words.orEmpty().filter { item ->
            cell.box.contains(item.box.centerX(), item.box.centerY())
        }.sortedBy { it.box.left }.joinToString("") { it.text }
        return found.isNotBlank() && normalized(found) == normalized(cell.text)
    }

    /** The drawn words agree with the tree for the page marker and the button (or each word of a row). */
    internal fun visualProof(step: QueryTap, hit: El): Boolean =
        (if (hit.textBoxes.isEmpty()) visualContains(hit) else page.innerShown(hit)) &&
            page.routeContext().singleOrNull { it.text == step.marker }?.let { visualContains(it) } == true

    /** What must not change by a single pixel before a tap: the marker, the button and the words on it. */
    internal fun anchors(step: QueryTap, hit: El): List<Rect> =
        listOfNotNull(page.routeContext().singleOrNull { it.text == step.marker }?.box, hit.box) + hit.textBoxes

    internal fun visualContext(): List<El> = words.orEmpty().map {
        El(0, ScreenText.clean(it.text, maxLen = 0), it.box, false)
    }

    /**
     * The reviewed boxes ([anchors]) must be pixel-identical in the newest picture; the rest of the page may
     * only have settled (a clock or a spinner). A new label elsewhere cannot move or change what was read.
     */
    fun verify(sid: String, anchors: List<Rect>) {
        val d = fieldDisplay(sid, generation)
        if (page.activity != checkedActivity(d, sid)) fieldChanged()
        d.catchUp()
        if (fieldDisplay(sid, generation) !== d) fieldChanged()
        if (!Change.identicalIn(frame, d.latestFrame(), anchors) ||
            d.hasPendingFrame || fieldDisplay(sid, generation) !== d) fieldChanged()
    }
}

/** Inside a screen action: the screen was woken (and unparked) by the action itself. */
private fun fieldDisplay(sid: String, generation: Long): VScreenDisplay {
    val d = BackgroundOperation.previewDisplayFor(sid) ?: fieldChanged()
    val state = BackgroundOperation.state.value
    if (d.displayId <= 0 || d.generation != generation || state.displayId != d.displayId ||
        state.generation != generation) fieldChanged()
    if (state.userStopped) throw ActionError("USER_STOPPED", BackgroundOperation.userStoppedMessage())
    if (com.kilon.agentvscreen.host.ThermalGuard.ocrPaused)
        throw ActionError("NO_FRAME", com.kilon.agentvscreen.core.VScreenOcr.thermalLine())
    if (d.parked || state.powerSaving) throw ActionError("NO_FRAME", tr(S.field_unavailable))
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
    // The page has settled; the boxes a reading depends on are compared exactly once they are known.
    val latest = d.latestFrame() ?: fieldChanged()
    if (!Change.identicalIn(frame, latest, emptyList()) || d.hasPendingFrame) fieldChanged()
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
    // An idle screen is parked: the action below wakes it, like any other look.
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
    /** [dispatched] runs immediately before the input is handed to Android, never earlier. */
    fun tap(hit: El, dispatched: () -> Unit)
    fun verifyRead(match: FieldMatch)
    /** Pause before look number [look] (1, 2, …) of the same page; longer each time. */
    fun settledWait(look: Int)
}

/**
 * No hidden routes, generative choices, arbitrary scripts, or continuation after a failed input.
 *
 * The run starts only on the first reviewed page; it never navigates there itself. A step can be
 * repaired only when the run stood on that step's page (same activity and marker) and its button was
 * missing, duplicated or not safe. After a tap, the next page must prove the tap did something: its
 * marker was not there before, or the tapped page is gone. If that never shows, the tap is reported,
 * not offered for repair: what is wrong may be any later page.
 */
internal object LocalQueryEngine {
    /** Looks at one page while it loads: about five seconds in all with [settleMs]. */
    const val LOOKS = 8
    private val settling = setOf("STALE_ELEMENT", "NOT_FOUND", "AMBIGUOUS", "NOT_AT_START")
    private val repairable = setOf("NOT_FOUND", "AMBIGUOUS", "UNSAFE_STEP")

    fun run(revision: QueryRevision, option: Int, port: QueryPort): QueryRun {
        var index: Int? = null
        var sent = 0
        var onStepPage = false
        var previous: QueryTap? = null
        var lastTap = -1
        var nextShownBefore = false
        val output = revision.outputs.getOrNull(option) ?: return QueryRun.Halt("INVALID_ARGS", null, 0, false)
        val pkg = output.activity.substringBefore('/')
        try { LocalQueries.verify(pkg, revision.taps, revision.outputs) }
        catch (_: IllegalArgumentException) { return QueryRun.Halt("INVALID_ARGS", null, 0, false) }
        fun notReached(): QueryRun = if (previous == null) QueryRun.Halt("NOT_AT_START", null, 0, false)
            else QueryRun.Halt("PAGE_NOT_REACHED", lastTap, sent, false)
        try {
            fun <T> look(read: (FieldPage) -> T): T {
                var last: Exception? = null
                for (n in 0 until LOOKS) {
                    if (n > 0) port.settledWait(n)
                    port.check()
                    onStepPage = false
                    val page = try { port.sample() } catch (e: ActionError) {
                        if (e.code != "STALE_ELEMENT") throw e
                        last = e; continue
                    }
                    if (page.activity.substringBefore('/') != pkg)
                        throw QueryRefusal("APP_CHANGED", tr(S.local_query_wrong_page))
                    try { return read(page) } catch (e: ActionError) {
                        if (e.code !in settling) throw e
                        last = e
                    } catch (e: QueryRefusal) {
                        // A button can be covered by a page still sliding in; a refusal of any other kind is final.
                        if (e.code != "UNSAFE_STEP") throw e
                        last = e
                    }
                }
                throw checkNotNull(last)
            }
            fun arrive(page: FieldPage, activity: String, marker: String) {
                val p = previous
                val shown = page.shows(activity, marker) &&
                    (p == null || !nextShownBefore || !page.shows(p.activity, p.marker))
                if (!shown) throw ActionError("NOT_AT_START", tr(S.local_query_wrong_page))
            }
            for ((i, step) in revision.taps.withIndex()) {
                index = i
                val (page, hit) = look { page ->
                    arrive(page, step.activity, step.marker)
                    onStepPage = true
                    val hit = page.routeTarget(step)
                    port.authorizeTap(step, hit)
                    page to hit
                }
                onStepPage = false
                port.check()
                val next = revision.taps.getOrNull(i + 1)?.let { it.activity to it.marker } ?: (output.activity to output.page)
                nextShownBefore = page.shows(next.first, next.second)
                // A dispatch that throws may have reached Android. Count it and never retry it.
                port.tap(hit) { sent++ }
                previous = step
                lastTap = i
            }
            index = null
            val match = look { page ->
                arrive(page, output.activity, output.page)
                page.resolve(output).also { port.verifyRead(it) }
            }
            port.check()
            return QueryRun.Read(QueryReading(output.label, match.value.text, match.checkedAt,
                if (match.value.fromA11y) "accessibility" else "ocr"), sent)
        } catch (e: QueryRefusal) {
            return QueryRun.Halt(e.code, index, sent, onStepPage && index != null && e.code in repairable)
        } catch (e: ActionError) {
            if (e.code == "NOT_AT_START") return notReached()
            return QueryRun.Halt(e.code, index, sent, onStepPage && index != null && e.code in repairable)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return QueryRun.Halt("CANCELLED", index, sent, false)
        } catch (_: Exception) {
            return QueryRun.Halt("QUERY_FAILED", index, sent, false)
        }
    }
}

private fun refuseQuery(code: String, text: Int): Nothing = throw QueryRefusal(code, tr(text))

/** Pauses between looks at a loading page: 260 ms, then longer, up to 1.2 s. */
internal fun settleMs(look: Int): Long = (260L * (look + 1) / 2 + 130L).coerceIn(260L, 1_200L)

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
    fun checkQuery() {
        if (!LocalQueries.sameRevision(context, item)) refuseQuery("STALE_QUERY", S.local_query_stale)
        if (LocalQueries.signer(context, item.pkg) != item.signer) refuseQuery("SIGNER_CHANGED", S.local_query_signer_changed)
    }
    return try {
        VScreenOffloadHandler.localQueryQueue(cancelled) {
            if (cancelled()) refuseQuery("CANCELLED", S.local_query_cancelled)
            checkQuery()
            BackgroundOperation.withManualQuery(generation, epoch) { plan ->
                val isRead = item.current.taps.isEmpty()
                BackgroundOperation.agentAction(sid, generation, isRead = isRead, describe = tr(S.local_query_title), recordAction = false) { d ->
                    var sampled: FieldCapture? = null
                    var allowed: Pair<QueryTap, List<Rect>>? = null
                    val port = object : QueryPort {
                        override fun check() {
                            if (cancelled() || Thread.currentThread().isInterrupted) refuseQuery("CANCELLED", S.local_query_cancelled)
                            if (wait.remainingMs() == 0L) refuseQuery("QUERY_TIMEOUT", S.local_query_timeout)
                            if (!BackgroundOperation.manualQueryReady(BackgroundOperation.state.value, generation, plan, held = false))
                                refuseQuery("CONTROL_CHANGED", S.local_query_own_screen)
                            checkQuery()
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
                            val anchors = capture.anchors(step, hit)
                            capture.verify(sid, anchors)
                            allowed = step to anchors
                        }
                        override fun tap(hit: El, dispatched: () -> Unit) {
                            val (step, anchors) = checkNotNull(allowed)
                            val frame = checkNotNull(sampled)
                            allowed = null
                            check()
                            // Recheck app rules at injection, after the visual proof and any disk/binder work.
                            if (Guard.require(Guard.Act.INPUT, item.pkg, sid) is Guard.Verdict.Ask)
                                refuseQuery("CONFIRM_PENDING", S.local_query_needs_manual)
                            frame.verify(sid, anchors)
                            control.admitInput()
                            if (cancelled()) refuseQuery("CANCELLED", S.local_query_cancelled)
                            if (VScreenShell.topActivity(d.displayId) != step.activity) fieldChanged()
                            dispatched()
                            val outcome = VScreenShell.tap(d.displayId, hit.box.centerX(), hit.box.centerY())
                            if (!outcome.ok) throw ActionError(outcome.code, tr(S.local_query_unknown_effect))
                        }
                        override fun verifyRead(match: FieldMatch) = checkNotNull(sampled).verify(sid, match)
                        override fun settledWait(look: Int) {
                            val n = wait.remainingMs(settleMs(look))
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

/** The words a wordless clickable node takes from the plain text inside it, as the report names it. */
private fun innerWords(node: com.kilon.agentvscreen.core.A11yTree.Node): String {
    val words = ArrayList<String>()
    fun walk(n: com.kilon.agentvscreen.core.A11yTree.Node) {
        n.children.forEach { c ->
            if (!c.visible) return@forEach
            val i = c.info
            if (i.isClickable || i.isEditable || i.isCheckable || i.isScrollable || i.isPassword) return@forEach
            walk(c)
            c.words?.let { w -> tidy(w).let { (kind, text) -> if (kind == ElKind.TEXT) words += text } }
        }
    }
    walk(node)
    return containerWords(words)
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
    val row = hit.textBoxes.isNotEmpty()
    // A text button says the words itself; a row or card is named by the plain words inside it.
    fun named(n: com.kilon.agentvscreen.core.A11yTree.Node) =
        if (row) n.info.text.isNullOrBlank() && n.info.contentDescription.isNullOrBlank() && innerWords(n) == step.target
        else exact(n.info.text) == step.target
    val candidates = tree.nodes.filter { n ->
        n.visible && n.info.packageName?.toString() == pkg && (!row || d.toFrame(n.box) == hit.box) && named(n)
    }
    val n = candidates.singleOrNull() ?: refuseQuery("UNSAFE_STEP", S.local_query_not_a_button)
    if (!n.info.refresh() || !n.info.isVisibleToUser || !n.info.isEnabled || !n.info.isClickable ||
        n.info.isEditable || n.info.isPassword || n.info.isCheckable || n.info.isScrollable ||
        n.info.packageName?.toString() != pkg || !named(n) ||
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
    if (!LocalQueries.sameRevision(context, item)) refuseQuery("STALE_QUERY", S.local_query_stale)
    if (LocalQueries.signer(context, item.pkg) != item.signer) refuseQuery("SIGNER_CHANGED", S.local_query_signer_changed)
}

internal fun previewQueryRepair(
    context: android.content.Context, item: LocalQuery, index: Int, generation: Long, epoch: Long,
): QueryRepairChoices = VScreenOffloadHandler.localQueryQueue({ Thread.currentThread().isInterrupted }) {
    requireRepairScreen(context, item, generation, epoch)
    val existing = item.current.taps.getOrNull(index) ?: refuseQuery("INVALID_ARGS", S.local_query_not_a_button)
    val sid = com.kilon.agentvscreen.core.ManualScreen.SESSION
    val capture = with(VScreenOffloadHandler(context.applicationContext)) { captureField(sid, generation, item.pkg) }
    // Only the page the run stopped on: the same activity, still showing the step's marker.
    if (!capture.page.shows(existing.activity, existing.marker)) refuseQuery("NOT_AT_START", S.local_query_wrong_page)
    fun once(els: List<El>) = els.groupBy { it.text }.values.mapNotNull { it.singleOrNull() }
        .filter { it.fromA11y && LocalQueries.text(it.text) }
    val markers = once(capture.page.routeContext()).filter { it.plain && capture.visualContains(it) }
    val targets = once(capture.page.routeTargets()).filter {
        it.clickable && it.checked == null && !it.editable &&
            (if (it.textBoxes.isEmpty()) capture.visualContains(it) else capture.page.innerShown(it))
    }
    capture.verify(sid, emptyList())
    requireRepairScreen(context, item, generation, epoch)
    QueryRepairChoices(markers.map { it.text }.take(24), targets.map { it.text }.take(24))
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
    val hit = capture.page.routeTarget(step)
    verifyLocalButton(context, d, capture, step, hit)
    capture.verify(sid, capture.anchors(step, hit))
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
    val anchors = rules.flatMap { captured.page.resolve(it).anchors }
    captured.verify(lesson.session, anchors)
    checkReview()
    LocalQueries.create(context, name, pkg, signer, taps, rules)
}
