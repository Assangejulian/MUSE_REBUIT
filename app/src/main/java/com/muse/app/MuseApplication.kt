package com.muse.app

import android.app.Application
import kotlinx.coroutines.launch

class MuseApplication : Application() {
    lateinit var graph: AppGraph
        private set
    var taskHost: TaskHost? = null

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::graph.isInitialized) graph.overlay.reposition()
    }

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        ).launch {
            graph.scheduleHost.resync()
        }
    }
}

interface TaskHost {
    fun enterTaskMode()
    fun exitTaskMode()
}
