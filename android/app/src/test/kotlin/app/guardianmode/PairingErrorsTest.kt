package app.guardianmode

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.ui.onboarding.PairingErrors
import com.google.common.truth.Truth.assertWithMessage
import com.google.firebase.FirebaseNetworkException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * qa/antigravity/cases/13-family-linking-e2e.md GM-FAM-006: a setup code entered with no
 * internet says so, instead of "Try again in a minute". Offline, Firebase Auth fails first with
 * a FirebaseNetworkException, and a callable that can't connect fails as INTERNAL with the
 * IOException as its cause; the screen only knew UNAVAILABLE and DEADLINE_EXCEEDED. The real
 * airplane-mode walk is device_checks.py gm_fam_006_offlinePairingSaysSo.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class PairingErrorsTest {

    @Test fun gm_fam_006_noNetworkSaysTheInternetIsOff() {
        assertWithMessage("any failure while Android has no network")
            .that(PairingErrors.text(IllegalStateException("whatever"), online = false)).isEqualTo(PairingErrors.OFFLINE)
    }

    @Test fun gm_fam_006_firebaseNetworkFailureSaysTheInternetIsOff() {
        assertWithMessage("Auth's network failure, with a network up but nothing answering")
            .that(PairingErrors.text(FirebaseNetworkException("A network error has occurred."), online = true)).isEqualTo(PairingErrors.OFFLINE)
    }

    @Test fun gm_fam_006_connectionFailureUnderneathSaysTheInternetIsOff() {
        val wrapped = RuntimeException("INTERNAL", UnknownHostException("Unable to resolve host"))
        assertWithMessage("a call that failed to connect").that(PairingErrors.text(wrapped, online = true)).isEqualTo(PairingErrors.OFFLINE)
        assertWithMessage("a refused connection").that(PairingErrors.text(ConnectException("refused"), online = true)).isEqualTo(PairingErrors.OFFLINE)
    }

    @Test fun gm_fam_006_otherFailuresOnlineStayGeneric() {
        assertWithMessage("a failure that isn't the network")
            .that(PairingErrors.text(IllegalStateException("Unexpected response"), online = true)).isEqualTo(PairingErrors.OTHER)
    }

    @Test fun gm_fam_006_messagesUseNoBannedWords() {
        listOf(PairingErrors.NOT_FOUND, PairingErrors.EXPIRED, PairingErrors.OFFLINE, PairingErrors.OTHER).forEach {
            assertWithMessage(it).that(it).doesNotContainMatch("(?i)scam|fraud|danger|alert|monitor|error|exception|firebase")
        }
    }
}
