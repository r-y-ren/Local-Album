# LocalAlbum

<p align="center">
  <img src="LocalAlbum.svg" alt="LocalAlbum Logo" width="120" />
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="Apache-2.0" /></a>
  <a href="https://android-arsenal.com/api?level=29"><img src="https://img.shields.io/badge/API-29%2B-brightgreen.svg" alt="API 29+" /></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.2-purple.svg" alt="Kotlin 2.2" /></a>
  <a href="https://github.com/r-y-ren/Local-Album/releases/latest"><img src="https://img.shields.io/github/v/release/r-y-ren/Local-Album?label=Download" alt="Latest Release" /></a>
</p>

> Android 10+ 的本地智能相册，支持**端侧独立运行**与**PC 电脑伴侣离线算力协同**。所有照片索引、AI 识别、搜索与外置库挂载都在本地完成，零云端上传、零媒体留存。

[下载正式版 (GitHub Releases)](https://github.com/r-y-ren/Local-Album/releases/latest) · [网页端与手机端详细操作指南](docs/PC_COMPANION_GUIDE.md) · [中文](#中文) · [English](#english) · [模型包规范](docs/MODEL_PACKAGE_SPEC.md) · [架构文档](ARCHITECTURE.md)

---

## 新手 3 步快速上手

先按你的需求选择一种用法：

| 场景 | 适用人群 | 下载/启动方式 | 核心操作步骤 |
| --- | --- | --- | --- |
| **A. 纯手机端离线相册** | 只用手机管理本地照片、轻量浏览或端侧识图 | 安装 `fullRelease`（全功能 AI）或 `liteRelease`（轻量索引） | 1. 授予存储权限<br>2. **设置 → 扫描文件夹根目录** 添加 `DCIM` / `Pictures`<br>3. 等待后台扫描完成即可搜索与整理 |
| **B. 手机 + 电脑网页伴侣协同**（推荐） | 想用电脑 GPU/CPU 跑更大模型、处理视频 ASR、或直接扫描移动硬盘/NAS | 手机装 `fullRelease`；电脑端运行 `python LocalAlbum.py` | 1. 电脑启动 `python LocalAlbum.py`，浏览器打开 `http://127.0.0.1:8765`<br>2. 复制控制台顶部 **LAN 地址**（或点「手机连接」开启 USB 转发填 `http://127.0.0.1:8765`）<br>3. 手机 **设置 → 局域网电脑全量 AI 升级** 填入地址，点击 **「LAN 全量升级」** |

> 更完整的模型导出、WSL2 端口转发、外置存储 / NAS 探测挂载与冷归档说明，请查看 **[网页端与手机端使用指南（PC_COMPANION_GUIDE.md）](docs/PC_COMPANION_GUIDE.md)**。

---

## 效果预览 / Screenshots

### 手机端（Android 10+）

|                                  照片主页（来源筛选 + 双端标记）                                  |                                   相册（本机 + 外置卷）                                   |                                   外置存储 / NAS 与冷归档                                   |                                   局域网电脑 AI 升级设置                                    |
| :-----------------------------------------------------------------------------------------------: | :---------------------------------------------------------------------------------------: | :-----------------------------------------------------------------------------------------: | :-----------------------------------------------------------------------------------------: |
|       <img src="Renderings/Photo%20Page.jpg" alt="照片主页" width="210" />                        |       <img src="Renderings/Albums%20Portable.jpg" alt="外置相册" width="210" />           |        <img src="Renderings/Portable%20Volumes.jpg" alt="外置存储与共享卷" width="210" />   |       <img src="Renderings/Companion%20Upgrade.jpg" alt="局域网电脑 AI 升级" width="210" /> |
|                                          **精选推荐**                                             |                                     **重复照片检测**                                      |                                        **人物聚类**                                         |                                      **语义搜索（结果）**                                   |
| <img src="Renderings/Curated%20Recommendations.jpg" alt="精选推荐" width="210" />                 | <img src="Renderings/Duplicate%20photo%20detection.jpg" alt="重复照片检测" width="210" /> |        <img src="Renderings/Face%20clustering.jpg" alt="人脸聚类" width="210" />            |       <img src="Renderings/Semantic%20search_1.jpg" alt="语义搜索结果" width="210" />       |

### 电脑伴侣控制台（`python LocalAlbum.py`，100% 本地离线 ONNX）

| 概览与统一进度（自动 / 便携库 / 手机远程） | 5 槽位离线模型管理与热重载 | 手机连接（Wi-Fi / USB ADB 一键转发） |
| :--: | :--: | :--: |
| <img src="Renderings/Web%20Console%20Dashboard.jpg" alt="网页伴侣概览与进度" width="300" /> | <img src="Renderings/Web%20Console%20Models.jpg" alt="网页伴侣离线模型" width="300" /> | <img src="Renderings/Web%20Console%20Connect.jpg" alt="网页伴侣手机连接" width="300" /> |

---

## 中文

### 核心功能一览

- **本地媒体库**：在 **设置 → 扫描文件夹根目录** 添加路径后，使用 MediaStore 与文件系统双通道并行索引图片与视频；支持全量/增量扫描、多级目录相册、自定义标签、收藏、回收站与前台增量监听。
- **电脑伴侣控制台（PC 端网页 UI）**：在电脑运行 `python LocalAlbum.py` 自动打开可视化网页，通过本地 ONNX Runtime（CPU / CUDA / DirectML / MPS）执行图片与视频 AI 分析：
  - **接管手机相册 AI 识别**：手机设置填入伴侣地址后，一键发起分批识别；在 **设置 → 扫描文件夹根目录** 可按需打开 **「仅由电脑执行 AI 识别」**，手机仅做轻量入库与缩略图。
  - **直扫外置硬盘 / NAS 便携库**：在网页「便携库目录」添加移动硬盘或 SMB 挂载目录，生成只读 `.localalbum/` 快照后手机端秒级探测挂载，支持断连隐藏与重连恢复。
  - **文本伴侣包缓存**：更换或首次使用电脑语义模型时自动同步一次纯文本伴侣包（`text_package.zip`），之后升级自动命中本地缓存跳过下载。
- **检索与整理**：支持文件名、相机参数、场景、标签、OCR 文字与视频语音转写结果的全文检索（FTS4），以及 Full 版端侧/伴侣协同自然语言语义搜索、人物聚类、字节级重复照片检测与本机→外置卷冷归档。
- **端侧模型扩展**：Full 版「AI 插件管理」支持离线导入 `.zip` 模型包切换能力 Provider（规范见 [`docs/MODEL_PACKAGE_SPEC.md`](docs/MODEL_PACKAGE_SPEC.md)）。
- **备份与恢复**：支持导出/导入跨设备便携归档（无损合并）或整库 JSON 备份（staging + 单事务提交）。

### Full / Lite 版本区别

项目通过同一应用模块中的 `full` / `lite` product flavor 维护两个编译期版本：

| 能力模块 | Full 版 | Lite 版 |
| --- | --- | --- |
| 基础相册、时间线、收藏、回收站、重复照片、备份恢复 | 支持 | 支持 |
| 外置存储 / NAS 便携库挂载、冷归档迁移 | 支持 | 支持（手动场景/质量增强） |
| 人物聚类、自然语言语义搜索、OCR 全文识别 | 支持 | 不编译 |
| 电脑伴侣远程 AI 升级（Wi-Fi / USB / 私网）与文本伴侣包缓存 | 支持 | 不接入 |
| 实验性换脸（InSwapper） | 按需加载 | 按需加载 |

Lite 的自动分析增强计划默认为空（策略见 [`ScanFeaturePolicy.kt`](app/src/main/java/com/renyxin/localalbum/core/pipeline/ScanFeaturePolicy.kt)）。

### 手机端怎么操作（常用入口速查）

| 想做什么 | 打开手机里的哪个页面 | 点哪里 / 怎么配 |
| --- | --- | --- |
| **扫描手机本机相册** | **设置 → 扫描文件夹根目录** | 点击 `+ DCIM` / `+ Pictures` 或浏览文件夹，点扫描 |
| **让电脑帮手机跑 AI** | **设置 → 局域网电脑全量 AI 升级** | 1.（可选）在 **扫描文件夹根目录** 打开 **仅由电脑执行 AI 识别**<br>2. 在 **电脑伴侣服务地址** 填入电脑提示的地址（如 `http://192.168.x.x:8765` 或 USB 转发 `http://127.0.0.1:8765`）<br>3. 点击 **LAN 全量升级**；可在设置卡片内或主界面底部查看实时进度/取消 |
| **挂载移动硬盘 / NAS** | **设置 → 外置存储与共享卷** | 点 **探测并挂载外置库 / NAS**，选择 **USB** 或 **SMB** 即可导入电脑提前扫描好的 `.localalbum/` 索引 |
| **释放手机存储空间** | **设置 → 外置存储与共享卷**（或「照片」页长按多选） | 点 **迁移本机照片到外置卷（冷归档）**（或底栏「归档」），自动保留 AI 索引搬运到外置盘 |

### 电脑伴侣怎么启动与使用

1. **安装运行环境**（Python 3.10+）：
   ```bash
   pip install -e "./pc_scanner[server,imaging]"
   # NVIDIA 显卡请加装：pip install onnxruntime-gpu ；仅 CPU 请装：pip install onnxruntime
   # 视频抽帧与语音转写需要系统 PATH 中有 ffmpeg
   ```
2. **准备离线模型包**（放到 `dist/model_packages/`，首次使用运行一次）：
   ```bash
   python scripts/export_pc_model_suite.py --out-dir dist/model_packages all
   ```
   （含 `xlm-roberta-large-vit-h-14` 无损词表裁剪、`wd-eva02-large-tagger-v3`、`antelopev2`、`sensevoice-small-vad`；现有 `ppocr-v6det-v5rec.zip` 直接放入同目录即可加载。）
3. **一行启动网页控制台**：
   ```bash
   python LocalAlbum.py
   ```
   详细网页界面逐项操作与 WSL2 / USB / 私网教程见 **[docs/PC_COMPANION_GUIDE.md](docs/PC_COMPANION_GUIDE.md)**。

### 系统要求与权限

| 项目 | 要求 |
| --- | --- |
| Android | Android 10（API 29）及以上（`compileSdk 37` / `targetSdk 35`） |
| ABI | `arm64-v8a` 真机；`x86_64` 模拟器 |
| 媒体权限 | Android 13+ 需要“照片和视频”权限（`READ_MEDIA_IMAGES/VIDEO`）；Android 10–12 使用“所有文件访问权限”（`MANAGE_EXTERNAL_STORAGE`） |
| 网络边界 | 纯离线运行；电脑伴侣客户端仅放行 `localhost`、`.local`/`.lan`、RFC1918 局域网与 `100.64.0.0/10` 私有隧道 IP，主动拒绝公网地址 |

### 从源码构建

前置条件：JDK 17+、Android SDK 35、NDK `27.0.12077973`、CMake `3.22.1`。

```bash
chmod +x scripts/download_models.sh
./scripts/download_models.sh

./gradlew assembleFullDebug assembleLiteDebug
./gradlew testFullDebugUnitTest testLiteDebugUnitTest
PYTHONPATH=pc_scanner/src python3 -m pytest pc_scanner/tests -q
```

正式版签名从根目录 `keystore.properties` 读取（勿提交到版本控制）；未配置时可执行编译校验（输出未签名 APK）。

### 模块结构速览

> 详细模块责任与数据流见 [ARCHITECTURE.md](ARCHITECTURE.md)。

| 模块 | 责任 |
| --- | --- |
| [`LocalAlbum.py`](LocalAlbum.py) / [`pc_scanner/`](pc_scanner/) | PC 伴侣一行启动入口、Web 控制台、本地 ONNX 推理管道、便携库快照构建与 `/api/lan/v1/` 升级服务 |
| [`scripts/export_pc_model_suite.py`](scripts/export_pc_model_suite.py) | PC 端 5 槽位离线模型下载/导出、XLM-R 无损词表裁剪与打包脚本 |
| [`core/index/`](app/src/main/java/com/renyxin/localalbum/core/index/) | MediaStore + 文件系统混合索引、增量扫描与媒体监听 |
| [`core/portable/`](app/src/main/java/com/renyxin/localalbum/core/portable/) / [`core/storage/`](app/src/main/java/com/renyxin/localalbum/core/storage/) | USB SAF / SMB 外置便携库探测、只读/双通道挂载、Delta 增量同步与冷归档迁移 |
| [`core/pipeline/`](app/src/main/java/com/renyxin/localalbum/core/pipeline/) | 分阶段 AI 调度、断点续跑与全局进度 |
| [`full/`](app/src/full/) | Full 独占人物/语义/OCR Stage、`LanMediaUpgradeClient`、`LanUpgradeWorker`、`TextCompanionRegistry` 与对应 UI |
| [`lite/`](app/src/lite/) | Lite 策略、空 UI/Stage/Worker 桩与轻量索引能力 |

### 数据与隐私说明

- 照片与视频仅保留在你的设备或你自管的外置盘/NAS 中，不上传公网、无账号体系。
- 电脑网页控制台的目录浏览与阶段事件日志已做脱敏（目录选择器不返回媒体文件，进度与状态推送不传个人文件名/路径/OCR 文本）。
- 重复照片检测严格限定为字节级完全重复（SHA-256）；换脸功能仅作实验用途，请合规使用。
- 发现安全问题请参阅 [SECURITY.md](SECURITY.md)。

---

## English

### Overview & Quick Start

LocalAlbum is an Android 10+ local smart album supporting both **pure on-device indexing/AI** and an **offline PC companion console (`python LocalAlbum.py`)** powered by local ONNX Runtime (CPU / CUDA / DirectML / MPS). No cloud upload, no media retention on the PC server, and strict private-network-only enforcement.

- **Phone-only flow**: Install `fullRelease` (full AI + semantic search + people albums) or `liteRelease` (fast indexing + keyword search + manual scene/quality), grant storage access, and add folders under **Settings → 扫描文件夹根目录**.
- **Phone + PC Companion flow (Full edition)**:
  1. On PC: install dependencies (`pip install -e "./pc_scanner[server,imaging]"` + `onnxruntime` / `onnxruntime-gpu`), prepare models via `python scripts/export_pc_model_suite.py --out-dir dist/model_packages all`, and launch `python LocalAlbum.py`.
  2. Copy the Web Console LAN URL (or enable one-click USB ADB forwarding in the **手机连接** tab and use `http://127.0.0.1:8765`).
  3. On Android (**Settings → 局域网电脑全量 AI 升级**): paste the address and tap **LAN 全量升级** (optionally enable **仅由电脑执行 AI 识别** under scan roots so the phone skips heavy on-device inference). Both the phone UI and the PC dashboard show synchronized live progress; `text_package.zip` is cached locally per `spaceId` so subsequent runs skip re-downloading.
- **Portable USB / NAS libraries & Cold Archive**: Scan USB drives or SMB shares in the PC console to generate `.localalbum/` snapshots, mount them on Android via **Settings → 外置存储与共享卷**, and archive local media onto external drives without losing AI metadata.

See **[docs/PC_COMPANION_GUIDE.md](docs/PC_COMPANION_GUIDE.md)** for full step-by-step instructions (with Web & Android screenshots).

### Build & Tests

```bash
chmod +x scripts/download_models.sh
./scripts/download_models.sh

./gradlew assembleFullDebug assembleLiteDebug
./gradlew testFullDebugUnitTest testLiteDebugUnitTest
PYTHONPATH=pc_scanner/src python3 -m pytest pc_scanner/tests -q
```

### Documentation

- [PC companion & mobile upgrade guide (Web + Android)](docs/PC_COMPANION_GUIDE.md)
- [Model package specification](docs/MODEL_PACKAGE_SPEC.md)
- [Architecture overview](ARCHITECTURE.md)
- [Contributing guide](CONTRIBUTING.md)
- [Changelog](CHANGELOG.md)
- [Security policy](SECURITY.md)

## License

Licensed under the [Apache License 2.0](LICENSE).
