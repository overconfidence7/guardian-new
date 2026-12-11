package app.guardianmode

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.ui.cards.CardActions
import app.guardianmode.ui.cards.CardContent
import app.guardianmode.ui.cards.CardKind
import app.guardianmode.ui.cards.CardRequest
import app.guardianmode.ui.home.HomeActions
import app.guardianmode.ui.home.HomeModel
import app.guardianmode.ui.home.HomeScreen
import app.guardianmode.ui.home.TileUi
import app.guardianmode.ui.theme.GuardianTheme
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * qa/antigravity/cases/15-accessibility.md GM-A11Y-006: a keyboard on the home screen and a
 * pause card. Tab goes through every button top to bottom, and the focused one is always on
 * the screen.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class KeyboardFocusTest {

    @get:Rule val rule = createComposeRule()

    private val home = object : HomeActions {
        override fun onTile(tile: TileUi) = Unit
        override fun onPhoto() = Unit
        override fun onShield() = Unit
        override fun onAllApps() = Unit
        override fun onReminders() = Unit
        override fun onHelperDecision(uid: String, approve: Boolean) = Unit
    }

    private val card = object : CardActions {
        override fun callFamily(phone: String) = Unit
        override fun continueAnyway() = Unit
        override fun goHome() = Unit
        override fun removeApp() = Unit
        override fun reminderDone() = Unit
        override fun snooze() = Unit
        override fun dismiss() = Unit
    }

    private fun name(node: SemanticsNode): String =
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")
            ?: node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }
            ?: "node ${node.id}"

    /**
     * Moves focus as Tab does (FocusDirection.Next, with the phone in keyboard input mode, where
     * buttons take focus) until it comes back round or [max] moves; returns what was focused, in
     * order. Robolectric's window never has input focus, so a Tab key event goes nowhere here.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun tabThrough(content: @Composable () -> Unit, max: Int = 30): List<String> {
        lateinit var focus: FocusManager
        lateinit var input: InputModeManager
        rule.setContent {
            focus = LocalFocusManager.current
            input = LocalInputModeManager.current
            GuardianTheme { content() }
        }
        rule.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        val visited = mutableListOf<String>()
        // Switching to keyboard mode can already focus the first button; that one counts first.
        repeat(max) { move ->
            if (move > 0 || rule.onAllNodes(isFocused()).fetchSemanticsNodes().isEmpty()) {
                rule.runOnIdle { focus.moveFocus(FocusDirection.Next) }
                rule.waitForIdle()
            }
            val focused = rule.onAllNodes(isFocused()).fetchSemanticsNodes()
            if (focused.isEmpty()) return@repeat
            val node = focused.first()
            val label = name(node)
            if (visited.isNotEmpty() && label == visited.first()) return visited
            val screen = rule.onRoot().fetchSemanticsNode().boundsInRoot
            val bounds = node.boundsInRoot
            assertWithMessage("\"$label\" is focused and on the screen ($bounds in $screen)")
                .that(bounds.bottom > screen.top && bounds.top < screen.bottom && bounds.height > 0f).isTrue()
            visited += label
        }
        return visited
    }

    /** [visited] holds every one of [expected], in that order. */
    private fun assertOrder(visited: List<String>, expected: List<String>) {
        val found = expected.map { want -> visited.indexOfFirst { it.contains(want) } }
        assertWithMessage("focus order $visited").that(found.none { it < 0 }).isTrue()
        assertWithMessage("focus order $visited").that(found).isInOrder()
    }

    @Test fun gm_a11y_006_tabGoesThroughTheHomeScreenTopToBottom() {
        val ui = HomeModel.build(UiChecks.soloState(), Fixtures.now)
        val visited = tabThrough({ HomeScreen(ui, Fixtures.now, home) })
        assertOrder(visited, listOf("What my family can see", "Phone", "Messages", "Camera", "Photos", "Reminders", "Help", "All my apps"))
    }

    @Test fun gm_a11y_006_tabGoesThroughThePauseCardButtonsInOrder() {
        val visited = tabThrough({
            CardContent(CardRequest(CardKind.PAUSE, "com.chase.sig.android", "Chase", duringCall = true), Fixtures.config, card)
        })
        assertOrder(visited, listOf("Call Sarah first", "I'm fine, continue", "Go to my home screen"))
        assertThat(visited.size).isAtMost(6)
    }
}
