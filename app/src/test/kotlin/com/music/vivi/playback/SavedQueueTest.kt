package com.music.vivi.playback

import com.music.vivi.models.MediaMetadata
import com.music.vivi.models.PersistQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import java.io.Serializable

class SavedQueueTest {
    private val track = MediaMetadata(id = "track", title = "Track", artists = emptyList(), duration = 120)
    private val queue = PersistQueue("Saved songs", listOf(track, track), 0, 1000)
    private val automix = PersistQueue("automix", listOf(track), 0, 0)
    private val snapshot = QueueSnapshot("new", queue, automix, listOf(1, 0))

    @Test
    fun checkpointKeepsTheSelectedOccurrenceOfADuplicate() {
        val saved = SavedQueue(snapshot, QueueCheckpoint("new", 1, 24_000))
        assertEquals(listOf(track, track), saved.queue.items)
        assertEquals(1, saved.queue.mediaItemIndex)
        assertEquals(24_000L, saved.queue.position)
    }

    @Test
    fun staleOrInvalidCheckpointFallsBackToTheSnapshotPosition() {
        val checkpoints = listOf(
            null,
            QueueCheckpoint("old", 1, 24_000),
            QueueCheckpoint("new", 2, 24_000),
            QueueCheckpoint("new", -1, 24_000),
            QueueCheckpoint("new", 1, -1),
        )
        checkpoints.forEach { assertSame(queue, SavedQueue(snapshot, it).queue) }
    }

    @Test
    fun shuffleAndAutomixRoundTripWithTheQueue() {
        val restored = roundTrip(snapshot) as QueueSnapshot
        val point = roundTrip(QueueCheckpoint("new", 1, 24_000)) as QueueCheckpoint
        assertEquals(listOf(1, 0), restored.shuffleOrder)
        assertEquals(automix.items, restored.automix?.items)
        assertEquals("Saved songs", restored.queue.title)
        assertEquals(1, SavedQueue(restored, point).queue.mediaItemIndex)
    }

    private fun roundTrip(value: Serializable): Any {
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(value) }
        return ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
    }
}
