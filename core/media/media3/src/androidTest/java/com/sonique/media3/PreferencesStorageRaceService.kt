package com.sonique.media3

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.os.Process
import androidx.datastore.core.FileStorage
import androidx.datastore.core.Serializer
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Lives only in the test APK; it opens no installed Sonique application files. */
class PreferencesStorageRaceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what != START) return@Handler false
        val path = message.data.getString(ROOT) ?: return@Handler false
        val root = File(path).canonicalFile
        check(root.parentFile == cacheDir.canonicalFile && root.name.startsWith("preferences-race-"))
        scope.launch { competingWrite(root) }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun competingWrite(root: File) {
        val preferences = mutablePreferencesOf(stringPreferencesKey("fixture") to "G".repeat(16_384))
        val serializer = object : Serializer<Preferences> {
            override val defaultValue = PreferencesFileSerializer.defaultValue
            override suspend fun readFrom(input: InputStream) = PreferencesFileSerializer.readFrom(input)
            override suspend fun writeTo(t: Preferences, output: OutputStream) {
                val bytes = ByteArrayOutputStream().also { PreferencesFileSerializer.writeTo(t, it) }.toByteArray()
                File(root, "b-valid.preferences_pb").writeBytes(bytes)
                output.write(bytes, 0, PREFIX)
                output.flush()
                File(root, "b-prefix").writeText(Process.myPid().toString())
                awaitRaceMarker(root, "allow-b-finish")
                output.write(bytes, PREFIX, bytes.size - PREFIX)
            }
        }
        val connection = FileStorage(serializer) { File(root, "settings.preferences_pb") }.createConnection()
        try {
            connection.writeScope { writeData(preferences) }
        } catch (failure: Throwable) {
            File(root, "b-error").writeText(failure.javaClass.name)
        } finally {
            connection.close()
            File(root, "b-finished").writeText("done")
        }
    }

    companion object {
        const val START = 1
        const val ROOT = "fixtureRoot"
        const val PREFIX = 4096
    }
}

internal suspend fun awaitRaceMarker(root: File, name: String) = withTimeout(10_000) {
    while (!File(root, name).exists()) delay(10)
}
