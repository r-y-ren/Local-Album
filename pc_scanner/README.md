# `pc_scanner` — LocalAlbum PC Companion & Portable Library Scanner

Cross-platform offline ONNX AI pipeline, Web console, and LAN/USB phone upgrade service for LocalAlbum. Runs 100% locally with zero cloud uploads and zero media retention.

## Directory Layout

| Path | Responsibility |
| --- | --- |
| [`../LocalAlbum.py`](../LocalAlbum.py) | Native desktop launcher (`--device`, `--port`, `--model-dir`, `--no-browser`) |
| [`../scripts/model_hub.py`](../scripts/model_hub.py) | Hugging Face Model Hub (`renyxin/LocalAlbum-Models`) catalog builder, SHA-256 downloader (`--hf-mirror`), and Model Card generator |
| [`../scripts/start_companion.bat`](../scripts/start_companion.bat) | Windows double-click / CMD one-click launcher (UTF-8 + PowerShell wrapper) |
| [`../scripts/start_companion.ps1`](../scripts/start_companion.ps1) | Windows PowerShell launcher (activates `.venv`, surfaces CUDA & `ffmpeg` paths) |
| [`../scripts/start_companion.sh`](../scripts/start_companion.sh) | Linux / macOS launcher (activates `.venv`, exports pip `nvidia/*/lib` to `LD_LIBRARY_PATH`) |
| [`src/localalbum_scanner/pipeline.py`](src/localalbum_scanner/pipeline.py) | `BatchConfig`, `ScanTuningConfig` (4 presets + 36 options), `SQ8` quantization (`sq8-v1`), `StagePromotionPlanner`, `ImagePipelineRunner` |
| [`src/localalbum_scanner/video_pipeline.py`](src/localalbum_scanner/video_pipeline.py) | Overlapped `ffmpeg`/`ffprobe` keyframe extraction (`ycgco` `setparams` + damaged-audio `-max_error_rate 1.0` resilience), background VAD+ASR, `analyze_prepared_videos_batch`, `shared_batch_rgb_cache` |
| [`src/localalbum_scanner/onnx_backends.py`](src/localalbum_scanner/onnx_backends.py) | Offline ONNX Runtime backends (`xlm-roberta-large-vit-h-14`, `wd-eva02-large-tagger-v3`, `insightface-antelopev2`, `ppocr-v6det-v5rec`, `sensevoice-small-vad`), INT8 ASR CPU offload, VRAM-safe sub-batch caps, `text_package.zip` companion builder |
| [`src/localalbum_scanner/cli.py`](src/localalbum_scanner/cli.py) | CLI subcommands (`scan`, `serve`, `compact`), atomic checkpoint snapshots, graceful pause, async WebP thumbnail workers |
| [`src/localalbum_scanner/web_app.py`](src/localalbum_scanner/web_app.py) | Web console REST & SSE APIs (`/api/console/*`), directory picker, USB ADB reverse, tuning persistence |
| [`src/localalbum_scanner/lan_server.py`](src/localalbum_scanner/lan_server.py) | `/api/lan/v1/` phone AI upgrade endpoints, model package serving & text companion caching |
| [`src/localalbum_scanner/compactor.py`](src/localalbum_scanner/compactor.py) | Portable `.localalbum/` LWW patch compaction & incremental resume state |
| [`src/localalbum_scanner/snapshot_writer.py`](src/localalbum_scanner/snapshot_writer.py) | Sharded NDJSON snapshot writer (`media`, `faces`, `embeddings`, `video_segments`, `fts`, `feature_store`, `analysis_state`) with atomic manifest commit |
| [`src/localalbum_scanner/thumb_packs.py`](src/localalbum_scanner/thumb_packs.py) | Immutable LSM thumbnail packfile writer (`.tpack` + `.tidx` + `manifest.json`) for zero-unpack Android `pread` sync |
| [`src/localalbum_scanner/transport.py`](src/localalbum_scanner/transport.py) & [`lease.py`](src/localalbum_scanner/lease.py) | Local FS / SMB transport & distributed write-lease coordination |
| [`web/static/`](web/static/) | Vanilla HTML/CSS/JS Web console UI (`index.html`, `app.js`, `styles.css`) |
| [`tests/`](tests/) | Unit, pipeline, backend, and Tier 1–5 E2E test suites |

## Setup & Launch

From the repository root (the directory containing `LocalAlbum.py`):

```bash
python3 -m venv .venv
source .venv/bin/activate              # Windows PowerShell: .\.venv\Scripts\Activate.ps1
python -m pip install -e "./pc_scanner[server,imaging]"
python -m pip install -e "./pc_scanner[server,imaging,smb]"  # optional: direct smb:// share scanning
python -m pip install onnxruntime-gpu  # or onnxruntime / onnxruntime-directml
```

Start the companion console:

```bash
# Cross-platform Python entrypoint
python LocalAlbum.py

# Or use the native one-click scripts
./scripts/start_companion.sh           # Linux / macOS
.\scripts\start_companion.ps1          # Windows PowerShell (or double-click scripts\start_companion.bat)
```

Optional CLI subcommands (installed as `localalbum-scanner` or run via `python -m localalbum_scanner.cli`):

- `serve`: start Web console + LAN upgrade server (`LocalAlbum.py` invokes this automatically)
- `scan <library_root> --mode full|incremental`: headless portable library scan
- `compact <library_root>`: fold phone LWW patches back into the portable snapshot

## Architecture Highlights

- **Vector Quantization (`sq8-v1`) & Required Text Companion (`text_package.zip`)**: Stores 8-bit scalar-quantized embeddings (~75% smaller shards & mobile memory footprint). Android semantic search against PC-upgraded libraries **requires the matching `text_package.zip` text companion package on the phone** — auto-served via `/api/lan/v1/models/<spaceId>/text_package.zip`, written to `.localalbum/models/<spaceId>/text_package.zip` during portable/SMB scans, and manually importable under Android **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** (see [PC Companion Guide](../docs/PC_COMPANION_GUIDE.md) and [Android Guide](../docs/ANDROID_GUIDE.md)).
- **CPU/GPU Offload & Micro-Batching**: Quantized INT8 `SenseVoice-Small` + 1-thread `Silero VAD` automatically offload to `CPUExecutionProvider` inside background prefetch threads, freeing GPU VRAM while overlapping audio transcription with batched GPU vision stages (`semantic`, `scene`, `face`, `ocr`).
- **8 GB VRAM Safety & Adaptive GPU Sub-Batching**: Internal per-model sub-batch bounds (`ViT-H/14 <= 8`, `WD-EVA02-Large <= 8` on GPU with automatic halving fallback on OOM, `PP-OCR Det <= 8` on GPU, `ArcFace Rec <= 16`) and capped video micro-batches maximize GPU utilization while preventing Windows WDDM shared-memory thrashing.
- **Checkpoints & Graceful Pause**: Periodic atomic checkpoints (`checkpointInterval`, default `500` items) and **暂停并保存进度** persist completed photos and videos immediately so the next incremental scan resumes seamlessly.

## Offline Model Packages (Hugging Face Model Hub)

Pre-packaged `.zip` bundles (no PyTorch required) are hosted at **[`renyxin/LocalAlbum-Models`](https://huggingface.co/renyxin/LocalAlbum-Models)** ([`pc/` on HF](https://huggingface.co/renyxin/LocalAlbum-Models/tree/main/pc) · [HF-Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/tree/main/pc)). Drop downloaded `.zip` files directly into `dist/model_packages/` (do not extract) or fetch via CLI:

```bash
python3 scripts/model_hub.py list --platform pc --hf-mirror
python3 scripts/model_hub.py download whisper-large-v3-turbo-vad ram-plus-swin-large --out-dir dist/model_packages --hf-mirror
```

Then open **离线 AI 模型 → 保存并热重载模型** in the Web Console. See [PC Companion Guide](../docs/PC_COMPANION_GUIDE.en.md) for the full 12-pack matrix and cross-platform `mobile/{face,scene,ocr}/` compatibility.

## Testing

```bash
PYTHONPATH=pc_scanner/src python3 -m pytest pc_scanner/tests -q
```
