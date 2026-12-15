"""Storage transport abstraction for local/USB volumes and SMB shares."""

from __future__ import annotations

import errno
import logging
import os
import stat as stat_mod
import uuid
from abc import ABC, abstractmethod
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from localalbum_scanner.protocol import normalize_rel_path
from localalbum_scanner.workspace import _force_rmtree

logger = logging.getLogger(__name__)


class TransportError(OSError):
    """Raised on transport security, confinement, or I/O integrity failures."""


class TransportReadOnlyError(PermissionError):
    """Raised when a mutating operation is attempted on a read-only transport."""


@dataclass(frozen=True)
class TransportFileStat:
    rel_path: str
    size: int
    mtime_ms: int
    is_dir: bool


class StorageTransport(ABC):
    """Unified file/directory transport over `.localalbum/` volumes."""

    @property
    @abstractmethod
    def root_uri(self) -> str:
        """Canonical root URI for diagnostics/identification (never includes secrets)."""

    @property
    @abstractmethod
    def is_writable(self) -> bool:
        """Whether write/rename/delete operations are permitted."""

    @staticmethod
    def normalize_rel_file(rel_path: str) -> str:
        return normalize_rel_path(rel_path)

    @staticmethod
    def normalize_rel_dir(rel_dir: str) -> str:
        if not isinstance(rel_dir, str):
            raise ValueError("relative directory path must be a string")
        if "\0" in rel_dir:
            raise ValueError("relative directory path must not contain NUL bytes")
        if "\\" in rel_dir:
            raise ValueError(f"relative directory path must use POSIX '/' separators: {rel_dir!r}")
        stripped = rel_dir.strip("/")
        if stripped == "":
            if rel_dir.strip() == "" and "/" not in rel_dir:
                return ""
            if set(rel_dir) <= {"/"}:
                return ""
        return normalize_rel_path(rel_dir)

    @abstractmethod
    def exists(self, rel_path: str) -> bool:
        """Return True if file or directory exists at `rel_path`."""

    @abstractmethod
    def stat(self, rel_path: str) -> TransportFileStat | None:
        """Return file/dir stat or None if missing."""

    @abstractmethod
    def list_rel_files(self, rel_dir: str = "", *, recursive: bool = True) -> list[str]:
        """Return sorted POSIX paths (relative to transport root) of regular files under `rel_dir`."""

    @abstractmethod
    def makedirs(self, rel_dir: str) -> None:
        """Create directory and parents if writable."""

    @abstractmethod
    def read_bytes(self, rel_path: str, offset: int = 0, length: int | None = None) -> bytes:
        """Read bytes from `rel_path` starting at `offset` (up to `length` bytes)."""

    @abstractmethod
    def stream_to_file(
        self,
        rel_path: str,
        dest_path: Path | str,
        chunk_size: int = 262_144,
    ) -> int:
        """Stream `rel_path` in bounded chunks directly to `dest_path`; return byte count."""

    def resolve_local_read_path(self, rel_path: str) -> Path | None:
        """Return a readable local Path for `rel_path` if locally accessible, else None."""
        return None

    @abstractmethod
    def write_bytes_atomic(self, rel_path: str, data: bytes) -> None:
        """Write `data` to `rel_path` via sibling temp file + atomic replace."""

    @abstractmethod
    def rename_atomic(self, src_rel_path: str, dst_rel_path: str) -> None:
        """Atomically rename/replace a file or move a directory to a non-existent destination."""

    @abstractmethod
    def delete_file(self, rel_path: str) -> bool:
        """Delete a file; return True if removed, False if absent."""

    @abstractmethod
    def delete_tree(self, rel_dir: str) -> bool:
        """Recursively delete a non-root directory tree; return True if removed, False if absent."""


class LocalFsTransport(StorageTransport):
    """Local/USB filesystem transport with strict root & symlink confinement."""

    def __init__(self, root: Path | str, *, read_only: bool = False) -> None:
        if not isinstance(root, (str, Path)) or not str(root).strip():
            raise ValueError("root must be a non-empty filesystem path")
        self._root_raw = Path(root).expanduser()
        self._root_resolved = self._root_raw.resolve(strict=False)
        self._read_only = bool(read_only)

    @property
    def root_path(self) -> Path:
        return self._root_resolved

    @property
    def root_uri(self) -> str:
        return self._root_resolved.as_uri()

    @property
    def is_writable(self) -> bool:
        return not self._read_only

    def _require_writable(self) -> None:
        if self._read_only:
            raise TransportReadOnlyError("LocalFsTransport is mounted read-only")

    def _resolve_confined(self, rel_path: str, *, allow_root: bool = False) -> tuple[str, Path, Path]:
        norm = self.normalize_rel_dir(rel_path) if allow_root else self.normalize_rel_file(rel_path)
        if norm == "":
            return "", self._root_resolved, self._root_resolved
        candidate = self._root_resolved / norm
        # Walk each prefix segment to detect intermediate symlinks escaping root
        cur = self._root_resolved
        for part in norm.split("/"):
            cur = cur / part
            if cur.is_symlink():
                target_resolved = cur.resolve(strict=False)
                if not target_resolved.is_relative_to(self._root_resolved):
                    raise TransportError("Symlink target escapes transport root")
        resolved = candidate.resolve(strict=False)
        if not resolved.is_relative_to(self._root_resolved):
            raise TransportError("Resolved path escapes transport root")
        return norm, candidate, resolved

    def exists(self, rel_path: str) -> bool:
        _, candidate, _ = self._resolve_confined(rel_path, allow_root=True)
        return candidate.exists()

    def stat(self, rel_path: str) -> TransportFileStat | None:
        norm, candidate, _ = self._resolve_confined(rel_path, allow_root=True)
        try:
            st = candidate.stat()
        except FileNotFoundError:
            return None
        return TransportFileStat(
            rel_path=norm,
            size=int(st.st_size),
            mtime_ms=int(st.st_mtime * 1000),
            is_dir=stat_mod.S_ISDIR(st.st_mode),
        )

    def list_rel_files(self, rel_dir: str = "", *, recursive: bool = True) -> list[str]:
        norm_dir, dir_path, _ = self._resolve_confined(rel_dir, allow_root=True)
        if not dir_path.exists() or not dir_path.is_dir():
            return []

        results: list[str] = []

        def _walk(cur_dir: Path, cur_rel: str) -> None:
            try:
                entries = sorted(os.scandir(cur_dir), key=lambda e: e.name)
            except FileNotFoundError:
                return
            for entry in entries:
                entry_rel = f"{cur_rel}/{entry.name}" if cur_rel else entry.name
                entry_path = Path(entry.path)
                if entry.is_symlink():
                    target = entry_path.resolve(strict=False)
                    if not target.is_relative_to(self._root_resolved) or not target.exists():
                        continue
                    is_dir = target.is_dir()
                    is_file = target.is_file()
                else:
                    is_dir = entry.is_dir(follow_symlinks=False)
                    is_file = entry.is_file(follow_symlinks=False)

                if is_file:
                    results.append(entry_rel)
                elif is_dir and recursive:
                    _walk(entry_path, entry_rel)

        _walk(dir_path, norm_dir)
        results.sort()
        return results

    def makedirs(self, rel_dir: str) -> None:
        self._require_writable()
        _, target, _ = self._resolve_confined(rel_dir, allow_root=True)
        target.mkdir(parents=True, exist_ok=True)

    def read_bytes(self, rel_path: str, offset: int = 0, length: int | None = None) -> bytes:
        if isinstance(offset, bool) or not isinstance(offset, int) or offset < 0:
            raise ValueError(f"offset must be >= 0, got {offset!r}")
        if length is not None and (isinstance(length, bool) or not isinstance(length, int) or length < 0):
            raise ValueError(f"length must be >= 0 or None, got {length!r}")
        _, target, _ = self._resolve_confined(rel_path, allow_root=False)
        with open(target, "rb") as fh:
            if offset:
                fh.seek(offset)
            return fh.read() if length is None else fh.read(length)

    def stream_to_file(
        self,
        rel_path: str,
        dest_path: Path | str,
        chunk_size: int = 262_144,
    ) -> int:
        if isinstance(chunk_size, bool) or not isinstance(chunk_size, int) or chunk_size <= 0:
            raise ValueError(f"chunk_size must be > 0, got {chunk_size!r}")
        _, target, _ = self._resolve_confined(rel_path, allow_root=False)
        dest = Path(dest_path)
        dest.parent.mkdir(parents=True, exist_ok=True)
        total = 0
        with open(target, "rb") as src, open(dest, "wb") as dst:
            while True:
                chunk = src.read(chunk_size)
                if not chunk:
                    break
                dst.write(chunk)
                total += len(chunk)
        return total

    def resolve_local_read_path(self, rel_path: str) -> Path | None:
        _, target, _ = self._resolve_confined(rel_path, allow_root=False)
        return target if target.is_file() else None

    def write_bytes_atomic(self, rel_path: str, data: bytes, *, fsync: bool = True) -> None:
        self._require_writable()
        if not isinstance(data, (bytes, bytearray, memoryview)):
            raise TypeError("data must be bytes-like")
        _, target, _ = self._resolve_confined(rel_path, allow_root=False)
        target.parent.mkdir(parents=True, exist_ok=True)
        tmp_path = target.parent / f".{target.name}.tmp.{uuid.uuid4().hex}.part"
        try:
            with open(tmp_path, "wb") as fh:
                fh.write(data)
                if fsync:
                    fh.flush()
                    os.fsync(fh.fileno())
            os.replace(tmp_path, target)
            self._fsync_dir(target.parent)
        except BaseException:
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass
            raise

    @staticmethod
    def _fsync_dir(dir_path: Path) -> None:
        try:
            fd = os.open(dir_path, os.O_RDONLY)
        except OSError:
            return
        try:
            os.fsync(fd)
        except OSError:
            pass
        finally:
            os.close(fd)

    def rename_atomic(self, src_rel_path: str, dst_rel_path: str) -> None:
        self._require_writable()
        _, src, _ = self._resolve_confined(src_rel_path, allow_root=False)
        _, dst, _ = self._resolve_confined(dst_rel_path, allow_root=False)
        if not src.exists():
            raise FileNotFoundError(src_rel_path)
        dst.parent.mkdir(parents=True, exist_ok=True)
        if src.is_dir() and dst.exists():
            raise FileExistsError(dst_rel_path)
        os.replace(src, dst)
        self._fsync_dir(dst.parent)

    def delete_file(self, rel_path: str) -> bool:
        self._require_writable()
        _, target, _ = self._resolve_confined(rel_path, allow_root=False)
        if not target.exists() and not target.is_symlink():
            return False
        if target.is_dir() and not target.is_symlink():
            raise IsADirectoryError(rel_path)
        target.unlink()
        return True

    def delete_tree(self, rel_dir: str) -> bool:
        self._require_writable()
        norm, target, _ = self._resolve_confined(rel_dir, allow_root=True)
        if norm == "":
            raise ValueError("Cannot delete transport root directory")
        if target.is_symlink():
            target.unlink(missing_ok=True)
            return True
        if not target.exists():
            return False
        _force_rmtree(target)
        return True


def _is_not_found_exc(exc: OSError) -> bool:
    return isinstance(exc, FileNotFoundError) or getattr(exc, "errno", None) == errno.ENOENT


class SmbTransport(StorageTransport):
    """SMB2/3 transport using lazy `smbclient` (from `smbprotocol`) or an injected client."""

    def __init__(
        self,
        server: str,
        share: str,
        subdir: str = "",
        *,
        port: int = 445,
        username: str | None = None,
        password: str | None = None,
        read_only: bool = False,
        smb_client: Any | None = None,
    ) -> None:
        if not isinstance(server, str) or not server.strip() or any(c in server for c in ("/", "\\", "\0")):
            raise ValueError(f"Invalid SMB server: {server!r}")
        if not isinstance(share, str) or not share.strip() or any(c in share for c in ("/", "\\", "\0", "..")):
            raise ValueError(f"Invalid SMB share: {share!r}")
        if isinstance(port, bool) or not isinstance(port, int) or not (1 <= port <= 65535):
            raise ValueError(f"Invalid SMB port: {port!r}")

        self._server = server.strip()
        self._share = share.strip()
        cleaned_subdir = subdir.replace("\\", "/") if isinstance(subdir, str) else ""
        self._subdir = self.normalize_rel_dir(cleaned_subdir) if cleaned_subdir.strip("/") else ""
        self._port = port
        self._username = username
        self._password = password
        self._read_only = bool(read_only)
        self._smb_client = smb_client
        self._session_registered = False

    @property
    def root_uri(self) -> str:
        base = f"smb://{self._server}:{self._port}/{self._share}"
        return f"{base}/{self._subdir}" if self._subdir else base

    @property
    def is_writable(self) -> bool:
        return not self._read_only

    def _require_writable(self) -> None:
        if self._read_only:
            raise TransportReadOnlyError("SmbTransport is mounted read-only")

    def _ensure_client(self) -> Any:
        if self._smb_client is None:
            try:
                import smbclient  # type: ignore[import-not-found]
            except ImportError as exc:
                raise RuntimeError("smbprotocol is required for SmbTransport") from exc
            self._smb_client = smbclient

        if not self._session_registered and hasattr(self._smb_client, "register_session"):
            if self._username is not None or self._password is not None:
                self._smb_client.register_session(
                    self._server,
                    username=self._username,
                    password=self._password,
                    port=self._port,
                )
            self._session_registered = True
        return self._smb_client

    def _unc_path(self, rel_path: str, *, allow_root: bool = False) -> tuple[str, str]:
        norm = self.normalize_rel_dir(rel_path) if allow_root else self.normalize_rel_file(rel_path)
        parts: list[str] = []
        if self._subdir:
            parts.extend(self._subdir.split("/"))
        if norm:
            parts.extend(norm.split("/"))
        base_unc = f"\\\\{self._server}\\{self._share}"
        if not parts:
            return norm, base_unc
        return norm, base_unc + "\\" + "\\".join(parts)

    def exists(self, rel_path: str) -> bool:
        return self.stat(rel_path) is not None

    def stat(self, rel_path: str) -> TransportFileStat | None:
        norm, unc = self._unc_path(rel_path, allow_root=True)
        client = self._ensure_client()
        try:
            st = client.stat(unc)
        except OSError as exc:
            if _is_not_found_exc(exc):
                return None
            raise
        return TransportFileStat(
            rel_path=norm,
            size=int(st.st_size),
            mtime_ms=int(st.st_mtime * 1000),
            is_dir=stat_mod.S_ISDIR(st.st_mode),
        )

    def list_rel_files(self, rel_dir: str = "", *, recursive: bool = True) -> list[str]:
        norm_dir, dir_unc = self._unc_path(rel_dir, allow_root=True)
        client = self._ensure_client()
        st = self.stat(norm_dir)
        if st is None or not st.is_dir:
            return []

        results: list[str] = []

        def _walk(cur_unc: str, cur_rel: str) -> None:
            try:
                entries = sorted(client.scandir(cur_unc), key=lambda e: e.name)
            except OSError as exc:
                if _is_not_found_exc(exc):
                    return
                raise
            for entry in entries:
                entry_rel = f"{cur_rel}/{entry.name}" if cur_rel else entry.name
                entry_unc = f"{cur_unc}\\{entry.name}"
                is_sym = entry.is_symlink() if hasattr(entry, "is_symlink") else False
                if is_sym:
                    continue
                if entry.is_file():
                    results.append(entry_rel)
                elif entry.is_dir() and recursive:
                    _walk(entry_unc, entry_rel)

        _walk(dir_unc, norm_dir)
        results.sort()
        return results

    def makedirs(self, rel_dir: str) -> None:
        self._require_writable()
        norm, unc = self._unc_path(rel_dir, allow_root=True)
        if norm == "":
            return
        client = self._ensure_client()
        client.makedirs(unc, exist_ok=True)

    def read_bytes(self, rel_path: str, offset: int = 0, length: int | None = None) -> bytes:
        if isinstance(offset, bool) or not isinstance(offset, int) or offset < 0:
            raise ValueError(f"offset must be >= 0, got {offset!r}")
        if length is not None and (isinstance(length, bool) or not isinstance(length, int) or length < 0):
            raise ValueError(f"length must be >= 0 or None, got {length!r}")
        _, unc = self._unc_path(rel_path, allow_root=False)
        client = self._ensure_client()
        with client.open_file(unc, mode="rb") as fh:
            if offset:
                fh.seek(offset)
            return fh.read() if length is None else fh.read(length)

    def stream_to_file(
        self,
        rel_path: str,
        dest_path: Path | str,
        chunk_size: int = 262_144,
    ) -> int:
        if isinstance(chunk_size, bool) or not isinstance(chunk_size, int) or chunk_size <= 0:
            raise ValueError(f"chunk_size must be > 0, got {chunk_size!r}")
        _, unc = self._unc_path(rel_path, allow_root=False)
        client = self._ensure_client()
        dest = Path(dest_path)
        dest.parent.mkdir(parents=True, exist_ok=True)
        total = 0
        with client.open_file(unc, mode="rb") as src, open(dest, "wb") as dst:
            while True:
                chunk = src.read(chunk_size)
                if not chunk:
                    break
                dst.write(chunk)
                total += len(chunk)
        return total

    def write_bytes_atomic(self, rel_path: str, data: bytes) -> None:
        self._require_writable()
        if not isinstance(data, (bytes, bytearray, memoryview)):
            raise TypeError("data must be bytes-like")
        norm, dst_unc = self._unc_path(rel_path, allow_root=False)
        client = self._ensure_client()
        parent_rel = norm.rsplit("/", 1)[0] if "/" in norm else ""
        if parent_rel:
            _, parent_unc = self._unc_path(parent_rel, allow_root=True)
            client.makedirs(parent_unc, exist_ok=True)
        tmp_rel = (
            f"{parent_rel}/.{norm.rsplit('/', 1)[-1]}.tmp.{uuid.uuid4().hex}.part"
            if parent_rel
            else f".{norm}.tmp.{uuid.uuid4().hex}.part"
        )
        _, tmp_unc = self._unc_path(tmp_rel, allow_root=False)
        try:
            with client.open_file(tmp_unc, mode="wb") as fh:
                fh.write(data)
                if hasattr(fh, "flush"):
                    fh.flush()
            client.replace(tmp_unc, dst_unc)
        except BaseException:
            try:
                client.remove(tmp_unc)
            except OSError:
                pass
            raise

    def rename_atomic(self, src_rel_path: str, dst_rel_path: str) -> None:
        self._require_writable()
        _, src_unc = self._unc_path(src_rel_path, allow_root=False)
        dst_norm, dst_unc = self._unc_path(dst_rel_path, allow_root=False)
        client = self._ensure_client()
        src_stat = self.stat(src_rel_path)
        if src_stat is None:
            raise FileNotFoundError(src_rel_path)
        dst_stat = self.stat(dst_rel_path)
        if src_stat.is_dir and dst_stat is not None:
            raise FileExistsError(dst_rel_path)
        parent_rel = dst_norm.rsplit("/", 1)[0] if "/" in dst_norm else ""
        if parent_rel:
            _, parent_unc = self._unc_path(parent_rel, allow_root=True)
            client.makedirs(parent_unc, exist_ok=True)
        client.replace(src_unc, dst_unc)

    def delete_file(self, rel_path: str) -> bool:
        self._require_writable()
        _, unc = self._unc_path(rel_path, allow_root=False)
        client = self._ensure_client()
        st = self.stat(rel_path)
        if st is None:
            return False
        if st.is_dir:
            raise IsADirectoryError(rel_path)
        client.remove(unc)
        return True

    def delete_tree(self, rel_dir: str) -> bool:
        self._require_writable()
        norm, unc = self._unc_path(rel_dir, allow_root=True)
        if norm == "":
            raise ValueError("Cannot delete transport root directory")
        client = self._ensure_client()
        st = self.stat(norm)
        if st is None:
            return False
        if not st.is_dir:
            client.remove(unc)
            return True

        def _rm_recursive(cur_unc: str) -> None:
            for entry in list(client.scandir(cur_unc)):
                child_unc = f"{cur_unc}\\{entry.name}"
                if entry.is_dir():
                    _rm_recursive(child_unc)
                else:
                    client.remove(child_unc)
            client.rmdir(cur_unc)

        _rm_recursive(unc)
        return True
