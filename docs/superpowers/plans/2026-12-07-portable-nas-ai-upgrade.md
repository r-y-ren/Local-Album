# LocalAlbum Portable NAS, Cross-Device AI & Multi-Device Sync Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Upgrade LocalAlbum (`full` and `lite` Android editions) and add a dedicated cross-platform Python PC scanner/LAN engine (`pc_scanner/`) implementing the scoped `.localalbum/` portable library protocol, PC single-writer atomic snapshots, mobile append-only `patches/` + per-device `deltas/` bidirectional sync, multi-space `MODEL_PACKAGE_SPEC` v2 + RRF search, video deep AI with `feature_store` timeline markers, streaming SMB/SAF playback, scoped streaming export/merge/cold-archive migration, and direct `FacesScreen` identity tag editing.

**Architecture:** Keep Room SQLite strictly local on Android (schema v37) using deterministic canonical virtual paths `ext://<libraryId>/<posixRelativePath>` for external volumes while decoupling network/USB I/O behind `StorageBackend` (SMB2/3 via `smbj` and USB OTG via SAF `DocumentFile`). The PC engine (`pc_scanner/`) holds `locks/scan.lease.json`, processes media inside a self-wiping `SessionWorkspace`, publishes atomic snapshots (`snapshots/manifest.current.json`), compacts mobile `patches/`/`deltas/`, and exposes an unauthenticated LAN HTTP endpoint for full-media promotion of phone-local photos and videos. Multi-space text encoders (`byte_bpe`, `sentencepiece`, `wordpiece`) run pure-Kotlin inside `app/src/full/` via `TextCompanionRegistry` without displacing phone-local `EVA02-CLIP` image encoding.

**Tech Stack:**
- **Android (`main` / `full` / `lite`)**: AGP `9.5.0`, Kotlin `2.2.21`, KSP `2.3.12`, Jetpack Compose (BOM `2026.09.00`, Material 3), Room `2.8.5` (schema `37`), Paging `3.3.2`, WorkManager `2.9.1`, DataStore `1.1.1`, Coil `2.7.0`, Telephoto `0.19.0`, Media3 `1.4.1`, ONNX Runtime `1.19.2`, TFLite `2.17.0`, `com.hierynomus:smbj:0.13.0`, `androidx.documentfile:documentfile:1.0.1`, Robolectric `4.18.1`, JUnit `4.13.2`.
- **PC Engine (`pc_scanner/`)**: Python `>=3.10`, `onnxruntime` (`-gpu` / `-directml`), `torch`, `smbprotocol`, `ffmpeg` subprocess, `Pillow`, `pillow-heif`, `opencv-python-headless`, `faster-whisper` / `funasr` (`SenseVoiceSmall`), `rapidocr-onnxruntime`, `insightface`, `httpx` (OpenAI-compatible VLM), `fastapi` + `uvicorn` + vanilla HTML/JS static UI + `pystray` + `pytest`.

**Spec:** `docs/superpowers/specs/2026-12-07-portable-nas-ai-upgrade-design.md` (companion: `docs/MODEL_PACKAGE_SPEC.md`)

---

## Global Constraints

- **No SQLite on external storage**: Room `local_album_db` stays exclusively in Android internal app storage; T7/SMB holds only `.localalbum/` JSON, NDJSON, ZIP shards, `thumbs/`, and `models/`.
- **Scoped roots & zero nested libraries**: `.localalbum/` lives inside each user-designated root; adding a subdirectory inside an already-registered library root (or parent containing one) is forbidden; `IgnorePatternMatcher` and `.nomedia` continue to apply.
- **Online-only visibility & anti-deletion**: Disconnecting USB OTG / dropping SMB sets `library_volumes.isOnline = 0` and `media_items.isOnline = 0`; **never** invoke `MediaDeletionCoordinator.purge` on disconnect, and `TrashCleanupWorker` (30-day auto-purge) **strictly excludes** all external library items (`libraryId IS NOT NULL`).
- **Single-writer + append-only isolation**: Only PC writes `snapshots/v_<ts>_<seq>/` + `manifest.current.json` (while holding `scan.lease.json`); phones write only `patches/<deviceId>_<patchId>.zip` and `deltas/<deviceId>.ndjson`.
- **Zero PC privacy residue**: PC scanner deletes `localalbum_session_<uuid>/` on completion, cancellation, or error, sweeps orphaned temp dirs on startup, writes zero local SQLite/thumbnail caches, and scrubs paths/filenames/OCR/VLM/faces via `PrivacyLogFilter`.
- **No background heavy AI on phone**: Adding a path or mounting USB/SMB never auto-launches heavy AI inference on mobile; mobile external AI fallback runs only on explicit user action (`"使用本机兜底识别"`) when `scan.lease.json` is free.
- **Preserve user annotations**: Re-clustering with a new face model transfers `personName` and custom identity tags via `IoU >= 0.5` + `deltas/` overrides and never overwrites user favorites, tags, or albums.
- **Strict `main` / `full` / `lite` boundaries & Paging 3**: All media lists stay Room Paging 3 bounded; `lite` excludes faces, embeddings, OCR, `aiLabels`, video AI markers, multi-space RRF, LAN upgrade, and mobile fallback AI; every change must pass `EditionConfigurationContractTest`, `ModelFlavorIsolationE2eTest`, `BoundedDataAccessArchitectureTest`, `NativeRuntimeArchitectureTest`, `MediaDeletionArchitectureTest`, `BackupContractTest`, `Generate-DependencyComplianceEvidence.ps1`, and `Generate-LiteReleaseEvidence.ps1`.
- **Dual-track streaming backup & schema discipline**: Legacy `localalbum-ndjson-zip` v3 full-wipe restore remains intact; new portable scoped export/merge streams directly to SAF/SMB without `cacheDir` double zip copies or 512MB/1GB caps; `app/schemas/.../37.json` must be committed (`git diff --exit-code` clean).

## Review Focus

1. **USB unplug / SMB drop mid-browse or mid-30-day trash cleanup** → Must immediately flip `isOnline = 0` (hiding external media and external-only custom albums) without invoking `MediaDeletionCoordinator.purge` or letting `TrashCleanupWorker` delete external records. *Pinned in Tasks 5, 16, 18, 23.*
2. **PC crash or user cancel during SMB scan or LAN video upgrade** → Must leave `manifest.current.json` untouched on the last valid snapshot, leave zero `localalbum_session_*` temp dirs or plaintext PII in logs, and clean leftover crash dirs on next startup. *Pinned in Tasks 2, 9, 13.*
3. **Concurrent multi-phone album hierarchy moves, deletes & face model upgrades** → Must detect parent-child cycles during `deltas/` replay, honor album/tag tombstones, and inherit `personName` + identity tags via `IoU >= 0.5` majority vote without silent overwrites. *Pinned in Tasks 12, 18, 20, 23.*
4. **`text_only_companion` multi-tensor model import & search in `full` vs `lite` isolation** → Must validate 1–3 named inputs (`input_ids`, `attention_mask?`, `token_type_ids?`), keep mobile's built-in `EVA02-CLIP` image slot intact, respect `skipEnglishTranslation`, fuse multi-space Top-K via RRF (never raw cosine comparison), and keep `lite` DEX/assets completely isolated. *Pinned in Tasks 3, 6, 7, 8, 23.*
5. **Room v36→v37 migration, `BackupContract` parity & `BoundedDataAccessArchitectureTest` range safety** → Must losslessly migrate local v36 rows, update `BackupContract` + `BackupContractTest` for all new tables/BLOBs, and store new external-volume preferences in a dedicated `ExternalVolumePreferencesStore` outside audited method slices in `SettingsStore.kt` / `SettingsRepository.kt`. *Pinned in Tasks 4, 5, 16.*
6. **Read-only USB/SMB mount during Trash physical purge or Cold Archive** → Must fail closed with an explicit permission error before touching any file or `thumbs/` entry. *Pinned in Tasks 15, 18, 19, 23.*

---

## Resolved Engineering Decisions (Spec Section 5: D1–D6)

### D1: Room Primary Key Transition
- **Decision**: Retain `filePath: String` as the canonical primary/foreign key across `media_items` and ~20 downstream tables (`media_items_fts`, `faces`, `analysis_state`, `feature_store`, `thumbnail_tasks`, `thumbnail_cache_entries`, `analysis_tasks`, `home_media_snapshot`, `custom_album_media`, `media_tag_refs`, etc.), assigning deterministic virtual URIs `ext://<libraryId>/<posixRelativePath>` to all external volume entries while keeping local `/storage/...` paths untouched.
- **Columns Added**:
  - `media_items`: `libraryId: String? = null`, `relativePath: String? = null`, `mediaKey: String? = null` (`sha256(libraryId + "\u0000" + relativePath + "\u0000" + fileSize + "\u0000" + fingerprintHead)`), `@ColumnInfo(defaultValue = "1") isOnline: Boolean = true`, `@ColumnInfo(defaultValue = "'LOCAL'") syncTier: String = "LOCAL"` (`LOCAL | MOBILE_FALLBACK | PC_HIGH`), `contentFingerprint: String? = null`.
  - `home_media_snapshot`: `libraryId: String? = null`, `@ColumnInfo(defaultValue = "1") isOnline: Boolean = true`.
  - `media_embeddings`: Composite PK `(filePath, spaceId)` (replacing `filePath`-only PK) plus `mediaKey: String? = null`, `@ColumnInfo(defaultValue = "'LOCAL'") syncTier: String = "LOCAL"`; `import_embedding_staging` PK becomes `(generation, filePath, spaceId)` (backfilling empty/null `spaceId` to `'semantic:legacy:v24'`).
  - `video_segment_embeddings` *(new table)*: `primaryKeys = ["filePath", "spaceId", "segmentIndex"]` (`startMs`, `endMs`, `embeddingBlob`, `dimension`, `codecId`, `formatVersion`, `modelVersion`, `syncTier`). Isolating multi-segment video vectors prevents duplicate `filePath` cursors from breaking `ExactPagedVectorIndex` / `CompactQuantizedVectorIndex` keyset `afterPath` pagination, while enabling per-`filePath` Max-Pooling during search.
  - Cross-device UUID/anchor columns & tables: `custom_albums` (`@ColumnInfo(defaultValue = "''") albumUuid: String`, `@ColumnInfo(defaultValue = "0") isDeleted: Boolean = false`), `user_tags` (`@ColumnInfo(defaultValue = "''") tagUuid: String`, `@ColumnInfo(defaultValue = "0") isDeleted: Boolean = false`), `faces` (`faceKey: String?`, `clusterUuid: String?`), `face_cluster_meta` (`clusterUuid: String?`), `face_cluster_tags` `(clusterUuid, normalizedTag, tagName, createdAtMs, updatedAtMs, isDeleted)` for identity tags/aliases, and `pending_portable_deltas` `(id, libraryId, opId, opType, payloadJson, createdAtMs)` for crash-safe offline delta queuing. Every v37 `NOT NULL` column declares `@ColumnInfo(defaultValue = ...)` matching `MIGRATION_36_37` SQL `DEFAULT` clauses.
- **Trade-off**: Zero collision with `/storage/...`, preserves all existing Paging 3 keyset offsets, FTS4 joins, and local v36 rows without rewriting 20+ tables' FK schemas. Requires replacing or guarding all raw `java.io.File(filePath)` calls (`MediaViewerScreen`, `MediaGridCell`, `FacesScreen`, `LocalAlbumApplication.ImageDecoderFallbackDecoderFactory`, `ThumbnailWorker`, `ThumbnailIdentity.canonicalizePath`, `ScanRootPolicy.normalize`, `ExifExtractor`, `AigcMetadataExtractor`, `AnalysisBitmapResolver`, `InSwapperPlugin`, `PhysicalFileDeletion`) with `MediaLocator` + `StorageBackend` + `ExternalShareCache`.

### D2: Android SMB & SAF Libraries & Streaming Buffer Tuning
- **Decision**: Add pure-JVM `com.hierynomus:smbj:0.13.0` (`implementation` in `main`, zero `.so` impact on `lite`, Apache-2.0 licensed) alongside existing `androidx.documentfile:documentfile:1.0.1` / `DocumentsContract` / `ParcelFileDescriptor` for USB OTG SAF.
- **Connection Pool, Credentials & Retry (`SmbConnectionPool`, `SmbCredentialStore`)**: Max `2` concurrent SMB sessions per share (1 metadata/thumbnail channel + 1 video seek stream), idle TTL `60_000L` ms, connect timeout `2_000L` ms, read/transact timeout `5_000L` ms, reconnect backoff `200ms -> 500ms -> 1500ms` (max 3 attempts), fast-fail to `isOnline = 0` on transport loss. SMB passwords are stored exclusively in Android `Keystore`-backed `SmbCredentialStore` referenced by `LibraryVolumeEntity.smbCredentialKey` (never plaintext in Room or DataStore).
- **Media3 Seekable DataSources (`SmbSeekableDataSource`, `SafSeekableDataSource` in `SeekableStorageDataSource.kt`)**: `256 KiB` (`262_144` bytes) block size with a `4 x 256 KiB = 1 MiB` bounded per-stream LRU read-ahead cache supporting HTTP/SMB Byte-Range random seek (`open(DataSpec)` with `position` and `length`) for 4K video without downloading whole files.
- **Coil, Telephoto & Share Cache**: `PortableMediaCoilFetcher` fetches `thumbs/{grid,preview,faces}/ab/cd/<key>.webp` and originals via `StorageBackend`; `PortableSubSamplingImageSource` implements Telephoto's `SubSamplingImageSource` via `ImageRegionDecoder` backed by `StorageBackend.openInputStream` / `ParcelFileDescriptor`; `ExternalShareCache` maintains an LRU-bounded (`<= 256 MiB`) on-demand staging directory under `cacheDir/ext_share/` (registered in `app/src/main/res/xml/file_provider_paths.xml` via `<cache-path name="ext_share" path="ext_share/" />`) for `FileProvider` sharing and local-only tools (e.g., `InSwapperPlugin`, `AnalysisBitmapResolver` mobile fallback).
- **Compliance**: Register `smbj` in `gradle/libs.versions.toml` + `app/build.gradle.kts`, regenerate `fullRelease-runtimeClasspath.txt` / `liteRelease-runtimeClasspath.txt`, and re-run `scripts/Generate-DependencyComplianceEvidence.ps1`.

### D3: Android Tokenizers, Cache & `MODEL_PACKAGE_SPEC` v2
- **Decision**: Implement pure-Kotlin `WordPieceTokenizer` (reads `vocab.txt` or HuggingFace `tokenizer.json` `model.vocab`) and `SentencePieceTokenizer` (pure-Kotlin `tokenizer.json` Unigram/BPE model parser + `.model` protobuf piece/score wire parser + `java.text.Normalizer.Form.NFKC` NFKC normalization and `▁` space-prefix encoding) strictly under `app/src/full/java/` — zero native JNI `.so`, zero `libemutls_shim.so` or `lite` policy conflict.
- **In-Memory Cache**: `LruCache<String, LoadedTextCompanion>(maxSize = 3)` keyed by `spaceId`, evicted on `AppContainer.onTrimMemory(level)`.
- **`MODEL_PACKAGE_SPEC` v2 JSON Schema (backward-compatible with v1)**:
  ```json
  {
    "schemaVersion": 2,
    "slotId": "semantic",
    "mode": "text_only_companion",
    "architectureFamily": "clip_dual_encoder_onnx",
    "providerId": "imported:semantic:siglip2_base",
    "modelId": "siglip2-base-patch16-224",
    "displayName": "SigLIP2 Base (Text Companion)",
    "modelVersion": 1,
    "runtime": "onnx",
    "files": {
      "textModel": "text_model.onnx",
      "tokenizerJson": "tokenizer.json"
    },
    "contract": {
      "embeddingDim": 768,
      "contextLength": 64,
      "maxSeqLen": 64,
      "tokenizerType": "sentencepiece",
      "lowercase": true,
      "nfkcNormalize": true,
      "skipEnglishTranslation": true,
      "l2Normalize": true,
      "pooling": "eos",
      "inputBindings": {
        "input_ids": "input_ids",
        "attention_mask": "attention_mask",
        "token_type_ids": null,
        "dtype": "int64"
      }
    }
  }
  ```
  - Rules: `schemaVersion` accepts `1` or `2`; `mode` defaults to `"full_dual_encoder"` (requires `visualModel`) or `"text_only_companion"` (omits `visualModel`, requires `textModel` + one tokenizer asset set: `vocab`+`merges` for `byte_bpe`, `vocabTxt` or `tokenizerJson` for `wordpiece`, `spModel` or `tokenizerJson` for `sentencepiece`); `pooling` ∈ `{"eos", "cls", "mean", "first_output"}`; `ZipModelSecurityValidator.TEXT_ASSET_KEYS` adds `"tokenizerJson"`, `"vocabTxt"`, `"spModel"` (validated up to `MAX_TEXT_ASSET_BYTES = 32 MiB`); `ModelContractAndSmokeValidator` (`main`) validates manifest/asset syntax and `1..3` dummy input tensor shapes via `ModelRuntimeVerifier.verifyOnnx(modelFile, timeoutMs, planInputs, validateOutputs)` (`ModelRuntimeVerifier.kt:101-106`) without referencing `full`-only tokenizer classes.
- **Slot Decoupling**: `TextCompanionRegistry` (Full-only, implementing shared `TextCompanionLookup` interface in `main`) loads `text_only_companion` bundles from `filesDir/models/<spaceId>/` and mounted `.localalbum/models/<spaceId>/text_package.zip` purely as search query spaces, leaving `CapabilityRegistryV2` `"semantic"` active image encoder (`EVA02-CLIP`) and `ClipZeroShotSceneProvider` untouched.

### D4: PC Scanner Subdirectory, Dependencies, Models & Web Console
- **Directory**: Top-level `pc_scanner/` (`pyproject.toml`, `src/localalbum_scanner/`, `web/static/`, `tests/`) — zero conflict with `app/`, `opencv/`, `scripts/`, `docs/`.
- **Dependencies (`pyproject.toml`, Python `>=3.10`)**:
  - Core & Acceleration: `onnxruntime` (optional extras `[cuda]` `onnxruntime-gpu`, `[dml]` `onnxruntime-directml`), `torch`, `numpy`, `smbprotocol`, `Pillow`, `pillow-heif`, `opencv-python-headless`, `pydantic`.
  - AI Models (recommended defaults): Semantic dual-tower (`EVA02-CLIP-L-14-336` / `SigLIP2` / `CN-CLIP` / `BGE-VL`), Face (`insightface` `buffalo_l` SCRFD + ArcFace 512d), OCR (`rapidocr-onnxruntime` / PaddleOCR Server), ASR (`faster-whisper` / `funasr` `SenseVoiceSmall`), VLM (`httpx` OpenAI-compatible endpoint for `Qwen2.5-VL` / `InternVL`), Quality (Laplacian + exposure + aesthetic ONNX scorer), plus `ffmpeg` subprocess for video decode/shot detection/audio extraction.
  - Web Console & Tray: `fastapi`, `uvicorn`, vanilla HTML/CSS/JS static SPA (`pc_scanner/web/static/` — zero Node build step), `pystray` + `Pillow` tray icon, CLI entrypoint `localalbum-scanner`.
- **Batch Size Policy**: CUDA `32` (OCR `16`), DirectML/MPS `16` (OCR `8`), CPU `4`.
- **Session Zero-Residue**: `SessionWorkspace` allocates `<system_tmp>/localalbum_session_<uuid>/`, deletes in `finally` on completion/cancel/error, sweeps any `localalbum_session_*` on process boot, runs a `120s` TTL reaper on abandoned chunked LAN video uploads, and installs `PrivacyLogFilter` rejecting/redacting file paths, filenames, OCR text, VLM captions, and face attributes.

### D5: External Mount Auto-Trigger, Debounce & Power Policy
- **Triggers (`VolumeMountMonitor`)**:
  1. `ConnectivityManager.NetworkCallback` (`TRANSPORT_WIFI`): runs a bounded `1500ms` TCP port `445` probe against registered SMB hosts when Wi-Fi becomes available / loses connectivity.
  2. `UsbManager` / `Intent.ACTION_MEDIA_MOUNTED` / `ACTION_MEDIA_UNMOUNTED` / `ACTION_USB_DEVICE_DETACHED`: immediate mount/unmount event for registered USB SAF trees.
  3. `ProcessLifecycleOwner` `ON_START` foreground-resume compensation with `30_000L` ms per-volume cooldown (zero background polling/WakeLocks).
- **Debounce & Concurrency**: `500ms` trailing debounce (`MutableSharedFlow` + `debounce(500)`) per `libraryId` guarded by a per-volume `Mutex`.
- **Fast Path & Safety**: On disconnect -> immediately update `library_volumes.isOnline = 0`, `media_items.isOnline = 0`, and `home_media_snapshot.isOnline = 0` in one Room transaction + refresh `AlbumSnapshotDao` (never `MediaDeletionCoordinator.purge`). On reconnect -> compare `manifest.current.json` `snapshotVersion` + sorted `patches/` & `deltas/` filenames/sizes; if unchanged, flip `isOnline = 1` + flush queued `pending_portable_deltas` + replay new `deltas/` in a single transaction (~0.2s).
- **Preferences Isolation**: Store external volume settings (auto-mount toggles, disconnect thumb wipe toggle, LAN upgrade auto-trigger toggle, SMB host metadata) in dedicated `ExternalVolumePreferencesStore` (`PreferenceDataStore` `"local_album_external_volumes"`) wired in `AppContainer.kt` **after** `private val mediaSource` so `BoundedDataAccessArchitectureTest` sliced method-range checks in `SettingsStore.kt`, `SettingsRepository.kt`, and `AppContainer.kt:133-141` remain completely intact.

### D6: Room Schema Migration v36→v37 & Test Fixtures
- **Schema Bump**: Single `MIGRATION_36_37` exporting `app/schemas/com.renyxin.localalbum.data.db.AppDatabase/37.json`:
  - New tables: `library_volumes`, `video_segment_embeddings`, `face_cluster_tags`, `sync_device_cursors`, `lan_upgrade_checkpoints`, `pending_portable_deltas`.
  - Altered tables: `media_items` (+6 cols & indices), `home_media_snapshot` (+2 cols & index), `media_embeddings` (table rebuild for `(filePath, spaceId)` composite PK + `mediaKey`, `syncTier`), `import_embedding_staging` (table rebuild for `(generation, filePath, spaceId)` PK), `faces` (+`faceKey`, `clusterUuid` backfilled `'clu-' || clusterId`), `face_cluster_meta` (+`clusterUuid` backfilled `'clu-' || clusterId`), `custom_albums` (+`albumUuid` backfilled `'alb-' || albumId`, `isDeleted`), `user_tags` (+`tagUuid` backfilled `'tag-' || tagId`, `isDeleted`).
- **BackupContract & DatabaseImporter Parity**: Register `video_segment_embeddings` (`CAP_EMBEDDING_SPACES`, `blobColumns = setOf("embeddingBlob")`) and `face_cluster_tags` (`CAP_FACE_CLUSTERS`) in `BackupContract.tables`; register `library_volumes`, `sync_device_cursors`, `lan_upgrade_checkpoints`, `pending_portable_deltas` in `BackupContract.excludedTables`. Update `BackupContractTest` against `37.json`, and update `DatabaseImporter.kt` (`switchGenericStaging`, `switchFromStaging`, `clearExcludedTransientTables`, and `publishImportedBaselineAndRequireValidation` forcing `isOnline = 0` for `libraryId IS NOT NULL`) so v3 wipe restore stays lossless and obeys online-only visibility.
- **Test Fixtures**: `Migration36To37Test` (`app/src/androidTest/...`) using `MigrationTestHelper`; Robolectric harness fakes in `app/src/test/.../e2e/harness/` (`FakeStorageBackend`, `PortableLibraryFixtures`, `ModelImportTestFixtures` v2 builders) and `app/src/testFull/.../e2e/harness/` (`FakeLanUpgradeServer`).

---

## Complete File Structure

### PC Scanner (`pc_scanner/`)
- **Create** `pc_scanner/pyproject.toml` — package metadata, optional GPU extras (`cuda`, `dml`), pytest config.
- **Create** `pc_scanner/src/localalbum_scanner/__init__.py`
- **Create** `pc_scanner/src/localalbum_scanner/protocol.py` — `.localalbum/` constants, `library.json`, `scan.lease.json`, `manifest.current.json`, `deltas/` op schemas, `mediaKey`/`faceKey`/thumb path helpers, ignore/`.nomedia` matcher, nested root guard.
- **Create** `pc_scanner/src/localalbum_scanner/workspace.py` — `SessionWorkspace` context manager + startup orphan `localalbum_session_*` sweeper + chunked upload TTL tracking.
- **Create** `pc_scanner/src/localalbum_scanner/logging_guard.py` — `PrivacyLogFilter` redacting paths, filenames, OCR, VLM, face metadata.
- **Create** `pc_scanner/src/localalbum_scanner/transport.py` — unified `StorageTransport` (`LocalFsTransport`, `SmbTransport` via `smbprotocol`), streaming read/write & atomic rename.
- **Create** `pc_scanner/src/localalbum_scanner/lease.py` — `LeaseManager` for `locks/scan.lease.json` acquire/heartbeat/release/expiry check.
- **Create** `pc_scanner/src/localalbum_scanner/pipeline.py` — 5-slot pluggable AI pipeline (`semantic`, `scene`, `face`, `ocr`, `quality`), CUDA/DML/MPS/CPU batch scheduler, stage-level promotion (`MOBILE_FALLBACK` → `PC_HIGH`), `text_package.zip` v2 writer.
- **Create** `pc_scanner/src/localalbum_scanner/video_pipeline.py` — `ffmpeg` shot-change + uniform keyframe sampler, intra-video face dedup, smart cover picker, segmented semantic embeddings, ASR (`faster-whisper`/`SenseVoice`) + keyframe OCR + VLM summary, `feature_store` timestamp markers.
- **Create** `pc_scanner/src/localalbum_scanner/iou_inheritance.py` — `IoU >= 0.5` face box matching + `deltas/` override majority-vote inheritance for `personName` & identity tags.
- **Create** `pc_scanner/src/localalbum_scanner/compactor.py` — `patches/` & `deltas/` reader, LWW `(timestampMs, deviceId)`, album cycle detector, set/structural replay, tombstones.
- **Create** `pc_scanner/src/localalbum_scanner/snapshot_writer.py` — `.staging/<taskId>/` sharded NDJSON/ZIP + WebP `thumbs/` writer + atomic `manifest.current.json` swap.
- **Create** `pc_scanner/src/localalbum_scanner/lan_server.py` — unauthenticated LAN HTTP upgrade endpoints for batched images, chunked video streaming (with 120s idle TTL reaper), and `text_package.zip` download.
- **Create** `pc_scanner/src/localalbum_scanner/web_app.py` — FastAPI minimal Web console API (dirs, ignore rules, model slot config, auto-watch toggle, manual scan triggers, progress SSE/JSON).
- **Create** `pc_scanner/web/static/index.html`, `pc_scanner/web/static/app.js`, `pc_scanner/web/static/styles.css` — minimal static Web console (no gallery client).
- **Create** `pc_scanner/src/localalbum_scanner/tray.py` — `pystray` system tray service + auto-mount watch loop.
- **Create** `pc_scanner/src/localalbum_scanner/cli.py` — CLI entrypoints (`scan`, `serve`, `compact`).
- **Create** `pc_scanner/tests/{test_protocol,test_workspace_privacy,test_transport_lease,test_pipeline_and_promotion,test_video_pipeline,test_iou_and_compactor,test_lan_and_web}.py`.

### Model Spec & Scripts (`docs/`, `scripts/`)
- **Modify** `docs/MODEL_PACKAGE_SPEC.md` — document `manifest.json` v2 (`text_only_companion`, `sentencepiece`/`wordpiece`, multi-tensor `inputBindings`, `skipEnglishTranslation`, `pooling`).
- **Modify** `scripts/package_model_zip.py` — support `schemaVersion = 2`, `mode = "text_only_companion"`, SentencePiece/WordPiece validation, multi-input ONNX verification.
- **Modify** `scripts/test_package_model_zip.py` — tests for v2 `text_only_companion` pack/validate & v1 backward compatibility.

### Build, Manifest & Resources (`gradle/`, `app/`)
- **Modify** `gradle/libs.versions.toml` — add `smbj = "0.13.0"` and `androidx-documentfile` catalog entry.
- **Modify** `app/build.gradle.kts` — wire `libs.smbj` (`implementation`) and `libs.androidx.documentfile`.
- **Modify** `app/src/main/AndroidManifest.xml` — verify `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `INTERNET` (no new dangerous permissions needed; USB/SAF uses SAF URI grants).
- **Modify** `app/src/main/res/xml/file_provider_paths.xml` — add `<cache-path name="ext_share" path="ext_share/" />` for `ExternalShareCache` `FileProvider` URIs.

### Android `main` — Database & Backup (`app/src/main/java/com/renyxin/localalbum/data/`)
- **Create** `app/src/main/java/com/renyxin/localalbum/data/db/entity/PortableVolumeEntities.kt` — `LibraryVolumeEntity` (channel-specific `localReadOnly`/`safReadOnly`/`smbReadOnly`, `smbCredentialKey`), `VideoSegmentEmbeddingEntity`, `FaceClusterTagEntity`, `SyncDeviceCursorEntity`, `LanUpgradeCheckpointEntity`, `PendingPortableDeltaEntity`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEntity.kt` — add `libraryId`, `relativePath`, `mediaKey`, `isOnline`, `syncTier`, `contentFingerprint` + indices.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/entity/HomeMediaSnapshotEntity.kt` — add `libraryId`, `isOnline` + index.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEmbedding.kt` — composite PK `(filePath, spaceId)`, `mediaKey`, `syncTier`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/entity/ImportStagingEntities.kt` — `ImportEmbeddingStagingEntity` composite PK `(generation, filePath, spaceId)`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/entity/FaceEntity.kt` & `FaceClusterEntities.kt` — add `faceKey`, `clusterUuid`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/entity/UserOrganizationEntities.kt` — add `albumUuid`, `isDeleted` (`CustomAlbumEntity`); `tagUuid`, `isDeleted` (`UserTagEntity`).
- **Create** `app/src/main/java/com/renyxin/localalbum/data/db/dao/PortableVolumeDaos.kt` — `LibraryVolumeDao`, `VideoSegmentEmbeddingDao`, `FaceClusterTagDao`, `SyncDeviceCursorDao`, `LanUpgradeCheckpointDao`, `PendingPortableDeltaDao`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/dao/{MediaDao,HomeMediaSnapshotDao,FaceDao,EmbeddingDao,CustomAlbumDao,UserTagDao,FaceClusterDao,AlbumSnapshotDao}.kt` — `isOnline = 1` filters across timeline/home snapshot/directory/aggregate/trash queries, `libraryId IS NULL` in `getExpiredTrashPathsAfter` & `getPathsOutsideGeneration`, space-scoped embedding queries, UUID/tombstone queries.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/db/AppDatabase.kt` — version `37`, register 6 new entities + 6 DAOs + `MIGRATION_36_37`.
- **Generate** `app/schemas/com.renyxin.localalbum.data.db.AppDatabase/37.json` (via KSP build).
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/backup/BackupContract.kt` — add `video_segment_embeddings` & `face_cluster_tags` to `tables`; add `library_volumes`, `sync_device_cursors`, `lan_upgrade_checkpoints`, `pending_portable_deltas` to `excludedTables`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/backup/DatabaseExporter.kt` — composite `(filePath, spaceId)` keyset pagination for `embeddings.ndjson` and serialize v37 fields (`libraryId`, `relativePath`, `mediaKey`, `isOnline`, `syncTier`, `contentFingerprint`, `faceKey`, `clusterUuid`).
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/backup/DatabaseImporter.kt` — align `switchGenericStaging`, `switchFromStaging`, `clearExcludedTransientTables`, `parseMediaItems`/`parseFaces`/`parseEmbeddings`, and `publishImportedBaselineAndRequireValidation` (`isOnline = 0` for `libraryId IS NOT NULL`) with v37 tables/columns.
- **Create** `app/src/main/java/com/renyxin/localalbum/data/backup/{PortableArchiveExporter,PortableArchiveImporter}.kt` — streaming SAF/SMB scoped export, sharded NDJSON (`embeddings_001.ndjson`), non-destructive merge + path relocation.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/worker/TrashCleanupWorker.kt` — exclude external volumes from 30-day auto-purge.
- **Modify** `app/src/main/java/com/renyxin/localalbum/data/repo/MediaDeletionCoordinator.kt` — clean `video_segment_embeddings` and `lan_upgrade_checkpoints` on purge.

### Android `main` — Storage, Sync, Coil/Media3 & Shared UI (`app/src/main/java/com/renyxin/localalbum/`)
- **Create** `app/src/main/java/com/renyxin/localalbum/core/storage/MediaLocator.kt` — `ext://<libraryId>/<rel>` parser, `mediaKey` & `faceKey` hash helpers, `thumbPath` helpers.
- **Create** `app/src/main/java/com/renyxin/localalbum/core/storage/{StorageBackend,LocalStorageBackend,SafStorageBackend,SmbConnectionPool,SmbCredentialStore,SmbStorageBackend,ExternalShareCache,PortableMediaCoilFetcher,PortableSubSamplingImageSource,SeekableStorageDataSource}.kt` (`StorageBackendRegistry` in `StorageBackend.kt`; `SmbSeekableDataSource` & `SafSeekableDataSource` in `SeekableStorageDataSource.kt`).
- **Modify** `app/src/main/java/com/renyxin/localalbum/LocalAlbumApplication.kt`, `core/index/{HybridIndexer,ScanRootPolicy}.kt`, `core/model/DirectoryMediaQueryMapper.kt`, `core/exif/{ExifExtractor,AigcMetadataExtractor}.kt`, `core/image/AnalysisBitmapResolver.kt`, `core/thumbnail/ThumbnailIdentity.kt`, `core/plugin/extension/InSwapperPlugin.kt`, `data/worker/ThumbnailWorker.kt`, `data/repo/{PhysicalFileDeletion,PersistentDeletionService}.kt` — route through `MediaLocator`/`StorageBackend`/`ExternalShareCache` and fail-closed on external physical delete.
- **Create** `app/src/main/java/com/renyxin/localalbum/data/prefs/ExternalVolumePreferencesStore.kt` — dedicated DataStore for external volume configs/toggles.
- **Create** `app/src/main/java/com/renyxin/localalbum/core/portable/{VolumeMountMonitor,PortableLibraryProbe,PortableDeltaCodec,PortableSnapshotSyncEngine,ColdArchiveMigrator}.kt`.
- **Create** `app/src/main/java/com/renyxin/localalbum/core/media/VideoTimelineMarker.kt` — shared marker DTO.
- **Create** `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/TextCompanionLookup.kt` — edition-neutral lookup interface for `main`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/AppContainer.kt`, `data/repo/AlbumRepository.kt`, `ui/LocalAlbumApp.kt`, `ui/vm/{AlbumViewModel,FaceSwapViewModel}.kt`, `core/search/VectorIndex.kt`, `ui/components/{AlbumSyncStatusBanner,MediaGridCell}.kt`, `ui/screens/{PhotosTabScreen,MediaViewerScreen,SearchScreen,OptionalSearchModeState,TrashScreen}.kt`, `ui/screens/settings/{SettingsTabScreen,ScanRootsSection,BackupRestoreSection}.kt`.

### Android `full` — Tokenizers, Multi-Space RRF, Faces Tagging, Video Markers & LAN Upgrade (`app/src/full/java/com/renyxin/localalbum/`)
- **Modify** `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/{ImportedModelManifest,ZipModelSecurityValidator,ModelContractAndSmokeValidator}.kt` — v2 schema & multi-tensor validation (`main` parser stays shared, `full` executes tokenizers/companions).
- **Create** `app/src/full/java/com/renyxin/localalbum/core/plugin/tokenizer/{TextTokenizer,WordPieceTokenizer,SentencePieceTokenizer}.kt`.
- **Create** `app/src/full/java/com/renyxin/localalbum/core/plugin/modelimport/TextCompanionRegistry.kt` — max-3 `LruCache`, implements `TextCompanionLookup`, independent of `CapabilityRegistryV2`.
- **Modify** `app/src/main/java/com/renyxin/localalbum/core/search/{SemanticSearcher,HybridSearchRanker}.kt`, `app/src/main/java/com/renyxin/localalbum/core/plugin/capability/builtin/Eva02ClipProvider.kt`, `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/providers/ImportedClipSemanticProvider.kt`, & `app/src/full/java/com/renyxin/localalbum/edition/{EditionConfiguration,EditionSearchContribution,EditionUiContribution}.kt` — multi-space RRF + `VideoSegmentEmbeddingDao` Max-Pooling + `skipEnglishTranslation`.
- **Create** `app/src/full/java/com/renyxin/localalbum/core/portable/ExternalMobileFallbackScanner.kt`, `app/src/full/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClient.kt`, `app/src/full/java/com/renyxin/localalbum/data/worker/LanUpgradeWorker.kt`.
- **Modify** `app/src/full/java/com/renyxin/localalbum/core/pipeline/stages/SemanticStage.kt` — space-scoped embedding delete.
- **Modify** `app/src/full/java/com/renyxin/localalbum/ui/screens/FacesScreen.kt` — direct card/detail name tap + multi identity tags/aliases UI + `PortableMediaCoilFetcher` avatar/fallback image requests.
- **Modify** `app/src/main/java/com/renyxin/localalbum/ui/screens/MediaViewerScreen.kt` & `app/src/{full,lite}/java/com/renyxin/localalbum/edition/EditionUiContribution.kt` — render `feature_store` video timeline marker bubbles + `initialSeekMs` jump (`full`-only hook, hidden in `lite`).

### Tests (`app/src/test/`, `app/src/testFull/`, `app/src/androidTest/`)
- **Modify** `app/src/test/java/com/renyxin/localalbum/data/backup/BackupContractTest.kt` — validate v37 schema entities & BLOBs.
- **Modify** `app/src/test/java/com/renyxin/localalbum/data/backup/DatabaseImporterHardeningTest.kt` — verify multi-space `EXPORT_PAGE_SIZE = 500` boundary round-trip & pre-v37 minimal-column `insertJsonRowWithColumns` restore.
- **Create** `app/src/androidTest/java/com/renyxin/localalbum/data/db/Migration36To37Test.kt`.
- **Create** `app/src/test/java/com/renyxin/localalbum/data/db/OnlineVisibilityAndTrashExclusionDaoTest.kt`.
- **Create** `app/src/test/java/com/renyxin/localalbum/core/plugin/modelimport/ModelPackageV2ValidationTest.kt`.
- **Create** `app/src/test/java/com/renyxin/localalbum/core/storage/{MediaLocatorAndStorageBackendTest,SeekableDataSourceAndShareCacheTest}.kt`.
- **Create** `app/src/test/java/com/renyxin/localalbum/core/portable/{VolumeMountMonitorTest,PortableLibraryProbeTest,PortableDeltaSyncTest,PortableArchiveAndColdMigrationTest}.kt`.
- **Create** `app/src/testFull/java/com/renyxin/localalbum/core/plugin/tokenizer/TokenizerAndV2ImportTest.kt`.
- **Create** `app/src/testFull/java/com/renyxin/localalbum/core/search/MultiSpaceRrfAndVideoSearchTest.kt`.
- **Create** `app/src/testFull/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClientTest.kt`.
- **Create** `app/src/testFull/java/com/renyxin/localalbum/ui/screens/{FacesScreenTagEditingTest,VideoTimelineMarkersTest}.kt`.
- **Create** `app/src/test/java/com/renyxin/localalbum/e2e/harness/{FakeStorageBackend,PortableLibraryFixtures}.kt` & `app/src/testFull/java/com/renyxin/localalbum/e2e/harness/FakeLanUpgradeServer.kt`.
- **Modify** `app/src/test/java/com/renyxin/localalbum/e2e/harness/ModelImportTestFixtures.kt` — add v2 `text_only_companion` builders.
- **Create** `app/src/test/java/com/renyxin/localalbum/e2e/PortableVolumeMountAndSyncE2eTest.kt` & `app/src/testFull/java/com/renyxin/localalbum/e2e/FullPortableAiAndLanUpgradeE2eTest.kt`.

---

## Phase 1: Portable Protocol, Zero-Residue Sandbox & `MODEL_PACKAGE_SPEC` v2

### Task 1: `pc_scanner/` Scaffold & Portable Library Protocol Core (`protocol.py`)

**Files:**
- Create: `pc_scanner/pyproject.toml`
- Create: `pc_scanner/src/localalbum_scanner/__init__.py`
- Create: `pc_scanner/src/localalbum_scanner/protocol.py`
- Test: `pc_scanner/tests/test_protocol.py`

**Interfaces:**
- Consumes: Spec §4.1 (`library.json`, `scan.lease.json`, `manifest.current.json`, `deltas/*.ndjson`, `thumbs/{grid,preview,faces}/ab/cd/`, `IgnorePatternMatcher` & `.nomedia` semantics).
- Produces:
  - `compute_media_key(library_id: str, relative_path: str, file_size: int, fingerprint_head: str) -> str`
  - `compute_face_key(media_key: str, box_norm: tuple[float, float, float, float]) -> str`
  - `thumb_rel_path(kind: Literal["grid", "preview", "faces"], key: str) -> str`
  - `validate_library_root_non_nested(candidate_root: str, existing_roots: list[str]) -> None`
  - `is_ignored_rel_path(rel_path: str, ignore_dir_names: set[str], nomedia_dirs: set[str]) -> bool`
  - `LibraryMetadata`, `ScanLease`, `SnapshotManifest`, `DeltaOp` Pydantic/dataclass models.

**Exception / Boundary Handling:**
- Reject backslash or `..` traversal in `relative_path`; normalize POSIX `/` paths.
- `validate_library_root_non_nested` raises `ValueError` if `candidate_root` is an ancestor or descendant of any existing library root or already contains a `.localalbum/` in an ancestor directory.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_protocol.py`**

```python
def test_media_and_face_key_determinism_and_thumb_bucketing():
    k1 = compute_media_key("lib-1", "2026/DCIM/a.jpg", 1024, "deadbeef")
    k2 = compute_media_key("lib-1", "2026/DCIM/a.jpg", 1024, "deadbeef")
    assert k1 == k2 and len(k1) == 64
    fk = compute_face_key(k1, (0.1234, 0.2004, 0.4566, 0.8999))
    assert fk == compute_face_key(k1, (0.1231, 0.2002, 0.4569, 0.8996))
    assert thumb_rel_path("grid", k1) == f".localalbum/thumbs/grid/{k1[0:2]}/{k1[2:4]}/{k1}.webp"
    assert thumb_rel_path("faces", fk) == f".localalbum/thumbs/faces/{fk[0:2]}/{fk[2:4]}/{fk}.webp"

def test_nested_library_root_and_nomedia_rejected():
    with pytest.raises(ValueError):
        validate_library_root_non_nested("/mnt/t7/Photos/2026", ["/mnt/t7/Photos"])
    with pytest.raises(ValueError):
        validate_library_root_non_nested("/mnt/t7", ["/mnt/t7/Photos"])
    assert is_ignored_rel_path("Private/a.jpg", {".thumbnails"}, {"Private"})
    assert is_ignored_rel_path(".localalbum/thumbs/grid/a.webp", set(), set())
```

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_protocol.py -v`
Expected: FAIL (`ModuleNotFoundError: No module named 'localalbum_scanner'`).

- [ ] **Step 3: Create `pc_scanner/pyproject.toml` (D4 dependency manifest) and implement `protocol.py`**
Define `compute_media_key` (`sha256` over `libraryId\0relativePath\0fileSize\0fingerprintHead`), `compute_face_key` (quantize `(l, t, r, b)` to `round(clamp(v, 0, 1) * 1000)` before hashing with `mediaKey`), `thumb_rel_path`, `validate_library_root_non_nested`, `is_ignored_rel_path` (always skipping `.localalbum`), and JSON models for `library.json`, `scan.lease.json`, `manifest.current.json`, and `deltas/` (`opId`, `deviceId`, `timestampMs`, `opType`, `payload`).

- [ ] **Step 4: Run test to verify it passes**
Run: `python3 -m pytest pc_scanner/tests/test_protocol.py -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/pyproject.toml pc_scanner/src/localalbum_scanner/__init__.py pc_scanner/src/localalbum_scanner/protocol.py pc_scanner/tests/test_protocol.py
git commit -m "feat(pc_scanner): add portable library protocol models and deterministic key helpers"
```

---

### Task 2: `SessionWorkspace` Zero-Residue Sandbox, Startup Orphan Sweep & `PrivacyLogFilter`

**Files:**
- Create: `pc_scanner/src/localalbum_scanner/workspace.py`
- Create: `pc_scanner/src/localalbum_scanner/logging_guard.py`
- Test: `pc_scanner/tests/test_workspace_privacy.py`

**Interfaces:**
- Consumes: `tempfile.gettempdir()`, `logging.Filter`.
- Produces:
  - `class SessionWorkspace`: `__enter__() -> Path`, `__exit__(...)` (guaranteed `shutil.rmtree(..., ignore_errors=False)` on normal exit, cancel, or raised exception)
  - `sweep_orphaned_session_workspaces(base_tmp: Path | None = None) -> int`
  - `class PrivacyLogFilter(logging.Filter)`: masks/drops absolute/relative media paths, filenames, `ocrText`, `vlmSummary`, `personName`, and `deltas/` payloads.

**Exception / Boundary Handling:**
- Read-only files inside temp dirs on Windows/Linux must have write bits restored (`onerror` handler) so `rmtree` never leaves stray frames or videos behind.
- `PrivacyLogFilter` sanitizes both `record.msg` and `record.args`.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_workspace_privacy.py`**

```python
def test_session_workspace_cleans_on_success_exception_and_startup_sweep(tmp_path):
    orphan = tmp_path / "localalbum_session_deadbeef"
    (orphan / "video.mp4").parent.mkdir(parents=True)
    (orphan / "video.mp4").write_bytes(b"secret")
    assert sweep_orphaned_session_workspaces(tmp_path) == 1
    assert not orphan.exists()

    with pytest.raises(RuntimeError):
        with SessionWorkspace(base_tmp=tmp_path) as ws:
            (ws / "frame.jpg").write_bytes(b"123")
            assert ws.exists()
            raise RuntimeError("boom")
    assert list(tmp_path.glob("localalbum_session_*")) == []

def test_privacy_log_filter_redacts_paths_filenames_and_ocr():
    flt = PrivacyLogFilter()
    rec = logging.LogRecord("test", logging.INFO, "", 0, "scanning /mnt/t7/Family/img_01.jpg ocrText=Passport123", (), None)
    assert flt.filter(rec)
    msg = rec.getMessage()
    assert "/mnt/t7" not in msg and "img_01.jpg" not in msg and "Passport123" not in msg
```

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_workspace_privacy.py -v`
Expected: FAIL.

- [ ] **Step 3: Implement `workspace.py` and `logging_guard.py`**
Use `LOCALALBUM_SESSION_PREFIX = "localalbum_session_"` with `chmod` fallback in `rmtree` and regex + key-value scrubbing in `PrivacyLogFilter`.

- [ ] **Step 4: Run test to verify it passes**
Run: `python3 -m pytest pc_scanner/tests/test_workspace_privacy.py -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/src/localalbum_scanner/workspace.py pc_scanner/src/localalbum_scanner/logging_guard.py pc_scanner/tests/test_workspace_privacy.py
git commit -m "feat(pc_scanner): enforce zero-residue session workspace and privacy log filter"
```

---

### Task 3: `MODEL_PACKAGE_SPEC` v2 Spec & `scripts/package_model_zip.py` Companion Support

**Files:**
- Modify: `docs/MODEL_PACKAGE_SPEC.md:1-145`
- Modify: `scripts/package_model_zip.py` (manifest schema parser, `pack`, `validate`, ORT smoke probe)
- Test: `scripts/test_package_model_zip.py`

**Interfaces:**
- Consumes: `docs/MODEL_PACKAGE_SPEC.md` v1 contracts, `scripts/package_model_zip.py` ONNX IR `<= 10` & domain rules (`""`, `"ai.onnx"`, `"ai.onnx.ml"`), `EXTERNAL = 1` rejection.
- Produces: `manifest.json` v2 support in `package_model_zip.py`:
  - `schemaVersion`: `1 | 2` (`1` preserves strict v1 rules unchanged)
  - `mode`: `"full_dual_encoder"` (default) | `"text_only_companion"` (omits `visualModel`)
  - `tokenizerType`: `"byte_bpe"` (`vocab`+`merges`) | `"wordpiece"` (`vocabTxt` or `tokenizerJson`) | `"sentencepiece"` (`spModel` or `tokenizerJson`)
  - `maxSeqLen`, `lowercase`, `nfkcNormalize`, `skipEnglishTranslation`, `pooling` (`"eos" | "cls" | "mean" | "first_output"`), `inputBindings` (`input_ids`, optional `attention_mask`, optional `token_type_ids`, `dtype`).

**Exception / Boundary Handling:**
- Reject v1 manifests that omit `visualModel` or set `mode = "text_only_companion"`.
- Reject v2 `text_only_companion` manifests for non-`semantic` slots or with missing tokenizer assets or >3 text model inputs.

- [ ] **Step 1: Write failing tests in `scripts/test_package_model_zip.py`**
Add `test_pack_and_validate_v2_text_only_companion_sentencepiece` and `test_v2_wordpiece_multi_tensor_rejects_external_data_and_v1_missing_visual`: synthesize valid 2-input (`input_ids`, `attention_mask`) and 3-input (`+ token_type_ids`) ONNX text encoders (`ir_version=9`) + minimal `tokenizer.json` / `vocab.txt`, run `pack` + `validate`, assert `schemaVersion == 2`, `mode == "text_only_companion"`, `skipEnglishTranslation == True`, and assert v1 without `visualModel` still fails.

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest scripts/test_package_model_zip.py -k "v2" -v`
Expected: FAIL.

- [ ] **Step 3: Update `docs/MODEL_PACKAGE_SPEC.md` and `scripts/package_model_zip.py`**
Document §3.3 `manifest.json` v2 schema in `docs/MODEL_PACKAGE_SPEC.md`, and extend `package_model_zip.py` validator/CLI (`--mode`, `--tokenizer-type`, `--tokenizer-json`, `--vocab-txt`, `--sp-model`, `--skip-english-translation`, `--pooling`, `--input-bindings`) while preserving all v1 security & ONNX rules.

- [ ] **Step 4: Run full Python model packager tests**
Run: `python3 -m pytest scripts/test_package_model_zip.py -v`
Expected: PASS (all existing v1 + new v2 tests green).

- [ ] **Step 5: Commit**
```bash
git add docs/MODEL_PACKAGE_SPEC.md scripts/package_model_zip.py scripts/test_package_model_zip.py
git commit -m "feat(model-spec): add MODEL_PACKAGE_SPEC v2 text_only_companion support"
```

---

## Phase 2: Room Schema v36→v37, `BackupContract` Parity & Multi-Space Storage (D1, D6)

### Task 4: Room Entities, Composite PKs, `MIGRATION_36_37` & `BackupContract` / `DatabaseExporter` / `DatabaseImporter` v37 Parity

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/data/db/entity/PortableVolumeEntities.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEntity.kt:26-72`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/HomeMediaSnapshotEntity.kt:16-55`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/MediaEmbedding.kt:21-45`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/ImportStagingEntities.kt:12-139`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/FaceEntity.kt:25-46`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/FaceClusterEntities.kt:11-33`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/entity/UserOrganizationEntities.kt:18-90`
- Create: `app/src/main/java/com/renyxin/localalbum/data/db/dao/PortableVolumeDaos.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/EmbeddingDao.kt:45-52`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/AppDatabase.kt:74-165,1344-1396`
- Create: `app/schemas/com.renyxin.localalbum.data.db.AppDatabase/37.json` (generated by KSP)
- Modify: `app/src/main/java/com/renyxin/localalbum/data/backup/BackupContract.kt:44-84`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/backup/DatabaseExporter.kt:120-140,342-449`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/backup/DatabaseImporter.kt:204-255,347-354,525-596,743-855`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/MediaDeletionCoordinator.kt:187-233`
- Modify: `app/src/test/java/com/renyxin/localalbum/data/backup/BackupContractTest.kt:57-110`
- Modify: `app/src/test/java/com/renyxin/localalbum/data/backup/DatabaseImporterHardeningTest.kt:79-120,602-623`
- Create: `app/src/androidTest/java/com/renyxin/localalbum/data/db/Migration36To37Test.kt`

**Interfaces:**
- Consumes: `AppDatabase` v36 (`d1020e753bbbba887f52672e29aaaae3`).
- Produces:
  - `@ColumnInfo(defaultValue = ...)` annotations on all new v37 `NOT NULL` columns (matching `MediaEntity.kt:54-66` style and `MIGRATION_36_37` SQL `DEFAULT` clauses):
    - `@ColumnInfo(defaultValue = "1")` on `MediaEntity.isOnline` and `HomeMediaSnapshotEntity.isOnline`
    - `@ColumnInfo(defaultValue = "'LOCAL'")` on `MediaEntity.syncTier` and `MediaEmbedding.syncTier`
    - `@ColumnInfo(defaultValue = "''")` on `CustomAlbumEntity.albumUuid` and `UserTagEntity.tagUuid`
    - `@ColumnInfo(defaultValue = "0")` on `CustomAlbumEntity.isDeleted` and `UserTagEntity.isDeleted`
  - `LibraryVolumeEntity` (`library_volumes`: `libraryId` PK, `alias`, `transportKind`, `localRootPath`, `safTreeUri`, `smbHost`, `smbPort`, `smbShare`, `smbSubdir`, `smbUsername`, `smbCredentialKey`, `localReadOnly`, `safReadOnly`, `smbReadOnly`, `isOnline`, `lastSnapshotVersion`, `lastPatchesDigest`, `lastDeltasDigest`, `lastLocalFlushMs`, `clearThumbsOnDisconnect`, `lastMountedAtMs`; helper `isReadOnlyFor(kind)` plus runtime `StorageBackend.isWritable` authoritative check).
  - `VideoSegmentEmbeddingEntity` (`video_segment_embeddings`: `primaryKeys = ["filePath", "spaceId", "segmentIndex"]`, `startMs`, `endMs`, `embeddingBlob`, `dimension`, `codecId`, `formatVersion`, `modelVersion`, `syncTier`).
  - `FaceClusterTagEntity` (`face_cluster_tags`: `primaryKeys = ["clusterUuid", "normalizedTag"]`, `tagName`, `createdAtMs`, `updatedAtMs`, `isDeleted`).
  - `SyncDeviceCursorEntity` (`sync_device_cursors`: `primaryKeys = ["libraryId", "deviceId"]`, `lastByteOffset`, `lastOpId`, `updatedAtMs`).
  - `LanUpgradeCheckpointEntity` (`lan_upgrade_checkpoints`: `filePath` PK, `sessionId`, `mediaType`, `stageMask`, `status`, `updatedAtMs`).
  - `PendingPortableDeltaEntity` (`pending_portable_deltas`: `id` autoGenerate PK, `libraryId`, `opId`, `opType`, `payloadJson`, `createdAtMs` + unique index on `(libraryId, opId)`).
  - `EmbeddingDao.getPagedAfterComposite(afterPath: String?, afterSpaceId: String?, limit: Int)`: `@Query("SELECT * FROM media_embeddings WHERE (:afterPath IS NULL OR filePath > :afterPath OR (filePath = :afterPath AND spaceId > :afterSpaceId)) ORDER BY filePath ASC, spaceId ASC LIMIT :limit")`.
  - `DatabaseExporter` (`DatabaseExporter.kt:120-140,342-449`):
    - `exportToZip` (`:127-129`) paginates `embeddings.ndjson` via composite `(filePath, spaceId)` cursor (`Pair<String, String>?`, `cursorOf = { it.filePath to it.spaceId }`, calling `embeddingDao?.getPagedAfterComposite(cursor?.first, cursor?.second, EXPORT_PAGE_SIZE)`) so multi-space embeddings spanning `EXPORT_PAGE_SIZE = 500` boundaries are never truncated.
    - `mediaItemsToJsonArray` (`:342-385`) serializes `libraryId`, `relativePath`, `mediaKey`, `isOnline`, `syncTier`, `contentFingerprint`; `facesToJsonArray` (`:390-408`) serializes `faceKey`, `clusterUuid`; `embeddingsToJsonArray` (`:413-449`) serializes `mediaKey`, `syncTier`.
  - `AppDatabase.MIGRATION_36_37` (exposed `@VisibleForTesting` or internal for `Migration36To37Test`, registered in `getDatabase()`).
  - `MediaDeletionCoordinator.purgePrepared`: also deletes matching rows from `video_segment_embeddings` and `lan_upgrade_checkpoints`.

**Exception / Boundary Handling:**
- `MIGRATION_36_37` MUST use identical SQL `DEFAULT` clauses matching `@ColumnInfo(defaultValue = ...)` (`ALTER TABLE media_items ADD COLUMN isOnline INTEGER NOT NULL DEFAULT 1`, `ALTER TABLE media_items ADD COLUMN syncTier TEXT NOT NULL DEFAULT 'LOCAL'`, `ALTER TABLE home_media_snapshot ADD COLUMN isOnline INTEGER NOT NULL DEFAULT 1`, `ALTER TABLE custom_albums ADD COLUMN albumUuid TEXT NOT NULL DEFAULT ''`, `ALTER TABLE custom_albums ADD COLUMN isDeleted INTEGER NOT NULL DEFAULT 0`, `ALTER TABLE user_tags ADD COLUMN tagUuid TEXT NOT NULL DEFAULT ''`, `ALTER TABLE user_tags ADD COLUMN isDeleted INTEGER NOT NULL DEFAULT 0`, and `media_embeddings_v37` rebuilt `CREATE TABLE` DDL declaring `syncTier TEXT NOT NULL DEFAULT 'LOCAL'`), backfill `spaceId = 'semantic:legacy:v24'` when rebuilding `media_embeddings` and `import_embedding_staging` where `spaceId` is NULL/empty, and backfill `albumUuid = 'alb-' || albumId`, `tagUuid = 'tag-' || tagId`, and `clusterUuid = 'clu-' || clusterId` on both `face_cluster_meta` and `faces` (where NULL/empty). This guarantees `MigrationTestHelper` validates `37.json` cleanly and `DatabaseImporter.insertJsonRowWithColumns` restores pre-v37 minimal-column v3 backup rows without `SQLiteConstraintException`.
- Every new table and BLOB column (`video_segment_embeddings.embeddingBlob`) must appear in `BackupContract` (`tables` or `excludedTables`) so `BackupContractTest` passes with zero overlap/missing entries.
- `DatabaseImporter`:
  - `switchGenericStaging` (`DatabaseImporter.kt:209-214`) and `switchFromStaging` (`530-535`) MUST include `"video_segment_embeddings"` and `"face_cluster_tags"` in the pre-restore DELETE table list.
  - `clearExcludedTransientTables` (`347-354`) MUST clear `"library_volumes"`, `"sync_device_cursors"`, `"lan_upgrade_checkpoints"`, and `"pending_portable_deltas"`.
  - `parseMediaItems` (`743-796`), `parseFaces` (`798-820`), `parseEmbeddings` (`822-855`), `ImportStagingEntities.kt` (`toImportStaging`), and `switchFromStaging` (`536-538`) MUST parse and propagate `libraryId`, `relativePath`, `mediaKey`, `isOnline` (`optBoolean("isOnline", true)`), `syncTier` (`optString("syncTier", "LOCAL")`), `contentFingerprint`, `faceKey`, `clusterUuid`, and `COALESCE(NULLIF(spaceId, ''), 'semantic:legacy:v24')`.
  - `publishImportedBaselineAndRequireValidation` (`567-596`) MUST run `UPDATE media_items SET isOnline = 0 WHERE libraryId IS NOT NULL` (because `library_volumes` is excluded on blank-phone v3 restore so external volumes are disconnected until re-mounted), project `(libraryId, isOnline)` into `home_media_snapshot`, and filter `WHERE isTrashed = 0 AND isOnline = 1`.

- [ ] **Step 1: Write failing `BackupContractTest` (targeting `37.json`), `DatabaseImporterHardeningTest` v37 cases, and `Migration36To37Test`**
In `BackupContractTest.kt`, update `loadSchemaV37Json()` (`37.json`) and assert `video_segment_embeddings` (`embeddingBlob`) and `face_cluster_tags` are in `BackupContract.tables`, and `library_volumes`, `sync_device_cursors`, `lan_upgrade_checkpoints`, `pending_portable_deltas` are in `BackupContract.excludedTables`.
In `DatabaseImporterHardeningTest.kt`, add:
  1. `v3ZipRoundTrip_multiSpaceEmbeddingsStraddlingExportPageBoundary_preservesAllSpacesAndV37Fields`: seed >500 `media_embeddings` rows across 2 `spaceId`s (`"semantic:builtin:eva02"`, `"imported:semantic:siglip2_base"`) where the 500th and 501st rows share the same `filePath` (straddling `EXPORT_PAGE_SIZE = 500`), plus media/face v37 fields (`libraryId`, `relativePath`, `mediaKey`, `syncTier`, `contentFingerprint`, `faceKey`, `clusterUuid`), export via `DatabaseExporter.exportToFile(zip)` and restore via `DatabaseImporter.importFromFile(zip)`, asserting 100% of rows across both spaces and all v37 fields survive without truncation.
  2. `insertJsonRowWithColumns_preV37MinimalBackupRows_succeedWithoutNotNullConstraintFailures`: invoke `insertJsonRowWithColumns` with minimal pre-v37 JSON rows omitting `isOnline`, `syncTier`, `albumUuid`, `isDeleted`, `tagUuid` for `media_items`, `media_embeddings`, `custom_albums`, and `user_tags`, asserting zero `SQLiteConstraintException` and expected SQLite defaults (`isOnline = 1`, `syncTier = 'LOCAL'`, `isDeleted = 0`).
In `Migration36To37Test.kt`, seed v36 rows (`media_items`, `media_embeddings` with empty `spaceId`, `custom_albums`, `user_tags`, `faces`, `face_cluster_meta`) via `MigrationTestHelper.createDatabase(dbName, 36)` and call `runMigrationsAndValidate(dbName, 37, true, AppDatabase.MIGRATION_36_37)`, asserting all v36 rows survive with `isOnline == 1`, `spaceId == "semantic:legacy:v24"`, non-empty `albumUuid`/`tagUuid`/`clusterUuid` (`"clu-..."` on both `faces` and `face_cluster_meta`), and all 6 new tables exist.

- [ ] **Step 2: Run unit tests to verify they fail**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.data.backup.BackupContractTest" --tests "com.renyxin.localalbum.data.backup.DatabaseImporterHardeningTest"`
Expected: FAIL (`37.json` missing / contract & composite cursor mismatch).

- [ ] **Step 3: Implement Room v37 entities (`@ColumnInfo(defaultValue = ...)`), `PortableVolumeDaos.kt`, `EmbeddingDao.getPagedAfterComposite`, `MIGRATION_36_37`, `BackupContract.kt`, `DatabaseExporter.kt`, `DatabaseImporter.kt`, `MediaDeletionCoordinator.kt`, and compile KSP to generate `37.json`**
Ensure `AppDatabase.kt` includes all 6 new entities and DAOs, bumps `version = 37`, and adds `MIGRATION_36_37` to `getDatabase()`. Check `git diff --exit-code` rule by committing `37.json` alongside code changes.

- [ ] **Step 4: Run `BackupContractTest`, `DatabaseImporterHardeningTest`, and compile `androidTest` for both flavors**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.data.backup.BackupContractTest" --tests "com.renyxin.localalbum.data.backup.DatabaseImporterHardeningTest" :app:compileFullDebugAndroidTestKotlin :app:compileLiteDebugAndroidTestKotlin`
Expected: PASS (`37.json` exported and validated).

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/data/db/ app/src/main/java/com/renyxin/localalbum/data/backup/ app/src/main/java/com/renyxin/localalbum/data/repo/MediaDeletionCoordinator.kt app/schemas/ app/src/test/java/com/renyxin/localalbum/data/backup/BackupContractTest.kt app/src/test/java/com/renyxin/localalbum/data/backup/DatabaseImporterHardeningTest.kt app/src/androidTest/java/com/renyxin/localalbum/data/db/Migration36To37Test.kt
git commit -m "feat(db): migrate Room schema v36 to v37 for portable volumes, multi-space vectors, and sync"
```

---

### Task 5: Online-Only DAO Filtering, `HomeMediaSnapshotDao` / `DirectoryMediaQueryMapper` / `HybridIndexer` Isolation & Space-Scoped Vector DAOs

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/MediaDao.kt:52-485,645-885`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/HomeMediaSnapshotDao.kt:12-133`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/model/DirectoryMediaQueryMapper.kt:27-35`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/AlbumSnapshotDao.kt:12-75`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/index/HybridIndexer.kt:1443-1466`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/FaceDao.kt:17-306`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/CustomAlbumDao.kt:14-143`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/UserTagDao.kt:12-142`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/FaceClusterDao.kt:67-87,116-162`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/EmbeddingDao.kt:20-114`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/worker/TrashCleanupWorker.kt:16-55`
- Modify: `app/src/full/java/com/renyxin/localalbum/core/pipeline/stages/SemanticStage.kt:197-206`
- Test: `app/src/test/java/com/renyxin/localalbum/data/db/OnlineVisibilityAndTrashExclusionDaoTest.kt`

**Interfaces:**
- Consumes: v37 `media_items.isOnline`, `media_items.libraryId`, `home_media_snapshot.{libraryId,isOnline}`, `media_embeddings(filePath, spaceId)`, `custom_albums.isDeleted`, `user_tags.isDeleted`.
- Produces:
  - `HomeMediaSnapshotDao`: `pagingSource()` and `count()` filter `WHERE isOnline = 1`; `insertCanonicalProjection(generation)` (`:38-64`) and `restoreFromCanonical(paths)` (`:87-115`) project `libraryId, isOnline` and filter `WHERE media.isTrashed = 0 AND media.isOnline = 1`.
  - `DirectoryMediaQueryMapper.where(query)` (`:27-35`): adds `"isOnline = 1"` so folder browsing excludes offline external files.
  - `MediaDao`:
    - Paging & offsets: `pagingSource`, `searchPagingSource`, `filteredSearchPagingSource`, `searchTopPathsByFts`, `trashPagingSource` (`WHERE isTrashed = 1 AND isOnline = 1`), `faceClusterPagingSource`, `timelineOffset`, `favoritesOffset`, `faceClusterOffset`, `searchOffset`, `filteredSearchOffset`, `favoritesPagingSource` all filter `isOnline = 1`.
    - Aggregates, directory tree & recommendations: `getMonthBuckets`, `observeMediaDomainCounts`, `observeAigcCount`, `getDistinctModels`, `getDistinctAigcModels`, `getTotalCountFlow`, `getFavoriteCountFlow`, `getTrashedCount`, `getTrashedCountFlow`, `getTrashedPathsAfter`, `getDirectorySummaries`, `getDirectorySummariesForPaths`, `getRecommendationPageAfter`, `getRecommendationCandidatesForDirectories`, `getCount`, `getFavoriteCount`, `getMissingThumbnails`, `getMissingThumbnailsAfter` all filter `isOnline = 1` (ensuring `AlbumSnapshotDao` / `rebuildTreeFromDirectorySummaries` only project online directories).
    - Local-only orphan & trash cleanup guards: `getPathsOutsideGeneration(generation, limit)` (`MediaDao.kt:479-480`) strictly adds `AND libraryId IS NULL` so `HybridIndexer.kt:1444-1465` reconciliation NEVER passes external rows to `MediaDeletionCoordinator.purge(orphaned)`; `getExpiredTrashPathsAfter(before, afterPath, limit)` (`MediaDao.kt:441-442`) strictly adds `AND libraryId IS NULL`.
    - `setVolumeOnlineState(libraryId: String, online: Boolean)`: atomically updates `media_items.isOnline` and `home_media_snapshot.isOnline` for `libraryId`.
  - `CustomAlbumDao`: `observeVisibleAlbums()` / `observeDirectStats()` / `observeSubtreeCounts()` filter `isDeleted = 0` and exclude albums whose only members are `isOnline = 0` (`EXISTS` online/local member OR empty local album created without external-only offline members).
  - `FaceClusterDao` (`FaceClusterDao.kt:67-87,116-162`): `setPersonName` (`:117-136`), `setClusterStatus` (`:139-161`), and `upsertMetaWithClusterUuid` / `ensureClusterUuid(clusterId)` deterministically initialize/persist `clusterUuid = "clu-$clusterId"` whenever creating or updating a `FaceClusterMetaEntity` row lacking one (including backfilling `clusterUuid = 'clu-' || clusterId` when `NULL`/`''`), so `FaceClusterTagEntity(clusterUuid, normalizedTag)` never keys on `null`.
  - `EmbeddingDao`: `getByFilePathInSpace(filePath, spaceId)`, `getPagedAfterComposite(afterPath, afterSpaceId, limit)` (`ORDER BY filePath ASC, spaceId ASC`), `getPagedAfterInSpace(spaceId, afterPath, limit)`, `deleteByFilePathsInSpace(filePaths, spaceId)`, `getMissingEmbeddingsInSpace(spaceId, limit)`, `getDistinctSpaces(): List<String>`.
  - `SemanticStage`: deletes only within `space.spaceId` (`deleteByFilePathsInSpace`) instead of wiping other spaces.

**Exception / Boundary Handling:**
- Keep `mediaDao.deleteByPaths` restricted to `MediaDeletionCoordinator.kt`, `DatabaseImporter.kt`, `MediaDao.kt` (`MediaDeletionArchitectureTest`).
- Keep `@Deprecated getAllForLegacyExport` confined to `DatabaseExporter.kt` (`BoundedDataAccessArchitectureTest`).

- [ ] **Step 1: Write failing tests in `OnlineVisibilityAndTrashExclusionDaoTest.kt`**
Verify via Robolectric in-memory Room DB:
1. `offlineVolumeItems_hiddenFromTimelineHomeSnapshotDirectoriesAggregatesTrashAndAlbums_withoutPurge`: seed local + external (`libraryId = "lib-t7"`) items (normal + trashed) + external-only custom album + mixed custom album; publish `homeMediaSnapshotDao.replaceFromCanonical(1L)`; call `setVolumeOnlineState("lib-t7", false)`; assert `HomeMediaSnapshotDao.pagingSource()`, `DirectoryMediaQueryMapper`, `MediaDao.getDirectorySummaries()`, `getMonthBuckets()`, `observeMediaDomainCounts()`, `getTotalCountFlow()`, `trashPagingSource()`, `getTrashedCountFlow()`, `getTrashedPathsAfter()`, and face-cluster counts show ONLY local items, external-only album is hidden while mixed album shows only local item, and canonical `media_items` rows for `"lib-t7"` remain intact.
2. `getPathsOutsideGeneration_neverReturnsExternalLibraryRows`: seed local + external (`libraryId = "lib-t7"`) items with `scanGeneration = 1L`; call `getPathsOutsideGeneration(generation = 2L, limit = 100)`; assert ONLY local path is returned.
3. `trashCleanup_strictlyExcludesExternalItemsOlderThan30Days`: seed trashed local & trashed external (`libraryId = "lib-t7"`) items with `deletedAtMs = 1L`; call `getExpiredTrashPathsAfter(before = 1_000_000_000L, ...)`; assert ONLY local item is returned.
4. `databaseImporter_v3RestoreForcesExternalMediaOffline`: invoke `DatabaseImporter.publishImportedBaselineAndRequireValidation` with local + `libraryId = "lib-t7"` rows; assert restored external `media_items` have `isOnline == false` and `home_media_snapshot` contains ONLY local rows.
5. `embeddingDao_retainsMultipleSpacesPerFilePath_andCompositeCursorPaginatesAcrossPageBoundary`: insert `spaceA` and `spaceB` for same `filePath` (plus >1 space straddling page boundary), verify `getPagedAfterComposite` yields all rows without skipping same-`filePath` second space, delete `spaceA`, assert `spaceB` survives.
6. `faceClusterDao_setPersonNameAndStatusInitializeClusterUuid`: call `setPersonName(clusterId, "Alice")` and `setClusterStatus(clusterId, STATUS_HIDDEN)` on a cluster with no prior `face_cluster_meta` row; assert `clusterUuid == "clu-$clusterId"` is persisted immediately.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.data.db.OnlineVisibilityAndTrashExclusionDaoTest"`
Expected: FAIL.

- [ ] **Step 3: Update `MediaDao`, `HomeMediaSnapshotDao`, `DirectoryMediaQueryMapper`, `AlbumSnapshotDao`, `HybridIndexer`, `FaceDao`, `CustomAlbumDao`, `UserTagDao`, `EmbeddingDao`, `SemanticStage`, `TrashCleanupWorker`**
Also ensure `MediaDao.syncFtsRowsFromMainTable` includes `face_cluster_tags` for `clusterUuid` when building `media_items_fts`.

- [ ] **Step 4: Run DAO tests + `MediaDeletionArchitectureTest` + `BoundedDataAccessArchitectureTest`**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.data.db.OnlineVisibilityAndTrashExclusionDaoTest" --tests "com.renyxin.localalbum.data.repo.MediaDeletionArchitectureTest" --tests "com.renyxin.localalbum.architecture.BoundedDataAccessArchitectureTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/data/db/dao/ app/src/main/java/com/renyxin/localalbum/core/model/DirectoryMediaQueryMapper.kt app/src/main/java/com/renyxin/localalbum/core/index/HybridIndexer.kt app/src/main/java/com/renyxin/localalbum/data/worker/TrashCleanupWorker.kt app/src/full/java/com/renyxin/localalbum/core/pipeline/stages/SemanticStage.kt app/src/test/java/com/renyxin/localalbum/data/db/OnlineVisibilityAndTrashExclusionDaoTest.kt
git commit -m "feat(dao): enforce isOnline filtering, external orphan/trash exclusion, and multi-space embedding isolation"
```

---

## Phase 3: `MODEL_PACKAGE_SPEC` v2 Import, Pure-Kotlin Tokenizers & Multi-Space RRF Search (D3)

### Task 6: `MODEL_PACKAGE_SPEC` v2 Android Manifest Parser, Security Validator & Multi-Tensor Smoke Validator

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/ImportedModelManifest.kt:19-53,168-480`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/ZipModelSecurityValidator.kt:53-61,200-230`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/ModelContractAndSmokeValidator.kt:67-265`
- Modify: `app/src/test/java/com/renyxin/localalbum/e2e/harness/ModelImportTestFixtures.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/plugin/modelimport/ModelPackageV2ValidationTest.kt`

**Interfaces:**
- Consumes: `ModelRuntimeVerifier.verifyOnnx(modelFile: File, timeoutMs: Long, planInputs: (inputs: List<ProbedTensor>, outputs: List<ProbedTensor>) -> Map<String, DummyInputSpec>, validateOutputs: (outputs: List<ProbedOutput>) -> Unit)` (`ModelRuntimeVerifier.kt:101-106`).
- Produces:
  - `SemanticClipContract`: add `mode: String = ModelImportSpec.MODE_FULL_DUAL_ENCODER`, `tokenizerType: String = ModelImportSpec.TOKENIZER_BYTE_BPE`, `maxSeqLen: Int = contextLength`, `lowercase: Boolean = true`, `nfkcNormalize: Boolean = false`, `skipEnglishTranslation: Boolean = false`, `pooling: String = "eos"`, `inputBindings: SemanticInputBindings = SemanticInputBindings()` (`inputIdsName`, `attentionMaskName?`, `tokenTypeIdsName?`, `dtype`).
  - `ModelImportSpec`: `SUPPORTED_SCHEMA_VERSIONS = setOf(1, 2)`, `MODE_FULL_DUAL_ENCODER = "full_dual_encoder"`, `MODE_TEXT_ONLY_COMPANION = "text_only_companion"`, `TOKENIZER_BYTE_BPE = "byte_bpe"`, `TOKENIZER_SENTENCEPIECE = "sentencepiece"`, `TOKENIZER_WORDPIECE = "wordpiece"`.
  - `ZipModelSecurityValidator.TEXT_ASSET_KEYS`: add `"tokenizerJson"`, `"vocabTxt"`, `"spModel"` (validate UTF-8 for `tokenizerJson`/`vocabTxt`, and non-empty Protobuf `ModelProto` header check for `.model` up to `32 MiB`).

**Exception / Boundary Handling:**
- Reject `schemaVersion == 1` if `mode == "text_only_companion"` or `visualModel` is missing.
- Reject `textModel` having 0 or >3 non-initializer inputs, or missing declared `inputIdsName`/`attentionMaskName`/`tokenTypeIdsName`.
- **Flavor isolation**: `ModelContractAndSmokeValidator.kt` (in `main`) MUST validate v2 manifest fields, tokenizer asset UTF-8/JSON/Protobuf header syntax, and dummy `0L`/`1L` tensor shapes via `ModelRuntimeVerifier.verifyOnnx(modelFile, smokeTimeoutMs, planInputs, validateOutputs)` **without** importing `full`-only `WordPieceTokenizer` / `SentencePieceTokenizer` classes (preserving `ModelFlavorIsolationE2eTest` & `lite` compilation).

- [ ] **Step 1: Write failing tests in `ModelPackageV2ValidationTest.kt` (using `ModelImportTestFixtures` v2 builders)**
Test valid v2 `text_only_companion` (`wordpiece` with `input_ids + attention_mask + token_type_ids`, `sentencepiece` with `input_ids + attention_mask`), v1 strict backward compatibility, and rejection of v1 missing `visualModel` or >3 input tensors.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.plugin.modelimport.ModelPackageV2ValidationTest"`
Expected: FAIL.

- [ ] **Step 3: Implement v2 contract, security validator extensions, and multi-tensor smoke validation**

- [ ] **Step 4: Run `ModelPackageV2ValidationTest` and existing `ModelFlavorIsolationE2eTest`**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.plugin.modelimport.ModelPackageV2ValidationTest" --tests "com.renyxin.localalbum.e2e.ModelFlavorIsolationE2eTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/ app/src/test/java/com/renyxin/localalbum/e2e/harness/ModelImportTestFixtures.kt app/src/test/java/com/renyxin/localalbum/core/plugin/modelimport/ModelPackageV2ValidationTest.kt
git commit -m "feat(model-import): support MODEL_PACKAGE_SPEC v2 text_only_companion and multi-tensor inputs"
```

---

### Task 7: Pure-Kotlin `WordPieceTokenizer`, `SentencePieceTokenizer`, `TextCompanionRegistry` & `LruCache` (`full`-Only)

**Files:**
- Create: `app/src/full/java/com/renyxin/localalbum/core/plugin/tokenizer/TextTokenizer.kt`
- Create: `app/src/full/java/com/renyxin/localalbum/core/plugin/tokenizer/WordPieceTokenizer.kt`
- Create: `app/src/full/java/com/renyxin/localalbum/core/plugin/tokenizer/SentencePieceTokenizer.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/TextCompanionLookup.kt`
- Create: `app/src/full/java/com/renyxin/localalbum/core/plugin/modelimport/TextCompanionRegistry.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/AppContainer.kt:181-290,980-1081` (inject optional Full-only `TextCompanionLookup` from `EditionConfiguration` and evict in `onTrimMemory`)
- Modify: `app/src/full/java/com/renyxin/localalbum/edition/EditionConfiguration.kt`
- Modify: `app/src/lite/java/com/renyxin/localalbum/edition/EditionConfiguration.kt`
- Test: `app/src/testFull/java/com/renyxin/localalbum/core/plugin/tokenizer/TokenizerAndV2ImportTest.kt`

**Interfaces:**
- Consumes: `ImportedModelManifest`, `ZipModelSecurityValidator`, `NativeAiRuntime.ensureNativePrerequisite()`, `OnnxOptimizationCache`.
- Produces:
  - `interface TextTokenizer { fun encode(text: String, maxSeqLen: Int): EncodedTokens }` (`data class EncodedTokens(val inputIds: LongArray, val attentionMask: LongArray, val tokenTypeIds: LongArray)`)
  - `interface TextCompanionLookup` (`main`: `fun activeCompanionSpaces(): List<TextCompanionSpaceInfo>`, `suspend fun embedQuery(spaceId: String, query: String): FloatArray?`, `fun trimMemory(level: Int)` — `lite` binds no-op empty instance)
  - `class WordPieceTokenizer` (reads `vocab.txt` or `tokenizer.json`, greedy longest-match `##` subwords, `[CLS]`/`[SEP]` wrapping, `maxSeqLen` pad/truncate)
  - `class SentencePieceTokenizer` (reads `tokenizer.json` Unigram/BPE or `.model` Protobuf `ModelProto.pieces` wire format, `Normalizer.Form.NFKC`, `▁` (`\u2581`) boundary, Viterbi Unigram DP / BPE merge scoring, `BOS`/`EOS`/`PAD`)
  - `class TextCompanionRegistry : TextCompanionLookup` (`LruCache<String, LoadedTextCompanion>(3)`: loads `text_package.zip` into `filesDir/models/<spaceId>/`, runs multi-tensor `OrtSession`, applies `pooling` + `l2Normalize`, NEVER registers into `CapabilityRegistryV2` `"semantic"` slot).

**Exception / Boundary Handling:**
- Keep all tokenizer & companion implementation classes strictly in `app/src/full/java/` (shared interface `TextCompanionLookup` in `main` returns empty/null in `lite`).
- Call `NativeAiRuntime.ensureNativePrerequisite()` before `OrtEnvironment`/`OrtSession` construction (`NativeRuntimeArchitectureTest`).
- Evict `LruCache` entries and close `OrtSession` on `onTrimMemory(level)` when `level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE`.

- [ ] **Step 1: Write failing tests in `TokenizerAndV2ImportTest.kt`**
Test:
1. `wordPieceTokenizer_handlesCjkPunctuationAndSubwords` (`vocab.txt` + `tokenizer.json`).
2. `sentencePieceTokenizer_normalizesNfkcAndScoresUnigramPieces` (synthetic Protobuf `.model` + `tokenizer.json`).
3. `textCompanionRegistry_cachesMaxThreeSpacesAndLeavesBuiltinEva02SlotUntouched`: register 4 companion spaces, assert LRU evicts oldest, and assert `capabilityRegistry.activeProvider("semantic")` remains `builtin:eva02_clip`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.plugin.tokenizer.TokenizerAndV2ImportTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `TextTokenizer`, `WordPieceTokenizer`, `SentencePieceTokenizer`, `TextCompanionLookup`, `TextCompanionRegistry`, and wire into `EditionConfiguration` + `AppContainer`**

- [ ] **Step 4: Run tests across `full` and `lite` including `NativeRuntimeArchitectureTest` and `EditionConfigurationContractTest`**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.plugin.tokenizer.TokenizerAndV2ImportTest" && ./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.architecture.NativeRuntimeArchitectureTest" --tests "com.renyxin.localalbum.edition.EditionConfigurationContractTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/full/java/ app/src/lite/java/ app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/TextCompanionLookup.kt app/src/main/java/com/renyxin/localalbum/AppContainer.kt app/src/testFull/java/com/renyxin/localalbum/core/plugin/tokenizer/TokenizerAndV2ImportTest.kt
git commit -m "feat(ai-full): add pure-Kotlin WordPiece/SentencePiece tokenizers and LRU TextCompanionRegistry"
```

---

### Task 8: Multi-Space `SemanticSearcher`, Video Max-Pooling, `CompactQuantizedVectorIndex` Keyed-by-Space & `HybridSearchRanker` RRF

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/core/search/VectorIndex.kt:14-320`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/search/SemanticSearcher.kt:30-294`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/search/HybridSearchRanker.kt:12-77`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/plugin/capability/builtin/Eva02ClipProvider.kt:438-469`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/plugin/modelimport/providers/ImportedClipSemanticProvider.kt:154-188`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt:142-145,1509-1585`
- Test: `app/src/testFull/java/com/renyxin/localalbum/core/search/MultiSpaceRrfAndVideoSearchTest.kt`

**Interfaces:**
- Consumes: `EmbeddingDao`, `VideoSegmentEmbeddingDao`, `TextCompanionLookup`, `BilingualQueryBridge`.
- Produces:
  - `CompactQuantizedVectorIndex`: replace single `CachedSpaceMatrix` per `EmbeddingDao` with `WeakHashMap<EmbeddingDao, LruCache<String, CachedSpaceMatrix>>` (max 3 cached spaces per DAO, total cap bounded) so Space A and Space B do not evict each other mid-query.
  - `VideoSegmentEmbeddingDao.getPagedAfterInSpace(spaceId, afterPath, afterSegment, limit)` + `ExactPagedVectorIndex` / `CompactQuantizedVectorIndex` video Max-Pooling: aggregates segment cosine similarities by `max(similarity)` per `filePath`, filtering `media_items.isOnline = 1`, and records the winning segment's `startMs` (`bestSegmentStartMs`).
  - `SemanticSearcher.searchMultiSpace(query, activeSpaces, topK, minSimilarity)`: encodes query per space (honoring `skipEnglishTranslation = true` to bypass `BilingualQueryBridge.toClipPrompt`), returns `Map<String, List<SearchResult>>` (each space Top-K, carrying optional `matchedTimestampMs`).
  - `HybridSearchRanker.fuseMultiSpace(semanticLists: List<List<Pair<String, Float>>>, keywordPaths: List<String>, k: Int = 60, ...)`: fuses per-space Top-K lists + FTS4 via RRF (`semanticWeight / (k + rank + 1)` summed across lists), keeping `SearchResult` / `RankedHit` contracts unchanged and propagating `bestTimestampMs` into `SemanticSearchResult.initialSeekMs`.

**Exception / Boundary Handling:**
- Never compare raw cosine scores across two different `spaceId`s directly; only combine rank positions via RRF.
- Offline external media (`isOnline = 0`) must be excluded from both image and video-segment vector search results.

- [ ] **Step 1: Write failing tests in `MultiSpaceRrfAndVideoSearchTest.kt`**
Verify:
1. `multiSpaceRrf_fusesEva02AndSiglip2WithoutCrossSpaceCacheThrash` (two items ranked #1 in different spaces with incompatible raw cosine ranges `[0.18]` vs `[0.82]` fuse cleanly via RRF).
2. `videoSegmentMaxPooling_returnsHighestSegmentSimilarityPerVideoAndExcludesOffline` (video with 3 segments `[0.05, 0.72, 0.12]` yields `0.72`, paginates cleanly across `pageSize=2`, disappears when `isOnline=0`).
3. `skipEnglishTranslation_bypassesBilingualQueryBridgeForMultilingualEncoder` (verify Chinese query passes verbatim when `skipEnglishTranslation = true`).

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.search.MultiSpaceRrfAndVideoSearchTest"`
Expected: FAIL.

- [ ] **Step 3: Implement multi-space cache map, video Max-Pooling, RRF multi-list fusion, and `skipEnglishTranslation` gating**

- [ ] **Step 4: Run tests + `ModelFlavorIsolationE2eTest` + `EditionConfigurationContractTest`**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.search.MultiSpaceRrfAndVideoSearchTest" && ./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.ModelFlavorIsolationE2eTest" --tests "com.renyxin.localalbum.edition.EditionConfigurationContractTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/core/search/ app/src/main/java/com/renyxin/localalbum/core/plugin/ app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt app/src/testFull/java/com/renyxin/localalbum/core/search/MultiSpaceRrfAndVideoSearchTest.kt
git commit -m "feat(search): implement multi-space RRF fusion, video segment max-pooling, and translation skip"
```

---

## Phase 4: PC Dedicated Scanner, Video Deep AI, IoU Inheritance & LAN Upgrade Server (D4)

### Task 9: `pc_scanner/` Transport (USB + SMB), Lease Locking, Atomic Snapshot Writer & Compactor Core

**Files:**
- Create: `pc_scanner/src/localalbum_scanner/transport.py`
- Create: `pc_scanner/src/localalbum_scanner/lease.py`
- Create: `pc_scanner/src/localalbum_scanner/snapshot_writer.py`
- Create: `pc_scanner/src/localalbum_scanner/compactor.py`
- Test: `pc_scanner/tests/test_transport_lease.py`

**Interfaces:**
- Consumes: `protocol.py`, `workspace.py`.
- Produces:
  - `StorageTransport` ABC (`list_rel_files`, `read_bytes`, `stream_to_file`, `write_bytes_atomic`, `rename_atomic`, `makedirs`, `exists`, `stat`) implemented by `LocalFsTransport` and `SmbTransport` (`smbprotocol` / `smbclient`).
  - `LeaseManager.acquire(mode, owner_id, owner_name) -> ScanLease`, `heartbeat()`, `release()`.
  - `SnapshotWriter.publish_atomic(task_id, shards, thumbs, text_packages)` (writes `.staging/<task_id>/`, moves to `snapshots/v_<ts>_<seq>/`, verifies SHA-256 checksums, atomically swaps `snapshots/manifest.current.json`).
  - `Compactor.load_and_compact(transport, base_snapshot)` (merges `patches/*.zip` in `createdAtMs` order + replays `deltas/*.ndjson` with LWW `(timestampMs, deviceId)`, album hierarchy cycle detection, tombstones, and set/structural replay; removes compacted `patches/` + old `deltas/` ONLY after new `manifest.current.json` swap succeeds).

**Exception / Boundary Handling:**
- Refuse `LeaseManager.acquire` if an active non-expired lease exists from another `ownerDeviceId`; reclaim only when `now_ms > leaseExpiresAtMs`.
- On any exception before `manifest.current.json` swap, delete `.staging/<task_id>/` and never touch `patches/` or `deltas/`.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_transport_lease.py`**
Test:
1. `lease_blocks_second_active_writer_and_reclaims_expired_lease`.
2. `atomic_snapshot_publish_survives_mid_staging_failure_without_touching_manifest`.
3. `compactor_merges_patches_and_prevents_concurrent_album_parent_cycle` (Device A moves Album1 under Album2, Device B moves Album2 under Album1 → cycle rejected deterministically; `patches/` removed only post-publish).

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_transport_lease.py -v`
Expected: FAIL.

- [ ] **Step 3: Implement `transport.py`, `lease.py`, `snapshot_writer.py`, `compactor.py`**

- [ ] **Step 4: Run test to verify it passes**
Run: `python3 -m pytest pc_scanner/tests/test_transport_lease.py -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/src/localalbum_scanner/{transport,lease,snapshot_writer,compactor}.py pc_scanner/tests/test_transport_lease.py
git commit -m "feat(pc_scanner): add USB/SMB transport, lease manager, atomic snapshot publisher, and compactor"
```

---

### Task 10: `pc_scanner/` 5-Slot Pluggable AI Pipeline, Batch Scheduler & Stage-Level Promotion

**Files:**
- Create: `pc_scanner/src/localalbum_scanner/pipeline.py`
- Test: `pc_scanner/tests/test_pipeline_and_promotion.py`

**Interfaces:**
- Consumes: `protocol.py`, `workspace.py`, `transport.py`, `scripts/package_model_zip.py` (or shared v2 companion exporter).
- Produces:
  - `BatchConfig.for_device(device: Literal["cuda", "directml", "mps", "cpu"])`: CUDA `32` (`ocr=16`), DirectML/MPS `16` (`ocr=8`), CPU `4`.
  - 5 capability slot interfaces (`SemanticBackend`, `SceneBackend`, `FaceBackend`, `OcrBackend`, `QualityBackend`) + `VlmCaptionClient` (OpenAI-compatible `Qwen2.5-VL` / `InternVL` feeding `aiLabels`, `sceneType`, `mediaDomain`, caption text into `MediaFts`).
  - `export_text_companion_package(space_config, out_zip_path)` emitting `MODEL_PACKAGE_SPEC` v2 `text_package.zip` into `.localalbum/models/<spaceId>/`.
  - `StagePromotionPlanner`: inspects `analysis_state` `(stageId, providerId, modelVersion, tier)` and selects ONLY new items, items with `tier == "MOBILE_FALLBACK"`, or items whose stage model config upgraded (`PC_HIGH` skip when unchanged).
  - Pre-generated WebP thumbnail writer (`256px` square `grid`, `1280px` proportional `preview`, `192px` `faces`).

**Exception / Boundary Handling:**
- Never copy/retain images outside `SessionWorkspace`; stream from `StorageTransport` into `SessionWorkspace` in bounded batch windows and delete per-batch temp files immediately after inference.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_pipeline_and_promotion.py`**
Verify `BatchConfig.for_device` exact sizes (`32/16`, `16/8`, `4/4`), `StagePromotionPlanner` skipping unchanged `PC_HIGH` items while selecting `MOBILE_FALLBACK` and model-upgraded items, and v2 `text_package.zip` emission passing `scripts/package_model_zip.py` validation.

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_pipeline_and_promotion.py -v`
Expected: FAIL.

- [ ] **Step 3: Implement `pipeline.py` with pluggable backends (mockable for CPU unit tests) and v2 companion exporter**

- [ ] **Step 4: Run test to verify it passes**
Run: `python3 -m pytest pc_scanner/tests/test_pipeline_and_promotion.py -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/src/localalbum_scanner/pipeline.py pc_scanner/tests/test_pipeline_and_promotion.py
git commit -m "feat(pc_scanner): implement 5-slot pluggable AI pipeline, batch tuning, and stage promotion"
```

---

### Task 11: `pc_scanner/` Video Deep AI Pipeline & `feature_store` Timeline Markers

**Files:**
- Create: `pc_scanner/src/localalbum_scanner/video_pipeline.py`
- Test: `pc_scanner/tests/test_video_pipeline.py`

**Interfaces:**
- Consumes: `pipeline.py`, `workspace.py`, `ffmpeg` subprocess.
- Produces:
  - `VideoAnalysisResult(cover_frame_bytes_grid, cover_frame_bytes_preview, faces, segment_embeddings, asr_text, ocr_text, vlm_summary, timeline_markers)`
  - `process_video(video_path: Path, workspace: Path, backends: PipelineBackends) -> VideoAnalysisResult`:
    1. Shot-change + uniform interval keyframe extraction (`ffmpeg` `select='gt(scene,0.35)+not(mod(n\,...))'` fallback to uniform interval).
    2. Multi-frame face detection + intra-video cosine deduplication (`cos >= 0.65`) → `faces` + `faceKey`.
    3. Sharpness (Laplacian variance) + face/subject scoring → best cover `256px` / `1280px` WebP.
    4. Segmented semantic embeddings (`segmentIndex`, `startMs`, `endMs`, `embeddingBlob`).
    5. Audio extraction (`16kHz` mono WAV inside `SessionWorkspace`) → `faster-whisper` / `SenseVoiceSmall` ASR + keyframe OCR + multi-frame VLM summary → `MediaFts` searchable text.
    6. Timeline markers list (`[{timestampMs, kind: "face"|"asr"|"ocr"|"vlm", label, faceKey?}]`) serialized into `feature_store` (`pluginId = "video:timeline_markers"`).

**Exception / Boundary Handling:**
- Videos without an audio stream (`ffprobe` / `ffmpeg` exit) must gracefully skip ASR without failing visual/OCR/VLM/face stages.
- Zero-byte or corrupt video frames skip safely without crashing the batch.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_video_pipeline.py`**
Mock `ffmpeg` frame/audio outputs + AI backends: assert silent video skips ASR cleanly, intra-video duplicate faces collapse into deduplicated face records, segmented embeddings carry monotonic `segmentIndex`/`startMs`/`endMs`, and `timeline_markers` JSON includes `"face"`, `"asr"`, `"ocr"`, `"vlm"` entries with `timestampMs`.

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_video_pipeline.py -v`
Expected: FAIL.

- [ ] **Step 3: Implement `video_pipeline.py`**

- [ ] **Step 4: Run test to verify it passes**
Run: `python3 -m pytest pc_scanner/tests/test_video_pipeline.py -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/src/localalbum_scanner/video_pipeline.py pc_scanner/tests/test_video_pipeline.py
git commit -m "feat(pc_scanner): add video deep AI pipeline with segmented embeddings, ASR/OCR/VLM, and markers"
```

---

### Task 12: `pc_scanner/` Face Model Upgrade `IoU >= 0.5` Name & Identity Tag Inheritance

**Files:**
- Create: `pc_scanner/src/localalbum_scanner/iou_inheritance.py`
- Test: `pc_scanner/tests/test_iou_and_compactor.py`

**Interfaces:**
- Consumes: old `faces` + `face_cluster_meta` + `face_cluster_tags` + replayed `deltas/` single-face overrides (`REMOVE_FACE`, `REASSIGN_FACE`, `SET_PERSON_NAME`, `ADD_PERSON_TAG`, `REMOVE_PERSON_TAG`).
- Produces:
  - `compute_iou(box_a, box_b) -> float`
  - `inherit_cluster_annotations(old_faces, new_faces, old_cluster_meta, old_cluster_tags, delta_overrides, iou_threshold: float = 0.5) -> tuple[dict[str, ClusterMeta], dict[str, set[str]]]`

**Exception / Boundary Handling:**
- Ties in majority vote break deterministically by cumulative IoU sum then lexicographical `clusterUuid`.
- Faces explicitly removed via `REMOVE_FACE` in `deltas/` do not vote or inherit old cluster names.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_iou_and_compactor.py`**
Test:
1. Same-image faces with `IoU = 0.62` transfer `personName = "Alice"` and tags `{"家人", "妈妈"}` to the new `clusterUuid` via majority vote.
2. Faces with `IoU = 0.35 < 0.5` do NOT inherit annotations.
3. Single-face `REMOVE_FACE` override in `deltas/` suppresses voting from that face.

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_iou_and_compactor.py -v`
Expected: FAIL.

- [ ] **Step 3: Implement `iou_inheritance.py`**

- [ ] **Step 4: Run test to verify it passes**
Run: `python3 -m pytest pc_scanner/tests/test_iou_and_compactor.py -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/src/localalbum_scanner/iou_inheritance.py pc_scanner/tests/test_iou_and_compactor.py
git commit -m "feat(pc_scanner): implement IoU >= 0.5 person name and identity tag inheritance"
```

---

### Task 13: `pc_scanner/` Unauthenticated LAN HTTP Upgrade Server, Web Console, Tray & CLI

**Files:**
- Create: `pc_scanner/src/localalbum_scanner/lan_server.py`
- Create: `pc_scanner/src/localalbum_scanner/web_app.py`
- Create: `pc_scanner/web/static/index.html`
- Create: `pc_scanner/web/static/app.js`
- Create: `pc_scanner/web/static/styles.css`
- Create: `pc_scanner/src/localalbum_scanner/tray.py`
- Create: `pc_scanner/src/localalbum_scanner/cli.py`
- Test: `pc_scanner/tests/test_lan_and_web.py`

**Interfaces:**
- Consumes: `workspace.py`, `pipeline.py`, `video_pipeline.py`, `lease.py`, `snapshot_writer.py`, `compactor.py`, `logging_guard.py`.
- Produces FastAPI endpoints:
  - LAN Upgrade (stateless, unauthenticated on LAN per Non-Goal #4):
    - `GET /api/lan/v1/capabilities` (active 5 slots, `spaceId`, whether `text_package.zip` available)
    - `POST /api/lan/v1/upgrade/image` (multipart image + requested stages → returns embeddings, OCR, `aiLabels`, `sceneType`, `mediaDomain`, `qualityScore`, `faces` boxes+embeddings)
    - `POST /api/lan/v1/upgrade/video/upload` & `POST /api/lan/v1/upgrade/video/process` (chunked upload into `SessionWorkspace`, runs `video_pipeline`, returns segmented embeddings, faces, ASR/OCR/VLM text, `feature_store` markers, deletes temp video immediately in `finally`)
    - `GET /api/lan/v1/models/{space_id}/text_package.zip` (streams v2 companion package)
  - Minimal Web Console (`/`, `/api/console/...`): add/remove library dirs (checking nested rule), ignore patterns, per-stage model selection, auto-watch toggle, manual scan triggers (full / incremental / stage-upgrade / compact), live progress JSON/SSE. (NO photo/video gallery browsing endpoints!)

**Exception / Boundary Handling:**
- LAN server holds zero state across requests; `SessionWorkspace` deletes uploaded images/videos immediately on return, timeout, or client disconnect.
- **Chunked LAN video upload TTL reaper**: `lan_server.py` registers every `/upgrade/video/upload` session inside `SessionWorkspace` with `last_activity_ms` and runs a background asyncio reaper (`UPLOAD_SESSION_TTL_SECONDS = 120`, sweeping every `30s`) so if a phone drops Wi-Fi mid-upload and never calls `/upgrade/video/process`, abandoned chunked video fragments are automatically deleted within 120s (zero residue, AG2).
- Console API rejects nested library root paths with HTTP `400`.

- [ ] **Step 1: Write failing tests in `pc_scanner/tests/test_lan_and_web.py`**
Using FastAPI `TestClient`:
1. `lan_image_and_chunked_video_upgrade_returns_results_and_leaves_zero_temp_files` (assert `localalbum_session_*` is empty after both success and simulated error).
2. `lan_abandoned_chunked_video_upload_reaped_after_ttl`: start `/upgrade/video/upload` without calling `/process`, advance clock/TTL > 120s, trigger reaper, assert upload workspace directory is deleted.
3. `lan_text_package_endpoint_serves_valid_v2_zip`.
4. `web_console_rejects_nested_library_root_and_has_no_gallery_browse_routes`.

- [ ] **Step 2: Run test to verify it fails**
Run: `python3 -m pytest pc_scanner/tests/test_lan_and_web.py -v`
Expected: FAIL.

- [ ] **Step 3: Implement `lan_server.py`, `web_app.py`, `web/static/*`, `tray.py`, and `cli.py`**

- [ ] **Step 4: Run all `pc_scanner` tests**
Run: `python3 -m pytest pc_scanner/tests -v`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add pc_scanner/
git commit -m "feat(pc_scanner): add LAN upgrade HTTP service, minimal Web console, tray, and CLI"
```

---

## Phase 5: Android `StorageBackend` (SMB + SAF), Streaming Playback/Coil & Mount Lifecycle (D2, D5)

### Task 14: Gradle `smbj` Dependency, `MediaLocator`, `SmbCredentialStore` & `StorageBackend` (`Local` / `SAF` / `SMB`)

**Files:**
- Modify: `gradle/libs.versions.toml:34-45,98-117`
- Modify: `app/build.gradle.kts:263-267`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/MediaLocator.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/StorageBackend.kt` (includes `StorageBackendRegistry`)
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/LocalStorageBackend.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/SafStorageBackend.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/SmbConnectionPool.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/SmbCredentialStore.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/SmbStorageBackend.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/MediaLocatorAndStorageBackendTest.kt`

**Interfaces:**
- Consumes: `com.hierynomus:smbj:0.13.0`, `androidx.documentfile:documentfile:1.0.1`, `LibraryVolumeEntity`, Android `Keystore` (`AES/GCM/NoPadding`).
- Produces:
  - `object MediaLocator`:
    - `const val EXT_SCHEME = "ext://"`
    - `fun isExternalPath(path: String): Boolean`
    - `fun toExternalPath(libraryId: String, posixRelPath: String): String`
    - `fun parseExternalPath(path: String): ExternalPathParts?`
    - `fun computeMediaKey(libraryId: String, relativePath: String, fileSize: Long, fingerprintHead: String): String`
    - `fun computeFaceKey(mediaKey: String, boxLeft: Float, boxTop: Float, boxRight: Float, boxBottom: Float): String`
    - `fun thumbRelPath(kind: String, key: String): String`
  - `class SmbCredentialStore`: stores and retrieves encrypted SMB passwords in app-private storage wrapped by an Android `Keystore` AES-GCM key (`smbCredentialKey -> charArray/String`), deleting the secret on volume removal (`never` stores plaintext SMB passwords in Room `library_volumes` or DataStore).
  - `interface StorageBackend` & `StorageBackendRegistry`:
    - `val isWritable: Boolean` (computed from active transport + channel read-only probe, persisted to `localReadOnly`/`safReadOnly`/`smbReadOnly` independently)
    - `suspend fun exists(relPath: String): Boolean`
    - `suspend fun stat(relPath: String): StorageFileStat?`
    - `suspend fun listFiles(relDir: String): List<StorageEntry>`
    - `suspend fun openInputStream(relPath: String): InputStream`
    - `suspend fun openRandomAccess(relPath: String): SeekableMediaReader` (`length`, `readAt(offset, buf, off, len)`)
    - `suspend fun writeAtomic(relPath: String, writer: suspend (OutputStream) -> Unit)`
    - `suspend fun appendLine(relPath: String, line: String)`
    - `suspend fun deleteFile(relPath: String): Boolean`
  - `class SmbConnectionPool`: max 2 sessions/share, `60_000L` idle TTL, `2_000L` connect timeout, `5_000L` read timeout, backoff `[200L, 500L, 1500L]`.

**Exception / Boundary Handling:**
- `SmbStorageBackend` marks volume offline (`onTransportFailure`) immediately after bounded backoff retries fail; read-only SAF/SMB sets `isWritable = false` (only for that transport channel, preserving peer channel's `safReadOnly`/`smbReadOnly`) and throws `SecurityException` on write/delete.
- Verify `MediaLocator.computeMediaKey` and `computeFaceKey` produce byte-for-byte identical SHA-256 hex as Python `pc_scanner/protocol.py`!

- [ ] **Step 1: Write failing tests in `MediaLocatorAndStorageBackendTest.kt`**
Verify:
1. `mediaKey_and_faceKey_matchCanonicalPythonVectors` (hardcoded cross-language test vector matching `pc_scanner/tests/test_protocol.py`).
2. `extScheme_neverCollidesWithLocalPaths_andRejectsTraversal`.
3. `smbConnectionPool_enforcesMaxTwoSessionsAndRetryBackoff` (using mock/fake session factory).
4. `smbCredentialStore_roundTripsAndDeletesKeyedSecret`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.storage.MediaLocatorAndStorageBackendTest"`
Expected: FAIL.

- [ ] **Step 3: Add `smbj:0.13.0` to `libs.versions.toml` & `app/build.gradle.kts`; implement `MediaLocator`, `StorageBackend`, `StorageBackendRegistry`, `LocalStorageBackend`, `SafStorageBackend`, `SmbConnectionPool`, `SmbCredentialStore`, `SmbStorageBackend`**

- [ ] **Step 4: Run tests + `EditionConfigurationContractTest` + regenerate dependency compliance evidence**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.storage.MediaLocatorAndStorageBackendTest" --tests "com.renyxin.localalbum.edition.EditionConfigurationContractTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add gradle/libs.versions.toml app/build.gradle.kts app/src/main/java/com/renyxin/localalbum/core/storage/ app/src/test/java/com/renyxin/localalbum/core/storage/MediaLocatorAndStorageBackendTest.kt
git commit -m "feat(storage): add smbj dependency, MediaLocator ext:// keys, Keystore SmbCredentialStore, and SAF/SMB StorageBackend"
```

---

### Task 15: Replace Raw `File(filePath)` Callsites, Streaming Coil/Telephoto, Media3 Seekable DataSource & Fail-Closed Purge Routing

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/ExternalShareCache.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/PortableMediaCoilFetcher.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/PortableSubSamplingImageSource.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/storage/SeekableStorageDataSource.kt` (`SmbSeekableDataSource`, `SafSeekableDataSource`, `256 KiB` block buffer + `4 x 256 KiB = 1 MiB` read-ahead)
- Modify: `app/src/main/res/xml/file_provider_paths.xml:1-5` (add `<cache-path name="ext_share" path="ext_share/" />`)
- Modify: `app/src/main/java/com/renyxin/localalbum/LocalAlbumApplication.kt:29-96`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/index/ScanRootPolicy.kt:12-31`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/thumbnail/ThumbnailIdentity.kt:41-45`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/exif/ExifExtractor.kt:36-65`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/exif/AigcMetadataExtractor.kt:50-150`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/image/AnalysisBitmapResolver.kt:40-161`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/plugin/extension/InSwapperPlugin.kt:584-593,830-836`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/vm/FaceSwapViewModel.kt:80-120`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/worker/ThumbnailWorker.kt:229-358`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/components/MediaGridCell.kt:108-114`
- Modify: `app/src/full/java/com/renyxin/localalbum/ui/screens/FacesScreen.kt:590-618`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/MediaViewerScreen.kt:370-468,899-903,1072-1310`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/PhysicalFileDeletion.kt:29-50`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/PersistentDeletionService.kt:45-79`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/TrashScreen.kt:266-300`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt:1386-1470`
- Modify: `app/src/main/java/com/renyxin/localalbum/core/saf/SafTreeDelete.kt`
- Test: `app/src/test/java/com/renyxin/localalbum/core/storage/SeekableDataSourceAndShareCacheTest.kt`

**Interfaces:**
- Consumes: `MediaLocator`, `StorageBackend`, `StorageBackendRegistry`.
- Produces:
  - `SeekableStorageDataSource` (`media3.datasource.DataSource`): `BLOCK_SIZE = 262_144` (`256 KiB`), `MAX_CACHED_BLOCKS = 4` (`1 MiB`), supports arbitrary `DataSpec.position` random seek & `C.LENGTH_UNSET` handling (`MediaViewerScreen` routes `ext://` videos through `SeekableStorageDataSource` instead of `localFileUri(filePath)`).
  - `PortableMediaCoilFetcher.Factory`: intercepts `PortableMediaRequest(filePath, sizeClass)` for `ext://...` items (used by `MediaGridCell.kt:108-114`, `MediaViewerScreen`, and `FacesScreen.kt:590-618` for both avatar `thumbPath` and `cluster.filePaths.first()` fallback), reading `.localalbum/thumbs/{grid,preview,faces}/ab/cd/<key>.webp` first or falling back to original stream.
  - `ExternalShareCache`: bounded `256 MiB` LRU cache under `cacheDir/ext_share/` exposed via `file_provider_paths.xml` `<cache-path name="ext_share" path="ext_share/" />` for `FileProvider` share, `InSwapperPlugin.kt:584-593,830-836` (`FaceSwapViewModel`), and `AnalysisBitmapResolver` stream/temp-file fallback.
  - `AnalysisBitmapResolver` (`core/image/AnalysisBitmapResolver.kt:40-161`): adds `StorageBackend` `InputStream` / `ExternalShareCache` temp-stream decoding and `MediaDataSource` keyframe extraction for `ext://` images & videos so `ExternalMobileFallbackScanner` works without raw `File(extPath)`.
  - `ThumbnailIdentity.canonicalizePath(path)` (`core/thumbnail/ThumbnailIdentity.kt:41-45`): preserves `ext://` verbatim without mangling via `File(...).canonicalFile.path`.
  - `ScanRootPolicy.normalize`: preserves `ext://`, `smb://`, and `content://` roots without mangling via `File(raw).canonicalFile`.
  - `PhysicalFileDeletion.delete` (`PhysicalFileDeletion.kt:29-50`): if `MediaLocator.isExternalPath(path)` is true, NEVER falls into `!file.exists() -> Outcome.MISSING`; fails closed immediately as `ItemResult(path, Outcome.FAILED, "ExternalPathRequiresSyncEngine", "EXTERNAL_UNSUPPORTED", ...)` so `PersistentDeletionService` / `DeletionRetryWorker` can never silently purge offline/read-only `ext://` records.
  - `TrashScreen.requestPermanentDelete(paths, clearTrash)` (`TrashScreen.kt:266-300`) & `AlbumRepository.permanentlyDelete` / `clearTrash` (`AlbumRepository.kt:1386-1470`): partition `extPaths` (`MediaLocator.isExternalPath`) vs `localPaths`. Only `localPaths` enter `MediaStoreDeleteRequest.create` / `offerSafFor` / `SafTreeDelete` / `PersistentDeletionService`; `extPaths` bypass Android's local SAF picker and route exclusively to `PortableSnapshotSyncEngine.purgeExternalTrashItems(extPaths)` (checking `backend.isWritable`, failing closed on read-only mounts).

**Exception / Boundary Handling:**
- `SeekableStorageDataSource` closes underlying SMB/SAF reader cleanly in `close()` even on seek cancellation.
- `ExternalShareCache` enforces byte budget without using file `mtime` (`ThumbnailCacheTrimmer` invariant preserved).

- [ ] **Step 1: Write failing tests in `SeekableDataSourceAndShareCacheTest.kt`**
Verify:
1. `seekableDataSource_reads256KiBBlocksWith1MiBLruAndRandomSeek`: synthetic 2 MiB remote stream; seek to `1_500_000L`, read `64 KiB`, assert only aligned `256 KiB` blocks were fetched and cache never exceeds 4 blocks.
2. `externalShareCache_evictsLruWithinBudget_andFileProviderPathsDeclaresExtShare`.
3. `physicalFileDeletion_neverMarksExtPathAsMissing_andFailsClosed`.
4. `thumbnailIdentity_and_scanRootPolicy_preserveExtAndSmbUrisVerbatim`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.storage.SeekableDataSourceAndShareCacheTest"`
Expected: FAIL.

- [ ] **Step 3: Implement Coil/Telephoto/Media3 streaming adapters, `ExternalShareCache`, `file_provider_paths.xml`, `ThumbnailIdentity`, `ScanRootPolicy`, `ExifExtractor`/`AigcMetadataExtractor` stream overloads, `AnalysisBitmapResolver`, `InSwapperPlugin`/`FaceSwapViewModel`, `ThumbnailWorker` external thumb pull, `MediaViewerScreen`, `MediaGridCell`, `FacesScreen` locator routing, and fail-closed `PhysicalFileDeletion` + `TrashScreen`/`AlbumRepository` partitioning**

- [ ] **Step 4: Run tests + `BoundedDataAccessArchitectureTest`**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.storage.SeekableDataSourceAndShareCacheTest" --tests "com.renyxin.localalbum.architecture.BoundedDataAccessArchitectureTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/res/xml/file_provider_paths.xml app/src/main/java/com/renyxin/localalbum/core/ app/src/main/java/com/renyxin/localalbum/data/ app/src/main/java/com/renyxin/localalbum/ui/ app/src/full/java/com/renyxin/localalbum/ui/screens/FacesScreen.kt app/src/main/java/com/renyxin/localalbum/LocalAlbumApplication.kt app/src/test/java/com/renyxin/localalbum/core/storage/SeekableDataSourceAndShareCacheTest.kt
git commit -m "feat(streaming): add Coil/Media3 SeekableDataSource, ExternalShareCache, fail-closed ext purge, and replace raw File(path)"
```

---

### Task 16: `VolumeMountMonitor`, `ExternalVolumePreferencesStore`, 500ms Debounce, ~0.2s Reconnect & Disconnect Isolation (D5)

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/data/prefs/ExternalVolumePreferencesStore.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/portable/VolumeMountMonitor.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/AppContainer.kt:133-145,181-290` (wire `ExternalVolumePreferencesStore`, `StorageBackendRegistry`, `VolumeMountMonitor` + `ProcessLifecycleOwner` hook **strictly after** `private val mediaSource`!)
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt` (add `disconnectVolume`, `removeVolumeCompletely`, disconnect thumb cache clear)
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/settings/SettingsTabScreen.kt` & `ScanRootsSection.kt` (external volumes section: toggle "断连自动清空外置缩略图缓存", button "彻底移除该库")
- Test: `app/src/test/java/com/renyxin/localalbum/core/portable/VolumeMountMonitorTest.kt`

**Interfaces:**
- Consumes: `ConnectivityManager`, `UsbManager`, `ProcessLifecycleOwner`, `LibraryVolumeDao`, `MediaDao`, `HomeMediaSnapshotDao`, `AlbumSnapshotDao`, `ThumbnailCacheDao`, `MediaDeletionCoordinator`, `SmbCredentialStore`.
- Produces:
  - `ExternalVolumePreferencesStore` (separate DataStore `"local_album_external_volumes"`, keeping `SettingsStore.kt` & `SettingsRepository.kt` sliced method ranges untouched!).
  - `VolumeMountMonitor`:
    - `500ms` trailing debounce per `libraryId` + per-volume `Mutex`
    - Wi-Fi `NetworkCallback` → TCP 445 `1500ms` probe for registered SMB volumes
    - USB `ACTION_MEDIA_MOUNTED` / `ACTION_MEDIA_UNMOUNTED` / `ACTION_USB_DEVICE_DETACHED` listeners
    - `ON_START` foreground probe with `30_000L` ms cooldown (no background polling!)
    - Disconnect flips `library_volumes.isOnline = 0`, `media_items.isOnline = 0`, and `home_media_snapshot.isOnline = 0` immediately + refreshes `AlbumSnapshotDao` without calling `MediaDeletionCoordinator.purge`, and clears external cached thumbs if `clearThumbsOnDisconnect == true`.
    - "彻底移除该库" (`AlbumRepository.removeVolumeCompletely(libraryId)`): fetches volume paths in chunks and routes through `MediaDeletionCoordinator.purge(paths, removeFromHomeSnapshot = true)` (NEVER calls `mediaDao.deleteByPaths` directly in `AlbumRepository.kt` — `MediaDeletionArchitectureTest`!), then deletes `library_volumes`, `sync_device_cursors`, `pending_portable_deltas`, SMB secret in `SmbCredentialStore`, and volume cached thumbs (explicit user purge of local index only, never touches disk).

**Exception / Boundary Handling:**
- Never call `MediaDeletionCoordinator.purge` on disconnect or TCP 445 timeout.
- **Architecture guard slice constraint (`AppContainer.kt:133-141` / `BoundedDataAccessArchitectureTest.kt:789-790`)**: `BoundedDataAccessArchitectureTest` asserts on `container.substringAfter("SettingsRepository(settingsStore) { reason ->").substringBefore("private val mediaSource")`. Therefore, DO NOT declare `ExternalVolumePreferencesStore` or any new field between `settingsRepository` and `private val mediaSource` — place all new external-volume dependencies **after** `private val mediaSource`!
- Do not touch `SettingsStore.kt` / `SettingsRepository.kt` audited scan-scope blocks.

- [ ] **Step 1: Write failing tests in `VolumeMountMonitorTest.kt`**
Verify:
1. `rapidMountUnmountEvents_coalescedBy500msDebounceAndSerializedPerVolume`.
2. `foregroundProbe_respects30SecondCooldown`.
3. `disconnect_setsIsOnlineZeroImmediately_neverCallsPurge_andRespectsClearThumbsToggle`.
4. `unchangedSnapshotReconnect_flipsIsOnlineOneInSingleTransactionWithoutReimport`.
5. `removeVolumeCompletely_purgesViaCoordinatorAndDeletesSmbCredentialsWithoutTouchingDisk`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.portable.VolumeMountMonitorTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `ExternalVolumePreferencesStore`, `VolumeMountMonitor`, repository volume lifecycle methods, and Settings controls**

- [ ] **Step 4: Run tests + `BoundedDataAccessArchitectureTest` + `MediaDeletionArchitectureTest`**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.VolumeMountMonitorTest" --tests "com.renyxin.localalbum.architecture.BoundedDataAccessArchitectureTest" --tests "com.renyxin.localalbum.data.repo.MediaDeletionArchitectureTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/data/prefs/ExternalVolumePreferencesStore.kt app/src/main/java/com/renyxin/localalbum/core/portable/VolumeMountMonitor.kt app/src/main/java/com/renyxin/localalbum/AppContainer.kt app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt app/src/main/java/com/renyxin/localalbum/ui/ app/src/test/java/com/renyxin/localalbum/core/portable/VolumeMountMonitorTest.kt
git commit -m "feat(mount): add VolumeMountMonitor with 500ms debounce, 30s foreground probe, and online-only isolation"
```

---

## Phase 6: Portable Sync (`patches/` + `deltas/`), Smart Path Probe, Dual-End Coexistence & Streaming Export/Merge/Cold Archive

### Task 17: Smart Path Probing Wizard, Dual-Channel Claiming, Lease Banner & Explicit Mobile Fallback

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/portable/PortableLibraryProbe.kt`
- Create: `app/src/full/java/com/renyxin/localalbum/core/portable/ExternalMobileFallbackScanner.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/components/AlbumSyncStatusBanner.kt:40-140`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/settings/SettingsTabScreen.kt` & `ScanRootsSection.kt` (path probe wizard dialog: local / USB SAF / SMB)
- Modify: `app/src/full/java/com/renyxin/localalbum/edition/EditionUiContribution.kt` (hook `"使用本机兜底识别"` action only in `full`)
- Test: `app/src/test/java/com/renyxin/localalbum/core/portable/PortableLibraryProbeTest.kt`

**Interfaces:**
- Consumes: `StorageBackend`, `LibraryVolumeDao`, `ScanRootPolicy`, `AnalysisBitmapResolver` (Task 15 stream/cache support), `SmbCredentialStore`, `EditionConfiguration.features`.
- Produces:
  - `PortableLibraryProbe.probe(backend, candidateUriOrPath, timeoutMs = 2_000L)`:
    - Rejects nested subdirectory inside an already-registered library root (or containing one).
    - Reads `.localalbum/library.json`, `locks/scan.lease.json`, `snapshots/manifest.current.json` → returns `ProbeResult.IndexedLibrary(summary, hasActiveLease)` (1-tap mount) or `ProbeResult.UnindexedDirectory` (registers directory or builds basic timeline marked `"待电脑识别"`, **never** auto-running heavy AI).
    - If `libraryId` already exists (e.g., registered via SMB and now adding USB SAF), merges as a second transport channel on the same `LibraryVolumeEntity`, updating ONLY that channel's `safReadOnly` / `smbReadOnly` flag without overwriting the peer channel.
  - `AlbumSyncStatusBanner`: displays PC active `scan.lease.json` progress and disables mobile fallback while lease is active.
  - `ExternalMobileFallbackScanner` (`full`-only): triggered **only** by explicit `"使用本机兜底识别"` tap when lease is free; decodes external images/video keyframes via `AnalysisBitmapResolver` (`StorageBackend` stream / `ExternalShareCache`), and writes `patches/<deviceId>_<patchId>.zip` (`tier = "MOBILE_FALLBACK"`) + WebP `thumbs/` without touching `snapshots/`.

**Exception / Boundary Handling:**
- `lite` edition never exposes `"使用本机兜底识别"` and never instantiates `ExternalMobileFallbackScanner` (`EditionConfigurationContractTest`, `ModelFlavorIsolationE2eTest`).

- [ ] **Step 1: Write failing tests in `PortableLibraryProbeTest.kt`**
Verify:
1. `probe_detectsExistingLocalAlbumAndMergesUsbAndSmbSameLibraryId`.
2. `probe_rejectsNestedLibrarySubdir`.
3. `probe_unindexedDirectory_neverAutoStartsAi_andBlocksFallbackWhenPcLeaseActive`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.PortableLibraryProbeTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `PortableLibraryProbe`, `AlbumSyncStatusBanner` lease display, wizard UI, and `full`-only `ExternalMobileFallbackScanner`**

- [ ] **Step 4: Run tests + `EditionConfigurationContractTest` + `ModelFlavorIsolationE2eTest`**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.PortableLibraryProbeTest" --tests "com.renyxin.localalbum.edition.EditionConfigurationContractTest" --tests "com.renyxin.localalbum.e2e.ModelFlavorIsolationE2eTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/core/portable/PortableLibraryProbe.kt app/src/full/java/com/renyxin/localalbum/core/portable/ExternalMobileFallbackScanner.kt app/src/main/java/com/renyxin/localalbum/ui/ app/src/full/java/com/renyxin/localalbum/edition/EditionUiContribution.kt app/src/test/java/com/renyxin/localalbum/core/portable/PortableLibraryProbeTest.kt
git commit -m "feat(probe): add 1-2s library probe wizard, USB+SMB merging, lease banner, and full-only fallback scan"
```

---

### Task 18: Portable Snapshot Overlay & Bidirectional `deltas/` Sync Engine

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/portable/PortableDeltaCodec.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/portable/PortableSnapshotSyncEngine.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt:1386-1470` (partition `ext://` trash purges to `purgeExternalTrashItems`; emit `deltas/<deviceId>.ndjson` when online or enqueue into `pending_portable_deltas` with monotonic `updatedAtMs` + tombstones when offline)
- Test: `app/src/test/java/com/renyxin/localalbum/core/portable/PortableDeltaSyncTest.kt`

**Interfaces:**
- Consumes: `StorageBackend`, `AppDatabase` DAOs, `PendingPortableDeltaDao`, `MediaDeletionCoordinator`, `EditionFeatures.editionId`, `SyncDeviceCursorDao`.
- Produces:
  - `PortableDeltaCodec`: serializes/parses `{opId, deviceId, timestampMs, opType, payload}` across `FAVORITE`, `TRASH`, `PURGE`, `ALBUM_UPSERT`, `ALBUM_MOVE`, `ALBUM_DELETE`, `ALBUM_MEMBER_ADD`, `ALBUM_MEMBER_REMOVE`, `TAG_UPSERT`, `TAG_DELETE`, `TAG_REF_ADD`, `TAG_REF_REMOVE`, `PERSON_NAME_SET`, `PERSON_TAG_ADD`, `PERSON_TAG_REMOVE`, `PERSON_HIDE`, `FACE_MERGE`, `FACE_REMOVE_OR_REASSIGN`.
  - **Offline Edit Persistence & Reconnect Flush**:
    - Any mutation to `custom_albums`, `user_tags`, `face_cluster_tags`, `face_cluster_meta`, or member/ref sets updates monotonic `updatedAtMs = maxOf(System.currentTimeMillis(), existingUpdatedAtMs + 1)` and sets `isDeleted = true` tombstones on deletes.
    - While any registered `LibraryVolumeEntity` is offline (`isOnline = 0`), `AlbumRepository` atomically records the corresponding `PendingPortableDeltaEntity` row (`pending_portable_deltas`) inside the same Room transaction for each target/registered external volume.
    - On `mountAndSync(volume, backend)` reconnect, pending rows for `volume.libraryId` are flushed to `.localalbum/deltas/<deviceId>.ndjson` (ordered by `createdAtMs`, removed from `pending_portable_deltas` only after `appendLine` succeeds) **before** replaying remote peers' `deltas/*.ndjson`.
  - `PortableSnapshotSyncEngine.mountAndSync(volume, backend)`:
    - Fast path (~0.2s): if `manifest.current.json` `snapshotVersion` matches `volume.lastSnapshotVersion`, `patches/`+`deltas/` digests match, AND `pending_portable_deltas` for `libraryId` is empty → flip `isOnline = 1` in single Room tx.
    - Full/incremental overlay: flush `pending_portable_deltas` → stream `snapshots/v_.../` shards → `patches/*.zip` (sorted by `createdAtMs`) → `deltas/*.ndjson` (tail from `sync_device_cursors`).
    - Conflict convergence: `(timestampMs, deviceId)` LWW for scalar fields; ancestor-walk cycle check for `ALBUM_MOVE`; tombstones for `ALBUM_DELETE`/`TAG_DELETE`; timestamp-ordered replay for set/structural ops.
    - **Lite gating**: when `editionFeatures.editionId == "lite"`, skips importing `faces`, `media_embeddings`, `video_segment_embeddings`, `ocrText`, `aiLabels`, `feature_store`, and `models/` text packages, loading ONLY core media, EXIF, `thumbs/`, custom albums, user tags, and trash!
    - Manual Trash physical purge (`purgeExternalTrashItems(extPaths)`): groups by `libraryId`, checks `backend.isWritable`; if false returns `PurgeOutcome.ReadOnlyDenied` (zero DB/file changes); if true deletes source file + `thumbs/{grid,preview,faces}`, appends `PURGE` delta, and purges Room via `MediaDeletionCoordinator.purge(purged, removeFromHomeSnapshot = true)`.

**Exception / Boundary Handling:**
- Duplicate `opId`s are idempotent; malformed trailing NDJSON line on partial crash is ignored cleanly without failing mount.
- If `backend.isWritable == false` during reconnect flush, retain `pending_portable_deltas` in Room (do not drop offline edits) and still mount read-only safely.

- [ ] **Step 1: Write failing tests in `PortableDeltaSyncTest.kt`**
Verify:
1. `snapshotOverlay_appliesPatchesAndMultiDeviceDeltas_withLwwAndAlbumCycleRejection`.
2. `offlineAlbumAndTagEdits_persistWithMonotonicTimestampAndTombstone_andFlushOnReconnect`.
3. `liteEdition_mountSkipsFacesEmbeddingsOcrAndFeatureStore_whileSyncingAlbumsAndTags`.
4. `sharedTrashAndManualPurge_deniesReadOnlyMount_andDeletesFileAndThumbsWhenWritable`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.PortableDeltaSyncTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `PortableDeltaCodec`, `PortableSnapshotSyncEngine`, and `AlbumRepository` delta emission + offline queue flush**

- [ ] **Step 4: Run tests**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.PortableDeltaSyncTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/core/portable/{PortableDeltaCodec,PortableSnapshotSyncEngine}.kt app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt app/src/test/java/com/renyxin/localalbum/core/portable/PortableDeltaSyncTest.kt
git commit -m "feat(sync): implement snapshot overlay, offline delta queuing, patches/deltas merge, and shared trash purge"
```

---

### Task 19: Dual-End Coexistence UI, Streaming Sharded Scoped Export/Merge & Phone→T7 Cold Archive

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt:148-170` (`MediaSearchQuery`) & `app/src/main/java/com/renyxin/localalbum/data/db/dao/MediaDao.kt` (`sourceScope: ALL | LOCAL_ONLY | EXTERNAL_ONLY`, `isDualBackedUp` lookup by `fileSize + fingerprintHead`)
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/PhotosTabScreen.kt:104-602` & `app/src/main/java/com/renyxin/localalbum/ui/components/MediaGridCell.kt` (render `"全部 / 仅本机 / 仅外置"` chips + `"已双端备份"` badge)
- Create: `app/src/main/java/com/renyxin/localalbum/data/backup/PortableArchiveExporter.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/data/backup/PortableArchiveImporter.kt`
- Create: `app/src/main/java/com/renyxin/localalbum/core/portable/ColdArchiveMigrator.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt:782-881` & `app/src/main/java/com/renyxin/localalbum/ui/screens/settings/BackupRestoreSection.kt` (direct SAF/SMB streaming export/import eliminating `cacheDir` double zip copy, keeping v3 wipe restore intact alongside scoped portable export/merge & Cold Archive trigger)
- Test: `app/src/test/java/com/renyxin/localalbum/core/portable/PortableArchiveAndColdMigrationTest.kt`

**Interfaces:**
- Consumes: `DatabaseExporter`/`DatabaseImporter` (v3 untouched), `StorageBackend`, `PortableDeltaCodec`, `MediaLocator`, `MediaDeletionCoordinator`, `LanUpgradeCheckpointDao`.
- Produces:
  - `PortableArchiveExporter.exportStreaming(outputStream, scope: ExportScope, includeOriginals: Boolean)`: writes `.localalbum/`-isomorphic ZIP directly to `OutputStream` (no `cacheDir` full zip staging!) with automatic multi-file sharding (`embeddings_001.ndjson`, `embeddings_002.ndjson`, configurable shard byte threshold `< 128 MiB`, no 512MB/1GB limit).
  - `PortableArchiveImporter.mergeFromStream(inputStream, rootMapping: Map<String, String>)`: non-destructive merge claiming by `libraryId` or `(relativePath, fileSize, fingerprintHead)` or user root mapping, converging via LWW + set semantics.
  - `ColdArchiveMigrator.migrateToVolume(localPaths, targetVolume, targetBackend, targetSubdir, cleanupPolicy)`:
    - Fails closed immediately if `!targetBackend.isWritable`.
    - Does NOT block on active PC `scan.lease.json`.
    - For each local `/storage/.../file`:
      1. Computes target POSIX `relativePath`, canonical `extPath = MediaLocator.toExternalPath(targetVolume.libraryId, relativePath)`, `mediaKey = MediaLocator.computeMediaKey(...)`, and `faceKey = MediaLocator.computeFaceKey(mediaKey, ...)` for every migrated face.
      2. Streams copy to `targetBackend` and verifies SHA-256 content hash against local source.
      3. Emits `patches/<deviceId>_<patchId>.zip` + `deltas/<deviceId>.ndjson` remapped to the new `ext://` canonical path and `mediaKey`/`faceKey` (preserving local AI embeddings, OCR, `aiLabels`, `feature_store`, face names/tags, favorites, custom albums, and user tags).
      4. Cleans local `lan_upgrade_checkpoints` and local `MediaEntity` rows via `MediaDeletionCoordinator.purge(migratedLocalPaths, removeFromHomeSnapshot = true)`, triggers `PortableSnapshotSyncEngine` so the `ext://` item appears immediately if online, and deletes or trashes the local physical file per user confirmation (`DELETE` or `MOVE_TO_TRASH`).

**Exception / Boundary Handling:**
- Preserve `DatabaseExporter` / `DatabaseImporter` v3 path verbatim for blank-phone full restore (`BoundedDataAccessArchitectureTest` #7!).
- If hash verification fails during Cold Archive, abort local deletion and DB purge for that item and keep local copy intact.

- [ ] **Step 1: Write failing tests in `PortableArchiveAndColdMigrationTest.kt`**
Verify:
1. `dualEndCoexistence_filtersAllLocalExternal_andMarksDualBackedUp`.
2. `scopedStreamingExport_shardsLargeTablesWithoutCacheDirTempZip_andMergesNonDestructively` (including multi-space `media_embeddings` >1 space straddling shard/page boundaries round-tripping all spaces cleanly).
3. `coldArchive_blocksEarlyOnReadOnly_proceedsWithActivePcLease_remapsExtPathAndKeys_cleansCheckpointsAndEmitsPatchAndDeltas`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.PortableArchiveAndColdMigrationTest"`
Expected: FAIL.

- [ ] **Step 3: Implement dual-end chips/badge, `PortableArchiveExporter`/`Importer`, `ColdArchiveMigrator`, and `AlbumViewModel` direct streaming**

- [ ] **Step 4: Run tests + `BoundedDataAccessArchitectureTest`**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.core.portable.PortableArchiveAndColdMigrationTest" --tests "com.renyxin.localalbum.architecture.BoundedDataAccessArchitectureTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/ app/src/test/java/com/renyxin/localalbum/core/portable/PortableArchiveAndColdMigrationTest.kt
git commit -m "feat(migration): add dual-end filter chips, sharded streaming export/merge, and cold archive migrator"
```

---

## Phase 7: Full-Only `FacesScreen` Tag Editing, Video Timeline Markers & LAN Full-Media Upgrade

### Task 20: `FacesScreen` Direct Tap-to-Rename & Multi Identity Tags/Aliases (`full`-Only)

**Files:**
- Modify: `app/src/main/java/com/renyxin/localalbum/data/db/dao/FaceClusterDao.kt:67-87,116-162` (deterministic `clusterUuid = "clu-$clusterId"` initialization/backfill on `setPersonName` / `setClusterStatus` / `upsertMeta`)
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt:1917-2134` (identity tag CRUD on `FaceClusterTagDao`, FTS sync for `personName` + identity tags, `deltas/` emission)
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt:665-686`
- Modify: `app/src/full/java/com/renyxin/localalbum/edition/EditionUiContribution.kt:34-62`
- Modify: `app/src/full/java/com/renyxin/localalbum/ui/screens/FacesScreen.kt:92-320,557-644`
- Test: `app/src/testFull/java/com/renyxin/localalbum/ui/screens/FacesScreenTagEditingTest.kt`

**Interfaces:**
- Consumes: `FaceClusterTagDao`, `FaceClusterDao`, `MediaDao.syncFtsRowsFromMainTable`, `PortableDeltaCodec`.
- Produces:
  - `FaceClusterDao` & `AlbumRepository.addPersonIdentityTag(clusterId, tagName)` / `removePersonIdentityTag(clusterId, tagName)`: deterministically initialize/persist `clusterUuid = "clu-$clusterId"` on `FaceClusterMetaEntity` (via `ensureClusterUuid` / `setPersonName` / `setClusterStatus` / `upsertMetaWithClusterUuid`) whenever creating or updating a cluster lacking one, so `FaceClusterTagEntity(clusterUuid, normalizedTag)` never keys on `null` even if tagged before maintenance runs.
  - `FacesScreen`: clicking the person name text directly on `FaceClusterCard` OR in the detail header opens `FaceIdentityEditorDialog` supporting both `personName` edit and adding/removing multiple identity tags/aliases (`"家人"`, `"同事"`, `"小名"`), rendered as chips on cards/header and indexed in `MediaFts` so keyword search on alias/tag matches that person's photos.

**Exception / Boundary Handling:**
- All UI modifications remain strictly inside `app/src/full/java/.../FacesScreen.kt` (no `FacesScreenKt` reference in `main` or `lite`).

- [ ] **Step 1: Write failing Compose + Repository tests in `FacesScreenTagEditingTest.kt`**
Verify tapping name label on `FaceClusterCard` opens `FaceIdentityEditorDialog`, adding `"家人"` + renaming to `"小明"` persists to `face_cluster_tags` + `face_cluster_meta`, updates `media_items_fts` so searching `"家人"` finds the photo, and writes `PERSON_NAME_SET` + `PERSON_TAG_ADD` delta ops for external photos; also assert `addPersonIdentityTag` / `setPersonName` / `setClusterStatus` on a newly detected cluster with no prior `face_cluster_meta` row deterministically initializes `clusterUuid = "clu-$clusterId"` without null-key failure.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.FacesScreenTagEditingTest"`
Expected: FAIL.

- [ ] **Step 3: Implement identity tag repo/VM methods and direct tap + chip editor UI in `FacesScreen.kt`**

- [ ] **Step 4: Run tests + `ModelFlavorIsolationE2eTest`**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.FacesScreenTagEditingTest" && ./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.ModelFlavorIsolationE2eTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt app/src/main/java/com/renyxin/localalbum/ui/vm/AlbumViewModel.kt app/src/full/java/com/renyxin/localalbum/ app/src/testFull/java/com/renyxin/localalbum/ui/screens/FacesScreenTagEditingTest.kt
git commit -m "feat(faces-full): enable direct tap-to-rename and multi-identity tag editing synced to FTS and deltas"
```

---

### Task 21: `MediaViewerScreen` Video `feature_store` Timeline Markers & Search-to-Timestamp Jump (`full`-Only Hook)

**Files:**
- Create: `app/src/main/java/com/renyxin/localalbum/core/media/VideoTimelineMarker.kt` (`data class VideoTimelineMarker(val timestampMs: Long, val kind: String, val label: String)`, shared DTO; `EditionUiContribution` supplies non-empty loader ONLY in `full`, always `emptyList()` in `lite`)
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/OptionalSearchModeState.kt:5-8` (`OptionalSearchResult(..., val initialSeekMs: Long? = null)`)
- Modify: `app/src/full/java/com/renyxin/localalbum/edition/EditionSearchContribution.kt:27-32` (propagate `SemanticSearchResult.initialSeekMs` to `OptionalSearchResult`)
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/SearchScreen.kt:135,1294-1298,1321` (`onMediaClick: (MediaItem, MediaSearchQuery?, List<String>?, Long?) -> Unit`)
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt:132-136,190-197,237-242,637-642,981-988` (`Screen.MediaViewer(..., val initialSeekMs: Long? = null)` + `encodeScreen`/`decodeScreen` `"viewer-v2"` with backward-compatible `"viewer"` decoding)
- Modify: `app/src/full/java/com/renyxin/localalbum/edition/EditionUiContribution.kt`
- Modify: `app/src/lite/java/com/renyxin/localalbum/edition/EditionUiContribution.kt`
- Modify: `app/src/main/java/com/renyxin/localalbum/ui/screens/MediaViewerScreen.kt:141-158,1181-1482`
- Test: `app/src/testFull/java/com/renyxin/localalbum/ui/screens/VideoTimelineMarkersTest.kt`

**Interfaces:**
- Consumes: `FeatureStoreDao.getByFilePathAndPlugin(filePath, "video:timeline_markers")`, `SemanticSearchResult.initialSeekMs` (Task 8), `ExoPlayer.seekTo(timestampMs)`.
- Produces:
  - Scrub-bar tick markers + tappable marker chip overlay on `MediaViewerScreen` `VideoContent` (rendered only when `loadVideoMarkers` returns non-empty in `full`; hidden completely in `lite`).
  - **Search-to-Timestamp Propagation**: `SemanticSearchResult.initialSeekMs` -> `OptionalSearchResult.initialSeekMs` -> `SearchScreen.onMediaClick(..., initialSeekMs)` -> `Screen.MediaViewer(initialPath, queryContext, returnTo, initialSeekMs)` (encoded/decoded in `LocalAlbumApp.kt` `encodeScreen`/`decodeScreen` `"viewer-v2"`) -> `MediaViewerScreen(initialSeekMs)` -> `VideoContent` auto-enters `VideoPlaybackState.PLAYING` when `initialSeekMs != null` on the initial video and performs a one-shot `player.seekTo(initialSeekMs)` inside `Player.STATE_READY` (`MediaViewerScreen.kt:1250`).

- [ ] **Step 1: Write failing test in `VideoTimelineMarkersTest.kt`**
1. Seed `feature_store` `"video:timeline_markers"` JSON with 2 timestamps (`12_000L`, `45_500L`); render `VideoContent` / `MediaViewerScreen`, assert marker bubbles render in `full` and tapping a bubble invokes `onSeekTo(12_000L)`, while `lite` `EditionUiContribution.loadVideoMarkers` returns `emptyList()`.
2. Assert `encodeScreen`/`decodeScreen` round-trips `Screen.MediaViewer(..., initialSeekMs = 45_500L)` cleanly (and decodes legacy `"viewer"` with `initialSeekMs = null`), and `VideoContent(initialSeekMs = 45_500L)` invokes initial seek on `STATE_READY`.

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.VideoTimelineMarkersTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `VideoTimelineMarker`, `initialSeekMs` search/navigation codec propagation, `EditionUiContribution` marker hook, and scrub-bar marker bubbles + `STATE_READY` initial seek in `MediaViewerScreen.kt`**

- [ ] **Step 4: Run tests + `EditionConfigurationContractTest`**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.ui.screens.VideoTimelineMarkersTest" && ./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.edition.EditionConfigurationContractTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/main/java/com/renyxin/localalbum/core/media/VideoTimelineMarker.kt app/src/main/java/com/renyxin/localalbum/ui/LocalAlbumApp.kt app/src/main/java/com/renyxin/localalbum/ui/screens/ app/src/full/java/com/renyxin/localalbum/edition/ app/src/lite/java/com/renyxin/localalbum/edition/EditionUiContribution.kt app/src/testFull/java/com/renyxin/localalbum/ui/screens/VideoTimelineMarkersTest.kt
git commit -m "feat(video-full): render feature_store timeline markers and initialSeekMs search jump in MediaViewerScreen"
```

---

### Task 22: Android `full`-Only LAN Full-Media Upgrade Client & Worker

**Files:**
- Create: `app/src/full/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClient.kt`
- Create: `app/src/full/java/com/renyxin/localalbum/data/worker/LanUpgradeWorker.kt`
- Modify: `app/src/full/java/com/renyxin/localalbum/edition/EditionUiContribution.kt` (Settings/Maintenance UI entry for manual LAN upgrade & charging+home-Wi-Fi toggle)
- Modify: `app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt` (or Full helper for atomic Room commit + `IncrementalFaceClusterAssigner` + local `IoU >= 0.5` inheritance)
- Test: `app/src/testFull/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClientTest.kt`

**Interfaces:**
- Consumes: PC `lan_server.py` HTTP endpoints (`/api/lan/v1/{capabilities,upgrade/image,upgrade/video/*,models/{spaceId}/text_package.zip}`), `LanUpgradeCheckpointDao`, `TextCompanionRegistry`, `IncrementalFaceClusterAssigner`, `EmbeddingDao`, `VideoSegmentEmbeddingDao`, `FeatureStoreDao`, `FaceDao`, `FaceClusterDao`, `FaceClusterTagDao`.
- Produces:
  - `LanMediaUpgradeClient` (`HttpURLConnection` streaming, no TLS/pairing overhead per Non-Goal #4):
    - Batched local images (downscaled or full-res for OCR) + chunked local video upload.
    - Per-media/batch atomic Room transaction updating `media_embeddings` (`syncTier = "PC_HIGH"`), `video_segment_embeddings`, `feature_store`, `ocrText`, `aiLabels`, `MediaFts`, and `lan_upgrade_checkpoints`.
    - **Stateless LAN Face Clustering + `IoU >= 0.5` Inheritance**: PC returns stateless per-item `faces` (normalized bbox, 512d embedding, `faceKey`). Inside the atomic Room commit transaction:
      1. Match each returned face against existing local `FaceEntity` rows on the same `filePath` with `IoU >= 0.5` to capture existing local cluster votes (`clusterId`/`clusterUuid`/`personName`).
      2. Run `IncrementalFaceClusterAssigner` against active `face_cluster_prototypes` to assign `clusterId`/`clusterUuid` for all new faces (creating new clusters only for unmatched faces).
      3. Inherit existing local `personName` + `face_cluster_tags` via majority vote (`IoU >= 0.5`) onto matched clusters before replacing `faces` and syncing `media_items_fts`.
    - Downloads and caches new `spaceId` `text_package.zip` into `filesDir/models/<spaceId>/` (validated via `ZipModelSecurityValidator` + `ModelContractAndSmokeValidator`) so offline search works away from home.
  - `LanUpgradeWorker`: `ExistingWorkPolicy.KEEP` / `APPEND_OR_REPLACE`, resumable from `lan_upgrade_checkpoints` if Wi-Fi drops mid-batch.

**Exception / Boundary Handling:**
- Strictly in `app/src/full/java/`; `lite` has zero LAN upgrade code or UI.
- If `text_package.zip` from LAN fails `ZipModelSecurityValidator`, reject package without crashing existing search spaces.

- [ ] **Step 1: Write failing tests in `LanMediaUpgradeClientTest.kt`**
Use an embedded JVM `HttpServer` (or `FakeLanUpgradeServer`) to simulate:
1. Batch image upgrade + simulated mid-batch network drop → verify checkpoint resumes remaining items without duplicating already-committed items.
2. Chunked video upgrade → commits `video_segment_embeddings`, `feature_store` markers, `MediaFts`, and caches `text_package.zip` in `filesDir/models/<spaceId>/`.
3. Stateless LAN face cluster assignment via `IncrementalFaceClusterAssigner` + `IoU >= 0.5` preservation of local `personName` & `face_cluster_tags` inside the atomic Room commit transaction (while `IoU < 0.5` does not inherit).

- [ ] **Step 2: Run test to verify it fails**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.lan.LanMediaUpgradeClientTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `LanMediaUpgradeClient`, `LanUpgradeWorker`, and Full Settings trigger**

- [ ] **Step 4: Run tests + `BoundedDataAccessArchitectureTest` + `ModelFlavorIsolationE2eTest`**
Run: `./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.core.lan.LanMediaUpgradeClientTest" && ./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.architecture.BoundedDataAccessArchitectureTest" --tests "com.renyxin.localalbum.e2e.ModelFlavorIsolationE2eTest"`
Expected: PASS.

- [ ] **Step 5: Commit**
```bash
git add app/src/full/java/ app/src/main/java/com/renyxin/localalbum/data/repo/AlbumRepository.kt app/src/testFull/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClientTest.kt
git commit -m "feat(lan-full): add resumable LAN full-media upgrade client, local IoU inheritance, and companion caching"
```

---

## Phase 8: End-to-End Integration Suites, Flavor Isolation & Release Compliance Verification

### Task 23: Simulated SMB/SAF + `patches/`/`deltas/` + LAN E2E Suites & Full Verification Matrix

**Files:**
- Create: `app/src/test/java/com/renyxin/localalbum/e2e/harness/FakeStorageBackend.kt`
- Create: `app/src/test/java/com/renyxin/localalbum/e2e/harness/PortableLibraryFixtures.kt`
- Create: `app/src/testFull/java/com/renyxin/localalbum/e2e/harness/FakeLanUpgradeServer.kt`
- Create: `app/src/test/java/com/renyxin/localalbum/e2e/PortableVolumeMountAndSyncE2eTest.kt`
- Create: `app/src/testFull/java/com/renyxin/localalbum/e2e/FullPortableAiAndLanUpgradeE2eTest.kt`

**Interfaces:**
- Consumes: `SimulatedUserAppHarness`, `FullSimulatedUserAppHarness`, `FakeStorageBackend`, `PortableLibraryFixtures`, `FakeLanUpgradeServer`, `ModelImportTestFixtures` v2.
- Produces: End-to-end Robolectric Compose + DB integration tests verifying all Spec §2 & §4 workflows on both `full` and `lite` editions.

- [ ] **Step 1: Write failing E2E tests in `PortableVolumeMountAndSyncE2eTest.kt` and `FullPortableAiAndLanUpgradeE2eTest.kt`**
Cover:
1. `PortableVolumeMountAndSyncE2eTest` (runs on BOTH `fullDebug` & `liteDebug`):
   - Probe unindexed vs `.localalbum/` root, merge USB+SMB same `libraryId`, reject nested root.
   - Disconnect flips `isOnline = 0` (external-only custom album hides, mixed album shows local only, zero `purge`), reconnect unchanged snapshot recovers in single transaction, 30-day `TrashCleanupWorker` preserves external trash, read-only purge fails closed, writable purge deletes source + `thumbs/`.
   - Multi-device `patches/` + `deltas/` replay, dual-end `"全部 / 仅本机 / 仅外置"` + `"已双端备份"`, scoped sharded streaming export/merge, Cold Archive migration.
   - On `liteDebug`: assert faces/embeddings/OCR/`aiLabels`/video markers/LAN upgrade remain completely absent & unsearchable.
2. `FullPortableAiAndLanUpgradeE2eTest` (`fullDebug`):
   - Mount T7 with v2 `text_only_companion` (`SentencePiece` + `skipEnglishTranslation`), verify multi-space RRF search across local `EVA02-CLIP` + T7 `SigLIP2` while local photo capture still uses `EVA02-CLIP`.
   - Video segmented search + tapping `feature_store` marker bubble in `MediaViewerScreen`.
   - `FacesScreen` direct tap rename + `"家人"` tag edit → FTS search → `deltas/` emission.
   - Local photo/video LAN upgrade via `FakeLanUpgradeServer` with simulated mid-transfer drop & resume.

- [ ] **Step 2: Run E2E tests to verify they fail before wiring harnesses**
Run: `./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --tests "com.renyxin.localalbum.e2e.PortableVolumeMountAndSyncE2eTest" && ./gradlew :app:testFullDebugUnitTest --tests "com.renyxin.localalbum.e2e.FullPortableAiAndLanUpgradeE2eTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `FakeStorageBackend`, `PortableLibraryFixtures`, `FakeLanUpgradeServer`, and fix any integration gaps discovered**

- [ ] **Step 4: Run complete Verification Matrix**
Run all verification commands below and confirm 100% pass:
```bash
# 1. Dual-flavor builds & AndroidTest compilation
./gradlew :app:assembleFullDebug :app:assembleLiteDebug --stacktrace
./gradlew :app:compileFullDebugAndroidTestKotlin :app:compileLiteDebugAndroidTestKotlin --stacktrace

# 2. Core architecture, contract & isolation guards (full + lite)
./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest \
  --tests "com.renyxin.localalbum.edition.EditionConfigurationContractTest" \
  --tests "com.renyxin.localalbum.e2e.ModelFlavorIsolationE2eTest" \
  --tests "com.renyxin.localalbum.architecture.BoundedDataAccessArchitectureTest" \
  --tests "com.renyxin.localalbum.architecture.NativeRuntimeArchitectureTest" \
  --tests "com.renyxin.localalbum.data.repo.MediaDeletionArchitectureTest" \
  --tests "com.renyxin.localalbum.data.backup.BackupContractTest" --stacktrace

# 3. Full JVM + E2E test suites across both flavors
./gradlew :app:testFullDebugUnitTest :app:testLiteDebugUnitTest --stacktrace

# 4. Python packager & PC scanner test suites
python3 -m pytest scripts/test_package_model_zip.py -v
python3 -m pytest pc_scanner/tests -v

# 5. Room schema drift guard
git diff --exit-code -- app/schemas/com.renyxin.localalbum.data.db.AppDatabase/

# 6. Dependency compliance & Lite release evidence (after assembling release APKs/AABs)
./gradlew "-Dorg.gradle.jvmargs=-Xmx12288m -Dfile.encoding=UTF-8" --no-daemon --max-workers=1 :app:assembleFullRelease :app:assembleLiteRelease :app:bundleFullRelease :app:bundleLiteRelease --stacktrace
pwsh ./scripts/Generate-DependencyComplianceEvidence.ps1
pwsh ./scripts/Generate-LiteReleaseEvidence.ps1 -RequireArtifacts -ReleaseOnly
```
*(Plus instrumented `Migration36To37Test` on connected device/emulator via `./gradlew :app:connectedFullDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.renyxin.localalbum.data.db.Migration36To37Test`.)*

- [ ] **Step 5: Commit**
```bash
git add app/src/test/ app/src/testFull/
git commit -m "test(e2e): add portable SMB/SAF, multi-space RRF, video marker, and LAN upgrade E2E suites"
```

---

## Spec & Engineering Decision Verification Matrix

| Spec / Decision Requirement | Implementing Task(s) | Automated Verification Gate |
|---|---|---|
| Spec §2 Goals, Non-Goals & Anti-Goals | Tasks 1–23 | `PortableVolumeMountAndSyncE2eTest`, `FullPortableAiAndLanUpgradeE2eTest`, `BoundedDataAccessArchitectureTest` |
| Spec §4.1 Scoped `.localalbum/`, USB+SMB claim, no nested roots | Tasks 1, 14, 17, 23 | `test_protocol.py`, `PortableLibraryProbeTest`, `PortableVolumeMountAndSyncE2eTest` |
| Spec §4.1 Single-writer snapshots, `patches/`, `deltas/`, LWW + cycle check, shared trash + 30d exclusion + writable purge | Tasks 5, 9, 18, 23 | `test_transport_lease.py`, `OnlineVisibilityAndTrashExclusionDaoTest`, `PortableDeltaSyncTest` |
| Spec §4.2 PC scanner (`pc_scanner/`), `SessionWorkspace` zero-residue, `PrivacyLogFilter`, Web console/tray/CLI | Tasks 1, 2, 9–13 | `pytest pc_scanner/tests -v` |
| Spec §4.2 Strategy A multi-space, `MODEL_PACKAGE_SPEC` v2 (`text_only_companion`, BPE/SP/WP, `skipEnglishTranslation`), slot decoupling | Tasks 3, 6, 7, 8 | `test_package_model_zip.py`, `ModelPackageV2ValidationTest`, `TokenizerAndV2ImportTest`, `MultiSpaceRrfAndVideoSearchTest` |
| Spec §4.2 Stage promotion (`MOBILE_FALLBACK` → `PC_HIGH`), `IoU >= 0.5` inheritance, LAN full-media upgrade | Tasks 10, 12, 13, 22 | `test_pipeline_and_promotion.py`, `test_iou_and_compactor.py`, `LanMediaUpgradeClientTest` |
| Spec §4.2 Video Deep AI (keyframes, face dedup, smart cover, segmented Max-Pooling, ASR+OCR+VLM, `feature_store`) | Tasks 4, 8, 11, 21 | `test_video_pipeline.py`, `MultiSpaceRrfAndVideoSearchTest`, `VideoTimelineMarkersTest` |
| Spec §4.3 Online-only ~0.2s reconnect, Coil/Media3 streaming, dual-end chips, scoped sharded export/merge, Cold Archive | Tasks 14–19 | `SeekableDataSourceAndShareCacheTest`, `VolumeMountMonitorTest`, `PortableArchiveAndColdMigrationTest` |
| Spec §4.3 `FacesScreen` direct edit & identity tags + `main`/`full`/`lite` isolation | Tasks 20, 23 | `FacesScreenTagEditingTest`, `EditionConfigurationContractTest`, `ModelFlavorIsolationE2eTest`, `Generate-LiteReleaseEvidence.ps1` |
| Spec §5 D1–D6 (PK transition, `smbj`+`256 KiB` seekable buffer, pure-Kotlin tokenizers, `pc_scanner/`, 500ms mount debounce, v37 migration + `BackupContract`) | Tasks 4–8, 14–16 | `Migration36To37Test`, `BackupContractTest`, `Generate-DependencyComplianceEvidence.ps1` |
