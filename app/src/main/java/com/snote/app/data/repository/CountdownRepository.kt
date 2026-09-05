package com.snote.app.data.repository

import android.util.Log
import com.snote.app.data.model.CountdownItem
import com.snote.app.data.storage.AppDataManager
import com.snote.app.data.storage.JsonStorage
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CountdownRepository @Inject constructor(
    private val jsonStorage: JsonStorage,
    private val appDataManager: AppDataManager
) {
    private val gson = Gson()
    private var items: List<CountdownItem> = emptyList()
    private val mutex = Mutex()

    private val dataDir: File get() = appDataManager.dataDir
    private val countdownFile: File get() = File(dataDir, "snote_countdowns.json")

    init {
        kotlinx.coroutines.runBlocking {
            loadCountdowns()
        }
    }

    private suspend fun ensureDataDir() {
        val dir = dataDir
        if (!dir.exists()) dir.mkdirs()
    }

    suspend fun loadCountdowns() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureDataDir()
            items = if (countdownFile.exists()) {
                try {
                    val type = object : TypeToken<List<CountdownItem>>() {}.type
                    gson.fromJson<List<CountdownItem>>(countdownFile.readText(), type) ?: emptyList()
                } catch (e: Exception) {
                    Log.e("CountdownRepo", "解析失败: ${e.message}")
                    emptyList()
                }
            } else {
                emptyList()
            }
        }
    }

    /** 保存（调用方必须已持有 mutex）：原子写入 + 异常保护 */
    private suspend fun saveLocked() {
        try {
            ensureDataDir()
            if (!jsonStorage.writeTextAtomic(countdownFile, gson.toJson(items))) {
                Log.e("CountdownRepo", "保存失败")
            }
        } catch (e: Exception) {
            Log.e("CountdownRepo", "保存失败: ${e.message}", e)
        }
    }

    suspend fun addCountdown(title: String, targetDate: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val item = CountdownItem(title = title, targetDate = targetDate)
            items = items + item
            saveLocked()
            item
        }
    }

    suspend fun deleteCountdown(id: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            items = items.filterNot { it.id == id }
            saveLocked()
        }
    }

    suspend fun updateCountdown(id: String, newTitle: String, newTargetDate: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            items = items.map { if (it.id == id) it.copy(title = newTitle, targetDate = newTargetDate) else it }
            saveLocked()
        }
    }

    fun getCountdowns(): List<CountdownItem> = items

    data class CountdownWithDays(
        val item: CountdownItem,
        val daysRemaining: Long
    )

    fun getCountdownsWithDays(): List<CountdownWithDays> {
        val now = System.currentTimeMillis()
        val dayMs = 24 * 60 * 60 * 1000L
        return items.sortedBy { it.targetDate }.map { item ->
            val days = kotlin.math.ceil((item.targetDate - now).toDouble() / dayMs).toLong()
            CountdownWithDays(item, days)
        }
    }
}
