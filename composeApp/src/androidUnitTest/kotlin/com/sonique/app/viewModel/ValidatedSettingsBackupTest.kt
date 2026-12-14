package com.sonique.app.viewModel

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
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
import com.sonique.common.SETTINGS_FILENAME
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ValidatedSettingsBackupTest {
    private val entryName = "$SETTINGS_FILENAME.preferences_pb"
    private val queue = stringPreferencesKey("recent_song_media_id")
    private val position = stringPreferencesKey("recent_song_position")
    private val future = byteArrayPreferencesKey("future_binary_preference")

    private suspend fun encoded(preferences: Preferences): ByteArray =
        ByteArrayOutputStream().also { PreferencesFileSerializer.writeTo(preferences, it) }.toByteArray()

    private fun assertPreferences(expected: Preferences, actual: Preferences) {
        assertEquals(expected.asMap().keys, actual.asMap().keys)
        expected.asMap().forEach { (key, value) ->
            val restored = actual.asMap()[key]
            if (value is ByteArray) assertContentEquals(value, restored as ByteArray, key.name)
            else assertEquals(value, restored, key.name)
        }
    }

    private fun archive(vararg entries: Pair<String, ByteArray>, stored: Boolean = false): ByteArray =
        ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { output ->
                entries.forEach { (name, value) ->
                    val entry = ZipEntry(name)
                    if (stored) {
                        entry.method = ZipEntry.STORED
                        entry.size = value.size.toLong()
                        entry.compressedSize = entry.size
                        entry.crc = CRC32().apply { update(value) }.value
                    }
                    output.putNextEntry(entry)
                    output.write(value)
                    output.closeEntry()
                }
            }
        }.toByteArray()

    private suspend fun directory(block: suspend (File) -> Unit) {
        val root = File("build/tmp/validated-settings-backup-tests").canonicalFile.apply { mkdirs() }
        val directory = Files.createTempDirectory(root.toPath(), "case-").toFile()
        try {
            block(directory)
        } finally {
            check(directory.canonicalFile.parentFile == root)
            directory.deleteRecursively()
        }
    }

    @Test fun validSnapshotPreservesAllTypesAndUnknownKeys() = runTest {
        directory { directory ->
            val expected = mutablePreferencesOf(
                queue to "saved-track", position to "30000", future to byteArrayOf(0, 1, -1),
                booleanPreferencesKey("bool") to true, floatPreferencesKey("float") to 1.25f,
                doublePreferencesKey("double") to 2.75, intPreferencesKey("int") to 42,
                longPreferencesKey("long") to Long.MAX_VALUE,
                stringSetPreferencesKey("set") to setOf("one", "two"),
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val live = File(directory, "live.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { live }
            try {
                store.edit { it[queue] = "old-track" }
                ValidatedSettingsBackup.stage(archive(entryName to encoded(expected)).inputStream(), directory).use {
                    it.restorePreferences(store)
                }
                val actual = store.data.first()
                assertPreferences(expected, actual)
                assertContentEquals(expected[future], actual[future])
                live.inputStream().use { assertPreferences(expected, PreferencesFileSerializer.readFrom(it)) }
            } finally {
                scope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }

    @Test fun malformedPreferencesDoNotTouchTheLiveStore() = runTest {
        directory { directory ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val live = File(directory, "live.preferences_pb")
            val store = PreferenceDataStoreFactory.create(scope = scope) { live }
            try {
                store.edit { it[queue] = "saved-track"; it[position] = "30000" }
                val original = live.readBytes()
                assertFailsWith<IOException> {
                    ValidatedSettingsBackup.stage(
                        archive("database.db" to "do-not-restore".toByteArray(), entryName to byteArrayOf(0x0e)).inputStream(),
                        directory,
                    ).use { it.restorePreferences(store) }
                }
                assertContentEquals(original, live.readBytes())
                assertEquals("saved-track", store.data.first()[queue])
                assertEquals("30000", store.data.first()[position])
                assertEquals(listOf(live.name), directory.list()!!.toList())
            } finally {
                scope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }

    @Test fun interruptedSourceRemovesStagingFile() = runTest {
        directory { directory ->
            val input = object : InputStream() {
                private var remaining = 64
                override fun read(): Int {
                    if (remaining-- > 0) return 0
                    throw IOException("Interrupted backup source")
                }
            }
            assertFailsWith<IOException> { ValidatedSettingsBackup.stage(input, directory) }
            assertTrue(directory.list()!!.isEmpty())
        }
    }

    @Test fun corruptNonSettingsEntryFailsBeforeRestoration() = runTest {
        directory { directory ->
            val marker = "DATABASE-CONTENT".toByteArray()
            val bytes = archive("database.db" to marker,
                entryName to encoded(mutablePreferencesOf(queue to "saved-track")), stored = true)
            val offset = bytes.indices.first { start ->
                start + marker.size <= bytes.size && marker.indices.all { bytes[start + it] == marker[it] }
            }
            bytes[offset] = (bytes[offset].toInt() xor 1).toByte()
            assertFailsWith<IOException> { ValidatedSettingsBackup.stage(bytes.inputStream(), directory) }
            assertTrue(directory.list()!!.isEmpty())
        }
    }

    @Test fun emptyPreferenceEntryCannotResetSavedSettings() = runTest {
        directory { directory ->
            assertFailsWith<IOException> {
                ValidatedSettingsBackup.stage(archive(entryName to byteArrayOf()).inputStream(), directory)
            }
            assertTrue(directory.list()!!.isEmpty())
        }
    }

    @Test fun missingZipDirectoryCannotRestoreAPartialBackup() = runTest {
        directory { directory ->
            val bytes = archive(entryName to encoded(mutablePreferencesOf(queue to "saved-track")))
            val directoryOffset = bytes.indices.first { index ->
                index + 4 <= bytes.size && bytes[index] == 0x50.toByte() &&
                    bytes[index + 1] == 0x4b.toByte() && bytes[index + 2] == 0x01.toByte() &&
                    bytes[index + 3] == 0x02.toByte()
            }
            assertFailsWith<IOException> {
                ValidatedSettingsBackup.stage(bytes.copyOf(directoryOffset).inputStream(), directory)
            }
            assertTrue(directory.list()!!.isEmpty())
        }
    }

    @Test fun archiveWithoutSettingsLeavesPreferencesUntouched() = runTest {
        directory { directory ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val store = PreferenceDataStoreFactory.create(scope = scope) { File(directory, "live.preferences_pb") }
            try {
                store.edit { it[queue] = "saved-track" }
                ValidatedSettingsBackup.stage(archive("database.db" to byteArrayOf(1, 2, 3)).inputStream(), directory).use {
                    it.restorePreferences(store)
                }
                assertEquals("saved-track", store.data.first()[queue])
            } finally {
                scope.coroutineContext[Job]!!.cancelAndJoin()
            }
        }
    }

    @Test fun archivePathsCannotOverwritePreferencesOutsideDownloads() = runTest {
        directory { directory ->
            for (name in listOf("download/../datastore/$entryName", "download/../../database.db",
                "/datastore/$entryName", "download\\..\\datastore\\$entryName", "C:/settings", "$entryName/")) {
                assertFailsWith<IOException>(name) {
                    ValidatedSettingsBackup.stage(archive(name to byteArrayOf(1, 2, 3)).inputStream(), directory)
                }
                assertTrue(directory.list()!!.isEmpty(), name)
            }
        }
    }
}
