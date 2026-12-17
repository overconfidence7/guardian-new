package app.guardianmode

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.UiChecks.allText
import app.guardianmode.core.AppCategory
import app.guardianmode.ui.cards.CardActions
import app.guardianmode.ui.cards.CardContent
import app.guardianmode.ui.cards.CardKind
import app.guardianmode.ui.cards.CardRequest
import app.guardianmode.ui.theme.GuardianTheme
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * qa/antigravity/cases/18-wording.md GM-COPY-004: the example copy in docs/SPEC.md (F4's pause
 * card, F5's remote-control warning) next to what the app's cards really say. The difference
 * itself isn't a bug: the test prints both side by side for the report, keeps the buttons the
 * spec names, keeps the spec's meaning, and fails when either side changes so the notes in the
 * case get looked at again.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class SpecCopyTest {

    @get:Rule val rule = createComposeRule()

    private val actions = object : CardActions {
        override fun callFamily(phone: String) = Unit
        override fun continueAnyway() = Unit
        override fun goHome() = Unit
        override fun removeApp() = Unit
        override fun reminderDone() = Unit
        override fun snooze() = Unit
        override fun dismiss() = Unit
    }

    private val spec = File("../../docs/SPEC.md").readText()

    /** The text of one feature's paragraph, from its "**★ F4." heading to the next feature. */
    private fun feature(number: Int): String {
        val start = spec.indexOf("**★ F$number.")
        assertWithMessage("docs/SPEC.md has no F$number").that(start).isAtLeast(0)
        val end = spec.indexOf("**★ F${number + 1}.", start).takeIf { it > 0 } ?: spec.length
        return spec.substring(start, end)
    }

    /** F4's quoted card, one line per line of the card, with the Markdown and button notes taken off. */
    private fun specPauseCard(): List<String> =
        feature(4).lines().filter { it.startsWith("> ") }.map { line ->
            line.removePrefix("> ").replace("**", "").replace(Regex("""^\[ (.*) ]( \(.*\))?$"""), "$1").trim()
        }

    /** F5's warning sentence and the three buttons it names. */
    private fun specRemoteWarning(): List<String> {
        val f5 = feature(5)
        val warning = Regex("""\("(.+?)"\)""").find(f5)!!.groupValues[1]
        val buttons = Regex("""with "([^"]+)", "([^"]+)" \(opens the uninstall dialog\) and "([^"]+)"""").find(f5)!!.groupValues.drop(1)
        return listOf(warning) + buttons
    }

    private fun appText(request: CardRequest): List<String> {
        rule.setContent { GuardianTheme { CardContent(request, Fixtures.config, actions) } }
        rule.waitForIdle()
        return rule.allText().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    /** Spec lines the app doesn't show word for word, printed beside everything the app shows. */
    private fun compare(name: String, spec: List<String>, app: List<String>): Set<String> {
        val missing = spec.filterNot { it in app }.toSet()
        println("GM-COPY-004 $name\n  spec: ${spec.joinToString(" | ")}\n  app:  ${app.joinToString(" | ")}\n  spec lines the app words differently: ${missing.joinToString(" | ")}")
        return missing
    }

    @Test fun gm_copy_004_pauseCardSpecCopyVsApp() {
        val spec = specPauseCard()
        assertThat(spec).hasSize(5)
        val app = appText(CardRequest(CardKind.PAUSE, "com.chase.sig.android", "Chase", AppCategory.BANK, duringCall = false))

        // The buttons are the spec's, word for word.
        assertThat(app).containsAtLeast("Call Sarah first", "I'm fine, continue")
        // The rest says the same thing in the app's own words.
        assertThat(app).contains("Hold on a minute.")
        assertThat(app.any { it.startsWith("Did someone on the phone ask you to") }).isTrue()
        assertThat(app.any { it.startsWith("Real banks, police, Medicare") && "never ask you to" in it }).isTrue()

        assertWithMessage("The spec's pause card or the app's changed; update the notes in GM-COPY-004")
            .that(compare("pause card", spec, app))
            .containsExactly(
                "Let's pause for a moment.",
                "Did someone on the phone ask you to do this?",
                "Real banks, police and Medicare never ask you to move money, buy gift cards or send crypto.",
            )
    }

    @Test fun gm_copy_004_remoteControlWarningSpecCopyVsApp() {
        val spec = specRemoteWarning()
        assertThat(spec).hasSize(4)
        val app = appText(Fixtures.remote)

        assertThat(app).contains("Call Sarah")
        assertThat(app.any { it.startsWith("Real companies") && "never ask you to install" in it }).isTrue()
        assertThat(app.any { it.startsWith("If someone on the phone asked you to install it") }).isTrue()
        assertThat(app).containsAtLeast("Remove AnyDesk", "I trust this app")

        assertWithMessage("The spec's remote-control warning or the app's changed; update the notes in GM-COPY-004")
            .that(compare("remote-control warning", spec, app))
            .containsExactly(
                "Real companies never ask you to install this. If someone on the phone asked, hang up and call Sarah.",
                "Remove this app",
                "I trust this",
            )
    }
}
