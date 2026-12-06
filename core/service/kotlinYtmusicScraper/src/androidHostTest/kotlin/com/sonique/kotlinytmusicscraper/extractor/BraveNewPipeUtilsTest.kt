package com.sonique.kotlinytmusicscraper.extractor

import com.sonique.common.ITAG
import okhttp3.OkHttpClient
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BraveNewPipeUtilsTest {
    @Test
    fun hasRequiredItagsAcceptsAudioOnlyStreamsWithoutVideo() {
        val audioOnly = listOf(ITAG.AUDIO_OPUS_MEDIUM to "https://example.com/251")
        assertTrue(audioOnly.hasRequiredItags())

        val lowAudioOnly = listOf(ITAG.AUDIO_OPUS_LOW to "https://example.com/250")
        assertTrue(lowAudioOnly.hasRequiredItags())
    }

    @Test
    fun hasRequiredItagsRejectsVideoOnlyOrEmptyStreams() {
        val videoOnly = listOf(ITAG.VIDEO_720P to "https://example.com/136")
        assertFalse(videoOnly.hasRequiredItags())
        assertFalse(emptyList<Pair<Int, String>>().hasRequiredItags())
    }

    @Test
    fun probeRandomStreamHealthDistinguishesHealthy403MethodFallbackAndTimeout() {
        val shortTimeoutClient =
            OkHttpClient
                .Builder()
                .connectTimeout(250, TimeUnit.MILLISECONDS)
                .readTimeout(250, TimeUnit.MILLISECONDS)
                .callTimeout(350, TimeUnit.MILLISECONDS)
                .build()

        // 1. 200 OK -> HEALTHY
        withLoopbackResponses("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n") { url ->
            val result = listOf(ITAG.AUDIO_OPUS_MEDIUM to url).probeRandomStreamHealth(shortTimeoutClient)
            assertEquals(StreamHealthCheckStatus.HEALTHY, result)
        }

        // 2. 403 Forbidden -> INVALID
        withLoopbackResponses("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n") { url ->
            val result = listOf(ITAG.AUDIO_OPUS_MEDIUM to url).probeRandomStreamHealth(shortTimeoutClient)
            assertEquals(StreamHealthCheckStatus.INVALID, result)
        }

        // 3. 405 Method Not Allowed on HEAD, 206 on Range GET fallback -> HEALTHY
        withLoopbackResponses(
            "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n",
            "HTTP/1.1 206 Partial Content\r\nContent-Length: 1\r\n\r\nx",
        ) { url ->
            val result = listOf(ITAG.AUDIO_OPUS_MEDIUM to url).probeRandomStreamHealth(shortTimeoutClient)
            assertEquals(StreamHealthCheckStatus.HEALTHY, result)
        }

        // 4. Slow/hung server timeout -> TRANSIENT_ERROR (not INVALID)
        ServerSocket(0).use { server ->
            val worker =
                thread {
                    runCatching {
                        server.accept().use { socket ->
                            Thread.sleep(600)
                            socket.getOutputStream()
                        }
                    }
                }
            val url = "http://127.0.0.1:${server.localPort}/slow"
            val result = listOf(ITAG.AUDIO_OPUS_MEDIUM to url).probeRandomStreamHealth(shortTimeoutClient)
            assertEquals(StreamHealthCheckStatus.TRANSIENT_ERROR, result)
            worker.join(1000)
        }
    }

    private fun withLoopbackResponses(
        vararg responses: String,
        block: (String) -> Unit,
    ) {
        ServerSocket(0).use { server ->
            val worker =
                thread {
                    for (rawResponse in responses) {
                        runCatching {
                            server.accept().use { socket ->
                                socket.soTimeout = 1_000
                                val reader = socket.getInputStream().bufferedReader()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                socket.getOutputStream().apply {
                                    write(rawResponse.toByteArray())
                                    flush()
                                }
                            }
                        }
                    }
                }
            block("http://127.0.0.1:${server.localPort}/stream")
            worker.join(1_500)
        }
    }
}
