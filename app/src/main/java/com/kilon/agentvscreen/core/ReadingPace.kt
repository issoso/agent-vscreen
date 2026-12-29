package com.kilon.agentvscreen.core

/**
 * When the background reader may start on a picture that is still changing.
 *
 * Measured on a phone (16 launches and scrolls, 2.1.1-beta8): the whole screen was read 3.8 times per command, and all
 * but the last reading took 84% of the reading time, much of it on pictures halfway through a page change. So the reader
 * waits for the picture to come to rest, but only so long: a page that never rests is read all the same.
 *
 * How long is decided from three things: the user's setting ([Mode]), what the running command says about the screen
 * ([Need]) and how long this app usually takes to come to rest, opening counted apart. A command that waits for words
 * asks for a reading by itself ([VScreenPerception.hurry]) and is never held up here.
 *
 * Fed by the perception thread only; no Android classes.
 */
internal class ReadingPace {
    enum class Mode(val key: String) {
        AUTO("auto"),
        /** Every change is read as soon as the engine is free. */
        OFTEN("often"),
        SPARING("sparing");

        companion object { fun of(s: String?): Mode = entries.firstOrNull { it.key == s } ?: AUTO }
    }

    /** What the running command says: `--watch` is there to see what passes by, `--fast` does not look in between. */
    enum class Need { PLAIN, WATCHING, RAPID }

    @Volatile private var since = 0L
    @Volatile private var last = 0L
    private var openedAt = 0L
    private var opened: String? = null
    private var opening = false

    /** [app] was opened just now: what moves next is it opening. */
    @Synchronized fun open(now: Long, app: String) { openedAt = now; opened = app; since = 0L }

    /** One look at the picture: [changed] = clearly different from the look before, areas that play by themselves left out. */
    @Synchronized fun see(now: Long, changed: Boolean, app: String?) {
        if (changed) {
            // Looks come late while the phone is busy: a gap between two of them is not a rest seen.
            if (since == 0L || now - last >= UNSEEN_MS) { since = now; opening = opened != null && now - openedAt <= OPENING_MS }
            last = now
        } else if (since > 0L && now - last >= CALM_MS) {
            learn(if (opening) opened else app, opening, last - since)
            since = 0L
        }
    }

    /** How long the picture has been changing without a rest; 0 = at rest. */
    fun restlessMs(now: Long): Long = if (since == 0L || now - last >= UNSEEN_MS) 0L else maxOf(1L, now - since)

    /** Not to be read yet: the picture still changes, and has not for so long that waiting is no use. */
    @Synchronized fun hold(now: Long, mode: Mode, need: Need, app: String?): Boolean {
        val ms = restlessMs(now)
        return ms > 0L && ms < longestMs(mode, need, usualMs(if (opening) opened else app, opening), opening)
    }

    companion object {
        /** No change for this long is a rest. */
        const val CALM_MS = 200L
        /** Not looked at for this long: what happened meanwhile is not known. */
        private const val UNSEEN_MS = 1_000L
        /** Changing without a rest for this long: the page does that by itself, and one more reading finds it no calmer. */
        const val LONGEST_MS = 3_000L
        private const val SHORTEST_MS = 600L
        private const val AUTO_MAX_MS = 2_000L
        private const val OPENING_MS = 5_000L
        private const val APPS = 100

        /**
         * Background readings of a page that never rests come at the usual gap while a command runs, or get rarer and
         * rarer. [allMoving]: nearly the whole picture moves by itself (a game, an animated background).
         */
        fun steady(mode: Mode, need: Need, allMoving: Boolean): Boolean =
            mode == Mode.OFTEN || need == Need.WATCHING || mode == Mode.AUTO && !allMoving

        fun longestMs(mode: Mode, need: Need, usual: Long?, opening: Boolean): Long = when {
            mode == Mode.OFTEN || need == Need.WATCHING -> 0L
            mode == Mode.SPARING || need == Need.RAPID -> LONGEST_MS
            // A little longer than usual, so that the usual case is not read just before it rests.
            usual != null -> (usual * 5 / 4).coerceIn(SHORTEST_MS, AUTO_MAX_MS)
            else -> if (opening) 1_500L else SHORTEST_MS
        }

        /** How long each app takes to come to rest. In memory only: a few page changes teach it again. */
        private val usual = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, Long>) = size > 2 * APPS
        }
        private fun key(app: String, opening: Boolean) = if (opening) "$app open" else app

        fun usualMs(app: String?, opening: Boolean): Long? = app?.let { synchronized(usual) { usual[key(it, opening)] } }

        private fun learn(app: String?, opening: Boolean, ms: Long) {
            // Longer than this is a page playing by itself, not one arriving.
            if (app == null || ms > LONGEST_MS) return
            synchronized(usual) { val k = key(app, opening); usual[k] = usual[k]?.let { (it * 3 + ms) / 4 } ?: ms }
        }

        internal fun forgetForTests() = synchronized(usual) { usual.clear() }
    }
}
