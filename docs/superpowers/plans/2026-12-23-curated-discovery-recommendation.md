# Curated Discovery & Multi-Signal Semantic Recommendation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Rebuild 「精选推荐」 into a local, massive-library content discovery engine with a 4-stage multi-interest semantic funnel, single-pass SQ8 multi-query vector scoring, pHash burst collapse + greedy MMR diversity re-ranking, dual-zone UI (horizontal theme cards + infinite 3-column discovery grid), and a draggable 2D quadrant preference sheet (`贴合品味 ↔ 探索冷门` × `多元混搭 ↔ 风格聚焦`).

**Architecture:** Room v39 adds a device-local `media_engagement_signals` table and 2 composite `qualityScore` indices on `media_items`. `CompactQuantizedVectorIndex` gains a single-pass `searchMultiQuery` scan across cached/streaming SQ8 image and video-segment matrices (strictly per-`spaceId`). `DiscoveryRecommendationCoordinator` orchestrates 5 bounded retrieval channels, hygiene filtering, multi-signal scoring (single-space calibrated cosine or multi-space normalized RRF), pHash burst collapse, and sliding-window MMR, feeding a single `LazyVerticalGrid` in `RecommendationsSection` plus a draggable `RecommendationQuadrantSheet`.

**Tech Stack:** Kotlin, Jetpack Compose Material 3, Room (v38 → v39, KSP schema export), Preferences DataStore, Coroutines/StateFlow, JUnit4, Robolectric (SDK 35, `Application::class`), Compose UI Test.

**Spec:** [2026-12-23-curated-discovery-recommendation-design.md](file:///mnt/data/Code/LocalAlbum-clean/docs/superpowers/specs/2026-12-23-curated-discovery-recommendation-design.md)

## Global Constraints

- 100% local/LAN: zero cloud requests, zero telemetry; `media_engagement_signals` is strictly device-local (excluded from `PortableArchiveExporter` / `DatabaseExporter`).
- Dual-flavor isolation: `app/src/main` carries zero AI runtime dependencies; `full` vs `lite` behavior is gated via `EditionConfiguration.features` (`enableSemanticSearch`, `showPeopleAlbums`).
- Room v38 → v39 (`MIGRATION_38_39`, export `app/schemas/com.renyxin.localalbum.data.db.AppDatabase/39.json`): **run `testFullDebugUnitTest` and `testLiteDebugUnitTest` sequentially, never in a single `./gradlew` invocation**, to avoid KSP schema export races.
- Zero full-table `media_items` heap loads on the primary discovery path (retire `rebuildRecommendationPool` from main discovery flow).
- Strict per-`spaceId` vector isolation: never compare raw cosine scores across different vector spaces; single active space uses `calSim = ((sim - 0.15f) / 0.70f).coerceIn(0f, 1f)`, 2+ active spaces fuse via RRF `1.0 / (60.0 + rank)` normalized by `maxObservedRrf`.
- Offline remote media (`isOnline = 0`) is eligible ONLY when `ExternalVolumePreferencesStore.allowOfflineCachedBrowse == true`, `library_volumes.clearThumbsOnDisconnect = 0`, AND `remote_cache_entries` has `way = 'THUMBS' AND state = 'READY'`; shared `EmbeddingDao`, `VideoSegmentEmbeddingDao`, and `CompactQuantizedVectorIndex` matrix caches remain strictly `isOnline = 1`.
- Keep legacy `RecommendationEngine.generate()` / `generateAll()` backward-compatible for existing tests; preserve earlier uncommitted Hugging Face model-hub changes in the git worktree untouched.
- Default `hideUtilityMedia = true` (filters `screenshot`/`document`/`whiteboard`, keeping explicitly favorited / custom-album / user-tagged items); unanalyzed `qualityScore <= 0f` is scored neutrally as `0.5f`.

## Review Focus

1. **Corrupt / zero / NaN / mismatched-dimension vectors or null `embeddingBlob` during `searchMultiQuery`**: must be isolated per row without crashing or poisoning heaps or negative scores — pinned in `Task 3` (`searchMultiQuery_isolatesZeroNanNullAndMismatchedVectors`).
2. **Tiny library or all-exposed cooldown exhaustion (`< 18` eligible items)**: must relax exposure/open cooldowns so the feed never renders blank, while **never** re-admitting `dislikedAtMs > 0` (180d), `isTrashed = 1`, or `isCorrupted = 1` items — pinned in `Task 6` (`tinyAllExposedLibrary_relaxesCooldownWithoutResurrectingDisliked`).
3. **Stale/non-thumbnail offline cache rows (`state != 'READY'`, `way = 'ORIGINALS'`, or `clearThumbsOnDisconnect = 1`)**: must never leak into offline discovery — pinned in `Task 6` (`offlineDiscovery_onlyIncludesReadyThumbsOnRetainedVolumes`).
4. **Concurrent quadrant drag + `loadMoreDiscovery()` race**: a slower request from an older preference generation must be dropped and never overwrite or append onto a newer generation's grid — pinned in `Task 6` (`staleGenerationLoad_isDroppedOnPreferenceChange`).
5. **Viewer dwell boundaries & unanalyzed quality neutrality**: visits `< 800ms` must not increment `totalDwellMs`, long visits must clamp at `60_000ms`, and `qualityScore == 0f` must score identically to `0.5f` (never penalized as worst quality) — pinned in `Task 2` (`recordViewerVisit_ignoresSubThresholdDwell_andClampsAt60s`) and `Task 6` (`unanalyzedZeroQuality_scoresAsNeutralHalf`).

---

### Task 1: Quadrant Preference Policy & DataStore Settings

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/recommendation/RecommendationQuadrantPolicy.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/prefs/SettingsStore.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/SettingsRepository.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/recommendation/RecommendationQuadrantPolicyTest.kt`

**Interfaces:**
- Consumes: `RecommendationPreference` (`core/analysis/AiAnalysisPreferences.kt`)
- Produces:
  - `enum class DiscoveryMediaFilter(val persistedValue: Int) { ALL(0), PHOTO(1), VIDEO(2); companion object { fun fromPersistedValue(value: Int): DiscoveryMediaFilter } }`
  - `enum class QuadrantMood(val labelZh: String, val descriptionZh: String) { BALANCED, DEEP_IMMERSION, TASTE_MIX, THEME_BLINDBOX, LIBRARY_ROAM }`
  - `data class QuadrantParams(val x: Float, val y: Float, val exploreRatio: Float, val wTaste: Float, val wExplore: Float, val wQuality: Float, val mmrLambda: Float, val maxFocusClusters: Int, val maxConsecutiveDir: Int, val ucbExplorationC: Float, val mood: QuadrantMood)`
  - `object RecommendationQuadrantPolicy { fun resolve(x: Float, y: Float): QuadrantParams; fun fromLegacyPreference(pref: RecommendationPreference): Pair<Float, Float>; fun moodSummary(params: QuadrantParams): String }`
  - `SettingsStore` keys & Flows: `recommendationTasteExploreX: Flow<Float?>`, `recommendationVarietyFocusY: Flow<Float?>`, `recommendationHideUtilityMedia: Flow<Boolean>`, `recommendationMediaFilter: Flow<Int>`, plus `setRecommendationQuadrant(x: Float, y: Float)`, `setRecommendationHideUtilityMedia(hide: Boolean)`, `setRecommendationMediaFilter(filter: Int)`.
  - `SettingsState` fields: `recommendationTasteExploreX: Float = 0f`, `recommendationVarietyFocusY: Float = 0f`, `recommendationHideUtilityMedia: Boolean = true`, `recommendationMediaFilter: DiscoveryMediaFilter = DiscoveryMediaFilter.ALL` (with one-time fallback via `fromLegacyPreference` when X/Y are both `null` and legacy `recommendationPreference != BALANCED`).

- [ ] **Step 1: Write failing unit tests in `RecommendationQuadrantPolicyTest.kt`**
  - Verify `resolve(0f, 0f)`: `exploreRatio == 0.375f`, `wTaste == 0.405f`, `wExplore == 0.335f`, `wQuality == 0.20f`, `mmrLambda == 0.70f`, `maxFocusClusters == 6`, `maxConsecutiveDir == 2`, `mood == QuadrantMood.BALANCED`.
  - Verify corners & clamping: `(-2f, 2f)` clamps to `(-1f, 1f)` (`exploreRatio == 0.10f`, `wTaste == 0.60f`, `wExplore == 0.12f`, `mmrLambda == 0.88f`, `maxFocusClusters == 1`, `maxConsecutiveDir == 4`, `mood == DEEP_IMMERSION`); `(1f, 1f)` (`exploreRatio == 0.65f`, `mood == THEME_BLINDBOX`); `(-1f, -1f)` (`mmrLambda == 0.52f`, `maxConsecutiveDir == 1`, `mood == TASTE_MIX`); `(1f, -1f)` (`mood == LIBRARY_ROAM`).
  - Verify monotonicity of `exploreRatio`, `wTaste`, `wExplore`, `mmrLambda`, and `ucbExplorationC = 0.6f + 1.8f * e` across grid steps.
  - Verify `fromLegacyPreference` matches spec values (`QUALITY -> -0.3f to 0.2f`, `FAVORITES -> -0.8f to -0.2f`, `MEMORIES -> 0.4f to -0.3f`, `RECENT -> -0.2f to 0.4f`, `BALANCED -> 0f to 0f`).
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicyTest"`
  - Expected: FAIL (`Unresolved reference: RecommendationQuadrantPolicy`).
- [ ] **Step 3: Implement `RecommendationQuadrantPolicy.kt` and update `SettingsStore.kt` & `SettingsRepository.kt`**
  - Implement exact formulas from Spec §4.1: `e = (cx + 1f) / 2f`, `f = (cy + 1f) / 2f`, `hypot(cx, cy) < 0.22f -> BALANCED`.
  - Add `floatPreferencesKey("recommendation_taste_explore_x")`, `floatPreferencesKey("recommendation_variety_focus_y")`, `booleanPreferencesKey("recommendation_hide_utility_media")`, `intPreferencesKey("recommendation_media_filter")` to `SettingsStore.kt` (keep existing `KEY_RECOMMENDATION_PREFERENCE` intact).
  - Combine into `SettingsRepository.state` and expose setter delegates (`setRecommendationQuadrant`, `setRecommendationHideUtilityMedia`, `setRecommendationMediaFilter`).
- [ ] **Step 4: Run tests to verify pass**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicyTest"`
  - Expected: PASS (`BUILD SUCCESSFUL`).

---

### Task 2: Room v39 Engagement Table, `media_items` Quality Indices & `EngagementSignalRecorder`

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEngagementSignalEntity.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/data/db/dao/MediaEngagementDao.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/recommendation/EngagementSignalRecorder.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEntity.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/AppDatabase.kt`
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/requirements/Tier1DatabaseAndStorageRequirementsTest.kt` (version `38` → `39`)
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/requirements/Tier3SharedPairwiseRequirementsTest.kt` (version `38` → `39`)
- Test: `app/src/test/java/com/renyxin/localalbum/data/db/MediaEngagementDaoTest.kt`

**Interfaces:**
- Consumes: `AppDatabase` v38 (`MIGRATION_37_38`).
- Produces:
  - `MediaEngagementSignalEntity(filePath: String, parentPath: String, openCount: Int = 0, totalDwellMs: Long = 0L, maxVideoWatchRatio: Float = 0f, zoomCount: Int = 0, findSimilarCount: Int = 0, lastOpenedAtMs: Long = 0L, exposureCount: Int = 0, lastExposedAtMs: Long = 0L, dislikedAtMs: Long = 0L)` with table `media_engagement_signals` and 4 indices (`lastOpenedAtMs`, `lastExposedAtMs`, `dislikedAtMs`, `parentPath`).
  - `data class DirectoryEngagementSummary(val directoryPath: String, val mediaCount: Int, val latestCapturedAtMs: Long, val totalExposures: Long, val totalOpens: Long, val lastExposedAtMs: Long)`
  - `MediaEngagementDao`:
    - `recordOpenVisit(filePath: String, parentPath: String, dwellDeltaMs: Long, videoWatchRatio: Float, zoomed: Boolean, nowMs: Long)` (atomic `INSERT ... ON CONFLICT(filePath) DO UPDATE` inside `@Transaction` or single SQL statement)
    - `recordFindSimilar(filePath: String, parentPath: String, nowMs: Long)`
    - `recordExposureBatch(items: List<Pair<String, String>>, nowMs: Long)` (atomic batch upsert inside `@Transaction`)
    - `setDisliked(filePath: String, parentPath: String, dislikedAtMs: Long)`
    - `clearDisliked(filePath: String)`
    - `getRecentOpened(limit: Int): List<MediaEngagementSignalEntity>`
    - `getStrongPositive(limit: Int): List<MediaEngagementSignalEntity>`
    - `getDislikedSince(sinceMs: Long, limit: Int): List<MediaEngagementSignalEntity>`
    - `getByFilePaths(paths: List<String>): List<MediaEngagementSignalEntity>`
    - `getDirectoryEngagementSummaries(): List<DirectoryEngagementSummary>` (`album_snapshot_directories LEFT JOIN` grouped `media_engagement_signals` by `parentPath`)
    - `countAll(): Int`
    - `pruneOldestExposureOnly(targetMaxRows: Int): Int` (deletes earliest `lastExposedAtMs` rows where `openCount = 0 AND dislikedAtMs = 0`)
    - `deleteByFilePaths(paths: List<String>)`, `deleteByParentPathPrefix(prefix: String)`, `clearAll()`
  - `EngagementSignalRecorder(dao: MediaEngagementDao, scope: CoroutineScope, onStrongSignalMutated: () -> Unit = {}, flushDelayMs: Long = 1_500L, maxRows: Int = 50_000, pruneTargetRows: Int = 40_000, clock: () -> Long = System::currentTimeMillis)`:
    - `suspend fun recordViewerVisit(filePath: String, parentPath: String, rawDwellMs: Long, videoWatchRatio: Float = 0f, zoomed: Boolean = false)` (ignores `dwellMs < 800L`, clamps `dwellMs <= 60_000L`)
    - `suspend fun recordFindSimilar(filePath: String, parentPath: String)`
    - `fun recordExposure(filePath: String, parentPath: String)` (deduped in-memory buffer flushed after `flushDelayMs` or `flushNow()`)
    - `suspend fun flushNow()`
    - `suspend fun markDisliked(filePath: String, parentPath: String): Long`
    - `suspend fun undoDislike(filePath: String)`
    - `suspend fun clearAll()`
  - `AppDatabase.MIGRATION_38_39` creating `media_engagement_signals`, its 4 indices, and the 2 `media_items` composite indices (`(mediaType, isOnline, isTrashed, qualityScore)` and `(isOnline, isTrashed, qualityScore)`).

- [ ] **Step 1: Write failing tests in `MediaEngagementDaoTest.kt`** (`@Config(application = android.app.Application::class)`)
  - `atomicUpsert_accumulatesOpenDwellZoomAndMaxVideoRatio`
  - `recordViewerVisit_ignoresSubThresholdDwell_andClampsAt60s` (Review Focus #5: `rawDwellMs = 400L` stores `totalDwellMs = 0L`, `openCount = 1`; `rawDwellMs = 180_000L` stores `totalDwellMs = 60_000L`)
  - `getDirectoryEngagementSummaries_joinsAlbumSnapshotDirectories`
  - `pruneOldestExposureOnly_neverDeletesOpenedOrDislikedRows`
  - `clearAll_and_deleteByFilePaths_cleanState`
  - `migration38To39_createsTableAndQualityIndices`
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.data.db.MediaEngagementDaoTest"`
  - Expected: FAIL (`Unresolved reference: MediaEngagementSignalEntity`).
- [ ] **Step 3: Implement entity, DAO, recorder, `MediaEntity` indices, and `AppDatabase` v39 + `MIGRATION_38_39`**
  - Update `Tier1DatabaseAndStorageRequirementsTest.kt` and `Tier3SharedPairwiseRequirementsTest.kt` expected schema version from `38` to `39`.
  - Confirm `PortableArchiveExporter` / `DatabaseExporter` do NOT reference `media_engagement_signals`.
- [ ] **Step 4: Run tests and validate exported `39.json` sequentially**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.data.db.MediaEngagementDaoTest" --tests "com.renyxin.localalbum.e2e.requirements.Tier1DatabaseAndStorageRequirementsTest" --tests "com.renyxin.localalbum.e2e.requirements.Tier3SharedPairwiseRequirementsTest" && python3 -m json.tool app/schemas/com.renyxin.localalbum.data.db.AppDatabase/39.json > /dev/null && echo "SCHEMA_39_OK"`
  - Expected: PASS + `SCHEMA_39_OK`.

---

### Task 3: Single-Pass Multi-Query SQ8 Vector Scoring & Provider-Free Video `findSimilar`

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/core/search/VectorIndex.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/search/SemanticSearcher.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/search/CompactQuantizedVectorIndexMultiQueryTest.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/search/SemanticSearcherVideoSimilarTest.kt`

**Interfaces:**
- Consumes: `EmbeddingDao`, `VideoSegmentEmbeddingDao`, `EmbeddingCodec`.
- Produces:
  - In `core/search/VectorIndex.kt`:
    - `data class MultiQueryGroup(val groupId: String, val queries: List<FloatArray>, val topK: Int, val minSimilarity: Float = 0.20f, val maxSimilarity: Float = 1.0f)`
    - `data class MultiQueryHit(val filePath: String, val maxSimilarity: Float, val bestQueryIndex: Int, val bestSegmentStartMs: Long? = null)`
    - `data class MultiQueryResult(val hitsByGroup: Map<String, List<MultiQueryHit>>, val negativeMaxSimByPath: Map<String, Float>, val scannedCount: Int, val spaceId: String)`
    - `CompactQuantizedVectorIndex.searchMultiQuery(spaceId: String, groups: List<MultiQueryGroup>, negativeQueries: List<FloatArray> = emptyList(), negativeThreshold: Float = 0.65f, excludedPaths: Set<String> = emptySet()): MultiQueryResult`
    - `CompactQuantizedVectorIndex.getCandidateVectors(spaceId: String, paths: Collection<String>): Map<String, FloatArray>` (reads persisted SQ8/FP32 vectors for MMR; bounded to candidate set)
  - In `core/search/SemanticSearcher.kt` (companion object, provider-free!):
    - `suspend fun extractRepresentativeVideoVectors(videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao, filePath: String, spaceId: String, maxRepresentatives: Int = 3): List<FloatArray>` (normalized mean if `<= 3` segments, else up to 3 representative first/middle/last segments)
    - `suspend fun findSimilarFromPersistedVectors(embeddingDao: EmbeddingDao, videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao?, filePath: String, topK: Int = DEFAULT_TOP_K, excludeSelf: Boolean = true, requestedSpaceId: String? = null): List<SearchResult>`
    - Existing `SemanticSearcher.findSimilar(...)` delegates to `findSimilarFromPersistedVectors(...)`.

- [ ] **Step 1: Write failing tests**
  - `CompactQuantizedVectorIndexMultiQueryTest.kt`:
    - `searchMultiQuery_matchesMultipleSingleQueries_inOnePass` (image + video segment max-pooling)
    - `searchMultiQuery_respectsMaxSimilarityCeiling_forNearDuplicateSuppression` (`0.96f` excludes identical/near-identical vectors)
    - `searchMultiQuery_computesNegativeMaxSimAboveThreshold`
    - `searchMultiQuery_streamingFallback_matchesCachedMatrix` (`maxCachedVectors = 0` / `maxImageMatrixBytes = 0L`)
    - `searchMultiQuery_isolatesZeroNanNullAndMismatchedVectors` (Review Focus #1: zero vector, `Float.NaN` query, null `embeddingBlob`, wrong dim row skipped cleanly without crashing or corrupting heaps)
  - `SemanticSearcherVideoSimilarTest.kt`:
    - `findSimilarFromPersistedVectors_worksWithoutProvider_forImageAndVideoSeeds`
    - `extractRepresentativeVideoVectors_returnsMeanForShort_andThreeRepsForLongVideo`
- [ ] **Step 2: Run tests to verify they fail**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.search.CompactQuantizedVectorIndexMultiQueryTest" --tests "com.renyxin.localalbum.core.search.SemanticSearcherVideoSimilarTest"`
  - Expected: FAIL (`Unresolved reference: searchMultiQuery` / `findSimilarFromPersistedVectors`).
- [ ] **Step 3: Implement `searchMultiQuery` (cached + streaming fallback + video segment max-pooling) and `getCandidateVectors` in `VectorIndex.kt`; implement provider-free helpers in `SemanticSearcher.kt`**
  - Normalize all incoming query vectors; discard any non-finite or zero-norm vectors upfront.
  - Keep `CompactQuantizedVectorIndex` strictly `isOnline = 1` (using existing `EmbeddingDao` / `VideoSegmentEmbeddingDao` queries untouched).
  - For video segment `searchMultiQuery`, accumulate max similarity per `(groupId, queryIdx)` and `negativeMaxSim` across all segments of the same `filePath` before updating heaps (since rows are ordered by `filePath ASC, segmentIndex ASC`).
- [ ] **Step 4: Run tests to verify they pass**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.search.CompactQuantizedVectorIndexMultiQueryTest" --tests "com.renyxin.localalbum.core.search.SemanticSearcherVideoSimilarTest" --tests "com.renyxin.localalbum.core.search.SemanticSearcherTest"`
  - Expected: PASS.

---

### Task 4: Multi-Interest Vector Taste Retriever & `SemanticClusterMaintenanceWorker` Upgrade

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/recommendation/VectorTasteRetriever.kt`
- Modify: `app/src/full/java/com/renyxin/localalbum/data/worker/SemanticClusterMaintenanceWorker.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/recommendation/DefaultVectorTasteRetrieverTest.kt`

**Interfaces:**
- Consumes: `EmbeddingDao`, `VideoSegmentEmbeddingDao`, `CompactQuantizedVectorIndex`, `SemanticSearcher.extractRepresentativeVideoVectors`, `SphericalKMeans`.
- Produces:
  - `data class WeightedSeed(val filePath: String, val weight: Double)`
  - `data class VectorTasteRequest(val sessionSeeds: List<WeightedSeed>, val longTermSeeds: List<WeightedSeed>, val dislikedPaths: List<String>, val maxFocusClusters: Int, val sessionTopK: Int = 80, val interestTopK: Int = 120, val excludedPaths: Set<String> = emptySet())`
  - `data class VectorTasteResponse(val sessionSimByPath: Map<String, Float>, val sessionSeedDirByPath: Map<String, String>, val interestSimByPath: Map<String, Float>, val negativePenaltyByPath: Map<String, Float>, val activeSpaceIds: List<String>, val usedMultiSpaceRrf: Boolean, val candidateVectorsBySpace: Map<String, Map<String, FloatArray>>)`
  - `interface VectorTasteRetriever { suspend fun retrieve(request: VectorTasteRequest): VectorTasteResponse; fun invalidate() }`
  - `object NoOpVectorTasteRetriever : VectorTasteRetriever` (used in `lite` or when `enableSemanticSearch == false`)
  - `class DefaultVectorTasteRetriever(private val embeddingDao: EmbeddingDao, private val videoSegmentEmbeddingDao: VideoSegmentEmbeddingDao?, private val vectorIndex: CompactQuantizedVectorIndex)`
  - `SemanticClusterMaintenanceWorker`: `SAMPLE_LIMIT = 4_096`, `MAX_CLUSTERS = 16`, skips `screenshot`/`document`/`whiteboard` before clustering, enriches fallback titles using dominant `sceneType` / `aiLabels` / denoised directory name.

- [ ] **Step 1: Write failing tests in `DefaultVectorTasteRetrieverTest.kt`**
  - `singleSpace_returnsCalibratedCosine_andMultiInterestClustersPreventAveragingOut` (two orthogonal clusters of favorites recall both clusters rather than midpoint)
  - `multiSpace_usesNormalizedRrf_withoutRawCosineMixing` (verifies `usedMultiSpaceRrf == true` and scores in `[0f, 1f]` derived from `rrf / maxObservedRrf`)
  - `focusMode_capsActiveInterestClusters` (`maxFocusClusters = 1` recalls only highest-weight interest cluster)
  - `dislikedSeeds_applySoftNegativePenaltyAbove065` (`((maxNeg - 0.65f) / 0.35f).coerceIn(0f, 1f) * 0.45f`)
  - `invalidate_recomputesCachedInterestPrototypes`
  - `noOpRetriever_returnsEmptyResponse`
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.DefaultVectorTasteRetrieverTest"`
  - Expected: FAIL (`Unresolved reference: VectorTasteRetriever`).
- [ ] **Step 3: Implement `VectorTasteRetriever.kt` and update `SemanticClusterMaintenanceWorker.kt`**
  - Per-`spaceId` clustering: take top 128 `longTermSeeds` with persisted image or video representative vectors, run `SphericalKMeans.cluster` with `K = sqrt(n / 4.0).toInt().coerceIn(2, 6)` (if `n < 4`, use raw vectors directly as prototypes), cache prototypes in-memory keyed by `(spaceId, signatureHash)`.
  - Single-space calibration: `((sim - 0.15f) / 0.70f).coerceIn(0f, 1f)`; multi-space RRF: `1.0 / (60.0 + rank)` summed across spaces then divided by `maxObservedRrf`.
  - Session query ceiling: `maxSimilarity = 0.96f`, `minSimilarity = 0.22f`.
  - Keep `DefaultVectorTasteRetriever` in `app/src/main` (uses zero AI runtime deps, only Room DAOs + `VectorIndex` + `SphericalKMeans`).
  - Update `SemanticClusterMaintenanceWorker.kt` constants (`SAMPLE_LIMIT = 4_096`, `MAX_CLUSTERS = 16`), filter out utility scenes/domains before `SphericalKMeans`, and enrich `resolveClusterTitle` with dominant `aiLabels` and denoised parent directory name when zero-shot anchors don't match.
- [ ] **Step 4: Run tests to verify pass**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.DefaultVectorTasteRetrieverTest"`
  - Expected: PASS.

---

### Task 5: pHash Burst Collapse & Greedy MMR Diversity Ranker

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/recommendation/MmrDiversityRanker.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/recommendation/MmrDiversityRankerTest.kt`

**Interfaces:**
- Consumes: `QuadrantParams` (`RecommendationQuadrantPolicy.kt`), `MediaType`.
- Produces:
  - `data class ScoredCandidate(val filePath: String, val parentPath: String, val mediaType: MediaType, val perceptualHash: Long, val sceneType: String?, val userTagIds: Set<Long>, val score: Double, val isExploration: Boolean, val sourceChannel: String)`
  - `class MmrDiversityRanker { fun collapseBursts(candidates: List<ScoredCandidate>, maxHamming: Int = 6): List<ScoredCandidate>; fun rank(candidates: List<ScoredCandidate>, params: QuadrantParams, pageSize: Int = 36, videoInterleaveRatio: Float = 0.18f, mediaFilter: DiscoveryMediaFilter = DiscoveryMediaFilter.ALL, similarityFn: (ScoredCandidate, ScoredCandidate) -> Float): List<ScoredCandidate> }`
  - `fun structuralSimilarity(a: ScoredCandidate, b: ScoredCandidate, hasSemanticVectors: Boolean): Float` (Full fallback: dir `0.60` + scene `0.25` + shared tags `0.15`; Lite: dir `0.65` + shared tags `0.25` + same mediaType `0.10`).

- [ ] **Step 1: Write failing tests in `MmrDiversityRankerTest.kt`**
  - `collapseBursts_keepsHighestScoreWithinHamming6_inSameDirectoryOnly`
  - `mmr_lowLambdaScattersSimilarItems_highLambdaClustersThem`
  - `mmr_enforcesMaxConsecutiveDirectoryCap_withRelaxationFallback`
  - `mmr_interleavesVideosEvenly_whenFilterIsAll` (assert 15–20% share spread across page, not bunched at index 0..5)
  - `mmr_respectsExploreRatio_andFallsBackWhenOnePoolExhausts`
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.MmrDiversityRankerTest"`
  - Expected: FAIL (`Unresolved reference: MmrDiversityRanker`).
- [ ] **Step 3: Implement `MmrDiversityRanker.kt`**
  - Use sliding window of last 12 selected items for MMR penalty (`O(N * 12)`).
  - Use `java.lang.Long.bitCount(a xor b)` for pHash Hamming distance (skip when either hash is `0L`).
- [ ] **Step 4: Run test to verify it passes**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.MmrDiversityRankerTest"`
  - Expected: PASS.

---

### Task 6: Four-Stage Discovery Coordinator, Bounded DAOs & Snapshot v2

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/recommendation/DiscoveryModels.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/recommendation/DiscoveryRecommendationCoordinator.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/recommendation/RecommendationCategory.kt` (add `TASTE_DISCOVERY`, `SESSION_SIMILAR`, `VIDEO_DISCOVERY`, `PEOPLE_SPOTLIGHT`, `COLD_EXPLORE`, `MEMORIES_SLICE`)
- Modify: `app/src/main/java/com/renyxin/localalbum/core/recommendation/RecommendationSnapshotStore.kt` (v2 snapshot with backward-safe drop of v1)
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/MediaDao.kt` (bounded queries — NO full-table load!)
- Test: `app/src/test/java/com/renyxin/localalbum/core/recommendation/DiscoveryRecommendationCoordinatorTest.kt`
- Modify: `app/src/test/java/com/renyxin/localalbum/core/recommendation/RecommendationSnapshotStoreTest.kt`

**Interfaces:**
- Consumes: `MediaDao`, `MediaEngagementDao`, `SemanticDao`, `UserTagDao`, `CustomAlbumDao`, `FaceClusterDao`, `EmbeddingDao`, `VectorTasteRetriever`, `MmrDiversityRanker`, `RecommendationQuadrantPolicy`, `RecommendationSnapshotStore`.
- Produces:
  - `DiscoveryModels.kt`:
    - `data class CuratedThemeCard(val id: String, val title: String, val subtitle: String, val category: RecommendationCategory, val items: List<MediaItem>, val badgeLabel: String? = null)` (converts to `Recommendation` for `RecommendationDetailScreen` reuse)
    - `data class DiscoveryFeedItem(val item: MediaItem, val score: Double, val sourceChannel: String, val isOfflineCached: Boolean = false)`
    - `data class DiscoveryState(val themes: List<CuratedThemeCard> = emptyList(), val feed: List<DiscoveryFeedItem> = emptyList(), val isLoading: Boolean = false, val isLoadingMore: Boolean = false, val hasMore: Boolean = true, val generation: Long = 0L, val moodParams: QuadrantParams = RecommendationQuadrantPolicy.resolve(0f, 0f))`
    - `data class DiscoveryConfig(val x: Float, val y: Float, val hideUtilityMedia: Boolean, val mediaFilter: DiscoveryMediaFilter, val allowOfflineCachedBrowse: Boolean, val hasOfflineExternalVolumes: Boolean, val enableSemanticSearch: Boolean, val showPeopleAlbums: Boolean)`
  - `MediaDao` bounded queries (all `LIMIT`-capped, honoring `isTrashed = 0 AND isCorrupted = 0`):
    - `getTopQualityOnlineCandidates(mediaType: MediaType?, limit: Int): List<MediaEntity>` (uses new v39 index!)
    - `getOnlineCandidatesForDirectories(parentPaths: List<String>, mediaType: MediaType?, offset: Int, limit: Int): List<MediaEntity>`
    - `getOnlineCandidatesByFaceClusters(clusterIds: List<String>, mediaType: MediaType?, limit: Int): List<MediaEntity>`
    - `getOfflineCachedThumbCandidates(mediaType: MediaType?, limit: Int): List<MediaEntity>` (`INNER JOIN remote_cache_entries rc ON rc.extPath = m.filePath AND rc.way = 'THUMBS' AND rc.state = 'READY' LEFT JOIN library_volumes lv ON lv.libraryId = m.libraryId WHERE m.isOnline = 0 AND m.isTrashed = 0 AND m.isCorrupted = 0 AND (m.libraryId IS NULL OR lv.clearThumbsOnDisconnect = 0)`)
    - `getOnlineFavoritesForDiscovery(limit: Int): List<MediaEntity>`
    - `getOnlineCandidatesMissingEmbeddings(spaceId: String, mediaType: MediaType?, limit: Int): List<MediaEntity>`
    - `getOnlineSameMonthHistoryCandidates(monthPattern: String, currentYearPrefix: String, limit: Int)` or epoch-range query for `MEMORIES_SLICE`
  - `RecommendationSnapshotStore` v2: `saveDiscovery(snapshot: DiscoverySnapshotV2)` / `loadDiscovery(): DiscoverySnapshotV2?` (drops v1 cleanly).
  - `DiscoveryRecommendationCoordinator`:
    - `suspend fun refresh(config: DiscoveryConfig, incrementEpoch: Boolean = false): DiscoveryState`
    - `suspend fun loadMore(config: DiscoveryConfig): DiscoveryState`
    - `suspend fun restoreSnapshot(config: DiscoveryConfig): DiscoveryState?`
    - `fun removeDislikedFromCurrentState(filePath: String)` / `fun restoreUnDislikedState()` / `fun invalidateAll()`
    - Tracks `AtomicLong` generation so stale concurrent calls never overwrite a newer preference generation!

- [ ] **Step 1: Write failing tests**
  - `DiscoveryRecommendationCoordinatorTest.kt` (`@Config(application = android.app.Application::class)`):
    - `coldStart_zeroEngagementZeroFavorites_returnsQualityAndExplorationAndVideos`
    - `tinyAllExposedLibrary_relaxesCooldownWithoutResurrectingDisliked` (Review Focus #2)
    - `offlineDiscovery_onlyIncludesReadyThumbsOnRetainedVolumes` (Review Focus #3: seeds `STATE_READY + WAY_THUMBS + clearThumbsOnDisconnect=0` [INCLUDED], `STATE_EVICTING` [EXCLUDED], `WAY_ORIGINALS` [EXCLUDED], `clearThumbsOnDisconnect=1` [EXCLUDED])
    - `staleGenerationLoad_isDroppedOnPreferenceChange` (Review Focus #4)
    - `unanalyzedZeroQuality_scoresAsNeutralHalf` (Review Focus #5)
    - `utilityFilter_hidesScreenshotsByDefault_butKeepsFavoritedAndTagged`
    - `liteMode_skipsPeopleAndVectorChannels_andStillPopulatesThemesAndFeed`
    - `themes_neverEmitWholeAlbumOrLibraryRotation`
  - Update `RecommendationSnapshotStoreTest.kt`: verify v2 round-trip and clean drop of legacy v1 JSON.
- [ ] **Step 2: Run tests to verify they fail**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.DiscoveryRecommendationCoordinatorTest" --tests "com.renyxin.localalbum.core.recommendation.RecommendationSnapshotStoreTest"`
  - Expected: FAIL.
- [ ] **Step 3: Implement `DiscoveryModels.kt`, `RecommendationCategory` additions, `RecommendationSnapshotStore` v2, `MediaDao` bounded queries, and `DiscoveryRecommendationCoordinator.kt`**
  - Verify `getOfflineCachedThumbCandidates` joins `remote_cache_entries` with `rc.way = 'THUMBS' AND rc.state = 'READY'` and checks `lv.clearThumbsOnDisconnect = 0`.
  - Use UCB1 directory scoring (`(clicks + 0.5) / (exposures + 2.0) + c * sqrt(ln(totalExposures + 2.0) / (exposures + 1.0))`); when `x >= 0 && y >= 0` (`THEME_BLINDBOX`), focus on top 1–2 cold directories or lowest-exposure semantic clusters.
  - Ensure `qualityScore <= 0f` maps to `0.5` everywhere inside scoring.
  - Keep `RecommendationEngine.kt` intact so all existing `RecommendationEngineTest` cases continue passing.
- [ ] **Step 4: Run tests to verify pass**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.core.recommendation.DiscoveryRecommendationCoordinatorTest" --tests "com.renyxin.localalbum.core.recommendation.RecommendationSnapshotStoreTest" --tests "com.renyxin.localalbum.core.recommendation.RecommendationEngineTest"`
  - Expected: PASS.

---

### Task 7: Repository, Background Worker & DI Wiring

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/worker/RecommendationRefreshWorker.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/AppContainer.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt`
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/harness/SimulatedUserAppHarness.kt` (only if constructor defaults changed)
- Test: `app/src/test/java/com/renyxin/localalbum/data/repo/AlbumRepositoryDiscoveryWiringTest.kt`

**Interfaces:**
- Consumes: `DiscoveryRecommendationCoordinator`, `EngagementSignalRecorder`, `DefaultVectorTasteRetriever` / `NoOpVectorTasteRetriever`, `SemanticSearcher.findSimilarFromPersistedVectors`.
- Produces:
  - `AlbumRepository`:
    - `val discoveryState: StateFlow<DiscoveryState>`
    - `suspend fun refreshDiscovery(incrementEpoch: Boolean = true)`
    - `suspend fun loadMoreDiscovery()`
    - `suspend fun setRecommendationQuadrant(x: Float, y: Float)` / `setRecommendationHideUtilityMedia(hide: Boolean)` / `setRecommendationMediaFilter(filter: DiscoveryMediaFilter)`
    - `suspend fun recordViewerVisit(filePath: String, rawDwellMs: Long, videoWatchRatio: Float = 0f, zoomed: Boolean = false)`
    - `fun recordDiscoveryExposure(filePath: String)` / `suspend fun flushDiscoveryExposures()`
    - `suspend fun dislikeMedia(filePath: String): Long` / `suspend fun undoDislikeMedia(filePath: String)`
    - `suspend fun clearRecommendationHistory()`
    - `findSimilarMedia(filePath: String, topK: Int = 30)` upgraded to use `SemanticSearcher.findSimilarFromPersistedVectors` (works without active `SemanticEmbedProvider` and supports video seeds) + records `findSimilarCount`.
    - Permanent delete / trash purge / volume removal cleans up `media_engagement_signals`.
    - `invalidateRecommendations()` clears both coordinator caches, vector taste retriever cache, and snapshot v2.
    - `refreshRecommendations()` delegates to `refreshDiscovery(incrementEpoch = true)`.
    - `refreshRecommendationsForDirectories(...)` (called by `RecommendationRefreshWorker`) only invalidates stale caches and runs a bounded refresh ONLY when `discoveryState.value.feed.isEmpty() && discoveryState.value.themes.isEmpty()`.
  - `AlbumViewModel` mirrors the above flows & methods to UI.

- [ ] **Step 1: Write failing tests in `AlbumRepositoryDiscoveryWiringTest.kt`**
  - `findSimilarMedia_worksWithoutSemanticProvider_forImageAndVideo`
  - `refreshRecommendationsForDirectories_doesNotOverwriteNonEmptyDiscoveryFeed`
  - `invalidateRecommendations_clearsDiscoverySnapshotAndTasteCache`
  - `dislikeAndUndo_updatesDiscoveryStateImmediately`
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.data.repo.AlbumRepositoryDiscoveryWiringTest"`
  - Expected: FAIL.
- [ ] **Step 3: Wire `AlbumRepository`, `RecommendationRefreshWorker`, `AppContainer`, and `AlbumViewModel`**
  - Keep all new constructor parameters on `AlbumRepository` defaulted/nullable so existing tests remain source-compatible without needless churn.
  - Ensure `AppContainer` injects `DefaultVectorTasteRetriever` when `editionFeatures.enableSemanticSearch` else `NoOpVectorTasteRetriever`, and builds `EngagementSignalRecorder` + `DiscoveryRecommendationCoordinator`.
  - Observe `allowOfflineCachedBrowse` and online volume changes so disconnecting NAS refreshes/filters offline items cleanly.
- [ ] **Step 4: Run tests to verify pass**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.data.repo.AlbumRepositoryDiscoveryWiringTest"`
  - Expected: PASS.

---

### Task 8: Dual-Zone Discovery UI, Draggable 2D Quadrant Sheet & Settings Sync

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/ui/screens/RecommendationQuadrantSheet.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/RecommendationsSection.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt`
- Modify: `app/src/full/java/com/renyxin/localalbum/ui/screens/AiAnalysisPreferencesScreen.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/ui/screens/RecommendationsDiscoveryUiTest.kt`

**Interfaces:**
- Consumes: `AlbumViewModel.discoveryState`, `DiscoveryModels`, `RecommendationQuadrantPolicy`, `MediaGridCell`, `MediaQueryContext.StablePaths`.
- Produces:
  - `RecommendationQuadrantSheet(x: Float, y: Float, hideUtilityMedia: Boolean, onQuadrantCommit: (Float, Float) -> Unit, onHideUtilityChange: (Boolean) -> Unit, onClearHistoryConfirmed: () -> Unit, onDismiss: () -> Unit)`
    - 240dp×240dp `Canvas` supporting drag, tap-to-jump, double-tap reset `(0f, 0f)`, 4 corner labels (`深度沉浸`, `主题盲盒`, `品味拼盘`, `全库漫游`), 4 axis labels (`贴合品味`, `探索冷门`, `风格聚焦`, `多元混搭`), live mood summary + percentages, `"自动过滤截图与文档"` switch, `"归位中心"` button, `"清空浏览与偏好记录"` button with confirmation dialog, 150ms debounced commit on drag end.
  - `RecommendationTab(...)` rewritten around a single `LazyVerticalGrid(columns = GridCells.Fixed(3))`:
    - Top bar: `"精选推荐"` + mini quadrant indicator preference icon (`contentDescription = "推荐偏好"`) + refresh icon (`contentDescription = "刷新推荐"`).
    - Full-span header: `"精选主题"` + horizontal `LazyRow` of `CuratedThemeCard`s (clicking opens `RecommendationDetailScreen` using `card.toRecommendation()`).
    - Full-span filter bar: `[全部] [图片] [视频]` chips + clickable mood pill (opens `RecommendationQuadrantSheet`).
    - 3-column `MediaGridCell` discovery grid with stable keys, long-press context menu (`找更多相似` [Full only when eligible], `少推此类` with undo Snackbar, `定位到所在目录`), infinite load-more when nearing tail, and batched visibility exposure reporting (`>= 500ms`).
  - `LocalAlbumApp.kt`: when clicking a discovery tile, build `MediaQueryContext.StablePaths.of(...)` with a centered sliding window of up to `500` items if `feed.size > 500`, and wire `onLocateDirectory` + `onFindSimilarFromDiscovery`.
  - `AiAnalysisPreferencesScreen.kt`: update the `"精选推荐"` card copy to point to the 2D quadrant preference sheet on the 精选推荐 screen (removing conflicting 5-choice selector so there is a single source of truth).

- [ ] **Step 1: Write failing Compose UI tests in `RecommendationsDiscoveryUiTest.kt`** (`@Config(application = android.app.Application::class)`)
  - `rendersThemeRow_filterChips_andDiscoveryGrid`
  - `filterChips_switchBetweenAllPhotoVideo`
  - `quadrantSheet_tapAndResetCenter_andToggleUtilitySwitch_andConfirmClearHistory`
  - `longPressDislike_removesItemAndShowsUndoSnackbar`
  - `liteFlavor_hidesFindSimilarMenuOption_andPeopleTheme`
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.RecommendationsDiscoveryUiTest"`
  - Expected: FAIL.
- [ ] **Step 3: Implement `RecommendationQuadrantSheet.kt` and update `RecommendationsSection.kt`, `LocalAlbumApp.kt`, and `AiAnalysisPreferencesScreen.kt`**
  - Keep existing `RecommendationDetailScreen` reusable via `CuratedThemeCard.toRecommendation()`.
  - Add clear Compose `semantics` (`contentDescription` / `stateDescription`) on the quadrant puck and buttons.
  - Ensure `RecommendationsSection` keeps zero AI runtime imports and honors `showFindSimilar = editionFeatures.enableSemanticSearch`.
- [ ] **Step 4: Run test on both flavors sequentially**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.RecommendationsDiscoveryUiTest" && ./gradlew testLiteDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.RecommendationsDiscoveryUiTest"`
  - Expected: PASS on both `full` and `lite`.

---

### Task 9: Viewer Engagement Hooks, Video `"找相似"` & Full Dual-Flavor Sequential Verification

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/MediaViewerScreen.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt` (pass engagement/dislike callbacks into `MediaViewerScreen`)
- Test: `app/src/test/java/com/renyxin/localalbum/ui/screens/MediaViewerEngagementHookTest.kt`

**Interfaces:**
- Consumes: `AlbumViewModel.recordViewerVisit`, `AlbumViewModel.dislikeMedia`, `AlbumViewModel.undoDislikeMedia`, `AlbumViewModel.findSimilarMedia`.
- Produces:
  - Optional defaulted parameters on `MediaViewerScreen`:
    - `onRecordVisit: ((filePath: String, rawDwellMs: Long, videoWatchRatio: Float, zoomed: Boolean) -> Unit)? = null`
    - `onDislikeMedia: ((filePath: String) -> Unit)? = null`
    - `onUndoDislikeMedia: ((filePath: String) -> Unit)? = null`
  - Pure helper `internal fun computeVisitTelemetry(enteredAtMs: Long, exitedAtMs: Long, maxScale: Float, videoPositionMs: Long, videoDurationMs: Long): ViewerVisitTelemetry` for deterministic unit testing.
  - `"找相似"` button enabled for both `MediaType.IMAGE` and `MediaType.VIDEO` whenever `onFindSimilar != null` (shows empty-state message when a video has no segment embeddings yet).
  - Overflow/action menu includes `"少推此类"` when `onDislikeMedia != null`, triggering a Toast/Snackbar with undo option.

- [ ] **Step 1: Write failing tests in `MediaViewerEngagementHookTest.kt`**
  - `computeVisitTelemetry_clampsDwell_detectsZoomOver1_5x_andVideoWatchRatio`
  - `findSimilarButton_isShownForVideo_whenCallbackProvided_andHiddenWhenNull`
- [ ] **Step 2: Run test to verify it fails**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.MediaViewerEngagementHookTest"`
  - Expected: FAIL.
- [ ] **Step 3: Update `MediaViewerScreen.kt` and wire callbacks in `LocalAlbumApp.kt`**
  - Track `enteredAtMs`, `maxZoomSeen`, and latest `videoPositionMs` / `videoDurationMs` per active `currentItem.filePath`; emit via `DisposableEffect(currentItem.filePath)` on item switch or viewer exit.
  - Enable `"找相似"` for `MediaType.VIDEO` when `onFindSimilar != null` (if returned list is empty, show `"暂无相似内容或该视频尚未建立向量"`).
- [ ] **Step 4: Run targeted tests**
  - Run: `./gradlew testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.MediaViewerEngagementHookTest"`
  - Expected: PASS.
- [ ] **Step 5: Run full sequential dual-flavor verification**
  - Run:
    ```bash
    ./gradlew testFullDebugUnitTest && ./gradlew testLiteDebugUnitTest && ./gradlew assembleFullDebug && ./gradlew assembleLiteDebug && python3 -m json.tool app/schemas/com.renyxin.localalbum.data.db.AppDatabase/39.json > /dev/null && echo "PROJECT2_ALL_VERIFIED_OK"
    ```
  - Expected: All 4 Gradle commands `BUILD SUCCESSFUL` with 0 failures/errors/skipped + `PROJECT2_ALL_VERIFIED_OK`.
