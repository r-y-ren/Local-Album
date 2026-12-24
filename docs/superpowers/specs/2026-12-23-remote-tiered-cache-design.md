# 远程挂载分级大缓存（最高 40GB+）、零跳动网格与离线预览设计文档

- **日期**: 2026-12-23
- **状态**: 待用户评审（设计阶段，尚未修改产品代码）
- **适用范围**: Android 端（`app/src/main`，同时兼容 `full` 与 `lite` flavor）
- **关联后续项目**: 本方案获批并落地后，再进行项目 2「精选推荐（语义向量 + 多信号）重构」的设计与评审。

---

## 1. 问题背景与代码级根因

用户在使用远程挂载（SMB / SAF）相册时反馈三大核心痛点，经源码排查已定位到具体根因：

### 1.1 预览图断断续续加载，屏幕上的位置不断变化（网格跳动与闪烁）
1. `AlbumRepository.kt` 中 `mediaPagingConfig` 将 `enablePlaceholders` 设为 `false`，同时 `TimelineScreen.kt` 对分页网格项 `MediaGridCell` 施加了 `Modifier.animateItem()`。每次 Room 观察表变化触发 Paging 3 重载时，缺少占位槽位叠加 placement 动画，引发可见的瓷砖位移跳动。
2. `ThumbnailTaskDao.kt` 的 `updateCanonicalGridPointer` 每完成 8 张缩略图就会修改 `media_items.thumbnailPath`，持续触发 Room Flow 失效；并且它**从未更新** `home_media_snapshot.thumbnailPath`，导致时间线中的外置媒体长期维持 `thumbnailPath = null`。
3. `MediaGridCell.kt` 将 Coil 的 `memoryCacheKey` 绑定在 `activePath`（即 `thumbnailPath ?: filePath`）。当路径从 `ext://...` 切换为本地缩略图文件路径时，内存缓存键发生变化，导致原本已显示的画面突然退回灰块再重新解码。
4. `VolumeMountMonitor.kt` 在遇到单次 SMB 传输错误时即调用 `evictSmbShare` 并触发 `ProbeAndMount`；单次 1.5s TCP 探测重试失败即执行 `handleDisconnect`，将整卷置为 `isOnline = 0`，致使远程图库瞬间整体消失，重连后再次整体跳回。

### 1.2 每次都需要重新加载缩略图
1. `PortableMediaCoilFetcher.kt` 仅在远程共享目录存在预生成的 `.localalbum/thumbs/...webp` 时写入 Coil `diskCache`；当远程没有预生成缩略图、回退到第 3 步流式解码原图或视频关键帧时，**完全没有磁盘写入**（Coil 不会自动磁盘缓存自定义 `Fetcher` 返回的流）。
2. 三处缓存均位于易失的 `context.cacheDir` 且上限极小：
   - `MediaSource.kt`：`cacheDir/thumbnails`（默认 `512 MiB`）
   - `LocalAlbumApplication.kt`：`cacheDir/coil_image_cache`（`256 MiB`）
   - `ExternalShareCache.kt`：`cacheDir/ext_share`（`256 MiB`）
   Android 系统在存储紧张时会静默清理 `cacheDir`。
3. `LocalAlbumApplication.kt` 的 `onTrimMemory` 在每次收到 `TRIM_MEMORY_UI_HIDDEN`（即每次切出应用/回桌面）时都会调用 `memoryCache?.clear()` 清空全部内存缓存。

### 1.3 文件打开速度极度不稳定（有的秒开，有的卡很久）
1. `SmbConnectionPool.kt` 使用单一无优先级的 FIFO `Semaphore(maxSessionsPerShare = 6)`，交互式查看器打开原图、网格滚动拉图、后台 `ThumbnailWorker` 与 `PortableExternalDiscovery` 相互争抢，造成严重的队头阻塞（Head-of-Line Blocking）。
2. `MediaSource.kt` 的 `generateExternalThumbnailResult` 在回退解码远程图片缩略图时，会将整张原图下载到 `.ext_src_*.tmp`，解码出 256px 缩略图后立即在 `finally` 中删除 `.ext_src_*.tmp`。用户点开该照片时必须重新完整下载一遍。
3. `PortableMediaCoilFetcher.kt` 对 `SIZE_ORIGINAL` 绕过磁盘缓存且返回流式 `ImageSource`（无法直接给 Telephoto `BitmapRegionDecoder` 做本地文件分块子采样）；`ExternalShareCache.kt` 每次缓存命中都会同步发起一次 `backend.stat()` 网络 RTT；`MediaViewerScreen.kt` 将 `ExoPlayer` 的 `ProgressiveMediaSource` 直接接到 `SeekableStorageDataSource`，仅在内存里保留 `4 × 256 KiB = 1 MiB` 同步块缓存，关闭或 seek 后即丢弃，零磁盘缓存。

---

## 2. 目标、非目标与反目标

### 2.1 目标（Goals）
- **参考计算机体系结构设计 L1 RAM + L2 持久化路组相联（Way-Partitioned）大缓存**：支持用户直接输入总缓存上限（GB，默认 `8 GB`，最小 `1 GB`，不设固定预设档位）与缩略图上限（GB，默认 `6 GiB`，最小 `0.25 GB`），并自行调整三路缓存的分配比例，运行时受 `StatFs` 可用空间安全水位约束。
- **网格零跳动、零闪烁**：在快速滑动、后台缩略图就绪、切换应用以及局域网短时抖动时，时间线与相册网格位置与画面稳定。
- **打开延迟可预期且低延迟**：通过 3 级 SMB QoS 优先级通道、Single-Flight 请求去重、惰性一致性（命中 0-RTT）、视频分块磁盘缓存 + 步长预读、查看器邻近预取（`±2` 图片 / `±1` 视频）消除长尾卡顿。
- **符合直觉的离线缓存预览**：断连/离线时，已缓存的缩略图、原图和视频片段可直接浏览与预览；点击**未缓存**的远程文件时，保留已有预览图（若有）并给出清晰、克制的离线提示与重连入口，而不是消失或显示损坏图标/黑屏错误。
- **双版本与隐私边界**：全部核心组件放在 `app/src/main`，零 AI 运行时依赖，兼容 `full` 与 `lite` 两个 flavor；100% 本地/局域网运行，无云端遥测。

### 2.2 非目标（Non-Goals）
- 不实现远程文件的离线双向编辑/删除冲突同步队列（如删除远程文件等写操作在离线时仅禁用并提示需连接远程存储；本地收藏、自定义标签等保持现有行为）。
- 不自动在后台全量下载整座 NAS 图库（缓存由按需访问、邻近预取以及既有 `ThumbnailWorker` 驱动；未来的「手动固定相册离线」可直接复用本方案的 Way 2 / Way 3 原语）。
- 不改动本机存储（非 `ext://`）照片的缩略图目录（`cacheDir/thumbnails` 继续服务本机媒体）。

### 2.3 反目标（Anti-Goals）
- **严禁**将最高 40GB 的缓存放入 `context.cacheDir`（会被系统静默清空），也**严禁**被 Android Auto Backup 或换机迁移（D2D）备份。
- **严禁**让大视频播放或连续滑动数千张照片驱逐已缓存的缩略图（必须通过路划分隔离 + 抗扫描 S3-FIFO/SLRU 淘汰策略保护）。
- **严禁**破坏现有 `isOnline = 0` 的数据库语义不变量（AI 管线、导出、回收站隔离以及 `OnlineVisibilityAndTrashExclusionDaoTest`、`Tier1SyncAndCoexistenceRequirementsTest` 等既有测试仍依赖该语义）。

---

## 3. 备选方案权衡与用户决策

| 方案 | 核心思路 | 优点 | 缺点 | 结论 |
| --- | --- | --- | --- | --- |
| **方案 A** | 多级缓存（L1 RAM + L2 `filesDir` 三路持久化大缓存）+ S3-FIFO 抗扫描淘汰 + SMB QoS 优先级通道 + Media3 `SimpleCache` + 零跳动网格 + 离线缓存预览 | 彻底解决跳动、重复加载、开图慢和视频反复缓冲；天然支持离线预览 | 改动面较广，需新增 Room 表（v38）与缓存管理器 | **用户已选定** |
| **方案 B** | 仅修复缩略图持久化（1–2 GB）与网格稳定性，不做原图/视频大缓存与 QoS 通道 | 改动小、风险低 | 无法解决大图打开长尾等待、视频无缓存与离线原图/视频预览 | 未选 |
| **方案 C** | 将选定远程目录做本地全量镜像同步 | 离线体验完全等同本地 | 重复占用 NAS 空间、后台带宽/电量开销大、管理心智重 | 未选 |

---

## 4. 架构与组件详细设计

### 4.1 持久化目录布局、备份排除与 `FileProvider`

缓存根目录统一置于持久化内部存储 `File(context.filesDir, "remote_cache/")`（不受 `cacheDir` 自动回收影响）。Way 1 与 Way 2 采用 2 位十六进制分片子目录（`<ab>/`），避免 15 万+ 文件时单目录遍历退化：

```text
filesDir/remote_cache/
├── thumbs/<ab>/<sha256>.webp        # Way 1: 远程 grid (256px) / preview (1280px) / faces WebP
├── originals/<ab>/<sha256>.<ext>    # Way 2: 远程原图 (Viewer / Telephoto / Share / OCR / FaceSwap)
└── video/                           # Way 3: Media3 SimpleCache 专属目录 (独立索引数据库)
```

- **备份排除（Manifest 与 XML）**：
  - 新增 `app/src/main/res/xml/backup_rules.xml` 与 `app/src/main/res/xml/data_extraction_rules.xml`，显式排除 `<exclude domain="file" path="remote_cache/" />`。
  - 在 `app/src/main/AndroidManifest.xml` 的 `<application>` 上挂接 `android:fullBackupContent="@xml/backup_rules"` 与 `android:dataExtractionRules="@xml/data_extraction_rules"`。
- **零拷贝分享路径**：
  - 在 `app/src/main/res/xml/file_provider_paths.xml` 中增加 `<files-path name="remote_cache_originals" path="remote_cache/originals/" />`，使分享意图可直接复用 Way 2 已缓存原图。

---

### 4.2 动态容量预算、`StatFs` 安全水位与路划分（`RemoteCacheBudgetPolicy`）

在 `ExternalVolumePreferencesStore`（DataStore `local_album_external_volumes`）新增：
- `remoteCacheMaxBytes: Long`：默认 `8 GiB`（`8L * 1024 * 1024 * 1024`），不设预设档位，由用户直接输入 GB 数值（校验下限 `>= 1 GB`，运行时有效上限由 `StatFs` 安全水位钳位）。
- `remoteCacheThumbCapBytes: Long`：默认 `6 GiB`（`6L * 1024 * 1024 * 1024`），由用户自定义缩略图路硬上限（支持小数 GB 输入，校验下限 `>= 256 MiB` / `0.25 GB`，无固定写死上限）。
- 三路分配比例（总和恒为 `100`，读写时安全归一化）：
  - `remoteCacheThumbPercent: Int`：默认 `15`（允许范围 `5..50`）
  - `remoteCacheOriginalPercent: Int`：默认 `40`（允许范围 `10..80`）
  - `remoteCacheVideoPercent: Int`：默认 `45`（允许范围 `10..80`）
- `allowOfflineCachedBrowse: Boolean`：默认 `true`（断连后允许继续浏览已索引远程条目及本地缓存预览）。

**动态安全水位计算**（基于 `StatFs(filesDir.absolutePath)`）：
```kotlin
reserveFreeBytes = maxOf(2 GiB, (statFs.totalBytes * 0.10).toLong())
diskAllowed = (currentCacheUsedBytes + statFs.availableBytes - reserveFreeBytes).coerceAtLeast(0L)
effectiveTotal = minOf(userMaxBytes, diskAllowed)
```

**三路容量配额（Way Partitioning）**：
缩略图路使用用户自定义的 `remoteCacheThumbCapBytes` 作为硬上限（最小 `256 MiB`，软下限 `minOf(256 MiB, effectiveTotal)`）；同时对 `effectiveTotal` 取 `minOf` 确保即使 `effectiveTotal < 256 MiB` 也满足 `min <= max`。当缩略图比例对应的配额超过用户设定的缩略图上限时，**溢出部分按原图/视频块设定比例自动重新分配**，不浪费任何预算：
```kotlin
val userThumbCap = userThumbCapBytes.coerceAtLeast(256 MiB)
val rawWay1 = (effectiveTotal * thumbPercent) / 100L
val way1Ceiling = rawWay1.coerceIn(
    minOf(256 MiB, effectiveTotal),
    minOf(userThumbCap, effectiveTotal),
)
val remaining = (effectiveTotal - way1Ceiling).coerceAtLeast(0L)
val origPlusVid = (originalPercent + videoPercent).coerceAtLeast(1)
val way2Ceiling = (remaining * originalPercent) / origPlusVid
val way3Ceiling = (remaining - way2Ceiling).coerceAtLeast(0L)
```
（例如默认比例 `15% / 40% / 45%` 且默认缩略图上限 `6 GiB`、总预算 `40 GiB` 时：Way 1 缩略图恰为 `6 GiB`（约 15 万–25 万张 WebP），剩余 `34 GiB` 按 `40:45` 分为 Way 2 原图约 `16 GiB`、Way 3 视频块约 `18 GiB`；若用户将缩略图上限改为 `10 GiB` 或 `2 GiB`，配额与溢出回流即时重新计算。）

**单文件准入上限（防止单个超大文件冲垮整路缓存）**：
- 交互式查看器 / 分享写入 Way 2：`<= minOf(512 MiB, way2Ceiling / 2)`；超过上限的文件直接流式读取，不落盘替换半个缓存。
- 后台 `ThumbnailWorker` / `PortableMediaCoilFetcher` 在缩略图回退解码时顺带晋升原图到 Way 2：`<= minOf(64 MiB, way2Ceiling / 4)`。

**紧急回收顺序**（当 `statFs.availableBytes < reserveFreeBytes` 或用户调小预算时）：
1. Way 3（`VIDEO`） → 2. Way 2（`ORIGINALS`） → 3. Way 1（`THUMBS`）。

---

### 4.3 缓存索引表（Room v37 → v38）与抗扫描 S3-FIFO / SLRU 淘汰

- 将 `AppDatabase` 从 `version = 37` 升级到 `38`，新增 `MIGRATION_37_38` 并导出 `app/schemas/.../38.json`。
- 新增实体 `RemoteCacheEntryEntity`（表名 `remote_cache_entries`）与 `RemoteCacheDao`：
  - `cacheKey TEXT PRIMARY KEY`（稳定标识，不含 `mediaKey` 以保证 UI 调用方与 `ThumbnailWorker` 零 SQLite 直接命中：Way 1 为 `"thumb:{sizeClass}:{faceKey}:{extPath}"`、Way 2 为 `"orig:{extPath}"` 的 SHA-256 十六进制串；`mediaKey` 仅在 L2 未命中时作为拉取 `.localalbum/thumbs/...webp` 的提示）
  - `extPath TEXT NOT NULL`
  - `libraryId TEXT NOT NULL`
  - `way TEXT NOT NULL`（`"THUMBS"` 或 `"ORIGINALS"`）
  - `sizeClass TEXT NOT NULL`（`"grid"` / `"preview"` / `"faces"` / `"original"`）
  - `relFilePath TEXT NOT NULL`（如 `"ab/<sha256>.webp"`）
  - `byteSize INTEGER NOT NULL`
  - `remoteSize INTEGER NOT NULL DEFAULT -1`
  - `remoteModifiedAtMs INTEGER NOT NULL DEFAULT -1`
  - `queueTier INTEGER NOT NULL DEFAULT 0`（`0` = Probation 观察队列，`1` = Protected 保护队列）
  - `hitCount INTEGER NOT NULL DEFAULT 0`
  - `createdAtMs INTEGER NOT NULL`
  - `lastAccessAtMs INTEGER NOT NULL`
  - `lastValidatedAtMs INTEGER NOT NULL`
  - `state TEXT NOT NULL DEFAULT 'READY'`（`'READY'` / `'EVICTING'` / `'DELETE_RETRY'`）
  - 索引：`(way, state, queueTier, lastAccessAtMs)`、`(libraryId)`、`(extPath)`

**内存热路径**：
- `RemoteCacheManager` 在启动后异步一次性将所有 `state = 'READY'` 行加载到 `ConcurrentHashMap<String, CacheIndexEntry>`（由 `CompletableDeferred` 保护初始化时序）。
- L2 命中检查与文件路径解析**纯内存完成，零 SQLite 阻塞**；访问时间 `lastAccessAtMs` 与 `hitCount` 变更通过防抖批量写回（每 5 秒或累计 64 次命中 flush 一次）。

**抗扫描淘汰策略（Way 1 与 Way 2 各自独立执行 S3-FIFO / SLRU）**：
- 新写入条目进入 **Probation（`queueTier = 0`，占该路预算 20%）**。
- 满足以下任一条件时晋升到 **Protected（`queueTier = 1`，占该路预算 80%）**：
  1. 距上次访问超过 30s 的第二次命中（防止单次快速滑过误晋升）；
  2. 用户在查看器中显式打开（`INTERACTIVE` 打开原图）。
- 当该路超出预算时，优先淘汰 `Probation` 中最旧且超过 2 分钟近期保护期的条目；若 `Probation` 仍不足以释放空间，再从 `Protected` 最旧端降级/淘汰。
- 启动后在后台对 `thumbs/` 与 `originals/` 做一次孤儿对账：清理磁盘上不在索引内的 `.tmp` / 孤儿文件，并删除索引中磁盘文件已丢失的记录。**`video/` 目录由 Media3 `SimpleCache` 独立管理，绝不参与 Way 1/2 的孤儿清理。**
- **旧版 `cacheDir` 升级一次性清理**：升级后首次启动在后台 IO 幂等删除废弃的 `cacheDir/ext_share/`，并清理 `thumbnail_cache_entries` 与 `cacheDir/thumbnails/` 中遗留的 `ext://` 行与文件（保留本机非 `ext://` 缩略图不动），无需迁移旧缓存文件。

---

### 4.4 Single-Flight 去重、惰性一致性（0-RTT）与 `ExternalShareCache` 收敛

**Single-Flight 请求合并（引用计数取消）**：
- `RemoteCacheManager` 维护 `ConcurrentHashMap<String, InFlightDownload>`。同一 `cacheKey` 的并发请求（如 `ZoomableAsyncImage`、`PortableSubSamplingImageSource`、邻近预取、分享）共享**同一条** SMB 下载流。
- 维护等待者计数 `waiterCount`：仅当 `waiterCount` 归零时才取消底层 SMB 下载（快速划走时立即中止无用预取；而当用户正好划进正在预取的图时，直接接管同一条在飞任务）。
- 落盘写入 `.tmp_<uuid>` 后，优先通过 `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)` 原子提交（失败时回退为 `REPLACE_EXISTING`）。

**惰性一致性（Lazy Coherence，命中 0-RTT）**：
- 缓存命中时**立即**返回本地 `File`，不做任何同步网络 `stat()`（在线与离线均可秒开）。
- 当卷在线且 `(now - lastValidatedAtMs) > REVALIDATE_TTL_MS`（原图 `10 min`，缩略图 `30 min`）时，异步投递一个 `BACKGROUND` 优先级的 `stat()` 校验任务；若远端 `byteSize` / `modifiedAtMs` 变更或返回 `FileNotFoundException`，则标记失效并删除本地缓存文件。
- 主动失效：`PortableSnapshotSyncEngine` 与 `PortableExternalDiscovery` 在检测到远端文件变更或删除时，调用 `remoteCacheManager.invalidatePaths(changedPaths)` 主动清理受影响条目。

**`ExternalShareCache` 收敛为 Way 2 门面**：
- 将 `ExternalShareCache` 重构为委托 `RemoteCacheManager` Way 2（`originals/`）的轻量门面，保留全部现有公开方法（`getOrFetch`、`evictByPrefix`、`evictAll`、`currentTotalBytes`、`cachedFileCount`），使 `InSwapperPlugin`、`FaceSwapViewModel`、`UiCommon`、`AlbumRepository`、`PortableSubSamplingImageSource` 零侵入切换。
- 新增 `getCachedIfPresent(extPath: String): File?`（纯本地零网络检查），供离线分享、离线 OCR 守卫与查看器判断原图是否已缓存。

---

### 4.5 L1 RAM 调优、`PortableMediaCoilFetcher`（L2 优先 + 负缓存 + 原图晋升）

**L1 RAM（`LocalAlbumApplication.kt`）**：
- 移除 `TRIM_MEMORY_UI_HIDDEN` 时无条件 `memoryCache?.clear()` 的逻辑，切出应用后回到前台仍可瞬间命中内存缩略图。
- 仅在 `TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_COMPLETE` 时清空全部内存缓存；在 `TRIM_MEMORY_RUNNING_LOW` / `TRIM_MEMORY_BACKGROUND` 时调用 `memoryCache?.trimMemory(level)` 按系统水位比例回收。

**`PortableMediaCoilFetcher.kt`（L2 优先与离线感知）**：
1. **最优先查 L2（在获取 `StorageBackend` 之前）**：
   - `grid` / `preview` / `faces` 以及 `.localalbum/...` 直链元资源（如人脸头像 `.webp`）→ 统一查 `RemoteCacheManager` Way 1（`thumbs/`，其中 `.localalbum/...` 按 `sizeClass = "faces"` 入库，不再双写进易失的 `cacheDir/coil_image_cache`）；
   - `SIZE_ORIGINAL` → 查 `RemoteCacheManager` Way 2（`originals/`）。
   - **命中**：直接返回 `ImageSource(file = file.toOkioPath(), fileSystem = FileSystem.SYSTEM, ...)` 与 `DataSource.DISK`。既完全离线可用，又让 `SIZE_ORIGINAL` 具备真实本地文件句柄以支持 Telephoto `BitmapRegionDecoder` 分块子采样缩放。
2. **L2 未命中且 `backend == null`（卷离线）**：
   - 抛出带类型的 `RemoteMediaOfflineUncachedException(extPath, libraryId, sizeClass)`（继承自 `IOException`），供网格与查看器区分「离线未缓存」与「文件损坏」。
3. **L2 未命中且卷在线**：
   - **缺失缩略图负缓存（Negative Thumb Cache）**：在内存中维护有界 TTL 缓存（默认 `5 min`，卷重新同步/重挂时清空），记录远程 `.localalbum/thumbs/...webp` 已明确返回 `FileNotFoundException` 的 `(libraryId, sizeClass, mediaKey)`，避免滑动时重复发起无意义的 SMB `ENOENT` RTT。
   - **回退解码全链路落盘 + 原图顺带晋升**：
     - 图片缩略图回退：先查 Way 2 是否已有原图；若无，通过 Single-Flight 下载原图到临时文件 → 解码出 `256px` / `1280px` WebP 原子写入 Way 1 → 若原图大小 `<= minOf(64 MiB, way2Ceiling / 4)`，将该临时文件**顺带晋升**写入 Way 2（消除原 `MediaSource.kt:1121` 解码完立刻删原图的浪费）。
     - 视频缩略图回退：通过 `StorageMediaDataSource` + `MediaMetadataRetriever` 抽取关键帧 → 编码 WebP 写入 Way 1（后续永不重复抽帧解码）。
     - `SIZE_ORIGINAL`：以 `INTERACTIVE` 优先级调用 `RemoteCacheManager.getOrFetchOriginal(extPath)` 写入 Way 2，并返回基于 `File` 的 `ImageSource`。

**`MediaSource.generateExternalThumbnailResult`（`ThumbnailWorker`）**：
- 在 `SmbPriorityContext(SmbIoPriority.BACKGROUND)` 上下文中执行。
- 远程拉取或回退解码得到的缩略图统一写入 `RemoteCacheManager` Way 1；回退下载的图片原图若满足大小上限同样晋升到 Way 2。

---

### 4.6 SMB QoS 三级优先级调度（`SmbConnectionPool.kt`）

- 新增优先级上下文元素：
  ```kotlin
  enum class SmbIoPriority { INTERACTIVE, PREFETCH, BACKGROUND }
  class SmbPriorityContext(val priority: SmbIoPriority) : AbstractCoroutineContextElement(SmbPriorityContext)
  ```
- `SmbConnectionPool.acquireLease` 与 `withSession` 自动从 `coroutineContext[SmbPriorityContext]` 读取优先级（缺省 `INTERACTIVE`），无需修改 40+ 个 `StorageBackend` 接口方法签名。
- 将 `SharePool` 原有的无优先级 FIFO `Semaphore(6)` 替换为支持协程取消安全唤醒的 **`PriorityPermitGate`**：
  - `SmbPoolConfig.forMobileRuntime()`：`maxSessionsPerShare = 8`、`interactiveReservedPermits = 4`（即后台最多占 `4` 路）、`prefetchInteractiveHeadroom = 2`（即预取最多占 `6` 路）、交互最高可突发用满全部 `8` 路。
  - 若测试配置较小的 `maxSessionsPerShare`（如 `2`），自动钳位 `maxBackground = maxOf(1, maxSessions / 2)`、`maxPrefetch = maxOf(1, maxSessions - 1)`，防止死锁。
  - 严格按 `interactiveWaiters` → `prefetchWaiters` → `backgroundWaiters` 顺序放行；交互与预取可借用空闲的后台许可，反之严禁。
- 调用方分级映射：
  - `INTERACTIVE`：查看器 `SIZE_ORIGINAL`、ExoPlayer `SeekableStorageDataSource`、当前可见网格 `PortableMediaCoilFetcher`、用户触发的分享 / OCR / 换脸。
  - `PREFETCH`：查看器邻近 `±2` 图片与 `±1` 视频头部预取。
  - `BACKGROUND`：`ThumbnailWorker`、`PortableExternalDiscovery`、`PortableSnapshotSyncEngine`、惰性一致性异步 `stat()` 校验。

---

### 4.7 Way 3 视频分块缓存与步长预读（`RemoteVideoCache` & `SeekableStorageDataSource`）

**`RemoteVideoCache`（`AppContainer` 单例）**：
- 在 `filesDir/remote_cache/video/` 上管理 Media3 `SimpleCache`，使用 `StandaloneDatabaseProvider(appContext)`。
- 实现自定义 `DynamicBudgetLruEvictor`（实现 `CacheEvictor`），支持在用户修改容量或 `StatFs` 安全水位收紧时**热更新** `maxBytes` 并即时裁剪。
- 复用 `MediaViewerScreen.kt:1379` 已设置的 `customCacheKey = filePath`（即 `ext://<libraryId>/<relPath>`）。
- 播放链路采用 `CacheDataSource.Factory` 包装上游 `SeekableStorageDataSource.Factory`，配置 `CacheDataSink.Factory().setFragmentSize(2L * 1024 * 1024)`（`2 MiB` 分片）与 `FileDataSource.Factory()` 读取本地缓存块。
- 暴露能力：`usedBytes(): Long`、`evictLibrary(libraryId)`、`evictAll()`、`removeResource(extPath)`、`getCachedBytes(extPath, totalBytes): Long`、`prefetchHeader(extPath, fileSize)`（在 `SmbIoPriority.PREFETCH` 下通过 `CacheWriter` 预拉取头部 `2 MiB`，并在 `fileSize > 3 MiB` 时预拉尾部 `512 KiB` 以覆盖尾部 `moov` atom）。

**`SeekableStorageDataSource` 升级**：
- 块大小 `BLOCK_SIZE`：`256 KiB` → `512 KiB`；单流内存 LRU `MAX_CACHED_BLOCKS`：`4` → `8`（共 `4 MiB`）。
- 新增串行化异步**步长预读（Stride Prefetcher）**：当检测到连续顺序读取（`blockIndex == lastBlockIndex + 1`）时，在后台 IO 协程预读 `blockIndex + 1` 与 `blockIndex + 2`；使用每个 reader 专属的 `ReentrantLock` 串行化 `smbj` `readAt` 调用，实现网络传输与 ExoPlayer 解码流水线重叠。
- 当远端离线（`backend == null`）时抛出 `RemoteMediaOfflineUncachedException`，使播放器能准确区分离线未缓存状态。

---

### 4.8 零跳动网格与 SMB 断连宽限窗口

1. **Paging 稳定性（控制改动半径）**：
   - 在 `AlbumRepository.kt` 中**新增**专用的 `gridMediaPagingConfig`：`enablePlaceholders = true`、`pageSize = 60`、`prefetchDistance = 40`、`initialLoadSize = 120`、`maxSize = 600`，供主时间线（`pagedMedia`）与目录浏览（`pagedMediaForDirectory`）使用；其余 5 个专用 Pager（Favorites、Trash、FaceCluster、Search、CustomAlbum）暂时保留原有 `mediaPagingConfig`（`enablePlaceholders = false`），避免跨无关页面扩大空占位改动面。
   - `TimelineScreen.kt` 与 `AlbumDetailScreen.kt` 对 `null` 占位槽位渲染固定 `aspectRatio(1f)` 的 `surfaceVariant` 占位方块，并移除分页媒体网格单元格上的 `Modifier.animateItem()`，避免 Room 差量刷新引发弹簧位移跳动。
2. **稳定 Coil 缓存键与外置缩略图彻底解耦（防止 `THUMBNAIL_REPAIR` 死循环）**：
   - `MediaGridCell.kt` 新增 `canonicalKey: String = path`（由 `item.filePath` 传入）。对于 `ext://` 条目，始终将 `path` 固定为 `item.filePath`，且 `memoryCacheKey` 固定为 `"grid:$thumbnailSizePx:${item.filePath}"`（绝不随 `thumbnailPath` 填充而变化）；本地条目的 `memoryCacheKey` 同样以 `canonicalKey` 固定。
   - `ext://`（`libraryId IS NOT NULL`）缩略图完全由 `RemoteCacheManager` Way 1 托管：
     - `ThumbnailWorker` / `ThumbnailTaskDao` 处理 `ext://` 条目时，仅将缩略图发布到 Way 1 并将 `thumbnail_tasks` 标记为 `DONE`，**不再**写入 `thumbnail_cache_entries`，也**不再**更新 `media_items.thumbnailPath` 或触发 `home_media_snapshot` 失效风暴。
     - `ThumbnailTaskDao.countCurrentGridGaps()`、`reactivateCurrentDoneGridForRepair()` 与 `MediaDao.getMediaMissingThumbnails` 显式排除 `libraryId IS NOT NULL`（防止 `LibraryPipelineCoordinator` 误触发 `THUMBNAIL_REPAIR` 死循环）。
     - `app/src/main/java/com/renyxin/localalbum/core/image/AnalysisBitmapResolver.kt` 对 `ext://` 路径优先查询 `RemoteCacheManager` Way 1（`preview`/`grid`），再回退 Way 2（`originals`）。
3. **SMB 断连宽限窗口与 `onWifiLost` 区分（`VolumeMountMonitor.kt`）**：
   - 仅针对**已在线的 SMB 卷**（不影响首次挂载探测、用户手动断开、USB 拔出）：在网络可达性不明确时（如单次传输错误或 AP 漫游期间仍有活跃网络），要求连续 `smbDisconnectGraceAttempts = 3` 次探测失败、间隔 `smbDisconnectGraceIntervalMs = 3_000L`（合计约 6–9 秒）后才执行 `handleDisconnect`（参数支持构造注入，便于单元测试快速执行）。
   - 对于 `onWifiLost()`：当设备完全无任何活跃网络（如用户主动关闭 Wi-Fi / 开启飞行模式）时，立即提交 `MountSignal.Disconnect` 以零延迟进入离线预览体验；若仍存在其他活跃网络（如切换 AP 或 VPN 路由），则提交 `MountSignal.ProbeAndMount` 走上述 3 次失败宽限窗口。
   - `onTransportFailure` 触发重探时仅驱逐空闲/损坏会话（`closeActive = false`），避免瞬时抖动切断其他健康流。

---

### 4.9 离线缓存预览与未缓存点击提醒 UX

**保留数据库 `isOnline = 0` 不变量**：
- `VolumeMountMonitor.handleDisconnect` **继续**将 `library_volumes.isOnline`、`media_items.isOnline`、`home_media_snapshot.isOnline` 置为 `0`，确保 AI 管线、导出、回收站及既有底层 DAO 测试语义不变。
- 为面向用户的**全部浏览与统计查询**（`HomeMediaSnapshotDao.pagingSource`/`count`、`DirectoryMediaQueryMapper`、`MediaDao` 目录/收藏/搜索/人脸聚类/统计、`AlbumSnapshotDao` 与 `albumTree`、`CustomAlbumDao.observeVisibleAlbums`/`observeDirectStats`/`observeSubtreeCounts` 及明细）新增 `includeOfflineExternal: Boolean = false` 参数，保持展示数量与可见条目完全一致。当为 `true` 时，查询条件放宽为（使用显式外层表别名 `t`，避免子查询自匹配）：
  ```sql
  t.isOnline = 1 OR (
      t.libraryId IS NOT NULL
      AND NOT EXISTS (
          SELECT 1 FROM library_volumes v
          WHERE v.libraryId = t.libraryId AND v.clearThumbsOnDisconnect = 1
      )
  )
  ```
- **`clearThumbsOnDisconnect` 与默认策略语义**：
  - `prefs.clearThumbsOnDisconnectDefault` **仅作为新增挂载卷时的初始默认值**写入 `library_volumes.clearThumbsOnDisconnect`，不再在 `VolumeMountMonitor.handleDisconnect` 中动态与单卷开关做 OR（避免用户已为某卷关闭断连清空却仍被全局默认覆盖）。
  - 当单卷 `volume.clearThumbsOnDisconnect = 1` 且断连时，`clearExternalCache(libraryId)` 必须清理该卷在**全部三路**的缓存（Way 1 `thumbs` + Way 2 `originals` + Way 3 `SimpleCache` 视频块），并仅按该卷前缀定向移除 Coil `memoryCache` 中属于该卷的条目（避免误清本机或其他在线卷的内存缓存）。
- 在领域模型 `MediaItem` 新增 `val isOnline: Boolean = true`（默认值兼容现有全部调用点）。
- `AlbumRepository` 将 `externalVolumePreferencesStore.allowOfflineCachedBrowse`（默认 `true`）注入上述浏览与统计查询。由于断连/重连前后 `home_media_snapshot` 返回的排序条目集合完全一致，断 Wi-Fi 瞬间**零网格跳动**。
- **既有测试同步更新**：`VolumeMountMonitorTest.kt:529` 调整为分别验证 `allowOfflineCachedBrowse = false`（断连后 `albumTree` 为空）与 `true`（断连后保留离线预览目录且不丢行）。

**网格离线表现**：
- 已缓存缩略图的远程条目在离线时无多余噪音角标，保持干净浏览体验。
- 未缓存且离线拉取抛出 `RemoteMediaOfflineUncachedException` 的网格瓷砖，渲染温和的静音灰底 `Icons.Outlined.CloudOff` 占位（不再使用表达「损坏」的 `Icons.Outlined.BrokenImage`）。
- 离线远程相册标题栏显示轻量的 `"离线预览"` 状态标签。

**查看器离线与未缓存点击提醒（`MediaViewerScreen.kt`）**：
- **图片 — 原图已缓存（Way 2 命中）**：完全离线高清缩放与分块子采样。
- **图片 — 原图未缓存，但有缓存预览（Way 1 `preview`/`grid` 命中）**：全屏显示缓存预览图（可缩放，不黑屏不报错），叠加克制的非阻塞胶囊提示：`"远程存储已离线 · 当前为本地缓存预览，原图尚未缓存"` + `"重试连接"` 按钮。
- **图片 — 原图与缩略图均未缓存**：居中温和空态卡片（`CloudOff` 图标 + 文件名 + `"远程存储已离线，该图片尚未缓存到本地"` + `"连接远程存储后即可查看原图"` + `"重新检测连接"` 按钮，触发 `triggerVolumeSyncNow(libraryId)`）。
- **视频 — 离线**：
  - 若有 Way 1 缓存海报则正常显示海报；若无缓存片段，海报叠加轻量 `"离线 · 未缓存"` 徽标。
  - 点击播放且离线无缓存（`videoCache.getCachedBytes(extPath, fileSize) == 0L`）：立即展示清晰覆盖提示 `"远程存储已离线，该视频尚未缓存到本地，连接远程存储后即可播放"` + `"重新检测连接"` 按钮（不陷入无效转圈）。
  - 若已缓存部分或全部视频块：直接从 `SimpleCache` 流畅播放；若播到未缓存区间抛出 `RemoteMediaOfflineUncachedException`，干净暂停并提示 `"已播放完本地缓存片段 · 远程存储已离线，剩余部分未缓存"` + `"重新检测连接"`。

**查看器邻近预取（`MediaViewerScreen.kt`）**：
- `LaunchedEffect(safeCurrentPage, mediaItems.itemCount)`（防抖 `120ms`，跳过离线卷）：
  - `±2` 张图片：以 `SmbIoPriority.PREFETCH` 预热 Way 1 `preview` 与 Way 2 `original`（单图 `<= 32 MiB`）。
  - `±1` 个视频：通过 `RemoteVideoCache.prefetchHeader` 预热头部 `2 MiB` 与尾部 `512 KiB`。

**离线操作守卫**：
- 删除：离线时按钮呈禁用态，点击 Toast 提示 `"远程存储已离线，连接后才能删除远程文件"`。
- 分享：仅当 `externalShareCache.getCachedIfPresent(filePath) != null` 时放行离线分享；否则 Toast 提示 `"远程存储已离线，原图尚未缓存，暂无法分享"`。
- 按需 OCR：仅当已有 `item.ocrText` 或 Way 2 原图已缓存时放行离线识别；否则 Toast 提示 `"远程存储已离线，原图尚未缓存，暂无法离线识别文字"`。

---

### 4.10 设置与可观测性 UI（`ScanRootsSection.kt`）

在「设置 → 扫描目录 / 外置卷」中新增 **「远程缓存与离线预览」** 卡片：
- 三路堆叠占用进度条（缩略图 / 原图 / 视频块），实时显示各路容量（MB/GB）以及「当前有效预算 / 用户设定上限」（当被 `StatFs` 安全水位钳位时给出明确说明）。
- **总容量上限与缩略图上限输入**（不设预设档位）：
  - **总缓存上限 (GB)**：数字输入框直接填写（失焦或点击确认生效，校验 `>= 1 GB`），下方实时提示设备当前可用空间与 `StatFs` 安全预留说明。
  - **缩略图上限 (GB)**：与总上限并排/紧邻提供数字输入框（默认 `6`，支持小数输入，校验 `>= 0.25 GB`）。
- **三路分配比例调节器**（置于堆叠进度条下方）：
  - 三条联动滑块：**缩略图**（`5%–50%`）、**原图**（`10%–80%`）、**视频块**（`10%–80%`），拖动任一滑块时在边界内按比例自动调整其余两路，保持总和恒为 `100%`。
  - 实时预览每一路计算出的实际配额（GB/MB）；当缩略图按比例计算的配额触及用户设定的上限时，动态提示「缩略图已达上限（X GB），多余配额已自动分配给原图与视频块」。
  - 提供 `"恢复默认比例 (15% / 40% / 45%)"` 快捷按钮。
- 开关：**「离线时允许浏览已缓存远程媒体」**（`allowOfflineCachedBrowse`，默认开启）。
- 分路/全量清理按钮（`清理视频缓存` / `清理原图缓存` / `清空全部远程缓存`），带二次确认弹窗。
- 更新单卷已有开关文案为：`"此卷断连时清空本地缓存并隐藏条目"`，消除语义歧义。

---

## 5. 分阶段实施路线与验证计划

### 实施阶段
1. **阶段 1 — L2 缓存核心与 Schema v38**：`RemoteCacheBudgetPolicy`、`RemoteCacheEntryEntity`/`RemoteCacheDao`、`MIGRATION_37_38` + `38.json`、`RemoteCacheManager`（内存索引、S3-FIFO、Single-Flight、惰性一致性、孤儿对账）、`ExternalShareCache` 收敛、`backup_rules.xml` / `data_extraction_rules.xml` / `file_provider_paths.xml`、`ExternalVolumePreferencesStore` 偏好项。
2. **阶段 2 — SMB QoS 优先级通道与断连宽限窗口**：`SmbIoPriority` / `SmbPriorityContext`、`PriorityPermitGate`、`SmbConnectionPool` 改造、`VolumeMountMonitor` 3 次失败宽限窗口。
3. **阶段 3 — Coil L2 优先、L1 保留与零跳动网格**：`LocalAlbumApplication` `onTrimMemory` 优化、`PortableMediaCoilFetcher` L2 优先（含 `.localalbum/` 元资源入 Way 1）+ 负缓存 + 回退落盘与原图晋升、`MediaSource.generateExternalThumbnailResult` 写入 Way 1/2、`ThumbnailTaskDao`（`countCurrentGridGaps`/`reactivateCurrentDoneGridForRepair`）与 `AnalysisBitmapResolver` 外置缩略图解耦、升级一次性清理 `cacheDir/ext_share/` 与遗留 `ext://` 缩略图、独立 `gridMediaPagingConfig(enablePlaceholders = true)`、`TimelineScreen` / `AlbumDetailScreen` 去 `animateItem()` + 占位方块、`MediaGridCell` 稳定 `canonicalKey`。
4. **阶段 4 — Way 3 视频 `SimpleCache` 与预读/预取**：`RemoteVideoCache` + `DynamicBudgetLruEvictor`、`SeekableStorageDataSource` `512 KiB × 8` + 串行化步长预读、查看器 `±2` 图片 / `±1` 视频预取。
5. **阶段 5 — 离线预览 SQL、查看器提示 UX 与设置面板**：`includeOfflineExternal` 浏览查询扩展、`MediaItem.isOnline`、`MediaGridCell` `CloudOff` 占位、`MediaViewerScreen` 离线预览与未缓存提示/重连/操作守卫、`ScanRootsSection` 远程缓存管理卡片。

### 验证标准
- **自动化构建与测试**：
  - `./gradlew testFullDebugUnitTest testLiteDebugUnitTest` 全部通过（重点覆盖：`RemoteCacheBudgetPolicy` 水位/分路计算、S3-FIFO 抗扫描淘汰、Single-Flight 并发与引用计数取消、`PriorityPermitGate` 优先级抢占与取消安全、`VolumeMountMonitor` 宽限窗口、既有 `OnlineVisibilityAndTrashExclusionDaoTest` 与 `Tier1SyncAndCoexistenceRequirementsTest` 零回归）。
  - `./gradlew assembleFullDebug assembleLiteDebug` 构建通过，且确认 `app/schemas/.../38.json` 已正确导出并与 `MIGRATION_37_38` 一致。
- **真机/人工验收清单**：
  1. 挂载含大量未预生成缩略图的 SMB 共享，快速上下滑动时间线：网格位置零跳动、已显示缩略图零闪灰。
  2. 切出应用再切回、强杀应用冷重启后重新打开：已浏览过的缩略图直接从 L1/L2 秒开，零重复 SMB 拉取。
  3. 后台缩略图任务运行时点击大图与视频：交互请求优先通过 QoS 通道，延迟稳定低位；连续拖动视频进度条与二次播放命中 `SimpleCache`。
  4. 浏览若干图片与视频后关闭手机 Wi-Fi（离线）：
     - 已索引远程条目不消失、不跳动；
     - 已缓存缩略图与原图/视频片段可正常离线浏览、缩放与播放；
     - 点击未缓存原图的图片（有/无缓存预览）及未缓存视频时，出现清晰的离线提示与「重新检测连接」按钮，无坏图或卡死转圈；
     - 离线删除/未缓存分享/未缓存 OCR 被温和拦截并提示。
  5. 在设置页手动输入自定义 GB 总上限（如 `40`）与缩略图上限（如 `2 GB` / `10 GB`），拖动三路分配比例滑块（验证缩略图超过自定义上限时溢出自动回流至原图/视频块，以及恢复默认比例 `15% / 40% / 45%`），并执行分路清理，实时占用条与 `StatFs` 保护说明准确更新。
