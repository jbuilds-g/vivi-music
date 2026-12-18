/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */
package com.music.vivi.playback

import com.music.vivi.models.PersistQueue
import java.io.Serializable

internal data class QueueSnapshot(
    val revision: String,
    val queue: PersistQueue,
    val automix: PersistQueue?,
    val shuffleOrder: List<Int>?,
) : Serializable {
    private companion object {
        const val serialVersionUID = 1L
    }
}

internal data class QueueCheckpoint(
    val revision: String,
    val index: Int,
    val position: Long,
) : Serializable {
    private companion object {
        const val serialVersionUID = 1L
    }
}

internal data class SavedQueue(
    val snapshot: QueueSnapshot,
    val checkpoint: QueueCheckpoint?,
    val legacyVolume: Float? = null,
) {
    val queue: PersistQueue
        get() {
            val base = snapshot.queue
            val point = checkpoint?.takeIf {
                it.revision == snapshot.revision && it.index in base.items.indices && it.position >= 0L
            }
            return if (point == null) base else base.copy(mediaItemIndex = point.index, position = point.position)
        }
}
