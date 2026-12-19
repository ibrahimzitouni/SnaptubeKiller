package com.example.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class HistoryStore(private val context: Context) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val mutex = Mutex()
    private val historyFile = File(context.filesDir, "history.json")

    private val _items = MutableStateFlow<List<HistoryItem>>(emptyList())
    val items: StateFlow<List<HistoryItem>> = _items.asStateFlow()

    suspend fun load() {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (!historyFile.exists()) {
                    _items.value = emptyList()
                    return@withLock
                }
                val parsed = runCatching {
                    val content = historyFile.readText()
                    if (content.isBlank()) emptyList() else json.decodeFromString<List<HistoryItem>>(content)
                }.getOrDefault(emptyList())
                _items.value = parsed.sortedByDescending { it.completedAtMillis }
            }
        }
    }

    suspend fun addItem(item: HistoryItem) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val updated = listOf(item) + _items.value.filterNot { it.id == item.id }
                _items.value = updated
                persistLocked(updated)
            }
        }
    }

    suspend fun removeItem(id: String) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val updated = _items.value.filterNot { it.id == id }
                _items.value = updated
                persistLocked(updated)
            }
        }
    }

    private fun persistLocked(items: List<HistoryItem>) {
        runCatching {
            val tmpFile = File(context.filesDir, "history.json.tmp")
            tmpFile.writeText(json.encodeToString(items))
            if (!tmpFile.renameTo(historyFile)) {
                historyFile.writeText(json.encodeToString(items))
                tmpFile.delete()
            }
        }
    }
}
