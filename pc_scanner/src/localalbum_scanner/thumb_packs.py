"""LSM-style immutable thumbnail packfiles (`.tpack + .tidx`) for zero-unpack mobile sync."""

from __future__ import annotations

import hashlib
import logging
import re
import threading
import time
from collections.abc import Callable, Mapping, Sequence
from pathlib import Path
from typing import Any

from localalbum_scanner.protocol import (
    DEFAULT_THUMB_PACK_TARGET_BYTES,
    THUMB_PACK_IDX_HEADER,
    THUMB_PACK_MAGIC,
    THUMBS_DIR_REL,
    THUMBS_PACKS_DIR_REL,
    THUMBS_PACKS_MANIFEST_REL,
    ThumbPackEntry,
    ThumbPackManifest,
)
from localalbum_scanner.transport import StorageTransport, TransportError

logger = logging.getLogger(__name__)

_HEX_KEY_RE = re.compile(r"^[0-9a-f]+$")
_VALID_KINDS: tuple[str, ...] = ("faces", "grid")
_L0_COMPACT_THRESHOLD = 8
_DEAD_RATIO_COMPACT_THRESHOLD = 0.25


def _sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _normalize_key(raw_key: str) -> str:
    key = raw_key.strip().lower()
    if len(key) < 4 or not _HEX_KEY_RE.fullmatch(key):
        raise ValueError(f"Invalid thumbnail hex key: {raw_key!r}")
    return key


def _extract_key_from_loose_path(rel_path: str) -> str | None:
    name = rel_path.rsplit("/", 1)[-1]
    if not name.lower().endswith(".webp"):
        return None
    stem = name[:-5].strip().lower()
    if len(stem) >= 4 and _HEX_KEY_RE.fullmatch(stem):
        return stem
    return None


def parse_tidx(raw: bytes) -> list[tuple[str, int, int]]:
    """Parse a `# LATI 1` index file into `(key, offset, length)` tuples."""
    text = raw.decode("utf-8")
    lines = [line.rstrip("\r") for line in text.split("\n") if line.strip()]
    if not lines or lines[0].strip() != THUMB_PACK_IDX_HEADER.strip():
        raise ValueError("Invalid .tidx header; expected '# LATI 1'")
    entries: list[tuple[str, int, int]] = []
    min_offset = len(THUMB_PACK_MAGIC)
    for idx, line in enumerate(lines[1:], start=2):
        parts = line.split("\t")
        if len(parts) != 3:
            raise ValueError(f"Malformed .tidx row at line {idx}: {line!r}")
        key = _normalize_key(parts[0])
        offset = int(parts[1])
        length = int(parts[2])
        if offset < min_offset or length <= 0:
            raise ValueError(f"Invalid .tidx offset/length at line {idx}: offset={offset}, length={length}")
        entries.append((key, offset, length))
    return entries


def _encode_pack_segment(entries: Sequence[tuple[str, bytes]]) -> tuple[bytes, bytes]:
    pack_buf = bytearray(THUMB_PACK_MAGIC)
    idx_lines: list[str] = [THUMB_PACK_IDX_HEADER]
    offset = len(THUMB_PACK_MAGIC)
    for key, payload in entries:
        norm_key = _normalize_key(key)
        if not payload:
            continue
        pack_buf.extend(payload)
        length = len(payload)
        idx_lines.append(f"{norm_key}\t{offset}\t{length}\n")
        offset += length
    return bytes(pack_buf), "".join(idx_lines).encode("utf-8")


def _write_verified_pack(
    transport: StorageTransport,
    pack_id: str,
    kind: str,
    entries: Sequence[tuple[str, bytes]],
    newest_captured_at_ms: int,
) -> ThumbPackEntry:
    pack_bytes, idx_bytes = _encode_pack_segment(entries)
    pack_sha = _sha256_hex(pack_bytes)
    idx_sha = _sha256_hex(idx_bytes)
    pack_rel = f"{THUMBS_PACKS_DIR_REL}/{pack_id}.tpack"
    idx_rel = f"{THUMBS_PACKS_DIR_REL}/{pack_id}.tidx"
    transport.makedirs(THUMBS_PACKS_DIR_REL)
    transport.write_bytes_atomic(pack_rel, pack_bytes)
    transport.write_bytes_atomic(idx_rel, idx_bytes)

    pack_stat = transport.stat(pack_rel)
    if pack_stat is None or pack_stat.is_dir or pack_stat.size != len(pack_bytes):
        raise TransportError(f"Written pack size mismatch for {pack_rel}")
    idx_stat = transport.stat(idx_rel)
    if idx_stat is None or idx_stat.is_dir or idx_stat.size != len(idx_bytes):
        raise TransportError(f"Written idx size mismatch for {idx_rel}")

    return ThumbPackEntry(
        packId=pack_id,
        kind=kind,
        packRelPath=pack_rel,
        packSha256=pack_sha,
        packBytes=len(pack_bytes),
        idxRelPath=idx_rel,
        idxSha256=idx_sha,
        idxBytes=len(idx_bytes),
        entryCount=len(entries),
        newestCapturedAtMs=max(0, int(newest_captured_at_ms)),
    )


def load_thumb_pack_manifest(transport: StorageTransport) -> ThumbPackManifest | None:
    if not transport.exists(THUMBS_PACKS_MANIFEST_REL):
        return None
    try:
        raw = transport.read_bytes(THUMBS_PACKS_MANIFEST_REL)
        return ThumbPackManifest.from_json(raw.decode("utf-8"))
    except Exception:
        logger.warning("Failed to parse thumbnail pack manifest %s", THUMBS_PACKS_MANIFEST_REL, exc_info=True)
        return None


def _pack_files_intact(transport: StorageTransport, entry: ThumbPackEntry) -> bool:
    p_stat = transport.stat(entry.packRelPath)
    if p_stat is None or p_stat.is_dir or p_stat.size != entry.packBytes:
        return False
    i_stat = transport.stat(entry.idxRelPath)
    if i_stat is None or i_stat.is_dir or i_stat.size != entry.idxBytes:
        return False
    return True


def load_packed_keys(
    transport: StorageTransport,
    kind: str | None = None,
) -> dict[str, set[str]]:
    """Read manifest + `.tidx` files once, returning `{'faces': set(), 'grid': set()}`."""
    result: dict[str, set[str]] = {"faces": set(), "grid": set()}
    manifest = load_thumb_pack_manifest(transport)
    if manifest is None:
        return result
    for entry in manifest.packs:
        if kind is not None and entry.kind != kind:
            continue
        if not _pack_files_intact(transport, entry):
            continue
        try:
            idx_rows = parse_tidx(transport.read_bytes(entry.idxRelPath))
        except Exception:
            continue
        bucket = result.setdefault(entry.kind, set())
        for key, _offset, _length in idx_rows:
            bucket.add(key)
    return result


def read_entry_from_packs(
    transport: StorageTransport,
    manifest: ThumbPackManifest,
    kind: str,
    key: str,
) -> bytes | None:
    """Read `key` from matching `kind` packs in manifest order (first match = newest-first LSM)."""
    norm_key = _normalize_key(key)
    for entry in manifest.packs:
        if entry.kind != kind:
            continue
        try:
            rows = parse_tidx(transport.read_bytes(entry.idxRelPath))
        except Exception:
            continue
        for row_key, offset, length in rows:
            if row_key == norm_key:
                data = transport.read_bytes(entry.packRelPath, offset=offset, length=length)
                return data if len(data) == length else None
    return None


def _order_manifest_packs(packs: Sequence[ThumbPackEntry]) -> list[ThumbPackEntry]:
    faces = [p for p in packs if p.kind == "faces"]
    grid = [p for p in packs if p.kind == "grid"]
    return faces + grid


def _next_pack_version(now_ms: int, prev: ThumbPackManifest | None) -> str:
    if prev is None:
        return f"p_{now_ms}_0001"
    m = re.fullmatch(r"p_(\d+)_(\d+)", prev.packVersion.strip())
    if not m:
        return f"p_{now_ms}_0001"
    prev_ts, prev_seq = int(m.group(1)), int(m.group(2))
    if now_ms > prev_ts:
        return f"p_{now_ms}_0001"
    return f"p_{prev_ts}_{prev_seq + 1:04d}"


class IncrementalThumbPackWriter:
    """Thread-safe incremental writer flushing immutable `.tpack + .tidx` L0 segments."""

    def __init__(
        self,
        transport: StorageTransport,
        library_id: str,
        *,
        target_pack_bytes: int = DEFAULT_THUMB_PACK_TARGET_BYTES,
        now_ms_fn: Callable[[], int] | None = None,
    ) -> None:
        if target_pack_bytes <= 0:
            raise ValueError(f"target_pack_bytes must be > 0, got {target_pack_bytes}")
        self._transport = transport
        self._library_id = library_id
        self._target_pack_bytes = int(target_pack_bytes)
        self._now_ms_fn = now_ms_fn or (lambda: int(time.time() * 1000))
        self._lock = threading.Lock()
        self._buffers: dict[str, dict[str, tuple[bytes, int]]] = {"faces": {}, "grid": {}}
        self._buf_bytes: dict[str, int] = {"faces": 0, "grid": 0}
        self._flushed_packs: dict[str, list[ThumbPackEntry]] = {"faces": [], "grid": []}
        self._seq = 0
        self._dirty = False

    def add(self, kind: str, key: str, data: bytes, captured_at_ms: int = 0) -> None:
        if kind not in _VALID_KINDS or not data:
            return
        norm_key = _normalize_key(key)
        ts_val = max(0, int(captured_at_ms or 0))
        with self._lock:
            buf = self._buffers[kind]
            prev = buf.get(norm_key)
            if prev is not None:
                self._buf_bytes[kind] -= len(prev[0])
            buf[norm_key] = (bytes(data), ts_val)
            self._buf_bytes[kind] += len(data)
            self._dirty = True
            if self._buf_bytes[kind] >= self._target_pack_bytes:
                self._flush_kind_locked(kind)

    def _flush_kind_locked(self, kind: str) -> None:
        buf = self._buffers[kind]
        if not buf:
            return
        if kind == "grid":
            ordered_items = sorted(buf.items(), key=lambda kv: (-kv[1][1], kv[0]))
        else:
            ordered_items = sorted(buf.items(), key=lambda kv: kv[0])
        buf.clear()
        self._buf_bytes[kind] = 0

        entries = [(k, payload) for k, (payload, _ts) in ordered_items]
        newest_ts = max((_ts for _k, (_payload, _ts) in ordered_items), default=0)
        self._seq += 1
        now_ms = int(self._now_ms_fn())
        pack_id = f"{kind}_inc_{now_ms}_{self._seq:04d}"
        entry = _write_verified_pack(self._transport, pack_id, kind, entries, newest_ts)
        # Prepend newest flushed segment so later L0 segments shadow earlier ones in LSM order.
        self._flushed_packs[kind].insert(0, entry)

    def flush_and_publish(self) -> ThumbPackManifest | None:
        with self._lock:
            self._flush_kind_locked("faces")
            self._flush_kind_locked("grid")
            new_faces = list(self._flushed_packs["faces"])
            new_grid = list(self._flushed_packs["grid"])
            if not new_faces and not new_grid and not self._dirty:
                return load_thumb_pack_manifest(self._transport)
            self._flushed_packs["faces"].clear()
            self._flushed_packs["grid"].clear()
            self._dirty = False

        prev = load_thumb_pack_manifest(self._transport)
        if not new_faces and not new_grid:
            return prev

        existing_faces: list[ThumbPackEntry] = []
        existing_grid: list[ThumbPackEntry] = []
        if prev is not None:
            for p in prev.packs:
                if not _pack_files_intact(self._transport, p):
                    continue
                if p.kind == "faces":
                    existing_faces.append(p)
                else:
                    existing_grid.append(p)

        merged_packs = _order_manifest_packs(new_faces + existing_faces + new_grid + existing_grid)
        now_ms = int(self._now_ms_fn())
        manifest = ThumbPackManifest(
            libraryId=self._library_id,
            packVersion=_next_pack_version(now_ms, prev),
            createdAtMs=now_ms,
            packs=merged_packs,
        )
        self._transport.makedirs(THUMBS_PACKS_DIR_REL)
        self._transport.write_bytes_atomic(THUMBS_PACKS_MANIFEST_REL, manifest.to_json().encode("utf-8"))
        return manifest


def _split_and_write_packs(
    transport: StorageTransport,
    kind: str,
    ordered_items: Sequence[tuple[str, bytes, int]],
    *,
    prefix: str,
    target_pack_bytes: int,
) -> list[ThumbPackEntry]:
    if not ordered_items:
        return []
    written: list[ThumbPackEntry] = []
    chunk: list[tuple[str, bytes]] = []
    chunk_bytes = len(THUMB_PACK_MAGIC)
    chunk_newest_ts = 0
    seq = 0

    def _flush() -> None:
        nonlocal seq, chunk, chunk_bytes, chunk_newest_ts
        if not chunk:
            return
        seq += 1
        pack_id = f"{prefix}_{seq:04d}"
        written.append(_write_verified_pack(transport, pack_id, kind, chunk, chunk_newest_ts))
        chunk = []
        chunk_bytes = len(THUMB_PACK_MAGIC)
        chunk_newest_ts = 0

    for key, payload, ts_val in ordered_items:
        if not payload:
            continue
        if chunk and (chunk_bytes + len(payload) > target_pack_bytes):
            _flush()
        chunk.append((key, payload))
        chunk_bytes += len(payload)
        if ts_val > chunk_newest_ts:
            chunk_newest_ts = ts_val
    _flush()
    return written


def _verify_pack_on_disk(transport: StorageTransport, entry: ThumbPackEntry) -> None:
    p_data = transport.read_bytes(entry.packRelPath)
    if len(p_data) != entry.packBytes or not p_data.startswith(THUMB_PACK_MAGIC):
        raise TransportError(f"Pack integrity failure for {entry.packRelPath}")
    if _sha256_hex(p_data) != entry.packSha256:
        raise TransportError(f"Pack SHA-256 mismatch for {entry.packRelPath}")
    i_data = transport.read_bytes(entry.idxRelPath)
    if len(i_data) != entry.idxBytes:
        raise TransportError(f"Index size mismatch for {entry.idxRelPath}")
    if _sha256_hex(i_data) != entry.idxSha256:
        raise TransportError(f"Index SHA-256 mismatch for {entry.idxRelPath}")


def pack_existing_thumbs(
    transport: StorageTransport,
    library_id: str,
    *,
    target_pack_bytes: int = DEFAULT_THUMB_PACK_TARGET_BYTES,
    active_media_keys: set[str] | None = None,
    active_face_keys: set[str] | None = None,
    media_captured_at_by_key: Mapping[str, int] | None = None,
    force_rebuild: bool = False,
    prune_loose: bool = False,
    now_ms_fn: Callable[[], int] | None = None,
) -> ThumbPackManifest:
    """Absorb loose `.localalbum/thumbs/{faces,grid}/` files and compact L0 packs when needed."""
    clock = now_ms_fn or (lambda: int(time.time() * 1000))
    ts_by_key = {k.strip().lower(): max(0, int(v or 0)) for k, v in (media_captured_at_by_key or {}).items()}
    active_by_kind: dict[str, set[str] | None] = {
        "faces": {k.strip().lower() for k in active_face_keys} if active_face_keys is not None else None,
        "grid": {k.strip().lower() for k in active_media_keys} if active_media_keys is not None else None,
    }

    prev = load_thumb_pack_manifest(transport)
    intact_prev_packs: list[ThumbPackEntry] = []
    covered_keys: dict[str, set[str]] = {"faces": set(), "grid": set()}
    l0_count = 0
    total_entries = 0
    dead_entries = 0
    seen_for_dead: dict[str, set[str]] = {"faces": set(), "grid": set()}

    if prev is not None:
        for entry in prev.packs:
            if not _pack_files_intact(transport, entry):
                continue
            if "_inc_" in entry.packId:
                l0_count += 1
            try:
                rows = parse_tidx(transport.read_bytes(entry.idxRelPath))
            except Exception:
                continue
            intact_prev_packs.append(entry)
            active_set = active_by_kind[entry.kind]
            for row_key, _offset, _length in rows:
                total_entries += 1
                is_dup = row_key in seen_for_dead[entry.kind]
                seen_for_dead[entry.kind].add(row_key)
                covered_keys[entry.kind].add(row_key)
                if is_dup or (active_set is not None and row_key not in active_set):
                    dead_entries += 1

    dead_ratio = (dead_entries / float(total_entries)) if total_entries > 0 else 0.0
    need_compact = (
        force_rebuild
        or (prev is None)
        or (l0_count > _L0_COMPACT_THRESHOLD)
        or (total_entries > 0 and dead_ratio > _DEAD_RATIO_COMPACT_THRESHOLD)
    )

    loose_by_kind: dict[str, list[tuple[str, str]]] = {"faces": [], "grid": []}
    for kind in _VALID_KINDS:
        kind_dir = f"{THUMBS_DIR_REL}/{kind}"
        if not transport.exists(kind_dir):
            continue
        for rel in transport.list_rel_files(kind_dir, recursive=True):
            key = _extract_key_from_loose_path(rel)
            if key is None:
                continue
            loose_by_kind[kind].append((key, rel))

    now_ms = int(clock())
    obsolete_files: list[str] = []
    final_packs: list[ThumbPackEntry] = []

    if need_compact:
        # Rebuild clean newest-first L1 segments (newest-first precedence from existing packs, then loose).
        live_blobs: dict[str, dict[str, tuple[bytes, int]]] = {"faces": {}, "grid": {}}
        for entry in intact_prev_packs:
            active_set = active_by_kind[entry.kind]
            idx_rows = parse_tidx(transport.read_bytes(entry.idxRelPath))
            pack_raw = transport.read_bytes(entry.packRelPath)
            bucket = live_blobs[entry.kind]
            for row_key, offset, length in idx_rows:
                if row_key in bucket:
                    continue
                if active_set is not None and row_key not in active_set:
                    continue
                if offset + length <= len(pack_raw):
                    bucket[row_key] = (
                        pack_raw[offset : offset + length],
                        ts_by_key.get(row_key, 0) if entry.kind == "grid" else 0,
                    )

        for kind in _VALID_KINDS:
            active_set = active_by_kind[kind]
            bucket = live_blobs[kind]
            for key, rel in loose_by_kind[kind]:
                if key in bucket:
                    continue
                if active_set is not None and key not in active_set:
                    continue
                data = transport.read_bytes(rel)
                if data:
                    bucket[key] = (data, ts_by_key.get(key, 0) if kind == "grid" else 0)

        new_faces_items = [(k, v[0], 0) for k, v in sorted(live_blobs["faces"].items(), key=lambda kv: kv[0])]
        new_grid_items = [(k, v[0], v[1]) for k, v in sorted(live_blobs["grid"].items(), key=lambda kv: (-kv[1][1], kv[0]))]

        new_faces_packs = _split_and_write_packs(
            transport, "faces", new_faces_items, prefix=f"faces_l1_{now_ms}", target_pack_bytes=target_pack_bytes
        )
        new_grid_packs = _split_and_write_packs(
            transport, "grid", new_grid_items, prefix=f"grid_l1_{now_ms}", target_pack_bytes=target_pack_bytes
        )
        final_packs = _order_manifest_packs(new_faces_packs + new_grid_packs)
        for p in final_packs:
            _verify_pack_on_disk(transport, p)

        keep_rels = {p.packRelPath for p in final_packs} | {p.idxRelPath for p in final_packs}
        for old_entry in intact_prev_packs:
            if old_entry.packRelPath not in keep_rels:
                obsolete_files.append(old_entry.packRelPath)
            if old_entry.idxRelPath not in keep_rels:
                obsolete_files.append(old_entry.idxRelPath)
    else:
        # Incremental absorb: keep intact packs verbatim and only pack uncovered loose files.
        added_faces: list[ThumbPackEntry] = []
        added_grid: list[ThumbPackEntry] = []
        for kind in _VALID_KINDS:
            active_set = active_by_kind[kind]
            uncovered: list[tuple[str, bytes, int]] = []
            for key, rel in loose_by_kind[kind]:
                if key in covered_keys[kind]:
                    continue
                if active_set is not None and key not in active_set:
                    continue
                data = transport.read_bytes(rel)
                if data:
                    uncovered.append((key, data, ts_by_key.get(key, 0) if kind == "grid" else 0))
            if kind == "grid":
                uncovered.sort(key=lambda t: (-t[2], t[0]))
            else:
                uncovered.sort(key=lambda t: t[0])
            new_segments = _split_and_write_packs(
                transport, kind, uncovered, prefix=f"{kind}_inc_{now_ms}", target_pack_bytes=target_pack_bytes
            )
            for seg in new_segments:
                _verify_pack_on_disk(transport, seg)
            if kind == "faces":
                added_faces = new_segments
            else:
                added_grid = new_segments

        prev_faces = [p for p in intact_prev_packs if p.kind == "faces"]
        prev_grid = [p for p in intact_prev_packs if p.kind == "grid"]
        final_packs = _order_manifest_packs(added_faces + prev_faces + added_grid + prev_grid)

    manifest = ThumbPackManifest(
        libraryId=library_id,
        packVersion=_next_pack_version(now_ms, prev),
        createdAtMs=now_ms,
        packs=final_packs,
    )
    transport.makedirs(THUMBS_PACKS_DIR_REL)
    transport.write_bytes_atomic(THUMBS_PACKS_MANIFEST_REL, manifest.to_json().encode("utf-8"))

    # Remove superseded packfiles strictly AFTER manifest swap succeeds.
    for old_rel in obsolete_files:
        try:
            transport.delete_file(old_rel)
        except Exception:
            logger.debug("Failed to delete obsolete pack file %s", old_rel, exc_info=True)

    # Prune loose faces/grid webp files strictly AFTER manifest swap & verification succeed.
    if prune_loose:
        for kind in _VALID_KINDS:
            for _key, rel in loose_by_kind[kind]:
                try:
                    transport.delete_file(rel)
                except Exception:
                    logger.debug("Failed to prune loose thumb %s", rel, exc_info=True)

    return manifest
