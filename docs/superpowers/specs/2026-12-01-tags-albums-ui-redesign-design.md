# LocalAlbum 标签页与相册交互重构设计文档

- **日期**：2026-12-01
- **分支**：`feat/ai-search-perf-upgrade`
- **适用版本**：`full` 与 `lite` 双 Flavor 通用
- **数据库 Schema**：保持 Room v36（零 Schema 迁移，仅扩展只读聚合查询）

---

## 1. 背景与目标（Intent & Why）

在上一轮开发完成后，应用已具备自定义标签、AI 智能标签、本地多级文件夹相册、自定义多级虚拟相册、分页时间线与混合搜索等数据能力，但界面交互与信息架构存在明显短板：

1. **标签体验像半成品**：
   - 缺少真正的「标签总览页」与「标签详情页」；管理入口是一个窄 `AlertDialog`（每行硬塞置顶/编辑/删除 3 个 48dp 图标按钮，点击标签无法浏览其照片）。
   - 在搜索页点击快捷标签后，顶部不展示当前选中的标签，缺少 `BackHandler`，点左上角返回直接切回「照片」Tab，切回搜索页仍卡在原标签结果里；首页点击标签筛选后按返回键也不会退回「全部」。
   - 搜索/标签结果网格只支持单击看图，**不支持长按多选，无法删除照片、无法从标签移出照片、无法批量打标或加入分类**。
2. **相册页顶栏控件层级混乱**：
   - `AlbumsTabScreen` 将「内容来源（本地文件夹 / 自定义分类）」与「浏览方式（网格 / 树形）」并列排成 4 个平级 `FilterChip` 横滚，违反成熟图库的交互心智。
3. **跨页面多选与显示控制不统一**：
   - `AlbumDetailScreen` 与 `CustomAlbumDetailScreen` 在多选模式下将 5–6 个图标塞入 `TopAppBar`，窄屏严重挤压标题；`PhotosTab` 底部多选悬浮胶囊与 `GlobalProgressIndicator` 同占 `Alignment.BottomCenter` 易重叠；首页顶栏把标签、隐藏截图、网格密度、标签管理全部混在一条横向芯片条里。

本次改造采用 **方案 A（统一整理中心）**：参考 Aves Gallery、Apple Photos、Immich 与主流系统相册的成熟模式，将「文件夹 / 分类 / 标签」统一收口进相册 Tab，提供完整的标签总览与独立标签详情页，把各页的视图/密度/排序统一收进单个「显示」按钮菜单，并打通全应用一致的多选底部操作栏与返回导航链路。

---

## 2. 目标、非目标与反目标

### Goals（必须达成）
- **相册 Tab 统一整理中心**：顶部一行固定呈现 3 段切换（`文件夹 | 分类 | 标签`）+ 单个统一「显示」按钮（含网格/树形、列数、排序切换）+ 上下文 `+` 新建按钮，无需横向滚动。
- **完整标签页（Albums → 标签）**：支持创建标签、搜索过滤标签（标签较多时）、自定义标签卡片/列表展示（带真实最新封面缩略图、颜色点、照片数、置顶标记）、单项操作菜单（编辑改名改色、置顶、删除）、长按批量删除标签，以及智能标签分区（按图库实际命中数动态显隐，Lite 版零空项）。
- **独立全功能标签详情页（`TagDetailScreen`）**：支持用户自定义标签与智能标签；具备完整返回导航（顶栏返回 + `BackHandler`）、媒体筛选、列数切换、标签编辑/置顶/删除（删标签后安全返回），以及完整长按多选（**移出当前标签**、批量打标、加入分类、收藏、分享、**移入回收站**）。
- **搜索页交互闭环**：新增顶部活跃筛选条（可逐个 `×` 取消或一键清空）；进入结果态后顶栏返回与系统返回优先退回搜索起始页（搜索 Tab 起始态隐藏误导性返回箭头）；结果网格全面支持长按多选与删除/打标/加分类/收藏/分享（单标签筛选时亦支持移出当前标签）。
- **照片首页瘦身与返回补齐**：首页筛选条拆分为左侧标签快捷滚条 + 右侧固定「显示」按钮（含网格密度、隐藏截图开关、前往标签页）；首页筛选态支持系统返回退回「全部」；多选操作栏与全局进度浮层不再重叠。
- **全应用统一多选模式**：`PhotosTab`、`Favorites`、`AlbumDetailScreen`、`CustomAlbumDetailScreen`、`TagDetailScreen`、`SearchScreen` 统一采用「简洁选择顶栏（关闭 + 已选数量 + 全选）+ 底部 `MediaSelectionBottomBar`」。
- **双 Flavor 与真机验证**：通过 `fullDebug` / `liteDebug` 单元测试及 Compose E2E 测试，并在已连接的 Android 真机上安装实测所有核心路径。

### Non-Goals（不做）
- 不升级 Room 数据库版本号（维持 v36），不改动备份/导入文件格式。
- 不修改 AI 扫描管线、模型推理、FTS4 分词算法或 SAF 回收站底层实现。
- 不增加或删减底部主导航 Tab 数量（保持 4 Tab：`照片 / 搜索 / 相册 / 设置`）。
- 不重构大图查看器核心缩放与视频播放引擎（仅调整查看器标签芯片跳转至新 `TagDetailScreen`）。

### Anti-Goals（绝不允许发生）
- 删除标签、从标签移出照片、删除自定义分类或从分类移出照片时，**绝不删除**磁盘原文件或 Room `media_items` 记录。
- 所有媒体列表必须继续走 Room Paging 3，严禁在 UI 或 ViewModel 中维护全库 `List<MediaItem>` 镜像。
- 任何标签/搜索/下钻/多选态都不能出现「按返回退不出或直接跳错页」的死锁。
- 所有破坏性操作（移入回收站、删除标签、删除分类）必须经过确认弹窗。

---

## 3. 架构方案对比（Approaches）

在进入设计前对比了三种方案：

1. **方案 A（已选定，推荐）：相册 Tab 收口「文件夹 / 分类 / 标签」三段 + 统一「显示」按钮 + 独立标签详情页**
   - *权衡*：保持底部 4 Tab 简洁（同步适配平板 `NavigationRail`），将所有组织维度集中在一处，标签成为一等公民；相册顶部分段 3 项使用 2–3 字短文案，在 360dp 手机宽度下可单行容纳。
2. **方案 B：标签独立占一个底部主 Tab（5 Tab 或搜索上移至顶栏）**
   - *权衡*：标签入口最浅，但 5 Tab 在小屏拥挤，或把搜索从底部移走会改变已有无顶栏主界面风格。
3. **方案 C：保留现有 4 Tab 与相册 2 分段，仅把 `TagManagerDialog` 升级为二级全屏页**
   - *权衡*：改动面最小，但标签仍无固定主入口，用户需要滑到首页芯片末尾或进搜索页才能找到。

用户确认采用 **方案 A**。

---

## 4. 详细设计与交互规范

### 4.1 导航与状态模型（`LocalAlbumApp.kt`）

1. **新增 `Screen` 路由（含可逆持久化编解码 `encodeScreen` / `decodeScreen` 与 `navigationStateKey`）**：
   - `Screen.TagDetail(val tagId: Long, val fallbackName: String = "")`
     - 编码：`listOf("tag-detail", tagId.toString(), fallbackName)`
     - 状态 key：`"tag-detail:$tagId"`
   - `Screen.SmartTagDetail(val smartTagKey: String)`
     - 编码：`listOf("smart-tag-detail", smartTagKey)`
     - 状态 key：`"smart-tag-detail:$smartTagKey"`
   - `Screen.TagSearch(val tagId: Long)`：为兼容旧状态恢复，解码 `"tag-search"` 时直接映射为 `Screen.TagDetail(tagId)`；查看器 `onFilterByTag` 直接导航至 `Screen.TagDetail(tagId)`。
2. **跨 Tab 跳转至标签总览页**：
   - 在 `LocalAlbumApp` 中提升 `albumsSourceTab`（`rememberSaveable`，默认 `AlbumSourceTab.FOLDERS`），提供回调 `onOpenTagsHub = { albumsSourceTab = AlbumSourceTab.TAGS; currentTab = MainTabIndex.ALBUMS }`。
   - 在 `PhotosTab` 与 `SearchScreen` 点击「标签页 / 管理标签」时调用 `onOpenTagsHub()`（若位于独立 `Screen.Search` 栈帧中，先回到 `Screen.Main` 并切至 `ALBUMS` 的 `TAGS` 分段）。
3. **主 Tab 多选时的底部导航与全局进度浮层协调（设计裁决）**：
   - 在 `LocalAlbumApp` 维护 `var hasActiveMainTabSelection by remember { mutableStateOf(false) }`（并在 `LaunchedEffect(currentTab)` 切 Tab 时兜底重置为 `false`，杜绝状态残留）。
   - 当主 Tab（`PhotosTab`、`SearchScreen` 或 `AlbumsTab` 标签批量管理）进入多选模式时：
     - 手机端（`!isTablet`）隐藏底部 `NavigationBar`，由 `MediaSelectionBottomBar` 直接贴底停靠并统一应用 `navigationBarsPadding()`，避免双底栏堆叠占屏并阻止多选途中误切 Tab；
     - 平板端保持左侧 `NavigationRail`，`MediaSelectionBottomBar` 贴底停靠在内容区底部；
     - 同步隐藏 `GlobalProgressIndicator` 浮层，避免与多选操作栏重叠（后台任务不受影响）。

### 4.2 数据层轻量扩展（零 Schema 变更）

1. **`UserTagDao.TagWithCount` 增加最新封面字段**：
   ```kotlin
   data class TagWithCount(
       val tagId: Long,
       val name: String,
       val colorHex: String?,
       val pinned: Boolean,
       val mediaCount: Int,
       val latestCoverPath: String? = null,
   )
   ```
   - 在 `observeTagsWithCounts()` 与 `getTagsWithCounts()` 中使用与 `CustomAlbumDao.observeDirectStats()` 相同的相关子查询，按 `capturedAtMs DESC, filePath ASC LIMIT 1` 取 `COALESCE(m2.thumbnailPath, m2.filePath)`（自动排除 `isTrashed = 1`）。
   - 默认值 `= null` 保证所有既有构造点源码兼容。
2. **批量删除用户标签**：
   - 在 `AlbumRepository` 与 `AlbumViewModel` 增加 `deleteUserTags(tagIds: List<Long>)`，逐个复用既有 `deleteUserTag(tagId)` 的事务删除与有界分批 FTS 同步逻辑（仅删标签与关联，不动原文件）。
3. **批量操作复用既有能力**：
   - 移出当前标签：`albumViewModel.applyBatchTagChanges(filePaths, addedTagIds = emptySet(), removedTagIds = setOf(tagId))`
   - 批量收藏/取消收藏：`albumViewModel.batchSetFavorite(paths, favorite)`
   - 批量移入回收站：`albumViewModel.deleteMediaItems(paths)`
   - 批量分享：将 `shareMultipleMediaFiles(context, paths)` 提取至 `ui/UiCommon.kt` 供各页面共用。

### 4.3 共享核心 UI 组件

#### A. 统一多选底部操作栏（`MediaSelectionBottomBar`）
新建于 `ui/components/MediaSelectionBar.kt`：
- **选择模式顶栏（`MediaSelectionTopBar`）**：统一使用 `primaryContainer` 底色，仅包含：
  - 左侧关闭按钮（`Icons.Default.Close`，contentDescription = `"取消选择"`）
  - 标题：`"已选 ${selectedCount} 项"`（不换行省略）
  - 右侧全选/取消全选按钮（按页面语义启用，contentDescription = `"全选"` / `"取消全选"`）：
    - **全选范围裁决（设计裁决）**：`PhotosTab` 全量时间线不提供「全选」按钮（对齐 Google Photos / Apple Photos，避免超大库误操作或拉全库路径）；其余限定作用域页（`AlbumDetailScreen`、`CustomAlbumDetailScreen`、`TagDetailScreen`、`SearchScreen`、`Favorites`）支持「全选当前已加载项」（复用既有 `AlbumDetailScreen` 的 `itemSnapshotList.items` 模式，零内存风险）；`TagsHub` 标签批量管理支持「全选当前可见标签」。
- **选择模式底栏（`MediaSelectionBottomBar`）**：
  - 使用全宽停靠式 `Surface(color = surfaceContainerHigh, tonalElevation = 4.dp, shadowElevation = 8.dp)` + `navigationBarsPadding()`（不再用易挤爆的悬浮小胶囊）。
  - 接收 `actions: List<SelectionAction>`（含 `icon`, `label`, `contentDescription`, `tint`, `enabled`, `onClick`）。
  - 最多平铺 **5 个** 等宽按钮（图标 22dp + 简短 2–4 字 `labelSmall`，点击热区 ≥ 48dp）；超出 5 个时第 5 位自动收拢为 `"更多"` 图标弹出 `DropdownMenu`。
  - 删除/移入回收站操作统一使用 `error` 着色并由页面弹出确认对话框。

#### B. 统一「显示」按钮（`DisplayOptionsButton`）
新建于 `ui/components/DisplayOptionsMenu.kt`：
- 统一的顶部右侧按钮：显示当前视图模式对应图标（网格 / 树形 / 列表 / 日期分组），当存在非默认筛选或列数覆盖时在右上角显示小圆点提示；contentDescription = `"显示方式"`。
- 点击弹出结构化 `DropdownMenu`：按分区标题（`浏览方式`、`网格列数`、`媒体筛选`、`排序方式`、`其他`）组织选项，当前选中项带 `Icons.Default.Check` 勾选图标，分区间用 `HorizontalDivider` 隔开。

### 4.4 相册 Tab 重构（`AlbumsTabScreen.kt`）

1. **顶部单行工具栏**（360dp 屏宽实测无横滚）：
   ```text
   [ 文件夹 | 分类 | 标签 ]          [显示]  [+]
   ```
   - 左侧：`SingleChoiceSegmentedButtonRow`（3 项：`文件夹`、`分类`、`标签`，文案简短且不塞多余图标以节省横向宽度；不显示括号数字以防挤压）。
   - 右侧：
     - `DisplayOptionsButton`（始终可见）：
       - **文件夹 / 分类 分段**：
         - 浏览方式：`网格视图` / `树形目录`
         - 网格列数（仅网格模式下可用）：`2列（大图）` / `3列（紧凑）`
         - 排序方式：`按名称` / `按日期` / `按大小` / `按数量`（直接联动 `SettingsViewModel.setAlbumSortMode` 与 `albumViewModel.rebuildAlbumTree()`，与设置页完全同步）
       - **标签 分段**：
         - 浏览方式：`卡片网格` / `紧凑列表`
         - 排序方式：`置顶优先` / `按照片数` / `按名称`
     - 上下文 `+` 图标按钮（`Icons.Default.Add`）：
       - 在 `分类` 分段：在当前下钻层级新建自定义分类（contentDescription = `"新建自定义分类"`）。
       - 在 `标签` 分段：弹出新建标签弹窗（contentDescription = `"新建标签"`）。
2. **「标签」分段内容（`TagsHubContent`）**：
   - **批量管理模式**：长按任意自定义标签卡片/列表项进入多选模式，顶栏切换为 `MediaSelectionTopBar`（`已选 N 个标签` + 全选）+ 底部删除栏（`删除所选标签`，带二次确认弹窗，仅删标签索引，不动磁盘原文件），并支持 `BackHandler` 退出多选。
   - **顶部标签搜索框**：当自定义标签数量 > 6 时展示紧凑搜索框，按名称实时过滤标签列表。
   - **自定义标签区**：
     - 空态：居中引导图标 + 说明（“创建标签后可随时跨文件夹组织照片，删除标签绝不影响原文件”）+ `FilledTonalButton("新建第一个标签")`。
     - **卡片网格模式（默认 2 列）**：每个标签一张圆角卡片，顶部 16:10 封面（有 `latestCoverPath` 时展示真实缩略图，无照片时展示带标签主题淡色背景的居中大标签图标），左上角置顶角标（已置顶时），右上角半透明 `⋮` 按钮（编辑/改色、置顶/取消置顶、删除标签），底部色点 + 标签名 + `"N 项"`。
     - **紧凑列表模式**：每行左侧 48dp 缩略图/色块图标 + 中间标签名/数量/已置顶状态 + 右侧 `⋮` 菜单按钮（不再在窄行硬塞 3 个独立图标！）。
     - **单击标签**：直接导航至 `Screen.TagDetail(tag.tagId, tag.name)`。
   - **智能标签区**（仅当 `smartTagAvailability.availableSearchTags().isNotEmpty()` 时展示，Lite 版或未扫描库完全隐藏）：
     - 分区标题 `"智能识别标签"` + 简短说明 `"自动生成 · 只读"`。
     - 展示各可用智能标签卡片/胶囊（带 `AutoAwesome` 图标、名称与命中数量），点击进入 `Screen.SmartTagDetail(key.name)`。
3. **「文件夹」与「分类」分段优化**：
   - 保留已验证的多级网格下钻 + 面包屑 + `BackHandler` 逐级回退 + 树形折叠视图。
   - 网格列数遵循显示菜单中的 `2列 / 3列` 选择。
   - 卡片布局保持干净，角标与 `⋮` 菜单位置统一。

### 4.5 独立标签详情页（`TagDetailScreen.kt`）

新建 `ui/screens/TagDetailScreen.kt`，同时服务 `Screen.TagDetail(tagId)` 与 `Screen.SmartTagDetail(smartTagKey)`：

1. **数据源**：
   - 全部通过 `albumViewModel.pagedSearch(MediaSearchQuery(...))` Room Paging 3 分页加载（`tagIds = listOf(tagId)` 或 `mediaDomain` / `onlyAigc`，叠加 `mediaType` 媒体类型过滤），同步调用 `albumViewModel.getTimelineMonthBuckets(...)` 支持右侧年月快滚条！
   - 若为自定义标签，实时观察 `albumViewModel.userTags` 获取最新名称、颜色、置顶态与数量；若标签被删除（在 `userTags` 中已不存在且已完成初始化），自动 `onBack()` 返回上一页。
2. **顶栏与返回**：
   - 普通态 `TopAppBar`：
     - `navigationIcon`：`ArrowBack` → `onBack()`。
     - `title`：颜色圆点（或 `AutoAwesome` 图标）+ 标签名称 + 副标题：在 `MediaFilter.ALL` 时直接展示精确 SQL 总数（用户标签取 `TagWithCount.mediaCount`，智能标签取 `SmartTagAvailability.countOf(key)`，若已置顶追加 `"· 已置顶首页"`）；切换至 `仅图片` / `仅视频` 时按 Paging 状态展示 `"${count} 项"`（加载完毕）或 `"${count}+ 项"`（仍有后续分页），避免在 `MediaDao` 重复维护多套 `COUNT(*)` SQL。
     - `actions`：
       - `DisplayOptionsButton`：媒体筛选（`全部 / 仅图片 / 仅视频`）+ 网格列数（`自动 / 3列 / 4列 / 5列 / 6列`）。
       - 自定义标签额外显示 `MoreVert` 菜单：`编辑标签`（重命名 + 选色 + 置顶开关，含同名冲突行内错误提示）、`置顶到首页 / 取消置顶`、`删除标签`（红色，弹确认框，确认后删除标签并 `onBack()`）。
   - 多选态：切换为 `MediaSelectionTopBar` + 底部 `MediaSelectionBottomBar`；系统返回键（`BackHandler`）优先退出多选，再次返回才退出 `TagDetailScreen`。
3. **批量操作**：
   - 自定义标签详情页底部操作栏：`移出标签`（调用 `applyBatchTagChanges(removedTagIds = setOf(tagId))`，立即可见照片从当前标签列表消失且不删原文件）、`打标`、`分类`、`收藏`、`更多`（`分享`、`移入回收站`——或平铺 5 项把 `分享` 放进更多，确保 `移出标签` 与 `删除` 都一级直达！具体平铺 5 项：**`移出标签`、`打标`、`分类`、`收藏`、`删除`**，`分享` 放 `更多` 菜单或第 5 位为 `更多`？考虑到用户明确痛点是「不能删除」，**`移出标签` 和 `删除（移入回收站）` 必须都在一级底栏直达**！5 项平铺为：`移出标签`、`打标`、`分类`、`删除`、`更多(收藏/分享)`，共 5 槽刚刚好！）。
   - 智能标签详情页（只读标签无「移出标签」）：5 项平铺为：`打标`、`分类`、`收藏`、`分享`、`删除`。
4. **空态**：
   - 提示 `"该标签下暂无媒体"` + 引导文案（“可在照片时间线、相册或大图查看器中为照片添加此标签”）；若因当前媒体筛选（如仅视频）为空，提供一键 `"显示全部类型"` 按钮。

### 4.6 搜索页交互修复与增强（`SearchScreen.kt`）

1. **区分「搜索起始页」与「结果态」的返回行为**：
   - `isStandaloneScreen: Boolean` 参数区分一级 Tab (`false`) 与栈内独立页 (`true`)。
   - `inResultsState = query.isNotBlank() || activeFilterCount > 0`。
   - **返回按钮逻辑**：
     - 处于 `inResultsState` 时：左上角显示返回箭头（contentDescription = `"返回搜索首页"`），点击清空 `query`、全部筛选条件与可选语义结果，退回搜索起始页（若是 `Screen.TagSearch` / 独立进入且已无其他条件则 `onBack()`）。
     - 在主 Tab 处于起始态时：隐藏左侧返回箭头（避免误点跳走去照片 Tab）；在独立页处于起始态时：显示返回箭头调用 `onBack()`。
   - **`BackHandler` 优先级**：
     1. 优先退出多选态；
     2. 其次收起已展开的高级筛选面板（`showFilters = false`）；
     3. 其次若处于 `inResultsState`（且在主 Tab 中），清空条件退回搜索起始页！
2. **常驻活跃筛选条（Active Filter Strip）**：
   - 当 `activeFilterCount > 0` 时，在搜索栏下方紧贴展示一行横向 `LazyRow`：
     - 每个已选自定义标签显示带色点与 `×` 关闭图标的 `InputChip`（点击直接取消该标签）；
     - 已选智能标签、媒体类型、仅收藏、日期范围、相机型号、AIGC 模型各自显示可单击 `×` 移除的 `InputChip`；
     - 选中 ≥ 2 个自定义标签时直接在条内提供 `满足全部 (AND)` / `满足任一 (OR)` 切换芯片；
     - 末尾提供 `"清空"` 按钮一键复位全部条件。
   - 过滤按钮（`FilterList`）右上角用小数字角标展示 `activeFilterCount`（去掉顶栏右侧孤零零的裸数字）；结果网格顶部用细行展示结果计数（设计裁决：可选语义模式展示 `"共 ${size} 项结果"`；Paging 分页模式在 `append.endOfPaginationReached` 为 `true` 时展示 `"共 ${count} 项结果"`，未到底时展示 `"已加载 ${count}+ 项结果"`，无需在 `MediaDao` 重复维护 13 参数 `COUNT(*)` 查询）。
3. **搜索结果页完整多选能力**：
   - 结果网格改为正方形 `aspectRatio(1f)`（3 列默认），支持 `combinedClickable`（单击进查看器、长按进多选）。
   - 多选态启用 `MediaSelectionTopBar` + 底部 `MediaSelectionBottomBar`：
     - 支持 `打标`、`分类`、`收藏`、`分享`、`删除（移入回收站，带确认框）`；
     - 当当前仅筛选了某一个自定义标签且无其他关键词时，额外提供 `移出标签` 快捷操作！
   - 搜索起始页的 `"按标签快速筛选"` 区右侧按钮改为 `"标签页"`，点击跳转至 `AlbumsTab → 标签`；点选起始页标签芯片后，既可在当前搜索内继续叠加筛选（且有活跃筛选条 + 返回退回起始页），也可通过标签页进入深度管理。

### 4.7 照片首页与相册详情页统一收口

1. **`PhotosTabScreen.kt`**：
   - `QuickAccessCard` 高度由 `132.dp` 微调至 `108.dp`，减少首屏纵向占用，让更多照片网格露在首屏。
   - 原 `UnifiedHomeTagAndDensityBar` 拆分为：
     - 左侧 `LazyRow(Modifier.weight(1f))`：`全部` + 用户自定义标签（置顶优先）+ 可用智能标签 + `标签页` 快捷芯片；
     - 右侧固定 `DisplayOptionsButton`（不随标签滚走！），菜单含：网格列数（`自动 / 3列 / 4列 / 5列 / 6列`）、`隐藏截图与文档`（可勾选开关）、分隔线 + `管理全部标签`。
   - 新增 `BackHandler(enabled = hasActiveUnifiedFilter && !isSelectionMode)`：首页选了标签或隐藏截图后，按系统返回键回到 `全部`。
   - 长按首页任意用户标签芯片弹出快捷操作菜单（`查看标签详情` / `编辑标签` / `取消置顶/置顶` / `删除标签`），彻底消除首页与标签管理的割裂感。
2. **`TimelineScreen.kt`（`PagedTimelineScreen`）**：
   - 将原底部悬浮胶囊替换为统一的 `MediaSelectionBottomBar`，并增加 `onSelectionModeChanged: (Boolean) -> Unit` 回调供宿主隐藏 `GlobalProgressIndicator`。
   - 多选态时在顶部展示简洁 `MediaSelectionTopBar`（或兼容无顶栏页面通过 `Surface` 浮在顶部），底栏平铺 `打标 / 分类 / 收藏(或取消收藏) / 分享 / 删除`（收藏页 `Favorites` 保持 `batchFavoriteTarget = false` 即「取消收藏」语义）。
3. **`AlbumDetailScreen.kt` 与 `CustomAlbumDetailScreen.kt`**：
   - **普通态顶栏**：把零散的排序、筛选、网格/日期分组切换收拢为单个 `DisplayOptionsButton`（`CustomAlbumDetailScreen` 保留 `MoreVert` 放分类管理操作：新建子分类、重命名、移动、删除分类；同时在 `DisplayOptionsButton` 中补齐列数 `3/4/5` 与媒体类型筛选）。
   - **多选态**：顶栏统一使用 `MediaSelectionTopBar`（仅关闭 + 计数 + 全选），全部批量操作迁移至底部 `MediaSelectionBottomBar`：
     - `AlbumDetailScreen`：`打标`、`分类`、`收藏`、`删除`、`更多`（含单选时的 `设为封面` 与 `分享`）。
     - `CustomAlbumDetailScreen`：`移出分类`、`移至分类`、`打标`、`删除`、`更多`（含 `收藏`、`分享`）。
4. **`OrganizationDialogs.kt`**：
   - 保留并优化 `TagPickerDialog`、`AddToCustomAlbumDialog`、`CustomAlbumNameDialog`、`PickTargetCustomAlbumDialog`。
   - 提取干净复用的 `TagCreateEditDialog`（支持新建与编辑复用：名称输入 + 同名冲突行内错误提示 + 8 色选色板 + 「置顶到首页」开关），供相册「标签」页与 `TagDetailScreen` 共用。

---

## 5. 测试与真机验证方案

1. **JVM 单元测试与双 Flavor E2E 测试（`./gradlew testFullDebugUnitTest testLiteDebugUnitTest`）**：
   - 更新 `MultiLevelAlbumsE2eTest`：覆盖新 3 段切换（`文件夹 / 分类 / 标签`）、统一「显示方式」菜单切换网格/树形、列数与排序、`AlbumDetailScreen` 与 `CustomAlbumDetailScreen` 底部多选栏。
   - 更新并扩展 `UnifiedTagsAndSearchE2eTest`：
     - 相册「标签」分段：创建标签、重命名冲突行内错误、封面显示、长按批量删除标签（确认不删原文件）；
     - `TagDetailScreen`：从标签页与查看器进入、顶栏返回与系统返回、长按多选「移出当前标签」（原文件完好）与「移入回收站」（需确认弹窗）、详情内删除标签后自动返回；
     - `SearchScreen`：点击快捷标签后顶部展示活跃筛选条、系统返回与顶栏返回退回搜索起始页（不再跳去照片 Tab 且不再卡住）、搜索结果长按多选移入回收站与打标；
     - `PhotosTab`：右侧固定显示菜单切换列数与隐藏截图、系统返回清除标签筛选、多选与删除确认。
   - 验证 `ViewerFavoritesTrashBackupE2eTest`、`ThemeAndSettingsE2eTest`、`FullAiUserJourneysE2eTest` 全部绿灯。
2. **真机安装与实测（已连接设备 `f9868963`）**：
   - 安装 `fullDebug` APK 至真机，启动并实测验证：相册 3 分段与统一「显示」按钮切换、标签创建/编辑/封面/详情/返回/移出标签/删照片/删标签、搜索点击标签返回与多选删除、照片首页精简筛选条与底部多选栏，抓屏核对实际视觉与窄屏排版效果。

---

## 6. 留给实现阶段决定的细节（Left to Builder）

- 组件文件拆分粒度（如 `TagsHubSection.kt` 独立文件还是与 `AlbumsTabScreen.kt` 拆开，推荐独立文件保持单文件清晰可读）。
- 动画细节（分段切换、多选底栏入场动画、菜单过渡时长等标准 Material 3 动效）。
- 图标选型微调（如 `DisplayOptionsButton` 在不同模式下的具体 Material Icon 映射）。
