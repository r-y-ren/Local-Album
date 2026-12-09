"""Shared isolated fixtures and synthetic generators for Python E2E Requirement Suite."""

from __future__ import annotations

import hashlib
import io
import json
import math
import os
import posixpath
import shutil
import struct
import subprocess
import sys
import types
import urllib.error
import urllib.request
import uuid
import zipfile
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
from typing import Any, Callable, Mapping, Sequence

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper
from PIL import Image, ImageDraw
import pytest

REPO_ROOT = Path(__file__).resolve().parents[3]
PC_SCANNER_SRC = REPO_ROOT / "pc_scanner" / "src"
SCRIPTS_DIR = REPO_ROOT / "scripts"

for _p in (str(PC_SCANNER_SRC), str(SCRIPTS_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from localalbum_scanner.pipeline import (  # noqa: E402
    CODEC_FLOAT32_LE,
    FaceDetection,
    OcrResult,
    PipelineBackends,
    QualityResult,
    SceneResult,
    SemanticResult,
    VlmCaptionClient,
    compute_space_id,
)
from localalbum_scanner.protocol import (  # noqa: E402
    LOCALALBUM_DIR,
    SNAPSHOTS_DIR_REL,
    PATCHES_DIR_REL,
    DELTAS_DIR_REL,
    MODELS_DIR_REL,
    THUMBS_DIR_REL,
    LIBRARY_JSON_REL,
    LibraryMetadata,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
)
from localalbum_scanner.transport import LocalFsTransport  # noqa: E402
from localalbum_scanner.video_pipeline import AsrResult, AsrSegment  # noqa: E402


@pytest.fixture(autouse=True)
def _verify_no_tmp_session_leaks() -> Any:
    """Guarantee zero `localalbum_session_*` dirs are leaked in `/tmp` by any E2E test."""
    tmp_dir = Path("/tmp")
    before = {
        p.name
        for p in tmp_dir.iterdir()
        if p.name.startswith("localalbum_session_")
    } if tmp_dir.exists() else set()
    yield
    after = {
        p.name
        for p in tmp_dir.iterdir()
        if p.name.startswith("localalbum_session_")
    } if tmp_dir.exists() else set()
    leaked = sorted(after - before)
    assert not leaked, f"Leaked session workspace(s) in /tmp: {leaked}"


# ---------------------------------------------------------------------------
# Synthetic Media Generators (Pillow & ffmpeg)
# ---------------------------------------------------------------------------


def make_synthetic_image_bytes(
    width: int = 640,
    height: int = 480,
    *,
    fmt: str = "JPEG",
    color: tuple[int, int, int] = (40, 110, 200),
    with_detail: bool = True,
) -> bytes:
    """Create a real encoded image via Pillow."""
    img = Image.new("RGB", (width, height), color)
    if with_detail:
        draw = ImageDraw.Draw(img)
        draw.rectangle([width // 6, height // 6, width // 2, height // 2], fill=(240, 200, 60))
        draw.ellipse([width // 3, height // 3, (width * 3) // 4, (height * 3) // 4], outline=(255, 255, 255), width=4)
    buf = io.BytesIO()
    img.save(buf, format=fmt)
    return buf.getvalue()


def write_synthetic_image(
    path: Path,
    *,
    width: int = 640,
    height: int = 480,
    fmt: str = "JPEG",
    color: tuple[int, int, int] = (40, 110, 200),
) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(make_synthetic_image_bytes(width, height, fmt=fmt, color=color))
    return path


def generate_test_video(
    out_path: Path,
    *,
    duration_sec: float = 2.5,
    with_audio: bool = True,
    width: int = 320,
    height: int = 240,
    fps: int = 10,
    scene_switch: bool = True,
) -> Path:
    """Generate a real MP4 clip using system `ffmpeg`."""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if scene_switch and duration_sec >= 1.5:
        half = duration_sec / 2.0
        vf = (
            f"testsrc=duration={half:.3f}:size={width}x{height}:rate={fps}[v0];"
            f"color=c=red:duration={duration_sec - half:.3f}:size={width}x{height}:rate={fps}[v1];"
            f"[v0][v1]concat=n=2:v=1:a=0[v]"
        )
        cmd = ["ffmpeg", "-y", "-f", "lavfi", "-i", f"nullsrc=s={width}x{height}:d={duration_sec:.3f}"]
        if with_audio:
            cmd = [
                "ffmpeg",
                "-y",
                "-filter_complex",
                vf,
                "-f",
                "lavfi",
                "-i",
                f"sine=frequency=440:duration={duration_sec:.3f}",
                "-map",
                "[v]",
                "-map",
                "0:a",
                "-c:v",
                "mpeg4",
                "-pix_fmt",
                "yuv420p",
                "-c:a",
                "aac",
                "-shortest",
                str(out_path),
            ]
        else:
            cmd = [
                "ffmpeg",
                "-y",
                "-filter_complex",
                vf,
                "-map",
                "[v]",
                "-c:v",
                "mpeg4",
                "-pix_fmt",
                "yuv420p",
                str(out_path),
            ]
    else:
        cmd = [
            "ffmpeg",
            "-y",
            "-f",
            "lavfi",
            "-i",
            f"testsrc=duration={duration_sec:.3f}:size={width}x{height}:rate={fps}",
        ]
        if with_audio:
            cmd.extend(["-f", "lavfi", "-i", f"sine=frequency=440:duration={duration_sec:.3f}"])
        cmd.extend(["-c:v", "mpeg4", "-pix_fmt", "yuv420p"])
        if with_audio:
            cmd.extend(["-c:a", "aac", "-shortest"])
        else:
            cmd.append("-an")
        cmd.append(str(out_path))

    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg failed ({proc.returncode}): {proc.stderr}")
    return out_path


# ---------------------------------------------------------------------------
# ONNX / Tokenizer / Fake ORT Builders (F3)
# ---------------------------------------------------------------------------


def make_synthetic_onnx_model(
    inputs: list[tuple[str, int, list[int | str | None]]],
    outputs: list[tuple[str, int, list[int | str | None]]],
    *,
    ir_version: int = 9,
    opset_version: int = 17,
    extra_opsets: list[tuple[str, int]] | None = None,
    node_domain: str = "",
    nested_custom_domain: str | None = None,
    external_initializer: bool = False,
) -> bytes:
    """Build valid or intentionally adversarial ONNX protobuf bytes via `onnx.helper`."""
    in_vis = [helper.make_tensor_value_info(name, etype, shape) for name, etype, shape in inputs]
    out_vis = [helper.make_tensor_value_info(name, etype, shape) for name, etype, shape in outputs]
    nodes: list[onnx.NodeProto] = []
    initializers: list[onnx.TensorProto] = []

    if nested_custom_domain is not None:
        cond_init = numpy_helper.from_array(np.array(True, dtype=np.bool_), name="cond_flag")
        initializers.append(cond_init)
        sub_out = helper.make_tensor_value_info(outputs[0][0], outputs[0][1], outputs[0][2])
        sub_node = helper.make_node(
            "CustomSubOp",
            inputs=[inputs[0][0]],
            outputs=[outputs[0][0]],
            domain=nested_custom_domain,
        )
        then_graph = helper.make_graph([sub_node], "then_g", [], [sub_out])
        else_graph = helper.make_graph(
            [helper.make_node("Identity", inputs=[inputs[0][0]], outputs=[outputs[0][0]])],
            "else_g",
            [],
            [sub_out],
        )
        nodes.append(
            helper.make_node(
                "If",
                inputs=["cond_flag"],
                outputs=[outputs[0][0]],
                then_branch=then_graph,
                else_branch=else_graph,
            )
        )
    else:
        for i, out_spec in enumerate(outputs):
            src = inputs[min(i, len(inputs) - 1)][0]
            op_type = "CustomBadOp" if node_domain else "Identity"
            nodes.append(
                helper.make_node(
                    op_type,
                    inputs=[src],
                    outputs=[out_spec[0]],
                    domain=node_domain,
                )
            )

    if external_initializer:
        ext_tensor = helper.make_tensor("ext_w", TensorProto.FLOAT, [1], vals=[1.0])
        ext_tensor.data_location = TensorProto.EXTERNAL
        kv = ext_tensor.external_data.add()
        kv.key = "location"
        kv.value = "/etc/passwd"
        initializers.append(ext_tensor)

    graph = helper.make_graph(nodes, "test_graph", in_vis, out_vis, initializer=initializers)
    opsets = [helper.make_opsetid("", opset_version)]
    for dom, ver in extra_opsets or []:
        opsets.append(helper.make_opsetid(dom, ver))
    model = helper.make_model(graph, opset_imports=opsets)
    model.ir_version = ir_version
    return model.SerializeToString()


def make_v1_visual_onnx(image_size: int = 224, embedding_dim: int = 8) -> bytes:
    return make_synthetic_onnx_model(
        inputs=[("pixel_values", TensorProto.FLOAT, [1, 3, image_size, image_size])],
        outputs=[("image_embeds", TensorProto.FLOAT, [1, embedding_dim])],
    )


def make_text_onnx(
    *,
    seq_len: int = 32,
    embedding_dim: int = 8,
    input_names: Sequence[str] = ("input_ids",),
    input_dtype: int = TensorProto.INT64,
    output_rank: int = 2,
    ir_version: int = 9,
) -> bytes:
    inputs = [(name, input_dtype, [1, seq_len]) for name in input_names]
    out_shape: list[int | str | None] = (
        [1, seq_len, embedding_dim] if output_rank == 3 else [1, embedding_dim]
    )
    return make_synthetic_onnx_model(
        inputs=inputs,
        outputs=[("text_embeds", TensorProto.FLOAT, out_shape)],
        ir_version=ir_version,
    )


def _encode_varint(value: int) -> bytes:
    out = bytearray()
    v = int(value)
    while v >= 0x80:
        out.append((v & 0x7F) | 0x80)
        v >>= 7
    out.append(v)
    return bytes(out)


def _pb_bytes(field_number: int, payload: bytes) -> bytes:
    return _encode_varint((field_number << 3) | 2) + _encode_varint(len(payload)) + payload


def _pb_float(field_number: int, value: float) -> bytes:
    return _encode_varint((field_number << 3) | 5) + struct.pack("<f", value)


def make_synthetic_sp_model(pieces: list[tuple[str, float]] | None = None) -> bytes:
    """Build a valid SentencePiece `ModelProto` wire-format binary."""
    if pieces is None:
        pieces = [
            ("<unk>", 0.0),
            ("<s>", 0.0),
            ("</s>", 0.0),
            ("\u2581hello", -2.0),
            ("\u2581world", -2.5),
            ("\u2581\u5c71\u6c34", -1.5),
        ]
    buf = bytearray()
    for piece_str, score in pieces:
        sp_entry = _pb_bytes(1, piece_str.encode("utf-8")) + _pb_float(2, score)
        buf.extend(_pb_bytes(1, sp_entry))
    return bytes(buf)


def make_wordpiece_vocab_txt() -> bytes:
    return "\n".join(["[PAD]", "[UNK]", "[CLS]", "[SEP]", "cat", "dog", "##s", "\u6d77"]).encode("utf-8")


def make_byte_bpe_assets(sot_id: int = 49406, eot_id: int = 49407) -> tuple[bytes, bytes]:
    vocab = {"<|startoftext|>": sot_id, "<|endoftext|>": eot_id, "photo</w>": 10, "sun</w>": 11}
    merges = "#version: 0.2\np h\nph o\n"
    return json.dumps(vocab).encode("utf-8"), merges.encode("utf-8")


def make_tokenizer_json(model_type: str = "WordPiece") -> bytes:
    if model_type == "Unigram":
        vocab: Any = [["<unk>", 0.0], ["<s>", 0.0], ["</s>", 0.0], ["\u2581cat", -1.2]]
    else:
        vocab = {"[PAD]": 0, "[UNK]": 1, "[CLS]": 2, "[SEP]": 3, "cat": 4, "##s": 5}
    return json.dumps({"version": "1.0", "model": {"type": model_type, "vocab": vocab}}).encode("utf-8")


def build_fake_onnxruntime_module() -> types.ModuleType:
    """Build a protocol-conforming fake `onnxruntime` module backed by real `onnx` protobuf inspection."""
    mod = types.ModuleType("onnxruntime")

    class SessionOptions:
        pass

    class _NodeArg:
        def __init__(self, name: str, type_str: str, shape: list[Any]) -> None:
            self.name = name
            self.type = type_str
            self.shape = shape

    class InferenceSession:
        def __init__(self, model_bytes: bytes, sess_options: Any = None, providers: Any = None) -> None:
            model = onnx.load_model_from_string(model_bytes)
            init_names = {i.name for i in model.graph.initializer}
            self._inputs: list[_NodeArg] = []
            self._outputs: list[_NodeArg] = []
            for vi in model.graph.input:
                if vi.name in init_names:
                    continue
                tt = vi.type.tensor_type
                dims = [
                    d.dim_value if d.HasField("dim_value") else 1
                    for d in tt.shape.dim
                ]
                dtype_map = {
                    TensorProto.FLOAT: "tensor(float)",
                    TensorProto.INT64: "tensor(int64)",
                    TensorProto.INT32: "tensor(int32)",
                    TensorProto.UINT8: "tensor(uint8)",
                }
                self._inputs.append(_NodeArg(vi.name, dtype_map.get(tt.elem_type, "tensor(float)"), dims))
            for vo in model.graph.output:
                tt = vo.type.tensor_type
                dims = [
                    d.dim_value if d.HasField("dim_value") else 1
                    for d in tt.shape.dim
                ]
                self._outputs.append(_NodeArg(vo.name, "tensor(float)", dims))

        def get_inputs(self) -> list[_NodeArg]:
            return list(self._inputs)

        def run(self, _output_names: Any, feed: Mapping[str, np.ndarray]) -> list[np.ndarray]:
            expected = {inp.name for inp in self._inputs}
            if set(feed.keys()) != expected:
                raise ValueError(f"Feed keys {sorted(feed.keys())} != {sorted(expected)}")
            outs: list[np.ndarray] = []
            for out in self._outputs:
                shape = tuple(int(d) if isinstance(d, int) and d > 0 else 1 for d in out.shape)
                outs.append(np.ones(shape, dtype=np.float32))
            return outs

    mod.SessionOptions = SessionOptions  # type: ignore[attr-defined]
    mod.InferenceSession = InferenceSession  # type: ignore[attr-defined]
    return mod


# ---------------------------------------------------------------------------
# Protocol-Conforming AI Backend Doubles (F10, F11, F13)
# ---------------------------------------------------------------------------


class FakeSemanticBackend:
    def __init__(
        self,
        *,
        provider_id: str = "pc:clip:siglip2_base",
        model_id: str = "siglip2-base",
        model_version: int = 2,
        embedding_dim: int = 8,
        codec_id: str = CODEC_FLOAT32_LE,
    ) -> None:
        self.provider_id = provider_id
        self.model_id = model_id
        self.model_version = model_version
        self.embedding_dim = embedding_dim
        self.codec_id = codec_id
        self.calls: list[list[Path]] = []

    @property
    def space_id(self) -> str:
        return compute_space_id(
            self.provider_id,
            self.model_id,
            self.model_version,
            self.embedding_dim,
            codec_id=self.codec_id,
        )

    def embed_images(self, image_paths: Sequence[Path]) -> list[SemanticResult]:
        paths = list(image_paths)
        self.calls.append(paths)
        out: list[SemanticResult] = []
        for idx, p in enumerate(paths):
            seed = (sum(p.name.encode("utf-8")) + idx) % 10 + 1
            vec = [0.0] * self.embedding_dim
            vec[idx % self.embedding_dim] = float(seed)
            vec[(idx + 1) % self.embedding_dim] = 1.0
            norm = math.sqrt(sum(v * v for v in vec)) or 1.0
            out.append(
                SemanticResult(
                    vector=[v / norm for v in vec],
                    space_id=self.space_id,
                    codec_id=self.codec_id,
                    model_version=self.model_version,
                )
            )
        return out


class FakeSceneBackend:
    def __init__(self, *, provider_id: str = "pc:scene:places365", model_id: str = "places365", model_version: int = 2) -> None:
        self.provider_id = provider_id
        self.model_id = model_id
        self.model_version = model_version
        self.calls: list[list[Path]] = []

    def classify_scenes(self, image_paths: Sequence[Path]) -> list[SceneResult]:
        paths = list(image_paths)
        self.calls.append(paths)
        return [
            SceneResult(scene_type="landscape", media_domain="outdoor", labels=["mountain", "sunset"], confidence=0.92)
            for _ in paths
        ]


class FakeFaceBackend:
    def __init__(
        self,
        *,
        provider_id: str = "pc:face:scrfd_arcface",
        model_id: str = "scrfd_10g",
        model_version: int = 2,
        faces_per_image: Sequence[FaceDetection] | None = None,
    ) -> None:
        self.provider_id = provider_id
        self.model_id = model_id
        self.model_version = model_version
        self.faces_per_image = list(faces_per_image) if faces_per_image is not None else [
            FaceDetection(
                box_norm=(0.15, 0.20, 0.55, 0.65),
                embedding=[1.0, 0.0, 0.0, 0.0],
                confidence=0.97,
            )
        ]
        self.calls: list[list[Path]] = []

    def detect_faces(self, image_paths: Sequence[Path]) -> list[list[FaceDetection]]:
        paths = list(image_paths)
        self.calls.append(paths)
        return [list(self.faces_per_image) for _ in paths]


class FakeOcrBackend:
    def __init__(self, *, provider_id: str = "pc:ocr:ppocrv5", model_id: str = "ppocrv5", model_version: int = 2, text: str = "RECEIPT 2026") -> None:
        self.provider_id = provider_id
        self.model_id = model_id
        self.model_version = model_version
        self.text = text
        self.calls: list[list[Path]] = []

    def recognize_text(self, image_paths: Sequence[Path]) -> list[OcrResult]:
        paths = list(image_paths)
        self.calls.append(paths)
        return [OcrResult(text=self.text, confidence=0.94) for _ in paths]


class FakeQualityBackend:
    def __init__(self, *, provider_id: str = "pc:quality:musiq", model_id: str = "musiq", model_version: int = 2, score: float = 0.88) -> None:
        self.provider_id = provider_id
        self.model_id = model_id
        self.model_version = model_version
        self.score = score
        self.calls: list[list[Path]] = []

    def score_quality(self, image_paths: Sequence[Path]) -> list[QualityResult]:
        paths = list(image_paths)
        self.calls.append(paths)
        return [QualityResult(score=self.score, sharpness=120.0, aesthetic_score=0.85) for _ in paths]


class FakeAsrBackend:
    def __init__(self, *, provider_id: str = "pc:asr:whisper", model_id: str = "whisper-small", model_version: int = 1, text: str = "hello beach") -> None:
        self.provider_id = provider_id
        self.model_id = model_id
        self.model_version = model_version
        self.text = text
        self.calls: list[Path] = []

    def transcribe(self, audio_wav_path: Path) -> AsrResult:
        self.calls.append(audio_wav_path)
        return AsrResult(
            text=self.text,
            segments=[AsrSegment(start_ms=100, end_ms=1200, text=self.text)],
        )


def make_fake_vlm_client(summary: str = "Sunset at mountain peak") -> VlmCaptionClient:
    def _req(url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float) -> dict[str, Any]:
        content = json.dumps(
            {
                "aiLabels": ["sunset", "peak"],
                "sceneType": "nature",
                "mediaDomain": "travel",
                "vlmSummary": summary,
            }
        )
        return {"choices": [{"message": {"content": content}}]}

    return VlmCaptionClient("http://127.0.0.1:11434", api_key="test-key", request_fn=_req)


def make_full_backends(
    *,
    with_vlm: bool = True,
    with_asr: bool = True,
) -> PipelineBackends:
    return PipelineBackends(
        semantic=FakeSemanticBackend(),
        scene=FakeSceneBackend(),
        face=FakeFaceBackend(),
        ocr=FakeOcrBackend(),
        quality=FakeQualityBackend(),
        vlm=make_fake_vlm_client() if with_vlm else None,
        asr=FakeAsrBackend() if with_asr else None,
    )


# ---------------------------------------------------------------------------
# In-Memory SMB Client Double (F9)
# ---------------------------------------------------------------------------


@dataclass
class _SmbEntry:
    is_dir: bool
    data: bytearray
    mtime: float = 1_700_000_000.0


class FakeSmbClient:
    """In-memory `smbclient`-compatible double for `SmbTransport` testing."""

    def __init__(self) -> None:
        self.entries: dict[str, _SmbEntry] = {}

    def _norm(self, unc: str) -> str:
        return unc.replace("/", "\\").rstrip("\\")

    def register_session(self, *args: Any, **kwargs: Any) -> None:
        return None

    def stat(self, unc: str) -> Any:
        key = self._norm(unc)
        entry = self.entries.get(key)
        if entry is None:
            raise FileNotFoundError(key)
        st_mode = 0o040755 if entry.is_dir else 0o100644
        return types.SimpleNamespace(
            st_size=len(entry.data),
            st_mtime=entry.mtime,
            st_mode=st_mode,
        )

    def makedirs(self, unc: str, exist_ok: bool = True) -> None:
        key = self._norm(unc)
        parts = key.split("\\")
        # UNC starts with \\server\share -> parts = ['', '', server, share, ...]
        for idx in range(4, len(parts) + 1):
            sub = "\\".join(parts[:idx])
            if sub not in self.entries:
                self.entries[sub] = _SmbEntry(is_dir=True, data=bytearray())

    def scandir(self, unc: str) -> list[Any]:
        prefix = self._norm(unc)
        children: list[Any] = []
        prefix_slash = prefix + "\\"
        for k, entry in sorted(self.entries.items()):
            if not k.startswith(prefix_slash):
                continue
            rest = k[len(prefix_slash):]
            if "\\" in rest or not rest:
                continue
            children.append(
                types.SimpleNamespace(
                    name=rest,
                    is_dir=lambda e=entry: e.is_dir,
                    is_file=lambda e=entry: not e.is_dir,
                    is_symlink=lambda: False,
                )
            )
        return children

    def open_file(self, unc: str, mode: str = "rb") -> Any:
        key = self._norm(unc)
        if "r" in mode and "+" not in mode:
            entry = self.entries.get(key)
            if entry is None or entry.is_dir:
                raise FileNotFoundError(key)
            return io.BytesIO(bytes(entry.data))

        parent = key.rsplit("\\", 1)[0]
        self.makedirs(parent, exist_ok=True)
        buf = bytearray()
        entries = self.entries

        class _WriteHandle(io.BytesIO):
            def close(self) -> None:
                entries[key] = _SmbEntry(is_dir=False, data=bytearray(self.getvalue()))
                super().close()

        return _WriteHandle(buf)

    def replace(self, src: str, dst: str) -> None:
        s_key = self._norm(src)
        d_key = self._norm(dst)
        if s_key not in self.entries:
            raise FileNotFoundError(s_key)
        self.entries[d_key] = self.entries.pop(s_key)

    def remove(self, unc: str) -> None:
        key = self._norm(unc)
        entry = self.entries.get(key)
        if entry is None or entry.is_dir:
            raise FileNotFoundError(key)
        del self.entries[key]

    def rmdir(self, unc: str) -> None:
        key = self._norm(unc)
        self.entries.pop(key, None)


# ---------------------------------------------------------------------------
# Portable Library / HTTP Helpers
# ---------------------------------------------------------------------------


def init_portable_library(root: Path, library_id: str = "lib-e2e-01", alias: str = "T7-E2E") -> LocalFsTransport:
    """Create canonical `.localalbum/` structure with `library.json`."""
    transport = LocalFsTransport(root)
    for rel in (
        LOCALALBUM_DIR,
        SNAPSHOTS_DIR_REL,
        PATCHES_DIR_REL,
        DELTAS_DIR_REL,
        MODELS_DIR_REL,
        THUMBS_DIR_REL,
    ):
        transport.makedirs(rel)
    meta = LibraryMetadata(libraryId=library_id, alias=alias, createdAtMs=1_700_000_000_000)
    transport.write_bytes_atomic(LIBRARY_JSON_REL, meta.to_json().encode("utf-8"))
    return transport


def make_patch_zip_bytes(
    created_at_ms: int,
    tables: Mapping[str, Sequence[Mapping[str, Any]]],
    *,
    spaces: Sequence[str] = (),
) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("manifest.json", json.dumps({"createdAtMs": created_at_ms, "spaces": list(spaces)}))
        for table, rows in tables.items():
            ndjson = "\n".join(json.dumps(dict(r), ensure_ascii=False) for r in rows) + ("\n" if rows else "")
            zf.writestr(f"{table}.ndjson", ndjson)
    return buf.getvalue()


def http_request(
    url: str,
    *,
    method: str = "GET",
    json_body: Any = None,
    raw_body: bytes | None = None,
    headers: Mapping[str, str] | None = None,
    timeout: float = 10.0,
) -> tuple[int, dict[str, str], bytes]:
    """Stdlib HTTP request helper returning `(status, lower_headers, body_bytes)` without raising on 4xx/5xx."""
    hdrs = {k: v for k, v in (headers or {}).items()}
    data: bytes | None = raw_body
    if json_body is not None:
        data = json.dumps(json_body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return int(resp.status), {k.lower(): v for k, v in resp.headers.items()}, resp.read()
    except urllib.error.HTTPError as err:
        return int(err.code), {k.lower(): v for k, v in err.headers.items()}, err.read()


def encode_multipart_form(
    fields: Mapping[str, str],
    files: Mapping[str, tuple[str, bytes, str]],
) -> tuple[bytes, str]:
    """Encode a `multipart/form-data` payload for stdlib `urllib.request`."""
    boundary = f"----LocalAlbumBoundary{uuid.uuid4().hex}"
    chunks: list[bytes] = []
    for k, v in fields.items():
        chunks.append(
            (
                f"--{boundary}\r\n"
                f'Content-Disposition: form-data; name="{k}"\r\n\r\n'
                f"{v}\r\n"
            ).encode("utf-8")
        )
    for field_name, (filename, content, content_type) in files.items():
        chunks.append(
            (
                f"--{boundary}\r\n"
                f'Content-Disposition: form-data; name="{field_name}"; filename="{filename}"\r\n'
                f"Content-Type: {content_type}\r\n\r\n"
            ).encode("utf-8")
            + content
            + b"\r\n"
        )
    chunks.append(f"--{boundary}--\r\n".encode("utf-8"))
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def reference_media_key(library_id: str, rel_path: str, file_size: int, data: bytes) -> str:
    """Independent reference implementation of the `.localalbum/` / `MediaLocator.kt` mediaKey spec."""
    norm_rel = posixpath.normpath(rel_path.strip("/"))
    fp_head = hashlib.sha256(data[:4096]).hexdigest()
    raw = f"{library_id}\0{norm_rel}\0{file_size}\0{fp_head}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def reference_face_key(media_key: str, left: float, top: float, right: float, bottom: float) -> str:
    """Independent reference implementation of the `.localalbum/` / `MediaLocator.kt` faceKey spec."""
    def q(v: float) -> int:
        clamped = max(0.0, min(1.0, float(v)))
        if clamped == 0.0:
            return 0
        return int(
            (Decimal(str(clamped)) * Decimal(1000)).quantize(Decimal("1"), rounding=ROUND_HALF_UP)
        )

    raw = f"{media_key.lower()}\0{q(left)},{q(top)},{q(right)},{q(bottom)}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


sys.modules.setdefault("e2e_req_helpers", sys.modules[__name__])

