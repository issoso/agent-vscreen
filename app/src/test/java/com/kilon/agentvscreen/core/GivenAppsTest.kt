package com.kilon.agentvscreen.core

import android.app.Application
import com.kilon.agentvscreen.api.ApiConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** #161: an app the user had taken and closed stayed "with the user", and the agent could never touch it again. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class GivenAppsTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val source = VScreenShell.taskSource
    private var main: List<VScreenRemoteDisplay.DisplayTask>? = emptyList()
    private var ours: List<VScreenRemoteDisplay.DisplayTask> = emptyList()
    private fun task(id: Int, component: String?) = VScreenRemoteDisplay.DisplayTask(id, component, true, 1, null)

    @Before fun setUp() { ApiConfig.init(ctx); VScreenShell.taskSource = { if (it == 0) main else ours } }
    @After fun tearDown() { VScreenOwnership.clear(ctx, "test"); VScreenShell.taskSource = source }

    private fun look() { VScreenOwnership.stretchEnd(ctx, VScreenOwnership.stretchBegin(ctx, "s", emptyList())) }
    private fun pass(ms: Long) { ShadowSystemClock.advanceBy(Duration.ofMillis(ms)); look() }
    private fun input() = Guard.check(Guard.Act.INPUT, "example.shop", "s")
    private fun taken(block: () -> Unit) = withTestDisplay("s") {
        main = listOf(task(9, "example.shop/.Main")); ours = emptyList()
        VScreenOwnership.movedByUser(ctx, "s", "example.shop", 9, null)
        assertEquals("APP_WITH_USER", (input() as Guard.Verdict.Deny).code)
        block()
    }

    @Test fun swipedAwayItIsNobodysAndTheAgentHears() = taken {
        pass(5_000); assertNotNull("in the background it is still theirs", VScreenOwnership.givenFor("example.shop"))
        main = emptyList()
        pass(500); assertNotNull("a task being moved is on no screen for a moment", VScreenOwnership.givenFor("example.shop"))
        pass(3_000); assertNull(VScreenOwnership.givenFor("example.shop"))
        assertEquals(Guard.Verdict.Allow, input())
        assertEquals(Guard.Verdict.Allow, Guard.check(Guard.Act.OPEN, "example.shop", "s"))
    }

    @Test fun whatCannotBeReadIsNotGone() = taken {
        main = null
        pass(1_000); pass(10_000)
        assertNotNull(VScreenOwnership.givenFor("example.shop"))
        VScreenOwnership.handBack(ctx, "example.shop", "agent")
        assertNotNull("nothing was moved: it stays with the user", VScreenOwnership.givenFor("example.shop"))
        main = listOf(task(9, null))
        pass(1_000); pass(10_000)
        assertNotNull("there, with nothing to show just now", VScreenOwnership.givenFor("example.shop"))
    }

    @Test fun aCopyTheUserAgreedToIsTheAgents() = taken {
        assertTrue("not without asking", Guard.check(Guard.Act.OPEN, "example.shop", "s") is Guard.Verdict.Deny)
        VScreenOwnership.agentLaunched("s", "example.shop")
        assertTrue("it did not open here", input() is Guard.Verdict.Deny)
        ours = listOf(task(12, "example.shop/.Main"))
        VScreenOwnership.agentLaunched("s", "example.shop")
        assertEquals(Guard.Verdict.Allow, input())
    }

    @Test fun anotherAppLeavesItWithTheUser() = taken {
        ours = listOf(task(13, "example.notes/.Main"))
        VScreenOwnership.agentLaunched("s", "example.notes")
        assertEquals("it works on the other one", Guard.Verdict.Allow, input())
        assertTrue("and does not open this one unasked", Guard.check(Guard.Act.OPEN, "example.shop", "s") is Guard.Verdict.Deny)
    }
}
