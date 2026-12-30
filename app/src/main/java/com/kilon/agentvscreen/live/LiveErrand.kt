package com.kilon.agentvscreen.live

import com.kilon.agentvscreen.cmd.Call
import com.kilon.agentvscreen.core.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A task an agent gave to the realtime model ([Live.send]), and what came of it. [session]: the agent's own; [id]: the conversation it is in. */
class LiveErrand internal constructor(val call: Call, val session: String, val id: Long) {
    enum class End {
        /** The model says it is done, or has gone quiet. */
        DONE,
        /** Ended before it was done: by the user, or by the agent itself. */
        STOPPED,
        FAILED,
    }
    private val began = Clock.monoMs()
    private val over = CountDownLatch(1)
    private var took = 0L
    @Volatile var end: End? = null; private set
    @Volatile var fault: LiveFault? = null; private set
    /** The whole conversation, once it has ended. */
    @Volatile internal var lines: List<Live.Line> = emptyList(); private set

    internal fun finish(how: End, why: LiveFault?, told: List<Live.Line>) {
        lines = told; fault = why; took = Clock.monoMs() - began; end = how
        over.countDown()
    }

    val seconds: Int get() = ((if (end != null) took else Clock.monoMs() - began) / 1000).toInt()
    fun await(ms: Long): Boolean = over.await(ms, TimeUnit.MILLISECONDS)

    /** What was said since the last thing asked: the model's words, and why something was refused. */
    fun said(): List<Live.Line> {
        val now = Live.state.value
        val all = if (end == null && now.id == id) Live.still(now.lines) else lines
        return all.drop(all.indexOfLast { it.who == Live.Who.USER } + 1).filter { it.who != Live.Who.DEED }
    }
}
