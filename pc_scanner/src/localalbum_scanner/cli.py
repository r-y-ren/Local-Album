"""CLI entrypoint (`localalbum-scanner`) with `scan`, `serve`, and `compact` subcommands."""

from __future__ import annotations

import argparse
import json
import logging
import os
import shutil
import socket
import subprocess
import time
import uuid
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
from localalbum_scanner.lease import DEFAULT_LEASE_TTL_MS, LeaseManager
from localalbum_scanner.logging_guard import install_privacy_log_filter
from localalbum_scanner.pipeline import (
    BatchConfig,
    ImagePipelineRunner,
    MediaWorkItem,
    PipelineBackends,
    StagePromotionPlanner,
    encode_webp_face_crop,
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
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport
from localalbum_scanner.video_pipeline import process_video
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


def _ensure_library_metadata(transport: LocalFsTransport, root_path: Path) -> LibraryMetadata:
    if transport.exists(LIBRARY_JSON_REL):
        raw = transport.read_bytes(LIBRARY_JSON_REL).decode("utf-8")
        return LibraryMetadata.from_json(raw)
    meta = LibraryMetadata(
        libraryId=f"lib-{uuid.uuid4().hex[:16]}",
        alias=root_path.name or "PortableLibrary",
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
) -> dict[str, Any]:
    root = Path(library_root).expanduser().resolve(strict=False)
    if not root.exists() or not root.is_dir():
        raise FileNotFoundError(f"Library root does not exist: {root}")

    transport = LocalFsTransport(root)
    meta = _ensure_library_metadata(transport, root)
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
    batch_cfg = BatchConfig.for_device(device)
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
        True if generate_thumbnails is None else bool(generate_thumbnails)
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

        def _emit(
            frac: float,
            proc: int,
            total: int,
            stage: str,
            phase_label: str = "",
            extra: dict[str, Any] | None = None,
            event: str | None = None,
        ) -> None:
            if detail_callback is not None:
                payload: dict[str, Any] = {
                    "phaseLabel": phase_label or stage_labels.get(stage, stage),
                    "stages": [dict(stage_states[k]) for k in stage_labels],
                    "batchSize": int(batch_cfg.batch_size),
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
        all_rel_files = list(transport.list_rel_files("", recursive=True))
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
        t_fp = time.perf_counter()
        stage_states["fingerprint"]["status"] = "active"
        stage_states["fingerprint"]["total"] = len(rel_files)
        last_fp_emit = 0.0
        for rel_idx, rel in enumerate(rel_files):
            st = transport.stat(rel)
            if st is None or st.is_dir:
                continue
            head = transport.read_bytes(rel, offset=0, length=HEAD_FINGERPRINT_WINDOW_BYTES)
            fp_head = compute_fingerprint_head(head)
            mk = compute_media_key(meta.libraryId, rel, st.size, fp_head)
            ext_path = to_external_path(meta.libraryId, rel)
            prev_row = media_records.get(ext_path, {})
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
            local_media_path = root / rel
            if is_video:
                if not same_file or not int(row_meta.get("durationMs") or 0):
                    row_meta.update(_probe_video_metadata(local_media_path, ffprobe_bin))
            else:
                if not same_file or not (
                    int(row_meta.get("width") or 0) > 0 and int(row_meta.get("height") or 0) > 0
                ):
                    dims = _probe_image_dimensions(local_media_path)
                    if dims is not None:
                        row_meta["width"], row_meta["height"] = dims
            media_records[ext_path] = row_meta
            if mode == "full":
                item_states: list[dict[str, Any]] = []
            else:
                item_states = existing_states_by_path.get(ext_path, [])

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
                item_gen_thumbs = should_gen_thumbs and (
                    mode == "full"
                    or not (
                        transport.exists(thumb_rel_path("grid", mk))
                        and transport.exists(thumb_rel_path("preview", mk))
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

        img_weight = 0.45 if video_items else 0.70
        img_done_count = 0
        img_skipped_count = 0
        thumbs_count = 0
        total_img_batches = max(
            1, (len(image_items) + batch_cfg.batch_size - 1) // batch_cfg.batch_size
        ) if image_items else 0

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
                        "imageProcessed": img_done_count,
                        "imageSkipped": img_skipped_count,
                        "videoTotal": len(video_items),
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

        def _on_img_batch(b_idx: int, b_count: int, b_results: list[Any]) -> None:
            nonlocal img_done_count, img_skipped_count, thumbs_count
            img_done_count += len(b_results)
            for item_res in b_results:
                thumbs_count += len(getattr(item_res, "written_thumbnails", ()) or ())
                if not getattr(item_res, "updated_states", ()) and getattr(item_res, "vlm", None) is None:
                    img_skipped_count += 1
            _emit(
                0.20 + img_weight * (img_done_count / float(max(1, len(image_items)))),
                img_done_count,
                len(rel_files),
                "images",
                f"已完成图片 {img_done_count}/{len(image_items)}（批次 {b_idx + 1}/{b_count}）",
                extra={
                    "imageTotal": len(image_items),
                    "imageProcessed": img_done_count,
                    "imageSkipped": img_skipped_count,
                    "videoTotal": len(video_items),
                    "thumbnailsGenerated": thumbs_count,
                    "batchIndex": b_idx + 1,
                    "totalBatches": b_count,
                },
                event=f"图片批次 {b_idx + 1}/{b_count} 完成（累计 {img_done_count}/{len(image_items)}）",
            )

        runner = ImagePipelineRunner(eff_backends, batch_config=batch_cfg, planner=planner)
        results = runner.run_batches(
            transport,
            image_items,
            base_tmp=base_tmp,
            run_vlm=run_vlm,
            on_stage_event=_on_img_stage if detail_callback is not None else None,
            on_batch_summary=_on_img_batch if detail_callback is not None else None,
        )
        for ai_sid in ("core:semantic", "core:scene", "core:face", "core:ocr"):
            if stage_states[ai_sid]["status"] in ("pending", "active"):
                stage_states[ai_sid]["status"] = "done" if image_items else "skipped"

        _emit(
            0.20 + img_weight,
            len(results),
            len(rel_files),
            "images",
            f"图片处理完成：{len(results)}/{len(image_items)}",
            extra={
                "imageTotal": len(image_items),
                "imageProcessed": len(results),
                "imageSkipped": img_skipped_count,
                "videoTotal": len(video_items),
                "thumbnailsGenerated": thumbs_count,
                "batchIndex": total_img_batches,
                "totalBatches": total_img_batches,
            },
        )

        # Index all snapshot tables by canonical primary key for idempotent upserts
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
        thumbs_to_publish: dict[str, bytes] = {}

        for res in results:
            ext_path = to_external_path(meta.libraryId, res.rel_path)
            rec = media_records[ext_path]
            for st_obj in res.updated_states:
                analysis_by_key[(ext_path, st_obj.stage_id)] = {
                    "filePath": ext_path,
                    "stageId": st_obj.stage_id,
                    "providerId": st_obj.provider_id,
                    "modelVersion": st_obj.model_version,
                    "syncTier": st_obj.tier,
                }
            if res.semantic is not None:
                sem_dict = res.semantic.to_dict()
                sem_dict["filePath"] = ext_path
                sem_dict["mediaKey"] = res.media_key
                embeddings_by_key[(ext_path, res.semantic.space_id)] = sem_dict
                if res.semantic.space_id and res.semantic.space_id not in spaces_list:
                    spaces_list.append(res.semantic.space_id)

            for det in res.faces:
                _merge_detected_face(det, res.media_key, ext_path)

            ai_executed = bool(res.updated_states) or (res.vlm is not None)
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

            if res.fts_text:
                fts_by_path[ext_path] = {"filePath": ext_path, "ftsText": res.fts_text}

            for thumb_rel in res.written_thumbnails:
                if thumb_rel not in thumbs_to_publish and transport.exists(thumb_rel):
                    thumbs_to_publish[thumb_rel] = transport.read_bytes(thumb_rel)

        processed_videos = 0
        failed_videos = 0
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
            videos_to_run: list[MediaWorkItem] = []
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
                    and (mode == "full" or v_rec.get("syncTier") != "PC_HIGH")
                )
                if planned_stages or needs_vlm or needs_asr:
                    videos_to_run.append(vit)

            if videos_to_run:
                stage_states["video"]["status"] = "active"
                stage_states["video"]["total"] = len(videos_to_run)
                t_vid_all = time.perf_counter()
                with SessionWorkspace(base_tmp=base_tmp) as ws_root:
                    total_vids = len(videos_to_run)
                    for v_idx, vit in enumerate(videos_to_run):
                        _emit(
                            0.65 + 0.25 * (v_idx / float(total_vids)),
                            len(results) + processed_videos,
                            len(rel_files),
                            "video",
                            f"正在分析视频 {v_idx + 1}/{total_vids}（关键帧 + 语音转写）",
                            extra={
                                "videoTotal": len(video_items),
                                "videoProcessed": processed_videos,
                                "videoFailed": failed_videos,
                            },
                        )
                        v_ext_path = to_external_path(meta.libraryId, vit.rel_path)
                        v_rec = media_records[v_ext_path]
                        v_ext = Path(vit.rel_path).suffix.lower() or ".mp4"
                        local_video = ws_root / f"video_{vit.media_key[:16]}{v_ext}"
                        try:
                            transport.stream_to_file(vit.rel_path, local_video)
                            vres = process_video(
                                local_video,
                                ws_root,
                                video_backends,
                                media_key=vit.media_key,
                                batch_config=batch_cfg,
                            )
                        except Exception as exc:
                            failed_videos += 1
                            logger.warning(
                                "Video processing skipped for mediaKey=%s: %s",
                                vit.media_key[:12],
                                type(exc).__name__,
                            )
                            continue
                        finally:
                            local_video.unlink(missing_ok=True)

                        processed_videos += 1
                        v_rec["syncTier"] = "PC_HIGH"
                        if video_backends.ocr is not None or vres.ocr_text:
                            v_rec["ocrText"] = vres.ocr_text
                        if video_backends.vlm is not None or vres.vlm_summary:
                            v_rec["vlmSummary"] = vres.vlm_summary
                        if vres.ai_labels:
                            v_rec["aiLabels"] = list(vres.ai_labels)
                        if vres.scene_type:
                            v_rec["sceneType"] = vres.scene_type
                        if vres.media_domain:
                            v_rec["mediaDomain"] = vres.media_domain
                        if vres.quality_score is not None:
                            v_rec["qualityScore"] = float(vres.quality_score)

                        updated_seg_spaces = {seg.space_id for seg in vres.segment_embeddings}
                        if updated_seg_spaces:
                            stale_keys = [
                                k
                                for k in video_segs_by_key
                                if k[0] == v_ext_path and k[1] in updated_seg_spaces
                            ]
                            for sk in stale_keys:
                                video_segs_by_key.pop(sk, None)
                        for seg in vres.segment_embeddings:
                            seg_dict = seg.to_dict()
                            seg_dict["filePath"] = v_ext_path
                            seg_dict["mediaKey"] = vit.media_key
                            video_segs_by_key[
                                (v_ext_path, seg.space_id, int(seg.segment_index))
                            ] = seg_dict
                            if seg.space_id and seg.space_id not in spaces_list:
                                spaces_list.append(seg.space_id)

                        for det in vres.faces:
                            fk = _merge_detected_face(det, vit.media_key, v_ext_path)
                            if fk is not None and det.crop_bytes is not None:
                                thumbs_to_publish[thumb_rel_path("faces", fk)] = (
                                    encode_webp_face_crop(det.crop_bytes, None)
                                )

                        fs_dict = vres.to_feature_store_dict(file_path=v_ext_path)
                        feature_by_key[(v_ext_path, str(fs_dict["pluginId"]))] = fs_dict

                        if vres.fts_text:
                            fts_by_path[v_ext_path] = {
                                "filePath": v_ext_path,
                                "ftsText": vres.fts_text,
                            }

                        for st_cfg in video_stage_configs.values():
                            analysis_by_key[(v_ext_path, st_cfg.stage_id)] = {
                                "filePath": v_ext_path,
                                "stageId": st_cfg.stage_id,
                                "providerId": st_cfg.provider_id,
                                "modelVersion": st_cfg.model_version,
                                "syncTier": "PC_HIGH",
                            }

                        if vres.cover_frame_bytes_grid:
                            thumbs_to_publish[thumb_rel_path("grid", vit.media_key)] = (
                                vres.cover_frame_bytes_grid
                            )
                        if vres.cover_frame_bytes_preview:
                            thumbs_to_publish[
                                thumb_rel_path("preview", vit.media_key)
                            ] = vres.cover_frame_bytes_preview

                        stage_states["video"]["completed"] = processed_videos
                        stage_states["video"]["durationMs"] = round((time.perf_counter() - t_vid_all) * 1000.0, 1)
                        frac = 0.65 + 0.25 * ((v_idx + 1) / float(total_vids))
                        _emit(
                            frac,
                            len(results) + processed_videos,
                            len(rel_files),
                            "video",
                            f"视频分析 {processed_videos}/{total_vids}",
                            extra={
                                "videoTotal": len(video_items),
                                "videoProcessed": processed_videos,
                                "videoFailed": failed_videos,
                            },
                            event=f"视频 #{vit.media_key[:8]} 分析完成（{processed_videos}/{total_vids}）",
                        )
                stage_states["video"]["status"] = "done"
        elif video_items:
            stage_states["video"]["status"] = "skipped"

        stage_states["publish"]["status"] = "active"
        t_pub = time.perf_counter()
        _emit(
            0.93,
            len(results) + processed_videos,
            len(rel_files),
            "publish",
            "正在原子发布快照并合并手机增量…",
        )

        final_payload = SnapshotPayload(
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
        writer = SnapshotWriter(transport)
        manifest = writer.publish_atomic(
            final_payload,
            thumbs=thumbs_to_publish or None,
            prev_manifest=compacted_out.prev_manifest,
        )
        compactor.persist_lww_state(manifest.snapshotDir, compacted_out)
        for patch_rel in compacted_out.newly_compacted_patch_rels:
            transport.delete_file(patch_rel)
        if eff_text_packages:
            from localalbum_scanner.pipeline import companion_package_rel_path

            for sp_id, pkg_src in eff_text_packages.items():
                if sp_id not in spaces_list:
                    continue
                rel_pkg = companion_package_rel_path(sp_id)
                if not transport.exists(rel_pkg):
                    pkg_bytes = pkg_src if isinstance(pkg_src, (bytes, bytearray)) else Path(pkg_src).read_bytes()
                    transport.write_bytes_atomic(rel_pkg, bytes(pkg_bytes))

        processed_total = len(results) + processed_videos
        stage_states["publish"].update(
            {
                "status": "done",
                "completed": len(final_payload.media),
                "total": len(final_payload.media),
                "durationMs": round((time.perf_counter() - t_pub) * 1000.0, 1),
            }
        )
        _emit(
            1.0,
            processed_total,
            len(rel_files),
            "publish",
            f"快照发布完成（共 {len(final_payload.media)} 项媒体，忽略 {ignored_total} 项）",
            extra={
                "imageTotal": len(image_items),
                "imageProcessed": len(results),
                "videoTotal": len(video_items),
                "videoProcessed": processed_videos,
                "videoFailed": failed_videos,
                "ignoredCount": ignored_total,
                "ignoredByNomedia": ignored_by_nomedia,
                "ignoredByRule": ignored_by_rule,
                "thumbnailsGenerated": len(thumbs_to_publish),
            },
            event=f"快照已原子发布（媒体 {len(final_payload.media)} · 缩略图 {len(thumbs_to_publish)}）",
        )
        if progress_callback is not None:
            progress_callback(1.0, processed_total, len(rel_files), "published")

        return {
            "libraryId": meta.libraryId,
            "mode": mode,
            "snapshotVersion": manifest.snapshotVersion,
            "mediaCount": manifest.mediaCount,
            "processedCount": processed_total,
            "extScheme": EXT_SCHEME,
        }


def run_compact_command(
    library_root: Path | str,
    *,
    owner_id: str | None = None,
    owner_name: str | None = None,
    ttl_ms: int = DEFAULT_LEASE_TTL_MS,
) -> dict[str, Any]:
    root = Path(library_root).expanduser().resolve(strict=False)
    if not root.exists() or not root.is_dir():
        raise FileNotFoundError(f"Library root does not exist: {root}")

    transport = LocalFsTransport(root)
    meta = _ensure_library_metadata(transport, root)
    eff_owner_id = owner_id or f"pc-compact-{uuid.uuid4().hex[:8]}"
    eff_owner_name = owner_name or _default_owner_name()
    lease_mgr = LeaseManager(transport, ttl_ms=ttl_ms)

    with lease_mgr.lease_session("compact", eff_owner_id, eff_owner_name):
        compactor = Compactor(transport, library_id=meta.libraryId)
        result = compactor.compact_and_publish()
        return {
            "libraryId": meta.libraryId,
            "snapshotVersion": result.manifest.snapshotVersion,
            "mediaCount": result.manifest.mediaCount,
            "compactedPatches": len(result.compacted_patches),
            "appliedDeltaOps": result.applied_delta_ops,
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

        target_entries: list[tuple[Path, str]] = []
        if target_lib_id:
            matched = next(
                (lib for lib in libraries if str(lib.get("id")) == str(target_lib_id)),
                None,
            )
            if matched is None or not matched.get("path"):
                raise ValueError(f"Registered library not found: {target_lib_id!r}")
            p = Path(str(matched["path"]))
            target_entries.append((p, str(matched.get("alias") or p.name or p)))
        elif target_lib_path:
            p = Path(str(target_lib_path))
            target_entries.append((p, p.name or str(p)))
        else:
            for lib in libraries:
                raw_p = lib.get("path")
                if raw_p:
                    p = Path(str(raw_p))
                    target_entries.append((p, str(lib.get("alias") or p.name or p)))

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
        eff_run_vlm = False

        total_libs = len(target_entries)
        total_processed = 0
        total_media = 0

        for idx, (root_path, lib_alias) in enumerate(target_entries):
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
                    run_vlm=eff_run_vlm,
                    backends=runtime_state["backends"],
                    text_packages=runtime_state["text_packages"] or None,
                    base_tmp=eff_base_tmp,
                    ignore_dir_names=ignore_dirs,
                    ignore_patterns=ignore_pats,
                    respect_nomedia=respect_nm,
                    detail_callback=_lib_detail_progress,
                )
                total_media += int(summary.get("mediaCount", 0))
                total_processed += int(summary.get("processedCount", 0))
                update_progress(
                    (idx + 1) / float(total_libs),
                    total_processed,
                    total_media,
                    "publish",
                )

        return {"processedCount": total_processed, "totalCount": total_media}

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
    )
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

    p_compact = sub.add_parser("compact", help="Compact patches/ and deltas/ into a snapshot")
    p_compact.add_argument("--library", required=True, help="Path to portable library root")
    p_compact.add_argument("--owner-id", default=None, help="Lease owner device ID")
    p_compact.add_argument("--owner-name", default=None, help="Lease owner display name")
    p_compact.add_argument("--ttl-ms", type=int, default=DEFAULT_LEASE_TTL_MS)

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
    (install_filter_fn or install_privacy_log_filter)()
    swept = (sweep_fn or sweep_orphaned_session_workspaces)(base_tmp=args.tmp_dir)
    if swept:
        logger.info("Swept %d orphaned session workspace(s) on startup", swept)

    if args.command == "scan":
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
        )
        logger.info(
            "Compaction complete: snapshot=%s patches=%d ops=%d",
            summary["snapshotVersion"],
            summary["compactedPatches"],
            summary["appliedDeltaOps"],
        )
        return 0

    if args.command == "serve":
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
                    TrayConfig(console_url=server.base_url + "/")
                )
                tray_ctrl.run()
            else:
                while True:
                    time.sleep(1.0)
        except KeyboardInterrupt:
            pass
        finally:
            if tray_ctrl is not None:
                tray_ctrl.stop()
            server.stop()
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
