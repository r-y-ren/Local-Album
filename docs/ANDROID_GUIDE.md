# LocalAlbum 手机端使用与模型导入指南

[English](ANDROID_GUIDE.en.md) · [电脑伴侣指南](PC_COMPANION_GUIDE.md) · [模型包规范](MODEL_PACKAGE_SPEC.zh.md)

本指南面向 Android 手机端用户（主要是 **Full** 版，部分章节同样适用于 **Lite** 版），集中说明：**离线模型包从哪下载、怎么导入与重建索引、性能/充电/温控调度怎么选、AI 识别偏好含义、精选推荐与二维偏好象限、远程挂载三级大缓存与离线预览，以及跨设备备份与冷归档**。

---

## 1. 三种 AI 模型方案怎么选

| 方案 | 适用版本 | 算力在哪跑 | 模型获取方式 | 特点与适用人群 |
| --- | --- | --- | --- | --- |
| **随包内置默认模型** | Full / Lite | 手机本机 | 安装 APK 即带齐，开箱可用 | 无需额外下载；Full 默认支持语义搜图、人物人脸、OCR 与场景；Lite 仅在手动触发时运行场景与画质 |
| **手机离线导入 `.zip` 模型包** | Full | 手机本机 | 从 [Hugging Face `renyxin/LocalAlbum-Models`](https://huggingface.co/renyxin/LocalAlbum-Models)（[国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models)）下载 `.zip` 后经系统文件选择器导入 | 在手机端升级/替换为更快、更轻量或更高精度模型（共 **18 个** `mobile/` 手机包，如 SigLIP 2、Chinese-CLIP、AuraFace、Places365、WD-ViT-v3 等） |
| **电脑伴侣 + 文本伴侣包（语义搜索必需）** | Full `0.5.1`+（兼容 `0.4.0-rc.1`+） | 电脑推理 + 手机端文本编码检索 | LAN 升级自动下发，或直接下载高阶伴侣包 [xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip) / 从伴侣网页 **下载文本伴侣包 (.zip)** 导入 | 最强效果与最高速度：手机不发热。**使用电脑升级的语义搜索必须配有对应文本伴侣包**；缓存后离开电脑仍可做自然语言搜图，见 [电脑伴侣指南](PC_COMPANION_GUIDE.md) |

> **小提示**：照片页顶部的快捷入口卡片（**收藏 / 精选 / 重复照片 / 人物 / 搜索**）支持**长按后左右拖拽调整显示顺序**，松手后自动记住位置（Lite 版不含「人物」卡片）。

---

## 2. 手机端离线模型下载与导入（Full）

出于离线隐私安全考虑，手机端 **不支持在 App 内联网直连下载远程模型**，所有扩展模型均通过本机文件导入，并在启用前自动完成 ZIP 安全校验（路径穿越 / Zip Bomb / 自定义算子拦截）与冒烟推理验证。

### 2.1 官方模型下载中心（Hugging Face & 国内镜像）

软件本体 APK 与电脑伴侣 `.zip` 托管在 GitHub Releases；**全部 18 个手机端 `.zip` 扩展包（含 5 个 Starter 基础包与更新后的 v2 `ppocr-v6det-v5rec.zip`）与 4 个扩展文本伴侣包**统一托管在 Hugging Face 模型仓库 **`renyxin/LocalAlbum-Models`**，手机端始终保持 **100% 离线**（外部下载后通过 SAF 导入 `.zip`）。

| 入口 | 官方 Hugging Face | 国内镜像（`hf-mirror.com`） |
| --- | --- | --- |
| 模型中心主页 | [huggingface.co/renyxin/LocalAlbum-Models](https://huggingface.co/renyxin/LocalAlbum-Models) | [hf-mirror.com/renyxin/LocalAlbum-Models](https://hf-mirror.com/renyxin/LocalAlbum-Models) |
| 手机端模型目录（`mobile/`，18 个） | [浏览 `mobile/`](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/mobile) | [浏览 `mobile/`（镜像）](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/mobile) |
| 扩展文本伴侣目录（`companion_text/`，4 个） | [浏览 `companion_text/`](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) | [浏览 `companion_text/`（镜像）](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text) |
| 机器可读索引（含 SHA-256） | [`catalog.json`](https://huggingface.co/renyxin/LocalAlbum-Models/raw/main/catalog.json) | [`catalog.json`（镜像）](https://hf-mirror.com/renyxin/LocalAlbum-Models/raw/main/catalog.json) |

> **历史备份**：5 个早期 Starter 基础包也保留在 GitHub **[v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.3.0)**；最新 `ppocr-v6det-v5rec.zip`（v2 / BGR 对齐）及全部 13 个扩展包请以 Hugging Face 为准。

#### 两种下载方式（任选其一，下载后**保持 `.zip` 不解压**）

- **方式 A：浏览器直接下载（推荐，无需 Python）**
  在手机或电脑浏览器打开上方 `mobile/`（或 `companion_text/`）链接 → 进入对应槽位子目录（`semantic` / `face` / `scene` / `ocr`）→ 点击目标 `.zip` 文件下载按钮，保存到手机「下载（Download）」目录。
- **方式 B：命令行下载（自动校验 SHA-256）**
  在仓库目录（或电脑伴侣目录）运行：
  ```bash
  # 查看全部手机端模型清单（国内推荐加 --hf-mirror）
  python3 scripts/model_hub.py list --platform mobile --hf-mirror
  # 按 ID 下载并自动校验 SHA-256（也可多个 ID 一起下载）
  python3 scripts/model_hub.py download siglip2-base-224-mobile wd-vit-tagger-v3-mobile-int8 --hf-mirror
  # macOS / Linux 也可用包装脚本
  ./scripts/download_models.sh --hub --hf-mirror --list
  ```

#### 全部 18 个手机端 `.zip` 模型包清单

| 槽位 | 模型 ID | HF 路径（`renyxin/LocalAlbum-Models`） | 批次 | 大小 | 特点与选用建议 | 上游许可 |
| --- | --- | --- | :---: | ---: | --- | --- |
| `semantic` | `eva02-clip-b16-224` | `mobile/semantic/eva02-clip-b16-224.zip` | Starter | 97.6 MB | 轻量高速 `224×224`，**中端机与大相册推荐入门** | MIT |
| `semantic` | `eva02-clip-l14-336` | `mobile/semantic/eva02-clip-l14-336.zip` | Starter | 268.6 MB | 高精度 `336×336` 低过滤检索，适合旗舰机 | MIT |
| `semantic` | `mobileclip2-s2` | `mobile/semantic/mobileclip2-s2.zip` | A | 176.8 MB | 极速现代双塔语义检索 | Apple AMLR |
| `semantic` | `cn-clip-vit-b16-mobile` | `mobile/semantic/cn-clip-vit-b16-mobile.zip` | B | 333.5 MB | 原生中文语义检索，无需英文翻译 | MIT |
| `semantic` | `xlm-roberta-base-vit-b32-mobile` | `mobile/semantic/xlm-roberta-base-vit-b32-mobile.zip` | B | 490.9 MB | 多语言低过滤 LAION-5B | MIT |
| `semantic` | `siglip2-base-224-mobile` | `mobile/semantic/siglip2-base-224-mobile.zip` | B | 642.5 MB | Google SigLIP 2 日常多语言检索 | Apache-2.0 |
| `semantic` | `fg-clip2-base-mobile` | `mobile/semantic/fg-clip2-base-mobile.zip` | B | 544.1 MB | 中英细粒度区域/细节语义理解 | Apache-2.0 |
| `face` | `insightface-buffalo-l` | `mobile/face/insightface-buffalo-l.zip` | Starter | 167.8 MB | SCRFD-10G + Glint360K 512 维，兼容聚类与换脸 | 非商用研究 |
| `face` | `antelopev2-mobile` | `mobile/face/antelopev2-mobile.zip` | A | 238.3 MB | 高精度 Glint360K-R100 人脸聚类 | 非商用研究 |
| `face` | `insightface-buffalo-s` | `mobile/face/insightface-buffalo-s.zip` | A | 14.3 MB | 极轻量人脸聚类，适合老旧手机 | 非商用研究 |
| `face` | `insightface-buffalo-m` | `mobile/face/insightface-buffalo-m.zip` | A | 156.5 MB | 体积与精度均衡人脸聚类 | 非商用研究 |
| `face` | `auraface-v1` | `mobile/face/auraface-v1.zip` | A | 246.4 MB | **商用友好**高精度人脸识别（搭配 SCRFD-10G） | Apache-2.0 |
| `face` | `adaface-ir101` | `mobile/face/adaface-ir101.zip` | B | 247.4 MB | 暗光/模糊/大姿态人脸高质量聚类（`recColorOrder=bgr`） | MIT |
| `scene` | `mobilenet-v3-large` | `mobile/scene/mobilenet-v3-large.zip` | Starter | 19.4 MB | 极速轻量 ImageNet-1K 1000 类 TFLite 分类 | Apache-2.0 |
| `scene` | `places365-resnet50-zh` | `mobile/scene/places365-resnet50-zh.zip` | A | 86.4 MB | 365 类真实场景分类，内置中文双语标签 | CC-BY-4.0 / BSD-like |
| `scene` | `wd-vit-tagger-v3-mobile-int8` | `mobile/scene/wd-vit-tagger-v3-mobile-int8.zip` | B | 167.6 MB | 手机端离线二次元/插画多标签打标 | Apache-2.0 |
| `ocr` | `ppocr-v6det-v5rec` | `mobile/ocr/ppocr-v6det-v5rec.zip` | Starter | 21.2 MB | PaddleOCR v6 Small 检测 + v5 Mobile 识别（v2 / BGR 对齐） | Apache-2.0 |
| `ocr` | `ppocr-mobile-v6det-v5srvrec` | `mobile/ocr/ppocr-mobile-v6det-v5srvrec.zip` | A | 80.8 MB | v6 Small Det + v5 Server Rec 高精度混合 OCR | Apache-2.0 |

#### 文本伴侣包清单（`text_only_companion`，配合电脑端语义模型使用）

| 文本伴侣包 / ID | 配对的电脑语义模型 | 来源与路径 | 大小 | 说明 |
| --- | --- | --- | ---: | --- |
| `xlm-roberta-large-vit-h-14_text_package.zip` | `xlm-roberta-large-vit-h-14` | [v0.5.1 Release 直链](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip) | ~783 MiB | 经典高阶 5 件套电脑语义模型必配伴侣包 |
| `cn-clip-vit-l14-336-text` | `cn-clip-vit-l14-336` | `companion_text/cn-clip-vit-l14-336-text.zip`（[HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)） | 181.0 MB | WordPiece 原生中文文本伴侣包（MIT） |
| `siglip2-so400m-384-text` | `siglip2-so400m-384` | `companion_text/siglip2-so400m-384-text.zip`（[HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)） | 1216.6 MB | 剪枝 Gemma 多语言文本伴侣包（Apache-2.0） |
| `fg-clip2-so400m-text` | `fg-clip2-so400m` | `companion_text/fg-clip2-so400m-text.zip`（[HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)） | 1028.2 MB | 剪枝 Gemma 中英细粒度文本伴侣包（Apache-2.0） |
| `metaclip2-worldwide-huge-378-text` | `metaclip2-worldwide-huge-378` | `companion_text/metaclip2-worldwide-huge-378-text.zip`（[HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)） | 884.3 MB | 无损剪枝 XLM-V 多语言文本伴侣包（Apache-2.0） |

> **许可提示**：InsightFace 预训练权重（`buffalo_*`、`antelopev2`）仅限非商业研究；如需商用友好的人脸识别方案，请优先选择 `auraface-v1`（Apache-2.0）或 `adaface-ir101`（MIT）。
>
> 如果你希望自行打包 HuggingFace、OpenCLIP 或自定义训练的 ONNX / TFLite 模型导入手机，请参考 [模型包规范（中文）](MODEL_PACKAGE_SPEC.zh.md) 并使用 `scripts/package_model_zip.py` 打包校验。

### 2.2 导入、切换与删除步骤

1. 在浏览器或传输工具中将 `.zip` 模型包保存到手机本地存储（不要解压）。
2. 打开 App，进入 **设置 → 更多功能 → AI 插件管理**。
3. 点击 **本地导入模型包 (.zip)**，在系统文件选择器中选中下载好的 `.zip` 文件（同样可直接导入电脑伴侣生成的文本伴侣包 `text_package.zip`，无需单独入口）。
4. 等待自动安全检查与冒烟测试通过（顶部显示进度条，完成后会弹出「导入成功」提示卡片）。
5. 下滑到 **AI 模型列表**，展开对应槽位（如「语义搜索」「人脸识别」或「文本伴侣」），即可：
   - **点选刚导入的模型** 设为当前启用；
   - **恢复默认**：随时一键回退回安装包内置模型；
   - **删除模型包**：点击删除清理磁盘与编译缓存（若正在使用，会自动安全回退为默认内置模型）。
   - **文本伴侣管理**：电脑伴侣升级后的语义搜索**必须搭配对应文本伴侣包**才能把查询词编码到电脑向量空间；使用仅由电脑扫好的外置盘 / NAS 或清理过应用数据后，可在电脑控制台 **离线 AI 模型 → 下载文本伴侣包 (.zip)** 下载（或拷取 `.localalbum/models/<spaceId>/text_package.zip`）后通过同一入口导入，并在 **文本伴侣** 栏核对维度/大小或按需删除。

### 2.3 重要：切换模型后请手动执行「分析重建」

- 切换任一槽位模型后，页顶会出现 **「模型已变更，建议手动重建受影响阶段」** 提示卡。
- **App 不会在切换瞬间擅自全库重跑**（避免耗电或打断当前整理）。请按提示点击 **前往按阶段重建**，在 **分析重建** 页面针对受影响阶段点击 **重新执行**，新导入的模型才会应用到已有老照片；新拍照片则会自动使用新模型。
- **向量空间隔离**：更换语义模型后，新旧模型的向量空间互不混用；在电脑伴侣与多个自定义语义模型之间切换时，原有索引数据各自安全隔离。

> **关于实验性「换脸」**：该功能仅在 **AI 插件管理** 底部（Lite 版在 **设置 → 更多功能 → 换脸**）按需加载运行，绝不进入后台批量扫描流程。

---

## 3. 扫描与分析性能、充电与温控保护

入口：**设置 → 更多功能 → 扫描与分析性能**。

- **设备概况与调度模式**：页面会显示当前 CPU 核心数与可用内存，并推荐合适的调度档位：
  - **自动推荐**：按当前手机内存自动匹配下面三档之一；
  - **稳定优先**：`250` 媒体窗口、阶段严格串行、1 路缩略图（适合 6–8 GB 内存或易发热设备）；
  - **均衡模式**：`500–1000` 媒体窗口、安全组合并行（人脸与质量并发）、3 路缩略图；
  - **性能优先**：最大安全窗口与 6 路缩略图并发（适合 12 GB+ 旗舰设备）。
  - *注：语义识别与 OCR 始终单路运行；内存紧张或机身明显升温时，后台会自动加入散热冷却间隔并降回单路。*
- **仅充电时自动运行 AI 分析（默认开启）**：
  - 避免白天日常使用手机时因跑模型而掉电或烫手。
  - 如果你希望现在插电之外临时马上跑完一批，可在同一页点击 **立即在后台分析（忽略本次充电限制）**，系统会开放 **2 小时免充电后台分析窗口**。

---

## 4. AI 识别与结果偏好（Full）

入口：**设置 → 更多功能 → AI 识别与结果偏好**。

| 模块 | 选项 | 建议与行为说明 |
| --- | --- | --- |
| **人物识别** | 人物归并（严格区分 / 标准 / 宽松归并）<br>最少成组人脸（1 / 2 / 3 / 5 张）<br>非真人图画过滤 | **非真人图画过滤**默认「智能跳过（保留照片与 Cosplay）」：自动避开纯插画/漫画/文档/截图里误检出人脸；若你相册就是二次元人物图且希望聚类，可切到「全部检测」。修改后建议到 **分析重建** 执行人物重新整理 |
| **OCR 文字识别** | 仅文档/截图/漫画（推荐）<br>所有媒体<br>关闭自动识别 | 默认只对文档、截图、漫画自动跑 OCR，大幅省时省电。任何普通风景/街拍照片，随时可在**大图查看页点击「提取文字」**单独按需识别 |
| **语义搜索** | 匹配严格程度（更多结果 / 标准 / 精确匹配）<br>默认结果数量（20 / 50 / 100 条） | 保存即刻对新搜索生效，无需重建索引 |
| **精选推荐** | 二维偏好象限（`贴合品味 ↔ 探索冷门` × `多元混搭 ↔ 风格聚焦`） | 已升级为可拖拽二维象限图，请在 **精选推荐** 页顶栏点击象限图标或筛选栏的象限状态胶囊实时调节（详见下方第 5 节） |

---

## 5. 精选推荐与二维偏好象限

进入照片页顶部快捷入口 **精选** 即可浏览重构后的双区融合内容发现页：

- **双区页面布局**：
  - 顶部为横向 **精选主题** 卡片行（品味挖宝、相似延展、视频遗珠、人物精选、语义微主题、主题盲盒、往日切片等），点击进入 3 列主题详情网格；
  - 中部为媒体类型筛选条（**全部 / 图片 / 视频**）与当前象限状态胶囊；
  - 下方为 **3 列无限探索网格**，支持滚动自动续加载、点击直达全屏预览。
- **推荐偏好象限**：点击顶栏右侧象限图标或中部状态胶囊打开 **推荐偏好象限** 底部面板（类似音乐随机偏好控件）：
  - **横轴 X**：**贴合品味** ↔ **探索冷门**
  - **纵轴 Y**：**多元混搭** ↔ **风格聚焦**（不依赖添加/拍摄时间，适合多来源混杂图库）
  - **手势与控制**：支持在画布内**拖拽圆点、点击跳转、双击归位中心**；底部提供 **自动过滤截图与文档** 开关（已收藏或打过标签的截图仍会保留）、**归位中心** 按钮与 **清空浏览与偏好记录** 按钮（带二次确认弹窗，仅清除本机记录的点击/停留/曝光历史与「少推此类」标记，不影响照片、收藏和自定义标签）。
- **本机多信号反馈与双向「找相似」**：
  - 所有互动信号（曝光、点击、停留时长、缩放、视频观看进度）**100% 留在本机数据库**，不上传任何数据；
  - 在推荐网格中**长按**任意项可选择 **找更多相似**、**少推此类**（底部弹出 **撤销** Snackbar）或 **定位到所在目录**；
  - 在全屏查看页中，**图片与视频均支持「找相似」与「少推此类」**。
- **Full 与 Lite 差异**：Full 版结合语义向量与微主题聚类进行多通道召回；Lite 版（及尚未完成语义编码的媒体）自动平滑降级为收藏、标签、画质与目录多样性推荐，无需额外配置。

---

## 6. 远程挂载三级大缓存与离线预览

入口：**设置 → 图库与存储 → 远程缓存与离线预览**。针对 SMB / NAS 等远程共享卷，提供大容量三级磁盘缓存与平滑加载机制（手机本地缩略图准备进度仅统计本机媒体，不计入远程挂载库；`v0.5.1` 起已恢复短边采样以提升本地缩略图清晰度）：

- **自定义容量上限（不设固定档位）**：
  - 直接输入 **总缓存上限 (GB)**（需 `>= 1 GB`，例如 `40`）和 **缩略图上限 (GB)**（需 `>= 0.25 GB`），点击 **应用** 生效；
  - 内置设备可用空间安全水位保护：当手机剩余空间不足时，实际有效上限会自动下调并给出红色提示，避免塞满机身存储。
- **三路联动分配比例（总和 100%）**：
  - 通过 **缩略图 / 原图 / 视频块** 三个联动滑块自定义配额占比，可随时点击 **恢复默认** 回到 `15% / 40% / 45%`；
  - 当缩略图配额触达 **缩略图上限 (GB)** 时，多余配额会自动分配给原图与视频块；
  - 页面顶部以三色进度条与可换行图例实时显示各路已用容量与有效上限；
  - **自动腾挪（无需手动点清理）**：当你调小缓存上限时，如果当前已用容量超出新上限，系统会自动清空原图与视频缓存以释放空间；如果当前已用未超出新上限，则直接缩小上限并保留现有缓存。
- **挂载 / 首次打开自动后台预热**：
  - 当检测到远端存在 `.localalbum/thumbs/packs/manifest.json` 时，Phase 0 会优先高速同步 **缩略图极速包**（`.tpack + .tidx`，零解压随机直读，无需在手机端创建数万个小文件），随后仅补齐未入包的剩余散落缩略图。
  - 挂载或首次打开在线外置卷时，会在低优先级后台通道自动按序预热四类缓存（各路达到约 85% 水位即停止，绝不挤占前台浏览）：① **人脸头像** → ② **网格缩略图**（优先复用极速包与伴侣预生成缩略图）→ ③ **照片原图**（仅 Wi-Fi / 无流量限制网络或 USB）→ ④ **视频片头与索引**（同网络保护）。
  - 预热进行时，设置卡片底部会显示当前预热阶段与已预热数量。
- **零跳动网格与优先调度**：
  - 缩略图持久化缓存到磁盘，配合固定比例网格，消除远程浏览时反复重载与位置跳动；
  - 前台打开原图/视频与当前视口缩略图优先于后台预取，提升大库滚动与点开响应速度。
- **离线浏览已缓存远程媒体**：
  - 开启 **离线时允许浏览已缓存远程媒体** 后，断开共享卷仍保留已索引列表，可直接浏览已缓存的缩略图、原图与已缓存视频片段；
  - 点击尚未缓存的远程项目，或在离线未缓存时执行分享 / 提取文字 / 删除等操作，会显示清晰的离线提示。

---

## 7. 数据迁移、备份恢复与冷归档

### 7.1 备份与恢复（**设置 → 图库与存储 → 数据迁移与备份**）

点击 **导出备份** 可选择两种格式：

1. **跨设备便携归档（推荐）**：
   - 可选范围：**全部媒体**、**指定目录**、**自定义相册** 或 **指定外置存储卷**；
   - 可选是否打包原图；
   - 在另一台手机上点 **导入/恢复** 时自动识别 ZIP 格式并**无损合并进现有相册与标签**，不覆盖当前设备其他照片。
2. **整库快照（覆盖恢复）**：
   - 导出完整的数据库索引、FTS、人脸聚类与语义向量；恢复时通过 Staging 暂存区校验并在单事务中原子提交（失败不破坏现有库）。

### 7.2 冷归档与外置盘（**设置 → 图库与存储 → 外置存储与共享卷**）

- 把旧照片迁移到手机外接 U 盘 / 移动硬盘或 NAS 时，使用 **迁移本机照片到外置卷（冷归档）**（或在照片页长按多选 → **归档**）。
- 原图会移出手机内部存储释放空间，**但已经识别好的标签、人物归类、OCR 文字与语义向量完整保留**；拔下硬盘后外置照片自动隐藏，再次接回或挂载后即时恢复浏览与搜图。

---

## 8. 常见问题排查

| 现象 | 原因与处理 |
| --- | --- |
| 扫描完根目录后照片已有缩略图，但人物/搜图一直不动 | 默认开启了 **仅充电时自动运行 AI 分析**。接上充电器，或在 **设置 → 扫描与分析性能** 点 **立即在后台分析（忽略本次充电限制）**；若开启了 **仅由电脑执行 AI 识别**，则由电脑伴侣接管计算 |
| 切换了新模型后，旧照片搜索结果或人物没有变化 | 需在 **AI 插件管理** 顶部点 **前往按阶段重建**（或从 **设置 → 图库与存储 → 本地目录与扫描 → 扫描控制 → 分析重建**），对对应阶段点 **重新执行** |
| 导入 `.zip` 模型包失败并提示被拒绝 | 检查是否满足规范：根目录包含 `manifest.json`、未解压体积 `<= 2 GiB`、ONNX IR 版本 `1..10`、仅使用标准算子域且无外部权重分片。详见 [MODEL_PACKAGE_SPEC.zh.md](MODEL_PACKAGE_SPEC.zh.md) |
| 二次元截图/漫展图没有识别出人脸，或风景照没有自动提取字 | 属于默认省电精确策略：可在 **设置 → AI 识别与结果偏好** 把 OCR 改为 **所有媒体**，或关闭 **非真人图画过滤** |
| 远程存储断开后点击图片或视频提示「尚未缓存到本地」 | 说明已开启 **离线时允许浏览已缓存远程媒体**，但该文件原图或对应视频片段尚未进入本机三级缓存。重新连接共享卷后打开即可自动缓存；若需更大缓存空间，可在 **设置 → 图库与存储 → 远程缓存与离线预览** 调高上限或调整三路比例 |
| 精选推荐总是偏向相近风格，或想重置推荐历史 | 在 **精选推荐** 页打开 **推荐偏好象限**，将圆点向 **探索冷门** 或 **多元混搭** 方向拖动（或双击归位中心）；如需重新开始偏好学习，点击 **清空浏览与偏好记录** |
| 想看哪些文件识别或生成缩略图失败 | 在 **设置 → 图库与存储 → 本地目录与扫描 → 扫描控制** 打开 **失败任务** 查看具体失败原因（权限、解码、超时等）并重试 |
