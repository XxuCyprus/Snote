package com.snote.app.data.repository

import android.content.Context
import android.util.Log
import com.snote.app.data.model.*
import com.snote.app.data.storage.AppDataManager
import com.snote.app.data.storage.FileManager
import com.snote.app.data.storage.JsonStorage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DataRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val jsonStorage: JsonStorage,
    private val fileManager: FileManager,
    private val appDataManager: AppDataManager
) {
    private val TAG = "SnoteRepo"
    private var data = SnoteData()
    private val dataDir: File get() = appDataManager.dataDir
    private val dataFileName = "snote_data.json"

    // 保护 data 变量的并发访问：所有读改写操作必须在锁内完成
    private val dataMutex = Mutex()

    // 文件指纹：上一次加载时的修改时间+大小。文件没变就直接沿用内存数据，
    // 避免每次进出页面都完整解析一遍 JSON（这是页面切换卡顿的主要数据层来源）。
    // App 自己的保存总会更新指纹，外部修改/删除文件夹依然能即时感知。
    private var lastLoadedMtime = -1L
    private var lastLoadedLength = -1L

    fun hasFullStorageAccess(): Boolean = appDataManager.hasFullStorageAccess()

    /**
     * 与磁盘同步（内存数据以磁盘为唯一事实来源）。
     *  - 文件存在且指纹没变 → 直接沿用内存数据，跳过解析
     *  - 文件存在且指纹变了（外部修改）→ 重新加载
     *  - 文件不存在（用户在外部删除了 Documents/Snote/）→ 内存数据清空
     * 在 Home 页每次回到前台时调用，保证"删文件夹 = 删数据"。
     */
    suspend fun initializeDataDir() = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            if (!dataDir.exists()) dataDir.mkdirs()
            val dataFile = File(dataDir, dataFileName)
            if (!dataFile.exists()) {
                if (lastLoadedMtime != -1L || data.notebooks.isNotEmpty()) {
                    Log.d(TAG, "数据文件不存在，内存数据清空")
                }
                data = SnoteData()
                lastLoadedMtime = -1L
                lastLoadedLength = -1L
                return@withLock
            }
            val mtime = dataFile.lastModified()
            val length = dataFile.length()
            if (mtime == lastLoadedMtime && length == lastLoadedLength) return@withLock
            data = jsonStorage.loadData(dataDir, dataFileName)
            lastLoadedMtime = mtime
            lastLoadedLength = length
            Log.d(TAG, "数据目录: ${dataDir.absolutePath}, 笔记本数: ${data.notebooks.size}")
        }
    }

    /**
     * 扫描文件系统所有目录，恢复 JSON 中丢失或内容为空的笔记本。
     * 只在以下情况触发恢复：
     * 1. JSON 中没有该笔记本（全新恢复）
     * 2. JSON 中有该笔记本但完全没有章节结构（空笔记本）
     *
     * 重要：如果笔记本有任何章节（不管有没有内容），都不会触发恢复，
     * 以保护用户的章节标题和多级目录结构。
     *
     * @return 恢复/补全的笔记本数量
     */
    suspend fun scanAndRecoverOrphanedData(): Int = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val existingNotebooks = data.notebooks.toMutableList()
            var recoveredCount = 0

            // 扫描 dataDir 所有子目录（跳过 covers 和 todos）
            val allDirs = (dataDir.listFiles() ?: emptyArray()).filter {
                it.isDirectory && it.name != "covers" && it.name != "todos"
            }

            for (dir in allDirs) {
                val notebookId = dir.name
                val items = mutableListOf<ContentItem>()
                scanMediaDir(dir, "images", ContentType.IMAGE, items)
                scanMediaDir(dir, "videos", ContentType.VIDEO, items)
                scanMediaDir(dir, "audio", ContentType.AUDIO, items)
                scanMediaDir(dir, "files", ContentType.FILE, items)

                if (items.isEmpty()) continue

                val existingNotebook = existingNotebooks.find { it.id == notebookId }
                if (existingNotebook != null) {
                    // 关键保护：只要有任何章节结构，就不触发恢复
                    if (existingNotebook.chapters.isNotEmpty()) continue

                    val chapter = Chapter(
                        title = "已恢复内容", level = 1, order = 0,
                        items = items.mapIndexed { idx, item -> item.copy(order = idx) }
                    )
                    val idx = existingNotebooks.indexOfFirst { it.id == notebookId }
                    if (idx >= 0) existingNotebooks[idx] = existingNotebook.copy(chapters = listOf(chapter))
                    recoveredCount++
                } else {
                    val chapter = Chapter(
                        title = "已恢复内容", level = 1, order = 0,
                        items = items.mapIndexed { idx, item -> item.copy(order = idx) }
                    )
                    existingNotebooks.add(
                        Notebook(
                            id = notebookId,
                            title = "已恢复笔记本 ($notebookId)",
                            description = "从文件系统恢复，原标题已丢失",
                            chapters = listOf(chapter)
                        )
                    )
                    recoveredCount++
                }
            }

            if (recoveredCount == 0) return@withLock 0

            data = data.copy(notebooks = existingNotebooks)
            saveLocked()
            Log.d(TAG, "恢复完成, 总笔记本数: ${existingNotebooks.size}")
            recoveredCount
        }
    }

    /**
     * 扫描指定媒体目录，将文件转为 ContentItem。
     * 对于图片，正确匹配原图和编辑版本：
     * - 每个原图只对应一个最新编辑版
     * - 编辑版文件名格式: edited_{时间戳/UUID}.jpg
     */
    private fun scanMediaDir(
        notebookDir: File, subDirName: String, type: ContentType, items: MutableList<ContentItem>
    ) {
        val subDir = File(notebookDir, subDirName)
        if (!subDir.exists() || !subDir.isDirectory) return

        val files = subDir.listFiles()?.filter { it.isFile } ?: return

        if (type == ContentType.IMAGE) {
            val originals = files.filter {
                !it.name.startsWith("edited_") &&
                    !it.name.endsWith("_clean.jpg") &&
                    !it.name.endsWith(".doodles.json") &&
                    !it.name.endsWith(".strokes") &&
                    !it.name.endsWith(".base")
            }

            val allEdits = files.filter {
                it.name.startsWith("edited_") && it.name.endsWith(".jpg")
            }.sortedByDescending { it.lastModified() }

            for (orig in originals) {
                val origBaseName = orig.nameWithoutExtension
                val matchingEdits = allEdits.filter { edit ->
                    edit.nameWithoutExtension.contains(origBaseName)
                }

                val bestFile = if (matchingEdits.isNotEmpty()) matchingEdits.first() else orig

                val relativePath = bestFile.absolutePath.removePrefix("${dataDir.absolutePath}/")
                items.add(ContentItem(type = type, content = relativePath, order = items.size))
            }
        } else {
            for (file in files.sortedBy { it.lastModified() }) {
                val relativePath = file.absolutePath.removePrefix("${dataDir.absolutePath}/")
                items.add(ContentItem(type = type, content = relativePath, order = items.size))
            }
        }
    }

    /**
     * 获取数据目录路径（用于设置页面显示）
     */
    fun getDataDirPath(): String = appDataManager.getDataDirPath()

    // ==================== 辅助方法：copy-on-write 树操作 ====================

    /** 对指定 ID 的笔记本应用 transform */
    private fun withNotebook(notebookId: String, transform: (Notebook) -> Notebook) {
        data = data.copy(
            notebooks = data.notebooks.map { nb ->
                if (nb.id == notebookId) transform(nb) else nb
            }
        )
    }

    /** 在 Notebook 的章节树中递归查找并更新指定章节 */
    private fun Notebook.withChapter(targetId: String, transform: (Chapter) -> Chapter): Notebook {
        return copy(chapters = updateChapterRecursive(chapters, targetId, transform))
    }

    /** 递归在章节列表中查找指定 ID 并应用 transform */
    private fun updateChapterRecursive(
        chapters: List<Chapter>,
        targetId: String,
        transform: (Chapter) -> Chapter
    ): List<Chapter> {
        return chapters.map { ch ->
            if (ch.id == targetId) transform(ch)
            else ch.copy(children = updateChapterRecursive(ch.children, targetId, transform))
        }
    }

    /** 从章节列表中递归删除指定 ID 的章节，返回新列表 */
    private fun removeChapterFromList(chapters: List<Chapter>, chapterId: String): List<Chapter> {
        return chapters.filterNot { it.id == chapterId }
            .map { ch -> ch.copy(children = removeChapterFromList(ch.children, chapterId)) }
    }

    /**
     * 在章节列表中查找章节（递归搜索）
     */
    private fun findChapter(chapters: List<Chapter>, chapterId: String): Chapter? {
        for (chapter in chapters) {
            if (chapter.id == chapterId) return chapter
            val found = findChapter(chapter.children, chapterId)
            if (found != null) return found
        }
        return null
    }

    /** 在指定笔记本中查找章节 */
    fun findChapterInNotebook(notebookId: String, chapterId: String): Chapter? {
        val notebook = data.notebooks.find { it.id == notebookId } ?: return null
        return findChapter(notebook.chapters, chapterId)
    }

    /** 查找某章节的父章节（不包含顶层无父章节的情况） */
    private fun findParent(chapters: List<Chapter>, childId: String): Chapter? {
        for (chapter in chapters) {
            if (chapter.children.any { it.id == childId }) return chapter
            val found = findParent(chapter.children, childId)
            if (found != null) return found
        }
        return null
    }

    /** 删除章节关联的所有文件 */
    private fun deleteChapterFiles(chapter: Chapter) {
        for (item in chapter.items) {
            if (item.type != ContentType.TEXT) {
                fileManager.deleteFile(dataDir, item.content)
            }
        }
        for (child in chapter.children) {
            deleteChapterFiles(child)
        }
    }

    /** 保存数据到文件（调用方必须已持有 dataMutex） */
    private suspend fun saveLocked() = withContext(Dispatchers.IO) {
        if (jsonStorage.saveData(dataDir, data, dataFileName)) {
            // 写入成功后把指纹刷新为刚落盘的状态，下一次加载无需重新解析
            val f = File(dataDir, dataFileName)
            lastLoadedMtime = f.lastModified()
            lastLoadedLength = f.length()
        } else {
            Log.e(TAG, "保存失败！数据可能丢失")
        }
    }

    // ==================== 笔记本操作 ====================

    fun getAllNotebooks(): List<Notebook> = data.notebooks

    fun getNotebookById(id: String): Notebook? {
        return data.notebooks.find { it.id == id }
    }

    suspend fun createNotebook(title: String, description: String = ""): Notebook? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = Notebook(title = title, description = description)
            data = data.copy(notebooks = data.notebooks + notebook)
            val notebookDir = File(dataDir, notebook.id)
            if (!notebookDir.exists()) notebookDir.mkdirs()
            saveLocked()
            notebook
        }
    }

    suspend fun updateNotebook(notebook: Notebook) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            withNotebook(notebook.id) { notebook }
            saveLocked()
        }
    }

    suspend fun deleteNotebook(notebookId: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            data = data.copy(notebooks = data.notebooks.filterNot { it.id == notebookId })
            fileManager.deleteNotebookFiles(dataDir, notebookId)
            saveLocked()
        }
    }

    // ==================== 章节操作 ====================

    suspend fun addChapter(notebookId: String, title: String): Chapter? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = data.notebooks.find { it.id == notebookId } ?: return@withLock null
            val chapter = Chapter(title = title, level = 1, order = notebook.chapters.size)
            withNotebook(notebookId) { nb -> nb.copy(chapters = nb.chapters + chapter) }
            saveLocked()
            chapter
        }
    }

    suspend fun addChildChapter(notebookId: String, parentChapterId: String, title: String): Chapter? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = data.notebooks.find { it.id == notebookId } ?: return@withLock null
            val parentChapter = findChapter(notebook.chapters, parentChapterId) ?: return@withLock null

            if (parentChapter.level >= 6) return@withLock null

            val child = Chapter(
                title = title,
                level = parentChapter.level + 1,
                order = parentChapter.children.size
            )
            withNotebook(notebookId) { nb ->
                nb.withChapter(parentChapterId) { ch ->
                    ch.copy(children = ch.children + child)
                }
            }
            saveLocked()
            child
        }
    }

    suspend fun updateChapter(notebookId: String, chapter: Chapter) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = data.notebooks.find { it.id == notebookId } ?: return@withLock
            val existing = findChapter(notebook.chapters, chapter.id) ?: return@withLock
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapter.id) { ch ->
                    chapter.copy(children = ch.children, items = ch.items)
                }
            }
            saveLocked()
        }
    }

    suspend fun deleteChapter(notebookId: String, chapterId: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = data.notebooks.find { it.id == notebookId } ?: return@withLock
            val chapter = findChapter(notebook.chapters, chapterId)
            if (chapter != null) {
                deleteChapterFiles(chapter)
            }
            withNotebook(notebookId) { nb ->
                nb.copy(chapters = removeChapterFromList(nb.chapters, chapterId))
            }
            saveLocked()
        }
    }

    // ==================== 内容条目操作 ====================

    suspend fun addTextContent(notebookId: String, chapterId: String, text: String): ContentItem? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock null
            val item = ContentItem(type = ContentType.TEXT, content = text, order = chapter.items.size)
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = ch.items + item) }
            }
            saveLocked()
            item
        }
    }

    suspend fun addImageContent(notebookId: String, chapterId: String, imageUri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, imageUri, dataDir, notebookId, "IMAGE")
                ?: return@withLock null

            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock null
            val item = ContentItem(type = ContentType.IMAGE, content = relativePath, order = chapter.items.size)
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = ch.items + item) }
            }
            saveLocked()
            item
        }
    }

    suspend fun addVideoContent(notebookId: String, chapterId: String, videoUri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, videoUri, dataDir, notebookId, "VIDEO")
                ?: return@withLock null

            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock null
            val item = ContentItem(type = ContentType.VIDEO, content = relativePath, order = chapter.items.size)
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = ch.items + item) }
            }
            saveLocked()
            item
        }
    }

    suspend fun addAudioContent(notebookId: String, chapterId: String, audioUri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, audioUri, dataDir, notebookId, "AUDIO")
                ?: return@withLock null

            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock null
            val item = ContentItem(type = ContentType.AUDIO, content = relativePath, order = chapter.items.size)
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = ch.items + item) }
            }
            saveLocked()
            item
        }
    }

    /**
     * 添加音频内容（从现有文件路径，不复制）—— App 内录音保存时使用
     */
    suspend fun addAudioContentFromFile(
        notebookId: String,
        chapterId: String,
        relativePath: String
    ): ContentItem? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock null
            val item = ContentItem(type = ContentType.AUDIO, content = relativePath, order = chapter.items.size)
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = ch.items + item) }
            }
            saveLocked()
            item
        }
    }

    suspend fun addFileContent(notebookId: String, chapterId: String, fileUri: android.net.Uri): ContentItem? = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val relativePath = fileManager.copyFileToNotebook(context, fileUri, dataDir, notebookId, "FILE")
                ?: return@withLock null

            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock null
            val item = ContentItem(type = ContentType.FILE, content = relativePath, order = chapter.items.size)
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = ch.items + item) }
            }
            saveLocked()
            item
        }
    }

    /**
     * 删除内容条目。
     *
     * 对图片条目：内容文件可能是涂鸦编辑版（edited_*.jpg），其 .doodles.json
     * 中记录了它对应的原图路径（originalPath）。原图只属于本条目的编辑链，
     * 因此随条目一并删除 —— 只删这一个原图，绝不扫射同目录的其他图片。
     */
    suspend fun deleteContentItem(notebookId: String, chapterId: String, itemId: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock
            val item = chapter.items.find { it.id == itemId } ?: return@withLock

            if (item.type != ContentType.TEXT) {
                // 1. 从伴生 JSON 中读取本条目对应的原图路径
                var originalPath = ""
                val jsonFile = File(dataDir, "${item.content}.doodles.json")
                if (jsonFile.exists()) {
                    try {
                        originalPath = org.json.JSONObject(jsonFile.readText())
                            .optString("originalPath", "")
                    } catch (_: Exception) {
                    }
                }

                // 2. 删除内容文件及其所有伴生文件
                fileManager.deleteFile(dataDir, item.content)

                // 3. 删除本条目对应的原图（不属于其他条目，跟随条目一起删除）
                if (originalPath.isNotEmpty() && originalPath != item.content) {
                    fileManager.deleteFile(dataDir, originalPath)
                }
            }

            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch ->
                    ch.copy(items = ch.items.filterNot { it.id == itemId })
                }
            }
            saveLocked()
        }
    }

    suspend fun updateTextContent(notebookId: String, chapterId: String, itemId: String, newText: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock
            val idx = chapter.items.indexOfFirst { it.id == itemId }
            if (idx >= 0) {
                withNotebook(notebookId) { nb ->
                    nb.withChapter(chapterId) { ch ->
                        ch.copy(items = ch.items.map { if (it.id == itemId) it.copy(content = newText) else it })
                    }
                }
                saveLocked()
            }
        }
    }

    /**
     * 更新图片内容路径（图片编辑后覆盖）
     */
    suspend fun updateImageContentPath(notebookId: String, chapterId: String, itemId: String, newPath: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock
            val idx = chapter.items.indexOfFirst { it.id == itemId }
            if (idx >= 0) {
                val oldPath = chapter.items[idx].content
                withNotebook(notebookId) { nb ->
                    nb.withChapter(chapterId) { ch ->
                        ch.copy(items = ch.items.map { if (it.id == itemId) it.copy(content = newPath) else it })
                    }
                }
                saveLocked()
                // 删除旧的编辑文件和伴生文件（如果路径不同）
                if (oldPath != newPath) {
                    val oldFile = File(dataDir, oldPath)
                    val isOriginal = !oldFile.name.startsWith("edited_")
                    if (!isOriginal) {
                        // 旧的编辑文件可以删除（原图保留不动）
                        fileManager.deleteFile(dataDir, oldPath)
                    } else {
                        // 原图只清理伴生文件
                        File(dataDir, "$oldPath.base").let { if (it.exists()) it.delete() }
                        File(dataDir, "$oldPath.strokes").let { if (it.exists()) it.delete() }
                    }
                }
            }
        }
    }

    /**
     * 重命名 VIDEO / AUDIO / FILE 内容条目（重命名磁盘文件 + 更新路径）
     */
    suspend fun renameContentFile(
        notebookId: String, chapterId: String, itemId: String, newName: String
    ) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock
            val item = chapter.items.find { it.id == itemId } ?: return@withLock

            if (item.type != ContentType.VIDEO && item.type != ContentType.AUDIO && item.type != ContentType.FILE) return@withLock

            val oldRelativePath = item.content
            val oldFile = File(dataDir, oldRelativePath)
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

            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch ->
                    ch.copy(items = ch.items.map {
                        if (it.id == itemId) it.copy(content = newRelativePath) else it
                    })
                }
            }
            saveLocked()
        }
    }

    /**
     * 切换内容条目标记
     */
    suspend fun toggleContentMarked(notebookId: String, chapterId: String, itemId: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock
            val idx = chapter.items.indexOfFirst { it.id == itemId }
            if (idx >= 0) {
                withNotebook(notebookId) { nb ->
                    nb.withChapter(chapterId) { ch ->
                        ch.copy(items = ch.items.map {
                            if (it.id == itemId) it.copy(isMarked = !it.isMarked) else it
                        })
                    }
                }
                saveLocked()
            }
        }
    }

    /**
     * 切换章节标记
     */
    suspend fun toggleChapterMarked(notebookId: String, chapterId: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = data.notebooks.find { it.id == notebookId } ?: return@withLock
            val chapter = findChapter(notebook.chapters, chapterId) ?: return@withLock
            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(isMarked = !ch.isMarked) }
            }
            saveLocked()
        }
    }

    /**
     * 获取文件的绝对路径
     */
    fun getAbsolutePath(relativePath: String): File {
        return appDataManager.getAbsolutePath(relativePath)
    }

    /**
     * 获取笔记本文件目录
     */
    fun getNotebookDir(notebookId: String): File {
        return File(dataDir, notebookId)
    }

    // ==================== 章节排序 ====================

    /**
     * 交换两个同级章节的顺序
     */
    suspend fun swapChapters(notebookId: String, chapterId1: String, chapterId2: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val notebook = data.notebooks.find { it.id == notebookId } ?: return@withLock
            val parent1 = findParent(notebook.chapters, chapterId1)
            val parent2 = findParent(notebook.chapters, chapterId2)

            val targetParentId: String? = if (parent1 != null && parent1 == parent2) parent1.id
            else if (parent1 == null && parent2 == null) null
            else return@withLock  // 不是同级节点

            val siblingList = if (targetParentId != null) {
                findChapter(notebook.chapters, targetParentId)!!.children
            } else {
                notebook.chapters
            }
            val idx1 = siblingList.indexOfFirst { it.id == chapterId1 }
            val idx2 = siblingList.indexOfFirst { it.id == chapterId2 }
            if (idx1 < 0 || idx2 < 0) return@withLock

            val ch1 = siblingList[idx1]
            val ch2 = siblingList[idx2]
            val switched = siblingList.toMutableList().also {
                it[idx1] = ch2.copy(order = ch1.order)
                it[idx2] = ch1.copy(order = ch2.order)
            }.toList()

            if (targetParentId != null) {
                withNotebook(notebookId) { nb ->
                    nb.withChapter(targetParentId) { ch -> ch.copy(children = switched) }
                }
            } else {
                withNotebook(notebookId) { nb -> nb.copy(chapters = switched) }
            }
            saveLocked()
        }
    }

    // ==================== 内容排序 ====================

    /**
     * 交换两个内容条目的顺序
     */
    suspend fun swapContentItems(notebookId: String, chapterId: String, itemId1: String, itemId2: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            val chapter = findChapterInNotebook(notebookId, chapterId) ?: return@withLock
            val idx1 = chapter.items.indexOfFirst { it.id == itemId1 }
            val idx2 = chapter.items.indexOfFirst { it.id == itemId2 }
            if (idx1 < 0 || idx2 < 0) return@withLock

            val item1 = chapter.items[idx1]
            val item2 = chapter.items[idx2]
            val swapped = chapter.items.toMutableList().also {
                it[idx1] = item2.copy(order = item1.order)
                it[idx2] = item1.copy(order = item2.order)
            }.toList()

            withNotebook(notebookId) { nb ->
                nb.withChapter(chapterId) { ch -> ch.copy(items = swapped) }
            }
            saveLocked()
        }
    }

    // ==================== 阅读位置跟踪 ====================

    /**
     * 更新笔记本的上次阅读章节
     */
    suspend fun updateLastReadChapterId(notebookId: String, chapterId: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            withNotebook(notebookId) { nb -> nb.copy(lastReadChapterId = chapterId) }
            saveLocked()
        }
    }

    // ==================== 编辑笔记本 ====================

    suspend fun updateNotebookInfo(notebookId: String, title: String, description: String) = withContext(Dispatchers.IO) {
        dataMutex.withLock {
            withNotebook(notebookId) { nb -> nb.copy(title = title, description = description) }
            saveLocked()
        }
    }

    // ==================== 搜索功能 ====================

    /**
     * 搜索结果数据类
     */
    data class SearchResult(
        val notebookId: String,
        val notebookTitle: String,
        val chapterId: String,
        val chapterTitle: String,
        val matchedText: String,
        val matchType: String,
        val ancestorPath: String = ""
    )

    /**
     * 全局搜索
     */
    fun search(query: String): List<SearchResult> {
        if (query.isBlank()) return emptyList()

        val results = mutableListOf<SearchResult>()
        val lowerQuery = query.lowercase()

        for (notebook in data.notebooks) {
            if (notebook.title.lowercase().contains(lowerQuery)) {
                results.add(
                    SearchResult(
                        notebookId = notebook.id,
                        notebookTitle = notebook.title,
                        chapterId = notebook.chapters.firstOrNull()?.id ?: "",
                        chapterTitle = "",
                        matchedText = notebook.title,
                        matchType = "title"
                    )
                )
            }
            searchChapters(notebook, notebook.chapters, lowerQuery, results, "")
        }

        return results
    }

    private fun searchChapters(
        notebook: Notebook,
        chapters: List<Chapter>,
        lowerQuery: String,
        results: MutableList<SearchResult>,
        ancestorTitles: String
    ) {
        for (chapter in chapters) {
            val path = if (ancestorTitles.isEmpty()) chapter.title
            else "$ancestorTitles > ${chapter.title}"

            if (chapter.title.lowercase().contains(lowerQuery)) {
                results.add(
                    SearchResult(
                        notebookId = notebook.id,
                        notebookTitle = notebook.title,
                        chapterId = chapter.id,
                        chapterTitle = chapter.title,
                        matchedText = chapter.title,
                        matchType = "title",
                        ancestorPath = ancestorTitles
                    )
                )
            }

            for (item in chapter.items) {
                if (item.type == ContentType.TEXT && item.content.lowercase().contains(lowerQuery)) {
                    results.add(
                        SearchResult(
                            notebookId = notebook.id,
                            notebookTitle = notebook.title,
                            chapterId = chapter.id,
                            chapterTitle = chapter.title,
                            matchedText = item.content,
                            matchType = "content",
                            ancestorPath = ancestorTitles
                        )
                    )
                }
                // 对视频/音频/文件类型，按文件名搜索（图片不搜索文件名）
                if (item.type == ContentType.VIDEO || item.type == ContentType.AUDIO || item.type == ContentType.FILE) {
                    val fileName = java.io.File(item.content).name.lowercase()
                    if (fileName.contains(lowerQuery)) {
                        results.add(
                            SearchResult(
                                notebookId = notebook.id,
                                notebookTitle = notebook.title,
                                chapterId = chapter.id,
                                chapterTitle = chapter.title,
                                matchedText = java.io.File(item.content).name,
                                matchType = "file",
                                ancestorPath = ancestorTitles
                            )
                        )
                    }
                }
            }

            searchChapters(notebook, chapter.children, lowerQuery, results, path)
        }
    }

    // ==================== 主题偏好 ====================

    fun getThemeMode(): String {
        val prefs = context.getSharedPreferences("snote_prefs", android.content.Context.MODE_PRIVATE)
        return prefs.getString("theme_mode", "PURPLE") ?: "PURPLE"
    }

    fun setThemeMode(mode: String) {
        val prefs = context.getSharedPreferences("snote_prefs", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("theme_mode", mode).apply()
    }
}
