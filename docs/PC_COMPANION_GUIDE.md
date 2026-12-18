# LocalAlbum 电脑伴侣使用指南

[English](PC_COMPANION_GUIDE.en.md) · [手机端与模型指南](ANDROID_GUIDE.md) · [模型包规范](MODEL_PACKAGE_SPEC.zh.md)

电脑伴侣把照片和视频的 AI 识别放到你自己的电脑上跑。推理用本机的 ONNX Runtime（CPU、NVIDIA CUDA、Windows DirectML 或 Apple CoreML），不调用云端推理接口，也不在电脑上保存媒体文件。

**推荐手机客户端：Full `0.4.1`（versionCode 10）；最低兼容 Full `0.4.0-rc.1`（versionCode 8）。** 低于 `0.4.0-rc.1` 的 Full（含 0.3.x）以及任何版本的 Lite 都没有「局域网电脑全量 AI 升级」，不能连接这一版网页伴侣。

> 当前最新正式版是 **[v0.4.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.4.1)**。这个 Release 同时提供手机 Full 安装包、Lite 安装包和网页伴侣压缩包。下载对应文件即可，不需要克隆源代码。
>
> 请保持手机安装包与网页伴侣来自同一大版本 Release。从源码试跑的步骤在文末 [本地测试](#本地测试)。

网页控制台打开后是这样：

| 概览与进度 | 离线 AI 模型 | 识别参数 | 手机连接 |
| :--: | :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="概览与进度" width="240" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="离线 AI 模型" width="240" /> | <img src="../Renderings/Web%20Console%20Settings.jpg" alt="识别参数" width="240" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="手机连接" width="240" /> |

手机上对应的是：

| 外置存储与冷归档 | 局域网电脑全量 AI 升级 | 本机与外置相册 |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="外置存储与共享卷" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="局域网电脑全量 AI 升级" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="本机与外置相册" width="240" /> |

---

## 正式版怎么拿到

打开**这一版**的 Release 页面（不是更早版本的页面），下载：

| 文件 | 装在哪里 |
| --- | --- |
| 文件名带 `fullRelease`、版本不低于 `0.4.1`（兼容 `0.4.0-rc.1`）的 APK | 手机 |
| 网页伴侣压缩包（`LocalAlbum-companion-v0.4.1.zip`） | 电脑。解压后能看到 `LocalAlbum.py`，以及 `dist/model_packages/` 里本次附带的离线模型 |

两份文件来自同一次发布，版本才对得上。带 `lite` 的 APK 不能连接电脑。

### 模型包从哪里拿

| 类别 | 获取来源 | 说明 |
| --- | --- | --- |
| **伴侣基础离线模型** | 随 `LocalAlbum-companion-v0.4.1.zip` 自带 | 解压后的 `dist/model_packages/` 里即包含可用模型 |
| **电脑端完整高阶模型套装** | 先将 [v0.3.0 Release 的 ppocr-v6det-v5rec.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip) 放入 `dist/model_packages/`，再用 `scripts/export_pc_model_suite.py` 下载打包 | 详见文末 [本地测试](#本地测试)（访问 Hugging Face 较慢可加 `--hf-endpoint https://hf-mirror.com`） |
| **手机端可选扩展 `.zip` 包** | 前往 **[v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.3.0)** 下载 | 仅用于在手机端本地切换端侧模型，详见 [手机端与模型指南](ANDROID_GUIDE.md) |
| **文本伴侣包**（`text_package.zip`） | 电脑升级自动下发，或外置库 `.localalbum/models/<spaceId>/text_package.zip` 手动导入 | **使用电脑端语义升级后，手机语义搜索必须配备该包**（详见下方第 4 步） |

电脑还需要 Python 3.10 或更高，用来运行解压后的伴侣。不需要安装 Git。视频转写需要 `ffmpeg`；只用照片可以先不装。USB 连接需要 `adb`；用 Wi-Fi 可以先不装。手机和电脑要在同一个 Wi-Fi，或用一根数据线。会把设备互相隔离的访客网络连不上。

---

## 第 1 步：安装手机

1. 从这一版 Release 下载 Full APK（推荐 `0.4.1`，最低兼容 `0.4.0-rc.1`），在手机上打开并安装。系统若询问未知来源，允许这一次。装好后在系统设置里确认版本。
2. 打开 LocalAlbum，允许「照片和视频」（Android 13+）或「所有文件访问」（Android 10–12）。
3. 进入 **设置 → 扫描文件夹根目录**，点 `+ DCIM` 或 `+ Pictures`，等照片页出现缩略图。
4. 建议打开同一页上的 **仅由电脑执行 AI 识别**。之后手机只入库和生成缩略图，识别留给电脑。

电脑还没启动之前，不必点升级。

---

## 第 2 步：在电脑上启动网页伴侣

1. 从同一个 Release 下载网页伴侣压缩包，解压到一个固定目录，例如「文档」里的 `LocalAlbum`。以后每次都用这个目录。
2. 安装 [Python 3.10+](https://www.python.org/downloads/)。Windows 安装器勾选 **Add python.exe to PATH**。装完后新开一个终端：

   ```powershell
   py -3 --version
   ```

   macOS / Linux 用 `python3 --version`。版本号应是 3.10 或更高。

3. 进入解压后的目录（这个目录里有 `LocalAlbum.py`），建立虚拟环境并安装伴侣。Windows PowerShell：

   ```powershell
   py -3 -m venv .venv
   .\.venv\Scripts\Activate.ps1
   python -m pip install -e "./pc_scanner[server,imaging]"
   # 若需让电脑伴侣直接远程挂载路由器 / NAS 的 SMB 共享，请加上 smb：
   # python -m pip install -e "./pc_scanner[server,imaging,smb]"
   ```

   若激活被拦住，先执行 `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned`，再激活一次。

   macOS 和 Linux：

   ```bash
   python3 -m venv .venv
   source .venv/bin/activate
   python -m pip install -e "./pc_scanner[server,imaging]"
   # 若需让电脑伴侣直接远程挂载路由器 / NAS 的 SMB 共享，请加上 smb：
   # python -m pip install -e "./pc_scanner[server,imaging,smb]"
   ```

4. 提示符出现 `(.venv)` 后，**只装一个** ONNX Runtime：

   | 电脑 | 命令 |
   | --- | --- |
   | NVIDIA 显卡 | `python -m pip install onnxruntime-gpu` |
   | 只有 CPU | `python -m pip install onnxruntime` |
   | Windows 核显或 AMD，使用 DirectML | `python -m pip install onnxruntime-directml` |

5. 启动（也可直接双击 `scripts/start_companion.bat` 或运行对应启动脚本，自动激活 `.venv` 并配置 CUDA / `ffmpeg` 路径）：

   ```bash
   python LocalAlbum.py
   # 或使用一键启动脚本：
   # Windows PowerShell: .\scripts\start_companion.ps1（或直接双击 scripts\start_companion.bat）
   # Linux / macOS:      ./scripts/start_companion.sh
   ```

终端会打印本机地址 `http://127.0.0.1:8765`、局域网地址和推理设备，并打开浏览器。然后确认：

- 「推理设备」是 CUDA、DirectML、Apple MPS 或 CPU。若提示未安装 onnxruntime，回到上一步，在这个 `.venv` 里安装，再启动。
- 左侧 **离线 AI 模型** 里能看到压缩包里的模型。这一页是空的，先确认解压后的 `dist/model_packages/` 里有文件，并重新从同一个 Release 下载。更大的电脑端模型可以用包内的 `scripts/export_pc_model_suite.py` 导出。
- 端口被占用时，终端会写明新端口。手机上填这个端口。

这个窗口要一直开着。关掉浏览器不会停止服务；需要停机时，可点击网页控制台右上角的 **关闭服务**，或在该终端按 **Ctrl+C**。

可选参数：`--device auto|cpu|cuda|directml|mps`、`--port`、`--model-dir`、`--no-browser`。

---

## 第 3 步：让手机找到这台电脑

### 同一个 Wi-Fi

1. 手机和电脑连接同一个路由器。
2. 浏览器打开 **手机连接**，在 **Wi-Fi 局域网连接** 里点 **一键复制**。
3. Windows 防火墙若询问，允许 Python 访问**专用网络**。

### USB 数据线

第一次传输文本包大约 780 MB 或更大，有线更稳。

1. 手机 **设置 → 关于手机**，连续点「版本号」打开开发者选项，再打开 **USB 调试**，数据线插上后允许这台电脑。
2. 安装 Android Platform-Tools，使终端里的 `adb devices` 能看到一台 `device`。Windows 可用 `winget install Google.PlatformTools`，macOS 用 `brew install android-platform-tools`，Debian/Ubuntu 用 `sudo apt install adb`。
3. 回到网页 **手机连接**，点 **刷新设备**，再点 **一键开启 USB 转发**。
4. 手机里填页面上的 `http://127.0.0.1:8765`（端口以页面为准），不填电脑的局域网 IP。

手机和电脑都在 Tailscale、Headscale 或 WireGuard 里时，可以填电脑的隧道地址，例如 `http://100.x.x.x:8765`。公网域名和公网 IP 会被拒绝。

---

## 第 4 步：开始第一次识别

1. 手机打开 **设置 → 局域网电脑全量 AI 升级**。
2. 把上一步的地址粘贴到 **电脑伴侣服务地址**。
3. 点 **LAN 全量升级**。

第一次会先下载 `text_package.zip`（大约 780 MB 或更大）并保存在手机上。同一套语义模型之后会跳过这次下载。

进度在手机这张卡片上，也在电脑 **概览与进度** 里。右上角可切到 **手机远程**；没有本地扫描时，**自动** 也会显示这次升级。

### 重要：电脑升级的语义搜索必须使用文本伴侣包（`text_package.zip`）

- **为什么必须安装**：电脑端运行的语义模型（例如 `xlm-roberta-large-vit-h-14`）与手机自带默认模型属于不同的向量空间，向量互不通用。**手机端必须安装同一语义模型对应的文本伴侣包（`text_package.zip`）**，才能把你输入的搜索词编码到电脑向量空间里，检索电脑升级过的照片和视频；缺少匹配的文本伴侣包时，电脑产生的语义向量无法在手机上被自然语言搜出。
- **两种获取方式**：
  1. **局域网 / USB 升级自动下发**：在手机点击 **LAN 全量升级** 时自动从电脑下载并缓存 `text_package.zip`（约 780 MB 或更大，建议首次走 USB 或 5 GHz Wi-Fi）；同一语义模型之后升级会直接跳过下载。
  2. **手动离线导入**（适用于仅挂载电脑扫好的外置盘 / NAS、换机，或清理过应用数据）：将外置盘 `.localalbum/models/<spaceId>/text_package.zip`（若磁盘文件系统不支持冒号，目录名为将 `:` 替换为 `_` 的路径）或电脑端生成的 `text_package.zip` 拷贝到手机，打开 **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** 直接选择该 `.zip` 导入（无需解压）。
- **管理与离线可用性**：导入后可在 **AI 插件管理 → AI 模型列表 → 文本伴侣** 中查看向量维度、占用体积或删除。只要手机上保留了对应的文本伴侣包，后续即使关闭电脑或断网，手机依然可以直接对已完成电脑升级的照片和视频做自然语言语义搜图；若清空应用数据或卸载重装，需重新同步或导入一次。

完成后，手机可以按文字、场景或自然语言搜索。新照片、人物和视频转写，要在电脑服务运行时再升级一次。

可以打开 **家庭 Wi-Fi 且充电时自动升级**，以后在家充电会自己开始。

视频要有文字稿时，另外安装 `ffmpeg` 并新开终端，确认 `ffmpeg -version` 有输出。Windows 可用 `winget install Gyan.FFmpeg`。

---

## 以后每次使用

网页伴侣的目录留着，不用重新下载。

```bash
cd 解压后的目录
./scripts/start_companion.sh        # Linux / macOS；Windows 可直接双击 scripts\start_companion.bat
```

如果手动激活环境运行：

```bash
source .venv/bin/activate          # Windows PowerShell：.\.venv\Scripts\Activate.ps1
python LocalAlbum.py
```

然后在手机上再点 **LAN 全量升级**，或等充电时自动升级。

---

## 可选：移动硬盘或 NAS

只帮手机本机照片做识别时，**便携库目录** 留空。

1. 硬盘插在电脑上，或直接通过伴侣内置 SMB 支持挂载路由器 / NAS：
2. 控制台打开 **便携库目录**，可点 **浏览…** 选定本地/已挂载路径后点 **添加库**；也可点 **连接 SMB 共享…** 填入路由器/NAS 地址（如 `smb://192.168.8.1/Renyxin7`，支持浏览全盘并挑选子目录，需安装 `pc_scanner[smb]` 依赖）。
3. 回到 **概览与进度**，点 **全量扫描**。以后新增文件用 **增量扫描**；若更换了部分模型或修复规则（如补充视频 ASR、更新场景/OCR），可用 **阶段升级**，程序仅补跑受影响阶段并复用未变动表的快照分片，无需全量重跑。
4. 扫完后，该目录下会有只读的 `.localalbum/`（其中包含对应语义模型空间的 `.localalbum/models/<spaceId>/text_package.zip`）。
5. 手机 **设置 → 外置存储与共享卷**，点 **探测并挂载外置库 / NAS**。

> **外置库语义搜索提醒**：挂载 USB / SMB 外置库时**不会自动导入** `.localalbum/models/<spaceId>/text_package.zip`。要在手机上对电脑扫描过的外置库使用语义搜图，请确认手机 **设置 → 更多功能 → AI 插件管理 → AI 模型列表 → 文本伴侣** 中已存在对应模型的文本伴侣包；如果没有，可将该 `.zip` 拷到手机并用 **本地导入模型包 (.zip)** 手动导入，或用同一电脑模型的伴侣执行一次 **LAN 全量升级** 自动同步。
6. 照片页可在 **全部来源 / 仅本机 / 仅外置** 之间切换。拔掉后外置内容隐藏，接回后恢复。
7. **迁移本机照片到外置卷（冷归档）**，或照片页长按后点 **归档**，把原图挪到外置盘，标签、人脸和语义向量留在索引里。

手机上改过的人物名字，用电脑上的 **压缩快照** 合并回去。

**离线 AI 模型** 里更换模型后，点 **保存并热重载模型**。**忽略规则** 默认跟随手机，并跳过含 `.nomedia` 的目录。模型包字段见 [模型包规范（中文）](MODEL_PACKAGE_SPEC.zh.md)，手机本机导入模型包与性能偏好说明见 [手机端使用与模型导入指南](ANDROID_GUIDE.md)。

---

## 识别参数与性能调优

控制台左侧 **识别参数** 提供 **4 个档位** 和 **4 组折叠自定义项**（共 36 项可调参数），修改保存后对下一次本地扫描与手机升级生效：

- **性能与画质档位**：
  - **极速模式**：仅 I 帧快抽（`-skip_frame:v nokey`）、关闭视频 OCR、并发线程拉满，适合先快速建立可搜索引。
  - **均衡模式（推荐）**：10 秒以上视频自动切入 I 帧快抽、代表帧采样 OCR（最多 4 帧）、每 500 条保存检查点。
  - **深度精扫**：等距覆盖最多 24 帧、全关键帧 OCR、更细检查点间隔。
  - **自定义**：手动微调任意展开项后自动切入，按硬件能力做精细平衡。
- **向量存储格式（`sq8-v1`）**：默认启用 8-bit 标量量化（SQ8），索引体积与手机内存占用比原始 `float32-le` 减少约 **75%**，导入手机端无需二次转码；`float32-le` 仅建议用于精度对比排查。
- **4 组可展开高级参数**：
  1. **线程并发与视频抽帧**：解码/缩略图/视频预取并发、抽帧模式（`adaptive`/`keyframes`/`interval`）、等距间隔与场景敏感度阈值、视频 OCR 模式、`ffmpeg` 硬件解码与单视频超时。
  2. **识别精度与数量阈值**：人脸置信度/单图上限/视频人脸聚类去重阈值、WD-Tagger 通用与角色阈值/最大标签数/Rating 开关、OCR 检测边长/最低置信度/最大文本框数、Silero VAD 概率阈值与最短语音片段。
  3. **缩略图与快照存储**：是否生成 WebP 缩略图、网格/预览/人脸头像 WebP 质量、缩略图 `fsync` 开关、检查点落盘间隔（`0` 为关闭）、保留历史快照代次与分片体积上限。
  4. **内存与解码缓存上限**：批解码 RGB 内存软上限（`rgbCacheMaxMb`）与超大图预解码长边上限（`decodeMaxDim`）。

### 断点续跑与优雅暂停

扫描超大媒体库时，默认每处理 `500` 条（`checkpointInterval`）自动发布一次增量快照。需要中途停下时，点概览页的 **暂停并保存进度**，程序会等待当前微批处理及缩略图写盘完成后原子发布断点快照；下次点击 **增量扫描** 会自动跳过已完成的照片和视频，直接从断点继续。

> **架构优化提示**：当前伴侣会自动将量化版语音模型（如 `SenseVoice-Small` `model.int8.onnx`）卸载至 CPU 后台线程与视频抽帧并行重叠执行，大幅释放显卡显存；多个视频会合批送入 GPU 视觉阶段并复用解码帧缓存。

### 不同硬件的推荐配置

| 硬件规格 | 推荐关键参数 | 说明 |
| --- | --- | --- |
| **8 GB 显存笔记本 / 桌面独显**<br>（如 RTX 4060 / 4070 Laptop） | `preset="custom"`、`embeddingCodec="sq8-v1"`、`imageBatchSize=16`、`ocrBatchSize=8`、`decodeWorkers=6`、`thumbWorkers=6`、`videoPrefetchWorkers=6`、`videoFrameMode="keyframes"`、`videoMaxFrames=8`、`videoOcrMode="sampled"`、`videoTimeoutSeconds=180`、`rgbCacheMaxMb=1024` | 内部子批上限与 16/8 批大小可稳控显存在 6.2–6.8 GB，避免 Windows WDDM 共享内存颠簸 |
| **12–24 GB 显存独显** | `imageBatchSize=24–32`、`ocrBatchSize=16`、`videoMaxFrames=12–24`、`videoFrameMode="adaptive"` | 充裕显存可放宽批大小与抽帧密度 |
| **纯 CPU 环境** | `imageBatchSize=4`、`ocrBatchSize=4`、`videoFrameMode="keyframes"`、`videoOcrMode="off"` 或 `"sampled"` | 减少大帧率全解码与 OCR 压力 |

---

## 做不下去时

| 现象 | 处理 |
| --- | --- |
| Release 上找不到网页伴侣 | 打开最新正式版 [v0.4.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.4.1)，不要看 `0.3.x` 旧版本 |
| 手机没有「局域网电脑全量 AI 升级」 | 客户端低于 Full `0.4.0-rc.1`，或装成了 Lite。改装同一 Release 里带 `fullRelease` 的包 |
| **离线 AI 模型** 是空的 | 确认 `dist/model_packages/` 有模型文件。没有就重新下载同一个 Release 的压缩包 |
| 终端写「未安装 onnxruntime」 | 在解压目录的 `.venv` 里只安装一种 ONNX Runtime，然后重新启动 |
| 地址被拒绝 | 只能填 `127.0.0.1`、`.local` / `.lan`、局域网地址，或 `100.64.0.0/10` 私网。不能填公网地址 |
| 地址对，但连不上 | 确认 `python LocalAlbum.py` 仍在运行，防火墙允许专用网络，手机不在隔离的访客网络，端口与终端一致 |
| USB 转发提示没有 adb | 安装 Platform-Tools，新开终端执行 `adb devices`，并在手机上允许 USB 调试 |
| 视频没有文字稿 | 模型页里要有语音槽位，且同一个终端里 `ffmpeg -version` 能运行 |
| 8 GB 显卡扫描视频偶发极慢 | 在 **识别参数** 将 `imageBatchSize` 设为 `16`、`ocrBatchSize` 设为 `8`，视频抽帧选 `keyframes`，并启用 `sq8-v1` 防止显存溢出到主机内存 |
| 日志中提示少数视频跳过 | 程序已自动兼容 `ycgco` 非标色彩空间并容忍局部损坏音轨；仅当文件本身截断损坏（如 `moov atom not found`）时才会在失败列表记录并跳过，不影响其余扫描 |
| 第一次升级很慢 | 文本包大约 780 MB 或更大。第一次用 USB 或 5 GHz Wi-Fi，下完会留在手机上 |
| 电脑升级或外置库扫描完成，但手机语义搜索不到结果 | 电脑语义模型与手机内置空间不同，**必须使用匹配的文本伴侣包**。打开 **设置 → 更多功能 → AI 插件管理 → 文本伴侣** 检查是否已存在对应模型；若缺失（例如首次挂载电脑扫描的外置盘 / NAS，或清除了应用数据），请将 `.localalbum/models/<spaceId>/text_package.zip` 通过 **本地导入模型包 (.zip)** 手动导入，或连接一次 **LAN 全量升级** 自动下发 |

---

## 本地测试

这一节给从源码试跑的人。普通用户请直接下载上方正式版 Release 中的压缩包，无需克隆仓库。

在仓库根目录（能看到 `LocalAlbum.py` 的那一层）：

```bash
python3 -m venv .venv
source .venv/bin/activate          # Windows：py -3 -m venv .venv，然后 .\.venv\Scripts\Activate.ps1
python -m pip install -e "./pc_scanner[server,imaging]"
python -m pip install onnxruntime    # NVIDIA 改为 onnxruntime-gpu；DirectML 改为 onnxruntime-directml
python -m pip install torch open_clip_torch transformers huggingface_hub
```

导出四个模型前，先放上 OCR 包。它不由导出脚本生成，目前附在 [v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip)，大约 21 MB：

```bash
mkdir -p dist/model_packages
curl -fL -o dist/model_packages/ppocr-v6det-v5rec.zip \
  https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all
```

访问 Hugging Face 较慢时可追加 `--hf-endpoint https://hf-mirror.com`；如果仅需单独重新导出手机端使用的文本伴侣包，可执行 `python scripts/export_pc_model_suite.py --out-dir dist/model_packages xlmr-clip --companion-only`。

Hugging Face 不好打开时，给导出命令加上 `--hf-endpoint https://hf-mirror.com`。Windows PowerShell 下载时用 `curl.exe`。四个模型都打印 `[OK] Wrote model package` 后再执行 `python LocalAlbum.py`。语义模型可能超过 2 GB，那时会写成带 `manifest.json` 的目录，控制台可以加载。请预留大约 20 GB 磁盘。导出失败时先不要在手机上点升级。

手机端在发布前用当前源码编出的 Full 包，或你自己安装的测试包。不要拿已发布的旧 APK 来对这套本地伴侣。连上之后的操作与上面第 3、4 步相同。
