package io.github.gythialy.sporteditor.hook

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.gythialy.sporteditor.data.AppTarget
import io.github.gythialy.sporteditor.data.SettingsKeys
import io.github.gythialy.sporteditor.debug.DebugLogLevel
import io.github.gythialy.sporteditor.debug.DebugLogSender
import io.github.gythialy.sporteditor.debug.DebugLogType
import io.github.gythialy.sporteditor.debug.LogCapturePolicy
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * libxposed (modern Xposed API) entry point.
 *
 * Registered by name in `META-INF/xposed/java_init.list`; the framework instantiates it once
 * per hooked process.
 */
class SportEditorModule : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(
            Log.INFO,
            TAG,
            "loaded in ${param.processName}: framework=$frameworkName $frameworkVersion " +
                "(versionCode=$frameworkVersionCode, libApi=$apiVersion)"
        )
    }

    override fun onPackageReady(param: PackageReadyParam) {
        val target = AppTarget.fromPackageName(param.packageName) ?: return
        if (!installState.tryBegin(param.packageName)) return

        var installed = false
        try {
            val remoteCapable = frameworkProperties and XposedInterface.PROP_CAP_REMOTE != 0L
            val prefs = if (remoteCapable) openRemotePreferences() else null
            when (val plan = PackageHookPlanner.plan(apiVersion, param.packageName, prefs != null)) {
                PackageHookPlan.Ignore -> Unit

                is PackageHookPlan.Unsupported -> {
                    val message = target.packageName + ": unsupported Xposed API " + plan.apiVersion +
                        "; hooks skipped"
                    log(Log.ERROR, TAG, message)
                    sendDebug(DebugLogType.HOOK, DebugLogLevel.ERROR, message)
                }

                PackageHookPlan.RemoteUnavailable -> {
                    // Without remote preferences the module cannot know the user's configuration.
                    // Do not silently rewrite steps using defaults the user never chose.
                    val message = target.packageName + ": remote preferences unavailable, hooks skipped"
                    log(Log.WARN, TAG, message)
                    sendDebug(DebugLogType.HOOK, DebugLogLevel.WARN, message)
                }

                is PackageHookPlan.Install -> {
                    val report = install(plan.target, requireNotNull(prefs), param.classLoader)
                    // A critical failure leaves the package retryable on the next callback.
                    installed = report.state != HookInstallationState.CRITICAL_FAILURE
                }
            }
        } catch (error: Throwable) {
            log(Log.ERROR, TAG, "failed to install hooks for " + param.packageName, error)
            sendDebug(DebugLogType.HOOK, DebugLogLevel.ERROR, "hook install failed: " + error.message)
        } finally {
            installState.finish(param.packageName, installed)
        }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        // Re-installing hooks after hot reload would require replaying package callbacks, which
        // the framework does not do. Reject the reload and ask for a process restart instead.
        log(Log.WARN, TAG, "hot reload rejected; restart the target app to load the new module")
        sendDebug(
            DebugLogType.HOOK,
            DebugLogLevel.WARN,
            "hot reload rejected; restart the target app"
        )
        return false
    }

    private fun install(target: AppTarget, prefs: SharedPreferences, classLoader: ClassLoader): HookInstallationReport {
        debugPreferences = prefs
        debugTarget = target.packageName
        captureLevel = readCaptureLevel(prefs)
        registerCaptureListener(prefs)
        sendDebug(DebugLogType.HOOK, "package ready")

        val settings = HookSettings(prefs, target) { updated ->
            log(Log.INFO, TAG, target.packageName + ": config updated -> " + updated)
            sendDebug(DebugLogType.HOOK, "config updated -> " + updated)
        }
        log(Log.INFO, TAG, target.packageName + ": config at install -> " + settings.current())
        sendDebug(DebugLogType.HOOK, "config at install -> " + settings.current())

        val report = SensorHookInstaller(
            module = this,
            target = target,
            settings = settings,
            onContext = ::attachDebugContext,
            onSensorRegistered = { type, handle ->
                val message = "sensor registered type=" + sensorTypeName(type) + " handle=" + handle
                log(Log.INFO, TAG, message)
                sendDebug(DebugLogType.HOOK, message)
            },
            onStepSample = { sample ->
                // Structured key=value line so the diagnostics screen can parse it back and
                // show the whole calculation without logcat.
                val message = StepTraceLog.sample(sensorTypeName(sample.sensorType), sample.sensorType, sample.trace)
                log(Log.INFO, TAG, message)
                sendDebug(DebugLogType.HOOK, message)
            },
            onStepSummary = { summary ->
                val message = StepTraceLog.summary(sensorTypeName(summary.sensorType), summary.events, summary.trace)
                log(Log.INFO, TAG, message)
                sendDebug(DebugLogType.HOOK, message)
            },
            onStepRollover = { rollover ->
                val message = StepTraceLog.rollover(sensorTypeName(rollover.sensorType), rollover.sensorType, rollover.trace)
                log(Log.INFO, TAG, message)
                sendDebug(DebugLogType.HOOK, message)
            }
        ).install(classLoader)

        // One phase report per install, never one per step event.
        val level = when (report.state) {
            HookInstallationState.COMPLETE -> DebugLogLevel.INFO
            HookInstallationState.PARTIAL -> DebugLogLevel.WARN
            HookInstallationState.CRITICAL_FAILURE -> DebugLogLevel.ERROR
        }
        val phases = report.phases.joinToString("; ") { it.kind.name + "=" + it.detail }
        sendDebug(
            DebugLogType.HOOK,
            level,
            "hook installation " + report.state.name.lowercase() + ": " + phases
        )
        if (report.state != HookInstallationState.CRITICAL_FAILURE) {
            sendDebug(DebugLogType.HOOK, "hooks installed")
        }
        return report
    }

    /**
     * Called from SensorHookInstaller once SystemSensorManager exposes the app Context. The
     * sender is created lazily and any diagnostics buffered before that are flushed in order.
     */
    @Synchronized
    private fun attachDebugContext(context: Context) {
        if (debugSender != null) return
        val prefs = debugPreferences ?: return
        val sender = DebugLogSender(context, prefs)
        debugSender = sender
        val source = debugTarget ?: "hook"
        while (true) {
            val pending = synchronized(pendingDebug) { pendingDebug.pollFirst() } ?: break
            sender.send(pending.type, pending.level, source, pending.message)
        }
    }

    private fun sendDebug(type: DebugLogType, message: String) = sendDebug(type, DebugLogLevel.INFO, message)

    private fun sendDebug(type: DebugLogType, level: DebugLogLevel, message: String) {
        // Entries below the capture threshold are dropped before they are queued or broadcast.
        if (!LogCapturePolicy.accepts(level, captureLevel)) return
        val sender = debugSender
        if (sender != null) {
            sender.send(type, level, debugTarget ?: "hook", message)
            return
        }
        synchronized(pendingDebug) {
            if (pendingDebug.size >= MAX_PENDING_LOGS) pendingDebug.pollFirst()
            pendingDebug.addLast(PendingDebug(type, level, message))
        }
    }

    private fun readCaptureLevel(prefs: SharedPreferences): DebugLogLevel = runCatching {
        prefs.getString(SettingsKeys.DEBUG_CAPTURE_LEVEL, null)
            ?.let { name -> runCatching { DebugLogLevel.valueOf(name) }.getOrNull() }
    }.getOrNull() ?: DebugLogLevel.INFO

    /** Follows threshold changes while the target process keeps running. */
    @Synchronized
    private fun registerCaptureListener(prefs: SharedPreferences) {
        if (capturePrefs === prefs && captureListeners.isNotEmpty()) return
        captureListeners.forEach { listener ->
            runCatching { capturePrefs?.unregisterOnSharedPreferenceChangeListener(listener) }
        }
        captureListeners.clear()
        capturePrefs = prefs
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == SettingsKeys.DEBUG_CAPTURE_LEVEL || key == null) {
                captureLevel = readCaptureLevel(prefs)
                log(Log.INFO, TAG, "capture level -> " + captureLevel)
            }
        }
        runCatching {
            prefs.registerOnSharedPreferenceChangeListener(listener)
            captureListeners.add(listener)
        }
    }

    private fun openRemotePreferences(): SharedPreferences? {
        if (frameworkProperties and XposedInterface.PROP_CAP_REMOTE == 0L) return null
        return runCatching { getRemotePreferences(SettingsKeys.GROUP) }.getOrElse {
            log(Log.WARN, TAG, "getRemotePreferences failed", it)
            null
        }
    }

    private data class PendingDebug(val type: DebugLogType, val level: DebugLogLevel, val message: String)

    @Volatile
    private var debugSender: DebugLogSender? = null

    @Volatile
    private var debugPreferences: SharedPreferences? = null

    @Volatile
    private var captureLevel: DebugLogLevel = DebugLogLevel.INFO

    @Volatile
    private var debugTarget: String? = null

    private val pendingDebug = ArrayDeque<PendingDebug>()

    /** 强引用，防止 SharedPreferences 弱引用列表把监听器回收。 */
    private val captureListeners = mutableListOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    @Volatile
    private var capturePrefs: SharedPreferences? = null

    private companion object {
        const val TAG = "SportEditor"
        const val MAX_PENDING_LOGS = 50
        val installState = PackageInstallState()
    }
}

/** Tracks in-flight and completed installs so a critical failure can be retried. */
internal class PackageInstallState {
    val installedPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val installingPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val lock = Any()

    fun tryBegin(packageName: String): Boolean = synchronized(lock) {
        !installedPackages.contains(packageName) && installingPackages.add(packageName)
    }

    fun finish(packageName: String, installed: Boolean) = synchronized(lock) {
        if (installed) installedPackages.add(packageName)
        installingPackages.remove(packageName)
    }
}

internal sealed interface PackageHookPlan {
    data object Ignore : PackageHookPlan
    data class Unsupported(val apiVersion: Int) : PackageHookPlan
    data object RemoteUnavailable : PackageHookPlan
    data class Install(val target: AppTarget) : PackageHookPlan
}

/** Fails closed on unsupported APIs and remote stores that the hooked app cannot read. */
internal object PackageHookPlanner {
    private val supportedApiVersions = setOf(101, 102)

    fun plan(apiVersion: Int, packageName: String, remoteAvailable: Boolean): PackageHookPlan {
        val target = AppTarget.fromPackageName(packageName) ?: return PackageHookPlan.Ignore
        if (apiVersion !in supportedApiVersions) return PackageHookPlan.Unsupported(apiVersion)
        if (!remoteAvailable) return PackageHookPlan.RemoteUnavailable
        return PackageHookPlan.Install(target)
    }
}
