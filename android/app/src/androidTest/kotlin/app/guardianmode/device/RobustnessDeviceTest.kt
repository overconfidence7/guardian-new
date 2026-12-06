package app.guardianmode.device

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import app.guardianmode.core.EventType
import app.guardianmode.core.LockLevel
import app.guardianmode.data.Pairing
import app.guardianmode.support.DeviceFixtures
import app.guardianmode.support.DeviceFixtures.SARAH
import app.guardianmode.support.DeviceFixtures.UNKNOWN
import app.guardianmode.support.DeviceFixtures.UNKNOWN_2
import app.guardianmode.support.DeviceRule
import app.guardianmode.support.StubApp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TimeZone
import java.util.regex.Pattern

/** qa/antigravity/cases/16-robustness.md, the parts that run inside the app's own process. */
@RunWith(AndroidJUnit4::class)
class RobustnessDeviceTest {
    @get:Rule val rule = DeviceRule()

    private companion object {
        const val TAG = "RobustnessDeviceTest"
    }

    /**
     * Partial: the time zone change (the rule restores the original afterwards). Turning
     * automatic time off and moving the date needs root on the emulator and is left to the
     * host-side script.
     */
    @Test fun gm_rob_006_timeZoneChangeMovesHomeClockAndPauseEndTime() {
        val target = if (TimeZone.getDefault().id == "Asia/Kolkata") "America/Los_Angeles" else "Asia/Kolkata"
        rule.setTimeZone(target)
        val zone = ZoneId.of(target)
        rule.goHome()
        val clockFollows = rule.waitUntil(15_000) { // the home clock refreshes every 10 s
            val now = ZonedDateTime.now(zone)
            listOf(now, now.minusMinutes(1)).any { rule.has(By.text(it.format(DateTimeFormatter.ofPattern("h:mm", Locale.getDefault())))) }
        }
        assertWithMessage("home clock shows $target time").that(clockFollows).isTrue()

        val until = System.currentTimeMillis() + 60 * 60_000L
        rule.updateState { it.copy(pausedUntil = until) }
        rule.openTransparency()
        val shown = listOf(0L, 60_000L).map {
            "Paused until " + java.time.Instant.ofEpochMilli(until - it).atZone(zone).format(DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault()))
        }
        assertWithMessage("pause end in $target time").that(rule.waitUntil(12_000) { shown.any { s -> rule.seen(By.text(s)) } }).isTrue()
    }

    /** Android's own error dialogs: a crash or "isn't responding". */
    private val errorDialog = By.text(Pattern.compile(".*(keeps stopping|has stopped|isn.t responding|Close app).*", Pattern.CASE_INSENSITIVE))

    /**
     * GM-ROB-005, Track B with no internet: a phone linked to a family (its cloud link started,
     * as at app start) with Wi-Fi and mobile data off. Airplane mode itself would also stop the
     * emulator's calls, which the pause card and screening need. Everything on the phone keeps
     * working: an unknown caller is silenced, the pause card covers Chase after an unknown call,
     * the Locked level covers Settings. What the family would hear about waits in the outbox,
     * no error dialog shows and Guardian doesn't crash. Sending the queue later is GM-FAM-041
     * (firebase/functions/test/emulator/family.test.ts); solo mode never starts the cloud link
     * at all (CloudStartupTest.gm_perf_007_...).
     */
    @Test fun gm_rob_005_offlinePairedPhoneKeepsProtectingAndQueuesEvents() {
        rule.setState(DeviceFixtures.familyState.copy(pairing = Pairing("fam", "dev", "Sarah")))
        val pid = rule.shell("pidof ${rule.pkg}").trim()
        rule.setOffline(true)
        try {
            assertWithMessage("the phone is offline (${rule.networkSummary()})").that(rule.waitUntil(20_000) { !rule.hasNetwork() }).isTrue()
            rule.container.cloud.start()

            // Screening: an unknown caller still comes in, silenced.
            assertWithMessage("a call from $UNKNOWN_2 reaches the phone offline").that(rule.ring(UNKNOWN_2)).isTrue()
            assertWithMessage("the unknown caller is silenced offline").that(rule.ringsAudibly()).isFalse()
            rule.hangUp(UNKNOWN_2)
            Thread.sleep(DeviceRule.SETTLE)

            // The pause card after an unknown call.
            rule.answeredCall(UNKNOWN, talkMillis = 3_000)
            rule.open(StubApp.CHASE)
            assertWithMessage("the pause card covers Chase offline").that(rule.waitFor(rule.pauseCard)).isTrue()
            assertThat(rule.seen(By.text("Call Sarah first"))).isTrue()
            rule.tap("I'm fine, continue")
            assertThat(rule.waitGone(rule.pauseCard)).isTrue()
            rule.goHome()

            // The lock.
            rule.setLock(LockLevel.LOCKED)
            rule.shell("am start -a android.settings.SETTINGS")
            assertWithMessage("Settings is covered offline").that(rule.waitFor(rule.lockedCard("Settings"))).isTrue()
            rule.back()
            rule.goHome()

            // Nothing went out, and nothing was lost: the events wait in the outbox.
            val saved = runBlocking { rule.container.store.update { it } }
            val queued = saved.outbox.map { it.type }
            Log.i(TAG, "GM-ROB-005 offline outbox: $queued; shared: ${saved.sharedEvents.map { it.type }}")
            assertWithMessage("the pause card and its answer wait in the outbox").that(queued).containsAtLeast(EventType.PAUSE_SHOWN, EventType.PAUSE_CONTINUED)
            assertWithMessage("no Android error dialog offline (on screen: ${rule.screenSummary().take(300)})").that(rule.has(errorDialog)).isFalse()
            assertWithMessage("Guardian's process lived through it").that(rule.shell("pidof ${rule.pkg}").trim()).isEqualTo(pid)
            assertThat(rule.ownLogcat()).doesNotContain("FATAL EXCEPTION")
        } finally {
            rule.container.cloud.stop()
            rule.setOffline(false)
        }
    }

    @Test fun gm_rob_013_rapidTapsDontDoubleAct() {
        rule.setState(DeviceFixtures.familyState)

        // "Call Sarah first", double-tapped.
        rule.answeredCall(UNKNOWN, talkMillis = 3_000)
        rule.open(StubApp.CHASE)
        assertThat(rule.waitFor(rule.pauseCard)).isTrue()
        assertThat(rule.seen(By.text("Call Sarah first"))).isTrue()
        val call = rule.find(By.text("Call Sarah first")).visibleCenter
        val tapped = System.currentTimeMillis()
        repeat(2) { rule.device.click(call.x, call.y) }
        Thread.sleep(3_000)
        assertThat(rule.events(EventType.PAUSE_CALLED_FAMILY)).hasSize(1)
        assertWithMessage("a call to Sarah").that(rule.placedCallTo(SARAH, tapped)).isTrue()
        Thread.sleep(2_000)
        assertWithMessage("calls to Sarah placed").that(rule.dialedCount(SARAH, tapped)).isEqualTo(1)
        Thread.sleep(DeviceRule.SETTLE)

        // "I'm fine, continue", triple-tapped.
        rule.answeredCall(UNKNOWN_2, talkMillis = 3_000)
        rule.open(StubApp.VENMO)
        assertThat(rule.waitFor(rule.pauseCard)).isTrue()
        assertThat(rule.seen(By.text("I'm fine, continue"))).isTrue()
        val cont = rule.find(By.text("I'm fine, continue")).visibleCenter
        repeat(3) { rule.device.click(cont.x, cont.y) }
        Thread.sleep(2_000)
        assertThat(rule.events(EventType.PAUSE_CONTINUED)).hasSize(1)
        assertThat(rule.has(rule.pauseCard)).isFalse()

        // "Unlock", double-tapped.
        rule.setLock(LockLevel.GUIDED)
        rule.goHome()
        rule.scrollAndTap(By.text("All my apps"))
        val field = rule.find(By.desc("Lock code"))
        field.click()
        field.text = DeviceFixtures.CODE
        fun doubleTapUnlock() {
            rule.hideKeyboard()
            assertThat(rule.seen(By.text("Unlock"))).isTrue()
            val unlock = rule.find(By.text("Unlock")).visibleCenter
            repeat(2) { rule.device.click(unlock.x, unlock.y) }
        }
        doubleTapUnlock()
        if (!rule.waitText("Phone settings", 4_000)) {
            // Setting the text directly didn't reach the Compose field; type it with key presses.
            rule.find(By.desc("Lock code")).click()
            rule.shell("input text ${DeviceFixtures.CODE}")
            doubleTapUnlock()
        }
        assertWithMessage("the app list (Notes, Phone settings) opens").that(rule.waitText("Phone settings")).isTrue()
        assertThat(rule.state.lockFailures).isEqualTo(0)
    }
}
