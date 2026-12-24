"""100% offline local ONNX Runtime backends for `pc_scanner`.

Loads validated local model packages (`*.zip` or unpacked directories with
`manifest.json`, matching Android's `MODEL_PACKAGE_SPEC` v1/v2 layout plus PC
offline tagger/ASR packages) and adapts them to `PipelineBackends`:

- `clip_dual_encoder_onnx` (`core:semantic`): CLIP / EVA02-CLIP / OpenCLIP
  (`xlm-roberta-large-vit-h-14`) / SigLIP2 / Chinese-CLIP visual encoder +
  automatic `MODEL_PACKAGE_SPEC` v2 `text_only_companion` ZIP export supporting
  `byte_bpe`, `wordpiece`, and `sentencepiece` (including lossless pruned vocabs).
- `multilabel_tagger_onnx` (`core:scene`): SmilingWolf WD-v3 taggers such as
  `wd-eva02-large-tagger-v3` (448x448 NHWC/NCHW, BGR/RGB, Danbooru general /
  character / rating tags + optional local static EN->ZH tag translation CSV).
- `image_classifier_onnx` (`core:scene`): Standard top-K ONNX scene classifiers.
- `scrfd_arcface_onnx` (`core:face`): SCRFD 5-point detector + ArcFace 112x112
  similarity-aligned recognizer (compatible with `buffalo_l` and `antelopev2`).
- `ppocr_db_ctc_onnx` (`core:ocr`): PP-OCR DBNet detector + CTC recognizer.
- `sensevoice_vad_onnx` (`asr`): Pure-ONNX `Silero VAD` (v4/v5) speech
  segmentation + `SenseVoice-Small` multilingual CTC ASR (zh/en/ja/ko/yue).

Privacy guarantee: zero network calls, zero online/cloud VLM attachment (`vlm=None`).
"""

from __future__ import annotations

import base64
import contextlib
import csv
import io
import json
import logging
import math
import os
import re
import tempfile
import threading
import wave
import zipfile
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterator, Mapping, Sequence

import numpy as np
from PIL import Image, ImageOps

from localalbum_scanner.pipeline import (
    CODEC_FLOAT32_LE,
    EMBEDDING_FORMAT_VERSION,
    FaceDetection,
    OcrResult,
    PipelineBackends,
    SceneResult,
    SemanticResult,
    TextCompanionConfig,
    compute_space_id,
    export_text_companion_package,
)
from localalbum_scanner.video_pipeline import AsrResult, AsrSegment

logger = logging.getLogger(__name__)

# Standard ArcFace 112x112 5-point reference landmarks (left eye, right eye, nose, left mouth, right mouth)
ARCFACE_DST_112 = np.array(
    [
        [38.2946, 51.6963],
        [73.5318, 51.5014],
        [56.0252, 71.7366],
        [41.5493, 92.3655],
        [70.7299, 92.2041],
    ],
    dtype=np.float32,
)

SUPPORTED_ONNX_FAMILIES = frozenset(
    {
        "clip_dual_encoder_onnx",
        "multilabel_tagger_onnx",
        "ram_tagger_onnx",
        "image_classifier_onnx",
        "scrfd_arcface_onnx",
        "ppocr_db_ctc_onnx",
        "sensevoice_vad_onnx",
        "paraformer_vad_onnx",
        "firered_ctc_vad_onnx",
        "whisper_vad_onnx",
    }
)

_SENSEVOICE_CTRL_RE = re.compile(r"<\|[^|]+?\|>")
_ASR_SPECIAL_TOKENS = frozenset({"<blank>", "<s>", "</s>", "<unk>", "<pad>", "<sos>", "<eos>", "<sos/eos>"})

# Normalize slot aliases from Web console / CLI (`core:semantic` -> `semantic`, `video:asr` -> `asr`)
def normalize_slot_name(slot: str) -> str:
    s = (slot or "").strip().lower()
    if s.startswith("core:"):
        s = s[5:]
    elif s.startswith("video:"):
        s = s[6:]
    return s


@dataclass(frozen=True)
class DiscoveredModelPackage:
    path: Path
    is_zip: bool
    slot_id: str
    architecture_family: str
    runtime: str
    provider_id: str
    model_id: str
    display_name: str
    model_version: int
    manifest: dict[str, Any]
    size_bytes: int = 0

    def has_member(self, rel_path: str) -> bool:
        clean = rel_path.lstrip("/").replace("\\", "/")
        if ".." in clean.split("/"):
            return False
        if self.is_zip:
            with zipfile.ZipFile(self.path, "r") as zf:
                return clean in zf.namelist()
        return (self.path / clean).is_file()

    def read_member(self, rel_path: str) -> bytes:
        clean = rel_path.lstrip("/").replace("\\", "/")
        if ".." in clean.split("/"):
            raise ValueError(f"Unsafe model package member path: {rel_path!r}")
        if self.is_zip:
            with zipfile.ZipFile(self.path, "r") as zf:
                return zf.read(clean)
        return (self.path / clean).read_bytes()

    def stat_signature(self) -> tuple[int, int]:
        if self.is_zip:
            st = self.path.stat()
            return int(st.st_size), int(st.st_mtime_ns)
        mpath = self.path / "manifest.json"
        st = mpath.stat() if mpath.is_file() else self.path.stat()
        return int(self.size_bytes), int(st.st_mtime_ns)


@dataclass
class LoadedOnnxBundle:
    backends: PipelineBackends = field(default_factory=PipelineBackends)
    text_packages: dict[str, Path] = field(default_factory=dict)
    loaded: list[dict[str, Any]] = field(default_factory=list)
    skipped: list[dict[str, str]] = field(default_factory=list)
    model_dir: str = ""
    device: str = "cpu"
    available_providers: list[str] = field(default_factory=list)


def default_model_dir() -> Path | None:
    """Locate `<repo>/dist/model_packages` relative to this module or CWD if present."""
    candidates = [
        Path(__file__).resolve().parents[3] / "dist" / "model_packages",
        Path.cwd() / "dist" / "model_packages",
    ]
    for cand in candidates:
        if cand.is_dir():
            return cand
    return None


def select_execution_providers(
    device: str,
    available_providers: Sequence[str],
) -> list[str]:
    """Map requested CLI device to ordered ONNX Runtime providers supported on host."""
    avail = list(available_providers)
    avail_set = set(avail)
    dev = (device or "cpu").strip().lower()
    preferred_map = {
        "cuda": ["CUDAExecutionProvider", "CPUExecutionProvider"],
        "directml": ["DmlExecutionProvider", "CPUExecutionProvider"],
        "mps": ["CoreMLExecutionProvider", "CPUExecutionProvider"],
        "cpu": ["CPUExecutionProvider"],
    }
    preferred = preferred_map.get(dev, ["CPUExecutionProvider"])
    chosen = [p for p in preferred if p in avail_set]
    if chosen:
        return chosen
    if "CPUExecutionProvider" in avail_set:
        return ["CPUExecutionProvider"]
    return avail[:1] if avail else ["CPUExecutionProvider"]


def _dir_size_bytes(directory: Path) -> int:
    total = 0
    for f in directory.rglob("*"):
        if f.is_file():
            try:
                total += f.stat().st_size
            except OSError:
                pass
    return total


def _read_manifest_from_path(entry: Path) -> DiscoveredModelPackage | None:
    is_zip = entry.is_file() and entry.suffix.lower() == ".zip"
    if not is_zip and not (entry.is_dir() and (entry / "manifest.json").is_file()):
        return None
    try:
        if is_zip:
            with zipfile.ZipFile(entry, "r") as zf:
                if "manifest.json" not in zf.namelist():
                    return None
                raw = json.loads(zf.read("manifest.json").decode("utf-8"))
            size_bytes = int(entry.stat().st_size)
        else:
            raw = json.loads((entry / "manifest.json").read_text(encoding="utf-8"))
            size_bytes = _dir_size_bytes(entry)
    except Exception as exc:
        logger.warning("Skipping unreadable model package %s: %s", entry.name, exc)
        return None
    if not isinstance(raw, dict):
        return None
    slot_id = normalize_slot_name(str(raw.get("slotId") or ""))
    family = str(raw.get("architectureFamily") or "").strip().lower()
    runtime = str(raw.get("runtime") or "").strip().lower()
    provider_id = str(raw.get("providerId") or "").strip()
    model_id = str(raw.get("modelId") or entry.stem).strip()
    display_name = str(raw.get("displayName") or model_id).strip()
    model_version = int(raw.get("modelVersion") or 1)
    if not slot_id or not family or not provider_id:
        return None
    return DiscoveredModelPackage(
        path=entry,
        is_zip=is_zip,
        slot_id=slot_id,
        architecture_family=family,
        runtime=runtime,
        provider_id=provider_id,
        model_id=model_id,
        display_name=display_name,
        model_version=model_version,
        manifest=raw,
        size_bytes=size_bytes,
    )


def list_all_model_packages(model_dir: Path | str) -> list[dict[str, Any]]:
    """Return metadata for every `.zip` / unpacked package discovered in `model_dir`."""
    root = Path(model_dir).expanduser().resolve(strict=False)
    if not root.is_dir():
        return []
    items: list[dict[str, Any]] = []
    for entry in sorted(root.iterdir(), key=lambda p: p.name):
        pkg = _read_manifest_from_path(entry)
        if pkg is None:
            continue
        supported = pkg.runtime == "onnx" and pkg.architecture_family in SUPPORTED_ONNX_FAMILIES
        mode = str(pkg.manifest.get("mode") or "").strip().lower()
        if pkg.architecture_family == "clip_dual_encoder_onnx" and mode == "text_only_companion":
            supported = False
            reason = "text_only_companion package (for phone search, missing visual encoder)"
        elif not supported:
            reason = f"unsupported runtime={pkg.runtime!r} family={pkg.architecture_family!r}"
        else:
            reason = ""
        contract = pkg.manifest.get("contract") or {}
        files = pkg.manifest.get("files") or {}
        items.append(
            {
                "fileName": entry.name,
                "path": str(entry),
                "isZip": pkg.is_zip,
                "sizeBytes": pkg.size_bytes,
                "slotId": pkg.slot_id,
                "modelId": pkg.model_id,
                "providerId": pkg.provider_id,
                "displayName": pkg.display_name,
                "modelVersion": pkg.model_version,
                "runtime": pkg.runtime,
                "architectureFamily": pkg.architecture_family,
                "supported": supported,
                "reason": reason,
                "embeddingDim": contract.get("embeddingDim"),
                "imageSize": contract.get("imageSize") or contract.get("detInputSize"),
                "tokenizerType": contract.get("tokenizerType")
                or ("byte_bpe" if pkg.architecture_family == "clip_dual_encoder_onnx" else None),
                "hasTextModel": bool(files.get("textModel")),
            }
        )
    return items


def discover_model_packages(
    model_dir: Path | str,
    *,
    semantic_model: str | None = None,
    selected_models: Mapping[str, str] | None = None,
    disabled_slots: Sequence[str] | set[str] | None = None,
) -> tuple[dict[str, DiscoveredModelPackage], list[dict[str, str]]]:
    """Scan `model_dir` for offline ONNX model packages and pick one package per slot.

    - `selected_models` maps normalized slot names (`semantic`, `scene`, `face`, `ocr`, `asr`)
      or full IDs (`core:semantic`, `video:asr`) to a preferred `modelId`, `providerId`, or filename.
    - Passing `"none"` / `"off"` / `"disabled"` or listing a slot in `disabled_slots` disables it.
    - When multiple semantic CLIP packages exist and none is pinned, selects the package with
      the largest `embeddingDim` (then `imageSize`, then `modelVersion`).
    """
    root = Path(model_dir).expanduser().resolve(strict=False)
    if not root.is_dir():
        return {}, [{"package": str(root), "reason": "model directory does not exist"}]

    prefs: dict[str, str] = {}
    if selected_models:
        for k, v in selected_models.items():
            norm_k = normalize_slot_name(k)
            val = str(v or "").strip()
            if norm_k and val:
                prefs[norm_k] = val
    if semantic_model and semantic_model.strip():
        prefs["semantic"] = semantic_model.strip()

    disabled = {normalize_slot_name(s) for s in (disabled_slots or ()) if s}
    for k, v in list(prefs.items()):
        if v.lower() in ("none", "off", "disabled"):
            disabled.add(k)

    candidates: dict[str, list[DiscoveredModelPackage]] = {}
    skipped: list[dict[str, str]] = []

    for entry in sorted(root.iterdir(), key=lambda p: p.name):
        pkg = _read_manifest_from_path(entry)
        if pkg is None:
            continue
        mode = str(pkg.manifest.get("mode") or "").strip().lower()
        if pkg.architecture_family == "clip_dual_encoder_onnx" and mode == "text_only_companion":
            skipped.append(
                {"package": entry.name, "reason": "text_only_companion (no visual encoder)"}
            )
            continue
        if pkg.runtime != "onnx" or pkg.architecture_family not in SUPPORTED_ONNX_FAMILIES:
            skipped.append(
                {
                    "package": entry.name,
                    "reason": f"unsupported runtime={pkg.runtime!r} family={pkg.architecture_family!r}",
                }
            )
            continue
        candidates.setdefault(pkg.slot_id, []).append(pkg)

    selected: dict[str, DiscoveredModelPackage] = {}

    for slot_id, pkgs in candidates.items():
        if slot_id in disabled:
            for p in pkgs:
                skipped.append({"package": p.path.name, "reason": f"slot {slot_id} disabled"})
            continue

        wanted = prefs.get(slot_id, "").strip().lower()
        if wanted and wanted != "auto":
            matched = [
                p
                for p in pkgs
                if wanted
                in (
                    p.model_id.lower(),
                    p.provider_id.lower(),
                    p.path.stem.lower(),
                    p.path.name.lower(),
                )
            ]
            if matched:
                selected[slot_id] = matched[0]
                for other in pkgs:
                    if other is not matched[0]:
                        skipped.append(
                            {
                                "package": other.path.name,
                                "reason": f"replaced by preferred {slot_id} model {matched[0].model_id}",
                            }
                        )
                continue
            skipped.append(
                {
                    "package": f"[{slot_id}]",
                    "reason": f"preferred model {wanted!r} not found in {root.name}; auto-selecting",
                }
            )

        if slot_id == "semantic":
            ordered = sorted(
                pkgs,
                key=lambda p: (
                    int((p.manifest.get("contract") or {}).get("embeddingDim") or 0),
                    int((p.manifest.get("contract") or {}).get("imageSize") or 0),
                    p.model_version,
                    p.model_id,
                ),
                reverse=True,
            )
        elif slot_id == "scene":
            # Prefer rich multi-label tagger (WD-v3 / RAM++) over basic classifier
            ordered = sorted(
                pkgs,
                key=lambda p: (
                    2 if p.architecture_family in ("multilabel_tagger_onnx", "ram_tagger_onnx") else 0,
                    p.model_version,
                    p.model_id,
                ),
                reverse=True,
            )
        else:
            ordered = sorted(pkgs, key=lambda p: (p.model_version, p.model_id), reverse=True)
        selected[slot_id] = ordered[0]
        for other in ordered[1:]:
            skipped.append(
                {
                    "package": other.path.name,
                    "reason": f"superseded by {ordered[0].model_id}",
                }
            )
    return selected, skipped


def _l2_normalize(vec: np.ndarray) -> np.ndarray:
    arr = np.asarray(vec, dtype=np.float32).reshape(-1)
    norm = float(np.linalg.norm(arr))
    if norm > 1e-12 and math.isfinite(norm):
        return arr / norm
    return arr


_BATCH_RGB_CACHE_TLS = threading.local()


def _get_batch_rgb_cache() -> Mapping[Path, Image.Image] | None:
    return getattr(_BATCH_RGB_CACHE_TLS, "current", None)


@contextlib.contextmanager
def shared_batch_rgb_cache(images: Mapping[Path, Image.Image] | None = None) -> Iterator[dict[Path, Image.Image]]:
    """Bind a batch-scoped decoded RGB image map to the current thread."""
    prev = getattr(_BATCH_RGB_CACHE_TLS, "current", None)
    cache: dict[Path, Image.Image] = dict(images) if images else {}
    _BATCH_RGB_CACHE_TLS.current = cache
    try:
        yield cache
    finally:
        _BATCH_RGB_CACHE_TLS.current = prev


def _map_preprocess(fn: Any, paths: Sequence[Path], max_workers: int = 4) -> list[Any]:
    n = len(paths)
    if n <= 1:
        return [fn(Path(p)) for p in paths]
    workers = max(1, min(int(max_workers), n))
    if workers <= 1:
        return [fn(Path(p)) for p in paths]
    with ThreadPoolExecutor(max_workers=workers) as pool:
        return list(pool.map(lambda p: fn(Path(p)), paths))


def _open_rgb_image(
    image_path: Path,
    max_dim: int | None = None,
    *,
    rgb_cache: Mapping[Path, Image.Image] | None = None,
) -> Image.Image:
    cache = rgb_cache if rgb_cache is not None else _get_batch_rgb_cache()
    cached = cache.get(image_path) if cache else None
    if cached is not None:
        img = cached
    else:
        with Image.open(image_path) as raw:
            img = ImageOps.exif_transpose(raw)
            if img.mode in ("RGBA", "LA") or (img.mode == "P" and "transparency" in img.info):
                rgba = img.convert("RGBA")
                bg = Image.new("RGBA", rgba.size, (255, 255, 255, 255))
                img = Image.alpha_composite(bg, rgba).convert("RGB")
            elif img.mode != "RGB":
                img = img.convert("RGB")
            else:
                img = img.copy()
    if max_dim is not None and max(img.width, img.height) > max_dim:
        scale = max_dim / float(max(img.width, img.height))
        new_w = max(1, int(round(img.width * scale)))
        new_h = max(1, int(round(img.height * scale)))
        img = img.resize((new_w, new_h), Image.Resampling.BILINEAR)
    return img


_ORT_DLLS_PRELOADED = False


def _ensure_ort_dlls(ort: Any) -> None:
    global _ORT_DLLS_PRELOADED
    if _ORT_DLLS_PRELOADED:
        return
    if hasattr(ort, "preload_dlls"):
        try:
            ort.preload_dlls()
        except Exception:
            logger.debug("onnxruntime.preload_dlls() failed; continuing", exc_info=True)
    _ORT_DLLS_PRELOADED = True


def _make_ort_cpu_session(
    ort: Any,
    model_bytes: bytes,
    *,
    intra_threads: int = 1,
    inter_threads: int = 1,
) -> Any:
    _ensure_ort_dlls(ort)
    opts = ort.SessionOptions()
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    try:
        opts.intra_op_num_threads = max(1, int(intra_threads))
        opts.inter_op_num_threads = max(1, int(inter_threads))
    except Exception:
        pass
    return ort.InferenceSession(model_bytes, sess_options=opts, providers=["CPUExecutionProvider"])


def _make_ort_session(ort: Any, model_bytes: bytes, providers: Sequence[str]) -> Any:
    _ensure_ort_dlls(ort)
    opts = ort.SessionOptions()
    opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    resolved_providers: list[Any] = []
    for p in providers:
        if p == "CUDAExecutionProvider":
            resolved_providers.append(
                (
                    "CUDAExecutionProvider",
                    {
                        "cudnn_conv_algo_search": "HEURISTIC",
                        "arena_extend_strategy": "kSameAsRequested",
                        "do_copy_in_default_stream": "1",
                    },
                )
            )
        else:
            resolved_providers.append(p)
    try:
        return ort.InferenceSession(model_bytes, sess_options=opts, providers=resolved_providers)
    except TypeError:
        return ort.InferenceSession(model_bytes, sess_options=opts, providers=list(providers))


# ---------------------------------------------------------------------------
# Pure-NumPy Geometry, Tagger, OCR & Audio Helpers (tested without onnxruntime)
# ---------------------------------------------------------------------------


def parse_wd_tags_csv(csv_text: str) -> list[tuple[str, int]]:
    """Parse SmilingWolf `selected_tags.csv` into `[(tag_name, category_id), ...]`.

    Standard Danbooru categories: 9=rating, 0=general, 4=character.
    Also accepts plain newline-separated `labels.txt` as fallback (`category=0`).
    """
    lines = [ln for ln in csv_text.splitlines() if ln.strip()]
    if not lines:
        return []
    first = lines[0].lower()
    if "," in first and ("name" in first or "tag_id" in first):
        reader = csv.DictReader(io.StringIO(csv_text))
        out: list[tuple[str, int]] = []
        for row in reader:
            name = (row.get("name") or "").strip()
            if not name:
                continue
            try:
                cat = int(row.get("category") or 0)
            except (TypeError, ValueError):
                cat = 0
            out.append((name, cat))
        return out
    # Plain lines or two-column CSV without header
    out_plain: list[tuple[str, int]] = []
    for ln in lines:
        if "," in ln:
            parts = [p.strip() for p in ln.split(",")]
            if len(parts) >= 3 and parts[0].isdigit():
                try:
                    cat = int(parts[2])
                except ValueError:
                    cat = 0
                out_plain.append((parts[1], cat))
                continue
        out_plain.append((ln.strip(), 0))
    return out_plain


def parse_tag_translations_csv(csv_text: str) -> dict[str, list[str]]:
    """Parse a static local EN->ZH Danbooru tag translation CSV (`en_tag,zh_tag`).

    Multiple Chinese aliases separated by `|` / `/` / `;` are split cleanly.
    Normalizes lookup keys by lowercasing and mapping spaces to underscores.
    """
    mapping: dict[str, list[str]] = {}
    reader = csv.reader(io.StringIO(csv_text))
    for row_idx, row in enumerate(reader):
        if len(row) < 2:
            continue
        en_raw = row[0].strip()
        zh_raw = row[1].strip()
        if not en_raw or not zh_raw:
            continue
        if row_idx == 0 and en_raw.lower() in ("en", "en_tag", "tag", "name", "english"):
            continue
        key = en_raw.lower().replace(" ", "_")
        aliases = [
            tok.strip()
            for tok in re.split(r"[|/；;]", zh_raw)
            if tok.strip()
        ]
        if aliases:
            existing = mapping.setdefault(key, [])
            for a in aliases:
                if a not in existing:
                    existing.append(a)
    return mapping


_WD_PHOTO_TAGS = frozenset(
    {
        "photo_(medium)",
        "photorealistic",
        "realistic",
        "cellphone_photo",
    }
)
_WD_COMIC_TAGS = frozenset(
    {
        "comic",
        "4koma",
        "silent_comic",
        "multiple_4koma",
        "left-to-right_manga",
        "square_4koma",
        "manga_cover",
        "western_comics_(style)",
        "segmented_comic",
    }
)
_WD_ILLUSTRATION_STYLE_TAGS = frozenset(
    {
        "anime_coloring",
        "2d",
        "lineart",
        "sketch",
        "chibi",
        "flat_color",
        "traditional_media",
        "watercolor_(medium)",
        "colored_pencil_(medium)",
        "marker_(medium)",
        "graphite_(medium)",
        "ink_(medium)",
        "acrylic_paint_(medium)",
        "pastel_(medium)",
        "painting_(medium)",
        "millipen_(medium)",
        "nib_pen_(medium)",
        "ballpoint_pen_(medium)",
        "watercolor_pencil_(medium)",
        "calligraphy_brush_(medium)",
    }
)


def _default_wd_tag_translations_path() -> Path | None:
    """Return built-in Danbooru EN->ZH translation CSV packaged with `localalbum_scanner`, if present."""
    candidate = Path(__file__).resolve().parent / "data" / "wd_tag_translations_zh.csv"
    return candidate if candidate.is_file() else None


def decode_wd_tagger_probs(
    raw_scores: np.ndarray,
    tags: Sequence[tuple[str, int]],
    *,
    general_threshold: float = 0.35,
    character_threshold: float = 0.85,
    max_tags: int = 32,
    include_rating: bool = True,
    apply_sigmoid: bool | None = None,
    translations: Mapping[str, Sequence[str]] | None = None,
) -> SceneResult:
    """Convert raw WD-tagger predictions into a `SceneResult` with optional ZH tags."""
    vec = np.asarray(raw_scores, dtype=np.float32).reshape(-1)
    n = min(vec.size, len(tags))
    if n == 0:
        return SceneResult()
    vec = vec[:n]
    need_sig = (
        bool(apply_sigmoid)
        if apply_sigmoid is not None
        else bool(np.min(vec) < -1e-4 or np.max(vec) > 1.0 + 1e-4)
    )
    if need_sig:
        clipped = np.clip(vec, -40.0, 40.0)
        probs = 1.0 / (1.0 + np.exp(-clipped))
    else:
        probs = np.clip(vec, 0.0, 1.0)

    ratings: list[tuple[str, float]] = []
    characters: list[tuple[str, float]] = []
    generals: list[tuple[str, float]] = []
    prob_by_name: dict[str, float] = {}

    for idx in range(n):
        name, cat = tags[idx]
        p = float(probs[idx])
        if cat == 9:
            ratings.append((name, p))
        elif cat == 4:
            if p >= character_threshold:
                characters.append((name, p))
        else:
            key = name.lower().replace(" ", "_")
            prev_p = prob_by_name.get(key)
            if prev_p is None or p > prev_p:
                prob_by_name[key] = p
            if p >= general_threshold:
                generals.append((name, p))

    ratings.sort(key=lambda kv: kv[1], reverse=True)
    characters.sort(key=lambda kv: kv[1], reverse=True)
    generals.sort(key=lambda kv: kv[1], reverse=True)

    rating_zh_map = {
        "general": "全年龄",
        "sensitive": "轻微敏感",
        "questionable": "边缘敏感",
        "explicit": "成人限制",
    }

    labels: list[str] = []
    seen: set[str] = set()

    def _push(tok: str) -> None:
        cleaned = tok.strip()
        if cleaned and cleaned not in seen:
            seen.add(cleaned)
            labels.append(cleaned)

    top_rating = ratings[0] if ratings else None
    if include_rating and top_rating is not None:
        r_name = top_rating[0].lower().replace(" ", "_")
        _push(f"rating:{r_name}")
        if r_name in rating_zh_map:
            _push(rating_zh_map[r_name])

    picked = characters[: max(1, max_tags // 3)] + generals
    picked = picked[:max_tags]
    for raw_name, _score in picked:
        key = raw_name.lower().replace(" ", "_")
        # Preserve human-readable English tag (replace `_` with space except emoticons like `^_^`)
        pretty_en = raw_name if len(raw_name) <= 3 else raw_name.replace("_", " ")
        _push(pretty_en)
        if translations:
            for zh in translations.get(key, ()):
                _push(zh)

    if not labels:
        return SceneResult()

    top_conf = max(
        (s for _, s in (characters[:1] + generals[:1])),
        default=(top_rating[1] if top_rating else 0.0),
    )
    scene_type = (
        (generals[0][0].replace("_", " ") if generals else None)
        or (characters[0][0].replace("_", " ") if characters else None)
        or (f"rating:{top_rating[0]}" if top_rating else None)
    )
    # Classify domain explicitly from style/realism signals (never treat generic tag count as illustration)
    gen_keys = {g[0].lower().replace(" ", "_") for g in generals}
    has_style_illustration = bool(gen_keys & _WD_ILLUSTRATION_STYLE_TAGS)
    has_comic = bool(gen_keys & _WD_COMIC_TAGS)
    if "cosplay" in gen_keys or prob_by_name.get("cosplay", 0.0) >= 0.35:
        media_domain = "cosplay"
    elif (gen_keys & _WD_PHOTO_TAGS) or (
        (
            prob_by_name.get("photorealistic", 0.0) >= 0.20
            or prob_by_name.get("realistic", 0.0) >= 0.28
        )
        and not characters
        and not has_style_illustration
        and not has_comic
    ):
        media_domain = "photo"
    elif has_comic:
        media_domain = "comic"
    elif characters or has_style_illustration:
        media_domain = "illustration"
    else:
        media_domain = None

    return SceneResult(
        scene_type=scene_type,
        media_domain=media_domain,
        labels=labels,
        confidence=float(top_conf),
    )


def scrfd_nms(boxes: np.ndarray, scores: np.ndarray, iou_threshold: float = 0.4) -> list[int]:
    """Greedy NMS over `[N, 4]` xyxy boxes."""
    if boxes.size == 0 or scores.size == 0:
        return []
    x1 = boxes[:, 0]
    y1 = boxes[:, 1]
    x2 = boxes[:, 2]
    y2 = boxes[:, 3]
    areas = np.maximum(0.0, x2 - x1) * np.maximum(0.0, y2 - y1)
    order = np.argsort(scores)[::-1]
    keep: list[int] = []
    while order.size > 0:
        idx = int(order[0])
        keep.append(idx)
        if order.size == 1:
            break
        rest = order[1:]
        xx1 = np.maximum(x1[idx], x1[rest])
        yy1 = np.maximum(y1[idx], y1[rest])
        xx2 = np.minimum(x2[idx], x2[rest])
        yy2 = np.minimum(y2[idx], y2[rest])
        inter = np.maximum(0.0, xx2 - xx1) * np.maximum(0.0, yy2 - yy1)
        union = areas[idx] + areas[rest] - inter
        iou = np.where(union > 1e-6, inter / union, 0.0)
        order = rest[iou <= iou_threshold]
    return keep


def decode_scrfd_outputs(
    outputs: Sequence[np.ndarray],
    *,
    input_size: int,
    strides: Sequence[int] = (8, 16, 32),
    num_anchors: int = 2,
    det_scale: float = 1.0,
    orig_width: int = 640,
    orig_height: int = 640,
    conf_threshold: float = 0.5,
    nms_threshold: float = 0.4,
    max_faces: int = 8,
) -> list[tuple[np.ndarray, float, np.ndarray | None]]:
    """Decode SCRFD multi-stride ONNX outputs into `(box_xyxy_px, score, kps_5x2_px)`."""
    fmc = len(strides)
    if len(outputs) not in (fmc * 2, fmc * 3):
        raise ValueError(f"Expected {fmc * 2} or {fmc * 3} SCRFD outputs, got {len(outputs)}")
    has_kps = len(outputs) == fmc * 3

    all_boxes: list[np.ndarray] = []
    all_scores: list[np.ndarray] = []
    all_kps: list[np.ndarray] = []

    for idx, stride in enumerate(strides):
        scores = np.asarray(outputs[idx], dtype=np.float32).reshape(-1)
        bbox_preds = np.asarray(outputs[idx + fmc], dtype=np.float32).reshape(-1, 4) * float(stride)
        kps_preds = (
            np.asarray(outputs[idx + fmc * 2], dtype=np.float32).reshape(-1, 10) * float(stride)
            if has_kps
            else None
        )
        feat_h = input_size // stride
        feat_w = input_size // stride
        ys, xs = np.mgrid[:feat_h, :feat_w]
        centers = np.stack([xs, ys], axis=-1).reshape(-1, 2).astype(np.float32) * float(stride)
        if num_anchors > 1:
            centers = np.repeat(centers, num_anchors, axis=0)
        if centers.shape[0] != scores.shape[0]:
            continue

        pos = np.where(scores >= conf_threshold)[0]
        if pos.size == 0:
            continue
        c_pos = centers[pos]
        b_pos = bbox_preds[pos]
        decoded_boxes = np.stack(
            [
                c_pos[:, 0] - b_pos[:, 0],
                c_pos[:, 1] - b_pos[:, 1],
                c_pos[:, 0] + b_pos[:, 2],
                c_pos[:, 1] + b_pos[:, 3],
            ],
            axis=-1,
        ) / max(det_scale, 1e-6)
        decoded_boxes[:, 0::2] = np.clip(decoded_boxes[:, 0::2], 0.0, float(orig_width))
        decoded_boxes[:, 1::2] = np.clip(decoded_boxes[:, 1::2], 0.0, float(orig_height))
        all_boxes.append(decoded_boxes)
        all_scores.append(scores[pos])
        if kps_preds is not None:
            kp_pos = kps_preds[pos].reshape(-1, 5, 2)
            decoded_kps = (c_pos[:, None, :] + kp_pos) / max(det_scale, 1e-6)
            all_kps.append(decoded_kps)

    if not all_boxes:
        return []
    boxes_cat = np.concatenate(all_boxes, axis=0)
    scores_cat = np.concatenate(all_scores, axis=0)
    kps_cat = np.concatenate(all_kps, axis=0) if all_kps else None

    keep = scrfd_nms(boxes_cat, scores_cat, iou_threshold=nms_threshold)[:max_faces]
    results: list[tuple[np.ndarray, float, np.ndarray | None]] = []
    for k in keep:
        b = boxes_cat[k]
        if (b[2] - b[0]) < 2.0 or (b[3] - b[1]) < 2.0:
            continue
        kp = kps_cat[k] if kps_cat is not None else None
        results.append((b, float(scores_cat[k]), kp))
    return results


def estimate_similarity_transform(src_pts: np.ndarray, dst_pts: np.ndarray) -> np.ndarray:
    """Umeyama 2D similarity transform mapping `src_pts` (N,2) -> `dst_pts` (N,2). Returns `(2,3)` affine matrix."""
    src = np.asarray(src_pts, dtype=np.float64)
    dst = np.asarray(dst_pts, dtype=np.float64)
    num = src.shape[0]
    src_mean = src.mean(axis=0)
    dst_mean = dst.mean(axis=0)
    src_demean = src - src_mean
    dst_demean = dst - dst_mean
    cov = (dst_demean.T @ src_demean) / float(num)
    d = np.ones((2,), dtype=np.float64)
    if np.linalg.det(cov) < 0:
        d[1] = -1.0
    u, s, vt = np.linalg.svd(cov)
    rank = np.linalg.matrix_rank(cov)
    if rank == 0:
        return np.array([[1.0, 0.0, 0.0], [0.0, 1.0, 0.0]], dtype=np.float32)
    if rank == 1:
        if np.linalg.det(u) * np.linalg.det(vt) > 0:
            rot = u @ vt
        else:
            d_fix = d.copy()
            d_fix[1] = -1.0
            rot = u @ np.diag(d_fix) @ vt
    else:
        rot = u @ np.diag(d) @ vt
    var_src = float(np.sum(src_demean ** 2) / float(num))
    scale = float(np.dot(s, d) / var_src) if var_src > 1e-12 else 1.0
    trans = dst_mean - scale * (rot @ src_mean)
    mat = np.zeros((2, 3), dtype=np.float32)
    mat[:, :2] = (scale * rot).astype(np.float32)
    mat[:, 2] = trans.astype(np.float32)
    return mat


def _align_face_crop(
    rgb_img: Image.Image,
    box_xyxy: np.ndarray,
    kps_5x2: np.ndarray | None,
    rec_size: int = 112,
) -> Image.Image:
    if kps_5x2 is not None and kps_5x2.shape == (5, 2) and np.all(np.isfinite(kps_5x2)):
        dst = ARCFACE_DST_112 * (float(rec_size) / 112.0)
        try:
            import cv2  # type: ignore

            mat, _ = cv2.estimateAffinePartial2D(
                kps_5x2.astype(np.float32),
                dst.astype(np.float32),
                method=cv2.LMEDS,
            )
            if mat is not None:
                warped = cv2.warpAffine(
                    np.asarray(rgb_img),
                    mat,
                    (rec_size, rec_size),
                    flags=cv2.INTER_LINEAR,
                    borderMode=cv2.BORDER_CONSTANT,
                    borderValue=(0, 0, 0),
                )
                return Image.fromarray(warped, mode="RGB")
        except ImportError:
            pass
        fwd = estimate_similarity_transform(kps_5x2, dst)
        fwd_3x3 = np.vstack([fwd.astype(np.float64), [0.0, 0.0, 1.0]])
        try:
            inv = np.linalg.inv(fwd_3x3)
            coeffs = (inv[0, 0], inv[0, 1], inv[0, 2], inv[1, 0], inv[1, 1], inv[1, 2])
            return rgb_img.transform(
                (rec_size, rec_size),
                Image.Transform.AFFINE,
                coeffs,
                resample=Image.Resampling.BILINEAR,
            )
        except np.linalg.LinAlgError:
            pass

    x1, y1, x2, y2 = [int(round(v)) for v in box_xyxy]
    x1 = max(0, min(rgb_img.width - 1, x1))
    y1 = max(0, min(rgb_img.height - 1, y1))
    x2 = max(x1 + 1, min(rgb_img.width, x2))
    y2 = max(y1 + 1, min(rgb_img.height, y2))
    return rgb_img.crop((x1, y1, x2, y2)).resize((rec_size, rec_size), Image.Resampling.BILINEAR)


def ctc_decode(
    logits_txc: np.ndarray,
    char_dict: Sequence[str],
    *,
    blank_index: int = 0,
    append_trailing_space: bool = True,
) -> tuple[str, float]:
    """Greedy CTC decode matching Android `ImportedPpOcrDbCtcProvider.ctcDecode`."""
    arr = np.asarray(logits_txc, dtype=np.float32)
    if arr.ndim != 2 or arr.shape[0] == 0 or arr.shape[1] == 0 or not char_dict:
        return "", 0.0
    indices = np.argmax(arr, axis=1)
    max_vals = arr[np.arange(arr.shape[0]), indices]
    dict_len = len(char_dict)
    chars: list[str] = []
    confs: list[float] = []
    prev = -1
    for t_idx in range(indices.shape[0]):
        cls_idx = int(indices[t_idx])
        if cls_idx != blank_index and cls_idx != prev:
            dict_idx = cls_idx if cls_idx < blank_index else cls_idx - 1
            if 0 <= dict_idx < dict_len:
                chars.append(char_dict[dict_idx])
                confs.append(float(max_vals[t_idx]))
            elif append_trailing_space and dict_idx == dict_len:
                chars.append(" ")
                confs.append(float(max_vals[t_idx]))
        prev = cls_idx
    text = "".join(chars).strip()
    if not text or not confs:
        return "", 0.0
    raw_conf = float(np.mean(confs))
    conf = raw_conf if 0.0 <= raw_conf <= 1.0 else float(1.0 / (1.0 + math.exp(-max(-20.0, min(20.0, raw_conf)))))
    return text, conf


def _extract_db_boxes(
    prob_map: np.ndarray,
    orig_w: int,
    orig_h: int,
    *,
    thresh: float = 0.2,
    box_thresh: float = 0.45,
    unclip_ratio: float = 1.4,
    max_regions: int = 64,
) -> list[tuple[int, int, int, int]]:
    """Extract sorted `(x1, y1, x2, y2)` text boxes from a DBNet `[H, W]` probability map."""
    map_h, map_w = prob_map.shape
    mask = (prob_map > thresh).astype(np.uint8)
    if not np.any(mask):
        return []
    scale_x = orig_w / float(map_w)
    scale_y = orig_h / float(map_h)
    boxes: list[tuple[int, int, int, int]] = []

    try:
        import cv2  # type: ignore

        contours, _ = cv2.findContours(mask, cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
        for cnt in contours:
            if len(cnt) < 3:
                continue
            bx, by, bw, bh = cv2.boundingRect(cnt)
            if bw < 3 or bh < 3:
                continue
            region_probs = prob_map[by : by + bh, bx : bx + bw]
            region_mask = mask[by : by + bh, bx : bx + bw] > 0
            score = float(region_probs[region_mask].mean()) if np.any(region_mask) else 0.0
            if score < box_thresh:
                continue
            pad_x = int(round(min(bw, bh) * (unclip_ratio - 1.0) * 0.5))
            pad_y = int(round(min(bw, bh) * (unclip_ratio - 1.0) * 0.6))
            x1 = max(0, int(round((bx - pad_x) * scale_x)))
            y1 = max(0, int(round((by - pad_y) * scale_y)))
            x2 = min(orig_w, int(round((bx + bw + pad_x) * scale_x)))
            y2 = min(orig_h, int(round((by + bh + pad_y) * scale_y)))
            if (x2 - x1) >= 6 and (y2 - y1) >= 6:
                boxes.append((x1, y1, x2, y2))
    except ImportError:
        row_has = np.where(mask.any(axis=1))[0]
        if row_has.size > 0:
            splits = np.where(np.diff(row_has) > 2)[0] + 1
            for band in np.split(row_has, splits):
                by, by2 = int(band[0]), int(band[-1]) + 1
                cols = np.where(mask[by:by2].any(axis=0))[0]
                if cols.size < 3 or (by2 - by) < 3:
                    continue
                bx, bx2 = int(cols[0]), int(cols[-1]) + 1
                score = float(prob_map[by:by2, bx:bx2][mask[by:by2, bx:bx2] > 0].mean())
                if score < box_thresh:
                    continue
                x1 = max(0, int(round(bx * scale_x)))
                y1 = max(0, int(round(by * scale_y)))
                x2 = min(orig_w, int(round(bx2 * scale_x)))
                y2 = min(orig_h, int(round(by2 * scale_y)))
                if (x2 - x1) >= 6 and (y2 - y1) >= 6:
                    boxes.append((x1, y1, x2, y2))

    boxes.sort(key=lambda b: (b[1] // 16, b[0]))
    return boxes[:max_regions]


def _order_quad_clockwise(pts: np.ndarray) -> np.ndarray:
    """Order 4 quad points `(4, 2)` clockwise as `[tl, tr, br, bl]`."""
    rect = np.zeros((4, 2), dtype=np.float32)
    sums = pts.sum(axis=1)
    diffs = np.diff(pts, axis=1).reshape(-1)
    rect[0] = pts[int(np.argmin(sums))]   # top-left
    rect[2] = pts[int(np.argmax(sums))]   # bottom-right
    rect[1] = pts[int(np.argmin(diffs))]  # top-right
    rect[3] = pts[int(np.argmax(diffs))]  # bottom-left
    return rect


def _crop_db_regions(
    prob_map: np.ndarray,
    img: Image.Image,
    *,
    thresh: float = 0.2,
    box_thresh: float = 0.45,
    unclip_ratio: float = 1.4,
    max_regions: int = 64,
) -> list[Image.Image]:
    """Extract sorted text crops from `prob_map`, rectifying tilted text lines with `minAreaRect`."""
    orig_w, orig_h = img.size
    if orig_w <= 0 or orig_h <= 0:
        return []
    map_h, map_w = prob_map.shape
    mask = (prob_map > thresh).astype(np.uint8)
    if not np.any(mask):
        return []

    try:
        import cv2  # type: ignore
    except ImportError:
        crops: list[Image.Image] = []
        for x1, y1, x2, y2 in _extract_db_boxes(
            prob_map,
            orig_w,
            orig_h,
            thresh=thresh,
            box_thresh=box_thresh,
            unclip_ratio=unclip_ratio,
            max_regions=max_regions,
        ):
            crop = img.crop((x1, y1, x2, y2))
            if crop.size[0] > 0 and crop.size[1] > 0:
                crops.append(crop)
        return crops

    scale_x = orig_w / float(map_w)
    scale_y = orig_h / float(map_h)
    contours, _ = cv2.findContours(mask, cv2.RETR_LIST, cv2.CHAIN_APPROX_SIMPLE)
    candidates: list[tuple[int, float, tuple[int, int, int, int], np.ndarray | None]] = []
    img_np: np.ndarray | None = None

    for cnt in contours:
        if len(cnt) < 3:
            continue
        bx, by, bw, bh = cv2.boundingRect(cnt)
        if bw < 3 or bh < 3:
            continue
        region_probs = prob_map[by : by + bh, bx : bx + bw]
        region_mask = mask[by : by + bh, bx : bx + bw] > 0
        score = float(region_probs[region_mask].mean()) if np.any(region_mask) else 0.0
        if score < box_thresh:
            continue

        (cx, cy), (rw, rh), rect_angle = cv2.minAreaRect(cnt)
        if rw < 2.0 or rh < 2.0:
            continue
        perim = 2.0 * (rw + rh)
        offset = ((rw * rh) * unclip_ratio / perim) if perim > 1e-6 else 0.0
        rw_u = rw + 2.0 * offset
        rh_u = rh + 2.0 * offset
        quad = cv2.boxPoints(((cx, cy), (rw_u, rh_u), rect_angle)).astype(np.float32)
        quad[:, 0] *= scale_x
        quad[:, 1] *= scale_y

        ordered = _order_quad_clockwise(quad)
        dx = float(ordered[1][0] - ordered[0][0])
        dy = float(ordered[1][1] - ordered[0][1])
        # Near-horizontal (< ~5 deg) uses fast lossless axis-aligned crop; tilted uses perspective warp.
        is_tilted = abs(dx) > 1e-3 and (abs(dy) / max(abs(dx), 1e-6)) >= 0.0875
        if is_tilted:
            w_out = int(round(max(math.hypot(*(ordered[1] - ordered[0])), math.hypot(*(ordered[2] - ordered[3])))))
            h_out = int(round(max(math.hypot(*(ordered[2] - ordered[1])), math.hypot(*(ordered[3] - ordered[0])))))
            if w_out < 6 or h_out < 6:
                continue
            sort_x = float(np.min(ordered[:, 0]))
            sort_y = float(np.min(ordered[:, 1]))
            candidates.append((int(sort_y // 16), sort_x, (w_out, h_out, 0, 0), ordered))
        else:
            x1 = max(0, int(math.floor(float(np.min(quad[:, 0])))))
            y1 = max(0, int(math.floor(float(np.min(quad[:, 1])))))
            x2 = min(orig_w, int(math.ceil(float(np.max(quad[:, 0])))))
            y2 = min(orig_h, int(math.ceil(float(np.max(quad[:, 1])))))
            if (x2 - x1) < 6 or (y2 - y1) < 6:
                continue
            candidates.append((y1 // 16, float(x1), (x1, y1, x2, y2), None))

    candidates.sort(key=lambda item: (item[0], item[1]))
    crops = []
    for _row_bin, _sx, coords, ordered_quad in candidates[:max_regions]:
        if ordered_quad is None:
            crop = img.crop(coords)
        else:
            if img_np is None:
                img_np = np.asarray(img)
            w_out, h_out, _, _ = coords
            dst = np.array(
                [[0.0, 0.0], [float(w_out - 1), 0.0], [float(w_out - 1), float(h_out - 1)], [0.0, float(h_out - 1)]],
                dtype=np.float32,
            )
            mat = cv2.getPerspectiveTransform(ordered_quad, dst)
            warped = cv2.warpPerspective(
                img_np,
                mat,
                (w_out, h_out),
                flags=cv2.INTER_CUBIC,
                borderMode=cv2.BORDER_REPLICATE,
            )
            crop = Image.fromarray(warped)
        if crop.size[0] > 0 and crop.size[1] > 0:
            crops.append(crop)
    return crops


# --- Pure-NumPy Audio FBANK / LFR / Silero VAD / SenseVoice CTC helpers ---


def read_wav_mono_16k(wav_path: Path) -> tuple[np.ndarray, int]:
    """Read a PCM WAV file into float32 mono samples in `[-1.0, 1.0]`."""
    with wave.open(str(wav_path), "rb") as wf:
        sr = wf.getframerate()
        n_channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        n_frames = wf.getnframes()
        raw = wf.readframes(n_frames)
    if not raw:
        return np.zeros((0,), dtype=np.float32), sr
    if sampwidth == 2:
        data = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    elif sampwidth == 4:
        data = np.frombuffer(raw, dtype=np.int32).astype(np.float32) / 2147483648.0
    elif sampwidth == 1:
        data = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    else:
        raise ValueError(f"Unsupported WAV sample width: {sampwidth}")
    if n_channels > 1:
        data = data.reshape(-1, n_channels).mean(axis=1)
    if sr != 16000 and data.size > 1:
        # Linear resample fallback when caller passes non-16kHz WAV
        new_len = max(1, int(round(data.size * (16000.0 / float(sr)))))
        old_x = np.linspace(0.0, 1.0, num=data.size, dtype=np.float64)
        new_x = np.linspace(0.0, 1.0, num=new_len, dtype=np.float64)
        data = np.interp(new_x, old_x, data).astype(np.float32)
        sr = 16000
    return data.astype(np.float32, copy=False), sr


def _kaldi_mel_filterbank(
    sample_rate: int = 16000,
    n_fft: int = 512,
    num_mels: int = 80,
    low_freq: float = 20.0,
    high_freq: float | None = None,
) -> np.ndarray:
    hi = float(high_freq) if high_freq is not None else sample_rate / 2.0

    def _hz_to_mel(hz: float) -> float:
        return 1127.0 * math.log(1.0 + hz / 700.0)

    def _mel_to_hz(mel: float) -> float:
        return 700.0 * (math.exp(mel / 1127.0) - 1.0)

    mel_lo = _hz_to_mel(low_freq)
    mel_hi = _hz_to_mel(hi)
    mel_pts = np.linspace(mel_lo, mel_hi, num_mels + 2)
    hz_pts = np.array([_mel_to_hz(float(m)) for m in mel_pts], dtype=np.float64)
    fft_freqs = np.linspace(0.0, sample_rate / 2.0, n_fft // 2 + 1, dtype=np.float64)
    fb = np.zeros((num_mels, n_fft // 2 + 1), dtype=np.float32)
    for m in range(num_mels):
        left, center, right = hz_pts[m], hz_pts[m + 1], hz_pts[m + 2]
        up = (fft_freqs - left) / max(center - left, 1e-12)
        down = (right - fft_freqs) / max(right - center, 1e-12)
        fb[m] = np.maximum(0.0, np.minimum(up, down)).astype(np.float32)
    return fb


def compute_sensevoice_fbank_lfr(
    samples_16k: np.ndarray,
    *,
    num_mels: int = 80,
    lfr_m: int = 7,
    lfr_n: int = 6,
    cmvn_means: np.ndarray | None = None,
    cmvn_vars: np.ndarray | None = None,
    mel_fb: np.ndarray | None = None,
) -> np.ndarray:
    """Compute Kaldi-compatible 80-dim log-mel FBANK stacked with LFR `(m=7, n=6)` -> `[T_lfr, 560]`."""
    sig = np.asarray(samples_16k, dtype=np.float32).reshape(-1)
    frame_len = 400  # 25ms @ 16kHz
    frame_shift = 160  # 10ms @ 16kHz
    n_fft = 512
    if sig.size < frame_len:
        sig = np.pad(sig, (0, frame_len - sig.size))
    # FunASR/Kaldi scales normalized float waveforms to int16 amplitude before fbank
    sig = sig * 32768.0
    num_frames = 1 + (sig.size - frame_len) // frame_shift
    idx = (
        np.arange(frame_len)[None, :]
        + np.arange(num_frames)[:, None] * frame_shift
    )
    frames = sig[idx].astype(np.float32, copy=True)
    # Remove DC offset + pre-emphasis (0.97) + Hamming window
    frames -= frames.mean(axis=1, keepdims=True)
    frames[:, 1:] = frames[:, 1:] - 0.97 * frames[:, :-1]
    frames[:, 0] *= 0.03
    win = np.hamming(frame_len).astype(np.float32)
    frames *= win[None, :]
    spec = np.fft.rfft(frames, n=n_fft, axis=1)
    power = (spec.real ** 2 + spec.imag ** 2).astype(np.float32)
    fb = mel_fb if mel_fb is not None else _kaldi_mel_filterbank(16000, n_fft, num_mels)
    mel_e = np.maximum(power @ fb.T, 1e-10)
    fbank = np.log(mel_e).astype(np.float32)

    # Low Frame Rate stacking (matches FunASR `apply_lfr`)
    t_in = fbank.shape[0]
    t_lfr = int(math.ceil(t_in / float(lfr_n)))
    left_pad = np.repeat(fbank[0:1], (lfr_m - 1) // 2, axis=0)
    padded = np.vstack([left_pad, fbank])
    t_pad = padded.shape[0]
    rows: list[np.ndarray] = []
    for i in range(t_lfr):
        start = i * lfr_n
        if start + lfr_m <= t_pad:
            rows.append(padded[start : start + lfr_m].reshape(-1))
        else:
            tail = padded[start:]
            pad_cnt = lfr_m - tail.shape[0]
            rows.append(np.vstack([tail, np.repeat(padded[-1:], pad_cnt, axis=0)]).reshape(-1))
    lfr = np.stack(rows, axis=0).astype(np.float32)
    if (
        cmvn_means is not None
        and cmvn_vars is not None
        and cmvn_means.size == lfr.shape[1]
        and cmvn_vars.size == lfr.shape[1]
    ):
        lfr = (lfr + cmvn_means) * cmvn_vars
    return lfr


def parse_onnx_metadata_cmvn(meta: Mapping[str, str] | None) -> tuple[np.ndarray, np.ndarray] | None:
    """Parse 560-dim `neg_mean` and `inv_stddev` vectors embedded in `sherpa-onnx` SenseVoice metadata."""
    if not meta:
        return None
    neg_raw = meta.get("neg_mean")
    inv_raw = meta.get("inv_stddev")
    if not neg_raw or not inv_raw:
        return None
    means = np.fromstring(str(neg_raw).replace(",", " "), sep=" ", dtype=np.float32)
    scales = np.fromstring(str(inv_raw).replace(",", " "), sep=" ", dtype=np.float32)
    if means.size == 0 or means.size != scales.size:
        return None
    return means, scales


def parse_kaldi_am_mvn(mvn_text: str) -> tuple[np.ndarray, np.ndarray] | None:
    """Parse FunASR `am.mvn` `<AddShift>` and `<Rescale>` vectors."""
    add_match = re.search(r"<AddShift>.*?<LearnRateCoef>\s*\d+\s*\[([^\]]+)\]", mvn_text, re.S)
    res_match = re.search(r"<Rescale>.*?<LearnRateCoef>\s*\d+\s*\[([^\]]+)\]", mvn_text, re.S)
    if not add_match or not res_match:
        return None
    means = np.fromstring(add_match.group(1), sep=" ", dtype=np.float32)
    scales = np.fromstring(res_match.group(1), sep=" ", dtype=np.float32)
    if means.size == 0 or means.size != scales.size:
        return None
    return means, scales


def parse_sensevoice_tokens(tokens_text: str) -> list[str]:
    """Parse `tokens.txt` (`<token> <id>` or 1-token-per-line) into index-aligned list."""
    by_id: dict[int, str] = {}
    plain: list[str] = []
    for line in tokens_text.splitlines():
        raw = line.rstrip("\r\n")
        if not raw:
            continue
        parts = raw.rsplit(" ", 1)
        if len(parts) == 2 and parts[1].isdigit():
            by_id[int(parts[1])] = parts[0]
        else:
            plain.append(raw)
    if by_id:
        max_id = max(by_id.keys())
        arr = [""] * (max_id + 1)
        for idx, tok in by_id.items():
            arr[idx] = tok
        return arr
    return plain


def decode_sensevoice_ctc(
    logits_txc: np.ndarray,
    tokens: Sequence[str],
    *,
    blank_id: int = 0,
) -> str:
    """Greedy CTC decode for SenseVoice-Small, stripping `<|...|>` metadata tags."""
    arr = np.asarray(logits_txc, dtype=np.float32)
    if arr.ndim != 2 or arr.shape[0] == 0 or not tokens:
        return ""
    ids = np.argmax(arr, axis=1)
    pieces: list[str] = []
    prev = -1
    n_tok = len(tokens)
    for raw_id in ids:
        cid = int(raw_id)
        if cid != blank_id and cid != prev and 0 <= cid < n_tok:
            pieces.append(tokens[cid])
        prev = cid
    joined = "".join(pieces).replace("\u2581", " ")
    cleaned = _SENSEVOICE_CTRL_RE.sub("", joined)
    return " ".join(cleaned.split()).strip()


def merge_vad_frame_probs(
    frame_probs: Sequence[float],
    *,
    window_ms: float = 32.0,
    total_duration_ms: int = 0,
    threshold: float = 0.5,
    min_speech_ms: int = 250,
    min_silence_ms: int = 350,
    speech_pad_ms: int = 120,
    max_segment_ms: int = 28_000,
) -> list[tuple[int, int]]:
    """Group per-frame VAD speech probabilities into bounded `(start_ms, end_ms)` spans."""
    raw_spans: list[tuple[int, int]] = []
    in_speech = False
    seg_start = 0.0
    silence_start: float | None = None
    neg_threshold = max(0.1, threshold - 0.15)

    for idx, prob in enumerate(frame_probs):
        t_ms = idx * window_ms
        if prob >= threshold:
            if not in_speech:
                in_speech = True
                seg_start = t_ms
            silence_start = None
        elif in_speech and prob < neg_threshold:
            if silence_start is None:
                silence_start = t_ms
            elif (t_ms - silence_start) >= min_silence_ms:
                raw_spans.append((int(round(seg_start)), int(round(silence_start))))
                in_speech = False
                silence_start = None

    if in_speech:
        end_t = total_duration_ms if total_duration_ms > 0 else int(round(len(frame_probs) * window_ms))
        raw_spans.append((int(round(seg_start)), end_t))

    cap = total_duration_ms if total_duration_ms > 0 else int(round(len(frame_probs) * window_ms))
    bounded: list[tuple[int, int]] = []
    for s, e in raw_spans:
        if (e - s) < min_speech_ms:
            continue
        ps = max(0, s - speech_pad_ms)
        pe = min(cap, e + speech_pad_ms) if cap > 0 else e + speech_pad_ms
        if bounded and ps <= bounded[-1][1] and (pe - bounded[-1][0]) <= max_segment_ms:
            bounded[-1] = (bounded[-1][0], max(bounded[-1][1], pe))
        else:
            cur = ps
            while cur < pe:
                nxt = min(pe, cur + max_segment_ms)
                if (nxt - cur) >= min_speech_ms or not bounded:
                    bounded.append((cur, nxt))
                cur = nxt
    return bounded


# ---------------------------------------------------------------------------
# Concrete Offline ONNX Backends
# ---------------------------------------------------------------------------


class ClipOnnxSemanticBackend:
    """`core:semantic` backend for `clip_dual_encoder_onnx` (CLIP / EVA02 / XLM-R / SigLIP2 / CN-CLIP)."""

    def __init__(self, pkg: DiscoveredModelPackage, ort: Any, providers: Sequence[str]) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        visual_rel = str(files["visualModel"])
        self.pkg = pkg
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.embedding_dim = int(contract["embeddingDim"])
        self.codec_id = CODEC_FLOAT32_LE
        self.format_version = EMBEDDING_FORMAT_VERSION
        self.image_size = int(contract.get("imageSize") or 224)
        self.mean = np.asarray(
            contract.get("mean") or [0.48145466, 0.4578275, 0.40821073], dtype=np.float32
        ).reshape(3, 1, 1)
        self.std = np.asarray(
            contract.get("std") or [0.26862954, 0.26130258, 0.27577711], dtype=np.float32
        ).reshape(3, 1, 1)
        self.l2_normalize = bool(contract.get("l2Normalize", True))
        self.resize_mode = str(contract.get("resizeMode") or "center_crop").strip().lower()
        self._session = _make_ort_session(ort, pkg.read_member(visual_rel), providers)
        inp = self._session.get_inputs()[0]
        self._input_name = inp.name
        self._fixed_batch_one = bool(inp.shape and inp.shape[0] == 1)
        self._output_name = self._session.get_outputs()[0].name
        self._lock = threading.Lock()
        self._space_id = compute_space_id(
            provider_id=self.provider_id,
            model_id=self.model_id,
            model_version=self.model_version,
            dimension=self.embedding_dim,
            codec_id=self.codec_id,
            format_version=self.format_version,
        )

    @property
    def space_id(self) -> str:
        return self._space_id

    def _preprocess_one(
        self,
        image_path: Path,
        *,
        rgb_cache: Mapping[Path, Image.Image] | None = None,
    ) -> np.ndarray:
        img = _open_rgb_image(image_path, rgb_cache=rgb_cache)
        size = self.image_size
        w, h = img.size
        if w != size or h != size:
            if self.resize_mode == "squash":
                img = img.resize((size, size), Image.Resampling.BICUBIC)
            else:
                scale = size / float(min(w, h))
                nw = max(size, int(round(w * scale)))
                nh = max(size, int(round(h * scale)))
                img = img.resize((nw, nh), Image.Resampling.BICUBIC)
                left = (nw - size) // 2
                top = (nh - size) // 2
                img = img.crop((left, top, left + size, top + size))
        arr = np.asarray(img, dtype=np.float32) / 255.0
        chw = np.transpose(arr, (2, 0, 1))
        return (chw - self.mean) / self.std

    @staticmethod
    def _pool_visual_output(out: np.ndarray) -> np.ndarray:
        arr = np.asarray(out, dtype=np.float32)
        if arr.ndim == 3:
            # Per MODEL_PACKAGE_SPEC v2: rank-3 visual outputs [B, N, D] are mean-pooled along axis 1
            return arr.mean(axis=1)
        return arr

    def embed_images(self, image_paths: Sequence[Path]) -> list[SemanticResult]:
        if not image_paths:
            return []
        rgb_cache = _get_batch_rgb_cache()
        tensors = _map_preprocess(
            lambda p: self._preprocess_one(p, rgb_cache=rgb_cache),
            image_paths,
        )
        raw_vecs: list[np.ndarray] = []
        sub_batch = 8 if int(getattr(self, "embedding_dim", 1024)) >= 1024 else 16
        with self._lock:
            if self._fixed_batch_one or len(tensors) == 1:
                for t in tensors:
                    batch = np.expand_dims(t, axis=0)
                    out = self._pool_visual_output(
                        self._session.run([self._output_name], {self._input_name: batch})[0]
                    )
                    raw_vecs.append(np.asarray(out[0], dtype=np.float32))
            else:
                for start in range(0, len(tensors), sub_batch):
                    batch = np.stack(tensors[start : start + sub_batch], axis=0).astype(np.float32, copy=False)
                    out = self._pool_visual_output(
                        self._session.run([self._output_name], {self._input_name: batch})[0]
                    )
                    for row in out:
                        raw_vecs.append(np.asarray(row, dtype=np.float32))

        results: list[SemanticResult] = []
        for vec in raw_vecs:
            if self.l2_normalize:
                vec = _l2_normalize(vec)
            results.append(
                SemanticResult(
                    vector=vec.astype(np.float32).tolist(),
                    space_id=self._space_id,
                    codec_id=self.codec_id,
                    format_version=self.format_version,
                    model_version=self.model_version,
                )
            )
        return results

    def build_cached_text_companion_zip(self, cache_root: Path) -> Path | None:
        files = self.pkg.manifest.get("files") or {}
        companion_rel = files.get("companionTextModel") or files.get("textModel")
        if not companion_rel:
            return None
        sig_size, sig_mtime = self.pkg.stat_signature()
        cache_root.mkdir(parents=True, exist_ok=True)
        safe_space_id = re.sub(r"[^A-Za-z0-9._-]", "_", self._space_id)
        out_path = cache_root / f"{safe_space_id}_{sig_size}_{sig_mtime}_cpu_v2.zip"
        if out_path.is_file() and out_path.stat().st_size > 0:
            return out_path

        contract = self.pkg.manifest.get("contract") or {}
        tok_type = str(contract.get("tokenizerType") or "").strip().lower()
        if not tok_type:
            if files.get("spModel") or (files.get("tokenizerJson") and not files.get("vocabTxt")):
                tok_type = "sentencepiece"
            elif files.get("vocabTxt"):
                tok_type = "wordpiece"
            else:
                tok_type = "byte_bpe"

        pooling = str(contract.get("pooling") or "first_output").strip().lower()
        max_seq_len = int(contract.get("maxSeqLen") or contract.get("contextLength") or 77)
        ctx_len = int(contract.get("contextLength") or max_seq_len)
        is_multilingual = tok_type in ("sentencepiece", "wordpiece")
        skip_en_trans = bool(
            contract.get("skipEnglishTranslation", is_multilingual)
        )
        def _opt_member(key: str) -> bytes | None:
            rel = files.get(key)
            return self.pkg.read_member(str(rel)) if rel else None

        lowercase = bool(contract.get("lowercase", tok_type == "byte_bpe"))
        tok_json_bytes = _opt_member("tokenizerJson")
        has_nfkc = self._tokenizer_json_has_nfkc(tok_json_bytes)
        default_nfkc = (tok_type in ("sentencepiece", "xlm_roberta")) or has_nfkc
        nfkc = bool(contract.get("nfkcNormalize", default_nfkc)) or has_nfkc

        text_bytes = self.pkg.read_member(str(companion_rel))

        raw_bindings = contract.get("inputBindings")
        if isinstance(raw_bindings, Mapping):
            input_bindings: dict[str, str | None] = {
                str(k): (str(v) if v is not None else None)
                for k, v in raw_bindings.items()
            }
        elif tok_type == "byte_bpe":
            input_bindings = {"input_ids": "text", "dtype": "int64"}
        else:
            # Infer standard transformer text input bindings cleanly from the ONNX graph
            input_bindings = self._infer_text_input_bindings(text_bytes)

        cfg = TextCompanionConfig(
            provider_id=self.provider_id,
            model_id=self.model_id,
            display_name=self.pkg.display_name,
            model_version=self.model_version,
            embedding_dim=self.embedding_dim,
            tokenizer_type=tok_type,  # type: ignore[arg-type]
            text_model_bytes=text_bytes,
            max_seq_len=max_seq_len,
            context_length=ctx_len,
            pooling=pooling,  # type: ignore[arg-type]
            lowercase=lowercase,
            nfkc_normalize=nfkc,
            skip_english_translation=skip_en_trans,
            l2_normalize=self.l2_normalize,
            sot_token_id=int(contract.get("sotTokenId", 0 if tok_type == "sentencepiece" else 49406)),
            eot_token_id=int(contract.get("eotTokenId", 2 if tok_type == "sentencepiece" else 49407)),
            add_bos=bool(contract["addBos"]) if contract.get("addBos") is not None else None,
            pad_token_id=int(contract["padTokenId"]) if contract.get("padTokenId") is not None else None,
            input_bindings=input_bindings,
            vocab_bytes=_opt_member("vocab"),
            merges_bytes=_opt_member("merges"),
            vocab_txt_bytes=_opt_member("vocabTxt"),
            tokenizer_json_bytes=tok_json_bytes,
            sp_model_bytes=_opt_member("spModel"),
            tokenizer_config_bytes=_opt_member("tokenizerConfig"),
            description=str(self.pkg.manifest.get("description") or ""),
        )
        return export_text_companion_package(cfg, out_path, compress_level=1)

    @staticmethod
    def _tokenizer_json_has_nfkc(tok_json_bytes: bytes | None) -> bool:
        if not tok_json_bytes:
            return False
        try:
            root = json.loads(tok_json_bytes.decode("utf-8", errors="replace"))
        except Exception:
            return False

        def _has(node: Any) -> bool:
            if not isinstance(node, Mapping):
                return False
            ntype = str(node.get("type") or "").strip().lower()
            if ntype in ("nfkc", "precompiled"):
                return True
            if ntype == "sequence":
                subs = node.get("normalizers")
                if isinstance(subs, Sequence):
                    return any(_has(sub) for sub in subs)
            return False

        return _has(root.get("normalizer"))

    @staticmethod
    def _infer_text_input_bindings(text_bytes: bytes) -> dict[str, str | None]:
        try:
            import onnxruntime as ort  # type: ignore

            opts = ort.SessionOptions()
            sess = ort.InferenceSession(text_bytes, sess_options=opts, providers=["CPUExecutionProvider"])
            ins = sess.get_inputs()
            names = [i.name for i in ins]
            dtype = "int32" if any("int32" in (i.type or "") for i in ins) else "int64"
            bindings: dict[str, str | None] = {"dtype": dtype}
            if len(names) == 1:
                bindings["input_ids"] = names[0]
            else:
                for nm in names:
                    low = nm.lower()
                    if "mask" in low:
                        bindings["attention_mask"] = nm
                    elif "type" in low or "segment" in low:
                        bindings["token_type_ids"] = nm
                    elif "input_ids" not in bindings:
                        bindings["input_ids"] = nm
                bindings.setdefault("input_ids", names[0])
            return bindings
        except Exception:
            return {"input_ids": "input_ids", "attention_mask": "attention_mask", "dtype": "int64"}


class WdTaggerOnnxSceneBackend:
    """`core:scene` backend for `multilabel_tagger_onnx` (e.g. `wd-eva02-large-tagger-v3`)."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        external_translations_path: Path | str | None = None,
    ) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.image_size = int(contract.get("imageSize") or 448)
        self.color_order = str(contract.get("colorOrder") or "bgr").strip().lower()
        self.scale = float(contract.get("scale", 1.0))  # SmilingWolf WD-v3 takes [0..255] raw float32
        self.mean = (
            np.asarray(contract["mean"], dtype=np.float32) if contract.get("mean") is not None else None
        )
        self.std = (
            np.asarray(contract["std"], dtype=np.float32) if contract.get("std") is not None else None
        )
        self.general_threshold = float(contract.get("generalThreshold", 0.35))
        self.character_threshold = float(contract.get("characterThreshold", 0.85))
        self.max_tags = int(contract.get("maxTags", 32))
        self.include_rating = bool(contract.get("includeRating", True))
        self.apply_sigmoid = (
            bool(contract["applySigmoid"]) if contract.get("applySigmoid") is not None else None
        )
        tags_rel = str(files.get("tags") or files.get("labels"))
        self.tags = parse_wd_tags_csv(pkg.read_member(tags_rel).decode("utf-8", errors="replace"))
        self.translations: dict[str, list[str]] = {}
        builtin_zh = _default_wd_tag_translations_path()
        if builtin_zh is not None:
            for en_k, zh_list in parse_tag_translations_csv(
                builtin_zh.read_text(encoding="utf-8", errors="replace")
            ).items():
                target = self.translations.setdefault(en_k, [])
                for zh in zh_list:
                    if zh not in target:
                        target.append(zh)
        if files.get("tagTranslations") and pkg.has_member(str(files["tagTranslations"])):
            for en_k, zh_list in parse_tag_translations_csv(
                pkg.read_member(str(files["tagTranslations"])).decode("utf-8", errors="replace")
            ).items():
                target = self.translations.setdefault(en_k, [])
                for zh in zh_list:
                    if zh not in target:
                        target.append(zh)
        if external_translations_path:
            ext_p = Path(external_translations_path).expanduser()
            if ext_p.is_file():
                for en_k, zh_list in parse_tag_translations_csv(
                    ext_p.read_text(encoding="utf-8", errors="replace")
                ).items():
                    target = self.translations.setdefault(en_k, [])
                    for zh in zh_list:
                        if zh not in target:
                            target.append(zh)

        self._session = _make_ort_session(ort, pkg.read_member(str(files["model"])), providers)
        active_eps = (
            set(self._session.get_providers())
            if hasattr(self._session, "get_providers")
            else set()
        )
        self._has_gpu = bool(active_eps & {"CUDAExecutionProvider", "DmlExecutionProvider"})
        self._max_sub_batch: int | None = None
        inp = self._session.get_inputs()[0]
        self._input_name = inp.name
        self._output_name = self._session.get_outputs()[0].name
        self._fixed_batch_one = bool(inp.shape and inp.shape[0] == 1)
        layout_cfg = str(contract.get("layout") or "").strip().lower()
        if layout_cfg in ("nhwc", "nchw"):
            self._is_nhwc = layout_cfg == "nhwc"
        else:
            shape = inp.shape or []
            self._is_nhwc = len(shape) == 4 and shape[3] == 3
        self._lock = threading.Lock()

    def _preprocess_one(
        self,
        image_path: Path,
        *,
        rgb_cache: Mapping[Path, Image.Image] | None = None,
    ) -> np.ndarray:
        img = _open_rgb_image(image_path, rgb_cache=rgb_cache)
        w, h = img.size
        # Pad to square with white background matching SmilingWolf WD-v3 training recipe
        side = max(w, h)
        if w != h:
            canvas = Image.new("RGB", (side, side), (255, 255, 255))
            canvas.paste(img, ((side - w) // 2, (side - h) // 2))
            img = canvas
        if side != self.image_size:
            img = img.resize((self.image_size, self.image_size), Image.Resampling.BICUBIC)
        arr = np.asarray(img, dtype=np.float32)
        if self.color_order == "bgr":
            arr = arr[:, :, ::-1].copy()
        if self.scale != 1.0:
            arr = arr * self.scale
        if self.mean is not None:
            arr = arr - self.mean.reshape(1, 1, 3)
        if self.std is not None:
            arr = arr / self.std.reshape(1, 1, 3)
        if not self._is_nhwc:
            arr = np.transpose(arr, (2, 0, 1))
        return arr.astype(np.float32, copy=False)

    def apply_tuning(self, tuning: Any) -> None:
        if hasattr(tuning, "tag_general_threshold"):
            self.general_threshold = float(tuning.tag_general_threshold)
        if hasattr(tuning, "tag_character_threshold"):
            self.character_threshold = float(tuning.tag_character_threshold)
        if hasattr(tuning, "max_tags"):
            self.max_tags = int(tuning.max_tags)
        if hasattr(tuning, "include_rating_tags"):
            self.include_rating = bool(tuning.include_rating_tags)

    def _decode_scene_row(self, row: np.ndarray) -> SceneResult:
        return decode_wd_tagger_probs(
            row,
            self.tags,
            general_threshold=self.general_threshold,
            character_threshold=self.character_threshold,
            max_tags=self.max_tags,
            include_rating=self.include_rating,
            apply_sigmoid=self.apply_sigmoid,
            translations=self.translations or None,
        )

    def classify_scenes(self, image_paths: Sequence[Path]) -> list[SceneResult]:
        if not image_paths:
            return []
        rgb_cache = _get_batch_rgb_cache()
        tensors = _map_preprocess(
            lambda p: self._preprocess_one(p, rgb_cache=rgb_cache),
            image_paths,
        )
        if not self._fixed_batch_one and len(tensors) > 1:
            has_gpu = bool(getattr(self, "_has_gpu", False))
            cached_limit = getattr(self, "_max_sub_batch", None)
            default_sub = (
                8
                if has_gpu
                else (2 if int(getattr(self, "image_size", 448)) >= 448 else 8)
            )
            sub_batch = min(default_sub, int(cached_limit)) if cached_limit else default_sub
            while sub_batch >= 2:
                try:
                    results: list[SceneResult] = []
                    for start in range(0, len(tensors), sub_batch):
                        batch = np.stack(tensors[start : start + sub_batch], axis=0).astype(
                            np.float32, copy=False
                        )
                        with self._lock:
                            out = self._session.run([self._output_name], {self._input_name: batch})[0]
                        results.extend(self._decode_scene_row(np.asarray(row)) for row in out)
                    self._max_sub_batch = sub_batch
                    return results
                except Exception:
                    logger.debug(
                        "Scene model rejected stacked sub_batch=%d; halving batch size",
                        sub_batch,
                        exc_info=True,
                    )
                    sub_batch //= 2
        results: list[SceneResult] = []
        for tensor in tensors:
            blob = np.expand_dims(tensor, axis=0)
            with self._lock:
                out = self._session.run([self._output_name], {self._input_name: blob})[0]
            results.append(self._decode_scene_row(np.asarray(out[0])))
        return results


def parse_ram_tags(
    tags_text: str,
    *,
    tags_zh_text: str | None = None,
    thresholds_text: str | None = None,
    default_threshold: float = 0.68,
) -> tuple[list[str], list[str], list[float]]:
    """Parse RAM++ tag lists from either plain lines (+ optional zh/threshold files) or CSV/TSV."""
    lines = [ln.strip() for ln in tags_text.splitlines() if ln.strip()]
    if not lines:
        return [], [], []
    tags_en: list[str] = []
    tags_zh: list[str] = []
    thresholds: list[float] = []

    first_low = lines[0].lower()
    is_table = (
        ("," in lines[0] or "\t" in lines[0])
        and any(k in first_low for k in ("tag", "en", "name"))
    )
    if is_table:
        delim = "\t" if "\t" in lines[0] else ","
        reader = csv.DictReader(io.StringIO("\n".join(lines)), delimiter=delim)
        fields_low = {f.lower(): f for f in (reader.fieldnames or [])}
        en_col = fields_low.get("tag") or fields_low.get("en") or fields_low.get("name") or (reader.fieldnames[0] if reader.fieldnames else "")
        zh_col = fields_low.get("zh") or fields_low.get("cn") or fields_low.get("zh_cn")
        th_col = fields_low.get("threshold") or fields_low.get("thresh")
        for row in reader:
            en_val = str(row.get(en_col) or "").strip()
            if not en_val:
                continue
            zh_val = str(row.get(zh_col) or "").strip() if zh_col else ""
            try:
                th_val = float(row[th_col]) if (th_col and str(row.get(th_col) or "").strip()) else default_threshold
            except (TypeError, ValueError):
                th_val = default_threshold
            tags_en.append(en_val)
            tags_zh.append(zh_val)
            thresholds.append(th_val)
    else:
        tags_en = lines
        zh_lines = [ln.strip() for ln in (tags_zh_text or "").splitlines()] if tags_zh_text else []
        th_lines = [ln.strip() for ln in (thresholds_text or "").splitlines() if ln.strip()] if thresholds_text else []
        for idx in range(len(tags_en)):
            tags_zh.append(zh_lines[idx] if idx < len(zh_lines) else "")
            if idx < len(th_lines):
                try:
                    thresholds.append(float(th_lines[idx]))
                except ValueError:
                    thresholds.append(default_threshold)
            else:
                thresholds.append(default_threshold)
    return tags_en, tags_zh, thresholds


def _infer_ram_media_domain(tags_en: Sequence[str]) -> str:
    low = {t.lower() for t in tags_en}
    if low & {"screenshot", "webpage", "desktop", "menu", "software", "interface", "chat"}:
        return "screenshot"
    if low & {"document", "receipt", "invoice", "paper", "form", "text", "newspaper"}:
        return "document"
    if low & {"comic", "manga", "comic book", "cartoon"}:
        return "comic"
    if low & {"illustration", "anime", "drawing", "sketch", "painting", "artwork"}:
        return "illustration"
    if low & {"3d", "render", "cgi", "video game"}:
        return "3d_cg"
    return "photo"


class RamTaggerOnnxSceneBackend:
    """`core:scene` backend for `ram_tagger_onnx` (RAM++ Swin-Large 4,585+ bilingual tags)."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        external_translations_path: Path | str | None = None,
    ) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.image_size = int(contract.get("imageSize") or 384)
        self.color_order = str(contract.get("colorOrder") or "rgb").strip().lower()
        self.mean = np.asarray(
            contract.get("mean") or [0.485, 0.456, 0.406], dtype=np.float32
        ).reshape(1, 1, 3)
        self.std = np.asarray(
            contract.get("std") or [0.229, 0.224, 0.225], dtype=np.float32
        ).reshape(1, 1, 3)
        self.default_threshold = float(contract.get("defaultThreshold", 0.68))
        self.max_tags = int(contract.get("maxTags", 32))
        self.apply_sigmoid = (
            bool(contract["applySigmoid"]) if contract.get("applySigmoid") is not None else None
        )

        tags_rel = str(files.get("tags") or files.get("labels"))
        tags_text = pkg.read_member(tags_rel).decode("utf-8", errors="replace")
        zh_text = (
            pkg.read_member(str(files["tagsZh"])).decode("utf-8", errors="replace")
            if files.get("tagsZh") and pkg.has_member(str(files["tagsZh"]))
            else None
        )
        th_text = (
            pkg.read_member(str(files["tagThresholds"])).decode("utf-8", errors="replace")
            if files.get("tagThresholds") and pkg.has_member(str(files["tagThresholds"]))
            else None
        )
        self.tags, self._tags_zh_aligned, self._per_tag_thresholds = parse_ram_tags(
            tags_text,
            tags_zh_text=zh_text,
            thresholds_text=th_text,
            default_threshold=self.default_threshold,
        )
        self.translations: dict[str, list[str]] = {}
        for en, zh in zip(self.tags, self._tags_zh_aligned):
            if zh:
                self.translations.setdefault(en.lower(), []).append(zh)
        if files.get("tagTranslations") and pkg.has_member(str(files["tagTranslations"])):
            for en_k, zh_list in parse_tag_translations_csv(
                pkg.read_member(str(files["tagTranslations"])).decode("utf-8", errors="replace")
            ).items():
                target = self.translations.setdefault(en_k, [])
                for zh in zh_list:
                    if zh not in target:
                        target.append(zh)
        if external_translations_path:
            ext_p = Path(external_translations_path).expanduser()
            if ext_p.is_file():
                for en_k, zh_list in parse_tag_translations_csv(
                    ext_p.read_text(encoding="utf-8", errors="replace")
                ).items():
                    target = self.translations.setdefault(en_k, [])
                    for zh in zh_list:
                        if zh not in target:
                            target.append(zh)

        self._session = _make_ort_session(ort, pkg.read_member(str(files["model"])), providers)
        active_eps = (
            set(self._session.get_providers())
            if hasattr(self._session, "get_providers")
            else set()
        )
        self._has_gpu = bool(active_eps & {"CUDAExecutionProvider", "DmlExecutionProvider"})
        inp = self._session.get_inputs()[0]
        self._input_name = inp.name
        self._output_name = self._session.get_outputs()[0].name
        self._fixed_batch_one = bool(inp.shape and inp.shape[0] == 1)
        self._lock = threading.Lock()

    def apply_tuning(self, tuning: Any) -> None:
        if hasattr(tuning, "tag_general_threshold"):
            self.default_threshold = float(tuning.tag_general_threshold)
        if hasattr(tuning, "max_tags"):
            self.max_tags = int(tuning.max_tags)

    def _preprocess_one(
        self,
        image_path: Path,
        *,
        rgb_cache: Mapping[Path, Image.Image] | None = None,
    ) -> np.ndarray:
        img = _open_rgb_image(image_path, rgb_cache=rgb_cache)
        if img.size != (self.image_size, self.image_size):
            img = img.resize((self.image_size, self.image_size), Image.Resampling.BICUBIC)
        arr = np.asarray(img, dtype=np.float32) / 255.0
        if self.color_order == "bgr":
            arr = arr[:, :, ::-1].copy()
        arr = (arr - self.mean) / self.std
        return np.transpose(arr, (2, 0, 1)).astype(np.float32, copy=False)

    def _decode_row(self, row: np.ndarray) -> SceneResult:
        scores = np.asarray(row, dtype=np.float32).reshape(-1)
        count = min(scores.size, len(self.tags))
        if count == 0:
            return SceneResult(top_label="photo", confidence=0.0, media_domain="photo")
        sliced = scores[:count]
        do_sigmoid = (
            self.apply_sigmoid
            if self.apply_sigmoid is not None
            else bool(np.any(sliced < 0.0) or np.any(sliced > 1.0))
        )
        if do_sigmoid:
            probs = 1.0 / (1.0 + np.exp(-np.clip(sliced, -40.0, 40.0)))
        else:
            probs = np.clip(sliced, 0.0, 1.0)
        selected: list[tuple[str, float]] = []
        for idx in range(count):
            th = self._per_tag_thresholds[idx] if idx < len(self._per_tag_thresholds) else self.default_threshold
            p = float(probs[idx])
            if p >= th:
                selected.append((self.tags[idx], p))
        selected.sort(key=lambda item: item[1], reverse=True)
        capped = selected[: self.max_tags]
        ai_labels: list[str] = []
        all_scores: dict[str, float] = {}
        en_only: list[str] = []
        for en, p in capped:
            en_only.append(en)
            all_scores[en] = round(p, 4)
            if en not in ai_labels:
                ai_labels.append(en)
            for zh in self.translations.get(en.lower(), ()):
                if zh not in ai_labels:
                    ai_labels.append(zh)
        media_domain = _infer_ram_media_domain(en_only)
        top_label = capped[0][0] if capped else media_domain
        top_conf = float(capped[0][1]) if capped else 0.0
        return SceneResult(
            scene_type=top_label,
            media_domain=media_domain,
            labels=ai_labels,
            confidence=top_conf,
        )

    def classify_scenes(self, image_paths: Sequence[Path]) -> list[SceneResult]:
        if not image_paths:
            return []
        rgb_cache = _get_batch_rgb_cache()
        tensors = _map_preprocess(
            lambda p: self._preprocess_one(p, rgb_cache=rgb_cache),
            image_paths,
        )
        if not self._fixed_batch_one and len(tensors) > 1:
            sub_batch = 8 if self._has_gpu else 2
            while sub_batch >= 2:
                try:
                    results: list[SceneResult] = []
                    for start in range(0, len(tensors), sub_batch):
                        batch = np.stack(tensors[start : start + sub_batch], axis=0).astype(
                            np.float32, copy=False
                        )
                        with self._lock:
                            out = self._session.run([self._output_name], {self._input_name: batch})[0]
                        results.extend(self._decode_row(np.asarray(r)) for r in out)
                    return results
                except Exception:
                    sub_batch //= 2
        results = []
        for tensor in tensors:
            with self._lock:
                out = self._session.run([self._output_name], {self._input_name: tensor[None, ...]})[0]
            results.append(self._decode_row(np.asarray(out[0])))
        return results


class ImageClassifierOnnxSceneBackend:
    """`core:scene` backend for standard `image_classifier_onnx` packages."""

    def __init__(self, pkg: DiscoveredModelPackage, ort: Any, providers: Sequence[str]) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.width = int(contract.get("inputWidth") or contract.get("imageSize") or 224)
        self.height = int(contract.get("inputHeight") or contract.get("imageSize") or 224)
        self.mean = np.asarray(
            contract.get("normalizeMean") or [0.485, 0.456, 0.406], dtype=np.float32
        ).reshape(3, 1, 1)
        self.std = np.asarray(
            contract.get("normalizeStd") or [0.229, 0.224, 0.225], dtype=np.float32
        ).reshape(3, 1, 1)
        self.top_k = int(contract.get("topK") or 5)
        self.labels = [
            ln.strip()
            for ln in pkg.read_member(str(files["labels"])).decode("utf-8", errors="replace").splitlines()
            if ln.strip()
        ]
        self._session = _make_ort_session(ort, pkg.read_member(str(files["model"])), providers)
        active_eps = (
            set(self._session.get_providers())
            if hasattr(self._session, "get_providers")
            else set()
        )
        self._has_gpu = bool(active_eps & {"CUDAExecutionProvider", "DmlExecutionProvider"})
        self._max_sub_batch: int | None = None
        inp = self._session.get_inputs()[0]
        self._input_name = inp.name
        self._output_name = self._session.get_outputs()[0].name
        self._fixed_batch_one = bool(inp.shape and inp.shape[0] == 1)
        self._lock = threading.Lock()

    def _scene_from_logits(self, logits: np.ndarray) -> SceneResult:
        shifted = logits - float(np.max(logits))
        probs = np.exp(shifted)
        probs /= max(float(np.sum(probs)), 1e-12)
        top_idx = np.argsort(probs)[::-1][: self.top_k]
        picked = [
            (self.labels[i], float(probs[i]))
            for i in top_idx
            if 0 <= int(i) < len(self.labels) and float(probs[i]) >= 0.08
        ]
        if not picked:
            return SceneResult()
        return SceneResult(
            scene_type=picked[0][0],
            labels=[lbl for lbl, _ in picked],
            confidence=picked[0][1],
        )

    def _classifier_tensor(
        self,
        image_path: Path,
        *,
        rgb_cache: Mapping[Path, Image.Image] | None = None,
    ) -> np.ndarray:
        img = _open_rgb_image(image_path, rgb_cache=rgb_cache).resize((self.width, self.height), Image.Resampling.BILINEAR)
        arr = np.transpose(np.asarray(img, dtype=np.float32) / 255.0, (2, 0, 1))
        return ((arr - self.mean) / self.std).astype(np.float32, copy=False)

    def classify_scenes(self, image_paths: Sequence[Path]) -> list[SceneResult]:
        if not image_paths:
            return []
        rgb_cache = _get_batch_rgb_cache()
        tensors = _map_preprocess(
            lambda p: self._classifier_tensor(p, rgb_cache=rgb_cache),
            image_paths,
        )
        if not self._fixed_batch_one and len(tensors) > 1:
            try:
                batch = np.stack(tensors, axis=0)
                with self._lock:
                    out = np.asarray(
                        self._session.run([self._output_name], {self._input_name: batch})[0],
                        dtype=np.float32,
                    )
                return [self._scene_from_logits(np.asarray(row, dtype=np.float32)) for row in out]
            except Exception:
                logger.debug(
                    "Classifier rejected a stacked batch; running one image at a time",
                    exc_info=True,
                )
        out_list: list[SceneResult] = []
        for tensor in tensors:
            blob = tensor[None, ...]
            with self._lock:
                logits = np.asarray(
                    self._session.run([self._output_name], {self._input_name: blob})[0][0],
                    dtype=np.float32,
                )
            out_list.append(self._scene_from_logits(logits))
        return out_list


class ScrfdArcFaceOnnxBackend:
    """`core:face` backend for `scrfd_arcface_onnx` (`buffalo_l`, `antelopev2`, etc.)."""

    def __init__(self, pkg: DiscoveredModelPackage, ort: Any, providers: Sequence[str]) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.det_size = int(contract.get("detInputSize") or 640)
        self.rec_size = int(contract.get("recInputSize") or 112)
        self.strides = tuple(int(s) for s in (contract.get("scrfdStrides") or (8, 16, 32)))
        self.num_anchors = int(contract.get("scrfdNumAnchors") or 2)
        self.conf_threshold = float(contract.get("confThreshold", 0.5))
        self.max_faces = int(contract.get("maxFaces", 8))
        self.rec_color_order = str(contract.get("recColorOrder") or "rgb").strip().lower()
        self._det_session = _make_ort_session(ort, pkg.read_member(str(files["detectorModel"])), providers)
        self._rec_session = _make_ort_session(ort, pkg.read_member(str(files["recognizerModel"])), providers)
        det_eps = (
            set(self._det_session.get_providers())
            if hasattr(self._det_session, "get_providers")
            else set()
        )
        self._det_has_gpu = bool(det_eps & {"CUDAExecutionProvider", "DmlExecutionProvider"})
        self._det_input_name = self._det_session.get_inputs()[0].name
        self._det_output_names = [o.name for o in self._det_session.get_outputs()]
        rec_inp = self._rec_session.get_inputs()[0]
        self._rec_input_name = rec_inp.name
        self._rec_output_name = self._rec_session.get_outputs()[0].name
        self._rec_fixed_batch_one = bool(rec_inp.shape and rec_inp.shape[0] == 1)
        self._lock = threading.Lock()

    def apply_tuning(self, tuning: Any) -> None:
        if hasattr(tuning, "face_conf_threshold"):
            self.conf_threshold = float(tuning.face_conf_threshold)
        if hasattr(tuning, "max_faces_per_image"):
            self.max_faces = int(tuning.max_faces_per_image)

    def _prepare_det_item(
        self,
        image_path: Path,
        *,
        rgb_cache: Mapping[Path, Image.Image] | None = None,
    ) -> tuple[Image.Image | None, int, int, float, np.ndarray | None]:
        img = _open_rgb_image(image_path, max_dim=3072, rgb_cache=rgb_cache)
        orig_w, orig_h = img.size
        if orig_w <= 0 or orig_h <= 0:
            return None, 0, 0, 1.0, None
        scale = min(self.det_size / float(orig_w), self.det_size / float(orig_h))
        new_w = max(1, int(round(orig_w * scale)))
        new_h = max(1, int(round(orig_h * scale)))
        resized = img.resize((new_w, new_h), Image.Resampling.BILINEAR)
        canvas = np.zeros((self.det_size, self.det_size, 3), dtype=np.float32)
        canvas[:new_h, :new_w, :] = np.asarray(resized, dtype=np.float32)
        det_blob = np.transpose((canvas - 127.5) / 128.0, (2, 0, 1))
        return img, orig_w, orig_h, scale, det_blob

    def _run_rec_batch(self, rec_tensors: list[np.ndarray]) -> list[np.ndarray]:
        if not rec_tensors:
            return []
        out_embs: list[np.ndarray] = []
        if not self._rec_fixed_batch_one and len(rec_tensors) > 1:
            try:
                for start in range(0, len(rec_tensors), 16):
                    chunk = np.stack(rec_tensors[start : start + 16], axis=0).astype(np.float32, copy=False)
                    with self._lock:
                        emb_out = self._rec_session.run(
                            [self._rec_output_name], {self._rec_input_name: chunk}
                        )[0]
                    for row in emb_out:
                        out_embs.append(_l2_normalize(row))
                return out_embs
            except Exception:
                out_embs.clear()
                logger.debug("Face recognizer rejected stacked batch; running per-crop", exc_info=True)

        for tensor in rec_tensors:
            blob = np.expand_dims(tensor, axis=0).astype(np.float32, copy=False)
            with self._lock:
                emb_out = self._rec_session.run([self._rec_output_name], {self._rec_input_name: blob})[0]
            out_embs.append(_l2_normalize(emb_out[0]))
        return out_embs

    def _detect_one(self, image_path: Path) -> list[FaceDetection]:
        return self.detect_faces([image_path])[0]

    def detect_faces(self, image_paths: Sequence[Path]) -> list[list[FaceDetection]]:
        if not image_paths:
            return []
        rgb_cache = _get_batch_rgb_cache()
        prepped = _map_preprocess(
            lambda p: self._prepare_det_item(p, rgb_cache=rgb_cache),
            image_paths,
        )
        per_image_pending: list[list[tuple[tuple[float, float, float, float], float, bytes]]] = [
            [] for _ in image_paths
        ]
        all_rec_tensors: list[np.ndarray] = []

        for img_idx, (img, orig_w, orig_h, scale, det_chw) in enumerate(prepped):
            if img is None or det_chw is None:
                continue
            det_blob = det_chw[None, ...]
            with self._lock:
                det_outs = self._det_session.run(
                    self._det_output_names, {self._det_input_name: det_blob}
                )
            raw_faces = decode_scrfd_outputs(
                det_outs,
                input_size=self.det_size,
                strides=self.strides,
                num_anchors=self.num_anchors,
                det_scale=scale,
                orig_width=orig_w,
                orig_height=orig_h,
                conf_threshold=float(getattr(self, "conf_threshold", 0.5)),
                nms_threshold=0.4,
                max_faces=int(getattr(self, "max_faces", 8)),
            )
            for box_xyxy, score, kps in raw_faces:
                aligned = _align_face_crop(img, box_xyxy, kps, rec_size=self.rec_size)
                rec_rgb = np.asarray(aligned, dtype=np.float32)
                if getattr(self, "rec_color_order", "rgb") == "bgr":
                    rec_rgb = rec_rgb[:, :, ::-1].copy()
                rec_arr = rec_rgb / 127.5 - 1.0
                rec_chw = np.transpose(rec_arr, (2, 0, 1))
                buf = io.BytesIO()
                aligned.save(buf, format="WEBP", quality=82)
                box_norm = (
                    float(box_xyxy[0]) / float(orig_w),
                    float(box_xyxy[1]) / float(orig_h),
                    float(box_xyxy[2]) / float(orig_w),
                    float(box_xyxy[3]) / float(orig_h),
                )
                per_image_pending[img_idx].append((box_norm, score, buf.getvalue()))
                all_rec_tensors.append(rec_chw)

        all_embs = self._run_rec_batch(all_rec_tensors)
        results: list[list[FaceDetection]] = []
        cursor = 0
        for pending in per_image_pending:
            dets: list[FaceDetection] = []
            for box_norm, score, crop_bytes in pending:
                emb = all_embs[cursor]
                cursor += 1
                dets.append(
                    FaceDetection(
                        box_norm=box_norm,
                        embedding=emb.astype(np.float32).tolist(),
                        confidence=score,
                        crop_bytes=crop_bytes,
                    )
                )
            results.append(dets)
        return results


class PpOcrDbCtcOnnxBackend:
    """`core:ocr` backend for `ppocr_db_ctc_onnx` (PP-OCR v6 det + v5 rec)."""

    def __init__(self, pkg: DiscoveredModelPackage, ort: Any, providers: Sequence[str]) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.det_max_side = int(contract.get("detMaxSide") or 960)
        self.color_order = str(contract.get("colorOrder") or "bgr").strip().lower()
        self.det_thresh = float(contract.get("detThresh", 0.2))
        self.box_thresh = float(contract.get("boxThresh", 0.45))
        self.unclip_ratio = float(contract.get("unclipRatio", 1.4))
        self.min_confidence = float(contract.get("minConfidence", 0.35))
        self.max_regions = int(contract.get("maxRegions", 64))
        self.det_mean = np.asarray(
            contract.get("detMean") or [0.485, 0.456, 0.406], dtype=np.float32
        ).reshape(3, 1, 1)
        self.det_std = np.asarray(
            contract.get("detStd") or [0.229, 0.224, 0.225], dtype=np.float32
        ).reshape(3, 1, 1)
        self.rec_height = int(contract.get("recInputHeight") or 48)
        self.rec_max_width = int(contract.get("recMaxWidth") or 1280)
        self.blank_index = int(contract.get("blankIndex") or 0)
        dict_raw = pkg.read_member(str(files["dictionary"])).decode("utf-8", errors="replace")
        self.char_dict = [line.rstrip("\r\n") for line in dict_raw.splitlines()]
        self._det_session = _make_ort_session(ort, pkg.read_member(str(files["detectorModel"])), providers)
        self._rec_session = _make_ort_session(ort, pkg.read_member(str(files["recognizerModel"])), providers)
        det_eps = (
            set(self._det_session.get_providers())
            if hasattr(self._det_session, "get_providers")
            else set()
        )
        self._det_has_gpu = bool(det_eps & {"CUDAExecutionProvider", "DmlExecutionProvider"})
        det_inp = self._det_session.get_inputs()[0]
        self._det_input_name = det_inp.name
        self._det_fixed_batch_one = bool(det_inp.shape and det_inp.shape[0] == 1)
        self._det_output_name = self._det_session.get_outputs()[0].name
        rec_inp = self._rec_session.get_inputs()[0]
        self._rec_input_name = rec_inp.name
        self._rec_fixed_batch_one = bool(rec_inp.shape and rec_inp.shape[0] == 1)
        self._rec_output_name = self._rec_session.get_outputs()[0].name
        self._lock = threading.Lock()

    def set_det_limit_side(self, max_side: int) -> None:
        if 320 <= int(max_side) <= 2560:
            self.det_max_side = int(max_side)

    def apply_tuning(self, tuning: Any) -> None:
        if hasattr(tuning, "ocr_det_limit_side"):
            self.set_det_limit_side(int(tuning.ocr_det_limit_side))
        if hasattr(tuning, "ocr_min_confidence"):
            self.min_confidence = float(tuning.ocr_min_confidence)
        if hasattr(tuning, "ocr_max_regions"):
            self.max_regions = int(tuning.ocr_max_regions)

    def _prepare_det_item(
        self,
        image_path: Path,
        *,
        rgb_cache: Mapping[Path, Image.Image] | None = None,
    ) -> tuple[Image.Image | None, int, int, tuple[int, int] | None, np.ndarray | None]:
        img = _open_rgb_image(image_path, max_dim=2048, rgb_cache=rgb_cache)
        orig_w, orig_h = img.size
        if orig_w <= 0 or orig_h <= 0:
            return None, 0, 0, None, None
        max_side = max(orig_w, orig_h)
        ratio = self.det_max_side / float(max_side) if max_side > self.det_max_side else 1.0
        rw = max(32, int(round(orig_w * ratio / 32.0)) * 32)
        rh = max(32, int(round(orig_h * ratio / 32.0)) * 32)
        det_img = img.resize((rw, rh), Image.Resampling.BILINEAR)
        arr_hwc = np.asarray(det_img, dtype=np.float32)
        if self.color_order == "bgr":
            arr_hwc = arr_hwc[:, :, ::-1]
        det_arr = np.transpose(arr_hwc / 255.0, (2, 0, 1))
        det_chw = (det_arr - self.det_mean) / self.det_std
        return img, orig_w, orig_h, (rw, rh), det_chw.astype(np.float32, copy=False)

    def _run_rec_bucketed(
        self,
        crops: list[tuple[int, np.ndarray, int]],
    ) -> list[tuple[int, str, float]]:
        """Run width-bucketed batched CTC recognition across crop tensors."""
        if not crops:
            return []
        by_bucket: dict[int, list[int]] = {}
        for idx, (_, _, bucket_w) in enumerate(crops):
            by_bucket.setdefault(bucket_w, []).append(idx)

        decoded: list[tuple[int, str, float] | None] = [None] * len(crops)
        for bucket_w, idxs in by_bucket.items():
            if not self._rec_fixed_batch_one and len(idxs) > 1:
                try:
                    for start in range(0, len(idxs), 32):
                        sub_idxs = idxs[start : start + 32]
                        batch = np.zeros(
                            (len(sub_idxs), 3, self.rec_height, bucket_w),
                            dtype=np.float32,
                        )
                        for b_row, c_idx in enumerate(sub_idxs):
                            chw = crops[c_idx][1]
                            batch[b_row, :, :, : chw.shape[2]] = chw
                        with self._lock:
                            rec_out = self._rec_session.run(
                                [self._rec_output_name], {self._rec_input_name: batch}
                            )[0]
                        for b_row, c_idx in enumerate(sub_idxs):
                            text, conf = ctc_decode(
                                rec_out[b_row], self.char_dict, blank_index=self.blank_index
                            )
                            decoded[c_idx] = (crops[c_idx][0], text, conf)
                    continue
                except Exception:
                    logger.debug(
                        "OCR recognizer rejected bucketed batch width=%d; falling back per-crop",
                        bucket_w,
                        exc_info=True,
                    )

            for c_idx in idxs:
                img_idx, chw, _ = crops[c_idx]
                blob = np.expand_dims(chw, axis=0).astype(np.float32, copy=False)
                with self._lock:
                    rec_out = self._rec_session.run(
                        [self._rec_output_name], {self._rec_input_name: blob}
                    )[0]
                text, conf = ctc_decode(
                    rec_out[0], self.char_dict, blank_index=self.blank_index
                )
                decoded[c_idx] = (img_idx, text, conf)

        return [item for item in decoded if item is not None]

    def _recognize_one(self, image_path: Path) -> OcrResult:
        return self.recognize_text([image_path])[0]

    def recognize_text(self, image_paths: Sequence[Path]) -> list[OcrResult]:
        if not image_paths:
            return []
        rgb_cache = _get_batch_rgb_cache()
        prepped = _map_preprocess(
            lambda p: self._prepare_det_item(p, rgb_cache=rgb_cache),
            image_paths,
        )

        # Group detector runs by exact aligned (rw, rh) shape for same-aspect batching
        det_prob_maps: list[np.ndarray | None] = [None] * len(image_paths)
        by_shape: dict[tuple[int, int], list[int]] = {}
        for idx, (_, _, _, shape_hw, det_chw) in enumerate(prepped):
            if shape_hw is not None and det_chw is not None:
                by_shape.setdefault(shape_hw, []).append(idx)

        det_sub_batch = 8 if bool(getattr(self, "_det_has_gpu", False)) else 4
        for shape_hw, idxs in by_shape.items():
            if not self._det_fixed_batch_one and len(idxs) > 1:
                try:
                    for start in range(0, len(idxs), det_sub_batch):
                        sub_idxs = idxs[start : start + det_sub_batch]
                        batch = np.stack([prepped[i][4] for i in sub_idxs], axis=0)  # type: ignore[arg-type]
                        with self._lock:
                            det_out = self._det_session.run(
                                [self._det_output_name], {self._det_input_name: batch}
                            )[0]
                        for b_row, i_orig in enumerate(sub_idxs):
                            det_prob_maps[i_orig] = np.asarray(det_out[b_row, 0], dtype=np.float32)
                    continue
                except Exception:
                    logger.debug(
                        "OCR detector rejected stacked batch shape=%s; falling back per-image",
                        shape_hw,
                        exc_info=True,
                    )

            for i_orig in idxs:
                det_chw = prepped[i_orig][4]
                assert det_chw is not None
                with self._lock:
                    det_out = self._det_session.run(
                        [self._det_output_name], {self._det_input_name: det_chw[None, ...]}
                    )[0]
                det_prob_maps[i_orig] = np.asarray(det_out[0, 0], dtype=np.float32)

        max_regions = int(getattr(self, "max_regions", 64))
        min_conf = float(getattr(self, "min_confidence", 0.35))
        pending_crops: list[tuple[int, np.ndarray, int]] = []
        for img_idx, (img, orig_w, orig_h, _, _) in enumerate(prepped):
            prob_map = det_prob_maps[img_idx]
            if img is None or prob_map is None:
                continue
            crops = _crop_db_regions(
                prob_map,
                img,
                thresh=self.det_thresh,
                box_thresh=self.box_thresh,
                unclip_ratio=self.unclip_ratio,
                max_regions=max_regions,
            )
            for crop in crops:
                cw, ch = crop.size
                if cw <= 0 or ch <= 0:
                    continue
                if ch > cw * 1.6 and cw >= 12:
                    crop = crop.rotate(90, expand=True)
                    cw, ch = crop.size
                target_w = max(8, min(self.rec_max_width, int(round(cw * (self.rec_height / float(ch))))))
                rec_img = crop.resize((target_w, self.rec_height), Image.Resampling.BILINEAR)
                rec_hwc = np.asarray(rec_img, dtype=np.float32)
                if self.color_order == "bgr":
                    rec_hwc = rec_hwc[:, :, ::-1]
                rec_arr = rec_hwc / 127.5 - 1.0
                rec_chw = np.transpose(rec_arr, (2, 0, 1))
                bucket_w = min(self.rec_max_width, max(32, ((target_w + 31) // 32) * 32))
                pending_crops.append((img_idx, rec_chw, bucket_w))

        decoded = self._run_rec_bucketed(pending_crops)
        per_image_regions: list[list[str]] = [[] for _ in image_paths]
        per_image_confs: list[list[float]] = [[] for _ in image_paths]
        for img_idx, text, conf in decoded:
            if text and conf >= min_conf:
                per_image_regions[img_idx].append(text)
                per_image_confs[img_idx].append(conf)

        results: list[OcrResult] = []
        for regions, confs in zip(per_image_regions, per_image_confs):
            if not regions:
                results.append(OcrResult())
            else:
                results.append(
                    OcrResult(
                        text="\n".join(regions),
                        regions=regions,
                        confidence=float(np.mean(confs)),
                    )
                )
        return results


def _join_subword_tokens(tokens: Sequence[str]) -> str:
    """Join FunASR `@@` BPE subwords and SentencePiece `▁` markers cleanly."""
    pieces: list[str] = []
    for raw in tokens:
        if not raw or raw in _ASR_SPECIAL_TOKENS:
            continue
        if raw.startswith("<|") and raw.endswith("|>"):
            continue
        pieces.append(raw)
    text = "".join(pieces)
    text = text.replace("@@ ", "").replace("@@", "").replace("\u2581", " ")
    return " ".join(text.split()).strip()


def decode_ctc_generic(
    logits_txc: np.ndarray,
    tokens: Sequence[str],
    *,
    blank_id: int = 0,
) -> str:
    """Greedy CTC collapse over arbitrary token vocabularies (FireRedASR2-CTC / Conformer-CTC)."""
    arr = np.asarray(logits_txc, dtype=np.float32)
    if arr.ndim != 2 or arr.shape[0] == 0 or not tokens:
        return ""
    ids = np.argmax(arr, axis=1)
    kept: list[str] = []
    prev = -1
    n_tok = len(tokens)
    for raw_id in ids:
        cid = int(raw_id)
        if cid != blank_id and cid != prev and 0 <= cid < n_tok:
            kept.append(tokens[cid])
        prev = cid
    return _join_subword_tokens(kept)


def decode_paraformer_logits(
    logits_txc: np.ndarray,
    tokens: Sequence[str],
    *,
    token_num: int | None = None,
) -> str:
    """Decode non-autoregressive Paraformer logits `[T, V]` with optional CIF `token_num`."""
    arr = np.asarray(logits_txc, dtype=np.float32)
    if arr.ndim != 2 or arr.shape[0] == 0 or not tokens:
        return ""
    ids = np.argmax(arr, axis=1)
    limit = min(int(token_num), ids.shape[0]) if (token_num is not None and token_num > 0) else ids.shape[0]
    kept: list[str] = []
    n_tok = len(tokens)
    for idx in range(limit):
        cid = int(ids[idx])
        if 0 <= cid < n_tok:
            tok = tokens[cid]
            if token_num is None and tok in ("</s>", "<eos>"):
                break
            kept.append(tok)
    return _join_subword_tokens(kept)


def _whisper_mel_filterbank(sample_rate: int = 16000, n_fft: int = 400, n_mels: int = 128) -> np.ndarray:
    """Pure-NumPy Slaney-scale mel filterbank matching OpenAI Whisper."""
    f_min = 0.0
    f_max = sample_rate / 2.0
    freqs = np.linspace(0.0, f_max, n_fft // 2 + 1, dtype=np.float64)

    def _hz_to_mel(hz: np.ndarray | float) -> np.ndarray | float:
        f_sp = 200.0 / 3.0
        min_log_hz = 1000.0
        min_log_mel = min_log_hz / f_sp
        logstep = math.log(6.4) / 27.0
        arr = np.asarray(hz, dtype=np.float64)
        out = arr / f_sp
        mask = arr >= min_log_hz
        out = np.where(mask, min_log_mel + np.log(np.maximum(arr, min_log_hz) / min_log_hz) / logstep, out)
        return float(out) if np.ndim(hz) == 0 else out

    def _mel_to_hz(mel: np.ndarray) -> np.ndarray:
        f_sp = 200.0 / 3.0
        min_log_hz = 1000.0
        min_log_mel = min_log_hz / f_sp
        logstep = math.log(6.4) / 27.0
        out = f_sp * mel
        mask = mel >= min_log_mel
        out = np.where(mask, min_log_hz * np.exp(logstep * (mel - min_log_mel)), out)
        return out

    m_min = _hz_to_mel(f_min)
    m_max = _hz_to_mel(f_max)
    m_pts = np.linspace(m_min, m_max, n_mels + 2)
    f_pts = _mel_to_hz(m_pts)
    f_diff = np.diff(f_pts)
    ramps = f_pts[:, None] - freqs[None, :]
    fb = np.zeros((n_mels, n_fft // 2 + 1), dtype=np.float64)
    for i in range(n_mels):
        lower = -ramps[i] / max(f_diff[i], 1e-12)
        upper = ramps[i + 2] / max(f_diff[i + 1], 1e-12)
        fb[i] = np.maximum(0.0, np.minimum(lower, upper))
    enorm = 2.0 / np.maximum(f_pts[2 : n_mels + 2] - f_pts[:n_mels], 1e-12)
    fb *= enorm[:, None]
    return fb.astype(np.float32)


def compute_whisper_log_mel(
    samples_16k: np.ndarray,
    *,
    n_mels: int = 128,
    n_fft: int = 400,
    hop_length: int = 160,
    target_frames: int = 3000,
    mel_fb: np.ndarray | None = None,
) -> np.ndarray:
    """Compute OpenAI Whisper log-mel spectrogram `[1, n_mels, target_frames]` in float32."""
    wav = np.asarray(samples_16k, dtype=np.float32).reshape(-1)
    max_samples = target_frames * hop_length
    if wav.size > max_samples:
        wav = wav[:max_samples]
    elif wav.size < max_samples:
        wav = np.pad(wav, (0, max_samples - wav.size))
    pad = n_fft // 2
    padded = np.pad(wav, (pad, pad), mode="reflect")
    win = np.hanning(n_fft + 1)[:-1].astype(np.float32)
    n_frames = target_frames
    idx = np.arange(n_fft)[None, :] + (np.arange(n_frames) * hop_length)[:, None]
    frames = padded[idx] * win[None, :]
    stft = np.fft.rfft(frames, n=n_fft, axis=1)
    mag_sq = (np.abs(stft) ** 2).astype(np.float32)
    fb = mel_fb if mel_fb is not None else _whisper_mel_filterbank(16000, n_fft, n_mels)
    mel = fb @ mag_sq.T  # [n_mels, target_frames]
    log_mel = np.log10(np.maximum(mel, 1e-10))
    log_mel = np.maximum(log_mel, float(log_mel.max()) - 8.0)
    log_mel = (log_mel + 4.0) / 4.0
    return log_mel[None, :, :].astype(np.float32, copy=False)


def parse_whisper_tokens(tokens_text: str) -> list[bytes]:
    """Parse `sherpa-onnx` Whisper `tokens.txt` (`<base64_piece> <id>`) into byte pieces."""
    by_id: dict[int, bytes] = {}
    for line in tokens_text.splitlines():
        raw = line.rstrip("\r\n")
        if not raw:
            continue
        parts = raw.split()
        if len(parts) < 2 or not parts[-1].isdigit():
            continue
        tid = int(parts[-1])
        tok_str = parts[0]
        try:
            piece = base64.b64decode(tok_str.encode("ascii"), validate=True)
        except Exception:
            piece = tok_str.encode("utf-8", errors="replace")
        by_id[tid] = piece
    if not by_id:
        return []
    max_id = max(by_id.keys())
    out = [b""] * (max_id + 1)
    for tid, piece in by_id.items():
        out[tid] = piece
    return out


class _BaseVadOnnxAsrBackend:
    """Shared Silero VAD (v4/v5) + energy-fallback segmentation base for pure-ONNX ASR backends."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        asr_device: str = "auto",
    ) -> None:
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.provider_id = pkg.provider_id
        self.model_id = pkg.model_id
        self.model_version = pkg.model_version
        self.vad_threshold = float(contract.get("vadThreshold", 0.5))
        self.min_speech_ms = int(contract.get("minSpeechMs", 250))
        self.min_silence_ms = int(contract.get("minSilenceMs", 350))
        self.max_segment_ms = int(contract.get("maxSegmentMs", 28_000))
        self._ort = ort
        self._providers = providers
        self._asr_device = asr_device
        self.active_providers: list[str] = list(providers)
        self._vad_session: Any | None = None
        self._vad_mode = "energy"
        self._vad_lock = threading.Lock()
        self._asr_lock = threading.Lock()
        self._lock = self._asr_lock

    def _init_vad_session(self, pkg: DiscoveredModelPackage) -> None:
        files = pkg.manifest.get("files") or {}
        if files.get("vadModel") and pkg.has_member(str(files["vadModel"])):
            self._vad_session = _make_ort_cpu_session(
                self._ort,
                pkg.read_member(str(files["vadModel"])),
                intra_threads=1,
                inter_threads=1,
            )
            vad_in_names = {i.name for i in self._vad_session.get_inputs()}
            self._vad_mode = "silero_v5" if "state" in vad_in_names else "silero_v4"

    def _create_asr_session(
        self,
        pkg: DiscoveredModelPackage,
        model_rel: str,
        *,
        prefer_cpu: bool = False,
    ) -> Any:
        norm_asr_dev = str(self._asr_device or "auto").strip().lower()
        is_quant_asr = "int8" in model_rel.lower() or "quant" in model_rel.lower() or prefer_cpu
        has_cuda = "CUDAExecutionProvider" in self._providers
        use_cpu = (norm_asr_dev == "cpu") or (norm_asr_dev == "auto" and is_quant_asr and has_cuda)
        if use_cpu:
            intra_threads = min(4, max(2, (os.cpu_count() or 4) // 4))
            sess = _make_ort_cpu_session(
                self._ort,
                pkg.read_member(model_rel),
                intra_threads=intra_threads,
                inter_threads=1,
            )
            self.active_providers = ["CPUExecutionProvider"]
            return sess
        self.active_providers = list(self._providers)
        return _make_ort_session(self._ort, pkg.read_member(model_rel), self._providers)

    def apply_tuning(self, tuning: Any) -> None:
        if hasattr(tuning, "vad_threshold"):
            self.vad_threshold = float(tuning.vad_threshold)
        if hasattr(tuning, "vad_min_speech_ms"):
            self.min_speech_ms = int(tuning.vad_min_speech_ms)

    def _run_vad(self, samples: np.ndarray) -> list[tuple[int, int]]:
        total_ms = int(round(samples.size * 1000.0 / 16000.0))
        if total_ms < self.min_speech_ms:
            return [(0, total_ms)] if total_ms > 50 else []
        win = 512  # 32ms @ 16kHz
        n_steps = int(math.ceil(samples.size / float(win)))
        padded = np.pad(samples, (0, max(0, n_steps * win - samples.size)))
        probs: list[float] = []

        if self._vad_session is None:
            for i in range(n_steps):
                chunk = padded[i * win : (i + 1) * win]
                rms = float(np.sqrt(np.mean(chunk * chunk)))
                probs.append(1.0 if rms >= 0.012 else 0.0)
        elif self._vad_mode == "silero_v5":
            state = np.zeros((2, 1, 128), dtype=np.float32)
            context = np.zeros((1, 64), dtype=np.float32)
            sr_arr = np.array(16000, dtype=np.int64)
            with self._vad_lock:
                for i in range(n_steps):
                    chunk = padded[i * win : (i + 1) * win][None, :]
                    x = np.concatenate([context, chunk], axis=1)
                    out, state = self._vad_session.run(
                        None, {"input": x, "state": state, "sr": sr_arr}
                    )
                    context = chunk[:, -64:]
                    probs.append(float(np.asarray(out).reshape(-1)[0]))
        else:
            h = np.zeros((2, 1, 64), dtype=np.float32)
            c = np.zeros((2, 1, 64), dtype=np.float32)
            sr_arr = np.array([16000], dtype=np.int64)
            with self._vad_lock:
                for i in range(n_steps):
                    chunk = padded[i * win : (i + 1) * win][None, :]
                    out, h, c = self._vad_session.run(
                        None, {"input": chunk, "sr": sr_arr, "h": h, "c": c}
                    )
                    probs.append(float(np.asarray(out).reshape(-1)[0]))

        return merge_vad_frame_probs(
            probs,
            window_ms=win * 1000.0 / 16000.0,
            total_duration_ms=total_ms,
            threshold=self.vad_threshold,
            min_speech_ms=self.min_speech_ms,
            min_silence_ms=self.min_silence_ms,
            max_segment_ms=self.max_segment_ms,
        )

    def _transcribe_chunk(self, chunk_16k: np.ndarray) -> str:
        raise NotImplementedError

    def transcribe(self, audio_wav_path: Path) -> AsrResult:
        wav = Path(audio_wav_path)
        if not wav.is_file():
            return AsrResult()
        samples, _sr = read_wav_mono_16k(wav)
        if samples.size == 0:
            return AsrResult()
        spans = self._run_vad(samples)
        if not spans:
            return AsrResult()
        segments: list[AsrSegment] = []
        for start_ms, end_ms in spans:
            s_idx = max(0, int(round(start_ms * 16.0)))
            e_idx = min(samples.size, int(round(end_ms * 16.0)))
            if (e_idx - s_idx) < 400:
                continue
            text = self._transcribe_chunk(samples[s_idx:e_idx])
            if text:
                segments.append(AsrSegment(start_ms=start_ms, end_ms=end_ms, text=text))
        if not segments:
            return AsrResult()
        return AsrResult(
            text="\n".join(seg.text for seg in segments),
            segments=segments,
        )


class SenseVoiceVadOnnxAsrBackend(_BaseVadOnnxAsrBackend):
    """Pure-ONNX `AsrBackend` pairing `Silero VAD` (v4/v5) + `SenseVoice-Small`."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        asr_device: str = "auto",
    ) -> None:
        super().__init__(pkg, ort, providers, asr_device=asr_device)
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.num_mels = int(contract.get("numMels") or 80)
        self.lfr_m = int(contract.get("lfrM") or 7)
        self.lfr_n = int(contract.get("lfrN") or 6)
        self.blank_id = int(contract.get("blankIndex") or 0)
        self.language_id = int(contract.get("languageId", 0))  # 0 = auto (zh/en/ja/ko/yue)
        self.text_norm_id = int(contract.get("textNormId", 14))  # 14 = with_itn, 15 = without_itn

        self.tokens = parse_sensevoice_tokens(
            pkg.read_member(str(files["tokens"])).decode("utf-8", errors="replace")
        )
        self.cmvn_means: np.ndarray | None = None
        self.cmvn_vars: np.ndarray | None = None
        if files.get("cmvn") and pkg.has_member(str(files["cmvn"])):
            parsed = parse_kaldi_am_mvn(
                pkg.read_member(str(files["cmvn"])).decode("utf-8", errors="replace")
            )
            if parsed is not None:
                self.cmvn_means, self.cmvn_vars = parsed
        self._mel_fb = _kaldi_mel_filterbank(16000, 512, self.num_mels)

        asr_rel = str(files["asrModel"])
        self._asr_session = self._create_asr_session(
            pkg, asr_rel, prefer_cpu=bool(contract.get("preferCpu", False))
        )
        self._init_vad_session(pkg)
        self._asr_inputs = {i.name: i for i in self._asr_session.get_inputs()}
        self._asr_output_name = self._asr_session.get_outputs()[0].name
        if self.cmvn_means is None or self.cmvn_vars is None:
            try:
                model_meta = self._asr_session.get_modelmeta()
                meta_map = getattr(model_meta, "custom_metadata_map", None)
                parsed_meta = parse_onnx_metadata_cmvn(meta_map)
                expected_dim = self.num_mels * self.lfr_m
                if parsed_meta is not None and parsed_meta[0].size == expected_dim:
                    self.cmvn_means, self.cmvn_vars = parsed_meta
                    logger.info(
                        "Loaded SenseVoice CMVN (%d dims) from ONNX custom_metadata_map",
                        expected_dim,
                    )
            except Exception:
                logger.debug("Unable to inspect SenseVoice ONNX metadata for CMVN", exc_info=True)

    def _transcribe_chunk(self, chunk_16k: np.ndarray) -> str:
        feats = compute_sensevoice_fbank_lfr(
            chunk_16k,
            num_mels=self.num_mels,
            lfr_m=self.lfr_m,
            lfr_n=self.lfr_n,
            cmvn_means=self.cmvn_means,
            cmvn_vars=self.cmvn_vars,
            mel_fb=self._mel_fb,
        )
        t_len = feats.shape[0]
        feed: dict[str, Any] = {}
        for name, meta in self._asr_inputs.items():
            low = name.lower()
            is_i32 = "int32" in (meta.type or "")
            idtype = np.int32 if is_i32 else np.int64
            if low in ("x", "speech", "feats", "input"):
                feed[name] = feats[None, :, :]
            elif "len" in low:
                feed[name] = np.array([t_len], dtype=idtype)
            elif "lang" in low:
                feed[name] = np.array([self.language_id], dtype=idtype)
            elif "norm" in low or "itn" in low:
                feed[name] = np.array([self.text_norm_id], dtype=idtype)
        with self._asr_lock:
            logits = self._asr_session.run([self._asr_output_name], feed)[0]
        return decode_sensevoice_ctc(logits[0], self.tokens, blank_id=self.blank_id)


class ParaformerVadOnnxAsrBackend(_BaseVadOnnxAsrBackend):
    """Pure-ONNX `AsrBackend` pairing `Silero VAD` + FunASR `Paraformer-Zh`."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        asr_device: str = "auto",
    ) -> None:
        super().__init__(pkg, ort, providers, asr_device=asr_device)
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.num_mels = int(contract.get("numMels") or 80)
        self.lfr_m = int(contract.get("lfrM") or 7)
        self.lfr_n = int(contract.get("lfrN") or 6)
        self.tokens = parse_sensevoice_tokens(
            pkg.read_member(str(files["tokens"])).decode("utf-8", errors="replace")
        )
        self.cmvn_means: np.ndarray | None = None
        self.cmvn_vars: np.ndarray | None = None
        if files.get("cmvn") and pkg.has_member(str(files["cmvn"])):
            parsed = parse_kaldi_am_mvn(
                pkg.read_member(str(files["cmvn"])).decode("utf-8", errors="replace")
            )
            if parsed is not None:
                self.cmvn_means, self.cmvn_vars = parsed
        self._mel_fb = _kaldi_mel_filterbank(16000, 512, self.num_mels)

        asr_rel = str(files.get("asrModel") or files["model"])
        self._asr_session = self._create_asr_session(
            pkg, asr_rel, prefer_cpu=bool(contract.get("preferCpu", False))
        )
        self._init_vad_session(pkg)
        self._asr_inputs = {i.name: i for i in self._asr_session.get_inputs()}
        self._asr_output_names = [o.name for o in self._asr_session.get_outputs()]
        try:
            meta_map = getattr(self._asr_session.get_modelmeta(), "custom_metadata_map", None) or {}
            if meta_map.get("lfr_window_size") and "lfrM" not in contract:
                self.lfr_m = int(meta_map["lfr_window_size"])
            if meta_map.get("lfr_window_shift") and "lfrN" not in contract:
                self.lfr_n = int(meta_map["lfr_window_shift"])
            if self.cmvn_means is None or self.cmvn_vars is None:
                parsed_meta = parse_onnx_metadata_cmvn(meta_map)
                expected_dim = self.num_mels * self.lfr_m
                if parsed_meta is not None and parsed_meta[0].size == expected_dim:
                    self.cmvn_means, self.cmvn_vars = parsed_meta
        except Exception:
            logger.debug("Unable to inspect Paraformer ONNX metadata", exc_info=True)

    def _transcribe_chunk(self, chunk_16k: np.ndarray) -> str:
        feats = compute_sensevoice_fbank_lfr(
            chunk_16k,
            num_mels=self.num_mels,
            lfr_m=self.lfr_m,
            lfr_n=self.lfr_n,
            cmvn_means=self.cmvn_means,
            cmvn_vars=self.cmvn_vars,
            mel_fb=self._mel_fb,
        )
        t_len = feats.shape[0]
        feed: dict[str, Any] = {}
        for name, meta in self._asr_inputs.items():
            low = name.lower()
            idtype = np.int32 if "int32" in (meta.type or "") else np.int64
            if "len" in low:
                feed[name] = np.array([t_len], dtype=idtype)
            else:
                feed[name] = feats[None, :, :]
        with self._asr_lock:
            outputs = self._asr_session.run(self._asr_output_names, feed)
        logits = np.asarray(outputs[0])[0]
        token_num: int | None = None
        if len(outputs) >= 2:
            raw_tn = np.asarray(outputs[1]).reshape(-1)
            if raw_tn.size > 0 and math.isfinite(float(raw_tn[0])):
                token_num = int(round(float(raw_tn[0])))
        return decode_paraformer_logits(logits, self.tokens, token_num=token_num)


class FireRedAsrCtcVadOnnxAsrBackend(_BaseVadOnnxAsrBackend):
    """Pure-ONNX `AsrBackend` pairing `Silero VAD` + `FireRedASR2-CTC`."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        asr_device: str = "auto",
    ) -> None:
        super().__init__(pkg, ort, providers, asr_device=asr_device)
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        self.num_mels = int(contract.get("numMels") or 80)
        self.lfr_m = int(contract.get("lfrM") or 1)
        self.lfr_n = int(contract.get("lfrN") or 1)
        self.blank_id = int(contract.get("blankIndex") or 0)
        self.tokens = parse_sensevoice_tokens(
            pkg.read_member(str(files["tokens"])).decode("utf-8", errors="replace")
        )
        self.cmvn_means: np.ndarray | None = None
        self.cmvn_vars: np.ndarray | None = None
        if files.get("cmvn") and pkg.has_member(str(files["cmvn"])):
            parsed = parse_kaldi_am_mvn(
                pkg.read_member(str(files["cmvn"])).decode("utf-8", errors="replace")
            )
            if parsed is not None:
                self.cmvn_means, self.cmvn_vars = parsed
        self._mel_fb = _kaldi_mel_filterbank(16000, 512, self.num_mels)

        asr_rel = str(files.get("asrModel") or files["model"])
        self._asr_session = self._create_asr_session(
            pkg, asr_rel, prefer_cpu=bool(contract.get("preferCpu", False))
        )
        self._init_vad_session(pkg)
        self._asr_inputs = {i.name: i for i in self._asr_session.get_inputs()}
        self._asr_output_name = self._asr_session.get_outputs()[0].name
        try:
            meta_map = getattr(self._asr_session.get_modelmeta(), "custom_metadata_map", None) or {}
            if meta_map.get("lfr_window_size") and "lfrM" not in contract:
                self.lfr_m = int(meta_map["lfr_window_size"])
            if meta_map.get("lfr_window_shift") and "lfrN" not in contract:
                self.lfr_n = int(meta_map["lfr_window_shift"])
            if self.cmvn_means is None or self.cmvn_vars is None:
                parsed_meta = parse_onnx_metadata_cmvn(meta_map)
                expected_dim = self.num_mels * self.lfr_m
                if parsed_meta is not None and parsed_meta[0].size == expected_dim:
                    self.cmvn_means, self.cmvn_vars = parsed_meta
        except Exception:
            logger.debug("Unable to inspect FireRedASR2-CTC ONNX metadata", exc_info=True)

    def _transcribe_chunk(self, chunk_16k: np.ndarray) -> str:
        feats = compute_sensevoice_fbank_lfr(
            chunk_16k,
            num_mels=self.num_mels,
            lfr_m=self.lfr_m,
            lfr_n=self.lfr_n,
            cmvn_means=self.cmvn_means,
            cmvn_vars=self.cmvn_vars,
            mel_fb=self._mel_fb,
        )
        t_len = feats.shape[0]
        feed: dict[str, Any] = {}
        for name, meta in self._asr_inputs.items():
            low = name.lower()
            idtype = np.int32 if "int32" in (meta.type or "") else np.int64
            if "len" in low:
                feed[name] = np.array([t_len], dtype=idtype)
            else:
                feed[name] = feats[None, :, :]
        with self._asr_lock:
            logits = self._asr_session.run([self._asr_output_name], feed)[0]
        return decode_ctc_generic(np.asarray(logits)[0], self.tokens, blank_id=self.blank_id)


class WhisperVadOnnxAsrBackend(_BaseVadOnnxAsrBackend):
    """Pure-ONNX `AsrBackend` pairing `Silero VAD` + `sherpa-onnx` Whisper (e.g. Large-v3-Turbo)."""

    def __init__(
        self,
        pkg: DiscoveredModelPackage,
        ort: Any,
        providers: Sequence[str],
        *,
        asr_device: str = "auto",
    ) -> None:
        super().__init__(pkg, ort, providers, asr_device=asr_device)
        files = pkg.manifest.get("files") or {}
        contract = pkg.manifest.get("contract") or {}
        enc_rel = str(files["encoderModel"])
        dec_rel = str(files["decoderModel"])
        self._enc_session = self._create_asr_session(
            pkg, enc_rel, prefer_cpu=bool(contract.get("preferCpu", False))
        )
        self._dec_session = self._create_asr_session(
            pkg, dec_rel, prefer_cpu=bool(contract.get("preferCpu", False))
        )
        self._init_vad_session(pkg)
        self._enc_input_name = self._enc_session.get_inputs()[0].name
        self._enc_output_names = [o.name for o in self._enc_session.get_outputs()]
        self._dec_input_names = [i.name for i in self._dec_session.get_inputs()]
        self._dec_output_names = [o.name for o in self._dec_session.get_outputs()]

        meta: dict[str, str] = {}
        try:
            enc_meta = getattr(self._enc_session.get_modelmeta(), "custom_metadata_map", None) or {}
            dec_meta = getattr(self._dec_session.get_modelmeta(), "custom_metadata_map", None) or {}
            meta.update({str(k): str(v) for k, v in enc_meta.items()})
            meta.update({str(k): str(v) for k, v in dec_meta.items()})
        except Exception:
            logger.debug("Unable to read Whisper ONNX custom_metadata_map", exc_info=True)

        enc_shape = self._enc_session.get_inputs()[0].shape or []
        inferred_mels = int(enc_shape[1]) if (len(enc_shape) == 3 and isinstance(enc_shape[1], int) and enc_shape[1] > 0) else 128
        self.num_mels = int(contract.get("numMels") or meta.get("n_mels") or inferred_mels)
        self.n_text_layer = int(contract.get("nTextLayer") or meta.get("n_text_layer") or 4)
        self.n_text_ctx = int(contract.get("nTextCtx") or meta.get("n_text_ctx") or 448)
        self.n_text_state = int(contract.get("nTextState") or meta.get("n_text_state") or 1280)
        self.sot_id = int(contract.get("sotTokenId") or meta.get("sot") or 50258)
        self.eot_id = int(contract.get("eotTokenId") or meta.get("eot") or 50257)
        self.transcribe_id = int(contract.get("transcribeTokenId") or meta.get("transcribe") or 50360)
        self.no_timestamps_id = int(contract.get("noTimestampsTokenId") or meta.get("no_timestamps") or 50364)
        self.max_tokens = int(contract.get("maxTokens") or min(224, max(16, self.n_text_ctx - 8)))
        self.language = str(contract.get("language") or "auto").strip().lower()

        raw_lang_toks = str(meta.get("all_language_tokens") or "").replace(",", " ").split()
        raw_lang_codes = str(meta.get("all_language_codes") or "").replace(",", " ").split()
        self._lang_tokens: list[int] = [int(x) for x in raw_lang_toks if x.isdigit()]
        self._lang_code_to_id: dict[str, int] = {
            c.lower(): tid for c, tid in zip(raw_lang_codes, self._lang_tokens)
        }
        self._token_bytes = parse_whisper_tokens(
            pkg.read_member(str(files["tokens"])).decode("utf-8", errors="replace")
        )
        self._mel_fb = _whisper_mel_filterbank(16000, 400, self.num_mels)

    def _run_decoder_step(
        self,
        tokens: np.ndarray,
        self_k: np.ndarray,
        self_v: np.ndarray,
        cross_k: np.ndarray,
        cross_v: np.ndarray,
        offset: np.ndarray,
    ) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        names = self._dec_input_names
        feed: dict[str, Any] = {}
        if len(names) >= 6:
            ordered = [tokens, self_k, self_v, cross_k, cross_v, offset]
            for nm, val in zip(names, ordered):
                low = nm.lower()
                if "token" in low:
                    feed[nm] = tokens
                elif "self_k" in low:
                    feed[nm] = self_k
                elif "self_v" in low:
                    feed[nm] = self_v
                elif "cross_k" in low:
                    feed[nm] = cross_k
                elif "cross_v" in low:
                    feed[nm] = cross_v
                elif "offset" in low:
                    feed[nm] = offset
                else:
                    feed[nm] = val
        else:
            for nm, val in zip(names, [tokens, self_k, self_v, cross_k, cross_v, offset]):
                feed[nm] = val
        outs = self._dec_session.run(self._dec_output_names, feed)
        return np.asarray(outs[0]), np.asarray(outs[1]), np.asarray(outs[2])

    def _transcribe_chunk(self, chunk_16k: np.ndarray) -> str:
        mel = compute_whisper_log_mel(chunk_16k, n_mels=self.num_mels, mel_fb=self._mel_fb)
        with self._asr_lock:
            enc_outs = self._enc_session.run(self._enc_output_names, {self._enc_input_name: mel})
            cross_k = np.asarray(enc_outs[0], dtype=np.float32)
            cross_v = np.asarray(enc_outs[1], dtype=np.float32)
            n_layers = int(cross_k.shape[0]) if cross_k.ndim == 4 else self.n_text_layer
            n_state = int(cross_k.shape[-1]) if cross_k.ndim == 4 else self.n_text_state
            self_k = np.zeros((n_layers, 1, self.n_text_ctx, n_state), dtype=np.float32)
            self_v = np.zeros((n_layers, 1, self.n_text_ctx, n_state), dtype=np.float32)

            if self.language != "auto" and self.language in self._lang_code_to_id:
                lang_id: int | None = self._lang_code_to_id[self.language]
                prompt = [self.sot_id, lang_id, self.transcribe_id, self.no_timestamps_id]
                offset_val = 0
            elif self._lang_tokens:
                logits0, _, _ = self._run_decoder_step(
                    np.array([[self.sot_id]], dtype=np.int64),
                    self_k,
                    self_v,
                    cross_k,
                    cross_v,
                    np.array([0], dtype=np.int64),
                )
                scores0 = logits0[0, -1]
                best_lang = max(self._lang_tokens, key=lambda tid: float(scores0[tid]) if tid < scores0.size else -1e9)
                prompt = [self.sot_id, best_lang, self.transcribe_id, self.no_timestamps_id]
                offset_val = 0
            else:
                prompt = [self.sot_id, self.transcribe_id, self.no_timestamps_id]
                offset_val = 0

            logits, self_k, self_v = self._run_decoder_step(
                np.array([prompt], dtype=np.int64),
                self_k,
                self_v,
                cross_k,
                cross_v,
                np.array([offset_val], dtype=np.int64),
            )
            offset_val += len(prompt)
            next_tok = int(np.argmax(logits[0, -1]))
            generated: list[int] = []
            for _ in range(self.max_tokens):
                if next_tok == self.eot_id or offset_val >= self.n_text_ctx:
                    break
                generated.append(next_tok)
                if len(generated) >= 8 and len(set(generated[-8:])) == 1:
                    break
                logits, self_k, self_v = self._run_decoder_step(
                    np.array([[next_tok]], dtype=np.int64),
                    self_k,
                    self_v,
                    cross_k,
                    cross_v,
                    np.array([offset_val], dtype=np.int64),
                )
                offset_val += 1
                next_tok = int(np.argmax(logits[0, -1]))

        raw_bytes = b"".join(
            self._token_bytes[tid]
            for tid in generated
            if 0 <= tid < len(self._token_bytes) and tid < self.eot_id
        )
        return " ".join(raw_bytes.decode("utf-8", errors="ignore").split()).strip()


def load_local_onnx_backends(
    model_dir: Path | str | None = None,
    *,
    device: str = "cpu",
    semantic_model: str | None = None,
    selected_models: Mapping[str, str] | None = None,
    disabled_slots: Sequence[str] | set[str] | None = None,
    tag_translations_path: Path | str | None = None,
    export_text_companion: bool = True,
    cache_dir: Path | str | None = None,
) -> LoadedOnnxBundle:
    """Discover and load offline ONNX backends from `model_dir` (never calls network or VLM)."""
    resolved_dir = Path(model_dir).expanduser().resolve(strict=False) if model_dir is not None else default_model_dir()
    bundle = LoadedOnnxBundle(
        model_dir=str(resolved_dir) if resolved_dir is not None else "",
        device=(device or "cpu").strip().lower(),
    )
    if resolved_dir is None:
        bundle.skipped.append({"package": "", "reason": "no local model directory found"})
        return bundle

    try:
        import onnxruntime as ort  # type: ignore
    except ImportError:
        logger.warning(
            "onnxruntime is not installed in this Python environment; local ONNX backends disabled"
        )
        bundle.skipped.append({"package": str(resolved_dir), "reason": "onnxruntime not installed"})
        return bundle

    ort.set_default_logger_severity(3)
    _ensure_ort_dlls(ort)
    avail = list(ort.get_available_providers())
    bundle.available_providers = avail
    providers = select_execution_providers(device, avail)
    selected, skipped = discover_model_packages(
        resolved_dir,
        semantic_model=semantic_model,
        selected_models=selected_models,
        disabled_slots=disabled_slots,
    )
    bundle.skipped.extend(skipped)

    eff_cache = (
        Path(cache_dir)
        if cache_dir is not None
        else Path(tempfile.gettempdir()) / "localalbum_companion_cache"
    )

    for _slot_id, pkg in selected.items():
        try:
            if pkg.architecture_family == "clip_dual_encoder_onnx":
                sem = ClipOnnxSemanticBackend(pkg, ort, providers)
                bundle.backends.semantic = sem
                companion_path: Path | None = None
                if export_text_companion:
                    try:
                        companion_path = sem.build_cached_text_companion_zip(eff_cache)
                        if companion_path is not None:
                            bundle.text_packages[sem.space_id] = companion_path
                    except Exception as comp_exc:
                        logger.warning(
                            "Failed to build text companion zip for %s: %s",
                            pkg.model_id,
                            comp_exc,
                        )
                bundle.loaded.append(
                    {
                        "slot": "core:semantic",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "dimension": sem.embedding_dim,
                        "spaceId": sem.space_id,
                        "textCompanion": companion_path is not None,
                        "providers": providers,
                    }
                )
            elif pkg.architecture_family == "multilabel_tagger_onnx":
                tagger = WdTaggerOnnxSceneBackend(
                    pkg,
                    ort,
                    providers,
                    external_translations_path=tag_translations_path,
                )
                bundle.backends.scene = tagger
                bundle.loaded.append(
                    {
                        "slot": "core:scene",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "tagCount": len(tagger.tags),
                        "zhTranslationCount": len(tagger.translations),
                        "providers": providers,
                    }
                )
            elif pkg.architecture_family == "ram_tagger_onnx":
                ram = RamTaggerOnnxSceneBackend(
                    pkg,
                    ort,
                    providers,
                    external_translations_path=tag_translations_path,
                )
                bundle.backends.scene = ram
                bundle.loaded.append(
                    {
                        "slot": "core:scene",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "tagCount": len(ram.tags),
                        "zhTranslationCount": len(ram.translations),
                        "providers": providers,
                    }
                )
            elif pkg.architecture_family == "image_classifier_onnx":
                bundle.backends.scene = ImageClassifierOnnxSceneBackend(pkg, ort, providers)
                bundle.loaded.append(
                    {
                        "slot": "core:scene",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "providers": providers,
                    }
                )
            elif pkg.architecture_family == "scrfd_arcface_onnx":
                bundle.backends.face = ScrfdArcFaceOnnxBackend(pkg, ort, providers)
                bundle.loaded.append(
                    {
                        "slot": "core:face",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "providers": providers,
                    }
                )
            elif pkg.architecture_family == "ppocr_db_ctc_onnx":
                bundle.backends.ocr = PpOcrDbCtcOnnxBackend(pkg, ort, providers)
                bundle.loaded.append(
                    {
                        "slot": "core:ocr",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "providers": providers,
                    }
                )
            elif pkg.architecture_family == "sensevoice_vad_onnx":
                asr_b = SenseVoiceVadOnnxAsrBackend(pkg, ort, providers)
                bundle.backends.asr = asr_b
                bundle.loaded.append(
                    {
                        "slot": "video:asr",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "vadMode": asr_b._vad_mode,
                        "providers": getattr(asr_b, "active_providers", providers),
                    }
                )
            elif pkg.architecture_family == "paraformer_vad_onnx":
                asr_b = ParaformerVadOnnxAsrBackend(pkg, ort, providers)
                bundle.backends.asr = asr_b
                bundle.loaded.append(
                    {
                        "slot": "video:asr",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "vadMode": asr_b._vad_mode,
                        "providers": getattr(asr_b, "active_providers", providers),
                    }
                )
            elif pkg.architecture_family == "firered_ctc_vad_onnx":
                asr_b = FireRedAsrCtcVadOnnxAsrBackend(pkg, ort, providers)
                bundle.backends.asr = asr_b
                bundle.loaded.append(
                    {
                        "slot": "video:asr",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "vadMode": asr_b._vad_mode,
                        "providers": getattr(asr_b, "active_providers", providers),
                    }
                )
            elif pkg.architecture_family == "whisper_vad_onnx":
                asr_b = WhisperVadOnnxAsrBackend(pkg, ort, providers)
                bundle.backends.asr = asr_b
                bundle.loaded.append(
                    {
                        "slot": "video:asr",
                        "modelId": pkg.model_id,
                        "displayName": pkg.display_name,
                        "providerId": pkg.provider_id,
                        "fileName": pkg.path.name,
                        "vadMode": asr_b._vad_mode,
                        "providers": getattr(asr_b, "active_providers", providers),
                    }
                )
        except Exception as exc:
            logger.warning("Failed to load offline ONNX package %s: %s", pkg.path.name, exc)
            bundle.skipped.append({"package": pkg.path.name, "reason": str(exc)})

    # Privacy invariant: never auto-attach any online/cloud VLM client
    bundle.backends.vlm = None
    return bundle


def apply_tuning_to_backends(backends: PipelineBackends | None, tuning: Any) -> None:
    """Propagate runtime thresholds and limits from `ScanTuningConfig` to loaded backends."""
    if backends is None or tuning is None:
        return
    for slot in (
        backends.semantic,
        backends.scene,
        backends.face,
        backends.ocr,
        backends.quality,
        backends.asr,
    ):
        if slot is None:
            continue
        fn = getattr(slot, "apply_tuning", None)
        if callable(fn):
            fn(tuning)
