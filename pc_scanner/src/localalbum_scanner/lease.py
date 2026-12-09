"""Distributed single-writer scan lease manager for `.localalbum/locks/scan.lease.json`."""

from __future__ import annotations

import json
import logging
import time
from contextlib import contextmanager
from typing import Callable, Iterator

from localalbum_scanner.protocol import SCAN_LEASE_JSON_REL, ScanLease
from localalbum_scanner.transport import StorageTransport

logger = logging.getLogger(__name__)

DEFAULT_LEASE_TTL_MS = 60_000
DEFAULT_LEASE_HEARTBEAT_INTERVAL_MS = 15_000


class LeaseConflictError(RuntimeError):
    """Raised when another active writer currently holds a non-expired scan lease."""

    def __init__(self, existing_lease: ScanLease, message: str | None = None) -> None:
        self.existing_lease = existing_lease
        detail = message or (
            f"Active scan lease held by {existing_lease.ownerDeviceId!r} "
            f"(mode={existing_lease.mode!r}, expiresAtMs={existing_lease.leaseExpiresAtMs})"
        )
        super().__init__(detail)


class LeaseLostError(RuntimeError):
    """Raised when a held lease was stolen, deleted, or expired and reclaimed."""


class LeaseManager:
    """Manages `.localalbum/locks/scan.lease.json` acquire/heartbeat/release/expiry."""

    def __init__(
        self,
        transport: StorageTransport,
        *,
        ttl_ms: int = DEFAULT_LEASE_TTL_MS,
        now_ms_fn: Callable[[], int] | None = None,
    ) -> None:
        if isinstance(ttl_ms, bool) or not isinstance(ttl_ms, int) or ttl_ms <= 0:
            raise ValueError(f"ttl_ms must be a positive integer, got {ttl_ms!r}")
        self._transport = transport
        self._ttl_ms = ttl_ms
        self._now_ms_fn = now_ms_fn or (lambda: int(time.time() * 1000))
        self._active_lease: ScanLease | None = None
        self._owner_id: str | None = None

    @property
    def active_lease(self) -> ScanLease | None:
        return self._active_lease

    def _now_ms(self) -> int:
        return int(self._now_ms_fn())

    def read_current(self) -> ScanLease | None:
        if not self._transport.exists(SCAN_LEASE_JSON_REL):
            return None
        try:
            raw = self._transport.read_bytes(SCAN_LEASE_JSON_REL)
        except FileNotFoundError:
            return None
        if not raw.strip():
            return None
        try:
            return ScanLease.from_json(raw.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError, KeyError, TypeError, ValueError):
            logger.warning("Ignoring malformed scan lease file; treating as reclaimable")
            return None

    def is_expired(self, lease: ScanLease, now_ms: int | None = None) -> bool:
        current_ms = self._now_ms() if now_ms is None else int(now_ms)
        return current_ms > lease.leaseExpiresAtMs

    def acquire(
        self,
        mode: str,
        owner_id: str,
        owner_name: str,
        *,
        total_count: int = 0,
        current_stage: str | None = None,
    ) -> ScanLease:
        now_ms = self._now_ms()
        existing = self.read_current()
        if (
            existing is not None
            and existing.ownerDeviceId != owner_id
            and not self.is_expired(existing, now_ms)
        ):
            raise LeaseConflictError(existing)

        lease = ScanLease(
            ownerDeviceId=owner_id,
            ownerName=owner_name,
            mode=mode,
            progress=0.0,
            heartbeatAtMs=now_ms,
            leaseExpiresAtMs=now_ms + self._ttl_ms,
            currentStage=current_stage,
            processedCount=0,
            totalCount=total_count,
        )
        self._transport.write_bytes_atomic(
            SCAN_LEASE_JSON_REL,
            lease.to_json().encode("utf-8"),
        )
        self._active_lease = lease
        self._owner_id = owner_id
        return lease

    def heartbeat(
        self,
        *,
        progress: float | None = None,
        current_stage: str | None = None,
        processed_count: int | None = None,
        total_count: int | None = None,
    ) -> ScanLease:
        if self._active_lease is None or self._owner_id is None:
            raise LeaseLostError("No active lease is currently held by this LeaseManager")

        current = self.read_current()
        if current is None or current.ownerDeviceId != self._owner_id:
            self._active_lease = None
            self._owner_id = None
            raise LeaseLostError("Scan lease was deleted or reclaimed by another writer")

        now_ms = self._now_ms()
        next_progress = (
            max(0.0, min(1.0, float(progress)))
            if progress is not None
            else current.progress
        )
        updated = ScanLease(
            ownerDeviceId=current.ownerDeviceId,
            ownerName=current.ownerName,
            mode=current.mode,
            progress=next_progress,
            heartbeatAtMs=now_ms,
            leaseExpiresAtMs=now_ms + self._ttl_ms,
            currentStage=current_stage if current_stage is not None else current.currentStage,
            processedCount=processed_count if processed_count is not None else current.processedCount,
            totalCount=total_count if total_count is not None else current.totalCount,
        )
        self._transport.write_bytes_atomic(
            SCAN_LEASE_JSON_REL,
            updated.to_json().encode("utf-8"),
        )
        self._active_lease = updated
        return updated

    def release(self) -> bool:
        owner_id = self._owner_id
        self._active_lease = None
        self._owner_id = None
        if owner_id is None:
            return False
        current = self.read_current()
        if current is None or current.ownerDeviceId != owner_id:
            return False
        return self._transport.delete_file(SCAN_LEASE_JSON_REL)

    @contextmanager
    def lease_session(
        self,
        mode: str,
        owner_id: str,
        owner_name: str,
        *,
        total_count: int = 0,
        current_stage: str | None = None,
    ) -> Iterator[ScanLease]:
        lease = self.acquire(
            mode=mode,
            owner_id=owner_id,
            owner_name=owner_name,
            total_count=total_count,
            current_stage=current_stage,
        )
        try:
            yield lease
        finally:
            self.release()
