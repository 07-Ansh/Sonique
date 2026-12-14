package com.sonique.kotlinytmusicscraper.extractor

import com.sonique.common.ITAG
import com.sonique.kotlinytmusicscraper.models.YouTubeClient
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal enum class StreamHealthCheckStatus {
    HEALTHY,
    INVALID,
    TRANSIENT_ERROR,
}

internal fun List<Pair<Int, String>>.hasRequiredItags(): Boolean {
    val itags = this.mapTo(HashSet()) { it.first }
    return ITAG.AUDIO.any { it in itags }
}

private val streamHealthCheckClient: OkHttpClient by lazy {
    OkHttpClient
        .Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
}

/**
 * Probes the preferred audio URL (or video URL if audio is absent) with a bounded HEAD request
 * (falling back to a 1-byte range GET when an edge node rejects HEAD with 405).
 * Only explicit client rejections (401/403/404/410) are treated as invalid cipher/URL results;
 * transient timeouts or network errors preserve the extracted streams so playback can still try
 * them with full Media3 buffering timeouts.
 */
internal fun List<Pair<Int, String>>.probeRandomStreamHealth(
    client: OkHttpClient = streamHealthCheckClient,
): StreamHealthCheckStatus {
    val candidate =
        this.firstOrNull { it.first == ITAG.AUDIO_OPUS_MEDIUM || it.first == 140 }
            ?: this.firstOrNull { it.first in ITAG.AUDIO }
            ?: this.firstOrNull { it.first in ITAG.VIDEO }
            ?: return StreamHealthCheckStatus.INVALID
    return probeStreamUrlHealth(candidate.second, client)
}

internal fun probeStreamUrlHealth(
    url: String,
    client: OkHttpClient = streamHealthCheckClient,
): StreamHealthCheckStatus =
    runCatching {
        val headRequest =
            okhttp3.Request
                .Builder()
                .head()
                .header("User-Agent", YouTubeClient.USER_AGENT_WEB)
                .url(url)
                .build()
        val headCode = client.newCall(headRequest).execute().use { it.code }
        val finalCode =
            if (headCode == 405) {
                val rangeRequest =
                    okhttp3.Request
                        .Builder()
                        .get()
                        .header("User-Agent", YouTubeClient.USER_AGENT_WEB)
                        .header("Range", "bytes=0-0")
                        .url(url)
                        .build()
                client.newCall(rangeRequest).execute().use { it.code }
            } else {
                headCode
            }
        when (finalCode) {
            in 200..399 -> StreamHealthCheckStatus.HEALTHY
            401, 403, 404, 410 -> StreamHealthCheckStatus.INVALID
            else -> StreamHealthCheckStatus.TRANSIENT_ERROR
        }
    }.getOrDefault(StreamHealthCheckStatus.TRANSIENT_ERROR)

internal fun List<Pair<Int, String>>.headCheckRandomStream(): Boolean =
    probeRandomStreamHealth() != StreamHealthCheckStatus.INVALID

class BraveNewPipeDownloaderImpl(
    proxy: Proxy?,
) : Downloader() {
    private val client =
        OkHttpClient
            .Builder()
            .proxy(proxy)
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 20
                },
            ).connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

    @Throws(IOException::class, ReCaptchaException::class)
    override fun execute(request: Request): Response {
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val requestBuilder =
            okhttp3.Request
                .Builder()
                .method(httpMethod, dataToSend?.toRequestBody())
                .url(url)
                .addHeader("User-Agent", YouTubeClient.USER_AGENT_WEB)

        headers.forEach { (headerName, headerValueList) ->
            if (headerValueList.size > 1) {
                requestBuilder.removeHeader(headerName)
                headerValueList.forEach { headerValue ->
                    requestBuilder.addHeader(headerName, headerValue)
                }
            } else if (headerValueList.size == 1) {
                requestBuilder.header(headerName, headerValueList[0])
            }
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 429) {
                throw ReCaptchaException("reCaptcha Challenge requested", url)
            }

            val responseBodyToReturn = response.body?.string()

            val latestUrl = response.request.url.toString()
            return Response(response.code, response.message, response.headers.toMultimap(), responseBodyToReturn, latestUrl)
        }
    }
}
