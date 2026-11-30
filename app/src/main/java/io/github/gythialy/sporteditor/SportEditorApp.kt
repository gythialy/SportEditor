package io.github.gythialy.sporteditor

import android.app.Application
import io.github.gythialy.sporteditor.data.SettingsRepository
import io.github.gythialy.sporteditor.debug.DebugLogLevel
import io.github.gythialy.sporteditor.debug.DebugLogStore
import io.github.gythialy.sporteditor.debug.DebugLogType
import io.github.gythialy.sporteditor.hook.BindingIdentity
import io.github.gythialy.sporteditor.hook.FrameworkBindingGuard
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Owns the connection to the LSPosed framework service and exposes it to the UI.
 */
class SportEditorApp :
    Application(),
    XposedServiceHelper.OnServiceListener {

    /**
     * Created lazily so a Direct Boot process never touches credential-protected storage
     * before the user unlocks the device.
     */
    val debugLogStore: DebugLogStore by lazy { DebugLogStore(this) }

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(this, debugLogStore)
    }

    override fun onCreate() {
        super.onCreate()
        debugLogStore.log(
            DebugLogType.FRAMEWORK,
            "app",
            "onCreate: version=" + BuildConfig.VERSION_NAME + " debug=" + BuildConfig.DEBUG
        )
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        if (service === bindingGuard.current.value) return
        debugLogStore.log(DebugLogType.FRAMEWORK, "service", "framework service bound")
        bindingScope.launch {
            bindingGuard.bind(
                identity = object : BindingIdentity {
                    override val token: Any = service
                },
                value = service
            ) { probeService(service) }
        }
    }

    override fun onServiceDied(service: XposedService) {
        if (bindingGuard.died(service)) {
            debugLogStore.log(
                DebugLogType.FRAMEWORK,
                DebugLogLevel.WARN,
                "service",
                "framework service died"
            )
        }
    }

    /** Binder probes must not publish a service that is dead or out of scope. */
    private fun probeService(service: XposedService): XposedService? {
        val alive = runCatching { service.apiVersion }.isSuccess
        val scoped = runCatching { service.scope.any() }.getOrDefault(false)
        if (!alive || !scoped) {
            debugLogStore.log(
                DebugLogType.FRAMEWORK,
                DebugLogLevel.WARN,
                "service",
                "bind rejected: binder dead or scope empty"
            )
            return null
        }
        return service
    }

    companion object {
        private val bindingGuard = FrameworkBindingGuard<XposedService> { service ->
            notifyListeners(service)
        }
        private val bindingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Re-checks that the bound framework service still answers.
         *
         * Disabling the module in LSPosed or killing the framework does not always deliver
         * `onServiceDied` to a process that is already running, so the cached binder can outlive the
         * connection: the UI keeps claiming "connected" while nothing reaches the hooked apps.
         * Calling a trivial method on the service is the cheapest liveness probe — it throws
         * [XposedService.ServiceException] (a dead binder) instead of returning a value.
         */
        fun revalidateService(): Boolean {
            val holder = bindingGuard.current.value ?: return false
            // Two ways the answer can be "no": the binder is gone, or the framework is still
            // answering but this module is in no app's scope — remote preferences, and therefore
            // every setting, would reach nothing either way.
            val alive = runCatching { holder.apiVersion }.isSuccess
            val scoped = runCatching { holder.scope.any() }.getOrDefault(false)
            if (!alive || !scoped) {
                bindingGuard.disconnect(holder, keepValue = alive)
            }
            return alive && scoped
        }

        private val listeners = CopyOnWriteArraySet<(XposedService?) -> Unit>()

        val service: XposedService?
            get() = bindingGuard.current.value

        fun addServiceListener(listener: (XposedService?) -> Unit) {
            listeners += listener
            listener(bindingGuard.current.value)
        }

        fun removeServiceListener(listener: (XposedService?) -> Unit) {
            listeners -= listener
        }

        private fun notifyListeners(service: XposedService?) {
            listeners.forEach { it(service) }
        }
    }
}
