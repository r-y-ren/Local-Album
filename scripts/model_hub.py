#!/usr/bin/env python3
"""Hugging Face Model Hub catalog, downloader, and publisher for LocalAlbum offline models.

Hosting layout (default repo `renyxin/LocalAlbum-Models`):
  - README.md               (Model Card with matrix, mirror guide, and upstream licenses)
  - catalog.json            (Machine-readable index with SHA-256, sizes, HF & hf-mirror URLs)
  - mobile/{semantic,scene,face,ocr}/*.zip
  - companion_text/*.zip
  - pc/{semantic,scene,face,ocr,asr}/*.zip

Android remains 100% offline: users download mobile `.zip` packages externally from
Hugging Face (or `https://hf-mirror.com`) and import them locally via SAF.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile
from typing import Any
import urllib.parse
import urllib.request
import zipfile

DEFAULT_HF_REPO = os.environ.get("LOCALALBUM_HF_REPO", "renyxin/LocalAlbum-Models")
DEFAULT_HF_ENDPOINT = os.environ.get("HF_ENDPOINT", "https://huggingface.co").rstrip("/")
HF_MIRROR_ENDPOINT = "https://hf-mirror.com"

# Canonical catalog metadata covering starter packs + Batch A + Batch B + Batch C
CATALOG_ENTRIES: dict[str, dict[str, Any]] = {
    # ── Starter packs (already built in dist/model_packages/) ──
    "eva02-clip-b16-224": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "starter",
        "repoPath": "mobile/semantic/eva02-clip-b16-224.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "QuanSun/EVA-CLIP",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "轻量高速手机端语义检索（默认推荐入门）",
    },
    "eva02-clip-l14-336": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "starter",
        "repoPath": "mobile/semantic/eva02-clip-l14-336.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "QuanSun/EVA-CLIP",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "高精度手机端语义检索（低过滤）",
    },
    "insightface-buffalo-l": {
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "batch": "starter",
        "repoPath": "mobile/face/insightface-buffalo-l.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "deepinsight/insightface",
        "license": "Non-Commercial Research Only",
        "commercialUse": False,
        "recommendedFor": "通用高精度人脸检测与聚类",
    },
    "mobilenet-v3-large": {
        "platform": "mobile",
        "slotId": "scene",
        "architectureFamily": "image_classifier_tflite",
        "batch": "starter",
        "repoPath": "mobile/scene/mobilenet-v3-large.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "google/mobilenet",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "极速轻量场景分类（ImageNet-1K）",
    },
    "ppocr-v6det-v5rec": {
        "platform": "mobile",
        "slotId": "ocr",
        "architectureFamily": "ppocr_db_ctc_onnx",
        "batch": "starter",
        "repoPath": "mobile/ocr/ppocr-v6det-v5rec.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "PaddlePaddle/PaddleOCR",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "手机端与 PC 端均衡中英文 OCR",
    },
    # ── Batch A: Zero-code drop-in packs ──
    "antelopev2-mobile": {
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "batch": "A",
        "repoPath": "mobile/face/antelopev2-mobile.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "immich-app/antelopev2",
        "license": "Non-Commercial Research Only",
        "commercialUse": False,
        "recommendedFor": "高精度 Glint360K-R100 人脸聚类（手机端）",
    },
    "insightface-buffalo-s": {
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "batch": "A",
        "repoPath": "mobile/face/insightface-buffalo-s.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "deepinsight/insightface",
        "license": "Non-Commercial Research Only",
        "commercialUse": False,
        "recommendedFor": "极轻量 ~16MB 老旧手机人脸聚类",
    },
    "insightface-buffalo-m": {
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "batch": "A",
        "repoPath": "mobile/face/insightface-buffalo-m.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "deepinsight/insightface",
        "license": "Non-Commercial Research Only",
        "commercialUse": False,
        "recommendedFor": "体积与精度均衡 ~110MB 人脸聚类",
    },
    "auraface-v1": {
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "batch": "A",
        "repoPath": "mobile/face/auraface-v1.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "fal/AuraFace-v1",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "可商用许可的高精度人脸识别（搭配 SCRFD-10G）",
    },
    "ppocr-v5-server": {
        "platform": "pc",
        "slotId": "ocr",
        "architectureFamily": "ppocr_db_ctc_onnx",
        "batch": "A",
        "repoPath": "pc/ocr/ppocr-v5-server.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "PaddlePaddle/PaddleOCR",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端最高精度文档/截图 OCR（Server Det+Rec）",
    },
    "ppocr-mobile-v6det-v5srvrec": {
        "platform": "mobile",
        "slotId": "ocr",
        "architectureFamily": "ppocr_db_ctc_onnx",
        "batch": "A",
        "repoPath": "mobile/ocr/ppocr-mobile-v6det-v5srvrec.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "PaddlePaddle/PaddleOCR",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "手机端高精度混合 OCR（v6 Small Det + v5 Server Rec）",
    },
    "places365-resnet50-zh": {
        "platform": "mobile",
        "slotId": "scene",
        "architectureFamily": "image_classifier_onnx",
        "batch": "A",
        "repoPath": "mobile/scene/places365-resnet50-zh.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "CSAILVision/places365",
        "license": "CC-BY-4.0 / BSD-like",
        "commercialUse": True,
        "recommendedFor": "365 类真实场景分类（附中文双语标签）",
    },
    "wd-swinv2-tagger-v3": {
        "platform": "pc",
        "slotId": "scene",
        "architectureFamily": "multilabel_tagger_onnx",
        "batch": "A",
        "repoPath": "pc/scene/wd-swinv2-tagger-v3.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "SmilingWolf/wd-swinv2-tagger-v3",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端高质量二次元/插画多标签打标",
    },
    "wd-convnext-tagger-v3": {
        "platform": "pc",
        "slotId": "scene",
        "architectureFamily": "multilabel_tagger_onnx",
        "batch": "A",
        "repoPath": "pc/scene/wd-convnext-tagger-v3.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "SmilingWolf/wd-convnext-tagger-v3",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端高速卷积架构多标签打标",
    },
    "mobileclip2-s2": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "A",
        "repoPath": "mobile/semantic/mobileclip2-s2.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "apple/MobileCLIP2-S2",
        "license": "Apple AMLR",
        "commercialUse": False,
        "recommendedFor": "手机端极速现代 CLIP 双塔语义检索",
    },
    "mobileclip2-s4": {
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "A",
        "repoPath": "pc/semantic/mobileclip2-s4.zip",
        "minAppVersion": "1.0.0",
        "upstreamRepo": "apple/MobileCLIP2-S4",
        "license": "Apple AMLR",
        "commercialUse": False,
        "recommendedFor": "PC 端高速高准确度英文语义编码器",
    },
    "cn-clip-vit-l14-336": {
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "A",
        "repoPath": "pc/semantic/cn-clip-vit-l14-336.zip",
        "companionTextId": "cn-clip-vit-l14-336-text",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "OFA-Sys/chinese-clip-vit-large-patch14-336px",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "PC 端原生中文语义检索主力模型",
    },
    # ── Batch B: Unlocked capabilities ──
    "cn-clip-vit-b16-mobile": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "mobile/semantic/cn-clip-vit-b16-mobile.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "OFA-Sys/chinese-clip-vit-base-patch16",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "手机端原生中文语义检索（无需英文翻译）",
    },
    "xlm-roberta-base-vit-b32-mobile": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "mobile/semantic/xlm-roberta-base-vit-b32-mobile.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "laion/CLIP-ViT-B-32-xlm-roberta-base-laion5B-s13B-b90k",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "手机端多语言低过滤检索（LAION-5B）",
    },
    "siglip2-base-224-mobile": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "mobile/semantic/siglip2-base-224-mobile.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "google/siglip2-base-patch16-224",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "手机端 Google SigLIP 2 多语言日常检索",
    },
    "siglip2-so400m-384": {
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "pc/semantic/siglip2-so400m-384.zip",
        "companionTextId": "siglip2-so400m-384-text",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "google/siglip2-so400m-patch14-384",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端旗舰级日常多语言图文检索",
    },
    "fg-clip2-base-mobile": {
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "mobile/semantic/fg-clip2-base-mobile.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "qihoo360/fg-clip2-base",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "手机端中英细粒度区域/细节理解",
    },
    "fg-clip2-so400m": {
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "pc/semantic/fg-clip2-so400m.zip",
        "companionTextId": "fg-clip2-so400m-text",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "qihoo360/fg-clip2-so400m",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端中英细粒度长文本语义检索",
    },
    "adaface-ir101": {
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "batch": "B",
        "repoPath": "mobile/face/adaface-ir101.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "mk-minchul/AdaFace",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "暗光/模糊/大姿态人脸高质量聚类（recColorOrder=bgr）",
    },
    "wd-vit-tagger-v3-mobile-int8": {
        "platform": "mobile",
        "slotId": "scene",
        "architectureFamily": "multilabel_tagger_onnx",
        "batch": "B",
        "repoPath": "mobile/scene/wd-vit-tagger-v3-mobile-int8.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "SmilingWolf/wd-vit-tagger-v3",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "手机端离线二次元/插画多标签打标",
    },
    "paraformer-zh-vad": {
        "platform": "pc",
        "slotId": "asr",
        "architectureFamily": "paraformer_vad_onnx",
        "batch": "B",
        "repoPath": "pc/asr/paraformer-zh-vad.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "csukuangfj/sherpa-onnx-paraformer-zh-2024-03-09",
        "license": "Apache-2.0 / ModelScope",
        "commercialUse": True,
        "recommendedFor": "PC 端超快纯中文视频字幕转写",
    },
    "firered-asr2-ctc-vad": {
        "platform": "pc",
        "slotId": "asr",
        "architectureFamily": "firered_ctc_vad_onnx",
        "batch": "B",
        "repoPath": "pc/asr/firered-asr2-ctc-vad.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "csukuangfj2/sherpa-onnx-fire-red-asr2-ctc-zh_en-int8-2026-02-25",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端高准确度中英混说视频语音转写",
    },
    # ── Batch C: New PC architecture families ──
    "ram-plus-swin-large": {
        "platform": "pc",
        "slotId": "scene",
        "architectureFamily": "ram_tagger_onnx",
        "batch": "C",
        "repoPath": "pc/scene/ram-plus-swin-large.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "xinyu1205/recognize-anything-plus-model",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端 4,585 类写实照片中英双语打标",
    },
    "whisper-large-v3-turbo-vad": {
        "platform": "pc",
        "slotId": "asr",
        "architectureFamily": "whisper_vad_onnx",
        "batch": "C",
        "repoPath": "pc/asr/whisper-large-v3-turbo-vad.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "csukuangfj/sherpa-onnx-whisper-turbo",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "PC 端 99 语言通用视频转写（Whisper Large-v3-Turbo）",
    },
    "metaclip2-worldwide-huge-378": {
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "C",
        "repoPath": "pc/semantic/metaclip2-worldwide-huge-378.zip",
        "companionTextId": "metaclip2-worldwide-huge-378-text",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "onnx-community/metaclip-2-worldwide-huge-378-ONNX",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC 端旗舰多语言低过滤检索（含无损剪枝 XLM-V 手机伴侣）",
    },
    # ── Standalone Android Text Companion Packages ──
    "cn-clip-vit-l14-336-text": {
        "platform": "companion_text",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "A",
        "repoPath": "companion_text/cn-clip-vit-l14-336-text.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "OFA-Sys/chinese-clip-vit-large-patch14-336px",
        "license": "MIT",
        "commercialUse": True,
        "recommendedFor": "PC Chinese-CLIP ViT-L/14-336 对应的手机端 WordPiece 文本伴侣包",
    },
    "siglip2-so400m-384-text": {
        "platform": "companion_text",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "companion_text/siglip2-so400m-384-text.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "google/siglip2-so400m-patch14-384",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC SigLIP 2 SO400M-384 对应的手机端剪枝 Gemma 文本伴侣包",
    },
    "fg-clip2-so400m-text": {
        "platform": "companion_text",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "B",
        "repoPath": "companion_text/fg-clip2-so400m-text.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "qihoo360/fg-clip2-so400m",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC FG-CLIP 2 SO400M 对应的手机端剪枝 Gemma 文本伴侣包",
    },
    "metaclip2-worldwide-huge-378-text": {
        "platform": "companion_text",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "batch": "C",
        "repoPath": "companion_text/metaclip2-worldwide-huge-378-text.zip",
        "minAppVersion": "1.1.0",
        "upstreamRepo": "onnx-community/metaclip-2-worldwide-huge-378-ONNX",
        "license": "Apache-2.0",
        "commercialUse": True,
        "recommendedFor": "PC MetaCLIP 2 Worldwide Huge-378 对应的手机端无损剪枝 XLM-V 文本伴侣包",
    },
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _make_download_urls(hf_repo: str, repo_path: str) -> dict[str, str]:
    encoded_path = "/".join(urllib.parse.quote(seg) for seg in repo_path.split("/"))
    return {
        "hf": f"https://huggingface.co/{hf_repo}/resolve/main/{encoded_path}?download=true",
        "hfMirror": f"{HF_MIRROR_ENDPOINT}/{hf_repo}/resolve/main/{encoded_path}?download=true",
    }


def _read_manifest_from_zip(zip_path: Path) -> dict[str, Any]:
    with zipfile.ZipFile(zip_path, "r") as zf:
        raw = zf.read("manifest.json")
    return json.loads(raw.decode("utf-8"))


def render_model_card(hf_repo: str, catalog: dict[str, Any]) -> str:
    models = catalog.get("models", [])
    groups = [
        (
            "mobile",
            "## 1. Android 手机端模型包 / Mobile Packs (`mobile/`)",
            "保持 `.zip` 不解压，在 Full 版手机 **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** 导入（跨端模型 `mobile/{face,scene,ocr}/` 也可直接放入电脑伴侣 `dist/model_packages/`）。",
        ),
        (
            "pc",
            "## 2. 电脑伴侣模型包 / PC Companion Packs (`pc/`)",
            "保持 `.zip` 不解压，放入电脑伴侣目录 `dist/model_packages/`，然后打开网页控制台 **离线 AI 模型 → 保存并热重载模型**（**无需安装 PyTorch**）。",
        ),
        (
            "companion_text",
            "## 3. 手机端文本伴侣包 / Text Companion Packs (`companion_text/`)",
            "配合电脑端扩展语义模型使用；保持 `.zip` 不解压，经 Full 版手机 **设置 → 更多功能 → AI 插件管理 → 本地导入模型包 (.zip)** 导入。经典高阶 `xlm-roberta-large-vit-h-14_text_package.zip` 位于 [GitHub Release v0.5.0](https://github.com/r-y-ren/Local-Album/releases/download/v0.5.0/xlm-roberta-large-vit-h-14_text_package.zip)。",
        ),
    ]

    lines = [
        "---",
        "license: other",
        "tags:",
        "- localalbum",
        "- onnx",
        "- offline-ai",
        "- photo-library",
        "---",
        "",
        f"# LocalAlbum 离线模型下载中心 / Offline Model Hub (`{hf_repo}`)",
        "",
        "LocalAlbum Android（`full` 版）与电脑伴侣（`pc_scanner`）的预打包离线 AI 模型仓库。",
        "Pre-packaged offline AI model bundles for **LocalAlbum** Android (`full` edition) and PC Companion (`pc_scanner`).",
        "",
        f"- **GitHub 仓库 / Repository**: [r-y-ren/Local-Album](https://github.com/r-y-ren/Local-Album) · [v0.5.0 Release](https://github.com/r-y-ren/Local-Album/releases/tag/v0.5.0)",
        "- **使用指南 / Guides**: [手机端与模型指南](https://github.com/r-y-ren/Local-Album/blob/main/docs/ANDROID_GUIDE.md) · [Android Guide (EN)](https://github.com/r-y-ren/Local-Album/blob/main/docs/ANDROID_GUIDE.en.md) · [电脑伴侣指南](https://github.com/r-y-ren/Local-Album/blob/main/docs/PC_COMPANION_GUIDE.md) · [PC Companion Guide (EN)](https://github.com/r-y-ren/Local-Album/blob/main/docs/PC_COMPANION_GUIDE.en.md)",
        f"- **国内镜像 / China Mirror**: [{HF_MIRROR_ENDPOINT}/{hf_repo}]({HF_MIRROR_ENDPOINT}/{hf_repo}) · [`catalog.json`]({HF_MIRROR_ENDPOINT}/{hf_repo}/raw/main/catalog.json)",
        "",
        "> **隐私与离线说明 / Privacy & Offline Guarantee**: 手机端 App 永不联网直下模型。请用浏览器点击下方直链或运行 `scripts/model_hub.py` 在外部下载 `.zip`（**保持不解压**），再通过 **SAF 本地文件选择器**导入。",
        "",
        "## 快速目录与存放指引 / Quick Directory Guide",
        "",
        "| 目录 / Folder | 适用端 / Target | 直达链接 / Links | 存放或导入位置 / Where to use |",
        "| --- | --- | --- | --- |",
        f"| `mobile/` | Android Full（可跨端至 PC `face`/`scene`/`ocr`） | [HF](https://huggingface.co/{hf_repo}/tree/main/mobile) · [Mirror]({HF_MIRROR_ENDPOINT}/{hf_repo}/tree/main/mobile) | **AI 插件管理 → 本地导入模型包 (.zip)** |",
        f"| `pc/` | PC Companion (`pc_scanner`) | [HF](https://huggingface.co/{hf_repo}/tree/main/pc) · [Mirror]({HF_MIRROR_ENDPOINT}/{hf_repo}/tree/main/pc) | 放入 `dist/model_packages/` → **保存并热重载模型** |",
        f"| `companion_text/` | Android Full（配对 PC 语义模型） | [HF](https://huggingface.co/{hf_repo}/tree/main/companion_text) · [Mirror]({HF_MIRROR_ENDPOINT}/{hf_repo}/tree/main/companion_text) | **AI 插件管理 → 本地导入模型包 (.zip)** |",
        "",
        "## 命令行下载与国内镜像 / CLI Download (China Mirror)",
        "",
        "Every entry in `catalog.json` provides both official Hugging Face and `hf-mirror.com` URLs with SHA-256 verification:",
        "",
        "```bash",
        "python3 scripts/model_hub.py list --hf-mirror",
        "python3 scripts/model_hub.py download <model_id> --out-dir dist/model_packages --hf-mirror",
        "```",
        "",
    ]

    grouped: dict[str, list[dict[str, Any]]] = {key: [] for key, _, _ in groups}
    extras: list[dict[str, Any]] = []
    for item in models:
        plat = str(item.get("platform", ""))
        if plat in grouped:
            grouped[plat].append(item)
        else:
            extras.append(item)

    def _append_table(items: list[dict[str, Any]]) -> None:
        lines.extend(
            [
                "| ID | Slot | Arch | Batch | Size (MB) | Download | Upstream License | Notes |",
                "| --- | --- | --- | --- | ---: | --- | --- | --- |",
            ]
        )
        for item in items:
            size_mb = item.get("sizeBytes", 0) / (1024 * 1024)
            size_str = f"{size_mb:.1f}" if size_mb > 0 else "TBD"
            urls = item.get("urls") or _make_download_urls(hf_repo, str(item.get("repoPath", "")))
            dl_cell = f"[HF]({urls['hf']}) · [Mirror]({urls['hfMirror']})"
            lines.append(
                f"| `{item['id']}` | `{item['slotId']}` | `{item['architectureFamily']}` "
                f"| {item['batch']} | {size_str} | {dl_cell} | {item['license']} | {item.get('recommendedFor', '')} |"
            )
        lines.append("")

    for key, heading, desc in groups:
        items = grouped[key]
        if not items:
            continue
        lines.append(heading)
        lines.append("")
        lines.append(desc)
        lines.append("")
        _append_table(items)

    if extras:
        lines.append("## 其他模型包 / Other Packages")
        lines.append("")
        _append_table(extras)

    lines.extend(
        [
            "## Licensing Notice / 许可说明",
            "",
            "This repository redistributes or indexes converted weights strictly under each upstream project's license.",
            "In particular, InsightFace pretrained weights (`buffalo_*`, `antelopev2`) are **non-commercial research only**;",
            "for commercial-friendly face recognition use `auraface-v1` (Apache-2.0) or `adaface-ir101` (MIT).",
            "",
        ]
    )
    return "\n".join(lines)


def build_catalog(
    *,
    dist_dir: Path,
    out_dir: Path,
    hf_repo: str = DEFAULT_HF_REPO,
    include_unbuilt: bool = True,
    copy_files: bool = True,
) -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    discovered: dict[str, Path] = {}
    if dist_dir.is_dir():
        for zp in sorted(dist_dir.rglob("*.zip")):
            if not zp.is_file():
                continue
            discovered[zp.stem] = zp

    models_out: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for mid, meta in CATALOG_ENTRIES.items():
        entry = dict(meta)
        entry["id"] = mid
        entry["urls"] = _make_download_urls(hf_repo, meta["repoPath"])
        zp = discovered.get(mid)
        if zp is not None:
            manifest = _read_manifest_from_zip(zp)
            entry["available"] = True
            entry["sizeBytes"] = zp.stat().st_size
            entry["sha256"] = sha256_file(zp)
            entry["modelVersion"] = int(manifest.get("modelVersion", 1))
            entry["providerId"] = str(manifest.get("providerId", ""))
            entry["displayName"] = str(manifest.get("displayName", mid))
            # Stage into exact hub folder layout unless --no-copy
            if copy_files:
                dest = out_dir / meta["repoPath"]
                dest.parent.mkdir(parents=True, exist_ok=True)
                if dest.resolve() != zp.resolve():
                    import shutil

                    shutil.copy2(zp, dest)
            models_out.append(entry)
            seen_ids.add(mid)
        elif include_unbuilt:
            entry["available"] = False
            entry["sizeBytes"] = 0
            entry["sha256"] = ""
            models_out.append(entry)
            seen_ids.add(mid)

    # Also include any extra .zip in dist_dir not pre-listed in CATALOG_ENTRIES
    for stem, zp in sorted(discovered.items()):
        if stem in seen_ids:
            continue
        try:
            manifest = _read_manifest_from_zip(zp)
        except Exception:
            continue
        slot = str(manifest.get("slotId") or "other")
        mode = str(manifest.get("mode") or "")
        platform = "companion_text" if mode == "text_only_companion" else ("pc" if slot == "asr" else "mobile")
        repo_path = f"companion_text/{zp.name}" if platform == "companion_text" else f"{platform}/{slot}/{zp.name}"
        models_out.append(
            {
                "id": stem,
                "platform": platform,
                "slotId": slot,
                "architectureFamily": str(manifest.get("architectureFamily") or ""),
                "batch": "custom",
                "repoPath": repo_path,
                "minAppVersion": "1.0.0",
                "upstreamRepo": "",
                "license": "see-upstream",
                "commercialUse": False,
                "recommendedFor": str(manifest.get("description") or manifest.get("displayName") or ""),
                "available": True,
                "sizeBytes": zp.stat().st_size,
                "sha256": sha256_file(zp),
                "modelVersion": int(manifest.get("modelVersion", 1)),
                "providerId": str(manifest.get("providerId", "")),
                "displayName": str(manifest.get("displayName", stem)),
                "urls": _make_download_urls(hf_repo, repo_path),
            }
        )

    catalog: dict[str, Any] = {
        "schemaVersion": 1,
        "hfRepo": hf_repo,
        "endpoints": {
            "hf": "https://huggingface.co",
            "hfMirror": HF_MIRROR_ENDPOINT,
        },
        "models": models_out,
    }
    (out_dir / "catalog.json").write_text(
        json.dumps(catalog, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )
    (out_dir / "README.md").write_text(render_model_card(hf_repo, catalog), encoding="utf-8")
    return catalog


def load_catalog(
    catalog_ref: str | None,
    *,
    hf_repo: str = DEFAULT_HF_REPO,
    use_mirror: bool = False,
) -> dict[str, Any]:
    if catalog_ref:
        if catalog_ref.startswith("http://") or catalog_ref.startswith("https://"):
            with urllib.request.urlopen(catalog_ref, timeout=30) as resp:
                return json.loads(resp.read().decode("utf-8"))
        return json.loads(Path(catalog_ref).read_text(encoding="utf-8"))
    base = HF_MIRROR_ENDPOINT if use_mirror else DEFAULT_HF_ENDPOINT
    url = f"{base}/{hf_repo}/resolve/main/catalog.json"
    with urllib.request.urlopen(url, timeout=30) as resp:
        return json.loads(resp.read().decode("utf-8"))


def download_model_from_catalog(
    entry: dict[str, Any],
    *,
    out_dir: Path,
    use_mirror: bool = False,
    skip_sha256: bool = False,
    hf_endpoint: str | None = None,
) -> Path:
    urls = entry.get("urls") or {}
    if hf_endpoint:
        repo_path = str(entry["repoPath"])
        base = hf_endpoint.rstrip("/")
        hf_repo = str(entry.get("hfRepo") or DEFAULT_HF_REPO)
        url = f"{base}/{hf_repo}/resolve/main/{repo_path}?download=true"
    else:
        url = str(urls.get("hfMirror" if use_mirror else "hf") or "")
    if not url:
        raise RuntimeError(f"No download URL configured for model {entry.get('id')!r}")

    out_dir.mkdir(parents=True, exist_ok=True)
    filename = Path(str(entry["repoPath"])).name
    dest = out_dir / filename
    expected_sha = str(entry.get("sha256") or "").strip().lower()
    if dest.is_file() and expected_sha and not skip_sha256:
        if sha256_file(dest).lower() == expected_sha:
            return dest

    fd, tmp_name = tempfile.mkstemp(dir=out_dir, prefix=f".tmp_{dest.stem}_", suffix=".zip")
    tmp_path = Path(tmp_name)
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "LocalAlbum-ModelHub/1.0"})
        h = hashlib.sha256()
        with os.fdopen(fd, "wb") as dst, urllib.request.urlopen(req, timeout=180) as resp:
            while True:
                chunk = resp.read(1024 * 1024)
                if not chunk:
                    break
                dst.write(chunk)
                h.update(chunk)
        actual_sha = h.hexdigest().lower()
        if expected_sha and not skip_sha256 and actual_sha != expected_sha:
            raise ValueError(
                f"SHA-256 mismatch for {entry.get('id')}: expected {expected_sha}, got {actual_sha}"
            )
        os.replace(tmp_path, dest)
        return dest
    finally:
        tmp_path.unlink(missing_ok=True)


def _cmd_build_catalog(args: argparse.Namespace) -> int:
    cat = build_catalog(
        dist_dir=Path(args.dist_dir),
        out_dir=Path(args.out_dir),
        hf_repo=args.hf_repo,
        include_unbuilt=not args.available_only,
        copy_files=not args.no_copy,
    )
    avail = sum(1 for m in cat["models"] if m.get("available"))
    print(f"[OK] Built catalog.json & README.md in {args.out_dir} ({avail}/{len(cat['models'])} available)")
    return 0


def _cmd_list(args: argparse.Namespace) -> int:
    if args.catalog:
        cat = load_catalog(args.catalog, hf_repo=args.hf_repo, use_mirror=args.hf_mirror)
    else:
        cat = {"models": [{"id": k, **v} for k, v in CATALOG_ENTRIES.items()]}
    rows = cat.get("models", [])
    if args.platform:
        rows = [r for r in rows if r.get("platform") == args.platform]
    if args.slot:
        rows = [r for r in rows if r.get("slotId") == args.slot]
    for r in rows:
        print(
            f"{r['id']:<34} {r['platform']:<10} {r['slotId']:<9} "
            f"batch={r.get('batch', '?'):<7} {r.get('license', '')}"
        )
    return 0


def _cmd_download(args: argparse.Namespace) -> int:
    cat = load_catalog(args.catalog, hf_repo=args.hf_repo, use_mirror=args.hf_mirror)
    by_id = {m["id"]: m for m in cat.get("models", [])}
    out_dir = Path(args.out_dir)
    for mid in args.model_ids:
        entry = by_id.get(mid)
        if entry is None:
            raise SystemExit(f"Unknown model id: {mid!r}")
        entry = dict(entry)
        entry.setdefault("hfRepo", cat.get("hfRepo", args.hf_repo))
        dest = download_model_from_catalog(
            entry,
            out_dir=out_dir,
            use_mirror=args.hf_mirror,
            skip_sha256=args.skip_sha256,
            hf_endpoint=args.hf_endpoint,
        )
        print(f"[OK] {mid} -> {dest}")
    return 0


def _cmd_publish(args: argparse.Namespace) -> int:
    hub_dir = Path(args.hub_dir)
    if not hub_dir.is_dir():
        raise SystemExit(f"Hub staging dir does not exist: {hub_dir}")
    files = sorted(str(p.relative_to(hub_dir)) for p in hub_dir.rglob("*") if p.is_file())
    if args.dry_run:
        print(json.dumps({"hfRepo": args.hf_repo, "hubDir": str(hub_dir), "files": files, "dryRun": True}, indent=2))
        return 0
    from huggingface_hub import HfApi  # type: ignore

    api = HfApi()
    api.create_repo(repo_id=args.hf_repo, repo_type="model", exist_ok=True, private=args.private)
    api.upload_folder(
        folder_path=str(hub_dir),
        repo_id=args.hf_repo,
        repo_type="model",
        commit_message=args.commit_message,
    )
    print(f"[OK] Published {len(files)} files to https://huggingface.co/{args.hf_repo}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Manage LocalAlbum Hugging Face Model Hub catalog & downloads")
    p.add_argument("--hf-repo", default=DEFAULT_HF_REPO, help=f"HF model repo (default: {DEFAULT_HF_REPO})")
    sub = p.add_subparsers(dest="cmd", required=True)

    bc = sub.add_parser("build-catalog", help="Build catalog.json, README.md, and staged hub tree")
    bc.add_argument("--dist-dir", default="dist/model_packages")
    bc.add_argument("--out-dir", default="dist/hf_hub_staging")
    bc.add_argument("--available-only", action="store_true")
    bc.add_argument("--no-copy", action="store_true", help="Write catalog.json & README.md without copying zip files")
    bc.set_defaults(func=_cmd_build_catalog)

    ls = sub.add_parser("list", help="List available models in catalog")
    ls.add_argument("--catalog", default=None)
    ls.add_argument("--platform", choices=["mobile", "pc", "companion_text"], default=None)
    ls.add_argument("--slot", choices=["semantic", "scene", "face", "ocr", "asr"], default=None)
    ls.add_argument("--hf-mirror", action="store_true")
    ls.set_defaults(func=_cmd_list)

    dl = sub.add_parser("download", help="Download model zip(s) from Hub with SHA-256 verification")
    dl.add_argument("model_ids", nargs="+")
    dl.add_argument("--out-dir", default="dist/model_packages")
    dl.add_argument("--catalog", default=None)
    dl.add_argument("--hf-mirror", action="store_true", help="Use https://hf-mirror.com")
    dl.add_argument("--hf-endpoint", default=None, help="Custom HF endpoint URL")
    dl.add_argument("--skip-sha256", action="store_true")
    dl.set_defaults(func=_cmd_download)

    pub = sub.add_parser("publish", help="Upload staged hub directory to Hugging Face")
    pub.add_argument("--hub-dir", required=True)
    pub.add_argument("--private", action="store_true")
    pub.add_argument("--commit-message", default="Update LocalAlbum offline model catalog")
    pub.add_argument("--dry-run", action="store_true")
    pub.set_defaults(func=_cmd_publish)
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
