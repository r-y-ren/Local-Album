"""LocalAlbum PC companion scanner and portable library protocol core."""

from __future__ import annotations

import importlib
from typing import Any

from localalbum_scanner.logging_guard import (
    PrivacyLogFilter,
    install_privacy_log_filter,
    sanitize_text,
)
from localalbum_scanner.protocol import (
    DEFAULT_IGNORE_DIR_NAMES,
    DELTA_OP_TYPES,
    DELTAS_DIR_REL,
    EXT_SCHEME,
    HEAD_FINGERPRINT_WINDOW_BYTES,
    LIBRARY_JSON_REL,
    LOCALALBUM_DIR,
    MANIFEST_CURRENT_JSON_REL,
    MODELS_DIR_REL,
    PATCHES_DIR_REL,
    PROTOCOL_VERSION,
    SCAN_LEASE_JSON_REL,
    SNAPSHOTS_DIR_REL,
    STAGING_DIR_REL,
    SYNC_TIERS,
    THUMB_FACES_PX,
    THUMB_GRID_PX,
    THUMB_KINDS,
    THUMB_PREVIEW_PX,
    THUMBS_DIR_REL,
    DeltaOp,
    LibraryMetadata,
    ScanLease,
    SnapshotManifest,
    SnapshotShard,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    is_ignored_rel_path,
    normalize_rel_path,
    parse_delta_ndjson,
    parse_external_path,
    thumb_rel_path,
    to_external_path,
    validate_library_root_non_nested,
)
from localalbum_scanner.workspace import (
    DEFAULT_UPLOAD_SESSION_TTL_SECONDS,
    LOCALALBUM_SESSION_PREFIX,
    SessionWorkspace,
    UploadSession,
    UploadSessionTracker,
    sweep_orphaned_session_workspaces,
)

__version__ = "0.5.0"

_LAZY_EXPORTS: dict[str, tuple[str, str]] = {
    # transport
    "StorageTransport": ("localalbum_scanner.transport", "StorageTransport"),
    "LocalFsTransport": ("localalbum_scanner.transport", "LocalFsTransport"),
    "SmbTransport": ("localalbum_scanner.transport", "SmbTransport"),
    "TransportError": ("localalbum_scanner.transport", "TransportError"),
    "TransportReadOnlyError": ("localalbum_scanner.transport", "TransportReadOnlyError"),
    "TransportFileStat": ("localalbum_scanner.transport", "TransportFileStat"),
    "is_smb_uri": ("localalbum_scanner.transport", "is_smb_uri"),
    "parse_smb_uri": ("localalbum_scanner.transport", "parse_smb_uri"),
    "open_library_transport": ("localalbum_scanner.transport", "open_library_transport"),
    # lease
    "DEFAULT_LEASE_TTL_MS": ("localalbum_scanner.lease", "DEFAULT_LEASE_TTL_MS"),
    "DEFAULT_LEASE_HEARTBEAT_INTERVAL_MS": (
        "localalbum_scanner.lease",
        "DEFAULT_LEASE_HEARTBEAT_INTERVAL_MS",
    ),
    "LeaseConflictError": ("localalbum_scanner.lease", "LeaseConflictError"),
    "LeaseLostError": ("localalbum_scanner.lease", "LeaseLostError"),
    "LeaseManager": ("localalbum_scanner.lease", "LeaseManager"),
    # snapshot_writer
    "DEFAULT_MAX_SHARD_BYTES": ("localalbum_scanner.snapshot_writer", "DEFAULT_MAX_SHARD_BYTES"),
    "SNAPSHOT_TABLE_NAMES": ("localalbum_scanner.snapshot_writer", "SNAPSHOT_TABLE_NAMES"),
    "SnapshotPayload": ("localalbum_scanner.snapshot_writer", "SnapshotPayload"),
    "SnapshotWriter": ("localalbum_scanner.snapshot_writer", "SnapshotWriter"),
    # compactor
    "CompactionOutput": ("localalbum_scanner.compactor", "CompactionOutput"),
    "CompactionResult": ("localalbum_scanner.compactor", "CompactionResult"),
    "Compactor": ("localalbum_scanner.compactor", "Compactor"),
    # iou_inheritance
    "FaceBoxRecord": ("localalbum_scanner.iou_inheritance", "FaceBoxRecord"),
    "ClusterMeta": ("localalbum_scanner.iou_inheritance", "ClusterMeta"),
    "FaceDeltaOverrides": ("localalbum_scanner.iou_inheritance", "FaceDeltaOverrides"),
    "compute_iou": ("localalbum_scanner.iou_inheritance", "compute_iou"),
    "inherit_cluster_annotations": (
        "localalbum_scanner.iou_inheritance",
        "inherit_cluster_annotations",
    ),
    # pipeline
    "BatchConfig": ("localalbum_scanner.pipeline", "BatchConfig"),
    "SemanticVectorSpace": ("localalbum_scanner.pipeline", "SemanticVectorSpace"),
    "compute_space_id": ("localalbum_scanner.pipeline", "compute_space_id"),
    "PipelineBackends": ("localalbum_scanner.pipeline", "PipelineBackends"),
    "StagePromotionPlanner": ("localalbum_scanner.pipeline", "StagePromotionPlanner"),
    "ImagePipelineRunner": ("localalbum_scanner.pipeline", "ImagePipelineRunner"),
    "VlmCaptionClient": ("localalbum_scanner.pipeline", "VlmCaptionClient"),
    "TextCompanionConfig": ("localalbum_scanner.pipeline", "TextCompanionConfig"),
    "export_text_companion_package": (
        "localalbum_scanner.pipeline",
        "export_text_companion_package",
    ),
    # video_pipeline
    "VideoAnalysisResult": ("localalbum_scanner.video_pipeline", "VideoAnalysisResult"),
    "VideoSegmentEmbedding": ("localalbum_scanner.video_pipeline", "VideoSegmentEmbedding"),
    "TimelineMarker": ("localalbum_scanner.video_pipeline", "TimelineMarker"),
    "FeatureStoreEntry": ("localalbum_scanner.video_pipeline", "FeatureStoreEntry"),
    "process_video": ("localalbum_scanner.video_pipeline", "process_video"),
    # lan_server
    "LanServerConfig": ("localalbum_scanner.lan_server", "LanServerConfig"),
    "LanUpgradeService": ("localalbum_scanner.lan_server", "LanUpgradeService"),
    "LanHttpServer": ("localalbum_scanner.lan_server", "LanHttpServer"),
    "LocalTestClient": ("localalbum_scanner.lan_server", "LocalTestClient"),
    "ServiceRouter": ("localalbum_scanner.lan_server", "ServiceRouter"),
    "create_lan_router": ("localalbum_scanner.lan_server", "create_lan_router"),
    "create_lan_http_server": ("localalbum_scanner.lan_server", "create_lan_http_server"),
    "create_fastapi_app": ("localalbum_scanner.lan_server", "create_fastapi_app"),
    # web_app
    "WebConsoleConfig": ("localalbum_scanner.web_app", "WebConsoleConfig"),
    "WebConsoleService": ("localalbum_scanner.web_app", "WebConsoleService"),
    "create_console_router": ("localalbum_scanner.web_app", "create_console_router"),
    "create_combined_router": ("localalbum_scanner.web_app", "create_combined_router"),
    "create_console_http_server": ("localalbum_scanner.web_app", "create_console_http_server"),
    "create_combined_http_server": ("localalbum_scanner.web_app", "create_combined_http_server"),
    "create_console_fastapi_app": ("localalbum_scanner.web_app", "create_console_fastapi_app"),
    "create_combined_fastapi_app": ("localalbum_scanner.web_app", "create_combined_fastapi_app"),
    # tray
    "TrayConfig": ("localalbum_scanner.tray", "TrayConfig"),
    "WatchEvent": ("localalbum_scanner.tray", "WatchEvent"),
    "AutoWatchLoop": ("localalbum_scanner.tray", "AutoWatchLoop"),
    "SystemTrayController": ("localalbum_scanner.tray", "SystemTrayController"),
    # cli
    "main": ("localalbum_scanner.cli", "main"),
}

__all__ = [
    "__version__",
    # protocol constants
    "PROTOCOL_VERSION",
    "LOCALALBUM_DIR",
    "LIBRARY_JSON_REL",
    "SCAN_LEASE_JSON_REL",
    "MANIFEST_CURRENT_JSON_REL",
    "SNAPSHOTS_DIR_REL",
    "PATCHES_DIR_REL",
    "DELTAS_DIR_REL",
    "MODELS_DIR_REL",
    "THUMBS_DIR_REL",
    "STAGING_DIR_REL",
    "EXT_SCHEME",
    "HEAD_FINGERPRINT_WINDOW_BYTES",
    "THUMB_KINDS",
    "THUMB_GRID_PX",
    "THUMB_PREVIEW_PX",
    "THUMB_FACES_PX",
    "SYNC_TIERS",
    "DEFAULT_IGNORE_DIR_NAMES",
    "DELTA_OP_TYPES",
    # protocol functions
    "normalize_rel_path",
    "to_external_path",
    "parse_external_path",
    "compute_fingerprint_head",
    "compute_media_key",
    "compute_face_key",
    "thumb_rel_path",
    "validate_library_root_non_nested",
    "is_ignored_rel_path",
    "parse_delta_ndjson",
    # protocol models
    "LibraryMetadata",
    "ScanLease",
    "SnapshotShard",
    "SnapshotManifest",
    "DeltaOp",
    # workspace
    "LOCALALBUM_SESSION_PREFIX",
    "DEFAULT_UPLOAD_SESSION_TTL_SECONDS",
    "SessionWorkspace",
    "sweep_orphaned_session_workspaces",
    "UploadSession",
    "UploadSessionTracker",
    # logging_guard
    "PrivacyLogFilter",
    "sanitize_text",
    "install_privacy_log_filter",
    # M4 lazy exports
    *_LAZY_EXPORTS.keys(),
]


def __getattr__(name: str) -> Any:
    target = _LAZY_EXPORTS.get(name)
    if target is None:
        raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
    mod_name, attr_name = target
    mod = importlib.import_module(mod_name)
    val = getattr(mod, attr_name)
    globals()[name] = val
    return val


def __dir__() -> list[str]:
    return sorted(set(globals().keys()) | set(__all__))
