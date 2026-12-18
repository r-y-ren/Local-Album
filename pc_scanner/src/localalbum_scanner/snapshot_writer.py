"""Atomic sharded NDJSON snapshot writer for `.localalbum/snapshots/`."""

from __future__ import annotations

import hashlib
import json
import re
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Callable, Iterable, Mapping, Sequence

from localalbum_scanner.protocol import (
    MANIFEST_CURRENT_JSON_REL,
    MODELS_DIR_REL,
    PROTOCOL_VERSION,
    SNAPSHOTS_DIR_REL,
    STAGING_DIR_REL,
    THUMBS_DIR_REL,
    SnapshotManifest,
    SnapshotShard,
    _validate_library_id,
    normalize_rel_path,
)
from localalbum_scanner.transport import StorageTransport, TransportError

DEFAULT_MAX_SHARD_BYTES = 64 * 1024 * 1024  # 64 MiB
_TASK_ID_RE = re.compile(r"^[A-Za-z0-9_-]+$")
_VERSION_RE = re.compile(r"^v_(\d+)_(\d+)$")

SNAPSHOT_TABLE_NAMES: tuple[str, ...] = (
    "media",
    "faces",
    "embeddings",
    "video_segment_embeddings",
    "fts",
    "analysis_state",
    "feature_store",
    "face_cluster_meta",
    "face_cluster_prototypes",
    "face_cluster_tags",
    "custom_albums",
    "custom_album_media",
    "user_tags",
    "media_tag_refs",
    "deletion_tombstones",
)


@dataclass(frozen=True)
class SnapshotPayload:
    """In-memory snapshot dataset covering all BackupContract portable tables."""

    library_id: str
    media: Sequence[dict[str, Any]] = ()
    faces: Sequence[dict[str, Any]] = ()
    embeddings: Sequence[dict[str, Any]] = ()
    video_segment_embeddings: Sequence[dict[str, Any]] = ()
    fts: Sequence[dict[str, Any]] = ()
    analysis_state: Sequence[dict[str, Any]] = ()
    feature_store: Sequence[dict[str, Any]] = ()
    face_cluster_meta: Sequence[dict[str, Any]] = ()
    face_cluster_prototypes: Sequence[dict[str, Any]] = ()
    face_cluster_tags: Sequence[dict[str, Any]] = ()
    custom_albums: Sequence[dict[str, Any]] = ()
    custom_album_media: Sequence[dict[str, Any]] = ()
    user_tags: Sequence[dict[str, Any]] = ()
    media_tag_refs: Sequence[dict[str, Any]] = ()
    deletion_tombstones: Sequence[dict[str, Any]] = ()
    spaces: Sequence[str] = ()
    compacted_patches: Sequence[str] = ()
    compacted_delta_offsets: dict[str, int] = field(default_factory=dict)

    def __post_init__(self) -> None:
        _validate_library_id(self.library_id)

    def table_rows(self, table_name: str) -> Sequence[dict[str, Any]]:
        if table_name not in SNAPSHOT_TABLE_NAMES:
            raise KeyError(f"Unknown snapshot table {table_name!r}")
        return getattr(self, table_name)


def _encode_ndjson_line(record: dict[str, Any]) -> bytes:
    return (json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")


def _parse_version_tuple(version: str | None) -> tuple[int, int] | None:
    if not version:
        return None
    m = _VERSION_RE.fullmatch(version.strip())
    if not m:
        return None
    return int(m.group(1)), int(m.group(2))


def _extract_shard_snapshot_versions(shards: Sequence[SnapshotShard]) -> set[str]:
    versions: set[str] = set()
    prefix = f"{SNAPSHOTS_DIR_REL}/"
    for shard in shards:
        rel = str(shard.relPath or "")
        if not rel.startswith(prefix):
            continue
        rest = rel[len(prefix) :]
        if "/" not in rest:
            continue
        ver_dir = rest.split("/", 1)[0]
        if _VERSION_RE.fullmatch(ver_dir):
            versions.add(ver_dir)
    return versions


class SnapshotWriter:
    """Stages NDJSON shards in `.staging/<taskId>`, verifies checksums, and swaps manifest last."""

    def __init__(
        self,
        transport: StorageTransport,
        *,
        max_shard_bytes: int = DEFAULT_MAX_SHARD_BYTES,
        now_ms_fn: Callable[[], int] | None = None,
        keep_previous_snapshots: int = 2,
    ) -> None:
        if isinstance(max_shard_bytes, bool) or not isinstance(max_shard_bytes, int) or max_shard_bytes <= 0:
            raise ValueError(f"max_shard_bytes must be > 0, got {max_shard_bytes!r}")
        if isinstance(keep_previous_snapshots, bool) or not isinstance(keep_previous_snapshots, int) or keep_previous_snapshots < 0:
            raise ValueError(f"keep_previous_snapshots must be >= 0, got {keep_previous_snapshots!r}")
        self._transport = transport
        self._max_shard_bytes = max_shard_bytes
        self._now_ms_fn = now_ms_fn or (lambda: int(time.time() * 1000))
        self._keep_previous_snapshots = keep_previous_snapshots

    def _serialize_table_shards(
        self,
        table_name: str,
        rows: Sequence[dict[str, Any]],
    ) -> list[tuple[str, bytes, int]]:
        if not rows:
            return [(f"{table_name}.ndjson", b"", 0)]

        encoded_lines = [_encode_ndjson_line(row) for row in rows]
        total_size = sum(len(line) for line in encoded_lines)
        if total_size <= self._max_shard_bytes:
            return [(f"{table_name}.ndjson", b"".join(encoded_lines), len(rows))]

        chunks: list[tuple[bytes, int]] = []
        buf: list[bytes] = []
        buf_size = 0
        buf_count = 0
        for line in encoded_lines:
            if buf and (buf_size + len(line) > self._max_shard_bytes):
                chunks.append((b"".join(buf), buf_count))
                buf = [line]
                buf_size = len(line)
                buf_count = 1
            else:
                buf.append(line)
                buf_size += len(line)
                buf_count += 1
        if buf:
            chunks.append((b"".join(buf), buf_count))

        return [
            (f"{table_name}_{idx:03d}.ndjson", data, count)
            for idx, (data, count) in enumerate(chunks, start=1)
        ]

    def _read_existing_manifest(self) -> SnapshotManifest | None:
        if not self._transport.exists(MANIFEST_CURRENT_JSON_REL):
            return None
        try:
            raw = self._transport.read_bytes(MANIFEST_CURRENT_JSON_REL)
            return SnapshotManifest.from_json(raw.decode("utf-8"))
        except Exception:
            return None

    def _next_version(
        self,
        now_ms: int,
        prev_manifest: SnapshotManifest | None,
    ) -> tuple[int, str]:
        prev_tuple = _parse_version_tuple(prev_manifest.snapshotVersion) if prev_manifest else None
        if prev_tuple is None:
            return now_ms, f"v_{now_ms}_0001"
        prev_ts, prev_seq = prev_tuple
        if now_ms < prev_ts:
            eff_ts = prev_ts
            seq = prev_seq + 1
        elif now_ms == prev_ts:
            eff_ts = now_ms
            seq = prev_seq + 1
        else:
            eff_ts = now_ms
            seq = 1
        return eff_ts, f"v_{eff_ts}_{seq:04d}"

    def _prune_old_snapshots(
        self,
        current_version: str,
        *,
        protected_versions: set[str] | None = None,
    ) -> None:
        try:
            files = self._transport.list_rel_files(SNAPSHOTS_DIR_REL, recursive=True)
        except Exception:
            return
        versions: set[str] = set()
        prefix = f"{SNAPSHOTS_DIR_REL}/"
        for rel in files:
            if not rel.startswith(prefix):
                continue
            rest = rel[len(prefix) :]
            if "/" not in rest:
                continue
            ver_dir = rest.split("/", 1)[0]
            if _VERSION_RE.fullmatch(ver_dir) and ver_dir != current_version:
                versions.add(ver_dir)

        if len(versions) <= self._keep_previous_snapshots:
            return

        sorted_versions = sorted(
            versions,
            key=lambda v: _parse_version_tuple(v) or (0, 0),
            reverse=True,
        )
        protected: set[str] = set(protected_versions or ())
        protected.add(current_version)
        for kept_ver in sorted_versions[: self._keep_previous_snapshots]:
            try:
                raw_m = self._transport.read_bytes(f"{SNAPSHOTS_DIR_REL}/{kept_ver}/manifest.json")
                kept_manifest = SnapshotManifest.from_json(raw_m.decode("utf-8"))
                protected.update(_extract_shard_snapshot_versions(kept_manifest.shards))
            except Exception:
                pass

        for stale in sorted_versions[self._keep_previous_snapshots :]:
            if stale in protected:
                continue
            try:
                self._transport.delete_tree(f"{SNAPSHOTS_DIR_REL}/{stale}")
            except Exception:
                pass

    def _try_reuse_table_shards(
        self,
        table_name: str,
        baseline_manifest: SnapshotManifest | None,
    ) -> list[SnapshotShard] | None:
        if baseline_manifest is None:
            return None
        prev_shards = [s for s in baseline_manifest.shards if s.name == table_name]
        if not prev_shards:
            return None
        for shard in prev_shards:
            st = self._transport.stat(shard.relPath)
            if st is None or getattr(st, "is_dir", False) or getattr(st, "size", -1) != shard.byteSize:
                return None
        return list(prev_shards)

    def _write_table_shards_streaming(
        self,
        table_name: str,
        rows: Iterable[dict[str, Any]],
        *,
        staging_dir_rel: str,
        final_dir_rel: str,
    ) -> list[SnapshotShard]:
        """Write NDJSON shards incrementally so peak RAM stays <= one shard (~64 MiB)."""
        written: list[SnapshotShard] = []
        buf: list[bytes] = []
        buf_size = 0
        buf_count = 0
        shard_idx = 0

        def _flush(filename: str, data_bytes: bytes, record_count: int) -> None:
            staged_rel = f"{staging_dir_rel}/{filename}"
            final_rel = f"{final_dir_rel}/{filename}"
            self._transport.write_bytes_atomic(staged_rel, data_bytes)
            digest = hashlib.sha256(data_bytes).hexdigest()
            written.append(
                SnapshotShard(
                    name=table_name,
                    relPath=final_rel,
                    sha256=digest,
                    byteSize=len(data_bytes),
                    recordCount=record_count,
                )
            )

        for row in rows:
            line = _encode_ndjson_line(row)
            if buf and (buf_size + len(line) > self._max_shard_bytes):
                shard_idx += 1
                data_bytes = b"".join(buf)
                buf.clear()
                _flush(f"{table_name}_{shard_idx:03d}.ndjson", data_bytes, buf_count)
                buf = [line]
                buf_size = len(line)
                buf_count = 1
            else:
                buf.append(line)
                buf_size += len(line)
                buf_count += 1

        if shard_idx == 0:
            data_bytes = b"".join(buf) if buf else b""
            _flush(f"{table_name}.ndjson", data_bytes, buf_count)
        else:
            shard_idx += 1
            data_bytes = b"".join(buf)
            buf.clear()
            _flush(f"{table_name}_{shard_idx:03d}.ndjson", data_bytes, buf_count)

        return written

    def _verify_shard_checksum(self, shard: SnapshotShard) -> None:
        """Verify shard byte size and SHA-256 via streaming read when local and non-overridden."""
        from localalbum_scanner.transport import LocalFsTransport

        local_path = (
            self._transport.resolve_local_read_path(shard.relPath)
            if type(self._transport).read_bytes is LocalFsTransport.read_bytes
            else None
        )
        if local_path is not None:
            hasher = hashlib.sha256()
            total_size = 0
            with open(local_path, "rb") as fh:
                while True:
                    chunk = fh.read(1_048_576)
                    if not chunk:
                        break
                    total_size += len(chunk)
                    hasher.update(chunk)
            if total_size != shard.byteSize:
                raise TransportError(
                    f"Shard size mismatch for {shard.relPath}: expected {shard.byteSize}, got {total_size}"
                )
            if hasher.hexdigest() != shard.sha256:
                raise TransportError(f"Shard SHA-256 mismatch for {shard.relPath}")
            return

        actual_bytes = self._transport.read_bytes(shard.relPath)
        if len(actual_bytes) != shard.byteSize:
            raise TransportError(
                f"Shard size mismatch for {shard.relPath}: expected {shard.byteSize}, got {len(actual_bytes)}"
            )
        if hashlib.sha256(actual_bytes).hexdigest() != shard.sha256:
            raise TransportError(f"Shard SHA-256 mismatch for {shard.relPath}")

    def publish_atomic(
        self,
        payload: SnapshotPayload,
        *,
        task_id: str | None = None,
        thumbs: Mapping[str, bytes] | None = None,
        text_packages: Mapping[str, bytes] | None = None,
        prev_manifest: SnapshotManifest | None = None,
        on_progress: Callable[[str, int, int], None] | None = None,
        reuse_unchanged_tables: Iterable[str] | None = None,
    ) -> SnapshotManifest:
        tid = uuid.uuid4().hex if task_id is None else task_id
        if not isinstance(tid, str) or not _TASK_ID_RE.fullmatch(tid):
            raise ValueError(f"Invalid task_id {tid!r}: must match ^[A-Za-z0-9_-]+$")

        baseline_manifest = prev_manifest if prev_manifest is not None else self._read_existing_manifest()
        now_ms = int(self._now_ms_fn())
        eff_ts, snapshot_version = self._next_version(now_ms, baseline_manifest)

        staging_dir_rel = f"{STAGING_DIR_REL}/{tid}"
        final_dir_rel = f"{SNAPSHOTS_DIR_REL}/{snapshot_version}"

        moved_to_final = False
        try:
            self._transport.makedirs(SNAPSHOTS_DIR_REL)
            self._transport.makedirs(STAGING_DIR_REL)

            if thumbs:
                for raw_rel, data in thumbs.items():
                    norm_rel = normalize_rel_path(raw_rel)
                    if not norm_rel.startswith(f"{THUMBS_DIR_REL}/"):
                        raise ValueError(f"Thumbnail path must reside under {THUMBS_DIR_REL}/: {raw_rel!r}")
                    self._transport.write_bytes_atomic(norm_rel, data)

            if text_packages:
                for raw_rel, data in text_packages.items():
                    norm_rel = normalize_rel_path(raw_rel)
                    if not norm_rel.startswith(f"{MODELS_DIR_REL}/"):
                        raise ValueError(f"Text package path must reside under {MODELS_DIR_REL}/: {raw_rel!r}")
                    self._transport.write_bytes_atomic(norm_rel, data)

            self._transport.makedirs(staging_dir_rel)

            shards: list[SnapshotShard] = []
            written_shards: list[SnapshotShard] = []
            reusable_set = set(reuse_unchanged_tables or ())
            total_tables = len(SNAPSHOT_TABLE_NAMES)
            for table_idx, table_name in enumerate(SNAPSHOT_TABLE_NAMES, start=1):
                if on_progress is not None:
                    on_progress("writing_shards", table_idx, total_tables)
                if table_name in reusable_set:
                    reused = self._try_reuse_table_shards(table_name, baseline_manifest)
                    if reused is not None:
                        shards.extend(reused)
                        continue
                rows = payload.table_rows(table_name)
                new_shards = self._write_table_shards_streaming(
                    table_name,
                    rows,
                    staging_dir_rel=staging_dir_rel,
                    final_dir_rel=final_dir_rel,
                )
                shards.extend(new_shards)
                written_shards.extend(new_shards)

            self._transport.rename_atomic(staging_dir_rel, final_dir_rel)
            moved_to_final = True

            # Fail-closed verification on disk before swapping manifest.current.json
            total_shards = len(written_shards)
            for shard_idx, shard in enumerate(written_shards, start=1):
                if on_progress is not None:
                    on_progress("verifying_shards", shard_idx, total_shards)
                self._verify_shard_checksum(shard)

            manifest = SnapshotManifest(
                libraryId=payload.library_id,
                snapshotVersion=snapshot_version,
                snapshotDir=final_dir_rel,
                createdAtMs=eff_ts,
                formatVersion=PROTOCOL_VERSION,
                mediaCount=len(payload.media),
                shards=shards,
                spaces=list(dict.fromkeys(str(s) for s in payload.spaces if str(s).strip())),
                compactedPatches=list(payload.compacted_patches),
                compactedDeltaOffsets=dict(payload.compacted_delta_offsets),
            )

            self._transport.write_bytes_atomic(
                f"{final_dir_rel}/manifest.json",
                manifest.to_json().encode("utf-8"),
            )
            self._transport.write_bytes_atomic(
                MANIFEST_CURRENT_JSON_REL,
                manifest.to_json().encode("utf-8"),
            )
        except BaseException:
            try:
                self._transport.delete_tree(staging_dir_rel)
            except Exception:
                pass
            if moved_to_final:
                try:
                    self._transport.delete_tree(final_dir_rel)
                except Exception:
                    pass
            raise

        self._prune_old_snapshots(
            snapshot_version,
            protected_versions=_extract_shard_snapshot_versions(shards),
        )
        return manifest
