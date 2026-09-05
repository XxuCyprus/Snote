package com.snote.app.ui.screen.home

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.snote.app.data.model.Notebook
import com.snote.app.data.repository.DataRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@Stable
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: DataRepository
) : ViewModel() {

    private val _notebooks = MutableStateFlow<List<Notebook>>(emptyList())
    val notebooks: StateFlow<List<Notebook>> = _notebooks.asStateFlow()

    // 首页滚动位置（companion object 跨 ViewModel 实例持久化）
    var savedScrollPosition
        get() = ScrollState.position
        set(value) { ScrollState.position = value }
    var savedScrollOffset
        get() = ScrollState.offset
        set(value) { ScrollState.offset = value }

    private val _isLoading = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _showCreateDialog = MutableStateFlow(false)
    val showCreateDialog: StateFlow<Boolean> = _showCreateDialog.asStateFlow()

    private val _showEditDialog = MutableStateFlow(false)
    val showEditDialog: StateFlow<Boolean> = _showEditDialog.asStateFlow()

    private val _editingNotebook = MutableStateFlow<Notebook?>(null)
    val editingNotebook: StateFlow<Notebook?> = _editingNotebook.asStateFlow()

    private var hasRunRecovery = false  // 确保恢复只运行一次

    init {
        loadData()
    }

    private fun loadData() {
        viewModelScope.launch {
            _isLoading.value = true
            repository.initializeDataDir()  // 每次都与磁盘同步（文件夹被删则数据清空）
            _notebooks.value = repository.getAllNotebooks()
            _isLoading.value = false

            // 只在首次启动时扫描孤儿目录，避免频繁触发恢复逻辑
            if (!hasRunRecovery) {
                hasRunRecovery = true
                val recovered = repository.scanAndRecoverOrphanedData()
                if (recovered > 0) {
                    _notebooks.value = repository.getAllNotebooks()
                }
            }
        }
    }

    /**
     * Activity ON_RESUME 时调用。
     * 每次回到前台都与磁盘重新同步：如果用户在系统文件管理器中删除了
     * Documents/Snote/ 文件夹，这里会把内存中的笔记本列表清空，
     * 保证磁盘上的文件夹就是数据的唯一事实来源。
     */
    fun onAppResume() {
        viewModelScope.launch {
            repository.initializeDataDir()
            _notebooks.value = repository.getAllNotebooks()
        }
    }

    fun refresh() {
        _notebooks.value = repository.getAllNotebooks()
    }

    /**
     * 获取笔记本的实时 lastReadChapterId（绕过 ViewModel 缓存，直接读仓储）
     */
    fun getLastReadChapterId(notebookId: String): String {
        val nb = repository.getNotebookById(notebookId)
        return nb?.lastReadChapterId ?: nb?.chapters?.firstOrNull()?.id ?: ""
    }

    fun showCreateDialog() { _showCreateDialog.value = true }
    fun hideCreateDialog() { _showCreateDialog.value = false }

    fun createNotebook(title: String, description: String) {
        viewModelScope.launch {
            repository.createNotebook(title, description)
            _notebooks.value = repository.getAllNotebooks()
            _showCreateDialog.value = false
        }
    }

    fun deleteNotebook(notebookId: String) {
        viewModelScope.launch {
            repository.deleteNotebook(notebookId)
            _notebooks.value = repository.getAllNotebooks()
        }
    }

    fun showEditDialog(notebook: Notebook) {
        _editingNotebook.value = notebook
        _showEditDialog.value = true
    }

    fun hideEditDialog() {
        _showEditDialog.value = false
        _editingNotebook.value = null
    }

    fun updateNotebook(notebookId: String, title: String, description: String) {
        viewModelScope.launch {
            repository.updateNotebookInfo(notebookId, title, description)
            _notebooks.value = repository.getAllNotebooks()
            _showEditDialog.value = false
            _editingNotebook.value = null
        }
    }

    fun getDataDirPath(): String = repository.getDataDirPath()

    private object ScrollState {
        var position = 0
        var offset = 0
    }
}
