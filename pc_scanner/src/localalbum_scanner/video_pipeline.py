"""Video deep AI pipeline: ffmpeg keyframes, intra-video face dedup, segmented embeddings, ASR/OCR/VLM, and timeline markers."""

from __future__ import annotations

import base64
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

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "segmentIndex": self.segment_index,
            "startMs": self.start_ms,
            "endMs": self.end_ms,
            "spaceId": self.space_id,
            "embeddingB64": base64.b64encode(self.embedding_blob).decode("ascii"),
            "dimension": self.dimension,
            "codecId": self.codec_id,
            "formatVersion": self.format_version,
            "modelVersion": self.model_version,
            "syncTier": self.sync_tier,
        }
        if self.vector is not None:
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
        "quiet",
        "-print_format",
        "json",
        "-show_format",
        "-show_streams",
        str(video_path),
    ]
    proc = subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        timeout=timeout_seconds,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"ffprobe failed with exit code {proc.returncode}")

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


def _run_ffmpeg_frame_select(
    video_path: Path,
    frames_dir: Path,
    vf_expr: str,
    *,
    ffmpeg_bin: str = "ffmpeg",
    max_frames: int = DEFAULT_MAX_KEYFRAMES,
    timeout_seconds: float = 120.0,
) -> tuple[int, list[Path], list[int]]:
    frames_dir.mkdir(parents=True, exist_ok=True)
    out_pattern = frames_dir / "kf_%05d.jpg"
    for sync_flag in ("-fps_mode", "-vsync"):
        cmd = [
            ffmpeg_bin,
            "-y",
            "-i",
            str(video_path),
            "-vf",
            vf_expr,
            sync_flag,
            "vfr",
            "-frames:v",
            str(max_frames),
            "-q:v",
            "2",
            str(out_pattern),
        ]
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            timeout=timeout_seconds,
            check=False,
        )
        if proc.returncode == 0 or "Unrecognized option" not in (proc.stderr or ""):
            files = sorted(frames_dir.glob("kf_*.jpg"))
            pts_ms: list[int] = []
            for line in (proc.stderr or "").splitlines():
                if "pts_time:" not in line:
                    continue
                m = _PTS_TIME_RE.search(line)
                if m:
                    pts_ms.append(max(0, int(round(float(m.group(1)) * 1000.0))))
            return proc.returncode, files, pts_ms
    return 1, [], []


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
) -> list[ExtractedKeyframe]:
    """Extract shot-change + uniform interval keyframes via ffmpeg, with uniform fallback."""
    safe_interval = max(0.2, float(interval_seconds))
    select_expr = (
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
    )

    candidates: list[ExtractedKeyframe] = []
    if rc == 0 and files:
        for idx, fpath in enumerate(files):
            ts_ms = pts_ms[idx] if idx < len(pts_ms) else int(round(idx * safe_interval * 1000.0))
            candidates.append(ExtractedKeyframe(path=fpath, timestamp_ms=ts_ms, frame_index=idx))
        valid = _filter_valid_keyframes(candidates)
        if valid:
            return valid

    # Uniform interval fallback when shot-change pass fails or yields no valid frames
    fallback_dir = frames_dir / "uniform"
    uniform_expr = f"fps=1/{safe_interval:.4f},showinfo"
    rc2, files2, pts_ms2 = _run_ffmpeg_frame_select(
        video_path,
        fallback_dir,
        uniform_expr,
        ffmpeg_bin=ffmpeg_bin,
        max_frames=max_frames,
        timeout_seconds=timeout_seconds,
    )
    if rc2 != 0 or not files2:
        # Last-resort single-frame extraction at t=0
        single_dir = frames_dir / "single"
        rc3, files3, pts_ms3 = _run_ffmpeg_frame_select(
            video_path,
            single_dir,
            "showinfo",
            ffmpeg_bin=ffmpeg_bin,
            max_frames=1,
            timeout_seconds=timeout_seconds,
        )
        files2 = files3 if rc3 == 0 else []
        pts_ms2 = pts_ms3

    fallback_candidates: list[ExtractedKeyframe] = []
    for idx, fpath in enumerate(files2):
        ts_ms = (
            pts_ms2[idx]
            if idx < len(pts_ms2)
            else min(probe.duration_ms, int(round(idx * safe_interval * 1000.0)))
        )
        fallback_candidates.append(ExtractedKeyframe(path=fpath, timestamp_ms=ts_ms, frame_index=idx))
    return _filter_valid_keyframes(fallback_candidates)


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
        text=True,
        timeout=timeout_seconds,
        check=False,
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


def process_video(
    video_path: Path | str,
    workspace: Path | str,
    backends: PipelineBackends,
    *,
    media_key: str | None = None,
    batch_config: BatchConfig | None = None,
    asr_backend: AsrBackend | None = None,
    face_dedup_cosine: float = DEFAULT_FACE_DEDUP_COSINE,
    scene_threshold: float = DEFAULT_SCENE_CHANGE_THRESHOLD,
    interval_seconds: float = DEFAULT_UNIFORM_INTERVAL_SECONDS,
    max_keyframes: int = DEFAULT_MAX_KEYFRAMES,
    probe_fn: Callable[[Path], VideoProbeInfo] | None = None,
    extract_keyframes_fn: Callable[[Path, Path, VideoProbeInfo], list[ExtractedKeyframe]] | None = None,
    extract_audio_fn: Callable[[Path, Path], Path | None] | None = None,
) -> VideoAnalysisResult:
    """Run full video deep AI pipeline inside `workspace` and clean up intermediate files."""
    src_video = Path(video_path)
    if not src_video.is_file():
        raise FileNotFoundError(f"Video file does not exist: {src_video}")

    ws_root = Path(workspace)
    ws_root.mkdir(parents=True, exist_ok=True)
    work_dir = ws_root / f"vp_{uuid.uuid4().hex[:12]}"
    work_dir.mkdir(parents=True, exist_ok=True)

    cfg = batch_config or BatchConfig.for_device("cpu")
    effective_asr = asr_backend or backends.asr
    prober = probe_fn or probe_video_ffprobe

    try:
        probe = prober(src_video)

        frames_dir = work_dir / "frames"
        if extract_keyframes_fn is not None:
            raw_keyframes = extract_keyframes_fn(src_video, frames_dir, probe)
            keyframes = _filter_valid_keyframes(raw_keyframes)
        else:
            keyframes = extract_keyframes_ffmpeg(
                src_video,
                frames_dir,
                probe,
                scene_threshold=scene_threshold,
                interval_seconds=interval_seconds,
                max_frames=max_keyframes,
            )

        if not keyframes:
            raise RuntimeError("No valid video keyframes could be extracted")

        frame_paths = [kf.path for kf in keyframes]
        sharpness_scores = [compute_laplacian_sharpness(p) for p in frame_paths]

        # 1. Multi-frame face detection + intra-video cosine deduplication (>= 0.65)
        faces_per_frame: list[list[FaceDetection]] = [[] for _ in keyframes]
        face_occurrences: list[_FaceOccurrence] = []
        if backends.face is not None:
            for start in range(0, len(frame_paths), cfg.batch_size):
                chunk_paths = frame_paths[start : start + cfg.batch_size]
                chunk_faces = backends.face.detect_faces(chunk_paths)
                for offset, dets in enumerate(chunk_faces):
                    idx = start + offset
                    faces_per_frame[idx] = list(dets)
                    for det in dets:
                        face_occurrences.append(
                            _FaceOccurrence(
                                detection=det,
                                timestamp_ms=keyframes[idx].timestamp_ms,
                                frame_index=idx,
                                sharpness=sharpness_scores[idx],
                            )
                        )

        deduped_faces_with_ts = deduplicate_video_faces(
            face_occurrences,
            cosine_threshold=face_dedup_cosine,
            media_key=media_key,
        )
        deduped_faces = [pair[0] for pair in deduped_faces_with_ts]

        # 2. Quality scoring + best cover selection -> 256px grid & 1280px preview WebP
        quality_scores: list[float | None] = [None] * len(keyframes)
        if backends.quality is not None:
            for start in range(0, len(frame_paths), cfg.batch_size):
                chunk_paths = frame_paths[start : start + cfg.batch_size]
                chunk_q = backends.quality.score_quality(chunk_paths)
                for offset, qres in enumerate(chunk_q):
                    quality_scores[start + offset] = float(qres.score)

        best_cover = select_best_cover_frame(
            keyframes,
            sharpness_scores,
            faces_per_frame,
            quality_scores,
        )
        with Image.open(best_cover.path) as cover_img:
            cover_grid_bytes = encode_webp_grid(cover_img)
            cover_preview_bytes = encode_webp_preview(cover_img)

        valid_qualities = [q for q in quality_scores if q is not None]
        overall_quality = (
            float(max(valid_qualities)) if valid_qualities else None
        )

        # 3. Scene classification on best cover (if backend configured)
        scene_type: str | None = None
        media_domain: str | None = None
        ai_labels_acc: list[str] = []
        seen_labels: set[str] = set()

        def _add_label(lbl: str) -> None:
            cleaned = lbl.strip()
            if cleaned and cleaned not in seen_labels:
                seen_labels.add(cleaned)
                ai_labels_acc.append(cleaned)

        if backends.scene is not None:
            scene_res_list = backends.scene.classify_scenes([best_cover.path])
            if scene_res_list:
                sr: SceneResult = scene_res_list[0]
                scene_type = sr.scene_type
                media_domain = sr.media_domain
                for lbl in sr.labels:
                    _add_label(lbl)

        # 4. Segmented semantic embeddings (monotonic segmentIndex, startMs <= endMs)
        segment_embeddings: list[VideoSegmentEmbedding] = []
        if backends.semantic is not None:
            space = get_semantic_space(backends.semantic)
            sem_results: list[SemanticResult] = []
            for start in range(0, len(frame_paths), cfg.batch_size):
                chunk_paths = frame_paths[start : start + cfg.batch_size]
                raw_sem = backends.semantic.embed_images(chunk_paths)
                for item in raw_sem:
                    if isinstance(item, SemanticResult):
                        sem_results.append(item)
                    else:
                        sem_results.append(
                            SemanticResult(
                                vector=list(item),
                                space_id=space.space_id,
                                codec_id=space.codec_id,
                                format_version=space.format_version,
                                model_version=space.model_version,
                            )
                        )

            for idx, (kf, sem_res) in enumerate(zip(keyframes, sem_results, strict=True)):
                start_ms = max(0, int(kf.timestamp_ms))
                if idx + 1 < len(keyframes):
                    next_ts = int(keyframes[idx + 1].timestamp_ms)
                    end_ms = max(start_ms, next_ts)
                else:
                    end_ms = max(start_ms, int(probe.duration_ms))
                blob = sem_res.embedding_blob or encode_embedding(
                    sem_res.vector,
                    codec_id=space.codec_id,
                )
                segment_embeddings.append(
                    VideoSegmentEmbedding(
                        segment_index=idx,
                        start_ms=start_ms,
                        end_ms=end_ms,
                        space_id=sem_res.space_id or space.space_id,
                        embedding_blob=blob,
                        dimension=sem_res.dimension,
                        codec_id=sem_res.codec_id or space.codec_id,
                        format_version=sem_res.format_version,
                        model_version=space.model_version,
                        sync_tier="PC_HIGH",
                        vector=list(sem_res.vector),
                    )
                )

        # 5. Audio extraction -> ASR (gracefully skipped when no audio stream exists)
        asr_text = ""
        asr_markers: list[TimelineMarker] = []
        if probe.has_audio and effective_asr is not None:
            wav_target = work_dir / "audio_16k_mono.wav"
            wav_path = (
                extract_audio_fn(src_video, wav_target)
                if extract_audio_fn is not None
                else extract_audio_wav_ffmpeg(src_video, wav_target)
            )
            if wav_path is not None and wav_path.is_file() and wav_path.stat().st_size > 0:
                asr_res: AsrResult = effective_asr.transcribe(wav_path)
                asr_text = (asr_res.text or "").strip()
                if not asr_text and asr_res.segments:
                    asr_text = " ".join(s.text.strip() for s in asr_res.segments if s.text.strip())
                for seg in asr_res.segments:
                    seg_txt = seg.text.strip()
                    if seg_txt:
                        asr_markers.append(
                            TimelineMarker(
                                timestamp_ms=max(0, int(seg.start_ms)),
                                kind="asr",
                                label=_truncate_marker_label(seg_txt),
                            )
                        )
                if asr_text and not asr_markers:
                    asr_markers.append(
                        TimelineMarker(
                            timestamp_ms=0,
                            kind="asr",
                            label=_truncate_marker_label(asr_text),
                        )
                    )

        # 6. Keyframe OCR (in ocr_batch_size windows)
        ocr_lines: list[str] = []
        seen_ocr: set[str] = set()
        ocr_markers: list[TimelineMarker] = []
        if backends.ocr is not None:
            for start in range(0, len(frame_paths), cfg.ocr_batch_size):
                chunk_paths = frame_paths[start : start + cfg.ocr_batch_size]
                chunk_ocr = backends.ocr.recognize_text(chunk_paths)
                for offset, ores in enumerate(chunk_ocr):
                    idx = start + offset
                    txt = (ores.text or "").strip()
                    if not txt:
                        continue
                    normalized = " ".join(txt.split())
                    if normalized not in seen_ocr:
                        seen_ocr.add(normalized)
                        ocr_lines.append(normalized)
                        ocr_markers.append(
                            TimelineMarker(
                                timestamp_ms=max(0, int(keyframes[idx].timestamp_ms)),
                                kind="ocr",
                                label=_truncate_marker_label(normalized),
                            )
                        )
        ocr_text = "\n".join(ocr_lines)

        # 7. Multi-frame VLM summary
        vlm_summaries: list[str] = []
        seen_vlm: set[str] = set()
        vlm_markers: list[TimelineMarker] = []
        if backends.vlm is not None:
            vlm_results: list[VlmCaptionResult] = backends.vlm.caption_images(frame_paths)
            for kf, vres in zip(keyframes, vlm_results, strict=True):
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

        # 8. Combine timeline markers (`face`, `asr`, `ocr`, `vlm`) + feature_store entry
        face_markers: list[TimelineMarker] = []
        for idx, (det, first_ts) in enumerate(deduped_faces_with_ts, start=1):
            face_markers.append(
                TimelineMarker(
                    timestamp_ms=max(0, int(first_ts)),
                    kind="face",
                    label=f"face #{idx}",
                    face_key=det.face_key,
                )
            )

        all_markers = face_markers + asr_markers + ocr_markers + vlm_markers
        all_markers.sort(key=lambda m: (m.timestamp_ms, m.kind, m.label))

        fts_text = build_media_fts_text(
            ocr_text=ocr_text,
            asr_text=asr_text,
            vlm_summary=vlm_summary,
            ai_labels=ai_labels_acc,
            scene_type=scene_type,
            media_domain=media_domain,
        )

        return VideoAnalysisResult(
            cover_frame_bytes_grid=cover_grid_bytes,
            cover_frame_bytes_preview=cover_preview_bytes,
            faces=deduped_faces,
            segment_embeddings=segment_embeddings,
            asr_text=asr_text,
            ocr_text=ocr_text,
            vlm_summary=vlm_summary,
            timeline_markers=all_markers,
            feature_store_entry=build_timeline_markers_feature_entry(all_markers),
            ai_labels=ai_labels_acc,
            scene_type=scene_type,
            media_domain=media_domain,
            quality_score=overall_quality,
            fts_text=fts_text,
            has_audio=probe.has_audio,
            duration_ms=probe.duration_ms,
            sampled_timestamps_ms=[kf.timestamp_ms for kf in keyframes],
        )
    finally:
        shutil.rmtree(work_dir, ignore_errors=True)
