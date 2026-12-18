# LocalAlbum PC companion

[中文](PC_COMPANION_GUIDE.md) · [Android & models guide](ANDROID_GUIDE.en.md) · [Model package spec](MODEL_PACKAGE_SPEC.md)

The companion runs photo and video AI on a computer you control, using local ONNX Runtime (CPU, NVIDIA CUDA, Windows DirectML, or Apple CoreML). It does not call a cloud inference API, and it does not keep your media files.

**Recommended phone client: Full `0.4.1` (versionCode 10); minimum compatible: Full `0.4.0-rc.1` (versionCode 8).** Older Full builds (`0.3.x` and earlier) and every Lite build have no **局域网电脑全量 AI 升级** (LAN full AI upgrade) screen and cannot connect to this companion. The Android UI is Chinese; the labels below are the words on screen.

> The latest stable release is **[v0.4.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.4.1)**. That Release carries the Full APK, Lite APK, and the web companion archive. Download those files without cloning the source tree.
>
> Keep the phone APK and the companion archive from the same major Release. Source-tree steps are under [Local testing](#local-testing).

The console looks like this:

| Dashboard and progress | Offline models | Recognition settings | Phone connection |
| :--: | :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="Dashboard and progress" width="240" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="Offline model slots" width="240" /> | <img src="../Renderings/Web%20Console%20Settings.jpg" alt="Recognition settings" width="240" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="Wi-Fi and USB connection" width="240" /> |

Matching phone screens:

| Portable storage and cold archive | LAN full AI upgrade | Phone and portable albums |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="Portable storage and shared volumes" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="LAN companion upgrade" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="Local and portable albums" width="240" /> |

---

## What the Release contains

On **this version’s** Release page, not an older one, download:

| File | Where it goes |
| --- | --- |
| The APK whose name contains `fullRelease` (version `0.4.1` recommended; min `0.4.0-rc.1`) | The phone |
| The web companion archive (`LocalAlbum-companion-v0.4.1.zip`) | The computer. After unpacking it, `LocalAlbum.py` is in that folder, and bundled offline models are in `dist/model_packages/` |

Both files come from the same Release. The `lite` APK cannot connect to the computer.

### Where to get model packages

| Package type | Source | Notes |
| --- | --- | --- |
| **Starter companion models** | Bundled inside `LocalAlbum-companion-v0.4.1.zip` | Ready under `dist/model_packages/` after extraction |
| **Full high-tier PC model suite** | Place [ppocr-v6det-v5rec.zip from v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip) into `dist/model_packages/`, then run `scripts/export_pc_model_suite.py` | See [Local testing](#local-testing) below (add `--hf-endpoint https://hf-mirror.com` if Hugging Face is slow) |
| **Optional phone `.zip` model packs** | Download from **[v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.3.0)** | For swapping on-device Android models; see [Android & models guide](ANDROID_GUIDE.en.md) |
| **Text companion package** (`text_package.zip`) | Auto-synced during LAN/USB upgrade, or copied from `.localalbum/models/<spaceId>/text_package.zip` | **Required on the phone for semantic search against PC-upgraded libraries** (see Step 4 below) |

The computer also needs Python 3.10 or newer to run the unpacked companion. Git is not required. `ffmpeg` is only for video transcripts. `adb` is only for USB. Wi-Fi photo recognition needs neither. The phone and the computer use the same Wi-Fi, or a USB cable. A guest network that isolates clients will not connect.

---

## Step 1. Install the phone app

1. Download the Full APK (`0.4.1` recommended; minimum `0.4.0-rc.1`) from this Release and install it on the phone. If Android asks about an unknown source, allow it once. After install, confirm the app version.
2. Open LocalAlbum and allow Photos and videos (Android 13+) or all-files access (Android 10–12).
3. Open **设置 → 扫描文件夹根目录** (Settings → scan-folder roots), tap `+ DCIM` or `+ Pictures`, and wait for thumbnails.
4. Turn on **仅由电脑执行 AI 识别** (PC-only AI) on that screen if the phone should only ingest files and build thumbnails.

Do not start an upgrade before the computer is running.

---

## Step 2. Start the companion on the computer

1. Download the companion archive from the same Release and unpack it somewhere permanent, such as `Documents/LocalAlbum`.
2. Install [Python 3.10+](https://www.python.org/downloads/). On Windows, check **Add python.exe to PATH**. Open a new terminal and run `py -3 --version` (Windows) or `python3 --version` (macOS and Linux). The version is 3.10 or newer.
3. Enter the unpacked folder (the one that contains `LocalAlbum.py`) and install the companion.

   Windows PowerShell:

   ```powershell
   py -3 -m venv .venv
   .\.venv\Scripts\Activate.ps1
   python -m pip install -e "./pc_scanner[server,imaging]"
   # Optional for direct remote SMB share scanning (router / NAS):
   # python -m pip install -e "./pc_scanner[server,imaging,smb]"
   ```

   If activation is blocked, run `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned` and activate again.

   macOS and Linux:

   ```bash
   python3 -m venv .venv
   source .venv/bin/activate
   python -m pip install -e "./pc_scanner[server,imaging]"
   # Optional for direct remote SMB share scanning (router / NAS):
   # python -m pip install -e "./pc_scanner[server,imaging,smb]"
   ```

4. With `(.venv)` showing, install **one** ONNX Runtime:

   | Computer | Command |
   | --- | --- |
   | NVIDIA GPU | `python -m pip install onnxruntime-gpu` |
   | CPU only | `python -m pip install onnxruntime` |
   | Windows iGPU or AMD, using DirectML | `python -m pip install onnxruntime-directml` |

5. Start it (or run one of the native launch scripts under `scripts/`, which activate `.venv` and add CUDA / `ffmpeg` paths automatically):

   ```bash
   python LocalAlbum.py
   # One-click scripts:
   # Windows PowerShell: .\scripts\start_companion.ps1 (or double-click scripts\start_companion.bat)
   # Linux / macOS:      ./scripts/start_companion.sh
   ```

The terminal prints `http://127.0.0.1:8765`, a LAN address, and the device, then opens a browser. Check:

- The device line says CUDA, DirectML, Apple MPS, or CPU. If it says onnxruntime is missing, install it in this `.venv` and start again.
- **离线 AI 模型** (Offline models) lists the models from the archive. If the page is empty, check `dist/model_packages/` and download the archive again from the same Release. Larger PC models can be exported with `scripts/export_pc_model_suite.py` inside the archive.
- If the port changed, the banner prints the new one. Use that port on the phone.

Leave the window open. Closing the browser does not stop the server; stop it cleanly from the web console header (**关闭服务**) or press **Ctrl+C** in the terminal.

Optional flags: `--device auto|cpu|cuda|directml|mps`, `--port`, `--model-dir`, `--no-browser`.

---

## Step 3. Let the phone reach the computer

### Same Wi-Fi

1. Join the phone and the computer to the same router.
2. Open **手机连接** (Phone connection) and click **一键复制** (Copy) under **Wi-Fi 局域网连接**.
3. If Windows asks about the firewall, allow Python on private networks.

### USB cable

The first text package is about 780 MB or larger. A cable is steadier for that transfer.

1. On the phone, tap the build number under **Settings → About phone** until developer options appear, turn on **USB debugging**, and allow this computer.
2. Install Android Platform-Tools so `adb devices` lists one `device`. Windows: `winget install Google.PlatformTools`. macOS: `brew install android-platform-tools`. Debian/Ubuntu: `sudo apt install adb`.
3. In the browser, click **刷新设备** (Refresh devices), then **一键开启 USB 转发** (Start USB forwarding).
4. On the phone, paste the page’s `http://127.0.0.1:8765` (use the port shown there), not the computer’s LAN address.

On Tailscale, Headscale, or WireGuard, paste the computer’s tunnel address, such as `http://100.x.x.x:8765`. Public names and public IPs are refused.

---

## Step 4. Run the first recognition

1. On the phone, open **设置 → 局域网电脑全量 AI 升级**.
2. Paste the address into **电脑伴侣服务地址** (companion address).
3. Tap **LAN 全量升级**.

The first run downloads `text_package.zip` (about 780 MB or larger) onto the phone. Later runs with the same semantic model skip that download.

Progress appears on the phone card and on the computer **概览与进度** (Dashboard). Switch the corner control to **手机远程** (Phone upgrade). **自动** (Auto) shows the same run when nothing local is scanning.

### Important: PC-upgraded semantic search requires a Text Companion Package (`text_package.zip`)

- **Why it is required**: PC semantic models (such as `xlm-roberta-large-vit-h-14`) produce embeddings in a vector space separate from the phone’s built-in model, and vectors across different spaces cannot be mixed. **The phone must have the matching text companion package (`text_package.zip`) installed** to encode search queries into the PC model’s vector space; without it, PC-upgraded semantic vectors cannot be queried on the phone.
- **Two ways to install it**:
  1. **Automatic download over LAN / USB**: tapping **LAN 全量升级** automatically downloads and caches `text_package.zip` (~780 MB or larger; USB or 5 GHz Wi-Fi recommended the first time) and skips re-downloading for subsequent runs of the same model.
  2. **Manual offline import** (needed when only mounting a PC-scanned USB drive / NAS, switching phones, or after clearing app data): copy `.localalbum/models/<spaceId>/text_package.zip` from the portable drive (with `:` replaced by `_` in the directory name on filesystems that disallow colons) or the PC companion’s generated `text_package.zip` onto the phone, then open **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** and pick the `.zip` file directly without extracting it.
- **Management & offline availability**: installed packages appear under **AI 插件管理 → AI 模型列表 → 文本伴侣** showing embedding dimensions, size, and a delete control. Once the matching text package is stored on the phone, natural-language semantic search over PC-upgraded photos and videos works even with the computer turned off; clearing app data or reinstalling requires syncing or importing it again.

After it finishes, the phone can search by text, scene, or a natural-language query. New photos, people, and video transcripts need another upgrade while the computer is running.

**家庭 Wi-Fi 且充电时自动升级** (auto-upgrade on home Wi-Fi while charging) starts later runs on its own.

For video transcripts, install `ffmpeg` and confirm `ffmpeg -version` in a new terminal. Windows: `winget install Gyan.FFmpeg`.

---

## Later sessions

Keep the unpacked folder.

```bash
cd /path/to/unpacked/companion
./scripts/start_companion.sh        # Linux / macOS; on Windows double-click scripts\start_companion.bat
```

Or activate manually:

```bash
source .venv/bin/activate          # Windows PowerShell: .\.venv\Scripts\Activate.ps1
python LocalAlbum.py
```

Tap **LAN 全量升级** again, or wait for the charging auto-upgrade.

---

## Optional: a USB drive or a NAS

Leave **便携库目录** (Portable library folders) empty when the computer is only recognizing photos that already live on the phone.

1. Plug the drive into the computer, mount the NAS folder, or connect directly over SMB (`smb://...`).
2. Open **便携库目录**: click **浏览…** (Browse) to choose a local/mounted folder and click **添加库**, or click **连接 SMB 共享…** to enter your router/NAS share URL (for example `smb://192.168.8.1/Renyxin7`), browse subfolders, and register it directly (requires `pc_scanner[smb]`).
3. On **概览与进度**, run **全量扫描** (Full scan). Later additions use **增量扫描** (Incremental scan); after updating models or rules (such as ASR/scene/OCR upgrades), run **阶段升级** (Stage upgrade) to re-run only affected stages while reusing unchanged snapshot shards.
4. The folder then contains a read-only `.localalbum/` (including `.localalbum/models/<spaceId>/text_package.zip` for the active semantic vector space).
5. On the phone, open **设置 → 外置存储与共享卷** and tap **探测并挂载外置库 / NAS** (discover and mount).

> **Portable library semantic search note**: Mounting a USB or SMB portable volume **does not auto-import** `.localalbum/models/<spaceId>/text_package.zip`. To run semantic search over a PC-scanned external library on the phone, verify that the matching package is present under **设置 → 更多功能 → AI 插件管理 → AI 模型列表 → 文本伴侣**; if missing, import that `text_package.zip` manually via **本地导入模型包 (.zip)** or run one **LAN 全量升级** against the same PC model.
6. Photos can filter **全部来源 / 仅本机 / 仅外置** (all sources / this phone / portable only). Unplugging hides that library; reconnecting restores it.
7. **迁移本机照片到外置卷（冷归档）** (cold archive), or a long-press and **归档** (Archive), moves originals onto the external volume and keeps tags, faces, and semantic vectors.

**压缩快照** (Compact snapshot) folds renamed people and other phone-side edits back into the snapshot.

After a model change, click **保存并热重载模型** (Save and hot-reload models). Ignore rules follow the phone and skip directories that contain `.nomedia`. Package fields are in the [model package specification](MODEL_PACKAGE_SPEC.md), and on-phone `.zip` model import, charging schedules, and preferences are covered in the [Android & offline model guide](ANDROID_GUIDE.en.md).

---

## Recognition settings & performance tuning

**识别参数** (Recognition settings) provides **4 presets** and **4 collapsible custom groups** (36 controls total). Saved changes apply to the next local scan and phone upgrade:

- **Presets**:
  - **极速模式 (`fast`)**: fast I-frame extraction (`-skip_frame:v nokey`), video OCR off, higher worker concurrency for quick indexing.
  - **均衡模式（推荐） (`balanced`)**: automatic I-frame skip for videos >= 10s, sampled video OCR (up to 4 frames), checkpoints every 500 items.
  - **深度精扫 (`deep`)**: uniform interval extraction up to 24 frames, OCR on all keyframes, finer checkpoint interval.
  - **自定义 (`custom`)**: activated automatically when you fine-tune individual sliders or thresholds.
- **Embedding storage format (`sq8-v1`)**: default 8-bit scalar quantization reduces index size and phone memory usage by ~75% compared to `float32-le`, with zero transcoding on import. Keep `float32-le` only for precision debugging.
- **4 collapsible custom parameter groups**:
  1. **线程并发与视频抽帧** (Concurrency & video sampling): decode/thumb/video prefetch threads, `videoFrameMode`, interval & scene threshold, `videoOcrMode`, `ffmpeg` hwaccel, and per-video timeout.
  2. **识别精度与数量阈值** (Precision & limits): face confidence / max faces / intra-video cosine dedup, WD-Tagger general & character thresholds / max tags / rating tags toggle, OCR max side / min confidence / max regions, and Silero VAD threshold / min speech duration.
  3. **缩略图与快照存储** (Thumbnails & snapshot storage): toggle WebP generation, grid/preview/face WebP quality, thumbnail `fsync`, checkpoint interval (`0` disables), retained historical snapshots, and shard size limit.
  4. **内存与解码缓存上限** (Memory & decode caps): per-batch RGB decode memory cap (`rgbCacheMaxMb`) and max decode long side (`decodeMaxDim`).

### Checkpoints & graceful pause

During long scans, checkpoints publish automatically every `500` processed items (`checkpointInterval`). Clicking **暂停并保存进度** (Pause & save progress) finishes the active micro-batch, drains pending thumbnails, and commits an atomic snapshot so the next **增量扫描** skips already completed images and videos.

> **Pipeline note**: Quantized INT8 speech models (such as `SenseVoice-Small` `model.int8.onnx`) automatically run on CPU background threads in parallel with `ffmpeg` prefetching, freeing GPU VRAM while multiple prepared videos are micro-batched through the vision models using a shared frame decode cache.

### Recommended profiles by hardware

| Hardware tier | Suggested values | Notes |
| --- | --- | --- |
| **8 GB VRAM laptop/desktop GPU**<br>(e.g., RTX 4060 / 4070 Laptop) | `preset="custom"`, `embeddingCodec="sq8-v1"`, `imageBatchSize=16`, `ocrBatchSize=8`, `decodeWorkers=6`, `thumbWorkers=6`, `videoPrefetchWorkers=6`, `videoFrameMode="keyframes"`, `videoMaxFrames=8`, `videoOcrMode="sampled"`, `videoTimeoutSeconds=180`, `rgbCacheMaxMb=1024` | Keeps VRAM around 6.2–6.8 GB with internal model sub-batching and avoids Windows WDDM shared-memory thrashing |
| **12–24 GB VRAM GPU** | `imageBatchSize=24–32`, `ocrBatchSize=16`, `videoMaxFrames=12–24`, `videoFrameMode="adaptive"` | Higher VRAM headroom supports larger batches and denser keyframes |
| **CPU only** | `imageBatchSize=4`, `ocrBatchSize=4`, `videoFrameMode="keyframes"`, `videoOcrMode="off"` or `"sampled"` | Minimizes CPU frame decode and OCR overhead |

---

## When a step stops

| What you see | What to do |
| --- | --- |
| The Release has no companion archive | Open the latest stable Release [v0.4.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.4.1), not older `0.3.x` releases |
| The phone has no LAN-upgrade card | The client is older than Full `0.4.0-rc.1`, or Lite is installed. Install the `fullRelease` APK from the same Release as the companion |
| **离线 AI 模型** is empty | Check that `dist/model_packages/` contains model files. If it does not, download the companion archive from the same Release again |
| The banner says onnxruntime is missing | Install one ONNX Runtime in the unpacked folder’s `.venv`, then start again |
| The address is rejected | Use `127.0.0.1`, `.local` / `.lan`, a LAN address, or `100.64.0.0/10`. Public addresses are refused |
| The address looks right and still fails | `python LocalAlbum.py` is still running, the firewall allows private networks, the phone is not on an isolated guest Wi-Fi, and the port matches the banner |
| USB forwarding cannot find adb | Install Platform-Tools, run `adb devices` in a new terminal, and accept USB debugging on the phone |
| A video has no transcript | The speech model is listed, and `ffmpeg -version` works in that terminal |
| Slow video scanning on an 8 GB GPU | Set `imageBatchSize=16`, `ocrBatchSize=8`, `videoFrameMode="keyframes"`, and `sq8-v1` under **识别参数** to avoid WDDM VRAM spill-over |
| A few videos are skipped with errors | Non-standard color spaces (`ycgco`) and damaged audio tracks (`-max_error_rate 1.0`) are handled automatically; only truncated/corrupt files (`moov atom not found`) are recorded in the failure drawer and skipped |
| The first upgrade is slow | The text package is about 780 MB or larger. Use USB or 5 GHz Wi-Fi once; the phone keeps the file |
| Semantic search finds nothing after PC upgrade or portable drive mount | PC embeddings require the matching **text companion package (`text_package.zip`)** on the phone. Check **设置 → 更多功能 → AI 插件管理 → 文本伴侣**; if missing (e.g., mounting a PC-scanned USB/NAS drive for the first time or after clearing app data), import `.localalbum/models/<spaceId>/text_package.zip` via **本地导入模型包 (.zip)** or run one **LAN 全量升级** |

---

## Local testing

This section is for running the source tree. End users should install the stable Release archive above rather than cloning the repository.

From the repository root, the folder that contains `LocalAlbum.py`:

```bash
python3 -m venv .venv
source .venv/bin/activate          # Windows: py -3 -m venv .venv, then .\.venv\Scripts\Activate.ps1
python -m pip install -e "./pc_scanner[server,imaging]"
python -m pip install onnxruntime    # NVIDIA: onnxruntime-gpu. DirectML: onnxruntime-directml
python -m pip install torch open_clip_torch transformers huggingface_hub
```

The export script does not build the OCR package. The current file is on the [v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip), about 21 MB:

```bash
mkdir -p dist/model_packages
curl -fL -o dist/model_packages/ppocr-v6det-v5rec.zip \
  https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all
```

Add `--hf-endpoint https://hf-mirror.com` when Hugging Face is hard to reach, or run `python scripts/export_pc_model_suite.py --out-dir dist/model_packages xlmr-clip --companion-only` if you only need to regenerate the standalone Android `text_package.zip`. In Windows PowerShell, download with `curl.exe`. Start `python LocalAlbum.py` after all four exports print `[OK] Wrote model package`. The semantic model can exceed 2 GB and is then written as a directory with `manifest.json`, which the console loads. Leave about 20 GB free. Do not start the phone upgrade if the export failed.

Until the Release exists, install a Full build from this source tree on the phone. Do not pair an older published APK with this local companion. Connecting and upgrading then follow steps 3 and 4 above.
