package app.guardianmode.protection

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import app.guardianmode.GuardianApp
import app.guardianmode.core.PhoneCallState
import app.guardianmode.core.WatchCadence
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps protection running, with the persistent notification Play requires. Watches
 * which app is in front only while the screen is on, and polls quickly only while a
 * call is live or the tripwires are armed, so battery cost stays negligible.
 */
class GuardianService : LifecycleService() {

    private val container get() = (application as GuardianApp).container
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private lateinit var foreground: ForegroundWatcher

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_USER_PRESENT -> lifecycleScope.launch {
                    container.protection.onUserActive()
                    container.protection.checkInstalls()
                }
                Intent.ACTION_PACKAGE_ADDED -> lifecycleScope.launch { container.protection.checkInstalls() }
            }
            wake.trySend(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        foreground = ForegroundWatcher(this)
        showProtection(paused = container.store.current.isPaused(System.currentTimeMillis()))
        ContextCompat.registerReceiver(
            this, receiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        ContextCompat.registerReceiver(
            this, receiver,
            IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        lifecycleScope.launch { watchLoop() }
        lifecycleScope.launch {
            // Keyed on the end time, not just "paused", so the notification also updates when
            // the hour simply runs out and nothing in the stored state changes.
            container.store.state.map { it.pausedUntil }.distinctUntilChanged().collectLatest { until ->
                val now = System.currentTimeMillis()
                showProtection(paused = until > now)
                if (until > now) {
                    delay(until - now)
                    showProtection(paused = false)
                }
            }
        }
        lifecycleScope.launch {
            container.protection.checkInstalls()
            while (isActive) {
                container.protection.reportStatus()
                delay(STATUS_INTERVAL)
            }
        }
    }

    /** What the notification last said, so a start can put the same one back (GM-SVC-002). */
    private var shownPaused = false

    private fun showProtection(paused: Boolean) {
        shownPaused = paused
        ServiceCompat.startForeground(
            this, Notifications.ID_PROTECTION,
            Notifications.protection(this, paused),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // Android 14 and later let the parent swipe the notification away while protection
        // keeps running. Every start (the home screen, an unlock, a boot) puts it back, so
        // protection never runs for long without saying so (GM-SVC-002). Only when it's gone:
        // re-posting it on every start could race a pause or resume that is changing it.
        val nm = getSystemService(NotificationManager::class.java)
        val showing = runCatching { nm.activeNotifications.any { it.id == Notifications.ID_PROTECTION } }.getOrDefault(true)
        if (!showing) showProtection(shownPaused)
        return START_STICKY
    }

    private suspend fun watchLoop() {
        val power = getSystemService(PowerManager::class.java)
        val pm = packageManager
        while (lifecycleScope.isActive) {
            val brain = container.brain
            val screenOn = power.isInteractive
            if (screenOn && container.capabilities.has(Capability.USAGE_ACCESS)) {
                val label = { pkg: String -> runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg) }
                val now = System.currentTimeMillis()
                val front = foreground.poll()
                if (front != null) {
                    coverRetry.onFront(front, container.lock.blocks(front.packageName, front.className), now)
                    brain.onForeground(front.packageName, label(front.packageName), front.className)
                } else {
                    val guardianInFront = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    coverRetry.due(now, guardianInFront) { container.lock.blocks(it.packageName, it.className) }?.let { app ->
                        Log.w(TAG, "No code screen came up over ${app.packageName}; asking again")
                        brain.onForeground(app.packageName, label(app.packageName), app.className)
                    }
                }
            }
            if (brain.callActive) {
                androidCallState()?.let(brain::reconcileCallState)
                brain.onTick()
            }
            val pause = WatchCadence.pauseMillis(screenOn, brain.callActive, brain.isArmed(), brain.lockedLevel)
            looks.incrementAndGet()
            lastWait = pause
            lastScreenOn = screenOn
            waits.merge(pause, 1L) { a, b -> a + b }
            withTimeoutOrNull(pause) { wake.receive() }
        }
    }

    /** Android's call state, or null if it can't be read (no phone-state permission). */
    @Suppress("DEPRECATION") // getCallState: the replacement needs a listener; one read per tick is enough here.
    private fun androidCallState(): PhoneCallState? = runCatching {
        when (getSystemService(TelephonyManager::class.java).callState) {
            TelephonyManager.CALL_STATE_RINGING -> PhoneCallState.RINGING
            TelephonyManager.CALL_STATE_OFFHOOK -> PhoneCallState.OFFHOOK
            else -> PhoneCallState.IDLE
        }
    }.getOrNull()

    // What the watch loop has done, for `adb shell dumpsys activity service <this service>`:
    // with the screen off and no call it should be waiting 30 s at a time (GM-SVC-013).
    private val coverRetry = LockedCoverRetry()
    private val looks = AtomicLong()
    private val waits = ConcurrentHashMap<Long, Long>()
    @Volatile private var lastWait = 0L
    @Volatile private var lastScreenOn = true

    override fun dump(fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        writer.println("watch loop: looks=${looks.get()} lastWaitMillis=$lastWait screenOn=$lastScreenOn")
        writer.println("watch loop waits: " + waits.toSortedMap().entries.joinToString(" ") { "${it.key}ms=${it.value}" })
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(receiver) }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuardianService"
        private const val STATUS_INTERVAL = 6 * 60 * 60_000L

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(context, Intent(context, GuardianService::class.java))
            }.onFailure {
                // Android may refuse a start from the background; the next unlock or home visit retries.
                Log.w(TAG, "Could not start protection service now", it)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GuardianService::class.java))
        }
    }
}
