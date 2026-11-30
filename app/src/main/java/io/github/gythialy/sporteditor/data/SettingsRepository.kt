package io.github.gythialy.sporteditor.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.gythialy.sporteditor.SportEditorApp
import io.github.gythialy.sporteditor.debug.DebugLogLevel
import io.github.gythialy.sporteditor.debug.DebugLogStore
import io.github.gythialy.sporteditor.debug.DebugLogType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Immutable snapshot rendered by the settings screen.
 */
data class SettingsState(
    /** True only when remote preferences are in use, i.e. changes reach the hooked apps. */
    val connected: Boolean = false,
    val frameworkName: String? = null,
    val frameworkVersion: String? = null,
    val apiVersion: Int? = null,
    val targets: Map<AppTarget, TargetSettings> = emptyMap(),
    /** Minimum severity captured by hooked processes; lower levels are dropped on the hook. */
    val captureLevel: DebugLogLevel = DebugLogLevel.INFO
) {
    fun settingsFor(target: AppTarget): TargetSettings = targets[target] ?: target.defaultSettings
}

/** Narrow logging seam so persistence behaviour can be unit tested without an Android context. */
internal interface SettingsLogger {
    val captureLevel: StateFlow<DebugLogLevel>
    val token: String
    fun log(type: DebugLogType, source: String, message: String)
    fun log(type: DebugLogType, level: DebugLogLevel, source: String, message: String)
    fun setCaptureLevel(level: DebugLogLevel)
}

private fun DebugLogStore.asSettingsLogger(): SettingsLogger = object : SettingsLogger {
    override val captureLevel: StateFlow<DebugLogLevel> get() = this@asSettingsLogger.captureLevel
    override val token: String get() = this@asSettingsLogger.token
    override fun log(type: DebugLogType, source: String, message: String) = this@asSettingsLogger.log(type, source, message)
    override fun log(type: DebugLogType, level: DebugLogLevel, source: String, message: String) =
        this@asSettingsLogger.log(type, level, source, message)
    override fun setCaptureLevel(level: DebugLogLevel) = this@asSettingsLogger.setCaptureLevel(level)
}

/**
 * Single source of truth for per-app settings.
 *
 * Settings are stored in LSPosed remote preferences so that the hooked app can read them.
 * While the framework service is unavailable, a local preference file keeps the UI usable and
 * records which targets were edited; those targets are pushed to remote preferences on reconnect.
 * Only dirty targets are pushed, so untouched remote values are never overwritten.
 */
class SettingsRepository internal constructor(
    private val localPreferences: SharedPreferences,
    private val logger: SettingsLogger,
    private val scope: CoroutineScope,
    private val registerServiceListener: Boolean = true
) {
    constructor(context: Context, debugLog: DebugLogStore) : this(
        localPreferences = context.applicationContext.getSharedPreferences(LOCAL_PREFERENCES, Context.MODE_PRIVATE),
        logger = debugLog.asSettingsLogger(),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        registerServiceListener = true
    )

    private val _state = MutableStateFlow(SettingsState(captureLevel = logger.captureLevel.value))
    val state: StateFlow<SettingsState> = _state.asStateFlow()
    internal val bindingGeneration = java.util.concurrent.atomic.AtomicInteger()

    @Volatile
    private var preferences: SharedPreferences = localPreferences

    /** Service identity is only compared, never called, so tests can supply a plain marker. */
    @Volatile
    private var boundService: Any? = null

    @Volatile
    private var remoteForService: SharedPreferences? = null

    @Volatile
    private var remoteActive = false

    @Volatile
    private var frameworkName: String? = null

    @Volatile
    private var frameworkVersion: String? = null

    @Volatile
    private var apiVersion: Int? = null

    /** Capture threshold exposed to the diagnostics screen. */
    private val _captureLevel = MutableStateFlow(logger.captureLevel.value)
    val captureLevel: StateFlow<DebugLogLevel> = _captureLevel.asStateFlow()

    private val changeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }

    init {
        logger.log(DebugLogType.CONFIG, "settings", "repository initialized")
        runCatching { localPreferences.registerOnSharedPreferenceChangeListener(changeListener) }
        refresh()
        if (registerServiceListener) SportEditorApp.addServiceListener(::onServiceChanged)
    }

    @Synchronized
    fun update(target: AppTarget, transform: (TargetSettings) -> TargetSettings) {
        val current = _state.value.settingsFor(target)
        // Any explicit edit consumes the migration-only exception before validation.
        val next = target.normalize(transform(current).copy(legacyFixedValue = null))
            .copy(legacyFixedValue = null)
            .normalized()
        val store = preferences
        val written = store.commitEdit {
            writeTarget(this, target, next, includeLegacy = false)
            if (store === localPreferences) markPending(this, target)
        }
        if (!written) {
            logger.log(
                DebugLogType.CONFIG,
                DebugLogLevel.ERROR,
                "settings",
                "write failed for " + target.key
            )
            return
        }
        logger.log(
            DebugLogType.CONFIG,
            "settings",
            target.key + ": enabled=" + next.enabled + " mode=" + next.mode.storageKey +
                " value=" + next.value
        )
        _state.update { it.copy(targets = it.targets + (target to next)) }
    }

    fun reset(target: AppTarget) {
        update(target) { target.defaultSettings }
    }

    /**
     * Updates the capture threshold: it is stored in the active preference store (remote when
     * bound, otherwise local with a push on the next connection) and is applied to the store
     * immediately, so both in-app logging and hooked processes follow without a restart.
     */
    fun setCaptureLevel(level: DebugLogLevel) {
        val store = preferences
        val written = store.commitEdit {
            putString(SettingsKeys.DEBUG_CAPTURE_LEVEL, level.name)
            // The offline choice and its pending marker must be durable together.
            if (store === localPreferences) putString(KEY_PENDING_CAPTURE_LEVEL, level.name)
        }
        if (!written) {
            logger.log(DebugLogType.CONFIG, DebugLogLevel.ERROR, "settings", "capture level write failed")
            return
        }
        if (store === localPreferences) {
            val remote = remoteForService
            if (remote != null && remote.commitEdit { putString(SettingsKeys.DEBUG_CAPTURE_LEVEL, level.name) }) {
                localPreferences.commitEdit { remove(KEY_PENDING_CAPTURE_LEVEL) }
            }
        }
        logger.setCaptureLevel(level)
    }

    /**
     * Reads the capture level from [store]; null when that store has no value yet. Callers
     * fall back to [SettingsLogger.captureLevel], because the store owns the persisted threshold —
     * a missing key must not reset the user's choice to INFO before the framework binds.
     */
    private fun readCaptureLevel(store: SharedPreferences): DebugLogLevel? = runCatching {
        store.getString(SettingsKeys.DEBUG_CAPTURE_LEVEL, null)
            ?.let { name -> runCatching { DebugLogLevel.valueOf(name) }.getOrNull() }
    }.getOrNull()

    /**
     * Resolves the remote preference store and framework metadata off the main thread, then
     * applies the binding. Binder calls must not run on the UI thread.
     */
    private fun onServiceChanged(service: io.github.libxposed.service.XposedService?) {
        logger.log(
            DebugLogType.FRAMEWORK,
            "service",
            if (service == null) "service changed: unbound" else "service changed: bound"
        )
        val generation = bindingGeneration.incrementAndGet()
        scope.launch {
            val remote = service?.let { runCatching { it.getRemotePreferences(SettingsKeys.GROUP) }.getOrNull() }
            val name = service?.let { runCatching { it.frameworkName }.getOrNull() }
            val version = service?.let { runCatching { it.frameworkVersion }.getOrNull() }
            val api = service?.let { runCatching { it.apiVersion }.getOrNull() }

            applyBinding(generation, service, remote, name, version, api)
        }
    }

    internal fun applyBinding(service: Any?, remote: SharedPreferences?, name: String?, version: String?, api: Int?) =
        applyBinding(null, service, remote, name, version, api)

    @Synchronized
    internal fun applyBinding(generation: Int?, service: Any?, remote: SharedPreferences?, name: String?, version: String?, api: Int?) {
        // A newer bind/died event superseded this one while its binder calls were running.
        if (generation != null && bindingGeneration.get() != generation) return
        if (service === boundService && remoteActive == (remote != null) && remote === remoteForService) return

        boundService = service
        remoteForService = remote
        runCatching { preferences.unregisterOnSharedPreferenceChangeListener(changeListener) }

        if (remote != null) {
            migrateLocalSettingsLocked(remote)
            migrateCaptureLevelLocked(remote)
            syncPendingLocalSettingsLocked(remote)
            syncPendingCaptureLevelLocked(remote)
            preferences = remote
            remoteActive = true
            if (runCatching { remote.getString(SettingsKeys.DEBUG_TOKEN, null) }.getOrNull() != logger.token) {
                if (remote.commitEdit { putString(SettingsKeys.DEBUG_TOKEN, logger.token) }) {
                    logger.log(DebugLogType.CONFIG, "settings", "debug token published to remote preferences")
                } else {
                    logger.log(
                        DebugLogType.CONFIG,
                        DebugLogLevel.ERROR,
                        "settings",
                        "failed to publish debug token"
                    )
                }
            }
            logger.log(
                DebugLogType.FRAMEWORK,
                "framework",
                "connected: " + (name ?: "?") + " " + (version ?: "?") + " API " + (api ?: "?")
            )
        } else {
            preferences = localPreferences
            remoteActive = false
            logger.log(
                DebugLogType.FRAMEWORK,
                DebugLogLevel.WARN,
                "framework",
                "disconnected; local preferences active"
            )
        }

        frameworkName = name
        frameworkVersion = version
        apiVersion = api

        runCatching { preferences.registerOnSharedPreferenceChangeListener(changeListener) }
        refresh()
    }

    /**
     * First connection: import only local targets that the remote store does not already have.
     */
    private fun migrateLocalSettingsLocked(remote: SharedPreferences) {
        if (runCatching { remote.contains(KEY_MIGRATED) }.getOrDefault(false)) return

        val localTargets = AppTarget.entries.filter { target ->
            hasTargetData(localPreferences, target) && !hasTargetData(remote, target)
        }
        val written = remote.commitEdit {
            localTargets.forEach { copyLocalTarget(it) }
            putBoolean(KEY_MIGRATED, true)
        }
        if (written) {
            logger.log(
                DebugLogType.CONFIG,
                "settings",
                "migrated " + localTargets.size + " target(s) from local preferences"
            )
        } else {
            logger.log(DebugLogType.CONFIG, DebugLogLevel.ERROR, "settings", "local settings migration failed")
        }
    }

    /** Carries a locally chosen capture level into the fresh remote store once. */
    private fun migrateCaptureLevelLocked(remote: SharedPreferences) {
        if (runCatching { remote.contains(SettingsKeys.DEBUG_CAPTURE_LEVEL) }.getOrDefault(false)) return
        if (!runCatching { localPreferences.contains(SettingsKeys.DEBUG_CAPTURE_LEVEL) }.getOrDefault(false)) return

        val level = readCaptureLevel(localPreferences) ?: DebugLogLevel.INFO
        if (remote.commitEdit { putString(SettingsKeys.DEBUG_CAPTURE_LEVEL, level.name) }) {
            logger.setCaptureLevel(level)
        } else {
            logger.log(DebugLogType.CONFIG, DebugLogLevel.ERROR, "settings", "capture level migration failed")
        }
    }

    /** Pushes only the targets edited while the framework service was unreachable. */
    private fun syncPendingLocalSettingsLocked(remote: SharedPreferences) {
        val pendingKeys = runCatching { localPreferences.getStringSet(KEY_PENDING_TARGETS, null)?.toSet() }
            .getOrNull()
            .orEmpty()
        if (pendingKeys.isEmpty()) return

        val pendingTargets = pendingKeys.mapNotNull(AppTarget::fromKey)
        if (pendingTargets.isEmpty()) {
            localPreferences.commitEdit { remove(KEY_PENDING_TARGETS) }
            return
        }
        val synced = remote.commitEdit { pendingTargets.forEach { copyLocalTarget(it) } }
        if (!synced) {
            // Keep the marker so the next connection can retry the same targets.
            logger.log(DebugLogType.CONFIG, DebugLogLevel.ERROR, "settings", "failed to sync pending target(s)")
            return
        }
        localPreferences.commitEdit { remove(KEY_PENDING_TARGETS) }
        logger.log(
            DebugLogType.CONFIG,
            "settings",
            "synced " + pendingTargets.size + " pending target(s) to remote preferences"
        )
    }

    /** Pushes a capture level chosen while the framework was unreachable. */
    private fun syncPendingCaptureLevelLocked(remote: SharedPreferences) {
        val pending = runCatching { localPreferences.getString(KEY_PENDING_CAPTURE_LEVEL, null) }.getOrNull() ?: return
        val level = runCatching { DebugLogLevel.valueOf(pending) }.getOrNull() ?: return
        if (!remote.commitEdit { putString(SettingsKeys.DEBUG_CAPTURE_LEVEL, level.name) }) {
            logger.log(DebugLogType.CONFIG, DebugLogLevel.ERROR, "settings", "pending capture level sync failed")
            return
        }
        localPreferences.commitEdit { remove(KEY_PENDING_CAPTURE_LEVEL) }
        logger.setCaptureLevel(level)
    }

    private fun writeTarget(editor: SharedPreferences.Editor, target: AppTarget, settings: TargetSettings, includeLegacy: Boolean) {
        val normalized = target.normalize(settings)
        editor.putBoolean(SettingsKeys.enabled(target), normalized.enabled)
        editor.putString(SettingsKeys.mode(target), normalized.mode.storageKey)
        editor.putInt(SettingsKeys.value(target), normalized.value)
        editor.putInt(SettingsKeys.maxSteps(target), normalized.maxSteps)
        val legacy = if (includeLegacy) normalized.legacyFixedValue else null
        val legacyKey = SettingsKeys.legacyFixedValue(target)
        if (legacy == null) editor.remove(legacyKey) else editor.putInt(legacyKey, legacy)
    }

    /** Migration copies the raw local values so a legacy number is not clamped during the copy. */
    private fun SharedPreferences.Editor.copyLocalTarget(target: AppTarget) {
        val defaults = target.defaultSettings
        putBoolean(
            SettingsKeys.enabled(target),
            localPreferences.getBoolean(SettingsKeys.enabled(target), defaults.enabled)
        )
        putString(
            SettingsKeys.mode(target),
            localPreferences.getString(SettingsKeys.mode(target), defaults.mode.storageKey)
        )
        putInt(
            SettingsKeys.value(target),
            localPreferences.getInt(SettingsKeys.value(target), defaults.value)
        )
        putInt(
            SettingsKeys.maxSteps(target),
            localPreferences.getInt(SettingsKeys.maxSteps(target), defaults.maxSteps)
        )
        val legacyKey = SettingsKeys.legacyFixedValue(target)
        val legacy = runCatching { localPreferences.getInt(legacyKey, Int.MIN_VALUE) }.getOrNull()
        if (legacy == null) remove(legacyKey) else putInt(legacyKey, legacy)
    }

    private fun hasTargetData(store: SharedPreferences, target: AppTarget): Boolean = listOf(
        SettingsKeys.enabled(target),
        SettingsKeys.mode(target),
        SettingsKeys.value(target),
        SettingsKeys.maxSteps(target),
        SettingsKeys.legacyFixedValue(target)
    ).any { key -> runCatching { store.contains(key) }.getOrDefault(false) }

    private fun markPending(editor: SharedPreferences.Editor, target: AppTarget) {
        val pending = runCatching { localPreferences.getStringSet(KEY_PENDING_TARGETS, null)?.toMutableSet() }
            .getOrNull()
            ?: mutableSetOf()
        pending.add(target.key)
        editor.putStringSet(KEY_PENDING_TARGETS, pending)
    }

    private fun refresh() {
        val store = preferences
        val captureLevel = readCaptureLevel(store) ?: logger.captureLevel.value
        if (captureLevel != logger.captureLevel.value) {
            logger.setCaptureLevel(captureLevel)
        }
        _captureLevel.value = captureLevel
        _state.update { previous ->
            previous.copy(
                connected = remoteActive,
                frameworkName = frameworkName,
                frameworkVersion = frameworkVersion,
                apiVersion = apiVersion,
                targets = AppTarget.entries.associateWith { read(it, store) },
                captureLevel = captureLevel
            )
        }
    }

    private fun read(target: AppTarget, store: SharedPreferences): TargetSettings {
        val defaults = target.defaultSettings
        val legacyKey = SettingsKeys.legacyFixedValue(target)
        val legacy = runCatching {
            if (store.contains(legacyKey)) store.getInt(legacyKey, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
        }.getOrNull()
        return target.normalize(
            TargetSettings(
                enabled = runCatching {
                    store.getBoolean(SettingsKeys.enabled(target), defaults.enabled)
                }.getOrDefault(defaults.enabled),
                mode = runCatching {
                    StepMode.fromStorageKey(
                        store.getString(SettingsKeys.mode(target), null),
                        defaults.mode
                    )
                }.getOrDefault(defaults.mode),
                value = runCatching {
                    store.getInt(SettingsKeys.value(target), defaults.value)
                }.getOrDefault(defaults.value),
                maxSteps = runCatching {
                    store.getInt(SettingsKeys.maxSteps(target), defaults.maxSteps)
                }.getOrDefault(defaults.maxSteps),
                legacyFixedValue = legacy
            )
        )
    }

    /** A failed write must leave both the store and the exposed snapshot untouched. */
    @SuppressLint("ApplySharedPref")
    private fun SharedPreferences.commitEdit(block: SharedPreferences.Editor.() -> Unit): Boolean = runCatching {
        edit().apply(block).commit()
    }.getOrDefault(false)

    private companion object {
        const val LOCAL_PREFERENCES = "local_settings"
        const val KEY_MIGRATED = "migrated_from_local"
        const val KEY_PENDING_TARGETS = "pending_targets"
        const val KEY_PENDING_CAPTURE_LEVEL = "pending_capture_level"
    }
}
