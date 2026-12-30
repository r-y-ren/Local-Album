"""CLI entrypoint (`localalbum-scanner`) with `scan`, `serve`, and `compact` subcommands."""

from __future__ import annotations

import argparse
import io
import json
import logging
import os
import shutil
import socket
import subprocess
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor, TimeoutError as FuturesTimeoutError
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from localalbum_scanner.compactor import Compactor
from localalbum_scanner.lan_server import (
    DEFAULT_LAN_HOST,
    DEFAULT_LAN_PORT,
    LanServerConfig,
    LanUpgradeService,
    create_lan_http_server,
)
from localalbum_scanner.lease import DEFAULT_LEASE_TTL_MS, LeaseLostError, LeaseManager
from localalbum_scanner.logging_guard import install_privacy_log_filter
from localalbum_scanner.pipeline import (
    STAGE_FACE,
    STAGE_OCR,
    STAGE_QUALITY,
    STAGE_SCENE,
    STAGE_SEMANTIC,
    BatchConfig,
    ImagePipelineRunner,
    MediaWorkItem,
    PipelineBackends,
    ScanTuningConfig,
    StagePromotionPlanner,
    build_media_fts_text,
    encode_webp_face_crop,
    write_bytes_atomic_fast,
)
from localalbum_scanner.protocol import (
    DEFAULT_IGNORE_DIR_NAMES,
    EXT_SCHEME,
    HEAD_FINGERPRINT_WINDOW_BYTES,
    LIBRARY_JSON_REL,
    LOCALALBUM_DIR,
    LibraryMetadata,
    compute_fingerprint_head,
    compute_media_key,
    is_ignored_rel_path,
    thumb_rel_path,
    to_external_path,
)
from localalbum_scanner.snapshot_writer import (
    SNAPSHOT_TABLE_NAMES,
    SnapshotPayload,
    SnapshotWriter,
)
from localalbum_scanner.thumb_packs import (
    IncrementalThumbPackWriter,
    load_packed_keys,
    pack_existing_thumbs,
)
from localalbum_scanner.transport import (
    StorageTransport,
    TransportFileStat,
    is_smb_uri,
    open_library_transport,
)
from localalbum_scanner.video_pipeline import (
    TIMELINE_MARKERS_PLUGIN_ID,
    PreparedVideoInputs,
    TimelineMarker,
    VideoAnalysisResult,
    analyze_prepared_video,
    analyze_prepared_videos_batch,
    build_timeline_markers_feature_entry,
    extract_audio_wav_ffmpeg,
    prepare_video_inputs,
    probe_video_ffprobe,
)
from localalbum_scanner.web_app import (
    WebConsoleConfig,
    WebConsoleService,
    create_combined_http_server,
)
from localalbum_scanner.workspace import (
    SessionWorkspace,
    sweep_orphaned_session_workspaces,
)

logger = logging.getLogger(__name__)

STAGE_ASR = "core:asr"
_STAGE_ALIASES: dict[str, str] = {
    "semantic": STAGE_SEMANTIC,
    "core:semantic": STAGE_SEMANTIC,
    "scene": STAGE_SCENE,
    "core:scene": STAGE_SCENE,
    "face": STAGE_FACE,
    "core:face": STAGE_FACE,
    "ocr": STAGE_OCR,
    "core:ocr": STAGE_OCR,
    "quality": STAGE_QUALITY,
    "core:quality": STAGE_QUALITY,
    "asr": STAGE_ASR,
    "core:asr": STAGE_ASR,
}


def _normalize_force_stages(force_stages: Sequence[str] | set[str] | str | None) -> set[str]:
    if not force_stages:
        return set()
    raw_items: list[str]
    if isinstance(force_stages, str):
        raw_items = [tok.strip() for tok in force_stages.split(",")]
    else:
        raw_items = [str(tok).strip() for tok in force_stages]
    normalized: set[str] = set()
    for item in raw_items:
        if not item:
            continue
        low = item.lower()
        normalized.add(_STAGE_ALIASES.get(low, low))
    return normalized


def _probe_image_dimensions_from_bytes(data: bytes) -> tuple[int, int] | None:
    """Header-only image dimension probe from an initial byte prefix."""
    if not data:
        return None
    try:
        from PIL import Image

        with Image.open(io.BytesIO(data)) as im:
            w, h = im.size
            if w > 0 and h > 0:
                return int(w), int(h)
    except Exception:
        return None
    return None


def _filtered_video_backends(
    base: PipelineBackends,
    planned_stages: Sequence[str],
    *,
    need_vlm: bool,
    need_asr: bool,
) -> PipelineBackends:
    want = set(planned_stages)
    return PipelineBackends(
        semantic=base.semantic if STAGE_SEMANTIC in want else None,
        scene=base.scene if STAGE_SCENE in want else None,
        face=base.face if STAGE_FACE in want else None,
        ocr=base.ocr if STAGE_OCR in want else None,
        quality=base.quality if STAGE_QUALITY in want else None,
        vlm=base.vlm if need_vlm else None,
        asr=base.asr if need_asr else None,
    )


def _merge_timeline_markers_entry(
    file_path: str,
    existing_entry: Mapping[str, Any] | None,
    new_markers: Sequence[TimelineMarker],
    replaced_kinds: set[str],
) -> dict[str, Any]:
    merged: list[TimelineMarker] = []
    if existing_entry and isinstance(existing_entry.get("dataJson"), str):
        try:
            raw_list = json.loads(existing_entry["dataJson"])
            if isinstance(raw_list, list):
                for row in raw_list:
                    if not isinstance(row, Mapping):
                        continue
                    kind = str(row.get("kind") or "").strip()
                    if not kind or kind in replaced_kinds:
                        continue
                    merged.append(
                        TimelineMarker(
                            timestamp_ms=int(row.get("timestampMs") or 0),
                            kind=kind,
                            label=str(row.get("label") or ""),
                            face_key=str(row["faceKey"]) if row.get("faceKey") else None,
                        )
                    )
        except Exception:
            pass
    merged.extend(new_markers)
    merged.sort(key=lambda m: (m.timestamp_ms, m.kind, m.label))
    entry = build_timeline_markers_feature_entry(merged).to_dict()
    entry["filePath"] = file_path
    return entry

VIDEO_EXTENSIONS: frozenset[str] = frozenset(
    {".mp4", ".mov", ".mkv", ".avi", ".webm", ".m4v", ".3gp"}
)

MEDIA_EXTENSIONS: frozenset[str] = (
    frozenset(
        {
            ".jpg",
            ".jpeg",
            ".png",
            ".webp",
            ".heic",
            ".heif",
            ".avif",
            ".gif",
            ".bmp",
            ".tif",
            ".tiff",
            ".dng",
            ".raw",
            ".cr2",
            ".nef",
            ".arw",
        }
    )
    | VIDEO_EXTENSIONS
)


def _face_detection_to_record(
    det: Any,
    media_key: str,
    ext_path: str,
) -> tuple[str, dict[str, Any]]:
    resolved = det if det.face_key else det.with_media_key(media_key)
    fk = resolved.face_key or resolved.resolve_face_key(media_key)
    row = resolved.to_dict()
    row["filePath"] = ext_path
    row["mediaKey"] = media_key
    row["faceKey"] = fk
    row["syncTier"] = "PC_HIGH"
    return fk, row


def _probe_image_dimensions(file_path: Path) -> tuple[int, int] | None:
    """Header-only image dimension probe via Pillow (zero pixel decode)."""
    try:
        from PIL import Image

        with Image.open(file_path) as im:
            w, h = im.size
            if w > 0 and h > 0:
                return int(w), int(h)
    except Exception:
        return None
    return None


def _probe_video_metadata(file_path: Path, ffprobe_bin: str | None) -> dict[str, int]:
    """Best-effort ffprobe metadata lookup returning positive durationMs/width/height."""
    if not ffprobe_bin:
        return {}
    try:
        proc = subprocess.run(
            [
                ffprobe_bin,
                "-v",
                "error",
                "-select_streams",
                "v:0",
                "-show_entries",
                "stream=width,height:format=duration",
                "-of",
                "json",
                str(file_path),
            ],
            capture_output=True,
            text=True,
            timeout=3.0,
            check=False,
        )
        if proc.returncode != 0 or not proc.stdout.strip():
            return {}
        data = json.loads(proc.stdout)
        out: dict[str, int] = {}
        dur_raw = (data.get("format") or {}).get("duration")
        if dur_raw is not None:
            dur_ms = int(round(float(dur_raw) * 1000.0))
            if dur_ms > 0:
                out["durationMs"] = dur_ms
        streams = data.get("streams") or []
        if streams and isinstance(streams[0], dict):
            w = int(streams[0].get("width") or 0)
            h = int(streams[0].get("height") or 0)
            if w > 0 and h > 0:
                out["width"] = w
                out["height"] = h
        return out
    except Exception:
        return {}


def _default_owner_name() -> str:
    return socket.gethostname() or "pc-scanner"


def _ensure_library_metadata(transport: StorageTransport, alias: Path | str) -> LibraryMetadata:
    if transport.exists(LIBRARY_JSON_REL):
        raw = transport.read_bytes(LIBRARY_JSON_REL).decode("utf-8")
        return LibraryMetadata.from_json(raw)
    eff_alias = (
        (alias.name or str(alias))
        if isinstance(alias, Path)
        else (str(alias).strip() or "PortableLibrary")
    )
    meta = LibraryMetadata(
        libraryId=f"lib-{uuid.uuid4().hex[:16]}",
        alias=eff_alias,
        createdAtMs=int(time.time() * 1000),
    )
    transport.makedirs(LOCALALBUM_DIR)
    transport.write_bytes_atomic(LIBRARY_JSON_REL, meta.to_json().encode("utf-8"))
    return meta


def run_scan_command(
    library_root: Path | str,
    *,
    mode: str = "incremental",
    device: str = "cpu",
    owner_id: str | None = None,
    owner_name: str | None = None,
    ttl_ms: int = DEFAULT_LEASE_TTL_MS,
    run_vlm: bool = False,
    backends: PipelineBackends | None = None,
    base_tmp: Path | str | None = None,
    ignore_dir_names: set[str] | frozenset[str] | None = None,
    ignore_patterns: Sequence[str] | None = None,
    respect_nomedia: bool = True,
    generate_thumbnails: bool | None = None,
    progress_callback: Callable[[float, int, int, str | None], None] | None = None,
    detail_callback: Callable[[float, int, int, str | None, dict[str, Any]], None] | None = None,
    model_dir: Path | str | None = None,
    semantic_model: str | None = None,
    tag_translations_csv: Path | str | None = None,
    auto_load_models: bool = False,
    text_packages: Mapping[str, bytes | Path] | None = None,
    batch_config: BatchConfig | None = None,
    tuning: ScanTuningConfig | None = None,
    cancel_event: threading.Event | None = None,
    force_stages: Sequence[str] | set[str] | str | None = None,
    pack_only_thumbs: bool = False,
) -> dict[str, Any]:
    transport, library_alias = open_library_transport(library_root)
    forced_stage_set = _normalize_force_stages(force_stages)
    meta = _ensure_library_metadata(transport, library_alias)
    pack_writer = IncrementalThumbPackWriter(transport, meta.libraryId)
    packed_grid_keys = load_packed_keys(transport, "grid")["grid"]
    captured_at_by_media_key: dict[str, int] = {}
    eff_owner_id = owner_id or f"pc-{uuid.uuid4().hex[:8]}"
    eff_owner_name = owner_name or _default_owner_name()
    lease_mgr = LeaseManager(transport, ttl_ms=ttl_ms)
    eff_text_packages: dict[str, bytes | Path] = dict(text_packages or {})
    if backends is not None:
        eff_backends = backends
    elif auto_load_models or model_dir is not None:
        from localalbum_scanner.onnx_backends import load_local_onnx_backends

        loaded_bundle = load_local_onnx_backends(
            model_dir=model_dir,
            device=device,
            semantic_model=semantic_model,
            tag_translations_path=tag_translations_csv,
        )
        eff_backends = loaded_bundle.backends
        for sp_id, pkg_path in loaded_bundle.text_packages.items():
            eff_text_packages.setdefault(sp_id, pkg_path)
    else:
        eff_backends = PipelineBackends()
    eff_tuning = tuning if tuning is not None else ScanTuningConfig.from_preset("balanced")
    from localalbum_scanner.onnx_backends import apply_tuning_to_backends

    apply_tuning_to_backends(eff_backends, eff_tuning)
    if eff_backends.ocr is not None and hasattr(eff_backends.ocr, "set_det_limit_side"):
        eff_backends.ocr.set_det_limit_side(eff_tuning.ocr_det_limit_side)
    batch_cfg = (
        batch_config
        if batch_config is not None
        else BatchConfig.resolve(
            device,
            eff_tuning.image_batch_size,
            eff_tuning.ocr_batch_size,
        )
    )
    planner = StagePromotionPlanner(eff_backends)
    eff_ignore_dirs = (
        DEFAULT_IGNORE_DIR_NAMES if ignore_dir_names is None else ignore_dir_names
    )
    eff_ignore_patterns = (
        list(ignore_patterns) if ignore_patterns is not None else None
    )

    has_image_ai = any(
        b is not None
        for b in (
            eff_backends.semantic,
            eff_backends.scene,
            eff_backends.face,
            eff_backends.ocr,
            eff_backends.quality,
        )
    ) or bool(run_vlm and eff_backends.vlm is not None)
    has_video_ai = has_image_ai or (eff_backends.asr is not None)
    should_gen_thumbs = (
        eff_tuning.generate_thumbnails
        if generate_thumbnails is None
        else bool(generate_thumbnails)
    )
    ffprobe_bin = shutil.which("ffprobe")

    with lease_mgr.lease_session(mode, eff_owner_id, eff_owner_name):
        compactor = Compactor(transport, library_id=meta.libraryId)
        compacted_out = compactor.load_and_compact()

        existing_media_by_path: dict[str, dict[str, Any]] = {
            str(r["filePath"]): dict(r)
            for r in compacted_out.payload.media
            if r.get("filePath")
        }
        existing_states_by_path: dict[str, list[dict[str, Any]]] = {}
        for st_row in compacted_out.payload.analysis_state:
            fp = str(st_row.get("filePath") or "")
            if fp:
                existing_states_by_path.setdefault(fp, []).append(dict(st_row))

        stage_labels = {
            "discover": "发现文件与规则过滤",
            "fingerprint": "读取元数据与指纹",
            "core:semantic": "语义向量",
            "core:scene": "场景 / 多标签",
            "core:face": "人脸检测",
            "core:ocr": "文字识别 OCR",
            "video": "视频深度分析",
            "publish": "原子发布快照",
        }
        stage_model_names: dict[str, str] = {}
        for st_id, st_cfg in eff_backends.active_stage_configs().items():
            stage_model_names[st_id] = str(
                getattr(st_cfg, "model_id", None) or getattr(st_cfg, "provider_id", None) or ""
            )
        if eff_backends.asr is not None:
            stage_model_names["video"] = "关键帧 + ASR 语音转写"

        stage_states: dict[str, dict[str, Any]] = {
            sid: {
                "id": sid,
                "label": lbl,
                "status": "pending",
                "completed": 0,
                "total": 0,
                "durationMs": 0.0,
                "modelName": stage_model_names.get(sid, ""),
            }
            for sid, lbl in stage_labels.items()
        }
        for ai_sid in ("core:semantic", "core:scene", "core:face", "core:ocr"):
            if ai_sid not in eff_backends.active_stage_configs():
                stage_states[ai_sid]["status"] = "skipped"

        last_hb_ts = time.monotonic()
        hb_interval_s = max(5.0, (float(ttl_ms) / 1000.0) / 3.0)
        last_lease_state: list[Any] = [0.0, "discover", 0, 0]

        def _maybe_heartbeat(*, force: bool = False) -> None:
            nonlocal last_hb_ts
            now_m = time.monotonic()
            if not force and (now_m - last_hb_ts) < hb_interval_s:
                return
            last_hb_ts = now_m
            try:
                lease_mgr.heartbeat(
                    progress=float(last_lease_state[0]),
                    current_stage=str(last_lease_state[1]),
                    processed_count=int(last_lease_state[2]),
                    total_count=int(last_lease_state[3]),
                )
            except LeaseLostError:
                raise
            except Exception:
                logger.debug("Lease heartbeat skipped", exc_info=True)

        recent_failures: list[dict[str, Any]] = []
        image_failed = 0

        def _record_failure(media_key: str, _rel_path: str, stage: str, error_msg: str) -> None:
            recent_failures.append(
                {
                    "mediaKey": str(media_key)[:16],
                    "stage": str(stage),
                    "error": str(error_msg)[:160],
                }
            )
            if len(recent_failures) > 100:
                del recent_failures[:-100]

        def _emit(
            frac: float,
            proc: int,
            total: int,
            stage: str,
            phase_label: str = "",
            extra: dict[str, Any] | None = None,
            event: str | None = None,
        ) -> None:
            last_lease_state[0] = max(0.0, min(1.0, float(frac)))
            last_lease_state[1] = stage or "scan"
            last_lease_state[2] = int(proc)
            last_lease_state[3] = int(total)
            if detail_callback is not None:
                payload: dict[str, Any] = {
                    "phaseLabel": phase_label or stage_labels.get(stage, stage),
                    "stages": [dict(stage_states[k]) for k in stage_labels],
                    "batchSize": int(batch_cfg.batch_size),
                    "recentFailures": list(recent_failures[-25:]),
                }
                if extra:
                    payload.update(extra)
                if event:
                    payload["event"] = event
                detail_callback(frac, proc, total, stage, payload)
            elif progress_callback is not None:
                progress_callback(frac, proc, total, stage)

        stage_states["discover"]["status"] = "active"
        _emit(0.02, 0, 0, "discover", "正在扫描目录并应用手机忽略规则…", event=f"开始{mode}扫描")

        t_disc = time.perf_counter()
        prune_dirs = {d.lower() for d in eff_ignore_dirs if str(d).strip()} | {".localalbum"}
        last_disc_emit = 0.0

        def _on_disc_progress(dirs_done: int, files_found: int) -> None:
            nonlocal last_disc_emit
            now_m = time.perf_counter()
            if (now_m - last_disc_emit) < 0.5:
                return
            last_disc_emit = now_m
            _maybe_heartbeat()
            stage_states["discover"]["completed"] = files_found
            _emit(
                0.02 + min(0.05, dirs_done * 0.00015),
                0,
                files_found,
                "discover",
                f"正在扫描目录（已扫描 {dirs_done} 个目录，发现 {files_found} 个文件）…",
            )

        all_file_stats: list[TransportFileStat] = list(
            transport.list_rel_file_stats(
                "",
                recursive=True,
                exclude_dir_names=prune_dirs,
                on_progress=_on_disc_progress,
            )
        )
        stat_by_rel: dict[str, TransportFileStat] = {st.rel_path: st for st in all_file_stats}
        all_rel_files = [st.rel_path for st in all_file_stats]
        nomedia_dirs: set[str] = set()
        if respect_nomedia:
            for rel in all_rel_files:
                if Path(rel).name.lower() == ".nomedia":
                    parent_rel = str(Path(rel).parent).replace("\\", "/")
                    nomedia_dirs.add("" if parent_rel in ("", ".") else parent_rel.strip("/"))

        rel_files: list[str] = []
        ignored_by_nomedia = 0
        ignored_by_rule = 0
        for rel in all_rel_files:
            if Path(rel).suffix.lower() not in MEDIA_EXTENSIONS:
                continue
            if is_ignored_rel_path(
                rel,
                ignore_dir_names=eff_ignore_dirs,
                nomedia_dirs=nomedia_dirs,
                ignore_patterns=eff_ignore_patterns,
            ):
                if respect_nomedia and nomedia_dirs and not is_ignored_rel_path(
                    rel,
                    ignore_dir_names=eff_ignore_dirs,
                    nomedia_dirs=frozenset(),
                    ignore_patterns=eff_ignore_patterns,
                ):
                    ignored_by_nomedia += 1
                else:
                    ignored_by_rule += 1
                continue
            rel_files.append(rel)

        ignored_total = ignored_by_nomedia + ignored_by_rule
        stage_states["discover"].update(
            {
                "status": "done",
                "completed": len(rel_files),
                "total": len(rel_files) + ignored_total,
                "durationMs": round((time.perf_counter() - t_disc) * 1000.0, 1),
            }
        )
        _emit(
            0.08,
            0,
            len(rel_files),
            "discover",
            f"发现 {len(rel_files)} 个媒体文件（已按规则忽略 {ignored_total} 个）",
            extra={
                "ignoredCount": ignored_total,
                "ignoredByNomedia": ignored_by_nomedia,
                "ignoredByRule": ignored_by_rule,
            },
            event=f"发现 {len(rel_files)} 个待处理媒体，忽略 {ignored_total} 个（.nomedia {ignored_by_nomedia} · 规则 {ignored_by_rule}）",
        )

        image_items: list[MediaWorkItem] = []
        video_items: list[MediaWorkItem] = []
        media_records: dict[str, dict[str, Any]] = dict(existing_media_by_path)
        fingerprint_media_dirty = False
        t_fp = time.perf_counter()
        stage_states["fingerprint"]["status"] = "active"
        stage_states["fingerprint"]["total"] = len(rel_files)
        last_fp_emit = 0.0
        resolve_local_path = getattr(transport, "resolve_local_read_path", None)
        for rel_idx, rel in enumerate(rel_files):
            st = stat_by_rel.get(rel)
            if st is None or st.is_dir:
                continue
            ext_path = to_external_path(meta.libraryId, rel)
            prev_row = media_records.get(ext_path, {})
            same_stat = (
                mode != "full"
                and prev_row.get("fileSize") == st.size
                and prev_row.get("modifiedAtMs") == st.mtime_ms
                and bool(prev_row.get("fingerprintHead"))
                and bool(prev_row.get("mediaKey"))
            )
            head_bytes: bytes | None = None
            if same_stat:
                fp_head = str(prev_row["fingerprintHead"])
                mk = str(prev_row["mediaKey"])
            else:
                head_bytes = transport.read_bytes(rel, offset=0, length=HEAD_FINGERPRINT_WINDOW_BYTES)
                fp_head = compute_fingerprint_head(head_bytes)
                mk = compute_media_key(meta.libraryId, rel, st.size, fp_head)
            suffix = Path(rel).suffix.lower()
            is_video = suffix in VIDEO_EXTENSIONS
            row_meta: dict[str, Any] = {
                **prev_row,
                "filePath": ext_path,
                "fileName": Path(rel).name,
                "mediaType": "VIDEO" if is_video else "IMAGE",
                "mediaKey": mk,
                "libraryId": meta.libraryId,
                "relativePath": rel,
                "fileSize": st.size,
                "fingerprintHead": fp_head,
                "modifiedAtMs": st.mtime_ms,
                "syncTier": prev_row.get("syncTier") or "LOCAL",
            }
            same_file = (
                prev_row.get("mediaKey") == mk
                and prev_row.get("fileSize") == st.size
                and prev_row.get("modifiedAtMs") == st.mtime_ms
            )
            local_media_path = resolve_local_path(rel) if callable(resolve_local_path) else None
            if is_video:
                if local_media_path is not None and (
                    not same_file or not int(row_meta.get("durationMs") or 0)
                ):
                    row_meta.update(_probe_video_metadata(local_media_path, ffprobe_bin))
            else:
                if not same_file or not (
                    int(row_meta.get("width") or 0) > 0 and int(row_meta.get("height") or 0) > 0
                ):
                    dims = (
                        _probe_image_dimensions(local_media_path)
                        if local_media_path is not None
                        else (
                            _probe_image_dimensions_from_bytes(head_bytes)
                            if head_bytes is not None
                            else None
                        )
                    )
                    if dims is not None:
                        row_meta["width"], row_meta["height"] = dims
            if not prev_row or row_meta != prev_row:
                fingerprint_media_dirty = True
            media_records[ext_path] = row_meta
            captured_at_by_media_key[mk] = int(
                row_meta.get("capturedAtMs") or row_meta.get("modifiedAtMs") or 0
            )
            if mode == "full":
                item_states: list[dict[str, Any]] = []
            else:
                raw_states = existing_states_by_path.get(ext_path, [])
                item_states = (
                    [
                        st_obj
                        for st_obj in raw_states
                        if str(st_obj.get("stageId") or st_obj.get("stage_id") or "")
                        not in forced_stage_set
                    ]
                    if forced_stage_set
                    else raw_states
                )

            if is_video:
                video_items.append(
                    MediaWorkItem(
                        media_key=mk,
                        rel_path=rel,
                        existing_states=item_states,
                        generate_thumbnails=should_gen_thumbs,
                    )
                )
            else:
                already_packed_and_indexed = (mk in packed_grid_keys) and bool(prev_row)
                item_gen_thumbs = should_gen_thumbs and (
                    mode == "full"
                    or (
                        not already_packed_and_indexed
                        and not (
                            (mk in packed_grid_keys or transport.exists(thumb_rel_path("grid", mk)))
                            and transport.exists(thumb_rel_path("preview", mk))
                        )
                    )
                )
                image_items.append(
                    MediaWorkItem(
                        media_key=mk,
                        rel_path=rel,
                        existing_states=item_states,
                        generate_thumbnails=item_gen_thumbs,
                    )
                )
            now_mono = time.perf_counter()
            if (rel_idx + 1) % 16 == 0 or (now_mono - last_fp_emit) >= 0.25:
                last_fp_emit = now_mono
                stage_states["fingerprint"]["completed"] = rel_idx + 1
                _emit(
                    0.08 + 0.12 * ((rel_idx + 1) / float(max(1, len(rel_files)))),
                    0,
                    len(rel_files),
                    "fingerprint",
                    f"读取元数据与指纹 {rel_idx + 1}/{len(rel_files)}",
                    extra={
                        "imageTotal": len(image_items),
                        "videoTotal": len(video_items),
                    },
                )

        stage_states["fingerprint"].update(
            {
                "status": "done",
                "completed": len(rel_files),
                "total": len(rel_files),
                "durationMs": round((time.perf_counter() - t_fp) * 1000.0, 1),
            }
        )
        for ai_sid in ("core:semantic", "core:scene", "core:face", "core:ocr"):
            if stage_states[ai_sid]["status"] != "skipped":
                stage_states[ai_sid]["total"] = len(image_items)
        if not video_items:
            stage_states["video"]["status"] = "skipped"
        else:
            stage_states["video"]["total"] = len(video_items)

        # Index all snapshot tables by canonical primary key for streaming incremental upserts
        analysis_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in compacted_out.payload.analysis_state:
            fp = str(r.get("filePath") or "")
            st_id = str(r.get("stageId") or "")
            if fp and st_id:
                analysis_by_key[(fp, st_id)] = dict(r)

        embeddings_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in compacted_out.payload.embeddings:
            fp = str(r.get("filePath") or "")
            sp = str(r.get("spaceId") or "")
            if fp and sp:
                embeddings_by_key[(fp, sp)] = dict(r)

        video_segs_by_key: dict[tuple[str, str, int], dict[str, Any]] = {}
        for r in compacted_out.payload.video_segment_embeddings:
            fp = str(r.get("filePath") or "")
            sp = str(r.get("spaceId") or "")
            idx = r.get("segmentIndex")
            if fp and sp and idx is not None:
                video_segs_by_key[(fp, sp, int(idx))] = dict(r)

        fts_by_path: dict[str, dict[str, Any]] = {}
        for r in compacted_out.payload.fts:
            fp = str(r.get("filePath") or "")
            if fp:
                fts_by_path[fp] = dict(r)

        faces_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in compacted_out.payload.faces:
            fp = str(r.get("filePath") or "")
            fk = str(r.get("faceKey") or r.get("faceId") or "")
            if fp and fk and fk not in compacted_out.removed_face_keys:
                faces_by_key[(fp, fk)] = dict(r)

        cluster_meta_by_uuid: dict[str, dict[str, Any]] = {
            str(m.get("clusterUuid") or ""): m
            for m in compacted_out.payload.face_cluster_meta
            if m.get("clusterUuid")
        }

        def _merge_detected_face(det: Any, media_key: str, ext_path: str) -> str | None:
            fk, face_row = _face_detection_to_record(det, media_key, ext_path)
            if fk in compacted_out.removed_face_keys:
                return None
            fkey = (ext_path, fk)
            if fkey in faces_by_key:
                merged_face = dict(faces_by_key[fkey])
                merged_face.update(face_row)
            else:
                merged_face = face_row
            if fk in compacted_out.reassigned_faces:
                target_cu = compacted_out.reassigned_faces[fk]
                merged_face["clusterUuid"] = target_cu
                target_name = cluster_meta_by_uuid.get(target_cu, {}).get("personName")
                if target_name is not None:
                    merged_face["personName"] = target_name
            faces_by_key[fkey] = merged_face
            return fk

        feature_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in compacted_out.payload.feature_store:
            fp = str(r.get("filePath") or "")
            pid = str(r.get("pluginId") or "")
            if fp and pid:
                feature_by_key[(fp, pid)] = dict(r)

        spaces_list: list[str] = list(
            dict.fromkeys(str(s) for s in compacted_out.payload.spaces if str(s).strip())
        )
        writer = SnapshotWriter(
            transport,
            max_shard_bytes=int(eff_tuning.max_shard_mb) * 1024 * 1024,
            keep_previous_snapshots=int(eff_tuning.keep_previous_snapshots),
        )
        current_prev_manifest = compacted_out.prev_manifest
        pending_patch_rels = list(compacted_out.newly_compacted_patch_rels)
        dirty_tables: set[str] = (
            set(SNAPSHOT_TABLE_NAMES)
            if (
                current_prev_manifest is None
                or mode == "full"
                or bool(compacted_out.newly_compacted_patch_rels)
                or bool(compacted_out.removed_face_keys)
                or bool(compacted_out.reassigned_faces)
                or compacted_out.compacted_delta_offsets != current_prev_manifest.compactedDeltaOffsets
            )
            else ({"media"} if fingerprint_media_dirty else set())
        )
        text_pkgs_synced = False
        checkpoints_published = 0
        items_since_checkpoint = 0

        def _publish_current_snapshot(*, is_checkpoint: bool) -> Any:
            nonlocal current_prev_manifest, text_pkgs_synced, checkpoints_published, items_since_checkpoint
            _maybe_heartbeat(force=True)
            reusable_tables = (
                [t for t in SNAPSHOT_TABLE_NAMES if t not in dirty_tables]
                if current_prev_manifest is not None
                else None
            )
            payload = SnapshotPayload(
                library_id=meta.libraryId,
                media=sorted(media_records.values(), key=lambda r: str(r.get("filePath") or "")),
                faces=sorted(
                    faces_by_key.values(),
                    key=lambda r: (
                        str(r.get("filePath") or ""),
                        str(r.get("faceKey") or r.get("faceId") or ""),
                    ),
                ),
                embeddings=sorted(
                    embeddings_by_key.values(),
                    key=lambda r: (str(r.get("filePath") or ""), str(r.get("spaceId") or "")),
                ),
                video_segment_embeddings=sorted(
                    video_segs_by_key.values(),
                    key=lambda r: (
                        str(r.get("filePath") or ""),
                        str(r.get("spaceId") or ""),
                        int(r.get("segmentIndex", 0)),
                    ),
                ),
                fts=sorted(fts_by_path.values(), key=lambda r: str(r.get("filePath") or "")),
                analysis_state=sorted(
                    analysis_by_key.values(),
                    key=lambda r: (str(r.get("filePath") or ""), str(r.get("stageId") or "")),
                ),
                feature_store=sorted(
                    feature_by_key.values(),
                    key=lambda r: (str(r.get("filePath") or ""), str(r.get("pluginId") or "")),
                ),
                face_cluster_meta=list(compacted_out.payload.face_cluster_meta),
                face_cluster_prototypes=list(compacted_out.payload.face_cluster_prototypes),
                face_cluster_tags=list(compacted_out.payload.face_cluster_tags),
                custom_albums=list(compacted_out.payload.custom_albums),
                custom_album_media=list(compacted_out.payload.custom_album_media),
                user_tags=list(compacted_out.payload.user_tags),
                media_tag_refs=list(compacted_out.payload.media_tag_refs),
                deletion_tombstones=list(compacted_out.payload.deletion_tombstones),
                spaces=spaces_list,
                compacted_patches=list(compacted_out.payload.compacted_patches),
                compacted_delta_offsets=dict(compacted_out.compacted_delta_offsets),
            )
            manifest = writer.publish_atomic(
                payload,
                prev_manifest=current_prev_manifest,
                reuse_unchanged_tables=reusable_tables,
            )
            pack_writer.flush_and_publish()
            dirty_tables.clear()
            current_prev_manifest = manifest
            compactor.persist_lww_state(manifest.snapshotDir, compacted_out)
            if pending_patch_rels:
                for patch_rel in pending_patch_rels:
                    transport.delete_file(patch_rel)
                pending_patch_rels.clear()
            if eff_text_packages and not text_pkgs_synced:
                from localalbum_scanner.pipeline import companion_package_rel_path

                for sp_id, pkg_src in eff_text_packages.items():
                    if sp_id not in spaces_list:
                        continue
                    rel_pkg = companion_package_rel_path(sp_id)
                    safe_rel_pkg = (
                        f".localalbum/models/{sp_id.replace(':', '_')}/text_package.zip"
                        if os.name == "nt" and ":" in rel_pkg
                        else rel_pkg
                    )
                    if not transport.exists(safe_rel_pkg):
                        pkg_bytes = pkg_src if isinstance(pkg_src, (bytes, bytearray)) else Path(pkg_src).read_bytes()
                        try:
                            transport.write_bytes_atomic(safe_rel_pkg, bytes(pkg_bytes))
                        except OSError:
                            if ":" in safe_rel_pkg:
                                fallback_rel = f".localalbum/models/{sp_id.replace(':', '_')}/text_package.zip"
                                if not transport.exists(fallback_rel):
                                    transport.write_bytes_atomic(fallback_rel, bytes(pkg_bytes))
                            else:
                                raise
                text_pkgs_synced = True
            items_since_checkpoint = 0
            if is_checkpoint:
                checkpoints_published += 1
            return manifest

        def _merge_image_result(res: Any) -> None:
            ext_path = to_external_path(meta.libraryId, res.rel_path)
            rec = media_records[ext_path]
            if res.updated_states:
                dirty_tables.add("analysis_state")
            for st_obj in res.updated_states:
                analysis_by_key[(ext_path, st_obj.stage_id)] = {
                    "filePath": ext_path,
                    "stageId": st_obj.stage_id,
                    "providerId": st_obj.provider_id,
                    "modelVersion": st_obj.model_version,
                    "syncTier": st_obj.tier,
                }
            if res.semantic is not None:
                dirty_tables.add("embeddings")
                sem_dict = res.semantic.to_dict(
                    codec_id=eff_tuning.embedding_codec,
                    include_vector=False,
                )
                sem_dict["filePath"] = ext_path
                sem_dict["mediaKey"] = res.media_key
                embeddings_by_key[(ext_path, res.semantic.space_id)] = sem_dict
                if res.semantic.space_id and res.semantic.space_id not in spaces_list:
                    spaces_list.append(res.semantic.space_id)

            if res.faces:
                dirty_tables.add("faces")
            for det in res.faces:
                _merge_detected_face(det, res.media_key, ext_path)

            ai_executed = bool(res.updated_states) or (res.vlm is not None)
            if (
                ai_executed
                or res.ocr is not None
                or res.quality is not None
                or res.scene is not None
                or res.vlm is not None
            ):
                dirty_tables.add("media")
            if ai_executed:
                rec["syncTier"] = "PC_HIGH"
            if res.ocr is not None:
                rec["ocrText"] = res.ocr.text
            if res.quality is not None:
                rec["qualityScore"] = float(res.quality.score)
            if res.scene is not None:
                if res.scene.scene_type:
                    rec["sceneType"] = res.scene.scene_type
                if res.scene.media_domain:
                    rec["mediaDomain"] = res.scene.media_domain
                elif res.vlm is None:
                    rec.pop("mediaDomain", None)
            if res.vlm is not None:
                if res.vlm.scene_type:
                    rec["sceneType"] = res.vlm.scene_type
                if res.vlm.media_domain:
                    rec["mediaDomain"] = res.vlm.media_domain
                rec["vlmSummary"] = res.vlm.vlm_summary

            combined_labels: list[str] = []
            seen_labels: set[str] = set()
            if res.scene is not None:
                for lbl in res.scene.labels:
                    cleaned = lbl.strip()
                    if cleaned and cleaned not in seen_labels:
                        seen_labels.add(cleaned)
                        combined_labels.append(cleaned)
            if res.vlm is not None:
                for lbl in res.vlm.ai_labels:
                    cleaned = lbl.strip()
                    if cleaned and cleaned not in seen_labels:
                        seen_labels.add(cleaned)
                        combined_labels.append(cleaned)
            if combined_labels:
                rec["aiLabels"] = combined_labels
            elif res.vlm is not None and "aiLabels" not in rec:
                rec["aiLabels"] = []

            if ai_executed:
                merged_fts = build_media_fts_text(
                    ocr_text=str(rec.get("ocrText") or ""),
                    asr_text=str(rec.get("asrText") or ""),
                    vlm_summary=str(rec.get("vlmSummary") or ""),
                    ai_labels=list(rec.get("aiLabels") or ()),
                    scene_type=rec.get("sceneType"),
                    media_domain=rec.get("mediaDomain"),
                )
                if merged_fts:
                    fts_by_path[ext_path] = {"filePath": ext_path, "ftsText": merged_fts}
                    dirty_tables.add("fts")
                elif res.fts_text:
                    fts_by_path[ext_path] = {"filePath": ext_path, "ftsText": res.fts_text}
                    dirty_tables.add("fts")
            elif res.fts_text:
                fts_by_path[ext_path] = {"filePath": ext_path, "ftsText": res.fts_text}
                dirty_tables.add("fts")

        images_to_run_count = sum(
            1
            for it in image_items
            if bool(planner.plan_item(it.media_key, it.existing_states)) or it.generate_thumbnails
        )
        video_backends: PipelineBackends | None = None
        video_stage_configs: dict[str, Any] = {}
        video_plan_by_key: dict[str, tuple[tuple[str, ...], bool, bool]] = {}
        videos_to_run: list[MediaWorkItem] = []
        video_target_total = 0
        video_skipped_count = 0
        if video_items and has_video_ai:
            video_backends = (
                eff_backends
                if run_vlm or eff_backends.vlm is None
                else PipelineBackends(
                    semantic=eff_backends.semantic,
                    scene=eff_backends.scene,
                    face=eff_backends.face,
                    ocr=eff_backends.ocr,
                    quality=eff_backends.quality,
                    vlm=None,
                    asr=eff_backends.asr,
                )
            )
            video_stage_configs = video_backends.active_stage_configs()
            asr_provider_id = (
                str(getattr(eff_backends.asr, "provider_id", "imported:asr:sensevoice_small_vad"))
                if eff_backends.asr is not None
                else ""
            )
            asr_model_ver = (
                int(getattr(eff_backends.asr, "model_version", 1))
                if eff_backends.asr is not None
                else 1
            )
            for vit in video_items:
                v_ext_path = to_external_path(meta.libraryId, vit.rel_path)
                v_rec = media_records[v_ext_path]
                planned_stages = planner.plan_item(vit.media_key, vit.existing_states)
                needs_vlm = bool(
                    run_vlm
                    and eff_backends.vlm is not None
                    and (mode == "full" or not v_rec.get("vlmSummary"))
                )
                needs_asr = bool(
                    eff_backends.asr is not None
                    and (
                        mode == "full"
                        or STAGE_ASR in forced_stage_set
                        or str(v_rec.get("syncTier") or "") != "PC_HIGH"
                        or str(v_rec.get("asrProviderId") or "") != asr_provider_id
                        or int(v_rec.get("asrModelVersion") or 0) != asr_model_ver
                    )
                )
                if planned_stages or needs_vlm or needs_asr:
                    video_plan_by_key[vit.media_key] = (
                        tuple(sorted(planned_stages)),
                        needs_vlm,
                        needs_asr,
                    )
                    videos_to_run.append(vit)
            video_target_total = len(videos_to_run)
            video_skipped_count = max(0, len(video_items) - video_target_total)
            stage_states["video"]["total"] = video_target_total
            if video_target_total == 0:
                stage_states["video"]["status"] = "done"

        img_weight = 0.45 if video_items else 0.70
        img_done_count = 0
        img_actual_done = 0
        img_skipped_count = 0
        thumbs_count = 0
        total_img_batches = max(
            1, (len(image_items) + batch_cfg.batch_size - 1) // batch_cfg.batch_size
        ) if image_items else 0

        def _on_img_failure(mk: str, rel_path: str, stage: str, err_name: str) -> None:
            nonlocal image_failed
            image_failed += 1
            _record_failure(mk, rel_path, stage, err_name)

        def _on_img_stage(
            sid: str,
            batch_done: int,
            batch_total: int,
            elapsed_ms: float,
            b_idx: int,
            b_count: int,
        ) -> None:
            st_entry = stage_states.get(sid)
            if st_entry is None:
                return
            if elapsed_ms <= 0.0 and batch_done == 0:
                st_entry["status"] = "active"
                _emit(
                    0.20 + img_weight * (img_done_count / float(max(1, len(image_items)))),
                    img_done_count,
                    len(rel_files),
                    sid,
                    f"图片批次 {b_idx + 1}/{b_count} · {stage_labels.get(sid, sid)}",
                    extra={
                        "imageTotal": len(image_items),
                        "imageTargetTotal": images_to_run_count,
                        "imageProcessed": img_done_count,
                        "imageActualProcessed": img_actual_done,
                        "imageSkipped": img_skipped_count,
                        "imageFailed": image_failed,
                        "videoTotal": len(video_items),
                        "videoTargetTotal": video_target_total,
                        "videoSkipped": video_skipped_count,
                        "thumbnailsGenerated": thumbs_count,
                        "batchIndex": b_idx + 1,
                        "totalBatches": b_count,
                    },
                )
            else:
                st_entry["completed"] = int(st_entry["completed"]) + int(batch_done)
                st_entry["durationMs"] = round(float(st_entry["durationMs"]) + float(elapsed_ms), 1)
                if b_idx + 1 >= b_count:
                    st_entry["status"] = "done"

        last_img_batch_emit = 0.0

        def _on_img_batch(b_idx: int, b_count: int, b_results: list[Any]) -> None:
            nonlocal img_done_count, img_actual_done, img_skipped_count, thumbs_count, items_since_checkpoint, last_img_batch_emit
            img_done_count += len(b_results)
            batch_did_work = 0
            for item_res in b_results:
                _merge_image_result(item_res)
                written_th = getattr(item_res, "written_thumbnails", ()) or ()
                thumbs_count += len(written_th)
                did_work = bool(
                    getattr(item_res, "updated_states", ())
                    or getattr(item_res, "vlm", None) is not None
                    or written_th
                )
                if did_work:
                    batch_did_work += 1
                    img_actual_done += 1
                    items_since_checkpoint += 1
                else:
                    img_skipped_count += 1
            _maybe_heartbeat()
            if (
                batch_did_work > 0
                and eff_tuning.checkpoint_interval > 0
                and items_since_checkpoint >= eff_tuning.checkpoint_interval
                and (cancel_event is None or not cancel_event.is_set())
            ):
                chk = _publish_current_snapshot(is_checkpoint=True)
                last_img_batch_emit = time.perf_counter()
                _emit(
                    0.20 + img_weight * (img_done_count / float(max(1, len(image_items)))),
                    img_done_count,
                    len(rel_files),
                    "images",
                    f"检查点已保存（图片 {img_done_count}/{len(image_items)}）",
                    extra={
                        "imageTotal": len(image_items),
                        "imageTargetTotal": images_to_run_count,
                        "imageProcessed": img_done_count,
                        "imageActualProcessed": img_actual_done,
                        "imageSkipped": img_skipped_count,
                        "imageFailed": image_failed,
                        "videoTotal": len(video_items),
                        "videoTargetTotal": video_target_total,
                        "videoSkipped": video_skipped_count,
                        "thumbnailsGenerated": thumbs_count,
                        "checkpointsPublished": checkpoints_published,
                        "batchIndex": b_idx + 1,
                        "totalBatches": b_count,
                    },
                    event=f"检查点快照 {chk.snapshotVersion} 已保存（图片 {img_done_count}/{len(image_items)}）",
                )
                return

            now_m = time.perf_counter()
            if (
                (detail_callback is not None or progress_callback is not None)
                and (batch_did_work > 0 or (b_idx + 1) >= b_count or (now_m - last_img_batch_emit) >= 0.25)
            ):
                last_img_batch_emit = now_m
                _emit(
                    0.20 + img_weight * (img_done_count / float(max(1, len(image_items)))),
                    img_done_count,
                    len(rel_files),
                    "images",
                    f"已完成图片 {img_done_count}/{len(image_items)}（批次 {b_idx + 1}/{b_count}）",
                    extra={
                        "imageTotal": len(image_items),
                        "imageTargetTotal": images_to_run_count,
                        "imageProcessed": img_done_count,
                        "imageActualProcessed": img_actual_done,
                        "imageSkipped": img_skipped_count,
                        "imageFailed": image_failed,
                        "videoTotal": len(video_items),
                        "videoTargetTotal": video_target_total,
                        "videoSkipped": video_skipped_count,
                        "thumbnailsGenerated": thumbs_count,
                        "checkpointsPublished": checkpoints_published,
                        "batchIndex": b_idx + 1,
                        "totalBatches": b_count,
                    },
                    event=f"图片批次 {b_idx + 1}/{b_count} 完成（累计 {img_done_count}/{len(image_items)}）",
                )

        def _on_img_thumb_blob(mk: str, kind: str, key: str, data: bytes) -> None:
            ts_val = captured_at_by_media_key.get(mk, 0) if kind == "grid" else 0
            pack_writer.add(kind, key, data, captured_at_ms=ts_val)

        runner = ImagePipelineRunner(
            eff_backends,
            batch_config=batch_cfg,
            planner=planner,
            tuning=eff_tuning,
        )
        runner.run_batches(
            transport,
            image_items,
            base_tmp=base_tmp,
            run_vlm=run_vlm,
            on_stage_event=_on_img_stage if detail_callback is not None else None,
            on_batch_summary=_on_img_batch,
            retain_results=False,
            cancel_event=cancel_event,
            on_item_failure=_on_img_failure,
            on_thumb_blob=_on_img_thumb_blob,
            write_loose_packed_kinds=not pack_only_thumbs,
        )
        for ai_sid in ("core:semantic", "core:scene", "core:face", "core:ocr"):
            if stage_states[ai_sid]["status"] in ("pending", "active"):
                stage_states[ai_sid]["status"] = "done" if image_items else "skipped"

        _emit(
            0.20 + img_weight,
            img_done_count,
            len(rel_files),
            "images",
            f"图片处理完成：{img_done_count}/{len(image_items)}",
            extra={
                "imageTotal": len(image_items),
                "imageTargetTotal": images_to_run_count,
                "imageProcessed": img_done_count,
                "imageActualProcessed": img_actual_done,
                "imageSkipped": img_skipped_count,
                "imageFailed": image_failed,
                "videoTotal": len(video_items),
                "videoTargetTotal": video_target_total,
                "videoSkipped": video_skipped_count,
                "thumbnailsGenerated": thumbs_count,
                "checkpointsPublished": checkpoints_published,
                "batchIndex": total_img_batches,
                "totalBatches": total_img_batches,
            },
        )

        processed_videos = 0
        failed_videos = 0
        if video_items and has_video_ai and (cancel_event is None or not cancel_event.is_set()):
            assert video_backends is not None
            if videos_to_run:
                stage_states["video"]["status"] = "active"
                stage_states["video"]["total"] = len(videos_to_run)
                _emit(
                    0.65,
                    img_done_count,
                    len(rel_files),
                    "video",
                    f"准备分析视频 0/{len(videos_to_run)}",
                    extra={
                        "videoTotal": len(video_items),
                        "videoTargetTotal": video_target_total,
                        "videoSkipped": video_skipped_count,
                        "videoProcessed": 0,
                        "videoFailed": 0,
                        "imageTotal": len(image_items),
                        "imageTargetTotal": images_to_run_count,
                        "imageProcessed": img_done_count,
                        "imageActualProcessed": img_actual_done,
                        "imageSkipped": img_skipped_count,
                        "imageFailed": image_failed,
                        "thumbnailsGenerated": thumbs_count,
                        "checkpointsPublished": checkpoints_published,
                    },
                )
                t_vid_all = time.perf_counter()
                need_audio = video_backends.asr is not None
                resolve_local_v = getattr(transport, "resolve_local_read_path", None)

                with SessionWorkspace(base_tmp=base_tmp) as ws_root:
                    total_vids = len(videos_to_run)
                    prefetch_depth = max(1, min(int(eff_tuning.video_prefetch_workers), total_vids))
                    queue_depth = min(total_vids, max(prefetch_depth * 2, prefetch_depth + 4))
                    thumb_workers = max(1, int(eff_tuning.thumb_workers))

                    def _prepare_one_video(vit: MediaWorkItem) -> PreparedVideoInputs:
                        planned_sig = video_plan_by_key.get(
                            vit.media_key,
                            (tuple(sorted(video_stage_configs.keys())), run_vlm, need_audio),
                        )
                        p_stages, p_vlm, p_asr = planned_sig
                        audio_only = (not p_stages) and (not p_vlm) and p_asr and (video_backends.asr is not None)

                        def _prep_audio_only(src_file: Path) -> PreparedVideoInputs:
                            work_dir = ws_root / f"vp_{uuid.uuid4().hex[:12]}"
                            work_dir.mkdir(parents=True, exist_ok=True)
                            try:
                                probe = probe_video_ffprobe(
                                    src_file,
                                    timeout_seconds=min(float(eff_tuning.video_timeout_seconds), 60.0),
                                )
                                asr_res = None
                                if probe.has_audio:
                                    wav_path = extract_audio_wav_ffmpeg(
                                        src_file,
                                        work_dir / "audio_16k_mono.wav",
                                        timeout_seconds=float(eff_tuning.video_timeout_seconds),
                                    )
                                    if wav_path is not None and wav_path.is_file() and wav_path.stat().st_size > 0:
                                        asr_res = video_backends.asr.transcribe(wav_path)
                                return PreparedVideoInputs(
                                    src_video=src_file,
                                    work_dir=work_dir,
                                    probe=probe,
                                    keyframes=[],
                                    sharpness_scores=[],
                                    wav_path=None,
                                    asr_result=asr_res,
                                )
                            except BaseException:
                                shutil.rmtree(work_dir, ignore_errors=True)
                                raise

                        local_direct = resolve_local_v(vit.rel_path) if callable(resolve_local_v) else None
                        if local_direct is not None:
                            if audio_only:
                                return _prep_audio_only(local_direct)
                            return prepare_video_inputs(
                                local_direct,
                                ws_root,
                                tuning=eff_tuning,
                                need_audio=p_asr,
                                asr_backend=video_backends.asr if p_asr else None,
                            )
                        v_ext = Path(vit.rel_path).suffix.lower() or ".mp4"
                        temp_copy = ws_root / f"video_{vit.media_key[:16]}_{uuid.uuid4().hex[:6]}{v_ext}"
                        try:
                            transport.stream_to_file(vit.rel_path, temp_copy)
                            if audio_only:
                                return _prep_audio_only(temp_copy)
                            return prepare_video_inputs(
                                temp_copy,
                                ws_root,
                                tuning=eff_tuning,
                                need_audio=p_asr,
                                asr_backend=video_backends.asr if p_asr else None,
                            )
                        finally:
                            temp_copy.unlink(missing_ok=True)

                    with (
                        ThreadPoolExecutor(max_workers=prefetch_depth) as vpool,
                        ThreadPoolExecutor(max_workers=thumb_workers) as vthumb_pool,
                    ):
                        pending_futures: dict[int, Any] = {}
                        pending_thumb_futs: list[Any] = []
                        next_submit = 0

                        def _refill_prefetch() -> None:
                            nonlocal next_submit
                            while (
                                next_submit < total_vids
                                and len(pending_futures) < queue_depth
                                and (cancel_event is None or not cancel_event.is_set())
                            ):
                                pending_futures[next_submit] = vpool.submit(
                                    _prepare_one_video, videos_to_run[next_submit]
                                )
                                next_submit += 1

                        def _drain_video_thumbs(*, force: bool = False) -> None:
                            if force:
                                for tf in pending_thumb_futs:
                                    tf.result()
                                pending_thumb_futs.clear()
                                return
                            max_pending = thumb_workers * 4
                            if len(pending_thumb_futs) < max_pending:
                                return
                            keep: list[Any] = []
                            for idx_tf, tf in enumerate(pending_thumb_futs):
                                if tf.done() or idx_tf < (len(pending_thumb_futs) - thumb_workers * 2):
                                    tf.result()
                                else:
                                    keep.append(tf)
                            pending_thumb_futs[:] = keep

                        def _write_face_crop_task(
                            crop_bytes: bytes,
                            fk: str,
                            rel: str,
                            quality: int,
                            fsync_flag: bool,
                        ) -> None:
                            face_bytes = encode_webp_face_crop(crop_bytes, None, quality=quality)
                            pack_writer.add("faces", fk, face_bytes, captured_at_ms=0)
                            if not pack_only_thumbs:
                                write_bytes_atomic_fast(transport, rel, face_bytes, fsync=fsync_flag)

                        def _merge_single_video_result(
                            vit: MediaWorkItem,
                            vres: VideoAnalysisResult,
                            *,
                            ran_stages: Sequence[str] | None = None,
                            ran_vlm: bool = False,
                            ran_asr: bool = False,
                        ) -> None:
                            nonlocal processed_videos, items_since_checkpoint, thumbs_count
                            v_ext_path = to_external_path(meta.libraryId, vit.rel_path)
                            v_rec = media_records[v_ext_path]
                            processed_videos += 1
                            items_since_checkpoint += 1
                            dirty_tables.update(("media", "analysis_state", "fts", "feature_store"))
                            if vres.segment_embeddings:
                                dirty_tables.add("video_segment_embeddings")
                            if vres.faces:
                                dirty_tables.add("faces")
                            v_rec["syncTier"] = "PC_HIGH"
                            eff_ran = set(ran_stages if ran_stages is not None else video_stage_configs.keys())

                            if (
                                STAGE_OCR in eff_ran
                                and video_backends.ocr is not None
                                and eff_tuning.video_ocr_mode != "off"
                            ) or vres.ocr_text:
                                v_rec["ocrText"] = vres.ocr_text
                            if ran_vlm or vres.vlm_summary:
                                v_rec["vlmSummary"] = vres.vlm_summary
                            if STAGE_SCENE in eff_ran or vres.ai_labels:
                                v_rec["aiLabels"] = list(vres.ai_labels)
                                if vres.scene_type:
                                    v_rec["sceneType"] = vres.scene_type
                                if vres.media_domain:
                                    v_rec["mediaDomain"] = vres.media_domain
                                elif not ran_vlm:
                                    v_rec.pop("mediaDomain", None)
                            elif ran_vlm and vres.media_domain:
                                v_rec["mediaDomain"] = vres.media_domain
                            if ran_asr:
                                v_rec["asrText"] = vres.asr_text
                                if video_backends.asr is not None:
                                    v_rec["asrProviderId"] = str(
                                        getattr(video_backends.asr, "provider_id", "imported:asr:sensevoice_small_vad")
                                    )
                                    v_rec["asrModelVersion"] = int(
                                        getattr(video_backends.asr, "model_version", 1)
                                    )
                            if vres.quality_score is not None:
                                v_rec["qualityScore"] = float(vres.quality_score)

                            updated_seg_spaces = {seg.space_id for seg in vres.segment_embeddings}
                            if updated_seg_spaces:
                                dirty_tables.add("video_segment_embeddings")
                            if updated_seg_spaces:
                                stale_keys = [
                                    k
                                    for k in video_segs_by_key
                                    if k[0] == v_ext_path and k[1] in updated_seg_spaces
                                ]
                                for sk in stale_keys:
                                    video_segs_by_key.pop(sk, None)
                            for seg in vres.segment_embeddings:
                                seg_dict = seg.to_dict(
                                    codec_id=eff_tuning.embedding_codec,
                                    include_vector=False,
                                )
                                seg_dict["filePath"] = v_ext_path
                                seg_dict["mediaKey"] = vit.media_key
                                video_segs_by_key[
                                    (v_ext_path, seg.space_id, int(seg.segment_index))
                                ] = seg_dict
                                if seg.space_id and seg.space_id not in spaces_list:
                                    spaces_list.append(seg.space_id)

                            for det in vres.faces:
                                fk = _merge_detected_face(det, vit.media_key, v_ext_path)
                                if (
                                    fk is not None
                                    and det.crop_bytes is not None
                                    and eff_tuning.generate_thumbnails
                                ):
                                    pending_thumb_futs.append(
                                        vthumb_pool.submit(
                                            _write_face_crop_task,
                                            det.crop_bytes,
                                            fk,
                                            thumb_rel_path("faces", fk),
                                            int(eff_tuning.thumb_face_quality),
                                            bool(eff_tuning.thumbnail_fsync),
                                        )
                                    )
                                    thumbs_count += 1

                            replaced_kinds: set[str] = set()
                            if STAGE_FACE in eff_ran:
                                replaced_kinds.add("face")
                            if STAGE_OCR in eff_ran:
                                replaced_kinds.add("ocr")
                            if ran_asr:
                                replaced_kinds.add("asr")
                            if ran_vlm:
                                replaced_kinds.add("vlm")
                            existing_fs = feature_by_key.get((v_ext_path, TIMELINE_MARKERS_PLUGIN_ID))
                            feature_by_key[(v_ext_path, TIMELINE_MARKERS_PLUGIN_ID)] = _merge_timeline_markers_entry(
                                v_ext_path,
                                existing_fs,
                                vres.timeline_markers,
                                replaced_kinds,
                            )

                            asr_for_fts = str(v_rec.get("asrText") or vres.asr_text or "")
                            if not asr_for_fts and not ran_asr:
                                # Preserve historical ASR marker snippets if older snapshot omitted v_rec["asrText"]
                                prev_fs = feature_by_key.get((v_ext_path, TIMELINE_MARKERS_PLUGIN_ID))
                                if prev_fs and isinstance(prev_fs.get("dataJson"), str):
                                    try:
                                        asr_for_fts = "\n".join(
                                            str(m.get("label") or "")
                                            for m in json.loads(prev_fs["dataJson"])
                                            if isinstance(m, Mapping) and m.get("kind") == "asr" and m.get("label")
                                        )
                                    except Exception:
                                        pass

                            merged_v_fts = build_media_fts_text(
                                ocr_text=str(v_rec.get("ocrText") or ""),
                                asr_text=asr_for_fts,
                                vlm_summary=str(v_rec.get("vlmSummary") or ""),
                                ai_labels=list(v_rec.get("aiLabels") or ()),
                                scene_type=v_rec.get("sceneType"),
                                media_domain=v_rec.get("mediaDomain"),
                            )
                            if merged_v_fts:
                                fts_by_path[v_ext_path] = {
                                    "filePath": v_ext_path,
                                    "ftsText": merged_v_fts,
                                }
                            elif vres.fts_text:
                                fts_by_path[v_ext_path] = {
                                    "filePath": v_ext_path,
                                    "ftsText": vres.fts_text,
                                }

                            for sid_ran in eff_ran:
                                st_cfg = video_stage_configs.get(sid_ran)
                                if st_cfg is not None:
                                    analysis_by_key[(v_ext_path, st_cfg.stage_id)] = {
                                        "filePath": v_ext_path,
                                        "stageId": st_cfg.stage_id,
                                        "providerId": st_cfg.provider_id,
                                        "modelVersion": st_cfg.model_version,
                                        "syncTier": "PC_HIGH",
                                    }

                            if eff_tuning.generate_thumbnails and vres.cover_frame_bytes_grid:
                                pack_writer.add(
                                    "grid",
                                    vit.media_key,
                                    vres.cover_frame_bytes_grid,
                                    captured_at_ms=captured_at_by_media_key.get(vit.media_key, 0),
                                )
                                if not pack_only_thumbs:
                                    pending_thumb_futs.append(
                                        vthumb_pool.submit(
                                            write_bytes_atomic_fast,
                                            transport,
                                            thumb_rel_path("grid", vit.media_key),
                                            vres.cover_frame_bytes_grid,
                                            fsync=eff_tuning.thumbnail_fsync,
                                        )
                                    )
                                thumbs_count += 1
                            if eff_tuning.generate_thumbnails and vres.cover_frame_bytes_preview:
                                pending_thumb_futs.append(
                                    vthumb_pool.submit(
                                        write_bytes_atomic_fast,
                                        transport,
                                        thumb_rel_path("preview", vit.media_key),
                                        vres.cover_frame_bytes_preview,
                                        fsync=eff_tuning.thumbnail_fsync,
                                    )
                                )
                                thumbs_count += 1

                        def _record_video_prep_error(vit: MediaWorkItem, exc: BaseException) -> None:
                            nonlocal failed_videos
                            failed_videos += 1
                            detail = f"{type(exc).__name__}: {str(exc)[:120]}" if str(exc) else type(exc).__name__
                            _record_failure(vit.media_key, vit.rel_path, "video:prepare", detail)
                            logger.warning(
                                "Video prepare skipped for mediaKey=%s: %s",
                                vit.media_key[:12],
                                detail,
                            )

                        _refill_prefetch()
                        target_frames = max(6, min(int(batch_cfg.batch_size), 16))
                        max_videos_per_batch = 4
                        v_cursor = 0

                        try:
                            while v_cursor < total_vids:
                                if cancel_event is not None and cancel_event.is_set():
                                    break
                                _refill_prefetch()

                                batch_vits: list[MediaWorkItem] = []
                                batch_preps: list[PreparedVideoInputs] = []
                                batch_frames = 0
                                batch_sig: tuple[tuple[str, ...], bool, bool] | None = None

                                # Await at least 1 valid prepared video
                                while v_cursor < total_vids:
                                    if cancel_event is not None and cancel_event.is_set():
                                        break
                                    if v_cursor not in pending_futures:
                                        _refill_prefetch()
                                        if v_cursor not in pending_futures:
                                            break
                                    fut = pending_futures.pop(v_cursor)
                                    vit = videos_to_run[v_cursor]
                                    v_cursor += 1
                                    _refill_prefetch()
                                    try:
                                        prep = fut.result()
                                    except Exception as exc:
                                        _record_video_prep_error(vit, exc)
                                        continue
                                    batch_sig = video_plan_by_key.get(
                                        vit.media_key,
                                        (tuple(sorted(video_stage_configs.keys())), run_vlm, need_audio),
                                    )
                                    batch_vits.append(vit)
                                    batch_preps.append(prep)
                                    batch_frames += len(prep.keyframes)
                                    break

                                if not batch_preps or batch_sig is None:
                                    continue

                                b_stages, b_vlm, b_asr = batch_sig
                                is_audio_only_batch = (not b_stages) and (not b_vlm) and b_asr

                                # Greedily coalesce contiguous already-ready (or nearly-ready) videos into micro-batch
                                wait_limit = min(4, prefetch_depth)
                                while (
                                    not is_audio_only_batch
                                    and v_cursor < total_vids
                                    and len(batch_preps) < max_videos_per_batch
                                    and batch_frames < target_frames
                                    and v_cursor in pending_futures
                                    and (cancel_event is None or not cancel_event.is_set())
                                ):
                                    nxt_vit_cand = videos_to_run[v_cursor]
                                    nxt_sig = video_plan_by_key.get(
                                        nxt_vit_cand.media_key,
                                        (tuple(sorted(video_stage_configs.keys())), run_vlm, need_audio),
                                    )
                                    if nxt_sig != batch_sig:
                                        break
                                    nxt_fut = pending_futures[v_cursor]
                                    try:
                                        if nxt_fut.done():
                                            nxt_prep = nxt_fut.result()
                                        elif len(batch_preps) < wait_limit:
                                            nxt_prep = nxt_fut.result(timeout=0.25)
                                        else:
                                            break
                                    except FuturesTimeoutError:
                                        break
                                    except Exception as exc:
                                        pending_futures.pop(v_cursor, None)
                                        nxt_vit = videos_to_run[v_cursor]
                                        v_cursor += 1
                                        _refill_prefetch()
                                        _record_video_prep_error(nxt_vit, exc)
                                        continue

                                    if len(batch_preps) >= 2 and (batch_frames + len(nxt_prep.keyframes)) > (target_frames + 4):
                                        break
                                    pending_futures.pop(v_cursor, None)
                                    nxt_vit = videos_to_run[v_cursor]
                                    v_cursor += 1
                                    _refill_prefetch()
                                    batch_vits.append(nxt_vit)
                                    batch_preps.append(nxt_prep)
                                    batch_frames += len(nxt_prep.keyframes)

                                start_num = processed_videos + 1
                                end_num = min(total_vids, processed_videos + len(batch_preps))
                                _emit(
                                    0.65 + 0.25 * (max(0, v_cursor - len(batch_preps)) / float(total_vids)),
                                    img_done_count + processed_videos,
                                    len(rel_files),
                                    "video",
                                    f"正在微批分析视频 {start_num}–{end_num}/{total_vids}（{len(batch_preps)} 条 / {batch_frames} 帧）",
                                    extra={
                                        "videoTotal": len(video_items),
                                        "videoTargetTotal": video_target_total,
                                        "videoSkipped": video_skipped_count,
                                        "videoProcessed": processed_videos,
                                        "videoFailed": failed_videos,
                                        "imageTotal": len(image_items),
                                        "imageTargetTotal": images_to_run_count,
                                        "imageProcessed": img_done_count,
                                        "imageActualProcessed": img_actual_done,
                                        "imageSkipped": img_skipped_count,
                                        "imageFailed": image_failed,
                                        "thumbnailsGenerated": thumbs_count,
                                        "checkpointsPublished": checkpoints_published,
                                    },
                                )

                                if is_audio_only_batch:
                                    for a_vit, a_prep in zip(batch_vits, batch_preps):
                                        try:
                                            asr_obj = a_prep.asr_result
                                            asr_txt = str(asr_obj.text or "").strip() if asr_obj is not None else ""
                                            asr_markers = [
                                                TimelineMarker(
                                                    timestamp_ms=max(0, int(seg.start_ms)),
                                                    kind="asr",
                                                    label=seg.text.strip()[:80],
                                                )
                                                for seg in (asr_obj.segments if asr_obj is not None else ())
                                                if seg.text.strip()
                                            ]
                                            a_res = VideoAnalysisResult(
                                                asr_text=asr_txt,
                                                timeline_markers=asr_markers,
                                                has_audio=a_prep.probe.has_audio,
                                                duration_ms=a_prep.probe.duration_ms,
                                            )
                                            _merge_single_video_result(
                                                a_vit,
                                                a_res,
                                                ran_stages=(),
                                                ran_vlm=False,
                                                ran_asr=True,
                                            )
                                        finally:
                                            a_prep.cleanup()
                                else:
                                    eff_vid_backends = _filtered_video_backends(
                                        video_backends,
                                        b_stages,
                                        need_vlm=b_vlm,
                                        need_asr=b_asr,
                                    )
                                    try:
                                        batch_results = analyze_prepared_videos_batch(
                                            batch_preps,
                                            eff_vid_backends,
                                            media_keys=[it.media_key for it in batch_vits],
                                            batch_config=batch_cfg,
                                            tuning=eff_tuning,
                                            embedding_codec=eff_tuning.embedding_codec,
                                            cleanup_on_error=False,
                                        )
                                    except Exception:
                                        for b_vit, b_prep in zip(batch_vits, batch_preps):
                                            try:
                                                b_res = analyze_prepared_video(
                                                    b_prep,
                                                    eff_vid_backends,
                                                    media_key=b_vit.media_key,
                                                    batch_config=batch_cfg,
                                                    tuning=eff_tuning,
                                                    embedding_codec=eff_tuning.embedding_codec,
                                                )
                                                _merge_single_video_result(
                                                    b_vit,
                                                    b_res,
                                                    ran_stages=b_stages,
                                                    ran_vlm=b_vlm,
                                                    ran_asr=b_asr,
                                                )
                                            except Exception as exc:
                                                failed_videos += 1
                                                detail = f"{type(exc).__name__}: {str(exc)[:120]}" if str(exc) else type(exc).__name__
                                                _record_failure(b_vit.media_key, b_vit.rel_path, "video:analyze", detail)
                                                logger.warning(
                                                    "Video processing skipped for mediaKey=%s: %s",
                                                    b_vit.media_key[:12],
                                                    detail,
                                                )
                                    else:
                                        for b_vit, b_res in zip(batch_vits, batch_results, strict=True):
                                            _merge_single_video_result(
                                                b_vit,
                                                b_res,
                                                ran_stages=b_stages,
                                                ran_vlm=b_vlm,
                                                ran_asr=b_asr,
                                            )

                                _drain_video_thumbs(force=False)
                                _maybe_heartbeat()
                                if (
                                    eff_tuning.checkpoint_interval > 0
                                    and items_since_checkpoint >= eff_tuning.checkpoint_interval
                                    and (cancel_event is None or not cancel_event.is_set())
                                ):
                                    _drain_video_thumbs(force=True)
                                    _publish_current_snapshot(is_checkpoint=True)

                                stage_states["video"]["completed"] = processed_videos
                                stage_states["video"]["durationMs"] = round((time.perf_counter() - t_vid_all) * 1000.0, 1)
                                frac = 0.65 + 0.25 * (v_cursor / float(total_vids))
                                last_vit = batch_vits[-1]
                                _emit(
                                    frac,
                                    img_done_count + processed_videos,
                                    len(rel_files),
                                    "video",
                                    f"视频分析 {processed_videos}/{total_vids}",
                                    extra={
                                        "videoTotal": len(video_items),
                                        "videoTargetTotal": video_target_total,
                                        "videoSkipped": video_skipped_count,
                                        "videoProcessed": processed_videos,
                                        "videoFailed": failed_videos,
                                        "imageTotal": len(image_items),
                                        "imageTargetTotal": images_to_run_count,
                                        "imageProcessed": img_done_count,
                                        "imageActualProcessed": img_actual_done,
                                        "imageSkipped": img_skipped_count,
                                        "imageFailed": image_failed,
                                        "thumbnailsGenerated": thumbs_count,
                                        "checkpointsPublished": checkpoints_published,
                                    },
                                    event=(
                                        f"视频微批（{len(batch_vits)} 条）完成（{processed_videos}/{total_vids}）"
                                        if len(batch_vits) > 1
                                        else f"视频 #{last_vit.media_key[:8]} 分析完成（{processed_videos}/{total_vids}）"
                                    ),
                                )
                        finally:
                            _drain_video_thumbs(force=True)
                            for leftover_fut in pending_futures.values():
                                if not leftover_fut.cancel():
                                    try:
                                        leftover_prep = leftover_fut.result(timeout=5.0)
                                        if hasattr(leftover_prep, "cleanup"):
                                            leftover_prep.cleanup()
                                    except Exception:
                                        pass
                stage_states["video"]["status"] = (
                    "paused" if (cancel_event is not None and cancel_event.is_set()) else "done"
                )
        elif video_items:
            stage_states["video"]["status"] = "skipped"

        was_paused = bool(cancel_event is not None and cancel_event.is_set())
        processed_total = img_done_count + processed_videos
        stage_states["publish"]["status"] = "active"
        t_pub = time.perf_counter()
        _emit(
            0.93 if not was_paused else max(0.2, min(0.95, float(last_lease_state[0]))),
            processed_total,
            len(rel_files),
            "publish",
            "正在保存已暂停进度并发布快照…" if was_paused else "正在原子发布快照并合并手机增量…",
        )

        manifest = _publish_current_snapshot(is_checkpoint=False)

        stage_states["publish"].update(
            {
                "status": "done",
                "completed": manifest.mediaCount,
                "total": manifest.mediaCount,
                "durationMs": round((time.perf_counter() - t_pub) * 1000.0, 1),
            }
        )
        final_frac = max(0.0, min(1.0, float(last_lease_state[0]))) if was_paused else 1.0
        final_label = (
            f"已暂停并保存进度（已完成 {processed_total} 项，下次点增量扫描可继续）"
            if was_paused
            else f"快照发布完成（共 {manifest.mediaCount} 项媒体，忽略 {ignored_total} 项）"
        )
        _emit(
            final_frac,
            processed_total,
            len(rel_files),
            "publish",
            final_label,
            extra={
                "paused": was_paused,
                "imageTotal": len(image_items),
                "imageTargetTotal": images_to_run_count,
                "imageProcessed": img_done_count,
                "imageActualProcessed": img_actual_done,
                "imageSkipped": img_skipped_count,
                "imageFailed": image_failed,
                "videoTotal": len(video_items),
                "videoTargetTotal": video_target_total,
                "videoSkipped": video_skipped_count,
                "videoProcessed": processed_videos,
                "videoFailed": failed_videos,
                "ignoredCount": ignored_total,
                "ignoredByNomedia": ignored_by_nomedia,
                "ignoredByRule": ignored_by_rule,
                "thumbnailsGenerated": thumbs_count,
                "checkpointsPublished": checkpoints_published,
            },
            event=f"快照已原子发布（媒体 {manifest.mediaCount} · 缩略图 {thumbs_count}"
            + (" · 已暂停" if was_paused else "")
            + "）",
        )
        if progress_callback is not None:
            progress_callback(final_frac, processed_total, len(rel_files), "paused" if was_paused else "published")

        return {
            "libraryId": meta.libraryId,
            "mode": mode,
            "snapshotVersion": manifest.snapshotVersion,
            "mediaCount": manifest.mediaCount,
            "processedCount": processed_total,
            "paused": was_paused,
            "imageFailed": image_failed,
            "videoFailed": failed_videos,
            "checkpointsPublished": checkpoints_published,
            "recentFailures": list(recent_failures[-25:]),
            "extScheme": EXT_SCHEME,
        }


def run_compact_command(
    library_root: Path | str,
    *,
    owner_id: str | None = None,
    owner_name: str | None = None,
    ttl_ms: int = DEFAULT_LEASE_TTL_MS,
    prune_loose: bool = False,
) -> dict[str, Any]:
    transport, library_alias = open_library_transport(library_root)
    meta = _ensure_library_metadata(transport, library_alias)
    eff_owner_id = owner_id or f"pc-compact-{uuid.uuid4().hex[:8]}"
    eff_owner_name = owner_name or _default_owner_name()
    lease_mgr = LeaseManager(transport, ttl_ms=ttl_ms)

    with lease_mgr.lease_session("compact", eff_owner_id, eff_owner_name):
        compactor = Compactor(transport, library_id=meta.libraryId)
        result = compactor.compact_and_publish()
        active_media_keys = {
            str(m.get("mediaKey")).lower()
            for m in result.payload.media
            if m.get("mediaKey") and not m.get("isTrashed")
        }
        active_face_keys = {
            str(f.get("faceKey")).lower()
            for f in result.payload.faces
            if f.get("faceKey")
        }
        captured_by_key = {
            str(m.get("mediaKey")).lower(): int(m.get("capturedAtMs") or m.get("modifiedAtMs") or 0)
            for m in result.payload.media
            if m.get("mediaKey")
        }
        pack_manifest = pack_existing_thumbs(
            transport,
            meta.libraryId,
            active_media_keys=active_media_keys or None,
            active_face_keys=active_face_keys or None,
            media_captured_at_by_key=captured_by_key,
            prune_loose=prune_loose,
        )
        return {
            "libraryId": meta.libraryId,
            "snapshotVersion": result.manifest.snapshotVersion,
            "mediaCount": result.manifest.mediaCount,
            "compactedPatches": len(result.compacted_patches),
            "appliedDeltaOps": result.applied_delta_ops,
            "thumbPackVersion": pack_manifest.packVersion,
            "thumbPacks": len(pack_manifest.packs),
        }


def run_pack_thumbs_command(
    library_root: Path | str,
    *,
    target_mb: int = 32,
    rebuild: bool = False,
    prune_loose: bool = False,
    owner_id: str | None = None,
    owner_name: str | None = None,
    ttl_ms: int = DEFAULT_LEASE_TTL_MS,
) -> dict[str, Any]:
    transport, library_alias = open_library_transport(library_root)
    meta = _ensure_library_metadata(transport, library_alias)
    eff_owner_id = owner_id or f"pc-pack-thumbs-{uuid.uuid4().hex[:8]}"
    eff_owner_name = owner_name or _default_owner_name()
    lease_mgr = LeaseManager(transport, ttl_ms=ttl_ms)

    with lease_mgr.lease_session("pack-thumbs", eff_owner_id, eff_owner_name):
        active_media_keys: set[str] | None = None
        active_face_keys: set[str] | None = None
        captured_by_key: dict[str, int] = {}
        try:
            comp_payload, _prev = Compactor(transport, library_id=meta.libraryId).load_current_snapshot()
            if comp_payload is not None and comp_payload.media:
                active_media_keys = {
                    str(m.get("mediaKey")).lower()
                    for m in comp_payload.media
                    if m.get("mediaKey") and not m.get("isTrashed")
                }
                active_face_keys = {
                    str(f.get("faceKey")).lower()
                    for f in comp_payload.faces
                    if f.get("faceKey")
                }
                captured_by_key = {
                    str(m.get("mediaKey")).lower(): int(m.get("capturedAtMs") or m.get("modifiedAtMs") or 0)
                    for m in comp_payload.media
                    if m.get("mediaKey")
                }
        except Exception:
            logger.debug("Skipping active key filter during pack-thumbs", exc_info=True)
        manifest = pack_existing_thumbs(
            transport,
            meta.libraryId,
            target_pack_bytes=max(1, int(target_mb)) * 1024 * 1024,
            active_media_keys=active_media_keys,
            active_face_keys=active_face_keys,
            media_captured_at_by_key=captured_by_key,
            force_rebuild=rebuild,
            prune_loose=prune_loose,
        )
        return {
            "libraryId": meta.libraryId,
            "packVersion": manifest.packVersion,
            "packs": len(manifest.packs),
            "entries": sum(p.entryCount for p in manifest.packs),
            "totalBytes": sum(p.packBytes for p in manifest.packs),
        }


def build_serve_server(
    *,
    host: str = DEFAULT_LAN_HOST,
    port: int = DEFAULT_LAN_PORT,
    device: str = "cpu",
    config_path: Path | str | None = None,
    static_dir: Path | str | None = None,
    upload_ttl_seconds: float = 120.0,
    base_tmp: Path | str | None = None,
    no_console: bool = False,
    backends: PipelineBackends | None = None,
    text_packages: Mapping[str, bytes | Path] | None = None,
    model_dir: Path | str | None = None,
    semantic_model: str | None = None,
    tag_translations_csv: Path | str | None = None,
    auto_load_models: bool = False,
    run_scans_inline: bool = False,
    on_shutdown_request: Callable[[], None] | None = None,
) -> Any:
    eff_text_packages: dict[str, bytes | Path] = dict(text_packages or {})
    runtime_state: dict[str, Any] = {
        "backends": backends,
        "text_packages": eff_text_packages,
        "loaded": [],
        "skipped": [],
        "modelDir": str(Path(model_dir).expanduser().resolve(strict=False)) if model_dir is not None else "",
        "availableProviders": [],
    }
    if backends is not None:
        eff_backends = backends
    elif auto_load_models or model_dir is not None:
        from localalbum_scanner.onnx_backends import load_local_onnx_backends

        saved_selected: dict[str, str] = {}
        saved_disabled: set[str] = set()
        if config_path is not None and Path(config_path).is_file():
            try:
                raw_cfg = json.loads(Path(config_path).read_text(encoding="utf-8"))
                m_cfg = raw_cfg.get("models") if isinstance(raw_cfg, Mapping) else None
                if isinstance(m_cfg, Mapping):
                    for sk, sv in (m_cfg.get("slots") or {}).items():
                        if not isinstance(sv, Mapping):
                            continue
                        if not bool(sv.get("enabled", True)):
                            saved_disabled.add(str(sk))
                        elif str(sv.get("modelId") or sv.get("providerId") or "").strip():
                            saved_selected[str(sk)] = str(
                                sv.get("modelId") or sv.get("providerId")
                            ).strip()
                    a_cfg = m_cfg.get("asr") or {}
                    if isinstance(a_cfg, Mapping):
                        if not bool(a_cfg.get("enabled", True)):
                            saved_disabled.add("asr")
                        elif str(a_cfg.get("model") or "").strip():
                            saved_selected["asr"] = str(a_cfg["model"]).strip()
            except Exception:
                pass

        loaded_bundle = load_local_onnx_backends(
            model_dir=model_dir,
            device=device,
            semantic_model=semantic_model,
            selected_models=saved_selected or None,
            disabled_slots=saved_disabled or None,
            tag_translations_path=tag_translations_csv,
        )
        eff_backends = loaded_bundle.backends
        for sp_id, pkg_path in loaded_bundle.text_packages.items():
            eff_text_packages.setdefault(sp_id, pkg_path)
        runtime_state["backends"] = eff_backends
        runtime_state["text_packages"] = eff_text_packages
        runtime_state["loaded"] = list(loaded_bundle.loaded)
        runtime_state["skipped"] = list(loaded_bundle.skipped)
        runtime_state["modelDir"] = loaded_bundle.model_dir
        runtime_state["availableProviders"] = list(loaded_bundle.available_providers)
        for item in loaded_bundle.loaded:
            logger.info(
                "Loaded offline ONNX model slot=%s modelId=%s providers=%s",
                item.get("slot"),
                item.get("modelId"),
                item.get("providers"),
            )
        for item in loaded_bundle.skipped:
            logger.info("Skipped model package %s: %s", item.get("package"), item.get("reason"))
    else:
        eff_backends = None

    lan_cfg = LanServerConfig(
        host=host,
        port=port,
        device=device,
        upload_ttl_seconds=upload_ttl_seconds,
        base_tmp=Path(base_tmp) if base_tmp is not None else None,
    )
    lan_svc = LanUpgradeService(
        config=lan_cfg,
        backends=eff_backends,
        text_packages=eff_text_packages or None,
    )
    if no_console:
        return create_lan_http_server(lan_svc, host=host, port=port)

    eff_base_tmp = Path(base_tmp) if base_tmp is not None else None

    def _console_scan_runner(
        job_req: dict[str, Any],
        update_progress: Callable[..., None],
    ) -> dict[str, Any]:
        mode = str(job_req.get("mode") or "incremental").strip().lower()
        target_lib_id = job_req.get("libraryId")
        target_lib_path = job_req.get("libraryPath")
        libraries = list(job_req.get("libraries") or [])

        target_entries: list[tuple[Path | str, str]] = []

        def _entry_from_raw(raw_p: str, raw_alias: str | None) -> tuple[Path | str, str]:
            if is_smb_uri(raw_p):
                return raw_p, (raw_alias or raw_p.rstrip("/").rsplit("/", 1)[-1] or raw_p)
            p = Path(raw_p)
            return p, (raw_alias or p.name or str(p))

        if target_lib_id:
            matched = next(
                (lib for lib in libraries if str(lib.get("id")) == str(target_lib_id)),
                None,
            )
            if matched is None or not matched.get("path"):
                raise ValueError(f"Registered library not found: {target_lib_id!r}")
            target_entries.append(
                _entry_from_raw(str(matched["path"]), str(matched.get("alias") or "").strip() or None)
            )
        elif target_lib_path:
            target_entries.append(_entry_from_raw(str(target_lib_path), None))
        else:
            for lib in libraries:
                raw_p = lib.get("path")
                if raw_p:
                    target_entries.append(
                        _entry_from_raw(str(raw_p), str(lib.get("alias") or "").strip() or None)
                    )

        if not target_entries:
            update_progress(1.0, 0, 0, mode, {"phaseLabel": "尚未添加便携库目录"})
            return {"processedCount": 0, "totalCount": 0}

        ignore_dirs = (
            frozenset(str(d) for d in job_req["ignoreDirNames"] if str(d).strip())
            if "ignoreDirNames" in job_req
            else None
        )
        ignore_pats = (
            [str(p) for p in job_req["ignorePatterns"] if str(p).strip()]
            if "ignorePatterns" in job_req
            else None
        )
        respect_nm = bool(job_req.get("respectNomedia", True))
        models_cfg = job_req.get("models") or {}
        eff_device = str(models_cfg.get("device") or device or "cpu")
        scan_over = job_req.get("scan") if isinstance(job_req.get("scan"), Mapping) else {}
        tuning_cfg = ScanTuningConfig.from_dict(scan_over)
        batch_cfg = BatchConfig.resolve(
            eff_device,
            tuning_cfg.image_batch_size,
            tuning_cfg.ocr_batch_size,
        )
        cancel_ev = job_req.get("_cancelEvent")
        force_stages_req = job_req.get("forceStages")
        eff_run_vlm = False

        total_libs = len(target_entries)
        total_processed = 0
        total_media = 0
        any_paused = False

        for idx, (root_path, lib_alias) in enumerate(target_entries):
            if cancel_ev is not None and cancel_ev.is_set():
                any_paused = True
                break
            def _lib_detail_progress(
                frac: float,
                lib_proc: int,
                lib_total: int,
                stage: str | None = None,
                details: dict[str, Any] | None = None,
            ) -> None:
                overall = (idx + max(0.0, min(1.0, float(frac)))) / float(total_libs)
                merged = dict(details or {})
                merged["currentLibraryAlias"] = lib_alias
                merged["currentLibraryIndex"] = idx + 1
                merged["totalLibraries"] = total_libs
                update_progress(
                    overall,
                    total_processed + lib_proc,
                    total_media + lib_total,
                    stage or mode,
                    merged,
                )

            if mode == "compact":
                _lib_detail_progress(
                    0.15,
                    0,
                    0,
                    "compact",
                    {
                        "phaseLabel": f"正在合并「{lib_alias}」增量 deltas 与手机补丁…",
                        "stages": [
                            {"id": "compact", "label": "快照压缩与增量合并", "status": "active", "completed": 0, "total": 1, "durationMs": 0.0, "modelName": ""},
                        ],
                        "event": f"开始压缩便携库「{lib_alias}」",
                    },
                )
                t_cmp = time.perf_counter()
                summary = run_compact_command(root_path)
                lib_media = int(summary.get("mediaCount", 0))
                applied_ops = int(summary.get("appliedDeltaOps", 0))
                compacted_patches = int(summary.get("compactedPatches", 0))
                lib_proc = applied_ops + compacted_patches
                total_media += lib_media
                total_processed += lib_proc
                _lib_detail_progress(
                    1.0,
                    lib_proc,
                    lib_media,
                    "compact",
                    {
                        "phaseLabel": f"压缩完成：合并 {applied_ops} 条增量、{compacted_patches} 个补丁",
                        "stages": [
                            {
                                "id": "compact",
                                "label": "快照压缩与增量合并",
                                "status": "done",
                                "completed": lib_proc,
                                "total": max(lib_proc, 1),
                                "durationMs": round((time.perf_counter() - t_cmp) * 1000.0, 1),
                                "modelName": "",
                            },
                        ],
                        "event": f"「{lib_alias}」快照压缩完成（媒体 {lib_media} · 增量 {applied_ops} · 补丁 {compacted_patches}）",
                    },
                )
            else:
                summary = run_scan_command(
                    root_path,
                    mode=mode,
                    device=eff_device,
                    batch_config=batch_cfg,
                    tuning=tuning_cfg,
                    cancel_event=cancel_ev,
                    run_vlm=eff_run_vlm,
                    backends=runtime_state["backends"],
                    text_packages=runtime_state["text_packages"] or None,
                    base_tmp=eff_base_tmp,
                    ignore_dir_names=ignore_dirs,
                    ignore_patterns=ignore_pats,
                    respect_nomedia=respect_nm,
                    detail_callback=_lib_detail_progress,
                    force_stages=force_stages_req,
                )
                total_media += int(summary.get("mediaCount", 0))
                total_processed += int(summary.get("processedCount", 0))
                if summary.get("paused") or (cancel_ev is not None and cancel_ev.is_set()):
                    any_paused = True
                    break
                update_progress(
                    (idx + 1) / float(total_libs),
                    total_processed,
                    total_media,
                    "publish",
                )

        return {"processedCount": total_processed, "totalCount": total_media, "paused": any_paused}

    def _reload_offline_models(models_cfg: dict[str, Any]) -> dict[str, Any]:
        from localalbum_scanner.onnx_backends import load_local_onnx_backends

        req_dir = str(models_cfg.get("modelDir") or "").strip() or runtime_state["modelDir"] or None
        req_dev = str(models_cfg.get("device") or device or "cpu").strip().lower()
        req_csv = (
            str(models_cfg.get("tagTranslationsCsv") or "").strip()
            or (str(tag_translations_csv) if tag_translations_csv is not None else None)
        )
        slots_cfg = models_cfg.get("slots") or {}
        selected_map: dict[str, str] = {}
        disabled_set: set[str] = set()
        for slot_key, slot_val in slots_cfg.items():
            if not isinstance(slot_val, Mapping):
                continue
            if not bool(slot_val.get("enabled", True)):
                disabled_set.add(str(slot_key))
                continue
            chosen_id = str(slot_val.get("modelId") or slot_val.get("providerId") or "").strip()
            if chosen_id:
                selected_map[str(slot_key)] = chosen_id
        asr_cfg = models_cfg.get("asr") or {}
        if not bool(asr_cfg.get("enabled", True)):
            disabled_set.add("asr")
        elif str(asr_cfg.get("model") or "").strip():
            selected_map["asr"] = str(asr_cfg["model"]).strip()

        export_tc = bool((models_cfg.get("textCompanion") or {}).get("exportEnabled", True))
        bundle = load_local_onnx_backends(
            model_dir=req_dir,
            device=req_dev,
            selected_models=selected_map or None,
            disabled_slots=disabled_set or None,
            tag_translations_path=req_csv,
            export_text_companion=export_tc,
        )
        lan_svc.swap_backends(bundle.backends, bundle.text_packages or None, device=req_dev)
        runtime_state["backends"] = bundle.backends
        runtime_state["text_packages"] = dict(bundle.text_packages)
        runtime_state["loaded"] = list(bundle.loaded)
        runtime_state["skipped"] = list(bundle.skipped)
        runtime_state["modelDir"] = bundle.model_dir
        runtime_state["availableProviders"] = list(bundle.available_providers)
        if console_ref:
            _apply_console_scan_settings(console_ref[0].get_scan_settings())
        logger.info(
            "Hot-reloaded offline ONNX models: loaded=%d skipped=%d device=%s",
            len(bundle.loaded),
            len(bundle.skipped),
            req_dev,
        )
        return {
            "modelDir": bundle.model_dir,
            "loaded": list(bundle.loaded),
            "skipped": list(bundle.skipped),
            "availableProviders": list(bundle.available_providers),
        }

    console_ref: list[Any] = []

    def _apply_console_scan_settings(settings_dict: Mapping[str, Any] | None = None) -> None:
        if not console_ref:
            return
        lan_svc.set_batch_config(console_ref[0].resolved_batch_config())
        try:
            from localalbum_scanner.onnx_backends import apply_tuning_to_backends

            raw_cfg = settings_dict if settings_dict is not None else console_ref[0].get_scan_settings()
            apply_tuning_to_backends(
                runtime_state["backends"],
                ScanTuningConfig.from_dict(raw_cfg),
            )
        except Exception:
            logger.debug("Failed to apply tuning settings to runtime backends", exc_info=True)

    console_cfg = WebConsoleConfig(
        host=host,
        port=port,
        config_path=Path(config_path) if config_path is not None else None,
        static_dir=Path(static_dir) if static_dir is not None else None,
        run_scans_inline=run_scans_inline,
    )
    console_svc = WebConsoleService(
        config=console_cfg,
        scan_runner=_console_scan_runner,
        on_models_reload=_reload_offline_models if backends is None else None,
        model_status_provider=lambda: {
            "loaded": list(runtime_state["loaded"]),
            "skipped": list(runtime_state["skipped"]),
            "modelDir": runtime_state["modelDir"],
            "availableProviders": list(runtime_state["availableProviders"]),
        },
        initial_model_dir=runtime_state["modelDir"] or None,
        initial_device=device,
        on_scan_settings=_apply_console_scan_settings,
        on_shutdown_request=on_shutdown_request,
    )
    console_ref.append(console_svc)
    _apply_console_scan_settings(console_svc.get_scan_settings())
    return create_combined_http_server(lan_svc, console_svc, host=host, port=port)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="localalbum-scanner",
        description="LocalAlbum PC companion scanner, compactor, and LAN/console server",
    )
    parser.add_argument(
        "--tmp-dir",
        default=None,
        help="Optional override base directory for SessionWorkspace temp directories",
    )
    parser.add_argument(
        "--log-level",
        default="INFO",
        choices=["DEBUG", "INFO", "WARNING", "ERROR"],
        help="Logging verbosity",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    p_scan = sub.add_parser("scan", help="Scan a portable library root and publish snapshot")
    p_scan.add_argument("--library", required=True, help="Path to portable library root")
    p_scan.add_argument(
        "--mode",
        default="incremental",
        choices=["full", "incremental", "stage-upgrade"],
        help="Scan mode",
    )
    p_scan.add_argument(
        "--device",
        default="cpu",
        choices=["cuda", "directml", "mps", "cpu"],
        help="AI inference device",
    )
    p_scan.add_argument("--owner-id", default=None, help="Lease owner device ID")
    p_scan.add_argument("--owner-name", default=None, help="Lease owner display name")
    p_scan.add_argument("--ttl-ms", type=int, default=DEFAULT_LEASE_TTL_MS)
    p_scan.add_argument("--run-vlm", action="store_true", help="Run VLM captioning if configured")
    p_scan.add_argument(
        "--no-thumbnails",
        action="store_true",
        help="Skip pre-generating .localalbum/thumbs WebP thumbnails during scan",
    )
    p_scan.add_argument(
        "--model-dir",
        default=None,
        help="Directory containing local offline ONNX model packages (*.zip or unpacked)",
    )
    p_scan.add_argument(
        "--semantic-model",
        default=None,
        help="Preferred semantic modelId when multiple CLIP packages exist",
    )
    p_scan.add_argument(
        "--tag-translations",
        default=None,
        help="Optional local static EN->ZH Danbooru tag translation CSV path",
    )
    p_scan.add_argument(
        "--no-models",
        action="store_true",
        help="Skip auto-loading local offline ONNX models",
    )
    p_scan.add_argument(
        "--preset",
        default="balanced",
        choices=["fast", "balanced", "deep"],
        help="Scan speed/quality preset",
    )
    p_scan.add_argument(
        "--embedding-codec",
        default=None,
        choices=["sq8-v1", "float32-le"],
        help="Semantic embedding storage codec (default sq8-v1 from preset)",
    )
    p_scan.add_argument(
        "--force-stages",
        default=None,
        help="Comma-separated stage IDs to force re-run (e.g. scene,ocr,asr)",
    )
    p_scan.add_argument(
        "--pack-only-thumbs",
        action="store_true",
        help="Write faces/grid thumbnails only into .localalbum/thumbs/packs/ (skip loose files)",
    )

    p_compact = sub.add_parser("compact", help="Compact patches/ and deltas/ into a snapshot")
    p_compact.add_argument("--library", required=True, help="Path to portable library root")
    p_compact.add_argument("--owner-id", default=None, help="Lease owner device ID")
    p_compact.add_argument("--owner-name", default=None, help="Lease owner display name")
    p_compact.add_argument("--ttl-ms", type=int, default=DEFAULT_LEASE_TTL_MS)
    p_compact.add_argument("--prune-loose", action="store_true", help="Remove loose faces/grid files after packing")

    p_pack = sub.add_parser("pack-thumbs", help="Pack existing loose faces/grid thumbnails into LSM .tpack/.tidx segments")
    p_pack.add_argument("--library", required=True, help="Path to portable library root")
    p_pack.add_argument("--target-mb", type=int, default=32, help="Target packfile size in MiB (default 32)")
    p_pack.add_argument("--rebuild", action="store_true", help="Force full compaction rebuild of all packs")
    p_pack.add_argument("--prune-loose", action="store_true", help="Remove loose faces/grid WebP files after verified manifest swap")
    p_pack.add_argument("--owner-id", default=None, help="Lease owner device ID")
    p_pack.add_argument("--owner-name", default=None, help="Lease owner display name")
    p_pack.add_argument("--ttl-ms", type=int, default=DEFAULT_LEASE_TTL_MS)

    p_serve = sub.add_parser("serve", help="Run LAN upgrade HTTP service and local Web console")
    p_serve.add_argument("--host", default=DEFAULT_LAN_HOST)
    p_serve.add_argument("--port", type=int, default=DEFAULT_LAN_PORT)
    p_serve.add_argument(
        "--device",
        default="cpu",
        choices=["cuda", "directml", "mps", "cpu"],
    )
    p_serve.add_argument("--config", default=None, help="Path to console JSON config file")
    p_serve.add_argument("--static-dir", default=None, help="Path to web static assets")
    p_serve.add_argument("--ttl-seconds", type=float, default=120.0)
    p_serve.add_argument("--no-console", action="store_true")
    p_serve.add_argument("--with-tray", action="store_true")
    p_serve.add_argument(
        "--model-dir",
        default=None,
        help="Directory containing local offline ONNX model packages (*.zip or unpacked)",
    )
    p_serve.add_argument(
        "--semantic-model",
        default=None,
        help="Preferred semantic modelId when multiple CLIP packages exist",
    )
    p_serve.add_argument(
        "--tag-translations",
        default=None,
        help="Optional local static EN->ZH Danbooru tag translation CSV path",
    )
    p_serve.add_argument(
        "--no-models",
        action="store_true",
        help="Skip auto-loading local offline ONNX models",
    )
    p_serve.add_argument(
        "--check",
        action="store_true",
        help="Initialize server/routes, verify startup, and exit immediately",
    )

    p_adb = sub.add_parser(
        "adb-reverse",
        help="Forward phone USB port to local PC companion server (phone connects to http://127.0.0.1:<port>)",
    )
    p_adb.add_argument("--port", type=int, default=DEFAULT_LAN_PORT)
    p_adb.add_argument("--serial", default=None, help="Optional ADB device serial")
    p_adb.add_argument("--remove", action="store_true", help="Remove existing reverse tunnel")

    return parser


def main(
    argv: Sequence[str] | None = None,
    *,
    sweep_fn: Callable[..., int] | None = None,
    install_filter_fn: Callable[..., Any] | None = None,
) -> int:
    """CLI entrypoint: installs `PrivacyLogFilter` and sweeps orphaned session workspaces first."""
    parser = build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)

    logging.basicConfig(
        level=getattr(logging, args.log_level),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    logging.getLogger("smbprotocol").setLevel(logging.WARNING)
    logging.getLogger("smbclient").setLevel(logging.WARNING)
    (install_filter_fn or install_privacy_log_filter)()
    swept = (sweep_fn or sweep_orphaned_session_workspaces)(base_tmp=args.tmp_dir)
    if swept:
        logger.info("Swept %d orphaned session workspace(s) on startup", swept)

    if args.command == "scan":
        cli_tuning = ScanTuningConfig.from_preset(getattr(args, "preset", "balanced"))
        if getattr(args, "embedding_codec", None):
            cli_tuning = ScanTuningConfig.from_dict(
                {**cli_tuning.to_dict(), "embeddingCodec": args.embedding_codec}
            )
        summary = run_scan_command(
            args.library,
            mode=args.mode,
            device=args.device,
            owner_id=args.owner_id,
            owner_name=args.owner_name,
            ttl_ms=args.ttl_ms,
            run_vlm=args.run_vlm,
            base_tmp=args.tmp_dir,
            generate_thumbnails=False if args.no_thumbnails else None,
            model_dir=args.model_dir,
            semantic_model=args.semantic_model,
            tag_translations_csv=args.tag_translations,
            auto_load_models=not args.no_models,
            tuning=cli_tuning,
            force_stages=getattr(args, "force_stages", None),
            pack_only_thumbs=bool(getattr(args, "pack_only_thumbs", False)),
        )
        logger.info(
            "Scan complete: mode=%s snapshot=%s media=%d processed=%d",
            summary["mode"],
            summary["snapshotVersion"],
            summary["mediaCount"],
            summary["processedCount"],
        )
        return 0

    if args.command == "compact":
        summary = run_compact_command(
            args.library,
            owner_id=args.owner_id,
            owner_name=args.owner_name,
            ttl_ms=args.ttl_ms,
            prune_loose=bool(getattr(args, "prune_loose", False)),
        )
        logger.info(
            "Compaction complete: snapshot=%s patches=%d ops=%d thumbPacks=%d",
            summary["snapshotVersion"],
            summary["compactedPatches"],
            summary["appliedDeltaOps"],
            summary["thumbPacks"],
        )
        return 0

    if args.command == "pack-thumbs":
        summary = run_pack_thumbs_command(
            args.library,
            target_mb=int(getattr(args, "target_mb", 32)),
            rebuild=bool(getattr(args, "rebuild", False)),
            prune_loose=bool(getattr(args, "prune_loose", False)),
            owner_id=args.owner_id,
            owner_name=args.owner_name,
            ttl_ms=args.ttl_ms,
        )
        logger.info(
            "Thumb pack complete: version=%s packs=%d entries=%d totalMB=%.1f",
            summary["packVersion"],
            summary["packs"],
            summary["entries"],
            summary["totalBytes"] / (1024.0 * 1024.0),
        )
        return 0

    if args.command == "serve":
        stop_event = threading.Event()
        tray_ref: list[Any] = []

        def _on_web_shutdown() -> None:
            stop_event.set()
            if tray_ref:
                try:
                    tray_ref[0].stop()
                except Exception:
                    pass

        server = build_serve_server(
            host=args.host,
            port=args.port,
            device=args.device,
            config_path=args.config,
            static_dir=args.static_dir,
            upload_ttl_seconds=args.ttl_seconds,
            base_tmp=args.tmp_dir,
            no_console=args.no_console,
            model_dir=args.model_dir,
            semantic_model=args.semantic_model,
            tag_translations_csv=args.tag_translations,
            auto_load_models=(not args.no_models) and (not args.check),
            on_shutdown_request=_on_web_shutdown,
        )
        if args.check:
            server.start()
            try:
                logger.info("Server health check ready on port=%d", server.port)
            finally:
                server.stop()
            return 0

        server.start()
        tray_ctrl = None
        try:
            if args.with_tray:
                from localalbum_scanner.tray import SystemTrayController, TrayConfig

                tray_ctrl = SystemTrayController(
                    TrayConfig(console_url=server.base_url + "/"),
                    on_quit=stop_event.set,
                )
                tray_ref.append(tray_ctrl)
                tray_ctrl.run()
            else:
                while not stop_event.is_set():
                    stop_event.wait(timeout=0.5)
        except KeyboardInterrupt:
            pass
        finally:
            def _cli_hard_exit(delay: float) -> None:
                def _run() -> None:
                    time.sleep(delay)
                    for stream in (sys.stdout, sys.stderr):
                        try:
                            stream.flush()
                        except Exception:
                            pass
                    os._exit(0)

                threading.Thread(
                    target=_run,
                    name="localalbum-cli-hard-exit",
                    daemon=True,
                ).start()

            _cli_hard_exit(10.0)
            if tray_ctrl is not None:
                tray_ctrl.stop()
            server.stop()
            logging.shutdown()
            _cli_hard_exit(2.0)
        return 0

    if args.command == "adb-reverse":
        adb_bin = shutil.which("adb")
        if not adb_bin:
            logger.error("adb executable not found in PATH")
            return 1
        cmd = [adb_bin]
        if args.serial:
            cmd.extend(["-s", args.serial])
        if args.remove:
            cmd.extend(["reverse", "--remove", f"tcp:{args.port}"])
        else:
            cmd.extend(["reverse", f"tcp:{args.port}", f"tcp:{args.port}"])
        proc = subprocess.run(cmd, capture_output=True, text=True)
        if proc.returncode != 0:
            logger.error("adb reverse failed: %s", (proc.stderr or proc.stdout).strip())
            return int(proc.returncode)
        if args.remove:
            logger.info("Removed USB reverse tunnel on tcp:%d", args.port)
        else:
            logger.info(
                "USB reverse tunnel ready: set phone companion URL to http://127.0.0.1:%d",
                args.port,
            )
        return 0

    parser.print_help()
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
