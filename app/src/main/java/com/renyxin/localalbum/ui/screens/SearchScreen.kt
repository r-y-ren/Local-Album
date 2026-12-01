package com.renyxin.localalbum.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import androidx.compose.ui.platform.LocalContext
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.model.SmartTagAvailability
import com.renyxin.localalbum.core.model.SmartTagKey
import com.renyxin.localalbum.data.db.dao.UserTagDao
import com.renyxin.localalbum.data.repo.MediaSearchQuery
import com.renyxin.localalbum.ui.components.TagColorDot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private enum class SearchFilterType(val label: String) {
    ALL("全部"),
    IMAGES("图片"),
    VIDEOS("视频"),
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    pagedSearch: (MediaSearchQuery) -> Flow<PagingData<MediaItem>>,
    cameraModels: List<String>,
    aigcModels: List<String> = emptyList(),
    userTags: List<UserTagDao.TagWithCount> = emptyList(),
    smartTagAvailability: SmartTagAvailability = SmartTagAvailability(),
    initialTagId: Long? = null,
    onManageTags: (() -> Unit)? = null,
    optionalSearchMode: OptionalSearchModeState = OptionalSearchModeState.DISABLED,
    onBack: () -> Unit,
    onMediaClick: (MediaItem, MediaSearchQuery?, List<String>?) -> Unit,
) {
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

    val selectedSmartTag = remember(selectedSmartTagName) {
        selectedSmartTagName?.let { runCatching { SmartTagKey.valueOf(it) }.getOrNull() }
    }
    val validTagIds = remember(selectedTagIds, userTags) {
        if (selectedTagIds.isEmpty()) emptyList()
        else if (userTags.isEmpty()) selectedTagIds
        else {
            val existing = userTags.mapTo(HashSet()) { it.tagId }
            selectedTagIds.filter { it in existing }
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
        topBar = {
            Surface(
                shadowElevation = 2.dp,
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                        }
                        TextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.weight(1f),
                            placeholder = {
                                Text(
                                    when {
                                        optionalModeActive -> requireNotNull(optionalSearchMode.copy).activePlaceholder
                                        optionalSearchMode.enabled -> "搜索文件名、标签、人物、OCR、AIGC…"
                                        else -> "搜索文件名、标签、机型、路径…"
                                    },
                                )
                            },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                            trailingIcon = {
                                if (query.isNotEmpty()) {
                                    IconButton(onClick = {
                                        query = ""
                                        optionalSearchMode.onClear()
                                    }) {
                                        Icon(Icons.Default.Clear, contentDescription = "清除")
                                    }
                                }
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
                        Spacer(Modifier.width(8.dp))
                        IconButton(onClick = { showFilters = !showFilters }) {
                            Icon(
                                Icons.Default.FilterList,
                                contentDescription = "过滤",
                                tint = if (activeFilterCount > 0) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val visibleCount = if (useOptionalResults) filteredOptionalResults.size else keywordItems.itemCount
                        if ((query.isNotBlank() || activeFilterCount > 0) && visibleCount > 0) {
                            Text(
                                text = "$visibleCount",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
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
                                    .padding(horizontal = 16.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    tint = if (optionalModeActive) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = copy.modeLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (optionalModeActive) MaterialTheme.colorScheme.primary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = if (optionalModeActive) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    text = if (optionalModeActive) {
                                        copy.activeModeDescription
                                    } else {
                                        copy.inactiveModeDescription
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.outline,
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
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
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
                                    if (onManageTags != null) {
                                        TextButton(onClick = onManageTags) {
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
                                            color = MaterialTheme.colorScheme.outline,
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
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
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
                                                    modifier = Modifier.size(16.dp),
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
                                                    modifier = Modifier.size(16.dp),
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
                                        TextButton(onClick = {
                                            typeFilter = SearchFilterType.ALL
                                            dateFrom = null
                                            dateTo = null
                                            cameraFilter = null
                                            selectedSmartTagName = null
                                            selectedTagIds = emptyList()
                                            tagMatchAll = true
                                            aigcModelFilter = null
                                            onlyFavorite = false
                                        }) {
                                            Text("重置全部过滤条件")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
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
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(64.dp),
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    text = if (optionalModeActive) {
                        requireNotNull(optionalSearchMode.copy).emptyTitle
                    } else {
                        "输入关键词或点选下方标签查找媒体"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.outline,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (optionalModeActive) {
                        requireNotNull(optionalSearchMode.copy).emptyDescription
                    } else {
                        "支持多词精确交集，可直接搜自定义标签名、文件名、设备、日期或组合多标签筛选"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )

                // 统一快捷标签入口（用户自定义标签优先 + 有数据的智能标签 + 视频/收藏）
                Spacer(Modifier.height(24.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "按标签快速筛选",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                    if (onManageTags != null) {
                        TextButton(onClick = onManageTags) {
                            Text("管理标签")
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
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
                    Spacer(Modifier.height(24.dp))
                    Text(
                        text = copy.suggestionsTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                    Spacer(Modifier.height(10.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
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
            }
            return@Scaffold
        }

        val isKeywordLoading = !useOptionalResults &&
            keywordItems.itemCount == 0 &&
            keywordItems.loadState.refresh is androidx.paging.LoadState.Loading
        if (isKeywordLoading) {
            Box(
                modifier = Modifier.padding(padding).fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }

        val noResults = if (useOptionalResults) {
            filteredOptionalResults.isEmpty()
        } else {
            keywordItems.itemCount == 0 && keywordItems.loadState.refresh !is androidx.paging.LoadState.Loading
        }
        if (noResults) {
            Box(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 24.dp),
                ) {
                    if (
                        useOptionalResults &&
                        optionalSearchMode.status == OptionalSearchStatus.SEARCHING
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(16.dp))
                        Text(
                            requireNotNull(optionalSearchMode.copy).loadingTitle,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.outline,
                        )
                        return@Column
                    }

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

                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.outline,
                    )
                    if (subText.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = subText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }
            return@Scaffold
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(4.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (useOptionalResults) {
                items(filteredOptionalResults, key = { it.mediaItem.id }) { result ->
                    SearchMediaThumbnail(
                        item = result.mediaItem,
                        relevance = result.relevance,
                        showScore = true,
                        onClick = {
                            onMediaClick(
                                result.mediaItem,
                                null,
                                filteredOptionalResults.map { it.mediaItem.filePath },
                            )
                        },
                    )
                }
            } else {
                items(
                    count = keywordItems.itemCount,
                    key = keywordItems.itemKey { it.filePath },
                ) { index ->
                    keywordItems[index]?.let { item ->
                        SearchMediaThumbnail(
                            item = item,
                            onClick = { onMediaClick(item, searchQuery, null) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchMediaThumbnail(
    item: MediaItem,
    relevance: Float = 0f,
    showScore: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(120.dp)
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.BottomEnd,
    ) {
        val context = LocalContext.current
        val thumbPath = item.thumbnailPath ?: item.filePath
        val thumbRequest = remember(thumbPath) {
            ImageRequest.Builder(context)
                .data(java.io.File(thumbPath))
                .size(256, 256)
                .allowRgb565(true)
                .memoryCacheKey("grid:$thumbPath")
                .build()
        }
        AsyncImage(
            model = thumbRequest,
            contentDescription = item.fileName,
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentScale = ContentScale.Crop,
        )
        if (item.type == MediaType.VIDEO) {
            Box(
                modifier = Modifier
                    .padding(4.dp)
                    .size(24.dp)
                    .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(4.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Default.PlayCircle,
                    contentDescription = "视频",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        // 可选搜索模式的相关度分数徽标。
        if (showScore && relevance > 0f) {
            val scorePercent = (relevance * 100).toInt()
            val scoreColor = when {
                relevance >= 0.7f -> Color(0xFF4CAF50) // 绿色 - 高匹配
                relevance >= 0.4f -> Color(0xFFFF9800) // 橙色 - 中匹配
                else -> Color(0xFF9E9E9E) // 灰色 - 低匹配
            }
            Box(
                modifier = Modifier
                    .padding(4.dp)
                    .background(scoreColor.copy(alpha = 0.85f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text(
                    text = "$scorePercent%",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

private fun formatLocalDate(date: LocalDate): String {
    val formatter = DateTimeFormatter.ofPattern("yyyy/MM/dd")
    return date.format(formatter)
}
