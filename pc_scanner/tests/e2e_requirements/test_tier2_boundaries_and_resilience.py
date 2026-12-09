"""Tier 2 boundary, corner-case, and fail-closed requirement tests for all 9 Python features."""

from __future__ import annotations

import asyncio
import io
import json
import logging
import os
import stat
import subprocess
import sys
import time
import zipfile
from pathlib import Path
from typing import Any

import pytest
from onnx import TensorProto
from PIL import Image

import package_model_zip as pmz
from localalbum_scanner.cli import run_scan_command
from localalbum_scanner.compactor import Compactor
from localalbum_scanner.iou_inheritance import (
    ClusterMeta,
    FaceBoxRecord,
    FaceDeltaOverrides,
    compute_iou,
    inherit_cluster_annotations,
)
from localalbum_scanner.lan_server import (
    LanHttpServer,
    LanServerConfig,
    LanUpgradeService,
    create_lan_router,
)
from localalbum_scanner.lease import LeaseConflictError, LeaseLostError, LeaseManager
from localalbum_scanner.logging_guard import PrivacyLogFilter
from localalbum_scanner.pipeline import (
    STAGE_SEMANTIC,
    BatchConfig,
    ImagePipelineRunner,
    MediaWorkItem,
    PipelineBackends,
    StageState,
    encode_webp_preview,
)
from localalbum_scanner.protocol import (
    DELTAS_DIR_REL,
    LOCALALBUM_DIR,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    STAGING_DIR_REL,
    DeltaOp,
    SnapshotManifest,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    is_ignored_rel_path,
    normalize_rel_path,
    parse_external_path,
    to_external_path,
    validate_library_root_non_nested,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport, SmbTransport, TransportError, TransportReadOnlyError
from localalbum_scanner.video_pipeline import (
    ExtractedKeyframe,
    process_video,
)
from localalbum_scanner.web_app import WebConsoleConfig, WebConsoleService, create_console_router
from localalbum_scanner.workspace import (
    SessionWorkspace,
    UploadSessionTracker,
    sweep_orphaned_session_workspaces,
)
from localalbum_scanner.pipeline import FaceDetection

import importlib.util
if "e2e_req_helpers" not in sys.modules:
    _spec = importlib.util.spec_from_file_location("e2e_req_helpers", Path(__file__).with_name("conftest.py"))
    _mod = importlib.util.module_from_spec(_spec)
    assert _spec and _spec.loader
    _spec.loader.exec_module(_mod)
    sys.modules["e2e_req_helpers"] = _mod

from e2e_req_helpers import (
    PC_SCANNER_SRC,
    SCRIPTS_DIR,
    FakeAsrBackend,
    FakeFaceBackend,
    FakeOcrBackend,
    FakeSceneBackend,
    FakeSemanticBackend,
    FakeSmbClient,
    encode_multipart_form,
    generate_test_video,
    http_request,
    init_portable_library,
    make_byte_bpe_assets,
    make_full_backends,
    make_patch_zip_bytes,
    make_synthetic_image_bytes,
    make_synthetic_onnx_model,
    make_text_onnx,
    make_v1_visual_onnx,
    make_wordpiece_vocab_txt,
    reference_face_key,
    reference_media_key,
    write_synthetic_image,
)


# ===========================================================================
# F1: Protocol & Deterministic Keys (Tier 2: 5 tests)
# ===========================================================================


def test_f1_t2_rejects_backslash_leading_slash_only_and_dotdot_traversal() -> None:
    for bad in ("", "   ", "/", "///", r"a\b.jpg", "../secret.jpg", "a/../b.jpg", "./a.jpg", "a/./b.jpg", "a\0b.jpg"):
        with pytest.raises(ValueError):
            normalize_rel_path(bad)
        with pytest.raises(ValueError):
            to_external_path("lib-1", bad)

    assert parse_external_path("ext://lib-1/../escape.jpg") is None
    assert parse_external_path("ext://lib-1/a\\b.jpg") is None
    assert parse_external_path("file:///etc/passwd") is None


def test_f1_t2_rejects_negative_or_bool_file_size_and_empty_library_id() -> None:
    fp = "a" * 64
    with pytest.raises(ValueError):
        compute_media_key("lib-1", "a.jpg", -1, fp)
    with pytest.raises(ValueError):
        compute_media_key("lib-1", "a.jpg", True, fp)  # type: ignore[arg-type]
    with pytest.raises(ValueError):
        compute_media_key("", "a.jpg", 10, fp)
    with pytest.raises(ValueError):
        compute_media_key("lib/bad", "a.jpg", 10, fp)
    with pytest.raises(ValueError):
        compute_media_key("lib-1", "a.jpg", 10, "not-hex")


def test_f1_t2_face_key_clamping_0004_jitter_and_half_up_rounding() -> None:
    mk = "0" * 64
    # Out-of-range coordinates clamp to [0.0, 1.0]
    assert compute_face_key(mk, (-0.5, -0.01, 1.2, 2.5)) == compute_face_key(mk, (0.0, 0.0, 1.0, 1.0))
    # 0.0004 jitter around 0.2500 rounds to same 250 thousandth
    assert compute_face_key(mk, (0.2500, 0.2500, 0.7500, 0.7500)) == compute_face_key(
        mk, (0.2504, 0.2496, 0.7504, 0.7496)
    )
    # Half-up parity (0.0025 -> 3, NOT Python banker's rounding 2)
    fk_half = compute_face_key(mk, (0.0025, 0.0125, 0.5005, 0.9995))
    assert fk_half == reference_face_key(mk, 0.0025, 0.0125, 0.5005, 0.9995)


def test_f1_t2_validate_library_root_non_nested_rejects_all_nesting(tmp_path: Path) -> None:
    root_a = tmp_path / "LibraryA"
    root_a.mkdir()
    (root_a / LOCALALBUM_DIR).mkdir()
    existing = [root_a]

    # Same root
    with pytest.raises(ValueError):
        validate_library_root_non_nested(root_a, existing)
    # Child of existing root
    child = root_a / "SubFolder"
    child.mkdir()
    with pytest.raises(ValueError):
        validate_library_root_non_nested(child, existing)
    # Parent of existing root
    with pytest.raises(ValueError):
        validate_library_root_non_nested(tmp_path, existing)
    # Ancestor already contains `.localalbum` even when existing_roots=[]
    deep_child = root_a / "2026" / "Trip"
    deep_child.mkdir(parents=True)
    with pytest.raises(ValueError):
        validate_library_root_non_nested(deep_child, [])
    # Blank root
    with pytest.raises(ValueError):
        validate_library_root_non_nested("   ", [])


def test_f1_t2_localalbum_never_traversed_even_with_empty_ignore_rules() -> None:
    assert is_ignored_rel_path(".localalbum/library.json", ignore_dir_names=frozenset(), nomedia_dirs=frozenset(), ignore_patterns=[]) is True
    assert is_ignored_rel_path(".localalbum/thumbs/grid/ab/cd/x.webp", ignore_dir_names=frozenset(), nomedia_dirs=frozenset(), ignore_patterns=[]) is True
    assert is_ignored_rel_path("2026/.hidden_dir/photo.jpg", ignore_dir_names=frozenset(), nomedia_dirs=frozenset(), ignore_patterns=[]) is True


# ===========================================================================
# F2: `SessionWorkspace` & `PrivacyLogFilter` (Tier 2: 5 tests)
# ===========================================================================


def test_f2_t2_session_workspace_cleans_up_after_runtime_error(tmp_path: Path) -> None:
    captured: list[Path] = []
    with pytest.raises(RuntimeError, match="boom"):
        with SessionWorkspace(base_tmp=tmp_path) as ws:
            captured.append(ws)
            (ws / "tmp.bin").write_bytes(b"123")
            raise RuntimeError("boom")
    assert len(captured) == 1
    assert not captured[0].exists()


def test_f2_t2_session_workspace_cleans_up_after_keyboard_interrupt_and_cancelled_error(tmp_path: Path) -> None:
    for exc_cls in (KeyboardInterrupt, asyncio.CancelledError):
        captured: list[Path] = []
        with pytest.raises(exc_cls):
            with SessionWorkspace(base_tmp=tmp_path) as ws:
                captured.append(ws)
                (ws / "chunk.part").write_bytes(b"abc")
                raise exc_cls()
        assert not captured[0].exists()


def test_f2_t2_session_workspace_cleans_readonly_0444_files_and_symlinks_safely(tmp_path: Path) -> None:
    outside_target = tmp_path / "keep_me.txt"
    outside_target.write_text("do-not-delete", encoding="utf-8")

    ws_path: Path | None = None
    with SessionWorkspace(base_tmp=tmp_path) as ws:
        ws_path = ws
        nested = ws / "locked_dir"
        nested.mkdir()
        ro_file = nested / "ro.bin"
        ro_file.write_bytes(b"readonly")
        os.chmod(ro_file, 0o444)
        (ws / "link_out").symlink_to(outside_target)
        os.chmod(nested, 0o555)

    assert ws_path is not None and not ws_path.exists()
    assert outside_target.exists() and outside_target.read_text(encoding="utf-8") == "do-not-delete"


def test_f2_t2_sweep_orphaned_preserves_non_matching_siblings_and_excluded(tmp_path: Path) -> None:
    sibling = tmp_path / "user_data_keep"
    sibling.mkdir()
    (sibling / "notes.txt").write_text("keep", encoding="utf-8")
    active = tmp_path / "localalbum_session_active1"
    active.mkdir()
    orphan = tmp_path / "localalbum_session_dead1"
    orphan.mkdir()

    removed = sweep_orphaned_session_workspaces(base_tmp=tmp_path, exclude=[active])
    assert removed == 1
    assert sibling.is_dir() and (sibling / "notes.txt").is_file()
    assert active.is_dir()
    assert not orphan.exists()


def test_f2_t2_privacy_log_filter_handles_empty_non_string_mismatched_args() -> None:
    flt = PrivacyLogFilter()
    logger = logging.getLogger("test.f2.edge")
    cases = [
        logger.makeRecord(logger.name, logging.INFO, __file__, 1, "No args message", (), None),
        logger.makeRecord(logger.name, logging.INFO, __file__, 2, "Int=%d Float=%s None=%s", (42, 3.14, None), None),
        logger.makeRecord(logger.name, logging.INFO, __file__, 3, "Mismatched %d", ("/mnt/usb/secret.jpg",), None),
        logger.makeRecord(logger.name, logging.INFO, __file__, 4, {"ocrText": "secret", "count": 2}, (), None),
    ]
    for rec in cases:
        assert flt.filter(rec) is True
        assert "/mnt/usb/secret.jpg" not in str(rec.msg)
        assert "secret" not in str(rec.msg)


# ===========================================================================
# F3: `MODEL_PACKAGE_SPEC` v2 & `package_model_zip.py` (Tier 2: 5 tests)
# ===========================================================================


def test_f3_t2_v1_missing_visual_model_rejected_exit_1(tmp_path: Path) -> None:
    txt_p = tmp_path / "text.onnx"
    voc_p = tmp_path / "vocab.json"
    mrg_p = tmp_path / "merges.txt"
    out_zip = tmp_path / "bad_v1.zip"
    txt_p.write_bytes(make_text_onnx(seq_len=77, embedding_dim=8))
    vb, mb = make_byte_bpe_assets()
    voc_p.write_bytes(vb)
    mrg_p.write_bytes(mb)

    proc = subprocess.run(
        [
            sys.executable,
            str(SCRIPTS_DIR / "package_model_zip.py"),
            "pack",
            "--output",
            str(out_zip),
            "--slot",
            "semantic",
            "--schema-version",
            "1",
            "--provider-id",
            "imported:semantic:bad_v1",
            "--model-id",
            "bad-v1",
            "--display-name",
            "Bad V1",
            "--text-model",
            str(txt_p),
            "--vocab",
            str(voc_p),
            "--merges",
            str(mrg_p),
            "--image-size",
            "224",
            "--context-length",
            "77",
            "--embedding-dim",
            "8",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 1
    assert not out_zip.exists()


@pytest.mark.parametrize("slot_id,arch", [
    ("scene", "image_classifier_onnx"),
    ("face", "scrfd_arcface_onnx"),
    ("ocr", "ppocr_db_ctc_onnx"),
])
def test_f3_t2_v2_text_only_companion_rejected_on_non_semantic_slots(
    tmp_path: Path, slot_id: str, arch: str
) -> None:
    bad_zip = tmp_path / f"bad_{slot_id}.zip"
    manifest = {
        "schemaVersion": 2,
        "slotId": slot_id,
        "mode": "text_only_companion",
        "architectureFamily": arch,
        "providerId": f"imported:{slot_id}:bad",
        "modelId": "bad",
        "displayName": "Bad",
        "modelVersion": 1,
        "runtime": "onnx",
        "files": {"textModel": "text.onnx"},
        "contract": {"embeddingDim": 8},
    }
    with zipfile.ZipFile(bad_zip, "w") as zf:
        zf.writestr("manifest.json", json.dumps(manifest))
        zf.writestr("text.onnx", make_text_onnx(seq_len=32, embedding_dim=8))

    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(bad_zip)


def test_f3_t2_onnx_rejects_4_inputs_ir11_external_data_and_custom_op_domain(tmp_path: Path) -> None:
    vtxt = make_wordpiece_vocab_txt()

    def _check_bad_onnx(name: str, onnx_bytes: bytes, bindings: dict[str, Any] | None = None) -> None:
        zp = tmp_path / f"{name}.zip"
        manifest = {
            "schemaVersion": 2,
            "slotId": "semantic",
            "mode": "text_only_companion",
            "architectureFamily": "clip_dual_encoder_onnx",
            "providerId": "imported:semantic:bad_onnx",
            "modelId": "bad-onnx",
            "displayName": "Bad ONNX",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"textModel": "text.onnx", "vocabTxt": "vocab.txt"},
            "contract": {
                "tokenizerType": "wordpiece",
                "maxSeqLen": 16,
                "embeddingDim": 8,
                **({"inputBindings": bindings} if bindings else {}),
            },
        }
        with zipfile.ZipFile(zp, "w") as zf:
            zf.writestr("manifest.json", json.dumps(manifest))
            zf.writestr("text.onnx", onnx_bytes)
            zf.writestr("vocab.txt", vtxt)
        with pytest.raises(pmz.PackageValidationError):
            pmz.validate_zip(zp)

    # 1) 4 inputs (>3)
    _check_bad_onnx("4in", make_text_onnx(seq_len=16, embedding_dim=8, input_names=("a", "b", "c", "d")))
    # 2) ir_version = 11 (>10)
    _check_bad_onnx("ir11", make_text_onnx(seq_len=16, embedding_dim=8, ir_version=11))
    # 3) external tensor data
    _check_bad_onnx(
        "ext",
        make_synthetic_onnx_model(
            inputs=[("input_ids", TensorProto.INT64, [1, 16])],
            outputs=[("text_embeds", TensorProto.FLOAT, [1, 8])],
            external_initializer=True,
        ),
    )
    # 4) custom op domain inside nested If subgraph
    _check_bad_onnx(
        "nested_dom",
        make_synthetic_onnx_model(
            inputs=[("input_ids", TensorProto.INT64, [1, 16])],
            outputs=[("text_embeds", TensorProto.FLOAT, [1, 8])],
            extra_opsets=[("com.evil.custom", 1)],
            nested_custom_domain="com.evil.custom",
        ),
    )


def test_f3_t2_rejects_zip_slip_symlink_zip_bomb_and_oversize_text_asset(tmp_path: Path) -> None:
    valid_manifest = {
        "schemaVersion": 2,
        "slotId": "semantic",
        "mode": "text_only_companion",
        "architectureFamily": "clip_dual_encoder_onnx",
        "providerId": "imported:semantic:sec",
        "modelId": "sec",
        "displayName": "Sec",
        "modelVersion": 1,
        "runtime": "onnx",
        "files": {"textModel": "text.onnx", "vocabTxt": "vocab.txt"},
        "contract": {"tokenizerType": "wordpiece", "maxSeqLen": 16, "embeddingDim": 8},
    }
    onnx_b = make_text_onnx(seq_len=16, embedding_dim=8)
    vtxt_b = make_wordpiece_vocab_txt()

    # 1) Zip-slip entry
    slip_zip = tmp_path / "slip.zip"
    with zipfile.ZipFile(slip_zip, "w") as zf:
        zf.writestr("manifest.json", json.dumps(valid_manifest))
        zf.writestr("../escape.txt", "pwned")
        zf.writestr("text.onnx", onnx_b)
        zf.writestr("vocab.txt", vtxt_b)
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(slip_zip)

    # 2) Symlink entry
    sym_zip = tmp_path / "sym.zip"
    with zipfile.ZipFile(sym_zip, "w") as zf:
        zf.writestr("manifest.json", json.dumps(valid_manifest))
        zf.writestr("text.onnx", onnx_b)
        zi = zipfile.ZipInfo("vocab.txt")
        zi.external_attr = (stat.S_IFLNK | 0o777) << 16
        zf.writestr(zi, "/etc/passwd")
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(sym_zip)

    # 3) Zip bomb (>64 entries)
    many_zip = tmp_path / "many.zip"
    with zipfile.ZipFile(many_zip, "w") as zf:
        zf.writestr("manifest.json", json.dumps(valid_manifest))
        zf.writestr("text.onnx", onnx_b)
        zf.writestr("vocab.txt", vtxt_b)
        for i in range(65):
            zf.writestr(f"extra_{i}.txt", "x")
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(many_zip)

    # 4) Zip bomb (>50x compression ratio on >1 MiB entry)
    bomb_zip = tmp_path / "bomb.zip"
    with zipfile.ZipFile(bomb_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        zf.writestr("manifest.json", json.dumps(valid_manifest))
        zf.writestr("text.onnx", onnx_b)
        zf.writestr("vocab.txt", b"a\n" * (1024 * 1024))  # 2 MiB repetitive text compresses >200x
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(bomb_zip)

    # 5) >32 MiB text asset (STORED so ratio check passes, size limit triggers)
    huge_zip = tmp_path / "huge.zip"
    with zipfile.ZipFile(huge_zip, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("manifest.json", json.dumps(valid_manifest))
        zf.writestr("text.onnx", onnx_b)
        zf.writestr("vocab.txt", b"tok\n" * ((32 * 1024 * 1024) // 4 + 10))
    with pytest.raises(pmz.PackageValidationError):
        pmz.validate_zip(huge_zip)


def test_f3_t2_failed_pack_and_missing_ort_leave_zero_partial_zip(tmp_path: Path) -> None:
    out_zip = tmp_path / "never_created.zip"
    bad_onnx = tmp_path / "bad.onnx"
    vtxt = tmp_path / "vocab.txt"
    bad_onnx.write_bytes(make_text_onnx(seq_len=16, embedding_dim=8, ir_version=11))
    vtxt.write_bytes(make_wordpiece_vocab_txt())

    with pytest.raises(pmz.PackageValidationError):
        pmz.pack_model_zip(
            {
                "schemaVersion": 2,
                "slotId": "semantic",
                "mode": "text_only_companion",
                "architectureFamily": "clip_dual_encoder_onnx",
                "providerId": "imported:semantic:fail",
                "modelId": "fail",
                "displayName": "Fail",
                "modelVersion": 1,
                "runtime": "onnx",
                "files": {"textModel": "text.onnx", "vocabTxt": "vocab.txt"},
                "contract": {"tokenizerType": "wordpiece", "maxSeqLen": 16, "embeddingDim": 8},
            },
            {"textModel": bad_onnx, "vocabTxt": vtxt},
            out_zip,
        )
    assert not out_zip.exists()

    # Also verify CLI --verify-ort fails closed (exit 1) when onnxruntime is absent on host
    good_onnx = tmp_path / "good.onnx"
    good_onnx.write_bytes(make_text_onnx(seq_len=16, embedding_dim=8))
    ort_out = tmp_path / "ort_missing.zip"
    proc = subprocess.run(
        [
            sys.executable,
            str(SCRIPTS_DIR / "package_model_zip.py"),
            "pack",
            "--output",
            str(ort_out),
            "--slot",
            "semantic",
            "--schema-version",
            "2",
            "--mode",
            "text_only_companion",
            "--provider-id",
            "imported:semantic:ort_req",
            "--model-id",
            "ort-req",
            "--display-name",
            "ORT Req",
            "--text-model",
            str(good_onnx),
            "--vocab-txt",
            str(vtxt),
            "--tokenizer-type",
            "wordpiece",
            "--max-seq-len",
            "16",
            "--embedding-dim",
            "8",
            "--verify-ort",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 1
    assert not ort_out.exists()


# ===========================================================================
# F9: Transport, Lease, Snapshot & Compactor (Tier 2: 5 tests)
# ===========================================================================


def test_f9_t2_lease_acquisition_refused_when_active_or_exact_expiry_boundary(tmp_path: Path) -> None:
    clock = [1_000_000]
    transport = init_portable_library(tmp_path / "lib")
    mgr_a = LeaseManager(transport, ttl_ms=10_000, now_ms_fn=lambda: clock[0])
    mgr_b = LeaseManager(transport, ttl_ms=10_000, now_ms_fn=lambda: clock[0])

    lease_a = mgr_a.acquire("scan", "dev-A", "PC-A")
    assert lease_a.leaseExpiresAtMs == 1_010_000

    # At exact boundary now_ms == leaseExpiresAtMs, lease is NOT expired yet
    clock[0] = 1_010_000
    assert mgr_b.is_expired(lease_a) is False
    with pytest.raises(LeaseConflictError) as exc_info:
        mgr_b.acquire("scan", "dev-B", "PC-B")
    assert exc_info.value.existing_lease.ownerDeviceId == "dev-A"


def test_f9_t2_expired_lease_reclaimed_and_stale_owner_heartbeat_rejected(tmp_path: Path) -> None:
    clock = [1_000_000]
    transport = init_portable_library(tmp_path / "lib")
    mgr_a = LeaseManager(transport, ttl_ms=10_000, now_ms_fn=lambda: clock[0])
    mgr_b = LeaseManager(transport, ttl_ms=10_000, now_ms_fn=lambda: clock[0])

    mgr_a.acquire("scan", "dev-A", "PC-A")
    clock[0] = 1_010_001  # > leaseExpiresAtMs
    lease_b = mgr_b.acquire("scan", "dev-B", "PC-B")
    assert lease_b.ownerDeviceId == "dev-B"

    with pytest.raises(LeaseLostError):
        mgr_a.heartbeat(progress=0.9)


def test_f9_t2_snapshot_writer_exception_mid_staging_cleans_staging_preserves_manifest(tmp_path: Path) -> None:
    class _FailingSwapTransport(LocalFsTransport):
        def write_bytes_atomic(self, rel_path: str, data: bytes) -> None:
            if rel_path == MANIFEST_CURRENT_JSON_REL:
                raise RuntimeError("simulated power loss during swap")
            super().write_bytes_atomic(rel_path, data)

    transport = init_portable_library(tmp_path / "lib", library_id="lib-fail")
    seed_writer = SnapshotWriter(transport, now_ms_fn=lambda: 1000)
    seed_manifest = seed_writer.publish_atomic(
        SnapshotPayload(library_id="lib-fail", media=[{"filePath": "ext://lib-fail/orig.jpg", "mediaKey": "1" * 64}]),
        task_id="seed",
    )
    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/keep.zip", make_patch_zip_bytes(100, {}))
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/d1.ndjson", b"")

    fail_transport = _FailingSwapTransport(tmp_path / "lib")
    bad_writer = SnapshotWriter(fail_transport, now_ms_fn=lambda: 2000)
    with pytest.raises(RuntimeError, match="simulated power loss"):
        bad_writer.publish_atomic(
            SnapshotPayload(library_id="lib-fail", media=[{"filePath": "ext://lib-fail/new.jpg", "mediaKey": "2" * 64}]),
            task_id="boom-task",
        )

    assert transport.list_rel_files(STAGING_DIR_REL) == []
    assert transport.exists(f"{PATCHES_DIR_REL}/keep.zip") is True
    assert transport.exists(f"{DELTAS_DIR_REL}/d1.ndjson") is True
    current = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    assert current.snapshotVersion == seed_manifest.snapshotVersion


def test_f9_t2_compactor_breaks_concurrent_album_move_cycle_deterministically(tmp_path: Path) -> None:
    transport = init_portable_library(tmp_path / "lib", library_id="lib-cyc")
    SnapshotWriter(transport, now_ms_fn=lambda: 100).publish_atomic(
        SnapshotPayload(
            library_id="lib-cyc",
            custom_albums=[
                {"albumUuid": "alb-A", "parentUuid": None, "name": "A", "isDeleted": False},
                {"albumUuid": "alb-B", "parentUuid": None, "name": "B", "isDeleted": False},
            ],
        ),
        task_id="seed",
    )
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/dev1.ndjson",
        (DeltaOp("op1", "dev1", 1000, "ALBUM_MOVE", {"albumUuid": "alb-A", "parentUuid": "alb-B"}).to_json() + "\n").encode("utf-8"),
    )
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/dev2.ndjson",
        (DeltaOp("op2", "dev2", 2000, "ALBUM_MOVE", {"albumUuid": "alb-B", "parentUuid": "alb-A"}).to_json() + "\n").encode("utf-8"),
    )

    res = Compactor(transport, library_id="lib-cyc").compact_and_publish(task_id="cyc")
    assert res.rejected_album_cycles == 1
    albums = {a["albumUuid"]: a for a in res.payload.custom_albums}
    assert albums["alb-A"]["parentUuid"] == "alb-B"
    assert albums["alb-B"]["parentUuid"] is None


def test_f9_t2_compactor_tombstones_win_over_stale_updates_and_readonly_fails_closed(tmp_path: Path) -> None:
    transport = init_portable_library(tmp_path / "lib", library_id="lib-tomb")
    SnapshotWriter(transport, now_ms_fn=lambda: 100).publish_atomic(
        SnapshotPayload(library_id="lib-tomb"),
        task_id="seed",
    )
    ops = [
        DeltaOp("o1", "d1", 500, "ALBUM_DELETE", {"albumUuid": "alb-x"}),
        DeltaOp("o2", "d2", 400, "ALBUM_UPSERT", {"albumUuid": "alb-x", "name": "Resurrected"}),
        DeltaOp("o3", "d1", 600, "TAG_DELETE", {"tagUuid": "tag-x"}),
        DeltaOp("o4", "d2", 550, "TAG_UPSERT", {"tagUuid": "tag-x", "name": "StaleTag"}),
    ]
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/dev.ndjson",
        "".join(o.to_json() + "\n" for o in ops).encode("utf-8"),
    )

    res = Compactor(transport, library_id="lib-tomb").compact_and_publish(task_id="tomb")
    albums = {a["albumUuid"]: a for a in res.payload.custom_albums}
    tags = {t["tagUuid"]: t for t in res.payload.user_tags}
    assert albums["alb-x"]["isDeleted"] is True
    assert tags["tag-x"]["isDeleted"] is True

    ro_transport = LocalFsTransport(tmp_path / "lib", read_only=True)
    with pytest.raises(TransportReadOnlyError):
        Compactor(ro_transport, library_id="lib-tomb").compact_and_publish(task_id="ro")


# ===========================================================================
# F10: 5-Slot Pipeline, Promotion & WebP (Tier 2: 5 tests)
# ===========================================================================


def test_f10_t2_invalid_device_string_raises_value_error() -> None:
    for bad in ("tpu", "npu", "", "   ", 123):
        with pytest.raises(ValueError):
            BatchConfig.for_device(bad)  # type: ignore[arg-type]


def test_f10_t2_batch_temp_files_deleted_immediately_per_batch_window(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    transport = init_portable_library(lib_root, library_id="lib-win")
    items: list[MediaWorkItem] = []
    for i in range(5):
        rel = f"DCIM/img_{i}.jpg"
        p = write_synthetic_image(lib_root / rel)
        raw = p.read_bytes()
        mk = compute_media_key("lib-win", rel, len(raw), compute_fingerprint_head(raw))
        items.append(MediaWorkItem(media_key=mk, rel_path=rel, generate_thumbnails=True))

    observed_batches: list[tuple[int, list[str]]] = []

    def _on_batch(batch_idx: int, ws_root: Path) -> None:
        leftover = [p.name for p in ws_root.iterdir()]
        observed_batches.append((batch_idx, leftover))

    ws_tmp = tmp_path / "ws_tmp"
    ws_tmp.mkdir()
    runner = ImagePipelineRunner(
        PipelineBackends(semantic=FakeSemanticBackend()),
        batch_config=BatchConfig(device="cpu", batch_size=2, ocr_batch_size=2),
    )
    results = runner.run_batches(transport, items, base_tmp=ws_tmp, on_batch_complete=_on_batch)
    assert len(results) == 5
    assert [idx for idx, _ in observed_batches] == [0, 1, 2]
    assert all(leftover == [] for _, leftover in observed_batches)
    assert list(ws_tmp.iterdir()) == []


def test_f10_t2_corrupt_image_skipped_without_crashing_remaining_batch(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    transport = init_portable_library(lib_root, library_id="lib-corrupt")

    corrupt_path = lib_root / "DCIM" / "corrupt.jpg"
    corrupt_path.parent.mkdir(parents=True, exist_ok=True)
    corrupt_bytes = b"not-a-valid-jpeg-image-payload"
    corrupt_path.write_bytes(corrupt_bytes)
    corrupt_mk = compute_media_key(
        "lib-corrupt",
        "DCIM/corrupt.jpg",
        len(corrupt_bytes),
        compute_fingerprint_head(corrupt_bytes),
    )

    valid_path = write_synthetic_image(lib_root / "DCIM" / "valid.jpg", width=640, height=480)
    valid_bytes = valid_path.read_bytes()
    valid_mk = compute_media_key(
        "lib-corrupt",
        "DCIM/valid.jpg",
        len(valid_bytes),
        compute_fingerprint_head(valid_bytes),
    )

    runner = ImagePipelineRunner(
        PipelineBackends(semantic=FakeSemanticBackend()),
        batch_config=BatchConfig.for_device("cpu"),
    )
    results = runner.run_batches(
        transport,
        [
            MediaWorkItem(media_key=corrupt_mk, rel_path="DCIM/corrupt.jpg", generate_thumbnails=True),
            MediaWorkItem(media_key=valid_mk, rel_path="DCIM/valid.jpg", generate_thumbnails=True),
        ],
        base_tmp=tmp_path,
    )
    assert [r.media_key for r in results] == [valid_mk]


def test_f10_t2_non_square_aspect_ratio_preserved_and_no_upscale_in_preview() -> None:
    # Tall portrait 600x1200 -> stays 600x1200 (not upscaled to 1280)
    tall = Image.new("RGB", (600, 1200), (10, 20, 30))
    with Image.open(io.BytesIO(encode_webp_preview(tall))) as out_tall:
        assert out_tall.size == (600, 1200)

    # Wide panorama 2560x640 -> downscales to 1280x320 preserving 4:1 aspect ratio
    wide = Image.new("RGB", (2560, 640), (10, 20, 30))
    with Image.open(io.BytesIO(encode_webp_preview(wide))) as out_wide:
        assert out_wide.size == (1280, 320)


def test_f10_t2_rerun_unchanged_pc_high_skips_redundant_inference(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    transport = init_portable_library(lib_root, library_id="lib-skip")
    img = write_synthetic_image(lib_root / "DCIM" / "p.jpg")
    raw = img.read_bytes()
    mk = compute_media_key("lib-skip", "DCIM/p.jpg", len(raw), compute_fingerprint_head(raw))

    sem = FakeSemanticBackend()
    ocr = FakeOcrBackend()
    backends = PipelineBackends(semantic=sem, ocr=ocr)
    runner = ImagePipelineRunner(backends)

    first = runner.run_batches(
        transport,
        [MediaWorkItem(media_key=mk, rel_path="DCIM/p.jpg", generate_thumbnails=False)],
        base_tmp=tmp_path,
    )
    assert len(sem.calls) == 1 and len(ocr.calls) == 1

    # Re-run with PC_HIGH states from first run and generate_thumbnails=False
    second = runner.run_batches(
        transport,
        [
            MediaWorkItem(
                media_key=mk,
                rel_path="DCIM/p.jpg",
                existing_states=first[0].updated_states,
                generate_thumbnails=False,
            )
        ],
        base_tmp=tmp_path,
    )
    assert len(sem.calls) == 1 and len(ocr.calls) == 1  # zero additional inference calls
    assert second[0].executed_stages == []


# ===========================================================================
# F11: Video Deep AI & `feature_store` Markers (Tier 2: 5 tests)
# ===========================================================================


def test_f11_t2_silent_video_skips_asr_cleanly_while_producing_covers_and_markers(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "silent.mp4", duration_sec=2.0, with_audio=False, scene_switch=True)
    asr = FakeAsrBackend()
    backends = PipelineBackends(
        semantic=FakeSemanticBackend(),
        ocr=FakeOcrBackend(),
        asr=asr,
    )
    ws = tmp_path / "ws"
    ws.mkdir()
    res = process_video(clip, ws, backends, media_key="1" * 64)
    assert res.has_audio is False
    assert res.asr_text == ""
    assert asr.calls == []
    assert len(res.cover_frame_bytes_grid) > 0
    assert len(res.timeline_markers) >= 1


def test_f11_t2_face_dedup_boundary_078_merges_040_stays_separate(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "dedup_bnd.mp4", duration_sec=2.0, with_audio=False, scene_switch=True)
    ws = tmp_path / "ws"
    ws.mkdir()

    # cos(v1, v2) = 0.78 >= 0.65 -> merges; cos(v1, v3) = 0.40 < 0.65 -> separate
    v1 = [1.0, 0.0]
    v2 = [0.78, (1.0 - 0.78**2) ** 0.5]
    v3 = [0.40, (1.0 - 0.40**2) ** 0.5]

    class _BndFaceBackend:
        provider_id = "pc:face:scrfd"
        model_id = "scrfd"
        model_version = 1

        def detect_faces(self, image_paths: Any) -> list[list[FaceDetection]]:
            out: list[list[FaceDetection]] = []
            for idx, _ in enumerate(image_paths):
                if idx == 0:
                    out.append([FaceDetection((0.1, 0.1, 0.3, 0.3), v1, confidence=0.9)])
                elif idx == 1:
                    out.append([
                        FaceDetection((0.1, 0.1, 0.3, 0.3), v2, confidence=0.8),
                        FaceDetection((0.5, 0.5, 0.7, 0.7), v3, confidence=0.9),
                    ])
                else:
                    out.append([])
            return out

    res = process_video(
        clip,
        ws,
        PipelineBackends(face=_BndFaceBackend()),  # type: ignore[arg-type]
        media_key="2" * 64,
        face_dedup_cosine=0.65,
        interval_seconds=0.8,
    )
    assert len(res.faces) == 2


def test_f11_t2_short_sub_second_video_produces_valid_single_segment(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "short.mp4", duration_sec=0.4, with_audio=False, scene_switch=False)
    ws = tmp_path / "ws"
    ws.mkdir()
    res = process_video(clip, ws, PipelineBackends(semantic=FakeSemanticBackend()), media_key="3" * 64)
    assert len(res.segment_embeddings) >= 1
    seg0 = res.segment_embeddings[0]
    assert seg0.segment_index == 0
    assert 0 <= seg0.start_ms <= seg0.end_ms


def test_f11_t2_corrupt_zero_byte_frame_skipped_without_crashing_video_pipeline(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "dummy.mp4", duration_sec=1.0, with_audio=False, scene_switch=False)
    ws = tmp_path / "ws"
    ws.mkdir()

    def _extract_with_corrupt(video_path: Path, out_dir: Path, _probe: Any) -> list[ExtractedKeyframe]:
        out_dir.mkdir(parents=True, exist_ok=True)
        bad = out_dir / "kf_000.jpg"
        bad.write_bytes(b"")  # 0-byte corrupt frame
        good = write_synthetic_image(out_dir / "kf_001.jpg")
        return [ExtractedKeyframe(bad, 0, 0), ExtractedKeyframe(good, 500, 1)]

    res = process_video(
        clip,
        ws,
        PipelineBackends(semantic=FakeSemanticBackend()),
        media_key="4" * 64,
        extract_keyframes_fn=_extract_with_corrupt,
    )
    assert len(res.segment_embeddings) == 1
    assert res.sampled_timestamps_ms == [500]


def test_f11_t2_zero_temp_wav_or_frame_residue_after_success_or_error(tmp_path: Path) -> None:
    clip = generate_test_video(tmp_path / "res.mp4", duration_sec=1.8, with_audio=True, scene_switch=False)
    ws = tmp_path / "ws"
    ws.mkdir()

    # 1) Normal finish leaves workspace empty
    process_video(clip, ws, make_full_backends(with_vlm=False, with_asr=True), media_key="5" * 64)
    assert list(ws.iterdir()) == []

    # 2) Exception inside ASR leaves workspace empty too
    class _BoomAsr(FakeAsrBackend):
        def transcribe(self, audio_wav_path: Path) -> Any:
            raise RuntimeError("asr crashed")

    with pytest.raises(RuntimeError, match="asr crashed"):
        process_video(clip, ws, PipelineBackends(semantic=FakeSemanticBackend(), asr=_BoomAsr()), media_key="5" * 64)
    assert list(ws.iterdir()) == []


# ===========================================================================
# F12: Face Upgrade `IoU >= 0.5` Inheritance (Tier 2: 5 tests)
# ===========================================================================


def test_f12_t2_exact_iou_05_inherits_while_0499_does_not() -> None:
    # Exact 0.5 using dyadic IEEE-754 fractions: (0,0,0.5,0.25) area=0.125 vs (0,0,0.5,0.5) area=0.25 -> IoU = 0.5 exact
    assert compute_iou((0.0, 0.0, 0.5, 0.25), (0.0, 0.0, 0.5, 0.5)) == 0.5
    # 0.499: (0,0,0.5,0.25) vs (0,0,0.5,0.501002) -> IoU ~= 0.499 < 0.5
    assert compute_iou((0.0, 0.0, 0.5, 0.25), (0.0, 0.0, 0.5, 0.501002)) < 0.5

    old_faces = [
        FaceBoxRecord("m_exact", "", "of1", "clu-exact", 0.0, 0.0, 0.5, 0.25),
        FaceBoxRecord("m_below", "", "of2", "clu-below", 0.0, 0.0, 0.5, 0.25),
    ]
    new_faces = [
        FaceBoxRecord("m_exact", "", "nf1", "clu-new-exact", 0.0, 0.0, 0.5, 0.5),
        FaceBoxRecord("m_below", "", "nf2", "clu-new-below", 0.0, 0.0, 0.5, 0.501002),
    ]
    old_meta = {
        "clu-exact": ClusterMeta("clu-exact", person_name="ExactWinner"),
        "clu-below": ClusterMeta("clu-below", person_name="BelowThreshold"),
    }
    meta_out, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, iou_threshold=0.5)
    assert meta_out["clu-new-exact"].person_name == "ExactWinner"
    assert "clu-new-below" not in meta_out


def test_f12_t2_disjoint_and_zero_area_degenerate_box_returns_zero_iou() -> None:
    assert compute_iou((0.0, 0.0, 0.2, 0.2), (0.5, 0.5, 0.8, 0.8)) == 0.0
    assert compute_iou((0.5, 0.5, 0.5, 0.8), (0.4, 0.4, 0.6, 0.9)) == 0.0
    assert compute_iou((0.6, 0.6, 0.2, 0.2), (0.0, 0.0, 0.5, 0.5)) == 0.0


def test_f12_t2_exact_vote_tie_breaks_by_iou_sum_then_cluster_uuid() -> None:
    # Part A: 1 vote vs 1 vote -> higher IoU sum wins even if UUID is lexicographically larger
    old_faces_a = [
        FaceBoxRecord("m1", "", "of1", "clu-a", 0.0, 0.0, 0.5, 0.4),
        FaceBoxRecord("m2", "", "of2", "clu-b", 0.0, 0.0, 0.5, 0.5),
    ]
    new_faces_a = [
        FaceBoxRecord("m1", "", "nf1", "clu-new", 0.0, 0.0, 0.5, 0.8),  # IoU 0.5
        FaceBoxRecord("m2", "", "nf2", "clu-new", 0.0, 0.0, 0.5, 0.5),  # IoU 1.0
    ]
    meta_a = {"clu-a": ClusterMeta("clu-a", "A"), "clu-b": ClusterMeta("clu-b", "B")}
    out_a, _ = inherit_cluster_annotations(old_faces_a, new_faces_a, meta_a, {})
    assert out_a["clu-new"].person_name == "B"

    # Part B: Equal vote count AND equal IoU sum -> lexicographically smallest clusterUuid wins
    old_faces_b = [
        FaceBoxRecord("m1", "", "of1", "clu-b", 0.0, 0.0, 0.5, 0.5),
        FaceBoxRecord("m2", "", "of2", "clu-a", 0.0, 0.0, 0.5, 0.5),
    ]
    new_faces_b = [
        FaceBoxRecord("m1", "", "nf1", "clu-new", 0.0, 0.0, 0.5, 0.5),
        FaceBoxRecord("m2", "", "nf2", "clu-new", 0.0, 0.0, 0.5, 0.5),
    ]
    out_b, _ = inherit_cluster_annotations(old_faces_b, new_faces_b, meta_a, {})
    assert out_b["clu-new"].person_name == "A"


def test_f12_t2_face_remove_delta_suppresses_voting_and_inheritance() -> None:
    old_faces = [FaceBoxRecord("m1", "", "of1", "clu-old", 0.1, 0.1, 0.5, 0.5)]
    new_faces = [FaceBoxRecord("m1", "", "nf1", "clu-new", 0.1, 0.1, 0.5, 0.5)]
    old_meta = {"clu-old": ClusterMeta("clu-old", person_name="RemovedPerson")}
    overrides = FaceDeltaOverrides.from_delta_ops(
        [DeltaOp("d-rm", "phone", 200, "FACE_REMOVE_OR_REASSIGN", {"faceKey": "of1", "action": "REMOVE"})]
    )
    meta_out, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=overrides)
    assert "clu-new" not in meta_out


def test_f12_t2_person_tag_remove_prevents_tag_resurrection() -> None:
    old_faces = [FaceBoxRecord("m1", "", "of1", "clu-old", 0.1, 0.1, 0.5, 0.5)]
    new_faces = [FaceBoxRecord("m1", "", "nf1", "clu-new", 0.1, 0.1, 0.5, 0.5)]
    old_meta = {"clu-old": ClusterMeta("clu-old", person_name="Alice")}
    old_tags = {"clu-old": {"家人", "旧同事"}}
    overrides = FaceDeltaOverrides.from_delta_ops(
        [
            DeltaOp("d1", "phone", 300, "PERSON_TAG_REMOVE", {"clusterUuid": "clu-old", "tagName": "旧同事"}),
            # Stale add older than remove must not resurrect
            DeltaOp("d2", "phone", 250, "PERSON_TAG_ADD", {"clusterUuid": "clu-old", "tagName": "旧同事"}),
        ]
    )
    _, tags_out = inherit_cluster_annotations(old_faces, new_faces, old_meta, old_tags, delta_overrides=overrides)
    assert tags_out["clu-new"] == {"家人"}


# ===========================================================================
# F13: LAN Server, Web Console, Tray & CLI (Tier 2: 5 tests)
# ===========================================================================


def test_f13_t2_web_console_rejects_nested_root_400_and_bad_regex_400(tmp_path: Path) -> None:
    lib_root = tmp_path / "ParentLib"
    lib_root.mkdir()
    child_dir = lib_root / "Sub"
    child_dir.mkdir()

    console = WebConsoleService(WebConsoleConfig(config_path=tmp_path / "cfg.json"))
    with LanHttpServer(create_console_router(console), host="127.0.0.1", port=0) as srv:
        st_ok, _, _ = http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(lib_root)})
        assert st_ok == 200
        st_nest, _, _ = http_request(f"{srv.base_url}/api/console/libraries", method="POST", json_body={"path": str(child_dir)})
        assert st_nest == 400
        st_regex, _, _ = http_request(
            f"{srv.base_url}/api/console/ignore-rules",
            method="PUT",
            json_body={"ignorePatterns": ["[unclosed_regex"]},
        )
        assert st_regex == 400


def test_f13_t2_web_console_exposes_zero_gallery_browsing_routes_404(tmp_path: Path) -> None:
    console = WebConsoleService(WebConsoleConfig(config_path=tmp_path / "cfg.json"))
    with LanHttpServer(create_console_router(console), host="127.0.0.1", port=0) as srv:
        for route in ("/api/gallery", "/api/media", "/api/photos", "/api/thumbnails", "/api/faces", "/gallery"):
            st, _, _ = http_request(f"{srv.base_url}{route}")
            assert st == 404


def test_f13_t2_abandoned_chunked_video_upload_reaped_within_120s_ttl(tmp_path: Path) -> None:
    clock = [1_000_000]
    ws_tmp = tmp_path / "lan_tmp"
    ws_tmp.mkdir()
    tracker = UploadSessionTracker(base_tmp=ws_tmp, default_ttl_seconds=120.0, now_ms_fn=lambda: clock[0])
    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, upload_ttl_seconds=120.0, reaper_interval_seconds=0.05, base_tmp=ws_tmp),
        tracker=tracker,
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0, reap_fn=svc.reap_expired_uploads, reaper_interval_seconds=0.05) as srv:
        body, ct = encode_multipart_form(
            {"sessionId": "abandoned_01", "chunkIndex": "0", "isLast": "false"},
            {"file": ("clip.mp4", b"partial-video-bytes", "video/mp4")},
        )
        st, _, _ = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=body, headers={"Content-Type": ct})
        assert st == 200
        assert len(list(ws_tmp.glob("localalbum_session_*"))) == 1

        # Advance virtual clock by exact 120s -> background reaper deletes workspace
        clock[0] += 120_000
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            if not list(ws_tmp.glob("localalbum_session_*")):
                break
            time.sleep(0.05)
        assert list(ws_tmp.glob("localalbum_session_*")) == []

        st_proc, _, _ = http_request(
            f"{srv.base_url}/api/lan/v1/upgrade/video/process",
            method="POST",
            json_body={"sessionId": "abandoned_01"},
        )
        assert st_proc == 404


def test_f13_t2_exception_during_upgrade_image_or_process_cleans_workspace(tmp_path: Path) -> None:
    class _BoomSemantic(FakeSemanticBackend):
        def embed_images(self, image_paths: Any) -> Any:
            raise RuntimeError("inference exploded")

    ws_tmp = tmp_path / "err_tmp"
    ws_tmp.mkdir()
    svc = LanUpgradeService(
        LanServerConfig(host="127.0.0.1", port=0, base_tmp=ws_tmp),
        backends=PipelineBackends(semantic=_BoomSemantic()),
        process_video_fn=lambda *_a, **_kw: (_ for _ in ()).throw(RuntimeError("video exploded")),
    )
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        body, ct = encode_multipart_form({}, {"file": ("bad.jpg", make_synthetic_image_bytes(), "image/jpeg")})
        st_img, _, _ = http_request(f"{srv.base_url}/api/lan/v1/upgrade/image", method="POST", raw_body=body, headers={"Content-Type": ct})
        assert st_img == 500
        assert list(ws_tmp.glob("localalbum_session_*")) == []

        vb, vct = encode_multipart_form({"sessionId": "vid_err", "chunkIndex": "0", "isLast": "true"}, {"file": ("v.mp4", b"123", "video/mp4")})
        assert http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=vb, headers={"Content-Type": vct})[0] == 200
        st_proc, _, _ = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/process", method="POST", json_body={"sessionId": "vid_err"})
        assert st_proc == 500
        assert list(ws_tmp.glob("localalbum_session_*")) == []


def test_f13_t2_unknown_or_traversal_space_id_returns_404_or_400(tmp_path: Path) -> None:
    svc = LanUpgradeService(LanServerConfig(host="127.0.0.1", port=0, base_tmp=tmp_path))
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        st_404, _, _ = http_request(f"{srv.base_url}/api/lan/v1/models/sem:unknown_space/text_package.zip")
        assert st_404 == 404
        st_400, _, _ = http_request(f"{srv.base_url}/api/lan/v1/models/..%2Fetc/text_package.zip")
        assert st_400 in (400, 404)


# ===========================================================================
# F23: Cross-Platform Parity & Harnesses (Tier 2: 5 tests)
# ===========================================================================


def test_f23_t2_parity_across_size_boundaries_unicode_paths_and_edge_bboxes() -> None:
    sizes = [0, 4095, 4096, 4097, 131_073]
    for sz in sizes:
        data = os.urandom(sz) if sz else b""
        rel = f"2026/假期📷/item_{sz}.jpg"
        mk = compute_media_key("lib-edge", rel, sz, compute_fingerprint_head(data))
        assert mk == reference_media_key("lib-edge", rel, sz, data)
        for box in [(0.0, 0.0, 1.0, 1.0), (0.0005, 0.0025, 0.0125, 0.9995), (-0.1, 0.0, 1.5, 1.0)]:
            assert compute_face_key(mk, box) == reference_face_key(mk, *box)


def test_f23_t2_smb_transport_read_only_and_missing_smbprotocol_fail_closed() -> None:
    ro_smb = SmbTransport("nas", "photos", read_only=True, smb_client=FakeSmbClient())
    with pytest.raises(TransportReadOnlyError):
        ro_smb.write_bytes_atomic("a.txt", b"data")
    with pytest.raises(TransportReadOnlyError):
        ro_smb.delete_file("a.txt")

    if "smbclient" not in sys.modules:
        no_client = SmbTransport("nas", "photos")
        with pytest.raises(RuntimeError, match="smbprotocol"):
            no_client.exists("a.txt")


def test_f23_t2_compactor_malformed_truncated_delta_tail_and_zip_slip_patch(tmp_path: Path) -> None:
    transport = init_portable_library(tmp_path / "lib", library_id="lib-bad")
    SnapshotWriter(transport, now_ms_fn=lambda: 100).publish_atomic(SnapshotPayload(library_id="lib-bad"), task_id="seed")

    op = DeltaOp("op-1", "dev1", 100, "TAG_UPSERT", {"tagUuid": "tag-1", "name": "Ok"})
    valid_line = (op.to_json() + "\n").encode("utf-8")
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/dev1.ndjson", valid_line + b'{"opId":"truncated')

    res = Compactor(transport, library_id="lib-bad").compact_and_publish(task_id="c1")
    assert res.applied_delta_ops == 1
    assert res.compacted_delta_offsets["dev1"] == len(valid_line)

    # Zip-slip inside patches/ must fail closed with TransportError
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr("../evil.ndjson", "{}")
    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/bad_patch.zip", buf.getvalue())
    with pytest.raises(TransportError):
        Compactor(transport, library_id="lib-bad").load_and_compact()


def test_f23_t2_lan_video_upload_invalid_session_id_and_chunk_bounds_rejected(tmp_path: Path) -> None:
    svc = LanUpgradeService(LanServerConfig(host="127.0.0.1", port=0, base_tmp=tmp_path))
    with LanHttpServer(create_lan_router(svc), host="127.0.0.1", port=0) as srv:
        for bad_sid in ("../bad", "bad/slash", "bad space"):
            b, ct = encode_multipart_form({"sessionId": bad_sid, "chunkIndex": "0"}, {"file": ("v.mp4", b"1", "video/mp4")})
            st, _, _ = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=b, headers={"Content-Type": ct})
            assert st == 400

        b_neg, ct_neg = encode_multipart_form({"sessionId": "ok_sid", "chunkIndex": "-1"}, {"file": ("v.mp4", b"1", "video/mp4")})
        st_neg, _, _ = http_request(f"{srv.base_url}/api/lan/v1/upgrade/video/upload", method="POST", raw_body=b_neg, headers={"Content-Type": ct_neg})
        assert st_neg == 400


def test_f23_t2_cli_subprocess_exits_nonzero_on_missing_library_or_active_lease(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "ws"
    ws_tmp.mkdir()
    env = {**os.environ, "PYTHONPATH": str(PC_SCANNER_SRC)}

    missing_proc = subprocess.run(
        [sys.executable, "-m", "localalbum_scanner.cli", "--tmp-dir", str(ws_tmp), "scan", "--library", str(tmp_path / "nope")],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert missing_proc.returncode != 0

    lib_dir = tmp_path / "busy_lib"
    transport = init_portable_library(lib_dir)
    LeaseManager(transport, ttl_ms=60_000).acquire("scan", "other-owner", "OtherPC")
    busy_proc = subprocess.run(
        [sys.executable, "-m", "localalbum_scanner.cli", "--tmp-dir", str(ws_tmp), "scan", "--library", str(lib_dir), "--owner-id", "me"],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert busy_proc.returncode != 0
