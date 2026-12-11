package app.guardianmode.device

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import app.guardianmode.core.EventType
import app.guardianmode.reminders.ReminderReceiver
import app.guardianmode.support.DeviceFixtures
import app.guardianmode.support.DeviceRule
import app.guardianmode.support.StubApp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * The reminder half of qa/antigravity/cases/12-help-and-reminders.md. Each test puts a
 * reminder one or two minutes out into the saved config; Guardian reschedules its alarm
 * when the config changes (GuardianApp), and the real alarm fires. The "an hour later"
 * missed check is delivered as the alarm Guardian scheduled would deliver it, instead of
 * waiting an hour. Help-me screenshot cases need Track B (pairing) and are not here.
 */
@RunWith(AndroidJUnit4::class)
class ReminderDeviceTest {
    @get:Rule val rule = DeviceRule()

    private val title = By.pkg(InstrumentationRegistry.getInstrumentation().targetContext.packageName).text("Blood pressure pill")
    /** Only the card has these (the notification and the home screen's strip show the title too). */
    private val cardButtons = By.text("Remind me in 10 minutes")

    /** The reminder times this test scheduled, so their snoozes can be called off after it. */
    private val scheduled = mutableListOf<Long>()

    /**
     * "Remind me in 10 minutes" (gm_help_024) sets an alarm that outlives the test, and the next
     * tests use the same reminder id, so ten minutes later that card would come up over another
     * test's screen (gm_help_025 on the API 33 run of f42747b: a card in front, resumed 3 s
     * before the transparency page was checked). Cancels them as ReminderScheduler.snooze set them.
     */
    @After fun cancelSnoozes() {
        val alarms = rule.context.getSystemService(AlarmManager::class.java)
        for (at in scheduled) {
            val snooze = PendingIntent.getBroadcast(
                rule.context, "r1@$at".hashCode(),
                Intent(rule.context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_SNOOZED),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            ) ?: continue
            alarms.cancel(snooze)
            snooze.cancel()
        }
    }

    /** Schedules the pill reminder at the next whole minute at least 20 s away; returns when it should fire. */
    private fun reminderSoon(notifyFamilyIfMissed: Boolean = true): Long {
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        var at = now.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
        if (at.toEpochSecond() - now.toEpochSecond() < 20) at = at.plusMinutes(1)
        val time = at.format(DateTimeFormatter.ofPattern("HH:mm"))
        rule.updateState {
            it.copy(
                config = it.config.copy(
                    reminders = listOf(DeviceFixtures.pillReminder(time, notifyFamilyIfMissed)),
                    checkIn = it.config.checkIn.copy(timezone = ZoneId.systemDefault().id),
                ),
            )
        }
        return at.toInstant().toEpochMilli().also { scheduled += it }
    }

    private fun waitForCard(at: Long): Long? {
        val left = at - System.currentTimeMillis()
        val seen = rule.timeUntil(By.text("Remind me in 10 minutes"), left + LATE_ALLOWANCE)
        return seen?.let { System.currentTimeMillis() - at }.also { Log.i(TAG, "reminder card ${it ?: "never"} ms after its time") }
    }

    @Test fun gm_help_020_reminderCardOnTime() {
        val at = reminderSoon()
        assertWithMessage("reminder card").that(waitForCard(at)).isNotNull()
        assertThat(rule.seen(title)).isTrue()
        assertThat(rule.seen(By.text("One white tablet with water"))).isTrue()
        assertThat(rule.seen(By.text("Done"))).isTrue()
        val shown = java.time.Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault()))
        assertThat(rule.seen(By.text(shown))).isTrue()
    }

    /** Spec: the parent sees the reminder without unlocking, or at least a notification on the lock screen (S-16). */
    @Test fun gm_help_021_reminderWhileLocked() {
        val at = reminderSoon()
        rule.sleepScreen()
        Thread.sleep((at - System.currentTimeMillis()).coerceAtLeast(0) + 15_000)
        val posted = rule.waitUntil(LATE_ALLOWANCE) {
            rule.context.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any {
                it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() == "Blood pressure pill"
            }
        }
        assertWithMessage("reminder notification posted").that(posted).isTrue()
        rule.shell("input keyevent KEYCODE_WAKEUP") // screen on, still locked
        // The card or the lock-screen notification: either counts here.
        assertWithMessage("visible without unlocking").that(rule.waitFor(By.text("Blood pressure pill"))).isTrue()
        Log.i(TAG, "GM-HELP-021 locked: top=${rule.topPackage()} card=${rule.has(By.text("Remind me in 10 minutes"))}")
    }

    @Test fun gm_help_022_reminderCoversAnotherAppAndBackReturnsToIt() {
        val at = reminderSoon()
        rule.open(StubApp.NOTES)
        assertThat(rule.waitForPackage(StubApp.NOTES.packageName)).isTrue()
        assertThat(waitForCard(at)).isNotNull()
        assertThat(rule.topPackage()).isEqualTo(rule.pkg)
        rule.back()
        assertThat(rule.waitForPackage(StubApp.NOTES.packageName)).isTrue()
    }

    @Test fun gm_help_023_doneIsRecordedAndNothingIsMissed() {
        val at = reminderSoon()
        assertThat(waitForCard(at)).isNotNull()
        rule.tap("Done")
        assertThat(rule.waitGone(cardButtons)).isTrue()
        assertThat(rule.waitUntil { "r1@$at" in rule.state.remindersDone }).isTrue()
        // "Done" also clears the reminder's notification.
        assertThat(rule.waitUntil { reminderNotification() == null }).isTrue()

        rule.goHome()
        rule.scrollAndTap(By.desc("Reminders"))
        assertThat(rule.waitText("Today's reminders")).isTrue()
        assertWithMessage("today's list marks it done").that(rule.seen(By.desc("Done"))).isTrue()

        sendMissedCheck(at)
        Thread.sleep(2_000)
        assertThat(rule.events(EventType.REMINDER_MISSED)).isEmpty()
    }

    /** "It comes back 10 minutes later" isn't waited for; the card closing without "Done" is checked. */
    @Test fun gm_help_024_snoozeClosesTheCardWithoutMarkingDone() {
        val at = reminderSoon()
        assertThat(waitForCard(at)).isNotNull()
        rule.tap("Remind me in 10 minutes")
        // The card closes (its notification stays in the shade until it's done, by design).
        assertThat(rule.waitGone(cardButtons)).isTrue()
        Thread.sleep(1_000)
        assertThat(rule.state.remindersDone).isEmpty()
    }

    @Test fun gm_help_025_missedReminderTellsTheFamily() {
        val at = reminderSoon(notifyFamilyIfMissed = true)
        assertThat(waitForCard(at)).isNotNull()
        rule.goHome() // ignore it
        // ...and swipe its notification away, as a parent ignoring it would, so its heads-up
        // banner doesn't sit over the home screen's shield chip.
        reminderNotification()?.let { rule.context.getSystemService(NotificationManager::class.java).cancel(it.id) }

        sendMissedCheck(at)
        val missed = rule.waitForEvent(EventType.REMINDER_MISSED)
        assertThat(missed).isNotNull()
        assertThat(missed!!.data["title"]).isEqualTo("Blood pressure pill")
        rule.openTransparency()
        assertThat(rule.scrollTo(By.text("\"Blood pressure pill\" wasn't marked done."))).isTrue()
    }

    /**
     * GM-HELP-028: Do Not Disturb at its strictest (total silence). Guardian is the home app, so
     * the reminder card opens itself rather than through a notification, and it still comes up
     * on time with its buttons; the notification behind it may be held back by Do Not Disturb.
     */
    @Test fun gm_help_028_reminderCardShowsWithDoNotDisturbOn() {
        val notifications = rule.context.getSystemService(NotificationManager::class.java)
        val dndOn = { notifications.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL }
        try {
            val said = rule.shell("cmd notification set_dnd on")
            // API 29's shell has no set_dnd: let Guardian change Do Not Disturb itself, as an app
            // the parent gave Do Not Disturb access would, and set total silence.
            if (!rule.waitUntil(3_000, dndOn)) {
                Log.i(TAG, "GM-HELP-028: set_dnd said '${said.trim()}'; using Do Not Disturb access instead")
                rule.shell("cmd notification allow_dnd ${rule.pkg}")
                rule.waitUntil(5_000) { notifications.isNotificationPolicyAccessGranted }
                runCatching { notifications.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE) }
                    .onFailure { Log.i(TAG, "GM-HELP-028: setInterruptionFilter refused: $it") }
                // Last resort: the setting Do Not Disturb keeps its mode in (2 = total silence).
                if (!rule.waitUntil(3_000, dndOn)) rule.shell("settings put global zen_mode 2")
            }
            assertWithMessage("Do Not Disturb is on").that(rule.waitUntil(5_000, dndOn)).isTrue()
            val at = reminderSoon()
            assertWithMessage("reminder card with Do Not Disturb on").that(waitForCard(at)).isNotNull()
            assertThat(rule.seen(title)).isTrue()
            assertThat(rule.seen(By.text("Done"))).isTrue()
            Log.i(TAG, "GM-HELP-028: filter=${notifications.currentInterruptionFilter} notification=${reminderNotification() != null}")
        } finally {
            rule.shell("cmd notification set_dnd off")
            rule.shell("settings put global zen_mode 0")
            if (notifications.isNotificationPolicyAccessGranted) {
                runCatching { notifications.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) }
                rule.shell("cmd notification disallow_dnd ${rule.pkg}")
            }
        }
    }

    private fun reminderNotification() = rule.context.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Blood pressure pill" }

    /** The check ReminderScheduler.scheduleMissedCheck set for an hour after the reminder, delivered now. */
    private fun sendMissedCheck(at: Long) {
        rule.context.sendBroadcast(
            Intent(rule.context, ReminderReceiver::class.java)
                .setAction(ReminderReceiver.ACTION_CHECK)
                .putExtra(ReminderReceiver.EXTRA_ID, "r1")
                .putExtra(ReminderReceiver.EXTRA_AT, at),
        )
    }

    private companion object {
        const val TAG = "ReminderDeviceTest"
        /** Exact alarms are allowed in the fast setup; allow a minute for a slow emulator. */
        const val LATE_ALLOWANCE = 60_000L
    }
}
