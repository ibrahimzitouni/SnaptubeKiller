package com.example

import android.app.Application
import com.example.data.HistoryStore
import com.example.data.SettingsStore
import com.example.engine.EngineInitState
import com.example.engine.YtDlpInitializer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SnapFetchApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var historyStore: HistoryStore
        private set

    lateinit var settingsStore: SettingsStore
        private set

    override fun onCreate() {
        super.onCreate()
        historyStore = HistoryStore(this)
        settingsStore = SettingsStore(this)

        appScope.launch {
            historyStore.load()
        }
        appScope.launch {
            val state = YtDlpInitializer.ensureInitialized(this@SnapFetchApp)
            if (state is EngineInitState.Ready && state.version.isNotBlank()) {
                settingsStore.setYtDlpVersion(state.version)
            }
        }
    }
}
