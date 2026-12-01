package dev.cyclelab.app

import android.app.Application
import dev.cyclelab.app.data.RideStore

class CycleLabApp : Application() {
    lateinit var store: RideStore
        private set

    override fun onCreate() {
        super.onCreate()
        store = RideStore(filesDir)
    }
}
