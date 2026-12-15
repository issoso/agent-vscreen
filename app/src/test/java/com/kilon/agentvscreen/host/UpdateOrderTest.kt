package com.kilon.agentvscreen.host

import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateOrderTest {
    @Test fun channelPrecedesCounterWithinEachVersion() {
        val versions = listOf("2.0.4-beta8", "v2.1.0-alpha1", "2.1.0-alpha2", "2.1.0-alpha3", "2.1.0-alpha10", "2.1.0-beta1", "2.1.0-rc1", "2.1.0", "2.1.1-alpha1")
        for ((older, newer) in versions.zipWithNext()) {
            assertTrue(Updates.compare(older, newer) < 0)
            assertTrue(Updates.compare(newer, older) > 0)
        }
    }
}
