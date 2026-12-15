"""Video deep AI pipeline: ffmpeg keyframes, intra-video face dedup, segmented embeddings, ASR/OCR/VLM, and timeline markers."""

from __future__ import annotations

import base64
from concurrent.futures import ThreadPoolExecutor
import json
import logging
import math
import re
import shutil
import subprocess
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Literal, Protocol, Sequence, runtime_checkable

import numpy as np
from PIL import Image

from localalbum_scanner.pipeline import (
    CODEC_FLOAT32_LE,
    EMBEDDING_FORMAT_VERSION,
    BatchConfig,
    FaceDetection,
    PipelineBackends,
    ScanTuningConfig,
    SceneResult,
    SemanticResult,
    VlmCaptionResult,
    build_media_fts_text,
    encode_embedding,
    encode_webp_grid,
    encode_webp_preview,
    get_semantic_space,
)

logger = logging.getLogger(__name__)

TIMELINE_MARKERS_PLUGIN_ID = "video:timeline_markers"
TIMELINE_MARKERS_FEATURE_TYPE = "timeline_markers"
TIMELINE_MARKERS_SCHEMA_JSON = json.dumps(
    {
        "type": "array",
        "items": {
            "type": "object",
            "required": ["timestampMs", "kind", "label"],
            "properties": {
                "timestampMs": {"type": "integer", "minimum": 0},
                "kind": {"type": "string", "enum": ["face", "asr", "ocr", "vlm"]},
                "label": {"type": "string"},
                "faceKey": {"type": "string"},
            },
        },
    },
    ensure_ascii=False,
)

DEFAULT_SCENE_CHANGE_THRESHOLD = 0.35
DEFAULT_UNIFORM_INTERVAL_SECONDS = 2.0
DEFAULT_FACE_DEDUP_COSINE = 0.65
DEFAULT_MAX_KEYFRAMES = 64

_PTS_TIME_RE = re.compile(r"pts_time:\s*([0-9]+(?:\.[0-9]+)?)")

MarkerKind = Literal["face", "asr", "ocr", "vlm"]


@dataclass(frozen=True)
class VideoProbeInfo:
    duration_ms: int
    has_audio: bool
    width: int = 0
    height: int = 0
    fps: float = 0.0
    color_space: str = ""
    color_transfer: str = ""


_UNSUPPORTED_SWSCALE_COLORSPACES: frozenset[str] = frozenset(
    {
        "ycgco",
        "ycgco-re",
        "ycgco-ro",
        "ictcp",
        "ipt-c2",
        "smpte2085",
        "chroma-derived-nc",
        "chroma-derived-c",
    }
)
_UNSUPPORTED_SWSCALE_COLOR_TRANSFERS: frozenset[str] = frozenset(
    {"log", "log100", "log316", "log_sqrt", "smpte428", "smpte428-1"}
)
_SAFE_SETPARAMS_FILTER = "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709"


@dataclass(frozen=True)
class ExtractedKeyframe:
    path: Path
    timestamp_ms: int
    frame_index: int = 0


@dataclass(frozen=True)
class AsrSegment:
    start_ms: int
    end_ms: int
    text: str


@dataclass(frozen=True)
class AsrResult:
    text: str = ""
    segments: list[AsrSegment] = field(default_factory=list)


@runtime_checkable
class AsrBackend(Protocol):
    """Speech-to-text backend for 16kHz mono WAV tracks (e.g., faster-whisper / SenseVoice)."""

    provider_id: str
    model_id: str
    model_version: int

    def transcribe(self, audio_wav_path: Path) -> AsrResult: ...


@dataclass(frozen=True)
class VideoSegmentEmbedding:
    segment_index: int
    start_ms: int
    end_ms: int
    space_id: str
    embedding_blob: bytes
    dimension: int
    codec_id: str = CODEC_FLOAT32_LE
    format_version: int = EMBEDDING_FORMAT_VERSION
    model_version: int = 1
    sync_tier: str = "PC_HIGH"
    vector: list[float] | None = None

    def __post_init__(self) -> None:
        if self.segment_index < 0:
            raise ValueError(f"segment_index must be >= 0, got {self.segment_index}")
        if self.start_ms < 0 or self.end_ms < self.start_ms:
            raise ValueError(
                f"Invalid segment timestamps [{self.start_ms}, {self.end_ms}]"
            )
        if not self.space_id:
            raise ValueError("space_id must be non-empty")
        if not self.embedding_blob:
            raise ValueError("embedding_blob must be non-empty")

    def to_dict(
        self,
        *,
        codec_id: str | None = None,
        include_vector: bool = False,
    ) -> dict[str, Any]:
        target_codec = codec_id or self.codec_id
        if target_codec != self.codec_id and self.vector is not None:
            blob = encode_embedding(self.vector, codec_id=target_codec)
            effective_codec = target_codec
        else:
            blob = self.embedding_blob
            effective_codec = self.codec_id
        out: dict[str, Any] = {
            "segmentIndex": self.segment_index,
            "startMs": self.start_ms,
            "endMs": self.end_ms,
            "spaceId": self.space_id,
            "embeddingB64": base64.b64encode(blob).decode("ascii"),
            "dimension": self.dimension,
            "codecId": effective_codec,
            "formatVersion": self.format_version,
            "modelVersion": self.model_version,
            "syncTier": self.sync_tier,
        }
        if include_vector and self.vector is not None:
            out["vector"] = list(self.vector)
        return out


@dataclass(frozen=True)
class TimelineMarker:
    timestamp_ms: int
    kind: MarkerKind
    label: str
    face_key: str | None = None

    def __post_init__(self) -> None:
        if self.timestamp_ms < 0:
            raise ValueError(f"timestamp_ms must be >= 0, got {self.timestamp_ms}")
        if self.kind not in ("face", "asr", "ocr", "vlm"):
            raise ValueError(f"Invalid timeline marker kind: {self.kind!r}")

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "timestampMs": int(self.timestamp_ms),
            "kind": self.kind,
            "label": self.label,
        }
        if self.face_key is not None:
            out["faceKey"] = self.face_key
        return out


@dataclass(frozen=True)
class FeatureStoreEntry:
    plugin_id: str
    feature_type: str
    data_json: str
    schema_json: str
    model_version: int = 1

    def to_dict(self, file_path: str | None = None) -> dict[str, Any]:
        out: dict[str, Any] = {
            "pluginId": self.plugin_id,
            "featureType": self.feature_type,
            "dataJson": self.data_json,
            "schemaJson": self.schema_json,
            "modelVersion": self.model_version,
        }
        if file_path is not None:
            out["filePath"] = file_path
        return out


@dataclass(frozen=True)
class VideoAnalysisResult:
    cover_frame_bytes_grid: bytes
    cover_frame_bytes_preview: bytes
    faces: list[FaceDetection]
    segment_embeddings: list[VideoSegmentEmbedding]
    asr_text: str
    ocr_text: str
    vlm_summary: str
    timeline_markers: list[TimelineMarker]
    feature_store_entry: FeatureStoreEntry | None = None
    ai_labels: list[str] = field(default_factory=list)
    scene_type: str | None = None
    media_domain: str | None = None
    quality_score: float | None = None
    fts_text: str = ""
    has_audio: bool = False
    duration_ms: int = 0
    sampled_timestamps_ms: list[int] = field(default_factory=list)

    def __post_init__(self) -> None:
        if self.feature_store_entry is None:
            object.__setattr__(
                self,
                "feature_store_entry",
                build_timeline_markers_feature_entry(self.timeline_markers),
            )

    def to_feature_store_dict(self, file_path: str | None = None) -> dict[str, Any]:
        entry = self.feature_store_entry or build_timeline_markers_feature_entry(self.timeline_markers)
        return entry.to_dict(file_path=file_path)

    def to_dict(self) -> dict[str, Any]:
        entry = self.feature_store_entry or build_timeline_markers_feature_entry(self.timeline_markers)
        return {
            "faces": [f.to_dict() for f in self.faces],
            "segmentEmbeddings": [s.to_dict() for s in self.segment_embeddings],
            "asrText": self.asr_text,
            "ocrText": self.ocr_text,
            "vlmSummary": self.vlm_summary,
            "timelineMarkers": [m.to_dict() for m in self.timeline_markers],
            "featureStore": [entry.to_dict()],
            "aiLabels": list(self.ai_labels),
            "sceneType": self.scene_type,
            "mediaDomain": self.media_domain,
            "qualityScore": self.quality_score,
            "ftsText": self.fts_text,
            "hasAudio": self.has_audio,
            "durationMs": self.duration_ms,
        }


def build_timeline_markers_feature_entry(
    markers: Sequence[TimelineMarker],
    *,
    model_version: int = 1,
) -> FeatureStoreEntry:
    data_json = json.dumps([m.to_dict() for m in markers], ensure_ascii=False)
    return FeatureStoreEntry(
        plugin_id=TIMELINE_MARKERS_PLUGIN_ID,
        feature_type=TIMELINE_MARKERS_FEATURE_TYPE,
        data_json=data_json,
        schema_json=TIMELINE_MARKERS_SCHEMA_JSON,
        model_version=model_version,
    )


# ---------------------------------------------------------------------------
# FFprobe / FFmpeg Subprocess Helpers
# ---------------------------------------------------------------------------


def _parse_fps(rate_str: str | None) -> float:
    if not rate_str or "/" not in rate_str:
        try:
            return float(rate_str or 0.0)
        except ValueError:
            return 0.0
    num_s, den_s = rate_str.split("/", 1)
    try:
        num = float(num_s)
        den = float(den_s)
    except ValueError:
        return 0.0
    if den <= 0.0:
        return 0.0
    val = num / den
    return val if math.isfinite(val) else 0.0


_HWACCEL_CUDA_CACHE: dict[str, bool] = {}


def _subprocess_kwargs() -> dict[str, Any]:
    kwargs: dict[str, Any] = {"encoding": "utf-8", "errors": "replace"}
    creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    if creationflags:
        kwargs["creationflags"] = creationflags
    return kwargs


def _ffmpeg_supports_cuda_hwaccel(ffmpeg_bin: str = "ffmpeg") -> bool:
    cached = _HWACCEL_CUDA_CACHE.get(ffmpeg_bin)
    if cached is not None:
        return cached
    supported = False
    try:
        proc = subprocess.run(
            [ffmpeg_bin, "-hide_banner", "-hwaccels"],
            capture_output=True,
            timeout=5.0,
            check=False,
            **_subprocess_kwargs(),
        )
        if proc.returncode == 0:
            methods = {ln.strip().lower() for ln in (proc.stdout or "").splitlines() if ln.strip()}
            supported = "cuda" in methods
    except Exception:
        supported = False
    _HWACCEL_CUDA_CACHE[ffmpeg_bin] = supported
    return supported


def _resolve_ffmpeg_hwaccel_args(ffmpeg_bin: str, hwaccel: str) -> list[str]:
    mode = str(hwaccel or "auto").strip().lower()
    if mode == "none":
        return []
    if mode == "cuda" or (mode == "auto" and _ffmpeg_supports_cuda_hwaccel(ffmpeg_bin)):
        return ["-hwaccel", "cuda"]
    return []


def probe_video_ffprobe(
    video_path: Path,
    *,
    ffprobe_bin: str = "ffprobe",
    timeout_seconds: float = 30.0,
) -> VideoProbeInfo:
    """Inspect video streams and duration using `ffprobe`."""
    cmd = [
        ffprobe_bin,
        "-v",
        "error",
        "-print_format",
        "json",
        "-show_format",
        "-show_streams",
        str(video_path),
    ]
    proc = subprocess.run(
        cmd,
        capture_output=True,
        timeout=timeout_seconds,
        check=False,
        **_subprocess_kwargs(),
    )
    if proc.returncode != 0:
        err_tail = " ".join((proc.stderr or "").strip().splitlines()[-2:])[:240]
        raise RuntimeError(
            f"ffprobe failed with exit code {proc.returncode}"
            + (f": {err_tail}" if err_tail else "")
        )

    info = json.loads(proc.stdout or "{}")
    streams = info.get("streams") if isinstance(info, dict) else []
    if not isinstance(streams, list):
        streams = []
    fmt = info.get("format") if isinstance(info, dict) else {}
    if not isinstance(fmt, dict):
        fmt = {}

    has_audio = any(
        isinstance(s, dict) and s.get("codec_type") == "audio"
        for s in streams
    )
    video_stream = next(
        (s for s in streams if isinstance(s, dict) and s.get("codec_type") == "video"),
        None,
    )
    width = int(video_stream.get("width", 0)) if video_stream else 0
    height = int(video_stream.get("height", 0)) if video_stream else 0
    fps = (
        _parse_fps(str(video_stream.get("avg_frame_rate") or video_stream.get("r_frame_rate") or "0"))
        if video_stream
        else 0.0
    )
    color_space = (
        str(video_stream.get("color_space") or "").strip().lower()
        if video_stream
        else ""
    )
    color_transfer = (
        str(video_stream.get("color_transfer") or "").strip().lower()
        if video_stream
        else ""
    )

    dur_raw = fmt.get("duration") or (video_stream.get("duration") if video_stream else None)
    try:
        dur_sec = float(dur_raw) if dur_raw is not None else 0.0
    except (TypeError, ValueError):
        dur_sec = 0.0
    duration_ms = max(0, int(round(dur_sec * 1000.0))) if math.isfinite(dur_sec) else 0

    return VideoProbeInfo(
        duration_ms=duration_ms,
        has_audio=has_audio,
        width=width,
        height=height,
        fps=fps,
        color_space=color_space,
        color_transfer=color_transfer,
    )


def _is_valid_image_file(path: Path) -> bool:
    try:
        if not path.is_file() or path.stat().st_size <= 0:
            return False
        with Image.open(path) as img:
            img.load()
            w, h = img.size
            return w > 0 and h > 0
    except Exception:
        return False


def _filter_valid_keyframes(
    candidates: Sequence[ExtractedKeyframe],
) -> list[ExtractedKeyframe]:
    valid: list[ExtractedKeyframe] = []
    for kf in candidates:
        if _is_valid_image_file(kf.path):
            valid.append(kf)
    valid.sort(key=lambda item: (item.timestamp_ms, item.frame_index))
    return valid


def _parse_pts_ms_from_stderr(stderr_text: str) -> list[int]:
    pts_ms: list[int] = []
    for line in (stderr_text or "").splitlines():
        if "pts_time:" not in line:
            continue
        m = _PTS_TIME_RE.search(line)
        if m:
            pts_ms.append(max(0, int(round(float(m.group(1)) * 1000.0))))
    return pts_ms


def _stderr_tail(stderr: Any, *, max_len: int = 140) -> str:
    if isinstance(stderr, bytes):
        text = stderr.decode("utf-8", errors="replace")
    else:
        text = str(stderr or "")
    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
    if not lines:
        return ""
    tail = lines[-1]
    return tail if len(tail) <= max_len else tail[: max_len - 1] + "…"


def _run_ffmpeg_frame_select(
    video_path: Path,
    frames_dir: Path,
    vf_expr: str,
    *,
    ffmpeg_bin: str = "ffmpeg",
    max_frames: int = DEFAULT_MAX_KEYFRAMES,
    timeout_seconds: float = 120.0,
    pre_input_args: Sequence[str] = (),
    audio_wav_path: Path | None = None,
    diagnostics_out: list[str] | None = None,
) -> tuple[int, list[Path], list[int]]:
    frames_dir.mkdir(parents=True, exist_ok=True)
    out_pattern = frames_dir / "kf_%05d.jpg"
    if audio_wav_path is not None:
        audio_wav_path.parent.mkdir(parents=True, exist_ok=True)
    for sync_flag in ("-fps_mode", "-vsync"):
        cmd = [
            ffmpeg_bin,
            "-y",
            "-threads",
            "2",
            "-max_error_rate",
            "1.0",
            *pre_input_args,
            "-i",
            str(video_path),
            "-vf",
            vf_expr,
            sync_flag,
            "vfr",
            "-frames:v",
            str(max_frames),
            "-q:v",
            "4",
            "-an",
            str(out_pattern),
        ]
        if audio_wav_path is not None:
            cmd.extend(
                [
                    "-vn",
                    "-ac",
                    "1",
                    "-ar",
                    "16000",
                    "-f",
                    "wav",
                    str(audio_wav_path),
                ]
            )
        proc = subprocess.run(
            cmd,
            capture_output=True,
            timeout=timeout_seconds,
            check=False,
            **_subprocess_kwargs(),
        )
        stderr_txt = proc.stderr or ""
        if proc.returncode == 0 or "Unrecognized option" not in stderr_txt:
            files = sorted(frames_dir.glob("kf_*.jpg"))
            pts_ms = _parse_pts_ms_from_stderr(stderr_txt)
            if (
                proc.returncode != 0
                and not files
                and "setparams=" not in vf_expr
                and (
                    proc.returncode in (-129, 4294967167, -40, 4294967256)
                    or any(
                        marker in stderr_txt
                        for marker in (
                            "Impossible to convert between the formats",
                            "Color spaces:",
                            "Function not implemented",
                        )
                    )
                )
            ):
                return _run_ffmpeg_frame_select(
                    video_path,
                    frames_dir / "cs_fix",
                    f"{_SAFE_SETPARAMS_FILTER},{vf_expr}",
                    ffmpeg_bin=ffmpeg_bin,
                    max_frames=max_frames,
                    timeout_seconds=timeout_seconds,
                    pre_input_args=pre_input_args,
                    audio_wav_path=audio_wav_path,
                    diagnostics_out=diagnostics_out,
                )
            if diagnostics_out is not None and (proc.returncode != 0 or not files):
                tail = _stderr_tail(stderr_txt)
                diagnostics_out.append(f"rc={proc.returncode},files={len(files)}" + (f": {tail}" if tail else ""))
            return proc.returncode, files, pts_ms
    return 1, [], []


def _build_candidates_from_files(
    files: Sequence[Path],
    pts_ms: Sequence[int],
    *,
    safe_interval: float,
    duration_ms: int,
) -> list[ExtractedKeyframe]:
    out: list[ExtractedKeyframe] = []
    for idx, fpath in enumerate(files):
        fallback_ts = int(round(idx * safe_interval * 1000.0))
        if duration_ms > 0:
            fallback_ts = min(duration_ms, fallback_ts)
        ts_ms = pts_ms[idx] if idx < len(pts_ms) else fallback_ts
        out.append(ExtractedKeyframe(path=fpath, timestamp_ms=ts_ms, frame_index=idx))
    return _filter_valid_keyframes(out)


def extract_keyframes_ffmpeg(
    video_path: Path,
    frames_dir: Path,
    probe: VideoProbeInfo,
    *,
    ffmpeg_bin: str = "ffmpeg",
    scene_threshold: float = DEFAULT_SCENE_CHANGE_THRESHOLD,
    interval_seconds: float = DEFAULT_UNIFORM_INTERVAL_SECONDS,
    max_frames: int = DEFAULT_MAX_KEYFRAMES,
    timeout_seconds: float = 120.0,
    frame_mode: str = "adaptive",
    hwaccel: str = "none",
    audio_wav_path: Path | None = None,
    diagnostics_out: list[str] | None = None,
) -> list[ExtractedKeyframe]:
    """Extract timeline-covering keyframes via ffmpeg with hwaccel, I-frame skip, and fallbacks."""
    base_interval = max(0.2, float(interval_seconds))
    duration_sec = max(0.0, float(probe.duration_ms) / 1000.0)
    span_interval = (duration_sec / float(max(1, max_frames))) if duration_sec > 0.0 else base_interval
    safe_interval = max(base_interval, span_interval)
    hwaccel_args = _resolve_ffmpeg_hwaccel_args(ffmpeg_bin, hwaccel)

    mode = str(frame_mode or "adaptive").strip().lower()
    use_nokey = mode == "keyframes" or (mode == "adaptive" and probe.duration_ms >= 10_000)
    vf_prefix = (
        f"{_SAFE_SETPARAMS_FILTER},"
        if (
            (probe.color_space or "").strip().lower() in _UNSUPPORTED_SWSCALE_COLORSPACES
            or (probe.color_transfer or "").strip().lower() in _UNSUPPORTED_SWSCALE_COLOR_TRANSFERS
        )
        else ""
    )
    best_partial_valid: list[ExtractedKeyframe] = []

    def _remember_partial(files_cand: Sequence[Path], pts_cand: Sequence[int]) -> list[ExtractedKeyframe]:
        nonlocal best_partial_valid
        if not files_cand:
            return []
        valid = _build_candidates_from_files(
            files_cand,
            pts_cand,
            safe_interval=safe_interval,
            duration_ms=probe.duration_ms,
        )
        if len(valid) > len(best_partial_valid):
            best_partial_valid = valid
        return valid

    if use_nokey:
        key_dir = frames_dir / "keyframes"
        nokey_vf = f"{vf_prefix}scale='min(1280,iw)':-2,fps=1/{safe_interval:.4f},showinfo"
        pre_args = [*hwaccel_args, "-skip_frame:v", "nokey"]
        rc_k, files_k, pts_k = _run_ffmpeg_frame_select(
            video_path,
            key_dir,
            nokey_vf,
            ffmpeg_bin=ffmpeg_bin,
            max_frames=max_frames,
            timeout_seconds=timeout_seconds,
            pre_input_args=pre_args,
            audio_wav_path=audio_wav_path,
            diagnostics_out=diagnostics_out,
        )
        if (rc_k != 0 or not files_k) and hwaccel_args:
            _remember_partial(files_k, pts_k)
            rc_k, files_k, pts_k = _run_ffmpeg_frame_select(
                video_path,
                key_dir / "sw",
                nokey_vf,
                ffmpeg_bin=ffmpeg_bin,
                max_frames=max_frames,
                timeout_seconds=timeout_seconds,
                pre_input_args=["-skip_frame:v", "nokey"],
                audio_wav_path=audio_wav_path,
                diagnostics_out=diagnostics_out,
            )
        valid = _remember_partial(files_k, pts_k)
        if rc_k == 0 and valid:
            return valid

    if mode != "interval":
        select_expr = (
            f"{vf_prefix}scale='min(1280,iw)':-2,"
            f"select='gt(scene\\,{scene_threshold:.3f})+isnan(prev_selected_t)"
            f"+gte(t-prev_selected_t\\,{safe_interval:.3f})',showinfo"
        )
        primary_dir = frames_dir / "primary"
        rc, files, pts_ms = _run_ffmpeg_frame_select(
            video_path,
            primary_dir,
            select_expr,
            ffmpeg_bin=ffmpeg_bin,
            max_frames=max_frames,
            timeout_seconds=timeout_seconds,
            pre_input_args=hwaccel_args,
            audio_wav_path=audio_wav_path,
            diagnostics_out=diagnostics_out,
        )
        if (rc != 0 or not files) and hwaccel_args:
            _remember_partial(files, pts_ms)
            rc, files, pts_ms = _run_ffmpeg_frame_select(
                video_path,
                primary_dir / "sw",
                select_expr,
                ffmpeg_bin=ffmpeg_bin,
                max_frames=max_frames,
                timeout_seconds=timeout_seconds,
                pre_input_args=(),
                audio_wav_path=audio_wav_path,
                diagnostics_out=diagnostics_out,
            )
        valid = _remember_partial(files, pts_ms)
        if rc == 0 and valid:
            return valid

    # Uniform interval extraction (mode == "interval" or fallback)
    fallback_dir = frames_dir / "uniform"
    uniform_expr = f"{vf_prefix}scale='min(1280,iw)':-2,fps=1/{safe_interval:.4f},showinfo"
    rc2, files2, pts_ms2 = _run_ffmpeg_frame_select(
        video_path,
        fallback_dir,
        uniform_expr,
        ffmpeg_bin=ffmpeg_bin,
        max_frames=max_frames,
        timeout_seconds=timeout_seconds,
        pre_input_args=hwaccel_args,
        audio_wav_path=audio_wav_path,
        diagnostics_out=diagnostics_out,
    )
    if (rc2 != 0 or not files2) and hwaccel_args:
        _remember_partial(files2, pts_ms2)
        rc2, files2, pts_ms2 = _run_ffmpeg_frame_select(
            video_path,
            fallback_dir / "sw",
            uniform_expr,
            ffmpeg_bin=ffmpeg_bin,
            max_frames=max_frames,
            timeout_seconds=timeout_seconds,
            pre_input_args=(),
            audio_wav_path=audio_wav_path,
            diagnostics_out=diagnostics_out,
        )
    valid2 = _remember_partial(files2, pts_ms2)
    if rc2 == 0 and valid2:
        return valid2

    # If damaged audio caused non-zero exit after valid video frames were already extracted, keep them
    if audio_wav_path is not None and best_partial_valid:
        return best_partial_valid

    # Last-resort single-frame extraction at t=0 (and pure-video retry if audio stream failed)
    single_dir = frames_dir / "single"
    rc3, files3, pts_ms3 = _run_ffmpeg_frame_select(
        video_path,
        single_dir,
        f"{vf_prefix}showinfo",
        ffmpeg_bin=ffmpeg_bin,
        max_frames=1,
        timeout_seconds=timeout_seconds,
        audio_wav_path=audio_wav_path,
        diagnostics_out=diagnostics_out,
    )
    valid3 = _remember_partial(files3, pts_ms3)
    if rc3 == 0 and valid3:
        return valid3
    if (rc3 != 0 or not valid3) and audio_wav_path is not None:
        rc4, files4, pts_ms4 = _run_ffmpeg_frame_select(
            video_path,
            single_dir / "noaudio",
            f"{vf_prefix}showinfo",
            ffmpeg_bin=ffmpeg_bin,
            max_frames=1,
            timeout_seconds=timeout_seconds,
            audio_wav_path=None,
            diagnostics_out=diagnostics_out,
        )
        valid4 = _remember_partial(files4, pts_ms4)
        if rc4 == 0 and valid4:
            return valid4

    return best_partial_valid


def extract_audio_wav_ffmpeg(
    video_path: Path,
    wav_path: Path,
    *,
    ffmpeg_bin: str = "ffmpeg",
    timeout_seconds: float = 120.0,
) -> Path | None:
    """Extract 16kHz mono PCM WAV inside workspace; return None if extraction produces no audio."""
    wav_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        ffmpeg_bin,
        "-y",
        "-max_error_rate",
        "1.0",
        "-i",
        str(video_path),
        "-vn",
        "-ac",
        "1",
        "-ar",
        "16000",
        "-f",
        "wav",
        str(wav_path),
    ]
    proc = subprocess.run(
        cmd,
        capture_output=True,
        timeout=timeout_seconds,
        check=False,
        **_subprocess_kwargs(),
    )
    if proc.returncode != 0 or not wav_path.is_file() or wav_path.stat().st_size <= 44:
        return None
    return wav_path


# ---------------------------------------------------------------------------
# Sharpness, Best-Cover Selection & Intra-Video Face Deduplication
# ---------------------------------------------------------------------------


def compute_laplacian_sharpness(image_path: Path) -> float:
    """Compute Laplacian variance sharpness score using Pillow + numpy (zero cv2 dependency)."""
    with Image.open(image_path) as img:
        gray = img.convert("L")
        # Cap analysis resolution to keep sharpness computation fast on 4K frames
        w, h = gray.size
        if max(w, h) > 512:
            scale = 512.0 / float(max(w, h))
            gray = gray.resize((max(3, int(w * scale)), max(3, int(h * scale))), Image.Resampling.BILINEAR)
        arr = np.asarray(gray, dtype=np.float32)
    if arr.shape[0] < 3 or arr.shape[1] < 3:
        return 0.0
    center = arr[1:-1, 1:-1]
    lap = (
        4.0 * center
        - arr[:-2, 1:-1]
        - arr[2:, 1:-1]
        - arr[1:-1, :-2]
        - arr[1:-1, 2:]
    )
    var = float(np.var(lap))
    return var if math.isfinite(var) else 0.0


def _cosine_similarity(vec_a: Sequence[float], vec_b: Sequence[float]) -> float:
    a = np.asarray(vec_a, dtype=np.float64)
    b = np.asarray(vec_b, dtype=np.float64)
    if a.shape != b.shape or a.size == 0:
        return 0.0
    na = float(np.linalg.norm(a))
    nb = float(np.linalg.norm(b))
    if na <= 1e-12 or nb <= 1e-12:
        return 0.0
    sim = float(np.dot(a, b) / (na * nb))
    return max(-1.0, min(1.0, sim))


@dataclass
class _FaceOccurrence:
    detection: FaceDetection
    timestamp_ms: int
    frame_index: int
    sharpness: float


def deduplicate_video_faces(
    occurrences: Sequence[_FaceOccurrence],
    *,
    cosine_threshold: float = DEFAULT_FACE_DEDUP_COSINE,
    media_key: str | None = None,
) -> list[tuple[FaceDetection, int]]:
    """Cluster/deduplicate intra-video face occurrences with cosine >= threshold.

    Returns list of `(representative_face, first_seen_timestamp_ms)`.
    """
    if not occurrences:
        return []

    clusters: list[list[_FaceOccurrence]] = []
    for occ in occurrences:
        placed = False
        for cluster in clusters:
            rep = cluster[0]
            if _cosine_similarity(occ.detection.embedding, rep.detection.embedding) >= cosine_threshold:
                cluster.append(occ)
                placed = True
                break
        if not placed:
            clusters.append([occ])

    deduped: list[tuple[FaceDetection, int]] = []
    for cluster in clusters:
        first_ts = min(item.timestamp_ms for item in cluster)
        # Prefer largest, highest-confidence, sharpest occurrence as representative
        best = max(
            cluster,
            key=lambda item: (
                item.detection.confidence,
                (item.detection.box_right - item.detection.box_left)
                * (item.detection.box_bottom - item.detection.box_top),
                item.sharpness,
                -item.timestamp_ms,
            ),
        )
        det = best.detection.with_media_key(media_key) if media_key else best.detection
        deduped.append((det, first_ts))

    deduped.sort(key=lambda pair: pair[1])
    return deduped


def select_best_cover_frame(
    keyframes: Sequence[ExtractedKeyframe],
    sharpness_by_idx: Sequence[float],
    faces_by_idx: Sequence[Sequence[FaceDetection]],
    quality_scores_by_idx: Sequence[float | None] | None = None,
) -> ExtractedKeyframe:
    """Pick the best video cover frame combining sharpness, face/subject presence, and quality."""
    if not keyframes:
        raise ValueError("Cannot select cover frame from empty keyframe list")

    max_sharp = max((s for s in sharpness_by_idx), default=1.0)
    norm_denom = max(max_sharp, 1e-6)

    best_idx = 0
    best_score = -1.0
    for idx in range(len(keyframes)):
        sharp_norm = sharpness_by_idx[idx] / norm_denom
        dets = faces_by_idx[idx]
        if dets:
            face_area = max(
                (d.box_right - d.box_left) * (d.box_bottom - d.box_top)
                for d in dets
            )
            face_conf = max(d.confidence for d in dets)
            subject_bonus = 0.5 + 0.5 * min(1.0, face_area * 4.0) * max(0.0, min(1.0, face_conf))
        else:
            subject_bonus = 0.0
        q_bonus = 0.0
        if quality_scores_by_idx is not None and quality_scores_by_idx[idx] is not None:
            q_bonus = 0.25 * float(quality_scores_by_idx[idx] or 0.0)
        score = sharp_norm + subject_bonus + q_bonus
        if score > best_score:
            best_score = score
            best_idx = idx

    return keyframes[best_idx]


# ---------------------------------------------------------------------------
# Main Video Pipeline Entrypoint
# ---------------------------------------------------------------------------


def _truncate_marker_label(text: str, *, max_len: int = 80) -> str:
    collapsed = " ".join(text.strip().split())
    if len(collapsed) <= max_len:
        return collapsed
    return collapsed[: max_len - 1].rstrip() + "…"


@dataclass
class PreparedVideoInputs:
    """Decoded video probe metadata, keyframes, sharpness, and optional WAV / pre-run ASR inside work_dir."""

    src_video: Path
    work_dir: Path
    probe: VideoProbeInfo
    keyframes: list[ExtractedKeyframe]
    sharpness_scores: list[float]
    wav_path: Path | None = None
    asr_result: AsrResult | None = None

    def cleanup(self) -> None:
        shutil.rmtree(self.work_dir, ignore_errors=True)


def prepare_video_inputs(
    video_path: Path | str,
    workspace: Path | str,
    *,
    tuning: ScanTuningConfig | None = None,
    scene_threshold: float = DEFAULT_SCENE_CHANGE_THRESHOLD,
    interval_seconds: float = DEFAULT_UNIFORM_INTERVAL_SECONDS,
    max_keyframes: int = DEFAULT_MAX_KEYFRAMES,
    timeout_seconds: float | None = None,
    need_audio: bool = True,
    asr_backend: AsrBackend | None = None,
    probe_fn: Callable[[Path], VideoProbeInfo] | None = None,
    extract_keyframes_fn: Callable[[Path, Path, VideoProbeInfo], list[ExtractedKeyframe]] | None = None,
    extract_audio_fn: Callable[[Path, Path], Path | None] | None = None,
) -> PreparedVideoInputs:
    """CPU/ffmpeg stage: probe, extract keyframes & audio in single pass, score sharpness, and optional CPU ASR."""
    src_video = Path(video_path)
    if not src_video.is_file():
        raise FileNotFoundError(f"Video file does not exist: {src_video}")

    ws_root = Path(workspace)
    ws_root.mkdir(parents=True, exist_ok=True)
    work_dir = ws_root / f"vp_{uuid.uuid4().hex[:12]}"
    work_dir.mkdir(parents=True, exist_ok=True)

    prober = probe_fn
    effective_max = tuning.video_max_frames if tuning is not None and max_keyframes == DEFAULT_MAX_KEYFRAMES else max_keyframes
    frame_mode = tuning.video_frame_mode if tuning is not None else "adaptive"
    hwaccel = tuning.video_hwaccel if tuning is not None else "auto"
    eff_scene_threshold = (
        tuning.video_scene_threshold
        if tuning is not None and scene_threshold == DEFAULT_SCENE_CHANGE_THRESHOLD
        else scene_threshold
    )
    eff_interval = (
        tuning.video_interval_seconds
        if tuning is not None and interval_seconds == DEFAULT_UNIFORM_INTERVAL_SECONDS
        else interval_seconds
    )
    eff_timeout = float(
        timeout_seconds
        if timeout_seconds is not None
        else (tuning.video_timeout_seconds if tuning is not None else 120.0)
    )

    try:
        probe = (
            prober(src_video)
            if prober is not None
            else probe_video_ffprobe(src_video, timeout_seconds=min(eff_timeout, 60.0))
        )
        frames_dir = work_dir / "frames"
        wav_target = work_dir / "audio_16k_mono.wav"
        single_pass_wav = wav_target if (need_audio and probe.has_audio and extract_audio_fn is None) else None
        diag_notes: list[str] = []

        if extract_keyframes_fn is not None:
            raw_keyframes = extract_keyframes_fn(src_video, frames_dir, probe)
            keyframes = _filter_valid_keyframes(raw_keyframes)
        else:
            keyframes = extract_keyframes_ffmpeg(
                src_video,
                frames_dir,
                probe,
                scene_threshold=eff_scene_threshold,
                interval_seconds=eff_interval,
                max_frames=effective_max,
                timeout_seconds=eff_timeout,
                frame_mode=frame_mode,
                hwaccel=hwaccel,
                audio_wav_path=single_pass_wav,
                diagnostics_out=diag_notes,
            )

        if not keyframes:
            detail = "; ".join(diag_notes[-2:]) if diag_notes else "0 frames extracted"
            raise RuntimeError(f"No valid video keyframes could be extracted ({detail})")

        wav_path: Path | None = None
        if need_audio and probe.has_audio:
            if extract_audio_fn is not None:
                wav_path = extract_audio_fn(src_video, wav_target)
            elif wav_target.is_file() and wav_target.stat().st_size > 44:
                wav_path = wav_target
            else:
                wav_path = extract_audio_wav_ffmpeg(src_video, wav_target, timeout_seconds=eff_timeout)

        sharpness_scores = [compute_laplacian_sharpness(kf.path) for kf in keyframes]
        asr_result: AsrResult | None = None
        if wav_path is not None and asr_backend is not None:
            if wav_path.is_file() and wav_path.stat().st_size > 0:
                asr_result = asr_backend.transcribe(wav_path)
            else:
                asr_result = AsrResult()
            wav_path.unlink(missing_ok=True)
            wav_path = None

        return PreparedVideoInputs(
            src_video=src_video,
            work_dir=work_dir,
            probe=probe,
            keyframes=keyframes,
            sharpness_scores=sharpness_scores,
            wav_path=wav_path,
            asr_result=asr_result,
        )
    except BaseException:
        shutil.rmtree(work_dir, ignore_errors=True)
        raise


def _select_ocr_frame_indices(
    keyframes: Sequence[ExtractedKeyframe],
    best_cover: ExtractedKeyframe,
    ocr_mode: str,
) -> list[int]:
    mode = str(ocr_mode or "sampled").strip().lower()
    if mode == "off" or not keyframes:
        return []
    if mode == "all" or len(keyframes) <= 4:
        return list(range(len(keyframes)))
    cover_idx = 0
    for idx, kf in enumerate(keyframes):
        if kf.path == best_cover.path:
            cover_idx = idx
            break
    n = len(keyframes)
    step = max(1, n // 4)
    sampled = sorted({0, cover_idx, *range(0, n, step), n - 1})
    return sampled[:4]


def _load_keyframes_rgb_cache(keyframes: Sequence[ExtractedKeyframe]) -> dict[Path, Image.Image]:
    """Decode each keyframe JPEG once into an RGB PIL image for reuse across all ONNX stages."""
    from localalbum_scanner.onnx_backends import _open_rgb_image

    unique_paths: list[Path] = []
    seen: set[Path] = set()
    for kf in keyframes:
        if kf.path not in seen:
            seen.add(kf.path)
            unique_paths.append(kf.path)
    if not unique_paths:
        return {}

    def _decode_one(p: Path) -> tuple[Path, Image.Image | None]:
        try:
            return p, _open_rgb_image(p, rgb_cache={})
        except Exception:
            return p, None

    if len(unique_paths) > 2:
        with ThreadPoolExecutor(max_workers=min(4, len(unique_paths))) as pool:
            pairs = list(pool.map(_decode_one, unique_paths))
    else:
        pairs = [_decode_one(p) for p in unique_paths]
    return {p: img for p, img in pairs if img is not None}


def analyze_prepared_videos_batch(
    prepared_items: Sequence[PreparedVideoInputs],
    backends: PipelineBackends,
    *,
    media_keys: Sequence[str | None] | None = None,
    batch_config: BatchConfig | None = None,
    tuning: ScanTuningConfig | None = None,
    asr_backend: AsrBackend | None = None,
    face_dedup_cosine: float = DEFAULT_FACE_DEDUP_COSINE,
    embedding_codec: str | None = None,
    ocr_mode_default: str = "sampled",
    cleanup_on_error: bool = True,
) -> list[VideoAnalysisResult]:
    """GPU/ONNX micro-batch analysis over prepared videos using a shared decoded keyframe RGB cache."""
    from localalbum_scanner.onnx_backends import shared_batch_rgb_cache

    items = list(prepared_items)
    if not items:
        return []
    mkeys = [None] * len(items) if media_keys is None else list(media_keys)
    if len(mkeys) != len(items):
        raise ValueError("media_keys length must match prepared_items length")

    cfg = batch_config or BatchConfig.for_device("cpu")
    effective_asr = asr_backend or backends.asr
    target_codec = embedding_codec or (tuning.embedding_codec if tuning is not None else None)
    ocr_mode = tuning.video_ocr_mode if tuning is not None else ocr_mode_default
    eff_face_dedup = (
        tuning.face_dedup_cosine
        if tuning is not None and face_dedup_cosine == DEFAULT_FACE_DEDUP_COSINE
        else face_dedup_cosine
    )
    generate_thumbs = True if tuning is None else bool(tuning.generate_thumbnails)
    grid_q = int(tuning.thumb_grid_quality) if tuning is not None else 82
    preview_q = int(tuning.thumb_preview_quality) if tuning is not None else 85
    vis_batch = max(1, min(int(cfg.batch_size), 12))

    all_keyframes: list[ExtractedKeyframe] = []
    flat_paths: list[Path] = []
    vid_ranges: list[tuple[int, int]] = []
    for prep in items:
        start = len(flat_paths)
        kfs = prep.keyframes
        all_keyframes.extend(kfs)
        flat_paths.extend(kf.path for kf in kfs)
        vid_ranges.append((start, len(kfs)))

    rgb_cache = _load_keyframes_rgb_cache(all_keyframes)
    succeeded = False
    try:
        with shared_batch_rgb_cache(rgb_cache):
            # 1. Batched multi-frame face detection across micro-batch + per-video cosine dedup
            flat_faces: list[list[FaceDetection]] = [[] for _ in flat_paths]
            if backends.face is not None and flat_paths:
                for start in range(0, len(flat_paths), vis_batch):
                    chunk_paths = flat_paths[start : start + vis_batch]
                    chunk_faces = backends.face.detect_faces(chunk_paths)
                    for offset, dets in enumerate(chunk_faces):
                        flat_faces[start + offset] = list(dets)

            per_vid_faces_per_frame: list[list[list[FaceDetection]]] = []
            per_vid_deduped_with_ts: list[list[tuple[FaceDetection, int]]] = []
            for v_idx, prep in enumerate(items):
                s_idx, count = vid_ranges[v_idx]
                faces_pf = flat_faces[s_idx : s_idx + count]
                per_vid_faces_per_frame.append(faces_pf)
                occ: list[_FaceOccurrence] = []
                for kf_idx, dets in enumerate(faces_pf):
                    ts = prep.keyframes[kf_idx].timestamp_ms
                    sharp = prep.sharpness_scores[kf_idx]
                    for det in dets:
                        occ.append(
                            _FaceOccurrence(
                                detection=det,
                                timestamp_ms=ts,
                                frame_index=kf_idx,
                                sharpness=sharp,
                            )
                        )
                per_vid_deduped_with_ts.append(
                    deduplicate_video_faces(
                        occ,
                        cosine_threshold=eff_face_dedup,
                        media_key=mkeys[v_idx],
                    )
                )

            # 2. Batched quality scoring + best cover selection -> grid & preview WebP
            flat_qualities: list[float | None] = [None] * len(flat_paths)
            if backends.quality is not None and flat_paths:
                for start in range(0, len(flat_paths), vis_batch):
                    chunk_paths = flat_paths[start : start + vis_batch]
                    chunk_q = backends.quality.score_quality(chunk_paths)
                    for offset, qres in enumerate(chunk_q):
                        flat_qualities[start + offset] = float(qres.score)

            best_covers: list[ExtractedKeyframe] = []
            cover_grids: list[bytes] = []
            cover_previews: list[bytes] = []
            overall_qualities: list[float | None] = []
            for v_idx, prep in enumerate(items):
                s_idx, count = vid_ranges[v_idx]
                q_scores = flat_qualities[s_idx : s_idx + count]
                best_cover = select_best_cover_frame(
                    prep.keyframes,
                    prep.sharpness_scores,
                    per_vid_faces_per_frame[v_idx],
                    q_scores,
                )
                best_covers.append(best_cover)
                if generate_thumbs:
                    cached_cover = rgb_cache.get(best_cover.path)
                    if cached_cover is not None:
                        cover_grids.append(encode_webp_grid(cached_cover, quality=grid_q))
                        cover_previews.append(encode_webp_preview(cached_cover, quality=preview_q))
                    else:
                        with Image.open(best_cover.path) as cover_img:
                            cover_grids.append(encode_webp_grid(cover_img, quality=grid_q))
                            cover_previews.append(encode_webp_preview(cover_img, quality=preview_q))
                else:
                    cover_grids.append(b"")
                    cover_previews.append(b"")
                valid_q = [q for q in q_scores if q is not None]
                overall_qualities.append(float(max(valid_q)) if valid_q else None)

            # 3. Batched scene classification on selected covers (eliminates batch=1 stalls)
            cover_scene_results: list[SceneResult | None] = [None] * len(items)
            if backends.scene is not None:
                cover_paths = [bc.path for bc in best_covers]
                for start in range(0, len(cover_paths), vis_batch):
                    chunk_paths = cover_paths[start : start + vis_batch]
                    scene_list = backends.scene.classify_scenes(chunk_paths)
                    for offset, sr in enumerate(scene_list):
                        cover_scene_results[start + offset] = sr

            # 4. Batched segmented semantic embeddings across all keyframes
            per_vid_segments: list[list[VideoSegmentEmbedding]] = [[] for _ in items]
            if backends.semantic is not None and flat_paths:
                space = get_semantic_space(backends.semantic)
                effective_codec = target_codec or space.codec_id
                sem_results: list[SemanticResult] = []
                for start in range(0, len(flat_paths), vis_batch):
                    chunk_paths = flat_paths[start : start + vis_batch]
                    raw_sem = backends.semantic.embed_images(chunk_paths)
                    for item in raw_sem:
                        if isinstance(item, SemanticResult):
                            sem_results.append(item)
                        else:
                            sem_results.append(
                                SemanticResult(
                                    vector=list(item),
                                    space_id=space.space_id,
                                    codec_id=effective_codec,
                                    format_version=space.format_version,
                                    model_version=space.model_version,
                                )
                            )
                for v_idx, prep in enumerate(items):
                    s_idx, count = vid_ranges[v_idx]
                    kfs = prep.keyframes
                    vid_sems = sem_results[s_idx : s_idx + count]
                    segs_out: list[VideoSegmentEmbedding] = []
                    for kf_idx, (kf, sem_res) in enumerate(zip(kfs, vid_sems, strict=True)):
                        start_ms = max(0, int(kf.timestamp_ms))
                        if kf_idx + 1 < len(kfs):
                            end_ms = max(start_ms, int(kfs[kf_idx + 1].timestamp_ms))
                        else:
                            end_ms = max(start_ms, int(prep.probe.duration_ms))
                        if effective_codec != sem_res.codec_id or sem_res.embedding_blob is None:
                            blob = encode_embedding(sem_res.vector, codec_id=effective_codec)
                        else:
                            blob = sem_res.embedding_blob
                        segs_out.append(
                            VideoSegmentEmbedding(
                                segment_index=kf_idx,
                                start_ms=start_ms,
                                end_ms=end_ms,
                                space_id=sem_res.space_id or space.space_id,
                                embedding_blob=blob,
                                dimension=sem_res.dimension,
                                codec_id=effective_codec,
                                format_version=sem_res.format_version,
                                model_version=space.model_version,
                                sync_tier="PC_HIGH",
                                vector=None,
                            )
                        )
                    per_vid_segments[v_idx] = segs_out

            # 5. ASR: reuse background-prepared result when available, else run fallback
            per_vid_asr_text: list[str] = [""] * len(items)
            per_vid_asr_markers: list[list[TimelineMarker]] = [[] for _ in items]
            for v_idx, prep in enumerate(items):
                asr_res: AsrResult | None = prep.asr_result
                if asr_res is None and prep.wav_path is not None and effective_asr is not None:
                    wav_path = prep.wav_path
                    if wav_path.is_file() and wav_path.stat().st_size > 0:
                        asr_res = effective_asr.transcribe(wav_path)
                if asr_res is not None:
                    asr_text = (asr_res.text or "").strip()
                    if not asr_text and asr_res.segments:
                        asr_text = " ".join(s.text.strip() for s in asr_res.segments if s.text.strip())
                    markers: list[TimelineMarker] = []
                    for seg in asr_res.segments:
                        seg_txt = seg.text.strip()
                        if seg_txt:
                            markers.append(
                                TimelineMarker(
                                    timestamp_ms=max(0, int(seg.start_ms)),
                                    kind="asr",
                                    label=_truncate_marker_label(seg_txt),
                                )
                            )
                    if asr_text and not markers:
                        markers.append(
                            TimelineMarker(
                                timestamp_ms=0,
                                kind="asr",
                                label=_truncate_marker_label(asr_text),
                            )
                        )
                    per_vid_asr_text[v_idx] = asr_text
                    per_vid_asr_markers[v_idx] = markers

            # 6. Batched keyframe OCR across all videos in the micro-batch
            per_vid_ocr_lines: list[list[str]] = [[] for _ in items]
            per_vid_seen_ocr: list[set[str]] = [set() for _ in items]
            per_vid_ocr_markers: list[list[TimelineMarker]] = [[] for _ in items]
            if backends.ocr is not None and ocr_mode != "off":
                ocr_jobs: list[tuple[int, int, Path]] = []
                for v_idx, prep in enumerate(items):
                    for kf_idx in _select_ocr_frame_indices(prep.keyframes, best_covers[v_idx], ocr_mode):
                        ocr_jobs.append((v_idx, kf_idx, prep.keyframes[kf_idx].path))
                ocr_bs = max(1, min(int(cfg.ocr_batch_size), 8))
                for start in range(0, len(ocr_jobs), ocr_bs):
                    chunk_jobs = ocr_jobs[start : start + ocr_bs]
                    chunk_ocr = backends.ocr.recognize_text([job[2] for job in chunk_jobs])
                    for (v_idx, kf_idx, _p), ores in zip(chunk_jobs, chunk_ocr, strict=True):
                        txt = (ores.text or "").strip()
                        if not txt:
                            continue
                        normalized = " ".join(txt.split())
                        if normalized not in per_vid_seen_ocr[v_idx]:
                            per_vid_seen_ocr[v_idx].add(normalized)
                            per_vid_ocr_lines[v_idx].append(normalized)
                            per_vid_ocr_markers[v_idx].append(
                                TimelineMarker(
                                    timestamp_ms=max(0, int(items[v_idx].keyframes[kf_idx].timestamp_ms)),
                                    kind="ocr",
                                    label=_truncate_marker_label(normalized),
                                )
                            )

            # 7. Assemble final per-video results (including optional VLM)
            results: list[VideoAnalysisResult] = []
            for v_idx, prep in enumerate(items):
                scene_type: str | None = None
                media_domain: str | None = None
                ai_labels_acc: list[str] = []
                seen_labels: set[str] = set()

                def _add_label(lbl: str) -> None:
                    cleaned = lbl.strip()
                    if cleaned and cleaned not in seen_labels:
                        seen_labels.add(cleaned)
                        ai_labels_acc.append(cleaned)

                sr = cover_scene_results[v_idx]
                if sr is not None:
                    scene_type = sr.scene_type
                    media_domain = sr.media_domain
                    for lbl in sr.labels:
                        _add_label(lbl)

                vlm_summaries: list[str] = []
                seen_vlm: set[str] = set()
                vlm_markers: list[TimelineMarker] = []
                if backends.vlm is not None:
                    frame_paths = [kf.path for kf in prep.keyframes]
                    vlm_results: list[VlmCaptionResult] = backends.vlm.caption_images(frame_paths)
                    for kf, vres in zip(prep.keyframes, vlm_results, strict=True):
                        for lbl in vres.ai_labels:
                            _add_label(lbl)
                        if scene_type is None and vres.scene_type:
                            scene_type = vres.scene_type
                        if media_domain is None and vres.media_domain:
                            media_domain = vres.media_domain
                        summary = (vres.vlm_summary or "").strip()
                        if summary:
                            norm_sum = " ".join(summary.split())
                            if norm_sum not in seen_vlm:
                                seen_vlm.add(norm_sum)
                                vlm_summaries.append(norm_sum)
                                vlm_markers.append(
                                    TimelineMarker(
                                        timestamp_ms=max(0, int(kf.timestamp_ms)),
                                        kind="vlm",
                                        label=_truncate_marker_label(norm_sum),
                                    )
                                )
                vlm_summary = " ".join(vlm_summaries)
                ocr_text = "\n".join(per_vid_ocr_lines[v_idx])
                asr_text = per_vid_asr_text[v_idx]

                deduped_pairs = per_vid_deduped_with_ts[v_idx]
                face_markers = [
                    TimelineMarker(
                        timestamp_ms=max(0, int(first_ts)),
                        kind="face",
                        label=f"face #{idx}",
                        face_key=det.face_key,
                    )
                    for idx, (det, first_ts) in enumerate(deduped_pairs, start=1)
                ]
                all_markers = (
                    face_markers
                    + per_vid_asr_markers[v_idx]
                    + per_vid_ocr_markers[v_idx]
                    + vlm_markers
                )
                all_markers.sort(key=lambda m: (m.timestamp_ms, m.kind, m.label))

                fts_text = build_media_fts_text(
                    ocr_text=ocr_text,
                    asr_text=asr_text,
                    vlm_summary=vlm_summary,
                    ai_labels=ai_labels_acc,
                    scene_type=scene_type,
                    media_domain=media_domain,
                )
                results.append(
                    VideoAnalysisResult(
                        cover_frame_bytes_grid=cover_grids[v_idx],
                        cover_frame_bytes_preview=cover_previews[v_idx],
                        faces=[pair[0] for pair in deduped_pairs],
                        segment_embeddings=per_vid_segments[v_idx],
                        asr_text=asr_text,
                        ocr_text=ocr_text,
                        vlm_summary=vlm_summary,
                        timeline_markers=all_markers,
                        feature_store_entry=build_timeline_markers_feature_entry(all_markers),
                        ai_labels=ai_labels_acc,
                        scene_type=scene_type,
                        media_domain=media_domain,
                        quality_score=overall_qualities[v_idx],
                        fts_text=fts_text,
                        has_audio=prep.probe.has_audio,
                        duration_ms=prep.probe.duration_ms,
                        sampled_timestamps_ms=[kf.timestamp_ms for kf in prep.keyframes],
                    )
                )
        succeeded = True
        return results
    finally:
        rgb_cache.clear()
        if succeeded or cleanup_on_error:
            for prep in items:
                prep.cleanup()


def analyze_prepared_video(
    prepared: PreparedVideoInputs,
    backends: PipelineBackends,
    *,
    media_key: str | None = None,
    batch_config: BatchConfig | None = None,
    tuning: ScanTuningConfig | None = None,
    asr_backend: AsrBackend | None = None,
    face_dedup_cosine: float = DEFAULT_FACE_DEDUP_COSINE,
    embedding_codec: str | None = None,
) -> VideoAnalysisResult:
    """GPU/ONNX analysis stage over already-prepared keyframes and WAV audio; cleans up work_dir."""
    return analyze_prepared_videos_batch(
        [prepared],
        backends,
        media_keys=[media_key],
        batch_config=batch_config,
        tuning=tuning,
        asr_backend=asr_backend,
        face_dedup_cosine=face_dedup_cosine,
        embedding_codec=embedding_codec,
        ocr_mode_default="all",
        cleanup_on_error=True,
    )[0]


def process_video(
    video_path: Path | str,
    workspace: Path | str,
    backends: PipelineBackends,
    *,
    media_key: str | None = None,
    batch_config: BatchConfig | None = None,
    tuning: ScanTuningConfig | None = None,
    asr_backend: AsrBackend | None = None,
    face_dedup_cosine: float = DEFAULT_FACE_DEDUP_COSINE,
    scene_threshold: float = DEFAULT_SCENE_CHANGE_THRESHOLD,
    interval_seconds: float = DEFAULT_UNIFORM_INTERVAL_SECONDS,
    max_keyframes: int = DEFAULT_MAX_KEYFRAMES,
    embedding_codec: str | None = None,
    probe_fn: Callable[[Path], VideoProbeInfo] | None = None,
    extract_keyframes_fn: Callable[[Path, Path, VideoProbeInfo], list[ExtractedKeyframe]] | None = None,
    extract_audio_fn: Callable[[Path, Path], Path | None] | None = None,
) -> VideoAnalysisResult:
    """Run full video deep AI pipeline inside `workspace` and clean up intermediate files."""
    effective_asr = asr_backend or backends.asr
    prepared = prepare_video_inputs(
        video_path,
        workspace,
        tuning=tuning,
        scene_threshold=scene_threshold,
        interval_seconds=interval_seconds,
        max_keyframes=max_keyframes,
        need_audio=effective_asr is not None,
        probe_fn=probe_fn,
        extract_keyframes_fn=extract_keyframes_fn,
        extract_audio_fn=extract_audio_fn,
    )
    return analyze_prepared_video(
        prepared,
        backends,
        media_key=media_key,
        batch_config=batch_config,
        tuning=tuning,
        asr_backend=asr_backend,
        face_dedup_cosine=face_dedup_cosine,
        embedding_codec=embedding_codec,
    )
