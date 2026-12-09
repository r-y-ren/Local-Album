"""Tier 4 real-world PC end-to-end workflow tests (S4-01, S4-03, S4-04, S4-05, S4-11, S4-12)."""

from __future__ import annotations

import io
import json
import os
import stat
import subprocess
import sys
import time
import zipfile
from pathlib import Path

import pytest
from PIL import Image

import package_model_zip as pmz
from localalbum_scanner.cli import build_serve_server, run_scan_command
from localalbum_scanner.compactor import Compactor
from localalbum_scanner.iou_inheritance import (
    ClusterMeta,
    FaceBoxRecord,
    FaceDeltaOverrides,
    inherit_cluster_annotations,
)
from localalbum_scanner.lan_server import LanHttpServer, LanServerConfig, LanUpgradeService, create_lan_router
from localalbum_scanner.lease import LeaseConflictError, LeaseManager
from localalbum_scanner.pipeline import (
    STAGE_FACE,
    STAGE_OCR,
    STAGE_SEMANTIC,
    PipelineBackends,
    StagePromotionPlanner,
    StageState,
    TextCompanionConfig,
    companion_package_rel_path,
    export_text_companion_package,
)
from localalbum_scanner.protocol import (
    DELTAS_DIR_REL,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    DeltaOp,
    SnapshotManifest,
    compute_fingerprint_head,
    compute_media_key,
    thumb_rel_path,
    to_external_path,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport
from localalbum_scanner.video_pipeline import TIMELINE_MARKERS_PLUGIN_ID
from localalbum_scanner.workspace import UploadSessionTracker

import importlib.util

if "e2e_req_helpers" not in sys.modules:
    _spec = importlib.util.spec_from_file_location("e2e_req_helpers", Path(__file__).with_name("conftest.py"))
    _mod = importlib.util.module_from_spec(_spec)
    assert _spec and _spec.loader
    _spec.loader.exec_module(_mod)
    sys.modules["e2e_req_helpers"] = _mod

from e2e_req_helpers import (
    PC_SCANNER_SRC,
    FakeFaceBackend,
    FakeOcrBackend,
    FakeSemanticBackend,
    build_fake_onnxruntime_module,
    encode_multipart_form,
    generate_test_video,
    http_request,
    init_portable_library,
    make_byte_bpe_assets,
    make_full_backends,
    make_patch_zip_bytes,
    make_synthetic_image_bytes,
    make_synthetic_onnx_model,
    make_synthetic_sp_model,
    make_text_onnx,
    make_v1_visual_onnx,
    make_wordpiece_vocab_txt,
    write_synthetic_image,
)
from onnx import TensorProto


def test_s4_01_first_time_pc_indexing_console_scan_video_companion_and_zero_residue(tmp_path: Path) -> None:
    """S4-01 (PC Surface): Console rejects nested root (400), configures ignores, indexes photo+video+WebP+markers+v2 companion with zero residue."""
    t7_root = tmp_path / "T7_Portable"
    write_synthetic_image(t7_root / "2026" / "Trip" / "mountain.jpg", width=1600, height=1200)
    write_synthetic_image(t7_root / "2026" / "Scratch" / "skip.jpg", width=400, height=400)
    generate_test_video(t7_root / "2026" / "Trip" / "hike.mp4", duration_sec=2.1, with_audio=True, scene_switch=True)
    nested = t7_root / "2026"
    ws_tmp = tmp_path / "ws_s4_01"
    ws_tmp.mkdir()

    backends = make_full_backends(with_vlm=True, with_asr=True)
    sem: FakeSemanticBackend = backends.semantic  # type: ignore[assignment]

    with build_serve_server(
        host="127.0.0.1",
        port=0,
        config_path=tmp_path / "console.json",
        base_tmp=ws_tmp,
        backends=backends,
        run_scans_inline=True,
    ) as srv:
        assert http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(t7_root), "alias": "T7"})[0] == 200
        assert http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(nested)})[0] == 400
        assert http_request(f"{srv.base_url}/api/console/ignore-rules", method="PUT", json_body={"ignoreDirNames": ["Scratch"]})[0] == 200
        assert http_request(f"{srv.base_url}/api/console/models", method="PUT", json_body={"device": "cpu", "vlm": {"enabled": True}})[0] == 200
        assert http_request(f"{srv.base_url}/api/console/scans", method="POST", json_body={"mode": "full"})[0] in (200, 202)
        prog = json.loads(http_request(f"{srv.base_url}/api/console/progress")[2])
        assert prog["status"] == "completed"
        assert prog["totalCount"] == 2  # Scratch/skip.jpg excluded

    # Export SigLIP2 v2 text companion into `.localalbum/models/<spaceId>/text_package.zip`
    comp_cfg = TextCompanionConfig(
        provider_id="imported:semantic:siglip2_s401",
        model_id="siglip2-base",
        display_name="SigLIP2 Companion",
        model_version=2,
        embedding_dim=sem.embedding_dim,
        tokenizer_type="sentencepiece",
        text_model_bytes=make_text_onnx(seq_len=64, embedding_dim=sem.embedding_dim, output_rank=3),
        max_seq_len=64,
        pooling="mean",
        skip_english_translation=True,
        sp_model_bytes=make_synthetic_sp_model(),
    )
    pkg_out = export_text_companion_package(comp_cfg, t7_root / companion_package_rel_path(comp_cfg.space_id))
    assert pmz.validate_zip(pkg_out).manifest["mode"] == "text_only_companion"

    # Verify snapshot, WebP thumbnails, video markers, and zero workspace residue
    transport = LocalFsTransport(t7_root)
    comp = Compactor(transport)
    out = comp.load_and_compact()
    assert len(out.payload.media) == 2
    assert len(out.payload.video_segment_embeddings) >= 2
    assert out.payload.feature_store[0]["pluginId"] == TIMELINE_MARKERS_PLUGIN_ID

    photo_row = next(m for m in out.payload.media if m["relativePath"].endswith("mountain.jpg"))
    with Image.open(io.BytesIO(transport.read_bytes(thumb_rel_path("grid", photo_row["mediaKey"])))) as g_im:
        assert g_im.size == (256, 256)
    with Image.open(io.BytesIO(transport.read_bytes(thumb_rel_path("preview", photo_row["mediaKey"])))) as p_im:
        assert p_im.size == (1280, 960)
    assert list(ws_tmp.iterdir()) == []


def test_s4_03_multi_device_offline_online_deltas_cycle_resolution_and_cli_compact(tmp_path: Path) -> None:
    """S4-03 (PC Surface): Concurrent Phone A & Phone B deltas with album cycle & PURGE converge deterministically via `cli compact`."""
    lib_root = tmp_path / "lib_s403"
    transport = init_portable_library(lib_root, library_id="lib-s403")
    SnapshotWriter(transport, now_ms_fn=lambda: 1000).publish_atomic(
        SnapshotPayload(
            library_id="lib-s403",
            media=[
                {"filePath": "ext://lib-s403/p1.jpg", "mediaKey": "1" * 64, "isFavorite": False, "isTrashed": False},
                {"filePath": "ext://lib-s403/p2.jpg", "mediaKey": "2" * 64, "isFavorite": False, "isTrashed": False},
            ],
            custom_albums=[
                {"albumUuid": "alb-1", "parentUuid": None, "name": "Album1", "isDeleted": False},
                {"albumUuid": "alb-2", "parentUuid": None, "name": "Album2", "isDeleted": False},
            ],
        ),
        task_id="seed",
    )

    # Phone A queued offline edits + Album2 -> Album1
    phone_a_ops = [
        DeltaOp("a1", "phoneA", 1000, "FAVORITE", {"filePath": "ext://lib-s403/p1.jpg", "isFavorite": True}),
        DeltaOp("a2", "phoneA", 1500, "ALBUM_MOVE", {"albumUuid": "alb-2", "parentUuid": "alb-1"}),
    ]
    # Phone B online edits + Album1 -> Album2 (creates cycle!) + PURGE p2
    phone_b_ops = [
        DeltaOp("b1", "phoneB", 2000, "FAVORITE", {"filePath": "ext://lib-s403/p1.jpg", "isFavorite": False}),
        DeltaOp("b2", "phoneB", 2500, "ALBUM_MOVE", {"albumUuid": "alb-1", "parentUuid": "alb-2"}),
        DeltaOp("b3", "phoneB", 2600, "PURGE", {"filePath": "ext://lib-s403/p2.jpg"}),
    ]
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/phoneA.ndjson", "".join(o.to_json() + "\n" for o in phone_a_ops).encode("utf-8"))
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/phoneB.ndjson", "".join(o.to_json() + "\n" for o in phone_b_ops).encode("utf-8"))

    ws_tmp = tmp_path / "ws_s403"
    ws_tmp.mkdir()
    env = {**os.environ, "PYTHONPATH": str(PC_SCANNER_SRC)}
    proc = subprocess.run(
        [sys.executable, "-m", "localalbum_scanner.cli", "--tmp-dir", str(ws_tmp), "compact", "--library", str(lib_root)],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr

    out = Compactor(transport, library_id="lib-s403").load_and_compact()
    media = {m["filePath"]: m for m in out.payload.media}
    assert media["ext://lib-s403/p1.jpg"]["isFavorite"] is False  # Phone B ts=2000 wins
    assert "ext://lib-s403/p2.jpg" not in media  # Purged
    albums = {a["albumUuid"]: a for a in out.payload.custom_albums}
    assert albums["alb-2"]["parentUuid"] == "alb-1"
    assert albums["alb-1"]["parentUuid"] is None  # Cycle broken
    manifest = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    assert manifest.compactedDeltaOffsets["phoneA"] > 0
    assert manifest.compactedDeltaOffsets["phoneB"] > 0


def test_s4_04_face_model_upgrade_iou_inheritance_remove_face_and_v2_companion(tmp_path: Path) -> None:
    """S4-04 (PC Surface): Phone face rename/tags/remove deltas -> PC face model upgrade -> IoU>=0.5 inheritance & v2 companion."""
    old_faces = [
        FaceBoxRecord("m1", "", "fk-keep", "clu-old-1", 0.10, 0.10, 0.50, 0.50),
        FaceBoxRecord("m2", "", "fk-drop", "clu-old-1", 0.60, 0.60, 0.90, 0.90),
    ]
    new_faces = [
        # Overlaps fk-keep with IoU = 1.0 -> inherits
        FaceBoxRecord("m1", "", "fk-new-keep", "clu-new-1", 0.10, 0.10, 0.50, 0.50),
        # Overlaps only fk-drop which was removed -> must NOT inherit
        FaceBoxRecord("m2", "", "fk-new-drop", "clu-new-2", 0.60, 0.60, 0.90, 0.90),
    ]
    deltas = [
        DeltaOp("d1", "phone", 1000, "PERSON_NAME_SET", {"clusterUuid": "clu-old-1", "personName": "小明"}),
        DeltaOp("d2", "phone", 1010, "PERSON_TAG_ADD", {"clusterUuid": "clu-old-1", "tagName": "家人"}),
        DeltaOp("d3", "phone", 1020, "PERSON_TAG_ADD", {"clusterUuid": "clu-old-1", "tagName": "弟弟"}),
        DeltaOp("d4", "phone", 1030, "FACE_REMOVE_OR_REASSIGN", {"faceKey": "fk-drop", "action": "REMOVE"}),
    ]
    overrides = FaceDeltaOverrides.from_delta_ops(deltas)
    meta_out, tags_out = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {"clu-old-1": ClusterMeta("clu-old-1", person_name=None)},
        {},
        delta_overrides=overrides,
        iou_threshold=0.5,
    )
    assert meta_out["clu-new-1"].person_name == "小明"
    assert tags_out["clu-new-1"] == {"家人", "弟弟"}
    assert "clu-new-2" not in meta_out

    # Export v2 companion for offline semantic search
    cfg = TextCompanionConfig(
        provider_id="imported:semantic:s404_comp",
        model_id="s404-comp",
        display_name="S404 Companion",
        model_version=1,
        embedding_dim=8,
        tokenizer_type="wordpiece",
        text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
        max_seq_len=32,
        vocab_txt_bytes=make_wordpiece_vocab_txt(),
    )
    zip_out = export_text_companion_package(cfg, tmp_path / "s404_comp.zip")
    assert pmz.validate_zip(zip_out).manifest["schemaVersion"] == 2


def test_s4_05_lan_full_media_upgrade_drop_resume_and_120s_ttl_reaper(tmp_path: Path) -> None:
    """S4-05 (PC Surface): LAN capabilities -> Batch 1 image upgrade -> dropped video upload reaped at 120s -> resume fresh upload & process."""
    clock = [10_000_000]
    ws_tmp = tmp_path / "ws_s405"
    ws_tmp.mkdir()
    backends = make_full_backends(with_vlm=True, with_asr=True)
    sem: FakeSemanticBackend = backends.semantic  # type: ignore[assignment]

    comp_cfg = TextCompanionConfig(
        provider_id="imported:semantic:s405_comp",
        model_id="s405-comp",
        display_name="S405 Companion",
        model_version=1,
        embedding_dim=8,
        tokenizer_type="wordpiece",
        text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
        max_seq_len=32,
        vocab_txt_bytes=make_wordpiece_vocab_txt(),
    )
    pkg_path = export_text_companion_package(comp_cfg, tmp_path / "s405_text.zip")

    tracker = UploadSessionTracker(base_tmp=ws_tmp, default_ttl_seconds=120.0, now_ms_fn=lambda: clock[0])
    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, upload_ttl_seconds=120.0, reaper_interval_seconds=0.05, base_tmp=ws_tmp),
        backends=backends,
        tracker=tracker,
        text_packages={sem.space_id: pkg_path},
    )

    clip = generate_test_video(tmp_path / "phone_4k.mp4", duration_sec=2.0, with_audio=True)
    clip_bytes = clip.read_bytes()
    mid = len(clip_bytes) // 2

    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0, reap_fn=svc.reap_expired_uploads, reaper_interval_seconds=0.05) as srv:
        # 1) Capabilities
        cap = json.loads(http_request(f"{srv.base_url}/api/lan/v1/capabilities")[2])
        assert cap["textPackageAvailable"] is True

        # 2) Batch 1 image upgrade
        ib, ict = encode_multipart_form({}, {"file": ("batch1.jpg", make_synthetic_image_bytes(), "image/jpeg")})
        st_img, _, img_resp = http_request(f"{srv.base_url}/api/lan/v1/upgrade/image", method="POST", raw_body=ib, headers={"Content-Type": ict})
        assert st_img == 200
        assert json.loads(img_resp)["syncTier"] == "PC_HIGH"

        # 3) Dropped partial video upload -> reaped after 120s
        db, dct = encode_multipart_form({"sessionId": "dropped_vid", "chunkIndex": "0", "isLast": "false"}, {"file": ("v.mp4", clip_bytes[:mid], "video/mp4")})
        assert http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=db, headers={"Content-Type": dct})[0] == 200
        clock[0] += 120_000
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline and tracker.active_count() > 0:
            time.sleep(0.05)
        assert tracker.active_count() == 0
        assert http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/process", method="POST", json_body={"sessionId": "dropped_vid"})[0] == 404

        # 4) Resumed full video upload -> process succeeds
        rb1, rct1 = encode_multipart_form({"sessionId": "resumed_vid", "chunkIndex": "0", "isLast": "false"}, {"file": ("v.mp4", clip_bytes[:mid], "video/mp4")})
        rb2, rct2 = encode_multipart_form({"sessionId": "resumed_vid", "chunkIndex": "1", "isLast": "true"}, {"file": ("v.mp4", clip_bytes[mid:], "video/mp4")})
        assert http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=rb1, headers={"Content-Type": rct1})[0] == 200
        assert http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=rb2, headers={"Content-Type": rct2})[0] == 200
        st_p, _, proc_resp = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/process", method="POST", json_body={"sessionId": "resumed_vid"})
        assert st_p == 200
        assert len(json.loads(proc_resp)["segmentEmbeddings"]) >= 1

        # 5) Fetch companion zip
        st_z, _, zbytes = http_request(f"{srv.base_url}/api/lan/v1/models/{sem.space_id}/text_package.zip")
        assert st_z == 200 and zbytes == pkg_path.read_bytes()

    assert list(ws_tmp.glob("localalbum_session_*")) == []


def test_s4_11_mobile_fallback_lease_guard_and_pc_promotion_lifecycle(tmp_path: Path) -> None:
    """S4-11 (PC Surface): Mobile fallback patch + active lease conflict check -> PC scan promotes MOBILE_FALLBACK -> PC_HIGH & cleans patch."""
    lib_root = tmp_path / "lib_s411"
    transport = init_portable_library(lib_root, library_id="lib-s411")
    img = write_synthetic_image(lib_root / "DCIM" / "fallback_photo.jpg")
    raw = img.read_bytes()
    mk = compute_media_key("lib-s411", "DCIM/fallback_photo.jpg", len(raw), compute_fingerprint_head(raw))
    ext_path = to_external_path("lib-s411", "DCIM/fallback_photo.jpg")

    # Seed MOBILE_FALLBACK patch
    transport.write_bytes_atomic(
        f"{PATCHES_DIR_REL}/mobile_fallback_01.zip",
        make_patch_zip_bytes(
            1000,
            {
                "media": [{"filePath": ext_path, "mediaKey": mk, "syncTier": "MOBILE_FALLBACK", "ocrText": "mobile ocr"}],
                "analysis_state": [
                    {"filePath": ext_path, "stageId": STAGE_SEMANTIC, "providerId": "mobile:clip", "modelVersion": 1, "syncTier": "MOBILE_FALLBACK"},
                    {"filePath": ext_path, "stageId": STAGE_OCR, "providerId": "mobile:mlkit", "modelVersion": 1, "syncTier": "MOBILE_FALLBACK"},
                ],
            },
        ),
    )

    # Active PC lease blocks concurrent writer
    lease_mgr = LeaseManager(transport, ttl_ms=60_000)
    lease_mgr.acquire("scan", "pc-owner", "PC")
    with pytest.raises(LeaseConflictError):
        LeaseManager(transport, ttl_ms=60_000).acquire("fallback", "phone-owner", "Phone")
    lease_mgr.release()

    # Now PC scan runs and promotes MOBILE_FALLBACK -> PC_HIGH and deletes patch post-swap
    backends = make_full_backends(with_vlm=False, with_asr=False)
    summary = run_scan_command(lib_root, mode="incremental", backends=backends, base_tmp=tmp_path)
    assert summary["processedCount"] == 1
    assert transport.list_rel_files(PATCHES_DIR_REL) == []

    out = Compactor(transport, library_id="lib-s411").load_and_compact()
    media_row = out.payload.media[0]
    assert media_row["syncTier"] == "PC_HIGH"
    assert media_row["ocrText"] == "RECEIPT 2026"
    assert all(st["syncTier"] == "PC_HIGH" for st in out.payload.analysis_state)


def test_s4_12_model_package_v2_supply_chain_security_and_validation_matrix(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """S4-12 (PC Surface): Pack & validate v1 + v2 packages (`--verify-ort`) and reject all adversarial supply-chain payloads."""
    monkeypatch.setitem(sys.modules, "onnxruntime", build_fake_onnxruntime_module())

    # 1) Valid v1 dual-encoder
    vis_p = tmp_path / "vis.onnx"
    txt_v1_p = tmp_path / "txt_v1.onnx"
    voc_p = tmp_path / "vocab.json"
    mrg_p = tmp_path / "merges.txt"
    vis_p.write_bytes(make_v1_visual_onnx(224, 8))
    txt_v1_p.write_bytes(make_text_onnx(seq_len=77, embedding_dim=8))
    vb, mb = make_byte_bpe_assets()
    voc_p.write_bytes(vb)
    mrg_p.write_bytes(mb)
    v1_out = tmp_path / "v1_valid.zip"
    assert pmz.main(
        [
            "pack", "--output", str(v1_out), "--slot", "semantic", "--schema-version", "1",
            "--provider-id", "imported:semantic:s412_v1", "--model-id", "s412-v1", "--display-name", "S412 V1",
            "--visual-model", str(vis_p), "--text-model", str(txt_v1_p),
            "--vocab", str(voc_p), "--merges", str(mrg_p),
            "--image-size", "224", "--context-length", "77", "--embedding-dim", "8", "--verify-ort",
        ]
    ) == 0

    # 2) Valid v2 companion
    v2_out = export_text_companion_package(
        TextCompanionConfig(
            provider_id="imported:semantic:s412_v2",
            model_id="s412-v2",
            display_name="S412 V2",
            model_version=1,
            embedding_dim=8,
            tokenizer_type="wordpiece",
            text_model_bytes=make_text_onnx(seq_len=32, embedding_dim=8),
            max_seq_len=32,
            vocab_txt_bytes=make_wordpiece_vocab_txt(),
        ),
        tmp_path / "v2_valid.zip",
    )
    assert pmz.validate_zip(v2_out, verify_ort=True).ort_verified is True

    # 3) Adversarial supply-chain zips all rejected
    base_manifest = {
        "schemaVersion": 2,
        "slotId": "semantic",
        "mode": "text_only_companion",
        "architectureFamily": "clip_dual_encoder_onnx",
        "providerId": "imported:semantic:adv",
        "modelId": "adv",
        "displayName": "Adv",
        "modelVersion": 1,
        "runtime": "onnx",
        "files": {"textModel": "text.onnx", "vocabTxt": "vocab.txt"},
        "contract": {"tokenizerType": "wordpiece", "maxSeqLen": 16, "embeddingDim": 8},
    }
    good_onnx = make_text_onnx(seq_len=16, embedding_dim=8)
    good_vtxt = make_wordpiece_vocab_txt()

    # 3a) Zip-slip
    z_slip = tmp_path / "adv_slip.zip"
    with zipfile.ZipFile(z_slip, "w") as zf:
        zf.writestr("manifest.json", json.dumps(base_manifest))
        zf.writestr("../evil.txt", "x")
        zf.writestr("text.onnx", good_onnx)
        zf.writestr("vocab.txt", good_vtxt)
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(z_slip)

    # 3b) External ONNX data
    z_ext = tmp_path / "adv_ext.zip"
    with zipfile.ZipFile(z_ext, "w") as zf:
        zf.writestr("manifest.json", json.dumps(base_manifest))
        zf.writestr(
            "text.onnx",
            make_synthetic_onnx_model(
                inputs=[("input_ids", TensorProto.INT64, [1, 16])],
                outputs=[("text_embeds", TensorProto.FLOAT, [1, 8])],
                external_initializer=True,
            ),
        )
        zf.writestr("vocab.txt", good_vtxt)
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(z_ext)

    # 3c) Custom op domain
    z_dom = tmp_path / "adv_dom.zip"
    with zipfile.ZipFile(z_dom, "w") as zf:
        zf.writestr("manifest.json", json.dumps(base_manifest))
        zf.writestr(
            "text.onnx",
            make_synthetic_onnx_model(
                inputs=[("input_ids", TensorProto.INT64, [1, 16])],
                outputs=[("text_embeds", TensorProto.FLOAT, [1, 8])],
                extra_opsets=[("com.custom.op", 1)],
                node_domain="com.custom.op",
            ),
        )
        zf.writestr("vocab.txt", good_vtxt)
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(z_dom)
