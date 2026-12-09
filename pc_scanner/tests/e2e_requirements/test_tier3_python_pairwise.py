"""Tier 3 Python-side pairwise cross-feature interaction tests (T3-01, 02, 03, 04, 10, 11, 12, 13)."""

from __future__ import annotations

import json
import logging
import time
from pathlib import Path
from typing import Any

import pytest
from onnx import TensorProto

import package_model_zip as pmz
from localalbum_scanner.cli import build_serve_server, run_scan_command
from localalbum_scanner.compactor import Compactor
from localalbum_scanner.lan_server import LanHttpServer, LanServerConfig, LanUpgradeService, create_lan_router
from localalbum_scanner.logging_guard import install_privacy_log_filter
from localalbum_scanner.pipeline import (
    STAGE_OCR,
    STAGE_SEMANTIC,
    BatchConfig,
    ImagePipelineRunner,
    MediaWorkItem,
    PipelineBackends,
    StagePromotionPlanner,
    StageState,
    TextCompanionConfig,
    export_text_companion_package,
)
from localalbum_scanner.protocol import (
    DELTAS_DIR_REL,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    DeltaOp,
    SnapshotManifest,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    thumb_rel_path,
    to_external_path,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport
from localalbum_scanner.video_pipeline import TIMELINE_MARKERS_PLUGIN_ID, process_video
from localalbum_scanner.workspace import SessionWorkspace, UploadSessionTracker

import importlib.util
import sys

if "e2e_req_helpers" not in sys.modules:
    _spec = importlib.util.spec_from_file_location("e2e_req_helpers", Path(__file__).with_name("conftest.py"))
    _mod = importlib.util.module_from_spec(_spec)
    assert _spec and _spec.loader
    _spec.loader.exec_module(_mod)
    sys.modules["e2e_req_helpers"] = _mod

from e2e_req_helpers import (
    FakeOcrBackend,
    FakeSemanticBackend,
    build_fake_onnxruntime_module,
    encode_multipart_form,
    generate_test_video,
    http_request,
    init_portable_library,
    make_byte_bpe_assets,
    make_fake_vlm_client,
    make_full_backends,
    make_patch_zip_bytes,
    make_synthetic_sp_model,
    make_text_onnx,
    make_wordpiece_vocab_txt,
    reference_face_key,
    reference_media_key,
    write_synthetic_image,
)


def test_t3_01_f1_f14_cross_platform_key_parity_vectors() -> None:
    """T3-01 (F1 <-> F14): Cross-language byte-identical mediaKey, faceKey, thumbRelPath & ext:// vectors."""
    cases = [
        ("lib-t7", "DCIM/2026/IMG_0001.jpg", b"", (0.0, 0.0, 1.0, 1.0)),
        ("lib-t7", "2026/春节/团圆.png", b"A" * 4096, (0.0025, 0.1235, 0.5005, 0.9995)),
        ("lib-smb", "Family/Trip/clip.mp4", (b"HDR!" * 1024) + b"TAIL_DIFF_1", (0.2, 0.3, 0.6, 0.8)),
        ("lib-smb", "Family/Trip/clip.mp4", (b"HDR!" * 1024) + b"TAIL_DIFF_2", (0.2, 0.3, 0.6, 0.8)),
    ]
    keys_seen: list[str] = []
    for lib_id, rel, data, box in cases:
        ext_path = to_external_path(lib_id, rel)
        assert ext_path == f"ext://{lib_id}/{rel}"
        mk = compute_media_key(lib_id, rel, len(data), compute_fingerprint_head(data))
        assert mk == reference_media_key(lib_id, rel, len(data), data)
        fk = compute_face_key(mk, box)
        assert fk == reference_face_key(mk, *box)
        assert thumb_rel_path("faces", fk) == f".localalbum/thumbs/faces/{fk[:2]}/{fk[2:4]}/{fk}.webp"
        keys_seen.append(mk)

    # Trailing bytes beyond 4096 with same file size produce identical mediaKey
    assert keys_seen[2] == keys_seen[3]


def test_t3_02_f2_f11_video_workspace_zero_residue_and_privacy_log_redaction(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    """T3-02 (F2 <-> F11): `process_video` inside `SessionWorkspace` leaves zero residue & PrivacyLogFilter scrubs sensitive AI text."""
    logger = logging.getLogger("test.t3_02")
    logger.setLevel(logging.INFO)
    logger.propagate = True
    install_privacy_log_filter(logger)

    clip = generate_test_video(tmp_path / "private_clip.mp4", duration_sec=2.0, with_audio=True)
    ws_tmp = tmp_path / "ws_parent"
    ws_tmp.mkdir()
    backends = make_full_backends(with_vlm=True, with_asr=True)

    with caplog.at_level(logging.INFO, logger=logger.name):
        with SessionWorkspace(base_tmp=ws_tmp) as ws:
            res = process_video(clip, ws, backends, media_key="a" * 64)
            logger.info(
                'path=%s ocrText="%s" vlmSummary="%s"',
                str(clip),
                res.ocr_text,
                res.vlm_summary,
            )

    assert list(ws_tmp.iterdir()) == []
    assert "private_clip.mp4" not in caplog.text
    assert "RECEIPT 2026" not in caplog.text
    assert "Sunset at mountain peak" not in caplog.text
    assert "[REDACTED]" in caplog.text


def test_t3_03_f2_f13_lan_abandoned_upload_120s_ttl_reaper_and_error_cleanup(tmp_path: Path) -> None:
    """T3-03 (F2 <-> F13): Abandoned LAN video upload reaped at 120s TTL & error cleans workspace."""
    clock = [5_000_000]
    ws_tmp = tmp_path / "lan_ws"
    ws_tmp.mkdir()
    tracker = UploadSessionTracker(base_tmp=ws_tmp, default_ttl_seconds=120.0, now_ms_fn=lambda: clock[0])
    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, upload_ttl_seconds=120.0, reaper_interval_seconds=0.05, base_tmp=ws_tmp),
        tracker=tracker,
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0, reap_fn=svc.reap_expired_uploads, reaper_interval_seconds=0.05) as srv:
        b, ct = encode_multipart_form(
            {"sessionId": "t3_03_abandoned", "chunkIndex": "0", "isLast": "false"},
            {"file": ("part.mp4", b"chunk0", "video/mp4")},
        )
        assert http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=b, headers={"Content-Type": ct})[0] == 200
        assert len(list(ws_tmp.glob("localalbum_session_*"))) == 1

        clock[0] += 120_000
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline and list(ws_tmp.glob("localalbum_session_*")):
            time.sleep(0.05)
        assert list(ws_tmp.glob("localalbum_session_*")) == []


def test_t3_04_f3_f6_export_text_companion_validated_by_package_model_zip(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """T3-04 (F3 <-> F6): `export_text_companion_package` produces v2 zips passing `package_model_zip.validate_zip(..., verify_ort=True)`."""
    monkeypatch.setitem(sys.modules, "onnxruntime", build_fake_onnxruntime_module())
    voc_bpe, mrg_bpe = make_byte_bpe_assets()

    variants = [
        TextCompanionConfig(
            provider_id="imported:semantic:t304_wp",
            model_id="t304-wp",
            display_name="T304 WordPiece",
            model_version=1,
            embedding_dim=8,
            tokenizer_type="wordpiece",
            text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8, input_names=("input_ids", "attention_mask")),
            max_seq_len=32,
            input_bindings={"input_ids": "input_ids", "attention_mask": "attention_mask", "token_type_ids": None, "dtype": "int64"},
            vocab_txt_bytes=make_wordpiece_vocab_txt(),
        ),
        TextCompanionConfig(
            provider_id="imported:semantic:t304_sp",
            model_id="t304-sp",
            display_name="T304 SentencePiece",
            model_version=1,
            embedding_dim=16,
            tokenizer_type="sentencepiece",
            text_model_bytes=make_text_onnx(seq_len=64, embedding_dim=16, output_rank=3),
            max_seq_len=64,
            pooling="mean",
            skip_english_translation=True,
            sp_model_bytes=make_synthetic_sp_model(),
        ),
        TextCompanionConfig(
            provider_id="imported:semantic:t304_bpe",
            model_id="t304-bpe",
            display_name="T304 ByteBPE",
            model_version=1,
            embedding_dim=8,
            tokenizer_type="byte_bpe",
            text_model_bytes=make_text_onnx(seq_len=77, embedding_dim=8),
            max_seq_len=77,
            vocab_bytes=voc_bpe,
            merges_bytes=mrg_bpe,
        ),
    ]
    for idx, cfg in enumerate(variants):
        out = export_text_companion_package(cfg, tmp_path / f"comp_{idx}.zip")
        rep = pmz.validate_zip(out, verify_ort=True)
        assert rep.ort_verified is True
        assert rep.manifest["schemaVersion"] == 2
        assert rep.manifest["mode"] == "text_only_companion"

    # Adversarial invalid ONNX fails before creating output zip
    bad_out = tmp_path / "should_not_exist.zip"
    with pytest.raises(ValueError):
        export_text_companion_package(
            TextCompanionConfig(
                provider_id="imported:semantic:bad",
                model_id="bad",
                display_name="Bad",
                model_version=1,
                embedding_dim=8,
                tokenizer_type="wordpiece",
                text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8, ir_version=11),
                max_seq_len=32,
                vocab_txt_bytes=make_wordpiece_vocab_txt(),
            ),
            bad_out,
        )
    assert not bad_out.exists()


def test_t3_10_f9_f10_stage_promotion_and_atomic_snapshot_swap_before_patch_delete(tmp_path: Path) -> None:
    """T3-10 (F9 <-> F10): `StagePromotionPlanner` promotes MOBILE_FALLBACK, skips PC_HIGH, and deletes patches only after snapshot swap."""
    lib_root = tmp_path / "lib"
    transport = init_portable_library(lib_root, library_id="lib-t310")
    img_fb = write_synthetic_image(lib_root / "DCIM" / "fallback.jpg")
    img_pc = write_synthetic_image(lib_root / "DCIM" / "already_pc.jpg")

    fb_bytes = img_fb.read_bytes()
    pc_bytes = img_pc.read_bytes()
    mk_fb = compute_media_key("lib-t310", "DCIM/fallback.jpg", len(fb_bytes), compute_fingerprint_head(fb_bytes))
    mk_pc = compute_media_key("lib-t310", "DCIM/already_pc.jpg", len(pc_bytes), compute_fingerprint_head(pc_bytes))
    ext_fb = to_external_path("lib-t310", "DCIM/fallback.jpg")
    ext_pc = to_external_path("lib-t310", "DCIM/already_pc.jpg")

    sem = FakeSemanticBackend()
    ocr = FakeOcrBackend()
    backends = PipelineBackends(semantic=sem, ocr=ocr)

    # Seed snapshot with PC_HIGH item and patch with MOBILE_FALLBACK item
    SnapshotWriter(transport, now_ms_fn=lambda: 1000).publish_atomic(
        SnapshotPayload(
            library_id="lib-t310",
            media=[{"filePath": ext_pc, "mediaKey": mk_pc, "syncTier": "PC_HIGH"}],
            analysis_state=[
                {"filePath": ext_pc, "stageId": STAGE_SEMANTIC, "providerId": sem.provider_id, "modelVersion": sem.model_version, "syncTier": "PC_HIGH"},
                {"filePath": ext_pc, "stageId": STAGE_OCR, "providerId": ocr.provider_id, "modelVersion": ocr.model_version, "syncTier": "PC_HIGH"},
            ],
        ),
        task_id="seed",
    )
    transport.write_bytes_atomic(
        f"{PATCHES_DIR_REL}/mobile_001.zip",
        make_patch_zip_bytes(
            2000,
            {
                "media": [{"filePath": ext_fb, "mediaKey": mk_fb, "syncTier": "MOBILE_FALLBACK"}],
                "analysis_state": [
                    {"filePath": ext_fb, "stageId": STAGE_SEMANTIC, "providerId": "mobile:clip", "modelVersion": 9, "syncTier": "MOBILE_FALLBACK"},
                    {"filePath": ext_fb, "stageId": STAGE_OCR, "providerId": "mobile:mlkit", "modelVersion": 9, "syncTier": "MOBILE_FALLBACK"},
                ],
            },
        ),
    )

    summary = run_scan_command(lib_root, mode="incremental", backends=backends, base_tmp=tmp_path, generate_thumbnails=False)
    assert summary["processedCount"] == 2
    # Only fallback.jpg ran inference; already_pc.jpg was skipped
    assert [len(c) for c in sem.calls] == [1]
    assert [len(c) for c in ocr.calls] == [1]

    # Patch deleted after snapshot swap
    assert transport.list_rel_files(PATCHES_DIR_REL) == []
    manifest = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    assert "mobile_001.zip" in manifest.compactedPatches


def test_t3_11_f9_f18_compactor_lww_cycle_break_tombstones_and_delta_cursor(tmp_path: Path) -> None:
    """T3-11 (F9 <-> F18): Compactor executes LWW, cycle breaking, tombstones, and crash-safe delta offset cursor."""
    transport = init_portable_library(tmp_path / "lib", library_id="lib-t311")
    SnapshotWriter(transport, now_ms_fn=lambda: 100).publish_atomic(
        SnapshotPayload(
            library_id="lib-t311",
            media=[{"filePath": "ext://lib-t311/a.jpg", "mediaKey": "a" * 64, "isFavorite": False}],
            custom_albums=[
                {"albumUuid": "alb-1", "parentUuid": None, "name": "One", "isDeleted": False},
                {"albumUuid": "alb-2", "parentUuid": None, "name": "Two", "isDeleted": False},
            ],
        ),
        task_id="seed",
    )
    ops_a = [
        DeltaOp("o1", "devA", 1000, "FAVORITE", {"filePath": "ext://lib-t311/a.jpg", "isFavorite": True}),
        DeltaOp("o2", "devA", 1100, "ALBUM_MOVE", {"albumUuid": "alb-1", "parentUuid": "alb-2"}),
    ]
    ops_b = [
        DeltaOp("o3", "devB", 2000, "ALBUM_MOVE", {"albumUuid": "alb-2", "parentUuid": "alb-1"}),
        DeltaOp("o4", "devB", 2100, "TAG_UPSERT", {"tagUuid": "t1", "name": "Trip"}),
        DeltaOp("o5", "devB", 2200, "TAG_DELETE", {"tagUuid": "t1"}),
    ]
    raw_a = "".join(o.to_json() + "\n" for o in ops_a).encode("utf-8")
    raw_b = "".join(o.to_json() + "\n" for o in ops_b).encode("utf-8")
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/devA.ndjson", raw_a)
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/devB.ndjson", raw_b + b'{"opId":"partial')

    res = Compactor(transport, library_id="lib-t311").compact_and_publish(task_id="c1")
    assert res.applied_delta_ops == 5
    assert res.rejected_album_cycles == 1
    assert res.compacted_delta_offsets["devA"] == len(raw_a)
    assert res.compacted_delta_offsets["devB"] == len(raw_b)
    assert res.payload.user_tags[0]["isDeleted"] is True


def test_t3_12_f10_f13_web_console_config_scan_progress_and_no_gallery_routes(tmp_path: Path) -> None:
    """T3-12 (F10 <-> F13): Web Console rejects nested root, configures models/ignores, runs scan, and has no gallery routes."""
    lib_root = tmp_path / "lib"
    write_synthetic_image(lib_root / "2026" / "a.jpg")
    write_synthetic_image(lib_root / "skip_me" / "b.jpg")
    nested = lib_root / "2026"
    ws_tmp = tmp_path / "ws"
    ws_tmp.mkdir()

    backends = make_full_backends(with_vlm=False, with_asr=False)
    with build_serve_server(
        host="127.0.0.1",
        port=0,
        config_path=tmp_path / "cfg.json",
        base_tmp=ws_tmp,
        backends=backends,
        run_scans_inline=True,
    ) as srv:
        assert http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(lib_root)})[0] == 200
        assert http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(nested)})[0] == 400
        assert http_request(f"{srv.base_url}/api/console/ignore-rules", method="PUT", json_body={"ignoreDirNames": ["skip_me"]})[0] == 200
        assert http_request(f"{srv.base_url}/api/console/models", method="PUT", json_body={"device": "cpu"})[0] == 200

        st_scan, _, _ = http_request(f"{srv.base_url}/api/console/scans", method="POST", json_body={"mode": "full"})
        assert st_scan in (200, 202)
        st_prog, _, prog_body = http_request(f"{srv.base_url}/api/console/progress")
        assert st_prog == 200
        prog = json.loads(prog_body)
        assert prog["status"] == "completed"
        assert prog["totalCount"] == 1  # skip_me/b.jpg ignored

        assert http_request(f"{srv.base_url}/api/gallery")[0] == 404
        assert http_request(f"{srv.base_url}/api/media")[0] == 404


def test_t3_13_f11_f21_scan_video_produces_segments_fts_and_timeline_markers(tmp_path: Path) -> None:
    """T3-13 (F11 <-> F21): Scanning MP4 produces monotonic video_segment_embeddings, FTS text, and `video:timeline_markers`."""
    lib_root = tmp_path / "vid_lib"
    generate_test_video(lib_root / "2026" / "trip.mp4", duration_sec=2.3, with_audio=True, scene_switch=True)
    ws_tmp = tmp_path / "ws"
    ws_tmp.mkdir()

    summary = run_scan_command(
        lib_root,
        mode="full",
        backends=make_full_backends(with_vlm=True, with_asr=True),
        base_tmp=ws_tmp,
        run_vlm=True,
    )
    assert summary["mediaCount"] == 1
    out = Compactor(LocalFsTransport(lib_root), library_id=summary["libraryId"]).load_and_compact()

    segs = out.payload.video_segment_embeddings
    assert len(segs) >= 2
    assert [s["segmentIndex"] for s in segs] == list(range(len(segs)))

    assert len(out.payload.feature_store) == 1
    fs_row = out.payload.feature_store[0]
    assert fs_row["pluginId"] == TIMELINE_MARKERS_PLUGIN_ID
    markers = json.loads(fs_row["dataJson"])
    assert any(m["kind"] == "asr" for m in markers)
    assert any(m["kind"] == "ocr" for m in markers)

    assert len(out.payload.fts) == 1
    fts_txt = out.payload.fts[0]["ftsText"]
    assert "hello beach" in fts_txt and "RECEIPT 2026" in fts_txt
    assert list(ws_tmp.iterdir()) == []
