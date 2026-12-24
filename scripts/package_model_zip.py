#!/usr/bin/env python3
"""Unified packager and security/contract validator for LocalAlbum .zip model packages (v1 & v2).

Supports all 4 LocalAlbum full-edition capability slots:
  - semantic (clip_dual_encoder_onnx, onnx; v1 dual-encoder & v2 text_only_companion)
  - scene    (image_classifier_onnx / image_classifier_tflite, onnx / tflite)
  - face     (scrfd_arcface_onnx, onnx)
  - ocr      (ppocr_db_ctc_onnx, onnx)

Runnable directly with /usr/bin/python3 (requires `onnx` and `numpy`; TFLite `TFL3`
validation uses a built-in pure-Python FlatBuffer reader with strict bounds checks).
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass, field
import json
import math
import os
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import sys
import tempfile
from typing import Any, Iterable
import zipfile
import zlib

import numpy as np
import onnx
from onnx import AttributeProto, TensorProto


SCHEMA_VERSION = 1
SUPPORTED_SCHEMA_VERSIONS = frozenset({1, 2})

MODE_FULL_DUAL_ENCODER = "full_dual_encoder"
MODE_TEXT_ONLY_COMPANION = "text_only_companion"
ALLOWED_SEMANTIC_MODES = frozenset({MODE_FULL_DUAL_ENCODER, MODE_TEXT_ONLY_COMPANION})

TOKENIZER_BYTE_BPE = "byte_bpe"
TOKENIZER_WORDPIECE = "wordpiece"
TOKENIZER_SENTENCEPIECE = "sentencepiece"
ALLOWED_TOKENIZER_TYPES = frozenset(
    {TOKENIZER_BYTE_BPE, TOKENIZER_WORDPIECE, TOKENIZER_SENTENCEPIECE}
)
ALLOWED_POOLING_MODES = frozenset({"eos", "cls", "mean", "first_output"})
ALLOWED_INPUT_DTYPES = frozenset({"int64", "int32"})
RESERVED_METADATA_FILENAMES = frozenset({"manifest.json", "import_meta.json"})

MAX_ZIP_ENTRIES = 64
MAX_UNCOMPRESSED_BYTES = 2 * 1024 * 1024 * 1024  # 2 GiB
MAX_COMPRESSION_RATIO = 50.0
RATIO_CHECK_MIN_BYTES = 1 * 1024 * 1024  # 1 MiB
MAX_MANIFEST_BYTES = 1 * 1024 * 1024  # 1 MiB
MAX_TEXT_ASSET_BYTES = 32 * 1024 * 1024  # 32 MiB
MAX_ONNX_IR_VERSION = 10
STREAM_CHUNK_BYTES = 64 * 1024  # 64 KiB

TEXT_ASSET_ROLES = frozenset(
    {
        "vocab",
        "merges",
        "tokenizerJson",
        "vocabTxt",
        "spModel",
        "tokenizerConfig",
        "labels",
        "tags",
        "tagTranslations",
        "dictionary",
        "detectorConfig",
        "recognizerConfig",
    }
)

ALLOWED_ONNX_DOMAINS = frozenset({"", "ai.onnx", "ai.onnx.ml"})
ALLOWED_RESIZE_MODES = frozenset({"center_crop", "squash"})
ALLOWED_COLOR_ORDERS = frozenset({"rgb", "bgr"})
ALLOWED_TAGGER_LAYOUTS = frozenset({"auto", "nhwc", "nchw"})

SLOT_ARCHITECTURES: dict[str, dict[str, str]] = {
    "semantic": {"clip_dual_encoder_onnx": "onnx"},
    "scene": {
        "image_classifier_onnx": "onnx",
        "image_classifier_tflite": "tflite",
        "multilabel_tagger_onnx": "onnx",
    },
    "face": {"scrfd_arcface_onnx": "onnx"},
    "ocr": {"ppocr_db_ctc_onnx": "onnx"},
}

PROVIDER_ID_RE = re.compile(r"\Aimported:(semantic|scene|face|ocr):[a-z0-9][a-z0-9._-]{0,63}\Z")
MODEL_ID_RE = re.compile(r"\A[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}\Z")

DEFAULT_CLIP_MEAN = [0.48145466, 0.4578275, 0.40821073]
DEFAULT_CLIP_STD = [0.26862954, 0.26130258, 0.27577711]
DEFAULT_OCR_MEAN = [0.485, 0.456, 0.406]
DEFAULT_OCR_STD = [0.229, 0.224, 0.225]

ONNX_ELEM_TYPE_NAMES: dict[int, str] = {
    TensorProto.UNDEFINED: "UNDEFINED",
    TensorProto.FLOAT: "FLOAT",
    TensorProto.UINT8: "UINT8",
    TensorProto.INT8: "INT8",
    TensorProto.UINT16: "UINT16",
    TensorProto.INT16: "INT16",
    TensorProto.INT32: "INT32",
    TensorProto.INT64: "INT64",
    TensorProto.STRING: "STRING",
    TensorProto.BOOL: "BOOL",
    TensorProto.FLOAT16: "FLOAT16",
    TensorProto.DOUBLE: "DOUBLE",
    TensorProto.UINT32: "UINT32",
    TensorProto.UINT64: "UINT64",
    TensorProto.BFLOAT16: "BFLOAT16",
}

TFLITE_TENSOR_TYPE_NAMES: dict[int, str] = {
    0: "FLOAT32",
    1: "FLOAT16",
    2: "INT32",
    3: "UINT8",
    4: "INT64",
    5: "STRING",
    6: "BOOL",
    7: "INT16",
    8: "COMPLEX64",
    9: "INT8",
    10: "FLOAT64",
    11: "COMPLEX128",
    12: "UINT64",
    13: "RESOURCE",
    14: "VARIANT",
    15: "UINT32",
    16: "UINT16",
    17: "INT4",
}

TFLITE_BUILTIN_CUSTOM = 32


class PackageValidationError(ValueError):
    """Raised when a model package fails security, schema, binary, or contract validation."""


@dataclass(frozen=True)
class TensorSpec:
    name: str
    dtype: str
    dims: tuple[int | str | None, ...]

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name,
            "dtype": self.dtype,
            "dims": list(self.dims),
        }


@dataclass(frozen=True)
class OnnxModelSummary:
    ir_version: int
    opset_imports: list[tuple[str, int]]
    node_domains: list[str]
    node_count: int
    inputs: list[TensorSpec]
    outputs: list[TensorSpec]

    def to_dict(self) -> dict[str, Any]:
        return {
            "ir_version": self.ir_version,
            "opset_imports": [{"domain": d, "version": v} for d, v in self.opset_imports],
            "node_domains": self.node_domains,
            "node_count": self.node_count,
            "inputs": [t.to_dict() for t in self.inputs],
            "outputs": [t.to_dict() for t in self.outputs],
        }


@dataclass(frozen=True)
class TfliteModelSummary:
    version: int
    subgraphs: int
    opcode_count: int
    inputs: list[TensorSpec]
    outputs: list[TensorSpec]

    def to_dict(self) -> dict[str, Any]:
        return {
            "version": self.version,
            "subgraphs": self.subgraphs,
            "opcode_count": self.opcode_count,
            "inputs": [t.to_dict() for t in self.inputs],
            "outputs": [t.to_dict() for t in self.outputs],
        }


@dataclass
class ValidationReport:
    zip_path: str
    manifest: dict[str, Any]
    entry_count: int
    total_uncompressed_bytes: int
    models: dict[str, dict[str, Any]] = field(default_factory=dict)
    assets: dict[str, Any] = field(default_factory=dict)
    ort_verified: bool = False
    ort_outputs: dict[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "valid": True,
            "zip_path": self.zip_path,
            "entry_count": self.entry_count,
            "total_uncompressed_bytes": self.total_uncompressed_bytes,
            "schemaVersion": self.manifest["schemaVersion"],
            "slotId": self.manifest["slotId"],
            "architectureFamily": self.manifest["architectureFamily"],
            "providerId": self.manifest["providerId"],
            "modelId": self.manifest["modelId"],
            "modelVersion": self.manifest["modelVersion"],
            "runtime": self.manifest["runtime"],
            "models": self.models,
            "assets": self.assets,
            "ort_verified": self.ort_verified,
            "ort_outputs": self.ort_outputs,
        }
        if self.manifest.get("mode") is not None:
            out["mode"] = self.manifest["mode"]
        return out


def _is_strict_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_finite_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(float(value))


def validate_relative_posix_path(path: str, *, allow_dir: bool = False) -> str:
    """Validate and normalize a relative POSIX path inside a zip archive."""
    if not isinstance(path, str) or not path:
        raise PackageValidationError(f"Invalid empty archive path: {path!r}")
    if any(ord(ch) < 32 or ord(ch) == 127 for ch in path):
        raise PackageValidationError(f"Control character or NUL in archive path: {path!r}")
    if "\\" in path:
        raise PackageValidationError(f"Backslash not allowed in archive path: {path!r}")
    if path.startswith("/"):
        raise PackageValidationError(f"Absolute path not allowed in archive: {path!r}")
    if re.match(r"^[A-Za-z]:", path):
        raise PackageValidationError(f"Drive prefix not allowed in archive path: {path!r}")

    stripped = path[:-1] if (allow_dir and path.endswith("/")) else path
    if not stripped:
        raise PackageValidationError(f"Invalid root/empty archive path: {path!r}")
    if stripped.endswith("/"):
        raise PackageValidationError(f"Unexpected trailing slash in file path: {path!r}")

    parts = stripped.split("/")
    for part in parts:
        if part in ("", ".", ".."):
            raise PackageValidationError(f"Unsafe or unnormalized path segment in {path!r}")
    return str(PurePosixPath(*parts))


def _is_symlink_zipinfo(info: zipfile.ZipInfo) -> bool:
    unix_mode = (info.external_attr >> 16) & 0o170000
    return unix_mode == stat.S_IFLNK


def _read_zip_entries(zf: zipfile.ZipFile) -> tuple[dict[str, zipfile.ZipInfo], int]:
    infos = zf.infolist()
    if len(infos) == 0:
        raise PackageValidationError("Archive is empty")
    if len(infos) > MAX_ZIP_ENTRIES:
        raise PackageValidationError(
            f"Archive entry count {len(infos)} exceeds MAX_ZIP_ENTRIES ({MAX_ZIP_ENTRIES})"
        )

    entries: dict[str, zipfile.ZipInfo] = {}
    total_uncompressed = 0
    for info in infos:
        if _is_symlink_zipinfo(info):
            raise PackageValidationError(f"Symlink entry forbidden in archive: {info.filename!r}")
        is_dir = info.is_dir() or info.filename.endswith("/")
        norm = validate_relative_posix_path(info.filename, allow_dir=is_dir)
        if norm in entries:
            raise PackageValidationError(f"Duplicate normalized zip entry: {norm!r}")

        if info.file_size < 0 or info.compress_size < 0:
            raise PackageValidationError(f"Negative zip size in entry: {info.filename!r}")
        if is_dir and info.file_size != 0:
            raise PackageValidationError(
                f"Directory entry {info.filename!r} must have size 0, got {info.file_size}"
            )
        total_uncompressed += info.file_size
        if total_uncompressed > MAX_UNCOMPRESSED_BYTES:
            raise PackageValidationError(
                f"Total uncompressed size {total_uncompressed} exceeds limit {MAX_UNCOMPRESSED_BYTES}"
            )
        if not is_dir and info.file_size > RATIO_CHECK_MIN_BYTES:
            if info.compress_size == 0:
                raise PackageValidationError(f"Invalid zero compressed size for large entry {norm!r}")
            ratio = info.file_size / float(info.compress_size)
            if ratio > MAX_COMPRESSION_RATIO:
                raise PackageValidationError(
                    f"Entry {norm!r} compression ratio {ratio:.1f}x exceeds {MAX_COMPRESSION_RATIO:.0f}x"
                )
        entries[norm] = info

    return entries, total_uncompressed


def _read_entry_bounded(
    zf: zipfile.ZipFile,
    info: zipfile.ZipInfo,
    *,
    max_bytes: int,
    cumulative_state: list[int] | None = None,
    collect_bytes: bool = True,
) -> bytes:
    """Stream-read a Zip entry with strict chunked decompression, ratio, and size bounds."""
    if info.file_size > max_bytes:
        raise PackageValidationError(
            f"Entry {info.filename!r} declared size {info.file_size} exceeds limit {max_bytes}"
        )
    actual_size = 0
    chunks: list[bytes] = []
    try:
        with zf.open(info, "r") as stream:
            while True:
                chunk = stream.read(STREAM_CHUNK_BYTES)
                if not chunk:
                    break
                chunk_len = len(chunk)
                actual_size += chunk_len
                if actual_size > max_bytes:
                    raise PackageValidationError(
                        f"Entry {info.filename!r} actual uncompressed size exceeds limit {max_bytes}"
                    )
                if cumulative_state is not None:
                    cumulative_state[0] += chunk_len
                    if cumulative_state[0] > MAX_UNCOMPRESSED_BYTES:
                        raise PackageValidationError(
                            f"Total actual uncompressed size {cumulative_state[0]} exceeds limit {MAX_UNCOMPRESSED_BYTES}"
                        )
                if actual_size > RATIO_CHECK_MIN_BYTES:
                    if info.compress_size <= 0:
                        raise PackageValidationError(
                            f"Invalid compressed size {info.compress_size} for large entry {info.filename!r}"
                        )
                    ratio = actual_size / float(info.compress_size)
                    if ratio > MAX_COMPRESSION_RATIO:
                        raise PackageValidationError(
                            f"Entry {info.filename!r} actual compression ratio {ratio:.1f}x exceeds {MAX_COMPRESSION_RATIO:.0f}x"
                        )
                if collect_bytes:
                    chunks.append(chunk)
            decomp = getattr(stream, "_decompressor", None)
            if decomp is not None and not getattr(decomp, "eof", True):
                raise PackageValidationError(
                    f"Entry {info.filename!r} compressed stream truncated before EOF (spoofed header file_size)"
                )
    except PackageValidationError:
        raise
    except (zipfile.BadZipFile, zlib.error, EOFError, RuntimeError, ValueError) as exc:
        raise PackageValidationError(
            f"Corrupt or unreadable zip entry {info.filename!r}: {exc}"
        ) from exc

    if info.compress_type == zipfile.ZIP_STORED and actual_size != info.compress_size:
        raise PackageValidationError(
            f"Stored entry {info.filename!r} actual size {actual_size} != compress_size {info.compress_size}"
        )
    if actual_size != info.file_size:
        raise PackageValidationError(
            f"Entry {info.filename!r} actual uncompressed size {actual_size} != header file_size {info.file_size}"
        )
    return b"".join(chunks) if collect_bytes else b""


def _tensor_proto_is_external(tensor: TensorProto) -> bool:
    if tensor.data_location == TensorProto.EXTERNAL:
        return True
    if len(tensor.external_data) > 0:
        return True
    return False


def _inspect_attribute_proto(
    attr: AttributeProto,
    node_domains: set[str],
    total_nodes: list[int],
    *,
    owner: str,
) -> None:
    """Inspect AttributeProto payloads unconditionally without trusting attr.type."""
    if attr.HasField("t") and _tensor_proto_is_external(attr.t):
        raise PackageValidationError(f"ONNX attribute tensor in {owner} uses external data")
    for t in attr.tensors:
        if _tensor_proto_is_external(t):
            raise PackageValidationError(f"ONNX attribute tensor in {owner} uses external data")
    if attr.HasField("sparse_tensor"):
        if _tensor_proto_is_external(attr.sparse_tensor.values) or _tensor_proto_is_external(
            attr.sparse_tensor.indices
        ):
            raise PackageValidationError(f"ONNX attribute sparse_tensor in {owner} uses external data")
    for st in attr.sparse_tensors:
        if _tensor_proto_is_external(st.values) or _tensor_proto_is_external(st.indices):
            raise PackageValidationError(f"ONNX attribute sparse_tensor in {owner} uses external data")
    if attr.HasField("g"):
        _inspect_graph_recursive(attr.g, node_domains, total_nodes)
    for sub_g in attr.graphs:
        _inspect_graph_recursive(sub_g, node_domains, total_nodes)


def _inspect_nodes(
    nodes: Iterable[onnx.NodeProto],
    node_domains: set[str],
    total_nodes: list[int],
) -> None:
    for node in nodes:
        total_nodes[0] += 1
        domain = node.domain or ""
        node_domains.add(domain)
        if domain not in ALLOWED_ONNX_DOMAINS:
            raise PackageValidationError(
                f"Forbidden ONNX node domain {domain!r} on op {node.op_type!r} ({node.name!r})"
            )
        for attr in node.attribute:
            _inspect_attribute_proto(
                attr,
                node_domains,
                total_nodes,
                owner=f"node {node.name!r}",
            )


def _inspect_graph_recursive(
    graph: onnx.GraphProto,
    node_domains: set[str],
    total_nodes: list[int],
) -> None:
    if len(graph.node) == 0 and total_nodes[0] == 0:
        raise PackageValidationError("ONNX graph contains zero nodes")

    for init in graph.initializer:
        if _tensor_proto_is_external(init):
            raise PackageValidationError(
                f"ONNX initializer {init.name!r} uses forbidden external tensor data"
            )
    for sparse in graph.sparse_initializer:
        if _tensor_proto_is_external(sparse.values) or _tensor_proto_is_external(sparse.indices):
            raise PackageValidationError("ONNX sparse initializer uses forbidden external tensor data")

    _inspect_nodes(graph.node, node_domains, total_nodes)


def _inspect_function_proto(
    func: onnx.FunctionProto,
    node_domains: set[str],
    total_nodes: list[int],
    *,
    label: str,
) -> None:
    func_domain = func.domain or ""
    if func_domain not in ALLOWED_ONNX_DOMAINS:
        raise PackageValidationError(
            f"Forbidden ONNX FunctionProto domain {func_domain!r} on function {func.name!r} in {label}"
        )
    for op in func.opset_import:
        op_domain = op.domain or ""
        if op_domain not in ALLOWED_ONNX_DOMAINS:
            raise PackageValidationError(
                f"Forbidden ONNX FunctionProto opset_import domain {op_domain!r} on function {func.name!r} in {label}"
            )
        if op.version <= 0:
            raise PackageValidationError(
                f"Invalid opset version {op.version} for domain {op_domain!r} on function {func.name!r} in {label}"
            )
    for attr in func.attribute_proto:
        _inspect_attribute_proto(
            attr,
            node_domains,
            total_nodes,
            owner=f"function {func.name!r}",
        )
    _inspect_nodes(func.node, node_domains, total_nodes)


def _parse_value_info(vi: onnx.ValueInfoProto) -> TensorSpec:
    tt = vi.type.tensor_type
    dtype = ONNX_ELEM_TYPE_NAMES.get(tt.elem_type, f"UNKNOWN({tt.elem_type})")
    dims: list[int | str | None] = []
    if tt.HasField("shape"):
        for dim in tt.shape.dim:
            if dim.HasField("dim_value") and dim.dim_value > 0:
                dims.append(int(dim.dim_value))
            elif dim.HasField("dim_param") and dim.dim_param:
                dims.append(str(dim.dim_param))
            else:
                dims.append(None)
    return TensorSpec(name=vi.name, dtype=dtype, dims=tuple(dims))


def inspect_onnx_bytes(data: bytes, *, label: str = "model.onnx") -> OnnxModelSummary:
    """Parse and security/structure-validate an ONNX protobuf buffer without external data."""
    if not data:
        raise PackageValidationError(f"Empty ONNX payload: {label}")
    try:
        model = onnx.load_model_from_string(data)
    except Exception as exc:
        raise PackageValidationError(f"Corrupt or invalid ONNX protobuf ({label}): {exc}") from exc

    if not model.HasField("graph"):
        raise PackageValidationError(f"ONNX model {label} missing graph")
    if model.ir_version <= 0 or model.ir_version > MAX_ONNX_IR_VERSION:
        raise PackageValidationError(
            f"ONNX model {label} ir_version={model.ir_version} unsupported (must be 1..{MAX_ONNX_IR_VERSION})"
        )

    opset_imports: list[tuple[str, int]] = []
    if len(model.opset_import) == 0:
        raise PackageValidationError(f"ONNX model {label} has no opset_import entries")
    for op in model.opset_import:
        domain = op.domain or ""
        if domain not in ALLOWED_ONNX_DOMAINS:
            raise PackageValidationError(
                f"Forbidden ONNX opset_import domain {domain!r} in {label}"
            )
        if op.version <= 0:
            raise PackageValidationError(
                f"Invalid opset version {op.version} for domain {domain!r} in {label}"
            )
        opset_imports.append((domain, int(op.version)))

    node_domains: set[str] = set()
    total_nodes = [0]
    _inspect_graph_recursive(model.graph, node_domains, total_nodes)
    for func in model.functions:
        _inspect_function_proto(func, node_domains, total_nodes, label=label)

    init_names = {init.name for init in model.graph.initializer}
    init_names.update(s.values.name for s in model.graph.sparse_initializer if s.values.name)

    inputs = [
        _parse_value_info(vi)
        for vi in model.graph.input
        if vi.name not in init_names
    ]
    outputs = [_parse_value_info(vi) for vi in model.graph.output]
    if not inputs:
        raise PackageValidationError(f"ONNX model {label} has zero non-initializer inputs")
    if not outputs:
        raise PackageValidationError(f"ONNX model {label} has zero outputs")

    return OnnxModelSummary(
        ir_version=int(model.ir_version),
        opset_imports=opset_imports,
        node_domains=sorted(node_domains),
        node_count=total_nodes[0],
        inputs=inputs,
        outputs=outputs,
    )


class _FlatBufferReader:
    """Bounded little-endian FlatBuffer reader for TFLite (`TFL3`) schemas."""

    def __init__(self, buf: bytes) -> None:
        self.buf = buf
        self.n = len(buf)

    def _check(self, off: int, size: int) -> None:
        if off < 0 or size < 0 or off + size > self.n:
            raise PackageValidationError(f"Out-of-bounds FlatBuffer read at offset {off} (+{size} > {self.n})")

    def u32(self, off: int) -> int:
        self._check(off, 4)
        return struct.unpack_from("<I", self.buf, off)[0]

    def i32(self, off: int) -> int:
        self._check(off, 4)
        return struct.unpack_from("<i", self.buf, off)[0]

    def u16(self, off: int) -> int:
        self._check(off, 2)
        return struct.unpack_from("<H", self.buf, off)[0]

    def i8(self, off: int) -> int:
        self._check(off, 1)
        return struct.unpack_from("<b", self.buf, off)[0]

    def field_offset(self, table_pos: int, field_idx: int) -> int:
        vtable_rel = self.i32(table_pos)
        vtable_pos = table_pos - vtable_rel
        vtable_len = self.u16(vtable_pos)
        self._check(vtable_pos, vtable_len)
        slot = 4 + 2 * field_idx
        if slot >= vtable_len:
            return 0
        rel = self.u16(vtable_pos + slot)
        if rel == 0:
            return 0
        target = table_pos + rel
        self._check(target, 1)
        return target

    def read_string(self, field_pos: int) -> str:
        str_pos = field_pos + self.u32(field_pos)
        length = self.u32(str_pos)
        self._check(str_pos + 4, length)
        return self.buf[str_pos + 4 : str_pos + 4 + length].decode("utf-8", errors="replace")

    def read_table_vector(self, field_pos: int) -> list[int]:
        vec_pos = field_pos + self.u32(field_pos)
        count = self.u32(vec_pos)
        self._check(vec_pos + 4, count * 4)
        result: list[int] = []
        for i in range(count):
            elem_off = vec_pos + 4 + i * 4
            target = elem_off + self.u32(elem_off)
            self._check(target, 4)
            result.append(target)
        return result

    def read_i32_vector(self, field_pos: int) -> list[int]:
        vec_pos = field_pos + self.u32(field_pos)
        count = self.u32(vec_pos)
        self._check(vec_pos + 4, count * 4)
        return [self.i32(vec_pos + 4 + i * 4) for i in range(count)]


def inspect_tflite_bytes(data: bytes, *, label: str = "model.tflite") -> TfliteModelSummary:
    """Validate a TFLite FlatBuffer (`TFL3`), reject CUSTOM opcodes, and extract subgraph 0 I/O."""
    if len(data) < 16 or data[4:8] != b"TFL3":
        raise PackageValidationError(f"Invalid TFLite file {label}: missing TFL3 FlatBuffer magic")

    fb = _FlatBufferReader(data)
    root = fb.u32(0)
    fb._check(root, 4)

    version_off = fb.field_offset(root, 0)
    version = fb.u32(version_off) if version_off else 0

    opcodes_off = fb.field_offset(root, 1)
    opcodes = fb.read_table_vector(opcodes_off) if opcodes_off else []
    for idx, oc in enumerate(opcodes):
        dep_off = fb.field_offset(oc, 0)
        custom_off = fb.field_offset(oc, 1)
        builtin_off = fb.field_offset(oc, 3)

        dep_code = fb.i8(dep_off) if dep_off else 0
        custom_code = fb.read_string(custom_off) if custom_off else ""
        builtin_code = fb.i32(builtin_off) if builtin_off else 0
        effective_code = builtin_code if builtin_code != 0 else dep_code

        if custom_code or effective_code == TFLITE_BUILTIN_CUSTOM:
            raise PackageValidationError(
                f"Forbidden CUSTOM TFLite operator at opcode[{idx}] (custom_code={custom_code!r}) in {label}"
            )

    subgraphs_off = fb.field_offset(root, 2)
    subgraphs = fb.read_table_vector(subgraphs_off) if subgraphs_off else []
    if not subgraphs:
        raise PackageValidationError(f"TFLite model {label} contains zero subgraphs")

    sg0 = subgraphs[0]
    tensors_off = fb.field_offset(sg0, 0)
    inputs_off = fb.field_offset(sg0, 1)
    outputs_off = fb.field_offset(sg0, 2)

    tensors = fb.read_table_vector(tensors_off) if tensors_off else []
    input_indices = fb.read_i32_vector(inputs_off) if inputs_off else []
    output_indices = fb.read_i32_vector(outputs_off) if outputs_off else []
    if not input_indices or not output_indices:
        raise PackageValidationError(f"TFLite model {label} subgraph 0 missing inputs or outputs")

    def read_tensor_spec(tensor_idx: int) -> TensorSpec:
        if tensor_idx < 0 or tensor_idx >= len(tensors):
            raise PackageValidationError(
                f"TFLite tensor index {tensor_idx} out of range [0, {len(tensors)}) in {label}"
            )
        t = tensors[tensor_idx]
        shape_off = fb.field_offset(t, 0)
        type_off = fb.field_offset(t, 1)
        name_off = fb.field_offset(t, 3)
        sig_off = fb.field_offset(t, 7)

        shape = fb.read_i32_vector(shape_off) if shape_off else []
        shape_sig = fb.read_i32_vector(sig_off) if sig_off else []
        ttype = fb.i8(type_off) if type_off else 0
        name = fb.read_string(name_off) if name_off else f"tensor_{tensor_idx}"

        dims: list[int | str | None] = []
        use_sig = len(shape_sig) == len(shape) and len(shape_sig) > 0
        for i, d in enumerate(shape):
            sig_d = shape_sig[i] if use_sig else d
            if sig_d <= 0:
                dims.append(None)
            else:
                dims.append(int(sig_d))

        dtype_name = TFLITE_TENSOR_TYPE_NAMES.get(ttype, f"UNKNOWN({ttype})")
        return TensorSpec(name=name, dtype=dtype_name, dims=tuple(dims))

    return TfliteModelSummary(
        version=version,
        subgraphs=len(subgraphs),
        opcode_count=len(opcodes),
        inputs=[read_tensor_spec(idx) for idx in input_indices],
        outputs=[read_tensor_spec(idx) for idx in output_indices],
    )


def _is_dynamic_dim(dim: int | str | None) -> bool:
    return dim is None or isinstance(dim, str)


def _check_static_dim(dim: int | str | None, expected: int, *, context: str) -> None:
    if _is_dynamic_dim(dim):
        return
    if dim != expected:
        raise PackageValidationError(f"{context}: expected dimension {expected}, got {dim}")


def _validate_float_vec3(
    value: Any,
    *,
    name: str,
    positive_only: bool = False,
) -> list[float]:
    if not isinstance(value, list) or len(value) != 3:
        raise PackageValidationError(f"contract.{name} must be a 3-element float list")
    out: list[float] = []
    for item in value:
        if not _is_finite_number(item):
            raise PackageValidationError(f"contract.{name} contains non-finite value {item!r}")
        fval = float(item)
        if positive_only and fval <= 0.0:
            raise PackageValidationError(f"contract.{name} values must be > 0, got {fval}")
        out.append(fval)
    return out


def _require_pos_int(mapping: dict[str, Any], key: str, *, default: int | None = None) -> int:
    if key not in mapping:
        if default is None:
            raise PackageValidationError(f"Missing required contract.{key}")
        return default
    val = mapping[key]
    if not _is_strict_int(val) or val <= 0:
        raise PackageValidationError(f"contract.{key} must be an integer > 0, got {val!r}")
    return int(val)


def _require_nonneg_int(mapping: dict[str, Any], key: str, *, default: int) -> int:
    if key not in mapping:
        return default
    val = mapping[key]
    if not _is_strict_int(val) or val < 0:
        raise PackageValidationError(f"contract.{key} must be an integer >= 0, got {val!r}")
    return int(val)


def _require_bool(mapping: dict[str, Any], key: str, *, default: bool) -> bool:
    if key not in mapping:
        return default
    val = mapping[key]
    if not isinstance(val, bool):
        raise PackageValidationError(f"contract.{key} must be a boolean, got {val!r}")
    return val


def validate_manifest_schema(manifest: Any) -> dict[str, Any]:
    """Validate top-level manifest.json v1/v2 schema and return normalized dict."""
    if not isinstance(manifest, dict):
        raise PackageValidationError("manifest.json root must be a JSON object")

    schema_version = manifest.get("schemaVersion")
    if not _is_strict_int(schema_version) or schema_version not in SUPPORTED_SCHEMA_VERSIONS:
        raise PackageValidationError(
            f"manifest.schemaVersion must be one of {sorted(SUPPORTED_SCHEMA_VERSIONS)}, got {schema_version!r}"
        )

    slot_id = manifest.get("slotId")
    if slot_id not in SLOT_ARCHITECTURES:
        raise PackageValidationError(f"Invalid manifest.slotId: {slot_id!r}")

    mode = manifest.get("mode")
    if mode is not None:
        if not isinstance(mode, str) or mode not in ALLOWED_SEMANTIC_MODES:
            raise PackageValidationError(
                f"Invalid manifest.mode {mode!r}; expected one of {sorted(ALLOWED_SEMANTIC_MODES)}"
            )
        if slot_id != "semantic":
            raise PackageValidationError(
                f"manifest.mode={mode!r} is only supported for slotId='semantic', got {slot_id!r}"
            )
        if schema_version == 1 and mode == MODE_TEXT_ONLY_COMPANION:
            raise PackageValidationError(
                "manifest.mode='text_only_companion' requires schemaVersion >= 2"
            )

    arch = manifest.get("architectureFamily")
    allowed_arches = SLOT_ARCHITECTURES[slot_id]
    if arch not in allowed_arches:
        raise PackageValidationError(
            f"Invalid architectureFamily {arch!r} for slot {slot_id!r}; expected one of {sorted(allowed_arches)}"
        )

    runtime = manifest.get("runtime")
    expected_runtime = allowed_arches[arch]
    if runtime != expected_runtime:
        raise PackageValidationError(
            f"manifest.runtime {runtime!r} does not match architectureFamily {arch!r} ({expected_runtime!r})"
        )

    provider_id = manifest.get("providerId")
    if not isinstance(provider_id, str):
        raise PackageValidationError("manifest.providerId must be a string")
    m = PROVIDER_ID_RE.fullmatch(provider_id)
    if not m:
        raise PackageValidationError(
            f"manifest.providerId {provider_id!r} must match ^imported:(semantic|scene|face|ocr):[a-z0-9][a-z0-9._-]{{0,63}}$"
        )
    if m.group(1) != slot_id:
        raise PackageValidationError(
            f"manifest.providerId slot {m.group(1)!r} does not match manifest.slotId {slot_id!r}"
        )

    model_id = manifest.get("modelId")
    if not isinstance(model_id, str) or not MODEL_ID_RE.fullmatch(model_id):
        raise PackageValidationError(f"Invalid manifest.modelId: {model_id!r}")

    display_name = manifest.get("displayName")
    if not isinstance(display_name, str) or not display_name.strip() or len(display_name) > 120:
        raise PackageValidationError(f"Invalid manifest.displayName: {display_name!r}")

    model_version = manifest.get("modelVersion")
    if not _is_strict_int(model_version) or model_version < 1:
        raise PackageValidationError(f"manifest.modelVersion must be an integer >= 1, got {model_version!r}")

    description = manifest.get("description")
    if description is not None and not isinstance(description, str):
        raise PackageValidationError("manifest.description must be a string or null")

    files = manifest.get("files")
    if not isinstance(files, dict) or not files:
        raise PackageValidationError("manifest.files must be a non-empty object")
    normalized_files: dict[str, str] = {}
    seen_targets: set[str] = set()
    for k, v in files.items():
        if not isinstance(k, str) or not k:
            raise PackageValidationError(f"Invalid manifest.files key: {k!r}")
        norm_rel = validate_relative_posix_path(v)
        if norm_rel in RESERVED_METADATA_FILENAMES:
            raise PackageValidationError(
                f"Reserved metadata filename {norm_rel!r} is forbidden in manifest.files"
            )
        if norm_rel in seen_targets:
            raise PackageValidationError(f"Duplicate archive target path in manifest.files: {norm_rel!r}")
        seen_targets.add(norm_rel)
        normalized_files[k] = norm_rel

    contract = manifest.get("contract")
    if not isinstance(contract, dict):
        raise PackageValidationError("manifest.contract must be a JSON object")

    out = dict(manifest)
    out["files"] = normalized_files
    return out


def _parse_ocr_dictionary_lines(raw_bytes: bytes) -> list[str]:
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise PackageValidationError(f"OCR dictionary is not valid UTF-8: {exc}") from exc
    # CRITICAL: Preserve '\u3000' (fullwidth space on line 1 of ppocrv5_dict.txt)!
    # Strip only line-ending delimiters via splitlines() and drop only empty "" lines.
    lines = [line for line in text.splitlines() if line != ""]
    if not lines:
        raise PackageValidationError("OCR dictionary is empty")
    return lines


def _parse_scene_labels_lines(raw_bytes: bytes) -> list[str]:
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise PackageValidationError(f"Scene labels file is not valid UTF-8: {exc}") from exc
    raw_lines = text.splitlines()
    while raw_lines and raw_lines[-1] == "":
        raw_lines.pop()
    if not raw_lines:
        raise PackageValidationError("Scene labels file is empty")
    for idx, line in enumerate(raw_lines):
        if not line.strip():
            raise PackageValidationError(f"Blank label line at 1-based index {idx + 1}")
    return raw_lines


def _validate_text_asset_size(raw_bytes: bytes, *, role: str) -> None:
    if not raw_bytes:
        raise PackageValidationError(f"Asset {role!r} is empty")
    if len(raw_bytes) > MAX_TEXT_ASSET_BYTES:
        raise PackageValidationError(
            f"Asset {role!r} size {len(raw_bytes)} exceeds MAX_TEXT_ASSET_BYTES ({MAX_TEXT_ASSET_BYTES})"
        )


def _parse_vocab_txt_lines(raw_bytes: bytes) -> list[str]:
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise PackageValidationError(f"Invalid UTF-8 in vocabTxt: {exc}") from exc
    # Use explicit LF splitting (not str.splitlines()) because standard BERT Chinese vocab.txt
    # contains U+2028 (LINE SEPARATOR) as a literal token at line 344.
    lines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
    while lines and lines[-1] == "":
        lines.pop()
    if not lines:
        raise PackageValidationError("semantic vocabTxt is empty")
    for idx, line in enumerate(lines):
        if not line.strip(" \t"):
            raise PackageValidationError(f"Blank token line in vocabTxt at 1-based index {idx + 1}")
    return lines


def _parse_tokenizer_json(raw_bytes: bytes, *, tokenizer_type: str) -> tuple[str, int]:
    try:
        obj = json.loads(raw_bytes.decode("utf-8"))
    except Exception as exc:
        raise PackageValidationError(f"Invalid tokenizerJson: {exc}") from exc
    if not isinstance(obj, dict):
        raise PackageValidationError("tokenizerJson root must be a JSON object")
    model = obj.get("model")
    if not isinstance(model, dict) or not model:
        raise PackageValidationError("tokenizerJson missing non-empty 'model' object")
    vocab = model.get("vocab")
    if isinstance(vocab, dict):
        if not vocab:
            raise PackageValidationError("tokenizerJson model.vocab object must not be empty")
        for tok, tid in vocab.items():
            if not isinstance(tok, str) or not _is_strict_int(tid) or tid < 0:
                raise PackageValidationError(f"Invalid tokenizerJson vocab entry {tok!r}: {tid!r}")
        vocab_size = len(vocab)
    elif isinstance(vocab, list):
        if not vocab:
            raise PackageValidationError("tokenizerJson model.vocab list must not be empty")
        for idx, item in enumerate(vocab):
            if (
                not isinstance(item, list)
                or len(item) != 2
                or not isinstance(item[0], str)
                or not _is_finite_number(item[1])
            ):
                raise PackageValidationError(
                    f"Invalid tokenizerJson Unigram vocab entry at index {idx}: {item!r}"
                )
        vocab_size = len(vocab)
    else:
        raise PackageValidationError(
            "tokenizerJson model.vocab must be a non-empty JSON object or piece-score list"
        )
    if "added_tokens" in obj and obj["added_tokens"] is not None and not isinstance(obj["added_tokens"], list):
        raise PackageValidationError("tokenizerJson added_tokens must be a list when present")
    return str(model.get("type") or tokenizer_type), vocab_size


def _read_proto_varint(buf: bytes, pos: int, end: int, *, context: str) -> tuple[int, int]:
    val = 0
    shift = 0
    for _ in range(10):
        if pos >= end:
            raise PackageValidationError(f"Truncated protobuf varint in {context}")
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return val, pos
        shift += 7
    raise PackageValidationError(f"Overlong protobuf varint in {context}")


def _walk_proto_wire(buf: bytes, start: int, end: int, *, context: str) -> list[tuple[int, int, bytes]]:
    fields: list[tuple[int, int, bytes]] = []
    pos = start
    while pos < end:
        tag, pos = _read_proto_varint(buf, pos, end, context=context)
        field_num = tag >> 3
        wire_type = tag & 0x7
        if field_num <= 0:
            raise PackageValidationError(f"Invalid protobuf field number 0 in {context}")
        if wire_type == 0:
            _, pos = _read_proto_varint(buf, pos, end, context=context)
            fields.append((field_num, wire_type, b""))
        elif wire_type == 1:
            if pos + 8 > end:
                raise PackageValidationError(f"Truncated 64-bit protobuf field {field_num} in {context}")
            fields.append((field_num, wire_type, buf[pos : pos + 8]))
            pos += 8
        elif wire_type == 2:
            length, pos = _read_proto_varint(buf, pos, end, context=context)
            if length < 0 or pos + length > end:
                raise PackageValidationError(
                    f"Truncated length-delimited protobuf field {field_num} in {context}"
                )
            fields.append((field_num, wire_type, buf[pos : pos + length]))
            pos += length
        elif wire_type == 5:
            if pos + 4 > end:
                raise PackageValidationError(f"Truncated 32-bit protobuf field {field_num} in {context}")
            fields.append((field_num, wire_type, buf[pos : pos + 4]))
            pos += 4
        else:
            raise PackageValidationError(
                f"Invalid or unsupported protobuf wire type {wire_type} on field {field_num} in {context}"
            )
    return fields


def _inspect_sentencepiece_model_proto(raw_bytes: bytes) -> int:
    """Validate SentencePiece ModelProto wire framing and verify non-empty pieces."""
    fields = _walk_proto_wire(raw_bytes, 0, len(raw_bytes), context="spModel")
    pieces_count = 0
    for field_num, wire_type, payload in fields:
        if field_num == 1:
            if wire_type != 2 or not payload:
                raise PackageValidationError("Invalid SentencePiece pieces entry in spModel")
            sp_fields = _walk_proto_wire(payload, 0, len(payload), context="spModel.pieces")
            piece_payload = next(
                (p for fnum, wtype, p in sp_fields if fnum == 1 and wtype == 2),
                None,
            )
            if piece_payload is None:
                raise PackageValidationError("spModel SentencePiece entry missing piece text")
            try:
                piece_payload.decode("utf-8")
            except UnicodeDecodeError as exc:
                raise PackageValidationError(f"Invalid UTF-8 piece in spModel: {exc}") from exc
            pieces_count += 1
    if pieces_count == 0:
        raise PackageValidationError("spModel ModelProto contains zero SentencePiece pieces")
    return pieces_count


def _validate_input_bindings(raw_bindings: Any) -> dict[str, Any]:
    if not isinstance(raw_bindings, dict):
        raise PackageValidationError("contract.inputBindings must be a JSON object")
    allowed = {"input_ids", "attention_mask", "token_type_ids", "dtype"}
    unknown = set(raw_bindings.keys()) - allowed
    if unknown:
        raise PackageValidationError(
            f"contract.inputBindings contains unknown keys: {sorted(unknown)}"
        )

    if "input_ids" in raw_bindings:
        input_ids = raw_bindings["input_ids"]
        if not isinstance(input_ids, str) or not input_ids.strip():
            raise PackageValidationError("contract.inputBindings.input_ids must be a non-blank string")
    else:
        input_ids = "input_ids"

    attention_mask = raw_bindings.get("attention_mask")
    if attention_mask is not None:
        if not isinstance(attention_mask, str) or not attention_mask.strip():
            raise PackageValidationError(
                "contract.inputBindings.attention_mask must be a non-blank string or null"
            )
        if attention_mask == input_ids:
            raise PackageValidationError(
                "contract.inputBindings.attention_mask must differ from input_ids"
            )

    token_type_ids = raw_bindings.get("token_type_ids")
    if token_type_ids is not None:
        if not isinstance(token_type_ids, str) or not token_type_ids.strip():
            raise PackageValidationError(
                "contract.inputBindings.token_type_ids must be a non-blank string or null"
            )
        if token_type_ids in (input_ids, attention_mask):
            raise PackageValidationError(
                "contract.inputBindings.token_type_ids must differ from input_ids and attention_mask"
            )

    dtype = raw_bindings.get("dtype")
    if dtype is not None:
        if not isinstance(dtype, str) or dtype not in ALLOWED_INPUT_DTYPES:
            raise PackageValidationError(
                f"contract.inputBindings.dtype must be one of {sorted(ALLOWED_INPUT_DTYPES)}, got {dtype!r}"
            )

    return {
        "input_ids": input_ids,
        "attention_mask": attention_mask,
        "token_type_ids": token_type_ids,
        "dtype": dtype,
    }


def _validate_semantic_slot(
    manifest: dict[str, Any],
    read_file_bytes: Any,
    report: ValidationReport,
) -> None:
    schema_version = manifest["schemaVersion"]
    mode = manifest.get("mode") or MODE_FULL_DUAL_ENCODER
    files = manifest["files"]
    c = manifest["contract"]

    if schema_version == 1:
        v2_only_keys = {
            "tokenizerType",
            "maxSeqLen",
            "lowercase",
            "nfkcNormalize",
            "skipEnglishTranslation",
            "pooling",
            "inputBindings",
            "resizeMode",
            "addBos",
            "padTokenId",
        }
        present_v2 = sorted(k for k in v2_only_keys if k in c)
        if present_v2:
            raise PackageValidationError(
                f"v1 semantic contract does not allow v2 fields: {present_v2}"
            )
        required_keys = {"visualModel", "textModel", "vocab", "merges"}
        allowed_keys = required_keys | {"tokenizerConfig"}
        missing = required_keys - set(files.keys())
        if missing:
            raise PackageValidationError(f"semantic files missing required keys: {sorted(missing)}")
        extra = set(files.keys()) - allowed_keys
        if extra:
            raise PackageValidationError(f"semantic files contains unknown keys: {sorted(extra)}")
        tokenizer_type = TOKENIZER_BYTE_BPE
        pooling = "eos"
        image_size = _require_pos_int(c, "imageSize")
        seq_len = _require_pos_int(c, "contextLength", default=77)
        embedding_dim = _require_pos_int(c, "embeddingDim")
        _validate_float_vec3(c.get("mean", DEFAULT_CLIP_MEAN), name="mean")
        _validate_float_vec3(c.get("std", DEFAULT_CLIP_STD), name="std", positive_only=True)
        sot_id = _require_nonneg_int(c, "sotTokenId", default=49406)
        eot_id = _require_nonneg_int(c, "eotTokenId", default=49407)
        _require_bool(c, "l2Normalize", default=True)
        bindings = None
    else:
        tokenizer_type = c.get("tokenizerType", TOKENIZER_BYTE_BPE)
        if not isinstance(tokenizer_type, str) or tokenizer_type not in ALLOWED_TOKENIZER_TYPES:
            raise PackageValidationError(
                f"contract.tokenizerType must be one of {sorted(ALLOWED_TOKENIZER_TYPES)}, got {tokenizer_type!r}"
            )
        pooling = c.get("pooling", "eos")
        if not isinstance(pooling, str) or pooling not in ALLOWED_POOLING_MODES:
            raise PackageValidationError(
                f"contract.pooling must be one of {sorted(ALLOWED_POOLING_MODES)}, got {pooling!r}"
            )
        _require_bool(c, "lowercase", default=True)
        _require_bool(c, "nfkcNormalize", default=False)
        _require_bool(c, "skipEnglishTranslation", default=False)
        _require_bool(c, "l2Normalize", default=True)
        resize_mode = str(c.get("resizeMode", "center_crop")).strip().lower()
        if resize_mode not in ALLOWED_RESIZE_MODES:
            raise PackageValidationError(
                f"contract.resizeMode must be one of {sorted(ALLOWED_RESIZE_MODES)}, got {c.get('resizeMode')!r}"
            )
        if "addBos" in c and c["addBos"] is not None and not isinstance(c["addBos"], bool):
            raise PackageValidationError(f"contract.addBos must be a boolean or null, got {c['addBos']!r}")
        if "padTokenId" in c and c["padTokenId"] is not None:
            _require_nonneg_int(c, "padTokenId", default=0)
        embedding_dim = _require_pos_int(c, "embeddingDim")

        has_ctx = "contextLength" in c
        has_max = "maxSeqLen" in c
        if has_ctx and has_max:
            ctx_len = _require_pos_int(c, "contextLength")
            max_seq = _require_pos_int(c, "maxSeqLen")
            if max_seq > ctx_len:
                raise PackageValidationError(
                    f"contract.maxSeqLen={max_seq} cannot exceed contract.contextLength={ctx_len}"
                )
            seq_len = max_seq
        elif has_max:
            seq_len = _require_pos_int(c, "maxSeqLen")
        elif has_ctx:
            seq_len = _require_pos_int(c, "contextLength")
        else:
            seq_len = 77

        if mode == MODE_FULL_DUAL_ENCODER:
            image_size = _require_pos_int(c, "imageSize")
            _validate_float_vec3(c.get("mean", DEFAULT_CLIP_MEAN), name="mean")
            _validate_float_vec3(c.get("std", DEFAULT_CLIP_STD), name="std", positive_only=True)
        else:
            if "imageSize" in c and c["imageSize"] is not None:
                image_size = _require_pos_int(c, "imageSize")
            else:
                image_size = None

        sot_id = _require_nonneg_int(c, "sotTokenId", default=49406)
        eot_id = _require_nonneg_int(c, "eotTokenId", default=49407)
        bindings = _validate_input_bindings(c["inputBindings"]) if c.get("inputBindings") is not None else None

        if mode == MODE_FULL_DUAL_ENCODER and "visualModel" not in files:
            raise PackageValidationError("semantic full_dual_encoder requires 'visualModel' in files")
        if mode == MODE_TEXT_ONLY_COMPANION and "visualModel" in files:
            raise PackageValidationError("semantic text_only_companion forbids 'visualModel' in files")
        if "textModel" not in files:
            raise PackageValidationError("semantic files missing required key 'textModel'")

        base_keys = {"textModel", "tokenizerConfig"}
        if mode == MODE_FULL_DUAL_ENCODER:
            base_keys.add("visualModel")

        if tokenizer_type == TOKENIZER_BYTE_BPE:
            req_tok = {"vocab", "merges"}
            missing = req_tok - set(files.keys())
            if missing:
                raise PackageValidationError(
                    f"byte_bpe semantic files missing required keys: {sorted(missing)}"
                )
            allowed_keys = base_keys | req_tok
        elif tokenizer_type == TOKENIZER_WORDPIECE:
            tok_keys = {"vocabTxt", "tokenizerJson"}
            if not (tok_keys & set(files.keys())):
                raise PackageValidationError(
                    "wordpiece semantic files require at least one of 'vocabTxt' or 'tokenizerJson'"
                )
            allowed_keys = base_keys | tok_keys
        else:  # sentencepiece
            tok_keys = {"spModel", "tokenizerJson"}
            if not (tok_keys & set(files.keys())):
                raise PackageValidationError(
                    "sentencepiece semantic files require at least one of 'spModel' or 'tokenizerJson'"
                )
            allowed_keys = base_keys | tok_keys

        extra = set(files.keys()) - allowed_keys
        if extra:
            raise PackageValidationError(
                f"semantic files contains keys incompatible with mode={mode!r}, tokenizerType={tokenizer_type!r}: {sorted(extra)}"
            )

    # Validate tokenizer assets
    if tokenizer_type == TOKENIZER_BYTE_BPE:
        vocab_bytes = read_file_bytes(files["vocab"])
        _validate_text_asset_size(vocab_bytes, role="vocab")
        try:
            vocab = json.loads(vocab_bytes.decode("utf-8"))
        except Exception as exc:
            raise PackageValidationError(f"Invalid vocab JSON: {exc}") from exc
        if not isinstance(vocab, dict) or not vocab:
            raise PackageValidationError("semantic vocab must be a non-empty JSON object")
        vocab_ids: set[int] = set()
        for tok, tid in vocab.items():
            if not isinstance(tok, str) or not _is_strict_int(tid) or tid < 0:
                raise PackageValidationError(f"Invalid vocab entry {tok!r}: {tid!r}")
            vocab_ids.add(int(tid))
        if sot_id not in vocab_ids:
            raise PackageValidationError(f"contract.sotTokenId={sot_id} not present in vocab")
        if eot_id not in vocab_ids:
            raise PackageValidationError(f"contract.eotTokenId={eot_id} not present in vocab")

        merges_bytes = read_file_bytes(files["merges"])
        _validate_text_asset_size(merges_bytes, role="merges")
        try:
            merges_text = merges_bytes.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise PackageValidationError(f"Invalid UTF-8 in merges: {exc}") from exc
        merge_pairs = [
            ln for ln in merges_text.splitlines() if ln.strip() and not ln.lstrip().startswith("#")
        ]
        if not merge_pairs:
            raise PackageValidationError("semantic merges file contains no merge rules")
        report.assets["vocab_size"] = len(vocab)
        report.assets["merges_count"] = len(merge_pairs)

    if "vocabTxt" in files:
        vtxt_bytes = read_file_bytes(files["vocabTxt"])
        _validate_text_asset_size(vtxt_bytes, role="vocabTxt")
        vtxt_lines = _parse_vocab_txt_lines(vtxt_bytes)
        report.assets["vocab_txt_size"] = len(vtxt_lines)

    if "tokenizerJson" in files:
        tj_bytes = read_file_bytes(files["tokenizerJson"])
        _validate_text_asset_size(tj_bytes, role="tokenizerJson")
        tj_type, tj_vocab_size = _parse_tokenizer_json(tj_bytes, tokenizer_type=tokenizer_type)
        report.assets["tokenizer_json_type"] = tj_type
        report.assets["tokenizer_json_vocab_size"] = tj_vocab_size

    if "spModel" in files:
        sp_bytes = read_file_bytes(files["spModel"])
        _validate_text_asset_size(sp_bytes, role="spModel")
        pieces_count = _inspect_sentencepiece_model_proto(sp_bytes)
        report.assets["sp_model_pieces"] = pieces_count

    if "tokenizerConfig" in files:
        tok_bytes = read_file_bytes(files["tokenizerConfig"])
        _validate_text_asset_size(tok_bytes, role="tokenizerConfig")
        try:
            tok_cfg = json.loads(tok_bytes.decode("utf-8"))
        except Exception as exc:
            raise PackageValidationError(f"Invalid tokenizerConfig JSON: {exc}") from exc
        if not isinstance(tok_cfg, dict):
            raise PackageValidationError("tokenizerConfig must be a JSON object")

    # Visual ONNX (only when mode == full_dual_encoder)
    if mode == MODE_FULL_DUAL_ENCODER:
        assert image_size is not None
        vis_summary = inspect_onnx_bytes(read_file_bytes(files["visualModel"]), label=files["visualModel"])
        if len(vis_summary.inputs) != 1 or len(vis_summary.outputs) != 1:
            raise PackageValidationError(
                f"semantic visualModel must have 1 input and 1 output, got {len(vis_summary.inputs)}/{len(vis_summary.outputs)}"
            )
        vis_in = vis_summary.inputs[0]
        vis_out = vis_summary.outputs[0]
        if vis_in.dtype != "FLOAT" or len(vis_in.dims) != 4:
            raise PackageValidationError(f"semantic visualModel input must be rank-4 FLOAT NCHW, got {vis_in}")
        _check_static_dim(vis_in.dims[1], 3, context="visualModel input channels")
        _check_static_dim(vis_in.dims[2], image_size, context="visualModel input height")
        _check_static_dim(vis_in.dims[3], image_size, context="visualModel input width")
        if vis_out.dtype != "FLOAT" or len(vis_out.dims) not in (2, 3):
            raise PackageValidationError(f"semantic visualModel output must be rank-2/3 FLOAT, got {vis_out}")
        _check_static_dim(vis_out.dims[-1], embedding_dim, context="visualModel output embeddingDim")
        report.models["visualModel"] = vis_summary.to_dict()

    # Text ONNX
    txt_summary = inspect_onnx_bytes(read_file_bytes(files["textModel"]), label=files["textModel"])
    if schema_version == 1:
        if len(txt_summary.inputs) != 1 or len(txt_summary.outputs) != 1:
            raise PackageValidationError(
                f"semantic textModel must have 1 input and 1 output, got {len(txt_summary.inputs)}/{len(txt_summary.outputs)}"
            )
        txt_in = txt_summary.inputs[0]
        txt_out = txt_summary.outputs[0]
        if txt_in.dtype not in ("INT64", "INT32") or len(txt_in.dims) != 2:
            raise PackageValidationError(f"semantic textModel input must be rank-2 INT64/INT32, got {txt_in}")
        _check_static_dim(txt_in.dims[1], seq_len, context="textModel input contextLength")
        if txt_out.dtype != "FLOAT" or len(txt_out.dims) != 2:
            raise PackageValidationError(f"semantic textModel output must be rank-2 FLOAT, got {txt_out}")
        _check_static_dim(txt_out.dims[-1], embedding_dim, context="textModel output embeddingDim")
    else:
        if not (1 <= len(txt_summary.inputs) <= 3):
            raise PackageValidationError(
                f"v2 semantic textModel must have 1..3 inputs, got {len(txt_summary.inputs)}"
            )
        if len(txt_summary.outputs) < 1:
            raise PackageValidationError("v2 semantic textModel must have at least 1 output")

        expected_onnx_dtype = bindings["dtype"].upper() if (bindings and bindings["dtype"]) else None
        model_input_names: list[str] = []
        for txt_in in txt_summary.inputs:
            if txt_in.dtype not in ("INT64", "INT32") or len(txt_in.dims) != 2:
                raise PackageValidationError(
                    f"v2 semantic textModel input {txt_in.name!r} must be rank-2 INT64/INT32, got {txt_in}"
                )
            if expected_onnx_dtype is not None and txt_in.dtype != expected_onnx_dtype:
                raise PackageValidationError(
                    f"v2 semantic textModel input {txt_in.name!r} dtype {txt_in.dtype} != inputBindings.dtype {expected_onnx_dtype}"
                )
            _check_static_dim(txt_in.dims[1], seq_len, context=f"textModel input {txt_in.name!r} maxSeqLen")
            model_input_names.append(txt_in.name)

        if len(set(model_input_names)) != len(model_input_names):
            raise PackageValidationError(f"Duplicate input tensor names in textModel: {model_input_names}")

        model_input_set = set(model_input_names)
        if bindings is not None:
            bound_names = {
                n
                for n in (bindings["input_ids"], bindings["attention_mask"], bindings["token_type_ids"])
                if n is not None
            }
            missing_in_model = bound_names - model_input_set
            if missing_in_model:
                raise PackageValidationError(
                    f"contract.inputBindings references tensor(s) absent from textModel: {sorted(missing_in_model)}"
                )
            unbound_in_model = model_input_set - bound_names
            if unbound_in_model:
                raise PackageValidationError(
                    f"textModel input(s) not bound by contract.inputBindings: {sorted(unbound_in_model)}"
                )
        elif len(txt_summary.inputs) > 1:
            raise PackageValidationError(
                f"v2 semantic textModel has {len(txt_summary.inputs)} inputs; contract.inputBindings is required"
            )

        txt_out = txt_summary.outputs[0]
        if txt_out.dtype != "FLOAT" or len(txt_out.dims) not in (2, 3):
            raise PackageValidationError(
                f"v2 semantic textModel primary output must be rank-2 or rank-3 FLOAT, got {txt_out}"
            )
        _check_static_dim(txt_out.dims[-1], embedding_dim, context="textModel output embeddingDim")

    report.models["textModel"] = txt_summary.to_dict()


def _parse_multilabel_tag_count(raw_bytes: bytes) -> int:
    try:
        text = raw_bytes.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise PackageValidationError(f"Invalid UTF-8 in tags file: {exc}") from exc
    lines = [ln for ln in text.replace("\r\n", "\n").replace("\r", "\n").split("\n") if ln.strip()]
    if not lines:
        raise PackageValidationError("multilabel_tagger_onnx tags file is empty")
    first_low = lines[0].strip().lower()
    has_header = first_low.startswith("tag_id,") or first_low == "tag_id,name,category,count"
    count = len(lines) - 1 if has_header else len(lines)
    if count <= 0:
        raise PackageValidationError("multilabel_tagger_onnx tags file contains no tag entries")
    return count


def _validate_scene_slot(
    manifest: dict[str, Any],
    read_file_bytes: Any,
    report: ValidationReport,
) -> None:
    files = manifest["files"]
    arch = manifest["architectureFamily"]
    c = manifest["contract"]

    if arch == "multilabel_tagger_onnx":
        allowed_keys = {"model", "tags", "labels", "tagTranslations"}
        if "model" not in files:
            raise PackageValidationError("multilabel_tagger_onnx files missing required key 'model'")
        if "tags" not in files and "labels" not in files:
            raise PackageValidationError("multilabel_tagger_onnx files require 'tags' or 'labels'")
        extra = set(files.keys()) - allowed_keys
        if extra:
            raise PackageValidationError(f"multilabel_tagger_onnx files contains unknown keys: {sorted(extra)}")

        img_sz = _require_pos_int(c, "imageSize", default=448)
        color_order = str(c.get("colorOrder", "bgr")).strip().lower()
        if color_order not in ALLOWED_COLOR_ORDERS:
            raise PackageValidationError(f"contract.colorOrder must be rgb/bgr, got {c.get('colorOrder')!r}")
        scale = c.get("scale", 1.0)
        if isinstance(scale, bool) or not isinstance(scale, (int, float)) or not math.isfinite(scale) or scale <= 0:
            raise PackageValidationError(f"contract.scale must be positive finite number, got {scale!r}")
        if c.get("mean") is not None:
            _validate_float_vec3(c["mean"], name="mean")
        if c.get("std") is not None:
            _validate_float_vec3(c["std"], name="std", positive_only=True)
        layout = str(c.get("layout", "auto")).strip().lower()
        if layout not in ALLOWED_TAGGER_LAYOUTS:
            raise PackageValidationError(f"contract.layout must be auto/nhwc/nchw, got {c.get('layout')!r}")
        if c.get("applySigmoid") is not None and not isinstance(c["applySigmoid"], bool):
            raise PackageValidationError("contract.applySigmoid must be bool or null")
        for tk in ("generalThreshold", "characterThreshold"):
            if tk in c and c[tk] is not None:
                tv = c[tk]
                if isinstance(tv, bool) or not isinstance(tv, (int, float)) or not (0.0 < float(tv) < 1.0):
                    raise PackageValidationError(f"contract.{tk} must be in (0, 1), got {tv!r}")
        _require_pos_int(c, "maxTags", default=32)
        _require_bool(c, "includeRating", default=True)

        tags_key = "tags" if "tags" in files else "labels"
        tags_bytes = read_file_bytes(files[tags_key])
        _validate_text_asset_size(tags_bytes, role=tags_key)
        tag_count = _parse_multilabel_tag_count(tags_bytes)
        report.assets["tags_count"] = tag_count

        if "tagTranslations" in files:
            tr_bytes = read_file_bytes(files["tagTranslations"])
            _validate_text_asset_size(tr_bytes, role="tagTranslations")
            try:
                tr_text = tr_bytes.decode("utf-8")
            except UnicodeDecodeError as exc:
                raise PackageValidationError(f"Invalid UTF-8 in tagTranslations: {exc}") from exc
            if not tr_text.strip():
                raise PackageValidationError("tagTranslations file is empty")

        summary = inspect_onnx_bytes(read_file_bytes(files["model"]), label=files["model"])
        if len(summary.inputs) != 1 or len(summary.outputs) != 1:
            raise PackageValidationError("multilabel_tagger_onnx model must have 1 input and 1 output")
        inp, out = summary.inputs[0], summary.outputs[0]
        if inp.dtype != "FLOAT" or len(inp.dims) != 4:
            raise PackageValidationError(f"multilabel_tagger_onnx input must be rank-4 FLOAT, got {inp}")
        is_nhwc = (
            layout == "nhwc"
            or (layout == "auto" and inp.dims[3] == 3 and inp.dims[1] != 3)
        )
        if is_nhwc:
            _check_static_dim(inp.dims[1], img_sz, context="tagger input height")
            _check_static_dim(inp.dims[2], img_sz, context="tagger input width")
            _check_static_dim(inp.dims[3], 3, context="tagger input channels")
        else:
            _check_static_dim(inp.dims[1], 3, context="tagger input channels")
            _check_static_dim(inp.dims[2], img_sz, context="tagger input height")
            _check_static_dim(inp.dims[3], img_sz, context="tagger input width")
        if out.dtype != "FLOAT" or len(out.dims) != 2:
            raise PackageValidationError(f"multilabel_tagger_onnx output must be rank-2 FLOAT, got {out}")
        _check_static_dim(out.dims[1], tag_count, context="tagger output numTags")
        report.models["model"] = summary.to_dict()
        return

    required_keys = {"model", "labels"}
    if set(files.keys()) != required_keys:
        raise PackageValidationError(
            f"scene files must contain exactly {sorted(required_keys)}, got {sorted(files.keys())}"
        )

    width = _require_pos_int(c, "inputWidth")
    height = _require_pos_int(c, "inputHeight")
    num_classes = _require_pos_int(c, "numClasses")
    _validate_float_vec3(c.get("normalizeMean", [0.0, 0.0, 0.0]), name="normalizeMean")
    _validate_float_vec3(c.get("normalizeStd", [1.0, 1.0, 1.0]), name="normalizeStd", positive_only=True)
    _require_bool(c, "bgrToRgb", default=False)
    _require_bool(c, "cropToSquare", default=True)
    has_bg = _require_bool(c, "hasBackgroundClass", default=False)

    labels_bytes = read_file_bytes(files["labels"])
    _validate_text_asset_size(labels_bytes, role="labels")
    labels = _parse_scene_labels_lines(labels_bytes)
    if not has_bg:
        if num_classes != len(labels):
            raise PackageValidationError(
                f"scene numClasses={num_classes} must equal labels count {len(labels)} when hasBackgroundClass=false"
            )
    else:
        if num_classes not in (len(labels), len(labels) + 1):
            raise PackageValidationError(
                f"scene numClasses={num_classes} must equal labels count ({len(labels)}) or labels+1 ({len(labels) + 1}) when hasBackgroundClass=true"
            )
    report.assets["labels_count"] = len(labels)

    model_bytes = read_file_bytes(files["model"])
    if arch == "image_classifier_onnx":
        summary = inspect_onnx_bytes(model_bytes, label=files["model"])
        if len(summary.inputs) != 1 or len(summary.outputs) != 1:
            raise PackageValidationError("scene ONNX model must have 1 input and 1 output")
        inp, out = summary.inputs[0], summary.outputs[0]
        if inp.dtype not in ("FLOAT", "UINT8") or len(inp.dims) != 4:
            raise PackageValidationError(f"scene ONNX input must be rank-4 FLOAT/UINT8 NCHW, got {inp}")
        _check_static_dim(inp.dims[1], 3, context="scene ONNX input channels")
        _check_static_dim(inp.dims[2], height, context="scene ONNX inputHeight")
        _check_static_dim(inp.dims[3], width, context="scene ONNX inputWidth")
        if out.dtype != "FLOAT" or len(out.dims) != 2:
            raise PackageValidationError(f"scene ONNX output must be rank-2 FLOAT, got {out}")
        _check_static_dim(out.dims[1], num_classes, context="scene ONNX numClasses")
        report.models["model"] = summary.to_dict()
    else:
        tfl = inspect_tflite_bytes(model_bytes, label=files["model"])
        if len(tfl.inputs) != 1 or len(tfl.outputs) != 1:
            raise PackageValidationError("scene TFLite model must have 1 input and 1 output")
        inp, out = tfl.inputs[0], tfl.outputs[0]
        if inp.dtype not in ("FLOAT32", "UINT8") or len(inp.dims) != 4:
            raise PackageValidationError(f"scene TFLite input must be rank-4 FLOAT32/UINT8 NHWC, got {inp}")
        _check_static_dim(inp.dims[0], 1, context="scene TFLite batch")
        _check_static_dim(inp.dims[1], height, context="scene TFLite inputHeight")
        _check_static_dim(inp.dims[2], width, context="scene TFLite inputWidth")
        _check_static_dim(inp.dims[3], 3, context="scene TFLite channels")
        if out.dtype != "FLOAT32" or len(out.dims) != 2:
            raise PackageValidationError(f"scene TFLite output must be rank-2 FLOAT32, got {out}")
        _check_static_dim(out.dims[1], num_classes, context="scene TFLite numClasses")
        report.models["model"] = tfl.to_dict()


def _validate_face_slot(
    manifest: dict[str, Any],
    read_file_bytes: Any,
    report: ValidationReport,
) -> None:
    files = manifest["files"]
    required_keys = {"detectorModel", "recognizerModel"}
    if set(files.keys()) != required_keys:
        raise PackageValidationError(
            f"face files must contain exactly {sorted(required_keys)}, got {sorted(files.keys())}"
        )

    c = manifest["contract"]
    det_size = _require_pos_int(c, "detInputSize", default=640)
    rec_size = _require_pos_int(c, "recInputSize", default=112)
    embedding_dim = _require_pos_int(c, "embeddingDim", default=512)
    supports_kps = _require_bool(c, "supportsFivePointLandmarks", default=True)
    if not supports_kps:
        raise PackageValidationError("scrfd_arcface_onnx requires contract.supportsFivePointLandmarks=true")

    strides = c.get("scrfdStrides", [8, 16, 32])
    if (
        not isinstance(strides, list)
        or not strides
        or any(not _is_strict_int(s) or s <= 0 for s in strides)
        or len(set(strides)) != len(strides)
    ):
        raise PackageValidationError(f"contract.scrfdStrides must be unique positive ints, got {strides!r}")
    if any(det_size % s != 0 for s in strides):
        raise PackageValidationError(
            f"contract.detInputSize={det_size} must be divisible by all scrfdStrides={strides}"
        )
    num_anchors = _require_pos_int(c, "scrfdNumAnchors", default=2)
    rec_color_order = str(c.get("recColorOrder", "rgb")).strip().lower()
    if rec_color_order not in ALLOWED_COLOR_ORDERS:
        raise PackageValidationError(
            f"contract.recColorOrder must be rgb/bgr, got {c.get('recColorOrder')!r}"
        )

    det_summary = inspect_onnx_bytes(read_file_bytes(files["detectorModel"]), label=files["detectorModel"])
    if len(det_summary.inputs) != 1:
        raise PackageValidationError("face detectorModel must have exactly 1 input")
    det_in = det_summary.inputs[0]
    if det_in.dtype != "FLOAT" or len(det_in.dims) != 4:
        raise PackageValidationError(f"face detectorModel input must be rank-4 FLOAT NCHW, got {det_in}")
    _check_static_dim(det_in.dims[0], 1, context="face detector batch")
    _check_static_dim(det_in.dims[1], 3, context="face detector channels")
    _check_static_dim(det_in.dims[2], det_size, context="face detector height")
    _check_static_dim(det_in.dims[3], det_size, context="face detector width")

    expected_outputs = 3 * len(strides)
    if len(det_summary.outputs) != expected_outputs:
        raise PackageValidationError(
            f"face detectorModel expected {expected_outputs} outputs (3 * {len(strides)} strides), got {len(det_summary.outputs)}"
        )

    expected_n_set = {(det_size // s) ** 2 * num_anchors for s in strides}
    by_channels: dict[int, list[int | str | None]] = {1: [], 4: [], 10: []}
    for out in det_summary.outputs:
        if out.dtype != "FLOAT" or len(out.dims) not in (2, 3):
            raise PackageValidationError(f"face detector output {out.name!r} must be rank-2/3 FLOAT, got {out}")
        if len(out.dims) == 3:
            _check_static_dim(out.dims[0], 1, context=f"face detector output {out.name!r} batch")
            n_dim, c_dim = out.dims[1], out.dims[2]
        else:
            n_dim, c_dim = out.dims[0], out.dims[1]
        if not _is_strict_int(c_dim) or c_dim not in by_channels:
            raise PackageValidationError(
                f"face detector output {out.name!r} trailing channel dim must be 1, 4, or 10; got {c_dim!r}"
            )
        by_channels[int(c_dim)].append(n_dim)

    for ch, n_dims in by_channels.items():
        if len(n_dims) != len(strides):
            raise PackageValidationError(
                f"face detector outputs for C={ch} count={len(n_dims)} != {len(strides)}"
            )
        if all(_is_strict_int(n) for n in n_dims):
            if set(int(n) for n in n_dims) != expected_n_set:
                raise PackageValidationError(
                    f"face detector outputs for C={ch} anchor counts {sorted(n_dims)} != expected {sorted(expected_n_set)}"
                )

    rec_summary = inspect_onnx_bytes(read_file_bytes(files["recognizerModel"]), label=files["recognizerModel"])
    if len(rec_summary.inputs) != 1 or len(rec_summary.outputs) != 1:
        raise PackageValidationError("face recognizerModel must have 1 input and 1 output")
    rec_in = rec_summary.inputs[0]
    rec_out = rec_summary.outputs[0]
    if rec_in.dtype != "FLOAT" or len(rec_in.dims) != 4:
        raise PackageValidationError(f"face recognizerModel input must be rank-4 FLOAT NCHW, got {rec_in}")
    _check_static_dim(rec_in.dims[1], 3, context="face recognizer channels")
    _check_static_dim(rec_in.dims[2], rec_size, context="face recognizer height")
    _check_static_dim(rec_in.dims[3], rec_size, context="face recognizer width")
    if rec_out.dtype != "FLOAT" or len(rec_out.dims) not in (1, 2):
        raise PackageValidationError(f"face recognizerModel output must be rank-1/2 FLOAT, got {rec_out}")
    _check_static_dim(rec_out.dims[-1], embedding_dim, context="face recognizer embeddingDim")

    report.models["detectorModel"] = det_summary.to_dict()
    report.models["recognizerModel"] = rec_summary.to_dict()


def _validate_ocr_slot(
    manifest: dict[str, Any],
    read_file_bytes: Any,
    report: ValidationReport,
) -> None:
    files = manifest["files"]
    required_keys = {"detectorModel", "recognizerModel", "dictionary"}
    allowed_keys = required_keys | {"detectorConfig", "recognizerConfig"}
    missing = required_keys - set(files.keys())
    if missing:
        raise PackageValidationError(f"ocr files missing required keys: {sorted(missing)}")
    extra = set(files.keys()) - allowed_keys
    if extra:
        raise PackageValidationError(f"ocr files contains unknown keys: {sorted(extra)}")

    c = manifest["contract"]
    det_max_side = _require_pos_int(c, "detMaxSide", default=960)
    if det_max_side % 32 != 0:
        raise PackageValidationError(f"contract.detMaxSide={det_max_side} must be a multiple of 32")
    _validate_float_vec3(c.get("detMean", DEFAULT_OCR_MEAN), name="detMean")
    _validate_float_vec3(c.get("detStd", DEFAULT_OCR_STD), name="detStd", positive_only=True)
    rec_h = _require_pos_int(c, "recInputHeight", default=48)
    _require_pos_int(c, "recMaxWidth", default=1280)
    blank_idx = _require_nonneg_int(c, "blankIndex", default=0)
    dict_size = _require_pos_int(c, "dictSize")

    dict_bytes = read_file_bytes(files["dictionary"])
    _validate_text_asset_size(dict_bytes, role="dictionary")
    dict_lines = _parse_ocr_dictionary_lines(dict_bytes)
    if len(dict_lines) != dict_size:
        raise PackageValidationError(
            f"ocr contract.dictSize={dict_size} does not match parsed dictionary line count {len(dict_lines)}"
        )
    report.assets["dict_lines"] = len(dict_lines)

    for opt_key in ("detectorConfig", "recognizerConfig"):
        if opt_key in files:
            cfg_bytes = read_file_bytes(files[opt_key])
            _validate_text_asset_size(cfg_bytes, role=opt_key)
            try:
                cfg_text = cfg_bytes.decode("utf-8")
            except UnicodeDecodeError as exc:
                raise PackageValidationError(f"Invalid UTF-8 in {opt_key}: {exc}") from exc
            if not cfg_text.strip():
                raise PackageValidationError(f"Empty {opt_key}")

    det_summary = inspect_onnx_bytes(read_file_bytes(files["detectorModel"]), label=files["detectorModel"])
    if len(det_summary.inputs) != 1 or len(det_summary.outputs) != 1:
        raise PackageValidationError("ocr detectorModel must have 1 input and 1 output")
    det_in, det_out = det_summary.inputs[0], det_summary.outputs[0]
    if det_in.dtype != "FLOAT" or len(det_in.dims) != 4:
        raise PackageValidationError(f"ocr detectorModel input must be rank-4 FLOAT NCHW, got {det_in}")
    _check_static_dim(det_in.dims[1], 3, context="ocr detector channels")
    for axis_name, dim in (("height", det_in.dims[2]), ("width", det_in.dims[3])):
        if _is_strict_int(dim) and dim % 32 != 0:
            raise PackageValidationError(f"ocr detector static {axis_name}={dim} must be a multiple of 32")
    if det_out.dtype != "FLOAT" or len(det_out.dims) != 4:
        raise PackageValidationError(f"ocr detectorModel output must be rank-4 FLOAT, got {det_out}")
    # Note: PP-OCRv6_small_det_infer emits symbolic channel dim in static protobuf;
    # accept dim == 1 OR dynamic/symbolic dim, reject concrete int != 1.
    _check_static_dim(det_out.dims[1], 1, context="ocr detector output channels")

    rec_summary = inspect_onnx_bytes(read_file_bytes(files["recognizerModel"]), label=files["recognizerModel"])
    if len(rec_summary.inputs) != 1 or len(rec_summary.outputs) != 1:
        raise PackageValidationError("ocr recognizerModel must have 1 input and 1 output")
    rec_in, rec_out = rec_summary.inputs[0], rec_summary.outputs[0]
    if rec_in.dtype != "FLOAT" or len(rec_in.dims) != 4:
        raise PackageValidationError(f"ocr recognizerModel input must be rank-4 FLOAT NCHW, got {rec_in}")
    _check_static_dim(rec_in.dims[1], 3, context="ocr recognizer channels")
    _check_static_dim(rec_in.dims[2], rec_h, context="ocr recognizer recInputHeight")
    if rec_out.dtype != "FLOAT" or len(rec_out.dims) != 3:
        raise PackageValidationError(f"ocr recognizerModel output must be rank-3 FLOAT [B, T, V], got {rec_out}")
    vocab_dim = rec_out.dims[2]
    if _is_strict_int(vocab_dim):
        if vocab_dim < dict_size + 1:
            raise PackageValidationError(
                f"ocr recognizer vocab dim V={vocab_dim} < dictSize + 1 ({dict_size + 1})"
            )
        if blank_idx >= vocab_dim:
            raise PackageValidationError(
                f"ocr blankIndex={blank_idx} >= recognizer vocab dim V={vocab_dim}"
            )

    report.models["detectorModel"] = det_summary.to_dict()
    report.models["recognizerModel"] = rec_summary.to_dict()


def validate_manifest_and_assets(
    manifest_raw: Any,
    read_file_bytes: Any,
    *,
    zip_path: str = "<memory>",
    entry_count: int = 0,
    total_uncompressed_bytes: int = 0,
) -> ValidationReport:
    """Validate manifest schema and all slot contracts/binaries via a file-byte reader callback."""
    manifest = validate_manifest_schema(manifest_raw)
    report = ValidationReport(
        zip_path=zip_path,
        manifest=manifest,
        entry_count=entry_count,
        total_uncompressed_bytes=total_uncompressed_bytes,
    )
    slot = manifest["slotId"]
    if slot == "semantic":
        _validate_semantic_slot(manifest, read_file_bytes, report)
    elif slot == "scene":
        _validate_scene_slot(manifest, read_file_bytes, report)
    elif slot == "face":
        _validate_face_slot(manifest, read_file_bytes, report)
    elif slot == "ocr":
        _validate_ocr_slot(manifest, read_file_bytes, report)
    else:
        raise PackageValidationError(f"Unsupported slotId: {slot!r}")
    return report


def _run_ort_dummy_inference(
    manifest: dict[str, Any],
    read_file_bytes: Any,
) -> dict[str, Any]:
    """Run ONNX Runtime dummy inference on every ONNX model in the package."""
    try:
        import onnxruntime as ort
    except ImportError as exc:
        raise PackageValidationError(
            f"--verify-ort requested, but onnxruntime is not installed: {exc}"
        ) from exc

    def create_session(onnx_bytes: bytes) -> Any:
        opts = ort.SessionOptions()
        return ort.InferenceSession(onnx_bytes, sess_options=opts, providers=["CPUExecutionProvider"])

    slot = manifest["slotId"]
    c = manifest["contract"]
    files = manifest["files"]
    outputs_info: dict[str, Any] = {}

    if slot == "semantic":
        schema_version = manifest["schemaVersion"]
        mode = manifest.get("mode") or MODE_FULL_DUAL_ENCODER
        seq_len = int(c.get("maxSeqLen", c.get("contextLength", 77)))
        emb_dim = int(c["embeddingDim"])

        if mode == MODE_FULL_DUAL_ENCODER and "visualModel" in files:
            img_sz = int(c["imageSize"])
            vis_sess = create_session(read_file_bytes(files["visualModel"]))
            vis_in = vis_sess.get_inputs()[0]
            vis_res = vis_sess.run(None, {vis_in.name: np.zeros((1, 3, img_sz, img_sz), dtype=np.float32)})
            vis_shape = list(vis_res[0].shape)
            if len(vis_shape) not in (2, 3) or vis_shape[-1] != emb_dim:
                raise PackageValidationError(
                    f"ORT visualModel dummy output shape {vis_shape} != expected embeddingDim {emb_dim}"
                )
            outputs_info["visualModel"] = vis_shape

        txt_sess = create_session(read_file_bytes(files["textModel"]))
        sess_inputs = {inp.name: inp for inp in txt_sess.get_inputs()}
        if not (1 <= len(sess_inputs) <= 3):
            raise PackageValidationError(
                f"ORT textModel expected 1..3 inputs, got {len(sess_inputs)}"
            )

        bindings = c.get("inputBindings")
        if bindings is not None:
            id_name = bindings.get("input_ids", "input_ids")
            mask_name = bindings.get("attention_mask")
            type_name = bindings.get("token_type_ids")
            bound_set = {n for n in (id_name, mask_name, type_name) if n is not None}
            if set(sess_inputs.keys()) != bound_set:
                raise PackageValidationError(
                    f"ORT textModel inputs {sorted(sess_inputs.keys())} do not match inputBindings {sorted(bound_set)}"
                )
        else:
            if len(sess_inputs) != 1:
                raise PackageValidationError(
                    f"ORT textModel has {len(sess_inputs)} inputs; inputBindings is required"
                )
            id_name = next(iter(sess_inputs.keys()))
            mask_name = None
            type_name = None

        def _ort_int_dtype(inp: Any) -> Any:
            return np.int32 if "int32" in str(getattr(inp, "type", "")).lower() else np.int64

        ids_arr = np.zeros((1, seq_len), dtype=_ort_int_dtype(sess_inputs[id_name]))
        if c.get("tokenizerType", TOKENIZER_BYTE_BPE) == TOKENIZER_BYTE_BPE:
            ids_arr[0, 0] = int(c.get("sotTokenId", 49406))
            if seq_len > 1:
                ids_arr[0, 1] = int(c.get("eotTokenId", 49407))
        else:
            pad_tok = c.get("padTokenId")
            if pad_tok is not None and int(pad_tok) >= 0:
                ids_arr.fill(int(pad_tok))
            sot_tok = int(c.get("sotTokenId", 0))
            eot_tok = int(c.get("eotTokenId", 2))
            ids_arr[0, 0] = sot_tok
            if seq_len > 1:
                ids_arr[0, 1] = eot_tok

        feed: dict[str, np.ndarray] = {id_name: ids_arr}
        if mask_name is not None:
            mask_arr = np.zeros((1, seq_len), dtype=_ort_int_dtype(sess_inputs[mask_name]))
            mask_arr[0, : min(2, seq_len)] = 1
            feed[mask_name] = mask_arr
        if type_name is not None:
            feed[type_name] = np.zeros((1, seq_len), dtype=_ort_int_dtype(sess_inputs[type_name]))

        txt_res = txt_sess.run(None, feed)
        txt_shape = list(txt_res[0].shape)
        allowed_ranks = (2,) if schema_version == 1 else (2, 3)
        if len(txt_shape) not in allowed_ranks or txt_shape[-1] != emb_dim:
            raise PackageValidationError(
                f"ORT textModel dummy output shape {txt_shape} incompatible with embeddingDim {emb_dim}"
            )
        if not np.all(np.isfinite(txt_res[0])):
            raise PackageValidationError("ORT textModel dummy output contains non-finite values")
        outputs_info["textModel"] = txt_shape

    elif slot == "scene":
        if manifest["architectureFamily"] == "multilabel_tagger_onnx":
            img_sz = int(c.get("imageSize", 448))
            layout = str(c.get("layout", "auto")).strip().lower()
            tags_key = "tags" if "tags" in files else "labels"
            tag_count = _parse_multilabel_tag_count(read_file_bytes(files[tags_key]))
            sess = create_session(read_file_bytes(files["model"]))
            inp = sess.get_inputs()[0]
            shp = list(inp.shape or [])
            is_nhwc = (
                layout == "nhwc"
                or (layout == "auto" and len(shp) == 4 and shp[3] == 3 and shp[1] != 3)
            )
            dummy_shape = (1, img_sz, img_sz, 3) if is_nhwc else (1, 3, img_sz, img_sz)
            res = sess.run(None, {inp.name: np.zeros(dummy_shape, dtype=np.float32)})
            shape = list(res[0].shape)
            if shape != [1, tag_count]:
                raise PackageValidationError(f"ORT tagger output shape {shape} != [1, {tag_count}]")
            outputs_info["model"] = shape
        elif manifest["runtime"] == "onnx":
            w = int(c["inputWidth"])
            h = int(c["inputHeight"])
            num_classes = int(c["numClasses"])
            sess = create_session(read_file_bytes(files["model"]))
            inp = sess.get_inputs()[0]
            dtype = np.uint8 if "uint8" in inp.type.lower() else np.float32
            res = sess.run(None, {inp.name: np.zeros((1, 3, h, w), dtype=dtype)})
            shape = list(res[0].shape)
            if shape != [1, num_classes]:
                raise PackageValidationError(f"ORT scene output shape {shape} != [1, {num_classes}]")
            outputs_info["model"] = shape

    elif slot == "face":
        det_sz = int(c.get("detInputSize", 640))
        rec_sz = int(c.get("recInputSize", 112))
        emb_dim = int(c.get("embeddingDim", 512))
        strides = c.get("scrfdStrides", [8, 16, 32])
        num_anchors = int(c.get("scrfdNumAnchors", 2))

        det_sess = create_session(read_file_bytes(files["detectorModel"]))
        det_in = det_sess.get_inputs()[0]
        det_res = det_sess.run(None, {det_in.name: np.zeros((1, 3, det_sz, det_sz), dtype=np.float32)})
        det_shapes = [list(r.shape) for r in det_res]
        expected_n = {(det_sz // s) ** 2 * num_anchors for s in strides}
        for shp in det_shapes:
            n_val = shp[1] if len(shp) == 3 else shp[0]
            if n_val not in expected_n:
                raise PackageValidationError(f"ORT face detector anchor count {n_val} not in {sorted(expected_n)}")

        rec_sess = create_session(read_file_bytes(files["recognizerModel"]))
        rec_in = rec_sess.get_inputs()[0]
        rec_res = rec_sess.run(None, {rec_in.name: np.zeros((1, 3, rec_sz, rec_sz), dtype=np.float32)})
        rec_shape = list(rec_res[0].shape)
        if rec_shape[-1] != emb_dim:
            raise PackageValidationError(f"ORT face recognizer output shape {rec_shape} != embeddingDim {emb_dim}")
        outputs_info["detectorModel"] = det_shapes
        outputs_info["recognizerModel"] = rec_shape

    elif slot == "ocr":
        rec_h = int(c.get("recInputHeight", 48))
        dict_size = int(c["dictSize"])

        det_sess = create_session(read_file_bytes(files["detectorModel"]))
        det_in = det_sess.get_inputs()[0]
        det_res = det_sess.run(None, {det_in.name: np.zeros((1, 3, 64, 64), dtype=np.float32)})
        det_shape = list(det_res[0].shape)
        if len(det_shape) != 4 or det_shape[1] != 1:
            raise PackageValidationError(f"ORT ocr detector output shape {det_shape} must be [B, 1, H, W]")

        rec_sess = create_session(read_file_bytes(files["recognizerModel"]))
        rec_in = rec_sess.get_inputs()[0]
        rec_res = rec_sess.run(None, {rec_in.name: np.zeros((1, 3, rec_h, 320), dtype=np.float32)})
        rec_shape = list(rec_res[0].shape)
        if len(rec_shape) != 3 or rec_shape[2] < dict_size + 1:
            raise PackageValidationError(
                f"ORT ocr recognizer output shape {rec_shape} incompatible with dictSize+1={dict_size + 1}"
            )
        outputs_info["detectorModel"] = det_shape
        outputs_info["recognizerModel"] = rec_shape

    return outputs_info


def validate_zip(zip_path: str | os.PathLike[str], *, verify_ort: bool = False) -> ValidationReport:
    """Fully validate an existing .zip model package against security, schema, and slot contracts."""
    path = Path(zip_path)
    if not path.is_file():
        raise PackageValidationError(f"Zip file does not exist: {path}")

    try:
        zf = zipfile.ZipFile(path, "r")
    except (zipfile.BadZipFile, zlib.error, EOFError, RuntimeError, ValueError, OSError) as exc:
        raise PackageValidationError(f"Corrupt or non-zip file {path}: {exc}") from exc

    with zf:
        entries, total_uncompressed = _read_zip_entries(zf)
        manifest_info = entries.get("manifest.json")
        if manifest_info is None or manifest_info.is_dir() or manifest_info.filename.endswith("/"):
            raise PackageValidationError("Archive missing root manifest.json")
        if manifest_info.file_size <= 0 or manifest_info.file_size > MAX_MANIFEST_BYTES:
            raise PackageValidationError(
                f"manifest.json size {manifest_info.file_size} must be in 1..{MAX_MANIFEST_BYTES}"
            )

        cumulative_bytes = [0]
        verified_entries: set[str] = set()

        manifest_bytes = _read_entry_bounded(
            zf,
            manifest_info,
            max_bytes=MAX_MANIFEST_BYTES,
            cumulative_state=cumulative_bytes,
        )
        verified_entries.add("manifest.json")
        try:
            manifest_raw = json.loads(manifest_bytes.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError, ValueError) as exc:
            raise PackageValidationError(f"Invalid JSON in manifest.json: {exc}") from exc

        # Pre-check referenced files exist and are non-empty regular entries before contract inspection.
        manifest_checked = validate_manifest_schema(manifest_raw)
        path_max_bytes: dict[str, int] = {}
        for role, rel_path in manifest_checked["files"].items():
            info = entries.get(rel_path)
            if info is None:
                raise PackageValidationError(
                    f"manifest.files[{role!r}] references missing archive entry {rel_path!r}"
                )
            if info.is_dir() or info.filename.endswith("/") or info.file_size <= 0:
                raise PackageValidationError(
                    f"manifest.files[{role!r}] entry {rel_path!r} must be a non-empty regular file"
                )
            path_max_bytes[rel_path] = (
                MAX_TEXT_ASSET_BYTES if role in TEXT_ASSET_ROLES else MAX_UNCOMPRESSED_BYTES
            )

        cache: dict[str, bytes] = {}

        def read_entry(rel_path: str) -> bytes:
            if rel_path not in cache:
                entry_limit = path_max_bytes.get(rel_path, MAX_UNCOMPRESSED_BYTES)
                cache[rel_path] = _read_entry_bounded(
                    zf,
                    entries[rel_path],
                    max_bytes=entry_limit,
                    cumulative_state=cumulative_bytes,
                )
                verified_entries.add(rel_path)
            return cache[rel_path]

        report = validate_manifest_and_assets(
            manifest_checked,
            read_entry,
            zip_path=str(path),
            entry_count=len(entries),
            total_uncompressed_bytes=total_uncompressed,
        )

        # Stream-verify any remaining entries (e.g. unreferenced metadata files or directories)
        # so spoofed header sizes, corrupt payloads, or orphan Zip Bombs cannot bypass checks.
        for norm, info in entries.items():
            if norm in verified_entries:
                continue
            is_dir = info.is_dir() or info.filename.endswith("/")
            _read_entry_bounded(
                zf,
                info,
                max_bytes=0 if is_dir else MAX_UNCOMPRESSED_BYTES,
                cumulative_state=cumulative_bytes,
                collect_bytes=False,
            )
            verified_entries.add(norm)

        report.total_uncompressed_bytes = cumulative_bytes[0]

        if verify_ort:
            report.ort_outputs = _run_ort_dummy_inference(manifest_checked, read_entry)
            report.ort_verified = True

        return report


def read_source_spec(spec: str) -> tuple[str, bytes]:
    """Read raw bytes from either a local file path or `<zip_path>::<inner_member>`."""
    if "::" in spec:
        zip_part, member = spec.split("::", 1)
        zp = Path(zip_part)
        if not zp.is_file():
            raise PackageValidationError(f"Source archive not found: {zp}")
        try:
            with zipfile.ZipFile(zp, "r") as zf:
                try:
                    info = zf.getinfo(member)
                except KeyError as exc:
                    raise PackageValidationError(f"Member {member!r} not found in {zp}") from exc
                data = _read_entry_bounded(zf, info, max_bytes=MAX_UNCOMPRESSED_BYTES)
        except PackageValidationError:
            raise
        except (zipfile.BadZipFile, zlib.error, EOFError, RuntimeError, ValueError, OSError) as exc:
            raise PackageValidationError(f"Corrupt or unreadable source archive {zp}: {exc}") from exc
        return PurePosixPath(member).name, data

    fp = Path(spec)
    if not fp.is_file():
        raise PackageValidationError(f"Source file not found: {fp}")
    return fp.name, fp.read_bytes()


def pack_model_zip(
    manifest: dict[str, Any],
    source_files: dict[str, str | os.PathLike[str]],
    output_zip: str | os.PathLike[str],
    *,
    verify_ort: bool = False,
    compress_level: int = 6,
) -> ValidationReport:
    """Validate all inputs and atomically write + validate a standardized .zip model package."""
    manifest_norm = validate_manifest_schema(manifest)
    files_map: dict[str, str] = manifest_norm["files"]

    if set(source_files.keys()) != set(files_map.keys()):
        raise PackageValidationError(
            f"source_files keys {sorted(source_files.keys())} do not match manifest.files {sorted(files_map.keys())}"
        )

    payloads: dict[str, bytes] = {}
    total_size = 0
    for role, rel_path in files_map.items():
        _, data = read_source_spec(str(source_files[role]))
        if not data:
            raise PackageValidationError(f"Source file for {role!r} is empty: {source_files[role]}")
        total_size += len(data)
        payloads[rel_path] = data

    manifest_bytes = (json.dumps(manifest_norm, indent=2, ensure_ascii=False) + "\n").encode("utf-8")
    total_size += len(manifest_bytes)
    if len(payloads) + 1 > MAX_ZIP_ENTRIES:
        raise PackageValidationError(f"Too many archive entries: {len(payloads) + 1} > {MAX_ZIP_ENTRIES}")
    if total_size > MAX_UNCOMPRESSED_BYTES:
        raise PackageValidationError(f"Total payload bytes {total_size} exceeds {MAX_UNCOMPRESSED_BYTES}")

    # Validate contracts BEFORE writing any output archive.
    validate_manifest_and_assets(
        manifest_norm,
        lambda rel_path: payloads[rel_path],
        zip_path="<staging>",
        entry_count=len(payloads) + 1,
        total_uncompressed_bytes=total_size,
    )
    if verify_ort:
        _run_ort_dummy_inference(manifest_norm, lambda rel_path: payloads[rel_path])

    out_path = Path(output_zip)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            dir=out_path.parent,
            prefix=f".tmp_{out_path.stem}_",
            suffix=".zip",
            delete=False,
        ) as tf:
            tmp_path = Path(tf.name)

        with zipfile.ZipFile(tmp_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=compress_level) as zf:
            zf.writestr("manifest.json", manifest_bytes)
            for rel_path in sorted(payloads.keys()):
                # Avoid pointless recompression of already-compressed/large binaries if desired,
                # while keeping standard ZIP_DEFLATED with safe ratio.
                zf.writestr(rel_path, payloads[rel_path])

        report = validate_zip(tmp_path, verify_ort=verify_ort)
        os.replace(tmp_path, out_path)
        tmp_path = None
        report.zip_path = str(out_path)
        return report
    finally:
        if tmp_path is not None and tmp_path.exists():
            tmp_path.unlink(missing_ok=True)


def _default_archive_relpath(role: str, source_spec: str) -> str:
    if "::" in source_spec:
        filename = PurePosixPath(source_spec.split("::", 1)[1]).name
    else:
        filename = Path(source_spec).name
    if not filename:
        filename = f"{role}.bin"
    return validate_relative_posix_path(filename)


def _build_manifest_and_sources_from_args(args: argparse.Namespace) -> tuple[dict[str, Any], dict[str, str]]:
    if args.manifest:
        manifest_path = Path(args.manifest)
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        base_dir = Path(args.source_dir) if args.source_dir else manifest_path.parent
        overrides: dict[str, str] = {}
        for item in args.file or []:
            if "=" not in item:
                raise PackageValidationError(f"--file must be role=source_path, got {item!r}")
            k, v = item.split("=", 1)
            overrides[k] = v
        sources: dict[str, str] = {}
        for role, rel in manifest["files"].items():
            if role in overrides:
                sources[role] = overrides[role]
            else:
                sources[role] = str(base_dir / rel)
        return manifest, sources

    slot = args.slot
    if not slot:
        raise PackageValidationError("Either --manifest or --slot must be specified")
    arch = args.architecture
    if not arch:
        arch = next(iter(SLOT_ARCHITECTURES[slot].keys()))
    runtime = SLOT_ARCHITECTURES.get(slot, {}).get(arch)
    if not runtime:
        raise PackageValidationError(f"Unsupported slot/architecture pair: {slot!r} / {arch!r}")

    for req_flag in ("provider_id", "model_id", "display_name"):
        if not getattr(args, req_flag):
            raise PackageValidationError(f"--{req_flag.replace('_', '-')} is required")

    files_rel: dict[str, str] = {}
    sources = {}

    pending_roles: list[tuple[str, str]] = []

    def add_role(role: str, spec: str | None, *, required: bool = False) -> None:
        if not spec:
            if required:
                raise PackageValidationError(f"Missing required source file for role {role!r}")
            return
        sources[role] = spec
        pending_roles.append((role, _default_archive_relpath(role, spec)))

    def finalize_files_map() -> dict[str, str]:
        counts: dict[str, int] = {}
        for _, base in pending_roles:
            counts[base] = counts.get(base, 0) + 1
        result: dict[str, str] = {}
        for role, base in pending_roles:
            rel = f"{role}/{base}" if counts[base] > 1 else base
            result[role] = validate_relative_posix_path(rel)
        return result

    contract: dict[str, Any] = json.loads(args.contract_json) if args.contract_json else {}

    v2_flags_used = any(
        (
            args.mode == MODE_TEXT_ONLY_COMPANION,
            args.tokenizer_type in (TOKENIZER_WORDPIECE, TOKENIZER_SENTENCEPIECE),
            args.tokenizer_json is not None,
            args.vocab_txt is not None,
            args.sp_model is not None,
            args.max_seq_len is not None,
            args.lowercase is not None,
            args.nfkc_normalize is not None,
            args.skip_english_translation is not None,
            args.pooling is not None,
            args.input_bindings is not None,
            args.resize_mode is not None,
            args.add_bos is not None,
            args.pad_token_id is not None,
        )
    )
    schema_version = args.schema_version if args.schema_version is not None else (2 if v2_flags_used else SCHEMA_VERSION)

    if slot == "semantic":
        mode = args.mode or MODE_FULL_DUAL_ENCODER
        tokenizer_type = args.tokenizer_type or contract.get("tokenizerType") or TOKENIZER_BYTE_BPE
        if mode != MODE_TEXT_ONLY_COMPANION:
            add_role("visualModel", args.visual_model, required=True)
        elif args.visual_model:
            add_role("visualModel", args.visual_model, required=False)
        add_role("textModel", args.text_model, required=True)

        if tokenizer_type == TOKENIZER_BYTE_BPE:
            add_role("vocab", args.vocab, required=True)
            add_role("merges", args.merges, required=True)
        elif tokenizer_type == TOKENIZER_WORDPIECE:
            add_role("vocabTxt", args.vocab_txt, required=False)
            add_role("tokenizerJson", args.tokenizer_json, required=False)
            if not args.vocab_txt and not args.tokenizer_json:
                raise PackageValidationError(
                    "WordPiece semantic package requires --vocab-txt and/or --tokenizer-json"
                )
        elif tokenizer_type == TOKENIZER_SENTENCEPIECE:
            add_role("spModel", args.sp_model, required=False)
            add_role("tokenizerJson", args.tokenizer_json, required=False)
            if not args.sp_model and not args.tokenizer_json:
                raise PackageValidationError(
                    "SentencePiece semantic package requires --sp-model and/or --tokenizer-json"
                )
        add_role("tokenizerConfig", args.tokenizer_config, required=False)

        if args.image_size is not None:
            contract["imageSize"] = args.image_size
        if args.context_length is not None:
            contract["contextLength"] = args.context_length
        if args.max_seq_len is not None:
            contract["maxSeqLen"] = args.max_seq_len
        if args.embedding_dim is not None:
            contract["embeddingDim"] = args.embedding_dim
        if args.mean is not None:
            contract["mean"] = args.mean
        if args.std is not None:
            contract["std"] = args.std
        if args.tokenizer_type is not None:
            contract["tokenizerType"] = args.tokenizer_type
        if args.lowercase is not None:
            contract["lowercase"] = args.lowercase
        if args.nfkc_normalize is not None:
            contract["nfkcNormalize"] = args.nfkc_normalize
        if args.skip_english_translation is not None:
            contract["skipEnglishTranslation"] = args.skip_english_translation
        if args.pooling is not None:
            contract["pooling"] = args.pooling
        if args.resize_mode is not None:
            contract["resizeMode"] = args.resize_mode
        if args.add_bos is not None:
            contract["addBos"] = args.add_bos
        if args.pad_token_id is not None:
            contract["padTokenId"] = args.pad_token_id
        if args.input_bindings is not None:
            try:
                contract["inputBindings"] = json.loads(args.input_bindings)
            except json.JSONDecodeError as exc:
                raise PackageValidationError(f"Invalid --input-bindings JSON: {exc}") from exc

        if schema_version == 1:
            contract.setdefault("contextLength", 77)
            contract.setdefault("mean", list(DEFAULT_CLIP_MEAN))
            contract.setdefault("std", list(DEFAULT_CLIP_STD))
            contract.setdefault("sotTokenId", 49406)
            contract.setdefault("eotTokenId", 49407)
            contract.setdefault("l2Normalize", True)
        else:
            default_seq = contract.get("maxSeqLen") or contract.get("contextLength") or 77
            contract.setdefault("contextLength", default_seq)
            contract.setdefault("maxSeqLen", contract["contextLength"])
            contract.setdefault("tokenizerType", tokenizer_type)
            contract.setdefault("lowercase", True)
            contract.setdefault("nfkcNormalize", False)
            contract.setdefault("skipEnglishTranslation", False)
            contract.setdefault("l2Normalize", True)
            contract.setdefault("pooling", "eos")
            if mode == MODE_FULL_DUAL_ENCODER:
                contract.setdefault("mean", list(DEFAULT_CLIP_MEAN))
                contract.setdefault("std", list(DEFAULT_CLIP_STD))
            if tokenizer_type == TOKENIZER_BYTE_BPE:
                contract.setdefault("sotTokenId", 49406)
                contract.setdefault("eotTokenId", 49407)

    elif slot == "scene":
        add_role("model", args.model, required=True)
        if arch == "multilabel_tagger_onnx":
            if args.tags:
                add_role("tags", args.tags, required=True)
            else:
                add_role("labels", args.labels, required=True)
            add_role("tagTranslations", args.tag_translations, required=False)
            if args.image_size is not None:
                contract["imageSize"] = args.image_size
            if args.color_order is not None:
                contract["colorOrder"] = args.color_order
            if args.layout is not None:
                contract["layout"] = args.layout
            contract.setdefault("imageSize", 448)
            contract.setdefault("colorOrder", "bgr")
            contract.setdefault("scale", 1.0)
            contract.setdefault("layout", "auto")
            contract.setdefault("generalThreshold", 0.35)
            contract.setdefault("characterThreshold", 0.85)
            contract.setdefault("maxTags", 32)
            contract.setdefault("includeRating", True)
        else:
            add_role("labels", args.labels, required=True)
            if args.input_width is not None:
                contract["inputWidth"] = args.input_width
            if args.input_height is not None:
                contract["inputHeight"] = args.input_height
            if args.num_classes is not None:
                contract["numClasses"] = args.num_classes
            if args.mean is not None:
                contract["normalizeMean"] = args.mean
            if args.std is not None:
                contract["normalizeStd"] = args.std
            if args.bgr_to_rgb is not None:
                contract["bgrToRgb"] = args.bgr_to_rgb
            if args.crop_to_square is not None:
                contract["cropToSquare"] = args.crop_to_square
            if args.has_background_class is not None:
                contract["hasBackgroundClass"] = args.has_background_class
            contract.setdefault("normalizeMean", [0.0, 0.0, 0.0])
            contract.setdefault("normalizeStd", [1.0, 1.0, 1.0])
            contract.setdefault("bgrToRgb", False)
            contract.setdefault("cropToSquare", True)
            contract.setdefault("hasBackgroundClass", False)

    elif slot == "face":
        add_role("detectorModel", args.detector_model, required=True)
        add_role("recognizerModel", args.recognizer_model, required=True)
        if args.det_input_size is not None:
            contract["detInputSize"] = args.det_input_size
        if args.rec_input_size is not None:
            contract["recInputSize"] = args.rec_input_size
        if args.embedding_dim is not None:
            contract["embeddingDim"] = args.embedding_dim
        contract.setdefault("detInputSize", 640)
        contract.setdefault("recInputSize", 112)
        contract.setdefault("embeddingDim", 512)
        contract.setdefault("supportsFivePointLandmarks", True)
        contract.setdefault("scrfdStrides", [8, 16, 32])
        contract.setdefault("scrfdNumAnchors", 2)
        if args.rec_color_order is not None:
            contract["recColorOrder"] = args.rec_color_order

    elif slot == "ocr":
        add_role("detectorModel", args.detector_model, required=True)
        add_role("recognizerModel", args.recognizer_model, required=True)
        add_role("dictionary", args.dictionary, required=True)
        add_role("detectorConfig", args.detector_config, required=False)
        add_role("recognizerConfig", args.recognizer_config, required=False)
        if args.det_max_side is not None:
            contract["detMaxSide"] = args.det_max_side
        if args.rec_input_height is not None:
            contract["recInputHeight"] = args.rec_input_height
        if args.rec_max_width is not None:
            contract["recMaxWidth"] = args.rec_max_width
        if args.blank_index is not None:
            contract["blankIndex"] = args.blank_index
        if args.dict_size is not None:
            contract["dictSize"] = args.dict_size
        elif "dictSize" not in contract and "dictionary" in sources:
            _, dict_bytes = read_source_spec(sources["dictionary"])
            contract["dictSize"] = len(_parse_ocr_dictionary_lines(dict_bytes))
        contract.setdefault("detMaxSide", 960)
        contract.setdefault("detMean", list(DEFAULT_OCR_MEAN))
        contract.setdefault("detStd", list(DEFAULT_OCR_STD))
        contract.setdefault("recInputHeight", 48)
        contract.setdefault("recMaxWidth", 1280)
        contract.setdefault("blankIndex", 0)

    files_rel = finalize_files_map()
    manifest = {
        "schemaVersion": schema_version,
        "slotId": slot,
        "architectureFamily": arch,
        "providerId": args.provider_id,
        "modelId": args.model_id,
        "displayName": args.display_name,
        "modelVersion": args.model_version,
        "runtime": runtime,
        "files": files_rel,
        "contract": contract,
    }
    if slot == "semantic" and (schema_version >= 2 or args.mode is not None):
        manifest["mode"] = args.mode or MODE_FULL_DUAL_ENCODER
    elif args.mode is not None:
        manifest["mode"] = args.mode
    if args.description:
        manifest["description"] = args.description
    return manifest, sources


def _build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Package and validate LocalAlbum .zip model packages")
    sub = parser.add_subparsers(dest="command", required=True)

    val_p = sub.add_parser("validate", help="Validate an existing .zip model package")
    val_p.add_argument("zip_path", help="Path to the .zip package")
    val_p.add_argument("--verify-ort", action="store_true", help="Also run ONNX Runtime dummy inference")

    pack_p = sub.add_parser("pack", help="Validate inputs and create a standardized .zip model package")
    pack_p.add_argument("--output", required=True, help="Output .zip path")
    pack_p.add_argument("--manifest", help="Path to prebuilt manifest.json")
    pack_p.add_argument("--source-dir", help="Base directory for manifest.files when using --manifest")
    pack_p.add_argument("--file", action="append", help="Override file mapping role=path (or zip::member)")
    pack_p.add_argument("--slot", choices=sorted(SLOT_ARCHITECTURES.keys()))
    pack_p.add_argument("--schema-version", type=int, choices=sorted(SUPPORTED_SCHEMA_VERSIONS), default=None)
    pack_p.add_argument("--mode", choices=sorted(ALLOWED_SEMANTIC_MODES), default=None)
    pack_p.add_argument("--architecture")
    pack_p.add_argument("--provider-id")
    pack_p.add_argument("--model-id")
    pack_p.add_argument("--display-name")
    pack_p.add_argument("--model-version", type=int, default=1)
    pack_p.add_argument("--description")
    pack_p.add_argument("--contract-json", help="JSON string for contract object")
    pack_p.add_argument("--verify-ort", action="store_true", help="Also run ONNX Runtime dummy inference")

    # Slot-specific file paths
    pack_p.add_argument("--visual-model")
    pack_p.add_argument("--text-model")
    pack_p.add_argument("--vocab")
    pack_p.add_argument("--merges")
    pack_p.add_argument("--tokenizer-json")
    pack_p.add_argument("--vocab-txt")
    pack_p.add_argument("--sp-model")
    pack_p.add_argument("--tokenizer-config")
    pack_p.add_argument("--model")
    pack_p.add_argument("--labels")
    pack_p.add_argument("--tags")
    pack_p.add_argument("--tag-translations")
    pack_p.add_argument("--detector-model")
    pack_p.add_argument("--recognizer-model")
    pack_p.add_argument("--dictionary")
    pack_p.add_argument("--detector-config")
    pack_p.add_argument("--recognizer-config")

    # Common contract flags
    pack_p.add_argument("--image-size", type=int)
    pack_p.add_argument("--context-length", type=int)
    pack_p.add_argument("--max-seq-len", type=int)
    pack_p.add_argument("--embedding-dim", type=int)
    pack_p.add_argument("--mean", type=float, nargs=3)
    pack_p.add_argument("--std", type=float, nargs=3)
    pack_p.add_argument("--tokenizer-type", choices=sorted(ALLOWED_TOKENIZER_TYPES), default=None)
    pack_p.add_argument("--lowercase", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--nfkc-normalize", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--skip-english-translation", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--pooling", choices=sorted(ALLOWED_POOLING_MODES), default=None)
    pack_p.add_argument("--resize-mode", choices=sorted(ALLOWED_RESIZE_MODES), default=None)
    pack_p.add_argument("--add-bos", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--pad-token-id", type=int, default=None)
    pack_p.add_argument("--color-order", choices=sorted(ALLOWED_COLOR_ORDERS), default=None)
    pack_p.add_argument("--layout", choices=sorted(ALLOWED_TAGGER_LAYOUTS), default=None)
    pack_p.add_argument("--rec-color-order", choices=sorted(ALLOWED_COLOR_ORDERS), default=None)
    pack_p.add_argument("--input-bindings", help="JSON string for semantic textModel inputBindings")
    pack_p.add_argument("--input-width", type=int)
    pack_p.add_argument("--input-height", type=int)
    pack_p.add_argument("--num-classes", type=int)
    pack_p.add_argument("--bgr-to-rgb", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--crop-to-square", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--has-background-class", action=argparse.BooleanOptionalAction, default=None)
    pack_p.add_argument("--det-input-size", type=int)
    pack_p.add_argument("--rec-input-size", type=int)
    pack_p.add_argument("--det-max-side", type=int)
    pack_p.add_argument("--rec-input-height", type=int)
    pack_p.add_argument("--rec-max-width", type=int)
    pack_p.add_argument("--blank-index", type=int)
    pack_p.add_argument("--dict-size", type=int)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = _build_arg_parser()
    args = parser.parse_args(argv)
    try:
        if args.command == "validate":
            report = validate_zip(args.zip_path, verify_ort=args.verify_ort)
            print(json.dumps(report.to_dict(), indent=2, ensure_ascii=False))
            return 0
        if args.command == "pack":
            manifest, sources = _build_manifest_and_sources_from_args(args)
            report = pack_model_zip(
                manifest,
                sources,
                args.output,
                verify_ort=args.verify_ort,
            )
            print(json.dumps(report.to_dict(), indent=2, ensure_ascii=False))
            return 0
        parser.error(f"Unknown command: {args.command}")
        return 2
    except PackageValidationError as exc:
        print(json.dumps({"valid": False, "error": str(exc)}, indent=2, ensure_ascii=False), file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
