package dev.cyclelab.app

import android.app.Application
import dev.cyclelab.app.data.RideStore

class CycleLabApp : Application() {
    lateinit var store: RideStore
        private set
    /** Imports and other long tasks: app-scoped so they survive the UI going away. */
    val tasks = AppTasks()

    override fun onCreate() {
        super.onCreate()
        store = RideStore(filesDir)
    }
}
