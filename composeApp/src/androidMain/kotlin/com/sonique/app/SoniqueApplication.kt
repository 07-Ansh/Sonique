package com.sonique.app

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.database.CursorWindow
import android.os.Build
import android.os.Process
import android.util.Log
import com.sonique.logger.Logger
import androidx.appcompat.app.AppCompatDelegate
import androidx.work.Configuration
import androidx.work.WorkManager
import cat.ereza.customactivityoncrash.config.CaocConfig
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.crossfade
import com.sonique.data.di.loader.loadAllModules
import com.sonique.app.di.viewModelModule
import com.sonique.app.startup.applicationProcessName
import com.sonique.app.startup.findProcessName
import com.sonique.app.startup.runMainProcessStartup
import multiplatform.network.cmptoast.AppContext
import okhttp3.OkHttpClient
import okio.FileSystem
import org.koin.android.ext.koin.androidContext
import org.koin.android.ext.koin.androidLogger
import org.koin.core.component.KoinComponent
import org.koin.core.context.loadKoinModules
import org.koin.core.context.startKoin
import org.koin.core.logger.Level
import java.lang.reflect.Field

class SoniqueApplication :
    Application(),
    KoinComponent,
    Configuration.Provider,
    SingletonImageLoader.Factory {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setMinimumLoggingLevel(Log.INFO)
            .build()

    override fun onCreate() {
        super.onCreate()
        Logger.configure(debug = BuildConfig.DEBUG)
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
        val processName = applicationProcessName(
            modernName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) ({ getProcessName() }) else null,
            legacyName = {
                findProcessName(
                    Process.myPid(),
                    getSystemService(ActivityManager::class.java)?.runningAppProcesses
                        ?.map { it.pid to it.processName }.orEmpty(),
                )
            },
        )
        // The crash activity runs in a separate process and must not open the app's
        // single-process stores or playback resources alongside a restarted service.
        if (!runMainProcessStartup(packageName, processName, ::initializeApplicationServices)) {
            Logger.i("SoniqueApplication", "Auxiliary or unidentified process: application services skipped")
            return
        }
    }

    private fun initializeApplicationServices() {
        startKoin {
            androidLogger(level = Level.ERROR)
            androidContext(this@SoniqueApplication)
            loadAllModules()
            loadKoinModules(viewModelModule)
        }
         
        try {
            val workConfig =
                Configuration
                    .Builder()
                    .setMinimumLoggingLevel(Log.INFO)
                    .build()
            WorkManager.initialize(this, workConfig)
        } catch (e: Exception) {
            Logger.e("SoniqueApplication", "WorkManager initialization skipped or already completed: ${e::class.simpleName}")
        }

        try {
            CaocConfig.Builder
                .create()
                .backgroundMode(CaocConfig.BACKGROUND_MODE_SILENT)  
                .enabled(true)  
                .showErrorDetails(true)  
                .showRestartButton(true)  
                .errorDrawable(R.drawable.app_icon)
                .logErrorOnRestart(false)  
                .trackActivities(true)  
                .minTimeBetweenCrashesMs(2000)  
                .restartActivity(MainActivity::class.java)  
                .apply()
        } catch (e: Exception) {
            Logger.e("SoniqueApplication", "CaocConfig error: ${e::class.simpleName}")
        }

        try {
            @SuppressLint("DiscouragedPrivateApi")
            val field: Field = CursorWindow::class.java.getDeclaredField("sCursorWindowSize")
            field.isAccessible = true
            val expectSize = 100 * 1024 * 1024
            field.set(null, expectSize)
        } catch (e: Exception) {
            Logger.e("SoniqueApplication", "CursorWindow reflection not supported on this Android version: ${e::class.simpleName}")
        }

        AppContext.apply {
            set(applicationContext)
        }
    }

    override fun onTerminate() {
        super.onTerminate()

        Logger.w("Terminate", "Checking")
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader
            .Builder(context)
            .components {
                add(com.sonique.app.image.HighResImageInterceptor())
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = {
                            OkHttpClient()
                        },
                    ),
                )
            }
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(CachePolicy.ENABLED)
            .diskCache(
                DiskCache
                    .Builder()
                    .directory(FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "image_cache")
                    .maxSizeBytes(512L * 1024 * 1024)
                    .build(),
            ).crossfade(true)
            .build()
}

