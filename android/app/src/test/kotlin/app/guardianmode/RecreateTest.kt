package app.guardianmode

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.ui.MainActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * qa/antigravity/cases/16-robustness.md GM-ROB-002: Android takes the screen away (low memory,
 * "Don't keep activities") while the parent is in Settings, then rebuilds it. The page they were
 * on comes back, not the home screen. ActivityScenario.recreate() is that rebuild: the activity
 * is destroyed and made again from its saved state.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class RecreateTest {

    @get:Rule val rule = createEmptyComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<GuardianApp>()

    @Before fun soloHome() = runBlocking {
        val written = app.container.store.update { UiChecks.soloState() }
        app.container.store.state.first { it == written }
        Unit
    }

    private fun shown(text: String) = rule.onNode(hasText(text)).assertExists()

    @Test fun gm_rob_002_theFamilyPageComesBackAfterAndroidRebuildsTheScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            rule.onNode(hasContentDescription("What my family can see.", substring = true) and hasClickAction())
                .performClick()
            rule.waitForIdle()
            shown("What my family can see")
            scenario.recreate()
            rule.waitForIdle()
            shown("What my family can see")
        }
    }

    @Test fun gm_rob_002_photosComeBackAfterAndroidRebuildsTheScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            rule.onNode(hasContentDescription("Photos") and hasClickAction()).performScrollTo().performClick()
            rule.waitForIdle()
            shown("Family photos")
            scenario.recreate()
            rule.waitForIdle()
            shown("Family photos")
            // Not the home screen behind it: home's shield chip is gone.
            rule.onNode(hasContentDescription("What my family can see.", substring = true)).assertDoesNotExist()
        }
    }

    @Test fun gm_rob_002_homeStaysHomeAfterAndroidRebuildsTheScreen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            scenario.recreate()
            rule.waitForIdle()
            rule.onNode(hasContentDescription("What my family can see.", substring = true)).assertExists()
        }
    }
}
