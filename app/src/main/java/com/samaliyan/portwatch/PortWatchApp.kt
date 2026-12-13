package com.samaliyan.portwatch

import android.app.Application

/** Loads saved state once per process, before any screen, service or receiver runs. */
class PortWatchApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        Notifier.ensureChannels(this)
        Updater.cleanup(this)
    }
}
