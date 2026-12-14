package app.guardianmode.device

import android.telecom.TelecomManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import app.guardianmode.core.LockLevel
import app.guardianmode.support.DeviceFixtures
import app.guardianmode.support.DeviceFixtures.SARAH
import app.guardianmode.support.DeviceRule
import app.guardianmode.support.KnownBug
import app.guardianmode.support.StubApp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/**
 * qa/antigravity/cases/03-lock-levels-and-code.md on a device: the code screens inside
 * Guardian, and at Locked the code card that covers other apps (Settings reached many
 * ways, the package installer, stand-in apps) found on screen as the parent would see it.
 */
@RunWith(AndroidJUnit4::class)
class LockDeviceTest {
    @get:Rule val rule = DeviceRule()

    private val settings = rule.lockedCard("Settings")
    private val stopButton = By.text("Stop using Guardian Mode")

    private fun openAllApps() {
        rule.goHome()
        rule.scrollAndTap(By.text("All my apps"))
    }

    private fun startCovered(command: String, card: androidx.test.uiautomator.BySelector = settings, timeoutMs: Long = DeviceRule.TIMEOUT): Long? {
        val start = System.currentTimeMillis()
        rule.shell(command)
        return rule.timeUntil(card, timeoutMs, start).also { Log.i(TAG, "\"$command\": covered after ${it ?: "never"} ms") }
    }

    private fun backHome() {
        rule.back()
        rule.goHome()
    }

    @Test fun gm_lock_010_simpleLeavesThePhoneOpen() {
        rule.setLock(LockLevel.SIMPLE)
        openAllApps()
        assertThat(rule.waitText("Your family hasn't added any apps yet.")).isTrue()
        assertThat(rule.codeAsked(1_000)).isFalse()
        rule.scrollAndTap(By.text("Phone settings"))
        assertThat(rule.waitForPackage("com.android.settings")).isTrue()
        assertThat(rule.staysAway(rule.anyLockedCard, 3_000)).isTrue()

        rule.openTransparency()
        rule.scrollAndTap(By.desc("Pause before sending money"))
        assertThat(rule.waitUntil { !rule.state.config.protection.pauseTripwires.enabled }).isTrue()
        assertThat(rule.codeAsked(1_000)).isFalse()
    }

    @Test fun gm_lock_011_simpleStillGuardsTheLockAndLeaving() {
        rule.setLock(LockLevel.SIMPLE)
        rule.openTransparency()
        rule.scrollAndTap(By.text("Change the lock"))
        assertThat(rule.waitText("Enter the code")).isTrue()
        assertThat(rule.seen(By.text("This part of the phone needs the lock code."))).isTrue()
        rule.back()
        assertThat(rule.waitText("What my family can see")).isTrue()
        assertThat(rule.has(By.text("How locked down should this phone be?"))).isFalse() // back where we were, not on the lock page

        rule.scrollAndTap(stopButton)
        rule.tap("Stop")
        assertThat(rule.waitText("Enter the code")).isTrue()
        rule.back()
        assertThat(rule.waitText("What my family can see")).isTrue()
        assertThat(rule.state.onboardingDone).isTrue()
    }

    @Test fun gm_lock_020_gm_tran_010_guidedGuardsAppListSwitchesPauseAndLock() {
        rule.setLock(LockLevel.GUIDED)

        openAllApps()
        assertThat(rule.codeAsked()).isTrue()
        rule.enterCode()
        assertThat(rule.waitText("Your family hasn't added any apps yet.")).isTrue()
        rule.relock()

        rule.openTransparency()
        rule.scrollAndTap(By.desc("Pause before sending money"))
        assertThat(rule.codeAsked()).isTrue()
        assertThat(rule.state.config.protection.pauseTripwires.enabled).isTrue()
        rule.enterCode()
        assertThat(rule.waitUntil { !rule.state.config.protection.pauseTripwires.enabled }).isTrue()
        rule.relock()

        rule.openTransparency()
        rule.tap("Pause everything for 1 hour")
        assertThat(rule.codeAsked()).isTrue()
        rule.back() // Back from the code screen cancels
        assertThat(rule.waitText("What my family can see")).isTrue()
        assertThat(rule.state.isPaused(System.currentTimeMillis())).isFalse()
        rule.tap("Pause everything for 1 hour")
        assertThat(rule.codeAsked()).isTrue()
        rule.enterCode()
        assertThat(rule.waitUntil { rule.state.isPaused(System.currentTimeMillis()) }).isTrue()
        rule.updateState { it.copy(pausedUntil = 0) }
        rule.relock()

        rule.openTransparency()
        rule.scrollAndTap(By.text("Change the lock"))
        assertThat(rule.codeAsked()).isTrue()
        rule.enterCode()
        assertThat(rule.waitText("Phone lock")).isTrue()
        assertThat(rule.seen(By.text("How locked down should this phone be?"))).isTrue()
    }

    @Test fun gm_lock_030_gm_perf_004_settingsCoveredQuicklyAtLocked() {
        rule.setLock(LockLevel.LOCKED)
        val start = System.currentTimeMillis()
        val t = startCovered("am start -a android.settings.SETTINGS")
        assertWithMessage("Settings covered").that(t).isNotNull()
        assertThat(rule.seen(By.text("This phone is set up to keep things simple. To open Settings, enter the code."))).isTrue()
        assertThat(rule.seen(By.text("Your code"))).isTrue()
        assertThat(rule.seen(By.text("Unlock"))).isTrue()
        assertThat(rule.seen(By.text("Go to my home screen"))).isTrue()
        // The case measures from the Settings window appearing to the card covering it (spec
        // target: within a second, S-10). Usage access timestamps both, so this is the app's own
        // latency. The time until UiAutomator can read the card also counts the emulator's
        // start-up of Settings and UiAutomator's read delay ("Active window root not found"
        // cost seconds on API 29 on 2026-11-02), so it only gets a loose bar for a broken cover.
        val resumes = rule.resumesSince(start - 500)
        val settingsAt = resumes.firstOrNull { it.first == "com.android.settings" }?.third
        val cardAt = settingsAt?.let { s -> resumes.firstOrNull { it.first == rule.pkg && it.second.endsWith("GuardianCardActivity") && it.third >= s }?.third }
        val cover = if (settingsAt != null && cardAt != null) cardAt - settingsAt else null
        Log.i(TAG, "GM-LOCK-030 / GM-PERF-004 cover latency: ${cover ?: "?"} ms from Settings to the card (spec target 1000 ms, CI bar $COVER_CI_BAR_MS ms); readable after $t ms; resumes=${resumes.map { "${it.first.substringAfterLast('.')}/${it.second.substringAfterLast('.')}@+${it.third - start}" }}")
        assertWithMessage("Settings and the card both seen resuming (resumes since start: $resumes)").that(cover).isNotNull()
        assertWithMessage("cover latency, Settings to card (ms)").that(cover).isAtMost(COVER_CI_BAR_MS)
        assertWithMessage("card readable after start (ms)").that(t).isAtMost(READABLE_CI_BAR_MS)
    }

    @Test fun gm_lock_031_everyWayIntoSettingsIsCovered() {
        rule.setLock(LockLevel.LOCKED)
        val routes = listOf(
            "am start -a android.settings.SETTINGS",
            "am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:${rule.pkg}",
            "am start -a android.settings.WIFI_SETTINGS",
            "am start -a android.settings.USAGE_ACCESS_SETTINGS",
            "am start -a android.settings.action.MANAGE_OVERLAY_PERMISSION",
            "monkey -p com.android.settings -c android.intent.category.LAUNCHER 1",
        )
        for (route in routes) {
            assertWithMessage(route).that(startCovered(route)).isNotNull()
            backHome()
        }
        // The gear in Quick Settings (its label differs between versions; skipped if not found).
        rule.device.openQuickSettings()
        val gear = By.pkg("com.android.systemui").desc(Pattern.compile("(?i)open settings.*|settings"))
        if (rule.waitFor(gear, 4_000)) {
            val start = System.currentTimeMillis()
            rule.device.findObject(gear).click()
            // Some images' gear opens a tile editor or asks to unlock first; only a Settings
            // that actually came up must be covered.
            val opened = rule.waitUntil(DeviceRule.TIMEOUT) {
                rule.has(settings) || rule.recentResumes(System.currentTimeMillis() - start + 500).any { it.startsWith("settings@") }
            }
            if (opened) {
                // Timed from when Settings came up, not from the tap: the shade can take most
                // of TIMEOUT to collapse and launch Settings on a slow emulator.
                assertWithMessage("Quick Settings gear").that(rule.timeUntil(settings, DeviceRule.TIMEOUT)).isNotNull()
            } else {
                Log.w(TAG, "GM-LOCK-031: the Quick Settings gear didn't open Settings on this image; top=${rule.topPackage()}")
                rule.closeShade()
            }
        } else {
            Log.w(TAG, "GM-LOCK-031: no Settings gear found in Quick Settings on this image")
            rule.closeShade()
        }
    }

    @Test fun gm_lock_032_uninstallingGuardianIsCovered() {
        rule.setLock(LockLevel.LOCKED)
        assertThat(startCovered("am start -a android.intent.action.DELETE -d package:${rule.pkg}", rule.anyLockedCard)).isNotNull()
        // The card can redraw between finding and reading it (StaleObjectException on PR #10, API 36); this line is only a log.
        Log.i(TAG, "GM-LOCK-032 cover: ${runCatching { rule.device.findObject(rule.anyLockedCard)?.text }.getOrNull()}")
        rule.tap("Go to my home screen")
        assertThat(rule.waitFor(rule.shieldChip)).isTrue()
        assertThat(rule.context.packageManager.getPackageInfo(rule.pkg, 0)).isNotNull()
    }

    @Test fun gm_lock_033_callsDialerAndEmergencyAlwaysWork() {
        rule.setState(DeviceFixtures.familyState)
        rule.setLock(LockLevel.LOCKED)
        val dialer = rule.context.getSystemService(TelecomManager::class.java).defaultDialerPackage

        rule.goHome()
        rule.scrollAndTap(By.desc("Phone"))
        assertThat(rule.waitForPackage(dialer)).isTrue()
        assertThat(rule.staysAway(rule.anyLockedCard)).isTrue()
        rule.goHome()

        rule.shell("am start -a com.android.phone.EmergencyDialer.DIAL")
        assertThat(rule.staysAway(rule.anyLockedCard)).isTrue()
        Log.i(TAG, "GM-LOCK-033 emergency dialer package: ${rule.topPackage()}")
        rule.goHome()

        rule.startAnsweredCall(SARAH)
        assertThat(rule.staysAway(rule.anyLockedCard)).isTrue()
        rule.hangUp(SARAH)

        rule.goHome()
        val tapped = System.currentTimeMillis()
        rule.scrollAndTap(By.desc("Call Sarah"))
        assertThat(rule.staysAway(rule.anyLockedCard, 3_000)).isTrue()
        assertWithMessage("the Sarah tile places a call to Sarah").that(rule.placedCallTo(SARAH, tapped)).isTrue()
    }

    @Test fun gm_lock_035_appsTheFamilyAddedAreAllowed() {
        rule.setState(DeviceFixtures.familyState)
        rule.setLock(LockLevel.LOCKED)
        rule.open(StubApp.NOTES)
        assertThat(rule.waitForPackage(StubApp.NOTES.packageName)).isTrue()
        assertThat(rule.staysAway(rule.anyLockedCard)).isTrue()

        rule.open(StubApp.CHASE)
        assertThat(rule.waitFor(rule.lockedCard("Chase"))).isTrue()
        backHome()
        rule.open(StubApp.VENMO)
        assertThat(rule.waitFor(rule.lockedCard("Venmo"))).isTrue()
        backHome()

        rule.scrollAndTap(By.desc("Messages"))
        assertThat(rule.waitUntil { rule.topPackage() != rule.pkg }).isTrue()
        assertThat(rule.staysAway(rule.anyLockedCard)).isTrue()
    }

    @Test fun gm_lock_036_backOrHomeOnCoverNeverOpensTheApp() {
        rule.setLock(LockLevel.LOCKED)
        rule.open(StubApp.CHASE)
        assertThat(rule.waitFor(rule.lockedCard("Chase"))).isTrue()
        rule.back()
        assertThat(rule.waitFor(rule.shieldChip)).isTrue()
        assertThat(rule.topPackage()).isEqualTo(rule.pkg)

        rule.open(StubApp.CHASE)
        assertThat(rule.waitFor(rule.lockedCard("Chase"))).isTrue()
        rule.goHome()

        rule.open(StubApp.CHASE)
        assertThat(rule.waitFor(rule.lockedCard("Chase"))).isTrue()
    }

    @Test fun gm_lock_037_rightCodeOpensEverythingForTenMinutes() {
        rule.setLock(LockLevel.LOCKED)
        rule.open(StubApp.CHASE)
        assertThat(rule.waitFor(rule.lockedCard("Chase"))).isTrue()
        rule.enterCode()
        assertThat(rule.waitGone(rule.lockedCard("Chase"))).isTrue()
        assertThat(rule.waitForPackage(StubApp.CHASE.packageName)).isTrue()

        rule.shell("am start -a android.settings.SETTINGS")
        assertThat(rule.waitForPackage("com.android.settings")).isTrue()
        assertThat(rule.staysAway(rule.anyLockedCard, 3_000)).isTrue()
        rule.open(StubApp.VENMO)
        assertThat(rule.staysAway(rule.anyLockedCard, 3_000)).isTrue()

        // Ten minutes later (the stored unlock time runs out instead of moving the clock).
        rule.updateState { it.copy(unlockedUntil = System.currentTimeMillis() - 1) }
        rule.goHome()
        assertThat(startCovered("am start -a android.settings.SETTINGS")).isNotNull()
    }

    @Test fun gm_lock_038_lockItAgainNowCoversSettingsStraightAway() {
        rule.setLock(LockLevel.LOCKED)
        rule.openTransparency()
        rule.scrollAndTap(By.text("Change the lock"))
        rule.enterCode()
        assertThat(rule.waitText("Phone lock")).isTrue()
        rule.scrollAndTap(By.text("Lock it again now"))
        assertThat(rule.waitFor(rule.shieldChip)).isTrue()
        assertThat(rule.waitUntil { rule.state.unlockedUntil == 0L }).isTrue()
        assertThat(startCovered("am start -a android.settings.SETTINGS")).isNotNull()
    }

    /**
     * Flips between Notes (the family added it), Chase and Settings (both covered) as fast as
     * the shell can start them, ten rounds. A round ends on a covered app, alternating Chase and
     * Settings, and waits for its card. Every time a covered app came to the front, something
     * else (its card, or the next app) took over within the CI bar; the spec's target is about a
     * second (S-10), which the log line records. Guardian's process is the test's, so a crash
     * ends the test. One card at a time: after the run one Back is home.
     */
    @Test fun gm_lock_039_switchingAppsFastNeverLeavesALockedAppOpen() {
        rule.setState(DeviceFixtures.familyState)
        rule.setLock(LockLevel.LOCKED)
        rule.requireStub(StubApp.NOTES)
        rule.requireStub(StubApp.CHASE)
        val settingsStart = "am start -a android.settings.SETTINGS"
        val chaseStart = "am start -n ${StubApp.CHASE.component}"
        val notesStart = "am start -n ${StubApp.NOTES.component}"
        val start = System.currentTimeMillis()
        repeat(10) { round ->
            val (middle, last, lastPkg) = if (round % 2 == 0) {
                Triple(chaseStart, settingsStart, "com.android.settings")
            } else {
                Triple(settingsStart, chaseStart, StubApp.CHASE.packageName)
            }
            val lastName = if (round % 2 == 0) "Settings" else "Chase"
            rule.shell(notesStart)
            Thread.sleep(FAST_STEP_MS)
            rule.shell(middle)
            Thread.sleep(FAST_STEP_MS)
            rule.shell(notesStart)
            Thread.sleep(FAST_STEP_MS)
            val sent = System.currentTimeMillis()
            rule.shell(last)
            // Read from Usage access and the resumed activity, not the screen: UiAutomator can
            // lose the card's window for seconds right after a fast switch ("Active window root
            // not found" on API 36, with the card resumed 0.6 s after Settings). Either the app
            // came to the front and a card came up after it, or the previous app's card came up
            // as it started and it never reached the front (API 36: Chase never resumed under
            // the card for Settings).
            var how: String? = null
            rule.waitUntil(READABLE_CI_BAR_MS) {
                val r = rule.resumesSince(sent - 200)
                val appAt = r.lastOrNull { it.first == lastPkg }?.third
                val isCard = { e: Triple<String, String, Long> -> e.first == rule.pkg && e.second.endsWith("GuardianCardActivity") }
                how = when {
                    appAt != null -> r.firstOrNull { isCard(it) && it.third >= appAt }?.let { "card ${it.third - appAt} ms after it came up" }
                    System.currentTimeMillis() - sent > 2_000 && r.lastOrNull()?.let(isCard) == true &&
                        rule.resumedActivity()?.javaClass?.simpleName == "GuardianCardActivity" -> "never in front: a card was"
                    else -> null
                }
                how != null
            }
            Log.i(TAG, "GM-LOCK-039 round ${round + 1}, $lastName: ${how ?: "uncovered"}")
            assertWithMessage("round ${round + 1}: $lastName covered (resumes: ${rule.recentResumes(15_000)}; top ${rule.topPackage()})").that(how).isNotNull()
        }
        Thread.sleep(1_500) // the last switches reach Usage access a moment late
        val blocked = setOf(StubApp.CHASE.packageName, "com.android.settings")
        val resumes = rule.resumesSince(start - 500)
        // For every covered app that came to the front: how long until another app or a card did.
        val open = resumes.mapIndexedNotNull { i, (p, _, at) ->
            if (p !in blocked) return@mapIndexedNotNull null
            val next = resumes.drop(i + 1).firstOrNull { it.first != p }
            Triple(p.substringAfterLast('.'), at - start, next?.let { it.third - at })
        }
        Log.i(TAG, "GM-LOCK-039 locked apps in front (app, at, ms until replaced): $open; longest ${open.mapNotNull { it.third }.maxOrNull()} ms (spec target about 1000 ms, CI bar $COVER_CI_BAR_MS ms)")
        assertWithMessage("covered apps seen coming to the front (resumes: ${resumes.map { "${it.first.substringAfterLast('.')}/${it.second.substringAfterLast('.')}@+${it.third - start}" }})").that(open.size).isAtLeast(5)
        for ((app, at, held) in open) {
            assertWithMessage("$app in front at +$at ms was replaced").that(held).isNotNull()
            assertWithMessage("$app in front at +$at ms, ms until covered or replaced").that(held).isAtMost(COVER_CI_BAR_MS)
        }
        // No stack of cards: one Back press from the last card (over Chase) returns home.
        // The card's code field brings the keyboard up late after a fast switch, and a Back that
        // only closed the keyboard never reached the card (API 36, 2026-12-14: the card still up,
        // keyboard gone, nothing resumed after the press). Only then is Back pressed again; a
        // second card, or Chase covered again, would show as a resume after the first press.
        val backAt = System.currentTimeMillis()
        rule.back()
        if (!rule.waitFor(rule.shieldChip, 3_000) && rule.resumesSince(backAt).isEmpty()) {
            Log.i(TAG, "GM-LOCK-039 Back didn't reach the card (keyboard=${rule.keyboardShown()}); pressing it again")
            rule.back()
        }
        assertWithMessage("one Back from the last card is Guardian's home screen").that(rule.waitFor(rule.shieldChip)).isTrue()
        assertThat(rule.has(rule.anyLockedCard)).isFalse()
    }

    /**
     * S-09: the phone's old launcher stays installed with every app on it. Started directly (a
     * shortcut, an app info page's "Open"), it must be covered; Android's Home choice is in
     * Settings, covered too; Home itself is Guardian. The Assistant and widgets need Google's
     * apps, which the CI images don't have.
     */
    @Test fun gm_lock_040_theOldLauncherIsCovered() {
        rule.setLock(LockLevel.LOCKED)
        val never = setOf(rule.pkg, "com.android.settings", "com.android.packageinstaller", "com.google.android.packageinstaller")
        val query = rule.shell("cmd package query-activities --brief -a android.intent.action.MAIN -c android.intent.category.HOME")
        val launchers = Regex("""(?m)^\s*([\w.]+)/([\w.$]+)\s*$""").findAll(query).map { it.groupValues[1] to it.value.trim() }
            .filter { it.first !in never }.distinct().toList()
        Log.i(TAG, "GM-LOCK-040 old launchers: $launchers")
        assertWithMessage("the phone's old launcher, from: $query").that(launchers).isNotEmpty()
        for ((launcher, component) in launchers) {
            val start = System.currentTimeMillis()
            rule.shell("am start -n $component")
            val covered = rule.timeUntil(rule.anyLockedCard, DeviceRule.TIMEOUT, start)
            Log.i(TAG, "GM-LOCK-040 $component: covered after ${covered ?: "never"} ms; top=${rule.topPackage()}")
            if (covered == null) {
                // A launcher that isn't the home app may close itself at once; then it was never usable either.
                val resumed = rule.resumesSince(start - 500).filter { it.first == launcher }
                assertWithMessage("$component came to the front with no code screen (its resumes: $resumed; top now ${rule.topPackage()})").that(resumed).isEmpty()
                assertThat(rule.topPackage()).isNotEqualTo(launcher)
            }
            backHome()
        }
        assertWithMessage("Android's Home app choice").that(startCovered("am start -a android.settings.HOME_SETTINGS", rule.anyLockedCard)).isNotNull()
        backHome()
        rule.shell("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
        assertWithMessage("Home is Guardian").that(rule.waitFor(rule.shieldChip)).isTrue()
    }

    /**
     * The parent can always leave Guardian, code or not (docs/SPEC.md F13). At Simple and
     * Guided, Android's own ways out are open without the code: Guardian's app info (Uninstall,
     * Force stop), the Home app choice and the uninstall screen. Nothing is confirmed here (that
     * would remove the app running this test); the host check
     * gm_lock_063_gm_tran_014_safeModeUninstallsWithoutTheCode removes it from safe mode at Locked.
     */
    @Test fun gm_tran_014_simpleAndGuidedLeaveThroughAndroidWithoutTheCode() {
        val routes = listOf(
            "Guardian's app info" to "am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:${rule.pkg}",
            "the Home app choice" to "am start -a android.settings.HOME_SETTINGS",
            "the uninstall screen" to "am start -a android.intent.action.DELETE -d package:${rule.pkg}",
        )
        for (level in listOf(LockLevel.SIMPLE, LockLevel.GUIDED)) {
            rule.setLock(level)
            for ((what, route) in routes) {
                rule.shell(route)
                assertWithMessage("$level: $what opens").that(rule.waitUntil { rule.topPackage().let { it.isNotEmpty() && it != rule.pkg } }).isTrue()
                Log.i(TAG, "GM-TRAN-014 $level $what: ${rule.topPackage()}")
                assertWithMessage("$level: $what isn't covered").that(rule.staysAway(rule.anyLockedCard, 3_000)).isTrue()
                assertWithMessage("$level: $what doesn't ask for the code").that(rule.codeAsked(500)).isFalse()
                assertThat(rule.context.packageManager.getPackageInfo(rule.pkg, 0)).isNotNull()
                backHome()
            }
        }
    }

    /**
     * S-11: without overlay and the Home role Android won't let Guardian put a code screen
     * over Settings, so the shield has to say so instead of claiming the phone is locked.
     */
    @Test fun gm_lock_041_lockedWithoutOverlayOrHomeRoleSaysCheckMe() {
        rule.setLock(LockLevel.LOCKED)
        rule.shell("appops set ${rule.pkg} SYSTEM_ALERT_WINDOW deny")
        rule.shell("cmd role remove-role-holder android.app.role.HOME ${rule.pkg}")
        rule.shell("am start -n ${rule.pkg}/app.guardianmode.ui.MainActivity")
        assertThat(rule.waitFor(By.desc("Check me. What my family can see."))).isTrue()
    }

    @Test fun gm_lock_042_quickSettingsAreNotCovered() {
        rule.setLock(LockLevel.LOCKED)
        rule.device.openQuickSettings()
        assertThat(rule.staysAway(rule.anyLockedCard)).isTrue()
        rule.closeShade()
    }

    @Test fun gm_lock_064_gm_tran_013_stopUsingAsksCodeThenClearsLockAndLeaves() {
        rule.setLock(LockLevel.SIMPLE)
        rule.openTransparency()
        assertThat(rule.scrollTo(By.text("You can stop whenever you want. Your helpers will see that this phone has left the family."))).isTrue()

        rule.scrollAndTap(stopButton)
        assertThat(rule.waitText("Stop using Guardian Mode?")).isTrue()
        assertThat(rule.seen(By.text("Your family will stop getting notes from this phone and won't be able to help with it. You'll then choose a different home screen."))).isTrue()
        rule.tap("Keep using it")
        assertThat(rule.waitGone(By.text("Stop using Guardian Mode?"))).isTrue()
        assertThat(rule.state.onboardingDone).isTrue()

        rule.scrollAndTap(stopButton)
        rule.tap("Stop")
        assertThat(rule.codeAsked()).isTrue()
        rule.enterCode()
        assertThat(rule.waitUntil { !rule.state.onboardingDone }).isTrue()
        with(rule.state) {
            assertThat(lockCodeHash).isEmpty()
            assertThat(lockCodeSalt).isEmpty()
            assertThat(consent).isEmpty()
        }
        // Android's Home settings opens so the parent can pick another home app.
        assertThat(rule.waitUntil { rule.topPackage() != rule.pkg }).isTrue()
        Log.i(TAG, "GM-LOCK-064 landed on ${rule.topPackage()}")
        assertThat(rule.waitUntil { rule.protectionNotification() == null }).isTrue()
    }

    private companion object {
        const val TAG = "LockDeviceTest"
        const val COVER_CI_BAR_MS = 5_000L
        const val READABLE_CI_BAR_MS = 12_000L
        /** Between starts in GM-LOCK-039: as fast as a person flips apps in Recents. */
        const val FAST_STEP_MS = 300L
    }
}
