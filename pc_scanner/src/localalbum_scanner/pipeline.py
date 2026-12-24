"""5-slot pluggable PC AI pipeline, batch tuning, stage promotion, WebP thumbs, and v2 companion export."""

from __future__ import annotations

import base64
import contextlib
import hashlib
import io
import json
import logging
import math
import os
import re
import shutil
import struct
import tempfile
import threading
import time
import urllib.error
import urllib.request
import zipfile
import zlib
from collections import deque
from concurrent.futures import Future, ThreadPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path
from typing import (
    TYPE_CHECKING,
    Any,
    Callable,
    ClassVar,
    Iterable,
    Literal,
    Mapping,
    Protocol,
    Sequence,
    runtime_checkable,
)

import numpy as np
try:
    import onnx
    from onnx import TensorProto
except ImportError:  # pragma: no cover - runtime venv may ship onnxruntime without onnx protobuf pkg
    onnx = None  # type: ignore[assignment]
    TensorProto = None  # type: ignore[assignment]
from PIL import Image, ImageOps

from localalbum_scanner.protocol import (
    SYNC_TIERS,
    THUMB_FACES_PX,
    THUMB_GRID_PX,
    THUMB_PREVIEW_PX,
    compute_face_key,
    normalize_rel_path,
    thumb_rel_path,
)
from localalbum_scanner.transport import TransportReadOnlyError
from localalbum_scanner.workspace import SessionWorkspace

if TYPE_CHECKING:
    from localalbum_scanner.transport import StorageTransport

logger = logging.getLogger(__name__)

# Stage IDs aligned with Android StageInclusionPolicy / AnalysisStateEntity
STAGE_FACE = "core:face"
STAGE_SCENE = "core:scene"
STAGE_SEMANTIC = "core:semantic"
STAGE_QUALITY = "core:quality"
STAGE_OCR = "core:ocr"

CORE_STAGE_IDS: tuple[str, ...] = (
    STAGE_SEMANTIC,
    STAGE_SCENE,
    STAGE_FACE,
    STAGE_OCR,
    STAGE_QUALITY,
)

# Embedding codecs aligned with Android EmbeddingCodec.kt & SemanticVectorSpace.kt
CODEC_FLOAT32_LE = "float32-le"
CODEC_SQ8_V1 = "sq8-v1"
EMBEDDING_FORMAT_VERSION = 1
SQ8_MAGIC = 0x56385153  # 'S','Q','8','V' little-endian
SQ8_HEADER_BYTES = 12

# v2 text_only_companion constants aligned with MODEL_PACKAGE_SPEC.md
MAX_ONNX_IR_VERSION = 10
ALLOWED_ONNX_DOMAINS = frozenset({"", "ai.onnx", "ai.onnx.ml"})
ALLOWED_TOKENIZER_TYPES = frozenset({"byte_bpe", "wordpiece", "sentencepiece"})
ALLOWED_POOLING_MODES = frozenset({"eos", "cls", "mean", "first_output"})
ALLOWED_INPUT_DTYPES = frozenset({"int64", "int32"})
PROVIDER_ID_SEMANTIC_RE = re.compile(r"\Aimported:semantic:[a-z0-9][a-z0-9._-]{0,63}\Z")
MODEL_ID_RE = re.compile(r"\A[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}\Z")


@runtime_checkable
class StorageTransportLike(Protocol):
    """Duck-typed StorageTransport contract matching `transport.StorageTransport`."""

    def list_rel_files(self, rel_dir: str = "") -> list[str]: ...

    def read_bytes(self, rel_path: str) -> bytes: ...

    def stream_to_file(self, rel_path: str, local_path: Path) -> int: ...

    def write_bytes_atomic(self, rel_path: str, data: bytes) -> None: ...

    def exists(self, rel_path: str) -> bool: ...

    def stat(self, rel_path: str) -> Any: ...


@dataclass(frozen=True)
class BatchConfig:
    """Device-tuned bounded inference batch sizes."""

    IMAGE_BATCH_MAX: ClassVar[int] = 64
    OCR_BATCH_MAX: ClassVar[int] = 32

    device: Literal["cuda", "directml", "mps", "cpu"]
    batch_size: int
    ocr_batch_size: int

    def __post_init__(self) -> None:
        if self.batch_size <= 0 or self.ocr_batch_size <= 0:
            raise ValueError("batch_size and ocr_batch_size must be positive")
        if self.batch_size > self.IMAGE_BATCH_MAX or self.ocr_batch_size > self.OCR_BATCH_MAX:
            raise ValueError(
                f"batch_size must be 1..{self.IMAGE_BATCH_MAX} and "
                f"ocr_batch_size must be 1..{self.OCR_BATCH_MAX}"
            )

    @classmethod
    def resolve(
        cls,
        device: str,
        image_batch_size: int | None = None,
        ocr_batch_size: int | None = None,
    ) -> BatchConfig:
        """Use the device default unless the console saved an explicit override."""
        base = cls.for_device(device)
        if isinstance(image_batch_size, bool) or isinstance(ocr_batch_size, bool):
            raise ValueError("batch sizes must be integers")
        image = base.batch_size if image_batch_size is None else int(image_batch_size)
        ocr = base.ocr_batch_size if ocr_batch_size is None else int(ocr_batch_size)
        return cls(device=base.device, batch_size=image, ocr_batch_size=ocr)

    @classmethod
    def for_device(cls, device: str) -> BatchConfig:
        if not isinstance(device, str):
            raise ValueError(f"Unsupported device {device!r}")
        norm = device.strip().lower()
        if norm == "cuda":
            return cls(device="cuda", batch_size=32, ocr_batch_size=16)
        if norm == "directml":
            return cls(device="directml", batch_size=16, ocr_batch_size=8)
        if norm == "mps":
            return cls(device="mps", batch_size=16, ocr_batch_size=8)
        if norm == "cpu":
            return cls(device="cpu", batch_size=4, ocr_batch_size=4)
        raise ValueError(
            f"Unsupported device {device!r}; expected one of 'cuda', 'directml', 'mps', 'cpu'"
        )


_SCAN_COMMON_DEFAULTS: dict[str, Any] = {
    "embedding_codec": CODEC_SQ8_V1,
    "image_batch_size": None,
    "ocr_batch_size": None,
    "decode_workers": 4,
    "thumb_workers": 4,
    "video_prefetch_workers": 2,
    "video_max_frames": 12,
    "video_frame_mode": "adaptive",
    "video_ocr_mode": "sampled",
    "video_hwaccel": "auto",
    "checkpoint_interval": 500,
    "thumbnail_fsync": False,
    "ocr_det_limit_side": 960,
    # Recognition precision & thresholds
    "face_conf_threshold": 0.5,
    "max_faces_per_image": 8,
    "face_dedup_cosine": 0.65,
    "tag_general_threshold": 0.35,
    "tag_character_threshold": 0.85,
    "max_tags": 32,
    "include_rating_tags": True,
    "ocr_min_confidence": 0.35,
    "ocr_max_regions": 64,
    "vad_threshold": 0.5,
    "vad_min_speech_ms": 250,
    # Video sampling & timeout
    "video_interval_seconds": 2.0,
    "video_scene_threshold": 0.35,
    "video_timeout_seconds": 120.0,
    # Thumbnails & snapshot storage
    "generate_thumbnails": True,
    "thumb_grid_quality": 82,
    "thumb_preview_quality": 85,
    "thumb_face_quality": 82,
    "keep_previous_snapshots": 2,
    "max_shard_mb": 64,
    # Memory & decode cache limits
    "rgb_cache_max_mb": 512,
    "decode_max_dim": 3072,
}

SCAN_PRESETS: dict[str, dict[str, Any]] = {
    "fast": {
        **_SCAN_COMMON_DEFAULTS,
        "preset": "fast",
        "decode_workers": 6,
        "thumb_workers": 6,
        "video_prefetch_workers": 3,
        "video_max_frames": 8,
        "video_frame_mode": "keyframes",
        "video_ocr_mode": "off",
        "checkpoint_interval": 1000,
        "ocr_det_limit_side": 640,
        "thumb_grid_quality": 76,
        "thumb_preview_quality": 80,
        "thumb_face_quality": 76,
        "keep_previous_snapshots": 1,
        "decode_max_dim": 2048,
    },
    "balanced": {
        **_SCAN_COMMON_DEFAULTS,
        "preset": "balanced",
    },
    "deep": {
        **_SCAN_COMMON_DEFAULTS,
        "preset": "deep",
        "video_max_frames": 24,
        "video_frame_mode": "interval",
        "video_ocr_mode": "all",
        "checkpoint_interval": 250,
        "ocr_det_limit_side": 1280,
        "video_interval_seconds": 1.5,
        "video_timeout_seconds": 240.0,
        "thumb_grid_quality": 85,
        "thumb_preview_quality": 90,
        "thumb_face_quality": 85,
        "rgb_cache_max_mb": 1024,
        "decode_max_dim": 4096,
    },
}


def _opt_bounded_int(
    raw: Any,
    *,
    name: str,
    low: int,
    high: int,
    default: int,
) -> int:
    if raw is None or raw == "":
        return default
    if isinstance(raw, bool):
        raise ValueError(f"{name} must be an integer")
    val = int(raw)
    if val < low or val > high:
        raise ValueError(f"{name} must be in {low}..{high}, got {val}")
    return val


def _opt_bounded_float(
    raw: Any,
    *,
    name: str,
    low: float,
    high: float,
    default: float,
) -> float:
    if raw is None or raw == "":
        return default
    if isinstance(raw, bool):
        raise ValueError(f"{name} must be a number")
    val = float(raw)
    if not math.isfinite(val) or val < low or val > high:
        raise ValueError(f"{name} must be in {low}..{high}, got {val}")
    return val


@dataclass(frozen=True)
class ScanTuningConfig:
    """User-selectable throughput/quality presets and pipeline tuning options."""

    preset: Literal["fast", "balanced", "deep", "custom"] = "balanced"
    embedding_codec: Literal["sq8-v1", "float32-le"] = CODEC_SQ8_V1
    image_batch_size: int | None = None
    ocr_batch_size: int | None = None
    decode_workers: int = 4
    thumb_workers: int = 4
    video_prefetch_workers: int = 2
    video_max_frames: int = 12
    video_frame_mode: Literal["adaptive", "keyframes", "interval"] = "adaptive"
    video_ocr_mode: Literal["off", "sampled", "all"] = "sampled"
    video_hwaccel: Literal["auto", "cuda", "none"] = "auto"
    checkpoint_interval: int = 500
    thumbnail_fsync: bool = False
    ocr_det_limit_side: int = 960
    # Recognition precision & thresholds
    face_conf_threshold: float = 0.5
    max_faces_per_image: int = 8
    face_dedup_cosine: float = 0.65
    tag_general_threshold: float = 0.35
    tag_character_threshold: float = 0.85
    max_tags: int = 32
    include_rating_tags: bool = True
    ocr_min_confidence: float = 0.35
    ocr_max_regions: int = 64
    vad_threshold: float = 0.5
    vad_min_speech_ms: int = 250
    # Video sampling & timeout
    video_interval_seconds: float = 2.0
    video_scene_threshold: float = 0.35
    video_timeout_seconds: float = 120.0
    # Thumbnails & snapshot storage
    generate_thumbnails: bool = True
    thumb_grid_quality: int = 82
    thumb_preview_quality: int = 85
    thumb_face_quality: int = 82
    keep_previous_snapshots: int = 2
    max_shard_mb: int = 64
    # Memory & decode cache limits
    rgb_cache_max_mb: int = 512
    decode_max_dim: int = 3072

    def __post_init__(self) -> None:
        if self.preset not in ("fast", "balanced", "deep", "custom"):
            raise ValueError(f"Unsupported preset {self.preset!r}")
        if self.embedding_codec not in (CODEC_SQ8_V1, CODEC_FLOAT32_LE):
            raise ValueError(f"Unsupported embedding_codec {self.embedding_codec!r}")
        if self.image_batch_size is not None and not (1 <= self.image_batch_size <= BatchConfig.IMAGE_BATCH_MAX):
            raise ValueError(f"image_batch_size must be 1..{BatchConfig.IMAGE_BATCH_MAX}")
        if self.ocr_batch_size is not None and not (1 <= self.ocr_batch_size <= BatchConfig.OCR_BATCH_MAX):
            raise ValueError(f"ocr_batch_size must be 1..{BatchConfig.OCR_BATCH_MAX}")
        if not (1 <= self.decode_workers <= 16):
            raise ValueError("decode_workers must be 1..16")
        if not (1 <= self.thumb_workers <= 16):
            raise ValueError("thumb_workers must be 1..16")
        if not (1 <= self.video_prefetch_workers <= 8):
            raise ValueError("video_prefetch_workers must be 1..8")
        if not (1 <= self.video_max_frames <= 64):
            raise ValueError("video_max_frames must be 1..64")
        if self.video_frame_mode not in ("adaptive", "keyframes", "interval"):
            raise ValueError(f"Unsupported video_frame_mode {self.video_frame_mode!r}")
        if self.video_ocr_mode not in ("off", "sampled", "all"):
            raise ValueError(f"Unsupported video_ocr_mode {self.video_ocr_mode!r}")
        if self.video_hwaccel not in ("auto", "cuda", "none"):
            raise ValueError(f"Unsupported video_hwaccel {self.video_hwaccel!r}")
        if not (0 <= self.checkpoint_interval <= 10000):
            raise ValueError("checkpoint_interval must be 0..10000")
        if not (320 <= self.ocr_det_limit_side <= 2560):
            raise ValueError("ocr_det_limit_side must be 320..2560")
        if not (0.10 <= self.face_conf_threshold <= 0.95):
            raise ValueError("face_conf_threshold must be 0.10..0.95")
        if not (1 <= self.max_faces_per_image <= 64):
            raise ValueError("max_faces_per_image must be 1..64")
        if not (0.30 <= self.face_dedup_cosine <= 0.95):
            raise ValueError("face_dedup_cosine must be 0.30..0.95")
        if not (0.10 <= self.tag_general_threshold <= 0.95):
            raise ValueError("tag_general_threshold must be 0.10..0.95")
        if not (0.10 <= self.tag_character_threshold <= 0.99):
            raise ValueError("tag_character_threshold must be 0.10..0.99")
        if not (1 <= self.max_tags <= 128):
            raise ValueError("max_tags must be 1..128")
        if not (0.05 <= self.ocr_min_confidence <= 0.95):
            raise ValueError("ocr_min_confidence must be 0.05..0.95")
        if not (1 <= self.ocr_max_regions <= 256):
            raise ValueError("ocr_max_regions must be 1..256")
        if not (0.10 <= self.vad_threshold <= 0.95):
            raise ValueError("vad_threshold must be 0.10..0.95")
        if not (50 <= self.vad_min_speech_ms <= 5000):
            raise ValueError("vad_min_speech_ms must be 50..5000")
        if not (0.5 <= self.video_interval_seconds <= 30.0):
            raise ValueError("video_interval_seconds must be 0.5..30.0")
        if not (0.10 <= self.video_scene_threshold <= 0.90):
            raise ValueError("video_scene_threshold must be 0.10..0.90")
        if not (15.0 <= self.video_timeout_seconds <= 1800.0):
            raise ValueError("video_timeout_seconds must be 15.0..1800.0")
        for q_name, q_val in (
            ("thumb_grid_quality", self.thumb_grid_quality),
            ("thumb_preview_quality", self.thumb_preview_quality),
            ("thumb_face_quality", self.thumb_face_quality),
        ):
            if not (40 <= q_val <= 100):
                raise ValueError(f"{q_name} must be 40..100")
        if not (0 <= self.keep_previous_snapshots <= 10):
            raise ValueError("keep_previous_snapshots must be 0..10")
        if not (8 <= self.max_shard_mb <= 256):
            raise ValueError("max_shard_mb must be 8..256")
        if not (64 <= self.rgb_cache_max_mb <= 4096):
            raise ValueError("rgb_cache_max_mb must be 64..4096")
        if not (1024 <= self.decode_max_dim <= 8192):
            raise ValueError("decode_max_dim must be 1024..8192")

    @classmethod
    def from_preset(cls, preset: str = "balanced") -> ScanTuningConfig:
        key = str(preset or "balanced").strip().lower()
        if key not in SCAN_PRESETS:
            raise ValueError(f"Unsupported scan preset {preset!r}")
        return cls(**SCAN_PRESETS[key])

    @classmethod
    def from_dict(cls, raw: Mapping[str, Any] | None) -> ScanTuningConfig:
        if not raw:
            return cls.from_preset("balanced")
        preset_raw = str(raw.get("preset") or "balanced").strip().lower()
        base = dict(SCAN_PRESETS.get(preset_raw, SCAN_PRESETS["balanced"]))
        base["preset"] = preset_raw if preset_raw in ("fast", "balanced", "deep", "custom") else "balanced"

        def _get(*keys: str, default: Any = None) -> Any:
            for k in keys:
                if k in raw:
                    return raw[k]
            return default

        def _opt_batch(val: Any, high: int, default: int | None) -> int | None:
            if val is None or val == "":
                return default
            if isinstance(val, bool):
                raise ValueError("batch size must be integer or null")
            iv = int(val)
            if iv < 1 or iv > high:
                raise ValueError(f"batch size must be 1..{high}, got {iv}")
            return iv

        return cls(
            preset=base["preset"],
            embedding_codec=str(
                _get("embeddingCodec", "embedding_codec", default=base["embedding_codec"]) or CODEC_SQ8_V1
            ).strip().lower(),  # type: ignore[arg-type]
            image_batch_size=_opt_batch(
                _get("imageBatchSize", "image_batch_size", default=base["image_batch_size"]),
                BatchConfig.IMAGE_BATCH_MAX,
                base["image_batch_size"],
            ),
            ocr_batch_size=_opt_batch(
                _get("ocrBatchSize", "ocr_batch_size", default=base["ocr_batch_size"]),
                BatchConfig.OCR_BATCH_MAX,
                base["ocr_batch_size"],
            ),
            decode_workers=_opt_bounded_int(
                _get("decodeWorkers", "decode_workers", default=base["decode_workers"]),
                name="decodeWorkers",
                low=1,
                high=16,
                default=int(base["decode_workers"]),
            ),
            thumb_workers=_opt_bounded_int(
                _get("thumbWorkers", "thumb_workers", default=base["thumb_workers"]),
                name="thumbWorkers",
                low=1,
                high=16,
                default=int(base["thumb_workers"]),
            ),
            video_prefetch_workers=_opt_bounded_int(
                _get("videoPrefetchWorkers", "video_prefetch_workers", default=base["video_prefetch_workers"]),
                name="videoPrefetchWorkers",
                low=1,
                high=8,
                default=int(base["video_prefetch_workers"]),
            ),
            video_max_frames=_opt_bounded_int(
                _get("videoMaxFrames", "video_max_frames", default=base["video_max_frames"]),
                name="videoMaxFrames",
                low=1,
                high=64,
                default=int(base["video_max_frames"]),
            ),
            video_frame_mode=str(
                _get("videoFrameMode", "video_frame_mode", default=base["video_frame_mode"]) or "adaptive"
            ).strip().lower(),  # type: ignore[arg-type]
            video_ocr_mode=str(
                _get("videoOcrMode", "video_ocr_mode", default=base["video_ocr_mode"]) or "sampled"
            ).strip().lower(),  # type: ignore[arg-type]
            video_hwaccel=str(
                _get("videoHwaccel", "video_hwaccel", default=base["video_hwaccel"]) or "auto"
            ).strip().lower(),  # type: ignore[arg-type]
            checkpoint_interval=_opt_bounded_int(
                _get("checkpointInterval", "checkpoint_interval", default=base["checkpoint_interval"]),
                name="checkpointInterval",
                low=0,
                high=10000,
                default=int(base["checkpoint_interval"]),
            ),
            thumbnail_fsync=bool(_get("thumbnailFsync", "thumbnail_fsync", default=base["thumbnail_fsync"])),
            ocr_det_limit_side=_opt_bounded_int(
                _get("ocrDetLimitSide", "ocr_det_limit_side", default=base["ocr_det_limit_side"]),
                name="ocrDetLimitSide",
                low=320,
                high=2560,
                default=int(base["ocr_det_limit_side"]),
            ),
            face_conf_threshold=_opt_bounded_float(
                _get("faceConfThreshold", "face_conf_threshold", default=base["face_conf_threshold"]),
                name="faceConfThreshold",
                low=0.10,
                high=0.95,
                default=float(base["face_conf_threshold"]),
            ),
            max_faces_per_image=_opt_bounded_int(
                _get("maxFacesPerImage", "max_faces_per_image", default=base["max_faces_per_image"]),
                name="maxFacesPerImage",
                low=1,
                high=64,
                default=int(base["max_faces_per_image"]),
            ),
            face_dedup_cosine=_opt_bounded_float(
                _get("faceDedupCosine", "face_dedup_cosine", default=base["face_dedup_cosine"]),
                name="faceDedupCosine",
                low=0.30,
                high=0.95,
                default=float(base["face_dedup_cosine"]),
            ),
            tag_general_threshold=_opt_bounded_float(
                _get("tagGeneralThreshold", "tag_general_threshold", default=base["tag_general_threshold"]),
                name="tagGeneralThreshold",
                low=0.10,
                high=0.95,
                default=float(base["tag_general_threshold"]),
            ),
            tag_character_threshold=_opt_bounded_float(
                _get("tagCharacterThreshold", "tag_character_threshold", default=base["tag_character_threshold"]),
                name="tagCharacterThreshold",
                low=0.10,
                high=0.99,
                default=float(base["tag_character_threshold"]),
            ),
            max_tags=_opt_bounded_int(
                _get("maxTags", "max_tags", default=base["max_tags"]),
                name="maxTags",
                low=1,
                high=128,
                default=int(base["max_tags"]),
            ),
            include_rating_tags=bool(
                _get("includeRatingTags", "include_rating_tags", default=base["include_rating_tags"])
            ),
            ocr_min_confidence=_opt_bounded_float(
                _get("ocrMinConfidence", "ocr_min_confidence", default=base["ocr_min_confidence"]),
                name="ocrMinConfidence",
                low=0.05,
                high=0.95,
                default=float(base["ocr_min_confidence"]),
            ),
            ocr_max_regions=_opt_bounded_int(
                _get("ocrMaxRegions", "ocr_max_regions", default=base["ocr_max_regions"]),
                name="ocrMaxRegions",
                low=1,
                high=256,
                default=int(base["ocr_max_regions"]),
            ),
            vad_threshold=_opt_bounded_float(
                _get("vadThreshold", "vad_threshold", default=base["vad_threshold"]),
                name="vadThreshold",
                low=0.10,
                high=0.95,
                default=float(base["vad_threshold"]),
            ),
            vad_min_speech_ms=_opt_bounded_int(
                _get("vadMinSpeechMs", "vad_min_speech_ms", default=base["vad_min_speech_ms"]),
                name="vadMinSpeechMs",
                low=50,
                high=5000,
                default=int(base["vad_min_speech_ms"]),
            ),
            video_interval_seconds=_opt_bounded_float(
                _get("videoIntervalSeconds", "video_interval_seconds", default=base["video_interval_seconds"]),
                name="videoIntervalSeconds",
                low=0.5,
                high=30.0,
                default=float(base["video_interval_seconds"]),
            ),
            video_scene_threshold=_opt_bounded_float(
                _get("videoSceneThreshold", "video_scene_threshold", default=base["video_scene_threshold"]),
                name="videoSceneThreshold",
                low=0.10,
                high=0.90,
                default=float(base["video_scene_threshold"]),
            ),
            video_timeout_seconds=_opt_bounded_float(
                _get("videoTimeoutSeconds", "video_timeout_seconds", default=base["video_timeout_seconds"]),
                name="videoTimeoutSeconds",
                low=15.0,
                high=1800.0,
                default=float(base["video_timeout_seconds"]),
            ),
            generate_thumbnails=bool(
                _get("generateThumbnails", "generate_thumbnails", default=base["generate_thumbnails"])
            ),
            thumb_grid_quality=_opt_bounded_int(
                _get("thumbGridQuality", "thumb_grid_quality", default=base["thumb_grid_quality"]),
                name="thumbGridQuality",
                low=40,
                high=100,
                default=int(base["thumb_grid_quality"]),
            ),
            thumb_preview_quality=_opt_bounded_int(
                _get("thumbPreviewQuality", "thumb_preview_quality", default=base["thumb_preview_quality"]),
                name="thumbPreviewQuality",
                low=40,
                high=100,
                default=int(base["thumb_preview_quality"]),
            ),
            thumb_face_quality=_opt_bounded_int(
                _get("thumbFaceQuality", "thumb_face_quality", default=base["thumb_face_quality"]),
                name="thumbFaceQuality",
                low=40,
                high=100,
                default=int(base["thumb_face_quality"]),
            ),
            keep_previous_snapshots=_opt_bounded_int(
                _get("keepPreviousSnapshots", "keep_previous_snapshots", default=base["keep_previous_snapshots"]),
                name="keepPreviousSnapshots",
                low=0,
                high=10,
                default=int(base["keep_previous_snapshots"]),
            ),
            max_shard_mb=_opt_bounded_int(
                _get("maxShardMb", "max_shard_mb", default=base["max_shard_mb"]),
                name="maxShardMb",
                low=8,
                high=256,
                default=int(base["max_shard_mb"]),
            ),
            rgb_cache_max_mb=_opt_bounded_int(
                _get("rgbCacheMaxMb", "rgb_cache_max_mb", default=base["rgb_cache_max_mb"]),
                name="rgbCacheMaxMb",
                low=64,
                high=4096,
                default=int(base["rgb_cache_max_mb"]),
            ),
            decode_max_dim=_opt_bounded_int(
                _get("decodeMaxDim", "decode_max_dim", default=base["decode_max_dim"]),
                name="decodeMaxDim",
                low=1024,
                high=8192,
                default=int(base["decode_max_dim"]),
            ),
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "preset": self.preset,
            "embeddingCodec": self.embedding_codec,
            "imageBatchSize": self.image_batch_size,
            "ocrBatchSize": self.ocr_batch_size,
            "decodeWorkers": self.decode_workers,
            "thumbWorkers": self.thumb_workers,
            "videoPrefetchWorkers": self.video_prefetch_workers,
            "videoMaxFrames": self.video_max_frames,
            "videoFrameMode": self.video_frame_mode,
            "videoOcrMode": self.video_ocr_mode,
            "videoHwaccel": self.video_hwaccel,
            "checkpointInterval": self.checkpoint_interval,
            "thumbnailFsync": self.thumbnail_fsync,
            "ocrDetLimitSide": self.ocr_det_limit_side,
            "faceConfThreshold": self.face_conf_threshold,
            "maxFacesPerImage": self.max_faces_per_image,
            "faceDedupCosine": self.face_dedup_cosine,
            "tagGeneralThreshold": self.tag_general_threshold,
            "tagCharacterThreshold": self.tag_character_threshold,
            "maxTags": self.max_tags,
            "includeRatingTags": self.include_rating_tags,
            "ocrMinConfidence": self.ocr_min_confidence,
            "ocrMaxRegions": self.ocr_max_regions,
            "vadThreshold": self.vad_threshold,
            "vadMinSpeechMs": self.vad_min_speech_ms,
            "videoIntervalSeconds": self.video_interval_seconds,
            "videoSceneThreshold": self.video_scene_threshold,
            "videoTimeoutSeconds": self.video_timeout_seconds,
            "generateThumbnails": self.generate_thumbnails,
            "thumbGridQuality": self.thumb_grid_quality,
            "thumbPreviewQuality": self.thumb_preview_quality,
            "thumbFaceQuality": self.thumb_face_quality,
            "keepPreviousSnapshots": self.keep_previous_snapshots,
            "maxShardMb": self.max_shard_mb,
            "rgbCacheMaxMb": self.rgb_cache_max_mb,
            "decodeMaxDim": self.decode_max_dim,
        }


def write_bytes_atomic_fast(
    transport: StorageTransportLike,
    rel_path: str,
    data: bytes,
    *,
    fsync: bool = True,
) -> None:
    """Write atomically via transport, bypassing fsync only on LocalFsTransport."""
    if not fsync:
        from localalbum_scanner.transport import LocalFsTransport

        if type(transport).write_bytes_atomic is LocalFsTransport.write_bytes_atomic:
            transport.write_bytes_atomic(rel_path, data, fsync=False)
            return
    transport.write_bytes_atomic(rel_path, data)


def compute_space_id(
    provider_id: str,
    model_id: str,
    model_version: int,
    dimension: int,
    codec_id: str = CODEC_FLOAT32_LE,
    format_version: int = EMBEDDING_FORMAT_VERSION,
) -> str:
    """Compute canonical `sem:<sha256>` matching Android SemanticVectorSpace.kt."""
    if not isinstance(provider_id, str) or not provider_id.strip():
        raise ValueError("provider_id must be non-empty")
    if not isinstance(model_id, str) or not model_id.strip():
        raise ValueError("model_id must be non-empty")
    if isinstance(model_version, bool) or not isinstance(model_version, int) or model_version <= 0:
        raise ValueError(f"model_version must be > 0, got {model_version!r}")
    if isinstance(dimension, bool) or not isinstance(dimension, int) or dimension <= 0:
        raise ValueError(f"dimension must be > 0, got {dimension!r}")
    if not isinstance(codec_id, str) or not codec_id.strip():
        raise ValueError("codec_id must be non-empty")
    if isinstance(format_version, bool) or not isinstance(format_version, int) or format_version <= 0:
        raise ValueError(f"format_version must be > 0, got {format_version!r}")

    canonical = "\u001f".join(
        [
            "semantic-space-v1",
            provider_id,
            model_id,
            str(model_version),
            str(dimension),
            codec_id,
            str(format_version),
        ]
    )
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
    return f"sem:{digest}"


@dataclass(frozen=True)
class SemanticVectorSpace:
    """Identity descriptor for a semantic embedding vector space."""

    provider_id: str
    model_id: str
    model_version: int
    dimension: int
    codec_id: str = CODEC_FLOAT32_LE
    format_version: int = EMBEDDING_FORMAT_VERSION

    def __post_init__(self) -> None:
        _ = self.space_id

    @property
    def space_id(self) -> str:
        return compute_space_id(
            provider_id=self.provider_id,
            model_id=self.model_id,
            model_version=self.model_version,
            dimension=self.dimension,
            codec_id=self.codec_id,
            format_version=self.format_version,
        )

    def to_dict(self) -> dict[str, Any]:
        return {
            "spaceId": self.space_id,
            "providerId": self.provider_id,
            "modelId": self.model_id,
            "modelVersion": self.model_version,
            "dimension": self.dimension,
            "codecId": self.codec_id,
            "formatVersion": self.format_version,
        }


def _to_finite_float_list(vector: Sequence[float] | np.ndarray) -> list[float]:
    arr = np.asarray(vector, dtype=np.float64)
    if arr.ndim != 1 or arr.size == 0:
        raise ValueError(f"Embedding vector must be non-empty 1-D, got shape {arr.shape}")
    if not np.all(np.isfinite(arr)):
        raise ValueError("Embedding vector contains non-finite values")
    return [float(x) for x in arr.tolist()]


def l2_normalize(vector: Sequence[float] | np.ndarray) -> list[float]:
    arr = np.asarray(_to_finite_float_list(vector), dtype=np.float64)
    norm = float(np.linalg.norm(arr))
    if norm <= 1e-12:
        return [0.0] * len(arr)
    return (arr / norm).astype(np.float32).tolist()


def encode_embedding_float32(vector: Sequence[float] | np.ndarray) -> bytes:
    """Encode vector as little-endian float32 (`float32-le`), matching EmbeddingCodec.encode."""
    vals = _to_finite_float_list(vector)
    return np.asarray(vals, dtype="<f4").tobytes()


def encode_embedding_sq8(vector: Sequence[float] | np.ndarray) -> bytes:
    """Encode vector as symmetric Int8 (`sq8-v1`), matching EmbeddingCodec.encodeQuantized."""
    vals = _to_finite_float_list(vector)
    dim = len(vals)
    max_abs = max(abs(v) for v in vals)
    scale = float(np.float32(max_abs / 127.0)) if max_abs > 1e-12 else 1.0
    inv_scale = (127.0 / max_abs) if max_abs > 1e-12 else 0.0
    header = struct.pack("<IIf", SQ8_MAGIC, dim, scale)
    quantized = [
        max(-127, min(127, int(math.floor(v * inv_scale + 0.5))))
        for v in vals
    ]
    body = struct.pack(f"<{dim}b", *quantized)
    return header + body


def encode_embedding(
    vector: Sequence[float] | np.ndarray,
    codec_id: str = CODEC_FLOAT32_LE,
) -> bytes:
    if codec_id == CODEC_FLOAT32_LE:
        return encode_embedding_float32(vector)
    if codec_id == CODEC_SQ8_V1:
        return encode_embedding_sq8(vector)
    raise ValueError(f"Unsupported embedding codec {codec_id!r}")


def decode_embedding(blob: bytes) -> list[float]:
    """Decode either `sq8-v1` or `float32-le` embedding bytes to float list."""
    if not isinstance(blob, (bytes, bytearray, memoryview)):
        raise TypeError("blob must be bytes-like")
    raw = bytes(blob)
    if len(raw) > SQ8_HEADER_BYTES:
        magic, dim, scale = struct.unpack_from("<IIf", raw, 0)
        if magic == SQ8_MAGIC and dim > 0 and len(raw) == SQ8_HEADER_BYTES + dim:
            if not math.isfinite(scale) or scale < 0.0:
                raise ValueError(f"Invalid SQ8 scale: {scale!r}")
            q = struct.unpack_from(f"<{dim}b", raw, SQ8_HEADER_BYTES)
            return [float(val) * float(scale) for val in q]
    if not raw or len(raw) % 4 != 0:
        raise ValueError(f"Invalid float32 embedding blob length: {len(raw)}")
    arr = np.frombuffer(raw, dtype="<f4")
    if not np.all(np.isfinite(arr)):
        raise ValueError("Decoded embedding contains non-finite values")
    return [float(x) for x in arr.tolist()]


def encode_embedding_b64(
    vector: Sequence[float] | np.ndarray,
    codec_id: str = CODEC_FLOAT32_LE,
) -> str:
    return base64.b64encode(encode_embedding(vector, codec_id=codec_id)).decode("ascii")


# ---------------------------------------------------------------------------
# 5 Capability Slot Result Dataclasses & Protocols + VLM Client
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class StageModelConfig:
    stage_id: str
    provider_id: str
    model_version: int

    def __post_init__(self) -> None:
        if not self.stage_id or not self.provider_id:
            raise ValueError("stage_id and provider_id must be non-empty")
        if isinstance(self.model_version, bool) or self.model_version < 1:
            raise ValueError(f"model_version must be >= 1, got {self.model_version!r}")


@dataclass(frozen=True)
class SemanticResult:
    vector: list[float]
    space_id: str = ""
    codec_id: str = CODEC_FLOAT32_LE
    format_version: int = EMBEDDING_FORMAT_VERSION
    model_version: int = 1
    embedding_blob: bytes | None = None

    def __post_init__(self) -> None:
        norm_vec = _to_finite_float_list(self.vector)
        object.__setattr__(self, "vector", norm_vec)
        if self.embedding_blob is None:
            object.__setattr__(
                self,
                "embedding_blob",
                encode_embedding(norm_vec, codec_id=self.codec_id),
            )

    @property
    def dimension(self) -> int:
        return len(self.vector)

    def to_dict(
        self,
        *,
        codec_id: str | None = None,
        include_vector: bool = False,
    ) -> dict[str, Any]:
        target_codec = codec_id or self.codec_id
        if target_codec == self.codec_id and self.embedding_blob is not None:
            blob = self.embedding_blob
        else:
            blob = encode_embedding(self.vector, codec_id=target_codec)
        payload: dict[str, Any] = {
            "spaceId": self.space_id,
            "dimension": self.dimension,
            "codecId": target_codec,
            "formatVersion": self.format_version,
            "modelVersion": self.model_version,
            "embeddingB64": base64.b64encode(blob).decode("ascii"),
            "syncTier": "PC_HIGH",
        }
        if include_vector:
            payload["vector"] = list(self.vector)
        return payload


@dataclass(frozen=True)
class SceneResult:
    scene_type: str | None = None
    media_domain: str | None = None
    labels: list[str] = field(default_factory=list)
    confidence: float = 0.0

    def to_dict(self) -> dict[str, Any]:
        return {
            "sceneType": self.scene_type,
            "mediaDomain": self.media_domain,
            "labels": list(self.labels),
            "confidence": float(self.confidence),
        }


@dataclass(frozen=True)
class FaceDetection:
    box_norm: tuple[float, float, float, float]
    embedding: list[float]
    confidence: float = 1.0
    crop_bytes: bytes | None = None
    face_key: str | None = None

    def __post_init__(self) -> None:
        if len(self.box_norm) != 4:
            raise ValueError(f"box_norm must have 4 elements, got {self.box_norm!r}")
        clamped = tuple(max(0.0, min(1.0, float(v))) for v in self.box_norm)
        for v in clamped:
            if not math.isfinite(v):
                raise ValueError(f"box_norm contains non-finite value: {self.box_norm!r}")
        object.__setattr__(self, "box_norm", clamped)
        object.__setattr__(self, "embedding", _to_finite_float_list(self.embedding))
        if not math.isfinite(float(self.confidence)):
            raise ValueError(f"confidence must be finite, got {self.confidence!r}")

    @property
    def box_left(self) -> float:
        return self.box_norm[0]

    @property
    def box_top(self) -> float:
        return self.box_norm[1]

    @property
    def box_right(self) -> float:
        return self.box_norm[2]

    @property
    def box_bottom(self) -> float:
        return self.box_norm[3]

    def resolve_face_key(self, media_key: str) -> str:
        return compute_face_key(media_key, self.box_norm)

    def with_media_key(self, media_key: str) -> FaceDetection:
        return FaceDetection(
            box_norm=self.box_norm,
            embedding=self.embedding,
            confidence=self.confidence,
            crop_bytes=self.crop_bytes,
            face_key=self.resolve_face_key(media_key),
        )

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "boxLeft": self.box_left,
            "boxTop": self.box_top,
            "boxRight": self.box_right,
            "boxBottom": self.box_bottom,
            "embedding": list(self.embedding),
            "confidence": float(self.confidence),
        }
        if self.face_key is not None:
            out["faceKey"] = self.face_key
        return out


@dataclass(frozen=True)
class OcrResult:
    text: str = ""
    regions: list[str] = field(default_factory=list)
    confidence: float = 0.0

    def to_dict(self) -> dict[str, Any]:
        return {
            "ocrText": self.text,
            "regions": list(self.regions),
            "confidence": float(self.confidence),
        }


@dataclass(frozen=True)
class QualityResult:
    score: float = 0.0
    sharpness: float | None = None
    aesthetic_score: float | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "qualityScore": float(self.score),
            "sharpness": self.sharpness,
            "aestheticScore": self.aesthetic_score,
        }


@dataclass(frozen=True)
class VlmCaptionResult:
    ai_labels: list[str] = field(default_factory=list)
    scene_type: str | None = None
    media_domain: str | None = None
    vlm_summary: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {
            "aiLabels": list(self.ai_labels),
            "sceneType": self.scene_type,
            "mediaDomain": self.media_domain,
            "vlmSummary": self.vlm_summary,
        }


@runtime_checkable
class SemanticBackend(Protocol):
    """Capability slot `core:semantic`."""

    provider_id: str
    model_id: str
    model_version: int
    embedding_dim: int

    @property
    def space_id(self) -> str:
        codec_id = getattr(self, "codec_id", CODEC_FLOAT32_LE)
        format_version = getattr(self, "format_version", EMBEDDING_FORMAT_VERSION)
        return compute_space_id(
            provider_id=self.provider_id,
            model_id=self.model_id,
            model_version=self.model_version,
            dimension=self.embedding_dim,
            codec_id=codec_id,
            format_version=format_version,
        )

    def embed_images(self, image_paths: Sequence[Path]) -> list[SemanticResult]: ...


@runtime_checkable
class SceneBackend(Protocol):
    """Capability slot `core:scene`."""

    provider_id: str
    model_id: str
    model_version: int

    def classify_scenes(self, image_paths: Sequence[Path]) -> list[SceneResult]: ...


@runtime_checkable
class FaceBackend(Protocol):
    """Capability slot `core:face`."""

    provider_id: str
    model_id: str
    model_version: int

    def detect_faces(self, image_paths: Sequence[Path]) -> list[list[FaceDetection]]: ...


@runtime_checkable
class OcrBackend(Protocol):
    """Capability slot `core:ocr`."""

    provider_id: str
    model_id: str
    model_version: int

    def recognize_text(self, image_paths: Sequence[Path]) -> list[OcrResult]: ...


@runtime_checkable
class QualityBackend(Protocol):
    """Capability slot `core:quality`."""

    provider_id: str
    model_id: str
    model_version: int

    def score_quality(self, image_paths: Sequence[Path]) -> list[QualityResult]: ...


def get_semantic_space(backend: SemanticBackend) -> SemanticVectorSpace:
    """Derive a `SemanticVectorSpace` from any `SemanticBackend`."""
    codec_id = str(getattr(backend, "codec_id", CODEC_FLOAT32_LE))
    format_version = int(getattr(backend, "format_version", EMBEDDING_FORMAT_VERSION))
    return SemanticVectorSpace(
        provider_id=str(backend.provider_id),
        model_id=str(backend.model_id),
        model_version=int(backend.model_version),
        dimension=int(backend.embedding_dim),
        codec_id=codec_id,
        format_version=format_version,
    )


def _strip_json_code_fence(text: str) -> str:
    stripped = text.strip()
    if stripped.startswith("```"):
        lines = stripped.splitlines()
        if len(lines) >= 2 and lines[0].startswith("```"):
            lines = lines[1:]
        if lines and lines[-1].strip() == "```":
            lines = lines[:-1]
        stripped = "\n".join(lines).strip()
    return stripped


def _default_openai_request(
    url: str,
    headers: dict[str, str],
    payload: dict[str, Any],
    timeout_seconds: float,
) -> dict[str, Any]:
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=body, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout_seconds) as resp:
            raw = resp.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
        raise RuntimeError(f"VLM endpoint returned HTTP {exc.code}") from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"VLM endpoint connection error: {exc.reason}") from exc
    decoded = json.loads(raw)
    if not isinstance(decoded, dict):
        raise ValueError("VLM response JSON must be an object")
    return decoded


class VlmCaptionClient:
    """OpenAI-compatible vision chat client (Qwen2.5-VL / InternVL) for MediaFts enrichment."""

    DEFAULT_PROMPT = (
        "Analyze this image and return strictly a JSON object with keys: "
        '"aiLabels" (array of concise tags), '
        '"sceneType" (string), '
        '"mediaDomain" (string), '
        '"vlmSummary" (concise factual description).'
    )

    def __init__(
        self,
        base_url: str,
        *,
        api_key: str | None = None,
        model: str = "Qwen2.5-VL-7B-Instruct",
        timeout_seconds: float = 30.0,
        provider_id: str = "pc:vlm:openai_compat",
        model_version: int = 1,
        request_fn: Callable[[str, dict[str, str], dict[str, Any], float], dict[str, Any]] | None = None,
    ) -> None:
        if not isinstance(base_url, str) or not base_url.strip():
            raise ValueError("base_url must be non-empty")
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.timeout_seconds = float(timeout_seconds)
        self.provider_id = provider_id
        self.model_version = int(model_version)
        self._request_fn = request_fn or _default_openai_request

    @property
    def endpoint_url(self) -> str:
        if self.base_url.endswith("/chat/completions"):
            return self.base_url
        if self.base_url.endswith("/v1"):
            return f"{self.base_url}/chat/completions"
        return f"{self.base_url}/v1/chat/completions"

    def caption_image(self, image_path: Path, *, prompt: str | None = None) -> VlmCaptionResult:
        raw_bytes = Path(image_path).read_bytes()
        mime = _guess_image_mime(Path(image_path), raw_bytes)
        b64 = base64.b64encode(raw_bytes).decode("ascii")
        payload = {
            "model": self.model,
            "temperature": 0.1,
            "messages": [
                {
                    "role": "user",
                    "content": [
                        {"type": "text", "text": prompt or self.DEFAULT_PROMPT},
                        {
                            "type": "image_url",
                            "image_url": {"url": f"data:{mime};base64,{b64}"},
                        },
                    ],
                }
            ],
        }
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"

        resp = self._request_fn(self.endpoint_url, headers, payload, self.timeout_seconds)
        return self._parse_response(resp)

    def caption_images(
        self,
        image_paths: Sequence[Path],
        *,
        prompt: str | None = None,
    ) -> list[VlmCaptionResult]:
        return [self.caption_image(p, prompt=prompt) for p in image_paths]

    def _parse_response(self, resp: Mapping[str, Any]) -> VlmCaptionResult:
        choices = resp.get("choices")
        if not isinstance(choices, list) or not choices:
            return VlmCaptionResult()
        first = choices[0] if isinstance(choices[0], Mapping) else {}
        message = first.get("message") if isinstance(first.get("message"), Mapping) else {}
        content = message.get("content", "")
        if isinstance(content, list):
            parts = [
                str(part.get("text", ""))
                for part in content
                if isinstance(part, Mapping) and part.get("type") == "text"
            ]
            content_str = "\n".join(parts)
        else:
            content_str = str(content or "")

        cleaned = _strip_json_code_fence(content_str)
        if not cleaned:
            return VlmCaptionResult()

        try:
            parsed = json.loads(cleaned)
        except json.JSONDecodeError:
            return VlmCaptionResult(vlm_summary=cleaned)

        if not isinstance(parsed, Mapping):
            return VlmCaptionResult(vlm_summary=cleaned)

        raw_labels = parsed.get("aiLabels", parsed.get("ai_labels", []))
        labels: list[str] = []
        if isinstance(raw_labels, list):
            labels = [str(x).strip() for x in raw_labels if str(x).strip()]
        elif isinstance(raw_labels, str):
            labels = [seg.strip() for seg in raw_labels.split(",") if seg.strip()]

        scene_raw = parsed.get("sceneType", parsed.get("scene_type"))
        domain_raw = parsed.get("mediaDomain", parsed.get("media_domain"))
        summary_raw = parsed.get("vlmSummary", parsed.get("vlm_summary", parsed.get("summary", "")))

        return VlmCaptionResult(
            ai_labels=labels,
            scene_type=str(scene_raw).strip() if scene_raw is not None and str(scene_raw).strip() else None,
            media_domain=str(domain_raw).strip() if domain_raw is not None and str(domain_raw).strip() else None,
            vlm_summary=str(summary_raw or "").strip(),
        )


def _guess_image_mime(path: Path, raw_bytes: bytes) -> str:
    if raw_bytes.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if raw_bytes[:4] == b"RIFF" and raw_bytes[8:12] == b"WEBP":
        return "image/webp"
    if raw_bytes.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    ext = path.suffix.lower()
    if ext == ".png":
        return "image/png"
    if ext == ".webp":
        return "image/webp"
    return "image/jpeg"


@dataclass
class PipelineBackends:
    """Container bundling the 5 capability slots plus optional VLM & ASR backends."""

    semantic: SemanticBackend | None = None
    scene: SceneBackend | None = None
    face: FaceBackend | None = None
    ocr: OcrBackend | None = None
    quality: QualityBackend | None = None
    vlm: VlmCaptionClient | None = None
    asr: Any | None = None

    def active_stage_configs(self) -> dict[str, StageModelConfig]:
        configs: dict[str, StageModelConfig] = {}
        mapping: list[tuple[str, Any]] = [
            (STAGE_SEMANTIC, self.semantic),
            (STAGE_SCENE, self.scene),
            (STAGE_FACE, self.face),
            (STAGE_OCR, self.ocr),
            (STAGE_QUALITY, self.quality),
        ]
        for stage_id, backend in mapping:
            if backend is None:
                continue
            configs[stage_id] = StageModelConfig(
                stage_id=stage_id,
                provider_id=str(backend.provider_id),
                model_version=int(backend.model_version),
            )
        return configs


def build_media_fts_text(
    *,
    ocr_text: str = "",
    asr_text: str = "",
    vlm_summary: str = "",
    ai_labels: Sequence[str] = (),
    scene_type: str | None = None,
    media_domain: str | None = None,
) -> str:
    """Assemble deduplicated searchable text payload for MediaFts projection."""
    parts: list[str] = []
    seen: set[str] = set()

    def _add(val: str | None) -> None:
        if not val:
            return
        cleaned = " ".join(val.strip().split())
        if not cleaned or cleaned in seen:
            return
        seen.add(cleaned)
        parts.append(cleaned)

    _add(scene_type)
    _add(media_domain)
    for label in ai_labels:
        _add(label)
    _add(vlm_summary)
    _add(ocr_text)
    _add(asr_text)
    return "\n".join(parts)


# ---------------------------------------------------------------------------
# MODEL_PACKAGE_SPEC v2 `text_only_companion` Exporter
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class TextCompanionConfig:
    """Configuration for exporting a `MODEL_PACKAGE_SPEC` v2 `text_only_companion` zip."""

    provider_id: str
    model_id: str
    display_name: str
    model_version: int
    embedding_dim: int
    tokenizer_type: Literal["byte_bpe", "wordpiece", "sentencepiece"]
    text_model_bytes: bytes
    max_seq_len: int = 77
    context_length: int | None = None
    pooling: Literal["eos", "cls", "mean", "first_output"] = "eos"
    lowercase: bool = True
    nfkc_normalize: bool = False
    skip_english_translation: bool = False
    l2_normalize: bool = True
    sot_token_id: int = 49406
    eot_token_id: int = 49407
    add_bos: bool | None = None
    pad_token_id: int | None = None
    input_bindings: dict[str, str | None] | None = None
    vocab_bytes: bytes | None = None
    merges_bytes: bytes | None = None
    vocab_txt_bytes: bytes | None = None
    tokenizer_json_bytes: bytes | None = None
    sp_model_bytes: bytes | None = None
    tokenizer_config_bytes: bytes | None = None
    description: str | None = None
    codec_id: str = CODEC_FLOAT32_LE
    format_version: int = EMBEDDING_FORMAT_VERSION

    @property
    def space_id(self) -> str:
        return compute_space_id(
            provider_id=self.provider_id,
            model_id=self.model_id,
            model_version=self.model_version,
            dimension=self.embedding_dim,
            codec_id=self.codec_id,
            format_version=self.format_version,
        )

    @classmethod
    def from_mapping(cls, raw: Mapping[str, Any]) -> TextCompanionConfig:
        def _read_opt_bytes(bytes_key: str, path_key: str) -> bytes | None:
            if raw.get(bytes_key) is not None:
                return bytes(raw[bytes_key])
            if raw.get(path_key) is not None:
                return Path(raw[path_key]).read_bytes()
            return None

        text_bytes = _read_opt_bytes("text_model_bytes", "text_model_path")
        if text_bytes is None:
            raise ValueError("TextCompanionConfig requires 'text_model_bytes' or 'text_model_path'")
        return cls(
            provider_id=str(raw["provider_id"]),
            model_id=str(raw["model_id"]),
            display_name=str(raw["display_name"]),
            model_version=int(raw.get("model_version", 1)),
            embedding_dim=int(raw["embedding_dim"]),
            tokenizer_type=raw["tokenizer_type"],
            text_model_bytes=text_bytes,
            max_seq_len=int(raw.get("max_seq_len", 77)),
            context_length=int(raw["context_length"]) if raw.get("context_length") is not None else None,
            pooling=raw.get("pooling", "eos"),
            lowercase=bool(raw.get("lowercase", True)),
            nfkc_normalize=bool(raw.get("nfkc_normalize", False)),
            skip_english_translation=bool(raw.get("skip_english_translation", False)),
            l2_normalize=bool(raw.get("l2_normalize", True)),
            sot_token_id=int(raw.get("sot_token_id", 49406)),
            eot_token_id=int(raw.get("eot_token_id", 49407)),
            add_bos=bool(raw["add_bos"]) if raw.get("add_bos") is not None else None,
            pad_token_id=int(raw["pad_token_id"]) if raw.get("pad_token_id") is not None else None,
            input_bindings=dict(raw["input_bindings"]) if raw.get("input_bindings") is not None else None,
            vocab_bytes=_read_opt_bytes("vocab_bytes", "vocab_path"),
            merges_bytes=_read_opt_bytes("merges_bytes", "merges_path"),
            vocab_txt_bytes=_read_opt_bytes("vocab_txt_bytes", "vocab_txt_path"),
            tokenizer_json_bytes=_read_opt_bytes("tokenizer_json_bytes", "tokenizer_json_path"),
            sp_model_bytes=_read_opt_bytes("sp_model_bytes", "sp_model_path"),
            tokenizer_config_bytes=_read_opt_bytes("tokenizer_config_bytes", "tokenizer_config_path"),
            description=str(raw["description"]) if raw.get("description") is not None else None,
            codec_id=str(raw.get("codec_id", CODEC_FLOAT32_LE)),
            format_version=int(raw.get("format_version", EMBEDDING_FORMAT_VERSION)),
        )


def companion_package_rel_path(space_id: str) -> str:
    """Return `.localalbum/models/<spaceId>/text_package.zip`."""
    if not isinstance(space_id, str) or not space_id.strip():
        raise ValueError("space_id must be non-empty")
    if "/" in space_id or "\\" in space_id or ".." in space_id:
        raise ValueError(f"Unsafe space_id: {space_id!r}")
    return f".localalbum/models/{space_id}/text_package.zip"


def _inspect_text_onnx_inputs(onnx_bytes: bytes) -> list[str]:
    if not onnx_bytes:
        raise ValueError("text_model_bytes must not be empty")
    if onnx is None:
        try:
            import onnxruntime as ort  # type: ignore
        except ImportError as exc:
            raise RuntimeError("Either 'onnx' or 'onnxruntime' is required to inspect ONNX text models") from exc
        opts = ort.SessionOptions()
        sess = ort.InferenceSession(onnx_bytes, sess_options=opts, providers=["CPUExecutionProvider"])
        non_init_inputs = [inp.name for inp in sess.get_inputs()]
        if not (1 <= len(non_init_inputs) <= 3):
            raise ValueError(f"v2 text_model must have 1..3 inputs, got {len(non_init_inputs)}")
        if len(sess.get_outputs()) < 1:
            raise ValueError("v2 text_model must have at least 1 output")
        return non_init_inputs
    model = onnx.load_model_from_string(onnx_bytes)
    if not model.HasField("graph"):
        raise ValueError("ONNX text model missing graph")
    if model.ir_version <= 0 or model.ir_version > MAX_ONNX_IR_VERSION:
        raise ValueError(
            f"ONNX text model ir_version={model.ir_version} exceeds max {MAX_ONNX_IR_VERSION}"
        )
    if len(model.opset_import) == 0:
        raise ValueError("ONNX text model has no opset_import entries")
    for op in model.opset_import:
        if (op.domain or "") not in ALLOWED_ONNX_DOMAINS:
            raise ValueError(f"Forbidden ONNX opset domain {op.domain!r}")
    for init in model.graph.initializer:
        if init.data_location == TensorProto.EXTERNAL or len(init.external_data) > 0:
            raise ValueError(f"External tensor data forbidden on initializer {init.name!r}")
    if len(model.graph.node) < 1:
        raise ValueError("ONNX text model graph must contain at least 1 node")
    for node in model.graph.node:
        if (node.domain or "") not in ALLOWED_ONNX_DOMAINS:
            raise ValueError(f"Forbidden ONNX node domain {node.domain!r}")

    init_names = {init.name for init in model.graph.initializer}
    init_names.update(s.values.name for s in model.graph.sparse_initializer if s.values.name)
    non_init_inputs = [vi.name for vi in model.graph.input if vi.name not in init_names]
    if not (1 <= len(non_init_inputs) <= 3):
        raise ValueError(f"v2 text_model must have 1..3 inputs, got {len(non_init_inputs)}")
    if len(model.graph.output) < 1:
        raise ValueError("v2 text_model must have at least 1 output")
    return non_init_inputs


def export_text_companion_package(
    space_config: TextCompanionConfig | Mapping[str, Any],
    out_zip_path: Path | str,
    *,
    compress_level: int = 6,
) -> Path:
    """Export a validated `MODEL_PACKAGE_SPEC` v2 `text_only_companion` archive atomically."""
    cfg = (
        space_config
        if isinstance(space_config, TextCompanionConfig)
        else TextCompanionConfig.from_mapping(space_config)
    )

    if not PROVIDER_ID_SEMANTIC_RE.fullmatch(cfg.provider_id):
        raise ValueError(
            f"provider_id {cfg.provider_id!r} must match ^imported:semantic:[a-z0-9][a-z0-9._-]{{0,63}}$"
        )
    if not MODEL_ID_RE.fullmatch(cfg.model_id):
        raise ValueError(f"Invalid model_id: {cfg.model_id!r}")
    if not cfg.display_name.strip() or len(cfg.display_name) > 120:
        raise ValueError(f"Invalid display_name: {cfg.display_name!r}")
    if isinstance(cfg.model_version, bool) or cfg.model_version < 1:
        raise ValueError(f"model_version must be >= 1, got {cfg.model_version!r}")
    if isinstance(cfg.embedding_dim, bool) or cfg.embedding_dim <= 0:
        raise ValueError(f"embedding_dim must be > 0, got {cfg.embedding_dim!r}")
    if cfg.tokenizer_type not in ALLOWED_TOKENIZER_TYPES:
        raise ValueError(f"Unsupported tokenizer_type: {cfg.tokenizer_type!r}")
    if cfg.pooling not in ALLOWED_POOLING_MODES:
        raise ValueError(f"Unsupported pooling: {cfg.pooling!r}")
    if cfg.max_seq_len <= 0:
        raise ValueError(f"max_seq_len must be > 0, got {cfg.max_seq_len!r}")
    if cfg.context_length is not None and cfg.max_seq_len > cfg.context_length:
        raise ValueError(
            f"max_seq_len ({cfg.max_seq_len}) cannot exceed context_length ({cfg.context_length})"
        )

    input_names = _inspect_text_onnx_inputs(cfg.text_model_bytes)
    if len(input_names) > 1 and cfg.input_bindings is None:
        raise ValueError(
            f"textModel has {len(input_names)} inputs ({input_names}); input_bindings is required"
        )
    if cfg.input_bindings is not None:
        unknown_keys = set(cfg.input_bindings.keys()) - {
            "input_ids",
            "attention_mask",
            "token_type_ids",
            "dtype",
        }
        if unknown_keys:
            raise ValueError(f"input_bindings contains unknown keys: {sorted(unknown_keys)}")
        dtype_val = cfg.input_bindings.get("dtype")
        if dtype_val is not None and dtype_val not in ALLOWED_INPUT_DTYPES:
            raise ValueError(f"input_bindings.dtype must be int64 or int32, got {dtype_val!r}")
        bound_names = {
            cfg.input_bindings.get(k)
            for k in ("input_ids", "attention_mask", "token_type_ids")
            if cfg.input_bindings.get(k) is not None
        }
        if bound_names != set(input_names):
            raise ValueError(
                f"input_bindings {sorted(bound_names)} must match textModel inputs {sorted(input_names)}"
            )

    files_map: dict[str, str] = {"textModel": "text_model.onnx"}
    payloads: dict[str, bytes] = {"text_model.onnx": cfg.text_model_bytes}

    if cfg.tokenizer_type == "byte_bpe":
        if not cfg.vocab_bytes or not cfg.merges_bytes:
            raise ValueError("byte_bpe requires non-empty vocab_bytes and merges_bytes")
        try:
            vocab_obj = json.loads(cfg.vocab_bytes.decode("utf-8"))
        except Exception as exc:
            raise ValueError(f"byte_bpe vocab_bytes must be valid UTF-8 JSON: {exc}") from exc
        if not isinstance(vocab_obj, dict) or not vocab_obj:
            raise ValueError("byte_bpe vocab must be a non-empty JSON object")
        vocab_ids: set[int] = set()
        for tok, tid in vocab_obj.items():
            if not isinstance(tok, str) or isinstance(tid, bool) or not isinstance(tid, int) or tid < 0:
                raise ValueError(f"Invalid byte_bpe vocab entry {tok!r}: {tid!r}")
            vocab_ids.add(tid)
        if cfg.sot_token_id not in vocab_ids:
            raise ValueError(f"contract.sotTokenId={cfg.sot_token_id} not present in vocab")
        if cfg.eot_token_id not in vocab_ids:
            raise ValueError(f"contract.eotTokenId={cfg.eot_token_id} not present in vocab")
        try:
            merges_text = cfg.merges_bytes.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise ValueError(f"byte_bpe merges_bytes must be valid UTF-8: {exc}") from exc
        if not any(ln.strip() and not ln.lstrip().startswith("#") for ln in merges_text.splitlines()):
            raise ValueError("byte_bpe merges file contains no merge rules")
        files_map["vocab"] = "vocab.json"
        files_map["merges"] = "merges.txt"
        payloads["vocab.json"] = cfg.vocab_bytes
        payloads["merges.txt"] = cfg.merges_bytes
    elif cfg.tokenizer_type == "wordpiece":
        if not cfg.vocab_txt_bytes and not cfg.tokenizer_json_bytes:
            raise ValueError("wordpiece requires vocab_txt_bytes and/or tokenizer_json_bytes")
        if cfg.vocab_txt_bytes:
            files_map["vocabTxt"] = "vocab.txt"
            payloads["vocab.txt"] = cfg.vocab_txt_bytes
        if cfg.tokenizer_json_bytes:
            files_map["tokenizerJson"] = "tokenizer.json"
            payloads["tokenizer.json"] = cfg.tokenizer_json_bytes
    else:  # sentencepiece
        if not cfg.sp_model_bytes and not cfg.tokenizer_json_bytes:
            raise ValueError("sentencepiece requires sp_model_bytes and/or tokenizer_json_bytes")
        if cfg.sp_model_bytes:
            files_map["spModel"] = "sp.model"
            payloads["sp.model"] = cfg.sp_model_bytes
        if cfg.tokenizer_json_bytes:
            files_map["tokenizerJson"] = "tokenizer.json"
            payloads["tokenizer.json"] = cfg.tokenizer_json_bytes

    if cfg.tokenizer_config_bytes:
        files_map["tokenizerConfig"] = "tokenizer_config.json"
        payloads["tokenizer_config.json"] = cfg.tokenizer_config_bytes

    contract: dict[str, Any] = {
        "embeddingDim": cfg.embedding_dim,
        "contextLength": cfg.context_length if cfg.context_length is not None else cfg.max_seq_len,
        "maxSeqLen": cfg.max_seq_len,
        "tokenizerType": cfg.tokenizer_type,
        "lowercase": cfg.lowercase,
        "nfkcNormalize": cfg.nfkc_normalize,
        "skipEnglishTranslation": cfg.skip_english_translation,
        "l2Normalize": cfg.l2_normalize,
        "pooling": cfg.pooling,
        "sotTokenId": cfg.sot_token_id,
        "eotTokenId": cfg.eot_token_id,
    }
    if cfg.add_bos is not None:
        contract["addBos"] = bool(cfg.add_bos)
    if cfg.pad_token_id is not None:
        if isinstance(cfg.pad_token_id, bool) or int(cfg.pad_token_id) < 0:
            raise ValueError(f"pad_token_id must be >= 0, got {cfg.pad_token_id!r}")
        contract["padTokenId"] = int(cfg.pad_token_id)
    if cfg.input_bindings is not None:
        contract["inputBindings"] = {
            "input_ids": cfg.input_bindings.get("input_ids", "input_ids"),
            "attention_mask": cfg.input_bindings.get("attention_mask"),
            "token_type_ids": cfg.input_bindings.get("token_type_ids"),
            "dtype": cfg.input_bindings.get("dtype"),
        }

    manifest: dict[str, Any] = {
        "schemaVersion": 2,
        "slotId": "semantic",
        "mode": "text_only_companion",
        "architectureFamily": "clip_dual_encoder_onnx",
        "providerId": cfg.provider_id,
        "modelId": cfg.model_id,
        "displayName": cfg.display_name,
        "modelVersion": cfg.model_version,
        "runtime": "onnx",
        "files": files_map,
        "contract": contract,
    }
    if cfg.description is not None:
        manifest["description"] = cfg.description

    manifest_bytes = (json.dumps(manifest, indent=2, ensure_ascii=False) + "\n").encode("utf-8")

    out_path = Path(out_zip_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            dir=out_path.parent,
            prefix=f".tmp_{out_path.stem}_",
            suffix=".zip",
            delete=False,
        ) as tf:
            tmp_path = Path(tf.name)
        with zipfile.ZipFile(
            tmp_path,
            "w",
            compression=zipfile.ZIP_DEFLATED,
            compresslevel=compress_level,
        ) as zf:
            zf.writestr("manifest.json", manifest_bytes)
            for rel_name in sorted(payloads.keys()):
                zf.writestr(rel_name, payloads[rel_name])
        os.replace(tmp_path, out_path)
        tmp_path = None
        return out_path
    finally:
        if tmp_path is not None and tmp_path.exists():
            tmp_path.unlink(missing_ok=True)


# ---------------------------------------------------------------------------
# Stage-Level Promotion Planner
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class StageState:
    """Existing `analysis_state` record for a `(media_key, stage_id)` pair."""

    stage_id: str
    provider_id: str
    model_version: int
    tier: str = "PC_HIGH"

    def __post_init__(self) -> None:
        if self.tier not in SYNC_TIERS:
            raise ValueError(f"Unsupported sync tier {self.tier!r}; expected one of {sorted(SYNC_TIERS)}")

    @classmethod
    def coerce(cls, value: StageState | Mapping[str, Any]) -> StageState:
        if isinstance(value, StageState):
            return value
        return cls(
            stage_id=str(value.get("stageId", value.get("stage_id", ""))),
            provider_id=str(value.get("providerId", value.get("provider_id", ""))),
            model_version=int(value.get("modelVersion", value.get("model_version", 1))),
            tier=str(value.get("tier", value.get("syncTier", "PC_HIGH"))),
        )


@dataclass(frozen=True)
class StagePromotionDecision:
    media_key: str
    stage_id: str
    should_run: bool
    reason: Literal["missing", "tier_promotion", "model_upgraded", "unchanged_pc_high", "stage_unconfigured"]


class StagePromotionPlanner:
    """Decides per-(mediaKey, stageId) whether PC inference must run or can be skipped."""

    def __init__(self, active_configs: Mapping[str, StageModelConfig] | PipelineBackends) -> None:
        if isinstance(active_configs, PipelineBackends):
            self._active: dict[str, StageModelConfig] = active_configs.active_stage_configs()
        else:
            self._active = dict(active_configs)

    @property
    def active_configs(self) -> dict[str, StageModelConfig]:
        return dict(self._active)

    def evaluate_stage(
        self,
        media_key: str,
        stage_id: str,
        existing: StageState | Mapping[str, Any] | None,
    ) -> StagePromotionDecision:
        cfg = self._active.get(stage_id)
        if cfg is None:
            return StagePromotionDecision(
                media_key=media_key,
                stage_id=stage_id,
                should_run=False,
                reason="stage_unconfigured",
            )
        if existing is None:
            return StagePromotionDecision(
                media_key=media_key,
                stage_id=stage_id,
                should_run=True,
                reason="missing",
            )
        state = StageState.coerce(existing)
        if state.tier != "PC_HIGH":
            return StagePromotionDecision(
                media_key=media_key,
                stage_id=stage_id,
                should_run=True,
                reason="tier_promotion",
            )
        if state.provider_id != cfg.provider_id or state.model_version != cfg.model_version:
            return StagePromotionDecision(
                media_key=media_key,
                stage_id=stage_id,
                should_run=True,
                reason="model_upgraded",
            )
        return StagePromotionDecision(
            media_key=media_key,
            stage_id=stage_id,
            should_run=False,
            reason="unchanged_pc_high",
        )

    def plan_item(
        self,
        media_key: str,
        existing_states: Sequence[StageState | Mapping[str, Any]] | Mapping[str, StageState | Mapping[str, Any]] | None = None,
        *,
        target_stages: Sequence[str] | None = None,
    ) -> list[str]:
        by_stage: dict[str, StageState] = {}
        if isinstance(existing_states, Mapping):
            for sid, st in existing_states.items():
                coerced = StageState.coerce(st)
                by_stage[coerced.stage_id or str(sid)] = coerced
        elif existing_states is not None:
            for st in existing_states:
                coerced = StageState.coerce(st)
                by_stage[coerced.stage_id] = coerced

        stage_order = list(target_stages) if target_stages is not None else list(self._active.keys())
        selected: list[str] = []
        for stage_id in stage_order:
            decision = self.evaluate_stage(media_key, stage_id, by_stage.get(stage_id))
            if decision.should_run:
                selected.append(stage_id)
        return selected

    def plan_batch(
        self,
        media_keys: Sequence[str],
        existing_by_media: Mapping[
            str,
            Sequence[StageState | Mapping[str, Any]] | Mapping[str, StageState | Mapping[str, Any]],
        ] | None = None,
        *,
        target_stages: Sequence[str] | None = None,
    ) -> dict[str, list[str]]:
        state_map = existing_by_media or {}
        plan: dict[str, list[str]] = {}
        for mk in media_keys:
            stages = self.plan_item(mk, state_map.get(mk), target_stages=target_stages)
            if stages:
                plan[mk] = stages
        return plan


# ---------------------------------------------------------------------------
# WebP Thumbnail Writers (grid 256x256, preview <=1280px, faces 192x192)
# ---------------------------------------------------------------------------


def _prepare_rgb_image(image: Image.Image) -> Image.Image:
    transposed = ImageOps.exif_transpose(image)
    if transposed.mode == "RGB":
        return transposed
    if transposed.mode in ("RGBA", "LA") or (
        transposed.mode == "P" and "transparency" in transposed.info
    ):
        rgba = transposed.convert("RGBA")
        bg = Image.new("RGB", rgba.size, (0, 0, 0))
        bg.paste(rgba, mask=rgba.getchannel("A"))
        return bg
    return transposed.convert("RGB")


def _encode_image_webp(image: Image.Image, *, quality: int = 82) -> bytes:
    buf = io.BytesIO()
    image.save(buf, format="WEBP", quality=quality, method=4)
    return buf.getvalue()


def encode_webp_grid(image: Image.Image, *, quality: int = 82) -> bytes:
    """Encode 256x256 square center-cropped cover WebP thumbnail."""
    rgb = _prepare_rgb_image(image)
    fitted = ImageOps.fit(
        rgb,
        (THUMB_GRID_PX, THUMB_GRID_PX),
        method=Image.Resampling.LANCZOS,
    )
    return _encode_image_webp(fitted, quality=quality)


def encode_webp_preview(image: Image.Image, *, quality: int = 85) -> bytes:
    """Encode aspect-preserving WebP preview with longest side <= 1280px (never upscaling)."""
    rgb = _prepare_rgb_image(image)
    w, h = rgb.size
    longest = max(w, h)
    if longest > THUMB_PREVIEW_PX:
        scale = THUMB_PREVIEW_PX / float(longest)
        new_w = max(1, int(w * scale))
        new_h = max(1, int(h * scale))
        resized = rgb.resize((new_w, new_h), resample=Image.Resampling.LANCZOS)
    else:
        resized = rgb
    return _encode_image_webp(resized, quality=quality)


def encode_webp_face_crop(
    image_or_bytes: Image.Image | bytes,
    box_norm: tuple[float, float, float, float] | None = None,
    *,
    quality: int = 82,
) -> bytes:
    """Encode 192x192 square WebP face crop from normalized box or pre-cropped bytes."""
    if isinstance(image_or_bytes, (bytes, bytearray, memoryview)):
        with Image.open(io.BytesIO(bytes(image_or_bytes))) as opened:
            rgb = _prepare_rgb_image(opened)
    else:
        rgb = _prepare_rgb_image(image_or_bytes)

    if box_norm is not None:
        w, h = rgb.size
        left = max(0, min(w - 1, int(math.floor(max(0.0, min(1.0, box_norm[0])) * w))))
        top = max(0, min(h - 1, int(math.floor(max(0.0, min(1.0, box_norm[1])) * h))))
        right = max(left + 1, min(w, int(math.ceil(max(0.0, min(1.0, box_norm[2])) * w))))
        bottom = max(top + 1, min(h, int(math.ceil(max(0.0, min(1.0, box_norm[3])) * h))))
        cropped = rgb.crop((left, top, right, bottom))
    else:
        cropped = rgb

    fitted = ImageOps.fit(
        cropped,
        (THUMB_FACES_PX, THUMB_FACES_PX),
        method=Image.Resampling.LANCZOS,
    )
    return _encode_image_webp(fitted, quality=quality)


def write_webp_thumbnails(
    transport: StorageTransportLike,
    media_key: str,
    image_path: Path | Image.Image,
    *,
    faces: Sequence[FaceDetection] = (),
    grid_quality: int = 82,
    preview_quality: int = 85,
    face_quality: int = 82,
    fsync: bool = True,
    on_blob: Callable[[str, str, bytes], None] | None = None,
    write_loose_packed_kinds: bool = True,
) -> dict[str, str]:
    """Generate and atomically write `grid`, `preview`, and `faces` WebP thumbnails."""
    written: dict[str, str] = {}

    def _write_for_img(img: Image.Image) -> None:
        grid_rel = thumb_rel_path("grid", media_key)
        preview_rel = thumb_rel_path("preview", media_key)
        grid_bytes = encode_webp_grid(img, quality=grid_quality)
        if on_blob is not None:
            on_blob("grid", media_key, grid_bytes)
        if write_loose_packed_kinds:
            write_bytes_atomic_fast(
                transport,
                grid_rel,
                grid_bytes,
                fsync=fsync,
            )
        written[grid_rel] = "grid"
        write_bytes_atomic_fast(
            transport,
            preview_rel,
            encode_webp_preview(img, quality=preview_quality),
            fsync=fsync,
        )
        written[preview_rel] = "preview"

        for det in faces:
            fk = det.face_key or det.resolve_face_key(media_key)
            face_rel = thumb_rel_path("faces", fk)
            if det.crop_bytes is not None:
                face_bytes = encode_webp_face_crop(det.crop_bytes, None, quality=face_quality)
            else:
                face_bytes = encode_webp_face_crop(img, det.box_norm, quality=face_quality)
            if on_blob is not None:
                on_blob("faces", fk, face_bytes)
            if write_loose_packed_kinds:
                write_bytes_atomic_fast(transport, face_rel, face_bytes, fsync=fsync)
            written[face_rel] = fk

    if isinstance(image_path, Image.Image):
        _write_for_img(image_path)
    else:
        with Image.open(image_path) as opened:
            _write_for_img(opened)
    return written


# ---------------------------------------------------------------------------
# Bounded Batch Streaming Runner
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class MediaWorkItem:
    media_key: str
    rel_path: str
    existing_states: Mapping[str, StageState | Mapping[str, Any]] | Sequence[StageState | Mapping[str, Any]] = field(
        default_factory=dict
    )
    generate_thumbnails: bool = True

    def __post_init__(self) -> None:
        object.__setattr__(self, "rel_path", normalize_rel_path(self.rel_path))


@dataclass(frozen=True)
class ImageAnalysisResult:
    media_key: str
    rel_path: str
    executed_stages: list[str]
    semantic: SemanticResult | None = None
    scene: SceneResult | None = None
    faces: list[FaceDetection] = field(default_factory=list)
    ocr: OcrResult | None = None
    quality: QualityResult | None = None
    vlm: VlmCaptionResult | None = None
    written_thumbnails: dict[str, str] = field(default_factory=dict)
    updated_states: list[StageState] = field(default_factory=list)
    fts_text: str = ""


def _chunked(items: Sequence[Any], size: int) -> Iterable[list[Any]]:
    for idx in range(0, len(items), size):
        yield list(items[idx : idx + size])


_IMAGE_DECODE_ERRORS = (
    OSError,
    Image.DecompressionBombError,
    SyntaxError,
    EOFError,
    ValueError,
    struct.error,
    zlib.error,
)

_BACKEND_IMAGE_ERRORS = (
    OSError,
    Image.DecompressionBombError,
)


def _validate_image_file(image_path: Path) -> None:
    """Validate that `image_path` can be opened and decoded as an image."""
    with Image.open(image_path) as opened:
        rgb = _prepare_rgb_image(opened)
        rgb.load()


def _decode_validated_rgb_image(image_path: Path, max_cache_dim: int = 3072) -> Image.Image:
    """Open, EXIF-orient, validate, and optionally bound-resize one image to RGB."""
    with Image.open(image_path) as opened:
        rgb = _prepare_rgb_image(opened)
        rgb.load()
    if max(rgb.width, rgb.height) > max_cache_dim:
        scale = max_cache_dim / float(max(rgb.width, rgb.height))
        rgb = rgb.resize(
            (max(1, int(round(rgb.width * scale))), max(1, int(round(rgb.height * scale)))),
            Image.Resampling.BILINEAR,
        )
    return rgb


@dataclass
class _PreparedBatchInputs:
    planned_stages: dict[str, list[str]]
    local_paths: dict[str, Path]
    decoded_images: dict[Path, Image.Image]
    skipped_keys: set[str]
    failures: list[tuple[str, str, str, str]]


class ImagePipelineRunner:
    """Streams media into `SessionWorkspace` in bounded batches with immediate temp cleanup."""

    def __init__(
        self,
        backends: PipelineBackends,
        batch_config: BatchConfig | None = None,
        planner: StagePromotionPlanner | None = None,
        tuning: ScanTuningConfig | None = None,
    ) -> None:
        self.backends = backends
        self.batch_config = batch_config or BatchConfig.for_device("cpu")
        self.planner = planner or StagePromotionPlanner(backends)
        self.tuning = tuning or ScanTuningConfig.from_preset("balanced")

    def _prepare_batch_inputs(
        self,
        transport: StorageTransportLike,
        batch_items: list[MediaWorkItem],
        batch_dir: Path,
        *,
        decode_workers: int,
        decode_pool: ThreadPoolExecutor | None = None,
    ) -> _PreparedBatchInputs:
        planned_stages: dict[str, list[str]] = {}
        to_prepare: list[tuple[int, MediaWorkItem]] = []
        for idx, item in enumerate(batch_items):
            stages = self.planner.plan_item(item.media_key, item.existing_states)
            planned_stages[item.media_key] = stages
            if not stages and not item.generate_thumbnails:
                continue
            to_prepare.append((idx, item))

        local_paths: dict[str, Path] = {}
        decoded_images: dict[Path, Image.Image] = {}
        skipped_keys: set[str] = set()
        failures: list[tuple[str, str, str, str]] = []
        resolve_local = getattr(transport, "resolve_local_read_path", None)
        decode_max_dim = self.tuning.decode_max_dim

        def _prep_one(entry: tuple[int, MediaWorkItem]) -> tuple[str, str, Path | None, Image.Image | None, str | None]:
            idx, item = entry
            ext = Path(item.rel_path).suffix.lower() or ".bin"
            local_direct = resolve_local(item.rel_path) if callable(resolve_local) else None
            if local_direct is not None:
                try:
                    img = _decode_validated_rgb_image(local_direct, max_cache_dim=decode_max_dim)
                    return item.media_key, item.rel_path, local_direct, img, None
                except _IMAGE_DECODE_ERRORS as exc:
                    return item.media_key, item.rel_path, None, None, type(exc).__name__

            # Never leak original filenames onto local scratch paths.
            batch_dir.mkdir(parents=True, exist_ok=True)
            local_file = batch_dir / f"item_{idx:05d}_{item.media_key[:16]}{ext}"
            try:
                transport.stream_to_file(item.rel_path, local_file)
                img = _decode_validated_rgb_image(local_file, max_cache_dim=decode_max_dim)
                return item.media_key, item.rel_path, local_file, img, None
            except _IMAGE_DECODE_ERRORS as exc:
                if isinstance(exc, TransportReadOnlyError):
                    raise
                local_file.unlink(missing_ok=True)
                return item.media_key, item.rel_path, None, None, type(exc).__name__

        if to_prepare:
            workers = max(1, min(int(decode_workers), len(to_prepare)))
            if workers == 1 or len(to_prepare) == 1:
                prepped = [_prep_one(entry) for entry in to_prepare]
            elif decode_pool is not None:
                prepped = list(decode_pool.map(_prep_one, to_prepare))
            else:
                with ThreadPoolExecutor(max_workers=workers) as pool:
                    prepped = list(pool.map(_prep_one, to_prepare))

            cache_bytes = 0
            max_cache_bytes = int(self.tuning.rgb_cache_max_mb) * 1024 * 1024
            for mk, rel_path, lpath, img, err_name in prepped:
                if err_name is not None or lpath is None:
                    skipped_keys.add(mk)
                    failures.append((mk, rel_path, "decode", err_name or "DecodeError"))
                    logger.warning(
                        "Corrupt or unreadable image skipped for mediaKey=%s: %s",
                        mk[:12],
                        err_name or "DecodeError",
                    )
                    continue
                local_paths[mk] = lpath
                if img is not None:
                    est_bytes = img.width * img.height * 3
                    if cache_bytes + est_bytes <= max_cache_bytes:
                        decoded_images[lpath] = img
                        cache_bytes += est_bytes

        return _PreparedBatchInputs(
            planned_stages=planned_stages,
            local_paths=local_paths,
            decoded_images=decoded_images,
            skipped_keys=skipped_keys,
            failures=failures,
        )

    def run_batches(
        self,
        transport: StorageTransportLike,
        items: Sequence[MediaWorkItem],
        *,
        base_tmp: Path | str | None = None,
        run_vlm: bool = False,
        on_batch_complete: Callable[[int, Path], None] | None = None,
        on_stage_event: Callable[[str, int, int, float, int, int], None] | None = None,
        on_batch_summary: Callable[[int, int, list[ImageAnalysisResult]], None] | None = None,
        retain_results: bool = True,
        cancel_event: threading.Event | None = None,
        on_item_failure: Callable[[str, str, str, str], None] | None = None,
        on_thumb_blob: Callable[[str, str, str, bytes], None] | None = None,
        write_loose_packed_kinds: bool = True,
    ) -> list[ImageAnalysisResult]:
        if not items:
            return []

        from localalbum_scanner.transport import LocalFsTransport

        results: list[ImageAnalysisResult] = []
        batches = list(_chunked(items, self.batch_config.batch_size))
        total_batches = len(batches)
        decode_workers = self.tuning.decode_workers
        can_zero_copy = (
            callable(getattr(transport, "resolve_local_read_path", None))
            and isinstance(transport, LocalFsTransport)
        )
        allow_prefetch = on_batch_complete is None or can_zero_copy
        prefetch_depth = 0 if not allow_prefetch else (1 if can_zero_copy else 2)

        with (
            SessionWorkspace(base_tmp=base_tmp) as ws_root,
            (
                ThreadPoolExecutor(max_workers=max(1, int(decode_workers)))
                if int(decode_workers) > 1
                else contextlib.nullcontext()
            ) as decode_pool,
            ThreadPoolExecutor(max_workers=max(1, prefetch_depth)) as prefetch_pool,
        ):
            pending_prefetches: deque[tuple[int, Path, Future[_PreparedBatchInputs]]] = deque()
            next_submit_idx = 0

            def _enqueue_prefetch() -> None:
                nonlocal next_submit_idx
                while (
                    next_submit_idx < total_batches
                    and len(pending_prefetches) < prefetch_depth
                    and (cancel_event is None or not cancel_event.is_set())
                ):
                    p_dir = ws_root / f"batch_{next_submit_idx:05d}"
                    p_fut = prefetch_pool.submit(
                        self._prepare_batch_inputs,
                        transport,
                        batches[next_submit_idx],
                        p_dir,
                        decode_workers=decode_workers,
                        decode_pool=decode_pool,
                    )
                    pending_prefetches.append((next_submit_idx, p_dir, p_fut))
                    next_submit_idx += 1

            try:
                if prefetch_depth > 0:
                    _enqueue_prefetch()

                for batch_idx, batch_items in enumerate(batches):
                    if cancel_event is not None and cancel_event.is_set():
                        break

                    if pending_prefetches and pending_prefetches[0][0] == batch_idx:
                        _, batch_dir, next_future = pending_prefetches.popleft()
                        prepared = next_future.result()
                    else:
                        batch_dir = ws_root / f"batch_{batch_idx:05d}"
                        if next_submit_idx <= batch_idx:
                            next_submit_idx = batch_idx + 1
                        prepared = self._prepare_batch_inputs(
                            transport,
                            batch_items,
                            batch_dir,
                            decode_workers=decode_workers,
                            decode_pool=decode_pool,
                        )

                    if prefetch_depth > 0:
                        _enqueue_prefetch()

                    try:
                        batch_results = self._process_single_batch(
                            transport=transport,
                            batch_items=batch_items,
                            batch_dir=batch_dir,
                            run_vlm=run_vlm,
                            batch_idx=batch_idx,
                            total_batches=total_batches,
                            on_stage_event=on_stage_event,
                            prepared=prepared,
                            on_item_failure=on_item_failure,
                            on_thumb_blob=on_thumb_blob,
                            write_loose_packed_kinds=write_loose_packed_kinds,
                        )
                        if retain_results:
                            results.extend(batch_results)
                    finally:
                        prepared.decoded_images.clear()
                        if batch_dir.exists():
                            shutil.rmtree(batch_dir, ignore_errors=False)
                    if on_batch_summary is not None:
                        on_batch_summary(batch_idx, total_batches, batch_results)
                    if on_batch_complete is not None:
                        on_batch_complete(batch_idx, ws_root)
            finally:
                while pending_prefetches:
                    _, orphan_dir, orphan_fut = pending_prefetches.popleft()
                    if not orphan_fut.cancel():
                        try:
                            orphan_fut.result()
                        except Exception:
                            pass
                    if orphan_dir.exists():
                        shutil.rmtree(orphan_dir, ignore_errors=True)
        return results

    def _run_slot_with_isolation(
        self,
        slot_items: list[MediaWorkItem],
        local_paths: Mapping[str, Path],
        skipped_keys: set[str],
        infer_fn: Callable[[Sequence[Path]], Sequence[Any]],
    ) -> list[tuple[MediaWorkItem, Any]]:
        eligible = [it for it in slot_items if it.media_key not in skipped_keys]
        if not eligible:
            return []
        try:
            raw_results = infer_fn([local_paths[it.media_key] for it in eligible])
        except _BACKEND_IMAGE_ERRORS as exc:
            if isinstance(exc, TransportReadOnlyError):
                raise
            if len(eligible) == 1:
                bad_item = eligible[0]
                skipped_keys.add(bad_item.media_key)
                logger.warning(
                    "Image inference skipped for mediaKey=%s: %s",
                    bad_item.media_key[:12],
                    type(exc).__name__,
                )
                return []
            isolated: list[tuple[MediaWorkItem, Any]] = []
            for single in eligible:
                try:
                    single_res = infer_fn([local_paths[single.media_key]])
                except _BACKEND_IMAGE_ERRORS as single_exc:
                    if isinstance(single_exc, TransportReadOnlyError):
                        raise
                    skipped_keys.add(single.media_key)
                    logger.warning(
                        "Image inference skipped for mediaKey=%s: %s",
                        single.media_key[:12],
                        type(single_exc).__name__,
                    )
                    continue
                isolated.extend(zip([single], single_res, strict=True))
            return isolated
        return list(zip(eligible, raw_results, strict=True))

    def _process_single_batch(
        self,
        *,
        transport: StorageTransportLike,
        batch_items: list[MediaWorkItem],
        batch_dir: Path,
        run_vlm: bool,
        batch_idx: int = 0,
        total_batches: int = 1,
        on_stage_event: Callable[[str, int, int, float, int, int], None] | None = None,
        prepared: _PreparedBatchInputs | None = None,
        on_item_failure: Callable[[str, str, str, str], None] | None = None,
        on_thumb_blob: Callable[[str, str, str, bytes], None] | None = None,
        write_loose_packed_kinds: bool = True,
    ) -> list[ImageAnalysisResult]:
        active_configs = self.planner.active_configs
        if prepared is None:
            prepared = self._prepare_batch_inputs(
                transport,
                batch_items,
                batch_dir,
                decode_workers=self.tuning.decode_workers,
            )
        planned_stages = prepared.planned_stages
        local_paths = prepared.local_paths
        decoded_images = prepared.decoded_images
        skipped_keys = prepared.skipped_keys
        if on_item_failure is not None:
            for mk, rel_path, stage, err_name in prepared.failures:
                on_item_failure(mk, rel_path, stage, err_name)

        sem_map: dict[str, SemanticResult] = {}
        scene_map: dict[str, SceneResult] = {}
        face_map: dict[str, list[FaceDetection]] = {}
        ocr_map: dict[str, OcrResult] = {}
        quality_map: dict[str, QualityResult] = {}
        vlm_map: dict[str, VlmCaptionResult] = {}

        try:
            from localalbum_scanner.onnx_backends import shared_batch_rgb_cache

            rgb_ctx: Any = shared_batch_rgb_cache(decoded_images)
        except Exception:  # pragma: no cover
            import contextlib

            rgb_ctx = contextlib.nullcontext(decoded_images)

        with rgb_ctx:
            if self.backends.semantic is not None:
                sem_items = [
                    it
                    for it in batch_items
                    if it.media_key not in skipped_keys and STAGE_SEMANTIC in planned_stages[it.media_key]
                ]
                if sem_items:
                    t_stage = time.perf_counter()
                    if on_stage_event is not None:
                        on_stage_event(STAGE_SEMANTIC, 0, len(sem_items), 0.0, batch_idx, total_batches)
                    space = get_semantic_space(self.backends.semantic)
                    for it, res in self._run_slot_with_isolation(
                        sem_items,
                        local_paths,
                        skipped_keys,
                        self.backends.semantic.embed_images,
                    ):
                        if isinstance(res, SemanticResult):
                            sem_map[it.media_key] = SemanticResult(
                                vector=res.vector,
                                space_id=res.space_id or space.space_id,
                                codec_id=res.codec_id or space.codec_id,
                                format_version=res.format_version,
                                model_version=space.model_version,
                                embedding_blob=res.embedding_blob,
                            )
                        else:
                            vec = _to_finite_float_list(res)
                            sem_map[it.media_key] = SemanticResult(
                                vector=vec,
                                space_id=space.space_id,
                                codec_id=space.codec_id,
                                format_version=space.format_version,
                                model_version=space.model_version,
                            )
                    if on_stage_event is not None:
                        on_stage_event(STAGE_SEMANTIC, len(sem_map), len(sem_items), (time.perf_counter() - t_stage) * 1000.0, batch_idx, total_batches)

            if self.backends.scene is not None:
                scene_items = [
                    it
                    for it in batch_items
                    if it.media_key not in skipped_keys and STAGE_SCENE in planned_stages[it.media_key]
                ]
                if scene_items:
                    t_stage = time.perf_counter()
                    if on_stage_event is not None:
                        on_stage_event(STAGE_SCENE, 0, len(scene_items), 0.0, batch_idx, total_batches)
                    for it, res in self._run_slot_with_isolation(
                        scene_items,
                        local_paths,
                        skipped_keys,
                        self.backends.scene.classify_scenes,
                    ):
                        scene_map[it.media_key] = res
                    if on_stage_event is not None:
                        on_stage_event(STAGE_SCENE, len(scene_map), len(scene_items), (time.perf_counter() - t_stage) * 1000.0, batch_idx, total_batches)

            if self.backends.face is not None:
                face_items = [
                    it
                    for it in batch_items
                    if it.media_key not in skipped_keys and STAGE_FACE in planned_stages[it.media_key]
                ]
                if face_items:
                    t_stage = time.perf_counter()
                    if on_stage_event is not None:
                        on_stage_event(STAGE_FACE, 0, len(face_items), 0.0, batch_idx, total_batches)
                    for it, dets in self._run_slot_with_isolation(
                        face_items,
                        local_paths,
                        skipped_keys,
                        self.backends.face.detect_faces,
                    ):
                        face_map[it.media_key] = [d.with_media_key(it.media_key) for d in dets]
                    if on_stage_event is not None:
                        on_stage_event(STAGE_FACE, len(face_map), len(face_items), (time.perf_counter() - t_stage) * 1000.0, batch_idx, total_batches)

            if self.backends.ocr is not None:
                ocr_items = [
                    it
                    for it in batch_items
                    if it.media_key not in skipped_keys and STAGE_OCR in planned_stages[it.media_key]
                ]
                if ocr_items and on_stage_event is not None:
                    on_stage_event(STAGE_OCR, 0, len(ocr_items), 0.0, batch_idx, total_batches)
                t_ocr = time.perf_counter()
                for sub_items in _chunked(ocr_items, self.batch_config.ocr_batch_size):
                    for it, res in self._run_slot_with_isolation(
                        sub_items,
                        local_paths,
                        skipped_keys,
                        self.backends.ocr.recognize_text,
                    ):
                        ocr_map[it.media_key] = res
                if ocr_items and on_stage_event is not None:
                    on_stage_event(STAGE_OCR, len(ocr_map), len(ocr_items), (time.perf_counter() - t_ocr) * 1000.0, batch_idx, total_batches)

            if self.backends.quality is not None:
                qual_items = [
                    it
                    for it in batch_items
                    if it.media_key not in skipped_keys and STAGE_QUALITY in planned_stages[it.media_key]
                ]
                if qual_items:
                    for it, res in self._run_slot_with_isolation(
                        qual_items,
                        local_paths,
                        skipped_keys,
                        self.backends.quality.score_quality,
                    ):
                        quality_map[it.media_key] = res

            if run_vlm and self.backends.vlm is not None:
                vlm_items = [
                    it
                    for it in batch_items
                    if it.media_key not in skipped_keys and it.media_key in local_paths
                ]
                if vlm_items:
                    for it, res in self._run_slot_with_isolation(
                        vlm_items,
                        local_paths,
                        skipped_keys,
                        self.backends.vlm.caption_images,
                    ):
                        vlm_map[it.media_key] = res

        thumb_fsync = self.tuning.thumbnail_fsync
        grid_q = int(self.tuning.thumb_grid_quality)
        preview_q = int(self.tuning.thumb_preview_quality)
        face_q = int(self.tuning.thumb_face_quality)
        eligible_for_thumbs = [it for it in batch_items if it.media_key not in skipped_keys]

        def _write_item_thumbs(it: MediaWorkItem) -> tuple[str, dict[str, str], str | None]:
            mk = it.media_key
            faces = face_map.get(mk, [])
            lpath = local_paths.get(mk)
            if lpath is None:
                return mk, {}, None
            img_or_path: Path | Image.Image = decoded_images.get(lpath, lpath)
            thumbs: dict[str, str] = {}
            try:
                blob_cb = (
                    (lambda kind, key, data, _mk=mk: on_thumb_blob(_mk, kind, key, data))
                    if on_thumb_blob is not None
                    else None
                )
                if it.generate_thumbnails:
                    thumbs = write_webp_thumbnails(
                        transport,
                        mk,
                        img_or_path,
                        faces=faces,
                        grid_quality=grid_q,
                        preview_quality=preview_q,
                        face_quality=face_q,
                        fsync=thumb_fsync,
                        on_blob=blob_cb,
                        write_loose_packed_kinds=write_loose_packed_kinds,
                    )
                elif faces:
                    if isinstance(img_or_path, Image.Image):
                        for det in faces:
                            fk = det.face_key or det.resolve_face_key(mk)
                            face_rel = thumb_rel_path("faces", fk)
                            face_bytes = (
                                encode_webp_face_crop(det.crop_bytes, None, quality=face_q)
                                if det.crop_bytes is not None
                                else encode_webp_face_crop(img_or_path, det.box_norm, quality=face_q)
                            )
                            if blob_cb is not None:
                                blob_cb("faces", fk, face_bytes)
                            if write_loose_packed_kinds:
                                write_bytes_atomic_fast(transport, face_rel, face_bytes, fsync=thumb_fsync)
                            thumbs[face_rel] = fk
                    else:
                        with Image.open(img_or_path) as opened:
                            for det in faces:
                                fk = det.face_key or det.resolve_face_key(mk)
                                face_rel = thumb_rel_path("faces", fk)
                                face_bytes = (
                                    encode_webp_face_crop(det.crop_bytes, None, quality=face_q)
                                    if det.crop_bytes is not None
                                    else encode_webp_face_crop(opened, det.box_norm, quality=face_q)
                                )
                                if blob_cb is not None:
                                    blob_cb("faces", fk, face_bytes)
                                if write_loose_packed_kinds:
                                    write_bytes_atomic_fast(transport, face_rel, face_bytes, fsync=thumb_fsync)
                                thumbs[face_rel] = fk
                return mk, thumbs, None
            except _IMAGE_DECODE_ERRORS as exc:
                if isinstance(exc, TransportReadOnlyError):
                    raise
                return mk, {}, type(exc).__name__

        thumbs_by_mk: dict[str, dict[str, str]] = {}
        if eligible_for_thumbs:
            tw = max(1, min(int(self.tuning.thumb_workers), len(eligible_for_thumbs)))
            if tw == 1 or len(eligible_for_thumbs) == 1:
                thumb_outcomes = [_write_item_thumbs(it) for it in eligible_for_thumbs]
            else:
                with ThreadPoolExecutor(max_workers=tw) as tpool:
                    thumb_outcomes = list(tpool.map(_write_item_thumbs, eligible_for_thumbs))
            for mk, thumbs, err_name in thumb_outcomes:
                if err_name is not None:
                    skipped_keys.add(mk)
                    logger.warning(
                        "Image thumbnail generation skipped for mediaKey=%s: %s",
                        mk[:12],
                        err_name,
                    )
                    if on_item_failure is not None:
                        rel_match = next((it.rel_path for it in eligible_for_thumbs if it.media_key == mk), "")
                        on_item_failure(mk, rel_match, "thumbnail", err_name)
                else:
                    thumbs_by_mk[mk] = thumbs

        batch_results: list[ImageAnalysisResult] = []
        for it in batch_items:
            mk = it.media_key
            if mk in skipped_keys:
                continue
            stages = planned_stages[mk]
            faces = face_map.get(mk, [])
            thumbs = thumbs_by_mk.get(mk, {})

            updated_states = [
                StageState(
                    stage_id=sid,
                    provider_id=active_configs[sid].provider_id,
                    model_version=active_configs[sid].model_version,
                    tier="PC_HIGH",
                )
                for sid in stages
                if sid in active_configs
            ]

            scene_res = scene_map.get(mk)
            ocr_res = ocr_map.get(mk)
            vlm_res = vlm_map.get(mk)
            fts_text = build_media_fts_text(
                ocr_text=ocr_res.text if ocr_res else "",
                vlm_summary=vlm_res.vlm_summary if vlm_res else "",
                ai_labels=(vlm_res.ai_labels if vlm_res else ())
                or (scene_res.labels if scene_res else ()),
                scene_type=(vlm_res.scene_type if vlm_res else None)
                or (scene_res.scene_type if scene_res else None),
                media_domain=(vlm_res.media_domain if vlm_res else None)
                or (scene_res.media_domain if scene_res else None),
            )

            batch_results.append(
                ImageAnalysisResult(
                    media_key=mk,
                    rel_path=it.rel_path,
                    executed_stages=stages,
                    semantic=sem_map.get(mk),
                    scene=scene_res,
                    faces=faces,
                    ocr=ocr_res,
                    quality=quality_map.get(mk),
                    vlm=vlm_res,
                    written_thumbnails=thumbs,
                    updated_states=updated_states,
                    fts_text=fts_text,
                )
            )
        return batch_results
