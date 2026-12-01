# Tags & Albums UI Interaction Redesign Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Redesign LocalAlbum's tag management/detail flows, album tab display controls, search tag-filtering return/deletion flows, and cross-screen multi-select bars to match mature gallery app standards on both Full and Lite editions.

**Architecture:** Consolidate organization dimensions into `AlbumsTab` (`文件夹 | 分类 | 标签`) with a single unified `DisplayOptionsButton` menu, introduce a full-featured `TagDetailScreen` and `TagsHubSection` backed by existing Room Paging 3 queries plus a schema-free `latestCoverPath` subquery, fix `SearchScreen` active-filter visibility / Back navigation / multi-select, and unify selection mode across all media grids using a shared `MediaSelectionTopBar` + docked `MediaSelectionBottomBar` that suppresses phone `NavigationBar` and `GlobalProgressIndicator` while active.

**Tech Stack:** Kotlin 2.2.21, Jetpack Compose (BOM 2026.09.00, Material 3), Room 2.8.5 (schema v36, no migration), Paging 3.3.2, Coil 2.7.0, Robolectric 4.18.1 + Compose UI Test JUnit4, ADB physical device testing (`f9868963`).

**Spec:** `docs/superpowers/specs/2026-12-01-tags-albums-ui-redesign-design.md`

## Global Constraints

- Dual-flavor parity: every change compiles and passes unit + Robolectric Compose E2E tests on both `fullDebug` and `liteDebug` (`./gradlew testFullDebugUnitTest testLiteDebugUnitTest`).
- Zero Room schema changes: database stays on v36; `latestCoverPath` is a pure read-only SQL correlated subquery with default `= null`.
- Paging 3 only: never mirror full-library `List<MediaItem>` in UI or ViewModel; scoped screens select loaded items (`itemSnapshotList.items`) for "全选", and unfiltered `PhotosTab` omits "全选".
- Non-destructive tag/virtual-album operations: deleting a tag, removing media from a tag, deleting a custom album, or removing media from a custom album must never delete disk files or `media_items` rows.
- Destructive confirmation: moving media to trash and deleting tags/custom albums always require an explicit confirmation `AlertDialog`.
- Phone narrow-screen fit (360dp): `AlbumsTab` top controls (`文件夹 | 分类 | 标签` + `[显示]` + `[+]`) fit on one non-scrolling row; `MediaSelectionBottomBar` renders at most 5 equal-width primary actions and collapses extras into `"更多"`.
- Keep bottom navigation at 4 main tabs (`照片 / 搜索 / 相册 / 设置`); hide phone `NavigationBar` and `GlobalProgressIndicator` during main-tab multi-select, resetting on tab change.

## Review Focus

- **Deleting the currently viewed custom tag from inside `TagDetailScreen` (or via external state change)**: `TagDetailScreen` must exit cleanly via `onBack()` without crashing or showing a blank stuck screen, while preserving all disk/Room media.
- **Searching by clicking a quick tag in `SearchScreen` (Main Tab 1) and pressing Back**: pressing system Back or the top-left Back arrow must clear the active tag/filter and return to the Search landing screen (not jump to Photos Tab and not stay stuck when switching back to Search).
- **Phone main-tab multi-select lifecycle**: entering multi-select on `PhotosTab`, `SearchScreen`, or `TagsHub` hides phone `NavigationBar` and `GlobalProgressIndicator`; exiting via Close, Back, or completing a batch action restores both immediately with no stale `hasActiveMainTabSelection = true`.
- **Smart tag isolation on Lite / unscanned libraries**: smart tag sections in `TagsHubSection` and `PhotosTab` must hide completely when `smartTagAvailability` counts are 0, and `TagDetailScreen` for a smart tag must hide custom-tag-only actions (`编辑标签`, `置顶到首页`, `删除标签`, `移出标签`).
- **Trashed photo exclusion in tag cover thumbnails & batch removal**: moving a tag's latest photo to Trash must immediately exclude it from `UserTagDao.TagWithCount.latestCoverPath` and count, and batch-deleting multiple tags in `TagsHubSection` must leave every media file intact in Room and on disk.

---

## File Structure

- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/dao/UserTagDao.kt` — add `latestCoverPath: String? = null` subquery to `TagWithCount` queries.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt` — add `deleteUserTags(tagIds: List<Long>)`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt` — expose `deleteUserTags(tagIds: List<Long>)`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/UiCommon.kt` — add shared `shareMultipleMediaFiles(context, paths)` and `AlbumSourceTab` enum (`FOLDERS`, `CUSTOM`, `TAGS`).
- **Create** `app/src/main/java/com/renyxin/localalbum/ui/components/MediaSelectionBar.kt` — shared `SelectionAction`, `MediaSelectionTopBar`, `MediaSelectionBottomBar`.
- **Create** `app/src/main/java/com/renyxin/localalbum/ui/components/DisplayOptionsMenu.kt` — shared `DisplayMenuSection`, `DisplayMenuOption`, `DisplayOptionsButton`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/components/OrganizationDialogs.kt` — add reusable `TagCreateEditDialog` (create + edit with duplicate-name inline error, color picker, pin toggle).
- **Create** `app/src/main/java/com/renyxin/localalbum/ui/screens/TagDetailScreen.kt` — full-featured tag detail screen for both custom tags and smart tags.
- **Create** `app/src/main/java/com/renyxin/localalbum/ui/screens/TagsHubSection.kt` — complete Tags Hub view inside `AlbumsTab` (search, cover card grid & compact list, sort, per-item menu, long-press batch tag delete, smart tags section).
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumsTabScreen.kt` — 3-segment top bar (`文件夹 | 分类 | 标签`) + single `DisplayOptionsButton` (grid/tree, 2/3 cols, sort synced with `SettingsViewModel`) + contextual `+` button + `TagsHubSection` integration.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screens/SearchScreen.kt` — landing vs results Back behavior + tiered `BackHandler`, persistent Active Filter Strip, Paging-aware result count header, square-grid long-press multi-select with `MediaSelectionTopBar` + `MediaSelectionBottomBar`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screens/PhotosTabScreen.kt` — compact `108.dp` `QuickAccessCard`, split tag strip + fixed right-side `DisplayOptionsButton`, long-press tag chip menu, `BackHandler` to clear home filters, `onOpenTagsHub` & `onSelectionModeChanged`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screen/TimelineScreen.kt` — replace bottom floating pill with `MediaSelectionTopBar` + `MediaSelectionBottomBar`, add `showSelectAll` and `onSelectionModeChanged`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumDetailScreen.kt` — unify sort/filter/view/columns into `DisplayOptionsButton`, migrate multi-select actions to `MediaSelectionTopBar` + `MediaSelectionBottomBar`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screens/CustomAlbumDetailScreen.kt` — add `DisplayOptionsButton` (columns/filter) and migrate multi-select actions to `MediaSelectionTopBar` + `MediaSelectionBottomBar`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt` — add `Screen.TagDetail` & `Screen.SmartTagDetail` routes/codecs, lift `albumsSourceTab` & `hasActiveMainTabSelection`, wire `MediaViewerScreen.onFilterByTag` to `Screen.TagDetail`, coordinate phone `NavigationBar` & `GlobalProgressIndicator` hiding during selection.
- **Create/Modify Tests**:
  - Modify `app/src/test/java/com/renyxin/localalbum/data/repo/M3RepositoryAndSearchFixesTest.kt` (or `core/model/UserOrganizationTest.kt`) — DAO/Repo cover thumbnail & batch tag delete tests.
  - Create `app/src/test/java/com/renyxin/localalbum/ui/components/SharedUiComponentsTest.kt` — unit/Compose tests for `MediaSelectionBottomBar` overflow & `DisplayOptionsButton`.
  - Modify `app/src/test/java/com/renyxin/localalbum/e2e/harness/ComposeE2eUtils.kt` — update `scrollHomeTagBarToKey` for new tag bar anchors.
  - Modify `app/src/test/java/com/renyxin/localalbum/e2e/MultiLevelAlbumsE2eTest.kt` — update & expand for 3-segment switcher, unified `DisplayOptionsButton`, detail bottom selection bars.
  - Modify `app/src/test/java/com/renyxin/localalbum/e2e/UnifiedTagsAndSearchE2eTest.kt` — update & expand for `TagsHubSection`, `TagDetailScreen` (back, remove-from-tag, delete media, delete tag auto-back), `SearchScreen` (active filter strip, Back to landing, result multi-select), `PhotosTab` (display menu, Back clears filter, nav bar hides on selection).

---

### Task 1: Data Layer Tag Covers, Batch Tag Delete & Shared Media Share Utility

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/UserTagDao.kt:14-60`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt:2796-2816`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt:987-990`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/UiCommon.kt:35-42,135-142`
- Test: `app/src/test/java/com/renyxin/localalbum/data/repo/M3RepositoryAndSearchFixesTest.kt`

**Interfaces:**
- Consumes: existing `UserTagDao`, `AlbumRepository.deleteUserTag(tagId)`, `AlbumViewModel`.
- Produces:
  - `UserTagDao.TagWithCount(..., val latestCoverPath: String? = null)`
  - `AlbumRepository.deleteUserTags(tagIds: List<Long>)`
  - `AlbumViewModel.deleteUserTags(tagIds: List<Long>)`
  - `enum class AlbumSourceTab(val label: String) { FOLDERS("文件夹"), CUSTOM("分类"), TAGS("标签") }` in `com.renyxin.localalbum.ui`
  - `internal fun shareMultipleMediaFiles(context: Context, paths: List<String>)` in `com.renyxin.localalbum.ui`

- [ ] **Step 1: Write failing repository tests for `latestCoverPath` (excluding trashed) and `deleteUserTags`**

Add two `@Test` methods in `M3RepositoryAndSearchFixesTest.kt`:
- `tagWithCount_latestCoverPath_picksNewestNonTrashedThumbnailOrPath`: seed 2 photos (older + newer) tagged with `"风景"`, assert `getTagsWithCounts()` returns the newer photo's `thumbnailPath ?: filePath`; mark newer photo trashed via `deleteMediaItems`, assert `latestCoverPath` falls back to older photo and `mediaCount == 1`.
- `deleteUserTags_batchDeletesTagsAndRefs_withoutTouchingMediaItems`: seed 2 tags attached to 2 photos, call `repository.deleteUserTags(listOf(tag1, tag2))`, assert `getTagsWithCounts()` is empty and both `media_items` rows remain non-trashed.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.data.repo.M3RepositoryAndSearchFixesTest"`
Expected: FAIL (compile error: `latestCoverPath` / `deleteUserTags` not defined).

- [ ] **Step 3: Implement `latestCoverPath` in `UserTagDao`, `deleteUserTags` in `AlbumRepository`/`AlbumViewModel`, and shared helpers in `UiCommon.kt`**

- In `UserTagDao.kt`: add `val latestCoverPath: String? = null` to `TagWithCount`, and add the correlated subquery (`COALESCE(m2.thumbnailPath, m2.filePath)` ordered by `m2.capturedAtMs DESC, m2.filePath ASC LIMIT 1` where `m2.isTrashed = 0`) to both `observeTagsWithCounts()` and `getTagsWithCounts()`.
- In `AlbumRepository.kt`: add `suspend fun deleteUserTags(tagIds: List<Long>)` calling `deleteUserTag(id)` for each distinct ID.
- In `AlbumViewModel.kt`: add `fun deleteUserTags(tagIds: List<Long>)` launching `repository.deleteUserTags(tagIds)` on `viewModelScope`.
- In `UiCommon.kt`: add `internal enum class AlbumSourceTab(val label: String) { FOLDERS("文件夹"), CUSTOM("分类"), TAGS("标签") }` and extract `internal fun shareMultipleMediaFiles(context: Context, paths: List<String>)` (identical logic to `PhotosTabScreen.kt`).

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.data.repo.M3RepositoryAndSearchFixesTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/renyxin/localalbum/data/db/dao/UserTagDao.kt \
        app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt \
        app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt \
        app/src/main/java/com/renyxin/localalbum/ui/UiCommon.kt \
        app/src/test/java/com/renyxin/localalbum/data/repo/M3RepositoryAndSearchFixesTest.kt
git commit -m "feat(data): add tag cover thumbnail subquery, batch tag deletion, and shared UI helpers"
```

---

### Task 2: Shared Selection Bar, Unified Display Menu & Reusable Tag Create/Edit Dialog

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/ui/components/MediaSelectionBar.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/ui/components/DisplayOptionsMenu.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/components/OrganizationDialogs.kt:323-548`
- Test: `app/src/test/java/com/renyxin/localalbum/ui/components/SharedUiComponentsTest.kt`

**Interfaces:**
- Consumes: `PRESET_TAG_COLORS`, `parseTagColorOrNull`, `UserTagEntity` from `OrganizationDialogs.kt` / entities.
- Produces:
  - `data class SelectionAction(val label: String, val icon: ImageVector, val contentDescription: String = label, val isDestructive: Boolean = false, val enabled: Boolean = true, val onClick: () -> Unit)`
  - `@Composable fun MediaSelectionTopBar(selectedCount: Int, titleText: String = "已选 $selectedCount 项", onClose: () -> Unit, isAllSelected: Boolean = false, onToggleSelectAll: (() -> Unit)? = null, modifier: Modifier = Modifier)`
  - `@Composable fun MediaSelectionBottomBar(actions: List<SelectionAction>, modifier: Modifier = Modifier)`
  - `data class DisplayMenuOption(val label: String, val selected: Boolean, val icon: ImageVector? = null, val enabled: Boolean = true, val onClick: () -> Unit)`
  - `data class DisplayMenuSection(val title: String, val options: List<DisplayMenuOption>)`
  - `@Composable fun DisplayOptionsButton(icon: ImageVector, sections: List<DisplayMenuSection>, contentDescription: String = "显示方式", hasActiveIndicator: Boolean = false, modifier: Modifier = Modifier)`
  - `@Composable fun TagCreateEditDialog(title: String, confirmText: String, initialName: String = "", initialColorHex: String? = null, initialPinned: Boolean = false, onSubmit: suspend (name: String, colorHex: String?, pinned: Boolean) -> Boolean, onDismiss: () -> Unit)`

- [ ] **Step 1: Write failing Compose unit tests in `SharedUiComponentsTest.kt`**

Test:
- `mediaSelectionBottomBar_overflowsBeyondFiveActionsIntoMoreMenu`: pass 6 `SelectionAction`s, assert first 4 actions + `"更多"` are displayed, tapping `"更多"` reveals actions 5 & 6 and invokes callback.
- `displayOptionsButton_opensMenuAndInvokesOption`: render `DisplayOptionsButton` with 2 sections, click `contentDescription = "显示方式"`, assert section headers and options are visible and clicking an option triggers `onClick`.
- `tagCreateEditDialog_showsDuplicateConflictErrorAndStaysOpen`: pass `onSubmit = { _, _, _ -> false }`, enter `"旅行"`, tap confirm, assert `"已存在同名标签"` is displayed and dialog remains open.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.ui.components.SharedUiComponentsTest"`
Expected: FAIL (classes not found).

- [ ] **Step 3: Implement `MediaSelectionBar.kt`, `DisplayOptionsMenu.kt`, and `TagCreateEditDialog`**

- `MediaSelectionBar.kt`:
  - `MediaSelectionTopBar`: Material 3 `TopAppBar` with `primaryContainer` background, `Close` (`"取消选择"`), single-line title, optional select-all toggle (`CheckCircle` / `SelectAll`, `"取消全选"` / `"全选"`).
  - `MediaSelectionBottomBar`: full-width docked `Surface(color = surfaceContainerHigh, tonalElevation = 4.dp, shadowElevation = 8.dp)` + `navigationBarsPadding()`; if `actions.size <= 5`, render all equal-width `weight(1f)` items (≥ 48dp height, 22dp icon + 1-line `labelSmall`, explicit `semantics { contentDescription = action.contentDescription }` so existing E2E matchers like `"批量取消收藏"` / `"批量移入回收站"` work cleanly!); if `actions.size > 5`, render first 4 + `"更多"` button opening a `DropdownMenu` with remaining actions.
- `DisplayOptionsMenu.kt`:
  - `DisplayOptionsButton`: `Box` wrapping `IconButton` (with subtle 7dp primary dot in `TopEnd` when `hasActiveIndicator == true`) + `DropdownMenu` rendering non-empty `DisplayMenuSection`s separated by `HorizontalDivider`, with `Icons.Default.Check` trailing icon on selected options.
- `OrganizationDialogs.kt`:
  - Add `TagCreateEditDialog` supporting both create and edit modes (name `OutlinedTextField` with inline error `"已存在同名标签"`, 8-color swatch selector, `"置顶到首页快捷条"` `Switch`, async `saving` guard). Keep `TagPickerDialog`, `AddToCustomAlbumDialog`, `CustomAlbumNameDialog`, `PickTargetCustomAlbumDialog` intact.

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.ui.components.SharedUiComponentsTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/renyxin/localalbum/ui/components/MediaSelectionBar.kt \
        app/src/main/java/com/renyxin/localalbum/ui/components/DisplayOptionsMenu.kt \
        app/src/main/java/com/renyxin/localalbum/ui/components/OrganizationDialogs.kt \
        app/src/test/java/com/renyxin/localalbum/ui/components/SharedUiComponentsTest.kt
git commit -m "feat(ui): add shared MediaSelectionBar, DisplayOptionsButton, and TagCreateEditDialog"
```

---

### Task 3: Independent `TagDetailScreen` & `LocalAlbumApp` Navigation / Selection Coordination

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/ui/screens/TagDetailScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt:197-325,505-605,748-756,950-1230,1248-1349`
- Test: `app/src/test/java/com/renyxin/localalbum/ui/LocalAlbumNavigationCodecTest.kt` (create or extend existing codec test)

**Interfaces:**
- Consumes: `MediaSelectionTopBar`, `MediaSelectionBottomBar`, `DisplayOptionsButton`, `TagCreateEditDialog`, `TagColorDot`, `PagedTimelineScreen` (or dedicated Paging grid + fast scroll), `AlbumViewModel`, `shareMultipleMediaFiles`, `AlbumSourceTab`.
- Produces:
  - `@Composable fun TagDetailScreen(tagId: Long?, smartTagKey: SmartTagKey?, fallbackName: String, viewModel: AlbumViewModel, onBack: () -> Unit, onMediaClick: (MediaItem, MediaQueryContext) -> Unit, onBatchTag: (List<String>) -> Unit, onBatchAddToAlbum: (List<String>) -> Unit)`
  - `Screen.TagDetail(val tagId: Long, val fallbackName: String = "")` and `Screen.SmartTagDetail(val smartTagKey: String)` in `LocalAlbumApp.kt`
  - Lifted `albumsSourceTab: AlbumSourceTab`, `onOpenTagsHub: () -> Unit`, and `hasActiveMainTabSelection: Boolean` in `LocalAlbumApp.kt`

- [ ] **Step 1: Write failing navigation codec test for `Screen.TagDetail`, `Screen.SmartTagDetail`, and legacy `"tag-search"` decode**

In `LocalAlbumNavigationCodecTest.kt`:
- Assert `decodeScreen(encodeScreen(Screen.TagDetail(42L, "旅行"))!!) == Screen.TagDetail(42L, "旅行")`.
- Assert `decodeScreen(encodeScreen(Screen.SmartTagDetail("AIGC"))!!) == Screen.SmartTagDetail("AIGC")`.
- Assert `decodeScreen(listOf("tag-search", "99")) == Screen.TagDetail(99L)` (backward-compatible saved-state upgrade).

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.ui.LocalAlbumNavigationCodecTest"`
Expected: FAIL (`Screen.TagDetail` / `Screen.SmartTagDetail` unresolved).

- [ ] **Step 3: Implement `TagDetailScreen.kt` and update `LocalAlbumApp.kt` routes & coordination**

- In `TagDetailScreen.kt`:
  - Support both `tagId != null` (custom tag) and `smartTagKey != null` (read-only smart tag).
  - Observe `viewModel.userTags` and `viewModel.smartTagAvailability`. For custom tags, track `var sawTag by remember(tagId) { mutableStateOf(false) }`; once `sawTag && currentTag == null`, invoke `LaunchedEffect(Unit) { onBack() }` so deleting the tag (from menu or externally) auto-returns cleanly without getting stuck!
  - Build `MediaSearchQuery` (`tagIds = listOf(tagId)` or `mediaDomain = smartTagKey.mediaDomain, onlyAigc = smartTagKey.onlyAigc`, plus `mediaType` from `MediaFilter`). Load via `viewModel.pagedSearch(query).collectAsLazyPagingItems()`.
  - Subtitle count: when `mediaFilter == MediaFilter.ALL`, show exact SQL count (`currentTag?.mediaCount` or `smartTagAvailability.countOf(smartTagKey)`, appending `" · 已置顶首页"` if pinned); when filtered (`仅图片`/`仅视频`), show `"${pagedItems.itemCount} 项"` if `append.endOfPaginationReached` else `"${pagedItems.itemCount}+ 项"`.
  - TopAppBar (normal mode): `ArrowBack` (`"返回"`), `TagColorDot` / `AutoAwesome` + title + subtitle, `DisplayOptionsButton` (媒体筛选 `全部/仅图片/仅视频` + 网格列数 `自动/3/4/5/6列`), and for custom tags `MoreVert` (`"更多操作"`) with `编辑标签`, `置顶到首页`/`取消首页置顶`, `删除标签` (confirmation dialog `"仅移除该标签与 ${count} 项媒体的关联，不会删除手机中的原始照片或视频"`).
  - Multi-select mode: long-press enters selection, `BackHandler(enabled = isSelectionMode)` exits selection first; `MediaSelectionTopBar` (with `"全选"` over loaded items) + `MediaSelectionBottomBar`:
    - Custom tag: `移出标签` (`Icons.AutoMirrored.Filled.LabelOff`, calls `viewModel.applyBatchTagChanges(paths, emptySet(), setOf(tagId))`), `打标`, `分类`, `删除` (`"批量移入回收站"`, confirmation dialog), `更多` (`收藏`, `分享`).
    - Smart tag: `打标`, `分类`, `收藏`, `分享`, `删除` (`"批量移入回收站"`, confirmation dialog).
  - Empty state: icon + `"该标签下暂无媒体"` + guidance text; if `mediaFilter != MediaFilter.ALL`, show `TextButton("显示全部类型")`.
- In `LocalAlbumApp.kt`:
  - Add `Screen.TagDetail` & `Screen.SmartTagDetail` to `Screen`, `encodeScreen`, `decodeScreen` (mapping legacy `"tag-search"` to `Screen.TagDetail`), `navigationStateKey`, and the `when (s)` router.
  - Route `MediaViewerScreen`'s `onFilterByTag = { tagId -> navigateTo(Screen.TagDetail(tagId)) }`.
  - Lift `var albumsSourceTab by rememberSaveable { mutableStateOf(AlbumSourceTab.FOLDERS) }` and `var hasActiveMainTabSelection by remember { mutableStateOf(false) }` with `LaunchedEffect(currentTab) { hasActiveMainTabSelection = false }`.
  - Hide phone `NavigationBar` (`bottomBar = if (isTablet || hasActiveMainTabSelection) ...`) and hide `GlobalProgressIndicator` (`!hasActiveMainTabSelection && shouldShowGlobalProgressIndicator(...)`) when main-tab selection is active.
  - Wire `onOpenTagsHub = { albumsSourceTab = AlbumSourceTab.TAGS; currentTab = MainTabIndex.ALBUMS; backStack = listOf(Screen.Main) }` to `PhotosTab` and `SearchScreen`.

- [ ] **Step 4: Run codec test and compile check**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.ui.LocalAlbumNavigationCodecTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/renyxin/localalbum/ui/screens/TagDetailScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt \
        app/src/test/java/com/renyxin/localalbum/ui/LocalAlbumNavigationCodecTest.kt
git commit -m "feat(ui): add TagDetailScreen and wire tag routes and selection bar coordination"
```

---

### Task 4: Albums Tab 3-Segment Hub, Unified Display Menu & Full `TagsHubSection`

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/ui/screens/TagsHubSection.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumsTabScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt` (pass `settingsViewModel`, `sourceTab`, `onSourceTabChange`, `onTagClick`, `onSmartTagClick`, `onSelectionModeChanged` to `AlbumsTab`)
- Test: `app/src/test/java/com/renyxin/localalbum/e2e/MultiLevelAlbumsE2eTest.kt`

**Interfaces:**
- Consumes: `UserTagDao.TagWithCount` (with `latestCoverPath`), `AlbumViewModel.deleteUserTags`, `AlbumSourceTab`, `DisplayOptionsButton`, `MediaSelectionTopBar`, `MediaSelectionBottomBar`, `TagCreateEditDialog`, `SettingsViewModel.setAlbumSortMode`.
- Produces:
  - `@Composable internal fun TagsHubSection(userTags: List<UserTagDao.TagWithCount>, smartTagAvailability: SmartTagAvailability, isListView: Boolean, sortMode: TagHubSortMode, onOpenTag: (UserTagDao.TagWithCount) -> Unit, onOpenSmartTag: (SmartTagKey) -> Unit, onCreateTag: () -> Unit, onEditTag: (UserTagDao.TagWithCount) -> Unit, onTogglePin: (Long, Boolean) -> Unit, onDeleteTag: (UserTagDao.TagWithCount) -> Unit, onBatchDeleteTags: (List<Long>) -> Unit, onSelectionModeChanged: (Boolean) -> Unit, modifier: Modifier = Modifier)`
  - Updated `AlbumsTab(...)` with 3-segment switcher (`文件夹 | 分类 | 标签`), single `DisplayOptionsButton` (contentDescription = `"显示方式"`), contextual `+` button, and `SettingsViewModel` sort sync.

- [ ] **Step 1: Update `MultiLevelAlbumsE2eTest.kt` for the new unified Display menu & 3-segment switcher**

Update `MultiLevelAlbumsE2eTest.kt`:
- Replacing direct click on `"树形"` chip with clicking `contentDescription = "显示方式"` then clicking `"树形目录"`.
- Replacing `"自定义分类"` click with `"分类"` segment click.
- Adding verification that switching to `"标签"` segment shows the Tags Hub, creating a tag works, and switching display mode between `"卡片网格"` and `"紧凑列表"` works.

- [ ] **Step 2: Run `MultiLevelAlbumsE2eTest` to confirm it fails against the old UI**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.MultiLevelAlbumsE2eTest"`
Expected: FAIL (old `"树形"` chip UI doesn't have `"显示方式"` menu or `"标签"` segment).

- [ ] **Step 3: Implement `TagsHubSection.kt` and refactor `AlbumsTabScreen.kt`**

- `TagsHubSection.kt`:
  - `enum class TagHubSortMode(val label: String) { PINNED_FIRST("置顶优先"), COUNT_DESC("按照片数"), NAME_ASC("按名称") }`
  - Compact search field when `userTags.size > 6` to filter tags by name.
  - Long-press on any custom tag enters multi-select mode (`BackHandler(enabled = isSelectionMode)` exits; notifies `onSelectionModeChanged(isSelectionMode)`): renders `MediaSelectionTopBar` (`"已选 ${selectedTagIds.size} 个标签"` + `"全选"` over visible tags) + bottom `MediaSelectionBottomBar` with `"删除标签"` (`isDestructive = true`) opening confirmation dialog `"将删除选中的 N 个标签及其媒体关联，不会删除磁盘上的原始照片或视频"`.
  - Card Grid mode (2 columns default): rounded card with 16:10 cover (`AsyncImage` on `tag.latestCoverPath` if non-null, else tinted placeholder with large `Label` icon), top-start pinned chip when `tag.pinned`, top-end `⋮` menu (`查看照片`, `编辑标签`, `置顶到首页`/`取消置顶`, `删除标签`), bottom color dot + name + `"${tag.mediaCount} 项"`.
  - Compact List mode: 48dp rounded cover/icon + name/count/pinned + single trailing `⋮` menu.
  - Smart tags section (rendered ONLY when `smartTagAvailability.availableSearchTags().isNotEmpty()`): header `"智能识别标签"` + `"自动生成 · 只读"` + clickable chips/cards opening `onOpenSmartTag(key)`.
- `AlbumsTabScreen.kt`:
  - Accept `sourceTab: AlbumSourceTab`, `onSourceTabChange: (AlbumSourceTab) -> Unit`, `settingsViewModel: SettingsViewModel`, `onTagClick: (UserTagDao.TagWithCount) -> Unit`, `onSmartTagClick: (SmartTagKey) -> Unit`, `onSelectionModeChanged: (Boolean) -> Unit`.
  - Replace top `FilterChip` row with a single non-scrolling `Row` (`padding(horizontal = 12.dp, vertical = 8.dp)`):
    - `SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f))` for `AlbumSourceTab.entries` (`文件夹`, `分类`, `标签`), using `icon = {}` (no bulky check/leading icon crowding 360dp width!).
    - `DisplayOptionsButton` with context-aware sections:
      - For `FOLDERS` / `CUSTOM`: `浏览方式` (`网格视图`, `树形目录`), `网格列数` (`2列`, `3列`, enabled when `!isTreeView`), `排序方式` (`按名称`, `按日期`, `按大小`, `按数量` wired to `settingsViewModel.setAlbumSortMode(mode) { viewModel.rebuildAlbumTree() }`).
      - For `TAGS`: `浏览方式` (`卡片网格`, `紧凑列表`), `排序方式` (`置顶优先`, `按照片数`, `按名称`).
    - Contextual `+` `IconButton` when `sourceTab == CUSTOM` (`"新建自定义分类"`) or `sourceTab == TAGS` (`"新建标签"`).
  - Pass `gridColumns` (2 or 3) to `HierarchicalFolderGridView` and `HierarchicalCustomAlbumGridView`.
  - Host `TagCreateEditDialog` (create & edit) and tag delete confirmation dialog inside `AlbumsTab` when on `TAGS` segment; hide top segment bar while `TagsHubSection` is in multi-select mode so `MediaSelectionTopBar` takes over cleanly.

- [ ] **Step 4: Run `MultiLevelAlbumsE2eTest` on Lite & Full**

Run: `./gradlew testLiteDebugUnitTest testFullDebugUnitTest --tests "com.renyxin.localalbum.e2e.MultiLevelAlbumsE2eTest"`
Expected: PASS on both flavors.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/renyxin/localalbum/ui/screens/TagsHubSection.kt \
        app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumsTabScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt \
        app/src/test/java/com/renyxin/localalbum/e2e/MultiLevelAlbumsE2eTest.kt
git commit -m "feat(ui): unify AlbumsTab 3-segment hub, DisplayOptionsButton, and full TagsHubSection"
```

---

### Task 5: `SearchScreen` Active Filter Strip, Back-Navigation Fix & Result Multi-Select

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/SearchScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt` (pass new SearchScreen callbacks: `isStandaloneScreen`, `onSelectionModeChanged`, `onBatchTag`, `onBatchAddToAlbum`, `onBatchSetFavorite`, `onBatchTrash`, `onRemoveTagFromFiles`, `onOpenTagsHub`)
- Test: `app/src/test/java/com/renyxin/localalbum/e2e/UnifiedTagsAndSearchE2eTest.kt` (add search Back-return & multi-select test)

**Interfaces:**
- Consumes: `MediaSelectionTopBar`, `MediaSelectionBottomBar`, `shareMultipleMediaFiles`, `AlbumViewModel` batch operations.
- Produces: updated `SearchScreen(...)` with:
  - `isStandaloneScreen: Boolean = false`
  - `onSelectionModeChanged: (Boolean) -> Unit = {}`
  - `onBatchTag: ((List<String>) -> Unit)? = null`
  - `onBatchAddToAlbum: ((List<String>) -> Unit)? = null`
  - `onBatchSetFavorite: ((List<String>, Boolean) -> Unit)? = null`
  - `onBatchTrash: ((List<String>) -> Unit)? = null`
  - `onRemoveTagFromFiles: ((tagId: Long, filePaths: List<String>) -> Unit)? = null`
  - `onOpenTagsHub: (() -> Unit)? = null`

- [ ] **Step 1: Add failing E2E test in `UnifiedTagsAndSearchE2eTest.kt` for Search quick-tag Back navigation and result multi-select deletion**

Add `@Test fun searchQuickTag_showsActiveFilterStrip_backReturnsToLanding_andMultiSelectDeletesMedia`:
- Seed 2 photos tagged `"海边"`, open `"搜索"` tab.
- Assert no `"返回"` arrow on Search landing in Main Tab.
- Tap `"海边 2"` chip under `"按标签快速筛选"` -> assert `"清空"` (Active Filter Strip) and both photos are displayed.
- Long-press photo 1 -> assert `"已选 1 项"` -> tap `"移出标签"` -> assert photo 1 disappears from `"海边"` results while still existing non-trashed in Room.
- Long-press photo 2 -> tap `"批量移入回收站"` -> confirm `"移入回收站"` dialog -> assert photo 2 is trashed in Room.
- Press system Back (or tap `"返回搜索首页"`) -> assert Search returns to landing (`"输入关键词或点选下方标签查找媒体"`) and stays on `"搜索"` tab (does NOT jump to Photos Tab!).

- [ ] **Step 2: Run the new test to confirm it fails**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.UnifiedTagsAndSearchE2eTest.searchQuickTag_showsActiveFilterStrip_backReturnsToLanding_andMultiSelectDeletesMedia"`
Expected: FAIL.

- [ ] **Step 3: Refactor `SearchScreen.kt` and update call sites in `LocalAlbumApp.kt`**

- Helper `clearAllSearchState()` resets `query = ""`, `typeFilter = ALL`, `dateFrom = null`, `dateTo = null`, `cameraFilter = null`, `selectedSmartTagName = null`, `selectedTagIds = emptyList()`, `tagMatchAll = true`, `aigcModelFilter = null`, `onlyFavorite = false`, `optionalSearchMode.onClear()`.
- Tiered `BackHandler`:
  1. `isSelectionMode` → clears selection
  2. `showFilters` → closes filter panel
  3. `!isStandaloneScreen && inResultsState` → calls `clearAllSearchState()` to return cleanly to Search landing!
- TopBar:
  - In selection mode: `MediaSelectionTopBar` (`"已选 ${selectedPaths.size} 项"` + `"全选"` over currently loaded search items).
  - In normal mode:
    - Left icon: if `inResultsState` show `IconButton(onClick = { clearAllSearchState() })` (`contentDescription = "返回搜索首页"`); else if `isStandaloneScreen` show `IconButton(onClick = onBack)` (`contentDescription = "返回"`); else omit left arrow so search bar is clean.
    - Right filter icon: `FilterList` with compact count badge when `activeFilterCount > 0` (remove naked floating result number).
- Active Filter Strip (`AnimatedVisibility(visible = activeFilterCount > 0 && !isSelectionMode)`):
  - `LazyRow` of removable `InputChip`s (each user tag, smart tag, typeFilter, favorite, dateFrom/dateTo, camera, aigcModel) + `AND/OR` chip when `validTagIds.size >= 2` + `TextButton("清空")`.
- Results header strip above grid:
  - Optional mode: `"共 ${filteredOptionalResults.size} 项结果"`.
  - Paging mode: if `keywordItems.loadState.append.endOfPaginationReached` show `"共 ${keywordItems.itemCount} 项结果"` else `"已加载 ${keywordItems.itemCount}+ 项结果"`.
- Results grid:
  - Square `aspectRatio(1f)` thumbnails with `combinedClickable` (tap opens viewer, long-press enters multi-select) and selection checkmark overlay.
  - Bottom `MediaSelectionBottomBar` (with trash confirmation dialog): if `validTagIds.size == 1 && query.isBlank() && onRemoveTagFromFiles != null`, include `移出标签` (`"移出标签"`) alongside `打标`, `分类`, `删除` (`"批量移入回收站"`), `更多` (`收藏`, `分享`); otherwise `打标`, `分类`, `收藏`, `分享`, `删除`.
- Landing `"按标签快速筛选"` right action calls `onOpenTagsHub` (`"标签页"`).

- [ ] **Step 4: Run `UnifiedTagsAndSearchE2eTest` (new test + existing search test)**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.UnifiedTagsAndSearchE2eTest.search*"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/renyxin/localalbum/ui/screens/SearchScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt \
        app/src/test/java/com/renyxin/localalbum/e2e/UnifiedTagsAndSearchE2eTest.kt
git commit -m "feat(ui): fix SearchScreen tag back-navigation, active filter strip, and multi-select actions"
```

---

### Task 6: Streamline `PhotosTabScreen`, `TimelineScreen`, `AlbumDetailScreen`, and `CustomAlbumDetailScreen`

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/PhotosTabScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screen/TimelineScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumDetailScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/CustomAlbumDetailScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt` (pass `onOpenTagsHub`, `onOpenTagDetail`, `onSelectionModeChanged` to `PhotosTab` & `Favorites`)

**Interfaces:**
- Consumes: `MediaSelectionTopBar`, `MediaSelectionBottomBar`, `DisplayOptionsButton`, `TagCreateEditDialog`, `shareMultipleMediaFiles`.
- Produces:
  - `PagedTimelineScreen(..., showSelectAll: Boolean = false, onSelectionModeChanged: (Boolean) -> Unit = {})`
  - `PhotosTab(..., onOpenTagsHub: () -> Unit, onOpenTagDetail: (Long, String) -> Unit, onSelectionModeChanged: (Boolean) -> Unit)`
  - Unified `DisplayOptionsButton` and bottom `MediaSelectionBottomBar` on `AlbumDetailScreen` and `CustomAlbumDetailScreen`.

- [ ] **Step 1: Update `TimelineScreen.kt` (`PagedTimelineScreen`) to use `MediaSelectionTopBar` + `MediaSelectionBottomBar`**

- Replace the bottom floating pill in `PagedTimelineScreen` with:
  - `LaunchedEffect(isSelectionMode) { onSelectionModeChanged(isSelectionMode) }` and `DisposableEffect(Unit) { onDispose { onSelectionModeChanged(false) } }`.
  - Top `AnimatedVisibility(visible = isSelectionMode)` docking `MediaSelectionTopBar` (with optional `"全选"` controlled by `showSelectAll: Boolean = false` — `false` on `PhotosTab`, `true` on `Favorites`).
  - Bottom `AnimatedVisibility(visible = isSelectionMode)` docking `MediaSelectionBottomBar` with actions (`打标`, `分类`, `收藏`/`取消收藏` with `contentDescription = if (batchFavoriteTarget) "批量收藏" else "批量取消收藏"`, `分享`, `删除` with `contentDescription = "批量移入回收站"`).
  - Adjust grid top/bottom content padding cleanly while `isSelectionMode` is active so first/last rows aren't clipped by selection bars.

- [ ] **Step 2: Streamline `PhotosTabScreen.kt`**

- Trim `QuickAccessCard` height from `132.dp` to `108.dp`.
- Split `UnifiedHomeTagAndDensityBar` into a clean `Row(verticalAlignment = Alignment.CenterVertically)`:
  - Left `LazyRow(Modifier.weight(1f))`: `全部` + custom tags (pinned first; tapping filters timeline, long-press opens quick menu `查看标签详情` / `编辑标签` / `置顶/取消置顶` / `删除标签`) + available smart tags + `"标签页"` shortcut chip (`onOpenTagsHub`).
  - Right fixed `DisplayOptionsButton` (`hasActiveIndicator = hideClutter || gridColumnsPref in 3..6`):
    - Section `网格列数`: `自动` / `3列` / `4列` / `5列` / `6列`
    - Section `显示过滤`: `隐藏截图与文档` (toggle)
    - Section `标签`: `管理全部标签` (`onOpenTagsHub`)
- Track `var isTimelineSelecting by remember { mutableStateOf(false) }` forwarded to `onSelectionModeChanged`; add `BackHandler(enabled = hasActiveUnifiedFilter && !isTimelineSelecting)` clearing all active home filters back to `全部`!
- Remove duplicate local `shareMultipleMediaFiles` (use `UiCommon.kt`) and remove local `TagManagerDialog` (use `TagCreateEditDialog` for quick edit from long-press menu).

- [ ] **Step 3: Unify `AlbumDetailScreen.kt` and `CustomAlbumDetailScreen.kt`**

- `AlbumDetailScreen.kt`:
  - Replace the 3 separate top-bar action icons (sort / filter / view toggle) with a single `DisplayOptionsButton` containing sections: `浏览方式` (`网格视图`, `按日期分组`), `网格列数` (`3列`, `4列`, `5列`, enabled in grid mode), `媒体筛选` (`全部`, `仅图片`, `仅视频`), `排序方式` (all 8 `SortMode` entries).
  - Replace the 6-icon selection `TopAppBar` with `MediaSelectionTopBar` (`titleText = "已选 ${selectedPaths.size} 项"`, `"全选"` toggle) + `Scaffold.bottomBar` hosting `MediaSelectionBottomBar`: `打标`, `分类`, `收藏`, `删除`, `更多` (`设为封面` when single selection, `分享`).
- `CustomAlbumDetailScreen.kt`:
  - Add `DisplayOptionsButton` to top bar (beside `MoreVert` for album management): `网格列数` (`3列`, `4列`, `5列`), `媒体筛选` (`全部`, `仅图片`, `仅视频`), and `显示范围` (`含子分类`, `仅本级`, when `children.isNotEmpty()`), keeping the quick inline `含子分类 / 仅本级` chip when children exist.
  - Replace the 5-icon selection `TopAppBar` with `MediaSelectionTopBar` (`"已选 ${selectedPaths.size} 项"` + `"全选"`) + `Scaffold.bottomBar` hosting `MediaSelectionBottomBar`: `移出分类` (`contentDescription = "移出当前分类"`), `移至分类` (`contentDescription = "移至其他分类"`), `打标`, `删除`, `更多` (`收藏`, `分享`).

- [ ] **Step 4: Run `ViewerFavoritesTrashBackupE2eTest` & `ThemeAndSettingsE2eTest` to verify zero regressions**

Run: `./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.ViewerFavoritesTrashBackupE2eTest" --tests "com.renyxin.localalbum.e2e.ThemeAndSettingsE2eTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/com/renyxin/localalbum/ui/screen/TimelineScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/screens/PhotosTabScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumDetailScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/screens/CustomAlbumDetailScreen.kt \
        app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt
git commit -m "feat(ui): unify PhotosTab, Timeline, AlbumDetail, and CustomAlbumDetail display and selection UX"
```

---

### Task 7: Complete Dual-Flavor E2E Coverage & Physical Device Install + Live Verification

**Files:**
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/harness/ComposeE2eUtils.kt:276-295`
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/UnifiedTagsAndSearchE2eTest.kt`
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/MultiLevelAlbumsE2eTest.kt`

**Interfaces:**
- Consumes: all newly refactored screens and flows from Tasks 1–6.
- Produces: green full/lite unit + Robolectric E2E suites and live-verified APK on connected device `f9868963`.

- [ ] **Step 1: Update `ComposeE2eUtils.kt`, `UnifiedTagsAndSearchE2eTest.kt`, and `MultiLevelAlbumsE2eTest.kt` to cover every Review Focus case**

Ensure E2E assertions explicitly verify:
1. `PhotosTab`: fixed `"显示方式"` menu toggles `"隐藏截图与文档"` and columns; system Back clears active home tag filter back to `"全部"`; entering multi-select hides phone `NavigationBar` (`Role.Tab` `"相册"` disappears) and exiting restores it; trash requires confirmation.
2. `AlbumsTab → 标签` (`TagsHubSection`): displays seeded tags with covers, creates tag, detects rename conflict inline error (`"已存在同名标签"`), long-press multi-select batch-deletes tags without deleting media files, and hides smart tags when unavailable (Lite).
3. `TagDetailScreen`: opening a tag from `TagsHubSection` AND from `MediaViewerScreen` (`onFilterByTag`) navigates cleanly, Back returns to previous screen, long-press `"移出标签"` removes tag ref without deleting photo, `"批量移入回收站"` trashes after confirmation, and deleting the tag from `MoreVert` auto-returns to `TagsHubSection` preserving original media.
4. `AlbumsTab → 文件夹 / 分类`: unified `"显示方式"` menu switches between `"网格视图"` / `"树形目录"`, grid columns, and sort order; `AlbumDetailScreen` switches to `"按日期分组"` via `"显示方式"` menu and uses bottom multi-select bar.

- [ ] **Step 2: Run full unit & E2E suites on BOTH `fullDebug` and `liteDebug`**

Run: `./gradlew testFullDebugUnitTest testLiteDebugUnitTest`
Expected: `BUILD SUCCESSFUL` with 0 failures across both flavors.

- [ ] **Step 3: Commit finalized test updates**

```bash
git add app/src/test/java/com/renyxin/localalbum/e2e/
git commit -m "test(e2e): update and expand Full/Lite E2E coverage for redesigned tags and albums UI"
```

- [ ] **Step 4: Build & install `fullDebug` APK on connected device `f9868963` and live-verify**

Run:
```bash
./gradlew installFullDebug
adb -s f9868963 shell monkey -p com.renyxin.localalbum.debug -c android.intent.category.LAUNCHER 1
```
Then exercise and capture screenshots on `f9868963` (`adb exec-out screencap -p`) covering:
- Photos Tab (compact QuickAccess + streamlined tag strip + fixed Display button + selection bar with hidden NavigationBar)
- Albums Tab (`文件夹 | 分类 | 标签` single-row segmented bar + unified Display menu switching grid/tree + Tags Hub cards)
- `TagDetailScreen` (top bar, Display menu, multi-select bottom bar with `移出标签` & `删除`, Back return)
- `SearchScreen` (quick-tag click -> Active Filter Strip -> Back returns cleanly to Search landing -> multi-select)
Inspect screenshots via `read_file` to verify real rendering on hardware with zero clipping, crowding, or crashes (`adb logcat -d` check for `AndroidRuntime`).
