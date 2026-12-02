#!/usr/bin/env python3
"""
导出轻量同系无审查跨模态模型 EVA02-CLIP-B-16 (224, Merged-2B) 为 INT8 ONNX，
并支持直接打包为符合 LocalAlbum v1 规范的标准化 .zip 模型包。

与内置 EVA02-CLIP-L-14-336 同属 BAAI EVA02-CLIP (Merged-2B) 无审查谱系：
- 对真实照片与二次元插画/漫画/Cosplay/AIGC 均保持良好跨模态理解
- 视觉输入 224x224、输出 512 维，计算量约为 L-14@336 的 1/10，体积约 140MB（INT8）
- 输出文件名与 App 内 Eva02ClipProvider.SPEC_B16_224 完全匹配：
    eva02_b16_visual_224_int8.onnx
    eva02_b16_text_int8.onnx

用法:
    pip install torch open_clip_torch onnx onnxruntime
    python scripts/export_eva02_b16_onnx.py --output-dir app/src/full/assets/models/eva02_clip

直接导出并生成可导入的标准化 .zip 模型包:
    python scripts/export_eva02_b16_onnx.py \\
        --output-dir /path/to/staging \\
        --package-zip dist/model_packages/eva02-clip-b16-224.zip
"""

from __future__ import annotations

import argparse
import inspect
import os
from pathlib import Path
import sys
import tempfile
from typing import Any

import onnx

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from package_model_zip import (  # noqa: E402
    ALLOWED_ONNX_DOMAINS,
    DEFAULT_CLIP_MEAN,
    DEFAULT_CLIP_STD,
    MAX_ONNX_IR_VERSION,
    PackageValidationError,
    SCHEMA_VERSION,
    ValidationReport,
    inspect_onnx_bytes,
    pack_model_zip,
)


def patch_onnx_for_mobile_ort(model_path: str) -> None:
    """修复移动端 ONNX Runtime opset 17 已知兼容性问题（Split num_outputs / ArgMax INT64）。"""
    model = onnx.load(model_path)
    graph = model.graph
    changed = False

    # 1. 移除 opset 17 不支持的 Split.num_outputs 属性
    for node in graph.node:
        if node.op_type == "Split":
            attrs_to_remove = [a for a in node.attribute if a.name == "num_outputs"]
            for a in attrs_to_remove:
                node.attribute.remove(a)
                changed = True

    # 2. 若 ArgMax 输入为 INT64（常见于 CLIP text EOS token 定位），前插 Cast -> FLOAT
    new_nodes = []
    for idx, node in enumerate(graph.node):
        if node.op_type == "ArgMax" and len(node.input) == 1:
            cast_out = f"{node.input[0]}_cast_f32_{idx}"
            cast_node = onnx.helper.make_node(
                "Cast",
                inputs=[node.input[0]],
                outputs=[cast_out],
                to=onnx.TensorProto.FLOAT,
            )
            node.input[0] = cast_out
            new_nodes.append(cast_node)
            changed = True
        new_nodes.append(node)

    if changed:
        del graph.node[:]
        graph.node.extend(new_nodes)
        onnx.save(model, model_path)


def verify_exported_onnx(model_path: str) -> None:
    """校验导出的 ONNX 文件不含外部权重、ir_version <= 10 且仅使用标准算子域。"""
    data = Path(model_path).read_bytes()
    summary = inspect_onnx_bytes(data, label=os.path.basename(model_path))
    if summary.ir_version > MAX_ONNX_IR_VERSION:
        raise PackageValidationError(
            f"{model_path}: ir_version={summary.ir_version} > {MAX_ONNX_IR_VERSION}"
        )
    for domain in summary.node_domains:
        if domain not in ALLOWED_ONNX_DOMAINS:
            raise PackageValidationError(f"{model_path}: disallowed domain {domain!r}")


def _torch_export_kwargs(torch_module: Any) -> dict[str, Any]:
    """Build compatible kwargs for torch.onnx.export across PyTorch 1.x / 2.x (incl. 2.14)."""
    kwargs: dict[str, Any] = {}
    sig = inspect.signature(torch_module.onnx.export)
    if "dynamo" in sig.parameters:
        kwargs["dynamo"] = False
    if "external_data" in sig.parameters:
        kwargs["external_data"] = False
    return kwargs


def _quantize_dynamic_kwargs(quantize_fn: Any) -> dict[str, Any]:
    """Ensure quantize_dynamic never emits external .onnx.data sidecar files."""
    kwargs: dict[str, Any] = {}
    sig = inspect.signature(quantize_fn)
    if "use_external_data_format" in sig.parameters:
        kwargs["use_external_data_format"] = False
    return kwargs


def export_model(output_dir: str, model_name: str, pretrained: str) -> tuple[str, str]:
    import open_clip
    import torch
    import torch.nn as nn
    from onnxruntime.quantization import QuantType, quantize_dynamic

    class VisualWrapper(nn.Module):
        def __init__(self, clip_model: nn.Module) -> None:
            super().__init__()
            self.clip_model = clip_model

        def forward(self, image: torch.Tensor) -> torch.Tensor:
            return self.clip_model.encode_image(image)

    class TextWrapper(nn.Module):
        def __init__(self, clip_model: nn.Module) -> None:
            super().__init__()
            self.clip_model = clip_model

        def forward(self, text: torch.Tensor) -> torch.Tensor:
            # 使用 float 版本的 argmax 规避部分移动版 ONNX Runtime 对 INT64 ArgMax 的算子限制
            return self.clip_model.encode_text(text)

    os.makedirs(output_dir, exist_ok=True)
    print(f"[1/4] 加载模型 {model_name} ({pretrained}) ...")
    model, _, _ = open_clip.create_model_and_transforms(model_name, pretrained=pretrained)
    model.eval()

    export_extra = _torch_export_kwargs(torch)
    quant_extra = _quantize_dynamic_kwargs(quantize_dynamic)

    with tempfile.TemporaryDirectory() as tmpdir:
        visual_fp32 = os.path.join(tmpdir, "visual_fp32.onnx")
        text_fp32 = os.path.join(tmpdir, "text_fp32.onnx")

        print("[2/4] 导出视觉编码器 (224x224 -> 512d) ...")
        dummy_img = torch.randn(1, 3, 224, 224, dtype=torch.float32)
        torch.onnx.export(
            VisualWrapper(model),
            dummy_img,
            visual_fp32,
            input_names=["image"],
            output_names=["image_embeddings"],
            opset_version=17,
            do_constant_folding=True,
            **export_extra,
        )
        patch_onnx_for_mobile_ort(visual_fp32)

        print("[3/4] 导出文本编码器 (77 tokens -> 512d) ...")
        dummy_txt = torch.zeros((1, 77), dtype=torch.int64)
        dummy_txt[0, 0] = 49406
        dummy_txt[0, 1] = 320
        dummy_txt[0, 2] = 49407
        torch.onnx.export(
            TextWrapper(model),
            dummy_txt,
            text_fp32,
            input_names=["text"],
            output_names=["text_embeddings"],
            opset_version=17,
            do_constant_folding=True,
            **export_extra,
        )
        patch_onnx_for_mobile_ort(text_fp32)

        print("[4/4] 执行 INT8 动态量化 ...")
        visual_int8 = os.path.join(output_dir, "eva02_b16_visual_224_int8.onnx")
        text_int8 = os.path.join(output_dir, "eva02_b16_text_int8.onnx")
        quantize_dynamic(visual_fp32, visual_int8, weight_type=QuantType.QUInt8, **quant_extra)
        quantize_dynamic(text_fp32, text_int8, weight_type=QuantType.QUInt8, **quant_extra)

        verify_exported_onnx(visual_int8)
        verify_exported_onnx(text_int8)

        print("完成！输出文件:")
        print(f"  - {visual_int8} ({os.path.getsize(visual_int8) / 1024 / 1024:.1f} MB)")
        print(f"  - {text_int8} ({os.path.getsize(text_int8) / 1024 / 1024:.1f} MB)")
        return visual_int8, text_int8


def package_exported_eva02_b16(
    visual_onnx: str | os.PathLike[str],
    text_onnx: str | os.PathLike[str],
    tokenizer_dir: str | os.PathLike[str],
    package_zip: str | os.PathLike[str],
    *,
    provider_id: str = "imported:semantic:eva02_clip_b16_224",
    model_id: str = "eva02-clip-b16-224",
    display_name: str = "EVA02-CLIP-B/16 (224)",
    model_version: int = 1,
    image_size: int = 224,
    embedding_dim: int = 512,
    context_length: int = 77,
) -> ValidationReport:
    """Bundle exported EVA02-CLIP-B/16 ONNX models and CLIP BPE tokenizer into a standard .zip."""
    tok_dir = Path(tokenizer_dir)
    vocab_path = tok_dir / "vocab.json"
    merges_path = tok_dir / "merges.txt"
    tok_cfg_path = tok_dir / "tokenizer_config.json"

    files_map: dict[str, str] = {
        "visualModel": Path(visual_onnx).name,
        "textModel": Path(text_onnx).name,
        "vocab": "vocab.json",
        "merges": "merges.txt",
    }
    sources: dict[str, str | os.PathLike[str]] = {
        "visualModel": visual_onnx,
        "textModel": text_onnx,
        "vocab": vocab_path,
        "merges": merges_path,
    }
    if tok_cfg_path.is_file():
        files_map["tokenizerConfig"] = "tokenizer_config.json"
        sources["tokenizerConfig"] = tok_cfg_path

    manifest: dict[str, Any] = {
        "schemaVersion": SCHEMA_VERSION,
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "providerId": provider_id,
        "modelId": model_id,
        "displayName": display_name,
        "modelVersion": model_version,
        "runtime": "onnx",
        "description": "EVA02-CLIP-B/16@224 INT8 dual-encoder semantic model package",
        "files": files_map,
        "contract": {
            "imageSize": image_size,
            "contextLength": context_length,
            "embeddingDim": embedding_dim,
            "mean": list(DEFAULT_CLIP_MEAN),
            "std": list(DEFAULT_CLIP_STD),
            "sotTokenId": 49406,
            "eotTokenId": 49407,
            "l2Normalize": True,
        },
    }
    return pack_model_zip(manifest, sources, package_zip)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Export EVA02-CLIP-B-16 (Merged-2B) to INT8 ONNX")
    parser.add_argument(
        "--output-dir",
        default="app/src/full/assets/models/eva02_clip",
        help="输出目录（默认 app/src/full/assets/models/eva02_clip）",
    )
    parser.add_argument("--model", default="EVA02-B-16", help="open_clip 模型名")
    parser.add_argument("--pretrained", default="merged2b_s8b_b131k", help="open_clip 预训练权重名")
    parser.add_argument(
        "--package-zip",
        default=None,
        help="可选：将导出的 ONNX 与分词器打包为标准化 .zip 模型包",
    )
    parser.add_argument(
        "--tokenizer-dir",
        default="app/src/full/assets/models/eva02_clip",
        help="CLIP 分词器目录（包含 vocab.json / merges.txt / tokenizer_config.json）",
    )
    parser.add_argument(
        "--provider-id",
        default="imported:semantic:eva02_clip_b16_224",
        help="manifest.json providerId",
    )
    parser.add_argument(
        "--model-id",
        default="eva02-clip-b16-224",
        help="manifest.json modelId",
    )
    parser.add_argument(
        "--display-name",
        default="EVA02-CLIP-B/16 (224)",
        help="manifest.json displayName",
    )
    parser.add_argument(
        "--model-version",
        type=int,
        default=1,
        help="manifest.json modelVersion (>= 1)",
    )
    args = parser.parse_args(argv)

    visual_int8, text_int8 = export_model(args.output_dir, args.model, args.pretrained)
    if args.package_zip:
        report = package_exported_eva02_b16(
            visual_int8,
            text_int8,
            args.tokenizer_dir,
            args.package_zip,
            provider_id=args.provider_id,
            model_id=args.model_id,
            display_name=args.display_name,
            model_version=args.model_version,
        )
        print(f"已生成并校验标准模型包: {report.zip_path} ({report.total_uncompressed_bytes / 1024 / 1024:.1f} MB 未压缩)")


if __name__ == "__main__":
    main()
