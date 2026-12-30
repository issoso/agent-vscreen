package com.kilon.agentvscreen.live

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.quiet
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * The sound of a session. What the user says is recorded here from the moment they tap, so that nothing of it is lost
 * while the connection is made, or made again; the vendor's link takes it from here at its own pace ([take]). It also
 * tells when the user and the model are heard, and how loud: the vendor sends back no words of the user's, so this is all
 * that can show them they came through. What is not the user speaking goes out as silence ([LiveSpeech]): the vendor's
 * model takes a noisy room for someone who has not finished.
 */
class LiveVoice internal constructor(private val told: Told, private val model: () -> LiveSpeech.Model? = { if (LivePrefs.ear.value.onlyUser) Silero.load() else null }, private val open: () -> Mic? = ::phoneMic) : AutoCloseable {
    /** A microphone that records from when it is made. */
    internal interface Mic : AutoCloseable {
        /** Fills [into], waiting for it; false: it is gone. */
        fun read(into: ShortArray): Boolean
    }

    internal interface Told {
        /** The user began to speak. */
        fun began()
        /** They stopped; null: it was no speech after all. */
        fun ended(clip: Live.Clip?)
        /** The model's voice is heard now, or no longer. */
        fun model(speaks: Boolean)
        /** The microphone gives nothing at all: the system keeps it for someone else. */
        fun deaf()
    }

    companion object {
        const val RATE = 48_000
        /** 10 ms, the piece WebRTC works in. */
        internal const val PIECE = RATE / 100
        /** What waits for a connection is at most this long; then the oldest goes. */
        private const val KEEP = 2_000
        /** So much may lie between the microphone and the link; what is more is made up for in the pauses. */
        private const val SLACK = 8
        /** So much of a pause is left after a word, and so much before the next, or they would run together. */
        private const val PAUSE = 12
        private const val AHEAD = 6
        /** A phone that hands its sound over in large pieces is waited for so long. */
        private const val LATE_NS = 100_000_000L
        private const val MODEL_DB = -50.0
        private const val MODEL_REST = 40
        /** The model's voice comes back through the microphone a little later than it is played. */
        private const val ECHO = 30
        private const val DEAF = 400
        /** Sound waits for 200 ms before it goes out as silence: by then a word that has begun is known, and its beginning goes with it. */
        private const val HOLD = 20
        /** Less than that was a cough or a click: the model hears it, the page shows nothing. */
        private const val WORD_MS = 190
        private const val PIECE_NS = 10_000_000L

        internal fun loudness(p: ShortArray): Double {
            var sum = 0.0
            for (s in p) sum += s.toDouble() * s
            return if (sum == 0.0) -120.0 else 20 * log10(sqrt(sum / p.size) / 32768)
        }
        /** For the eye: a whisper to a loud voice, 0 to 1. */
        internal fun shown(db: Double): Float = ((db + 52) / 40).coerceIn(0.0, 1.0).toFloat()
    }

    /** [goes]: it is sent as it is, not as silence. */
    private class Piece(val sound: ShortArray, val soft: Boolean, var goes: Boolean) { val quiet get() = soft || !goes }
    private val lock = Object()
    private val waiting = ArrayDeque<Piece>()
    @Volatile private var on = false
    @Volatile private var over = false
    @Volatile private var recorder: Thread? = null
    private var ears: LiveSpeech.Model? = null
    /** Null until its model is there, and without one: then loudness decides, and everything is sent. */
    @Volatile private var speech: LiveSpeech? = null
    private val sentAsSilence = java.util.concurrent.atomic.AtomicInteger()
    private val loud = Loudness()
    /** For the log: how it is told that the user speaks, how much was kept from the model, and whether the microphone hears them well. */
    internal val facts get() = "${speech?.let { "speech model, ${it.fainter * 32 / 1000} s of fainter voices" } ?: "loudness"}, ${sentAsSilence.get() / 100} s of the room sent as silence, $loud, microphone for ${if (LivePrefs.ear.value.dictation) "dictation" else "calls"}"

    /** Whether the user is recorded. What they said before it was switched off is still sent. */
    fun record(want: Boolean) {
        synchronized(lock) {
            if (over || want == on) return
            on = want
            lock.notifyAll()
            if (want && ears == null) Thread({
                val m = model() ?: return@Thread
                val late = synchronized(lock) { (over || ears != null).also { if (!it) { ears = m; speech = LiveSpeech(m) } } }
                if (late) m.close()
            }, "vscreen-live-speech").apply { isDaemon = true }.start()
            if (want) Thread(::recording, "vscreen-live-mic").apply { priority = Thread.MAX_PRIORITY; isDaemon = true }.let { recorder = it; it.start() }
        }
    }

    /** How long what was said still waits to be sent. */
    val behindMs: Int get() = synchronized(lock) { waiting.size * 10 }

    private fun recording() {
        val me = Thread.currentThread()
        fun mine() = on && recorder === me
        val ear = Ear()
        val mic = try { open() } catch (e: Exception) { AppLogger.warning("Live", "microphone: ${e.javaClass.simpleName}: ${e.message}"); null }
        if (mic == null) { if (mine()) told.deaf(); return }
        try {
            var nothing = 0
            while (mine()) {
                val p = ShortArray(PIECE)
                if (!mic.read(p)) { if (mine()) told.deaf(); break }
                if (p.all { it.toInt() == 0 }) { if (++nothing == DEAF) told.deaf() } else nothing = 0
                val db = loudness(p)
                val goes = ear.hear(p, db)
                synchronized(lock) {
                    if (!mine()) return
                    waiting += Piece(p, !ear.voiced(db), goes)
                    if (goes) for (i in waiting.lastIndex - 1 downTo maxOf(0, waiting.lastIndex - HOLD)) if (waiting[i].goes) break else waiting[i].goes = true
                    if (waiting.size > KEEP) waiting.removeFirst()
                    lock.notifyAll()
                }
            }
        } catch (e: Exception) {
            AppLogger.warning("Live", "recording: ${e.javaClass.simpleName}: ${e.message}")
            if (mine()) told.deaf()
        } finally {
            quiet("live-mic") { mic.close() }
            ear.stop()
            synchronized(lock) { if (recorder === me) Live.sound.user = 0f }
        }
    }

    // ── to the vendor ─────────────────────────────────────────────────────

    /** When the next piece may go: what waited is sent as fast as it was spoken, never in a burst. */
    private var due = 0L
    private var pause = PAUSE
    private var went = true
    /** It is not known yet whether a word begins in what waits. */
    private fun held() = on && waiting.size <= HOLD && waiting.firstOrNull()?.goes == false

    /**
     * The next 10 ms of the user's voice into [out], silence when there is none. Waits for it: whoever calls this goes at
     * the pace of speech. What is behind is made up for by shortening the pauses.
     */
    fun take(out: ByteBuffer) {
        var p: Piece? = null
        synchronized(lock) {
            due = maxOf(due + PIECE_NS, System.nanoTime() - 5 * PIECE_NS)
            while (true) {
                val now = System.nanoTime()
                val wait = if (now < due) due - now else if (waiting.isEmpty() && on && now < due + LATE_NS) due + LATE_NS - now else break
                lock.wait(wait / 1_000_000, (wait % 1_000_000).toInt())
            }
            while (true) {
                if (held()) break
                val next = waiting.removeFirstOrNull() ?: break
                p = next
                pause = if (next.quiet) pause + 1 else 0
                if (pause <= PAUSE || waiting.size < SLACK || (0 until AHEAD).any { !waiting[it].quiet }) break
            }
        }
        out.clear()
        val to = out.order(ByteOrder.nativeOrder()).asShortBuffer()
        val sound = p?.sound
        val goes = p?.goes ?: went
        // From silence to sound and back within 10 ms, not at once: that would be a click.
        val from = if (went) 1f else 0f
        val by = ((if (goes) 1f else 0f) - from) / to.capacity()
        for (i in 0 until to.capacity()) to.put(i, ((sound?.getOrNull(i) ?: 0) * (from + by * i)).toInt().toShort())
        went = goes
        if (!goes) sentAsSilence.incrementAndGet()
    }

    // ── what is heard ─────────────────────────────────────────────────────

    /** Pieces recorded since the model was last heard. */
    @Volatile private var sinceModel = ECHO

    /** Follows the user's voice, piece by piece. On the recorder's thread. */
    private inner class Ear {
        private val gate = Gate()
        private val bars = Bars()
        private var speaking = false
        /** Not to be left out when what is behind is made up for; the model's echo neither, someone may speak over it. */
        fun voiced(db: Double) = gate.over(db)

        /** Whether this is to be sent as it is. */
        fun hear(p: ShortArray, db: Double): Boolean {
            // What the microphone hears while the model speaks is the model. It is sent, for someone may speak over it;
            // WebRTC takes the model's part out.
            val echo = sinceModel < ECHO
            if (echo) sinceModel++
            gate.hear(if (echo) -120.0 else db)
            if (!echo) loud.add(speaking, db)
            try { speech?.let { if (echo) it.rest() else it.hear(p) } }
            catch (e: ai.onnxruntime.OrtException) { AppLogger.warning("Live", "speech model: ${e.message}"); speech = null }
            val s = speech
            val now = s?.open ?: gate.open
            // The room moves the line a little: the microphone is on, but nobody is heard.
            Live.sound.user = if (echo) 0f else if (now || s == null) shown(db) else shown(db) * 0.25f
            if (now != speaking) { speaking = now; if (now) { bars.clear(); told.began() } else told.ended(clip()) }
            if (speaking) bars.add(shown(db))
            return echo || now || s == null
        }
        private fun clip() = bars.clip()?.takeIf { (speech?.spokenMs ?: WORD_MS) >= WORD_MS }
        fun stop() { if (speaking) { speaking = false; told.ended(clip()) } }
    }

    private var rest = MODEL_REST
    @Volatile private var speaks = false
    /** The model's voice as it is played: 16 bit, 10 ms. */
    fun played(pcm: ByteArray) {
        val p = ShortArray(pcm.size / 2).also { ByteBuffer.wrap(pcm).order(ByteOrder.nativeOrder()).asShortBuffer().get(it) }
        val db = loudness(p)
        rest = if (db > MODEL_DB) 0 else rest + 1
        val now = rest < MODEL_REST
        if (now) sinceModel = 0
        Live.sound.model = if (now) shown(db) else 0f
        if (now != speaks) { speaks = now; told.model(now) }
    }

    /** Nothing is played any more. */
    fun silent() { rest = MODEL_REST; Live.sound.model = 0f; if (speaks) { speaks = false; told.model(false) } }

    override fun close() {
        synchronized(lock) { over = true; on = false; waiting.clear(); lock.notifyAll(); ears.also { ears = null } }?.close()
        Live.sound.model = 0f
    }

    /** How loud the user and the room are on average: of the sound, not of its decibels, or the pauses between words would decide. */
    private class Loudness {
        private val sum = DoubleArray(2)
        private val n = IntArray(2)
        @Synchronized fun add(user: Boolean, db: Double) { val i = if (user) 0 else 1; sum[i] += 10.0.pow(db / 10); n[i]++ }
        @Synchronized override fun toString() = "user ${of(0)} dB, room ${of(1)} dB"
        private fun of(i: Int) = if (n[i] == 0) "-" else "${(10 * log10(maxOf(sum[i] / n[i], 1e-12))).toInt()}"
    }

    /** Speech, told from the room by how loud it is. The room is what the pauses sound like. */
    internal class Gate {
        private var floor = -55.0
        private var up = 0
        private var down = 0
        /** Someone is speaking: short pauses between words count as speech. */
        var open = false; private set

        fun hear(db: Double) {
            if (db > -110) floor = if (db < floor) floor + (db - floor) * 0.1 else (floor + 0.03).coerceAtMost(-32.0)
            if (over(db)) { up++; down = 0 } else if (++down > 5) up = 0
            if (!open && up >= 5) open = true else if (open && down >= 60) { open = false; up = 0 }
        }
        fun over(db: Double) = db > maxOf(floor + 12, -46.0)
    }

    /** The shape of what was said, for the eye. */
    private class Bars {
        private val tenths = ArrayList<Float>()
        private var n = 0
        fun clear() { tenths.clear(); n = 0 }
        fun add(v: Float) { if (n++ % 10 == 0) tenths += v else tenths[tenths.lastIndex] = maxOf(tenths.last(), v) }
        /** The 600 ms of silence that ended it are not part of it. */
        fun clip(): Live.Clip? = tenths.dropLastWhile { it < 0.12f }.takeIf { it.size >= 3 }?.let { Live.Clip(it.size * 100, squeezed(it)) }
    }
}

/** [v] in at most [most] bars, each as tall as the tallest it stands for, in hundredths. */
internal fun squeezed(v: List<Float>, most: Int = 26): List<Int> {
    if (v.isEmpty()) return emptyList()
    val n = minOf(most, v.size)
    return (0 until n).map { i -> (v.subList(i * v.size / n, maxOf(i * v.size / n + 1, (i + 1) * v.size / n)).max() * 100).toInt() }
}

/** How loud the user and the model are at this moment, 0 to 1. The page reads it as it draws; nobody is told of a change. */
class LiveSound {
    @Volatile var user = 0f
    @Volatile var model = 0f
}

@SuppressLint("MissingPermission") // the page asks for it before anyone is recorded
private fun phoneMic(): LiveVoice.Mic? {
    val least = AudioRecord.getMinBufferSize(LiveVoice.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val r = AudioRecord(if (LivePrefs.ear.value.dictation) MediaRecorder.AudioSource.VOICE_RECOGNITION else MediaRecorder.AudioSource.VOICE_COMMUNICATION, LiveVoice.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(least * 2, LiveVoice.RATE / 5 * 2))
    // The model answers through the loudspeaker (or headset), not the earpiece. The phone's own canceller only knows the
    // call path; WebRTC's takes the voice out, and two of them in a row spoil each other's work.
    val effects = listOfNotNull(
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId)?.also { it.enabled = false } else null,
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId)?.also { it.enabled = false } else null)
    fun free() { effects.forEach { quiet("live-mic-effect") { it.release() } }; r.release() }
    if (r.state != AudioRecord.STATE_INITIALIZED) { free(); return null }
    r.startRecording()
    if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) { free(); return null }
    return object : LiveVoice.Mic {
        override fun read(into: ShortArray): Boolean {
            var n = 0
            while (n < into.size) n += r.read(into, n, into.size - n).also { if (it <= 0) return false }
            return true
        }
        override fun close() { quiet("live-mic-stop") { r.stop() }; free() }
    }
}
