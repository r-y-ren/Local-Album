# LocalAlbum 外置共享存储、跨端 AI 扫描与多设备协同升级设计文档

- **日期**：2026-12-07
- **状态**：构想定稿（待后续排期规划与实施；本文档不触发任何代码修改）
- **适用范围**：Android 客户端（`full` 与 `lite` 双 Flavor 共用存储挂载底座）+ 跨平台电脑端专职扫描识别器（Python + ONNX/PyTorch + 本地极简 Web 控制台/托盘服务）
- **硬件与网络基线**：三星 T7 4TB 移动固态硬盘（推荐 exFAT 格式）+ GL.iNet MT3600BE（Beryl 7）无线路由器（USB 3.0 + Samba/SMB）+ Android 手机 USB OTG（SAF `DocumentFile`）+ 电脑端（USB 直连 / 局域网挂载 SMB）

---

## 1. 背景与目标（Intent & Why）

目前 LocalAlbum 仅面向单台 Android 设备上的常驻本地文件设计，在多设备与非常驻外置 4TB 存储场景下面临五个结构性断点：

1. **身份键死绑本地绝对路径**：`MediaEntity` 及 `faces`、`media_embeddings`、`analysis_state`、`custom_album_media`、`media_tag_refs`、`feature_store` 等下游表均以本地绝对 `filePath` 为主键或关联键，且 `media_embeddings` 每图仅能存单条向量。同一文件在电脑直连、MT3600BE SMB 共享、手机 USB OTG 间路径各异，无法互认恢复。
2. **默认存储始终在线且自动扫全目录**：`MediaSource` 仅支持 `MediaStore` 与本地 `File` 遍历（根路径不可读即中断扫描）；`SettingsRepository.addScanRoot` 添加目录后即自动触发扫描与手机 AI 分析；`HybridIndexer` 孤儿清理经 `MediaDeletionCoordinator.purge` 直接清除未扫到的记录，外置盘拔除极易导致报错或误删。
3. **跨端模型与视频分析受限**：移动端受算力与散热限制，难以运行大型多模态/OCR/视觉模型；`MODEL_PACKAGE_SPEC` 目前仅接受带 `vocab.json + merges.txt` BPE 分词器的双塔包；视频目前虽可进入 `semantic`、`scene`、`face` 阶段，但 `AnalysisBitmapResolver` 仅抽取单帧封面（约 1s/0s），缺少多帧覆盖、音频语音转写（ASR）、视频 OCR 与时间轴打点。
4. **导入导出仅支持整库覆写**：`DatabaseExporter` / `DatabaseImporter`（`localalbum-ndjson-zip` v3）虽已具备跨设备序列化基础，但导入前先清空全库 19 张表、依赖原始绝对 `filePath`、并在 `AlbumViewModel` 中使用 `cacheDir` 双倍临时 zip 拷贝及单条目 512MB / 总计 1GB 上限，无法胜任 4TB 多设备合并与冷热数据搬家。
5. **人物页标签编辑隐蔽且功能单一**：`FacesScreen` 当前仅在长按菜单或详情页右上角提供 `personName` 改名入口，人物卡片展示文字不能直观点击修改，也不支持自定义身份标签或别名。

本次升级旨在构建 **“PC 主力重识别 + 随盘便携索引（原子快照 + 补丁 + 增量日志）+ 手机仅在线安全挂载与全量双向整理”** 体系，在不扩张应用对外业务接口与主导航结构的前提下，实现跨设备扫描恢复、大模型自由升级、视频深度索引与无损数据迁移。

---

## 2. 目标、非目标与反目标

### Goals（必须达成）
- **指定作用域的便携库协议**：不扫全盘，按用户指定的媒体库目录在其内部建立自包含 `.localalbum/` 目录，同时兼容直插 USB 与 MT3600BE SMB 双入口并统一认领为同一库。
- **多端并发防撞车与全量双向同步**：以“PC 单写者原子快照 + 手机追加 `patches/` 补丁 + 协作租约锁 + 分设备追加 `deltas/` 日志”隔离写入，支持多台手机同时全量同步收藏、标签、多级自定义相册、人物名称/身份标签、人脸结构操作（合并/隐藏/移除误聚）及共享逻辑回收站。
- **手机端仅在线可见与秒级重连**：断连立即从 UI 隐藏外置库（含仅含外置媒体的自定义相册），但本地保留隐藏态索引行实现重连对比版本后秒级恢复；临时缩略图受 LRU 限制并支持断连即清开关；手机端不自动扫外置库，仅在用户显式触发时垫底扫描。
- **PC 专职扫描识别器与多空间大模型升级**：跨平台 Python 引擎 + 本地极简 Web 控制台/托盘，支持 USB 与局域网 SMB 的自动增量/手动扫描，会话级临时工作区扫完即焚；在不扩充 App 对外能力接口的前提下，支持多类分词器文本伴生塔与多空间 RRF 融合搜索、VLM 文本喂入 FTS、阶段级升格重写、换人脸模型按 IoU 继承人名与标签，以及手机本地**图片与视频**经局域网流式升格。
- **视频深度 AI 与播放器打点**：电脑端（及手机本地视频经局域网升格）支持多关键帧采样、全域人脸去重、智能封面、分段语义 Max-Pooling、ASR 语音转写 + 关键帧 OCR + VLM 摘要，并将命中时间戳存入 `feature_store` 供 Media3 播放器跳转。
- **路径智能探测与流式迁移**：添加路径先探测 `.localalbum/` 一键加载；支持作用域导出与合并/重定位导入（与旧 v3 整库备份共存）、取消双倍缓存、大表分片，以及手机到 T7 的带索引冷归档迁移。
- **人物页标签自由修改**：人物卡片与详情页支持直接点按改名及自定义身份标签/别名，同步 FTS 与多端日志。
- **Full / Lite 双版本兼容**：共享层支持挂载浏览与基础整理，严格遵守现有 `EditionFeatures` 与架构守卫测试。

### Non-Goals（不做）
- 不开发完整 PC 桌面端图形相册浏览客户端（PC 端仅做扫描识别与任务管理面板）。
- 不将 SQLite 数据库文件直接放到外置盘或 SMB 共享上并发读写。
- 不对未授权目录或整个 4TB 磁盘根做全盘扫描。
- 不为局域网直连推理接口引入复杂的配对码/TLS 证书握手流程（信任 GL-MT3600BE Wi-Fi 密码提供的局域网隔离；SMB 凭据仍遵循路由器自身配置）。
- 不在硬盘断连后于手机端继续浏览外置盘离线图库（严格遵循仅在线可见）。

### Anti-Goals（绝不允许发生）
- 外置存储断连、未接入或 SMB 断网时，**绝不**触发 `MediaDeletionCoordinator.purge` 或 `TrashCleanupWorker` 30 天定时清理删掉外置卷记录、文件、收藏、标签或人物名。
- 电脑端扫描会话结束或异常重启自愈后，**绝不**在本机永久保留任何隐私图片、视频、缩略图缓存、本地媒体数据库或含路径/OCR 明文的隐私日志。
- **绝不**在多端并发时由两台设备同时覆写同一主快照文件或彼此的补丁/增量日志。
- 手机端**绝不**在连上 NAS/USB 后自动在后台启动重度 AI 推理消耗电量。
- 模型升级重聚类**绝不**静默覆盖用户的收藏、自定义标签、自定义相册或已命名人物/身份标签。
- 手机端所有列表继续严格走 Room Paging 3 有界访问，Lite 版绝不引入或激活 Full-only AI 能力、搜索字段与界面。

---

## 3. 架构方案对比（Approaches）

在讨论阶段对比了四条路线：

1. **方案 A（已选定）：随指定目录便携库（PC 原子快照 + 手机端补丁包 + 分设备增量日志）+ PC 专职扫描器（兼带局域网全媒体升格通道）+ 手机在线挂载**
   - *权衡*：既摆脱电脑常驻开机限制（出门 USB 直连手机或在家连 MT3600BE 均可独立恢复与双向编辑），又通过专职 PC 引擎获得大模型、GPU 视频解码与局域网反哺手机本地图片/视频的能力。
2. **方案 B：仅多台 Android 设备间互认**
   - *权衡*：无需桌面端工具，但 4TB 全量识别受限于手机算力、散热与视频抽帧上限，被用户否决。
3. **方案 C：PC 完整桌面应用为中心，手机仅作远程浏览端**
   - *权衡*：工作量翻倍且硬盘拔下直插手机出门时失去电脑服务即失效，不贴合移动场景。
4. **淘汰路线：SQLite 主库直接放在 T7 / SMB 上多端共享读写**
   - *权衡*：SMB 与 exFAT 缺乏可靠文件锁，多端并发及断网极易损坏数据库且随机读写卡顿，直接排除。

---

## 4. 详细设计

### 4.1 随指定目录便携库协议（`<指定目录>/.localalbum/`）

为避开 T7 上非媒体文件、兼容 Android 11+ SAF（`ACTION_OPEN_DOCUMENT_TREE` 常禁止选择存储设备根目录）以及路由器子目录 SMB 共享，便携元信息存放于**用户指定的每个媒体库根目录内部**（禁止嵌套添加已属于另一个库的子目录；子目录排除继续复用 `IgnorePatternMatcher` 与 `.nomedia`）：

```text
<指定媒体库根目录>/.localalbum/
├── library.json                     # 唯一 libraryId、库别名、格式版本、创建时间
├── locks/
│   └── scan.lease.json              # 协作扫描写锁（ownerDeviceId, ownerName, mode, progress, heartbeatAt, leaseExpiresAt）
├── snapshots/
│   ├── manifest.current.json        # 原子指针（只由 PC 单写者切换，指向已校验完成的快照目录及分片清单）
│   └── v_<timestamp>_<seq>/         # 分片 ZIP/NDJSON 快照（媒体、多空间向量、人脸、聚类原型、OCR/FTS 投影、feature_store、用户终态）
├── patches/                         # [工程决策] 手机端仅写追加式不可变补丁包（显式兜底扫描 / 冷归档迁移产出）
│   └── <deviceId>_<patchId>.zip     # 结构与快照分片同构；多手机挂载时即时叠读，PC 下次扫盘时压实进新 snapshots/
├── deltas/
│   ├── <deviceId_1>.ndjson          # 每台设备仅向自己专属文件尾部追加整理操作、结构编辑与逻辑回收站标记
│   └── <deviceId_2>.ndjson
├── models/                          # 可选：随盘携带配套轻量 Text-Only 文本编码器包（含分词器配置供手机加载）
│   └── <spaceId>/text_package.zip
├── thumbs/                          # 预生成缩略图（按 key SHA-256 前缀两级分桶 ab/cd/ 防单目录过大）
│   ├── grid/ab/cd/<mediaKey>.webp   # 256px 网格方形缩略图（对齐 ThumbnailSpec.GRID_PX）
│   ├── preview/ab/cd/<mediaKey>.webp# 1280px 等比预览图（对齐 ThumbnailSpec.PREVIEW_PX）
│   └── faces/ab/cd/<faceKey>.webp   # 192px 人脸裁剪头像
└── .staging/                        # T7 盘内原子构建临时目录（非当前快照读取路径）
```

1. **跨端文件与单脸统一身份**：
   - **媒体身份**：每条媒体使用 `(libraryId, relativePath, fileSize, fingerprintHead)`（其中 `fingerprintHead` 沿用现有 `HeadFingerprint` 前 4KB SHA-256，relativePath 统一 POSIX `/` 分隔）。同一目录无论经由电脑直插、MT3600BE SMB 还是手机 USB SAF 挂载，均通过 `library.json` 认领为同一库（同机同时登记同一 `libraryId` 的 SMB 与 USB 入口时，自动合并为同一卷的两个连接通道）。
   - **单脸确定性身份**：每条检测到的人脸除临时聚类 `clusterId` 外，同时具备确定性身份 `faceKey = hash(mediaKey, quantizedBox)`（`quantizedBox` 为量化到千分位的归一化坐标 `(boxLeft, boxTop, boxRight, boxBottom)`），用于跨设备结构编辑回放与换模型时的 IoU 继承锚点。
2. **单写者快照 + 无锁客户端补丁（工程定案）**：
   - `snapshots/` **严格由电脑端单写者发布**（Android SAF 缺乏 POSIX 原子目录重命名，且避免手机端重复维护重型快照压实器）：PC 持有 `scan.lease.json` 期间写入 `.staging/<taskId>/` 后移入 `snapshots/v_<id>/`，校验通过后原子覆盖 `manifest.current.json`。
   - **手机端写回走追加式 `patches/`**：手机执行用户显式触发的“本机兜底扫描”或“冷归档迁移”时，不改写 `snapshots/`，而是向 `patches/<deviceId>_<patchId>.zip` 写入不可变补丁（附带生成新 `thumbs/`）；所有手机挂载时按 `snapshots/ → patches/（按生成时间序）→ deltas/` 叠加恢复，PC 下次扫盘时将已合入快照的 `patches/` 与旧 `deltas/` 安全压实清理。
3. **全量跨端同步与冲突合并（已确认方案）**：
   - **多级自定义相册与用户标签的跨端 UUID 体系**：自定义相册与用户标签均使用跨设备 UUID（取代跨端易碰撞的自增 `Long`），允许全球/混合绑定手机本地与多块外置盘媒体；操作事件写入 `deltas/<deviceId>.ndjson`（含 `opId`, `deviceId`, `timestampMs`, `opType`, `payload`）。
   - **多端冲突收敛**：
     - 标量状态（收藏、逻辑回收站 `isTrashed`、人物主名 `personName`、相册名称/父节点指针）：按 `(timestampMs, deviceId)` Last-Write-Wins 收敛，移动父相册时执行**环路检测（防形成父子死循环）**，删除相册/标签写墓碑；
     - 集合与结构操作（用户标签绑定、自定义相册成员、人物自定义身份标签/别名集合、`合并人物簇`、`隐藏/恢复人物`、`单脸移除或改指派`）：基于 `mediaKey` / `faceKey` / `clusterUuid` 重放时间序收敛。
4. **共享回收站与显式清空物理删除**：
   - 在任意手机点删除外置库文件时，写入逻辑删除事件（`TRASH`），全端挂载合并后即在常规时间线/人物/搜索隐藏并归入各自「回收站」视图。
   - **禁止后台自动清理外置盘（工程定案）**：`TrashCleanupWorker` 的 30 天到期自动清理严格排除所有外置库条目（仅对手机本地存储生效）。
   - 仅当用户在回收站手动确认「彻底删除」且当前接入通道具备写删权限（USB SAF / 可写 SMB）时，由发起端物理删除盘上原文件及对应 `thumbs/`，同时写入 `PURGE` 墓碑事件；若为只读挂载则明确提示无物理删除权限。

---

### 4.2 电脑端专职扫描识别器（PC Scanner & LAN Engine）

1. **程序形态**：跨平台 Python + ONNX Runtime / PyTorch 核心引擎，附带浏览器可访问的本地极简 Web 控制台与系统托盘常驻服务（支持 CLI 命令行调用）。Web 控制台仅用于选择媒体库目录、管理忽略规则、配置各阶段模型、开关“插盘/连 NAS 自动增量监听”、手工触发全量/阶段重扫/补齐压实，以及查看实时进度。
2. **双接入通道与触发策略**：
   - 支持直接读取本机挂载的 USB T7 目录，或读取已挂载/直连的 GL.iNet MT3600BE SMB 共享目录，统一剥离根前缀转为盘内 `relativePath`。
   - **手动 + 自动**：支持手工点按扫描（全量 / 增量 / 指定阶段升级），也支持后台服务监听目录挂载与轮询变更，自动申领 `scan.lease.json` 执行增量识别、压实 `patches/` 与发布新快照。
3. **会话级临时工作区与零永久隐私残留**：
   - 允许扫描器在电脑本机创建本次扫描专属的临时工作目录（如 `session_tmp_<uuid>/`）缓存批量拉取的媒体与视频解码中间帧，以提升 SMB 无线拉流与 GPU 批处理吞吐；
   - **销毁铁律**：任务完成、取消或发生异常退出时，立即彻底删除整个 `session_tmp_<uuid>/` 目录；扫描器每次启动初始化时亦主动扫描并清除历史崩溃遗留的临时目录；电脑本机不保留媒体 SQLite 库、长期缩略图缓存或含明文文件名/路径/OCR/人脸信息的日志。
4. **大模型插拔架构与多类型文本塔兼容（已选方案 A）**：
   - 电脑端内部按与 Android 一致的 5 能力槽位（`semantic`、`scene`、`face`、`ocr`、`quality`）封装可替换后端，输出严格对齐便携快照字段：
   - **文本/标签/评分阶段（完全解耦）**：PC 可自由接入重型模型（如 `PaddleOCR Server`、多模态 VLM 如 `Qwen2.5-VL` / `InternVL`、美学/IQA 评分模型），直接产出高精 OCR 文本、多标签 `aiLabels`、场景 `sceneType`、域 `mediaDomain` 以及精细画面描述并投影写入快照与 `MediaFts`；
   - **多空间语义双塔（支持主流大模型文本编码器）**：
     - 除兼容 `EVA02-CLIP` 外，PC 可直接选用 `SigLIP2`、`CN-CLIP`、`BGE-VL` 等强力双塔视觉模型，把图像向量以对应 `spaceId` 写入快照分片，并在 `.localalbum/models/<spaceId>/` 随盘放置配套轻量 **Text-Only 文本塔包**。
     - 扩展 `MODEL_PACKAGE_SPEC`（v2 兼容 v1）：允许 `mode = "text_only_companion"`（缺省 `visualModel`），在配置中声明分词器类型（`byte_bpe` / `sentencepiece` / `wordpiece`）、最大序列长度、多张量输入绑定（`input_ids`、`attention_mask`、`token_type_ids`）及 **`skipEnglishTranslation`** 标志（如中文原生 CN-CLIP/SigLIP 多语言版直接跳过 `BilingualQueryBridge.toClipPrompt` 翻译）。
     - **与手机端索引槽位解耦（工程定案）**：`text_only_companion` 仅注册为搜索查询空间，不占用移动端 `SemanticStage` / `ClipZeroShotSceneProvider` 的本地图像编码槽位；手机本机新拍照片的默认端侧分析仍使用内置 `EVA02-CLIP` 图像编码器，互不报错冲突。
   - **识别结果阶段级升格（外置盘 + 手机本地图片与视频全覆盖）**：
     - 快照、`patches/` 与本机 `analysis_state` 均记录 `(stageId, providerId, modelVersion, tier)`（区分 `MOBILE_FALLBACK` 与 `PC_HIGH`）。PC 重扫时可按阶段粒度仅重跑模型升级或手机兜底过的条目。
     - **换人脸模型时的姓名与标签继承**：重跑更换人脸模型产生新聚类时，PC 对同图新旧人脸检测框计算 `IoU >= 0.5`，结合 `deltas/` 中的单脸覆盖记录，按多数投票将原有 `personName` 与自定义身份标签自动继承至新 `clusterId`。
     - **手机本地图片与视频经局域网全媒体升格（已选全覆盖）**：PC 提供**免鉴权局域网直连** HTTP 升格服务（依托 MT3600BE 路由器 Wi-Fi 密码做网络边界隔离）。手机可在设置/维护页手动触发（或设为充电 + 指定家 Wi-Fi 自动）升级手机本地照片与视频：
       - **本地图片**：手机端压至合适分辨率（或 OCR 所需原图）小批量流式送往 PC 临时区算完回传；
       - **本地视频**：支持分片流式上传本地视频（或按阶段需要传输）至 PC `session_tmp_<uuid>/` 完成多帧抽取、人脸、ASR 语音转写、OCR、VLM 摘要与打点计算，算完立即删除 PC 临时视频并回传全部结果；
       - **断点续传与无状态人脸继承**：手机按媒体/批原子写回本机 Room（离家断网安全中断、回家续传）；PC 保持无状态，人脸 `IoU >= 0.5` 继承由手机端在发送前随带旧框元数据或接收响应后于本机 Room 事务内完成；若升格引入新语义 `spaceId`，手机将该轻量 Text-Only 包同步缓存在本机 `filesDir/models/<spaceId>/`，保证手机离线出门在外同样能搜索已升格的本地照片/视频。
5. **视频深度 AI 管道与播放器打点数据生成**：
   - PC 端对视频（含 T7 盘内视频与局域网升级的手机本地视频）使用 `ffmpeg`/硬件解码按镜头切换检测 + 等间隔抽取多关键帧：
     - 多帧人脸检测并做片内特征去重聚类后写入 `faces`；
     - 挑选最清晰/主体最佳帧生成 `256px` / `1280px` 封面入 `thumbs/`；
     - 对多关键帧抽取语义向量按时间段保存（底层检索时按同一媒体取 Max-Pooling，上层 `SearchResult` 接口不变）；
     - 抽取音轨做本地 ASR 语音转写（如 Whisper / SenseVoice）+ 关键帧大模型 OCR + 多帧 VLM 事件摘要，汇总写入可被 `MediaFts` 索引的文本字段；
     - 将人脸出场、语音命中句、OCR/VLM 关键事件的 `timestampMs` 列表（含简短提示语与类型）写入 `feature_store` 载荷，供客户端 Media3 视频播放器打点。

---

### 4.3 Android 端（LocalAlbum）核心改造

1. **存储抽象、多空间模型与外置库生命周期隔离（Shared `main` 层 + `full` 扩展）**：
   - 引入外置卷配置与在线状态表（`library_volumes`）及媒体归属列（`libraryId`、`relativePath`、`isOnline`、`syncTier`、`contentFingerprint`）；`media_embeddings`（仅 `full` 使用）主键调整为 `(mediaKey, spaceId)` 联合主键，允许同一媒体（如手机本地照片）同时保有本机默认空间与 PC 升格空间的向量，或平滑切换。
   - **多空间 RRF 融合搜索（`full`-only）**：`SemanticSearcher` 在搜索时针对当前在线且激活的所有活跃 `spaceId`（如本机 `EVA02-CLIP` 与 T7 `SigLIP2`）分别加载对应的轻量 Text-Only / TextEncoder（含 `SentencePiece` / `WordPiece` / `BPE` 与多张量绑定，按模型跳过英文翻译），取各自 Top-K 候选后经 `HybridSearchRanker` 通过 RRF（Reciprocal Rank Fusion）与 FTS4 结果统一融合排序，避免不同模型余弦分值不可比的问题；上层搜索页与接口保持不变。
   - **仅在线可见与秒级重连**：连接外置卷时对比 `manifest.current.json` 版本号与 `patches/`、`deltas/` 摘要；若快照未变则在事务内将该卷 `isOnline` 置为 `1` 并叠加新 `patches/` / `deltas/`（**约 0.2s 秒级恢复**）；若有新版快照则增量分片同步进本地库并更新版本号。断开连接时将该卷 `isOnline` 置为 `0`（仅包含离线外置媒体的自定义相册亦随之隐藏，混合相册仅展示在线与本机项），**全部主查询过滤 `isOnline = 1` 实现界面瞬间隐藏，绝不调用 `MediaDeletionCoordinator.purge`**；保留隐藏态索引行，并按 `ThumbnailSpec` 预算执行 LRU 管理，设置页提供“断连自动清空外置缩略图缓存”开关与“彻底移除该库（抹除本机关联索引与缓存）”操作。
   - **双端同图共存展示**：当同一物理文件（同 `fileSize` + `fingerprintHead` / 内容哈希）同时存在于手机本机与已挂载 T7 时，默认保留两份记录，并在时间线提供 **「全部 / 仅本机 / 仅外置」** 快捷筛选芯片，对已双端存在的文件标注“已双端备份”提示用户可安全清理释放本机空间。
2. **多协议接入与查看/播放/分享通道（`StorageBackend`）**：
   - 扩展 `MediaSource` 与目录选择器，除本地 `File` / `MediaStore` 外新增 **USB OTG（SAF `DocumentFile` 树 + 持久化 URI 权限）** 与 **SMB（连接 MT3600BE）**。
   - **流式加载与按需缓存**：为 Coil 新增支持直接读取 T7 预生成 `thumbs/grid`、`thumbs/preview` 以及原图的 SAF/SMB `Fetcher`；为 `MediaViewerScreen` 中的 Media3 `ExoPlayer` 提供支持随机 Byte-Range Seek 的 SMB/SAF `DataSource`，避免 4K 大视频整文件下载后才能播放。
   - **分享与导出适配**：点击分享或进入换脸等本地独占工具时，将目标外置媒体按需临时拉取到受控缓存目录后再交由 `FileProvider` 或推理插件使用，并在用毕受 LRU 回收。
   - **物理删除适配**：扩展 `PhysicalFileDeletion`，支持在回收站确认彻底删除时经由 `SafTreeDelete` 或 SMB 客户端删除外置盘原文件及对应 `thumbs/`。
3. **连接后与加路径交互边界**：
   - **路径智能探测向导**：在设置页添加目录（本机 / USB SAF / SMB）后先做 1～2 秒探测——若存在 `.localalbum/` 则弹出库概览并提供一键挂载加载；若为无索引的外部目录，默认仅登记目录或建基础时间线并提示交给电脑扫描，**绝不添加后就偷跑重识别**。
   - **多端协同防抢扫**：挂载时读取 `locks/scan.lease.json`，若电脑持锁活跃则在 `AlbumSyncStatusBanner` 友好提示进度并自动退让；遇到盘上新增未识别文件（或从未由 PC 扫过的外部目录）先直接展示基础 EXIF，标为“待电脑识别”，**仅在用户显式点击“使用本机兜底识别”且租约空闲时**才由手机通过 `StorageBackend` + `ExifExtractor` 遍历提取并输出 `patches/<deviceId>_<patchId>.zip` 与 `thumbs/`。
   - **视频播放器打点（`MediaViewerScreen`，`full`-only）**：在视频播放控制条上渲染来自 `feature_store` 的人物/台词/关键帧标记点，支持点击气泡或从搜索直达后跳转对应 `timestampMs` 播放。
4. **导入导出与数据迁移优化（与原有 v3 备份共存）**：
   - **双轨共存（工程定案）**：保留原有 `DatabaseExporter` / `DatabaseImporter`（`localalbum-ndjson-zip` v3）整库覆写恢复链路，专用于空白新手机整机全量复原；新增**作用域便携导出与合并导入器**，导出所选目录/相册为与 `.localalbum/` 同构的便携包（默认含元数据与缩略图，可选勾选附带原文件）。
   - **合并导入与路径重定位**：新合并导入器不清空已有库，按 `libraryId` 或 `(relativePath, fileSize, fingerprintHead)` 自动认领或由用户指定目标根目录映射，并按 LWW/集合语义合并标签、相册与人物编辑。
   - **流式传输与分片突破限制**：重构 `AlbumViewModel` 导出/导入，直接面向 SAF/SMB 流式读写，取消在 `cacheDir` 落完整临时 zip 的双倍空间占用；按表支持多文件分片（如 `embeddings_001.ndjson`）解除单条目 512MB / 总计 1GB 硬限制。
   - **手机 → T7 带索引冷归档迁移**：支持选取手机本地指定相册或时间区间照片，复制到 T7 指定库目录并校验内容哈希完整性后，将该批照片在本机的 AI 结果、人脸姓名、收藏、自定义相册与标签转换为 `patches/` + `deltas/` 合入 T7 `.localalbum/`（若 PC 正在持锁扫盘无需阻塞，仅当 T7 为只读挂载时提前阻止）；随后按用户确认策略清理手机本地原图（或先移入手机回收站缓冲）。
5. **人物页标签直接修改优化（`full`-only `FacesScreen`）**：
   - 在人物卡片与详情页提供显式、可直接点按的编辑入口修改主名称 `personName`，同时支持为人物簇附加多个**自定义身份标签/别名**（如“家人”“同事”“小名”），以 `faceKey` / `clusterUuid` 为锚点双向写入 `deltas/<deviceId>.ndjson` 并实时同步 `MediaFts`（搜人物名、别名或关系标签均可命中对应人物及照片）；在 PC 端更换模型重聚类时按同图人脸框 `IoU >= 0.5` 自动继承名称与标签。
6. **Full / Lite 双版本严密边界（消除歧义）**：
   - **共享层（`main`）—— Full 与 Lite 共用**：`StorageBackend`（SMB/SAF）、`library_volumes` 在线挂载隔离、路径探测向导、视频/图片流式缩略图与原图查看、双端同图识别筛选、自定义相册（UUID 同步）与用户标签同步、作用域导出/合并与冷归档迁移、共享回收站。
   - **Lite 版严格裁剪边界**：Lite 版挂载 T7 后**仅加载并展示**基础媒体信息、EXIF、预生成 `thumbs/`、自定义相册与用户标签；**不加载、不展示、不检索**人脸聚类、`faces`、语义向量、`ocrText`、`aiLabels` 与视频 AI 打点，继续保持 `KeywordSearchProfile.LITE` 跳过 AI/OCR 列，**不具备**手机本地局域网 AI 升格与外置盘手机兜底 AI 扫描入口，确保完全通过 `EditionConfigurationContractTest`、`ModelFlavorIsolationE2eTest` 与 `BoundedDataAccessArchitectureTest`。
   - **Full 版专属能力**：多类型文本编码器、多空间 `SemanticSearcher` + `HybridSearchRanker` RRF 融合、视频分段向量与 `feature_store` 播放器打点、OCR/VLM 检索、`FacesScreen` 人物主名与身份标签编辑/结构操作同步及 IoU 继承、手机本地图片/视频局域网升格与外置盘显式手机 AI 兜底。

---

## 5. 留给实施规划阶段的工程细节（What's Left to the Builder）

以下实现级决策刻意留到后续正式编排实施计划时结合代码细节敲定，但须严格满足本文档确定的不变式：

1. **Room 主键过渡方式**：是在 `media_items` 及下游 20 余张表引入独立 `mediaKey` 主键，还是对外置卷构造确定性规范键（如 `ext://<libraryId>/<relativePath>`）继续复用现有字符串 `filePath` 列并叠加 `libraryId`/`isOnline` 列，由实施阶段权衡迁移复杂度后定案（需确保外置路径绝不与本地 `/storage/...` 路径冲突且全部 Paging/FTS/Tombstone 链路一致）。
2. **Android SMB 与 SAF 底层库选型**：如 `smbj` 或其他轻量 SMB2/3 客户端库选型、连接池与断网重试退避参数，以及 Media3 自定义 Seekable `DataSource` 的缓冲块大小调优。
3. **Android 新增分词器具体实现与依赖**：如 SentencePiece（JNI / 纯 Java/Kotlin 实现）与 WordPiece 分词器在 Android 端的具体库选型、内存缓存策略及与 `MODEL_PACKAGE_SPEC` v2 的精确 JSON 字段名。
4. **PC 扫描器具体运行时依赖与打包**：如 Python 生态中具体 VLM / ASR（Whisper / SenseVoice）/ OCR / 向量模型的默认推荐清单、CUDA/DirectML/MPS/CPU 调度批大小及 Web 控制台前端框架选型。
5. **外置库自动挂载触发时机**：结合 Android `ConnectivityManager`（监听连入家里 Wi-Fi）、`UsbManager`（USB OTG 挂载广播）与前台恢复 30s 补偿的精确防抖与电源策略。
6. **Room Schema 迁移版本规划**：具体的 SQL `MIGRATION_36_37`+ 迁移脚本（含 `library_volumes`、跨端 UUID 相册/标签映射、`(mediaKey, spaceId)` 联合主键与人物身份标签表/列）、导出 `schemas/37.json` 与端到端测试夹具（含模拟 SMB/SAF 与 `patches/` + `deltas/` 合并的测试替身）。
