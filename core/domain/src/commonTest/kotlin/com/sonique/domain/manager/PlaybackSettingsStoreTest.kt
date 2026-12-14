package com.sonique.domain.manager

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackSettingsStoreTest {
    @Test fun delayedReadDoesNotBlockDispatcher() = runTest {
        val store = PlaybackSettingsStore(flow { delay(1000); emit(PlaybackSettings(speed = 1.5f)) }, backgroundScope)
        val pending = async { store.awaitLoaded() }
        var responsive = false
        val other = async { responsive = true }
        runCurrent()
        assertTrue(responsive)
        assertFalse(pending.isCompleted)
        assertEquals(PlaybackSettingsState.Loading, store.state.value)
        assertEquals(1.5f, pending.await().speed)
        other.await()
    }

    @Test fun changesPropagateAsCompleteSnapshots() = runTest {
        val source = MutableStateFlow(PlaybackSettings(speed = 1.2f, pitch = 3))
        val store = PlaybackSettingsStore(source, backgroundScope)
        runCurrent()
        assertEquals(source.value, store.awaitLoaded())
        source.value = source.value.copy(speed = 1.8f, pitch = -2, skipSilence = true)
        runCurrent()
        assertEquals(source.value, store.current)
    }

    @Test fun readFailureIsExposedWithoutDefaultsAndCanRecover() = runTest {
        var fail = true
        val store = PlaybackSettingsStore(flow {
            if (fail) throw IllegalStateException("read failure")
            emit(PlaybackSettings(speed = 1.4f))
        }, backgroundScope)
        runCurrent()
        assertFailsWith<IllegalStateException> { store.awaitLoaded() }
        assertEquals(null, store.current)
        fail = false
        testScheduler.advanceTimeBy(1001)
        runCurrent()
        assertEquals(1.4f, store.awaitLoaded().speed)
    }
}
