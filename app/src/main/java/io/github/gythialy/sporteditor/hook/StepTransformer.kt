package io.github.gythialy.sporteditor.hook

import io.github.gythialy.sporteditor.data.DailyLimit
import io.github.gythialy.sporteditor.data.StepMode
import io.github.gythialy.sporteditor.data.TargetSettings
import java.time.LocalDate

/**
 * Applies a [TargetSettings] to a raw sensor step value.
 *
 * One instance belongs to one hooked process and sensor. The reported value stays an absolute,
 * monotonically growing counter (the target apps treat `TYPE_STEP_COUNTER` as steps since boot),
 * but every local day gets its own budget:
 *
 *  - The first event of a day records the raw baseline and carries the previous day's last
 *    reported value as today's starting point, so the absolute counter stays continuous and the
 *    target app never sees a backward jump at midnight.
 *  - Within the day only the raw delta since the baseline is transformed:
 *    MULTIPLY/ADD use `delta * value` / `delta + value`, REPLACE reports a constant value and
 *    AUTO adds `value` per callback. Only the day's increment is capped by the day's budget;
 *    the absolute counter keeps growing across days, so the target app's own daily delta stays
 *    positive instead of freezing at the limit after the first day.
 *  - The budget is [TargetSettings.maxSteps] plus [DailyLimit]'s per-day jitter (0..100).
 *    Lowering the limit mid-day takes effect immediately: the reported value stops growing
 *    without jumping backwards.
 *  - A device reboot is detected through `SystemClock.elapsedRealtime()` (it restarts at zero
 *    on boot), so the counter baseline is reset to zero and the steps taken since boot are
 *    counted even when the first event arrives after the raw value already surpassed the last
 *    reading. A raw rollback without a boot is treated as a sensor reset and rebased to the new
 *    reading. In both cases today's progress is preserved.
 *  - The absolute counter would reach [MAX_STEPS] after many months, so the next day starts
 *    from zero again (target apps treat that like a sensor reset); this keeps the app's math
 *    inside its own limits.
 *
 * `TYPE_STEP_DETECTOR` is not a cumulative counter: every event carries `1.0` and means one
 * step. Set [incremental] for it so each event is added to the day's delta instead of being
 * compared with a raw baseline.
 *
 * State is persisted through [DailyStateStore]; corrupt state is ignored, and states written by
 * earlier versions (schema versions 0 and 1) are migrated on first use so the target app does not
 * see a negative jump and the counter is not pinned at the daily limit. The class is intentionally
 * free of Android dependencies so it can be unit tested.
 */
internal class StepTransformer(
    private val clock: () -> LocalDate = { LocalDate.now() },
    private val extraSteps: (epochDay: Long) -> Int = DailyLimit::jitter,
    private val store: DailyStateStore? = null,
    private val incremental: Boolean = false,
    private val elapsedRealtime: () -> Long = { 0L }
) {
    private var needsMigration = false
    private var day: LocalDate? = null
    private var baselineRaw = 0f
    private var lastRaw = 0f
    private var rawDeltaOffset = 0f
    private var dayStartReported = 0f
    private var dailyLimit = 0
    private var lastReported = 0f
    private var autoCount = 0
    private var lastElapsed = 0L

    init {
        restore()
    }

    @Synchronized
    fun transform(raw: Float, settings: TargetSettings): Float = transformDetailed(raw, settings).value

    /**
     * [transform] plus the intermediate values that produced the reported counter, for the
     * diagnostics log. The calculation and the trace are built in one place, so the logged
     * numbers cannot drift from what the target app actually receives.
     */
    @Synchronized
    fun transformDetailed(rawInput: Float, settingsInput: TargetSettings): StepResult {
        val settings = settingsInput.normalized()
        val raw = rawInput
        if (!settings.enabled) {
            // Disabled mode must not rewrite what the app sees, only keep the baseline honest.
            if (raw.isFinite() && raw >= 0f) recordDisabledRaw(raw, settings)
            return StepResult(
                raw,
                trace(
                    reported = raw,
                    raw = raw,
                    settings = settings,
                    rawDelta = 0f,
                    increment = 0f,
                    limit = dailyLimit,
                    rollovers = emptyList(),
                    held = false
                )
            )
        }
        if (!raw.isFinite() || raw < 0f) return rejectInvalidRaw(raw, settings)

        val today = clock()
        val elapsed = elapsedRealtime().coerceAtLeast(0L)
        val limit = DailyLimit.effective(settings.maxSteps, extraSteps(today.toEpochDay()))
        if (needsMigration) return migrate(raw, settings, today, limit, elapsed)

        val newDay = day != today
        val rebooted = day != null && elapsed < lastElapsed
        val counterReset = !incremental && day != null && raw < lastRaw
        val rollovers = buildList {
            if (newDay) add(StepRollover.NEW_DAY)
            if (rebooted) add(StepRollover.REBOOT)
            if (counterReset) add(StepRollover.COUNTER_RESET)
        }
        if (newDay) {
            beginDay(today, raw, limit, elapsed, rebooted)
        } else if (rebooted || counterReset) {
            rebase(raw, elapsed, rebooted)
        }
        dailyLimit = limit

        // A repeated counter reading carries no new steps; AUTO still counts callbacks.
        val duplicate = !incremental && !newDay && !rebooted && !counterReset && raw == lastRaw
        val rawDelta = currentRawDelta(raw)
        val autoIndex = if (settings.mode == StepMode.AUTO) autoCount else 0
        val increment = cappedIncrement(rawIncrement(rawDelta, settings, autoIndex), limit)
        val settled = settle(dayStartReported + increment, rollovers.isNotEmpty())

        lastReported = settled.value
        lastRaw = raw
        lastElapsed = elapsed
        if (settings.mode == StepMode.AUTO && autoCount < Int.MAX_VALUE) autoCount++
        persist()
        return StepResult(
            lastReported,
            trace(
                reported = lastReported,
                raw = raw,
                settings = settings,
                rawDelta = rawDelta,
                increment = increment,
                limit = limit,
                rollovers = rollovers,
                held = settled.held,
                autoIndex = autoIndex,
                duplicate = duplicate
            )
        )
    }

    /** Keeps the raw baseline current while disabled so re-enabling cannot re-count the gap. */
    private fun recordDisabledRaw(raw: Float, settings: TargetSettings) {
        val today = clock()
        val elapsed = elapsedRealtime().coerceAtLeast(0L)
        val reported = raw.coerceAtMost(MAX_STEPS)
        val newDay = day != today

        baselineRaw = raw
        rawDeltaOffset = 0f
        dayStartReported = if (newDay) reported else maxOf(dayStartReported, reported)
        lastReported = maxOf(lastReported, reported)
        dayStartReported = dayStartReported.coerceAtMost(lastReported)
        lastRaw = raw
        lastElapsed = elapsed
        dailyLimit = DailyLimit.effective(settings.maxSteps, extraSteps(today.toEpochDay()))
        if (newDay) autoCount = 0
        day = today
        persist()
    }

    /** Invalid input neither rebases the counter nor consumes an AUTO callback index. */
    private fun rejectInvalidRaw(raw: Float, settings: TargetSettings): StepResult {
        val rawDelta = if (incremental) {
            rawDeltaOffset
        } else {
            boundedDelta(rawDeltaOffset.toDouble() + lastRaw.toDouble() - baselineRaw.toDouble()).toFloat()
        }
        return StepResult(
            lastReported,
            trace(
                raw = raw,
                reported = lastReported,
                settings = settings,
                rawDelta = rawDelta,
                increment = 0f,
                limit = dailyLimit,
                rollovers = emptyList(),
                held = false,
                autoIndex = if (settings.mode == StepMode.AUTO) (autoCount - 1).coerceAtLeast(0) else 0
            )
        )
    }

    private fun restore() {
        val state = runCatching { store?.load() }.getOrNull()?.takeIf(DailyState::isValid) ?: return
        day = runCatching { LocalDate.ofEpochDay(state.epochDay) }.getOrNull() ?: return
        baselineRaw = state.baselineRaw
        lastRaw = state.lastRaw
        rawDeltaOffset = state.rawDeltaOffset
        dayStartReported = state.dayStartReported
        dailyLimit = state.dailyLimit
        lastReported = state.lastReported
        autoCount = state.autoCount
        lastElapsed = state.lastElapsed
        needsMigration = state.version < STATE_VERSION
    }

    /**
     * Version 0 capped the absolute value, and version 1 carried that capped value into the next
     * day, which pinned the reported counter at the daily limit. Keep the reported value, rebase
     * the raw reading and keep the recovered AUTO index: the target app sees no jump on upgrade.
     */
    private fun migrate(raw: Float, settings: TargetSettings, today: LocalDate, limit: Int, elapsed: Long): StepResult {
        val carried = carriedValue(limit)
        day = today
        baselineRaw = raw
        lastRaw = raw
        rawDeltaOffset = 0f
        dayStartReported = carried
        lastReported = carried
        dailyLimit = limit
        val autoIndex = if (settings.mode == StepMode.AUTO) autoCount else 0
        if (settings.mode == StepMode.AUTO && autoCount < Int.MAX_VALUE) autoCount++
        lastElapsed = elapsed
        needsMigration = false
        persist()
        return StepResult(
            carried,
            trace(
                raw = raw,
                reported = carried,
                settings = settings,
                rawDelta = 0f,
                increment = 0f,
                limit = limit,
                rollovers = listOf(StepRollover.MIGRATION),
                held = false,
                autoIndex = autoIndex
            )
        )
    }

    private fun beginDay(today: LocalDate, raw: Float, limit: Int, elapsed: Long, rebooted: Boolean) {
        dayStartReported = carriedValue(limit)
        lastReported = dayStartReported
        // A reboot restarts the counter at zero; an out-of-range first reading is saturated
        // instead of being mistaken for a fresh baseline.
        val fresh = day == null
        baselineRaw = if (!incremental && (rebooted || (fresh && raw > MAX_STEPS))) 0f else raw
        lastRaw = raw
        rawDeltaOffset = 0f
        autoCount = 0
        dailyLimit = limit
        lastElapsed = elapsed
        day = today
    }

    private fun rebase(raw: Float, elapsed: Long, rebooted: Boolean) {
        if (!incremental) {
            rawDeltaOffset = boundedDelta(
                rawDeltaOffset.toDouble() + (lastRaw - baselineRaw).toDouble().coerceAtLeast(0.0)
            ).toFloat()
            baselineRaw = if (rebooted) 0f else raw
        } else {
            baselineRaw = raw
        }
        lastRaw = raw
        lastElapsed = elapsed
    }

    private fun currentRawDelta(raw: Float): Float = if (!incremental) {
        boundedDelta(rawDeltaOffset.toDouble() + raw.toDouble() - baselineRaw.toDouble()).toFloat()
    } else {
        val delta = boundedDelta(rawDeltaOffset.toDouble() + raw.toDouble()).toFloat()
        rawDeltaOffset = delta
        delta
    }

    /** Double math keeps a large raw delta from overflowing before the daily cap is applied. */
    private fun rawIncrement(delta: Float, settings: TargetSettings, autoIndex: Int): Double = when (settings.mode) {
        StepMode.MULTIPLY -> delta.toDouble() * settings.value
        StepMode.ADD -> delta.toDouble() + settings.value
        StepMode.AUTO -> autoIndex.toDouble() * settings.value
        StepMode.REPLACE -> settings.value.toDouble()
    }

    private fun cappedIncrement(increment: Double, limit: Int): Float = increment.coerceIn(0.0, limit.toDouble()).toFloat()

    private fun carriedValue(limit: Int): Float {
        if (day == null) return 0f
        return if (lastReported.toDouble() + limit.toDouble() > MAX_STEPS) 0f else lastReported
    }

    /**
     * Reports the new value unless it would move the counter backwards within the same day.
     * Lowering [TargetSettings.maxSteps] must stop growth, not emit a smaller counter: target
     * apps treat the drop as a sensor reset and freeze the displayed step count.
     */
    private fun settle(reported: Float, rolledOver: Boolean): Settled {
        val next = sanitizeReported(reported)
        val held = !rolledOver && next < lastReported
        return Settled(if (held) lastReported else next, held)
    }

    private data class Settled(val value: Float, val held: Boolean)

    private fun sanitizeReported(value: Float): Float = when {
        !value.isFinite() || value < 0f -> 0f
        value > MAX_STEPS -> MAX_STEPS
        else -> value
    }

    private fun boundedDelta(value: Double): Double = value.coerceIn(0.0, MAX_STEPS.toDouble())

    private fun trace(
        reported: Float,
        raw: Float,
        settings: TargetSettings,
        rawDelta: Float,
        increment: Float,
        limit: Int,
        rollovers: List<StepRollover>,
        held: Boolean,
        autoIndex: Int = 0,
        incremental: Boolean = this.incremental,
        duplicate: Boolean = false
    ): StepTrace = StepTrace(
        epochDay = day?.toEpochDay() ?: 0L,
        raw = raw,
        reported = reported,
        dayStartReported = dayStartReported,
        baselineRaw = baselineRaw,
        rawDelta = rawDelta,
        increment = increment,
        limit = limit,
        autoCount = autoIndex,
        mode = settings.mode,
        value = settings.value,
        schemaVersion = STATE_VERSION,
        rollovers = rollovers,
        held = held,
        incremental = incremental,
        duplicate = duplicate
    )

    private fun persist() {
        val currentDay = day ?: return
        runCatching {
            store?.save(
                DailyState(
                    epochDay = currentDay.toEpochDay(),
                    baselineRaw = baselineRaw,
                    lastRaw = lastRaw,
                    rawDeltaOffset = rawDeltaOffset,
                    dayStartReported = dayStartReported,
                    dailyLimit = dailyLimit,
                    lastReported = lastReported,
                    autoCount = autoCount,
                    version = STATE_VERSION,
                    lastElapsed = lastElapsed
                )
            )
        }
    }

    companion object {
        /** Schema version persisted in [DailyState.version]. */
        const val STATE_VERSION = DailyState.CURRENT_VERSION

        /** Upper bound reported to target apps to avoid overflow in their own math. */
        const val MAX_STEPS = 9_999_999f
    }
}

/** Why the day's state was rebased for one sensor event. */
internal enum class StepRollover {
    /** The local calendar day changed and the absolute counter was carried over. */
    NEW_DAY,

    /** `elapsedRealtime()` went backwards, i.e. the device rebooted. */
    REBOOT,

    /** The raw sensor counter moved backwards without a reboot. */
    COUNTER_RESET,

    /** Persisted state from an older schema was migrated in this event. */
    MIGRATION
}

/**
 * The intermediate values of one [StepTransformer.transformDetailed] call.
 *
 * [rawDelta] is the raw delta since [baselineRaw] (including reboot compensation), [increment] is
 * that delta transformed by the mode and capped by [limit], and [reported] is
 * `dayStartReported + increment` after the backwards-jump guard ([held]).
 */
internal data class StepTrace(
    val epochDay: Long,
    val raw: Float,
    val reported: Float,
    val dayStartReported: Float,
    val baselineRaw: Float,
    val rawDelta: Float,
    val increment: Float,
    val limit: Int,
    val autoCount: Int,
    val mode: StepMode,
    val value: Int,
    val schemaVersion: Int,
    val rollovers: List<StepRollover>,
    val held: Boolean,
    val incremental: Boolean,
    val duplicate: Boolean = false
)

/** Reported counter plus its calculation trace. */
internal data class StepResult(val value: Float, val trace: StepTrace)
