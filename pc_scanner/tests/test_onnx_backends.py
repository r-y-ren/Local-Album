"""Unit tests for 100% offline local ONNX Runtime backend helpers & discovery."""

from __future__ import annotations

import json
import sys
import zipfile
from pathlib import Path

import numpy as np

from localalbum_scanner.onnx_backends import (
    ARCFACE_DST_112,
    ClipOnnxSemanticBackend,
    PpOcrDbCtcOnnxBackend,
    SenseVoiceVadOnnxAsrBackend,
    _crop_db_regions,
    _default_wd_tag_translations_path,
    compute_sensevoice_fbank_lfr,
    ctc_decode,
    decode_scrfd_outputs,
    decode_sensevoice_ctc,
    decode_wd_tagger_probs,
    discover_model_packages,
    estimate_similarity_transform,
    list_all_model_packages,
    load_local_onnx_backends,
    merge_vad_frame_probs,
    parse_kaldi_am_mvn,
    parse_onnx_metadata_cmvn,
    parse_sensevoice_tokens,
    parse_tag_translations_csv,
    parse_wd_tags_csv,
    scrfd_nms,
    select_execution_providers,
)


def _write_pkg_zip(path: Path, manifest: dict) -> None:
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("manifest.json", json.dumps(manifest))


def test_select_execution_providers_prefers_requested_with_cpu_fallback() -> None:
    assert select_execution_providers("cuda", ["CUDAExecutionProvider", "CPUExecutionProvider"]) == [
        "CUDAExecutionProvider",
        "CPUExecutionProvider",
    ]
    assert select_execution_providers("cuda", ["CPUExecutionProvider"]) == ["CPUExecutionProvider"]
    assert select_execution_providers("mps", ["CoreMLExecutionProvider", "CPUExecutionProvider"]) == [
        "CoreMLExecutionProvider",
        "CPUExecutionProvider",
    ]
    assert select_execution_providers("cpu", ["CUDAExecutionProvider", "CPUExecutionProvider"]) == [
        "CPUExecutionProvider"
    ]


def test_discover_model_packages_skips_tflite_and_picks_largest_semantic(tmp_path: Path) -> None:
    _write_pkg_zip(
        tmp_path / "clip-b16.zip",
        {
            "slotId": "semantic",
            "architectureFamily": "clip_dual_encoder_onnx",
            "runtime": "onnx",
            "providerId": "imported:semantic:eva02_b16",
            "modelId": "eva02-clip-b16-224",
            "modelVersion": 1,
            "contract": {"embeddingDim": 512, "imageSize": 224},
        },
    )
    _write_pkg_zip(
        tmp_path / "clip-l14.zip",
        {
            "slotId": "semantic",
            "architectureFamily": "clip_dual_encoder_onnx",
            "runtime": "onnx",
            "providerId": "imported:semantic:eva02_l14",
            "modelId": "eva02-clip-l14-336",
            "modelVersion": 5,
            "contract": {"embeddingDim": 768, "imageSize": 336},
        },
    )
    _write_pkg_zip(
        tmp_path / "mobilenet.zip",
        {
            "slotId": "scene",
            "architectureFamily": "image_classifier_tflite",
            "runtime": "tflite",
            "providerId": "imported:scene:mobilenet",
            "modelId": "mobilenet-v3-large",
            "modelVersion": 1,
        },
    )
    _write_pkg_zip(
        tmp_path / "face.zip",
        {
            "slotId": "face",
            "architectureFamily": "scrfd_arcface_onnx",
            "runtime": "onnx",
            "providerId": "imported:face:buffalo_l",
            "modelId": "insightface-buffalo-l",
            "modelVersion": 1,
        },
    )

    selected, skipped = discover_model_packages(tmp_path)
    assert set(selected.keys()) == {"semantic", "face"}
    assert selected["semantic"].model_id == "eva02-clip-l14-336"
    skipped_names = {s["package"] for s in skipped}
    assert "mobilenet.zip" in skipped_names
    assert "clip-b16.zip" in skipped_names

    # Explicit preference overrides default largest-dim selection
    selected_pref, _ = discover_model_packages(tmp_path, semantic_model="eva02-clip-b16-224")
    assert selected_pref["semantic"].model_id == "eva02-clip-b16-224"


def test_ctc_decode_matches_android_blank_collapse_and_space() -> None:
    char_dict = ["你", "好", "A"]
    # Class layout: 0=blank, 1='你', 2='好', 3='A', 4=' ' (trailing space)
    seq = [0, 1, 1, 0, 2, 4, 3, 3, 0]
    logits = np.zeros((len(seq), 5), dtype=np.float32)
    for t, c in enumerate(seq):
        logits[t, c] = 0.9
    text, conf = ctc_decode(logits, char_dict, blank_index=0)
    assert text == "你好 A"
    assert 0.89 <= conf <= 0.91


def test_scrfd_nms_and_decode_single_face_with_keypoints() -> None:
    # Single stride=16 on 32x32 input -> 2x2 grid * 1 anchor = 4 cells
    scores = np.array([[0.1], [0.92], [0.2], [0.85]], dtype=np.float32)
    # Cell 1 is at (x=16, y=0); bbox deltas in stride units
    bboxes = np.zeros((4, 4), dtype=np.float32)
    bboxes[1] = [0.5, 0.0, 0.5, 1.0]  # -> [8, 0, 24, 16]
    bboxes[3] = [0.5, 0.5, 0.5, 0.5]  # cell (16,16) -> [8, 8, 24, 24]
    kps = np.zeros((4, 10), dtype=np.float32)
    decoded = decode_scrfd_outputs(
        [scores, bboxes, kps],
        input_size=32,
        strides=(16,),
        num_anchors=1,
        det_scale=0.5,
        orig_width=64,
        orig_height=64,
        conf_threshold=0.5,
        nms_threshold=0.5,
    )
    assert len(decoded) == 2
    box0, score0, kp0 = decoded[0]
    assert score0 > 0.9
    assert np.allclose(box0, [16.0, 0.0, 48.0, 32.0], atol=1e-4)
    assert kp0 is not None and kp0.shape == (5, 2)

    # Identical overlapping boxes collapse to 1
    dup = np.array([[10, 10, 50, 50], [11, 11, 50, 50]], dtype=np.float32)
    assert scrfd_nms(dup, np.array([0.9, 0.8], dtype=np.float32), iou_threshold=0.4) == [0]


def test_estimate_similarity_transform_recovers_scale_rotation_translation() -> None:
    theta = np.deg2rad(15.0)
    scale = 2.0
    rot = np.array([[np.cos(theta), -np.sin(theta)], [np.sin(theta), np.cos(theta)]], dtype=np.float32)
    shift = np.array([40.0, -12.0], dtype=np.float32)
    src = (ARCFACE_DST_112 @ rot.T) * scale + shift
    mat = estimate_similarity_transform(src, ARCFACE_DST_112)
    ones = np.ones((5, 1), dtype=np.float32)
    mapped = np.hstack([src, ones]) @ mat.T
    assert np.allclose(mapped, ARCFACE_DST_112, atol=1e-3)


def test_load_local_onnx_backends_never_attaches_vlm_and_handles_missing_ort(
    tmp_path: Path, monkeypatch
) -> None:
    monkeypatch.setitem(sys.modules, "onnxruntime", None)
    bundle = load_local_onnx_backends(tmp_path, device="cpu")
    assert bundle.backends.semantic is None
    assert bundle.backends.face is None
    assert bundle.backends.ocr is None
    assert bundle.backends.vlm is None
    assert any("onnxruntime" in s["reason"] for s in bundle.skipped)


def test_wd_tagger_csv_translations_and_decode() -> None:
    tags_csv = (
        "tag_id,name,category,count\n"
        "0,general,9,1000\n"
        "1,explicit,9,200\n"
        "2,1girl,0,5000\n"
        "3,long_hair,0,4000\n"
        "4,hatsune_miku,4,3000\n"
        "5,blue_sky,0,1500\n"
    )
    zh_csv = (
        "en_tag,zh_tag\n"
        "1girl,单人女性|女孩\n"
        "long_hair,长发\n"
        "hatsune_miku,初音未来\n"
    )
    tags = parse_wd_tags_csv(tags_csv)
    assert len(tags) == 6
    trans = parse_tag_translations_csv(zh_csv)
    probs = np.array([0.1, 0.91, 0.95, 0.62, 0.89, 0.20], dtype=np.float32)
    res = decode_wd_tagger_probs(
        probs,
        tags,
        general_threshold=0.35,
        character_threshold=0.85,
        translations=trans,
    )
    assert "rating:explicit" in res.labels
    assert "成人限制" in res.labels
    assert "hatsune miku" in res.labels
    assert "初音未来" in res.labels
    assert "1girl" in res.labels
    assert "单人女性" in res.labels
    assert "女孩" in res.labels
    assert "long hair" in res.labels
    assert "长发" in res.labels
    assert "blue sky" not in res.labels
    assert res.media_domain == "illustration"
    assert res.confidence >= 0.94

    # Auto-sigmoid when raw logits outside [0, 1]
    logits = np.array([-3.0, 3.0, 4.0, -2.0, -4.0, -5.0], dtype=np.float32)
    res_sig = decode_wd_tagger_probs(logits, tags, general_threshold=0.5, character_threshold=0.8)
    assert "1girl" in res_sig.labels
    assert "long hair" not in res_sig.labels


def test_sensevoice_fbank_lfr_mvn_tokens_ctc_and_vad() -> None:
    sr = 16000
    t = np.linspace(0.0, 0.5, sr // 2, endpoint=False, dtype=np.float32)
    wave_sig = 0.25 * np.sin(2.0 * np.pi * 440.0 * t)
    mvn_txt = (
        "<Nnet>\n"
        "<AddShift> 560 560\n<LearnRateCoef> 0 [ " + " ".join(["0.0"] * 560) + " ]\n"
        "<Rescale> 560 560\n<LearnRateCoef> 0 [ " + " ".join(["1.0"] * 560) + " ]\n"
        "</Nnet>\n"
    )
    parsed_mvn = parse_kaldi_am_mvn(mvn_txt)
    assert parsed_mvn is not None
    means, scales = parsed_mvn
    lfr = compute_sensevoice_fbank_lfr(wave_sig, cmvn_means=means, cmvn_vars=scales)
    assert lfr.ndim == 2 and lfr.shape[1] == 560 and lfr.shape[0] > 0
    assert np.all(np.isfinite(lfr))

    tokens = parse_sensevoice_tokens(
        "<blk> 0\n<|zh|> 1\n<|NEUTRAL|> 2\n<|Speech|> 3\n<|withitn|> 4\n你 5\n好 6\n▁world 7\n"
    )
    seq = [1, 2, 3, 4, 0, 5, 5, 0, 6, 7, 0]
    logits = np.full((len(seq), len(tokens)), -10.0, dtype=np.float32)
    for ti, ci in enumerate(seq):
        logits[ti, ci] = 5.0
    assert decode_sensevoice_ctc(logits, tokens, blank_id=0) == "你好 world"

    # VAD probabilities: 1s speech, 0.6s silence, 0.1s blip (ignored), 0.5s speech
    probs = [0.9] * 32 + [0.05] * 20 + [0.9] * 3 + [0.05] * 20 + [0.85] * 16
    spans = merge_vad_frame_probs(
        probs,
        window_ms=32.0,
        total_duration_ms=int(len(probs) * 32),
        threshold=0.5,
        min_speech_ms=250,
        min_silence_ms=350,
        speech_pad_ms=64,
        max_segment_ms=2000,
    )
    assert len(spans) == 2
    assert spans[0][0] == 0 and spans[0][1] >= 900
    assert spans[1][0] > spans[0][1]


def test_discover_prefers_tagger_supports_asr_disable_and_console_hot_reload(tmp_path: Path) -> None:
    _write_pkg_zip(
        tmp_path / "cls.zip",
        {
            "slotId": "scene",
            "architectureFamily": "image_classifier_onnx",
            "runtime": "onnx",
            "providerId": "imported:scene:basic",
            "modelId": "basic-cls",
            "modelVersion": 2,
        },
    )
    _write_pkg_zip(
        tmp_path / "wd.zip",
        {
            "slotId": "scene",
            "architectureFamily": "multilabel_tagger_onnx",
            "runtime": "onnx",
            "providerId": "imported:scene:wd_v3",
            "modelId": "wd-eva02-large-tagger-v3",
            "modelVersion": 1,
        },
    )
    _write_pkg_zip(
        tmp_path / "sv.zip",
        {
            "slotId": "asr",
            "architectureFamily": "sensevoice_vad_onnx",
            "runtime": "onnx",
            "providerId": "imported:asr:sensevoice",
            "modelId": "sensevoice-small-vad",
            "modelVersion": 1,
        },
    )
    _write_pkg_zip(
        tmp_path / "companion_only.zip",
        {
            "schemaVersion": 2,
            "slotId": "semantic",
            "mode": "text_only_companion",
            "architectureFamily": "clip_dual_encoder_onnx",
            "runtime": "onnx",
            "providerId": "imported:semantic:comp",
            "modelId": "comp-only",
            "modelVersion": 1,
        },
    )

    listed = list_all_model_packages(tmp_path)
    assert len(listed) == 4
    by_id = {p["modelId"]: p for p in listed}
    assert by_id["comp-only"]["supported"] is False
    assert by_id["wd-eva02-large-tagger-v3"]["supported"] is True
    assert by_id["sensevoice-small-vad"]["supported"] is True

    selected, _ = discover_model_packages(tmp_path)
    assert selected["scene"].model_id == "wd-eva02-large-tagger-v3"
    assert selected["asr"].model_id == "sensevoice-small-vad"
    assert "semantic" not in selected

    selected_disabled, _ = discover_model_packages(
        tmp_path,
        selected_models={"core:scene": "basic-cls"},
        disabled_slots={"video:asr"},
    )
    assert selected_disabled["scene"].model_id == "basic-cls"
    assert "asr" not in selected_disabled

    # Verify WebConsoleService model-packages & reload routes and offline-only HTML
    from localalbum_scanner.lan_server import LocalTestClient
    from localalbum_scanner.web_app import WebConsoleService, create_console_router

    reloaded_cfgs: list[dict] = []

    def _fake_reload(cfg: dict) -> dict:
        reloaded_cfgs.append(cfg)
        return {"modelDir": str(tmp_path), "loaded": [{"slot": "video:asr", "modelId": "sensevoice-small-vad"}], "skipped": [], "availableProviders": ["CPUExecutionProvider"]}

    svc = WebConsoleService(on_models_reload=_fake_reload, initial_model_dir=str(tmp_path))
    with LocalTestClient(create_console_router(svc)) as client:
        html = client.get("/").text
        assert "LocalAlbum PC Companion" in html
        assert "vlm-key" not in html
        assert "vlm-url" not in html
        pkgs_resp = client.get("/api/console/model-packages")
        assert pkgs_resp.status_code == 200
        assert pkgs_resp.json()["offlineOnly"] is True
        assert len(pkgs_resp.json()["packages"]) == 4

        rel_resp = client.post(
            "/api/console/models/reload",
            json={
                "device": "cuda",
                "modelDir": str(tmp_path),
                "slots": {"core:scene": {"enabled": True, "modelId": "wd-eva02-large-tagger-v3"}},
                "asr": {"enabled": True, "model": "sensevoice-small-vad"},
            },
        )
        assert rel_resp.status_code == 200
        body = rel_resp.json()
        assert body["reloaded"] is True
        assert body["offlineOnly"] is True
        assert len(reloaded_cfgs) == 1
        assert reloaded_cfgs[0]["device"] == "cuda"
        assert reloaded_cfgs[0]["slots"]["core:scene"]["modelId"] == "wd-eva02-large-tagger-v3"


def test_lossless_unigram_vocab_pruning_and_packager(tmp_path: Path) -> None:
    import importlib.util

    script_path = Path(__file__).resolve().parents[2] / "scripts" / "export_pc_model_suite.py"
    spec = importlib.util.spec_from_file_location("export_pc_model_suite", script_path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    orig_vocab = [
        ["<s>", 0.0],
        ["<pad>", 0.0],
        ["</s>", 0.0],
        ["<unk>", 0.0],
        ["▁hello", -1.2],
        ["▁世界", -1.5],
        ["こんにちは", -2.0],
        ["カタカナ", -2.1],
        ["مرحبا", -2.5],       # Arabic -> pruned
        ["สวัสดี", -2.6],      # Thai -> pruned
        ["привет", -2.7],      # Cyrillic -> pruned
        ["नमस्ते", -2.8],       # Devanagari -> pruned
        ["<0xE4>", -5.0],      # byte fallback -> kept
        ["<mask>", 0.0],       # special -> kept
    ]
    tok_json = {
        "added_tokens": [
            {"id": 0, "content": "<s>", "special": True},
            {"id": 1, "content": "<pad>", "special": True},
            {"id": 2, "content": "</s>", "special": True},
            {"id": 3, "content": "<unk>", "special": True},
            {"id": 13, "content": "<mask>", "special": True},
        ],
        "post_processor": {
            "type": "TemplateProcessing",
            "special_tokens": {
                "<s>": {"id": "<s>", "ids": [0], "tokens": ["<s>"]},
                "</s>": {"id": "</s>", "ids": [2], "tokens": ["</s>"]},
            },
        },
        "model": {"type": "Unigram", "unk_id": 3, "vocab": orig_vocab},
    }
    rng = np.random.default_rng(42)
    weights = rng.standard_normal((len(orig_vocab), 8), dtype=np.float32)

    pruned_tok, kept_ids, stats = mod.prune_unigram_tokenizer_json(tok_json)
    pruned_w = mod.slice_embedding_matrix(weights, kept_ids)

    assert stats["originalVocabSize"] == 14
    assert stats["prunedVocabSize"] == 10
    assert stats["removedTokens"] == 4
    kept_pieces = [p[0] for p in pruned_tok["model"]["vocab"]]
    assert kept_pieces[:4] == ["<s>", "<pad>", "</s>", "<unk>"]
    assert "▁hello" in kept_pieces and "▁世界" in kept_pieces
    assert "こんにちは" in kept_pieces and "カタカナ" in kept_pieces
    assert "<0xE4>" in kept_pieces and "<mask>" in kept_pieces
    assert "مرحبا" not in kept_pieces and "สวัสดี" not in kept_pieces
    # Special token <mask> remapped from old id 13 -> new id 9
    mask_entry = [a for a in pruned_tok["added_tokens"] if a["content"] == "<mask>"][0]
    assert mask_entry["id"] == kept_pieces.index("<mask>")
    # Bit-for-bit lossless retention of every kept embedding vector
    for new_i, old_i in enumerate(kept_ids):
        assert np.array_equal(pruned_w[new_i], weights[old_i])

    # Smoke-test offline packaging subcommands (`wd-tagger`, `antelopev2`, `sensevoice`)
    out_dir = tmp_path / "out"
    wd_src = tmp_path / "wd_src"
    wd_src.mkdir()
    (wd_src / "model.onnx").write_bytes(b"fake-onnx")
    (wd_src / "selected_tags.csv").write_text("tag_id,name,category,count\n0,1girl,0,100\n", encoding="utf-8")
    zh = tmp_path / "zh.csv"
    zh.write_text("en_tag,zh_tag\n1girl,女孩\n", encoding="utf-8")
    assert mod.main(["--out-dir", str(out_dir), "wd-tagger", "--src-dir", str(wd_src), "--zh-csv", str(zh)]) == 0
    assert (out_dir / "wd-eva02-large-tagger-v3.zip").is_file()

    ant_src = tmp_path / "ant_src"
    ant_src.mkdir()
    (ant_src / "scrfd_10g_bnkps.onnx").write_bytes(b"det")
    (ant_src / "glintr100.onnx").write_bytes(b"rec")
    assert mod.main(["--out-dir", str(out_dir), "antelopev2", "--src-dir", str(ant_src)]) == 0
    assert (out_dir / "insightface-antelopev2.zip").is_file()

    sv_src = tmp_path / "sv_src"
    sv_src.mkdir()
    (sv_src / "model.int8.onnx").write_bytes(b"asr")
    (sv_src / "tokens.txt").write_text("<blk> 0\n你 1\n", encoding="utf-8")
    (sv_src / "silero_vad.onnx").write_bytes(b"vad")
    assert mod.main(["--out-dir", str(out_dir), "sensevoice", "--src-dir", str(sv_src)]) == 0
    assert (out_dir / "sensevoice-small-vad.zip").is_file()

    listed_out = {p["modelId"]: p for p in list_all_model_packages(out_dir)}
    assert listed_out["wd-eva02-large-tagger-v3"]["supported"] is True
    assert listed_out["insightface-antelopev2"]["supported"] is True
    assert listed_out["sensevoice-small-vad"]["supported"] is True

    # Test --download + --hf-endpoint paths via monkeypatched _hf_download
    dl_calls: list[tuple[str, str]] = []

    def _fake_hf_download(repo_id: str, filename: str, local_dir: Path) -> Path:
        dl_calls.append((repo_id, filename))
        dest = local_dir / filename
        dest.parent.mkdir(parents=True, exist_ok=True)
        if filename.endswith(".csv"):
            dest.write_text("tag_id,name,category,count\n0,1girl,0,100\n", encoding="utf-8")
        elif filename.endswith("tokens.txt"):
            dest.write_text("<blk> 0\n你 1\n", encoding="utf-8")
        else:
            dest.write_bytes(b"fake-onnx")
        return dest

    old_dl = mod._hf_download
    mod._hf_download = _fake_hf_download
    try:
        dl_out = tmp_path / "dl_pkgs"
        assert mod.main(["--out-dir", str(dl_out), "--hf-endpoint", "https://hf-mirror.com", "antelopev2", "--download"]) == 0
        assert mod.main(["--out-dir", str(dl_out), "sensevoice", "--download"]) == 0
        assert (dl_out / "insightface-antelopev2.zip").is_file()
        assert (dl_out / "sensevoice-small-vad.zip").is_file()
        assert any(r == "immich-app/antelopev2" and f == "detection/model.onnx" for r, f in dl_calls)
        assert any(r == "onnx-community/silero-vad" and f == "onnx/model.onnx" for r, f in dl_calls)
    finally:
        mod._hf_download = old_dl


def test_phone_ignore_sync_fs_picker_nomedia_progress_and_launcher(tmp_path: Path) -> None:
    import importlib.util
    from PIL import Image

    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.lan_server import LanUpgradeService, LocalTestClient
    from localalbum_scanner.web_app import WebConsoleService, create_combined_router

    lan_svc = LanUpgradeService()
    console_svc = WebConsoleService()
    router = create_combined_router(lan_svc, console_svc)

    # Create sample directory with media + csv + subdir (picker must NEVER list media!)
    pick_root = tmp_path / "picker"
    sub_lib = pick_root / "MyT7"
    (sub_lib / ".localalbum").mkdir(parents=True)
    (sub_lib / ".localalbum" / "library.json").write_text("{}", encoding="utf-8")
    (pick_root / "secret_photo.jpg").write_bytes(b"\xff\xd8\xff\xd9")
    (pick_root / "tags_zh.csv").write_text("en,zh\ncat,猫\n", encoding="utf-8")

    with LocalTestClient(router) as client:
        # HTML offline privacy guard + updated console markers
        html = client.get("/").text
        assert "LocalAlbum PC Companion" in html
        assert "vlm-key" not in html
        assert "vlm-url" not in html
        assert "API Key" not in html

        # 1) Phone ignore-rule sync over LAN endpoint
        init_rules = client.get("/api/console/ignore-rules").json()
        assert init_rules["source"] == "phone_default"
        assert init_rules["respectNomedia"] is True
        assert init_rules["followPhoneRules"] is True

        sync_resp = client.put(
            "/api/lan/v1/ignore-rules",
            json={
                "deviceName": "PLC110",
                "respectNomedia": True,
                "ignoreDirNames": [".thumbnails", "Cache"],
                "ignorePatterns": ["^IMG_TMP_", "[invalid_regex"],
            },
        )
        assert sync_resp.status_code == 200
        synced = client.get("/api/console/ignore-rules").json()
        assert synced["source"] == "phone_sync"
        assert synced["phoneDeviceName"] == "PLC110"
        assert synced["ignorePatterns"] == ["^IMG_TMP_"]

        # Disable followPhoneRules and customize -> phone sync keeps snapshot without overwriting
        client.put(
            "/api/console/ignore-rules",
            json={"followPhoneRules": False, "ignorePatterns": ["^CUSTOM_"]},
        )
        r2 = client.put(
            "/api/lan/v1/ignore-rules",
            json={"deviceName": "PLC110", "ignorePatterns": ["^PHONE_V2_"]},
        ).json()
        assert r2["applied"] is False
        assert client.get("/api/console/ignore-rules").json()["ignorePatterns"] == ["^CUSTOM_"]

        # Reset restores latest phone snapshot and re-enables followPhoneRules
        reset = client.post("/api/console/ignore-rules/reset", json={"preferSynced": True}).json()
        assert reset["source"] == "phone_sync"
        assert reset["followPhoneRules"] is True
        assert reset["ignorePatterns"] == ["^PHONE_V2_"]

        # 2) Visual directory picker NEVER lists images/videos
        roots_resp = client.get("/api/console/fs/roots")
        assert roots_resp.status_code == 200
        dirs_only = client.get(f"/api/console/fs/dirs?path={pick_root}").json()
        names_only = [e["name"] for e in dirs_only["entries"]]
        assert names_only == ["MyT7"]
        assert dirs_only["entries"][0]["hasLocalAlbum"] is True

        with_csv = client.get(f"/api/console/fs/dirs?path={pick_root}&includeCsv=1").json()
        names_csv = [e["name"] for e in with_csv["entries"]]
        assert "MyT7" in names_csv and "tags_zh.csv" in names_csv
        assert "secret_photo.jpg" not in names_csv

        # 3) Live LAN telemetry attached to /api/console/progress + reset
        img_buf = tmp_path / "tiny.png"
        Image.new("RGB", (8, 8), (12, 34, 56)).save(img_buf)
        up = client.post(
            "/api/lan/v1/upgrade/image",
            files={"file": ("tiny.png", img_buf.read_bytes(), "image/png")},
        )
        assert up.status_code == 200
        prog = client.get("/api/console/progress").json()
        assert prog["lanActivity"]["imagesCompleted"] == 1
        assert prog["lanActivity"]["activeUploadSessions"] == 0
        rst = client.post("/api/console/lan-stats/reset").json()
        assert rst["lanActivity"]["imagesCompleted"] == 0

    # 4) .nomedia auto-detection & detailed stage callbacks in run_scan_command
    scan_root = tmp_path / "scan_lib"
    (scan_root / "keep").mkdir(parents=True)
    (scan_root / "hidden_nm").mkdir(parents=True)
    (scan_root / "hidden_nm" / ".nomedia").write_bytes(b"")
    Image.new("RGB", (16, 16), (255, 0, 0)).save(scan_root / "keep" / "ok.jpg")
    Image.new("RGB", (16, 16), (0, 255, 0)).save(scan_root / "hidden_nm" / "skip.jpg")
    Image.new("RGB", (16, 16), (0, 0, 255)).save(scan_root / "keep" / "TMP_skip.jpg")

    emitted: list[dict] = []
    summary = run_scan_command(
        scan_root,
        mode="full",
        ignore_patterns=["^TMP_"],
        respect_nomedia=True,
        detail_callback=lambda f, p, t, s, d: emitted.append({"stage": s, **d}),
    )
    assert summary["mediaCount"] == 1
    assert any(e.get("ignoredByNomedia") == 1 and e.get("ignoredByRule") == 1 for e in emitted)
    assert any(e["stage"] == "publish" and e.get("stages") for e in emitted)

    # 5) Root one-line launcher LocalAlbum.py option resolution
    launcher_path = Path(__file__).resolve().parents[2] / "LocalAlbum.py"
    spec = importlib.util.spec_from_file_location("localalbum_launcher", launcher_path)
    assert spec is not None and spec.loader is not None
    lmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(lmod)
    parsed = lmod._build_parser().parse_args(["--no-browser", "--config", str(tmp_path / "cfg.json")])
    opts = lmod.resolve_launch_options(parsed)
    assert opts["device"] in ("cpu", "cuda", "directml", "mps")
    assert opts["static_dir"].is_dir()


def test_lan_client_status_reporting_feeds_unified_console_progress(tmp_path: Path) -> None:
    from PIL import Image

    from localalbum_scanner.lan_server import LanUpgradeService, LocalTestClient
    from localalbum_scanner.pipeline import OcrResult, PipelineBackends
    from localalbum_scanner.web_app import WebConsoleService, create_combined_router

    class _MiniOcrBackend:
        provider_id = "pc:ocr:test"
        model_id = "test-ocr"
        model_version = 1

        def recognize_text(self, image_paths: list[Path]) -> list[OcrResult]:
            return [OcrResult(text="OK", regions=["OK"], confidence=0.95) for _ in image_paths]

    lan_svc = LanUpgradeService(backends=PipelineBackends(ocr=_MiniOcrBackend()))
    console_svc = WebConsoleService()
    router = create_combined_router(lan_svc, console_svc)

    with LocalTestClient(router) as client:
        # 1) Start session with device totals -> console lanActivity switches to active & shows counts
        r1 = client.post(
            "/api/lan/v1/upgrade/status",
            json={
                "phase": "start",
                "deviceName": "PLC110",
                "clientTotal": 10,
                "clientImagesTotal": 8,
                "clientVideosTotal": 2,
                "phaseLabel": "开始手机 AI 升级",
            },
        )
        assert r1.status_code == 200
        a1 = r1.json()
        assert a1["active"] is True
        assert a1["status"] == "running"
        assert a1["deviceName"] == "PLC110"
        assert a1["clientTotal"] == 10
        assert a1["imageTotal"] == 8
        assert a1["videoTotal"] == 2

        # 2) Companion download byte progress advances overall progress during download
        r2 = client.post(
            "/api/lan/v1/upgrade/status",
            json={
                "phase": "sync_companion",
                "companionBytesRead": 400 * 1024 * 1024,
                "companionBytesTotal": 800 * 1024 * 1024,
                "phaseLabel": "下载文本伴侣包 400 / 800 MB",
            },
        )
        assert r2.status_code == 200
        a2 = r2.json()
        assert a2["jobPhase"] == "sync_companion"
        assert 0.05 < a2["progress"] < 0.25
        comp_stage = next(s for s in a2["stages"] if s["id"] == "companion")
        assert comp_stage["status"] == "active"
        assert comp_stage["completed"] == 400.0
        assert comp_stage["total"] == 800.0

        # 3) Process an image -> image timing + cross-batch count reflected on /api/console/progress
        img_buf = tmp_path / "sample.png"
        Image.new("RGB", (8, 8), (120, 45, 200)).save(img_buf)
        up = client.post(
            "/api/lan/v1/upgrade/image",
            files={"file": ("sample.png", img_buf.read_bytes(), "image/png")},
            data={
                "clientTotal": "10",
                "clientCompleted": "1",
                "clientImagesTotal": "8",
                "clientVideosTotal": "2",
                "deviceName": "PLC110",
            },
        )
        assert up.status_code == 200
        prog = client.get("/api/console/progress").json()
        lan = prog["lanActivity"]
        assert lan["processedCount"] == 1
        assert lan["totalCount"] == 10
        assert abs(lan["progress"] - 0.1) < 1e-4
        assert any(s["id"] == "core:ocr" and s["completed"] == 1 for s in lan["stages"])

        # 4) Complete notification marks hero state completed cleanly
        r4 = client.post(
            "/api/lan/v1/upgrade/status",
            json={
                "phase": "completed",
                "status": "completed",
                "clientTotal": 10,
                "clientCompleted": 10,
                "clientImagesCompleted": 8,
                "clientVideosCompleted": 2,
                "phaseLabel": "全部升级完成",
            },
        )
        assert r4.status_code == 200
        a4 = r4.json()
        assert a4["active"] is False
        assert a4["status"] == "completed"
        assert a4["progress"] == 1.0

    # Ensure UI includes unified switcher & preserves SSE markers
    static_dir = Path(__file__).resolve().parents[1] / "web" / "static"
    html_text = (static_dir / "index.html").read_text(encoding="utf-8")
    js_text = (static_dir / "app.js").read_text(encoding="utf-8")
    assert 'data-progress-source="lan"' in html_text
    assert 'addEventListener("progress"' in js_text
    assert "resolveProgressSource" in js_text
    assert "syncProgressUi(state.lastProgressSnap)" in js_text


def test_clip_backend_builds_cached_text_companion_preferring_companion_text_model(
    tmp_path: Path,
) -> None:
    from localalbum_scanner.onnx_backends import (
        ClipOnnxSemanticBackend,
        compute_space_id,
    )

    import onnx
    from onnx import TensorProto, helper

    def _tiny_text_onnx(doc_tag: str) -> bytes:
        inp_ids = helper.make_tensor_value_info("input_ids", TensorProto.INT64, ["batch_size", 77])
        attn = helper.make_tensor_value_info("attention_mask", TensorProto.INT64, ["batch_size", 77])
        out = helper.make_tensor_value_info("text_embeddings", TensorProto.FLOAT, ["batch_size", 1024])
        node = helper.make_node("Cast", inputs=["input_ids"], outputs=["cast_out"], to=TensorProto.FLOAT)
        graph = helper.make_graph([node], f"g_{doc_tag}", [inp_ids, attn], [out], doc_string=doc_tag)
        model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)], ir_version=9)
        return model.SerializeToString()

    pkg_dir = tmp_path / "xlmr-test-pkg"
    pkg_dir.mkdir(parents=True)
    fp16_bytes = _tiny_text_onnx("fp16_desktop")
    int8_bytes = _tiny_text_onnx("int8_mobile_cpu")
    tok_bytes = b'{"version": "1.0", "model": {"type": "Unigram"}}'
    (pkg_dir / "text_fp16.onnx").write_bytes(fp16_bytes)
    (pkg_dir / "text_companion_int8.onnx").write_bytes(int8_bytes)
    (pkg_dir / "visual_fp16.onnx").write_bytes(b"ONNX-VISUAL")
    (pkg_dir / "tokenizer.json").write_bytes(tok_bytes)
    manifest = {
        "schemaVersion": 2,
        "slotId": "core:semantic",
        "providerId": "imported:semantic:test_xlmr",
        "modelId": "xlmr-test",
        "displayName": "XLM-R Test",
        "modelVersion": 1,
        "runtime": "onnx",
        "architectureFamily": "clip_dual_encoder_onnx",
        "contract": {
            "embeddingDim": 1024,
            "tokenizerType": "sentencepiece",
            "pooling": "eos",
            "maxSeqLen": 77,
            "inputBindings": {"input_ids": "input_ids", "attention_mask": "attention_mask", "dtype": "int64"},
        },
        "files": {
            "visualModel": "visual_fp16.onnx",
            "textModel": "text_fp16.onnx",
            "companionTextModel": "text_companion_int8.onnx",
            "tokenizerJson": "tokenizer.json",
        },
    }
    (pkg_dir / "manifest.json").write_text(json.dumps(manifest), encoding="utf-8")

    selected, _skipped = discover_model_packages(tmp_path)
    pkg = selected["semantic"]

    backend = ClipOnnxSemanticBackend.__new__(ClipOnnxSemanticBackend)
    backend.pkg = pkg
    backend.provider_id = pkg.provider_id
    backend.model_id = pkg.model_id
    backend.model_version = pkg.model_version
    backend.embedding_dim = 1024
    backend.codec_id = "float32_le"
    backend.format_version = 1
    backend.l2_normalize = True
    backend._space_id = compute_space_id(
        provider_id=pkg.provider_id,
        model_id=pkg.model_id,
        model_version=pkg.model_version,
        dimension=1024,
        codec_id="float32_le",
        format_version=1,
    )

    cache_dir = tmp_path / "companion_cache"
    out_zip = backend.build_cached_text_companion_zip(cache_dir)
    assert out_zip is not None
    assert out_zip.name.endswith("_cpu_v2.zip")
    with zipfile.ZipFile(out_zip, "r") as zf:
        inner_manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        assert inner_manifest["files"]["textModel"] == "text_model.onnx"
        assert "companionTextModel" not in inner_manifest["files"]
        assert zf.read("text_model.onnx") == int8_bytes
        assert zf.read("tokenizer.json") == tok_bytes


def test_cuda_session_options_shared_rgb_cache_and_batched_face_ocr(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    import numpy as np
    from PIL import Image

    from localalbum_scanner.onnx_backends import (
        PpOcrDbCtcOnnxBackend,
        ScrfdArcFaceOnnxBackend,
        _make_ort_session,
        _open_rgb_image,
        shared_batch_rgb_cache,
    )

    recorded_providers: list[Any] = []

    class _DummyOpts:
        graph_optimization_level = None

    class _DummyOrt:
        class GraphOptimizationLevel:
            ORT_ENABLE_ALL = 99

        SessionOptions = _DummyOpts

        @staticmethod
        def InferenceSession(_bytes: bytes, sess_options: Any = None, providers: Any = None) -> str:
            recorded_providers.append(providers)
            if isinstance(providers, list) and providers and isinstance(providers[0], tuple):
                raise TypeError("string only mock")
            return "ok"

    _make_ort_session(_DummyOrt(), b"model", ["CUDAExecutionProvider", "CPUExecutionProvider"])
    assert recorded_providers[0][0][0] == "CUDAExecutionProvider"
    assert recorded_providers[0][0][1]["cudnn_conv_algo_search"] == "HEURISTIC"
    assert recorded_providers[0][0][1]["arena_extend_strategy"] == "kSameAsRequested"
    assert recorded_providers[1] == ["CUDAExecutionProvider", "CPUExecutionProvider"]

    img_p = tmp_path / "cached.png"
    Image.new("RGB", (64, 48), (12, 34, 56)).save(img_p)
    cached_img = Image.new("RGB", (64, 48), (99, 88, 77))
    with shared_batch_rgb_cache({img_p: cached_img}):
        def _fail_open(*_a: Any, **_kw: Any) -> Any:
            raise AssertionError("Image.open should not run on cache hit")

        monkeypatch.setattr(Image, "open", _fail_open)
        out_img = _open_rgb_image(img_p, max_dim=32)
        assert max(out_img.size) == 32
        assert cached_img.size == (64, 48)
    monkeypatch.undo()

    # Batched ArcFace rec session across 2 images
    class _FakeNode:
        def __init__(self, name: str, shape: list[Any]) -> None:
            self.name = name
            self.shape = shape

    rec_batch_shapes: list[tuple[int, ...]] = []

    class _FakeRecSession:
        def get_inputs(self) -> list[_FakeNode]:
            return [_FakeNode("input", ["N", 3, 112, 112])]

        def run(self, _outs: Any, feed: dict[str, np.ndarray]) -> list[np.ndarray]:
            arr = feed["input"]
            rec_batch_shapes.append(tuple(arr.shape))
            out = np.ones((arr.shape[0], 4), dtype=np.float32)
            return [out]

    class _FakeDetSession:
        def run(self, _outs: Any, _feed: dict[str, np.ndarray]) -> list[np.ndarray]:
            return []

    face_backend = ScrfdArcFaceOnnxBackend.__new__(ScrfdArcFaceOnnxBackend)
    face_backend.det_size = 640
    face_backend.rec_size = 112
    face_backend.strides = (8, 16, 32)
    face_backend.num_anchors = 2
    face_backend._det_session = _FakeDetSession()
    face_backend._rec_session = _FakeRecSession()
    face_backend._det_input_name = "in"
    face_backend._det_output_names = ["out"]
    face_backend._rec_input_name = "input"
    face_backend._rec_output_name = "emb"
    face_backend._rec_fixed_batch_one = False
    import threading
    face_backend._lock = threading.Lock()
    monkeypatch.setattr(
        "localalbum_scanner.onnx_backends.decode_scrfd_outputs",
        lambda *a, **kw: [(np.array([5.0, 5.0, 40.0, 40.0], dtype=np.float32), 0.95, np.array([[10, 10], [20, 10], [15, 15], [10, 25], [20, 25]], dtype=np.float32))],
    )
    dets = face_backend.detect_faces([img_p, img_p])
    assert len(dets) == 2 and len(dets[0]) == 1 and len(dets[1]) == 1
    assert rec_batch_shapes == [(2, 3, 112, 112)]

    # Width-bucketed PpOcrDbCtcOnnxBackend + set_det_limit_side
    ocr_rec_shapes: list[tuple[int, ...]] = []

    class _FakeOcrRec:
        def run(self, _outs: Any, feed: dict[str, np.ndarray]) -> list[np.ndarray]:
            arr = feed["x"]
            ocr_rec_shapes.append(tuple(arr.shape))
            logits = np.zeros((arr.shape[0], 4, 3), dtype=np.float32)
            logits[:, :, 1] = 5.0
            return [logits]

    ocr = PpOcrDbCtcOnnxBackend.__new__(PpOcrDbCtcOnnxBackend)
    ocr.rec_height = 48
    ocr.rec_max_width = 1280
    ocr.blank_index = 0
    ocr.char_dict = ["", "A", "B"]
    ocr.det_max_side = 960
    ocr.set_det_limit_side(640)
    assert ocr.det_max_side == 640
    ocr._rec_session = _FakeOcrRec()
    ocr._rec_input_name = "x"
    ocr._rec_output_name = "y"
    ocr._rec_fixed_batch_one = False
    ocr._lock = threading.Lock()
    crops = [
        (0, np.zeros((3, 48, 40), dtype=np.float32), 64),
        (1, np.zeros((3, 48, 52), dtype=np.float32), 64),
    ]
    decoded = ocr._run_rec_bucketed(crops)
    assert len(decoded) == 2
    assert ocr_rec_shapes == [(2, 3, 48, 64)]


def test_apply_tuning_to_backends_updates_thresholds() -> None:
    import pytest
    from localalbum_scanner.onnx_backends import (
        PpOcrDbCtcOnnxBackend,
        ScrfdArcFaceOnnxBackend,
        SenseVoiceVadOnnxAsrBackend,
        WdTaggerOnnxSceneBackend,
        apply_tuning_to_backends,
    )
    from localalbum_scanner.pipeline import PipelineBackends, ScanTuningConfig

    scene = WdTaggerOnnxSceneBackend.__new__(WdTaggerOnnxSceneBackend)
    scene.general_threshold = 0.35
    scene.character_threshold = 0.85
    scene.max_tags = 24
    scene.include_rating = False

    face = ScrfdArcFaceOnnxBackend.__new__(ScrfdArcFaceOnnxBackend)
    face.conf_threshold = 0.5
    face.max_faces = 16

    ocr = PpOcrDbCtcOnnxBackend.__new__(PpOcrDbCtcOnnxBackend)
    ocr.det_max_side = 960
    ocr.min_confidence = 0.5
    ocr.max_regions = 48

    asr = SenseVoiceVadOnnxAsrBackend.__new__(SenseVoiceVadOnnxAsrBackend)
    asr.vad_threshold = 0.5
    asr.min_speech_ms = 250

    tuning = ScanTuningConfig.from_dict(
        {
            "preset": "custom",
            "tagGeneralThreshold": 0.42,
            "tagCharacterThreshold": 0.91,
            "maxTags": 36,
            "includeRatingTags": True,
            "faceConfThreshold": 0.68,
            "maxFacesPerImage": 10,
            "ocrDetLimitSide": 1280,
            "ocrMinConfidence": 0.61,
            "ocrMaxRegions": 80,
            "vadThreshold": 0.58,
            "vadMinSpeechMs": 350,
        }
    )

    apply_tuning_to_backends(
        PipelineBackends(scene=scene, face=face, ocr=ocr, asr=asr),
        tuning,
    )

    assert scene.general_threshold == pytest.approx(0.42)
    assert scene.character_threshold == pytest.approx(0.91)
    assert scene.max_tags == 36
    assert scene.include_rating is True
    assert face.conf_threshold == pytest.approx(0.68)
    assert face.max_faces == 10
    assert ocr.det_max_side == 1280
    assert ocr.min_confidence == pytest.approx(0.61)
    assert ocr.max_regions == 80
    assert asr.vad_threshold == pytest.approx(0.58)
    assert asr.min_speech_ms == 350


def test_sensevoice_int8_auto_offloads_to_cpu_with_separate_locks(tmp_path: Path) -> None:
    import types
    from localalbum_scanner.onnx_backends import DiscoveredModelPackage, SenseVoiceVadOnnxAsrBackend

    pkg_dir = tmp_path / "sensevoice_pkg"
    pkg_dir.mkdir()
    (pkg_dir / "asr-int8.onnx").write_bytes(b"asr")
    (pkg_dir / "silero_vad.onnx").write_bytes(b"vad")
    (pkg_dir / "tokens.txt").write_text("<blk> 0\nhello 1\n", encoding="utf-8")
    (pkg_dir / "manifest.json").write_text(
        json.dumps(
            {
                "slotId": "video:asr",
                "architectureFamily": "sensevoice_vad_onnx",
                "providerId": "local:asr",
                "modelId": "sensevoice-small",
                "modelVersion": 1,
                "files": {
                    "asrModel": "asr-int8.onnx",
                    "vadModel": "silero_vad.onnx",
                    "tokens": "tokens.txt",
                },
            }
        ),
        encoding="utf-8",
    )
    pkg = DiscoveredModelPackage(
        path=pkg_dir,
        is_zip=False,
        slot_id="video:asr",
        architecture_family="sensevoice_vad_onnx",
        runtime="onnx",
        provider_id="local:asr",
        model_id="sensevoice-small",
        display_name="SenseVoice",
        model_version=1,
        size_bytes=100,
        manifest=json.loads((pkg_dir / "manifest.json").read_text(encoding="utf-8")),
    )

    session_calls: list[tuple[bytes, list[str], int | None, int | None]] = []

    class _FakeSessionOptions:
        def __init__(self) -> None:
            self.graph_optimization_level = None
            self.intra_op_num_threads: int | None = None
            self.inter_op_num_threads: int | None = None

    class _FakeInput:
        def __init__(self, name: str) -> None:
            self.name = name
            self.type = "tensor(float)"

    class _FakeOut:
        name = "logits"

    class _FakeSession:
        def __init__(self, model_bytes: bytes, sess_options: Any = None, providers: Any = None) -> None:
            self._model_bytes = model_bytes
            session_calls.append(
                (
                    model_bytes,
                    list(providers or []),
                    getattr(sess_options, "intra_op_num_threads", None),
                    getattr(sess_options, "inter_op_num_threads", None),
                )
            )

        def get_inputs(self) -> list[_FakeInput]:
            return [_FakeInput("input"), _FakeInput("state")] if self._model_bytes == b"vad" else [_FakeInput("x")]

        def get_outputs(self) -> list[_FakeOut]:
            return [_FakeOut()]

    fake_ort = types.SimpleNamespace(
        SessionOptions=_FakeSessionOptions,
        GraphOptimizationLevel=types.SimpleNamespace(ORT_ENABLE_ALL=99),
        InferenceSession=_FakeSession,
    )

    backend = SenseVoiceVadOnnxAsrBackend(
        pkg,
        fake_ort,
        ["CUDAExecutionProvider", "CPUExecutionProvider"],
    )
    assert backend.active_providers == ["CPUExecutionProvider"]
    assert backend._vad_lock is not backend._asr_lock
    # Session 0: ASR INT8 forced onto CPUExecutionProvider with bounded intra threads; Session 1: VAD on CPU with 1 thread
    assert session_calls[0][0] == b"asr"
    assert session_calls[0][1] == ["CPUExecutionProvider"]
    assert session_calls[0][2] is not None and 2 <= session_calls[0][2] <= 4
    assert session_calls[1][0] == b"vad"
    assert session_calls[1][1] == ["CPUExecutionProvider"]
    assert session_calls[1][2] == 1


def test_vision_backends_chunk_subbatches_for_vram_safety(tmp_path: Path) -> None:
    import threading
    from PIL import Image
    from localalbum_scanner.onnx_backends import (
        ClipOnnxSemanticBackend,
        WdTaggerOnnxSceneBackend,
    )

    img_p = tmp_path / "frame.jpg"
    Image.new("RGB", (64, 64), (100, 120, 140)).save(img_p, format="JPEG")

    sem_batch_sizes: list[int] = []

    class _FakeClipSess:
        def run(self, _outs: Any, feed: dict[str, np.ndarray]) -> list[np.ndarray]:
            arr = feed["img"]
            sem_batch_sizes.append(int(arr.shape[0]))
            return [np.ones((arr.shape[0], 1024), dtype=np.float32)]

    sem = ClipOnnxSemanticBackend.__new__(ClipOnnxSemanticBackend)
    sem.provider_id = "local:sem"
    sem.model_id = "xlmr-vith14"
    sem.model_version = 1
    sem.embedding_dim = 1024
    sem.codec_id = "float32-le"
    sem.format_version = 1
    sem.image_size = 224
    sem.mean = np.array([0.5, 0.5, 0.5], dtype=np.float32).reshape(3, 1, 1)
    sem.std = np.array([0.25, 0.25, 0.25], dtype=np.float32).reshape(3, 1, 1)
    sem.l2_normalize = True
    sem.resize_mode = "center_crop"
    sem._session = _FakeClipSess()
    sem._input_name = "img"
    sem._fixed_batch_one = False
    sem._output_name = "vec"
    sem._lock = threading.Lock()
    sem._space_id = "sem:test:v1"

    sem_res = sem.embed_images([img_p] * 10)
    assert len(sem_res) == 10
    assert sem_batch_sizes == [8, 2]

    scene_batch_sizes: list[int] = []

    class _FakeSceneSess:
        def run(self, _outs: Any, feed: dict[str, np.ndarray]) -> list[np.ndarray]:
            arr = feed["in"]
            scene_batch_sizes.append(int(arr.shape[0]))
            logits = np.zeros((arr.shape[0], 3), dtype=np.float32)
            logits[:, 1] = 3.0
            return [logits]

    scene = WdTaggerOnnxSceneBackend.__new__(WdTaggerOnnxSceneBackend)
    scene.provider_id = "local:scene"
    scene.model_id = "wd-eva02"
    scene.model_version = 3
    scene.image_size = 448
    scene.color_order = "bgr"
    scene.scale = 1.0
    scene._is_nhwc = False
    scene.mean = None
    scene.std = None
    scene.general_threshold = 0.35
    scene.character_threshold = 0.85
    scene.max_tags = 24
    scene.include_rating = True
    scene.apply_sigmoid = True
    scene.tags = [("rating:general", 9), ("outdoor", 0), ("sky", 0)]
    scene.translations = {}
    scene._session = _FakeSceneSess()
    scene._input_name = "in"
    scene._fixed_batch_one = False
    scene._output_name = "out"
    scene._lock = threading.Lock()

    scene_res = scene.classify_scenes([img_p] * 5)
    assert len(scene_res) == 5
    assert scene_batch_sizes == [2, 2, 1]


def test_convert_onnx_weights_to_fp16_storage_preserves_gather_and_fp32_fidelity(tmp_path: Path) -> None:
    import importlib.util
    import pytest

    onnx = pytest.importorskip("onnx")
    from onnx import TensorProto, helper, numpy_helper

    script_path = Path(__file__).resolve().parents[2] / "scripts" / "export_pc_model_suite.py"
    spec = importlib.util.spec_from_file_location("export_pc_model_suite", script_path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    rng = np.random.default_rng(123)
    emb = rng.standard_normal((256, 64), dtype=np.float32) * 0.25
    proj_w = rng.standard_normal((64, 64), dtype=np.float32) * 0.2
    bias = rng.standard_normal((64,), dtype=np.float32) * 0.05

    inp = helper.make_tensor_value_info("input_ids", TensorProto.INT64, [1, 4])
    out = helper.make_tensor_value_info("out", TensorProto.FLOAT, [1, 4, 64])
    nodes = [
        helper.make_node("Gather", ["word_embeddings", "input_ids"], ["gathered"], axis=0, name="g0"),
        helper.make_node("MatMul", ["gathered", "proj_w"], ["mm"], name="m0"),
        helper.make_node("Add", ["mm", "bias"], ["added"], name="a0"),
        helper.make_node("Erf", ["added"], ["out"], name="e0"),
    ]
    graph = helper.make_graph(
        nodes,
        "fp16_weights_test",
        [inp],
        [out],
        initializer=[
            numpy_helper.from_array(emb, name="word_embeddings"),
            numpy_helper.from_array(proj_w, name="proj_w"),
            numpy_helper.from_array(bias, name="bias"),
        ],
    )
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
    src = tmp_path / "src.onnx"
    dst = tmp_path / "dst_fp16w.onnx"
    onnx.save(model, str(src))

    stats = mod.convert_onnx_weights_to_fp16_storage(src, dst, min_elements=4096)
    assert stats["convertedGatherTables"] == 1
    assert stats["convertedWeightTensors"] == 1
    assert stats["skippedOverflow"] == 0
    assert dst.stat().st_size < src.stat().st_size * 0.65

    loaded = onnx.load(str(dst))
    onnx.checker.check_model(loaded)
    inits = {i.name: i for i in loaded.graph.initializer}
    assert inits["word_embeddings"].data_type == TensorProto.FLOAT16
    assert inits["proj_w__fp16"].data_type == TensorProto.FLOAT16
    assert inits["bias"].data_type == TensorProto.FLOAT

    node_types = [n.op_type for n in loaded.graph.node]
    assert node_types.count("Cast") == 2
    gather_node = next(n for n in loaded.graph.node if n.op_type == "Gather")
    assert gather_node.input[0] == "word_embeddings"
    assert gather_node.output[0].endswith("__fp16")

    try:
        import onnxruntime as ort
    except ImportError:
        # Verify numerical equivalence in NumPy when onnxruntime isn't in the active test venv
        ids = np.array([[0, 5, 42, 200]], dtype=np.int64)
        emb_f16 = emb.astype(np.float16).astype(np.float32)
        proj_f16 = proj_w.astype(np.float16).astype(np.float32)
        ref_lin = emb[ids[0]] @ proj_w + bias
        new_lin = emb_f16[ids[0]] @ proj_f16 + bias
        from math import erf

        v_ref = np.vectorize(erf, otypes=[np.float32])(ref_lin).reshape(-1)
        v_new = np.vectorize(erf, otypes=[np.float32])(new_lin).reshape(-1)
        cos_np = float(np.dot(v_ref, v_new) / (np.linalg.norm(v_ref) * np.linalg.norm(v_new) + 1e-12))
        assert cos_np > 0.9999
        return

    sess_ref = ort.InferenceSession(str(src), providers=["CPUExecutionProvider"])
    sess_new = ort.InferenceSession(str(dst), providers=["CPUExecutionProvider"])
    ids = np.array([[0, 5, 42, 200]], dtype=np.int64)
    y_ref = sess_ref.run(None, {"input_ids": ids})[0].reshape(-1)
    y_new = sess_new.run(None, {"input_ids": ids})[0].reshape(-1)
    cos = float(np.dot(y_ref, y_new) / (np.linalg.norm(y_ref) * np.linalg.norm(y_new) + 1e-12))
    max_diff = float(np.max(np.abs(y_ref - y_new)))
    assert cos > 0.9999
    assert max_diff < 2e-3


def test_parse_onnx_metadata_cmvn_and_sensevoice_loading(tmp_path: Path) -> None:
    means_vals = [f"{-8.5 - 0.001 * i:.6f}" for i in range(560)]
    inv_vals = [f"{0.15 + 0.0001 * i:.6f}" for i in range(560)]
    parsed = parse_onnx_metadata_cmvn(
        {"neg_mean": ",".join(means_vals), "inv_stddev": ",".join(inv_vals)}
    )
    assert parsed is not None
    means, scales = parsed
    assert means.shape == (560,) and scales.shape == (560,)
    assert np.isclose(means[0], -8.5, atol=1e-5)
    assert np.isclose(scales[0], 0.15, atol=1e-5)
    assert parse_onnx_metadata_cmvn({"neg_mean": "1,2", "inv_stddev": "1"}) is None

    # End-to-end check loading metadata CMVN inside SenseVoiceVadOnnxAsrBackend when onnx+ort exist
    try:
        import onnx
        import onnxruntime as ort
        from onnx import TensorProto, helper
    except ImportError:
        return

    x = helper.make_tensor_value_info("x", TensorProto.FLOAT, [1, None, 560])
    x_len = helper.make_tensor_value_info("x_length", TensorProto.INT32, [1])
    lang = helper.make_tensor_value_info("language", TensorProto.INT32, [1])
    norm = helper.make_tensor_value_info("text_norm", TensorProto.INT32, [1])
    logits = helper.make_tensor_value_info("logits", TensorProto.FLOAT, [1, 1, 2])
    add_node = helper.make_node("Identity", ["x"], ["logits"])
    graph = helper.make_graph([add_node], "sv_dummy", [x, x_len, lang, norm], [logits])
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
    meta_entry_mean = model.metadata_props.add()
    meta_entry_mean.key = "neg_mean"
    meta_entry_mean.value = ",".join(means_vals)
    meta_entry_inv = model.metadata_props.add()
    meta_entry_inv.key = "inv_stddev"
    meta_entry_inv.value = ",".join(inv_vals)
    onnx_bytes = model.SerializeToString()

    sv_zip = tmp_path / "sv.zip"
    _write_pkg_zip(
        sv_zip,
        {
            "schemaVersion": 1,
            "slotId": "asr",
            "architectureFamily": "sensevoice_vad_onnx",
            "providerId": "imported:asr:sensevoice_small_vad",
            "modelId": "sensevoice-small-vad",
            "files": {"asrModel": "model.int8.onnx", "tokens": "tokens.txt"},
            "contract": {"numMels": 80, "lfrM": 7, "lfrN": 6},
        },
    )
    with zipfile.ZipFile(sv_zip, "a") as zf:
        zf.writestr("model.int8.onnx", onnx_bytes)
        zf.writestr("tokens.txt", "<blk> 0\n你 1\n")

    selected, _ = discover_model_packages(tmp_path)
    backend = SenseVoiceVadOnnxAsrBackend(selected["asr"], ort, ["CPUExecutionProvider"])
    assert backend.cmvn_means is not None and backend.cmvn_means.shape == (560,)
    assert backend.cmvn_vars is not None and backend.cmvn_vars.shape == (560,)
    assert np.isclose(backend.cmvn_means[10], float(means_vals[10]), atol=1e-5)


def test_wd_tagger_media_domain_and_builtin_zh_translations() -> None:
    zh_path = _default_wd_tag_translations_path()
    assert zh_path is not None and zh_path.is_file()
    zh_map = parse_tag_translations_csv(zh_path.read_text(encoding="utf-8"))
    assert len(zh_map) >= 300
    assert "猫" in "".join(zh_map.get("cat", []))

    tags = [
        ("general", 9),
        ("1girl", 0),
        ("solo", 0),
        ("smile", 0),
        ("outdoors", 0),
        ("blue_sky", 0),
        ("realistic", 0),
        ("photorealistic", 0),
        ("cosplay", 0),
        ("comic", 0),
        ("anime_coloring", 0),
        ("hatsune_miku", 4),
    ]
    # 1) Real photo with 5+ generic tags + low realistic signal (0.30) must NOT be mislabeled as illustration
    probs_photo = np.array([0.99, 0.90, 0.85, 0.80, 0.70, 0.65, 0.30, 0.10, 0.05, 0.01, 0.02, 0.01], dtype=np.float32)
    res_photo = decode_wd_tagger_probs(probs_photo, tags, translations=zh_map)
    assert res_photo.media_domain == "photo"
    assert "单人女性" in res_photo.labels

    # 2) Generic photo without explicit realistic or anime signal stays neutral (None), never forced to illustration
    probs_neutral = np.array([0.99, 0.90, 0.85, 0.80, 0.70, 0.65, 0.05, 0.05, 0.05, 0.01, 0.02, 0.01], dtype=np.float32)
    assert decode_wd_tagger_probs(probs_neutral, tags).media_domain is None

    # 3) Cosplay takes precedence over character/photo
    probs_cos = np.array([0.99, 0.90, 0.85, 0.80, 0.10, 0.10, 0.30, 0.10, 0.70, 0.01, 0.02, 0.90], dtype=np.float32)
    assert decode_wd_tagger_probs(probs_cos, tags).media_domain == "cosplay"

    # 4) Comic tag -> comic
    probs_comic = np.array([0.99, 0.80, 0.80, 0.10, 0.10, 0.10, 0.01, 0.01, 0.01, 0.75, 0.10, 0.01], dtype=np.float32)
    assert decode_wd_tagger_probs(probs_comic, tags).media_domain == "comic"

    # 5) Character / anime_coloring -> illustration
    probs_anime = np.array([0.99, 0.90, 0.85, 0.70, 0.10, 0.10, 0.01, 0.01, 0.01, 0.01, 0.60, 0.90], dtype=np.float32)
    assert decode_wd_tagger_probs(probs_anime, tags).media_domain == "illustration"


def test_ppocr_bgr_channel_order_alignment_and_crop_regions(tmp_path: Path) -> None:
    from PIL import Image

    # Pure red RGB(220, 40, 10) image should produce BGR channel order (B=10, G=40, R=220)
    img_path = tmp_path / "red.png"
    Image.new("RGB", (96, 64), (220, 40, 10)).save(img_path)

    class _FakeInput:
        def __init__(self, name: str) -> None:
            self.name = name
            self.shape = [1, 3, -1, -1]

    class _FakeRecSession:
        def __init__(self) -> None:
            self.last_batch: np.ndarray | None = None

        def get_inputs(self):
            return [_FakeInput("x")]

        def get_outputs(self):
            return [_FakeInput("out")]

        def run(self, _outs, feeds):
            self.last_batch = feeds["x"].copy()
            b = self.last_batch.shape[0]
            # 1 timestep, 3 classes (blank=0, 'A'=1)
            out = np.full((b, 2, 3), -5.0, dtype=np.float32)
            out[:, 0, 1] = 5.0
            out[:, 1, 0] = 5.0
            return [out]

    class _FakeDetSession:
        def get_inputs(self):
            return [_FakeInput("x")]

        def get_outputs(self):
            return [_FakeInput("out")]

        def run(self, _outs, feeds):
            b, _c, h, w = feeds["x"].shape
            prob = np.zeros((b, 1, h, w), dtype=np.float32)
            prob[:, :, 8:40, 12:84] = 0.9
            return [prob]

    backend = PpOcrDbCtcOnnxBackend.__new__(PpOcrDbCtcOnnxBackend)
    backend.provider_id = "test:ocr"
    backend.model_id = "ppocr"
    backend.model_version = 1
    backend.det_max_side = 960
    backend.color_order = "bgr"
    backend.det_thresh = 0.2
    backend.box_thresh = 0.45
    backend.unclip_ratio = 1.4
    backend.min_confidence = 0.35
    backend.max_regions = 16
    backend.det_mean = np.asarray([0.485, 0.456, 0.406], dtype=np.float32).reshape(3, 1, 1)
    backend.det_std = np.asarray([0.229, 0.224, 0.225], dtype=np.float32).reshape(3, 1, 1)
    backend.rec_height = 48
    backend.rec_max_width = 320
    backend.blank_index = 0
    backend.char_dict = ["A", "B"]
    backend._det_session = _FakeDetSession()
    fake_rec = _FakeRecSession()
    backend._rec_session = fake_rec
    backend._det_input_name = "x"
    backend._det_output_name = "out"
    backend._det_fixed_batch_one = False
    backend._rec_input_name = "x"
    backend._rec_output_name = "out"
    backend._rec_fixed_batch_one = False
    import threading
    backend._lock = threading.Lock()

    _, _, _, shape_wh, det_chw = backend._prepare_det_item(img_path)
    assert shape_wh == (96, 64)  # multiple of 32 preserved
    assert det_chw is not None
    # Channel 0 = B (10/255), Channel 2 = R (220/255)
    assert np.isclose(det_chw[0, 0, 0], (10.0 / 255.0 - 0.485) / 0.229, atol=1e-4)
    assert np.isclose(det_chw[2, 0, 0], (220.0 / 255.0 - 0.406) / 0.225, atol=1e-4)

    ocr_res = backend.recognize_text([img_path])[0]
    assert ocr_res.text == "A"
    assert fake_rec.last_batch is not None
    # Rec input also BGR: channel 0 = 10/127.5 - 1, channel 2 = 220/127.5 - 1
    assert np.isclose(fake_rec.last_batch[0, 0, 10, 10], 10.0 / 127.5 - 1.0, atol=1e-3)
    assert np.isclose(fake_rec.last_batch[0, 2, 10, 10], 220.0 / 127.5 - 1.0, atol=1e-3)

    # Tilted box crop helper produces valid horizontal crop
    prob = np.zeros((100, 120), dtype=np.float32)
    for k in range(20, 90):
        y = int(round(30 + (k - 20) * 0.35))
        prob[y : y + 8, k : k + 3] = 0.9
    crops = _crop_db_regions(prob, Image.new("RGB", (120, 100), (255, 255, 255)))
    assert len(crops) == 1 and crops[0].size[0] > crops[0].size[1]


def test_tokenizer_json_has_nfkc_detection() -> None:
    assert ClipOnnxSemanticBackend._tokenizer_json_has_nfkc(
        json.dumps({"normalizer": {"type": "Precompiled", "precompiled_charsmap": ""}}).encode("utf-8")
    )
    assert ClipOnnxSemanticBackend._tokenizer_json_has_nfkc(
        json.dumps({"normalizer": {"type": "Sequence", "normalizers": [{"type": "NFKC"}]}}).encode("utf-8")
    )
    assert not ClipOnnxSemanticBackend._tokenizer_json_has_nfkc(
        json.dumps({"normalizer": {"type": "Lowercase"}}).encode("utf-8")
    )


def test_wd_tagger_gpu_sub_batch_8_and_halving_fallback(tmp_path: Path) -> None:
    import threading
    from PIL import Image
    from localalbum_scanner.onnx_backends import WdTaggerOnnxSceneBackend

    img_p = tmp_path / "wd.png"
    Image.new("RGB", (64, 64), (20, 40, 60)).save(img_p)

    def _make_backend(fail_above: int | None):
        seen_sizes: list[int] = []

        class _Sess:
            def get_providers(self):
                return ["CUDAExecutionProvider", "CPUExecutionProvider"]

            def run(self, _outs, feed):
                bs = int(feed["in"].shape[0])
                seen_sizes.append(bs)
                if fail_above is not None and bs > fail_above:
                    raise RuntimeError("CUDA out of memory")
                logits = np.zeros((bs, 2), dtype=np.float32)
                logits[:, 1] = 2.0
                return [logits]

        be = WdTaggerOnnxSceneBackend.__new__(WdTaggerOnnxSceneBackend)
        be.provider_id = "local:scene"
        be.model_id = "wd-eva02"
        be.model_version = 4
        be.image_size = 448
        be.color_order = "bgr"
        be.scale = 1.0
        be._is_nhwc = False
        be.mean = None
        be.std = None
        be.general_threshold = 0.35
        be.character_threshold = 0.85
        be.max_tags = 16
        be.include_rating = True
        be.apply_sigmoid = True
        be.tags = [("rating:general", 9), ("outdoor", 0)]
        be.translations = {}
        be._session = _Sess()
        be._has_gpu = True
        be._max_sub_batch = None
        be._input_name = "in"
        be._output_name = "out"
        be._fixed_batch_one = False
        be._lock = threading.Lock()
        return be, seen_sizes

    be_ok, sizes_ok = _make_backend(fail_above=None)
    out_ok = be_ok.classify_scenes([img_p] * 10)
    assert len(out_ok) == 10
    assert sizes_ok == [8, 2]

    be_half, sizes_half = _make_backend(fail_above=4)
    out_half = be_half.classify_scenes([img_p] * 10)
    assert len(out_half) == 10
    assert sizes_half[0] == 8
    assert sizes_half[1:] == [4, 4, 2]
    assert be_half._max_sub_batch == 4


def test_export_pc_model_suite_ppocr_and_all_5_models(tmp_path: Path, monkeypatch) -> None:
    import argparse
    import importlib.util
    import io
    import urllib.request

    script_path = Path(__file__).resolve().parents[2] / "scripts" / "export_pc_model_suite.py"
    spec = importlib.util.spec_from_file_location("export_pc_model_suite_ppocr_test", script_path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)

    v1_zip = tmp_path / "ppocr-v1.zip"
    with zipfile.ZipFile(v1_zip, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr(
            "manifest.json",
            json.dumps({"slot": "ocr", "modelId": "ppocr-v6det-v5rec", "modelVersion": 1, "contract": {}}),
        )
        zf.writestr("det.onnx", b"fake-det")

    out_dir = tmp_path / "out_models"
    rc = mod.cmd_ppocr(
        argparse.Namespace(out_dir=str(out_dir), src_zip=str(v1_zip), download=False, url="", force=False)
    )
    assert rc == 0
    dest_zip = out_dir / "ppocr-v6det-v5rec.zip"
    assert dest_zip.is_file()
    with zipfile.ZipFile(dest_zip, "r") as zf:
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        assert manifest["modelVersion"] == 2
        assert manifest["contract"]["colorOrder"] == "bgr"
        assert manifest["contract"]["detThresh"] == 0.2
        assert manifest["contract"]["boxThresh"] == 0.45
        assert manifest["contract"]["unclipRatio"] == 1.4
        assert zf.read("det.onnx") == b"fake-det"

    # Re-running on existing valid v2 zip skips cleanly without modification
    assert mod._ensure_ppocr_manifest_v2(dest_zip) is False
    assert (
        mod.cmd_ppocr(
            argparse.Namespace(out_dir=str(out_dir), src_zip=None, download=False, url="", force=False)
        )
        == 0
    )

    # Mocked --download downloads & upgrades a v1 archive cleanly
    dl_buf = io.BytesIO()
    with zipfile.ZipFile(dl_buf, "w") as zf:
        zf.writestr(
            "manifest.json",
            json.dumps({"slot": "ocr", "modelId": "ppocr-v6det-v5rec", "modelVersion": 1, "contract": {}}),
        )
    dl_bytes = dl_buf.getvalue()

    class _FakeResp(io.BytesIO):
        def __enter__(self):
            return self

        def __exit__(self, *a):
            self.close()

    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=120: _FakeResp(dl_bytes))
    dl_dir = tmp_path / "dl_models"
    assert (
        mod.cmd_ppocr(
            argparse.Namespace(
                out_dir=str(dl_dir),
                src_zip=None,
                download=True,
                url="https://example.invalid/ppocr.zip",
                force=True,
            )
        )
        == 0
    )
    with zipfile.ZipFile(dl_dir / "ppocr-v6det-v5rec.zip", "r") as zf:
        assert json.loads(zf.read("manifest.json").decode("utf-8"))["modelVersion"] == 2

    # cmd_all must invoke all 5 model slots including ppocr
    called: list[str] = []
    monkeypatch.setattr(mod, "cmd_xlmr_clip", lambda ns: called.append("xlmr") or 0)
    monkeypatch.setattr(mod, "cmd_wd_tagger", lambda ns: called.append("wd") or 0)
    monkeypatch.setattr(mod, "cmd_antelopev2", lambda ns: called.append("face") or 0)
    monkeypatch.setattr(mod, "cmd_sensevoice", lambda ns: called.append("asr") or 0)
    monkeypatch.setattr(mod, "cmd_ppocr", lambda ns: called.append("ppocr") or 0)
    all_ns = mod.build_parser().parse_args(["--out-dir", str(out_dir), "all"])
    assert all_ns.func(all_ns) == 0
    assert called == ["xlmr", "wd", "face", "asr", "ppocr"]


def test_text_companion_add_bos_and_pad_token_id_passthrough(tmp_path: Path) -> None:
    import onnx
    from onnx import TensorProto, helper
    from localalbum_scanner.pipeline import TextCompanionConfig, export_text_companion_package

    inp_ids = helper.make_tensor_value_info("input_ids", TensorProto.INT64, [1, 64])
    attn_mask = helper.make_tensor_value_info("attention_mask", TensorProto.INT64, [1, 64])
    out = helper.make_tensor_value_info("output", TensorProto.FLOAT, [1, 8])
    node = helper.make_node("Constant", inputs=[], outputs=["output"], value=helper.make_tensor("c", TensorProto.FLOAT, [1, 8], [0.0] * 8))
    graph = helper.make_graph([node], "g", [inp_ids, attn_mask], [out])
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
    model.ir_version = 9
    onnx_bytes = model.SerializeToString()
    tok_json = json.dumps(
        {
            "added_tokens": [
                {"id": 0, "content": "<pad>", "special": True},
                {"id": 1, "content": "<eos>", "special": True},
                {"id": 2, "content": "<bos>", "special": True},
            ],
            "model": {"type": "Unigram", "unk_id": 0, "vocab": [["<pad>", 0.0], ["<eos>", 0.0], ["<bos>", 0.0]]},
        }
    ).encode("utf-8")
    cfg = TextCompanionConfig(
        provider_id="imported:semantic:siglip2_so400m",
        model_id="siglip2-so400m-384",
        display_name="SigLIP 2 SO400M",
        model_version=1,
        embedding_dim=8,
        tokenizer_type="sentencepiece",
        text_model_bytes=onnx_bytes,
        max_seq_len=64,
        context_length=64,
        pooling="eos",
        add_bos=False,
        pad_token_id=1,
        input_bindings={"input_ids": "input_ids", "attention_mask": "attention_mask", "dtype": "int64"},
        tokenizer_json_bytes=tok_json,
    )
    out_zip = export_text_companion_package(cfg, tmp_path / "siglip2_companion.zip")
    with zipfile.ZipFile(out_zip, "r") as zf:
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        assert manifest["contract"]["addBos"] is False
        assert manifest["contract"]["padTokenId"] == 1


def test_scrfd_arcface_rec_color_order_bgr(tmp_path: Path) -> None:
    import threading
    from PIL import Image
    from localalbum_scanner.onnx_backends import ScrfdArcFaceOnnxBackend

    img_path = tmp_path / "red_face.png"
    Image.new("RGB", (64, 64), (255, 0, 0)).save(img_path)

    captured: list[np.ndarray] = []

    class _FakeInput:
        def __init__(self, name: str, shape=None):
            self.name = name
            self.shape = shape or [1, 3, 64, 64]

    class _DetSess:
        def get_inputs(self):
            return [_FakeInput("in")]

        def get_outputs(self):
            return [_FakeInput("s"), _FakeInput("b")]

        def run(self, _outs, _feed):
            # 1 stride (32 -> 2x2x1 = 4 anchors)
            scores = np.array([[0.99], [0.0], [0.0], [0.0]], dtype=np.float32)
            boxes = np.array([[1.0, 1.0, 1.5, 1.5]] * 4, dtype=np.float32)
            return [scores, boxes]

    class _RecSess:
        def run(self, _outs, feed):
            arr = feed["rec_in"]
            captured.append(arr.copy())
            return [np.ones((arr.shape[0], 4), dtype=np.float32)]

    be = ScrfdArcFaceOnnxBackend.__new__(ScrfdArcFaceOnnxBackend)
    be.provider_id = "imported:face:adaface"
    be.model_id = "adaface-ir101"
    be.model_version = 1
    be.det_size = 64
    be.rec_size = 112
    be.strides = (32,)
    be.num_anchors = 1
    be.conf_threshold = 0.5
    be.max_faces = 4
    be.rec_color_order = "bgr"
    be._det_session = _DetSess()
    be._rec_session = _RecSess()
    be._det_input_name = "in"
    be._det_output_names = ["s", "b"]
    be._rec_input_name = "rec_in"
    be._rec_output_name = "emb"
    be._rec_fixed_batch_one = True
    be._lock = threading.Lock()

    faces = be.detect_faces([img_path])[0]
    assert len(faces) == 1
    assert captured
    # Pure red RGB(255,0,0) -> BGR(0,0,255): ch0=-1.0, ch2=+1.0
    assert np.isclose(captured[0][0, 0, 56, 56], -1.0, atol=1e-2)
    assert np.isclose(captured[0][0, 2, 56, 56], 1.0, atol=1e-2)


def test_ram_tagger_parse_decode_and_tuning(tmp_path: Path) -> None:
    import threading
    from PIL import Image
    from localalbum_scanner.onnx_backends import RamTaggerOnnxSceneBackend, parse_ram_tags

    tags_en, tags_zh, ths = parse_ram_tags(
        "cat\nbeach\nscreenshot\n",
        tags_zh_text="猫\n海滩\n截图\n",
        thresholds_text="0.5\n0.8\n0.6\n",
    )
    assert tags_en == ["cat", "beach", "screenshot"]
    assert tags_zh == ["猫", "海滩", "截图"]
    assert ths == [0.5, 0.8, 0.6]

    img_p = tmp_path / "ram.png"
    Image.new("RGB", (64, 64), (10, 20, 30)).save(img_p)

    class _Sess:
        def get_providers(self):
            return ["CPUExecutionProvider"]

        def run(self, _outs, feed):
            bs = feed["image"].shape[0]
            # Raw logits triggering auto-sigmoid: cat=2.0 (~0.88 >= 0.5), beach=0.5 (~0.62 < 0.8), screenshot=3.0 (~0.95 >= 0.6)
            return [np.tile(np.array([[2.0, 0.5, 3.0]], dtype=np.float32), (bs, 1))]

    be = RamTaggerOnnxSceneBackend.__new__(RamTaggerOnnxSceneBackend)
    be.provider_id = "imported:scene:ram_plus"
    be.model_id = "ram-plus-swin-l"
    be.model_version = 1
    be.image_size = 384
    be.color_order = "rgb"
    be.mean = np.array([0.485, 0.456, 0.406], dtype=np.float32).reshape(1, 1, 3)
    be.std = np.array([0.229, 0.224, 0.225], dtype=np.float32).reshape(1, 1, 3)
    be.default_threshold = 0.68
    be.max_tags = 16
    be.apply_sigmoid = None
    be.tags = tags_en
    be._tags_zh_aligned = tags_zh
    be._per_tag_thresholds = ths
    be.translations = {en: [zh] for en, zh in zip(tags_en, tags_zh)}
    be._session = _Sess()
    be._has_gpu = False
    be._input_name = "image"
    be._output_name = "scores"
    be._fixed_batch_one = True
    be._lock = threading.Lock()

    res = be.classify_scenes([img_p])[0]
    assert res.scene_type == "screenshot"
    assert res.media_domain == "screenshot"
    assert "cat" in res.labels and "猫" in res.labels
    assert "beach" not in res.labels


def test_paraformer_firered_and_whisper_decoders_and_frontend() -> None:
    import base64
    import threading
    from localalbum_scanner.onnx_backends import (
        WhisperVadOnnxAsrBackend,
        compute_whisper_log_mel,
        decode_ctc_generic,
        decode_paraformer_logits,
        parse_whisper_tokens,
    )

    # Paraformer decode with CIF token_num and @@ BPE merge
    p_tokens = ["<blank>", "<s>", "</s>", "he@@", "llo", "世", "界"]
    p_logits = np.full((6, len(p_tokens)), -5.0, dtype=np.float32)
    for t, tid in enumerate([3, 4, 5, 6, 2, 0]):
        p_logits[t, tid] = 5.0
    assert decode_paraformer_logits(p_logits, p_tokens, token_num=4) == "hello世界"

    # FireRedASR2-CTC decode with SentencePiece '▁' and dedup
    c_tokens = ["<blank>", "▁hello", "▁world", "你", "好"]
    c_logits = np.full((6, len(c_tokens)), -5.0, dtype=np.float32)
    for t, tid in enumerate([0, 1, 1, 0, 2, 0]):
        c_logits[t, tid] = 5.0
    assert decode_ctc_generic(c_logits, c_tokens, blank_id=0) == "hello world"

    # Whisper 128-mel frontend shape & range
    sr = 16000
    t = np.linspace(0, 1.0, sr, endpoint=False, dtype=np.float32)
    wav = 0.2 * np.sin(2.0 * np.pi * 440.0 * t)
    mel = compute_whisper_log_mel(wav, n_mels=128, target_frames=3000)
    assert mel.shape == (1, 128, 3000)
    assert mel.dtype == np.float32
    assert np.all(np.isfinite(mel))

    # Whisper base64 tokens parser
    tok_text = "\n".join(
        [
            f"{base64.b64encode(b'hello').decode('ascii')} 0",
            f"{base64.b64encode(b' world').decode('ascii')} 1",
            f"{base64.b64encode('<|endoftext|>'.encode('utf-8')).decode('ascii')} 50257",
        ]
    )
    tok_bytes = parse_whisper_tokens(tok_text)
    assert tok_bytes[0] == b"hello"
    assert tok_bytes[1] == b" world"

    # Whisper KV-cache autoregressive greedy decode loop (mocked encoder + decoder)
    step = {"n": 0}

    class _EncSess:
        def run(self, _outs, _feed):
            ck = np.zeros((2, 1, 1500, 8), dtype=np.float32)
            cv = np.zeros((2, 1, 1500, 8), dtype=np.float32)
            return [ck, cv]

    class _DecSess:
        def run(self, _outs, feed):
            logits = np.full((1, feed["tokens"].shape[1], 50400), -5.0, dtype=np.float32)
            n = step["n"]
            if n == 0:
                # Language probe -> pick English (50259)
                logits[0, -1, 50259] = 10.0
            elif n == 1:
                logits[0, -1, 0] = 10.0  # "hello"
            elif n == 2:
                logits[0, -1, 1] = 10.0  # " world"
            else:
                logits[0, -1, 50257] = 10.0  # <|endoftext|>
            step["n"] += 1
            return [logits, feed["in_n_layer_self_k_cache"], feed["in_n_layer_self_v_cache"]]

    wb = WhisperVadOnnxAsrBackend.__new__(WhisperVadOnnxAsrBackend)
    wb._asr_lock = threading.Lock()
    wb._enc_session = _EncSess()
    wb._dec_session = _DecSess()
    wb._enc_input_name = "mel"
    wb._enc_output_names = ["ck", "cv"]
    wb._dec_input_names = [
        "tokens",
        "in_n_layer_self_k_cache",
        "in_n_layer_self_v_cache",
        "n_layer_cross_k",
        "n_layer_cross_v",
        "offset",
    ]
    wb._dec_output_names = ["logits", "out_k", "out_v"]
    wb.num_mels = 128
    wb.n_text_layer = 2
    wb.n_text_ctx = 64
    wb.n_text_state = 8
    wb.sot_id = 50258
    wb.eot_id = 50257
    wb.transcribe_id = 50360
    wb.no_timestamps_id = 50364
    wb.max_tokens = 16
    wb.language = "auto"
    wb._lang_tokens = [50259, 50260]
    wb._lang_code_to_id = {"en": 50259, "zh": 50260}
    wb._token_bytes = tok_bytes
    wb._mel_fb = None

    assert wb._transcribe_chunk(wav) == "hello world"


def test_discover_supports_all_new_architecture_families(tmp_path: Path) -> None:
    def _write_pkg(name: str, slot: str, arch: str, model_id: str, files: dict[str, str]):
        zp = tmp_path / name
        with zipfile.ZipFile(zp, "w") as zf:
            zf.writestr(
                "manifest.json",
                json.dumps(
                    {
                        "schemaVersion": 1,
                        "slotId": slot,
                        "architectureFamily": arch,
                        "providerId": f"imported:{slot}:{model_id.replace('-', '_')}",
                        "modelId": model_id,
                        "displayName": model_id,
                        "modelVersion": 1,
                        "runtime": "onnx",
                        "files": files,
                        "contract": {},
                    }
                ),
            )
            for rel in files.values():
                zf.writestr(rel, b"dummy")

    _write_pkg("scene_cls.zip", "scene", "image_classifier_onnx", "places365", {"model": "m.onnx", "labels": "l.txt"})
    _write_pkg("scene_ram.zip", "scene", "ram_tagger_onnx", "ram-plus", {"model": "m.onnx", "tags": "t.txt"})
    _write_pkg("asr_p.zip", "asr", "paraformer_vad_onnx", "paraformer-zh", {"asrModel": "m.onnx", "tokens": "t.txt"})
    _write_pkg("asr_f.zip", "asr", "firered_ctc_vad_onnx", "firered-ctc", {"asrModel": "m.onnx", "tokens": "t.txt"})
    _write_pkg("asr_w.zip", "asr", "whisper_vad_onnx", "whisper-turbo", {"encoderModel": "e.onnx", "decoderModel": "d.onnx", "tokens": "t.txt"})

    selected, _skipped = discover_model_packages(tmp_path)
    # RAM++ must outrank basic image_classifier_onnx on scene slot
    assert selected["scene"].architecture_family == "ram_tagger_onnx"
    assert selected["asr"].architecture_family in {"paraformer_vad_onnx", "firered_ctc_vad_onnx", "whisper_vad_onnx"}

    sel_w, _ = discover_model_packages(tmp_path, selected_models={"asr": "whisper-turbo"})
    assert sel_w["asr"].model_id == "whisper-turbo"
    sel_f, _ = discover_model_packages(tmp_path, selected_models={"asr": "firered-ctc"})
    assert sel_f["asr"].model_id == "firered-ctc"
    sel_p, _ = discover_model_packages(tmp_path, selected_models={"asr": "paraformer-zh"})
    assert sel_p["asr"].model_id == "paraformer-zh"








