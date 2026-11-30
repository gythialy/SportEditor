package io.github.gythialy.sporteditor.hook

import io.github.gythialy.sporteditor.data.StepMode
import io.github.gythialy.sporteditor.data.TargetSettings
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StepTransformerTest {

    private fun settings(mode: StepMode, value: Int, enabled: Boolean = true, maxSteps: Int = TargetSettings.MAX_VALUE) =
        TargetSettings(enabled = enabled, mode = mode, value = value, maxSteps = maxSteps)

    private fun transformer(
        extra: Int = 0,
        today: LocalDate = LocalDate.of(2026, 10, 22),
        store: DailyStateStore? = null,
        elapsedRealtime: () -> Long = { 0L }
    ) = StepTransformer(clock = { today }, extraSteps = { extra }, store = store, elapsedRealtime = elapsedRealtime)

    private fun detector(extra: Int = 0, today: LocalDate = LocalDate.of(2026, 10, 22), store: DailyStateStore? = null) =
        StepTransformer(clock = { today }, extraSteps = { extra }, store = store, incremental = true)

    private class MemoryStore : DailyStateStore {
        var state: DailyState? = null
        var loadFailure: Throwable? = null
        var saveFailure: Throwable? = null

        override fun load(): DailyState? {
            loadFailure?.let { throw it }
            return state
        }

        override fun save(state: DailyState) {
            saveFailure?.let { throw it }
            this.state = state
        }
    }

    @Test
    fun multiply_countsOnlyTheDeltaOfTheDay() {
        val transformer = StepTransformer()
        val config = settings(StepMode.MULTIPLY, 100)

        assertEquals(0f, transformer.transform(2_500f, config), 0.001f)
        assertEquals(50_000f, transformer.transform(3_000f, config), 0.001f)
        assertEquals(150_000f, transformer.transform(4_000f, config), 0.001f)
    }

    @Test
    fun add_appendsTheOffsetOncePerDay() {
        val transformer = StepTransformer()
        val config = settings(StepMode.ADD, 80_000)

        assertEquals(80_000f, transformer.transform(2_500f, config), 0.001f)
        assertEquals(80_100f, transformer.transform(2_600f, config), 0.001f)
    }

    @Test
    fun replace_returnsAFixedValueForTheWholeDay() {
        val transformer = StepTransformer()
        val config = settings(StepMode.REPLACE, 88_888)

        assertEquals(88_888f, transformer.transform(12f, config), 0.001f)
        assertEquals(88_888f, transformer.transform(999f, config), 0.001f)
    }

    @Test
    fun auto_addsTheValueOnEveryCallback() {
        val transformer = StepTransformer()
        val config = settings(StepMode.AUTO, 10_000)

        assertEquals(0f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(10_000f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(20_000f, transformer.transform(1_000f, config), 0.001f)
    }

    @Test
    fun auto_growsUntilTheDailyBudgetIsExhausted() {
        val transformer = transformer()
        val config = settings(StepMode.AUTO, 60_000, maxSteps = 100_000)

        // 0, 60000, then 120000: the day's increment is capped at 100000 instead of restarting.
        assertEquals(0f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(60_000f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(100_000f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(100_000f, transformer.transform(1_000f, config), 0.001f)
    }

    @Test
    fun disabled_passesRawValueThrough() {
        val transformer = StepTransformer()
        assertEquals(321f, transformer.transform(321f, settings(StepMode.MULTIPLY, 100, enabled = false)), 0.001f)
    }

    @Test
    fun maxSteps_capsTodaysIncrement() {
        val transformer = transformer()
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        assertEquals(0f, transformer.transform(2_500f, config), 0.001f)
        assertEquals(80_000f, transformer.transform(100_000f, config), 0.001f)
        // The counter keeps growing in the real world, but today's budget is exhausted.
        assertEquals(80_000f, transformer.transform(200_000f, config), 0.001f)
    }

    @Test
    fun maxSteps_appliesToReplaceMode() {
        val transformer = transformer()
        val config = settings(StepMode.REPLACE, 90_000, maxSteps = 80_000)

        assertEquals(80_000f, transformer.transform(10f, config), 0.001f)
    }

    @Test
    fun loweringMaxSteps_stopsGrowthWithoutABackwardJump() {
        val transformer = transformer()
        val original = settings(StepMode.MULTIPLY, 1, maxSteps = 50_000)
        val lowered = settings(StepMode.MULTIPLY, 1, maxSteps = 30_000)

        assertEquals(0f, transformer.transform(2_500f, original), 0.001f)
        assertEquals(50_000f, transformer.transform(60_000f, original), 0.001f)
        // The app already saw 50000 today. Lowering the cap stops growth, but never emits a
        // smaller counter: the app would treat that as a reset and freeze.
        assertEquals(50_000f, transformer.transform(90_000f, lowered), 0.001f)
        assertEquals(50_000f, transformer.transform(150_000f, lowered), 0.001f)
    }

    @Test
    fun dailyLimit_isMaxStepsPlusUpTo100() {
        val transformer = transformer(extra = 42)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        assertEquals(0f, transformer.transform(2_500f, config), 0.001f)
        assertEquals(80_042f, transformer.transform(100_000f, config), 0.001f)
    }

    @Test
    fun dailyLimit_changesWithEachDay() {
        var today = LocalDate.of(2026, 10, 22)
        val extras = mapOf(today.toEpochDay() to 10, today.plusDays(1).toEpochDay() to 90)
        val transformer = StepTransformer(clock = { today }, extraSteps = { extras[it] ?: 0 })
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        assertEquals(0f, transformer.transform(2_500f, config), 0.001f)
        // Day 1: 80_000 + 10.
        assertEquals(80_010f, transformer.transform(100_000f, config), 0.001f)

        today = today.plusDays(1)
        // Day 2 carries the absolute counter and adds its own budget instead of freezing at the
        // limit the way 1.4.0 did.
        assertEquals(80_010f, transformer.transform(100_000f, config), 0.001f)
        assertEquals(160_100f, transformer.transform(200_000f, config), 0.001f)
    }

    @Test
    fun dayRollover_continuesTheAbsoluteCounterAndCapsOnlyTheDayIncrement() {
        val store = MemoryStore()
        var today = LocalDate.of(2026, 10, 22)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        val first = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        assertEquals(0f, first.transform(0f, config), 0.001f)
        assertEquals(80_000f, first.transform(100_000f, config), 0.001f)

        today = today.plusDays(1)
        val second = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        // The first event of the new day has no delta, so the target app never sees a jump.
        assertEquals(80_000f, second.transform(100_000f, config), 0.001f)
        // Day 2 gets its own budget and keeps growing instead of freezing at the limit.
        assertEquals(160_000f, second.transform(180_000f, config), 0.001f)
        assertEquals(160_000f, second.transform(280_000f, config), 0.001f)
    }

    @Test
    fun carriedValue_keepsTheAbsoluteCounterBeyondTheDailyLimit() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        // Yesterday ended above today's budget because 1.4.0 carried an unbounded value.
        store.state = DailyState(
            epochDay = today.toEpochDay() - 1,
            baselineRaw = 0f,
            lastRaw = 10_000f,
            rawDeltaOffset = 0f,
            dayStartReported = 48_708f,
            dailyLimit = 50_000,
            lastReported = 63_783f,
            autoCount = 0,
            version = StepTransformer.STATE_VERSION,
            lastElapsed = 1_000L
        )
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 50_000)
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 0 },
            store = store,
            elapsedRealtime = { 2_000L }
        )

        // Yesterday's reported value is carried as-is; only today's increment is capped.
        assertEquals(63_783f, transformer.transform(12_000f, config), 0.001f)
        assertEquals(113_783f, transformer.transform(62_000f, config), 0.001f)
        assertEquals(113_783f, transformer.transform(112_000f, config), 0.001f)
    }

    @Test
    fun state_survivesProcessRestart() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        val first = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        assertEquals(0f, first.transform(0f, config), 0.001f)
        assertEquals(60_000f, first.transform(60_000f, config), 0.001f)

        // A new process restores the day's baseline instead of restarting from zero.
        val second = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        assertEquals(80_000f, second.transform(80_000f, config), 0.001f)
    }

    @Test
    fun deviceReboot_keepsTodaysProgress() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        val transformer = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        assertEquals(0f, transformer.transform(0f, config), 0.001f)
        assertEquals(30_000f, transformer.transform(30_000f, config), 0.001f)

        // STEP_COUNTER restarts at zero after a reboot: no jump, and the rest of the day's
        // budget keeps accumulating from the new baseline.
        assertEquals(30_000f, transformer.transform(0f, config), 0.001f)
        assertEquals(50_000f, transformer.transform(20_000f, config), 0.001f)
        assertEquals(80_000f, transformer.transform(200_000f, config), 0.001f)
    }

    @Test
    fun reboot_isDetectedWhenRawAlreadyExceedsTheLastReading() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        var elapsed = 500_000L
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 0 },
            store = store,
            elapsedRealtime = { elapsed }
        )

        assertEquals(0f, transformer.transform(0f, config), 0.001f)
        assertEquals(8_000f, transformer.transform(8_000f, config), 0.001f)

        // Reboot with 10_000 steps taken before the first event: elapsedRealtime restarts at
        // zero, so the reboot is detected even though raw is above the previous reading.
        elapsed = 1_000L
        assertEquals(18_000f, transformer.transform(10_000f, config), 0.001f)
    }

    @Test
    fun sensorRollbackWithoutReboot_rebasesToTheNewReading() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        var elapsed = 100L
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 0 },
            store = store,
            elapsedRealtime = { elapsed }
        )

        assertEquals(0f, transformer.transform(0f, config), 0.001f)
        assertEquals(8_000f, transformer.transform(8_000f, config), 0.001f)

        // A sensor hiccup rolls the raw value back while the device keeps running: rebase to the
        // new reading and keep today's progress.
        elapsed = 200L
        assertEquals(8_000f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(9_000f, transformer.transform(2_000f, config), 0.001f)
    }

    @Test
    fun legacyAbsoluteState_migratesWithoutJumpAndResumesGrowth() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        store.state = DailyState(
            epochDay = today.toEpochDay(),
            baselineRaw = 0f,
            lastRaw = 0f,
            rawDeltaOffset = 0f,
            dayStartReported = 0f,
            dailyLimit = 80_000,
            lastReported = 80_000f,
            autoCount = 0,
            version = 0
        )
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)
        val transformer = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)

        // The upgrade keeps the absolute value, drops the part of today the old state already
        // counted and rebases the raw reading, so the counter resumes growing without a jump.
        assertEquals(80_000f, transformer.transform(50_000f, config), 0.001f)
        assertEquals(130_000f, transformer.transform(100_000f, config), 0.001f)
    }

    @Test
    fun realDevicePinnedState_resumesGrowingAfterUpgrade() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 30)
        // State written by 1.4.0 on the real device (WeChat): the day started at and stayed on
        // the 20_025 cap, so 微信运动 saw the same counter all day.
        store.state = DailyState(
            epochDay = today.toEpochDay(),
            baselineRaw = 2_065f,
            lastRaw = 2_133f,
            rawDeltaOffset = 0f,
            dayStartReported = 20_025f,
            dailyLimit = 20_025,
            lastReported = 20_025f,
            autoCount = 0,
            version = 1,
            lastElapsed = 589_232_969L
        )
        val config = settings(StepMode.MULTIPLY, 500, maxSteps = 20_000)
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 25 },
            store = store,
            elapsedRealtime = { 589_240_000L }
        )

        // The upgrade keeps the reported value and rebases the raw baseline; the next real steps
        // increase the counter again instead of leaving it pinned at the cap.
        assertEquals(20_025f, transformer.transform(2_133f, config), 0.001f)
        assertEquals(21_025f, transformer.transform(2_135f, config), 0.001f)
        assertEquals(25_025f, transformer.transform(2_143f, config), 0.001f)
    }

    @Test
    fun counterRollover_wrapsToZeroWhenTheAbsoluteValueWouldOverflow() {
        val store = MemoryStore()
        var today = LocalDate.of(2026, 10, 22)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 9_000_000)

        val first = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        assertEquals(0f, first.transform(0f, config), 0.001f)
        assertEquals(9_000_000f, first.transform(9_000_000f, config), 0.001f)

        today = today.plusDays(1)
        val second = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        // 9_000_000 + a 9_000_000 budget would overflow the app's counter, so day 2 restarts at
        // zero like a sensor reset instead of freezing at MAX_STEPS.
        assertEquals(0f, second.transform(9_000_000f, config), 0.001f)
        assertEquals(100_000f, second.transform(9_100_000f, config), 0.001f)
    }

    @Test
    fun detector_multiply_accumulatesEveryEvent() {
        val transformer = detector()
        val config = settings(StepMode.MULTIPLY, 100, maxSteps = 80_000)

        // TYPE_STEP_DETECTOR reports 1.0 per step; the delta is the event count.
        assertEquals(100f, transformer.transform(1f, config), 0.001f)
        assertEquals(200f, transformer.transform(1f, config), 0.001f)
        repeat(798) { transformer.transform(1f, config) }
        assertEquals(80_000f, transformer.transform(1f, config), 0.001f)
    }

    @Test
    fun detector_add_appendsTheOffsetOncePerDay() {
        val transformer = detector()
        val config = settings(StepMode.ADD, 80_000)

        assertEquals(80_001f, transformer.transform(1f, config), 0.001f)
        assertEquals(80_002f, transformer.transform(1f, config), 0.001f)
    }

    @Test
    fun detector_auto_ignoresTheEventValue() {
        val transformer = detector()
        val config = settings(StepMode.AUTO, 10_000)

        assertEquals(0f, transformer.transform(1f, config), 0.001f)
        assertEquals(10_000f, transformer.transform(1f, config), 0.001f)
        assertEquals(20_000f, transformer.transform(1f, config), 0.001f)
    }

    @Test
    fun detector_dayRollover_carriesTheAbsoluteCounter() {
        val store = MemoryStore()
        var today = LocalDate.of(2026, 10, 22)
        val config = settings(StepMode.MULTIPLY, 100, maxSteps = 80_000)

        val first = detector(today = today, store = store)
        assertEquals(100f, first.transform(1f, config), 0.001f)
        assertEquals(200f, first.transform(1f, config), 0.001f)

        today = today.plusDays(1)
        val second = detector(today = today, store = store)
        assertEquals(300f, second.transform(1f, config), 0.001f)
    }

    @Test
    fun simulatedWeekWithReboot_staysWithinTheDailyBudgetAndKeepsTheCounterContinuous() {
        val store = MemoryStore()
        var today = LocalDate.of(2026, 10, 22)
        var raw = 0f
        var elapsed = 1_000_000L
        val config = settings(StepMode.MULTIPLY, 2, maxSteps = 50_000)
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 0 },
            store = store,
            elapsedRealtime = { elapsed }
        )
        var last = 0f

        repeat(7) { dayIndex ->
            val dayStart = last
            repeat(15) {
                raw += 500f
                elapsed += 5_000L
                val now = transformer.transform(raw, config)
                assertTrue("absolute value must not decrease", now >= last - 0.001f)
                assertTrue("day $dayIndex increment ${now - dayStart} exceeds budget", now - dayStart <= 50_000.001f)
                last = now
            }
            if (dayIndex == 3) {
                // Reboot overnight: raw and elapsedRealtime restart at zero.
                raw = 0f
                elapsed = 0L
            }
            today = today.plusDays(1)
        }

        // Seven days of 14_000 each: the counter must keep growing across days instead of
        // freezing at the first day's budget.
        assertTrue("reported=$last", last > 50_000f)
    }

    @Test
    fun result_isClampedAndSanitized() {
        val transformer = StepTransformer()
        assertEquals(0f, transformer.transform(-5f, settings(StepMode.MULTIPLY, 100)), 0.001f)
        assertEquals(
            StepTransformer.MAX_STEPS,
            transformer.transform(Float.MAX_VALUE, settings(StepMode.ADD, 80_000)),
            0.001f
        )
    }

    @Test
    fun report_isAlwaysWithinTheEffectiveLimit() {
        val today = LocalDate.of(2026, 10, 22)
        val extras = mapOf(today.toEpochDay() to 100)
        val transformer = StepTransformer(clock = { today }, extraSteps = { extras[it] ?: 0 })
        val config = settings(StepMode.MULTIPLY, 3, maxSteps = 80_000)
        val seen = mutableListOf<Float>()

        var raw = 0f
        repeat(50) {
            raw += 1_000f
            seen += transformer.transform(raw, config)
        }

        assertTrue("reports=$seen", seen.all { it >= 0f && it <= 80_100f })
        assertEquals(80_100f, seen.last(), 0.001f)
    }

    @Test
    fun trace_recordsTheDayCalculation() {
        val today = LocalDate.of(2026, 10, 30)
        val transformer = StepTransformer(clock = { today }, extraSteps = { 25 })
        val config = settings(StepMode.MULTIPLY, 500, maxSteps = 20_000)

        val first = transformer.transformDetailed(2_133f, config)
        assertEquals(listOf(StepRollover.NEW_DAY), first.trace.rollovers)
        assertEquals(0f, first.trace.dayStartReported, 0.001f)

        val second = transformer.transformDetailed(2_143f, config)
        assertEquals(today.toEpochDay(), second.trace.epochDay)
        assertEquals(2_133f, second.trace.baselineRaw, 0.001f)
        assertEquals(10f, second.trace.rawDelta, 0.001f)
        assertEquals(5_000f, second.trace.increment, 0.001f)
        assertEquals(20_025, second.trace.limit)
        assertEquals(0f, second.trace.dayStartReported, 0.001f)
        assertEquals(5_000f, second.trace.reported, 0.001f)
        assertEquals(StepMode.MULTIPLY, second.trace.mode)
        assertEquals(500, second.trace.value)
        assertEquals(StepTransformer.STATE_VERSION, second.trace.schemaVersion)
        assertEquals(emptyList<StepRollover>(), second.trace.rollovers)
        assertEquals(false, second.trace.held)
    }

    @Test
    fun trace_marksTheDayRollover() {
        val store = MemoryStore()
        var today = LocalDate.of(2026, 10, 30)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)
        val first = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        first.transformDetailed(0f, config)
        first.transformDetailed(100_000f, config)

        today = today.plusDays(1)
        val second = StepTransformer(clock = { today }, extraSteps = { 0 }, store = store)
        val result = second.transformDetailed(100_000f, config)
        assertEquals(listOf(StepRollover.NEW_DAY), result.trace.rollovers)
        assertEquals(80_000f, result.trace.dayStartReported, 0.001f)
        assertEquals(80_000f, result.trace.reported, 0.001f)
    }

    @Test
    fun trace_marksAReboot() {
        val today = LocalDate.of(2026, 10, 30)
        var elapsed = 100_000L
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 0 },
            elapsedRealtime = { elapsed }
        )
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)
        transformer.transformDetailed(0f, config)
        transformer.transformDetailed(1_000f, config)

        elapsed = 1L
        val result = transformer.transformDetailed(0f, config)
        assertTrue(result.trace.rollovers.contains(StepRollover.REBOOT))
    }

    @Test
    fun trace_marksAMigration() {
        val today = LocalDate.of(2026, 10, 30)
        val store = MemoryStore()
        store.state = DailyState(
            epochDay = today.toEpochDay(),
            baselineRaw = 2_065f,
            lastRaw = 2_133f,
            rawDeltaOffset = 0f,
            dayStartReported = 20_025f,
            dailyLimit = 20_025,
            lastReported = 20_025f,
            autoCount = 0,
            version = 1
        )
        val config = settings(StepMode.MULTIPLY, 500, maxSteps = 20_000)
        val transformer = StepTransformer(
            clock = { today },
            extraSteps = { 25 },
            store = store,
            elapsedRealtime = { 1L }
        )

        val result = transformer.transformDetailed(2_133f, config)
        assertEquals(listOf(StepRollover.MIGRATION), result.trace.rollovers)
        assertEquals(20_025f, result.trace.reported, 0.001f)
        assertEquals(2_133f, result.trace.baselineRaw, 0.001f)
    }

    @Test
    fun trace_marksAHeldReportWhenTheCapIsLowered() {
        val transformer = transformer()
        val original = settings(StepMode.MULTIPLY, 1, maxSteps = 50_000)
        val lowered = settings(StepMode.MULTIPLY, 1, maxSteps = 30_000)

        transformer.transformDetailed(2_500f, original)
        val high = transformer.transformDetailed(60_000f, original)
        assertEquals(50_000f, high.trace.reported, 0.001f)
        assertEquals(false, high.trace.held)

        val low = transformer.transformDetailed(90_000f, lowered)
        assertEquals(true, low.trace.held)
        assertEquals(50_000f, low.trace.reported, 0.001f)
        assertEquals(30_000f, low.trace.increment, 0.001f)
    }

    @Test
    fun trace_reportsTheAutoCallbackIndex() {
        val transformer = transformer()
        val config = settings(StepMode.AUTO, 10_000, maxSteps = 100_000)

        assertEquals(0, transformer.transformDetailed(1_000f, config).trace.autoCount)
        assertEquals(1, transformer.transformDetailed(1_000f, config).trace.autoCount)
        assertEquals(2, transformer.transformDetailed(1_000f, config).trace.autoCount)
    }

    @Test
    fun detectorTrace_accumulatesTheDayDelta() {
        val transformer = detector()
        val config = settings(StepMode.MULTIPLY, 100, maxSteps = 80_000)

        transformer.transformDetailed(1f, config)
        val result = transformer.transformDetailed(1f, config)
        assertEquals(2f, result.trace.rawDelta, 0.001f)
        assertEquals(200f, result.trace.increment, 0.001f)
        assertTrue(result.trace.incremental)
    }

    @Test
    fun invalidRaw_isRejectedWithoutRebasingOrDoubleCounting() {
        val store = MemoryStore()
        val transformer = transformer(store = store)
        val config = settings(StepMode.MULTIPLY, 1, maxSteps = 80_000)

        assertEquals(0f, transformer.transform(0f, config), 0.001f)
        assertEquals(100f, transformer.transform(100f, config), 0.001f)
        val before = store.state

        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, -5f).forEach { invalid ->
            val rejected = transformer.transformDetailed(invalid, config)
            assertEquals("invalid raw=$invalid", 100f, rejected.value, 0.001f)
            assertEquals("invalid raw=$invalid", 0f, rejected.trace.increment, 0.001f)
            assertEquals("state after invalid raw=$invalid", before, store.state)
        }

        assertEquals(100f, transformer.transform(100f, config), 0.001f)
        assertEquals(200f, transformer.transform(200f, config), 0.001f)
    }

    @Test
    fun invalidRaw_doesNotConsumeAnAutoCallbackIndex() {
        val store = MemoryStore()
        val transformer = transformer(store = store)
        val config = settings(StepMode.AUTO, 10_000, maxSteps = 100_000)

        assertEquals(0f, transformer.transform(1_000f, config), 0.001f)
        val before = store.state
        assertEquals(0f, transformer.transform(Float.NaN, config), 0.001f)
        assertEquals(before, store.state)

        val next = transformer.transformDetailed(1_000f, config)
        assertEquals(10_000f, next.value, 0.001f)
        assertEquals(1, next.trace.autoCount)
        assertTrue(next.trace.duplicate)
        assertEquals(20_000f, transformer.transform(1_000f, config), 0.001f)
    }

    @Test
    fun duplicateRaw_doesNotCountTheSameStepsTwice() {
        val transformer = transformer()
        val config = settings(StepMode.MULTIPLY, 100)

        assertEquals(0f, transformer.transform(1_000f, config), 0.001f)
        assertEquals(10_000f, transformer.transform(1_100f, config), 0.001f)
        val duplicate = transformer.transformDetailed(1_100f, config)
        assertTrue(duplicate.trace.duplicate)
        assertEquals(100f, duplicate.trace.rawDelta, 0.001f)
        assertEquals(10_000f, duplicate.trace.increment, 0.001f)
        assertEquals(10_000f, duplicate.value, 0.001f)
        assertEquals(20_000f, transformer.transform(1_200f, config), 0.001f)
    }

    @Test
    fun disabledRaw_passesThroughWithoutRewritingReportedOrBaseline() {
        val enabled = settings(StepMode.MULTIPLY, 1, maxSteps = 9_000_000)
        val disabled = enabled.copy(enabled = false)
        val extreme = transformer()
        assertEquals(Float.MAX_VALUE, extreme.transform(Float.MAX_VALUE, disabled), 0.001f)
        assertEquals(Float.POSITIVE_INFINITY, extreme.transform(Float.POSITIVE_INFINITY, disabled), 0.001f)
        assertEquals(-5f, extreme.transform(-5f, disabled), 0.001f)
        assertTrue(extreme.transform(Float.NaN, disabled).isNaN())

        val store = MemoryStore()
        val transformer = transformer(store = store)
        assertEquals(0f, transformer.transform(0f, enabled), 0.001f)
        assertEquals(80_000f, transformer.transform(80_000f, enabled), 0.001f)
        assertEquals(180_000f, transformer.transform(180_000f, disabled), 0.001f)
        assertTrue(transformer.transform(Float.NaN, disabled).isNaN())
        assertTrue(store.state!!.isValid())
        assertEquals(180_000f, store.state!!.lastRaw, 0.001f)
        assertEquals(180_000f, transformer.transform(180_000f, enabled), 0.001f)
        assertEquals(180_100f, transformer.transform(180_100f, enabled), 0.001f)
    }

    @Test
    fun autoIndex_survivesSchemaMigrationAndProcessRestart() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        store.state = DailyState(
            epochDay = today.toEpochDay(),
            baselineRaw = 0f,
            lastRaw = 0f,
            rawDeltaOffset = 0f,
            dayStartReported = 0f,
            dailyLimit = 100_000,
            lastReported = 20_025f,
            autoCount = 4,
            version = 1,
            lastElapsed = 1_000L
        )
        val config = settings(StepMode.AUTO, 10_000, maxSteps = 100_000)
        val transformer = transformer(today = today, store = store)

        val migrated = transformer.transformDetailed(50_000f, config)
        assertEquals(listOf(StepRollover.MIGRATION), migrated.trace.rollovers)
        assertEquals(4, migrated.trace.autoCount)
        assertEquals(20_025f, migrated.value, 0.001f)
        assertEquals(5, store.state!!.autoCount)

        val second = transformer.transformDetailed(50_001f, config)
        assertEquals(70_025f, second.value, 0.001f)
        assertEquals(5, second.trace.autoCount)

        val restarted = transformer(today = today, store = store)
        val third = restarted.transformDetailed(50_002f, config)
        assertFalse(StepRollover.MIGRATION in third.trace.rollovers)
        assertEquals(80_025f, third.value, 0.001f)
        assertEquals(6, third.trace.autoCount)
    }

    @Test
    fun schemaMigration_keepsAutoIndexOutsideAutoMode() {
        val store = MemoryStore()
        val today = LocalDate.of(2026, 10, 22)
        store.state = DailyState(
            epochDay = today.toEpochDay(),
            baselineRaw = 0f,
            lastRaw = 0f,
            rawDeltaOffset = 0f,
            dayStartReported = 0f,
            dailyLimit = 100_000,
            lastReported = 20_025f,
            autoCount = 4,
            version = 0
        )
        val multiplier = settings(StepMode.MULTIPLY, 1, maxSteps = 100_000)
        val migrated = transformer(today = today, store = store).transformDetailed(50_000f, multiplier)
        assertEquals(0, migrated.trace.autoCount)
        assertEquals(4, store.state!!.autoCount)

        val auto = settings(StepMode.AUTO, 10_000, maxSteps = 100_000)
        val next = transformer(today = today, store = store).transformDetailed(50_001f, auto)
        assertEquals(60_025f, next.value, 0.001f)
        assertEquals(4, next.trace.autoCount)
    }

    @Test
    fun boundedRawDelta_keepsTheDailyCapAppliedToTheIncrement() {
        val transformer = transformer()
        val config = settings(StepMode.ADD, 80_000)

        assertEquals(80_000f, transformer.transform(0f, config), 0.001f)
        assertEquals(StepTransformer.MAX_STEPS, transformer.transform(Float.MAX_VALUE, config), 0.001f)
        assertEquals(StepTransformer.MAX_STEPS, transformer.transform(Float.MAX_VALUE, config), 0.001f)
    }

    @Test
    fun corruptPersistedState_isIgnoredAndReplacedWithValidState() {
        val today = LocalDate.of(2026, 10, 22)
        val valid = DailyState(
            epochDay = today.toEpochDay(),
            baselineRaw = 0f,
            lastRaw = 0f,
            rawDeltaOffset = 0f,
            dayStartReported = 0f,
            dailyLimit = 80_000,
            lastReported = 0f,
            autoCount = 0,
            version = StepTransformer.STATE_VERSION
        )
        val corrupt = listOf(
            valid.copy(epochDay = Long.MAX_VALUE),
            valid.copy(baselineRaw = Float.NaN),
            valid.copy(rawDeltaOffset = -1f),
            valid.copy(dayStartReported = Float.POSITIVE_INFINITY),
            valid.copy(dailyLimit = 0),
            valid.copy(lastReported = -1f),
            valid.copy(dayStartReported = 10f, lastReported = 0f),
            valid.copy(autoCount = -1),
            valid.copy(version = 3)
        )
        val config = settings(StepMode.MULTIPLY, 2, maxSteps = 80_000)

        corrupt.forEach { state ->
            val store = MemoryStore().apply { this.state = state }
            val transformer = transformer(today = today, store = store)
            assertEquals("corrupt state=$state", 0f, transformer.transform(0f, config), 0.001f)
            assertEquals("corrupt state=$state", 200f, transformer.transform(100f, config), 0.001f)
            assertTrue("corrupt state=$state", store.state!!.isValid())
        }
    }

    @Test
    fun storeFailures_failClosedWithoutStoppingTheTransformation() {
        val config = settings(StepMode.MULTIPLY, 2, maxSteps = 80_000)

        val unreadable = MemoryStore().apply { loadFailure = IllegalStateException("corrupt") }
        val recovered = transformer(store = unreadable)
        assertEquals(0f, recovered.transform(0f, config), 0.001f)
        assertEquals(200f, recovered.transform(100f, config), 0.001f)
        assertTrue(unreadable.state!!.isValid())

        val unwritable = MemoryStore().apply { saveFailure = IllegalStateException("read only") }
        val running = transformer(store = unwritable)
        assertEquals(0f, running.transform(0f, config), 0.001f)
        assertEquals(200f, running.transform(100f, config), 0.001f)
        assertEquals(null, unwritable.state)
    }
}
