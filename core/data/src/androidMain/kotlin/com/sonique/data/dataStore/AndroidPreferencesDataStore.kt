package com.sonique.data.dataStore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.FileStorage
import androidx.datastore.core.ReadScope
import androidx.datastore.core.Serializer
import androidx.datastore.core.Storage
import androidx.datastore.core.StorageConnection
import androidx.datastore.core.WriteScope
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import com.sonique.logger.Logger
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Buffer

internal fun createAndroidPreferencesDataStore(
    produceFile: () -> File,
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
): DataStore<Preferences> {
    val serializer = RecoverablePreferencesSerializer(produceFile)
    val files = FileStorage(serializer, produceFile = produceFile)
    val storage = object : Storage<Preferences> {
        override fun createConnection(): StorageConnection<Preferences> {
            val connection = files.createConnection()
            return object : StorageConnection<Preferences> by connection {
                override suspend fun <R> readScope(
                    block: suspend ReadScope<Preferences>.(locked: Boolean) -> R,
                ): R = connection.readScope { locked ->
                    val original = this
                    val guarded = object : ReadScope<Preferences> by original {
                        override suspend fun readData(): Preferences {
                            serializer.checkMissingPrimary()
                            return original.readData()
                        }
                    }
                    block(guarded, locked)
                }

                override suspend fun writeScope(block: suspend WriteScope<Preferences>.() -> Unit) {
                    connection.writeScope {
                        val original = this
                        val guarded = object : WriteScope<Preferences> by original {
                            override suspend fun readData(): Preferences {
                                serializer.checkMissingPrimary()
                                return original.readData()
                            }
                        }
                        block(guarded)
                    }
                }
            }
        }
    }
    return PreferenceDataStoreFactory.create(
        storage = storage,
        corruptionHandler = ReplaceFileCorruptionHandler { error ->
            // Recovery IO happened in the suspending serializer, never in this callback.
            val recovery = verifiedRecovery(error) ?: throw error
            Logger.e("PreferencesStorage", "Recovered saved preferences from verified snapshot", recovery.cause)
            recovery.preferences
        },
        scope = scope,
    )
}

private fun verifiedRecovery(error: CorruptionException): VerifiedPreferencesRecovery? {
    // Coroutine stacktrace recovery may copy the exception and retain it as the cause.
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    while (current != null && visited.add(current)) {
        if (current is VerifiedPreferencesRecovery) return current
        if (current !is CorruptionException) return null
        current = current.cause
    }
    return null
}

private class VerifiedPreferencesRecovery(
    val preferences: Preferences,
    cause: CorruptionException,
) : IOException("A complete preferences snapshot is available", cause)

private class RecoverablePreferencesSerializer(
    private val produceFile: () -> File,
) : Serializer<Preferences> {
    private val mutex = Mutex()
    private var seeded = false

    override val defaultValue: Preferences
        get() = PreferencesSerializer.defaultValue

    override suspend fun readFrom(input: InputStream): Preferences = withContext(Dispatchers.IO) {
        mutex.withLock {
            val bytes = input.readBytes()
            val preferences = try {
                if (bytes.isEmpty()) {
                    // An empty proto is valid only when an intentional empty write was verified.
                    if (readSnapshot().first.isNotEmpty()) {
                        throw CorruptionException("Preferences file is unexpectedly empty")
                    }
                }
                decode(bytes)
            } catch (error: CorruptionException) {
                throw prepareRecovery(error, bytes)
            } catch (error: IOException) {
                if (bytes.isEmpty()) {
                    throw prepareRecovery(CorruptionException("Unverified empty preferences", error), bytes)
                }
                throw error
            }
            // Only the first read seeds the snapshot: a later stale reader cannot replace a
            // snapshot already saved by this serializer's writer.
            if (!seeded) {
                writeSnapshot(bytes)
                seeded = true
            }
            preferences
        }
    }

    override suspend fun writeTo(t: Preferences, output: OutputStream) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val buffer = Buffer()
            PreferencesSerializer.writeTo(t, buffer)
            val bytes = buffer.readByteArray()
            // Commit the complete recoverable state before DataStore can replace the primary.
            // A failed snapshot write therefore leaves the old primary intact.
            writeSnapshot(bytes)
            seeded = true
            output.write(bytes)
        }
    }

    suspend fun checkMissingPrimary() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val primary = produceFile()
            if (!primary.exists() && snapshotFile().exists()) {
                throw prepareRecovery(CorruptionException("Preferences file is missing"), null)
            }
        }
    }

    private suspend fun prepareRecovery(error: CorruptionException, badBytes: ByteArray?): CorruptionException {
        if (badBytes != null) {
            if (badBytes.size > MAX_QUARANTINE_BYTES) {
                throw IOException("Preferences corruption exceeds the quarantine limit", error)
            }
            atomicWrite(File(produceFile().absolutePath + ".corrupt"), badBytes)
        }
        val preferences = try {
            readSnapshot().second
        } catch (snapshotError: IOException) {
            error.addSuppressed(snapshotError)
            return error
        }
        return CorruptionException(
            "Preferences recovered from a verified complete snapshot",
            VerifiedPreferencesRecovery(preferences, error),
        )
    }

    private suspend fun decode(bytes: ByteArray): Preferences = PreferencesSerializer.readFrom(Buffer().write(bytes))

    private suspend fun readSnapshot(): Pair<ByteArray, Preferences> {
        val snapshot = snapshotFile()
        if (snapshot.length() > Int.MAX_VALUE) {
            throw IOException("Preferences snapshot exceeds the supported array size")
        }
        val bytes = snapshot.readBytes()
        val payload = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = ByteArray(MAGIC.size).also(input::readFully)
            if (!magic.contentEquals(MAGIC)) throw IOException("Invalid preferences snapshot header")
            val length = input.readInt()
            if (length < 0 || bytes.size.toLong() != HEADER_BYTES.toLong() + length) {
                throw IOException("Incomplete preferences snapshot")
            }
            val expectedDigest = ByteArray(DIGEST_BYTES).also(input::readFully)
            val data = ByteArray(length).also(input::readFully)
            if (!MessageDigest.isEqual(expectedDigest, digest(data))) {
                throw IOException("Preferences snapshot checksum mismatch")
            }
            data
        }
        return payload to decode(payload)
    }

    private fun writeSnapshot(payload: ByteArray) {
        if (payload.size > Int.MAX_VALUE - HEADER_BYTES) {
            throw IOException("Preferences snapshot exceeds the supported array size")
        }
        val envelope = ByteArrayOutputStream(HEADER_BYTES + payload.size)
        DataOutputStream(envelope).use { output ->
            output.write(MAGIC)
            output.writeInt(payload.size)
            output.write(digest(payload))
            output.write(payload)
        }
        atomicWrite(snapshotFile(), envelope.toByteArray())
    }

    private fun snapshotFile() = File(produceFile().absolutePath + ".lastgood")

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Missing preferences directory")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create preferences directory")
        val temporary = File(target.absolutePath + ".tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Files.move(
                temporary.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            // A failed write may leave scratch bytes; only the atomic target is ever trusted.
            if (temporary.isFile) temporary.delete()
        }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private companion object {
        val MAGIC = byteArrayOf(0x53, 0x51, 0x50, 0x42, 0x01)
        const val DIGEST_BYTES = 32
        const val HEADER_BYTES = 5 + Int.SIZE_BYTES + DIGEST_BYTES
        const val MAX_QUARANTINE_BYTES = 64 * 1024 * 1024
    }
}
