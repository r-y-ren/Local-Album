from __future__ import annotations

import errno
import io
import os
import stat as stat_mod
import zipfile
from pathlib import Path
from typing import Any

import pytest

from localalbum_scanner.compactor import Compactor
from localalbum_scanner.lease import (
    LeaseConflictError,
    LeaseLostError,
    LeaseManager,
)
from localalbum_scanner.protocol import (
    DELTAS_DIR_REL,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    SCAN_LEASE_JSON_REL,
    SNAPSHOTS_DIR_REL,
    STAGING_DIR_REL,
    SnapshotManifest,
    thumb_rel_path,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import (
    LocalFsTransport,
    SmbTransport,
    TransportError,
    TransportReadOnlyError,
)


class _FakeSmbStat:
    def __init__(self, size: int, mtime: float, is_dir: bool) -> None:
        self.st_size = size
        self.st_mtime = mtime
        self.st_mode = (stat_mod.S_IFDIR | 0o755) if is_dir else (stat_mod.S_IFREG | 0o644)


class _FakeSmbDirEntry:
    def __init__(self, name: str, is_dir: bool) -> None:
        self.name = name
        self._is_dir = is_dir

    def is_dir(self) -> bool:
        return self._is_dir

    def is_file(self) -> bool:
        return not self._is_dir

    def is_symlink(self) -> bool:
        return False


class _FakeSmbFile:
    def __init__(self, fs: _FakeSmbClient, unc: str, mode: str) -> None:
        self._fs = fs
        self._unc = unc
        self._mode = mode
        if "r" in mode:
            data = self._fs._files[unc]
            self._buf = io.BytesIO(data)
        else:
            self._buf = io.BytesIO()

    def __enter__(self) -> _FakeSmbFile:
        return self

    def __exit__(self, exc_type: Any, exc_val: Any, exc_tb: Any) -> None:
        self.close()

    def seek(self, offset: int) -> int:
        return self._buf.seek(offset)

    def read(self, n: int = -1) -> bytes:
        return self._buf.read(n)

    def write(self, data: bytes) -> int:
        return self._buf.write(data)

    def flush(self) -> None:
        pass

    def close(self) -> None:
        if "w" in self._mode:
            self._fs._files[self._unc] = self._buf.getvalue()


class _FakeSmbClient:
    def __init__(self, prefix: str = r"\\nas\photos") -> None:
        self.prefix = prefix
        self._dirs: set[str] = {prefix}
        self._files: dict[str, bytes] = {}
        self.sessions: list[dict[str, Any]] = []

    def register_session(self, server: str, **kwargs: Any) -> None:
        self.sessions.append({"server": server, **kwargs})

    def makedirs(self, unc: str, exist_ok: bool = False) -> None:
        if unc in self._dirs and not exist_ok:
            raise FileExistsError(unc)
        cur = self.prefix
        self._dirs.add(cur)
        rest = unc[len(self.prefix) :].strip("\\")
        if not rest:
            return
        for part in rest.split("\\"):
            cur = f"{cur}\\{part}"
            self._dirs.add(cur)

    def stat(self, unc: str) -> _FakeSmbStat:
        if unc in self._dirs:
            return _FakeSmbStat(0, 1700000000.0, True)
        if unc in self._files:
            return _FakeSmbStat(len(self._files[unc]), 1700000000.0, False)
        raise FileNotFoundError(errno.ENOENT, "No such file", unc)

    def scandir(self, unc: str) -> list[_FakeSmbDirEntry]:
        if unc not in self._dirs:
            raise FileNotFoundError(errno.ENOENT, "No such dir", unc)
        prefix = unc + "\\"
        seen: dict[str, bool] = {}
        for d in self._dirs:
            if d.startswith(prefix):
                child = d[len(prefix) :].split("\\", 1)[0]
                if child:
                    seen[child] = True
        for f in self._files:
            if f.startswith(prefix):
                child = f[len(prefix) :].split("\\", 1)[0]
                if child and "\\" not in f[len(prefix) :]:
                    seen[child] = False
        return [_FakeSmbDirEntry(name, is_dir) for name, is_dir in sorted(seen.items())]

    def open_file(self, unc: str, mode: str = "rb") -> _FakeSmbFile:
        if "r" in mode and unc not in self._files:
            raise FileNotFoundError(errno.ENOENT, "No such file", unc)
        return _FakeSmbFile(self, unc, mode)

    def replace(self, src: str, dst: str) -> None:
        if src in self._files:
            self._files[dst] = self._files.pop(src)
            return
        if src in self._dirs:
            if dst in self._dirs or dst in self._files:
                raise FileExistsError(dst)
            src_prefix = src + "\\"
            moved_dirs = {d for d in self._dirs if d == src or d.startswith(src_prefix)}
            for d in moved_dirs:
                self._dirs.remove(d)
                self._dirs.add(dst + d[len(src) :])
            moved_files = [f for f in self._files if f.startswith(src_prefix)]
            for f in moved_files:
                self._files[dst + f[len(src) :]] = self._files.pop(f)
            return
        raise FileNotFoundError(src)

    def remove(self, unc: str) -> None:
        if unc not in self._files:
            raise FileNotFoundError(unc)
        del self._files[unc]

    def rmdir(self, unc: str) -> None:
        if unc not in self._dirs:
            raise FileNotFoundError(unc)
        self._dirs.remove(unc)


def test_local_fs_transport_confinement_read_only_and_streaming(tmp_path: Path) -> None:
    lib_root = tmp_path / "lib"
    lib_root.mkdir()
    outside = tmp_path / "secret.txt"
    outside.write_text("top-secret", encoding="utf-8")

    transport = LocalFsTransport(lib_root)
    payload = b"0123456789" * 5000
    transport.write_bytes_atomic("2026/DCIM/photo.bin", payload)
    assert transport.exists("2026/DCIM/photo.bin")
    st = transport.stat("2026/DCIM/photo.bin")
    assert st is not None and st.size == len(payload) and not st.is_dir
    assert transport.read_bytes("2026/DCIM/photo.bin", offset=10, length=6) == b"012345"

    stream_dest = tmp_path / "ws" / "streamed.bin"
    copied = transport.stream_to_file("2026/DCIM/photo.bin", stream_dest, chunk_size=1024)
    assert copied == len(payload)
    assert stream_dest.read_bytes() == payload

    # Traversal and symlink escape confinement
    for bad in ("../secret.txt", "a\\b.txt", "a/../b.txt"):
        with pytest.raises(ValueError):
            transport.read_bytes(bad)

    escape_link = lib_root / "escape.txt"
    os.symlink(outside, escape_link)
    with pytest.raises(TransportError):
        transport.read_bytes("escape.txt")
    assert transport.list_rel_files() == ["2026/DCIM/photo.bin"]

    # Read-only enforcement
    ro = LocalFsTransport(lib_root, read_only=True)
    assert not ro.is_writable
    assert ro.read_bytes("2026/DCIM/photo.bin", 0, 4) == b"0123"
    with pytest.raises(TransportReadOnlyError):
        ro.write_bytes_atomic("new.txt", b"abc")
    with pytest.raises(TransportReadOnlyError):
        ro.rename_atomic("2026/DCIM/photo.bin", "2026/DCIM/moved.bin")
    with pytest.raises(TransportReadOnlyError):
        ro.delete_file("2026/DCIM/photo.bin")
    with pytest.raises(TransportReadOnlyError):
        ro.delete_tree("2026")


def test_smb_transport_unc_mapping_read_only_and_injectable_client(tmp_path: Path) -> None:
    fake_client = _FakeSmbClient(prefix=r"\\nas\photos\family")
    smb = SmbTransport(
        "nas",
        "photos",
        subdir="family",
        username="alice",
        password="secret-password",
        smb_client=fake_client,
    )
    assert smb.root_uri == "smb://nas:445/photos/family"
    smb.write_bytes_atomic(".localalbum/library.json", b'{"libraryId":"lib-smb"}')
    assert smb.exists(".localalbum/library.json")
    assert smb.read_bytes(".localalbum/library.json", offset=2, length=9) == b"libraryId"
    assert fake_client.sessions[0]["username"] == "alice"

    dest = tmp_path / "out.json"
    assert smb.stream_to_file(".localalbum/library.json", dest, chunk_size=4) == 23
    assert dest.read_bytes() == b'{"libraryId":"lib-smb"}'

    smb.makedirs(".localalbum/.staging/t1")
    smb.write_bytes_atomic(".localalbum/.staging/t1/media.ndjson", b"{}\n")
    smb.rename_atomic(".localalbum/.staging/t1", ".localalbum/snapshots/v_1_0001")
    assert smb.list_rel_files(".localalbum/snapshots") == [
        ".localalbum/snapshots/v_1_0001/media.ndjson"
    ]

    ro_smb = SmbTransport("nas", "photos", subdir="family", read_only=True, smb_client=fake_client)
    with pytest.raises(TransportReadOnlyError):
        ro_smb.write_bytes_atomic(".localalbum/test.txt", b"x")
    with pytest.raises(TransportReadOnlyError):
        ro_smb.delete_file(".localalbum/library.json")

    # Without smbprotocol installed and no injected client, _ensure_client fails clearly.
    no_client_smb = SmbTransport("nas", "photos")
    with pytest.raises(RuntimeError, match="smbprotocol"):
        no_client_smb.exists(".localalbum/library.json")


def test_lease_blocks_second_active_writer_and_reclaims_expired_lease(tmp_path: Path) -> None:
    transport = LocalFsTransport(tmp_path)
    clock = [1_000]
    mgr1 = LeaseManager(transport, ttl_ms=60_000, now_ms_fn=lambda: clock[0])
    mgr2 = LeaseManager(transport, ttl_ms=60_000, now_ms_fn=lambda: clock[0])

    lease1 = mgr1.acquire("INCREMENTAL", "pc-1", "Desktop", total_count=100, current_stage="semantic")
    assert lease1.leaseExpiresAtMs == 61_000

    # At exact boundary (now == leaseExpiresAtMs), lease is NOT expired yet.
    clock[0] = 61_000
    assert not mgr2.is_expired(lease1)
    with pytest.raises(LeaseConflictError) as exc_info:
        mgr2.acquire("FULL", "pc-2", "Laptop")
    assert exc_info.value.existing_lease.ownerDeviceId == "pc-1"

    # Heartbeat extends TTL and updates progress
    clock[0] = 30_000
    renewed = mgr1.heartbeat(progress=0.5, current_stage="face", processed_count=50)
    assert renewed.leaseExpiresAtMs == 90_000
    assert renewed.processedCount == 50

    # Once now > leaseExpiresAtMs, second writer reclaims cleanly
    clock[0] = 90_001
    assert mgr2.is_expired(renewed)
    lease2 = mgr2.acquire("FULL", "pc-2", "Laptop")
    assert lease2.ownerDeviceId == "pc-2"

    # Old writer detects loss and cannot delete new writer's lease
    with pytest.raises(LeaseLostError):
        mgr1.heartbeat(progress=0.9)
    assert mgr1.release() is False
    assert mgr2.read_current() is not None and mgr2.read_current().ownerDeviceId == "pc-2"

    # Context manager releases on exception
    with pytest.raises(RuntimeError):
        with mgr2.lease_session("COMPACT", "pc-2", "Laptop"):
            assert transport.exists(SCAN_LEASE_JSON_REL)
            raise RuntimeError("boom")
    assert not transport.exists(SCAN_LEASE_JSON_REL)


def test_atomic_snapshot_publish_survives_mid_staging_failure_without_touching_manifest(
    tmp_path: Path,
) -> None:
    transport = LocalFsTransport(tmp_path)
    clock = [1_700_000_000_000]
    writer = SnapshotWriter(transport, max_shard_bytes=120, now_ms_fn=lambda: clock[0])

    media_rows = [
        {"filePath": f"ext://lib-1/2026/img_{i:02d}.jpg", "mediaKey": f"{i:064x}", "syncTier": "PC_HIGH"}
        for i in range(4)
    ]
    key0 = f"{0:064x}"
    thumb_rel = thumb_rel_path("grid", key0)
    initial_payload = SnapshotPayload(
        library_id="lib-1",
        media=media_rows,
        spaces=["semantic:eva02:v1"],
    )
    m1 = writer.publish_atomic(
        initial_payload,
        task_id="task-init",
        thumbs={thumb_rel: b"RIFFWEBP"},
    )
    assert m1.snapshotVersion == "v_1700000000000_0001"
    # Multi-shard splitting occurred at line boundaries (120B limit for 4 rows)
    media_shards = [s for s in m1.shards if s.name == "media"]
    assert len(media_shards) >= 2
    assert sum(s.recordCount for s in media_shards) == 4
    assert transport.exists(thumb_rel)

    # Place uncompacted patch & delta
    patch_buf = io.BytesIO()
    with zipfile.ZipFile(patch_buf, "w") as zf:
        zf.writestr("media.ndjson", '{"filePath":"ext://lib-1/2026/new.jpg","syncTier":"MOBILE_FALLBACK"}\n')
    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/phone_p1.zip", patch_buf.getvalue())
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/phone.ndjson",
        '{"opId":"op1","deviceId":"phone","timestampMs":500,"opType":"FAVORITE","payload":{"filePath":"ext://lib-1/2026/img_00.jpg","isFavorite":true}}\n'.encode("utf-8"),
    )

    class _FailingSwapTransport(LocalFsTransport):
        def write_bytes_atomic(self, rel_path: str, data: bytes) -> None:
            if rel_path == MANIFEST_CURRENT_JSON_REL:
                raise OSError("simulated power drop before manifest swap")
            super().write_bytes_atomic(rel_path, data)

    failing_transport = _FailingSwapTransport(tmp_path)
    failing_writer = SnapshotWriter(failing_transport, max_shard_bytes=120, now_ms_fn=lambda: 1_700_000_001_000)
    compactor = Compactor(failing_transport, snapshot_writer=failing_writer)

    with pytest.raises(OSError, match="simulated power drop"):
        compactor.compact_and_publish(task_id="task-fail")

    # Staging dir and failed target snapshot dir must both be cleaned up
    assert transport.list_rel_files(STAGING_DIR_REL) == []
    assert not transport.exists(f"{SNAPSHOTS_DIR_REL}/v_1700000001000_0001")
    # manifest.current.json must still point to m1, and patches/deltas must remain intact
    current = SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8"))
    assert current == m1
    assert transport.exists(f"{PATCHES_DIR_REL}/phone_p1.zip")
    assert transport.exists(f"{DELTAS_DIR_REL}/phone.ndjson")

    # Also verify checksum corruption AFTER rename_atomic cleans up the partial target dir
    class _CorruptingReadTransport(LocalFsTransport):
        def read_bytes(self, rel_path: str, offset: int = 0, length: int | None = None) -> bytes:
            data = super().read_bytes(rel_path, offset=offset, length=length)
            if rel_path.startswith(f"{SNAPSHOTS_DIR_REL}/v_1700000002000_0001/media"):
                return b"corrupted"
            return data

    corrupt_transport = _CorruptingReadTransport(tmp_path)
    corrupt_writer = SnapshotWriter(corrupt_transport, max_shard_bytes=120, now_ms_fn=lambda: 1_700_000_002_000)
    with pytest.raises(TransportError, match="mismatch"):
        corrupt_writer.publish_atomic(initial_payload, task_id="task-corrupt", prev_manifest=m1)
    assert not transport.exists(f"{SNAPSHOTS_DIR_REL}/v_1700000002000_0001")
    assert SnapshotManifest.from_json(transport.read_bytes(MANIFEST_CURRENT_JSON_REL).decode("utf-8")) == m1


def test_local_fs_resolve_local_read_path_fast_write_and_streaming_progress(
    tmp_path: Path,
) -> None:
    transport = LocalFsTransport(tmp_path)
    assert transport.resolve_local_read_path("missing.jpg") is None
    transport.write_bytes_atomic("DCIM/no_fsync.jpg", b"abc123", fsync=False)
    resolved = transport.resolve_local_read_path("DCIM/no_fsync.jpg")
    assert resolved is not None and resolved.read_bytes() == b"abc123"

    media_rows = [
        {"filePath": f"ext://lib-1/2026/img_{i:02d}.jpg", "mediaKey": f"{i:064x}", "syncTier": "PC_HIGH"}
        for i in range(6)
    ]
    progress_events: list[tuple[str, int, int]] = []
    writer = SnapshotWriter(transport, max_shard_bytes=130, now_ms_fn=lambda: 1_700_000_010_000)
    manifest = writer.publish_atomic(
        SnapshotPayload(library_id="lib-1", media=media_rows, spaces=["sem:test"]),
        task_id="task-stream",
        on_progress=lambda stage, cur, tot: progress_events.append((stage, cur, tot)),
    )
    media_shards = [s for s in manifest.shards if s.name == "media"]
    assert len(media_shards) >= 2
    assert sum(s.recordCount for s in media_shards) == 6
    assert any(st == "writing_shards" for st, _, _ in progress_events)
    assert any(st == "verifying_shards" for st, _, _ in progress_events)


def test_smb_uri_parsing_guest_session_and_exclude_dir_stats(tmp_path: Path) -> None:
    from localalbum_scanner.protocol import validate_library_root_non_nested
    from localalbum_scanner.transport import (
        LocalFsTransport,
        SmbTransport,
        is_smb_uri,
        open_library_transport,
        parse_smb_uri,
    )

    assert is_smb_uri("smb://192.168.8.1/Renyxin7/Media/Gallery")
    assert not is_smb_uri(str(tmp_path))

    info = parse_smb_uri("smb://192.168.8.1/Renyxin7/Media/Gallery/")
    assert info["server"] == "192.168.8.1"
    assert info["port"] == 445
    assert info["share"] == "Renyxin7"
    assert info["subdir"] == "Media/Gallery"
    assert info["alias"] == "Gallery"
    assert info["normalized_uri"] == "smb://192.168.8.1/Renyxin7/Media/Gallery"

    validate_library_root_non_nested(
        "smb://192.168.8.1/Renyxin7/Media/Gallery",
        ["smb://192.168.8.1/OtherShare/Photos", str(tmp_path)],
    )
    with pytest.raises(ValueError):
        validate_library_root_non_nested(
            "smb://192.168.8.1/Renyxin7/Media/Gallery/Sub",
            ["smb://192.168.8.1/Renyxin7/Media/Gallery"],
        )

    opened_smb, alias = open_library_transport("smb://192.168.8.1/Renyxin7/Media/Gallery")
    assert isinstance(opened_smb, SmbTransport)
    assert alias == "Gallery"

    # Guest session fallback when mock register_session rejects require_signing kwarg
    reg_calls: list[dict] = []

    class _MockEntry:
        def __init__(self, name: str, is_dir: bool, size: int = 0) -> None:
            self.name = name
            self._is_dir = is_dir
            self._size = size
            from datetime import datetime, timezone

            self.smb_info = (
                None
                if is_dir
                else type(
                    "SmbInfo",
                    (),
                    {
                        "end_of_file": size,
                        "last_write_time": datetime(2025, 1, 2, tzinfo=timezone.utc),
                    },
                )()
            )

        def is_dir(self, follow_symlinks: bool = True) -> bool:
            return self._is_dir

        def is_file(self, follow_symlinks: bool = True) -> bool:
            return not self._is_dir

        def stat(self, follow_symlinks: bool = True):
            raise AssertionError("entry.stat() must NOT be called when entry.smb_info is populated")

    class _MockSmbClient:
        def register_session(self, server, username=None, password=None, port=445):
            reg_calls.append({"server": server, "username": username, "password": password, "port": port})

        def stat(self, unc):
            return type("S", (), {"st_size": 0, "st_mtime": 1700.0, "st_mode": 0o40755})()

        def scandir(self, unc):
            if unc.endswith("\\Gallery"):
                return [
                    _MockEntry(".localalbum", True),
                    _MockEntry("DCIM", True),
                    _MockEntry("top.jpg", False, 123),
                ]
            if unc.endswith("\\DCIM"):
                return [_MockEntry("photo.jpg", False, 456)]
            raise AssertionError(f"Should not recurse into excluded dir: {unc}")

    guest_smb = SmbTransport("192.168.8.1", "Renyxin7", "Media/Gallery", smb_client=_MockSmbClient())
    file_stats = guest_smb.list_rel_file_stats("", recursive=True, exclude_dir_names={".localalbum"})
    assert [(s.rel_path, s.size) for s in file_stats] == [("DCIM/photo.jpg", 456), ("top.jpg", 123)]
    assert reg_calls == [{"server": "192.168.8.1", "username": "guest", "password": "", "port": 445}]

    # LocalFsTransport directory exclusion check
    (tmp_path / ".localalbum" / "thumbs").mkdir(parents=True)
    (tmp_path / ".localalbum" / "thumbs" / "skip.webp").write_bytes(b"x")
    (tmp_path / "DCIM").mkdir()
    (tmp_path / "DCIM" / "keep.jpg").write_bytes(b"hello")
    lfs = LocalFsTransport(tmp_path)
    assert [s.rel_path for s in lfs.list_rel_file_stats("", exclude_dir_names={".localalbum"})] == ["DCIM/keep.jpg"]


def test_smb_transport_silences_protocol_logs_and_uses_1mb_chunk_default() -> None:
    import inspect
    import logging

    smb_logger = logging.getLogger("smbprotocol")
    client_logger = logging.getLogger("smbclient")
    prev_smb_lvl = smb_logger.level
    prev_cli_lvl = client_logger.level
    try:
        smb_logger.setLevel(logging.INFO)
        client_logger.setLevel(logging.INFO)
        client = type("_FakeClient", (), {"register_session": lambda *a, **k: None})()
        tr = SmbTransport("192.168.8.1", "Renyxin7", smb_client=client)
        tr._ensure_client()
        assert smb_logger.level == logging.WARNING
        assert client_logger.level == logging.WARNING
    finally:
        smb_logger.setLevel(prev_smb_lvl)
        client_logger.setLevel(prev_cli_lvl)

    sig = inspect.signature(SmbTransport.stream_to_file)
    assert sig.parameters["chunk_size"].default == 1_048_576


def test_snapshot_writer_reuses_unchanged_tables_and_protects_pruning(tmp_path: Path) -> None:
    class _SpyTransport(LocalFsTransport):
        def __init__(self, root: Path) -> None:
            super().__init__(root)
            self.writes: list[str] = []
            self.reads: list[str] = []

        def write_bytes_atomic(self, rel_path: str, data: bytes, *, fsync: bool = True) -> None:
            self.writes.append(rel_path)
            super().write_bytes_atomic(rel_path, data, fsync=fsync)

        def read_bytes(self, rel_path: str, offset: int = 0, length: int | None = None) -> bytes:
            self.reads.append(rel_path)
            return super().read_bytes(rel_path, offset=offset, length=length)

    spy = _SpyTransport(tmp_path)
    ts_box = [1_700_000_000_000]
    writer = SnapshotWriter(spy, keep_previous_snapshots=1, now_ms_fn=lambda: ts_box[0])

    media_rows = [{"filePath": "ext://lib-1/DCIM/a.jpg", "mediaKey": f"{1:064x}"}]
    face_rows = [{"filePath": "ext://lib-1/DCIM/a.jpg", "faceKey": "fk1"}]
    emb_rows = [{"filePath": "ext://lib-1/DCIM/a.jpg", "spaceId": "sem:v1"}]

    m1 = writer.publish_atomic(
        SnapshotPayload(library_id="lib-1", media=media_rows, faces=face_rows, embeddings=emb_rows, spaces=["sem:v1"]),
        task_id="t1",
    )
    m1_faces_shard = [s for s in m1.shards if s.name == "faces"][0]
    m1_emb_shard = [s for s in m1.shards if s.name == "embeddings"][0]

    spy.writes.clear()
    spy.reads.clear()
    ts_box[0] += 1000
    m2 = writer.publish_atomic(
        SnapshotPayload(library_id="lib-1", media=media_rows, faces=face_rows, embeddings=emb_rows, spaces=["sem:v1"]),
        task_id="t2",
        prev_manifest=m1,
        reuse_unchanged_tables={"faces", "embeddings"},
    )
    m2_faces_shard = [s for s in m2.shards if s.name == "faces"][0]
    m2_emb_shard = [s for s in m2.shards if s.name == "embeddings"][0]
    assert m2_faces_shard.relPath == m1_faces_shard.relPath
    assert m2_emb_shard.relPath == m1_emb_shard.relPath
    assert not any(
        w.endswith("/faces.ndjson") or w.endswith("/embeddings.ndjson")
        for w in spy.writes
    )
    assert any(w.endswith("/media.ndjson") for w in spy.writes)
    assert any(r == f"{m2.snapshotDir}/media.ndjson" for r in spy.reads)
    assert not any(r.endswith("/faces.ndjson") or r.endswith("/embeddings.ndjson") for r in spy.reads)

    # Publish m3, m4, m5 still reusing m1's faces shard -> m1 must NOT be pruned, while m2 and m3 ARE pruned!
    prev_m = m2
    for idx in range(3, 6):
        ts_box[0] += 1000
        prev_m = writer.publish_atomic(
            SnapshotPayload(library_id="lib-1", media=media_rows, faces=face_rows, embeddings=emb_rows, spaces=["sem:v1"]),
            task_id=f"t{idx}",
            prev_manifest=prev_m,
            reuse_unchanged_tables={"faces", "embeddings"},
        )
    assert spy.exists(m1_faces_shard.relPath)
    assert spy.exists(m1.snapshotDir)
    assert not spy.exists(m2.snapshotDir)
    assert not spy.exists(f"{SNAPSHOTS_DIR_REL}/v_1700000002000_0001")

    # Delete the referenced m1 faces shard file -> fail-closed fallback must rewrite faces into m6 cleanly
    assert spy.delete_file(m1_faces_shard.relPath) is True
    ts_box[0] += 1000
    m6 = writer.publish_atomic(
        SnapshotPayload(library_id="lib-1", media=media_rows, faces=face_rows, embeddings=emb_rows, spaces=["sem:v1"]),
        task_id="t6",
        prev_manifest=prev_m,
        reuse_unchanged_tables={"faces", "embeddings"},
    )
    m6_faces_shard = [s for s in m6.shards if s.name == "faces"][0]
    assert m6_faces_shard.relPath.startswith(f"{m6.snapshotDir}/")
    assert spy.exists(m6_faces_shard.relPath)


