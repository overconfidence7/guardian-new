package app.guardianmode

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.UiChecks.allText
import app.guardianmode.cloud.InvitePreview
import app.guardianmode.core.LockLevel
import app.guardianmode.core.Transparency
import app.guardianmode.data.HelperInfo
import app.guardianmode.protection.UnlockResult
import app.guardianmode.ui.cards.CardActions
import app.guardianmode.ui.cards.CardContent
import app.guardianmode.ui.cards.CardKind
import app.guardianmode.ui.cards.CardRequest
import app.guardianmode.ui.home.AllAppsScreen
import app.guardianmode.ui.home.AppEntry
import app.guardianmode.ui.home.HomeActions
import app.guardianmode.ui.home.HomeModel
import app.guardianmode.ui.home.HomeScreen
import app.guardianmode.ui.home.PhotosScreen
import app.guardianmode.ui.home.RemindersScreen
import app.guardianmode.ui.home.TileUi
import app.guardianmode.ui.lock.LockSettingsScreen
import app.guardianmode.ui.lock.UnlockScreen
import app.guardianmode.ui.onboarding.ConsentPages
import app.guardianmode.ui.onboarding.OnboardingActions
import app.guardianmode.ui.onboarding.OnboardingFlow
import app.guardianmode.ui.onboarding.PairingErrors
import app.guardianmode.ui.onboarding.Stage
import app.guardianmode.ui.theme.GuardianTheme
import app.guardianmode.ui.transparency.TransparencyActions
import app.guardianmode.ui.transparency.TransparencyScreen
import app.guardianmode.ui.transparency.TransparencyUi
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * qa/antigravity/cases/18-wording.md GM-COPY-003, the screen-by-screen read-through. Every
 * screen the parent sees is drawn as on the phone and its words read off the screen (not the
 * source, so text built from parts is read whole). Each screen gets a score: "rewrite" for the
 * case's hard rules (jargon, em dashes, exclamation marks, corporate filler, blaming the
 * parent, robot or lawyer words, leaked placeholders), "could be better" for a sentence
 * over [LONG_SENTENCE] words, "fine" otherwise. Words in quotation marks are Android's own
 * labels the parent is told to tap ("Set as default"), so they don't count as jargon.
 *
 * The table goes to build/reports/copy/read-through-android.md, which the daily run copies
 * into its results and the report prints; a "rewrite" fails the test with the screen, the
 * text and the problem. Suggested rewrites in Nate's voice are left to the daily review,
 * which reads the table.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h780dp-xhdpi")
class CopyReadThroughTest {

    @get:Rule val rule = createComposeRule()

    private class Screen(val name: String, val content: @Composable () -> Unit)

    data class Row(val screen: String, val score: String, val text: String, val problems: List<String>)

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

    private val onboarding = object : OnboardingActions {
        override fun start() = Unit
        override fun setupAlone() = Unit
        override fun onCodeChange(value: String) = Unit
        override fun scan() = Unit
        override fun onScanned(raw: String) = Unit
        override fun submitCode() = Unit
        override fun confirm() = Unit
        override fun decline() = Unit
        override fun turnOn() = Unit
        override fun requestNextMissing() = Unit
        override fun notNow() = Unit
        override fun nextPage() = Unit
        override fun finishSetup() = Unit
    }

    private val transparencyActions = object : TransparencyActions {
        override fun onToggle(key: String, enabled: Boolean) = Unit
        override fun onPauseHour() = Unit
        override fun onResume() = Unit
        override fun onRemoveHelper(helper: HelperInfo) = Unit
        override fun onStopUsing() = Unit
        override fun onBack() = Unit
    }

    private fun setup(name: String, stage: Stage, page: Int = 0, accepted: Boolean = false, code: String = "", error: String? = null) =
        Screen(name) {
            OnboardingFlow(
                stage = stage, code = code, preview = InvitePreview("The Parkers", "Margaret", "Sarah"),
                busy = false, error = error, page = ConsentPages.all[page], pageNumber = page + 1, pageCount = ConsentPages.all.size,
                accepted = accepted, refreshKey = 0, granted = { false }, actions = onboarding,
            )
        }

    private val screens: List<Screen> = buildList {
        add(setup("Setup: how will this phone be used", Stage.ROLE))
        add(setup("Setup: helping someone", Stage.HELPER))
        add(setup("Setup: welcome", Stage.WELCOME))
        add(setup("Setup: setup code", Stage.CODE, code = "K7P"))
        listOf(PairingErrors.NOT_FOUND, PairingErrors.EXPIRED, PairingErrors.OFFLINE, PairingErrors.OTHER).forEachIndexed { i, e ->
            add(setup("Setup: setup code, message ${i + 1}", Stage.CODE, code = "K7P2QX", error = e))
        }
        add(setup("Setup: scan the code (no camera)", Stage.SCAN))
        add(setup("Setup: helper confirmation", Stage.CONFIRM))
        ConsentPages.all.indices.forEach { i ->
            add(setup("Setup: ${ConsentPages.all[i].title}", Stage.CONSENT, page = i))
            add(setup("Setup: ${ConsentPages.all[i].title}, turned on", Stage.CONSENT, page = i, accepted = true))
        }
        add(setup("Setup: lock level", Stage.LOCK_LEVEL))
        add(setup("Setup: lock code", Stage.SET_CODE))
        add(setup("Setup: done", Stage.DONE))
        add(Screen("Home") { HomeScreen(HomeModel.build(Fixtures.state, Fixtures.now), Fixtures.now, home) })
        add(Screen("Home: a new helper asks") {
            val state = Fixtures.state.copy(helpers = Fixtures.state.helpers + HelperInfo("u3", "Rick", status = "pending"))
            HomeScreen(HomeModel.build(state, Fixtures.now), Fixtures.now, home)
        })
        add(Screen("Home: solo") { HomeScreen(HomeModel.build(UiChecks.soloState(), Fixtures.now), Fixtures.now, home) })
        add(Screen("All my apps") { AllAppsScreen(listOf(AppEntry("com.chase.sig.android", "Chase"), AppEntry("com.google.android.gm", "Gmail")), {}, {}, {}) })
        add(Screen("Family photos (none yet)") { PhotosScreen(emptyList(), Fixtures.now, onBack = {}, onAdd = {}) })
        add(Screen("Today's reminders (none left)") { RemindersScreen(emptyList(), emptySet(), onBack = {}) })
        add(Screen("Pause card") { CardContent(Fixtures.pause, Fixtures.config, card) })
        add(Screen("Pause card during a call") { CardContent(Fixtures.pauseDuringCall, Fixtures.config, card) })
        add(Screen("Remote-control card") { CardContent(Fixtures.remote, Fixtures.config, card) })
        add(Screen("Safe-word card") { CardContent(Fixtures.safeWord, Fixtures.config, card) })
        add(Screen("Reminder card") { CardContent(Fixtures.reminder, Fixtures.config, card) })
        add(Screen("Locked card") {
            CardContent(CardRequest(kind = CardKind.LOCKED, packageName = "com.android.settings", appLabel = "Settings"), Fixtures.config, card)
        })
        LockLevel.entries.forEach { level ->
            add(Screen("Lock settings: ${level.name.lowercase()}") {
                LockSettingsScreen(level, hasCode = true, onLevel = {}, onSetCode = {}, onLockNow = {}, onBack = {})
            })
        }
        add(Screen("Unlock") { UnlockScreen(tryUnlock = { UnlockResult.Wrong }, onUnlocked = {}, onBack = {}) })
        add(Screen("What Guardian does (linked)") {
            TransparencyScreen(
                TransparencyUi(
                    items = Transparency.items(Fixtures.config), helpers = Fixtures.state.helpers, shared = Fixtures.state.sharedEvents,
                    changes = emptyList(), paused = false, pausedUntil = null, paired = true,
                ),
                transparencyActions, Fixtures.zone,
            )
        })
        add(Screen("What Guardian does (paused, solo)") {
            TransparencyScreen(
                TransparencyUi(
                    items = Transparency.items(Fixtures.config), helpers = emptyList(), shared = emptyList(),
                    changes = emptyList(), paused = true, pausedUntil = "10:41 AM", paired = false,
                ),
                transparencyActions, Fixtures.zone,
            )
        })
    }

    /** Checks one piece of text; the words in quotation marks are Android's own and are left out. */
    private fun problems(text: String): Pair<List<String>, List<String>> {
        val own = text.replace(Regex("\"[^\"]*\"|“[^”]*”"), "\"\"")
        val hard = HARD_RULES.mapNotNull { (what, pattern) -> pattern.find(own)?.let { "$what (\"${it.value}\")" } }
        val soft = Regex("[^.?]+[.?]?").findAll(own).map { it.value.trim() }
            .filter { s -> s.split(Regex("\\s+")).count { it.any(Char::isLetter) } > LONG_SENTENCE }
            .map { "long sentence (${it.split(Regex("\\s+")).size} words): \"${it.take(60)}...\"" }.toList()
        return hard to soft
    }

    @Test fun gm_copy_003_screenByScreenReadThrough() {
        var index by mutableIntStateOf(0)
        rule.setContent { GuardianTheme { screens[index].content() } }
        val rows = mutableListOf<Row>()
        screens.forEachIndexed { i, screen ->
            index = i
            rule.waitForIdle()
            val texts = rule.allText().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            assertWithMessage("${screen.name} shows some text").that(texts).isNotEmpty()
            texts.forEach { text ->
                val (hard, soft) = problems(text)
                if (hard.isNotEmpty() || soft.isNotEmpty()) {
                    rows += Row(screen.name, if (hard.isNotEmpty()) "rewrite" else "could be better", text, hard + soft)
                }
            }
            if (rows.none { it.screen == screen.name }) rows += Row(screen.name, "fine", texts.joinToString(" / ").take(160), emptyList())
        }
        write(rows)
        val rewrite = rows.filter { it.score == "rewrite" }
        assertWithMessage(
            "Parent-facing text to rewrite (GM-COPY-003):\n" + rewrite.joinToString("\n") { "${it.screen}: \"${it.text}\": ${it.problems.joinToString("; ")}" },
        ).that(rewrite).isEmpty()
    }

    private fun write(rows: List<Row>) {
        fun cell(s: String) = s.replace("|", "/").replace("\n", " ")
        val screensRead = rows.map { it.screen }.distinct().size
        val table = buildString {
            appendLine("$screensRead screens read: ${rows.count { it.score == "fine" }} fine, ${rows.filter { it.score == "could be better" }.map { it.screen }.distinct().size} could be better, ${rows.filter { it.score == "rewrite" }.map { it.screen }.distinct().size} to rewrite.")
            appendLine()
            appendLine("| Screen | Score | Current text | Problem |")
            appendLine("|---|---|---|---|")
            rows.forEach { appendLine("| ${cell(it.screen)} | ${it.score} | ${cell(it.text)} | ${cell(it.problems.joinToString("; ").ifEmpty { "-" })} |") }
        }
        println(table)
        File("build/reports/copy").apply { mkdirs() }.resolve("read-through-android.md").writeText(table)
    }

    private companion object {
        const val LONG_SENTENCE = 30
        val HARD_RULES: List<Pair<String, Regex>> = listOf(
            "jargon" to Regex("(?i)\\b(overlay|roles?|optimi[sz](e|ed|ation|ations)|default|restricted|permissions?|toggle|enabled?|disabled?|configur\\w*|sync(ed|ing)?|launcher|password|passcode)\\b"),
            "jargon" to Regex("\\bPIN\\b"),
            "em dash" to Regex("[—–]"),
            "exclamation mark" to Regex("!"),
            "corporate filler" to Regex("(?i)\\b(seamless\\w*|empower\\w*|ensure|leverage|utili[sz]e\\w*|robust|effortless\\w*|please note|kindly)\\b"),
            "blames the parent" to Regex("(?i)\\b(you failed|you forgot|your fault|you entered|invalid|incorrect|illegal|errors?)\\b"),
            "placeholder or code" to Regex("(?i)\\b(null|undefined|exception)\\b|%[sd]|[{}]"),
            "sounds like a lawyer" to Regex("(?i)\\b(hereby|pursuant|in accordance with|the user|terms and conditions|aforementioned)\\b"),
        )
    }
}
