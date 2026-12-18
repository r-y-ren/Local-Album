"""Storage transport abstraction for local/USB volumes and SMB shares."""

from __future__ import annotations

import errno
import logging
import os
import stat as stat_mod
import uuid
from abc import ABC, abstractmethod
from collections import deque
from collections.abc import Callable, Sequence
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait as wait_futures
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import unquote, urlparse

from localalbum_scanner.protocol import normalize_rel_path
from localalbum_scanner.workspace import _force_rmtree

logger = logging.getLogger(__name__)


def is_smb_uri(value: Path | str | None) -> bool:
    """Return True if `value` is a `smb://` remote share URI."""
    return isinstance(value, str) and value.strip().lower().startswith("smb://")


def parse_smb_uri(uri: str) -> dict[str, Any]:
    """Parse `smb://[user[:pass]@]host[:port]/share[/subdir]` into normalized fields."""
    if not isinstance(uri, str) or not is_smb_uri(uri):
        raise ValueError(f"Invalid SMB URI: {uri!r}")
    raw = uri.strip()
    parsed = urlparse(raw)
    if parsed.scheme.lower() != "smb" or not parsed.hostname:
        raise ValueError(f"SMB URI must include a valid host: {uri!r}")
    port = parsed.port if parsed.port is not None else 445
    path_parts = [unquote(seg) for seg in parsed.path.split("/") if seg and seg != "."]
    if not path_parts or any(seg == ".." for seg in path_parts):
        raise ValueError(f"SMB URI must include share name: {uri!r}")
    share = path_parts[0]
    subdir = "/".join(path_parts[1:])
    server = parsed.hostname
    username = unquote(parsed.username) if parsed.username is not None else None
    password = unquote(parsed.password) if parsed.password is not None else None
    base = f"smb://{server}:{port}/{share}" if port != 445 else f"smb://{server}/{share}"
    normalized_uri = f"{base}/{subdir}" if subdir else base
    alias = path_parts[-1] or share
    return {
        "server": server,
        "port": int(port),
        "share": share,
        "subdir": subdir,
        "username": username,
        "password": password,
        "alias": alias,
        "normalized_uri": normalized_uri,
    }


def open_library_transport(
    library_root: Path | str,
    *,
    read_only: bool = False,
) -> tuple["StorageTransport", str]:
    """Open either an `SmbTransport` (for `smb://...`) or a `LocalFsTransport`."""
    if is_smb_uri(library_root):
        info = parse_smb_uri(str(library_root))
        transport: StorageTransport = SmbTransport(
            server=info["server"],
            share=info["share"],
            subdir=info["subdir"],
            port=info["port"],
            username=info["username"],
            password=info["password"],
            read_only=read_only,
        )
        return transport, str(info["alias"])

    root = Path(library_root).expanduser().resolve(strict=False)
    if not root.exists() or not root.is_dir():
        raise FileNotFoundError(f"Library root does not exist: {root}")
    return LocalFsTransport(root, read_only=read_only), (root.name or "PortableLibrary")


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
    def list_rel_files(
        self,
        rel_dir: str = "",
        *,
        recursive: bool = True,
        exclude_dir_names: set[str] | frozenset[str] | None = None,
    ) -> list[str]:
        """Return sorted POSIX paths (relative to transport root) of regular files under `rel_dir`."""

    def list_rel_file_stats(
        self,
        rel_dir: str = "",
        *,
        recursive: bool = True,
        exclude_dir_names: set[str] | frozenset[str] | None = None,
        on_progress: Callable[[int, int], None] | None = None,
    ) -> list[TransportFileStat]:
        """Return sorted `TransportFileStat` entries for regular files under `rel_dir`."""
        stats: list[TransportFileStat] = []
        for rel in self.list_rel_files(
            rel_dir,
            recursive=recursive,
            exclude_dir_names=exclude_dir_names,
        ):
            st = self.stat(rel)
            if st is not None and not st.is_dir:
                stats.append(st)
        if on_progress is not None:
            on_progress(1, len(stats))
        return stats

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
        chunk_size: int = 1_048_576,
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

    def list_rel_files(
        self,
        rel_dir: str = "",
        *,
        recursive: bool = True,
        exclude_dir_names: set[str] | frozenset[str] | None = None,
    ) -> list[str]:
        return [
            st.rel_path
            for st in self.list_rel_file_stats(
                rel_dir,
                recursive=recursive,
                exclude_dir_names=exclude_dir_names,
            )
        ]

    def list_rel_file_stats(
        self,
        rel_dir: str = "",
        *,
        recursive: bool = True,
        exclude_dir_names: set[str] | frozenset[str] | None = None,
        on_progress: Callable[[int, int], None] | None = None,
    ) -> list[TransportFileStat]:
        norm_dir, dir_path, _ = self._resolve_confined(rel_dir, allow_root=True)
        if not dir_path.exists() or not dir_path.is_dir():
            return []

        excluded = {d.strip().lower() for d in (exclude_dir_names or ()) if str(d).strip()}
        results: list[TransportFileStat] = []
        dirs_done = 0

        def _walk(cur_dir: Path, cur_rel: str) -> None:
            nonlocal dirs_done
            try:
                entries = sorted(os.scandir(cur_dir), key=lambda e: e.name)
            except FileNotFoundError:
                return
            subdirs: list[tuple[Path, str]] = []
            for entry in entries:
                entry_rel = f"{cur_rel}/{entry.name}" if cur_rel else entry.name
                entry_path = Path(entry.path)
                st_res = None
                if entry.is_symlink():
                    target = entry_path.resolve(strict=False)
                    if not target.is_relative_to(self._root_resolved) or not target.exists():
                        continue
                    is_dir = target.is_dir()
                    is_file = target.is_file()
                    if is_file:
                        try:
                            st_res = target.stat()
                        except FileNotFoundError:
                            continue
                else:
                    is_dir = entry.is_dir(follow_symlinks=False)
                    is_file = entry.is_file(follow_symlinks=False)
                    if is_file:
                        try:
                            st_res = entry.stat(follow_symlinks=False)
                        except FileNotFoundError:
                            continue

                if is_file and st_res is not None:
                    results.append(
                        TransportFileStat(
                            rel_path=entry_rel,
                            size=int(st_res.st_size),
                            mtime_ms=int(st_res.st_mtime * 1000),
                            is_dir=False,
                        )
                    )
                elif is_dir and recursive:
                    if entry.name.lower() in excluded:
                        continue
                    subdirs.append((entry_path, entry_rel))
            dirs_done += 1
            if on_progress is not None:
                on_progress(dirs_done, len(results))
            for sd_path, sd_rel in subdirs:
                _walk(sd_path, sd_rel)

        _walk(dir_path, norm_dir)
        results.sort(key=lambda s: s.rel_path)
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
        chunk_size: int = 1_048_576,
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

        if not self._session_registered:
            logging.getLogger("smbprotocol").setLevel(logging.WARNING)
            logging.getLogger("smbclient").setLevel(logging.WARNING)
        if not self._session_registered and hasattr(self._smb_client, "register_session"):
            is_guest_or_unauth = (self._username is None and self._password is None) or (not self._password)
            if is_guest_or_unauth and hasattr(self._smb_client, "ClientConfig"):
                try:
                    self._smb_client.ClientConfig(require_secure_negotiate=False)
                except Exception:
                    pass
            if self._username is not None or self._password is not None:
                kwargs: dict[str, Any] = {
                    "username": self._username,
                    "password": self._password,
                    "port": self._port,
                }
                if not self._password:
                    kwargs["require_signing"] = False
                try:
                    self._smb_client.register_session(self._server, **kwargs)
                except TypeError:
                    kwargs.pop("require_signing", None)
                    self._smb_client.register_session(self._server, **kwargs)
            else:
                try:
                    self._smb_client.register_session(
                        self._server,
                        username="guest",
                        password="",
                        port=self._port,
                        require_signing=False,
                    )
                except TypeError:
                    self._smb_client.register_session(
                        self._server,
                        username="guest",
                        password="",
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

    def list_rel_files(
        self,
        rel_dir: str = "",
        *,
        recursive: bool = True,
        exclude_dir_names: set[str] | frozenset[str] | None = None,
    ) -> list[str]:
        return [
            st.rel_path
            for st in self.list_rel_file_stats(
                rel_dir,
                recursive=recursive,
                exclude_dir_names=exclude_dir_names,
            )
        ]

    def list_rel_file_stats(
        self,
        rel_dir: str = "",
        *,
        recursive: bool = True,
        exclude_dir_names: set[str] | frozenset[str] | None = None,
        on_progress: Callable[[int, int], None] | None = None,
    ) -> list[TransportFileStat]:
        norm_dir, dir_unc = self._unc_path(rel_dir, allow_root=True)
        client = self._ensure_client()
        st = self.stat(norm_dir)
        if st is None or not st.is_dir:
            return []

        excluded = {d.strip().lower() for d in (exclude_dir_names or ()) if str(d).strip()}

        def _scan_one_dir(cur_unc: str, cur_rel: str) -> tuple[list[TransportFileStat], list[tuple[str, str]]]:
            try:
                entries = sorted(client.scandir(cur_unc), key=lambda e: e.name)
            except OSError as exc:
                if _is_not_found_exc(exc):
                    return [], []
                raise
            dir_files: list[TransportFileStat] = []
            subdirs: list[tuple[str, str]] = []
            for entry in entries:
                entry_rel = f"{cur_rel}/{entry.name}" if cur_rel else entry.name
                entry_unc = f"{cur_unc}\\{entry.name}"
                is_sym = entry.is_symlink() if hasattr(entry, "is_symlink") else False
                if is_sym:
                    continue
                try:
                    is_file = entry.is_file(follow_symlinks=False)
                except TypeError:
                    is_file = entry.is_file()
                if is_file:
                    smb_info = getattr(entry, "smb_info", None)
                    if (
                        smb_info is not None
                        and hasattr(smb_info, "end_of_file")
                        and hasattr(smb_info, "last_write_time")
                    ):
                        lwt = smb_info.last_write_time
                        mtime_ms = int(lwt.timestamp() * 1000) if lwt is not None else 0
                        dir_files.append(
                            TransportFileStat(
                                rel_path=entry_rel,
                                size=int(smb_info.end_of_file),
                                mtime_ms=mtime_ms,
                                is_dir=False,
                            )
                        )
                    else:
                        try:
                            est = entry.stat(follow_symlinks=False) if hasattr(entry, "stat") else None
                        except TypeError:
                            est = entry.stat()
                        except OSError as exc:
                            if _is_not_found_exc(exc):
                                continue
                            raise
                        if est is None:
                            fallback = self.stat(entry_rel)
                            if fallback is not None and not fallback.is_dir:
                                dir_files.append(fallback)
                        else:
                            dir_files.append(
                                TransportFileStat(
                                    rel_path=entry_rel,
                                    size=int(est.st_size),
                                    mtime_ms=int(est.st_mtime * 1000),
                                    is_dir=False,
                                )
                            )
                    continue
                try:
                    is_dir = entry.is_dir(follow_symlinks=False)
                except TypeError:
                    is_dir = entry.is_dir()
                if is_dir and recursive:
                    if entry.name.lower() in excluded:
                        continue
                    subdirs.append((entry_unc, entry_rel))
            return dir_files, subdirs

        results: list[TransportFileStat] = []
        dirs_done = 0
        use_parallel = recursive and getattr(client, "__name__", "") == "smbclient"
        if not use_parallel:
            queue: deque[tuple[str, str]] = deque([(dir_unc, norm_dir)])
            while queue:
                c_unc, c_rel = queue.popleft()
                d_files, d_subs = _scan_one_dir(c_unc, c_rel)
                results.extend(d_files)
                queue.extend(d_subs)
                dirs_done += 1
                if on_progress is not None:
                    on_progress(dirs_done, len(results))
        else:
            max_workers = 4
            queue = deque([(dir_unc, norm_dir)])
            with ThreadPoolExecutor(max_workers=max_workers) as pool:
                in_flight: set[Any] = set()
                while queue or in_flight:
                    while queue and len(in_flight) < max_workers:
                        c_unc, c_rel = queue.popleft()
                        in_flight.add(pool.submit(_scan_one_dir, c_unc, c_rel))
                    if not in_flight:
                        break
                    done, in_flight = wait_futures(in_flight, return_when=FIRST_COMPLETED)
                    for fut in done:
                        d_files, d_subs = fut.result()
                        results.extend(d_files)
                        queue.extend(d_subs)
                        dirs_done += 1
                        if on_progress is not None:
                            on_progress(dirs_done, len(results))

        results.sort(key=lambda s: s.rel_path)
        return results

    def list_child_dirs(
        self,
        rel_dir: str = "",
        *,
        show_hidden: bool = False,
    ) -> list[dict[str, Any]]:
        """List immediate child directories under `rel_dir` without scanning files or media."""
        norm_dir, dir_unc = self._unc_path(rel_dir, allow_root=True)
        client = self._ensure_client()
        st = self.stat(norm_dir)
        if st is None or not st.is_dir:
            raise FileNotFoundError(f"SMB directory does not exist: {dir_unc}")

        sys_hidden = {"$recycle.bin", "system volume information", ".gl_nas_sys_dir"}
        try:
            entries = sorted(client.scandir(dir_unc), key=lambda e: e.name.lower())
        except OSError:
            raise

        dirs: list[tuple[str, str]] = []
        for entry in entries:
            name = str(getattr(entry, "name", "") or "")
            if not name or name in (".", ".."):
                continue
            if not show_hidden and (name.startswith(".") or name.lower() in sys_hidden):
                continue
            is_sym = entry.is_symlink() if hasattr(entry, "is_symlink") else False
            if is_sym:
                continue
            try:
                is_dir = entry.is_dir(follow_symlinks=False)
            except TypeError:
                is_dir = entry.is_dir()
            if is_dir:
                child_rel = f"{norm_dir}/{name}" if norm_dir else name
                dirs.append((name, child_rel))

        check_meta = len(dirs) <= 32
        out: list[dict[str, Any]] = []
        for name, child_rel in dirs:
            has_lib = False
            if check_meta:
                try:
                    has_lib = self.exists(f"{child_rel}/.localalbum/library.json")
                except OSError:
                    has_lib = False
            out.append({"name": name, "relPath": child_rel, "hasLocalAlbum": has_lib})
        return out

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
        chunk_size: int = 1_048_576,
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
