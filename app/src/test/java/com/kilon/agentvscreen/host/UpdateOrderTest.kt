package com.kilon.agentvscreen.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateOrderTest {
    @Test fun channelPrecedesCounterWithinEachVersion() {
        val versions = listOf("2.0.4-beta8", "2.0.4", "v2.1.0-alpha1", "2.1.0-alpha2", "2.1.0-alpha3", "2.1.0-alpha10", "2.1.0-beta1", "2.1.0-beta2", "2.1.0-rc1", "2.1.0", "2.1.1-alpha1")
        for ((older, newer) in versions.zipWithNext()) {
            assertTrue("$older < $newer", Updates.compare(older, newer) < 0)
            assertTrue("$newer > $older", Updates.compare(newer, older) > 0)
        }
        assertEquals(0, Updates.compare("v2.1.0-beta1", "2.1.0-beta1"))
    }

    @Test fun betaChannelOffersBetasAndReleaseCandidatesButNotAlphas() {
        fun r(v: String) = Updates.Release(v, v, "", "", null, v.contains('-'))
        val list = listOf(r("2.1.0-alpha3"), r("2.1.0-beta1"), r("2.0.4"))
        assertEquals("2.1.0-beta1", Updates.pick(list, Updates.Channel.BETA, "2.0.4")?.version)
        assertEquals("2.1.0-beta1", Updates.pick(list, Updates.Channel.BETA, "2.1.0-alpha3")?.version)
        assertEquals(null, Updates.pick(list, Updates.Channel.STABLE, "2.0.4"))
        assertFalse(Updates.onChannel(r("2.1.0-alpha3"), Updates.Channel.BETA))
        assertTrue(Updates.onChannel(r("2.1.0-rc1"), Updates.Channel.BETA))
        assertFalse(Updates.onChannel(r("2.1.0-rc1"), Updates.Channel.STABLE))
        assertTrue(Updates.onChannel(r("2.1.0"), Updates.Channel.STABLE))
    }
}
