package com.sonique.media3.datasource

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.net.URI
import kotlin.math.min

internal const val DEFAULT_GOOGLE_VIDEO_CHUNK_BYTES: Long = 4L * 1024L * 1024L

private val CONTENT_RANGE_REGEX = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

internal fun isGoogleVideoProgressiveUrl(url: String, length: Long): Boolean {
    if (length != C.LENGTH_UNSET.toLong()) return false
    val host = runCatching { URI(url).host }.getOrNull() ?: return false
    if (!host.equals("googlevideo.com", ignoreCase = true) && !host.endsWith(".googlevideo.com", ignoreCase = true)) {
        return false
    }
    return !url.contains("/manifest/") && !url.contains(".m3u8") && !url.contains(".mpd")
}

internal fun isGoogleVideoProgressiveSpec(dataSpec: DataSpec): Boolean =
    isGoogleVideoProgressiveUrl(dataSpec.uri.toString(), dataSpec.length)

internal fun parseContentRangeTotal(header: String?): Long? {
    val match = CONTENT_RANGE_REGEX.find(header ?: return null) ?: return null
    val totalStr = match.groupValues[3]
    if (totalStr == "*") return null
    return totalStr.toLongOrNull()?.takeIf { it > 0L }
}

/**
 * Fetches unbounded progressive `googlevideo.com` requests in fixed HTTP `Range` slices so
 * YouTube CDN does not apply multi-megabyte initial stream throttling while preserving full
 * resource length and transparent continuation across slice boundaries.
 */
@UnstableApi
internal class GoogleVideoChunkedDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val chunkBytes: Long = DEFAULT_GOOGLE_VIDEO_CHUNK_BYTES,
    private val shouldChunk: (DataSpec) -> Boolean = ::isGoogleVideoProgressiveSpec,
) : DataSource {
    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val chunkBytes: Long = DEFAULT_GOOGLE_VIDEO_CHUNK_BYTES,
        private val shouldChunk: (DataSpec) -> Boolean = ::isGoogleVideoProgressiveSpec,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            GoogleVideoChunkedDataSource(upstreamFactory, chunkBytes, shouldChunk)
    }

    private val listeners = mutableListOf<TransferListener>()
    private var baseSpec: DataSpec? = null
    private var activeSlice: DataSource? = null
    private var chunkingActive = false
    private var currentOffset = 0L
    private var knownTotalLength: Long? = null
    private var lastUri: Uri? = null
    private var lastResponseHeaders: Map<String, List<String>> = emptyMap()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        activeSlice?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        closeActiveSlice()
        baseSpec = dataSpec
        currentOffset = dataSpec.position
        knownTotalLength = null

        if (!shouldChunk(dataSpec)) {
            chunkingActive = false
            val direct = createUpstreamSlice()
            return try {
                val opened = direct.open(dataSpec)
                activeSlice = direct
                lastUri = direct.uri ?: dataSpec.uri
                lastResponseHeaders = direct.responseHeaders
                opened
            } catch (e: Throwable) {
                runCatching { direct.close() }
                throw e
            }
        }

        chunkingActive = true
        val initialOpened = openNextSlice()
        val total = knownTotalLength
        return if (chunkingActive && total != null) {
            maxOf(0L, total - dataSpec.position)
        } else {
            initialOpened
        }
    }

    private fun openNextSlice(): Long {
        val spec = baseSpec ?: throw IOException("DataSource not opened")
        val remaining = knownTotalLength?.let { it - currentOffset }
        if (remaining != null && remaining <= 0L) {
            return C.RESULT_END_OF_INPUT.toLong()
        }

        val sliceLength = remaining?.let { min(chunkBytes, it) } ?: chunkBytes
        val sliceSpec =
            spec
                .buildUpon()
                .setPosition(currentOffset)
                .setLength(sliceLength)
                .build()
        val slice = createUpstreamSlice()
        return try {
            val opened = slice.open(sliceSpec)
            activeSlice = slice
            lastUri = slice.uri ?: sliceSpec.uri
            lastResponseHeaders = slice.responseHeaders

            val contentRangeHeader =
                lastResponseHeaders.entries
                    .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
                    ?.value
                    ?.firstOrNull()
            val total = parseContentRangeTotal(contentRangeHeader)
            if (total != null) {
                if (knownTotalLength == null) {
                    knownTotalLength = total
                }
            } else {
                // Origin ignored Range (200 OK full response); read to EOF without opening further slices.
                chunkingActive = false
            }
            opened
        } catch (e: Throwable) {
            runCatching { slice.close() }
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        while (true) {
            val slice = activeSlice ?: return C.RESULT_END_OF_INPUT
            val read = slice.read(buffer, offset, length)
            if (read > 0) {
                currentOffset += read
                return read
            }
            if (read == 0) return 0

            closeActiveSlice()
            if (!chunkingActive) return C.RESULT_END_OF_INPUT
            val total = knownTotalLength ?: return C.RESULT_END_OF_INPUT
            if (currentOffset >= total) return C.RESULT_END_OF_INPUT

            val nextOpened = openNextSlice()
            if (nextOpened == C.RESULT_END_OF_INPUT.toLong() || nextOpened == 0L) {
                closeActiveSlice()
                return C.RESULT_END_OF_INPUT
            }
        }
    }

    override fun getUri(): Uri? = activeSlice?.uri ?: lastUri

    override fun getResponseHeaders(): Map<String, List<String>> =
        activeSlice?.responseHeaders ?: lastResponseHeaders

    override fun close() {
        baseSpec = null
        chunkingActive = false
        knownTotalLength = null
        closeActiveSlice()
    }

    private fun createUpstreamSlice(): DataSource =
        upstreamFactory.createDataSource().also { slice ->
            listeners.forEach(slice::addTransferListener)
        }

    private fun closeActiveSlice() {
        val slice = activeSlice ?: return
        activeSlice = null
        lastUri = slice.uri ?: lastUri
        lastResponseHeaders = slice.responseHeaders.ifEmpty { lastResponseHeaders }
        runCatching { slice.close() }
    }
}
