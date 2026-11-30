package io.github.gythialy.sporteditor.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HookInstallationReportTest {

    @Test
    fun allPhasesSucceedIsComplete() {
        val report = installer().install(
            { phase(HookPhaseKind.CONTEXT, detail = "context") },
            { phase(HookPhaseKind.SENSOR_MAPPING, detail = "mapping") },
            { phase(HookPhaseKind.EVENT_QUEUE, detail = "queue", installed = 1) }
        )

        assertEquals(HookInstallationState.COMPLETE, report.state)
        assertTrue(report.queueInstalled)
        assertEquals(3, report.phases.size)
    }

    @Test
    fun failedEventQueueIsCriticalEvenWhenOtherPhasesSucceed() {
        val report = installer().install(
            { phase(HookPhaseKind.CONTEXT, detail = "context") },
            { phase(HookPhaseKind.SENSOR_MAPPING, detail = "mapping") },
            { phase(HookPhaseKind.EVENT_QUEUE, succeeded = false, detail = "queue rejected") }
        )

        assertEquals(HookInstallationState.CRITICAL_FAILURE, report.state)
        assertFalse(report.queueInstalled)
    }

    @Test
    fun mappingFailureAfterQueueInstallIsPartial() {
        val report = installer().install(
            { phase(HookPhaseKind.CONTEXT, detail = "context") },
            { phase(HookPhaseKind.SENSOR_MAPPING, succeeded = false, detail = "no registerListener") },
            { phase(HookPhaseKind.EVENT_QUEUE, detail = "queue", installed = 1) }
        )

        assertEquals(HookInstallationState.PARTIAL, report.state)
        assertTrue(report.queueInstalled)
    }

    @Test
    fun phaseExceptionIsContainedAndClassifiedCritical() {
        val report = installer().install(
            { phase(HookPhaseKind.CONTEXT, detail = "context") },
            { phase(HookPhaseKind.SENSOR_MAPPING, detail = "mapping") },
            { error("reflection failed") }
        )

        assertEquals(HookInstallationState.CRITICAL_FAILURE, report.state)
        assertEquals(HookPhaseKind.EVENT_QUEUE, report.phases.last().kind)
        assertTrue(report.phases.last().detail.contains("reflection failed"))
    }

    private fun installer() = HookInstaller

    private fun phase(kind: HookPhaseKind, succeeded: Boolean = true, detail: String, installed: Int = 0) =
        HookPhaseResult(kind, succeeded, detail, installed)
}
