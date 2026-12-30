"""Unauthenticated stateless LAN HTTP upgrade server, stdlib HTTP/test-client fallback, and FastAPI app."""

from __future__ import annotations

import asyncio
import email.parser
import email.policy
import functools
import http.server
import io
import json
import logging
import os
import re
import socket
import socketserver
import threading
import time
import urllib.parse
import uuid
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

from localalbum_scanner.logging_guard import sanitize_text
from localalbum_scanner.pipeline import (
    CODEC_FLOAT32_LE,
    CORE_STAGE_IDS,
    EMBEDDING_FORMAT_VERSION,
    STAGE_FACE,
    STAGE_OCR,
    STAGE_QUALITY,
    STAGE_SCENE,
    STAGE_SEMANTIC,
    BatchConfig,
    PipelineBackends,
    build_media_fts_text,
    get_semantic_space,
)
from localalbum_scanner.protocol import PROTOCOL_VERSION, _HEX_RE
from localalbum_scanner.rate_tracker import SlidingRateTracker, format_rate_value
from localalbum_scanner.video_pipeline import VideoAnalysisResult, process_video
from localalbum_scanner.workspace import (
    DEFAULT_UPLOAD_SESSION_TTL_SECONDS,
    SessionWorkspace,
    UploadSessionTracker,
    _validate_session_id,
)

logger = logging.getLogger(__name__)

DEFAULT_LAN_HOST = "0.0.0.0"
DEFAULT_LAN_PORT = 8765
DEFAULT_REAPER_INTERVAL_SECONDS = 30.0
DEFAULT_MAX_REQUEST_BODY_BYTES = 64 * 1024 * 1024  # 64 MiB (> max chunk + multipart overhead)
_SAFE_MEDIA_SUFFIX_RE = re.compile(r"^\.[a-z0-9]{1,8}$")


class BadRequestError(ValueError):
    """Maps to HTTP 400 Bad Request."""


class InvalidSessionIdError(BadRequestError):
    """Maps to HTTP 400 when session_id fails path-safety validation."""


class ResourceNotFoundError(KeyError):
    """Maps to HTTP 404 Not Found."""


class SessionNotFoundError(ResourceNotFoundError):
    """Maps to HTTP 404 when an upload session is unknown or expired."""


class ServiceUnavailableError(RuntimeError):
    """Maps to HTTP 503 when the service is shutting down."""


def _safe_suffix(filename: str | None, default: str = ".bin") -> str:
    if not filename:
        return default
    ext = Path(filename).suffix.lower()
    if _SAFE_MEDIA_SUFFIX_RE.fullmatch(ext):
        return ext
    return default


def _is_valid_media_key(media_key: str | None) -> bool:
    if not isinstance(media_key, str):
        return False
    norm = media_key.strip().lower()
    return len(norm) == 64 and bool(_HEX_RE.fullmatch(norm))


def _parse_bool_flag(raw: Any, default: bool = False) -> bool:
    if raw is None:
        return default
    if isinstance(raw, bool):
        return raw
    s = str(raw).strip().lower()
    if s in ("1", "true", "yes", "on"):
        return True
    if s in ("0", "false", "no", "off", ""):
        return False
    return default


def _parse_stages_field(raw: Any) -> set[str] | None:
    if raw is None:
        return None
    if isinstance(raw, (list, tuple, set)):
        items = [str(x).strip() for x in raw if str(x).strip()]
        return set(items) if items else None
    text = str(raw).strip()
    if not text:
        return None
    if text.startswith("["):
        try:
            decoded = json.loads(text)
            if isinstance(decoded, list):
                items = [str(x).strip() for x in decoded if str(x).strip()]
                return set(items) if items else None
        except json.JSONDecodeError as exc:
            raise BadRequestError(f"Invalid stages JSON: {exc}") from exc
    items = [seg.strip() for seg in text.split(",") if seg.strip()]
    return set(items) if items else None


# ---------------------------------------------------------------------------
# Pure-Stdlib Multipart Parser/Encoder, Router, LocalTestClient & HTTP Server
# ---------------------------------------------------------------------------


def _extract_multipart_boundary(content_type: str) -> bytes:
    for part in content_type.split(";"):
        part = part.strip()
        if part.lower().startswith("boundary="):
            val = part.split("=", 1)[1].strip()
            if len(val) >= 2 and val.startswith('"') and val.endswith('"'):
                val = val[1:-1]
            if not val:
                break
            return val.encode("latin-1")
    raise BadRequestError("Missing multipart boundary in Content-Type")


def parse_multipart_form_data(
    content_type: str,
    body: bytes,
) -> tuple[dict[str, str], dict[str, tuple[str, bytes, str]]]:
    """Parse RFC 7578 multipart/form-data bytes without `cgi`, preserving exact binary payloads."""
    boundary = _extract_multipart_boundary(content_type)
    delimiter = b"--" + boundary
    if delimiter not in body:
        raise BadRequestError("Malformed multipart body: boundary not found")

    fields: dict[str, str] = {}
    files: dict[str, tuple[str, bytes, str]] = {}

    segments = body.split(delimiter)
    for seg in segments[1:]:
        if seg.startswith(b"--"):
            break
        if seg.startswith(b"\r\n"):
            seg = seg[2:]
        elif seg.startswith(b"\n"):
            seg = seg[1:]
        if seg.endswith(b"\r\n"):
            seg = seg[:-2]
        elif seg.endswith(b"\n"):
            seg = seg[:-1]

        sep_idx = seg.find(b"\r\n\r\n")
        sep_len = 4
        if sep_idx == -1:
            sep_idx = seg.find(b"\n\n")
            sep_len = 2
        if sep_idx == -1:
            continue

        header_bytes = seg[:sep_idx]
        payload = seg[sep_idx + sep_len :]
        msg = email.parser.BytesParser(policy=email.policy.default).parsebytes(
            header_bytes + b"\r\n\r\n"
        )
        disp = msg.get("Content-Disposition")
        if disp is None:
            continue
        name = msg.get_param("name", header="Content-Disposition")
        if not name:
            continue
        filename = msg.get_param("filename", header="Content-Disposition")
        part_ct = msg.get_content_type() or "application/octet-stream"
        if filename is not None:
            files[str(name)] = (str(filename), payload, str(part_ct))
        else:
            fields[str(name)] = payload.decode("utf-8", errors="replace")

    return fields, files


def encode_multipart_form_data(
    fields: Mapping[str, Any] | None = None,
    files: Mapping[str, Any] | None = None,
) -> tuple[str, bytes]:
    """Encode fields & files into `multipart/form-data` (Content-Type, body_bytes)."""
    boundary = f"----LocalAlbumBoundary{uuid.uuid4().hex}"
    buf = io.BytesIO()
    if fields:
        for key, val in fields.items():
            if val is None:
                continue
            buf.write(f"--{boundary}\r\n".encode("ascii"))
            buf.write(
                f'Content-Disposition: form-data; name="{key}"\r\n\r\n'.encode("utf-8")
            )
            buf.write(str(val).encode("utf-8"))
            buf.write(b"\r\n")

    if files:
        for field_name, spec in files.items():
            if isinstance(spec, (bytes, bytearray, memoryview)):
                filename = f"{field_name}.bin"
                data = bytes(spec)
                ctype = "application/octet-stream"
            elif isinstance(spec, tuple):
                if len(spec) == 2:
                    filename, raw_data = spec
                    ctype = "application/octet-stream"
                elif len(spec) >= 3:
                    filename, raw_data, ctype = spec[0], spec[1], spec[2]
                else:
                    raise ValueError(f"Invalid file tuple for {field_name!r}")
                data = raw_data.read() if hasattr(raw_data, "read") else bytes(raw_data)
            elif hasattr(spec, "read"):
                filename = Path(getattr(spec, "name", f"{field_name}.bin")).name
                data = spec.read()
                ctype = "application/octet-stream"
            else:
                raise ValueError(f"Unsupported file spec for {field_name!r}")

            buf.write(f"--{boundary}\r\n".encode("ascii"))
            buf.write(
                f'Content-Disposition: form-data; name="{field_name}"; filename="{filename}"\r\n'.encode(
                    "utf-8"
                )
            )
            buf.write(f"Content-Type: {ctype}\r\n\r\n".encode("utf-8"))
            buf.write(data)
            buf.write(b"\r\n")

    buf.write(f"--{boundary}--\r\n".encode("ascii"))
    return f"multipart/form-data; boundary={boundary}", buf.getvalue()


@dataclass
class ServiceRequest:
    method: str
    path: str
    path_params: dict[str, str]
    query_params: dict[str, list[str]]
    headers: dict[str, str]
    body: bytes

    def header(self, name: str, default: str = "") -> str:
        lower = name.lower()
        for k, v in self.headers.items():
            if k.lower() == lower:
                return v
        return default

    def query_first(self, name: str, default: str | None = None) -> str | None:
        vals = self.query_params.get(name)
        return vals[0] if vals else default

    def json(self) -> Any:
        if not self.body:
            return {}
        try:
            return json.loads(self.body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise BadRequestError(f"Invalid JSON body: {exc}") from exc

    def multipart(self) -> tuple[dict[str, str], dict[str, tuple[str, bytes, str]]]:
        ct = self.header("content-type")
        if "multipart/form-data" not in ct.lower():
            raise BadRequestError("Expected multipart/form-data request")
        return parse_multipart_form_data(ct, self.body)


@dataclass
class ServiceResponse:
    status_code: int
    body: bytes
    headers: dict[str, str] = field(default_factory=dict)

    @property
    def content(self) -> bytes:
        return self.body

    @property
    def text(self) -> str:
        return self.body.decode("utf-8", errors="replace")

    def json(self) -> Any:
        return json.loads(self.body.decode("utf-8"))

    def raise_for_status(self) -> None:
        if self.status_code >= 400:
            raise RuntimeError(f"HTTP {self.status_code}: {self.text}")

    @classmethod
    def json_response(
        cls,
        payload: Any,
        status_code: int = 200,
        headers: Mapping[str, str] | None = None,
    ) -> ServiceResponse:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        merged = {"content-type": "application/json; charset=utf-8"}
        if headers:
            merged.update({str(k).lower(): str(v) for k, v in headers.items()})
        return cls(
            status_code=status_code,
            body=raw,
            headers=merged,
        )

    @classmethod
    def bytes_response(
        cls,
        data: bytes,
        *,
        content_type: str,
        status_code: int = 200,
        headers: Mapping[str, str] | None = None,
    ) -> ServiceResponse:
        merged = {"content-type": content_type}
        if headers:
            merged.update({str(k).lower(): str(v) for k, v in headers.items()})
        return cls(status_code=status_code, body=bytes(data), headers=merged)


def _compile_route_pattern(pattern: str) -> re.Pattern[str]:
    if not pattern.startswith("/"):
        raise ValueError(f"Route pattern must start with '/': {pattern!r}")
    parts: list[str] = ["^"]
    idx = 0
    for match in re.finditer(r"\{([A-Za-z_][A-Za-z0-9_]*)\}", pattern):
        parts.append(re.escape(pattern[idx : match.start()]))
        param = match.group(1)
        parts.append(f"(?P<{param}>[^/]+)")
        idx = match.end()
    parts.append(re.escape(pattern[idx:]))
    parts.append("$")
    return re.compile("".join(parts))


class ServiceRouter:
    """Lightweight framework-agnostic HTTP router for stdlib server & in-process testing."""

    def __init__(self) -> None:
        self._routes: list[tuple[str, str, re.Pattern[str], Callable[[ServiceRequest], ServiceResponse]]] = []
        self._startup_hooks: list[Callable[[], None]] = []
        self._shutdown_hooks: list[Callable[[], None]] = []

    def add_route(
        self,
        method: str,
        pattern: str,
        handler: Callable[[ServiceRequest], ServiceResponse],
    ) -> None:
        compiled = _compile_route_pattern(pattern)
        self._routes.append((method.upper(), pattern, compiled, handler))

    def on_startup(self, hook: Callable[[], None]) -> None:
        self._startup_hooks.append(hook)

    def on_shutdown(self, hook: Callable[[], None]) -> None:
        self._shutdown_hooks.append(hook)

    def startup(self) -> None:
        for hook in self._startup_hooks:
            hook()

    def shutdown(self) -> None:
        for hook in self._shutdown_hooks:
            hook()

    @property
    def route_patterns(self) -> list[tuple[str, str]]:
        return [(method, pattern) for method, pattern, _, _ in self._routes]

    def handle(
        self,
        method: str,
        path: str,
        *,
        query_params: dict[str, list[str]] | None = None,
        headers: dict[str, str] | None = None,
        body: bytes = b"",
    ) -> ServiceResponse:
        norm_method = method.upper()
        matched_other_method = False
        for route_method, _, regex, handler in self._routes:
            m = regex.fullmatch(path)
            if m is None:
                continue
            if route_method != norm_method:
                matched_other_method = True
                continue
            path_params = {k: urllib.parse.unquote(v) for k, v in m.groupdict().items()}
            req = ServiceRequest(
                method=norm_method,
                path=path,
                path_params=path_params,
                query_params=query_params or {},
                headers=headers or {},
                body=body,
            )
            try:
                return handler(req)
            except ResourceNotFoundError as exc:
                return ServiceResponse.json_response(
                    {"detail": sanitize_text(str(exc))}, status_code=404
                )
            except ServiceUnavailableError as exc:
                return ServiceResponse.json_response(
                    {"detail": sanitize_text(str(exc))}, status_code=503
                )
            except BadRequestError as exc:
                return ServiceResponse.json_response(
                    {"detail": sanitize_text(str(exc))}, status_code=400
                )
            except ValueError as exc:
                return ServiceResponse.json_response(
                    {"detail": sanitize_text(str(exc))}, status_code=400
                )
            except Exception as exc:
                logger.exception("Unhandled error in route %s %s", norm_method, path)
                return ServiceResponse.json_response(
                    {"detail": sanitize_text(f"Internal error: {type(exc).__name__}")},
                    status_code=500,
                )

        if matched_other_method:
            return ServiceResponse.json_response({"detail": "Method Not Allowed"}, status_code=405)
        return ServiceResponse.json_response({"detail": "Not Found"}, status_code=404)


class LocalTestClient:
    """In-process HTTP test client matching `httpx`/`FastAPI TestClient` request & response APIs."""

    def __init__(self, app: ServiceRouter) -> None:
        if not isinstance(app, ServiceRouter):
            raise TypeError(
                f"LocalTestClient expects a ServiceRouter, got {type(app).__name__}"
            )
        self._app = app
        self._entered = False

    def __enter__(self) -> LocalTestClient:
        self._app.startup()
        self._entered = True
        return self

    def __exit__(self, exc_type: object, exc_val: object, exc_tb: object) -> None:
        if self._entered:
            self._app.shutdown()
            self._entered = False

    def request(
        self,
        method: str,
        url: str,
        *,
        params: Mapping[str, Any] | None = None,
        headers: Mapping[str, str] | None = None,
        data: Mapping[str, Any] | None = None,
        json_body: Any = None,
        files: Mapping[str, Any] | None = None,
        content: bytes | str | None = None,
        **kwargs: Any,
    ) -> ServiceResponse:
        if "json" in kwargs and json_body is None:
            json_body = kwargs.pop("json")
        if kwargs:
            raise TypeError(f"Unexpected keyword arguments: {sorted(kwargs.keys())}")

        parsed = urllib.parse.urlsplit(url)
        path = parsed.path or "/"
        query = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
        if params:
            for k, v in params.items():
                if v is None:
                    continue
                if isinstance(v, (list, tuple)):
                    query[str(k)] = [str(item) for item in v]
                else:
                    query[str(k)] = [str(v)]

        req_headers: dict[str, str] = {str(k).lower(): str(v) for k, v in (headers or {}).items()}
        body = b""

        if files is not None:
            ct, body = encode_multipart_form_data(fields=data, files=files)
            req_headers["content-type"] = ct
        elif json_body is not None:
            body = json.dumps(json_body, ensure_ascii=False).encode("utf-8")
            req_headers.setdefault("content-type", "application/json")
        elif data is not None:
            if isinstance(data, Mapping):
                body = urllib.parse.urlencode(
                    [(k, "" if v is None else str(v)) for k, v in data.items()]
                ).encode("utf-8")
                req_headers.setdefault("content-type", "application/x-www-form-urlencoded")
            elif isinstance(data, (bytes, bytearray, memoryview)):
                body = bytes(data)
            else:
                body = str(data).encode("utf-8")
        elif content is not None:
            body = content if isinstance(content, bytes) else str(content).encode("utf-8")

        return self._app.handle(
            method,
            path,
            query_params=query,
            headers=req_headers,
            body=body,
        )

    def get(self, url: str, **kwargs: Any) -> ServiceResponse:
        return self.request("GET", url, **kwargs)

    def post(self, url: str, **kwargs: Any) -> ServiceResponse:
        return self.request("POST", url, **kwargs)

    def put(self, url: str, **kwargs: Any) -> ServiceResponse:
        return self.request("PUT", url, **kwargs)

    def delete(self, url: str, **kwargs: Any) -> ServiceResponse:
        return self.request("DELETE", url, **kwargs)


class _ThreadingHttpServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = os.name != "nt"

    def __init__(self, server_address: Any, request_handler_class: Any) -> None:
        self._sockets_lock = threading.Lock()
        self._active_sockets: set[socket.socket] = set()
        super().__init__(server_address, request_handler_class)

    def server_bind(self) -> None:
        if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            try:
                self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            except OSError:
                pass
        super().server_bind()

    def process_request_thread(self, request: Any, client_address: Any) -> None:
        with self._sockets_lock:
            self._active_sockets.add(request)
        try:
            super().process_request_thread(request, client_address)
        finally:
            with self._sockets_lock:
                self._active_sockets.discard(request)

    def close_active_connections(self) -> None:
        with self._sockets_lock:
            sockets = list(self._active_sockets)
            self._active_sockets.clear()
        for sock in sockets:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass


class LanHttpServer:
    """Stdlib threaded HTTP server hosting a `ServiceRouter` + optional periodic TTL reaper."""

    def __init__(
        self,
        router: ServiceRouter,
        *,
        host: str = DEFAULT_LAN_HOST,
        port: int = DEFAULT_LAN_PORT,
        reap_fn: Callable[[], Any] | None = None,
        reaper_interval_seconds: float = DEFAULT_REAPER_INTERVAL_SECONDS,
        max_request_body_bytes: int = DEFAULT_MAX_REQUEST_BODY_BYTES,
    ) -> None:
        self._router = router
        self._reap_fn = reap_fn
        self._reaper_interval = max(0.05, float(reaper_interval_seconds))
        self._max_request_body_bytes = max(1, int(max_request_body_bytes))
        self._stop_event = threading.Event()
        self._stopped_lock = threading.Lock()
        self._stopped = False
        self._server = _ThreadingHttpServer((host, port), self._make_handler())
        self._serve_thread: threading.Thread | None = None
        self._reap_thread: threading.Thread | None = None

    @property
    def server_address(self) -> tuple[str, int]:
        addr = self._server.server_address
        return str(addr[0]), int(addr[1])

    @property
    def port(self) -> int:
        return self.server_address[1]

    @property
    def base_url(self) -> str:
        host, port = self.server_address
        connect_host = "127.0.0.1" if host in ("0.0.0.0", "") else host
        return f"http://{connect_host}:{port}"

    def _make_handler(self) -> type[http.server.BaseHTTPRequestHandler]:
        router = self._router
        max_body_bytes = self._max_request_body_bytes

        class _Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            timeout = 60.0

            def log_message(self, format: str, *args: object) -> None:
                logger.info("http %s", format % args)

            def _write_service_response(self, resp: ServiceResponse) -> None:
                self.close_connection = True
                try:
                    self.send_response(resp.status_code)
                    sent_len = False
                    for k, v in resp.headers.items():
                        if k.lower() == "content-length":
                            sent_len = True
                        self.send_header(k, v)
                    if not sent_len:
                        self.send_header("Content-Length", str(len(resp.body)))
                    self.send_header("Connection", "close")
                    self.end_headers()
                    if resp.body:
                        self.wfile.write(resp.body)
                except (
                    BrokenPipeError,
                    ConnectionResetError,
                    ConnectionAbortedError,
                    TimeoutError,
                    OSError,
                ):
                    return

            def _dispatch(self, method: str) -> None:
                self.close_connection = True
                parsed = urllib.parse.urlsplit(self.path)
                query = urllib.parse.parse_qs(parsed.query, keep_blank_values=True)
                len_headers = self.headers.get_all("Content-Length") or []
                if len(len_headers) > 1:
                    self._write_service_response(
                        ServiceResponse.json_response(
                            {"detail": "Duplicate Content-Length header"},
                            status_code=400,
                        )
                    )
                    return
                if len(len_headers) == 1:
                    raw_len = len_headers[0].strip()
                    try:
                        content_length = int(raw_len)
                    except ValueError:
                        self._write_service_response(
                            ServiceResponse.json_response(
                                {"detail": "Invalid Content-Length header"},
                                status_code=400,
                            )
                        )
                        return
                    if content_length < 0:
                        self._write_service_response(
                            ServiceResponse.json_response(
                                {"detail": "Negative Content-Length header"},
                                status_code=400,
                            )
                        )
                        return
                    if content_length > max_body_bytes:
                        self._write_service_response(
                            ServiceResponse.json_response(
                                {
                                    "detail": f"Request body exceeds max allowed bytes ({max_body_bytes})"
                                },
                                status_code=413,
                            )
                        )
                        return
                else:
                    content_length = 0
                try:
                    body = self.rfile.read(content_length) if content_length > 0 else b""
                except (
                    BrokenPipeError,
                    ConnectionResetError,
                    ConnectionAbortedError,
                    TimeoutError,
                    OSError,
                ):
                    self.close_connection = True
                    return
                headers = {k.lower(): v for k, v in self.headers.items()}
                resp = router.handle(
                    method,
                    parsed.path or "/",
                    query_params=query,
                    headers=headers,
                    body=body,
                )
                self._write_service_response(resp)

            def do_GET(self) -> None:
                self._dispatch("GET")

            def do_POST(self) -> None:
                self._dispatch("POST")

            def do_PUT(self) -> None:
                self._dispatch("PUT")

            def do_DELETE(self) -> None:
                self._dispatch("DELETE")

        return _Handler

    def _reaper_loop(self) -> None:
        while not self._stop_event.wait(self._reaper_interval):
            if self._reap_fn is not None:
                try:
                    self._reap_fn()
                except Exception:
                    logger.exception("Upload session TTL reaper sweep failed")

    def start(self) -> LanHttpServer:
        self._router.startup()
        self._stop_event.clear()
        self._serve_thread = threading.Thread(
            target=self._server.serve_forever,
            name="localalbum-http-server",
            daemon=True,
        )
        self._serve_thread.start()
        if self._reap_fn is not None:
            self._reap_thread = threading.Thread(
                target=self._reaper_loop,
                name="localalbum-upload-reaper",
                daemon=True,
            )
            self._reap_thread.start()
        return self

    def stop(self) -> None:
        with self._stopped_lock:
            if self._stopped:
                return
            self._stopped = True
        self._stop_event.set()
        try:
            self._server.shutdown()
        except Exception:
            pass
        try:
            self._server.server_close()
        except Exception:
            pass
        self._server.close_active_connections()
        if self._serve_thread is not None:
            self._serve_thread.join(timeout=5.0)
            self._serve_thread = None
        if self._reap_thread is not None:
            self._reap_thread.join(timeout=5.0)
            self._reap_thread = None
        self._router.shutdown()

    def __enter__(self) -> LanHttpServer:
        return self.start()

    def __exit__(self, exc_type: object, exc_val: object, exc_tb: object) -> None:
        self.stop()


# ---------------------------------------------------------------------------
# LAN Upgrade Service
# ---------------------------------------------------------------------------


@dataclass
class LanServerConfig:
    host: str = DEFAULT_LAN_HOST
    port: int = DEFAULT_LAN_PORT
    upload_ttl_seconds: float = DEFAULT_UPLOAD_SESSION_TTL_SECONDS
    reaper_interval_seconds: float = DEFAULT_REAPER_INTERVAL_SECONDS
    base_tmp: Path | None = None
    device_name: str = "LocalAlbum-PC"
    device: str = "cpu"


@dataclass
class _UploadSessionMeta:
    safe_ext: str = ".mp4"
    uses_offset: bool = False
    total_bytes: int = 0
    chunk_indices: set[int] = field(default_factory=set)
    write_lock: threading.Lock = field(default_factory=threading.Lock)


class LanUpgradeService:
    """Stateless LAN HTTP upgrade service backed by `SessionWorkspace` & `UploadSessionTracker`."""

    def __init__(
        self,
        config: LanServerConfig | None = None,
        *,
        backends: PipelineBackends | None = None,
        batch_config: BatchConfig | None = None,
        tracker: UploadSessionTracker | None = None,
        text_packages: Mapping[str, bytes | Path] | None = None,
        now_ms_fn: Callable[[], int] | None = None,
        process_video_fn: Callable[..., VideoAnalysisResult] | None = None,
        on_ignore_rules_sync: Callable[[Mapping[str, Any]], dict[str, Any]] | None = None,
        on_ignore_rules_get: Callable[[], dict[str, Any]] | None = None,
    ) -> None:
        self.config = config or LanServerConfig()
        self.backends = backends or PipelineBackends()
        self.batch_config = batch_config or BatchConfig.for_device(self.config.device)
        self.tracker = tracker or UploadSessionTracker(
            base_tmp=self.config.base_tmp,
            default_ttl_seconds=self.config.upload_ttl_seconds,
            now_ms_fn=now_ms_fn,
        )
        self._now_ms_fn = now_ms_fn or (lambda: int(time.time() * 1000))
        self._process_video_fn = process_video_fn or process_video
        self._on_ignore_rules_sync = on_ignore_rules_sync
        self._on_ignore_rules_get = on_ignore_rules_get
        self._synced_ignore_rules: dict[str, Any] = {}
        self._lock = threading.RLock()
        self._text_packages: dict[str, bytes | Path] = {}
        if text_packages:
            for space_id, pkg in text_packages.items():
                self.register_text_package(space_id, pkg)
        self._upload_meta: dict[str, _UploadSessionMeta] = {}
        self._shutting_down = threading.Event()
        self._activity: dict[str, Any] = self._new_activity_state()

    def mark_shutting_down(self) -> None:
        self._shutting_down.set()

    @property
    def shutting_down(self) -> bool:
        return self._shutting_down.is_set()

    @staticmethod
    def _new_activity_state() -> dict[str, Any]:
        return {
            "activeRequests": 0,
            "currentTaskType": None,
            "lastTaskType": None,
            "currentStage": None,
            "jobStatus": "idle",
            "jobPhase": "",
            "phaseLabel": "",
            "deviceName": "",
            "clientTotal": 0,
            "clientCompleted": 0,
            "clientFailed": 0,
            "clientImagesTotal": 0,
            "clientImagesCompleted": 0,
            "clientVideosTotal": 0,
            "clientVideosCompleted": 0,
            "companionBytesRead": 0,
            "companionBytesTotal": 0,
            "imagesCompleted": 0,
            "imagesFailed": 0,
            "videosCompleted": 0,
            "videosFailed": 0,
            "facesDetected": 0,
            "ocrExtracted": 0,
            "textCompanionDownloads": 0,
            "totalDurationMs": 0.0,
            "imgDurationMs": 0.0,
            "vidDurationMs": 0.0,
            "lastItemMs": 0.0,
            "sessionStartedAtMs": 0,
            "lastActivityAtMs": 0,
            "completedAtMs": 0,
            "stageTimings": {},
            "recentEvents": [],
            "_imgRate": SlidingRateTracker(),
            "_vidRate": SlidingRateTracker(),
        }

    def set_ignore_rules_hooks(
        self,
        *,
        on_sync: Callable[[Mapping[str, Any]], dict[str, Any]] | None = None,
        on_get: Callable[[], dict[str, Any]] | None = None,
    ) -> None:
        with self._lock:
            self._on_ignore_rules_sync = on_sync
            self._on_ignore_rules_get = on_get

    def sync_ignore_rules(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        if not isinstance(payload, Mapping):
            raise BadRequestError("Ignore rules payload must be a JSON object")
        with self._lock:
            hook = self._on_ignore_rules_sync
        if hook is not None:
            result = hook(payload)
            with self._lock:
                self._append_activity_event_unlocked("sync", "已同步手机端忽略规则")
            return result
        with self._lock:
            self._synced_ignore_rules = {
                "ignoreDirNames": [str(x).strip() for x in (payload.get("ignoreDirNames") or []) if str(x).strip()],
                "ignorePatterns": [str(x).strip() for x in (payload.get("ignorePatterns") or []) if str(x).strip()],
                "respectNomedia": bool(payload.get("respectNomedia", True)),
                "source": "phone_sync",
                "deviceName": str(payload.get("deviceName") or "Android").strip() or "Android",
                "syncedAtMs": int(self._now_ms_fn()),
            }
            return dict(self._synced_ignore_rules)

    def get_synced_ignore_rules(self) -> dict[str, Any]:
        with self._lock:
            hook = self._on_ignore_rules_get
            cached = dict(self._synced_ignore_rules)
        if hook is not None:
            return hook()
        return cached

    def _append_activity_event_unlocked(self, stage: str, text: str) -> None:
        events = self._activity["recentEvents"]
        events.append({"atMs": int(self._now_ms_fn()), "stage": stage, "text": sanitize_text(text)})
        if len(events) > 16:
            del events[:-16]

    def _record_stage_timing_unlocked(self, stage: str, elapsed_ms: float) -> None:
        timings = self._activity["stageTimings"]
        entry = timings.setdefault(stage, {"count": 0, "totalMs": 0.0})
        entry["count"] += 1
        entry["totalMs"] += max(0.0, float(elapsed_ms))

    def update_client_status(self, payload: Mapping[str, Any]) -> dict[str, Any]:
        """Receive lightweight privacy-safe progress counters from phone client (ZERO filenames)."""
        if not isinstance(payload, Mapping):
            raise BadRequestError("Client status payload must be a JSON object")
        now_ms = int(self._now_ms_fn())
        with self._lock:
            st = self._activity
            phase = str(payload.get("phase") or "").strip().lower()
            status_in = str(payload.get("status") or "").strip().lower()
            if payload.get("deviceName"):
                st["deviceName"] = sanitize_text(str(payload["deviceName"]).strip())[:64]

            if phase == "start":
                if st["sessionStartedAtMs"] == 0 or st["jobStatus"] in ("completed", "failed", "idle"):
                    # Reset per-job client counters cleanly while preserving server cumulative timings if mid-run
                    st["sessionStartedAtMs"] = now_ms
                    st["completedAtMs"] = 0
                    st["lastTaskType"] = None
                    st["imagesCompleted"] = 0
                    st["imagesFailed"] = 0
                    st["videosCompleted"] = 0
                    st["videosFailed"] = 0
                    st["facesDetected"] = 0
                    st["ocrExtracted"] = 0
                    st["totalDurationMs"] = 0.0
                    st["imgDurationMs"] = 0.0
                    st["vidDurationMs"] = 0.0
                    st["stageTimings"] = {}
                    st["companionBytesRead"] = 0
                    st["companionBytesTotal"] = 0
                    st["_imgRate"] = SlidingRateTracker()
                    st["_vidRate"] = SlidingRateTracker()
                st["jobStatus"] = "running"
                st["jobPhase"] = "start"
                st["phaseLabel"] = sanitize_text(str(payload.get("phaseLabel") or "正在准备手机远程 AI 升级…"))
                self._append_activity_event_unlocked("sync", st["phaseLabel"])

            prev_cli_img = int(st["clientImagesCompleted"])
            prev_cli_vid = int(st["clientVideosCompleted"])
            for src_key, dst_key in (
                ("clientTotal", "clientTotal"),
                ("clientCompleted", "clientCompleted"),
                ("clientFailed", "clientFailed"),
                ("clientImagesTotal", "clientImagesTotal"),
                ("clientImagesCompleted", "clientImagesCompleted"),
                ("clientVideosTotal", "clientVideosTotal"),
                ("clientVideosCompleted", "clientVideosCompleted"),
                ("companionBytesRead", "companionBytesRead"),
                ("companionBytesTotal", "companionBytesTotal"),
            ):
                if src_key in payload and payload[src_key] is not None:
                    st[dst_key] = max(0, int(payload[src_key]))

            if phase in ("sync_companion", "upgrading", "image", "video"):
                st["jobStatus"] = "running"
                st["jobPhase"] = phase
                if phase == "sync_companion":
                    st["currentStage"] = "companion"
                elif phase == "image":
                    st["lastTaskType"] = "image"
                    st["_imgRate"].ensure_started(now_ms, 0)
                elif phase == "video":
                    st["lastTaskType"] = "video"
                    st["_vidRate"].ensure_started(now_ms, 0)
                if payload.get("phaseLabel"):
                    st["phaseLabel"] = sanitize_text(str(payload["phaseLabel"]))
            elif phase == "completed" or status_in == "completed":
                st["jobStatus"] = "completed"
                st["jobPhase"] = "completed"
                st["completedAtMs"] = now_ms
                st["currentStage"] = None
                st["currentTaskType"] = None
                st["phaseLabel"] = sanitize_text(str(payload.get("phaseLabel") or "手机远程 AI 升级已完成"))
                self._append_activity_event_unlocked("done", st["phaseLabel"])
            elif phase in ("failed", "cancelled") or status_in in ("failed", "cancelled"):
                st["jobStatus"] = "failed" if (phase == "failed" or status_in == "failed") else "idle"
                st["jobPhase"] = phase or status_in
                st["completedAtMs"] = now_ms
                st["currentStage"] = None
                st["currentTaskType"] = None
                st["phaseLabel"] = sanitize_text(str(payload.get("phaseLabel") or "手机远程 AI 升级已中断"))
                self._append_activity_event_unlocked("error", st["phaseLabel"])

            if int(st["clientImagesCompleted"]) > prev_cli_img:
                st["_imgRate"].ensure_started(now_ms, 0)
                st["_imgRate"].record(
                    now_ms,
                    max(int(st["imagesCompleted"]), int(st["clientImagesCompleted"])) + int(st["imagesFailed"]),
                )
            if int(st["clientVideosCompleted"]) > prev_cli_vid:
                st["_vidRate"].ensure_started(now_ms, 0)
                st["_vidRate"].record(
                    now_ms,
                    max(int(st["videosCompleted"]), int(st["clientVideosCompleted"])) + int(st["videosFailed"]),
                )

            st["lastActivityAtMs"] = now_ms
        return self.get_activity_snapshot()

    def _build_activity_stages_unlocked(self) -> list[dict[str, Any]]:
        st = self._activity
        timings = st["stageTimings"]
        img_done = max(int(st["imagesCompleted"]), int(st["clientImagesCompleted"]))
        img_total = max(int(st["clientImagesTotal"]), img_done)
        vid_done = max(int(st["videosCompleted"]), int(st["clientVideosCompleted"]))
        vid_total = max(int(st["clientVideosTotal"]), vid_done)
        cur_stage = st["currentStage"]
        job_running = bool(st["activeRequests"] > 0 or st["jobStatus"] == "running")
        job_done = st["jobStatus"] == "completed"

        active_cfgs = self.backends.active_stage_configs()
        stages_out: list[dict[str, Any]] = []

        # 1) Text companion package sync
        comp_bytes = int(st["companionBytesRead"])
        comp_total = int(st["companionBytesTotal"])
        comp_dl_cnt = int(st["textCompanionDownloads"])
        if st["jobPhase"] == "sync_companion" and job_running:
            comp_status = "active"
        elif comp_dl_cnt > 0 or (comp_total > 0 and comp_bytes >= comp_total) or img_done > 0 or vid_done > 0 or job_done:
            comp_status = "done"
        else:
            comp_status = "pending"
        comp_label_done = round(comp_bytes / (1024 * 1024), 1) if comp_total > 0 else (1 if comp_dl_cnt > 0 else 0)
        comp_label_tot = round(comp_total / (1024 * 1024), 1) if comp_total > 0 else (1 if comp_dl_cnt > 0 else 0)
        stages_out.append(
            {
                "id": "companion",
                "label": "文本伴侣包同步",
                "status": comp_status,
                "completed": comp_label_done,
                "total": comp_label_tot,
                "durationMs": 0.0,
                "modelName": "text_package.zip" if self.backends.semantic is not None else "",
            }
        )

        # 2) Image AI stages
        for sid, label, backend in (
            ("core:semantic", "语义向量", self.backends.semantic),
            ("core:scene", "场景 / 多标签", self.backends.scene),
            ("core:face", "人脸检测", self.backends.face),
            ("core:ocr", "文字识别 OCR", self.backends.ocr),
        ):
            cfg = active_cfgs.get(sid)
            model_name = str(getattr(cfg, "model_id", None) or getattr(cfg, "provider_id", None) or "") if cfg else ""
            if backend is None:
                stages_out.append(
                    {
                        "id": sid,
                        "label": label,
                        "status": "skipped",
                        "completed": 0,
                        "total": 0,
                        "durationMs": 0.0,
                        "modelName": "",
                    }
                )
                continue
            t_info = timings.get(sid) or {}
            cnt = int(t_info.get("count", 0))
            tot_ms = round(float(t_info.get("totalMs", 0.0)), 1)
            if cur_stage == sid and job_running:
                s_status = "active"
            elif (job_done or (img_total > 0 and cnt >= img_total)) and cnt > 0:
                s_status = "done"
            elif cnt > 0 and job_running:
                s_status = "active"
            elif cnt > 0:
                s_status = "done"
            else:
                s_status = "pending"
            stages_out.append(
                {
                    "id": sid,
                    "label": label,
                    "status": s_status,
                    "completed": cnt,
                    "total": max(img_total, cnt),
                    "durationMs": tot_ms,
                    "modelName": model_name,
                }
            )

        # 3) Video deep analysis stage
        v_info = timings.get("video") or {}
        v_cnt = max(int(v_info.get("count", 0)), vid_done)
        v_ms = round(float(v_info.get("totalMs", 0.0)), 1)
        if st["clientVideosTotal"] > 0 and vid_total == 0:
            v_status = "skipped"
        elif cur_stage == "video" and job_running:
            v_status = "active"
        elif v_cnt > 0 and (job_done or not job_running or (vid_total > 0 and v_cnt >= vid_total)):
            v_status = "done"
        elif st["jobStatus"] == "completed" and v_cnt == 0 and vid_total == 0:
            v_status = "skipped"
        else:
            v_status = "pending"
        stages_out.append(
            {
                "id": "video",
                "label": "视频深度分析",
                "status": v_status,
                "completed": v_cnt,
                "total": max(vid_total, v_cnt),
                "durationMs": v_ms,
                "modelName": "关键帧 + SenseVoice ASR" if self.backends.asr is not None else "关键帧视觉分析",
            }
        )
        return stages_out

    def get_activity_snapshot(self) -> dict[str, Any]:
        with self._lock:
            st = self._activity
            server_done = int(st["imagesCompleted"]) + int(st["videosCompleted"])
            client_done = int(st["clientCompleted"])
            done_items = max(server_done, client_done)
            total_items = max(int(st["clientTotal"]), done_items)
            total_ms = float(st["totalDurationMs"])
            avg_item_ms = (total_ms / server_done) if server_done > 0 else 0.0
            started = int(st["sessionStartedAtMs"])
            last_at = int(st["lastActivityAtMs"])
            completed_at = int(st["completedAtMs"])
            now_ms = int(self._now_ms_fn())
            active_now = int(st["activeRequests"]) > 0 or st["jobStatus"] == "running"
            ref_ms = completed_at if (not active_now and completed_at > 0) else (now_ms if active_now else last_at)
            span_ms = max(0, ref_ms - started) if started > 0 else 0

            img_done = max(int(st["imagesCompleted"]), int(st["clientImagesCompleted"]))
            img_total = max(int(st["clientImagesTotal"]), img_done)
            img_fail = int(st["imagesFailed"])
            vid_done = max(int(st["videosCompleted"]), int(st["clientVideosCompleted"]))
            vid_total = max(int(st["clientVideosTotal"]), vid_done)
            vid_fail = int(st["videosFailed"])
            total_fail = max(int(st["clientFailed"]), img_fail + vid_fail)

            img_rem = max(0, int(st["clientImagesTotal"]) - img_done - img_fail) if int(st["clientImagesTotal"]) > 0 else 0
            vid_rem = max(0, int(st["clientVideosTotal"]) - vid_done - vid_fail) if int(st["clientVideosTotal"]) > 0 else 0
            has_split_totals = int(st["clientImagesTotal"]) > 0 or int(st["clientVideosTotal"]) > 0
            generic_rem = (
                max(0, int(st["clientTotal"]) - done_items - total_fail)
                if (not has_split_totals and int(st["clientTotal"]) > 0)
                else 0
            )

            img_rate = st["_imgRate"].rate(ref_ms, running=active_now)
            if img_rate <= 0.0 and int(st["imagesCompleted"]) > 0 and float(st["imgDurationMs"]) > 0.0:
                img_rate = 1000.0 / (float(st["imgDurationMs"]) / float(int(st["imagesCompleted"])))

            vid_rate = st["_vidRate"].rate(ref_ms, running=active_now)
            if vid_rate <= 0.0 and int(st["videosCompleted"]) > 0 and float(st["vidDurationMs"]) > 0.0:
                vid_rate = 1000.0 / (float(st["vidDurationMs"]) / float(int(st["videosCompleted"])))

            rate = 0.0
            eta_seconds: float | None = None
            rate_unit = ""
            eta_scope = ""

            if st["jobPhase"] == "sync_companion" and done_items == 0:
                rate = 0.0
                eta_seconds = None
            elif (
                st["currentTaskType"] == "video"
                or st["currentStage"] == "video"
                or st["jobPhase"] == "video"
                or (st.get("lastTaskType") == "video" and st["jobStatus"] == "running")
            ):
                rate_unit = "video"
                rate = vid_rate if vid_done > 0 else 0.0
                if active_now and rate > 0.0:
                    rem = vid_rem if int(st["clientVideosTotal"]) > 0 else generic_rem
                    if rem > 0:
                        eta_seconds = round(rem / rate, 1)
                        eta_scope = "scan"
            elif img_done > 0:
                rate_unit = "image"
                rate = img_rate
                if active_now and rate > 0.0:
                    if int(st["clientImagesTotal"]) > 0:
                        eta_img = (img_rem / rate) if img_rem > 0 else 0.0
                        if vid_rem > 0 and vid_rate > 0.0:
                            eta_seconds = round(eta_img + (vid_rem / vid_rate), 1)
                            eta_scope = "scan"
                        elif vid_rem > 0:
                            if img_rem > 0:
                                eta_seconds = round(eta_img, 1)
                                eta_scope = "stage"
                        elif img_rem > 0:
                            eta_seconds = round(eta_img, 1)
                            eta_scope = "scan"
                    elif generic_rem > 0:
                        eta_seconds = round(generic_rem / rate, 1)
                        eta_scope = "scan"
            elif vid_done > 0:
                rate_unit = "video"
                rate = vid_rate
                if active_now and rate > 0.0:
                    rem = vid_rem if int(st["clientVideosTotal"]) > 0 else generic_rem
                    if rem > 0:
                        eta_seconds = round(rem / rate, 1)
                        eta_scope = "scan"

            if st["jobPhase"] == "sync_companion" and active_now and int(st["companionBytesTotal"]) > 0 and done_items == 0:
                comp_frac = min(1.0, float(st["companionBytesRead"]) / float(st["companionBytesTotal"]))
                progress = round(0.05 + 0.15 * comp_frac, 4)
            elif total_items > 0:
                progress = min(1.0, max(0.0, float(done_items) / float(total_items)))
            elif active_now:
                progress = 0.25
            elif server_done > 0 or st["jobStatus"] == "completed":
                progress = 1.0
            else:
                progress = 0.0

            if active_now:
                status_str = "running"
            elif st["jobStatus"] == "failed":
                status_str = "failed"
            elif st["jobStatus"] == "completed" or (server_done > 0 and st["jobStatus"] == "idle"):
                status_str = "completed"
            else:
                status_str = "idle"

            stage_summary = {
                k: {
                    "count": int(v["count"]),
                    "totalMs": round(float(v["totalMs"]), 1),
                    "avgMs": round(float(v["totalMs"]) / max(1, int(v["count"])), 1),
                }
                for k, v in st["stageTimings"].items()
            }
            img_done = max(int(st["imagesCompleted"]), int(st["clientImagesCompleted"]))
            img_total = max(int(st["clientImagesTotal"]), img_done)
            vid_done = max(int(st["videosCompleted"]), int(st["clientVideosCompleted"]))
            vid_total = max(int(st["clientVideosTotal"]), vid_done)

            phase_label = st["phaseLabel"]
            if not phase_label:
                if active_now and st["currentStage"]:
                    phase_label = f"正在识别手机媒体 · {st['currentStage']} ({done_items}/{total_items or '?'})"
                elif done_items > 0:
                    phase_label = f"已识别手机媒体 {done_items} 项（图 {img_done} · 视 {vid_done}）"
                else:
                    phase_label = "等待手机发起局域网 / USB / 私网升级"

            return {
                "activeRequests": int(st["activeRequests"]),
                "active": active_now,
                "status": status_str,
                "jobPhase": st["jobPhase"],
                "phaseLabel": phase_label,
                "deviceName": st["deviceName"],
                "progress": progress,
                "processedCount": done_items,
                "totalCount": total_items,
                "clientTotal": int(st["clientTotal"]),
                "clientCompleted": int(st["clientCompleted"]),
                "clientFailed": int(st["clientFailed"]),
                "imageTotal": img_total,
                "imageProcessed": img_done,
                "videoTotal": vid_total,
                "videoProcessed": vid_done,
                "companionBytesRead": int(st["companionBytesRead"]),
                "companionBytesTotal": int(st["companionBytesTotal"]),
                "currentTaskType": st["currentTaskType"],
                "currentStage": st["currentStage"],
                "imagesCompleted": int(st["imagesCompleted"]),
                "imagesFailed": int(st["imagesFailed"]),
                "videosCompleted": int(st["videosCompleted"]),
                "videosFailed": int(st["videosFailed"]),
                "facesDetected": int(st["facesDetected"]),
                "ocrExtracted": int(st["ocrExtracted"]),
                "textCompanionDownloads": int(st["textCompanionDownloads"]),
                "totalDurationMs": round(total_ms, 1),
                "elapsedMs": span_ms,
                "avgItemMs": round(avg_item_ms, 1),
                "lastItemMs": round(float(st["lastItemMs"]), 1),
                "itemsPerSecond": format_rate_value(rate),
                "etaSeconds": eta_seconds,
                "rateUnit": rate_unit,
                "etaScope": eta_scope,
                "sessionStartedAtMs": started,
                "lastActivityAtMs": last_at,
                "completedAtMs": completed_at,
                "activeUploadSessions": len(self._upload_meta),
                "stages": self._build_activity_stages_unlocked(),
                "stageTimings": stage_summary,
                "recentEvents": list(st["recentEvents"]),
            }

    def reset_activity_stats(self) -> dict[str, Any]:
        with self._lock:
            active_now = int(self._activity["activeRequests"])
            cur_type = self._activity["currentTaskType"]
            cur_stage = self._activity["currentStage"]
            self._activity = self._new_activity_state()
            self._activity["activeRequests"] = active_now
            self._activity["currentTaskType"] = cur_type
            self._activity["currentStage"] = cur_stage
        return self.get_activity_snapshot()

    def swap_backends(
        self,
        backends: PipelineBackends,
        text_packages: Mapping[str, bytes | Path] | None = None,
        *,
        device: str | None = None,
    ) -> None:
        """Atomically hot-swap active offline inference backends and companion ZIPs."""
        with self._lock:
            self.backends = backends
            self._text_packages.clear()
            if text_packages:
                for space_id, pkg in text_packages.items():
                    self.register_text_package(space_id, pkg)
            if device is not None:
                self.batch_config = BatchConfig.for_device(device)

    def set_batch_config(self, batch_config: BatchConfig) -> None:
        """Apply a console-chosen batch size without reloading model sessions."""
        if not isinstance(batch_config, BatchConfig):
            raise TypeError("batch_config must be a BatchConfig")
        with self._lock:
            self.batch_config = batch_config

    def register_text_package(self, space_id: str, package: bytes | Path | str) -> None:
        if not isinstance(space_id, str) or not space_id.strip():
            raise BadRequestError("space_id must be non-empty")
        if "/" in space_id or "\\" in space_id or ".." in space_id:
            raise BadRequestError(f"Invalid space_id: {space_id!r}")
        with self._lock:
            if isinstance(package, (bytes, bytearray, memoryview)):
                self._text_packages[space_id] = bytes(package)
            else:
                self._text_packages[space_id] = Path(package)

    def get_text_package_bytes(self, space_id: str) -> bytes:
        if not isinstance(space_id, str) or not space_id.strip():
            raise BadRequestError("space_id must be non-empty")
        if "/" in space_id or "\\" in space_id or ".." in space_id:
            raise BadRequestError(f"Invalid space_id: {space_id!r}")
        with self._lock:
            entry = self._text_packages.get(space_id)
        if entry is None:
            raise ResourceNotFoundError(f"No text companion package for space {space_id!r}")
        if isinstance(entry, bytes):
            return entry
        if not entry.is_file():
            raise ResourceNotFoundError(f"Text companion package file missing for {space_id!r}")
        return entry.read_bytes()

    def get_capabilities(self) -> dict[str, Any]:
        with self._lock:
            registered_spaces = sorted(self._text_packages.keys())

        slots: dict[str, Any] = {}
        active_space_id: str | None = None
        spaces_list: list[dict[str, Any]] = []

        if self.backends.semantic is not None:
            space = get_semantic_space(self.backends.semantic)
            active_space_id = space.space_id
            pkg_avail = space.space_id in registered_spaces
            space_entry = space.to_dict()
            space_entry["textPackageAvailable"] = pkg_avail
            if pkg_avail:
                space_entry["textPackageUrl"] = (
                    f"/api/lan/v1/models/{space.space_id}/text_package.zip"
                )
            spaces_list.append(space_entry)
            slots[STAGE_SEMANTIC] = {
                "available": True,
                "providerId": space.provider_id,
                "modelId": space.model_id,
                "modelVersion": space.model_version,
                "spaceId": space.space_id,
                "dimension": space.dimension,
                "codecId": space.codec_id,
                "formatVersion": space.format_version,
                "textPackageAvailable": pkg_avail,
            }
        else:
            slots[STAGE_SEMANTIC] = {"available": False}

        for sp_id in registered_spaces:
            if sp_id == active_space_id:
                continue
            spaces_list.append(
                {
                    "spaceId": sp_id,
                    "textPackageAvailable": True,
                    "textPackageUrl": f"/api/lan/v1/models/{sp_id}/text_package.zip",
                }
            )

        for stage_id, backend in (
            (STAGE_SCENE, self.backends.scene),
            (STAGE_FACE, self.backends.face),
            (STAGE_OCR, self.backends.ocr),
            (STAGE_QUALITY, self.backends.quality),
        ):
            if backend is not None:
                slots[stage_id] = {
                    "available": True,
                    "providerId": str(backend.provider_id),
                    "modelId": str(backend.model_id),
                    "modelVersion": int(backend.model_version),
                }
            else:
                slots[stage_id] = {"available": False}

        available_space_ids = list(
            dict.fromkeys(
                ([active_space_id] if active_space_id else []) + registered_spaces
            )
        )
        text_package_available = (
            (active_space_id in registered_spaces)
            if active_space_id is not None
            else bool(registered_spaces)
        )

        return {
            "protocolVersion": PROTOCOL_VERSION,
            "serverVersion": "0.1.0",
            "deviceName": self.config.device_name,
            "statelessFaceClustering": True,
            "activeSpaceId": active_space_id,
            "spaceId": active_space_id,
            "availableSpaceIds": available_space_ids,
            "textPackageAvailable": text_package_available,
            "vlmAvailable": self.backends.vlm is not None,
            "asrAvailable": self.backends.asr is not None,
            "slots": slots,
            "spaces": spaces_list,
        }

    def upgrade_image(
        self,
        image_bytes: bytes,
        *,
        filename: str | None = None,
        requested_stages: set[str] | None = None,
        media_key: str | None = None,
        run_vlm: bool = False,
    ) -> dict[str, Any]:
        if self._shutting_down.is_set():
            raise ServiceUnavailableError("PC companion service is shutting down")
        if not image_bytes:
            raise BadRequestError("Uploaded image payload is empty")

        stages = requested_stages if requested_stages is not None else set(CORE_STAGE_IDS)
        safe_ext = _safe_suffix(filename, default=".jpg")
        valid_mk = media_key.strip().lower() if _is_valid_media_key(media_key) else None

        t_req_start = time.perf_counter()
        with self._lock:
            now_ms = int(self._now_ms_fn())
            if self._activity["sessionStartedAtMs"] == 0:
                self._activity["sessionStartedAtMs"] = now_ms
            self._activity["_imgRate"].ensure_started(now_ms, 0)
            self._activity["activeRequests"] += 1
            self._activity["jobStatus"] = "running"
            self._activity["jobPhase"] = "upgrading"
            self._activity["currentTaskType"] = "image"
            self._activity["lastTaskType"] = "image"
            self._activity["currentStage"] = "prepare"
            self._activity["lastActivityAtMs"] = now_ms

        try:
            with SessionWorkspace(base_tmp=self.config.base_tmp) as ws:
                img_path = ws / f"image{safe_ext}"
                img_path.write_bytes(image_bytes)

                embeddings: list[dict[str, Any]] = []
                if STAGE_SEMANTIC in stages and self.backends.semantic is not None:
                    with self._lock:
                        self._activity["currentStage"] = STAGE_SEMANTIC
                    t0 = time.perf_counter()
                    space = get_semantic_space(self.backends.semantic)
                    sem_list = self.backends.semantic.embed_images([img_path])
                    with self._lock:
                        self._record_stage_timing_unlocked(STAGE_SEMANTIC, (time.perf_counter() - t0) * 1000.0)
                    if sem_list:
                        raw_sem = sem_list[0]
                        if hasattr(raw_sem, "to_dict"):
                            item_dict = raw_sem.to_dict()
                        else:
                            from localalbum_scanner.pipeline import SemanticResult

                            item_dict = SemanticResult(
                                vector=list(raw_sem),
                                space_id=space.space_id,
                                codec_id=space.codec_id,
                                format_version=space.format_version,
                                model_version=space.model_version,
                            ).to_dict()
                        item_dict.setdefault("spaceId", space.space_id)
                        if not item_dict.get("spaceId"):
                            item_dict["spaceId"] = space.space_id
                        item_dict["providerId"] = space.provider_id
                        item_dict["modelId"] = space.model_id
                        item_dict["modelVersion"] = space.model_version
                        item_dict["codecId"] = item_dict.get("codecId") or space.codec_id
                        item_dict["formatVersion"] = item_dict.get("formatVersion") or space.format_version
                        item_dict["syncTier"] = "PC_HIGH"
                        embeddings.append(item_dict)

                scene_type: str | None = None
                media_domain: str | None = None
                ai_labels: list[str] = []
                seen_labels: set[str] = set()

                def _add_label(lbl: str) -> None:
                    cleaned = lbl.strip()
                    if cleaned and cleaned not in seen_labels:
                        seen_labels.add(cleaned)
                        ai_labels.append(cleaned)

                if STAGE_SCENE in stages and self.backends.scene is not None:
                    with self._lock:
                        self._activity["currentStage"] = STAGE_SCENE
                    t0 = time.perf_counter()
                    scene_list = self.backends.scene.classify_scenes([img_path])
                    with self._lock:
                        self._record_stage_timing_unlocked(STAGE_SCENE, (time.perf_counter() - t0) * 1000.0)
                    if scene_list:
                        sr = scene_list[0]
                        scene_type = sr.scene_type
                        media_domain = sr.media_domain
                        for lbl in sr.labels:
                            _add_label(lbl)

                faces_out: list[dict[str, Any]] = []
                if STAGE_FACE in stages and self.backends.face is not None:
                    with self._lock:
                        self._activity["currentStage"] = STAGE_FACE
                    t0 = time.perf_counter()
                    face_batches = self.backends.face.detect_faces([img_path])
                    with self._lock:
                        self._record_stage_timing_unlocked(STAGE_FACE, (time.perf_counter() - t0) * 1000.0)
                    if face_batches:
                        for det in face_batches[0]:
                            resolved = det.with_media_key(valid_mk) if valid_mk is not None else det
                            faces_out.append(resolved.to_dict())

                ocr_text: str | None = None
                if STAGE_OCR in stages and self.backends.ocr is not None:
                    with self._lock:
                        self._activity["currentStage"] = STAGE_OCR
                    t0 = time.perf_counter()
                    ocr_list = self.backends.ocr.recognize_text([img_path])
                    with self._lock:
                        self._record_stage_timing_unlocked(STAGE_OCR, (time.perf_counter() - t0) * 1000.0)
                    if ocr_list:
                        ocr_text = ocr_list[0].text

                quality_score: float | None = None
                if STAGE_QUALITY in stages and self.backends.quality is not None:
                    with self._lock:
                        self._activity["currentStage"] = STAGE_QUALITY
                    t0 = time.perf_counter()
                    qual_list = self.backends.quality.score_quality([img_path])
                    with self._lock:
                        self._record_stage_timing_unlocked(STAGE_QUALITY, (time.perf_counter() - t0) * 1000.0)
                    if qual_list:
                        quality_score = float(qual_list[0].score)

                vlm_summary: str | None = None
                if (run_vlm or "vlm" in stages) and self.backends.vlm is not None:
                    vres = self.backends.vlm.caption_image(img_path)
                    for lbl in vres.ai_labels:
                        _add_label(lbl)
                    if vres.scene_type:
                        scene_type = vres.scene_type
                    if vres.media_domain:
                        media_domain = vres.media_domain
                    vlm_summary = vres.vlm_summary

                fts_text = build_media_fts_text(
                    ocr_text=ocr_text or "",
                    vlm_summary=vlm_summary or "",
                    ai_labels=ai_labels,
                    scene_type=scene_type,
                    media_domain=media_domain,
                )

                elapsed_ms = (time.perf_counter() - t_req_start) * 1000.0
                with self._lock:
                    done_ms = int(self._now_ms_fn())
                    self._activity["imagesCompleted"] += 1
                    self._activity["facesDetected"] += len(faces_out)
                    if ocr_text and ocr_text.strip():
                        self._activity["ocrExtracted"] += 1
                    self._activity["totalDurationMs"] += elapsed_ms
                    self._activity["imgDurationMs"] += elapsed_ms
                    self._activity["lastItemMs"] = elapsed_ms
                    self._activity["lastActivityAtMs"] = done_ms
                    self._activity["_imgRate"].record(
                        done_ms,
                        max(
                            int(self._activity["imagesCompleted"]),
                            int(self._activity["clientImagesCompleted"]),
                        )
                        + int(self._activity["imagesFailed"]),
                    )
                    short_key = f"#{valid_mk[:8]}" if valid_mk else f"#{self._activity['imagesCompleted']}"
                    self._append_activity_event_unlocked(
                        "image",
                        f"图片 {short_key} 识别完成（{elapsed_ms:.0f} ms · 人脸 {len(faces_out)} · 标签 {len(ai_labels)}）",
                    )

                return {
                    "embeddings": embeddings,
                    "ocrText": ocr_text,
                    "aiLabels": ai_labels,
                    "sceneType": scene_type,
                    "mediaDomain": media_domain,
                    "qualityScore": quality_score,
                    "vlmSummary": vlm_summary,
                    "ftsText": fts_text,
                    "faces": faces_out,
                    "syncTier": "PC_HIGH",
                }
        except Exception:
            with self._lock:
                fail_ms = int(self._now_ms_fn())
                self._activity["imagesFailed"] += 1
                self._activity["lastActivityAtMs"] = fail_ms
                self._activity["_imgRate"].record(
                    fail_ms,
                    max(
                        int(self._activity["imagesCompleted"]),
                        int(self._activity["clientImagesCompleted"]),
                    )
                    + int(self._activity["imagesFailed"]),
                )
                self._append_activity_event_unlocked("error", "1 张手机图片识别失败（临时文件已清除）")
            raise
        finally:
            with self._lock:
                self._activity["activeRequests"] = max(0, int(self._activity["activeRequests"]) - 1)
                if self._activity["activeRequests"] == 0:
                    self._activity["currentTaskType"] = None
                    self._activity["currentStage"] = None

    def upload_video_chunk(
        self,
        session_id: str | None,
        chunk_bytes: bytes,
        *,
        chunk_index: int = 0,
        offset: int | None = None,
        is_last: bool = False,
        filename: str | None = None,
    ) -> dict[str, Any]:
        if self._shutting_down.is_set():
            raise ServiceUnavailableError("PC companion service is shutting down")
        if isinstance(chunk_index, bool) or chunk_index < 0:
            raise BadRequestError(f"chunkIndex must be >= 0, got {chunk_index!r}")
        if offset is not None and (isinstance(offset, bool) or offset < 0):
            raise BadRequestError(f"offset must be >= 0, got {offset!r}")

        is_initial = (offset is None or offset == 0) and chunk_index == 0
        if session_id is not None:
            try:
                sid = _validate_session_id(session_id)
            except ValueError as exc:
                raise InvalidSessionIdError(str(exc)) from exc
        else:
            if not is_initial:
                raise BadRequestError("sessionId is required for continuation chunks")
            sid = uuid.uuid4().hex

        with self._lock:
            sess = self.tracker.get_session(sid)
            if sess is None:
                if not is_initial:
                    raise SessionNotFoundError(
                        f"Upload session {sid!r} does not exist or has expired"
                    )
                sess = self.tracker.create_session(sid)
                self._upload_meta[sid] = _UploadSessionMeta(
                    safe_ext=_safe_suffix(filename, default=".mp4"),
                    uses_offset=offset is not None,
                )
            else:
                self.tracker.touch(sid)
            meta = self._upload_meta.setdefault(
                sid,
                _UploadSessionMeta(
                    safe_ext=_safe_suffix(filename, default=".mp4"),
                    uses_offset=offset is not None,
                ),
            )
            if filename:
                meta.safe_ext = _safe_suffix(filename, default=meta.safe_ext)

        if offset is not None:
            with meta.write_lock:
                meta.uses_offset = True
                target_file = sess.path / "upload.bin"
                mode = "r+b" if target_file.exists() else "wb"
                with open(target_file, mode) as fh:
                    fh.seek(offset)
                    fh.write(chunk_bytes)
                    fh.flush()
                total_bytes = int(target_file.stat().st_size)
                meta.total_bytes = total_bytes
        else:
            part_file = sess.path / f"chunk_{chunk_index:06d}.part"
            part_file.write_bytes(chunk_bytes)
            with self._lock:
                meta.chunk_indices.add(chunk_index)
                total_bytes = sum(
                    p.stat().st_size for p in sess.path.glob("chunk_*.part") if p.is_file()
                )
                meta.total_bytes = total_bytes

        self.tracker.touch(sid)
        return {
            "sessionId": sid,
            "chunkIndex": chunk_index,
            "bytesReceived": len(chunk_bytes),
            "totalBytes": total_bytes,
            "isLast": bool(is_last),
            "expiresInSeconds": self.config.upload_ttl_seconds,
        }

    def process_video_session(
        self,
        session_id: str,
        *,
        media_key: str | None = None,
    ) -> dict[str, Any]:
        if self._shutting_down.is_set():
            raise ServiceUnavailableError("PC companion service is shutting down")
        try:
            sid = _validate_session_id(session_id)
        except ValueError as exc:
            raise InvalidSessionIdError(str(exc)) from exc

        sess = self.tracker.get_session(sid)
        if sess is None:
            raise SessionNotFoundError(
                f"Upload session {sid!r} does not exist or has expired"
            )

        t_vid_start = time.perf_counter()
        with self._lock:
            now_ms = int(self._now_ms_fn())
            if self._activity["sessionStartedAtMs"] == 0:
                self._activity["sessionStartedAtMs"] = now_ms
            self._activity["_vidRate"].ensure_started(now_ms, 0)
            self._activity["activeRequests"] += 1
            self._activity["jobStatus"] = "running"
            self._activity["jobPhase"] = "upgrading"
            self._activity["currentTaskType"] = "video"
            self._activity["lastTaskType"] = "video"
            self._activity["currentStage"] = "video"
            self._activity["lastActivityAtMs"] = now_ms

        try:
            with self._lock:
                meta = self._upload_meta.get(sid, _UploadSessionMeta())
                safe_ext = meta.safe_ext

            video_file = sess.path / f"input{safe_ext}"
            upload_bin = sess.path / "upload.bin"
            chunk_parts = sorted(sess.path.glob("chunk_*.part"))

            with meta.write_lock:
                if upload_bin.is_file():
                    upload_bin.replace(video_file)
                elif chunk_parts:
                    with open(video_file, "wb") as out_fh:
                        for part in chunk_parts:
                            out_fh.write(part.read_bytes())
                            part.unlink(missing_ok=True)
                else:
                    raise BadRequestError(f"Upload session {sid!r} contains no video chunks")

            valid_mk = media_key.strip().lower() if _is_valid_media_key(media_key) else None
            result = self._process_video_fn(
                video_file,
                sess.path,
                self.backends,
                media_key=valid_mk,
                batch_config=self.batch_config,
            )
            elapsed_ms = (time.perf_counter() - t_vid_start) * 1000.0
            with self._lock:
                done_ms = int(self._now_ms_fn())
                self._activity["videosCompleted"] += 1
                self._activity["facesDetected"] += len(result.faces)
                if result.ocr_text and result.ocr_text.strip():
                    self._activity["ocrExtracted"] += 1
                self._activity["totalDurationMs"] += elapsed_ms
                self._activity["vidDurationMs"] += elapsed_ms
                self._activity["lastItemMs"] = elapsed_ms
                self._activity["lastActivityAtMs"] = done_ms
                self._activity["_vidRate"].record(
                    done_ms,
                    max(
                        int(self._activity["videosCompleted"]),
                        int(self._activity["clientVideosCompleted"]),
                    )
                    + int(self._activity["videosFailed"]),
                )
                self._record_stage_timing_unlocked("video", elapsed_ms)
                short_key = f"#{valid_mk[:8]}" if valid_mk else f"#{self._activity['videosCompleted']}"
                self._append_activity_event_unlocked(
                    "video",
                    f"视频 {short_key} 深度分析完成（{elapsed_ms / 1000.0:.1f}s · 片段 {len(result.segment_embeddings)} · 人脸 {len(result.faces)}）",
                )
            payload = result.to_dict()
            payload["sessionId"] = sid
            payload["syncTier"] = "PC_HIGH"
            return payload
        except Exception:
            with self._lock:
                fail_ms = int(self._now_ms_fn())
                self._activity["videosFailed"] += 1
                self._activity["lastActivityAtMs"] = fail_ms
                self._activity["_vidRate"].record(
                    fail_ms,
                    max(
                        int(self._activity["videosCompleted"]),
                        int(self._activity["clientVideosCompleted"]),
                    )
                    + int(self._activity["videosFailed"]),
                )
                self._append_activity_event_unlocked("error", "1 个手机视频分析失败（临时会话已清除）")
            raise
        finally:
            with self._lock:
                self._upload_meta.pop(sid, None)
                self._activity["activeRequests"] = max(0, int(self._activity["activeRequests"]) - 1)
                if self._activity["activeRequests"] == 0:
                    self._activity["currentTaskType"] = None
                    self._activity["currentStage"] = None
            self.tracker.close_session(sid)

    def reap_expired_uploads(self) -> list[str]:
        expired = self.tracker.reap_expired(self.config.upload_ttl_seconds)
        if expired:
            with self._lock:
                for sid in expired:
                    self._upload_meta.pop(sid, None)
        return expired

    def shutdown(self) -> int:
        with self._lock:
            self._upload_meta.clear()
        return self.tracker.close_all()


# ---------------------------------------------------------------------------
# Router & FastAPI Registration
# ---------------------------------------------------------------------------


def register_lan_routes(router: ServiceRouter, service: LanUpgradeService) -> None:
    """Register all `/api/lan/v1/*` routes onto a `ServiceRouter`."""

    def handle_capabilities(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.get_capabilities())

    def handle_upgrade_image(req: ServiceRequest) -> ServiceResponse:
        fields, files = req.multipart()
        file_entry = files.get("file") or files.get("image")
        if file_entry is None:
            raise BadRequestError("Missing multipart 'file' field")
        filename, image_bytes, _ = file_entry
        stages = _parse_stages_field(fields.get("stages"))
        media_key = fields.get("mediaKey")
        run_vlm = _parse_bool_flag(fields.get("runVlm"), default=False)
        res = service.upgrade_image(
            image_bytes,
            filename=filename,
            requested_stages=stages,
            media_key=media_key,
            run_vlm=run_vlm,
        )
        # Optional client progress hints (counts only, zero filenames)
        if any(k in fields for k in ("clientTotal", "clientCompleted", "clientImagesTotal", "clientImagesCompleted", "deviceName")):
            patch: dict[str, Any] = {"phase": "upgrading"}
            if fields.get("deviceName"):
                patch["deviceName"] = fields["deviceName"]
            for k in ("clientTotal", "clientCompleted", "clientFailed", "clientImagesTotal", "clientImagesCompleted", "clientVideosTotal", "clientVideosCompleted"):
                raw_v = fields.get(k)
                if raw_v is not None and str(raw_v).strip().isdigit():
                    patch[k] = int(str(raw_v).strip())
            service.update_client_status(patch)
        return ServiceResponse.json_response(res)

    def handle_video_upload(req: ServiceRequest) -> ServiceResponse:
        ct = req.header("content-type").lower()
        if "multipart/form-data" in ct:
            fields, files = req.multipart()
            file_entry = files.get("file") or files.get("chunk")
            if file_entry is None:
                raise BadRequestError("Missing multipart 'file' or 'chunk' field")
            filename, chunk_bytes, _ = file_entry
            if "sessionId" in fields:
                raw_sid = fields["sessionId"]
                if not isinstance(raw_sid, str) or not raw_sid.strip():
                    raise BadRequestError("Missing sessionId")
                session_id = raw_sid
            else:
                session_id = req.query_first("sessionId")
            chunk_idx_raw = fields.get("chunkIndex", req.query_first("chunkIndex", "0"))
            offset_raw = fields.get("offset", req.query_first("offset"))
            is_last_raw = fields.get("isLast", req.query_first("isLast", "false"))
        else:
            chunk_bytes = req.body
            filename = req.query_first("filename")
            session_id = req.query_first("sessionId")
            chunk_idx_raw = req.query_first("chunkIndex", "0")
            offset_raw = req.query_first("offset")
            is_last_raw = req.query_first("isLast", "false")

        try:
            chunk_idx = int(chunk_idx_raw if chunk_idx_raw is not None else 0)
        except ValueError as exc:
            raise BadRequestError(f"Invalid chunkIndex: {chunk_idx_raw!r}") from exc
        offset: int | None = None
        if offset_raw is not None and str(offset_raw).strip() != "":
            try:
                offset = int(offset_raw)
            except ValueError as exc:
                raise BadRequestError(f"Invalid offset: {offset_raw!r}") from exc
        is_last = _parse_bool_flag(is_last_raw, default=False)

        res = service.upload_video_chunk(
            session_id,
            chunk_bytes,
            chunk_index=chunk_idx,
            offset=offset,
            is_last=is_last,
            filename=filename,
        )
        return ServiceResponse.json_response(res)

    def handle_video_process(req: ServiceRequest) -> ServiceResponse:
        ct = req.header("content-type").lower()
        session_id: str | None = req.query_first("sessionId")
        media_key: str | None = req.query_first("mediaKey")
        if "application/json" in ct and req.body:
            payload = req.json()
            if not isinstance(payload, Mapping):
                raise BadRequestError("JSON body must be an object")
            if "sessionId" in payload:
                raw_session_id = payload.get("sessionId")
                if not isinstance(raw_session_id, str) or not raw_session_id.strip():
                    raise BadRequestError("Missing sessionId")
                session_id = raw_session_id
            if "mediaKey" in payload and payload["mediaKey"] is not None:
                media_key = str(payload["mediaKey"])
        elif "multipart/form-data" in ct:
            fields, _ = req.multipart()
            if "sessionId" in fields:
                raw_session_id = fields["sessionId"]
                if not isinstance(raw_session_id, str) or not raw_session_id.strip():
                    raise BadRequestError("Missing sessionId")
                session_id = raw_session_id
            if "mediaKey" in fields:
                media_key = fields["mediaKey"]
        elif "application/x-www-form-urlencoded" in ct and req.body:
            form = urllib.parse.parse_qs(req.body.decode("utf-8"), keep_blank_values=True)
            if "sessionId" in form:
                raw_session_id = form["sessionId"][0]
                if not isinstance(raw_session_id, str) or not raw_session_id.strip():
                    raise BadRequestError("Missing sessionId")
                session_id = raw_session_id
            if "mediaKey" in form:
                media_key = form["mediaKey"][0]

        if session_id is None or not isinstance(session_id, str) or not session_id.strip():
            raise BadRequestError("Missing sessionId")
        res = service.process_video_session(session_id, media_key=media_key)
        return ServiceResponse.json_response(res)

    def handle_text_package(req: ServiceRequest) -> ServiceResponse:
        space_id = req.path_params.get("space_id", "")
        raw = service.get_text_package_bytes(space_id)
        with service._lock:
            service._activity["textCompanionDownloads"] += 1
            service._activity["lastActivityAtMs"] = int(service._now_ms_fn())
            service._append_activity_event_unlocked("companion", f"已下发手机文本伴侣包（{len(raw) / (1024 * 1024):.1f} MB）")
        return ServiceResponse.bytes_response(
            raw,
            content_type="application/zip",
            headers={"content-disposition": 'attachment; filename="text_package.zip"'},
        )

    def handle_put_ignore_rules(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.sync_ignore_rules(req.json()))

    def handle_get_ignore_rules(_: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.get_synced_ignore_rules())

    def handle_upgrade_status(req: ServiceRequest) -> ServiceResponse:
        return ServiceResponse.json_response(service.update_client_status(req.json()))

    router.add_route("GET", "/api/lan/v1/capabilities", handle_capabilities)
    router.add_route("POST", "/api/lan/v1/upgrade/image", handle_upgrade_image)
    router.add_route("POST", "/api/lan/v1/upgrade/video/upload", handle_video_upload)
    router.add_route("POST", "/api/lan/v1/upgrade/video/process", handle_video_process)
    router.add_route("POST", "/api/lan/v1/upgrade/status", handle_upgrade_status)
    router.add_route("PUT", "/api/lan/v1/upgrade/status", handle_upgrade_status)
    router.add_route("GET", "/api/lan/v1/ignore-rules", handle_get_ignore_rules)
    router.add_route("PUT", "/api/lan/v1/ignore-rules", handle_put_ignore_rules)
    router.add_route(
        "GET", "/api/lan/v1/models/{space_id}/text_package.zip", handle_text_package
    )
    router.on_shutdown(service.shutdown)


def create_lan_router(service: LanUpgradeService | None = None) -> ServiceRouter:
    svc = service or LanUpgradeService()
    router = ServiceRouter()
    register_lan_routes(router, svc)
    return router


def create_lan_http_server(
    service: LanUpgradeService | None = None,
    *,
    host: str | None = None,
    port: int | None = None,
) -> LanHttpServer:
    svc = service or LanUpgradeService()
    router = create_lan_router(svc)
    return LanHttpServer(
        router,
        host=host if host is not None else svc.config.host,
        port=port if port is not None else svc.config.port,
        reap_fn=svc.reap_expired_uploads,
        reaper_interval_seconds=svc.config.reaper_interval_seconds,
    )


def register_lan_fastapi_routes(app: Any, service: LanUpgradeService) -> None:
    """Register `/api/lan/v1/*` routes onto a FastAPI application instance."""
    from fastapi import HTTPException, Request, Response  # type: ignore[import-not-found]

    @app.get("/api/lan/v1/capabilities")
    async def lan_capabilities() -> dict[str, Any]:
        return service.get_capabilities()

    @app.post("/api/lan/v1/upgrade/image")
    async def lan_upgrade_image(request: Request) -> dict[str, Any]:
        try:
            form = await request.form()
            upload = form.get("file") or form.get("image")
            if upload is None or not hasattr(upload, "read"):
                raise BadRequestError("Missing multipart 'file' field")
            raw_bytes = await upload.read()
            filename = getattr(upload, "filename", None)
            stages = _parse_stages_field(form.get("stages"))
            media_key = form.get("mediaKey")
            run_vlm = _parse_bool_flag(form.get("runVlm"), default=False)
            return service.upgrade_image(
                raw_bytes,
                filename=str(filename) if filename else None,
                requested_stages=stages,
                media_key=str(media_key) if media_key is not None else None,
                run_vlm=run_vlm,
            )
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except ServiceUnavailableError as exc:
            raise HTTPException(status_code=503, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/lan/v1/upgrade/video/upload")
    async def lan_upgrade_video_upload(request: Request) -> dict[str, Any]:
        try:
            ct = (request.headers.get("content-type") or "").lower()
            qp = request.query_params
            if "multipart/form-data" in ct:
                form = await request.form()
                upload = form.get("file") or form.get("chunk")
                if upload is None or not hasattr(upload, "read"):
                    raise BadRequestError("Missing multipart 'file' or 'chunk' field")
                chunk_bytes = await upload.read()
                filename = getattr(upload, "filename", None)
                if "sessionId" in form:
                    raw_sid = form["sessionId"]
                    if not isinstance(raw_sid, str) or not raw_sid.strip():
                        raise BadRequestError("Missing sessionId")
                    session_id = raw_sid
                else:
                    session_id = qp.get("sessionId")
                chunk_idx_raw = form.get("chunkIndex", qp.get("chunkIndex", "0"))
                offset_raw = form.get("offset", qp.get("offset"))
                is_last_raw = form.get("isLast", qp.get("isLast", "false"))
            else:
                chunk_bytes = await request.body()
                filename = qp.get("filename")
                session_id = qp.get("sessionId")
                chunk_idx_raw = qp.get("chunkIndex", "0")
                offset_raw = qp.get("offset")
                is_last_raw = qp.get("isLast", "false")

            chunk_idx = int(chunk_idx_raw if chunk_idx_raw is not None else 0)
            offset = (
                int(offset_raw)
                if offset_raw is not None and str(offset_raw).strip() != ""
                else None
            )
            is_last = _parse_bool_flag(is_last_raw, default=False)
            return service.upload_video_chunk(
                session_id,
                chunk_bytes,
                chunk_index=chunk_idx,
                offset=offset,
                is_last=is_last,
                filename=str(filename) if filename else None,
            )
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except ServiceUnavailableError as exc:
            raise HTTPException(status_code=503, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/lan/v1/upgrade/video/process")
    async def lan_upgrade_video_process(request: Request) -> dict[str, Any]:
        try:
            ct = (request.headers.get("content-type") or "").lower()
            qp = request.query_params
            session_id = qp.get("sessionId")
            media_key = qp.get("mediaKey")
            if "application/json" in ct:
                body = await request.body()
                if body:
                    payload = json.loads(body.decode("utf-8"))
                    if not isinstance(payload, Mapping):
                        raise BadRequestError("JSON body must be an object")
                    if "sessionId" in payload:
                        raw_session_id = payload.get("sessionId")
                        if not isinstance(raw_session_id, str) or not raw_session_id.strip():
                            raise BadRequestError("Missing sessionId")
                        session_id = raw_session_id
                    if "mediaKey" in payload and payload["mediaKey"] is not None:
                        media_key = str(payload["mediaKey"])
            elif "multipart/form-data" in ct:
                form = await request.form()
                if "sessionId" in form:
                    raw_session_id = form["sessionId"]
                    if not isinstance(raw_session_id, str) or not raw_session_id.strip():
                        raise BadRequestError("Missing sessionId")
                    session_id = raw_session_id
                if "mediaKey" in form:
                    media_key = str(form["mediaKey"])
            elif "application/x-www-form-urlencoded" in ct:
                body = await request.body()
                if body:
                    try:
                        decoded = body.decode("utf-8")
                    except UnicodeDecodeError as exc:
                        raise BadRequestError("Invalid UTF-8 form body") from exc
                    form = urllib.parse.parse_qs(decoded, keep_blank_values=True)
                    if "sessionId" in form:
                        raw_session_id = form["sessionId"][0]
                        if not isinstance(raw_session_id, str) or not raw_session_id.strip():
                            raise BadRequestError("Missing sessionId")
                        session_id = raw_session_id
                    if "mediaKey" in form:
                        media_key = form["mediaKey"][0]
            if session_id is None or not isinstance(session_id, str) or not session_id.strip():
                raise BadRequestError("Missing sessionId")
            return service.process_video_session(session_id, media_key=media_key)
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except ServiceUnavailableError as exc:
            raise HTTPException(status_code=503, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.get("/api/lan/v1/models/{space_id}/text_package.zip")
    async def lan_text_package(space_id: str) -> Response:
        try:
            raw = service.get_text_package_bytes(space_id)
        except ResourceNotFoundError as exc:
            raise HTTPException(status_code=404, detail=sanitize_text(str(exc))) from exc
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc
        return Response(
            content=raw,
            media_type="application/zip",
            headers={"Content-Disposition": 'attachment; filename="text_package.zip"'},
        )

    @app.get("/api/lan/v1/ignore-rules")
    async def lan_get_ignore_rules() -> dict[str, Any]:
        return service.get_synced_ignore_rules()

    if hasattr(app, "put"):
        @app.put("/api/lan/v1/ignore-rules")
        async def lan_put_ignore_rules(request: Request) -> dict[str, Any]:
            try:
                return service.sync_ignore_rules(await request.json())
            except (BadRequestError, ValueError) as exc:
                raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

        @app.put("/api/lan/v1/upgrade/status")
        async def lan_put_upgrade_status(request: Request) -> dict[str, Any]:
            try:
                return service.update_client_status(await request.json())
            except (BadRequestError, ValueError) as exc:
                raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc

    @app.post("/api/lan/v1/upgrade/status")
    async def lan_post_upgrade_status(request: Request) -> dict[str, Any]:
        try:
            return service.update_client_status(await request.json())
        except (BadRequestError, ValueError) as exc:
            raise HTTPException(status_code=400, detail=sanitize_text(str(exc))) from exc


def create_fastapi_app(
    service: LanUpgradeService | None = None,
    *,
    config: LanServerConfig | None = None,
) -> Any:
    """Create a FastAPI app for LAN upgrade endpoints with a 30s background TTL reaper."""
    try:
        from fastapi import FastAPI  # type: ignore[import-not-found]
    except ImportError as exc:
        raise RuntimeError(
            "fastapi is required for create_fastapi_app; use create_lan_http_server or create_lan_router instead"
        ) from exc

    svc = service or LanUpgradeService(config=config)

    @asynccontextmanager
    async def _lifespan(_: Any):
        stop_flag = False

        async def _reap_loop() -> None:
            interval = max(0.05, float(svc.config.reaper_interval_seconds))
            while not stop_flag:
                await asyncio.sleep(interval)
                try:
                    svc.reap_expired_uploads()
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
            svc.shutdown()

    app = FastAPI(title="LocalAlbum LAN Upgrade Server", version="0.1.0", lifespan=_lifespan)
    register_lan_fastapi_routes(app, svc)
    return app
