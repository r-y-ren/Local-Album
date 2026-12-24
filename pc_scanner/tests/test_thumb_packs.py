"""Tests for LSM immutable thumbnail packfiles (`.tpack + .tidx`) and OpenWrt converter."""

from __future__ import annotations

import io
import json
import subprocess
from pathlib import Path

from PIL import Image

from localalbum_scanner.cli import (
    _ensure_library_metadata,
    run_pack_thumbs_command,
    run_scan_command,
)
from localalbum_scanner.pipeline import (
    FaceDetection,
    PipelineBackends,
    SceneResult,
)
from localalbum_scanner.protocol import (
    MANIFEST_CURRENT_JSON_REL,
    THUMBS_PACKS_MANIFEST_REL,
    SnapshotManifest,
    SnapshotShard,
    thumb_rel_path,
)
from localalbum_scanner.thumb_packs import (
    IncrementalThumbPackWriter,
    load_packed_keys,
    load_thumb_pack_manifest,
    pack_existing_thumbs,
    parse_tidx,
    read_entry_from_packs,
)
from localalbum_scanner.transport import LocalFsTransport


def _make_jpeg_bytes(color: tuple[int, int, int] = (20, 120, 220), size: tuple[int, int] = (64, 64)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, format="JPEG", quality=85)
    return buf.getvalue()


def _make_webp_bytes(color: tuple[int, int, int], size: tuple[int, int] = (32, 32)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, format="WEBP", quality=80)
    return buf.getvalue()


def test_incremental_writer_flushes_preserves_old_packs_and_shadows_lsm(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    k1 = "1" * 64
    k2 = "2" * 64
    k3 = "3" * 64
    fk1 = "a" * 64
    b1_old = b"RIFF" + b"A" * 200
    b2 = b"RIFF" + b"B" * 200
    b3 = b"RIFF" + b"C" * 200
    b1_new = b"RIFF" + b"Z" * 210
    bf1 = b"RIFF" + b"F" * 100

    ticks = iter([1000, 1001, 1002, 2000, 2001, 2002])
    writer = IncrementalThumbPackWriter(
        transport,
        "lib-test",
        target_pack_bytes=350,
        now_ms_fn=lambda: next(ticks),
    )
    writer.add("faces", fk1, bf1, captured_at_ms=0)
    writer.add("grid", k1, b1_old, captured_at_ms=100)
    writer.add("grid", k2, b2, captured_at_ms=200)
    writer.add("grid", k3, b3, captured_at_ms=300)
    m1 = writer.flush_and_publish()
    assert m1 is not None
    assert m1.packs[0].kind == "faces"
    assert any(p.kind == "grid" for p in m1.packs)
    old_grid_packs = [(p.packId, p.packSha256) for p in m1.packs if p.kind == "grid"]
    assert len(old_grid_packs) >= 2

    assert read_entry_from_packs(transport, m1, "faces", fk1) == bf1
    assert read_entry_from_packs(transport, m1, "grid", k1) == b1_old
    assert read_entry_from_packs(transport, m1, "grid", k3) == b3

    # Second incremental write updates k1 without rewriting old pack segments.
    writer2 = IncrementalThumbPackWriter(
        transport,
        "lib-test",
        target_pack_bytes=1024 * 1024,
        now_ms_fn=lambda: next(ticks),
    )
    writer2.add("grid", k1, b1_new, captured_at_ms=999)
    m2 = writer2.flush_and_publish()
    assert m2 is not None
    new_grid_packs = [(p.packId, p.packSha256) for p in m2.packs if p.kind == "grid"]
    for old_pair in old_grid_packs:
        assert old_pair in new_grid_packs
    # Newest L0 segment shadows older segment for k1.
    assert read_entry_from_packs(transport, m2, "grid", k1) == b1_new
    assert read_entry_from_packs(transport, m2, "grid", k2) == b2


def test_pack_existing_thumbs_compacts_dead_entries_and_prunes_loose_safely(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    keys = [f"{i:064x}" for i in range(1, 5)]
    for i, k in enumerate(keys):
        transport.write_bytes_atomic(thumb_rel_path("grid", k), _make_webp_bytes((i * 50, 10, 10)))
        transport.write_bytes_atomic(thumb_rel_path("preview", k), _make_webp_bytes((10, i * 50, 10)))
    fk = "f" * 64
    face_bytes = _make_webp_bytes((10, 10, 200))
    transport.write_bytes_atomic(thumb_rel_path("faces", fk), face_bytes)

    m1 = pack_existing_thumbs(
        transport,
        "lib-compact",
        target_pack_bytes=1024 * 1024,
        media_captured_at_by_key={k: (i + 1) * 1000 for i, k in enumerate(keys)},
        prune_loose=False,
    )
    assert len(m1.packs) == 2
    assert m1.packs[0].kind == "faces"
    assert m1.packs[1].kind == "grid"
    grid_rows = parse_tidx(transport.read_bytes(m1.packs[1].idxRelPath))
    assert [r[0] for r in grid_rows] == list(reversed(keys))

    # Mark 2 of 4 grid keys dead (50% > 25% threshold) -> compaction rebuilds and drops dead entries.
    m2 = pack_existing_thumbs(
        transport,
        "lib-compact",
        active_media_keys={keys[2], keys[3]},
        active_face_keys={fk},
        media_captured_at_by_key={k: (i + 1) * 1000 for i, k in enumerate(keys)},
        prune_loose=True,
    )
    packed_after = load_packed_keys(transport)
    assert packed_after["grid"] == {keys[2], keys[3]}
    assert packed_after["faces"] == {fk}
    assert read_entry_from_packs(transport, m2, "faces", fk) == face_bytes
    # Loose faces/grid pruned, preview untouched!
    assert not transport.exists(thumb_rel_path("grid", keys[0]))
    assert not transport.exists(thumb_rel_path("faces", fk))
    assert transport.exists(thumb_rel_path("preview", keys[0]))


def test_run_scan_command_writes_packs_and_pack_only_mode(tmp_path: Path) -> None:
    lib = tmp_path / "lib_scan"
    lib.mkdir()
    (lib / "a.jpg").write_bytes(_make_jpeg_bytes((200, 30, 30)))
    (lib / "b.jpg").write_bytes(_make_jpeg_bytes((30, 200, 30)))
    ws = tmp_path / "ws"
    ws.mkdir()

    class _DummyScene:
        provider_id = "test:scene"
        model_version = 1

        def classify_scenes(self, paths):
            return [SceneResult(scene_type="nature", labels=["tree"]) for _ in paths]

    class _DummyFace:
        provider_id = "test:face"
        model_version = 1

        def detect_faces(self, paths):
            return [
                [FaceDetection(box_norm=(0.1, 0.1, 0.5, 0.5), embedding=[1.0, 0.0], confidence=0.99)]
                for _ in paths
            ]

    run_scan_command(
        lib,
        mode="full",
        backends=PipelineBackends(scene=_DummyScene(), face=_DummyFace()),
        base_tmp=ws,
        pack_only_thumbs=True,
    )
    transport = LocalFsTransport(lib)
    assert transport.exists(THUMBS_PACKS_MANIFEST_REL)
    manifest = load_thumb_pack_manifest(transport)
    assert manifest is not None
    packed = load_packed_keys(transport)
    assert len(packed["grid"]) == 2
    assert len(packed["faces"]) == 2
    # In --pack-only-thumbs mode, loose grid/faces files are NOT created, while preview IS created.
    for mk in packed["grid"]:
        assert not transport.exists(thumb_rel_path("grid", mk))
        assert transport.exists(thumb_rel_path("preview", mk))
    for fk in packed["faces"]:
        assert not transport.exists(thumb_rel_path("faces", fk))

    # Standalone pack-thumbs command works cleanly on already-packed library.
    summary = run_pack_thumbs_command(lib, rebuild=True)
    assert summary["entries"] == 4


def test_openwrt_pack_thumbs_script_cross_compatible_with_python_reader(tmp_path: Path) -> None:
    lib = tmp_path / "lib_openwrt"
    lib.mkdir()
    transport = LocalFsTransport(lib)
    meta = _ensure_library_metadata(transport, "OpenWrtLib")

    grid_keys = [
        ("1" * 64, 1000, (255, 0, 0)),
        ("2" * 64, 3000, (0, 255, 0)),
        ("3" * 64, 2000, (0, 0, 255)),
    ]
    face_keys = [
        ("a" * 64, (200, 200, 0)),
        ("b" * 64, (0, 200, 200)),
    ]

    expected_grid: dict[str, bytes] = {}
    media_lines: list[str] = []
    for mk, ts, color in grid_keys:
        payload = _make_webp_bytes(color)
        expected_grid[mk] = payload
        transport.write_bytes_atomic(thumb_rel_path("grid", mk), payload)
        media_lines.append(json.dumps({"mediaKey": mk, "capturedAtMs": ts}))

    expected_faces: dict[str, bytes] = {}
    for fk, color in face_keys:
        payload = _make_webp_bytes(color, size=(24, 24))
        expected_faces[fk] = payload
        transport.write_bytes_atomic(thumb_rel_path("faces", fk), payload)

    media_shard_rel = ".localalbum/snapshots/v_1_0001/media.ndjson"
    shard_bytes = ("\n".join(media_lines) + "\n").encode("utf-8")
    transport.write_bytes_atomic(media_shard_rel, shard_bytes)
    snap_manifest = SnapshotManifest(
        libraryId=meta.libraryId,
        snapshotVersion="v_1_0001",
        snapshotDir=".localalbum/snapshots/v_1_0001",
        createdAtMs=1,
        shards=[
            SnapshotShard(
                name="media",
                relPath=media_shard_rel,
                sha256="0" * 64,
                byteSize=len(shard_bytes),
                recordCount=len(media_lines),
            )
        ],
    )
    transport.write_bytes_atomic(MANIFEST_CURRENT_JSON_REL, snap_manifest.to_json().encode("utf-8"))

    script_path = Path(__file__).resolve().parents[2] / "scripts" / "openwrt_pack_thumbs.sh"
    proc = subprocess.run(
        ["sh", str(script_path), str(lib), "--target-mb", "1"],
        capture_output=True,
        text=True,
        check=True,
    )
    assert "Done:" in proc.stdout

    manifest = load_thumb_pack_manifest(transport)
    assert manifest is not None
    assert manifest.libraryId == meta.libraryId
    assert manifest.packs[0].kind == "faces"
    grid_packs = [p for p in manifest.packs if p.kind == "grid"]
    assert len(grid_packs) == 1

    # Verify newest-first ordering (3000 -> 2000 -> 1000).
    idx_rows = parse_tidx(transport.read_bytes(grid_packs[0].idxRelPath))
    assert [r[0] for r in idx_rows] == ["2" * 64, "3" * 64, "1" * 64]

    # Byte-for-byte identity across every single entry!
    for mk, expected_bytes in expected_grid.items():
        assert read_entry_from_packs(transport, manifest, "grid", mk) == expected_bytes
    for fk, expected_bytes in expected_faces.items():
        assert read_entry_from_packs(transport, manifest, "faces", fk) == expected_bytes


def test_openwrt_pack_thumbs_handles_spaces_and_missing_manifest(tmp_path: Path) -> None:
    lib = tmp_path / "lib openwrt space"
    lib.mkdir()
    transport = LocalFsTransport(lib)
    meta = _ensure_library_metadata(transport, "Space Lib")

    grid_keys = [
        ("4" * 64, (120, 40, 200)),
        ("5" * 64, (40, 200, 120)),
    ]
    face_keys = [
        ("c" * 64, (220, 180, 40)),
    ]
    expected_grid: dict[str, bytes] = {}
    for mk, color in grid_keys:
        payload = _make_webp_bytes(color)
        expected_grid[mk] = payload
        transport.write_bytes_atomic(thumb_rel_path("grid", mk), payload)
    expected_faces: dict[str, bytes] = {}
    for fk, color in face_keys:
        payload = _make_webp_bytes(color, size=(24, 24))
        expected_faces[fk] = payload
        transport.write_bytes_atomic(thumb_rel_path("faces", fk), payload)

    # No manifest.current.json written -> script must fall back gracefully.
    script_path = Path(__file__).resolve().parents[2] / "scripts" / "openwrt_pack_thumbs.sh"
    proc = subprocess.run(
        ["sh", str(script_path), str(lib), "--target-mb", "1"],
        capture_output=True,
        text=True,
        check=True,
    )
    assert "Done:" in proc.stdout

    manifest = load_thumb_pack_manifest(transport)
    assert manifest is not None
    assert manifest.libraryId == meta.libraryId
    assert manifest.packs[0].kind == "faces"
    for mk, expected_bytes in expected_grid.items():
        assert read_entry_from_packs(transport, manifest, "grid", mk) == expected_bytes
    for fk, expected_bytes in expected_faces.items():
        assert read_entry_from_packs(transport, manifest, "faces", fk) == expected_bytes


def test_openwrt_pack_thumbs_same_bucket_multi_file_offsets_exact(tmp_path: Path) -> None:
    lib = tmp_path / "lib_same_bucket"
    lib.mkdir()
    transport = LocalFsTransport(lib)
    meta = _ensure_library_metadata(transport, "SameBucketLib")

    # Place 6 distinct-sized WebP thumbnails inside the SAME b1 bucket ("aa") with mixed timestamps.
    items = [
        ("aa01" + "1" * 60, 1000, (255, 0, 0), (16, 16)),
        ("aaff" + "2" * 60, 6000, (0, 255, 0), (48, 32)),
        ("aa10" + "3" * 60, 3000, (0, 0, 255), (24, 40)),
        ("aa80" + "4" * 60, 5000, (255, 255, 0), (64, 64)),
        ("aa02" + "5" * 60, 2000, (255, 0, 255), (32, 20)),
        ("aafe" + "6" * 60, 4000, (0, 255, 255), (56, 28)),
    ]
    expected_grid: dict[str, bytes] = {}
    media_lines: list[str] = []
    for mk, ts, color, sz in items:
        payload = _make_webp_bytes(color, size=sz)
        expected_grid[mk] = payload
        transport.write_bytes_atomic(thumb_rel_path("grid", mk), payload)
        media_lines.append(json.dumps({"mediaKey": mk, "modifiedAtMs": ts}))

    media_shard_rel = ".localalbum/snapshots/v_1_0001/media.ndjson"
    shard_bytes = ("\n".join(media_lines) + "\n").encode("utf-8")
    transport.write_bytes_atomic(media_shard_rel, shard_bytes)
    snap_manifest = SnapshotManifest(
        libraryId=meta.libraryId,
        snapshotVersion="v_1_0001",
        snapshotDir=".localalbum/snapshots/v_1_0001",
        createdAtMs=1,
        shards=[
            SnapshotShard(
                name="media",
                relPath=media_shard_rel,
                sha256="0" * 64,
                byteSize=len(shard_bytes),
                recordCount=len(media_lines),
            )
        ],
    )
    transport.write_bytes_atomic(MANIFEST_CURRENT_JSON_REL, snap_manifest.to_json().encode("utf-8"))

    script_path = Path(__file__).resolve().parents[2] / "scripts" / "openwrt_pack_thumbs.sh"
    proc = subprocess.run(
        ["sh", str(script_path), str(lib), "--target-mb", "1"],
        capture_output=True,
        text=True,
        check=True,
    )
    assert "Done:" in proc.stdout

    manifest = load_thumb_pack_manifest(transport)
    assert manifest is not None
    grid_packs = [p for p in manifest.packs if p.kind == "grid"]
    assert len(grid_packs) == 1

    # Verify newest-first order inside .tidx (6000 -> 5000 -> 4000 -> 3000 -> 2000 -> 1000).
    idx_rows = parse_tidx(transport.read_bytes(grid_packs[0].idxRelPath))
    expected_order = [mk for mk, _ts, _c, _s in sorted(items, key=lambda r: (-r[1], r[0]))]
    assert [r[0] for r in idx_rows] == expected_order

    # Every single entry must match byte-for-byte (catches offset vs sort order mismatch).
    for mk, expected_bytes in expected_grid.items():
        actual = read_entry_from_packs(transport, manifest, "grid", mk)
        assert actual == expected_bytes, f"Mismatch for {mk}"
