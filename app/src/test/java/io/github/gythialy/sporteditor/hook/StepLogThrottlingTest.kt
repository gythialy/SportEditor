package io.github.gythialy.sporteditor.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class StepLogThrottlingTest {

    @Test
    fun longStreamEmitsTwentySamplesThenOneSummaryPerMinute() {
        val sampler = StepLogSampler()

        val actions = (0 until 200).map { index -> sampler.record(index * 1_000L) }

        assertEquals(20, actions.count { it == StepLogSampler.Action.VERBOSE })
        assertEquals(
            listOf(20_000L, 80_000L, 140_000L),
            actions.indices.filter { actions[it] == StepLogSampler.Action.SUMMARY }.map { it * 1_000L }
        )
        assertEquals(177, actions.count { it == StepLogSampler.Action.NONE })
    }
}
