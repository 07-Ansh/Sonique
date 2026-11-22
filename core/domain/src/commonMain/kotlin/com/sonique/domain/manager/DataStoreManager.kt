package com.sonique.domain.manager

import com.sonique.domain.data.model.network.ProxyConfiguration
import com.sonique.domain.data.player.EightDDirection
import com.sonique.domain.data.player.ReverbPreset
import kotlinx.coroutines.flow.Flow

interface DataStoreManager {
    val playbackSettings: Flow<PlaybackSettings>
    val appVersion: Flow<String>

    suspend fun setAppVersion(version: String)

    val lastVersionCode: Flow<Int>
    suspend fun setLastVersionCode(code: Int)

    val openAppTime: Flow<Int>

    suspend fun openApp()

    suspend fun resetOpenAppTime()

    suspend fun doneOpenAppTime()

    val location: Flow<String>

    suspend fun setLocation(location: String)

    val quality: Flow<String>

    suspend fun setQuality(quality: String)

    val downloadQuality: Flow<String>
    suspend fun setDownloadQuality(quality: String)



    val language: Flow<String>

    fun getString(key: String): Flow<String?>

    suspend fun putString(
        key: String,
        value: String,
    )

    val loggedIn: Flow<String>
    val cookie: Flow<String>
    val pageId: Flow<String>

    suspend fun setCookie(
        cookie: String,
        pageId: String?,
    )

    suspend fun setLoggedIn(logged: Boolean)

    val normalizeVolume: Flow<String>

    suspend fun setNormalizeVolume(normalize: Boolean)

    val skipSilent: Flow<String>

    suspend fun setSkipSilent(skip: Boolean)

    val saveStateOfPlayback: Flow<String>

    suspend fun setSaveStateOfPlayback(save: Boolean)

    val shuffleKey: Flow<String>
    val repeatKey: Flow<String>

    suspend fun recoverShuffleAndRepeatKey(
        shuffle: Boolean,
        repeat: Int,
    )

    val saveRecentSongAndQueue: Flow<String>

    suspend fun setSaveRecentSongAndQueue(save: Boolean)

    val recentMediaId: Flow<String>
    val recentPosition: Flow<String>

    suspend fun saveRecentSong(
        mediaId: String,
        position: Long,
    )

    val playlistFromSaved: Flow<String>

    suspend fun setPlaylistFromSaved(playlist: String)

    val sendBackToGoogle: Flow<String>

    suspend fun setSendBackToGoogle(send: Boolean)

    val sponsorBlockEnabled: Flow<String>

    suspend fun setSponsorBlockEnabled(enabled: Boolean)

    suspend fun getSponsorBlockCategories(): ArrayList<String>

    suspend fun setSponsorBlockCategories(categories: ArrayList<String>)

    val enableTranslateLyric: Flow<String>

    suspend fun setEnableTranslateLyric(enable: Boolean)

    val lyricsProvider: Flow<String>

    suspend fun setLyricsProvider(provider: String)

    val lyricsAutoFallback: Flow<Boolean>

    suspend fun setLyricsAutoFallback(enable: Boolean)

    val translationLanguage: Flow<String>

    suspend fun setTranslationLanguage(language: String)

    val useAITranslation: Flow<String>

    suspend fun setUseAITranslation(use: Boolean)

    val aiProvider: Flow<String>

    suspend fun setAIProvider(provider: String)

    val aiApiKey: Flow<String>

    suspend fun setAIApiKey(apiKey: String)

    val customModelId: Flow<String>

    suspend fun setCustomModelId(modelId: String)

    val customOpenAIBaseUrl: Flow<String>

    suspend fun setCustomOpenAIBaseUrl(baseUrl: String)

    val customOpenAIHeaders: Flow<String>

    suspend fun setCustomOpenAIHeaders(headers: String)

    val maxSongCacheSize: Flow<Int>

    suspend fun setMaxSongCacheSize(size: Int)

    val playerVolume: Flow<Float>

    suspend fun setPlayerVolume(volume: Float)

    val watchVideoInsteadOfPlayingAudio: Flow<String>

    suspend fun setWatchVideoInsteadOfPlayingAudio(watch: Boolean)

    val videoDownloadQuality: Flow<String>

    suspend fun setVideoDownloadQuality(quality: String)

    val videoQuality: Flow<String>

    suspend fun setVideoQuality(quality: String)



    val spdc: Flow<String>

    suspend fun setSpdc(spdc: String)

    val spotifyLyrics: Flow<String>

    suspend fun setSpotifyLyrics(spotifyLyrics: Boolean)

    val spotifyCanvas: Flow<String>

    suspend fun setSpotifyCanvas(spotifyCanvas: Boolean)

    val spotifyClientToken: Flow<String>

    suspend fun setSpotifyClientToken(token: String)

    val spotifyClientTokenExpires: Flow<Long>

    suspend fun setSpotifyClientTokenExpires(expires: Long)

    val spotifyPersonalToken: Flow<String>

    suspend fun setSpotifyPersonalToken(token: String)

    val spotifyPersonalTokenExpires: Flow<Long>

    suspend fun setSpotifyPersonalTokenExpires(expires: Long)

    val homeLimit: Flow<Int>

    suspend fun setHomeLimit(limit: Int)

    val chartKey: Flow<String>

    suspend fun setChartKey(key: String)

    val translucentBottomBar: Flow<String>

    suspend fun setTranslucentBottomBar(translucent: Boolean)

    val usingProxy: Flow<String>

    suspend fun setUsingProxy(usingProxy: Boolean)

    val proxyType: Flow<ProxyType>

    suspend fun setProxyType(proxyType: ProxyType)

    val proxyHost: Flow<String>

    suspend fun setProxyHost(proxyHost: String)

    val proxyPort: Flow<Int>

    suspend fun setProxyPort(proxyPort: Int)


    val endlessQueue: Flow<String>

    suspend fun setEndlessQueue(endlessQueue: Boolean)

    val keepYouTubePlaylistOffline: Flow<String>
    suspend fun setKeepYouTubePlaylistOffline(keep: Boolean)

    val combineLocalAndYouTubeLiked: Flow<String>
    suspend fun setCombineLocalAndYouTubeLiked(combine: Boolean)

    val shouldShowLogInRequiredAlert: Flow<String>

    suspend fun setShouldShowLogInRequiredAlert(shouldShow: Boolean)

    val autoCheckForUpdates: Flow<String>

    suspend fun setAutoCheckForUpdates(autoCheck: Boolean)

    val updateChannel: Flow<String>

    suspend fun setUpdateChannel(channel: String)

    val blurFullscreenLyrics: Flow<String>

    suspend fun setBlurFullscreenLyrics(blur: Boolean)


    val playbackSpeed: Flow<Float>

    suspend fun setPlaybackSpeed(speed: Float)

    val pitch: Flow<Int>

    suspend fun setPitch(pitch: Int)

    val dataSyncId: Flow<String>

    suspend fun setDataSyncId(dataSyncId: String)

    val visitorData: Flow<String>

    suspend fun setVisitorData(visitorData: String)

    val localPlaylistFilter: Flow<String>

    suspend fun setLocalPlaylistFilter(filter: String)

    val killServiceOnExit: Flow<String>

    suspend fun setKillServiceOnExit(kill: Boolean)

    val keepServiceAlive: Flow<String>

    suspend fun setKeepServiceAlive(keep: Boolean)

    val crossfadeEnabled: Flow<String>

    suspend fun setCrossfadeEnabled(enabled: Boolean)

    val crossfadeDuration: Flow<Int>

    suspend fun setCrossfadeDuration(duration: Int)

    val crossfadeDjMode: Flow<String>

    suspend fun setCrossfadeDjMode(enabled: Boolean)

    val crossfadeSkipAlbum: Flow<String>

    suspend fun setCrossfadeSkipAlbum(enabled: Boolean)



    val youtubeSubtitleLanguage: Flow<String>

    suspend fun setYoutubeSubtitleLanguage(language: String)

    /**
     * Language code (e.g. "en") of the audio track to prefer on videos that ship several — dubbed
     * podcasts and creator videos. Empty means the original authentic track.
     */
    val preferredAudioLanguage: Flow<String>

    suspend fun setPreferredAudioLanguage(language: String)



    val backupDownloaded: Flow<String>

    suspend fun setBackupDownloaded(backupDownloaded: Boolean)

    val smartDownloadsEnabled: Flow<String>

    suspend fun setSmartDownloadsEnabled(enabled: String)

    val smartDownloadsCount: Flow<Int>

    suspend fun setSmartDownloadsCount(count: Int)

    val smartDownloadsLastRun: Flow<Long>

    suspend fun setSmartDownloadsLastRun(timestamp: Long)

    val enableLiquidGlass: Flow<String>

    suspend fun setEnableLiquidGlass(enable: Boolean)

    val enablePageTransitions: Flow<String>

    suspend fun setEnablePageTransitions(enable: Boolean)


    val liquidGlassGlassiness: Flow<Float>

    suspend fun setLiquidGlassGlassiness(glassiness: Float)

    val explicitContentEnabled: Flow<String>

    suspend fun setExplicitContentEnabled(enabled: Boolean)

    val githubPopupShownCount: Flow<Int>
    suspend fun setGithubPopupShownCount(count: Int)

    val neverShowGithubPopup: Flow<Boolean>
    suspend fun setNeverShowGithubPopup(neverShow: Boolean)

    val ambienceMode: Flow<String>
    suspend fun setAmbienceMode(enabled: Boolean)

    val showMostPlayed: Flow<String>
    suspend fun setShowMostPlayed(show: Boolean)

    val delayEnabled: Flow<String>
    suspend fun setDelayEnabled(enabled: Boolean)

    val delayTimeMs: Flow<Int>
    suspend fun setDelayTimeMs(timeMs: Int)

    val delayFeedback: Flow<Float>
    suspend fun setDelayFeedback(feedback: Float)

    val delayMix: Flow<Float>
    suspend fun setDelayMix(mix: Float)

    val reverbEnabled: Flow<String>
    suspend fun setReverbEnabled(enabled: Boolean)

    val reverbPreset: Flow<String>
    suspend fun setReverbPreset(preset: ReverbPreset)

    val reverbMix: Flow<Float>
    suspend fun setReverbMix(mix: Float)

    val eightDEnabled: Flow<String>
    suspend fun setEightDEnabled(enabled: Boolean)

    val eightDDirection: Flow<String>
    suspend fun setEightDDirection(direction: EightDDirection)

    val eightDPeriodSeconds: Flow<Float>
    suspend fun setEightDPeriodSeconds(seconds: Float)

    val lyricsOffsetMs: Flow<Int>
    suspend fun setLyricsOffsetMs(offsetMs: Int)

    val romanizationLanguages: Flow<String>
    suspend fun setRomanizationLanguages(languages: String)

    val playerScreenStyle: Flow<String>
    suspend fun setPlayerScreenStyle(style: String)

    enum class ProxyType {
        PROXY_TYPE_HTTP,
        PROXY_TYPE_SOCKS,
    }

    companion object Values {
        const val YOUTUBE = "youtube"
        const val LRCLIB = "lrclib"
        const val BETTER_LYRICS = "better_lyrics"
        const val SPOTIFY = "spotify"

        const val FDROID = "fdroid"
        const val GITHUB_FOSS_NIGHTLY = "github_foss_nightly"
        const val GITHUB = "github_release"

        const val REPEAT_MODE_OFF = "REPEAT_MODE_OFF"
        const val REPEAT_ONE = "REPEAT_ONE"
        const val REPEAT_ALL = "REPEAT_ALL"

        const val TRUE = "TRUE"
        const val FALSE = "FALSE"

        const val PROXY_TYPE_HTTP = "http"
        const val PROXY_TYPE_SOCKS = "socks"

        const val LOCAL_PLAYLIST_FILTER_OLDER_FIRST = "older_first"
        const val LOCAL_PLAYLIST_FILTER_NEWER_FIRST = "newer_first"
        const val LOCAL_PLAYLIST_FILTER_TITLE = "title"
        const val LOCAL_PLAYLIST_FILTER_CUSTOM_ORDER = "custom_order"

        const val CROSSFADE_DURATION_AUTO = 0
 
        const val AI_PROVIDER_GEMINI = "gemini"
        const val AI_PROVIDER_OPENAI = "openai"
        const val AI_PROVIDER_CUSTOM_OPENAI = "custom_openai"


    }
}

