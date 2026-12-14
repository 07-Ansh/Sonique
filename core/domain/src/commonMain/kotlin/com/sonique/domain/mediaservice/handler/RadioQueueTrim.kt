package com.sonique.domain.mediaservice.handler

import com.sonique.domain.utils.isRadioQueueId

/**
 * Bounds played history in endless radio queues so repeated appends do not degrade queue performance.
 */
object RadioQueueTrim {
    /** Kept behind the current track after a trim. Roughly two radio batches of history. */
    const val KEEP_HISTORY = 100

    /**
     * Trim only once history passes this threshold so normal track changes do not trigger a trim pass.
     */
    const val TRIM_ABOVE_HISTORY = 120

    /**
     * Whether a queue is an endless radio eligible for front-trimming.
     */
    fun appliesTo(
        playlistType: PlaylistType?,
        playlistId: String?,
    ): Boolean =
        playlistType == PlaylistType.RADIO &&
            playlistId != null &&
            playlistId.isRadioQueueId() &&
            !playlistId.removePrefix("VL").startsWith("RDCLAK")

    /**
     * How many played tracks to drop from the front of a radio queue, or 0 when no trim is needed.
     */
    fun countToDropFromFront(
        currentIndex: Int,
        queueSize: Int,
    ): Int {
        if (currentIndex <= TRIM_ABOVE_HISTORY) return 0
        if (queueSize <= KEEP_HISTORY || currentIndex >= queueSize) return 0
        return (currentIndex - KEEP_HISTORY).coerceAtMost(queueSize - 1)
    }

    /**
     * Returns [queue] with [removedIds] dropped from the front if they still match positionally, or null if the queue changed in between.
     */
    fun <T> afterFrontRemoved(
        queue: List<T>,
        removedIds: List<String>,
        idOf: (T) -> String,
    ): List<T>? {
        if (removedIds.size > queue.size) return null
        for (i in removedIds.indices) {
            if (idOf(queue[i]) != removedIds[i]) return null
        }
        return queue.drop(removedIds.size)
    }
}
