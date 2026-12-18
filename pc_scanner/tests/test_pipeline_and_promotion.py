from __future__ import annotations

import hashlib
import io
import json
import logging
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import numpy as np
import onnx
from onnx import TensorProto, helper
from PIL import Image
import pytest

from localalbum_scanner.pipeline import (
    CODEC_FLOAT32_LE,
    CODEC_SQ8_V1,
    STAGE_FACE,
    STAGE_OCR,
    STAGE_QUALITY,
    STAGE_SCENE,
    STAGE_SEMANTIC,
    BatchConfig,
    FaceDetection,
    ImagePipelineRunner,
    MediaWorkItem,
    OcrResult,
    PipelineBackends,
    QualityResult,
    SceneResult,
    SemanticResult,
    SemanticVectorSpace,
    StageModelConfig,
    StagePromotionPlanner,
    StageState,
    TextCompanionConfig,
    VlmCaptionClient,
    compute_space_id,
    decode_embedding,
    encode_embedding_float32,
    encode_embedding_sq8,
    export_text_companion_package,
    write_webp_thumbnails,
)
from localalbum_scanner.protocol import (
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    thumb_rel_path,
)
from localalbum_scanner.workspace import LOCALALBUM_SESSION_PREFIX

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPTS_DIR = REPO_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import package_model_zip as pmz  # noqa: E402


# ---------------------------------------------------------------------------
# Test Helpers & Fakes
# ---------------------------------------------------------------------------


class InMemoryFakeTransport:
    """Duck-typed StorageTransport matching transport.StorageTransport interface."""

    def __init__(self, root: Path) -> None:
        self.root = root
        self.root.mkdir(parents=True, exist_ok=True)
        self.written: dict[str, bytes] = {}

    def list_rel_files(self, rel_dir: str = "") -> list[str]:
        base = self.root / rel_dir if rel_dir else self.root
        if not base.exists():
            return []
        return sorted(
            p.relative_to(self.root).as_posix()
            for p in base.rglob("*")
            if p.is_file()
        )

    def read_bytes(self, rel_path: str) -> bytes:
        return (self.root / rel_path).read_bytes()

    def stream_to_file(self, rel_path: str, local_path: Path) -> int:
        data = self.read_bytes(rel_path)
        local_path.parent.mkdir(parents=True, exist_ok=True)
        local_path.write_bytes(data)
        return len(data)

    def write_bytes_atomic(self, rel_path: str, data: bytes) -> None:
        target = self.root / rel_path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        self.written[rel_path] = data

    def exists(self, rel_path: str) -> bool:
        return (self.root / rel_path).exists()

    def stat(self, rel_path: str) -> Any:
        return (self.root / rel_path).stat()


def _write_png(path: Path, size: tuple[int, int], color: tuple[int, int, int]) -> bytes:
    path.parent.mkdir(parents=True, exist_ok=True)
    img = Image.new("RGB", size, color)
    buf = io.BytesIO()
    img.save(buf, format="PNG")
    raw = buf.getvalue()
    path.write_bytes(raw)
    return raw


def _make_text_encoder_onnx(
    input_names: list[str],
    *,
    seq_len: int = 64,
    embedding_dim: int = 128,
    dtype: int = TensorProto.INT64,
    ir_version: int = 9,
) -> bytes:
    inputs = [
        helper.make_tensor_value_info(name, dtype, ["B", seq_len])
        for name in input_names
    ]
    outputs = [
        helper.make_tensor_value_info("text_embeds", TensorProto.FLOAT, ["B", embedding_dim])
    ]
    nodes = [
        helper.make_node("Cast", inputs=[input_names[0]], outputs=["cast_ids"], to=TensorProto.FLOAT),
        helper.make_node(
            "ReduceMean",
            inputs=["cast_ids"],
            outputs=["pooled"],
            axes=[1],
            keepdims=1,
        ),
    ]
    if len(input_names) > 1:
        # Ensure all inputs are consumed in the graph
        prev = "pooled"
        for idx, extra_in in enumerate(input_names[1:], start=1):
            c_out = f"cast_{idx}"
            r_out = f"red_{idx}"
            a_out = f"add_{idx}"
            nodes.append(helper.make_node("Cast", inputs=[extra_in], outputs=[c_out], to=TensorProto.FLOAT))
            nodes.append(helper.make_node("ReduceMean", inputs=[c_out], outputs=[r_out], axes=[1], keepdims=1))
            nodes.append(helper.make_node("Add", inputs=[prev, r_out], outputs=[a_out]))
            prev = a_out
        proj_in = prev
    else:
        proj_in = "pooled"

    w = onnx.numpy_helper.from_array(
        np.ones((1, embedding_dim), dtype=np.float32) * 0.01,
        name="proj_w",
    )
    nodes.append(helper.make_node("MatMul", inputs=[proj_in, "proj_w"], outputs=["text_embeds"]))

    graph = helper.make_graph(nodes, "text_encoder", inputs, outputs, initializer=[w])
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
    model.ir_version = ir_version
    return model.SerializeToString()


@dataclass
class FakeSemanticBackend:
    provider_id: str = "imported:semantic:siglip2_base"
    model_id: str = "siglip2-base"
    model_version: int = 2
    embedding_dim: int = 8
    codec_id: str = CODEC_FLOAT32_LE

    @property
    def space_id(self) -> str:
        return compute_space_id(
            self.provider_id,
            self.model_id,
            self.model_version,
            self.embedding_dim,
            self.codec_id,
        )

    def embed_images(self, image_paths: list[Path]) -> list[SemanticResult]:
        out: list[SemanticResult] = []
        for idx, _ in enumerate(image_paths):
            vec = [0.0] * self.embedding_dim
            vec[idx % self.embedding_dim] = 1.0
            out.append(
                SemanticResult(
                    vector=vec,
                    space_id=self.space_id,
                    codec_id=self.codec_id,
                    model_version=self.model_version,
                )
            )
        return out


@dataclass
class FakeSceneBackend:
    provider_id: str = "pc:scene:eva02"
    model_id: str = "eva02-scene"
    model_version: int = 1

    def classify_scenes(self, image_paths: list[Path]) -> list[SceneResult]:
        return [
            SceneResult(scene_type="landscape", media_domain="photo", labels=["mountain", "sky"], confidence=0.95)
            for _ in image_paths
        ]


@dataclass
class FakeFaceBackend:
    provider_id: str = "pc:face:insightface_buffalo_l"
    model_id: str = "buffalo_l"
    model_version: int = 3

    def detect_faces(self, image_paths: list[Path]) -> list[list[FaceDetection]]:
        emb = [1.0 / np.sqrt(512.0)] * 512
        return [
            [
                FaceDetection(
                    box_norm=(0.2, 0.1, 0.6, 0.7),
                    embedding=emb,
                    confidence=0.99,
                )
            ]
            for _ in image_paths
        ]


@dataclass
class FakeOcrBackend:
    provider_id: str = "pc:ocr:ppocrv5_server"
    model_id: str = "ppocrv5-server"
    model_version: int = 1
    batches_seen: list[int] = None  # type: ignore[assignment]

    def __post_init__(self) -> None:
        if self.batches_seen is None:
            self.batches_seen = []

    def recognize_text(self, image_paths: list[Path]) -> list[OcrResult]:
        self.batches_seen.append(len(image_paths))
        return [OcrResult(text=f"Invoice #{idx + 1}", confidence=0.92) for idx, _ in enumerate(image_paths)]


@dataclass
class FakeQualityBackend:
    provider_id: str = "pc:quality:musiq"
    model_id: str = "musiq-spaq"
    model_version: int = 1

    def score_quality(self, image_paths: list[Path]) -> list[QualityResult]:
        return [QualityResult(score=0.88, sharpness=120.0, aesthetic_score=0.85) for _ in image_paths]


# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------


def test_batch_config_for_device_exact_sizes_and_validation() -> None:
    cuda = BatchConfig.for_device("cuda")
    assert (cuda.batch_size, cuda.ocr_batch_size) == (32, 16)

    dml = BatchConfig.for_device("DirectML")
    assert (dml.batch_size, dml.ocr_batch_size) == (16, 8)

    mps = BatchConfig.for_device("mps")
    assert (mps.batch_size, mps.ocr_batch_size) == (16, 8)

    tuned = BatchConfig.resolve("cuda", 48, 8)
    assert (tuned.device, tuned.batch_size, tuned.ocr_batch_size) == ("cuda", 48, 8)
    assert BatchConfig.resolve("cpu", None, None) == BatchConfig.for_device("cpu")
    try:
        BatchConfig.resolve("cuda", 65, 16)
        raise AssertionError("image batch above 64 must be rejected")
    except ValueError:
        pass

    cpu = BatchConfig.for_device("cpu")
    assert (cpu.batch_size, cpu.ocr_batch_size) == (4, 4)

    with pytest.raises(ValueError):
        BatchConfig.for_device("tpu-unknown")


def test_semantic_vector_space_and_embedding_codec_roundtrip() -> None:
    space = SemanticVectorSpace(
        provider_id="imported:semantic:siglip2_base",
        model_id="siglip2-base",
        model_version=1,
        dimension=768,
    )
    expected_canonical = "\u001f".join(
        [
            "semantic-space-v1",
            "imported:semantic:siglip2_base",
            "siglip2-base",
            "1",
            "768",
            "float32-le",
            "1",
        ]
    ).encode("utf-8")
    assert space.space_id == "sem:" + hashlib.sha256(expected_canonical).hexdigest()

    vec = [float(i - 8) / 10.0 for i in range(16)]
    f32_blob = encode_embedding_float32(vec)
    assert len(f32_blob) == 64
    assert decode_embedding(f32_blob) == pytest.approx(vec, abs=1e-6)

    sq8_blob = encode_embedding_sq8(vec)
    assert len(sq8_blob) == 12 + 16
    decoded_sq8 = decode_embedding(sq8_blob)
    assert decoded_sq8 == pytest.approx(vec, abs=0.02)


def test_stage_promotion_planner_skips_unchanged_pc_high_and_selects_mobile_or_upgraded() -> None:
    backends = PipelineBackends(
        semantic=FakeSemanticBackend(model_version=2),
        scene=FakeSceneBackend(model_version=1),
        face=FakeFaceBackend(model_version=3),
        ocr=FakeOcrBackend(model_version=1),
        quality=FakeQualityBackend(model_version=1),
    )
    planner = StagePromotionPlanner(backends)

    mk_new = "a" * 64
    mk_unchanged = "b" * 64
    mk_mobile = "c" * 64
    mk_upgraded = "d" * 64

    existing = {
        mk_unchanged: [
            StageState(STAGE_SEMANTIC, "imported:semantic:siglip2_base", 2, "PC_HIGH"),
            StageState(STAGE_SCENE, "pc:scene:eva02", 1, "PC_HIGH"),
            StageState(STAGE_FACE, "pc:face:insightface_buffalo_l", 3, "PC_HIGH"),
            StageState(STAGE_OCR, "pc:ocr:ppocrv5_server", 1, "PC_HIGH"),
            StageState(STAGE_QUALITY, "pc:quality:musiq", 1, "PC_HIGH"),
        ],
        mk_mobile: [
            StageState(STAGE_SEMANTIC, "imported:semantic:siglip2_base", 2, "MOBILE_FALLBACK"),
            StageState(STAGE_SCENE, "pc:scene:eva02", 1, "PC_HIGH"),
            StageState(STAGE_FACE, "pc:face:insightface_buffalo_l", 3, "MOBILE_FALLBACK"),
            StageState(STAGE_OCR, "pc:ocr:ppocrv5_server", 1, "PC_HIGH"),
            StageState(STAGE_QUALITY, "pc:quality:musiq", 1, "PC_HIGH"),
        ],
        mk_upgraded: [
            StageState(STAGE_SEMANTIC, "imported:semantic:siglip2_base", 1, "PC_HIGH"),
            StageState(STAGE_SCENE, "pc:scene:old_mobilenet", 1, "PC_HIGH"),
            StageState(STAGE_FACE, "pc:face:insightface_buffalo_l", 3, "PC_HIGH"),
            StageState(STAGE_OCR, "pc:ocr:ppocrv5_server", 1, "PC_HIGH"),
            StageState(STAGE_QUALITY, "pc:quality:musiq", 1, "PC_HIGH"),
        ],
    }

    plan = planner.plan_batch([mk_new, mk_unchanged, mk_mobile, mk_upgraded], existing)
    assert plan[mk_new] == [STAGE_SEMANTIC, STAGE_SCENE, STAGE_FACE, STAGE_OCR, STAGE_QUALITY]
    assert mk_unchanged not in plan
    assert plan[mk_mobile] == [STAGE_SEMANTIC, STAGE_FACE]
    assert plan[mk_upgraded] == [STAGE_SEMANTIC, STAGE_SCENE]


def test_export_text_companion_package_passes_package_model_zip_validation(tmp_path: Path) -> None:
    # 1) SentencePiece 2-input package
    sp_onnx = _make_text_encoder_onnx(["input_ids", "attention_mask"], seq_len=64, embedding_dim=768)
    tok_json = json.dumps(
        {
            "version": "1.0",
            "model": {
                "type": "Unigram",
                "vocab": [["<unk>", 0.0], ["<s>", 0.0], ["</s>", 0.0], ["\u2581cat", -1.2]],
            },
        }
    ).encode("utf-8")

    sp_zip = tmp_path / "siglip2" / "text_package.zip"
    export_text_companion_package(
        TextCompanionConfig(
            provider_id="imported:semantic:siglip2_base",
            model_id="siglip2-base-patch16-224",
            display_name="SigLIP2 Base (Text Companion)",
            model_version=1,
            embedding_dim=768,
            tokenizer_type="sentencepiece",
            text_model_bytes=sp_onnx,
            max_seq_len=64,
            lowercase=True,
            nfkc_normalize=True,
            skip_english_translation=True,
            pooling="eos",
            input_bindings={
                "input_ids": "input_ids",
                "attention_mask": "attention_mask",
                "token_type_ids": None,
                "dtype": "int64",
            },
            tokenizer_json_bytes=tok_json,
        ),
        sp_zip,
    )
    report_sp = pmz.validate_zip(sp_zip)
    assert report_sp.manifest["schemaVersion"] == 2
    assert report_sp.manifest["mode"] == "text_only_companion"
    assert "visualModel" not in report_sp.manifest["files"]

    # 2) WordPiece 3-input package
    wp_onnx = _make_text_encoder_onnx(
        ["input_ids", "attention_mask", "token_type_ids"],
        seq_len=32,
        embedding_dim=512,
    )
    wp_zip = tmp_path / "bge" / "text_package.zip"
    export_text_companion_package(
        TextCompanionConfig(
            provider_id="imported:semantic:bge_small_zh",
            model_id="bge-small-zh-v1.5",
            display_name="BGE Small ZH (Text Companion)",
            model_version=2,
            embedding_dim=512,
            tokenizer_type="wordpiece",
            text_model_bytes=wp_onnx,
            max_seq_len=32,
            pooling="cls",
            skip_english_translation=True,
            input_bindings={
                "input_ids": "input_ids",
                "attention_mask": "attention_mask",
                "token_type_ids": "token_type_ids",
                "dtype": "int64",
            },
            vocab_txt_bytes=b"[PAD]\n[UNK]\n[CLS]\n[SEP]\nhello\n",
        ),
        wp_zip,
    )
    report_wp = pmz.validate_zip(wp_zip)
    assert report_wp.manifest["mode"] == "text_only_companion"
    assert report_wp.assets["vocab_txt_size"] == 5

    # 3) Byte-BPE 1-input package
    bpe_onnx = _make_text_encoder_onnx(["tokens"], seq_len=77, embedding_dim=512, dtype=TensorProto.INT32)
    bpe_zip = tmp_path / "clip_bpe" / "text_package.zip"
    export_text_companion_package(
        TextCompanionConfig(
            provider_id="imported:semantic:cn_clip_b16",
            model_id="cn-clip-vit-b16",
            display_name="CN-CLIP B16 Text",
            model_version=1,
            embedding_dim=512,
            tokenizer_type="byte_bpe",
            text_model_bytes=bpe_onnx,
            max_seq_len=77,
            vocab_bytes=json.dumps({"<|startoftext|>": 49406, "<|endoftext|>": 49407, "hi": 1}).encode("utf-8"),
            merges_bytes=b"#version: 0.2\nh i\n",
        ),
        bpe_zip,
    )
    report_bpe = pmz.validate_zip(bpe_zip)
    assert report_bpe.manifest["mode"] == "text_only_companion"

    # Reject multi-input model without input_bindings or bad ir_version
    with pytest.raises(ValueError):
        export_text_companion_package(
            TextCompanionConfig(
                provider_id="imported:semantic:bad_multi",
                model_id="bad-multi",
                display_name="Bad Multi",
                model_version=1,
                embedding_dim=512,
                tokenizer_type="wordpiece",
                text_model_bytes=wp_onnx,
                max_seq_len=32,
                vocab_txt_bytes=b"[PAD]\nhello\n",
            ),
            tmp_path / "bad.zip",
        )


def test_webp_thumbnails_dimensions_no_upscale_and_face_crops(tmp_path: Path) -> None:
    transport = InMemoryFakeTransport(tmp_path / "nas")

    # Large landscape image -> grid 256x256, preview 1280x640, face 192x192
    large_path = tmp_path / "large.png"
    large_bytes = _write_png(large_path, (2400, 1200), (40, 120, 200))
    mk_large = compute_media_key("lib-1", "2026/large.png", len(large_bytes), compute_fingerprint_head(large_bytes))
    face_det = FaceDetection(box_norm=(0.25, 0.2, 0.55, 0.8), embedding=[0.1] * 512).with_media_key(mk_large)
    assert face_det.face_key == compute_face_key(mk_large, (0.25, 0.2, 0.55, 0.8))

    written = write_webp_thumbnails(transport, mk_large, large_path, faces=[face_det])
    grid_rel = thumb_rel_path("grid", mk_large)
    prev_rel = thumb_rel_path("preview", mk_large)
    face_rel = thumb_rel_path("faces", face_det.face_key)  # type: ignore[arg-type]
    assert set(written.keys()) == {grid_rel, prev_rel, face_rel}

    with Image.open(io.BytesIO(transport.read_bytes(grid_rel))) as im_g:
        assert im_g.format == "WEBP"
        assert im_g.size == (256, 256)
    with Image.open(io.BytesIO(transport.read_bytes(prev_rel))) as im_p:
        assert im_p.format == "WEBP"
        assert im_p.size == (1280, 640)
    with Image.open(io.BytesIO(transport.read_bytes(face_rel))) as im_f:
        assert im_f.format == "WEBP"
        assert im_f.size == (192, 192)

    # Small image (640x480) -> preview must NOT upscale beyond 640x480
    small_path = tmp_path / "small.png"
    small_bytes = _write_png(small_path, (640, 480), (100, 50, 50))
    mk_small = compute_media_key("lib-1", "2026/small.png", len(small_bytes), compute_fingerprint_head(small_bytes))

    # Also verify FaceDetection with pre-cropped bytes -> 192x192 WebP face thumb
    crop_buf = io.BytesIO()
    Image.new("RGB", (64, 64), (220, 180, 140)).save(crop_buf, format="PNG")
    face_with_crop = FaceDetection(
        box_norm=(0.1, 0.1, 0.3, 0.3),
        embedding=[0.2] * 512,
        crop_bytes=crop_buf.getvalue(),
    ).with_media_key(mk_small)
    write_webp_thumbnails(transport, mk_small, small_path, faces=[face_with_crop])
    with Image.open(io.BytesIO(transport.read_bytes(thumb_rel_path("preview", mk_small)))) as im_sp:
        assert im_sp.size == (640, 480)
    with Image.open(io.BytesIO(transport.read_bytes(thumb_rel_path("faces", face_with_crop.face_key)))) as im_fc:  # type: ignore[arg-type]
        assert im_fc.format == "WEBP"
        assert im_fc.size == (192, 192)


def test_runner_skips_stream_for_unchanged_pc_high_items(tmp_path: Path) -> None:
    lib_dir = tmp_path / "lib_skip"
    transport = InMemoryFakeTransport(lib_dir)
    rel = "2026/already_pc_high.png"
    raw = _write_png(lib_dir / rel, (128, 128), (10, 20, 30))
    mk = compute_media_key("lib-1", rel, len(raw), compute_fingerprint_head(raw))

    stream_calls: list[str] = []
    orig_stream = transport.stream_to_file

    def tracked_stream(rp: str, lp: Path) -> int:
        stream_calls.append(rp)
        return orig_stream(rp, lp)

    transport.stream_to_file = tracked_stream  # type: ignore[method-assign]

    backends = PipelineBackends(semantic=FakeSemanticBackend(model_version=2, codec_id=CODEC_SQ8_V1))
    item = MediaWorkItem(
        media_key=mk,
        rel_path=rel,
        existing_states=[StageState(STAGE_SEMANTIC, "imported:semantic:siglip2_base", 2, "PC_HIGH")],
        generate_thumbnails=False,
    )
    runner = ImagePipelineRunner(backends, batch_config=BatchConfig.for_device("cpu"))
    res = runner.run_batches(transport, [item], base_tmp=tmp_path / "scratch")
    assert len(res) == 1
    assert res[0].executed_stages == []
    assert stream_calls == []


def test_vlm_caption_client_and_bounded_batch_zero_temp_residue(tmp_path: Path) -> None:
    lib_dir = tmp_path / "portable_lib"
    transport = InMemoryFakeTransport(lib_dir)

    items: list[MediaWorkItem] = []
    for i in range(5):
        rel = f"2026/IMG_{i:04d}.png"
        raw = _write_png(lib_dir / rel, (320, 240), (i * 40, 80, 160))
        mk = compute_media_key("lib-1", rel, len(raw), compute_fingerprint_head(raw))
        items.append(MediaWorkItem(media_key=mk, rel_path=rel))

    def fake_openai_request(url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float) -> dict[str, Any]:
        assert url == "http://127.0.0.1:8000/v1/chat/completions"
        assert headers["Authorization"] == "Bearer test-key"
        return {
            "choices": [
                {
                    "message": {
                        "content": '```json\n{"aiLabels": ["sunset", "beach"], "sceneType": "coastal", "mediaDomain": "travel", "vlmSummary": "Sunset over calm ocean waves"}\n```'
                    }
                }
            ]
        }

    ocr_backend = FakeOcrBackend()
    backends = PipelineBackends(
        semantic=FakeSemanticBackend(),
        scene=FakeSceneBackend(),
        face=FakeFaceBackend(),
        ocr=ocr_backend,
        quality=FakeQualityBackend(),
        vlm=VlmCaptionClient("http://127.0.0.1:8000", api_key="test-key", request_fn=fake_openai_request),
    )

    runner = ImagePipelineRunner(backends, batch_config=BatchConfig.for_device("cpu"))
    scratch_base = tmp_path / "scratch_tmp"

    observed_batch_leftovers: list[tuple[int, list[str]]] = []

    def check_after_batch(batch_idx: int, ws_root: Path) -> None:
        leftover = [p.name for p in ws_root.iterdir()]
        observed_batch_leftovers.append((batch_idx, leftover))

    results = runner.run_batches(
        transport,
        items,
        base_tmp=scratch_base,
        run_vlm=True,
        on_batch_complete=check_after_batch,
    )

    assert len(results) == 5
    # cpu batch_size=4 -> 2 batches (4 items + 1 item), each batch dir deleted immediately
    assert observed_batch_leftovers == [(0, []), (1, [])]
    assert ocr_backend.batches_seen == [4, 1]
    assert all(r.vlm is not None and r.vlm.ai_labels == ["sunset", "beach"] for r in results)
    assert all("Sunset over calm ocean waves" in r.fts_text for r in results)
    assert all(st.tier == "PC_HIGH" for r in results for st in r.updated_states)

    # Zero SessionWorkspace residue
    assert list(scratch_base.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

    # Even if a backend crashes mid-batch, SessionWorkspace leaves zero temp residue
    class FailingSemanticBackend(FakeSemanticBackend):
        def embed_images(self, image_paths: list[Path]) -> list[SemanticResult]:
            raise RuntimeError("simulated GPU OOM")

    failing_runner = ImagePipelineRunner(
        PipelineBackends(semantic=FailingSemanticBackend()),
        batch_config=BatchConfig.for_device("cpu"),
    )
    with pytest.raises(RuntimeError, match="simulated GPU OOM"):
        failing_runner.run_batches(transport, items[:2], base_tmp=scratch_base)
    assert list(scratch_base.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_export_text_companion_package_rejects_empty_onnx_graph_and_missing_bpe_special_tokens(
    tmp_path: Path,
) -> None:
    # 1) Zero-node ONNX graph must be rejected before writing zip
    empty_graph = helper.make_graph(
        [],
        "empty_text_encoder",
        [helper.make_tensor_value_info("input_ids", TensorProto.INT64, ["B", 77])],
        [helper.make_tensor_value_info("text_embeds", TensorProto.FLOAT, ["B", 128])],
    )
    empty_model = helper.make_model(empty_graph, opset_imports=[helper.make_opsetid("", 17)])
    empty_model.ir_version = 9

    empty_zip = tmp_path / "empty_graph.zip"
    with pytest.raises(ValueError, match="node"):
        export_text_companion_package(
            TextCompanionConfig(
                provider_id="imported:semantic:empty_nodes",
                model_id="empty-nodes",
                display_name="Empty Nodes",
                model_version=1,
                embedding_dim=128,
                tokenizer_type="byte_bpe",
                text_model_bytes=empty_model.SerializeToString(),
                max_seq_len=77,
                vocab_bytes=json.dumps({"<|startoftext|>": 49406, "<|endoftext|>": 49407}).encode("utf-8"),
                merges_bytes=b"#version: 0.2\na b\n",
            ),
            empty_zip,
        )
    assert not empty_zip.exists()

    valid_bpe_onnx = _make_text_encoder_onnx(["input_ids"], seq_len=77, embedding_dim=128)

    # 2) byte_bpe missing sotTokenId in vocab must be rejected before writing zip
    missing_sot_zip = tmp_path / "missing_sot.zip"
    with pytest.raises(ValueError, match="sotTokenId"):
        export_text_companion_package(
            TextCompanionConfig(
                provider_id="imported:semantic:missing_sot",
                model_id="missing-sot",
                display_name="Missing SOT",
                model_version=1,
                embedding_dim=128,
                tokenizer_type="byte_bpe",
                text_model_bytes=valid_bpe_onnx,
                max_seq_len=77,
                vocab_bytes=json.dumps({"<|endoftext|>": 49407, "hi": 1}).encode("utf-8"),
                merges_bytes=b"#version: 0.2\nh i\n",
            ),
            missing_sot_zip,
        )
    assert not missing_sot_zip.exists()

    # 3) byte_bpe missing eotTokenId in vocab must be rejected before writing zip
    missing_eot_zip = tmp_path / "missing_eot.zip"
    with pytest.raises(ValueError, match="eotTokenId"):
        export_text_companion_package(
            TextCompanionConfig(
                provider_id="imported:semantic:missing_eot",
                model_id="missing-eot",
                display_name="Missing EOT",
                model_version=1,
                embedding_dim=128,
                tokenizer_type="byte_bpe",
                text_model_bytes=valid_bpe_onnx,
                max_seq_len=77,
                vocab_bytes=json.dumps({"<|startoftext|>": 49406, "hi": 1}).encode("utf-8"),
                merges_bytes=b"#version: 0.2\nh i\n",
            ),
            missing_eot_zip,
        )
    assert not missing_eot_zip.exists()


def test_runner_skips_corrupt_image_without_crashing_remaining_batch(
    tmp_path: Path,
    caplog: pytest.LogCaptureFixture,
) -> None:
    lib_dir = tmp_path / "lib_corrupt"
    transport = InMemoryFakeTransport(lib_dir)

    corrupt_rel = "DCIM/corrupt.jpg"
    corrupt_path = lib_dir / corrupt_rel
    corrupt_path.parent.mkdir(parents=True, exist_ok=True)
    corrupt_bytes = b"not-a-valid-jpeg-image-payload"
    corrupt_path.write_bytes(corrupt_bytes)
    corrupt_mk = compute_media_key(
        "lib-1",
        corrupt_rel,
        len(corrupt_bytes),
        compute_fingerprint_head(corrupt_bytes),
    )

    valid_rel = "DCIM/valid.jpg"
    valid_path = lib_dir / valid_rel
    img = Image.new("RGB", (640, 480), (20, 140, 220))
    buf = io.BytesIO()
    img.save(buf, format="JPEG")
    valid_bytes = buf.getvalue()
    valid_path.write_bytes(valid_bytes)
    valid_mk = compute_media_key(
        "lib-1",
        valid_rel,
        len(valid_bytes),
        compute_fingerprint_head(valid_bytes),
    )

    def fake_vlm_req(
        url: str, headers: dict[str, str], payload: dict[str, Any], timeout: float
    ) -> dict[str, Any]:
        return {
            "choices": [
                {
                    "message": {
                        "content": json.dumps(
                            {
                                "aiLabels": ["blue", "sky"],
                                "sceneType": "outdoor",
                                "mediaDomain": "photo",
                                "vlmSummary": "Clear blue test frame",
                            }
                        )
                    }
                }
            ]
        }

    backends = PipelineBackends(
        semantic=FakeSemanticBackend(),
        scene=FakeSceneBackend(),
        face=FakeFaceBackend(),
        ocr=FakeOcrBackend(),
        quality=FakeQualityBackend(),
        vlm=VlmCaptionClient("http://127.0.0.1:8000", api_key="k", request_fn=fake_vlm_req),
    )
    runner = ImagePipelineRunner(backends, batch_config=BatchConfig.for_device("cpu"))
    scratch_base = tmp_path / "scratch_corrupt"

    with caplog.at_level(logging.WARNING, logger="localalbum_scanner.pipeline"):
        results = runner.run_batches(
            transport,
            [
                MediaWorkItem(media_key=corrupt_mk, rel_path=corrupt_rel, generate_thumbnails=True),
                MediaWorkItem(media_key=valid_mk, rel_path=valid_rel, generate_thumbnails=True),
            ],
            base_tmp=scratch_base,
            run_vlm=True,
        )

    assert [r.media_key for r in results] == [valid_mk]
    res = results[0]
    assert res.semantic is not None and len(res.semantic.vector) == 8
    assert res.scene is not None and res.scene.labels == ["mountain", "sky"]
    assert len(res.faces) == 1 and res.faces[0].face_key is not None
    assert res.ocr is not None and "Invoice #1" in res.ocr.text
    assert res.quality is not None and res.quality.score == pytest.approx(0.88)
    assert res.vlm is not None and res.vlm.ai_labels == ["blue", "sky"]

    # Valid thumbnails written; zero thumbnails written for corrupt item
    assert transport.exists(thumb_rel_path("grid", valid_mk))
    assert transport.exists(thumb_rel_path("preview", valid_mk))
    assert transport.exists(thumb_rel_path("faces", res.faces[0].face_key))  # type: ignore[arg-type]
    assert not transport.exists(thumb_rel_path("grid", corrupt_mk))
    assert not transport.exists(thumb_rel_path("preview", corrupt_mk))

    # Redacted warning logged without leaking raw file paths or filenames
    warnings = [rec.getMessage() for rec in caplog.records if rec.levelno == logging.WARNING]
    assert any(corrupt_mk[:12] in msg for msg in warnings)
    for msg in warnings:
        assert "corrupt.jpg" not in msg
        assert "DCIM/" not in msg
        assert str(tmp_path) not in msg

    # Zero SessionWorkspace residue
    assert list(scratch_base.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_scan_tuning_presets_sq8_export_and_runner_pause_streaming(tmp_path: Path) -> None:
    import threading
    from localalbum_scanner.pipeline import (
        CODEC_FLOAT32_LE,
        CODEC_SQ8_V1,
        SCAN_PRESETS,
        ScanTuningConfig,
    )

    assert set(SCAN_PRESETS.keys()) == {"fast", "balanced", "deep"}
    fast_cfg = ScanTuningConfig.from_preset("fast")
    assert fast_cfg.embedding_codec == CODEC_SQ8_V1
    assert fast_cfg.video_frame_mode == "keyframes"
    assert fast_cfg.video_ocr_mode == "off"

    with pytest.raises(ValueError):
        ScanTuningConfig.from_preset("unknown-preset")
    with pytest.raises(ValueError):
        ScanTuningConfig(decode_workers=99)

    sem = SemanticResult(
        vector=[0.2, 0.4, -0.6, 0.8],
        space_id="sem:clip:v1",
        codec_id=CODEC_FLOAT32_LE,
        model_version=1,
    )
    sq8_dict = sem.to_dict(codec_id=CODEC_SQ8_V1, include_vector=False)
    assert sq8_dict["spaceId"] == "sem:clip:v1"
    assert sq8_dict["codecId"] == CODEC_SQ8_V1
    assert "vector" not in sq8_dict

    lib_dir = tmp_path / "lib"
    transport = InMemoryFakeTransport(lib_dir)
    items: list[MediaWorkItem] = []
    for i in range(4):
        rel = f"2026/P_{i}.png"
        raw = _write_png(lib_dir / rel, (160, 120), (i * 50, 100, 120))
        mk = compute_media_key("lib-1", rel, len(raw), compute_fingerprint_head(raw))
        items.append(MediaWorkItem(media_key=mk, rel_path=rel))

    cancel_ev = threading.Event()
    seen_batches: list[int] = []

    def on_summary(_b_idx: int, _total: int, batch_res: list[Any]) -> None:
        seen_batches.append(len(batch_res))
        cancel_ev.set()

    runner = ImagePipelineRunner(
        PipelineBackends(semantic=FakeSemanticBackend()),
        batch_config=BatchConfig(device="cpu", batch_size=2, ocr_batch_size=2),
        tuning=fast_cfg,
    )
    retained = runner.run_batches(
        transport,
        items,
        base_tmp=tmp_path / "scratch",
        retain_results=False,
        cancel_event=cancel_ev,
        on_batch_summary=on_summary,
    )
    assert retained == []
    assert seen_batches == [2]


def test_scan_tuning_config_custom_fields_and_bounds() -> None:
    from localalbum_scanner.pipeline import ScanTuningConfig

    fast = ScanTuningConfig.from_preset("fast")
    deep = ScanTuningConfig.from_preset("deep")
    assert fast.generate_thumbnails is True
    assert fast.thumb_grid_quality == 76
    assert fast.decode_max_dim == 2048
    assert deep.video_interval_seconds == 1.5
    assert deep.video_timeout_seconds == 240.0
    assert deep.rgb_cache_max_mb == 1024
    assert deep.decode_max_dim == 4096

    custom = ScanTuningConfig.from_dict(
        {
            "preset": "custom",
            "videoIntervalSeconds": 2.5,
            "videoSceneThreshold": 0.25,
            "videoTimeoutSeconds": 300,
            "faceConfThreshold": 0.65,
            "maxFacesPerImage": 8,
            "faceDedupCosine": 0.72,
            "tagGeneralThreshold": 0.45,
            "tagCharacterThreshold": 0.90,
            "maxTags": 40,
            "includeRatingTags": True,
            "ocrMinConfidence": 0.62,
            "ocrMaxRegions": 64,
            "vadThreshold": 0.60,
            "vadMinSpeechMs": 400,
            "generateThumbnails": False,
            "thumbGridQuality": 75,
            "thumbPreviewQuality": 92,
            "thumbFaceQuality": 88,
            "keepPreviousSnapshots": 4,
            "maxShardMb": 128,
            "rgbCacheMaxMb": 1024,
            "decodeMaxDim": 4096,
        }
    )
    d = custom.to_dict()
    assert d["preset"] == "custom"
    assert d["videoIntervalSeconds"] == 2.5
    assert d["videoSceneThreshold"] == 0.25
    assert d["videoTimeoutSeconds"] == 300
    assert d["faceConfThreshold"] == 0.65
    assert d["maxFacesPerImage"] == 8
    assert d["faceDedupCosine"] == 0.72
    assert d["tagGeneralThreshold"] == 0.45
    assert d["tagCharacterThreshold"] == 0.90
    assert d["maxTags"] == 40
    assert d["includeRatingTags"] is True
    assert d["ocrMinConfidence"] == 0.62
    assert d["ocrMaxRegions"] == 64
    assert d["vadThreshold"] == 0.60
    assert d["vadMinSpeechMs"] == 400
    assert d["generateThumbnails"] is False
    assert d["thumbGridQuality"] == 75
    assert d["thumbPreviewQuality"] == 92
    assert d["thumbFaceQuality"] == 88
    assert d["keepPreviousSnapshots"] == 4
    assert d["maxShardMb"] == 128
    assert d["rgbCacheMaxMb"] == 1024
    assert d["decodeMaxDim"] == 4096

    for bad_kwargs in (
        {"face_conf_threshold": 1.5},
        {"thumb_grid_quality": 10},
        {"max_shard_mb": 2},
        {"rgb_cache_max_mb": 16},
        {"decode_max_dim": 512},
        {"video_timeout_seconds": 5},
    ):
        with pytest.raises(ValueError):
            ScanTuningConfig(**bad_kwargs)


def test_stage_upgrade_clears_stale_media_domain_and_preserves_semantic_face(tmp_path: Path) -> None:
    import json
    from PIL import Image
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.pipeline import (
        FaceDetection,
        OcrResult,
        PipelineBackends,
        SceneResult,
        SemanticResult,
    )

    lib_dir = tmp_path / "lib"
    (lib_dir / "DCIM").mkdir(parents=True)
    Image.new("RGB", (64, 64), (100, 150, 200)).save(lib_dir / "DCIM" / "p.jpg")

    calls = {"sem": 0, "face": 0, "scene": 0, "ocr": 0}

    class _Sem:
        provider_id = "sem_p"
        model_id = "xlmr"
        model_version = 1
        embedding_dim = 4
        space_id = "sem:test"
        def embed_images(self, paths):
            calls["sem"] += len(paths)
            return [SemanticResult(vector=[0.5, 0.5, 0.5, 0.5], space_id="sem:test", model_version=1) for _ in paths]

    class _Face:
        provider_id = "face_p"
        model_id = "antelopev2"
        model_version = 1
        def detect_faces(self, paths):
            calls["face"] += len(paths)
            return [[FaceDetection(box_norm=(0.1, 0.1, 0.4, 0.4), embedding=[1.0, 0.0], confidence=0.95)] for _ in paths]

    class _SceneV3:
        provider_id = "scene_p"
        model_id = "wd"
        model_version = 3
        def classify_scenes(self, paths):
            calls["scene"] += len(paths)
            return [SceneResult(scene_type="smile", media_domain="illustration", labels=["smile"], confidence=0.9) for _ in paths]

    class _OcrV1:
        provider_id = "ocr_p"
        model_id = "ppocr"
        model_version = 1
        def recognize_text(self, paths):
            calls["ocr"] += len(paths)
            return [OcrResult(text="OLD", regions=["OLD"], confidence=0.9) for _ in paths]

    run_scan_command(
        lib_dir,
        mode="incremental",
        generate_thumbnails=False,
        backends=PipelineBackends(semantic=_Sem(), face=_Face(), scene=_SceneV3(), ocr=_OcrV1()),
    )
    assert calls == {"sem": 1, "face": 1, "scene": 1, "ocr": 1}

    # Upgrade ONLY scene (v3->v4 returning media_domain=None) and ocr (v1->v2)
    class _SceneV4(_SceneV3):
        model_version = 4
        def classify_scenes(self, paths):
            calls["scene"] += len(paths)
            return [SceneResult(scene_type="smile", media_domain=None, labels=["smile", "微笑"], confidence=0.92) for _ in paths]

    class _OcrV2(_OcrV1):
        model_version = 2
        def recognize_text(self, paths):
            calls["ocr"] += len(paths)
            return [OcrResult(text="NEW_BGR", regions=["NEW_BGR"], confidence=0.96) for _ in paths]

    summary = run_scan_command(
        lib_dir,
        mode="stage-upgrade",
        generate_thumbnails=False,
        backends=PipelineBackends(semantic=_Sem(), face=_Face(), scene=_SceneV4(), ocr=_OcrV2()),
    )
    assert calls == {"sem": 1, "face": 1, "scene": 2, "ocr": 2}

    from localalbum_scanner.compactor import Compactor
    from localalbum_scanner.transport import LocalFsTransport

    payload, manifest = Compactor(LocalFsTransport(lib_dir)).load_current_snapshot()
    assert manifest is not None and manifest.snapshotVersion == summary["snapshotVersion"]
    media_row = payload.media[0]
    fts_row = payload.fts[0]

    assert "mediaDomain" not in media_row  # stale "illustration" cleared!
    assert media_row["ocrText"] == "NEW_BGR"
    assert "微笑" in media_row["aiLabels"]
    assert "NEW_BGR" in fts_row["ftsText"] and "微笑" in fts_row["ftsText"]
    assert len(payload.embeddings) == 1 and len(payload.faces) == 1  # untouched semantic & face preserved!


def test_web_console_accepts_smb_library_uri(tmp_path: Path, monkeypatch) -> None:
    from localalbum_scanner.transport import SmbTransport
    from localalbum_scanner.web_app import WebConsoleConfig, WebConsoleService

    svc = WebConsoleService(
        config=WebConsoleConfig(config_path=tmp_path / "console.json", run_scans_inline=True)
    )
    added = svc.add_library("smb://192.168.8.1/Renyxin7/Media/Gallery")
    assert added["library"]["path"] == "smb://192.168.8.1/Renyxin7/Media/Gallery"
    assert added["library"]["alias"] == "Gallery"
    assert added["library"]["isRemote"] is True
    assert added["library"]["exists"] is True

    roots = svc.list_fs_roots()
    assert any(r["path"] == "smb://192.168.8.1/Renyxin7" for r in roots["roots"])

    monkeypatch.setattr(
        SmbTransport,
        "list_child_dirs",
        lambda self, rel_dir="", *, show_hidden=False: [
            {"name": "Gallery", "relPath": "Gallery", "hasLocalAlbum": True},
        ],
    )
    monkeypatch.setattr(SmbTransport, "exists", lambda self, rel_path: False)
    listing = svc.list_fs_dirs("smb://192.168.8.1/Renyxin7/Media")
    assert listing["isRemote"] is True
    assert listing["currentPath"] == "smb://192.168.8.1/Renyxin7/Media"
    assert listing["parentPath"] == "smb://192.168.8.1/Renyxin7"
    assert listing["entries"] == [
        {
            "name": "Gallery",
            "path": "smb://192.168.8.1/Renyxin7/Media/Gallery",
            "isDir": True,
            "hasLocalAlbum": True,
            "hasModelManifest": False,
        }
    ]


def test_image_pipeline_runner_2batch_prefetch_and_cancel_cleanup(tmp_path: Path) -> None:
    import threading
    from PIL import Image
    from localalbum_scanner.pipeline import (
        BatchConfig,
        ImagePipelineRunner,
        MediaWorkItem,
        PipelineBackends,
        ScanTuningConfig,
        SceneResult,
    )

    src_dir = tmp_path / "src"
    src_dir.mkdir()
    for i in range(5):
        Image.new("RGB", (32, 32), (i * 40, 80, 120)).save(src_dir / f"img_{i}.jpg")

    class _RemoteLikeTransport:
        # Deliberately omit resolve_local_read_path to exercise prefetch_depth=2 remote path
        def stream_to_file(self, rel_path: str, local_path: Path) -> int:
            data = (src_dir / rel_path).read_bytes()
            local_path.parent.mkdir(parents=True, exist_ok=True)
            local_path.write_bytes(data)
            return len(data)

        def write_bytes_atomic(self, rel_path: str, data: bytes) -> None:
            return None

    class _SceneStub:
        provider_id = "scene_p"
        model_id = "wd"
        model_version = 1

        def classify_scenes(self, paths):
            return [SceneResult(scene_type="outdoor", labels=["outdoor"], confidence=0.9) for _ in paths]

    runner = ImagePipelineRunner(
        PipelineBackends(scene=_SceneStub()),
        batch_config=BatchConfig(device="cpu", batch_size=1, ocr_batch_size=1),
        tuning=ScanTuningConfig.from_dict({"decodeWorkers": 2}),
    )
    items = [MediaWorkItem(media_key=f"{i:064x}", rel_path=f"img_{i}.jpg") for i in range(5)]

    scratch_root = tmp_path / "scratch"
    res = runner.run_batches(_RemoteLikeTransport(), items, base_tmp=scratch_root)
    assert len(res) == 5
    assert list(scratch_root.iterdir()) == []

    cancel_ev = threading.Event()
    seen_batches: list[int] = []

    def _cancel_after_one(b_idx: int, _total: int, _b_res) -> None:
        seen_batches.append(b_idx)
        if b_idx == 1:
            cancel_ev.set()

    res_cancelled = runner.run_batches(
        _RemoteLikeTransport(),
        items,
        base_tmp=scratch_root,
        cancel_event=cancel_ev,
        on_batch_summary=_cancel_after_one,
    )
    assert len(res_cancelled) == 2
    assert seen_batches == [0, 1]
    assert list(scratch_root.iterdir()) == []



