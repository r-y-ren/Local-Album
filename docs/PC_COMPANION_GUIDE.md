# LocalAlbum 电脑伴侣与远程 AI 升级使用指南

LocalAlbum 电脑伴侣控制台（`LocalAlbum PC Companion`）用于在局域网 / USB / 私有组网环境下，把**本机与外置存储的 AI 识别算力卸载到电脑本地离线 ONNX Runtime（CPU / CUDA / DirectML / MPS）**，全程**不依赖任何云端接口、不留存用户个人媒体文件**。

> 适用范围：**仅 Full 版**支持接入电脑伴侣远程 AI 升级与自然语言文本伴侣包（`text_package.zip`）；Lite 版专注轻量媒体浏览与索引，不含语义/人脸/OCR 批量增强。

---

## 一、界面总览（一目了然）

### 电脑网页控制台（`python LocalAlbum.py` 启动后访问 `http://127.0.0.1:8765`）

| 概览与统一进度 | 离线 AI 模型热管理 | 手机连接（Wi-Fi / USB） |
| :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="概览与进度" width="320" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="离线 AI 模型" width="320" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="手机连接" width="320" /> |

### 手机端对应入口（Android Full 版 →「设置」与「照片 / 相册」）

| 外置存储 / NAS 与冷归档 | 局域网电脑全量 AI 升级 | 本机 + 外置统一浏览 |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="外置存储与共享卷" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="局域网电脑全量 AI 升级" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="本机与外置相册" width="240" /> |

---

## 二、网页伴侣端使用步骤（PC 端）

### 第 1 步：安装电脑端运行环境

- **Python 3.10+**
- 安装控制台与图像依赖：
  ```bash
  pip install -e "./pc_scanner[server,imaging]"
  ```
- 安装 ONNX Runtime 推理后端（按硬件二选一）：
  - **NVIDIA 显卡（推荐 CUDA）**：`pip install onnxruntime-gpu pillow numpy`（启动时会自动调用 `ort.preload_dlls()` 查找 pip 安装的 CUDA 12 / cuDNN 9 动态库）
  - **CPU / Windows DirectML**：`pip install onnxruntime pillow numpy`（或 `onnxruntime-directml`）
- **视频分析提示**：如需处理视频关键帧与语音转写（ASR），请确保系统 `PATH` 中已安装 `ffmpeg`。

### 第 2 步：一键准备 5 槽位离线 ONNX 模型

伴侣默认读取仓库根目录的 `dist/model_packages/`（也可在网页里改为任意文件夹）。首次使用执行：

```bash
# 从 Hugging Face 下载并导出 4 套新模型（国内网络可追加 --hf-endpoint https://hf-mirror.com）
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all
```

然后将已有 OCR 模型包 `ppocr-v6det-v5rec.zip` 也放入 `dist/model_packages/` 即可凑齐完整 5 槽位：

| 槽位 | 默认模型 | 作用说明 |
| --- | --- | --- |
| `core:semantic` | `xlm-roberta-large-vit-h-14` | 中/英/日 **无损词表裁剪** 语义搜索（`fp16` 导出），自动生成手机端 `text_package.zip` |
| `core:scene` | `wd-eva02-large-tagger-v3` | 真人 / 动画多标签识别，支持可选本地静态 `en,zh` 标签对照 CSV 写入中文检索索引 |
| `core:face` | `antelopev2` / `insightface-buffalo-l` | 512 维人脸检测与特征提取，兼容手机端聚类与人物命名 |
| `core:ocr` | `ppocr-v6det-v5rec` | 中英文文字检测与 OCR 全文索引 |
| `video:asr` | `SenseVoice-Small` + `Silero VAD` | 视频静音切片 + 中/英/日/韩/粤语音转写，写入视频时间轴 |

> 模型格式校验规范见 [模型包规范（MODEL_PACKAGE_SPEC.md）](MODEL_PACKAGE_SPEC.md)。

### 第 3 步：一行命令启动控制台

```bash
python LocalAlbum.py
```

启动成功后终端会输出本机地址 `http://127.0.0.1:8765`、局域网地址 `http://<IP>:8765` 及检测到的 GPU/CPU 状态，并自动在默认浏览器中打开控制台。常用参数（均可选）：

| 参数 | 说明 |
| --- | --- |
| `--device auto\|cpu\|cuda\|directml\|mps` | 指定推理设备（默认 `auto`，优先 CUDA / DirectML / MPS） |
| `--port 8765` | 指定端口（默认 `8765`，端口被占用且未手动指定时自动顺延） |
| `--model-dir <目录>` | 指定离线模型包目录 |
| `--tag-translations <csv>` | 指定可选本地静态 `en,zh` 标签翻译 CSV |
| `--no-browser` | 仅在后台启动，不弹出浏览器窗口（适合 SSH / WSL2 无头场景） |

### 第 4 步：网页端 5 个页面怎么用

1. **概览与进度**：
   - 右上方可一键复制局域网 LAN 地址；顶部 4 张状态卡实时显示已加载模型数、便携库数、手机已处理数量和同步状态。
   - **主进度卡片**右上角可切换 **「自动」**（默认，无本地扫描时自动展示手机远程升级进度）、**「便携库」**、**「手机远程」**，实时显示进度条、`%`、图片/视频完成度、伴侣包下载 MB 数、各推理阶段耗时卡片与脱敏日志。
   - 切到其他菜单时，侧边栏左下角仅在有任务进行时弹出同步进度条，任务空闲时自动隐藏。
2. **便携库目录**：
   - 如果你有移动硬盘或挂载到电脑的 NAS SMB 共享目录，点 **「浏览…」** 选择目录并执行 **增量扫描** / **全量扫描** / **阶段升级** / **压缩快照**（合并手机上的人物重命名、相册修改等 `deltas/*.ndjson`）。
   - 如果**只用电脑帮手机本机照片做 AI 识别**，这一页**不需要添加任何目录**。
3. **离线 AI 模型**：
   - 按槽位启用或更换本地模型包、切换计算设备或选择 `en,zh` 标签 CSV，点击 **「保存配置并热重载」** 立即生效，无需重启服务。
4. **忽略规则**：
   - 默认开启 **「跟随手机端忽略规则」** 与 **「跳过含 `.nomedia` 文件的目录」**；手机一发起请求就会同步手机端设置，也可手动追加正则或恢复默认。
5. **手机连接（3 种连通方式）**：
   - **方式 A · 同局域网 Wi-Fi（日常无线推荐）**：手机和电脑连在同一台路由器，复制左侧 **「Wi-Fi 局域网连接」** 中的地址填入手机即可。
   - **方式 B · USB 有线直连（最快）**：插上数据线并打开手机 USB 调试后，点右侧 **「刷新设备」→「开启 USB 转发」**，手机端直接填 `http://127.0.0.1:8765`（推荐首次同步约 `780+ MB` 文本伴侣包时使用）。
   - **方式 C · 异地私有组网（可选进阶）**：手机与电脑同处 Tailscale / Headscale（`100.64.0.0/10`）或 WireGuard 等私网隧道时，手机同样可直接填写电脑的隧道内网 IP 远程升级；客户端会主动拒绝公网域名与公网 IP。

> Windows + WSL2 提示：如果伴侣跑在 WSL2 中，需在 Windows 管理员 PowerShell 配置一次 `netsh interface portproxy` 把宿主 `8765` 转发到 WSL2 的虚拟网卡 IP，并放行入站防火墙 `TCP 8765`。

---

## 三、手机端使用步骤（Android Full 版）

### 1. 本机相册交由电脑 AI 识别

1. 打开手机 App 进入 **「设置」** Tab：
   - **（推荐省电设置）** 划到 **「扫描文件夹根目录」**，开启 **「仅由电脑执行 AI 识别」**：以后手机扫描本机文件夹只做快速入库与生成缩略图，重度 AI 分析留给电脑处理。
2. 划到 **「外置存储与共享卷」** 下方的 **「局域网电脑全量 AI 升级」** 卡片：
   - 在 **「电脑伴侣服务地址」** 粘贴上一步拿到的地址（例如 `http://192.168.8.100:8765` 或 USB 转发后的 `http://127.0.0.1:8765`）。
   - 按需开启 **「家庭 Wi-Fi 且充电时自动升级」**。
   - 点击 **「LAN 全量升级」**。
3. **进度查看与随时取消**：
   - 升级开始后，卡片内会显示 `已处理 X / Y 项`、`%`、线性进度条及 **「取消」** 按钮（包括下载 `text_package.zip` 字节进度与图片/视频分批推理进度）。
   - 切到「照片 / 搜索 / 相册」主界面时，屏幕底部也会显示同步的悬浮进度条（点击「取消」可中止；进入多选模式或关闭进度显示开关时自动隐藏）。

### 2. 文本伴侣包（`text_package.zip`）缓存说明

- 电脑端使用新的语义模型时，手机首次连接会从 `/api/lan/v1/models/<spaceId>/text_package.zip` 下载对应的纯文本编码器并在本地校验注册到 `files/models/<spaceId>/`，让手机脱离电脑后仍可直接自然语言搜图。
- **已存在时不会重下**：每次升级都会先检查 `registry.hasSpace(spaceId)`；命中缓存后会直接提示「手机端已存在伴侣包，跳过下载」。只有当你在电脑端切换为另一个语义模型时才会重新拉取一次。

### 3. 外置存储 / NAS 便携库挂载与冷归档

1. 电脑端对 USB 移动硬盘或 NAS 目录跑完一次扫描后，目录根目录会写入只读 `.localalbum/` 索引。
2. 在手机 **「设置 → 外置存储与共享卷」**：
   - 点 **「探测并挂载外置库 / NAS」**，选择 **USB** 或 **SMB** 挂载该卷。挂载后可在「照片」或「相册」顶部切换 `全部来源 / 仅本机 / 仅外置` 统一浏览和搜索，拔出自动隐藏离线内容、插回即刻恢复。
   - 点 **「迁移本机照片到外置卷（冷归档）」**（或在「照片」页长按多选点底栏「归档」），可以把本机占空间的原图迁移到外置盘/NAS，并无损保留 AI 标签、人脸和语义向量。

---

## 四、常见问题

1. **更换语义模型后首次下载伴侣包比较慢怎么办？**
   - `xlm-roberta-large-vit-h-14` 无损词表裁剪后的 `text_package.zip` 约 `780+ MB`；如当前通过远程私网中继较慢，建议首次连接同路由器 5GHz Wi-Fi 或用 USB 数据线（`127.0.0.1:8765`）下载注册一次，落盘缓存后以后不再下载。
2. **填入地址后报错或提示拒绝连接？**
   - 出于媒体隐私保护，手机端 [LanMediaUpgradeClient.kt](../app/src/full/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClient.kt) 只允许访问本机回环、`.local`/`.lan`、RFC1918 私网、Tailscale/CGNAT 私网（`100.64.0.0/10`）与私有 IPv6，不支持公网域名/IP；同时请确保手机未开启拦截私网流量的代理且处于未计费 Wi-Fi 下。
3. **视频没有识别出语音字幕（ASR）？**
   - 请确认电脑端 **「离线 AI 模型」** 页面 `video:asr` 已加载（如 `sensevoice-small-vad`），且终端环境中可执行 `ffmpeg`。
