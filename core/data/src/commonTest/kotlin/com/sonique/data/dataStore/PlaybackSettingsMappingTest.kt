package com.sonique.data.dataStore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.sonique.domain.data.model.network.ProxyConfiguration
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.manager.PlaybackSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlaybackSettingsMappingTest {
    private class MemoryStore(initial: Preferences = emptyPreferences()) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = transform(data.value).also { data.value = it }
    }

    @Test fun absentPreferencesKeepAllExistingDefaults() = runTest {
        assertEquals(PlaybackSettings(), DataStoreManagerImpl(MemoryStore()).playbackSettings.first())
    }

    @Test fun singleEmissionMapsSavedPlaybackAndProxyTogether() = runTest {
        val settings = DataStoreManagerImpl(MemoryStore(preferencesOf(
            DataStoreManagerImpl.SKIP_SILENT to DataStoreManager.TRUE,
            DataStoreManagerImpl.NORMALIZE_VOLUME to DataStoreManager.TRUE,
            DataStoreManagerImpl.PLAYBACK_SPEED to 1.5f,
            DataStoreManagerImpl.PITCH to -3,
            DataStoreManagerImpl.SAVE_STATE_OF_PLAYBACK to DataStoreManager.TRUE,
            DataStoreManagerImpl.SHUFFLE_KEY to DataStoreManager.TRUE,
            DataStoreManagerImpl.REPEAT_KEY to DataStoreManager.REPEAT_ALL,
            DataStoreManagerImpl.RECENT_SONG_MEDIA_ID_KEY to "saved-track",
            DataStoreManagerImpl.RECENT_SONG_POSITION_KEY to "4321",
            DataStoreManagerImpl.MAX_SONG_CACHE_SIZE to 512,
            DataStoreManagerImpl.USING_PROXY to DataStoreManager.TRUE,
            DataStoreManagerImpl.PROXY_TYPE to DataStoreManager.PROXY_TYPE_SOCKS,
            DataStoreManagerImpl.PROXY_HOST to "localhost",
            DataStoreManagerImpl.PROXY_PORT to 1080,
        ))).playbackSettings.first()
        assertTrue(settings.skipSilence && settings.normalizeVolume && settings.shuffle && settings.savePlaybackState)
        assertEquals(1.5f, settings.speed); assertEquals(-3, settings.pitch); assertEquals(2, settings.repeatMode)
        assertEquals("saved-track", settings.recentMediaId); assertEquals(4321L, settings.recentPosition)
        assertEquals(512, settings.cacheSizeMb)
        assertEquals(ProxyConfiguration("localhost", 1080, DataStoreManager.ProxyType.PROXY_TYPE_SOCKS), settings.proxy)
    }

    @Test fun suspendingSpeedAndPitchWritesUseExistingKeys() = runTest {
        val memory = MemoryStore()
        val settings = DataStoreManagerImpl(memory)
        settings.setPlaybackSpeed(1.25f)
        settings.setPitch(4)
        assertEquals(1.25f, memory.data.value[DataStoreManagerImpl.PLAYBACK_SPEED])
        assertEquals(4, memory.data.value[DataStoreManagerImpl.PITCH])
    }
}
