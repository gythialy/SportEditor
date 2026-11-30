package io.github.gythialy.sporteditor.hook

import io.github.gythialy.sporteditor.data.AppTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageHookPlannerTest {

    @Test
    fun targetPackagesOnSupportedApisAreInstallable() {
        AppTarget.entries.forEach { target ->
            listOf(101, 102).forEach { api ->
                val plan = PackageHookPlanner.plan(api, target.packageName, remoteAvailable = true)

                assertTrue(plan is PackageHookPlan.Install)
                assertEquals(target, (plan as PackageHookPlan.Install).target)
            }
        }
    }

    @Test
    fun unrelatedPackageIsIgnored() {
        assertEquals(PackageHookPlan.Ignore, PackageHookPlanner.plan(102, "com.example.other", true))
    }

    @Test
    fun unsupportedApiFailsClosed() {
        assertEquals(
            PackageHookPlan.Unsupported(100),
            PackageHookPlanner.plan(100, AppTarget.QQ.packageName, true)
        )
    }

    @Test
    fun missingRemoteStoreFailsClosed() {
        assertEquals(
            PackageHookPlan.RemoteUnavailable,
            PackageHookPlanner.plan(102, AppTarget.WEIBO.packageName, false)
        )
    }
}
