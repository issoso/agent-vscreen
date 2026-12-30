package com.kilon.agentvscreen.live

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The user's settings for realtime control. */
object LivePrefs {
    private const val FILE = "live"
    private const val K_ON = "enabled"
    private const val K_PROVIDER = "provider"
    private const val K_AGENTS = "agents"
    private const val K_DICTATION = "mic_dictation"
    private const val K_ONLY_USER = "only_user"

    private val on = MutableStateFlow(true)
    /** Whether the page is in the bottom bar (Settings > Experimental). */
    val enabled = on.asStateFlow()

    private val sends = MutableStateFlow(true)
    /** Whether the user's agents may give it tasks (`vscreen live`). */
    val agents = sends.asStateFlow()

    /** What the user sees and hears of a session. [key]: how it is kept. All on until switched off. */
    enum class Sense(val key: String) {
        /** The model may draw over the screen. */
        MARKS("marks"),
        /** Its pointer is shown. */
        POINTER("pointer"),
        /** Its voice is heard. */
        VOICE("speaker"),
    }
    private val shown = MutableStateFlow(Sense.entries.toSet())
    val senses = shown.asStateFlow()

    /**
     * How the user is heard. [dictation]: by the microphone the phone keeps for speech recognition, with little done to
     * the sound, not by the one for calls. [onlyUser]: what is not their voice goes out as silence ([LiveSpeech]).
     */
    data class Ear(val dictation: Boolean = false, val onlyUser: Boolean = true)
    private val hears = MutableStateFlow(Ear())
    val ear = hears.asStateFlow()
    fun setEar(ctx: Context, e: Ear) {
        prefs(ctx).edit().putBoolean(K_DICTATION, e.dictation).putBoolean(K_ONLY_USER, e.onlyUser).apply()
        hears.value = e
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val p = prefs(ctx)
        on.value = p.getBoolean(K_ON, true)
        sends.value = p.getBoolean(K_AGENTS, true)
        hears.value = Ear(p.getBoolean(K_DICTATION, false), p.getBoolean(K_ONLY_USER, true))
        shown.value = Sense.entries.filter { p.getBoolean(it.key, true) }.toSet()
    }

    fun setEnabled(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(K_ON, v).apply()
        on.value = v
        if (!v) Live.leave(ctx)
    }

    fun setAgents(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean(K_AGENTS, v).apply()
        sends.value = v
    }

    /** [m] as the user wants it: with marks switched off, words are only said and nothing else is drawn. */
    internal fun shown(m: LiveMark): LiveMark? = if (Sense.MARKS in senses.value) m else (m.shape as? Shape.Words)?.let { m.copy(shape = it.copy(at = null)) }

    fun set(ctx: Context, s: Sense, v: Boolean) {
        prefs(ctx).edit().putBoolean(s.key, v).apply()
        shown.value = if (v) shown.value + s else shown.value - s
        if (s == Sense.VOICE) Live.speaker(v)
    }

    fun provider(ctx: Context): LiveProvider = LiveProviders.byId(prefs(ctx).getString(K_PROVIDER, null))
    fun setProvider(ctx: Context, p: LiveProvider) = prefs(ctx).edit().putString(K_PROVIDER, p.id).apply()

    /** What the signed-in account may choose from. */
    fun choices(p: LiveProvider, o: LiveOption): List<LiveOption.Choice> = o.choicesFor((p.account.state.value as? LiveAccount.State.In)?.plan)

    /** The user's choice for [o], or its default (also when a saved value is no longer offered, or not to this account). */
    fun option(ctx: Context, p: LiveProvider, o: LiveOption): String =
        prefs(ctx).getString("${p.id}.${o.key}", null)?.takeIf { v -> choices(p, o).any { it.value == v } } ?: o.default
    fun setOption(ctx: Context, p: LiveProvider, o: LiveOption, value: String) =
        prefs(ctx).edit().putString("${p.id}.${o.key}", value).apply()
    fun options(ctx: Context, p: LiveProvider): Map<String, String> = p.options.associate { it.key to option(ctx, p, it) }
}
