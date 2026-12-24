#!/usr/bin/env python3
"""Wave 2 (PyTorch -> ONNX) & Wave 3 (MetaCLIP 2 Huge-378) offline model builder.

Runs on `win-wsl` (with `HF_ENDPOINT=https://hf-mirror.com`).
Produces self-contained `.zip` packages verified with:
  - PyTorch-vs-ONNX cosine parity >= 0.995 (and pruned-vs-full vocab parity)
  - `package_model_zip.validate_zip(..., verify_ort=True)` for Android mobile & companion packs
  - Real `pc_scanner` `ClipOnnxSemanticBackend` discovery + inference for PC packs

Usage:
  python3 scripts/build_wave2_exports.py --wave 2 --out-dir ~/localalbum_hub_dist
  python3 scripts/build_wave2_exports.py --wave 3 --out-dir ~/localalbum_hub_dist
  python3 scripts/build_wave2_exports.py --only places365-resnet50-zh --out-dir ~/localalbum_hub_dist
"""

from __future__ import annotations

import argparse
import gc
import inspect
import json
import os
from pathlib import Path
import sys
import tempfile
import urllib.request
from typing import Any

import numpy as np
import onnx
from onnx import TensorProto, numpy_helper
from PIL import Image

REPO_ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO_ROOT / "scripts"))
sys.path.insert(0, str(REPO_ROOT / "pc_scanner" / "src"))

import build_all_hub_models as b1  # noqa: E402
import export_pc_model_suite as eps  # noqa: E402
import package_model_zip as pmz  # noqa: E402

os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")
os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")

SAMPLE_TEXTS = [
    "一只橘猫坐在窗台晒太阳",
    "a photo of a golden retriever playing on a sunny beach",
    "夜の東京タワーと桜の花",
]


def _cosine(a: np.ndarray, b: np.ndarray) -> float:
    va = np.asarray(a, dtype=np.float64).reshape(-1)
    vb = np.asarray(b, dtype=np.float64).reshape(-1)
    denom = float(np.linalg.norm(va) * np.linalg.norm(vb))
    if denom < 1e-12:
        return 0.0
    return float(np.dot(va, vb) / denom)


def _export_torch_onnx(
    module: Any,
    args: tuple[Any, ...],
    out_path: Path,
    *,
    input_names: list[str],
    output_names: list[str],
    dynamic_axes: dict[str, dict[int, str]],
    opset: int = 17,
) -> None:
    import torch

    out_path.parent.mkdir(parents=True, exist_ok=True)
    kwargs: dict[str, Any] = {
        "input_names": input_names,
        "output_names": output_names,
        "dynamic_axes": dynamic_axes,
        "opset_version": opset,
        "do_constant_folding": True,
    }
    sig = inspect.signature(torch.onnx.export)
    if "dynamo" in sig.parameters:
        kwargs["dynamo"] = False
    with torch.no_grad():
        torch.onnx.export(module, args, str(out_path), **kwargs)


def _make_sample_image(size: int) -> Image.Image:
    rng = np.random.default_rng(12345)
    arr = rng.integers(32, 224, size=(size, size, 3), dtype=np.uint8)
    return Image.fromarray(arr, mode="RGB")


def _preprocess_pil(
    img: Image.Image,
    *,
    size: int,
    mean: list[float],
    std: list[float],
    resize_mode: str = "center_crop",
) -> np.ndarray:
    w, h = img.size
    if w != size or h != size:
        if resize_mode == "squash":
            img = img.resize((size, size), Image.Resampling.BICUBIC)
        else:
            scale = size / float(min(w, h))
            nw = max(size, int(round(w * scale)))
            nh = max(size, int(round(h * scale)))
            img = img.resize((nw, nh), Image.Resampling.BICUBIC)
            left = (nw - size) // 2
            top = (nh - size) // 2
            img = img.crop((left, top, left + size, top + size))
    arr = np.asarray(img, dtype=np.float32) / 255.0
    chw = np.transpose(arr, (2, 0, 1))
    m = np.asarray(mean, dtype=np.float32).reshape(3, 1, 1)
    s = np.asarray(std, dtype=np.float32).reshape(3, 1, 1)
    return ((chw - m) / s)[None, ...]


def _select_sole_output_in_memory(model: onnx.ModelProto, preferred_names: tuple[str, ...]) -> str:
    """Keep a single 2D projected embedding output in `graph.output` (avoids Optimum multi-output graphs)."""
    outputs = list(model.graph.output)
    if not outputs:
        raise RuntimeError("ONNX graph has no outputs")
    if len(outputs) == 1:
        return outputs[0].name
    chosen = None
    lower_map = {o.name.lower(): o for o in outputs}
    for pref in preferred_names:
        if pref.lower() in lower_map:
            chosen = lower_map[pref.lower()]
            break
    if chosen is None:
        for o in outputs:
            dims = o.type.tensor_type.shape.dim
            if len(dims) == 2 and "hidden" not in o.name.lower():
                chosen = o
                break
    if chosen is None:
        chosen = outputs[0]
    if len(outputs) > 1:
        print(f"  [OUT] Selecting sole output {chosen.name!r} from {[o.name for o in outputs]}")
        del model.graph.output[:]
        model.graph.output.append(chosen)
    return chosen.name


def _prune_embedding_in_memory(
    model: onnx.ModelProto,
    kept_ids: list[int],
    *,
    orig_vocab_size: int,
) -> int:
    init_by_name = {init.name: init for init in model.graph.initializer}
    sliced_count = 0
    for node in model.graph.node:
        if node.op_type == "Gather" and node.input and node.input[0] in init_by_name:
            init = init_by_name[node.input[0]]
            if len(init.dims) == 2 and int(init.dims[0]) == orig_vocab_size:
                arr = numpy_helper.to_array(init)
                sliced = eps.slice_embedding_matrix(arr, kept_ids)
                init.CopyFrom(numpy_helper.from_array(sliced, name=init.name))
                sliced_count += 1
    if sliced_count == 0:
        for init in model.graph.initializer:
            if len(init.dims) == 2 and int(init.dims[0]) == orig_vocab_size and int(init.dims[1]) >= 128:
                arr = numpy_helper.to_array(init)
                sliced = eps.slice_embedding_matrix(arr, kept_ids)
                init.CopyFrom(numpy_helper.from_array(sliced, name=init.name))
                sliced_count += 1
    if sliced_count == 0:
        raise RuntimeError(f"Could not find embedding matrix with dim[0]=={orig_vocab_size} in ONNX graph")
    return sliced_count


def _prune_hf_tokenizer_json_bytes(
    tok_json_path: Path,
    *,
    keep_korean: bool = False,
    min_keep_top_k: int = 32768,
    strict_cjk_ascii: bool = False,
    max_vocab_size: int | None = None,
) -> tuple[bytes, list[int], dict[str, Any]]:
    raw_tok = json.loads(tok_json_path.read_text(encoding="utf-8"))
    model_obj = raw_tok.get("model") or {}
    m_type = str(model_obj.get("type") or "").strip().lower()
    vocab_field = model_obj.get("vocab")

    if m_type == "unigram" or isinstance(vocab_field, list):
        pruned_tok, kept_ids, stats = eps.prune_unigram_tokenizer_json(
            raw_tok,
            keep_cjk=True,
            keep_japanese=True,
            keep_latin=not strict_cjk_ascii,
            keep_korean=keep_korean,
            strict_cjk_ascii=strict_cjk_ascii,
            max_vocab_size=max_vocab_size,
        )
    elif m_type == "bpe" or isinstance(vocab_field, dict):
        pruned_tok, kept_ids, stats = eps.prune_bpe_tokenizer_json(
            raw_tok,
            keep_cjk=True,
            keep_japanese=True,
            keep_latin=True,
            keep_korean=keep_korean,
            min_keep_top_k=min_keep_top_k,
        )
    else:
        raise RuntimeError(f"Unsupported tokenizer.json model.type={m_type!r}")

    pruned_bytes = json.dumps(pruned_tok, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    stats["tokenizerType"] = m_type or ("unigram" if isinstance(vocab_field, list) else "bpe")
    stats["prunedJsonMiB"] = round(len(pruned_bytes) / (1024 * 1024), 2)
    return pruned_bytes, kept_ids, stats


def _process_onnx_in_memory_and_save(
    src_onnx: Path,
    dst_onnx: Path,
    *,
    preferred_outputs: tuple[str, ...] = (),
    kept_ids: list[int] | None = None,
    orig_vocab_size: int | None = None,
    convert_fp16: bool = True,
) -> dict[str, Any]:
    """Load ONNX once -> select output -> prune vocab -> FP16 weights -> normalize -> save ONCE."""
    dst_onnx.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as mat_td:
        mat_src = b1.materialize_onnx_with_data(src_onnx, Path(mat_td))
        model = onnx.load(str(mat_src), load_external_data=True)
    out_info: dict[str, Any] = {}
    if preferred_outputs:
        out_info["outputName"] = _select_sole_output_in_memory(model, preferred_outputs)
    if kept_ids is not None and orig_vocab_size is not None:
        out_info["slicedInitializers"] = _prune_embedding_in_memory(
            model, kept_ids, orig_vocab_size=orig_vocab_size
        )
    if convert_fp16:
        out_info["fp16"] = eps.convert_onnx_model_weights_to_fp16_storage_in_memory(model)
    out_info["norm"] = b1.normalize_onnx_model_in_memory(model, src_label=src_onnx.name)
    onnx.save_model(model, str(dst_onnx), save_as_external_data=False)
    out_info["sizeMb"] = round(dst_onnx.stat().st_size / (1024 * 1024), 2)
    return out_info


def _prune_hf_tokenizer_and_onnx_embedding(
    tok_json_path: Path,
    text_onnx_in: Path,
    text_onnx_out: Path,
    *,
    orig_vocab_size: int,
    keep_korean: bool = False,
    min_keep_top_k: int = 32768,
) -> tuple[bytes, list[int], dict[str, Any]]:
    pruned_bytes, kept_ids, stats = _prune_hf_tokenizer_json_bytes(
        tok_json_path, keep_korean=keep_korean, min_keep_top_k=min_keep_top_k
    )
    info = _process_onnx_in_memory_and_save(
        text_onnx_in,
        text_onnx_out,
        preferred_outputs=("text_embeds", "pooler_output"),
        kept_ids=kept_ids,
        orig_vocab_size=orig_vocab_size,
        convert_fp16=False,
    )
    stats["slicedInitializers"] = info["slicedInitializers"]
    return pruned_bytes, kept_ids, stats


def _verify_ort_vs_ref(
    onnx_path: Path,
    feeds: dict[str, np.ndarray],
    ref_vec: np.ndarray,
    *,
    label: str,
    min_cosine: float = 0.995,
) -> float:
    import onnxruntime as ort

    sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
    # Cast integer feeds to match session's declared input dtype
    cast_feeds: dict[str, np.ndarray] = {}
    for inp in sess.get_inputs():
        val = feeds[inp.name]
        if inp.type == "tensor(int32)":
            val = np.asarray(val, dtype=np.int32)
        elif inp.type == "tensor(int64)":
            val = np.asarray(val, dtype=np.int64)
        else:
            val = np.asarray(val, dtype=np.float32)
        cast_feeds[inp.name] = val
    out = sess.run(None, cast_feeds)[0]
    cos = _cosine(out, ref_vec)
    print(f"  [{label}] ORT vs Ref cosine = {cos:.6f}")
    if cos < min_cosine:
        raise RuntimeError(f"[{label}] Cosine parity {cos:.6f} < {min_cosine}")
    return cos


def _detect_input_bindings(onnx_path: Path) -> tuple[dict[str, Any], list[str]]:
    m = onnx.load(str(onnx_path), load_external_data=False)
    inits = {i.name for i in m.graph.initializer}
    inputs = [vi for vi in m.graph.input if vi.name not in inits]
    names = [vi.name for vi in inputs]
    dtype = "int64"
    first_dt = inputs[0].type.tensor_type.elem_type if inputs else TensorProto.INT64
    if first_dt == TensorProto.INT32:
        dtype = "int32"
    bindings: dict[str, Any] = {"input_ids": names[0], "dtype": dtype}
    for n in names[1:]:
        nl = n.lower()
        if "attention" in nl or "mask" in nl:
            bindings["attention_mask"] = n
        elif "token_type" in nl or "segment" in nl:
            bindings["token_type_ids"] = n
    return bindings, names


def _build_pc_and_companion_zips(
    *,
    out_dir: Path,
    pc_zip_name: str,
    companion_zip_name: str | None,
    provider_id: str,
    model_id: str,
    display_name: str,
    description: str,
    vis_onnx_fp16: Path,
    txt_onnx_fp16: Path,
    extra_tok_files: dict[str, Path | bytes],
    extra_tok_manifest: dict[str, str],
    image_size: int,
    max_seq_len: int,
    embedding_dim: int,
    mean: list[float],
    std: list[float],
    sot_token_id: int,
    eot_token_id: int,
    tokenizer_type: str,
    pooling: str,
    lowercase: bool,
    nfkc_normalize: bool,
    skip_english_translation: bool,
    resize_mode: str,
    add_bos: bool | None,
    pad_token_id: int | None,
    input_bindings: dict[str, Any],
    mobile_only: bool = False,
) -> dict[str, Any]:
    base_contract: dict[str, Any] = {
        "contextLength": max_seq_len,
        "maxSeqLen": max_seq_len,
        "embeddingDim": embedding_dim,
        "tokenizerType": tokenizer_type,
        "pooling": pooling,
        "lowercase": lowercase,
        "nfkcNormalize": nfkc_normalize,
        "skipEnglishTranslation": skip_english_translation,
        "l2Normalize": True,
        "sotTokenId": sot_token_id,
        "eotTokenId": eot_token_id,
        "inputBindings": input_bindings,
    }
    if add_bos is not None:
        base_contract["addBos"] = add_bos
    if pad_token_id is not None:
        base_contract["padTokenId"] = pad_token_id

    full_contract = {
        **base_contract,
        "imageSize": image_size,
        "mean": mean,
        "std": std,
        "resizeMode": resize_mode,
    }
    full_files = {
        "visualModel": "visual.onnx",
        "textModel": "text.onnx",
        **extra_tok_manifest,
    }
    full_members: dict[str, Path | bytes] = {
        "visual.onnx": vis_onnx_fp16,
        "text.onnx": txt_onnx_fp16,
        **extra_tok_files,
    }
    full_manifest = {
        "schemaVersion": 2,
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "mode": "full_dual_encoder",
        "providerId": provider_id,
        "modelId": model_id,
        "displayName": display_name,
        "modelVersion": 1,
        "runtime": "onnx",
        "description": description,
        "files": full_files,
        "contract": full_contract,
    }
    pc_zip = out_dir / pc_zip_name
    b1.write_zip_atomic(pc_zip, full_manifest, full_members)

    result: dict[str, Any] = {}
    if mobile_only:
        result["mobile"] = b1.verify_android_zip_ort(pc_zip)
    else:
        result["pc"] = b1.verify_pc_backend_ort(pc_zip, "semantic", "clip_dual_encoder_onnx")

    if companion_zip_name:
        comp_files = {"textModel": "text.onnx", **extra_tok_manifest}
        comp_members: dict[str, Path | bytes] = {"text.onnx": txt_onnx_fp16, **extra_tok_files}
        comp_manifest = {
            "schemaVersion": 2,
            "slotId": "semantic",
            "architectureFamily": "clip_dual_encoder_onnx",
            "mode": "text_only_companion",
            "providerId": provider_id,
            "modelId": model_id,
            "displayName": f"{display_name} (Text Companion)",
            "modelVersion": 1,
            "runtime": "onnx",
            "description": f"Android offline text companion for {display_name}",
            "files": comp_files,
            "contract": base_contract,
        }
        comp_zip = out_dir / companion_zip_name
        b1.write_zip_atomic(comp_zip, comp_manifest, comp_members)
        result["companion"] = b1.verify_android_zip_ort(comp_zip)

    return result


# ---------------------------------------------------------------------------
# Wave 2 Job 1: Places365 ResNet-50 (MIT + Chinese labels)
# ---------------------------------------------------------------------------

def w2_places365(out_dir: Path) -> dict[str, Any]:
    import torch
    import torchvision.models as tvm

    labels_path = REPO_ROOT / "scripts" / "data" / "places365_labels_zh.txt"
    labels = [ln.strip() for ln in labels_path.read_text(encoding="utf-8").splitlines() if ln.strip()]
    if len(labels) != 365:
        raise RuntimeError(f"Expected 365 Places365 labels, got {len(labels)}")

    ckpt_url = "http://places2.csail.mit.edu/models_places365/resnet50_places365.pth.tar"
    cache_dir = Path.home() / ".cache" / "localalbum_models"
    cache_dir.mkdir(parents=True, exist_ok=True)
    ckpt_path = cache_dir / "resnet50_places365.pth.tar"
    if not ckpt_path.is_file() or ckpt_path.stat().st_size < 10_000_000:
        print(f"  [places365] Downloading {ckpt_url}")
        urllib.request.urlretrieve(ckpt_url, ckpt_path)

    model = tvm.resnet50(num_classes=365)
    ckpt = torch.load(str(ckpt_path), map_location="cpu", weights_only=False)
    sd = {k.replace("module.", ""): v for k, v in ckpt["state_dict"].items()}
    model.load_state_dict(sd, strict=True)
    model.eval()

    sample_img = _make_sample_image(224)
    x_np = _preprocess_pil(sample_img, size=224, mean=[0.485, 0.456, 0.406], std=[0.229, 0.224, 0.225])
    x_pt = torch.from_numpy(x_np)
    with torch.no_grad():
        ref = model(x_pt).numpy()

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        raw_onnx = tmp / "model_raw.onnx"
        dst_onnx = tmp / "model.onnx"
        _export_torch_onnx(
            model,
            (x_pt,),
            raw_onnx,
            input_names=["input"],
            output_names=["logits"],
            dynamic_axes={"input": {0: "batch"}, "logits": {0: "batch"}},
        )
        b1.normalize_onnx_single_file(raw_onnx, dst_onnx)
        cos = _verify_ort_vs_ref(dst_onnx, {"input": x_np}, ref, label="places365")

        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_onnx",
            "providerId": "imported:scene:places365_resnet50_zh",
            "modelId": "places365-resnet50-zh",
            "displayName": "Places365 ResNet-50 (365 场景中文版)",
            "modelVersion": 1,
            "runtime": "onnx",
            "description": "MIT CSAIL Places365 365-class real-world scene classifier with bilingual Chinese labels",
            "files": {"model": "model.onnx", "labels": "labels.txt"},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 365,
                "normalizeMean": [0.485, 0.456, 0.406],
                "normalizeStd": [0.229, 0.224, 0.225],
                "bgrToRgb": False,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
        }
        out_zip = out_dir / "places365-resnet50-zh.zip"
        b1.write_zip_atomic(out_zip, manifest, {"model.onnx": dst_onnx, "labels.txt": labels_path})
    res = b1.verify_android_zip_ort(out_zip)
    res["cosine"] = round(cos, 6)
    return res


# ---------------------------------------------------------------------------
# Wave 2 Jobs 2 & 3: Chinese-CLIP (ViT-B/16 mobile & ViT-L/14-336 PC + companion)
# ---------------------------------------------------------------------------

def _build_chinese_clip(
    out_dir: Path,
    *,
    repo_id: str,
    model_id: str,
    provider_id: str,
    display_name: str,
    description: str,
    pc_zip_name: str,
    companion_zip_name: str | None,
    image_size: int,
    mobile_only: bool,
) -> dict[str, Any]:
    import torch
    from huggingface_hub import hf_hub_download
    from transformers import ChineseCLIPModel, ChineseCLIPProcessor

    endpoint = os.environ.get("HF_ENDPOINT") or "https://hf-mirror.com"
    model = ChineseCLIPModel.from_pretrained(repo_id, trust_remote_code=False)
    model.eval()
    processor = ChineseCLIPProcessor.from_pretrained(repo_id)
    vocab_txt = Path(hf_hub_download(repo_id=repo_id, filename="vocab.txt", endpoint=endpoint))

    img_proc = processor.image_processor
    mean = [float(x) for x in img_proc.image_mean]
    std = [float(x) for x in img_proc.image_std]
    emb_dim = int(model.config.projection_dim)
    max_seq_len = 52
    cls_id = int(processor.tokenizer.cls_token_id or 101)
    sep_id = int(processor.tokenizer.sep_token_id or 102)
    pad_id = int(processor.tokenizer.pad_token_id or 0)

    class VisWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, pixel_values):
            out = self.m.get_image_features(pixel_values=pixel_values)
            return out if isinstance(out, torch.Tensor) else out.pooler_output

    class TxtWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, input_ids, attention_mask):
            if hasattr(self.m, "text_model") and hasattr(self.m.text_model, "embeddings") and hasattr(self.m.text_model.embeddings, "position_ids"):
                seq_len = input_ids.shape[-1]
                pos_ids = torch.arange(seq_len, dtype=torch.long, device=input_ids.device).unsqueeze(0)
                out = self.m.get_text_features(input_ids=input_ids, attention_mask=attention_mask, position_ids=pos_ids)
            else:
                out = self.m.get_text_features(input_ids=input_ids, attention_mask=attention_mask)
            return out if isinstance(out, torch.Tensor) else out.pooler_output

    sample_img = _make_sample_image(image_size)
    x_img = _preprocess_pil(sample_img, size=image_size, mean=mean, std=std)
    enc = processor.tokenizer(
        SAMPLE_TEXTS[0], padding="max_length", truncation=True, max_length=max_seq_len, return_tensors="np"
    )
    x_ids = enc["input_ids"].astype(np.int64)
    x_mask = enc["attention_mask"].astype(np.int64)

    with torch.no_grad():
        ref_vis = VisWrap(model)(torch.from_numpy(x_img)).numpy()
        ref_txt = TxtWrap(model)(torch.from_numpy(x_ids), torch.from_numpy(x_mask)).numpy()

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        vis_raw, vis_norm, vis_fp16 = tmp / "vis_raw.onnx", tmp / "vis_norm.onnx", tmp / "visual.onnx"
        txt_raw, txt_norm, txt_fp16 = tmp / "txt_raw.onnx", tmp / "txt_norm.onnx", tmp / "text.onnx"

        _export_torch_onnx(
            VisWrap(model),
            (torch.from_numpy(x_img),),
            vis_raw,
            input_names=["pixel_values"],
            output_names=["image_embeds"],
            dynamic_axes={"pixel_values": {0: "batch"}, "image_embeds": {0: "batch"}},
        )
        _export_torch_onnx(
            TxtWrap(model),
            (torch.from_numpy(x_ids), torch.from_numpy(x_mask)),
            txt_raw,
            input_names=["input_ids", "attention_mask"],
            output_names=["text_embeds"],
            dynamic_axes={
                "input_ids": {0: "batch"},
                "attention_mask": {0: "batch"},
                "text_embeds": {0: "batch"},
            },
        )
        del model
        gc.collect()

        b1.normalize_onnx_single_file(vis_raw, vis_norm)
        b1.normalize_onnx_single_file(txt_raw, txt_norm)
        eps.convert_onnx_weights_to_fp16_storage(vis_norm, vis_fp16)
        eps.convert_onnx_weights_to_fp16_storage(txt_norm, txt_fp16)
        b1.normalize_onnx_single_file(vis_fp16, vis_fp16)
        b1.normalize_onnx_single_file(txt_fp16, txt_fp16)

        v_cos = _verify_ort_vs_ref(vis_fp16, {"pixel_values": x_img}, ref_vis, label=f"{model_id}:vis")
        t_cos = _verify_ort_vs_ref(
            txt_fp16, {"input_ids": x_ids, "attention_mask": x_mask}, ref_txt, label=f"{model_id}:txt"
        )
        bindings, _ = _detect_input_bindings(txt_fp16)

        res = _build_pc_and_companion_zips(
            out_dir=out_dir,
            pc_zip_name=pc_zip_name,
            companion_zip_name=companion_zip_name,
            provider_id=provider_id,
            model_id=model_id,
            display_name=display_name,
            description=description,
            vis_onnx_fp16=vis_fp16,
            txt_onnx_fp16=txt_fp16,
            extra_tok_files={"vocab.txt": vocab_txt},
            extra_tok_manifest={"vocabTxt": "vocab.txt"},
            image_size=image_size,
            max_seq_len=max_seq_len,
            embedding_dim=emb_dim,
            mean=mean,
            std=std,
            sot_token_id=cls_id,
            eot_token_id=sep_id,
            tokenizer_type="wordpiece",
            pooling="first_output",
            lowercase=True,
            nfkc_normalize=False,
            skip_english_translation=True,
            resize_mode="center_crop",
            add_bos=None,
            pad_token_id=pad_id,
            input_bindings=bindings,
            mobile_only=mobile_only,
        )
        res["cosines"] = {"vis": round(v_cos, 6), "txt": round(t_cos, 6)}
        return res


def w2_cn_clip_b16_mobile(out_dir: Path) -> dict[str, Any]:
    return _build_chinese_clip(
        out_dir,
        repo_id="OFA-Sys/chinese-clip-vit-base-patch16",
        model_id="cn-clip-vit-b16-mobile",
        provider_id="imported:semantic:cn_clip_vit_b16_mobile",
        display_name="Chinese-CLIP ViT-B/16 (Mobile, 中文原生)",
        description="Native Chinese-CLIP ViT-B/16 dual encoder with WordPiece tokenizer (schema v2)",
        pc_zip_name="cn-clip-vit-b16-mobile.zip",
        companion_zip_name=None,
        image_size=224,
        mobile_only=True,
    )


def w2_cn_clip_l14_336(out_dir: Path) -> dict[str, Any]:
    return _build_chinese_clip(
        out_dir,
        repo_id="OFA-Sys/chinese-clip-vit-large-patch14-336px",
        model_id="cn-clip-vit-l14-336",
        provider_id="imported:semantic:cn_clip_vit_l14_336",
        display_name="Chinese-CLIP ViT-L/14-336 (PC, 中文旗舰)",
        description="Native Chinese-CLIP ViT-L/14-336pc encoder + Android WordPiece text companion",
        pc_zip_name="cn-clip-vit-l14-336.zip",
        companion_zip_name="cn-clip-vit-l14-336-text.zip",
        image_size=336,
        mobile_only=False,
    )


# ---------------------------------------------------------------------------
# Wave 2 Job 4: LAION XLM-RoBERTa-Base ViT-B/32 (Mobile multilingual)
# ---------------------------------------------------------------------------

def w2_xlmr_base_b32_mobile(out_dir: Path) -> dict[str, Any]:
    import open_clip
    import torch
    from huggingface_hub import hf_hub_download
    from transformers import AutoTokenizer

    endpoint = os.environ.get("HF_ENDPOINT") or "https://hf-mirror.com"
    repo_id = "laion/CLIP-ViT-B-32-xlm-roberta-base-laion5B-s13B-b90k"
    model, _, preprocess = open_clip.create_model_and_transforms(
        "xlm-roberta-base-ViT-B-32", pretrained="laion5b_s13b_b90k"
    )
    model.eval()
    hf_tok_id = "xlm-roberta-base"
    tok_json_path = Path(hf_hub_download(repo_id=hf_tok_id, filename="tokenizer.json", endpoint=endpoint))
    tokenizer = AutoTokenizer.from_pretrained(hf_tok_id)
    orig_vocab = int(model.text.transformer.config.vocab_size)
    max_seq_len = min(int(getattr(model, "context_length", 77) or 77), 77)

    # Extract mean/std from open_clip preprocess Normalize transform
    mean = [0.48145466, 0.4578275, 0.40821073]
    std = [0.26862954, 0.26130258, 0.27577711]
    for t in getattr(preprocess, "transforms", []):
        if t.__class__.__name__ == "Normalize":
            mean = [float(x) for x in t.mean]
            std = [float(x) for x in t.std]

    class VisWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, pixel_values):
            return self.m.encode_image(pixel_values, normalize=False)

    class TxtWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, input_ids):
            return self.m.encode_text(input_ids, normalize=False)

    sample_img = _make_sample_image(224)
    x_img = _preprocess_pil(sample_img, size=224, mean=mean, std=std)
    enc = tokenizer(SAMPLE_TEXTS[0], padding="max_length", truncation=True, max_length=max_seq_len, return_tensors="np")
    x_ids = enc["input_ids"].astype(np.int64)

    with torch.no_grad():
        ref_vis = VisWrap(model)(torch.from_numpy(x_img)).numpy()
        ref_txt = TxtWrap(model)(torch.from_numpy(x_ids)).numpy()
    emb_dim = int(ref_vis.shape[-1])

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        vis_raw, vis_norm, vis_fp16 = tmp / "vis_raw.onnx", tmp / "vis_norm.onnx", tmp / "visual.onnx"
        txt_raw, txt_norm, txt_pruned, txt_fp16 = (
            tmp / "txt_raw.onnx",
            tmp / "txt_norm.onnx",
            tmp / "txt_pruned.onnx",
            tmp / "text.onnx",
        )
        _export_torch_onnx(
            VisWrap(model),
            (torch.from_numpy(x_img),),
            vis_raw,
            input_names=["pixel_values"],
            output_names=["image_embeds"],
            dynamic_axes={"pixel_values": {0: "batch"}, "image_embeds": {0: "batch"}},
        )
        _export_torch_onnx(
            TxtWrap(model),
            (torch.from_numpy(x_ids),),
            txt_raw,
            input_names=["input_ids"],
            output_names=["text_embeds"],
            dynamic_axes={"input_ids": {0: "batch"}, "text_embeds": {0: "batch"}},
        )
        del model
        gc.collect()

        b1.normalize_onnx_single_file(vis_raw, vis_norm)
        b1.normalize_onnx_single_file(txt_raw, txt_norm)

        pruned_bytes, kept_ids, p_stats = _prune_hf_tokenizer_and_onnx_embedding(
            tok_json_path, txt_norm, txt_pruned, orig_vocab_size=orig_vocab
        )
        old_to_new = {oid: nid for nid, oid in enumerate(kept_ids)}
        remapped_ids = np.vectorize(lambda tid: old_to_new.get(int(tid), 3))(x_ids).astype(np.int64)
        print(f"  [xlm-r-base] Pruned vocab stats: {p_stats}")

        eps.convert_onnx_weights_to_fp16_storage(vis_norm, vis_fp16)
        eps.convert_onnx_weights_to_fp16_storage(txt_pruned, txt_fp16)
        b1.normalize_onnx_single_file(vis_fp16, vis_fp16)
        b1.normalize_onnx_single_file(txt_fp16, txt_fp16)

        v_cos = _verify_ort_vs_ref(vis_fp16, {"pixel_values": x_img}, ref_vis, label="xlmr-b32:vis")
        t_cos = _verify_ort_vs_ref(txt_fp16, {"input_ids": remapped_ids}, ref_txt, label="xlmr-b32:txt-pruned")
        bindings, _ = _detect_input_bindings(txt_fp16)

        res = _build_pc_and_companion_zips(
            out_dir=out_dir,
            pc_zip_name="xlm-roberta-base-vit-b32-mobile.zip",
            companion_zip_name=None,
            provider_id="imported:semantic:xlmr_base_vit_b32_mobile",
            model_id="xlm-roberta-base-vit-b32-mobile",
            display_name="XLM-RoBERTa-Base ViT-B/32 (Mobile, 多语言低过滤)",
            description="LAION-5B multilingual XLM-RoBERTa-Base ViT-B/32 (losslessly pruned Unigram, FP16 weights)",
            vis_onnx_fp16=vis_fp16,
            txt_onnx_fp16=txt_fp16,
            extra_tok_files={"tokenizer.json": pruned_bytes},
            extra_tok_manifest={"tokenizerJson": "tokenizer.json"},
            image_size=224,
            max_seq_len=max_seq_len,
            embedding_dim=emb_dim,
            mean=mean,
            std=std,
            sot_token_id=0,
            eot_token_id=2,
            tokenizer_type="sentencepiece",
            pooling="first_output",
            lowercase=False,
            nfkc_normalize=True,
            skip_english_translation=True,
            resize_mode="center_crop",
            add_bos=True,
            pad_token_id=1,
            input_bindings=bindings,
            mobile_only=True,
        )
        res["prune"] = p_stats
        res["cosines"] = {"vis": round(v_cos, 6), "txt": round(t_cos, 6)}
        return res


# ---------------------------------------------------------------------------
# Wave 2 Jobs 5-8: SigLIP 2 & FG-CLIP 2 (Gemma tokenizer, squash resize)
# ---------------------------------------------------------------------------

def _build_siglip_family(
    out_dir: Path,
    *,
    repo_id: str,
    model_id: str,
    provider_id: str,
    display_name: str,
    description: str,
    pc_zip_name: str,
    companion_zip_name: str | None,
    mobile_only: bool,
    trust_remote_code: bool = False,
) -> dict[str, Any]:
    import math

    import torch
    from huggingface_hub import hf_hub_download
    from transformers import AutoModel, AutoModelForCausalLM, AutoProcessor, AutoTokenizer

    endpoint = os.environ.get("HF_ENDPOINT") or "https://hf-mirror.com"
    model_cls = AutoModelForCausalLM if trust_remote_code else AutoModel
    model = model_cls.from_pretrained(repo_id, trust_remote_code=trust_remote_code)
    model.eval()
    processor = AutoProcessor.from_pretrained(repo_id, trust_remote_code=trust_remote_code)
    tokenizer = AutoTokenizer.from_pretrained(repo_id, trust_remote_code=trust_remote_code)
    tok_json_path = Path(hf_hub_download(repo_id=repo_id, filename="tokenizer.json", endpoint=endpoint))

    img_proc = getattr(processor, "image_processor", processor)
    is_naflex = hasattr(img_proc, "max_num_patches") and getattr(img_proc, "max_num_patches", None)
    patch_size = int(getattr(img_proc, "patch_size", None) or getattr(model.config.vision_config, "patch_size", 16))
    if is_naflex:
        max_num_patches = int(getattr(img_proc, "max_num_patches"))
        naflex_grid = int(math.isqrt(max_num_patches))
        if naflex_grid * naflex_grid != max_num_patches:
            raise RuntimeError(f"Non-square max_num_patches={max_num_patches} for {repo_id}")
        image_size = naflex_grid * patch_size
    else:
        naflex_grid = 0
        sz_obj = getattr(img_proc, "size", None)
        if sz_obj is not None and hasattr(sz_obj, "height") and getattr(sz_obj, "height"):
            image_size = int(getattr(sz_obj, "height"))
        elif isinstance(sz_obj, dict) or hasattr(sz_obj, "get"):
            image_size = int(sz_obj.get("height") or sz_obj.get("shortest_edge") or getattr(model.config.vision_config, "image_size", 224))
        elif sz_obj is not None:
            image_size = int(sz_obj)
        else:
            image_size = int(getattr(model.config.vision_config, "image_size", 224))
    print(f"  [{model_id}] imageSize={image_size}, naflex_grid={naflex_grid}, patch={patch_size}, origVocab={getattr(model.config.text_config, 'vocab_size', None)}")
    mean = [float(x) for x in (getattr(img_proc, "image_mean", None) or [0.5, 0.5, 0.5])]
    std = [float(x) for x in (getattr(img_proc, "image_std", None) or [0.5, 0.5, 0.5])]
    max_seq_len = int(getattr(model.config.text_config, "max_position_embeddings", 64) or 64)
    if max_seq_len > 64 and "siglip2" in repo_id.lower():
        max_seq_len = 64
    orig_vocab = int(model.config.text_config.vocab_size)
    eos_id = int(tokenizer.eos_token_id if tokenizer.eos_token_id is not None else 1)
    pad_id = int(tokenizer.pad_token_id if tokenizer.pad_token_id is not None else 0)
    bos_id = int(tokenizer.bos_token_id if tokenizer.bos_token_id is not None else 2)

    class VisWrap(torch.nn.Module):
        def __init__(self, m, grid: int, p_size: int):
            super().__init__()
            self.m = m
            self.grid = grid
            self.p_size = p_size

        def forward(self, pixel_values):
            if self.grid > 0:
                b = pixel_values.shape[0]
                g = self.grid
                p = self.p_size
                # Verified HWC patchify layout (max_abs_diff = 5.9e-8 vs Siglip2ImageProcessorFast)
                patches = (
                    pixel_values.reshape(b, 3, g, p, g, p)
                    .permute(0, 2, 4, 3, 5, 1)
                    .reshape(b, g * g, 3 * p * p)
                )
                vm = self.m.vision_model
                emb = vm.embeddings.patch_embedding(patches)
                pos_w = vm.embeddings.position_embedding.weight
                if pos_w.shape[0] == g * g:
                    emb = emb + pos_w.unsqueeze(0)
                else:
                    side = int(math.isqrt(pos_w.shape[0]))
                    pos_2d = pos_w.reshape(1, side, side, -1).permute(0, 3, 1, 2)
                    pos_rs = torch.nn.functional.interpolate(
                        pos_2d, size=(g, g), mode="bilinear", align_corners=False
                    )
                    emb = emb + pos_rs.permute(0, 2, 3, 1).reshape(1, g * g, -1)
                enc_out = vm.encoder(inputs_embeds=emb, attention_mask=None)
                hidden = vm.post_layernorm(enc_out.last_hidden_state)
                if getattr(vm, "use_head", False) and hasattr(vm, "head"):
                    return vm.head(hidden)
                return hidden.mean(dim=1)
            out = self.m.get_image_features(pixel_values=pixel_values)
            return out if isinstance(out, torch.Tensor) else out.pooler_output

    class TxtWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, input_ids, attention_mask):
            if hasattr(self.m, "text_model") and hasattr(self.m.text_model, "embeddings") and hasattr(self.m.text_model.embeddings, "position_ids"):
                seq_len = input_ids.shape[-1]
                pos_ids = torch.arange(seq_len, dtype=torch.long, device=input_ids.device).unsqueeze(0)
                out = self.m.get_text_features(input_ids=input_ids, attention_mask=attention_mask, position_ids=pos_ids)
            else:
                out = self.m.get_text_features(input_ids=input_ids, attention_mask=attention_mask)
            return out if isinstance(out, torch.Tensor) else out.pooler_output

    sample_img = _make_sample_image(image_size)
    x_img = _preprocess_pil(sample_img, size=image_size, mean=mean, std=std, resize_mode="squash")
    enc = tokenizer(
        SAMPLE_TEXTS[0],
        padding="max_length",
        truncation=True,
        max_length=max_seq_len,
        return_tensors="np",
    )
    x_ids = enc["input_ids"].astype(np.int64)
    x_mask = enc.get("attention_mask")
    if x_mask is None:
        x_mask = (x_ids != pad_id).astype(np.int64)
    else:
        x_mask = x_mask.astype(np.int64)

    vis_wrap = VisWrap(model, naflex_grid, patch_size)
    with torch.no_grad():
        if naflex_grid > 0:
            proc_in = processor(images=sample_img, return_tensors="pt")
            official_vis = model.get_image_features(**proc_in)
            if not isinstance(official_vis, torch.Tensor):
                official_vis = official_vis.pooler_output
            ref_vis = official_vis.numpy()
            wrap_vis = vis_wrap(torch.from_numpy(x_img)).numpy()
            w_cos = _cosine(wrap_vis, ref_vis)
            print(f"  [{model_id}] Fixed-grid VisWrap vs official NaFlex cosine = {w_cos:.6f}")
            if w_cos < 0.995:
                raise RuntimeError(f"[{model_id}] VisWrap vs official NaFlex cosine {w_cos:.6f} < 0.995")
        else:
            ref_vis = vis_wrap(torch.from_numpy(x_img)).numpy()
        ref_txt = TxtWrap(model)(torch.from_numpy(x_ids), torch.from_numpy(x_mask)).numpy()
    emb_dim = int(ref_vis.shape[-1])

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        vis_dir = tmp / "vis_export"
        txt_dir = tmp / "txt_export"
        vis_dir.mkdir()
        txt_dir.mkdir()
        vis_raw, vis_fp16 = vis_dir / "model.onnx", tmp / "visual.onnx"
        txt_raw, txt_fp16 = txt_dir / "model.onnx", tmp / "text.onnx"
        _export_torch_onnx(
            vis_wrap,
            (torch.from_numpy(x_img),),
            vis_raw,
            input_names=["pixel_values"],
            output_names=["image_embeds"],
            dynamic_axes={"pixel_values": {0: "batch"}, "image_embeds": {0: "batch"}},
        )
        _export_torch_onnx(
            TxtWrap(model),
            (torch.from_numpy(x_ids), torch.from_numpy(x_mask)),
            txt_raw,
            input_names=["input_ids", "attention_mask"],
            output_names=["text_embeds"],
            dynamic_axes={
                "input_ids": {0: "batch"},
                "attention_mask": {0: "batch"},
                "text_embeds": {0: "batch"},
            },
        )
        del model
        gc.collect()

        # Process vision in-place in-memory (handles per-tensor external files from torch.onnx.export)
        vis_model = onnx.load(str(vis_raw), load_external_data=True)
        _select_sole_output_in_memory(vis_model, ("image_embeds", "pooler_output"))
        eps.convert_onnx_model_weights_to_fp16_storage_in_memory(vis_model)
        b1.normalize_onnx_model_in_memory(vis_model, src_label=f"{model_id}:visual.onnx")
        onnx.save_model(vis_model, str(vis_fp16), save_as_external_data=False)
        del vis_model
        gc.collect()

        # Prune Gemma vocab if tokenizer.json > 12 MiB or orig_vocab > 100k
        use_prune = orig_vocab > 100_000 or tok_json_path.stat().st_size > 12 * 1024 * 1024
        if use_prune:
            pruned_bytes, kept_ids, p_stats = _prune_hf_tokenizer_json_bytes(
                tok_json_path, min_keep_top_k=32768
            )
            old_to_new = {oid: nid for nid, oid in enumerate(kept_ids)}
            unk_new = old_to_new.get(int(tokenizer.unk_token_id or 3), 0)
            remapped_ids = np.vectorize(lambda tid: old_to_new.get(int(tid), unk_new))(x_ids).astype(np.int64)
            remapped_eos = old_to_new.get(eos_id, eos_id)
            remapped_pad = old_to_new.get(pad_id, pad_id)
            remapped_bos = old_to_new.get(bos_id, bos_id)
            tok_bytes = pruned_bytes
            print(f"  [{model_id}] Pruned vocab stats: {p_stats}")
        else:
            kept_ids = None
            p_stats = {"skipped": True, "origVocab": orig_vocab}
            remapped_ids = x_ids
            remapped_eos, remapped_pad, remapped_bos = eos_id, pad_id, bos_id
            tok_bytes = tok_json_path.read_bytes()

        # Process text in-place in-memory (prune -> FP16 -> normalize -> save ONCE)
        txt_model = onnx.load(str(txt_raw), load_external_data=True)
        _select_sole_output_in_memory(txt_model, ("text_embeds", "pooler_output"))
        if kept_ids is not None:
            _prune_embedding_in_memory(txt_model, kept_ids, orig_vocab_size=orig_vocab)
        eps.convert_onnx_model_weights_to_fp16_storage_in_memory(txt_model)
        b1.normalize_onnx_model_in_memory(txt_model, src_label=f"{model_id}:text.onnx")
        onnx.save_model(txt_model, str(txt_fp16), save_as_external_data=False)
        del txt_model
        gc.collect()
        print(f"  [{model_id}] vis={vis_fp16.stat().st_size / (1024**2):.1f} MiB, txt={txt_fp16.stat().st_size / (1024**2):.1f} MiB")

        v_cos = _verify_ort_vs_ref(vis_fp16, {"pixel_values": x_img}, ref_vis, label=f"{model_id}:vis")
        t_cos = _verify_ort_vs_ref(
            txt_fp16, {"input_ids": remapped_ids, "attention_mask": x_mask}, ref_txt, label=f"{model_id}:txt"
        )
        bindings, _ = _detect_input_bindings(txt_fp16)

        res = _build_pc_and_companion_zips(
            out_dir=out_dir,
            pc_zip_name=pc_zip_name,
            companion_zip_name=companion_zip_name,
            provider_id=provider_id,
            model_id=model_id,
            display_name=display_name,
            description=description,
            vis_onnx_fp16=vis_fp16,
            txt_onnx_fp16=txt_fp16,
            extra_tok_files={"tokenizer.json": tok_bytes},
            extra_tok_manifest={"tokenizerJson": "tokenizer.json"},
            image_size=image_size,
            max_seq_len=max_seq_len,
            embedding_dim=emb_dim,
            mean=mean,
            std=std,
            sot_token_id=remapped_bos,
            eot_token_id=remapped_eos,
            tokenizer_type="sentencepiece",
            pooling="first_output",
            lowercase=True,
            nfkc_normalize=False,
            skip_english_translation=True,
            resize_mode="squash",
            add_bos=False,
            pad_token_id=remapped_pad,
            input_bindings=bindings,
            mobile_only=mobile_only,
        )
        res["prune"] = p_stats
        res["cosines"] = {"vis": round(v_cos, 6), "txt": round(t_cos, 6)}
        return res


def w2_siglip2_base_mobile(out_dir: Path) -> dict[str, Any]:
    return _build_siglip_family(
        out_dir,
        repo_id="google/siglip2-base-patch16-224",
        model_id="siglip2-base-224-mobile",
        provider_id="imported:semantic:siglip2_base_224_mobile",
        display_name="SigLIP 2 Base 224 (Mobile, 多语言)",
        description="Google SigLIP 2 Base Patch16-224 (squash resize, pruned Gemma tokenizer no-BOS)",
        pc_zip_name="siglip2-base-224-mobile.zip",
        companion_zip_name=None,
        mobile_only=True,
    )


def w2_siglip2_so400m_384(out_dir: Path) -> dict[str, Any]:
    return _build_siglip_family(
        out_dir,
        repo_id="google/siglip2-so400m-patch14-384",
        model_id="siglip2-so400m-384",
        provider_id="imported:semantic:siglip2_so400m_384",
        display_name="SigLIP 2 SO400M-384 (PC, 旗舰多语言)",
        description="Google SigLIP 2 SO400M Patch14-384 + pruned Android Gemma text companion",
        pc_zip_name="siglip2-so400m-384.zip",
        companion_zip_name="siglip2-so400m-384-text.zip",
        mobile_only=False,
    )


def w2_fgclip2_base_mobile(out_dir: Path) -> dict[str, Any]:
    return _build_siglip_family(
        out_dir,
        repo_id="qihoo360/fg-clip2-base",
        model_id="fg-clip2-base-mobile",
        provider_id="imported:semantic:fg_clip2_base_mobile",
        display_name="FG-CLIP 2 Base (Mobile, 细粒度中英)",
        description="Qihoo360 FG-CLIP 2 Base fine-grained bilingual mobile encoder",
        pc_zip_name="fg-clip2-base-mobile.zip",
        companion_zip_name=None,
        mobile_only=True,
        trust_remote_code=True,
    )


def w2_fgclip2_so400m(out_dir: Path) -> dict[str, Any]:
    return _build_siglip_family(
        out_dir,
        repo_id="qihoo360/fg-clip2-so400m",
        model_id="fg-clip2-so400m",
        provider_id="imported:semantic:fg_clip2_so400m",
        display_name="FG-CLIP 2 SO400M (PC, 细粒度中英旗舰)",
        description="Qihoo360 FG-CLIP 2 SO400M fine-grained bilingual encoder + Android text companion",
        pc_zip_name="fg-clip2-so400m.zip",
        companion_zip_name="fg-clip2-so400m-text.zip",
        mobile_only=False,
        trust_remote_code=True,
    )


# ---------------------------------------------------------------------------
# Optional fallback: OpenCLIP MobileCLIP2-S2 / S4
# ---------------------------------------------------------------------------

def _build_mobileclip2_openclip(
    out_dir: Path, *, arch_name: str, model_id: str, provider_id: str, display_name: str, mobile_only: bool
) -> dict[str, Any]:
    import open_clip
    import torch

    model, _, preprocess = open_clip.create_model_and_transforms(arch_name, pretrained="dfndr2b")
    model.eval()
    tokenizer = open_clip.get_tokenizer(arch_name)
    image_size = 256
    mean, std = [0.0, 0.0, 0.0], [1.0, 1.0, 1.0]
    for t in getattr(preprocess, "transforms", []):
        if t.__class__.__name__ == "Normalize":
            mean = [float(x) for x in t.mean]
            std = [float(x) for x in t.std]

    class VisWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, pixel_values):
            return self.m.encode_image(pixel_values, normalize=False)

    class TxtWrap(torch.nn.Module):
        def __init__(self, m):
            super().__init__()
            self.m = m

        def forward(self, input_ids):
            return self.m.encode_text(input_ids, normalize=False)

    x_img = _preprocess_pil(_make_sample_image(image_size), size=image_size, mean=mean, std=std)
    x_ids = tokenizer([SAMPLE_TEXTS[1]]).numpy().astype(np.int64)
    with torch.no_grad():
        ref_vis = VisWrap(model)(torch.from_numpy(x_img)).numpy()
        ref_txt = TxtWrap(model)(torch.from_numpy(x_ids)).numpy()
    emb_dim = int(ref_vis.shape[-1])
    seq_len = int(x_ids.shape[-1])

    # Export OpenCLIP BPE vocab/merges from embedded SimpleTokenizer
    st = tokenizer.tokenizer
    vocab_dict = st.encoder
    merges_list = ["#version: 0.2"] + [f"{a} {b}" for (a, b) in sorted(st.bpe_ranks.keys(), key=lambda k: st.bpe_ranks[k])]

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        vis_raw, vis_norm, vis_fp16 = tmp / "vis_raw.onnx", tmp / "vis_norm.onnx", tmp / "visual.onnx"
        txt_raw, txt_norm, txt_fp16 = tmp / "txt_raw.onnx", tmp / "txt_norm.onnx", tmp / "text.onnx"
        _export_torch_onnx(
            VisWrap(model),
            (torch.from_numpy(x_img),),
            vis_raw,
            input_names=["pixel_values"],
            output_names=["image_embeds"],
            dynamic_axes={"pixel_values": {0: "batch"}, "image_embeds": {0: "batch"}},
        )
        _export_torch_onnx(
            TxtWrap(model),
            (torch.from_numpy(x_ids),),
            txt_raw,
            input_names=["input_ids"],
            output_names=["text_embeds"],
            dynamic_axes={"input_ids": {0: "batch"}, "text_embeds": {0: "batch"}},
        )
        del model
        gc.collect()

        b1.normalize_onnx_single_file(vis_raw, vis_norm)
        b1.normalize_onnx_single_file(txt_raw, txt_norm)
        eps.convert_onnx_weights_to_fp16_storage(vis_norm, vis_fp16)
        eps.convert_onnx_weights_to_fp16_storage(txt_norm, txt_fp16)
        b1.normalize_onnx_single_file(vis_fp16, vis_fp16)
        b1.normalize_onnx_single_file(txt_fp16, txt_fp16)
        v_cos = _verify_ort_vs_ref(vis_fp16, {"pixel_values": x_img}, ref_vis, label=f"{model_id}:vis")
        t_cos = _verify_ort_vs_ref(txt_fp16, {"input_ids": x_ids}, ref_txt, label=f"{model_id}:txt")

        manifest = {
            "schemaVersion": 1,
            "slotId": "semantic",
            "architectureFamily": "clip_dual_encoder_onnx",
            "providerId": provider_id,
            "modelId": model_id,
            "displayName": display_name,
            "modelVersion": 1,
            "runtime": "onnx",
            "description": f"Apple {arch_name} dual encoder (Apple AMLR license, non-commercial)",
            "files": {
                "visualModel": "visual.onnx",
                "textModel": "text.onnx",
                "vocab": "vocab.json",
                "merges": "merges.txt",
            },
            "contract": {
                "imageSize": image_size,
                "contextLength": seq_len,
                "embeddingDim": emb_dim,
                "mean": mean,
                "std": std,
                "sotTokenId": 49406,
                "eotTokenId": 49407,
                "l2Normalize": True,
            },
        }
        out_zip = out_dir / f"{model_id}.zip"
        b1.write_zip_atomic(
            out_zip,
            manifest,
            {
                "visual.onnx": vis_fp16,
                "text.onnx": txt_fp16,
                "vocab.json": json.dumps(vocab_dict, ensure_ascii=False).encode("utf-8"),
                "merges.txt": ("\n".join(merges_list) + "\n").encode("utf-8"),
            },
        )
    res = b1.verify_android_zip_ort(out_zip) if mobile_only else b1.verify_pc_backend_ort(out_zip, "semantic", "clip_dual_encoder_onnx")
    res["cosines"] = {"vis": round(v_cos, 6), "txt": round(t_cos, 6)}
    return res


def w2_mobileclip2_s2(out_dir: Path) -> dict[str, Any]:
    return _build_mobileclip2_openclip(
        out_dir,
        arch_name="MobileCLIP2-S2",
        model_id="mobileclip2-s2",
        provider_id="imported:semantic:mobileclip2_s2",
        display_name="Apple MobileCLIP2-S2 (256, Fast Mobile)",
        mobile_only=True,
    )


def w2_mobileclip2_s4(out_dir: Path) -> dict[str, Any]:
    return _build_mobileclip2_openclip(
        out_dir,
        arch_name="MobileCLIP2-S4",
        model_id="mobileclip2-s4",
        provider_id="imported:semantic:mobileclip2_s4",
        display_name="Apple MobileCLIP2-S4 (256, Fast PC)",
        mobile_only=False,
    )


# ---------------------------------------------------------------------------
# Wave 3: MetaCLIP 2 Worldwide Huge-378 + Lossless XLM-V 901k Pruned Companion
# ---------------------------------------------------------------------------

def w3_metaclip2_huge_378(out_dir: Path) -> dict[str, Any]:
    import onnxruntime as ort
    from huggingface_hub import HfApi

    repo_id = "onnx-community/metaclip-2-worldwide-huge-378-ONNX"
    endpoint = os.environ.get("HF_ENDPOINT") or "https://hf-mirror.com"
    files_list = HfApi(endpoint=endpoint).list_repo_files(repo_id)
    print(f"  [metaclip2] repo files count={len(files_list)}")

    def _dl_pair(base: str) -> Path:
        p = b1.hf_dl(repo_id, base)
        for suffix in ("_data", ".data"):
            data_f = f"{base}{suffix}"
            if data_f in files_list:
                b1.hf_dl(repo_id, data_f)
        return p

    vis_src = _dl_pair("onnx/vision_model.onnx")
    txt_src = _dl_pair("onnx/text_model.onnx")
    tok_json_path = b1.hf_dl(repo_id, "tokenizer.json")
    pp_cfg = json.loads(b1.hf_dl(repo_id, "preprocessor_config.json").read_text(encoding="utf-8")) if "preprocessor_config.json" in files_list else {}
    tok_cfg = json.loads(b1.hf_dl(repo_id, "tokenizer_config.json").read_text(encoding="utf-8")) if "tokenizer_config.json" in files_list else {}
    cfg = json.loads(b1.hf_dl(repo_id, "config.json").read_text(encoding="utf-8")) if "config.json" in files_list else {}

    mean = [float(x) for x in (pp_cfg.get("image_mean") or [0.48145466, 0.4578275, 0.40821073])]
    std = [float(x) for x in (pp_cfg.get("image_std") or [0.26862954, 0.26130258, 0.27577711])]
    text_cfg = cfg.get("text_config") or {}
    orig_vocab = int(text_cfg.get("vocab_size") or 901629)
    max_seq_len = int(text_cfg.get("max_position_embeddings") or tok_cfg.get("model_max_length") or 77)
    if max_seq_len > 256:
        max_seq_len = 77
    eos_id = int(text_cfg.get("eos_token_id") or 2)
    bos_id = int(text_cfg.get("bos_token_id") or 0)
    pad_id = int(text_cfg.get("pad_token_id") or 1)

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        vis_fp16 = tmp / "visual.onnx"
        txt_fp16 = tmp / "text.onnx"

        # Process vision graph purely in-memory (avoids >2 GiB FP32 single-file protobuf limit)
        vis_info = _process_onnx_in_memory_and_save(
            vis_src,
            vis_fp16,
            preferred_outputs=("image_embeds", "pooler_output"),
            convert_fp16=True,
        )
        print(f"  [metaclip2] Vision FP16: {vis_info}")
        vm = onnx.load(str(vis_fp16), load_external_data=False)
        emb_dim = int(vm.graph.output[0].type.tensor_type.shape.dim[-1].dim_value or 1024)

        # Lossless strict CJK+JP+ASCII pruning capped to stay strictly < 1 GiB (Android single-entry & archive limit)
        # Non-embedding transformer FP16 is ~580 MiB, leaving ~380 MiB (~190k tokens @ 2 KiB/token FP16).
        pruned_bytes, kept_ids, p_stats = _prune_hf_tokenizer_json_bytes(
            tok_json_path,
            strict_cjk_ascii=True,
            max_vocab_size=190_000,
        )
        print(f"  [metaclip2] Pruned XLM-V vocab (strict CJK+JP+ASCII, cap=190k): {p_stats}")
        if len(pruned_bytes) >= 32 * 1024 * 1024:
            pruned_bytes, kept_ids, p_stats = _prune_hf_tokenizer_json_bytes(
                tok_json_path,
                strict_cjk_ascii=True,
                max_vocab_size=150_000,
            )
            print(f"  [metaclip2] Re-pruned XLM-V vocab (cap=150k): {p_stats}")

        # Pick real surviving ASCII, CJK, and JP token IDs from the pruned vocab for exact parity check
        raw_vocab = json.loads(tok_json_path.read_text(encoding="utf-8"))["model"]["vocab"]
        kept_set = set(kept_ids)
        probe_ids = [
            next((i for i in kept_ids if i > 10 and "cat" in raw_vocab[i][0].lower()), kept_ids[10]),
            next((i for i in kept_ids if i > 10 and any(0x4E00 <= ord(c) <= 0x9FFF for c in raw_vocab[i][0])), kept_ids[11]),
            next((i for i in kept_ids if i > 10 and any(0x3040 <= ord(c) <= 0x30FF for c in raw_vocab[i][0])), kept_ids[12]),
        ]
        assert all(i in kept_set for i in probe_ids)
        print(f"  [metaclip2] Parity probe tokens: {[(i, raw_vocab[i][0]) for i in probe_ids]}")

        # Reference full-vocab text output directly on materialized hardlinks (avoids HF symlink check)
        mat_ref_dir = tmp / "mat_ref_txt"
        mat_txt_src = b1.materialize_onnx_with_data(txt_src, mat_ref_dir)
        ref_sess = ort.InferenceSession(str(mat_txt_src), providers=["CPUExecutionProvider"])
        ref_inp_names = [i.name for i in ref_sess.get_inputs()]
        ref_out_names = [o.name for o in ref_sess.get_outputs()]
        chosen_out_name = next(
            (n for n in ("text_embeds", "pooler_output") if n in ref_out_names),
            ref_out_names[0],
        )
        sample_ids = np.full((1, max_seq_len), pad_id, dtype=np.int64)
        sample_ids[0, :5] = [bos_id, probe_ids[0], probe_ids[1], probe_ids[2], eos_id]
        sample_mask = (sample_ids != pad_id).astype(np.int64)
        ref_feeds: dict[str, np.ndarray] = {}
        for name in ref_inp_names:
            ref_feeds[name] = sample_mask if ("mask" in name.lower()) else sample_ids
        ref_txt = ref_sess.run([chosen_out_name], ref_feeds)[0]
        del ref_sess
        gc.collect()

        # Prune embedding + FP16 weights + normalize + save ONCE in-memory
        txt_info = _process_onnx_in_memory_and_save(
            txt_src,
            txt_fp16,
            preferred_outputs=(chosen_out_name, "text_embeds", "pooler_output"),
            kept_ids=kept_ids,
            orig_vocab_size=orig_vocab,
            convert_fp16=True,
        )
        print(f"  [metaclip2] Text pruned+FP16: {txt_info}")

        old_to_new = {oid: nid for nid, oid in enumerate(kept_ids)}
        remapped_ids = np.vectorize(lambda tid: old_to_new.get(int(tid), 3))(sample_ids).astype(np.int64)
        new_feeds = {
            k: (sample_mask if ("mask" in k.lower()) else remapped_ids) for k in ref_feeds
        }
        t_cos = _verify_ort_vs_ref(txt_fp16, new_feeds, ref_txt, label="metaclip2:txt-pruned-fp16", min_cosine=0.999)
        bindings, _ = _detect_input_bindings(txt_fp16)

        res = _build_pc_and_companion_zips(
            out_dir=out_dir,
            pc_zip_name="metaclip2-worldwide-huge-378.zip",
            companion_zip_name="metaclip2-worldwide-huge-378-text.zip",
            provider_id="imported:semantic:metaclip2_worldwide_huge_378",
            model_id="metaclip2-worldwide-huge-378",
            display_name="MetaCLIP 2 Worldwide Huge-378 (PC, 旗舰多语言)",
            description="MetaCLIP 2 Worldwide Huge-378 with losslessly pruned XLM-V Android text companion",
            vis_onnx_fp16=vis_fp16,
            txt_onnx_fp16=txt_fp16,
            extra_tok_files={"tokenizer.json": pruned_bytes},
            extra_tok_manifest={"tokenizerJson": "tokenizer.json"},
            image_size=378,
            max_seq_len=max_seq_len,
            embedding_dim=emb_dim,
            mean=mean,
            std=std,
            sot_token_id=old_to_new.get(bos_id, bos_id),
            eot_token_id=old_to_new.get(eos_id, eos_id),
            tokenizer_type="sentencepiece",
            pooling="first_output",
            lowercase=False,
            nfkc_normalize=True,
            skip_english_translation=True,
            resize_mode="center_crop",
            add_bos=True,
            pad_token_id=old_to_new.get(pad_id, pad_id),
            input_bindings=bindings,
            mobile_only=False,
        )
        res["prune"] = p_stats
        res["txtCosine"] = round(t_cos, 6)
        return res


WAVE2_JOBS = [
    ("places365-resnet50-zh", w2_places365),
    ("cn-clip-vit-b16-mobile", w2_cn_clip_b16_mobile),
    ("cn-clip-vit-l14-336", w2_cn_clip_l14_336),
    ("xlm-roberta-base-vit-b32-mobile", w2_xlmr_base_b32_mobile),
    ("siglip2-base-224-mobile", w2_siglip2_base_mobile),
    ("siglip2-so400m-384", w2_siglip2_so400m_384),
    ("fg-clip2-base-mobile", w2_fgclip2_base_mobile),
    ("fg-clip2-so400m", w2_fgclip2_so400m),
]

OPTIONAL_FALLBACK_JOBS = [
    ("mobileclip2-s2", w2_mobileclip2_s2),
    ("mobileclip2-s4", w2_mobileclip2_s4),
]

WAVE3_JOBS = [
    ("metaclip2-worldwide-huge-378", w3_metaclip2_huge_378),
]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--wave", choices=["2", "3", "fallback"], default="2")
    parser.add_argument("--only", default=None)
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--out-dir", default=str(Path.home() / "localalbum_hub_dist"))
    args = parser.parse_args()

    jobs = {"2": WAVE2_JOBS, "3": WAVE3_JOBS, "fallback": OPTIONAL_FALLBACK_JOBS}[args.wave]
    out_dir = Path(args.out_dir).expanduser()
    out_dir.mkdir(parents=True, exist_ok=True)
    passed: list[str] = []
    failed: dict[str, str] = {}

    for name, fn in jobs:
        if args.only and name != args.only:
            continue
        zip_path = out_dir / f"{name}.zip"
        if zip_path.is_file() and not args.only and not args.force:
            print(f"[SKIP] {name} already exists ({zip_path.stat().st_size / (1024**2):.1f} MiB)")
            continue
        print(f"\n=== [BUILD] {name} ===")
        try:
            info = fn(out_dir)
            passed.append(name)
            sz = zip_path.stat().st_size / (1024**2) if zip_path.is_file() else 0.0
            print(f"[PASS] {name}: {sz:.1f} MiB -> {json.dumps(info, ensure_ascii=False)}")
        except Exception as exc:
            import traceback

            traceback.print_exc()
            failed[name] = str(exc)
            print(f"[FAIL] {name}: {exc}", file=sys.stderr)
        finally:
            gc.collect()

    print("\n=== EXPORT SUMMARY ===")
    print(json.dumps({"passed": passed, "failed": failed}, indent=2, ensure_ascii=False))
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
