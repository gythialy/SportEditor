package io.github.gythialy.sporteditor.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageInstallStateTest {

    private val state = PackageInstallState()

    @Test
    fun concurrentStartForSamePackageIsRejected() {
        assertTrue(state.tryBegin(PACKAGE))
        assertFalse(state.tryBegin(PACKAGE))
        assertTrue(state.installingPackages.contains(PACKAGE))
    }

    @Test
    fun criticalFailureIsRetryable() {
        assertTrue(state.tryBegin(PACKAGE))
        state.finish(PACKAGE, installed = false)

        assertFalse(state.installedPackages.contains(PACKAGE))
        assertTrue(state.installingPackages.isEmpty())
        assertTrue(state.tryBegin(PACKAGE))
    }

    @Test
    fun completedInstallBlocksRetries() {
        assertTrue(state.tryBegin(PACKAGE))
        state.finish(PACKAGE, installed = true)

        assertTrue(state.installedPackages.contains(PACKAGE))
        assertFalse(state.tryBegin(PACKAGE))
        assertFalse(state.installingPackages.contains(PACKAGE))
    }

    private companion object {
        const val PACKAGE = "com.tencent.mm"
    }
}
