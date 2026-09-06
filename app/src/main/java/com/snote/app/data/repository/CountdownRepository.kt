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

    // 文件指纹：上一次加载时的修改时间+大小。文件没变就直接沿用内存数据，
    // 避免页面每次回到前台都重新解析 JSON；文件不存在时不跳过（保证外部删除即时生效）。
    private var lastLoadedMtime = -1L
    private var lastLoadedLength = -1L

    // 注意：不做启动时阻塞加载（runBlocking 会卡主线程），
    // CountdownViewModel 在协程里显式调用 loadCountdowns()

    private suspend fun ensureDataDir() {
        val dir = dataDir
        if (!dir.exists()) dir.mkdirs()
    }

    suspend fun loadCountdowns() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureDataDir()
            val exists = countdownFile.exists()
            val mtime = if (exists) countdownFile.lastModified() else -1L
            val length = if (exists) countdownFile.length() else -1L
            val unchanged = exists && mtime == lastLoadedMtime && length == lastLoadedLength
            if (!unchanged) {
                items = if (exists) {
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
                lastLoadedMtime = mtime
                lastLoadedLength = length
            }
        }
    }

    /** 保存（调用方必须已持有 mutex）：原子写入 + 异常保护 */
    private suspend fun saveLocked() {
        try {
            ensureDataDir()
            if (jsonStorage.writeTextAtomic(countdownFile, gson.toJson(items))) {
                lastLoadedMtime = countdownFile.lastModified()
                lastLoadedLength = countdownFile.length()
            } else {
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
