package com.sonique.listentogether

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Preserve submission order even when the session dispatcher or socket suspends a send. */
internal class OrderedPlaybackSender(
    private val scope: CoroutineScope,
    private val send: suspend (PlaybackActionPayload) -> Boolean,
) {
    private val lock = SynchronizedObject()
    private var tail: Job? = null
    private val pending = mutableSetOf<Job>()

    fun submit(payload: PlaybackActionPayload): Job = synchronized(lock) {
        val previous = tail
        scope.launch {
            previous?.join()
            send(payload)
        }.also { job ->
            tail = job
            pending += job
            job.invokeOnCompletion { synchronized(lock) { pending -= job } }
        }
    }

    fun clear() = synchronized(lock) {
        pending.toList().forEach { it.cancel() }
        pending.clear()
        tail = null
    }
}
