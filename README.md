# LocalAlbum

<p align="center">
  <img src="LocalAlbum.svg" alt="LocalAlbum Logo" width="120" />
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="Apache-2.0" /></a>
  <a href="https://android-arsenal.com/api?level=29"><img src="https://img.shields.io/badge/API-29%2B-brightgreen.svg" alt="API 29+" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.2-purple.svg" alt="Kotlin 2.2" /></a>
  <a href="https://github.com/r-y-ren/Local-Album/releases/latest"><img src="https://img.shields.io/github/v/release/r-y-ren/Local-Album?label=Download" alt="Latest Release" /></a>
  <a href="https://huggingface.co/renyxin/LocalAlbum-Models"><img src="https://img.shields.io/badge/Hugging%20Face-Model%20Hub-FFD21E.svg" alt="Hugging Face Model Hub" /></a>
</p>

<p align="center">
  <a href="#中文">中文</a> · <a href="#english">English</a>
</p>

LocalAlbum 是面向 Android 10 及以上的本地相册。它在手机上索引已有的照片和视频，并在本机完成搜索、整理和 AI 识别。需要更大的模型，或要转写视频里的语音时，可以把这部分计算交给你自己的电脑：同一 Wi-Fi、一根 USB 线，或 Tailscale 这类私有网络都可以。没有账号，照片也不会上传到公网。

LocalAlbum is a photo library for Android 10 and later. It indexes the pictures and videos already on the phone and searches, organizes, and recognizes them there. Heavier models and video speech-to-text can run on a computer you control, over the same Wi-Fi, a USB cable, or a private network such as Tailscale. There is no account, and photos are not uploaded to a public cloud.

[下载正式版 / Download](https://github.com/r-y-ren/Local-Album/releases/latest) · [模型下载中心 / Model Hub (HF)](https://huggingface.co/renyxin/LocalAlbum-Models) · [国内镜像 / HF Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models) · [手机端与模型指南](docs/ANDROID_GUIDE.md) · [Android & models guide](docs/ANDROID_GUIDE.en.md) · [电脑伴侣指南](docs/PC_COMPANION_GUIDE.md) · [PC companion guide](docs/PC_COMPANION_GUIDE.en.md) · [模型包规范](docs/MODEL_PACKAGE_SPEC.zh.md) · [Model spec](docs/MODEL_PACKAGE_SPEC.md) · [架构 / Architecture](ARCHITECTURE.md)

当前最新正式版是 **[0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)**。界面文案是中文；下面的英文说明会在每个入口旁标出应用里的原文字样。

The latest stable release is **[0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)**. The in-app UI is Chinese. The English guide below prints each control’s on-screen label next to its English name.

---

## 下载与模型包指引 / Downloads & Model Packages

### 中文速查

| 下载 / 获取内容 | 获取方式与存放说明 | 适用说明 |
| --- | --- | --- |
| **手机安装包**（Full / Lite） | 前往 **[v0.5.1 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)** 下载 `fullRelease` 或 `liteRelease` APK | 已内置默认端侧模型，安装即用 |
| **离线模型中心**（**34 个预打包 `.zip`**，可选） | **[Hugging Face 模型仓库 (`renyxin/LocalAlbum-Models`)](https://huggingface.co/renyxin/LocalAlbum-Models)**（[浏览文件](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main) · [国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main) · [`catalog.json`](https://hf-mirror.com/renyxin/LocalAlbum-Models/raw/main/catalog.json)）；命令行可运行 `python3 scripts/model_hub.py list --hf-mirror`（自动校验 SHA-256） | 涵盖手机端 `18` 包、电脑端 `12` 包及扩展文本伴侣 `4` 包；**从 HF 下载 `pc/` 预打包 `.zip` 无需安装 PyTorch**，历史基础包备份仍保留在 [v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.3.0) |
| **电脑伴侣与基础模型包** | 前往 **[v0.5.1 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)** 下载 `LocalAlbum-companion-v0.5.1.zip` | 解压后即可启动，压缩包内的 `dist/model_packages/` 已附带基础离线模型 |
| **电脑端经典高阶 5 件套导出**（可选） | 在伴侣目录运行：`python scripts/export_pc_model_suite.py all`（访问 Hugging Face 较慢加 `--hf-endpoint https://hf-mirror.com`） | 一键下载并打包 `xlm-roberta-large-vit-h-14`、`wd-eva02-large-tagger-v3`、`insightface-antelopev2`、`sensevoice-small-vad` 与 `ppocr-v6det-v5rec`；若不想本地装 PyTorch，也可直接从上方 HF `pc/` 下载现成 `.zip`。详见 [电脑伴侣指南](docs/PC_COMPANION_GUIDE.md) |
| **文本伴侣包**（`text_package.zip` · **电脑语义升级必需**） | **经典高阶 `xlm-roberta-large-vit-h-14` 直链**：[xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip)（约 783 MiB）；**HF 扩展语义模型伴侣包（4 个）**：[`companion_text/` (HF)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)；也可在 LAN 升级自动同步或从伴侣网页 **离线 AI 模型 → 下载文本伴侣包 (.zip)** 导出 | **电脑端升级后的语义搜索必须搭配对应的文本伴侣包**，手机才能把搜索词编码到电脑语义模型的向量空间中；导入后在 **AI 插件管理 → 文本伴侣** 查看 |

#### Hugging Face 模型中心目录直达（所有 `.zip` 均保持不解压）

| HF 目录 | 数量 | 直达链接 | 存放 / 导入位置 |
| --- | ---: | --- | --- |
| `mobile/`（`semantic` / `face` / `scene` / `ocr`） | 18 | [HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/mobile) · [国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/mobile) | Full 版手机：**设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)**（详见 [手机端与模型指南](docs/ANDROID_GUIDE.md)） |
| `pc/`（`semantic` / `scene` / `ocr` / `asr`） | 12 | [HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc) · [国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc) | 放入电脑伴侣 `dist/model_packages/` → 网页控制台 **离线 AI 模型 → 保存并热重载模型**（详见 [电脑伴侣指南](docs/PC_COMPANION_GUIDE.md)） |
| `companion_text/`（扩展 PC 语义伴侣包） | 4 | [HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text) | 与电脑端 `cn-clip-vit-l14-336` / `siglip2-so400m-384` / `fg-clip2-so400m` / `metaclip2-worldwide-huge-378` 配对，经 Full 版 **AI 插件管理 → 本地导入模型包 (.zip)** 导入 |

### English Quick Guide

| Item | Where to get & install it | Notes |
| --- | --- | --- |
| **Phone APK** (Full / Lite) | Download `fullRelease` or `liteRelease` from **[v0.5.1 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)** | Ships with built-in on-device default models ready out of the box |
| **Offline Model Hub** (**34 pre-packaged `.zip` files**, optional) | **[Hugging Face Model Hub (`renyxin/LocalAlbum-Models`)](https://huggingface.co/renyxin/LocalAlbum-Models)** ([Browse files](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main) · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main) · [`catalog.json`](https://hf-mirror.com/renyxin/LocalAlbum-Models/raw/main/catalog.json)); CLI: `python3 scripts/model_hub.py list --hf-mirror` (verifies SHA-256) | Covers `18` mobile, `12` PC, and `4` text-companion packs; **downloading pre-packaged `pc/` `.zip` files requires no PyTorch**. Legacy starter backup remains on [v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.3.0) |
| **PC companion & starter models** | Download `LocalAlbum-companion-v0.5.1.zip` from **[v0.5.1 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)** | Unpack and run; `dist/model_packages/` inside the archive already bundles starter offline models |
| **Classic high-tier PC 5-model export** (optional) | Run inside the companion folder: `python scripts/export_pc_model_suite.py all` (add `--hf-endpoint https://hf-mirror.com` if needed) | Downloads and packages `xlm-roberta-large-vit-h-14`, `wd-eva02-large-tagger-v3`, `insightface-antelopev2`, `sensevoice-small-vad`, and `ppocr-v6det-v5rec`; or grab pre-packaged `.zip` files directly from HF `pc/` without PyTorch. See [PC companion guide](docs/PC_COMPANION_GUIDE.en.md) |
| **Text companion package** (`text_package.zip` · **Required for PC semantic search**) | **Direct download for `xlm-roberta-large-vit-h-14`**: [xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip) (~783 MiB); **4 expanded HF semantic companions**: [`companion_text/` (HF)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text); or auto-sync over LAN/USB / Web Console (**离线 AI 模型 → 下载文本伴侣包 (.zip)**) | **Semantic search on PC-upgraded libraries requires the matching `text_package.zip` on the phone** to encode queries into the PC embedding space; import via **AI 插件管理 → 本地导入模型包 (.zip)** and manage under **文本伴侣** |

#### Hugging Face Model Hub Directory Map (keep every `.zip` unextracted)

| HF folder | Count | Direct links | Where to import / place |
| --- | ---: | --- | --- |
| `mobile/` (`semantic` / `face` / `scene` / `ocr`) | 18 | [HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/mobile) · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/mobile) | Full phone app: **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** (see [Android & models guide](docs/ANDROID_GUIDE.en.md)) |
| `pc/` (`semantic` / `scene` / `ocr` / `asr`) | 12 | [HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc) · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc) | Place in PC companion `dist/model_packages/` → Web Console **离线 AI 模型 → 保存并热重载模型** (see [PC companion guide](docs/PC_COMPANION_GUIDE.en.md)) |
| `companion_text/` (expanded PC semantic companions) | 4 | [HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text) | Pair with PC `cn-clip-vit-l14-336`, `siglip2-so400m-384`, `fg-clip2-so400m`, or `metaclip2-worldwide-huge-378`; import via Full **AI 插件管理 → 本地导入模型包 (.zip)** |

---

## 效果预览 / Screenshots

### 手机端 / Android

| 照片主页<br>Photo home | 相册<br>Albums | 外置存储与冷归档<br>Portable volumes | 电脑 AI 升级<br>PC AI upgrade |
| :--: | :--: | :--: | :--: |
| <img src="Renderings/Photo%20Page.jpg" alt="Photo home with source filter" width="210" /> | <img src="Renderings/Albums%20Portable.jpg" alt="Albums including a portable volume" width="210" /> | <img src="Renderings/Portable%20Volumes.jpg" alt="Portable storage and cold archive" width="210" /> | <img src="Renderings/Companion%20Upgrade.jpg" alt="LAN companion upgrade settings" width="210" /> |
| **精选推荐**<br>Featured | **重复照片**<br>Exact duplicates | **人物**<br>People | **语义搜索**<br>Semantic search |
| <img src="Renderings/Curated%20Recommendations.jpg" alt="Featured recommendations" width="210" /> | <img src="Renderings/Duplicate%20photo%20detection.jpg" alt="Exact duplicate detection" width="210" /> | <img src="Renderings/Face%20clustering.jpg" alt="People clusters" width="210" /> | <img src="Renderings/Semantic%20search_1.jpg" alt="Semantic search results" width="210" /> |

### 电脑伴侣 / PC companion (`python LocalAlbum.py`)

| 概览与进度<br>Dashboard | 离线模型<br>Models | 识别参数<br>Settings | 手机连接<br>Phone connection |
| :--: | :--: | :--: | :--: |
| <img src="Renderings/Web%20Console%20Dashboard.jpg" alt="Web console dashboard and progress" width="225" /> | <img src="Renderings/Web%20Console%20Models.jpg" alt="Offline model slots" width="225" /> | <img src="Renderings/Web%20Console%20Settings.jpg" alt="Recognition and tuning settings" width="225" /> | <img src="Renderings/Web%20Console%20Connect.jpg" alt="Wi-Fi and USB connection" width="225" /> |

---

## 中文

### 它解决什么问题

手机相册通常要在两件事里选一件：把照片交给云端，换来搜索和人物分组；或者把照片留在本地，然后自己记住每张图在哪个文件夹。LocalAlbum 走第三条路。索引、缩略图、全文检索和 AI 结果都写在你的设备或你自己的硬盘 / NAS 上。Full 版可以单独在手机上跑端侧模型，也可以把重活交给电脑上的离线 ONNX Runtime（CPU、CUDA、DirectML 或 MPS）。

同一套代码编出两个安装包：

| | Full | Lite |
| --- | --- | --- |
| 适合 | 要人物、自然语言搜图、OCR，或想用电脑算力 | 主要浏览、按文件名和标签查找、手动整理 |
| 安装包 | `fullRelease` | `liteRelease`（包名带 `.lite`，版本名带 `-lite`） |

### 三种用法

| 场景 | 你需要准备 | 然后做什么 |
| --- | --- | --- |
| **只在手机上用** | 安装 Full 或 Lite | 授予照片权限，在 **设置 → 图库与存储 → 本地目录与扫描** 加入 `DCIM` / `Pictures`，等扫描结束 |
| **手机 + 电脑**（推荐 Full `0.5.1`，最低兼容 `0.4.0-rc.1`） | 同一版本 Release 里的 Full 安装包和网页伴侣 | 解压并启动伴侣，浏览器打开 `http://127.0.0.1:8765`，把地址填进手机 **设置 → 图库与存储 → 电脑伴侣（局域网 AI 升级）**，点 **LAN 全量升级**（支持随时暂停与断点续扫） |
| **移动硬盘或 NAS** | 电脑先扫一遍该目录（可直连 USB，或直接在伴侣里 **连接 SMB 共享…** 挂载路由器 / NAS 共享目录） | 手机 **设置 → 图库与存储 → 外置存储与共享卷** 里探测并挂载。原图可以迁到外置盘，AI 结果留在索引里 |

正式版 [v0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1) 同时提供 Full 安装包、Lite 安装包和网页伴侣，不需要克隆仓库。连接伴侣要求手机客户端不低于 Full `0.4.0-rc.1`（推荐 `0.5.1`）。用法见 [电脑伴侣指南](docs/PC_COMPANION_GUIDE.md)。

### 功能

- **媒体库。** 在选定的文件夹根上，用 MediaStore 和文件系统并行索引图片与视频。支持全量与增量扫描、多级目录相册、自定义相册、标签、收藏、回收站，以及回到前台后的增量监听；照片页顶部快捷入口（收藏、精选、重复照片、人物、搜索）支持长按拖拽调整顺序。
- **检索。** 文件名、相机参数、场景、标签、OCR 文字和视频转写进入同一套全文索引（FTS4，含中文分词）。Full 版另外支持自然语言语义搜索。
- **整理与精选推荐 2.0。** 人物聚类、字节级完全重复检测（SHA-256）、重构版精选推荐（顶部横向主题卡 + 下方 3 列无限探索网格、可拖拽二维偏好象限 `贴合品味 ↔ 探索冷门 × 多元混搭 ↔ 风格聚焦`、本机多信号学习、图片/视频双向「找相似」与「少推此类」），以及把本机原图迁到外置卷的冷归档。归档后标签、人脸和语义向量仍可搜索。
- **远程挂载三级大缓存与零解压缩略图包。** 支持自定义总缓存上限（如 40 GB）与缩略图上限、三路（缩略图 / 原图 / 视频块）联动比例、挂载/首次打开自动后台预热（**缩略图极速包** `.tpack + .tidx` 零解压直读 → 剩余人脸头像/缩略图 → Wi-Fi/USB 下原图与视频片头）、调小超限自动腾挪、安全水位保护、零跳动网格及断连后离线浏览已缓存媒体。存量 NAS / OpenWrt 图库可用 `scripts/openwrt_pack_thumbs.sh` 原地打包成 `.tpack + .tidx`。
- **电脑伴侣。** 网页控制台接管手机相册的 AI 识别，或直接扫描移动硬盘 / SMB 目录并写出只读 `.localalbum/` 快照（默认采用 `sq8-v1` 标量量化向量，索引体积与内存占用减少约 75%）。支持极速 / 均衡 / 深度 / 自定义 4 档位与 36 项微调参数、定期检查点落盘、优雅暂停续扫与控制台一键关闭服务。**电脑端升级后的语义搜索必须搭配手机上的文本伴侣包（`text_package.zip`）**：局域网 / USB 升级时会自动下载缓存同一模型对应的文本伴侣包，扫外置盘 / NAS 生成在 `.localalbum/models/<spaceId>/text_package.zip` 的包也可通过 **AI 插件管理 → 本地导入模型包 (.zip)** 手动导入并在 **文本伴侣** 中管理。可以在扫描根里打开 **仅由电脑执行 AI 识别**，让手机只入库和生成缩略图。
- **可替换的端侧模型。** Full 版 **AI 插件管理** 可离线导入 `.zip` 模型包，在语义、场景、人脸、OCR 四个槽位间切换；官方包下载地址、导入重建与充电/温控调度见 [手机端使用与模型导入指南](docs/ANDROID_GUIDE.md)，打包格式见 [模型包规范（中文）](docs/MODEL_PACKAGE_SPEC.zh.md)。
- **备份。** 可导出跨设备便携归档（合并导入），或导出整库 JSON（先写入暂存区，再一次事务提交）。

Lite 的自动分析计划默认是空的，场景和质量只在你手动触发时运行。策略在 [`ScanFeaturePolicy.kt`](app/src/main/java/com/renyxin/localalbum/core/pipeline/ScanFeaturePolicy.kt)。实验性换脸（InSwapper）两个版本都是按需加载，不进入批量扫描。

### 手机上的入口

| 想做的事 | 页面 | 操作 |
| --- | --- | --- |
| 扫描本机相册 | **设置 → 图库与存储 → 本地目录与扫描** | 点 `+ DCIM`、`+ Pictures`，或自己选文件夹后开始扫描；本页含扫描控制、失败任务、忽略规则、`.nomedia` 与 **仅由电脑执行 AI 识别** |
| 让电脑跑 AI（Full `0.4.0-rc.1` 起，推荐 `0.5.1`） | **设置 → 图库与存储 → 电脑伴侣（局域网 AI 升级）** | 可选：在 **本地目录与扫描** 打开 **仅由电脑执行 AI 识别**。填入 `http://192.168.x.x:8765`，或 USB 转发后的 `http://127.0.0.1:8765`。点 **LAN 全量升级**（支持随时暂停并保留断点续扫）。进度在这张卡片和主界面底部都能看到 |
| 挂载硬盘或 NAS | **设置 → 图库与存储 → 外置存储与共享卷** | **探测并挂载外置库 / NAS**，选 USB 或 SMB；**远程缓存与离线预览** 独立子页面可自定义缓存上限（GB）、三路比例与离线浏览已缓存媒体。照片页可在全部来源、仅本机、仅外置之间切换 |
| 备份与数据迁移 | **设置 → 图库与存储 → 数据迁移与备份** | 导出跨设备便携归档或整库快照，以及自动识别格式的合并/覆盖导入 |
| 探索发现与偏好调节 | 照片页顶部 **精选** | 横向 **精选主题** 卡 + 下方 3 列无限探索网格；点顶栏象限图标拖动调整推荐偏好，长按网格项可「找更多相似 / 少推此类 / 定位到所在目录」 |
| 把原图挪出手机 | 外置存储与共享卷，或照片页长按多选 | **迁移本机照片到外置卷（冷归档）**，或底栏 **归档** |

### 启动电脑伴侣

正式版 [v0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1) 里包含：文件名带 `fullRelease` 的手机 Full 安装包、`liteRelease` 的 Lite 安装包，以及网页伴侣压缩包 `LocalAlbum-companion-v0.5.1.zip`。解压伴侣后按 [电脑伴侣指南](docs/PC_COMPANION_GUIDE.md) 启动，把终端里的地址填进手机并点 **LAN 全量升级**。不需要克隆源代码。Lite 和 `0.3.x` 及更早的 Full 没有电脑升级入口。

### 系统要求

| 项目 | 要求 |
| --- | --- |
| Android | 10（API 29）及以上。`compileSdk 37`，`targetSdk 35` |
| ABI | 真机 `arm64-v8a`，模拟器 `x86_64` |
| 存储权限 | Android 13+ 使用「照片和视频」（`READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`）。Android 10–12 使用「所有文件访问权限」（`MANAGE_EXTERNAL_STORAGE`） |
| 电脑伴侣 | 推荐手机客户端 Full `0.5.1`（versionCode 12），最低兼容 Full `0.4.0-rc.1`（versionCode 8）。Lite 与更早的 Full 不能连接 |
| 网络 | 不连接电脑和 NAS 时可以断网使用。连接伴侣时，客户端只接受回环、`.local` / `.lan`、RFC1918 局域网，以及 `100.64.0.0/10` 私有隧道地址 |

### 从源码构建

需要 JDK 17、Android SDK 37（`compileSdk 37`，`build-tools 36.0.0`）、NDK `27.0.12077973`、CMake `3.22.1`。

```bash
chmod +x scripts/download_models.sh
./scripts/download_models.sh

# Full 与 Lite 请分开执行，避免并行 KSP 写入竞态
./gradlew assembleFullDebug
./gradlew assembleLiteDebug
./gradlew testFullDebugUnitTest
./gradlew testLiteDebugUnitTest
PYTHONPATH=pc_scanner/src python3 -m pytest pc_scanner/tests -q
```

### 模型文件

端侧模型体积大，不放进 Git，按用途分为三个来源：

1. **随 APK 内置的默认权重**：克隆后运行 [`scripts/download_models.sh`](scripts/download_models.sh)，文件会进入 `app/src/main/assets/models/` 及对应 source set。
2. **预打包离线 `.zip` 模型包（34 个，手机 + 电脑 + 文本伴侣）**：托管在 [Hugging Face `renyxin/LocalAlbum-Models`](https://huggingface.co/renyxin/LocalAlbum-Models)（[国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models)），浏览器直下或运行 `python3 scripts/model_hub.py list --hf-mirror` / `./scripts/download_models.sh --hub --hf-mirror --list`。
3. **开发机自导出电脑端模型**：使用 [`scripts/export_pc_model_suite.py`](scripts/export_pc_model_suite.py) 导出到 `dist/model_packages/`。

正式签名从根目录 `keystore.properties` 读取，该文件不要提交；没有密钥时仍可编译出未签名 APK。

### 代码地图

模块边界和数据流的详细说明在 [ARCHITECTURE.md](ARCHITECTURE.md)。

| 位置 | 职责 |
| --- | --- |
| [`LocalAlbum.py`](LocalAlbum.py)、[`pc_scanner/`](pc_scanner/README.md) | 伴侣启动入口（含 `scripts/start_companion.{bat,ps1,sh}`）、网页控制台、本地 ONNX 管道、便携库快照，以及 `/api/lan/v1/` 升级服务 |
| [`scripts/export_pc_model_suite.py`](scripts/export_pc_model_suite.py) | 电脑端模型下载、词表裁剪和打包 |
| [`core/index/`](app/src/main/java/com/renyxin/localalbum/core/index/) | MediaStore 与文件系统混合索引、增量扫描 |
| [`core/portable/`](app/src/main/java/com/renyxin/localalbum/core/portable/)、[`core/storage/`](app/src/main/java/com/renyxin/localalbum/core/storage/) | USB / SMB 挂载、增量同步、冷归档 |
| [`core/pipeline/`](app/src/main/java/com/renyxin/localalbum/core/pipeline/) | 分阶段 AI 调度、断点续跑、进度 |
| [`app/src/full/`](app/src/full/) | Full 的人物、语义、OCR、局域网升级和文本伴侣包 |
| [`app/src/lite/`](app/src/lite/) | Lite 的策略和对应空实现 |

### 数据放在哪里

照片和视频留在手机，或留在你挂载的硬盘 / NAS 上。电脑控制台为手机做识别时不保存媒体文件；进度和目录选择日志不包含个人文件名、路径或 OCR 正文。重复检测只比较文件字节。换脸是实验功能，使用前请确认你有权处理画面中的人。安全问题的报告方式见 [SECURITY.md](SECURITY.md)。

### 延伸阅读

- [手机端使用与模型导入指南](docs/ANDROID_GUIDE.md)
- [电脑伴侣与手机升级指南](docs/PC_COMPANION_GUIDE.md)
- [模型包规范（中文）](docs/MODEL_PACKAGE_SPEC.zh.md) · [English](docs/MODEL_PACKAGE_SPEC.md)
- [架构说明](ARCHITECTURE.md)
- [参与贡献](CONTRIBUTING.md)
- [变更记录](CHANGELOG.md)

---

## English

### What it is for

A phone gallery usually asks you to pick one of two things: send photos to a cloud service in exchange for search and people grouping, or keep them local and remember which folder holds which picture. LocalAlbum is the third path. The index, thumbnails, full-text search, and AI results stay on the phone or on a drive or NAS you manage. The Full build can run models on the phone, or hand the heavy work to offline ONNX Runtime on your computer (CPU, CUDA, DirectML, or MPS).

One repository produces two installable apps:

| | Full | Lite |
| --- | --- | --- |
| Choose it when | You want people albums, natural-language search, OCR, or a PC to do the inference | You mostly browse, search by name and tags, and organize by hand |
| Package | `fullRelease` | `liteRelease` (application id suffix `.lite`, version suffix `-lite`) |

### Three ways to use it

| Setup | What to install | What you do |
| --- | --- | --- |
| **Phone only** | Full or Lite | Grant photo access. Under **Settings → 图库与存储 → 本地目录与扫描** (local library & scan), add `DCIM` / `Pictures` and wait for the scan |
| **Phone + PC** (Full `0.5.1` recommended; minimum `0.4.0-rc.1`) | The Full APK and the web companion package from the same Release | Unpack and start the companion, open `http://127.0.0.1:8765`, paste the address into **Settings → 图库与存储 → 电脑伴侣（局域网 AI 升级）**, and tap **LAN 全量升级** (supports pause & resume) |
| **USB drive or NAS** | Scan that folder on the PC first (via USB or directly via **连接 SMB 共享…** inside the companion) | On the phone, open **Settings → 图库与存储 → 外置存储与共享卷** (portable storage and shared volumes) and mount it. Originals can move to the external volume while tags, faces, and embeddings stay searchable |

Stable Release [v0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1) contains the Full APK, Lite APK, and the web companion archive. Cloning the repository is not part of that install. The phone client must be Full `0.4.0-rc.1` or newer (`0.5.1` recommended). See the [PC companion guide](docs/PC_COMPANION_GUIDE.en.md).

### Features

- **Library.** MediaStore and the filesystem index images and videos under the folder roots you add. Scans are full or incremental. The library has nested folders, custom albums, tags, favorites, a trash, a foreground listener for new files, and long-press drag-to-reorder Quick Access cards (**收藏 / 精选 / 重复照片 / 人物 / 搜索**) on the Photos tab.
- **Search.** Filenames, camera metadata, scenes, tags, OCR text, and video transcripts share one full-text index (FTS4, including Chinese). Full adds natural-language semantic search.
- **Organization & Curated Discovery 2.0.** People clustering, exact byte-for-byte duplicate detection (SHA-256), redesigned featured discovery (top horizontal theme row + 3-column infinite exploration grid, draggable 2D preference quadrant `贴合品味 ↔ 探索冷门 × 多元混搭 ↔ 风格聚焦`, on-device multi-signal feedback, photo & video bidirectional Find Similar and Show Less), and cold archive: move local originals onto an external volume and keep the AI index searchable.
- **Remote mount tiered cache & zero-unpack LSM thumbnail packfiles.** Custom total cache limit (e.g., 40 GB) and thumbnail cap, linked 3-way ratio sliders (thumbnails / originals / video chunks), automatic low-priority background pre-warming on mount (zero-unpack `.tpack + .tidx` **缩略图极速包** `pread` → residual face avatars & thumbnails → originals & video headers on Wi-Fi/USB), automatic shrink eviction when lowered below usage, available-space safety reserve, zero-jump grid, and offline browsing for cached remote items. Existing NAS / OpenWrt libraries can convert loose thumbnails in-place with `scripts/openwrt_pack_thumbs.sh`.
- **PC companion.** The web console can take over AI for the phone library, or scan a USB drive or SMB directory and write a read-only `.localalbum/` snapshot (defaulting to `sq8-v1` scalar quantization, cutting vector size and memory by ~75%). Includes 4 presets and 36 tunable parameters, periodic checkpoints with graceful pause/resume, a web **关闭服务** (stop server) action, and one-click startup scripts (`scripts/start_companion.{bat,ps1,sh}`). **Semantic search on PC-upgraded libraries requires the matching text companion package (`text_package.zip`) on the phone**: LAN/USB upgrades download and cache it automatically for each semantic model, or you can manually import `.localalbum/models/<spaceId>/text_package.zip` via **AI 插件管理 → 本地导入模型包 (.zip)** and manage it under **文本伴侣**. **仅由电脑执行 AI 识别** (PC-only AI) on a scan root leaves the phone doing ingest and thumbnails.
- **Swappable on-device models.** Full’s **AI 插件管理** (AI plugin manager) imports offline `.zip` packages and switches the semantic, scene, face, and OCR slots. See the [Android & offline model guide](docs/ANDROID_GUIDE.en.md) for downloads and post-switch rebuilds, and the [model package spec](docs/MODEL_PACKAGE_SPEC.md) for packaging rules.
- **Backup.** Export a portable archive that merges on another device, or a full-library JSON snapshot that is staged and then committed in one transaction.

Lite’s automatic analysis plan is empty. Scene and quality run only when you ask for them. The policy lives in [`ScanFeaturePolicy.kt`](app/src/main/java/com/renyxin/localalbum/core/pipeline/ScanFeaturePolicy.kt). Experimental face swap (InSwapper) loads on demand in both editions and is not part of the batch scan.

### On the phone

| Goal | Screen | Action |
| --- | --- | --- |
| Index the phone library | **Settings → 图库与存储 → 本地目录与扫描** | Tap `+ DCIM`, `+ Pictures`, or pick a folder, then start the scan; includes scan controls, failed tasks, ignore rules, `.nomedia`, and **仅由电脑执行 AI 识别** |
| Let the PC run AI (Full `0.5.1` recommended; min `0.4.0-rc.1`) | **Settings → 图库与存储 → 电脑伴侣（局域网 AI 升级）** | Optionally enable **仅由电脑执行 AI 识别** under **本地目录与扫描**. Enter `http://192.168.x.x:8765`, or `http://127.0.0.1:8765` after USB forwarding. Tap **LAN 全量升级** (supports instant pause & checkpoint resume). Progress appears on the card and along the bottom of the main screens |
| Mount a drive or NAS | **Settings → 图库与存储 → 外置存储与共享卷** | Tap **探测并挂载外置库 / NAS** and choose USB or SMB; configure custom GB limits, 3-way ratios, and offline cached browsing in the **远程缓存与离线预览** subpage. Photos tab filters all / phone / portable |
| Backup & migration | **Settings → 图库与存储 → 数据迁移与备份** | Export portable merge archives or full DB snapshots, and auto-detecting import/restore |
| Discovery & preference quadrant | Photos tab → **精选** | Browse horizontal **精选主题** cards and the 3-column infinite grid; tap the quadrant icon to tune preferences, or long-press an item for **找更多相似 / 少推此类 / 定位到所在目录** |
| Free phone storage | External storage subpage, or a long-press multi-select on Photos | **迁移本机照片到外置卷（冷归档）**, or **归档** in the bottom bar |

### Start the PC companion

Stable Release [v0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1) includes the `fullRelease` APK, `liteRelease` APK, and `LocalAlbum-companion-v0.5.1.zip`. Unpack the companion and follow the [PC companion guide](docs/PC_COMPANION_GUIDE.en.md), then paste the address from the terminal into the phone and tap **LAN 全量升级**. There is no repository clone. Lite and `0.3.x` or older Full builds have no such screen.

### Requirements

| Item | Requirement |
| --- | --- |
| Android | 10 (API 29) or newer. `compileSdk 37`, `targetSdk 35` |
| ABIs | `arm64-v8a` on devices, `x86_64` on emulators |
| Storage permission | Android 13+ uses Photos and videos (`READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO`). Android 10–12 uses all-files access (`MANAGE_EXTERNAL_STORAGE`) |
| PC companion | Full `0.5.1` (versionCode 12) recommended; minimum compatible client is Full `0.4.0-rc.1` (versionCode 8). Lite and older Full builds cannot connect |
| Network | The phone works with the network off when you are not using a companion or a NAS. The companion client accepts loopback, `.local` / `.lan`, RFC1918 LAN addresses, and private-tunnel addresses in `100.64.0.0/10` |

### Build from source

JDK 17, Android SDK 37 (`compileSdk 37`, `build-tools 36.0.0`), NDK `27.0.12077973`, and CMake `3.22.1`.

```bash
chmod +x scripts/download_models.sh
./scripts/download_models.sh

# Run Full and Lite separately to avoid KSP race conditions
./gradlew assembleFullDebug
./gradlew assembleLiteDebug
./gradlew testFullDebugUnitTest
./gradlew testLiteDebugUnitTest
PYTHONPATH=pc_scanner/src python3 -m pytest pc_scanner/tests -q
```

### Model files

On-device weights are large and are not stored in Git; they come from three sources:

1. **Built-in APK default weights**: After cloning, [`scripts/download_models.sh`](scripts/download_models.sh) places them under `app/src/main/assets/models/` and the flavor source sets that need them.
2. **Pre-packaged offline `.zip` bundles (34 packs: mobile, PC, and text companions)**: Hosted on [Hugging Face `renyxin/LocalAlbum-Models`](https://huggingface.co/renyxin/LocalAlbum-Models) ([HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models)) — download in a browser or via `python3 scripts/model_hub.py list --hf-mirror` / `./scripts/download_models.sh --hub --hf-mirror --list`.
3. **Custom PC model export**: [`scripts/export_pc_model_suite.py`](scripts/export_pc_model_suite.py) exports and packages PC companion models into `dist/model_packages/`.

Release signing reads `keystore.properties` in the repo root; do not commit that file. A build without it still produces an unsigned APK.

### Where the code lives

[ARCHITECTURE.md](ARCHITECTURE.md) is the module map and data-flow write-up. It is written in Chinese, with a short English summary at the top.

| Path | Responsibility |
| --- | --- |
| [`LocalAlbum.py`](LocalAlbum.py), [`pc_scanner/`](pc_scanner/README.md) | Companion launcher (`scripts/start_companion.{bat,ps1,sh}`), web console, local ONNX pipeline, portable snapshots, and `/api/lan/v1/` upgrade service |
| [`scripts/export_pc_model_suite.py`](scripts/export_pc_model_suite.py) | PC model download, vocabulary trim, and packaging |
| [`core/index/`](app/src/main/java/com/renyxin/localalbum/core/index/) | MediaStore plus filesystem indexing and incremental scans |
| [`core/portable/`](app/src/main/java/com/renyxin/localalbum/core/portable/), [`core/storage/`](app/src/main/java/com/renyxin/localalbum/core/storage/) | USB / SMB mount, delta sync, cold archive |
| [`core/pipeline/`](app/src/main/java/com/renyxin/localalbum/core/pipeline/) | Staged AI scheduling, resume, and progress |
| [`app/src/full/`](app/src/full/) | Full-only people, semantic, OCR, LAN upgrade, and the text companion package |
| [`app/src/lite/`](app/src/lite/) | Lite policy and the matching stubs |

### Where the data stays

Photos and videos remain on the phone or on a drive or NAS you mounted. While the console is recognizing a phone library it does not keep the media files, and progress and folder-picker logs omit personal filenames, paths, and OCR text. Duplicate detection compares file bytes. Face swap is experimental; use it only on images you have the right to modify. Report security issues as described in [SECURITY.md](SECURITY.md).

### Further reading

- [Android & offline model import guide](docs/ANDROID_GUIDE.en.md)
- [PC companion and phone upgrade guide](docs/PC_COMPANION_GUIDE.en.md)
- [Model package specification](docs/MODEL_PACKAGE_SPEC.md) · [中文](docs/MODEL_PACKAGE_SPEC.zh.md)
- [Architecture](ARCHITECTURE.md)
- [Contributing](CONTRIBUTING.md)
- [Changelog](CHANGELOG.md)
- [Security policy](SECURITY.md)

## License

Licensed under the [Apache License 2.0](LICENSE).
