package com.muse.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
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
        val unlocks = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val pending = goAsync()
                graph.scheduleHost.onUnlock().invokeOnCompletion { pending.finish() }
            }
        }
        ContextCompat.registerReceiver(this, unlocks, IntentFilter(Intent.ACTION_USER_PRESENT).apply {
            addAction(Intent.ACTION_SCREEN_ON)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
        ).launch {
            graph.automation.checkProbe()
            graph.scheduleHost.resync()
        }
    }
}

interface TaskHost {
    fun enterTaskMode()
    fun exitTaskMode()
}
