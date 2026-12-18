package app.guardianmode.ui

import androidx.compose.ui.platform.LocalConfiguration
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.guardianmode.GuardianApp
import app.guardianmode.core.LockedAction
import app.guardianmode.core.ReminderSchedule
import app.guardianmode.core.TileKind
import app.guardianmode.core.Transparency
import app.guardianmode.data.HelperInfo
import app.guardianmode.protection.Capability
import app.guardianmode.protection.GuardianService
import app.guardianmode.ui.help.HelpActivity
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
import app.guardianmode.ui.onboarding.OnboardingActivity
import app.guardianmode.ui.theme.GuardianTheme
import app.guardianmode.ui.transparency.TransparencyActions
import app.guardianmode.ui.transparency.TransparencyScreen
import app.guardianmode.ui.transparency.TransparencyUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** The home screen. Guardian is the phone's launcher, so this activity is always one tap away. */
class MainActivity : ComponentActivity() {

    private val container get() = (application as GuardianApp).container
    private var destination by mutableStateOf(DEST_HOME)
    private var needsAttention by mutableStateOf(false)
    private var missing by mutableStateOf(emptyList<Capability>())
    /** The last pause or turn-back-on couldn't be saved; "What my family can see" says so (GM-ROB-004). */
    private var pauseProblem by mutableStateOf<String?>(null)
    /** Pause cards can't arm without the call-screening role; the home screen says so (GM-PAUSE-009). */
    private var screeningRoleHeld by mutableStateOf(true)
    /** Where to go back to, and what to do, once the lock code is entered. */
    private var unlockReturn = DEST_HOME
    private var afterUnlock: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        destination = intent.getStringExtra(EXTRA_DESTINATION) ?: DEST_HOME
        // Android rebuilt this screen after taking it away (low memory, "Don't keep activities"),
        // say while the parent was in Settings turning a permission back on: come back to the
        // page they were on. Pages behind the code start again from home (GM-ROB-002).
        savedInstanceState?.getString(STATE_DESTINATION)?.takeIf { it in RESTORABLE }?.let { destination = it }
        setContent { Content() }
        handlePauseRequest(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_DESTINATION, if (destination == DEST_UNLOCK) unlockReturn else destination)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Pressing the Home button while already home always lands on the main screen.
        destination = intent.getStringExtra(EXTRA_DESTINATION) ?: DEST_HOME
        // Home pressed while Guardian is already in front may not pause and resume it, so
        // re-check here too: a permission can be taken away without leaving the home screen.
        if (container.store.current.onboardingDone) refreshAttention()
        handlePauseRequest(intent)
    }

    /** "Pause for 1 hour" from the notification: the same code check as the button on the transparency screen. */
    private fun handlePauseRequest(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_PAUSE_HOUR, false)) return
        intent.removeExtra(EXTRA_PAUSE_HOUR)
        if (container.store.current.onboardingDone) transparencyActions.onPauseHour()
    }

    override fun onResume() {
        super.onResume()
        val state = container.store.current
        if (!state.onboardingDone) {
            // Checked on every resume, not just at creation: this activity is the launcher and outlives setup,
            // and the home screen must never show as if setup had finished.
            startActivity(Intent(this, OnboardingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            return
        }
        GuardianService.start(this)
        refreshAttention()
        lifecycleScope.launch {
            container.protection.onUserActive()
            container.cloud.flushOutbox()
        }
    }

    private fun refreshAttention() {
        needsAttention = container.protection.needsAttention()
        missing = container.protection.missingCapabilities()
        screeningRoleHeld = container.capabilities.has(Capability.CALL_SCREENING)
    }

    private var askedFor: Capability? = null

    /** Android's own prompt for a runtime permission. Once the parent has said no twice it no longer shows, so then the app's Settings page opens instead. */
    private val askPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val asked = askedFor ?: return@registerForActivityResult
        askedFor = null
        val permission = container.capabilities.runtimePermission(asked)
        if (!allowed && permission != null && !shouldShowRequestPermissionRationale(permission)) openSettings(asked)
        refreshAttention()
    }

    private fun turnOn(c: Capability) {
        val permission = container.capabilities.runtimePermission(c)
        if (permission != null) {
            askedFor = c
            askPermission.launch(permission)
        } else {
            openSettings(c)
        }
    }

    private fun openSettings(c: Capability) {
        val intent = container.capabilities.settingsIntent(c) ?: container.capabilities.fallbackSettingsIntent(c)
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            runCatching { startActivity(container.capabilities.fallbackSettingsIntent(c)) }
        } catch (_: SecurityException) {
            runCatching { startActivity(container.capabilities.fallbackSettingsIntent(c)) }
        }
    }

    @Composable
    private fun Content() {
        val state by container.store.state.collectAsStateWithLifecycle()
        val requests by container.cloud.pendingRequests.collectAsStateWithLifecycle()
        var now by remember { mutableStateOf(ZonedDateTime.now()) }
        LaunchedEffect(Unit) {
            while (true) {
                now = ZonedDateTime.now()
                delay(10_000)
            }
        }
        GuardianTheme(state.config.display) {
            // The safe word, helper names and the lock code stay out of screen recordings and shares.
            SideEffect {
                if (destination in SECURE_DESTINATIONS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            BackHandler(enabled = destination != DEST_HOME) {
                pauseProblem = null
                destination = if (destination == DEST_UNLOCK) unlockReturn else DEST_HOME
            }
            when (destination) {
                DEST_APPS -> AllAppsScreen(
                    apps = state.config.allowedApps.mapNotNull { pkg -> appLabel(pkg)?.let { AppEntry(pkg, it) } }.sortedBy { it.label.lowercase() },
                    onOpen = { Launch.app(this, it.packageName) },
                    onPhoneSettings = { withCode(LockedAction.PHONE_SETTINGS) { Launch.phoneSettings(this) } },
                    onBack = { destination = DEST_HOME },
                )
                DEST_PHOTOS -> PhotosScreen(
                    photos = state.photos + state.localPhotos,
                    now = now,
                    onBack = { destination = DEST_HOME },
                    onAdd = { pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    onRemove = { photo -> lifecycleScope.launch { container.photos.remove(photo.id) } },
                )
                DEST_UNLOCK -> UnlockScreen(
                    tryUnlock = container.lock::tryUnlock,
                    onUnlocked = {
                        destination = unlockReturn
                        afterUnlock?.invoke()
                        afterUnlock = null
                    },
                    onBack = { destination = unlockReturn; afterUnlock = null },
                )
                DEST_LOCK -> LockSettingsScreen(
                    level = state.config.lock.level,
                    hasCode = state.lockCodeHash.isNotEmpty(),
                    onLevel = { level -> lifecycleScope.launch { container.protection.setLockLevel(level) } },
                    onSetCode = { code -> lifecycleScope.launch { container.lock.setCode(code) } },
                    onLockNow = {
                        lifecycleScope.launch { container.lock.relock() }
                        destination = DEST_HOME
                    },
                    onBack = { destination = DEST_TRANSPARENCY },
                )
                DEST_REMINDERS -> RemindersScreen(
                    // Same zone the alarms are set in, so each reminder's "Done" key matches the one recorded.
                    today = ReminderSchedule.zoneOf(state.config.checkIn.timezone).let { zone ->
                        ReminderSchedule.upcomingToday(state.config.reminders, now.withZoneSameInstant(zone).toLocalDate().atStartOfDay(zone))
                    },
                    done = state.remindersDone.keys,
                ) { destination = DEST_HOME }
                DEST_TRANSPARENCY -> TransparencyScreen(
                    ui = TransparencyUi(
                        items = Transparency.items(state.config),
                        helpers = state.helpers,
                        shared = state.sharedEvents,
                        changes = state.changes,
                        paused = state.isPaused(System.currentTimeMillis()),
                        pausedUntil = state.pausedUntil.takeIf { it > 0 }?.let {
                            Instant.ofEpochMilli(it).atZone(now.zone).format(DateTimeFormatter.ofPattern("h:mm a", LocalConfiguration.current.locales[0]))
                        },
                        paired = state.pairing != null,
                        lockLevel = state.config.lock.level,
                        hasCode = state.lockCodeHash.isNotEmpty(),
                        missing = missing,
                        pauseProblem = pauseProblem,
                    ),
                    actions = transparencyActions,
                )
                else -> HomeScreen(
                    ui = HomeModel.build(state, now, ::appLabel, needsAttention, requests, screeningRoleHeld),
                    now = now,
                    actions = homeActions,
                )
            }
        }
    }

    /** Android's own photo picker: no permission needed, and it includes Google Photos where the phone offers it. */
    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK)) { uris ->
        if (uris.isNotEmpty()) lifecycleScope.launch { container.photos.import(uris) }
    }

    /** Runs [block] straight away, or after the lock code when [action] needs it. */
    private fun withCode(action: LockedAction, block: () -> Unit) {
        if (!container.lock.needsCode(action)) {
            block()
            return
        }
        unlockReturn = destination
        afterUnlock = block
        destination = DEST_UNLOCK
    }

    private fun appLabel(pkg: String): String? = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()

    private val homeActions = object : HomeActions {
        override fun onTile(tile: TileUi) {
            val opened = when (tile.kind) {
                TileKind.CALL_CONTACT -> { Launch.call(this@MainActivity, tile.phone); true }
                TileKind.PHONE -> Launch.dialer(this@MainActivity)
                TileKind.MESSAGES -> Launch.messages(this@MainActivity)
                TileKind.CAMERA -> Launch.camera(this@MainActivity)
                TileKind.APP -> Launch.app(this@MainActivity, tile.target)
                TileKind.PHOTOS -> { destination = DEST_PHOTOS; true }
                TileKind.REMINDERS -> { destination = DEST_REMINDERS; true }
                TileKind.ALL_APPS -> { onAllApps(); true }
                TileKind.HELP -> { startActivity(Intent(this@MainActivity, HelpActivity::class.java)); true }
            }
            // A phone with no app for the button (Messages disabled, the camera app removed)
            // says so instead of doing nothing (GM-ROB-015).
            if (!opened) Toast.makeText(this@MainActivity, noAppMessage(tile.label), Toast.LENGTH_LONG).show()
        }

        override fun onPhoto() { destination = DEST_PHOTOS }
        override fun onShield() { destination = DEST_TRANSPARENCY }
        override fun onAllApps() = withCode(LockedAction.ALL_APPS) { destination = DEST_APPS }
        override fun onReminders() { destination = DEST_REMINDERS }
        override fun onHelperDecision(uid: String, approve: Boolean) {
            lifecycleScope.launch { runCatching { container.cloud.approveHelper(uid, approve) } }
        }
        override fun onRequestDecision(id: String, approve: Boolean) {
            val request = container.cloud.pendingRequests.value.firstOrNull { it.id == id } ?: return
            lifecycleScope.launch { runCatching { container.cloud.answerRequest(request, approve) } }
        }
    }

    private val transparencyActions = object : TransparencyActions {
        override fun onToggle(key: String, enabled: Boolean) = withCode(LockedAction.PROTECTION_SETTINGS) {
            lifecycleScope.launch { container.protection.setFeature(key, enabled) }
        }

        override fun onPauseHour() = withCode(LockedAction.PROTECTION_SETTINGS) {
            lifecycleScope.launch {
                pauseProblem = if (container.protection.pauseFor(60 * 60_000L)) null else PAUSE_NOT_SAVED
            }
        }

        override fun onResume() {
            lifecycleScope.launch {
                pauseProblem = if (container.protection.resume()) null else RESUME_NOT_SAVED
            }
        }

        override fun onRemoveHelper(helper: HelperInfo) = withCode(LockedAction.PROTECTION_SETTINGS) {
            lifecycleScope.launch { runCatching { container.cloud.removeHelper(helper.uid) } }
        }

        override fun onLockSettings() = withCode(LockedAction.LOCK_SETTINGS) { destination = DEST_LOCK }

        // No code: turning a permission back on only restores what the parent already agreed to.
        override fun onTurnOn(capability: Capability) = turnOn(capability)

        override fun onStopUsing() = withCode(LockedAction.STOP_USING) {
            lifecycleScope.launch {
                container.cloud.leaveFamily()
                container.store.update {
                    it.copy(onboardingDone = false, consent = emptyMap(), lockCodeHash = "", lockCodeSalt = "", unlockedUntil = 0, lockFailures = 0, lockRetryAt = 0)
                }
                GuardianService.stop(this@MainActivity)
                OnboardingActivity.clearProgress(this@MainActivity)
                Launch.homeSettings(this@MainActivity)
            }
        }

        override fun onBack() {
            pauseProblem = null
            destination = DEST_HOME
        }
    }

    companion object {
        /** Said when "Pause everything for 1 hour" couldn't be saved: the phone is out of space. */
        const val PAUSE_NOT_SAVED = "Guardian couldn't pause. This phone is out of space. Delete some photos or apps, then try again."
        /** Said when "Turn protection back on" couldn't be saved: still paused. */
        const val RESUME_NOT_SAVED = "Guardian couldn't turn back on. This phone is out of space. Delete some photos or apps, then try again."
        /** Said when a home button has no app on this phone to open. */
        fun noAppMessage(label: String) = "There's no app on this phone to open $label."

        const val EXTRA_DESTINATION = "destination"
        const val EXTRA_PAUSE_HOUR = "pauseHour"
        private const val STATE_DESTINATION = "destination"
        /** Pages that need no code, so they can come back as they were after Android rebuilds the screen. */
        private val RESTORABLE = setOf("home", "photos", "reminders", "transparency")
        const val DEST_HOME = "home"
        const val DEST_APPS = "apps"
        const val DEST_PHOTOS = "photos"
        const val DEST_REMINDERS = "reminders"
        const val DEST_TRANSPARENCY = "transparency"
        const val DEST_UNLOCK = "unlock"
        private const val MAX_PICK = 10
        private val SECURE_DESTINATIONS = setOf(DEST_TRANSPARENCY, DEST_UNLOCK, DEST_LOCK)
        const val DEST_LOCK = "lock"
    }
}
