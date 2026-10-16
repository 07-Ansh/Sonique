package com.sonique.media3

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sonique.media3.di.provideCacheDataSource
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Local protocol peers prove the production HTTP factory cannot bypass a selected proxy. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackProxyDeviceTest {
    private class Peer(private val socks: Boolean = false) : AutoCloseable {
        val requests = AtomicInteger()
        private val server = ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val pool = Executors.newCachedThreadPool()
        init {
            pool.submit {
                while (!server.isClosed) {
                    try { val socket = server.accept(); pool.submit { answer(socket) } }
                    catch (_: IOException) { if (!server.isClosed) throw AssertionError("Test peer failed") }
                }
            }
        }
        private fun answer(socket: Socket) = socket.use {
            it.soTimeout = 5_000
            val input = BufferedInputStream(it.getInputStream())
            val output = it.getOutputStream()
            if (socks) {
                check(input.read() == 5)
                repeat(input.read()) { input.read() }
                output.write(byteArrayOf(5, 0)); output.flush()
                check(input.read() == 5); check(input.read() == 1); input.read()
                val size = when (input.read()) { 1 -> 4; 3 -> input.read(); 4 -> 16; else -> error("SOCKS address") }
                repeat(size + 2) { input.read() }
                output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80)); output.flush()
            }
            var matched = 0
            val terminator = byteArrayOf(13, 10, 13, 10)
            while (matched < 4) {
                val next = input.read()
                check(next >= 0)
                matched = if (next == terminator[matched].toInt()) matched + 1 else if (next == 13) 1 else 0
            }
            requests.incrementAndGet()
            output.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\ntest".toByteArray())
            output.flush()
        }
        override fun close() { server.close(); pool.shutdownNow(); pool.awaitTermination(5, TimeUnit.SECONDS) }
    }

    private fun verify(type: Proxy.Type) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "proxy-test-${UUID.randomUUID()}")
        val database = StandaloneDatabaseProvider(context)
        val download = SimpleCache(File(root, "downloads"), NoOpCacheEvictor(), database)
        val playback = SimpleCache(File(root, "playback"), NoOpCacheEvictor(), database)
        try {
            Peer().use { origin ->
                val spec = DataSpec(Uri.parse("http://127.0.0.1:${origin.port}/fixture"))
                fun read(proxy: Proxy): String {
                    val source = provideCacheDataSource(download, playback, context, proxy).createDataSource()
                    return try {
                        source.open(spec)
                        val bytes = ByteArray(4)
                        var size = 0
                        while (size < 4) { val count = source.read(bytes, size, 4 - size); check(count > 0); size += count }
                        String(bytes)
                    } finally { source.close() }
                }
                Peer(type == Proxy.Type.SOCKS).use { proxy ->
                    assertEquals("test", read(Proxy(type, InetSocketAddress("127.0.0.1", proxy.port))))
                    assertEquals(1, proxy.requests.get())
                    assertEquals(0, origin.requests.get())
                }
                val closedPort = ServerSocket(0).use { it.localPort }
                try { read(Proxy(type, InetSocketAddress("127.0.0.1", closedPort))); fail("Unavailable proxy bypassed") }
                catch (_: IOException) { }
                assertEquals("Direct origin must not be contacted on failure", 0, origin.requests.get())
                Peer(type == Proxy.Type.SOCKS).use { recovered ->
                    assertEquals("test", read(Proxy(type, InetSocketAddress("127.0.0.1", recovered.port))))
                    assertEquals(1, recovered.requests.get())
                    assertEquals(0, origin.requests.get())
                }
            }
        } finally { download.release(); playback.release(); database.close(); root.deleteRecursively() }
    }

    @Test fun httpProxyFailureCannotFallBackToDirectAndRecoveryWorks() = verify(Proxy.Type.HTTP)
    @Test fun socksProxyFailureCannotFallBackToDirectAndRecoveryWorks() = verify(Proxy.Type.SOCKS)
}
