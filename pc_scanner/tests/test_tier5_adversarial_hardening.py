"""Tier-5 adversarial regression tests for pc_scanner hardening (Gaps 3, 4, 5, 7)."""

from __future__ import annotations

import asyncio
import importlib.util
import io
import json
import logging
import socket
import stat
import sys
import types
import zipfile
from pathlib import Path
from typing import Any, Callable

import pytest

from localalbum_scanner.compactor import Compactor
from localalbum_scanner.lan_server import (
    LanHttpServer,
    LanServerConfig,
    LanUpgradeService,
    create_lan_router,
    register_lan_fastapi_routes,
)
from localalbum_scanner.logging_guard import PrivacyLogFilter, sanitize_text
from localalbum_scanner.protocol import (
    LIBRARY_JSON_REL,
    PATCHES_DIR_REL,
    LibraryMetadata,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport, TransportError
from localalbum_scanner.video_pipeline import VideoAnalysisResult


def _init_library_with_empty_snapshot(root: Path, library_id: str = "lib-t5-1") -> LocalFsTransport:
    root.mkdir(parents=True, exist_ok=True)
    transport = LocalFsTransport(root)
    transport.makedirs(".localalbum/snapshots")
    transport.makedirs(".localalbum/patches")
    transport.makedirs(".localalbum/deltas")
    transport.write_bytes_atomic(
        LIBRARY_JSON_REL,
        json.dumps(LibraryMetadata(libraryId=library_id, alias="T5-Lib").to_dict()).encode("utf-8"),
    )
    SnapshotWriter(transport).publish_atomic(SnapshotPayload(library_id=library_id))
    return transport


def _raw_http_exchange(host: str, port: int, raw_request: bytes) -> tuple[int, dict[str, str], bytes]:
    with socket.create_connection((host, port), timeout=5.0) as sock:
        sock.settimeout(5.0)
        sock.sendall(raw_request)
        chunks: list[bytes] = []
        while True:
            try:
                data = sock.recv(65536)
            except socket.timeout:
                break
            if not data:
                break
            chunks.append(data)
    raw_resp = b"".join(chunks)
    assert raw_resp, "Server dropped TCP connection with empty response"
    head, _, body = raw_resp.partition(b"\r\n\r\n")
    lines = head.decode("latin-1").split("\r\n")
    status_code = int(lines[0].split(" ", 2)[1])
    headers: dict[str, str] = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()
    return status_code, headers, body


# ===========================================================================
# Gap 3a: Compactor._read_uncompacted_patches zip-bomb / flood / symlink guards
# ===========================================================================


def test_t5_compactor_rejects_high_ratio_50mib_patch_zip_bomb(tmp_path: Path) -> None:
    transport = _init_library_with_empty_snapshot(tmp_path / "lib_bomb")
    bomb_buf = io.BytesIO()
    # 50 MiB of whitespace-padded NDJSON compresses to ~140 KiB (>350x ratio)
    padded_line = ('{"filePath":"ext://lib-t5-1/a.jpg"}' + (" " * 4096) + "\n").encode("utf-8")
    repeats = (50 * 1024 * 1024) // len(padded_line) + 1
    payload = padded_line * repeats
    with zipfile.ZipFile(bomb_buf, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("manifest.json", json.dumps({"createdAtMs": 2_000, "spaces": []}))
        zf.writestr("media.ndjson", payload)

    compressed_bytes = bomb_buf.getvalue()
    assert len(compressed_bytes) < 512 * 1024  # Highly compressed bomb
    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/mob_bomb.zip", compressed_bytes)

    with pytest.raises(TransportError, match="bomb|limit|exceeds"):
        Compactor(transport).load_and_compact()


def test_t5_compactor_rejects_multi_entry_under_1mib_each_zip_bomb(tmp_path: Path) -> None:
    transport = _init_library_with_empty_snapshot(tmp_path / "lib_multi_bomb")
    # Each shard is ~600 KiB (< 1 MiB individual threshold), 5 shards = ~3 MiB compressed to ~10 KiB
    shard_payload = (b" " * (600 * 1024))
    bomb_buf = io.BytesIO()
    with zipfile.ZipFile(bomb_buf, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("manifest.json", json.dumps({"createdAtMs": 2_000, "spaces": []}))
        for i in range(5):
            zf.writestr(f"media_{i:03d}.ndjson", shard_payload)

    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/mob_multi_bomb.zip", bomb_buf.getvalue())

    with pytest.raises(TransportError, match="bomb|exceeds"):
        Compactor(transport).load_and_compact()


def test_t5_compactor_rejects_entry_count_flood_and_symlink_patch(tmp_path: Path) -> None:
    transport_flood = _init_library_with_empty_snapshot(tmp_path / "lib_flood")
    flood_buf = io.BytesIO()
    with zipfile.ZipFile(flood_buf, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
        for i in range(600):
            zf.writestr(f"extra_{i:04d}.txt", b"x")
    transport_flood.write_bytes_atomic(f"{PATCHES_DIR_REL}/mob_flood.zip", flood_buf.getvalue())

    with pytest.raises(TransportError, match="entry count"):
        Compactor(transport_flood).load_and_compact()

    transport_sym = _init_library_with_empty_snapshot(tmp_path / "lib_sym")
    sym_buf = io.BytesIO()
    with zipfile.ZipFile(sym_buf, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
        info = zipfile.ZipInfo("media.ndjson")
        info.create_system = 3  # Unix
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        zf.writestr(info, "/etc/passwd")
    transport_sym.write_bytes_atomic(f"{PATCHES_DIR_REL}/mob_sym.zip", sym_buf.getvalue())

    with pytest.raises(TransportError, match="Unsafe zip entry"):
        Compactor(transport_sym).load_and_compact()


def test_t5_compactor_still_compacts_valid_patch_cleanly(tmp_path: Path) -> None:
    transport = _init_library_with_empty_snapshot(tmp_path / "lib_ok")
    patch_buf = io.BytesIO()
    row = {
        "filePath": "ext://lib-t5-1/DCIM/ok.jpg",
        "relativePath": "DCIM/ok.jpg",
        "fileName": "ok.jpg",
        "mediaType": "IMAGE",
        "fileSize": 123,
        "syncTier": "MOBILE_FALLBACK",
    }
    with zipfile.ZipFile(patch_buf, mode="w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("manifest.json", json.dumps({"createdAtMs": 2_000, "spaces": []}))
        zf.writestr("media.ndjson", json.dumps(row) + "\n")
    transport.write_bytes_atomic(f"{PATCHES_DIR_REL}/mob_ok.zip", patch_buf.getvalue())

    out = Compactor(transport).load_and_compact()
    assert len(out.payload.media) == 1
    assert out.payload.media[0]["fileName"] == "ok.jpg"


# ===========================================================================
# Gap 4: logging_guard.py secret redaction
# ===========================================================================


def test_t5_logging_guard_redacts_api_keys_tokens_secrets_and_bearer_headers() -> None:
    cases = [
        ('{"apiKey": "sk-proj-SECRET12345", "baseUrl": "https://api.example.com"}', "sk-proj-SECRET12345", "https://api.example.com"),
        ('api_key=sk-proj-SECRET12345&model=gpt-4o', "sk-proj-SECRET12345", "model=gpt-4o"),
        ('{"vlmApiKey": "sk-vlm-SECRET999", "model": "Qwen2.5-VL"}', "sk-vlm-SECRET999", "Qwen2.5-VL"),
        ('vlm_api_key="sk-vlm-888" status=ok', "sk-vlm-888", "status=ok"),
        ('authToken=tok-alpha-123 auth_token=tok-beta-456 count=7', "tok-alpha-123", "count=7"),
        ('{"secret": "my-hmac-secret", "token": "my-session-tok", "ok": true}', "my-hmac-secret", '"ok": true'),
        ('Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.SECRET.SIG status=200', "eyJhbGciOiJIUzI1NiJ9.SECRET.SIG", "status=200"),
        ('{"authorization": "Bearer sk-header-secret"}', "sk-header-secret", '"authorization"'),
    ]
    for raw, secret, expected_preserved in cases:
        redacted = sanitize_text(raw)
        assert secret not in redacted, f"Secret {secret!r} leaked in {redacted!r}"
        assert expected_preserved in redacted, f"Non-secret {expected_preserved!r} lost in {redacted!r}"

    # Verify PrivacyLogFilter across tuple args, dict args, and exc_text
    flt = PrivacyLogFilter()
    test_logger = logging.getLogger("test.t5.privacy")
    rec_tuple = test_logger.makeRecord(
        test_logger.name,
        logging.WARNING,
        __file__,
        1,
        "request failed apiKey=%s model=%s",
        ("sk-tuple-SECRET", "gpt-4o"),
        None,
    )
    assert flt.filter(rec_tuple) is True
    msg_tuple = rec_tuple.getMessage()
    assert "sk-tuple-SECRET" not in msg_tuple
    assert "model=gpt-4o" in msg_tuple

    rec_dict = test_logger.makeRecord(
        test_logger.name,
        logging.INFO,
        __file__,
        2,
        "cfg api=%(vlmApiKey)s auth=%(authToken)s token=%(token)s model=%(model)s",
        {"vlmApiKey": "sk-dict-1", "authToken": "tok-dict-2", "token": "tok-dict-3", "model": "Qwen"},
        None,
    )
    assert flt.filter(rec_dict) is True
    msg_dict = rec_dict.getMessage()
    for secret in ("sk-dict-1", "tok-dict-2", "tok-dict-3"):
        assert secret not in msg_dict
    assert "model=Qwen" in msg_dict

    rec_exc = test_logger.makeRecord(
        test_logger.name,
        logging.ERROR,
        __file__,
        3,
        "upstream http error status=401",
        (),
        None,
    )
    rec_exc.exc_text = "HTTPError: Authorization: Bearer sk-exc-SECRET-999"
    assert flt.filter(rec_exc) is True
    assert "sk-exc-SECRET-999" not in rec_exc.exc_text
    assert "status=401" in rec_exc.getMessage()


# ===========================================================================
# Gap 5: LanHttpServer Content-Length validation & body cap
# ===========================================================================


def test_t5_lan_http_server_rejects_malformed_negative_duplicate_and_oversize_content_length(
    tmp_path: Path,
) -> None:
    svc = LanUpgradeService(LanServerConfig(base_tmp=tmp_path))
    router = create_lan_router(svc)
    server = LanHttpServer(router, host="127.0.0.1", port=0).start()
    try:
        host, port = server.server_address

        # 1. Non-numeric Content-Length -> structured 400 Bad Request
        st1, _, body1 = _raw_http_exchange(
            host,
            port,
            b"POST /api/lan/v1/upgrade/image HTTP/1.1\r\n"
            b"Host: 127.0.0.1\r\n"
            b"Content-Length: notanumber\r\n"
            b"Connection: close\r\n\r\n",
        )
        assert st1 == 400
        assert "Invalid Content-Length" in json.loads(body1.decode("utf-8"))["detail"]

        # 2. Negative Content-Length -> structured 400 Bad Request
        st2, _, body2 = _raw_http_exchange(
            host,
            port,
            b"POST /api/lan/v1/upgrade/image HTTP/1.1\r\n"
            b"Host: 127.0.0.1\r\n"
            b"Content-Length: -5\r\n"
            b"Connection: close\r\n\r\n",
        )
        assert st2 == 400
        assert "Negative Content-Length" in json.loads(body2.decode("utf-8"))["detail"]

        # 3. Duplicate Content-Length -> structured 400 Bad Request
        st3, _, body3 = _raw_http_exchange(
            host,
            port,
            b"POST /api/lan/v1/upgrade/image HTTP/1.1\r\n"
            b"Host: 127.0.0.1\r\n"
            b"Content-Length: 10\r\n"
            b"Content-Length: 20\r\n"
            b"Connection: close\r\n\r\n",
        )
        assert st3 == 400
        assert "Duplicate Content-Length" in json.loads(body3.decode("utf-8"))["detail"]

        # 4. Oversize Content-Length -> structured 413 Payload Too Large before rfile.read
        st4, _, body4 = _raw_http_exchange(
            host,
            port,
            b"POST /api/lan/v1/upgrade/image HTTP/1.1\r\n"
            b"Host: 127.0.0.1\r\n"
            b"Content-Length: 999999999\r\n"
            b"Connection: close\r\n\r\n",
        )
        assert st4 == 413
        assert "exceeds max allowed bytes" in json.loads(body4.decode("utf-8"))["detail"]

        # 5. Server remains healthy after adversarial requests
        st5, _, body5 = _raw_http_exchange(
            host,
            port,
            b"GET /api/lan/v1/capabilities HTTP/1.1\r\n"
            b"Host: 127.0.0.1\r\n"
            b"Connection: close\r\n\r\n",
        )
        assert st5 == 200
        assert "protocolVersion" in json.loads(body5.decode("utf-8"))
    finally:
        server.stop()


# ===========================================================================
# Gap 7: register_lan_fastapi_routes form-urlencoded support
# ===========================================================================


def test_t5_lan_fastapi_video_process_parses_form_urlencoded(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    captured_media_keys: list[str | None] = []

    def fake_process_video(
        video_path: Path,
        ws_dir: Path,
        backends: Any,
        *,
        media_key: str | None = None,
        batch_config: Any = None,
    ) -> VideoAnalysisResult:
        captured_media_keys.append(media_key)
        return VideoAnalysisResult(
            cover_frame_bytes_grid=b"",
            cover_frame_bytes_preview=b"",
            faces=[],
            segment_embeddings=[],
            asr_text="",
            ocr_text="",
            vlm_summary="",
            timeline_markers=[],
            fts_text="",
        )

    svc = LanUpgradeService(
        LanServerConfig(base_tmp=tmp_path),
        process_video_fn=fake_process_video,
    )
    valid_mk = "a" * 64

    if importlib.util.find_spec("fastapi") is not None:
        from fastapi import FastAPI
        from fastapi.testclient import TestClient

        app = FastAPI()
        register_lan_fastapi_routes(app, svc)
        with TestClient(app) as client:
            up = client.post(
                "/api/lan/v1/upgrade/video/upload",
                params={"sessionId": "fa-sess-1", "chunkIndex": "0", "isLast": "true"},
                content=b"fake-mp4-bytes",
            )
            assert up.status_code == 200
            proc = client.post(
                "/api/lan/v1/upgrade/video/process",
                data={"sessionId": "fa-sess-1", "mediaKey": valid_mk},
            )
            assert proc.status_code == 200
            assert proc.json()["sessionId"] == "fa-sess-1"
            assert captured_media_keys[-1] == valid_mk
        return

    # Host has no fastapi package installed: harness-register the real route function directly
    routes: dict[tuple[str, str], Callable[..., Any]] = {}

    class _FakeHTTPException(Exception):
        def __init__(self, status_code: int, detail: str = "") -> None:
            super().__init__(detail)
            self.status_code = status_code
            self.detail = detail

    class _FakeRequest:
        def __init__(
            self,
            *,
            headers: dict[str, str] | None = None,
            query_params: dict[str, str] | None = None,
            raw_body: bytes = b"",
        ) -> None:
            self.headers = headers or {}
            self.query_params = query_params or {}
            self._raw_body = raw_body

        async def body(self) -> bytes:
            return self._raw_body

        async def form(self) -> dict[str, Any]:
            return {}

    class _FakeResponse:
        def __init__(self, content: Any = None, media_type: str = "", headers: dict[str, str] | None = None) -> None:
            self.content = content
            self.media_type = media_type
            self.headers = headers or {}

    class _FakeFastApiApp:
        def get(self, path: str) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
            def deco(fn: Callable[..., Any]) -> Callable[..., Any]:
                routes[("GET", path)] = fn
                return fn
            return deco

        def post(self, path: str) -> Callable[[Callable[..., Any]], Callable[..., Any]]:
            def deco(fn: Callable[..., Any]) -> Callable[..., Any]:
                routes[("POST", path)] = fn
                return fn
            return deco

    fake_fastapi = types.ModuleType("fastapi")
    fake_fastapi.HTTPException = _FakeHTTPException  # type: ignore[attr-defined]
    fake_fastapi.Request = _FakeRequest  # type: ignore[attr-defined]
    fake_fastapi.Response = _FakeResponse  # type: ignore[attr-defined]
    monkeypatch.setitem(sys.modules, "fastapi", fake_fastapi)

    fake_app = _FakeFastApiApp()
    register_lan_fastapi_routes(fake_app, svc)
    handler = routes[("POST", "/api/lan/v1/upgrade/video/process")]

    svc.upload_video_chunk("fa-sess-1", b"fake-mp4-bytes", chunk_index=0, is_last=True)
    req_ok = _FakeRequest(
        headers={"content-type": "application/x-www-form-urlencoded"},
        raw_body=f"sessionId=fa-sess-1&mediaKey={valid_mk}".encode("utf-8"),
    )
    resp_ok = asyncio.run(handler(req_ok))
    assert resp_ok["sessionId"] == "fa-sess-1"
    assert resp_ok["syncTier"] == "PC_HIGH"
    assert captured_media_keys == [valid_mk]

    # Blank sessionId in form-urlencoded payload must fail with 400
    req_bad = _FakeRequest(
        headers={"content-type": "application/x-www-form-urlencoded"},
        raw_body=b"sessionId=   &mediaKey=abc",
    )
    with pytest.raises(_FakeHTTPException) as exc_info:
        asyncio.run(handler(req_bad))
    assert exc_info.value.status_code == 400
