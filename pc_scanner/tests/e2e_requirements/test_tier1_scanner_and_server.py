"""Tier 1 happy-path requirement tests for F9, F10, F11, F12, F13, and F23."""

from __future__ import annotations

import hashlib
import io
import json
import os
import subprocess
import sys
import zipfile
from pathlib import Path
from typing import Any

import pytest
from PIL import Image

import package_model_zip as pmz
from localalbum_scanner.cli import build_serve_server, run_scan_command
from localalbum_scanner.compactor import Compactor
from localalbum_scanner.iou_inheritance import (
    ClusterMeta,
    FaceBoxRecord,
    FaceDeltaOverrides,
    compute_iou,
    inherit_cluster_annotations,
)
from localalbum_scanner.lan_server import LanHttpServer, LanServerConfig, LanUpgradeService, create_lan_router
from localalbum_scanner.lease import LeaseManager
from localalbum_scanner.pipeline import (
    STAGE_FACE,
    STAGE_OCR,
    STAGE_QUALITY,
    STAGE_SCENE,
    STAGE_SEMANTIC,
    BatchConfig,
    ImagePipelineRunner,
    MediaWorkItem,
    StageModelConfig,
    StagePromotionPlanner,
    StageState,
    TextCompanionConfig,
    companion_package_rel_path,
    export_text_companion_package,
    write_webp_thumbnails,
)
from localalbum_scanner.protocol import (
    DELTA_OP_TYPES,
    DELTAS_DIR_REL,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    SCAN_LEASE_JSON_REL,
    STAGING_DIR_REL,
    DeltaOp,
    SnapshotManifest,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    thumb_rel_path,
    to_external_path,
)
from localalbum_scanner.snapshot_writer import SNAPSHOT_TABLE_NAMES, SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport, SmbTransport
from localalbum_scanner.video_pipeline import (
    TIMELINE_MARKERS_PLUGIN_ID,
    extract_keyframes_ffmpeg,
    probe_video_ffprobe,
    process_video,
    select_best_cover_frame,
)
from localalbum_scanner.pipeline import FaceDetection, PipelineBackends
from localalbum_scanner.workspace import SessionWorkspace

import importlib.util
if "e2e_req_helpers" not in sys.modules:
    _spec = importlib.util.spec_from_file_location("e2e_req_helpers", Path(__file__).with_name("conftest.py"))
    _mod = importlib.util.module_from_spec(_spec)
    assert _spec and _spec.loader
    _spec.loader.exec_module(_mod)
    sys.modules["e2e_req_helpers"] = _mod

from e2e_req_helpers import (
    PC_SCANNER_SRC,
    FakeAsrBackend,
    FakeFaceBackend,
    FakeOcrBackend,
    FakeQualityBackend,
    FakeSceneBackend,
    FakeSemanticBackend,
    FakeSmbClient,
    encode_multipart_form,
    generate_test_video,
    http_request,
    init_portable_library,
    make_byte_bpe_assets,
    make_fake_vlm_client,
    make_full_backends,
    make_patch_zip_bytes,
    make_synthetic_image_bytes,
    make_synthetic_sp_model,
    make_text_onnx,
    make_wordpiece_vocab_txt,
    reference_face_key,
    reference_media_key,
    write_synthetic_image,
)


# ===========================================================================
# F9: Transport, Lease, Snapshot & Compactor (Tier 1: 5 tests)
# ===========================================================================


def test_f9_t1_local_fs_transport_atomic_write_rename_stream(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path / "lib")
    payload = b"LocalAlbum-Transport-Payload-" * 200
    transport.write_bytes_atomic("photos/2026/a.bin", payload)
    assert transport.exists("photos/2026/a.bin") is True
    assert transport.read_bytes("photos/2026/a.bin", offset=10, length=12) == payload[10:22]

    transport.rename_atomic("photos/2026/a.bin", "photos/2026/b.bin")
    assert transport.exists("photos/2026/a.bin") is False
    assert transport.exists("photos/2026/b.bin") is True

    dest = tmp_path / "streamed.bin"
    written = transport.stream_to_file("photos/2026/b.bin", dest)
    assert written == len(payload)
    assert dest.read_bytes() == payload
    assert transport.list_rel_files("photos") == ["photos/2026/b.bin"]
    assert transport.delete_file("photos/2026/b.bin") is True


def test_f9_t1_smb_transport_injected_client_crud() -> None:
    client = FakeSmbClient()
    smb = SmbTransport(
        "nas01.local",
        "photos",
        "family",
        username="alice",
        password="secret-password",
        smb_client=client,
    )
    assert smb.root_uri == "smb://nas01.local:445/photos/family"
    assert "secret-password" not in smb.root_uri
    assert "alice" not in smb.root_uri

    smb.write_bytes_atomic(".localalbum/library.json", b'{"libraryId":"lib-smb"}')
    assert smb.exists(".localalbum/library.json") is True
    assert smb.read_bytes(".localalbum/library.json") == b'{"libraryId":"lib-smb"}'
    smb.rename_atomic(".localalbum/library.json", ".localalbum/library.bak.json")
    assert smb.list_rel_files(".localalbum") == [".localalbum/library.bak.json"]
    assert smb.delete_file(".localalbum/library.bak.json") is True


def test_f9_t1_lease_manager_acquire_heartbeat_release_lifecycle(tmp_path: Path) -> None:
    clock = [1_700_000_000_000]
    transport = init_portable_library(tmp_path / "lib")
    mgr = LeaseManager(transport, ttl_ms=60_000, now_ms_fn=lambda: clock[0])

    lease = mgr.acquire("full", "pc-01", "Workstation", total_count=10, current_stage="semantic")
    assert transport.exists(SCAN_LEASE_JSON_REL) is True
    assert lease.ownerDeviceId == "pc-01"
    assert lease.leaseExpiresAtMs == 1_700_000_060_000

    clock[0] += 10_000
    renewed = mgr.heartbeat(progress=0.5, current_stage="ocr", processed_count=5, total_count=10)
    assert renewed.progress == pytest.approx(0.5)
    assert renewed.currentStage == "ocr"
    assert renewed.leaseExpiresAtMs == 1_700_000_070_000

    assert mgr.release() is True
    assert mgr.read_current() is None
    assert transport.exists(SCAN_LEASE_JSON_REL) is False


def test_f9_t1_snapshot_writer_staged_commit_sha256_and_manifest_swap(tmp_path: Path) -> None:
    transport = init_portable_library(tmp_path / "lib", library_id="lib-snap")
    writer = SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_100_000)

    payload = SnapshotPayload(
        library_id="lib-snap",
        media=[{"filePath": "ext://lib-snap/a.jpg", "mediaKey": "a" * 64, "syncTier": "PC_HIGH"}],
        spaces=["sem:test"],
    )
    manifest = writer.publish_atomic(payload, task_id="t-snap-1")

    assert transport.exists(MANIFEST_CURRENT_JSON_REL) is True
    assert transport.list_rel_files(STAGING_DIR_REL) == []
    current = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    assert current.snapshotVersion == manifest.snapshotVersion
    assert current.mediaCount == 1
    assert current.spaces == ["sem:test"]

    media_shard = next(s for s in current.shards if s.name == "media")
    shard_bytes = transport.read_bytes(media_shard.relPath)
    assert len(shard_bytes) == media_shard.byteSize
    assert hashlib.sha256(shard_bytes).hexdigest() == media_shard.sha256


def test_f9_t1_compactor_merges_patches_and_deltas_lww_and_cleans_patches(tmp_path: Path) -> None:
    transport = init_portable_library(tmp_path / "lib", library_id="lib-cmp")
    writer = SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000)
    writer.publish_atomic(
        SnapshotPayload(
            library_id="lib-cmp",
            media=[{"filePath": "ext://lib-cmp/p1.jpg", "mediaKey": "1" * 64, "syncTier": "LOCAL", "isFavorite": False}],
        ),
        task_id="seed",
    )

    patch_bytes = make_patch_zip_bytes(
        1_700_000_001_000,
        {
            "media": [
                {
                    "filePath": "ext://lib-cmp/p2.jpg",
                    "mediaKey": "2" * 64,
                    "syncTier": "MOBILE_FALLBACK",
                    "isFavorite": False,
                }
            ]
        },
    )
    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/phone_001.zip", patch_bytes)

    ops_dev_a = [
        DeltaOp("op-1", "devA", 2000, "FAVORITE", {"filePath": "ext://lib-cmp/p1.jpg", "isFavorite": True}),
    ]
    ops_dev_b = [
        DeltaOp("op-2", "devB", 3000, "FAVORITE", {"filePath": "ext://lib-cmp/p1.jpg", "isFavorite": False}),
        DeltaOp("op-3", "devB", 3010, "FAVORITE", {"filePath": "ext://lib-cmp/p2.jpg", "isFavorite": True}),
    ]
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/devA.ndjson",
        "".join(op.to_json() + "\n" for op in ops_dev_a).encode("utf-8"),
    )
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/devB.ndjson",
        "".join(op.to_json() + "\n" for op in ops_dev_b).encode("utf-8"),
    )

    compactor = Compactor(transport, library_id="lib-cmp")
    res = compactor.compact_and_publish(task_id="cmp-1")

    assert res.compacted_patches == ["phone_001.zip"]
    assert res.applied_delta_ops == 3
    # Patches deleted post-swap; deltas retained append-only with compactedDeltaOffsets cursor
    assert transport.list_rel_files(PATCHES_DIR_REL) == []
    assert sorted(transport.list_rel_files(DELTAS_DIR_REL)) == [
        f"{DELTAS_DIR_REL}/devA.ndjson",
        f"{DELTAS_DIR_REL}/devB.ndjson",
    ]
    assert res.manifest.compactedDeltaOffsets["devA"] > 0
    assert res.manifest.compactedDeltaOffsets["devB"] > 0

    media_by_path = {m["filePath"]: m for m in res.payload.media}
    # devB ts=3000 beats devA ts=2000
    assert media_by_path["ext://lib-cmp/p1.jpg"]["isFavorite"] is False
    assert media_by_path["ext://lib-cmp/p2.jpg"]["isFavorite"] is True

    # Re-running compact does not replay already-offset deltas
    res2 = compactor.compact_and_publish(task_id="cmp-2")
    assert res2.applied_delta_ops == 0


# ===========================================================================
# F10: 5-Slot Pipeline, Promotion & WebP (Tier 1: 5 tests)
# ===========================================================================


def test_f10_t1_batch_config_for_device_presets() -> None:
    assert BatchConfig.for_device("cuda") == BatchConfig(device="cuda", batch_size=32, ocr_batch_size=16)
    assert BatchConfig.for_device("DirectML") == BatchConfig(device="directml", batch_size=16, ocr_batch_size=8)
    assert BatchConfig.for_device("MPS") == BatchConfig(device="mps", batch_size=16, ocr_batch_size=8)
    assert BatchConfig.for_device(" cpu ") == BatchConfig(device="cpu", batch_size=4, ocr_batch_size=4)


def test_f10_t1_full_5_slot_and_vlm_pipeline_on_photo(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    transport = init_portable_library(lib_root, library_id="lib-f10")
    img_path = write_synthetic_image(lib_root / "DCIM" / "sample.jpg", width=800, height=600)
    raw_bytes = img_path.read_bytes()
    mk = compute_media_key("lib-f10", "DCIM/sample.jpg", len(raw_bytes), compute_fingerprint_head(raw_bytes))

    backends = make_full_backends(with_vlm=True, with_asr=False)
    runner = ImagePipelineRunner(backends, batch_config=BatchConfig.for_device("cpu"))
    results = runner.run_batches(
        transport,
        [MediaWorkItem(media_key=mk, rel_path="DCIM/sample.jpg", generate_thumbnails=True)],
        base_tmp=tmp_path,
        run_vlm=True,
    )

    assert len(results) == 1
    res = results[0]
    assert res.semantic is not None and res.semantic.to_dict()["syncTier"] == "PC_HIGH"
    assert res.scene is not None and res.scene.scene_type == "landscape"
    assert len(res.faces) == 1 and res.faces[0].face_key is not None
    assert res.ocr is not None and "RECEIPT 2026" in res.ocr.text
    assert res.quality is not None and res.quality.score == pytest.approx(0.88)
    assert res.vlm is not None and "Sunset" in res.vlm.vlm_summary
    assert "RECEIPT 2026" in res.fts_text and "Sunset" in res.fts_text
    assert {st.stage_id for st in res.updated_states} == {
        STAGE_SEMANTIC,
        STAGE_SCENE,
        STAGE_FACE,
        STAGE_OCR,
        STAGE_QUALITY,
    }


def test_f10_t1_stage_promotion_planner_promotes_fallback_and_upgrades() -> None:
    planner = StagePromotionPlanner(
        {
            STAGE_SEMANTIC: StageModelConfig(STAGE_SEMANTIC, "pc:clip:siglip2", 2),
            STAGE_OCR: StageModelConfig(STAGE_OCR, "pc:ocr:ppocrv5", 2),
            STAGE_FACE: StageModelConfig(STAGE_FACE, "pc:face:scrfd", 1),
        }
    )
    existing = [
        # Already PC_HIGH at current version -> skip
        StageState(STAGE_FACE, "pc:face:scrfd", 1, tier="PC_HIGH"),
        # Mobile fallback -> must promote even if model_version >= 1
        StageState(STAGE_OCR, "mobile:mlkit", 5, tier="MOBILE_FALLBACK"),
        # Old PC_HIGH model_version=1 -> must re-run for v2
        StageState(STAGE_SEMANTIC, "pc:clip:siglip2", 1, tier="PC_HIGH"),
    ]
    planned = planner.plan_item("mk-1", existing)
    assert planned == [STAGE_SEMANTIC, STAGE_OCR]
    assert planner.evaluate_stage("mk-1", STAGE_FACE, existing[0]).reason == "unchanged_pc_high"
    assert planner.evaluate_stage("mk-1", STAGE_OCR, existing[1]).reason == "tier_promotion"
    assert planner.evaluate_stage("mk-1", STAGE_SEMANTIC, existing[2]).reason == "model_upgraded"


def test_f10_t1_export_v2_text_companion_package_to_models_dir(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    init_portable_library(lib_root, library_id="lib-mod")
    cfg = TextCompanionConfig(
        provider_id="imported:semantic:siglip2_v2",
        model_id="siglip2-base",
        display_name="SigLIP2 Companion",
        model_version=2,
        embedding_dim=16,
        tokenizer_type="sentencepiece",
        text_model_bytes=make_text_onnx(seq_len=64, embedding_dim=16, output_rank=3),
        max_seq_len=64,
        context_length=64,
        pooling="mean",
        nfkc_normalize=True,
        skip_english_translation=True,
        sp_model_bytes=make_synthetic_sp_model(),
    )
    rel_zip = companion_package_rel_path(cfg.space_id)
    assert rel_zip == f".localalbum/models/{cfg.space_id}/text_package.zip"

    out_path = export_text_companion_package(cfg, lib_root / rel_zip)
    assert out_path.is_file()
    report = pmz.validate_zip(out_path)
    assert report.manifest["schemaVersion"] == 2
    assert report.manifest["mode"] == "text_only_companion"
    assert report.manifest["contract"]["skipEnglishTranslation"] is True


def test_f10_t1_webp_thumbnails_256_1280_192_generated(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    transport = init_portable_library(lib_root, library_id="lib-thumb")
    src = write_synthetic_image(lib_root / "photo.png", width=2000, height=1000, fmt="PNG")
    mk = "b" * 64
    face_det = FaceDetection(box_norm=(0.2, 0.2, 0.6, 0.8), embedding=[1.0, 0.0])

    written = write_webp_thumbnails(transport, mk, src, faces=[face_det])
    grid_rel = thumb_rel_path("grid", mk)
    prev_rel = thumb_rel_path("preview", mk)
    fk = face_det.resolve_face_key(mk)
    face_rel = thumb_rel_path("faces", fk)
    assert grid_rel in written and prev_rel in written and face_rel in written

    with Image.open(io.BytesIO(transport.read_bytes(grid_rel))) as im:
        assert im.format == "WEBP"
        assert im.size == (256, 256)
    with Image.open(io.BytesIO(transport.read_bytes(prev_rel))) as im:
        assert im.format == "WEBP"
        assert im.size == (1280, 640)
    with Image.open(io.BytesIO(transport.read_bytes(face_rel))) as im:
        assert im.format == "WEBP"
        assert im.size == (192, 192)


# ===========================================================================
# F11: Video Deep AI & `feature_store` Markers (Tier 1: 5 tests)
# ===========================================================================


def test_f11_t1_ffmpeg_shot_change_and_uniform_keyframe_extraction(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "clip.mp4", duration_sec=2.5, with_audio=True, scene_switch=True)
    probe = probe_video_ffprobe(clip)
    assert probe.duration_ms >= 2000
    assert probe.has_audio is True

    kf_dir = tmp_path / "kf"
    kf_dir.mkdir()
    frames = extract_keyframes_ffmpeg(clip, kf_dir, probe=probe, interval_seconds=1.0)
    assert len(frames) >= 2
    timestamps = [f.timestamp_ms for f in frames]
    assert timestamps == sorted(timestamps)
    for f in frames:
        assert f.path.is_file() and f.path.stat().st_size > 0


def test_f11_t1_intra_video_face_dedup_cosine_065(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "faces.mp4", duration_sec=2.0, with_audio=False, scene_switch=True)
    ws = tmp_path / "ws"
    ws.mkdir()
    mk = "c" * 64

    class _SeqFaceBackend:
        provider_id = "pc:face:scrfd"
        model_id = "scrfd"
        model_version = 1

        def detect_faces(self, image_paths: Any) -> list[list[FaceDetection]]:
            out: list[list[FaceDetection]] = []
            for idx, _p in enumerate(image_paths):
                if idx == 0:
                    out.append([FaceDetection((0.1, 0.1, 0.3, 0.3), [1.0, 0.0, 0.0], confidence=0.80)])
                elif idx == 1:
                    out.append([
                        FaceDetection((0.12, 0.12, 0.34, 0.34), [0.99, 0.14, 0.0], confidence=0.95),
                        FaceDetection((0.5, 0.2, 0.7, 0.5), [0.0, 0.0, 1.0], confidence=0.90),
                    ])
                else:
                    out.append([])
            return out

    res = process_video(
        clip,
        ws,
        PipelineBackends(face=_SeqFaceBackend()),  # type: ignore[arg-type]
        media_key=mk,
        face_dedup_cosine=0.65,
        interval_seconds=0.8,
    )
    assert len(res.faces) == 2
    assert res.faces[0].confidence == pytest.approx(0.95)
    assert res.faces[0].face_key == compute_face_key(mk, (0.12, 0.12, 0.34, 0.34))
    assert res.faces[1].confidence == pytest.approx(0.90)


def test_f11_t1_smart_cover_selection_sharpness_and_subject_bonus(tmp_path: Path) -> None:
    blurry = write_synthetic_image(tmp_path / "blurry.jpg", width=320, height=240, color=(128, 128, 128))
    sharp = tmp_path / "sharp.jpg"
    im = Image.new("RGB", (320, 240), (20, 20, 20))
    for y in range(0, 240, 4):
        for x in range(0, 320, 4):
            if ((x + y) // 4) % 2 == 0:
                im.putpixel((x, y), (240, 240, 240))
    im.save(sharp, format="JPEG")

    from localalbum_scanner.video_pipeline import ExtractedKeyframe, compute_laplacian_sharpness

    s_blur = compute_laplacian_sharpness(blurry)
    s_sharp = compute_laplacian_sharpness(sharp)
    best = select_best_cover_frame(
        [ExtractedKeyframe(blurry, 0, 0), ExtractedKeyframe(sharp, 1000, 1)],
        [s_blur, s_sharp],
        [[], [FaceDetection((0.2, 0.2, 0.6, 0.6), [1.0, 0.0], confidence=0.95)]],
        [0.4, 0.9],
    )
    assert best.path == sharp


def test_f11_t1_segmented_semantic_embeddings_monotonic(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "seg.mp4", duration_sec=2.4, with_audio=False, scene_switch=True)
    ws = tmp_path / "ws"
    ws.mkdir()
    backends = make_full_backends(with_vlm=False, with_asr=False)
    res = process_video(clip, ws, backends, media_key="d" * 64, interval_seconds=1.0)

    assert len(res.segment_embeddings) >= 2
    for idx, seg in enumerate(res.segment_embeddings):
        assert seg.segment_index == idx
        assert 0 <= seg.start_ms <= seg.end_ms
        assert seg.space_id == backends.semantic.space_id  # type: ignore[union-attr]
        d = seg.to_dict()
        assert d["syncTier"] == "PC_HIGH"
        assert d["segmentIndex"] == idx


def test_f11_t1_wav_asr_ocr_vlm_fts_and_timeline_markers(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "av.mp4", duration_sec=2.2, with_audio=True, scene_switch=True)
    ws = tmp_path / "ws"
    ws.mkdir()
    backends = make_full_backends(with_vlm=True, with_asr=True)

    res = process_video(clip, ws, backends, media_key="e" * 64, interval_seconds=1.0)
    assert res.has_audio is True
    assert "hello beach" in res.asr_text
    assert "RECEIPT 2026" in res.ocr_text
    assert "Sunset at mountain peak" in res.vlm_summary
    assert "hello beach" in res.fts_text and "RECEIPT 2026" in res.fts_text

    kinds = {m.kind for m in res.timeline_markers}
    assert {"face", "asr", "ocr", "vlm"}.issubset(kinds)
    assert res.feature_store_entry.plugin_id == TIMELINE_MARKERS_PLUGIN_ID
    marker_payload = json.loads(res.feature_store_entry.data_json)
    assert len(marker_payload) == len(res.timeline_markers)


# ===========================================================================
# F12: Face Upgrade `IoU >= 0.5` Inheritance (Tier 1: 5 tests)
# ===========================================================================


def test_f12_t1_compute_iou_exact_overlap() -> None:
    # (0.0,0.0,0.4,0.4) area=0.16; (0.0,0.0,0.5,0.5) area=0.25; inter=0.16; union=0.25 -> 0.64
    iou = compute_iou((0.0, 0.0, 0.4, 0.4), (0.0, 0.0, 0.5, 0.5))
    assert iou == pytest.approx(0.64)
    iou_dict = compute_iou(
        {"boxLeft": 0.1, "boxTop": 0.1, "boxRight": 0.5, "boxBottom": 0.5},
        {"left": 0.1, "top": 0.1, "right": 0.5, "bottom": 0.5},
    )
    assert iou_dict == pytest.approx(1.0)


def test_f12_t1_single_cluster_inheritance_iou_064() -> None:
    old_faces = [FaceBoxRecord(media_key="m1", face_key="of1", cluster_uuid="clu-old", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4)]
    new_faces = [FaceBoxRecord(media_key="m1", face_key="nf1", cluster_uuid="clu-new", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5)]
    old_meta = {"clu-old": ClusterMeta("clu-old", person_name="Alice", status="ACTIVE", updated_at_ms=100)}
    old_tags = {"clu-old": {"家人", "同事"}}

    meta_out, tags_out = inherit_cluster_annotations(old_faces, new_faces, old_meta, old_tags)
    assert meta_out["clu-new"].person_name == "Alice"
    assert tags_out["clu-new"] == {"家人", "同事"}


def test_f12_t1_majority_vote_across_multiple_boxes() -> None:
    old_faces = [
        FaceBoxRecord(media_key="m1", face_key="of1", cluster_uuid="clu-A", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m2", face_key="of2", cluster_uuid="clu-A", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m3", face_key="of3", cluster_uuid="clu-B", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    new_faces = [
        FaceBoxRecord(media_key="m1", face_key="nf1", cluster_uuid="clu-target", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m2", face_key="nf2", cluster_uuid="clu-target", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m3", face_key="nf3", cluster_uuid="clu-target", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    old_meta = {
        "clu-A": ClusterMeta("clu-A", person_name="WinnerA"),
        "clu-B": ClusterMeta("clu-B", person_name="RunnerUpB"),
    }
    meta_out, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {})
    assert meta_out["clu-target"].person_name == "WinnerA"


def test_f12_t1_delta_person_name_and_tag_add_override_precedence() -> None:
    old_faces = [FaceBoxRecord(media_key="m1", face_key="of1", cluster_uuid="clu-old", box_left=0.1, box_top=0.1, box_right=0.5, box_bottom=0.5)]
    new_faces = [FaceBoxRecord(media_key="m1", face_key="nf1", cluster_uuid="clu-new", box_left=0.1, box_top=0.1, box_right=0.5, box_bottom=0.5)]
    old_meta = {"clu-old": ClusterMeta("clu-old", person_name="StaleName", updated_at_ms=50)}
    old_tags = {"clu-old": {"旧标签"}}

    overrides = FaceDeltaOverrides.from_delta_ops(
        [
            DeltaOp("d1", "phone", 200, "PERSON_NAME_SET", {"clusterUuid": "clu-old", "personName": "小明"}),
            DeltaOp("d2", "phone", 210, "PERSON_TAG_ADD", {"clusterUuid": "clu-old", "tagName": "#家人"}),
        ]
    )
    meta_out, tags_out = inherit_cluster_annotations(old_faces, new_faces, old_meta, old_tags, delta_overrides=overrides)
    assert meta_out["clu-new"].person_name == "小明"
    assert {"旧标签", "家人"}.issubset(tags_out["clu-new"])


def test_f12_t1_delta_face_reassign_updates_voting_target() -> None:
    old_faces = [FaceBoxRecord(media_key="m1", face_key="of1", cluster_uuid="clu-src", box_left=0.1, box_top=0.1, box_right=0.5, box_bottom=0.5)]
    new_faces = [FaceBoxRecord(media_key="m1", face_key="nf1", cluster_uuid="clu-new", box_left=0.1, box_top=0.1, box_right=0.5, box_bottom=0.5)]
    old_meta = {
        "clu-src": ClusterMeta("clu-src", person_name="WrongPerson"),
        "clu-dst": ClusterMeta("clu-dst", person_name="ReassignedPerson"),
    }
    overrides = FaceDeltaOverrides.from_delta_ops(
        [
            DeltaOp(
                "d-re",
                "phone",
                300,
                "FACE_REMOVE_OR_REASSIGN",
                {"faceKey": "of1", "action": "REASSIGN", "targetClusterUuid": "clu-dst"},
            )
        ]
    )
    meta_out, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=overrides)
    assert meta_out["clu-new"].person_name == "ReassignedPerson"


# ===========================================================================
# F13: LAN Server, Web Console, Tray & CLI (Tier 1: 5 tests)
# ===========================================================================


def test_f13_t1_lan_capabilities_over_live_tcp(tmp_path: Path) -> None:
    backends = make_full_backends(with_vlm=True, with_asr=True)
    sem: FakeSemanticBackend = backends.semantic  # type: ignore[assignment]
    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, base_tmp=tmp_path, device_name="Studio-PC"),
        backends=backends,
        text_packages={sem.space_id: b"PK\x03\x04dummy"},
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        status, _, body = http_request(f"{srv.base_url}/api/lan/v1/capabilities")
        assert status == 200
        data = json.loads(body.decode("utf-8"))
        assert data["statelessFaceClustering"] is True
        assert data["spaceId"] == sem.space_id
        assert data["textPackageAvailable"] is True
        assert data["vlmAvailable"] is True
        assert data["asrAvailable"] is True
        assert set(data["slots"].keys()) == {STAGE_SEMANTIC, STAGE_SCENE, STAGE_FACE, STAGE_OCR, STAGE_QUALITY}
        assert all(data["slots"][s]["available"] is True for s in data["slots"])


def test_f13_t1_lan_upgrade_image_multipart_live_tcp(tmp_path: Path) -> None:
    backends = make_full_backends(with_vlm=True, with_asr=False)
    svc = LanUpgradeService(LanServerConfig(host="127.0.0.1", port=0, base_tmp=tmp_path), backends=backends)
    img_bytes = make_synthetic_image_bytes(640, 480)
    mk = compute_media_key("lib-phone", "DCIM/p1.jpg", len(img_bytes), compute_fingerprint_head(img_bytes))
    body, ctype = encode_multipart_form(
        {"mediaKey": mk, "runVlm": "true"},
        {"file": ("p1.jpg", img_bytes, "image/jpeg")},
    )

    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        status, _, resp_bytes = http_request(
            f"{srv.base_url}/api/lan/v1/upgrade/image",
            method="POST",
            raw_body=body,
            headers={"Content-Type": ctype},
        )
        assert status == 200
        payload = json.loads(resp_bytes.decode("utf-8"))
        assert payload["syncTier"] == "PC_HIGH"
        assert len(payload["embeddings"]) == 1
        assert "RECEIPT 2026" in payload["ocrText"]
        assert "Sunset" in payload["vlmSummary"]
        assert len(payload["faces"]) == 1
        face = payload["faces"][0]
        assert face["faceKey"] == compute_face_key(mk, (0.15, 0.20, 0.55, 0.65))
        assert "clusterId" not in face and "clusterUuid" not in face and "personName" not in face


def test_f13_t1_lan_upgrade_video_chunked_upload_and_process(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "lan_vid.mp4", duration_sec=2.0, with_audio=True)
    raw_video = clip.read_bytes()
    mid = len(raw_video) // 2
    mk = compute_media_key("lib-phone", "DCIM/v1.mp4", len(raw_video), compute_fingerprint_head(raw_video))

    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, base_tmp=tmp_path),
        backends=make_full_backends(with_vlm=True, with_asr=True),
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        b1, ct1 = encode_multipart_form(
            {"sessionId": "vid_sess_01", "chunkIndex": "0", "isLast": "false"},
            {"file": ("v1.mp4", raw_video[:mid], "video/mp4")},
        )
        st1, _, r1 = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=b1, headers={"Content-Type": ct1})
        assert st1 == 200
        assert json.loads(r1)["bytesReceived"] == mid

        b2, ct2 = encode_multipart_form(
            {"sessionId": "vid_sess_01", "chunkIndex": "1", "isLast": "true"},
            {"file": ("v1.mp4", raw_video[mid:], "video/mp4")},
        )
        st2, _, r2 = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=b2, headers={"Content-Type": ct2})
        assert st2 == 200
        assert json.loads(r2)["totalBytes"] == len(raw_video)

        st3, _, r3 = http_request(
            f"{srv.base_url}/api/lan/v1/upgrade/video/process",
            method="POST",
            json_body={"sessionId": "vid_sess_01", "mediaKey": mk},
        )
        assert st3 == 200
        proc_res = json.loads(r3.decode("utf-8"))
        assert proc_res["syncTier"] == "PC_HIGH"
        assert len(proc_res["segmentEmbeddings"]) >= 1
        assert proc_res["featureStore"][0]["pluginId"] == TIMELINE_MARKERS_PLUGIN_ID


def test_f13_t1_lan_stream_text_package_zip(tmp_path: Path) -> None:
    cfg = TextCompanionConfig(
        provider_id="imported:semantic:lan_stream",
        model_id="lan-stream",
        display_name="LAN Stream",
        model_version=1,
        embedding_dim=8,
        tokenizer_type="wordpiece",
        text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
        max_seq_len=32,
        vocab_txt_bytes=make_wordpiece_vocab_txt(),
    )
    zip_path = export_text_companion_package(cfg, tmp_path / "text_package.zip")
    expected_bytes = zip_path.read_bytes()

    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, base_tmp=tmp_path),
        text_packages={cfg.space_id: zip_path},
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        st, hdrs, body = http_request(f"{srv.base_url}/api/lan/v1/models/{cfg.space_id}/text_package.zip")
        assert st == 200
        assert hdrs.get("content-type", "").startswith("application/zip")
        assert body == expected_bytes


def test_f13_t1_web_console_and_cli_subcommands(tmp_path: Path) -> None:
    lib_dir = tmp_path / "portable_lib"
    write_synthetic_image(lib_dir / "2026" / "a.jpg")
    ws_tmp = tmp_path / "cli_tmp"
    ws_tmp.mkdir()
    env = {**os.environ, "PYTHONPATH": str(PC_SCANNER_SRC)}

    # CLI scan & compact
    scan_proc = subprocess.run(
        [sys.executable, "-m", "localalbum_scanner.cli", "--tmp-dir", str(ws_tmp), "scan", "--library", str(lib_dir), "--mode", "full"],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert scan_proc.returncode == 0, scan_proc.stderr
    assert (lib_dir / MANIFEST_CURRENT_JSON_REL).is_file()

    compact_proc = subprocess.run(
        [sys.executable, "-m", "localalbum_scanner.cli", "--tmp-dir", str(ws_tmp), "compact", "--library", str(lib_dir)],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert compact_proc.returncode == 0, compact_proc.stderr

    serve_check = subprocess.run(
        [sys.executable, "-m", "localalbum_scanner.cli", "--tmp-dir", str(ws_tmp), "serve", "--host", "127.0.0.1", "--port", "0", "--check"],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert serve_check.returncode == 0, serve_check.stderr

    # Web console routes via combined server
    cfg_path = tmp_path / "console.json"
    srv = build_serve_server(host="127.0.0.1", port=0, config_path=cfg_path, base_tmp=ws_tmp, run_scans_inline=True)
    with srv:
        st_idx, _, _ = http_request(f"{srv.base_url}/")
        assert st_idx == 200
        st_lib, _, lib_body = http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(lib_dir), "alias": "MainT7"})
        assert st_lib == 200
        assert json.loads(lib_body)["library"]["alias"] == "MainT7"
        st_ign, _, _ = http_request(f"{srv.base_url}/api/console/ignore-rules", method="PUT", json_body={"ignoreDirNames": [".thumbnails"], "ignorePatterns": [r"\.bak$"]})
        assert st_ign == 200
        st_watch, _, _ = http_request(f"{srv.base_url}/api/console/watch", method="PUT", json_body={"autoWatch": True, "pollIntervalSeconds": 10})
        assert st_watch == 200
        st_scan, _, _ = http_request(f"{srv.base_url}/api/console/scans", method="POST", json_body={"mode": "compact", "libraryPath": str(lib_dir)})
        assert st_scan in (200, 202)
        st_prog, _, prog_body = http_request(f"{srv.base_url}/api/console/progress")
        assert st_prog == 200
        assert json.loads(prog_body)["status"] == "completed"


# ===========================================================================
# F23: Cross-Platform Parity & Simulated Harnesses (Tier 1: 5 tests)
# ===========================================================================


def test_f23_t1_golden_media_key_and_face_key_parity() -> None:
    vectors = [
        ("lib-a", "DCIM/2026/IMG_0001.jpg", b"abc123", (0.1, 0.2, 0.3, 0.4)),
        ("lib-b", "2026/春节/团圆照.png", b"xyz" * 2000, (0.255, 0.334, 0.755, 0.888)),
    ]
    for lib_id, rel, data, box in vectors:
        fp = compute_fingerprint_head(data)
        mk = compute_media_key(lib_id, rel, len(data), fp)
        assert mk == reference_media_key(lib_id, rel, len(data), data)
        fk = compute_face_key(mk, box)
        assert fk == reference_face_key(mk, *box)
        assert thumb_rel_path("grid", mk) == f".localalbum/thumbs/grid/{mk[:2]}/{mk[2:4]}/{mk}.webp"


def test_f23_t1_golden_delta_op_18_types_wire_parity() -> None:
    expected_ops = {
        "FAVORITE", "TRASH", "PURGE",
        "ALBUM_UPSERT", "ALBUM_MOVE", "ALBUM_DELETE", "ALBUM_MEMBER_ADD", "ALBUM_MEMBER_REMOVE",
        "TAG_UPSERT", "TAG_DELETE", "TAG_REF_ADD", "TAG_REF_REMOVE",
        "PERSON_NAME_SET", "PERSON_TAG_ADD", "PERSON_TAG_REMOVE", "PERSON_HIDE",
        "FACE_MERGE", "FACE_REMOVE_OR_REASSIGN",
    }
    assert set(DELTA_OP_TYPES) == expected_ops
    for idx, op_type in enumerate(sorted(expected_ops)):
        op = DeltaOp(f"op-{idx}", "dev-golden", 1000 + idx, op_type, {"key": f"v-{idx}"})
        parsed = json.loads(op.to_json())
        assert set(parsed.keys()) == {"opId", "deviceId", "timestampMs", "opType", "payload"}
        assert DeltaOp.from_dict(parsed) == op


def test_f23_t1_portable_library_fixture_roundtrip_with_compactor_and_scan(tmp_path: Path) -> None:
    lib_root = tmp_path / "fixture_lib"
    write_synthetic_image(lib_root / "2026" / "pic.jpg")
    summary = run_scan_command(lib_root, mode="full", backends=make_full_backends(with_vlm=False, with_asr=False), base_tmp=tmp_path)
    assert summary["mediaCount"] == 1

    transport = LocalFsTransport(lib_root)
    manifest = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    shard_names = {s.name for s in manifest.shards}
    assert shard_names == set(SNAPSHOT_TABLE_NAMES)
    out = Compactor(transport, library_id=manifest.libraryId).load_and_compact()
    assert len(out.payload.media) == 1
    assert len(out.payload.faces) == 1
    assert len(out.payload.embeddings) == 1


def test_f23_t1_model_package_v2_harness_roundtrip(tmp_path: Path) -> None:
    voc_bpe, mrg_bpe = make_byte_bpe_assets()
    configs = [
        TextCompanionConfig(
            provider_id="imported:semantic:wp_h",
            model_id="wp-h",
            display_name="WP Harness",
            model_version=1,
            embedding_dim=8,
            tokenizer_type="wordpiece",
            text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
            max_seq_len=32,
            vocab_txt_bytes=make_wordpiece_vocab_txt(),
        ),
        TextCompanionConfig(
            provider_id="imported:semantic:sp_h",
            model_id="sp-h",
            display_name="SP Harness",
            model_version=1,
            embedding_dim=8,
            tokenizer_type="sentencepiece",
            text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
            max_seq_len=32,
            sp_model_bytes=make_synthetic_sp_model(),
        ),
        TextCompanionConfig(
            provider_id="imported:semantic:bpe_h",
            model_id="bpe-h",
            display_name="BPE Harness",
            model_version=1,
            embedding_dim=8,
            tokenizer_type="byte_bpe",
            text_model_bytes=make_text_onnx(seq_len=77, embedding_dim=8),
            max_seq_len=77,
            vocab_bytes=voc_bpe,
            merges_bytes=mrg_bpe,
        ),
    ]
    for idx, cfg in enumerate(configs):
        zp = export_text_companion_package(cfg, tmp_path / f"pkg_{idx}.zip")
        rep = pmz.validate_zip(zp)
        assert rep.manifest["schemaVersion"] == 2
        assert rep.manifest["mode"] == "text_only_companion"


def test_f23_t1_live_lan_upgrade_harness_full_cycle(tmp_path: Path) -> None:
    backends = make_full_backends(with_vlm=True, with_asr=True)
    sem: FakeSemanticBackend = backends.semantic  # type: ignore[assignment]
    cfg = TextCompanionConfig(
        provider_id=f"imported:semantic:companion_harness",
        model_id="companion-h",
        display_name="Companion Harness",
        model_version=1,
        embedding_dim=8,
        tokenizer_type="wordpiece",
        text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
        max_seq_len=32,
        vocab_txt_bytes=make_wordpiece_vocab_txt(),
    )
    pkg_path = export_text_companion_package(cfg, tmp_path / "comp.zip")

    ws_root = tmp_path / "ws_harness"
    ws_root.mkdir()
    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, base_tmp=ws_root),
        backends=backends,
        text_packages={sem.space_id: pkg_path},
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        st_cap, _, _ = http_request(f"{srv.base_url}/api/lan/v1/capabilities")
        assert st_cap == 200
        body, ct = encode_multipart_form({}, {"file": ("a.jpg", make_synthetic_image_bytes(), "image/jpeg")})
        st_img, _, _ = http_request(f"{srv.base_url}/api/lan/v1/upgrade/image", method="POST", raw_body=body, headers={"Content-Type": ct})
        assert st_img == 200
        st_pkg, _, pkg_bytes = http_request(f"{srv.base_url}/api/lan/v1/models/{sem.space_id}/text_package.zip")
        assert st_pkg == 200 and pkg_bytes == pkg_path.read_bytes()

    assert list(ws_root.glob("localalbum_session_*")) == []
