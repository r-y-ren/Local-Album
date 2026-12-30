# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.5.1] - 2026-12-30

### Added

- **Settings Subpage Navigation (`SettingsTabScreen`, `SettingsSubpages`, `EditionUiContribution`, `LocalAlbumApp`)**: Refactored the long Settings screen into a compact hub (**更多功能** + **图库与存储** with 5 live-summary subpages: **本地目录与扫描**、**外置存储与共享卷**、**远程缓存与离线预览**、Full-only **电脑伴侣（局域网 AI 升级）**、**数据迁移与备份** + **外观与显示**).
- **Resumable LAN Media Upgrade (`LanMediaUpgradeClient`, `LanUpgradeWorker`, `EditionUiContribution`)**: Added instant pause with saved checkpoint state during LAN PC AI upgrades so subsequent runs resume seamlessly and skip already-completed items.

### Changed

- **Restored Mobile Thumbnail Sharpness (`RobustImageDecode`, `MediaSource`, `RemoteThumbExtractor`, `UiCommon`, `ThumbnailIdentity`, `HomeMediaSnapshotDao`)**: Restored shortest-side-at-least-target cover sampling (`powerOfTwoSampleForCover`, `decodeFileWithExifForCover`, aspect-ratio video frame calibration), raised `RemoteThumbExtractor.MIN_EXIF_THUMB_DIM_PX` (`96 -> 240`), tuned card/cover request sizes (`256 / 192`), and bumped `ThumbnailIdentity.CURRENT_FORMAT_VERSION` (`5 -> 6`) to refresh local thumbnails cleanly with zero Room schema changes.

### Fixed

- **Local-Only Thumbnail Preparation Progress & Legacy Cleanup (`ThumbnailTaskDao`, `ThumbnailWorker`, `ThumbnailScheduler`, `EnhancementHandoffWorker`)**: Restricted `thumbnailGateSnapshotVersioned` (full/repair and incremental outbox branches), `countVisibleGridMedia`, and lane/claim/count/failure queries strictly to local media (`libraryId IS NULL` / non-`ext://`) so online remote mounts are never counted in phone thumbnail preparation progress or allowed to block publish gates. Added `supersedeExternalTasks` inside `recoverThumbnailProcessBoundary` to auto-clear stale legacy `ext://` rows on startup.
- **PC-Only AI Mode & Instant Stop-Analysis Status Hiding (`AnalysisResumePrefs`, `LibraryPipelineCoordinator`, `AnalysisWorker`, `EnhancementHandoffWorker`, `CoreScanPausePrefs`, `GlobalProgressIndicator`, `AlbumViewModel`, `AlbumRepository`, `ParallelFileProcessor`)**: Fixed incremental/rebuild scans entering phone AI analysis after thumbnail generation even when **仅由电脑执行 AI 识别** is enabled, and ensured stopping analysis immediately hides the bottom **AI 识别进行中** status bar.
- **PC Companion Reliable Shutdown (`LocalAlbum.py`, `cli.py`, `lan_server.py`, `web_app.py`, `app.js`)**: Fixed Windows `SO_REUSEADDR` double-bind (`SO_EXCLUSIVEADDRUSE` and `allow_reuse_address = os.name != "nt"`), HTTP keep-alive connection stalls, shutdown gating returning HTTP `503` on `/api/lan/v1/*`, two-stage hard-exit watchdogs, and frontend polling/force-shutdown confirmation so **关闭服务** cleanly stops the process and releases port `8765`.

## [0.5.0] - 2026-12-25

### Added

- **Expanded Mobile & PC Model Hub (`renyxin/LocalAlbum-Models`)**: Added Hugging Face Model Hub cataloging & download CLI (`scripts/model_hub.py` with `--hf-mirror` support), build/export helpers (`scripts/build_all_hub_models.py`, `scripts/build_wave2_exports.py`), and Batch A/B/C model support across all slots (`semantic`, `scene`, `face`, `ocr`, `asr`), including `ram_tagger_onnx` (4,585 bilingual tags), `multilabel_tagger_onnx`, `paraformer_vad_onnx`, `firered_ctc_vad_onnx`, `whisper_vad_onnx`, `recColorOrder=bgr`, `squash`, `addBos:false`, XLM-V BPE companion pruning, and v2 model package security/contract validation.
- **Curated Discovery Recommendation 2.0 & 2D Preference Quadrant (Room v38/v39)**: Added on-device engagement signal tracking (`media_engagement_signals`, `MediaEngagementDao`, `EngagementSignalRecorder`), `DiscoveryRecommendationCoordinator`, `DefaultVectorTasteRetriever`, `MmrDiversityRanker`, redesigned horizontal theme row + 3-column infinite exploration grid, animated draggable `RecommendationQuadrantSheet` (`贴合品味 ↔ 探索冷门 × 多元混搭 ↔ 风格聚焦`), and bidirectional photo/video "Find Similar" and "Show Less" actions with undo.
- **3-Way Remote Tiered Cache & Zero-Unpack LSM Thumbnail Packfiles (Scheme A)**: Added custom GB total cap & thumbnail cap with linked 3-way ratio sliders (`RemoteCacheBudgetPolicy`, `RemoteCacheManager`, `RemoteVideoCache`, `SeekableStorageDataSource`, `RemoteCachePrewarmer`), offline cached browsing & typed reminders, Android Auto Backup exclusions (`backup_rules.xml`, `data_extraction_rules.xml`) for `remote_cache/`, immutable `.tpack` + `.tidx` zero-unpack `pread` storage (`ThumbPackStore`), native PC packfile writer (`pc_scanner/src/localalbum_scanner/thumb_packs.py`), and OpenWrt 1-pass streaming converter (`scripts/openwrt_pack_thumbs.sh`).

### Changed

- **Remote Cache Prewarm & Media Key Caching**: Prioritized `RemoteCachePrewarmer.scheduleWarmup()` as the first action on external volume mount; propagated `mediaKey` onto `MediaItem`, added batch `MediaDao.getMediaKeysByFilePaths()` + shared 32,768-entry `mediaKey` cache, and coalesced/debounced `AlbumViewModel.requestGridThumbnails()` (separate 150ms debounced dual-backup check).

### Fixed

- **SQLite `qualityScore` Index Hijacking (4.3s → <1ms)**: Fixed `MediaDao.findDualBackedUpPaths`, `getDirectorySummaries`, `getDirectorySummariesForPaths`, and `getFavoriteCount` using SQLite unary-plus index suppression and split `EXISTS` so queries use primary key / targeted composite indexes instead of scanning `index_media_items_isOnline_isTrashed_qualityScore` (zero schema changes from v39).
- **Thumbnail Packfile Fast-Path & Video Cache Hardening**: Decoupled `PortableMediaCoilFetcher` Step 0 `pread` from `RemoteCacheManager.awaitInitialized()` so cached pack thumbnails never stall on Room initialization; added WebP/JPEG/PNG header validation for packed slices and reactive `packRevision`/`onlineVersion` tile reload (`reloadNonce`) in `MediaGridCell` and `CoverTileImage`; fixed `RemoteVideoCache` AB-BA evictor deadlock, `SeekableStorageDataSource` SMB priority/close blocking, and synthesized missing face avatar `thumbnailPath` from `faceKey` to activate `faces` packs.

## [0.4.1] - 2026-12-18

### Added

- **Native Remote SMB (`smb://`) Mounting & Selective `stage-upgrade` (`pc_scanner`)**: Added `SmbTransport` remote share mounting and directory browsing (`连接 SMB 共享…`) directly inside the Web Console with OpenWrt/guest `ksmbd` support, 4-worker parallel BFS discovery reading cached `smb_info`, selective `--force-stages` / `stage-upgrade` execution, audio-only ASR fast path, and partial timeline marker merging preserving untouched marker kinds.
- **Unified AI Plugin & Text Companion Management (Full & UI)**: Unified `text_package.zip` offline importing into the existing **本地导入模型包 (.zip)** flow (`PluginManagerScreen`, `PluginViewModel`, `TextCompanionRegistry`) and added a dedicated **文本伴侣** slot entry under **AI 模型列表** to inspect embedding dimensions/sizes and remove companion packs cleanly.
- **Built-In WD-Tagger EN→ZH Translation Table**: Bundled `pc_scanner/src/localalbum_scanner/data/wd_tag_translations_zh.csv` (`1,466` unique mappings) into `localalbum-scanner` and `WdTaggerOnnxSceneBackend` (`modelVersion = 4`).
- **Clearer Download & Text Companion Documentation**: Added top-of-README bilingual download/model quick-reference tables (`README.md`) and explicit notices across `README.md`, `docs/PC_COMPANION_GUIDE*.md`, `docs/ANDROID_GUIDE*.md`, and `pc_scanner/README.md` stating that semantic search against PC-upgraded libraries requires the matching `text_package.zip` text companion package on the phone.

### Changed

- **Adaptive Tiered Semantic Search & Mode Switching (`HybridSearchRanker`, `SemanticSearcher`, `SearchScreen`)**: Improved candidate merging, adaptive tiered thresholding, and single unified pagination controls across local and PC-upgraded external libraries, plus working **智能混合 / 纯视觉** mode toggles.
- **Remote SMB & GPU Pipeline Throughput (`pc_scanner`)**: Added unchanged-table snapshot shard reuse with reference-protected pruning (`SnapshotWriter`, `cli.py`), 2-batch remote prefetch + persistent decode pool (`ImagePipelineRunner`), `1 MiB` SMB streaming chunks, `smbprotocol` per-packet `INFO` log suppression, and GPU adaptive sub-batching (`WD-EVA02-Large <= 8` with automatic OOM halving fallback, `PP-OCR Det <= 8`).
- **High-Fidelity Text Companion Export**: Defaulted `export_pc_model_suite.py` Android companion encoding to `fp16_weights` (FP16 weights with FP32 compute, >0.9999 fidelity under 1 GiB) with `nfkcNormalize: true`.

### Fixed

- **AI Recognition Accuracy**: Auto-loaded 560-dim SenseVoice-Small CMVN from ONNX `custom_metadata_map` (`parse_onnx_metadata_cmvn`); aligned PP-OCRv6 Det + v5 Rec RGB→BGR channel order, 32-multiple padding, OpenCV `minAreaRect` tilted crops, and thresholds across PC & Android; removed the false `len(generals) >= 4 -> "illustration"` heuristic in `decode_wd_tagger_probs`; auto-detected `Precompiled`/`NFKC` normalizers in `SentencePieceTokenizer` (`nfkcNormalize`).
- **Media Viewer & Search Stability**: Fixed non-functional video sharing (including external/SMB videos cached via `ExternalShareCache`), fixed video smart-timeline bubble UI disappearing mid-interaction, fixed empty "相似图片" results across multi-space/PC embeddings, and eliminated spurious "语义模型已切换需重建索引" prompts.
- **OpenWrt / SMB Connection Resilience**: Hardened `SmbConnectionPool`, `SmbStorageBackend`, and `PortableMediaCoilFetcher` against transient SMB disconnects and stale idle sessions.

## [0.4.0] - 2026-12-15

### Added

- **Reorderable Quick Access Cards (Full & Lite)**: Long-press and drag any top shortcut card on the Photos tab (**收藏 / 精选 / 重复照片 / 人物 / 搜索**) to customize their order with haptic feedback, edge auto-scrolling, and DataStore persistence (`SettingsStore.quickAccessOrder`, `QuickAccessRow`).
- **Web Console Graceful Shutdown & Sliding-Window ETA**: Added the **关闭服务** button (`POST /api/console/shutdown`) on the Web Console and `SlidingRateTracker` (`rate_tracker.py`) for stable items/s throughput and ETA reporting.
- **Native One-Click Companion Startup Scripts**: Added `scripts/start_companion.bat`, `scripts/start_companion.ps1`, and `scripts/start_companion.sh` that activate `.venv`, configure CUDA / `ffmpeg` / `nvidia/*/lib` paths, and enable UTF-8 output automatically.
- **Cross-Platform `sq8-v1` Scalar Quantization**: Added 8-bit scalar quantization across the PC companion (`pipeline.py`, `video_pipeline.py`) and Android portable snapshot sync/search (`EmbeddingCodec.kt`, `VectorIndex.kt`, `PortableSnapshotSyncEngine.kt`), cutting vector shard size and RAM usage by ~75%.
- **Expanded PC Companion Recognition Settings & Pause/Resume**: Expanded `ScanTuningConfig` (36 fields) with 4 presets (`fast`, `balanced`, `deep`, `custom`), 4 collapsible parameter groups, periodic checkpoint snapshot publishing (`checkpointInterval`), and graceful **Pause & save progress** (`POST /api/console/scans/stop`).
- **Bilingual Documentation**: Added Chinese [`docs/MODEL_PACKAGE_SPEC.zh.md`](docs/MODEL_PACKAGE_SPEC.zh.md), PC companion extensions (§7) in `MODEL_PACKAGE_SPEC.md`, Android/model import guides ([`docs/ANDROID_GUIDE.md`](docs/ANDROID_GUIDE.md) / [`docs/ANDROID_GUIDE.en.md`](docs/ANDROID_GUIDE.en.md)), [`pc_scanner/README.md`](pc_scanner/README.md), and updated console settings screenshot (`Renderings/Web Console Settings.jpg`).

### Changed

- **Promoted `v0.4.0` (`versionCode = 9`) to Latest Stable Release**: Ships signed `fullRelease` APK, `liteRelease` APK, and `LocalAlbum-companion-v0.4.0.zip` together (compatible with Full `0.4.0-rc.1`+ clients, recommended Full `0.4.0`).
- **Android 55k+ Large External Library & SMB Performance Overhaul**:
  - Added dedicated Room executors (`8`-thread `room-query-*` pool + `2`-thread `room-tx-*` pool) and SQLite `onOpen` performance PRAGMAs (`cache_size = -16384`, `temp_store = MEMORY`, `busy_timeout = 5000`), isolating UI/Coil lookups from background maintenance workers.
  - Added single-column `MediaDao.getMediaKeyByFilePath()`, opt-in Coil `DiskCache` + `8192`-entry `mediaKeyCache`, eager small-thumbnail stream lease release, and skipped redundant SMB `stat()` calls when pre-generated portable WebP thumbnails exist; added single-transaction `ThumbnailTaskDao.publishGeneratedThumbnailsBatch()`.
  - Introduced `SmbPoolConfig.forMobileRuntime()` (`6` sessions/share, `128 KiB` `smbj` read/write stream buffers, `4s` connect / `12s` read timeout).
  - Rebuilt face clustering hot paths with zero-allocation ASCII `FaceClusterer.parseFloatSlice()`, pre-normalized `Float` prototype matching, symmetric upper-triangle DBSCAN, and wall-clock-budgeted `FaceClusterMaintenanceWorker` (`MAX_BATCHES_PER_WORK = 4`, `UNCLUSTERED_PAGES_PER_SCAN = 1`, 3 s work budget).
  - Optimized `RecommendationEngine.windowRecommendations` to $O(D+N)$ prefix sums, fixed `AlbumRepository.coalesceRoomBursts()` sliding burst windows for heavy aggregate flows, and restricted full Coil memory-cache eviction to `TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_UI_HIDDEN`.
- **Video AI Pipeline Throughput & 8 GB VRAM Optimization**: Offloaded quantized INT8 speech models (`SenseVoice-Small` `model.int8.onnx`) to background CPU prefetch threads overlapped with `ffmpeg`, added cross-video GPU micro-batching (up to 4 videos / 16 frames), shared RGB frame caching, async WebP thumbnail writes, and bounded CUDA sub-batches (`ViT-H/14 <= 8`, `WD-EVA02-Large <= 2`, `PP-OCR Det <= 4`, `ArcFace Rec <= 16`).

### Fixed

- **External SMB Mount Stability & Top Tab Features**: Added stale-idle session retry and mid-stream transport failure invalidation in `SmbConnectionPool`/`SmbStorageBackend`; updated `VolumeMountMonitor` to recognize `TRANSPORT_WIFI`/`TRANSPORT_ETHERNET`/`TRANSPORT_VPN`, probe TCP with retry-once before disconnecting on transient errors, and refresh online state without false drops; added Phase 1 online unclustered face clustering (`portable:face` / `dim:$dim`) and cold-start/mount-change Featured Recommendation pool rebuilds.
- **CursorWindow OOM Elimination**: Bounded prototype keyset paging to `PROTOTYPE_PAGE_SIZE = 128` (~627 KB/page < 2 MB Android CursorWindow limit) and moved read-only prototype scanning & DBSCAN outside database transactions in `IncrementalFaceClusterAssigner`.
- **FFmpeg 9.1 Compatibility & Console Polish**: Added `setparams=colorspace=bt709` fallback for non-standard `ycgco`/`log316` color tags, `-max_error_rate 1.0`, valid-frame retention on damaged AAC tracks, and web console UI alignment/header copy-chip fixes.

## [0.4.0-rc.1] - 2026-12-11

Pre-release. The PC companion and the phone upgrade path are not fully tested.

### Added

- PC companion web console, portable USB/NAS libraries, and LAN/USB AI upgrade for the Full edition. The phone Full APK and the companion archive are published together on the GitHub pre-release.
- Android-CPU text companion export (`companionTextModel`, default INT8) so the phone package does not depend on FP16 CPU kernels missing from ONNX Runtime 1.19.2.
- A failed text-companion download is remembered for the rest of the upgrade, and later batches skip downloading that space again.

### Changed

- Chinese and English guides now describe the same install: download the Full APK and the companion archive from this pre-release, without cloning the repository.

## [0.3.1] - 2026-12-03

### Fixed

- **Thumbnail Pipeline Fast Convergence & Progress Bar Stall (#3)**: `ThumbnailWorker` now differentiates permanent vs. transient failures (`effectiveMaxAttempts`: permanent failures converge in `1` attempt, `video_decode_timeout` capped at `2` attempts) and guards `extractBestVideoFrame()` with a 5 s elapsed-time fallback budget and interrupt checks, eliminating the multi-minute backoff stall on `"准备主页缩略图"`.
- **Image & Video Decode Fallbacks & Permission Resilience**:
  - `RobustImageDecode` adds `ImageDecoder` fallback when `BitmapFactory` returns `outWidth <= 0`, prevents `BitmapFactory.decodeFileDescriptor` from closing caller `RandomAccessFile` via `ParcelFileDescriptor.dup`, applies EXIF orientation in `decodeFd`, and hardens `asArgb8888()` recycling.
  - `MediaSource` expands supported `IMAGE_EXTS`/`VIDEO_EXTS` (including `avif`, `jfif`, `tiff`, `jxl`, camera RAW formats, `mpeg`/`m2ts`/`rmvb`/etc.), adds a shared `Semaphore(2)` for video decoding, extracts keyframe `0L` first under `runCatching`, and adds a `MediaStore` `contentUri` fallback (`MediaChangeDao.getLatestContentUriByPath`) when direct file access hits `permission_denied`.
- **Album Cover Priority, Cache Protection & Grid Fallback**: `MediaDao.getDirectorySummaries()` and `getDirectorySummariesForPaths()` prefer items with non-empty `thumbnailPath` so a single unplayable newest file never blanks the folder cover; `LibraryPipelineCoordinator` refreshes `album_snapshot_directories` during snapshot publication and triggers album-tree reload; `ThumbnailCacheDao` protects album cover paths from LRU eviction; Coil (`ImageDecoderFallbackDecoderFactory`), `AlbumsTabScreen`, and `MediaGridCell` fall back to original `filePath` or icons instead of solid gray tiles.
- **Accurate Failure Descriptions in Settings**: `FailedTasksScreen` replaces hardcoded `"文件损坏"` with `previewFailureLabel()` and expands `describeFailureToken()` for decode/permission/timeout/missing-source error codes.
- **Face-Swap High-Res Quality & ArcFace FP32 (`685fc5a`)**: Restored high-res source/target decode, 5-point LSQ alignment, bicubic paste-back, and FP32 ArcFace handling.

## [0.3.0] - 2026-12-02

### Added

- **4-Slot Local `.zip` AI Model Import & Switching (Full edition)**: import, validate, switch, fall back to built-in default, and delete local ONNX/TFLite model packages offline for `semantic`, `scene`, `face`, and `ocr` slots via Settings → AI 插件管理, with full ZIP-Slip/symlink/zip-bomb/graph/contract/runtime-smoke hardening (`docs/MODEL_PACKAGE_SPEC.md`, `scripts/package_model_zip.py`, `scripts/export_eva02_b16_onnx.py`). Includes 5 official model packages (`eva02-clip-b16-224.zip`, `eva02-clip-l14-336.zip`, `insightface-buffalo-l.zip`, `mobilenet-v3-large.zip`, `ppocr-v6det-v5rec.zip`). Switching semantic models isolates vector spaces and invalidates CLIP zero-shot anchors; `lite` flavor stays isolated with `showPluginManager = false`.
- **Multi-Level Hierarchical Albums & Unified Tag System (Room v36, Full & Lite)**: 3-segment Albums hub (Folders / Custom Albums / Tags) with folder hierarchy browsing, unified tag filtering in Search, dedicated `TagDetailScreen`, shared multi-select action bar, display options menu, and batch tag management.
- **Comprehensive UI/UX Design System Upgrade**: unified design tokens (`Tokens.kt`), `MediaGridCell`, refreshed Photos/Search/Albums/Settings/Detail screens, global AI progress overlay, and a simplified 4-row AI Management list (showing only built-in defaults and user-imported models without confusing legacy labels).

### Changed

- **Zero-Model-Change, Device-Universal Scan & AI Speedups**:
  - Parallelized MediaStore and FileSystem staging enumeration with shared `ScanRunCache` and adaptive `4..8` metadata parse concurrency (real-device 2,006-item core scan `17.09 s → 6.99 s`, **2.44×** faster).
  - Added a bounded 2-slot decode/preprocess pipeline (`PipelinedSemanticEmbedProvider`) in `SemanticStage`, direct sub-rect `getPixels` center-crop, and batched metadata lookups (`EVA02-CLIP-L/14@336` steady-state `43.21 → 48.60 img/min`, hiding decode/preprocess overhead).
  - Added `BatchSceneProvider` single-query batch classification for `ClipZeroShotSceneProvider`, eliminating per-image queries and warm-state per-image thermal sleep stalls (`24` photos in `126–142 ms`, `>10,000 img/min`).
  - Introduced `OnnxThreadPolicy` adaptive CPU multi-threading (`allow_spinning = 0`, preserving the XNNPACK crash blocklist for InsightFace/PaddleOCR) and 256-entry L1-cached LUT + bulk `FloatBuffer.put` preprocessing across built-in and imported providers; enabled XNNPACK and fixed-shape arena reuse for imported CLIP and image classifier ONNX models.
  - Calibrated Android RAM scheduling thresholds and eliminated 60-second thumbnail wake stalls.

### Fixed

- **Interactive Face-Swap Timeout & Cold-Load Latency**: added cooperative `AutomaticWorkPreemptedException` yielding across `EnhancementResourceGate`, `ParallelFileProcessor`, stages, and `AnalysisWorker` so background analysis yields the heavy lane within ~1–2 s when interactive AI (`InSwapper` / on-demand OCR) arrives without losing leases or marking work failed; switched `model:inswapper` to in-memory `BASIC_OPT` with multi-thread XNNPACK (live device swap completes in ~7.5 s).
- **Mid-Scan Model Management & Resource Safety**: ensured `ModelSelectionCoordinator` always re-wakes active `ANALYZING` scans in `finally` after `quiesceAnalysis` (including inactive-model deletion or error paths), closed TFLite `mmap` `FileInputStream` handles, preserved `CancellationException` propagation in `ClipZeroShotSceneProvider`, and synchronized `AnalysisWorker` lease renewal tracking.
- **Full/Lite Reliability Hardening**: hardened storage/SAF/backup, FTS4 Android CJK search, face clustering, and thermal batch commit atomicity across Full and Lite suites (`1,076` Full + `977` Lite unit/E2E tests passing).

## [0.2.3] - 2026-10-31

### Added

- Photo viewer gestures rebuilt on [telephoto](https://github.com/saket/telephoto) (`Modifier.zoomable`, 0.19.0): pinch-zoom anchored at the finger centroid, double-tap zooms into the tapped spot, panning while zoomed has edge clamping with spring settling and fling, double-tap-and-hold gives single-finger zoom, haptics fire at zoom limits, and small (upscaled) images can be zoomed too. The previous hand-rolled transform scaled around the screen center regardless of where your fingers were, had no pan bounds, and double-tap always zoomed toward the middle. Swipe-down-to-dismiss and horizontal pager swipes while zoomed out keep their direction-locked behavior, and the instant-preview placeholder chain is unchanged.
- Video playback follows the Google Photos model with three states: a **poster** state (Coil video-frame thumbnail, centered play button, duration badge — no decoder instantiated until you press play; previously entering a video page started playback immediately with sound, and merely swiping past a video created an ExoPlayer), a **playing** state (player created on demand; custom controls — seek bar, play/pause, 0.5–2× speed), and a **replay** state (player and progress bar both rest at the end with a centered replay button; previously the progress bar reset to zero while the frame stayed on the last picture). The bottom metadata bar and the video control bar are anchored to the same slot and are now mutually exclusive — during playback the metadata bar yields, fixing the two bottom bars stacking on top of each other.
- Video lifecycle hardening per Media3 guidance: playback pauses when the app stops, when headphones are unplugged (`setHandleAudioBecomingNoisy`), audio focus is requested with proper `AudioAttributes`, and releasing the seek slider no longer snaps back (the old code read `currentPosition` immediately after the async `seekTo`).

### Changed

- Toolchain brought to current stable across the board: Gradle 8.13 → 9.8.2, AGP 8.13.2 → 9.5.0 with built-in Kotlin (Kotlin 1.9.24 → 2.2.21), KSP → the 2.3.x line, Compose BOM 2024.09.02 → 2026.09.00 (Compose 1.12), compileSdk 35 → 37 (targetSdk stays 35 — no runtime behavior change), Room 2.6.1 → 2.8.5 (schema v32 unchanged), plus lifecycle 2.11.0 / activity-compose 1.13.0 / core-ktx 1.19.1 / coroutines 1.11.0 / Coil 2.7.0 / TFLite 2.17.0 / desugar 2.1.5. The long-standing `buildscript classpath` workaround in the root script is retired in favor of the standard `plugins {}` DSL, and APK output naming moved off AGP-internal APIs.
- Temporary R8 mitigation: the latest stable R8 miscompiles a Kotlin 2.2 suspend function in `HybridIndexer` (release builds crashed at startup with `VerifyError`; pinning R8 9.5.28, disabling full mode, and upgrading desugar did not help). Optimization is disabled via `-dontoptimize` (shrinking and obfuscation remain — R8 is still applied) until an upstream fix lands; debug builds were unaffected.

## [0.2.2] - 2026-10-20

### Fixed

- New folders added under a scan root now appear on the Albums page: the scan-completion callback used to publish the album directory snapshot (bounded per-directory patch for incremental runs, full replace otherwise) was dropped in the thumbnail-wake-dispatcher rework, leaving both the in-memory album tree and the persisted snapshot stale forever — files were indexed and analyzed, the timeline showed them, but the Albums page never did, even across restarts (cold start trusts the persisted snapshot when non-empty). Publication is restored on every scan path, and cold start now heals drift by comparing the snapshot's total media count against the live non-trashed count and re-aggregating on mismatch (also covers trash moves, which never updated the snapshot).
- Android 10 (API 29) no longer crashes at startup: the permission check unconditionally called `Environment.isExternalStorageManager()`, an API 30+ method, throwing `NoSuchMethodError` in `onCreate`; API 29 now checks the `READ_EXTERNAL_STORAGE` runtime permission and the request path has a matching branch (previously Android 10 had no grant path at all).
- The library pipeline no longer dead-ends in FAILED: after a scan exhausts its WorkManager retries (e.g. a persistent SD-card error), the stage was set to FAILED with no admission path out — "check for updates" and "full rebuild" both became silent no-ops and MediaStore changes were never consumed again. FAILED is now an idle terminal state like NEEDS_REBUILD: user scans, explicit rebuilds, and journal events can all re-admit.
- Importing a legacy single-file JSON backup no longer risks physically deleting restored files: that path cleared only 4 data tables (the v3 ZIP path clears 15), so local deletion tombstones survived the import and forced freshly-imported files back into trash with their original deletion timestamps — files older than 30 days were then purged by the daily trash cleanup. The legacy path now clears exactly the same table set as v3.
- Models can no longer be evicted mid-inference for three optional providers: ArcFace, MobileCLIP, and PaddleOCR never registered model consumers, so the unconditional `evictUnusedModels()` at the end of any parallel stage (quality finishing while face is still running) could close their ONNX sessions/TFLite interpreters — crashing natively or leaking sessions. All three now register per-invocation consumers (matching InsightFace), and the session/interpreter pool references are re-read inside the semaphore permit so an eviction during the wait cannot leave callers with a detached pool.
- People albums are less fragmented: the DBSCAN border-point absorption was incomplete — a point marked as noise before a cluster started could only be reclaimed through the seed's direct neighborhood, never through later core-point expansion, so genuine cluster members stayed in noise and each became its own single-person cluster. Expansion now enqueues noise points and absorbs them as border points on visit.
- Navigation survives configuration changes: the current tab and the entire back stack were plain `remember` state, so rotating the screen or a dark-mode switch reset everything to the home tab (deep in an album or the viewer, users were kicked back to the top). Both are now `rememberSaveable`, with a reversible token codec for every parameterized screen (viewer query contexts, album details); only transient payloads like an open recommendation detail are dropped gracefully.
- Importing a backup now refreshes featured recommendations: the import rebuilt the album tree with recommendation rebuild disabled and never invalidated the in-memory pool, so the Featured page kept showing photos from the old library that opened blank. The pool and cursor are reset and rebuilt from the imported library, and the snapshot is persisted immediately.
- Smaller fixes: deletion-retry self-continuation uses APPEND_OR_REPLACE (KEEP was a no-op while running, delaying due tombstones 50 rows per trigger), the photo-page empty-state "前往设置" button actually switches to the settings tab, face-cluster assignment writes `faces.clusterId` and `media_items.faceClusterId` in one Room transaction, semantic rebuilds replace embeddings per batch inside one transaction (an interrupted run keeps completed batches searchable instead of leaving the window deleted-but-not-reinserted), and the viewer's EXIF dialog no longer does disk I/O on the main thread during composition — rational values are now rendered properly (`f/2.2`, `1/120 s`, decimal GPS).

### Removed

- Dead code cleanup (net ~2,450 lines): the unreachable model-import wizard and JSON editor screens, 22 dead PluginViewModel members, 16 dead AlbumViewModel members, 17 dead AlbumRepository symbols, the legacy full-list TimelineScreen cluster and the `core/timeline` package, the zero-call `InferenceScheduler` and `ModelVersionTracker` infrastructures, six Phase-2 legacy batch entry points, and the orphaned reconciliation-acknowledgment methods left by the pipeline rework. The architecture-contract maintenance delegation and `@VisibleForTesting` seams are intentionally kept.

## [0.2.1] - 2026-10-10

### Fixed

- OCR recall overhaul (engine v4, requires a re-run from 分析重建): recognized text previously covered far less than what was visibly on screen, caused by stacked losses across the pipeline — detection input was squeezed into a fixed 640×640 square (official limit is 960 longest-side; both ONNX models export dynamic dims that the code never used), source images were power-of-two sampled down to as little as half the target resolution (1080×2400 screenshots decoded to 540×1200), detection post-processing was axis-aligned connected-component bounding rects (bridged adjacent lines merged into one giant box whose multi-line strip garbled recognition, slanted text dragged in large background areas, and there was no unclip expansion or box-score filtering), long text lines were horizontally crushed into a fixed 320-wide recognition window, only the 32 largest text regions per image were recognized, and stored text was hard-truncated at 500 chars. Detection now runs at 960 longest-side with per-axis coordinate mapping; post-processing is rebuilt DB-style (connected components → row-profile line splitting at projection valleys → convex hull + rotating-calipers min-area rects → mean-score filter → polygon unclip at the official 1.6 ratio), recognition crops follow the detected rotation for slanted text, sources decode to exactly 2048 longest-side, recognition width follows line width (≤1280), up to 64 regions are recognized, and up to 2000 chars are stored/indexed.
- Analysis lane no longer stalls for hours between batches: waiting-type continuations (retry-delay windows, core-scan preemption) previously returned `Result.retry()`, compounding WorkManager's exponential backoff up to the 5-hour cap and leaving retry-delayed tasks with no timer to wake them — perceived as "runs a batch after each restart, then stops"; they now self-schedule fresh fixed-delay requests, and the analysis chain joins the startup poison-reset like the scan/pump chains. The legacy analysis pause marker (set by older "stop" buttons with no UI to resume) now also surfaces the "继续扫描" button.
- Tapping a photo from the home grid opens the tapped photo again (the instant-first-frame change briefly regressed positioning to the first item; positioning now lands on the first multi-element snapshot with its real absolute index).
- Search results and scroll position survive the round-trip through the photo viewer: the search page's query/filters/date now use `rememberSaveable` and search paging flows are cached per query (LruCache 8) in the ViewModel — previously every return from the viewer reset the search. The home top bar was slimmed to status-bar padding + a 4dp scan progress line (title row removed; tabs are identified by the bottom navigation, and the global scan overlay already carries the progress).
- Featured recommendations show instantly on cold start and rotate to a fresh batch after restart — three symptoms, one root cause: the pool, rotation cursor, and current batch were all process-memory state. Previously `_recommendations` started empty with no startup load path (推荐页 showed "暂无推荐精选" until a manual refresh), and the deterministic engine rebuilt the pool in the same order with a zeroed cursor after every restart, endlessly replaying batch #1. The current batch (metadata + file paths) and the rotation cursor are now persisted to an atomic JSON snapshot (`RecommendationSnapshotStore`), restored on startup by path lookup into the DB, and the cursor resumes from the breakpoint instead of replaying; on first install (no snapshot) the pool is built automatically once the directory tree is ready and no core scan is running, so "open the app and see nothing" is gone.

### Added

- SAF folder-authorization fallback for trash deletion: files invisible to MediaStore (.nomedia dirs, unindexed custom roots) are the only undeletable class left on Android 13+; after the system dialog cannot cover them, the app explains why, asks for a one-time persistent folder grant, and deletes via document-tree traversal — subsequent deletions under a granted folder are silent. Per-row restore/delete buttons (long-press multi-select retained) and pending-delete rows show a spinner over a darkened thumbnail with actions disabled until the flow settles.

## [0.2.0] - 2026-10-04

### Fixed

- Cap video frame extraction at 10s with a watchdog (dedicated pool + external retriever release on timeout): corrupted videos previously blocked 20-40s each — or indefinitely — in MediaMetadataRetriever native calls, stalling the entire background enhancement lane.
- Photo viewer opens near-instantly from search/timeline/folder results (was multi-second to 20s+ white screens on large libraries): the tapped item renders immediately from data already in hand while the paging context loads in the background.

### Added

- Analysis rebuild page (设置 → 扫描操作 → 分析重建): per-stage full re-runs (OCR / faces / scene / quality / semantic) with engine versions shown — stage version bumps invalidate checkpoints but never enqueue work on their own, so upgrades now have an explicit re-run entry; replaces the interim "重新识别文字" button.
- Core scans are now pausable: the "停止本次分析" control previously only stopped enhancement lanes and was a silent no-op during core scans; it now pauses every lane durably (persisted across restarts), marks the active run as PAUSED keeping the last published snapshot, and a "继续扫描" button resumes from the persisted state.

- Chinese keyword search now matches text inside OCR lines and Chinese folder/file names: FTS rows are indexed as per-character + adjacent-bigram sequences and CJK queries become exact-token or consecutive-bigram phrase matches (unicode61's single-token CJK runs previously made only whole-sentence prefixes searchable); all FTS write paths (scan delta, staged commit, backup import, OCR sync) emit the expanded format.
- OCR accuracy: detection preprocessing now scales uniformly to the 640 square with mean-value padding instead of stretching any aspect ratio into it, and recognition crops are height-normalized to 48px with right padding instead of being squeezed into 320×48 — distorted glyphs were the dominant source of misrecognized characters; decode goes through the shared robust decoder (16-bit PNG support) at a 1280 cap, and up to 32 text regions per image are recognized (was 12, which silently dropped most text on long screenshots/posters).

### Added

- OCR stage version bumped to 3 to force re-recognition with the fixed preprocessing; as files are re-recognized their FTS rows are rebuilt in the new CJK-expanded format on the fly.
- Stop `ThumbnailCacheMaintenanceWorker` from re-enqueuing itself forever once a library has a full page of still-referenced thumbnails older than the 24h TTL (caused constant ~150ms WorkManager churn, 150%+ CPU, multi-second GC pauses that made every incremental scan appear stuck on "loading"); cleanup now advances past all-referenced windows and only continues when a window actually deleted something.
- Fix the incremental-scan lost-wake deadlock: `ScanWorker`'s unique WorkManager chain accumulated hours of exponential backoff from unbounded `Result.retry()` on deferred journals, and `APPEND_OR_REPLACE` never replaced a still-backing-off chain — deferred drains now self-schedule a fresh request with a fixed delay, poisoned scan/pump chains are reset on app start, and journal poison events terminalize to `FAILED` after 5 attempts instead of blocking the pipeline forever.
- Include OCR results in keyword search immediately: the OCR stage now rebuilds the FTS row for each recognized file in the same pass (previously `media_items_fts.ocrText` stayed empty until the next full scan, so OCR text was unsearchable).
- Trash permanent deletion on Android 13+: URI resolution now includes items already in the system trash (previously silently dropped to a doomed `File.delete()`), batch resolution moved off the main thread (clear-all no longer ANRs), unresolved paths are reported instead of silently left in trash, and the failure message no longer points at a permission that no longer exists.
- Keep the album file-tree scroll position when returning from the photo viewer: directory paging flows are now cached per query (same replay semantics as the timeline) and the tree's expand/view state survives navigation via `rememberSaveable`.
- Decode 16-bit PNGs (common ComfyUI output): bitmap decoding for thumbnails and semantic analysis falls back from `BitmapFactory` to `ImageDecoder`, so these files no longer fail analysis/thumbnail generation; the failed-tasks page renders their previews instead of showing a broken-file badge.
- Failed-tasks page: cancelling the ignore/delete confirmation now restores the previous selection state (single-item actions clear their temporary selection; multi-select keeps the user's selection).
- Restore missing `emap_512.bin` (face-swap emap matrix) — regenerated from `inswapper_128.onnx` via `scripts/extract_emap.py`; its absence silently degraded face-swap output to ≈ input.
- Make JSON index import atomic across media, FTS, face, and semantic-embedding tables; FTS records are now restored in batches instead of one row at a time.
- Preserve unchanged media-derived fields during a full scan and invalidate analysis checkpoints when media content changes, preventing completed analysis from being skipped after its result fields were replaced.
- Serialize semantic vectors with a locale-invariant decimal format and reject malformed/non-finite vector values instead of silently shortening a vector.
- Prevent built-in face analysis from clearing and clustering the complete face table; both face-provider paths now use bounded representative matching and pending clusters.
- Make thumbnail generation convergent with persistent tasks, transactional leases, unique WorkManager scheduling, exponential retry backoff, and terminal failure states.
- Batch trash cleanup and remove all associated face, embedding, analysis, plugin-feature, FTS, and thumbnail-task records only after physical deletion succeeds.
- Restore albums from the last atomically committed directory snapshot before foreground media reconciliation, eliminating repeated blocking album-tree construction on cold start while preserving stale data after interrupted or failed scans.

### Added

- Failed-tasks page (设置 → 扫描操作 → 查看失败任务): merged analysis/thumbnail/handoff failure lanes with per-file previews, unreadable files marked as corrupted, readable failure causes, and per-item or batch adjudication — ignore (keep file, mark corrupted, stop retrying) or move to trash; the settings scan card now also shows the persisted pipeline stage while it is converging.
- Room schema v16 with the `thumbnail_tasks` queue and migration of existing missing thumbnails.
- Room schema v17 with media scan generations and a persistent `analysis_tasks` queue.
- Room schema v28 with versioned album directory snapshots and an album-page synchronization status banner.

### Changed

- Documentation now describes the current local-media, on-device AI, model-download, import/export, and permission behavior.
- External APK/Dex plugin loading remains hidden and experimental; it is no longer documented as a supported end-user extension mechanism.
- Documentation: replace outdated Git LFS model workflow with `scripts/download_models.sh` / `extract_emap.py`; correct the model inventory and repository URLs.
- Limit analysis checkpoint lookups to the current batch and stop incremental analysis from taking a complete image-path snapshot.
- Build the album hierarchy from directory aggregates instead of complete media entities; album detail now consumes Room Paging, and missing indexer injection fails explicitly instead of falling back to an unbounded scan.
- Full scans now mark media with a scan generation and purge stale paths in bounded SQL batches; analysis, full reanalysis, and startup resume use persistent leased tasks instead of complete image-path snapshots.

## [0.1.0] - 2026-07-27

### Added

- Core media indexing engine (HybridIndexer) with full/incremental scan
- Room database v11 with FTS4 full-text search
- AI plugin system with DexClassLoader-based hot-loading
- Plugin manifest JSON editor with real-time validation
- Model import wizard (4-step visual flow)
- Plugin manager UI with enable/disable and ordering
- Dynamic capability registry (CapabilityRegistryV2) with provider switching
- Face detection and clustering (ML Kit + InsightFace/RetinaFace/SCRFD)
- Face swap pipeline (ReActor-like, ONNX-based inswapper with emap latent transform)
- Scene classification (MobileNetV2 TFLite + heuristic fallback)
- Quality scoring (heuristic analysis)
- OCR text recognition (PaddleOCR + ML Kit Chinese + GLM-OCR)
- Semantic embedding (EVA02-CLIP ONNX + MobileCLIP TFLite + concept vectors)
- Semantic search engine with hybrid retrieval
- Similar/duplicate photo detection (perceptual hash)
- Geographic clustering and reverse geocoding
- Map view (osmdroid-based)
- Timeline view with section grouping
- Album tree builder with directory hierarchy
- Recommendation engine
- Database JSON import/export for cross-device data migration
- Global progress indicator with ETA estimation
- Trash cleanup worker (WorkManager)
- Compose Material 3 UI with dark/light theme support
- ONNX Runtime 1.19.2, TensorFlow Lite 2.14.0, PyTorch Mobile 1.13.1 runtimes
- OpenCV 5.0 integration (affine transforms, Poisson blending)
- emutls shim for cross-library thread-local storage compatibility
- Extension plugin registry (InSwapper, style transfer)

[0.1.0]: https://github.com/r-y-ren/Local-Album/releases/tag/v0.1.0
