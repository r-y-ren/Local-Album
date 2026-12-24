# Remote Tiered Cache, Zero-Jump Grid & Offline Preview Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a persistent, user-configurable 3-way tiered remote cache (`filesDir/remote_cache/`), 3-tier SMB QoS scheduler, Media3 `SimpleCache` video caching, zero-jump Paging/Coil grids, and intuitive offline cached preview with uncached tap reminders for `ext://` SMB/SAF media.

**Architecture:** L1 Coil RAM (no wipe on `TRIM_MEMORY_UI_HIDDEN`) sits in front of an OS-persistent `filesDir/remote_cache/` L2 split into three isolated ways (`thumbs/`, `originals/`, `video/`), backed by Room v38 (`remote_cache_entries`), an in-memory fast-lookup index, scan-resistant S3-FIFO/SLRU eviction, single-flight ref-counted downloads, and 0-RTT lazy coherence. `SmbConnectionPool` adopts a 3-tier `PriorityPermitGate` (`INTERACTIVE` / `PREFETCH` / `BACKGROUND`), `VolumeMountMonitor` adds a 3-probe SMB grace window, `ext://` thumbnails decouple completely from `media_items.thumbnailPath` / `home_media_snapshot`, and UI browse/count queries gain `includeOfflineExternal` while preserving `isOnline = 0` DB invariants.

**Tech Stack:** Kotlin, Jetpack Compose, Paging 3, Room (schema v37 → v38), Coil 2.7.0, Telephoto `SubSamplingImageSource`, Media3 ExoPlayer 1.4.1 (`SimpleCache`, `CacheDataSource`, `CacheWriter`), DataStore Preferences, JUnit4 + Robolectric + kotlinx-coroutines-test.

**Spec:** [docs/superpowers/specs/2026-12-23-remote-tiered-cache-design.md](file:///mnt/data/Code/LocalAlbum-clean/docs/superpowers/specs/2026-12-23-remote-tiered-cache-design.md)

## Global Constraints

- All new core modules live in `app/src/main` with zero AI runtime dependency (`full` and `lite` flavor compatible, 100% local/LAN).
- Persistent L2 cache root is `File(context.filesDir, "remote_cache/")` with `thumbs/<ab>/`, `originals/<ab>/`, and isolated `video/`; excluded from Android Auto Backup / D2D transfer and exposed via `file_provider_paths.xml` (`remote_cache/originals/`).
- Room schema bumps `version = 37` → `38` with `MIGRATION_37_38`, registered in `AppDatabase.getDatabase(...)`, exporting `app/schemas/com.renyxin.localalbum.data.db.AppDatabase/38.json`.
- No capacity preset chips: user enters total cache cap (GB, default `8 GiB`, min `1 GiB`) and thumbnail hard cap (GB, default `6 GiB`, min `256 MiB` / `0.25 GB`), plus linked 3-way percentage ratios (default `15% / 40% / 45%`, sum always `100%`). Runtime effective budget is clamped by `StatFs` safety margin `reserveFreeBytes = maxOf(2 GiB, totalStorageBytes * 0.10)`. Overflow above the thumbnail cap redistributes proportionally to Way 2 and Way 3.
- Way 1 `cacheKey` omits `mediaKey` (`sha256("thumb:{sizeClass}:{faceKey}:{extPath}")`) so UI and `ThumbnailWorker` share hits with zero SQLite lookup; `mediaKey` is only a miss-time hint for `.localalbum/thumbs/...webp`.
- Preserve `isOnline = 0` DB invariants in `library_volumes`, `media_items`, and `home_media_snapshot`; offline preview uses `includeOfflineExternal: Boolean = false` on user-facing browse & count queries with explicit outer table alias `t`.

## Review Focus

- Low-disk safety when `effectiveTotal < 256 MiB` (or `0L`): `coerceIn(minOf(256 MiB, effective), minOf(userThumbCap, effective))` must never throw `IllegalArgumentException` and `way1 + way2 + way3 == effective`.
- Malformed or out-of-range ratio inputs (`0`, negative, `> 100`, sum != `100`): `RemoteCacheRatios.normalized()` / `adjust()` must always return values inside `[min, max]` summing to exactly `100`.
- Single-flight partial cancellation: cancelling one of two concurrent waiters must NOT abort the shared SMB download; cancelling the last waiter must abort the stream and delete `.tmp_*`.
- `PriorityPermitGate` cancellation safety & small-pool clamping (`totalPermits = 1` or `2`): cancelling queued waiters must never leak permits, and `BACKGROUND` / `PREFETCH` must never deadlock on small pools.
- Scoped eviction & SQL alias safety: `clearThumbsOnDisconnect = 1` must evict all 3 ways for that `libraryId` and only that volume's Coil RAM entries (never local/other-volume entries); offline SQL subqueries must qualify `WHERE v.libraryId = t.libraryId`.

---

## Batch 1 — Foundation, L2 Cache Core, SMB QoS & Mount Resilience

### Task 1: `RemoteCacheBudgetPolicy` & `ExternalVolumePreferencesStore`

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/RemoteCacheBudgetPolicy.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/prefs/ExternalVolumePreferencesStore.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/RemoteCacheBudgetPolicyTest.kt`

**Interfaces:**
- Produces: `RemoteCacheWay`, `RemoteCacheRatios(thumbPercent, originalPercent, videoPercent)`, `RemoteCacheBudgetSnapshot`, `RemoteCacheBudgetPolicy.compute(...)`, `interactiveOriginalAdmissionCap(way2Ceiling)`, `backgroundPromoteOriginalCap(way2Ceiling)`, and new `ExternalVolumePreferencesStore` fields/flows/setters (`remoteCacheMaxBytes`, `remoteCacheThumbCapBytes`, `remoteCacheRatios`, `allowOfflineCachedBrowse`).

- [ ] **Step 1: Write failing tests in `RemoteCacheBudgetPolicyTest.kt`** covering default 40 GiB / 6 GiB / 15-40-45 split, `userThumbCap = 2 GiB` overflow redistribution, custom `12 GiB` thumb cap on `60 GiB`, extreme low-disk `effectiveTotal = 100 MiB` & `0L`, `RemoteCacheRatios.normalized()`/`adjust()` edge cases, and `ExternalVolumePreferencesStore` persistence round-trip.
- [ ] **Step 2: Run targeted test** (`./gradlew testFullDebugUnitTest --tests com.renyxin.localalbum.core.storage.RemoteCacheBudgetPolicyTest`) — verify failure (missing symbols).
- [ ] **Step 3: Implement `RemoteCacheBudgetPolicy.kt` and extend `ExternalVolumePreferencesStore.kt`** per spec §4.2.
- [ ] **Step 4: Re-run `RemoteCacheBudgetPolicyTest`** — verify PASS.

### Task 2: Room v37 → v38 (`RemoteCacheEntryEntity`, `RemoteCacheDao`, `MIGRATION_37_38`) + Backup & FileProvider XML

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/data/db/entity/RemoteCacheEntryEntity.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/data/db/dao/RemoteCacheDao.kt`
- Create: `app/src/main/res/xml/backup_rules.xml`
- Create: `app/src/main/res/xml/data_extraction_rules.xml`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/AppDatabase.kt`
- Modify: `app/src/main/AndroidManifest.xml`
- Modify: `app/src/main/res/xml/file_provider_paths.xml`
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/requirements/Tier3SharedPairwiseRequirementsTest.kt` (update version assertion 37 → 38)
- Test: `app/src/test/java/com/renyxin/localalbum/data/db/RemoteCacheDaoTest.kt`

**Interfaces:**
- Produces: `RemoteCacheEntryEntity` (`remote_cache_entries` table), `RemoteCacheDao` (`getAllReady()`, `upsertAll(...)`, `updateAccessBatch(...)`, `deleteByKeys(...)`, `deleteByLibrary(...)`, `deleteByWay(...)`, `deleteByExtPaths(...)`, `markState(...)`), `AppDatabase.MIGRATION_37_38`, `AppDatabase.remoteCacheDao()`, exported schema `38.json`.

- [ ] **Step 1: Write failing tests in `RemoteCacheDaoTest.kt`** covering CRUD, S3-FIFO ordering query, library/way/path deletion, and `MIGRATION_37_38` SQL execution.
- [ ] **Step 2: Run targeted test** — verify failure.
- [ ] **Step 3: Implement entity, DAO, `MIGRATION_37_38`, bump `@Database(version = 38)`, add `backup_rules.xml`, `data_extraction_rules.xml`, update `AndroidManifest.xml` and `file_provider_paths.xml`, update v38 assertion in `Tier3SharedPairwiseRequirementsTest.kt`.**
- [ ] **Step 4: Run `RemoteCacheDaoTest`** — verify PASS and `38.json` exported.

### Task 3: `RemoteCacheManager`, `RemoteMediaOfflineUncachedException` & `ExternalShareCache` Facade

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/RemoteMediaOfflineUncachedException.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/RemoteCacheManager.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/storage/ExternalShareCache.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/AppContainer.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/RemoteCacheManagerTest.kt`

**Interfaces:**
- Consumes: `RemoteCacheBudgetPolicy`, `RemoteCacheDao`, `StorageBackendRegistry`, `ExternalVolumePreferencesStore`.
- Produces: `RemoteMediaOfflineUncachedException`, `VideoCacheBridge`, `RemoteCacheUsageSnapshot`, `RemoteCacheManager` (`thumbCacheKey`, `originalCacheKey`, `initializeAndReconcile`, `cleanupLegacyCacheDirOnce`, `getCachedThumb`, `getCachedOriginal`, `putThumbBytes`, `putThumbFile`, `promoteOriginalFile`, `getOrFetchOriginal`, `getOrFetchOriginalOrThrow`, `invalidatePaths`, `evictLibrary`, `evictWay`, `evictAll`, `applyBudgetAndTrim`, `attachVideoCacheBridge`, `observeUsage`, `wayUsedBytes`, `wayEntryCount`), and `ExternalShareCache.getCachedIfPresent(extPath)`.

- [ ] **Step 1: Write failing tests in `RemoteCacheManagerTest.kt`** covering S3-FIFO scan resistance, single-flight dedup & ref-counted cancellation, lazy coherence (0-RTT offline hit + background stale eviction), offline miss throwing `RemoteMediaOfflineUncachedException`, emergency trim order (Way 3 → Way 2 → Way 1), and orphan reconciliation ignoring `video/`.
- [ ] **Step 2: Run targeted test** — verify failure.
- [ ] **Step 3: Implement `RemoteMediaOfflineUncachedException`, `RemoteCacheManager`, refactor `ExternalShareCache` facade (preserving standalone mode), and wire into `AppContainer`.**
- [ ] **Step 4: Run `RemoteCacheManagerTest` and `ExternalShareCache` tests** — verify PASS.

### Task 4: SMB QoS 3-Tier `PriorityPermitGate` & `SmbConnectionPool` Upgrade

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/SmbIoPriority.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/storage/SmbConnectionPool.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/portable/PortableExternalDiscovery.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/portable/PortableSnapshotSyncEngine.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/SmbPriorityPermitGateTest.kt`

**Interfaces:**
- Produces: `SmbIoPriority`, `SmbPriorityContext`, `PriorityPermitGate`, `SmbPoolConfig` QoS fields (`maxSessionsPerShare = 8`, `interactiveReservedPermits = 4`, `prefetchInteractiveHeadroom = 2` in `forMobileRuntime()`).

- [ ] **Step 1: Write failing tests in `SmbPriorityPermitGateTest.kt`** covering background cap (max 4/8) with immediate interactive acquire, strict wakeup order (`INTERACTIVE` → `PREFETCH` → `BACKGROUND`), cancellation without permit leaks, and small-pool (`total = 1, 2`) non-deadlock.
- [ ] **Step 2: Run targeted test** — verify failure.
- [ ] **Step 3: Implement `SmbIoPriority.kt`, swap `Semaphore` for `PriorityPermitGate` in `SmbConnectionPool.kt`, and wrap `PortableExternalDiscovery` & `PortableSnapshotSyncEngine` SMB sync work in `SmbPriorityContext(SmbIoPriority.BACKGROUND)`.**
- [ ] **Step 4: Run `SmbPriorityPermitGateTest` and `SmbConnectionPoolTest`** — verify PASS.

### Task 5: `VolumeMountMonitor` Grace Window, `onWifiLost` Network Check & Scoped Eviction

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/core/portable/VolumeMountMonitor.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/AppContainer.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/portable/VolumeMountMonitorGraceWindowTest.kt`

**Interfaces:**
- Consumes: `RemoteCacheManager.evictLibrary` / `evictAll`.
- Produces: SMB 3-attempt grace window (`smbDisconnectGraceAttempts = 3`, `smbDisconnectGraceIntervalMs = 3_000L`), `onWifiLost` distinguishing no-active-network (immediate disconnect) vs active-other-network (grace probe), per-volume `clearThumbsOnDisconnect` semantics, and scoped Coil RAM eviction per `libraryId`.

- [ ] **Step 1: Write failing tests in `VolumeMountMonitorGraceWindowTest.kt`** covering 2-fail-then-succeed stays online, 3-fail disconnects, `onWifiLost` with no network disconnects immediately, `onWifiLost` with active network probes grace window, and `clearThumbsOnDisconnectDefault = true` not wiping an existing volume with `clearThumbsOnDisconnect = false`.
- [ ] **Step 2: Run targeted test** — verify failure.
- [ ] **Step 3: Implement changes in `VolumeMountMonitor.kt`, `AlbumRepository.kt`, and `AppContainer.kt`.**
- [ ] **Step 4: Run `./gradlew testFullDebugUnitTest testLiteDebugUnitTest`** — verify PASS across both flavors and `38.json` generated.

---

## Batch 2 — L1/Coil L2-First, Zero-Jump Grid, Way 3 Video Cache, Offline Preview UX & Settings

### Task 6: L1 RAM Retention, `PortableMediaCoilFetcher` L2-First + Negative Cache + Original Promotion

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/LocalAlbumApplication.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/storage/PortableMediaCoilFetcher.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/source/MediaSource.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/worker/ThumbnailWorker.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/ThumbnailTaskDao.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/image/AnalysisBitmapResolver.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/PortableMediaCoilFetcherCacheTest.kt`

**Interfaces:**
- Consumes: `RemoteCacheManager`, `SmbPriorityContext`, `RemoteMediaOfflineUncachedException`.
- Produces: L2-first Coil fetcher (including `.localalbum/` meta assets in Way 1), negative thumb TTL cache (`5 min`, cleared on resync/remount), fallback persistence + original promotion (`<= 64 MiB`), `ext://` decoupled from `thumbnail_cache_entries` / `countCurrentGridGaps()` / `reactivateCurrentDoneGridForRepair()` / `getMediaMissingThumbnails`, and `AnalysisBitmapResolver` reading Way 1 → Way 2 for `ext://`.

- [ ] **Step 1–4 (TDD):** Test L2-first offline hit, offline uncached throwing `RemoteMediaOfflineUncachedException`, negative thumb cache suppressing repeat `ENOENT`, fallback image promoting original to Way 2, and `ThumbnailTaskDao.countCurrentGridGaps()` ignoring `libraryId IS NOT NULL`.

### Task 7: Zero-Jump Grid (`gridMediaPagingConfig`, Stable `canonicalKey`, No `animateItem()`)

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/components/MediaGridCell.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screen/TimelineScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/AlbumDetailScreen.kt`

- [ ] **Step 1–4:** Add `gridMediaPagingConfig` (`enablePlaceholders = true`, `pageSize = 60`, `prefetchDistance = 40`, `initialLoadSize = 120`, `maxSize = 600`) for `pagedMedia` & `pagedMediaForDirectory`; render fixed `aspectRatio(1f)` placeholders and remove `Modifier.animateItem()`; add `canonicalKey` to `MediaGridCell` and render muted `CloudOff` icon on `RemoteMediaOfflineUncachedException`.

### Task 8: Way 3 `RemoteVideoCache` (`SimpleCache`), Stride Prefetcher & Viewer Adjacent Prefetch

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/RemoteVideoCache.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/storage/SeekableStorageDataSource.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/AppContainer.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/RemoteVideoCacheAndStrideTest.kt`

**Interfaces:**
- Produces: `RemoteVideoCache` implementing `VideoCacheBridge` (`dataSourceFactory()`, `usedBytes()`, `updateBudget()`, `evictLibrary()`, `evictAll()`, `removeResources()`, `getCachedBytes()`, `prefetchHeader()`), `SeekableStorageDataSource` upgraded to `512 KiB × 8` + serialized stride prefetcher + `RemoteMediaOfflineUncachedException` on offline miss.

- [ ] **Step 1–4 (TDD):** Test `DynamicBudgetLruEvictor` live shrink, `getCachedBytes`, `SeekableStorageDataSource` stride prefetch & offline exception, and `AppContainer` bridge attachment.

### Task 9: Offline Preview SQL (`includeOfflineExternal`), `MediaItem.isOnline` & Viewer Offline UX

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/core/model/MediaItem.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/HomeMediaSnapshotDao.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/model/DirectoryMediaQueryMapper.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/MediaDao.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/AlbumSnapshotDao.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/CustomAlbumDao.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/MediaViewerScreen.kt`
- Modify: `app/src/test/java/com/renyxin/localalbum/core/portable/VolumeMountMonitorTest.kt`

- [ ] **Step 1–4 (TDD):** Add `includeOfflineExternal` with explicit outer alias `t` across all user-facing browse & count queries; preserve `isOnline = 0` invariants; update `VolumeMountMonitorTest:529` to verify both `false` (hidden) and `true` (retained); implement Viewer offline cached-preview banner, uncached `CloudOff` card, video offline/partial-cache states, `±2` image / `±1` video prefetch, and offline guards for delete/share/OCR.

### Task 10: Settings UI (`ScanRootsSection.kt`) & Full Verification

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/vm/SettingsViewModel.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/settings/ScanRootsSection.kt`

- [ ] **Step 1–4:** Add stacked 3-way usage bar, user-entered Total Cap (GB, min `1`) & Thumb Cap (GB, min `0.25`) numeric inputs, linked 3-way percentage sliders (`5–50` / `10–80` / `10–80`, sum `100%`) with dynamic overflow redistribution hint and `"恢复默认比例 (15% / 40% / 45%)"` button, `allowOfflineCachedBrowse` switch, per-way/full clear confirmation dialogs, and clarified per-volume toggle copy.
- [ ] **Step 5: Run full verification**: `./gradlew testFullDebugUnitTest testLiteDebugUnitTest assembleFullDebug assembleLiteDebug`.
