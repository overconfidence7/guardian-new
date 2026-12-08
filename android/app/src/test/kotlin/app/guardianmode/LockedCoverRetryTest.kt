package app.guardianmode

import app.guardianmode.protection.Foreground
import app.guardianmode.protection.LockedCoverRetry
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * qa/antigravity/cases/03-lock-levels-and-code.md GM-LOCK-031: a locked app whose code screen
 * never came up is covered again. On the API 33 run of 2026-12-05 Settings opened from its
 * launcher 5 s after the last cover and stayed open uncovered: Usage access reports a switch
 * once, so a dropped launch was never retried.
 */
class LockedCoverRetryTest {
    private val settings = Foreground("com.android.settings", "com.android.settings.Settings")
    private val card = Foreground("app.guardianmode", "app.guardianmode.ui.cards.GuardianCardActivity")

    @Test fun gm_lock_031_aLockedAppStillInFrontIsCoveredAgain() {
        val retry = LockedCoverRetry(retryAfterMillis = 1_500, maxRetries = 3)
        retry.onFront(settings, covered = true, now = 0)
        assertThat(retry.due(1_000) { true }).isNull()
        assertThat(retry.due(1_500) { true }).isEqualTo(settings)
        assertThat(retry.due(2_000) { true }).isNull()
        assertThat(retry.due(3_000) { true }).isEqualTo(settings)
        assertThat(retry.due(4_500) { true }).isEqualTo(settings)
        // A few tries, not forever (the notification fallback would repeat itself).
        assertThat(retry.due(6_000) { true }).isNull()
    }

    @Test fun gm_lock_031_aCoverThatCameUpStopsTheRetries() {
        val retry = LockedCoverRetry()
        retry.onFront(settings, covered = true, now = 0)
        retry.onFront(card, covered = false, now = 400)
        assertThat(retry.due(10_000) { true }).isNull()
    }

    @Test fun gm_lock_031_anAppThatIsNoLongerLockedIsLeftAlone() {
        val retry = LockedCoverRetry()
        retry.onFront(settings, covered = true, now = 0)
        // The parent entered the code in the meantime.
        assertThat(retry.due(2_000) { false }).isNull()
        assertThat(retry.due(4_000) { true }).isNull()
    }

    @Test fun gm_lock_039_noRetryWhileGuardiansOwnScreenIsUp() {
        // Usage access hasn't stored the card's or Home's switch yet, but the parent already
        // left the card for Guardian's home: a retry now would cover the home screen.
        val retry = LockedCoverRetry()
        retry.onFront(settings, covered = true, now = 0)
        assertThat(retry.due(2_000, guardianInFront = true) { true }).isNull()
        assertThat(retry.due(4_000) { true }).isNull()
    }

    @Test fun gm_lock_031_anAllowedAppIsNeverRetried() {
        val retry = LockedCoverRetry()
        retry.onFront(Foreground("com.android.dialer", ""), covered = false, now = 0)
        assertThat(retry.due(5_000) { true }).isNull()
    }
}
