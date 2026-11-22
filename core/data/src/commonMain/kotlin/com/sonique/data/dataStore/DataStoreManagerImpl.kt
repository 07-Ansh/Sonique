package com.sonique.data.dataStore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.sonique.common.SELECTED_LANGUAGE
import com.sonique.common.SUPPORTED_LANGUAGE
import com.sonique.common.SponsorBlockType
import com.sonique.domain.data.model.network.ProxyConfiguration
import com.sonique.domain.data.player.EightDDirection
import com.sonique.domain.data.player.EightDEffect
import com.sonique.domain.data.player.ReverbPreset
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.manager.PlaybackSettings
import com.sonique.domain.manager.DataStoreManager.Values.FALSE
import com.sonique.domain.manager.DataStoreManager.Values.GITHUB
import com.sonique.domain.manager.DataStoreManager.Values.LOCAL_PLAYLIST_FILTER_OLDER_FIRST
import com.sonique.domain.manager.DataStoreManager.Values.LRCLIB
import com.sonique.domain.manager.DataStoreManager.Values.PROXY_TYPE_HTTP
import com.sonique.domain.manager.DataStoreManager.Values.PROXY_TYPE_SOCKS
import com.sonique.domain.manager.DataStoreManager.Values.REPEAT_ALL
import com.sonique.domain.manager.DataStoreManager.Values.REPEAT_MODE_OFF
import com.sonique.domain.manager.DataStoreManager.Values.REPEAT_ONE
import com.sonique.domain.manager.DataStoreManager.Values.TRUE
import com.sonique.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import com.sonique.common.QUALITY as COMMON_QUALITY

internal class DataStoreManagerImpl(
    private val settingsDataStore: DataStore<Preferences>,
) : DataStoreManager {
    override val playbackSettings: Flow<PlaybackSettings> = settingsDataStore.data.map { p ->
        PlaybackSettings(
            skipSilence = (p[SKIP_SILENT] ?: FALSE) == TRUE,
            normalizeVolume = (p[NORMALIZE_VOLUME] ?: FALSE) == TRUE,
            savePlaybackState = (p[SAVE_STATE_OF_PLAYBACK] ?: FALSE) == TRUE,
            shuffle = (p[SHUFFLE_KEY] ?: FALSE) == TRUE,
            repeatMode = when (p[REPEAT_KEY] ?: REPEAT_MODE_OFF) { REPEAT_ONE -> 1; REPEAT_ALL -> 2; else -> 0 },
            speed = p[PLAYBACK_SPEED] ?: 1f,
            pitch = p[PITCH] ?: 0,
            cacheSizeMb = p[MAX_SONG_CACHE_SIZE] ?: 2048,
            proxy = if ((p[USING_PROXY] ?: FALSE) == TRUE) ProxyConfiguration(
                p[PROXY_HOST] ?: "", p[PROXY_PORT] ?: 8000,
                if (p[PROXY_TYPE] == PROXY_TYPE_SOCKS) DataStoreManager.ProxyType.PROXY_TYPE_SOCKS
                else DataStoreManager.ProxyType.PROXY_TYPE_HTTP,
            ) else null,
            saveRecentSong = (p[SAVE_RECENT_SONG] ?: TRUE) == TRUE,
            recentMediaId = p[RECENT_SONG_MEDIA_ID_KEY] ?: "",
            recentPosition = (p[RECENT_SONG_POSITION_KEY] ?: "0").toLongOrNull() ?: 0,
            playlistName = p[FROM_SAVED_PLAYLIST] ?: "",
            endlessQueue = (p[ENDLESS_QUEUE] ?: FALSE) == TRUE,
            killServiceOnExit = (p[KILL_SERVICE_ON_EXIT] ?: TRUE) == TRUE,
            keepServiceAlive = (p[KEEP_SERVICE_ALIVE] ?: FALSE) == TRUE,
            autoCheckForUpdates = (p[AUTO_CHECK_FOR_UPDATES] ?: TRUE) == TRUE,
            combineLiked = (p[COMBINE_LOCAL_AND_YOUTUBE_LIKED] ?: FALSE) == TRUE,
            crossfadeEnabled = (p[CROSSFADE_ENABLED] ?: FALSE) == TRUE,
            crossfadeDurationMs = p[CROSSFADE_DURATION] ?: 5000,
            crossfadeDjMode = (p[CROSSFADE_DJ_MODE] ?: TRUE) == TRUE,
            crossfadeSkipAlbum = (p[CROSSFADE_SKIP_ALBUM] ?: FALSE) == TRUE,
            audioEffects = com.sonique.domain.data.player.AudioEffects(
                delay = if ((p[DELAY_ENABLED] ?: FALSE) == TRUE) com.sonique.domain.data.player.DelayEffect(
                    p[DELAY_TIME_MS]?.toIntOrNull() ?: 400, p[DELAY_FEEDBACK]?.toFloatOrNull() ?: 0.45f, p[DELAY_MIX]?.toFloatOrNull() ?: 0.3f,
                ) else null,
                reverb = if ((p[REVERB_ENABLED] ?: FALSE) == TRUE) com.sonique.domain.data.player.ReverbEffect(
                    runCatching { ReverbPreset.valueOf(p[REVERB_PRESET] ?: ReverbPreset.HALL.name) }.getOrDefault(ReverbPreset.HALL),
                    p[REVERB_MIX]?.toFloatOrNull() ?: 0.35f,
                ) else null,
            ),
        )
    }

    override val appVersion: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[APP_VERSION] ?: ""
        }

    override suspend fun setAppVersion(version: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[APP_VERSION] = version
            }
        }
    }

    override val lastVersionCode: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[LAST_VERSION_CODE] ?: 0
        }

    override suspend fun setLastVersionCode(code: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LAST_VERSION_CODE] = code
            }
        }
    }

    override val openAppTime: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[OPEN_APP_TIME] ?: 0
        }

    override suspend fun openApp() {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[OPEN_APP_TIME] = openAppTime.first() + 1
            }
        }
    }

    override suspend fun resetOpenAppTime() {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[OPEN_APP_TIME] = 0
            }
        }
    }

    override suspend fun doneOpenAppTime() {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[OPEN_APP_TIME] = 31
            }
        }
    }

    override val location: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[LOCATION] ?: "IN"
        }

    override suspend fun setLocation(location: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LOCATION] = location
            }
        }
    }

    override val quality: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[QUALITY] ?: COMMON_QUALITY.items[0].toString()
        }

    override suspend fun setQuality(quality: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[QUALITY] = quality
            }
        }
    }

    override val downloadQuality: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[DOWNLOAD_QUALITY] ?: COMMON_QUALITY.items[0].toString()
        }

    override suspend fun setDownloadQuality(quality: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[DOWNLOAD_QUALITY] = quality
            }
        }
    }



    override val language: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[stringPreferencesKey(SELECTED_LANGUAGE)] ?: SUPPORTED_LANGUAGE.codes.first()
        }

    override fun getString(key: String): Flow<String?> =
        settingsDataStore.data.map { preferences ->
            preferences[stringPreferencesKey(key)]
        }

    override suspend fun putString(
        key: String,
        value: String,
    ) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[stringPreferencesKey(key)] = value
            }
        }
    }

    override val loggedIn: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[LOGGED_IN] ?: FALSE
        }

    override val cookie: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[COOKIE] ?: ""
        }

    override val pageId: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[PAGE_ID] ?: ""
        }

    override suspend fun setCookie(
        cookie: String,
        pageId: String?,
    ) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[COOKIE] = cookie
                settings[PAGE_ID] = pageId ?: ""
            }
        }
    }

    override suspend fun setLoggedIn(logged: Boolean) {
        withContext(Dispatchers.IO) {
            if (logged) {
                settingsDataStore.edit { settings ->
                    settings[LOGGED_IN] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[LOGGED_IN] = FALSE
                }
            }
        }
    }

    override val normalizeVolume: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[NORMALIZE_VOLUME] ?: FALSE
        }

    override suspend fun setNormalizeVolume(normalize: Boolean) {
        withContext(Dispatchers.IO) {
            if (normalize) {
                settingsDataStore.edit { settings ->
                    settings[NORMALIZE_VOLUME] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[NORMALIZE_VOLUME] = FALSE
                }
            }
        }
    }

    override val skipSilent: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SKIP_SILENT] ?: FALSE
        }

    override suspend fun setSkipSilent(skip: Boolean) {
        withContext(Dispatchers.IO) {
            if (skip) {
                settingsDataStore.edit { settings ->
                    settings[SKIP_SILENT] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SKIP_SILENT] = FALSE
                }
            }
        }
    }

    override val saveStateOfPlayback: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SAVE_STATE_OF_PLAYBACK] ?: FALSE
        }

    override suspend fun setSaveStateOfPlayback(save: Boolean) {
        withContext(Dispatchers.IO) {
            if (save) {
                settingsDataStore.edit { settings ->
                    settings[SAVE_STATE_OF_PLAYBACK] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SAVE_STATE_OF_PLAYBACK] = FALSE
                }
            }
        }
    }

    override val shuffleKey: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SHUFFLE_KEY] ?: FALSE
        }
    override val repeatKey: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[REPEAT_KEY] ?: REPEAT_MODE_OFF
        }

    override suspend fun recoverShuffleAndRepeatKey(
        shuffle: Boolean,
        repeat: Int,
    ) {
        withContext(Dispatchers.IO) {
            if (shuffle) {
                settingsDataStore.edit { settings ->
                    settings[SHUFFLE_KEY] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SHUFFLE_KEY] = FALSE
                }
            }
            settingsDataStore.edit { settings ->
                settings[REPEAT_KEY] =
                    when (repeat) {
                        1 -> REPEAT_ONE
                        2 -> REPEAT_ALL
                        0 -> REPEAT_MODE_OFF
                        else -> REPEAT_MODE_OFF
                    }
            }
        }
    }

    override val saveRecentSongAndQueue: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SAVE_RECENT_SONG] ?: TRUE
        }

    override suspend fun setSaveRecentSongAndQueue(save: Boolean) {
        withContext(Dispatchers.IO) {
            if (save) {
                settingsDataStore.edit { settings ->
                    settings[SAVE_RECENT_SONG] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SAVE_RECENT_SONG] = FALSE
                }
            }
        }
    }

    override val recentMediaId =
        settingsDataStore.data.map { preferences ->
            preferences[RECENT_SONG_MEDIA_ID_KEY] ?: ""
        }
    override val recentPosition =
        settingsDataStore.data.map { preferences ->
            preferences[RECENT_SONG_POSITION_KEY] ?: "0"
        }

    override suspend fun saveRecentSong(
        mediaId: String,
        position: Long,
    ) {
        Logger.w("saveRecentSong", "$mediaId $position")
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[RECENT_SONG_MEDIA_ID_KEY] = mediaId
                settings[RECENT_SONG_POSITION_KEY] = position.toString()
            }
        }
    }

    override val playlistFromSaved =
        settingsDataStore.data.map { preferences ->
            preferences[FROM_SAVED_PLAYLIST] ?: ""
        }

    override suspend fun setPlaylistFromSaved(playlist: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[FROM_SAVED_PLAYLIST] = playlist
            }
        }
    }

    override val sendBackToGoogle =
        settingsDataStore.data.map { preferences ->
            preferences[SEND_BACK_TO_GOOGLE] ?: TRUE
        }

    override suspend fun setSendBackToGoogle(send: Boolean) {
        withContext(Dispatchers.IO) {
            if (send) {
                settingsDataStore.edit { settings ->
                    settings[SEND_BACK_TO_GOOGLE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SEND_BACK_TO_GOOGLE] = FALSE
                }
            }
        }
    }

    override val sponsorBlockEnabled =
        settingsDataStore.data.map { preferences ->
            preferences[SPONSOR_BLOCK_ENABLED] ?: FALSE
        }

    override suspend fun setSponsorBlockEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            if (enabled) {
                settingsDataStore.edit { settings ->
                    settings[SPONSOR_BLOCK_ENABLED] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SPONSOR_BLOCK_ENABLED] = FALSE
                }
            }
        }
    }

    override suspend fun getSponsorBlockCategories(): ArrayList<String> {
        val list: ArrayList<String> = arrayListOf()
        for (category in SponsorBlockType.toList()) {
            val isEnabled = getString(category.value).first()
            if (isEnabled == TRUE) {
                list.add(category.value)
            }
        }
        return list
    }

    override suspend fun setSponsorBlockCategories(categories: ArrayList<String>) {
        withContext(Dispatchers.IO) {
            Logger.w("setSponsorBlockCategories", categories.toString())
            for (category in categories) {
                settingsDataStore.edit { settings ->
                    settings[stringPreferencesKey(category)] = TRUE
                }
            }
            SponsorBlockType.toList().filter { !categories.contains(it.value) }.forEach { category ->
                settingsDataStore.edit { settings ->
                    settings[stringPreferencesKey(category.value)] = FALSE
                }
            }
        }
    }

    override val enableTranslateLyric =
        settingsDataStore.data.map { preferences ->
            preferences[USE_TRANSLATION_LANGUAGE] ?: FALSE
        }

    override suspend fun setEnableTranslateLyric(enable: Boolean) {
        withContext(Dispatchers.IO) {
            if (enable) {
                settingsDataStore.edit { settings ->
                    settings[USE_TRANSLATION_LANGUAGE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[USE_TRANSLATION_LANGUAGE] = FALSE
                }
            }
        }
    }

    override val lyricsProvider =
        settingsDataStore.data.map { preferences ->
            preferences[LYRICS_PROVIDER] ?: LRCLIB
        }

    override suspend fun setLyricsProvider(provider: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LYRICS_PROVIDER] = provider
            }
        }
    }

    override val lyricsAutoFallback =
        settingsDataStore.data.map { preferences ->
            preferences[LYRICS_AUTO_FALLBACK] ?: true
        }

    override suspend fun setLyricsAutoFallback(enable: Boolean) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LYRICS_AUTO_FALLBACK] = enable
            }
        }
    }

    override val translationLanguage =
        settingsDataStore.data.map { preferences ->
            val languageValue = language.first()
            preferences[TRANSLATION_LANGUAGE] ?: if (languageValue.length >= 2) {
                languageValue
                    .substring(0..1)
            } else {
                "en"
            }
        }

    override suspend fun setTranslationLanguage(language: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[TRANSLATION_LANGUAGE] = language
            }
        }
    }

    override val useAITranslation =
        settingsDataStore.data.map { preferences ->
            preferences[USE_AI_TRANSLATION] ?: FALSE
        }

    override suspend fun setUseAITranslation(use: Boolean) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[USE_AI_TRANSLATION] = if (use) TRUE else FALSE
            }
        }
    }

    override val aiProvider =
        settingsDataStore.data.map { preferences ->
            preferences[AI_PROVIDER] ?: DataStoreManager.AI_PROVIDER_GEMINI
        }

    override suspend fun setAIProvider(provider: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[AI_PROVIDER] = provider
            }
        }
    }

    override val aiApiKey =
        settingsDataStore.data.map { preferences ->
            preferences[AI_API_KEY] ?: ""
        }

    override suspend fun setAIApiKey(apiKey: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[AI_API_KEY] = apiKey
            }
        }
    }

    override val customModelId =
        settingsDataStore.data.map { preferences ->
            preferences[CUSTOM_MODEL_ID] ?: ""
        }

    override suspend fun setCustomModelId(modelId: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[CUSTOM_MODEL_ID] = modelId
            }
        }
    }

    override val customOpenAIBaseUrl =
        settingsDataStore.data.map { preferences ->
            preferences[CUSTOM_OPENAI_BASE_URL] ?: ""
        }

    override suspend fun setCustomOpenAIBaseUrl(baseUrl: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[CUSTOM_OPENAI_BASE_URL] = baseUrl
            }
        }
    }

    override val customOpenAIHeaders =
        settingsDataStore.data.map { preferences ->
            preferences[CUSTOM_OPENAI_HEADERS] ?: ""
        }

    override suspend fun setCustomOpenAIHeaders(headers: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[CUSTOM_OPENAI_HEADERS] = headers
            }
        }
    }


    override val maxSongCacheSize =
        settingsDataStore.data.map { preferences ->
            preferences[MAX_SONG_CACHE_SIZE] ?: 2048
        }

    override suspend fun setMaxSongCacheSize(size: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[MAX_SONG_CACHE_SIZE] = size
            }
        }
    }



    override val playerVolume: Flow<Float> =
        settingsDataStore.data.map { preferences ->
            preferences[PLAYER_VOLUME] ?: 1.0f
        }

    override suspend fun setPlayerVolume(volume: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PLAYER_VOLUME] = volume.coerceIn(0f, 1f)
            }
        }
    }

    override val watchVideoInsteadOfPlayingAudio =
        settingsDataStore.data.map { preferences ->
            preferences[WATCH_VIDEO_INSTEAD_OF_PLAYING_AUDIO] ?: FALSE
        }

    override suspend fun setWatchVideoInsteadOfPlayingAudio(watch: Boolean) {
        withContext(Dispatchers.IO) {
            if (watch) {
                settingsDataStore.edit { settings ->
                    settings[WATCH_VIDEO_INSTEAD_OF_PLAYING_AUDIO] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[WATCH_VIDEO_INSTEAD_OF_PLAYING_AUDIO] = FALSE
                }
            }
        }
    }

    override val videoQuality =
        settingsDataStore.data.map { preferences ->
            preferences[VIDEO_QUALITY] ?: "720p"
        }

    override suspend fun setVideoQuality(quality: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[VIDEO_QUALITY] = quality
            }
        }
    }

    override val videoDownloadQuality =
        settingsDataStore.data.map { preferences ->
            preferences[VIDEO_DOWNLOAD_QUALITY] ?: "720p"
        }

    override suspend fun setVideoDownloadQuality(quality: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[VIDEO_DOWNLOAD_QUALITY] = quality
            }
        }
    }



    override val spdc =
        settingsDataStore.data.map { preferences ->
            preferences[SPDC] ?: ""
        }

    override suspend fun setSpdc(spdc: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SPDC] = spdc
            }
        }
    }

    override val spotifyLyrics: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SPOTIFY_LYRICS] ?: FALSE
        }

    override suspend fun setSpotifyLyrics(spotifyLyrics: Boolean) {
        withContext(Dispatchers.IO) {
            if (spotifyLyrics) {
                settingsDataStore.edit { settings ->
                    settings[SPOTIFY_LYRICS] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SPOTIFY_LYRICS] = FALSE
                }
            }
        }
    }

    override val spotifyCanvas: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SPOTIFY_CANVAS] ?: FALSE
        }

    override suspend fun setSpotifyCanvas(spotifyCanvas: Boolean) {
        withContext(Dispatchers.IO) {
            if (spotifyCanvas) {
                settingsDataStore.edit { settings ->
                    settings[SPOTIFY_CANVAS] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SPOTIFY_CANVAS] = FALSE
                }
            }
        }
    }

    override val spotifyClientToken: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SPOTIFY_CLIENT_TOKEN] ?: ""
        }

    override suspend fun setSpotifyClientToken(token: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SPOTIFY_CLIENT_TOKEN] = token
            }
        }
    }

    override val spotifyClientTokenExpires: Flow<Long> =
        settingsDataStore.data.map { preferences ->
            preferences[SPOTIFY_CLIENT_TOKEN_EXPIRES] ?: 0
        }

    override suspend fun setSpotifyClientTokenExpires(expires: Long) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SPOTIFY_CLIENT_TOKEN_EXPIRES] = expires
            }
        }
    }

    override val spotifyPersonalToken: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SPOTIFY_PERSONAL_TOKEN] ?: ""
        }

    override suspend fun setSpotifyPersonalToken(token: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SPOTIFY_PERSONAL_TOKEN] = token
            }
        }
    }

    override val spotifyPersonalTokenExpires: Flow<Long> =
        settingsDataStore.data.map { preferences ->
            preferences[SPOTIFY_PERSONAL_TOKEN_EXPIRES] ?: 0
        }

    override suspend fun setSpotifyPersonalTokenExpires(expires: Long) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SPOTIFY_PERSONAL_TOKEN_EXPIRES] = expires
            }
        }
    }

    override val homeLimit: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[HOME_LIMIT] ?: 5
        }

    override suspend fun setHomeLimit(limit: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[HOME_LIMIT] = limit
            }
        }
    }

    override val chartKey =
        settingsDataStore.data.map { preferences ->
            preferences[CHART_KEY] ?: "ZZ"
        }

    override suspend fun setChartKey(key: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[CHART_KEY] = key
            }
        }
    }

    override val translucentBottomBar =
        settingsDataStore.data.map { preferences ->
            preferences[TRANSLUCENT_BOTTOM_BAR] ?: FALSE
        }

    override suspend fun setTranslucentBottomBar(translucent: Boolean) {
        withContext(Dispatchers.IO) {
            if (translucent) {
                settingsDataStore.edit { settings ->
                    settings[TRANSLUCENT_BOTTOM_BAR] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[TRANSLUCENT_BOTTOM_BAR] = FALSE
                }
            }
        }
    }

    override val usingProxy =
        settingsDataStore.data.map { preferences ->
            preferences[USING_PROXY] ?: FALSE
        }

    override suspend fun setUsingProxy(usingProxy: Boolean) {
        withContext(Dispatchers.IO) {
            if (usingProxy) {
                settingsDataStore.edit { settings ->
                    settings[USING_PROXY] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[USING_PROXY] = FALSE
                }
            }
        }
    }

    override val proxyType =
        settingsDataStore.data
            .map { preferences ->
                preferences[PROXY_TYPE]
            }.map {
                when (it) {
                    PROXY_TYPE_HTTP -> DataStoreManager.ProxyType.PROXY_TYPE_HTTP
                    PROXY_TYPE_SOCKS -> DataStoreManager.ProxyType.PROXY_TYPE_SOCKS
                    else -> DataStoreManager.ProxyType.PROXY_TYPE_HTTP
                }
            }

    override suspend fun setProxyType(proxyType: DataStoreManager.ProxyType) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PROXY_TYPE] =
                    when (proxyType) {
                        DataStoreManager.ProxyType.PROXY_TYPE_HTTP -> PROXY_TYPE_HTTP
                        DataStoreManager.ProxyType.PROXY_TYPE_SOCKS -> PROXY_TYPE_SOCKS
                    }
            }
        }
    }

    override val proxyHost =
        settingsDataStore.data.map { preferences ->
            preferences[PROXY_HOST] ?: ""
        }

    override suspend fun setProxyHost(proxyHost: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PROXY_HOST] = proxyHost
            }
        }
    }

    override val proxyPort =
        settingsDataStore.data.map { preferences ->
            preferences[PROXY_PORT] ?: 8000
        }

    override suspend fun setProxyPort(proxyPort: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PROXY_PORT] = proxyPort
            }
        }
    }

    override val endlessQueue =
        settingsDataStore.data.map { preferences ->
            preferences[ENDLESS_QUEUE] ?: FALSE
        }

    override suspend fun setEndlessQueue(endlessQueue: Boolean) {
        withContext(Dispatchers.IO) {
            if (endlessQueue) {
                settingsDataStore.edit { settings ->
                    settings[ENDLESS_QUEUE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[ENDLESS_QUEUE] = FALSE
                }
            }
        }
    }

    override val keepYouTubePlaylistOffline: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[KEEP_YOUTUBE_PLAYLIST_OFFLINE] ?: FALSE
        }

    override suspend fun setKeepYouTubePlaylistOffline(keep: Boolean) {
        withContext(Dispatchers.IO) {
            if (keep) {
                settingsDataStore.edit { settings ->
                    settings[KEEP_YOUTUBE_PLAYLIST_OFFLINE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[KEEP_YOUTUBE_PLAYLIST_OFFLINE] = FALSE
                }
            }
        }
    }

    override val combineLocalAndYouTubeLiked: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[COMBINE_LOCAL_AND_YOUTUBE_LIKED] ?: FALSE
        }

    override suspend fun setCombineLocalAndYouTubeLiked(combine: Boolean) {
        withContext(Dispatchers.IO) {
            if (combine) {
                settingsDataStore.edit { settings ->
                    settings[COMBINE_LOCAL_AND_YOUTUBE_LIKED] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[COMBINE_LOCAL_AND_YOUTUBE_LIKED] = FALSE
                }
            }
        }
    }

    override val shouldShowLogInRequiredAlert =
        settingsDataStore.data.map { preferences ->
            preferences[SHOULD_SHOW_LOG_IN_REQUIRED_ALERT] ?: TRUE
        }

    override suspend fun setShouldShowLogInRequiredAlert(shouldShow: Boolean) {
        withContext(Dispatchers.IO) {
            if (shouldShow) {
                settingsDataStore.edit { settings ->
                    settings[SHOULD_SHOW_LOG_IN_REQUIRED_ALERT] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SHOULD_SHOW_LOG_IN_REQUIRED_ALERT] = FALSE
                }
            }
        }
    }

    override val autoCheckForUpdates =
        settingsDataStore.data.map { preferences ->
            preferences[AUTO_CHECK_FOR_UPDATES] ?: TRUE
        }

    override suspend fun setAutoCheckForUpdates(autoCheck: Boolean) {
        withContext(Dispatchers.IO) {
            if (autoCheck) {
                settingsDataStore.edit { settings ->
                    settings[AUTO_CHECK_FOR_UPDATES] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[AUTO_CHECK_FOR_UPDATES] = FALSE
                }
            }
        }
    }

    override val updateChannel =
        settingsDataStore.data.map { preferences ->
            preferences[UPDATE_CHANNEL] ?: GITHUB
        }

    override suspend fun setUpdateChannel(channel: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[UPDATE_CHANNEL] = channel
            }
        }
    }

    override val blurFullscreenLyrics =
        settingsDataStore.data.map { preferences ->
            preferences[BLUR_FULLSCREEN_LYRICS] ?: FALSE
        }

    override suspend fun setBlurFullscreenLyrics(blur: Boolean) {
        withContext(Dispatchers.IO) {
            if (blur) {
                settingsDataStore.edit { settings ->
                    settings[BLUR_FULLSCREEN_LYRICS] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[BLUR_FULLSCREEN_LYRICS] = FALSE
                }
            }
        }
    }

    override val playbackSpeed =
        settingsDataStore.data.map { preferences ->
            preferences[PLAYBACK_SPEED] ?: 1.0f
        }

    override suspend fun setPlaybackSpeed(speed: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PLAYBACK_SPEED] = speed
            }
        }
    }

    override val pitch =
        settingsDataStore.data.map { preferences ->
            preferences[PITCH] ?: 0
        }

    override suspend fun setPitch(pitch: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PITCH] = pitch
            }
        }
    }

    override val dataSyncId =
        settingsDataStore.data.map { preferences ->
            preferences[DATA_SYNC_ID] ?: ""
        }

    override suspend fun setDataSyncId(dataSyncId: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[DATA_SYNC_ID] = dataSyncId
            }
        }
    }

    override val visitorData =
        settingsDataStore.data.map { preferences ->
            preferences[VISITOR_DATA] ?: ""
        }

    override suspend fun setVisitorData(visitorData: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[VISITOR_DATA] = visitorData
            }
        }
    }


    override val localPlaylistFilter: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[LOCAL_PLAYLIST_FILTER] ?: LOCAL_PLAYLIST_FILTER_OLDER_FIRST
        }

    override suspend fun setLocalPlaylistFilter(filter: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LOCAL_PLAYLIST_FILTER] = filter
            }
        }
    }

    override val killServiceOnExit: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[KILL_SERVICE_ON_EXIT] ?: TRUE
        }

    override suspend fun setKillServiceOnExit(kill: Boolean) {
        withContext(Dispatchers.IO) {
            if (kill) {
                settingsDataStore.edit { settings ->
                    settings[KILL_SERVICE_ON_EXIT] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[KILL_SERVICE_ON_EXIT] = FALSE
                }
            }
        }
    }

    override val keepServiceAlive: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[KEEP_SERVICE_ALIVE] ?: FALSE
        }

    override suspend fun setKeepServiceAlive(keep: Boolean) {
        withContext(Dispatchers.IO) {
            if (keep) {
                settingsDataStore.edit { settings ->
                    settings[KEEP_SERVICE_ALIVE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[KEEP_SERVICE_ALIVE] = FALSE
                }
            }
        }
    }

    override val crossfadeEnabled: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[CROSSFADE_ENABLED] ?: FALSE
        }

    override suspend fun setCrossfadeEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            if (enabled) {
                settingsDataStore.edit { settings ->
                    settings[CROSSFADE_ENABLED] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[CROSSFADE_ENABLED] = FALSE
                }
            }
        }
    }

    override val crossfadeDuration: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[CROSSFADE_DURATION] ?: 5000
        }

    override suspend fun setCrossfadeDuration(duration: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[CROSSFADE_DURATION] = duration
            }
        }
    }

    override val crossfadeDjMode: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[CROSSFADE_DJ_MODE] ?: TRUE
        }

    override suspend fun setCrossfadeDjMode(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            if (enabled) {
                settingsDataStore.edit { settings ->
                    settings[CROSSFADE_DJ_MODE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[CROSSFADE_DJ_MODE] = FALSE
                }
            }
        }
    }

    override val crossfadeSkipAlbum: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[CROSSFADE_SKIP_ALBUM] ?: FALSE
        }

    override suspend fun setCrossfadeSkipAlbum(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            if (enabled) {
                settingsDataStore.edit { settings ->
                    settings[CROSSFADE_SKIP_ALBUM] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[CROSSFADE_SKIP_ALBUM] = FALSE
                }
            }
        }
    }

    override val youtubeSubtitleLanguage =
        settingsDataStore.data.map { preferences ->
            val languageValue = language.first()
            preferences[YOUTUBE_SUBTITLE_LANGUAGE] ?: if (languageValue.length >= 2) {
                languageValue
                    .substring(0..1)
            } else {
                "en"
            }
        }

    override suspend fun setYoutubeSubtitleLanguage(language: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[YOUTUBE_SUBTITLE_LANGUAGE] = language
            }
        }
    }

    override val preferredAudioLanguage =
        settingsDataStore.data.map { preferences ->
            preferences[PREFERRED_AUDIO_LANGUAGE] ?: ""
        }

    override suspend fun setPreferredAudioLanguage(language: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PREFERRED_AUDIO_LANGUAGE] = language.trim()
            }
        }
    }



    override val backupDownloaded: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[BACKUP_DOWNLOADED] ?: FALSE
        }

    override suspend fun setBackupDownloaded(backupDownloaded: Boolean) {
        withContext(Dispatchers.IO) {
            if (backupDownloaded) {
                settingsDataStore.edit { settings ->
                    settings[BACKUP_DOWNLOADED] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[BACKUP_DOWNLOADED] = FALSE
                }
            }
        }
    }

    override val smartDownloadsEnabled: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SMART_DOWNLOADS_ENABLED] ?: FALSE
        }

    override suspend fun setSmartDownloadsEnabled(enabled: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SMART_DOWNLOADS_ENABLED] = enabled
            }
        }
    }

    override val smartDownloadsCount: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[SMART_DOWNLOADS_COUNT] ?: 25
        }

    override suspend fun setSmartDownloadsCount(count: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SMART_DOWNLOADS_COUNT] = count
            }
        }
    }

    override val smartDownloadsLastRun: Flow<Long> =
        settingsDataStore.data.map { preferences ->
            preferences[SMART_DOWNLOADS_LAST_RUN] ?: 0L
        }

    override suspend fun setSmartDownloadsLastRun(timestamp: Long) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[SMART_DOWNLOADS_LAST_RUN] = timestamp
            }
        }
    }

    override val enableLiquidGlass: Flow<String>
        get() =
            settingsDataStore.data.map { preferences ->
                preferences[LIQUID_GLASS] ?: TRUE
            }

    override suspend fun setEnableLiquidGlass(enable: Boolean) {
        withContext(Dispatchers.IO) {
            if (enable) {
                settingsDataStore.edit { settings ->
                    settings[LIQUID_GLASS] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[LIQUID_GLASS] = FALSE
                }
            }
        }
    }

    override val enablePageTransitions: Flow<String>
        get() =
            settingsDataStore.data.map { preferences ->
                preferences[PAGE_TRANSITIONS] ?: FALSE
            }

    override suspend fun setEnablePageTransitions(enable: Boolean) {
        withContext(Dispatchers.IO) {
            if (enable) {
                settingsDataStore.edit { settings ->
                    settings[PAGE_TRANSITIONS] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[PAGE_TRANSITIONS] = FALSE
                }
            }
        }
    }



    override val liquidGlassGlassiness: Flow<Float> =
        settingsDataStore.data.map { preferences ->
            preferences[LIQUID_GLASS_GLASSINESS] ?: 0.5f
        }

    override suspend fun setLiquidGlassGlassiness(glassiness: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LIQUID_GLASS_GLASSINESS] = glassiness
            }
        }
    }

    override val explicitContentEnabled: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[EXPLICIT_CONTENT_ENABLED] ?: FALSE
        }

    override suspend fun setExplicitContentEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            if (enabled) {
                settingsDataStore.edit { settings ->
                    settings[EXPLICIT_CONTENT_ENABLED] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[EXPLICIT_CONTENT_ENABLED] = FALSE
                }
            }
        }
    }

    override val githubPopupShownCount: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[GITHUB_POPUP_SHOWN_COUNT] ?: 0
        }

    override suspend fun setGithubPopupShownCount(count: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[GITHUB_POPUP_SHOWN_COUNT] = count
            }
        }
    }

    override val neverShowGithubPopup: Flow<Boolean> =
        settingsDataStore.data.map { preferences ->
            preferences[NEVER_SHOW_GITHUB_POPUP] ?: false
        }

    override suspend fun setNeverShowGithubPopup(neverShow: Boolean) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[NEVER_SHOW_GITHUB_POPUP] = neverShow
            }
        }
    }

    override val ambienceMode: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[AMBIENCE_MODE] ?: TRUE
        }

    override suspend fun setAmbienceMode(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            if (enabled) {
                settingsDataStore.edit { settings ->
                    settings[AMBIENCE_MODE] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[AMBIENCE_MODE] = FALSE
                }
            }
        }
    }

    override val showMostPlayed: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[SHOW_MOST_PLAYED] ?: TRUE
        }

    override suspend fun setShowMostPlayed(show: Boolean) {
        withContext(Dispatchers.IO) {
            if (show) {
                settingsDataStore.edit { settings ->
                    settings[SHOW_MOST_PLAYED] = TRUE
                }
            } else {
                settingsDataStore.edit { settings ->
                    settings[SHOW_MOST_PLAYED] = FALSE
                }
            }
        }
    }

    override val delayEnabled: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[DELAY_ENABLED] ?: FALSE
        }

    override suspend fun setDelayEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[DELAY_ENABLED] = if (enabled) TRUE else FALSE
            }
        }
    }

    override val delayTimeMs: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[DELAY_TIME_MS]?.toIntOrNull() ?: 400
        }

    override suspend fun setDelayTimeMs(timeMs: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[DELAY_TIME_MS] = timeMs.toString()
            }
        }
    }

    override val delayFeedback: Flow<Float> =
        settingsDataStore.data.map { preferences ->
            preferences[DELAY_FEEDBACK]?.toFloatOrNull() ?: 0.45f
        }

    override suspend fun setDelayFeedback(feedback: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[DELAY_FEEDBACK] = feedback.toString()
            }
        }
    }

    override val delayMix: Flow<Float> =
        settingsDataStore.data.map { preferences ->
            preferences[DELAY_MIX]?.toFloatOrNull() ?: 0.3f
        }

    override suspend fun setDelayMix(mix: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[DELAY_MIX] = mix.toString()
            }
        }
    }

    override val reverbEnabled: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[REVERB_ENABLED] ?: FALSE
        }

    override suspend fun setReverbEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[REVERB_ENABLED] = if (enabled) TRUE else FALSE
            }
        }
    }

    override val reverbPreset: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[REVERB_PRESET] ?: ReverbPreset.HALL.name
        }

    override suspend fun setReverbPreset(preset: ReverbPreset) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[REVERB_PRESET] = preset.name
            }
        }
    }

    override val reverbMix: Flow<Float> =
        settingsDataStore.data.map { preferences ->
            preferences[REVERB_MIX]?.toFloatOrNull() ?: 0.35f
        }

    override suspend fun setReverbMix(mix: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[REVERB_MIX] = mix.toString()
            }
        }
    }

    override val eightDEnabled: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[EIGHT_D_ENABLED] ?: FALSE
        }

    override suspend fun setEightDEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[EIGHT_D_ENABLED] = if (enabled) TRUE else FALSE
            }
        }
    }

    override val eightDDirection: Flow<String> =
        settingsDataStore.data.map { preferences ->
            EightDDirection.fromStored(preferences[EIGHT_D_DIRECTION].orEmpty()).name
        }

    override suspend fun setEightDDirection(direction: EightDDirection) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[EIGHT_D_DIRECTION] = direction.name
            }
        }
    }

    override val eightDPeriodSeconds: Flow<Float> =
        settingsDataStore.data.map { preferences ->
            preferences[EIGHT_D_PERIOD_SECONDS]?.toFloatOrNull() ?: EightDEffect.DEFAULT_PERIOD_SECONDS
        }

    override suspend fun setEightDPeriodSeconds(seconds: Float) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[EIGHT_D_PERIOD_SECONDS] = EightDEffect.normalizePeriod(seconds).toString()
            }
        }
    }

    override val lyricsOffsetMs: Flow<Int> =
        settingsDataStore.data.map { preferences ->
            preferences[LYRICS_OFFSET] ?: 0
        }

    override suspend fun setLyricsOffsetMs(offsetMs: Int) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[LYRICS_OFFSET] = offsetMs
            }
        }
    }

    override val romanizationLanguages: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[ROMANIZATION_LANGUAGES] ?: ""
        }

    override suspend fun setRomanizationLanguages(languages: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[ROMANIZATION_LANGUAGES] = languages
            }
        }
    }

    override val playerScreenStyle: Flow<String> =
        settingsDataStore.data.map { preferences ->
            preferences[PLAYER_SCREEN_STYLE] ?: "modern"
        }

    override suspend fun setPlayerScreenStyle(style: String) {
        withContext(Dispatchers.IO) {
            settingsDataStore.edit { settings ->
                settings[PLAYER_SCREEN_STYLE] = style
            }
        }
    }

    companion object Settings {
        val APP_VERSION = stringPreferencesKey("app_version")
        val COOKIE = stringPreferencesKey("cookie")

        val PAGE_ID = stringPreferencesKey("page_id")
        val LOGGED_IN = stringPreferencesKey("logged_in")
        val LOCATION = stringPreferencesKey("location")
        val QUALITY = stringPreferencesKey("quality")
        val DOWNLOAD_QUALITY = stringPreferencesKey("download_quality")
        val VIDEO_DOWNLOAD_QUALITY = stringPreferencesKey("video_download_quality")
        val VIDEO_QUALITY = stringPreferencesKey("video_quality")
        val WATCH_VIDEO_INSTEAD_OF_PLAYING_AUDIO = stringPreferencesKey("watch_video_instead_of_playing_audio")
        val NORMALIZE_VOLUME = stringPreferencesKey("normalize_volume")
        val SKIP_SILENT = stringPreferencesKey("skip_silent")
        val SAVE_STATE_OF_PLAYBACK = stringPreferencesKey("save_state_of_playback")
        val SAVE_RECENT_SONG = stringPreferencesKey("save_recent_song")
        val RECENT_SONG_MEDIA_ID_KEY = stringPreferencesKey("recent_song_media_id")
        val RECENT_SONG_POSITION_KEY = stringPreferencesKey("recent_song_position")
        val SHUFFLE_KEY = stringPreferencesKey("shuffle_key")
        val REPEAT_KEY = stringPreferencesKey("repeat_key")
        val SEND_BACK_TO_GOOGLE = stringPreferencesKey("send_back_to_google")
        val FROM_SAVED_PLAYLIST = stringPreferencesKey("from_saved_playlist")

        val KILL_SERVICE_ON_EXIT = stringPreferencesKey("kill_service_on_exit")
        val KEEP_SERVICE_ALIVE = stringPreferencesKey("keep_service_alive")
        val CROSSFADE_ENABLED = stringPreferencesKey("crossfade_enabled")
        val CROSSFADE_DURATION = intPreferencesKey("crossfade_duration")
        val CROSSFADE_DJ_MODE = stringPreferencesKey("crossfade_dj_mode")
        val CROSSFADE_SKIP_ALBUM = stringPreferencesKey("crossfade_skip_album")
        val LYRICS_PROVIDER = stringPreferencesKey("lyrics_provider")
        val LYRICS_AUTO_FALLBACK = booleanPreferencesKey("lyrics_auto_fallback")
        val TRANSLATION_LANGUAGE = stringPreferencesKey("translation_language")
        val USE_TRANSLATION_LANGUAGE = stringPreferencesKey("use_translation_language")

        val SPONSOR_BLOCK_ENABLED = stringPreferencesKey("sponsor_block_enabled")
        val MAX_SONG_CACHE_SIZE = intPreferencesKey("maxSongCacheSize")

        val PLAYER_VOLUME = floatPreferencesKey("player_volume")
        val SPDC = stringPreferencesKey("sp_dc")
        val SPOTIFY_LYRICS = stringPreferencesKey("spotify_lyrics")
        val SPOTIFY_CANVAS = stringPreferencesKey("spotify_canvas")
        val SPOTIFY_CLIENT_TOKEN = stringPreferencesKey("spotify_client_token")
        val SPOTIFY_CLIENT_TOKEN_EXPIRES = longPreferencesKey("spotify_client_token_expires")
        val SPOTIFY_PERSONAL_TOKEN = stringPreferencesKey("spotify_personal_token")
        val SPOTIFY_PERSONAL_TOKEN_EXPIRES = longPreferencesKey("spotify_personal_token_expires")
        val HOME_LIMIT = intPreferencesKey("home_limit")
        val CHART_KEY = stringPreferencesKey("chart_key")
        val TRANSLUCENT_BOTTOM_BAR = stringPreferencesKey("translucent_bottom_bar")
        val USING_PROXY = stringPreferencesKey("using_proxy")
        val PROXY_TYPE = stringPreferencesKey("proxy_type")
        val PROXY_HOST = stringPreferencesKey("proxy_host")
        val PROXY_PORT = intPreferencesKey("proxy_port")
        val ENDLESS_QUEUE = stringPreferencesKey("endless_queue")
        val KEEP_YOUTUBE_PLAYLIST_OFFLINE = stringPreferencesKey("keep_youtube_playlist_offline")
        val COMBINE_LOCAL_AND_YOUTUBE_LIKED = stringPreferencesKey("combine_local_and_youtube_liked")
        val SHOULD_SHOW_LOG_IN_REQUIRED_ALERT = stringPreferencesKey("should_show_log_in_required_alert")
        val AUTO_CHECK_FOR_UPDATES = stringPreferencesKey("auto_check_for_updates")
        val UPDATE_CHANNEL = stringPreferencesKey("update_channel")
        val BLUR_FULLSCREEN_LYRICS = stringPreferencesKey("blur_fullscreen_lyrics")
        val PLAYBACK_SPEED = floatPreferencesKey("playback_speed")
        val PITCH = intPreferencesKey("pitch")
        val OPEN_APP_TIME = intPreferencesKey("open_app_time")
        val DATA_SYNC_ID = stringPreferencesKey("data_sync_id")
        val VISITOR_DATA = stringPreferencesKey("visitor_data")

        val LOCAL_PLAYLIST_FILTER = stringPreferencesKey("local_playlist_filter")
        val YOUTUBE_SUBTITLE_LANGUAGE = stringPreferencesKey("youtube_subtitle_language")
        val PREFERRED_AUDIO_LANGUAGE = stringPreferencesKey("preferred_audio_language")

        val AMBIENCE_MODE = stringPreferencesKey("ambience_mode")


        val BACKUP_DOWNLOADED = stringPreferencesKey("backup_downloaded")

        val SMART_DOWNLOADS_ENABLED = stringPreferencesKey("smart_downloads_enabled")
        val SMART_DOWNLOADS_COUNT = intPreferencesKey("smart_downloads_count")
        val SMART_DOWNLOADS_LAST_RUN = longPreferencesKey("smart_downloads_last_run")

        val LIQUID_GLASS = stringPreferencesKey("liquid_glass")
        val PAGE_TRANSITIONS = stringPreferencesKey("page_transitions")
        val LIQUID_GLASS_GLASSINESS = floatPreferencesKey("liquid_glass_glassiness")

        val EXPLICIT_CONTENT_ENABLED = stringPreferencesKey("explicit_content_enabled")

        val SHOW_MOST_PLAYED = stringPreferencesKey("show_most_played")

        val GITHUB_POPUP_SHOWN_COUNT = intPreferencesKey("github_popup_shown_count")
        val NEVER_SHOW_GITHUB_POPUP = booleanPreferencesKey("never_show_github_popup")
        val LAST_VERSION_CODE = intPreferencesKey("last_version_code")

        val DELAY_ENABLED = stringPreferencesKey("delay_enabled")
        val DELAY_TIME_MS = stringPreferencesKey("delay_time_ms")
        val DELAY_FEEDBACK = stringPreferencesKey("delay_feedback")
        val DELAY_MIX = stringPreferencesKey("delay_mix")
        val REVERB_ENABLED = stringPreferencesKey("reverb_enabled")
        val REVERB_PRESET = stringPreferencesKey("reverb_preset")
        val REVERB_MIX = stringPreferencesKey("reverb_mix")
        val EIGHT_D_ENABLED = stringPreferencesKey("eight_d_enabled")
        val EIGHT_D_DIRECTION = stringPreferencesKey("eight_d_direction")
        val EIGHT_D_PERIOD_SECONDS = stringPreferencesKey("eight_d_period_seconds")
        val LYRICS_OFFSET = intPreferencesKey("lyrics_offset")
        val ROMANIZATION_LANGUAGES = stringPreferencesKey("romanization_languages")
        val USE_AI_TRANSLATION = stringPreferencesKey("use_ai_translation")
        val AI_PROVIDER = stringPreferencesKey("ai_provider")
        val AI_API_KEY = stringPreferencesKey("ai_api_key")
        val CUSTOM_MODEL_ID = stringPreferencesKey("custom_model_id")
        val CUSTOM_OPENAI_BASE_URL = stringPreferencesKey("custom_openai_base_url")
        val CUSTOM_OPENAI_HEADERS = stringPreferencesKey("custom_openai_headers")
        val PLAYER_SCREEN_STYLE = stringPreferencesKey("player_screen_style")
    }


}

expect fun createDataStoreInstance(): DataStore<Preferences>

