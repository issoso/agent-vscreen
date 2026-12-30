package com.kilon.agentvscreen.live

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.OnnxRuntime
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.quiet
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin

/**
 * Whether the user speaks, told from everything else a microphone hears. Loudness alone cannot tell: next to a
 * television or with music on, someone "spoke" nearly all the time, and the vendor's model, which gets the same sound,
 * went on waiting for the end of the sentence. A small model knows a voice from a noise ([Silero]); of the voices, one
 * much fainter than the user's own is somebody else's. In doubt it is the user: a word too many costs a moment, a word
 * lost costs the instruction.
 */
internal class LiveSpeech(private val voice: Model) {
    /** How likely it is that [CHUNK] samples at 16 kHz, following the ones before, hold a voice. */
    internal interface Model : AutoCloseable { fun of(chunk: FloatArray): Float }

    companion object {
        /** The model's own piece: 32 ms at 16 kHz. */
        const val CHUNK = 512
        private const val CHUNK_S = 0.032
        private const val ON = 0.5f
        private const val OFF = 0.35f
        /** Two pieces in a row, so that a click is no word. */
        private const val FIRST = 2
        /** 600 ms: a pause between two words is part of what is said. */
        private const val REST = 19
        /** A voice this much fainter than the user's is not the user's. */
        private const val FAR_DB = 12.0
        /** So much a second the user's loudness is forgotten: someone who moved away is heard again soon. */
        private const val FORGET_DB = 0.5
        private const val NOTHING_DB = -60.0
        private const val FAINT_DB = -55.0

        /** 48 kHz to 16 kHz: what is above 7.2 kHz is taken out first, or it would come back as a noise below. */
        private val LOW = DoubleArray(48) { i ->
            val t = i - 23.5
            val x = 2 * 7_200.0 / LiveVoice.RATE * t
            sin(PI * x) / (PI * x) * (0.5 - 0.5 * cos(2 * PI * (i + 0.5) / 48))
        }.let { h -> val sum = h.sum(); FloatArray(h.size) { (h[it] / sum).toFloat() } }
    }

    /** Someone is speaking, and it is the user; short pauses count as speech. */
    var open = false; private set
    /** How long a voice was heard since [open], pauses left out. */
    var spokenMs = 0; private set

    /** For the log: 32 ms pieces with a voice too faint to be the user's. */
    var fainter = 0; private set

    private val past = FloatArray(LOW.size + LiveVoice.PIECE)
    private val chunk = FloatArray(CHUNK)
    private var n = 0
    private var power = 0.0
    private var level = NOTHING_DB
    private var user = NOTHING_DB
    private var up = 0
    private var down = 0
    private var idle = 0

    /** The next 10 ms. */
    fun hear(p: ShortArray) {
        idle = 0
        System.arraycopy(past, LiveVoice.PIECE, past, 0, LOW.size)
        for (i in p.indices) past[LOW.size + i] = p[i] / 32768f
        for (i in 0 until LiveVoice.PIECE step 3) {
            var v = 0f
            for (k in LOW.indices) v += past[i + 1 + k] * LOW[k]
            chunk[n++] = v
            power += v * v
            if (n == CHUNK) { judge(voice.of(chunk), 10 * log10(max(1e-12, power / CHUNK))); n = 0; power = 0.0 }
        }
    }

    /** 10 ms in which the model's voice is in the room: they say nothing about the user, who has stopped when there are many. */
    fun rest() { if (open && ++idle >= REST * 32 / 10) close() }
    private fun close() { open = false; up = 0; down = 0 }

    internal fun judge(p: Float, db: Double) {
        level = if (db > level) db else level + (db - level) * 0.12 // a word is as loud as it begins, and fades slowly
        val near = level > user - FAR_DB && level > FAINT_DB
        if (p >= ON && level > user) user += (level - user) * 0.3
        if (p >= ON && !near) fainter++
        user = max(NOTHING_DB, user - FORGET_DB * CHUNK_S)
        if (p >= (if (open) OFF else ON) && near) { up++; down = 0; if (open) spokenMs += 32 }
        else if (++down > 2) up = 0
        if (!open && up >= FIRST) { open = true; spokenMs = 32 * FIRST } else if (open && down >= REST) close()
    }
}

/** Silero VAD (MIT, assets/vscreen-voice). It remembers what came before: one for each session. */
internal class Silero private constructor(private val session: OrtSession) : LiveSpeech.Model {
    companion object {
        private const val PATH = "vscreen-voice/silero_vad.onnx"
        /** Of the piece before, so that a word is not cut between two. */
        private const val LEAD = 64

        fun load(): Silero? = try {
            BackgroundOperation.appContextOrNull()?.let { ctx ->
                val model = ctx.assets.open(PATH).use { it.readBytes() }
                val options = OnnxRuntime.sessionOptions(ctx, OrtSession.SessionOptions.OptLevel.ALL_OPT)
                try { Silero(OnnxRuntime.environment(ctx).createSession(model, options)) } finally { options.close() }
            }
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            AppLogger.warning("Live", "no speech model, by loudness only: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private val env = OnnxRuntime.environment()
    private val input = FloatArray(LEAD + LiveSpeech.CHUNK)
    private var state = FloatArray(2 * 128)
    private val rate = OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(16_000)), longArrayOf())
    private var closed = false

    @Synchronized override fun of(chunk: FloatArray): Float {
        if (closed) return 0f
        System.arraycopy(input, LiveSpeech.CHUNK, input, 0, LEAD)
        System.arraycopy(chunk, 0, input, LEAD, LiveSpeech.CHUNK)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())).use { x ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)).use { s ->
                session.run(mapOf("input" to x, "state" to s, "sr" to rate)).use { r ->
                    state = FloatArray(state.size).also { (r.get("stateN").get() as OnnxTensor).floatBuffer.get(it) }
                    return (r.get("output").get() as OnnxTensor).floatBuffer.get(0)
                }
            }
        }
    }

    @Synchronized override fun close() { if (closed) return; closed = true; quiet("live-speech") { rate.close(); session.close() } }
}
