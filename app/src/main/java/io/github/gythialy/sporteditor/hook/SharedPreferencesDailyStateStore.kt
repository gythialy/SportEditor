package io.github.gythialy.sporteditor.hook

import android.content.Context
import android.content.SharedPreferences

/**
 * Stores the per-day accumulation state in the target app's private preferences.
 *
 * A separate preference file is used so the module never touches the host app's own keys.
 * [contextProvider] is evaluated lazily because the framework context is captured after the
 * hook installer has been created.
 */
internal class SharedPreferencesDailyStateStore(private val contextProvider: () -> Context?, private val key: String) : DailyStateStore {
    override fun load(): DailyState? {
        val preferences = runCatching { preferences() }.getOrNull() ?: return null
        return runCatching {
            if (!preferences.contains(key + EPOCH_DAY)) return@runCatching null
            DailyStateCodec.decode(key, preferences.all)
        }.getOrNull()
    }

    override fun save(state: DailyState) {
        val preferences = runCatching { preferences() }.getOrNull() ?: return
        runCatching {
            val editor = preferences.edit()
            DailyStateCodec.encode(key, state).forEach { (name, value) ->
                when (value) {
                    is Long -> editor.putLong(name, value)
                    is Float -> editor.putFloat(name, value)
                    is Int -> editor.putInt(name, value)
                }
            }
            editor.apply()
        }
    }

    private fun preferences(): SharedPreferences? = contextProvider()?.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private companion object {
        const val PREFERENCES_NAME = "sporteditor_daily_state"
        const val EPOCH_DAY = ".epoch_day"
    }
}

/** Strict codec for the ten stable target-private preference fields. */
internal object DailyStateCodec {
    fun encode(prefix: String, state: DailyState): Map<String, Any> = linkedMapOf(
        key(prefix, "epoch_day") to state.epochDay,
        key(prefix, "baseline_raw") to state.baselineRaw,
        key(prefix, "last_raw") to state.lastRaw,
        key(prefix, "raw_delta_offset") to state.rawDeltaOffset,
        key(prefix, "day_start_reported") to state.dayStartReported,
        key(prefix, "daily_limit") to state.dailyLimit,
        key(prefix, "last_reported") to state.lastReported,
        key(prefix, "auto_count") to state.autoCount,
        key(prefix, "version") to state.version,
        key(prefix, "last_elapsed") to state.lastElapsed
    )

    /** Missing, wrong-typed or semantically invalid fields fail closed to null. */
    fun decode(prefix: String, values: Map<String, *>): DailyState? = runCatching {
        DailyState(
            epochDay = required<Long>(values, key(prefix, "epoch_day")),
            baselineRaw = required<Float>(values, key(prefix, "baseline_raw")),
            lastRaw = required<Float>(values, key(prefix, "last_raw")),
            rawDeltaOffset = required<Float>(values, key(prefix, "raw_delta_offset")),
            dayStartReported = required<Float>(values, key(prefix, "day_start_reported")),
            dailyLimit = required<Int>(values, key(prefix, "daily_limit")),
            lastReported = required<Float>(values, key(prefix, "last_reported")),
            autoCount = required<Int>(values, key(prefix, "auto_count")),
            version = required<Int>(values, key(prefix, "version")),
            lastElapsed = required<Long>(values, key(prefix, "last_elapsed"))
        )
    }.getOrNull()?.takeIf(DailyState::isValid)

    private inline fun <reified T> required(values: Map<String, *>, key: String): T {
        val value = values[key] ?: error("Missing $key")
        require(value is T) { "Wrong type for $key" }
        return value
    }

    private fun key(prefix: String, field: String): String = "$prefix.$field"
}
