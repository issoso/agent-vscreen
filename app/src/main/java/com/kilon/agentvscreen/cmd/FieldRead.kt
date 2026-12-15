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
) {
    fun verify(sid: String, match: FieldMatch) {
        val d = fieldDisplay(sid, generation)
        if (page.activity != checkedActivity(d, sid)) fieldChanged()
        d.catchUp()
        if (fieldDisplay(sid, generation) !== d) fieldChanged()
        // The entire observation must remain valid: a new duplicate label elsewhere matters
        // even if every pixel in the original three boxes is unchanged.
        if (match.frameVersion != page.version || !Change.identical(frame, d.latestFrame()) ||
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

internal fun VScreenOffloadHandler.captureField(sid: String, generation: Long): FieldCapture {
    val d = fieldDisplay(sid, generation)
    val before = checkedActivity(d, sid)
    d.catchUp()
    val snap = snapshot(d, fields = true)
    val frame = snap.frame ?: throw ActionError("NO_FRAME", tr(S.field_unavailable))
    if (snap.staleNote != null || before != snap.activity || before != checkedActivity(d, sid) ||
        fieldDisplay(sid, generation) !== d) fieldChanged()
    val latest = d.latestFrame() ?: fieldChanged()
    if (!Change.identical(frame, latest) || d.hasPendingFrame) fieldChanged()
    return FieldCapture(frame, FieldPage(before, snap.els, snap.version, Clock.wallMs()), generation)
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
