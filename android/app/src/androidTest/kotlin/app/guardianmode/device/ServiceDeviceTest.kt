package app.guardianmode.device

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import androidx.test.uiautomator.By
import app.guardianmode.core.LockLevel
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.protection.Notifications
import app.guardianmode.support.DeviceRule
import app.guardianmode.support.StubApp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * qa/antigravity/cases/11-service-and-notifications.md: the persistent notification read
 * back from Android (Guardian can list its own notifications) and used from the shade.
 *
 * Not here: GM-SVC-003 (Stop from "Active apps" stops the app, ending these tests),
 * GM-SVC-006/007/008 (reboot, reinstall, force stop) and GM-SVC-011 (revoking
 * POST_NOTIFICATIONS kills the process). Those stay with the host-side script.
 */
@RunWith(AndroidJUnit4::class)
class ServiceDeviceTest {
    @get:Rule val rule = DeviceRule()

    private companion object {
        const val TAG = "ServiceDeviceTest"
    }

    private fun title(n: Notification?) = n?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    @Test fun gm_svc_001_persistentNotificationTextButtonsAndWhereItLeads() {
        assertThat(rule.waitUntil { rule.protectionNotification() != null }).isTrue()
        val sbn = rule.protectionNotification()!!
        val n = sbn.notification
        assertThat(title(n)).isEqualTo("Guardian Mode is on")
        assertThat(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()).isEqualTo("Tap to see what your family can see.")
        assertThat(n.actions.map { it.title.toString() }).containsExactly("Ask for help", "Pause for 1 hour").inOrder()
        assertThat(n.channelId).isEqualTo(Notifications.CHANNEL_PROTECTION)
        assertThat(sbn.isOngoing).isTrue()
        assertThat(n.smallIcon.resId).isEqualTo(app.guardianmode.R.drawable.ic_notification)

        rule.device.openNotification()
        assertThat(rule.waitText("Guardian Mode is on")).isTrue()
        rule.tap("Guardian Mode is on")
        assertWithMessage("tapping it opens \"What my family can see\"").that(rule.waitText("What my family can see")).isTrue()
    }

    /**
     * A swipe across the notification in the shade. Up to Android 13 a foreground service's
     * notification stays; from Android 14 the parent can dismiss it. Either way protection keeps
     * working (at Locked, Chase opened from outside Guardian is still covered, which takes the
     * service's watch), and a dismissed notification is back once the home screen opens.
     */
    @Test fun gm_svc_002_swipingTheNotificationAway() {
        rule.setLock(LockLevel.LOCKED)
        assertThat(rule.waitUntil { rule.protectionNotification() != null }).isTrue()
        rule.device.openNotification()
        val row = By.text("Guardian Mode is on")
        assertWithMessage("the notification in the shade").that(rule.waitFor(row, 8_000)).isTrue()
        val w = rule.device.displayWidth
        fun swipe(steps: Int) {
            val y = rule.find(row).visibleBounds.centerY()
            rule.device.swipe(w / 10, y, w * 9 / 10, y, steps)
        }
        swipe(8)
        var dismissed = rule.waitUntil(5_000) { rule.protectionNotification() == null }
        // The shade can still be settling when the row's place is read (12-19, API 36: one swipe
        // missed and the row stayed put). If the row is still there to swipe, swipe it again,
        // slower, from where it is now; on Android 13 and older it stays whatever is done.
        val again = !dismissed && rule.has(row)
        if (again) {
            swipe(20)
            dismissed = rule.waitUntil(5_000) { rule.protectionNotification() == null }
        }
        Log.i(TAG, "GM-SVC-002 API ${Build.VERSION.SDK_INT}: swiped away=$dismissed (second swipe: $again)")
        if (rule.has(row) || rule.device.currentPackageName == "com.android.systemui") rule.closeShade()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            assertWithMessage("Android ${Build.VERSION.SDK_INT} keeps a foreground service's notification").that(dismissed).isFalse()
        } else {
            assertWithMessage("Android 14+ lets the parent swipe it away").that(dismissed).isTrue()
        }

        assertWithMessage("the service still runs").that(rule.shell("dumpsys activity services ${rule.pkg}/app.guardianmode.protection.GuardianService")).contains("ServiceRecord")
        rule.open(StubApp.CHASE)
        assertWithMessage("protection still covers Chase").that(rule.waitFor(rule.lockedCard("Chase"))).isTrue()
        rule.back() // from the card to Guardian's home screen
        assertThat(rule.waitFor(rule.shieldChip)).isTrue()
        assertWithMessage("the notification is back once the home screen opens").that(rule.waitUntil(10_000) { rule.protectionNotification() != null }).isTrue()
        assertThat(title(rule.protectionNotification()?.notification)).isEqualTo("Guardian Mode is on")
    }

    @Test fun gm_svc_004_askForHelpOpensHelp() {
        val action = rule.notificationAction("Ask for help")
        assertThat(action).isNotNull()
        action!!.click()
        assertThat(rule.waitText("Ask your family for help")).isTrue()
    }

    @Test fun gm_svc_005_pauseForOneHourFromTheShadeAndTurnBackOn() {
        val pause = rule.notificationAction("Pause for 1 hour")
        assertThat(pause).isNotNull()
        pause!!.click()
        assertThat(rule.waitUntil { rule.state.isPaused(System.currentTimeMillis()) }).isTrue()
        assertThat(rule.waitUntil { title(rule.protectionNotification()?.notification) == "Guardian Mode is paused" }).isTrue()
        val paused = rule.protectionNotification()!!.notification
        assertThat(paused.extras.getCharSequence(Notification.EXTRA_TEXT).toString()).isEqualTo("Protection is paused for now.")
        assertThat(paused.actions.map { it.title.toString() }).containsExactly("Ask for help", "Turn back on").inOrder()
        rule.closeShade()

        val resume = rule.notificationAction("Turn back on")
        assertThat(resume).isNotNull()
        resume!!.click()
        assertThat(rule.waitUntil { !rule.state.isPaused(System.currentTimeMillis()) }).isTrue()
        assertThat(rule.waitUntil { title(rule.protectionNotification()?.notification) == "Guardian Mode is on" }).isTrue()
    }

    @Test fun gm_svc_012_fourChannelsWithPlainNames() {
        val nm = rule.context.getSystemService(NotificationManager::class.java)
        val expected = mapOf(
            Notifications.CHANNEL_PROTECTION to Triple("Guardian Mode is on", "Shows that Guardian Mode is protecting this phone. Required while protection runs.", NotificationManager.IMPORTANCE_LOW),
            Notifications.CHANNEL_CARDS to Triple("Pause cards", "Full-screen cards that ask you to pause before sending money.", NotificationManager.IMPORTANCE_HIGH),
            Notifications.CHANNEL_REMINDERS to Triple("Reminders", "Medication and appointment reminders your family set up.", NotificationManager.IMPORTANCE_HIGH),
            Notifications.CHANNEL_FAMILY to Triple("From your family", "New photos and messages from your family.", NotificationManager.IMPORTANCE_DEFAULT),
        )
        assertThat(nm.notificationChannels.map { it.id }).containsExactlyElementsIn(expected.keys)
        for ((id, want) in expected) {
            val channel = nm.getNotificationChannel(id)!!
            assertWithMessage("$id name").that(channel.name.toString()).isEqualTo(want.first)
            assertWithMessage("$id description").that(channel.description).isEqualTo(want.second)
            assertWithMessage("$id importance").that(channel.importance).isEqualTo(want.third)
        }
    }
}
