package com.kilon.agentvscreen.live

import android.content.Context
import com.kilon.agentvscreen.api.ApiConfig
import com.kilon.agentvscreen.api.Tokens
import com.kilon.agentvscreen.cmd.Call
import com.kilon.agentvscreen.cmd.NativeOffloadResult
import com.kilon.agentvscreen.cmd.VScreenOffloadHandler
import com.kilon.agentvscreen.cmd.VScreenOptions
import com.kilon.agentvscreen.cmd.liveCmd
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.ExecAllowlist
import com.kilon.agentvscreen.core.VScreenRemoteDisplay
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.core.VScreenStore
import com.kilon.agentvscreen.core.withTestDisplay
import com.kilon.agentvscreen.host.HostService
import com.kilon.agentvscreen.host.ShizukuManager
import com.kilon.agentvscreen.host.StrongConfirm
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Whole conversations with a vendor that is only pretended: what ends a connection, and what is left of the conversation. */
@RunWith(RobolectricTestRunner::class)
class LiveRunTest {
    private val ctx: Context = RuntimeEnvironment.getApplication()

    private class Link(val spec: LiveSpec, val screen: LiveScreen, val told: LiveEvents) : LiveLink {
        val said = CopyOnWriteArrayList<String>()
        val reports = CopyOnWriteArrayList<String>()
        @Volatile var closed = false
        override fun say(text: String) { said += text }
        override fun mic(on: Boolean) {}
        override fun speaker(on: Boolean) {}
        override fun cleared() {}
        override fun report(id: String, outcome: LiveOutcome, atNs: Long, modifiers: List<String>) { reports += "$id $outcome" }
        override val rttMs: Int? = 20
        override fun close() { closed = true }
        /** The model says [words] and is done. */
        fun answer(words: String) {
            told.steps(listOf(LiveStep("w${words.hashCode()}", null, listOf(LiveCommand.Draw(LiveMark("w${words.hashCode()}", Shape.Words(words)))))))
            told.steps(listOf(LiveStep("stop${words.hashCode()}", null, listOf(LiveCommand.Finish))))
        }
    }
    private object Me : LiveAccount {
        override val state = MutableStateFlow<LiveAccount.State>(LiveAccount.State.In("me", null))
        override fun load(ctx: Context) {}
        override fun signIn(ctx: Context) {}
        override fun finishWith(ctx: Context, address: String) = false
        override fun cancel() {}
        override fun signOut(ctx: Context) {}
    }
    private class Vendor : LiveProvider {
        override val id = "pretended"; override val title = "Vendor"; override val voice = true
        override val options = emptyList<LiveOption>(); override val account = Me; override val hosts = emptyList<String>()
        val links = CopyOnWriteArrayList<Link>()
        /** How the connections to come end before they stand. */
        val refusals = ArrayDeque<LiveFault>()
        override fun check(route: LiveRoute) {}
        override fun connect(ctx: Context, spec: LiveSpec, screen: LiveScreen, events: LiveEvents): LiveLink {
            val no = refusals.removeFirstOrNull()
            if (no != null) events.ended(no) else { screen.book(links.size + 1L, LivePicture(480, 720, 320, 480, 0, 0)); events.ready() }
            return Link(spec, screen, events).also { links += it }
        }
    }
    private val vendor = Vendor()
    private val source = VScreenShell.taskSource
    private val runner = VScreenShell.runner
    private val alive = HostService::class.java.getDeclaredField("running").apply { isAccessible = true }.get(null) as MutableStateFlow<Boolean>

    @Before fun setUp() {
        VScreenStore.init(ctx); ApiConfig.init(ctx); Tokens.init(ctx); StrongConfirm.resetForTests()
        VScreenShell.taskSource = { listOf(VScreenRemoteDisplay.DisplayTask(1, "com.example.shop/.Main", true, 1, null)) }
        LiveProviders.stand = vendor
        alive.value = true
        Live.leave(ctx); LiveLog.clear(ctx); logged { it.isEmpty() }
    }
    @After fun tearDown() {
        Live.leave(ctx)
        // Robolectric empties every looper when a test ends. A session still closing then loses its goodbye to the frame
        // thread, waits for it forever, and every later one waits for that session.
        val turn = Live::class.java.getDeclaredField("lastTurn").apply { isAccessible = true }.get(Live)
        (turn?.let { Live.Turn::class.java.getDeclaredField("done").apply { isAccessible = true }.get(it) } as CountDownLatch?)
            ?.let { assertTrue("closed", it.await(10, TimeUnit.SECONDS)) }
        LiveProviders.stand = null
        alive.value = false
        StrongConfirm.resetForTests()
        LivePrefs.setAgents(ctx, true)
        VScreenShell.taskSource = source
        VScreenShell.runner = runner
    }

    private fun until(what: String, ms: Long = 5_000, ok: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!ok()) { assertTrue("$what; ${Live.state.value}", System.nanoTime() < end); Thread.sleep(10) }
    }
    private fun pass(sec: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(sec))
    private fun logged(ok: (List<LiveLog.Entry>) -> Boolean) { LiveLog.load(ctx); until("log ${LiveLog.entries.value}") { LiveLog.entries.value?.let(ok) == true } }
    private fun texts() = Live.state.value.lines.map { it.text }
    private fun owner(sid: String?) = BackgroundOperation.updateStateForTest { it.copy(ownerSessionId = sid) }
    private fun session(block: () -> Unit) = withTestDisplay(Live.SESSION) { block() }
    private fun asked(text: String, n: Int = 0): Link {
        Live.start(ctx, text, voice = false)
        until("told") { vendor.links.getOrNull(n)?.said?.isNotEmpty() == true }
        return vendor.links[n]
    }

    @Test fun aConversationOutlivesItsConnection() = session {
        val first = asked("看看存储空间")
        first.answer("还剩 154 GB")
        until("done") { Live.state.value.phase == Live.Phase.READY && first.reports.size == 2 }
        val id = Live.state.value.id
        until("idle") { pass(5); !Live.state.value.on }
        assertTrue("the page stays with it", Live.state.value.shown); assertNull(Live.state.value.fault)
        assertEquals(listOf("看看存储空间", "还剩 154 GB"), texts())
        until("closed") { first.closed }

        val second = asked("那电量呢", 1)
        assertEquals(id, Live.state.value.id)
        assertEquals(listOf("看看存储空间", "还剩 154 GB", "那电量呢"), texts())
        assertEquals("what was said goes along", listOf("看看存储空间", "还剩 154 GB"), second.spec.history.map { it.text })
        assertEquals("and so does what the model remembers", first.spec.memory, second.spec.memory)
        assertEquals(listOf("那电量呢"), second.said)

        Live.end() // Stop: the user is still in the conversation
        assertTrue(Live.state.value.parked)
        logged { it.singleOrNull()?.let { e -> e.at == id && e.open && e.lines.size == 3 } == true }
        Live.leave(ctx)
        assertFalse(Live.state.value.shown)
        logged { !it.single().open }

        asked("新的事", 2)
        assertEquals("a new conversation knows nothing of it", 0, vendor.links[2].spec.history.size)
        assertTrue(vendor.links[2].spec.memory != first.spec.memory)
        Live.leave(ctx)
        logged { it.size == 2 }
        Live.resume(LiveLog.entries.value!!.last())
        assertEquals("an earlier one is gone on with", id, Live.state.value.id)
        assertEquals("那电量呢", asked("继续", 3).spec.history.last().text)
    }

    @Test fun theStatusFollowsWhatIsDone() = session {
        val link = asked("看看存储空间")
        assertFalse("told, but nothing is done yet", Live.state.value.acting)
        link.told.steps(listOf(LiveStep("w", null, listOf(LiveCommand.Draw(LiveMark("w", Shape.Words("先看看")))))))
        until("said") { "先看看" in texts() }
        assertFalse("words are no deed", Live.state.value.acting)
        link.told.steps(listOf(LiveStep("t", null, listOf(LiveCommand.Move(Axis.To(9.0), Axis.To(9.0)), LiveCommand.Tap))))
        assertTrue(Live.state.value.acting)
        until("reported") { link.reports.any { it.startsWith("t ") } }
        pass(3)
        until("over") { !Live.state.value.acting }
        assertEquals("still at work, between two steps", Live.Phase.WORKING, Live.state.value.phase)
        Live.end(); assertFalse(Live.state.value.acting)
    }

    @Test fun aConversationSurvivesTheProcess() = session {
        asked("看看存储空间").answer("还剩 154 GB")
        logged { it.singleOrNull()?.lines?.size == 2 }
        val kept = LiveLog.parse(LiveLog.write(LiveLog.entries.value!!)) // nobody got to say goodbye
        assertTrue(kept.single().open)
        Live.leave(ctx)
        val looked = Live::class.java.getDeclaredField("looked").apply { isAccessible = true }
        looked.set(null, false)
        Live.back(ctx, kept.map { it.copy(last = it.last - 9 * 3_600_000L) })
        assertFalse("from long ago", Live.state.value.shown)
        looked.set(null, false)
        Live.back(ctx, kept)
        assertTrue(Live.state.value.parked); assertEquals(listOf("看看存储空间", "还剩 154 GB"), texts())
        Live.leave(ctx); Live.back(ctx, kept)
        assertFalse("the user left it", Live.state.value.shown)
    }

    @Test fun aScreenThatIsBuiltAnewEndsNothing() = session {
        val link = asked("打开横屏应用")
        owner(null); Thread.sleep(400); pass(3); Thread.sleep(400)
        assertTrue(Live.state.value.on)
        owner(Live.SESSION); Thread.sleep(400); pass(30); Thread.sleep(400)
        assertTrue(Live.state.value.on)
        // Gone for good, it is asked for once more.
        owner(null); Thread.sleep(400); pass(5)
        until("asked for again") { BackgroundOperation.state.value.ownerSessionId == Live.SESSION }
        assertTrue(Live.state.value.on); assertFalse(link.closed)
        // Somebody else's screen is not.
        owner("other")
        until("ended") { !Live.state.value.on }
        assertTrue(Live.state.value.parked); assertEquals("other", BackgroundOperation.state.value.ownerSessionId)
    }

    @Test fun aBrokenConnectionIsTakenUpWithWhatWasGoingOn() = session {
        val first = asked("买咖啡")
        first.told.steps(listOf(LiveStep("a", null, listOf(LiveCommand.Pause(0)))))
        first.told.ended(LiveFault(LiveFault.Kind.NETWORK, "expired"))
        until("again") { vendor.links.getOrNull(1)?.said?.isNotEmpty() == true }
        assertTrue(vendor.links[1].said.single().endsWith("already done: 买咖啡"))
        assertEquals(first.spec.memory, vendor.links[1].spec.memory)
        vendor.links[1].told.ended(LiveFault(LiveFault.Kind.BUSY_ACCOUNT))
        until("ended") { !Live.state.value.on }
        assertEquals(LiveFault.Kind.BUSY_ACCOUNT, Live.state.value.fault?.kind)
        assertTrue("why is said where the user is", Live.state.value.parked)
        asked("买咖啡", 2)
        assertEquals("trying again says nothing twice", listOf("买咖啡"), texts())
    }

    @Test fun aVendorThatPutSomethingAsideIsAskedAgainAtOnce() = session {
        vendor.refusals += LiveFault(LiveFault.Kind.NETWORK, "invalid_session", again = true)
        asked("看看天气", 1)
        assertTrue(Live.state.value.on)
        Live.leave(ctx)
        vendor.refusals += LiveFault(LiveFault.Kind.NO_ACCESS)
        Live.start(ctx, null, voice = false)
        until("refused") { !Live.state.value.on }
        assertFalse("nothing was said: the page to begin on", Live.state.value.shown)
        assertEquals(LiveFault.Kind.NO_ACCESS, Live.state.value.fault?.kind)
    }

    /** With Root, and where Shizuku runs no commands itself, the privileged service checks each one against its list. */
    @Test fun anEmptyScreenBeginsWithAnAppListThePrivilegedServiceLetsThrough() = session {
        val sent = CopyOnWriteArrayList<List<String>>()
        VScreenShell.taskSource = { emptyList() }
        VScreenShell.runner = { argv, _ -> sent += argv.toList(); ShizukuManager.ProcessResult(0, "", "") }
        asked("看看天气")
        val start = sent.first { it.take(2) == listOf("am", "start") }
        assertTrue("$start", start.last().endsWith("LiveHomeActivity"))
        for (argv in sent) assertNull("$argv", ExecAllowlist.check(argv.toTypedArray(), null, null, ctx.packageName, "/data/app/base.apk"))
        assertTrue(Live.state.value.on)
    }

    // ── tasks from agents ─────────────────────────────────────────────────

    private fun agent(name: String): Call = Tokens.createLevel(name, Tokens.FREE).first.let { t -> Call("work", t.id, t.name, t.scopes) }
    private val claude by lazy { agent("Claude") }
    private val codex by lazy { agent("Codex") }
    /** Past the gate every command goes through: it would look for Shizuku. */
    private fun run(vararg args: String, call: Call = claude): NativeOffloadResult = Call.with(call) {
        val h = VScreenOffloadHandler(ctx)
        try { h.liveCmd(call.session, VScreenOptions.args("live", VScreenOptions.normalize("live", args.toList()))) } catch (e: ActionError) { h.err(e.code, e.message.orEmpty()) }
    }
    private fun later(vararg args: String) = CompletableFuture.supplyAsync { run(*args) }

    @Test fun anAgentsTaskComesBackWithItsAnswer() = session {
        owner("work"); BackgroundOperation.onTaskStarted("work") // the agent was at the screen itself
        val reply = later("找最便宜的耳机，报名字和价格")
        until("told") { vendor.links.firstOrNull()?.said?.isNotEmpty() == true }
        assertEquals(Live.SESSION, BackgroundOperation.state.value.ownerSessionId)
        val link = vendor.links.single()
        assertTrue(link.said.single().startsWith("找最便宜的耳机，报名字和价格\n\n"))
        assertEquals("the page says who asked", "Claude", Live.state.value.lines.single().by)
        assertEquals("LIVE_BUSY", run("另一件事").code)
        assertEquals("LIVE_BUSY", run("另一件事", call = codex).code)
        assertEquals("TASK_NOT_FOUND", run(call = codex).code)
        assertEquals("LIVE_RUNNING", run("--wait", "0s").code)
        link.answer("A 款 99 元")
        until("settled") { link.reports.size == 2 }
        until("the agent has its answer") { pass(1); reply.isDone }
        val r = reply.get()
        assertEquals("OK", r.code); assertEquals("A 款 99 元", r.data!!.getString("answer")); assertTrue(r.output, "A 款 99 元" in r.output)
        assertFalse("an agent's task does not stay on the user's page", Live.state.value.shown)
        until("the screen is free again") { !BackgroundOperation.isTaskActive(Live.SESSION) }

        val more = later("第二便宜的呢", "--more")
        until("told again") { vendor.links.getOrNull(1)?.said?.isNotEmpty() == true }
        assertEquals("the same conversation", link.spec.memory, vendor.links[1].spec.memory)
        assertEquals(listOf("找最便宜的耳机，报名字和价格", "A 款 99 元"), vendor.links[1].spec.history.map { it.text })
        assertEquals("OK", run("stop").let { if (it.code == "LIVE_STOPPED") "OK" else it.code })
        assertEquals("LIVE_STOPPED", more.get(10, TimeUnit.SECONDS).code)
    }

    @Test fun anAgentStaysOutOfTheUsersConversation() = session {
        asked("帮我看看")
        assertEquals("LIVE_BUSY", run("做点别的").code)
        Live.end()
        val mine = Live.state.value.id
        val reply = later("做点别的")
        until("told") { vendor.links.getOrNull(1)?.said?.isNotEmpty() == true }
        assertTrue(Live.state.value.id != mine); assertEquals(0, vendor.links[1].spec.history.size)
        Live.end() // the user's Stop
        assertEquals("LIVE_STOPPED", reply.get(10, TimeUnit.SECONDS).code)
        assertEquals("theirs is on the page again", listOf(mine, "帮我看看"), listOf(Live.state.value.id, texts().single()))
        assertTrue(Live.state.value.parked)
    }

    @Test fun nothingIsHandedOverAgainstTheUsersWill() = session {
        LivePrefs.setAgents(ctx, false)
        assertEquals("LIVE_OFF", run("x").code)
        LivePrefs.setAgents(ctx, true)
        BackgroundOperation.updateStateForTest { it.copy(userStopped = true) }
        assertEquals("USER_STOPPED", run("x").code)
        BackgroundOperation.updateStateForTest { it.copy(userStopped = false, takeoverSessionId = Live.SESSION) }
        assertEquals("USER_TAKEOVER", run("x").code)
        BackgroundOperation.updateStateForTest { it.copy(takeoverSessionId = null) }
        assertTrue(vendor.links.isEmpty())
    }
}
