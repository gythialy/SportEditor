package io.github.gythialy.sporteditor.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyStateCodecTest {
    private val state = DailyState(
        epochDay = 20_000L,
        baselineRaw = 10f,
        lastRaw = 25f,
        rawDeltaOffset = 2f,
        dayStartReported = 100f,
        dailyLimit = 80_000,
        lastReported = 115f,
        autoCount = 3,
        version = StepTransformer.STATE_VERSION,
        lastElapsed = 123_456L
    )

    @Test
    fun schemaTwoStateRoundTripsThroughTheTenStablePrefixedFields() {
        val encoded = DailyStateCodec.encode("wechat.19", state)

        assertEquals(
            setOf(
                "wechat.19.epoch_day",
                "wechat.19.baseline_raw",
                "wechat.19.last_raw",
                "wechat.19.raw_delta_offset",
                "wechat.19.day_start_reported",
                "wechat.19.daily_limit",
                "wechat.19.last_reported",
                "wechat.19.auto_count",
                "wechat.19.version",
                "wechat.19.last_elapsed"
            ),
            encoded.keys
        )
        assertEquals(state, DailyStateCodec.decode("wechat.19", encoded))
    }

    @Test
    fun legacyVersionsDecodeSoTheyCanBeMigrated() {
        listOf(0, 1).forEach { version ->
            val encoded = DailyStateCodec.encode("alipay.18", state.copy(version = version))
            assertEquals(version, DailyStateCodec.decode("alipay.18", encoded)?.version)
        }
    }

    @Test
    fun missingWrongTypedOrInvalidFieldsFailClosed() {
        val encoded = DailyStateCodec.encode("qq.19", state)

        assertNull(DailyStateCodec.decode("qq.19", encoded - "qq.19.last_elapsed"))
        assertNull(DailyStateCodec.decode("qq.19", encoded + ("qq.19.last_reported" to "broken")))
        assertNull(DailyStateCodec.decode("qq.19", encoded + ("qq.19.baseline_raw" to Float.NaN)))
        assertNull(DailyStateCodec.decode("qq.19", encoded + ("qq.19.daily_limit" to 0)))
        assertNull(DailyStateCodec.decode("qq.19", encoded + ("qq.19.version" to 3)))
        assertNull(DailyStateCodec.decode("qq.19", encoded + ("qq.19.epoch_day" to Int.MAX_VALUE)))
    }

    @Test
    fun dailyStateValidationEnforcesFiniteNonNegativeAndMonotonicFields() {
        assertTrue(state.isValid())
        assertFalse(state.copy(rawDeltaOffset = -1f).isValid())
        assertFalse(state.copy(lastRaw = Float.POSITIVE_INFINITY).isValid())
        assertFalse(state.copy(dayStartReported = 200f).isValid())
        assertFalse(state.copy(lastReported = DailyState.MAX_REPORTED_STEPS + 1f).isValid())
        assertFalse(state.copy(autoCount = -1).isValid())
        assertFalse(state.copy(lastElapsed = -1L).isValid())
        assertFalse(state.copy(epochDay = Long.MAX_VALUE).isValid())
        assertFalse(state.copy(version = -1).isValid())
        assertFalse(state.copy(version = 3).isValid())
    }

    @Test
    fun storeReadFailureReturnsNullAndSaveFailureIsSwallowed() {
        val store = SharedPreferencesDailyStateStore({ throw IllegalStateException("no context") }, "wechat.19")

        assertNull(store.load())
        store.save(state)
    }
}
