#!/usr/bin/env python3
"""Automated tests for scripts/package_model_zip.py and scripts/export_eva02_b16_onnx.py.

Runnable with either:
  /usr/bin/python3 -m pytest scripts/test_package_model_zip.py -v
  /usr/bin/python3 -m unittest scripts/test_package_model_zip.py -v
"""

from __future__ import annotations

import io
import json
from pathlib import Path
import stat
import struct
import sys
import tempfile
import unittest
from unittest import mock
import zipfile
import zlib

import numpy as np
import onnx
from onnx import AttributeProto, TensorProto, helper, numpy_helper

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import export_eva02_b16_onnx  # noqa: E402
import package_model_zip as pmz  # noqa: E402


def _make_conv_or_identity_onnx(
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
    in_vis = [helper.make_tensor_value_info(name, etype, shape) for name, etype, shape in inputs]
    out_vis = [helper.make_tensor_value_info(name, etype, shape) for name, etype, shape in outputs]

    nodes: list[onnx.NodeProto] = []
    initializers: list[onnx.TensorProto] = []

    if nested_custom_domain is not None:
        cond_init = numpy_helper.from_array(np.array(True, dtype=np.bool_), name="cond_flag")
        initializers.append(cond_init)
        sub_in = helper.make_tensor_value_info(inputs[0][0], inputs[0][1], inputs[0][2])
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


def _build_minimal_tflite(
    *,
    input_shape: list[int] = [1, 224, 224, 3],
    input_dtype: int = 0,  # FLOAT32
    output_shape: list[int] = [1, 10],
    output_dtype: int = 0,  # FLOAT32
    builtin_code: int = 3,  # CONV_2D
    custom_code: str = "",
) -> bytes:
    """Build a valid minimal TFLite (`TFL3`) FlatBuffer (all offsets strictly forward)."""
    buf = bytearray(b"\x00" * 8)
    buf[4:8] = b"TFL3"

    def align4() -> None:
        while len(buf) % 4 != 0:
            buf.append(0)

    def append_bytes(raw: bytes) -> int:
        align4()
        pos = len(buf)
        buf.extend(raw)
        return pos

    def append_str(s: str) -> int:
        encoded = s.encode("utf-8")
        return append_bytes(struct.pack("<I", len(encoded)) + encoded + b"\x00")

    def append_i32_vec(vals: list[int]) -> int:
        return append_bytes(struct.pack("<I", len(vals)) + b"".join(struct.pack("<i", v) for v in vals))

    def alloc_table(num_fields: int, field_specs: list[tuple[int, bytes]]) -> tuple[int, dict[int, int]]:
        """Allocate vtable + table first so child payloads appended later have forward offsets."""
        vtable_len = 4 + 2 * num_fields
        vtable = bytearray(vtable_len)
        struct.pack_into("<H", vtable, 0, vtable_len)
        body = bytearray(4)
        field_rel: dict[int, int] = {}
        for fidx, init_bytes in field_specs:
            while len(body) % 4 != 0:
                body.append(0)
            rel = len(body)
            struct.pack_into("<H", vtable, 4 + 2 * fidx, rel)
            field_rel[fidx] = rel
            body.extend(init_bytes)
        struct.pack_into("<H", vtable, 2, len(body))
        vtable_pos = append_bytes(bytes(vtable))
        table_pos = append_bytes(bytes(body))
        struct.pack_into("<i", buf, table_pos, table_pos - vtable_pos)
        return table_pos, {k: table_pos + v for k, v in field_rel.items()}

    def set_offset(slot_pos: int, target_pos: int) -> None:
        assert target_pos > slot_pos, f"FlatBuffer offset must be forward: {target_pos} <= {slot_pos}"
        struct.pack_into("<I", buf, slot_pos, target_pos - slot_pos)

    def alloc_table_vec(count: int) -> tuple[int, list[int]]:
        align4()
        vec_pos = len(buf)
        buf.extend(struct.pack("<I", count))
        slots = []
        for _ in range(count):
            slots.append(len(buf))
            buf.extend(b"\x00\x00\x00\x00")
        return vec_pos, slots

    # 1. Root Model table
    root_pos, root_fields = alloc_table(
        3,
        [
            (0, struct.pack("<I", 3)),
            (1, b"\x00\x00\x00\x00"),
            (2, b"\x00\x00\x00\x00"),
        ],
    )
    struct.pack_into("<I", buf, 0, root_pos)

    # 2. operator_codes vector -> OperatorCode[0]
    opcodes_vec, opcode_slots = alloc_table_vec(1)
    set_offset(root_fields[1], opcodes_vec)
    oc_specs: list[tuple[int, bytes]] = [
        (0, struct.pack("<b", builtin_code if builtin_code < 127 else 127)),
        (3, struct.pack("<i", builtin_code)),
    ]
    if custom_code:
        oc_specs.append((1, b"\x00\x00\x00\x00"))
    oc_pos, oc_fields = alloc_table(4, oc_specs)
    set_offset(opcode_slots[0], oc_pos)
    if custom_code:
        set_offset(oc_fields[1], append_str(custom_code))

    # 3. subgraphs vector -> SubGraph[0]
    sgs_vec, sg_slots = alloc_table_vec(1)
    set_offset(root_fields[2], sgs_vec)
    sg_pos, sg_fields = alloc_table(
        3,
        [
            (0, b"\x00\x00\x00\x00"),
            (1, b"\x00\x00\x00\x00"),
            (2, b"\x00\x00\x00\x00"),
        ],
    )
    set_offset(sg_slots[0], sg_pos)

    tensors_vec, tensor_slots = alloc_table_vec(2)
    set_offset(sg_fields[0], tensors_vec)
    set_offset(sg_fields[1], append_i32_vec([0]))
    set_offset(sg_fields[2], append_i32_vec([1]))

    for idx, (name, shp, dtype) in enumerate(
        [("input", input_shape, input_dtype), ("output", output_shape, output_dtype)]
    ):
        t_pos, t_fields = alloc_table(
            4,
            [
                (0, b"\x00\x00\x00\x00"),
                (1, struct.pack("<b", dtype)),
                (3, b"\x00\x00\x00\x00"),
            ],
        )
        set_offset(tensor_slots[idx], t_pos)
        set_offset(t_fields[0], append_i32_vec(shp))
        set_offset(t_fields[3], append_str(name))

    return bytes(buf)


class TestPackageModelZip(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _write(self, name: str, data: bytes | str) -> Path:
        p = self.root / name
        p.parent.mkdir(parents=True, exist_ok=True)
        if isinstance(data, bytes):
            p.write_bytes(data)
        else:
            p.write_text(data, encoding="utf-8")
        return p

    def _make_semantic_sources(
        self,
        *,
        image_size: int = 224,
        emb_dim: int = 512,
        visual_domain: str = "",
        nested_domain: str | None = None,
        external_init: bool = False,
        ir_version: int = 9,
    ) -> tuple[dict, dict[str, Path]]:
        vis = self._write(
            "vis.onnx",
            _make_conv_or_identity_onnx(
                [("image", TensorProto.FLOAT, ["batch", 3, image_size, image_size])],
                [("image_embeddings", TensorProto.FLOAT, ["batch", emb_dim])],
                node_domain=visual_domain,
                nested_custom_domain=nested_domain,
                external_initializer=external_init,
                ir_version=ir_version,
            ),
        )
        txt = self._write(
            "txt.onnx",
            _make_conv_or_identity_onnx(
                [("text", TensorProto.INT64, ["batch", 77])],
                [("text_embeddings", TensorProto.FLOAT, ["batch", emb_dim])],
                ir_version=ir_version,
            ),
        )
        vocab = self._write(
            "vocab.json",
            json.dumps({"<|startoftext|>": 49406, "<|endoftext|>": 49407, "cat</w>": 1}),
        )
        merges = self._write("merges.txt", "#version: 0.2\nc a\nca t</w>\n")
        tok_cfg = self._write("tokenizer_config.json", json.dumps({"model_max_length": 77}))
        manifest = {
            "schemaVersion": 1,
            "slotId": "semantic",
            "architectureFamily": "clip_dual_encoder_onnx",
            "providerId": "imported:semantic:test_clip",
            "modelId": "test-clip",
            "displayName": "Test CLIP",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {
                "visualModel": "visual.onnx",
                "textModel": "text.onnx",
                "vocab": "vocab.json",
                "merges": "merges.txt",
                "tokenizerConfig": "tokenizer_config.json",
            },
            "contract": {
                "imageSize": image_size,
                "contextLength": 77,
                "embeddingDim": emb_dim,
                "mean": pmz.DEFAULT_CLIP_MEAN,
                "std": pmz.DEFAULT_CLIP_STD,
                "sotTokenId": 49406,
                "eotTokenId": 49407,
                "l2Normalize": True,
            },
        }
        sources = {
            "visualModel": vis,
            "textModel": txt,
            "vocab": vocab,
            "merges": merges,
            "tokenizerConfig": tok_cfg,
        }
        return manifest, sources

    def test_valid_semantic_pack_and_validate(self) -> None:
        manifest, sources = self._make_semantic_sources()
        out_zip = self.root / "out" / "semantic.zip"
        report = pmz.pack_model_zip(manifest, sources, out_zip)
        self.assertTrue(out_zip.is_file())
        self.assertEqual(report.manifest["slotId"], "semantic")
        rechecked = pmz.validate_zip(out_zip)
        self.assertEqual(rechecked.assets["vocab_size"], 3)

    def test_valid_scene_onnx_and_tflite_with_background_modes(self) -> None:
        # 1. Scene ONNX
        scene_onnx = self._write(
            "scene.onnx",
            _make_conv_or_identity_onnx(
                [("input", TensorProto.FLOAT, ["B", 3, 224, 224])],
                [("logits", TensorProto.FLOAT, ["B", 4])],
            ),
        )
        labels4 = self._write("labels4.txt", "cat\ndog\nbeach\nmountain\n")
        m_onnx = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_onnx",
            "providerId": "imported:scene:test_onnx",
            "modelId": "scene-onnx",
            "displayName": "Scene ONNX",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"model": "model.onnx", "labels": "labels.txt"},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 4,
                "normalizeMean": [0.485, 0.456, 0.406],
                "normalizeStd": [0.229, 0.224, 0.225],
                "bgrToRgb": False,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
        }
        r1 = pmz.pack_model_zip(m_onnx, {"model": scene_onnx, "labels": labels4}, self.root / "scene_onnx.zip")
        self.assertEqual(r1.assets["labels_count"], 4)

        # 2. Scene TFLite with hasBackgroundClass=false
        tfl4 = self._write("scene4.tflite", _build_minimal_tflite(output_shape=[1, 4]))
        m_tfl_false = dict(m_onnx)
        m_tfl_false.update(
            {
                "architectureFamily": "image_classifier_tflite",
                "providerId": "imported:scene:test_tflite",
                "runtime": "tflite",
                "files": {"model": "model.tflite", "labels": "labels.txt"},
            }
        )
        m_tfl_false["contract"] = dict(m_onnx["contract"], hasBackgroundClass=False)
        pmz.pack_model_zip(m_tfl_false, {"model": tfl4, "labels": labels4}, self.root / "scene_tfl_false.zip")

        # 3. Scene TFLite with hasBackgroundClass=true and numClasses == labelsCount + 1
        tfl5 = self._write("scene5.tflite", _build_minimal_tflite(output_shape=[1, 5]))
        m_tfl_bg_plus1 = dict(m_tfl_false)
        m_tfl_bg_plus1["contract"] = dict(m_onnx["contract"], numClasses=5, hasBackgroundClass=True)
        pmz.pack_model_zip(m_tfl_bg_plus1, {"model": tfl5, "labels": labels4}, self.root / "scene_tfl_bg1.zip")

        # 4. Scene TFLite with hasBackgroundClass=true and numClasses == labelsCount (explicit background line)
        labels5 = self._write("labels5.txt", "background\ncat\ndog\nbeach\nmountain\n")
        pmz.pack_model_zip(m_tfl_bg_plus1, {"model": tfl5, "labels": labels5}, self.root / "scene_tfl_bg0.zip")

    def test_valid_face_scrfd_arcface_rank2_and_rank3(self) -> None:
        # Test both rank-2 [N, C] and rank-3 [1, N, C] SCRFD outputs
        for rank3 in (False, True):
            outputs = []
            for n in (12800, 3200, 800):
                for c in (1, 4, 10):
                    shape = [1, n, c] if rank3 else [n, c]
                    outputs.append((f"out_{n}_{c}", TensorProto.FLOAT, shape))
            det = self._write(
                f"det_{rank3}.onnx",
                _make_conv_or_identity_onnx([("input", TensorProto.FLOAT, [1, 3, "?", "?"])], outputs),
            )
            rec = self._write(
                f"rec_{rank3}.onnx",
                _make_conv_or_identity_onnx(
                    [("input", TensorProto.FLOAT, ["None", 3, 112, 112])],
                    [("emb", TensorProto.FLOAT, [1, 512])],
                ),
            )
            manifest = {
                "schemaVersion": 1,
                "slotId": "face",
                "architectureFamily": "scrfd_arcface_onnx",
                "providerId": "imported:face:test_scrfd",
                "modelId": "scrfd-arcface",
                "displayName": "Test Face",
                "modelVersion": 1,
                "runtime": "onnx",
                "files": {"detectorModel": "det.onnx", "recognizerModel": "rec.onnx"},
                "contract": {
                    "detInputSize": 640,
                    "recInputSize": 112,
                    "embeddingDim": 512,
                    "supportsFivePointLandmarks": True,
                    "scrfdStrides": [8, 16, 32],
                    "scrfdNumAnchors": 2,
                },
            }
            out = self.root / f"face_{rank3}.zip"
            pmz.pack_model_zip(manifest, {"detectorModel": det, "recognizerModel": rec}, out)
            self.assertTrue(out.is_file())

    def test_valid_ocr_with_symbolic_det_and_fullwidth_space_dict(self) -> None:
        det = self._write(
            "ocr_det.onnx",
            _make_conv_or_identity_onnx(
                [("x", TensorProto.FLOAT, ["B", 3, "H", "W"])],
                [("y", TensorProto.FLOAT, ["Conv_d0", "Conv_d1", "Conv_d2", "Conv_d3"])],
            ),
        )
        # dict has 3 entries including leading '\u3000'; V=5 >= 3 + 1
        rec = self._write(
            "ocr_rec.onnx",
            _make_conv_or_identity_onnx(
                [("x", TensorProto.FLOAT, ["B", 3, 48, "W"])],
                [("y", TensorProto.FLOAT, ["B", "T", 5])],
            ),
        )
        dictionary = self._write("dict.txt", "\u3000\na\nb\n")
        manifest = {
            "schemaVersion": 1,
            "slotId": "ocr",
            "architectureFamily": "ppocr_db_ctc_onnx",
            "providerId": "imported:ocr:test_ppocr",
            "modelId": "ppocr-test",
            "displayName": "Test PPOCR",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {
                "detectorModel": "det.onnx",
                "recognizerModel": "rec.onnx",
                "dictionary": "dict.txt",
            },
            "contract": {
                "detMaxSide": 960,
                "detMean": pmz.DEFAULT_OCR_MEAN,
                "detStd": pmz.DEFAULT_OCR_STD,
                "recInputHeight": 48,
                "recMaxWidth": 1280,
                "blankIndex": 0,
                "dictSize": 3,
            },
        }
        out = self.root / "ocr.zip"
        report = pmz.pack_model_zip(
            manifest,
            {"detectorModel": det, "recognizerModel": rec, "dictionary": dictionary},
            out,
        )
        self.assertEqual(report.assets["dict_lines"], 3)

    def test_export_eva02_b16_package_zip_integration(self) -> None:
        manifest_src, sources = self._make_semantic_sources(image_size=224, emb_dim=512)
        tok_dir = self.root / "tok"
        tok_dir.mkdir()
        (tok_dir / "vocab.json").write_bytes(sources["vocab"].read_bytes())
        (tok_dir / "merges.txt").write_bytes(sources["merges"].read_bytes())
        (tok_dir / "tokenizer_config.json").write_bytes(sources["tokenizerConfig"].read_bytes())

        export_dir = self.root / "exported"
        export_dir.mkdir()
        vis_dst = export_dir / "eva02_b16_visual_224_int8.onnx"
        txt_dst = export_dir / "eva02_b16_text_int8.onnx"
        vis_dst.write_bytes(sources["visualModel"].read_bytes())
        txt_dst.write_bytes(sources["textModel"].read_bytes())

        pkg_zip = self.root / "eva02_b16.zip"
        with mock.patch.object(
            export_eva02_b16_onnx,
            "export_model",
            return_value=(str(vis_dst), str(txt_dst)),
        ) as mocked_export:
            export_eva02_b16_onnx.main(
                [
                    "--output-dir",
                    str(export_dir),
                    "--tokenizer-dir",
                    str(tok_dir),
                    "--package-zip",
                    str(pkg_zip),
                ]
            )
            mocked_export.assert_called_once()

        report = pmz.validate_zip(pkg_zip)
        self.assertEqual(report.manifest["providerId"], "imported:semantic:eva02_clip_b16_224")
        self.assertEqual(report.manifest["contract"]["imageSize"], 224)
        self.assertEqual(report.manifest["contract"]["embeddingDim"], 512)

        # Verify signature inspection helpers for PyTorch 2.x (dynamo/external_data)
        class FakeTorchOnnx:
            @staticmethod
            def export(model, args, f, opset_version=17, do_constant_folding=True, dynamo=True, external_data=True):
                pass

        class FakeTorch:
            onnx = FakeTorchOnnx()

        self.assertEqual(
            export_eva02_b16_onnx._torch_export_kwargs(FakeTorch()),
            {"dynamo": False, "external_data": False},
        )

        def fake_quant(model_input, model_output, weight_type=None, use_external_data_format=True):
            pass

        self.assertEqual(
            export_eva02_b16_onnx._quantize_dynamic_kwargs(fake_quant),
            {"use_external_data_format": False},
        )

        # verify_exported_onnx rejects ir_version > 10 and custom domains
        bad_ir_path = self._write(
            "bad_ir.onnx",
            _make_conv_or_identity_onnx(
                [("image", TensorProto.FLOAT, [1, 3, 224, 224])],
                [("image_embeddings", TensorProto.FLOAT, [1, 512])],
                ir_version=11,
            ),
        )
        with self.assertRaises(pmz.PackageValidationError):
            export_eva02_b16_onnx.verify_exported_onnx(str(bad_ir_path))

    def test_reject_zip_security_attacks(self) -> None:
        manifest, sources = self._make_semantic_sources()
        good_zip = self.root / "good.zip"
        pmz.pack_model_zip(manifest, sources, good_zip)

        # Zip Slip & control-character variants
        for bad_name in ("../evil.onnx", "/abs/path.onnx", "foo\\bar.onnx", "C:evil.onnx", "a\nb.onnx"):
            bad_zip = self.root / f"bad_{abs(hash(bad_name))}.zip"
            with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(bad_zip, "w") as dst_zf:
                for info in src_zf.infolist():
                    dst_zf.writestr(info, src_zf.read(info))
                dst_zf.writestr(bad_name, b"evil")
            with self.assertRaises(pmz.PackageValidationError):
                pmz.validate_zip(bad_zip)

        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_relative_posix_path("a\x00b.onnx")

        # Symlink entry
        sym_zip = self.root / "symlink.zip"
        with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(sym_zip, "w") as dst_zf:
            for info in src_zf.infolist():
                dst_zf.writestr(info, src_zf.read(info))
            sym = zipfile.ZipInfo("link.txt")
            sym.external_attr = (stat.S_IFLNK | 0o777) << 16
            dst_zf.writestr(sym, b"/etc/passwd")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(sym_zip)

        # Duplicate normalized entry
        dup_zip = self.root / "dup.zip"
        with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(dup_zip, "w") as dst_zf:
            for info in src_zf.infolist():
                dst_zf.writestr(info, src_zf.read(info))
            dst_zf.writestr("vocab.json", b"{}")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(dup_zip)

        # Zip Bomb (>50x compression ratio on >1MiB entry)
        bomb_zip = self.root / "bomb.zip"
        with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(
            bomb_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9
        ) as dst_zf:
            for info in src_zf.infolist():
                dst_zf.writestr(info, src_zf.read(info))
            dst_zf.writestr("zeros.bin", b"\x00" * (2 * 1024 * 1024))
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(bomb_zip)

        # Missing manifest.json
        no_manifest = self.root / "no_manifest.zip"
        with zipfile.ZipFile(no_manifest, "w") as zf:
            zf.writestr("hello.txt", b"world")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(no_manifest)

        # Too many entries (> MAX_ZIP_ENTRIES)
        many_zip = self.root / "many_entries.zip"
        with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(many_zip, "w") as dst_zf:
            for info in src_zf.infolist():
                dst_zf.writestr(info, src_zf.read(info))
            for i in range(pmz.MAX_ZIP_ENTRIES + 1):
                dst_zf.writestr(f"extra/file_{i}.txt", b"x")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(many_zip)

    def test_reject_onnx_security_and_corrupt_files(self) -> None:
        # 1. Custom domain in node
        m1, s1 = self._make_semantic_sources(visual_domain="com.example")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m1, s1, self.root / "bad_domain.zip")
        self.assertFalse((self.root / "bad_domain.zip").exists())

        # 2. Custom domain in opset_import
        bad_opset = self._write(
            "bad_opset.onnx",
            _make_conv_or_identity_onnx(
                [("image", TensorProto.FLOAT, [1, 3, 224, 224])],
                [("image_embeddings", TensorProto.FLOAT, [1, 512])],
                extra_opsets=[("com.example", 1)],
            ),
        )
        m2, s2 = self._make_semantic_sources()
        s2["visualModel"] = bad_opset
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m2, s2, self.root / "bad_opset.zip")

        # 3. Custom domain inside nested If subgraph
        m3, s3 = self._make_semantic_sources(nested_domain="com.evil")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m3, s3, self.root / "bad_nested.zip")

        # 4. External tensor data
        m4, s4 = self._make_semantic_sources(external_init=True)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m4, s4, self.root / "bad_ext.zip")

        # 5. IR version > 10
        m5, s5 = self._make_semantic_sources(ir_version=11)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m5, s5, self.root / "bad_ir.zip")

        # 6. Corrupt ONNX bytes
        corrupt = self._write("corrupt.onnx", b"ONNX_NOT_A_REAL_PROTOBUF")
        m6, s6 = self._make_semantic_sources()
        s6["visualModel"] = corrupt
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m6, s6, self.root / "bad_corrupt.zip")

    def test_reject_tflite_custom_op_and_corrupt(self) -> None:
        labels = self._write("labels2.txt", "cat\ndog\n")
        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_tflite",
            "providerId": "imported:scene:bad_tfl",
            "modelId": "bad-tfl",
            "displayName": "Bad TFL",
            "modelVersion": 1,
            "runtime": "tflite",
            "files": {"model": "model.tflite", "labels": "labels.txt"},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 2,
                "normalizeMean": [0.0, 0.0, 0.0],
                "normalizeStd": [1.0, 1.0, 1.0],
                "bgrToRgb": False,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
        }

        bad_magic = self._write("bad_magic.tflite", b"\x00\x00\x00\x00NOPE" + b"\x00" * 32)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(manifest, {"model": bad_magic, "labels": labels}, self.root / "bad_magic.zip")

        custom_op_tfl = self._write(
            "custom_op.tflite",
            _build_minimal_tflite(output_shape=[1, 2], builtin_code=32, custom_code="EvilCustomOp"),
        )
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(manifest, {"model": custom_op_tfl, "labels": labels}, self.root / "custom_tfl.zip")

    def test_reject_contract_mismatches_and_verify_atomic_cleanup(self) -> None:
        # 1. Invalid providerId & slot mismatch & modelVersion < 1
        m, s = self._make_semantic_sources()
        m_bad_pid = dict(m, providerId="builtin:semantic:foo")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m_bad_pid, s, self.root / "bad_pid.zip")

        m_slot_mismatch = dict(m, providerId="imported:scene:foo")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m_slot_mismatch, s, self.root / "bad_slot.zip")

        m_bad_ver = dict(m, modelVersion=0)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m_bad_ver, s, self.root / "bad_ver.zip")

        # 2. Embedding dim mismatch + check atomic cleanup leaves no tmp file
        m_bad_dim = dict(m)
        m_bad_dim["contract"] = dict(m["contract"], embeddingDim=768)
        fail_dir = self.root / "atomic_check"
        fail_dir.mkdir()
        fail_zip = fail_dir / "never_created.zip"
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m_bad_dim, s, fail_zip)
        self.assertEqual(list(fail_dir.iterdir()), [])

        # 3. OCR dictSize mismatch and V < dictSize + 1
        det = self._write(
            "ocr_det.onnx",
            _make_conv_or_identity_onnx(
                [("x", TensorProto.FLOAT, ["B", 3, "H", "W"])],
                [("y", TensorProto.FLOAT, ["B", 1, "H", "W"])],
            ),
        )
        rec_small_v = self._write(
            "ocr_rec_small.onnx",
            _make_conv_or_identity_onnx(
                [("x", TensorProto.FLOAT, ["B", 3, 48, "W"])],
                [("y", TensorProto.FLOAT, ["B", "T", 3])],
            ),
        )
        dict3 = self._write("dict3.txt", "\u3000\na\nb\n")
        ocr_manifest = {
            "schemaVersion": 1,
            "slotId": "ocr",
            "architectureFamily": "ppocr_db_ctc_onnx",
            "providerId": "imported:ocr:bad_ocr",
            "modelId": "bad-ocr",
            "displayName": "Bad OCR",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"detectorModel": "det.onnx", "recognizerModel": "rec.onnx", "dictionary": "dict.txt"},
            "contract": {
                "detMaxSide": 960,
                "detMean": pmz.DEFAULT_OCR_MEAN,
                "detStd": pmz.DEFAULT_OCR_STD,
                "recInputHeight": 48,
                "recMaxWidth": 1280,
                "blankIndex": 0,
                "dictSize": 3,
            },
        }
        # V=3 < dictSize+1=4
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(
                ocr_manifest,
                {"detectorModel": det, "recognizerModel": rec_small_v, "dictionary": dict3},
                self.root / "bad_ocr_v.zip",
            )

        # dictSize mismatch (contract=4 vs 3 lines)
        ocr_manifest_bad_cnt = dict(ocr_manifest)
        ocr_manifest_bad_cnt["contract"] = dict(ocr_manifest["contract"], dictSize=4)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(
                ocr_manifest_bad_cnt,
                {"detectorModel": det, "recognizerModel": rec_small_v, "dictionary": dict3},
                self.root / "bad_ocr_cnt.zip",
            )

        # 4. Scene labels mismatch
        tfl4 = self._write("s4.tflite", _build_minimal_tflite(output_shape=[1, 4]))
        labels3 = self._write("l3.txt", "cat\ndog\nfish\n")
        scene_m = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_tflite",
            "providerId": "imported:scene:bad_labels",
            "modelId": "bad-labels",
            "displayName": "Bad Labels",
            "modelVersion": 1,
            "runtime": "tflite",
            "files": {"model": "model.tflite", "labels": "labels.txt"},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 4,
                "normalizeMean": [0.0, 0.0, 0.0],
                "normalizeStd": [1.0, 1.0, 1.0],
                "bgrToRgb": False,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
        }
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(scene_m, {"model": tfl4, "labels": labels3}, self.root / "bad_scene_lbl.zip")

    def test_cli_pack_and_validate_including_zip_member_source(self) -> None:
        # Pack a zip source archive mimicking buffalo_l.zip
        det_bytes = _make_conv_or_identity_onnx(
            [("input", TensorProto.FLOAT, [1, 3, "?", "?"])],
            [(f"o_{n}_{c}", TensorProto.FLOAT, [n, c]) for n in (12800, 3200, 800) for c in (1, 4, 10)],
        )
        rec_bytes = _make_conv_or_identity_onnx(
            [("input", TensorProto.FLOAT, ["None", 3, 112, 112])],
            [("emb", TensorProto.FLOAT, [1, 512])],
        )
        src_zip = self.root / "bundle.zip"
        with zipfile.ZipFile(src_zip, "w") as zf:
            zf.writestr("det_10g.onnx", det_bytes)
            zf.writestr("w600k_r50.onnx", rec_bytes)

        out_zip = self.root / "cli_face.zip"
        rc = pmz.main(
            [
                "pack",
                "--slot",
                "face",
                "--provider-id",
                "imported:face:cli_test",
                "--model-id",
                "cli-face",
                "--display-name",
                "CLI Face",
                "--detector-model",
                f"{src_zip}::det_10g.onnx",
                "--recognizer-model",
                f"{src_zip}::w600k_r50.onnx",
                "--output",
                str(out_zip),
            ]
        )
        self.assertEqual(rc, 0)
        rc_val = pmz.main(["validate", str(out_zip)])
        self.assertEqual(rc_val, 0)

    def _patch_zip_entry_headers(
        self,
        zip_path: Path,
        entry_name: str,
        *,
        new_file_size: int | None = None,
        new_crc: int | None = None,
        corrupt_payload_xor: int = 0,
    ) -> None:
        raw = bytearray(zip_path.read_bytes())
        with zipfile.ZipFile(io.BytesIO(raw), "r") as zf:
            info = zf.getinfo(entry_name)
            lfh_off = info.header_offset
            fn_len = struct.unpack_from("<H", raw, lfh_off + 26)[0]
            ex_len = struct.unpack_from("<H", raw, lfh_off + 28)[0]
            data_off = lfh_off + 30 + fn_len + ex_len
            cd_start = zf.start_dir if hasattr(zf, "start_dir") else raw.rfind(b"PK\x01\x02")

        assert raw[lfh_off : lfh_off + 4] == b"PK\x03\x04"
        if new_crc is not None:
            struct.pack_into("<I", raw, lfh_off + 14, new_crc)
        if new_file_size is not None:
            struct.pack_into("<I", raw, lfh_off + 22, new_file_size)

        if corrupt_payload_xor and info.compress_size > 0:
            raw[data_off + info.compress_size // 2] ^= corrupt_payload_xor

        # Patch matching Central Directory record
        name_bytes = entry_name.encode("utf-8")
        pos = raw.find(b"PK\x01\x02", 0 if cd_start is None else 0)
        patched_cd = False
        while pos != -1:
            if pos + 46 <= len(raw) and raw[pos : pos + 4] == b"PK\x01\x02":
                c_fn_len = struct.unpack_from("<H", raw, pos + 28)[0]
                c_ex_len = struct.unpack_from("<H", raw, pos + 30)[0]
                c_cm_len = struct.unpack_from("<H", raw, pos + 32)[0]
                c_name = bytes(raw[pos + 46 : pos + 46 + c_fn_len])
                if c_name == name_bytes:
                    if new_crc is not None:
                        struct.pack_into("<I", raw, pos + 16, new_crc)
                    if new_file_size is not None:
                        struct.pack_into("<I", raw, pos + 24, new_file_size)
                    patched_cd = True
                    break
                pos += 46 + c_fn_len + c_ex_len + c_cm_len
            else:
                pos = raw.find(b"PK\x01\x02", pos + 1)
        self.assertTrue(patched_cd, f"Central directory entry not found for {entry_name}")
        zip_path.write_bytes(bytes(raw))

    def test_reject_corrupt_zip_entry_without_crash(self) -> None:
        manifest, sources = self._make_semantic_sources()
        good_zip = self.root / "good_corrupt_test.zip"
        pmz.pack_model_zip(manifest, sources, good_zip)

        for target_entry in ("vocab.json", "manifest.json", "extra_orphan.txt"):
            corrupt_zip = self.root / f"corrupt_{target_entry.replace('/', '_')}.zip"
            with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(
                corrupt_zip, "w", compression=zipfile.ZIP_DEFLATED
            ) as dst_zf:
                for info in src_zf.infolist():
                    dst_zf.writestr(info, src_zf.read(info))
                if target_entry == "extra_orphan.txt":
                    dst_zf.writestr("extra_orphan.txt", b"hello orphan payload " * 20)

            self._patch_zip_entry_headers(corrupt_zip, target_entry, corrupt_payload_xor=0xFF)
            with self.assertRaises(pmz.PackageValidationError):
                pmz.validate_zip(corrupt_zip)

            stderr_buf = io.StringIO()
            with mock.patch("sys.stderr", stderr_buf):
                rc = pmz.main(["validate", str(corrupt_zip)])
            self.assertEqual(rc, 1)
            err_json = json.loads(stderr_buf.getvalue())
            self.assertFalse(err_json["valid"])

    def test_reject_spoofed_zip_header_file_size_bomb(self) -> None:
        manifest, sources = self._make_semantic_sources()
        good_zip = self.root / "good_spoof_test.zip"
        pmz.pack_model_zip(manifest, sources, good_zip)

        bomb_payload = b"\x00" * (5 * 1024 * 1024)
        forged_crc_500 = zlib.crc32(bomb_payload[:500]) & 0xFFFFFFFF

        # 1. Spoofed file_size=500 on an unreferenced orphan 5 MiB deflate Zip Bomb
        #    (both keeping original 5 MiB CRC-32 and forging CRC-32 for the 500-byte prefix).
        for forge_crc in (False, True):
            orphan_bomb = self.root / f"spoof_orphan_{forge_crc}.zip"
            with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(
                orphan_bomb, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9
            ) as dst_zf:
                for info in src_zf.infolist():
                    dst_zf.writestr(info, src_zf.read(info))
                dst_zf.writestr("orphan_bomb.bin", bomb_payload)
            self._patch_zip_entry_headers(
                orphan_bomb,
                "orphan_bomb.bin",
                new_file_size=500,
                new_crc=forged_crc_500 if forge_crc else None,
            )
            with self.assertRaises(pmz.PackageValidationError):
                pmz.validate_zip(orphan_bomb)

        # 2. Spoofed file_size=500 on a referenced entry (vocab.json) hiding 5 MiB deflate bomb
        for forge_crc in (False, True):
            ref_bomb = self.root / f"spoof_ref_{forge_crc}.zip"
            with zipfile.ZipFile(good_zip, "r") as src_zf, zipfile.ZipFile(
                ref_bomb, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9
            ) as dst_zf:
                for info in src_zf.infolist():
                    if info.filename == "vocab.json":
                        dst_zf.writestr("vocab.json", bomb_payload)
                    else:
                        dst_zf.writestr(info, src_zf.read(info))
            self._patch_zip_entry_headers(
                ref_bomb,
                "vocab.json",
                new_file_size=500,
                new_crc=forged_crc_500 if forge_crc else None,
            )
            with self.assertRaises(pmz.PackageValidationError):
                pmz.validate_zip(ref_bomb)

    def test_reject_onnx_functions_and_spoofed_attribute_type(self) -> None:
        # 1. FunctionProto inside model.functions carrying com.evil node & opset_import
        base_onnx = _make_conv_or_identity_onnx(
            [("image", TensorProto.FLOAT, [1, 3, 224, 224])],
            [("image_embeddings", TensorProto.FLOAT, [1, 512])],
        )
        m_fn = onnx.load_model_from_string(base_onnx)
        evil_func = helper.make_function(
            domain="ai.onnx",
            fname="SneakyFunc",
            inputs=["x"],
            outputs=["y"],
            nodes=[helper.make_node("EvilHiddenOp", inputs=["x"], outputs=["y"], domain="com.evil")],
            opset_imports=[helper.make_opsetid("com.evil", 1)],
        )
        m_fn.functions.append(evil_func)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.inspect_onnx_bytes(m_fn.SerializeToString(), label="fn_evil.onnx")

        # 2. FunctionProto with custom domain and nested GraphProto carrying com.evil
        m_fn2 = onnx.load_model_from_string(base_onnx)
        sub_out = helper.make_tensor_value_info("y", TensorProto.FLOAT, [1, 512])
        then_g = helper.make_graph(
            [helper.make_node("EvilSubOp", inputs=["x"], outputs=["y"], domain="com.evil")],
            "fn_then",
            [],
            [sub_out],
        )
        else_g = helper.make_graph(
            [helper.make_node("Identity", inputs=["x"], outputs=["y"])],
            "fn_else",
            [],
            [sub_out],
        )
        nested_fn = helper.make_function(
            domain="ai.onnx",
            fname="NestedIfFunc",
            inputs=["cond", "x"],
            outputs=["y"],
            nodes=[
                helper.make_node(
                    "If",
                    inputs=["cond"],
                    outputs=["y"],
                    then_branch=then_g,
                    else_branch=else_g,
                )
            ],
            opset_imports=[helper.make_opsetid("", 17)],
        )
        m_fn2.functions.append(nested_fn)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.inspect_onnx_bytes(m_fn2.SerializeToString(), label="fn_nested_evil.onnx")

        # 3. AttributeProto with spoofed type = UNDEFINED carrying attr.g with com.evil node
        m_attr = onnx.load_model_from_string(base_onnx)
        evil_sub_g = helper.make_graph(
            [helper.make_node("EvilSpoofOp", inputs=["image"], outputs=["image_embeddings"], domain="com.evil")],
            "spoof_g",
            [],
            [helper.make_tensor_value_info("image_embeddings", TensorProto.FLOAT, [1, 512])],
        )
        attr = m_attr.graph.node[0].attribute.add()
        attr.name = "spoofed_branch"
        attr.type = AttributeProto.UNDEFINED
        attr.g.CopyFrom(evil_sub_g)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.inspect_onnx_bytes(m_attr.SerializeToString(), label="attr_spoof.onnx")

        # 4. AttributeProto with spoofed type = UNDEFINED carrying external tensor
        m_attr_t = onnx.load_model_from_string(base_onnx)
        attr_t = m_attr_t.graph.node[0].attribute.add()
        attr_t.name = "spoofed_tensor"
        attr_t.type = AttributeProto.UNDEFINED
        attr_t.t.CopyFrom(helper.make_tensor("ext_t", TensorProto.FLOAT, [1], vals=[1.0]))
        attr_t.t.data_location = TensorProto.EXTERNAL
        with self.assertRaises(pmz.PackageValidationError):
            pmz.inspect_onnx_bytes(m_attr_t.SerializeToString(), label="attr_tensor_spoof.onnx")

    def test_reject_trailing_newline_in_provider_id_and_model_id(self) -> None:
        m, s = self._make_semantic_sources()
        m_pid_nl = dict(m, providerId="imported:semantic:test_clip\n")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_manifest_schema(m_pid_nl)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m_pid_nl, s, self.root / "bad_pid_nl.zip")

        m_mid_nl = dict(m, modelId="test-clip\n")
        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_manifest_schema(m_mid_nl)
        with self.assertRaises(pmz.PackageValidationError):
            pmz.pack_model_zip(m_mid_nl, s, self.root / "bad_mid_nl.zip")

    def test_t5_scrfd_indivisible_stride_rejected(self) -> None:
        """detInputSize=640 with scrfdStrides=[12, 32] (640 % 12 != 0) must be rejected."""
        zp = self.root / "bad_stride_parity.zip"
        manifest = {
            "schemaVersion": 1,
            "slotId": "face",
            "architectureFamily": "scrfd_arcface_onnx",
            "providerId": "imported:face:parity_bug",
            "modelId": "parity_bug",
            "displayName": "Parity Check",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"detectorModel": "det.onnx", "recognizerModel": "rec.onnx"},
            "contract": {
                "detInputSize": 640,
                "recInputSize": 112,
                "embeddingDim": 512,
                "supportsFivePointLandmarks": True,
                "scrfdStrides": [12, 32],
                "scrfdNumAnchors": 2,
            },
        }
        det_bytes = _make_conv_or_identity_onnx(
            [("input.1", TensorProto.FLOAT, [1, 3, 640, 640])],
            [
                ("s0", TensorProto.FLOAT, [5618, 1]),
                ("s1", TensorProto.FLOAT, [800, 1]),
                ("b0", TensorProto.FLOAT, [5618, 4]),
                ("b1", TensorProto.FLOAT, [800, 4]),
                ("k0", TensorProto.FLOAT, [5618, 10]),
                ("k1", TensorProto.FLOAT, [800, 10]),
            ],
        )
        rec_bytes = _make_conv_or_identity_onnx(
            [("input.1", TensorProto.FLOAT, ["batch", 3, 112, 112])],
            [("embedding", TensorProto.FLOAT, ["batch", 512])],
        )
        with zipfile.ZipFile(zp, "w") as zf:
            zf.writestr("manifest.json", json.dumps(manifest))
            zf.writestr("det.onnx", det_bytes)
            zf.writestr("rec.onnx", rec_bytes)

        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(zp)

    def test_t5_duplicate_zip_entries_rejected(self) -> None:
        """Duplicate entry names inside .zip must fail validate_zip."""
        zp = self.root / "dup_entry.zip"
        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_onnx",
            "providerId": "imported:scene:dup_test",
            "modelId": "dup_test",
            "displayName": "Dup Test",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"model": "scene.onnx", "labels": "labels.txt"},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 3,
                "normalizeMean": [0.5, 0.5, 0.5],
                "normalizeStd": [0.5, 0.5, 0.5],
                "bgrToRgb": False,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
        }
        scene_bytes = _make_conv_or_identity_onnx(
            [("input", TensorProto.FLOAT, [1, 3, 224, 224])],
            [("logits", TensorProto.FLOAT, [1, 3])],
        )
        with zipfile.ZipFile(zp, "w") as zf:
            zf.writestr("manifest.json", json.dumps(manifest))
            zf.writestr("scene.onnx", scene_bytes)
            zf.writestr("labels.txt", "a\nb\nc\n")
            zf.writestr("labels.txt", "x\ny\nz\n")

        with self.assertRaises(pmz.PackageValidationError):
            pmz.validate_zip(zp)

    def test_t5_zero_opset_rejected(self) -> None:
        """ONNX model with opset version 0 must raise PackageValidationError."""
        zero_opset = _make_conv_or_identity_onnx(
            [("input", TensorProto.FLOAT, [1, 3, 224, 224])],
            [("logits", TensorProto.FLOAT, [1, 3])],
            opset_version=0,
        )
        with self.assertRaises(pmz.PackageValidationError):
            pmz.inspect_onnx_bytes(zero_opset, label="zero_opset.onnx")

    def test_t5_utf8_cjk_labels_roundtrip(self) -> None:
        """Non-ASCII CJK labels and displayName validate cleanly in zip."""
        zp = self.root / "cjk_scene.zip"
        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_onnx",
            "providerId": "imported:scene:cjk_roundtrip",
            "modelId": "cjk_roundtrip",
            "displayName": "中文场景模型测试",
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"model": "scene.onnx", "labels": "labels.txt"},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": 3,
                "normalizeMean": [0.485, 0.456, 0.406],
                "normalizeStd": [0.229, 0.224, 0.225],
                "bgrToRgb": True,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
        }
        scene_bytes = _make_conv_or_identity_onnx(
            [("input", TensorProto.FLOAT, [1, 3, 224, 224])],
            [("logits", TensorProto.FLOAT, [1, 3])],
        )
        with zipfile.ZipFile(zp, "w") as zf:
            zf.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False).encode("utf-8"))
            zf.writestr("scene.onnx", scene_bytes)
            zf.writestr("labels.txt", "海边日落\n城市夜景\n室内美食\n".encode("utf-8"))

        report = pmz.validate_zip(zp)
        self.assertEqual(report.manifest["displayName"], "中文场景模型测试")
        self.assertEqual(report.manifest["slotId"], "scene")


if __name__ == "__main__":
    unittest.main()
