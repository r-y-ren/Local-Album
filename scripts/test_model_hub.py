"""Offline unit tests for model_hub.py, Places365 Chinese labels, and BPE vocab pruning."""

from __future__ import annotations

import hashlib
import http.server
import importlib.util
import json
from pathlib import Path
import threading
import zipfile

import numpy as np
import pytest

SCRIPTS_DIR = Path(__file__).resolve().parent


def _load_script(name: str):
    path = SCRIPTS_DIR / f"{name}.py"
    spec = importlib.util.spec_from_file_location(f"test_{name}", path)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_places365_labels_zh_has_exact_365_non_empty_lines() -> None:
    labels_path = SCRIPTS_DIR / "data" / "places365_labels_zh.txt"
    assert labels_path.is_file()
    lines = [ln.strip() for ln in labels_path.read_text(encoding="utf-8").splitlines() if ln.strip()]
    assert len(lines) == 365
    assert lines[0] == "机场跑道"
    assert lines[48] == "海滩"
    assert lines[364] == "禅意花园"


def test_prune_bpe_tokenizer_json_preserves_ids_and_valid_merges() -> None:
    exp = _load_script("export_pc_model_suite")
    tok_json = {
        "added_tokens": [
            {"id": 0, "content": "<s>", "special": True},
            {"id": 1, "content": "<pad>", "special": True},
            {"id": 2, "content": "</s>", "special": True},
            {"id": 3, "content": "<unk>", "special": True},
        ],
        "model": {
            "type": "BPE",
            "unk_token": "<unk>",
            "vocab": {
                "<s>": 0,
                "<pad>": 1,
                "</s>": 2,
                "<unk>": 3,
                "a": 4,
                "b": 5,
                "ab": 6,
                "猫": 7,
                "狗": 8,
                "猫狗": 9,
                "العربية": 10,  # Arabic -> pruned
                "русский": 11,  # Cyrillic -> pruned
            },
            "merges": [
                "a b",
                "猫 狗",
                "a العربية",
                ["狗", "русский"],
            ],
        },
    }
    pruned, kept_ids, stats = exp.prune_bpe_tokenizer_json(
        tok_json,
        keep_cjk=True,
        keep_japanese=True,
        keep_latin=True,
        keep_korean=False,
        min_keep_top_k=4,
    )
    assert stats["originalVocabSize"] == 12
    assert stats["prunedVocabSize"] == 10
    assert stats["removedTokens"] == 2
    assert kept_ids == [0, 1, 2, 3, 4, 5, 6, 7, 8, 9]
    assert "العربية" not in pruned["model"]["vocab"]
    assert "русский" not in pruned["model"]["vocab"]
    assert pruned["model"]["merges"] == ["a b", "猫 狗"]

    emb = np.arange(12 * 4, dtype=np.float32).reshape(12, 4)
    sliced = exp.slice_embedding_matrix(emb, kept_ids)
    assert sliced.shape == (10, 4)
    assert np.array_equal(sliced[9], emb[9])


def test_model_hub_build_catalog_list_and_download_sha256(tmp_path: Path) -> None:
    hub = _load_script("model_hub")

    dist_dir = tmp_path / "dist"
    dist_dir.mkdir()
    zp = dist_dir / "eva02-clip-b16-224.zip"
    with zipfile.ZipFile(zp, "w") as zf:
        zf.writestr(
            "manifest.json",
            json.dumps(
                {
                    "schemaVersion": 1,
                    "slotId": "semantic",
                    "providerId": "imported:semantic:eva02_b16",
                    "modelId": "eva02-clip-b16-224",
                    "displayName": "EVA02-CLIP B/16",
                    "modelVersion": 1,
                }
            ),
        )
        zf.writestr("dummy.bin", b"hello-localalbum-model")

    expected_sha = hashlib.sha256(zp.read_bytes()).hexdigest()
    stage_dir = tmp_path / "hub_stage"
    catalog = hub.build_catalog(dist_dir=dist_dir, out_dir=stage_dir, hf_repo="renyxin/LocalAlbum-Models")
    assert (stage_dir / "catalog.json").is_file()
    readme_path = stage_dir / "README.md"
    assert readme_path.is_file()
    readme_text = readme_path.read_text(encoding="utf-8")
    assert "Mobile Packs (`mobile/`)" in readme_text
    assert "PC Companion Packs (`pc/`)" in readme_text
    assert "Text Companion Packs (`companion_text/`)" in readme_text
    assert "[HF](https://huggingface.co/renyxin/LocalAlbum-Models/resolve/main/mobile/semantic/eva02-clip-b16-224.zip?download=true)" in readme_text
    assert "[Mirror](https://hf-mirror.com/renyxin/LocalAlbum-Models/resolve/main/mobile/semantic/eva02-clip-b16-224.zip?download=true)" in readme_text
    assert (stage_dir / "mobile" / "semantic" / "eva02-clip-b16-224.zip").is_file()

    by_id = {m["id"]: m for m in catalog["models"]}
    entry = by_id["eva02-clip-b16-224"]
    assert entry["available"] is True
    assert entry["sha256"] == expected_sha
    assert "hf-mirror.com" in entry["urls"]["hfMirror"]
    assert "huggingface.co" in entry["urls"]["hf"]

    # Serve stage_dir over local loopback HTTP to verify atomic download + SHA-256 check
    class _QuietHandler(http.server.SimpleHTTPRequestHandler):
        def __init__(self, *args, **kwargs):
            super().__init__(*args, directory=str(stage_dir), **kwargs)

        def log_message(self, format, *args):  # noqa: A002
            return

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _QuietHandler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        dl_dir = tmp_path / "downloads"
        local_entry = dict(entry)
        local_entry["urls"] = {
            "hf": f"http://127.0.0.1:{port}/{entry['repoPath']}",
            "hfMirror": f"http://127.0.0.1:{port}/{entry['repoPath']}",
        }
        dest = hub.download_model_from_catalog(local_entry, out_dir=dl_dir)
        assert dest.is_file()
        assert hashlib.sha256(dest.read_bytes()).hexdigest() == expected_sha

        # Tampered SHA must fail and leave no corrupt destination
        bad_entry = dict(local_entry)
        bad_entry["sha256"] = "0" * 64
        with pytest.raises(ValueError, match="SHA-256 mismatch"):
            hub.download_model_from_catalog(bad_entry, out_dir=tmp_path / "bad_dl")
        assert not (tmp_path / "bad_dl" / dest.name).exists()
    finally:
        server.shutdown()
        server.server_close()
