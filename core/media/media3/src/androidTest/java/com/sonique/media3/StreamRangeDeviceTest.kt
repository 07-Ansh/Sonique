package com.sonique.media3

import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.repository.StreamRepository
import com.sonique.media3.di.provideCacheDataSource
import com.sonique.media3.di.provideResolvingDataSourceFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Reads past the old five MiB boundary through the production stream resolver. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class StreamRangeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = File(context.cacheDir, "stream-range-${UUID.randomUUID()}").apply { mkdirs() }
    private val database = StandaloneDatabaseProvider(context)
    private val download = SimpleCache(File(root, "downloads"), NoOpCacheEvictor(), database)
    private val playback = SimpleCache(File(root, "playback"), NoOpCacheEvictor(), database)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fixtureBytes = ByteArray(6 * 1024 * 1024 + 137) { ((it * 31 + 17) % 251).toByte() }
    private val fixture = File(root, "large-stream.bin").apply { writeBytes(fixtureBytes) }
    private val streamRequests = AtomicInteger()
    private val preferences = stub<DataStoreManager> { name ->
        throw AssertionError("Unexpected preference read: $name")
    }
    private val streams = stub<StreamRepository> { name ->
        when (name) {
            "getNewFormat" -> flowOf(null)
            "getStream" -> {
                streamRequests.incrementAndGet()
                flowOf(Uri.fromFile(fixture).toString())
            }
            "updateFormat" -> Unit
            else -> throw AssertionError("Unexpected stream call: $name")
        }
    }

    private inline fun <reified T> stub(crossinline answer: (String) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            when (method.name) {
                "toString" -> "StreamRangeTestStub"
                "hashCode" -> 1
                "equals" -> false
                else -> answer(method.name)
            }
        } as T

    private fun read(spec: DataSpec): Pair<Long, ByteArray> {
        assertNotEquals("Stream resolution belongs on a worker", Looper.getMainLooper(), Looper.myLooper())
        val factory = provideResolvingDataSourceFactory(
            provideCacheDataSource(download, playback, context), download, playback, preferences, streams, scope,
        )
        val source = factory.createDataSource()
        return try {
            val openedLength = source.open(spec)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (true) {
                check(SystemClock.elapsedRealtime() < deadline) { "Stream read did not complete in 15 seconds" }
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                check(count > 0) { "Stream reader made no progress" }
                output.write(buffer, 0, count)
                check(output.size() <= fixtureBytes.size) { "Stream returned more bytes than the fixture contains" }
            }
            openedLength to output.toByteArray()
        } finally {
            source.close()
        }
    }

    private fun spec(position: Long = 0, length: Long = C.LENGTH_UNSET.toLong()) =
        DataSpec.Builder().setUri("large-fixture").setKey("large-fixture")
            .setPosition(position).setLength(length).build()

    @Test fun unresolvedStreamReadsEntireResourceBeyondFiveMiB() {
        val (openedLength, actual) = read(spec())
        assertEquals("Unbounded stream must not end at an artificial chunk boundary", fixtureBytes.size, actual.size)
        assertEquals(fixtureBytes.size.toLong(), openedLength)
        assertArrayEquals(fixtureBytes, actual)
        assertEquals(1, streamRequests.get())
    }

    @Test fun explicitRangePreservesRequestedPositionAndLength() {
        val position = 512 * 1024 + 13
        val length = 4097
        val (openedLength, actual) = read(spec(position.toLong(), length.toLong()))
        assertEquals("Resolver must preserve the caller's bounded range", length, actual.size)
        assertEquals(length.toLong(), openedLength)
        assertArrayEquals(fixtureBytes.copyOfRange(position, position + length), actual)
    }

    @Test fun uriPositionOffsetIsPreservedWithoutMovingTheRequestedRange() {
        val position = 8193
        val length = 1025
        val request = spec(position.toLong(), length.toLong()).buildUpon()
            .setUriPositionOffset(1024 * 1024L).build()
        val (openedLength, actual) = read(request)
        assertEquals(length, actual.size)
        assertEquals(length.toLong(), openedLength)
        assertArrayEquals(fixtureBytes.copyOfRange(position, position + length), actual)
    }

    @Test fun partiallyCachedPrefixResolvesTheUrlAndContinuesIntoTheRemainder() {
        val prefixLength = 5 * 1024 * 1024L
        cache(prefixLength)
        val metadata = ContentMetadataMutations()
        ContentMetadataMutations.setContentLength(metadata, fixtureBytes.size.toLong())
        playback.applyContentMetadataMutations("large-fixture", metadata)
        assertTrue(playback.isCached("large-fixture", 0, prefixLength))
        assertFalse(playback.isCached("large-fixture", 0, fixtureBytes.size.toLong()))

        val (openedLength, actual) = read(spec())
        assertEquals("Cached prefix must continue through a resolved upstream URL", fixtureBytes.size, actual.size)
        assertEquals(fixtureBytes.size.toLong(), openedLength)
        assertArrayEquals(fixtureBytes, actual)
        assertEquals("A partial cache still needs a usable upstream URL", 1, streamRequests.get())
    }

    @Test fun fullyCachedStreamReadsEntireResourceBeyondFiveMiBWithoutResolution() {
        cache()
        val (openedLength, actual) = read(spec())
        assertEquals("Cached stream must not end at an artificial chunk boundary", fixtureBytes.size, actual.size)
        assertEquals(fixtureBytes.size.toLong(), openedLength)
        assertArrayEquals(fixtureBytes, actual)
        assertEquals("Complete cache must not resolve another provider URL", 0, streamRequests.get())
    }

    private fun cache(length: Long = C.LENGTH_UNSET.toLong()) {
        val cachedSource = CacheDataSource.Factory().setCache(playback)
            .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context)).createDataSource()
        CacheWriter(
            cachedSource,
            DataSpec.Builder().setUri(Uri.fromFile(fixture)).setKey("large-fixture").setLength(length).build(),
            null, null,
        ).cache()
    }

    @After fun cleanup() {
        scope.cancel()
        download.release()
        playback.release()
        database.close()
        root.deleteRecursively()
    }
}
