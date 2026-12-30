# LocalAlbum PC Companion Guide

[中文](PC_COMPANION_GUIDE.md) · [Android & models guide](ANDROID_GUIDE.en.md) · [Model package spec](MODEL_PACKAGE_SPEC.md)

The companion runs photo and video AI on your own computer using local ONNX Runtime (CPU, NVIDIA CUDA, Windows DirectML, or Apple CoreML). Inference is 100% offline with zero cloud API calls and zero media retention on the PC.

**Phone client requirement**: **Full `0.5.1` (`versionCode = 12`)** recommended; minimum compatible client is Full `0.4.0-rc.1` (`versionCode = 8`). Earlier Full builds (`0.3.x`) and all Lite builds lack the LAN AI upgrade flow and cannot connect.

> Latest stable release: **[v0.5.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)** (ships both the phone APKs and the PC companion archive — end users do not need to clone the repo). For running from source, see [Appendix: Run from source](#appendix-run-from-source).

| Dashboard & progress | Offline models | Recognition settings | Phone connection |
| :--: | :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="Dashboard and progress" width="240" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="Offline model slots" width="240" /> | <img src="../Renderings/Web%20Console%20Settings.jpg" alt="Recognition settings" width="240" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="Wi-Fi and USB connection" width="240" /> |

| Portable storage & cold archive | LAN full AI upgrade | Local & portable albums |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="Portable storage and shared volumes" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="LAN companion upgrade" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="Local and portable albums" width="240" /> |

---

## 1. Download & Choose a PC Model Setup

Download just these two assets from **[v0.5.1 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.1)**:

| File | Where to install | Notes |
| --- | --- | --- |
| APK containing `fullRelease` | Phone | Full edition (`liteRelease` cannot connect to the companion) |
| `LocalAlbum-companion-v0.5.1.zip` | Computer | Unpack to get `LocalAlbum.py` and ready-to-run starter models inside `dist/model_packages/` |
| [xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip) | Phone (standalone download for Option B) | Standalone text companion package (~783 MiB, with `nfkcNormalize`) when using the high-tier `xlm-roberta-large-vit-h-14` PC model offline or on portable volumes |

### Choose a PC model setup (3 options)

| Option | How to prepare | Requires PyTorch? | What you get |
| --- | --- | :---: | --- |
| **Option A: Out-of-the-box default (fastest start)** | Just unpack `LocalAlbum-companion-v0.5.1.zip` and run | No | Bundled `dist/model_packages/` already includes starter `semantic`, `scene`, `face`, and `ocr` packs |
| **Option B: Hugging Face pre-packaged Model Hub (recommended for upgrades)** | Download `.zip` files from **[`renyxin/LocalAlbum-Models` (`pc/`)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc)** ([HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc)) into `dist/model_packages/` (browser or `scripts/model_hub.py`) | **No** | **12 pre-packaged** expanded PC models across all 5 slots (RAM++, Whisper Large-v3-Turbo, MetaCLIP 2, SigLIP 2, FG-CLIP 2, Chinese-CLIP, PP-OCRv5 Server, Paraformer, FireRedASR2, etc.) |
| **Option C: Classic high-tier 5-model suite export** | Run inside the unpacked folder:<br>`python scripts/export_pc_model_suite.py all` | Yes | Downloads & packages `xlm-roberta-large-vit-h-14`, `wd-eva02-large-tagger-v3`, `antelopev2`, `sensevoice-small-vad`, and `ppocr-v6det-v5rec` |

- If Hugging Face is slow, append `--hf-endpoint https://hf-mirror.com` to the exporter or `--hf-mirror` to `scripts/model_hub.py`.
- All 18 phone-only `.zip` packs are listed in the [Android & models guide](ANDROID_GUIDE.en.md); text companion packs (`xlm-roberta-large-vit-h-14` direct link and 4 HF `companion_text/` packs) are covered in Section 4 below.

### Expanded Offline Model Packages (Hugging Face Model Hub · All 12 `pc/` Packs)

**Two download methods (keep every `.zip` unextracted and place it in `dist/model_packages/`):**

- **Browser direct download (no Python / PyTorch needed)**: Open [`pc/` (HF)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc) or [`pc/` (HF-Mirror)](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc) → pick a slot folder (`semantic` / `scene` / `ocr` / `asr`) → save `.zip` into `dist/model_packages/`.
- **CLI download (auto-verifies SHA-256)**:
  ```bash
  python3 scripts/model_hub.py list --platform pc --hf-mirror
  python3 scripts/model_hub.py download whisper-large-v3-turbo-vad ram-plus-swin-large --out-dir dist/model_packages --hf-mirror
  ```

After downloading, open **离线 AI 模型** in the Web Console and click **保存并热重载模型** to load the new packages (on Windows, use `python` if `python3` is not mapped).

| Slot | Model ID | HF Path (`renyxin/LocalAlbum-Models`) | Size | Paired Text Companion (`companion_text/`) | Architecture Family / Notes | Upstream License |
| --- | --- | --- | ---: | --- | --- | --- |
| `semantic` | `mobileclip2-s4` | `pc/semantic/mobileclip2-s4.zip` | 789.6 MB | — (export via companion) | `clip_dual_encoder_onnx`: fast high-accuracy English semantic encoder | Apple AMLR |
| `semantic` | `cn-clip-vit-l14-336` | `pc/semantic/cn-clip-vit-l14-336.zip` | 719.9 MB | `cn-clip-vit-l14-336-text` | `clip_dual_encoder_onnx`: native Chinese semantic flagship | MIT |
| `semantic` | `siglip2-so400m-384` | `pc/semantic/siglip2-so400m-384.zip` | 1975.3 MB | `siglip2-so400m-384-text` | `clip_dual_encoder_onnx`: flagship multilingual daily search | Apache-2.0 |
| `semantic` | `fg-clip2-so400m` | `pc/semantic/fg-clip2-so400m.zip` | 1666.1 MB | `fg-clip2-so400m-text` | `clip_dual_encoder_onnx`: fine-grained bilingual long-text search | Apache-2.0 |
| `semantic` | `metaclip2-worldwide-huge-378` | `pc/semantic/metaclip2-worldwide-huge-378.zip` | 2005.0 MB | `metaclip2-worldwide-huge-378-text` | `clip_dual_encoder_onnx`: flagship multilingual low-filter (pruned XLM-V companion) | Apache-2.0 |
| `scene` | `wd-swinv2-tagger-v3` | `pc/scene/wd-swinv2-tagger-v3.zip` | 351.5 MB | — | `multilabel_tagger_onnx`: high-quality anime/illustration tagger | Apache-2.0 |
| `scene` | `wd-convnext-tagger-v3` | `pc/scene/wd-convnext-tagger-v3.zip` | 351.7 MB | — | `multilabel_tagger_onnx`: fast ConvNeXt multi-label tagger | Apache-2.0 |
| `scene` | `ram-plus-swin-large` | `pc/scene/ram-plus-swin-large.zip` | 1307.7 MB | — | `ram_tagger_onnx`: 4,585 bilingual real-world photo tags | Apache-2.0 |
| `ocr` | `ppocr-v5-server` | `pc/ocr/ppocr-v5-server.zip` | 149.2 MB | — | `ppocr_db_ctc_onnx`: highest-accuracy Server Det + Server Rec OCR | Apache-2.0 |
| `asr` | `paraformer-zh-vad` | `pc/asr/paraformer-zh-vad.zip` | 201.3 MB | — | `paraformer_vad_onnx`: ultra-fast Mandarin video transcripts | Apache-2.0 / ModelScope |
| `asr` | `firered-asr2-ctc-vad` | `pc/asr/firered-asr2-ctc-vad.zip` | 513.2 MB | — | `firered_ctc_vad_onnx`: high-accuracy Chinese/English mixed speech ASR | Apache-2.0 |
| `asr` | `whisper-large-v3-turbo-vad` | `pc/asr/whisper-large-v3-turbo-vad.zip` | 621.8 MB | — | `whisper_vad_onnx`: 99-language general video transcription (128-mel) | MIT |

> **Cross-platform packs**: `.zip` bundles under `mobile/{face,scene,ocr}/` (such as `auraface-v1`, `adaface-ir101`, `insightface-buffalo-s/m/l`, `antelopev2-mobile`, `places365-resnet50-zh`, and `ppocr-v6det-v5rec`) also load directly in the PC companion's `dist/model_packages/` folder (see [Android & models guide](ANDROID_GUIDE.en.md)). InsightFace weights (`buffalo_*`, `antelopev2`) are non-commercial research only.

---

## 2. Install Phone App & Start the PC Companion

### Phone setup
1. Install the matching **Full APK** from the same Release.
2. Grant Photos and videos (Android 13+) or all-files access (Android 10–12).
3. Open **设置 → 图库与存储 → 本地目录与扫描** (Local library & scan) and add folders like `DCIM` or `Pictures`. Optionally enable **仅由电脑执行 AI 识别** (PC-only AI) so the phone only indexes and builds local thumbnails without entering on-device AI analysis.

### Computer setup & launch
Requires [Python 3.10+](https://www.python.org/downloads/) (check **Add python.exe to PATH** on Windows). Install `ffmpeg` for video transcripts (Windows: `winget install Gyan.FFmpeg`) and Android Platform-Tools `adb` if using a USB cable (Windows: `winget install Google.PlatformTools`). Wi-Fi photo recognition needs neither.

1. Unpack `LocalAlbum-companion-v0.5.1.zip` to a permanent folder (e.g., `Documents/LocalAlbum`), enter that folder, and install dependencies:

   **Windows PowerShell:**
   ```powershell
   py -3 -m venv .venv
   .\.venv\Scripts\Activate.ps1
   python -m pip install -e "./pc_scanner[server,imaging]"
   # Use this instead if scanning router/NAS smb:// shares directly:
   # python -m pip install -e "./pc_scanner[server,imaging,smb]"
   ```
   *(If activation is blocked, run `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned` first.)*

   **macOS / Linux:**
   ```bash
   python3 -m venv .venv
   source .venv/bin/activate
   python -m pip install -e "./pc_scanner[server,imaging]"
   # Add ,smb extra if scanning smb:// shares directly
   ```

2. With `(.venv)` active, install **one** ONNX Runtime matching your hardware:

   | Hardware | Install command |
   | --- | --- |
   | NVIDIA GPU (recommended) | `python -m pip install onnxruntime-gpu` |
   | CPU only | `python -m pip install onnxruntime` |
   | Windows iGPU / AMD (DirectML) | `python -m pip install onnxruntime-directml` |

3. *(Optional)* Upgrade to the high-tier 5-model suite (~20 GB free disk recommended):
   ```bash
   python scripts/export_pc_model_suite.py all --hf-endpoint https://hf-mirror.com
   ```

4. Launch the console (later sessions simply re-run this command or double-click `scripts\start_companion.bat`):
   ```bash
   python LocalAlbum.py
   # One-click scripts: scripts\start_companion.bat / .\scripts\start_companion.ps1 (Windows)
   #                    ./scripts/start_companion.sh (Linux / macOS)
   ```

Your browser opens `http://127.0.0.1:8765`. Verify the active accelerator (such as `CUDA GPU`) and loaded slots under **离线 AI 模型** (Offline models). Closing the browser tab keeps the server running; stop it cleanly via **关闭服务** in the top bar (if a scan or transfer is active, you can confirm an immediate force-shutdown that releases port `8765`) or **Ctrl+C** in the terminal.

Optional CLI flags: `--device auto|cpu|cuda|directml|mps`, `--port`, `--model-dir`, `--no-browser`.

---

## 3. Connect Your Phone & Start Upgrading

1. **Choose a connection**:
   - **Same Wi-Fi**: Under **手机连接 → Wi-Fi 局域网连接**, click **一键复制** (allow Python on private networks if Windows Firewall prompts).
   - **USB cable (recommended for the initial transfer)**: Enable **USB debugging** on the phone, connect USB, click **刷新设备 → 一键开启 USB 转发**, then paste the page's `http://127.0.0.1:8765` on the phone.
   - **Tailscale / Headscale / WireGuard**: Paste your PC's `100.64.0.0/10` tunnel IP (such as `http://100.x.x.x:8765`). Public domains/IPs are refused.
2. **Start recognition**:
   - On the phone, open **设置 → 图库与存储 → 电脑伴侣（局域网 AI 升级）**, paste the address, and tap **LAN 全量升级** (supports instant pause with checkpoint resume, skipping already-completed items on the next run).
   - Switch **概览与进度** on the PC to **手机远程** (or **自动**) to monitor live per-stage progress. Enable **家庭 Wi-Fi 且充电时自动升级** for unattended follow-up runs.

---

## 4. Required: Semantic Search & the Text Companion Package (`text_package.zip`)

- **Why it is required**: PC semantic models (such as `xlm-roberta-large-vit-h-14`) operate in an embedding space separate from the phone's built-in model. **The phone must have the matching `text_package.zip` installed** to encode search queries into the PC model's vector space; without it, PC-upgraded items cannot match natural-language queries on the phone.
- **Where to get it & install on the phone** (choose whichever fits best — all produce the exact same result):
  1. **Automatic sync during LAN / USB upgrade (easiest)**: tapping **LAN 全量升级** downloads and caches it once (~780 MB+) and skips re-downloading until you switch semantic models or clear app data.
  2. **Standalone direct download** (handy for pre-staging text companions or portable drives):
     - Classic high-tier `xlm-roberta-large-vit-h-14`: download **[xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip)** (~783 MiB).
     - 4 expanded HF semantic companions (`cn-clip-vit-l14-336-text`, `siglip2-so400m-384-text`, `fg-clip2-so400m-text`, `metaclip2-worldwide-huge-378-text`): browse **[`companion_text/` (HF)](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text)** · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text) (full pairing & sizes in [Android & models guide](ANDROID_GUIDE.en.md)).
  3. **Export from Web Console or portable drive**: click **下载文本伴侣包 (.zip)** inside the Web Console's **离线 AI 模型** view (or copy `.localalbum/models/<spaceId>/text_package.zip` from the scanned drive).
  - For options 2 and 3, import the `.zip` without extracting via **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)**.
- **Offline availability**: Manage installed text companion packs under **AI 模型列表 → 文本伴侣**. Once present on the phone, natural-language semantic search over PC-upgraded photos and videos works completely offline with the computer turned off.

---

## 5. Optional: Scan a USB Drive or Remote NAS (SMB)

Leave **便携库目录** (Portable library folders) empty when only upgrading photos already stored on your phone.

1. **Register a library**: Under **便携库目录**, click **浏览…** for a USB/mounted folder and click **添加库**, or click **连接 SMB 共享…** to enter a router/NAS URI (e.g., `smb://192.168.8.1/Share`, requires `pc_scanner[smb]`) and browse subfolders directly.
2. **Scan**: On **概览与进度**, run **全量扫描** first, then **增量扫描** for new files, or **阶段升级** when updating models/rules (automatically reuses unchanged snapshot shards).
3. **Mount on phone**: PC scans automatically emit `.localalbum/thumbs/packs/` (`.tpack + .tidx + manifest.json`) for zero-unpack thumbnail syncing; existing NAS/OpenWrt libraries can pack loose thumbnails locally with `scripts/openwrt_pack_thumbs.sh`. Open **设置 → 图库与存储 → 外置存储与共享卷 → 探测并挂载外置库 / NAS**. In **设置 → 图库与存储 → 远程缓存与离线预览**, configure custom GB limits, thumbnail cap, 3-way ratio sliders, and offline cached browsing for smooth zero-jump remote browsing. Filter between **全部来源 / 仅本机 / 仅外置**, move local files with **迁移本机照片到外置卷（冷归档）**, and fold phone edits back via **压缩快照**.
4. **Semantic search reminder**: Mounting a portable volume does not auto-import `.localalbum/models/<spaceId>/text_package.zip` — follow **Section 4** above so the matching package is installed under **AI 插件管理 → 文本伴侣**.

---

## 6. Tuning, Checkpoints & Hardware Profiles

**识别参数** provides **4 presets** (`fast`, `balanced`, `deep`, `custom`) and **4 collapsible custom groups** (36 options total). Defaults use `sq8-v1` 8-bit scalar quantization (~75% smaller shards & mobile RAM), atomic checkpoints every `500` items with **暂停并保存进度**, background CPU offloading for quantized INT8 ASR models, and 2-batch async prefetching for remote SMB scans.

| Hardware tier | Suggested values | Notes |
| --- | --- | --- |
| **8 GB VRAM laptop/desktop GPU**<br>(e.g., RTX 4060 / 4070 Laptop) | `preset="custom"`, `embeddingCodec="sq8-v1"`, `imageBatchSize=16–32`, `ocrBatchSize=8–16`, `decodeWorkers=6–8`, `videoFrameMode="keyframes"`, `videoMaxFrames=8`, `videoOcrMode="sampled"`, `videoTimeoutSeconds=180` | Adaptive GPU sub-batching with automatic OOM halving avoids WDDM VRAM thrashing; for remote SMB use `decodeWorkers=8`, `checkpointInterval=5000`, `generateThumbnails=false` |
| **12–24 GB VRAM GPU** | `imageBatchSize=24–32`, `ocrBatchSize=16`, `videoMaxFrames=12–24`, `videoFrameMode="adaptive"` | Extra VRAM supports larger batches and denser keyframes |
| **CPU only** | `imageBatchSize=4`, `ocrBatchSize=4`, `videoFrameMode="keyframes"`, `videoOcrMode="off"` or `"sampled"` | Minimizes CPU frame decode and OCR load |

---

## 7. Troubleshooting

| Symptom | Resolution |
| --- | --- |
| Phone lacks **电脑伴侣（局域网 AI 升级）** | Install `fullRelease` (`0.5.1` recommended, min `0.4.0-rc.1`); Lite and `0.3.x` builds cannot connect |
| Semantic search returns nothing after PC upgrade or portable mount | Verify **设置 → 更多功能 → AI 插件管理 → 文本伴侣** contains the matching `text_package.zip`; if missing, click **下载文本伴侣包 (.zip)** in the Web Console and import via **本地导入模型包 (.zip)** |
| **离线 AI 模型** is empty | Ensure `dist/model_packages/` has model packages (or run `python scripts/export_pc_model_suite.py all`), then click **保存并热重载模型** |
| Missing `onnxruntime` or `smbprotocol` | Install exactly one ONNX Runtime in `.venv`; direct `smb://` shares require `pip install -e "./pc_scanner[server,imaging,smb]"` |
| Address looks right but phone cannot connect | Keep `LocalAlbum.py` running, allow Python on private networks in the firewall, avoid guest Wi-Fi isolation, and use `http://127.0.0.1:8765` for USB forwarding |
| Videos miss transcripts or a few broken videos are skipped | Ensure the ASR slot is loaded and `ffmpeg -version` runs in the same terminal; corrupt files are logged in the failure drawer while other videos proceed |

---

## Appendix: Run from Source

From the repository root (containing `LocalAlbum.py`), export all 5 high-tier models (including `ppocr`) in one command and launch:

```bash
python3 -m venv .venv
source .venv/bin/activate          # Windows: py -3 -m venv .venv && .\.venv\Scripts\Activate.ps1
python -m pip install -e "./pc_scanner[server,imaging,smb]"
python -m pip install onnxruntime    # NVIDIA: onnxruntime-gpu; DirectML: onnxruntime-directml
python -m pip install torch open_clip_torch transformers huggingface_hub

# One command downloads & packages all 5 PC high-tier models (including ppocr):
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all --hf-endpoint https://hf-mirror.com
python LocalAlbum.py
```

To rebuild only the phone text companion archive: `python scripts/export_pc_model_suite.py --out-dir dist/model_packages xlmr-clip --companion-only`.
