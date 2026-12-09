"""System tray controller (`pystray` lazy-loaded) and auto-mount library watch loop."""

from __future__ import annotations

import logging
import threading
import webbrowser
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Sequence

from localalbum_scanner.compactor import Compactor
from localalbum_scanner.lease import LeaseConflictError, LeaseManager
from localalbum_scanner.protocol import LIBRARY_JSON_REL
from localalbum_scanner.transport import LocalFsTransport

logger = logging.getLogger(__name__)


@dataclass
class TrayConfig:
    console_url: str = "http://127.0.0.1:8765/"
    poll_interval_seconds: float = 15.0
    auto_watch: bool = True
    owner_id: str = "pc-tray-watcher"
    owner_name: str = "LocalAlbum PC Tray"
    lease_ttl_ms: int = 60_000


@dataclass(frozen=True)
class WatchEvent:
    root: Path
    status: str  # "triggered" | "skipped_lease_conflict" | "error"
    detail: str = ""


def default_mount_handler(
    root: Path,
    *,
    owner_id: str = "pc-tray-watcher",
    owner_name: str = "LocalAlbum PC Tray",
    lease_ttl_ms: int = 60_000,
) -> str:
    """Run lease-guarded compaction/check on a newly mounted `.localalbum/` root."""
    transport = LocalFsTransport(root)
    if not transport.exists(LIBRARY_JSON_REL):
        return "no_library_metadata"
    lease_mgr = LeaseManager(transport, ttl_ms=lease_ttl_ms)
    with lease_mgr.lease_session("incremental", owner_id, owner_name):
        compactor = Compactor(transport)
        compactor.compact_and_publish()
    return "compacted"


class AutoWatchLoop:
    """Polls configured library/mount roots and triggers incremental sync on mount/reconnect."""

    def __init__(
        self,
        roots: Sequence[Path | str] | Callable[[], Sequence[Path | str]] = (),
        *,
        poll_interval_seconds: float = 15.0,
        enabled: bool = True,
        on_mount_fn: Callable[[Path], Any] | None = None,
        owner_id: str = "pc-tray-watcher",
        owner_name: str = "LocalAlbum PC Tray",
        lease_ttl_ms: int = 60_000,
    ) -> None:
        if poll_interval_seconds <= 0:
            raise ValueError("poll_interval_seconds must be > 0")
        self._roots_source = roots
        self._poll_interval = float(poll_interval_seconds)
        self._enabled = bool(enabled)
        self._owner_id = owner_id
        self._owner_name = owner_name
        self._lease_ttl_ms = int(lease_ttl_ms)
        self._on_mount_fn = on_mount_fn or (
            lambda p: default_mount_handler(
                p,
                owner_id=self._owner_id,
                owner_name=self._owner_name,
                lease_ttl_ms=self._lease_ttl_ms,
            )
        )
        self._lock = threading.RLock()
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._mounted_roots: set[Path] = set()
        self._events: list[WatchEvent] = []

    @property
    def enabled(self) -> bool:
        with self._lock:
            return self._enabled

    def set_enabled(self, enabled: bool) -> None:
        with self._lock:
            self._enabled = bool(enabled)

    def set_poll_interval(self, seconds: float) -> None:
        if seconds <= 0:
            raise ValueError("poll_interval_seconds must be > 0")
        with self._lock:
            self._poll_interval = float(seconds)

    @property
    def mounted_roots(self) -> set[Path]:
        with self._lock:
            return set(self._mounted_roots)

    @property
    def events(self) -> list[WatchEvent]:
        with self._lock:
            return list(self._events)

    def _current_roots(self) -> list[Path]:
        raw = self._roots_source() if callable(self._roots_source) else self._roots_source
        resolved: list[Path] = []
        for item in raw:
            p = Path(item).expanduser().resolve(strict=False)
            if p not in resolved:
                resolved.append(p)
        return resolved

    def poll_once(self) -> list[WatchEvent]:
        if not self.enabled:
            return []

        candidates = self._current_roots()
        currently_present: set[Path] = {
            p for p in candidates if p.exists() and p.is_dir()
        }

        with self._lock:
            newly_mounted = sorted(currently_present - self._mounted_roots)
            self._mounted_roots = currently_present

        emitted: list[WatchEvent] = []
        for root in newly_mounted:
            try:
                res = self._on_mount_fn(root)
                ev = WatchEvent(root=root, status="triggered", detail=str(res or "ok"))
            except LeaseConflictError:
                ev = WatchEvent(
                    root=root,
                    status="skipped_lease_conflict",
                    detail="active lease held by another device",
                )
            except Exception as exc:
                logger.exception("Auto-watch handler failed")
                ev = WatchEvent(root=root, status="error", detail=type(exc).__name__)
            emitted.append(ev)

        if emitted:
            with self._lock:
                self._events.extend(emitted)
        return emitted

    def _run_loop(self) -> None:
        while not self._stop_event.is_set():
            self.poll_once()
            with self._lock:
                interval = self._poll_interval
            if self._stop_event.wait(interval):
                break

    def start(self) -> AutoWatchLoop:
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return self
            self._stop_event.clear()
            self._thread = threading.Thread(
                target=self._run_loop,
                name="localalbum-auto-watch",
                daemon=True,
            )
            self._thread.start()
        return self

    def stop(self, timeout: float = 5.0) -> None:
        self._stop_event.set()
        with self._lock:
            t = self._thread
            self._thread = None
        if t is not None:
            t.join(timeout=timeout)


def _create_tray_image() -> Any:
    from PIL import Image, ImageDraw

    img = Image.new("RGBA", (64, 64), (15, 20, 26, 255))
    draw = ImageDraw.Draw(img)
    draw.rounded_rectangle((8, 8, 56, 56), radius=10, fill=(59, 130, 246, 255))
    draw.rectangle((20, 22, 44, 42), fill=(255, 255, 255, 255))
    return img


class SystemTrayController:
    """Optional `pystray` system tray controller (safe to import in headless environments)."""

    def __init__(
        self,
        config: TrayConfig | None = None,
        *,
        watch_loop: AutoWatchLoop | None = None,
        on_trigger_scan: Callable[[str], Any] | None = None,
        on_quit: Callable[[], None] | None = None,
    ) -> None:
        self.config = config or TrayConfig()
        self.watch_loop = watch_loop or AutoWatchLoop(
            poll_interval_seconds=self.config.poll_interval_seconds,
            enabled=self.config.auto_watch,
            owner_id=self.config.owner_id,
            owner_name=self.config.owner_name,
            lease_ttl_ms=self.config.lease_ttl_ms,
        )
        self._on_trigger_scan = on_trigger_scan
        self._on_quit = on_quit
        self._icon: Any = None

    def open_console(self) -> bool:
        return bool(webbrowser.open(self.config.console_url))

    def trigger_scan(self, mode: str = "incremental") -> Any:
        if self._on_trigger_scan is not None:
            return self._on_trigger_scan(mode)
        return self.watch_loop.poll_once()

    def toggle_auto_watch(self) -> bool:
        next_val = not self.watch_loop.enabled
        self.watch_loop.set_enabled(next_val)
        return next_val

    def build_icon(self) -> Any:
        try:
            import pystray  # type: ignore[import-not-found]
        except ImportError as exc:
            raise RuntimeError(
                "pystray is required for SystemTrayController GUI"
            ) from exc

        menu = pystray.Menu(
            pystray.MenuItem("Open Web Console", lambda _icon, _item: self.open_console()),
            pystray.MenuItem(
                "Incremental Scan Now",
                lambda _icon, _item: self.trigger_scan("incremental"),
            ),
            pystray.MenuItem(
                "Compact Snapshots",
                lambda _icon, _item: self.trigger_scan("compact"),
            ),
            pystray.MenuItem(
                "Auto-Watch",
                lambda _icon, _item: self.toggle_auto_watch(),
                checked=lambda _item: self.watch_loop.enabled,
            ),
            pystray.MenuItem("Quit", lambda _icon, _item: self.stop()),
        )
        self._icon = pystray.Icon(
            "localalbum-scanner",
            _create_tray_image(),
            "LocalAlbum PC Companion",
            menu,
        )
        return self._icon

    def run(self) -> None:
        icon = self.build_icon()
        self.watch_loop.start()
        try:
            icon.run()
        finally:
            self.stop()

    def stop(self) -> None:
        self.watch_loop.stop()
        if self._icon is not None:
            try:
                self._icon.stop()
            except Exception:
                pass
            self._icon = None
        if self._on_quit is not None:
            self._on_quit()
