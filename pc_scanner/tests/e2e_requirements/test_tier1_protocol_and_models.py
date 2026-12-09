"""Tier 1 happy-path requirement tests for F1, F2, and F3."""

from __future__ import annotations

import hashlib
import json
import logging
import subprocess
import sys
import zipfile
from pathlib import Path

import pytest
from onnx import TensorProto

import package_model_zip as pmz
from localalbum_scanner.logging_guard import PrivacyLogFilter, install_privacy_log_filter
from localalbum_scanner.protocol import (
    DELTA_OP_TYPES,
    DELTAS_DIR_REL,
    HEAD_FINGERPRINT_WINDOW_BYTES,
    LIBRARY_JSON_REL,
    LOCALALBUM_DIR,
    MANIFEST_CURRENT_JSON_REL,
    MODELS_DIR_REL,
    PATCHES_DIR_REL,
    SCAN_LEASE_JSON_REL,
    SNAPSHOTS_DIR_REL,
    STAGING_DIR_REL,
    THUMBS_DIR_REL,
    DeltaOp,
    LibraryMetadata,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    is_ignored_rel_path,
    parse_external_path,
    thumb_rel_path,
    to_external_path,
)
from localalbum_scanner.workspace import SessionWorkspace, sweep_orphaned_session_workspaces

import importlib.util
import sys
from pathlib import Path

if "e2e_req_helpers" not in sys.modules:
    _spec = importlib.util.spec_from_file_location("e2e_req_helpers", Path(__file__).with_name("conftest.py"))
    _mod = importlib.util.module_from_spec(_spec)
    assert _spec and _spec.loader
    _spec.loader.exec_module(_mod)
    sys.modules["e2e_req_helpers"] = _mod

from e2e_req_helpers import (
    SCRIPTS_DIR,
    build_fake_onnxruntime_module,
    init_portable_library,
    make_byte_bpe_assets,
    make_synthetic_sp_model,
    make_text_onnx,
    make_tokenizer_json,
    make_v1_visual_onnx,
    make_wordpiece_vocab_txt,
    reference_face_key,
    reference_media_key,
)


# ===========================================================================
# F1: `.localalbum/` Protocol & Deterministic Keys (Tier 1: 6 tests)
# ===========================================================================


def test_f1_t1_canonical_localalbum_layout_and_library_metadata(tmp_path: Path) -> None:
    root = tmp_path / "nas_lib"
    transport = init_portable_library(root, library_id="lib-t1-001", alias="SanDisk T7")

    assert LOCALALBUM_DIR == ".localalbum"
    assert LIBRARY_JSON_REL == ".localalbum/library.json"
    assert SCAN_LEASE_JSON_REL == ".localalbum/locks/scan.lease.json"
    assert MANIFEST_CURRENT_JSON_REL == ".localalbum/snapshots/manifest.current.json"
    assert SNAPSHOTS_DIR_REL == ".localalbum/snapshots"
    assert PATCHES_DIR_REL == ".localalbum/patches"
    assert DELTAS_DIR_REL == ".localalbum/deltas"
    assert MODELS_DIR_REL == ".localalbum/models"
    assert THUMBS_DIR_REL == ".localalbum/thumbs"
    assert STAGING_DIR_REL == ".localalbum/.staging"

    for rel_dir in (SNAPSHOTS_DIR_REL, PATCHES_DIR_REL, DELTAS_DIR_REL, MODELS_DIR_REL, THUMBS_DIR_REL):
        assert (root / rel_dir).is_dir()

    loaded = LibraryMetadata.from_json(transport.read_bytes(LIBRARY_JSON_REL).decode("utf-8"))
    assert loaded.libraryId == "lib-t1-001"
    assert loaded.alias == "SanDisk T7"
    assert loaded.formatVersion == 1
    assert loaded.createdAtMs == 1_700_000_000_000


def test_f1_t1_compute_media_key_deterministic_and_4096_window() -> None:
    assert HEAD_FINGERPRINT_WINDOW_BYTES == 4096
    payload_a = (b"HDR!" * 1024) + b"TAIL_ONE"
    payload_b = (b"HDR!" * 1024) + b"TAIL_TWO"
    assert len(payload_a) == len(payload_b) == 4104

    fp_a = compute_fingerprint_head(payload_a)
    fp_b = compute_fingerprint_head(payload_b)
    assert fp_a == fp_b == hashlib.sha256(payload_a[:4096]).hexdigest()

    mk_a = compute_media_key("lib-1", "2026/Trip/IMG_001.jpg", len(payload_a), fp_a)
    mk_b = compute_media_key("lib-1", "2026/Trip/IMG_001.jpg", len(payload_b), fp_b)
    expected = reference_media_key("lib-1", "2026/Trip/IMG_001.jpg", len(payload_a), payload_a)
    assert mk_a == mk_b == expected
    assert len(mk_a) == 64 and mk_a == mk_a.lower()


def test_f1_t1_compute_face_key_normalized_bbox_quantization() -> None:
    mk = "a1" * 32
    fk1 = compute_face_key(mk, (0.1234, 0.2500, 0.5432, 0.7896))
    fk2 = compute_face_key(mk, (0.1234, 0.2500, 0.5432, 0.7896))
    expected = reference_face_key(mk, 0.1234, 0.2500, 0.5432, 0.7896)
    assert fk1 == fk2 == expected
    assert len(fk1) == 64

    # Distinct quantized boxes produce distinct face keys
    fk_diff = compute_face_key(mk, (0.1334, 0.2500, 0.5432, 0.7896))
    assert fk_diff != fk1


def test_f1_t1_thumb_rel_path_sharded_grid_preview_faces() -> None:
    key = "ab" + "cd" + ("e0" * 30)
    assert thumb_rel_path("grid", key) == f".localalbum/thumbs/grid/ab/cd/{key}.webp"
    assert thumb_rel_path("preview", key) == f".localalbum/thumbs/preview/ab/cd/{key}.webp"
    assert thumb_rel_path("faces", key) == f".localalbum/thumbs/faces/ab/cd/{key}.webp"


def test_f1_t1_ignore_rules_and_nomedia_exclusion() -> None:
    assert is_ignored_rel_path("DCIM/.thumbnails/cache.jpg") is True
    assert is_ignored_rel_path("2026/Vacation/.git/objects/00/abc") is True
    assert is_ignored_rel_path("Private/Sub/secret.jpg", nomedia_dirs=frozenset({"Private"})) is True
    assert is_ignored_rel_path("2026/IMG_001.tmp.jpg", ignore_patterns=[r"\.tmp\.jpg$"]) is True
    assert is_ignored_rel_path("2026/Vacation/IMG_001.jpg", nomedia_dirs=frozenset({"Private"})) is False


def test_f1_t1_external_path_and_18_delta_ops_roundtrip() -> None:
    ext = to_external_path("lib-nas-01", "2026/东京/IMG_0001.jpg")
    assert ext == "ext://lib-nas-01/2026/东京/IMG_0001.jpg"
    assert parse_external_path(ext) == ("lib-nas-01", "2026/东京/IMG_0001.jpg")
    assert len(DELTA_OP_TYPES) == 18
    assert "FACE_REMOVE_OR_REASSIGN" in DELTA_OP_TYPES
    assert "REMOVE_FACE" not in DELTA_OP_TYPES

    op = DeltaOp(
        opId="op-001",
        deviceId="pixel-9",
        timestampMs=1_700_000_000_123,
        opType="FACE_REMOVE_OR_REASSIGN",
        payload={"faceKey": "f" * 64, "action": "REMOVE"},
    )
    decoded = DeltaOp.from_json(op.to_json())
    assert decoded == op
    assert decoded.lww_key() == (1_700_000_000_123, "pixel-9")


# ===========================================================================
# F2: `SessionWorkspace` & `PrivacyLogFilter` (Tier 1: 5 tests)
# ===========================================================================


def test_f2_t1_session_workspace_unique_dir_and_normal_exit_cleanup(tmp_path: Path) -> None:
    created_paths: list[Path] = []
    with SessionWorkspace(base_tmp=tmp_path) as ws1:
        assert ws1.is_dir()
        assert ws1.parent == tmp_path
        assert ws1.name.startswith("localalbum_session_")
        assert (ws1.stat().st_mode & 0o777) == 0o700
        (ws1 / "frame_001.jpg").write_bytes(b"frame-bytes")
        created_paths.append(ws1)

    with SessionWorkspace(base_tmp=tmp_path) as ws2:
        created_paths.append(ws2)

    assert created_paths[0] != created_paths[1]
    assert not created_paths[0].exists()
    assert not created_paths[1].exists()


def test_f2_t1_sweep_orphaned_session_workspaces_returns_exact_count(tmp_path: Path) -> None:
    for i in range(3):
        orphan = tmp_path / f"localalbum_session_orphan_{i}"
        orphan.mkdir()
        (orphan / "leftover.wav").write_bytes(b"RIFF")

    swept = sweep_orphaned_session_workspaces(base_tmp=tmp_path)
    assert swept == 3
    assert [p for p in tmp_path.iterdir() if p.name.startswith("localalbum_session_")] == []


def test_f2_t1_privacy_log_filter_scrubs_posix_paths() -> None:
    flt = PrivacyLogFilter()
    logger = logging.getLogger("test.f2.posix")
    rec = logger.makeRecord(
        logger.name,
        logging.INFO,
        __file__,
        10,
        "Scanning %s route=%s",
        ("/mnt/usb_t7/DCIM/2026/IMG_001.jpg", "/api/lan/v1/capabilities"),
        None,
    )
    assert flt.filter(rec) is True
    rendered = rec.getMessage()
    assert "/mnt/usb_t7" not in rendered
    assert "IMG_001.jpg" not in rendered
    assert "[PATH_REDACTED]" in rendered
    assert "/api/lan/v1/capabilities" in rendered


def test_f2_t1_privacy_log_filter_scrubs_windows_and_unc_paths() -> None:
    flt = PrivacyLogFilter()
    logger = logging.getLogger("test.f2.win")
    rec = logger.makeRecord(
        logger.name,
        logging.INFO,
        __file__,
        20,
        r"Win=%s UNC=%s",
        (r"C:\Users\Alice\Pictures\secret.jpg", r"\\nas01\family\2026\beach.heic"),
        None,
    )
    assert flt.filter(rec) is True
    rendered = rec.getMessage()
    assert "Alice" not in rendered
    assert "nas01" not in rendered
    assert "secret.jpg" not in rendered
    assert "beach.heic" not in rendered
    assert "[PATH_REDACTED]" in rendered


def test_f2_t1_privacy_log_filter_scrubs_ai_and_delta_payloads(caplog: pytest.LogCaptureFixture) -> None:
    logger = logging.getLogger("test.f2.payloads")
    logger.setLevel(logging.INFO)
    logger.propagate = True
    install_privacy_log_filter(logger)

    with caplog.at_level(logging.INFO, logger=logger.name):
        logger.info(
            'stage=ocr batch=1 ocrText="Bank card 6222" vlmSummary="Birthday dinner" personName=%s deltas=%s',
            "Alice",
            '[{"opType":"PERSON_NAME_SET","payload":{"personName":"Bob"}}]',
        )

    text = caplog.text
    assert "stage=ocr" in text
    assert "batch=1" in text
    assert "Bank card 6222" not in text
    assert "Birthday dinner" not in text
    assert "Alice" not in text
    assert "Bob" not in text
    assert "[REDACTED]" in text


# ===========================================================================
# F3: `MODEL_PACKAGE_SPEC` v2 & `scripts/package_model_zip.py` (Tier 1: 5 tests)
# ===========================================================================


def test_f3_t1_cli_pack_and_validate_v1_full_dual_encoder(tmp_path: Path) -> None:
    vis_p = tmp_path / "visual.onnx"
    txt_p = tmp_path / "text.onnx"
    voc_p = tmp_path / "vocab.json"
    mrg_p = tmp_path / "merges.txt"
    out_zip = tmp_path / "v1_clip.zip"

    vis_p.write_bytes(make_v1_visual_onnx(image_size=224, embedding_dim=8))
    txt_p.write_bytes(make_text_onnx(seq_len=77, embedding_dim=8))
    voc_bytes, mrg_bytes = make_byte_bpe_assets()
    voc_p.write_bytes(voc_bytes)
    mrg_p.write_bytes(mrg_bytes)

    pack_proc = subprocess.run(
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
            "imported:semantic:test_v1",
            "--model-id",
            "clip-v1",
            "--display-name",
            "CLIP v1 Test",
            "--visual-model",
            str(vis_p),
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
    assert pack_proc.returncode == 0, pack_proc.stderr
    assert out_zip.is_file()

    val_proc = subprocess.run(
        [sys.executable, str(SCRIPTS_DIR / "package_model_zip.py"), "validate", str(out_zip)],
        capture_output=True,
        text=True,
        check=False,
    )
    assert val_proc.returncode == 0, val_proc.stderr
    report = json.loads(val_proc.stdout)
    assert report["valid"] is True
    assert report["schemaVersion"] == 1
    assert report["slotId"] == "semantic"


def test_f3_t1_v2_text_only_companion_wordpiece_verify_ort(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    fake_ort = build_fake_onnxruntime_module()
    monkeypatch.setitem(sys.modules, "onnxruntime", fake_ort)

    txt_p = tmp_path / "text.onnx"
    vtxt_p = tmp_path / "vocab.txt"
    out_zip = tmp_path / "v2_wp.zip"
    txt_p.write_bytes(make_text_onnx(seq_len=32, embedding_dim=16))
    vtxt_p.write_bytes(make_wordpiece_vocab_txt())

    rc_pack = pmz.main(
        [
            "pack",
            "--output",
            str(out_zip),
            "--slot",
            "semantic",
            "--schema-version",
            "2",
            "--mode",
            "text_only_companion",
            "--provider-id",
            "imported:semantic:bge_wp",
            "--model-id",
            "bge-small",
            "--display-name",
            "BGE WordPiece",
            "--text-model",
            str(txt_p),
            "--vocab-txt",
            str(vtxt_p),
            "--tokenizer-type",
            "wordpiece",
            "--max-seq-len",
            "32",
            "--embedding-dim",
            "16",
            "--pooling",
            "cls",
            "--verify-ort",
        ]
    )
    assert rc_pack == 0
    _ = capsys.readouterr()

    rc_val = pmz.main(["validate", str(out_zip), "--verify-ort"])
    assert rc_val == 0
    report = json.loads(capsys.readouterr().out)
    assert report["valid"] is True
    assert report["ort_verified"] is True
    assert report["ort_outputs"]["textModel"] == [1, 16]
    with zipfile.ZipFile(out_zip, "r") as zf:
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        assert "visualModel" not in manifest["files"]


def test_f3_t1_v2_sentencepiece_skip_english_translation(tmp_path: Path) -> None:
    txt_p = tmp_path / "text.onnx"
    sp_p = tmp_path / "sp.model"
    out_zip = tmp_path / "v2_sp.zip"
    txt_p.write_bytes(make_text_onnx(seq_len=64, embedding_dim=12, output_rank=3))
    sp_p.write_bytes(make_synthetic_sp_model())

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
            "2",
            "--mode",
            "text_only_companion",
            "--provider-id",
            "imported:semantic:siglip2_sp",
            "--model-id",
            "siglip2-base",
            "--display-name",
            "SigLIP2 Companion",
            "--text-model",
            str(txt_p),
            "--sp-model",
            str(sp_p),
            "--tokenizer-type",
            "sentencepiece",
            "--max-seq-len",
            "64",
            "--embedding-dim",
            "12",
            "--pooling",
            "mean",
            "--skip-english-translation",
            "--nfkc-normalize",
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr
    report = json.loads(proc.stdout)
    assert report["valid"] is True
    assert report["schemaVersion"] == 2
    assert report["mode"] == "text_only_companion"
    assert report["assets"]["sp_model_pieces"] >= 5
    with zipfile.ZipFile(out_zip, "r") as zf:
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        assert manifest["contract"]["tokenizerType"] == "sentencepiece"
        assert manifest["contract"]["skipEnglishTranslation"] is True
        assert manifest["contract"]["nfkcNormalize"] is True


def test_f3_t1_v2_tokenizer_json_two_input_bindings(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setitem(sys.modules, "onnxruntime", build_fake_onnxruntime_module())

    txt_p = tmp_path / "text_2in.onnx"
    tj_p = tmp_path / "tokenizer.json"
    out_zip = tmp_path / "v2_2in.zip"
    txt_p.write_bytes(
        make_text_onnx(
            seq_len=48,
            embedding_dim=8,
            input_names=("input_ids", "attention_mask"),
            input_dtype=TensorProto.INT64,
        )
    )
    tj_p.write_bytes(make_tokenizer_json("WordPiece"))

    bindings = json.dumps(
        {
            "input_ids": "input_ids",
            "attention_mask": "attention_mask",
            "token_type_ids": None,
            "dtype": "int64",
        }
    )
    rc = pmz.main(
        [
            "pack",
            "--output",
            str(out_zip),
            "--slot",
            "semantic",
            "--schema-version",
            "2",
            "--mode",
            "text_only_companion",
            "--provider-id",
            "imported:semantic:two_input",
            "--model-id",
            "two-in-v2",
            "--display-name",
            "Two Input V2",
            "--text-model",
            str(txt_p),
            "--tokenizer-json",
            str(tj_p),
            "--tokenizer-type",
            "wordpiece",
            "--max-seq-len",
            "48",
            "--embedding-dim",
            "8",
            "--input-bindings",
            bindings,
            "--verify-ort",
        ]
    )
    assert rc == 0
    rep = pmz.validate_zip(out_zip, verify_ort=True)
    assert rep.ort_verified is True
    assert rep.manifest["contract"]["inputBindings"]["attention_mask"] == "attention_mask"


@pytest.mark.parametrize("pooling", ["eos", "cls", "mean", "first_output"])
def test_f3_t1_v2_pooling_variants_and_json_report(tmp_path: Path, pooling: str) -> None:
    txt_p = tmp_path / f"text_{pooling}.onnx"
    vtxt_p = tmp_path / "vocab.txt"
    out_zip = tmp_path / f"v2_{pooling}.zip"
    txt_p.write_bytes(make_text_onnx(seq_len=24, embedding_dim=8, output_rank=3))
    vtxt_p.write_bytes(make_wordpiece_vocab_txt())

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
            "2",
            "--mode",
            "text_only_companion",
            "--provider-id",
            f"imported:semantic:pool_{pooling}",
            "--model-id",
            f"pool-{pooling}",
            "--display-name",
            f"Pool {pooling}",
            "--text-model",
            str(txt_p),
            "--vocab-txt",
            str(vtxt_p),
            "--tokenizer-type",
            "wordpiece",
            "--max-seq-len",
            "24",
            "--embedding-dim",
            "8",
            "--pooling",
            pooling,
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr
    report = json.loads(proc.stdout)
    assert report["valid"] is True
    assert report["schemaVersion"] == 2
    assert report["mode"] == "text_only_companion"
    with zipfile.ZipFile(out_zip, "r") as zf:
        assert "manifest.json" in zf.namelist()
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        assert manifest["contract"]["pooling"] == pooling
