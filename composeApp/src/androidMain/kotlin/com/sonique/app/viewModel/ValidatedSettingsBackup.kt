package com.sonique.app.viewModel

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import com.sonique.common.SETTINGS_FILENAME
import com.sonique.common.DB_NAME
import com.sonique.common.EXOPLAYER_DB_NAME
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** Validate a complete, immutable archive before restoration touches saved data. */
internal class ValidatedSettingsBackup private constructor(
    val file: File,
    private val preferences: Preferences?,
) : Closeable {
    suspend fun restorePreferences(dataStore: DataStore<Preferences>) {
        preferences?.let { snapshot -> dataStore.updateData { snapshot } }
    }

    override fun close() {
        file.delete()
    }

    companion object {
        suspend fun stage(input: InputStream, directory: File): ValidatedSettingsBackup =
            withContext(Dispatchers.IO) {
                val file = File.createTempFile("sonique-restore-", ".backup", directory)
                try {
                    FileOutputStream(file).use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                    // ZipInputStream alone accepts a truncated archive without its directory.
                    val directoryEntries = ZipFile(file).use { zip ->
                        zip.entries().asSequence().map { Triple(it.name, it.size, it.crc) }.toMutableList()
                    }
                    var preferences: Preferences? = null
                    ZipInputStream(file.inputStream().buffered()).use { archive ->
                        var entry = archive.nextEntry ?: throw IOException("Empty or invalid backup archive")
                        do {
                            val segments = entry.name.split('/')
                            if (entry.name.startsWith('/') || '\\' in entry.name ||
                                segments.any { it == ".." } ||
                                Regex("^[A-Za-z]:").containsMatchIn(entry.name) ||
                                (entry.isDirectory && entry.name.trimEnd('/') in
                                    setOf("$SETTINGS_FILENAME.preferences_pb", DB_NAME, EXOPLAYER_DB_NAME))
                            ) {
                                throw IOException("Invalid backup entry path")
                            }
                            if (entry.name == "$SETTINGS_FILENAME.preferences_pb") {
                                if (preferences != null || entry.isDirectory) {
                                    throw IOException("Invalid duplicate settings entry")
                                }
                                val parsed = PreferencesFileSerializer.readFrom(archive)
                                // An empty protobuf is valid syntax, but could be a truncated backup.
                                if (parsed.asMap().isEmpty()) {
                                    throw IOException("The settings backup is empty")
                                }
                                preferences = parsed
                            }
                            // Drain every entry, checking its CRC before any live data is changed.
                            archive.closeEntry()
                            if (!directoryEntries.remove(Triple(entry.name, entry.size, entry.crc))) {
                                throw IOException("Backup directory does not match its contents")
                            }
                            entry = archive.nextEntry ?: break
                        } while (true)
                    }
                    if (directoryEntries.isNotEmpty()) throw IOException("Incomplete backup contents")
                    ValidatedSettingsBackup(file, preferences)
                } catch (error: Throwable) {
                    file.delete()
                    throw error
                }
            }
    }
}
