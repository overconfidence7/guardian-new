package app.guardianmode

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.core.ThemePreference
import app.guardianmode.ui.cards.CardKind
import app.guardianmode.ui.cards.CardRequest
import app.guardianmode.ui.cards.GuardianCardActivity
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * qa/antigravity/cases/16-robustness.md GM-ROB-008: the system theme switches while a pause card
 * is up. The card's activity doesn't handle uiMode itself, so Android recreates it, as
 * `scenario.recreate()` does here; it must come back with the same card in the right colors.
 * Guardian's own LIGHT or DARK setting wins over the system; SYSTEM follows it.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-notnight-xhdpi")
class ThemeSwitchTest {

    @get:Rule val rule = createEmptyComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<GuardianApp>()

    private fun withTheme(theme: ThemePreference) = runBlocking {
        val state = UiChecks.soloState().let { s ->
            s.copy(config = s.config.copy(display = s.config.display.copy(theme = theme)))
        }
        val written = app.container.store.update { state }
        app.container.store.state.first { it == written }
    }

    /** The card's background at its left edge, inside the gutter where nothing else is drawn. */
    private fun cardIsDark(): Boolean {
        rule.waitForIdle()
        rule.onNodeWithText("Hold on a minute.").assertExists()
        rule.onNodeWithText("I'm fine, continue").assertExists()
        val pixels = rule.onRoot().captureToImage().toPixelMap()
        val luminance = pixels[3, pixels.height / 2].luminance()
        assertWithMessage("card background luminance $luminance is clearly light or dark").that(luminance < 0.3f || luminance > 0.7f).isTrue()
        return luminance < 0.3f
    }

    private fun systemNight(on: Boolean, scenario: ActivityScenario<GuardianCardActivity>) {
        RuntimeEnvironment.setQualifiers(if (on) "+night" else "+notnight")
        scenario.recreate()
    }

    private fun openPauseCard(): ActivityScenario<GuardianCardActivity> =
        ActivityScenario.launch<GuardianCardActivity>(
            GuardianCardActivity.intent(app, CardRequest(CardKind.PAUSE, "com.chase.sig.android", "Chase", duringCall = true)),
        ).also { rule.waitForIdle() }

    @Test fun gm_rob_008_systemSettingFollowsTheSystemThemeWhileTheCardIsUp() {
        withTheme(ThemePreference.SYSTEM)
        openPauseCard().use { scenario ->
            assertWithMessage("light system, card dark").that(cardIsDark()).isFalse()
            systemNight(true, scenario)
            assertWithMessage("dark system, card dark").that(cardIsDark()).isTrue()
            systemNight(false, scenario)
            assertWithMessage("light again, card dark").that(cardIsDark()).isFalse()
        }
    }

    @Test fun gm_rob_008_guardiansOwnLightOrDarkWinsOverTheSystem() {
        for ((theme, dark) in listOf(ThemePreference.LIGHT to false, ThemePreference.DARK to true)) {
            RuntimeEnvironment.setQualifiers("+notnight")
            withTheme(theme)
            openPauseCard().use { scenario ->
                assertWithMessage("$theme, light system").that(cardIsDark()).isEqualTo(dark)
                systemNight(true, scenario)
                assertWithMessage("$theme, dark system").that(cardIsDark()).isEqualTo(dark)
            }
        }
    }
}
