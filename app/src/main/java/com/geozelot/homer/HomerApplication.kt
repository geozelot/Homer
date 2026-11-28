package com.geozelot.homer

import android.app.Application
import android.content.Context
import androidx.annotation.OptIn
import androidx.hilt.work.HiltWorkerFactory
import androidx.media3.common.util.Log as Media3Log
import androidx.media3.common.util.UnstableApi
import androidx.work.Configuration
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.geozelot.homer.data.update.UpdateCheckWorker
import com.geozelot.homer.ui.settings.AppLanguage
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

/**
 * Application entry point. [HiltAndroidApp] triggers Hilt's code generation and
 * establishes the application-level dependency container that the rest of Homer
 * builds on. Also supplies Coil's default (authenticated) [ImageLoader] so cover
 * images load from WebDAV, and WorkManager's Hilt-aware worker factory for the
 * download workers.
 */
@HiltAndroidApp
class HomerApplication : Application(), ImageLoaderFactory, Configuration.Provider {

    @Inject
    lateinit var imageLoader: ImageLoader

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    /**
     * Wrapped here as well as in the activity, so the chosen language reaches the strings that
     * workers and notifications build off the application context — not just the ones Compose
     * resolves. Below Android 13 only; above it the framework has already done it.
     */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(AppLanguage.wrap(base))
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        // Media3 writes a full stack trace with every playback error it logs, its own players' and
        // the throwaway ones the length pass reads files with alike. A server failing every request
        // turned each failed read into eighteen identical lines, and the diagnostics screen's window
        // held nothing else. The message stays — "Response code: 500" — and that is what matters.
        Media3Log.setLogStackTraces(false)
        // Enqueued unconditionally: the worker reads the opt-in preference itself and returns
        // immediately when it is off, so there is no schedule to keep in step with the setting.
        UpdateCheckWorker.schedule(this)
    }

    override fun newImageLoader(): ImageLoader = imageLoader
}
