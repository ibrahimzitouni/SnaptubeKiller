package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.snapFetchDataStore by preferencesDataStore(name = "snapfetch_settings")

class SettingsStore(private val context: Context) {
    private object Keys {
        val USE_ARIA2C = booleanPreferencesKey("use_aria2c")
        val MAX_CONNECTIONS = intPreferencesKey("max_connections_per_download")
        val MAX_CONCURRENT = intPreferencesKey("max_concurrent_downloads")
        val YTDLP_VERSION = stringPreferencesKey("ytdlp_version")
    }

    val settingsFlow: Flow<AppSettings> = context.snapFetchDataStore.data.map { prefs ->
        AppSettings(
            useAria2c = prefs[Keys.USE_ARIA2C] ?: true,
            maxConnectionsPerDownload = (prefs[Keys.MAX_CONNECTIONS] ?: 8).coerceIn(1, 12),
            maxConcurrentDownloads = (prefs[Keys.MAX_CONCURRENT] ?: 2).coerceIn(1, 3),
            installedYtDlpVersion = prefs[Keys.YTDLP_VERSION] ?: "Unknown"
        )
    }

    suspend fun setUseAria2c(enabled: Boolean) {
        context.snapFetchDataStore.edit { prefs ->
            prefs[Keys.USE_ARIA2C] = enabled
        }
    }

    suspend fun setMaxConnectionsPerDownload(connections: Int) {
        context.snapFetchDataStore.edit { prefs ->
            prefs[Keys.MAX_CONNECTIONS] = connections.coerceIn(1, 12)
        }
    }

    suspend fun setMaxConcurrentDownloads(count: Int) {
        context.snapFetchDataStore.edit { prefs ->
            prefs[Keys.MAX_CONCURRENT] = count.coerceIn(1, 3)
        }
    }

    suspend fun setYtDlpVersion(version: String) {
        context.snapFetchDataStore.edit { prefs ->
            prefs[Keys.YTDLP_VERSION] = version
        }
    }
}
