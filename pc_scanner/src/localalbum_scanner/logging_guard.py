"""Privacy-enforcing logging filter that scrubs paths, filenames, OCR/VLM, and face/delta PII."""

from __future__ import annotations

import logging
import re
from typing import Any, Callable

_MEDIA_EXT_GROUP = (
    r"jpg|jpeg|png|webp|heic|heif|avif|gif|bmp|tif|tiff|dng|raw|cr2|nef|arw|"
    r"mp4|mov|mkv|avi|webm|m4v|3gp|wmv|flv|wav|mp3|m4a|aac|ndjson"
)

_SENSITIVE_KEY_LIST = (
    "ocrText",
    "ocr_text",
    "vlmSummary",
    "vlm_summary",
    "personName",
    "person_name",
    "identityTags",
    "identity_tags",
    "aiLabels",
    "ai_labels",
    "asrText",
    "asr_text",
    "transcript",
    "caption",
    "payload",
    "delta",
    "deltas",
    "filePath",
    "file_path",
    "relativePath",
    "relative_path",
    "fileName",
    "file_name",
    "smbPassword",
    "smb_password",
    "password",
    "credential",
    "apiKey",
    "api_key",
    "vlmApiKey",
    "vlm_api_key",
    "authToken",
    "auth_token",
    "secret",
    "token",
    "authorization",
    "bearer",
)
_SENSITIVE_KEYS_LOWER = frozenset(k.lower() for k in _SENSITIVE_KEY_LIST)
_SENSITIVE_KEY_GROUP = "|".join(_SENSITIVE_KEY_LIST)

# 1. Sensitive JSON / key-value fields (handles quoted strings, JSON objects/arrays, or unquoted tokens)
_SENSITIVE_JSON_STR_RE = re.compile(
    rf'(["\'])(?P<key>{_SENSITIVE_KEY_GROUP})\1\s*:\s*(?P<q>["\'])(?:\\.|(?!(?P=q)).)*?(?P=q)',
    re.IGNORECASE | re.DOTALL,
)
_SENSITIVE_JSON_CONTAINER_RE = re.compile(
    rf'(["\'])(?P<key>{_SENSITIVE_KEY_GROUP})\1\s*:\s*(?:\{{[^{{}}]*\}}|\[[^\[\]]*\])',
    re.IGNORECASE | re.DOTALL,
)
_SENSITIVE_JSON_SCALAR_RE = re.compile(
    rf'(["\'])(?P<key>{_SENSITIVE_KEY_GROUP})\1\s*:\s*(?!["\'\[\{{])[^\s,}}\]]+',
    re.IGNORECASE,
)
_SENSITIVE_KV_QUOTED_RE = re.compile(
    rf'\b(?P<key>{_SENSITIVE_KEY_GROUP})\s*=\s*(?P<q>["\'])(?:\\.|(?!(?P=q)).)*?(?P=q)',
    re.IGNORECASE | re.DOTALL,
)
_SENSITIVE_KV_CONTAINER_RE = re.compile(
    rf'\b(?P<key>{_SENSITIVE_KEY_GROUP})\s*=\s*(?:\{{[^{{}}]*\}}|\[[^\[\]]*\])',
    re.IGNORECASE | re.DOTALL,
)
_SENSITIVE_KV_UNQUOTED_RE = re.compile(
    rf'\b(?P<key>{_SENSITIVE_KEY_GROUP})\s*=\s*(?!["\'\[\{{])[^\s,;&]+',
    re.IGNORECASE,
)

_SECRET_HEADER_KEY_GROUP = (
    "apiKey|api_key|vlmApiKey|vlm_api_key|authToken|auth_token|"
    "secret|token|smbPassword|smb_password|password|credential"
)
_AUTH_BEARER_HEADER_RE = re.compile(
    r"\b(?P<prefix>Authorization\s*:\s*Bearer\s+)(?!\[REDACTED\])[^\s,;'\"{}\r\n]+",
    re.IGNORECASE,
)
_AUTH_OTHER_HEADER_RE = re.compile(
    r"\b(?P<prefix>Authorization\s*:\s*)(?!Bearer\b|\[REDACTED\])[^\s,;'\"{}\r\n]+",
    re.IGNORECASE,
)
_BEARER_TOKEN_RE = re.compile(
    r"\b(?P<prefix>Bearer\s+)(?!\[REDACTED\])[^\s,;'\"{}\r\n]+",
    re.IGNORECASE,
)
_SENSITIVE_HEADER_COLON_RE = re.compile(
    rf"(?<![\"'])\b(?P<key>{_SECRET_HEADER_KEY_GROUP})\s*:\s*(?![\"'\[{{])(?!\[REDACTED\])[^\s,;'\"{{}}\r\n]+",
    re.IGNORECASE,
)

_SENSITIVE_JSON_PREFIX_RE = re.compile(
    rf'(?P<q>["\'])(?P<key>{_SENSITIVE_KEY_GROUP})(?P=q)\s*:\s*',
    re.IGNORECASE,
)
_SENSITIVE_KV_PREFIX_RE = re.compile(
    rf'\b(?P<key>{_SENSITIVE_KEY_GROUP})\s*=\s*',
    re.IGNORECASE,
)

# 2. Protocol URIs (ext://, smb://, file://), including unquoted URIs with spaces before media extensions
_URI_MEDIA_WITH_SPACES_RE = re.compile(
    rf"(?:ext|smb|file)://(?:(?:[^\s/\\,;'\"()\[\]{{}}@]+@)?(?:\[[0-9A-Za-z:%._-]+\]|[^\s/\\,;'\"()\[\]{{}}=:@]+)(?::\d{{1,5}})?|(?=/))(?:/[^\n\r/\\,;'\"()\[\]{{}}=:]+(?<!\s))*?/[^\n\r/\\,;'\"()\[\]{{}}=:]+\.(?:{_MEDIA_EXT_GROUP})(?![A-Za-z0-9_])",
    re.IGNORECASE,
)
_URI_PATH_RE = re.compile(
    r"(?:ext|smb|file)://(?:[^\s/\\,;'\"()\[\]{}@]+@)?(?:\[[0-9A-Za-z:%._-]+\](?::\d{1,5})?(?:/[^\s,;'\"()\[\]{}]*)?|[^\s,;'\"()\[\]{}]+)",
    re.IGNORECASE,
)

# 3. Windows drive and UNC paths
_WIN_DRIVE_RE = re.compile(r"[A-Za-z]:\\[^\s,;'\"()\[\]{}]+")
_WIN_UNC_RE = re.compile(r"\\\\[^\\\s]+\\[^\s,;'\"()\[\]{}]+")

# 4. `.localalbum/...` and `deltas/...` paths
_LOCALALBUM_SUBPATH_RE = re.compile(
    r"(?<![A-Za-z0-9_/])(?:\.localalbum/(?:library\.json|(?:deltas|patches|snapshots|thumbs|locks|models|\.staging)(?:/[^\s,;'\"()\[\]{}]+)?)|deltas/[^\s,;'\"()\[\]{}]+)",
    re.IGNORECASE,
)

# 5. Unquoted POSIX paths containing spaces before a media filename extension (preserving /api/... and `10 / 20`)
_POSIX_MEDIA_WITH_SPACES_RE = re.compile(
    rf"(?<![\w.:/-])/(?!api/)(?!\s)(?:[^\n\r/\\,;'\"()\[\]{{}}=:]+(?<!\s)/)*?[^\n\r/\\,;'\"()\[\]{{}}=:]+\.(?:{_MEDIA_EXT_GROUP})(?![A-Za-z0-9_])",
    re.IGNORECASE,
)

# 6. Relative media/delta paths (e.g., 2026/DCIM/img_01.jpg, 假期/IMG_0001.jpg)
_REL_MEDIA_PATH_RE = re.compile(
    rf"(?<![A-Za-z0-9_./\\-])(?:[^\s/\\,;'\"()\[\]{{}}]+/)+[^\s/\\,;'\"()\[\]{{}}]+\.(?:{_MEDIA_EXT_GROUP})(?![A-Za-z0-9_])",
    re.IGNORECASE,
)

# 7. Absolute POSIX paths (preserving /api/... service route strings)
_POSIX_PATH_RE = re.compile(r"(?<![\w.:/-])/(?!api/)(?:[^\s,;'\"()\[\]{}]+)")

# 8. Standalone media/delta filenames
_MEDIA_FILENAME_RE = re.compile(
    rf"(?<![A-Za-z0-9_./\\-])[^\s/\\,;'\"()\[\]{{}}]+\.(?:{_MEDIA_EXT_GROUP})(?![A-Za-z0-9_])",
    re.IGNORECASE,
)


def _find_balanced_container_end(text: str, start_idx: int) -> int | None:
    """Return index right after balanced `{...}` or `[...]` starting at `start_idx`, or None."""
    if start_idx >= len(text) or text[start_idx] not in "{[":
        return None
    stack: list[str] = []
    in_quote: str | None = None
    escaped = False
    for idx in range(start_idx, len(text)):
        ch = text[idx]
        if in_quote is not None:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == in_quote:
                in_quote = None
            continue
        if ch in ('"', "'"):
            in_quote = ch
        elif ch == "{":
            stack.append("}")
        elif ch == "[":
            stack.append("]")
        elif ch in ("}", "]"):
            if not stack or stack[-1] != ch:
                return None
            stack.pop()
            if not stack:
                return idx + 1
    return None


def _replace_balanced_containers(
    text: str,
    prefix_re: re.Pattern[str],
    format_replacement: Callable[[re.Match[str]], str],
) -> str:
    parts: list[str] = []
    cursor = 0
    for match in prefix_re.finditer(text):
        if match.start() < cursor:
            continue
        val_start = match.end()
        if val_start >= len(text) or text[val_start] not in "{[":
            continue
        end_idx = _find_balanced_container_end(text, val_start)
        if end_idx is None:
            continue
        parts.append(text[cursor : match.start()])
        parts.append(format_replacement(match))
        cursor = end_idx
    if cursor == 0:
        return text
    parts.append(text[cursor:])
    return "".join(parts)


def _redact_nested_containers(text: str) -> str:
    """Iteratively redact nested JSON/kv containers like payload={a: {b: 1}}."""
    # Balanced container scan + bounded loop handles arbitrary nesting cleanly without backtracking blowups.
    for _ in range(32):
        updated = _replace_balanced_containers(
            text,
            _SENSITIVE_JSON_PREFIX_RE,
            lambda m: f'{m.group("q")}{m.group("key")}{m.group("q")}: "[REDACTED]"',
        )
        updated = _replace_balanced_containers(
            updated,
            _SENSITIVE_KV_PREFIX_RE,
            lambda m: f'{m.group("key")}=[REDACTED]',
        )
        updated = _SENSITIVE_JSON_STR_RE.sub(lambda m: f'{m.group(1)}{m.group("key")}{m.group(1)}: "[REDACTED]"', updated)
        updated = _SENSITIVE_JSON_CONTAINER_RE.sub(lambda m: f'{m.group(1)}{m.group("key")}{m.group(1)}: "[REDACTED]"', updated)
        updated = _SENSITIVE_JSON_SCALAR_RE.sub(lambda m: f'{m.group(1)}{m.group("key")}{m.group(1)}: "[REDACTED]"', updated)
        updated = _SENSITIVE_KV_QUOTED_RE.sub(lambda m: f'{m.group("key")}=[REDACTED]', updated)
        updated = _SENSITIVE_KV_CONTAINER_RE.sub(lambda m: f'{m.group("key")}=[REDACTED]', updated)
        updated = _SENSITIVE_KV_UNQUOTED_RE.sub(lambda m: f'{m.group("key")}=[REDACTED]', updated)
        if updated == text:
            break
        text = updated
    return text


def sanitize_text(text: str) -> str:
    """Scrub sensitive paths, filenames, OCR/VLM text, face names/tags, and delta/SMB secrets."""
    if not text:
        return text
    out = _redact_nested_containers(text)
    out = _AUTH_BEARER_HEADER_RE.sub(lambda m: f"{m.group('prefix')}[REDACTED]", out)
    out = _AUTH_OTHER_HEADER_RE.sub(lambda m: f"{m.group('prefix')}[REDACTED]", out)
    out = _BEARER_TOKEN_RE.sub(lambda m: f"{m.group('prefix')}[REDACTED]", out)
    out = _SENSITIVE_HEADER_COLON_RE.sub(lambda m: f"{m.group('key')}: [REDACTED]", out)
    out = _URI_MEDIA_WITH_SPACES_RE.sub("[PATH_REDACTED]", out)
    out = _URI_PATH_RE.sub("[PATH_REDACTED]", out)
    out = _WIN_UNC_RE.sub("[PATH_REDACTED]", out)
    out = _WIN_DRIVE_RE.sub("[PATH_REDACTED]", out)
    out = _LOCALALBUM_SUBPATH_RE.sub("[PATH_REDACTED]", out)
    out = _POSIX_MEDIA_WITH_SPACES_RE.sub("[PATH_REDACTED]", out)
    out = _REL_MEDIA_PATH_RE.sub("[PATH_REDACTED]", out)
    out = _POSIX_PATH_RE.sub("[PATH_REDACTED]", out)
    out = _MEDIA_FILENAME_RE.sub("[FILE_REDACTED]", out)
    return out


def _sanitize_arg_value(value: Any) -> Any:
    if isinstance(value, str):
        return sanitize_text(value)
    if isinstance(value, dict):
        sanitized_dict: dict[Any, Any] = {}
        for k, v in value.items():
            if isinstance(k, str) and k.lower() in _SENSITIVE_KEYS_LOWER:
                sanitized_dict[k] = "[REDACTED]"
            else:
                sanitized_dict[k] = _sanitize_arg_value(v)
        return sanitized_dict
    if isinstance(value, tuple):
        return tuple(_sanitize_arg_value(item) for item in value)
    if isinstance(value, list):
        return [_sanitize_arg_value(item) for item in value]
    return value


class PrivacyLogFilter(logging.Filter):
    """Logging filter scrubbing PII from msg, args, and exception text."""

    def filter(self, record: logging.LogRecord) -> bool:
        sanitized_args = _sanitize_arg_value(record.args) if record.args else record.args

        if isinstance(record.msg, str):
            if sanitized_args:
                try:
                    rendered = record.msg % sanitized_args
                except Exception:
                    record.msg = sanitize_text(record.msg)
                    record.args = sanitized_args
                else:
                    sanitized_rendered = sanitize_text(rendered)
                    sanitized_template = sanitize_text(record.msg)
                    try:
                        template_rendered = sanitized_template % sanitized_args
                    except Exception:
                        template_rendered = None
                    if template_rendered == sanitized_rendered:
                        record.msg = sanitized_template
                        record.args = sanitized_args
                    else:
                        # Sensitive key=value spanned a format placeholder (e.g., `ocrText=%s`).
                        record.msg = sanitized_rendered
                        record.args = None
            else:
                record.msg = sanitize_text(record.msg)
        else:
            record.msg = sanitize_text(str(record.msg))
            record.args = sanitized_args

        if record.exc_text:
            record.exc_text = sanitize_text(record.exc_text)
        elif record.exc_info:
            try:
                formatted_exc = logging.Formatter().formatException(record.exc_info)
            except Exception:
                formatted_exc = ""
            if formatted_exc:
                record.exc_text = sanitize_text(formatted_exc)

        return True


def install_privacy_log_filter(logger: logging.Logger | None = None) -> PrivacyLogFilter:
    """Attach PrivacyLogFilter idempotently to `logger` (default root) and all its handlers."""
    target = logger if logger is not None else logging.getLogger()
    existing = next((f for f in target.filters if isinstance(f, PrivacyLogFilter)), None)
    flt = existing if existing is not None else PrivacyLogFilter()
    if existing is None:
        target.addFilter(flt)
    for handler in target.handlers:
        if not any(isinstance(f, PrivacyLogFilter) for f in handler.filters):
            handler.addFilter(flt)
    return flt
