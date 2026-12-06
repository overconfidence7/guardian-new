package app.guardianmode

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.cloud.CloudSync
import app.guardianmode.core.EventType
import app.guardianmode.core.GuardianEvent
import app.guardianmode.core.Reminder
import app.guardianmode.core.ReminderSchedule
import app.guardianmode.data.LocalState
import app.guardianmode.data.PhotoImporter
import app.guardianmode.data.PhotoItem
import app.guardianmode.ui.help.HelpActivity
import app.guardianmode.ui.home.HomeModel
import app.guardianmode.ui.home.PhotosScreen
import app.guardianmode.ui.home.RemindersScreen
import app.guardianmode.ui.theme.GuardianTheme
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** Help (12-help-and-reminders.md), photos (05-photos.md) and the reminders list. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class HelpPhotosRemindersTest {

    @get:Rule val rule = createEmptyComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val app get() = ApplicationProvider.getApplicationContext<GuardianApp>()

    // Waits until store.current shows the write too: it follows the store's flow and can trail
    // a finished update (gm_help_005 failed on the 11-26 daily run comparing against it).
    private fun withState(state: LocalState): LocalState = runBlocking {
        val written = app.container.store.update { state }
        app.container.store.state.first { it == written }
        written
    }

    private fun openHelp(state: LocalState): ActivityScenario<HelpActivity> {
        withState(state)
        return ActivityScenario.launch(HelpActivity::class.java).also { rule.waitForIdle() }
    }

    /** S-07: a solo parent who taps Help must find something on the page that helps. */
    @Test fun gm_help_001_soloHelpIsNotADeadEnd() {
        openHelp(UiChecks.soloState()).use {
            rule.onNodeWithText("Ask your family for help").assertExists()
            val buttons = rule.onAllNodes(hasClickAction()).fetchSemanticsNodes().map { UiChecks.label(it) }
            assertThat(buttons.filterNot { it == "Back" || it == "Go back" }).isNotEmpty()
        }
    }

    @Test fun gm_help_002_familyButNotLinkedOffersACall() {
        openHelp(UiChecks.familyState()).use { scenario ->
            rule.onNodeWithText("Ask Sarah for help").assertExists()
            rule.onNodeWithText("You can call Sarah for help.").assertExists()
            rule.onNodeWithText("Take a picture of my screen").assertDoesNotExist()
            rule.onNode(hasText("Call Sarah") and hasClickAction()).performClick()
            scenario.onActivity { activity ->
                val started: Intent = shadowOf(activity).nextStartedActivity
                assertThat(started.action).isAnyOf(Intent.ACTION_CALL, Intent.ACTION_DIAL)
                assertThat(started.data).isEqualTo(Uri.fromParts("tel", "+1 555 010 1111", null))
            }
        }
    }

    @Test fun gm_help_003_linkedPhoneOffersTheScreenshot() {
        openHelp(Fixtures.state).use {
            rule.onNodeWithText("Ask Sarah for help").assertExists()
            rule.onNodeWithText("We'll take a picture of your screen so Sarah can see what's confusing. You'll see the picture before it's sent.").assertExists()
            rule.onNodeWithText("Take a picture of my screen").assertExists()
            rule.onNodeWithText("Call Sarah").assertExists()
        }
    }

    /**
     * "Don't send" on the preview: the picture is deleted from cache/help, nothing is
     * recorded or queued for the family (no HELP_REQUESTED, the outbox unchanged), and the
     * page closes. Nothing can be uploaded: only "Send to Sarah" calls the upload, and an
     * upload without its HELP_REQUESTED event never happens (HelpActivity.send).
     */
    @Test fun gm_help_005_dontSendDeletesThePictureAndSendsNothing() {
        val before = withState(Fixtures.state)
        val dir = File(app.cacheDir, "help").apply { mkdirs() }
        val picture = File(dir, "gm-help-005.jpg")
        picture.outputStream().use { Bitmap.createBitmap(108, 234, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 82, it) }

        ActivityScenario.launch<HelpActivity>(HelpActivity.previewIntent(app, picture.absolutePath)).use { scenario ->
            rule.waitForIdle()
            rule.onNodeWithText("Send this to Sarah?").assertExists()
            rule.onNodeWithText("Send to Sarah").assertExists()
            rule.onNode(hasText("Don't send") and hasClickAction()).performClick()
            rule.waitForIdle()
            assertThat(picture.exists()).isFalse()
            assertThat(dir.listFiles().orEmpty().toList()).isEmpty()
            rule.onNodeWithText("Sending...").assertDoesNotExist()
            rule.onNodeWithText("Sent").assertDoesNotExist()
            scenario.onActivity { assertWithMessage("the preview closes").that(it.isFinishing).isTrue() }
        }
        val after = runBlocking { app.container.store.update { it } }
        assertThat((after.sharedEvents + after.outbox).map { it.type }).doesNotContain(EventType.HELP_REQUESTED)
        assertThat(after.outbox).isEqualTo(before.outbox)
        assertThat(after.sharedEvents).isEqualTo(before.sharedEvents)
    }

    private fun pictureInHelpDir(name: String): File {
        val dir = File(app.cacheDir, "help").apply { mkdirs() }
        return File(dir, name).also { f ->
            f.outputStream().use { Bitmap.createBitmap(108, 234, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 82, it) }
        }
    }

    private fun helpRequests(): List<GuardianEvent> =
        runBlocking { app.container.store.update { it } }.sharedEvents.filter { it.type == EventType.HELP_REQUESTED }

    /** Lets the read on Dispatchers.IO finish and its result reach the main thread. */
    private fun settle() {
        repeat(20) {
            Thread.sleep(50)
            shadowOf(Looper.getMainLooper()).idle()
        }
        rule.waitForIdle()
    }

    /**
     * GM-HELP-007, with the upload failing as it does offline: "It didn't send" with the
     * case's words, "Try again" and "Call Sarah"; the picture is kept and nothing is recorded.
     * Then, back online, "Try again" sends it: "Sent", one HELP_REQUESTED with the note, and
     * the picture is gone. The real airplane-mode walk is HelpDeviceTest.gm_help_007_...
     */
    @Test fun gm_help_007_offlineSendSaysItDidntSendAndTryAgainWorks() {
        withState(UiChecks.familyState())
        val picture = pictureInHelpDir("gm-help-007.jpg")
        val uploads = mutableListOf<String>()
        var online = false
        app.container.cloud.helpUploadOverride = { bytes, id ->
            assertThat(bytes).isNotEmpty()
            uploads += id
            if (online) "families/fam/devices/dev/help/$id.jpg" else null
        }
        try {
            ActivityScenario.launch<HelpActivity>(HelpActivity.previewIntent(app, picture.absolutePath)).use { scenario ->
                rule.waitForIdle()
                rule.onNode(hasText("Is this real?") and hasClickAction()).performClick()
                rule.onNode(hasText("Send to Sarah") and hasClickAction()).performClick()
                settle()
                rule.onNodeWithText("It didn't send").assertExists()
                rule.onNodeWithText("The phone may not be connected to the internet. You can try again, or call instead.").assertExists()
                rule.onNode(hasText("Try again") and hasClickAction()).assertExists()
                rule.onNode(hasText("Call Sarah") and hasClickAction()).assertExists()
                rule.onNodeWithText("Sending...").assertDoesNotExist()
                assertWithMessage("the picture is kept for Try again").that(picture.exists()).isTrue()
                assertWithMessage("nothing recorded while it didn't send").that(helpRequests()).isEmpty()

                online = true
                rule.onNode(hasText("Try again") and hasClickAction()).performClick()
                settle()
                rule.onNodeWithText("Sent").assertExists()
                rule.onNodeWithText("Sarah will see your picture and your note.").assertExists()
                assertThat(uploads).hasSize(2)
                val sent = helpRequests()
                assertThat(sent).hasSize(1)
                assertThat(sent.single().data).containsExactly("path", "families/fam/devices/dev/help/${uploads.last()}.jpg", "note", "Is this real?")
                assertWithMessage("the picture is deleted once sent").that(picture.exists()).isFalse()
                scenario.onActivity { assertThat(it.isFinishing).isFalse() }
            }
        } finally {
            app.container.cloud.helpUploadOverride = null
        }
    }

    /**
     * GM-HELP-007: an upload that never answers (Firebase Storage keeps retrying for 10 minutes
     * by default) must not leave the parent on "Sending...": within CloudSync.HELP_SEND_LIMIT_MS
     * of the phone's clock the page says it didn't send, and the upload is cancelled.
     */
    @Test fun gm_help_007_sendingEndsWhenTheUploadNeverAnswers() {
        withState(UiChecks.familyState())
        val picture = pictureInHelpDir("gm-help-007-hang.jpg")
        var cancelled = false
        app.container.cloud.helpUploadOverride = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        try {
            ActivityScenario.launch<HelpActivity>(HelpActivity.previewIntent(app, picture.absolutePath)).use {
                rule.waitForIdle()
                rule.onNode(hasText("Send to Sarah") and hasClickAction()).performClick()
                settle()
                rule.onNodeWithText("Sending...").assertExists()
                var waited = 0L
                while (waited < CloudSync.HELP_SEND_LIMIT_MS + 5_000 && rule.onAllNodesWithText("It didn't send").fetchSemanticsNodes().isEmpty()) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
                    waited += 1_000
                    settle()
                }
                assertWithMessage("\"It didn't send\" after ${waited / 1000} s of a silent upload (limit ${CloudSync.HELP_SEND_LIMIT_MS / 1000} s)")
                    .that(rule.onAllNodesWithText("It didn't send").fetchSemanticsNodes()).isNotEmpty()
                rule.onNodeWithText("Sending...").assertDoesNotExist()
                rule.onNode(hasText("Try again") and hasClickAction()).assertExists()
                assertWithMessage("the upload was cancelled").that(cancelled).isTrue()
                assertThat(picture.exists()).isTrue()
                assertThat(helpRequests()).isEmpty()
            }
        } finally {
            app.container.cloud.helpUploadOverride = null
        }
    }
}

/** Composable-only parts of 05-photos.md and the reminders list in 12-help-and-reminders.md. */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class PhotosAndRemindersScreenTest {

    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val now = Fixtures.now

    @Test fun gm_photo_001_emptyFamilyPhotosPage() {
        var added = 0
        rule.setContent { GuardianTheme { PhotosScreen(emptyList(), now, onBack = {}, onAdd = { added++ }) } }
        rule.onNodeWithText("Family photos").assertExists()
        rule.onNodeWithText("When your family sends photos, you'll find them here.").assertExists()
        rule.onNodeWithText("You can also tap Share in Google Photos, Amazon Photos or your gallery and pick \"Add to photo card\".").assertExists()
        rule.onNode(hasText("Add photos from this phone") and hasClickAction()).performClick()
        assertThat(added).isEqualTo(1)
    }

    @Test fun gm_photo_008_onlyLocalPhotosCanBeRemoved() {
        val local = PhotoItem("${PhotoImporter.LOCAL_PREFIX}1", "file:///x.jpg", "", createdAt = now.toInstant().toEpochMilli())
        val family = PhotoItem("fam1", "file:///nonexistent/p.jpg", "Sarah", createdAt = now.minusHours(1).toInstant().toEpochMilli())
        val removed = mutableListOf<String>()
        rule.setContent { GuardianTheme { PhotosScreen(listOf(family, local), now, onBack = {}, onAdd = {}, onRemove = { removed += it.id }) } }
        rule.onNodeWithText("Remove this photo").performClick()
        assertThat(removed).containsExactly(local.id)
    }

    @Test fun gm_photo_011_photoCardWording() {
        val today = PhotoItem("p", "u", "", createdAt = now.minusHours(1).toInstant().toEpochMilli())
        assertThat(HomeModel.photoTitle(today, now)).isEqualTo("Today")
        assertThat(HomeModel.photoTitle(today.copy(fromName = "Sarah"), now)).isEqualTo("Today from Sarah")
        assertThat(HomeModel.photoTitle(today.copy(createdAt = now.minusDays(1).toInstant().toEpochMilli()), now)).isEqualTo("Yesterday")
        assertThat(HomeModel.photoTitle(today.copy(createdAt = now.minusDays(3).toInstant().toEpochMilli()), now)).isEqualTo("Tuesday")
    }

    @Test fun gm_help_026_todaysRemindersInTimeOrderWithDoneMarked() {
        val reminders = listOf(
            Reminder("b", "Evening pill", times = listOf("20:00")),
            Reminder("a", "Morning pill", times = listOf("08:00", "13:00")),
            Reminder("w", "Weekday walk", times = listOf("10:00"), daysOfWeek = setOf(1, 2, 3, 4, 5)),
            Reminder("s", "Sunday call", times = listOf("11:00"), daysOfWeek = setOf(7)),
            Reminder("d", "Dentist", times = listOf("15:00"), date = "2026-10-16"),
            Reminder("o", "Other day", times = listOf("16:00"), date = "2026-10-17"),
        )
        val start = now.toLocalDate().atStartOfDay(now.zone)
        val today = ReminderSchedule.upcomingToday(reminders, start)
        assertThat(today.map { it.reminder.title })
            .containsExactly("Morning pill", "Weekday walk", "Morning pill", "Dentist", "Evening pill").inOrder()
        val doneKey = "a@${today.first().at.toInstant().toEpochMilli()}"
        rule.setContent { GuardianTheme { RemindersScreen(today, setOf(doneKey), onBack = {}) } }
        rule.onNodeWithText("Today's reminders").assertExists()
        rule.onAllNodesWithContentDescription("Done").fetchSemanticsNodes().let { assertThat(it).hasSize(1) }
        rule.onNodeWithText("Sunday call").assertDoesNotExist()
    }

    @Test fun gm_help_026_nothingElseToday() {
        rule.setContent { GuardianTheme { RemindersScreen(emptyList(), emptySet(), onBack = {}) } }
        rule.onNodeWithText("Nothing else today.").assertExists()
    }
}
