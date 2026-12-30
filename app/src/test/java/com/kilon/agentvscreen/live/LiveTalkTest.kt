package com.kilon.agentvscreen.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is said in a session, and what becomes of it when the connection goes. */
class LiveTalkTest {
    private fun user(t: String) = Live.Line(Live.Who.USER, t)
    private fun model(t: String, id: String? = null, open: Boolean = false) = Live.Line(Live.Who.MODEL, t, id, open)
    private fun talk(vararg l: Live.Line) = l.fold(emptyList<Live.Line>()) { all, x -> Live.added(all, x) }

    @Test fun theSameWordsAfterOneInstructionAreShownOnce() {
        val l = talk(user("可以画画吗"), model("可以"), model("可以"), model("画好了"), model("可以"))
        assertEquals(listOf("可以画画吗", "可以", "画好了"), l.map { it.text })
        assertEquals("a new instruction may get the same answer", 5, Live.added(Live.added(l, user("再来")), model("可以")).size)
    }

    @Test fun aLineGrowsInPlaceAndIsNotSaidTwiceWhenItIsDone() {
        val l = talk(user("a"), model("剩", "c1", open = true), Live.Line(Live.Who.NOTE, "n"), model("剩余 154 GB", "c1", open = true), model("剩余 154 GB", "c1"))
        assertEquals(listOf("a", "剩余 154 GB", "n"), l.map { it.text })
        assertFalse(l[1].open)
        assertEquals("the announcement of the same words adds nothing", l, Live.added(l, model("剩余 154 GB")))
    }

    @Test fun aRepeatThatWasShownWhileItWasWrittenGoesAgain() {
        val l = talk(user("a"), model("好", "c1"), model("好", "c2", open = true), model("好", "c2"))
        assertEquals(listOf("a", "好"), l.map { it.text })
    }

    @Test fun onlyALostConnectionIsTakenUpAgain() {
        fun f(k: LiveFault.Kind, d: String? = null) = Live.returns(LiveFault(k, d))
        assertTrue(f(LiveFault.Kind.NETWORK)); assertTrue(f(LiveFault.Kind.MEDIA)); assertTrue(f(LiveFault.Kind.REJECTED, "session_expired")); assertTrue(Live.returns(null))
        for (k in listOf(LiveFault.Kind.BUSY_ACCOUNT, LiveFault.Kind.SAFETY, LiveFault.Kind.SIGN_IN, LiveFault.Kind.SCREEN, LiveFault.Kind.EXIT, LiveFault.Kind.NO_ACCESS)) assertFalse("$k", f(k))
    }

    @Test fun whatTheModelUnderstoodStandsUnderWhatWasSaidLast() {
        val clip = Live.Clip(900, listOf(1))
        fun said(id: String) = Live.Line(Live.Who.USER, "", id, clip = clip)
        val l = talk(said("voice-1"), model("好"), said("voice-2"))
        val once = Live.understood(l, "task-1", "打开 QQ")
        assertEquals(listOf("", "好", "", "打开 QQ"), once.map { it.text })
        assertEquals("the model's words are never the user's", listOf(Live.Who.USER, Live.Who.TASK), once.takeLast(2).map { it.who })
        assertEquals(900, once[2].clip?.ms)
        assertEquals("understood better", listOf("", "好", "", "打开微信"), Live.understood(once, "task-1", "打开微信").map { it.text })
        assertEquals("one more task made of the same speech", listOf("", "好", "", "打开 QQ", "看消息"), Live.understood(once, "task-2", "看消息").map { it.text })
        assertEquals("nothing it could belong to", listOf("好", "再来"), Live.understood(talk(model("好")), "task-2", "再来").map { it.text })
        assertEquals("打开 QQ", Live.asked(once)); assertEquals("not told yet", null, Live.asked(once + said("voice-3")))
    }

    @Test fun oneTaskStandsForAllThatWasSaidBeforeIt() {
        fun said(id: String, open: Boolean = false) = Live.Line(Live.Who.USER, "", id, open, Live.Clip(500, listOf(9)))
        val l = Live.did(talk(user("a"), said("voice-1"), said("voice-2")), listOf(Live.Deed.TAP)) + said("voice-3", open = true)
        val w = Live.understood(l, "task-1", "打开设置")
        assertEquals("one bubble for both; what is being said now waits for its own", listOf("a", "", "打开设置", "", ""), w.map { it.text })
        assertEquals(1_000, w[1].clip?.ms); assertTrue(w.last().open)
        val answered = talk(said("voice-1"), model("好"), said("voice-2", open = true))
        assertEquals("an answered one is over", listOf("", "好", "", "再来"), Live.understood(answered, "task-2", "再来").map { it.text })
    }

    @Test fun deedsAreCountedUntilSomebodySaysSomething() {
        val (tap, swipe) = Live.Deed.TAP to Live.Deed.SWIPE
        var l = Live.did(talk(user("a")), listOf(tap))
        l = Live.did(Live.added(l, Live.Line(Live.Who.NOTE, "n")), listOf(tap, swipe))
        assertEquals("a note between them changes nothing", mapOf(tap to 2, swipe to 1), l.single { it.who == Live.Who.DEED }.deeds)
        val more = Live.did(Live.added(l, model("好")), listOf(tap))
        assertEquals(listOf(mapOf(tap to 2, swipe to 1), mapOf(tap to 1)), more.filter { it.who == Live.Who.DEED }.map { it.deeds })
        assertEquals("kept", more.map { it.deeds }, LiveLog.parse(LiveLog.write(listOf(LiveLog.Entry(5, "skydive", 3, true, more)))).single().lines.map { it.deeds })
        assertFalse(Live.talked(Live.did(emptyList(), listOf(tap)))); assertTrue(Live.talked(more))
        assertFalse("not told to the vendor's model", "TAP" in com.kilon.agentvscreen.live.skydive.SkydiveSignal.context(more))
    }

    @Test fun deedsAreWhatTheUserWouldCount() {
        val d = Live.Deeds()
        fun of(vararg c: LiveCommand) = d.of(LiveStep("s", null, c.toList()))
        val at = LiveCommand.Move(Axis.To(1.0), Axis.To(1.0))
        assertEquals(listOf(Live.Deed.TAP), of(at, LiveCommand.Tap))
        assertTrue(of(at, LiveCommand.Down).isEmpty()); repeat(3) { assertTrue(of(at).isEmpty()) }
        assertEquals("one drag", listOf(Live.Deed.SWIPE), of(LiveCommand.Up))
        assertTrue("nothing is held", of(LiveCommand.Release()).isEmpty())
        assertEquals("a word typed key by key", listOf(Live.Deed.TYPE), "abc".flatMap { of(LiveCommand.Press("$it", "$it")) })
        assertEquals(listOf(Live.Deed.KEY), of(LiveCommand.Key("back")))
        assertEquals(listOf(Live.Deed.TYPE), of(LiveCommand.Press("d", "d")))
        assertTrue(of(LiveCommand.Draw(LiveMark("w", Shape.Words("x"))), LiveCommand.Finish).isEmpty())
    }

    @Test fun itMayBeUnderstoodWhileTheUserStillSpeaks() {
        val clip = Live.Clip(900, listOf(1))
        var l = Live.voiced(emptyList(), "voice-1", open = true, null)
        l = Live.understood(l, "task-1", "打开设置")
        assertTrue(l.first().open)
        l = Live.voiced(l, "voice-1", open = false, clip)
        assertEquals("one sound, one task", listOf(900, null), l.map { it.clip?.ms })
        l = Live.voiced(l, "voice-1", open = true, clip) // going on after a breath
        l = Live.understood(l, "task-1", "打开设置，看看电池")
        assertEquals("cut off here, what was understood stays", listOf("打开设置，看看电池" to false), Live.still(l + model("还", "c", open = true)).map { it.text to it.open })
        assertTrue("a cough leaves nothing", Live.voiced(Live.voiced(emptyList(), "voice-2", open = true, null), "voice-2", open = false, null).isEmpty())
    }

    @Test fun sessionsComeBackFromDiskAsTheyWere() {
        val all = listOf(LiveLog.Entry(5, "skydive", 63, true, listOf(user("打开设置").copy(by = "Claude"), model("好的\n完成")), "用量已到上限", last = 90, open = true), LiveLog.Entry(1, "skydive", 4, false, listOf(model("嗨"))))
        assertEquals(all, LiveLog.parse(LiveLog.write(all)))
        val old = LiveLog.parse("""[{"at":7,"lines":[{"who":"USER","text":"打开设置","ms":900,"bars":[50]},{"who":"USER","text":"typed"}]}]""").single()
        assertEquals("kept as the user's own words up to beta10", listOf("USER ", "TASK 打开设置", "USER typed"), old.lines.map { "${it.who} ${it.text}" })
        assertEquals("打开设置", old.title)
        assertEquals("from before there was a last use", 7L, LiveLog.parse("""[{"at":7,"lines":[{"who":"MODEL","text":"a"}]}]""").single().last)
        assertEquals("打开设置", all[0].title); assertEquals("好的\n完成", all[0].answer)
        assertTrue("one without words is nothing to show", LiveLog.parse("""[{"at":1,"lines":[]}]""").isEmpty())
    }
}
