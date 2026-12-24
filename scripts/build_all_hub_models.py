#!/usr/bin/env python3
"""Resumable Wave 1/2/3 offline model builder & real-ORT verifier for `renyxin/LocalAlbum-Models`.

Runs on `win-wsl` (with `HF_ENDPOINT=https://hf-mirror.com`).
Usage:
  python3 scripts/build_all_hub_models.py --wave 1 --out-dir ~/localalbum_hub_dist
  python3 scripts/build_all_hub_models.py --only antelopev2-mobile --out-dir ~/localalbum_hub_dist
"""

from __future__ import annotations

import argparse
import io
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import urllib.request
import zipfile

import numpy as np
import onnx
from PIL import Image

REPO_ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(REPO_ROOT / "scripts"))
sys.path.insert(0, str(REPO_ROOT / "pc_scanner" / "src"))

import export_pc_model_suite as eps  # noqa: E402
import package_model_zip as pmz  # noqa: E402

ALLOWED_DOMAINS = {"", "ai.onnx", "ai.onnx.ml"}


def hf_dl(repo_id: str, filename: str, *, local_dir: Path | None = None) -> Path:
    from huggingface_hub import hf_hub_download

    endpoint = os.environ.get("HF_ENDPOINT") or "https://hf-mirror.com"
    kwargs: dict = {"repo_id": repo_id, "filename": filename, "endpoint": endpoint}
    if local_dir is not None:
        kwargs["local_dir"] = str(local_dir)
    return Path(hf_hub_download(**kwargs))


def _iter_graph_nodes(graph):
    for node in graph.node:
        yield node
        for attr in node.attribute:
            if attr.g.node:
                yield from _iter_graph_nodes(attr.g)
            for sub_g in attr.graphs:
                yield from _iter_graph_nodes(sub_g)


def normalize_onnx_model_in_memory(model, *, src_label: str = "model.onnx", max_ir: int = 10) -> dict:
    """Verify standard domains, strip unused forbidden opset imports, and clamp IR<=10 in-memory."""
    for n in _iter_graph_nodes(model.graph):
        if (n.domain or "") not in ALLOWED_DOMAINS:
            raise RuntimeError(f"Forbidden node domain {n.domain!r} (op={n.op_type}) in {src_label}")
    for func in model.functions:
        if (func.domain or "") not in ALLOWED_DOMAINS:
            raise RuntimeError(f"Forbidden FunctionProto domain {func.domain!r} in {src_label}")
        for n in func.node:
            if (n.domain or "") not in ALLOWED_DOMAINS:
                raise RuntimeError(f"Forbidden FunctionProto node domain {n.domain!r} (op={n.op_type}) in {src_label}")
        kept_fops = [op for op in func.opset_import if (op.domain or "") in ALLOWED_DOMAINS]
        if len(kept_fops) != len(func.opset_import):
            dropped = [op.domain for op in func.opset_import if (op.domain or "") not in ALLOWED_DOMAINS]
            print(f"  [NORM] Stripped unused FunctionProto opset_import {dropped} from {src_label}")
            del func.opset_import[:]
            func.opset_import.extend(kept_fops)
    kept_ops = [op for op in model.opset_import if (op.domain or "") in ALLOWED_DOMAINS]
    if len(kept_ops) != len(model.opset_import):
        dropped = [op.domain for op in model.opset_import if (op.domain or "") not in ALLOWED_DOMAINS]
        print(f"  [NORM] Stripped unused opset_import {dropped} from {src_label}")
        if not kept_ops:
            raise RuntimeError(f"No allowed opset_import remains in {src_label} after dropping {dropped}")
        del model.opset_import[:]
        model.opset_import.extend(kept_ops)
    if model.ir_version > max_ir:
        model.ir_version = max_ir
    return {"ir": int(model.ir_version)}


def materialize_onnx_with_data(src: Path, dst_dir: Path) -> Path:
    """Copy/hardlink an ONNX file and its external `.data`/`_data` siblings to real non-symlink files.

    `onnx>=1.17` rejects external data stored behind HuggingFace cache symlinks.
    """
    dst_dir.mkdir(parents=True, exist_ok=True)

    def _link_or_copy(s: Path, d: Path) -> None:
        real = s.resolve(strict=True)
        if d.exists() or d.is_symlink():
            d.unlink()
        try:
            os.link(real, d)
        except OSError:
            shutil.copyfile(real, d)

    dst_onnx = dst_dir / src.name
    _link_or_copy(src, dst_onnx)
    for suffix in (".data", "_data"):
        cand = src.parent / f"{src.name}{suffix}"
        if cand.exists() or cand.is_symlink():
            _link_or_copy(cand, dst_dir / cand.name)
    return dst_onnx


def normalize_onnx_single_file(src: Path, dst: Path, *, max_ir: int = 10) -> dict:
    """Load ONNX (resolving external `.onnx.data`), verify standard domains, clamp IR<=10, save single file."""
    dst.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as mat_td:
        mat_src = materialize_onnx_with_data(src, Path(mat_td))
        model = onnx.load(str(mat_src), load_external_data=True)
    info = normalize_onnx_model_in_memory(model, src_label=src.name, max_ir=max_ir)
    onnx.save_model(model, str(dst), save_as_external_data=False)
    size_mb = dst.stat().st_size / (1024 * 1024)
    return {**info, "sizeMb": round(size_mb, 2)}


def write_zip_atomic(out_zip: Path, manifest: dict, members: dict[str, Path | bytes], *, compresslevel: int = 1) -> None:
    out_zip.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = out_zip.with_suffix(".zip.tmp")
    try:
        with zipfile.ZipFile(tmp_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=compresslevel) as zf:
            zf.writestr("manifest.json", json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
            for arcname, payload in sorted(members.items()):
                if isinstance(payload, (bytes, bytearray)):
                    zf.writestr(arcname, payload)
                else:
                    zf.write(payload, arcname=arcname)
        os.replace(tmp_path, out_zip)
    finally:
        tmp_path.unlink(missing_ok=True)


def extract_ppocr_dict_from_yml(yml_path: Path, fallback_dict: Path) -> bytes:
    """Extract exact line-delimited OCR character dictionary from PaddleOCR `inference.yml`."""
    try:
        import yaml  # type: ignore

        data = yaml.safe_load(yml_path.read_text(encoding="utf-8"))
        chars = None
        if isinstance(data, dict):
            pp = data.get("PostProcess") or {}
            if isinstance(pp, dict):
                chars = pp.get("character_dict")
        if isinstance(chars, list) and len(chars) > 100:
            lines = [str(c) for c in chars]
            return ("\n".join(lines) + "\n").encode("utf-8")
    except Exception as exc:
        print(f"  [WARN] Could not parse character_dict from {yml_path}: {exc}")
    return fallback_dict.read_bytes()


def verify_android_zip_ort(zip_path: Path) -> dict:
    report = pmz.validate_zip(zip_path, verify_ort=True)
    return {"ortVerified": report.ort_verified, "outputs": report.ort_outputs, "assets": report.assets}


def verify_pc_backend_ort(zip_path: Path, expected_slot: str, expected_arch: str) -> dict:
    import onnxruntime as ort
    from localalbum_scanner.onnx_backends import (
        ClipOnnxSemanticBackend,
        FireRedAsrCtcVadOnnxAsrBackend,
        ParaformerVadOnnxAsrBackend,
        RamTaggerOnnxSceneBackend,
        WhisperVadOnnxAsrBackend,
        discover_model_packages,
    )

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        link = tmp / zip_path.name
        link.symlink_to(zip_path.resolve())
        selected, skipped = discover_model_packages(tmp)
        if expected_slot not in selected:
            raise RuntimeError(f"PC discovery skipped {zip_path.name}: {skipped}")
        pkg = selected[expected_slot]
        if pkg.architecture_family != expected_arch:
            raise RuntimeError(f"Expected arch {expected_arch}, got {pkg.architecture_family}")
        providers = ["CPUExecutionProvider"]
        img_p = tmp / "dummy.png"
        Image.new("RGB", (256, 256), (120, 150, 180)).save(img_p)
        if expected_arch == "ram_tagger_onnx":
            be = RamTaggerOnnxSceneBackend(pkg, ort, providers)
            res = be.classify_scenes([img_p])[0]
            return {"tagCount": len(be.tags), "zhCount": len(be.translations), "domain": res.media_domain, "top": res.scene_type}
        if expected_arch == "paraformer_vad_onnx":
            be = ParaformerVadOnnxAsrBackend(pkg, ort, providers)
            wav = np.zeros(16000, dtype=np.float32)
            _ = be._transcribe_chunk(wav)
            return {"vadMode": be._vad_mode, "vocab": len(be.tokens), "lfr": [be.lfr_m, be.lfr_n]}
        if expected_arch == "firered_ctc_vad_onnx":
            be = FireRedAsrCtcVadOnnxAsrBackend(pkg, ort, providers)
            wav = np.zeros(16000, dtype=np.float32)
            _ = be._transcribe_chunk(wav)
            return {"vadMode": be._vad_mode, "vocab": len(be.tokens), "lfr": [be.lfr_m, be.lfr_n]}
        if expected_arch == "whisper_vad_onnx":
            be = WhisperVadOnnxAsrBackend(pkg, ort, providers)
            wav = np.zeros(16000, dtype=np.float32)
            _ = be._transcribe_chunk(wav)
            return {"vadMode": be._vad_mode, "numMels": be.num_mels, "nLayers": be.n_text_layer, "tokens": len(be._token_bytes)}
        if expected_arch == "clip_dual_encoder_onnx":
            be = ClipOnnxSemanticBackend(pkg, ort, providers)
            res = be.embed_images([img_p])[0]
            return {"dim": len(res.vector), "spaceId": res.space_id}
        raise RuntimeError(f"Unsupported PC verification arch: {expected_arch}")


def inspect_scrfd_contract(det_path: Path, rec_path: Path, *, rec_color_order: str | None = None) -> dict:
    det_m = onnx.load(str(det_path), load_external_data=False)
    rec_m = onnx.load(str(rec_path), load_external_data=False)
    det_dims = [d.dim_value for d in det_m.graph.input[0].type.tensor_type.shape.dim]
    rec_dims = [d.dim_value for d in rec_m.graph.input[0].type.tensor_type.shape.dim]
    rec_out_dims = [d.dim_value for d in rec_m.graph.output[0].type.tensor_type.shape.dim]
    det_sz = int(det_dims[2]) if len(det_dims) == 4 and det_dims[2] > 0 else 640
    rec_sz = int(rec_dims[2]) if len(rec_dims) == 4 and rec_dims[2] > 0 else 112
    emb_dim = int(rec_out_dims[-1]) if rec_out_dims and rec_out_dims[-1] > 0 else 512
    contract: dict = {
        "detInputSize": det_sz,
        "recInputSize": rec_sz,
        "embeddingDim": emb_dim,
        "supportsFivePointLandmarks": True,
        "scrfdStrides": [8, 16, 32],
        "scrfdNumAnchors": 2,
    }
    if rec_color_order:
        contract["recColorOrder"] = rec_color_order
    return contract


def _build_face_pack(
    *,
    out_zip: Path,
    model_id: str,
    provider_id: str,
    display_name: str,
    description: str,
    det_src: Path,
    rec_src: Path,
    rec_color_order: str | None = None,
) -> dict:
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        det_dst = tmp / "det.onnx"
        rec_dst = tmp / "rec.onnx"
        normalize_onnx_single_file(det_src, det_dst)
        normalize_onnx_single_file(rec_src, rec_dst)
        contract = inspect_scrfd_contract(det_dst, rec_dst, rec_color_order=rec_color_order)
        manifest = {
            "schemaVersion": 1,
            "slotId": "face",
            "architectureFamily": "scrfd_arcface_onnx",
            "providerId": provider_id,
            "modelId": model_id,
            "displayName": display_name,
            "modelVersion": 1,
            "runtime": "onnx",
            "description": description,
            "files": {"detectorModel": "det.onnx", "recognizerModel": "rec.onnx"},
            "contract": contract,
        }
        write_zip_atomic(out_zip, manifest, {"det.onnx": det_dst, "rec.onnx": rec_dst})
    return verify_android_zip_ort(out_zip)


def _patch_dynamic_scrfd_det(src: Path, dst: Path, det_size: int = 640) -> None:
    """Fix dynamic H/W input dims in InsightFace SCRFD models to static [1,3,det_size,det_size] if needed."""
    m = onnx.load(str(src), load_external_data=True)
    inp = m.graph.input[0]
    dims = inp.type.tensor_type.shape.dim
    if len(dims) == 4:
        if dims[0].dim_value == 0:
            dims[0].ClearField("dim_param")
            dims[0].dim_value = 1
        if dims[1].dim_value == 0:
            dims[1].ClearField("dim_param")
            dims[1].dim_value = 3
        if dims[2].dim_value == 0:
            dims[2].ClearField("dim_param")
            dims[2].dim_value = det_size
        if dims[3].dim_value == 0:
            dims[3].ClearField("dim_param")
            dims[3].dim_value = det_size
    if m.ir_version > 10:
        m.ir_version = 10
    onnx.save_model(m, str(dst), save_as_external_data=False)


# ── Wave 1 Builders ──

def w1_antelopev2_mobile(out_dir: Path) -> dict:
    det = hf_dl("immich-app/antelopev2", "detection/model.onnx")
    rec = hf_dl("immich-app/antelopev2", "recognition/model.onnx")
    with tempfile.TemporaryDirectory() as td:
        det_fixed = Path(td) / "det_fixed.onnx"
        _patch_dynamic_scrfd_det(det, det_fixed, 640)
        return _build_face_pack(
            out_zip=out_dir / "antelopev2-mobile.zip",
            model_id="antelopev2-mobile",
            provider_id="imported:face:antelopev2_mobile",
            display_name="InsightFace AntelopeV2 (SCRFD-10G + Glint360K-R100)",
            description="High-accuracy 512-d face detection & recognition (non-commercial research only)",
            det_src=det_fixed,
            rec_src=rec,
        )


def w1_buffalo_s(out_dir: Path) -> dict:
    det = hf_dl("immich-app/buffalo_s", "detection/model.onnx")
    rec = hf_dl("immich-app/buffalo_s", "recognition/model.onnx")
    with tempfile.TemporaryDirectory() as td:
        det_fixed = Path(td) / "det_fixed.onnx"
        _patch_dynamic_scrfd_det(det, det_fixed, 640)
        return _build_face_pack(
            out_zip=out_dir / "insightface-buffalo-s.zip",
            model_id="insightface-buffalo-s",
            provider_id="imported:face:insightface_buffalo_s",
            display_name="InsightFace Buffalo-S (SCRFD-500M + MobileFaceNet)",
            description="Lightweight ~16 MB face detection & recognition (non-commercial research only)",
            det_src=det_fixed,
            rec_src=rec,
        )


def w1_buffalo_m(out_dir: Path) -> dict:
    det = hf_dl("immich-app/buffalo_m", "detection/model.onnx")
    rec = hf_dl("immich-app/buffalo_m", "recognition/model.onnx")
    with tempfile.TemporaryDirectory() as td:
        det_fixed = Path(td) / "det_fixed.onnx"
        _patch_dynamic_scrfd_det(det, det_fixed, 640)
        return _build_face_pack(
            out_zip=out_dir / "insightface-buffalo-m.zip",
            model_id="insightface-buffalo-m",
            provider_id="imported:face:insightface_buffalo_m",
            display_name="InsightFace Buffalo-M (SCRFD-2.5G + ResNet50)",
            description="Balanced ~110 MB face detection & recognition (non-commercial research only)",
            det_src=det_fixed,
            rec_src=rec,
        )


def w1_auraface_v1(out_dir: Path) -> dict:
    det = hf_dl("fal/AuraFace-v1", "scrfd_10g_bnkps.onnx")
    rec = hf_dl("fal/AuraFace-v1", "glintr100.onnx")
    with tempfile.TemporaryDirectory() as td:
        det_fixed = Path(td) / "det_fixed.onnx"
        _patch_dynamic_scrfd_det(det, det_fixed, 640)
        return _build_face_pack(
            out_zip=out_dir / "auraface-v1.zip",
            model_id="auraface-v1",
            provider_id="imported:face:auraface_v1",
            display_name="AuraFace-v1 (Apache-2.0, SCRFD-10G + GlintR100)",
            description="Commercial-friendly Apache-2.0 face recognition model paired with SCRFD-10G",
            det_src=det_fixed,
            rec_src=rec,
        )


def w1_adaface_ir101(out_dir: Path) -> dict:
    det = hf_dl("fal/AuraFace-v1", "scrfd_10g_bnkps.onnx")
    rec = hf_dl("Evn9172/cvlface_adaface_ir101_webface12m_onnx", "adaface_ir101.onnx")
    with tempfile.TemporaryDirectory() as td:
        det_fixed = Path(td) / "det_fixed.onnx"
        _patch_dynamic_scrfd_det(det, det_fixed, 640)
        return _build_face_pack(
            out_zip=out_dir / "adaface-ir101.zip",
            model_id="adaface-ir101",
            provider_id="imported:face:adaface_ir101",
            display_name="AdaFace IR-101 WebFace12M (BGR, Low-light/Blur)",
            description="Quality-adaptive AdaFace IR-101 recognizer (recColorOrder=bgr) paired with SCRFD-10G",
            det_src=det_fixed,
            rec_src=rec,
            rec_color_order="bgr",
        )


def _build_ppocr_pack(
    *,
    out_zip: Path,
    model_id: str,
    provider_id: str,
    display_name: str,
    description: str,
    det_src: Path,
    rec_src: Path,
    rec_yml: Path,
    det_yml: Path | None = None,
) -> dict:
    fallback_dict = REPO_ROOT / "app" / "src" / "full" / "assets" / "ppocrv5_dict.txt"
    dict_bytes = extract_ppocr_dict_from_yml(rec_yml, fallback_dict)
    dict_lines = pmz._parse_ocr_dictionary_lines(dict_bytes)
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        det_dst = tmp / "det.onnx"
        rec_dst = tmp / "rec.onnx"
        normalize_onnx_single_file(det_src, det_dst)
        normalize_onnx_single_file(rec_src, rec_dst)
        files = {
            "detectorModel": "det.onnx",
            "recognizerModel": "rec.onnx",
            "dictionary": "ppocr_dict.txt",
            "recognizerConfig": "rec_inference.yml",
        }
        members: dict[str, Path | bytes] = {
            "det.onnx": det_dst,
            "rec.onnx": rec_dst,
            "ppocr_dict.txt": dict_bytes,
            "rec_inference.yml": rec_yml,
        }
        if det_yml is not None and det_yml.is_file():
            files["detectorConfig"] = "det_inference.yml"
            members["det_inference.yml"] = det_yml
        manifest = {
            "schemaVersion": 1,
            "slotId": "ocr",
            "architectureFamily": "ppocr_db_ctc_onnx",
            "providerId": provider_id,
            "modelId": model_id,
            "displayName": display_name,
            "modelVersion": 1,
            "runtime": "onnx",
            "description": description,
            "files": files,
            "contract": {
                "detMaxSide": 960,
                "detMean": [0.485, 0.456, 0.406],
                "detStd": [0.229, 0.224, 0.225],
                "recInputHeight": 48,
                "recMaxWidth": 1280,
                "blankIndex": 0,
                "dictSize": len(dict_lines),
                "colorOrder": "bgr",
                "detThresh": 0.2,
                "boxThresh": 0.45,
                "unclipRatio": 1.4,
            },
        }
        write_zip_atomic(out_zip, manifest, members)
    return verify_android_zip_ort(out_zip)


def w1_ppocr_v5_server(out_dir: Path) -> dict:
    det = hf_dl("PaddlePaddle/PP-OCRv5_server_det_onnx", "inference.onnx")
    det_yml = hf_dl("PaddlePaddle/PP-OCRv5_server_det_onnx", "inference.yml")
    rec = hf_dl("PaddlePaddle/PP-OCRv5_server_rec_onnx", "inference.onnx")
    rec_yml = hf_dl("PaddlePaddle/PP-OCRv5_server_rec_onnx", "inference.yml")
    return _build_ppocr_pack(
        out_zip=out_dir / "ppocr-v5-server.zip",
        model_id="ppocr-v5-server",
        provider_id="imported:ocr:ppocr_v5_server",
        display_name="PP-OCRv5 Server Det + Server Rec",
        description="High-accuracy PC PP-OCRv5 Server detector + recognizer (~170 MB)",
        det_src=det,
        rec_src=rec,
        rec_yml=rec_yml,
        det_yml=det_yml,
    )


def w1_ppocr_mobile_hybrid(out_dir: Path) -> dict:
    det = REPO_ROOT / "app" / "src" / "full" / "assets" / "models" / "PP-OCRv6_small_det_infer" / "inference.onnx"
    det_yml = REPO_ROOT / "app" / "src" / "full" / "assets" / "models" / "PP-OCRv6_small_det_infer" / "inference.yml"
    if not det.is_file():
        # Extract detector from existing starter ppocr-v6det-v5rec.zip
        starter_zip = out_dir / "ppocr-v6det-v5rec.zip"
        if starter_zip.is_file():
            with tempfile.TemporaryDirectory() as td:
                with zipfile.ZipFile(starter_zip, "r") as zf:
                    m = json.loads(zf.read("manifest.json").decode("utf-8"))
                    det_tmp = Path(td) / "v6_det.onnx"
                    det_tmp.write_bytes(zf.read(m["files"]["detectorModel"]))
                    det_yml_tmp = None
                    if "detectorConfig" in m["files"]:
                        det_yml_tmp = Path(td) / "v6_det.yml"
                        det_yml_tmp.write_bytes(zf.read(m["files"]["detectorConfig"]))
                    rec = hf_dl("PaddlePaddle/PP-OCRv5_server_rec_onnx", "inference.onnx")
                    rec_yml = hf_dl("PaddlePaddle/PP-OCRv5_server_rec_onnx", "inference.yml")
                    return _build_ppocr_pack(
                        out_zip=out_dir / "ppocr-mobile-v6det-v5srvrec.zip",
                        model_id="ppocr-mobile-v6det-v5srvrec",
                        provider_id="imported:ocr:ppocr_mobile_hybrid",
                        display_name="PP-OCR Hybrid (v6 Small Det + v5 Server Rec)",
                        description="Mobile high-accuracy hybrid OCR (PP-OCRv6 Small Det + PP-OCRv5 Server Rec)",
                        det_src=det_tmp,
                        rec_src=rec,
                        rec_yml=rec_yml,
                        det_yml=det_yml_tmp,
                    )
        raise FileNotFoundError("Missing PP-OCRv6_small_det_infer/inference.onnx and starter ppocr-v6det-v5rec.zip")
    rec = hf_dl("PaddlePaddle/PP-OCRv5_server_rec_onnx", "inference.onnx")
    rec_yml = hf_dl("PaddlePaddle/PP-OCRv5_server_rec_onnx", "inference.yml")
    return _build_ppocr_pack(
        out_zip=out_dir / "ppocr-mobile-v6det-v5srvrec.zip",
        model_id="ppocr-mobile-v6det-v5srvrec",
        provider_id="imported:ocr:ppocr_mobile_hybrid",
        display_name="PP-OCR Hybrid (v6 Small Det + v5 Server Rec)",
        description="Mobile high-accuracy hybrid OCR (PP-OCRv6 Small Det + PP-OCRv5 Server Rec)",
        det_src=det,
        rec_src=rec,
        rec_yml=rec_yml,
        det_yml=det_yml if det_yml.is_file() else None,
    )


def _build_wd_tagger_pack(
    *,
    out_zip: Path,
    repo_id: str,
    model_id: str,
    provider_id: str,
    display_name: str,
    description: str,
    quantize_int8: bool = False,
) -> dict:
    model_src = hf_dl(repo_id, "model.onnx")
    tags_src = hf_dl(repo_id, "selected_tags.csv")
    zh_csv = REPO_ROOT / "pc_scanner" / "src" / "localalbum_scanner" / "data" / "wd_tag_translations_zh.csv"
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        model_fp32 = tmp / "model_fp32.onnx"
        normalize_onnx_single_file(model_src, model_fp32)
        if quantize_int8:
            model_dst = tmp / "model_fp16w.onnx"
            eps.convert_onnx_weights_to_fp16_storage(model_fp32, model_dst)
            normalize_onnx_single_file(model_dst, model_dst)
            # Check prediction parity on synthetic input
            import onnxruntime as ort

            s_fp = ort.InferenceSession(str(model_fp32), providers=["CPUExecutionProvider"])
            s_q = ort.InferenceSession(str(model_dst), providers=["CPUExecutionProvider"])
            inp_name = s_fp.get_inputs()[0].name
            rng = np.random.default_rng(42)
            x = rng.uniform(0, 255, size=(1, 448, 448, 3)).astype(np.float32)
            y_fp = s_fp.run(None, {inp_name: x})[0].reshape(-1)
            y_q = s_q.run(None, {inp_name: x})[0].reshape(-1)
            cos = float(np.dot(y_fp, y_q) / (np.linalg.norm(y_fp) * np.linalg.norm(y_q) + 1e-12))
            print(f"  [{model_id}] FP16-weight vs FP32 cosine={cos:.6f}, size={model_dst.stat().st_size / (1024**2):.1f} MiB")
            if cos < 0.999:
                raise RuntimeError(f"[{model_id}] FP16-weight parity {cos:.6f} < 0.999")
            final_model = model_dst
        else:
            final_model = model_fp32

        files = {"model": "model.onnx", "tags": "selected_tags.csv"}
        members: dict[str, Path | bytes] = {"model.onnx": final_model, "selected_tags.csv": tags_src}
        if zh_csv.is_file():
            files["tagTranslations"] = "tag_translations_zh.csv"
            members["tag_translations_zh.csv"] = zh_csv
        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "multilabel_tagger_onnx",
            "providerId": provider_id,
            "modelId": model_id,
            "displayName": display_name,
            "modelVersion": 1,
            "runtime": "onnx",
            "description": description,
            "files": files,
            "contract": {
                "imageSize": 448,
                "colorOrder": "bgr",
                "scale": 1.0,
                "layout": "nhwc",
                "generalThreshold": 0.35,
                "characterThreshold": 0.85,
                "maxTags": 32,
                "includeRating": True,
            },
        }
        write_zip_atomic(out_zip, manifest, members)
    return verify_android_zip_ort(out_zip)


def w1_wd_swinv2(out_dir: Path) -> dict:
    return _build_wd_tagger_pack(
        out_zip=out_dir / "wd-swinv2-tagger-v3.zip",
        repo_id="SmilingWolf/wd-swinv2-tagger-v3",
        model_id="wd-swinv2-tagger-v3",
        provider_id="imported:scene:wd_swinv2_tagger_v3",
        display_name="WD SwinV2 Tagger v3 (448, Danbooru)",
        description="High-quality multi-label Danbooru tagger (SwinV2 backbone)",
    )


def w1_wd_convnext(out_dir: Path) -> dict:
    return _build_wd_tagger_pack(
        out_zip=out_dir / "wd-convnext-tagger-v3.zip",
        repo_id="SmilingWolf/wd-convnext-tagger-v3",
        model_id="wd-convnext-tagger-v3",
        provider_id="imported:scene:wd_convnext_tagger_v3",
        display_name="WD ConvNeXt Tagger v3 (448, Danbooru)",
        description="Fast ConvNeXt multi-label Danbooru tagger",
    )


def w1_wd_vit_mobile_int8(out_dir: Path) -> dict:
    return _build_wd_tagger_pack(
        out_zip=out_dir / "wd-vit-tagger-v3-mobile-int8.zip",
        repo_id="SmilingWolf/wd-vit-tagger-v3",
        model_id="wd-vit-tagger-v3-mobile-int8",
        provider_id="imported:scene:wd_vit_v3_mobile",
        display_name="WD ViT Tagger v3 Mobile (FP16 Weights, 448)",
        description="Lossless FP16-weight compressed (~175 MiB, cosine>=0.999) multi-label anime/illustration tagger for Android offline import (replaces degraded dynamic INT8)",
        quantize_int8=True,
    )


def w1_ram_plus(out_dir: Path) -> dict:
    model_src = hf_dl("imagent/ram-plus-onnx", "ram_plus.onnx")
    tags_src = hf_dl("imagent/ram-plus-onnx", "ram_tag_list.txt")
    th_src = hf_dl("imagent/ram-plus-onnx", "ram_tag_list_threshold.txt")
    tags_en = [ln.strip() for ln in tags_src.read_text(encoding="utf-8").splitlines() if ln.strip()]
    zh_bytes: bytes | None = None
    local_zh = REPO_ROOT / "scripts" / "data" / "ram_tag_list_chinese.txt"
    if local_zh.is_file():
        cand = local_zh.read_bytes()
        cand_lines = [ln.strip() for ln in cand.decode("utf-8").splitlines() if ln.strip()]
        if len(cand_lines) == len(tags_en):
            zh_bytes = cand
            print(f"  [ram-plus] Loaded {len(cand_lines)} Chinese tags from {local_zh}")
        else:
            print(f"  [ram-plus] Local ZH tag count mismatch: {len(cand_lines)} != {len(tags_en)}")
    if zh_bytes is None:
        for zh_url in (
            "https://raw.githubusercontent.com/xinyu1205/recognize-anything/main/ram/data/ram_tag_list_chinese.txt",
            "https://ghfast.top/https://raw.githubusercontent.com/xinyu1205/recognize-anything/main/ram/data/ram_tag_list_chinese.txt",
        ):
            try:
                req = urllib.request.Request(zh_url, headers={"User-Agent": "curl/8.0"})
                with urllib.request.urlopen(req, timeout=20) as resp:
                    cand = resp.read()
                cand_lines = [ln.strip() for ln in cand.decode("utf-8").splitlines() if ln.strip()]
                if len(cand_lines) == len(tags_en):
                    zh_bytes = cand
                    print(f"  [ram-plus] Fetched {len(cand_lines)} Chinese tags from {zh_url}")
                    break
            except Exception as exc:
                print(f"  [ram-plus] ZH tag fetch skipped ({zh_url}): {exc}")

    with tempfile.TemporaryDirectory() as td:
        model_dst = Path(td) / "ram_plus.onnx"
        normalize_onnx_single_file(model_src, model_dst)
        files = {
            "model": "ram_plus.onnx",
            "tags": "ram_tag_list.txt",
            "tagThresholds": "ram_tag_list_threshold.txt",
        }
        members: dict[str, Path | bytes] = {
            "ram_plus.onnx": model_dst,
            "ram_tag_list.txt": tags_src,
            "ram_tag_list_threshold.txt": th_src,
        }
        if zh_bytes is not None:
            files["tagsZh"] = "ram_tag_list_chinese.txt"
            members["ram_tag_list_chinese.txt"] = zh_bytes
        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "ram_tagger_onnx",
            "providerId": "imported:scene:ram_plus",
            "modelId": "ram-plus-swin-large",
            "displayName": "RAM++ Swin-Large (4585 bilingual tags)",
            "modelVersion": 1,
            "runtime": "onnx",
            "description": "Recognize Anything Plus (RAM++) Swin-Large 4,585 real-world tags for PC companion",
            "files": files,
            "contract": {
                "imageSize": 384,
                "colorOrder": "rgb",
                "mean": [0.485, 0.456, 0.406],
                "std": [0.229, 0.224, 0.225],
                "defaultThreshold": 0.68,
                "maxTags": 32,
            },
        }
        out_zip = out_dir / "ram-plus-swin-large.zip"
        write_zip_atomic(out_zip, manifest, members)
    return verify_pc_backend_ort(out_zip, "scene", "ram_tagger_onnx")


def w1_paraformer_zh(out_dir: Path) -> dict:
    asr = hf_dl("csukuangfj/sherpa-onnx-paraformer-zh-2024-03-09", "model.int8.onnx")
    tokens = hf_dl("csukuangfj/sherpa-onnx-paraformer-zh-2024-03-09", "tokens.txt")
    vad = hf_dl("onnx-community/silero-vad", "onnx/model.onnx")
    out_zip = out_dir / "paraformer-zh-vad.zip"
    manifest = {
        "schemaVersion": 1,
        "slotId": "asr",
        "architectureFamily": "paraformer_vad_onnx",
        "providerId": "imported:asr:paraformer_zh",
        "modelId": "paraformer-zh-vad",
        "displayName": "Paraformer-Zh INT8 + Silero VAD",
        "modelVersion": 1,
        "runtime": "onnx",
        "description": "FunASR Paraformer-Zh fast Chinese offline ASR + Silero VAD",
        "files": {"asrModel": "model.int8.onnx", "tokens": "tokens.txt", "vadModel": "silero_vad.onnx"},
        "contract": {"numMels": 80, "lfrM": 7, "lfrN": 6, "vadThreshold": 0.5, "minSpeechMs": 250, "minSilenceMs": 350},
    }
    write_zip_atomic(out_zip, manifest, {"model.int8.onnx": asr, "tokens.txt": tokens, "silero_vad.onnx": vad})
    return verify_pc_backend_ort(out_zip, "asr", "paraformer_vad_onnx")


def w1_firered_asr2_ctc(out_dir: Path) -> dict:
    asr = hf_dl("csukuangfj2/sherpa-onnx-fire-red-asr2-ctc-zh_en-int8-2026-02-25", "model.int8.onnx")
    tokens = hf_dl("csukuangfj2/sherpa-onnx-fire-red-asr2-ctc-zh_en-int8-2026-02-25", "tokens.txt")
    vad = hf_dl("onnx-community/silero-vad", "onnx/model.onnx")
    out_zip = out_dir / "firered-asr2-ctc-vad.zip"
    manifest = {
        "schemaVersion": 1,
        "slotId": "asr",
        "architectureFamily": "firered_ctc_vad_onnx",
        "providerId": "imported:asr:firered_asr2_ctc",
        "modelId": "firered-asr2-ctc-vad",
        "displayName": "FireRedASR2-CTC ZH/EN INT8 + Silero VAD",
        "modelVersion": 1,
        "runtime": "onnx",
        "description": "FireRedASR2-CTC high-accuracy zh/en mixed speech recognition + Silero VAD",
        "files": {"asrModel": "model.int8.onnx", "tokens": "tokens.txt", "vadModel": "silero_vad.onnx"},
        "contract": {"numMels": 80, "blankIndex": 0, "vadThreshold": 0.5, "minSpeechMs": 250, "minSilenceMs": 350},
    }
    write_zip_atomic(out_zip, manifest, {"model.int8.onnx": asr, "tokens.txt": tokens, "silero_vad.onnx": vad})
    return verify_pc_backend_ort(out_zip, "asr", "firered_ctc_vad_onnx")


def w1_whisper_turbo(out_dir: Path) -> dict:
    enc = hf_dl("csukuangfj/sherpa-onnx-whisper-turbo", "turbo-encoder.int8.onnx")
    dec = hf_dl("csukuangfj/sherpa-onnx-whisper-turbo", "turbo-decoder.int8.onnx")
    tokens = hf_dl("csukuangfj/sherpa-onnx-whisper-turbo", "turbo-tokens.txt")
    vad = hf_dl("onnx-community/silero-vad", "onnx/model.onnx")
    out_zip = out_dir / "whisper-large-v3-turbo-vad.zip"
    manifest = {
        "schemaVersion": 1,
        "slotId": "asr",
        "architectureFamily": "whisper_vad_onnx",
        "providerId": "imported:asr:whisper_large_v3_turbo",
        "modelId": "whisper-large-v3-turbo-vad",
        "displayName": "Whisper Large-v3-Turbo INT8 + Silero VAD (99 langs)",
        "modelVersion": 1,
        "runtime": "onnx",
        "description": "OpenAI Whisper Large-v3-Turbo (128-mel, sherpa-onnx KV-cache) + Silero VAD",
        "files": {
            "encoderModel": "turbo-encoder.int8.onnx",
            "decoderModel": "turbo-decoder.int8.onnx",
            "tokens": "turbo-tokens.txt",
            "vadModel": "silero_vad.onnx",
        },
        "contract": {"numMels": 128, "language": "auto", "vadThreshold": 0.5, "minSpeechMs": 250, "minSilenceMs": 350},
    }
    write_zip_atomic(
        out_zip,
        manifest,
        {
            "turbo-encoder.int8.onnx": enc,
            "turbo-decoder.int8.onnx": dec,
            "turbo-tokens.txt": tokens,
            "silero_vad.onnx": vad,
        },
    )
    return verify_pc_backend_ort(out_zip, "asr", "whisper_vad_onnx")


def _try_mobileclip2_prebuilt(out_dir: Path, repo_id: str, model_id: str, provider_id: str, display_name: str, description: str, image_size: int) -> dict:
    from huggingface_hub import HfApi

    endpoint = os.environ.get("HF_ENDPOINT") or "https://hf-mirror.com"
    files_list = HfApi(endpoint=endpoint).list_repo_files(repo_id)
    print(f"  [{model_id}] repo files: {files_list[:20]}")
    vis_f = next(
        (
            f for f in files_list
            if ("vision" in f.lower() or "visual" in f.lower())
            and f.endswith(".onnx")
            and not any(tag in f.lower() for tag in ("fp16", "int8", "bnb", "q4"))
        ),
        None,
    )
    txt_f = next(
        (
            f for f in files_list
            if "text" in f.lower()
            and f.endswith(".onnx")
            and not any(tag in f.lower() for tag in ("fp16", "int8", "bnb", "q4"))
        ),
        None,
    )
    if not vis_f or not txt_f:
        raise RuntimeError(f"Could not locate FP32 vision/text ONNX in {repo_id}: {files_list}")
    has_vm = "vocab.json" in files_list and "merges.txt" in files_list
    has_tj = "tokenizer.json" in files_list
    vis_src = hf_dl(repo_id, vis_f)
    if f"{vis_f}.data" in files_list:
        hf_dl(repo_id, f"{vis_f}.data")
    if f"{vis_f}_data" in files_list:
        hf_dl(repo_id, f"{vis_f}_data")
    txt_src = hf_dl(repo_id, txt_f)
    if f"{txt_f}.data" in files_list:
        hf_dl(repo_id, f"{txt_f}.data")
    if f"{txt_f}_data" in files_list:
        hf_dl(repo_id, f"{txt_f}_data")

    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        vis_raw = tmp / "vis_raw.onnx"
        txt_raw = tmp / "txt_raw.onnx"
        normalize_onnx_single_file(vis_src, vis_raw)
        normalize_onnx_single_file(txt_src, txt_raw)
        vis_dst = tmp / "visual.onnx"
        txt_dst = tmp / "text.onnx"
        eps.convert_onnx_weights_to_fp16_storage(vis_raw, vis_dst)
        eps.convert_onnx_weights_to_fp16_storage(txt_raw, txt_dst)

        vm = onnx.load(str(vis_dst), load_external_data=False)
        emb_dim = int(vm.graph.output[0].type.tensor_type.shape.dim[-1].dim_value)
        tm = onnx.load(str(txt_dst), load_external_data=False)
        seq_len = int(tm.graph.input[0].type.tensor_type.shape.dim[1].dim_value) or 77

        # MobileCLIP2 uses [0,0,0] / [1,1,1] normalization (verify via open_clip_config/preprocessor_config if present)
        mean = [0.0, 0.0, 0.0]
        std = [1.0, 1.0, 1.0]
        if "preprocessor_config.json" in files_list:
            pp = json.loads(hf_dl(repo_id, "preprocessor_config.json").read_text(encoding="utf-8"))
            if isinstance(pp.get("image_mean"), list) and len(pp["image_mean"]) == 3:
                mean = [float(x) for x in pp["image_mean"]]
            if isinstance(pp.get("image_std"), list) and len(pp["image_std"]) == 3:
                std = [float(x) for x in pp["image_std"]]
        elif "open_clip_config.json" in files_list:
            oc = json.loads(hf_dl(repo_id, "open_clip_config.json").read_text(encoding="utf-8"))
            pcfg = oc.get("preprocess_cfg") or {}
            if isinstance(pcfg.get("mean"), list) and len(pcfg["mean"]) == 3:
                mean = [float(x) for x in pcfg["mean"]]
            if isinstance(pcfg.get("std"), list) and len(pcfg["std"]) == 3:
                std = [float(x) for x in pcfg["std"]]
            if isinstance(pcfg.get("size"), int):
                image_size = int(pcfg["size"])
            elif isinstance(pcfg.get("size"), list) and pcfg["size"]:
                image_size = int(pcfg["size"][0])
        print(f"  [{model_id}] imageSize={image_size}, embDim={emb_dim}, seqLen={seq_len}, mean={mean}, std={std}")

        members: dict[str, Path | bytes] = {"visual.onnx": vis_dst, "text.onnx": txt_dst}
        mfiles: dict[str, str] = {"visualModel": "visual.onnx", "textModel": "text.onnx"}
        contract: dict = {
            "imageSize": image_size,
            "contextLength": seq_len,
            "embeddingDim": emb_dim,
            "mean": mean,
            "std": std,
            "sotTokenId": 49406,
            "eotTokenId": 49407,
            "l2Normalize": True,
        }
        schema_ver = 1
        if has_vm:
            mfiles["vocab"] = "vocab.json"
            mfiles["merges"] = "merges.txt"
            members["vocab.json"] = hf_dl(repo_id, "vocab.json")
            members["merges.txt"] = hf_dl(repo_id, "merges.txt")
        elif has_tj:
            tj_obj = json.loads(hf_dl(repo_id, "tokenizer.json").read_text(encoding="utf-8"))
            vocab = tj_obj["model"]["vocab"]
            merges = tj_obj["model"]["merges"]
            members["vocab.json"] = json.dumps(vocab, ensure_ascii=False).encode("utf-8")
            merge_lines = ["#version: 0.2"] + [m if isinstance(m, str) else " ".join(m) for m in merges]
            members["merges.txt"] = ("\n".join(merge_lines) + "\n").encode("utf-8")
            mfiles["vocab"] = "vocab.json"
            mfiles["merges"] = "merges.txt"
        else:
            raise RuntimeError(f"No vocab/merges or tokenizer.json in {repo_id}")

        manifest = {
            "schemaVersion": schema_ver,
            "slotId": "semantic",
            "architectureFamily": "clip_dual_encoder_onnx",
            "providerId": provider_id,
            "modelId": model_id,
            "displayName": display_name,
            "modelVersion": 1,
            "runtime": "onnx",
            "description": description,
            "files": mfiles,
            "contract": contract,
        }
        out_zip = out_dir / f"{model_id}.zip"
        write_zip_atomic(out_zip, manifest, members)
    return verify_android_zip_ort(out_zip)


def w1_mobileclip2_s2(out_dir: Path) -> dict:
    return _try_mobileclip2_prebuilt(
        out_dir,
        "RuteNL/MobileCLIP2-S2-OpenCLIP-ONNX",
        "mobileclip2-s2",
        "imported:semantic:mobileclip2_s2",
        "Apple MobileCLIP2-S2 (256, Fast Mobile)",
        "Fast Apple MobileCLIP2-S2 dual encoder (Apple AMLR license, non-commercial)",
        256,
    )


def w1_mobileclip2_s4(out_dir: Path) -> dict:
    return _try_mobileclip2_prebuilt(
        out_dir,
        "RuteNL/MobileCLIP2-S4-OpenCLIP-ONNX",
        "mobileclip2-s4",
        "imported:semantic:mobileclip2_s4",
        "Apple MobileCLIP2-S4 (256, Fast PC)",
        "Apple MobileCLIP2-S4 high-speed semantic encoder (Apple AMLR license, non-commercial)",
        256,
    )


WAVE1_JOBS = [
    ("antelopev2-mobile", w1_antelopev2_mobile),
    ("insightface-buffalo-s", w1_buffalo_s),
    ("insightface-buffalo-m", w1_buffalo_m),
    ("auraface-v1", w1_auraface_v1),
    ("adaface-ir101", w1_adaface_ir101),
    ("ppocr-v5-server", w1_ppocr_v5_server),
    ("ppocr-mobile-v6det-v5srvrec", w1_ppocr_mobile_hybrid),
    ("wd-swinv2-tagger-v3", w1_wd_swinv2),
    ("wd-convnext-tagger-v3", w1_wd_convnext),
    ("wd-vit-tagger-v3-mobile-int8", w1_wd_vit_mobile_int8),
    ("ram-plus-swin-large", w1_ram_plus),
    ("paraformer-zh-vad", w1_paraformer_zh),
    ("firered-asr2-ctc-vad", w1_firered_asr2_ctc),
    ("whisper-large-v3-turbo-vad", w1_whisper_turbo),
    ("mobileclip2-s2", w1_mobileclip2_s2),
    ("mobileclip2-s4", w1_mobileclip2_s4),
]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--wave", choices=["1"], default="1")
    parser.add_argument("--only", default=None)
    parser.add_argument("--out-dir", default=str(Path.home() / "localalbum_hub_dist"))
    args = parser.parse_args()

    out_dir = Path(args.out_dir).expanduser()
    out_dir.mkdir(parents=True, exist_ok=True)
    results: dict[str, dict] = {}
    failed: dict[str, str] = {}
    for name, fn in WAVE1_JOBS:
        if args.only and name != args.only:
            continue
        zip_path = out_dir / f"{name}.zip"
        if zip_path.is_file() and not args.only:
            print(f"[SKIP] {name} already exists ({zip_path.stat().st_size / (1024**2):.1f} MiB)")
            continue
        print(f"\n=== [BUILD] {name} ===")
        try:
            info = fn(out_dir)
            results[name] = info
            sz = zip_path.stat().st_size / (1024**2) if zip_path.is_file() else 0.0
            print(f"[PASS] {name}: {sz:.1f} MiB -> {json.dumps(info, ensure_ascii=False)}")
        except Exception as exc:
            import traceback

            traceback.print_exc()
            failed[name] = str(exc)
            print(f"[FAIL] {name}: {exc}", file=sys.stderr)

    print("\n=== WAVE SUMMARY ===")
    print(json.dumps({"passed": list(results.keys()), "failed": failed}, indent=2, ensure_ascii=False))
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
