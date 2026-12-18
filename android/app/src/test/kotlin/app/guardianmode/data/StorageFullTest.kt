package app.guardianmode.data

import androidx.datastore.core.DataStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.guardianmode.core.EventType
import app.guardianmode.core.GuardianEvent
import app.guardianmode.core.Severity
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException

/**
 * qa/antigravity/cases/16-robustness.md GM-ROB-004: with the phone's storage full, saving
 * Guardian's state fails with an IOException ("Inoperable file ... guardian_state.json.tmp").
 * That used to crash Guardian on every write (the daily host check, API 29); now the write is
 * dropped and Guardian keeps the state it had.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class StorageFullTest {

    /** A DataStore whose disk is full: it reads fine, every write throws. */
    private class FullDisk(initial: LocalState) : DataStore<LocalState> {
        override val data: Flow<LocalState> = MutableStateFlow(initial)
        override suspend fun updateData(transform: suspend (t: LocalState) -> LocalState): LocalState =
            throw IOException("Inoperable file: canonical[guardian_state.json.tmp] freeSpace[0]")
    }

    @Test fun gm_rob_004_fullStorageDropsTheWriteInsteadOfCrashing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val before = LocalState(onboardingDone = true)
            val store = LocalStore(FullDisk(before), scope)

            val after = store.update { it.copy(onboardingDone = false) }
            store.recordShared(GuardianEvent("e1", EventType.PAUSE_SHOWN, 0, Severity.NOTICE))

            assertThat(after).isEqualTo(before)
            assertThat(store.current).isEqualTo(before)
        } finally {
            scope.cancel()
        }
    }

    /** GM-ROB-004: "Pause everything for 1 hour" with the disk full reports that nothing changed. */
    @Test fun gm_rob_004_pauseThatCouldntBeSavedSaysSo() = runBlocking {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        app.guardianmode.protection.Notifications.createChannels(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = LocalStore(FullDisk(LocalState(onboardingDone = true)), scope)
            val capabilities = app.guardianmode.protection.Capabilities(context)
            val lock = app.guardianmode.protection.LockManager(context, store)
            val brain = app.guardianmode.protection.GuardianBrain(store, app.guardianmode.protection.CardLauncher(context, capabilities), capabilities, lock, scope)
            val controller = app.guardianmode.protection.ProtectionController(
                context, store, app.guardianmode.cloud.CloudSync(context, store, scope), capabilities,
                app.guardianmode.protection.InstallWatcher(context), brain,
            )

            assertThat(store.tryUpdate { it.copy(pausedUntil = 1) }).isNull()
            assertThat(controller.pauseFor(60 * 60_000L)).isFalse()
            assertThat(controller.resume()).isFalse()
            assertThat(store.current.pausedUntil).isEqualTo(0L)
        } finally {
            scope.cancel()
        }
    }
}

