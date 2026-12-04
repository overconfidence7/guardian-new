package app.guardianmode.core

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * qa/antigravity/cases/17-performance-and-battery.md GM-PERF-011, the rule part: how long
 * GuardianService's watch loop waits between checks. What that costs the CPU with the screen
 * off is measured on the emulator by qa/daily/device_checks.py (gm_perf_011_gm_svc_013_screenOffServiceIsIdle, which also reads the
 * running loop's waits from dumpsys).
 */
class WatchCadenceTest {
    private fun wait(screenOn: Boolean, call: Boolean = false, armed: Boolean = false, locked: Boolean = false) =
        WatchCadence.pauseMillis(screenOn = screenOn, callActive = call, armed = armed, locked = locked)

    @Test
    fun gm_perf_011_screenOffAndNoCallWaits30Seconds() {
        assertEquals(30_000L, wait(screenOn = false))
        // Nothing can be opened with the screen off, so armed pause cards and Locked don't speed it up.
        assertEquals(30_000L, wait(screenOn = false, armed = true))
        assertEquals(30_000L, wait(screenOn = false, locked = true))
        assertEquals(30_000L, wait(screenOn = false, armed = true, locked = true))
    }

    @Test
    fun gm_perf_011_screenOnWaits3Seconds() {
        assertEquals(3_000L, wait(screenOn = true))
    }

    @Test
    fun gm_perf_011_duringACallOneSecondWithTheScreenOnFiveOff() {
        assertEquals(1_000L, wait(screenOn = true, call = true))
        assertEquals(5_000L, wait(screenOn = false, call = true))
        assertEquals(5_000L, wait(screenOn = false, call = true, armed = true, locked = true))
    }

    @Test
    fun gm_perf_011_armedOrLockedChecksEverySecondWithTheScreenOn() {
        assertEquals(1_000L, wait(screenOn = true, armed = true))
        assertEquals(1_000L, wait(screenOn = true, locked = true))
        assertEquals(1_000L, wait(screenOn = true, call = true, armed = true, locked = true))
    }
}
