package com.renyxin.localalbum.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.automirrored.filled.LabelOff
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.model.SmartTagAvailability
import com.renyxin.localalbum.core.model.SmartTagKey
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.ui.EmptyStateView
import com.renyxin.localalbum.ui.LoadingStateView
import com.renyxin.localalbum.ui.components.MediaGridCell
import com.renyxin.localalbum.ui.components.MediaSelectionBottomBar
import com.renyxin.localalbum.ui.components.MediaSelectionTopBar
import com.renyxin.localalbum.ui.components.SelectionAction
import com.renyxin.localalbum.ui.components.TagColorDot
import com.renyxin.localalbum.ui.shareMultipleMediaFiles
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class SearchFilterType(val label: String) {
    ALL("全部"),
    IMAGES("图片"),
    VIDEOS("视频"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun SearchScreen(
    pagedSearch: (MediaSearchQuery) -> Flow<PagingData<MediaItem>>,
    cameraModels: List<String>,
    aigcModels: List<String> = emptyList(),
    userTags: List<UserTagDao.TagWithCount> = emptyList(),
    smartTagAvailability: SmartTagAvailability = SmartTagAvailability(),
    initialTagId: Long? = null,
    isStandaloneScreen: Boolean = false,
    onManageTags: (() -> Unit)? = null,
    onOpenTagsHub: (() -> Unit)? = null,
    optionalSearchMode: OptionalSearchModeState = OptionalSearchModeState.DISABLED,
    onSelectionModeChanged: (Boolean) -> Unit = {},
    onBatchTag: ((List<String>) -> Unit)? = null,
    onBatchAddToAlbum: ((List<String>) -> Unit)? = null,
    onBatchSetFavorite: ((List<String>, Boolean) -> Unit)? = null,
    onBatchTrash: ((List<String>) -> Unit)? = null,
    onRemoveTagFromFiles: ((tagId: Long, filePaths: List<String>) -> Unit)? = null,
    onBack: () -> Unit,
    onMediaClick: (MediaItem, MediaSearchQuery?, List<String>?, Long?) -> Unit,
) {
    val context = LocalContext.current
    // rememberSaveable：查看器返回后恢复搜索状态（离开组合时 remember 全部丢失）
    var query by rememberSaveable { mutableStateOf("") }
    var showFilters by rememberSaveable { mutableStateOf(false) }
    var typeFilter by rememberSaveable { mutableStateOf(SearchFilterType.ALL) }
    val optionalModeActive = optionalSearchMode.enabled &&
        optionalSearchMode.active &&
        optionalSearchMode.copy != null
    var showDateFromPicker by rememberSaveable { mutableStateOf(false) }
    var showDateToPicker by rememberSaveable { mutableStateOf(false) }
    var dateFrom by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var dateTo by rememberSaveable { mutableStateOf<LocalDate?>(null) }

    var cameraFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedSmartTagName by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTagIds by rememberSaveable(initialTagId) {
        mutableStateOf(if (initialTagId != null) listOf(initialTagId) else emptyList())
    }
    var tagMatchAll by rememberSaveable { mutableStateOf(true) }
    var aigcModelFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var onlyFavorite by rememberSaveable { mutableStateOf(false) }

    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingTrashPaths by remember { mutableStateOf<List<String>?>(null) }
    val isSelectionMode = selectedPaths.isNotEmpty()

    LaunchedEffect(isSelectionMode) {
        onSelectionModeChanged(isSelectionMode)
    }
    DisposableEffect(Unit) {
        onDispose { onSelectionModeChanged(false) }
    }

    val selectedSmartTag = remember(selectedSmartTagName) {
        selectedSmartTagName?.let { runCatching { SmartTagKey.valueOf(it) }.getOrNull() }
    }
    var sawNonEmptyUserTags by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(userTags) {
        if (userTags.isNotEmpty()) sawNonEmptyUserTags = true
    }
    val validTagIds = remember(selectedTagIds, userTags, initialTagId, sawNonEmptyUserTags) {
        when {
            selectedTagIds.isEmpty() -> emptyList()
            userTags.isEmpty() && initialTagId != null && !sawNonEmptyUserTags -> selectedTagIds
            else -> {
                val existing = userTags.mapTo(HashSet()) { it.tagId }
                selectedTagIds.filter { it in existing }
            }
        }
    }
    LaunchedEffect(validTagIds, selectedTagIds) {
        if (validTagIds != selectedTagIds) {
            selectedTagIds = validTagIds
        }
    }
    val domainFilter = selectedSmartTag?.mediaDomain
    val onlyAigc = selectedSmartTag?.onlyAigc == true

    // 关键词与纯筛选由 Room Paging 直接响应；仅在无自定义标签回退时触发可选搜索模式，并防查看器返回闪白重搜。
    val shouldRunOptionalSearch = optionalModeActive && validTagIds.isEmpty()
    LaunchedEffect(query, shouldRunOptionalSearch) {
        val trimmed = query.trim()
        if (shouldRunOptionalSearch && trimmed.isNotBlank()) {
            val alreadyLoadedSameQuery = optionalSearchMode.lastQuery == trimmed &&
                optionalSearchMode.status in setOf(
                    OptionalSearchStatus.SUCCESS,
                    OptionalSearchStatus.NO_RESULTS,
                    OptionalSearchStatus.UNAVAILABLE,
                    OptionalSearchStatus.SPACE_MISMATCH,
                )
            if (alreadyLoadedSameQuery) return@LaunchedEffect
            delay(300)
            optionalSearchMode.onSearch(trimmed)
        } else {
            if (optionalSearchMode.lastQuery.isNotEmpty() ||
                optionalSearchMode.status != OptionalSearchStatus.IDLE
            ) {
                optionalSearchMode.onClear()
            }
        }
    }

    // 可选索引在后台按批次发布；仅对 NO_INDEX 做有界重试（最多 5 次），绝不对 SPACE_MISMATCH 死循环。
    LaunchedEffect(query, shouldRunOptionalSearch, optionalSearchMode.status) {
        val trimmed = query.trim()
        if (
            shouldRunOptionalSearch &&
            trimmed.isNotBlank() &&
            optionalSearchMode.status == OptionalSearchStatus.NO_INDEX
        ) {
            repeat(5) { attempt ->
                delay(1_500L + attempt * 500L)
                if (optionalSearchMode.status != OptionalSearchStatus.NO_INDEX) return@LaunchedEffect
                optionalSearchMode.onSearch(trimmed)
            }
        }
    }

    val searchQuery = remember(
        query,
        typeFilter,
        dateFrom,
        dateTo,
        cameraFilter,
        domainFilter,
        aigcModelFilter,
        onlyAigc,
        onlyFavorite,
        validTagIds,
        tagMatchAll,
    ) {
        MediaSearchQuery(
            text = query,
            mediaType = when (typeFilter) {
                SearchFilterType.ALL -> null
                SearchFilterType.IMAGES -> MediaType.IMAGE
                SearchFilterType.VIDEOS -> MediaType.VIDEO
            },
            startMs = dateFrom?.atStartOfDay(ZoneId.systemDefault())?.toInstant()?.toEpochMilli(),
            endMs = dateTo?.plusDays(1)?.atStartOfDay(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()?.minus(1),
            model = cameraFilter,
            mediaDomain = domainFilter,
            aigcModel = aigcModelFilter,
            onlyAigc = onlyAigc,
            onlyFavorite = onlyFavorite,
            tagIds = validTagIds,
            tagMatchAll = tagMatchAll,
        )
    }
    val keywordItems = remember(searchQuery) { pagedSearch(searchQuery) }.collectAsLazyPagingItems()

    // edition 可选搜索模式保持有界列表；其筛选在内存同步生效。
    val filteredOptionalResults = remember(
        optionalSearchMode.results,
        typeFilter,
        dateFrom,
        dateTo,
        cameraFilter,
        domainFilter,
        aigcModelFilter,
        onlyAigc,
        onlyFavorite,
    ) {
        optionalSearchMode.results.filter { result ->
            val item = result.mediaItem
            val typeMatch = when (typeFilter) {
                SearchFilterType.ALL -> true
                SearchFilterType.IMAGES -> item.type == MediaType.IMAGE
                SearchFilterType.VIDEOS -> item.type == MediaType.VIDEO
            }
            val dateMatch = if (dateFrom != null || dateTo != null) {
                val itemDate = LocalDate.ofInstant(item.capturedAt, ZoneId.systemDefault())
                (dateFrom == null || !itemDate.isBefore(dateFrom)) &&
                    (dateTo == null || !itemDate.isAfter(dateTo))
            } else true
            val cameraMatch = cameraFilter == null || item.model == cameraFilter
            val domainMatch = domainFilter == null || item.mediaDomain.equals(domainFilter, ignoreCase = true)
            val aigcModelMatch = aigcModelFilter == null || item.aigcModel == aigcModelFilter
            val aigcOnlyMatch = !onlyAigc || !item.aigcModel.isNullOrBlank() || !item.aigcPrompt.isNullOrBlank()
            val favoriteMatch = !onlyFavorite || item.isFavorite
            typeMatch && dateMatch && cameraMatch && domainMatch && aigcModelMatch && aigcOnlyMatch && favoriteMatch
        }
    }

    val activeFilterCount = remember(
        typeFilter,
        dateFrom,
        dateTo,
        cameraFilter,
        selectedSmartTag,
        aigcModelFilter,
        onlyFavorite,
        validTagIds,
    ) {
        var count = 0
        if (typeFilter != SearchFilterType.ALL) count++
        if (dateFrom != null) count++
        if (dateTo != null) count++
        if (cameraFilter != null) count++
        if (selectedSmartTag != null) count++
        if (aigcModelFilter != null) count++
        if (onlyFavorite) count++
        count += validTagIds.size
        count
    }

    // 有文字输入、未勾选自定义标签且开启可选模式时展示可选搜索结果；勾选标签或纯筛选统一走 Room 分页。
    val useOptionalResults = optionalModeActive && query.isNotBlank() && validTagIds.isEmpty()
    val inResultsState = query.isNotBlank() || activeFilterCount > 0

    val initialOptionalPageSize = optionalSearchMode.initialPageSize.coerceAtLeast(20)
    val optionalLoadMoreStep = 60
    var sortOptionalByTime by rememberSaveable { mutableStateOf(false) }
    var visiblePrimaryLimit by rememberSaveable { mutableStateOf(initialOptionalPageSize) }
    var showExtendedResults by rememberSaveable { mutableStateOf(false) }
    var visibleExtendedLimit by rememberSaveable { mutableStateOf(initialOptionalPageSize) }
    val paginationSignature = "${query.trim()}|${optionalSearchMode.queryStrategy.name}|$activeFilterCount"
    var lastPaginationSignature by rememberSaveable { mutableStateOf(paginationSignature) }
    LaunchedEffect(paginationSignature, initialOptionalPageSize) {
        if (paginationSignature != lastPaginationSignature) {
            visiblePrimaryLimit = initialOptionalPageSize
            showExtendedResults = false
            visibleExtendedLimit = initialOptionalPageSize
            lastPaginationSignature = paginationSignature
        }
    }

    val highOptionalResults = remember(filteredOptionalResults) {
        filteredOptionalResults.filter { it.tier == OptionalSearchMatchTier.HIGH }
    }
    val relatedOptionalResults = remember(filteredOptionalResults) {
        filteredOptionalResults.filter { it.tier == OptionalSearchMatchTier.RELATED }
    }
    val extendedOptionalResults = remember(filteredOptionalResults) {
        filteredOptionalResults.filter { it.tier == OptionalSearchMatchTier.EXTENDED }
    }
    val primaryOptionalResults = remember(highOptionalResults, relatedOptionalResults) {
        highOptionalResults + relatedOptionalResults
    }
    val autoShowExtendedOnly = primaryOptionalResults.isEmpty() && extendedOptionalResults.isNotEmpty()

    val visibleHighOptional = remember(highOptionalResults, visiblePrimaryLimit) {
        highOptionalResults.take(visiblePrimaryLimit)
    }
    val visibleRelatedOptional = remember(relatedOptionalResults, visibleHighOptional, visiblePrimaryLimit) {
        val remaining = (visiblePrimaryLimit - visibleHighOptional.size).coerceAtLeast(0)
        relatedOptionalResults.take(remaining)
    }
    val visibleExtendedOptional = remember(
        extendedOptionalResults,
        autoShowExtendedOnly,
        showExtendedResults,
        visibleExtendedLimit,
    ) {
        if (autoShowExtendedOnly || showExtendedResults) {
            extendedOptionalResults.take(visibleExtendedLimit)
        } else {
            emptyList()
        }
    }
    val timeSortedOptionalPool = remember(
        primaryOptionalResults,
        extendedOptionalResults,
        autoShowExtendedOnly,
        showExtendedResults,
    ) {
        val source = when {
            autoShowExtendedOnly -> extendedOptionalResults
            showExtendedResults -> primaryOptionalResults + extendedOptionalResults
            else -> primaryOptionalResults
        }
        source.sortedByDescending { it.mediaItem.capturedAt }
    }
    val visibleTimeSortedOptional = remember(timeSortedOptionalPool, visiblePrimaryLimit) {
        timeSortedOptionalPool.take(visiblePrimaryLimit)
    }
    val displayedOptionalResults = remember(
        sortOptionalByTime,
        autoShowExtendedOnly,
        visibleHighOptional,
        visibleRelatedOptional,
        visibleExtendedOptional,
        visibleTimeSortedOptional,
    ) {
        when {
            sortOptionalByTime -> visibleTimeSortedOptional
            autoShowExtendedOnly -> visibleExtendedOptional
            else -> visibleHighOptional + visibleRelatedOptional + visibleExtendedOptional
        }
    }

    fun clearAllFiltersOnly() {
        typeFilter = SearchFilterType.ALL
        dateFrom = null
        dateTo = null
        cameraFilter = null
        selectedSmartTagName = null
        selectedTagIds = emptyList()
        tagMatchAll = true
        aigcModelFilter = null
        onlyFavorite = false
    }

    fun clearAllSearchState() {
        query = ""
        showFilters = false
        selectedPaths = emptySet()
        clearAllFiltersOnly()
        optionalSearchMode.onClear()
    }

    // 返回优先级：1) 退出多选  2) 收起高级筛选面板  3) 主 Tab 结果态退回搜索起始页
    BackHandler(enabled = isSelectionMode) {
        selectedPaths = emptySet()
    }
    BackHandler(enabled = !isSelectionMode && showFilters) {
        showFilters = false
    }
    BackHandler(enabled = !isSelectionMode && !showFilters && !isStandaloneScreen && inResultsState) {
        clearAllSearchState()
    }

    pendingTrashPaths?.let { pathsToTrash ->
        AlertDialog(
            onDismissRequest = { pendingTrashPaths = null },
            title = { Text("移入回收站") },
            text = { Text("确定要将选中的 ${pathsToTrash.size} 项移入回收站吗？30 天内可在回收站恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onBatchTrash?.invoke(pathsToTrash)
                        selectedPaths = emptySet()
                        pendingTrashPaths = null
                    },
                ) {
                    Text("移入回收站", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingTrashPaths = null }) { Text("取消") }
            },
        )
    }

    val loadedSelectablePaths = remember(
        useOptionalResults,
        displayedOptionalResults,
        keywordItems.itemSnapshotList.items,
    ) {
        if (useOptionalResults) {
            displayedOptionalResults.map { it.mediaItem.filePath }
        } else {
            keywordItems.itemSnapshotList.items.map { it.filePath }
        }
    }

    // Date picker dialogs（Material 3 DatePicker 使用 UTC 零点毫秒，必须按 ZoneOffset.UTC 互转，避免负偏移时区少一天）
    if (showDateFromPicker) {
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = dateFrom?.atStartOfDay(java.time.ZoneOffset.UTC)?.toInstant()?.toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showDateFromPicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { millis ->
                        dateFrom = Instant.ofEpochMilli(millis).atZone(java.time.ZoneOffset.UTC).toLocalDate()
                    }
                    showDateFromPicker = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showDateFromPicker = false }) { Text("取消") }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (showDateToPicker) {
        val datePickerState = rememberDatePickerState(
            initialSelectedDateMillis = dateTo?.atStartOfDay(java.time.ZoneOffset.UTC)?.toInstant()?.toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showDateToPicker = false },
            confirmButton = {
                TextButton(onClick = {
                    datePickerState.selectedDateMillis?.let { millis ->
                        dateTo = Instant.ofEpochMilli(millis).atZone(java.time.ZoneOffset.UTC).toLocalDate()
                    }
                    showDateToPicker = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showDateToPicker = false }) { Text("取消") }
            },
        ) {
            DatePicker(state = datePickerState)
        }
    }

    Scaffold(
        contentWindowInsets = if (isStandaloneScreen) {
            androidx.compose.material3.ScaffoldDefaults.contentWindowInsets
        } else {
            androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)
        },
        topBar = {
            if (isSelectionMode) {
                val allLoadedSelected = loadedSelectablePaths.isNotEmpty() &&
                    loadedSelectablePaths.all { it in selectedPaths }
                MediaSelectionTopBar(
                    selectedCount = selectedPaths.size,
                    onClose = { selectedPaths = emptySet() },
                    isAllSelected = allLoadedSelected,
                    windowInsets = if (isStandaloneScreen) {
                        androidx.compose.material3.TopAppBarDefaults.windowInsets
                    } else {
                        androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0)
                    },
                    onToggleSelectAll = if (loadedSelectablePaths.isNotEmpty()) {
                        {
                            selectedPaths = if (allLoadedSelected) {
                                emptySet()
                            } else {
                                loadedSelectablePaths.toCollection(LinkedHashSet())
                            }
                        }
                    } else {
                        null
                    },
                )
            } else {
            Surface(
                shadowElevation = 2.dp,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = LocalAlbumSpacing.Small, vertical = LocalAlbumSpacing.Small),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (inResultsState) {
                            IconButton(onClick = { clearAllSearchState() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回搜索首页")
                            }
                        } else if (isStandaloneScreen) {
                            IconButton(onClick = onBack) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                            }
                        } else {
                            Spacer(Modifier.width(LocalAlbumSpacing.XSmall))
                        }
                        TextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.weight(1f),
                            placeholder = {
                                Text(
                                    text = when {
                                        optionalModeActive -> requireNotNull(optionalSearchMode.copy).activePlaceholder
                                        optionalSearchMode.enabled -> "搜文件名、标签、人物或 OCR"
                                        else -> "搜文件名、标签或路径"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    IconButton(onClick = {
                                        query = ""
                                        optionalSearchMode.onClear()
                                    }) {
                                        Icon(Icons.Default.Clear, contentDescription = "清除")
                                    }
                                }
                            } else {
                                null
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(24.dp),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                            ),
                        )
                        Spacer(Modifier.width(LocalAlbumSpacing.XSmall))
                        IconButton(onClick = { showFilters = !showFilters }) {
                            BadgedBox(
                                badge = {
                                    if (activeFilterCount > 0) {
                                        Badge { Text("$activeFilterCount") }
                                    }
                                },
                            ) {
                                Icon(
                                    Icons.Default.FilterList,
                                    contentDescription = "过滤",
                                    tint = if (activeFilterCount > 0 || showFilters) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    // 活跃筛选条：无论是否展开高级面板，都清晰呈现当前已选标签与条件，支持一键取消或清空
                    AnimatedVisibility(visible = activeFilterCount > 0) {
                        val tagById = remember(userTags) { userTags.associateBy { it.tagId } }
                        LazyRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = LocalAlbumSpacing.XSmall),
                            contentPadding = PaddingValues(horizontal = LocalAlbumSpacing.Medium),
                            horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            validTagIds.forEach { tagId ->
                                val tag = tagById[tagId]
                                item(key = "active-tag-$tagId") {
                                    InputChip(
                                        selected = true,
                                        onClick = { selectedTagIds = validTagIds - tagId },
                                        label = { Text("#${tag?.name ?: tagId}") },
                                        leadingIcon = { TagColorDot(colorHex = tag?.colorHex) },
                                        trailingIcon = {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "移除标签筛选",
                                                modifier = Modifier.size(14.dp),
                                            )
                                        },
                                    )
                                }
                            }
                            if (!showFilters && validTagIds.size >= 2) {
                                item(key = "active-and-or") {
                                    FilterChip(
                                        selected = tagMatchAll,
                                        onClick = { tagMatchAll = !tagMatchAll },
                                        label = { Text(if (tagMatchAll) "满足全部 (AND)" else "满足任一 (OR)") },
                                    )
                                }
                            }
                            selectedSmartTag?.let { key ->
                                item(key = "active-smart-${key.name}") {
                                    InputChip(
                                        selected = true,
                                        onClick = { selectedSmartTagName = null },
                                        label = { Text(key.label) },
                                        leadingIcon = {
                                            Icon(Icons.Default.AutoAwesome, null, modifier = Modifier.size(14.dp))
                                        },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, contentDescription = "移除智能标签", modifier = Modifier.size(14.dp))
                                        },
                                    )
                                }
                            }
                            if (typeFilter != SearchFilterType.ALL) {
                                item(key = "active-type") {
                                    InputChip(
                                        selected = true,
                                        onClick = { typeFilter = SearchFilterType.ALL },
                                        label = { Text(typeFilter.label) },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, contentDescription = "移除类型筛选", modifier = Modifier.size(14.dp))
                                        },
                                    )
                                }
                            }
                            if (onlyFavorite) {
                                item(key = "active-favorite") {
                                    InputChip(
                                        selected = true,
                                        onClick = { onlyFavorite = false },
                                        label = { Text("仅收藏") },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, contentDescription = "移除仅收藏", modifier = Modifier.size(14.dp))
                                        },
                                    )
                                }
                            }
                            if (dateFrom != null || dateTo != null) {
                                item(key = "active-date") {
                                    val dateLabel = buildString {
                                        dateFrom?.let { append(formatLocalDate(it)) }
                                        append(" ~ ")
                                        dateTo?.let { append(formatLocalDate(it)) }
                                    }.trim()
                                    InputChip(
                                        selected = true,
                                        onClick = {
                                            dateFrom = null
                                            dateTo = null
                                        },
                                        label = { Text(dateLabel) },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, contentDescription = "清除日期", modifier = Modifier.size(14.dp))
                                        },
                                    )
                                }
                            }
                            cameraFilter?.let { cam ->
                                item(key = "active-cam") {
                                    InputChip(
                                        selected = true,
                                        onClick = { cameraFilter = null },
                                        label = { Text(cam, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, contentDescription = "移除设备", modifier = Modifier.size(14.dp))
                                        },
                                    )
                                }
                            }
                            aigcModelFilter?.let { model ->
                                item(key = "active-aigc") {
                                    InputChip(
                                        selected = true,
                                        onClick = { aigcModelFilter = null },
                                        label = { Text(model, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        trailingIcon = {
                                            Icon(Icons.Default.Close, contentDescription = "移除模型", modifier = Modifier.size(14.dp))
                                        },
                                    )
                                }
                            }
                            item(key = "active-clear-all") {
                                TextButton(onClick = { clearAllFiltersOnly() }) {
                                    Text("清空")
                                }
                            }
                        }
                    }

                    if (optionalSearchMode.enabled && optionalSearchMode.copy != null) {
                        val copy = optionalSearchMode.copy
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 1.dp,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = LocalAlbumSpacing.Standard, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    tint = if (optionalModeActive) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(LocalAlbumSpacing.Small))
                                Text(
                                    text = copy.modeLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (optionalModeActive) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = if (optionalModeActive) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                Spacer(Modifier.width(LocalAlbumSpacing.XSmall))
                                Text(
                                    text = if (optionalModeActive) {
                                        copy.activeModeDescription
                                    } else {
                                        copy.inactiveModeDescription
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Switch(
                                    checked = optionalModeActive,
                                    onCheckedChange = optionalSearchMode.onActiveChange,
                                )
                            }
                        }
                    }

                    // Advanced filter panel
                    AnimatedVisibility(
                        visible = showFilters,
                        enter = expandVertically(),
                        exit = shrinkVertically(),
                    ) {
                        val availableSmartTags = remember(smartTagAvailability) {
                            smartTagAvailability.availableSearchTags()
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 1.dp,
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 340.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(LocalAlbumSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Medium),
                            ) {
                                // Type & favorite toggles
                                Text("媒体类型与属性", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    SearchFilterType.entries.forEach { ft ->
                                        FilterChip(
                                            selected = typeFilter == ft,
                                            onClick = { typeFilter = ft },
                                            label = { Text(ft.label) },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = when (ft) {
                                                        SearchFilterType.ALL -> Icons.Default.Search
                                                        SearchFilterType.IMAGES -> Icons.Default.Image
                                                        SearchFilterType.VIDEOS -> Icons.Default.Videocam
                                                    },
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            },
                                        )
                                    }
                                    FilterChip(
                                        selected = onlyFavorite,
                                        onClick = { onlyFavorite = !onlyFavorite },
                                        label = { Text("仅收藏") },
                                    )
                                }

                                // 统一标签筛选区：用户自定义标签（支持多选 AND/OR）+ 有数据的智能标签（✨）
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "标签筛选（自定义 + 智能）",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (validTagIds.size >= 2) {
                                        FilterChip(
                                            selected = tagMatchAll,
                                            onClick = { tagMatchAll = !tagMatchAll },
                                            label = { Text(if (tagMatchAll) "满足全部 (AND)" else "满足任一 (OR)") },
                                        )
                                    }
                                    if (onOpenTagsHub != null || onManageTags != null) {
                                        TextButton(onClick = { (onOpenTagsHub ?: onManageTags)?.invoke() }) {
                                            Text("管理")
                                        }
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    userTags.forEach { tag ->
                                        val selected = tag.tagId in validTagIds
                                        FilterChip(
                                            selected = selected,
                                            onClick = {
                                                selectedTagIds = if (selected) validTagIds - tag.tagId else validTagIds + tag.tagId
                                            },
                                            label = {
                                                Text(if (tag.mediaCount > 0) "${tag.name} ${tag.mediaCount}" else tag.name)
                                            },
                                            leadingIcon = { TagColorDot(colorHex = tag.colorHex) },
                                        )
                                    }
                                    availableSmartTags.forEach { key ->
                                        FilterChip(
                                            selected = selectedSmartTag == key,
                                            onClick = {
                                                selectedSmartTagName = if (selectedSmartTag == key) null else key.name
                                            },
                                            label = { Text(key.label) },
                                            leadingIcon = {
                                                Icon(
                                                    Icons.Default.AutoAwesome,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                            },
                                        )
                                    }
                                    if (userTags.isEmpty() && availableSmartTags.isEmpty()) {
                                        Text(
                                            text = "暂无自定义标签或智能标签，点击右侧「管理」即可新建标签",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                // AIGC model filter
                                if (aigcModels.isNotEmpty()) {
                                    Text("AIGC 模型", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilterChip(
                                            selected = aigcModelFilter == null,
                                            onClick = { aigcModelFilter = null },
                                            label = { Text("全部") },
                                        )
                                        aigcModels.forEach { model ->
                                            FilterChip(
                                                selected = aigcModelFilter == model,
                                                onClick = { aigcModelFilter = if (aigcModelFilter == model) null else model },
                                                label = { Text(model, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                            )
                                        }
                                    }
                                }

                                // Date range filter
                                Text("拍摄日期范围", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                ) {
                                    FilterChip(
                                        selected = dateFrom != null,
                                        onClick = { showDateFromPicker = true },
                                        label = {
                                            Text(
                                                if (dateFrom != null) "从: ${formatLocalDate(dateFrom!!)}"
                                                else "开始日期"
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(Icons.Default.CalendarMonth, contentDescription = null, modifier = Modifier.size(16.dp))
                                        },
                                        trailingIcon = if (dateFrom != null) {
                                            {
                                                IconButton(
                                                    onClick = { dateFrom = null },
                                                    modifier = Modifier.size(24.dp),
                                                ) { Icon(Icons.Default.Clear, "清除", modifier = Modifier.size(14.dp)) }
                                            }
                                        } else null,
                                    )
                                    FilterChip(
                                        selected = dateTo != null,
                                        onClick = { showDateToPicker = true },
                                        label = {
                                            Text(
                                                if (dateTo != null) "至: ${formatLocalDate(dateTo!!)}"
                                                else "结束日期"
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(Icons.Default.CalendarMonth, contentDescription = null, modifier = Modifier.size(16.dp))
                                        },
                                        trailingIcon = if (dateTo != null) {
                                            {
                                                IconButton(
                                                    onClick = { dateTo = null },
                                                    modifier = Modifier.size(24.dp),
                                                ) { Icon(Icons.Default.Clear, "清除", modifier = Modifier.size(14.dp)) }
                                            }
                                        } else null,
                                    )
                                }

                                // Camera model filter
                                if (cameraModels.isNotEmpty()) {
                                    Text("拍摄设备", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilterChip(
                                            selected = cameraFilter == null,
                                            onClick = { cameraFilter = null },
                                            label = { Text("全部") },
                                        )
                                        cameraModels.forEach { model ->
                                            FilterChip(
                                                selected = cameraFilter == model,
                                                onClick = { cameraFilter = if (cameraFilter == model) null else model },
                                                label = { Text(model, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                                leadingIcon = {
                                                    Icon(Icons.Default.CameraAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                                },
                                            )
                                        }
                                    }
                                }

                                // Reset all filters
                                if (activeFilterCount > 0) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        TextButton(onClick = { clearAllFiltersOnly() }) {
                                            Text("重置全部过滤条件")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        },
        bottomBar = {
            if (isSelectionMode) {
                val paths = selectedPaths.toList()
                val singleTagId = validTagIds.singleOrNull()?.takeIf { query.isBlank() }
                val actions = buildList {
                    if (singleTagId != null && onRemoveTagFromFiles != null) {
                        add(
                            SelectionAction(
                                label = "移出标签",
                                icon = Icons.AutoMirrored.Filled.LabelOff,
                                contentDescription = "移出标签",
                                onClick = {
                                    onRemoveTagFromFiles(singleTagId, paths)
                                    selectedPaths = emptySet()
                                },
                            ),
                        )
                    }
                    if (onBatchTag != null) {
                        add(
                            SelectionAction(
                                label = "打标",
                                icon = Icons.AutoMirrored.Filled.Label,
                                contentDescription = "批量打标",
                                onClick = {
                                    onBatchTag(paths)
                                    selectedPaths = emptySet()
                                },
                            ),
                        )
                    }
                    if (onBatchAddToAlbum != null) {
                        add(
                            SelectionAction(
                                label = "分类",
                                icon = Icons.Default.CollectionsBookmark,
                                contentDescription = "加入自定义分类",
                                onClick = {
                                    onBatchAddToAlbum(paths)
                                    selectedPaths = emptySet()
                                },
                            ),
                        )
                    }
                    if (singleTagId != null && onBatchTrash != null) {
                        add(
                            SelectionAction(
                                label = "删除",
                                icon = Icons.Default.Delete,
                                contentDescription = "批量移入回收站",
                                isDestructive = true,
                                onClick = { pendingTrashPaths = paths },
                            ),
                        )
                    }
                    if (onBatchSetFavorite != null) {
                        add(
                            SelectionAction(
                                label = "收藏",
                                icon = Icons.Default.Favorite,
                                contentDescription = "批量收藏",
                                onClick = {
                                    onBatchSetFavorite(paths, true)
                                    selectedPaths = emptySet()
                                },
                            ),
                        )
                    }
                    add(
                        SelectionAction(
                            label = "分享",
                            icon = Icons.Default.Share,
                            contentDescription = "批量分享",
                            onClick = {
                                shareMultipleMediaFiles(context, paths)
                                selectedPaths = emptySet()
                            },
                        ),
                    )
                    if (singleTagId == null && onBatchTrash != null) {
                        add(
                            SelectionAction(
                                label = "删除",
                                icon = Icons.Default.Delete,
                                contentDescription = "批量移入回收站",
                                isDestructive = true,
                                onClick = { pendingTrashPaths = paths },
                            ),
                        )
                    }
                }
                MediaSelectionBottomBar(actions = actions)
            }
        },
    ) { padding ->
        // 仅在既无查询词又无任何筛选条件时显示空引导页；勾选筛选条件后支持直接浏览结果。
        if (query.isBlank() && activeFilterCount == 0) {
            val availableSmartTags = remember(smartTagAvailability) {
                smartTagAvailability.availableSearchTags()
            }
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(48.dp))
                Icon(
                    imageVector = if (optionalModeActive) Icons.Default.AutoAwesome else Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(56.dp),
                )
                Spacer(Modifier.height(LocalAlbumSpacing.Standard))
                Text(
                    text = if (optionalModeActive) {
                        requireNotNull(optionalSearchMode.copy).emptyTitle
                    } else {
                        "输入关键词或点选下方标签查找媒体"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = LocalAlbumSpacing.Large),
                )
                Spacer(Modifier.height(LocalAlbumSpacing.XSmall))
                Text(
                    text = if (optionalModeActive) {
                        requireNotNull(optionalSearchMode.copy).emptyDescription
                    } else {
                        "支持多词精确交集，可直接搜自定义标签名、文件名、设备、日期或组合多标签筛选"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = LocalAlbumSpacing.Large),
                )

                // 统一快捷标签入口（用户自定义标签优先 + 有数据的智能标签 + 视频/收藏）
                Spacer(Modifier.height(LocalAlbumSpacing.Large))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = LocalAlbumSpacing.Standard),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "按标签快速筛选",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    if (onOpenTagsHub != null || onManageTags != null) {
                        TextButton(onClick = { (onOpenTagsHub ?: onManageTags)?.invoke() }) {
                            Text(if (onOpenTagsHub != null) "标签页" else "管理标签")
                        }
                    }
                }
                Spacer(Modifier.height(LocalAlbumSpacing.Small))
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = LocalAlbumSpacing.Standard),
                    horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                ) {
                    userTags.take(12).forEach { tag ->
                        AssistChip(
                            onClick = { selectedTagIds = listOf(tag.tagId) },
                            label = {
                                Text(if (tag.mediaCount > 0) "${tag.name} ${tag.mediaCount}" else tag.name)
                            },
                            leadingIcon = { TagColorDot(colorHex = tag.colorHex) },
                        )
                    }
                    availableSmartTags.forEach { key ->
                        AssistChip(
                            onClick = { selectedSmartTagName = key.name },
                            label = { Text(key.label) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                        )
                    }
                    AssistChip(
                        onClick = { typeFilter = SearchFilterType.VIDEOS },
                        label = { Text("视频") },
                    )
                    AssistChip(
                        onClick = { onlyFavorite = true },
                        label = { Text("收藏") },
                    )
                }

                // 可选模式可由 edition 提供快捷搜索建议，Lite 不注册该入口。
                if (optionalModeActive) {
                    val copy = requireNotNull(optionalSearchMode.copy)
                    Spacer(Modifier.height(LocalAlbumSpacing.Large))
                    Text(
                        text = copy.suggestionsTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = LocalAlbumSpacing.Standard),
                    )
                    Spacer(Modifier.height(LocalAlbumSpacing.Small))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = LocalAlbumSpacing.Standard),
                        horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                        verticalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                    ) {
                        copy.suggestions.forEach { word ->
                            AssistChip(
                                // 仅更新 query，由 LaunchedEffect 统一防抖执行，避免点击时双重并发搜索
                                onClick = { query = word },
                                label = { Text(word) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.AutoAwesome,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large))
            }
            return@Scaffold
        }

        val isKeywordLoading = !useOptionalResults &&
            keywordItems.itemCount == 0 &&
            keywordItems.loadState.refresh is androidx.paging.LoadState.Loading
        if (isKeywordLoading) {
            LoadingStateView(
                message = "正在搜索…",
                modifier = Modifier.padding(padding),
            )
            return@Scaffold
        }

        if (
            useOptionalResults &&
            optionalSearchMode.status == OptionalSearchStatus.SEARCHING &&
            filteredOptionalResults.isEmpty()
        ) {
            LoadingStateView(
                message = requireNotNull(optionalSearchMode.copy).loadingTitle,
                modifier = Modifier.padding(padding),
            )
            return@Scaffold
        }

        val noResults = if (useOptionalResults) {
            filteredOptionalResults.isEmpty()
        } else {
            keywordItems.itemCount == 0 && keywordItems.loadState.refresh !is androidx.paging.LoadState.Loading
        }
        if (noResults) {
            val (titleText, subText) = if (useOptionalResults) {
                val copy = requireNotNull(optionalSearchMode.copy)
                when (optionalSearchMode.status) {
                    OptionalSearchStatus.UNAVAILABLE ->
                        copy.unavailableTitle to copy.unavailableDescription
                    OptionalSearchStatus.SPACE_MISMATCH ->
                        copy.spaceMismatchTitle.ifBlank { copy.noIndexTitle } to
                            copy.spaceMismatchDescription.ifBlank { copy.noIndexDescription }
                    OptionalSearchStatus.NO_INDEX ->
                        copy.noIndexTitle to copy.noIndexDescription
                    OptionalSearchStatus.NO_RESULTS ->
                        copy.noResultsTitleTemplate.replace("{query}", query) to copy.noResultsDescription
                    OptionalSearchStatus.SUCCESS ->
                        "当前筛选条件下无匹配结果" to
                            if (activeFilterCount > 0) "已启用 $activeFilterCount 个过滤条件，请尝试调整或重置" else ""
                    else ->
                        copy.fallbackNoResultsTitleTemplate.replace("{query}", query) to
                            copy.fallbackNoResultsDescription
                }
            } else {
                val header = if (query.isNotBlank()) "未找到匹配 \"$query\" 的媒体" else "当前筛选条件下暂无媒体"
                header to if (activeFilterCount > 0) "当前有 $activeFilterCount 个活跃过滤条件，请尝试调整或重置" else ""
            }
            EmptyStateView(
                icon = if (useOptionalResults) Icons.Default.AutoAwesome else Icons.Default.Search,
                title = titleText,
                description = subText,
                actionLabel = if (activeFilterCount > 0) "重置过滤条件" else null,
                onAction = if (activeFilterCount > 0) ({ clearAllFiltersOnly() }) else null,
                modifier = Modifier.padding(padding),
            )
            return@Scaffold
        }

        val resultSummaryText = if (useOptionalResults) {
            val base = when {
                highOptionalResults.isNotEmpty() && relatedOptionalResults.isNotEmpty() ->
                    "高度匹配 ${highOptionalResults.size} · 相关 ${relatedOptionalResults.size}"
                primaryOptionalResults.isNotEmpty() ->
                    "共 ${primaryOptionalResults.size} 项相关"
                else ->
                    "低置信度参考 ${extendedOptionalResults.size} 项"
            }
            if (!autoShowExtendedOnly && extendedOptionalResults.isNotEmpty() && !showExtendedResults) {
                "$base（+${extendedOptionalResults.size} 扩展）"
            } else {
                base
            }
        } else if (keywordItems.loadState.append.endOfPaginationReached) {
            "共 ${keywordItems.itemCount} 项结果"
        } else {
            "已加载 ${keywordItems.itemCount}+ 项结果"
        }

        val displayedOptionalPaths = remember(displayedOptionalResults) {
            displayedOptionalResults.map { it.mediaItem.filePath }
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(
                start = LocalAlbumSpacing.XSmall,
                end = LocalAlbumSpacing.XSmall,
                top = LocalAlbumSpacing.XSmall,
                bottom = if (isSelectionMode) {
                    LocalAlbumSpacing.XSmall
                } else {
                    LocalAlbumSpacing.FloatingProgressClearance + LocalAlbumSpacing.Large
                },
            ),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (useOptionalResults) {
                item(span = { GridItemSpan(3) }, key = "search-results-toolbar") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = LocalAlbumSpacing.Small, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = resultSummaryText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { sortOptionalByTime = !sortOptionalByTime },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier
                                    .heightIn(min = 32.dp)
                                    .testTag("search_sort_toggle"),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.SwapVert,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (sortOptionalByTime) "时间最新" else "按相关度",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }

                        val strategyCallback = optionalSearchMode.onQueryStrategyChange
                        val isRefreshing = optionalSearchMode.status == OptionalSearchStatus.SEARCHING
                        if (strategyCallback != null) {
                            val modeCopy = requireNotNull(optionalSearchMode.copy)
                            val textMatchedCount = remember(filteredOptionalResults) {
                                filteredOptionalResults.count { it.isTextMatched }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(LocalAlbumSpacing.Small),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                FilterChip(
                                    selected = optionalSearchMode.queryStrategy == OptionalSearchQueryStrategy.HYBRID,
                                    onClick = { strategyCallback(OptionalSearchQueryStrategy.HYBRID) },
                                    label = {
                                        Text(
                                            if (optionalSearchMode.queryStrategy == OptionalSearchQueryStrategy.HYBRID &&
                                                textMatchedCount > 0
                                            ) {
                                                "${modeCopy.hybridStrategyLabel}（含文字 $textMatchedCount）"
                                            } else {
                                                modeCopy.hybridStrategyLabel
                                            },
                                        )
                                    },
                                    modifier = Modifier.testTag("search_strategy_hybrid"),
                                )
                                FilterChip(
                                    selected = optionalSearchMode.queryStrategy == OptionalSearchQueryStrategy.VISUAL_ONLY,
                                    onClick = { strategyCallback(OptionalSearchQueryStrategy.VISUAL_ONLY) },
                                    label = { Text(modeCopy.visualOnlyStrategyLabel) },
                                    modifier = Modifier.testTag("search_strategy_visual_only"),
                                )
                                if (isRefreshing) {
                                    Text(
                                        text = "刷新中…",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        maxLines = 1,
                                    )
                                } else if (optionalSearchMode.queryStrategy == OptionalSearchQueryStrategy.HYBRID &&
                                    textMatchedCount == 0
                                ) {
                                    Text(
                                        text = "本次仅视觉命中",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        if (isRefreshing) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 2.dp)
                                    .testTag("search_refreshing_indicator"),
                            )
                        }
                    }
                }

                if (sortOptionalByTime) {
                    items(
                        items = visibleTimeSortedOptional,
                        key = { "opt_time_${it.mediaItem.filePath}" },
                    ) { result ->
                        OptionalResultGridCell(
                            result = result,
                            isSelected = result.mediaItem.filePath in selectedPaths,
                            inSelectionMode = isSelectionMode,
                            showRawRelevancePercent = optionalSearchMode.showRawRelevancePercent,
                            onClick = {
                                val path = result.mediaItem.filePath
                                if (isSelectionMode) {
                                    selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                } else {
                                    onMediaClick(result.mediaItem, null, displayedOptionalPaths, result.initialSeekMs)
                                }
                            },
                            onLongClick = {
                                val path = result.mediaItem.filePath
                                selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                            },
                        )
                    }
                    val hasMoreTime = timeSortedOptionalPool.size > visibleTimeSortedOptional.size
                    if (hasMoreTime) {
                        item(span = { GridItemSpan(3) }, key = "search-load-more-time") {
                            OutlinedButton(
                                onClick = { visiblePrimaryLimit += optionalLoadMoreStep },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small)
                                    .testTag("search_load_more_primary"),
                            ) {
                                Text("加载更多（已显示 ${visibleTimeSortedOptional.size} / ${timeSortedOptionalPool.size} 项）")
                            }
                        }
                    } else if (!autoShowExtendedOnly && extendedOptionalResults.isNotEmpty()) {
                        item(span = { GridItemSpan(3) }, key = "search-toggle-extended-time") {
                            TextButton(
                                onClick = { showExtendedResults = !showExtendedResults },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = LocalAlbumSpacing.Standard)
                                    .testTag("search_toggle_extended"),
                            ) {
                                Icon(
                                    imageVector = if (showExtendedResults) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (showExtendedResults) "收起弱相关结果"
                                    else "查看更多弱相关结果（${extendedOptionalResults.size} 项）",
                                )
                            }
                        }
                    }
                } else if (autoShowExtendedOnly) {
                    item(span = { GridItemSpan(3) }, key = "section-header-extended-only") {
                        OptionalSectionHeader(
                            title = "低置信度参考（${extendedOptionalResults.size}）",
                            tag = "section_header_extended",
                        )
                    }
                    items(
                        items = visibleExtendedOptional,
                        key = { "opt_ext_only_${it.mediaItem.filePath}" },
                    ) { result ->
                        OptionalResultGridCell(
                            result = result,
                            isSelected = result.mediaItem.filePath in selectedPaths,
                            inSelectionMode = isSelectionMode,
                            showRawRelevancePercent = optionalSearchMode.showRawRelevancePercent,
                            onClick = {
                                val path = result.mediaItem.filePath
                                if (isSelectionMode) {
                                    selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                } else {
                                    onMediaClick(result.mediaItem, null, displayedOptionalPaths, result.initialSeekMs)
                                }
                            },
                            onLongClick = {
                                val path = result.mediaItem.filePath
                                selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                            },
                        )
                    }
                    if (extendedOptionalResults.size > visibleExtendedOptional.size) {
                        item(span = { GridItemSpan(3) }, key = "search-load-more-extended-only") {
                            OutlinedButton(
                                onClick = { visibleExtendedLimit += optionalLoadMoreStep },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small)
                                    .testTag("search_load_more_extended"),
                            ) {
                                Text("加载更多（已显示 ${visibleExtendedOptional.size} / ${extendedOptionalResults.size} 项）")
                            }
                        }
                    }
                } else {
                    val showHighHeader = highOptionalResults.isNotEmpty() &&
                        (relatedOptionalResults.isNotEmpty() || extendedOptionalResults.isNotEmpty())
                    if (showHighHeader) {
                        item(span = { GridItemSpan(3) }, key = "section-header-high") {
                            OptionalSectionHeader(
                                title = "高度匹配（${highOptionalResults.size}）",
                                tag = "section_header_high",
                            )
                        }
                    }
                    items(
                        items = visibleHighOptional,
                        key = { "opt_high_${it.mediaItem.filePath}" },
                    ) { result ->
                        OptionalResultGridCell(
                            result = result,
                            isSelected = result.mediaItem.filePath in selectedPaths,
                            inSelectionMode = isSelectionMode,
                            showRawRelevancePercent = optionalSearchMode.showRawRelevancePercent,
                            onClick = {
                                val path = result.mediaItem.filePath
                                if (isSelectionMode) {
                                    selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                } else {
                                    onMediaClick(result.mediaItem, null, displayedOptionalPaths, result.initialSeekMs)
                                }
                            },
                            onLongClick = {
                                val path = result.mediaItem.filePath
                                selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                            },
                        )
                    }

                    if (visibleRelatedOptional.isNotEmpty()) {
                        item(span = { GridItemSpan(3) }, key = "section-header-related") {
                            OptionalSectionHeader(
                                title = "相关结果（${relatedOptionalResults.size}）",
                                tag = "section_header_related",
                            )
                        }
                        items(
                            items = visibleRelatedOptional,
                            key = { "opt_rel_${it.mediaItem.filePath}" },
                        ) { result ->
                            OptionalResultGridCell(
                                result = result,
                                isSelected = result.mediaItem.filePath in selectedPaths,
                                inSelectionMode = isSelectionMode,
                                showRawRelevancePercent = optionalSearchMode.showRawRelevancePercent,
                                onClick = {
                                    val path = result.mediaItem.filePath
                                    if (isSelectionMode) {
                                        selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                    } else {
                                        onMediaClick(result.mediaItem, null, displayedOptionalPaths, result.initialSeekMs)
                                    }
                                },
                                onLongClick = {
                                    val path = result.mediaItem.filePath
                                    selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                },
                            )
                        }
                    }

                    val shownPrimaryCount = visibleHighOptional.size + visibleRelatedOptional.size
                    val hasMorePrimary = primaryOptionalResults.size > shownPrimaryCount
                    if (hasMorePrimary) {
                        item(span = { GridItemSpan(3) }, key = "search-load-more-primary") {
                            OutlinedButton(
                                onClick = { visiblePrimaryLimit += optionalLoadMoreStep },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small)
                                    .testTag("search_load_more_primary"),
                            ) {
                                Text("加载更多（已显示 $shownPrimaryCount / ${primaryOptionalResults.size} 项）")
                            }
                        }
                    } else if (extendedOptionalResults.isNotEmpty()) {
                        if (!showExtendedResults) {
                            item(span = { GridItemSpan(3) }, key = "search-toggle-extended") {
                                OutlinedButton(
                                    onClick = { showExtendedResults = true },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small)
                                        .testTag("search_toggle_extended"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ExpandMore,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("查看更多弱相关结果（${extendedOptionalResults.size} 项）")
                                }
                            }
                        } else {
                            item(span = { GridItemSpan(3) }, key = "section-header-extended") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = LocalAlbumSpacing.Small,
                                            end = LocalAlbumSpacing.XSmall,
                                            top = LocalAlbumSpacing.Small,
                                            bottom = 2.dp,
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "弱相关结果（${extendedOptionalResults.size}）",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.testTag("section_header_extended"),
                                    )
                                    TextButton(
                                        onClick = { showExtendedResults = false },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        modifier = Modifier
                                            .heightIn(min = 32.dp)
                                            .testTag("search_toggle_extended"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.ExpandLess,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(2.dp))
                                        Text("收起", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                            items(
                                items = visibleExtendedOptional,
                                key = { "opt_ext_${it.mediaItem.filePath}" },
                            ) { result ->
                                OptionalResultGridCell(
                                    result = result,
                                    isSelected = result.mediaItem.filePath in selectedPaths,
                                    inSelectionMode = isSelectionMode,
                                    showRawRelevancePercent = optionalSearchMode.showRawRelevancePercent,
                                    onClick = {
                                        val path = result.mediaItem.filePath
                                        if (isSelectionMode) {
                                            selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                        } else {
                                            onMediaClick(result.mediaItem, null, displayedOptionalPaths, result.initialSeekMs)
                                        }
                                    },
                                    onLongClick = {
                                        val path = result.mediaItem.filePath
                                        selectedPaths = if (path in selectedPaths) selectedPaths - path else selectedPaths + path
                                    },
                                )
                            }
                            if (extendedOptionalResults.size > visibleExtendedOptional.size) {
                                item(span = { GridItemSpan(3) }, key = "search-load-more-extended") {
                                    OutlinedButton(
                                        onClick = { visibleExtendedLimit += optionalLoadMoreStep },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = LocalAlbumSpacing.Standard, vertical = LocalAlbumSpacing.Small)
                                            .testTag("search_load_more_extended"),
                                    ) {
                                        Text("加载更多（已显示 ${visibleExtendedOptional.size} / ${extendedOptionalResults.size} 项）")
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                item(span = { GridItemSpan(3) }, key = "search-results-count") {
                    Text(
                        text = resultSummaryText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = LocalAlbumSpacing.Small, vertical = 6.dp),
                    )
                }
                items(
                    count = keywordItems.itemCount,
                    key = keywordItems.itemKey { it.filePath },
                ) { index ->
                    keywordItems[index]?.let { item ->
                        val isSelected = item.filePath in selectedPaths
                        MediaGridCell(
                            item = item,
                            isSelected = isSelected,
                            inSelectionMode = isSelectionMode,
                            onClick = {
                                if (isSelectionMode) {
                                    selectedPaths = if (isSelected) selectedPaths - item.filePath else selectedPaths + item.filePath
                                } else {
                                    onMediaClick(item, searchQuery, null, null)
                                }
                            },
                            onLongClick = {
                                selectedPaths = if (isSelected) selectedPaths - item.filePath else selectedPaths + item.filePath
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionalResultGridCell(
    result: OptionalSearchResult,
    isSelected: Boolean,
    inSelectionMode: Boolean,
    showRawRelevancePercent: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val resolvedBadgeText = result.badgeLabel ?: if (showRawRelevancePercent) {
        val scorePercent = (result.relevance * 100).toInt()
        if (scorePercent > 0) "$scorePercent%" else null
    } else {
        null
    }
    val resolvedBadgeColor = if (result.badgeLabel != null) {
        Color.Black.copy(alpha = 0.72f)
    } else {
        resolveRelevanceBadgeColor(result.relevance)
    }
    MediaGridCell(
        item = result.mediaItem,
        isSelected = isSelected,
        inSelectionMode = inSelectionMode,
        badgeText = resolvedBadgeText,
        badgeColor = resolvedBadgeColor,
        onClick = onClick,
        onLongClick = onLongClick,
    )
}

@Composable
private fun OptionalSectionHeader(
    title: String,
    tag: String,
) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = LocalAlbumSpacing.Small,
                end = LocalAlbumSpacing.Small,
                top = LocalAlbumSpacing.Small,
                bottom = 4.dp,
            )
            .testTag(tag),
    )
}

@Composable
private fun resolveRelevanceBadgeColor(relevance: Float): Color {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.background.luminance() < 0.5f
    val candidate = when {
        relevance >= 0.7f -> if (isDark) scheme.tertiaryContainer else scheme.tertiary
        relevance >= 0.4f -> if (isDark) scheme.primaryContainer else scheme.onPrimaryContainer
        else -> if (isDark) scheme.secondaryContainer else scheme.secondary
    }.copy(alpha = 1f)
    return if (candidate.luminance() <= 0.16f) {
        candidate
    } else {
        Color.Black.copy(alpha = 0.82f)
    }
}

private fun formatLocalDate(date: LocalDate): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy/MM/dd")
    return date.format(formatter)
}
