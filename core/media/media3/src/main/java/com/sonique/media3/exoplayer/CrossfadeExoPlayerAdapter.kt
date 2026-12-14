package com.sonique.media3.exoplayer

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor
import com.sonique.domain.data.player.AudioEffects
import com.sonique.domain.data.player.EightDEffect
import com.sonique.domain.data.player.EightDOrbit
import com.sonique.domain.data.player.GenericMediaItem
import com.sonique.domain.data.player.GenericPlaybackParameters
import com.sonique.domain.data.player.LiveStreamRegistry
import com.sonique.domain.data.player.PlayerConstants
import com.sonique.domain.data.player.PlayerError
import android.os.Looper
import com.sonique.domain.extension.isVideo
import com.sonique.domain.manager.PlaybackSettingsStore
import com.sonique.media3.di.PlaybackResourceProvider
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.mediaservice.player.MediaPlayerInterface
import com.sonique.domain.mediaservice.player.MediaPlayerListener
import com.sonique.domain.repository.StreamRepository
import com.sonique.logger.Logger
import com.sonique.media3.audio.BiquadFilter
import com.sonique.media3.audio.CrossfadeFilterAudioProcessor
import com.sonique.media3.audio.ConvolutionReverbAudioProcessor
import com.sonique.media3.audio.EchoAudioProcessor
import com.sonique.media3.audio.EightDAudioProcessor
import com.sonique.media3.extension.mapPlaybackErrorCode
import com.sonique.media3.service.mediasourcefactory.LiveStreamAwareLoadErrorHandlingPolicy
import com.sonique.media3.service.mediasourcefactory.MergingMediaSourceFactory
import com.sonique.media3.service.mediasourcefactory.isLiveStreamDetected
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.sonique.media3.exoplayer.CrossfadeExoPlayerAdapter.Companion.SPEED_PITCH_STEP
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.time.TimeSource

private const val TAG = "CrossfadeExoPlayerAdapter"

@SuppressLint("UnsafeOptInUsageError")
@OptIn(UnstableApi::class)
internal class CrossfadeExoPlayerAdapter(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val dataStoreManager: DataStoreManager,
    private val resources: PlaybackResourceProvider,
    private val settings: PlaybackSettingsStore,
    private val audioAttributes: AudioAttributes,
    private val streamRepository: StreamRepository,
) : MediaPlayerInterface {


    private enum class InternalState {
        IDLE,
        PREPARING,
        READY,
        PLAYING,
        PAUSED,
        ENDED,
        ERROR,
    }

    private fun InternalState.isInReadyState(): Boolean = this == InternalState.READY || this == InternalState.PLAYING || this == InternalState.PAUSED


    init {
        coroutineScope.launch {
            settings.state.collect { state ->
                if (state is com.sonique.domain.manager.PlaybackSettingsState.Ready) {
                    applyCrossfadeSettings(state.settings)
                }
            }
        }
        coroutineScope.launch {
            dataStoreManager.watchVideoInsteadOfPlayingAudio.collect { value ->
                watchVideoEnabled = value == DataStoreManager.Values.TRUE
            }
        }
    }

    private fun applyCrossfadeSettings(snapshot: com.sonique.domain.manager.PlaybackSettings) {
        crossfadeEnabled = snapshot.crossfadeEnabled
        crossfadeDurationMs = snapshot.crossfadeDurationMs
        djCrossfadeEnabled = snapshot.crossfadeDjMode
        skipCrossfadeInAlbum = snapshot.crossfadeSkipAlbum
    }

    private val listeners = mutableListOf<MediaPlayerListener>()

    @Volatile
    private var currentPlayer: ExoPlayer? = null

    @Volatile
    private var internalState = InternalState.IDLE

    @Volatile
    private var internalPlayWhenReady = true

    @Volatile
    private var internalVolume = 1.0f

    private val queueOrder = QueueOrder<GenericMediaItem>()
    private var internalRepeatMode: Int
        get() = queueOrder.repeatMode
        set(value) { queueOrder.repeatMode = value }
    private var internalShuffleModeEnabled: Boolean
        get() = queueOrder.shuffleEnabled
        set(value) { queueOrder.shuffleEnabled = value }

    @Volatile
    private var internalPlaybackSpeed = 1.0f

    @Volatile
    private var internalPlaybackPitch = 1.0f

    @Volatile
    private var internalSkipSilence = false

    @Volatile
    private var internalAudioEffects: AudioEffects = AudioEffects.NONE

    private val eightDOrbit = EightDOrbit()
    override val eightDAvailable: StateFlow<Boolean> = MutableStateFlow(true)

    @Volatile
    private var cachedPosition = 0L

    @Volatile
    private var cachedDuration = 0L

    @Volatile
    private var cachedBufferedPosition = 0L

    @Volatile
    private var cachedIsLoading = false

    private var positionUpdateJob: Job? = null

    private var activePlayerListener: Player.Listener? = null


    private val duckVolumeFactor = 0.2f

    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }

    @Volatile
    private var hasAudioFocus = false

    @Volatile
    private var resumeOnFocusGain = false

    private val audioFocusListener =
        AudioManager.OnAudioFocusChangeListener { focusChange ->
            when (focusChange) {
                AudioManager.AUDIOFOCUS_GAIN -> {
                    hasAudioFocus = true
                    if (!isCrossfading) currentPlayer?.volume = internalVolume
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        play()
                    }
                }

                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeOnFocusGain = false
                    hasAudioFocus = false
                    pause()
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    hasAudioFocus = false
                    resumeOnFocusGain = internalState == InternalState.PLAYING
                    pause()
                }

                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (!isCrossfading) currentPlayer?.volume = internalVolume * duckVolumeFactor
                }
            }
        }

    private val audioFocusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest
            .Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                android.media.AudioAttributes
                    .Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            ).setOnAudioFocusChangeListener(audioFocusListener)
            .setWillPauseWhenDucked(false)
            .build()
    }

    private fun requestAudioFocusInternal(): Boolean {
        val am = audioManager ?: return true
        if (hasAudioFocus) return true
        val granted = am.requestAudioFocus(audioFocusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = granted
        if (granted) resumeOnFocusGain = false
        Logger.d(TAG, "requestAudioFocus -> granted=$granted")
        return granted
    }

    @SuppressLint("InlinedApi")
    private fun isInCall(): Boolean =
        when (audioManager?.mode) {
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_CALL_SCREENING,
            AudioManager.MODE_CALL_REDIRECT,
            AudioManager.MODE_COMMUNICATION_REDIRECT,
            -> true

            else -> false
        }

    private var focusRetryJob: Job? = null

    /**
     * Retries requesting audio focus when playback starts before the foreground service is active
     * (e.g. background media button on Android 15), pausing if a call is active.
     */
    private fun retryAudioFocusWhilePlaying() {
        if (hasAudioFocus) return
        focusRetryJob?.cancel()
        focusRetryJob =
            coroutineScope.launch {
                repeat(FOCUS_RETRY_ATTEMPTS) {
                    delay(FOCUS_RETRY_DELAY_MS)
                    if (internalState != InternalState.PLAYING || hasAudioFocus) return@launch
                    if (isInCall()) {
                        Logger.w(TAG, "Focus retry: a call started while playing without focus, pausing")
                        pause()
                        return@launch
                    }
                    if (requestAudioFocusInternal()) return@launch
                }
            }
    }

    private fun abandonAudioFocusInternal() {
        val am = audioManager ?: return
        am.abandonAudioFocusRequest(audioFocusRequest)
        hasAudioFocus = false
        resumeOnFocusGain = false
        Logger.d(TAG, "abandonAudioFocus")
    }


    private data class PrecachedPlayer(
        val player: ExoPlayer,
        val mediaItem: GenericMediaItem,
        val filter: CrossfadeFilterAudioProcessor? = null,
        val retryListener: Player.Listener? = null,
    )

    private val precachedPlayers = ConcurrentHashMap<String, PrecachedPlayer>()
    private var precacheEnabled = true
    private val maxPrecacheCount = 2
    private var precacheJob: Job? = null


    @Volatile
    private var crossfadeEnabled = false

    override var crossfadeSuppressed: Boolean = false

    @Volatile
    private var crossfadeDurationMs = 5000

    @Volatile
    private var djCrossfadeEnabled = true

    @Volatile
    private var skipCrossfadeInAlbum = false

    @Volatile
    private var watchVideoEnabled = false

    @Volatile
    private var internalAlbumTrackIds: Set<String> = emptySet()

    @Volatile
    private var secondaryPlayer: ExoPlayer? = null

    @Volatile
    private var crossfadeJob: Job? = null

    @Volatile
    private var isCrossfading = false

    @Volatile
    private var currentPlayerFilter: CrossfadeFilterAudioProcessor? = null

    @Volatile
    private var secondaryPlayerFilter: CrossfadeFilterAudioProcessor? = null

    @Volatile
    private var crossfadeFromIndex = -1

    private var retryCount = 0
    private var retryVideoId: String? = null
    private val maxRetryCount = 2

    private val audioMetaCache = ConcurrentHashMap<String, SongAudioMeta>()

    private fun setCrossfading(value: Boolean) {
        if (isCrossfading != value) {
            isCrossfading = value
            listeners.forEach { it.onCrossfadeStateChanged(value) }
        }
    }


    private val playlist: List<GenericMediaItem> get() = queueOrder.items
    private var currentLoadJob: Job? = null
    @Volatile
    private var pendingLoadIndex: Int? = null
    private var localCurrentMediaItemIndex: Int
        get() = queueOrder.currentIndex
        set(value) { queueOrder.currentIndex = value }

    private val initialPlayerWithFilter = createExoPlayerInstance()

    val forwardingPlayer: DelegatingForwardingPlayer = DelegatingForwardingPlayer(initialPlayerWithFilter.player)

    init {
        currentPlayer = initialPlayerWithFilter.player
        currentPlayerFilter = initialPlayerWithFilter.filter
        setupPlayerListenerInternal(initialPlayerWithFilter.player)
        forwardingPlayer.prepareWhenReady = {
            if (playlist.isNotEmpty() && localCurrentMediaItemIndex >= 0) {
                this@CrossfadeExoPlayerAdapter.prepare()
            } else {
                coroutineScope.launch {
                    try {
                        awaitPlaybackResources()
                        currentPlayer?.apply {
                            playbackParameters = PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
                            skipSilenceEnabled = internalSkipSilence
                            prepare()
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Logger.e(TAG, "Session playback initialization failed", e)
                        listeners.forEach { it.onPlayerError(PlayerError(2000, "PLAYBACK_RESOURCES_UNAVAILABLE", "Playback resources unavailable. Check settings and retry.")) }
                    }
                }
            }
        }

        forwardingPlayer.playlistNavigationProvider =
            object : DelegatingForwardingPlayer.PlaylistNavigationProvider {
                override fun hasNextMediaItem(): Boolean = this@CrossfadeExoPlayerAdapter.hasNextMediaItem()

                override fun hasPreviousMediaItem(): Boolean = this@CrossfadeExoPlayerAdapter.hasPreviousMediaItem()

                override fun seekToNext(): Unit = this@CrossfadeExoPlayerAdapter.seekToNext()

                override fun seekToPrevious(): Unit = this@CrossfadeExoPlayerAdapter.seekToPrevious()

                override fun seekToPreviousMediaItem(): Unit = this@CrossfadeExoPlayerAdapter.seekToPreviousMediaItem()

                override fun play(): Unit = this@CrossfadeExoPlayerAdapter.play()

                override fun pause(): Unit = this@CrossfadeExoPlayerAdapter.pause()

                override fun setPlayWhenReady(playWhenReady: Boolean) {
                    this@CrossfadeExoPlayerAdapter.playWhenReady = playWhenReady
                }
            }
    }


    private data class PlayerWithFilter(
        val player: ExoPlayer,
        val filter: CrossfadeFilterAudioProcessor,
    )

    private fun createExoPlayerInstance(
        mediaSourceFactory: MergingMediaSourceFactory? = null,
        isPrecache: Boolean = false,
    ): PlayerWithFilter {
        check(Looper.myLooper() == Looper.getMainLooper()) { "Players must be created on the main looper" }
        val crossfadeFilter = CrossfadeFilterAudioProcessor()
        val echo = EchoAudioProcessor { internalAudioEffects }
        val reverb = ConvolutionReverbAudioProcessor { internalAudioEffects }
        val eightD = EightDAudioProcessor(eightDOrbit)

        val perPlayerRenderers =
            object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): AudioSink =
                    DefaultAudioSink
                        .Builder(context)
                        .setEnableFloatOutput(enableFloatOutput)
                        .setEnableAudioOutputPlaybackParameters(enableAudioTrackPlaybackParams)
                        .setAudioProcessorChain(
                            DefaultAudioSink.DefaultAudioProcessorChain(
                                arrayOf(echo, reverb, crossfadeFilter, eightD),
                                SilenceSkippingAudioProcessor(
                                    2_000_000,
                                    (20_000 / 2_000_000).toFloat(),
                                    2_000_000,
                                    0,
                                    256,
                                ),
                                SonicAudioProcessor(),
                            ),
                        ).build()
            }

        val player =
            ExoPlayer
                .Builder(context)
                .setAudioAttributes(audioAttributes, false)
                .setLoadControl(
                    DefaultLoadControl
                        .Builder()
                        .setBufferDurationsMs(
                            if (isPrecache) 5_000 else 20_000,
                            if (isPrecache) 15_000 else 50_000,
                            500,
                            1_500,
                        ).build(),
                ).setWakeMode(C.WAKE_MODE_NETWORK)
                .setHandleAudioBecomingNoisy(true)
                .setSeekForwardIncrementMs(5000)
                .setSeekBackIncrementMs(5000)
                .setMediaSourceFactory(mediaSourceFactory ?: MergingMediaSourceFactory(
                    androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                        androidx.media3.datasource.DataSource.Factory {
                            com.sonique.media3.service.download.DeferredDataSource { resources.await().dataSourceFactory.createDataSource() }
                        },
                        com.sonique.media3.di.provideExtractorFactory(),
                    ).setLoadErrorHandlingPolicy(LiveStreamAwareLoadErrorHandlingPolicy()), dataStoreManager,
                    isWatchVideoEnabled = { watchVideoEnabled },
                ))
                .setRenderersFactory(perPlayerRenderers)
                .build()

        player.playbackParameters = PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
        player.skipSilenceEnabled = internalSkipSilence
        player.addListener(
            object : Player.Listener {
                override fun onPlayWhenReadyChanged(
                    playWhenReady: Boolean,
                    reason: Int,
                ) {
                    if (playWhenReady) eightD.markStarted()
                }
            },
        )
        return PlayerWithFilter(player, crossfadeFilter)
    }


    override fun play() {
        Logger.d(TAG, "play() called (state: $internalState, playWhenReady: $internalPlayWhenReady)")
        coroutineScope.launch {
            when (internalState) {
                InternalState.READY, InternalState.ENDED, InternalState.PAUSED -> {
                    currentPlayer?.let { player ->
                        if (!requestAudioFocusInternal() && isInCall()) {
                            Logger.w(TAG, "Play: refused audio focus during a call, staying paused")
                            return@launch
                        }
                        if (internalState == InternalState.ENDED) {
                            Logger.d(TAG, "Play: replaying from the start after end of queue")
                            player.seekTo(0L)
                        }
                        internalPlayWhenReady = true
                        player.play()
                        transitionToState(if (player.isPlaying) InternalState.PLAYING else InternalState.PREPARING)
                        retryAudioFocusWhilePlaying()
                    } ?: Logger.w(TAG, "Play called but currentPlayer is null")
                }

                InternalState.PREPARING -> {
                    internalPlayWhenReady = true
                    Logger.d(TAG, "Play: During PREPARING - will auto-play when ready")
                }

                InternalState.PLAYING -> {
                    internalPlayWhenReady = true
                    cachedIsLoading = false
                }

                else -> {
                    Logger.w(TAG, "Play: Called in invalid state: $internalState")
                }
            }
        }
    }

    override fun pause() {
        Logger.d(TAG, "pause() called (state: $internalState, playWhenReady: $internalPlayWhenReady)")
        coroutineScope.launch {
            forwardingPlayer.suppressPlaybackEnded = false
            if (isCrossfading) {
                Logger.d(TAG, "Pause: committing incoming (A+1) and pausing in place")
                commitIncomingAsCurrentInternal()
            }

            when (internalState) {
                InternalState.PLAYING, InternalState.READY -> {
                    currentPlayer?.let { player ->
                        player.pause()
                        transitionToState(InternalState.PAUSED)
                        internalPlayWhenReady = false
                    }
                }

                InternalState.PREPARING -> {
                    internalPlayWhenReady = false
                    currentPlayer?.pause()
                }

                else -> {
                    Logger.w(TAG, "Pause: Called in invalid state: $internalState")
                }
            }
        }
    }

    override fun stop() {
        coroutineScope.launch {
            forwardingPlayer.suppressPlaybackEnded = false
            currentPlayer?.let { player ->
                Logger.d(TAG, "Stop called")
                player.stop()
                transitionToState(InternalState.IDLE)
                stopPositionUpdates()
                abandonAudioFocusInternal()
                notifyEqualizerIntent(false)
            }
        }
    }

    override fun setAudioEffects(effects: AudioEffects) {
        internalAudioEffects = effects
    }

    override fun setEightD(effect: EightDEffect?) {
        eightDOrbit.setEffect(effect)
    }

    private var pendingStartPosition: Long? = null

    override fun seekTo(positionMs: Long) {
        if (isCurrentTrackLive()) return
        if (currentLoadJob?.isActive == true || internalState == InternalState.PREPARING || currentPlayer?.mediaItemCount == 0) {
            pendingStartPosition = positionMs
        }
        currentPlayer?.let { player ->
            try {
                player.seekTo(positionMs)
                cachedPosition = positionMs
            } catch (e: Exception) {
                Logger.e(TAG, "Seek exception: ${e::class.simpleName}", e)
            }
        }
    }

    override fun seekTo(
        mediaItemIndex: Int,
        positionMs: Long,
    ) {
        if (mediaItemIndex !in playlist.indices) return

        pendingLoadIndex = mediaItemIndex
        currentLoadJob?.cancel()

        coroutineScope.launch {
            if (mediaItemIndex !in playlist.indices) return@launch

            if (isCrossfading) {
                Logger.d(TAG, "seekTo: Cancelling crossfade")
                crossfadeJob?.cancel()
                crossfadeJob = null
                currentPlayerFilter?.enabled = false
                secondaryPlayerFilter?.enabled = false
                secondaryPlayer?.release()
                secondaryPlayer = null
                secondaryPlayerFilter = null
                setCrossfading(false)
            }

            currentLoadJob?.cancel()

            localCurrentMediaItemIndex = mediaItemIndex
            queueOrder.unpinCurrent()
            loadAndPlayTrackInternal(mediaItemIndex, positionMs)
        }
    }

    override fun seekBack() {
        val newPosition = (cachedPosition - 5000).coerceAtLeast(0)
        seekTo(newPosition)
    }

    override fun seekForward() {
        val newPosition = (cachedPosition + 5000).coerceAtMost(cachedDuration)
        seekTo(newPosition)
    }

    override fun seekToNext() {
        coroutineScope.launch {
            val wasCrossfading = isCrossfading
            if (wasCrossfading) {
                Logger.d(TAG, "seekToNext: committing incoming (A+1), then advancing to A+2")
                commitIncomingAsCurrentInternal()
            }
            if (queueOrder.hasNext(ignoreRepeatOne = true)) {
                val nextIndex = queueOrder.nextIndex(ignoreRepeatOne = true)
                seekTo(nextIndex, 0)
            } else if (wasCrossfading) {
                forwardingPlayer.notifyMediaItemChanged()
            }
        }
    }

    override fun seekToPrevious() {
        coroutineScope.launch {
            if (isCrossfading) {
                Logger.d(TAG, "seekToPrevious: committing incoming (A+1) first")
                commitIncomingAsCurrentInternal()
            }

            val positionThresholdMs = 3000L
            if (cachedPosition > positionThresholdMs && !isCurrentTrackLive()) {
                Logger.d(TAG, "seekToPrevious: pos=${cachedPosition}ms > ${positionThresholdMs}ms — seeking to start")
                currentPlayer?.seekTo(0)
                cachedPosition = 0
            } else if (queueOrder.hasPrevious(ignoreRepeatOne = true)) {
                val prevIndex = queueOrder.previousIndex(ignoreRepeatOne = true)
                Logger.d(TAG, "seekToPrevious: pos=${cachedPosition}ms <= ${positionThresholdMs}ms — going to previous track index=$prevIndex")
                seekTo(prevIndex, 0)
            } else if (!isCurrentTrackLive()) {
                Logger.d(TAG, "seekToPrevious: No previous item, seeking to start")
                currentPlayer?.seekTo(0)
                cachedPosition = 0
            }
        }
    }

    override fun seekToPreviousMediaItem() {
        coroutineScope.launch {
            if (isCrossfading) {
                Logger.d(TAG, "seekToPreviousMediaItem: committing incoming (A+1) first")
                commitIncomingAsCurrentInternal()
            }

            if (queueOrder.hasPrevious(ignoreRepeatOne = true)) {
                val prevIndex = queueOrder.previousIndex(ignoreRepeatOne = true)
                Logger.d(TAG, "seekToPreviousMediaItem: jumping to previous index=$prevIndex")
                seekTo(prevIndex, 0)
            } else {
                Logger.d(TAG, "seekToPreviousMediaItem: No previous item — no-op")
            }
        }
    }

    override fun prepare() {
        if (playlist.isEmpty() || localCurrentMediaItemIndex < 0) return
        val alreadyPreparingOrReady =
            internalState != InternalState.ERROR &&
                (
                    pendingLoadIndex != null ||
                        (internalState.isInReadyState() && currentPlayer?.currentMediaItem?.mediaId == currentMediaItem?.mediaId)
                )
        if (alreadyPreparingOrReady) {
            Logger.d(TAG, "prepare() ignored: target load already pending/ready (pending=$pendingLoadIndex, index=$localCurrentMediaItemIndex)")
            return
        }
        val targetIndex = localCurrentMediaItemIndex
        pendingLoadIndex = targetIndex
        coroutineScope.launch {
            loadAndPlayTrackInternal(targetIndex, pendingStartPosition ?: 0L)
        }
    }


    override fun setMediaItem(mediaItem: GenericMediaItem) {
        pendingStartPosition = null
        pendingLoadIndex = 0
        currentLoadJob?.cancel()

        queueOrder.set(mediaItem)

        notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

        coroutineScope.launch {
            cancelPrecaching()
            clearAllPrecacheInternal()
            loadAndPlayTrackInternal(0, 0)
        }
    }

    override fun addMediaItems(mediaItems: List<GenericMediaItem>) {
        if (mediaItems.isEmpty()) return
        val wasEmpty = playlist.isEmpty()
        mediaItems.forEach { queueOrder.add(it) }
        notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

        if (wasEmpty) {
            pendingLoadIndex = 0
            coroutineScope.launch {
                localCurrentMediaItemIndex = 0
                loadAndPlayTrackInternal(0, 0)
            }
        } else if (currentPlayer?.playbackState == Player.STATE_READY) {
            coroutineScope.launch {
                triggerPrecachingInternal()
            }
        }
    }

    override fun addMediaItem(mediaItem: GenericMediaItem) {
        val wasEmpty = playlist.isEmpty()
        queueOrder.add(mediaItem)

        notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

        if (wasEmpty) {
            pendingLoadIndex = 0
            coroutineScope.launch {
                localCurrentMediaItemIndex = 0
                loadAndPlayTrackInternal(0, 0)
            }
        } else if (currentPlayer?.playbackState == Player.STATE_READY) {
            val landsInPrecache =
                if (internalShuffleModeEnabled) {
                    val currentTrack = playlist.getOrNull(localCurrentMediaItemIndex)
                    val timeline = queueOrder.timeline()
                    val gap = timeline.indexOf(mediaItem) - (if (currentTrack != null) timeline.indexOf(currentTrack) else -1)
                    gap in 1..maxPrecacheCount
                } else {
                    playlist.size - 1 - currentMediaItemIndex <= maxPrecacheCount
                }
            if (landsInPrecache) {
                coroutineScope.launch {
                    triggerPrecachingInternal()
                }
            }
        }
    }

    override fun addMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        if (index in 0..playlist.size) {
            val wasEmpty = playlist.isEmpty()
            queueOrder.insert(index, mediaItem)

            notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

            if (wasEmpty) {
                pendingLoadIndex = 0
                coroutineScope.launch {
                    localCurrentMediaItemIndex = 0
                    loadAndPlayTrackInternal(0, 0)
                }
            } else if (currentPlayer?.playbackState == Player.STATE_READY) {
                val landsInPrecache =
                    if (internalShuffleModeEnabled) {
                        val currentTrack = playlist.getOrNull(localCurrentMediaItemIndex)
                        val timeline = queueOrder.timeline()
                        val gap = timeline.indexOf(mediaItem) - (if (currentTrack != null) timeline.indexOf(currentTrack) else -1)
                        gap in 1..maxPrecacheCount
                    } else {
                        index - 1 - currentMediaItemIndex <= maxPrecacheCount
                    }
                if (landsInPrecache) {
                    coroutineScope.launch {
                        triggerPrecachingInternal()
                    }
                }
            }
        }
    }

    override fun removeMediaItem(index: Int) {
        coroutineScope.launch {
            if (index !in playlist.indices) return@launch
            val previousIndex = localCurrentMediaItemIndex
            val track = queueOrder.remove(index)

            precachedPlayers.remove(track.mediaId)?.let { cached ->
                cached.retryListener?.let { cached.player.removeListener(it) }
                cleanupPlayerInternal(cached.player)
            }

            if (index == previousIndex) {
                if (localCurrentMediaItemIndex >= 0) {
                    pendingLoadIndex = localCurrentMediaItemIndex
                    loadAndPlayTrackInternal(localCurrentMediaItemIndex, 0)
                } else {
                    pendingLoadIndex = null
                    cleanupCurrentPlayerInternal()
                }
            } else {
                triggerPrecachingInternal()
            }

            notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")
        }
    }

    override fun removeMediaItems(
        fromIndex: Int,
        toIndex: Int,
        onRemoved: (removedIds: List<String>) -> Unit,
    ) {
        coroutineScope.launch {
            val refused =
                fromIndex < 0 ||
                    toIndex <= fromIndex ||
                    toIndex > playlist.size ||
                    toIndex > localCurrentMediaItemIndex ||
                    isCrossfading ||
                    internalShuffleModeEnabled
            if (refused) {
                onRemoved(emptyList())
                return@launch
            }

            val removed = queueOrder.removeRange(fromIndex, toIndex)
            if (removed.isEmpty()) {
                onRemoved(emptyList())
                return@launch
            }
            onRemoved(removed.map { it.mediaId })

            removed.forEach { track ->
                precachedPlayers.remove(track.mediaId)?.let { cached ->
                    cached.retryListener?.let { cached.player.removeListener(it) }
                    cleanupPlayerInternal(cached.player)
                }
            }

            triggerPrecachingInternal()
            notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")
        }
    }

    override fun moveMediaItem(
        fromIndex: Int,
        toIndex: Int,
    ) {
        if (fromIndex !in playlist.indices || toIndex !in playlist.indices) return

        queueOrder.move(fromIndex, toIndex)

        notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

        coroutineScope.launch {
            triggerPrecachingInternal()
        }
    }

    override fun moveShuffledItem(
        fromShuffledIndex: Int,
        toShuffledIndex: Int,
    ) {
        coroutineScope.launch {
            if (!internalShuffleModeEnabled) return@launch
            if (!queueOrder.moveShuffled(fromShuffledIndex, toShuffledIndex)) return@launch

            notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")
            triggerPrecachingInternal()
        }
    }

    override fun clearMediaItems() {
        pendingLoadIndex = null
        currentLoadJob?.cancel()
        pendingStartPosition = null
        queueOrder.clear()
        notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

        coroutineScope.launch {
            cleanupCurrentPlayerInternal()
            clearAllPrecacheInternal()
        }
    }

    override fun replaceMediaItem(
        index: Int,
        mediaItem: GenericMediaItem,
    ) {
        if (index !in playlist.indices) return

        coroutineScope.launch {
            if (index !in playlist.indices) return@launch

            val oldItem = playlist.getOrNull(index)
            queueOrder.replace(index, mediaItem)

            precachedPlayers.remove(mediaItem.mediaId)?.let { cached ->
                cached.retryListener?.let { cached.player.removeListener(it) }
                cleanupPlayerInternal(cached.player)
            }

            notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

            val mediaIdChanged = oldItem != null && oldItem.mediaId != mediaItem.mediaId
            if (index == localCurrentMediaItemIndex && mediaIdChanged) {
                pendingLoadIndex = index
                loadAndPlayTrackInternal(index, 0)
            } else {
                triggerPrecachingInternal()
            }
        }
    }

    override fun getMediaItemAt(index: Int): GenericMediaItem? = playlist.getOrNull(index)

    override fun getCurrentMediaTimeLine(): List<GenericMediaItem> = queueOrder.timeline()

    override fun getUnshuffledIndex(shuffledIndex: Int): Int = queueOrder.originalIndex(shuffledIndex)

    override val isPlaying: Boolean
        get() = internalState == InternalState.PLAYING

    override val currentPosition: Long
        get() {
            val timelinePlayer = if (isCrossfading) secondaryPlayer ?: currentPlayer else currentPlayer
            // Room commands and persistence capture their timestamp on the player thread.
            // Pairing that timestamp with the 200 ms polling cache adds avoidable drift.
            return if (timelinePlayer != null && android.os.Looper.myLooper() == timelinePlayer.applicationLooper) {
                timelinePlayer.currentPosition
            } else cachedPosition
        }

    override val duration: Long
        get() {
            // Report the incoming track's duration during a crossfade so position, lyrics, and UI update cleanly.
            val timelinePlayer = if (isCrossfading) secondaryPlayer ?: currentPlayer else currentPlayer
            return timelinePlayer?.duration ?: cachedDuration
        }

    override val bufferedPosition: Long
        get() = cachedBufferedPosition

    override val bufferedPercentage: Int
        get() {
            val dur = duration
            if (dur <= 0) return 0
            return ((bufferedPosition * 100) / dur).toInt().coerceIn(0, 100)
        }

    override val currentMediaItem: GenericMediaItem?
        get() = playlist.getOrNull(localCurrentMediaItemIndex)

    override val currentMediaItemIndex: Int
        get() = localCurrentMediaItemIndex

    override val mediaItemCount: Int
        get() = playlist.size

    override val contentPosition: Long
        get() = currentPosition

    override val playbackState: Int
        get() =
            when (internalState) {
                InternalState.IDLE -> PlayerConstants.STATE_IDLE
                InternalState.PREPARING -> PlayerConstants.STATE_BUFFERING
                InternalState.READY -> PlayerConstants.STATE_READY
                InternalState.PLAYING -> PlayerConstants.STATE_READY
                InternalState.ENDED -> PlayerConstants.STATE_ENDED
                InternalState.ERROR -> PlayerConstants.STATE_IDLE
                InternalState.PAUSED -> PlayerConstants.STATE_READY
            }


    override fun hasNextMediaItem(): Boolean = queueOrder.hasNext(ignoreRepeatOne = true)
    override fun hasPreviousMediaItem(): Boolean = queueOrder.hasPrevious(ignoreRepeatOne = true)
    private fun getNextMediaItemIndex(): Int = queueOrder.nextIndex(ignoreRepeatOne = true)
    private fun getPreviousMediaItemIndex(): Int = queueOrder.previousIndex(ignoreRepeatOne = true)

    private var shuffleSelectedBeforeReady = false
    private var repeatSelectedBeforeReady = false

    override var shuffleModeEnabled: Boolean
        get() = internalShuffleModeEnabled
        set(value) {
            shuffleSelectedBeforeReady = true
            if (internalShuffleModeEnabled == value) return

            internalShuffleModeEnabled = value

            val mediaItemList = getShuffledMediaItemList()
            listeners.forEach { it.onShuffleModeEnabledChanged(value, mediaItemList) }
            notifyTimelineChanged("TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED")

            Logger.d(TAG, "Shuffle mode ${if (value) "enabled" else "disabled"}")
        }

    override var repeatMode: Int
        get() = internalRepeatMode
        set(value) {
            repeatSelectedBeforeReady = true
            if (internalRepeatMode == value) return
            internalRepeatMode = value
            listeners.forEach { it.onRepeatModeChanged(value) }
        }

    override var playWhenReady: Boolean
        get() = internalPlayWhenReady
        set(value) {
            internalPlayWhenReady = value
            if (value) play() else pause()
        }

    override var playbackParameters: GenericPlaybackParameters
        get() = GenericPlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
        set(value) {
            internalPlaybackSpeed = value.speed
            internalPlaybackPitch = value.pitch
            val params = PlaybackParameters(value.speed, value.pitch)
            currentPlayer?.playbackParameters = params
            secondaryPlayer?.playbackParameters = params
        }


    override val audioSessionId: Int
        get() = currentPlayer?.audioSessionId ?: 0

    override var volume: Float
        get() = internalVolume
        set(value) {
            Logger.w(TAG, "Setting volume to $value")
            internalVolume = value.coerceIn(0f, 1f)
            currentPlayer?.volume = internalVolume
            listeners.forEach { it.onVolumeChanged(internalVolume) }
        }

    override var skipSilenceEnabled: Boolean
        get() = internalSkipSilence
        set(value) {
            internalSkipSilence = value
            currentPlayer?.skipSilenceEnabled = value
            secondaryPlayer?.skipSilenceEnabled = value
        }

    override var albumTrackIds: Set<String>
        get() = internalAlbumTrackIds
        set(value) {
            internalAlbumTrackIds = value
        }


    override fun addListener(listener: MediaPlayerListener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: MediaPlayerListener) {
        listeners.remove(listener)
    }


    override fun release() {
        eightDOrbit.setPlaying(false)
        focusRetryJob?.cancel()
        currentLoadJob?.cancel()
        precacheJob?.cancel()
        positionUpdateJob?.cancel()

        crossfadeJob?.cancel()
        secondaryPlayer?.release()
        secondaryPlayer = null
        secondaryPlayerFilter = null
        currentPlayerFilter = null
        isCrossfading = false

        abandonAudioFocusInternal()
        cleanupCurrentPlayerInternal()
        clearAllPrecacheInternal()
        listeners.clear()
    }


    private fun propagatePlayerError(error: PlaybackException) {
        val genericError =
            PlayerError(
                errorCode = mapPlaybackErrorCode(error.errorCode),
                errorCodeName = error.errorCodeName,
                message = error.message,
            )
        Logger.e(TAG, "Playback error: ${error.errorCodeName}: ${error.message}")
        listeners.forEach { it.onPlayerError(genericError) }
        transitionToState(InternalState.ERROR)
    }

    private fun transitionToState(newState: InternalState) {
        if (internalState == newState) {
            Logger.d(TAG, "State transition ignored: already in $newState")
            return
        }

        val oldState = internalState
        internalState = newState
        eightDOrbit.setPlaying(newState == InternalState.PLAYING)

        Logger.d(TAG, "State: $oldState -> $newState (playWhenReady=$internalPlayWhenReady)")

        currentPlayer?.let {
            val dur = it.duration
            if (dur > 0L) {
                cachedDuration = dur
            }
        }

        when (newState) {
            InternalState.PAUSED -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_READY) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }

            InternalState.IDLE -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_IDLE) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }

            InternalState.PREPARING -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_BUFFERING) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }

            InternalState.READY -> {
                if (internalPlayWhenReady) {
                    play()
                } else {
                    listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_READY) }
                    listeners.forEach { it.onIsPlayingChanged(false) }
                }
            }

            InternalState.PLAYING -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_READY) }
                listeners.forEach { it.onIsLoadingChanged(false) }
                listeners.forEach { it.onIsPlayingChanged(true) }
            }

            InternalState.ENDED -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_ENDED) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }

            InternalState.ERROR -> {
                listeners.forEach { it.onPlaybackStateChanged(PlayerConstants.STATE_IDLE) }
                listeners.forEach { it.onIsPlayingChanged(false) }
            }
        }
    }


    private var initialSettingsApplied = false

    private suspend fun awaitPlaybackResources(): MergingMediaSourceFactory {
        val snapshot = settings.awaitLoaded()
        val ready = resources.await()
        applyCrossfadeSettings(snapshot)
        internalAudioEffects = snapshot.audioEffects
        if (!initialSettingsApplied) {
            internalPlaybackSpeed = snapshot.speed
            internalPlaybackPitch = Math.pow(2.0, snapshot.pitch / 12.0).toFloat()
            internalSkipSilence = snapshot.skipSilence
            if (snapshot.savePlaybackState) {
                if (!shuffleSelectedBeforeReady) shuffleModeEnabled = snapshot.shuffle
                if (!repeatSelectedBeforeReady) repeatMode = snapshot.repeatMode
            }
            initialSettingsApplied = true
        }
        return ready.mediaSourceFactory
    }

    private fun loadAndPlayTrackInternal(
        index: Int,
        startPositionMs: Long,
        forcePlay: Boolean = false,
    ) {
        if (index !in playlist.indices) {
            pendingLoadIndex = null
            return
        }

        val mediaItem = playlist[index]
        val videoId = mediaItem.mediaId
        pendingLoadIndex = index
        if (forcePlay) internalPlayWhenReady = true
        transitionToState(InternalState.PREPARING)

        currentLoadJob?.cancel()

        currentLoadJob =
            coroutineScope.launch {
                try {
                    val readyFactory = awaitPlaybackResources()
                    transitionToState(InternalState.PREPARING)

                    listeners.forEach {
                        it.onMediaItemTransition(
                            mediaItem,
                            PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                        )
                    }

                    val cachedPlayerEntry =
                        precachedPlayers.remove(videoId)?.let { cached ->
                            cached.retryListener?.let { cached.player.removeListener(it) }
                            if (cached.player.playerError == null) {
                                cached
                            } else {
                                Logger.w(TAG, "Precached player for $videoId failed while waiting; rebuilding")
                                cleanupPlayerInternal(cached.player)
                                null
                            }
                        }
                    val player: ExoPlayer
                    val playerFilter: CrossfadeFilterAudioProcessor?
                    if (cachedPlayerEntry?.player != null) {
                        Logger.d(TAG, "Using precached player for $videoId")
                        player = cachedPlayerEntry.player
                        playerFilter = cachedPlayerEntry.filter
                    } else {
                        Logger.d(TAG, "Creating new player for $videoId")
                        val pwf = createExoPlayerInstance(readyFactory)
                        player = pwf.player
                        playerFilter = pwf.filter
                        player.setMediaItem(mediaItem.toMedia3MediaItem())
                        player.prepare()
                    }

                    cleanupPlayerListenerInternal()
                    stopPositionUpdates()
                    crossfadeJob?.cancel()
                    crossfadeJob = null
                    setCrossfading(false)

                    val oldPlayer = currentPlayer

                    currentPlayer = player
                    currentPlayerFilter = playerFilter

                    setupPlayerListenerInternal(player)

                    forwardingPlayer.swapDelegate(player)

                    forwardingPlayer.notifyMediaItemChanged()

                    if (oldPlayer != null && oldPlayer !== player) {
                        try {
                            oldPlayer.stop()
                            oldPlayer.release()
                        } catch (e: Exception) {
                            Logger.w(TAG, "Error releasing old player: ${e::class.simpleName}")
                        }
                    }

                    player.volume = internalVolume
                    player.playbackParameters = PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
                    player.skipSilenceEnabled = internalSkipSilence

                    val position = pendingStartPosition ?: startPositionMs
                    pendingStartPosition = null
                    if (position > 0) {
                        player.seekTo(position)
                    }
                    cachedPosition = position

                    val blockedByCall = internalPlayWhenReady && !requestAudioFocusInternal() && isInCall()
                    if (internalPlayWhenReady && !blockedByCall) {
                        player.play()
                        transitionToState(if (player.isPlaying) InternalState.PLAYING else InternalState.PREPARING)
                        retryAudioFocusWhilePlaying()
                    } else {
                        if (blockedByCall) {
                            Logger.w(TAG, "Auto-play: refused audio focus during a call, loaded paused")
                            internalPlayWhenReady = false
                        }
                        player.pause()
                        transitionToState(if (player.playbackState == Player.STATE_READY) InternalState.READY else InternalState.PREPARING)
                    }

                    forwardingPlayer.suppressPlaybackEnded = false

                    startPositionUpdates()

                    if (crossfadeEnabled && crossfadeDurationMs == DataStoreManager.CROSSFADE_DURATION_AUTO) {
                        loadAudioMetaIfNeeded(videoId)
                    }
                    // Precache upcoming tracks only once this player reaches STATE_READY so startup extraction/bandwidth stays uncontended.
                    if (player.playbackState == Player.STATE_READY) {
                        triggerPrecachingInternal()
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    pendingLoadIndex = null
                    Logger.e(TAG, "Load track error", e)
                    listeners.forEach { it.onPlayerError(PlayerError(2000, "PLAYBACK_RESOURCES_UNAVAILABLE", "Playback resources unavailable. Check settings and retry.")) }
                    forwardingPlayer.suppressPlaybackEnded = false
                    transitionToState(InternalState.ERROR)
                }
            }
    }


    private fun setupPlayerListenerInternal(player: ExoPlayer) {
        cleanupPlayerListenerInternal()

        val listener =
            object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (player !== currentPlayer) return
                    if (reason != Player.DISCONTINUITY_REASON_SEEK &&
                        reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                    ) {
                        return
                    }
                    cachedPosition = newPosition.positionMs
                    listeners.forEach { it.onSeek(newPosition.positionMs) }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (player === currentPlayer) internalPlayWhenReady = playWhenReady
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player !== currentPlayer) return
                    when (playbackState) {
                        Player.STATE_ENDED -> {
                            // The incoming track already owns the queue index during a fade.
                            // An outgoing EOF must not advance that queue a second time.
                            if (isCrossfading && secondaryPlayer != null) return
                            Logger.d(TAG, "End of stream reached")
                            if (hasNextMediaItem() || internalRepeatMode == PlayerConstants.REPEAT_MODE_ONE) {
                                forwardingPlayer.suppressPlaybackEnded = true
                                transitionToState(InternalState.PREPARING)
                            } else {
                                transitionToState(InternalState.ENDED)
                            }
                            handleTrackEndInternal()
                        }

                        Player.STATE_READY -> {
                            if (cachedIsLoading && player == currentPlayer) {
                                cachedIsLoading = false
                                listeners.forEach { it.onIsLoadingChanged(false) }
                            }
                            if (pendingLoadIndex == localCurrentMediaItemIndex) {
                                pendingLoadIndex = null
                            }
                            val dur = player.duration
                            if (dur > 0) cachedDuration = dur
                            retryCount = 0
                            retryVideoId = null
                            if (internalState == InternalState.PREPARING) {
                                if (internalPlayWhenReady) player.play() else transitionToState(InternalState.READY)
                            }
                            triggerPrecachingInternal()
                        }

                        Player.STATE_BUFFERING -> {
                            transitionToState(InternalState.PREPARING)
                        }
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (player != currentPlayer) {
                        Logger.d(TAG, "Ignoring onPlaybackStateChanged from non-current player")
                        return
                    }
                    if (isPlaying) {
                        if (internalState != InternalState.PLAYING) {
                            transitionToState(InternalState.PLAYING)
                            notifyEqualizerIntent(true)
                        }
                    } else {
                        if (internalState == InternalState.PLAYING) {
                            if (!player.playWhenReady) {
                                transitionToState(InternalState.PAUSED)
                                notifyEqualizerIntent(false)
                            }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (player != currentPlayer) {
                        Logger.d(TAG, "Ignoring onPlayerError from non-current player")
                        return
                    }

                    val isRetryableSourceError = error.isRetryableSourceError()

                    val currentVideoId = playlist.getOrNull(localCurrentMediaItemIndex)?.mediaId
                    if (error.isLiveStreamDetected() && currentVideoId != null) {
                        Logger.w(TAG, "$currentVideoId is a live stream; reloading as HLS")
                        coroutineScope.launch {
                            precachedPlayers.remove(currentVideoId)?.let { cached ->
                                cached.retryListener?.let { cached.player.removeListener(it) }
                                cleanupPlayerInternal(cached.player)
                            }
                            loadAndPlayTrackInternal(localCurrentMediaItemIndex, 0L, forcePlay = true)
                        }
                        return
                    }
                    if (error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND) {
                        Logger.w(
                            TAG,
                            "Cache disappeared mid-read for $currentVideoId — retrying to resolve a real URL.",
                        )
                    }
                    if (isRetryableSourceError && currentVideoId != null) {
                        if (retryVideoId != currentVideoId) {
                            retryVideoId = currentVideoId
                            retryCount = 0
                        }
                        if (retryCount < maxRetryCount) {
                            retryCount++
                            Logger.w(TAG, "Retryable source error (attempt $retryCount/$maxRetryCount) for $currentVideoId: ${error.errorCodeName}")
                            val resumePositionMs = cachedPosition.coerceAtLeast(0L)
                            coroutineScope.launch {
                                try {
                                    streamRepository.invalidateFormat(currentVideoId)
                                    streamRepository.invalidateFormat("${com.sonique.common.MERGING_DATA_TYPE.VIDEO}$currentVideoId")
                                    precachedPlayers.remove(currentVideoId)?.let { cached ->
                                        cached.retryListener?.let { cached.player.removeListener(it) }
                                        cached.player.release()
                                    }
                                    loadAndPlayTrackInternal(localCurrentMediaItemIndex, resumePositionMs, forcePlay = true)
                                } catch (e: Exception) {
                                    if (e is CancellationException) throw e
                                    Logger.e(TAG, "Retry failed: ${e.message}", e)
                                    propagatePlayerError(error)
                                }
                            }
                            return
                        }
                        Logger.e(TAG, "Max retries ($maxRetryCount) exhausted for $currentVideoId")
                    }

                    propagatePlayerError(error)
                }

                override fun onIsLoadingChanged(isLoading: Boolean) {
                    val isPlaybackStalled = isLoading && player.playbackState == Player.STATE_BUFFERING && player.playWhenReady
                    val isCurrentPlayer = player == currentPlayer
                    Logger.d(TAG, "onIsLoadingChanged: isLoading=$isLoading, isPlaybackStalled=$isPlaybackStalled, isCurrentPlayer=$isCurrentPlayer")
                    if (cachedIsLoading != isPlaybackStalled && isCurrentPlayer) {
                        cachedIsLoading = isPlaybackStalled
                        listeners.forEach { it.onIsLoadingChanged(isPlaybackStalled) }
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (player != currentPlayer) {
                        Logger.d(TAG, "Ignoring onPlaybackStateChanged from non-current player")
                        return
                    }
                    val genericTracks = tracks.toGenericTracks()
                    listeners.forEach { it.onTracksChanged(genericTracks) }
                }

                override fun onEvents(
                    player: Player,
                    events: Player.Events,
                ) {
                    if (player != currentPlayer) {
                        Logger.d(TAG, "Ignoring onPlaybackStateChanged from non-current player")
                        return
                    }
                    val shouldBePlaying =
                        !(player.playbackState == Player.STATE_ENDED || !player.playWhenReady)
                    if (events.containsAny(
                            Player.EVENT_PLAYBACK_STATE_CHANGED,
                            Player.EVENT_PLAY_WHEN_READY_CHANGED,
                            Player.EVENT_IS_PLAYING_CHANGED,
                            Player.EVENT_POSITION_DISCONTINUITY,
                        )
                    ) {
                        if (shouldBePlaying) {
                            listeners.forEach { it.shouldOpenOrCloseEqualizerIntent(true) }
                        } else {
                            listeners.forEach { it.shouldOpenOrCloseEqualizerIntent(false) }
                        }
                    }
                }
            }

        player.addListener(listener)
        activePlayerListener = listener
    }

    private fun cleanupPlayerListenerInternal() {
        activePlayerListener?.let { listener ->
            currentPlayer?.removeListener(listener)
            secondaryPlayer?.removeListener(listener)
        }
        activePlayerListener = null
    }


    private fun cleanupPlayerInternal(player: ExoPlayer) {
        try {
            player.stop()
            player.release()
        } catch (e: Exception) {
            Logger.w(TAG, "Error cleaning up player: ${e::class.simpleName}")
        }
    }

    private fun cleanupCurrentPlayerInternal() {
        stopPositionUpdates()
        cleanupPlayerListenerInternal()

        crossfadeJob?.cancel()
        crossfadeJob = null
        setCrossfading(false)

        currentPlayer?.let { cleanupPlayerInternal(it) }
        currentPlayer = null
    }

    private fun commitIncomingAsCurrentInternal() {
        val incoming = secondaryPlayer ?: return
        val outgoing = currentPlayer
        crossfadeJob?.cancel()
        crossfadeJob = null
        stopPositionUpdates()
        // Transfer ownership before stopping the outgoing player. Its callbacks must not
        // overwrite the incoming player's intent, and fade cancellation must not release it.
        currentPlayer = incoming
        currentPlayerFilter = secondaryPlayerFilter
        secondaryPlayer = null
        secondaryPlayerFilter = null
        internalPlayWhenReady = incoming.playWhenReady
        outgoing?.let { cleanupPlayerInternal(it) }

        currentPlayerFilter?.enabled = false
        currentPlayer?.volume = internalVolume
        currentPlayer?.playbackParameters = PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
        currentPlayer?.skipSilenceEnabled = internalSkipSilence

        setCrossfading(false)
        crossfadeFromIndex = -1
        transitionToState(if (incoming.isPlaying) InternalState.PLAYING else
            if (incoming.playbackState == Player.STATE_READY) InternalState.PAUSED else InternalState.PREPARING)
        startPositionUpdates()
    }


    private fun isCurrentTrackTooShortForCrossfade(): Boolean {
        val duration = currentPlayer?.duration ?: return false
        if (duration <= 0L) return false
        val fadeMs =
            if (crossfadeDurationMs == DataStoreManager.CROSSFADE_DURATION_AUTO) {
                resolveAutoCrossfadeDurationMs(
                    currentMediaItem?.mediaId ?: "",
                    playlist.getOrNull(getNextMediaItemIndex())?.mediaId ?: "",
                )
            } else {
                crossfadeDurationMs
            }
        return duration < maxOf(MIN_CROSSFADE_TRACK_MS, fadeMs * 3L)
    }

    private fun isNextTrackVideo(): Boolean =
        watchVideoEnabled && playlist.getOrNull(getNextMediaItemIndex())?.isVideo() == true

    private fun isCurrentTrackVideo(): Boolean = watchVideoEnabled && currentMediaItem?.isVideo() == true

    private fun isCurrentTrackLive(): Boolean = currentMediaItem?.mediaId?.let(LiveStreamRegistry::isLive) == true

    private fun isNextTrackLive(): Boolean =
        playlist.getOrNull(getNextMediaItemIndex())?.mediaId?.let(LiveStreamRegistry::isLive) == true

    private fun isWithinAlbum(): Boolean {
        if (!skipCrossfadeInAlbum) return false
        val ids = internalAlbumTrackIds
        if (ids.isEmpty()) return false
        val current = currentMediaItem?.mediaId ?: return false
        val next = playlist.getOrNull(getNextMediaItemIndex())?.mediaId ?: return false
        return current in ids && next in ids
    }

    private fun handleTrackEndInternal() {
        val shouldCrossfade =
            crossfadeEnabled &&
                !crossfadeSuppressed &&
                internalRepeatMode != PlayerConstants.REPEAT_MODE_ONE &&
                hasNextMediaItem() &&
                !isCrossfading &&
                !isCurrentTrackVideo() &&
                !isNextTrackVideo() &&
                !isCurrentTrackLive() &&
                !isNextTrackLive() &&
                !isCurrentTrackTooShortForCrossfade() &&
                !isWithinAlbum()

        if (shouldCrossfade) {
            val nextIndex = getNextMediaItemIndex()
            triggerCrossfadeTransition(nextIndex)
        } else {
            when (internalRepeatMode) {
                PlayerConstants.REPEAT_MODE_ONE -> {
                    seekTo(localCurrentMediaItemIndex, 0)
                }

                PlayerConstants.REPEAT_MODE_ALL -> {
                    if (hasNextMediaItem()) {
                        seekToNext()
                    }
                }

                else -> {
                    if (hasNextMediaItem()) {
                        seekToNext()
                    } else {
                        notifyEqualizerIntent(false)
                    }
                }
            }
        }
    }


    private fun triggerCrossfadeTransition(nextIndex: Int) {
        if (nextIndex !in playlist.indices || isCrossfading) return

        if (internalShuffleModeEnabled) queueOrder.pinNext(playlist[nextIndex])

        coroutineScope.launch {
            try {
                val nextMediaItem = playlist.getOrNull(nextIndex) ?: return@launch
                setCrossfading(true)
                val nextVideoId = nextMediaItem.mediaId

                Logger.d(TAG, "Starting crossfade to track $nextIndex")

                val cachedPlayerEntry =
                    precachedPlayers.remove(nextVideoId)?.let { cached ->
                        cached.retryListener?.let { cached.player.removeListener(it) }
                        if (cached.player.playerError == null) {
                            cached
                        } else {
                            Logger.w(TAG, "Precached crossfade player for $nextVideoId failed while waiting; rebuilding")
                            cleanupPlayerInternal(cached.player)
                            null
                        }
                    }
                val nextPlayer: ExoPlayer
                val nextFilter: CrossfadeFilterAudioProcessor?
                if (cachedPlayerEntry?.player != null) {
                    nextPlayer = cachedPlayerEntry.player
                    nextFilter = cachedPlayerEntry.filter
                } else {
                    val pwf = createExoPlayerInstance(awaitPlaybackResources())
                    nextPlayer = pwf.player
                    nextFilter = pwf.filter
                    nextPlayer.setMediaItem(nextMediaItem.toMedia3MediaItem())
                    nextPlayer.prepare()
                }

                secondaryPlayer = nextPlayer
                secondaryPlayerFilter = nextFilter
                setupPlayerListenerInternal(nextPlayer)
                nextPlayer.skipSilenceEnabled = internalSkipSilence
                nextPlayer.volume = 0f

                forwardingPlayer.swapDelegate(nextPlayer)

                requestAudioFocusInternal()
                nextPlayer.play()

                forwardingPlayer.suppressPlaybackEnded = false

                forwardingPlayer.notifyMediaItemChanged()

                val currentVideoId = playlist.getOrNull(localCurrentMediaItemIndex)?.mediaId ?: ""

                val isAutoMode = crossfadeDurationMs == DataStoreManager.CROSSFADE_DURATION_AUTO
                if (isAutoMode) {
                    loadAudioMetaIfNeeded(currentVideoId)
                    loadAudioMetaIfNeeded(nextVideoId)
                }
                val resolvedConfigDurationMs =
                    if (isAutoMode) {
                        resolveAutoCrossfadeDurationMs(currentVideoId, nextVideoId)
                    } else {
                        crossfadeDurationMs
                    }
                val bpmSpeedRatio = if (isAutoMode) calculateBpmSpeedRatio(currentVideoId, nextVideoId) else 1.0f
                val keyPitchRatio = if (isAutoMode) calculateKeyPitchRatio(currentVideoId, nextVideoId) else 1.0f

                nextPlayer.playbackParameters =
                    PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)

                crossfadeFromIndex = localCurrentMediaItemIndex
                localCurrentMediaItemIndex = nextIndex
                queueOrder.unpinCurrent()

                listeners.forEach {
                    it.onMediaItemTransition(
                        nextMediaItem,
                        PlayerConstants.MEDIA_ITEM_TRANSITION_REASON_AUTO,
                    )
                }

                Logger.d(TAG, "Now playing updated to track $nextIndex during crossfade")

                val actualTimeRemaining =
                    currentPlayer?.let { player ->
                        val dur = player.duration
                        val pos = player.currentPosition
                        val speed = internalPlaybackSpeed.coerceAtLeast(0.1f)
                        if (dur > 0 && pos >= 0) ((dur - pos) / speed).toLong() else resolvedConfigDurationMs.toLong()
                    } ?: resolvedConfigDurationMs.toLong()

                val effectiveCrossfadeDurationMs =
                    minOf(resolvedConfigDurationMs.toLong(), actualTimeRemaining)
                        .coerceAtLeast(1000L)
                        .toInt()

                Logger.d(
                    TAG,
                    "Crossfade duration: configured=${resolvedConfigDurationMs}ms (auto=$isAutoMode), " +
                        "bpmRatio=$bpmSpeedRatio, pitchRatio=$keyPitchRatio, " +
                        "actualRemaining=${actualTimeRemaining}ms, effective=${effectiveCrossfadeDurationMs}ms",
                )

                performCrossfade(nextIndex, nextPlayer, effectiveCrossfadeDurationMs, bpmSpeedRatio, keyPitchRatio)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Logger.e(TAG, "Crossfade error: ${e::class.simpleName}", e)
                setCrossfading(false)
                seekTo(nextIndex, 0)
            }
        }
    }

    private fun sigmoid(
        t: Float,
        k: Float = DJ_FILTER_SIGMOID_K,
    ): Float = 1.0f / (1.0f + exp(-k * (t - 0.5f)))

    private fun exponentialInterpolate(
        start: Float,
        end: Float,
        t: Float,
    ): Float {
        if (start <= 0f || end <= 0f) return end
        return exp(ln(start) + (ln(end) - ln(start)) * t).toFloat()
    }

    private suspend fun performCrossfade(
        nextIndex: Int,
        nextPlayer: ExoPlayer,
        effectiveDurationMs: Int,
        targetSpeedRatio: Float = 1.0f,
        targetPitchRatio: Float = 1.0f,
    ) {
        val steps = 50
        val delayPerStep = (effectiveDurationMs / steps).coerceAtLeast(20)
        val targetVolume = internalVolume
        val useDjFilter = djCrossfadeEnabled
        val useAutoMixRamp = targetSpeedRatio != 1.0f || targetPitchRatio != 1.0f
        Logger.d(
            TAG,
            "Crossfade animation: ${effectiveDurationMs}ms, $steps steps, ${delayPerStep}ms/step, " +
                "dj=$useDjFilter, autoMix=$useAutoMixRamp (speed=$targetSpeedRatio, pitch=$targetPitchRatio)",
        )

        if (useDjFilter) {
            currentPlayerFilter?.let { filter ->
                filter.filterType = BiquadFilter.FilterType.LOW_PASS
                filter.cutoffFrequencyHz = LPF_START_HZ
                filter.enabled = true
            }
            secondaryPlayerFilter?.let { filter ->
                filter.filterType = BiquadFilter.FilterType.HIGH_PASS
                filter.cutoffFrequencyHz = HPF_START_HZ
                filter.enabled = true
            }
        }

        var lastOutgoingSpeed = -1f
        var lastOutgoingPitch = -1f

        val bpmRampPortion = BPM_RAMP_PORTION

        crossfadeJob?.cancel()
        crossfadeJob =
            coroutineScope.launch {
                try {
                    val fadeStart = TimeSource.Monotonic.markNow()
                    for (step in 0..steps) {
                        if (!isActive) break
                        val wait = effectiveDurationMs.toLong() * step / steps - fadeStart.elapsedNow().inWholeMilliseconds
                        if (wait > 0) delay(wait)

                        val progress =
                            (fadeStart.elapsedNow().inWholeMilliseconds.toFloat() / effectiveDurationMs)
                                .coerceIn(0f, 1f)

                        val fadeAngle = (progress * PI / 2).toFloat()

                        val fadeOutVolume = targetVolume * cos(fadeAngle)
                        currentPlayer?.volume = fadeOutVolume

                        val fadeInVolume = targetVolume * sin(fadeAngle)
                        nextPlayer.volume = fadeInVolume

                        if (useDjFilter) {
                            val filterProgress = sigmoid(progress)

                            currentPlayerFilter?.cutoffFrequencyHz =
                                exponentialInterpolate(LPF_START_HZ, LPF_END_HZ, filterProgress)

                            secondaryPlayerFilter?.cutoffFrequencyHz =
                                exponentialInterpolate(HPF_START_HZ, HPF_END_HZ, filterProgress)
                        }

                        if (useAutoMixRamp) {
                            val linearRamp =
                                if (bpmRampPortion <= 0f) {
                                    1f
                                } else {
                                    (progress / bpmRampPortion).coerceAtMost(1f)
                                }
                            val rampProgress = linearRamp * linearRamp * (3f - 2f * linearRamp)
                            val rawOutSpeed = lerp(1.0f, targetSpeedRatio, rampProgress)
                            val rawOutPitch = lerp(1.0f, targetPitchRatio, rampProgress)
                            val qOutSpeed = quantize(rawOutSpeed * internalPlaybackSpeed)
                            val qOutPitch = quantize(rawOutPitch * internalPlaybackPitch)

                            if (qOutSpeed != lastOutgoingSpeed || qOutPitch != lastOutgoingPitch) {
                                currentPlayer?.playbackParameters = PlaybackParameters(qOutSpeed, qOutPitch)
                                lastOutgoingSpeed = qOutSpeed
                                lastOutgoingPitch = qOutPitch
                            }
                        }
                    }

                    finalizeCrossfade(nextIndex, nextPlayer)
                } catch (e: CancellationException) {
                    Logger.d(TAG, "Crossfade cancelled")
                    currentPlayerFilter?.enabled = false
                    secondaryPlayerFilter?.enabled = false
                    currentPlayer?.playbackParameters =
                        PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
                    // A pause/seek may have committed this player while cancelling the fade.
                    if (nextPlayer !== currentPlayer) nextPlayer.release()
                    secondaryPlayer = null
                    secondaryPlayerFilter = null
                    setCrossfading(false)
                }
            }
    }


    data class SongAudioMeta(
        val bpm: Int?,
        val key: String?,
        val keyScale: String?,
    )

    fun updateSongAudioMeta(
        videoId: String,
        bpm: Int?,
        key: String?,
        keyScale: String?,
    ) {
        if (bpm != null || key != null) {
            audioMetaCache[videoId] = SongAudioMeta(bpm, key, keyScale)
            Logger.d(TAG, "AutoMix meta updated: videoId=$videoId, bpm=$bpm, key=$key $keyScale")
        }
    }


    private suspend fun loadAudioMetaIfNeeded(videoId: String) {
        if (videoId.isBlank() || audioMetaCache.containsKey(videoId)) return
        try {
            val format = streamRepository.getNewFormat(videoId).firstOrNull()
            if (format == null) {
                Logger.d(TAG, "AutoMix meta: no NewFormatEntity found for videoId=$videoId")
                return
            }
            if (format.bpm != null || format.musicKey != null) {
                audioMetaCache[videoId] = SongAudioMeta(format.bpm, format.musicKey, format.keyScale)
                Logger.d(TAG, "AutoMix meta loaded: videoId=$videoId, bpm=${format.bpm}, key=${format.musicKey} ${format.keyScale}")
            } else {
                Logger.d(TAG, "AutoMix meta: format exists but no bpm/key data for videoId=$videoId")
            }
        } catch (e: Exception) {
            Logger.w(TAG, "Failed to load AutoMix meta for $videoId: ${e::class.simpleName}")
        }
    }

    private fun lerp(
        start: Float,
        end: Float,
        t: Float,
    ): Float = start + (end - start) * t

    private fun quantize(value: Float): Float = (Math.round(value / SPEED_PITCH_STEP) * SPEED_PITCH_STEP)

    private fun getAutoTargetDurationMs(bpm: Int): Double {
        val clampedBpm = bpm.coerceIn(70, 170)
        return 30000.0 - (clampedBpm - 70) * 230.0
    }

    private fun resolveAutoCrossfadeDurationMs(
        currentVideoId: String,
        nextVideoId: String,
    ): Int {
        val currentBpm = audioMetaCache[currentVideoId]?.bpm
        val nextBpm = audioMetaCache[nextVideoId]?.bpm
        if (currentBpm == null || nextBpm == null) return AUTO_FALLBACK_DURATION_MS
        if (currentBpm <= 0 || nextBpm <= 0) return AUTO_FALLBACK_DURATION_MS

        val beatMs = 60_000.0 / currentBpm
        val baseTargetMs = getAutoTargetDurationMs(currentBpm)

        val bpmGapFactor = calculateBpmGapDurationFactor(currentBpm, nextBpm)
        val keyGapFactor = calculateKeyGapDurationFactor(currentVideoId, nextVideoId)
        val adjustedTargetMs = baseTargetMs * bpmGapFactor * keyGapFactor

        val bestBeatCount =
            BEAT_COUNT_OPTIONS.minByOrNull { abs(it * beatMs - adjustedTargetMs) }
                ?: DEFAULT_BEAT_COUNT
        val duration = (bestBeatCount * beatMs).toInt()

        Logger.d(
            TAG,
            "AutoMix duration: bpm=$currentBpm→$nextBpm, base=${baseTargetMs.toInt()}ms, " +
                "bpmGap=${"%.2f".format(bpmGapFactor)}, keyGap=${"%.2f".format(keyGapFactor)}, " +
                "adjusted=${adjustedTargetMs.toInt()}ms, beats=$bestBeatCount, final=${duration}ms",
        )

        return duration.coerceIn(AUTO_MIN_DURATION_MS, AUTO_MAX_DURATION_MS)
    }

    private fun calculateBpmGapDurationFactor(
        currentBpm: Int,
        nextBpm: Int,
    ): Double {
        if (currentBpm <= 0 || nextBpm <= 0) return 1.0
        var ratio = nextBpm.toDouble() / currentBpm.toDouble()
        while (ratio > 1.5) ratio /= 2.0
        while (ratio < 0.67) ratio *= 2.0
        val gapPercent = abs(1.0 - ratio)
        return 1.0 + gapPercent * BPM_GAP_DURATION_SCALE
    }

    private fun calculateKeyGapDurationFactor(
        currentVideoId: String,
        nextVideoId: String,
    ): Double {
        val currentMeta = audioMetaCache[currentVideoId]
        val nextMeta = audioMetaCache[nextVideoId]
        val currentKey = currentMeta?.key ?: return UNKNOWN_GAP_DEFAULT_FACTOR
        val nextKey = nextMeta?.key ?: return UNKNOWN_GAP_DEFAULT_FACTOR

        val currentCamelot = keyToCamelot(currentKey, currentMeta.keyScale) ?: return UNKNOWN_GAP_DEFAULT_FACTOR
        val nextCamelot = keyToCamelot(nextKey, nextMeta.keyScale) ?: return UNKNOWN_GAP_DEFAULT_FACTOR

        val dist = camelotDistance(currentCamelot, nextCamelot)
        return when {
            dist <= 1 -> 1.0
            dist == 2 -> 1.1
            dist <= 4 -> 1.25
            else -> 1.4
        }
    }

    private fun calculateBpmSpeedRatio(
        currentVideoId: String,
        nextVideoId: String,
    ): Float {
        val currentMeta = audioMetaCache[currentVideoId]
        val nextMeta = audioMetaCache[nextVideoId]
        val currentBpm = currentMeta?.bpm
        val nextBpm = nextMeta?.bpm

        if (currentBpm == null || nextBpm == null) {
            Logger.d(
                TAG,
                "AutoMix BPM: missing data - current=$currentBpm (cached=${currentMeta != null}), " +
                    "next=$nextBpm (cached=${nextMeta != null})",
            )
            return 1.0f
        }
        if (currentBpm <= 0 || nextBpm <= 0) return 1.0f

        var ratio = nextBpm.toFloat() / currentBpm.toFloat()

        while (ratio > 1.5f) ratio /= 2f
        while (ratio < 0.67f) ratio *= 2f

        Logger.d(TAG, "AutoMix BPM: current=$currentBpm, next=$nextBpm, ratio=${"%.4f".format(ratio)}")

        return if (ratio in BPM_RATIO_MIN..BPM_RATIO_MAX) {
            quantize(ratio)
        } else {
            Logger.d(TAG, "AutoMix BPM: ratio ${"%.4f".format(ratio)} outside safe range [$BPM_RATIO_MIN..$BPM_RATIO_MAX], skipping")
            1.0f
        }
    }


    private data class CamelotCode(
        val number: Int,
        val isMinor: Boolean,
    ) {
        override fun toString(): String = "$number${if (isMinor) "A" else "B"}"
    }

    private fun keyToCamelot(
        key: String,
        keyScale: String?,
    ): CamelotCode? {
        val semitone = keyToSemitone(key)
        if (semitone < 0) return null

        val isMinor = keyScale?.uppercase()?.contains("MIN") == true

        val minorCamelotByPitch = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
        val majorCamelotByPitch = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)

        val number = if (isMinor) minorCamelotByPitch[semitone] else majorCamelotByPitch[semitone]
        return CamelotCode(number, isMinor)
    }

    private fun camelotDistance(
        a: CamelotCode,
        b: CamelotCode,
    ): Int {
        val numberDiff = abs(a.number - b.number)
        val circularDist = minOf(numberDiff, 12 - numberDiff)
        val typeDiff = if (a.isMinor != b.isMinor) 1 else 0
        return circularDist + typeDiff
    }

    private fun calculateKeyPitchRatio(
        currentVideoId: String,
        nextVideoId: String,
    ): Float {
        val currentMeta = audioMetaCache[currentVideoId]
        val nextMeta = audioMetaCache[nextVideoId]
        val currentKey = currentMeta?.key
        val nextKey = nextMeta?.key

        if (currentKey == null || nextKey == null) {
            Logger.d(
                TAG,
                "AutoMix Key: missing data - currentKey=$currentKey (cached=${currentMeta != null}), " +
                    "nextKey=$nextKey (cached=${nextMeta != null})",
            )
            return 1.0f
        }

        val currentCamelot = keyToCamelot(currentKey, currentMeta.keyScale)
        val nextCamelot = keyToCamelot(nextKey, nextMeta.keyScale)

        if (currentCamelot == null || nextCamelot == null) {
            Logger.d(
                TAG,
                "AutoMix Key: unknown key format - currentKey='$currentKey' ${currentMeta.keyScale}, " +
                    "nextKey='$nextKey' ${nextMeta.keyScale}",
            )
            return 1.0f
        }

        val dist = camelotDistance(currentCamelot, nextCamelot)

        Logger.d(
            TAG,
            "AutoMix Key: current=$currentKey ${currentMeta.keyScale} ($currentCamelot), " +
                "next=$nextKey ${nextMeta.keyScale} ($nextCamelot), camelotDist=$dist",
        )

        if (dist <= 1) {
            Logger.d(TAG, "AutoMix Key: compatible (dist=$dist), no shift")
            return 1.0f
        }

        val currentSemitone = keyToSemitone(currentKey)
        if (currentSemitone < 0) return 1.0f

        val isMinor = currentCamelot.isMinor
        val minorCamelotByPitch = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)
        val majorCamelotByPitch = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)

        for (shift in intArrayOf(-1, 1, -2, 2)) {
            val shiftedSemitone = (currentSemitone + shift + 12) % 12
            val shiftedNumber =
                if (isMinor) minorCamelotByPitch[shiftedSemitone] else majorCamelotByPitch[shiftedSemitone]
            val shiftedCamelot = CamelotCode(shiftedNumber, isMinor)
            if (camelotDistance(shiftedCamelot, nextCamelot) <= 1) {
                val pitchRatio = exp(ln(2.0) * shift.toDouble() / 12.0).toFloat()
                Logger.d(
                    TAG,
                    "AutoMix Key: shift $shift semitones ($currentCamelot→$shiftedCamelot), " +
                        "ratio=${"%.4f".format(pitchRatio)}",
                )
                return pitchRatio
            }
        }

        Logger.d(TAG, "AutoMix Key: dist=$dist, no safe shift within ±2 semitones")
        return 1.0f
    }

    private fun keyToSemitone(key: String): Int {
        val normalized =
            key
                .trim()
                .replace("Sharp", "#", ignoreCase = true)
                .replace("Flat", "b", ignoreCase = true)
                .replaceFirstChar { it.uppercaseChar() }
        return when (normalized) {
            "C" -> 0
            "C#", "Db" -> 1
            "D" -> 2
            "D#", "Eb" -> 3
            "E" -> 4
            "F" -> 5
            "F#", "Gb" -> 6
            "G" -> 7
            "G#", "Ab" -> 8
            "A" -> 9
            "A#", "Bb" -> 10
            "B" -> 11
            else -> -1
        }
    }

    companion object {
        private const val FOCUS_RETRY_ATTEMPTS = 5
        private const val FOCUS_RETRY_DELAY_MS = 1_000L

        private const val DJ_FILTER_SIGMOID_K = 6f

        private const val MIN_CROSSFADE_TRACK_MS = 20_000L

        private const val LPF_START_HZ = 20000f
        private const val LPF_END_HZ = 200f
        private const val HPF_START_HZ = 2000f
        private const val HPF_END_HZ = 20f

        private const val AUTO_FALLBACK_DURATION_MS = 30000
        private const val AUTO_MIN_DURATION_MS = 20000
        private const val AUTO_MAX_DURATION_MS = 45000
        private val BEAT_COUNT_OPTIONS = intArrayOf(8, 16, 24, 32, 40, 48, 64, 80, 96)
        private const val DEFAULT_BEAT_COUNT = 32
        private const val BPM_RATIO_MIN = 0.75f
        private const val BPM_RATIO_MAX = 1.25f

        private const val BPM_GAP_DURATION_SCALE = 2.0

        private const val UNKNOWN_GAP_DEFAULT_FACTOR = 1.25

        private const val SPEED_PITCH_STEP = 0.02f

        private const val BPM_RAMP_PORTION = 0.6f
    }

    private fun finalizeCrossfade(
        nextIndex: Int,
        nextPlayer: ExoPlayer,
    ) {
        Logger.d(TAG, "Crossfade complete, swapping players")

        stopPositionUpdates()
        val outgoing = currentPlayer
        currentPlayer = nextPlayer
        internalPlayWhenReady = nextPlayer.playWhenReady
        outgoing?.let { oldPlayer ->
            try {
                oldPlayer.stop()
                oldPlayer.release()
            } catch (e: Exception) {
                Logger.w(TAG, "Error cleaning up old player: ${e::class.simpleName}")
            }
        }

        secondaryPlayerFilter?.let { filter ->
            filter.enabled = false
        }

        currentPlayerFilter = secondaryPlayerFilter
        secondaryPlayer = null
        secondaryPlayerFilter = null

        currentPlayer?.volume = internalVolume
        currentPlayer?.playbackParameters = PlaybackParameters(internalPlaybackSpeed, internalPlaybackPitch)
        currentPlayer?.skipSilenceEnabled = internalSkipSilence

        setCrossfading(false)
        crossfadeFromIndex = -1
        transitionToState(InternalState.PLAYING)

        forwardingPlayer.notifyMediaItemChanged()

        startPositionUpdates()

        triggerPrecachingInternal()
    }


    private fun startPositionUpdates() {
        stopPositionUpdates()

        positionUpdateJob =
            coroutineScope.launch {
                while (isActive && currentPlayer != null) {
                    try {
                        currentPlayer?.let { player ->
                            if (internalState == InternalState.PLAYING ||
                                internalState == InternalState.READY ||
                                internalState == InternalState.PAUSED
                            ) {
                                val timelinePlayer = if (isCrossfading) secondaryPlayer ?: player else player
                                val pos = timelinePlayer.currentPosition
                                val dur = timelinePlayer.duration
                                val buf = timelinePlayer.bufferedPosition

                                if (pos >= 0) cachedPosition = pos
                                if (dur > 0) cachedDuration = dur
                                if (buf >= 0) cachedBufferedPosition = buf

                                if (crossfadeEnabled &&
                                    !crossfadeSuppressed &&
                                    internalRepeatMode != PlayerConstants.REPEAT_MODE_ONE &&
                                    !isCrossfading &&
                                    player.isPlaying &&
                                    dur > 0 &&
                                    pos > 0 &&
                                    !isCurrentTrackVideo() &&
                                    !isNextTrackVideo() &&
                                    !isCurrentTrackLive() &&
                                    !isNextTrackLive() &&
                                    !isCurrentTrackTooShortForCrossfade() &&
                                    !isWithinAlbum()
                                ) {
                                    val speed = internalPlaybackSpeed.coerceAtLeast(0.1f)
                                    val timeRemaining = ((dur - pos) / speed).toLong()
                                    val nextVideoId = playlist.getOrNull(getNextMediaItemIndex())?.mediaId
                                    val isPrecached = nextVideoId != null && precachedPlayers.containsKey(nextVideoId)
                                    val preparationBufferMs = if (isPrecached) 0L else 3000L
                                    val resolvedDurationMs =
                                        if (crossfadeDurationMs == DataStoreManager.CROSSFADE_DURATION_AUTO) {
                                            val currentVideoId = playlist.getOrNull(localCurrentMediaItemIndex)?.mediaId ?: ""
                                            resolveAutoCrossfadeDurationMs(currentVideoId, nextVideoId ?: "")
                                        } else {
                                            crossfadeDurationMs
                                        }
                                    val triggerThreshold = resolvedDurationMs.toLong() + preparationBufferMs
                                    if (timeRemaining in 1..triggerThreshold) {
                                        if (hasNextMediaItem()) {
                                            val nextIndex = getNextMediaItemIndex()
                                            triggerCrossfadeTransition(nextIndex)
                                        }
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                    }

                    delay(200)
                }
            }
    }

    private fun stopPositionUpdates() {
        positionUpdateJob?.cancel()
        positionUpdateJob = null
    }


    private fun triggerPrecachingInternal() {
        if (!precacheEnabled || playlist.isEmpty()) return
        if (currentLoadJob?.isActive == true || currentPlayer?.playbackState != Player.STATE_READY) return

        cancelPrecaching()
        Logger.d(TAG, "Trigger precache")
        precacheJob =
            coroutineScope.launch {
                try {
                    val targets =
                        queueOrder
                            .upcomingIndices(maxPrecacheCount)
                            .mapNotNull { playlist.getOrNull(it) }

                    val targetIds = targets.mapTo(HashSet()) { it.mediaId }
                    val currentId = currentMediaItem?.mediaId
                    precachedPlayers.entries.removeIf { (id, cached) ->
                        val stale = id !in targetIds && id != currentId
                        if (stale) {
                            cached.retryListener?.let { cached.player.removeListener(it) }
                            cleanupPlayerInternal(cached.player)
                        }
                        stale
                    }

                    for (mediaItem in targets) {
                        if (!isActive) break
                        if (precachedPlayers.containsKey(mediaItem.mediaId) || LiveStreamRegistry.isLive(mediaItem.mediaId)) {
                            continue
                        }

                        try {
                            val pwf = createExoPlayerInstance(awaitPlaybackResources(), isPrecache = true)
                            pwf.player.setMediaItem(mediaItem.toMedia3MediaItem())
                            val retryListener = precacheRetryListener(mediaItem.mediaId, pwf.player)
                            pwf.player.addListener(retryListener)
                            pwf.player.prepare()
                            precachedPlayers[mediaItem.mediaId] = PrecachedPlayer(pwf.player, mediaItem, pwf.filter, retryListener)
                            Logger.d(TAG, "Precached player for ${mediaItem.mediaId}")
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Logger.e(TAG, "Precaching error for ${mediaItem.mediaId}: ${e.message}")
                        }

                        delay(100)
                    }
                } catch (e: Exception) {
                    if (e !is CancellationException) {
                        Logger.e(TAG, "Precaching error: ${e.message}")
                    }
                }
            }
    }

    private fun cancelPrecaching() {
        precacheJob?.cancel()
        precacheJob = null
    }

    private fun precacheRetryListener(
        videoId: String,
        player: ExoPlayer,
    ): Player.Listener =
        object : Player.Listener {
            private var attempts = 0

            override fun onPlayerError(error: PlaybackException) {
                if (!error.isRetryableSourceError() || attempts >= maxRetryCount) return
                if (precachedPlayers[videoId]?.player !== player) return
                attempts++
                Logger.w(TAG, "Precache source error (attempt $attempts/$maxRetryCount) for $videoId: ${error.errorCodeName}")
                coroutineScope.launch {
                    try {
                        streamRepository.invalidateFormat(videoId)
                        streamRepository.invalidateFormat("${com.sonique.common.MERGING_DATA_TYPE.VIDEO}$videoId")
                        if (precachedPlayers[videoId]?.player === player) {
                            player.prepare()
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Logger.e(TAG, "Precache retry failed for $videoId: ${e::class.simpleName}")
                    }
                }
            }
        }

    private fun PlaybackException.isRetryableSourceError(): Boolean =
        errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND

    private fun clearPrecacheExceptCurrentInternal() {
        Logger.d(TAG, "Clearing precache")
        precachedPlayers.entries.removeIf { (videoId, cached) ->
            if (videoId != currentMediaItem?.mediaId) {
                cached.retryListener?.let { cached.player.removeListener(it) }
                cleanupPlayerInternal(cached.player)
                true
            } else {
                false
            }
        }
    }

    private fun clearAllPrecacheInternal() {
        Logger.d(TAG, "Clearing all precache")
        precachedPlayers.values.forEach { cached ->
            cached.retryListener?.let { cached.player.removeListener(it) }
            cleanupPlayerInternal(cached.player)
        }
        precachedPlayers.clear()
    }


    private fun notifyEqualizerIntent(shouldOpen: Boolean) {
        listeners.forEach { it.shouldOpenOrCloseEqualizerIntent(shouldOpen) }
    }


    private fun getShuffledMediaItemList(): List<GenericMediaItem> = queueOrder.timeline()

    private fun notifyTimelineChanged(reason: String) {
        val list = getShuffledMediaItemList()
        listeners.forEach { it.onTimelineChanged(list, reason) }
    }
}
