package com.rfsentinel.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class StagesTest {
    @Test fun eachStageIsTimedAndAFailureNamesTheStage() {
        val out = ArrayList<String>()
        val s = Stages("Node") { out += it }
        s.enter("connecting", 1_000); s.enter("connecting", 1_500)
        s.enter("reading its settings", 3_000); s.enter(null, 7_000)
        s.enter("connecting", 10_000); s.failed("no answer", 55_000); s.failed("again", 56_000)
        assertEquals(listOf("Node: connecting took 2000 ms", "Node: reading its settings took 4000 ms", "Node: ready after 6000 ms",
            "Node: no answer while connecting, after 45000 ms"), out)
    }
}
