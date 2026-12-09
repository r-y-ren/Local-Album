"""Zero-residue temporary session workspace, orphan sweeper, and upload TTL tracker."""

from __future__ import annotations

import os
import re
import shutil
import stat
import sys
import tempfile
import threading
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Iterable, Literal

LOCALALBUM_SESSION_PREFIX = "localalbum_session_"
DEFAULT_UPLOAD_SESSION_TTL_SECONDS = 120.0
_SESSION_ID_RE = re.compile(r"^[A-Za-z0-9_-]+$")


def _validate_session_id(session_id: str) -> str:
    if not isinstance(session_id, str) or not _SESSION_ID_RE.fullmatch(session_id):
        raise ValueError(
            f"Invalid session_id {session_id!r}: must match ^[A-Za-z0-9_-]+$"
        )
    return session_id


def _restore_write_permissions(path: Path) -> None:
    try:
        if path.parent.exists() and not path.parent.is_symlink():
            os.chmod(path.parent, stat.S_IRWXU)
    except OSError:
        pass
    try:
        if not path.is_symlink() and path.exists():
            os.chmod(path, stat.S_IRWXU)
    except OSError:
        pass


def _force_rmtree(target: Path, _retried: set[str] | None = None) -> None:
    if target.is_symlink():
        target.unlink(missing_ok=True)
        return
    if not target.exists():
        return

    retried = _retried if _retried is not None else set()

    def _handle_exc(func: Callable[..., object], path_str: str, exc: BaseException) -> None:
        p = Path(path_str)
        if isinstance(exc, FileNotFoundError) and not p.exists() and not p.is_symlink():
            return
        _restore_write_permissions(p)
        if func in (os.scandir, os.listdir) and p.is_dir() and not p.is_symlink():
            # Unreadable directory needs explicit recursive cleanup before rmdir runs.
            for child in list(p.iterdir()):
                if child.is_dir() and not child.is_symlink():
                    _force_rmtree(child, retried)
                else:
                    _restore_write_permissions(child)
                    child.unlink(missing_ok=True)
            return
        if (
            func is os.open
            or (isinstance(exc, PermissionError) and p.is_dir() and not p.is_symlink())
        ):
            if p.is_dir() and not p.is_symlink():
                if path_str in retried:
                    raise exc
                retried.add(path_str)
                _force_rmtree(p, retried)
                return
        if func is os.open:
            raise exc
        func(path_str)

    if sys.version_info >= (3, 12):
        shutil.rmtree(target, ignore_errors=False, onexc=_handle_exc)
    else:
        def _onerror(func: Callable[..., object], path_str: str, exc_info: tuple[type[BaseException], BaseException, object]) -> None:
            _handle_exc(func, path_str, exc_info[1])

        shutil.rmtree(target, ignore_errors=False, onerror=_onerror)


class SessionWorkspace:
    """Context manager creating an isolated temp dir that is strictly deleted on exit."""

    def __init__(
        self,
        base_tmp: Path | str | None = None,
        prefix: str = LOCALALBUM_SESSION_PREFIX,
        session_id: str | None = None,
    ) -> None:
        if not prefix or "/" in prefix or "\\" in prefix:
            raise ValueError(f"Invalid workspace prefix: {prefix!r}")
        self._base_tmp = Path(base_tmp) if base_tmp is not None else Path(tempfile.gettempdir())
        self._prefix = prefix
        self._session_id = (
            uuid.uuid4().hex if session_id is None else _validate_session_id(session_id)
        )
        self._path = self._base_tmp / f"{self._prefix}{self._session_id}"
        self._created = False

    @property
    def path(self) -> Path:
        return self._path

    @property
    def session_id(self) -> str:
        return self._session_id

    def create(self) -> Path:
        self._base_tmp.mkdir(parents=True, exist_ok=True)
        self._path.mkdir(mode=0o700, parents=False, exist_ok=False)
        try:
            os.chmod(self._path, 0o700)
        except OSError:
            pass
        self._created = True
        return self._path

    def cleanup(self) -> None:
        _force_rmtree(self._path)
        self._created = False

    def __enter__(self) -> Path:
        return self.create()

    def __exit__(self, exc_type: object, exc_val: object, exc_tb: object) -> Literal[False]:
        self.cleanup()
        return False


def sweep_orphaned_session_workspaces(
    base_tmp: Path | str | None = None,
    prefix: str = LOCALALBUM_SESSION_PREFIX,
    exclude: Iterable[Path] | None = None,
) -> int:
    """Remove leftover `localalbum_session_*` temp dirs from prior crashes; return count removed."""
    root = Path(base_tmp) if base_tmp is not None else Path(tempfile.gettempdir())
    if not root.exists():
        return 0
    excluded = {Path(p).resolve(strict=False) for p in (exclude or ())}
    removed = 0
    for entry in list(root.iterdir()):
        if not entry.name.startswith(prefix):
            continue
        if entry.resolve(strict=False) in excluded:
            continue
        if entry.is_dir() and not entry.is_symlink():
            _force_rmtree(entry)
        else:
            _restore_write_permissions(entry)
            entry.unlink(missing_ok=True)
        removed += 1
    return removed


@dataclass
class UploadSession:
    session_id: str
    workspace: SessionWorkspace
    path: Path
    created_at_ms: int
    last_activity_ms: int


class UploadSessionTracker:
    """Thread-safe tracker with 120s idle TTL reaping for chunked LAN video uploads."""

    def __init__(
        self,
        base_tmp: Path | str | None = None,
        default_ttl_seconds: float = DEFAULT_UPLOAD_SESSION_TTL_SECONDS,
        now_ms_fn: Callable[[], int] | None = None,
    ) -> None:
        if default_ttl_seconds < 0:
            raise ValueError("default_ttl_seconds must be >= 0")
        self._base_tmp = Path(base_tmp) if base_tmp is not None else Path(tempfile.gettempdir())
        self._default_ttl_seconds = float(default_ttl_seconds)
        self._now_ms_fn = now_ms_fn or (lambda: int(time.monotonic() * 1000))
        self._lock = threading.RLock()
        self._cond = threading.Condition(self._lock)
        self._sessions: dict[str, UploadSession] = {}
        self._closing: set[str] = set()

    def create_session(self, session_id: str | None = None) -> UploadSession:
        sid = uuid.uuid4().hex if session_id is None else _validate_session_id(session_id)
        with self._lock:
            while sid in self._closing:
                self._cond.wait()
            if sid in self._sessions:
                raise ValueError(f"Upload session {sid!r} already exists")
            ws = SessionWorkspace(base_tmp=self._base_tmp, session_id=sid)
            path = ws.create()
            now_ms = int(self._now_ms_fn())
            session = UploadSession(
                session_id=sid,
                workspace=ws,
                path=path,
                created_at_ms=now_ms,
                last_activity_ms=now_ms,
            )
            self._sessions[sid] = session
            return session

    def get_session(self, session_id: str) -> UploadSession | None:
        with self._lock:
            return self._sessions.get(session_id)

    def touch(self, session_id: str) -> bool:
        with self._lock:
            session = self._sessions.get(session_id)
            if session is None:
                return False
            session.last_activity_ms = int(self._now_ms_fn())
            return True

    def close_session(self, session_id: str) -> bool:
        with self._lock:
            session = self._sessions.pop(session_id, None)
            if session is None:
                return False
            self._closing.add(session_id)
        try:
            session.workspace.cleanup()
        finally:
            with self._lock:
                self._closing.discard(session_id)
                self._cond.notify_all()
        return True

    def reap_expired(self, ttl_seconds: float | None = None) -> list[str]:
        ttl = self._default_ttl_seconds if ttl_seconds is None else float(ttl_seconds)
        if ttl < 0:
            raise ValueError("ttl_seconds must be >= 0")
        ttl_ms = int(ttl * 1000.0)
        to_close: list[UploadSession] = []
        with self._lock:
            now_ms = int(self._now_ms_fn())
            expired_ids = [
                sid
                for sid, sess in self._sessions.items()
                if (now_ms - sess.last_activity_ms) >= ttl_ms
            ]
            for sid in expired_ids:
                to_close.append(self._sessions.pop(sid))
                self._closing.add(sid)
        first_exc: Exception | None = None
        try:
            for sess in to_close:
                try:
                    sess.workspace.cleanup()
                except Exception as exc:
                    if first_exc is None:
                        first_exc = exc
                finally:
                    with self._lock:
                        self._closing.discard(sess.session_id)
                        self._cond.notify_all()
        finally:
            if to_close:
                with self._lock:
                    for sess in to_close:
                        self._closing.discard(sess.session_id)
                    self._cond.notify_all()
        if first_exc is not None:
            raise first_exc
        return [sess.session_id for sess in to_close]

    def close_all(self) -> int:
        with self._lock:
            sessions = list(self._sessions.values())
            self._sessions.clear()
            for sess in sessions:
                self._closing.add(sess.session_id)
        first_exc: Exception | None = None
        try:
            for sess in sessions:
                try:
                    sess.workspace.cleanup()
                except Exception as exc:
                    if first_exc is None:
                        first_exc = exc
                finally:
                    with self._lock:
                        self._closing.discard(sess.session_id)
                        self._cond.notify_all()
        finally:
            if sessions:
                with self._lock:
                    for sess in sessions:
                        self._closing.discard(sess.session_id)
                    self._cond.notify_all()
        if first_exc is not None:
            raise first_exc
        return len(sessions)

    def active_count(self) -> int:
        with self._lock:
            return len(self._sessions)
