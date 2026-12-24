"""Portable `.localalbum/` library protocol constants, deterministic key helpers, and models."""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
from dataclasses import dataclass, field
from decimal import ROUND_HALF_UP, Decimal
from pathlib import Path
from typing import Any, Literal, Sequence

PROTOCOL_VERSION = 1
LOCALALBUM_DIR = ".localalbum"
LIBRARY_JSON_REL = ".localalbum/library.json"
SCAN_LEASE_JSON_REL = ".localalbum/locks/scan.lease.json"
MANIFEST_CURRENT_JSON_REL = ".localalbum/snapshots/manifest.current.json"
SNAPSHOTS_DIR_REL = ".localalbum/snapshots"
PATCHES_DIR_REL = ".localalbum/patches"
DELTAS_DIR_REL = ".localalbum/deltas"
MODELS_DIR_REL = ".localalbum/models"
THUMBS_DIR_REL = ".localalbum/thumbs"
THUMBS_PACKS_DIR_REL = ".localalbum/thumbs/packs"
THUMBS_PACKS_MANIFEST_REL = ".localalbum/thumbs/packs/manifest.json"
THUMB_PACK_MAGIC = b"LATP0001"
THUMB_PACK_IDX_HEADER = "# LATI 1\n"
DEFAULT_THUMB_PACK_TARGET_BYTES = 32 * 1024 * 1024
STAGING_DIR_REL = ".localalbum/.staging"

EXT_SCHEME = "ext://"
HEAD_FINGERPRINT_WINDOW_BYTES = 4096

THUMB_KINDS: frozenset[str] = frozenset({"grid", "preview", "faces"})
THUMB_GRID_PX = 256
THUMB_PREVIEW_PX = 1280
THUMB_FACES_PX = 192

SYNC_TIERS: frozenset[str] = frozenset({"LOCAL", "MOBILE_FALLBACK", "PC_HIGH"})
DEFAULT_IGNORE_DIR_NAMES: frozenset[str] = frozenset(
    {".thumbnails", ".thumbnails2", "thumbnail", "thumbnails", ".git", ".svn"}
)

DELTA_OP_TYPES: frozenset[str] = frozenset(
    {
        # Media & trash
        "FAVORITE",
        "TRASH",
        "PURGE",
        # Albums
        "ALBUM_UPSERT",
        "ALBUM_MOVE",
        "ALBUM_DELETE",
        "ALBUM_MEMBER_ADD",
        "ALBUM_MEMBER_REMOVE",
        # User tags
        "TAG_UPSERT",
        "TAG_DELETE",
        "TAG_REF_ADD",
        "TAG_REF_REMOVE",
        # Faces & persons
        "PERSON_NAME_SET",
        "PERSON_TAG_ADD",
        "PERSON_TAG_REMOVE",
        "PERSON_HIDE",
        "FACE_MERGE",
        "FACE_REMOVE_OR_REASSIGN",
    }
)

_HEX_RE = re.compile(r"^[0-9a-f]+$")
_DECIMAL_THOUSAND = Decimal(1000)
_DECIMAL_ONE = Decimal("1")


def _validate_library_id(library_id: str) -> str:
    if not isinstance(library_id, str) or not library_id or not library_id.strip():
        raise ValueError("library_id must be a non-empty string")
    if "\0" in library_id or "/" in library_id or "\\" in library_id or ".." in library_id:
        raise ValueError(f"Invalid library_id: {library_id!r}")
    return library_id


def normalize_rel_path(rel_path: str) -> str:
    """Normalize a library-relative POSIX path, rejecting backslashes and traversal."""
    if not isinstance(rel_path, str):
        raise ValueError("relative_path must be a string")
    if "\0" in rel_path:
        raise ValueError("relative_path must not contain NUL bytes")
    if "\\" in rel_path:
        raise ValueError(f"relative_path must use POSIX '/' separators: {rel_path!r}")
    if not rel_path.strip():
        raise ValueError("relative_path must not be empty")

    segments: list[str] = []
    for seg in rel_path.split("/"):
        if seg == "":
            continue
        if seg in (".", ".."):
            raise ValueError(f"relative_path traversal segment {seg!r} is forbidden: {rel_path!r}")
        segments.append(seg)

    if not segments:
        raise ValueError(f"relative_path must contain at least one path segment: {rel_path!r}")
    return "/".join(segments)


def to_external_path(library_id: str, relative_path: str) -> str:
    """Construct canonical virtual URI `ext://<libraryId>/<posixRelativePath>`."""
    lib_id = _validate_library_id(library_id)
    norm_rel = normalize_rel_path(relative_path)
    return f"{EXT_SCHEME}{lib_id}/{norm_rel}"


def parse_external_path(ext_path: str) -> tuple[str, str] | None:
    """Parse `ext://<libraryId>/<posixRelativePath>` or return None if invalid."""
    if not isinstance(ext_path, str) or not ext_path.startswith(EXT_SCHEME):
        return None
    rest = ext_path[len(EXT_SCHEME) :]
    if "/" not in rest:
        return None
    lib_id, rel_part = rest.split("/", 1)
    try:
        valid_lib = _validate_library_id(lib_id)
        norm_rel = normalize_rel_path(rel_part)
    except ValueError:
        return None
    return valid_lib, norm_rel


def compute_fingerprint_head(data: bytes | bytearray | memoryview) -> str:
    """Compute SHA-256 hex digest over at most the first 4096 bytes (HeadFingerprint contract)."""
    if not isinstance(data, (bytes, bytearray, memoryview)):
        raise TypeError("data must be bytes-like")
    window = bytes(data[:HEAD_FINGERPRINT_WINDOW_BYTES])
    return hashlib.sha256(window).hexdigest()


def compute_media_key(
    library_id: str,
    relative_path: str,
    file_size: int,
    fingerprint_head: str,
) -> str:
    """Compute deterministic lowercase SHA-256 `mediaKey` matching Android MediaLocator."""
    lib_id = _validate_library_id(library_id)
    norm_rel = normalize_rel_path(relative_path)
    if isinstance(file_size, bool) or not isinstance(file_size, int) or file_size < 0:
        raise ValueError(f"file_size must be a non-negative integer, got {file_size!r}")
    if not isinstance(fingerprint_head, str):
        raise ValueError("fingerprint_head must be a hex string")
    norm_fp = fingerprint_head.strip().lower()
    if not norm_fp or not _HEX_RE.fullmatch(norm_fp):
        raise ValueError(f"fingerprint_head must be non-empty hex, got {fingerprint_head!r}")

    payload = f"{lib_id}\0{norm_rel}\0{file_size}\0{norm_fp}".encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def _quantize_thousandth(value: float) -> int:
    if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value):
        raise ValueError(f"bounding box coordinate must be a finite number, got {value!r}")
    clamped = max(0.0, min(1.0, float(value)))
    if clamped == 0.0:
        return 0
    return int(
        (Decimal(str(clamped)) * _DECIMAL_THOUSAND).quantize(_DECIMAL_ONE, rounding=ROUND_HALF_UP)
    )


def compute_face_key(media_key: str, box_norm: tuple[float, float, float, float]) -> str:
    """Compute deterministic lowercase SHA-256 `faceKey` from `mediaKey` and normalized box."""
    if not isinstance(media_key, str):
        raise ValueError("media_key must be a string")
    norm_mk = media_key.strip().lower()
    if len(norm_mk) != 64 or not _HEX_RE.fullmatch(norm_mk):
        raise ValueError(f"media_key must be a 64-char hex SHA-256 digest, got {media_key!r}")
    if len(box_norm) != 4:
        raise ValueError(f"box_norm must have 4 coordinates (left, top, right, bottom), got {box_norm!r}")

    ql, qt, qr, qb = (_quantize_thousandth(v) for v in box_norm)
    payload = f"{norm_mk}\0{ql},{qt},{qr},{qb}".encode("utf-8")
    return hashlib.sha256(payload).hexdigest()


def thumb_rel_path(kind: Literal["grid", "preview", "faces"], key: str) -> str:
    """Return `.localalbum/thumbs/{kind}/{key[0:2]}/{key[2:4]}/{key}.webp`."""
    if kind not in THUMB_KINDS:
        raise ValueError(f"Invalid thumbnail kind {kind!r}; expected one of {sorted(THUMB_KINDS)}")
    if not isinstance(key, str):
        raise ValueError("key must be a hex string")
    norm_key = key.strip().lower()
    if len(norm_key) < 4 or not _HEX_RE.fullmatch(norm_key):
        raise ValueError(f"key must be hex with length >= 4, got {key!r}")
    return f"{THUMBS_DIR_REL}/{kind}/{norm_key[0:2]}/{norm_key[2:4]}/{norm_key}.webp"


def _canonical_root_key(raw: str | Path) -> tuple[str, ...]:
    s = str(raw).strip()
    if s.lower().startswith("smb://"):
        from urllib.parse import unquote, urlparse

        u = urlparse(s)
        host = (u.hostname or "").lower()
        port = str(u.port or 445)
        segs = [unquote(seg).lower() for seg in u.path.split("/") if seg and seg != "."]
        return ("smb", f"{host}:{port}", *segs)
    p = Path(raw).expanduser().resolve(strict=False)
    return ("fs", *[part.lower() if os.name == "nt" else part for part in p.parts])


def validate_library_root_non_nested(
    candidate_root: str | Path,
    existing_roots: Sequence[str | Path],
) -> None:
    """Raise ValueError if `candidate_root` overlaps any existing root or has an ancestor `.localalbum/`."""
    if not isinstance(candidate_root, (str, Path)):
        raise ValueError("candidate_root must be a non-empty path")
    if not str(candidate_root).strip():
        raise ValueError("candidate_root must not be empty")
    cand_key = _canonical_root_key(candidate_root)

    for existing in existing_roots:
        if not isinstance(existing, (str, Path)):
            continue
        if not str(existing).strip():
            continue
        ex_key = _canonical_root_key(existing)
        if cand_key[0] != ex_key[0]:
            continue
        n = min(len(cand_key), len(ex_key))
        if cand_key[:n] == ex_key[:n]:
            raise ValueError(
                f"Library root {candidate_root} nests or overlaps existing library root {existing}"
            )

    if cand_key[0] == "fs":
        cand = Path(candidate_root).expanduser().resolve(strict=False)
        for parent in cand.parents:
            if (parent / LOCALALBUM_DIR).exists():
                raise ValueError(
                    f"Library root {cand} is nested inside existing portable library at {parent}"
                )


def _compile_ignore_patterns(ignore_patterns: Sequence[str] | None) -> list[re.Pattern[str]]:
    if not ignore_patterns:
        return []
    compiled: list[re.Pattern[str]] = []
    for raw in ignore_patterns:
        if not isinstance(raw, str):
            continue
        p = raw.strip()
        if not p:
            continue
        try:
            compiled.append(re.compile(p))
        except re.error:
            continue
    return compiled


def is_ignored_rel_path(
    rel_path: str,
    ignore_dir_names: set[str] | frozenset[str] = DEFAULT_IGNORE_DIR_NAMES,
    nomedia_dirs: set[str] | frozenset[str] = frozenset(),
    ignore_patterns: Sequence[str] | None = None,
) -> bool:
    """Match Android MediaSource + IgnorePatternMatcher semantics for a library-relative path."""
    norm_rel = normalize_rel_path(rel_path)
    parts = norm_rel.split("/")
    dirs = parts[:-1]
    filename = parts[-1]

    if LOCALALBUM_DIR in parts:
        return True

    if any(d.startswith(".") for d in dirs):
        return True

    lowered_ignores = {d.lower() for d in ignore_dir_names if isinstance(d, str) and d}
    if any(d.lower() in lowered_ignores for d in dirs):
        return True

    normalized_nomedia: set[str] = set()
    for raw_dir in nomedia_dirs:
        if not isinstance(raw_dir, str):
            continue
        stripped = raw_dir.strip()
        if stripped in (".", "/"):
            normalized_nomedia.add("")
        elif stripped == "":
            normalized_nomedia.add("")
        else:
            normalized_nomedia.add(stripped.replace("\\", "/").strip("/"))

    if normalized_nomedia:
        if "" in normalized_nomedia:
            return True
        prefix = ""
        for d in dirs:
            prefix = f"{prefix}/{d}" if prefix else d
            if prefix in normalized_nomedia:
                return True

    compiled_patterns = _compile_ignore_patterns(ignore_patterns)
    if compiled_patterns:
        for segment in parts:
            if any(pat.search(segment) for pat in compiled_patterns):
                return True
        if any(pat.search(filename) for pat in compiled_patterns):
            return True

    return False


def _require_int(value: Any, field_name: str) -> int:
    if isinstance(value, bool):
        raise ValueError(f"{field_name} must be an integer, not bool ({value!r})")
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        stripped = value.strip()
        if stripped and (stripped.isdigit() or (stripped[0] in "+-" and stripped[1:].isdigit())):
            return int(stripped)
    raise ValueError(f"{field_name} must be an integer, got {value!r}")


def _require_float(value: Any, field_name: str) -> float:
    if isinstance(value, bool):
        raise ValueError(f"{field_name} must be a finite number, not bool ({value!r})")
    if isinstance(value, (int, float)):
        return float(value)
    if isinstance(value, str):
        return float(value)
    raise ValueError(f"{field_name} must be a number, got {value!r}")


@dataclass(frozen=True)
class LibraryMetadata:
    libraryId: str
    alias: str
    formatVersion: int = PROTOCOL_VERSION
    createdAtMs: int = 0

    def __post_init__(self) -> None:
        _validate_library_id(self.libraryId)
        if not isinstance(self.alias, str) or not self.alias.strip():
            raise ValueError("alias must be a non-empty string")
        if isinstance(self.formatVersion, bool) or not isinstance(self.formatVersion, int) or self.formatVersion < 1:
            raise ValueError(f"formatVersion must be >= 1, got {self.formatVersion!r}")
        if isinstance(self.createdAtMs, bool) or not isinstance(self.createdAtMs, int) or self.createdAtMs < 0:
            raise ValueError(f"createdAtMs must be >= 0, got {self.createdAtMs!r}")

    def to_dict(self) -> dict[str, Any]:
        return {
            "libraryId": self.libraryId,
            "alias": self.alias,
            "formatVersion": self.formatVersion,
            "createdAtMs": self.createdAtMs,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> LibraryMetadata:
        return cls(
            libraryId=str(data["libraryId"]),
            alias=str(data["alias"]),
            formatVersion=_require_int(data.get("formatVersion", PROTOCOL_VERSION), "formatVersion"),
            createdAtMs=_require_int(data.get("createdAtMs", 0), "createdAtMs"),
        )

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False)

    @classmethod
    def from_json(cls, raw: str) -> LibraryMetadata:
        return cls.from_dict(json.loads(raw))


@dataclass(frozen=True)
class ScanLease:
    ownerDeviceId: str
    ownerName: str
    mode: str
    progress: float = 0.0
    heartbeatAtMs: int = 0
    leaseExpiresAtMs: int = 0
    currentStage: str | None = None
    processedCount: int = 0
    totalCount: int = 0

    def __post_init__(self) -> None:
        if not isinstance(self.ownerDeviceId, str) or not self.ownerDeviceId.strip():
            raise ValueError("ownerDeviceId must be non-empty")
        if not isinstance(self.ownerName, str) or not self.ownerName.strip():
            raise ValueError("ownerName must be non-empty")
        if not isinstance(self.mode, str) or not self.mode.strip():
            raise ValueError("mode must be non-empty")
        if isinstance(self.progress, bool) or not isinstance(self.progress, (int, float)) or not math.isfinite(self.progress) or self.progress < 0.0 or self.progress > 1.0:
            raise ValueError(f"progress must be in [0.0, 1.0], got {self.progress!r}")
        if (
            isinstance(self.heartbeatAtMs, bool)
            or not isinstance(self.heartbeatAtMs, int)
            or self.heartbeatAtMs < 0
            or isinstance(self.leaseExpiresAtMs, bool)
            or not isinstance(self.leaseExpiresAtMs, int)
            or self.leaseExpiresAtMs < 0
        ):
            raise ValueError("timestamps must be >= 0")
        if (
            isinstance(self.processedCount, bool)
            or not isinstance(self.processedCount, int)
            or self.processedCount < 0
            or isinstance(self.totalCount, bool)
            or not isinstance(self.totalCount, int)
            or self.totalCount < 0
        ):
            raise ValueError("counts must be >= 0")

    def to_dict(self) -> dict[str, Any]:
        return {
            "ownerDeviceId": self.ownerDeviceId,
            "ownerName": self.ownerName,
            "mode": self.mode,
            "progress": self.progress,
            "heartbeatAtMs": self.heartbeatAtMs,
            "leaseExpiresAtMs": self.leaseExpiresAtMs,
            "currentStage": self.currentStage,
            "processedCount": self.processedCount,
            "totalCount": self.totalCount,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> ScanLease:
        heartbeat = data.get("heartbeatAtMs", data.get("heartbeatAt", 0))
        expires = data.get("leaseExpiresAtMs", data.get("leaseExpiresAt", 0))
        return cls(
            ownerDeviceId=str(data["ownerDeviceId"]),
            ownerName=str(data["ownerName"]),
            mode=str(data["mode"]),
            progress=_require_float(data.get("progress", 0.0), "progress"),
            heartbeatAtMs=_require_int(heartbeat, "heartbeatAtMs"),
            leaseExpiresAtMs=_require_int(expires, "leaseExpiresAtMs"),
            currentStage=data.get("currentStage"),
            processedCount=_require_int(data.get("processedCount", 0), "processedCount"),
            totalCount=_require_int(data.get("totalCount", 0), "totalCount"),
        )

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False)

    @classmethod
    def from_json(cls, raw: str) -> ScanLease:
        return cls.from_dict(json.loads(raw))


@dataclass(frozen=True)
class SnapshotShard:
    name: str
    relPath: str
    sha256: str
    byteSize: int
    recordCount: int = 0

    def __post_init__(self) -> None:
        if not isinstance(self.name, str) or not self.name.strip():
            raise ValueError("shard name must be non-empty")
        object.__setattr__(self, "relPath", normalize_rel_path(self.relPath))
        norm_sha = self.sha256.strip().lower()
        if len(norm_sha) != 64 or not _HEX_RE.fullmatch(norm_sha):
            raise ValueError(f"shard sha256 must be 64-char hex, got {self.sha256!r}")
        object.__setattr__(self, "sha256", norm_sha)
        if (
            isinstance(self.byteSize, bool)
            or not isinstance(self.byteSize, int)
            or self.byteSize < 0
            or isinstance(self.recordCount, bool)
            or not isinstance(self.recordCount, int)
            or self.recordCount < 0
        ):
            raise ValueError("shard byteSize and recordCount must be >= 0")

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "relPath": self.relPath,
            "sha256": self.sha256,
            "byteSize": self.byteSize,
            "recordCount": self.recordCount,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SnapshotShard:
        return cls(
            name=str(data["name"]),
            relPath=str(data["relPath"]),
            sha256=str(data["sha256"]),
            byteSize=_require_int(data["byteSize"], "byteSize"),
            recordCount=_require_int(data.get("recordCount", 0), "recordCount"),
        )


@dataclass(frozen=True)
class SnapshotManifest:
    libraryId: str
    snapshotVersion: str
    snapshotDir: str
    createdAtMs: int
    formatVersion: int = PROTOCOL_VERSION
    mediaCount: int = 0
    shards: list[SnapshotShard] = field(default_factory=list)
    spaces: list[str] = field(default_factory=list)
    compactedPatches: list[str] = field(default_factory=list)
    compactedDeltaOffsets: dict[str, int] = field(default_factory=dict)

    def __post_init__(self) -> None:
        _validate_library_id(self.libraryId)
        if not isinstance(self.snapshotVersion, str) or not self.snapshotVersion.strip():
            raise ValueError("snapshotVersion must be non-empty")
        object.__setattr__(self, "snapshotDir", normalize_rel_path(self.snapshotDir))
        if (
            isinstance(self.createdAtMs, bool)
            or not isinstance(self.createdAtMs, int)
            or self.createdAtMs < 0
            or isinstance(self.formatVersion, bool)
            or not isinstance(self.formatVersion, int)
            or self.formatVersion < 1
            or isinstance(self.mediaCount, bool)
            or not isinstance(self.mediaCount, int)
            or self.mediaCount < 0
        ):
            raise ValueError("manifest numeric fields out of range")
        norm_shards = [
            s if isinstance(s, SnapshotShard) else SnapshotShard.from_dict(s)
            for s in self.shards
        ]
        object.__setattr__(self, "shards", norm_shards)
        object.__setattr__(self, "spaces", [str(sp) for sp in self.spaces])
        object.__setattr__(self, "compactedPatches", [str(p) for p in self.compactedPatches])
        norm_offsets = {
            str(k): _require_int(v, f"compactedDeltaOffsets[{k!r}]")
            for k, v in self.compactedDeltaOffsets.items()
        }
        if any(v < 0 for v in norm_offsets.values()):
            raise ValueError("compactedDeltaOffsets values must be >= 0")
        object.__setattr__(self, "compactedDeltaOffsets", norm_offsets)

    def to_dict(self) -> dict[str, Any]:
        return {
            "libraryId": self.libraryId,
            "snapshotVersion": self.snapshotVersion,
            "snapshotDir": self.snapshotDir,
            "createdAtMs": self.createdAtMs,
            "formatVersion": self.formatVersion,
            "mediaCount": self.mediaCount,
            "shards": [s.to_dict() for s in self.shards],
            "spaces": list(self.spaces),
            "compactedPatches": list(self.compactedPatches),
            "compactedDeltaOffsets": dict(self.compactedDeltaOffsets),
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> SnapshotManifest:
        return cls(
            libraryId=str(data["libraryId"]),
            snapshotVersion=str(data["snapshotVersion"]),
            snapshotDir=str(data["snapshotDir"]),
            createdAtMs=_require_int(data["createdAtMs"], "createdAtMs"),
            formatVersion=_require_int(data.get("formatVersion", PROTOCOL_VERSION), "formatVersion"),
            mediaCount=_require_int(data.get("mediaCount", 0), "mediaCount"),
            shards=[SnapshotShard.from_dict(s) for s in data.get("shards", [])],
            spaces=[str(sp) for sp in data.get("spaces", [])],
            compactedPatches=[str(p) for p in data.get("compactedPatches", [])],
            compactedDeltaOffsets={
                str(k): _require_int(v, f"compactedDeltaOffsets[{k!r}]")
                for k, v in data.get("compactedDeltaOffsets", {}).items()
            },
        )

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False)

    @classmethod
    def from_json(cls, raw: str) -> SnapshotManifest:
        return cls.from_dict(json.loads(raw))


@dataclass(frozen=True)
class DeltaOp:
    opId: str
    deviceId: str
    timestampMs: int
    opType: str
    payload: dict[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        if not isinstance(self.opId, str) or not self.opId.strip():
            raise ValueError("opId must be non-empty")
        if not isinstance(self.deviceId, str) or not self.deviceId.strip():
            raise ValueError("deviceId must be non-empty")
        if isinstance(self.timestampMs, bool) or not isinstance(self.timestampMs, int) or self.timestampMs < 0:
            raise ValueError(f"timestampMs must be >= 0, got {self.timestampMs!r}")
        if self.opType not in DELTA_OP_TYPES:
            raise ValueError(f"Unsupported opType {self.opType!r}")
        if not isinstance(self.payload, dict):
            raise ValueError("payload must be a dict")

    def lww_key(self) -> tuple[int, str]:
        return (self.timestampMs, self.deviceId)

    def to_dict(self) -> dict[str, Any]:
        return {
            "opId": self.opId,
            "deviceId": self.deviceId,
            "timestampMs": self.timestampMs,
            "opType": self.opType,
            "payload": dict(self.payload),
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> DeltaOp:
        payload = data.get("payload", {})
        if not isinstance(payload, dict):
            raise ValueError("DeltaOp payload must be a JSON object")
        return cls(
            opId=str(data["opId"]),
            deviceId=str(data["deviceId"]),
            timestampMs=_require_int(data["timestampMs"], "timestampMs"),
            opType=str(data["opType"]),
            payload=dict(payload),
        )

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False)

    @classmethod
    def from_json(cls, raw: str) -> DeltaOp:
        data = json.loads(raw)
        if not isinstance(data, dict):
            raise ValueError("DeltaOp JSON line must decode to an object")
        return cls.from_dict(data)


def parse_delta_ndjson(text: str) -> list[DeltaOp]:
    """Parse NDJSON delta stream, ignoring blank lines and a truncated final crash line."""
    # Split strictly on LF (stripping optional CR) so U+2028/U+2029 inside JSON strings stay intact.
    non_empty_lines = [
        cleaned
        for raw_line in text.split("\n")
        if (cleaned := raw_line.rstrip("\r").strip())
    ]
    ops: list[DeltaOp] = []
    last_idx = len(non_empty_lines) - 1
    for idx, line in enumerate(non_empty_lines):
        try:
            ops.append(DeltaOp.from_json(line))
        except (json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
            if idx == last_idx:
                # Tolerate partial/truncated final line from mid-write crash.
                break
            raise ValueError(f"Malformed delta NDJSON at non-final line {idx + 1}: {exc}") from exc
    return ops


@dataclass(frozen=True)
class ThumbPackEntry:
    packId: str
    kind: str
    packRelPath: str
    packSha256: str
    packBytes: int
    idxRelPath: str
    idxSha256: str
    idxBytes: int
    entryCount: int
    newestCapturedAtMs: int = 0

    def __post_init__(self) -> None:
        if not self.packId or "/" in self.packId or "\\" in self.packId or ".." in self.packId:
            raise ValueError(f"Invalid packId {self.packId!r}")
        if self.kind not in ("faces", "grid"):
            raise ValueError(f"Invalid pack kind {self.kind!r}; expected 'faces' or 'grid'")
        object.__setattr__(self, "packRelPath", normalize_rel_path(self.packRelPath))
        object.__setattr__(self, "idxRelPath", normalize_rel_path(self.idxRelPath))
        if len(self.packSha256) != 64 or not _HEX_RE.fullmatch(self.packSha256.lower()):
            raise ValueError(f"Invalid packSha256 {self.packSha256!r}")
        if len(self.idxSha256) != 64 or not _HEX_RE.fullmatch(self.idxSha256.lower()):
            raise ValueError(f"Invalid idxSha256 {self.idxSha256!r}")
        object.__setattr__(self, "packSha256", self.packSha256.lower())
        object.__setattr__(self, "idxSha256", self.idxSha256.lower())
        if self.packBytes < len(THUMB_PACK_MAGIC):
            raise ValueError(f"packBytes too small: {self.packBytes}")
        if self.idxBytes < len(THUMB_PACK_IDX_HEADER):
            raise ValueError(f"idxBytes too small: {self.idxBytes}")
        if self.entryCount < 0:
            raise ValueError(f"entryCount must be >= 0: {self.entryCount}")

    def to_dict(self) -> dict[str, Any]:
        return {
            "packId": self.packId,
            "kind": self.kind,
            "packRelPath": self.packRelPath,
            "packSha256": self.packSha256,
            "packBytes": int(self.packBytes),
            "idxRelPath": self.idxRelPath,
            "idxSha256": self.idxSha256,
            "idxBytes": int(self.idxBytes),
            "entryCount": int(self.entryCount),
            "newestCapturedAtMs": int(self.newestCapturedAtMs),
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> ThumbPackEntry:
        return cls(
            packId=str(data["packId"]),
            kind=str(data["kind"]),
            packRelPath=str(data["packRelPath"]),
            packSha256=str(data["packSha256"]),
            packBytes=_require_int(data["packBytes"], "packBytes"),
            idxRelPath=str(data["idxRelPath"]),
            idxSha256=str(data["idxSha256"]),
            idxBytes=_require_int(data["idxBytes"], "idxBytes"),
            entryCount=_require_int(data["entryCount"], "entryCount"),
            newestCapturedAtMs=_require_int(data.get("newestCapturedAtMs", 0), "newestCapturedAtMs"),
        )


@dataclass(frozen=True)
class ThumbPackManifest:
    libraryId: str
    packVersion: str
    createdAtMs: int
    packs: list[ThumbPackEntry] = field(default_factory=list)
    formatVersion: int = PROTOCOL_VERSION

    def __post_init__(self) -> None:
        _validate_library_id(self.libraryId)
        if not self.packVersion or not str(self.packVersion).strip():
            raise ValueError("packVersion must be non-empty")
        object.__setattr__(self, "packs", list(self.packs))

    def to_dict(self) -> dict[str, Any]:
        return {
            "formatVersion": int(self.formatVersion),
            "libraryId": self.libraryId,
            "packVersion": self.packVersion,
            "createdAtMs": int(self.createdAtMs),
            "packs": [p.to_dict() for p in self.packs],
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> ThumbPackManifest:
        return cls(
            formatVersion=_require_int(data.get("formatVersion", PROTOCOL_VERSION), "formatVersion"),
            libraryId=str(data["libraryId"]),
            packVersion=str(data["packVersion"]),
            createdAtMs=_require_int(data.get("createdAtMs", 0), "createdAtMs"),
            packs=[ThumbPackEntry.from_dict(p) for p in data.get("packs", [])],
        )

    def to_json(self) -> str:
        return json.dumps(self.to_dict(), ensure_ascii=False)

    @classmethod
    def from_json(cls, raw: str) -> ThumbPackManifest:
        return cls.from_dict(json.loads(raw))
