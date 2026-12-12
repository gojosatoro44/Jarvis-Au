package com.jarvis.assistant

import android.app.Application

class JarvisApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                getSharedPreferences("jarvis_crash", MODE_PRIVATE).edit()
                    .putString("last", android.util.Log.getStackTraceString(error).take(1800))
                    .commit()
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
