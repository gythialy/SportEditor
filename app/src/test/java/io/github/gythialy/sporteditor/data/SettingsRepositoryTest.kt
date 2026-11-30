package io.github.gythialy.sporteditor.data

import io.github.gythialy.sporteditor.debug.DebugLogLevel
import io.github.gythialy.sporteditor.debug.DebugLogType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRepositoryTest {
    private val local = FakeSharedPreferences()
    private val remote = FakeSharedPreferences()
    private val logger = FakeLogger()
    private val repository = SettingsRepository(local, logger, CoroutineScope(Dispatchers.Unconfined), false)

    @Test
    fun onlineEditWritesOnlyRemotePreferences() {
        connect()

        repository.update(AppTarget.WECHAT) { TargetSettings(true, StepMode.ADD, 123, 456) }

        assertEquals(true, remote.getBoolean(SettingsKeys.enabled(AppTarget.WECHAT), false))
        assertEquals("add", remote.getString(SettingsKeys.mode(AppTarget.WECHAT), null))
        assertEquals(123, remote.getInt(SettingsKeys.value(AppTarget.WECHAT), 0))
        assertEquals(456, remote.getInt(SettingsKeys.maxSteps(AppTarget.WECHAT), 0))
        assertFalse(local.contains(SettingsKeys.enabled(AppTarget.WECHAT)))
        assertFalse(local.contains(PENDING_TARGETS))
        assertTrue(repository.state.value.connected)
    }

    @Test
    fun offlineWriteFailureKeepsPreviousSettingsAndDoesNotMarkPending() {
        val previous = repository.state.value.settingsFor(AppTarget.QQ)
        local.failNextEdit = true

        repository.update(AppTarget.QQ) { TargetSettings(true, StepMode.AUTO, 25, 9_000) }

        assertEquals(previous, repository.state.value.settingsFor(AppTarget.QQ))
        assertFalse(local.contains(SettingsKeys.enabled(AppTarget.QQ)))
        assertFalse(local.contains(PENDING_TARGETS))
        assertFalse(remote.contains(SettingsKeys.enabled(AppTarget.QQ)))
        assertTrue(logger.messages.any { it.endsWith("write failed for qq") })
    }

    @Test
    fun onlineWriteFailureDoesNotFallBackToLocalPreferences() {
        connect()
        val previous = repository.state.value.settingsFor(AppTarget.WECHAT)
        remote.failNextEdit = true

        repository.update(AppTarget.WECHAT) { TargetSettings(true, StepMode.ADD, 123, 456) }

        assertEquals(previous, repository.state.value.settingsFor(AppTarget.WECHAT))
        assertFalse(remote.contains(SettingsKeys.enabled(AppTarget.WECHAT)))
        assertFalse(local.contains(SettingsKeys.enabled(AppTarget.WECHAT)))
        assertFalse(local.contains(PENDING_TARGETS))
        assertTrue(logger.messages.any { it.endsWith("write failed for wechat") })
    }

    @Test
    fun offlineEditWritesValueAndPendingMarkerInOneCommit() {
        repository.update(AppTarget.QQ) { TargetSettings(true, StepMode.AUTO, 25, 9_000) }

        assertEquals(25, local.getInt(SettingsKeys.value(AppTarget.QQ), 0))
        assertEquals(setOf("qq"), local.getStringSet(PENDING_TARGETS, null))
        assertFalse(remote.contains(SettingsKeys.enabled(AppTarget.QQ)))
    }

    @Test
    fun reconnectSyncsDirtyTargetsWithoutOverwritingUntouchedRemoteValues() {
        seedWeChatAndAlipayLocally()
        local.edit().apply { putStringSet(PENDING_TARGETS, setOf("wechat")) }.commit()
        remote.edit().apply {
            putBoolean(MIGRATED, true)
            putBoolean(SettingsKeys.enabled(AppTarget.ALIPAY), true)
            putString(SettingsKeys.mode(AppTarget.ALIPAY), "auto")
            putInt(SettingsKeys.value(AppTarget.ALIPAY), 777)
            putInt(SettingsKeys.maxSteps(AppTarget.ALIPAY), 888)
        }.commit()

        connect()

        assertEquals(321, remote.getInt(SettingsKeys.value(AppTarget.WECHAT), 0))
        assertEquals(777, remote.getInt(SettingsKeys.value(AppTarget.ALIPAY), 0))
        assertEquals("auto", remote.getString(SettingsKeys.mode(AppTarget.ALIPAY), null))
        assertFalse(local.contains(PENDING_TARGETS))
    }

    @Test
    fun firstMigrationDoesNotOverwriteATargetAlreadyPresentRemotely() {
        seedWeChatAndAlipayLocally()
        remote.edit().apply {
            putBoolean(SettingsKeys.enabled(AppTarget.ALIPAY), true)
            putString(SettingsKeys.mode(AppTarget.ALIPAY), "auto")
            putInt(SettingsKeys.value(AppTarget.ALIPAY), 777)
            putInt(SettingsKeys.maxSteps(AppTarget.ALIPAY), 888)
        }.commit()

        connect()

        assertEquals(777, remote.getInt(SettingsKeys.value(AppTarget.ALIPAY), 0))
        assertEquals("auto", remote.getString(SettingsKeys.mode(AppTarget.ALIPAY), null))
        assertTrue(remote.getBoolean(MIGRATED, false))
        assertEquals(321, remote.getInt(SettingsKeys.value(AppTarget.WECHAT), 0))
    }

    @Test
    fun failedDirtySyncKeepsPendingMarkerForRetry() {
        local.edit().apply {
            putBoolean(SettingsKeys.enabled(AppTarget.WEIBO), true)
            putString(SettingsKeys.mode(AppTarget.WEIBO), "add")
            putInt(SettingsKeys.value(AppTarget.WEIBO), 42)
            putInt(SettingsKeys.maxSteps(AppTarget.WEIBO), 1_000)
            putStringSet(PENDING_TARGETS, setOf("weibo"))
        }.commit()
        remote.edit().apply { putBoolean(MIGRATED, true) }.commit()
        remote.failNextEdit = true

        connect()

        assertEquals(setOf("weibo"), local.getStringSet(PENDING_TARGETS, null))
        assertFalse(remote.contains(SettingsKeys.enabled(AppTarget.WEIBO)))
        assertTrue(logger.messages.any { it.contains("pending target") })
    }

    @Test
    fun legacyFixedValueSurvivesMigrationAndReloadWithoutReclamping() {
        val legacyKey = SettingsKeys.legacyFixedValue(AppTarget.WECHAT)
        local.edit().apply {
            putBoolean(SettingsKeys.enabled(AppTarget.WECHAT), true)
            putString(SettingsKeys.mode(AppTarget.WECHAT), "replace")
            putInt(SettingsKeys.value(AppTarget.WECHAT), 88_888)
            putInt(SettingsKeys.maxSteps(AppTarget.WECHAT), 20_000)
            putInt(legacyKey, 88_888)
        }.commit()

        connect()

        // A stored REPLACE mode is what the unmodified hook reads before AppTarget.normalize().
        assertEquals("replace", remote.getString(SettingsKeys.mode(AppTarget.WECHAT), null))
        assertEquals(88_888, remote.getInt(legacyKey, 0))
        val migrated = repository.state.value.settingsFor(AppTarget.WECHAT)
        assertEquals(StepMode.MULTIPLY, migrated.mode)
        assertEquals(88_888, migrated.value)
        assertEquals(88_888, migrated.legacyFixedValue)

        val reloaded = SettingsRepository(local, FakeLogger(), CoroutineScope(Dispatchers.Unconfined), false)
        reloaded.applyBinding(null, remote, "TestFramework", "1.0", 1)
        val restored = reloaded.state.value.settingsFor(AppTarget.WECHAT)
        assertEquals(88_888, restored.value)
        assertEquals(88_888, restored.legacyFixedValue)

        reloaded.update(AppTarget.WECHAT) { it.copy(enabled = true) }
        val edited = reloaded.state.value.settingsFor(AppTarget.WECHAT)
        assertEquals(10_000, edited.value)
        assertNull(edited.legacyFixedValue)
        assertFalse(remote.contains(legacyKey))
    }

    @Test
    fun failedCaptureLevelWriteDoesNotChangeTheActiveThreshold() {
        local.failNextEdit = true

        repository.setCaptureLevel(DebugLogLevel.ERROR)

        assertEquals(DebugLogLevel.INFO, logger.captureLevel.value)
        assertFalse(local.contains(SettingsKeys.DEBUG_CAPTURE_LEVEL))
    }

    private fun seedWeChatAndAlipayLocally() {
        local.edit().apply {
            putBoolean(SettingsKeys.enabled(AppTarget.WECHAT), true)
            putString(SettingsKeys.mode(AppTarget.WECHAT), "add")
            putInt(SettingsKeys.value(AppTarget.WECHAT), 321)
            putInt(SettingsKeys.maxSteps(AppTarget.WECHAT), 654)
            putBoolean(SettingsKeys.enabled(AppTarget.ALIPAY), true)
            putString(SettingsKeys.mode(AppTarget.ALIPAY), "replace")
            putInt(SettingsKeys.value(AppTarget.ALIPAY), 999)
            putInt(SettingsKeys.maxSteps(AppTarget.ALIPAY), 999)
        }.commit()
    }

    @Test
    fun staleBindingGenerationDoesNotPublish() {
        connect()
        assertTrue(repository.state.value.connected)
        val staleGeneration = repository.bindingGeneration.get()

        repository.bindingGeneration.incrementAndGet()
        repository.applyBinding(staleGeneration, null, null, null, null, null)

        assertTrue(repository.state.value.connected)
    }

    private fun connect() {
        repository.applyBinding(null, remote, "TestFramework", "1.0", 1)
    }

    private class FakeLogger : SettingsLogger {
        private val _captureLevel = MutableStateFlow(DebugLogLevel.INFO)
        override val captureLevel: StateFlow<DebugLogLevel> = _captureLevel
        override val token: String = "token"
        val messages = mutableListOf<String>()

        override fun log(type: DebugLogType, source: String, message: String) {
            messages += "$type/$source: $message"
        }

        override fun log(type: DebugLogType, level: DebugLogLevel, source: String, message: String) {
            messages += "$type/$level/$source: $message"
        }

        override fun setCaptureLevel(level: DebugLogLevel) {
            _captureLevel.value = level
        }
    }

    private companion object {
        const val MIGRATED = "migrated_from_local"
        const val PENDING_TARGETS = "pending_targets"
    }
}
