# LocalAlbum PC companion and remote AI upgrade

[中文](PC_COMPANION_GUIDE.md)

The PC companion runs AI for this phone, and for USB drives or NAS folders, on a computer you control. Inference uses local ONNX Runtime (CPU, CUDA, DirectML, or MPS). The console does not call a cloud inference API and does not keep your media files.

The companion, the natural-language text package (`text_package.zip`), people albums, semantic search, and OCR batch analysis are **Full edition** features. Lite indexes and browses the library without those stages.

The Android UI is Chinese. Each step below gives the English meaning and the label you will see on screen.

---

## 1. What you are looking at

### Web console

Start it with `python LocalAlbum.py`, then open `http://127.0.0.1:8765`.

| Dashboard and progress | Offline models | Phone connection |
| :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="Dashboard and progress" width="320" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="Offline model slots" width="320" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="Wi-Fi and USB connection" width="320" /> |

### Matching screens on the phone (Full)

| Portable storage and cold archive | LAN full AI upgrade | Phone and portable albums |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="Portable storage and shared volumes" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="LAN companion upgrade" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="Local and portable albums" width="240" /> |

---

## 2. On the computer

### Step 1. Install the runtime

- Python 3.10 or newer.
- Console and image dependencies:

  ```bash
  pip install -e "./pc_scanner[server,imaging]"
  ```

- One ONNX Runtime backend:
  - **NVIDIA (CUDA):** `pip install onnxruntime-gpu pillow numpy`. On startup the app calls `ort.preload_dlls()` so the CUDA 12 / cuDNN 9 libraries installed by pip can be found.
  - **CPU, or Windows DirectML:** `pip install onnxruntime pillow numpy`, or `onnxruntime-directml` for DirectML.
- **Video:** `ffmpeg` must be on `PATH` if you want keyframes and speech-to-text.

### Step 2. Prepare the five offline model slots

The console reads `dist/model_packages/` at the repository root unless you point it somewhere else. The first time:

```bash
# Downloads and exports four models from Hugging Face.
# Add --hf-endpoint https://hf-mirror.com if that host is easier to reach.
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all
```

Put an existing OCR package, `ppocr-v6det-v5rec.zip`, in the same directory. That completes the five slots:

| Slot | Default package | What it does |
| --- | --- | --- |
| `core:semantic` | `xlm-roberta-large-vit-h-14` | Chinese, English, and Japanese semantic search. The vocabulary trim is lossless and the export is `fp16`. This slot also builds the phone’s `text_package.zip` |
| `core:scene` | `wd-eva02-large-tagger-v3` | Multi-label tags for photos and illustration. An optional local `en,zh` CSV can write Chinese labels into the search index |
| `core:face` | `antelopev2` / `insightface-buffalo-l` | 512-d face detection and embeddings, compatible with the phone’s clustering and naming |
| `core:ocr` | `ppocr-v6det-v5rec` | Chinese and English text detection and recognition |
| `video:asr` | SenseVoice-Small + Silero VAD | Silence-aware slices and speech-to-text for Chinese, English, Japanese, Korean, and Cantonese, stored on the video timeline |

Package layout and validation rules are in the [model package specification](MODEL_PACKAGE_SPEC.md).

### Step 3. Start the console

```bash
python LocalAlbum.py
```

The terminal prints `http://127.0.0.1:8765`, a LAN URL, and the GPU or CPU it selected, then opens the console in the default browser. Optional flags:

| Flag | Meaning |
| --- | --- |
| `--device auto\|cpu\|cuda\|directml\|mps` | Execution provider. The default `auto` prefers CUDA, then DirectML, then MPS |
| `--port 8765` | Listen port. If you leave the default and `8765` is busy, the next free port is used |
| `--model-dir <dir>` | Directory of offline `.zip` packages |
| `--tag-translations <csv>` | Optional static `en,zh` label CSV |
| `--no-browser` | Serve without opening a browser. Use this over SSH or headless WSL2 |

### Step 4. The five console pages

1. **Overview.** Copy the LAN address from the top right. Four cards show loaded models, portable libraries, items finished for the phone, and sync state. The main progress card switches among **Auto** (show the phone upgrade when nothing local is scanning), **Portable library**, and **Phone upgrade**. It shows a percent, image and video counts, companion-package download size, per-stage timing, and redacted logs. On other pages a small progress strip appears at the bottom of the sidebar only while work is running.
2. **Portable library folders.** For a USB drive or a NAS share already mounted on this computer, browse to the directory and run an incremental scan, a full scan, a stage upgrade, or snapshot compaction. Compaction folds phone-side edits (`deltas/*.ndjson`), such as renamed people and album changes, back into the snapshot. Skip this page when the computer is only analyzing photos that already live on the phone.
3. **Offline models.** Enable or replace a package per slot, change the device, or select an `en,zh` label CSV. **Save and hot-reload** applies it without restarting the process.
4. **Ignore rules.** **Follow the phone’s ignore rules** and **skip directories that contain `.nomedia`** are on by default. A phone request syncs the phone’s settings; you can also add patterns or restore the defaults.
5. **Connect the phone.** Three paths:
   - **A. Same Wi-Fi.** Copy the address under Wi-Fi LAN and paste it on the phone.
   - **B. USB.** Enable USB debugging, then **Refresh devices → Start USB forwarding**. On the phone, enter `http://127.0.0.1:8765`. Prefer this for the first sync: the text package is about 780 MB or larger.
   - **C. A private overlay.** If both devices are on Tailscale, Headscale (`100.64.0.0/10`), or another private tunnel such as WireGuard, paste the computer’s tunnel address. The phone client rejects public hostnames and public IPs.

On Windows with the companion inside WSL2, forward the host’s `8765` to the WSL2 address once, from an elevated PowerShell, with `netsh interface portproxy`, and allow inbound TCP `8765`.

---

## 3. On the phone (Full)

### 3.1 Let the computer recognize the phone library

1. Open **设置** (Settings).
   - Recommended: under **扫描文件夹根目录** (scan-folder roots), turn on **仅由电脑执行 AI 识别** (PC-only AI). Later scans of those folders only ingest files and build thumbnails.
2. Open **局域网电脑全量 AI 升级** (LAN full AI upgrade), below **外置存储与共享卷** (portable storage and shared volumes).
   - Paste the companion address, for example `http://192.168.8.100:8765` or `http://127.0.0.1:8765` after USB forwarding.
   - Optionally enable **家庭 Wi-Fi 且充电时自动升级** (auto-upgrade on home Wi-Fi while charging).
   - Tap **LAN 全量升级** (LAN full upgrade).
3. Progress and cancel:
   - The card shows `已处理 X / Y 项` (processed X of Y), a percent, a bar, and **取消** (Cancel). That includes the `text_package.zip` download and the image and video batches.
   - On Photos, Search, and Albums, the same bar sits at the bottom of the screen until you cancel, enter multi-select, or hide progress.

### 3.2 The text companion package

When the computer is using a semantic model the phone has not seen, the phone downloads a text-only encoder from `/api/lan/v1/models/<spaceId>/text_package.zip`, checks it, and registers it under `files/models/<spaceId>/`. After that, natural-language search works on the phone with the computer off.

A package that is already registered is not downloaded again. The upgrade says the companion package is already on the phone and continues. A download happens again only when the computer switches to a different semantic model.

### 3.3 Portable libraries and cold archive

1. After the computer finishes a scan, the folder root contains a read-only `.localalbum/` index.
2. On the phone, open **设置 → 外置存储与共享卷**:
   - **探测并挂载外置库 / NAS** (discover and mount) and choose USB or SMB. Photos and Albums can then filter **全部来源 / 仅本机 / 仅外置** (all sources / this phone / portable only). Disconnecting hides the offline library; reconnecting brings it back.
   - **迁移本机照片到外置卷（冷归档）** (cold-archive local photos), or long-press on Photos and choose **归档** (Archive), moves originals onto the external volume and keeps AI tags, faces, and semantic vectors.

---

## 4. If something fails

1. **The first semantic-model download is slow.** The trimmed `text_package.zip` for `xlm-roberta-large-vit-h-14` is about 780 MB or larger. For that first transfer, use the same router over 5 GHz Wi-Fi, or USB (`127.0.0.1:8765`). Later runs reuse the file on disk.
2. **The address is rejected or the connection fails.** [`LanMediaUpgradeClient.kt`](../app/src/full/java/com/renyxin/localalbum/core/lan/LanMediaUpgradeClient.kt) allows loopback, `.local` / `.lan`, RFC1918, the Tailscale / CGNAT range `100.64.0.0/10`, and private IPv6. Public names and public IPs are refused. Also check that a VPN or proxy is not blocking private-network traffic, and that the Wi-Fi network is treated as unmetered when you expect an automatic run.
3. **A video has no transcript.** On **Offline models**, confirm `video:asr` is loaded (for example `sensevoice-small-vad`) and that `ffmpeg` runs in the same environment as the console.
