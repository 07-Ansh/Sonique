package com.sonique.kotlinytmusicscraper.extractor

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import com.sonique.kotlinytmusicscraper.models.SongItem
import com.sonique.kotlinytmusicscraper.models.response.DownloadProgress
import com.sonique.logger.Logger
import dev.maxrave.pipepipe.extractor.NewPipe
import dev.maxrave.pipepipe.extractor.ServiceList
import dev.maxrave.pipepipe.extractor.services.youtube.YoutubeApiDecoder
import okio.FileSystem
import okio.IOException
import okio.Path.Companion.toPath
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import org.schabi.newpipe.extractor.NewPipe as BraveNewPipe
import org.schabi.newpipe.extractor.ServiceList as BraveServiceList

private const val TAG = "Extractor"
private const val LOCAL_TIER = "local"
private const val ACCOUNT_LOCAL_TIER = "local-account"
private const val REMOTE_TIER = "pipepipe.dev"
private const val PIPEPIPE_LOADING_TIMEOUT_SECONDS = 15

actual class Extractor {
    private var newPipeDownloader = NewPipeDownloaderImpl(proxy = null)
    private var braveNewPipeDownloader = BraveNewPipeDownloaderImpl(proxy = null)
    private val faradayDecoder = FaradayJsDecoder()
    private val decoderLock = ReentrantReadWriteLock()
    private val inFlightExtractions = ConcurrentHashMap<String, CompletableFuture<List<Pair<Int, String>>>>()
    private val inFlightLiveExtractions = ConcurrentHashMap<String, CompletableFuture<String?>>()

    @Volatile
    private var configuredCookie: String = ""

    private fun ensurePipePipeLoadingTimeout() {
        if (ServiceList.YouTube.loadingTimeout < PIPEPIPE_LOADING_TIMEOUT_SECONDS) {
            ServiceList.YouTube.loadingTimeout = PIPEPIPE_LOADING_TIMEOUT_SECONDS
        }
    }

    actual fun init() {
        NewPipe.init(newPipeDownloader)
        BraveNewPipe.init(braveNewPipeDownloader)
        ServiceList.YouTube.loadingTimeout = PIPEPIPE_LOADING_TIMEOUT_SECONDS
        ServiceList.YouTube.tokens = ""
        YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
    }

    actual fun logIn(cookie: String?) {
        decoderLock.write {
            configuredCookie = cookie ?: ""
            // Keep global PipePipe tokens empty on the fast path so WEB_REMIX doesn't override
            // fast anonymous visionos streams with PoToken-less 403 URLs and 20s+ JS solves.
            ServiceList.YouTube.tokens = ""
        }
    }

    actual fun newPipePlayer(videoId: String): List<Pair<Int, String>> {
        ensurePipePipeLoadingTimeout()
        return coalesceInFlight(inFlightExtractions, videoId) {
            extractStreamsWithFallback(videoId)
        }
    }

    private fun extractStreamsWithFallback(videoId: String): List<Pair<Int, String>> {
        // Tier 1: anonymous fast-path (visionos + android_reel, zero WEB_REMIX JS overhead).
        decoderLock.read {
            YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            pipePipeStreams(videoId, LOCAL_TIER, invalidateOnInvalid = true)?.let { return it }
        }

        // Tier 1b: if anonymous extraction failed (e.g. age-restricted/login-required) and an
        // account cookie is available, retry with account session tokens enabled.
        val activeCookie = configuredCookie
        if (activeCookie.isNotBlank()) {
            decoderLock.write {
                ServiceList.YouTube.tokens = activeCookie
                YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
                try {
                    pipePipeStreams(videoId, ACCOUNT_LOCAL_TIER, invalidateOnInvalid = false)?.let {
                        return it
                    }
                } finally {
                    ServiceList.YouTube.tokens = ""
                }
            }
        }

        // Tier 2: remote cipher decoding (api.pipepipe.dev).
        decoderLock.write {
            YoutubeApiDecoder.setLocalDecoder(null)
            try {
                pipePipeStreams(videoId, REMOTE_TIER, invalidateOnInvalid = false)?.let { return it }
            } finally {
                YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            }
        }

        // Tier 3: BravePipe extractor fallback.
        return braveStreams(videoId)
    }

    actual fun liveHlsUrl(videoId: String): String? {
        ensurePipePipeLoadingTimeout()
        return coalesceInFlight(inFlightLiveExtractions, videoId) {
            extractLiveHlsWithFallback(videoId)
        }
    }

    private fun extractLiveHlsWithFallback(videoId: String): String? {
        decoderLock.read {
            YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            pipePipeLiveHlsUrl(videoId, LOCAL_TIER)?.let { return it }
        }
        val activeCookie = configuredCookie
        if (activeCookie.isNotBlank()) {
            decoderLock.write {
                ServiceList.YouTube.tokens = activeCookie
                YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
                try {
                    pipePipeLiveHlsUrl(videoId, ACCOUNT_LOCAL_TIER)?.let { return it }
                } finally {
                    ServiceList.YouTube.tokens = ""
                }
            }
        }
        decoderLock.write {
            YoutubeApiDecoder.setLocalDecoder(null)
            try {
                pipePipeLiveHlsUrl(videoId, REMOTE_TIER)?.let { return it }
            } finally {
                YoutubeApiDecoder.setLocalDecoder(faradayDecoder)
            }
        }
        return braveLiveHlsUrl(videoId)
    }

    private inline fun <T> coalesceInFlight(
        inFlight: ConcurrentHashMap<String, CompletableFuture<T>>,
        key: String,
        block: () -> T,
    ): T {
        val created = CompletableFuture<T>()
        val existing = inFlight.putIfAbsent(key, created)
        if (existing != null) {
            return try {
                existing.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        }
        return try {
            val resolved = block()
            created.complete(resolved)
            resolved
        } catch (t: Throwable) {
            created.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, created)
        }
    }

    private fun pipePipeLiveHlsUrl(
        videoId: String,
        tier: String,
    ): String? =
        runCatching {
            val extractor = ServiceList.YouTube.getStreamExtractor("https://music.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            extractor.hlsUrl
        }.onFailure {
            Logger.w(TAG, "PipePipe[$tier] live extraction failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                ExtractSource.record(videoId, "PipePipe · $tier · live")
                Logger.d(TAG, "live HLS from PipePipe[$tier] for $videoId")
            }

    private fun braveLiveHlsUrl(videoId: String): String? =
        runCatching {
            val extractor = BraveServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            extractor.hlsUrl
        }.onFailure {
            Logger.w(TAG, "BravePipe live extraction failed for $videoId: ${it.message}")
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.also {
                ExtractSource.record(videoId, "BravePipe · live")
                Logger.d(TAG, "live HLS from BravePipe for $videoId")
            }

    private fun pipePipeStreams(
        videoId: String,
        tier: String,
        invalidateOnInvalid: Boolean,
    ): List<Pair<Int, String>>? {
        try {
            // Use the StreamExtractor directly instead of StreamInfo.getInfo so we skip unused
            // extractOptionalData() calls (related videos/comments/SponsorBlock) that add 20-30s.
            val extractor = ServiceList.YouTube.getStreamExtractor("https://music.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            val audioStreams = extractor.audioStreams.orEmpty()
            val videoStreams = runCatching { extractor.videoStreams }.getOrElse { emptyList() }
            val videoOnlyStreams = runCatching { extractor.videoOnlyStreams }.getOrElse { emptyList() }
            val streamsList = audioStreams + videoStreams + videoOnlyStreams
            val pipeResult =
                streamsList.mapNotNull {
                    (it.itagItem?.id ?: return@mapNotNull null) to it.content
                }
            if (!pipeResult.hasRequiredItags()) {
                Logger.d(TAG, "PipePipe[$tier] missing required itags for $videoId (got=${pipeResult.map { it.first }})")
                return null
            }
            when (pipeResult.probeRandomStreamHealth()) {
                StreamHealthCheckStatus.HEALTHY -> Unit
                StreamHealthCheckStatus.INVALID -> {
                    Logger.d(TAG, "PipePipe[$tier] stream URL probe returned invalid status for $videoId")
                    if (invalidateOnInvalid && tier == LOCAL_TIER) {
                        faradayDecoder.invalidate()
                    }
                    return null
                }
                StreamHealthCheckStatus.TRANSIENT_ERROR -> {
                    Logger.w(TAG, "PipePipe[$tier] stream URL probe transient failure for $videoId; using extracted streams")
                }
            }
            val label =
                when (tier) {
                    LOCAL_TIER, ACCOUNT_LOCAL_TIER -> faradayDecoder.lastOutcomeLabel
                    else -> REMOTE_TIER
                }
            ExtractSource.record(videoId, "PipePipe · $label")
            Logger.d(TAG, "extract source=PipePipe[$tier] itags=${pipeResult.map { it.first }} for $videoId")
            return pipeResult
        } catch (e: Throwable) {
            Logger.w(TAG, "PipePipe[$tier] extractor failed for $videoId: ${e.message}")
            return null
        }
    }

    private fun braveStreams(videoId: String): List<Pair<Int, String>> =
        runCatching {
            val extractor = BraveServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$videoId")
            extractor.fetchPage()
            val audioStreams = runCatching { extractor.audioStreams }.getOrElse { emptyList() }
            val videoStreams = runCatching { extractor.videoStreams }.getOrElse { emptyList() }
            val videoOnlyStreams = runCatching { extractor.videoOnlyStreams }.getOrElse { emptyList() }
            val streamsList = audioStreams + videoStreams + videoOnlyStreams
            streamsList
                .mapNotNull {
                    (it.itagItem?.id ?: return@mapNotNull null) to it.content
                }.also {
                    ExtractSource.record(videoId, "BravePipe")
                    Logger.d(TAG, "extract source=BravePipe itags=${it.map { pair -> pair.first }} for $videoId")
                }
        }.onFailure {
            Logger.w(TAG, "BravePipe extractor failed for $videoId: ${it.message}")
        }.getOrElse { emptyList() }

    actual fun mergeAudioVideoDownload(filePath: String): DownloadProgress {
        val command =
            listOf(
                "-i",
                ("$filePath.mp4"),
                "-i",
                ("$filePath.webm"),
                "-c:v",
                "copy",
                "-c:a",
                "aac",
                "-map",
                "0:v:0",
                "-map",
                "1:a:0",
                "-shortest",
                "$filePath-Sonique.mp4",
            ).joinToString(" ")

        if (FileSystem.SYSTEM.exists("$filePath-Sonique.mp4".toPath())) {
            FileSystem.SYSTEM.delete("$filePath-Sonique.mp4".toPath())
        }

        val session =
            FFmpegKit.execute(
                command,
            )
        if (ReturnCode.isSuccess(session.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.VIDEO_DONE)
        } else if (ReturnCode.isCancel(session.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.failed(session.failStackTrace ?: "Command cancelled"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${session.state}, ${session.returnCode}, ${session.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath.mp4".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.failed(session.failStackTrace ?: "FFmpeg command failed"))
        }
    }

    actual fun saveAudioWithThumbnail(
        filePath: String,
        track: SongItem,
    ): DownloadProgress {
        val command =
            listOf(
                "-i",
                ("$filePath.webm"),
                "-q:a 0",
                "$filePath.mp3",
            ).joinToString(" ")

        try {
            if (FileSystem.SYSTEM.exists("$filePath.mp3".toPath())) {
                FileSystem.SYSTEM.delete("$filePath.mp3".toPath())
            }
            if (FileSystem.SYSTEM.exists("$filePath-sonique.mp3".toPath())) {
                FileSystem.SYSTEM.delete("$filePath-sonique.mp3".toPath())
            }
        } catch (e: IOException) {
            com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
        }

        val session =
            FFmpegKit.execute(
                command,
            )
        if (ReturnCode.isSuccess(session.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
        } else if (ReturnCode.isCancel(session.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${session.state}, ${session.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.failed("Error"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${session.state}, ${session.returnCode}, ${session.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.failed("Error"))
        }

        val commandInject =
            listOf(
                "-i",
                "$filePath.mp3",
                "-i $filePath.jpg",
                "-map 0:a",
                "-map 1:v",
                "-c copy",
                "-id3v2_version 3",
                "-metadata",
                "title=\"${track.title}\"",
                "-metadata",
                "artist=\"${track.artists.joinToString(", ") { it.name }}\"",
                "-metadata",
                "album=\"${track.album?.name ?: track.title}\"",
                "-disposition:v:0 attached_pic",
                "$filePath-sonique.mp3",
            ).joinToString(" ")
        val sessionInject =
            FFmpegKit.execute(
                commandInject,
            )
        if (ReturnCode.isSuccess(sessionInject.returnCode)) {
            // SUCCESS
            Logger.d(TAG, "Command succeeded ${sessionInject.state}, ${sessionInject.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.mp3".toPath())
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.AUDIO_DONE)
        } else if (ReturnCode.isCancel(sessionInject.returnCode)) {
            // CANCEL
            Logger.d(TAG, "Command cancelled ${sessionInject.state}, ${sessionInject.returnCode}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath-sonique.mp3".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.failed("Error"))
        } else {
            // FAILURE
            Logger.d(TAG, "Command failed ${sessionInject.state}, ${sessionInject.returnCode}, ${sessionInject.failStackTrace}")
            try {
                FileSystem.SYSTEM.delete("$filePath.jpg".toPath())
                FileSystem.SYSTEM.delete("$filePath.webm".toPath())
                FileSystem.SYSTEM.delete("$filePath-sonique.mp3".toPath())
            } catch (e: IOException) {
                com.sonique.logger.Logger.e("Extractor.android", "Operation failed", e)
            }
            return (DownloadProgress.failed("Error"))
        }
    }
}
