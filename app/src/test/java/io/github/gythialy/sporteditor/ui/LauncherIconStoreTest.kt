package io.github.gythialy.sporteditor.ui

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherIconStoreTest {

    @Test
    fun componentState_disablesOnlyWhenHidden() {
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            LauncherIconStore.componentState(hidden = true)
        )
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            LauncherIconStore.componentState(hidden = false)
        )
    }

    @Test
    fun isHiddenFromComponentState_treatsDefaultAsVisible() {
        assertTrue(LauncherIconStore.isHiddenFromComponentState(PackageManager.COMPONENT_ENABLED_STATE_DISABLED))
        assertFalse(LauncherIconStore.isHiddenFromComponentState(PackageManager.COMPONENT_ENABLED_STATE_ENABLED))
        assertFalse(LauncherIconStore.isHiddenFromComponentState(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT))
    }

    @Test
    fun launcherAliasClass_matchesTheManifestComponentName() {
        assertEquals("io.github.gythialy.sporteditor.ui.LauncherAlias", LAUNCHER_ALIAS_CLASS)
    }
}
