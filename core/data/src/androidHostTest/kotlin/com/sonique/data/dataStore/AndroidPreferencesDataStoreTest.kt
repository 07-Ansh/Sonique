package com.sonique.data.dataStore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.Buffer

class AndroidPreferencesDataStoreTest {
    @Test
    fun existingPreferencesSeedCompleteSnapshotWithoutChangingPrimary() = runTest {
        withDirectory { file ->
            val expected = fixture()
            val original = encode(expected)
            file.writeBytes(original)
            withStore(file) { store -> assertPreferences(expected, store.data.first()) }
            assertContentEquals(original, file.readBytes())
            assertTrue(File(file.path + ".lastgood").isFile)
            file.writeBytes(INVALID_PROTO)
            withStore(file) { store -> assertPreferences(expected, store.data.first()) }
            assertContentEquals(INVALID_PROTO, File(file.path + ".corrupt").readBytes())
        }
    }

    @Test
    fun everyWriteBacksUpAllTypesAndUnknownKeys() = runTest {
        withDirectory { file ->
            val expected = fixture()
            withStore(file) { store ->
                store.updateData { expected }
                store.edit { it[stringPreferencesKey("unrecognized_future_setting")] = "retained" }
            }
            val written = expected.toMutablePreferences().apply {
                this[stringPreferencesKey("unrecognized_future_setting")] = "retained"
            }.toPreferences()
            assertPreferences(written, decode(file.readBytes()))
            file.writeBytes(INVALID_PROTO)
            withStore(file) { store -> assertPreferences(written, store.data.first()) }
            assertPreferences(written, decode(file.readBytes()))
        }
    }

    @Test
    fun missingPrimaryRecoversVerifiedSnapshotInsteadOfNewInstallDefaults() = runTest {
        withDirectory { file ->
            val expected = fixture()
            withStore(file) { it.updateData { expected } }
            assertTrue(file.delete())
            withStore(file) { store -> assertPreferences(expected, store.data.first()) }
            assertPreferences(expected, decode(file.readBytes()))
        }
    }

    @Test
    fun emptyPrimaryRecoversVerifiedNonemptySnapshot() = runTest {
        withDirectory { file ->
            val expected = fixture()
            withStore(file) { it.updateData { expected } }
            file.writeBytes(byteArrayOf())
            withStore(file) { store -> assertPreferences(expected, store.data.first()) }
            assertContentEquals(byteArrayOf(), File(file.path + ".corrupt").readBytes())
        }
    }

    @Test
    fun corruptPrimaryWithoutSnapshotIsPreservedAndNeverReset() = runTest {
        withDirectory { file ->
            file.writeBytes(INVALID_PROTO)
            withStore(file) { store -> assertFailsWith<CorruptionException> { store.data.first() } }
            assertContentEquals(INVALID_PROTO, file.readBytes())
            assertContentEquals(INVALID_PROTO, File(file.path + ".corrupt").readBytes())
            assertFalse(File(file.path + ".lastgood").exists())
        }
    }

    @Test
    fun emptyExistingPrimaryWithoutSnapshotIsPreservedAndNeverReset() = runTest {
        withDirectory { file ->
            file.writeBytes(byteArrayOf())
            withStore(file) { store -> assertFailsWith<CorruptionException> { store.data.first() } }
            assertTrue(file.exists())
            assertEquals(0L, file.length())
            assertFalse(File(file.path + ".lastgood").exists())
        }
    }

    @Test
    fun malformedSnapshotAndPrimaryBothRemainUntouched() = runTest {
        withDirectory { file ->
            withStore(file) { it.updateData { fixture() } }
            val snapshot = File(file.path + ".lastgood")
            val damaged = snapshot.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            snapshot.writeBytes(damaged)
            file.writeBytes(INVALID_PROTO)
            withStore(file) { store -> assertFailsWith<CorruptionException> { store.data.first() } }
            assertContentEquals(INVALID_PROTO, file.readBytes())
            assertContentEquals(damaged, snapshot.readBytes())
        }
    }

    @Test
    fun missingPrimaryWithTruncatedSnapshotDoesNotBecomeNewInstall() = runTest {
        withDirectory { file ->
            withStore(file) { it.updateData { fixture() } }
            val snapshot = File(file.path + ".lastgood")
            val truncated = snapshot.readBytes().copyOf(13)
            snapshot.writeBytes(truncated)
            assertTrue(file.delete())
            withStore(file) { store -> assertFailsWith<CorruptionException> { store.data.first() } }
            assertFalse(file.exists())
            assertContentEquals(truncated, snapshot.readBytes())
        }
    }

    @Test
    fun checksumValidSnapshotWithInvalidProtoCannotReplacePrimary() = runTest {
        withDirectory { file ->
            withStore(file) { it.updateData { fixture() } }
            val snapshot = File(file.path + ".lastgood")
            val invalidEnvelope = ByteBuffer.allocate(41 + INVALID_PROTO.size)
                .put(byteArrayOf(0x53, 0x51, 0x50, 0x42, 0x01))
                .putInt(INVALID_PROTO.size)
                .put(MessageDigest.getInstance("SHA-256").digest(INVALID_PROTO))
                .put(INVALID_PROTO).array()
            snapshot.writeBytes(invalidEnvelope)
            file.writeBytes(INVALID_PROTO)
            withStore(file) { store -> assertFailsWith<CorruptionException> { store.data.first() } }
            assertContentEquals(INVALID_PROTO, file.readBytes())
            assertContentEquals(invalidEnvelope, snapshot.readBytes())
        }
    }

    @Test
    fun failedSnapshotWriteCannotMutatePrimaryOrPreviousSnapshot() = runTest {
        withDirectory { file ->
            withStore(file) { store ->
                store.updateData { fixture() }
                val original = file.readBytes()
                val snapshot = File(file.path + ".lastgood")
                val savedSnapshot = snapshot.readBytes()
                // A real filesystem failure after initialization, before a primary write.
                val obstruction = File(file.path + ".lastgood.tmp")
                assertTrue(obstruction.mkdir())
                assertFailsWith<IOException> {
                    store.edit { it[stringPreferencesKey("new_setting")] = "must not commit" }
                }
                assertContentEquals(original, file.readBytes())
                assertContentEquals(savedSnapshot, snapshot.readBytes())
                assertPreferences(fixture(), store.data.first())
            }
        }
    }

    @Test
    fun interruptedScratchSnapshotCannotReplaceVerifiedState() = runTest {
        withDirectory { file ->
            val expected = fixture()
            withStore(file) { it.updateData { expected } }
            File(file.path + ".lastgood.tmp").writeBytes(byteArrayOf(0x53, 0x51))
            file.writeBytes(INVALID_PROTO)
            withStore(file) { store -> assertPreferences(expected, store.data.first()) }
            assertPreferences(expected, decode(file.readBytes()))
        }
    }

    @Test
    fun ordinaryNewInstallUsesDefaultsAndIntentionalEmptyWriteSurvivesRestart() = runTest {
        withDirectory { file ->
            withStore(file) { store ->
                assertTrue(store.data.first().asMap().isEmpty())
                assertFalse(file.exists())
                store.updateData { fixture() }
                store.edit { it.clear() }
                assertTrue(store.data.first().asMap().isEmpty())
            }
            withStore(file) { store -> assertTrue(store.data.first().asMap().isEmpty()) }
            assertEquals(0L, file.length())
        }
    }

    private suspend fun withDirectory(block: suspend (File) -> Unit) {
        val directory = Files.createTempDirectory("sonique-preferences-").toFile()
        try {
            block(File(directory, "settings.preferences_pb"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun withStore(file: File, block: suspend (DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        try {
            block(createAndroidPreferencesDataStore({ file }, CoroutineScope(Dispatchers.IO + job)))
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun fixture(): Preferences = mutablePreferencesOf(
        booleanPreferencesKey("crossfade_enabled") to true,
        floatPreferencesKey("speed") to 1.25f,
        doublePreferencesKey("pitch") to 0.95,
        intPreferencesKey("volume") to 73,
        longPreferencesKey("position") to 30_000L,
        stringPreferencesKey("repeat_key") to "REPEAT_MODE_ALL",
        stringSetPreferencesKey("unknown_set") to setOf("one", "two", "\u2603"),
        byteArrayPreferencesKey("unknown_bytes") to byteArrayOf(0, 1, -1, 127),
    ).apply {
        repeat(12) { this[stringPreferencesKey("future_key_$it")] = "value_$it" }
    }.toPreferences()

    private fun assertPreferences(expected: Preferences, actual: Preferences) {
        assertEquals(expected.asMap().keys.map { it.name }.toSet(), actual.asMap().keys.map { it.name }.toSet())
        expected.asMap().forEach { (key, value) ->
            val actualValue = actual.asMap().entries.single { it.key.name == key.name }.value
            if (value is ByteArray) assertContentEquals(value, actualValue as ByteArray, key.name)
            else assertEquals(value, actualValue, key.name)
        }
    }

    private suspend fun encode(preferences: Preferences): ByteArray = Buffer().also {
        PreferencesSerializer.writeTo(preferences, it)
    }.readByteArray()

    private suspend fun decode(bytes: ByteArray): Preferences = PreferencesSerializer.readFrom(Buffer().write(bytes))

    private companion object {
        val INVALID_PROTO = byteArrayOf(0x0a, 0x01, 0x80.toByte())
    }
}
