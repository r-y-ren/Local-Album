#!/usr/bin/env python3
"""
导出轻量同系无审查跨模态模型 EVA02-CLIP-B-16 (224, Merged-2B) 为 INT8 ONNX。

与内置 EVA02-CLIP-L-14-336 同属 BAAI EVA02-CLIP (Merged-2B) 无审查谱系：
- 对真实照片与二次元插画/漫画/Cosplay/AIGC 均保持良好跨模态理解
- 视觉输入 224x224、输出 512 维，计算量约为 L-14@336 的 1/10，体积约 140MB（INT8）
- 输出文件名与 App 内 Eva02ClipProvider.SPEC_B16_224 完全匹配：
    eva02_b16_visual_224_int8.onnx
    eva02_b16_text_int8.onnx

用法:
    pip install torch open_clip_torch onnx onnxruntime
    python scripts/export_eva02_b16_onnx.py --output-dir app/src/full/assets/models/eva02_clip

或免重新打包，直接推送到设备测试：
    python scripts/export_eva02_b16_onnx.py --output-dir /tmp/eva02_b16
    adb push /tmp/eva02_b16/eva02_b16_visual_224_int8.onnx /sdcard/Download/
    adb push /tmp/eva02_b16/eva02_b16_text_int8.onnx /sdcard/Download/
"""

import argparse
import os
import tempfile
import onnx
import torch
import torch.nn as nn
import open_clip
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


def export_model(output_dir: str, model_name: str, pretrained: str) -> None:
    os.makedirs(output_dir, exist_ok=True)
    print(f"[1/4] 加载模型 {model_name} ({pretrained}) ...")
    model, _, _ = open_clip.create_model_and_transforms(model_name, pretrained=pretrained)
    model.eval()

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
        )
        patch_onnx_for_mobile_ort(text_fp32)

        print("[4/4] 执行 INT8 动态量化 ...")
        visual_int8 = os.path.join(output_dir, "eva02_b16_visual_224_int8.onnx")
        text_int8 = os.path.join(output_dir, "eva02_b16_text_int8.onnx")
        quantize_dynamic(visual_fp32, visual_int8, weight_type=QuantType.QUInt8)
        quantize_dynamic(text_fp32, text_int8, weight_type=QuantType.QUInt8)

        print(f"完成！输出文件:")
        print(f"  - {visual_int8} ({os.path.getsize(visual_int8) / 1024 / 1024:.1f} MB)")
        print(f"  - {text_int8} ({os.path.getsize(text_int8) / 1024 / 1024:.1f} MB)")


def main() -> None:
    parser = argparse.ArgumentParser(description="Export EVA02-CLIP-B-16 (Merged-2B) to INT8 ONNX")
    parser.add_argument(
        "--output-dir",
        default="app/src/full/assets/models/eva02_clip",
        help="输出目录（默认 app/src/full/assets/models/eva02_clip）",
    )
    parser.add_argument("--model", default="EVA02-B-16", help="open_clip 模型名")
    parser.add_argument("--pretrained", default="merged2b_s8b_b131k", help="open_clip 预训练权重名")
    args = parser.parse_args()
    export_model(args.output_dir, args.model, args.pretrained)


if __name__ == "__main__":
    main()
