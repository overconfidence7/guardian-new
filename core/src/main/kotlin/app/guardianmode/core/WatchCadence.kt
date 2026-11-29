package app.guardianmode.core

/**
 * How long GuardianService's watch loop waits between looks at the phone (which app is in
 * front, a call's tick). Fast only while something can go wrong; nearly idle with the
 * screen off and no call, so the service stays within the battery goal (docs/SPEC.md §2: under 2% a day).
 * A screen or call change wakes the loop at once, whatever the wait.
 */
object WatchCadence {
    const val SCREEN_OFF_IDLE_MILLIS = 30_000L
    const val SCREEN_OFF_CALL_MILLIS = 5_000L
    const val SCREEN_ON_MILLIS = 3_000L
    const val WATCHFUL_MILLIS = 1_000L

    /**
     * The wait before the next look. With the screen on: every second during a call, while the
     * pause cards are armed, or at Locked (any app may need covering); every 3 s otherwise.
     * With the screen off nothing can be opened, so only a call is ticked, every 5 s.
     */
    fun pauseMillis(screenOn: Boolean, callActive: Boolean, armed: Boolean, locked: Boolean): Long = when {
        !screenOn -> if (callActive) SCREEN_OFF_CALL_MILLIS else SCREEN_OFF_IDLE_MILLIS
        callActive || armed || locked -> WATCHFUL_MILLIS
        else -> SCREEN_ON_MILLIS
    }
}
