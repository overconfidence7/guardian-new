package app.guardianmode.protection

/**
 * Covers a locked app again when its code screen never came up.
 *
 * Usage access reports an app coming to the front once. If Android drops the code screen's
 * launch (on the API 33 run of 2026-12-05, Settings opened 5 s after the last cover and stayed
 * open with no screen over it, GM-LOCK-031), nothing would ever ask again. So while the app
 * Usage access last saw in front is still a locked one, this asks for its cover again every
 * [retryAfterMillis], a few times. A cover that did come up is itself the newest app in front,
 * so it stops the retries.
 */
class LockedCoverRetry(
    private val retryAfterMillis: Long = 1_500,
    private val maxRetries: Int = 3,
) {
    private var front: Foreground? = null
    private var lastAsked = 0L
    private var retries = 0

    /** A new app in front, reported by Usage access; [covered] says whether a cover was asked for it. */
    fun onFront(app: Foreground, covered: Boolean, now: Long) {
        front = app.takeIf { covered }
        lastAsked = now
        retries = 0
    }

    /**
     * The locked app to cover again now, if its cover is overdue; null otherwise.
     * [guardianInFront] is whether one of Guardian's own screens (a card, the home screen) is
     * showing: Usage access can store the card's and Home's switches late, so without it a retry
     * could put a cover back over Guardian's home after the parent left the card (gm_lock_039,
     * API 36, 2026-12-08).
     */
    fun due(now: Long, guardianInFront: Boolean = false, stillBlocked: (Foreground) -> Boolean): Foreground? {
        val app = front ?: return null
        if (guardianInFront) {
            front = null
            return null
        }
        if (retries >= maxRetries || now - lastAsked < retryAfterMillis) return null
        if (!stillBlocked(app)) {
            front = null
            return null
        }
        retries++
        lastAsked = now
        return app
    }
}
