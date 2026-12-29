package com.kilon.agentvscreen.cmd
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.I18n

import com.kilon.agentvscreen.tr

import com.kilon.agentvscreen.cmd.NativeOffloadResult
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.VScreenKnowledge
import com.kilon.agentvscreen.core.VScreenMap
import com.kilon.agentvscreen.core.VScreenRules
import com.kilon.agentvscreen.core.VScreenShell
import android.graphics.Rect

// What the agent writes down per app (`note`) and the watches kept after a turn (`keep`).
// Notes are the agent's own words; the phone never derives meaning from them. The profile holds what the runner
// acts on: the before / after steps of every act, and the orientation the app ran in.

/** The app `note` works on: the one this chat launched, else the one on the background screen. */
private fun VScreenOffloadHandler.noteApp(sid: String?): String {
    VScreenKnowledge.journey(sid)?.let { return it }
    val d = sid?.let { BackgroundOperation.previewDisplayFor(it) }
    d?.let { runCatching { VScreenShell.topPackage(it.displayId) }.getOrNull() }?.takeIf { it != context.packageName }?.let { return it }
    VScreenKnowledge.lastApp(sid)?.let { return it }
    throw ActionError("NO_APP", tr(S.vscreen_notes_no_app_to_keep_it))
}

/** The page a note is written on, when [pkg] is in front on the session's screen: shown first when that page is back. */
private fun VScreenOffloadHandler.notePage(sid: String?, pkg: String): org.json.JSONObject? = runCatching {
    val d = sid?.let { BackgroundOperation.previewDisplayFor(it) } ?: return null
    if (VScreenShell.topPackage(d.displayId) != pkg) return null
    Teach.startHere(d.displayId)?.takeIf { (it.optJSONArray("words")?.length() ?: 0) > 0 }
}.getOrNull()

/**
 * 1.4.0-beta13 (test B8: every segment read "saved for Muse", the user's lessons too): where a segment came from, as
 * an agent reads it: the user showed it (and for whom), or an agent wrote it.
 */
internal fun segmentFrom(pkg: String, s: VScreenMap.Segment): String {
    val who = s.by?.let { com.kilon.agentvscreen.api.Agents.name(it) }
    return if (VScreenMap.isTaught(pkg, s)) tr(S.vscreen_notes_taught_by_the_user) + (who?.let { tr(S.vscreen_notes_for, it) } ?: "")
    else who?.let { tr(S.automation_saved_by, it) } ?: tr(S.automation_saved_by_an_agent)
}

/** Where a segment starts, as an agent reads it (null: not known yet). */
internal fun segmentStart(s: VScreenMap.Segment): String? = s.start?.let { st ->
    val app = st.optString("app").takeIf { it.isNotEmpty() && it != "null" }
    val act = st.optString("activity").takeIf { it.isNotEmpty() && it != "null" }?.substringAfterLast('.')
    val words = st.optJSONArray("words")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
    listOfNotNull(app, act).joinToString(" / ") + (if (words.isNotEmpty()) tr(S.vscreen_notes_a_page_showing, words.joinToString("」「"), words.joinToString("\", \"")) else "")
}

/** Everything written down about [pkg], as lines. */
internal fun noteLines(pkg: String, verNow: String? = null): List<String> {
    val m = VScreenMap.load(pkg)
    val out = ArrayList<String>()
    val name = VScreenKnowledge.label(pkg)?.let { "$it（$pkg）" } ?: pkg
    out += if (I18n.en) "[$name]" else "【$name】"
    if (m.notes.isEmpty()) out += tr(S.vscreen_notes_notes_none) else { out += tr(S.vscreen_notes_notes); m.notes.forEach { out += "  ${it.id}. ${it.text}" + noteOrigin(it, verNow) } }
    fun lacks(steps: String) = VScreenMap.missingIcons(pkg, steps).takeIf { it.isNotEmpty() }?.let { tr(S.vscreen_notes_lacks_icons, it.joinToString(" ") { n -> "icon:$n" }) } ?: ""
    if (m.segments.isEmpty()) out += tr(S.vscreen_notes_segments_none) else { out += tr(S.vscreen_notes_segments_act_use_name); m.segments.forEach { out += "  ${it.name} = ${it.steps}" + tr(S.vscreen_notes_used_times, it.uses) + "（" + segmentFrom(pkg, it) + "）" +
        (if (VScreenMap.picture(pkg, it.name) != null) tr(S.vscreen_notes_lesson_thumbnails_note_show, it.name) else "") + lacks(it.steps) } }
    if (m.icons.isNotEmpty()) {
        out += tr(S.vscreen_notes_icons_header)
        m.icons.forEach { ic ->
            val users = VScreenMap.iconUsers(pkg, ic.name)
            out += "  icon:${ic.name}" + (if (ic.note.isNotBlank()) " — ${ic.note}" else "") + (ic.row?.let { tr(S.vscreen_notes_icon_row, it) } ?: "") +
                (if (users.isNotEmpty()) tr(S.vscreen_notes_icon_used_by, users.joinToString(tr(S.automation_list_sep))) else "") + (if (ic.stale) tr(S.vscreen_notes_icon_stale) else "")
        }
    }
    val p = m.profile
    val none = tr(S.vscreen_notes_not_kept)
    out += tr(S.vscreen_notes_before_steps) + (p["before"] ?: none) + tr(S.vscreen_notes_after_steps) + (p["after"] ?: none) +
        (if (p["before"] != null || p["after"] != null) tr(S.vscreen_notes_run_automatically_by_every_act) else "") +
        (p["orientation"]?.let { tr(S.vscreen_notes_orientation, it) } ?: "") +
        (if (p["human"] == "true") tr(S.vscreen_notes_human_pacing_on_note_human) else "")
    return out
}

/**
 * `note` — list; `note <text>` — add; `note before "<steps>"` / `note after "<steps>"` — steps every act on this app
 * runs first / last (e.g. resume and pause a game, dismiss a recurring popup); `note delete <number|before|after|segment>`.
 * 1.2: before/after replace pause/resume (old names still work); a note records who wrote it and for which app version.
 */
internal fun VScreenOffloadHandler.noteCmd(sid: String?, args: OffloadArgs): NativeOffloadResult {
    val p = args.positional
    if (p.firstOrNull()?.lowercase() == "reply") {
        val me = Call.current()?.tokenId ?: com.kilon.agentvscreen.api.Agents.ofSession(sid ?: VScreenOffloadHandler.DEFAULT_SESSION)
        val mode = when (p.getOrNull(1)?.lowercase()) {
            "quiet", "短" -> com.kilon.agentvscreen.api.AgentLedger.REPLY_QUIET
            "full", "完整" -> com.kilon.agentvscreen.api.AgentLedger.REPLY_FULL
            else -> throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_reply_quiet_full))
        }
        com.kilon.agentvscreen.api.AgentLedger.setReplyMode(me, mode)
        val replyMsg = if (mode == com.kilon.agentvscreen.api.AgentLedger.REPLY_FULL)
            tr(S.vscreen_notes_default_reply_mode_set_to)
        else
            tr(S.vscreen_notes_default_reply_mode_set_to_2)
        return NativeOffloadResult(0, replyMsg + "\n", "OK", org.json.JSONObject().put("reply_mode", mode))
    }
    if (p.firstOrNull()?.lowercase() == "hold") {
        val me = Call.current()?.tokenId ?: com.kilon.agentvscreen.api.Agents.ofSession(sid ?: VScreenOffloadHandler.DEFAULT_SESSION)
        val on = when (p.getOrNull(1)?.lowercase()) {
            "on", "true", "1", "开" -> true
            "off", "false", "0", "关" -> false
            else -> throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_hold_on_off))
        }
        com.kilon.agentvscreen.api.AgentLedger.setHoldDefault(me, on)
        val holdMsg = if (on)
            tr(S.vscreen_notes_default_hold_set_to_on)
        else
            tr(S.vscreen_notes_default_hold_set_to_off)
        return NativeOffloadResult(0, holdMsg + "\n", "OK", org.json.JSONObject().put("hold_default", on))
    }
    // An icon is cut from the picture, so it belongs to the app that is on it, not to the one the chat set out for.
    val pkg = (if (p.firstOrNull()?.lowercase() == "icon") sid?.let { BackgroundOperation.previewDisplayFor(it) }?.let { d -> runCatching { VScreenShell.topPackage(d.displayId) }.getOrNull() } else null) ?: noteApp(sid)
    val ver = appVersion(pkg)
    val first = p.firstOrNull()?.lowercase()?.let { VScreenMap.LEGACY_KEYS[it] ?: it }
    val msg: String = when {
        p.isEmpty() -> return text(noteLines(pkg, ver).joinToString("\n"))
        first == "before" || first == "after" -> {
            val body = p.drop(1).joinToString(" ").trim()
            if (body.isEmpty()) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_steps_e_g_note, first))
            // 1.4.0-beta5: `note before off` (the way human pacing is turned off) removes them too, same as note delete before.
            if (body.lowercase() in setOf("off", "none", "关")) { VScreenMap.setProfile(pkg, mapOf(first to "")); return text(tr(S.vscreen_notes_deleted_s_steps, pkg, first)) }
            Steps.parseAll(body)
            VScreenMap.setProfile(pkg, mapOf(first to body))
            tr(S.vscreen_notes_kept_s_steps_every_act, pkg, if (first == "before") "前置" else "收尾", body, if (first == "before") "先" else "在最后", first, if (first == "before") "first" else "last")
        }
        first == "save" || first == "segment" -> {
            // 1.3.0-beta18: write or rewrite a segment (a taught lesson too) without running it: the same steps as act.
            val name = p.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_save_segment_steps))
            val body = p.drop(2).joinToString(" ").trim()
            if (body.isEmpty()) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_save_steps_give_the, name))
            Steps.parseAll(body)
            val had = VScreenMap.segment(pkg, name) != null
            VScreenMap.saveSegment(pkg, name, body)
            sid?.let { KeptRecall.noted(it, pkg) }
            val n = Regex("\\{([1-9]\\d*)\\}").findAll(body).maxOfOrNull { it.groupValues[1].toInt() } ?: 0
            val use = "use $name" + (1..n).joinToString("") { " <$it>" }
            tr(S.vscreen_notes_s_segment_not_run_run, if (had) "改写" else "存下", pkg, name, use, if (had) "Rewrote" else "Saved")
        }
        first == "icon" -> {
            val name = p.getOrNull(1)?.trim()?.removePrefix("icon:")?.let { VScreenMap.iconName(it) }
                ?.takeIf { n -> n.isNotEmpty() && n.none { it in ";；\"'“”{}|,，" } }
                ?: throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_usage))
            val rest = p.drop(2)
            val from = rest.firstOrNull() ?: throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_usage))
            if (from.startsWith("icon:", ignoreCase = true)) {
                // Another name for a kept icon (one a lesson left behind is called 图标3): the steps that use it follow.
                val old = from.substringAfter(':').trim()
                if (VScreenMap.icon(pkg, old) == null) throw ActionError("NOT_FOUND", tr(S.vscreen_act_icon_not_saved, old, pkg))
                if (!VScreenMap.renameIcon(pkg, old, name)) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_name_taken, name))
                tr(S.vscreen_notes_icon_renamed, old, name)
            } else {
                com.kilon.agentvscreen.core.Guard.require(com.kilon.agentvscreen.core.Guard.Act.READ, pkg, sid)
                val (draft, noteText) = iconFrom(sid, pkg, rest)
                val users = if (VScreenMap.icon(pkg, name) != null) VScreenMap.iconUsers(pkg, name) else emptyList()
                val kept = VScreenMap.saveIcon(pkg, name, draft, noteText) ?: throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icons_full, VScreenMap.MAX_ICONS))
                sid?.let { KeptRecall.noted(it, pkg) }
                tr(S.vscreen_notes_icon_saved, kept.name, pkg) + (kept.row?.let { tr(S.vscreen_notes_icon_told_by, it) } ?: "") +
                    (if (users.isNotEmpty()) tr(S.vscreen_notes_icon_replaced_in, users.joinToString(tr(S.automation_list_sep))) else "")
            }
        }
        first == "show" -> {
            // 1.3.0 (rainbow): a saved segment, step by step, with its lesson's thumbnails when it was taught.
            val name = p.drop(1).joinToString(" ").trim().ifEmpty { throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_show_segment)) }
            val seg = VScreenMap.segment(pkg, name) ?: throw ActionError("NOT_FOUND", tr(S.vscreen_notes_has_no_segment_called_note, pkg, name))
            val lines = Steps.outline(seg.steps).mapIndexed { i, (depth, line) -> "  " + "  ".repeat(depth) + line }
            val pic = VScreenMap.picture(pkg, name)?.let { f -> runCatching { android.graphics.BitmapFactory.decodeFile(f.path) }.getOrNull() }?.let { bmp -> try { ShotStore.save(context, bmp, "lesson") } finally { bmp.recycle() } }
            val picLine = when {
                pic == null -> tr(S.vscreen_notes_no_thumbnails_not_taught_or)
                VScreenMap.pictureStale(pkg, name) -> tr(S.vscreen_notes_lesson_thumbnails_the_steps_were, pic)
                else -> tr(S.vscreen_notes_lesson_thumbnails_numbers_are_step, pic)
            }
            val startLine = segmentStart(seg)?.let { tr(S.vscreen_notes_start_checked_before_use_elsewhere, it) }
                ?: tr(S.vscreen_notes_start_not_known_yet_kept)
            return text((listOf(tr(S.vscreen_notes_segment_used_times, name, pkg, segmentFrom(pkg, seg), seg.uses), startLine) + lines + picLine).joinToString("\n"))
        }
        first == "human" -> {
            val v = p.getOrNull(1)?.lowercase()
            val on = when (v) { "on", "true", "1", "开" -> true; "off", "false", "0", "关" -> false; else -> throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_human_on_off)) }
            VScreenMap.setProfile(pkg, mapOf("human" to if (on) "true" else ""))
            if (on) tr(S.vscreen_notes_every_act_on_now_uses, pkg)
            else tr(S.vscreen_notes_human_pacing_is_off_for, pkg)
        }
        first == "realtime" -> tr(S.vscreen_notes_note_realtime_is_gone_to)
        first == "delete" || first == "del" || first == "rm" -> {
            val what = p.drop(1).joinToString(" ").trim().ifEmpty { throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_note_delete_number_before_after)) }
            when {
                (VScreenMap.LEGACY_KEYS[what] ?: what) in setOf("before", "after") -> { val k = VScreenMap.LEGACY_KEYS[what] ?: what; VScreenMap.setProfile(pkg, mapOf(k to "")); tr(S.vscreen_notes_deleted_s_steps, pkg, k) }
                what.startsWith("icon:", ignoreCase = true) -> {
                    val nm = what.substringAfter(':').trim()
                    val users = VScreenMap.iconUsers(pkg, nm)
                    if (users.isNotEmpty() && VScreenMap.icon(pkg, nm) != null) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_in_use, nm, users.joinToString(tr(S.automation_list_sep))))
                    if (nm.isNotEmpty() && VScreenMap.deleteIcon(pkg, nm)) tr(S.vscreen_notes_icon_deleted, nm)
                    else throw ActionError("NOT_FOUND", tr(S.vscreen_notes_has_no_note_number_or, pkg, what))
                }
                what.toIntOrNull() != null -> if (VScreenMap.deleteNote(pkg, what.toInt())) tr(S.vscreen_notes_deleted_note, what) else throw ActionError("NOT_FOUND", tr(S.vscreen_notes_has_no_note, pkg, what))
                VScreenMap.deleteSegment(pkg, what) -> tr(S.vscreen_notes_deleted_segment, what)
                else -> throw ActionError("NOT_FOUND", tr(S.vscreen_notes_has_no_note_number_or, pkg, what))
            }
        }
        else -> {
            val t = p.joinToString(" ").trim()
            if (t.length > 300) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_a_note_has_at_most, t.length))
            val n = VScreenMap.addNote(pkg, t, Call.current()?.tokenName, ver, notePage(sid, pkg))
            sid?.let { KeptRecall.noted(it, pkg) }
            tr(S.vscreen_notes_kept_as_note_the_next, pkg, n.id)
        }
    }
    return text(msg + "\n\n" + noteLines(pkg, ver).joinToString("\n"))
}

/** What `note icon <name>` points at: `#N` of the last list (or of what the user boxed), or a box; and the words after it. */
private fun VScreenOffloadHandler.iconFrom(sid: String?, pkg: String, rest: List<String>): Pair<IconDraft, String> {
    val d = sid?.let { BackgroundOperation.previewDisplayFor(it) } ?: throw ActionError("NO_SCREEN", tr(S.vscreen_ask_point_area_are_answered_on))
    val n = rest[0].takeIf { it.startsWith("#") }?.drop(1)?.toIntOrNull()
    val plain = { ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_plain)) }
    if (n != null) {
        val desc = rest.drop(1).joinToString(" ").trim()
        SavedIcon.area(memoryOf(sid), n, d.generation, com.kilon.agentvscreen.core.Clock.monoMs())?.takeIf { it.pkg == pkg }?.let { return it.draft to desc }
        val listed = synchronized(VScreenOffloadHandler.lastElements) { VScreenOffloadHandler.lastElements[memoryOf(sid)] }
            ?.takeIf { it.generation == d.generation }?.list?.firstOrNull { it.n == n } ?: throw ActionError("NOT_FOUND", tr(S.vscreen_act_no_element_list_yet_look))
        if (listed.kind == ElKind.TEXT && !listed.iconButton) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_has_words, n, ScreenText.quote(listed.text, maxLen = 24)))
        val sn = snapshot(d)
        val now = sn.els.firstOrNull { sameEl(it, listed) } ?: throw ActionError("STALE_ELEMENT", tr(S.vscreen_act_is_a_number_from_an_2, n))
        val frame = sn.frame ?: throw ActionError("NO_FRAME", tr(S.vscreen_ask_the_screen_has_no_picture))
        return (IconDraft.of(frame, now.box, sn.els, pkg, sn.activity) ?: throw plain()) to desc
    }
    val nums = rest.take(4).mapNotNull { it.toIntOrNull() }
    val box = runCatching { parseRect(rest[0], tr(S.vscreen_helpers_region)) }.getOrNull()
        ?: if (nums.size == 4) Rect(minOf(nums[0], nums[2]), minOf(nums[1], nums[3]), maxOf(nums[0], nums[2]), maxOf(nums[1], nums[3])) else throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_usage))
    val sn = snapshot(d)
    val frame = sn.frame ?: throw ActionError("NO_FRAME", tr(S.vscreen_ask_the_screen_has_no_picture))
    if (box.width() < SavedIcon.MIN_SIDE || box.height() < SavedIcon.MIN_SIDE || box.width() > frame.width * 2 / 3 || box.height() > frame.height * 2 / 3)
        throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_icon_bad_size))
    return (IconDraft.of(frame, box, sn.els, pkg, sn.activity) ?: throw plain()) to rest.drop(if (nums.size == 4) 4 else 1).joinToString(" ").trim()
}

/** `keep` — the watches kept after turns; `keep off <名字|all>` — stop them. Started by `act --stop … --keep notify|wake`. */
internal fun VScreenOffloadHandler.keepCmd(sid: String?, args: OffloadArgs): NativeOffloadResult {
    val p = args.positional
    // 1.4.0-beta7 / 1.4.1-beta1: each agent owns its own (agentId, name) namespace of watches.
    val me = Call.current()?.tokenId ?: com.kilon.agentvscreen.api.Agents.ofSession(sid ?: VScreenOffloadHandler.DEFAULT_SESSION)
    fun mine(l: VScreenRules.Live) = l.spec.agentId == me
    if (p.firstOrNull()?.lowercase() == "off") {
        val name = p.getOrNull(1) ?: throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_keep_off_name_all))
        // 1.1: ended watches (seen / timed out) stay listed until cleared; off clears them too.
        if (name == "all") {
            val own = VScreenRules.list().filter(::mine)
            val stopped = own.count { !it.stopped && VScreenRules.stop(me, it.spec.name) }
            val cleared = VScreenRules.clearEnded(me, null)
            return text(tr(S.vscreen_notes_stopped_running_watches, stopped) + if (cleared > 0) tr(S.vscreen_notes_cleared_ended_ones, cleared) else "")
        }
        if (VScreenRules.stop(me, name)) { VScreenRules.clearEnded(me, name); return text(tr(S.vscreen_notes_stopped, name)) }
        if (VScreenRules.clearEnded(me, name) > 0) return text(tr(S.vscreen_notes_had_already_ended_cleared_from, name))
        if (VScreenRules.list().any { it.spec.name == name && !mine(it) }) throw ActionError("NOT_FOUND", tr(S.vscreen_notes_no_watch_of_yours_called, name))
        throw ActionError("NOT_FOUND", tr(S.vscreen_notes_no_watch_called_keep_lists, name))
    }
    if (p.isNotEmpty()) throw ActionError("INVALID_ARGS", tr(S.vscreen_notes_keep_list_keep_off_name))
    val list = VScreenRules.list().filter(::mine)
    if (list.isEmpty()) return text(tr(S.vscreen_notes_no_watches_start_one_act))
    fun action(l: VScreenRules.Live) = l.json().optJSONArray("action")?.join(tr(S.automation_list_sep))?.replace("\"", "")
    val running = list.filter { !it.stopped }.map { l ->
        run { val left = l.json().opt("ends_in_min"); val a = action(l); if (I18n.en) "\"${l.spec.name}\" ${l.spec.describe()} — ${l.status}, $left min left; when seen: $a" else "「${l.spec.name}」${l.spec.describe()} — ${l.status}，还剩 $left 分钟；看到时$a" }
    }
    val ended = list.filter { it.stopped }.map { l ->
        run { val why = l.endReason ?: tr(S.records_ended); if (I18n.en) "\"${l.spec.name}\" ${l.spec.describe()} — $why" else "「${l.spec.name}」${l.spec.describe()} — $why" }
    }
    return text(buildList {
        if (running.isNotEmpty()) { add(tr(S.vscreen_notes_watching)); addAll(running) }
        if (ended.isNotEmpty()) { add(tr(S.vscreen_notes_ended_clear_with_keep_off)); addAll(ended) }
    }.joinToString("\n"))
}

/** Plain text result. */
internal fun text(s: String): NativeOffloadResult = NativeOffloadResult(0, s.trimEnd() + "\n")
