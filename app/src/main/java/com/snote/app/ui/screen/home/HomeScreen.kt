package com.snote.app.ui.screen.home

import android.content.Context
import android.content.Intent
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.snote.app.data.model.Notebook
import com.snote.app.ui.anim.OverlayEnterSpec
import com.snote.app.ui.anim.OverlayExitSpec
import com.snote.app.ui.anim.pressScale
import com.snote.app.ui.theme.*
import com.snote.app.ui.screen.reader.DeleteConfirmOverlay

private enum class DialogKind { NONE, CREATE, EDIT }

/**
 * 首页 - 笔记本列表
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNotebookClick: (notebookId: String, chapterId: String) -> Unit,
    onSettingsClick: () -> Unit,
    onSearchClick: () -> Unit = {},
    onBackClick: (() -> Unit)? = null,
    viewModel: HomeViewModel = hiltViewModel()
) {
    val notebooks by viewModel.notebooks.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val showCreateDialog by viewModel.showCreateDialog.collectAsState()
    val showEditDialog by viewModel.showEditDialog.collectAsState()
    val editingNotebook by viewModel.editingNotebook.collectAsState()
    val context = LocalContext.current
    var fabBounds by remember { mutableStateOf(Rect.Zero) }
    var homeRecyclerView by remember { mutableStateOf<RecyclerView?>(null) }
    var isRestoringScroll by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<Notebook?>(null) }
    var heldTitle by remember { mutableStateOf("") }

    LaunchedEffect(deleteTarget) {
        if (deleteTarget != null) heldTitle = deleteTarget?.title ?: ""
    }

    val prefs = remember { context.getSharedPreferences("snote_scroll", Context.MODE_PRIVATE) }

    // 滚动位置保存策略（原来的写法是每滚动一帧就写一次偏好文件，一次快速滑动=几十次落盘排队）：
    //  1. 滚动中每至多半秒节流落盘一次 —— 即使进程被直接强杀，恢复位置最多落后半秒的滑动距离；
    //  2. 半秒内的滚动事件走 150ms 防抖，覆盖"没来得及停稳就离开页面"的尾巴；
    //  3. 滚动停稳（IDLE）立即保存一次；
    //  4. 退到后台（ON_PAUSE）补一次。恢复位置的行为与原来完全一致。
    //  注意：离开页面时不撤销挂起的防抖任务，它是一次性的，读的是已脱离布局的旧视图，无副作用。
    val scrollSaveHandler = remember { Handler(Looper.getMainLooper()) }
    val scrollSaveRunnable = remember(prefs) {
        object : Runnable {
            // 上次真正落盘的时间戳，供滚动中节流判断（放在 Runnable 身上避免触发重组）
            var lastSaveAtMillis = 0L
            override fun run() {
                val rv = homeRecyclerView ?: return
                if (isRestoringScroll) return
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                val pos = lm.findFirstVisibleItemPosition()
                val offset = lm.findViewByPosition(pos)?.top ?: 0
                if (pos > 0 || offset < -10) {
                    prefs.edit().putInt("scroll_pos", pos).putInt("scroll_off", -offset).apply()
                }
                lastSaveAtMillis = System.currentTimeMillis()
            }
        }
    }

    // 监听 ON_RESUME，权限变更后自动重新加载数据；退到后台时保存滚动位置
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.onAppResume()
                Lifecycle.Event.ON_PAUSE -> scrollSaveHandler.post(scrollSaveRunnable)
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // 统一动画进度：0f=关闭, 1f=对话框完全打开
    val animProgress = remember { Animatable(0f) }
    val dialogVisible = showCreateDialog || showEditDialog
    LaunchedEffect(dialogVisible) {
        if (dialogVisible) {
            animProgress.animateTo(1f, OverlayEnterSpec)
        } else {
            animProgress.animateTo(0f, OverlayExitSpec)
        }
    }

    // 删除确认弹窗 FAB 动画
    val deleteAnimProgress = remember { Animatable(1f) }
    LaunchedEffect(deleteTarget != null) {
        if (deleteTarget != null) {
            deleteAnimProgress.animateTo(0f, OverlayEnterSpec)
        } else {
            deleteAnimProgress.animateTo(1f, OverlayExitSpec)
        }
    }

    // 持久化对话框类型 — 退出动画期间保持内容可见
    var dialogKind by remember { mutableStateOf<DialogKind>(DialogKind.NONE) }
    if (showCreateDialog) dialogKind = DialogKind.CREATE
    else if (showEditDialog && editingNotebook != null) dialogKind = DialogKind.EDIT
    LaunchedEffect(dialogVisible) {
        if (!dialogVisible) {
            snapshotFlow { animProgress.value }
                .first { it <= 0.01f }
            dialogKind = DialogKind.NONE
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "Snote",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                },
                navigationIcon = {
                    if (onBackClick != null) {
                        IconButton(onClick = onBackClick) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onSearchClick) {
                        Icon(Icons.Rounded.Search, contentDescription = "搜索")
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { viewModel.showCreateDialog() },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .graphicsLayer {
                        val dialogProgress = 1f - animProgress.value
                        val fabProgress = (dialogProgress * deleteAnimProgress.value).coerceIn(0f, 1f)
                        alpha = fabProgress
                        val s = 0.08f + 0.92f * fabProgress
                        scaleX = s
                        scaleY = s
                    }
                    .onGloballyPositioned { coords ->
                        fabBounds = Rect(
                            coords.positionInRoot(),
                            Size(coords.size.width.toFloat(), coords.size.height.toFloat())
                        )
                    }
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("新建笔记本")
            }
        }
    ) { paddingValues ->
        if (isLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        } else if (notebooks.isEmpty()) {
            EmptyState(
                modifier = Modifier.padding(paddingValues)
            )
        } else {
            val primaryColor = MaterialTheme.colorScheme.primary.toArgb()
            val surfaceColor = MaterialTheme.colorScheme.surface.toArgb()
            val onSurfaceColor = MaterialTheme.colorScheme.onSurface.toArgb()
            val notebookAdapter = remember(primaryColor, surfaceColor, onSurfaceColor) {
                NotebookAdapter(
                    primaryColor = primaryColor,
                    surfaceColor = surfaceColor,
                    onSurfaceColor = onSurfaceColor,
                    onClick = { notebook ->
                        val chapterId = viewModel.getLastReadChapterId(notebook.id)
                        onNotebookClick(notebook.id, chapterId)
                    },
                    onEdit = { viewModel.showEditDialog(it) },
                    onDelete = { deleteTarget = it }
                )
            }

            // 提交数据 + 恢复滚动（从 SharedPreferences 读取，跨一切生命周期持久）
            LaunchedEffect(homeRecyclerView, notebooks, notebookAdapter) {
                if (notebooks.isNotEmpty()) {
                    notebookAdapter.submitList(notebooks)
                    val savedPos = prefs.getInt("scroll_pos", 0)
                    val savedOff = prefs.getInt("scroll_off", 0)
                    if (savedPos > 0) {
                        homeRecyclerView?.let { rv ->
                            val lm = rv.layoutManager as? LinearLayoutManager ?: return@let
                            isRestoringScroll = true
                            lm.scrollToPositionWithOffset(savedPos, savedOff)
                            kotlinx.coroutines.delay(200)
                            isRestoringScroll = false
                        }
                    }
                }
            }

            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                factory = { ctx ->
                    val px8 = (8 * ctx.resources.displayMetrics.density).toInt()
                    val px88 = (88 * ctx.resources.displayMetrics.density).toInt()
                    RecyclerView(ctx).apply {
                        homeRecyclerView = this
                        layoutManager = LinearLayoutManager(ctx)
                        clipToPadding = false
                        itemAnimator = null
                        adapter = notebookAdapter
                        setPadding(px8, px8, px8, px88)
                        // 滚动中：距上次落盘≥半秒就立即保存，否则走防抖尾巴；停稳（IDLE）立即保存
                        addOnScrollListener(object : RecyclerView.OnScrollListener() {
                            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                                scrollSaveHandler.removeCallbacks(scrollSaveRunnable)
                                if (System.currentTimeMillis() - scrollSaveRunnable.lastSaveAtMillis >= 500) {
                                    scrollSaveHandler.post(scrollSaveRunnable)
                                } else {
                                    scrollSaveHandler.postDelayed(scrollSaveRunnable, 150)
                                }
                            }

                            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                                    scrollSaveHandler.removeCallbacks(scrollSaveRunnable)
                                    scrollSaveHandler.post(scrollSaveRunnable)
                                }
                            }
                        })
                    }
                },
                update = { rv ->
                    // 主题色变化会重建 adapter 实例，这里重新挂接
                    if (rv.adapter != notebookAdapter) rv.adapter = notebookAdapter
                }
            )

            // 删除确认弹窗
            DeleteConfirmOverlay(
                visible = deleteTarget != null,
                title = "确认删除",
                message = "确定要删除「$heldTitle」及其所有章节内容吗？此操作不可恢复。",
                onConfirm = {
                    deleteTarget?.let { viewModel.deleteNotebook(it.id) }
                    deleteTarget = null
                },
                onDismiss = { deleteTarget = null }
            )
        }
    }

    if (dialogVisible || animProgress.value > 0.01f) {
        DialogOverlay(
            animProgress = animProgress.asState(),
            fabBounds = fabBounds,
            onDismiss = {
                when (dialogKind) {
                    DialogKind.CREATE -> viewModel.hideCreateDialog()
                    DialogKind.EDIT -> viewModel.hideEditDialog()
                    else -> {}
                }
            }
        ) {
            when (dialogKind) {
                DialogKind.CREATE -> CreateNotebookDialog(
                    onDismiss = { viewModel.hideCreateDialog() },
                    onCreate = { title, description ->
                        viewModel.createNotebook(title, description)
                    }
                )
                DialogKind.EDIT -> editingNotebook?.let { notebook ->
                    EditNotebookDialog(
                        notebook = notebook,
                        onDismiss = { viewModel.hideEditDialog() },
                        onSave = { title, description ->
                            viewModel.updateNotebook(notebook.id, title, description)
                        }
                    )
                }
                else -> {}
            }
        }
    }
}

@Composable
fun DialogOverlay(
    animProgress: State<Float>,
    fabBounds: Rect,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    val v by animProgress

    var screenSize by remember { mutableStateOf(IntSize.Zero) }

    val pivotX = if (screenSize.width > 0)
        fabBounds.center.x / screenSize.width.toFloat()
    else 0.97f
    val pivotY = if (screenSize.height > 0)
        fabBounds.center.y / screenSize.height.toFloat()
    else 0.98f

    // scrim 层
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = v * 0.5f }
            .background(Color.Black)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
                onClick = onDismiss
            )
            .onGloballyPositioned { screenSize = it.size }
    )

    // 卡片层 — scale from FAB pivot + fade
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                clip = true
                alpha = v
                val s = 0.08f + 0.92f * v
                scaleX = s
                scaleY = s
                transformOrigin = TransformOrigin(pivotX, pivotY)
            },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
fun EmptyState(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(100.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    @Suppress("DEPRECATION") Icons.Rounded.MenuBook,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(modifier = Modifier.height(24.dp))
            Text(
                text = "开始你的学习之旅",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "点击右下角按钮创建第一个笔记本\n把课堂笔记、截图、视频都整理在一起",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 24.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
        }
    }
}

/**
 * 笔记本卡片 - 现代精美设计
 */
@Composable
fun NotebookCard(
    notebook: Notebook,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var showDeleteConfirm by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column {
            // 顶部渐变装饰条
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(
                        brush = Brush.horizontalGradient(
                            colors = listOf(
                                MaterialTheme.colorScheme.primary,
                                MaterialTheme.colorScheme.primary
                            )
                        )
                    )
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 图标
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        @Suppress("DEPRECATION") Icons.Rounded.MenuBook,
                        contentDescription = null,
                        modifier = Modifier.size(26.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))

                // 信息
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = notebook.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (notebook.description.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = notebook.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Folder,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "${notebook.chapters.size} 个章节",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        )
                    }
                }

                // 操作按钮 - 更紧凑
                Row {
                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            Icons.Rounded.Edit,
                            contentDescription = "编辑",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { showDeleteConfirm = true },
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = "删除",
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f)
                        )
                    }
                }
            }
        }
    }

    if (showDeleteConfirm) {
        DeleteConfirmOverlay(
            visible = true,
            title = "确认删除",
            message = "确定要删除「${notebook.title}」吗？所有内容和文件都将被永久删除。",
            cancelColor = MaterialTheme.colorScheme.primary,
            onConfirm = {
                onDelete()
                showDeleteConfirm = false
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }
}

@Composable
fun CreateNotebookDialog(
    onDismiss: () -> Unit,
    onCreate: (title: String, description: String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }

    Surface(
        modifier = Modifier
            .widthIn(max = 400.dp)
            .padding(24.dp),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Icon(
                Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .align(Alignment.CenterHorizontally),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "创建新笔记本",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            Spacer(modifier = Modifier.height(20.dp))
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("笔记本名称") },
                placeholder = { Text("例如：线性代数") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("描述（可选）") },
                placeholder = { Text("例如：2026-2027第一学期") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
            Spacer(modifier = Modifier.height(24.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) { Text("取消") }
                Spacer(modifier = Modifier.width(12.dp))
                Button(
                    onClick = {
                        if (title.isNotBlank()) {
                            onCreate(title.trim(), description.trim())
                        }
                    },
                    enabled = title.isNotBlank(),
                    elevation = ButtonDefaults.buttonElevation(0.dp),
                    shape = RoundedCornerShape(12.dp)
                ) { Text("创建") }
            }
        }
    }
}

@Composable
fun EditNotebookDialog(
    notebook: Notebook,
    onDismiss: () -> Unit,
    onSave: (title: String, description: String) -> Unit
) {
    var title by remember { mutableStateOf(notebook.title) }
    var description by remember { mutableStateOf(notebook.description) }

    Surface(
        modifier = Modifier
            .widthIn(max = 400.dp)
            .padding(24.dp),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(modifier = Modifier.padding(24.dp)) {
            Icon(
                Icons.Rounded.Edit,
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .align(Alignment.CenterHorizontally),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "编辑笔记本",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            Spacer(modifier = Modifier.height(20.dp))
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("笔记本名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("描述（可选）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
            Spacer(modifier = Modifier.height(24.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) { Text("取消") }
                Spacer(modifier = Modifier.width(12.dp))
                Button(
                    onClick = {
                        if (title.isNotBlank()) {
                            onSave(title.trim(), description.trim())
                        }
                    },
                    enabled = title.isNotBlank(),
                    elevation = ButtonDefaults.buttonElevation(0.dp),
                    shape = RoundedCornerShape(12.dp)
                ) { Text("保存") }
            }
        }
    }
}
