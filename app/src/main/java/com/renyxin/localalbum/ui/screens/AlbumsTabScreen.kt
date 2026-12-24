package com.renyxin.localalbum.ui.screens

/**
 * 相册 Tab 区块：
 * - 支持「本地文件夹」与「自定义多级分类（纯索引虚拟相册）」两套来源；
 * - 网格视图与树形视图均完整保留多级层次结构：网格页采用面包屑 + 逐级下钻呈现，
 *   树形页采用可折叠目录树呈现；点击有子分类的卡片可下钻，点击叶子或“本级直属媒体”进入详情。
 */
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.renyxin.localalbum.core.model.Album
import com.renyxin.localalbum.core.model.CustomAlbumNode
import com.renyxin.localalbum.core.model.CustomAlbumTreeBuilder
import com.renyxin.localalbum.core.model.SmartTagKey
import com.renyxin.localalbum.core.storage.MediaLocator
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.repo.MediaSourceScope
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.ui.AlbumSourceTab
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_COVER
import com.renyxin.localalbum.ui.THUMB_REQUEST_SIZE_GRID
import com.renyxin.localalbum.ui.components.AlbumSyncStatusBanner
import com.renyxin.localalbum.ui.components.CustomAlbumNameDialog
import com.renyxin.localalbum.ui.components.DisplayMenuOption
import com.renyxin.localalbum.ui.components.DisplayMenuSection
import com.renyxin.localalbum.ui.components.DisplayOptionsButton
import com.renyxin.localalbum.ui.components.PickTargetCustomAlbumDialog
import com.renyxin.localalbum.ui.components.TagCreateEditDialog
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AlbumsTab(
    viewModel: AlbumViewModel,
    settingsViewModel: SettingsViewModel,
    sourceTab: AlbumSourceTab,
    onSourceTabChange: (AlbumSourceTab) -> Unit,
    onNavigateToSettings: () -> Unit,
    onAlbumClick: (Album) -> Unit,
    onCustomAlbumClick: (CustomAlbumNode) -> Unit = {},
    onTagClick: (UserTagDao.TagWithCount) -> Unit = {},
    onSmartTagClick: (SmartTagKey) -> Unit = {},
    onSelectionModeChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tree by viewModel.albumTree.collectAsStateWithLifecycle()
    val customTree by viewModel.customAlbumTree.collectAsStateWithLifecycle()
    val userTags by viewModel.userTags.collectAsStateWithLifecycle()
    val smartTagAvailability by viewModel.smartTagAvailability.collectAsStateWithLifecycle()
    val settingsState by settingsViewModel.state.collectAsStateWithLifecycle()
    val activePortableLeases by viewModel.activePortableLeases.collectAsStateWithLifecycle()
    val activePortableSyncs by viewModel.activePortableSyncs.collectAsStateWithLifecycle()
    val scanState by viewModel.scanState.collectAsStateWithLifecycle()
    val syncState by viewModel.albumSyncState.collectAsStateWithLifecycle()

    // 浏览方式：文件夹/分类支持网格与树形 + 2/3列；标签支持卡片网格与紧凑列表 + 排序
    var isTreeView by rememberSaveable { mutableStateOf(false) }
    var albumGridColumns by rememberSaveable { mutableIntStateOf(2) }
    var isTagsListView by rememberSaveable { mutableStateOf(false) }
    var tagSortMode by rememberSaveable { mutableStateOf(TagHubSortMode.PINNED_FIRST) }
    var isTagsSelecting by remember { mutableStateOf(false) }
    var selectedFolderScopeName by rememberSaveable { mutableStateOf(MediaSourceScope.ALL.name) }

    val hasExternalFolders = remember(tree) {
        tree.any { MediaLocator.isExternalPath(it.directoryPath) }
    }
    val selectedFolderScope = remember(selectedFolderScopeName, hasExternalFolders) {
        if (!hasExternalFolders) {
            MediaSourceScope.ALL
        } else {
            runCatching { MediaSourceScope.valueOf(selectedFolderScopeName) }
                .getOrDefault(MediaSourceScope.ALL)
        }
    }
    val visibleFolderTree = remember(tree, selectedFolderScope) {
        when (selectedFolderScope) {
            MediaSourceScope.ALL -> tree
            MediaSourceScope.LOCAL_ONLY -> tree.filter { !MediaLocator.isExternalPath(it.directoryPath) }
            MediaSourceScope.EXTERNAL_ONLY -> tree.filter { MediaLocator.isExternalPath(it.directoryPath) }
        }
    }

    LaunchedEffect(sourceTab) {
        if (sourceTab != AlbumSourceTab.TAGS && isTagsSelecting) {
            isTagsSelecting = false
            onSelectionModeChanged(false)
        }
    }

    // 层级网格下钻栈：本地文件夹按 directoryPath 记录；自定义分类按 albumId 记录
    var folderDrillStack by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var customDrillStack by rememberSaveable { mutableStateOf(emptyList<Long>()) }

    // 自定义分类 CRUD 弹窗状态
    var createParentId by remember { mutableStateOf<Long?>(null) }
    var createParentName by remember { mutableStateOf<String?>(null) }
    var showCreateCustomDialog by remember { mutableStateOf(false) }
    var renamingNode by remember { mutableStateOf<CustomAlbumNode?>(null) }
    var movingNode by remember { mutableStateOf<CustomAlbumNode?>(null) }
    var deletingNode by remember { mutableStateOf<CustomAlbumNode?>(null) }

    // 标签 CRUD 弹窗状态
    var showCreateTagDialog by remember { mutableStateOf(false) }
    var editingTag by remember { mutableStateOf<UserTagDao.TagWithCount?>(null) }
    var deletingTag by remember { mutableStateOf<UserTagDao.TagWithCount?>(null) }

    // 层级网格返回键逐级回退
    BackHandler(enabled = !isTreeView && sourceTab == AlbumSourceTab.FOLDERS && folderDrillStack.isNotEmpty()) {
        folderDrillStack = folderDrillStack.dropLast(1)
    }
    BackHandler(enabled = !isTreeView && sourceTab == AlbumSourceTab.CUSTOM && customDrillStack.isNotEmpty()) {
        customDrillStack = customDrillStack.dropLast(1)
    }

    if (showCreateTagDialog) {
        TagCreateEditDialog(
            title = "新建标签",
            confirmText = "创建",
            onSubmit = { name, colorHex, pinned ->
                val normalized = com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(name)
                if (userTags.any { com.renyxin.localalbum.data.db.entity.UserTagEntity.normalizeName(it.name) == normalized }) {
                    false
                } else {
                    viewModel.createOrGetUserTag(name, colorHex, pinned) != null
                }
            },
            onDismiss = { showCreateTagDialog = false },
        )
    }

    editingTag?.let { target ->
        TagCreateEditDialog(
            title = "编辑标签",
            confirmText = "保存",
            initialName = target.name,
            initialColorHex = target.colorHex,
            initialPinned = target.pinned,
            onSubmit = { newName, newColor, newPinned ->
                viewModel.updateUserTagAndAwait(target.tagId, newName, newColor, newPinned)
            },
            onDismiss = { editingTag = null },
        )
    }

    deletingTag?.let { target ->
        AlertDialog(
            onDismissRequest = { deletingTag = null },
            title = { Text("删除标签「${target.name}」？") },
            text = {
                Text("将移除该标签与 ${target.mediaCount} 项媒体的关联。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteUserTag(target.tagId)
                        deletingTag = null
                    },
                ) { Text("删除标签", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingTag = null }) { Text("取消") }
            },
        )
    }

    if (showCreateCustomDialog) {
        CustomAlbumNameDialog(
            title = if (createParentName != null) "新建子分类" else "新建自定义分类",
            subtitle = if (createParentName != null) {
                "将在「$createParentName」下创建子分类。"
            } else {
                "支持多级子分类，便于按主题整理照片。"
            },
            confirmText = "创建",
            onConfirm = { name -> viewModel.createCustomAlbum(name, parentId = createParentId) },
            onDismiss = {
                showCreateCustomDialog = false
                createParentId = null
                createParentName = null
            },
        )
    }

    renamingNode?.let { node ->
        CustomAlbumNameDialog(
            title = "重命名分类",
            initialName = node.name,
            confirmText = "保存",
            onConfirm = { newName -> viewModel.renameCustomAlbum(node.albumId, newName) },
            onDismiss = { renamingNode = null },
        )
    }

    movingNode?.let { node ->
        val excluded = remember(node) {
            buildSet {
                fun collect(n: CustomAlbumNode) {
                    add(n.albumId)
                    n.children.forEach(::collect)
                }
                collect(node)
            }
        }
        PickTargetCustomAlbumDialog(
            title = "移动「${node.name}」到…",
            customAlbumTree = customTree,
            excludedAlbumIds = excluded,
            allowRootOption = true,
            onSelect = { newParentId ->
                viewModel.moveCustomAlbum(node.albumId, newParentId)
                if (node.albumId in customDrillStack) {
                    customDrillStack = customDrillStack.takeWhile { it != node.albumId }
                }
            },
            onDismiss = { movingNode = null },
        )
    }

    deletingNode?.let { node ->
        AlertDialog(
            onDismissRequest = { deletingNode = null },
            title = { Text("删除分类「${node.name}」？") },
            text = {
                Text(
                    if (node.children.isNotEmpty()) {
                        "将删除本分类及其 ${node.childAlbumCount} 个子分类。"
                    } else {
                        "确认删除该分类？"
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.deleteCustomAlbum(node.albumId)
                        if (node.albumId in customDrillStack) {
                            customDrillStack = customDrillStack.takeWhile { it != node.albumId }
                        }
                        deletingNode = null
                    },
                ) { Text("删除分类", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingNode = null }) { Text("取消") }
            },
        )
    }

    if (sourceTab == AlbumSourceTab.FOLDERS && tree.isEmpty() && scanState is ScanState.Scanning) {
        LoadingStateView(
            message = "正在首次建立相册…",
            modifier = modifier,
        )
        return
    }

    Column(modifier = modifier.fillMaxSize()) {
        AlbumSyncStatusBanner(
            state = syncState,
            onRetry = viewModel::rescan,
            activeLeases = activePortableLeases,
            activeSyncs = activePortableSyncs,
        )
        // 顶部单行控制栏：左侧 3 段切换（文件夹 | 分类 | 标签）+ 右侧统一「显示」按钮 + 上下文新建按钮
        if (!(sourceTab == AlbumSourceTab.TAGS && isTagsSelecting)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = LocalAlbumSpacing.Medium, vertical = LocalAlbumSpacing.Small),
                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier.weight(1f),
                ) {
                    AlbumSourceTab.entries.forEachIndexed { index, tab ->
                        SegmentedButton(
                            selected = sourceTab == tab,
                            onClick = { onSourceTabChange(tab) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = AlbumSourceTab.entries.size,
                            ),
                            icon = {},
                            label = {
                                Text(
                                    text = tab.label,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                        )
                    }
                }

                if (sourceTab == AlbumSourceTab.TAGS) {
                    DisplayOptionsButton(
                        icon = if (isTagsListView) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                        hasActiveIndicator = isTagsListView || tagSortMode != TagHubSortMode.PINNED_FIRST,
                        sections = listOf(
                            DisplayMenuSection(
                                title = "浏览方式",
                                options = listOf(
                                    DisplayMenuOption(
                                        label = "卡片网格",
                                        selected = !isTagsListView,
                                        icon = Icons.Default.GridView,
                                        onClick = { isTagsListView = false },
                                    ),
                                    DisplayMenuOption(
                                        label = "紧凑列表",
                                        selected = isTagsListView,
                                        icon = Icons.AutoMirrored.Filled.ViewList,
                                        onClick = { isTagsListView = true },
                                    ),
                                ),
                            ),
                            DisplayMenuSection(
                                title = "排序方式",
                                options = TagHubSortMode.entries.map { mode ->
                                    DisplayMenuOption(
                                        label = mode.label,
                                        selected = tagSortMode == mode,
                                        onClick = { tagSortMode = mode },
                                    )
                                },
                            ),
                        ),
                    )
                    IconButton(onClick = { showCreateTagDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "新建标签",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else {
                    val sortOptions = listOf("按名称" to 0, "按日期" to 1, "按大小" to 2, "按数量" to 3)
                    DisplayOptionsButton(
                        icon = if (isTreeView) Icons.Default.AccountTree else Icons.Default.GridView,
                        hasActiveIndicator = isTreeView || albumGridColumns != 2,
                        sections = buildList {
                            add(
                                DisplayMenuSection(
                                    title = "浏览方式",
                                    options = listOf(
                                        DisplayMenuOption(
                                            label = "网格视图",
                                            selected = !isTreeView,
                                            icon = Icons.Default.GridView,
                                            onClick = { isTreeView = false },
                                        ),
                                        DisplayMenuOption(
                                            label = "树形目录",
                                            selected = isTreeView,
                                            icon = Icons.Default.AccountTree,
                                            onClick = { isTreeView = true },
                                        ),
                                    ),
                                ),
                            )
                            if (!isTreeView) {
                                add(
                                    DisplayMenuSection(
                                        title = "网格列数",
                                        options = listOf(
                                            DisplayMenuOption(
                                                label = "2列",
                                                selected = albumGridColumns == 2,
                                                onClick = { albumGridColumns = 2 },
                                            ),
                                            DisplayMenuOption(
                                                label = "3列",
                                                selected = albumGridColumns == 3,
                                                onClick = { albumGridColumns = 3 },
                                            ),
                                        ),
                                    ),
                                )
                            }
                            add(
                                DisplayMenuSection(
                                    title = "排序方式",
                                    options = sortOptions.map { (label, mode) ->
                                        DisplayMenuOption(
                                            label = label,
                                            selected = settingsState.albumSortMode == mode,
                                            onClick = {
                                                settingsViewModel.setAlbumSortMode(mode) {
                                                    viewModel.rebuildAlbumTree()
                                                }
                                            },
                                        )
                                    },
                                ),
                            )
                        },
                    )
                    if (sourceTab == AlbumSourceTab.CUSTOM) {
                        val activeCustomParent = customDrillStack.lastOrNull()
                            ?.let { id -> CustomAlbumTreeBuilder.findPathToNode(customTree, id).lastOrNull() }
                        IconButton(
                            onClick = {
                                createParentId = activeCustomParent?.albumId
                                createParentName = activeCustomParent?.name
                                showCreateCustomDialog = true
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Default.CreateNewFolder,
                                contentDescription = "新建自定义分类",
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }

        when (sourceTab) {
            AlbumSourceTab.FOLDERS -> {
                if (hasExternalFolders) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = LocalAlbumSpacing.Medium, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = selectedFolderScope == MediaSourceScope.ALL,
                            onClick = {
                                selectedFolderScopeName = MediaSourceScope.ALL.name
                                folderDrillStack = emptyList()
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Storage,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            label = { Text("全部来源", maxLines = 1, softWrap = false) },
                            modifier = Modifier.testTag("albums_source_scope_all"),
                        )
                        FilterChip(
                            selected = selectedFolderScope == MediaSourceScope.LOCAL_ONLY,
                            onClick = {
                                selectedFolderScopeName = MediaSourceScope.LOCAL_ONLY.name
                                folderDrillStack = emptyList()
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Smartphone,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            label = { Text("仅本机", maxLines = 1, softWrap = false) },
                            modifier = Modifier.testTag("albums_source_scope_local"),
                        )
                        FilterChip(
                            selected = selectedFolderScope == MediaSourceScope.EXTERNAL_ONLY,
                            onClick = {
                                selectedFolderScopeName = MediaSourceScope.EXTERNAL_ONLY.name
                                folderDrillStack = emptyList()
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.SdStorage,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                            label = { Text("仅外置", maxLines = 1, softWrap = false) },
                            modifier = Modifier.testTag("albums_source_scope_external"),
                        )
                    }
                }
                if (tree.isEmpty()) {
                    EmptyStateView(
                        icon = Icons.Outlined.PhotoLibrary,
                        title = "暂无本地相册",
                        description = if (scanState is ScanState.Idle) "尚未进行目录扫描，点击下方按钮开始配置与扫描，或挂载外置硬盘 / NAS 便携库。"
                        else "未在选定的扫描根目录下找到包含媒体文件的文件夹。",
                        buttonText = "前往选择扫描目录",
                        onButtonClick = onNavigateToSettings,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (visibleFolderTree.isEmpty()) {
                    EmptyStateView(
                        icon = Icons.Outlined.PhotoLibrary,
                        title = if (selectedFolderScope == MediaSourceScope.EXTERNAL_ONLY) "暂无外置相册" else "暂无本机相册",
                        description = "当前来源筛选下没有可显示的文件夹，可切回“全部来源”查看。",
                        buttonText = "查看全部来源",
                        onButtonClick = {
                            selectedFolderScopeName = MediaSourceScope.ALL.name
                            folderDrillStack = emptyList()
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (isTreeView) {
                    AlbumTreeView(
                        tree = visibleFolderTree,
                        onAlbumClick = onAlbumClick,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    HierarchicalFolderGridView(
                        tree = visibleFolderTree,
                        drillStack = folderDrillStack,
                        gridColumns = albumGridColumns,
                        onDrillStackChange = { folderDrillStack = it },
                        onOpenAlbumDetail = onAlbumClick,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            AlbumSourceTab.CUSTOM -> {
                if (customTree.isEmpty()) {
                    EmptyStateView(
                        icon = Icons.Default.CollectionsBookmark,
                        title = "还没有自定义多级分类",
                        description = "支持多级嵌套子分类（如「旅行 › 2026日本 › 京都」），方便按主题整理照片。",
                        actionLabel = "新建第一个分类",
                        onAction = {
                            createParentId = null
                            createParentName = null
                            showCreateCustomDialog = true
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (isTreeView) {
                    CustomAlbumTreeView(
                        tree = customTree,
                        onOpenAlbum = onCustomAlbumClick,
                        onCreateChild = { parent ->
                            createParentId = parent.albumId
                            createParentName = parent.name
                            showCreateCustomDialog = true
                        },
                        onRename = { renamingNode = it },
                        onMove = { movingNode = it },
                        onDelete = { deletingNode = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    HierarchicalCustomAlbumGridView(
                        tree = customTree,
                        drillStack = customDrillStack,
                        gridColumns = albumGridColumns,
                        onDrillStackChange = { customDrillStack = it },
                        onOpenAlbum = onCustomAlbumClick,
                        onCreateChild = { parent ->
                            createParentId = parent?.albumId
                            createParentName = parent?.name
                            showCreateCustomDialog = true
                        },
                        onRename = { renamingNode = it },
                        onMove = { movingNode = it },
                        onDelete = { deletingNode = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            AlbumSourceTab.TAGS -> {
                TagsHubSection(
                    userTags = userTags,
                    smartTagAvailability = smartTagAvailability,
                    isListView = isTagsListView,
                    sortMode = tagSortMode,
                    onOpenTag = onTagClick,
                    onOpenSmartTag = onSmartTagClick,
                    onCreateTag = { showCreateTagDialog = true },
                    onEditTag = { editingTag = it },
                    onTogglePin = viewModel::setUserTagPinned,
                    onDeleteTag = { deletingTag = it },
                    onBatchDeleteTags = viewModel::deleteUserTags,
                    onSelectionModeChanged = { selecting ->
                        isTagsSelecting = selecting
                        onSelectionModeChanged(selecting)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/**
 * 本地文件夹层级网格视图（面包屑 + 逐级下钻）。
 *
 * - 顶层仅展示根节点；如果树只有一个无直属媒体的包装根，默认展开一层避免多余点击；
 * - 点击有子目录的相册进入下一级网格；点击叶子目录直接打开媒体详情；
 * - 当父目录既有子目录又有直属媒体时，在子目录网格上方展示「查看本目录直属 X 项」入口卡片。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HierarchicalFolderGridView(
    tree: List<Album>,
    drillStack: List<String>,
    gridColumns: Int = 2,
    onDrillStackChange: (List<String>) -> Unit,
    onOpenAlbumDetail: (Album) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeColumns = gridColumns.coerceIn(2, 3)
    // 沿 drillStack 解析面包屑节点链，遇到失效路径自动截断回退
    val resolvedChain = remember(tree, drillStack) {
        val chain = mutableListOf<Album>()
        var level = tree
        for (path in drillStack) {
            val match = level.firstOrNull { it.directoryPath == path } ?: break
            chain += match
            level = match.children
        }
        chain
    }
    val currentParent = resolvedChain.lastOrNull()
    val currentItems = currentParent?.children ?: tree

    Column(modifier = modifier) {
        if (resolvedChain.isNotEmpty()) {
            AlbumBreadcrumbBar(
                rootLabel = "全部文件夹",
                crumbs = resolvedChain.map { it.name },
                onRootClick = { onDrillStackChange(emptyList()) },
                onCrumbClick = { index ->
                    onDrillStackChange(resolvedChain.take(index + 1).map { it.directoryPath })
                },
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(safeColumns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.Medium,
                top = LocalAlbumSpacing.Small,
                end = LocalAlbumSpacing.Medium,
                bottom = LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large,
            ),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            if (currentParent != null && currentParent.mediaCount > 0) {
                item(span = { GridItemSpan(safeColumns) }, key = "direct-media-banner") {
                    Surface(
                        onClick = { onOpenAlbumDetail(currentParent) },
                        shape = RoundedCornerShape(LocalAlbumRadius.Card),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "查看「${currentParent.name}」直属媒体",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Text(
                                    text = "本目录直接包含 ${currentParent.mediaCount} 项照片/视频",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                                )
                            }
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }

            items(currentItems, key = { it.id }) { album ->
                AlbumGridCard(
                    album = album,
                    onClick = {
                        if (album.children.isNotEmpty()) {
                            onDrillStackChange(resolvedChain.map { it.directoryPath } + album.directoryPath)
                        } else {
                            onOpenAlbumDetail(album)
                        }
                    },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

/**
 * 自定义多级分类层级网格视图（面包屑 + 逐级下钻 + 卡片菜单管理）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HierarchicalCustomAlbumGridView(
    tree: List<CustomAlbumNode>,
    drillStack: List<Long>,
    gridColumns: Int = 2,
    onDrillStackChange: (List<Long>) -> Unit,
    onOpenAlbum: (CustomAlbumNode) -> Unit,
    onCreateChild: (CustomAlbumNode?) -> Unit,
    onRename: (CustomAlbumNode) -> Unit,
    onMove: (CustomAlbumNode) -> Unit,
    onDelete: (CustomAlbumNode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val safeColumns = gridColumns.coerceIn(2, 3)
    val resolvedChain = remember(tree, drillStack) {
        val chain = mutableListOf<CustomAlbumNode>()
        var level = tree
        for (id in drillStack) {
            val match = level.firstOrNull { it.albumId == id } ?: break
            chain += match
            level = match.children
        }
        chain
    }
    val currentParent = resolvedChain.lastOrNull()
    val currentItems = currentParent?.children ?: tree

    Column(modifier = modifier) {
        if (resolvedChain.isNotEmpty()) {
            AlbumBreadcrumbBar(
                rootLabel = "全部分类",
                crumbs = resolvedChain.map { it.name },
                onRootClick = { onDrillStackChange(emptyList()) },
                onCrumbClick = { index ->
                    onDrillStackChange(resolvedChain.take(index + 1).map { it.albumId })
                },
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(safeColumns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.Medium,
                top = LocalAlbumSpacing.Small,
                end = LocalAlbumSpacing.Medium,
                bottom = LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large,
            ),
            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
        ) {
            if (currentParent != null) {
                item(span = { GridItemSpan(safeColumns) }, key = "custom-current-banner") {
                    Surface(
                        onClick = { onOpenAlbum(currentParent) },
                        shape = RoundedCornerShape(LocalAlbumRadius.Card),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.CollectionsBookmark,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "打开「${currentParent.name}」全部媒体",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Text(
                                    text = "含子分类共 ${currentParent.totalMediaCount} 项 · 本级直属 ${currentParent.directMediaCount} 项",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
                                )
                            }
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                    }
                }
            }

            items(currentItems, key = { it.albumId }) { node ->
                CustomAlbumGridCard(
                    node = node,
                    onClick = {
                        if (node.children.isNotEmpty()) {
                            onDrillStackChange(resolvedChain.map { it.albumId } + node.albumId)
                        } else {
                            onOpenAlbum(node)
                        }
                    },
                    onOpenMedia = { onOpenAlbum(node) },
                    onCreateChild = { onCreateChild(node) },
                    onRename = { onRename(node) },
                    onMove = { onMove(node) },
                    onDelete = { onDelete(node) },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

@Composable
private fun AlbumBreadcrumbBar(
    rootLabel: String,
    crumbs: List<String>,
    onRootClick: () -> Unit,
    onCrumbClick: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = LocalAlbumTouchTarget.MinSize)
                .heightIn(min = LocalAlbumTouchTarget.MinSize)
                .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                .clickable(onClick = onRootClick)
                .padding(horizontal = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = rootLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        crumbs.forEachIndexed { idx, name ->
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
                modifier = Modifier.size(16.dp),
            )
            val isLast = idx == crumbs.lastIndex
            Box(
                modifier = Modifier
                    .widthIn(min = LocalAlbumTouchTarget.MinSize)
                    .heightIn(min = LocalAlbumTouchTarget.MinSize)
                    .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
                    .clickable(enabled = !isLast) { onCrumbClick(idx) }
                    .padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (isLast) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/**
 * 树形展开视图：以可折叠/展开的目录树形式展示本地文件夹相册层级。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumTreeView(
    tree: List<Album>,
    onAlbumClick: (Album) -> Unit,
    modifier: Modifier = Modifier,
) {
    val expandedIds = rememberSaveable(
        saver = listSaver<SnapshotStateMap<String, Boolean>, String>(
            save = { map -> map.filterValues { expanded -> expanded }.keys.toList() },
            restore = { ids ->
                mutableStateMapOf<String, Boolean>().apply { ids.forEach { id -> put(id, true) } }
            },
        ),
    ) { mutableStateMapOf() }

    LaunchedEffect(tree) {
        if (expandedIds.keys.isEmpty() && tree.isNotEmpty()) {
            tree.forEach { expandedIds[it.id] = true }
        }
    }

    val visibleRows = buildList {
        fun collect(albums: List<Album>, depth: Int) {
            albums.forEach { album ->
                val isExpanded = expandedIds[album.id] ?: false
                add(FlatAlbumRow(album, depth, isExpanded))
                if (album.children.isNotEmpty() && isExpanded) {
                    collect(album.children, depth + 1)
                }
            }
        }
        collect(tree, 0)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = LocalAlbumSpacing.Small,
            top = LocalAlbumSpacing.XSmall,
            end = LocalAlbumSpacing.Small,
            bottom = LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large,
        ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(visibleRows, key = { it.album.id }) { row ->
            AlbumTreeRow(
                album = row.album,
                depth = row.depth,
                isExpanded = row.isExpanded,
                onToggleExpand = {
                    expandedIds[row.album.id] = !(expandedIds[row.album.id] ?: false)
                },
                onClick = {
                    if (row.album.mediaCount > 0 || row.album.isLeaf) {
                        onAlbumClick(row.album)
                    } else {
                        expandedIds[row.album.id] = !(expandedIds[row.album.id] ?: false)
                    }
                },
                modifier = Modifier.animateItem(),
            )
        }
    }
}

/**
 * 自定义多级分类树形展开视图。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CustomAlbumTreeView(
    tree: List<CustomAlbumNode>,
    onOpenAlbum: (CustomAlbumNode) -> Unit,
    onCreateChild: (CustomAlbumNode) -> Unit,
    onRename: (CustomAlbumNode) -> Unit,
    onMove: (CustomAlbumNode) -> Unit,
    onDelete: (CustomAlbumNode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val expandedIds = rememberSaveable(
        saver = listSaver<SnapshotStateMap<Long, Boolean>, Long>(
            save = { map -> map.filterValues { it }.keys.toList() },
            restore = { ids -> mutableStateMapOf<Long, Boolean>().apply { ids.forEach { put(it, true) } } },
        ),
    ) { mutableStateMapOf() }

    LaunchedEffect(tree) {
        if (expandedIds.keys.isEmpty() && tree.isNotEmpty()) {
            tree.forEach { expandedIds[it.albumId] = true }
        }
    }

    val visibleRows = buildList {
        fun collect(nodes: List<CustomAlbumNode>, depth: Int) {
            nodes.forEach { node ->
                val expanded = expandedIds[node.albumId] ?: false
                add(Triple(node, depth, expanded))
                if (node.children.isNotEmpty() && expanded) {
                    collect(node.children, depth + 1)
                }
            }
        }
        collect(tree, 0)
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = LocalAlbumSpacing.Small,
            top = LocalAlbumSpacing.XSmall,
            end = LocalAlbumSpacing.Small,
            bottom = LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large,
        ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(visibleRows, key = { it.first.albumId }) { (node, depth, isExpanded) ->
            var menuExpanded by remember { mutableStateOf(false) }
            val hasChildren = node.children.isNotEmpty()
            val arrowRotation by animateFloatAsState(
                targetValue = if (isExpanded) 0f else -90f,
                label = "custom_arrow_rotation",
            )
            Surface(
                onClick = { onOpenAlbum(node) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = (depth * 16).dp, end = LocalAlbumSpacing.Small, top = 2.dp, bottom = 2.dp)
                    .animateItem(),
                shape = RoundedCornerShape(LocalAlbumRadius.Card),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                tonalElevation = 1.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasChildren) {
                        IconButton(onClick = { expandedIds[node.albumId] = !isExpanded }) {
                            Icon(
                                Icons.Default.KeyboardArrowDown,
                                contentDescription = if (isExpanded) "折叠" else "展开",
                                modifier = Modifier.rotate(arrowRotation),
                            )
                        }
                    } else {
                        Spacer(Modifier.width(48.dp))
                    }
                    AlbumPathsCover(coverPaths = node.displayCoverPaths, size = 48.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = node.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (hasChildren) {
                                "含 ${node.childAlbumCount} 个子分类 · 共 ${node.totalMediaCount} 项"
                            } else {
                                "${node.totalMediaCount} 项"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "分类操作")
                        }
                        CustomAlbumActionMenu(
                            expanded = menuExpanded,
                            onDismiss = { menuExpanded = false },
                            onOpenMedia = { onOpenAlbum(node) },
                            onCreateChild = { onCreateChild(node) },
                            onRename = { onRename(node) },
                            onMove = { onMove(node) },
                            onDelete = { onDelete(node) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AlbumTreeRow(
    album: Album,
    depth: Int,
    isExpanded: Boolean,
    onToggleExpand: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasChildren = album.children.isNotEmpty()
    val indent = (depth * 16).dp
    val arrowRotation by animateFloatAsState(
        targetValue = if (isExpanded) 0f else -90f,
        label = "arrow_rotation",
    )

    Surface(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = indent, end = LocalAlbumSpacing.Small, top = 2.dp, bottom = 2.dp),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasChildren) {
                IconButton(onClick = onToggleExpand) {
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = if (isExpanded) "折叠" else "展开",
                        modifier = Modifier.rotate(arrowRotation),
                    )
                }
            } else {
                Spacer(Modifier.width(48.dp))
            }

            AlbumCover(
                album = album,
                size = 48.dp,
                modifier = Modifier,
            )

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (hasChildren) Icons.Default.FolderOpen else Icons.Default.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = album.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(2.dp))
                val subText = if (hasChildren) {
                    "含 ${album.leafCount} 个子相册 · 共 ${album.totalMediaCount} 项"
                } else {
                    "${album.mediaCount} 项"
                }
                Text(
                    text = subText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.outline,
            )
        }
    }
}

private data class FlatAlbumRow(
    val album: Album,
    val depth: Int,
    val isExpanded: Boolean,
)

@Composable
private fun AlbumGridCard(
    album: Album,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasChildren = album.children.isNotEmpty()
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LocalAlbumSpacing.Small),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                AlbumCover(
                    album = album,
                    size = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f),
                )
                if (hasChildren) {
                    Surface(
                        shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp),
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                text = "${album.children.size}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(LocalAlbumSpacing.Small))
            Text(
                text = album.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = if (hasChildren) {
                    "含 ${album.leafCount} 个子相册 · 共 ${album.totalMediaCount} 项"
                } else {
                    "${album.mediaCount} 项"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CustomAlbumGridCard(
    node: CustomAlbumNode,
    onClick: () -> Unit,
    onOpenMedia: () -> Unit,
    onCreateChild: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val hasChildren = node.children.isNotEmpty()
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(LocalAlbumRadius.Card),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(LocalAlbumSpacing.Small),
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                AlbumPathsCover(
                    coverPaths = node.displayCoverPaths,
                    size = null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f),
                )
                if (hasChildren) {
                    Surface(
                        shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(12.dp),
                            )
                            Spacer(Modifier.width(3.dp))
                            Text(
                                text = "${node.children.size}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                Box(modifier = Modifier.align(Alignment.TopEnd)) {
                    Surface(
                        shape = RoundedCornerShape(LocalAlbumRadius.Compact),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                        modifier = Modifier.padding(LocalAlbumSpacing.XSmall),
                    ) {
                        IconButton(
                            onClick = { menuExpanded = true },
                            modifier = Modifier.size(28.dp),
                        ) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = "更多",
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    CustomAlbumActionMenu(
                        expanded = menuExpanded,
                        onDismiss = { menuExpanded = false },
                        onOpenMedia = onOpenMedia,
                        onCreateChild = onCreateChild,
                        onRename = onRename,
                        onMove = onMove,
                        onDelete = onDelete,
                    )
                }
            }
            Spacer(Modifier.height(LocalAlbumSpacing.Small))
            Text(
                text = node.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = if (hasChildren) {
                    "含 ${node.childAlbumCount} 个子分类 · 共 ${node.totalMediaCount} 项"
                } else {
                    "${node.totalMediaCount} 项"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CustomAlbumActionMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onOpenMedia: () -> Unit,
    onCreateChild: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("查看全部媒体") },
            onClick = {
                onDismiss()
                onOpenMedia()
            },
        )
        DropdownMenuItem(
            text = { Text("新建子分类") },
            onClick = {
                onDismiss()
                onCreateChild()
            },
        )
        DropdownMenuItem(
            text = { Text("重命名") },
            onClick = {
                onDismiss()
                onRename()
            },
        )
        DropdownMenuItem(
            text = { Text("移动到其他分类…") },
            onClick = {
                onDismiss()
                onMove()
            },
        )
        DropdownMenuItem(
            text = { Text("删除分类", color = MaterialTheme.colorScheme.error) },
            onClick = {
                onDismiss()
                onDelete()
            },
        )
    }
}

/** 从相册及其子相册递归收集最多 4 张缩略图，使父级容器文件夹在网格中也能展示 2×2 合成封面。 */
private fun collectAlbumCoverPaths(album: Album): List<String> {
    val result = LinkedHashSet<String>(4)
    fun visit(node: Album) {
        if (result.size >= 4) return
        node.coverPaths.forEach { if (result.size < 4) result += it }
        node.children.forEach { visit(it) }
    }
    visit(album)
    return result.toList()
}

private fun collectAlbumCoverFallbacks(album: Album): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    fun visit(node: Album) {
        node.summaryCoverFallbackPaths.forEach { (primary, fallback) ->
            result.putIfAbsent(primary, fallback)
        }
        node.children.forEach { visit(it) }
    }
    visit(album)
    return result
}

@Composable
internal fun AlbumCover(
    album: Album,
    size: Dp? = null,
    modifier: Modifier = Modifier,
) {
    val coverPaths = remember(album.id, album.coverPaths, album.children) {
        collectAlbumCoverPaths(album)
    }
    val fallbackPaths = remember(album.id, album.summaryCoverFallbackPaths, album.children) {
        collectAlbumCoverFallbacks(album)
    }
    AlbumPathsCover(
        coverPaths = coverPaths,
        size = size,
        modifier = modifier,
        fallbackPaths = fallbackPaths,
    )
}

@Composable
internal fun AlbumPathsCover(
    coverPaths: List<String>,
    size: Dp? = null,
    modifier: Modifier = Modifier,
    fallbackPaths: Map<String, String> = emptyMap(),
) {
    val baseModifier = if (size != null) modifier.size(size) else modifier

    Box(
        modifier = baseModifier
            .clip(RoundedCornerShape(LocalAlbumRadius.Compact))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
    ) {
        val requestSize = if (size != null && size <= 64.dp) THUMB_REQUEST_SIZE_COVER else THUMB_REQUEST_SIZE_GRID
        if (coverPaths.isEmpty()) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.Center)
                    .size((size ?: 96.dp) * 0.55f),
            )
        } else if (coverPaths.size == 1) {
            CoverTileImage(
                path = coverPaths[0],
                fallbackPath = fallbackPaths[coverPaths[0]],
                requestSize = requestSize,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                val rows = coverPaths.take(4).chunked(2)
                rows.forEach { rowPaths ->
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        rowPaths.forEach { path ->
                            CoverTileImage(
                                path = path,
                                fallbackPath = fallbackPaths[path],
                                requestSize = requestSize,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                            )
                        }
                        repeat(2 - rowPaths.size) {
                            Spacer(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            )
                        }
                    }
                }
                repeat(2 - rows.size) {
                    Spacer(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    )
                }
            }
        }
    }
}

@Composable
private fun CoverTileImage(
    path: String,
    fallbackPath: String?,
    requestSize: Int,
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val effectiveFallback = fallbackPath?.takeIf { it.isNotBlank() && it != path }
    var loadStage by remember(path, effectiveFallback) { mutableIntStateOf(0) }
    var hasLoadError by remember(path, effectiveFallback) { mutableStateOf(false) }
    var reloadNonce by remember(path, effectiveFallback) { mutableIntStateOf(0) }
    val isExternalPath = com.renyxin.localalbum.core.storage.MediaLocator.isExternalPath(path)
    val appContainer = if (isExternalPath) {
        (context.applicationContext as? com.renyxin.localalbum.LocalAlbumApplication)?.container
    } else {
        null
    }
    val packRevision by (appContainer?.thumbPackStore?.revision?.collectAsState()
        ?: remember { mutableIntStateOf(0) })
    val onlineVersion by (appContainer?.storageBackendRegistry?.onlineVersion?.collectAsState()
        ?: remember { mutableIntStateOf(0) })
    LaunchedEffect(packRevision, onlineVersion) {
        if (isExternalPath && (loadStage == 2 || hasLoadError)) {
            loadStage = 0
            hasLoadError = false
            reloadNonce += 1
        }
    }
    val activePath = when (loadStage) {
        0 -> path
        1 -> effectiveFallback ?: path
        else -> null
    }
    if (activePath != null) {
        AsyncImage(
            model = coil.request.ImageRequest.Builder(context)
                .data(
                    com.renyxin.localalbum.core.storage.MediaCoilModel.forPath(
                        activePath,
                        com.renyxin.localalbum.core.thumbnail.ThumbnailIdentity.SIZE_GRID,
                    ),
                )
                .crossfade(true)
                .size(requestSize)
                .apply {
                    if (reloadNonce > 0) setParameter("reload", reloadNonce)
                }
                .build(),
            contentDescription = null,
            onState = { state ->
                when (state) {
                    is coil.compose.AsyncImagePainter.State.Success -> {
                        hasLoadError = false
                    }
                    is coil.compose.AsyncImagePainter.State.Error -> {
                        hasLoadError = true
                        loadStage = if (loadStage == 0 && effectiveFallback != null) 1 else 2
                    }
                    else -> Unit
                }
            },
            modifier = modifier,
            contentScale = ContentScale.Crop,
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.size(28.dp),
            )
        }
    }
}
