package com.sonique.media3

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.FileStorage
import androidx.datastore.core.Serializer
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PreferencesStorageRaceDeviceTest {
    /** Proves the unsupported two-process mechanism, without touching actual user preferences. */
    @Test(timeout = 35_000)
    fun independentSingleProcessStoresCanPublishAnIncompleteCompetingWrite(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val root = File(context.cacheDir, "preferences-race-${UUID.randomUUID()}").apply { mkdirs() }
        val target = File(root, "settings.preferences_pb")
        val original = mutablePreferencesOf(
            stringPreferencesKey("fixture") to "original",
            stringPreferencesKey("preserved-setting") to "synthetic-value",
        )
        val originalBytes = encode(original)
        target.writeBytes(originalBytes)
        File(root, "original.preferences_pb").writeBytes(originalBytes)
        assertEquals(original, decode(target.readBytes()))

        val ready = CompletableDeferred<Messenger>()
        val service = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { ready.complete(Messenger(binder)) }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        assertTrue(context.bindService(Intent(context, PreferencesStorageRaceService::class.java), service, Context.BIND_AUTO_CREATE))
        // Replace B's complete protobuf header so its remaining string bytes are tags.
        val aPreferences = mutablePreferencesOf(stringPreferencesKey("fixture") to "A".repeat(64))
        val aSerializer = object : Serializer<Preferences> {
            override val defaultValue = PreferencesFileSerializer.defaultValue
            override suspend fun readFrom(input: InputStream) = PreferencesFileSerializer.readFrom(input)
            override suspend fun writeTo(t: Preferences, output: OutputStream) {
                File(root, "a-opened").writeText(Process.myPid().toString())
                awaitRaceMarker(root, "b-prefix")
                PreferencesFileSerializer.writeTo(t, output)
            }
        }
        val aConnection = FileStorage(aSerializer) { target }.createConnection()
        val writer = async(Dispatchers.IO) { aConnection.writeScope { writeData(aPreferences) } }
        try {
            awaitRaceMarker(root, "a-opened")
            withTimeout(5_000) { ready.await() }.send(Message.obtain(null, PreferencesStorageRaceService.START).apply {
                data = Bundle().apply { putString(PreferencesStorageRaceService.ROOT, root.absolutePath) }
            })
            withTimeout(15_000) { writer.await() }
            val otherPid = File(root, "b-prefix").readText().toInt()
            assertNotEquals("Both stores must live in independent processes", Process.myPid(), otherPid)
            assertEquals(PreferencesStorageRaceService.PREFIX.toLong(), target.length())
            assertFalse("Writer A renamed the shared scratch inode", File(target.path + ".tmp").exists())
            assertFalse("Writer B is still suspended mid-write", File(root, "b-finished").exists())
            val published = target.readBytes()
            File(root, "published-incomplete.preferences_pb").writeBytes(published)
            val failure = runCatching { decode(published) }.exceptionOrNull()
            assertTrue("A published final file is malformed", failure is CorruptionException)
            val causeChain = causes(failure)
            val causeDescription = causeChain.joinToString(" -> ") { "${it.javaClass.name}: ${it.message}" }
            assertTrue(
                "The leftover valid string bytes must produce illegal wire tags: $causeDescription",
                causeChain.any { it.message.orEmpty().contains("invalid wire type") },
            )
            assertEquals("B itself encoded a valid complete preference value", "G".repeat(16_384), decode(File(root, "b-valid.preferences_pb").readBytes())[stringPreferencesKey("fixture")])

            File(root, "allow-b-finish").writeText("continue")
            awaitRaceMarker(root, "b-finished")
            assertFalse("Both FileStorage writes returned without an IO failure", File(root, "b-error").exists())
            val completed = target.readBytes()
            File(root, "published-after-b-finished.preferences_pb").writeBytes(completed)
            assertTrue(runCatching { decode(completed) }.exceptionOrNull() is CorruptionException)
            assertArrayEquals("The untouched complete snapshot remains available", originalBytes, File(root, "original.preferences_pb").readBytes())
            aConnection.close()

            // A single storage owner can atomically restore every original key from valid data.
            val singleOwner = FileStorage(PreferencesFileSerializer) { target }.createConnection()
            try { singleOwner.writeScope { writeData(original) } } finally { singleOwner.close() }
            assertEquals(original, decode(target.readBytes()))
            instrumentation.sendStatus(0, Bundle().apply {
                putString("SONIQUE_PREFERENCES_RACE", JSONObject().put("fixtureRoot", root.absolutePath)
                    .put("writerAPid", Process.myPid()).put("writerBPid", otherPid)
                    .put("publishedMalformedBytes", published.size).put("corruptionCauseChain", causeDescription)
                    .put("singleOwnerRestored", true).toString())
            })
        } finally {
            File(root, "allow-b-finish").writeText("cleanup")
            writer.cancel()
            aConnection.close()
            context.unbindService(service)
        }
    }

    private suspend fun encode(preferences: Preferences): ByteArray =
        ByteArrayOutputStream().also { PreferencesFileSerializer.writeTo(preferences, it) }.toByteArray()

    private suspend fun decode(bytes: ByteArray): Preferences =
        PreferencesFileSerializer.readFrom(ByteArrayInputStream(bytes))

    private fun causes(failure: Throwable?): List<Throwable> {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        val chain = mutableListOf<Throwable>()
        var current = failure
        while (current != null && seen.add(current)) {
            chain += current
            current = current.cause
        }
        return chain
    }
}
