package io.github.gythialy.sporteditor.hook

/**
 * Identity whose token is read again during validation, so a re-entrant token getter can
 * inject a death between generation validation and snapshot publication.
 */
internal interface BindingIdentity {
    val token: Any
}

/**
 * Serializes binding generations with binder identity. Validation and snapshot publication
 * share one monitor, so a stale Binder result can never publish a dead service as connected.
 */
internal class FrameworkBindingGuard<T : Any>(private val publish: (T?) -> Unit) {

    data class Snapshot<T : Any>(val bound: Boolean, val connected: Boolean, val value: T?, val generation: Long, val error: String? = null)

    private val monitor = Any()
    private var generation = 0L
    private var identity: Any? = null
    private var snapshot = Snapshot<T>(bound = false, connected = false, value = null, generation = 0L)

    val current: Snapshot<T>
        get() = synchronized(monitor) { snapshot }

    /** Starts a binding. [load] runs on the caller thread; null means the probe failed. */
    fun bind(identity: BindingIdentity, value: T, load: () -> T?) {
        val token = synchronized(monitor) {
            generation++
            this.identity = identity.token
            snapshot = Snapshot(bound = true, connected = false, value = value, generation = generation)
            generation
        }
        val loaded = runCatching(load)
        synchronized(monitor) {
            // Read identity before generation: a token getter may re-enter died().
            val currentIdentity = identity.token
            if (generation != token || currentIdentity !== this.identity) return
            val bound = loaded.getOrNull()
            snapshot = Snapshot(
                bound = bound != null,
                connected = bound != null,
                value = bound,
                generation = generation,
                error = loaded.exceptionOrNull()?.message
            )
            publish(bound)
        }
    }

    /** Returns false when the death belongs to an older binding. */
    fun died(value: T): Boolean = synchronized(monitor) {
        if (identity !== value) {
            false
        } else {
            generation++
            identity = null
            snapshot = Snapshot(bound = false, connected = false, value = null, generation = generation)
            publish(null)
            true
        }
    }

    /** Disconnects an alive binder without clearing it, e.g. when the framework scope is empty. */
    fun disconnect(value: T, keepValue: Boolean): Boolean = synchronized(monitor) {
        if (identity !== value) {
            false
        } else {
            generation++
            if (!keepValue) identity = null
            snapshot = Snapshot(
                bound = keepValue,
                connected = false,
                value = if (keepValue) value else null,
                generation = generation
            )
            publish(null)
            true
        }
    }
}
