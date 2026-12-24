# 精选推荐重构：多信号语义发现引擎与二维象限偏好设计

- **日期**：2026-12-23
- **状态**：待用户审批（已通过 Builder Check 核查并补齐 6 项工程决策）
- **范围**：项目 2（独立于项目 1「远程挂载三级大缓存 + 零跳动网格 + 离线缓存预览」，在项目 1 已完成的 Room v38 底座上增量演进至 Room v39）

---

## 1. 意图、目标、非目标、反目标与硬约束

### 1.1 核心意图（Why）
当图库包含数万到数十万张图片和视频（本地 + 远程 NAS）时，现有「精选推荐」存在四个结构性问题：
1. **大量凑数内容**：`WHOLE_ALBUM` 实质只是文件夹重推；`RecommendationFileRotator` 强行要求一轮覆盖整库，刷几次后满屏都是按 20 张硬切的「图库轮换」，且未过滤截图、文档与连拍废片。
2. **语义向量严重闲置**：后台 `SemanticClusterMaintenanceWorker` 仅从最多 2,048 张样本里硬切 ≤8 个大簇、标题空洞（如「语义主题 1」）；跨目录事件聚合实际未使用向量；从未基于用户点击/收藏/标签用向量挖掘相似内容。
3. **交互路径冗长、信号缺失**：用户无法在精选页直接平铺预览图片和视频，也没有本地隐式行为记录（点击、停留、观看比例、曝光防疲劳、不感兴趣负反馈）和直觉化的偏好调节手段。
4. **全表加载风险**：`AlbumRepository.rebuildRecommendationPool` 通过 keyset 分页把全库 `MediaItem` 一次性读入堆内存，在 10 万+ 大图库下存在显著内存与耗时压力。

本设计的目标是将「精选推荐」重构为**海量图库的内容发现引擎**——帮助用户高效发现、重新预览散落在本地和远程深处的图片与视频，并让用户通过一个可拖拽的**二维象限图偏好控件**（类似网易云音乐随机偏好调节）随时掌控推荐风格。

### 1.2 目标（Goals）
- **G1 发现优先的双区融合 UI**：顶部横向「精选主题卡」（4~6 张）+ 下方「无限探索网格」（3 列 `MediaGridCell`，直接点开全屏预览并左右滑连刷）。
- **G2 四阶段海量图库推荐漏斗**：多路有界召回（短期会话余弦相似 + 长期多兴趣中心 + 人物/标签/视频专属路 + UCB1 冷门探索 + 离线缓存桥接）→ 卫生过滤 → 多信号精排 → pHash 连拍折叠 + 滑动窗口 MMR 多样性重排。
- **G3 二维象限偏好控件**：横轴 X = `贴合品味 (-1) ↔ 探索冷门 (+1)`，纵轴 Y = `多元混搭 (-1) ↔ 风格聚焦 (+1)`，不依赖文件时间戳（避免混杂来源时间错乱误导）。
- **G4 双向跨模态推荐**：支持图片→图片、图片→视频、视频→图片、视频→视频的余弦相似召回（复用 `video_segment_embeddings` 分段向量）。
- **G5 单遍多查询向量加速**：在 `CompactQuantizedVectorIndex` 上新增 `searchMultiQuery`，单遍扫描 Int8 SQ8 矩阵同时计算所有会话种子、多兴趣中心与负向排斥向量分数。
- **G6 优雅降级与离线一致**：`full` 版发挥完整语义向量 + 人物 + 域分类能力；`lite` 版在零 AI 依赖下平滑降级为画质 + 收藏/标签 + 视频 + 目录探索；离线时严格只推荐本地文件与已在 `remote_cache_entries` 命中 Way-1 (`THUMBS`) 缩略图缓存的远端文件。
- **G7 纯本地隐私可控**：所有点击、停留、曝光与「少推此类」记录仅存本机 Room 数据库，不联网、不随便携归档同步；提供一键「清空浏览与偏好记录」。

### 1.3 非目标（Non-Goals）
- 不引入任何云端推荐服务或遥测上报。
- 不在端侧训练神经网络排序模型（如 MLP / GBDT / 双塔微调）。
- 不改变扫描流水线、模型包规范或项目 1 的远程三级缓存驱逐策略。
- 不要求「推荐一轮必须覆盖整库所有文件」（主推荐流不再使用 `RecommendationFileRotator`）。

### 1.4 反目标（Anti-Goals — 即使功能跑通也算失败）
- 推荐流中连续出现同一次连拍或高度相似的重复图（余弦 > 0.96 未去重）。
- 默认推荐流被截图、文档、白板、低质糊图刷屏。
- 跨不同 `spaceId` 直接比较原始余弦相似度。
- 离线浏览时推入一堆未缓存缩略图的远端灰卡 / `CloudOff` 占位。
- `rebuildRecommendationPool` 或新推荐引擎把整库 10 万+ `MediaEntity` 一次性读进内存。
- `lite` flavor 引入任何 AI 运行时依赖或出现不可点击的空功能/死入口。
- 活跃 CoreScan 扫描期间抢占 I/O 或导致卡顿。

### 1.5 硬约束（Constraints）
- **双 Flavor 隔离**：`app/src/main` 零 AI 运行时依赖；语义向量与人物能力通过现有可空/注入接口或 `EditionConfiguration.features` 门控。
- **Room 迁移约束**：基于项目 1 的 v38（`app/schemas/.../38.json`）升级至 v39（`MIGRATION_38_39` + 导出 `39.json`）。**KSP 导出 schema 时禁止并行跑 `testFullDebugUnitTest` 与 `testLiteDebugUnitTest`，必须顺序执行**。
- **向量空间隔离**：所有向量检索、兴趣中心聚类、负向排斥原型均按 `spaceId` 独立执行；多空间仅通过 RRF（`1 / (60 + rank)`）融合，禁止混比原始余弦值。
- **远程离线语义**：`media_items.isOnline = 0` 的数据库不变量保持不变；离线外部媒体仅当 `ExternalVolumePreferencesStore.allowOfflineCachedBrowse == true`、对应卷 `library_volumes.clearThumbsOnDisconnect = 0`、且在 `remote_cache_entries` 中存在 `way = 'THUMBS' AND state = 'READY'` 记录时，才允许进入离线精选候选集（与既有 `AlbumSnapshotDao` / `MediaDao` / `HomeMediaSnapshotDao` / `CustomAlbumDao` 离线可见规则一致）。

---

## 2. 方案对比与核心决策

### 2.1 页面呈现形态
| 方案 | 描述 | 取舍 | 结论 |
| --- | --- | --- | --- |
| A：纯主题卡片 | 沿用纵向卡片列表，重做卡片内容 | 改动集中，但每次看图都要多跳一层 | 放弃 |
| B：纯探索瀑布流 | 打开直接平铺单图/视频网格 | 预览路径最短，但缺乏成组主题归拢感 | 放弃 |
| **C：双区融合** | **顶部横向精选主题卡（4~6 张）+ 下方无限探索网格（3 列）** | 同时兼顾主题策展与一键直达预览，与 L2 缩略图缓存天然契合 | **采用（用户认可）** |

### 2.2 推荐算法路线
| 方案 | 描述 | 取舍 | 结论 |
| --- | --- | --- | --- |
| 1：单路最近点击近邻 | 取最近点击几张图查余弦 Top-K | 极易连拍刷屏、多兴趣抵消、信息茧房 | 放弃 |
| **2：多兴趣多路召回 + 精排 + MMR + 探索** | 四阶段漏斗（经典工业界召回-精排-重排） | 零训练成本、无冷启动门槛、全本地毫秒级、可解释性强 | **采用（用户认可）** |
| 3：端侧在线训练 MLP 排序模型 | 在本地点击上在线训练小型排序网络 | 单用户早期样本极少易过拟合、调参黑盒 | 放弃 |

### 2.3 二维象限偏好坐标轴
- **横轴 X（-1..+1）**：`贴合品味 (-1)` ↔ `探索冷门 (+1)`。控制多兴趣/会话相似召回权重 vs UCB1 冷门探索配额与新颖度权重。
- **纵轴 Y（-1..+1）**：`多元混搭 (-1)` ↔ `风格聚焦 (+1)`。
  - **为什么不用时间轴（近期 ↔ 尘封）**：用户图库来源混杂（NAS 归档、下载图、历史迁移），时间戳经常失真，作为主偏好轴容易误导。
  - **为什么不用画质轴（精品 ↔ 随性）**：没人会主动拖向低画质糊图；画质固定作为正向质量分。
  - **为什么不用图/视频比例轴**：当图库视频占比偏少或偏多时半个象限易刷空；图片/视频切换改为探索流顶部快捷筛选条（`全部 / 图片 / 视频`）。
  - **选定纵轴优势**：与横轴正交、零时间依赖，且在 `full`（语义簇 + MMR 系数）与 `lite`（目录/标签集中度）上均有直观生效语义。

---

## 3. 数据层与持久化设计（Room v38 → v39 + DataStore + Snapshot v2）

### 3.1 Room v39 新增表：`media_engagement_signals`
新增实体 `MediaEngagementSignalEntity`（包名 `com.renyxin.localalbum.data.db.entity`）与 DAO `MediaEngagementDao`。

```sql
CREATE TABLE IF NOT EXISTS `media_engagement_signals` (
    `filePath` TEXT NOT NULL,
    `parentPath` TEXT NOT NULL,
    `openCount` INTEGER NOT NULL DEFAULT 0,
    `totalDwellMs` INTEGER NOT NULL DEFAULT 0,
    `maxVideoWatchRatio` REAL NOT NULL DEFAULT 0,
    `zoomCount` INTEGER NOT NULL DEFAULT 0,
    `findSimilarCount` INTEGER NOT NULL DEFAULT 0,
    `lastOpenedAtMs` INTEGER NOT NULL DEFAULT 0,
    `exposureCount` INTEGER NOT NULL DEFAULT 0,
    `lastExposedAtMs` INTEGER NOT NULL DEFAULT 0,
    `dislikedAtMs` INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(`filePath`)
);
CREATE INDEX IF NOT EXISTS `index_media_engagement_lastOpenedAtMs` ON `media_engagement_signals`(`lastOpenedAtMs`);
CREATE INDEX IF NOT EXISTS `index_media_engagement_lastExposedAtMs` ON `media_engagement_signals`(`lastExposedAtMs`);
CREATE INDEX IF NOT EXISTS `index_media_engagement_dislikedAtMs` ON `media_engagement_signals`(`dislikedAtMs`);
CREATE INDEX IF NOT EXISTS `index_media_engagement_parentPath` ON `media_engagement_signals`(`parentPath`);
```

**关键设计决策**：
- **不单独建 `directory_discovery_stats` 表**：目录级曝光与点击统计直接由 `album_snapshot_directories`（轻量目录汇总）与 `media_engagement_signals` 按 `parentPath` 聚合查询得到，避免双写一致性风险。
- **单机本地数据，不随备份/便携归档同步**：`PortableArchiveExporter` 与 `DatabaseExporter` 均不导出/覆盖此表（仅随本机生命周期管理）。
- **行数上限与自动清理**：
  - 永久删除 / 清空回收站 / 移出外置卷时同步按 `filePath` 或 `parentPath` 清理对应行。
  - 当总行数超过 `50,000` 时，后台惰性裁剪最早曝光且 `openCount = 0 AND dislikedAtMs = 0` 的纯曝光行，直至降至 `40,000` 行以内。
  - 用户在偏好面板点击「清空浏览与偏好记录」时执行 `DELETE FROM media_engagement_signals`，同时清空推荐快照与内存兴趣缓存。
- **并发写入语义**：所有自增更新采用原子 `INSERT ... ON CONFLICT(filePath) DO UPDATE`（`openCount = openCount + 1`、`totalDwellMs = totalDwellMs + :deltaMs`、`maxVideoWatchRatio = MAX(maxVideoWatchRatio, :ratio)` 等），避免 read-modify-write 丢失更新。
- **Room 迁移与测试**：`AppDatabase` 版本升至 `39`，新增 `MIGRATION_38_39`（除创建 `media_engagement_signals` 外，同时在 `media_items` 上补充 2 条轻量复合索引以支撑 10 万+ 大图库的有界高画质与视频召回，见 §4.4），顺序导出 `app/schemas/com.renyxin.localalbum.data.db.AppDatabase/39.json`；同步更新既有断言 schema 版本的测试（`Tier1DatabaseAndStorageRequirementsTest`、`Tier3SharedPairwiseRequirementsTest` 等）。

```sql
CREATE INDEX IF NOT EXISTS `index_media_items_mediaType_isOnline_isTrashed_qualityScore`
    ON `media_items`(`mediaType`, `isOnline`, `isTrashed`, `qualityScore`);
CREATE INDEX IF NOT EXISTS `index_media_items_isOnline_isTrashed_qualityScore`
    ON `media_items`(`isOnline`, `isTrashed`, `qualityScore`);
```
> *工程决策（Builder Check #4）*：在 v39 一并加入以上 2 条复合索引，确保冷启动「高画质代表作」与「视频遗珠」查询均为 `O(log N + LIMIT)`，彻底杜绝全表扫。

### 3.2 DataStore 新增偏好项（`SettingsStore` / `SettingsRepository`）
| Key | 类型 | 默认值 | 取值范围 / 说明 |
| --- | --- | --- | --- |
| `recommendation_taste_explore_x` | `Float` | `0f` | `-1f..1f`（-1 贴合品味，+1 探索冷门） |
| `recommendation_variety_focus_y` | `Float` | `0f` | `-1f..1f`（-1 多元混搭，+1 风格聚焦） |
| `recommendation_hide_utility_media` | `Boolean` | `true` | 默认屏蔽 `screenshot`/`document`/`whiteboard`（保留已收藏/已打用户标签的条目） |
| `recommendation_media_filter` | `Int` | `0` | `0 = ALL`, `1 = PHOTO`, `2 = VIDEO` |

**与旧版 `RecommendationPreference` 的兼容**：
- 保留 `KEY_RECOMMENDATION_PREFERENCE` 枚举读取接口以免破坏既有偏好序列化测试，但在 UI 与新引擎侧由象限图统一接管：
  - 若升级后 `recommendation_taste_explore_x` 与 `recommendation_variety_focus_y` 尚未写入且旧 `recommendationPreference != BALANCED`，做一次平滑默认映射：
    - `QUALITY` → `(x = -0.3f, y = 0.2f)`
    - `FAVORITES` → `(x = -0.8f, y = -0.2f)`
    - `MEMORIES` → `(x = 0.4f, y = -0.3f)`
    - `RECENT` → `(x = -0.2f, y = 0.4f)`
- [AiAnalysisPreferencesScreen.kt](file:///mnt/data/Code/LocalAlbum-clean/app/src/full/java/com/renyxin/localalbum/ui/screens/AiAnalysisPreferencesScreen.kt) 中的「精选推荐」卡片改为展示当前象限描述 + 一键打开象限调节入口（或同步文案），避免出现两套互相打架的偏好控件。

### 3.3 快照存储升级：`RecommendationSnapshotStore` v2
- `VERSION` 由 `1` 升至 `2`（读取到旧版本 v1 时直接丢弃重建，不影响正确性）。
- 保存内容：
  - `x`, `y`, `mediaFilter`, `hideUtilityMedia`, `savedAtMs`, `refreshEpoch`
  - `themes`：顶部精选主题卡元数据与每张卡的 `paths`（Top 20）
  - `feedPaths`：当前已加载的探索流首屏/最近 `paths`（最多 108 条，冷启动秒开后回查 DB 水合为 `MediaItem`）
- 仍使用临时文件 + 原子 `renameTo` 落盘 `filesDir/recommendations_snapshot.json`。

---

## 4. 算法与数学设计

### 4.1 二维象限映射：`RecommendationQuadrantPolicy`
设用户输入坐标 `(x, y)`，先做 `coerceIn(-1f, 1f)`，再归一化到 `[0, 1]`：
- 探索度 `e = (x + 1f) / 2f`（`0` = 极度贴合品味，`0.5` = 均衡，`1` = 极度探索冷门）
- 聚焦度 `f = (y + 1f) / 2f`（`0` = 极度多元混搭，`0.5` = 均衡，`1` = 极度风格聚焦）

派生连续参数：
| 参数 | 公式 | 极左/极下 | 中心 `(0, 0)` | 极右/极上 |
| --- | --- | --- | --- | --- |
| 探索配额占比 `exploreRatio` | `0.10f + 0.55f * e` | `10%` | `37.5%` | `65%` |
| 品味分权重 `wTaste` | `0.60f * (1f - 0.65f * e)` | `0.60` | `0.405` | `0.21` |
| 探索新颖权重 `wExplore` | `0.12f + 0.43f * e` | `0.12` | `0.335` | `0.55` |
| 画质基础权重 `wQuality` | 固定 `0.20f` | `0.20` | `0.20` | `0.20` |
| MMR 相关性系数 `mmrLambda` | `0.52f + 0.36f * f` | `0.52`（强打散） | `0.70` | `0.88`（强聚焦） |
| 激活兴趣/主题簇上限 `maxFocusClusters` | `f >= 0.65f ? (1 + ((1f - f) / 0.35f).toInt().coerceIn(0, 1)) : 6` | `6` 簇轮播 | `6` 簇轮播 | `1~2` 簇深挖 |
| 同目录连续上限 `maxConsecutiveDir` | `when { f < 0.33f -> 1; f < 0.67f -> 2; else -> 4 }` | `1`（不连出） | `2` | `4`（集中看） |

**五个直觉状态文案（UI 实时显示）**：
- `hypot(x, y) < 0.22f` → **「均衡探索」**（`约 XX% 品味匹配 · XX% 冷门挖掘`）
- `x < 0 && y >= 0` → **「深度沉浸」**（锁住近期/偏爱的少数风格深入挖）
- `x < 0 && y < 0` → **「品味拼盘」**（多种喜欢过的风格穿插轮播）
- `x >= 0 && y >= 0` → **「主题盲盒」**（随机抽 1~2 个冷门目录或主题簇集中预览）
- `x >= 0 && y < 0` → **「全库漫游」**（跨目录跨风格大范围打捞未常看内容）

> **注意（设计取舍）**：`wTaste + wExplore + wQuality` 随 `e` 变化时总和落在 `[0.92, 0.96]`，剩余 `0.04..0.08` 保留给跨目录惊喜分与轻微随机打破平手，保证整体分值域稳定在 `[0, 1]` 附近，无需额外归一化失真。

### 4.2 用户互动信号权重与双时间衰减
对每条存在显式收藏/标签/自定义相册或 `media_engagement_signals` 的媒体，计算：

**基础正向强度 `rawPositive`**：
- 显式正向：`isFavorite` `+3.0`；属于任意未删除自定义相册 `+2.0`；带有任意用户自定义标签 `+1.5`（可叠加，单文件显式上限 `5.0`）。
- 隐式正向（来自 `media_engagement_signals`）：
  - `openCount > 0`：`+0.4 * min(openCount, 3)`
  - 有效停留（单次停留 `>= 800ms` 才计入，单次封顶 `60s`）：若 `totalDwellMs >= 3000` 则 `+1.5 * min(totalDwellMs / 15000.0, 2.0)`
  - 双指缩放 `zoomCount > 0`：`+0.8`
  - 视频观看（`maxVideoWatchRatio >= 0.30f` 或累计观看 `>= 5s`）：`+1.8 * maxVideoWatchRatio.coerceIn(0.3f, 1.0f)`
  - 点击「找相似」`findSimilarCount > 0`：`+1.6`

**双时间衰减**：
- **短期会话种子权重**（半衰期 24 小时）：
  `sessionWeight = rawImplicit * exp(-ln(2) * ageHours / 24.0)`（仅从最近 `lastOpenedAtMs` 排序的 Top 12 互动媒体中选最强 1~3 个）。
- **长期品味权重**（半衰期 14 天，显式收藏/相册/标签不衰减，至少保留基础权重）：
  `tasteWeight = explicitWeight + rawImplicit * exp(-ln(2) * ageDays / 14.0)`

**负向排斥信号**：
- `dislikedAtMs > 0` 的文件在 **180 天内**直接硬排除。
- 在每个 `spaceId` 内取最近最多 `16` 个被标记「少推此类」的媒体向量作为**负向排斥原型** `negPrototypes`；对任一候选，若 `maxCos(cand, negPrototypes) > 0.65f`，施加软惩罚：
  `negativePenalty = ((maxNegCos - 0.65f) / 0.35f).coerceIn(0f, 1f) * 0.45f`

### 4.3 单遍多查询 SQ8 向量检索（`CompactQuantizedVectorIndex.searchMultiQuery`）
在 [VectorIndex.kt](file:///mnt/data/Code/LocalAlbum-clean/app/src/main/java/com/renyxin/localalbum/core/search/VectorIndex.kt) 中扩展：

```kotlin
data class MultiQueryGroup(
    val groupId: String,
    val queries: List<FloatArray>,
    val topK: Int,
    val minSimilarity: Float = 0.20f,
    val maxSimilarity: Float = 1.0f, // 短期会话种子设 0.96f 以避开同拍近重复
)

data class MultiQueryHit(
    val filePath: String,
    val maxSimilarity: Float,
    val bestQueryIndex: Int,
    val bestSegmentStartMs: Long? = null,
)

data class MultiQueryResult(
    val hitsByGroup: Map<String, List<MultiQueryHit>>,
    val negativeMaxSimByPath: Map<String, Float>, // 仅针对入围候选或超过负阈值者
    val scannedCount: Int,
    val spaceId: String,
)

suspend fun searchMultiQuery(
    spaceId: String,
    groups: List<MultiQueryGroup>,
    negativeQueries: List<FloatArray> = emptyList(),
    negativeThreshold: Float = 0.65f,
    excludedPaths: Set<String> = emptySet(),
): MultiQueryResult
```

- **执行机制**：
  - 在紧凑 SQ8 矩阵 `ByteArray(N * dim)` 上**只遍历 1 次行向量**（同时覆盖图像矩阵与视频分段矩阵，视频分段按 `filePath` 做 max-pooling 归并），对每行依次与所有查询向量做 Int8 点积并维护各 `groupId` 的固定容量最小堆。
  - 当矩阵超出内存预算（默认 120k 向量 / 96 MiB 图像矩阵 / 64 MiB 视频矩阵）或触发 OOM 时，平滑退化到零分配 SQ8 分页流式单遍扫描，保证任意图库规模下内存有界。
  - **多空间安全**：严格按 `spaceId` 分别调用；跨空间候选通过 **RRF**（`sum(1.0 / (60.0 + rank))`）合并，禁止跨空间混比余弦原值。
- **视频双向向量支持**：
  - `extractRepresentativeVector(videoPath, spaceId)`：从 `video_segment_embeddings` 读取该视频的分段向量，做**L2 归一化均值向量**（若段数 > 3 且风格跨度大，优先取首/中/尾或最多 3 个代表段，避免长视频均值稀释）。
  - 升级 `SemanticSearcher.findSimilar(filePath, topK)` 及相关入口：
    1. 当 `media_embeddings` 中无 `filePath` 记录时，自动回退查询 `video_segment_embeddings` 取代表向量，使**视频点击「找相似」与「相似延展」原生可用**；
    2. **解耦对活跃 `SemanticEmbedProvider` 实例的硬依赖**（*工程决策 Builder Check #6*）：图搜图 / 视频找相似 / `FullVectorTasteRetriever` 仅依赖数据库中已持久化的向量与 `CompactQuantizedVectorIndex`（零 ONNX 推理），因此即使模型尚未加载到内存（或向量由 PC 伴侣写入），仍可立即生效；仅纯文本语义搜索仍要求已加载 `SemanticEmbedProvider`。

### 4.4 阶段一：五路有界召回（单次总候选控制在 ~350–500 条）
> 注意：严格禁止在主推荐路径全表拉取 `media_items` 到堆内存。所有查询均通过 `LIMIT`、有界 keyset 或紧凑 SQ8 矩阵完成。

1. **路 1：短期即时相似（Session Cosine，预算 ~80 条）**
   - 仅 `full` 版且存在活跃 `spaceId` 时启用。
   - 种子：按 `sessionWeight` 降序取最近互动的 1~3 个媒体（图片或有分段向量的视频）；若 `f >= 0.65f`（聚焦模式）优先锁定第 1 个最强种子。
   - 调用 `searchMultiQuery` 甜点区间 `[0.22f, 0.96f]`，跳过近重复，给**跨目录/跨小时**命中额外新颖加分。
2. **路 2：长期多兴趣中心（Multi-Interest Prototypes，预算 ~120 条）**
   - 仅 `full` 版启用。
   - 种子池：按 `tasteWeight` 降序取 Top 128 个正向媒体（收藏、自定义相册、用户标签、高停留/缩放/观看比例）。
   - 在每个活跃 `spaceId` 内复用 [SphericalKMeans.kt](file:///mnt/data/Code/LocalAlbum-clean/app/src/main/java/com/renyxin/localalbum/core/search/SphericalKMeans.kt) 聚成 `K = clamp(sqrt(n / 4), 2, 6)` 个独立兴趣中心（保留多种品味不互相抵消），并在内存中按 `(spaceId, signatureHash, engagementClearEpoch)` 缓存，仅在用户收藏/标签变更、清空记录或积累 ≥3 次新强互动时重算。
   - 聚焦模式（`f >= 0.65f`）仅激活权重最高的 `1~2` 个兴趣中心；混搭模式（`f < 0.65f`）激活全部 `2~6` 个中心。
3. **路 3：实体/标签与视频专属路（预算 ~80 条）**
   - **人物/标签/域**：按 `media_items` 索引查询与用户高频互动人物（`faceClusterId`，`full` 版）、用户标签（`user_tags` + `media_tag_refs`）或收藏偏好 `aiLabels` 匹配且低曝光的媒体。
   - **视频遗珠专属槽**：按 `mediaType = 'VIDEO'` 单独召回一批高画质、低曝光的视频候选（上限 40 条），保证视频不会被海量图片淹没。
4. **路 4：UCB1 冷门目录与惊喜探索路（预算 ~120 条）**
   - 对全库目录汇总 `album_snapshot_directories` 左连接 `media_engagement_signals` 的目录级 `GROUP BY parentPath` 聚合（总曝光、总点击、上次曝光）。
   - 计算每目录的探索得分：
     `dirScore = (clicks + 0.5) / (exposures + 2.0) + c * sqrt(ln(totalExposures + 2.0) / (exposures + 1.0))`
     其中探索系数 `c = 0.6 + 1.8 * e`。
   - **象限聚焦联动**：
     - 当 `x >= 0 && y >= 0`（**主题盲盒**）：挑选得分最高的 `1~2` 个极低曝光冷门目录或冷门 `semantic_cluster_meta` 语义簇，集中召回 80~120 条候选。
     - 其他象限：在 Top 20 冷门目录中按确定性伪随机偏移（基于 `refreshEpoch` 与目录哈希）轮流抽样，确保每次刷新能稳定挖掘新目录。
   - **无向量长尾覆盖**：专门补充一小批尚未生成语义向量的新导入/远端文件（`media_embeddings` 中缺失），避免新文件永远进不了推荐。
5. **路 5：离线缓存桥接路（仅离线且开启离线外部浏览时激活）**
   - 当存在离线外置卷且 `ExternalVolumePreferencesStore.allowOfflineCachedBrowse == true` 时，通过 `INNER JOIN remote_cache_entries rc ON rc.extPath = m.filePath AND rc.way = 'THUMBS' AND rc.state = 'READY'` 并联合 `library_volumes` 校验 `clearThumbsOnDisconnect = 0`，直接捞取已缓存缩略图的远端图片/视频候选（最多 120 条），保证离线态依旧有丰富且 100% 可秒开的精选流。
   - *工程决策（Builder Check #1）*：共享的 `EmbeddingDao`、`VideoSegmentEmbeddingDao` 与 `CompactQuantizedVectorIndex` 静态矩阵缓存**保持仅索引在线媒体（`isOnline = 1`）不变**，不将离线远端媒体混入共享向量缓存；离线已缓存远端媒体统一走路 5（基于画质、标签、收藏与曝光统计启发式打分 + 结构相似度 MMR），避免断开/淘汰状态泄漏进常规语义搜索。

### 4.5 阶段二：卫生过滤与资格校验
1. 剔除 `isTrashed = 1`、`isCorrupted = 1`、`dislikedAtMs > 0`（180 天内）。
2. 在线状态过滤：
   - 正常在线媒体（`isOnline = 1`）直接通过；
   - 离线媒体（`isOnline = 0`）仅当 `ExternalVolumePreferencesStore.allowOfflineCachedBrowse == true`、对应卷 `clearThumbsOnDisconnect = 0` 且在 `remote_cache_entries` 存在 `way = 'THUMBS' AND state = 'READY'` 时通过，其余一律排除。
3. 实用图去噪（当 `hideUtilityMedia == true`）：排除 `sceneType` 或 `mediaDomain` 属于 `{"screenshot", "document", "whiteboard"}` 的条目；**例外**：用户明确收藏、加入自定义相册或打过用户标签的条目予以保留。
4. 媒体类型筛选：按 `mediaFilter`（`ALL` / `PHOTO` / `VIDEO`）过滤。
5. 未分析画质中性化：`qualityScore <= 0f` 时在评分中按中性值 `0.5f` 计算，避免尚未跑过画质模型的新图/视频或 `lite` 版文件被误判为极差画质。

### 4.6 阶段三：多信号精排打分
对每条通过过滤的候选 `c` 计算综合得分：

```text
score(c) = wTaste * tasteScore(c)
         + wExplore * noveltyScore(c)
         + wQuality * qualityNorm(c)
         + serendipityBonus(c)
         + tieBreaker(c, refreshEpoch)
         - negativePenalty(c)
```

各分量定义（均归一化到 `[0, 1]` 区间）：
- **`tasteScore(c)`**（*工程决策 Builder Check #2*）：
  - `full` 版（仅 1 个活跃向量空间时）：使用线性校准余弦分 `calSim = ((sim - 0.15f) / 0.70f).coerceIn(0f, 1f)`，保留真实相似度梯度；取 `max(sessionCalSim, multiInterestCalSim * 0.95f)`。
  - `full` 版（2+ 个活跃向量空间时）：严格禁止跨空间混比原始余弦值，先在每个空间内独立排序并计算 `rrf = sum(1.0 / (60.0 + rank))`，再按当批观测到的最大 RRF 值归一化 `normRrf = (rrf / maxObservedRrf).coerceIn(0.0, 1.0)` 作为 `tasteScore`（不直接复用 `HybridSearchRanker.fuseMultiSpace` 的原始余弦 `displayScore`）。
  - 两种情形均可再叠加人物/标签/收藏微加成（`+0.08`，上限钳制在 `1.0`）。
  - `lite` 版（无语义向量）：若 `c` 命中的是用户收藏/自定义相册/标签同源目录或同标签，取 `0.45..0.90` 启发式匹配分，否则 `0.25`。
- **`noveltyScore(c)`**：
  - 曝光次数衰减：`exp(-0.35 * exposureCount)`
  - 近期曝光冷却：24h 内曝光 `×0.20`，7d 内 `×0.55`，14d 内 `×0.80`
  - 近期打开冷却：72h 内打开过且非强喜爱重复回看 `×0.40`
  - 仅在 `exploration` 路捞出且未曾曝光过：`max(score, 0.85)`
- **`qualityNorm(c)`**：`if (c.qualityScore > 0f) c.qualityScore.coerceIn(0f, 1f) else 0.5f`
- **`serendipityBonus(c)`**：若由会话相似或兴趣中心命中，但 `c.parentPath` 不同于触发种子所在目录，奖励 `+0.06`（鼓励「跨目录挖宝」）。
- **`negativePenalty(c)`**：见 §4.2，上限 `0.45`。
- **`tieBreaker(c, refreshEpoch)`**：`(stableHash(c.filePath, refreshEpoch) and 0xFFFF) / 65535.0 * 0.03`，保证同一次刷新完全确定性，同时点击刷新能适度换新面孔。

**防空窗冷却放宽**：如果过滤与高惩罚后可用候选 `< 18` 条（例如小图库被用户短期全部刷过一遍），自动按阶段放宽近期曝光冷却（保留 `dislikedAtMs` 与 `isTrashed`/`isCorrupted`），确保精选页不会无故变空白。

### 4.7 阶段四：pHash 连拍折叠 + 滑动窗口 MMR 多样性重排
1. **连拍/近重复折叠**：在精排后的候选列表中，若两条媒体同属 `parentPath` 且 `perceptualHash != 0L` 满足汉明距离 `<= 6`，仅保留得分最高的一张。
2. **贪心 MMR 重排（每页 36 条，滑动窗口最近 12 条已选）**：
   每次从剩余候选中挑选最大化以下目标的项：
   ```text
   mmr(c) = mmrLambda * score(c) - (1 - mmrLambda) * maxSimToWindow(c, recent12)
   ```
   - `full` 版相似度 `sim(a, b)`：若有同空间向量则用 SQ8 解码余弦相似度（缓存解码向量仅限本次候选 ≤500 条，约 `< 1.5 MB`）；否则用结构相似度（同目录 `0.6` + 同场景 `0.25` + 共有标签 `0.15`）。
   - `lite` 版相似度：纯结构相似度（同目录 `0.65` + 共有用户标签 `0.25` + 同媒体类型 `0.10`）。
3. **硬性版面配额约束**：
   - 遵循 `exploreRatio`：每页按步长穿插探索路候选（`round(36 * exploreRatio)` 个槽位，放宽回退时顺延补充）。
   - 遵循 `maxConsecutiveDir`：连续同 `parentPath` 不超过 `1` / `2` / `4`（取决于 Y 轴聚焦度）。
   - 视频均匀穿插：当 `mediaFilter == ALL` 且候选含视频时，尽量保证每页有 **15%~20%** 的视频均匀穿插在网格中（不扎堆在头部或尾部）。
4. **无限加载分页**：
   - 首屏输出 `36` 条。
   - 用户滑到底部触发 `loadMoreDiscovery()` 时，将本会话已展示的 `filePath` 集合传入排除表，重新执行有界召回或从当前剩余精排池续取 `36` 条追加（若当前精排池余量 `< 36` 则提升 `refreshEpoch` 补充新一批）。

### 4.8 顶部横向「精选主题卡」（4~6 张）与簇维护升级
不再生成 `WHOLE_ALBUM` 与 `RecommendationFileRotator` 兜底轮换卡，改为生成 4~6 张高价值策展主题卡：
1. **品味挖宝 (`TASTE_DISCOVERY`)**（`full` 版，当存在长期兴趣中心时）：按最强兴趣中心（排除用户已收藏/已看过文件）挑出 Top 20「你会喜欢但还没怎么看过」的跨目录佳作。
2. **相似延展 (`SESSION_SIMILAR`)**（`full` 版，当存在近期点击种子时）：标题如「与《xxx》风格相近」，展示甜点余弦区间跨目录结果（Top 20）。
3. **视频遗珠 (`VIDEO_DISCOVERY`)**（`full` / `lite` 通用）：未常看的高质视频集合（Top 20），带视频角标与时长。
4. **人物精选 (`PEOPLE_SPOTLIGHT`)**（`full` 版，当存在已命名或高频互动人物簇时）：低曝光的该人物优质照片/合影。
5. **语义微主题 / 主题盲盒 (`SEMANTIC_CLUSTER` / `COLD_EXPLORE`)**：
   - `full` 版从升级后的 `semantic_cluster_meta` 挑选低曝光且非实用图簇（若位于右上「主题盲盒」象限则优先展示最冷门簇）；
   - `lite` 版挑选低曝光且非实用目录/用户标签组合形成「冷门角落」。
6. **往日切片 (`MEMORIES_SLICE`)**（可选，仅当存在有效 `capturedAtMs` 的「往年本月」照片且数量 ≥5 时出现，绝不绑定 Y 轴）。

**升级 `SemanticClusterMaintenanceWorker`**：
- `SAMPLE_LIMIT` 从 `2_048` 提升至 `4_096`；
- `MAX_CLUSTERS` 从 `8` 提升至 `16`；
- 构建簇前跳过 `screenshot`/`document`/`whiteboard` 实用图；
- 优化簇命名：优先使用双域零样本锚点名称，其次结合簇内主 `sceneType` / 主 `aiLabels` / 高频目录名去噪拼接，减少「语义主题 N」空洞标题。

**兼容策略与后台刷新 Worker（*工程决策 Builder Check #3*）**：
- 保留 `RecommendationEngine.generate()` / `generateAll()` 既有签名与语义供历史单元测试通过；生产主入口切至新建的 `DiscoveryRecommendationCoordinator`（编排顶部主题卡 + 探索流分页）。
- 调整 `RecommendationRefreshWorker`（扫描结束后由 `AlbumRepository.kt` 入队）：不再调用旧版 `refreshRecommendationsForDirectories` / `RecommendationFileRotator` 覆写 `_recommendations` 与快照；改为仅清理失效缓存并更新目录统计，**仅在当前推荐快照为空（冷启动首次扫描完成）时**触发一次 `DiscoveryRecommendationCoordinator` 首批生成，避免用户正浏览时突然跳变当前批次。

---

## 5. UI 与交互设计

### 5.1 精选推荐主页面（[RecommendationsSection.kt](file:///mnt/data/Code/LocalAlbum-clean/app/src/main/java/com/renyxin/localalbum/ui/screens/RecommendationsSection.kt)）
使用单个 `LazyVerticalGrid(columns = GridCells.Fixed(3))` 承载全部内容，保证平滑滚动与零跳动（所有项使用稳定 `key`）：
```text
┌────────────────────────────────────────────────┐
│ ← 精选推荐                    [象限偏好] [刷新] │
├────────────────────────────────────────────────┤
│ ── 精选主题 ────────────────────────────────── │  ← full-span
│ ┌────────────┐ ┌────────────┐ ┌────────────┐  │  ← full-span LazyRow
│ │ 品味挖宝   │ │ 视频遗珠   │ │ 主题盲盒   │  │
│ │ 20 项      │ │ 18 段      │ │ 16 项      │  │
│ └────────────┘ └────────────┘ └────────────┘  │
├────────────────────────────────────────────────┤
│ [全部] [图片] [视频]    均衡探索 · 63/37 ⌄     │  ← full-span 筛选与当前象限状态条
├────────────────────────────────────────────────┤
│ ┌───────┐ ┌───────┐ ┌───────┐                 │
│ │ 图 1  │ │视频 2 │ │ 图 3  │  ← 3 列 MediaGridCell
│ └───────┘ └───────┘ └───────┘                 │
│ ┌───────┐ ┌───────┐ ┌───────┐                 │
│ │ 图 4  │ │ 图 5  │ │视频 6 │  ← 点击直接全屏预览并左右滑连刷
│ └───────┘ └───────┘ └───────┘                 │
│               正在加载更多…                    │  ← 滑到底部触发无限续加载
└────────────────────────────────────────────────┘
```
- **顶部操作栏**：新增「偏好调节」图标按钮（使用 `Tune` 或自定义迷你 2×2 圆点象限图标，带当前圆点偏移指示！）与「刷新」按钮。
- **当前状态胶囊**：筛选条右侧展示当前象限名称（如 `主题盲盒`），点击同样可打开象限图面板。
- **长按快捷菜单**（长按探索网格内任一媒体弹出 BottomSheet / DropdownMenu）：
  - `找更多相似`（仅 `full` 版且有图像或视频向量时可用，直接跳转/展示相似列表）
  - `少推此类`（立即写入 `dislikedAtMs`，从当前网格平滑移除，并弹出含 **「撤销」** 按钮的 Snackbar）
  - `定位到所在目录`（跳转到对应相册目录）
- **点击预览与连滑边界（*工程决策 Builder Check #5*）**：点击网格内任意媒体仍通过现有 `MediaQueryContext.StablePaths` 打开全屏 `MediaViewerScreen`（零新增导航上下文复杂度）；当本次会话加载条目 ≤500 时直接传递完整已加载列表；当 >500 条时，以用户点击项为中心截取最多 500 条滑动窗口（遵守 `MediaQueryContext.StablePaths.MAX_PATHS = 500` 上限）。如需跨过 500 张继续探索，返回网格向下滚动加载更多即可。
- **离线标记**：当展示离线已缓存缩略图的远端文件时，复用 `MediaGridCell` 既有离线语义（点击未缓存文件提醒，但精选流已前置过滤保证基本均可秒开）。
- **曝光去重上报**：在网格中停留可见 ≥500ms 的卡片按批量（每 1.5s 或离开页面时 `flush`）异步写入 `media_engagement_signals.exposureCount` 与 `lastExposedAtMs`，绝不阻塞 UI 线程。

### 5.2 二维象限图偏好面板（`RecommendationQuadrantSheet`）
采用 Material 3 `ModalBottomSheet`：
- **交互画布**：`240.dp × 240.dp` 居中 `Canvas`（圆角矩形底板 + 十字坐标轴 + 四象限轻微底色区分 + 四个角落文案 + 可拖拽圆点 Puck）。
  - 四角标签：左上 `深度沉浸`、右上 `主题盲盒`、左下 `品味拼盘`、右下 `全库漫游`。
  - 轴端标签：左 `贴合品味`、右 `探索冷门`、上 `风格聚焦`、下 `多元混搭`。
  - 支持**拖拽**（`pointerInput`）、**点击任意位置直接跳移**、**双击归位中心 `(0, 0)`**；拖动过程即时刷新状态标签与百分比预览，松手后 **150ms 防抖**持久化到 DataStore 并触发探索流重排。
  - 提供完整无障碍/测试 `semantics`（状态描述、归位按钮、开关、清空按钮）。
- **辅助控件**：
  - 开关：`自动过滤截图与文档`（默认开启，变更后立即重排）。
  - 按钮 row：`归位中心`（复位 `(0, 0)`）、`清空浏览与偏好记录`（弹出二次确认对话框，确认后清空 `media_engagement_signals`、快照与兴趣缓存并重建推荐）。

### 5.3 大图预览页（[MediaViewerScreen.kt](file:///mnt/data/Code/LocalAlbum-clean/app/src/main/java/com/renyxin/localalbum/ui/screens/MediaViewerScreen.kt)）静默信号采集与动作
- **静默本地采集**（`DisposableEffect` / 页面切换时 `onDispose` 汇总上报，避免频繁写库）：
  - 打开次数：`openCount + 1`、`lastOpenedAtMs = now`
  - 停留时长：仅 `>= 800ms` 计入，单次访问封顶 `60_000ms`（防息屏或忘关页面虚高权重）
  - 双指缩放：当放大倍率首次超过 `1.5x` 时记 `zoomCount + 1`
  - 视频观看比例：退出或切换时记录 `position / duration`（`0f..1f`）
  - 点击「找相似」：`findSimilarCount + 1`
- **按钮扩展**：
  - 「找相似」按钮从仅限图片扩展至**图片 + 拥有分段向量的视频**（视频无分段向量时保持不可用或提示）。
  - 顶部更多菜单（或操作栏）增加「少推此类」，写入 `dislikedAtMs` 并提供 Snackbar 撤销。

---

## 6. `lite` 版降级策略、边界情况与并发约束

### 6.1 Full vs Lite 能力对照
| 模块 | `full` 版 | `lite` 版（零 AI 依赖） |
| --- | --- | --- |
| 象限图偏好面板 | 完整支持（X/Y 双轴） | 完整支持（X/Y 双轴） |
| 短期会话相似路 | 向量甜点区间 `[0.22, 0.96]` | 降级为同标签 / 同目录 / 相近画质关联 |
| 长期多兴趣中心路 | `SphericalKMeans` 2~6 兴趣原型 | 降级为收藏/自定义相册/标签聚合权重 |
| 人物精选主题卡 | 启用 | 隐藏（无死入口） |
| 语义微主题卡 | `semantic_cluster_meta` | 降级为低曝光目录/标签「冷门角落」 |
| MMR 相似度 | 优先 SQ8 向量余弦 | 纯结构相似度（目录/标签/媒体类型） |
| 实用图过滤 | `sceneType` / `mediaDomain` | 匹配目录/文件名常见截图特征（`Screenshots`/`DCIM/Screenshots`）或保留安全默认 |
| 找相似按钮 | 图片 + 视频分段向量 | 隐藏（保持现状） |

### 6.2 边界与异常场景
- **空图库**：展示既有「前往添加扫描目录」空态页。
- **冷启动（0 收藏、0 点击、0 标签）**：自动跳过空的路 1/路 2，平滑把配额转移到「高画质代表作 + UCB1 冷门探索 + 视频遗珠」，开箱即有精彩内容。
- **极小图库（< 18 项）或全部被曝光/冷却**：分阶段放宽曝光冷却与探索配额，确保只要有未被删除/未拉黑的可用媒体就不会展示空白。
- **核心扫描进行中**：`DiscoveryRecommendationCoordinator` 不与活跃 CoreScan 争抢 I/O（扫描期间继续展示快照或缓存批次，并在后台完成/手动刷新时重排）。
- **NAS 离线切换**：监听 `libraryVolumes` 在线状态或 `ExternalVolumePreferencesStore.allowOfflineCachedBrowse`，离线时立即剔除未缓存远端项并切入离线缓存桥接路。
- **模型切换 / 向量空间变更**：复用现有 `invalidateRecommendations()` 路径，同时清空内存多兴趣中心缓存并丢弃快照。

---

## 7. 架构边界、文件清单与验证计划

### 7.1 文件改动清单
- **新增（`app/src/main`）**：
  - `data/db/entity/MediaEngagementSignalEntity.kt`
  - `data/db/dao/MediaEngagementDao.kt`
  - `core/recommendation/RecommendationQuadrantPolicy.kt`（象限坐标映射、参数公式、文案、旧偏好迁移映射）
  - `core/recommendation/EngagementSignalRecorder.kt`（批量防抖上报、内存缓冲 flush、清理上限维护）
  - `core/recommendation/DiscoveryModels.kt`（`CuratedThemeCard`, `DiscoveryFeedItem`, `DiscoverySnapshot`, `MediaTypeFilter`）
  - `core/recommendation/DiscoveryRecommendationCoordinator.kt`（四阶段漏斗主协调器 + 分页 + MMR + 主题卡构建）
  - `core/recommendation/MmrDiversityRanker.kt`（pHash 连拍折叠 + 滑动窗口 MMR + 目录连续上限 + 视频穿插）
  - `core/recommendation/VectorTasteRetriever.kt`（抽象接口，隔离 `full` 向量召回与 `lite` 空实现）
  - `ui/screens/RecommendationQuadrantSheet.kt`（象限图拖拽面板 + 清空确认弹窗）
- **新增（`app/src/full`）**：
  - `core/recommendation/FullVectorTasteRetriever.kt`（多兴趣 `SphericalKMeans` 缓存 + `searchMultiQuery` + 视频代表向量提取 + 多空间 RRF）
- **修改（`app/src/main` & `app/src/full` & `app/src/lite`）**：
  - `data/db/AppDatabase.kt`（v38 → v39，`MIGRATION_38_39`）+ 导出 `app/schemas/.../39.json`
  - `data/db/dao/MediaDao.kt`（有界召回查询、目录聚合查询、离线 `remote_cache_entries` join 查询）
  - `data/db/dao/EmbeddingDao.kt` & `data/db/dao/PortableVolumeDaos.kt`（按需批量向量读取）
  - `core/search/VectorIndex.kt`（`searchMultiQuery` 单遍多查询 SQ8 扫描 + 流式回退）
  - `core/search/SemanticSearcher.kt`（`findSimilar` 支持视频分段代表向量）
  - `core/recommendation/RecommendationSnapshotStore.kt`（升级 v2）
  - `data/prefs/SettingsStore.kt` & `data/repo/SettingsRepository.kt`（象限坐标与过滤偏好）
  - `data/repo/AlbumRepository.kt`（接入 `DiscoveryRecommendationCoordinator`、`EngagementSignalRecorder`，删除主路径全表 `rebuildRecommendationPool`）
  - `data/worker/RecommendationRefreshWorker.kt`（不再跑旧推荐引擎；改为失效缓存，仅快照为空时触发首批发现生成）
  - `AppContainer.kt`（装配新组件与 `FullVectorTasteRetriever` / `null`）
  - `ui/vm/AlbumViewModel.kt`（暴露主题卡、探索流、加载更多、象限设置、少推此类/撤销、清空记录）
  - `ui/screens/RecommendationsSection.kt`（双区融合 `LazyVerticalGrid`、筛选条、长按菜单、曝光批量上报）
  - `ui/screens/MediaViewerScreen.kt`（静默信号采集、视频找相似、少推此类）
  - `app/src/full/.../data/worker/SemanticClusterMaintenanceWorker.kt`（4096 样本、16 簇、排除实用图、优化命名）
  - `app/src/full/.../ui/screens/AiAnalysisPreferencesScreen.kt`（同步旧推荐偏好入口文案）
- **明确留给实施者（Builder）决定**：
  - `MediaEngagementDao` 批量曝光 `flush` 的精确防抖间隔（建议 `1500ms`）与单批大小。
  - `RecommendationQuadrantSheet` 配色细节（遵循现有 `LocalAlbumSpacing` / `LocalAlbumRadius` / Material 3 主题令牌）。
  - 内存多兴趣中心缓存的 LRU 容量与签名哈希实现。

### 7.2 验证计划
- **单元测试（纯 JVM）**：
  - `RecommendationQuadrantPolicyTest`：四角/中心/边界坐标映射、单调性、5 档文案、旧枚举兼容映射。
  - `MmrDiversityRankerTest`：pHash 汉明距离 ≤6 折叠、MMR 打散 vs 聚焦对比、同目录连续上限、视频 15–20% 均匀穿插、放宽回退。
  - `CompactQuantizedVectorIndexMultiQueryTest`：单遍多查询与多次单查询结果一致性、近重复上限 `0.96f` 过滤、负向排斥分、超预算流式回退、视频分段 max-pooling。
  - `DiscoveryRecommendationCoordinatorTest`：冷启动、空库、全曝光放宽、离线过滤（仅 `way='THUMBS' AND state='READY'`）、少推此类/撤销、多空间 RRF、`lite` 降级、无全表扫描验证。
- **Room 与迁移测试（Robolectric）**：
  - `MediaEngagementDaoTest`：原子自增、目录聚合 `GROUP BY`、50,000 行裁剪保留 disliked/opened、clearAll、`MIGRATION_38_39` 迁移与 `39.json` 校验。
  - 更新既有 schema 版本断言测试（`Tier1DatabaseAndStorageRequirementsTest`、`Tier3SharedPairwiseRequirementsTest`）。
- **Compose UI 测试（Robolectric，覆盖 `full` 与 `lite`）**：
  - `RecommendationsDiscoveryUiTest`：双区渲染、筛选切换（全部/图片/视频）、象限面板拖拽/点击/双击归位/防抖保存、长按「少推此类」+ 撤销、清空确认弹窗、`lite` 不显示人物/找相似死入口。
- **全量构建验证（顺序执行）**：
  `./gradlew testFullDebugUnitTest && ./gradlew testLiteDebugUnitTest && ./gradlew assembleFullDebug && ./gradlew assembleLiteDebug && python3 -m json.tool app/schemas/com.renyxin.localalbum.data.db.AppDatabase/39.json > /dev/null`
