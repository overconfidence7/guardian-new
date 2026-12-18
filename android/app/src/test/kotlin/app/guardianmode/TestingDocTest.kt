package app.guardianmode

import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.File

/**
 * qa/antigravity/cases/18-wording.md GM-COPY-005 (the part a test can check): every label that
 * docs/TESTING.md "Install on a real phone" quotes is still what the app, the release or Android
 * shows, so following it word for word doesn't send a tester looking for a button that was
 * renamed. Where "Allow restricted settings" lives on each Android version still needs a person.
 */
class TestingDocTest {

    private val doc = File("../../docs/TESTING.md").readText()
    private val section = doc.substringAfter("## Install on a real phone").substringBefore("\n## ")
    private val appText = File("src/main").walkTopDown()
        .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
        .joinToString("\n") { it.readText() }
    private val releaseWorkflow = File("../../.github/workflows/test-apk.yml").readText()

    /** Labels Android or the phone's maker show, not Guardian; each is named here on purpose. */
    private val androidLabels = setOf("Allow restricted settings", "Power off")

    @Test fun gm_copy_005_installStepsQuoteTheLabelsTheAppShows() {
        assertWithMessage("docs/TESTING.md has no \"Install on a real phone\" section").that(section).isNotEmpty()
        val quoted = Regex("\"([^\"]+)\"").findAll(section).map { it.groupValues[1] }.toList()
        assertWithMessage("labels quoted in the install steps").that(quoted).isNotEmpty()
        for (label in quoted) {
            val found = when {
                label in androidLabels -> true
                label == "Test build" -> releaseWorkflow.contains("\"Test build ")
                else -> appText.contains("\"$label\"") || appText.contains("\\\"$label\\\"") || appText.contains(">$label<")
            }
            assertWithMessage("docs/TESTING.md \"Install on a real phone\" quotes \"$label\", which nothing in the app (or the release, for \"Test build\") shows")
                .that(found).isTrue()
        }
        // The app's name, as the Settings path in step 3 spells it.
        assertWithMessage("step 3's Settings path names the app").that(section).contains("Apps > Guardian Mode")
        assertWithMessage("the app's label").that(appText).contains("<string name=\"app_name\">Guardian Mode</string>")
        // The file the steps tell the tester to tap is the one the workflow publishes.
        assertWithMessage("the APK the install steps name").that(releaseWorkflow).contains("guardian-mode-test.apk")
        assertWithMessage("the APK the install steps name").that(section).contains("guardian-mode-test.apk")
    }
}
