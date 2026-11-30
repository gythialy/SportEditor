package io.github.gythialy.sporteditor.hook

import io.github.gythialy.sporteditor.data.AppTarget
import io.github.gythialy.sporteditor.data.FakeSharedPreferences
import io.github.gythialy.sporteditor.data.SettingsKeys
import io.github.gythialy.sporteditor.data.TargetSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class HookSettingsLegacyTest {
    private val target = AppTarget.WECHAT

    @Test
    fun multiplyMarkerKeepsLegacyValue() {
        val prefs = preferences(mode = "multiply", marker = 88_888)

        assertEquals(88_888, HookSettings(prefs, target).current().value)
    }

    @Test
    fun replaceMarkerKeepsLegacyValue() {
        val prefs = preferences(mode = "replace", marker = 88_888)

        assertEquals(88_888, HookSettings(prefs, target).current().value)
    }

    @Test
    fun markerAbsentUsesMultiplierCap() {
        val prefs = preferences(mode = "multiply", marker = null)

        assertEquals(TargetSettings.MAX_MULTIPLIER, HookSettings(prefs, target).current().value)
    }

    private fun preferences(mode: String, marker: Int?): FakeSharedPreferences {
        val prefs = FakeSharedPreferences()
        prefs.edit().apply {
            putBoolean(SettingsKeys.enabled(target), true)
            putString(SettingsKeys.mode(target), mode)
            putInt(SettingsKeys.value(target), 88_888)
            putInt(SettingsKeys.maxSteps(target), 80_000)
            if (marker != null) putInt(SettingsKeys.legacyFixedValue(target), marker)
        }.commit()
        return prefs
    }
}
