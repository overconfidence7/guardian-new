package app.guardianmode.device

import android.content.Intent
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import app.guardianmode.support.DeviceFixtures
import app.guardianmode.support.DeviceRule
import app.guardianmode.support.StubApp
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.util.Locale

/** qa/antigravity/cases/04-home-screen.md on a device, with Guardian as the real home app. */
@RunWith(AndroidJUnit4::class)
class HomeDeviceTest {
    @get:Rule val rule = DeviceRule()

    private fun chip(label: String) = By.desc("$label. What my family can see.")

    @Test fun gm_home_001_defaultSoloHomeScreen() {
        rule.goHome()
        val now = ZonedDateTime.now()
        val times = listOf(now, now.minusMinutes(1), now.plusMinutes(1))
        val timeShown = times.any { rule.has(By.text(it.format(DateTimeFormatter.ofPattern("h:mm", Locale.getDefault())))) }
        assertWithMessage("time h:mm").that(timeShown).isTrue()
        val dateShown = times.any { rule.has(By.text(it.format(DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault())))) }
        assertWithMessage("date").that(dateShown).isTrue()
        val greeting = when (now.hour) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            else -> "Good evening"
        }
        // Solo: no name yet, so the greeting is just the time of day.
        assertWithMessage("greeting").that(rule.seen(By.text(greeting))).isTrue()
        assertThat(rule.seen(By.text("Welcome to your new home screen."))).isTrue()
        assertThat(rule.waitFor(chip("Protected"))).isTrue()
        for (tile in listOf("Phone", "Messages", "Camera", "Photos", "Reminders", "Help")) {
            assertWithMessage("$tile tile").that(rule.scrollTo(By.desc(tile))).isTrue()
        }
        assertThat(rule.scrollTo(By.text("All my apps"))).isTrue()
    }

    @Test fun gm_home_002_everyDefaultTileOpensTheRightThing() {
        val dialer = rule.context.getSystemService(TelecomManager::class.java).defaultDialerPackage
        rule.goHome()
        rule.scrollAndTap(By.desc("Phone"))
        assertWithMessage("Phone opens the dialer").that(rule.waitForPackage(dialer)).isTrue()

        for (tile in listOf("Messages", "Camera")) {
            // CI's emulators run with -camera-back none, and some images then have no camera app
            // at all; the tile can only open one if Android has one to open.
            // (Asked through the shell: Guardian's own package visibility doesn't cover this intent.)
            if (tile == "Camera" && "No activity found" in rule.shell("cmd package resolve-activity --brief -a ${MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA}")) {
                Log.w(TAG, "GM-HOME-002: no camera app on this image; Camera tile not checked")
                continue
            }
            rule.goHome()
            val tapped = System.currentTimeMillis()
            rule.scrollAndTap(By.desc(tile))
            // Another app came to the front, as Usage access records it: on an emulator with no
            // camera device the camera app can close again before the screen is read.
            val left = rule.waitUntil {
                rule.topPackage() != rule.pkg ||
                    rule.recentResumes(System.currentTimeMillis() - tapped + 500).any { !it.startsWith(rule.pkg.substringAfterLast('.') + "@") }
            }
            Log.i(TAG, "GM-HOME-002 $tile opened ${rule.topPackage()}; resumed since tap: ${rule.recentResumes(System.currentTimeMillis() - tapped + 500)}")
            assertWithMessage("$tile opens another app").that(left).isTrue()
        }

        val pages = mapOf("Photos" to "Family photos", "Reminders" to "Today's reminders", "Help" to "Ask your family for help")
        for ((tile, title) in pages) {
            rule.goHome()
            rule.scrollAndTap(By.desc(tile))
            assertWithMessage("$tile opens \"$title\"").that(rule.waitText(title)).isTrue()
            rule.back()
            assertWithMessage("Back from $tile returns home").that(rule.waitFor(rule.shieldChip)).isTrue()
        }
    }

    /**
     * The shield chip says [label] within [CHIP_WAIT_MS]. On a miss the message says what the
     * chip read, what Guardian itself thinks and whether UiAutomator could read the window at
     * all, which tells a chip that didn't follow the state from a screen that couldn't be read.
     * On the 11-01 daily run (API 36) "Check me" wasn't found within 8 s of Home after usage
     * access was denied, yet the screen dumped right after the failure showed the chip saying
     * "Check me" with nothing pressed in between, and UiAutomator had logged "Active window
     * root not found": the chip had followed the state; the window couldn't be read in time.
     */
    private fun assertChip(label: String) {
        if (rule.waitFor(chip(label), CHIP_WAIT_MS)) return
        val reads = runCatching { rule.chipLabel() }.getOrNull()
        val attention = runCatching { rule.container.protection.needsAttention() }.getOrNull()
        val readable = runCatching { rule.instrumentation.uiAutomation.rootInActiveWindow != null }.getOrNull()
        assertWithMessage(
            "shield chip says \"$label\" (chip reads ${reads?.let { "\"$it\"" }}; Guardian: needsAttention=$attention " +
                "paused=${rule.state.isPaused(System.currentTimeMillis())}; active window readable=$readable)",
        ).that(rule.has(chip(label))).isTrue()
    }

    @Test fun gm_home_006_shieldChipFollowsTheState() {
        rule.goHome()
        assertChip("Protected")

        rule.shell("appops set ${rule.pkg} GET_USAGE_STATS deny")
        rule.goHome()
        assertChip("Check me")

        rule.grantEverything()
        rule.updateState { it.copy(pausedUntil = System.currentTimeMillis() + 60 * 60_000L) }
        rule.goHome()
        assertChip("Paused")

        rule.tapDesc("Paused. What my family can see.")
        assertThat(rule.waitText("What my family can see")).isTrue()
    }

    /**
     * GM-CONS-016: Usage access is taken away after setup. The chip says "Check me" and opens
     * "What my family can see", and docs/POLICY.md ("Prominent disclosure") says every consent
     * screen is reachable again from there, so the page must offer a way to turn the missing
     * part back on: a "Turn on" that takes the parent to Android's Usage access page. What the
     * page shows is logged.
     */
    @Test fun gm_cons_016_missingPermissionCanBeFixedFromWhatMyFamilyCanSee() {
        rule.shell("appops set ${rule.pkg} GET_USAGE_STATS deny")
        rule.goHome()
        assertChip("Check me")
        rule.tapDesc("Check me. What my family can see.")
        assertThat(rule.waitText("What my family can see")).isTrue()
        Log.i(TAG, "GM-CONS-016 What my family can see with Usage access off: ${rule.screenSummary().take(1500)}")
        assertWithMessage("a \"Turn on\" for what's missing on What my family can see").that(rule.scrollTo(By.text("Turn on"))).isTrue()
        rule.tap("Turn on")
        assertWithMessage("\"Turn on\" opens Android's Usage access page").that(rule.waitForPackage("com.android.settings")).isTrue()
        rule.shell("appops set ${rule.pkg} GET_USAGE_STATS allow")
        rule.goHome()
        assertChip("Protected")
    }

    /**
     * The home clock ticks every 10 s, so a new minute shows within about 10 s of starting. Then
     * the time zone moves to UTC+14 and to UTC-11, 25 hours apart, so the date has to change too:
     * the clock and the date follow each (GM-ROB-006 checks the time alone, and the pause end).
     */
    @Test fun gm_home_008_clockFollowsTheMinuteAndTheTimeZone() {
        val time = DateTimeFormatter.ofPattern("h:mm", Locale.getDefault())
        val date = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.getDefault())
        rule.goHome()

        val nextMinute = ZonedDateTime.now().truncatedTo(ChronoUnit.MINUTES).plusMinutes(1)
        rule.waitUntil(70_000) { !ZonedDateTime.now().isBefore(nextMinute) }
        val tookMs = rule.timeUntil(By.text(nextMinute.format(time)), 12_000)
        assertWithMessage("${nextMinute.format(time)} on the home clock within 12 s of the minute starting").that(tookMs).isNotNull()
        Log.i(TAG, "gm_home_008: new minute shown after ${tookMs} ms")

        for (id in listOf("Pacific/Kiritimati", "Pacific/Pago_Pago")) {
            rule.setTimeZone(id)
            val zone = ZoneId.of(id)
            val follows = rule.waitUntil(15_000) {
                val now = ZonedDateTime.now(zone)
                listOf(now, now.minusMinutes(1)).any { rule.has(By.text(it.format(time))) && rule.has(By.text(it.format(date))) }
            }
            val now = ZonedDateTime.now(zone)
            assertWithMessage("home shows ${now.format(time)} and ${now.format(date)} in $id").that(follows).isTrue()
        }
    }

    @Test fun gm_home_009_homeButtonAlwaysLandsOnTheMainScreen() {
        rule.openTransparency()
        rule.goHome()
        assertThat(rule.has(By.text("What my family can see"))).isFalse()

        rule.scrollAndTap(By.text("All my apps"))
        assertThat(rule.waitText("Your family hasn't added any apps yet.")).isTrue()
        rule.goHome()
        assertThat(rule.has(By.text("Your family hasn't added any apps yet."))).isFalse()

        rule.open(StubApp.CHASE)
        assertThat(rule.waitForPackage(StubApp.CHASE.packageName)).isTrue()
        rule.goHome()
        assertThat(rule.topPackage()).isEqualTo(rule.pkg)
    }

    @Test fun gm_home_010_allMyApps() {
        rule.goHome()
        rule.scrollAndTap(By.text("All my apps"))
        assertThat(rule.waitText("Your family hasn't added any apps yet.")).isTrue()
        assertThat(rule.seen(By.text("Phone settings"))).isTrue()

        rule.setState(DeviceFixtures.familyState)
        rule.goHome()
        rule.scrollAndTap(By.text("All my apps"))
        assertThat(rule.waitText("Notes")).isTrue()
        assertThat(rule.seen(By.text("Phone settings"))).isTrue()
        rule.tap("Notes")
        assertThat(rule.waitForPackage(StubApp.NOTES.packageName)).isTrue()
    }

    @Test fun gm_home_015_gm_rob_010_anotherHomeAppMakesChipSayCheckMe() {
        val other = rule.context.packageManager
            .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .map { it.activityInfo.packageName }
            .firstOrNull { it != rule.pkg && it != "com.android.settings" }
        if (other == null) {
            // Nothing to switch to on this image (an assumption failure would turn the PR job red).
            Log.w(TAG, "GM-HOME-015: no other launcher on this image; not checked")
            return
        }
        rule.shell("cmd role add-role-holder android.app.role.HOME $other")
        rule.device.pressHome()
        assertThat(rule.waitForPackage(other!!)).isTrue()

        // Opened from the app drawer, Guardian says something is missing.
        rule.shell("am start -n ${rule.pkg}/app.guardianmode.ui.MainActivity")
        assertThat(rule.waitFor(chip("Check me"))).isTrue()

        rule.shell("cmd role add-role-holder android.app.role.HOME ${rule.pkg}")
        rule.goHome()
        assertThat(rule.waitFor(chip("Protected"))).isTrue()
        assertThat(rule.state.onboardingDone).isTrue() // no re-setup
    }

    private companion object {
        const val TAG = "HomeDeviceTest"
        /** A busy emulator can leave the window unreadable for several seconds after Home. */
        const val CHIP_WAIT_MS = 15_000L
    }
}
