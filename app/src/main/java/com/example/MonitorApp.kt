package com.example

import android.app.Application
import com.example.data.local.AppDatabase
import com.example.data.prefs.MonitorPreferences
import com.example.data.repository.MonitorRepository
import com.example.worker.DeltaSyncWorker
import com.example.worker.MonitorWorker
import com.example.worker.VideoNotificationHelper

class MonitorApp : Application() {
    lateinit var database: AppDatabase
        private set

    lateinit var preferences: MonitorPreferences
        private set

    lateinit var repository: MonitorRepository
        private set

    override fun onCreate() {
        super.onCreate()
        database = AppDatabase.getInstance(this)
        preferences = MonitorPreferences(this)
        val notificationHelper = VideoNotificationHelper(this)
        notificationHelper.ensureChannel()
        repository = MonitorRepository(
            context = this,
            database = database,
            preferences = preferences,
            notificationHelper = notificationHelper
        )
        MonitorWorker.schedule(this)
        DeltaSyncWorker.schedule(this)
    }
}
