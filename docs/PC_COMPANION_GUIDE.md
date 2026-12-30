# LocalAlbum 电脑伴侣使用指南

[English](PC_COMPANION_GUIDE.en.md) · [手机端与模型指南](ANDROID_GUIDE.md) · [模型包规范](MODEL_PACKAGE_SPEC.zh.md)

电脑伴侣把照片和视频的 AI 识别放到你自己的电脑上运行（CPU、NVIDIA CUDA、Windows DirectML 或 Apple CoreML），100% 本地离线推理，不调用云端接口，也不在电脑上保留你的照片或视频。

**客户端版本要求**：推荐手机安装 **Full `0.5.1`（versionCode 12）**，最低兼容 Full `0.4.0-rc.1`（versionCode 8）。更早的 Full（0.3.x）与任何版本的 Lite 都没有「电脑伴侣（局域网 AI 升级）」，不能连接伴侣。

> 最新正式版：**[v0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)**（同时包含手机安装包与网页伴侣压缩包，普通用户不需要克隆源代码）。从源码试跑请看文末 [附：从源码运行](#附从源码运行)。

| 概览与进度 | 离线 AI 模型 | 识别参数 | 手机连接 |
| :--: | :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="概览与进度" width="240" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="离线 AI 模型" width="240" /> | <img src="../Renderings/Web%20Console%20Settings.jpg" alt="识别参数" width="240" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="手机连接" width="240" /> |

| 外置存储与冷归档 | 局域网电脑全量 AI 升级 | 本机与外置相册 |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="外置存储与共享卷" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="局域网电脑全量 AI 升级" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="本机与外置相册" width="240" /> |

---

## 1. 下载软件与选择模型方案

只需要在 **[v0.5.1 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)** 下载这两样东西：

| 文件 | 装在哪里 | 说明 |
| --- | --- | --- |
| 文件名带 `fullRelease` 的 `.apk` | 手机 | Full 正式版（带 `lite` 的不能连电脑） |
| `LocalAlbum-companion-v0.5.1.zip` | 电脑 | 解压后即见 `LocalAlbum.py`，**`dist/model_packages/` 里已附带开箱即用的离线模型** |
| [xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip) | 手机（高阶模型可选直下） | 若电脑采用方案 B 的高阶语义模型，且想直接拷贝/离线导入手机（约 783 MiB，含 `nfkcNormalize`），可直接在此下载 |

### 电脑端模型怎么选（三种方案按需选择）

| 方案 | 怎么获取 | 是否需要 PyTorch | 包含能力 |
| --- | --- | :---: | --- |
| **方案 A：开箱默认（最快上手）** | 解压 `LocalAlbum-companion-v0.5.1.zip` **直接使用**，无需额外下载 | 否 | `dist/model_packages/` 已自带轻量化 `semantic`、`scene`、`face`、`ocr` 模型，装好依赖就能跑 |
| **方案 B：Hugging Face 预打包模型中心（推荐扩展）** | 从 **[`renyxin/LocalAlbum-Models` (`pc/`)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc)**（[国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc)）直接下载 `.zip` 放入 `dist/model_packages/`（浏览器直下或运行 `scripts/model_hub.py`） | **否** | **12 个**预打包电脑端扩展模型覆盖全部 5 个槽位（含 RAM++、Whisper Large-v3-Turbo、MetaCLIP 2、SigLIP 2、FG-CLIP 2、Chinese-CLIP、PP-OCRv5 Server、Paraformer、FireRedASR2 等） |
| **方案 C：经典高阶 5 件套一键导出** | 在解压目录执行：<br>`python scripts/export_pc_model_suite.py all` | 是 | 一键下载并打包 `xlm-roberta-large-vit-h-14`、`wd-eva02-large-tagger-v3`、`antelopev2`、`sensevoice-small-vad` 与 `ppocr-v6det-v5rec` |

- 访问 Hugging Face 较慢时，导出命令加 `--hf-endpoint https://hf-mirror.com`，模型中心 CLI 加 `--hf-mirror`。
- 手机端单独切换端侧模型用的 18 个 `.zip` 包见 [手机端使用与模型导入指南](ANDROID_GUIDE.md)；文本伴侣包（`xlm-roberta-large-vit-h-14` 直链及 4 个 HF `companion_text/` 包）详见第 4 节。

### 扩展离线模型包（Hugging Face Model Hub · 12 个 `pc/` 包全覆盖）

**两种下载方式（下载后均保持 `.zip` 不解压，直接放入伴侣目录的 `dist/model_packages/`）：**

- **浏览器直接下载（无需 Python / PyTorch）**：打开 [`pc/` (HF)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc) 或 [`pc/` (国内镜像)](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc) → 进入对应槽位子目录（`semantic` / `scene` / `ocr` / `asr`）→ 下载 `.zip` 到 `dist/model_packages/`。
- **命令行下载（自动校验 SHA-256）**：
  ```bash
  python3 scripts/model_hub.py list --platform pc --hf-mirror
  python3 scripts/model_hub.py download whisper-large-v3-turbo-vad ram-plus-swin-large --out-dir dist/model_packages --hf-mirror
  ```

下载完成后，在网页控制台进入 **离线 AI 模型 → 保存并热重载模型** 即可识别并启用（Windows 终端如只有 `python` 命令，将上方 `python3` 替换为 `python` 即可）。

| 槽位 | 模型 ID | HF 路径（`renyxin/LocalAlbum-Models`） | 大小 | 配对文本伴侣（`companion_text/`） | 架构族 / 说明 | 上游许可 |
| --- | --- | --- | ---: | --- | --- | --- |
| `semantic` | `mobileclip2-s4` | `pc/semantic/mobileclip2-s4.zip` | 789.6 MB | —（按需由伴侣导出） | `clip_dual_encoder_onnx`：高速高准确度英文语义编码器 | Apple AMLR |
| `semantic` | `cn-clip-vit-l14-336` | `pc/semantic/cn-clip-vit-l14-336.zip` | 719.9 MB | `cn-clip-vit-l14-336-text` | `clip_dual_encoder_onnx`：原生中文语义检索主力模型 | MIT |
| `semantic` | `siglip2-so400m-384` | `pc/semantic/siglip2-so400m-384.zip` | 1975.3 MB | `siglip2-so400m-384-text` | `clip_dual_encoder_onnx`：旗舰级日常多语言图文检索 | Apache-2.0 |
| `semantic` | `fg-clip2-so400m` | `pc/semantic/fg-clip2-so400m.zip` | 1666.1 MB | `fg-clip2-so400m-text` | `clip_dual_encoder_onnx`：中英细粒度长文本语义检索 | Apache-2.0 |
| `semantic` | `metaclip2-worldwide-huge-378` | `pc/semantic/metaclip2-worldwide-huge-378.zip` | 2005.0 MB | `metaclip2-worldwide-huge-378-text` | `clip_dual_encoder_onnx`：旗舰多语言低过滤检索（无损剪枝 XLM-V 伴侣） | Apache-2.0 |
| `scene` | `wd-swinv2-tagger-v3` | `pc/scene/wd-swinv2-tagger-v3.zip` | 351.5 MB | — | `multilabel_tagger_onnx`：高质量二次元/插画多标签打标 | Apache-2.0 |
| `scene` | `wd-convnext-tagger-v3` | `pc/scene/wd-convnext-tagger-v3.zip` | 351.7 MB | — | `multilabel_tagger_onnx`：高速卷积架构多标签打标 | Apache-2.0 |
| `scene` | `ram-plus-swin-large` | `pc/scene/ram-plus-swin-large.zip` | 1307.7 MB | — | `ram_tagger_onnx`：4,585 类写实照片中英双语打标 | Apache-2.0 |
| `ocr` | `ppocr-v5-server` | `pc/ocr/ppocr-v5-server.zip` | 149.2 MB | — | `ppocr_db_ctc_onnx`：最高精度文档/截图 OCR（Server Det+Rec） | Apache-2.0 |
| `asr` | `paraformer-zh-vad` | `pc/asr/paraformer-zh-vad.zip` | 201.3 MB | — | `paraformer_vad_onnx`：超快纯中文视频字幕转写 | Apache-2.0 / ModelScope |
| `asr` | `firered-asr2-ctc-vad` | `pc/asr/firered-asr2-ctc-vad.zip` | 513.2 MB | — | `firered_ctc_vad_onnx`：高准确度中英混说视频语音转写 | Apache-2.0 |
| `asr` | `whisper-large-v3-turbo-vad` | `pc/asr/whisper-large-v3-turbo-vad.zip` | 621.8 MB | — | `whisper_vad_onnx`：99 语言通用视频转写（128-mel） | MIT |

> **跨端通用说明**：HF 仓库 `mobile/{face,scene,ocr}/` 下的 `.zip` 模型包（例如 `auraface-v1`、`adaface-ir101`、`insightface-buffalo-s/m/l`、`antelopev2-mobile`、`places365-resnet50-zh`、`ppocr-v6det-v5rec`）同样可以直接放入电脑伴侣的 `dist/model_packages/` 加载使用（详见 [手机端与模型指南](ANDROID_GUIDE.md)）。其中 InsightFace 权重（`buffalo_*`、`antelopev2`）仅限非商业研究。

---

## 2. 安装手机与启动电脑伴侣

### 手机准备
1. 在手机安装同版本 Release 的 **Full APK**。
2. 打开 LocalAlbum，授予「照片和视频」（Android 13+）或「所有文件访问」（Android 10–12）。
3. 进入 **设置 → 图库与存储 → 本地目录与扫描**，点 `+ DCIM` 或 `+ Pictures` 等常用目录；若只想让电脑负责 AI 计算，可打开同页的 **仅由电脑执行 AI 识别**（手机端仅索引入库并准备本地缩略图，不会进入手机端 AI 识别）。

### 电脑环境与启动
电脑需安装 [Python 3.10+](https://www.python.org/downloads/)（Windows 安装器请勾选 **Add python.exe to PATH**）。视频语音转写另需 `ffmpeg`（Windows：`winget install Gyan.FFmpeg`）；USB 有线转发另需 Android Platform-Tools `adb`（Windows：`winget install Google.PlatformTools`）。仅用 Wi-Fi 处理照片可先不装这两项。

1. 解压 `LocalAlbum-companion-v0.5.1.zip` 到固定目录（如 `Documents\LocalAlbum`），终端进入该目录并创建虚拟环境：

   **Windows PowerShell：**
   ```powershell
   py -3 -m venv .venv
   .\.venv\Scripts\Activate.ps1
   python -m pip install -e "./pc_scanner[server,imaging]"
   # 若需让伴侣直接扫描路由器/NAS 的 smb:// 共享目录，改用：
   # python -m pip install -e "./pc_scanner[server,imaging,smb]"
   ```
   *(若激活脚本被系统策略拦住，先执行 `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`)*

   **macOS / Linux：**
   ```bash
   python3 -m venv .venv
   source .venv/bin/activate
   python -m pip install -e "./pc_scanner[server,imaging]"
   # 需要直连 smb:// 共享时改用 "./pc_scanner[server,imaging,smb]"
   ```

2. 在 `(.venv)` 已激活的情况下，**按显卡选装一个** ONNX Runtime：

   | 硬件 | 安装命令 |
   | --- | --- |
   | NVIDIA 独立显卡（推荐） | `python -m pip install onnxruntime-gpu` |
   | 仅 CPU | `python -m pip install onnxruntime` |
   | Windows 核显 / AMD（DirectML） | `python -m pip install onnxruntime-directml` |

3. *(可选)* 如需升级到高阶 5 件套，此时运行一次即可（约需 20 GB 磁盘空间）：
   ```bash
   python scripts/export_pc_model_suite.py all --hf-endpoint https://hf-mirror.com
   ```

4. 启动控制台（以后每次使用直接运行这一行，或双击 `scripts\start_companion.bat`）：
   ```bash
   python LocalAlbum.py
   # 一键脚本：Windows 双击 scripts\start_companion.bat（或 .\scripts\start_companion.ps1）
   #           Linux / macOS 运行 ./scripts/start_companion.sh
   ```

浏览器会自动打开 `http://127.0.0.1:8765`。请确认顶部显示正确的推理设备（如 `CUDA GPU`），左侧 **离线 AI 模型** 列表中已加载模型。关掉浏览器窗口不会停掉服务；需要停止时点网页右上角 **关闭服务**（若当前有扫描或传输进行中，可确认立即强制关闭并彻底释放进程与 `8765` 端口）或在终端按 **Ctrl+C**。

可选启动参数：`--device auto|cpu|cuda|directml|mps`、`--port`、`--model-dir`、`--no-browser`。

---

## 3. 连接手机并开始升级

1. **选择连接方式**：
   - **同一 Wi-Fi（最常用）**：在网页 **手机连接 → Wi-Fi 局域网连接** 点 **一键复制**（Windows 防火墙弹出时请允许 Python 访问**专用网络**）。
   - **USB 数据线（首次大包推荐）**：手机开启 **USB 调试** 接上电脑 → 网页 **手机连接** 点 **刷新设备 → 一键开启 USB 转发** → 手机端填页面给出的 `http://127.0.0.1:8765`。
   - **Tailscale / Headscale / WireGuard 私网**：填入电脑的 `100.64.0.0/10` 隧道地址（如 `http://100.x.x.x:8765`）；公网域名与公网 IP 会被拒绝。
2. **开始升级**：
   - 手机打开 **设置 → 图库与存储 → 电脑伴侣（局域网 AI 升级）**，粘贴地址，点击 **LAN 全量升级**（过程中支持随时暂停并保留断点检查点，下次直接续扫跳过已完成项）。
   - 网页 **概览与进度** 右上角切换为 **手机远程**（或 **自动**）可同步查看进度与阶段耗时；可打开 **家庭 Wi-Fi 且充电时自动升级** 以便后续自动增量补全。

---

## 4. 必读：语义搜索与文本伴侣包（`text_package.zip`）

- **为什么必须要有文本伴侣包**：电脑语义模型（如 `xlm-roberta-large-vit-h-14`）生成的向量与手机内置模型属于不同向量空间。**手机端必须安装同一语义模型对应的 `text_package.zip`**，才能把你输入的自然语言搜索词编码到电脑向量空间里；缺少它时，手机无法对电脑升级或电脑扫描出的结果执行语义搜图。
- **来源与放到手机上的方法**（三种途径任选其一，最终结果完全相同）：
  1. **LAN / USB 升级自动下发（最省事）**：手机点 **LAN 全量升级** 时自动从电脑下载并缓存（约 780 MB+），只要不更换语义模型或清除 App 数据，后续不再重复下载。
  2. **官方直链单独下载（适合提前备好文本伴侣包 / 外置库直接导入）**：
     - 经典高阶 `xlm-roberta-large-vit-h-14`：直接下载 **[xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip)**（约 783 MiB）。
     - 4 个 HF 扩展语义模型伴侣包（`cn-clip-vit-l14-336-text` / `siglip2-so400m-384-text` / `fg-clip2-so400m-text` / `metaclip2-worldwide-huge-378-text`）：前往 **[`companion_text/` (HF)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text)** · [国内镜像](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)（完整对照与体积见 [手机端与模型指南](ANDROID_GUIDE.md)）。
  3. **从伴侣网页或外置盘导出**：在电脑网页控制台打开 **离线 AI 模型**，点击语义模型卡片下的 **下载文本伴侣包 (.zip)**（或拷取外置盘 `.localalbum/models/<spaceId>/text_package.zip`）传到手机。
  - 若走第 2 或第 3 种方式拿到 `.zip`，在手机进入 **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** 直接选择该 `.zip`（不要解压）即可。
- **查看与离线使用**：导入后可在 **AI 插件管理 → AI 模型列表 → 文本伴侣** 查看维度、体积或删除。文本伴侣包留在手机上后，**关闭电脑或断网依然可以直接语义搜图**。

---

## 5. 可选：扫描移动硬盘或远程 NAS（SMB）

仅帮手机本机照片做 AI 识别时，网页 **便携库目录** 保持为空即可。

1. **添加库路径**：在控制台 **便携库目录**，可点 **浏览…** 选定插在电脑上的硬盘或已挂载目录后点 **添加库**；也可直接点 **连接 SMB 共享…** 输入路由器 / NAS 地址（如 `smb://192.168.8.1/Share`，需安装 `pc_scanner[smb]`），浏览挑选子目录后直接远程扫描。
2. **开始扫描**：回到 **概览与进度** 点 **全量扫描**；之后新增文件用 **增量扫描**；若更换了部分模型或修复规则（如补充视频 ASR、更新场景/OCR），用 **阶段升级** 仅重跑受影响阶段并自动复用未变动表的快照分片。
3. **手机挂载与冷归档**：扫完后根目录生成只读 `.localalbum/`（含自动生成的 `.localalbum/thumbs/packs/` `.tpack + .tidx + manifest.json` 零解压缩略图极速包；已有存量散落缩略图的 NAS / OpenWrt 图库可用 `scripts/openwrt_pack_thumbs.sh` 原地流式打包）。手机 **设置 → 图库与存储 → 外置存储与共享卷 → 探测并挂载外置库 / NAS** 即可浏览；**设置 → 图库与存储 → 远程缓存与离线预览** 支持自定义总缓存上限（GB）、缩略图上限、三路（缩略图 / 原图 / 视频块）联动比例及断连后离线浏览已缓存媒体，大幅改善远程浏览的流畅度与零跳动体验。照片页支持 **全部来源 / 仅本机 / 仅外置** 切换，并可在手机用 **迁移本机照片到外置卷（冷归档）** 释放手机空间。手机改过的人物名字可用伴侣的 **压缩快照** 写回外置库。
4. **外置库语义搜索提示**：挂载外置盘/SMB 时**不会自动导入** `.localalbum/models/<spaceId>/text_package.zip`，请按上文 **第 4 节** 确保手机 **AI 插件管理 → 文本伴侣** 里已有对应包。

---

## 6. 识别参数、断点续扫与硬件推荐

控制台左侧 **识别参数** 提供 **4 个档位** 和 **4 组折叠自定义项**（共 36 项参数），保存后对下一次本地扫描和手机升级生效：

- **档位**：**极速模式**（仅 I 帧快抽、关闭视频 OCR、高并发）、**均衡模式（推荐）**（10 秒以上视频切入 I 帧快抽、采样 OCR、每 500 条检查点）、**深度精扫**（最多 24 帧等距采样、全关键帧 OCR）、**自定义**（改动任意细节自动切入）。
- **默认 `sq8-v1` 标量量化**：向量分片与手机内存占用比原始 `float32-le` 减少约 **75%**，导入手机无需转码。
- **断点续扫与优雅暂停**：默认每 `500` 条（`checkpointInterval`）写盘一次；长任务点击 **暂停并保存进度** 会在完成当前微批后发布快照，下次点 **增量扫描** / **阶段升级** 直接续跑，并默认按手机忽略规则与 `.nomedia` 跳过无关目录。
- **流水线优化**：INT8 量化语音模型（如 `SenseVoice-Small` `model.int8.onnx`）自动卸载到 CPU 后台线程与 `ffmpeg` 并行重叠；非本地 SMB 扫描自动开启两批流水线预取与持久解码池，减少 I/O 等待。

### 不同硬件参考配置

| 硬件规格 | 推荐关键参数 | 说明 |
| --- | --- | --- |
| **8 GB 显存笔记本 / 桌面独显**<br>（如 RTX 4060 / 4070 Laptop） | `preset="custom"`、`embeddingCodec="sq8-v1"`、`imageBatchSize=16–32`、`ocrBatchSize=8–16`、`decodeWorkers=6–8`、`videoFrameMode="keyframes"`、`videoMaxFrames=8`、`videoOcrMode="sampled"`、`videoTimeoutSeconds=180` | 内部 GPU 子批自动控制与 OOM 折半回退可稳控显存，避免 Windows WDDM 共享内存颠簸；远程 SMB 推荐 `decodeWorkers=8`、`checkpointInterval=5000`、`generateThumbnails=false` |
| **12–24 GB 显存独显** | `imageBatchSize=24–32`、`ocrBatchSize=16`、`videoMaxFrames=12–24`、`videoFrameMode="adaptive"` | 充裕显存可放宽批大小与抽帧密度 |
| **纯 CPU 环境** | `imageBatchSize=4`、`ocrBatchSize=4`、`videoFrameMode="keyframes"`、`videoOcrMode="off"` 或 `"sampled"` | 减少全帧解码与 OCR 压力 |

---

## 7. 常见问题排查

| 现象 | 处理方法 |
| --- | --- |
| 手机没有「局域网电脑全量 AI 升级」 | 安装了 Lite 版或低于 `0.4.0-rc.1` 的旧版；改用最新 Release 的 `fullRelease` APK |
| 电脑升级或外置库扫描后，手机语义搜不到图 | 检查 **设置 → 更多功能 → AI 插件管理 → 文本伴侣** 是否已安装匹配的 `text_package.zip`；若没有，按第 4 节在伴侣网页点 **下载文本伴侣包 (.zip)** 后通过 **本地导入模型包 (.zip)** 导入 |
| **离线 AI 模型** 列表为空 | 确认伴侣目录 `dist/model_packages/` 里有文件（或运行一次 `python scripts/export_pc_model_suite.py all`），再点 **保存并热重载模型** |
| 终端提示缺少 `onnxruntime` / `smbprotocol` | 在 `.venv` 中确认只安装了一种 ONNX Runtime；直连 `smb://` 需安装 `pip install -e "./pc_scanner[server,imaging,smb]"` |
| 地址填对但手机连不上电脑 | 确认伴侣窗口仍在运行、Windows 防火墙放行了专用网络、手机未接入隔离的访客 Wi-Fi；有线连接时填 `http://127.0.0.1:8765` |
| 视频没有文字稿，或少数损坏视频被跳过 | 确认模型页已加载语音槽位且同一终端内 `ffmpeg -version` 正常；已损坏/截断文件会自动记录在失败列表并跳过，其余视频不受影响 |
| 更换离线模型后发现新参数或标签没生效 | 修改后记得点 **保存并热重载模型**；手机端切换模型规则详见 [手机端与模型指南](ANDROID_GUIDE.md) 与 [模型包规范（中文）](MODEL_PACKAGE_SPEC.zh.md) |

---

## 附：从源码运行

开发者在仓库根目录（含 `LocalAlbum.py` 的目录）可直接从源码环境启动与导出全部 5 个高阶模型：

```bash
python3 -m venv .venv
source .venv/bin/activate          # Windows PowerShell：py -3 -m venv .venv && .\.venv\Scripts\Activate.ps1
python -m pip install -e "./pc_scanner[server,imaging,smb]"
python -m pip install onnxruntime    # NVIDIA 改为 onnxruntime-gpu；DirectML 改为 onnxruntime-directml
python -m pip install torch open_clip_torch transformers huggingface_hub

# 一条命令自动下载并打包全部 5 个电脑端高阶模型（含 ppocr）：
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all --hf-endpoint https://hf-mirror.com
python LocalAlbum.py
```

若仅需重新导出手机端文本伴侣包：`python scripts/export_pc_model_suite.py --out-dir dist/model_packages xlmr-clip --companion-only`。
