"""Compactor merging mobile `patches/*.zip` and `deltas/*.ndjson` into atomic snapshots."""

from __future__ import annotations

import hashlib
import io
import json
import stat as stat_mod
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Iterable, Mapping, Sequence

from localalbum_scanner.protocol import (
    DELTAS_DIR_REL,
    LIBRARY_JSON_REL,
    MANIFEST_CURRENT_JSON_REL,
    PATCHES_DIR_REL,
    DeltaOp,
    LibraryMetadata,
    SnapshotManifest,
)
from localalbum_scanner.snapshot_writer import (
    SNAPSHOT_TABLE_NAMES,
    SnapshotPayload,
    SnapshotWriter,
)
from localalbum_scanner.transport import StorageTransport, TransportError

_TIER_RANK: dict[str, int] = {
    "LOCAL": 0,
    "MOBILE_FALLBACK": 1,
    "PC_HIGH": 2,
}


def _tier_rank(value: Any) -> int:
    if not isinstance(value, str):
        return 0
    return _TIER_RANK.get(value.strip().upper(), 0)


def _normalize_tag_key(raw: str) -> str:
    return raw.strip().lstrip("#").strip().lower()


def _display_tag_name(raw: str) -> str:
    return raw.strip().lstrip("#").strip()


def _parse_ndjson_bytes(raw: bytes) -> list[dict[str, Any]]:
    if not raw.strip():
        return []
    text = raw.decode("utf-8")
    rows: list[dict[str, Any]] = []
    for raw_line in text.split("\n"):
        cleaned = raw_line.rstrip("\r").strip()
        if not cleaned:
            continue
        obj = json.loads(cleaned)
        if not isinstance(obj, dict):
            raise ValueError("NDJSON row must be a JSON object")
        rows.append(obj)
    return rows


def _table_name_from_filename(filename: str) -> str | None:
    base = Path(filename).name
    if not base.endswith(".ndjson"):
        return None
    stem = base[:-len(".ndjson")]
    if stem in SNAPSHOT_TABLE_NAMES:
        return stem
    for table in SNAPSHOT_TABLE_NAMES:
        prefix = f"{table}_"
        if stem.startswith(prefix) and stem[len(prefix) :].isdigit():
            return table
    return None


LWW_CLOCKS_FILENAME = "lww_clocks.json"

MAX_PATCH_ARCHIVE_BYTES = 512 * 1024 * 1024  # 512 MiB
MAX_PATCH_ENTRIES = 512
MAX_PATCH_ENTRY_BYTES = 128 * 1024 * 1024  # 128 MiB
MAX_PATCH_TOTAL_BYTES = 512 * 1024 * 1024  # 512 MiB
MAX_PATCH_MANIFEST_BYTES = 4 * 1024 * 1024  # 4 MiB
MAX_PATCH_COMPRESSION_RATIO = 50
PATCH_RATIO_CHECK_THRESHOLD_BYTES = 1 * 1024 * 1024  # 1 MiB
_PATCH_READ_CHUNK_BYTES = 64 * 1024


def _is_unsafe_patch_entry(info: zipfile.ZipInfo) -> bool:
    entry_name = info.filename
    if not entry_name or "\x00" in entry_name:
        return True
    if entry_name.startswith("/") or "\\" in entry_name:
        return True
    stripped = entry_name[:-1] if (info.is_dir() or entry_name.endswith("/")) else entry_name
    segments = stripped.split("/") if stripped else []
    if any(seg in ("", ".", "..") for seg in segments):
        return True
    unix_mode = (info.external_attr >> 16) & 0o170000
    if unix_mode == stat_mod.S_IFLNK:
        return True
    return False


def _read_zip_entry_bounded(
    zf: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    *,
    filename: str,
    archive_len: int,
    entry_limit: int,
    current_total_bytes: int,
) -> bytes:
    out = bytearray()
    entry_written = 0
    with zf.open(info, mode="r") as stream:
        while True:
            chunk = stream.read(_PATCH_READ_CHUNK_BYTES)
            if not chunk:
                break
            entry_written += len(chunk)
            if entry_written > entry_limit:
                raise TransportError(
                    f"Patch {filename!r} entry {info.filename!r} exceeds max uncompressed size ({entry_limit} B)"
                )
            new_total = current_total_bytes + entry_written
            if new_total > MAX_PATCH_TOTAL_BYTES:
                raise TransportError(
                    f"Patch {filename!r} total uncompressed size exceeds limit ({MAX_PATCH_TOTAL_BYTES} B)"
                )
            if entry_written > PATCH_RATIO_CHECK_THRESHOLD_BYTES:
                if info.compress_size <= 0 or entry_written > info.compress_size * MAX_PATCH_COMPRESSION_RATIO:
                    raise TransportError(
                        f"Suspected zip bomb in patch {filename!r} entry {info.filename!r} "
                        f"(uncompressed={entry_written}, compressed={info.compress_size}, "
                        f"ratio>{MAX_PATCH_COMPRESSION_RATIO}x)"
                    )
            if new_total > PATCH_RATIO_CHECK_THRESHOLD_BYTES:
                if archive_len <= 0 or new_total > archive_len * MAX_PATCH_COMPRESSION_RATIO:
                    raise TransportError(
                        f"Suspected archive-level zip bomb in patch {filename!r} "
                        f"(total_uncompressed={new_total}, archive_bytes={archive_len}, "
                        f"ratio>{MAX_PATCH_COMPRESSION_RATIO}x)"
                    )
            out.extend(chunk)
    return bytes(out)


@dataclass(frozen=True)
class CompactionOutput:
    """Result of `Compactor.load_and_compact()` prior to atomic publish."""

    payload: SnapshotPayload
    prev_manifest: SnapshotManifest | None
    newly_compacted_patch_rels: list[str]
    compacted_delta_offsets: dict[str, int]
    rejected_album_cycles: int
    applied_delta_ops: int
    removed_face_keys: frozenset[str] = frozenset()
    reassigned_faces: dict[str, str] = field(default_factory=dict)
    lww_clocks: dict[tuple[Any, ...], tuple[int, str]] = field(default_factory=dict)
    cluster_merge_map: dict[str, str] = field(default_factory=dict)
    cluster_merge_clocks: dict[str, tuple[int, str]] = field(default_factory=dict)
    adopted_name_origins: dict[str, set[str]] = field(default_factory=dict)
    adopted_name_clocks: dict[str, tuple[int, str]] = field(default_factory=dict)
    adopted_tag_origins: dict[tuple[str, str], set[str]] = field(default_factory=dict)
    adopted_tag_clocks: dict[tuple[str, str], tuple[int, str]] = field(default_factory=dict)
    adopted_tag_sources: dict[tuple[str, str], dict[str, tuple[int, str, str]]] = field(default_factory=dict)
    direct_tag_active: dict[tuple[str, str], bool] = field(default_factory=dict)
    direct_tag_displays: dict[tuple[str, str], str] = field(default_factory=dict)
    direct_tag_op_ids: dict[tuple[str, str], str] = field(default_factory=dict)
    cluster_merge_op_ids: dict[str, str] = field(default_factory=dict)


@dataclass(frozen=True)
class CompactionResult:
    """Result of `Compactor.compact_and_publish()` after atomic swap & safe cleanup."""

    manifest: SnapshotManifest
    payload: SnapshotPayload
    compacted_patches: list[str]
    compacted_delta_offsets: dict[str, int]
    rejected_album_cycles: int
    applied_delta_ops: int
    removed_face_keys: frozenset[str] = frozenset()
    reassigned_faces: dict[str, str] = field(default_factory=dict)


class Compactor:
    """Merges immutable `patches/*.zip` + tail-read `deltas/*.ndjson` with LWW & cycle checks."""

    def __init__(
        self,
        transport: StorageTransport,
        *,
        library_id: str | None = None,
        snapshot_writer: SnapshotWriter | None = None,
    ) -> None:
        self._transport = transport
        self._library_id = library_id
        self._snapshot_writer = snapshot_writer or SnapshotWriter(transport)

    def _load_lww_state(
        self,
        prev_manifest: SnapshotManifest | None,
    ) -> tuple[
        dict[tuple[Any, ...], tuple[int, str]],
        dict[str, str],
        dict[str, tuple[int, str]],
        set[str],
        dict[str, str],
        dict[str, set[str]],
        dict[str, tuple[int, str]],
        dict[tuple[str, str], set[str]],
        dict[tuple[str, str], tuple[int, str]],
        dict[tuple[str, str], dict[str, tuple[int, str, str]]],
        dict[tuple[str, str], bool],
        dict[tuple[str, str], str],
        dict[tuple[str, str], str],
        dict[str, str],
    ]:
        clocks: dict[tuple[Any, ...], tuple[int, str]] = {}
        cluster_merges: dict[str, str] = {}
        cluster_merge_clocks: dict[str, tuple[int, str]] = {}
        cluster_merge_op_ids: dict[str, str] = {}
        removed_face_keys: set[str] = set()
        reassigned_faces: dict[str, str] = {}
        adopted_name_origins: dict[str, set[str]] = {}
        adopted_name_clocks: dict[str, tuple[int, str]] = {}
        adopted_tag_origins: dict[tuple[str, str], set[str]] = {}
        adopted_tag_clocks: dict[tuple[str, str], tuple[int, str]] = {}
        adopted_tag_sources: dict[tuple[str, str], dict[str, tuple[int, str, str]]] = {}
        direct_tag_active: dict[tuple[str, str], bool] = {}
        direct_tag_displays: dict[tuple[str, str], str] = {}
        direct_tag_op_ids: dict[tuple[str, str], str] = {}
        def _empty_result() -> tuple[
            dict[tuple[Any, ...], tuple[int, str]],
            dict[str, str],
            dict[str, tuple[int, str]],
            set[str],
            dict[str, str],
            dict[str, set[str]],
            dict[str, tuple[int, str]],
            dict[tuple[str, str], set[str]],
            dict[tuple[str, str], tuple[int, str]],
            dict[tuple[str, str], dict[str, tuple[int, str, str]]],
            dict[tuple[str, str], bool],
            dict[tuple[str, str], str],
            dict[tuple[str, str], str],
            dict[str, str],
        ]:
            return (
                clocks,
                cluster_merges,
                cluster_merge_clocks,
                removed_face_keys,
                reassigned_faces,
                adopted_name_origins,
                adopted_name_clocks,
                adopted_tag_origins,
                adopted_tag_clocks,
                adopted_tag_sources,
                direct_tag_active,
                direct_tag_displays,
                direct_tag_op_ids,
                cluster_merge_op_ids,
            )

        if prev_manifest is None:
            return _empty_result()
        rel_path = f"{prev_manifest.snapshotDir}/{LWW_CLOCKS_FILENAME}"
        if not self._transport.exists(rel_path):
            return _empty_result()
        try:
            raw = self._transport.read_bytes(rel_path)
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            return _empty_result()
        if not isinstance(data, dict):
            return _empty_result()
        for item in data.get("clocks", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and isinstance(item[1], list)
                and len(item[1]) == 2
            ):
                clocks[tuple(item[0])] = (int(item[1][0]), str(item[1][1]))
        raw_merges = data.get("clusterMerges", {})
        if isinstance(raw_merges, dict):
            for k, v in raw_merges.items():
                if str(k).strip() and str(v).strip():
                    cluster_merges[str(k)] = str(v)
        raw_merge_clocks = data.get("clusterMergeClocks", {})
        if isinstance(raw_merge_clocks, dict):
            for k, v in raw_merge_clocks.items():
                if str(k).strip() and isinstance(v, list) and len(v) == 2:
                    cluster_merge_clocks[str(k)] = (int(v[0]), str(v[1]))
        raw_merge_op_ids = data.get("clusterMergeOpIds", {})
        if isinstance(raw_merge_op_ids, dict):
            for k, v in raw_merge_op_ids.items():
                if str(k).strip() and str(v).strip():
                    cluster_merge_op_ids[str(k)] = str(v)
        for fk in data.get("removedFaceKeys", []) or []:
            s_fk = str(fk).strip()
            if s_fk:
                removed_face_keys.add(s_fk)
        raw_reassigned = data.get("reassignedFaces", {})
        if isinstance(raw_reassigned, dict):
            for k, v in raw_reassigned.items():
                s_k = str(k).strip()
                s_v = str(v).strip()
                if s_k and s_v:
                    reassigned_faces[s_k] = s_v
        raw_name_origins = data.get("adoptedNameOrigins", {})
        if isinstance(raw_name_origins, dict):
            for k, v in raw_name_origins.items():
                s_k = str(k).strip()
                if not s_k:
                    continue
                if isinstance(v, str):
                    origins = {v.strip()} if v.strip() else set()
                elif isinstance(v, list):
                    origins = {str(x).strip() for x in v if str(x).strip()}
                else:
                    origins = set()
                if origins:
                    adopted_name_origins[s_k] = origins
        raw_name_clocks = data.get("adoptedNameClocks", {})
        if isinstance(raw_name_clocks, dict):
            for k, v in raw_name_clocks.items():
                s_k = str(k).strip()
                if s_k and isinstance(v, list) and len(v) == 2:
                    adopted_name_clocks[s_k] = (int(v[0]), str(v[1]))
        for item in data.get("adoptedTagOrigins", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and len(item[0]) == 2
            ):
                cu_k = str(item[0][0]).strip()
                nt_k = _normalize_tag_key(str(item[0][1]))
                raw_origins = item[1]
                if isinstance(raw_origins, str):
                    origins = {raw_origins.strip()} if raw_origins.strip() else set()
                elif isinstance(raw_origins, list):
                    origins = {str(x).strip() for x in raw_origins if str(x).strip()}
                else:
                    origins = set()
                if cu_k and nt_k and origins:
                    adopted_tag_origins[(cu_k, nt_k)] = origins
        for item in data.get("adoptedTagClocks", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and len(item[0]) == 2
                and isinstance(item[1], list)
                and len(item[1]) == 2
            ):
                cu_k = str(item[0][0]).strip()
                nt_k = _normalize_tag_key(str(item[0][1]))
                if cu_k and nt_k:
                    adopted_tag_clocks[(cu_k, nt_k)] = (int(item[1][0]), str(item[1][1]))
        for item in data.get("adoptedTagSources", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and len(item[0]) == 2
                and isinstance(item[1], dict)
            ):
                cu_k = str(item[0][0]).strip()
                nt_k = _normalize_tag_key(str(item[0][1]))
                if cu_k and nt_k:
                    src_map: dict[str, tuple[int, str, str]] = {}
                    for src_k, src_v in item[1].items():
                        s_src = str(src_k).strip()
                        if s_src and isinstance(src_v, list) and len(src_v) == 3:
                            src_map[s_src] = (int(src_v[0]), str(src_v[1]), str(src_v[2]))
                    if src_map:
                        adopted_tag_sources[(cu_k, nt_k)] = src_map
        for item in data.get("directTagActive", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and len(item[0]) == 2
            ):
                cu_k = str(item[0][0]).strip()
                nt_k = _normalize_tag_key(str(item[0][1]))
                if cu_k and nt_k:
                    direct_tag_active[(cu_k, nt_k)] = bool(item[1])
        for item in data.get("directTagDisplays", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and len(item[0]) == 2
            ):
                cu_k = str(item[0][0]).strip()
                nt_k = _normalize_tag_key(str(item[0][1]))
                disp_v = str(item[1]).strip()
                if cu_k and nt_k and disp_v:
                    direct_tag_displays[(cu_k, nt_k)] = disp_v
        for item in data.get("directTagOpIds", []) or []:
            if (
                isinstance(item, list)
                and len(item) == 2
                and isinstance(item[0], list)
                and len(item[0]) == 2
            ):
                cu_k = str(item[0][0]).strip()
                nt_k = _normalize_tag_key(str(item[0][1]))
                op_v = str(item[1]).strip()
                if cu_k and nt_k and op_v:
                    direct_tag_op_ids[(cu_k, nt_k)] = op_v
        return (
            clocks,
            cluster_merges,
            cluster_merge_clocks,
            removed_face_keys,
            reassigned_faces,
            adopted_name_origins,
            adopted_name_clocks,
            adopted_tag_origins,
            adopted_tag_clocks,
            adopted_tag_sources,
            direct_tag_active,
            direct_tag_displays,
            direct_tag_op_ids,
            cluster_merge_op_ids,
        )

    def _write_lww_state(
        self,
        snapshot_dir: str,
        lww_clocks: Mapping[tuple[Any, ...], tuple[int, str]],
        cluster_merge_map: Mapping[str, str],
        cluster_merge_clocks: Mapping[str, tuple[int, str]],
        removed_face_keys: Iterable[str] = (),
        reassigned_faces: Mapping[str, str] | None = None,
        adopted_name_origins: Mapping[str, Iterable[str]] | None = None,
        adopted_name_clocks: Mapping[str, tuple[int, str]] | None = None,
        adopted_tag_origins: Mapping[tuple[str, str], Iterable[str]] | None = None,
        adopted_tag_clocks: Mapping[tuple[str, str], tuple[int, str]] | None = None,
        adopted_tag_sources: Mapping[tuple[str, str], Mapping[str, tuple[int, str, str]]] | None = None,
        direct_tag_active: Mapping[tuple[str, str], bool] | None = None,
        direct_tag_displays: Mapping[tuple[str, str], str] | None = None,
        direct_tag_op_ids: Mapping[tuple[str, str], str] | None = None,
        cluster_merge_op_ids: Mapping[str, str] | None = None,
    ) -> None:
        payload = {
            "formatVersion": 1,
            "clocks": [
                [list(k), [int(v[0]), str(v[1])]]
                for k, v in sorted(lww_clocks.items(), key=lambda item: tuple(str(x) for x in item[0]))
            ],
            "clusterMerges": dict(sorted(cluster_merge_map.items())),
            "clusterMergeClocks": {
                k: [int(v[0]), str(v[1])]
                for k, v in sorted(cluster_merge_clocks.items())
            },
            "clusterMergeOpIds": {
                str(k).strip(): str(v).strip()
                for k, v in sorted((cluster_merge_op_ids or {}).items())
                if str(k).strip() and str(v).strip()
            },
            "removedFaceKeys": sorted(
                {str(k).strip() for k in removed_face_keys if str(k).strip()}
            ),
            "reassignedFaces": {
                str(k).strip(): str(v).strip()
                for k, v in sorted((reassigned_faces or {}).items())
                if str(k).strip() and str(v).strip()
            },
            "adoptedNameOrigins": {
                str(k).strip(): sorted({str(o).strip() for o in v if str(o).strip()})
                for k, v in sorted((adopted_name_origins or {}).items())
                if str(k).strip() and any(str(o).strip() for o in v)
            },
            "adoptedNameClocks": {
                str(k).strip(): [int(v[0]), str(v[1])]
                for k, v in sorted((adopted_name_clocks or {}).items())
                if str(k).strip()
            },
            "adoptedTagOrigins": [
                [
                    [str(k[0]).strip(), str(k[1]).strip()],
                    sorted({str(o).strip() for o in v if str(o).strip()}),
                ]
                for k, v in sorted((adopted_tag_origins or {}).items())
                if str(k[0]).strip() and str(k[1]).strip() and any(str(o).strip() for o in v)
            ],
            "adoptedTagClocks": [
                [
                    [str(k[0]).strip(), str(k[1]).strip()],
                    [int(v[0]), str(v[1])],
                ]
                for k, v in sorted((adopted_tag_clocks or {}).items())
                if str(k[0]).strip() and str(k[1]).strip()
            ],
            "adoptedTagSources": [
                [
                    [str(k[0]).strip(), str(k[1]).strip()],
                    {
                        str(sk).strip(): [int(sv[0]), str(sv[1]), str(sv[2])]
                        for sk, sv in sorted(v.items())
                        if str(sk).strip()
                    },
                ]
                for k, v in sorted((adopted_tag_sources or {}).items())
                if str(k[0]).strip() and str(k[1]).strip() and any(str(sk).strip() for sk in v)
            ],
            "directTagActive": [
                [
                    [str(k[0]).strip(), str(k[1]).strip()],
                    bool(v),
                ]
                for k, v in sorted((direct_tag_active or {}).items())
                if str(k[0]).strip() and str(k[1]).strip()
            ],
            "directTagDisplays": [
                [
                    [str(k[0]).strip(), str(k[1]).strip()],
                    str(v),
                ]
                for k, v in sorted((direct_tag_displays or {}).items())
                if str(k[0]).strip() and str(k[1]).strip() and str(v).strip()
            ],
            "directTagOpIds": [
                [
                    [str(k[0]).strip(), str(k[1]).strip()],
                    str(v),
                ]
                for k, v in sorted((direct_tag_op_ids or {}).items())
                if str(k[0]).strip() and str(k[1]).strip() and str(v).strip()
            ],
        }
        rel_path = f"{snapshot_dir}/{LWW_CLOCKS_FILENAME}"
        self._transport.write_bytes_atomic(
            rel_path,
            json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8"),
        )

    def persist_lww_state(self, snapshot_dir: str, output: CompactionOutput) -> None:
        """Persist LWW clocks, cluster merge chains, and face removal/reassignment state for a snapshot."""
        self._write_lww_state(
            snapshot_dir,
            output.lww_clocks,
            output.cluster_merge_map,
            output.cluster_merge_clocks,
            removed_face_keys=output.removed_face_keys,
            reassigned_faces=output.reassigned_faces,
            adopted_name_origins=output.adopted_name_origins,
            adopted_name_clocks=output.adopted_name_clocks,
            adopted_tag_origins=output.adopted_tag_origins,
            adopted_tag_clocks=output.adopted_tag_clocks,
            adopted_tag_sources=output.adopted_tag_sources,
            direct_tag_active=output.direct_tag_active,
            direct_tag_displays=output.direct_tag_displays,
            direct_tag_op_ids=output.direct_tag_op_ids,
            cluster_merge_op_ids=output.cluster_merge_op_ids,
        )

    def _resolve_library_id(self, prev_manifest: SnapshotManifest | None) -> str:
        if prev_manifest is not None:
            return prev_manifest.libraryId
        if self._library_id:
            return self._library_id
        if self._transport.exists(LIBRARY_JSON_REL):
            meta = LibraryMetadata.from_json(
                self._transport.read_bytes(LIBRARY_JSON_REL).decode("utf-8")
            )
            return meta.libraryId
        raise ValueError("Cannot determine library_id: no manifest.current.json, library.json, or library_id argument")

    def load_current_snapshot(
        self,
        base_snapshot: SnapshotPayload | None = None,
    ) -> tuple[SnapshotPayload, SnapshotManifest | None]:
        prev_manifest: SnapshotManifest | None = None
        if self._transport.exists(MANIFEST_CURRENT_JSON_REL):
            raw = self._transport.read_bytes(MANIFEST_CURRENT_JSON_REL)
            prev_manifest = SnapshotManifest.from_json(raw.decode("utf-8"))

        if base_snapshot is not None:
            return base_snapshot, prev_manifest

        lib_id = self._resolve_library_id(prev_manifest)
        if prev_manifest is None:
            return SnapshotPayload(library_id=lib_id), None

        tables: dict[str, list[dict[str, Any]]] = {name: [] for name in SNAPSHOT_TABLE_NAMES}
        for shard in prev_manifest.shards:
            if shard.name not in tables:
                continue
            raw_shard = self._transport.read_bytes(shard.relPath)
            if len(raw_shard) != shard.byteSize:
                raise TransportError(f"Snapshot shard size mismatch for {shard.relPath}")
            if hashlib.sha256(raw_shard).hexdigest() != shard.sha256:
                raise TransportError(f"Snapshot shard SHA-256 mismatch for {shard.relPath}")
            tables[shard.name].extend(_parse_ndjson_bytes(raw_shard))

        payload = SnapshotPayload(
            library_id=lib_id,
            media=tables["media"],
            faces=tables["faces"],
            embeddings=tables["embeddings"],
            video_segment_embeddings=tables["video_segment_embeddings"],
            fts=tables["fts"],
            analysis_state=tables["analysis_state"],
            feature_store=tables["feature_store"],
            face_cluster_meta=tables["face_cluster_meta"],
            face_cluster_prototypes=tables["face_cluster_prototypes"],
            face_cluster_tags=tables["face_cluster_tags"],
            custom_albums=tables["custom_albums"],
            custom_album_media=tables["custom_album_media"],
            user_tags=tables["user_tags"],
            media_tag_refs=tables["media_tag_refs"],
            deletion_tombstones=tables["deletion_tombstones"],
            spaces=list(prev_manifest.spaces),
            compacted_patches=list(prev_manifest.compactedPatches),
            compacted_delta_offsets=dict(prev_manifest.compactedDeltaOffsets),
        )
        return payload, prev_manifest

    def _read_uncompacted_patches(
        self,
        already_compacted: Sequence[str],
    ) -> list[tuple[int, str, str, dict[str, list[dict[str, Any]]], list[str]]]:
        """Return [(createdAtMs, filename, rel_path, tables_dict, spaces), ...] sorted deterministically."""
        compacted_set = {Path(p).name for p in already_compacted} | set(already_compacted)
        rel_files = [
            rel
            for rel in self._transport.list_rel_files(PATCHES_DIR_REL, recursive=False)
            if rel.lower().endswith(".zip")
        ]
        loaded: list[tuple[int, str, str, dict[str, list[dict[str, Any]]], list[str]]] = []
        for rel_path in rel_files:
            filename = Path(rel_path).name
            if filename in compacted_set or rel_path in compacted_set:
                continue
            zip_bytes = self._transport.read_bytes(rel_path)
            archive_len = len(zip_bytes)
            if archive_len > MAX_PATCH_ARCHIVE_BYTES:
                raise TransportError(
                    f"Patch {filename!r} compressed size {archive_len} exceeds limit ({MAX_PATCH_ARCHIVE_BYTES} B)"
                )
            st = self._transport.stat(rel_path)
            fallback_ts = st.mtime_ms if st is not None else 0

            tables: dict[str, list[dict[str, Any]]] = {name: [] for name in SNAPSHOT_TABLE_NAMES}
            created_at_ms = fallback_ts
            patch_spaces: list[str] = []

            try:
                zf_ctx = zipfile.ZipFile(io.BytesIO(zip_bytes), mode="r")
            except zipfile.BadZipFile as exc:
                raise TransportError(f"Corrupt patch archive {filename!r}: {exc}") from exc

            with zf_ctx as zf:
                infos = zf.infolist()
                if len(infos) > MAX_PATCH_ENTRIES:
                    raise TransportError(
                        f"Patch {filename!r} entry count {len(infos)} exceeds limit ({MAX_PATCH_ENTRIES})"
                    )
                declared_total = 0
                manifest_info: zipfile.ZipInfo | None = None
                table_entries: list[tuple[str, zipfile.ZipInfo]] = []
                for info in infos:
                    if _is_unsafe_patch_entry(info):
                        raise TransportError(f"Unsafe zip entry in patch {filename!r}: {info.filename!r}")
                    if info.file_size < 0 or info.compress_size < 0:
                        raise TransportError(f"Negative zip size in patch {filename!r}: {info.filename!r}")
                    if info.file_size > MAX_PATCH_ENTRY_BYTES:
                        raise TransportError(
                            f"Patch {filename!r} entry {info.filename!r} declared size {info.file_size} "
                            f"exceeds limit ({MAX_PATCH_ENTRY_BYTES} B)"
                        )
                    declared_total += info.file_size
                    if declared_total > MAX_PATCH_TOTAL_BYTES:
                        raise TransportError(
                            f"Patch {filename!r} total declared size {declared_total} "
                            f"exceeds limit ({MAX_PATCH_TOTAL_BYTES} B)"
                        )
                    is_dir = info.is_dir() or info.filename.endswith("/")
                    if not is_dir and info.file_size > PATCH_RATIO_CHECK_THRESHOLD_BYTES:
                        if info.compress_size <= 0 or info.file_size > info.compress_size * MAX_PATCH_COMPRESSION_RATIO:
                            raise TransportError(
                                f"Suspected zip bomb in patch {filename!r} entry {info.filename!r} "
                                f"(declared={info.file_size}, compressed={info.compress_size}, "
                                f"ratio>{MAX_PATCH_COMPRESSION_RATIO}x)"
                            )
                    if is_dir:
                        continue
                    if info.filename == "manifest.json":
                        manifest_info = info
                    else:
                        table_name = _table_name_from_filename(info.filename)
                        if table_name is not None:
                            table_entries.append((table_name, info))

                if declared_total > PATCH_RATIO_CHECK_THRESHOLD_BYTES:
                    if archive_len <= 0 or declared_total > archive_len * MAX_PATCH_COMPRESSION_RATIO:
                        raise TransportError(
                            f"Suspected archive-level zip bomb in patch {filename!r} "
                            f"(declared_total={declared_total}, archive_bytes={archive_len}, "
                            f"ratio>{MAX_PATCH_COMPRESSION_RATIO}x)"
                        )

                actual_total_bytes = 0
                if manifest_info is not None:
                    raw_manifest = _read_zip_entry_bounded(
                        zf,
                        manifest_info,
                        filename=filename,
                        archive_len=archive_len,
                        entry_limit=min(MAX_PATCH_ENTRY_BYTES, MAX_PATCH_MANIFEST_BYTES),
                        current_total_bytes=actual_total_bytes,
                    )
                    actual_total_bytes += len(raw_manifest)
                    patch_manifest = json.loads(raw_manifest.decode("utf-8"))
                    if isinstance(patch_manifest, dict):
                        if isinstance(patch_manifest.get("createdAtMs"), int) and not isinstance(patch_manifest.get("createdAtMs"), bool):
                            created_at_ms = patch_manifest["createdAtMs"]
                        for sp in patch_manifest.get("spaces", []) or []:
                            if str(sp).strip():
                                patch_spaces.append(str(sp).strip())

                for table_name, info in table_entries:
                    raw_table = _read_zip_entry_bounded(
                        zf,
                        info,
                        filename=filename,
                        archive_len=archive_len,
                        entry_limit=MAX_PATCH_ENTRY_BYTES,
                        current_total_bytes=actual_total_bytes,
                    )
                    actual_total_bytes += len(raw_table)
                    tables[table_name].extend(_parse_ndjson_bytes(raw_table))

            loaded.append((created_at_ms, filename, rel_path, tables, patch_spaces))

        loaded.sort(key=lambda item: (item[0], item[1]))
        return loaded

    def _read_incremental_deltas(
        self,
        prev_offsets: Mapping[str, int],
    ) -> tuple[list[DeltaOp], dict[str, int]]:
        rel_files = [
            rel
            for rel in self._transport.list_rel_files(DELTAS_DIR_REL, recursive=False)
            if rel.lower().endswith(".ndjson")
        ]
        new_offsets = dict(prev_offsets)
        collected_ops: list[DeltaOp] = []
        seen_op_ids: set[str] = set()

        for rel_path in sorted(rel_files):
            device_id = Path(rel_path).stem
            raw_bytes = self._transport.read_bytes(rel_path)
            start_offset = int(prev_offsets.get(device_id, 0))
            if start_offset < 0 or start_offset > len(raw_bytes):
                # Delta file was truncated or rotated; replay safely from byte 0.
                start_offset = 0

            tail = raw_bytes[start_offset:]
            lines = tail.splitlines(keepends=True)
            consumed = 0
            last_idx = len(lines) - 1

            for idx, line_bytes in enumerate(lines):
                stripped = line_bytes.rstrip(b"\r\n").strip()
                if not stripped:
                    consumed += len(line_bytes)
                    continue
                try:
                    op = DeltaOp.from_json(stripped.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
                    if idx == last_idx:
                        # Crash-truncated trailing line: stop BEFORE this incomplete line.
                        break
                    raise ValueError(f"Malformed delta NDJSON in {rel_path} at line {idx + 1}: {exc}") from exc
                consumed += len(line_bytes)
                if op.opId not in seen_op_ids:
                    seen_op_ids.add(op.opId)
                    collected_ops.append(op)

            new_offsets[device_id] = start_offset + consumed

        collected_ops.sort(key=lambda o: (o.timestampMs, o.deviceId, o.opId))
        return collected_ops, new_offsets

    def load_and_compact(
        self,
        base_snapshot: SnapshotPayload | None = None,
    ) -> CompactionOutput:
        base, prev_manifest = self.load_current_snapshot(base_snapshot)

        # Indexed working state
        media_by_path: dict[str, dict[str, Any]] = {}
        path_by_media_key: dict[str, str] = {}

        def _index_media(row: dict[str, Any]) -> None:
            copy = dict(row)
            fp = str(copy.get("filePath") or "")
            mk = str(copy.get("mediaKey") or "")
            if not fp and mk:
                fp = mk
                copy["filePath"] = fp
            if not fp:
                return
            media_by_path[fp] = copy
            if mk:
                path_by_media_key[mk] = fp

        for r in base.media:
            _index_media(r)

        faces_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.faces:
            fp = str(r.get("filePath") or "")
            fk = str(r.get("faceKey") or r.get("faceId") or "")
            if fp and fk:
                faces_by_key[(fp, fk)] = dict(r)

        embeddings_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.embeddings:
            fp = str(r.get("filePath") or "")
            sp = str(r.get("spaceId") or "")
            if fp and sp:
                embeddings_by_key[(fp, sp)] = dict(r)

        video_segs_by_key: dict[tuple[str, str, int], dict[str, Any]] = {}
        for r in base.video_segment_embeddings:
            fp = str(r.get("filePath") or "")
            sp = str(r.get("spaceId") or "")
            idx = r.get("segmentIndex")
            if fp and sp and idx is not None:
                video_segs_by_key[(fp, sp, int(idx))] = dict(r)

        fts_by_path: dict[str, dict[str, Any]] = {}
        for r in base.fts:
            fp = str(r.get("filePath") or "")
            if fp:
                fts_by_path[fp] = dict(r)

        analysis_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.analysis_state:
            fp = str(r.get("filePath") or "")
            st_id = str(r.get("stageId") or "")
            if fp and st_id:
                analysis_by_key[(fp, st_id)] = dict(r)

        feature_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.feature_store:
            fp = str(r.get("filePath") or "")
            pid = str(r.get("pluginId") or "")
            if fp and pid:
                feature_by_key[(fp, pid)] = dict(r)

        cluster_meta_by_uuid: dict[str, dict[str, Any]] = {}
        for r in base.face_cluster_meta:
            cu = str(r.get("clusterUuid") or (f"clu-{r['clusterId']}" if r.get("clusterId") is not None else ""))
            if cu:
                copy = dict(r)
                copy["clusterUuid"] = cu
                cluster_meta_by_uuid[cu] = copy

        cluster_proto_by_key: dict[tuple[str, str, int], dict[str, Any]] = {}
        for r in base.face_cluster_prototypes:
            gen = str(r.get("generation") or 0)
            cid = str(r.get("clusterId") or "")
            pidx = r.get("prototypeIndex")
            if cid and pidx is not None:
                cluster_proto_by_key[(gen, cid, int(pidx))] = dict(r)

        cluster_tags_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.face_cluster_tags:
            cu = str(r.get("clusterUuid") or "")
            nt = _normalize_tag_key(str(r.get("normalizedTag") or r.get("tagName") or ""))
            if cu and nt:
                copy = dict(r)
                copy["clusterUuid"] = cu
                copy["normalizedTag"] = nt
                cluster_tags_by_key[(cu, nt)] = copy

        albums_by_uuid: dict[str, dict[str, Any]] = {}
        album_uuid_by_id: dict[Any, str] = {}
        for r in base.custom_albums:
            au = str(r.get("albumUuid") or (f"alb-{r['albumId']}" if r.get("albumId") is not None else ""))
            if au:
                copy = dict(r)
                copy["albumUuid"] = au
                albums_by_uuid[au] = copy
                if copy.get("albumId") is not None:
                    album_uuid_by_id[copy["albumId"]] = au

        album_media_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.custom_album_media:
            au = str(r.get("albumUuid") or album_uuid_by_id.get(r.get("albumId"), "") or (f"alb-{r['albumId']}" if r.get("albumId") is not None else ""))
            fp = str(r.get("filePath") or "")
            if au and fp:
                copy = dict(r)
                copy["albumUuid"] = au
                album_media_by_key[(au, fp)] = copy

        tags_by_uuid: dict[str, dict[str, Any]] = {}
        tag_uuid_by_id: dict[Any, str] = {}
        for r in base.user_tags:
            tu = str(r.get("tagUuid") or (f"tag-{r['tagId']}" if r.get("tagId") is not None else ""))
            if tu:
                copy = dict(r)
                copy["tagUuid"] = tu
                tags_by_uuid[tu] = copy
                if copy.get("tagId") is not None:
                    tag_uuid_by_id[copy["tagId"]] = tu

        tag_refs_by_key: dict[tuple[str, str], dict[str, Any]] = {}
        for r in base.media_tag_refs:
            tu = str(r.get("tagUuid") or tag_uuid_by_id.get(r.get("tagId"), "") or (f"tag-{r['tagId']}" if r.get("tagId") is not None else ""))
            fp = str(r.get("filePath") or "")
            if tu and fp:
                copy = dict(r)
                copy["tagUuid"] = tu
                tag_refs_by_key[(tu, fp)] = copy

        tombstones_by_path: dict[str, dict[str, Any]] = {}
        for r in base.deletion_tombstones:
            fp = str(r.get("filePath") or r.get("mediaKey") or "")
            if fp:
                tombstones_by_path[fp] = dict(r)

        spaces_list: list[str] = list(dict.fromkeys(str(s) for s in base.spaces if str(s).strip()))
        compacted_patches = list(base.compacted_patches)

        # 1. Merge uncompacted patches/*.zip in (createdAtMs, filename) order
        patches = self._read_uncompacted_patches(compacted_patches)
        newly_compacted_patch_rels: list[str] = []

        for _, patch_name, patch_rel, p_tables, patch_spaces in patches:
            newly_compacted_patch_rels.append(patch_rel)
            if patch_name not in compacted_patches:
                compacted_patches.append(patch_name)
            for sp in patch_spaces:
                if sp not in spaces_list:
                    spaces_list.append(sp)

            for row in p_tables["media"]:
                fp = str(row.get("filePath") or "")
                mk = str(row.get("mediaKey") or "")
                target_fp = path_by_media_key.get(mk, fp) if mk else fp
                if not target_fp:
                    continue
                existing = media_by_path.get(target_fp)
                if existing is None:
                    _index_media(row)
                else:
                    ex_rank = _tier_rank(existing.get("syncTier"))
                    in_rank = _tier_rank(row.get("syncTier"))
                    if ex_rank > in_rank:
                        # Never downgrade PC_HIGH media metadata/AI fields to MOBILE_FALLBACK
                        merged = dict(existing)
                        if not merged.get("mediaKey") and mk:
                            merged["mediaKey"] = mk
                        media_by_path[target_fp] = merged
                        if mk:
                            path_by_media_key[mk] = target_fp
                    else:
                        merged = dict(existing)
                        merged.update(row)
                        media_by_path[target_fp] = merged
                        if mk:
                            path_by_media_key[mk] = target_fp

            for row in p_tables["analysis_state"]:
                fp = str(row.get("filePath") or "")
                st_id = str(row.get("stageId") or "")
                if not fp or not st_id:
                    continue
                key = (fp, st_id)
                existing = analysis_by_key.get(key)
                if existing is None:
                    analysis_by_key[key] = dict(row)
                else:
                    ex_rank = _tier_rank(existing.get("syncTier", existing.get("tier")))
                    in_rank = _tier_rank(row.get("syncTier", row.get("tier")))
                    if in_rank > ex_rank:
                        analysis_by_key[key] = dict(row)
                    elif in_rank == ex_rank:
                        ex_ts = int(existing.get("updatedAtMs", existing.get("analyzedAtMs", 0)) or 0)
                        in_ts = int(row.get("updatedAtMs", row.get("analyzedAtMs", 0)) or 0)
                        if in_ts >= ex_ts:
                            analysis_by_key[key] = dict(row)

            for row in p_tables["embeddings"]:
                fp = str(row.get("filePath") or "")
                sp = str(row.get("spaceId") or "")
                if not fp or not sp:
                    continue
                if sp not in spaces_list:
                    spaces_list.append(sp)
                key = (fp, sp)
                existing = embeddings_by_key.get(key)
                if existing is None or _tier_rank(row.get("syncTier")) >= _tier_rank(existing.get("syncTier")):
                    embeddings_by_key[key] = dict(row)

            for row in p_tables["video_segment_embeddings"]:
                fp = str(row.get("filePath") or "")
                sp = str(row.get("spaceId") or "")
                idx = row.get("segmentIndex")
                if not fp or not sp or idx is None:
                    continue
                if sp not in spaces_list:
                    spaces_list.append(sp)
                key = (fp, sp, int(idx))
                existing = video_segs_by_key.get(key)
                if existing is None or _tier_rank(row.get("syncTier")) >= _tier_rank(existing.get("syncTier")):
                    video_segs_by_key[key] = dict(row)

            for row in p_tables["faces"]:
                fp = str(row.get("filePath") or "")
                fk = str(row.get("faceKey") or row.get("faceId") or "")
                if not fp or not fk:
                    continue
                key = (fp, fk)
                existing = faces_by_key.get(key)
                if existing is None:
                    faces_by_key[key] = dict(row)
                else:
                    ex_tier = existing.get("syncTier") or media_by_path.get(fp, {}).get("syncTier")
                    in_tier = row.get("syncTier")
                    if _tier_rank(in_tier) >= _tier_rank(ex_tier):
                        faces_by_key[key] = dict(row)

            for row in p_tables["feature_store"]:
                fp = str(row.get("filePath") or "")
                pid = str(row.get("pluginId") or "")
                if fp and pid:
                    feature_by_key[(fp, pid)] = dict(row)

            for row in p_tables["fts"]:
                fp = str(row.get("filePath") or "")
                if not fp:
                    continue
                existing = fts_by_path.get(fp)
                if existing is None:
                    fts_by_path[fp] = dict(row)
                else:
                    merged = dict(existing)
                    for k, v in row.items():
                        if v is not None and v != "":
                            merged[k] = v
                    fts_by_path[fp] = merged

            for row in p_tables["face_cluster_meta"]:
                cu = str(row.get("clusterUuid") or (f"clu-{row['clusterId']}" if row.get("clusterId") is not None else ""))
                if cu:
                    copy = dict(row)
                    copy["clusterUuid"] = cu
                    cluster_meta_by_uuid[cu] = copy

            for row in p_tables["face_cluster_prototypes"]:
                gen = str(row.get("generation") or 0)
                cid = str(row.get("clusterId") or "")
                pidx = row.get("prototypeIndex")
                if cid and pidx is not None:
                    cluster_proto_by_key[(gen, cid, int(pidx))] = dict(row)

            for row in p_tables["face_cluster_tags"]:
                cu = str(row.get("clusterUuid") or "")
                nt = _normalize_tag_key(str(row.get("normalizedTag") or row.get("tagName") or ""))
                if cu and nt:
                    copy = dict(row)
                    copy["clusterUuid"] = cu
                    copy["normalizedTag"] = nt
                    cluster_tags_by_key[(cu, nt)] = copy

            for row in p_tables["custom_albums"]:
                au = str(row.get("albumUuid") or (f"alb-{row['albumId']}" if row.get("albumId") is not None else ""))
                if au:
                    copy = dict(row)
                    copy["albumUuid"] = au
                    albums_by_uuid[au] = copy
                    if copy.get("albumId") is not None:
                        album_uuid_by_id[copy["albumId"]] = au

            for row in p_tables["custom_album_media"]:
                au = str(row.get("albumUuid") or album_uuid_by_id.get(row.get("albumId"), "") or (f"alb-{row['albumId']}" if row.get("albumId") is not None else ""))
                fp = str(row.get("filePath") or "")
                if au and fp:
                    copy = dict(row)
                    copy["albumUuid"] = au
                    album_media_by_key[(au, fp)] = copy

            for row in p_tables["user_tags"]:
                tu = str(row.get("tagUuid") or (f"tag-{row['tagId']}" if row.get("tagId") is not None else ""))
                if tu:
                    copy = dict(row)
                    copy["tagUuid"] = tu
                    tags_by_uuid[tu] = copy
                    if copy.get("tagId") is not None:
                        tag_uuid_by_id[copy["tagId"]] = tu

            for row in p_tables["media_tag_refs"]:
                tu = str(row.get("tagUuid") or tag_uuid_by_id.get(row.get("tagId"), "") or (f"tag-{row['tagId']}" if row.get("tagId") is not None else ""))
                fp = str(row.get("filePath") or "")
                if tu and fp:
                    copy = dict(row)
                    copy["tagUuid"] = tu
                    tag_refs_by_key[(tu, fp)] = copy

            for row in p_tables["deletion_tombstones"]:
                fp = str(row.get("filePath") or row.get("mediaKey") or "")
                if fp:
                    tombstones_by_path[fp] = dict(row)

        # 2. Tail-read and replay deltas/*.ndjson in deterministic (timestampMs, deviceId, opId) order
        ops, new_offsets = self._read_incremental_deltas(base.compacted_delta_offsets)
        (
            lww_clocks,
            cluster_merge_map,
            cluster_merge_clocks,
            removed_face_keys,
            reassigned_faces,
            adopted_name_origins,
            adopted_name_clocks,
            adopted_tag_origins,
            adopted_tag_clocks,
            adopted_tag_sources,
            direct_tag_active,
            direct_tag_displays,
            direct_tag_op_ids,
            cluster_merge_op_ids,
        ) = self._load_lww_state(
            prev_manifest if base_snapshot is None else None
        )

        # Seed LWW clocks from persisted record metadata when absent (supports in-memory base_snapshot)
        for fp, row in media_by_path.items():
            if row.get("favoriteUpdatedAtMs") is not None:
                lww_clocks.setdefault(
                    ("media", fp, "isFavorite"),
                    (int(row["favoriteUpdatedAtMs"]), str(row.get("favoriteUpdatedBy") or "")),
                )
            if row.get("trashedUpdatedAtMs") is not None:
                lww_clocks.setdefault(
                    ("media", fp, "isTrashed"),
                    (int(row["trashedUpdatedAtMs"]), str(row.get("trashedUpdatedBy") or "")),
                )
        for fp, row in tombstones_by_path.items():
            if row.get("purgedUpdatedAtMs") is not None:
                lww_clocks.setdefault(
                    ("media", fp, "purged"),
                    (int(row["purgedUpdatedAtMs"]), str(row.get("purgedUpdatedBy") or "")),
                )
        for au, row in albums_by_uuid.items():
            if row.get("lwwUpsertAtMs") is not None:
                lww_clocks.setdefault(("album", au, "upsert"), (int(row["lwwUpsertAtMs"]), str(row.get("lwwUpsertBy") or "")))
            if row.get("lwwParentAtMs") is not None:
                lww_clocks.setdefault(("album", au, "parentUuid"), (int(row["lwwParentAtMs"]), str(row.get("lwwParentBy") or "")))
            if row.get("lwwDeletedAtMs") is not None:
                lww_clocks.setdefault(("album", au, "isDeleted"), (int(row["lwwDeletedAtMs"]), str(row.get("lwwDeletedBy") or "")))
        for (au, fp), row in album_media_by_key.items():
            if row.get("lwwUpdatedAtMs") is not None:
                lww_clocks.setdefault(("album_member", au, fp), (int(row["lwwUpdatedAtMs"]), str(row.get("lwwUpdatedBy") or "")))
        for tu, row in tags_by_uuid.items():
            if row.get("lwwUpsertAtMs") is not None:
                lww_clocks.setdefault(("tag", tu, "upsert"), (int(row["lwwUpsertAtMs"]), str(row.get("lwwUpsertBy") or "")))
            if row.get("lwwDeletedAtMs") is not None:
                lww_clocks.setdefault(("tag", tu, "isDeleted"), (int(row["lwwDeletedAtMs"]), str(row.get("lwwDeletedBy") or "")))
        for (tu, fp), row in tag_refs_by_key.items():
            if row.get("lwwUpdatedAtMs") is not None:
                lww_clocks.setdefault(("tag_ref", tu, fp), (int(row["lwwUpdatedAtMs"]), str(row.get("lwwUpdatedBy") or "")))
        merged_target_nodes = set(cluster_merge_map.values())
        for cu, row in cluster_meta_by_uuid.items():
            if (
                row.get("personNameUpdatedAtMs") is not None
                and cu not in adopted_name_origins
                and not (cu in cluster_merge_map and cu in merged_target_nodes)
            ):
                lww_clocks.setdefault(("person", cu, "personName"), (int(row["personNameUpdatedAtMs"]), str(row.get("personNameUpdatedBy") or "")))
            if row.get("statusUpdatedAtMs") is not None:
                lww_clocks.setdefault(("person", cu, "status"), (int(row["statusUpdatedAtMs"]), str(row.get("statusUpdatedBy") or "")))
        for (cu, nt), row in cluster_tags_by_key.items():
            if (cu, nt) not in adopted_tag_origins and not (cu in cluster_merge_map and cu in merged_target_nodes):
                if row.get("lwwUpdatedAtMs") is not None:
                    lww_clocks.setdefault(("person_tag", cu, nt), (int(row["lwwUpdatedAtMs"]), str(row.get("lwwUpdatedBy") or "")))
                if not row.get("isDeleted"):
                    direct_tag_active.setdefault((cu, nt), True)
                elif ("person_tag", cu, nt) in lww_clocks:
                    direct_tag_active.setdefault((cu, nt), False)
            elif (
                (cu, nt) not in adopted_tag_origins
                and row.get("isDeleted")
                and ("person_tag", cu, nt) in lww_clocks
            ):
                direct_tag_active.setdefault((cu, nt), False)
            if direct_tag_active.get((cu, nt)) and not row.get("isDeleted"):
                disp_v = str(row.get("tagName") or "").strip()
                if disp_v:
                    direct_tag_displays.setdefault((cu, nt), disp_v)

        def _lww_accept(clock_key: tuple[Any, ...], op_clock: tuple[int, str]) -> bool:
            prev_clock = lww_clocks.get(clock_key)
            if prev_clock is not None and prev_clock > op_clock:
                return False
            lww_clocks[clock_key] = op_clock
            return True

        def _lww_accept_media(fp: str, mk: str, ref_id: str, field_name: str, op_clock: tuple[int, str]) -> bool:
            keys = [("media", ref_id, field_name)]
            if fp and fp != ref_id:
                keys.append(("media", fp, field_name))
            if mk and mk != ref_id:
                keys.append(("media", mk, field_name))
            for k in keys:
                prev_clock = lww_clocks.get(k)
                if prev_clock is not None and prev_clock > op_clock:
                    return False
            for k in keys:
                lww_clocks[k] = op_clock
            return True

        def _cluster_chain_nodes(cid: str) -> list[str]:
            nodes: list[str] = [cid]
            seen: set[str] = {cid}
            cur = cid
            while cur in cluster_merge_map:
                nxt = cluster_merge_map[cur]
                if not nxt or nxt in seen:
                    break
                seen.add(nxt)
                nodes.append(nxt)
                cur = nxt
            return nodes

        def _resolve_cluster(cid: str) -> str:
            return _cluster_chain_nodes(cid)[-1]

        def _resolve_cluster_merge_clock(cid: str) -> tuple[int, str] | None:
            cur = cid
            seen: set[str] = {cur}
            clks: list[tuple[int, str]] = []
            while cur in cluster_merge_map:
                nxt = cluster_merge_map[cur]
                if not nxt or nxt in seen:
                    break
                if cur in cluster_merge_clocks:
                    clks.append(cluster_merge_clocks[cur])
                seen.add(nxt)
                cur = nxt
            return max(clks) if clks else None

        def _resolve_cluster_merge_path(cid: str) -> tuple[tuple[int, str], ...]:
            chain = _cluster_chain_nodes(cid)
            return tuple(reversed([cluster_merge_clocks[n] for n in chain[:-1] if n in cluster_merge_clocks]))

        def _resolve_cluster_at_clock(
            cid: str,
            op_clock: tuple[int, str],
            op_id: str | None = None,
        ) -> str:
            cur = cid
            seen: set[str] = {cur}
            while cur in cluster_merge_map:
                nxt = cluster_merge_map[cur]
                m_clk = cluster_merge_clocks.get(cur)
                if not nxt or nxt in seen or m_clk is None or op_clock < m_clk:
                    break
                if op_id is not None and op_clock == m_clk:
                    m_op = cluster_merge_op_ids.get(cur, "")
                    if m_op and m_op > op_id:
                        break
                seen.add(nxt)
                cur = nxt
            return cur

        def _pick_winning_tag_source(
            sources: Mapping[str, tuple[int, str, str]],
        ) -> tuple[str, tuple[int, str, str]]:
            best_ts_dev = max((sv[0], sv[1]) for sv in sources.values())
            return min(
                ((sk, sv) for sk, sv in sources.items() if (sv[0], sv[1]) == best_ts_dev),
                key=lambda kv: (
                    len(_cluster_chain_nodes(kv[0])),
                    _resolve_cluster_merge_path(kv[0]),
                    kv[0],
                ),
            )

        def _resolve_media_ref(payload: Mapping[str, Any]) -> tuple[str, str]:
            mk = str(payload.get("mediaKey") or "")
            fp = str(payload.get("filePath") or "")
            if mk and mk in path_by_media_key:
                fp = path_by_media_key[mk]
            ref_id = fp or mk
            return fp, ref_id

        def _would_create_album_cycle(album_uuid: str, candidate_parent: str | None) -> bool:
            if candidate_parent is None:
                return False
            if candidate_parent == album_uuid:
                return True
            seen: set[str] = {album_uuid}
            cur: str | None = candidate_parent
            while cur is not None:
                if cur in seen:
                    return True
                seen.add(cur)
                parent_row = albums_by_uuid.get(cur)
                if parent_row is None or parent_row.get("isDeleted"):
                    return True
                next_parent = parent_row.get("parentUuid")
                cur = str(next_parent) if next_parent is not None and str(next_parent).strip() else None
            return False

        rejected_album_cycles = 0
        if removed_face_keys:
            for k in [
                k
                for k, row in faces_by_key.items()
                if row.get("faceKey") in removed_face_keys or k[1] in removed_face_keys
            ]:
                faces_by_key.pop(k, None)
        if reassigned_faces:
            for k, row in faces_by_key.items():
                fk = str(row.get("faceKey") or k[1] or "")
                if fk in reassigned_faces:
                    resolved_cu = _resolve_cluster(reassigned_faces[fk])
                    row["clusterUuid"] = resolved_cu
                    target_name = cluster_meta_by_uuid.get(resolved_cu, {}).get("personName")
                    if target_name is not None:
                        row["personName"] = target_name

        for op in ops:
            clock = op.lww_key()
            p = op.payload

            if op.opType == "FAVORITE":
                fp, ref_id = _resolve_media_ref(p)
                mk = str(p.get("mediaKey") or (media_by_path.get(fp, {}).get("mediaKey") if fp else "") or "")
                if not ref_id or not _lww_accept_media(fp, mk, ref_id, "isFavorite", clock):
                    continue
                if fp and fp in media_by_path:
                    media_by_path[fp]["isFavorite"] = bool(p.get("isFavorite", False))
                    media_by_path[fp]["favoriteUpdatedAtMs"] = op.timestampMs
                    media_by_path[fp]["favoriteUpdatedBy"] = op.deviceId

            elif op.opType == "TRASH":
                fp, ref_id = _resolve_media_ref(p)
                mk = str(p.get("mediaKey") or (media_by_path.get(fp, {}).get("mediaKey") if fp else "") or "")
                if not ref_id or not _lww_accept_media(fp, mk, ref_id, "isTrashed", clock):
                    continue
                if fp and fp in media_by_path:
                    is_trashed = bool(p.get("isTrashed", True))
                    media_by_path[fp]["isTrashed"] = is_trashed
                    media_by_path[fp]["trashedUpdatedAtMs"] = op.timestampMs
                    media_by_path[fp]["trashedUpdatedBy"] = op.deviceId
                    if is_trashed:
                        media_by_path[fp]["deletedAtMs"] = p.get("deletedAtMs", op.timestampMs)
                    else:
                        media_by_path[fp]["deletedAtMs"] = None

            elif op.opType == "PURGE":
                fp, ref_id = _resolve_media_ref(p)
                mk = str(p.get("mediaKey") or (media_by_path.get(fp, {}).get("mediaKey") if fp else "") or "")
                if not ref_id or not _lww_accept_media(fp, mk, ref_id, "purged", clock):
                    continue
                if fp:
                    media_by_path.pop(fp, None)
                    fts_by_path.pop(fp, None)
                    for k in [k for k in faces_by_key if k[0] == fp]:
                        faces_by_key.pop(k, None)
                    for k in [k for k in embeddings_by_key if k[0] == fp]:
                        embeddings_by_key.pop(k, None)
                    for k in [k for k in video_segs_by_key if k[0] == fp]:
                        video_segs_by_key.pop(k, None)
                    for k in [k for k in analysis_by_key if k[0] == fp]:
                        analysis_by_key.pop(k, None)
                    for k in [k for k in feature_by_key if k[0] == fp]:
                        feature_by_key.pop(k, None)
                    for k in [k for k in album_media_by_key if k[1] == fp]:
                        album_media_by_key.pop(k, None)
                    for k in [k for k in tag_refs_by_key if k[1] == fp]:
                        tag_refs_by_key.pop(k, None)
                if mk:
                    path_by_media_key.pop(mk, None)
                tomb_key = fp or mk
                tombstones_by_path[tomb_key] = {
                    "filePath": tomb_key,
                    "mediaKey": mk or None,
                    "deletedAtMs": p.get("deletedAtMs", op.timestampMs),
                    "purgedUpdatedAtMs": op.timestampMs,
                    "purgedUpdatedBy": op.deviceId,
                    "reason": "PORTABLE_PURGE",
                }

            elif op.opType == "ALBUM_UPSERT":
                au = str(p.get("albumUuid") or "").strip()
                if not au:
                    continue
                del_clock = lww_clocks.get(("album", au, "isDeleted"))
                if del_clock is not None and del_clock >= clock:
                    continue
                if not _lww_accept(("album", au, "upsert"), clock):
                    continue
                existing_album = albums_by_uuid.get(au)
                if existing_album is not None and existing_album.get("isDeleted"):
                    # Only resurrect if this upsert is strictly newer than delete clock (checked above)
                    pass
                parent_raw = p.get("parentUuid")
                parent_uuid = str(parent_raw).strip() if parent_raw is not None and str(parent_raw).strip() else None
                row = dict(existing_album) if existing_album else {"albumUuid": au}
                row.update(
                    {
                        "albumUuid": au,
                        "name": p.get("name", row.get("name", "")),
                        "coverPath": p.get("coverPath", row.get("coverPath")),
                        "sortOrder": p.get("sortOrder", row.get("sortOrder", 0)),
                        "createdAtMs": p.get("createdAtMs", row.get("createdAtMs", op.timestampMs)),
                        "updatedAtMs": op.timestampMs,
                        "lwwUpsertAtMs": op.timestampMs,
                        "lwwUpsertBy": op.deviceId,
                        "isDeleted": False,
                    }
                )
                if "parentUuid" in p:
                    if parent_uuid is not None and _would_create_album_cycle(au, parent_uuid):
                        rejected_album_cycles += 1
                    else:
                        row["parentUuid"] = parent_uuid
                albums_by_uuid[au] = row

            elif op.opType == "ALBUM_MOVE":
                au = str(p.get("albumUuid") or "").strip()
                if not au:
                    continue
                album = albums_by_uuid.get(au)
                if album is None or album.get("isDeleted"):
                    continue
                parent_raw = p.get("parentUuid")
                parent_uuid = str(parent_raw).strip() if parent_raw is not None and str(parent_raw).strip() else None
                if _would_create_album_cycle(au, parent_uuid):
                    rejected_album_cycles += 1
                    continue
                if not _lww_accept(("album", au, "parentUuid"), clock):
                    continue
                album["parentUuid"] = parent_uuid
                album["updatedAtMs"] = op.timestampMs
                album["lwwParentAtMs"] = op.timestampMs
                album["lwwParentBy"] = op.deviceId

            elif op.opType == "ALBUM_DELETE":
                au = str(p.get("albumUuid") or "").strip()
                if not au or not _lww_accept(("album", au, "isDeleted"), clock):
                    continue
                album = albums_by_uuid.get(au)
                if album is None:
                    album = {"albumUuid": au, "name": "", "createdAtMs": op.timestampMs}
                    albums_by_uuid[au] = album
                album["isDeleted"] = True
                album["parentUuid"] = None
                album["updatedAtMs"] = op.timestampMs
                album["lwwDeletedAtMs"] = op.timestampMs
                album["lwwDeletedBy"] = op.deviceId
                for k in [k for k in album_media_by_key if k[0] == au]:
                    album_media_by_key.pop(k, None)
                for child in albums_by_uuid.values():
                    if child.get("parentUuid") == au:
                        child["parentUuid"] = None

            elif op.opType in ("ALBUM_MEMBER_ADD", "ALBUM_MEMBER_REMOVE"):
                au = str(p.get("albumUuid") or "").strip()
                fp, ref_id = _resolve_media_ref(p)
                target_ref = fp or ref_id
                if not au or not target_ref:
                    continue
                if not _lww_accept(("album_member", au, target_ref), clock):
                    continue
                album = albums_by_uuid.get(au)
                if op.opType == "ALBUM_MEMBER_ADD":
                    if album is not None and album.get("isDeleted"):
                        continue
                    album_media_by_key[(au, target_ref)] = {
                        "albumUuid": au,
                        "filePath": target_ref,
                        "addedAtMs": p.get("addedAtMs", op.timestampMs),
                        "lwwUpdatedAtMs": op.timestampMs,
                        "lwwUpdatedBy": op.deviceId,
                    }
                else:
                    album_media_by_key.pop((au, target_ref), None)

            elif op.opType == "TAG_UPSERT":
                tu = str(p.get("tagUuid") or "").strip()
                if not tu:
                    continue
                del_clock = lww_clocks.get(("tag", tu, "isDeleted"))
                if del_clock is not None and del_clock >= clock:
                    continue
                if not _lww_accept(("tag", tu, "upsert"), clock):
                    continue
                raw_name = str(p.get("name") or "")
                disp_name = _display_tag_name(raw_name) or raw_name
                norm_name = _normalize_tag_key(str(p.get("normalizedName") or disp_name))
                existing_tag = tags_by_uuid.get(tu)
                row = dict(existing_tag) if existing_tag else {"tagUuid": tu}
                row.update(
                    {
                        "tagUuid": tu,
                        "name": disp_name,
                        "normalizedName": norm_name,
                        "colorHex": p.get("colorHex", row.get("colorHex")),
                        "pinned": bool(p.get("pinned", row.get("pinned", False))),
                        "createdAtMs": p.get("createdAtMs", row.get("createdAtMs", op.timestampMs)),
                        "updatedAtMs": op.timestampMs,
                        "lwwUpsertAtMs": op.timestampMs,
                        "lwwUpsertBy": op.deviceId,
                        "isDeleted": False,
                    }
                )
                tags_by_uuid[tu] = row

            elif op.opType == "TAG_DELETE":
                tu = str(p.get("tagUuid") or "").strip()
                if not tu or not _lww_accept(("tag", tu, "isDeleted"), clock):
                    continue
                tag = tags_by_uuid.get(tu)
                if tag is None:
                    tag = {"tagUuid": tu, "name": "", "normalizedName": "", "createdAtMs": op.timestampMs}
                    tags_by_uuid[tu] = tag
                tag["isDeleted"] = True
                tag["updatedAtMs"] = op.timestampMs
                tag["lwwDeletedAtMs"] = op.timestampMs
                tag["lwwDeletedBy"] = op.deviceId
                for k in [k for k in tag_refs_by_key if k[0] == tu]:
                    tag_refs_by_key.pop(k, None)

            elif op.opType in ("TAG_REF_ADD", "TAG_REF_REMOVE"):
                tu = str(p.get("tagUuid") or "").strip()
                fp, ref_id = _resolve_media_ref(p)
                target_ref = fp or ref_id
                if not tu or not target_ref:
                    continue
                if not _lww_accept(("tag_ref", tu, target_ref), clock):
                    continue
                tag = tags_by_uuid.get(tu)
                if op.opType == "TAG_REF_ADD":
                    if tag is not None and tag.get("isDeleted"):
                        continue
                    tag_refs_by_key[(tu, target_ref)] = {
                        "tagUuid": tu,
                        "filePath": target_ref,
                        "createdAtMs": p.get("createdAtMs", op.timestampMs),
                        "lwwUpdatedAtMs": op.timestampMs,
                        "lwwUpdatedBy": op.deviceId,
                    }
                else:
                    tag_refs_by_key.pop((tu, target_ref), None)

            elif op.opType == "PERSON_NAME_SET":
                raw_cu = str(p.get("clusterUuid") or "").strip()
                if not raw_cu:
                    continue
                cu = _resolve_cluster(raw_cu)
                eff_raw_cu = _resolve_cluster_at_clock(raw_cu, clock)
                merge_clock = _resolve_cluster_merge_clock(eff_raw_cu)
                raw_name = p.get("personName")
                name_val = str(raw_name) if raw_name is not None and str(raw_name).strip() else None
                is_premerge_source = (
                    cu != eff_raw_cu and merge_clock is not None and clock < merge_clock
                )
                if is_premerge_source:
                    prev_src_clk = lww_clocks.get(("person", eff_raw_cu, "personName"))
                    if prev_src_clk is not None and prev_src_clk > clock:
                        continue
                    was_raw_directly_set = prev_src_clk is not None
                    lww_clocks[("person", eff_raw_cu, "personName")] = clock
                    raw_meta = cluster_meta_by_uuid.setdefault(
                        eff_raw_cu,
                        {
                            "clusterUuid": eff_raw_cu,
                            "personName": None,
                            "status": "HIDDEN",
                            "createdAt": op.timestampMs,
                        },
                    )
                    raw_meta["personName"] = name_val
                    raw_meta["personNameUpdatedAtMs"] = op.timestampMs
                    raw_meta["personNameUpdatedBy"] = op.deviceId

                    target_meta = cluster_meta_by_uuid.get(cu)
                    is_target_directly_owned = (
                        ("person", cu, "personName") in lww_clocks
                        or (
                            target_meta is not None
                            and bool(target_meta.get("personName"))
                            and cu not in adopted_name_origins
                        )
                    )
                    if is_target_directly_owned:
                        continue

                    cur_origins = adopted_name_origins.get(cu, set())
                    cur_adopted_clk = adopted_name_clocks.get(cu, (0, ""))
                    owner_origins = [
                        o
                        for o in cur_origins
                        if ("person", o, "personName") in lww_clocks
                        and cluster_meta_by_uuid.get(o, {}).get("personName")
                    ]
                    if owner_origins:
                        cur_adopted_merge_path = min(
                            (_resolve_cluster_merge_path(o) for o in owner_origins),
                            default=(),
                        )
                    else:
                        cur_adopted_merge_path = max(
                            (_resolve_cluster_merge_path(o) for o in cur_origins),
                            default=(),
                        )
                    eff_merge_path = _resolve_cluster_merge_path(eff_raw_cu)
                    earlier_merge_supersedes = (
                        bool(eff_merge_path)
                        and bool(cur_adopted_merge_path)
                        and eff_merge_path < cur_adopted_merge_path
                    )
                    is_intermediate_direct_promotion = (
                        not was_raw_directly_set
                        and any(
                            o != eff_raw_cu and eff_raw_cu in _cluster_chain_nodes(o)
                            for o in cur_origins
                        )
                    )
                    chain_nodes = _cluster_chain_nodes(eff_raw_cu)
                    has_directly_owned_intermediate = any(
                        ("person", hop, "personName") in lww_clocks
                        for hop in chain_nodes[1:-1]
                    )
                    if name_val is not None:
                        can_adopt_from_src = (
                            not has_directly_owned_intermediate
                            and (
                                (
                                    eff_raw_cu in cur_origins
                                    and (clock >= cur_adopted_clk or is_intermediate_direct_promotion)
                                )
                                or earlier_merge_supersedes
                                or target_meta is None
                                or not target_meta.get("personName")
                            )
                        )
                        if not can_adopt_from_src:
                            continue
                        adopted_name_origins[cu] = set(chain_nodes[:-1]) or {eff_raw_cu}
                        adopted_name_clocks[cu] = clock
                        final_name: str | None = name_val
                        final_ts: int | None = op.timestampMs
                        final_by: str | None = op.deviceId
                    else:
                        if not (
                            target_meta is not None
                            and target_meta.get("personName")
                            and (
                                eff_raw_cu in cur_origins
                                or any(eff_raw_cu in _cluster_chain_nodes(o) for o in cur_origins)
                            )
                            and (clock >= cur_adopted_clk or is_intermediate_direct_promotion)
                        ):
                            continue
                        for hop in cur_origins:
                            hop_meta = cluster_meta_by_uuid.get(hop)
                            if hop_meta is not None and hop != eff_raw_cu:
                                if ("person", hop, "personName") not in lww_clocks:
                                    hop_meta["personName"] = None
                        fallback_candidates: list[tuple[tuple[tuple[int, str], ...], int, int, str, dict[str, Any]]] = []
                        for other_cu in sorted(cluster_merge_map):
                            if other_cu == eff_raw_cu or other_cu in cur_origins:
                                continue
                            if _resolve_cluster(other_cu) != cu:
                                continue
                            other_chain = _cluster_chain_nodes(other_cu)
                            if any(
                                ("person", hop, "personName") in lww_clocks
                                for hop in other_chain[1:-1]
                            ):
                                continue
                            other_meta = cluster_meta_by_uuid.get(other_cu)
                            if other_meta is not None and other_meta.get("personName"):
                                m_path = _resolve_cluster_merge_path(other_cu)
                                has_direct = 0 if ("person", other_cu, "personName") in lww_clocks else 1
                                chain_len_neg = -len(other_chain)
                                fallback_candidates.append((m_path, has_direct, chain_len_neg, other_cu, other_meta))
                        if fallback_candidates:
                            fallback_candidates.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
                            _, _, _, fb_cu, fb_meta = fallback_candidates[0]
                            fb_clk = lww_clocks.get(("person", fb_cu, "personName"))
                            if fb_clk is None:
                                fb_src_ts = fb_meta.get("personNameUpdatedAtMs")
                                if fb_src_ts is None:
                                    raw_upd = fb_meta.get("updatedAt")
                                    if raw_upd is not None and int(raw_upd) > 0:
                                        fb_src_ts = int(raw_upd)
                                fb_clk = (
                                    int(fb_src_ts) if fb_src_ts is not None else 0,
                                    str(fb_meta.get("personNameUpdatedBy") or ""),
                                )
                            fb_chain = _cluster_chain_nodes(fb_cu)
                            adopted_name_origins[cu] = set(fb_chain[:-1]) or {fb_cu}
                            adopted_name_clocks[cu] = fb_clk
                            final_name = str(fb_meta["personName"])
                            final_ts = fb_clk[0]
                            final_by = fb_clk[1]
                        else:
                            if is_intermediate_direct_promotion:
                                chain_nodes = _cluster_chain_nodes(eff_raw_cu)
                                adopted_name_origins[cu] = set(chain_nodes[:-1]) or {eff_raw_cu}
                            else:
                                adopted_name_origins[cu] = set(cur_origins)
                            adopted_name_clocks[cu] = clock
                            final_name = None
                            final_ts = None
                            final_by = None

                    meta = cluster_meta_by_uuid.setdefault(
                        cu,
                        {
                            "clusterUuid": cu,
                            "status": "ACTIVE",
                            "createdAt": op.timestampMs,
                        },
                    )
                    meta["personName"] = final_name
                    meta["updatedAt"] = op.timestampMs
                    if final_ts is not None:
                        meta["personNameUpdatedAtMs"] = final_ts
                        meta["personNameUpdatedBy"] = final_by
                    else:
                        meta.pop("personNameUpdatedAtMs", None)
                        meta.pop("personNameUpdatedBy", None)
                    for f_row in faces_by_key.values():
                        if _resolve_cluster(str(f_row.get("clusterUuid") or "")) == cu:
                            f_row["clusterUuid"] = cu
                            f_row["personName"] = final_name
                else:
                    if not _lww_accept(("person", cu, "personName"), clock):
                        continue
                    adopted_name_origins.pop(cu, None)
                    adopted_name_clocks.pop(cu, None)
                    meta = cluster_meta_by_uuid.setdefault(
                        cu,
                        {
                            "clusterUuid": cu,
                            "status": "ACTIVE",
                            "createdAt": op.timestampMs,
                        },
                    )
                    meta["personName"] = name_val
                    meta["updatedAt"] = op.timestampMs
                    meta["personNameUpdatedAtMs"] = op.timestampMs
                    meta["personNameUpdatedBy"] = op.deviceId
                    for f_row in faces_by_key.values():
                        if _resolve_cluster(str(f_row.get("clusterUuid") or "")) == cu:
                            f_row["clusterUuid"] = cu
                            f_row["personName"] = name_val

            elif op.opType == "PERSON_HIDE":
                raw_cu = str(p.get("clusterUuid") or "").strip()
                if not raw_cu:
                    continue
                cu = _resolve_cluster(raw_cu)
                merge_clock = _resolve_cluster_merge_clock(raw_cu)
                if cu != raw_cu and merge_clock is not None and clock < merge_clock:
                    continue
                if not _lww_accept(("person", cu, "status"), clock):
                    continue
                is_hidden = bool(p["hidden"]) if "hidden" in p else str(p.get("status") or "").upper() == "HIDDEN"
                meta = cluster_meta_by_uuid.setdefault(
                    cu,
                    {
                        "clusterUuid": cu,
                        "personName": None,
                        "createdAt": op.timestampMs,
                    },
                )
                meta["status"] = "HIDDEN" if is_hidden else "ACTIVE"
                meta["updatedAt"] = op.timestampMs
                meta["statusUpdatedAtMs"] = op.timestampMs
                meta["statusUpdatedBy"] = op.deviceId

            elif op.opType in ("PERSON_TAG_ADD", "PERSON_TAG_REMOVE"):
                raw_cu = str(p.get("clusterUuid") or "").strip()
                raw_tag = str(p.get("tagName") or p.get("normalizedTag") or "")
                norm_tag = _normalize_tag_key(str(p.get("normalizedTag") or raw_tag))
                disp_tag = _display_tag_name(raw_tag) or norm_tag
                if not raw_cu or not norm_tag:
                    continue
                cu = _resolve_cluster(raw_cu)
                eff_raw_cu = _resolve_cluster_at_clock(raw_cu, clock)
                merge_clock = _resolve_cluster_merge_clock(eff_raw_cu)
                is_premerge_source = (
                    cu != eff_raw_cu and merge_clock is not None and clock < merge_clock
                )
                target_key = (cu, norm_tag)
                if is_premerge_source:
                    prev_src_clk = lww_clocks.get(("person_tag", eff_raw_cu, norm_tag))
                    prev_src_op_id = direct_tag_op_ids.get((eff_raw_cu, norm_tag), "")
                    if prev_src_clk is not None and (
                        prev_src_clk > clock
                        or (prev_src_clk == clock and prev_src_op_id > op.opId)
                    ):
                        continue
                    lww_clocks[("person_tag", eff_raw_cu, norm_tag)] = clock
                    direct_tag_op_ids[(eff_raw_cu, norm_tag)] = op.opId
                    direct_tag_active[(eff_raw_cu, norm_tag)] = (op.opType == "PERSON_TAG_ADD")
                    if op.opType == "PERSON_TAG_ADD":
                        direct_tag_displays[(eff_raw_cu, norm_tag)] = disp_tag
                    else:
                        direct_tag_displays.pop((eff_raw_cu, norm_tag), None)
                    raw_pt = cluster_tags_by_key.get((eff_raw_cu, norm_tag))
                    if raw_pt is not None:
                        raw_pt["updatedAtMs"] = op.timestampMs
                        raw_pt["lwwUpdatedAtMs"] = op.timestampMs
                        raw_pt["lwwUpdatedBy"] = op.deviceId

                    existing_pt = cluster_tags_by_key.get(target_key)
                    direct_target_clk = lww_clocks.get(("person_tag", cu, norm_tag))
                    is_target_direct_active = bool(direct_tag_active.get(target_key, False))

                    chain_nodes = _cluster_chain_nodes(eff_raw_cu)
                    if op.opType == "PERSON_TAG_REMOVE":
                        tag_origins = adopted_tag_origins.get(target_key, ())
                        if eff_raw_cu not in tag_origins and not any(
                            eff_raw_cu in _cluster_chain_nodes(o) for o in tag_origins
                        ):
                            continue
                        tag_sources = adopted_tag_sources.get(target_key)
                        if tag_sources is not None:
                            removed_any = False
                            if eff_raw_cu in tag_sources and clock >= tag_sources[eff_raw_cu][:2]:
                                tag_sources.pop(eff_raw_cu, None)
                                removed_any = True
                            for s_cu in [
                                k
                                for k, s_val in tag_sources.items()
                                if eff_raw_cu in _cluster_chain_nodes(k) and s_val[:2] <= clock
                            ]:
                                tag_sources.pop(s_cu, None)
                                removed_any = True
                            if not removed_any:
                                continue
                            if is_target_direct_active:
                                if tag_sources:
                                    _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(tag_sources)
                                    adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                    surviving_origins: set[str] = set()
                                    for s_cu in tag_sources:
                                        surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                    adopted_tag_origins[target_key] = surviving_origins
                                    if existing_pt is not None and not existing_pt.get("isDeleted"):
                                        if direct_target_clk is None or (b_ts, b_dev) > direct_target_clk:
                                            existing_pt["tagName"] = b_disp
                                            existing_pt["updatedAtMs"] = b_ts
                                            existing_pt["lwwUpdatedAtMs"] = b_ts
                                            existing_pt["lwwUpdatedBy"] = b_dev
                                        else:
                                            existing_pt["tagName"] = direct_tag_displays.get(target_key, existing_pt["tagName"])
                                            existing_pt["updatedAtMs"] = direct_target_clk[0]
                                            existing_pt["lwwUpdatedAtMs"] = direct_target_clk[0]
                                            existing_pt["lwwUpdatedBy"] = direct_target_clk[1]
                                else:
                                    adopted_tag_origins.pop(target_key, None)
                                    adopted_tag_clocks.pop(target_key, None)
                                    adopted_tag_sources.pop(target_key, None)
                                    if existing_pt is not None and not existing_pt.get("isDeleted"):
                                        existing_pt["tagName"] = direct_tag_displays.get(target_key, existing_pt["tagName"])
                                        if direct_target_clk is not None:
                                            existing_pt["updatedAtMs"] = direct_target_clk[0]
                                            existing_pt["lwwUpdatedAtMs"] = direct_target_clk[0]
                                            existing_pt["lwwUpdatedBy"] = direct_target_clk[1]
                                continue
                            if tag_sources:
                                _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(tag_sources)
                                adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                surviving_origins = set()
                                for s_cu in tag_sources:
                                    surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                adopted_tag_origins[target_key] = surviving_origins
                                if existing_pt is not None:
                                    existing_pt["tagName"] = b_disp
                                    existing_pt["isDeleted"] = False
                                    existing_pt["updatedAtMs"] = b_ts
                                    existing_pt["lwwUpdatedAtMs"] = b_ts
                                    existing_pt["lwwUpdatedBy"] = b_dev
                                continue
                        elif is_target_direct_active:
                            continue
                        elif clock < adopted_tag_clocks.get(target_key, (0, "")) or (
                            direct_target_clk is not None and clock < direct_target_clk
                        ):
                            continue

                        if is_target_direct_active or existing_pt is None or existing_pt.get("isDeleted"):
                            continue
                        if direct_target_clk is not None and clock < direct_target_clk:
                            continue
                        adopted_tag_clocks[target_key] = clock
                        existing_pt["updatedAtMs"] = op.timestampMs
                        existing_pt["lwwUpdatedAtMs"] = op.timestampMs
                        existing_pt["lwwUpdatedBy"] = op.deviceId
                        existing_pt["isDeleted"] = True
                    else:
                        def _hop_blocks_premerge_add(hop: str) -> bool:
                            hop_clk = lww_clocks.get(("person_tag", hop, norm_tag))
                            if hop_clk is None:
                                return False
                            if clock < hop_clk:
                                return True
                            if clock == hop_clk:
                                hop_active = direct_tag_active.get((hop, norm_tag))
                                if hop_active is False:
                                    return True
                                if hop_active is None:
                                    hop_row = existing_pt if hop == cu else cluster_tags_by_key.get((hop, norm_tag))
                                    if hop_row is not None and bool(hop_row.get("isDeleted")):
                                        return True
                            return False

                        if any(_hop_blocks_premerge_add(hop) for hop in chain_nodes[1:]):
                            continue
                        cur_adopted_clk = adopted_tag_clocks.get(target_key)
                        tag_sources = adopted_tag_sources.setdefault(target_key, {})
                        prev_entry = tag_sources.get(eff_raw_cu)
                        if prev_entry is None or clock >= prev_entry[:2]:
                            tag_sources[eff_raw_cu] = (op.timestampMs, op.deviceId, disp_tag)
                        origins = adopted_tag_origins.setdefault(target_key, set())
                        origins.update(chain_nodes[:-1] or [eff_raw_cu])
                        if cur_adopted_clk is None or clock >= cur_adopted_clk:
                            adopted_tag_clocks[target_key] = clock
                        win_sk, _ = _pick_winning_tag_source(tag_sources)
                        same_origin_eq_update = (
                            cur_adopted_clk is not None
                            and clock == cur_adopted_clk
                            and win_sk == eff_raw_cu
                        )
                        if is_target_direct_active:
                            if (
                                existing_pt is not None
                                and not existing_pt.get("isDeleted")
                                and (direct_target_clk is None or clock > direct_target_clk)
                                and (
                                    cur_adopted_clk is None
                                    or clock > cur_adopted_clk
                                    or same_origin_eq_update
                                )
                            ):
                                existing_pt["tagName"] = disp_tag
                                existing_pt["updatedAtMs"] = op.timestampMs
                                existing_pt["lwwUpdatedAtMs"] = op.timestampMs
                                existing_pt["lwwUpdatedBy"] = op.deviceId
                            continue
                        if (
                            existing_pt is None
                            or existing_pt.get("isDeleted")
                            or cur_adopted_clk is None
                            or clock > cur_adopted_clk
                            or same_origin_eq_update
                        ):
                            cluster_tags_by_key[target_key] = {
                                "clusterUuid": cu,
                                "normalizedTag": norm_tag,
                                "tagName": disp_tag,
                                "createdAtMs": existing_pt.get("createdAtMs", op.timestampMs) if existing_pt else op.timestampMs,
                                "updatedAtMs": op.timestampMs,
                                "lwwUpdatedAtMs": op.timestampMs,
                                "lwwUpdatedBy": op.deviceId,
                                "isDeleted": False,
                            }
                else:
                    prev_clk = lww_clocks.get(("person_tag", cu, norm_tag))
                    prev_op_id = direct_tag_op_ids.get((cu, norm_tag), "")
                    if prev_clk is not None and (
                        prev_clk > clock
                        or (prev_clk == clock and prev_op_id > op.opId)
                    ):
                        continue
                    lww_clocks[("person_tag", cu, norm_tag)] = clock
                    direct_tag_op_ids[(cu, norm_tag)] = op.opId
                    existing_pt = cluster_tags_by_key.get(target_key)
                    if op.opType == "PERSON_TAG_ADD":
                        direct_tag_active[target_key] = True
                        direct_tag_displays[target_key] = disp_tag
                        tag_sources = adopted_tag_sources.get(target_key)
                        best_row_disp, best_row_ts, best_row_dev = disp_tag, op.timestampMs, op.deviceId
                        if tag_sources:
                            for s_cu in [k for k, v in tag_sources.items() if v[:2] <= clock]:
                                tag_sources.pop(s_cu, None)
                            if tag_sources:
                                _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(tag_sources)
                                adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                surviving_origins = set()
                                for s_cu in tag_sources:
                                    surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                adopted_tag_origins[target_key] = surviving_origins
                                if (b_ts, b_dev) > clock:
                                    best_row_disp, best_row_ts, best_row_dev = b_disp, b_ts, b_dev
                            else:
                                adopted_tag_origins.pop(target_key, None)
                                adopted_tag_clocks.pop(target_key, None)
                                adopted_tag_sources.pop(target_key, None)
                        else:
                            adopted_tag_origins.pop(target_key, None)
                            adopted_tag_clocks.pop(target_key, None)
                            adopted_tag_sources.pop(target_key, None)
                        cluster_tags_by_key[target_key] = {
                            "clusterUuid": cu,
                            "normalizedTag": norm_tag,
                            "tagName": best_row_disp,
                            "createdAtMs": existing_pt.get("createdAtMs", op.timestampMs) if existing_pt else op.timestampMs,
                            "updatedAtMs": best_row_ts,
                            "lwwUpdatedAtMs": best_row_ts,
                            "lwwUpdatedBy": best_row_dev,
                            "isDeleted": False,
                        }
                    else:
                        direct_tag_active[target_key] = False
                        direct_tag_displays.pop(target_key, None)
                        tag_sources = adopted_tag_sources.get(target_key)
                        if tag_sources is not None:
                            to_prune = [
                                s_cu
                                for s_cu, s_val in tag_sources.items()
                                if s_val[:2] <= clock
                                or (
                                    _resolve_cluster_merge_clock(s_cu) is not None
                                    and _resolve_cluster_merge_clock(s_cu) <= clock
                                )
                            ]
                            for s_cu in to_prune:
                                tag_sources.pop(s_cu, None)
                            if tag_sources:
                                _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(tag_sources)
                                adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                surviving_origins = set()
                                for s_cu in tag_sources:
                                    surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                adopted_tag_origins[target_key] = surviving_origins
                                cluster_tags_by_key[target_key] = {
                                    "clusterUuid": cu,
                                    "normalizedTag": norm_tag,
                                    "tagName": b_disp,
                                    "createdAtMs": existing_pt.get("createdAtMs", op.timestampMs) if existing_pt else op.timestampMs,
                                    "updatedAtMs": b_ts,
                                    "lwwUpdatedAtMs": b_ts,
                                    "lwwUpdatedBy": b_dev,
                                    "isDeleted": False,
                                }
                                continue
                        elif (
                            target_key in adopted_tag_clocks
                            and clock < adopted_tag_clocks[target_key]
                            and existing_pt is not None
                            and not existing_pt.get("isDeleted")
                        ):
                            continue
                        adopted_tag_origins.pop(target_key, None)
                        adopted_tag_clocks.pop(target_key, None)
                        adopted_tag_sources.pop(target_key, None)
                        cluster_tags_by_key[target_key] = {
                            "clusterUuid": cu,
                            "normalizedTag": norm_tag,
                            "tagName": disp_tag,
                            "createdAtMs": existing_pt.get("createdAtMs", op.timestampMs) if existing_pt else op.timestampMs,
                            "updatedAtMs": op.timestampMs,
                            "lwwUpdatedAtMs": op.timestampMs,
                            "lwwUpdatedBy": op.deviceId,
                            "isDeleted": True,
                        }

            elif op.opType == "FACE_MERGE":
                raw_target_cu = str(p.get("targetClusterUuid") or "").strip()
                if not raw_target_cu:
                    continue
                attach_cu = _resolve_cluster_at_clock(raw_target_cu, clock, op_id=op.opId)
                target_cu = _resolve_cluster(attach_cu)
                sources: list[str] = []
                if p.get("sourceClusterUuid"):
                    sources.append(str(p["sourceClusterUuid"]).strip())
                for s in p.get("sourceClusterUuids") or ():
                    if str(s).strip():
                        sources.append(str(s).strip())
                sources = sorted(dict.fromkeys(sources))
                cluster_meta_by_uuid.setdefault(
                    target_cu,
                    {"clusterUuid": target_cu, "personName": None, "status": "ACTIVE", "createdAt": op.timestampMs},
                )
                for raw_src_cu in sources:
                    src_cu = _resolve_cluster(raw_src_cu)
                    if not raw_src_cu or not src_cu or src_cu == target_cu:
                        continue
                    eff_src = _resolve_cluster_at_clock(raw_src_cu, clock, op_id=op.opId)
                    existing_raw_clk = cluster_merge_clocks.get(raw_src_cu)

                    eff_src_cu: str | None = None
                    eff_attach_cu: str = attach_cu
                    eff_target_cu: str = target_cu
                    eff_merge_clk: tuple[int, str] = clock
                    stale_remerge_from_raw = False
                    raw_chain_spl: list[str] = []

                    if raw_src_cu not in cluster_merge_map:
                        cluster_merge_map[raw_src_cu] = attach_cu
                        cluster_merge_clocks[raw_src_cu] = clock
                        cluster_merge_op_ids[raw_src_cu] = op.opId
                        eff_src_cu = raw_src_cu
                    elif (
                        existing_raw_clk is not None
                        and clock >= existing_raw_clk
                        and eff_src != raw_src_cu
                        and eff_src not in cluster_merge_map
                    ):
                        if (
                            eff_src != attach_cu
                            and eff_src != target_cu
                            and eff_src not in _cluster_chain_nodes(target_cu)
                        ):
                            cluster_merge_map[eff_src] = attach_cu
                            cluster_merge_clocks[eff_src] = clock
                            cluster_merge_op_ids[eff_src] = op.opId
                            eff_src_cu = eff_src
                    elif eff_src in cluster_merge_map:
                        eff_src_clk = cluster_merge_clocks.get(eff_src)
                        eff_src_op = cluster_merge_op_ids.get(eff_src, "")
                        if (
                            eff_src_clk is not None
                            and (
                                eff_src_clk > clock
                                or (eff_src_clk == clock and eff_src_op and eff_src_op > op.opId)
                            )
                            and eff_src != attach_cu
                            and src_cu != target_cu
                        ):
                            # Chronological merge-tree splice: insert eff_src -> attach_cu @ clock
                            # and merge remaining edges > clock from eff_src's chain and attach_cu's chain.
                            edges_a: list[tuple[tuple[int, str], str, int, str]] = []
                            node_a = eff_src
                            seen_a: set[str] = set()
                            while node_a in cluster_merge_map and node_a not in seen_a:
                                seen_a.add(node_a)
                                nxt_a = cluster_merge_map[node_a]
                                clk_a = cluster_merge_clocks.get(node_a)
                                if not nxt_a or clk_a is None:
                                    break
                                edges_a.append((clk_a, cluster_merge_op_ids.get(node_a, ""), 0, nxt_a))
                                node_a = nxt_a

                            edges_b: list[tuple[tuple[int, str], str, int, str]] = []
                            node_b = attach_cu
                            seen_b: set[str] = set()
                            while node_b in cluster_merge_map and node_b not in seen_b:
                                seen_b.add(node_b)
                                nxt_b = cluster_merge_map[node_b]
                                clk_b = cluster_merge_clocks.get(node_b)
                                if not nxt_b or clk_b is None:
                                    break
                                edges_b.append((clk_b, cluster_merge_op_ids.get(node_b, ""), 1, nxt_b))
                                node_b = nxt_b

                            merged_edges = sorted(edges_a + edges_b, key=lambda item: (item[0], item[1], item[2]))
                            cluster_merge_map[eff_src] = attach_cu
                            cluster_merge_clocks[eff_src] = clock
                            cluster_merge_op_ids[eff_src] = op.opId
                            cur_head = attach_cu
                            for e_clk, e_op_id, _, e_next in merged_edges:
                                cluster_merge_map[cur_head] = e_next
                                cluster_merge_clocks[cur_head] = e_clk
                                if e_op_id:
                                    cluster_merge_op_ids[cur_head] = e_op_id
                                else:
                                    cluster_merge_op_ids.pop(cur_head, None)
                                cur_head = e_next
                            new_root = cur_head
                            cluster_merge_map.pop(new_root, None)
                            cluster_merge_clocks.pop(new_root, None)
                            cluster_merge_op_ids.pop(new_root, None)

                            if new_root == src_cu:
                                eff_src_cu = target_cu
                                eff_attach_cu = cluster_merge_map[target_cu]
                                eff_target_cu = src_cu
                                eff_merge_clk = cluster_merge_clocks[target_cu]
                            else:
                                eff_src_cu = src_cu
                                eff_attach_cu = cluster_merge_map[src_cu]
                                eff_target_cu = target_cu
                                eff_merge_clk = cluster_merge_clocks[src_cu]

                            stale_remerge_from_raw = True

                            # Keep adopted origin sets on eff_target_cu up to date with spliced hops.
                            if eff_target_cu in adopted_name_origins:
                                upd_origins = set(adopted_name_origins[eff_target_cu])
                                for o in list(upd_origins):
                                    if _resolve_cluster(o) == eff_target_cu:
                                        upd_origins.update(_cluster_chain_nodes(o)[:-1] or [o])
                                adopted_name_origins[eff_target_cu] = upd_origins
                            for (t_root, nt_k), s_map_k in adopted_tag_sources.items():
                                if t_root == eff_target_cu and (t_root, nt_k) in adopted_tag_origins:
                                    upd_t_o = set(adopted_tag_origins[(t_root, nt_k)])
                                    for s_cu_k in s_map_k:
                                        upd_t_o.update(_cluster_chain_nodes(s_cu_k)[:-1] or [s_cu_k])
                                    adopted_tag_origins[(t_root, nt_k)] = upd_t_o

                            # Reconcile pre-existing adopted names & tag sources on BOTH eff_src_cu
                            # and eff_target_cu (new_root) against newly spliced intermediate hops.
                            raw_chain_spl = _cluster_chain_nodes(eff_src)

                            def _reconcile_spliced_node_name(
                                node_spl: str,
                                *,
                                skip_post_merge_node: tuple[str, tuple[int, str]] | None = None,
                            ) -> None:
                                if node_spl not in raw_chain_spl:
                                    return
                                node_idx_spl = raw_chain_spl.index(node_spl)
                                mid_nodes_spl = raw_chain_spl[1:node_idx_spl]
                                upstream_set_spl = set(raw_chain_spl[:node_idx_spl])
                                if not (
                                    ("person", node_spl, "personName") not in lww_clocks
                                    and node_spl in adopted_name_origins
                                    and (adopted_name_origins[node_spl] & upstream_set_spl)
                                ):
                                    return
                                shadowing_mid: str | None = None
                                for m_idx, m_hop in enumerate(mid_nodes_spl):
                                    if ("person", m_hop, "personName") not in lww_clocks:
                                        continue
                                    m_clk = lww_clocks[("person", m_hop, "personName")]
                                    if (
                                        skip_post_merge_node is not None
                                        and m_hop == skip_post_merge_node[0]
                                        and m_clk >= skip_post_merge_node[1]
                                    ):
                                        continue
                                    m_up = set(raw_chain_spl[: 1 + m_idx])
                                    beaten_by_up = False
                                    for o in (adopted_name_origins[node_spl] & upstream_set_spl):
                                        o_clk = lww_clocks.get(("person", o, "personName"))
                                        if o_clk is not None and o_clk >= clock:
                                            if _resolve_cluster_at_clock(o, o_clk) not in m_up and o_clk > m_clk:
                                                beaten_by_up = True
                                                break
                                    if not beaten_by_up:
                                        shadowing_mid = m_hop
                                if shadowing_mid is not None:
                                    node_meta_spl = cluster_meta_by_uuid.get(node_spl)
                                    fb_cands_spl: list[tuple[tuple[tuple[int, str], ...], int, int, str, dict[str, Any]]] = []
                                    for other_cu in sorted(cluster_merge_map):
                                        if other_cu == node_spl:
                                            continue
                                        if other_cu in upstream_set_spl and other_cu != shadowing_mid:
                                            continue
                                        other_ch = _cluster_chain_nodes(other_cu)
                                        if node_spl not in other_ch:
                                            continue
                                        if other_cu != shadowing_mid and shadowing_mid in other_ch:
                                            continue
                                        n_pos = other_ch.index(node_spl)
                                        if any(("person", h, "personName") in lww_clocks for h in other_ch[1:n_pos]):
                                            continue
                                        o_meta = cluster_meta_by_uuid.get(other_cu)
                                        if o_meta is not None and o_meta.get("personName"):
                                            fb_cands_spl.append((
                                                _resolve_cluster_merge_path(other_cu),
                                                0 if ("person", other_cu, "personName") in lww_clocks else 1,
                                                -len(other_ch),
                                                other_cu,
                                                o_meta,
                                            ))
                                    if fb_cands_spl:
                                        fb_cands_spl.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
                                        _, _, _, fb_cu, fb_meta = fb_cands_spl[0]
                                        fb_clk = lww_clocks.get(("person", fb_cu, "personName"))
                                        if fb_clk is None:
                                            fb_ts = fb_meta.get("personNameUpdatedAtMs")
                                            if fb_ts is None and fb_meta.get("updatedAt"):
                                                fb_ts = int(fb_meta["updatedAt"])
                                            fb_clk = (
                                                int(fb_ts) if fb_ts is not None else 0,
                                                str(fb_meta.get("personNameUpdatedBy") or ""),
                                            )
                                        fb_ch = _cluster_chain_nodes(fb_cu)
                                        adopted_name_origins[node_spl] = set(fb_ch[: fb_ch.index(node_spl)]) or {fb_cu}
                                        adopted_name_clocks[node_spl] = fb_clk
                                        if node_meta_spl is not None:
                                            node_meta_spl["personName"] = str(fb_meta["personName"])
                                            node_meta_spl["personNameUpdatedAtMs"] = fb_clk[0]
                                            node_meta_spl["personNameUpdatedBy"] = fb_clk[1]
                                    else:
                                        adopted_name_origins.pop(node_spl, None)
                                        adopted_name_clocks.pop(node_spl, None)
                                        if node_meta_spl is not None:
                                            node_meta_spl["personName"] = None
                                            node_meta_spl.pop("personNameUpdatedAtMs", None)
                                            node_meta_spl.pop("personNameUpdatedBy", None)

                            def _reconcile_spliced_node_tags(node_spl: str) -> None:
                                if node_spl not in raw_chain_spl:
                                    return
                                node_idx_spl = raw_chain_spl.index(node_spl)
                                mid_nodes_spl = raw_chain_spl[1:node_idx_spl]
                                for (t_cu_spl, nt_spl), t_row_spl in list(cluster_tags_by_key.items()):
                                    if t_cu_spl != node_spl or t_row_spl.get("isDeleted"):
                                        continue
                                    cur_s_spl = adopted_tag_sources.get((node_spl, nt_spl))
                                    if not cur_s_spl:
                                        continue
                                    pruned_spl = False
                                    for m_hop in mid_nodes_spl:
                                        if ("person_tag", m_hop, nt_spl) not in lww_clocks:
                                            continue
                                        m_clk = lww_clocks[("person_tag", m_hop, nt_spl)]
                                        m_act = bool(direct_tag_active.get((m_hop, nt_spl), False))
                                        m_op = direct_tag_op_ids.get((m_hop, nt_spl), "")
                                        for s_cu_k, s_val_k in list(cur_s_spl.items()):
                                            if s_cu_k == m_hop and m_act and s_val_k[:2] == m_clk:
                                                continue
                                            if m_hop in _cluster_chain_nodes(s_cu_k) and (
                                                s_val_k[:2] < m_clk
                                                or (
                                                    s_val_k[:2] == m_clk
                                                    and (
                                                        not m_act
                                                        or _resolve_cluster_at_clock(s_cu_k, s_val_k[:2]) != m_hop
                                                        or direct_tag_op_ids.get((s_cu_k, nt_spl), "") <= m_op
                                                    )
                                                )
                                            ):
                                                cur_s_spl.pop(s_cu_k, None)
                                                pruned_spl = True
                                    if pruned_spl:
                                        if cur_s_spl:
                                            _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_s_spl)
                                            adopted_tag_clocks[(node_spl, nt_spl)] = (b_ts, b_dev)
                                            surv_o: set[str] = set()
                                            for s_cu_k in cur_s_spl:
                                                s_ch = _cluster_chain_nodes(s_cu_k)
                                                surv_o.update(s_ch[: s_ch.index(node_spl)] if node_spl in s_ch else s_ch[:-1])
                                            adopted_tag_origins[(node_spl, nt_spl)] = surv_o or set(cur_s_spl)
                                            if not direct_tag_active.get((node_spl, nt_spl)):
                                                t_row_spl["tagName"] = b_disp
                                                t_row_spl["updatedAtMs"] = b_ts
                                                t_row_spl["lwwUpdatedAtMs"] = b_ts
                                                t_row_spl["lwwUpdatedBy"] = b_dev
                                        else:
                                            adopted_tag_origins.pop((node_spl, nt_spl), None)
                                            adopted_tag_clocks.pop((node_spl, nt_spl), None)
                                            adopted_tag_sources.pop((node_spl, nt_spl), None)
                                            if not direct_tag_active.get((node_spl, nt_spl)):
                                                t_row_spl["isDeleted"] = True

                            _reconcile_spliced_node_name(eff_src_cu)
                            _reconcile_spliced_node_tags(eff_src_cu)
                            _reconcile_spliced_node_name(
                                eff_target_cu,
                                skip_post_merge_node=(eff_src_cu, eff_merge_clk),
                            )
                            _reconcile_spliced_node_tags(eff_target_cu)

                    if eff_src_cu is None:
                        continue

                    eff_attach_chain = _cluster_chain_nodes(eff_attach_cu)
                    eff_intermediate_hops = eff_attach_chain[:-1]
                    eff_target_meta = cluster_meta_by_uuid.setdefault(
                        eff_target_cu,
                        {"clusterUuid": eff_target_cu, "personName": None, "status": "ACTIVE", "createdAt": op.timestampMs},
                    )
                    eff_src_meta = cluster_meta_by_uuid.get(eff_src_cu)
                    if eff_src_meta:
                        target_directly_owned = (
                            ("person", eff_target_cu, "personName") in lww_clocks
                            or (
                                bool(eff_target_meta.get("personName"))
                                and eff_target_cu not in adopted_name_origins
                            )
                        )
                        eff_target_direct_clk = lww_clocks.get(("person", eff_target_cu, "personName"))
                        if eff_target_direct_clk is None and target_directly_owned:
                            raw_t_ts = eff_target_meta.get("personNameUpdatedAtMs")
                            if raw_t_ts is not None:
                                eff_target_direct_clk = (
                                    int(raw_t_ts),
                                    str(eff_target_meta.get("personNameUpdatedBy") or ""),
                                )
                            else:
                                eff_target_direct_clk = (0, "")

                        eff_src_lww_clk = lww_clocks.get(("person", eff_src_cu, "personName"))
                        if eff_src_lww_clk is None and not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                            eff_src_lww_clk = lww_clocks.get(("person", raw_src_cu, "personName"))
                        if eff_src_lww_clk is None:
                            eff_src_lww_clk = adopted_name_clocks.get(eff_src_cu)
                        if eff_src_lww_clk is None and not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                            eff_src_lww_clk = adopted_name_clocks.get(raw_src_cu)
                        post_merge_src_clk = (
                            eff_src_lww_clk
                            if eff_src_lww_clk is not None and eff_src_lww_clk >= eff_merge_clk
                            else None
                        )
                        chrono_hop: str | None = (
                            _resolve_cluster_at_clock(eff_attach_cu, post_merge_src_clk)
                            if post_merge_src_clk is not None
                            else None
                        )
                        chrono_idx: int | None = (
                            eff_intermediate_hops.index(chrono_hop)
                            if chrono_hop is not None and chrono_hop in eff_intermediate_hops
                            else None
                        )

                        has_directly_owned_intermediate = False
                        has_upstream_blocking_hop = False
                        for hop_idx, hop in enumerate(eff_intermediate_hops):
                            if ("person", hop, "personName") not in lww_clocks:
                                continue
                            hop_clk = lww_clocks[("person", hop, "personName")]
                            can_bypass_hop = (
                                post_merge_src_clk is not None
                                and post_merge_src_clk > hop_clk
                                and (
                                    chrono_hop == eff_target_cu
                                    or (chrono_idx is not None and hop_idx <= chrono_idx)
                                )
                            )
                            if not can_bypass_hop:
                                has_directly_owned_intermediate = True
                                if chrono_hop == eff_target_cu or (chrono_idx is not None and hop_idx < chrono_idx):
                                    has_upstream_blocking_hop = True
                                    break

                        src_origins = adopted_name_origins.get(eff_src_cu)
                        if not src_origins and not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                            src_origins = adopted_name_origins.get(raw_src_cu)
                        cur_origins = adopted_name_origins.get(eff_target_cu, set())
                        owner_origins = [
                            o
                            for o in cur_origins
                            if ("person", o, "personName") in lww_clocks
                            and cluster_meta_by_uuid.get(o, {}).get("personName")
                        ]
                        if owner_origins:
                            cur_adopted_merge_path = min(
                                (_resolve_cluster_merge_path(o) for o in owner_origins),
                                default=(),
                            )
                        else:
                            cur_adopted_merge_path = max(
                                (_resolve_cluster_merge_path(o) for o in cur_origins),
                                default=(),
                            )
                        inc_candidates = (set(src_origins) if src_origins else set()) | (
                            {eff_src_cu} if stale_remerge_from_raw else {eff_src_cu, raw_src_cu}
                        )
                        inc_owners = [
                            o
                            for o in inc_candidates
                            if ("person", o, "personName") in lww_clocks
                            and cluster_meta_by_uuid.get(o, {}).get("personName")
                        ]
                        if inc_owners:
                            inc_merge_path = min(
                                (_resolve_cluster_merge_path(o) for o in inc_owners),
                                default=(),
                            )
                        else:
                            inc_merge_path = _resolve_cluster_merge_path(eff_src_cu)
                        earlier_merge_supersedes = (
                            bool(inc_merge_path)
                            and bool(cur_adopted_merge_path)
                            and inc_merge_path < cur_adopted_merge_path
                        )

                        attach_to_target_clk = _resolve_cluster_merge_clock(eff_attach_cu)
                        reaches_target_directly = (
                            post_merge_src_clk is not None
                            and not has_directly_owned_intermediate
                            and (attach_to_target_clk is None or post_merge_src_clk >= attach_to_target_clk)
                        )
                        post_merge_pre_next_hop = (
                            post_merge_src_clk is not None
                            and not has_directly_owned_intermediate
                            and attach_to_target_clk is not None
                            and post_merge_src_clk < attach_to_target_clk
                        )
                        shadowed_origins = [
                            o
                            for o in cur_origins
                            if eff_src_cu in _cluster_chain_nodes(o) or raw_src_cu in _cluster_chain_nodes(o)
                        ]
                        raw_src_direct_clk = lww_clocks.get(("person", raw_src_cu, "personName"))
                        raw_src_beats_eff_src = (
                            raw_src_direct_clk is not None
                            and raw_src_direct_clk >= clock
                            and (
                                raw_src_direct_clk >= eff_merge_clk
                                or (
                                    _resolve_cluster_at_clock(raw_src_cu, raw_src_direct_clk) == eff_src_cu
                                    and (eff_src_lww_clk is None or raw_src_direct_clk > eff_src_lww_clk)
                                )
                            )
                        )
                        origin_beats_eff_src = raw_src_beats_eff_src
                        if not origin_beats_eff_src:
                            for o in shadowed_origins:
                                o_clk = lww_clocks.get(("person", o, "personName"))
                                if o_clk is not None and (
                                    o_clk >= eff_merge_clk
                                    or (
                                        _resolve_cluster_at_clock(o, o_clk) == eff_src_cu
                                        and (eff_src_lww_clk is None or o_clk > eff_src_lww_clk)
                                    )
                                ):
                                    origin_beats_eff_src = True
                                    break

                        shadowed_by_pre_eff_hop = False
                        pre_eff_shadow_clk: tuple[int, str] | None = None
                        pre_eff_shadow_hop: str | None = None
                        if eff_src_lww_clk is None and raw_src_cu != eff_src_cu:
                            raw_chain = _cluster_chain_nodes(raw_src_cu)
                            if eff_src_cu in raw_chain:
                                pre_eff_hops = raw_chain[1 : raw_chain.index(eff_src_cu)]
                                for m_idx in range(len(pre_eff_hops) - 1, -1, -1):
                                    m_hop = pre_eff_hops[m_idx]
                                    if ("person", m_hop, "personName") in lww_clocks:
                                        m_clk = lww_clocks[("person", m_hop, "personName")]
                                        if m_clk < eff_merge_clk:
                                            shadowed_by_pre_eff_hop = True
                                            pre_eff_shadow_clk = m_clk
                                            pre_eff_shadow_hop = m_hop
                                            m_upstream = set(raw_chain[: 1 + m_idx])
                                            for o in ({raw_src_cu} | set(shadowed_origins)):
                                                o_clk = lww_clocks.get(("person", o, "personName"))
                                                if o_clk is not None and o_clk >= clock:
                                                    o_chrono = _resolve_cluster_at_clock(o, o_clk)
                                                    if o_chrono not in m_upstream and o_clk > m_clk:
                                                        shadowed_by_pre_eff_hop = False
                                                        pre_eff_shadow_hop = None
                                                        break
                                        break

                        eff_src_is_direct = ("person", eff_src_cu, "personName") in lww_clocks
                        eff_src_has_name_state = (
                            eff_src_is_direct
                            or eff_src_cu in adopted_name_origins
                            or shadowed_by_pre_eff_hop
                        )
                        eff_shadow_clk = eff_src_lww_clk if eff_src_lww_clk is not None else pre_eff_shadow_clk
                        stale_shadowed_adopted = (
                            stale_remerge_from_raw
                            and not target_directly_owned
                            and not has_directly_owned_intermediate
                            and bool(shadowed_origins)
                            and eff_src_has_name_state
                            and eff_shadow_clk is not None
                            and eff_shadow_clk < eff_merge_clk
                            and not origin_beats_eff_src
                            and (eff_src_is_direct or shadowed_by_pre_eff_hop or earlier_merge_supersedes)
                        )

                        if (
                            post_merge_src_clk is not None
                            and chrono_hop is not None
                            and chrono_hop != eff_target_cu
                            and not has_upstream_blocking_hop
                        ):
                            chrono_hop_clk = lww_clocks.get(("person", chrono_hop, "personName"))
                            if chrono_hop_clk is None or post_merge_src_clk > chrono_hop_clk:
                                lww_clocks[("person", chrono_hop, "personName")] = post_merge_src_clk
                                chrono_hop_meta = cluster_meta_by_uuid.get(chrono_hop)
                                if chrono_hop_meta is not None:
                                    chrono_hop_meta["personName"] = eff_src_meta.get("personName")
                                    chrono_hop_meta["personNameUpdatedAtMs"] = post_merge_src_clk[0]
                                    chrono_hop_meta["personNameUpdatedBy"] = post_merge_src_clk[1]

                        if reaches_target_directly:
                            assert post_merge_src_clk is not None
                            supersedes_target = (
                                (eff_target_direct_clk is None or post_merge_src_clk > eff_target_direct_clk)
                                if target_directly_owned
                                else (post_merge_src_clk > adopted_name_clocks.get(eff_target_cu, (0, "")))
                            )
                            if supersedes_target:
                                eff_name_val = eff_src_meta.get("personName")
                                lww_clocks[("person", eff_target_cu, "personName")] = post_merge_src_clk
                                adopted_name_origins.pop(eff_target_cu, None)
                                adopted_name_clocks.pop(eff_target_cu, None)
                                eff_target_meta["personName"] = eff_name_val
                                eff_target_meta["personNameUpdatedAtMs"] = post_merge_src_clk[0]
                                eff_target_meta["personNameUpdatedBy"] = post_merge_src_clk[1]
                        elif post_merge_pre_next_hop and not target_directly_owned:
                            assert post_merge_src_clk is not None
                            assert chrono_hop is not None
                            if chrono_idx is not None:
                                affected_hops_list = eff_intermediate_hops[: chrono_idx + 1]
                            elif chrono_hop == eff_target_cu:
                                affected_hops_list = list(eff_intermediate_hops)
                            else:
                                affected_hops_list = [eff_attach_cu]
                            affected_hops = set(affected_hops_list) | {eff_attach_cu}
                            cur_has_attached_origin = bool(cur_origins & affected_hops)
                            cur_adopted_clk = adopted_name_clocks.get(eff_target_cu, (0, ""))
                            if eff_src_meta.get("personName"):
                                if (
                                    not eff_target_meta.get("personName")
                                    or earlier_merge_supersedes
                                    or (cur_has_attached_origin and post_merge_src_clk > cur_adopted_clk)
                                ):
                                    eff_target_meta["personName"] = eff_src_meta["personName"]
                                    adopted_name_clocks[eff_target_cu] = post_merge_src_clk
                                    eff_target_meta["personNameUpdatedAtMs"] = post_merge_src_clk[0]
                                    eff_target_meta["personNameUpdatedBy"] = post_merge_src_clk[1]
                                    origins = set(src_origins) if src_origins else set()
                                    origins.add(eff_src_cu)
                                    if not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                                        origins.add(raw_src_cu)
                                    origins.update(eff_intermediate_hops)
                                    adopted_name_origins[eff_target_cu] = origins
                            else:
                                # Explicit post-merge clear on eff_src_cu: retract adopted name if from this branch
                                if (
                                    eff_target_meta.get("personName")
                                    and cur_has_attached_origin
                                    and post_merge_src_clk > cur_adopted_clk
                                ):
                                    for hop in affected_hops_list:
                                        hop_meta = cluster_meta_by_uuid.get(hop)
                                        if hop_meta is not None and (
                                            ("person", hop, "personName") not in lww_clocks
                                            or lww_clocks[("person", hop, "personName")] <= post_merge_src_clk
                                        ):
                                            hop_meta["personName"] = None
                                    fallback_candidates: list[tuple[tuple[tuple[int, str], ...], int, int, str, dict[str, Any]]] = []
                                    excluded = set(cur_origins) | affected_hops | {eff_src_cu}
                                    for other_cu in sorted(cluster_merge_map):
                                        if other_cu in excluded:
                                            continue
                                        if _resolve_cluster(other_cu) != eff_target_cu:
                                            continue
                                        if _resolve_cluster_at_clock(other_cu, post_merge_src_clk) in affected_hops:
                                            continue
                                        other_chain = _cluster_chain_nodes(other_cu)
                                        if any(
                                            ("person", hop, "personName") in lww_clocks
                                            for hop in other_chain[1:-1]
                                        ):
                                            continue
                                        other_meta = cluster_meta_by_uuid.get(other_cu)
                                        if other_meta is not None and other_meta.get("personName"):
                                            m_path = _resolve_cluster_merge_path(other_cu)
                                            has_direct = 0 if ("person", other_cu, "personName") in lww_clocks else 1
                                            chain_len_neg = -len(other_chain)
                                            fallback_candidates.append((m_path, has_direct, chain_len_neg, other_cu, other_meta))
                                    if fallback_candidates:
                                        fallback_candidates.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
                                        _, _, _, fb_cu, fb_meta = fallback_candidates[0]
                                        fb_clk = lww_clocks.get(("person", fb_cu, "personName"))
                                        if fb_clk is None:
                                            fb_src_ts = fb_meta.get("personNameUpdatedAtMs")
                                            if fb_src_ts is None:
                                                raw_upd = fb_meta.get("updatedAt")
                                                if raw_upd is not None and int(raw_upd) > 0:
                                                    fb_src_ts = int(raw_upd)
                                            fb_clk = (
                                                int(fb_src_ts) if fb_src_ts is not None else 0,
                                                str(fb_meta.get("personNameUpdatedBy") or ""),
                                            )
                                        fb_chain = _cluster_chain_nodes(fb_cu)
                                        adopted_name_origins[eff_target_cu] = set(fb_chain[:-1]) or {fb_cu}
                                        adopted_name_clocks[eff_target_cu] = fb_clk
                                        eff_target_meta["personName"] = str(fb_meta["personName"])
                                        eff_target_meta["personNameUpdatedAtMs"] = fb_clk[0]
                                        eff_target_meta["personNameUpdatedBy"] = fb_clk[1]
                                    else:
                                        eff_target_meta["personName"] = None
                                        eff_target_meta.pop("personNameUpdatedAtMs", None)
                                        eff_target_meta.pop("personNameUpdatedBy", None)
                                        adopted_name_origins.pop(eff_target_cu, None)
                                        adopted_name_clocks.pop(eff_target_cu, None)
                        elif stale_shadowed_adopted:
                            if eff_src_meta.get("personName") and not shadowed_by_pre_eff_hop:
                                assert eff_shadow_clk is not None
                                eff_target_meta["personName"] = eff_src_meta["personName"]
                                src_name_clk = eff_shadow_clk
                                adopted_name_clocks[eff_target_cu] = src_name_clk
                                eff_target_meta["personNameUpdatedAtMs"] = src_name_clk[0]
                                eff_target_meta["personNameUpdatedBy"] = src_name_clk[1]
                                origins = set(src_origins) if src_origins else set()
                                origins.add(eff_src_cu)
                                origins.update(eff_intermediate_hops)
                                adopted_name_origins[eff_target_cu] = origins
                            else:
                                fallback_candidates_st: list[tuple[tuple[tuple[int, str], ...], int, int, str, dict[str, Any]]] = []
                                excluded_st = (
                                    set(cur_origins)
                                    | set(eff_intermediate_hops)
                                    | {eff_attach_cu, eff_src_cu, raw_src_cu}
                                )
                                if pre_eff_shadow_hop is not None:
                                    excluded_st.discard(pre_eff_shadow_hop)
                                for other_cu in sorted(cluster_merge_map):
                                    if other_cu in excluded_st:
                                        continue
                                    if _resolve_cluster(other_cu) != eff_target_cu:
                                        continue
                                    other_chain = _cluster_chain_nodes(other_cu)
                                    if other_cu != pre_eff_shadow_hop and (
                                        eff_src_cu in other_chain or raw_src_cu in other_chain
                                    ):
                                        continue
                                    if any(
                                        ("person", hop, "personName") in lww_clocks
                                        for hop in other_chain[1:-1]
                                    ):
                                        continue
                                    other_meta = cluster_meta_by_uuid.get(other_cu)
                                    if other_meta is not None and other_meta.get("personName"):
                                        m_path = _resolve_cluster_merge_path(other_cu)
                                        has_direct = 0 if ("person", other_cu, "personName") in lww_clocks else 1
                                        chain_len_neg = -len(other_chain)
                                        fallback_candidates_st.append((m_path, has_direct, chain_len_neg, other_cu, other_meta))
                                if fallback_candidates_st:
                                    fallback_candidates_st.sort(key=lambda item: (item[0], item[1], item[2], item[3]))
                                    _, _, _, fb_cu, fb_meta = fallback_candidates_st[0]
                                    fb_clk = lww_clocks.get(("person", fb_cu, "personName"))
                                    if fb_clk is None:
                                        fb_src_ts = fb_meta.get("personNameUpdatedAtMs")
                                        if fb_src_ts is None:
                                            raw_upd = fb_meta.get("updatedAt")
                                            if raw_upd is not None and int(raw_upd) > 0:
                                                fb_src_ts = int(raw_upd)
                                        fb_clk = (
                                            int(fb_src_ts) if fb_src_ts is not None else 0,
                                            str(fb_meta.get("personNameUpdatedBy") or ""),
                                        )
                                    fb_chain = _cluster_chain_nodes(fb_cu)
                                    adopted_name_origins[eff_target_cu] = set(fb_chain[:-1]) or {fb_cu}
                                    adopted_name_clocks[eff_target_cu] = fb_clk
                                    eff_target_meta["personName"] = str(fb_meta["personName"])
                                    eff_target_meta["personNameUpdatedAtMs"] = fb_clk[0]
                                    eff_target_meta["personNameUpdatedBy"] = fb_clk[1]
                                else:
                                    eff_target_meta["personName"] = None
                                    eff_target_meta.pop("personNameUpdatedAtMs", None)
                                    eff_target_meta.pop("personNameUpdatedBy", None)
                                    adopted_name_origins.pop(eff_target_cu, None)
                                    adopted_name_clocks.pop(eff_target_cu, None)
                        elif (
                            not target_directly_owned
                            and not has_directly_owned_intermediate
                            and not origin_beats_eff_src
                            and eff_src_meta.get("personName")
                            and (not eff_target_meta.get("personName") or earlier_merge_supersedes)
                        ):
                            eff_target_meta["personName"] = eff_src_meta["personName"]
                            src_name_clk = lww_clocks.get(("person", eff_src_cu, "personName"))
                            if src_name_clk is None and not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                                src_name_clk = lww_clocks.get(("person", raw_src_cu, "personName"))
                            if src_name_clk is None:
                                src_name_clk = adopted_name_clocks.get(eff_src_cu)
                            if src_name_clk is None and not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                                src_name_clk = adopted_name_clocks.get(raw_src_cu)
                            if src_name_clk is None:
                                src_ts = eff_src_meta.get("personNameUpdatedAtMs")
                                if src_ts is None:
                                    raw_upd = eff_src_meta.get("updatedAt")
                                    if raw_upd is not None and int(raw_upd) > 0:
                                        src_ts = int(raw_upd)
                                if src_ts is not None:
                                    src_name_clk = (
                                        int(src_ts),
                                        str(eff_src_meta.get("personNameUpdatedBy") or op.deviceId),
                                    )
                                else:
                                    src_name_clk = (0, "")
                            adopted_name_clocks[eff_target_cu] = src_name_clk
                            eff_target_meta["personNameUpdatedAtMs"] = src_name_clk[0]
                            eff_target_meta["personNameUpdatedBy"] = src_name_clk[1]
                            origins = set(src_origins) if src_origins else set()
                            origins.add(eff_src_cu)
                            if not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                                origins.add(raw_src_cu)
                            origins.update(eff_intermediate_hops)
                            adopted_name_origins[eff_target_cu] = origins

                        adopted_name_origins.pop(eff_src_cu, None)
                        adopted_name_clocks.pop(eff_src_cu, None)
                        if not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                            adopted_name_origins.pop(raw_src_cu, None)
                            adopted_name_clocks.pop(raw_src_cu, None)
                        status_cands: list[tuple[tuple[int, str], str]] = []
                        st_nodes_to_check = (
                            raw_chain_spl[:-1]
                            if stale_remerge_from_raw and raw_chain_spl
                            else [eff_src_cu]
                        )
                        seen_st_nodes: set[str] = set()
                        for st_node in st_nodes_to_check:
                            if not st_node or st_node in seen_st_nodes or st_node == eff_target_cu:
                                continue
                            seen_st_nodes.add(st_node)
                            st_clk = lww_clocks.get(("person", st_node, "status"))
                            if st_clk is None:
                                continue
                            st_merge_clk = _resolve_cluster_merge_clock(st_node) or eff_merge_clk
                            if st_clk >= st_merge_clk:
                                st_meta = cluster_meta_by_uuid.get(st_node)
                                if st_meta is not None and st_meta.get("status"):
                                    status_cands.append((st_clk, str(st_meta["status"])))
                        for st_clk, st_status in sorted(status_cands, key=lambda item: item[0]):
                            if _lww_accept(("person", eff_target_cu, "status"), st_clk):
                                eff_target_meta["status"] = st_status
                                eff_target_meta["statusUpdatedAtMs"] = st_clk[0]
                                eff_target_meta["statusUpdatedBy"] = st_clk[1]
                                eff_target_meta["updatedAt"] = max(
                                    int(eff_target_meta.get("updatedAt") or 0),
                                    st_clk[0],
                                )
                        eff_src_meta["status"] = "HIDDEN"
                        eff_src_meta["updatedAt"] = op.timestampMs

                    for f_row in faces_by_key.values():
                        f_cu = f_row.get("clusterUuid")
                        if (
                            f_cu in (eff_src_cu, eff_target_cu)
                            or (not stale_remerge_from_raw and f_cu == raw_src_cu)
                            or (f_cu is not None and _resolve_cluster(str(f_cu)) == eff_target_cu)
                        ):
                            f_row["clusterUuid"] = eff_target_cu
                            f_row["personName"] = eff_target_meta.get("personName")

                    for (t_cu, norm_tag), tag_row in list(cluster_tags_by_key.items()):
                        if t_cu != eff_src_cu and (stale_remerge_from_raw or t_cu != raw_src_cu):
                            continue
                        target_key = (eff_target_cu, norm_tag)
                        t_direct_clk = lww_clocks.get(("person_tag", t_cu, norm_tag))
                        t_adopted_clk = adopted_tag_clocks.get((t_cu, norm_tag))
                        row_fallback_clk = (
                            int(tag_row.get("lwwUpdatedAtMs", tag_row.get("updatedAtMs", 0)) or 0),
                            str(tag_row.get("lwwUpdatedBy") or ""),
                        )
                        if tag_row.get("isDeleted"):
                            src_tag_clk = t_direct_clk if t_direct_clk is not None else (
                                t_adopted_clk if t_adopted_clk is not None else row_fallback_clk
                            )
                        else:
                            candidates_clk = [c for c in (t_direct_clk, t_adopted_clk) if c is not None]
                            src_tag_clk = max(candidates_clk) if candidates_clk else row_fallback_clk
                        is_premerge_tombstone = bool(tag_row.get("isDeleted")) and src_tag_clk < eff_merge_clk
                        if is_premerge_tombstone:
                            if stale_remerge_from_raw:
                                cur_sources = adopted_tag_sources.get(target_key)
                                if cur_sources:
                                    t_op_id = direct_tag_op_ids.get((t_cu, norm_tag), "")
                                    retracted_any = False
                                    for s_cu in [
                                        k
                                        for k, s_val in cur_sources.items()
                                        if eff_src_cu in _cluster_chain_nodes(k)
                                        and (
                                            s_val[:2] < src_tag_clk
                                            or (
                                                s_val[:2] == src_tag_clk
                                                and (
                                                    _resolve_cluster_at_clock(k, s_val[:2]) != t_cu
                                                    or direct_tag_op_ids.get((k, norm_tag), "") <= t_op_id
                                                )
                                            )
                                        )
                                    ]:
                                        cur_sources.pop(s_cu, None)
                                        retracted_any = True
                                    if retracted_any:
                                        existing_target_row = cluster_tags_by_key.get(target_key)
                                        direct_target_clk = lww_clocks.get(("person_tag", eff_target_cu, norm_tag))
                                        was_target_direct_active = bool(direct_tag_active.get(target_key, False))
                                        if cur_sources:
                                            _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_sources)
                                            adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                            surviving_origins = set()
                                            for s_cu in cur_sources:
                                                surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                            adopted_tag_origins[target_key] = surviving_origins
                                            if existing_target_row is not None and not existing_target_row.get("isDeleted"):
                                                if not was_target_direct_active or (direct_target_clk is None or (b_ts, b_dev) > direct_target_clk):
                                                    existing_target_row["tagName"] = b_disp
                                                    existing_target_row["updatedAtMs"] = b_ts
                                                    existing_target_row["lwwUpdatedAtMs"] = b_ts
                                                    existing_target_row["lwwUpdatedBy"] = b_dev
                                                else:
                                                    existing_target_row["tagName"] = direct_tag_displays.get(target_key, existing_target_row["tagName"])
                                                    existing_target_row["updatedAtMs"] = direct_target_clk[0]
                                                    existing_target_row["lwwUpdatedAtMs"] = direct_target_clk[0]
                                                    existing_target_row["lwwUpdatedBy"] = direct_target_clk[1]
                                        else:
                                            adopted_tag_origins.pop(target_key, None)
                                            adopted_tag_clocks.pop(target_key, None)
                                            adopted_tag_sources.pop(target_key, None)
                                            if existing_target_row is not None and not existing_target_row.get("isDeleted"):
                                                if was_target_direct_active:
                                                    existing_target_row["tagName"] = direct_tag_displays.get(target_key, existing_target_row["tagName"])
                                                    if direct_target_clk is not None:
                                                        existing_target_row["updatedAtMs"] = direct_target_clk[0]
                                                        existing_target_row["lwwUpdatedAtMs"] = direct_target_clk[0]
                                                        existing_target_row["lwwUpdatedBy"] = direct_target_clk[1]
                                                else:
                                                    existing_target_row["isDeleted"] = True
                                                    existing_target_row["updatedAtMs"] = src_tag_clk[0]
                                                    existing_target_row["lwwUpdatedAtMs"] = src_tag_clk[0]
                                                    existing_target_row["lwwUpdatedBy"] = src_tag_clk[1]
                        if not is_premerge_tombstone:
                            post_merge_chrono_hop: str | None = None
                            post_merge_hops_to_check = eff_intermediate_hops
                            src_sources = adopted_tag_sources.get((t_cu, norm_tag))
                            disp_name = str(tag_row.get("tagName") or norm_tag)
                            t_direct_disp = direct_tag_displays.get((t_cu, norm_tag), disp_name)

                            handled_post_merge_tag = False
                            if t_direct_clk is not None and t_direct_clk >= eff_merge_clk:
                                t_op_id = direct_tag_op_ids.get((t_cu, norm_tag), "")
                                t_is_active = bool(direct_tag_active.get((t_cu, norm_tag), not tag_row.get("isDeleted")))
                                chrono_cu = _resolve_cluster_at_clock(eff_attach_cu, t_direct_clk)
                                c_clk = lww_clocks.get(("person_tag", chrono_cu, norm_tag))
                                c_op_id = direct_tag_op_ids.get((chrono_cu, norm_tag), "")
                                post_merge_wins_chrono = (
                                    c_clk is None
                                    or t_direct_clk > c_clk
                                    or (t_direct_clk == c_clk and t_op_id > c_op_id)
                                )
                                if chrono_cu == eff_target_cu:
                                    if post_merge_wins_chrono:
                                        lww_clocks[("person_tag", eff_target_cu, norm_tag)] = t_direct_clk
                                        direct_tag_op_ids[(eff_target_cu, norm_tag)] = t_op_id
                                        direct_tag_active[target_key] = t_is_active
                                        existing_target_row = cluster_tags_by_key.get(target_key)
                                        if t_is_active:
                                            direct_tag_displays[target_key] = t_direct_disp
                                            cur_sources = adopted_tag_sources.get(target_key)
                                            best_row_disp, best_row_ts, best_row_dev = t_direct_disp, t_direct_clk[0], t_direct_clk[1]
                                            if cur_sources:
                                                for s_cu in [k for k, v in cur_sources.items() if v[:2] <= t_direct_clk]:
                                                    cur_sources.pop(s_cu, None)
                                                if cur_sources:
                                                    _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_sources)
                                                    adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                                    surviving_origins = set()
                                                    for s_cu in cur_sources:
                                                        surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                                    adopted_tag_origins[target_key] = surviving_origins
                                                    if (b_ts, b_dev) > t_direct_clk:
                                                        best_row_disp, best_row_ts, best_row_dev = b_disp, b_ts, b_dev
                                                else:
                                                    adopted_tag_origins.pop(target_key, None)
                                                    adopted_tag_clocks.pop(target_key, None)
                                                    adopted_tag_sources.pop(target_key, None)
                                            else:
                                                adopted_tag_origins.pop(target_key, None)
                                                adopted_tag_clocks.pop(target_key, None)
                                                adopted_tag_sources.pop(target_key, None)
                                            cluster_tags_by_key[target_key] = {
                                                "clusterUuid": eff_target_cu,
                                                "normalizedTag": norm_tag,
                                                "tagName": best_row_disp,
                                                "createdAtMs": (
                                                    existing_target_row.get("createdAtMs", tag_row.get("createdAtMs", t_direct_clk[0]))
                                                    if existing_target_row
                                                    else tag_row.get("createdAtMs", t_direct_clk[0])
                                                ),
                                                "updatedAtMs": best_row_ts,
                                                "lwwUpdatedAtMs": best_row_ts,
                                                "lwwUpdatedBy": best_row_dev,
                                                "isDeleted": False,
                                            }
                                        else:
                                            direct_tag_displays.pop(target_key, None)
                                            cur_sources = adopted_tag_sources.get(target_key)
                                            handled_by_fallback = False
                                            if cur_sources is not None:
                                                to_prune = [
                                                    s_cu
                                                    for s_cu, s_val in cur_sources.items()
                                                    if s_val[:2] <= t_direct_clk
                                                    or (
                                                        _resolve_cluster_merge_clock(s_cu) is not None
                                                        and _resolve_cluster_merge_clock(s_cu) <= t_direct_clk
                                                    )
                                                ]
                                                for s_cu in to_prune:
                                                    cur_sources.pop(s_cu, None)
                                                if cur_sources:
                                                    _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_sources)
                                                    adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                                    surviving_origins = set()
                                                    for s_cu in cur_sources:
                                                        surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                                    adopted_tag_origins[target_key] = surviving_origins
                                                    cluster_tags_by_key[target_key] = {
                                                        "clusterUuid": eff_target_cu,
                                                        "normalizedTag": norm_tag,
                                                        "tagName": b_disp,
                                                        "createdAtMs": (
                                                            existing_target_row.get("createdAtMs", tag_row.get("createdAtMs", t_direct_clk[0]))
                                                            if existing_target_row
                                                            else tag_row.get("createdAtMs", t_direct_clk[0])
                                                        ),
                                                        "updatedAtMs": b_ts,
                                                        "lwwUpdatedAtMs": b_ts,
                                                        "lwwUpdatedBy": b_dev,
                                                        "isDeleted": False,
                                                    }
                                                    handled_by_fallback = True
                                            if not handled_by_fallback and not (
                                                target_key in adopted_tag_clocks
                                                and t_direct_clk < adopted_tag_clocks[target_key]
                                                and existing_target_row is not None
                                                and not existing_target_row.get("isDeleted")
                                            ):
                                                adopted_tag_origins.pop(target_key, None)
                                                adopted_tag_clocks.pop(target_key, None)
                                                adopted_tag_sources.pop(target_key, None)
                                                cluster_tags_by_key[target_key] = {
                                                    "clusterUuid": eff_target_cu,
                                                    "normalizedTag": norm_tag,
                                                    "tagName": t_direct_disp,
                                                    "createdAtMs": (
                                                        existing_target_row.get("createdAtMs", tag_row.get("createdAtMs", t_direct_clk[0]))
                                                        if existing_target_row
                                                        else tag_row.get("createdAtMs", t_direct_clk[0])
                                                    ),
                                                    "updatedAtMs": t_direct_clk[0],
                                                    "lwwUpdatedAtMs": t_direct_clk[0],
                                                    "lwwUpdatedBy": t_direct_clk[1],
                                                    "isDeleted": True,
                                                }
                                    handled_post_merge_tag = True
                                else:
                                    # chrono_cu is on [eff_attach_cu, ..., eff_target_cu)
                                    if post_merge_wins_chrono:
                                        lww_clocks[("person_tag", chrono_cu, norm_tag)] = t_direct_clk
                                        direct_tag_op_ids[(chrono_cu, norm_tag)] = t_op_id
                                        direct_tag_active[(chrono_cu, norm_tag)] = t_is_active
                                        if t_is_active:
                                            direct_tag_displays[(chrono_cu, norm_tag)] = t_direct_disp
                                            post_merge_chrono_hop = chrono_cu
                                            if chrono_cu in eff_intermediate_hops:
                                                c_idx = eff_intermediate_hops.index(chrono_cu)
                                                post_merge_hops_to_check = eff_intermediate_hops[c_idx + 1:]
                                        else:
                                            direct_tag_displays.pop((chrono_cu, norm_tag), None)
                                            cur_sources = adopted_tag_sources.get(target_key)
                                            existing_target_row = cluster_tags_by_key.get(target_key)
                                            direct_target_clk = lww_clocks.get(("person_tag", eff_target_cu, norm_tag))
                                            was_target_direct_active = bool(direct_tag_active.get(target_key, False))
                                            if cur_sources is not None:
                                                removed_any_chrono = False
                                                for s_cu in [
                                                    k
                                                    for k, s_val in cur_sources.items()
                                                    if (k == chrono_cu or chrono_cu in _cluster_chain_nodes(k))
                                                    and s_val[:2] <= t_direct_clk
                                                ]:
                                                    cur_sources.pop(s_cu, None)
                                                    removed_any_chrono = True
                                                if removed_any_chrono:
                                                    if cur_sources:
                                                        _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_sources)
                                                        adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                                        surviving_origins = set()
                                                        for s_cu in cur_sources:
                                                            surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                                        adopted_tag_origins[target_key] = surviving_origins
                                                        if existing_target_row is not None and not existing_target_row.get("isDeleted"):
                                                            if not was_target_direct_active or (direct_target_clk is None or (b_ts, b_dev) > direct_target_clk):
                                                                existing_target_row["tagName"] = b_disp
                                                                existing_target_row["updatedAtMs"] = b_ts
                                                                existing_target_row["lwwUpdatedAtMs"] = b_ts
                                                                existing_target_row["lwwUpdatedBy"] = b_dev
                                                            else:
                                                                existing_target_row["tagName"] = direct_tag_displays.get(target_key, existing_target_row["tagName"])
                                                                existing_target_row["updatedAtMs"] = direct_target_clk[0]
                                                                existing_target_row["lwwUpdatedAtMs"] = direct_target_clk[0]
                                                                existing_target_row["lwwUpdatedBy"] = direct_target_clk[1]
                                                    else:
                                                        adopted_tag_origins.pop(target_key, None)
                                                        adopted_tag_clocks.pop(target_key, None)
                                                        adopted_tag_sources.pop(target_key, None)
                                                        if existing_target_row is not None and not existing_target_row.get("isDeleted"):
                                                            if was_target_direct_active:
                                                                existing_target_row["tagName"] = direct_tag_displays.get(target_key, existing_target_row["tagName"])
                                                                if direct_target_clk is not None:
                                                                    existing_target_row["updatedAtMs"] = direct_target_clk[0]
                                                                    existing_target_row["lwwUpdatedAtMs"] = direct_target_clk[0]
                                                                    existing_target_row["lwwUpdatedBy"] = direct_target_clk[1]
                                                            else:
                                                                existing_target_row["isDeleted"] = True
                                                                existing_target_row["updatedAtMs"] = t_direct_clk[0]
                                                                existing_target_row["lwwUpdatedAtMs"] = t_direct_clk[0]
                                                                existing_target_row["lwwUpdatedBy"] = t_direct_clk[1]
                                            handled_post_merge_tag = True
                                    else:
                                        # chrono_cu already beat t_cu's post-merge op
                                        handled_post_merge_tag = True

                            if not handled_post_merge_tag:
                                src_tag_origins = adopted_tag_origins.get((t_cu, norm_tag))
                                tag_origins = set(src_tag_origins) if src_tag_origins else set()
                                tag_origins.add(t_cu)
                                tag_origins.add(eff_src_cu)
                                if not stale_remerge_from_raw and raw_src_cu != eff_src_cu:
                                    tag_origins.add(raw_src_cu)
                                tag_origins.update(eff_intermediate_hops)

                                if post_merge_chrono_hop is not None:
                                    incoming_sources = {
                                        post_merge_chrono_hop: (t_direct_clk[0], t_direct_clk[1], t_direct_disp)  # type: ignore[index]
                                    }
                                    tag_origins.add(post_merge_chrono_hop)
                                elif src_sources:
                                    incoming_sources = dict(src_sources)
                                    if (
                                        t_direct_clk is not None
                                        and not tag_row.get("isDeleted")
                                        and direct_tag_active.get((t_cu, norm_tag), True)
                                    ):
                                        incoming_sources[t_cu] = (t_direct_clk[0], t_direct_clk[1], t_direct_disp)
                                else:
                                    incoming_sources = {
                                        t_cu: (
                                            src_tag_clk[0],
                                            src_tag_clk[1],
                                            t_direct_disp if direct_tag_active.get((t_cu, norm_tag)) else disp_name,
                                        )
                                    }

                                if not tag_row.get("isDeleted") and stale_remerge_from_raw and t_direct_clk is not None and t_cu in incoming_sources:
                                    t_op_id_inc = direct_tag_op_ids.get((t_cu, norm_tag), "")
                                    t_beaten = False
                                    for s_k in cluster_merge_map:
                                        if t_cu not in _cluster_chain_nodes(s_k) or s_k == t_cu:
                                            continue
                                        s_k_clk = lww_clocks.get(("person_tag", s_k, norm_tag))
                                        if s_k_clk is not None and s_k_clk >= t_direct_clk and _resolve_cluster_at_clock(s_k, s_k_clk) == t_cu:
                                            if s_k_clk > t_direct_clk or direct_tag_op_ids.get((s_k, norm_tag), "") > t_op_id_inc:
                                                t_beaten = True
                                                break
                                    if t_beaten:
                                        incoming_sources.pop(t_cu, None)

                                if not tag_row.get("isDeleted") and post_merge_hops_to_check:
                                    for hop in post_merge_hops_to_check:
                                        hop_clk = lww_clocks.get(("person_tag", hop, norm_tag))
                                        if hop_clk is not None:
                                            hop_active = direct_tag_active.get((hop, norm_tag))
                                            if hop_active is None:
                                                hop_row = cluster_tags_by_key.get((hop, norm_tag))
                                                hop_active = bool(hop_row is not None and not hop_row.get("isDeleted"))
                                            if hop_active:
                                                incoming_sources = {
                                                    sk: sv for sk, sv in incoming_sources.items() if sv[:2] >= hop_clk
                                                }
                                            else:
                                                incoming_sources = {
                                                    sk: sv for sk, sv in incoming_sources.items() if sv[:2] > hop_clk
                                                }

                                if not tag_row.get("isDeleted") and not incoming_sources:
                                    adopted_tag_origins.pop((t_cu, norm_tag), None)
                                    adopted_tag_clocks.pop((t_cu, norm_tag), None)
                                    adopted_tag_sources.pop((t_cu, norm_tag), None)
                                    tag_row["isDeleted"] = True
                                    continue

                                if target_key not in cluster_tags_by_key:
                                    merged_tag = dict(tag_row)
                                    merged_tag["clusterUuid"] = eff_target_cu
                                    if not merged_tag.get("isDeleted"):
                                        _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(incoming_sources)
                                        merged_tag["tagName"] = b_disp
                                        merged_tag["updatedAtMs"] = b_ts
                                        merged_tag["lwwUpdatedAtMs"] = b_ts
                                        merged_tag["lwwUpdatedBy"] = b_dev
                                        cluster_tags_by_key[target_key] = merged_tag
                                        surviving_origins = set(tag_origins)
                                        for s_cu in incoming_sources:
                                            surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                        adopted_tag_origins[target_key] = surviving_origins
                                        adopted_tag_clocks[target_key] = (b_ts, b_dev)
                                        adopted_tag_sources[target_key] = incoming_sources
                                    else:
                                        cluster_tags_by_key[target_key] = merged_tag
                                        adopted_tag_origins.pop(target_key, None)
                                        adopted_tag_clocks.pop(target_key, None)
                                        adopted_tag_sources.pop(target_key, None)
                                else:
                                    target_tag_row = cluster_tags_by_key[target_key]
                                    direct_target_clk = lww_clocks.get(("person_tag", eff_target_cu, norm_tag))
                                    was_target_direct_active = bool(direct_tag_active.get(target_key, False))
                                    if direct_target_clk is not None:
                                        if was_target_direct_active:
                                            filtered_sources = {
                                                sk: sv for sk, sv in incoming_sources.items() if sv[:2] >= direct_target_clk
                                            }
                                        else:
                                            filtered_sources = {
                                                sk: sv for sk, sv in incoming_sources.items() if sv[:2] > direct_target_clk
                                            }
                                    else:
                                        filtered_sources = dict(incoming_sources)
                                    if was_target_direct_active:
                                        if not tag_row.get("isDeleted") and filtered_sources:
                                            cur_adopted_clk = adopted_tag_clocks.get(target_key)
                                            cur_sources = adopted_tag_sources.setdefault(target_key, {})
                                            cur_had_sources = bool(cur_sources)
                                            adopted_tag_origins.setdefault(target_key, set()).update(tag_origins)
                                            cur_sources.update(filtered_sources)
                                            _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_sources)
                                            best_clk = (b_ts, b_dev)
                                            if cur_adopted_clk is None or best_clk >= cur_adopted_clk:
                                                adopted_tag_clocks[target_key] = best_clk
                                            if (
                                                (direct_target_clk is None or best_clk > direct_target_clk)
                                                and (
                                                    cur_adopted_clk is None
                                                    or best_clk > cur_adopted_clk
                                                    or (cur_had_sources and best_clk == cur_adopted_clk)
                                                )
                                            ):
                                                target_tag_row["tagName"] = b_disp
                                                target_tag_row["updatedAtMs"] = b_ts
                                                target_tag_row["lwwUpdatedAtMs"] = b_ts
                                                target_tag_row["lwwUpdatedBy"] = b_dev
                                    elif not target_tag_row.get("isDeleted") and target_key in adopted_tag_origins:
                                        if not tag_row.get("isDeleted") and filtered_sources:
                                            cur_adopted_clk = adopted_tag_clocks.get(target_key, (0, ""))
                                            cur_sources = adopted_tag_sources.setdefault(target_key, {})
                                            cur_had_sources = bool(cur_sources)
                                            adopted_tag_origins[target_key].update(tag_origins)
                                            cur_sources.update(filtered_sources)
                                            _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(cur_sources)
                                            best_clk = (b_ts, b_dev)
                                            if best_clk > cur_adopted_clk or (
                                                cur_had_sources and best_clk == cur_adopted_clk
                                            ):
                                                merged_tag = dict(tag_row)
                                                merged_tag["clusterUuid"] = eff_target_cu
                                                merged_tag["createdAtMs"] = target_tag_row.get(
                                                    "createdAtMs", tag_row.get("createdAtMs", b_ts)
                                                )
                                                merged_tag["tagName"] = b_disp
                                                merged_tag["updatedAtMs"] = b_ts
                                                merged_tag["lwwUpdatedAtMs"] = b_ts
                                                merged_tag["lwwUpdatedBy"] = b_dev
                                                cluster_tags_by_key[target_key] = merged_tag
                                                adopted_tag_clocks[target_key] = best_clk
                                    else:
                                        if not tag_row.get("isDeleted") and filtered_sources:
                                            _, (b_ts, b_dev, b_disp) = _pick_winning_tag_source(filtered_sources)
                                            best_inc_clk = (b_ts, b_dev)
                                            if target_tag_row.get("isDeleted"):
                                                should_adopt = direct_target_clk is None or best_inc_clk > direct_target_clk
                                            else:
                                                target_tag_clk = (
                                                    direct_target_clk
                                                    if direct_target_clk is not None
                                                    else (
                                                        int(target_tag_row.get("lwwUpdatedAtMs", target_tag_row.get("updatedAtMs", 0)) or 0),
                                                        str(target_tag_row.get("lwwUpdatedBy") or ""),
                                                    )
                                                )
                                                should_adopt = best_inc_clk >= target_tag_clk
                                            if should_adopt:
                                                merged_tag = dict(tag_row)
                                                merged_tag["clusterUuid"] = eff_target_cu
                                                merged_tag["tagName"] = b_disp
                                                merged_tag["updatedAtMs"] = b_ts
                                                merged_tag["lwwUpdatedAtMs"] = b_ts
                                                merged_tag["lwwUpdatedBy"] = b_dev
                                                cluster_tags_by_key[target_key] = merged_tag
                                                surviving_origins = set()
                                                for s_cu in filtered_sources:
                                                    surviving_origins.update(_cluster_chain_nodes(s_cu)[:-1] or [s_cu])
                                                adopted_tag_origins[target_key] = surviving_origins
                                                adopted_tag_clocks[target_key] = best_inc_clk
                                                adopted_tag_sources[target_key] = dict(filtered_sources)
                        adopted_tag_origins.pop((t_cu, norm_tag), None)
                        adopted_tag_clocks.pop((t_cu, norm_tag), None)
                        adopted_tag_sources.pop((t_cu, norm_tag), None)
                        tag_row["isDeleted"] = True
                    eff_target_meta["updatedAt"] = op.timestampMs

            elif op.opType == "FACE_REMOVE_OR_REASSIGN":
                face_key = str(p.get("faceKey") or "").strip()
                if not face_key or not _lww_accept(("face_struct", face_key), clock):
                    continue
                action = str(p.get("action") or "").strip().upper()
                raw_target_cu = str(p.get("targetClusterUuid") or "").strip() or None
                target_cu = _resolve_cluster(raw_target_cu) if raw_target_cu is not None else None
                if action == "REMOVE" or (action == "" and target_cu is None):
                    removed_face_keys.add(face_key)
                    reassigned_faces.pop(face_key, None)
                    for k in [k for k, row in faces_by_key.items() if row.get("faceKey") == face_key or k[1] == face_key]:
                        faces_by_key.pop(k, None)
                elif action == "REASSIGN" and target_cu is not None:
                    removed_face_keys.discard(face_key)
                    reassigned_faces[face_key] = target_cu
                    target_name = cluster_meta_by_uuid.get(target_cu, {}).get("personName")
                    for k, row in faces_by_key.items():
                        if row.get("faceKey") == face_key or k[1] == face_key:
                            row["clusterUuid"] = target_cu
                            if target_name is not None:
                                row["personName"] = target_name

        reassigned_faces = {
            fk: _resolve_cluster(cu)
            for fk, cu in reassigned_faces.items()
        }

        compacted_payload = SnapshotPayload(
            library_id=base.library_id,
            media=sorted(media_by_path.values(), key=lambda r: str(r.get("filePath") or "")),
            faces=sorted(faces_by_key.values(), key=lambda r: (str(r.get("filePath") or ""), str(r.get("faceKey") or r.get("faceId") or ""))),
            embeddings=sorted(embeddings_by_key.values(), key=lambda r: (str(r.get("filePath") or ""), str(r.get("spaceId") or ""))),
            video_segment_embeddings=sorted(video_segs_by_key.values(), key=lambda r: (str(r.get("filePath") or ""), str(r.get("spaceId") or ""), int(r.get("segmentIndex", 0)))),
            fts=sorted(fts_by_path.values(), key=lambda r: str(r.get("filePath") or "")),
            analysis_state=sorted(analysis_by_key.values(), key=lambda r: (str(r.get("filePath") or ""), str(r.get("stageId") or ""))),
            feature_store=sorted(feature_by_key.values(), key=lambda r: (str(r.get("filePath") or ""), str(r.get("pluginId") or ""))),
            face_cluster_meta=sorted(cluster_meta_by_uuid.values(), key=lambda r: str(r.get("clusterUuid") or "")),
            face_cluster_prototypes=sorted(cluster_proto_by_key.values(), key=lambda r: (str(r.get("generation") or ""), str(r.get("clusterId") or ""), int(r.get("prototypeIndex", 0)))),
            face_cluster_tags=sorted(cluster_tags_by_key.values(), key=lambda r: (str(r.get("clusterUuid") or ""), str(r.get("normalizedTag") or ""))),
            custom_albums=sorted(albums_by_uuid.values(), key=lambda r: str(r.get("albumUuid") or "")),
            custom_album_media=sorted(album_media_by_key.values(), key=lambda r: (str(r.get("albumUuid") or ""), str(r.get("filePath") or ""))),
            user_tags=sorted(tags_by_uuid.values(), key=lambda r: str(r.get("tagUuid") or "")),
            media_tag_refs=sorted(tag_refs_by_key.values(), key=lambda r: (str(r.get("tagUuid") or ""), str(r.get("filePath") or ""))),
            deletion_tombstones=sorted(tombstones_by_path.values(), key=lambda r: str(r.get("filePath") or "")),
            spaces=spaces_list,
            compacted_patches=compacted_patches,
            compacted_delta_offsets=new_offsets,
        )
        return CompactionOutput(
            payload=compacted_payload,
            prev_manifest=prev_manifest,
            newly_compacted_patch_rels=newly_compacted_patch_rels,
            compacted_delta_offsets=new_offsets,
            rejected_album_cycles=rejected_album_cycles,
            applied_delta_ops=len(ops),
            removed_face_keys=frozenset(removed_face_keys),
            reassigned_faces=reassigned_faces,
            lww_clocks=lww_clocks,
            cluster_merge_map=cluster_merge_map,
            cluster_merge_clocks=cluster_merge_clocks,
            adopted_name_origins=adopted_name_origins,
            adopted_name_clocks=adopted_name_clocks,
            adopted_tag_origins=adopted_tag_origins,
            adopted_tag_clocks=adopted_tag_clocks,
            adopted_tag_sources=adopted_tag_sources,
            direct_tag_active=direct_tag_active,
            direct_tag_displays=direct_tag_displays,
            direct_tag_op_ids=direct_tag_op_ids,
            cluster_merge_op_ids=cluster_merge_op_ids,
        )

    def compact_and_publish(
        self,
        *,
        base_snapshot: SnapshotPayload | None = None,
        task_id: str | None = None,
        thumbs: Mapping[str, bytes] | None = None,
        text_packages: Mapping[str, bytes] | None = None,
    ) -> CompactionResult:
        output = self.load_and_compact(base_snapshot=base_snapshot)
        manifest = self._snapshot_writer.publish_atomic(
            output.payload,
            task_id=task_id,
            thumbs=thumbs,
            text_packages=text_packages,
            prev_manifest=output.prev_manifest,
        )
        self.persist_lww_state(manifest.snapshotDir, output)
        # Cleanup compacted patch archives ONLY AFTER manifest.current.json swap succeeds.
        for patch_rel in output.newly_compacted_patch_rels:
            self._transport.delete_file(patch_rel)

        return CompactionResult(
            manifest=manifest,
            payload=output.payload,
            compacted_patches=[Path(p).name for p in output.newly_compacted_patch_rels],
            compacted_delta_offsets=output.compacted_delta_offsets,
            rejected_album_cycles=output.rejected_album_cycles,
            applied_delta_ops=output.applied_delta_ops,
            removed_face_keys=output.removed_face_keys,
            reassigned_faces=output.reassigned_faces,
        )
