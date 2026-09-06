package com.snote.app.data.repository

import android.content.Context
import android.util.Log
import com.snote.app.data.model.ContentItem
import com.snote.app.data.model.ContentType
import com.snote.app.data.model.TodoBoard
import com.snote.app.data.storage.AppDataManager
import com.snote.app.data.storage.FileManager
import com.snote.app.data.storage.JsonStorage
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TodoRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val jsonStorage: JsonStorage,
    private val fileManager: FileManager,
    private val appDataManager: AppDataManager
) {
    private val gson = Gson()
    private var board = TodoBoard()
    private val mutex = Mutex()

    private val dataDir: File get() = appDataManager.dataDir
    private val todoFile: File get() = File(dataDir, "snote_todos.json")

    // 文件指纹：上一次加载时的修改时间+大小。文件没变就直接沿用内存数据，
    // 避免每个页面回到前台都完整解析一遍 JSON（页面切换卡顿的数据层来源之一）。
    // App 自己的保存总会更新指纹；文件不存在时不跳过（保证"删文件夹 = 删数据"即时生效）。
    private var lastLoadedMtime = -1L
    private var lastLoadedLength = -1L

    // 注意：不做启动时阻塞加载（runBlocking 会卡主线程），
    // 所有读取方（Main/TodoCenter/TodoContent ViewModel）在协程里显式调用 loadTodos()

    private suspend fun ensureDataDir() {
        val dir = dataDir
        if (!dir.exists()) dir.mkdirs()
    }

    fun getDataDirPath(): String = appDataManager.getDataDirPath()

    // 孤儿清理只在进程启动后的首次加载执行一次。
    // 页面停留期间磁盘上可能存在"尚未登记"的临时文件（录音中/刚编辑完还没写完
    // 伴生 JSON 的图片），运行中反复清理会把它们误当孤儿删掉，所以绝不能在
    // 每次回前台时都清理 —— 启动时进程内不存在任何临时文件，此时清理才安全。
    private var hasCleanedOrphansThisSession = false

    suspend fun loadTodos() = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureDataDir()
            val exists = todoFile.exists()
            val mtime = if (exists) todoFile.lastModified() else -1L
            val length = if (exists) todoFile.length() else -1L
            val unchanged = exists && mtime == lastLoadedMtime && length == lastLoadedLength
            if (!unchanged) {
                board = if (exists) {
                    try {
                        val type = object : TypeToken<TodoBoard>() {}.type
                        gson.fromJson<TodoBoard>(todoFile.readText(), type) ?: TodoBoard()
                    } catch (_: Exception) {
                        TodoBoard()
                    }
                } else {
                    TodoBoard()
                }
                lastLoadedMtime = mtime
                lastLoadedLength = length
            }
            // 启动时清理孤儿文件（旧编辑版、伴生文件等），本会话内不再重复执行
            if (!hasCleanedOrphansThisSession) {
                hasCleanedOrphansThisSession = true
                cleanOrphanFiles()
            }
        }
    }

    /**
     * 清理所有没有被 ContentItem 引用的冗余文件。
     * 保护机制：直接引用的文件、从 .doodles.json 提取的原始图片、伴生文件。
     */
    private fun cleanOrphanFiles() {
        val referencedPaths = (board.unfinished + board.finished)
            .filter { it.type != ContentType.TEXT }
            .map { it.content }
            .toSet()

        // 收集应保护的文件名（直接引用 + 从 .doodles.json 提取的原始图片名）
        val protectedNames = referencedPaths.map { File(it).name }.toMutableSet()
        for (refPath in referencedPaths) {
            val doodlesFile = File(dataDir, "$refPath.doodles.json")
            if (!doodlesFile.exists()) continue
            try {
                val json = org.json.JSONObject(doodlesFile.readText())
                val originalPath = json.optString("originalPath", "")
                if (originalPath.isNotEmpty()) {
                    protectedNames.add(File(originalPath).name)
                }
            } catch (_: Exception) {}
        }

        for (subDir in listOf("images", "audio", "videos", "files")) {
            val dir = File(dataDir, "todos/$subDir")
            if (!dir.exists() || !dir.isDirectory) continue
            // 双保险：跳过 5 分钟内新出现的文件，杜绝任何时机误删录音/编辑临时文件
            val recentDeadline = System.currentTimeMillis() - 5 * 60_000L
            dir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                if (file.lastModified() > recentDeadline) return@forEach
                val name = file.name
                // 保护层1：直接引用的文件
                if ("todos/$subDir/$name" in referencedPaths) return@forEach
                // 保护层2：原始图片文件
                if (name in protectedNames) return@forEach
                // 保护层3：伴生文件（.doodles.json, .strokes, .base, _clean.jpg）
                if (protectedNames.any { fn -> name.startsWith(fn) }) return@forEach
                file.delete()
            }
        }
    }

    /** 保存（调用方必须已持有 mutex）：原子写入，崩溃不会产生半截 JSON */
    private suspend fun saveLocked() {
        try {
            ensureDataDir()
            if (jsonStorage.writeTextAtomic(todoFile, gson.toJson(board))) {
                // 写入成功后把指纹刷新为刚落盘的状态，下一次加载无需重新解析
                lastLoadedMtime = todoFile.lastModified()
                lastLoadedLength = todoFile.length()
            } else {
                Log.e("TodoRepo", "保存失败")
            }
        } catch (e: Exception) {
            Log.e("TodoRepo", "保存失败: ${e.message}", e)
            // 保存失败时不修改内存数据
        }
    }

    fun getBoard(): TodoBoard = board

    suspend fun addTodoItem(section: String, item: ContentItem) = withContext(Dispatchers.IO) {
        mutex.withLock {
            board = when (section) {
                "unfinished" -> board.copy(unfinished = board.unfinished + item)
                "finished" -> board.copy(finished = board.finished + item)
                else -> board
            }
            saveLocked()
        }
    }

    // 新增类方法总是加入"未完成"区（完成区没有新增入口，标记完成走 markItemDone）

    suspend fun addImageContent(uri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, uri, dataDir, "todos", "IMAGE")
                ?: return@withLock null
            val item = ContentItem(type = ContentType.IMAGE, content = relativePath, order = board.unfinished.size)
            board = board.copy(unfinished = board.unfinished + item)
            saveLocked()
            item
        }
    }

    suspend fun addVideoContent(uri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, uri, dataDir, "todos", "VIDEO")
                ?: return@withLock null
            val item = ContentItem(type = ContentType.VIDEO, content = relativePath, order = board.unfinished.size)
            board = board.copy(unfinished = board.unfinished + item)
            saveLocked()
            item
        }
    }

    suspend fun addAudioContent(uri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, uri, dataDir, "todos", "AUDIO")
                ?: return@withLock null
            val item = ContentItem(type = ContentType.AUDIO, content = relativePath, order = board.unfinished.size)
            board = board.copy(unfinished = board.unfinished + item)
            saveLocked()
            item
        }
    }

    suspend fun addFileContent(uri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, uri, dataDir, "todos", "FILE")
                ?: return@withLock null
            val item = ContentItem(type = ContentType.FILE, content = relativePath, order = board.unfinished.size)
            board = board.copy(unfinished = board.unfinished + item)
            saveLocked()
            item
        }
    }

    suspend fun addTextContent(text: String): ContentItem? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val item = ContentItem(type = ContentType.TEXT, content = text, order = board.unfinished.size)
            board = board.copy(unfinished = board.unfinished + item)
            saveLocked()
            item
        }
    }

    suspend fun updateTextContent(itemId: String, newContent: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            board = board.copy(
                unfinished = board.unfinished.map { if (it.id == itemId) it.copy(content = newContent) else it },
                finished = board.finished.map { if (it.id == itemId) it.copy(content = newContent) else it }
            )
            saveLocked()
        }
    }

    suspend fun markItemDone(itemId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val item = board.unfinished.find { it.id == itemId } ?: return@withLock
            board = board.copy(
                unfinished = board.unfinished.filterNot { it.id == itemId },
                finished = board.finished + item.copy(order = board.finished.size)
            )
            saveLocked()
        }
    }

    suspend fun undoComplete(itemId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val item = board.finished.find { it.id == itemId } ?: return@withLock
            board = board.copy(
                finished = board.finished.filterNot { it.id == itemId },
                unfinished = board.unfinished + item.copy(order = board.unfinished.size)
            )
            saveLocked()
        }
    }

    suspend fun deleteTodoItem(itemId: String) = withContext(Dispatchers.IO) {
        val item: ContentItem? = mutex.withLock {
            val found = board.unfinished.find { it.id == itemId }
                ?: board.finished.find { it.id == itemId }
            if (found != null) {
                board = board.copy(
                    unfinished = board.unfinished.filterNot { it.id == itemId },
                    finished = board.finished.filterNot { it.id == itemId }
                )
                saveLocked()
            }
            found
        }
        // 保存成功后清理文件（先存JSON，后删文件，保证数据安全）
        if (item != null && item.type != ContentType.TEXT) {
            fileManager.deleteFile(dataDir, item.content)
        }
    }

    suspend fun updateImageContent(itemId: String, newPath: String) = withContext(Dispatchers.IO) {
        val oldItem = board.unfinished.find { it.id == itemId }
            ?: board.finished.find { it.id == itemId }

        mutex.withLock {
            board = board.copy(
                unfinished = board.unfinished.map { if (it.id == itemId) it.copy(content = newPath) else it },
                finished = board.finished.map { if (it.id == itemId) it.copy(content = newPath) else it }
            )
            saveLocked()
        }

        // 清理旧文件。注意：旧编辑版文件此刻不能立即删！界面上那张卡片可能
        // 还绑定着旧路径（刷新晚一拍），立即删除会让"再点编辑"拿到已删除的
        // 文件，编辑器瞬间闪退（表现为按钮像坏的）。旧文件已不被 JSON 引用，
        // 统一交给启动时的 cleanOrphanFiles 回收。
        val oldPath = oldItem?.content
        if (oldPath != null && oldPath != newPath) {
            val oldFile = File(dataDir, oldPath)
            val isOriginal = !oldFile.name.startsWith("edited_")
            if (!isOriginal) {
                File(dataDir, "$oldPath.strokes").let { if (it.exists()) it.delete() }
                File(dataDir, "$oldPath.base").let { if (it.exists()) it.delete() }
            } else {
                File(dataDir, "$oldPath.strokes").let { if (it.exists()) it.delete() }
                File(dataDir, "$oldPath.base").let { if (it.exists()) it.delete() }
            }
        }
    }

    suspend fun swapTodoItems(itemId1: String, itemId2: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Try to find items in unfinished
            val idx1_u = board.unfinished.indexOfFirst { it.id == itemId1 }
            val idx2_u = board.unfinished.indexOfFirst { it.id == itemId2 }
            if (idx1_u >= 0 && idx2_u >= 0) {
                val item1 = board.unfinished[idx1_u]
                val item2 = board.unfinished[idx2_u]
                val swapped = board.unfinished.toMutableList().also {
                    it[idx1_u] = item2.copy(order = item1.order)
                    it[idx2_u] = item1.copy(order = item2.order)
                }.toList()
                board = board.copy(unfinished = swapped)
                saveLocked()
            }
            // Try to find items in finished
            val idx1_f = board.finished.indexOfFirst { it.id == itemId1 }
            val idx2_f = board.finished.indexOfFirst { it.id == itemId2 }
            if (idx1_f >= 0 && idx2_f >= 0) {
                val item1 = board.finished[idx1_f]
                val item2 = board.finished[idx2_f]
                val swapped = board.finished.toMutableList().also {
                    it[idx1_f] = item2.copy(order = item1.order)
                    it[idx2_f] = item1.copy(order = item2.order)
                }.toList()
                board = board.copy(finished = swapped)
                saveLocked()
            }
        }
    }

    suspend fun renameTodoItem(itemId: String, newName: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val item = board.unfinished.find { it.id == itemId }
                ?: board.finished.find { it.id == itemId }
                ?: return@withLock

            if (item.type != ContentType.VIDEO && item.type != ContentType.AUDIO && item.type != ContentType.FILE)
                return@withLock

            val oldFile = File(dataDir, item.content)
            if (!oldFile.exists()) return@withLock

            val parentDir = oldFile.parentFile ?: return@withLock
            val extension = oldFile.extension
            val extWithDot = if (extension.isNotEmpty()) ".$extension" else ""
            val sanitized = newName.replace(Regex("""[/\\:*?"<>|]"""), "_").trim()
            if (sanitized.isEmpty()) return@withLock

            var newFile = File(parentDir, "$sanitized$extWithDot")
            if (newFile.exists() && newFile.absolutePath != oldFile.absolutePath) {
                var counter = 1
                while (true) {
                    newFile = File(parentDir, "$sanitized($counter)$extWithDot")
                    if (!newFile.exists()) break
                    counter++
                }
            }

            oldFile.renameTo(newFile)
            val newRelativePath = newFile.absolutePath.removePrefix("${dataDir.absolutePath}/")
            val updated = item.copy(content = newRelativePath)

            board = board.copy(
                unfinished = board.unfinished.map { if (it.id == itemId) updated else it },
                finished = board.finished.map { if (it.id == itemId) updated else it }
            )
            saveLocked()
        }
    }
}
