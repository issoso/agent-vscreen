package com.kilon.agentvscreen.cmd

import android.graphics.Rect
import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.api.AgentLedger
import com.kilon.agentvscreen.api.Agents
import com.kilon.agentvscreen.core.Gate
import com.kilon.agentvscreen.core.VScreenMap
import com.kilon.agentvscreen.tr
import org.json.JSONObject

/**
 * What was kept for an app (the agent's notes, the user's lessons, saved segments) brought to the agent at the moments
 * it can use it, instead of waiting to be asked for with `note`.
 *
 * Every reply that shows the screen goes through [VScreenOffloadHandler.fourBlocks], whichever way the agent reached the
 * app (launch, a tap that opened another app, handoff, a page left from an earlier turn). There [lines] adds, in
 * 【注意】, at most:
 *  - entering an app: its most relevant notes and its lessons with what they show and how to call them;
 *  - a page that is where a lesson starts: the `use` line for it;
 *  - stuck (a stretch did not go as planned): what is kept for the app, or after repeated misses on a page with
 *    nothing kept, the suggestion to ask the user for a lesson;
 * and `done` asks for a note when a step only worked after a miss ([doneHint]).
 *
 * Each thing is said once per session (an app, a lesson's start, a stuck page), so a long task pays for it once. Pages
 * are matched only by the app, the activity and the words on screen ([Teach.atStart]), never by what an app is.
 */
internal object KeptRecall {
    const val MAX_NOTES = 3
    const val MAX_LESSONS = 4
    const val MAX_ICONS = 6
    const val NOTE_CHARS = 80
    const val MAX_START_HINTS = 2
    /** Misses on one page, with nothing kept for the app, before a lesson is suggested. */
    const val STUCK_BEFORE_TEACH = 2
    private const val MAX_SESSIONS = 32

    private class Mem {
        val apps = HashSet<String>()
        val starts = HashSet<String>()
        val stuckSaid = HashSet<String>()
        val misses = HashMap<String, Int>()
        /** Apps where a stretch went as planned after a miss, since the last note. */
        val recovered = LinkedHashSet<String>()
        val missedIn = HashSet<String>()
        val hintsSaid = HashSet<String>()
        var app: String? = null
        var display = -1
        var crop: Rect? = null
        var crops = 0
        val looks = ArrayDeque<Long>(3)
        var popup: Popup? = null
        var forAct: Popup? = null
        var handled: String? = null
        var segment: Int? = null
    }

    class Popup(private val box: Rect, val sig: String) {
        fun answeredBy(steps: List<StepOut>): Boolean {
            val near = Rect(box).apply { inset(-24, -24) }
            return steps.any { it.isAgentTap && it.status == "done" && it.point?.let { (x, y) -> near.contains(x, y) } == true }
        }
    }

    private val sessions = object : LinkedHashMap<String, Mem>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Mem>?) = size > MAX_SESSIONS
    }

    // A look-only caller borrows the owner's screen, not its learning history.
    private fun caller(sid: String) = Call.current()?.session ?: sid
    private fun mem(sid: String): Mem = sessions.getOrPut(caller(sid)) { Mem() }

    private fun screen(sid: String, pkg: String?, display: Int): Mem = mem(sid).apply {
        if (app != pkg || this.display != display) {
            app = pkg; this.display = display
            crop = null; crops = 0; looks.clear()
            popup = null; forAct = null; handled = null; segment = null
            Loud.resetBeforeStreak(caller(sid))
        }
    }

    @Synchronized fun onCommand(sid: String, sub: String, args: OffloadArgs) {
        val m = mem(sid)
        // Only the very next act can answer a reported popup, even if that act fails before a report.
        m.forAct = m.popup.takeIf { sub == "act" }; m.popup = null
        if (sub != "act") m.segment = null
        val field = args.hasFlag("field") || args.get("field") != null
        val live = (sub == "look" || sub == "zoom") && !field && !args.isReplay()
        if (!live || args.positional.isNotEmpty() || args.get("scale") != null) m.looks.clear()
        if (!live || args.positional.isEmpty()) m.crop = null
        val said = m.hintsSaid
        when (sub) {
            "ask", "look" -> if (field) said += "field"
            "act" -> {
                if (args.get("on") != null) said += "popup"
                if (args.get("save") != null) said += "segment"
                if (args.hasFlag("hold")) said += "hold"
                if (args.hasFlag("bare")) said += "bare"
            }
            "note" -> when (args.positional.firstOrNull()?.lowercase()) {
                "before" -> {
                    said += "popup"
                    // --bare applied to the previous prelude, not the one being installed now.
                    said.remove("bare")
                }
                "save" -> said += "segment"
                "hold" -> if (args.positional.getOrNull(1).equals("on", true)) said += "hold"
            }
        }
    }

    @Synchronized fun zoomHint(sid: String, pkg: String?, display: Int, crop: Rect?): String? {
        val m = screen(sid, pkg, display)
        m.crops = when {
            pkg.isNullOrBlank() || crop == null -> 0
            crop == m.crop -> m.crops + 1
            else -> 1
        }
        m.crop = crop
        return if (m.crops >= 3 && m.hintsSaid.add("field")) tr(S.kept_recall_field) else null
    }

    private fun Mem.holdHint(sid: String): String? {
        val pkg = app ?: return null
        if ("hold" in hintsSaid || ActHold.sdkIntFn() < Gate.MIN_UNFREEZE_SDK ||
            AgentLedger.holdDefault(Call.current()?.tokenId ?: Agents.ofSession(sid)) || ActHold.knownUnavailable(caller(sid), pkg)) return null
        hintsSaid += "hold"
        return tr(S.vscreen_report_the_screen_kept_changing_while)
    }

    @Synchronized fun lookHint(sid: String, pkg: String?, display: Int, now: Long, mostly: Boolean): String? {
        val m = screen(sid, pkg, display)
        if (!pkg.isNullOrBlank()) {
            if (m.looks.size == 3) m.looks.removeFirst()
            m.looks.addLast(now)
            if (mostly && m.looks.size == 3 && now - m.looks.first() <= 15_000L) return m.holdHint(sid)
        }
        return if (m.hintsSaid.add("look")) tr(S.vscreen_look_clearer_detail_high_a_region).trimStart() else null
    }

    @Synchronized fun sawPopup(sid: String, pkg: String?, display: Int, popup: Popup?) {
        screen(sid, pkg, display).popup = popup
    }

    /** Called after recall, before either reply format. Only the specific prelude failure can suggest --bare. */
    @Synchronized fun actHint(
        sid: String, pkg: String?, display: Int, act: ActLoudCtx, steps: List<StepOut>,
        outcome: String, reasons: List<String>, notes: Notes, recalled: Boolean,
    ): String? {
        val m = screen(sid, pkg, display)
        val popup = m.forAct; m.forAct = null
        val holdFailed = notes.list.any { it.code == "HOLD_UNSUPPORTED" || it.code == "HOLD_REFUSED" }
        if (act.usedHold || holdFailed) m.hintsSaid += "hold"
        val defer = recalled || holdFailed || notes.list.any { it.code == "MAIN_SCREEN_CHANGED" }
        val blocked = notes.firstBlocking()
        val success = outcome == "done" && blocked == null && act.replayWindow == null &&
            !pkg.isNullOrBlank() && pkg == act.startPkg && notes.list.none { it.code == "NO_CHANGE" || it.code == "SNAP_BACK" }
        val before = Loud.recordBeforeAndShouldHint(caller(sid), reasons, ActHold.sdkIntFn(), act.usedHold, canHint = success && !defer)
        val segment = act.segmentSig.takeIf { success }
        val repeated = segment != null && segment == m.segment
        m.segment = segment
        val handled = popup?.takeIf {
            success && !act.hasRules && !act.hasBefore && "popup" !in m.hintsSaid && it.answeredBy(steps)
        }?.sig
        val recurring = handled != null && handled == m.handled
        if (handled != null) m.handled = handled

        // Count the observation even when the reply has more important information. Spend only the winning id.
        if (!success) {
            if (!holdFailed && notes.list.none { it.code == "MAIN_SCREEN_CHANGED" } &&
                act.beforeFailed && (outcome == "missed" || outcome == "refused") &&
                Codes.of(blocked)?.next in setOf(Codes.Next.LOOK, Codes.Next.FIX) && m.hintsSaid.add("bare")) return tr(S.kept_recall_bare)
            return null
        }
        if (defer) return null
        if (before) m.holdHint(sid)?.let { return it }
        if (recurring && m.hintsSaid.add("popup")) return tr(S.kept_recall_popup)
        return if (repeated && m.hintsSaid.add("segment")) tr(S.kept_recall_segment) else null
    }

    /** `launch`: a new start in [pkg], so what is kept for it is said again. */
    @Synchronized fun fresh(sid: String, pkg: String) {
        val m = screen(sid, pkg, -1)
        m.apps.remove(pkg)
        m.starts.removeAll { it.startsWith("$pkg|") }
        m.stuckSaid.removeAll { it.startsWith("$pkg|") }
    }

    /** A lesson was run with `use`: its start need not be pointed out any more. */
    @Synchronized fun used(sid: String, pkg: String, name: String) { mem(sid).starts += "$pkg|$name" }

    /** The agent wrote a note: the recovery it may have been about is kept. */
    @Synchronized fun noted(sid: String, pkg: String) { val m = mem(sid); m.recovered.remove(pkg); m.missedIn.remove(pkg) }

    /** For tests. */
    @Synchronized fun clear() = sessions.clear()

    /**
     * The lines to add for one reply. [pkg] / [activity]: what is in front; [shown]: whether words are on the screen;
     * [failed]: the stretch did not go as planned. Pure apart from the per-session memory.
     */
    @Synchronized fun lines(sid: String, pkg: String?, activity: String?, shown: (String) -> Boolean, failed: Boolean, map: VScreenMap.AppMap?): List<String> {
        if (pkg.isNullOrEmpty()) return emptyList()
        val m = mem(sid)
        val page = activity ?: pkg
        val out = ArrayList<String>()
        val kept = map?.takeIf { it.notes.isNotEmpty() || it.segments.isNotEmpty() || it.icons.isNotEmpty() }
        if (kept != null && m.apps.add(pkg)) entryLine(pkg, kept, activity, shown)?.let { out += it }
        if (kept != null) {
            startsHere(kept, pkg, activity, shown).filter { "$pkg|${it.name}" !in m.starts }.take(MAX_START_HINTS).forEach { s ->
                m.starts += "$pkg|${s.name}"
                out += tr(S.kept_recall_start_here, s.name, useLine(s))
            }
        }
        if (failed) {
            m.missedIn += pkg
            val n = (m.misses[page] ?: 0) + 1
            m.misses[page] = n
            val key = "$pkg|$page"
            if (key !in m.stuckSaid) {
                if (kept != null && out.isEmpty()) { m.stuckSaid += key; out += tr(S.kept_recall_stuck_has, summary(kept)) }
                else if (kept == null && n >= STUCK_BEFORE_TEACH) { m.stuckSaid += key; out += tr(S.kept_recall_stuck_teach, n) }
            }
        } else {
            m.misses.remove(page)
            if (pkg in m.missedIn) m.recovered += pkg
        }
        return out
    }

    /** `done`: a step worked only after a miss and no note was written since. Said once. */
    @Synchronized fun doneHint(sid: String, label: (String) -> String): String? {
        val m = sessions[caller(sid)] ?: return null
        if (m.recovered.isEmpty()) return null
        val apps = m.recovered.joinToString(tr(S.automation_list_sep)) { label(it) }
        m.recovered.clear(); m.missedIn.clear()
        return tr(S.kept_recall_done_note, apps)
    }

    // ── pure ──

    /** The page [page] (app / activity / words) is the screen now. */
    fun samePage(page: JSONObject?, pkg: String?, activity: String?, shown: (String) -> Boolean): Boolean =
        page != null && page.optString("app").let { it.isEmpty() || it == "null" || it == pkg } && Teach.atStart(page, pkg, activity, shown) == null

    /** Segments whose start is this page (a segment that knows no start yet is never "here"). */
    fun startsHere(map: VScreenMap.AppMap, pkg: String?, activity: String?, shown: (String) -> Boolean): List<VScreenMap.Segment> =
        map.segments.filter { s -> s.start?.let { st -> st.optJSONArray("words")?.length() ?: 0 } ?: 0 > 0 && samePage(s.start, pkg, activity, shown) }
            .sortedWith(compareByDescending<VScreenMap.Segment> { it.lastUsedAt }.thenByDescending { it.at })

    /** The blanks a segment takes: `use NAME <1> <2>`. */
    fun useLine(s: VScreenMap.Segment): String {
        val n = Regex("\\{([1-9]\\d*)\\}").findAll(s.steps).maxOfOrNull { it.groupValues[1].toInt() } ?: 0
        return "use ${s.name}" + (1..n).joinToString("") { " <$it>" }
    }

    /** What the user was asked to show, for a taught lesson. */
    fun shows(s: VScreenMap.Segment): String? = s.asked?.substringBeforeLast(':')?.trim()?.takeIf { it.isNotEmpty() }?.let { ScreenText.clean(it, maxLen = 40) }

    private fun clip(t: String): String = if (t.length <= NOTE_CHARS) t else t.take(NOTE_CHARS - 1) + "…"

    /** Entering [pkg]: the notes for this page first, then the newest; the lessons used most recently. */
    fun entryLine(pkg: String, map: VScreenMap.AppMap, activity: String?, shown: (String) -> Boolean): String? {
        val parts = ArrayList<String>()
        if (map.notes.isNotEmpty()) {
            val ranked = map.notes.sortedWith(compareByDescending<VScreenMap.Note> { samePage(it.page, pkg, activity, shown) }.thenByDescending { it.at })
            val shown3 = ranked.take(MAX_NOTES)
            parts += tr(S.kept_recall_notes, shown3.joinToString(tr(S.agent_guide_sep)) { n ->
                "${n.id}. ${clip(n.text)}" + if (samePage(n.page, pkg, activity, shown)) tr(S.kept_recall_this_page) else ""
            }) + (map.notes.size - shown3.size).takeIf { it > 0 }?.let { tr(S.kept_recall_more, it) }.orEmpty()
        }
        if (map.segments.isNotEmpty()) {
            val ranked = map.segments.sortedWith(compareByDescending<VScreenMap.Segment> { it.lastUsedAt }.thenByDescending { it.uses }.thenByDescending { it.at })
            val top = ranked.take(MAX_LESSONS)
            parts += tr(S.kept_recall_lessons, top.joinToString(tr(S.agent_guide_sep)) { s ->
                useLine(s) + (shows(s)?.let { tr(S.kept_recall_shows, it) } ?: "")
            }) + (map.segments.size - top.size).takeIf { it > 0 }?.let { tr(S.kept_recall_more, it) }.orEmpty()
        }
        iconsLine(map, activity)?.let { parts += it }
        if (parts.isEmpty()) return null
        return tr(S.kept_recall_head) + parts.joinToString(" | ")
    }

    /** The buttons without words that have a name, those of this page first; one no longer recognised says so. */
    private fun iconsLine(map: VScreenMap.AppMap, activity: String?): String? {
        if (map.icons.isEmpty()) return null
        val ranked = map.icons.sortedWith(compareByDescending<VScreenMap.IconMark> { activity != null && it.page != null && it.onPage(activity) }.thenByDescending { it.at })
        val top = ranked.take(MAX_ICONS)
        return tr(S.kept_recall_icons, top.joinToString(" ") { ic ->
            "icon:${ic.name}" + (if (ic.note.isNotBlank()) "(${ScreenText.clean(ic.note, maxLen = 24)})" else "") + (if (ic.stale) tr(S.vscreen_notes_icon_stale) else "")
        }) + (map.icons.size - top.size).takeIf { it > 0 }?.let { tr(S.kept_recall_more, it) }.orEmpty()
    }

    /** Stuck: names of the lessons and how many notes. */
    fun summary(map: VScreenMap.AppMap): String {
        val parts = ArrayList<String>()
        if (map.segments.isNotEmpty()) parts += map.segments.sortedByDescending { it.lastUsedAt }.take(MAX_LESSONS).joinToString(tr(S.automation_list_sep)) { useLine(it) }
        if (map.notes.isNotEmpty()) parts += tr(S.kept_recall_note_count, map.notes.size)
        iconsLine(map, null)?.let { parts += it }
        return parts.joinToString(tr(S.agent_guide_sep))
    }
}
