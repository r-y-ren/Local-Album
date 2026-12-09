from __future__ import annotations

import hashlib
import json
from pathlib import Path

import pytest

from localalbum_scanner.protocol import (
    DELTA_OP_TYPES,
    HEAD_FINGERPRINT_WINDOW_BYTES,
    DeltaOp,
    LibraryMetadata,
    ScanLease,
    SnapshotManifest,
    SnapshotShard,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    is_ignored_rel_path,
    normalize_rel_path,
    parse_delta_ndjson,
    parse_external_path,
    thumb_rel_path,
    to_external_path,
    validate_library_root_non_nested,
)


def test_media_and_face_key_determinism_and_thumb_bucketing() -> None:
    k1 = compute_media_key("lib-1", "2026/DCIM/a.jpg", 1024, "deadbeef")
    k2 = compute_media_key("lib-1", "2026/DCIM/a.jpg", 1024, "deadbeef")
    assert k1 == k2 and len(k1) == 64
    assert k1 == compute_media_key("lib-1", "2026/DCIM//a.jpg", 1024, "DEADBEEF")
    assert k1 == hashlib.sha256(b"lib-1\x002026/DCIM/a.jpg\x001024\x00deadbeef").hexdigest()

    fk = compute_face_key(k1, (0.1234, 0.2004, 0.4566, 0.8999))
    assert fk == compute_face_key(k1, (0.1231, 0.2002, 0.4569, 0.8996))
    # Verify exact decimal ROUND_HALF_UP boundary parity with Kotlin BigDecimal.HALF_UP
    # Note: 0.0005*1000=0.5 (-> 1), 0.0025*1000=2.5 (-> 3), 0.0125*1000=12.5 (-> 13),
    # 0.1235*1000=123.5 (-> 124), 0.1245*1000=124.5 (-> 125), 0.5005*1000=500.5 (-> 501), 0.9995*1000=999.5 (-> 1000)
    fk_half = compute_face_key(k1, (0.0005, 0.0025, 0.0125, 1.5))
    assert fk_half == hashlib.sha256(f"{k1}\x001,3,13,1000".encode("utf-8")).hexdigest()
    assert fk_half == compute_face_key(k1, (0.001, 0.003, 0.013, 1.0))

    fk_decimal_parity = compute_face_key(k1, (0.0025, 0.1235, 0.5005, 0.9995))
    assert fk_decimal_parity == hashlib.sha256(f"{k1}\x003,124,501,1000".encode("utf-8")).hexdigest()
    assert compute_face_key(k1, (-0.0, 0.1245, 0.5005, 1.5)) == (
        hashlib.sha256(f"{k1}\x000,125,501,1000".encode("utf-8")).hexdigest()
    )

    mk_t7 = compute_media_key("lib-t7", "2026/春节/团圆.png", 4096, compute_fingerprint_head(b"A" * 4096))
    assert (
        compute_face_key(mk_t7, (0.0025, 0.1235, 0.5005, 0.9995))
        == "28dface80dc5dd7a0d0b7a647dc759c8903707d14559499c8a31a2204ae0cebf"
    )

    assert thumb_rel_path("grid", k1) == f".localalbum/thumbs/grid/{k1[0:2]}/{k1[2:4]}/{k1}.webp"
    assert thumb_rel_path("preview", k1) == f".localalbum/thumbs/preview/{k1[0:2]}/{k1[2:4]}/{k1}.webp"
    assert thumb_rel_path("faces", fk) == f".localalbum/thumbs/faces/{fk[0:2]}/{fk[2:4]}/{fk}.webp"

    with pytest.raises(ValueError):
        thumb_rel_path("invalid", k1)  # type: ignore[arg-type]
    with pytest.raises(ValueError):
        thumb_rel_path("grid", "abc")


def test_fingerprint_head_and_external_uri_roundtrip() -> None:
    assert HEAD_FINGERPRINT_WINDOW_BYTES == 4096
    head_a = b"a" * 4096 + b"trailing-1"
    head_b = b"a" * 4096 + b"trailing-2"
    assert compute_fingerprint_head(head_a) == compute_fingerprint_head(head_b)
    assert compute_fingerprint_head(head_a) == hashlib.sha256(b"a" * 4096).hexdigest()

    ext = to_external_path("lib-1", "2026/DCIM//a.jpg")
    assert ext == "ext://lib-1/2026/DCIM/a.jpg"
    assert parse_external_path(ext) == ("lib-1", "2026/DCIM/a.jpg")
    assert parse_external_path("/storage/emulated/0/a.jpg") is None
    assert parse_external_path("ext://lib-1/../secret.jpg") is None


def test_relative_path_rejects_backslash_and_traversal() -> None:
    assert normalize_rel_path("2026/DCIM//a.jpg") == "2026/DCIM/a.jpg"
    for bad in ("a\\b.jpg", "../secret.jpg", "a/../b.jpg", "./a.jpg", "", "   ", "/", "a\0b.jpg"):
        with pytest.raises(ValueError):
            normalize_rel_path(bad)


def test_nested_library_root_and_nomedia_rejected(tmp_path) -> None:
    with pytest.raises(ValueError):
        validate_library_root_non_nested("/mnt/t7/Photos/2026", ["/mnt/t7/Photos"])
    with pytest.raises(ValueError):
        validate_library_root_non_nested("/mnt/t7", ["/mnt/t7/Photos"])
    with pytest.raises(ValueError):
        validate_library_root_non_nested("/mnt/t7/Photos", ["/mnt/t7/Photos"])

    # Sibling roots are valid
    validate_library_root_non_nested("/mnt/t7/Videos", ["/mnt/t7/Photos"])

    # Existing .localalbum in ancestor directory is rejected
    parent_root = tmp_path / "ParentLib"
    (parent_root / ".localalbum").mkdir(parents=True)
    child_root = parent_root / "Sub"
    child_root.mkdir()
    with pytest.raises(ValueError):
        validate_library_root_non_nested(str(child_root), [])

    # Re-registering a root that itself has .localalbum is allowed
    validate_library_root_non_nested(str(parent_root), [])

    assert is_ignored_rel_path("Private/a.jpg", {".thumbnails"}, {"Private"})
    assert is_ignored_rel_path(".localalbum/thumbs/grid/a.webp", set(), set())


def test_ignore_rules_case_insensitive_dotfiles_and_regex() -> None:
    assert is_ignored_rel_path("2026/THUMBNAILS/img.jpg", {"thumbnails"}, set())
    assert is_ignored_rel_path(".git/config", set(), set())
    assert is_ignored_rel_path("2026/.hidden/img.jpg", set(), set())
    assert not is_ignored_rel_path(".hidden_file.jpg", set(), set())
    assert is_ignored_rel_path("Private/Sub/deep/a.jpg", set(), {"Private/Sub"})
    assert not is_ignored_rel_path("Private/a.jpg", set(), {"Private/Sub"})
    assert is_ignored_rel_path("2026/.trash_dir/a.jpg", set(), set(), ignore_patterns=[r"^.trash", r"[invalid"])
    assert is_ignored_rel_path("2026/.trash_file.jpg", set(), set(), ignore_patterns=[r"^.trash", r"[invalid"])
    assert not is_ignored_rel_path("2026/DCIM/img_01.jpg", {"thumbnails"}, {"Private"}, ignore_patterns=[r"^.trash"])


def test_protocol_models_roundtrip_and_delta_18_ops() -> None:
    lib = LibraryMetadata(libraryId="lib-1", alias="Samsung T7", formatVersion=1, createdAtMs=1700000000000)
    assert LibraryMetadata.from_json(lib.to_json()) == lib

    lease = ScanLease.from_dict(
        {
            "ownerDeviceId": "pc-1",
            "ownerName": "Workstation",
            "mode": "INCREMENTAL",
            "progress": 0.5,
            "heartbeatAt": 1000,
            "leaseExpiresAt": 61000,
            "currentStage": "face",
            "processedCount": 10,
            "totalCount": 20,
        }
    )
    assert lease.heartbeatAtMs == 1000 and lease.leaseExpiresAtMs == 61000
    assert ScanLease.from_json(lease.to_json()) == lease
    with pytest.raises(ValueError):
        ScanLease(ownerDeviceId="pc-1", ownerName="PC", mode="FULL", progress=1.2)

    shard = SnapshotShard(
        name="media",
        relPath=".localalbum/snapshots/v_100_1/media.ndjson",
        sha256="a" * 64,
        byteSize=512,
        recordCount=3,
    )
    manifest = SnapshotManifest(
        libraryId="lib-1",
        snapshotVersion="v_100_1",
        snapshotDir=".localalbum/snapshots/v_100_1",
        createdAtMs=1700000001000,
        mediaCount=3,
        shards=[shard],
        spaces=["semantic:eva02:v1", "semantic:siglip2:v1"],
        compactedPatches=["dev1_p1.zip"],
        compactedDeltaOffsets={"dev1": 42},
    )
    assert SnapshotManifest.from_json(manifest.to_json()) == manifest

    expected_ops = {
        "FAVORITE",
        "TRASH",
        "PURGE",
        "ALBUM_UPSERT",
        "ALBUM_MOVE",
        "ALBUM_DELETE",
        "ALBUM_MEMBER_ADD",
        "ALBUM_MEMBER_REMOVE",
        "TAG_UPSERT",
        "TAG_DELETE",
        "TAG_REF_ADD",
        "TAG_REF_REMOVE",
        "PERSON_NAME_SET",
        "PERSON_TAG_ADD",
        "PERSON_TAG_REMOVE",
        "PERSON_HIDE",
        "FACE_MERGE",
        "FACE_REMOVE_OR_REASSIGN",
    }
    assert DELTA_OP_TYPES == expected_ops

    lines = []
    for idx, op_type in enumerate(sorted(expected_ops)):
        op = DeltaOp(
            opId=f"op-{idx}",
            deviceId="phone-a",
            timestampMs=1700000000000 + idx,
            opType=op_type,
            payload={"index": idx},
        )
        assert op.lww_key() == (1700000000000 + idx, "phone-a")
        assert DeltaOp.from_json(op.to_json()) == op
        lines.append(op.to_json())

    with pytest.raises(ValueError):
        DeltaOp(opId="op-bad", deviceId="phone-a", timestampMs=1, opType="REMOVE_FACE", payload={})

    ndjson = "\n".join([lines[0], "", lines[1], '{"opId": "truncated'])
    parsed = parse_delta_ndjson(ndjson)
    assert len(parsed) == 2

    bad_middle_ndjson = "\n".join([lines[0], '{"opId": "broken', lines[1]])
    with pytest.raises(ValueError):
        parse_delta_ndjson(bad_middle_ndjson)


def test_delta_ndjson_preserves_u2028_and_u2029_in_payload() -> None:
    op1 = DeltaOp(
        opId="op-u2028",
        deviceId="dev-1",
        timestampMs=1234,
        opType="PERSON_NAME_SET",
        payload={"personName": "Alice\u2028Bob"},
    )
    op2 = DeltaOp(
        opId="op-u2029",
        deviceId="dev-1",
        timestampMs=1235,
        opType="TAG_UPSERT",
        payload={"tag": "Line1\u2029Line2"},
    )
    assert parse_delta_ndjson(op1.to_json()) == [op1]
    assert parse_delta_ndjson(f"{op1.to_json()}\r\n{op2.to_json()}\r\n") == [op1, op2]


def test_protocol_models_reject_bool_in_int_and_float_fields() -> None:
    with pytest.raises(ValueError):
        LibraryMetadata.from_dict(
            {"libraryId": "lib-1", "alias": "T7", "formatVersion": True, "createdAtMs": 0}
        )
    with pytest.raises(ValueError):
        LibraryMetadata.from_dict(
            {"libraryId": "lib-1", "alias": "T7", "formatVersion": 1, "createdAtMs": False}
        )

    for bad_field in (
        {"progress": True},
        {"heartbeatAtMs": True},
        {"leaseExpiresAtMs": False},
        {"processedCount": True},
        {"totalCount": False},
    ):
        payload = {
            "ownerDeviceId": "pc-1",
            "ownerName": "PC",
            "mode": "FULL",
            **bad_field,
        }
        with pytest.raises(ValueError):
            ScanLease.from_dict(payload)

    with pytest.raises(ValueError):
        SnapshotShard.from_dict(
            {
                "name": "media",
                "relPath": "media.ndjson",
                "sha256": "a" * 64,
                "byteSize": True,
                "recordCount": 0,
            }
        )
    with pytest.raises(ValueError):
        SnapshotShard.from_dict(
            {
                "name": "media",
                "relPath": "media.ndjson",
                "sha256": "a" * 64,
                "byteSize": 10,
                "recordCount": False,
            }
        )

    base_manifest = {
        "libraryId": "lib-1",
        "snapshotVersion": "v_1",
        "snapshotDir": ".localalbum/snapshots/v_1",
        "createdAtMs": 100,
        "formatVersion": 1,
        "mediaCount": 0,
        "compactedDeltaOffsets": {"dev1": 1},
    }
    for bad_manifest_patch in (
        {"createdAtMs": True},
        {"formatVersion": False},
        {"mediaCount": True},
        {"compactedDeltaOffsets": {"dev1": True}},
    ):
        with pytest.raises(ValueError):
            SnapshotManifest.from_dict({**base_manifest, **bad_manifest_patch})

    for bad_ts in (True, False):
        with pytest.raises(ValueError):
            DeltaOp.from_dict(
                {
                    "opId": "op-1",
                    "deviceId": "dev-1",
                    "timestampMs": bad_ts,
                    "opType": "FAVORITE",
                    "payload": {},
                }
            )


def test_validate_library_root_non_nested_rejects_empty_and_whitespace() -> None:
    for bad_root in ("", "   ", Path("   ")):
        with pytest.raises(ValueError):
            validate_library_root_non_nested(bad_root, [])
