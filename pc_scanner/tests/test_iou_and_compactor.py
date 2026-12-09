from __future__ import annotations

import io
import json
import zipfile
from pathlib import Path
from typing import Any

import pytest

from localalbum_scanner.compactor import Compactor
from localalbum_scanner.iou_inheritance import (
    ClusterMeta,
    FaceBoxRecord,
    FaceDeltaOverrides,
    compute_iou,
    inherit_cluster_annotations,
)
from localalbum_scanner.protocol import (
    DELTA_OP_TYPES,
    DELTAS_DIR_REL,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    DeltaOp,
    SnapshotManifest,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport


def _make_patch_zip(created_at_ms: int, tables: dict[str, list[dict]], spaces: list[str] | None = None) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(
            "manifest.json",
            json.dumps({"createdAtMs": created_at_ms, "spaces": spaces or []}),
        )
        for name, rows in tables.items():
            ndjson = "\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + ("\n" if rows else "")
            zf.writestr(f"{name}.ndjson", ndjson)
    return buf.getvalue()


def _write_deltas(transport: LocalFsTransport, device_id: str, ops: list[DeltaOp], trailing_garbage: str = "") -> None:
    content = "".join(op.to_json() + "\n" for op in ops) + trailing_garbage
    transport.write_bytes_atomic(f"{DELTAS_DIR_REL}/{device_id}.ndjson", content.encode("utf-8"))


def test_compactor_merges_patches_and_prevents_concurrent_album_parent_cycle(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    writer = SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000)

    base = SnapshotPayload(
        library_id="lib-1",
        media=[
            {
                "filePath": "ext://lib-1/2026/a.jpg",
                "mediaKey": "a" * 64,
                "syncTier": "PC_HIGH",
                "ocrText": "PC OCR RESULT",
                "isFavorite": False,
                "isTrashed": False,
            }
        ],
        analysis_state=[
            {
                "filePath": "ext://lib-1/2026/a.jpg",
                "stageId": "ocr",
                "providerId": "pc:rapidocr",
                "modelVersion": 2,
                "syncTier": "PC_HIGH",
            }
        ],
        custom_albums=[
            {"albumUuid": "alb-1", "parentUuid": None, "name": "Album1", "isDeleted": False},
            {"albumUuid": "alb-2", "parentUuid": None, "name": "Album2", "isDeleted": False},
        ],
    )
    writer.publish_atomic(base, task_id="base")

    # Two mobile patches: older mobile fallback must NOT downgrade existing PC_HIGH; newer adds mobile photo
    transport.write_bytes_atomic(
        f"{PATCHES_DIR_REL}/devA_001.zip",
        _make_patch_zip(
            100,
            {
                "media": [
                    {
                        "filePath": "ext://lib-1/2026/a.jpg",
                        "mediaKey": "a" * 64,
                        "syncTier": "MOBILE_FALLBACK",
                        "ocrText": "downgraded mobile ocr",
                    },
                    {
                        "filePath": "ext://lib-1/2026/b.jpg",
                        "mediaKey": "b" * 64,
                        "syncTier": "MOBILE_FALLBACK",
                    },
                ],
                "analysis_state": [
                    {
                        "filePath": "ext://lib-1/2026/a.jpg",
                        "stageId": "ocr",
                        "providerId": "mobile:mlkit",
                        "modelVersion": 1,
                        "syncTier": "MOBILE_FALLBACK",
                    }
                ],
            },
        ),
    )

    # Concurrent cycle moves: Device A moves Album1 -> under Album2; Device B moves Album2 -> under Album1
    _write_deltas(
        transport,
        "devA",
        [
            DeltaOp("op-move-1", "devA", 1000, "ALBUM_MOVE", {"albumUuid": "alb-1", "parentUuid": "alb-2"}),
        ],
    )
    _write_deltas(
        transport,
        "devB",
        [
            DeltaOp("op-move-2", "devB", 2000, "ALBUM_MOVE", {"albumUuid": "alb-2", "parentUuid": "alb-1"}),
        ],
    )

    compactor = Compactor(transport, snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_005_000))
    result = compactor.compact_and_publish(task_id="compact-1")

    assert result.rejected_album_cycles == 1
    assert result.compacted_patches == ["devA_001.zip"]
    # Patches deleted only AFTER manifest.current.json swap succeeded
    assert transport.list_rel_files(PATCHES_DIR_REL) == []
    manifest = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    assert "devA_001.zip" in manifest.compactedPatches

    albums = {a["albumUuid"]: a for a in result.payload.custom_albums}
    assert albums["alb-1"]["parentUuid"] == "alb-2"
    assert albums["alb-2"]["parentUuid"] is None

    media = {m["filePath"]: m for m in result.payload.media}
    assert media["ext://lib-1/2026/a.jpg"]["syncTier"] == "PC_HIGH"
    assert media["ext://lib-1/2026/a.jpg"]["ocrText"] == "PC OCR RESULT"
    assert "ext://lib-1/2026/b.jpg" in media
    analysis = {(a["filePath"], a["stageId"]): a for a in result.payload.analysis_state}
    assert analysis[("ext://lib-1/2026/a.jpg", "ocr")]["syncTier"] == "PC_HIGH"


def test_compactor_all_18_ops_tombstones_and_crash_truncated_delta_tail(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    writer = SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000)

    base = SnapshotPayload(
        library_id="lib-1",
        media=[
            {"filePath": "ext://lib-1/p1.jpg", "mediaKey": "1" * 64, "isFavorite": False, "isTrashed": False},
            {"filePath": "ext://lib-1/p2.jpg", "mediaKey": "2" * 64, "isFavorite": False, "isTrashed": False},
        ],
        faces=[
            {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "clu-1", "personName": None},
            {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f2", "clusterUuid": "clu-2", "personName": None},
            {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f3", "clusterUuid": "clu-3", "personName": None},
        ],
        face_cluster_meta=[
            {"clusterUuid": "clu-1", "personName": None, "status": "ACTIVE"},
            {"clusterUuid": "clu-2", "personName": "OldTwo", "status": "ACTIVE"},
            {"clusterUuid": "clu-3", "personName": None, "status": "ACTIVE"},
        ],
        embeddings=[
            {"filePath": "ext://lib-1/p2.jpg", "spaceId": "semantic:eva02:v1", "syncTier": "PC_HIGH"},
        ],
    )
    writer.publish_atomic(base, task_id="base")

    op_valid_1 = DeltaOp("op-1", "phoneA", 100, "FAVORITE", {"filePath": "ext://lib-1/p1.jpg", "isFavorite": True})
    op_valid_2 = DeltaOp("op-2", "phoneA", 110, "TRASH", {"filePath": "ext://lib-1/p2.jpg", "isTrashed": True})
    op_valid_3 = DeltaOp("op-3", "phoneA", 120, "PURGE", {"filePath": "ext://lib-1/p2.jpg"})
    op_valid_4 = DeltaOp("op-4", "phoneA", 130, "ALBUM_UPSERT", {"albumUuid": "alb-a", "name": "Trip"})
    op_valid_5 = DeltaOp("op-5", "phoneA", 140, "ALBUM_MEMBER_ADD", {"albumUuid": "alb-a", "filePath": "ext://lib-1/p1.jpg"})
    op_valid_6 = DeltaOp("op-6", "phoneA", 150, "TAG_UPSERT", {"tagUuid": "tag-a", "name": "#Travel"})
    op_valid_7 = DeltaOp("op-7", "phoneA", 160, "TAG_REF_ADD", {"tagUuid": "tag-a", "filePath": "ext://lib-1/p1.jpg"})
    op_valid_8 = DeltaOp("op-8", "phoneA", 170, "PERSON_NAME_SET", {"clusterUuid": "clu-1", "personName": "Alice"})
    op_valid_9 = DeltaOp("op-9", "phoneA", 180, "PERSON_TAG_ADD", {"clusterUuid": "clu-1", "tagName": "#家人"})
    op_valid_10 = DeltaOp("op-10", "phoneA", 190, "PERSON_HIDE", {"clusterUuid": "clu-3", "hidden": True})
    op_valid_11 = DeltaOp("op-11", "phoneA", 200, "FACE_MERGE", {"sourceClusterUuid": "clu-2", "targetClusterUuid": "clu-1"})
    op_valid_12 = DeltaOp("op-12", "phoneA", 210, "FACE_REMOVE_OR_REASSIGN", {"faceKey": "f3", "action": "REMOVE"})

    # Append a crash-truncated final line at the end of phoneA.ndjson
    truncated_tail = '{"opId":"op-13","deviceId":"phoneA","timestampMs":220,"opType":"FAVORITE"'
    _write_deltas(
        transport,
        "phoneA",
        [
            op_valid_1, op_valid_2, op_valid_3, op_valid_4,
            op_valid_5, op_valid_6, op_valid_7, op_valid_8,
            op_valid_9, op_valid_10, op_valid_11, op_valid_12,
        ],
        trailing_garbage=truncated_tail,
    )

    compactor = Compactor(transport, snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_010_000))
    res1 = compactor.compact_and_publish(task_id="c1")

    assert res1.applied_delta_ops == 12
    assert "f3" in res1.removed_face_keys
    # Byte offset stopped BEFORE the truncated line!
    expected_valid_bytes = sum(
        len((op.to_json() + "\n").encode("utf-8"))
        for op in [
            op_valid_1, op_valid_2, op_valid_3, op_valid_4,
            op_valid_5, op_valid_6, op_valid_7, op_valid_8,
            op_valid_9, op_valid_10, op_valid_11, op_valid_12,
        ]
    )
    assert res1.compacted_delta_offsets["phoneA"] == expected_valid_bytes

    media_map = {m["filePath"]: m for m in res1.payload.media}
    assert media_map["ext://lib-1/p1.jpg"]["isFavorite"] is True
    assert "ext://lib-1/p2.jpg" not in media_map
    assert len(res1.payload.embeddings) == 0  # PURGE cascaded embeddings
    assert [t["filePath"] for t in res1.payload.deletion_tombstones] == ["ext://lib-1/p2.jpg"]

    faces_map = {f["faceKey"]: f for f in res1.payload.faces}
    assert "f3" not in faces_map
    assert faces_map["f2"]["clusterUuid"] == "clu-1"
    assert faces_map["f2"]["personName"] == "Alice"

    # Now phoneA finishes writing op-13 + adds ALBUM_DELETE & TAG_DELETE & PERSON_TAG_REMOVE
    op_13 = DeltaOp("op-13", "phoneA", 220, "FAVORITE", {"filePath": "ext://lib-1/p1.jpg", "isFavorite": False})
    op_14 = DeltaOp("op-14", "phoneA", 230, "ALBUM_MEMBER_REMOVE", {"albumUuid": "alb-a", "filePath": "ext://lib-1/p1.jpg"})
    op_15 = DeltaOp("op-15", "phoneA", 240, "ALBUM_DELETE", {"albumUuid": "alb-a"})
    op_16 = DeltaOp("op-16", "phoneA", 250, "TAG_REF_REMOVE", {"tagUuid": "tag-a", "filePath": "ext://lib-1/p1.jpg"})
    op_17 = DeltaOp("op-17", "phoneA", 260, "TAG_DELETE", {"tagUuid": "tag-a"})
    op_18 = DeltaOp("op-18", "phoneA", 270, "PERSON_TAG_REMOVE", {"clusterUuid": "clu-1", "tagName": "家人"})

    _write_deltas(
        transport,
        "phoneA",
        [
            op_valid_1, op_valid_2, op_valid_3, op_valid_4,
            op_valid_5, op_valid_6, op_valid_7, op_valid_8,
            op_valid_9, op_valid_10, op_valid_11, op_valid_12,
            op_13, op_14, op_15, op_16, op_17, op_18,
        ],
    )

    res2 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_020_000),
    ).compact_and_publish(task_id="c2")
    assert res2.applied_delta_ops == 6
    assert {m["filePath"]: m for m in res2.payload.media}["ext://lib-1/p1.jpg"]["isFavorite"] is False
    assert res2.payload.custom_albums[0]["isDeleted"] is True
    assert res2.payload.custom_album_media == []
    assert res2.payload.user_tags[0]["isDeleted"] is True
    assert res2.payload.media_tag_refs == []
    assert res2.payload.face_cluster_tags[0]["isDeleted"] is True


def test_iou_inheritance_transfers_name_and_tags_and_respects_threshold() -> None:
    assert "REMOVE_FACE" not in DELTA_OP_TYPES
    assert len(DELTA_OP_TYPES) == 18

    # IoU sanity: exact=1.0, disjoint=0.0, degenerate=0.0, dict & tuple support
    assert compute_iou((0.1, 0.1, 0.5, 0.5), (0.1, 0.1, 0.5, 0.5)) == pytest.approx(1.0)
    assert compute_iou((0.0, 0.0, 0.2, 0.2), (0.5, 0.5, 0.8, 0.8)) == 0.0
    assert compute_iou((0.5, 0.5, 0.5, 0.8), (0.4, 0.4, 0.6, 0.9)) == 0.0

    # Box with IoU ~= 0.625 (>= 0.5): [0.0, 0.0, 0.4, 0.4] vs [0.0, 0.0, 0.5, 0.5] => 0.16 / 0.25 = 0.64
    # Box with IoU ~= 0.35 (< 0.5): [0.0, 0.0, 0.4, 0.4] vs [0.1, 0.1, 0.5, 0.5] => 0.09 / 0.23 = 0.391
    assert 0.5 <= compute_iou((0.0, 0.0, 0.4, 0.4), (0.0, 0.0, 0.5, 0.5))
    assert compute_iou((0.0, 0.0, 0.4, 0.4), (0.15, 0.15, 0.55, 0.55)) < 0.5

    old_faces = [
        FaceBoxRecord(
            media_key="img-1",
            face_key="fk-1",
            cluster_uuid="clu-old-alice",
            box_left=0.0,
            box_top=0.0,
            box_right=0.4,
            box_bottom=0.4,
        ),
        FaceBoxRecord(
            media_key="img-2",
            face_key="fk-2",
            cluster_uuid="clu-old-bob",
            box_left=0.0,
            box_top=0.0,
            box_right=0.4,
            box_bottom=0.4,
        ),
    ]
    new_faces = [
        # IoU = 0.64 >= 0.5 on img-1 -> inherits Alice + tags
        FaceBoxRecord(
            media_key="img-1",
            face_key="fk-new-1",
            cluster_uuid="clu-new-a",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
        ),
        # IoU = 0.27 < 0.5 on img-2 -> must NOT inherit Bob
        FaceBoxRecord(
            media_key="img-2",
            face_key="fk-new-2",
            cluster_uuid="clu-new-b",
            box_left=0.15,
            box_top=0.15,
            box_right=0.55,
            box_bottom=0.55,
        ),
        # Cross-image match on img-999 -> must NOT match img-1 or img-2
        FaceBoxRecord(
            media_key="img-999",
            face_key="fk-new-3",
            cluster_uuid="clu-new-c",
            box_left=0.0,
            box_top=0.0,
            box_right=0.4,
            box_bottom=0.4,
        ),
    ]
    old_meta = {
        "clu-old-alice": ClusterMeta("clu-old-alice", person_name="Alice"),
        "clu-old-bob": ClusterMeta("clu-old-bob", person_name="Bob"),
    }
    old_tags = {
        "clu-old-alice": {"家人", "妈妈"},
        "clu-old-bob": {"同事"},
    }

    out_meta, out_tags = inherit_cluster_annotations(old_faces, new_faces, old_meta, old_tags)
    assert out_meta["clu-new-a"].person_name == "Alice"
    assert out_tags["clu-new-a"] == {"家人", "妈妈"}
    assert "clu-new-b" not in out_meta
    assert "clu-new-c" not in out_meta


def test_iou_inheritance_delta_overrides_remove_reassign_merge_and_tiebreak() -> None:
    # 1. FACE_REMOVE_OR_REASSIGN (REMOVE) suppresses voting from removed face
    old_faces = [
        FaceBoxRecord(media_key="img-1", face_key="fk-removed", cluster_uuid="clu-alice", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="img-2", face_key="fk-reassigned", cluster_uuid="clu-alice", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    new_faces = [
        FaceBoxRecord(media_key="img-1", face_key="fk-new-1", cluster_uuid="clu-target-1", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="img-2", face_key="fk-new-2", cluster_uuid="clu-target-2", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    old_meta = {
        "clu-alice": ClusterMeta("clu-alice", person_name="Alice"),
        "clu-carol": ClusterMeta("clu-carol", person_name="Carol"),
    }
    old_tags = {
        "clu-alice": {"家人"},
        "clu-carol": {"朋友", "旧标签"},
    }
    ops = [
        DeltaOp("d1", "phone", 100, "FACE_REMOVE_OR_REASSIGN", {"faceKey": "fk-removed", "action": "REMOVE"}),
        DeltaOp("d2", "phone", 110, "FACE_REMOVE_OR_REASSIGN", {"faceKey": "fk-reassigned", "action": "REASSIGN", "targetClusterUuid": "clu-carol"}),
        DeltaOp("d3", "phone", 120, "PERSON_TAG_ADD", {"clusterUuid": "clu-carol", "tagName": "#闺蜜"}),
        DeltaOp("d4", "phone", 130, "PERSON_TAG_REMOVE", {"clusterUuid": "clu-carol", "tagName": "旧标签"}),
    ]
    overrides = FaceDeltaOverrides.from_delta_ops(ops)
    out_meta, out_tags = inherit_cluster_annotations(old_faces, new_faces, old_meta, old_tags, delta_overrides=overrides)
    # fk-removed suppressed completely -> clu-target-1 inherits nothing
    assert "clu-target-1" not in out_meta
    # fk-reassigned voted for clu-carol with updated tags
    assert out_meta["clu-target-2"].person_name == "Carol"
    assert out_tags["clu-target-2"] == {"朋友", "闺蜜"}

    # 2. Deterministic tie-break: equal vote count -> cumulative IoU sum -> lexicographical clusterUuid
    tie_old_faces = [
        FaceBoxRecord(media_key="m1", face_key="o1", cluster_uuid="clu-z", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m2", face_key="o2", cluster_uuid="clu-a", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    tie_new_faces = [
        # m1 matches clu-z with IoU 1.0; m2 matches clu-a with IoU 0.64 -> 1 vote each, higher IoU sum wins ("Zebra")
        FaceBoxRecord(media_key="m1", face_key="n1", cluster_uuid="clu-new-iou", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m2", face_key="n2", cluster_uuid="clu-new-iou", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    tie_meta = {
        "clu-z": ClusterMeta("clu-z", person_name="Zebra"),
        "clu-a": ClusterMeta("clu-a", person_name="Alpha"),
    }
    res_meta, _ = inherit_cluster_annotations(tie_old_faces, tie_new_faces, tie_meta, {})
    assert res_meta["clu-new-iou"].person_name == "Zebra"

    # Equal votes AND equal IoU sum -> lexicographically smallest clusterUuid ("clu-a" -> "Alpha")
    lex_new_faces = [
        FaceBoxRecord(media_key="m1", face_key="n3", cluster_uuid="clu-new-lex", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="m2", face_key="n4", cluster_uuid="clu-new-lex", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    res_lex_meta, _ = inherit_cluster_annotations(tie_old_faces, lex_new_faces, tie_meta, {})
    assert res_lex_meta["clu-new-lex"].person_name == "Alpha"

    # 3. Majority vote count (2 votes vs 1 vote) beats higher single IoU, and FACE_MERGE combines votes/tags
    maj_old_faces = [
        FaceBoxRecord(media_key="k1", face_key="mo1", cluster_uuid="clu-m1", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="k2", face_key="mo2", cluster_uuid="clu-m2", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
        FaceBoxRecord(media_key="k3", face_key="mo3", cluster_uuid="clu-other", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    maj_new_faces = [
        FaceBoxRecord(media_key="k1", face_key="mn1", cluster_uuid="clu-merged-out", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        FaceBoxRecord(media_key="k2", face_key="mn2", cluster_uuid="clu-merged-out", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        FaceBoxRecord(media_key="k3", face_key="mn3", cluster_uuid="clu-merged-out", box_left=0.0, box_top=0.0, box_right=0.4, box_bottom=0.4),
    ]
    maj_meta = {
        "clu-m1": ClusterMeta("clu-m1", person_name=None),
        "clu-m2": ClusterMeta("clu-m2", person_name="MergedName"),
        "clu-other": ClusterMeta("clu-other", person_name="OtherName"),
    }
    maj_tags = {"clu-m1": {"家人"}, "clu-m2": {"妈妈"}, "clu-other": {"路人"}}
    merge_ops = [DeltaOp("dm1", "phone", 500, "FACE_MERGE", {"sourceClusterUuid": "clu-m1", "targetClusterUuid": "clu-m2"})]
    maj_out_meta, maj_out_tags = inherit_cluster_annotations(
        maj_old_faces, maj_new_faces, maj_meta, maj_tags, delta_overrides=merge_ops
    )
    assert maj_out_meta["clu-merged-out"].person_name == "MergedName"
    assert maj_out_tags["clu-merged-out"] == {"家人", "妈妈"}


def test_iou_inheritance_face_merge_preserves_target_name_regardless_of_dict_order() -> None:
    old_faces = [
        FaceBoxRecord(media_key="mk1", face_key="of1", cluster_uuid="c2", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    new_faces = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc_target", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    merge_ops = [
        DeltaOp("o1", "d1", 100, "FACE_MERGE", {"sourceClusterUuid": "c2", "targetClusterUuid": "c3"}),
    ]

    # Source appears before target in dict
    meta_src_first = {
        "c2": ClusterMeta("c2", "Robert"),
        "c3": ClusterMeta("c3", "Bobby"),
    }
    out_meta_1, _ = inherit_cluster_annotations(old_faces, new_faces, meta_src_first, {}, delta_overrides=merge_ops)
    assert out_meta_1["nc_target"].person_name == "Bobby"

    # Target appears before source in dict
    meta_tgt_first = {
        "c3": ClusterMeta("c3", "Bobby"),
        "c2": ClusterMeta("c2", "Robert"),
    }
    out_meta_2, _ = inherit_cluster_annotations(old_faces, new_faces, meta_tgt_first, {}, delta_overrides=merge_ops)
    assert out_meta_2["nc_target"].person_name == "Bobby"

    # Sequence input also preserves target's person_name
    out_meta_seq, _ = inherit_cluster_annotations(
        old_faces,
        new_faces,
        [ClusterMeta("c2", "Robert"), ClusterMeta("c3", "Bobby")],
        {},
        delta_overrides=merge_ops,
    )
    assert out_meta_seq["nc_target"].person_name == "Bobby"

    # Target with empty/None name adopts source's name ONLY if target wasn't explicitly cleared
    out_meta_adopt, _ = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {"c2": ClusterMeta("c2", "Robert"), "c3": ClusterMeta("c3", None)},
        {},
        delta_overrides=merge_ops,
    )
    assert out_meta_adopt["nc_target"].person_name == "Robert"

    cleared_tgt_ops = [
        DeltaOp("o0", "d1", 50, "PERSON_NAME_SET", {"clusterUuid": "c3", "personName": None}),
        DeltaOp("o1", "d1", 100, "FACE_MERGE", {"sourceClusterUuid": "c2", "targetClusterUuid": "c3"}),
    ]
    out_meta_cleared, _ = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {"c2": ClusterMeta("c2", "Robert"), "c3": ClusterMeta("c3", "Bobby")},
        {},
        delta_overrides=cleared_tgt_ops,
    )
    assert "nc_target" not in out_meta_cleared


def test_iou_inheritance_cleared_name_not_resurrected_after_face_merge() -> None:
    old_faces = [
        FaceBoxRecord(
            media_key="mk1",
            face_key="of_src",
            cluster_uuid="c_src",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
            person_name="GhostName",
        ),
    ]
    new_faces = [
        FaceBoxRecord(
            media_key="mk1",
            face_key="nf1",
            cluster_uuid="c_new",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
        ),
    ]
    ops = [
        DeltaOp("o1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        DeltaOp("o2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    out_meta, _ = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {"c_src": ClusterMeta("c_src", "GhostName")},
        {},
        delta_overrides=ops,
    )
    assert "c_new" not in out_meta

    # If target has its own face with a valid name (not cleared), target keeps its own name while source's GhostName stays suppressed
    old_faces_with_tgt = old_faces + [
        FaceBoxRecord(
            media_key="mk2",
            face_key="of_tgt",
            cluster_uuid="c_tgt",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
            person_name="RealTarget",
        ),
    ]
    new_faces_with_tgt = new_faces + [
        FaceBoxRecord(
            media_key="mk2",
            face_key="nf2",
            cluster_uuid="c_new",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
        ),
    ]
    out_meta_2, _ = inherit_cluster_annotations(
        old_faces_with_tgt,
        new_faces_with_tgt,
        {},
        {},
        delta_overrides=ops,
    )
    assert out_meta_2["c_new"].person_name == "RealTarget"


def test_iou_inheritance_tag_lww_across_face_merge() -> None:
    old_faces = [
        FaceBoxRecord(media_key="mk1", face_key="of1", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    new_faces = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="c_new", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]

    # Newer PERSON_TAG_ADD on source beats older PERSON_TAG_REMOVE on target across FACE_MERGE
    ops_add_wins = [
        DeltaOp("o1", "d1", 100, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        DeltaOp("o2", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
        DeltaOp("o3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    _, out_tags_add = inherit_cluster_annotations(old_faces, new_faces, {}, {"c_tgt": {"VIP"}}, delta_overrides=ops_add_wins)
    assert out_tags_add["c_new"] == {"VIP"}

    # Newer PERSON_TAG_REMOVE on target beats older PERSON_TAG_ADD on source across FACE_MERGE
    ops_rem_wins = [
        DeltaOp("o1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
        DeltaOp("o2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        DeltaOp("o3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    _, out_tags_rem = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=ops_rem_wins)
    assert "c_new" not in out_tags_rem


def test_compactor_patch_legacy_album_and_tag_id_mapping(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    writer = SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000)
    writer.publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            media=[{"filePath": "ext://lib-1/2026/a.jpg", "mediaKey": "a" * 64, "syncTier": "PC_HIGH"}],
        ),
        task_id="base",
    )

    transport.write_bytes_atomic(
        f"{PATCHES_DIR_REL}/phone_legacy_ids.zip",
        _make_patch_zip(
            1000,
            {
                "custom_albums": [
                    {"albumId": 7, "albumUuid": "uuid-7", "name": "Trip", "isDeleted": False},
                ],
                "custom_album_media": [
                    {"albumId": 7, "filePath": "ext://lib-1/2026/a.jpg", "addedAtMs": 1000},
                ],
                "user_tags": [
                    {"tagId": 9, "tagUuid": "tag-uuid-9", "name": "Beach", "normalizedName": "beach", "isDeleted": False},
                ],
                "media_tag_refs": [
                    {"tagId": 9, "filePath": "ext://lib-1/2026/a.jpg", "createdAtMs": 1000},
                ],
            },
        ),
    )

    res = Compactor(transport, snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert res.payload.custom_album_media == [
        {"albumId": 7, "filePath": "ext://lib-1/2026/a.jpg", "addedAtMs": 1000, "albumUuid": "uuid-7"}
    ]
    assert res.payload.media_tag_refs == [
        {"tagId": 9, "filePath": "ext://lib-1/2026/a.jpg", "createdAtMs": 1000, "tagUuid": "tag-uuid-9"}
    ]


def test_compactor_post_face_merge_cluster_chain_resolution(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    writer = SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000)
    writer.publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            media=[{"filePath": "ext://lib-1/p1.jpg", "mediaKey": "1" * 64}],
            faces=[{"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "clu-src"}],
            face_cluster_meta=[
                {"clusterUuid": "clu-src", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "clu-mid", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "clu-tgt", "personName": None, "status": "ACTIVE"},
            ],
        ),
        task_id="base",
    )

    _write_deltas(
        transport,
        "phoneA",
        [
            DeltaOp("op1", "phoneA", 100, "FACE_MERGE", {"sourceClusterUuid": "clu-src", "targetClusterUuid": "clu-mid"}),
            DeltaOp("op2", "phoneA", 200, "FACE_MERGE", {"sourceClusterUuid": "clu-mid", "targetClusterUuid": "clu-tgt"}),
            DeltaOp("op3", "phoneA", 300, "PERSON_NAME_SET", {"clusterUuid": "clu-src", "personName": "Alice"}),
            DeltaOp("op4", "phoneA", 400, "PERSON_HIDE", {"clusterUuid": "clu-src", "hidden": True}),
            DeltaOp("op5", "phoneA", 500, "PERSON_TAG_ADD", {"clusterUuid": "clu-src", "tagName": "VIP"}),
            DeltaOp("op6", "phoneA", 600, "PERSON_TAG_REMOVE", {"clusterUuid": "clu-mid", "tagName": "VIP"}),
        ],
    )

    res = Compactor(transport, snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c1")
    meta_map = {m["clusterUuid"]: m for m in res.payload.face_cluster_meta}
    assert meta_map["clu-tgt"]["personName"] == "Alice"
    assert meta_map["clu-tgt"]["status"] == "HIDDEN"
    assert res.payload.faces[0]["clusterUuid"] == "clu-tgt"
    assert res.payload.faces[0]["personName"] == "Alice"
    tag_map = {(t["clusterUuid"], t["normalizedTag"]): t for t in res.payload.face_cluster_tags}
    assert tag_map[("clu-tgt", "vip")]["isDeleted"] is True


def test_compactor_cross_compaction_lww_clock_persistence(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            media=[{"filePath": "ext://lib-1/p1.jpg", "mediaKey": "1" * 64, "isFavorite": False}],
            face_cluster_meta=[
                {"clusterUuid": "clu-src", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "clu-tgt", "personName": None, "status": "ACTIVE"},
            ],
            custom_albums=[{"albumUuid": "alb-1", "name": "Trip", "isDeleted": False}],
        ),
        task_id="base",
    )

    # Compaction 1: newer ops at ts=5004..5007
    _write_deltas(
        transport,
        "phoneA",
        [
            DeltaOp("op-fav-new", "phoneA", 5004, "FAVORITE", {"filePath": "ext://lib-1/p1.jpg", "isFavorite": True}),
            DeltaOp("op-alb-del", "phoneA", 5005, "ALBUM_DELETE", {"albumUuid": "alb-1"}),
            DeltaOp("op-name-new", "phoneA", 5006, "PERSON_NAME_SET", {"clusterUuid": "clu-tgt", "personName": "Alice"}),
            DeltaOp("op-merge", "phoneA", 5007, "FACE_MERGE", {"sourceClusterUuid": "clu-src", "targetClusterUuid": "clu-tgt"}),
        ],
    )
    res1 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_005_000),
    ).compact_and_publish(task_id="c1")
    assert res1.payload.media[0]["isFavorite"] is True

    # Compaction 2: delayed older ops from another device at ts=100 must NOT overwrite ts=5004+ state
    _write_deltas(
        transport,
        "phoneB",
        [
            DeltaOp("op-fav-stale", "phoneB", 100, "FAVORITE", {"filePath": "ext://lib-1/p1.jpg", "isFavorite": False}),
            DeltaOp("op-alb-stale", "phoneB", 100, "ALBUM_UPSERT", {"albumUuid": "alb-1", "name": "Resurrected"}),
            DeltaOp("op-name-stale", "phoneB", 100, "PERSON_NAME_SET", {"clusterUuid": "clu-src", "personName": "StaleBob"}),
        ],
    )
    res2 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_010_000),
    ).compact_and_publish(task_id="c2")
    assert res2.payload.media[0]["isFavorite"] is True
    assert {a["albumUuid"]: a for a in res2.payload.custom_albums}["alb-1"]["isDeleted"] is True
    assert {m["clusterUuid"]: m for m in res2.payload.face_cluster_meta}["clu-tgt"]["personName"] == "Alice"

    # Compaction 3: genuinely newer op at ts=6000 DOES update state
    _write_deltas(
        transport,
        "phoneB",
        [
            DeltaOp("op-fav-stale", "phoneB", 100, "FAVORITE", {"filePath": "ext://lib-1/p1.jpg", "isFavorite": False}),
            DeltaOp("op-alb-stale", "phoneB", 100, "ALBUM_UPSERT", {"albumUuid": "alb-1", "name": "Resurrected"}),
            DeltaOp("op-name-stale", "phoneB", 100, "PERSON_NAME_SET", {"clusterUuid": "clu-src", "personName": "StaleBob"}),
            DeltaOp("op-fav-newer", "phoneB", 6000, "FAVORITE", {"filePath": "ext://lib-1/p1.jpg", "isFavorite": False}),
        ],
    )
    res3 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_015_000),
    ).compact_and_publish(task_id="c3")
    assert res3.payload.media[0]["isFavorite"] is False


def test_compactor_face_merge_adopted_name_blocks_older_person_name_set(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[
                {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
            ],
        ),
        task_id="base",
    )

    _write_deltas(
        transport,
        "phoneA",
        [
            DeltaOp("op1", "phoneA", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("op2", "phoneA", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res1 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_005_000),
    ).compact_and_publish(task_id="c1")
    meta1 = {m["clusterUuid"]: m for m in res1.payload.face_cluster_meta}
    assert meta1["c_tgt"]["personName"] == "Alice"
    assert meta1["c_tgt"]["personNameUpdatedAtMs"] == 100
    assert meta1["c_tgt"]["personNameUpdatedBy"] == "phoneA"

    # Delayed older pre-merge PERSON_NAME_SET(c_src, ts=50) in Compaction 2 must NOT overwrite adopted Alice (ts=100)
    _write_deltas(
        transport,
        "phoneB",
        [
            DeltaOp("op3_src", "phoneB", 50, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "OldStaleSrc"}),
        ],
    )
    res2 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_010_000),
    ).compact_and_publish(task_id="c2")
    meta2 = {m["clusterUuid"]: m for m in res2.payload.face_cluster_meta}
    assert meta2["c_tgt"]["personName"] == "Alice"

    # Delayed direct target edit PERSON_NAME_SET(c_tgt, ts=50) promotes c_tgt to direct ownership,
    # matching single-batch order (50->100->200) and iou_inheritance.py
    _write_deltas(
        transport,
        "phoneB",
        [
            DeltaOp("op3_src", "phoneB", 50, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "OldStaleSrc"}),
            DeltaOp("op3_tgt", "phoneB", 50, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "DirectTarget"}),
        ],
    )
    res_direct = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_012_000),
    ).compact_and_publish(task_id="c2b")
    meta_direct = {m["clusterUuid"]: m for m in res_direct.payload.face_cluster_meta}
    assert meta_direct["c_tgt"]["personName"] == "DirectTarget"

    # In-memory base_snapshot path preserves LWW clock via personNameUpdatedAtMs for direct target edits
    _write_deltas(
        transport,
        "phoneC",
        [
            DeltaOp("op4", "phoneC", 40, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "OldInMemory"}),
        ],
    )
    res_inmem = Compactor(transport).load_and_compact(base_snapshot=res_direct.payload)
    meta_inmem = {m["clusterUuid"]: m for m in res_inmem.payload.face_cluster_meta}
    assert meta_inmem["c_tgt"]["personName"] == "DirectTarget"

    # Genuinely newer PERSON_NAME_SET(c_tgt, ts=300) DOES update it
    _write_deltas(
        transport,
        "phoneB",
        [
            DeltaOp("op3_src", "phoneB", 50, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "OldStaleSrc"}),
            DeltaOp("op3_tgt", "phoneB", 50, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "DirectTarget"}),
            DeltaOp("op5", "phoneB", 300, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "NewAlice"}),
        ],
    )
    res3 = Compactor(
        transport,
        snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_015_000),
    ).compact_and_publish(task_id="c3")
    meta3 = {m["clusterUuid"]: m for m in res3.payload.face_cluster_meta}
    assert meta3["c_tgt"]["personName"] == "NewAlice"


def test_iou_inheritance_premerge_source_tag_remove_does_not_wipe_target_add() -> None:
    old_faces = [
        FaceBoxRecord(media_key="mk1", face_key="of1", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    new_faces = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    ops = [
        DeltaOp("o1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        DeltaOp("o2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        DeltaOp("o3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    _, out_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=ops)
    assert out_tags["nc1"] == {"VIP"}

    # Pre-existing source-only tag removed before merge stays removed, while target tag survives
    ops_with_old = [
        DeltaOp("o2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "Temp"}),
        DeltaOp("o3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    _, out_tags_2 = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {},
        {"c_src": {"Temp"}, "c_tgt": {"VIP"}},
        delta_overrides=ops_with_old,
    )
    assert out_tags_2["nc1"] == {"VIP"}


def test_iou_inheritance_multihop_mid_merge_edit_preserves_target() -> None:
    old_faces = [
        FaceBoxRecord(media_key="mk1", face_key="of1", cluster_uuid="c1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    new_faces = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    ops = [
        DeltaOp("o1", "d1", 100, "FACE_MERGE", {"sourceClusterUuid": "c1", "targetClusterUuid": "c2"}),
        DeltaOp("o2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c3", "personName": "TargetThree"}),
        DeltaOp("o3", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c1", "personName": "MidEdit"}),
        DeltaOp("o4", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c3", "tagName": "VIP"}),
        DeltaOp("o5", "d1", 150, "PERSON_TAG_REMOVE", {"clusterUuid": "c1", "tagName": "VIP"}),
        DeltaOp("o6", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c2", "targetClusterUuid": "c3"}),
    ]
    out_meta, out_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=ops)
    assert out_meta["nc1"].person_name == "TargetThree"
    assert out_tags["nc1"] == {"VIP"}

    # Genuine post-merge edit after c2->c3 (ts=250 > 200) DOES apply to c3
    ops_post = ops + [
        DeltaOp("o7", "d1", 250, "PERSON_NAME_SET", {"clusterUuid": "c1", "personName": "PostEdit"}),
    ]
    out_meta_post, _ = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=ops_post)
    assert out_meta_post["nc1"].person_name == "PostEdit"


def test_compactor_face_merge_skips_premerge_tag_tombstone_for_delayed_target_add(tmp_path: Path) -> None:
    def _active_tags(payload, cluster_uuid: str) -> list[str]:
        return sorted(
            str(r.get("tagName") or r.get("normalizedTag"))
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cluster_uuid and not r.get("isDeleted")
        )

    # Single-compaction baseline
    t_single = LocalFsTransport(tmp_path / "single")
    SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[
                {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
            ],
        ),
        task_id="base",
    )
    _write_deltas(
        t_single,
        "d1",
        [
            DeltaOp("op1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            DeltaOp("op2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_single = Compactor(t_single, snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert _active_tags(res_single.payload, "c_tgt") == ["VIP"]

    # Delayed two-compaction order: PERSON_TAG_REMOVE(c_src, 200) + FACE_MERGE(300), then delayed PERSON_TAG_ADD(c_tgt, 150)
    t_delayed = LocalFsTransport(tmp_path / "delayed")
    SnapshotWriter(t_delayed, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[
                {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
            ],
        ),
        task_id="base",
    )
    _write_deltas(
        t_delayed,
        "d1",
        [
            DeltaOp("op2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_d1 = Compactor(t_delayed, snapshot_writer=SnapshotWriter(t_delayed, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert _active_tags(res_d1.payload, "c_tgt") == []

    _write_deltas(
        t_delayed,
        "d2",
        [
            DeltaOp("op1", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        ],
    )
    res_d2 = Compactor(t_delayed, snapshot_writer=SnapshotWriter(t_delayed, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert _active_tags(res_d2.payload, "c_tgt") == ["VIP"]

    # Also verify pre-existing older tombstone on c_tgt (ts=100) is not overwritten by pre-merge c_src tombstone (ts=200)
    t_existing = LocalFsTransport(tmp_path / "existing_tomb")
    SnapshotWriter(t_existing, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[
                {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
            ],
        ),
        task_id="base",
    )
    _write_deltas(
        t_existing,
        "d1",
        [
            DeltaOp("op0", "d1", 100, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            DeltaOp("op2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    Compactor(t_existing, snapshot_writer=SnapshotWriter(t_existing, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    _write_deltas(
        t_existing,
        "d2",
        [
            DeltaOp("op1", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        ],
    )
    res_existing_2 = Compactor(t_existing, snapshot_writer=SnapshotWriter(t_existing, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert _active_tags(res_existing_2.payload, "c_tgt") == ["VIP"]


def test_iou_inheritance_person_hide_premerge_filtering_and_lww_across_face_merge() -> None:
    old_faces = [
        FaceBoxRecord(media_key="mk1", face_key="of1", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    new_faces = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    old_meta = {
        "c_src": ClusterMeta("c_src", None, "ACTIVE"),
        "c_tgt": ClusterMeta("c_tgt", "Alice", "ACTIVE"),
    }

    # 1. Pre-merge PERSON_HIDE on merged source must NOT hide target
    ops_premerge_src_hide = [
        DeltaOp("o1", "d1", 100, "PERSON_HIDE", {"clusterUuid": "c_src", "hidden": True}),
        DeltaOp("o2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    out_meta_1, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=ops_premerge_src_hide)
    assert out_meta_1["nc1"].status == "ACTIVE"
    assert out_meta_1["nc1"].person_name == "Alice"

    # 2. Target unhide (ts=150) + pre-merge source hide (ts=180) + merge (ts=200) -> ACTIVE
    ops_unhide_vs_premerge = [
        DeltaOp("o1", "d1", 150, "PERSON_HIDE", {"clusterUuid": "c_tgt", "hidden": False}),
        DeltaOp("o2", "d1", 180, "PERSON_HIDE", {"clusterUuid": "c_src", "hidden": True}),
        DeltaOp("o3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]
    out_meta_2, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=ops_unhide_vs_premerge)
    assert out_meta_2["nc1"].status == "ACTIVE"

    # 3. Post-merge source hide (ts=250 >= 200) beats older target unhide (ts=220) via LWW -> HIDDEN
    ops_postmerge_src_wins = [
        DeltaOp("o1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        DeltaOp("o2", "d1", 220, "PERSON_HIDE", {"clusterUuid": "c_tgt", "hidden": False}),
        DeltaOp("o3", "d1", 250, "PERSON_HIDE", {"clusterUuid": "c_src", "hidden": True}),
    ]
    out_meta_3, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=ops_postmerge_src_wins)
    assert out_meta_3["nc1"].status == "HIDDEN"

    # 4. Newer direct target unhide (ts=300) beats older post-merge source hide (ts=250) -> ACTIVE
    ops_tgt_wins = ops_postmerge_src_wins + [
        DeltaOp("o4", "d1", 300, "PERSON_HIDE", {"clusterUuid": "c_tgt", "hidden": False}),
    ]
    out_meta_4, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=ops_tgt_wins)
    assert out_meta_4["nc1"].status == "ACTIVE"

    # 5. Backward compatibility for manual FaceDeltaOverrides(hidden_clusters=...) without clocks:
    # direct target entry takes priority over merged source entry regardless of dict order
    manual_overrides = FaceDeltaOverrides(
        hidden_clusters={"c_src": True, "c_tgt": False},
        merged_clusters={"c_src": "c_tgt"},
    )
    out_meta_5, _ = inherit_cluster_annotations(old_faces, new_faces, old_meta, {}, delta_overrides=manual_overrides)
    assert out_meta_5["nc1"].status == "ACTIVE"


def test_compactor_delayed_premerge_source_tag_retraction_and_direct_target_protection(tmp_path: Path) -> None:
    def _active_tags(payload: SnapshotPayload, cluster_uuid: str) -> list[str]:
        return sorted(
            str(r.get("tagName") or r.get("normalizedTag"))
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cluster_uuid and not r.get("isDeleted")
        )

    def _init_lib(root: Path) -> LocalFsTransport:
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                face_cluster_meta=[
                    {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_mid", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
                ],
            ),
            task_id="base",
        )
        return t

    # 1. Single-compaction baseline vs two-batch delayed PERSON_TAG_REMOVE(c_src, 200)
    t_single = _init_lib(tmp_path / "single")
    _write_deltas(
        t_single,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op2", "d1", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_single = Compactor(t_single, snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert _active_tags(res_single.payload, "c_tgt") == []

    t_two = _init_lib(tmp_path / "two_batch")
    _write_deltas(
        t_two,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_b1 = Compactor(t_two, snapshot_writer=SnapshotWriter(t_two, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert _active_tags(res_b1.payload, "c_tgt") == ["VIP"]

    _write_deltas(
        t_two,
        "d2",
        [
            DeltaOp("op2", "d2", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
    )
    res_b2 = Compactor(t_two, snapshot_writer=SnapshotWriter(t_two, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert _active_tags(res_b2.payload, "c_tgt") == []

    # 2. Mirror protection: delayed ADD(c_tgt, 150) + delayed REMOVE(c_src, 200) -> c_tgt owns VIP directly
    t_protect = _init_lib(tmp_path / "protect_delayed_add")
    _write_deltas(
        t_protect,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    Compactor(t_protect, snapshot_writer=SnapshotWriter(t_protect, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    _write_deltas(
        t_protect,
        "d2",
        [
            DeltaOp("op_tgt", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            DeltaOp("op2", "d2", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
    )
    res_prot = Compactor(t_protect, snapshot_writer=SnapshotWriter(t_protect, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert _active_tags(res_prot.payload, "c_tgt") == ["VIP"]

    # 3. Multi-hop chain c_src -> c_mid (200) -> c_tgt (300) + run_scan_command -> delayed REMOVE(c_src, 150)
    from localalbum_scanner.cli import run_scan_command

    scan_root = tmp_path / "scan_multihop_tag"
    scan_root.mkdir()
    t_multi = _init_lib(scan_root)
    _write_deltas(
        t_multi,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("op2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_m1 = Compactor(t_multi, snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert _active_tags(res_m1.payload, "c_tgt") == ["VIP"]

    run_scan_command(scan_root, mode="incremental", base_tmp=tmp_path)

    _write_deltas(
        t_multi,
        "d2",
        [
            DeltaOp("op4", "d2", 150, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
    )
    res_m2 = Compactor(t_multi, snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert _active_tags(res_m2.payload, "c_tgt") == []


def test_compactor_delayed_premerge_source_name_clear_and_direct_target_protection(tmp_path: Path) -> None:
    def _init_lib(root: Path) -> LocalFsTransport:
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[{"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "c_src", "personName": None}],
                face_cluster_meta=[
                    {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_mid", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
                ],
            ),
            task_id="base",
        )
        return t

    # 1. Single-compaction baseline vs two-batch delayed PERSON_NAME_SET(c_src, None, 200)
    t_single = _init_lib(tmp_path / "single")
    _write_deltas(
        t_single,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("op2", "d1", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_single = Compactor(t_single, snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert {m["clusterUuid"]: m for m in res_single.payload.face_cluster_meta}["c_tgt"]["personName"] is None

    t_two = _init_lib(tmp_path / "two_batch")
    _write_deltas(
        t_two,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_b1 = Compactor(t_two, snapshot_writer=SnapshotWriter(t_two, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert {m["clusterUuid"]: m for m in res_b1.payload.face_cluster_meta}["c_tgt"]["personName"] == "Alice"
    assert res_b1.payload.faces[0]["personName"] == "Alice"

    _write_deltas(
        t_two,
        "d2",
        [
            DeltaOp("op2", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        ],
    )
    res_b2 = Compactor(t_two, snapshot_writer=SnapshotWriter(t_two, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert {m["clusterUuid"]: m for m in res_b2.payload.face_cluster_meta}["c_tgt"]["personName"] is None
    assert res_b2.payload.faces[0]["personName"] is None

    # 2. Direct target protection: SET(c_tgt, "AliceDirect", 150) prevents SET(c_src, None, 200) from clearing it
    t_protect = _init_lib(tmp_path / "protect_direct_name")
    _write_deltas(
        t_protect,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    Compactor(t_protect, snapshot_writer=SnapshotWriter(t_protect, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    _write_deltas(
        t_protect,
        "d2",
        [
            DeltaOp("op_tgt", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "AliceDirect"}),
            DeltaOp("op2", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        ],
    )
    res_prot = Compactor(t_protect, snapshot_writer=SnapshotWriter(t_protect, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert {m["clusterUuid"]: m for m in res_prot.payload.face_cluster_meta}["c_tgt"]["personName"] == "AliceDirect"
    assert res_prot.payload.faces[0]["personName"] == "AliceDirect"

    # 3. Multi-hop chain c_src -> c_mid (200) -> c_tgt (300) + run_scan_command -> delayed SET(c_src, None, 150)
    from localalbum_scanner.cli import run_scan_command

    scan_root = tmp_path / "scan_multihop_name"
    scan_root.mkdir()
    t_multi = _init_lib(scan_root)
    _write_deltas(
        t_multi,
        "d1",
        [
            DeltaOp("op1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("op2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
            DeltaOp("op3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_m1 = Compactor(t_multi, snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert {m["clusterUuid"]: m for m in res_m1.payload.face_cluster_meta}["c_tgt"]["personName"] == "Alice"

    run_scan_command(scan_root, mode="incremental", base_tmp=tmp_path)

    _write_deltas(
        t_multi,
        "d2",
        [
            DeltaOp("op4", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        ],
    )
    res_m2 = Compactor(t_multi, snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="c2")
    assert {m["clusterUuid"]: m for m in res_m2.payload.face_cluster_meta}["c_tgt"]["personName"] is None
    assert res_m2.payload.faces[0]["personName"] is None


def test_iou_inheritance_face_merge_hidden_source_into_absent_target_stays_active(tmp_path: Path) -> None:
    old_faces = [
        FaceBoxRecord(media_key="mk1", face_key="of1", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    new_faces = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    ops = [
        DeltaOp("o1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
    ]

    # 1. HIDDEN named source merged into target absent from old_cluster_meta -> status="ACTIVE", matching Compactor
    out_meta, _ = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {"c_src": ClusterMeta("c_src", "Alice", "HIDDEN")},
        {},
        delta_overrides=ops,
    )
    assert out_meta["nc1"].person_name == "Alice"
    assert out_meta["nc1"].status == "ACTIVE"

    # Parity check against Compactor
    transport = LocalFsTransport(tmp_path)
    SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[{"clusterUuid": "c_src", "personName": "Alice", "status": "HIDDEN"}],
        ),
        task_id="base",
    )
    _write_deltas(transport, "d1", ops)
    res_comp = Compactor(transport, snapshot_writer=SnapshotWriter(transport, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    comp_tgt = {m["clusterUuid"]: m for m in res_comp.payload.face_cluster_meta}["c_tgt"]
    assert comp_tgt["status"] == "ACTIVE"
    assert comp_tgt["status"] == out_meta["nc1"].status

    # 2. HIDDEN unnamed source merged into absent target -> not annotated, nothing inherited
    out_meta_unnamed, _ = inherit_cluster_annotations(
        old_faces,
        new_faces,
        {"c_src": ClusterMeta("c_src", None, "HIDDEN")},
        {},
        delta_overrides=ops,
    )
    assert "nc1" not in out_meta_unnamed


def test_compactor_delayed_premerge_source_rename_direct_target_promotion_and_multisource_fallback(
    tmp_path: Path,
) -> None:
    from localalbum_scanner.cli import run_scan_command

    def _active_tags(payload: SnapshotPayload, cu: str) -> list[str]:
        return sorted(
            str(r.get("tagName") or r.get("normalizedTag"))
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        )

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "c_src", "personName": None},
                    {"filePath": "ext://lib-1/p2.jpg", "faceKey": "f2", "clusterUuid": "c_tgt", "personName": None},
                ],
                face_cluster_meta=[
                    {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_mid", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_src2", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_converges(
        case_name: str,
        b1_ops: list[DeltaOp],
        b2_ops: list[DeltaOp],
        *,
        expected_name: str | None,
        expected_tags: list[str],
        with_scan: bool = False,
    ) -> None:
        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", b1_ops + b2_ops)
        res_s = Compactor(t_single, snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="s1")

        two_root = tmp_path / case_name / "two"
        t_two = _init_lib(two_root)
        _write_deltas(t_two, "d1", b1_ops)
        Compactor(t_two, snapshot_writer=SnapshotWriter(t_two, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="t1")
        if with_scan:
            run_scan_command(two_root, mode="incremental", base_tmp=tmp_path)
        _write_deltas(t_two, "d2", b2_ops)
        res_t = Compactor(t_two, snapshot_writer=SnapshotWriter(t_two, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="t2")

        old_faces = [
            FaceBoxRecord(media_key="mk1", face_key="f1", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            FaceBoxRecord(media_key="mk2", face_key="f2", cluster_uuid="c_tgt", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        new_faces = [
            FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=b1_ops + b2_ops)
        iou_name = iou_meta["nc1"].person_name if "nc1" in iou_meta else None
        iou_tag_list = sorted(iou_tags.get("nc1", set()))

        s_name = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}["c_tgt"]["personName"]
        t_name = {m["clusterUuid"]: m for m in res_t.payload.face_cluster_meta}["c_tgt"]["personName"]
        assert s_name == t_name == iou_name == expected_name
        assert [f.get("personName") for f in res_s.payload.faces] == [expected_name, expected_name]
        assert [f.get("personName") for f in res_t.payload.faces] == [expected_name, expected_name]
        assert _active_tags(res_s.payload, "c_tgt") == _active_tags(res_t.payload, "c_tgt") == iou_tag_list == expected_tags

    # Probe A / S1: delayed pre-merge source rename updates adopted name (persisted across run_scan_command)
    _assert_converges(
        "probe_a_s1",
        [
            DeltaOp("a1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("a2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("a3", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Bob"}),
        ],
        expected_name="Bob",
        expected_tags=[],
        with_scan=True,
    )

    # Probe B / S2: delayed pre-merge clear followed by newer pre-merge rename re-adopts Bob
    _assert_converges(
        "probe_b_s2",
        [
            DeltaOp("b1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("b2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("b3", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            DeltaOp("b4", "d2", 250, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Bob"}),
        ],
        expected_name="Bob",
        expected_tags=[],
    )

    # Probe C: direct target clear blocks delayed pre-merge source rename
    _assert_converges(
        "probe_c",
        [
            DeltaOp("c1", "d1", 50, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "Direct"}),
            DeltaOp("c2", "d1", 80, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": None}),
            DeltaOp("c3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("c4", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Bob"}),
        ],
        expected_name=None,
        expected_tags=[],
    )

    # Probe E: older delayed pre-merge clear does not retract newer adopted name
    _assert_converges(
        "probe_e",
        [
            DeltaOp("e1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("e2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("e3", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        ],
        expected_name="Alice",
        expected_tags=[],
    )

    # S3: delayed direct target tag add promotes target ownership and blocks pre-merge source remove
    _assert_converges(
        "s3_tags",
        [
            DeltaOp("s3_1", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("s3_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("s3_3", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            DeltaOp("s3_4", "d2", 250, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )

    # S4 & S5: delayed direct target name set promotes target ownership even when ts_tgt < ts_src < ts_merge
    _assert_converges(
        "s4_name",
        [
            DeltaOp("s4_1", "d1", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("s4_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("s4_3", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "AliceDirect"}),
            DeltaOp("s4_4", "d2", 250, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        ],
        expected_name="AliceDirect",
        expected_tags=[],
    )
    _assert_converges(
        "s5_name",
        [
            DeltaOp("s5_1", "d1", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("s5_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("s5_3", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": "AliceDirect"}),
        ],
        expected_name="AliceDirect",
        expected_tags=[],
    )

    # P1: delayed direct target clear promotes target ownership and clears adopted name
    _assert_converges(
        "p1_clear",
        [
            DeltaOp("p1_1", "d1", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("p1_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("p1_3", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_tgt", "personName": None}),
        ],
        expected_name=None,
        expected_tags=[],
    )

    # Probe D: multi-source tag fallback preserves VIP when one source retracts, removes when both retract
    _assert_converges(
        "probe_d_keep",
        [
            DeltaOp("d_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("d_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
            DeltaOp("d_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            DeltaOp("d_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("d_5", "d2", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src2", "tagName": "VIP"}),
        ],
        expected_name=None,
        expected_tags=["VIP"],
        with_scan=True,
    )
    _assert_converges(
        "probe_d_both_remove",
        [
            DeltaOp("db_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("db_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
            DeltaOp("db_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            DeltaOp("db_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("db_5", "d2", 200, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src2", "tagName": "VIP"}),
            DeltaOp("db_6", "d2", 210, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
        expected_name=None,
        expected_tags=[],
    )

    # S8: multi-source + multi-hop name retraction falls back to c_src2 without ghosting from c_mid
    _assert_converges(
        "s8_multihop_fallback",
        [
            DeltaOp("s8_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("s8_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
            DeltaOp("s8_3", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
            DeltaOp("s8_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            DeltaOp("s8_5", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
        ],
        [
            DeltaOp("s8_6", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        ],
        expected_name="Bob",
        expected_tags=[],
        with_scan=True,
    )


def test_compactor_delayed_tag_remove_e1_e15_and_multihop_name_order_e2_e3_e19(
    tmp_path: Path,
) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.compactor import LWW_CLOCKS_FILENAME

    def _active_tags(payload: SnapshotPayload, cu: str) -> list[str]:
        return sorted(
            str(r.get("tagName") or r.get("normalizedTag"))
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        )

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "c_src", "personName": None},
                    {"filePath": "ext://lib-1/p2.jpg", "faceKey": "f2", "clusterUuid": "c_tgt", "personName": None},
                ],
                face_cluster_meta=[
                    {"clusterUuid": "c_src", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_mid", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_src2", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_src3", "personName": None, "status": "ACTIVE"},
                    {"clusterUuid": "c_tgt", "personName": None, "status": "ACTIVE"},
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_batches(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        expected_name: str | None,
        expected_tags: list[str],
        check_iou: bool = True,
    ) -> None:
        all_ops = [op for batch in batches for op in batch]
        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_001_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_name = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}["c_tgt"]["personName"]
        m_name = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}["c_tgt"]["personName"]
        assert s_name == m_name == expected_name
        assert [f.get("personName") for f in res_s.payload.faces] == [expected_name, expected_name]
        assert [f.get("personName") for f in res_m.payload.faces] == [expected_name, expected_name]
        assert _active_tags(res_s.payload, "c_tgt") == _active_tags(res_m.payload, "c_tgt") == expected_tags

        if check_iou:
            old_faces = [
                FaceBoxRecord(media_key="mk1", face_key="f1", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
                FaceBoxRecord(media_key="mk2", face_key="f2", cluster_uuid="c_tgt", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            ]
            new_faces = [
                FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            ]
            iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
            iou_name = iou_meta["nc1"].person_name if "nc1" in iou_meta else None
            assert iou_name == expected_name
            assert sorted(iou_tags.get("nc1", set())) == expected_tags

    # E1: delayed direct REMOVE(c_tgt, 150) under newer adopted ADD(c_src, 200) + MERGE(300)
    _assert_batches(
        "e1_delayed_tgt_tag_remove",
        [
            [
                DeltaOp("e1_1", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("e1_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e1_3", "d2", 150, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )

    # E15: ADD(c_tgt, 150) + ADD(c_src, 200) + MERGE(300) then delayed REMOVE(c_tgt, 180) keeps VIP,
    # and follow-up REMOVE(c_src, 250) removes VIP cleanly
    _assert_batches(
        "e15_direct_and_src_tag_then_tgt_remove",
        [
            [
                DeltaOp("e15_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
                DeltaOp("e15_2", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("e15_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e15_4", "d2", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_batches(
        "e15_followup_remove_src",
        [
            [
                DeltaOp("e15f_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
                DeltaOp("e15f_2", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("e15f_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e15f_4", "d2", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
            ],
            [
                DeltaOp("e15f_5", "d3", 250, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )

    # E3: multi-source S8 fallback to c_src2(120, merged 350) followed by SET(c_src, Charlie, 250)
    # on earlier-merged c_src(merged 300) supersedes Bob, while later-merged c_src2 does not override c_src
    _assert_batches(
        "e3_earlier_source_supersedes_fallback",
        [
            [
                DeltaOp("e3_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e3_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("e3_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("e3_4", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e3_5", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("e3_6", "d2", 250, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Charlie"}),
            ],
        ],
        expected_name="Charlie",
        expected_tags=[],
    )
    _assert_batches(
        "e3_mirror_later_src2_blocked",
        [
            [
                DeltaOp("e3m_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e3m_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("e3m_3", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e3m_4", "d2", 260, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob2"}),
            ],
        ],
        expected_name="Alice",
        expected_tags=[],
        check_iou=False,
    )

    # E19: multi-hop S8 fallback uses chain max merge clock (_resolve_cluster_merge_clock)
    _assert_batches(
        "e19_multihop_fallback_merge_clock_order",
        [
            [
                DeltaOp("e19_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e19_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("e19_3", "d1", 140, "PERSON_NAME_SET", {"clusterUuid": "c_src3", "personName": "Carol"}),
                DeltaOp("e19_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("e19_5", "d1", 320, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("e19_6", "d1", 330, "FACE_MERGE", {"sourceClusterUuid": "c_src3", "targetClusterUuid": "c_tgt"}),
                DeltaOp("e19_7", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e19_8", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            ],
        ],
        expected_name="Carol",
        expected_tags=[],
    )

    # E2: multi-hop c_src -> c_mid -> c_tgt with delayed direct SET(c_mid, "MidDirect", 50)
    _assert_batches(
        "e2_multihop_intermediate_direct_name",
        [
            [
                DeltaOp("e2_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e2_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("e2_3", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e2_4", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
            ],
            [
                DeltaOp("e2_5", "d3", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "AliceNew"}),
            ],
        ],
        expected_name="MidDirect",
        expected_tags=[],
        check_iou=False,
    )

    # Legacy lww_clocks.json (missing directTagActive field) compatibility
    t_legacy = _init_lib(tmp_path / "legacy_lww_compat")
    _write_deltas(
        t_legacy,
        "d1",
        [
            DeltaOp("lg_1", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("lg_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_lg1 = Compactor(
        t_legacy,
        snapshot_writer=SnapshotWriter(t_legacy, now_ms_fn=lambda: 1_700_000_001_000),
    ).compact_and_publish(task_id="lg1")
    lww_rel = f"{res_lg1.manifest.snapshotDir}/{LWW_CLOCKS_FILENAME}"
    lww_data = json.loads(t_legacy.read_bytes(lww_rel).decode("utf-8"))
    lww_data.pop("directTagActive", None)
    t_legacy.write_bytes_atomic(lww_rel, json.dumps(lww_data).encode("utf-8"))
    _write_deltas(
        t_legacy,
        "d2",
        [
            DeltaOp("lg_3", "d2", 150, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        ],
    )
    res_lg2 = Compactor(
        t_legacy,
        snapshot_writer=SnapshotWriter(t_legacy, now_ms_fn=lambda: 1_700_000_002_000),
    ).compact_and_publish(task_id="lg2")
    assert _active_tags(res_lg2.payload, "c_tgt") == ["VIP"]


def test_compactor_and_iou_multihop_direct_clear_shadowing_and_tag_lww(
    tmp_path: Path,
) -> None:
    from localalbum_scanner.cli import run_scan_command

    def _active_tags(payload: SnapshotPayload, cu: str) -> list[str]:
        return sorted(
            str(r.get("tagName") or r.get("normalizedTag"))
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        )

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "c_src0", "personName": None},
                    {"filePath": "ext://lib-1/p2.jpg", "faceKey": "f2", "clusterUuid": "c_src", "personName": None},
                    {"filePath": "ext://lib-1/p3.jpg", "faceKey": "f3", "clusterUuid": "c_tgt", "personName": None},
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ("c_src0", "c_src", "c_mid", "c_src2", "c_tgt")
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_converges(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        expected_name: str | None,
        expected_tags: list[str],
        check_iou: bool = False,
    ) -> None:
        all_ops = [op for batch in batches for op in batch]
        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_name = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}["c_tgt"]["personName"]
        m_name = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}["c_tgt"]["personName"]
        assert s_name == m_name == expected_name
        assert [f.get("personName") for f in res_s.payload.faces if f.get("clusterUuid") == "c_tgt"] == [
            f.get("personName") for f in res_m.payload.faces if f.get("clusterUuid") == "c_tgt"
        ]
        assert all(f.get("personName") == expected_name for f in res_m.payload.faces if f.get("clusterUuid") == "c_tgt")
        assert _active_tags(res_s.payload, "c_tgt") == _active_tags(res_m.payload, "c_tgt") == expected_tags

        if check_iou:
            old_faces = [
                FaceBoxRecord(media_key="mk1", face_key="f1", cluster_uuid="c_src0", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
                FaceBoxRecord(media_key="mk2", face_key="f2", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
                FaceBoxRecord(media_key="mk3", face_key="f3", cluster_uuid="c_tgt", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            ]
            new_faces = [
                FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
                FaceBoxRecord(media_key="mk2", face_key="nf2", cluster_uuid="nc2", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
                FaceBoxRecord(media_key="mk3", face_key="nf3", cluster_uuid="nc3", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            ]
            iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
            iou_name = iou_meta["nc3"].person_name if "nc3" in iou_meta else None
            assert iou_name == expected_name
            assert sorted(iou_tags.get("nc3", set())) == expected_tags

    # E2_mid_direct_then_mid_clear (same-batch, next-batch, and with c_src2 fallback)
    _assert_converges(
        "e2_mid_direct_then_mid_clear_same_batch",
        [
            [
                DeltaOp("e2s_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e2s_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("e2s_3", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e2s_4", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
                DeltaOp("e2s_5", "d2", 80, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "e2_mid_direct_then_mid_clear_next_batch",
        [
            [
                DeltaOp("e2n_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e2n_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("e2n_3", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e2n_4", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
            ],
            [
                DeltaOp("e2n_5", "d3", 80, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "e2_mid_direct_then_mid_clear_with_src2",
        [
            [
                DeltaOp("e2b_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e2b_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("e2b_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("e2b_4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("e2b_5", "d1", 450, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e2b_6", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
            ],
            [
                DeltaOp("e2b_7", "d3", 80, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
        ],
        expected_name="Bob",
        expected_tags=[],
        check_iou=True,
    )

    # E2_mid_set50_src200_then_mid_clear80 & E2_mid_clear80_then_src_rename200 (H1/H19/H22)
    _assert_converges(
        "e2_mid_set50_src200_then_mid_clear80",
        [
            [
                DeltaOp("h19a_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h19a_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("h19a_3", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h19a_4", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
            ],
            [
                DeltaOp("h19a_5", "d3", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "AliceNew"}),
            ],
            [
                DeltaOp("h19a_6", "d4", 80, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "e2_mid_clear80_then_src_rename200_with_src2",
        [
            [
                DeltaOp("e2c_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("e2c_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("e2c_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("e2c_4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("e2c_5", "d1", 450, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("e2c_6", "d2", 80, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
            [
                DeltaOp("e2c_7", "d3", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "AliceNew"}),
            ],
        ],
        expected_name="Bob",
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "h1_h19_h22_mid_clear_then_src_rename",
        [
            [
                DeltaOp("h1_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h1_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("h1_3", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h1_4", "d2", 50, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
                DeltaOp("h1_5", "d2", 80, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
                DeltaOp("h1_6", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "AliceNew"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
        check_iou=True,
    )

    # S8_src0_into_src_then_src_clear_with_src2 & Adv_E2_3hop_src_direct_then_src_clear
    _assert_converges(
        "s8_src0_into_src_then_src_clear_with_src2",
        [
            [
                DeltaOp("s8x_1", "d1", 90, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("s8x_2", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("s8x_3", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("s8x_4", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("s8x_5", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("s8x_6", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("s8x_7", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            ],
        ],
        expected_name="Bob",
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "adv_e2_3hop_src_direct_then_src_clear",
        [
            [
                DeltaOp("a3_1", "d1", 90, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("a3_2", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("a3_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("a3_4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("a3_5", "d2", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "SrcDirect"}),
            ],
            [
                DeltaOp("a3_6", "d3", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )

    # P4_multihop_tag_src_mid_add_rm & Adv_multihop_tag_src0_then_src_remove (plus sibling c_src2 preservation)
    _assert_converges(
        "p4_multihop_tag_src_mid_add_rm",
        [
            [
                DeltaOp("p4_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("p4_2", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("p4_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("p4_4", "d2", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "adv_multihop_tag_src0_then_src_remove",
        [
            [
                DeltaOp("amt_1", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("amt_2", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("amt_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("amt_4", "d2", 260, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
        check_iou=True,
    )
    _assert_converges(
        "p4_multihop_tag_with_sibling_src2",
        [
            [
                DeltaOp("p4s_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("p4s_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("p4s_3", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_mid"}),
                DeltaOp("p4s_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("p4s_5", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("p4s_6", "d2", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
        check_iou=True,
    )


def test_compactor_and_iou_multihop_convergence_bugs_1_to_4(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command

    def _active_tags(payload: SnapshotPayload, cu: str) -> list[str]:
        return sorted(
            str(r.get("tagName") or r.get("normalizedTag"))
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        )

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "c_src0", "personName": None},
                    {"filePath": "ext://lib-1/p2.jpg", "faceKey": "f2", "clusterUuid": "c_src", "personName": None},
                    {"filePath": "ext://lib-1/p3.jpg", "faceKey": "f3", "clusterUuid": "c_tgt", "personName": None},
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ("c_src0", "c_src", "c_mid", "c_src2", "c_src3", "c_tgt")
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_all_converge(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        expected_name: str | None,
        expected_tags: list[str],
    ) -> None:
        all_ops = [op for batch in batches for op in batch]

        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_name = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}["c_tgt"]["personName"]
        m_name = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}["c_tgt"]["personName"]
        assert s_name == m_name == expected_name, f"{case_name}: single={s_name!r}, multi={m_name!r}"
        assert all(f.get("personName") == expected_name for f in res_s.payload.faces if f.get("clusterUuid") == "c_tgt")
        assert all(f.get("personName") == expected_name for f in res_m.payload.faces if f.get("clusterUuid") == "c_tgt")
        s_tags = _active_tags(res_s.payload, "c_tgt")
        m_tags = _active_tags(res_m.payload, "c_tgt")
        assert s_tags == m_tags == expected_tags, f"{case_name}: single_tags={s_tags!r}, multi_tags={m_tags!r}"

        old_faces = [
            FaceBoxRecord(media_key="mk1", face_key="f1", cluster_uuid="c_src0", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            FaceBoxRecord(media_key="mk2", face_key="f2", cluster_uuid="c_src", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            FaceBoxRecord(media_key="mk3", face_key="f3", cluster_uuid="c_tgt", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        new_faces = [
            FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc1", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            FaceBoxRecord(media_key="mk2", face_key="nf2", cluster_uuid="nc2", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
            FaceBoxRecord(media_key="mk3", face_key="nf3", cluster_uuid="nc3", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
        iou_name = iou_meta["nc3"].person_name if "nc3" in iou_meta else None
        iou_tag_list = sorted(iou_tags.get("nc3", set()))
        assert iou_name == expected_name, f"{case_name}: iou_name={iou_name!r}"
        assert iou_tag_list == expected_tags, f"{case_name}: iou_tags={iou_tag_list!r}"

    # --- Bug 1: Delayed pre-merge PERSON_TAG_ADD vs newer intermediate hop PERSON_TAG_REMOVE ---
    _assert_all_converge(
        "Adv_Tag_mid_rm180_then_delayed_src_add150",
        [
            [
                DeltaOp("b1_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("b1_2", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("b1_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b1_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b1_5", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Tag_mid_rm180_no_prior_then_src_add150",
        [
            [
                DeltaOp("b1n_1", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("b1n_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b1n_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b1n_4", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Tag_src200_merge_src_rm220_then_src0_add210",
        [
            [
                DeltaOp("b1s_1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("b1s_2", "d1", 220, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("b1s_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b1s_4", "d2", 210, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Tag_src250_merge_src_rm220_then_src0_add210",
        [
            [
                DeltaOp("b1s2_1", "d1", 220, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("b1s2_2", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("b1s2_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b1s2_4", "d2", 210, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Tag_mid_rm180_src_add150_sibling_src2_rm190",
        [
            [
                DeltaOp("b1sib_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("b1sib_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("b1sib_3", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("b1sib_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b1sib_5", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("b1sib_6", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b1sib_7", "d2", 190, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src2", "tagName": "VIP"}),
            ],
            [
                DeltaOp("b1sib_8", "d3", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Tag_multihop_src0_post1hop_add170_killed_by_mid_rm180",
        [
            [
                DeltaOp("r8a_1", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("r8a_2", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("r8a_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r8a_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r8a_5", "d2", 170, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Tag_multihop_src_add160_killed_by_mid_rm220",
        [
            [
                DeltaOp("r8b_1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r8b_2", "d1", 220, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("r8b_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r8b_4", "d2", 160, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Tag_multihop_mid_rm_batch1_src_add_batch2",
        [
            [
                DeltaOp("r8c_1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r8c_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("r8c_3", "d1", 250, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            ],
            [
                DeltaOp("r8c_4", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Tag_multihop_mid_rm180_then_src_add190_premerge_wins",
        [
            [
                DeltaOp("r8p_1", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("r8p_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r8p_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r8p_4", "d2", 190, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Adv_Tag_c_src_readd_220_after_c_mid_rm180_post_first_hop",
        [
            [
                DeltaOp("r8p2_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("r8p2_2", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("r8p2_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r8p2_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r8p2_5", "d2", 220, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )

    # --- Bug 2: Shared downstream merge path tie-breaking ---
    _assert_all_converge(
        "Adv_Name_shared_mid_earlier_merge_supersedes_400_tie",
        [
            [
                DeltaOp("b2a_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("b2a_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("b2a_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2a_4", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2a_5", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b2a_6", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("b2a_7", "d2", 220, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "AliceNew"}),
            ],
        ],
        expected_name="AliceNew",
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Name_shared_mid_earlier_merge_supersedes_400_tie_3batch",
        [
            [
                DeltaOp("b2a3_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("b2a3_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("b2a3_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2a3_4", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2a3_5", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b2a3_6", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            ],
            [
                DeltaOp("b2a3_7", "d3", 220, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "AliceNew"}),
            ],
        ],
        expected_name="AliceNew",
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Name_shared_mid_fallback_350_vs_300_flattened_to_400",
        [
            [
                DeltaOp("b2b_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("b2b_2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("b2b_3", "d1", 140, "PERSON_NAME_SET", {"clusterUuid": "c_src3", "personName": "Carol"}),
                DeltaOp("b2b_4", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2b_5", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2b_6", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src3", "targetClusterUuid": "c_mid"}),
                DeltaOp("b2b_7", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("b2b_8", "d2", 200, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
            ],
        ],
        expected_name="Carol",
        expected_tags=[],
    )

    # --- Bug 3: iou_inheritance multi-hop PERSON_NAME_SET pre-merge & post-first-hop clears ---
    _assert_all_converge(
        "Adv_IoU_Name_src100_mid_clear150",
        [
            [
                DeltaOp("b3a_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("b3a_2", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
                DeltaOp("b3a_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b3a_4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_IoU_Name_post_first_hop_clear_250_over_mid_220",
        [
            [
                DeltaOp("b3b_1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b3b_2", "d1", 220, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "MidDirect"}),
                DeltaOp("b3b_3", "d1", 250, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("b3b_4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_IoU_Name_mid_clear150_src130_vs_src2_120",
        [
            [
                DeltaOp("b3c_1", "d1", 130, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("b3c_2", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
                DeltaOp("b3c_3", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("b3c_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("b3c_5", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("b3c_6", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_name="Bob",
        expected_tags=[],
    )

    # --- Bug 4: Late child merge after parent merge + cross-hop equal (ts, dev) tag tie-break ---
    _assert_all_converge(
        "Adv_Tag_late_merge_src0_450_after_src_400_tgt_rm410_src0_add420",
        [
            [
                DeltaOp("b4a_1", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("b4a_2", "d1", 410, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
                DeltaOp("b4a_3", "d1", 420, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("b4a_4", "d1", 450, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Adv_Tag_late_merge_src0_450_multibatch",
        [
            [
                DeltaOp("b4am_1", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("b4am_2", "d1", 410, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
                DeltaOp("b4am_3", "d1", 450, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("b4am_4", "d2", 420, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Adv_Tag_equal_ts_device_tiebreak_across_hops_add_first",
        [
            [
                DeltaOp("op1_add", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("op2_merge", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("op3_merge", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("op4_rm", "d1", 100, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_all_converge(
        "Adv_Tag_equal_ts_device_tiebreak_across_hops_rm_first",
        [
            [
                DeltaOp("op1_rm", "d1", 100, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("op2_merge", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("op3_merge", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("op4_add", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )

    # --- Iteration 10: Late child merge into already-merged parent & casing convergence ---
    _assert_all_converge(
        "A_late_child_merge_name",
        [
            [
                DeltaOp("lc_a2", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("lc_a3", "d1", 140, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("lc_a4", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("lc_a5", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("lc_a6", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name="Bob",
        expected_tags=[],
    )
    _assert_all_converge(
        "B_late_child_merge_name_delayed",
        [
            [
                DeltaOp("lc_b1", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("lc_b2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("lc_b3", "d1", 350, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("lc_b4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("lc_b5", "d2", 140, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
            ],
        ],
        expected_name="Bob",
        expected_tags=[],
    )
    _assert_all_converge(
        "Late_child_name_after_parent_clear",
        [
            [
                DeltaOp("lc_c1", "d1", 90, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("lc_c2", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("lc_c3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("lc_c4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name="Zero",
        expected_tags=[],
    )
    _assert_all_converge(
        "Late_child_tag_after_parent_rm",
        [
            [
                DeltaOp("lc_t1", "d1", 250, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("lc_t2", "d1", 300, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("lc_t3", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("lc_t4", "d1", 450, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Adv_Corner_Tag_Casing_same_norm_tgt100_src150",
        [
            [
                DeltaOp("tc_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
                DeltaOp("tc_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("tc_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Adv_Corner_Tag_Casing_same_norm_tgt100_src150_delayed",
        [
            [
                DeltaOp("tcd_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
                DeltaOp("tcd_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("tcd_3", "d2", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Tag_equal_ts_diff_casing_across_hops",
        [
            [
                DeltaOp("teq_1", "d1", 180, "PERSON_TAG_ADD", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("teq_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("teq_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("teq_4", "d1", 180, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )
    _assert_all_converge(
        "Tag_equal_ts_diff_casing_across_hops_reverse_batch",
        [
            [
                DeltaOp("teqr_1", "d1", 180, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("teqr_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("teqr_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("teqr_4", "d1", 180, "PERSON_TAG_ADD", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=["VIP"],
    )


def test_compactor_and_iou_iteration10_remediation_regressions(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.compactor import LWW_CLOCKS_FILENAME

    def _active_tag_rows(payload: SnapshotPayload, cu: str) -> list[dict[str, Any]]:
        return [
            r
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        ]

    # 1. Adv_Corner_IoU_old_faces_post_hop1_clear_mid_via_src & Adv_Corner_IoU_old_faces_src2_into_cleared_mid
    ops_clear_mid = [
        DeltaOp("cm_1", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
        DeltaOp("cm_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
        DeltaOp("cm_3", "d1", 260, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
        DeltaOp("cm_4", "d1", 400, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
    ]
    old_faces_mid = [
        FaceBoxRecord(
            media_key="mk1",
            face_key="f_mid",
            cluster_uuid="c_mid",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
            person_name="MidFace",
        ),
        FaceBoxRecord(
            media_key="mk2",
            face_key="f_src2",
            cluster_uuid="c_src2",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
            person_name="BobFace",
        ),
        FaceBoxRecord(
            media_key="mk3",
            face_key="f_tgt",
            cluster_uuid="c_tgt",
            box_left=0.0,
            box_top=0.0,
            box_right=0.5,
            box_bottom=0.5,
            person_name=None,
        ),
    ]
    new_faces_mid = [
        FaceBoxRecord(media_key="mk1", face_key="nf1", cluster_uuid="nc_mid", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        FaceBoxRecord(media_key="mk2", face_key="nf2", cluster_uuid="nc_src2", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
    ]
    iou_meta_mid, _ = inherit_cluster_annotations(old_faces_mid, new_faces_mid, {}, {}, delta_overrides=ops_clear_mid)
    assert ("nc_mid" not in iou_meta_mid) or (iou_meta_mid["nc_mid"].person_name is None)
    assert ("nc_src2" not in iou_meta_mid) or (iou_meta_mid["nc_src2"].person_name is None)

    t_mid = LocalFsTransport(tmp_path / "clear_mid_compactor")
    SnapshotWriter(t_mid, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            faces=[
                {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f_mid", "clusterUuid": "c_mid", "personName": "MidFace"},
                {"filePath": "ext://lib-1/p2.jpg", "faceKey": "f_src2", "clusterUuid": "c_src2", "personName": "BobFace"},
                {"filePath": "ext://lib-1/p3.jpg", "faceKey": "f_tgt", "clusterUuid": "c_tgt", "personName": None},
            ],
            face_cluster_meta=[
                {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                for cu in ("c_src", "c_src2", "c_mid", "c_tgt")
            ],
        ),
        task_id="base",
    )
    _write_deltas(t_mid, "d1", ops_clear_mid)
    res_mid = Compactor(t_mid, snapshot_writer=SnapshotWriter(t_mid, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="c1")
    assert {m["clusterUuid"]: m for m in res_mid.payload.face_cluster_meta}["c_tgt"]["personName"] is None

    # 2. Legacy_B_no_directTagActive_mid_rm180_equal_ts_src_add180 & resilience_legacy_no_directTagActive
    legacy_b_root = tmp_path / "legacy_b"
    t_leg_b = LocalFsTransport(legacy_b_root)
    SnapshotWriter(t_leg_b, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[{"clusterUuid": cu, "personName": None, "status": "ACTIVE"} for cu in ("c_src", "c_mid", "c_tgt")],
        ),
        task_id="base",
    )
    _write_deltas(
        t_leg_b,
        "d1",
        [
            DeltaOp("lb_1", "d1", 180, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            DeltaOp("lb_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
            DeltaOp("lb_3", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_lb1 = Compactor(t_leg_b, snapshot_writer=SnapshotWriter(t_leg_b, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="lb1")
    run_scan_command(legacy_b_root, mode="incremental", base_tmp=tmp_path)
    cur_manifest_lb = SnapshotManifest.from_json(t_leg_b.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    lww_rel_lb = f"{cur_manifest_lb.snapshotDir}/{LWW_CLOCKS_FILENAME}"
    lww_data_lb = json.loads(t_leg_b.read_bytes(lww_rel_lb).decode("utf-8"))
    lww_data_lb.pop("directTagActive", None)
    t_leg_b.write_bytes_atomic(lww_rel_lb, json.dumps(lww_data_lb).encode("utf-8"))
    _write_deltas(
        t_leg_b,
        "d2",
        [
            DeltaOp("lb_4", "d1", 180, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
    )
    res_lb2 = Compactor(t_leg_b, snapshot_writer=SnapshotWriter(t_leg_b, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="lb2")
    assert _active_tag_rows(res_lb2.payload, "c_tgt") == []
    assert res_lb1.manifest.snapshotDir != res_lb2.manifest.snapshotDir

    # resilience_legacy_no_directTagActive: lww_clocks == adopted_tag_clocks == (200, "d1") & adoptedTagOrigins populated
    t_resil = LocalFsTransport(tmp_path / "resilience_legacy")
    SnapshotWriter(t_resil, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[{"clusterUuid": cu, "personName": None, "status": "ACTIVE"} for cu in ("c_src", "c_tgt")],
        ),
        task_id="base",
    )
    _write_deltas(
        t_resil,
        "d1",
        [
            DeltaOp("rl_1", "d1", 200, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("rl_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_rl1 = Compactor(t_resil, snapshot_writer=SnapshotWriter(t_resil, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="rl1")
    lww_rel_rl = f"{res_rl1.manifest.snapshotDir}/{LWW_CLOCKS_FILENAME}"
    lww_data_rl = json.loads(t_resil.read_bytes(lww_rel_rl).decode("utf-8"))
    lww_data_rl.pop("directTagActive", None)
    lww_data_rl["clocks"].append([["person_tag", "c_tgt", "vip"], [200, "d1"]])
    t_resil.write_bytes_atomic(lww_rel_rl, json.dumps(lww_data_rl).encode("utf-8"))
    _write_deltas(
        t_resil,
        "d2",
        [
            DeltaOp("rl_3", "d2", 150, "PERSON_TAG_REMOVE", {"clusterUuid": "c_tgt", "tagName": "VIP"}),
        ],
    )
    res_rl2 = Compactor(t_resil, snapshot_writer=SnapshotWriter(t_resil, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="rl2")
    assert [r["tagName"] for r in _active_tag_rows(res_rl2.payload, "c_tgt")] == ["VIP"]

    # 3. probe_casing_merge: both was_target_direct_active=True and adopted_tag_origins intermediate merge
    t_case1 = LocalFsTransport(tmp_path / "probe_casing_merge_direct")
    SnapshotWriter(t_case1, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[{"clusterUuid": cu, "personName": None, "status": "ACTIVE"} for cu in ("c_src", "c_tgt")],
        ),
        task_id="base",
    )
    _write_deltas(
        t_case1,
        "d1",
        [
            DeltaOp("pc1_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
            DeltaOp("pc1_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("pc1_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_pc1 = Compactor(t_case1, snapshot_writer=SnapshotWriter(t_case1, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="pc1")
    tags_pc1 = _active_tag_rows(res_pc1.payload, "c_tgt")
    assert len(tags_pc1) == 1
    assert tags_pc1[0]["tagName"] == "VIP"
    assert tags_pc1[0]["lwwUpdatedAtMs"] == 150
    assert tags_pc1[0]["updatedAtMs"] == 150

    t_case2 = LocalFsTransport(tmp_path / "probe_casing_merge_adopted")
    SnapshotWriter(t_case2, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
        SnapshotPayload(
            library_id="lib-1",
            face_cluster_meta=[{"clusterUuid": cu, "personName": None, "status": "ACTIVE"} for cu in ("c_src0", "c_src", "c_src2", "c_tgt")],
        ),
        task_id="base",
    )
    _write_deltas(
        t_case2,
        "d1",
        [
            DeltaOp("pc2_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "vip"}),
            DeltaOp("pc2_2", "d1", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            DeltaOp("pc2_3", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            DeltaOp("pc2_4", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            DeltaOp("pc2_5", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_pc2 = Compactor(t_case2, snapshot_writer=SnapshotWriter(t_case2, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="pc2")
    tags_pc2 = _active_tag_rows(res_pc2.payload, "c_tgt")
    assert len(tags_pc2) == 1
    assert tags_pc2[0]["tagName"] == "VIP"
    assert tags_pc2[0]["lwwUpdatedAtMs"] == 150
    assert tags_pc2[0]["updatedAtMs"] == 150


def test_compactor_and_iou_iteration11_remediation_regressions(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.compactor import LWW_CLOCKS_FILENAME

    def _active_tag_rows(payload: SnapshotPayload, cu: str) -> list[dict[str, Any]]:
        return [
            r
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        ]

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": "ext://lib-1/p1.jpg", "faceKey": "f1", "clusterUuid": "c_src0", "personName": None},
                    {"filePath": "ext://lib-1/p2.jpg", "faceKey": "f2", "clusterUuid": "c_src", "personName": None},
                    {"filePath": "ext://lib-1/p3.jpg", "faceKey": "f3", "clusterUuid": "c_mid", "personName": None},
                    {"filePath": "ext://lib-1/p4.jpg", "faceKey": "f4", "clusterUuid": "c_src2", "personName": None},
                    {"filePath": "ext://lib-1/p5.jpg", "faceKey": "f5", "clusterUuid": "c_tgt", "personName": None},
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ("c_src0", "c_src", "c_mid", "c_src2", "c_tgt")
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_tag_converges(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        expected_tag_name: str,
        expected_lww_ts: int,
        expected_lww_by: str,
    ) -> None:
        all_ops = [op for batch in batches for op in batch]

        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_rows = _active_tag_rows(res_s.payload, "c_tgt")
        m_rows = _active_tag_rows(res_m.payload, "c_tgt")
        assert len(s_rows) == 1, f"{case_name}: single={s_rows!r}"
        assert len(m_rows) == 1, f"{case_name}: multi={m_rows!r}"
        assert s_rows[0]["tagName"] == m_rows[0]["tagName"] == expected_tag_name, (
            f"{case_name}: single={s_rows[0]['tagName']!r}, multi={m_rows[0]['tagName']!r}"
        )
        assert s_rows[0]["lwwUpdatedAtMs"] == m_rows[0]["lwwUpdatedAtMs"] == expected_lww_ts, (
            f"{case_name}: single_ts={s_rows[0]['lwwUpdatedAtMs']}, multi_ts={m_rows[0]['lwwUpdatedAtMs']}"
        )
        assert s_rows[0]["updatedAtMs"] == m_rows[0]["updatedAtMs"] == expected_lww_ts
        assert s_rows[0]["lwwUpdatedBy"] == m_rows[0]["lwwUpdatedBy"] == expected_lww_by

        old_faces = [
            FaceBoxRecord(media_key=f"mk{i}", face_key=f"f{i}", cluster_uuid=cu, box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5)
            for i, cu in enumerate(("c_src0", "c_src", "c_mid", "c_src2", "c_tgt"), start=1)
        ]
        new_faces = [
            FaceBoxRecord(media_key="mk5", face_key="nf5", cluster_uuid="nc_tgt", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        _, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
        assert sorted(iou_tags.get("nc_tgt", set())) == [expected_tag_name], (
            f"{case_name}: iou_tags={iou_tags!r}"
        )

    # Hunt2a: direct target ADD(100, "vip") overridden by src ADD(150, "VIP") on merge, then Batch 2 REMOVE(c_src, 160) restores ("vip", 100)
    _assert_tag_converges(
        "Hunt2a_target_direct100_src_add150_batch2_src_rm160",
        [
            [
                DeltaOp("h2a_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
                DeltaOp("h2a_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("h2a_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2a_4", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_tag_name="vip",
        expected_lww_ts=100,
        expected_lww_by="d1",
    )

    # Hunt2b: direct target ADD(100, "vip") + src2 ADD(120, "Vip") + src ADD(150, "VIP"), then Batch 2 REMOVE(c_src, 160) falls back to ("Vip", 120)
    _assert_tag_converges(
        "Hunt2b_target_direct100_src2_120_src_150_batch2_src_rm160",
        [
            [
                DeltaOp("h2b_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
                DeltaOp("h2b_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "Vip"}),
                DeltaOp("h2b_3", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("h2b_4", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h2b_5", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2b_6", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_tag_name="Vip",
        expected_lww_ts=120,
        expected_lww_by="d1",
    )

    # Hunt2c: Batch 1 src ADD(150, "VIP") + MERGE(200), Batch 2 delayed direct tgt ADD(100, "vip") keeps ("VIP", 150) while persisting direct "vip"
    _assert_tag_converges(
        "Hunt2c_batch1_src150_merge200_batch2_delayed_tgt_add100",
        [
            [
                DeltaOp("h2c_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("h2c_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2c_3", "d2", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
            ],
        ],
        expected_tag_name="VIP",
        expected_lww_ts=150,
        expected_lww_by="d1",
    )
    # Hunt2c followed by Batch 3 src REMOVE(160) must then restore direct ("vip", 100, "d2")
    _assert_tag_converges(
        "Hunt2c_then_batch3_src_rm160_restores_direct",
        [
            [
                DeltaOp("h2c3_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("h2c3_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2c3_3", "d2", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
            ],
            [
                DeltaOp("h2c3_4", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_tag_name="vip",
        expected_lww_ts=100,
        expected_lww_by="d2",
    )

    # Reviewer 10 Minor Note 1: probe_src0_150_src_100_delayed_src0_rm155 (2-batch and 3-batch)
    _assert_tag_converges(
        "probe_src0_150_src_100_delayed_src0_rm155",
        [
            [
                DeltaOp("pm1_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("pm1_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("pm1_3", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("pm1_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("pm1_5", "d1", 155, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
        ],
        expected_tag_name="vip",
        expected_lww_ts=100,
        expected_lww_by="d1",
    )
    _assert_tag_converges(
        "probe_src0_150_src_100_delayed_src0_rm155_3batch",
        [
            [
                DeltaOp("pm3_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("pm3_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("pm3_3", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("pm3_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("pm3_5", "d1", 155, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
        ],
        expected_tag_name="vip",
        expected_lww_ts=100,
        expected_lww_by="d1",
    )

    # Hunt1a & P3_sibling_equal_ts_diff_chain_len_casing_rev: 3-hop (z_op) vs 2-hop (a_op) at equal (ts, dev)
    _assert_tag_converges(
        "Hunt1a_3hop_vs_2hop_equal_ts_casing_opid",
        [
            [
                DeltaOp("z_op", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "vip"}),
                DeltaOp("a_op", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("h1a_m1", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_mid"}),
                DeltaOp("h1a_m2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h1a_m3", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_tag_name="VIP",
        expected_lww_ts=150,
        expected_lww_by="d1",
    )
    _assert_tag_converges(
        "Hunt1a_3hop_vs_2hop_equal_ts_casing_opid_2batch",
        [
            [
                DeltaOp("z_op_2b", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "vip"}),
                DeltaOp("h1a2_m1", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_mid"}),
                DeltaOp("h1a2_m2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h1a2_m3", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("a_op_2b", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
            ],
        ],
        expected_tag_name="VIP",
        expected_lww_ts=150,
        expected_lww_by="d1",
    )
    _assert_tag_converges(
        "P3_sibling_equal_ts_diff_chain_len_casing_rev",
        [
            [
                DeltaOp("a_op_p3", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("z_op_p3", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "vip"}),
                DeltaOp("p3_m1", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_mid"}),
                DeltaOp("p3_m2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("p3_m3", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_tag_name="VIP",
        expected_lww_ts=150,
        expected_lww_by="d1",
    )

    # Hunt1b & Hunt1c: same-len 2-hop sibling branches at equal (ts, dev), merge order vs opId
    _assert_tag_converges(
        "Hunt1b_same_len_equal_ts_casing_opid_vs_merge_order",
        [
            [
                DeltaOp("a_op_h1b", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("z_op_h1b", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "vip"}),
                DeltaOp("h1b_m1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h1b_m2", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_tag_name="VIP",
        expected_lww_ts=150,
        expected_lww_by="d1",
    )
    _assert_tag_converges(
        "Hunt1c_same_len_equal_ts_casing_src2_batch2",
        [
            [
                DeltaOp("a_op_h1c", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("h1c_m1", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h1c_m2", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("z_op_h1c", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "vip"}),
            ],
        ],
        expected_tag_name="VIP",
        expected_lww_ts=150,
        expected_lww_by="d1",
    )

    # Legacy lww_clocks.json without directTagDisplays seeds from active tag_row and persists directTagDisplays
    t_leg = _init_lib(tmp_path / "legacy_no_direct_tag_displays")
    _write_deltas(
        t_leg,
        "d1",
        [
            DeltaOp("ld_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vip"}),
        ],
    )
    res_ld1 = Compactor(t_leg, snapshot_writer=SnapshotWriter(t_leg, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="ld1")
    lww_rel_ld = f"{res_ld1.manifest.snapshotDir}/{LWW_CLOCKS_FILENAME}"
    lww_data_ld = json.loads(t_leg.read_bytes(lww_rel_ld).decode("utf-8"))
    assert ["c_tgt", "vip"] in [item[0] for item in lww_data_ld.get("directTagDisplays", [])]
    lww_data_ld.pop("directTagDisplays", None)
    t_leg.write_bytes_atomic(lww_rel_ld, json.dumps(lww_data_ld).encode("utf-8"))
    _write_deltas(
        t_leg,
        "d2",
        [
            DeltaOp("ld_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("ld_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_ld2 = Compactor(t_leg, snapshot_writer=SnapshotWriter(t_leg, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="ld2")
    assert _active_tag_rows(res_ld2.payload, "c_tgt")[0]["tagName"] == "VIP"
    _write_deltas(
        t_leg,
        "d3",
        [
            DeltaOp("ld_4", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
        ],
    )
    res_ld3 = Compactor(t_leg, snapshot_writer=SnapshotWriter(t_leg, now_ms_fn=lambda: 1_700_000_003_000)).compact_and_publish(task_id="ld3")
    rows_ld3 = _active_tag_rows(res_ld3.payload, "c_tgt")
    assert len(rows_ld3) == 1
    assert rows_ld3[0]["tagName"] == "vip"
    assert rows_ld3[0]["lwwUpdatedAtMs"] == 100


def test_compactor_and_iou_iteration12_remediation_regressions(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.compactor import LWW_CLOCKS_FILENAME

    ALL_CLUSTERS = ("c_src0", "c_src", "c_mid", "c_src2", "c_src3", "c_a", "c_z", "c_tgt")

    def _active_tag_rows(payload: SnapshotPayload, cu: str) -> list[dict[str, Any]]:
        return [
            r
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        ]

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": f"ext://lib-1/p{i}.jpg", "faceKey": f"f{i}", "clusterUuid": cu, "personName": None}
                    for i, cu in enumerate(ALL_CLUSTERS, start=1)
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ALL_CLUSTERS
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_converges(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        expected_name: str | None,
        expected_tags: list[tuple[str, int, str]],
    ) -> CompactionResult:
        all_ops = [op for batch in batches for op in batch]

        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_meta = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}["c_tgt"]
        m_meta = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}["c_tgt"]
        assert s_meta.get("personName") == m_meta.get("personName") == expected_name, (
            f"{case_name}: single_name={s_meta.get('personName')!r}, multi_name={m_meta.get('personName')!r}"
        )

        s_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_s.payload, "c_tgt")
        ]
        m_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_m.payload, "c_tgt")
        ]
        assert s_tags == m_tags == expected_tags, (
            f"{case_name}: single_tags={s_tags!r}, multi_tags={m_tags!r}, expected={expected_tags!r}"
        )

        old_faces = [
            FaceBoxRecord(media_key=f"mk{i}", face_key=f"f{i}", cluster_uuid=cu, box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5)
            for i, cu in enumerate(ALL_CLUSTERS, start=1)
        ]
        new_faces = [
            FaceBoxRecord(media_key="mk8", face_key="nf8", cluster_uuid="nc_tgt", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
        actual_iou_name = iou_meta["nc_tgt"].person_name if "nc_tgt" in iou_meta else None
        assert actual_iou_name == expected_name, f"{case_name}: iou_name={actual_iou_name!r}"
        assert sorted(iou_tags.get("nc_tgt", set())) == sorted(t[0] for t in expected_tags), (
            f"{case_name}: iou_tags={iou_tags!r}"
        )
        return res_m

    # 1. Delayed_child_merge_140_after_clear160_and_merge200_name
    res_dc_name = _assert_converges(
        "Delayed_child_merge_140_after_clear160_and_merge200_name",
        [
            [
                DeltaOp("dcn_1", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("dcn_2", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("dcn_3", "d1", 160, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("dcn_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("dcn_5", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    lww_dc_name = json.loads(
        LocalFsTransport(tmp_path / "Delayed_child_merge_140_after_clear160_and_merge200_name" / "multi")
        .read_bytes(f"{res_dc_name.manifest.snapshotDir}/{LWW_CLOCKS_FILENAME}")
        .decode("utf-8")
    )
    assert lww_dc_name["clusterMerges"]["c_src0"] == "c_src"
    assert lww_dc_name["clusterMerges"]["c_src"] == "c_tgt"

    # 2. Delayed_child_merge_140_after_rm160_and_merge200_tag
    _assert_converges(
        "Delayed_child_merge_140_after_rm160_and_merge200_tag",
        [
            [
                DeltaOp("dct_1", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("dct_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("dct_3", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
                DeltaOp("dct_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("dct_5", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )

    # 3. Delayed_child_merge_140_plus_batch2_clear_and_rm_160 (2-batch & 3-batch across run_scan_command)
    _assert_converges(
        "Delayed_child_merge_140_plus_batch2_clear_and_rm_160",
        [
            [
                DeltaOp("dcb_1", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("dcb_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("dcb_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("dcb_4", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("dcb_5", "d1", 160, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("dcb_6", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )
    _assert_converges(
        "Delayed_child_merge_140_then_batch3_clear_and_rm_160",
        [
            [
                DeltaOp("dcb3_1", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("dcb3_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("dcb3_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("dcb3_4", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("dcb3_5", "d1", 160, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("dcb3_6", "d1", 160, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[],
    )

    # 3b. Delayed child merge earlier than sibling merge supersedes adopted name, and late child merge (> parent merge) still attaches
    _assert_converges(
        "Delayed_child_merge_140_supersedes_later_sibling_250_name",
        [
            [
                DeltaOp("dcs_1", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("dcs_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("dcs_3", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("dcs_4", "d2", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("dcs_5", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name="Zero",
        expected_tags=[],
    )
    _assert_converges(
        "A_late_child_merge_400_after_parent_clear100_and_merge300",
        [
            [
                DeltaOp("alcm_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("alcm_2", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("alcm_3", "d2", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("alcm_4", "d2", 400, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        expected_name="Zero",
        expected_tags=[],
    )

    # 4. ProbeD_Hunt1c_rev_earlier_merge_in_batch2
    _assert_converges(
        "ProbeD_Hunt1c_rev_earlier_merge_in_batch2",
        [
            [
                DeltaOp("pd_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "vip"}),
                DeltaOp("pd_2", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("pd_3", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("pd_4", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            ],
        ],
        expected_name=None,
        expected_tags=[("VIP", 150, "d1")],
    )

    # 5. ProbeE_orig & ProbeE_swapped (Adv_fallback_sibling_equal_ts_merge_order)
    _assert_converges(
        "ProbeE_orig",
        [
            [
                DeltaOp("pe1_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_a", "tagName": "VIP"}),
                DeltaOp("pe1_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_z", "tagName": "vip"}),
                DeltaOp("pe1_3", "d1", 160, "PERSON_TAG_ADD", {"clusterUuid": "c_src3", "tagName": "vIp"}),
                DeltaOp("pe1_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_a", "targetClusterUuid": "c_tgt"}),
                DeltaOp("pe1_5", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_z", "targetClusterUuid": "c_tgt"}),
                DeltaOp("pe1_6", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src3", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("pe1_7", "d1", 165, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src3", "tagName": "vIp"}),
            ],
        ],
        expected_name=None,
        expected_tags=[("VIP", 150, "d1")],
    )
    _assert_converges(
        "ProbeE_swapped",
        [
            [
                DeltaOp("pe2_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_z", "tagName": "vip"}),
                DeltaOp("pe2_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_a", "tagName": "VIP"}),
                DeltaOp("pe2_3", "d1", 160, "PERSON_TAG_ADD", {"clusterUuid": "c_src3", "tagName": "vIp"}),
                DeltaOp("pe2_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_z", "targetClusterUuid": "c_tgt"}),
                DeltaOp("pe2_5", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_a", "targetClusterUuid": "c_tgt"}),
                DeltaOp("pe2_6", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_src3", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("pe2_7", "d1", 165, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src3", "tagName": "vIp"}),
            ],
        ],
        expected_name=None,
        expected_tags=[("vip", 150, "d1")],
    )

    # 6. ProbeC2_cz200_ca250_cmid300_no_tgt & ProbeC3_ca200_cz250_cmid300_with_tgt100
    _assert_converges(
        "ProbeC2_cz200_ca250_cmid300_no_tgt",
        [
            [
                DeltaOp("pc2_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_z", "tagName": "VIP"}),
                DeltaOp("pc2_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_a", "tagName": "vip"}),
                DeltaOp("pc2_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_z", "targetClusterUuid": "c_mid"}),
                DeltaOp("pc2_4", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_a", "targetClusterUuid": "c_mid"}),
                DeltaOp("pc2_5", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_name=None,
        expected_tags=[("VIP", 150, "d1")],
    )
    _assert_converges(
        "ProbeC3_ca200_cz250_cmid300_with_tgt100",
        [
            [
                DeltaOp("pc3_0", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_tgt", "tagName": "vIp"}),
                DeltaOp("pc3_1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_a", "tagName": "VIP"}),
                DeltaOp("pc3_2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_z", "tagName": "vip"}),
                DeltaOp("pc3_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_a", "targetClusterUuid": "c_mid"}),
                DeltaOp("pc3_4", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_z", "targetClusterUuid": "c_mid"}),
                DeltaOp("pc3_5", "d1", 300, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
        ],
        expected_name=None,
        expected_tags=[("VIP", 150, "d1")],
    )

    # 7. Same_merge_clock_reversed_sourceClusterUuids
    _assert_converges(
        "Same_merge_clock_reversed_sourceClusterUuids",
        [
            [
                DeltaOp("smr_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_a", "personName": "Alice"}),
                DeltaOp("smr_2", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_z", "personName": "Zoe"}),
                DeltaOp("smr_3", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_a", "tagName": "VIP"}),
                DeltaOp("smr_4", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_z", "tagName": "vip"}),
                DeltaOp(
                    "smr_5",
                    "d1",
                    200,
                    "FACE_MERGE",
                    {"sourceClusterUuids": ["c_z", "c_a"], "targetClusterUuid": "c_tgt"},
                ),
            ],
        ],
        expected_name="Alice",
        expected_tags=[("VIP", 150, "d1")],
    )


def test_compactor_and_iou_iteration13_remediation_regressions(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command

    ALL_CLUSTERS = ("c_src0", "c_src", "c_src2", "c_tgt")

    def _active_tag_rows(payload: SnapshotPayload, cu: str) -> list[dict[str, Any]]:
        return [
            r
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        ]

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": f"ext://lib-1/p{i}.jpg", "faceKey": f"f{i}", "clusterUuid": cu, "personName": None}
                    for i, cu in enumerate(ALL_CLUSTERS, start=1)
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ALL_CLUSTERS
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_converges(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        target_cu: str = "c_tgt",
        expected_name: str | None,
        expected_tags: list[tuple[str, int, str]],
        expected_status: str = "ACTIVE",
        expected_hidden: tuple[str, ...] = (),
        expected_faces: list[tuple[str, str, str | None]] | None = None,
    ) -> None:
        all_ops = [op for batch in batches for op in batch]

        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_meta_map = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}
        m_meta_map = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}
        s_meta = s_meta_map[target_cu]
        m_meta = m_meta_map[target_cu]
        assert s_meta.get("personName") == m_meta.get("personName") == expected_name, (
            f"{case_name}: single_name={s_meta.get('personName')!r}, multi_name={m_meta.get('personName')!r}"
        )
        assert s_meta.get("status") == m_meta.get("status") == expected_status, (
            f"{case_name}: single_status={s_meta.get('status')!r}, multi_status={m_meta.get('status')!r}"
        )
        for h_cu in expected_hidden:
            assert s_meta_map[h_cu].get("status") == m_meta_map[h_cu].get("status") == "HIDDEN", (
                f"{case_name}: hidden {h_cu}: single={s_meta_map[h_cu].get('status')!r}, multi={m_meta_map[h_cu].get('status')!r}"
            )

        s_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_s.payload, target_cu)
        ]
        m_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_m.payload, target_cu)
        ]
        assert s_tags == m_tags == expected_tags, (
            f"{case_name}: single_tags={s_tags!r}, multi_tags={m_tags!r}, expected={expected_tags!r}"
        )

        if expected_faces is not None:
            s_faces = sorted(
                (str(f["faceKey"]), str(f["clusterUuid"]), f.get("personName"))
                for f in res_s.payload.faces
            )
            m_faces = sorted(
                (str(f["faceKey"]), str(f["clusterUuid"]), f.get("personName"))
                for f in res_m.payload.faces
            )
            assert s_faces == m_faces == sorted(expected_faces), (
                f"{case_name}: single_faces={s_faces!r}, multi_faces={m_faces!r}, expected={expected_faces!r}"
            )

        old_faces = [
            FaceBoxRecord(media_key=f"mk{i}", face_key=f"f{i}", cluster_uuid=cu, box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5)
            for i, cu in enumerate(ALL_CLUSTERS, start=1)
        ]
        tgt_idx = ALL_CLUSTERS.index(target_cu) + 1
        new_faces = [
            FaceBoxRecord(media_key=f"mk{tgt_idx}", face_key=f"nf{tgt_idx}", cluster_uuid=f"nc_{target_cu}", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
        actual_iou_name = iou_meta[f"nc_{target_cu}"].person_name if f"nc_{target_cu}" in iou_meta else None
        assert actual_iou_name == expected_name, f"{case_name}: iou_name={actual_iou_name!r}"
        assert sorted(iou_tags.get(f"nc_{target_cu}", set())) == sorted(t[0] for t in expected_tags), (
            f"{case_name}: iou_tags={iou_tags!r}"
        )

    # 1. Adv_H12, Adv_H12b, Adv_H12c — stale out-of-order FACE_MERGE(c_src0 -> c_src2, 120) after 140
    _assert_converges(
        "Adv_H12_stale_clock_remerge_120_after_140",
        [
            [
                DeltaOp("h12_1", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h12_2", "d1", 110, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h12_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h12_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h12_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Zero",
        expected_tags=[("VIP", 110, "d1")],
        expected_hidden=("c_src0", "c_src", "c_src2"),
        expected_faces=[
            ("f1", "c_tgt", "Zero"),
            ("f2", "c_tgt", "Zero"),
            ("f3", "c_tgt", "Zero"),
            ("f4", "c_tgt", "Zero"),
        ],
    )
    _assert_converges(
        "Adv_H12b_stale_remerge_no_tgt",
        [
            [
                DeltaOp("h12b_1", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h12b_2", "d1", 110, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h12b_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h12b_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Zero",
        expected_tags=[("VIP", 110, "d1")],
        expected_hidden=("c_src0", "c_src2"),
        expected_faces=[
            ("f1", "c_src", "Zero"),
            ("f2", "c_src", "Zero"),
            ("f3", "c_src", "Zero"),
            ("f4", "c_tgt", None),
        ],
    )
    _assert_converges(
        "Adv_H12c_stale_remerge_overwrites_c_src_name_with_bob",
        [
            [
                DeltaOp("h12c_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h12c_2", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h12c_3", "d1", 110, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h12c_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h12c_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Alice",
        expected_tags=[("VIP", 110, "d1")],
        expected_hidden=("c_src0", "c_src2"),
        expected_faces=[
            ("f1", "c_src", "Alice"),
            ("f2", "c_src", "Alice"),
            ("f3", "c_src", "Alice"),
            ("f4", "c_tgt", None),
        ],
    )
    _assert_converges(
        "Adv_H12c_unnamed_c_src_shadowed_by_c_src2_bob",
        [
            [
                DeltaOp("h12cu_1", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h12cu_2", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h12cu_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h12cu_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Bob",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2"),
    )

    # 2. Adv_H1, Adv_H2 + direct-target protection + post-merge src_name=None clear
    _assert_converges(
        "Adv_H1_delayed_merge140_c_src0_postmerge_name155_gt_c_src150",
        [
            [
                DeltaOp("h1_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h1_2", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h1_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h1_4", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Zero",
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H1_direct_target_no_c_tgt_postmerge_supersedes",
        [
            [
                DeltaOp("h1d_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h1d_2", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
            ],
            [
                DeltaOp("h1d_3", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Zero",
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H1_direct_target_newer_clk_protected",
        [
            [
                DeltaOp("h1p_1", "d1", 160, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h1p_2", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
            ],
            [
                DeltaOp("h1p_3", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Alice",
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H2_delayed_merge140_c_src0_postmerge_name170_gt_c_src_clear160",
        [
            [
                DeltaOp("h2_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h2_2", "d1", 160, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": None}),
                DeltaOp("h2_3", "d1", 170, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h2_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2_5", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Zero",
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H2_postmerge_clear_none_retracts_alice_to_none",
        [
            [
                DeltaOp("h2c_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h2c_2", "d1", 170, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
                DeltaOp("h2c_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2c_4", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H2_postmerge_clear_none_retracts_alice_to_sibling_bob",
        [
            [
                DeltaOp("h2cb_1", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h2cb_2", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h2cb_3", "d1", 170, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
                DeltaOp("h2cb_4", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h2cb_5", "d1", 250, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h2cb_6", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Bob",
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H2_postmerge_clear_none_direct_target_no_c_tgt",
        [
            [
                DeltaOp("h2cd_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h2cd_2", "d1", 170, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
            ],
            [
                DeltaOp("h2cd_3", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
    )

    # 3. Adv_H3 — equal-(ts, dev) post-140 tags resolved by opId (both op2 > op1 and mirror op1 > op2)
    _assert_converges(
        "Adv_H3_delayed_merge140_equal_ts150_tags_op2_gt_op1",
        [
            [
                DeltaOp("a_op1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("z_op2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
            [
                DeltaOp("m_140", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[("VIP", 150, "d1")],
    )
    _assert_converges(
        "Adv_H3_delayed_merge140_equal_ts150_tags_mirror_op1_gt_op2",
        [
            [
                DeltaOp("z_op1", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("a_op2", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
            [
                DeltaOp("m_140m", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[("vip", 150, "d1")],
    )
    _assert_converges(
        "Adv_H3_delayed_merge140_equal_ts150_tags_with_tgt_op2_gt_op1",
        [
            [
                DeltaOp("a_op1t", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("z_op2t", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("m_200t", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("m_140t", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[("VIP", 150, "d1")],
    )
    _assert_converges(
        "Adv_H3_delayed_merge140_equal_ts150_tags_with_tgt_mirror_op1_gt_op2",
        [
            [
                DeltaOp("z_op1tm", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("a_op2tm", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("m_200tm", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("m_140tm", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[("vip", 150, "d1")],
    )
    _assert_converges(
        "Adv_H3_delayed_merge140_equal_ts150_remove_op2_gt_add_op1",
        [
            [
                DeltaOp("a_op1r", "d1", 150, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "vip"}),
                DeltaOp("z_op2r", "d1", 150, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src0", "tagName": "VIP"}),
            ],
            [
                DeltaOp("m_140r", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
    )

    # 4. Concurrent mutual merge cycle safety (Adv_H5)
    t_h5 = _init_lib(tmp_path / "Adv_H5_concurrent_mutual_merge_cycle_safe")
    _write_deltas(
        t_h5,
        "d1",
        [
            DeltaOp("h5_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
            DeltaOp("h5_2", "d1", 120, "PERSON_TAG_ADD", {"clusterUuid": "c_src", "tagName": "VIP"}),
            DeltaOp("h5_3", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
        ],
    )
    res_h5_1 = Compactor(t_h5, snapshot_writer=SnapshotWriter(t_h5, now_ms_fn=lambda: 1_700_000_001_000)).compact_and_publish(task_id="h5_1")
    _write_deltas(
        t_h5,
        "d2",
        [
            DeltaOp("h5_4", "d2", 190, "FACE_MERGE", {"sourceClusterUuid": "c_tgt", "targetClusterUuid": "c_src"}),
        ],
    )
    res_h5_2 = Compactor(t_h5, snapshot_writer=SnapshotWriter(t_h5, now_ms_fn=lambda: 1_700_000_002_000)).compact_and_publish(task_id="h5_2")
    h5_meta = {m["clusterUuid"]: m for m in res_h5_2.payload.face_cluster_meta}
    assert res_h5_1.manifest.snapshotDir != res_h5_2.manifest.snapshotDir
    assert h5_meta["c_tgt"]["status"] == "ACTIVE"
    assert h5_meta["c_tgt"]["personName"] == "Alice"
    assert [r["tagName"] for r in _active_tag_rows(res_h5_2.payload, "c_tgt")] == ["VIP"]


def test_compactor_and_iou_iteration14_remediation_regressions(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command

    ALL_CLUSTERS = ("c_leaf", "c_src0", "c_src", "c_src2", "c_mid", "c_src_sib", "c_other", "c_tgt")

    def _active_tag_rows(payload: SnapshotPayload, cu: str) -> list[dict[str, Any]]:
        return [
            r
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        ]

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": f"ext://lib-1/p{i}.jpg", "faceKey": f"f{i}", "clusterUuid": cu, "personName": None}
                    for i, cu in enumerate(ALL_CLUSTERS, start=1)
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ALL_CLUSTERS
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_converges(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        target_cu: str,
        expected_name: str | None,
        expected_tags: list[tuple[str, int, str]],
        expected_status: str = "ACTIVE",
        expected_hidden: tuple[str, ...] = (),
        check_faces_target: tuple[str, ...] = (),
    ) -> None:
        all_ops = [op for batch in batches for op in batch]

        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_meta_map = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}
        m_meta_map = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}
        s_meta = s_meta_map[target_cu]
        m_meta = m_meta_map[target_cu]
        assert s_meta.get("personName") == m_meta.get("personName") == expected_name, (
            f"{case_name}: single_name={s_meta.get('personName')!r}, multi_name={m_meta.get('personName')!r}"
        )
        assert s_meta.get("status") == m_meta.get("status") == expected_status, (
            f"{case_name}: single_status={s_meta.get('status')!r}, multi_status={m_meta.get('status')!r}"
        )
        for h_cu in expected_hidden:
            assert s_meta_map[h_cu].get("status") == m_meta_map[h_cu].get("status") == "HIDDEN", (
                f"{case_name}: hidden {h_cu}: single={s_meta_map[h_cu].get('status')!r}, multi={m_meta_map[h_cu].get('status')!r}"
            )

        s_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_s.payload, target_cu)
        ]
        m_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_m.payload, target_cu)
        ]
        assert s_tags == m_tags == expected_tags, (
            f"{case_name}: single_tags={s_tags!r}, multi_tags={m_tags!r}, expected={expected_tags!r}"
        )

        if check_faces_target:
            for fk in check_faces_target:
                s_f = next(f for f in res_s.payload.faces if f["faceKey"] == fk)
                m_f = next(f for f in res_m.payload.faces if f["faceKey"] == fk)
                assert s_f["clusterUuid"] == m_f["clusterUuid"] == target_cu
                assert s_f.get("personName") == m_f.get("personName") == expected_name

        old_faces = [
            FaceBoxRecord(media_key=f"mk{i}", face_key=f"f{i}", cluster_uuid=cu, box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5)
            for i, cu in enumerate(ALL_CLUSTERS, start=1)
        ]
        tgt_idx = ALL_CLUSTERS.index(target_cu) + 1
        new_faces = [
            FaceBoxRecord(media_key=f"mk{tgt_idx}", face_key=f"nf{tgt_idx}", cluster_uuid=f"nc_{target_cu}", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
        actual_iou_name = iou_meta[f"nc_{target_cu}"].person_name if f"nc_{target_cu}" in iou_meta else None
        assert actual_iou_name == expected_name, f"{case_name}: iou_name={actual_iou_name!r}"
        assert sorted(iou_tags.get(f"nc_{target_cu}", set())) == sorted(t[0] for t in expected_tags), (
            f"{case_name}: iou_tags={iou_tags!r}"
        )

    # 1. Reviewer 13 Findings 1 & 2: chrono_hop scoping across multi-hop chains
    _assert_converges(
        "Adv_H1b_multihop_c_mid_152_vs_c_src0_155",
        [
            [
                DeltaOp("r1_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("r1_2", "d1", 152, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "Mid"}),
                DeltaOp("r1_3", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("r1_4", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r1_5", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r1_6", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Mid",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src", "c_mid"),
    )
    _assert_converges(
        "Adv_H1b_clear_c_src0_155_vs_c_mid_152",
        [
            [
                DeltaOp("r1c_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("r1c_2", "d1", 152, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "Mid"}),
                DeltaOp("r1c_3", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
                DeltaOp("r1c_4", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r1c_5", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r1c_6", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Mid",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src", "c_mid"),
    )
    _assert_converges(
        "Multihop_sibling_adopted_other_130_vs_c_src0_clear_155",
        [
            [
                DeltaOp("r2_1", "d1", 120, "PERSON_NAME_SET", {"clusterUuid": "c_other", "personName": "Other"}),
                DeltaOp("r2_2", "d1", 130, "FACE_MERGE", {"sourceClusterUuid": "c_other", "targetClusterUuid": "c_mid"}),
                DeltaOp("r2_3", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
                DeltaOp("r2_4", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r2_5", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r2_6", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Other",
        expected_tags=[],
        expected_hidden=("c_other", "c_src0", "c_src", "c_mid"),
    )
    _assert_converges(
        "Adv_H1b_3batch_c_mid_cleared_in_batch3_yields_none",
        [
            [
                DeltaOp("r3_1", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("r3_2", "d1", 152, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "Mid"}),
                DeltaOp("r3_3", "d1", 155, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("r3_4", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_mid"}),
                DeltaOp("r3_5", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("r3_6", "d2", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("r3_7", "d3", 190, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[],
    )

    # 2. Challenger 13 Cause 1: Chronological merge-tree splicing (Adv_H17..Adv_H20, Adv_H22)
    _assert_converges(
        "Adv_H17_stale_120_before_130_c_src2_to_c_mid_with_c_mid_name100",
        [
            [
                DeltaOp("h17_1", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h17_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h17_3", "d2", 100, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": "Mid"}),
                DeltaOp("h17_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
                DeltaOp("h17_5", "d2", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Mid",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid"),
        check_faces_target=("f2", "f3", "f4", "f5"),
    )
    _assert_converges(
        "Adv_H18_stale_120_before_130_c_src2_to_c_mid_with_c_mid_clear135",
        [
            [
                DeltaOp("h18_1", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h18_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h18_3", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
                DeltaOp("h18_4", "d2", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("h18_5", "d2", 135, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid"),
        check_faces_target=("f2", "f3", "f4", "f5"),
    )
    _assert_converges(
        "Adv_H19_stale_120_before_130_c_src2_to_c_mid_with_c_mid_rm_tag135",
        [
            [
                DeltaOp("h19_1", "d1", 110, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h19_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h19_3", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
                DeltaOp("h19_4", "d2", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("h19_5", "d2", 135, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid"),
    )
    _assert_converges(
        "Adv_H20_stale_120_after_batch1_130_c_src2_bob_to_c_mid_adopted",
        [
            [
                DeltaOp("h20_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h20_2", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h20_3", "d1", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("h20_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h20_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Bob",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid"),
        check_faces_target=("f2", "f3", "f4", "f5"),
    )
    _assert_converges(
        "Adv_H22_stale_120_after_140_and_160_c_src2_to_c_tgt_with_c_src_150_alice",
        [
            [
                DeltaOp("h22_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h22_2", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h22_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h22_4", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Alice"}),
                DeltaOp("h22_5", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h22_6", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Alice",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_src"),
        check_faces_target=("f2", "f3", "f4", "f8"),
    )
    _assert_converges(
        "Adv_H22_c_src2_clear115_reconciles_c_src_adopted_zero",
        [
            [
                DeltaOp("h22c_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h22c_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h22c_3", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h22c_4", "d2", 115, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": None}),
                DeltaOp("h22c_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[],
    )
    _assert_converges(
        "Adv_H22_c_src2_tag_rm115_reconciles_c_src_adopted_vip",
        [
            [
                DeltaOp("h22t_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h22t_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h22t_3", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h22t_4", "d2", 115, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("h22t_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[],
    )

    # 3. Challenger 13 Cause 2: stale_shadowed_adopted post-clock raw_src_cu edits & None fallback
    _assert_converges(
        "Adv_H21_stale_120_c_src2_clear115_with_sibling_charlie150",
        [
            [
                DeltaOp("h21_1", "d1", 105, "PERSON_NAME_SET", {"clusterUuid": "c_src_sib", "personName": "Charlie"}),
                DeltaOp("h21_2", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h21_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h21_4", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src_sib", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h21_5", "d2", 115, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": None}),
                DeltaOp("h21_6", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Charlie",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_src_sib"),
        check_faces_target=("f2", "f3", "f4", "f6"),
    )
    _assert_converges(
        "Adv_H39_stale_120_c_src0_name130_overrides_c_src2_bob100",
        [
            [
                DeltaOp("h39_1", "d1", 130, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h39_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h39_3", "d2", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h39_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Zero",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2"),
        check_faces_target=("f2", "f3", "f4"),
    )

    # 4. Challenger 13 Cause 3: stale_remerge_from_raw pre-clock tag tombstones
    _assert_converges(
        "Adv_H28_stale_120_c_src2_tag_remove115_c_src0_tag_add110",
        [
            [
                DeltaOp("h28_1", "d1", 110, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h28_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h28_3", "d2", 115, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("h28_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2"),
    )
    _assert_converges(
        "Adv_H32_stale_120_c_src2_tag_rm115_with_sibling_tag_add105",
        [
            [
                DeltaOp("h32_1", "d1", 105, "PERSON_TAG_ADD", {"clusterUuid": "c_src_sib", "tagName": "Vip"}),
                DeltaOp("h32_2", "d1", 110, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("h32_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h32_4", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src_sib", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h32_5", "d2", 115, "PERSON_TAG_REMOVE", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("h32_6", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[("Vip", 105, "d1")],
        expected_hidden=("c_src0", "c_src2", "c_src_sib"),
    )


def test_compactor_and_iou_iteration15_remediation_regressions(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.compactor import LWW_CLOCKS_FILENAME

    ALL_CLUSTERS = (
        "c_leaf",
        "c_src0",
        "c_src",
        "c_src2",
        "c_mid",
        "c_mid2",
        "c_src_sib",
        "c_other",
        "c_a2",
        "c_b2",
        "c_tgt",
    )

    def _active_tag_rows(payload: SnapshotPayload, cu: str) -> list[dict[str, Any]]:
        return [
            r
            for r in payload.face_cluster_tags
            if r.get("clusterUuid") == cu and not r.get("isDeleted")
        ]

    def _init_lib(root: Path) -> LocalFsTransport:
        root.mkdir(parents=True, exist_ok=True)
        t = LocalFsTransport(root)
        SnapshotWriter(t, now_ms_fn=lambda: 1_700_000_000_000).publish_atomic(
            SnapshotPayload(
                library_id="lib-1",
                faces=[
                    {"filePath": f"ext://lib-1/p{i}.jpg", "faceKey": f"f{i}", "clusterUuid": cu, "personName": None}
                    for i, cu in enumerate(ALL_CLUSTERS, start=1)
                ],
                face_cluster_meta=[
                    {"clusterUuid": cu, "personName": None, "status": "ACTIVE"}
                    for cu in ALL_CLUSTERS
                ],
            ),
            task_id="base",
        )
        return t

    def _assert_converges(
        case_name: str,
        batches: list[list[DeltaOp]],
        *,
        target_cu: str,
        expected_name: str | None,
        expected_tags: list[tuple[str, int, str]],
        expected_status: str = "ACTIVE",
        expected_hidden: tuple[str, ...] = (),
        check_faces_target: tuple[str, ...] = (),
        strip_merge_op_ids_after_batch0: bool = False,
    ) -> None:
        all_ops = [op for batch in batches for op in batch]

        t_single = _init_lib(tmp_path / case_name / "single")
        _write_deltas(t_single, "d1", all_ops)
        res_s = Compactor(
            t_single,
            snapshot_writer=SnapshotWriter(t_single, now_ms_fn=lambda: 1_700_000_001_000),
        ).compact_and_publish(task_id="s1")

        multi_root = tmp_path / case_name / "multi"
        t_multi = _init_lib(multi_root)
        res_m = None
        for idx, b_ops in enumerate(batches):
            _write_deltas(t_multi, f"d{idx + 1}", b_ops)
            res_m = Compactor(
                t_multi,
                snapshot_writer=SnapshotWriter(t_multi, now_ms_fn=lambda i=idx: 1_700_000_002_000 + i * 1000),
            ).compact_and_publish(task_id=f"m{idx + 1}")
            if strip_merge_op_ids_after_batch0 and idx == 0:
                lww_rel = f"{res_m.manifest.snapshotDir}/{LWW_CLOCKS_FILENAME}"
                lww_obj = json.loads(t_multi.read_bytes(lww_rel).decode("utf-8"))
                lww_obj.pop("clusterMergeOpIds", None)
                t_multi.write_bytes_atomic(
                    lww_rel,
                    json.dumps(lww_obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8"),
                )
            if idx < len(batches) - 1:
                run_scan_command(multi_root, mode="incremental", base_tmp=tmp_path)

        assert res_m is not None
        s_meta_map = {m["clusterUuid"]: m for m in res_s.payload.face_cluster_meta}
        m_meta_map = {m["clusterUuid"]: m for m in res_m.payload.face_cluster_meta}
        s_meta = s_meta_map[target_cu]
        m_meta = m_meta_map[target_cu]
        assert s_meta.get("personName") == m_meta.get("personName") == expected_name, (
            f"{case_name}: single_name={s_meta.get('personName')!r}, multi_name={m_meta.get('personName')!r}"
        )
        assert s_meta.get("status") == m_meta.get("status") == expected_status, (
            f"{case_name}: single_status={s_meta.get('status')!r}, multi_status={m_meta.get('status')!r}"
        )
        for h_cu in expected_hidden:
            assert s_meta_map[h_cu].get("status") == m_meta_map[h_cu].get("status") == "HIDDEN", (
                f"{case_name}: hidden {h_cu}: single={s_meta_map[h_cu].get('status')!r}, multi={m_meta_map[h_cu].get('status')!r}"
            )

        s_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_s.payload, target_cu)
        ]
        m_tags = [
            (r["tagName"], r["lwwUpdatedAtMs"], r["lwwUpdatedBy"])
            for r in _active_tag_rows(res_m.payload, target_cu)
        ]
        assert s_tags == m_tags == expected_tags, (
            f"{case_name}: single_tags={s_tags!r}, multi_tags={m_tags!r}, expected={expected_tags!r}"
        )

        if check_faces_target:
            for fk in check_faces_target:
                s_f = next(f for f in res_s.payload.faces if f["faceKey"] == fk)
                m_f = next(f for f in res_m.payload.faces if f["faceKey"] == fk)
                assert s_f["clusterUuid"] == m_f["clusterUuid"] == target_cu
                assert s_f.get("personName") == m_f.get("personName") == expected_name

        old_faces = [
            FaceBoxRecord(media_key=f"mk{i}", face_key=f"f{i}", cluster_uuid=cu, box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5)
            for i, cu in enumerate(ALL_CLUSTERS, start=1)
        ]
        tgt_idx = ALL_CLUSTERS.index(target_cu) + 1
        new_faces = [
            FaceBoxRecord(media_key=f"mk{tgt_idx}", face_key=f"nf{tgt_idx}", cluster_uuid=f"nc_{target_cu}", box_left=0.0, box_top=0.0, box_right=0.5, box_bottom=0.5),
        ]
        iou_meta, iou_tags = inherit_cluster_annotations(old_faces, new_faces, {}, {}, delta_overrides=all_ops)
        actual_iou_name = iou_meta[f"nc_{target_cu}"].person_name if f"nc_{target_cu}" in iou_meta else None
        actual_iou_status = iou_meta[f"nc_{target_cu}"].status if f"nc_{target_cu}" in iou_meta else "ACTIVE"
        assert actual_iou_name == expected_name, f"{case_name}: iou_name={actual_iou_name!r}"
        assert actual_iou_status == expected_status, f"{case_name}: iou_status={actual_iou_status!r}"
        assert sorted(iou_tags.get(f"nc_{target_cu}", set())) == sorted(t[0] for t in expected_tags), (
            f"{case_name}: iou_tags={iou_tags!r}"
        )

    # 1. Challenger Bug 1: fb_cands_spl must not exclude non-empty shadowing_mid (Adv_H40, Adv_H41)
    _assert_converges(
        "Adv_H40_H22_unnamed_c_src_with_c_src2_bob",
        [
            [
                DeltaOp("h40_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h40_2", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h40_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h40_4", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h40_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Bob",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_src"),
        check_faces_target=("f2", "f3", "f4", "f11"),
    )
    _assert_converges(
        "Adv_H41_4hop_zipper_c_b2_direct_name_150",
        [
            [
                DeltaOp("h41_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("h41_2", "d1", 135, "PERSON_NAME_SET", {"clusterUuid": "c_src", "personName": "Src"}),
                DeltaOp("h41_3", "d1", 150, "PERSON_NAME_SET", {"clusterUuid": "c_b2", "personName": "B2"}),
                DeltaOp("h41_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h41_5", "d1", 170, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_a2"}),
                DeltaOp("h41_6", "d1", 190, "FACE_MERGE", {"sourceClusterUuid": "c_b2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("h41_7", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
                DeltaOp("h41_8", "d2", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("h41_9", "d2", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_b2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="B2",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid", "c_src", "c_b2", "c_a2"),
        check_faces_target=("f2", "f3", "f4", "f5", "f9", "f10", "f11"),
    )

    # 2. Challenger Bug 2 + Reviewer Finding 2: symmetric spliced-hop reconciliation for new_root == src_cu (Adv_H42, Adv_H43, H48, H53b)
    _assert_converges(
        "Adv_H42_new_root_eq_src_cu_with_c_mid_clear135",
        [
            [
                DeltaOp("h42_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h42_2", "d1", 135, "PERSON_NAME_SET", {"clusterUuid": "c_mid", "personName": None}),
                DeltaOp("h42_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_mid"}),
                DeltaOp("h42_4", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h42_5", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h42_6", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid", "c_tgt"),
        check_faces_target=("f2", "f3", "f4", "f5", "f11"),
    )
    _assert_converges(
        "Adv_H43_new_root_eq_src_cu_with_c_mid_tag_rm135",
        [
            [
                DeltaOp("h43_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src2", "tagName": "VIP"}),
                DeltaOp("h43_2", "d1", 135, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("h43_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_mid"}),
                DeltaOp("h43_4", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("h43_5", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h43_6", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid", "c_tgt"),
    )
    _assert_converges(
        "H48_zipper_new_root_src_cu_c_mid_tag_rm135_shadows_c_src0_100",
        [
            [
                DeltaOp("rh48_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("rh48_2", "d1", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("rh48_3", "d1", 135, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("rh48_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("rh48_5", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_mid2"}),
                DeltaOp("rh48_6", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("rh48_7", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_mid", "c_src", "c_mid2"),
    )
    _assert_converges(
        "H53b_zipper_new_root_src_cu_c_mid_tag_rm135_with_sibling_tag90_fallback",
        [
            [
                DeltaOp("rh53_0", "d1", 90, "PERSON_TAG_ADD", {"clusterUuid": "c_src_sib", "tagName": "Vip"}),
                DeltaOp("rh53_1", "d1", 100, "PERSON_TAG_ADD", {"clusterUuid": "c_src0", "tagName": "VIP"}),
                DeltaOp("rh53_2", "d1", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
                DeltaOp("rh53_3", "d1", 135, "PERSON_TAG_REMOVE", {"clusterUuid": "c_mid", "tagName": "VIP"}),
                DeltaOp("rh53_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("rh53_5", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_mid", "targetClusterUuid": "c_mid2"}),
                DeltaOp("rh53_6", "d1", 180, "FACE_MERGE", {"sourceClusterUuid": "c_src_sib", "targetClusterUuid": "c_tgt"}),
                DeltaOp("rh53_7", "d1", 200, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("rh53_8", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name=None,
        expected_tags=[("Vip", 90, "d1")],
        expected_hidden=("c_src0", "c_src2", "c_mid", "c_src", "c_mid2", "c_src_sib"),
    )

    # 3. Challenger Bug 3 (Adv_H44, Adv_H45) + Reviewer Finding 1 (H40, H41) + pre-eff hop direct name
    _assert_converges(
        "Adv_H44_H39_raw_src_clear130_vs_c_src2_bob100",
        [
            [
                DeltaOp("h44_1", "d1", 130, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
                DeltaOp("h44_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h44_3", "d2", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h44_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2"),
        check_faces_target=("f2", "f3", "f4"),
    )
    _assert_converges(
        "Adv_H45_H39_raw_src_clear130_vs_c_src2_bob125_in_batch1",
        [
            [
                DeltaOp("h45_1", "d2", 125, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("h45_2", "d1", 130, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": None}),
                DeltaOp("h45_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("h45_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2"),
        check_faces_target=("f2", "f3", "f4"),
    )
    _assert_converges(
        "H40_stale_120_130_vs_c_other_135_to_c_mid",
        [
            [
                DeltaOp("rh40_1", "d1", 105, "PERSON_NAME_SET", {"clusterUuid": "c_other", "personName": "Other"}),
                DeltaOp("rh40_2", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("rh40_3", "d1", 135, "FACE_MERGE", {"sourceClusterUuid": "c_other", "targetClusterUuid": "c_mid"}),
                DeltaOp("rh40_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("rh40_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
                DeltaOp("rh40_6", "d2", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_mid"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Zero",
        expected_tags=[],
        expected_hidden=("c_other", "c_src0", "c_src2", "c_mid"),
        check_faces_target=("f2", "f3", "f4", "f5", "f8"),
    )
    _assert_converges(
        "H41_stale_120_vs_c_other_115_to_c_src2_then_c_tgt_160",
        [
            [
                DeltaOp("rh41_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("rh41_2", "d1", 105, "PERSON_NAME_SET", {"clusterUuid": "c_other", "personName": "Other"}),
                DeltaOp("rh41_3", "d1", 115, "FACE_MERGE", {"sourceClusterUuid": "c_other", "targetClusterUuid": "c_src2"}),
                DeltaOp("rh41_4", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("rh41_5", "d1", 160, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("rh41_6", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Other",
        expected_tags=[],
        expected_hidden=("c_other", "c_src0", "c_src2", "c_src"),
        check_faces_target=("f2", "f3", "f4", "f8", "f11"),
    )
    _assert_converges(
        "Pre_eff_hop_direct_name_c_src2_bob_beats_c_src0_zero",
        [
            [
                DeltaOp("pe_1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src0", "personName": "Zero"}),
                DeltaOp("pe_2", "d1", 110, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("pe_3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_tgt"}),
                DeltaOp("pe_4", "d1", 150, "FACE_MERGE", {"sourceClusterUuid": "c_src", "targetClusterUuid": "c_tgt"}),
            ],
            [
                DeltaOp("pe_5", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
                DeltaOp("pe_6", "d2", 130, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_src"}),
            ],
        ],
        target_cu="c_tgt",
        expected_name="Bob",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_src"),
        check_faces_target=("f2", "f3", "f4", "f11"),
    )

    # 4. Challenger Bug 4: equal-(ts, dev) merge edges opId tie-breaking (Adv_H48 + legacy backward compat) & post-merge status (Adv_H49a)
    _assert_converges(
        "Adv_H48_equal_ts_merge_edges_140",
        [
            [
                DeltaOp("op1", "d1", 100, "PERSON_NAME_SET", {"clusterUuid": "c_src2", "personName": "Bob"}),
                DeltaOp("op2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src2", "targetClusterUuid": "c_tgt"}),
                DeltaOp("op3", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
            ],
            [
                DeltaOp("op0", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name="Bob",
        expected_tags=[],
        expected_hidden=("c_src0", "c_src2", "c_tgt"),
        check_faces_target=("f2", "f3", "f4", "f11"),
    )
    _assert_converges(
        "Adv_H49a_stale_remerge_c_src2_hide145_after_105_c_src_active",
        [
            [
                DeltaOp("h49_1", "d1", 105, "PERSON_HIDE", {"clusterUuid": "c_src", "hidden": False}),
                DeltaOp("h49_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h49_3", "d1", 145, "PERSON_HIDE", {"clusterUuid": "c_src2", "hidden": True}),
            ],
            [
                DeltaOp("h49_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_status="HIDDEN",
        expected_hidden=("c_src0", "c_src2"),
        strip_merge_op_ids_after_batch0=True,
    )
    _assert_converges(
        "Adv_H49a_stale_remerge_c_src2_unhide145_after_105_c_src_hidden",
        [
            [
                DeltaOp("h49u_1", "d1", 105, "PERSON_HIDE", {"clusterUuid": "c_src", "hidden": True}),
                DeltaOp("h49u_2", "d1", 140, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src"}),
                DeltaOp("h49u_3", "d1", 145, "PERSON_HIDE", {"clusterUuid": "c_src2", "hidden": False}),
            ],
            [
                DeltaOp("h49u_4", "d2", 120, "FACE_MERGE", {"sourceClusterUuid": "c_src0", "targetClusterUuid": "c_src2"}),
            ],
        ],
        target_cu="c_src",
        expected_name=None,
        expected_tags=[],
        expected_status="ACTIVE",
        expected_hidden=("c_src0", "c_src2"),
    )
