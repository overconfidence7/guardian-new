package app.guardianmode

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.ui.MainActivity
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/**
 * qa/antigravity/cases/16-robustness.md GM-ROB-015: the home screen's Messages button with the
 * stock Messages app disabled, a third-party texting app as the default, and none at all.
 * Android here only knows the apps each test registers, and an intent nothing answers fails as
 * it does on a phone (ActivityNotFoundException).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class MessagesTileTest {

    @get:Rule val rule = createEmptyComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<GuardianApp>()

    @Before fun soloHome() = runBlocking {
        val written = app.container.store.update { UiChecks.soloState() }
        app.container.store.state.first { it == written }
        Unit
    }

    private fun answeredBy(intent: Intent, packageName: String) {
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
                name = "$packageName.Main"
                applicationInfo = ApplicationInfo().apply { this.packageName = packageName }
            }
        }
        @Suppress("DEPRECATION")
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, info)
    }

    private val messagingApp = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)
    private val newText = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:"))

    /** Taps Messages on the home screen and returns what was started, if anything. */
    private fun tapMessages(): Intent? {
        ShadowToast.reset()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            var started: Intent? = null
            scenario.onActivity { activity ->
                // Drop whatever opening home started, and make unanswered intents fail.
                generateSequence { shadowOf(activity).nextStartedActivity }.toList()
                shadowOf(activity.application).checkActivities(true)
            }
            rule.onNode(hasContentDescription("Messages") and hasClickAction()).performScrollTo().performClick()
            rule.waitForIdle()
            scenario.onActivity { started = shadowOf(it).nextStartedActivity }
            return started
        }
    }

    @Test fun gm_rob_015_messagesOpensTheTextingApp() {
        answeredBy(messagingApp, "com.google.android.apps.messaging")
        val started = tapMessages()
        assertThat(started?.action).isEqualTo(Intent.ACTION_MAIN)
        assertThat(started?.categories).contains(Intent.CATEGORY_APP_MESSAGING)
        assertThat(ShadowToast.getTextOfLatestToast()).isNull()
    }

    /** Stock Messages disabled, a texting app that only takes "new text" is the default: that opens. */
    @Test fun gm_rob_015_withoutAMessagingAppItFallsBackToANewText() {
        answeredBy(newText, "org.example.sms")
        val started = tapMessages()
        assertThat(started?.action).isEqualTo(Intent.ACTION_SENDTO)
        assertThat(started?.data).isEqualTo(Uri.parse("smsto:"))
        assertThat(ShadowToast.getTextOfLatestToast()).isNull()
    }

    /** No texting app at all: no crash, and the parent is told why nothing opened. */
    @Test fun gm_rob_015_noTextingAppSaysSoInsteadOfADeadTap() {
        val started = tapMessages()
        assertWithMessage("nothing to open").that(started).isNull()
        assertThat(ShadowToast.getTextOfLatestToast()).isEqualTo("There's no app on this phone to open Messages.")
        assertThat(MainActivity.noAppMessage("Messages")).isEqualTo("There's no app on this phone to open Messages.")
    }
}
