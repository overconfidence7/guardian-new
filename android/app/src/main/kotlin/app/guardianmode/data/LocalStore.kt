package app.guardianmode.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import app.guardianmode.core.GuardianEvent
import app.guardianmode.core.GuardianJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

private object LocalStateSerializer : Serializer<LocalState> {
    override val defaultValue: LocalState get() = LocalState()

    override suspend fun readFrom(input: InputStream): LocalState = try {
        GuardianJson.json.decodeFromString(LocalState.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable local state", e)
    } catch (e: IllegalArgumentException) {
        throw CorruptionException("Unreadable local state", e)
    }

    override suspend fun writeTo(t: LocalState, output: OutputStream) {
        output.write(GuardianJson.json.encodeToString(LocalState.serializer(), t).encodeToByteArray())
    }
}

/** The phone's persisted state. Reads are a StateFlow; writes are atomic transforms. */
class LocalStore internal constructor(
    private val store: DataStore<LocalState>,
    scope: CoroutineScope,
) {
    constructor(context: Context, scope: CoroutineScope) : this(
        DataStoreFactory.create(
            serializer = LocalStateSerializer,
            corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler { LocalState() },
            scope = scope,
            produceFile = { File(context.filesDir, "datastore/guardian_state.json") },
        ),
        scope,
    )

    // The launcher must render the right home screen on its very first frame, so the
    // initial read blocks once at startup. The file is a few kilobytes.
    private val initial: LocalState = runBlocking { store.data.first() }

    val state: StateFlow<LocalState> = store.data.stateIn(scope, SharingStarted.Eagerly, initial)

    val current: LocalState get() = state.value

    /**
     * Writes [transform]'s result and returns it. When the phone can't write the file (its
     * storage is full), the change isn't saved and the state as it was comes back: Guardian
     * keeps running on what it had rather than crashing (GM-ROB-004).
     */
    suspend fun update(transform: (LocalState) -> LocalState): LocalState = tryUpdate(transform) ?: current

    /**
     * Like [update], but says when the change couldn't be saved: null then. For changes the
     * parent asked for, so the screen can tell them it didn't happen (GM-ROB-004).
     */
    suspend fun tryUpdate(transform: (LocalState) -> LocalState): LocalState? = try {
        store.updateData(transform)
    } catch (e: IOException) {
        Log.w(TAG, "Couldn't save Guardian's state; storage may be full", e)
        null
    }

    private companion object {
        const val TAG = "LocalStore"
    }

    /**
     * Queues an event for the family and lists it on the transparency screen. With no
     * family linked it is only listed: nothing is queued, so it can't go out later to
     * whoever joins.
     */
    suspend fun recordShared(event: GuardianEvent) = update {
        it.copy(
            outbox = if (it.pairing == null) it.outbox else (it.outbox + event).takeLast(LocalState.MAX_OUTBOX),
            sharedEvents = (listOf(event) + it.sharedEvents).take(LocalState.MAX_SHARED_HISTORY),
        )
    }

    suspend fun removeFromOutbox(ids: Set<String>) = update { s -> s.copy(outbox = s.outbox.filterNot { it.id in ids }) }
}
