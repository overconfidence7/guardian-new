package app.guardianmode.device

import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import app.guardianmode.core.EventType
import app.guardianmode.data.Pairing
import app.guardianmode.protection.Notifications
import app.guardianmode.support.DeviceFixtures
import app.guardianmode.support.DeviceRule
import app.guardianmode.ui.help.HelpActivity
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.regex.Pattern

/**
 * The "Help me" half of qa/antigravity/cases/12-help-and-reminders.md that needs Android's own
 * screen-capture consent dialog. The phone is linked to a family (a pairing in the saved state;
 * no Firebase is reached, since nothing here sends), which is what offers "Take a picture of my
 * screen". "Don't send" on the preview is gm_help_005 in HelpPhotosRemindersTest (JVM).
 */
@RunWith(AndroidJUnit4::class)
class HelpDeviceTest {
    @get:Rule val rule = DeviceRule()

    private val helpDir get() = File(rule.context.cacheDir, "help")
    private val takePicture = "Take a picture of my screen"

    /** Android's dialog: a Cancel button that isn't Guardian's (System UI shows it on every level). */
    private val androidsCancel = By.text(Pattern.compile("cancel", Pattern.CASE_INSENSITIVE))

    private fun openHelp() {
        rule.context.startActivity(Intent(rule.context, HelpActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertWithMessage("Help opens on \"Ask Sarah for help\"").that(rule.waitText("Ask Sarah for help")).isTrue()
    }

    /**
     * Android's record of ScreenCaptureService, or null when it has none. The consent's Cancel
     * never starts the service (HelpActivity starts it only on RESULT_OK), yet API 33 runs on
     * 12-12, 12-17 and 12-31 saw a record right after Cancel, with Help still in front and
     * no preview. The failure message only said "no screen capture running", so the record's
     * own lines (start reason, foreground, who started it, how long ago) are kept for it.
     */
    private fun captureServiceRecord(): String? {
        val lines = rule.shell("dumpsys activity services ${rule.pkg}/app.guardianmode.ui.help.ScreenCaptureService").lines().map { it.trim() }
        val start = lines.indexOfFirst { it.contains("ServiceRecord") }
        return if (start < 0) null else lines.drop(start).filter { it.isNotEmpty() }.take(16).joinToString(" | ").take(1200)
    }

    private fun helpNotifications() = rule.context.getSystemService(NotificationManager::class.java)
        .activeNotifications.filter { it.id == Notifications.ID_HELP_READY }

    /** Taps "Take a picture of my screen", checks Android asks, and cancels; returns what the dialog said. */
    private fun askAndCancel(which: String): String {
        rule.tap(takePicture)
        val asked = rule.waitUntil(15_000) { rule.topPackage() != rule.pkg && rule.has(androidsCancel) }
        val words = rule.screenSummary()
        Log.i(TAG, "GM-HELP-004 $which: Android's dialog in ${rule.topPackage()}: ${words.take(600)}")
        assertWithMessage("$which: Android's screen-capture dialog shows (top=${rule.topPackage()}; on screen: ${words.take(400)})")
            .that(asked).isTrue()
        assertWithMessage("$which: the dialog is Android's, not Guardian's").that(rule.topPackage()).isNotEqualTo(rule.pkg)
        rule.tapOn(androidsCancel)
        assertWithMessage("$which: Cancel goes back to Guardian's Help page").that(rule.waitText(takePicture)).isTrue()
        return words
    }

    /** Cancelling changed nothing: no capture running, no picture, no preview, nothing recorded or queued. */
    private fun assertNothingHappened(which: String, eventsBefore: Int, outboxBefore: Int) {
        assertWithMessage("$which: no \"Send this to\" preview").that(rule.staysAway(By.textStartsWith("Send this to"), 3_000)).isTrue()
        val record = captureServiceRecord()
        assertWithMessage("$which: no screen capture running (Android's service list: $record; notifications: ${rule.context.getSystemService(NotificationManager::class.java).activeNotifications.map { it.id }})")
            .that(record).isNull()
        assertWithMessage("$which: no picture in cache/help").that(helpDir.listFiles().orEmpty().map { it.name }).isEmpty()
        assertWithMessage("$which: no \"Your picture is ready\"").that(helpNotifications()).isEmpty()
        assertWithMessage("$which: nothing recorded").that(rule.events(EventType.HELP_REQUESTED)).isEmpty()
        assertWithMessage("$which: shared events unchanged").that(rule.state.sharedEvents).hasSize(eventsBefore)
        assertWithMessage("$which: nothing queued to send").that(rule.state.outbox).hasSize(outboxBefore)
    }

    /**
     * GM-HELP-004: a second Help, later, shows Android's consent dialog again (Guardian never
     * keeps a capture grant), and cancelling it changes nothing and sends nothing.
     */
    @Test fun gm_help_004_androidAsksEveryTimeAndCancelChangesNothing() {
        rule.setState(DeviceFixtures.familyState.copy(pairing = Pairing("fam", "dev", "Sarah")))
        helpDir.deleteRecursively()
        val events = rule.state.sharedEvents.size
        val outbox = rule.state.outbox.size

        openHelp()
        val first = askAndCancel("first Help")
        assertNothingHappened("first Help", events, outbox)
        rule.back()
        assertWithMessage("Back leaves Help").that(rule.waitGone(By.text(takePicture))).isTrue()

        // "Minutes later": long enough that a kept grant would have been used.
        Thread.sleep(LATER_MS)
        openHelp()
        val second = askAndCancel("second Help")
        assertNothingHappened("second Help", events, outbox)
        Log.i(TAG, "GM-HELP-004 same dialog both times: ${first == second}")
    }

    /** A picture where ScreenCaptureService leaves one, as if the parent had just taken it. */
    private fun pictureInHelpDir(): File {
        helpDir.deleteRecursively()
        helpDir.mkdirs()
        return File(helpDir, "gm-help-007.jpg").also { f ->
            f.outputStream().use { Bitmap.createBitmap(540, 1170, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(230, 240, 236)) }.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        }
    }

    private val didntSend = "It didn't send"
    private val sending = "Sending..."

    /**
     * GM-HELP-007: in airplane mode (Wi-Fi and data off on Android 10, where the shell can't
     * switch airplane mode), "Send to Sarah" on the preview says "It didn't send" with the
     * case's words, "Try again" and "Call Sarah", and says it soon: not after Storage's
     * 10-minute retry (the time is logged). The picture is kept and nothing is recorded. Back
     * online, "Try again" tries again and comes back with an answer. This build has no Firebase
     * to reach (the device job runs no emulators), so the answer is "It didn't send" again;
     * that the retry sends when the upload works is HelpPhotosRemindersTest.gm_help_007_...
     */
    @Test fun gm_help_007_offlineSendSaysItDidntSendSoonAndTryAgainAnswers() {
        rule.setState(DeviceFixtures.familyState.copy(pairing = Pairing("fam", "dev", "Sarah")))
        val picture = pictureInHelpDir()
        rule.setOffline(true, airplane = true)
        assertWithMessage("the phone is offline (${rule.networkSummary()})").that(rule.waitUntil(20_000) { !rule.hasNetwork() }).isTrue()

        rule.context.startActivity(HelpActivity.previewIntent(rule.context, picture.absolutePath))
        assertWithMessage("the preview opens").that(rule.waitText("Send this to Sarah?")).isTrue()
        rule.tapOn(By.text("Send to Sarah"))
        val tapped = System.currentTimeMillis()
        val took = rule.timeUntil(By.text(didntSend), SEND_BAR_MS + 15_000, tapped)
        Log.i(TAG, "GM-HELP-007 offline send: \"$didntSend\" after ${took ?: "never (still ${if (rule.has(sending)) "sending" else "?"})"} ms")
        assertWithMessage("\"$didntSend\" within ${(SEND_BAR_MS + 15_000) / 1000} s of Send in airplane mode (on screen: ${rule.screenSummary().take(300)})")
            .that(took).isNotNull()
        assertWithMessage("time to \"$didntSend\" (ms)").that(took).isAtMost(SEND_BAR_MS)
        assertThat(rule.seen(By.text("The phone may not be connected to the internet. You can try again, or call instead."))).isTrue()
        assertThat(rule.seen(By.text("Try again"))).isTrue()
        assertThat(rule.seen(By.text("Call Sarah"))).isTrue()
        assertWithMessage("the picture is kept for Try again").that(picture.exists()).isTrue()
        assertWithMessage("nothing recorded while it didn't send").that(rule.events(EventType.HELP_REQUESTED)).isEmpty()

        rule.setOffline(false)
        rule.tapOn(By.text("Try again"))
        val retried = System.currentTimeMillis()
        // Either answer counts, as long as one comes: "Sending..." must not stay up.
        val answered = rule.waitUntil(SEND_BAR_MS + 15_000) {
            rule.has(By.text("Sent")) || (System.currentTimeMillis() - retried > 1_500 && rule.has(By.text(didntSend)) && !rule.has(sending))
        }
        Log.i(TAG, "GM-HELP-007 Try again online: ${if (rule.has(By.text("Sent"))) "Sent" else if (rule.has(By.text(didntSend))) didntSend else "no answer"} after ${System.currentTimeMillis() - retried} ms")
        assertWithMessage("Try again comes back with an answer, not \"$sending\" (on screen: ${rule.screenSummary().take(300)})").that(answered).isTrue()
        if (rule.has(By.text(didntSend))) assertThat(picture.exists()).isTrue()
    }

    private companion object {
        const val TAG = "HelpDeviceTest"
        const val LATER_MS = 70_000L
        /** CloudSync.HELP_SEND_LIMIT_MS plus room for the emulator. */
        const val SEND_BAR_MS = 40_000L
    }
}
