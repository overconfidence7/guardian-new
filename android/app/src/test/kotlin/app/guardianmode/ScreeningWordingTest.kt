package app.guardianmode

import app.guardianmode.core.AllowedNumber
import app.guardianmode.core.CallScreeningPolicy
import app.guardianmode.core.Contact
import app.guardianmode.core.FamilyContact
import app.guardianmode.core.ScreeningVerdict
import app.guardianmode.core.Transparency
import app.guardianmode.data.DefaultConfig
import app.guardianmode.protection.Features
import app.guardianmode.ui.onboarding.ConsentPages
import app.guardianmode.ui.onboarding.withConsent
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * qa/antigravity/cases/08-call-screening.md GM-SCRN-015: what the "Quiet unknown callers" page
 * and the transparency screen tell the parent, checked sentence by sentence against what the
 * screening rules do with the settings that page turns on.
 *
 * Not told anywhere: a second call from the same unknown number within 3 minutes rings out loud
 * (allowRepeatCallers, on by default, GM-SCRN-005). That's for Nate to word, so the page's
 * "won't ring out loud" is checked for a number's first call.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ScreeningWordingTest {

    private val page = ConsentPages.all.single { it.key == Features.CALLS }
    private val family = "+1 555 010 1111"
    private val contact = "+1 555 010 2222"
    private val pharmacy = "+1 555 010 3333"
    private val config = DefaultConfig.config.withConsent(Features.CALLS, true).let { c ->
        c.copy(
            family = listOf(FamilyContact("f1", "Sarah", phone = family)),
            contacts = listOf(Contact("c1", "Dr. Lee", contact)),
            protection = c.protection.copy(
                callScreening = c.protection.callScreening.copy(allowlist = listOf(AllowedNumber("Pharmacy", pharmacy))),
            ),
        )
    }

    @Test fun gm_scrn_015_unknownCallersDontRingButCanLeaveAVoicemail() {
        assertThat(page.intro).contains("Calls from numbers you don't know won't ring out loud. They can still leave a voicemail.")
        val first = CallScreeningPolicy().decide("+1 555 999 0000", at = 0L, config = config)
        assertThat(first.unknown).isTrue()
        // Silenced, not declined: the call still comes in and goes to voicemail if not answered.
        assertThat(first.verdict).isEqualTo(ScreeningVerdict.SILENCE)
    }

    @Test fun gm_scrn_015_familyContactsAndAddedNumbersAlwaysRing() {
        assertThat(page.intro).contains("Family, your contacts and any numbers your family adds always ring.")
        val policy = CallScreeningPolicy()
        for ((who, number) in listOf("family" to family, "a Guardian contact" to contact, "a number the family added" to pharmacy)) {
            assertWithMessage(who).that(policy.decide(number, at = 0L, config = config).verdict).isEqualTo(ScreeningVerdict.ALLOW)
        }
        assertWithMessage("a contact in the phone's own book")
            .that(policy.decide("+1 555 010 4444", at = 0L, config = config, inPhoneContacts = true).verdict)
            .isEqualTo(ScreeningVerdict.ALLOW)
    }

    @Test fun gm_scrn_015_longCallHeadsUpAndTheTransparencyLinesMatch() {
        assertThat(page.intro).contains("If you're on a very long call with a number you don't know, your family gets a heads up.")
        assertThat(config.protection.longCallAlert.enabled).isTrue()
        val items = Transparency.items(config).associateBy { it.key }
        assertThat(items.getValue("screening").enabled).isTrue()
        assertThat(items.getValue("screening").whatIsShared).isEqualTo("Nothing. Screening happens on your phone only.")
        assertThat(items.getValue("longCall").enabled).isTrue()
        assertThat(items.getValue("longCall").whatIsShared)
            .isEqualTo("That a call with an unknown number went past ${config.protection.longCallAlert.minutes} minutes.")
        assertThat(page.familySees).isEqualTo("That a long call with an unknown number is happening.")

        // "Not now" on the page turns both off, and the transparency screen says so.
        val off = Transparency.items(DefaultConfig.config.withConsent(Features.CALLS, false)).associateBy { it.key }
        assertThat(off.getValue("screening").enabled).isFalse()
        assertThat(off.getValue("longCall").enabled).isFalse()
    }
}
