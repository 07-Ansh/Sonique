package com.sonique.media3

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sonique.media3.di.provideCacheDataSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class StreamingHttpDeviceTest {
    /** Each chunk arrives promptly, while the complete response spans seventeen seconds. */
    private class ContinuousOrigin : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        private val closed = AtomicBoolean()
        private val peer = AtomicReference<Socket?>()
        val error = AtomicReference<Throwable?>()
        val bytes = ByteArray(69 * 1024) { (it % 251).toByte() }
        val url: Uri get() = Uri.parse("http://127.0.0.1:${server.localPort}/continuous-stream")
        private val task = executor.submit {
            try {
                server.accept().use { socket ->
                    peer.set(socket)
                    socket.soTimeout = 5_000
                    val reader = socket.getInputStream().bufferedReader()
                    check(reader.readLine().startsWith("GET /continuous-stream "))
                    while (reader.readLine()?.isNotEmpty() == true) { }
                    val output = socket.getOutputStream()
                    output.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(),
                    )
                    output.flush()
                    repeat(69) { chunk ->
                        if (chunk > 0) Thread.sleep(250)
                        output.write(bytes, chunk * 1024, 1024)
                        output.flush()
                    }
                }
            } catch (failure: Throwable) {
                if (!closed.get()) error.set(failure)
            } finally {
                peer.set(null)
            }
        }

        override fun close() {
            closed.set(true)
            server.close()
            peer.getAndSet(null)?.close()
            task.cancel(true)
            executor.shutdownNow()
            check(executor.awaitTermination(5, TimeUnit.SECONDS)) { "Continuous origin failed to stop" }
        }
    }

    @Test(timeout = 30_000)
    fun continuouslyArrivingResponseCanOutliveFifteenSeconds() {
        assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "stream-timeout-${UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(context)
        val download = SimpleCache(File(root, "downloads"), NoOpCacheEvictor(), database)
        val playback = SimpleCache(File(root, "playback"), NoOpCacheEvictor(), database)
        try {
            ContinuousOrigin().use { origin ->
                val source = provideCacheDataSource(download, playback, context).createDataSource()
                val output = ByteArrayOutputStream()
                val started = SystemClock.elapsedRealtime()
                val deadline = started + 25_000
                try {
                    val openedLength = source.open(DataSpec.Builder().setUri(origin.url).setKey("continuous-stream").build())
                    assertEquals(origin.bytes.size.toLong(), openedLength)
                    val buffer = ByteArray(4096)
                    while (true) {
                        check(SystemClock.elapsedRealtime() < deadline) { "Continuous response exceeded 25 seconds" }
                        val count = source.read(buffer, 0, buffer.size)
                        if (count == C.RESULT_END_OF_INPUT) break
                        check(count > 0) { "Continuous response made no progress" }
                        output.write(buffer, 0, count)
                    }
                } finally {
                    source.close()
                }
                assertTrue("Fixture must exercise a response longer than fifteen seconds", SystemClock.elapsedRealtime() - started >= 17_000)
                origin.error.get()?.let { throw AssertionError("Continuous origin failed", it) }
                assertArrayEquals("A continuously arriving stream must finish without a whole-call timeout", origin.bytes, output.toByteArray())
            }
        } finally {
            download.release()
            playback.release()
            database.close()
            root.deleteRecursively()
        }
    }
}
