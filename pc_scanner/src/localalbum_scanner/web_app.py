"""Minimal local Web management console (zero gallery/media browsing routes) + combined ASGI/HTTP app."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import uuid
from contextlib import asynccontextmanager
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Callable, Mapping

from localalbum_scanner.lan_server import (
    BadRequestError,
    LanHttpServer,
    LanUpgradeService,
    ResourceNotFoundError,
    ServiceRequest,
    ServiceResponse,
    ServiceRouter,
    register_lan_fastapi_routes,
    register_lan_routes,
)
from localalbum_scanner.logging_guard import sanitize_text
from localalbum_scanner.pipeline import (
    CORE_STAGE_IDS,
    SCAN_PRESETS,
    BatchConfig,
    ScanTuningConfig,
)
from urllib.parse import quote
from localalbum_scanner.protocol import (
    DEFAULT_IGNORE_DIR_NAMES,
    validate_library_root_non_nested,
)
from localalbum_scanner.transport import SmbTransport, is_smb_uri, parse_smb_uri


def _sanitize_smb_display_uri(raw_uri: str) -> str:
    try:
        info = parse_smb_uri(raw_uri)
    except ValueError:
        return raw_uri
    base = info["normalized_uri"]
    user = info.get("username")
    if user:
        prefix = f"smb://{user}@"
        return base.replace("smb://", prefix, 1)
    return str(base)


def _format_smb_uri(info: Mapping[str, Any], subdir: str, *, include_creds: bool = True) -> str:
    host = str(info["server"])
    port = int(info.get("port") or 445)
    share = quote(str(info["share"]), safe="")
    auth = ""
    if include_creds and (info.get("username") is not None or info.get("password") is not None):
        u = quote(str(info.get("username") or ""), safe="")
        p = info.get("password")
        auth = f"{u}:{quote(str(p), safe='')}@" if p is not None else f"{u}@"
    host_port = f"{host}:{port}" if port != 445 else host
    base = f"smb://{auth}{host_port}/{share}"
    clean_sub = "/".join(quote(seg, safe="") for seg in str(subdir or "").split("/") if seg)
    return f"{base}/{clean_sub}" if clean_sub else base
from localalbum_scanner.rate_tracker import SlidingRateTracker, format_rate_value

logger = logging.getLogger(__name__)

VALID_SCAN_MODES: frozenset[str] = frozenset(
    {"full", "incremental", "stage-upgrade", "compact"}
)

_IMAGE_RATE_STAGES: frozenset[str] = frozenset(
    {"images", "core:semantic", "core:scene", "core:face", "core:ocr", "core:quality"}
)
_NON_RATE_STAGES: frozenset[str] = frozenset(
    {"discover", "fingerprint", "publish", "compact"}
)


def _rate_phase_for_stage(stage: str | None) -> str:
    if stage in _IMAGE_RATE_STAGES:
        return "images"
    if stage == "video":
        return "video"
    if stage in _NON_RATE_STAGES:
        return str(stage)
    return str(stage or "")

_STATIC_MIME_TYPES: dict[str, str] = {
    ".html": "text/html; charset=utf-8",
    ".js": "application/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".svg": "image/svg+xml; charset=utf-8",
}


def resolve_static_dir(explicit_dir: Path | str | None = None) -> Path:
    if explicit_dir is not None:
        return Path(explicit_dir)
    source_tree = Path(__file__).resolve().parents[2] / "web" / "static"
    if source_tree.is_dir():
        return source_tree
    installed_share = Path(sys.prefix) / "share" / "localalbum-scanner" / "web" / "static"
    if installed_share.is_dir():
        return installed_share
    return source_tree


@dataclass
class LibraryEntry:
    id: str
    path: str
    alias: str = ""
    added_at_ms: int = 0

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "path": self.path,
            "alias": self.alias,
            "addedAtMs": self.added_at_ms,
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> LibraryEntry:
        return cls(
            id=str(data["id"]),
            path=str(data["path"]),
            alias=str(data.get("alias") or ""),
            added_at_ms=int(data.get("addedAtMs", 0) or 0),
        )


@dataclass
class ScanProgressState:
    running: bool = False
    status: str = "idle"
    job_id: str | None = None
    mode: str | None = None
    library_id: str | None = None
    progress: float = 0.0
    processed_count: int = 0
    total_count: int = 0
    current_stage: str | None = None
    phase_label: str = ""
    current_library_alias: str = ""
    current_library_index: int = 0
    total_libraries: int = 0
    image_total: int = 0
    image_target_total: int | None = None
    image_processed: int = 0
    image_actual_processed: int | None = None
    image_skipped: int = 0
    image_failed: int = 0
    video_total: int = 0
    video_target_total: int | None = None
    video_processed: int = 0
    video_skipped: int = 0
    video_failed: int = 0
    ignored_count: int = 0
    ignored_by_nomedia: int = 0
    ignored_by_rule: int = 0
    thumbnails_generated: int = 0
    batch_index: int = 0
    total_batches: int = 0
    batch_size: int = 0
    stages: list[dict[str, Any]] = field(default_factory=list)
    recent_events: list[dict[str, Any]] = field(default_factory=list)
    pause_requested: bool = False
    stage_started_at_ms: int = 0
    checkpoints_published: int = 0
    recent_failures: list[dict[str, Any]] = field(default_factory=list)
    started_at_ms: int = 0
    updated_at_ms: int = 0
    completed_at_ms: int = 0
    last_error: str | None = None
    _image_rate: SlidingRateTracker = field(default_factory=SlidingRateTracker, repr=False)
    _video_rate: SlidingRateTracker = field(default_factory=SlidingRateTracker, repr=False)
    _generic_rate: SlidingRateTracker = field(default_factory=SlidingRateTracker, repr=False)

    def _effective_video_target(self) -> int:
        if self.video_target_total is not None:
            return self.video_target_total
        for st in self.stages:
            if isinstance(st, Mapping) and st.get("id") == "video":
                st_total = int(st.get("total") or 0)
                if st_total > 0:
                    return st_total
        return max(0, self.video_total - self.video_skipped)

    def to_dict(self, *, now_ms: int | None = None) -> dict[str, Any]:
        ref_ms = (
            self.completed_at_ms
            if (not self.running and self.completed_at_ms > 0)
            else (now_ms if now_ms is not None else self.updated_at_ms)
        )
        elapsed_ms = max(0, ref_ms - self.started_at_ms) if self.started_at_ms > 0 else 0
        rate = 0.0
        eta_seconds: float | None = None
        rate_unit = ""
        eta_scope = ""
        stage_ref = self.stage_started_at_ms or self.started_at_ms
        stage_elapsed_s = max(0.0, (ref_ms - stage_ref) / 1000.0) if stage_ref > 0 else 0.0

        actual_img = (
            self.image_actual_processed
            if self.image_actual_processed is not None
            else max(0, self.image_processed - self.image_skipped)
        )
        eff_image_target = (
            self.image_target_total
            if self.image_target_total is not None
            else max(0, self.image_total - self.image_skipped)
        )
        eff_video_target = self._effective_video_target()
        phase = _rate_phase_for_stage(self.current_stage)

        if phase == "video":
            rate_unit = "video"
            if self.video_processed > 0:
                rate = self._video_rate.rate(ref_ms, running=self.running)
                if rate <= 0.0 and stage_elapsed_s >= 0.25:
                    rate = (self.video_processed + self.video_failed) / stage_elapsed_s
                remaining = max(0, eff_video_target - self.video_processed - self.video_failed)
                if self.running and remaining > 0 and rate > 0.0:
                    eta_seconds = round(remaining / rate, 1)
                    eta_scope = "scan"
        elif phase == "images":
            rate_unit = "image"
            if actual_img > 0:
                rate = self._image_rate.rate(ref_ms, running=self.running)
                if rate <= 0.0 and stage_elapsed_s >= 0.25:
                    rate = (actual_img + self.image_failed) / stage_elapsed_s
                remaining = max(0, eff_image_target - actual_img - self.image_failed)
                if self.running and remaining > 0 and rate > 0.0:
                    eta_seconds = round(remaining / rate, 1)
                    eta_scope = "stage" if eff_video_target > 0 else "scan"
        elif phase in _NON_RATE_STAGES:
            if not self.running and elapsed_ms >= 250:
                actual_total = actual_img + self.video_processed
                if actual_total > 0:
                    rate = actual_total / (elapsed_ms / 1000.0)
                    if self.video_processed > 0 and actual_img == 0:
                        rate_unit = "video"
                    elif actual_img > 0 and self.video_processed == 0:
                        rate_unit = "image"
                    else:
                        rate_unit = "item"
                elif self.processed_count > 0:
                    rate = self.processed_count / (elapsed_ms / 1000.0)
                    rate_unit = "item"
        else:
            rate_unit = "item"
            if self.processed_count > 0:
                rate = self._generic_rate.rate(ref_ms, running=self.running)
                if rate <= 0.0 and elapsed_ms >= 250:
                    rate = self.processed_count / (elapsed_ms / 1000.0)
                remaining = max(0, self.total_count - self.processed_count)
                if self.running and remaining > 0 and rate > 0.0:
                    eta_seconds = round(remaining / rate, 1)
                    eta_scope = "scan"

        return {
            "running": self.running,
            "status": self.status,
            "pauseRequested": self.pause_requested,
            "jobId": self.job_id,
            "mode": self.mode,
            "libraryId": self.library_id,
            "progress": self.progress,
            "processedCount": self.processed_count,
            "totalCount": self.total_count,
            "currentStage": self.current_stage,
            "phaseLabel": self.phase_label,
            "currentLibraryAlias": self.current_library_alias,
            "currentLibraryIndex": self.current_library_index,
            "totalLibraries": self.total_libraries,
            "imageTotal": self.image_total,
            "imageTargetTotal": self.image_target_total,
            "imageProcessed": self.image_processed,
            "imageActualProcessed": actual_img,
            "imageSkipped": self.image_skipped,
            "imageFailed": self.image_failed,
            "videoTotal": self.video_total,
            "videoTargetTotal": self.video_target_total,
            "videoProcessed": self.video_processed,
            "videoSkipped": self.video_skipped,
            "videoFailed": self.video_failed,
            "ignoredCount": self.ignored_count,
            "ignoredByNomedia": self.ignored_by_nomedia,
            "ignoredByRule": self.ignored_by_rule,
            "thumbnailsGenerated": self.thumbnails_generated,
            "batchIndex": self.batch_index,
            "totalBatches": self.total_batches,
            "batchSize": self.batch_size,
            "elapsedMs": elapsed_ms,
            "itemsPerSecond": format_rate_value(rate),
            "etaSeconds": eta_seconds,
            "rateUnit": rate_unit,
            "etaScope": eta_scope,
            "checkpointsPublished": self.checkpoints_published,
            "stages": [dict(s) for s in self.stages],
            "recentEvents": [dict(e) for e in self.recent_events],
            "recentFailures": [dict(f) for f in self.recent_failures],
            "startedAtMs": self.started_at_ms,
            "updatedAtMs": self.updated_at_ms,
            "completedAtMs": self.completed_at_ms,
            "lastError": self.last_error,
        }


@dataclass
class WebConsoleConfig:
    host: str = "127.0.0.1"
    port: int = 8765
    config_path: Path | None = None
    static_dir: Path | None = None
    run_scans_inline: bool = False


def _default_models_config() -> dict[str, Any]:
    return {
        "device": "cpu",
        "modelDir": "",
        "tagTranslationsCsv": "",
        "slots": {
            stage_id: {"enabled": True, "providerId": "", "modelId": "", "modelVersion": 1}
            for stage_id in CORE_STAGE_IDS
        },
        "vlm": {
            "enabled": False,
            "baseUrl": "",
            "model": "",
            "apiKey": "",
        },
        "asr": {
            "enabled": True,
            "model": "",
        },
        "textCompanion": {
            "exportEnabled": True,
        },
    }


def _default_watch_config() -> dict[str, Any]:
    return {
        "autoWatch": True,
        "pollIntervalSeconds": 15.0,
        "watchUsb": True,
        "watchSmb": True,
    }


class WebConsoleService:
    """State, validation, and static-asset service for the minimal management console."""

    def __init__(
        self,
        config: WebConsoleConfig | None = None,
        *,
        scan_runner: Callable[[dict[str, Any], Callable[[float, int, int, str | None], None]], dict[str, Any] | None] | None = None,
        on_watch_change: Callable[[dict[str, Any]], None] | None = None,
        on_models_reload: Callable[[dict[str, Any]], dict[str, Any]] | None = None,
        on_scan_settings: Callable[[dict[str, Any]], None] | None = None,
        model_status_provider: Callable[[], dict[str, Any]] | None = None,
        lan_activity_provider: Callable[[], dict[str, Any]] | None = None,
        on_lan_stats_reset: Callable[[], dict[str, Any]] | None = None,
        on_shutdown_request: Callable[[], None] | None = None,
        initial_model_dir: str | None = None,
        initial_device: str | None = None,
        now_ms_fn: Callable[[], int] | None = None,
    ) -> None:
        self.config = config or WebConsoleConfig()
        self._static_dir = resolve_static_dir(self.config.static_dir)
        self._scan_runner = scan_runner
        self._on_watch_change = on_watch_change
        self._on_models_reload = on_models_reload
        self._on_scan_settings = on_scan_settings
        self._model_status_provider = model_status_provider
        self._lan_activity_provider = lan_activity_provider
        self._on_lan_stats_reset = on_lan_stats_reset
        self._on_shutdown_request = on_shutdown_request
        self._pre_shutdown_hooks: list[Callable[[], None]] = []
        self._force_shutdown = threading.Event()
        self._handler_invoked = threading.Event()
        self._shutdown_requested: bool = False
        self._now_ms_fn = now_ms_fn or (lambda: int(time.time() * 1000))
        self._lock = threading.RLock()

        self._libraries: list[LibraryEntry] = []
        self._ignore_dir_names: list[str] = sorted(DEFAULT_IGNORE_DIR_NAMES)
        self._ignore_patterns: list[str] = []
        self._respect_nomedia: bool = True
        self._follow_phone_rules: bool = True
        self._ignore_source: str = "phone_default"
        self._ignore_phone_device: str = ""
        self._ignore_synced_at_ms: int = 0
        self._last_phone_ignore_snapshot: dict[str, Any] | None = None
        self._models: dict[str, Any] = _default_models_config()
        self._scan: dict[str, Any] = ScanTuningConfig.from_preset("balanced").to_dict()
        self._cancel_event: threading.Event | None = None
        if initial_model_dir:
            self._models["modelDir"] = str(initial_model_dir)
        if initial_device:
            self._models["device"] = BatchConfig.for_device(initial_device).device
        self._watch: dict[str, Any] = _default_watch_config()
        self._progress = ScanProgressState()
        self._scan_threads: list[threading.Thread] = []

        if self.config.config_path is not None and self.config.config_path.is_file():
            self._load_config(self.config.config_path)

    def _now_ms(self) -> int:
        return int(self._now_ms_fn())

    def _load_config(self, path: Path) -> None:
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
        except Exception:
            logger.warning("Failed to load console config; starting with defaults")
            return
        if not isinstance(raw, Mapping):
            return
        with self._lock:
            libs = raw.get("libraries")
            if isinstance(libs, list):
                self._libraries = [LibraryEntry.from_dict(item) for item in libs if isinstance(item, Mapping)]
            dirs = raw.get("ignoreDirNames")
            if isinstance(dirs, list):
                self._ignore_dir_names = [str(x).strip() for x in dirs if str(x).strip()]
            pats = raw.get("ignorePatterns")
            if isinstance(pats, list):
                self._ignore_patterns = [str(x).strip() for x in pats if str(x).strip()]
            if "respectNomedia" in raw:
                self._respect_nomedia = bool(raw.get("respectNomedia", True))
            if "followPhoneRules" in raw:
                self._follow_phone_rules = bool(raw.get("followPhoneRules", True))
            if isinstance(raw.get("ignoreSource"), str) and raw["ignoreSource"].strip():
                self._ignore_source = raw["ignoreSource"].strip()
            if isinstance(raw.get("ignorePhoneDevice"), str):
                self._ignore_phone_device = raw["ignorePhoneDevice"].strip()
            if raw.get("ignoreSyncedAtMs"):
                self._ignore_synced_at_ms = int(raw["ignoreSyncedAtMs"] or 0)
            if isinstance(raw.get("lastPhoneIgnoreSnapshot"), Mapping):
                self._last_phone_ignore_snapshot = dict(raw["lastPhoneIgnoreSnapshot"])
            models = raw.get("models")
            if isinstance(models, Mapping):
                self._apply_models_unlocked(models)
            watch = raw.get("watch")
            if isinstance(watch, Mapping):
                self._apply_watch_unlocked(watch)
            scan = raw.get("scan")
            if isinstance(scan, Mapping):
                self._apply_scan_unlocked(scan)

    def _save_config_unlocked(self) -> None:
        if self.config.config_path is None:
            return
        cfg_path = Path(self.config.config_path)
        cfg_path.parent.mkdir(parents=True, exist_ok=True)
        payload = {
            "libraries": [lib.to_dict() for lib in self._libraries],
            "ignoreDirNames": list(self._ignore_dir_names),
            "ignorePatterns": list(self._ignore_patterns),
            "respectNomedia": bool(self._respect_nomedia),
            "followPhoneRules": bool(self._follow_phone_rules),
            "ignoreSource": self._ignore_source,
            "ignorePhoneDevice": self._ignore_phone_device,
            "ignoreSyncedAtMs": int(self._ignore_synced_at_ms),
            "lastPhoneIgnoreSnapshot": self._last_phone_ignore_snapshot,
            "models": self._models,
            "watch": self._watch,
            "scan": dict(self._scan),
        }
        tmp_path = cfg_path.with_name(f".{cfg_path.name}.{uuid.uuid4().hex}.tmp")
        try:
            tmp_path.write_text(
                json.dumps(payload, indent=2, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
            tmp_path.replace(cfg_path)
        finally:
            tmp_path.unlink(missing_ok=True)

    # ---- Static assets ----

    def read_static_file(self, filename: str) -> tuple[bytes, str]:
        if (
            not filename
            or "/" in filename
            or "\\" in filename
            or ".." in filename
            or filename.startswith(".")
        ):
            raise ResourceNotFoundError(f"Static file not found: {filename!r}")
        suffix = Path(filename).suffix.lower()
        mime = _STATIC_MIME_TYPES.get(suffix)
        if mime is None:
            raise ResourceNotFoundError(f"Unsupported static asset: {filename!r}")
        base_resolved = self._static_dir.resolve(strict=False)
        target = (base_resolved / filename).resolve(strict=False)
        if not target.is_relative_to(base_resolved) or not target.is_file():
            raise ResourceNotFoundError(f"Static file not found: {filename!r}")
        return target.read_bytes(), mime

    # ---- Libraries ----

    def _enrich_library_dict(self, lib: LibraryEntry) -> dict[str, Any]:
        d = lib.to_dict()
        if is_smb_uri(lib.path):
            d["exists"] = True
            d["hasLocalAlbum"] = True
            d["isRemote"] = True
            d["displayPath"] = _sanitize_smb_display_uri(lib.path)
            return d
        p = Path(lib.path)
        exists = False
        has_meta = False
        try:
            exists = p.is_dir()
            has_meta = exists and (p / ".localalbum" / "library.json").is_file()
        except OSError:
            pass
        d["exists"] = exists
        d["hasLocalAlbum"] = has_meta
        d["isRemote"] = False
        d["displayPath"] = lib.path
        return d

    def list_libraries(self) -> dict[str, Any]:
        with self._lock:
            return {"libraries": [self._enrich_library_dict(lib) for lib in self._libraries]}

    def add_library(self, raw_path: str, *, alias: str = "") -> dict[str, Any]:
        if not isinstance(raw_path, str) or not raw_path.strip():
            raise BadRequestError("Library path must be a non-empty string")
        if is_smb_uri(raw_path):
            try:
                smb_info = parse_smb_uri(raw_path)
            except ValueError as exc:
                raise BadRequestError(str(exc)) from exc
            resolved = str(smb_info["normalized_uri"])
            default_alias = str(smb_info["alias"])
        else:
            resolved = str(Path(raw_path).expanduser().resolve(strict=False))
            default_alias = Path(resolved).name or resolved
        with self._lock:
            existing_paths = [lib.path for lib in self._libraries]
            try:
                validate_library_root_non_nested(resolved, existing_paths)
            except ValueError as exc:
                raise BadRequestError(str(exc)) from exc
            entry = LibraryEntry(
                id=f"lib-{uuid.uuid4().hex[:12]}",
                path=resolved,
                alias=alias.strip() or default_alias,
                added_at_ms=self._now_ms(),
            )
            self._libraries.append(entry)
            self._save_config_unlocked()
            return {"library": self._enrich_library_dict(entry), "libraries": [self._enrich_library_dict(l) for l in self._libraries]}

    def remove_library(self, *, library_id: str | None = None, path: str | None = None) -> dict[str, Any]:
        if not library_id and not path:
            raise BadRequestError("Must provide library_id or path to delete")
        if path and is_smb_uri(path):
            try:
                norm_path: str | None = str(parse_smb_uri(path)["normalized_uri"])
            except ValueError:
                norm_path = path.strip()
        elif path:
            norm_path = str(Path(path).expanduser().resolve(strict=False))
        else:
            norm_path = None
        with self._lock:
            kept: list[LibraryEntry] = []
            removed: LibraryEntry | None = None
            for lib in self._libraries:
                if removed is None and (
                    (library_id and lib.id == library_id)
                    or (norm_path and lib.path == norm_path)
                ):
                    removed = lib
                else:
                    kept.append(lib)
            if removed is None:
                raise ResourceNotFoundError("Library not found")
            self._libraries = kept
            self._save_config_unlocked()
            return {"removed": removed.to_dict(), "libraries": [l.to_dict() for l in self._libraries]}

    # ---- Ignore rules ----

    def _ignore_rules_dict_unlocked(self) -> dict[str, Any]:
        return {
            "ignoreDirNames": list(self._ignore_dir_names),
            "ignorePatterns": list(self._ignore_patterns),
            "respectNomedia": bool(self._respect_nomedia),
            "followPhoneRules": bool(self._follow_phone_rules),
            "source": self._ignore_source,
            "phoneDeviceName": self._ignore_phone_device,
            "syncedAtMs": int(self._ignore_synced_at_ms),
            "hasPhoneSnapshot": self._last_phone_ignore_snapshot is not None,
            "defaultIgnoreDirNames": sorted(DEFAULT_IGNORE_DIR_NAMES),
        }

    def get_ignore_rules(self) -> dict[str, Any]:
        with self._lock:
            return self._ignore_rules_dict_unlocked()

    def update_ignore_rules(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("Ignore rules payload must be a JSON object")
        raw_dirs = payload.get("ignoreDirNames", payload.get("ignore_dir_names"))
        raw_patterns = payload.get("ignorePatterns", payload.get("ignore_patterns"))
        raw_nomedia = payload.get("respectNomedia", payload.get("respect_nomedia"))
        raw_follow = payload.get("followPhoneRules", payload.get("follow_phone_rules"))

        with self._lock:
            new_dirs = list(self._ignore_dir_names)
            new_patterns = list(self._ignore_patterns)
            rules_edited = False
            if raw_dirs is not None:
                if not isinstance(raw_dirs, list):
                    raise BadRequestError("ignoreDirNames must be a list of strings")
                new_dirs = list(dict.fromkeys(str(x).strip() for x in raw_dirs if str(x).strip()))
                if new_dirs != self._ignore_dir_names:
                    rules_edited = True
            if raw_patterns is not None:
                if not isinstance(raw_patterns, list):
                    raise BadRequestError("ignorePatterns must be a list of regex strings")
                validated: list[str] = []
                for pat in raw_patterns:
                    p_str = str(pat).strip()
                    if not p_str:
                        continue
                    try:
                        re.compile(p_str)
                    except re.error as exc:
                        raise BadRequestError(f"Invalid ignore regex {p_str!r}: {exc}") from exc
                    if p_str not in validated:
                        validated.append(p_str)
                new_patterns = validated
                if new_patterns != self._ignore_patterns:
                    rules_edited = True
            if raw_nomedia is not None:
                new_nm = bool(raw_nomedia)
                if new_nm != self._respect_nomedia:
                    rules_edited = True
                self._respect_nomedia = new_nm
            if raw_follow is not None:
                self._follow_phone_rules = bool(raw_follow)

            self._ignore_dir_names = new_dirs
            self._ignore_patterns = new_patterns
            if rules_edited:
                if (
                    sorted(self._ignore_dir_names) == sorted(DEFAULT_IGNORE_DIR_NAMES)
                    and not self._ignore_patterns
                    and self._respect_nomedia
                ):
                    self._ignore_source = "phone_default"
                else:
                    self._ignore_source = "custom"
            self._save_config_unlocked()
            return self._ignore_rules_dict_unlocked()

    def sync_ignore_rules_from_phone(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        """Receive Android phone's ignore rules over LAN/USB and apply if `followPhoneRules` is enabled."""
        if not isinstance(payload, Mapping):
            raise BadRequestError("Ignore rules payload must be a JSON object")
        raw_dirs = payload.get("ignoreDirNames")
        if raw_dirs is None:
            dirs = sorted(DEFAULT_IGNORE_DIR_NAMES)
        elif isinstance(raw_dirs, list):
            dirs = list(dict.fromkeys(str(x).strip() for x in raw_dirs if str(x).strip())) or sorted(DEFAULT_IGNORE_DIR_NAMES)
        else:
            raise BadRequestError("ignoreDirNames must be a list of strings")

        raw_patterns = payload.get("ignorePatterns") or []
        if not isinstance(raw_patterns, list):
            raise BadRequestError("ignorePatterns must be a list of regex strings")
        valid_patterns: list[str] = []
        for pat in raw_patterns:
            p_str = str(pat).strip()
            if not p_str:
                continue
            try:
                re.compile(p_str)
            except re.error:
                # Match Android IgnorePatternMatcher: skip invalid regexes without failing sync.
                continue
            if p_str not in valid_patterns:
                valid_patterns.append(p_str)

        respect_nomedia = bool(payload.get("respectNomedia", True))
        device_name = sanitize_text(str(payload.get("deviceName") or "Android").strip())[:64] or "Android"
        now_ms = self._now_ms()
        snap = {
            "ignoreDirNames": dirs,
            "ignorePatterns": valid_patterns,
            "respectNomedia": respect_nomedia,
            "deviceName": device_name,
            "syncedAtMs": now_ms,
        }
        with self._lock:
            self._last_phone_ignore_snapshot = snap
            self._ignore_phone_device = device_name
            self._ignore_synced_at_ms = now_ms
            applied = False
            if self._follow_phone_rules:
                self._ignore_dir_names = list(dirs)
                self._ignore_patterns = list(valid_patterns)
                self._respect_nomedia = respect_nomedia
                self._ignore_source = "phone_sync"
                applied = True
            self._save_config_unlocked()
            out = self._ignore_rules_dict_unlocked()
            out["applied"] = applied
            return out

    def reset_ignore_rules_to_phone(self, *, prefer_synced: bool = True) -> dict[str, Any]:
        with self._lock:
            snap = self._last_phone_ignore_snapshot if prefer_synced else None
            self._follow_phone_rules = True
            if isinstance(snap, Mapping):
                self._ignore_dir_names = list(snap.get("ignoreDirNames") or sorted(DEFAULT_IGNORE_DIR_NAMES))
                self._ignore_patterns = list(snap.get("ignorePatterns") or [])
                self._respect_nomedia = bool(snap.get("respectNomedia", True))
                self._ignore_phone_device = str(snap.get("deviceName") or self._ignore_phone_device)
                self._ignore_synced_at_ms = int(snap.get("syncedAtMs") or self._ignore_synced_at_ms)
                self._ignore_source = "phone_sync"
            else:
                self._ignore_dir_names = sorted(DEFAULT_IGNORE_DIR_NAMES)
                self._ignore_patterns = []
                self._respect_nomedia = True
                self._ignore_source = "phone_default"
            self._save_config_unlocked()
            return self._ignore_rules_dict_unlocked()

    # ---- Visual directory picker (directories + optional .csv only; ZERO media listing) ----

    def list_fs_roots(self) -> dict[str, Any]:
        roots: list[dict[str, str]] = []
        seen: set[str] = set()

        def _add(label: str, path: Path) -> None:
            try:
                if not path.exists() or not path.is_dir():
                    return
                resolved = str(path.resolve(strict=False))
            except OSError:
                return
            if resolved in seen:
                return
            seen.add(resolved)
            roots.append({"label": label, "path": resolved})

        home = Path.home()
        _add("主目录", home)
        with self._lock:
            cur_model_dir = str(self._models.get("modelDir") or "").strip()
        if cur_model_dir:
            _add("当前模型目录", Path(cur_model_dir).expanduser())
        repo_models = Path(__file__).resolve().parents[3] / "dist" / "model_packages"
        _add("默认模型包 (dist)", repo_models)

        if os.name == "nt":
            for letter in "CDEFGHIJKLMNOPQRSTUVWXYZ":
                drive = Path(f"{letter}:\\")
                if drive.exists():
                    _add(f"磁盘 ({letter}:)", drive)
        else:
            user_name = os.environ.get("USER") or home.name
            for label, cand in (
                ("外置挂载 (/run/media)", Path("/run/media") / user_name),
                ("外置挂载 (/media)", Path("/media") / user_name),
                ("外置挂载 (/media)", Path("/media")),
                ("挂载点 (/mnt)", Path("/mnt")),
                ("外置卷 (/Volumes)", Path("/Volumes")),
                ("根目录 (/)", Path("/")),
            ):
                _add(label, cand)
        with self._lock:
            smb_libs = [lib.path for lib in self._libraries if is_smb_uri(lib.path)]
        for raw_smb in smb_libs:
            try:
                info = parse_smb_uri(raw_smb)
            except ValueError:
                continue
            share_uri = _format_smb_uri(info, "", include_creds=True)
            share_label = f"SMB ({info['server']}/{info['share']})"
            if share_uri not in seen:
                seen.add(share_uri)
                roots.append({"label": share_label, "path": share_uri})
            full_uri = _format_smb_uri(info, info.get("subdir", ""), include_creds=True)
            if full_uri not in seen:
                seen.add(full_uri)
                roots.append({"label": f"SMB 库 ({info['alias']})", "path": full_uri})
        return {"roots": roots, "home": str(home)}

    def _list_smb_dirs(
        self,
        raw_uri: str,
        *,
        show_hidden: bool = False,
    ) -> dict[str, Any]:
        try:
            info = parse_smb_uri(raw_uri)
        except ValueError as exc:
            raise BadRequestError(str(exc)) from exc
        subdir = str(info.get("subdir") or "")
        transport = SmbTransport(
            server=info["server"],
            share=info["share"],
            subdir=subdir,
            port=int(info["port"]),
            username=info["username"],
            password=info["password"],
            read_only=True,
        )
        try:
            child_dirs = transport.list_child_dirs("", show_hidden=show_hidden)
            has_cur_lib = transport.exists(".localalbum/library.json")
        except FileNotFoundError as exc:
            raise ResourceNotFoundError(f"SMB 目录不存在: {exc}") from exc
        except RuntimeError as exc:
            raise BadRequestError(str(exc)) from exc
        except OSError as exc:
            raise BadRequestError(f"连接 SMB 共享失败: {exc}") from exc

        cur_uri = _format_smb_uri(info, subdir, include_creds=True)
        if subdir:
            parent_sub = subdir.rsplit("/", 1)[0] if "/" in subdir else ""
            parent_uri: str | None = _format_smb_uri(info, parent_sub, include_creds=True)
        else:
            parent_uri = None

        entries = [
            {
                "name": d["name"],
                "path": _format_smb_uri(
                    info,
                    f"{subdir}/{d['relPath']}" if subdir else str(d["relPath"]),
                    include_creds=True,
                ),
                "isDir": True,
                "hasLocalAlbum": bool(d.get("hasLocalAlbum", False)),
                "hasModelManifest": False,
            }
            for d in child_dirs
        ]
        return {
            "currentPath": cur_uri,
            "parentPath": parent_uri,
            "hasLocalAlbum": has_cur_lib,
            "isRemote": True,
            "entries": entries[:400],
            "truncated": len(entries) > 400,
        }

    def list_fs_dirs(
        self,
        raw_path: str | None = None,
        *,
        include_csv: bool = False,
        show_hidden: bool = False,
    ) -> dict[str, Any]:
        if raw_path and is_smb_uri(raw_path):
            return self._list_smb_dirs(raw_path, show_hidden=show_hidden)
        target = Path(raw_path).expanduser() if (raw_path and raw_path.strip()) else Path.home()
        try:
            resolved = target.resolve(strict=False)
        except OSError as exc:
            raise BadRequestError(f"无法解析路径: {exc}") from exc
        if resolved.is_file():
            resolved = resolved.parent
        if not resolved.exists() or not resolved.is_dir():
            raise ResourceNotFoundError(f"目录不存在: {resolved}")

        entries: list[dict[str, Any]] = []
        try:
            children = list(os.scandir(resolved))
        except PermissionError as exc:
            raise BadRequestError(f"无权限访问目录: {resolved}") from exc
        except OSError as exc:
            raise BadRequestError(f"读取目录失败: {exc}") from exc

        for entry in children:
            name = entry.name
            if not show_hidden and name.startswith("."):
                continue
            try:
                is_dir = entry.is_dir(follow_symlinks=True)
            except OSError:
                continue
            if is_dir:
                has_lib = False
                has_model = False
                try:
                    p = Path(entry.path)
                    has_lib = (p / ".localalbum" / "library.json").is_file()
                    has_model = (p / "manifest.json").is_file()
                except OSError:
                    pass
                entries.append(
                    {
                        "name": name,
                        "path": str(Path(entry.path)),
                        "isDir": True,
                        "hasLocalAlbum": has_lib,
                        "hasModelManifest": has_model,
                    }
                )
            elif include_csv and name.lower().endswith(".csv"):
                entries.append(
                    {
                        "name": name,
                        "path": str(Path(entry.path)),
                        "isDir": False,
                        "hasLocalAlbum": False,
                        "hasModelManifest": False,
                    }
                )

        entries.sort(key=lambda e: (not e["isDir"], e["name"].lower()))
        parent = str(resolved.parent) if resolved.parent != resolved else None
        has_cur_lib = False
        try:
            has_cur_lib = (resolved / ".localalbum" / "library.json").is_file()
        except OSError:
            pass
        return {
            "currentPath": str(resolved),
            "parentPath": parent,
            "hasLocalAlbum": has_cur_lib,
            "entries": entries[:400],
            "truncated": len(entries) > 400,
        }

    # ---- Visual USB ADB reverse helper ----

    def get_adb_status(self, *, port: int | None = None) -> dict[str, Any]:
        eff_port = int(port or self.config.port or 8765)
        adb_bin = shutil.which("adb")
        if not adb_bin:
            return {
                "available": False,
                "port": eff_port,
                "phoneUrl": f"http://127.0.0.1:{eff_port}",
                "devices": [],
                "message": "未检测到 adb 命令（请安装 Android Platform-Tools 并加入 PATH）",
            }
        try:
            proc = subprocess.run(
                [adb_bin, "devices", "-l"],
                capture_output=True,
                text=True,
                timeout=3.0,
            )
        except Exception as exc:
            return {
                "available": True,
                "port": eff_port,
                "phoneUrl": f"http://127.0.0.1:{eff_port}",
                "devices": [],
                "message": f"ADB 查询失败：{sanitize_text(str(exc))}",
            }
        devices: list[dict[str, Any]] = []
        for raw_line in (proc.stdout or "").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("List of devices"):
                continue
            parts = line.split()
            if len(parts) < 2:
                continue
            serial, state = parts[0], parts[1]
            model = ""
            for token in parts[2:]:
                if token.startswith("model:"):
                    model = token.split(":", 1)[1].replace("_", " ")
                    break
            reversed_active = False
            if state == "device":
                try:
                    rev = subprocess.run(
                        [adb_bin, "-s", serial, "reverse", "--list"],
                        capture_output=True,
                        text=True,
                        timeout=2.0,
                    )
                    target_tok = f"tcp:{eff_port}"
                    reversed_active = any(
                        target_tok in ln for ln in (rev.stdout or "").splitlines()
                    )
                except Exception:
                    pass
            devices.append(
                {
                    "serial": serial,
                    "state": state,
                    "model": model or serial,
                    "reverseActive": reversed_active,
                }
            )
        return {
            "available": True,
            "port": eff_port,
            "phoneUrl": f"http://127.0.0.1:{eff_port}",
            "devices": devices,
            "message": "" if devices else "未发现已连接的 USB 手机（请开启 USB 调试并允许此电脑授权）",
        }

    def set_adb_reverse(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("ADB reverse payload must be a JSON object")
        action = str(payload.get("action") or "enable").strip().lower()
        if action not in ("enable", "disable"):
            raise BadRequestError("action must be 'enable' or 'disable'")
        raw_port = payload.get("port")
        eff_port = int(raw_port if raw_port is not None else (self.config.port or 8765))
        if eff_port < 1 or eff_port > 65535:
            raise BadRequestError("Invalid port")
        serial = str(payload.get("serial") or "").strip()
        if serial and not re.match(r"^[A-Za-z0-9._:-]+$", serial):
            raise BadRequestError("Invalid device serial")
        adb_bin = shutil.which("adb")
        if not adb_bin:
            raise BadRequestError("未检测到 adb 命令，请先安装 Android Platform-Tools")
        cmd = [adb_bin]
        if serial:
            cmd.extend(["-s", serial])
        if action == "disable":
            cmd.extend(["reverse", "--remove", f"tcp:{eff_port}"])
        else:
            cmd.extend(["reverse", f"tcp:{eff_port}", f"tcp:{eff_port}"])
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True, timeout=5.0)
        except Exception as exc:
            raise BadRequestError(f"执行 adb 失败：{sanitize_text(str(exc))}") from exc
        if proc.returncode != 0:
            err = (proc.stderr or proc.stdout or "").strip()
            raise BadRequestError(f"adb reverse 失败：{sanitize_text(err)}")
        status = self.get_adb_status(port=eff_port)
        status["action"] = action
        status["ok"] = True
        return status

    # ---- Models ----

    def _apply_models_unlocked(self, payload: Mapping[str, Any]) -> None:
        if "device" in payload and payload["device"] is not None:
            try:
                cfg = BatchConfig.for_device(str(payload["device"]))
            except ValueError as exc:
                raise BadRequestError(str(exc)) from exc
            self._models["device"] = cfg.device

        if "modelDir" in payload and payload["modelDir"] is not None:
            raw_dir = str(payload["modelDir"]).strip()
            if "\x00" in raw_dir:
                raise BadRequestError("modelDir must not contain NUL bytes")
            self._models["modelDir"] = raw_dir

        if "tagTranslationsCsv" in payload and payload["tagTranslationsCsv"] is not None:
            raw_csv = str(payload["tagTranslationsCsv"]).strip()
            if "\x00" in raw_csv:
                raise BadRequestError("tagTranslationsCsv must not contain NUL bytes")
            self._models["tagTranslationsCsv"] = raw_csv

        slots_in = payload.get("slots")
        if isinstance(slots_in, Mapping):
            for slot_id, slot_val in slots_in.items():
                if slot_id not in CORE_STAGE_IDS:
                    raise BadRequestError(f"Unknown capability slot: {slot_id!r}")
                if not isinstance(slot_val, Mapping):
                    raise BadRequestError(f"Slot {slot_id!r} config must be an object")
                cur = dict(self._models["slots"].get(slot_id, {}))
                if "enabled" in slot_val:
                    cur["enabled"] = bool(slot_val["enabled"])
                if "providerId" in slot_val:
                    cur["providerId"] = str(slot_val["providerId"] or "").strip()
                if "modelId" in slot_val:
                    cur["modelId"] = str(slot_val["modelId"] or "").strip()
                if "modelVersion" in slot_val and slot_val["modelVersion"] is not None:
                    ver = int(slot_val["modelVersion"])
                    if ver < 1:
                        raise BadRequestError("modelVersion must be >= 1")
                    cur["modelVersion"] = ver
                self._models["slots"][slot_id] = cur

        vlm_in = payload.get("vlm")
        if isinstance(vlm_in, Mapping):
            cur_vlm = dict(self._models["vlm"])
            if "enabled" in vlm_in:
                cur_vlm["enabled"] = bool(vlm_in["enabled"])
            if "baseUrl" in vlm_in:
                cur_vlm["baseUrl"] = str(vlm_in["baseUrl"] or "").strip()
            if "model" in vlm_in:
                cur_vlm["model"] = str(vlm_in["model"] or "").strip()
            if "apiKey" in vlm_in and vlm_in["apiKey"] is not None:
                cur_vlm["apiKey"] = str(vlm_in["apiKey"])
            self._models["vlm"] = cur_vlm

        asr_in = payload.get("asr")
        if isinstance(asr_in, Mapping):
            cur_asr = dict(self._models["asr"])
            if "enabled" in asr_in:
                cur_asr["enabled"] = bool(asr_in["enabled"])
            if "model" in asr_in:
                cur_asr["model"] = str(asr_in["model"] or "").strip()
            self._models["asr"] = cur_asr

        tc_in = payload.get("textCompanion")
        if isinstance(tc_in, Mapping):
            cur_tc = dict(self._models["textCompanion"])
            if "exportEnabled" in tc_in:
                cur_tc["exportEnabled"] = bool(tc_in["exportEnabled"])
            self._models["textCompanion"] = cur_tc

    def get_models(self) -> dict[str, Any]:
        with self._lock:
            vlm_raw = self._models["vlm"]
            vlm_safe = {
                "enabled": bool(vlm_raw.get("enabled")),
                "baseUrl": str(vlm_raw.get("baseUrl") or ""),
                "model": str(vlm_raw.get("model") or ""),
                "hasApiKey": bool(vlm_raw.get("apiKey")),
            }
            return {
                "device": self._models["device"],
                "modelDir": str(self._models.get("modelDir") or ""),
                "tagTranslationsCsv": str(self._models.get("tagTranslationsCsv") or ""),
                "batchConfig": asdict(self._resolved_batch_unlocked()),
                "slots": {k: dict(v) for k, v in self._models["slots"].items()},
                "vlm": vlm_safe,
                "asr": dict(self._models["asr"]),
                "textCompanion": dict(self._models["textCompanion"]),
            }

    def update_models(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("Models payload must be a JSON object")
        with self._lock:
            self._apply_models_unlocked(payload)
            self._save_config_unlocked()
        self._notify_scan_settings()
        return self.get_models()

    def _parse_batch_override(self, value: Any, *, maximum: int, field: str) -> int | None:
        if value is None or value == "":
            return None
        if isinstance(value, bool) or not isinstance(value, int):
            raise BadRequestError(f"{field} must be an integer or null")
        if value < 1 or value > maximum:
            raise BadRequestError(f"{field} must be between 1 and {maximum}")
        return value

    def _apply_scan_unlocked(self, payload: Mapping[str, Any]) -> None:
        if payload.get("useDeviceDefaults") is True:
            self._scan["imageBatchSize"] = None
            self._scan["ocrBatchSize"] = None
            if len(payload) == 1:
                return

        preset_raw = str(payload.get("preset") or "").strip().lower()
        tuning_keys: set[str] = set()
        for camel_k in ScanTuningConfig.from_preset("balanced").to_dict():
            if camel_k == "preset":
                continue
            tuning_keys.add(camel_k)
            tuning_keys.add(re.sub(r"([A-Z])", r"_\1", camel_k).lower())
        has_tuning_overrides = any(k in payload for k in tuning_keys)

        try:
            if preset_raw in SCAN_PRESETS and (
                payload.get("applyPreset") is True or not has_tuning_overrides
            ):
                base_dict = ScanTuningConfig.from_preset(preset_raw).to_dict()
                if has_tuning_overrides:
                    merged = dict(base_dict)
                    merged.update(payload)
                    cfg = ScanTuningConfig.from_dict(merged)
                else:
                    cfg = ScanTuningConfig.from_preset(preset_raw)
            else:
                merged = dict(self._scan)
                merged.update(payload)
                if "imageBatchSize" in payload:
                    merged["imageBatchSize"] = self._parse_batch_override(
                        payload.get("imageBatchSize"),
                        maximum=BatchConfig.IMAGE_BATCH_MAX,
                        field="imageBatchSize",
                    )
                if "ocrBatchSize" in payload:
                    merged["ocrBatchSize"] = self._parse_batch_override(
                        payload.get("ocrBatchSize"),
                        maximum=BatchConfig.OCR_BATCH_MAX,
                        field="ocrBatchSize",
                    )
                if has_tuning_overrides and "preset" not in payload:
                    merged["preset"] = "custom"
                cfg = ScanTuningConfig.from_dict(merged)
            BatchConfig.resolve(
                str(self._models.get("device") or "cpu"),
                cfg.image_batch_size,
                cfg.ocr_batch_size,
            )
        except ValueError as exc:
            raise BadRequestError(str(exc)) from exc
        self._scan = cfg.to_dict()

    def _resolved_batch_unlocked(self) -> BatchConfig:
        return BatchConfig.resolve(
            str(self._models.get("device") or "cpu"),
            self._scan.get("imageBatchSize"),
            self._scan.get("ocrBatchSize"),
        )

    def resolved_batch_config(self) -> BatchConfig:
        with self._lock:
            return self._resolved_batch_unlocked()

    def get_scan_settings(self) -> dict[str, Any]:
        with self._lock:
            defaults = BatchConfig.for_device(str(self._models.get("device") or "cpu"))
            resolved = self._resolved_batch_unlocked()
            cfg = ScanTuningConfig.from_dict(self._scan).to_dict()
            return {
                **cfg,
                "device": defaults.device,
                "imageBatchSize": resolved.batch_size,
                "ocrBatchSize": resolved.ocr_batch_size,
                "imageBatchSizeOverride": self._scan.get("imageBatchSize"),
                "ocrBatchSizeOverride": self._scan.get("ocrBatchSize"),
                "deviceDefaults": {
                    "imageBatchSize": defaults.batch_size,
                    "ocrBatchSize": defaults.ocr_batch_size,
                },
                "limits": {
                    "imageBatchMax": BatchConfig.IMAGE_BATCH_MAX,
                    "ocrBatchMax": BatchConfig.OCR_BATCH_MAX,
                },
                "presets": {
                    k: ScanTuningConfig.from_preset(k).to_dict()
                    for k in ("fast", "balanced", "deep")
                },
            }

    def update_scan_settings(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("Scan settings payload must be a JSON object")
        with self._lock:
            self._apply_scan_unlocked(payload)
            self._save_config_unlocked()
        self._notify_scan_settings()
        return self.get_scan_settings()

    def _notify_scan_settings(self) -> None:
        if self._on_scan_settings is None:
            return
        self._on_scan_settings(self.get_scan_settings())

    def list_model_packages(self, model_dir_override: str | None = None) -> dict[str, Any]:
        from localalbum_scanner.onnx_backends import default_model_dir, list_all_model_packages

        with self._lock:
            configured_dir = str(self._models.get("modelDir") or "").strip()
        target_str = (model_dir_override or "").strip() or configured_dir
        if target_str:
            target = Path(target_str).expanduser().resolve(strict=False)
        else:
            fallback = default_model_dir()
            target = fallback if fallback is not None else None
        packages = list_all_model_packages(target) if target is not None else []
        status = self._model_status_provider() if self._model_status_provider is not None else {}
        return {
            "modelDir": str(target) if target is not None else "",
            "exists": bool(target is not None and target.is_dir()),
            "packages": packages,
            "loaded": list(status.get("loaded") or []),
            "skipped": list(status.get("skipped") or []),
            "availableProviders": list(status.get("availableProviders") or []),
            "offlineOnly": True,
        }

    def reload_models(self, payload: Mapping[str, Any] | None = None) -> dict[str, Any]:
        if payload is not None:
            if not isinstance(payload, Mapping):
                raise BadRequestError("Models reload payload must be a JSON object")
            with self._lock:
                self._apply_models_unlocked(payload)
                self._save_config_unlocked()
        models_snapshot = self.get_models()
        runtime_status: dict[str, Any] = {}
        if self._on_models_reload is not None:
            runtime_status = self._on_models_reload(models_snapshot) or {}
        pkg_info = self.list_model_packages()
        return {
            "reloaded": self._on_models_reload is not None,
            "models": models_snapshot,
            "modelDir": runtime_status.get("modelDir") or pkg_info["modelDir"],
            "loaded": runtime_status.get("loaded", pkg_info["loaded"]),
            "skipped": runtime_status.get("skipped", pkg_info["skipped"]),
            "availableProviders": runtime_status.get(
                "availableProviders", pkg_info["availableProviders"]
            ),
            "packages": pkg_info["packages"],
            "offlineOnly": True,
        }

    # ---- Watch toggle ----

    def _apply_watch_unlocked(self, payload: Mapping[str, Any]) -> None:
        if "autoWatch" in payload:
            self._watch["autoWatch"] = bool(payload["autoWatch"])
        if "pollIntervalSeconds" in payload and payload["pollIntervalSeconds"] is not None:
            interval = float(payload["pollIntervalSeconds"])
            if interval <= 0:
                raise BadRequestError("pollIntervalSeconds must be > 0")
            self._watch["pollIntervalSeconds"] = interval
        if "watchUsb" in payload:
            self._watch["watchUsb"] = bool(payload["watchUsb"])
        if "watchSmb" in payload:
            self._watch["watchSmb"] = bool(payload["watchSmb"])

    def get_watch(self) -> dict[str, Any]:
        with self._lock:
            return dict(self._watch)

    def update_watch(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("Watch payload must be a JSON object")
        with self._lock:
            self._apply_watch_unlocked(payload)
            self._save_config_unlocked()
            snapshot = dict(self._watch)
        if self._on_watch_change is not None:
            self._on_watch_change(snapshot)
        return snapshot

    # ---- Scans & live progress ----

    def get_progress(self) -> dict[str, Any]:
        now_ms = self._now_ms()
        with self._lock:
            data = self._progress.to_dict(now_ms=now_ms)
            data["shuttingDown"] = self._shutdown_requested
            provider = self._lan_activity_provider
        if provider is not None:
            try:
                data["lanActivity"] = provider()
            except Exception:
                logger.debug("Failed to read LAN activity snapshot", exc_info=True)
        return data

    def set_shutdown_handler(self, on_shutdown_request: Callable[[], None] | None) -> None:
        with self._lock:
            self._on_shutdown_request = on_shutdown_request

    def add_pre_shutdown_hook(self, hook: Callable[[], None]) -> None:
        with self._lock:
            self._pre_shutdown_hooks.append(hook)

    def reset_lan_stats(self) -> dict[str, Any]:
        with self._lock:
            cb = self._on_lan_stats_reset
        if cb is not None:
            return {"lanActivity": cb()}
        return {"lanActivity": None}

    def set_lan_activity_hooks(
        self,
        *,
        provider: Callable[[], dict[str, Any]] | None = None,
        on_reset: Callable[[], dict[str, Any]] | None = None,
    ) -> None:
        with self._lock:
            self._lan_activity_provider = provider
            self._on_lan_stats_reset = on_reset

    def _update_progress(
        self,
        progress: float,
        processed: int,
        total: int,
        stage: str | None = None,
        details: Mapping[str, Any] | None = None,
    ) -> None:
        now_ms = self._now_ms()
        with self._lock:
            p = self._progress
            prev_phase = _rate_phase_for_stage(p.current_stage)
            prev_lib_idx = p.current_library_index

            incoming_lib_idx = (
                max(0, int(details["currentLibraryIndex"]))
                if isinstance(details, Mapping)
                and "currentLibraryIndex" in details
                and details["currentLibraryIndex"] is not None
                else p.current_library_index
            )
            lib_changed = incoming_lib_idx > 0 and prev_lib_idx > 0 and incoming_lib_idx != prev_lib_idx
            if lib_changed:
                p.stage_started_at_ms = now_ms
                p._image_rate.reset(now_ms, 0)
                p._video_rate.reset(now_ms, 0)
                p._generic_rate.reset(now_ms, 0)
                p.image_target_total = None
                p.image_actual_processed = None
                p.video_target_total = None
                p.image_processed = 0
                p.image_skipped = 0
                p.image_failed = 0
                p.video_processed = 0
                p.video_skipped = 0
                p.video_failed = 0

            p.progress = max(0.0, min(1.0, float(progress)))
            p.processed_count = max(0, int(processed))
            p.total_count = max(0, int(total))
            if stage is not None:
                p.current_stage = stage
            new_phase = _rate_phase_for_stage(p.current_stage)

            if new_phase != prev_phase:
                p.stage_started_at_ms = now_ms
                if new_phase == "images":
                    p._image_rate.reset(now_ms, 0)
                elif new_phase == "video":
                    p._video_rate.reset(now_ms, 0)
                elif new_phase not in _NON_RATE_STAGES:
                    p._generic_rate.reset(now_ms, 0)

            if isinstance(details, Mapping):
                int_fields = (
                    ("currentLibraryIndex", "current_library_index"),
                    ("totalLibraries", "total_libraries"),
                    ("imageTotal", "image_total"),
                    ("imageProcessed", "image_processed"),
                    ("imageSkipped", "image_skipped"),
                    ("imageFailed", "image_failed"),
                    ("videoTotal", "video_total"),
                    ("videoProcessed", "video_processed"),
                    ("videoSkipped", "video_skipped"),
                    ("videoFailed", "video_failed"),
                    ("ignoredCount", "ignored_count"),
                    ("ignoredByNomedia", "ignored_by_nomedia"),
                    ("ignoredByRule", "ignored_by_rule"),
                    ("thumbnailsGenerated", "thumbnails_generated"),
                    ("batchIndex", "batch_index"),
                    ("totalBatches", "total_batches"),
                    ("batchSize", "batch_size"),
                    ("checkpointsPublished", "checkpoints_published"),
                )
                for key, attr in int_fields:
                    if key in details and details[key] is not None:
                        setattr(p, attr, max(0, int(details[key])))
                if "imageTargetTotal" in details and details["imageTargetTotal"] is not None:
                    p.image_target_total = max(0, int(details["imageTargetTotal"]))
                if "imageActualProcessed" in details and details["imageActualProcessed"] is not None:
                    p.image_actual_processed = max(0, int(details["imageActualProcessed"]))
                if "videoTargetTotal" in details and details["videoTargetTotal"] is not None:
                    p.video_target_total = max(0, int(details["videoTargetTotal"]))
                if "phaseLabel" in details and details["phaseLabel"] is not None:
                    p.phase_label = sanitize_text(str(details["phaseLabel"]))
                if "currentLibraryAlias" in details and details["currentLibraryAlias"] is not None:
                    p.current_library_alias = sanitize_text(str(details["currentLibraryAlias"]))
                if "stages" in details and isinstance(details["stages"], list):
                    p.stages = [dict(s) for s in details["stages"] if isinstance(s, Mapping)]
                if "recentFailures" in details and isinstance(details["recentFailures"], list):
                    p.recent_failures = [
                        {
                            "mediaKey": str(f.get("mediaKey") or "")[:16],
                            "stage": str(f.get("stage") or ""),
                            "error": sanitize_text(str(f.get("error") or ""))[:160],
                        }
                        for f in details["recentFailures"][-25:]
                        if isinstance(f, Mapping)
                    ]
                if "event" in details and details["event"]:
                    p.recent_events.append(
                        {
                            "atMs": now_ms,
                            "stage": stage or p.current_stage or "scan",
                            "text": sanitize_text(str(details["event"])),
                        }
                    )
                    if len(p.recent_events) > 24:
                        del p.recent_events[:-24]

            if new_phase == "images":
                actual_img = (
                    p.image_actual_processed
                    if p.image_actual_processed is not None
                    else max(0, p.image_processed - p.image_skipped)
                )
                if actual_img == 0 and p.image_failed == 0 and (stage == "images" or p.current_stage == "images"):
                    p._image_rate.reset(now_ms, 0)
                    p.stage_started_at_ms = now_ms
                else:
                    p._image_rate.ensure_started(p.stage_started_at_ms or now_ms, 0)
                    if actual_img + p.image_failed > 0:
                        p._image_rate.record(now_ms, actual_img + p.image_failed)
            elif new_phase == "video":
                p._video_rate.ensure_started(p.stage_started_at_ms or now_ms, 0)
                if p.video_processed + p.video_failed > 0:
                    p._video_rate.record(now_ms, p.video_processed + p.video_failed)
            elif new_phase not in _NON_RATE_STAGES:
                p._generic_rate.ensure_started(p.stage_started_at_ms or now_ms, 0)
                if p.processed_count > 0:
                    p._generic_rate.record(now_ms, p.processed_count)

            p.updated_at_ms = now_ms

    def stop_scan(self) -> dict[str, Any]:
        """Request graceful pause: stop accepting remaining media and save partial snapshot."""
        now_ms = self._now_ms()
        with self._lock:
            p = self._progress
            if p.running and self._cancel_event is not None:
                if not self._cancel_event.is_set():
                    self._cancel_event.set()
                    p.pause_requested = True
                    p.recent_events.append(
                        {
                            "atMs": now_ms,
                            "stage": p.current_stage or "scan",
                            "text": "已请求暂停，正在保存已扫描进度并发布快照…",
                        }
                    )
                    if len(p.recent_events) > 24:
                        del p.recent_events[:-24]
                    p.updated_at_ms = now_ms
        return self.get_progress()

    def trigger_scan(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("Scan payload must be a JSON object")
        mode = str(payload.get("mode") or "incremental").strip().lower()
        if mode not in VALID_SCAN_MODES:
            raise BadRequestError(
                f"Invalid scan mode {mode!r}; expected one of {sorted(VALID_SCAN_MODES)}"
            )
        library_id = (
            str(payload["libraryId"]).strip()
            if payload.get("libraryId") is not None and str(payload["libraryId"]).strip()
            else None
        )
        library_path = (
            str(payload["libraryPath"]).strip()
            if payload.get("libraryPath") is not None and str(payload["libraryPath"]).strip()
            else None
        )

        with self._lock:
            if self._progress.running:
                raise BadRequestError("A scan or compaction job is already running")
            now_ms = self._now_ms()
            job_id = f"job-{uuid.uuid4().hex[:10]}"
            cancel_event = threading.Event()
            self._cancel_event = cancel_event
            self._progress = ScanProgressState(
                running=True,
                status="running",
                job_id=job_id,
                mode=mode,
                library_id=library_id,
                progress=0.0,
                processed_count=0,
                total_count=0,
                current_stage=mode,
                pause_requested=False,
                stage_started_at_ms=now_ms,
                started_at_ms=now_ms,
                updated_at_ms=now_ms,
            )
            job_req = {
                "jobId": job_id,
                "mode": mode,
                "libraryId": library_id,
                "libraryPath": library_path,
                "forceStages": list(payload["forceStages"])
                if isinstance(payload.get("forceStages"), list)
                else None,
                "libraries": [lib.to_dict() for lib in self._libraries],
                "scan": dict(self._scan),
                "ignoreDirNames": list(self._ignore_dir_names),
                "ignorePatterns": list(self._ignore_patterns),
                "respectNomedia": bool(self._respect_nomedia),
                "models": self.get_models(),
                "_cancelEvent": cancel_event,
            }
            initial_snapshot = self._progress.to_dict()

        def _execute() -> None:
            try:
                summary: dict[str, Any] | None = None
                if self._scan_runner is not None:
                    summary = self._scan_runner(job_req, self._update_progress)
                with self._lock:
                    done_ms = self._now_ms()
                    self._progress.running = False
                    self._progress.pause_requested = False
                    was_paused = bool(
                        isinstance(summary, Mapping) and summary.get("paused")
                    ) or cancel_event.is_set()
                    if was_paused:
                        self._progress.status = "paused"
                    else:
                        self._progress.status = "completed"
                        self._progress.progress = 1.0
                    if isinstance(summary, Mapping):
                        if "processedCount" in summary:
                            self._progress.processed_count = int(summary["processedCount"])
                        if "totalCount" in summary:
                            self._progress.total_count = int(summary["totalCount"])
                        if "checkpointsPublished" in summary:
                            self._progress.checkpoints_published = int(summary["checkpointsPublished"])
                        if isinstance(summary.get("recentFailures"), list):
                            self._progress.recent_failures = [
                                {
                                    "mediaKey": str(f.get("mediaKey") or "")[:16],
                                    "stage": str(f.get("stage") or ""),
                                    "error": sanitize_text(str(f.get("error") or ""))[:160],
                                }
                                for f in summary["recentFailures"][-25:]
                                if isinstance(f, Mapping)
                            ]
                    self._progress.updated_at_ms = done_ms
                    self._progress.completed_at_ms = done_ms
            except Exception as exc:
                logger.exception("Console scan job %s failed", job_id)
                with self._lock:
                    done_ms = self._now_ms()
                    self._progress.running = False
                    self._progress.pause_requested = False
                    self._progress.status = "failed"
                    self._progress.last_error = sanitize_text(str(exc))
                    self._progress.updated_at_ms = done_ms
                    self._progress.completed_at_ms = done_ms

        if self.config.run_scans_inline or self._scan_runner is None:
            _execute()
            return self.get_progress()

        worker = threading.Thread(
            target=_execute,
            name=f"localalbum-console-{job_id}",
            daemon=True,
        )
        with self._lock:
            self._scan_threads = [t for t in self._scan_threads if t.is_alive()]
            self._scan_threads.append(worker)
        worker.start()
        return initial_snapshot

    def request_shutdown(
        self,
        *,
        delay_seconds: float = 0.25,
        force: bool = False,
        scan_wait_seconds: float = 15.0,
    ) -> dict[str, Any]:
        """Gracefully pause any active scan, flush HTTP response, and invoke server shutdown."""
        now_ms = self._now_ms()
        eff_delay = max(0.0, min(5.0, float(delay_seconds)))
        eff_scan_wait = max(0.0, float(scan_wait_seconds))
        with self._lock:
            already_requested = self._shutdown_requested
            self._shutdown_requested = True
            waiting_for_scan = bool(self._progress.running) and not force
            handler = self._on_shutdown_request
            pre_hooks = list(self._pre_shutdown_hooks)
            scan_threads = [t for t in self._scan_threads if t.is_alive()]
            if (self._progress.running or force) and self._cancel_event is not None and not self._cancel_event.is_set():
                self._cancel_event.set()
                if self._progress.running:
                    self._progress.pause_requested = True
                    self._progress.recent_events.append(
                        {
                            "atMs": now_ms,
                            "stage": self._progress.current_stage or "scan",
                            "text": (
                                "已请求强制立即关闭服务，正在退出…"
                                if force
                                else "已请求关闭服务，正在安全保存已扫描进度并退出…"
                            ),
                        }
                    )
                    if len(self._progress.recent_events) > 24:
                        del self._progress.recent_events[:-24]
                    self._progress.updated_at_ms = now_ms

        if force:
            self._force_shutdown.set()

        for hook in pre_hooks:
            try:
                hook()
            except Exception:
                logger.exception("Web console pre-shutdown hook raised an error")

        def _invoke_handler_once() -> None:
            if handler is None or self._handler_invoked.is_set():
                return
            self._handler_invoked.set()
            try:
                handler()
            except Exception:
                logger.exception("Web console shutdown callback raised an error")

        if not already_requested and handler is not None:

            def _deferred_shutdown() -> None:
                if eff_delay > 0.0:
                    self._force_shutdown.wait(timeout=eff_delay)
                deadline = time.monotonic() + eff_scan_wait
                for t in scan_threads:
                    while t.is_alive() and not self._force_shutdown.is_set():
                        remaining = deadline - time.monotonic()
                        if remaining <= 0.0:
                            break
                        t.join(timeout=min(0.1, remaining))
                    if self._force_shutdown.is_set():
                        break
                _invoke_handler_once()

            stopper = threading.Thread(
                target=_deferred_shutdown,
                name="localalbum-console-shutdown",
                daemon=True,
            )
            stopper.start()
        elif already_requested and force and handler is not None and not self._handler_invoked.is_set():

            def _force_stopper() -> None:
                time.sleep(min(eff_delay, 0.1))
                _invoke_handler_once()

            threading.Thread(
                target=_force_stopper,
                name="localalbum-console-force-shutdown",
                daemon=True,
            ).start()

        return {
            "ok": True,
            "shuttingDown": True,
            "alreadyRequested": already_requested,
            "waitingForScanSave": waiting_for_scan,
            "handlerConfigured": handler is not None,
            "forced": bool(force),
            "message": (
                "正在强制立即关闭电脑伴侣服务…"
                if force
                else (
                    "正在安全保存已扫描进度并关闭服务…"
                    if waiting_for_scan
                    else "正在安全关闭电脑伴侣服务…"
                )
            ),
        }

    def shutdown(self) -> None:
        with self._lock:
            cancel_ev = self._cancel_event
            threads = list(self._scan_threads)
        if cancel_ev is not None:
            cancel_ev.set()
        for t in threads:
            t.join(timeout=5.0)


# ---------------------------------------------------------------------------
# Router & FastAPI Wiring
# ---------------------------------------------------------------------------


def _detect_lan_ipv4_addresses() -> list[str]:
    """Best-effort local non-loopback IPv4 discovery (zero network packets transmitted)."""
    found: list[str] = []
    seen: set[str] = set()

    def _add(ip: str) -> None:
        cleaned = (ip or "").strip()
        if not cleaned or cleaned.startswith("127.") or cleaned == "0.0.0.0" or ":" in cleaned:
            return
        if cleaned not in seen:
            seen.add(cleaned)
            found.append(cleaned)

    for probe_target in ("192.168.8.1", "192.168.1.1", "10.0.0.1"):
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.settimeout(0.05)
            sock.connect((probe_target, 80))
            _add(sock.getsockname()[0])
        except OSError:
            pass
        finally:
            sock.close()

    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            _add(str(info[4][0]))
    except OSError:
        pass
    return found


def _build_network_info(service: WebConsoleService, host_header: str | None = None) -> dict[str, Any]:
    port = int(service.config.port or 8765)
    if host_header and ":" in host_header:
        raw_port = host_header.rsplit(":", 1)[-1].strip()
        if raw_port.isdigit():
            parsed_port = int(raw_port)
            if 1 <= parsed_port <= 65535:
                port = parsed_port
    ips = _detect_lan_ipv4_addresses()
    urls = [f"http://{ip}:{port}" for ip in ips]
    return {
        "hostname": socket.gethostname() or "LocalAlbum-PC",
        "port": port,
        "bindHost": service.config.host,
        "lanIps": ips,
        "urls": urls,
    }


def register_console_routes(router: ServiceRouter, service: WebConsoleService) -> None:
    """Register minimal console `/`, `/static/*`, and `/api/console/*` routes (ZERO gallery routes)."""

    def handle_index(_: ServiceRequest) -> ServiceResponse:
        data, mime = service.read_static_file("index.html")
        return ServiceResponse.bytes_response(
            data,
            content_type=mime,
            headers={"cache-control": "no-cache, must-revalidate"},
        )

    def handle_static(req: ServiceRequest) -> ServiceResponse:
        filename = req.path_params.get("filename", "")
        data, mime = service.read_static_file(filename)
        return ServiceResponse.bytes_response(
            data,
            content_type=mime,
            headers={"cache-control": "no-cache, must-revalidate"},
        )

    def handle_get_libraries(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.list_libraries())

    def handle_post_library(req: ServiceRequest) -> ServiceResponse:
        payload = req.json()
        if not isinstance(payload, Mapping):
            raise BadRequestError("JSON body must be an object")
        raw_path = str(payload.get("path") or "")
        alias = str(payload.get("alias") or "")
        return ServiceResponse.json_response(service.add_library(raw_path, alias=alias))

    def handle_delete_library_query(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(
            service.remove_library(
                library_id=req.query_first("id"),
                path=req.query_first("path"),
            )
        )

    def handle_delete_library_param(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(
            service.remove_library(library_id=req.path_params.get("library_id"))
        )

    def handle_get_ignore(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.get_ignore_rules())

    def handle_put_ignore(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.update_ignore_rules(req.json()))

    def handle_reset_ignore(req: ServiceRequest) -> ServiceResponse:
        body = req.json() if req.body else {}
        prefer_synced = bool(body.get("preferSynced", True)) if isinstance(body, Mapping) else True
        return ServiceResponse.json_response(
            service.reset_ignore_rules_to_phone(prefer_synced=prefer_synced)
        )

    def handle_fs_roots(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.list_fs_roots())

    def handle_fs_dirs(req: ServiceRequest) -> ServiceResponse:
        raw_path = req.query_first("path")
        include_csv = (req.query_first("includeCsv") or "0").lower() in ("1", "true", "yes")
        show_hidden = (req.query_first("showHidden") or "0").lower() in ("1", "true", "yes")
        return ServiceResponse.json_response(
            service.list_fs_dirs(raw_path, include_csv=include_csv, show_hidden=show_hidden)
        )

    def handle_adb_status(req: ServiceRequest) -> ServiceResponse:
        raw_p = req.query_first("port")
        port_val = int(raw_p) if (raw_p and raw_p.isdigit()) else None
        return ServiceResponse.json_response(service.get_adb_status(port=port_val))

    def handle_adb_reverse(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.set_adb_reverse(req.json()))

    def handle_lan_stats_reset(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.reset_lan_stats())

    def handle_get_models(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.get_models())

    def handle_put_models(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.update_models(req.json()))

    def handle_get_model_packages(req: ServiceRequest) -> ServiceResponse:
        dir_param = req.query_first("dir")
        return ServiceResponse.json_response(service.list_model_packages(model_dir_override=dir_param))

    def handle_post_models_reload(req: ServiceRequest) -> ServiceResponse:
        body = req.json() if req.body else None
        return ServiceResponse.json_response(service.reload_models(body))

    def handle_get_scan_settings(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.get_scan_settings())

    def handle_put_scan_settings(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.update_scan_settings(req.json()))

    def handle_get_watch(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.get_watch())

    def handle_put_watch(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.update_watch(req.json()))

    def handle_post_scans(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.trigger_scan(req.json()))

    def handle_post_scans_stop(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.stop_scan())

    def handle_post_shutdown(req: ServiceRequest) -> ServiceResponse:
        body = req.json() if req.body else {}
        delay = 0.25
        force = False
        if isinstance(body, Mapping):
            if body.get("delaySeconds") is not None:
                delay = max(0.0, min(5.0, float(body["delaySeconds"])))
            force = bool(body.get("force", False))
        return ServiceResponse.json_response(
            service.request_shutdown(delay_seconds=delay, force=force),
            headers={"cache-control": "no-store"},
        )

    def handle_get_progress(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(
            service.get_progress(),
            headers={"cache-control": "no-store"},
        )

    def handle_get_events(_: ServiceRequest) -> ServiceResponse:
        payload = json.dumps(service.get_progress(), ensure_ascii=False)
        body = f"event: progress\ndata: {payload}\n\n".encode("utf-8")
        return ServiceResponse.bytes_response(
            body,
            content_type="text/event-stream; charset=utf-8",
            headers={"cache-control": "no-cache"},
        )

    def handle_get_network(req: ServiceRequest) -> ServiceResponse:
        host_header = req.headers.get("host") if req.headers else None
        return ServiceResponse.json_response(_build_network_info(service, host_header))

    router.add_route("GET", "/", handle_index)
    router.add_route("GET", "/static/{filename}", handle_static)
    router.add_route("GET", "/api/console/network", handle_get_network)
    router.add_route("GET", "/api/console/libraries", handle_get_libraries)
    router.add_route("POST", "/api/console/libraries", handle_post_library)
    router.add_route("DELETE", "/api/console/libraries", handle_delete_library_query)
    router.add_route("DELETE", "/api/console/libraries/{library_id}", handle_delete_library_param)
    router.add_route("GET", "/api/console/ignore-rules", handle_get_ignore)
    router.add_route("PUT", "/api/console/ignore-rules", handle_put_ignore)
    router.add_route("POST", "/api/console/ignore-rules/reset", handle_reset_ignore)
    router.add_route("GET", "/api/console/fs/roots", handle_fs_roots)
    router.add_route("GET", "/api/console/fs/dirs", handle_fs_dirs)
    router.add_route("GET", "/api/console/adb/status", handle_adb_status)
    router.add_route("POST", "/api/console/adb/reverse", handle_adb_reverse)
    router.add_route("POST", "/api/console/lan-stats/reset", handle_lan_stats_reset)
    router.add_route("GET", "/api/console/models", handle_get_models)
    router.add_route("PUT", "/api/console/models", handle_put_models)
    router.add_route("GET", "/api/console/model-packages", handle_get_model_packages)
    router.add_route("POST", "/api/console/models/reload", handle_post_models_reload)
    router.add_route("GET", "/api/console/scan-settings", handle_get_scan_settings)
    router.add_route("PUT", "/api/console/scan-settings", handle_put_scan_settings)
    router.add_route("GET", "/api/console/watch", handle_get_watch)
    router.add_route("PUT", "/api/console/watch", handle_put_watch)
    router.add_route("POST", "/api/console/scans", handle_post_scans)
    router.add_route("POST", "/api/console/scans/stop", handle_post_scans_stop)
    router.add_route("POST", "/api/console/shutdown", handle_post_shutdown)
    router.add_route("GET", "/api/console/progress", handle_get_progress)
    router.add_route("GET", "/api/console/events", handle_get_events)
    router.on_shutdown(service.shutdown)


def create_console_router(service: WebConsoleService | None = None) -> ServiceRouter:
    svc = service or WebConsoleService()
    router = ServiceRouter()
    register_console_routes(router, svc)
    return router


def create_combined_router(
    lan_service: LanUpgradeService | None = None,
    console_service: WebConsoleService | None = None,
) -> ServiceRouter:
    lan_svc = lan_service or LanUpgradeService()
    console_svc = console_service or WebConsoleService()
    lan_svc.set_ignore_rules_hooks(
        on_sync=console_svc.sync_ignore_rules_from_phone,
        on_get=console_svc.get_ignore_rules,
    )
    console_svc.set_lan_activity_hooks(
        provider=lan_svc.get_activity_snapshot,
        on_reset=lan_svc.reset_activity_stats,
    )
    console_svc.add_pre_shutdown_hook(lan_svc.mark_shutting_down)
    router = ServiceRouter()
    register_lan_routes(router, lan_svc)
    register_console_routes(router, console_svc)
    return router


def create_console_http_server(
    service: WebConsoleService | None = None,
    *,
    host: str | None = None,
    port: int | None = None,
) -> LanHttpServer:
    svc = service or WebConsoleService()
    return LanHttpServer(
        create_console_router(svc),
        host=host if host is not None else svc.config.host,
        port=port if port is not None else svc.config.port,
    )


def create_combined_http_server(
    lan_service: LanUpgradeService | None = None,
    console_service: WebConsoleService | None = None,
    *,
    host: str | None = None,
    port: int | None = None,
) -> LanHttpServer:
    lan_svc = lan_service or LanUpgradeService()
    console_svc = console_service or WebConsoleService()
    router = create_combined_router(lan_svc, console_svc)
    return LanHttpServer(
        router,
        host=host if host is not None else lan_svc.config.host,
        port=port if port is not None else lan_svc.config.port,
        reap_fn=lan_svc.reap_expired_uploads,
        reaper_interval_seconds=lan_svc.config.reaper_interval_seconds,
    )


def register_console_fastapi_routes(app: Any, service: WebConsoleService) -> None:
    """Register `/`, `/static/*`, and `/api/console/*` routes onto a FastAPI app."""
    from fastapi import HTTPException, Request, Response  # type: ignore[import-not-found]
    from fastapi.responses import StreamingResponse  # type: ignore[import-not-found]

    @app.get("/")
    async def console_index() -> Response:
        try:
            data, mime = service.read_static_file("index.html")
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        return Response(content=data, media_type=mime)

    @app.get("/static/{filename}")
    async def console_static(filename: str) -> Response:
        try:
            data, mime = service.read_static_file(filename)
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        return Response(content=data, media_type=mime)

    @app.get("/api/console/libraries")
    async def get_libraries() -> dict[str, Any]:
        return service.list_libraries()

    @app.post("/api/console/libraries")
    async def post_library(request: Request) -> dict[str, Any]:
        try:
            payload = await request.json()
            if not isinstance(payload, Mapping):
                raise BadRequestError("JSON body must be an object")
            return service.add_library(
                str(payload.get("path") or ""),
                alias=str(payload.get("alias") or ""),
            )
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.delete("/api/console/libraries")
    async def delete_library_query(
        id: str | None = None,
        path: str | None = None,
    ) -> dict[str, Any]:
        try:
            return service.remove_library(library_id=id, path=path)
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.delete("/api/console/libraries/{library_id}")
    async def delete_library_param(library_id: str) -> dict[str, Any]:
        try:
            return service.remove_library(library_id=library_id)
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.get("/api/console/ignore-rules")
    async def get_ignore_rules() -> dict[str, Any]:
        return service.get_ignore_rules()

    @app.put("/api/console/ignore-rules")
    async def put_ignore_rules(request: Request) -> dict[str, Any]:
        try:
            return service.update_ignore_rules(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/console/ignore-rules/reset")
    async def reset_ignore_rules(request: Request) -> dict[str, Any]:
        raw = await request.body()
        body = json.loads(raw.decode("utf-8")) if raw else {}
        prefer_synced = bool(body.get("preferSynced", True)) if isinstance(body, Mapping) else True
        return service.reset_ignore_rules_to_phone(prefer_synced=prefer_synced)

    @app.get("/api/console/fs/roots")
    async def get_fs_roots() -> dict[str, Any]:
        return service.list_fs_roots()

    @app.get("/api/console/fs/dirs")
    async def get_fs_dirs(
        path: str | None = None,
        includeCsv: bool = False,
        showHidden: bool = False,
    ) -> dict[str, Any]:
        try:
            return service.list_fs_dirs(path, include_csv=includeCsv, show_hidden=showHidden)
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.get("/api/console/adb/status")
    async def get_adb_status(port: int | None = None) -> dict[str, Any]:
        return service.get_adb_status(port=port)

    @app.post("/api/console/adb/reverse")
    async def post_adb_reverse(request: Request) -> dict[str, Any]:
        try:
            return service.set_adb_reverse(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/console/lan-stats/reset")
    async def post_lan_stats_reset() -> dict[str, Any]:
        return service.reset_lan_stats()

    @app.get("/api/console/models")
    async def get_models() -> dict[str, Any]:
        return service.get_models()

    @app.put("/api/console/models")
    async def put_models(request: Request) -> dict[str, Any]:
        try:
            return service.update_models(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.get("/api/console/model-packages")
    async def get_model_packages(dir: str | None = None) -> dict[str, Any]:
        return service.list_model_packages(model_dir_override=dir)

    @app.post("/api/console/models/reload")
    async def post_models_reload(request: Request) -> dict[str, Any]:
        try:
            raw = await request.body()
            payload = json.loads(raw.decode("utf-8")) if raw else None
            return service.reload_models(payload)
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.get("/api/console/scan-settings")
    async def get_scan_settings() -> dict[str, Any]:
        return service.get_scan_settings()

    @app.put("/api/console/scan-settings")
    async def put_scan_settings(request: Request) -> dict[str, Any]:
        try:
            return service.update_scan_settings(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.get("/api/console/watch")
    async def get_watch() -> dict[str, Any]:
        return service.get_watch()

    @app.put("/api/console/watch")
    async def put_watch(request: Request) -> dict[str, Any]:
        try:
            return service.update_watch(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/console/scans")
    async def post_scans(request: Request) -> dict[str, Any]:
        try:
            return service.trigger_scan(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/console/scans/stop")
    async def post_scans_stop() -> dict[str, Any]:
        return service.stop_scan()

    @app.post("/api/console/shutdown")
    async def post_shutdown(request: Request) -> dict[str, Any]:
        delay = 0.25
        force = False
        raw_body = await request.body()
        if raw_body:
            try:
                body = json.loads(raw_body.decode("utf-8"))
                if isinstance(body, Mapping):
                    if body.get("delaySeconds") is not None:
                        delay = max(0.0, min(5.0, float(body["delaySeconds"])))
                    force = bool(body.get("force", False))
            except Exception:
                pass
        return service.request_shutdown(delay_seconds=delay, force=force)

    @app.get("/api/console/network")
    async def get_network(request: Request) -> dict[str, Any]:
        return _build_network_info(service, request.headers.get("host"))

    @app.get("/api/console/progress")
    async def get_progress() -> dict[str, Any]:
        return service.get_progress()

    @app.get("/api/console/events")
    async def get_events(once: bool = True) -> StreamingResponse:
        async def _stream():
            payload = json.dumps(service.get_progress(), ensure_ascii=False)
            yield f"event: progress\ndata: {payload}\n\n".encode("utf-8")
            if once:
                return
            while True:
                await asyncio.sleep(1.0)
                payload = json.dumps(service.get_progress(), ensure_ascii=False)
                yield f"event: progress\ndata: {payload}\n\n".encode("utf-8")

        return StreamingResponse(
            _stream(),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache"},
        )


def create_console_fastapi_app(service: WebConsoleService | None = None) -> Any:
    try:
        from fastapi import FastAPI  # type: ignore[import-not-found]
    except ImportError as exc:
        raise RuntimeError(
            "fastapi is required for create_console_fastapi_app; use create_console_http_server or create_console_router instead"
        ) from exc

    svc = service or WebConsoleService()

    @asynccontextmanager
    async def _lifespan(_: Any):
        try:
            yield
        finally:
            svc.shutdown()

    app = FastAPI(title="LocalAlbum PC Companion Console", version="0.1.0", lifespan=_lifespan)
    register_console_fastapi_routes(app, svc)
    return app


def create_combined_fastapi_app(
    lan_service: LanUpgradeService | None = None,
    console_service: WebConsoleService | None = None,
) -> Any:
    try:
        from fastapi import FastAPI  # type: ignore[import-not-found]
    except ImportError as exc:
        raise RuntimeError(
            "fastapi is required for create_combined_fastapi_app; use create_combined_http_server or create_combined_router instead"
        ) from exc

    lan_svc = lan_service or LanUpgradeService()
    console_svc = console_service or WebConsoleService()
    lan_svc.set_ignore_rules_hooks(
        on_sync=console_svc.sync_ignore_rules_from_phone,
        on_get=console_svc.get_ignore_rules,
    )
    console_svc.set_lan_activity_hooks(
        provider=lan_svc.get_activity_snapshot,
        on_reset=lan_svc.reset_activity_stats,
    )
    console_svc.add_pre_shutdown_hook(lan_svc.mark_shutting_down)

    @asynccontextmanager
    async def _lifespan(_: Any):
        stop_flag = False

        async def _reap_loop() -> None:
            interval = max(0.05, float(lan_svc.config.reaper_interval_seconds))
            while not stop_flag:
                await asyncio.sleep(interval)
                try:
                    lan_svc.reap_expired_uploads()
                except Exception:
                    logger.exception("FastAPI upload session reaper error")

        reaper_task = asyncio.create_task(_reap_loop())
        try:
            yield
        finally:
            stop_flag = True
            reaper_task.cancel()
            try:
                await reaper_task
            except asyncio.CancelledError:
                pass
            lan_svc.shutdown()
            console_svc.shutdown()

    app = FastAPI(
        title="LocalAlbum PC Companion Server",
        version="0.1.0",
        lifespan=_lifespan,
    )
    register_lan_fastapi_routes(app, lan_svc)
    register_console_fastapi_routes(app, console_svc)
    return app
