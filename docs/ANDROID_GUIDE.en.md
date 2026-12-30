# LocalAlbum Android & Offline Model Import Guide

[中文](ANDROID_GUIDE.md) · [PC companion guide](PC_COMPANION_GUIDE.en.md) · [Model package spec](MODEL_PACKAGE_SPEC.md)

This guide covers daily usage on Android (focused on the **Full** edition, noting where **Lite** differs): **where to download offline `.zip` model packages, how to import and rebuild stages, charging/thermal performance settings, AI recognition preferences, curated discovery & the 2D preference quadrant, remote mount tiered caching & offline preview, backups, and cold archive**.

> Note: the Android app UI is in Chinese. Controls below print the on-screen Chinese label alongside its English description.

---

## 1. Choosing an AI Model Setup

| Setup | Editions | Where inference runs | Model source | Best for |
| --- | --- | --- | --- | --- |
| **Bundled built-in models** | Full / Lite | On phone | Shipped inside the APK | Zero extra setup. Full runs semantic, people, OCR, and scene; Lite runs scene/quality only when requested manually |
| **Offline `.zip` import on phone** | Full | On phone | Download `.zip` packages from [Hugging Face `renyxin/LocalAlbum-Models`](https://huggingface.co/renyxin/LocalAlbum-Models) ([HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models)) and import via SAF | Upgrading or swapping models on-device across **18 `mobile/` packs** (SigLIP 2, Chinese-CLIP, AuraFace, AdaFace, Places365, WD-ViT-v3, etc.) |
| **PC companion + Text Companion Package (`text_package.zip` required)** | Full `0.5.1`+ (compat `0.4.0-rc.1`+) | On PC + on-device text encoder | Auto-synced on LAN upgrade, downloaded directly ([xlm-roberta-large-vit-h-14_text_package.zip](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip)), or exported from the Web Console (**离线 AI 模型 → 下载文本伴侣包 (.zip)**) | Maximum accuracy and speed with zero phone heat. **PC-upgraded semantic search requires the matching `text_package.zip` on the phone**; once installed, text-to-photo search works offline without the PC. See [PC companion guide](PC_COMPANION_GUIDE.en.md) |

> **Tip**: You can **long-press and drag** the top Quick Access cards (**收藏 / 精选 / 重复照片 / 人物 / 搜索**) on the Photos tab to customize their order; your layout is saved automatically (Lite excludes the **人物** card).

---

## 2. Downloading & Importing Offline `.zip` Models on Phone (Full)

To preserve strict offline privacy, the phone app **does not include remote in-app model downloads**. All external model packages are imported locally via Android's Storage Access Framework (SAF) and undergo security validation (ZIP-Slip, Zip Bomb, ONNX IR/domain checks) plus a smoke inference check before activation.

### 2.1 Official Model Hub Links (Hugging Face & HF-Mirror)

App APKs and the PC companion archive remain on GitHub Releases. **All 18 mobile `.zip` packs (including the 5 starter packs and updated v2 `ppocr-v6det-v5rec.zip`) plus 4 expanded text companion packs** are hosted on the Hugging Face repository **`renyxin/LocalAlbum-Models`**. Android stays **100% offline** — download externally and import the `.zip` via SAF.

| Resource | Official Hugging Face | China Mirror (`hf-mirror.com`) |
| --- | --- | --- |
| Model Hub Home | [huggingface.co/renyxin/LocalAlbum-Models](https://huggingface.co/renyxin/LocalAlbum-Models) | [hf-mirror.com/renyxin/LocalAlbum-Models](https://hf-mirror.com/renyxin/LocalAlbum-Models) |
| Mobile packs (`mobile/`, 18) | [Browse `mobile/`](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/mobile) | [Browse `mobile/` (Mirror)](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/mobile) |
| Expanded text companions (`companion_text/`, 4) | [Browse `companion_text/`](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) | [Browse `companion_text/` (Mirror)](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text) |
| Machine-readable index (with SHA-256) | [`catalog.json`](https://huggingface.co/renyxin/LocalAlbum-Models/raw/main/catalog.json) | [`catalog.json` (Mirror)](https://hf-mirror.com/renyxin/LocalAlbum-Models/raw/main/catalog.json) |

> **Legacy backup**: The original 5 starter packs are also retained on GitHub **[v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.3.0)**; use Hugging Face for the latest `ppocr-v6det-v5rec.zip` (v2, BGR-aligned) and all 13 expanded packs.

#### Two ways to download (keep every `.zip` unextracted)

- **Method A: Browser direct download (recommended, no Python required)**
  Open the `mobile/` (or `companion_text/`) link above → pick the slot subfolder (`semantic` / `face` / `scene` / `ocr`) → tap the `.zip` download button and save it to your phone's Downloads folder.
- **Method B: CLI download (auto-verifies SHA-256)**
  Run inside the repository or unpacked companion folder:
  ```bash
  # List all mobile packages (add --hf-mirror in mainland China)
  python3 scripts/model_hub.py list --platform mobile --hf-mirror
  # Download one or more packs with SHA-256 verification
  python3 scripts/model_hub.py download siglip2-base-224-mobile wd-vit-tagger-v3-mobile-int8 --hf-mirror
  # Wrapper on macOS / Linux
  ./scripts/download_models.sh --hub --hf-mirror --list
  ```

#### All 18 Mobile `.zip` Packages

| Slot | Model ID | HF Path (`renyxin/LocalAlbum-Models`) | Batch | Size | Highlights & recommendation | Upstream License |
| --- | --- | --- | :---: | ---: | --- | --- |
| `semantic` | `eva02-clip-b16-224` | `mobile/semantic/eva02-clip-b16-224.zip` | Starter | 97.6 MB | Fast `224×224`; **recommended starter for mid-range phones & large libraries** | MIT |
| `semantic` | `eva02-clip-l14-336` | `mobile/semantic/eva02-clip-l14-336.zip` | Starter | 268.6 MB | Higher-precision `336×336` low-filter search for flagships | MIT |
| `semantic` | `mobileclip2-s2` | `mobile/semantic/mobileclip2-s2.zip` | A | 176.8 MB | Fast modern dual encoder | Apple AMLR |
| `semantic` | `cn-clip-vit-b16-mobile` | `mobile/semantic/cn-clip-vit-b16-mobile.zip` | B | 333.5 MB | Native Chinese semantic search (no English translation needed) | MIT |
| `semantic` | `xlm-roberta-base-vit-b32-mobile` | `mobile/semantic/xlm-roberta-base-vit-b32-mobile.zip` | B | 490.9 MB | Low-filter multilingual LAION-5B | MIT |
| `semantic` | `siglip2-base-224-mobile` | `mobile/semantic/siglip2-base-224-mobile.zip` | B | 642.5 MB | Google SigLIP 2 multilingual daily search | Apache-2.0 |
| `semantic` | `fg-clip2-base-mobile` | `mobile/semantic/fg-clip2-base-mobile.zip` | B | 544.1 MB | Fine-grained bilingual region/detail understanding | Apache-2.0 |
| `face` | `insightface-buffalo-l` | `mobile/face/insightface-buffalo-l.zip` | Starter | 167.8 MB | SCRFD-10G + Glint360K 512-d (clustering & face swap compatible) | Non-Commercial Research |
| `face` | `antelopev2-mobile` | `mobile/face/antelopev2-mobile.zip` | A | 238.3 MB | High-accuracy Glint360K-R100 face clustering | Non-Commercial Research |
| `face` | `insightface-buffalo-s` | `mobile/face/insightface-buffalo-s.zip` | A | 14.3 MB | Ultra-lightweight clustering for older phones | Non-Commercial Research |
| `face` | `insightface-buffalo-m` | `mobile/face/insightface-buffalo-m.zip` | A | 156.5 MB | Balanced size/accuracy face clustering | Non-Commercial Research |
| `face` | `auraface-v1` | `mobile/face/auraface-v1.zip` | A | 246.4 MB | **Commercial-friendly** face recognition (with SCRFD-10G) | Apache-2.0 |
| `face` | `adaface-ir101` | `mobile/face/adaface-ir101.zip` | B | 247.4 MB | Low-light/blurry/large-pose faces (`recColorOrder=bgr`) | MIT |
| `scene` | `mobilenet-v3-large` | `mobile/scene/mobilenet-v3-large.zip` | Starter | 19.4 MB | Lightweight ImageNet-1K 1000-class TFLite classifier | Apache-2.0 |
| `scene` | `places365-resnet50-zh` | `mobile/scene/places365-resnet50-zh.zip` | A | 86.4 MB | 365-class real-world scenes with Chinese labels | CC-BY-4.0 / BSD-like |
| `scene` | `wd-vit-tagger-v3-mobile-int8` | `mobile/scene/wd-vit-tagger-v3-mobile-int8.zip` | B | 167.6 MB | On-device multi-label anime/illustration tagger | Apache-2.0 |
| `ocr` | `ppocr-v6det-v5rec` | `mobile/ocr/ppocr-v6det-v5rec.zip` | Starter | 21.2 MB | PaddleOCR v6 Small det + v5 Mobile rec (v2, BGR-aligned) | Apache-2.0 |
| `ocr` | `ppocr-mobile-v6det-v5srvrec` | `mobile/ocr/ppocr-mobile-v6det-v5srvrec.zip` | A | 80.8 MB | Hybrid v6 Small Det + v5 Server Rec OCR | Apache-2.0 |

#### Text Companion Packages (`text_only_companion`, paired with PC semantic models)

| Package / ID | Paired PC semantic model | Source & path | Size | Notes |
| --- | --- | --- | ---: | --- |
| `xlm-roberta-large-vit-h-14_text_package.zip` | `xlm-roberta-large-vit-h-14` | [v0.5.1 Release direct link](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.1/xlm-roberta-large-vit-h-14_text_package.zip) | ~783 MiB | Required companion for the classic high-tier 5-model PC suite |
| `cn-clip-vit-l14-336-text` | `cn-clip-vit-l14-336` | `companion_text/cn-clip-vit-l14-336-text.zip` ([HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)) | 181.0 MB | WordPiece native Chinese text companion (MIT) |
| `siglip2-so400m-384-text` | `siglip2-so400m-384` | `companion_text/siglip2-so400m-384-text.zip` ([HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)) | 1216.6 MB | Pruned Gemma multilingual text companion (Apache-2.0) |
| `fg-clip2-so400m-text` | `fg-clip2-so400m` | `companion_text/fg-clip2-so400m-text.zip` ([HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)) | 1028.2 MB | Pruned Gemma fine-grained bilingual companion (Apache-2.0) |
| `metaclip2-worldwide-huge-378-text` | `metaclip2-worldwide-huge-378` | `companion_text/metaclip2-worldwide-huge-378-text.zip` ([HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/companion_text) · [Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/companion_text)) | 884.3 MB | Losslessly pruned XLM-V multilingual companion (Apache-2.0) |

> **Licensing note**: InsightFace pretrained weights (`buffalo_*`, `antelopev2`) are non-commercial research only. Use `auraface-v1` (Apache-2.0) or `adaface-ir101` (MIT) for commercial-friendly licensing.
>
> To package your own HuggingFace, OpenCLIP, or custom ONNX/TFLite weights, follow [MODEL_PACKAGE_SPEC.md](MODEL_PACKAGE_SPEC.md) and `scripts/package_model_zip.py`.

### 2.2 Import, Switch & Delete Steps

1. Save the `.zip` file to phone storage (keep it zipped; do not extract).
2. Open **设置 → 更多功能 → AI 插件管理** (Settings → More features → AI plugin manager).
3. Tap **本地导入模型包 (.zip)** (Import local model package) and pick the `.zip` via the system file picker (this same button also imports PC companion `text_package.zip` files directly — no separate entry is needed).
4. Wait for security validation and smoke inference to pass.
5. Expand the slot under **AI 模型列表** (AI model list — including `语义搜索`, `人脸识别`, or `文本伴侣`) to:
   - **Switch** to the imported model;
   - **Fall back to default** (revert to the built-in APK model);
   - **Delete** an unused package to reclaim storage and compiled cache (deleting the active package automatically falls back to default).
   - **Text companion packs (`文本伴侣`)**: semantic search over PC-upgraded libraries **requires the matching `text_package.zip`** to encode queries into the PC embedding space. When mounting a PC-scanned USB/NAS drive for the first time or after clearing app data, click **下载文本伴侣包 (.zip)** in the Web Console's **离线 AI 模型** view (or copy `.localalbum/models/<spaceId>/text_package.zip`), import it here, and verify it under **文本伴侣**.

### 2.3 Important: Manually Rebuild Affected Stages After Switching

- After switching a model, a top banner appears: **模型已变更，建议手动重建受影响阶段** (Model changed; manually rebuild affected stages).
- LocalAlbum **never auto-reindexes the entire library unexpectedly** so it won't drain battery. Tap **前往按阶段重建** (Go to staged rebuild) → **重新执行** (Re-run) on **分析重建** to refresh existing photos; newly scanned photos always use the newly selected model automatically.
- **Vector-space isolation**: Each semantic model writes to its own isolated vector space, so built-in models, phone `.zip` models, and PC companion models never corrupt one another.

> **Experimental Face Swap (`换脸`)**: Accessed at the bottom of **AI 插件管理** (or **设置 → 更多功能 → 换脸** in Lite). It loads only on demand when opened and never runs during background batch scans.

---

## 3. Performance, Charging & Thermal Scheduling

Open **设置 → 更多功能 → 扫描与分析性能** (Scanning & analysis performance):

- **Scheduling modes (`调度模式`)**:
  - **自动推荐** (`AUTO`): chooses one of the three modes below based on CPU cores and RAM.
  - **稳定优先** (`STABILITY`): 250-item lease window, serial stages, 1 thumbnail worker (best for 6–8 GB RAM or thermal-sensitive devices).
  - **均衡模式** (`BALANCED`): 500–1000 window, safe face/quality parallelism, 3 thumbnail workers.
  - **性能优先** (`PERFORMANCE`): maximum safe window and 6 thumbnail workers (for 12 GB+ devices).
  - *Semantic and OCR stages always run single-lane; when memory pressure or thermal load rises, the scheduler inserts cooldown pauses and throttles concurrency automatically.*
- **Charge-only background AI (`仅充电时自动运行 AI 分析`, ON by default)**:
  - Prevents battery drain and heat during daytime phone use.
  - To run AI immediately without plugging in, tap **立即在后台分析（忽略本次充电限制）** on the same screen to open a **2-hour unplugged override window**.

---

## 4. AI Recognition & Result Preferences (Full)

Open **设置 → 更多功能 → AI 识别与结果偏好** (AI recognition & result preferences):

| Area | Controls | Behavior & tips |
| --- | --- | --- |
| **People (`人物识别`)** | **人物归并** (`严格区分` / `标准` / `宽松归并`)<br>**最少成组人脸** (`1 / 2 / 3 / 5 张`)<br>**非真人图画过滤** | **非真人图画过滤** defaults to `智能跳过（保留照片与 Cosplay）` so illustrations, manga, documents, and screenshots don't pollute people albums. Switch to `全部检测` if you want anime/illustration faces clustered; re-run people clustering in **分析重建** afterward |
| **OCR (`OCR 文字识别`)** | `仅文档/截图/漫画（推荐）` / `所有媒体` / `关闭自动识别` | Default skips photos of scenery/people to save time and battery. Any photo can still be OCR'd on demand via **提取文字** inside the full-screen viewer |
| **Semantic search (`语义搜索`)** | **匹配严格程度** (`更多结果` / `标准` / `精确匹配`)<br>**默认结果数量** (`20 / 50 / 100 条`) | Takes effect on the next search without rebuilding the index |
| **Featured (`精选推荐`)** | 2D preference quadrant (`贴合品味 ↔ 探索冷门` × `多元混搭 ↔ 风格聚焦`) | Upgraded to a draggable 2D quadrant — adjust directly from the **精选推荐** top bar icon or mood pill (see Section 5 below) |

---

## 5. Curated Discovery & 2D Preference Quadrant

Open the **精选** (Featured) quick-access card on the Photos tab to browse the redesigned discovery screen:

- **Two-zone layout**:
  - Top horizontal **精选主题** (Curated themes) card row (taste gems, similar extensions, hidden videos, people picks, semantic micro-themes, theme blind boxes, past slices, etc.); tap a card to open its 3-column detail grid.
  - Middle filter chips (**全部 / 图片 / 视频** — All / Photos / Videos) paired with the live quadrant mood pill.
  - Bottom **3-column infinite discovery grid** with automatic load-more on scroll and direct tap-to-open full-screen preview.
- **2D Preference Quadrant (`推荐偏好象限`)**: Tap the quadrant icon in the top bar or the mood pill to open the bottom sheet:
  - **X-axis**: **贴合品味** (Match taste) ↔ **探索冷门** (Explore hidden gems)
  - **Y-axis**: **多元混搭** (Diverse mix) ↔ **风格聚焦** (Focused style) — zero timestamp dependency, ideal for multi-source libraries
  - **Gestures & controls**: Drag the dot, tap anywhere to jump, or **double-tap to center**. Also includes **自动过滤截图与文档** (Auto-filter screenshots & documents; favorited/tagged screenshots stay visible), **归位中心** (Reset to center), and **清空浏览与偏好记录** (Clear browsing & preference history with confirmation dialog — keeps photos, favorites, and custom tags intact).
- **On-device multi-signal feedback & bidirectional Find Similar**:
  - All engagement signals (impressions, clicks, dwell time, zoom, video watch progress) stay **100% on-device**.
  - **Long-press** any discovery cell for **找更多相似** (Find more similar), **少推此类** (Show less like this, with an **撤销** undo snackbar), or **定位到所在目录** (Locate folder).
  - Full-screen viewer supports **找相似** (for both **photos and videos**) and **少推此类**.
- **Full vs Lite**: Full combines semantic embeddings and micro-theme clustering across multiple channels; Lite (and items without embeddings yet) gracefully fall back to favorites, tags, quality, and directory-diversity channels with no extra setup.

---

## 6. Remote Mount Tiered Cache & Offline Preview

Open **设置 → 图库与存储 → 远程缓存与离线预览** (Settings → Library & Storage → Remote cache & offline preview) to configure large tiered disk caching for SMB / NAS shared volumes. Local thumbnail preparation progress counts only on-device media (excluding online remote mounts), and `v0.5.1` restores shortest-side sampling for sharper local thumbnails:

- **Custom GB caps (no rigid preset tiers)**:
  - Enter **总缓存上限 (GB)** (Total cache limit, `>= 1 GB`, e.g., `40`) and **缩略图上限 (GB)** (Thumbnail cap, `>= 0.25 GB`), then tap **应用** (Apply).
  - Available-space safety reserve protection automatically clamps the effective cap (with a warning notice) if device storage runs low.
- **Linked 3-way ratio sliders (`三路分配比例（总和 100%）`)**:
  - Adjust **缩略图** (Thumbnails), **原图** (Originals), and **视频块** (Video chunks) together summing to 100%, or tap **恢复默认** to return to `15% / 40% / 45%`.
  - When thumbnails reach **缩略图上限 (GB)**, excess budget automatically redistributes to originals and video chunks.
  - A stacked 3-color bar and wrapping legend display live usage against the effective total cap.
  - **Automatic shrink eviction (no manual cleanup buttons needed)**: lowering the cache limit clears originals and videos automatically if current usage exceeds the new limit; otherwise the ceiling simply shrinks while keeping cached items.
- **Automatic background pre-warming on mount / first open**:
  - When `.localalbum/thumbs/packs/manifest.json` is present on the volume, Phase 0 syncs immutable **缩略图极速包** (`.tpack + .tidx`, zero-unpack positional `pread`) first without creating tens of thousands of tiny files on flash, then fills only residual loose thumbnails.
  - When an external volume is mounted or opened, a low-priority prefetch worker automatically warms four phases up to an 85% per-way watermark without starving foreground browsing: (1) **face avatars** → (2) **grid thumbnails** → (3) **photo originals** (Wi-Fi/unmetered or USB only) → (4) **video headers & trailing `moov`** (same network guard).
  - Live prewarm status appears inside the settings card while active.
- **Zero-jump grid & foreground priority**:
  - Persistent disk thumbnails plus fixed-aspect grid cells eliminate layout jumping and repeated reloading when browsing remote shares.
  - Foreground opens and visible viewport thumbnails are prioritized ahead of background prefetch over SMB.
- **Offline cached browsing**:
  - Turn on **离线时允许浏览已缓存远程媒体** to keep the indexed list when disconnected and browse cached thumbnails, originals, and video chunks offline.
  - Tapping uncached items (or invoking share / OCR / delete while offline and uncached) shows a clear offline notice.

---

## 7. Backup, Migration & Cold Archive

### 7.1 Backup & Restore (**设置 → 图库与存储 → 数据迁移与备份**)

Tap **导出备份** (Export backup) and choose between:

1. **跨设备便携归档（推荐）** (Cross-device portable archive):
   - Scope by **all media**, **specific folders**, **custom albums**, or **an external volume**, optionally including originals.
   - Unified import (**导入/恢复**) auto-detects portable `.zip` archives and performs a **lossless merge** without wiping existing albums on the target phone.
2. **Full database snapshot**:
   - Exports all media, FTS4, face clusters, and embeddings; restores atomically via staging in a single Room transaction.

### 7.2 Cold Archive (**设置 → 图库与存储 → 外置存储与共享卷**)

- Use **迁移本机照片到外置卷（冷归档）** (or long-press select on Photos → **归档**) to move originals onto a USB drive or NAS while **keeping all tags, face clusters, OCR text, and semantic embeddings searchable**. Unplugging the drive hides portable media; reconnecting brings them back immediately.

---

## 8. Troubleshooting

| Symptom | Cause & fix |
| --- | --- |
| Thumbnails appear after scanning, but People / Semantic progress stays idle | **仅充电时自动运行 AI 分析** is enabled by default. Plug in a charger, or tap **立即在后台分析（忽略本次充电限制）** under **扫描与分析性能**. If **仅由电脑执行 AI 识别** is enabled on the scan root, start the PC companion to run AI |
| Switching to a new `.zip` model didn't update older photos | Tap **前往按阶段重建** in the **AI 插件管理** banner (or open **分析重建**) and tap **重新执行** on the affected stage |
| `.zip` import fails validation | Ensure `manifest.json` is at the archive root, uncompressed payload `<= 2 GiB`, ONNX IR `<= 10`, only standard ONNX domains (`""`, `"ai.onnx"`, `"ai.onnx.ml"`), and no external weight files. See [MODEL_PACKAGE_SPEC.md](MODEL_PACKAGE_SPEC.md) |
| Illustrations or scenic photos skipped face / OCR detection | Check **AI 识别与结果偏好**: change OCR scope to **所有媒体** or set non-photo face filtering to **全部检测** |
| Offline remote item shows `尚未缓存到本地` when tapped | **离线时允许浏览已缓存远程媒体** is active, but that item's original or video chunk has not been cached locally yet. Reconnect to the share to cache it automatically, or raise limits/adjust ratios under **设置 → 图库与存储 → 远程缓存与离线预览** |
| Featured feed repeats similar styles or you want to reset taste learning | Open **推荐偏好象限** on the **精选推荐** screen and drag toward **探索冷门** or **多元混搭** (or double-tap to center); tap **清空浏览与偏好记录** to reset local engagement history |
| Inspecting failed thumbnails or analysis tasks | Open **失败任务** under **设置 → 图库与存储 → 本地目录与扫描 → 扫描控制** to inspect decoded/permission/timeout errors and retry |
