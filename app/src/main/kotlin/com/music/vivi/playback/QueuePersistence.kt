/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */
package com.music.vivi.playback

import android.content.Context
import android.util.AtomicFile
import com.music.vivi.di.ApplicationScope
import com.music.vivi.models.PersistPlayerState
import com.music.vivi.models.PersistQueue
import com.music.vivi.utils.reportException
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class QueuePersistence @Inject constructor(
    @ApplicationContext context: Context,
    @ApplicationScope scope: CoroutineScope,
) {
    private val snapshotFile = AtomicFile(context.filesDir.resolve("queue_snapshot.data"))
    private val checkpointFile = AtomicFile(context.filesDir.resolve("queue_checkpoint.data"))
    private val legacyQueue = AtomicFile(context.filesDir.resolve("persistent_queue.data"))
    private val legacyAutomix = AtomicFile(context.filesDir.resolve("persistent_automix.data"))
    private val legacyState = AtomicFile(context.filesDir.resolve("persistent_player_state.data"))

    // Each update is self-contained, so replacing a pending checkpoint never drops a queue edit.
    private data class Update(val saved: SavedQueue?)
    private val updates = Channel<Update>(Channel.CONFLATED)
    @Volatile private var latest: Update? = null

    init {
        scope.launch(Dispatchers.IO) {
            var writtenRevision: String? = null
            var writtenCheckpoint: QueueCheckpoint? = null
            for ((saved) in updates) {
                runCatching {
                    if (saved == null) {
                        legacyQueue.delete()
                        legacyAutomix.delete()
                        legacyState.delete()
                        checkpointFile.delete()
                        snapshotFile.delete()
                        writtenRevision = null
                        writtenCheckpoint = null
                    } else {
                        if (saved.snapshot.revision != writtenRevision) {
                            snapshotFile.writeObject(saved.snapshot)
                            writtenRevision = saved.snapshot.revision
                            legacyQueue.delete()
                            legacyAutomix.delete()
                            legacyState.delete()
                        }
                        val checkpoint = saved.checkpoint
                        if (checkpoint != null && checkpoint != writtenCheckpoint) {
                            checkpointFile.writeObject(checkpoint)
                            writtenCheckpoint = checkpoint
                        }
                    }
                }.onFailure(::reportException)
            }
        }
    }

    internal fun save(saved: SavedQueue) {
        submit(Update(saved))
    }

    fun clear() {
        submit(Update(null))
    }

    private fun submit(update: Update) {
        latest = update
        updates.trySend(update)
    }

    internal suspend fun load(): SavedQueue? = withContext(Dispatchers.IO) {
        latest?.let { return@withContext it.saved }
        val snapshot = snapshotFile.readObject<QueueSnapshot>()
        if (snapshot != null) {
            return@withContext SavedQueue(snapshot, checkpointFile.readObject<QueueCheckpoint>())
        }

        val queue = legacyQueue.readObject<PersistQueue>() ?: return@withContext null
        val state = legacyState.readObject<PersistPlayerState>()
        val migrated = QueueSnapshot(
            revision = "legacy",
            queue = queue,
            automix = legacyAutomix.readObject<PersistQueue>(),
            shuffleOrder = null,
        )
        SavedQueue(
            migrated,
            state?.let { QueueCheckpoint(migrated.revision, it.currentMediaItemIndex, it.currentPosition) },
            state?.volume,
        )
    }

    private inline fun <reified T> AtomicFile.readObject(): T? = try {
        openRead().use { input -> ObjectInputStream(input).use { it.readObject() as T } }
    } catch (_: FileNotFoundException) {
        null
    } catch (e: Exception) {
        reportException(e)
        null
    }

    private fun AtomicFile.writeObject(value: Serializable) {
        val output = startWrite()
        try {
            val objects = ObjectOutputStream(output)
            objects.writeObject(value)
            objects.flush()
            finishWrite(output)
        } catch (e: Exception) {
            failWrite(output)
            throw e
        }
    }
}
