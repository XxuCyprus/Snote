package com.snote.app.data.repository

import android.util.Log
import com.snote.app.data.model.StudyRecord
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
class StudyTimeRepository @Inject constructor(
    private val jsonStorage: JsonStorage,
    private val appDataManager: AppDataManager
) {
    private val gson = Gson()
    private var records: MutableList<StudyRecord> = mutableListOf()
    private val mutex = Mutex()

    private val dataDir: File get() = appDataManager.dataDir
    private val recordFile: File get() = File(dataDir, "snote_study_time.json")

    // 文件指纹：上一次加载时的修改时间+大小。文件没变就直接沿用内存数据，
    // 避免页面每次回到前台都重新解析 JSON；文件不存在时不跳过（保证外部删除即时生效）。
    private var lastLoadedMtime = -1L
    private var lastLoadedLength = -1L

    // 注意：不做启动时阻塞加载（runBlocking 会卡主线程）。
    // ReaderViewModel/FocusStatsViewModel/MainViewModel 都在协程里显式调用 loadRecords()，
    // 且必须先加载再 addDuration，否则内存空列表会覆盖磁盘上的历史记录 —— 这一点不能删调用。

    private suspend fun ensureDataDir() {
        val dir = dataDir
        if (!dir.exists()) dir.mkdirs()
    }

    suspend fun loadRecords() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureDataDir()
            val exists = recordFile.exists()
            val mtime = if (exists) recordFile.lastModified() else -1L
            val length = if (exists) recordFile.length() else -1L
            val unchanged = exists && mtime == lastLoadedMtime && length == lastLoadedLength
            if (!unchanged) {
                records = if (exists) {
                    try {
                        val type = object : TypeToken<MutableList<StudyRecord>>() {}.type
                        gson.fromJson<MutableList<StudyRecord>>(recordFile.readText(), type) ?: mutableListOf()
                    } catch (e: Exception) {
                        Log.e("StudyTimeRepo", "解析失败: ${e.message}")
                        mutableListOf()
                    }
                } else {
                    mutableListOf()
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
            if (jsonStorage.writeTextAtomic(recordFile, gson.toJson(records))) {
                lastLoadedMtime = recordFile.lastModified()
                lastLoadedLength = recordFile.length()
            } else {
                Log.e("StudyTimeRepo", "保存失败")
            }
        } catch (e: Exception) {
            Log.e("StudyTimeRepo", "保存失败: ${e.message}", e)
        }
    }

    suspend fun addDuration(notebookId: String, date: String, seconds: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing = records.find { it.notebookId == notebookId && it.date == date }
            if (existing != null) {
                val idx = records.indexOf(existing)
                records[idx] = existing.copy(durationSeconds = existing.durationSeconds + seconds)
            } else {
                records.add(StudyRecord(notebookId = notebookId, date = date, durationSeconds = seconds))
            }
            saveLocked()
        }
    }

    fun getTodayRecords(): List<StudyRecord> {
        val today = java.time.LocalDate.now().toString()
        return records.filter { it.date == today }
    }

    fun getAllRecords(): List<StudyRecord> = records.toList()
}
