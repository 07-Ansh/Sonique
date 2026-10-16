package com.sonique.media3

import android.content.ComponentName
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionCommand
import org.json.JSONArray
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** External-controller probe for installed debug/release apps; it never accesses app-private state. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class AppSessionProbe {
    @Test fun connectAndControlInstalledApp(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val packageName = args.getString("targetPackage", "com.sonique.app.dev")
        val context = InstrumentationRegistry.getInstrumentation().context
        val future = withContext(Dispatchers.Main) {
            MediaController.Builder(context, SessionToken(context, ComponentName(packageName,
                "com.sonique.media3.service.SimpleMediaService"))).buildAsync()
        }
        val controller = future.get(15, TimeUnit.SECONDS)
        try {
            withContext(Dispatchers.Main) {
                assertTrue(controller.isConnected)
                when (args.getString("command", "inspect")) {
                    "play" -> controller.play()
                    "prepare" -> controller.prepare()
                    "retry" -> { controller.prepare(); controller.play() }
                    "pause" -> controller.pause()
                    "next" -> controller.seekToNextMediaItem()
                    "previous" -> controller.seekToPreviousMediaItem()
                    "seek" -> controller.seekTo(args.getString("positionMs")!!.toLong())
                    "toggle-shuffle" -> controller.sendCustomCommand(SessionCommand("shuffle", Bundle.EMPTY), Bundle.EMPTY)
                    "cycle-repeat" -> controller.sendCustomCommand(SessionCommand("repeat", Bundle.EMPTY), Bundle.EMPTY)
                    "inspect" -> Unit
                    else -> error("Unknown probe command")
                }
            }
            delay(500)
            val result = withContext(Dispatchers.Main) {
                JSONObject().put("epochMs", System.currentTimeMillis()).put("positionMs", controller.currentPosition)
                    .put("durationMs", controller.duration).put("canNext", controller.hasNextMediaItem())
                    .put("mediaId", controller.currentMediaItem?.mediaId).put("isPlaying", controller.isPlaying)
                    .put("playWhenReady", controller.playWhenReady).put("state", controller.playbackState)
                    .put("speed", controller.playbackParameters.speed).put("shuffle", controller.shuffleModeEnabled)
                    .put("repeat", controller.repeatMode).put("queueSize", controller.mediaItemCount)
                    .put("customButtons", JSONArray(controller.mediaButtonPreferences.map { it.displayName.toString() }))
                    .put("error", controller.playerError?.errorCodeName ?: JSONObject.NULL)
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                putString("SONIQUE_SESSION_PROBE", result.toString())
            })
        } finally { withContext(Dispatchers.Main) { controller.release() } }
    }
}
