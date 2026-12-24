#!/usr/bin/env python3
"""Export, losslessly prune vocabularies, and package the offline PC ONNX model suite.

Supported subcommands (each produces a self-contained `.zip` or directory under `--out-dir`
ready for `localalbum-scanner serve --model-dir <out-dir>`):

1. `xlmr-clip`  - `xlm-roberta-large-vit-h-14` (`frozen_laion5b_s13b_b90k`, 1024-d,
                  CN+EN+JP **lossless** Unigram vocabulary pruning on XLM-RoBERTa-Large,
                  no quantization required when using `--text-precision fp16` or `fp32`).
2. `wd-tagger`  - `SmilingWolf/wd-eva02-large-tagger-v3` (448x448 ONNX + optional EN->ZH CSV).
3. `antelopev2` - InsightFace `antelopev2` (`scrfd_10g_bnkps.onnx` + `glintr100.onnx`, 512-d).
4. `sensevoice` - `SenseVoice-Small` ONNX + `Silero VAD` ONNX (`asr` slot for video pipeline).
5. `ppocr`      - `ppocr-v6det-v5rec.zip` (PP-OCR v6 Small Det + v5 Mobile Rec, aligned BGR/v2 contract).

`all` downloads and packages all 5 slots into `--out-dir` in one command.
Note: Network downloads occur ONLY when explicitly invoked with `--download` (or `all`).
"""

from __future__ import annotations

import argparse
import copy
import json
import os
import re
import shutil
import sys
import tempfile
import unicodedata
import urllib.request
import zipfile
from pathlib import Path
from typing import Any

import numpy as np

DEFAULT_PPOCR_URL = (
    "https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip"
)

SPACE_MARKER = "\u2581"
_BYTE_TOKEN_RE = re.compile(r"^<0x[0-9A-Fa-f]{2}>$")
_DEFAULT_SPECIAL_PIECES = frozenset({"<s>", "</s>", "<pad>", "<unk>", "<mask>", "<bos>", "<eos>"})
MAX_ANDROID_ZIP_BYTES = 2 * 1024 * 1024 * 1024 - (8 * 1024 * 1024)  # conservative < 2 GiB
MAX_TEXT_ASSET_BYTES = 32 * 1024 * 1024


# ---------------------------------------------------------------------------
# Lossless SentencePiece Unigram Vocabulary Pruning (zero weight modification)
# ---------------------------------------------------------------------------


def _is_retained_char(
    ch: str,
    *,
    keep_cjk: bool = True,
    keep_japanese: bool = True,
    keep_latin: bool = True,
    keep_korean: bool = False,
) -> bool:
    cp = ord(ch)
    if ch == SPACE_MARKER:
        return True
    # Basic ASCII printable (letters, digits, punctuation, space)
    if 0x20 <= cp <= 0x7E:
        return True
    if keep_latin:
        # Latin-1 Supplement & Latin Extended-A/B (accented loanwords, math/currency symbols)
        if 0x00A0 <= cp <= 0x024F:
            return True
    if keep_cjk:
        if (
            0x3000 <= cp <= 0x303F  # CJK symbols & punctuation
            or 0x3400 <= cp <= 0x4DBF  # CJK Unified Ideographs Extension A
            or 0x4E00 <= cp <= 0x9FFF  # CJK Unified Ideographs
            or 0xF900 <= cp <= 0xFAFF  # CJK Compatibility Ideographs
            or 0xFE30 <= cp <= 0xFE4F  # CJK Compatibility Forms
            or 0xFF00 <= cp <= 0xFFEF  # Halfwidth and Fullwidth Forms
            or 0x20000 <= cp <= 0x2A6DF  # CJK Unified Ideographs Extension B
        ):
            return True
    if keep_japanese:
        if (
            0x3040 <= cp <= 0x309F  # Hiragana
            or 0x30A0 <= cp <= 0x30FF  # Katakana
            or 0x31F0 <= cp <= 0x31FF  # Katakana Phonetic Extensions
        ):
            return True
    if keep_korean:
        if (
            0x1100 <= cp <= 0x11FF
            or 0x3130 <= cp <= 0x318F
            or 0xAC00 <= cp <= 0xD7AF
        ):
            return True
    # Common punctuation, superscripts, currency, arrows, math, geometric shapes, pictographs/emoji
    if (
        0x2000 <= cp <= 0x206F
        or 0x2070 <= cp <= 0x209F
        or 0x20A0 <= cp <= 0x20CF
        or 0x2100 <= cp <= 0x27BF
        or 0x1F300 <= cp <= 0x1FAFF
    ):
        return True
    cat = unicodedata.category(ch)
    return cat in ("Nd", "Pc", "Pd", "Pe", "Pf", "Pi", "Po", "Ps")


def should_keep_unigram_piece(
    piece: str,
    *,
    is_special: bool = False,
    keep_cjk: bool = True,
    keep_japanese: bool = True,
    keep_latin: bool = True,
    keep_korean: bool = False,
) -> bool:
    """Return True if a SentencePiece Unigram token belongs to the retained script set."""
    if is_special or piece in _DEFAULT_SPECIAL_PIECES:
        return True
    if not piece:
        return False
    if piece == SPACE_MARKER or _BYTE_TOKEN_RE.match(piece):
        return True
    return all(
        _is_retained_char(
            ch,
            keep_cjk=keep_cjk,
            keep_japanese=keep_japanese,
            keep_latin=keep_latin,
            keep_korean=keep_korean,
        )
        for ch in piece
    )


def prune_unigram_tokenizer_json(
    tokenizer_json: dict[str, Any],
    *,
    keep_cjk: bool = True,
    keep_japanese: bool = True,
    keep_latin: bool = True,
    keep_korean: bool = False,
    strict_cjk_ascii: bool = False,
    max_vocab_size: int | None = None,
) -> tuple[dict[str, Any], list[int], dict[str, Any]]:
    """Losslessly prune a HuggingFace Unigram `tokenizer.json` (e.g. XLM-RoBERTa / XLM-V).

    Preserves exact relative ordering of retained pieces (so `<s>=0, <pad>=1, </s>=2, <unk>=3`
    remain unchanged), remaps `unk_id`, `added_tokens`, and `post_processor.special_tokens`,
    and returns `(pruned_json, kept_old_ids, stats)`.

    When `strict_cjk_ascii=True`, drops Latin-Extended (`0x00A0..0x024F`) and CJK Ext-A/B so
    huge multilingual vocabs (e.g. MetaCLIP 2 XLM-V 901k) stay focused on ASCII + common CJK +
    Japanese Hiragana/Katakana + byte fallback/specials. When `max_vocab_size` is also set,
    guarantees specials + single-char tokens + all CJK/JP tokens first, then fills remaining
    budget with the highest-score multi-char ASCII tokens.
    """
    pruned = copy.deepcopy(tokenizer_json)
    model = pruned.get("model")
    if not isinstance(model, dict) or not isinstance(model.get("vocab"), list):
        raise ValueError("Expected HuggingFace Unigram tokenizer.json with list `model.vocab`")

    vocab: list[list[Any]] = model["vocab"]
    orig_size = len(vocab)
    old_unk_id = int(model.get("unk_id", 3))

    special_ids: set[int] = {old_unk_id}
    added_tokens = pruned.get("added_tokens") or []
    for entry in added_tokens:
        if isinstance(entry, dict) and isinstance(entry.get("id"), int):
            if 0 <= entry["id"] < orig_size:
                special_ids.add(int(entry["id"]))

    def _is_strict_char(ch: str) -> bool:
        cp = ord(ch)
        if ch == SPACE_MARKER or 0x20 <= cp <= 0x7E:
            return True
        if keep_cjk and (0x3000 <= cp <= 0x303F or 0x4E00 <= cp <= 0x9FFF or 0xFF00 <= cp <= 0xFFEF):
            return True
        if keep_japanese and (0x3040 <= cp <= 0x30FF):
            return True
        return False

    keep_flags: dict[int, tuple[str, float]] = {}
    if strict_cjk_ascii:
        priority_ids: set[int] = set()
        ascii_multi: list[tuple[float, int]] = []
        for old_id, pair in enumerate(vocab):
            if not isinstance(pair, list) or len(pair) < 2:
                continue
            piece = str(pair[0])
            score = float(pair[1])
            is_spec = old_id in special_ids or piece in _DEFAULT_SPECIAL_PIECES
            if is_spec or piece == SPACE_MARKER or _BYTE_TOKEN_RE.match(piece):
                priority_ids.add(old_id)
                continue
            if not piece or not all(_is_strict_char(ch) for ch in piece):
                continue
            body = piece.replace(SPACE_MARKER, "")
            is_ascii_only = bool(body) and all(0x20 <= ord(ch) <= 0x7E for ch in body)
            if is_ascii_only and len(body) > 1:
                ascii_multi.append((score, old_id))
            else:
                priority_ids.add(old_id)

        selected_ids = set(priority_ids)
        if max_vocab_size is not None and len(selected_ids) + len(ascii_multi) > max_vocab_size:
            budget = max(0, max_vocab_size - len(selected_ids))
            ascii_multi.sort(key=lambda t: (-t[0], t[1]))
            selected_ids.update(oid for _, oid in ascii_multi[:budget])
        else:
            selected_ids.update(oid for _, oid in ascii_multi)

        for old_id in sorted(selected_ids):
            pair = vocab[old_id]
            keep_flags[old_id] = (str(pair[0]), float(pair[1]))
    else:
        for old_id, pair in enumerate(vocab):
            if not isinstance(pair, list) or len(pair) < 2:
                continue
            piece = str(pair[0])
            score = float(pair[1])
            is_spec = old_id in special_ids
            if should_keep_unigram_piece(
                piece,
                is_special=is_spec,
                keep_cjk=keep_cjk,
                keep_japanese=keep_japanese,
                keep_latin=keep_latin,
                keep_korean=keep_korean,
            ):
                keep_flags[old_id] = (piece, score)

    kept_old_ids: list[int] = []
    new_vocab: list[list[Any]] = []
    old_to_new: dict[int, int] = {}
    for old_id in sorted(keep_flags.keys()):
        piece, score = keep_flags[old_id]
        new_id = len(new_vocab)
        old_to_new[old_id] = new_id
        kept_old_ids.append(old_id)
        new_vocab.append([piece, score])

    if old_unk_id not in old_to_new:
        raise RuntimeError(f"Failed to retain unk_id={old_unk_id}")

    model["vocab"] = new_vocab
    model["unk_id"] = old_to_new[old_unk_id]

    remapped_added: list[dict[str, Any]] = []
    for entry in added_tokens:
        if not isinstance(entry, dict):
            continue
        old_id = entry.get("id")
        if isinstance(old_id, int) and old_id in old_to_new:
            item = dict(entry)
            item["id"] = old_to_new[old_id]
            remapped_added.append(item)
    if "added_tokens" in pruned:
        pruned["added_tokens"] = remapped_added

    # Remap TemplateProcessing / Sequence post_processor special_tokens IDs if present
    def _remap_pp(node: Any) -> None:
        if not isinstance(node, dict):
            return
        st = node.get("special_tokens")
        if isinstance(st, dict):
            for spec in st.values():
                if isinstance(spec, dict) and isinstance(spec.get("ids"), list):
                    spec["ids"] = [old_to_new.get(int(i), int(i)) for i in spec["ids"]]
        if isinstance(node.get("processors"), list):
            for child in node["processors"]:
                _remap_pp(child)

    _remap_pp(pruned.get("post_processor"))

    stats = {
        "originalVocabSize": orig_size,
        "prunedVocabSize": len(new_vocab),
        "removedTokens": orig_size - len(new_vocab),
        "retentionRatio": round(len(new_vocab) / float(max(orig_size, 1)), 4),
        "unkId": model["unk_id"],
    }
    return pruned, kept_old_ids, stats


def slice_embedding_matrix(weight: np.ndarray, kept_old_ids: list[int]) -> np.ndarray:
    """Slice `[V, D]` token embedding table using `kept_old_ids` without modifying retained rows."""
    arr = np.asarray(weight)
    if arr.ndim != 2:
        raise ValueError(f"Expected 2D embedding matrix [V, D], got shape {arr.shape}")
    idx = np.asarray(kept_old_ids, dtype=np.int64)
    return np.ascontiguousarray(arr[idx])


def prune_bpe_tokenizer_json(
    tokenizer_json: dict[str, Any],
    *,
    keep_cjk: bool = True,
    keep_japanese: bool = True,
    keep_latin: bool = True,
    keep_korean: bool = False,
    min_keep_top_k: int = 32768,
) -> tuple[dict[str, Any], list[int], dict[str, Any]]:
    """Losslessly prune a HuggingFace BPE `tokenizer.json` (e.g. XLM-V 901k for MetaCLIP 2).

    Retains:
    - All `added_tokens` / special tokens
    - Top-`min_keep_top_k` most frequent tokens by ID order (guarantees base alphabet & byte tokens)
    - Tokens whose characters are all in the retained scripts (CJK / JP / Latin / optional KR)
    - Any constituent sub-tokens required to keep surviving merges intact

    Remaps `model.vocab` contiguously, filters `model.merges` so only valid `(a, b) -> a+b`
    triples where all three pieces remain in the kept vocab survive, updates `added_tokens`,
    and returns `(pruned_json, kept_old_ids, stats)` compatible with `slice_embedding_matrix`.
    """
    pruned = copy.deepcopy(tokenizer_json)
    model = pruned.get("model")
    if not isinstance(model, dict) or not isinstance(model.get("vocab"), dict):
        raise ValueError("Expected HuggingFace BPE tokenizer.json with dict `model.vocab`")

    vocab: dict[str, int] = {str(k): int(v) for k, v in model["vocab"].items()}
    orig_size = len(vocab)
    id_to_tok: dict[int, str] = {tid: tok for tok, tid in vocab.items()}

    special_ids: set[int] = set()
    unk_tok = model.get("unk_token")
    if isinstance(unk_tok, str) and unk_tok in vocab:
        special_ids.add(vocab[unk_tok])
    added_tokens = pruned.get("added_tokens") or []
    for entry in added_tokens:
        if isinstance(entry, dict) and isinstance(entry.get("id"), int):
            if 0 <= entry["id"] < orig_size:
                special_ids.add(int(entry["id"]))

    keep_tok_set: set[str] = set()
    for tok, tid in vocab.items():
        if tid in special_ids or tok in _DEFAULT_SPECIAL_PIECES or tid < min_keep_top_k or len(tok) <= 1:
            keep_tok_set.add(tok)
            continue
        if should_keep_unigram_piece(
            tok,
            is_special=False,
            keep_cjk=keep_cjk,
            keep_japanese=keep_japanese,
            keep_latin=keep_latin,
            keep_korean=keep_korean,
        ):
            keep_tok_set.add(tok)

    raw_merges = model.get("merges") or []
    kept_merges: list[Any] = []
    for m in raw_merges:
        if isinstance(m, str):
            parts = m.split(" ", 1)
            if len(parts) != 2:
                continue
            a, b = parts[0], parts[1]
            merged = a + b
            if a in keep_tok_set and b in keep_tok_set and merged in keep_tok_set:
                kept_merges.append(m)
        elif isinstance(m, list) and len(m) >= 2:
            a, b = str(m[0]), str(m[1])
            merged = a + b
            if a in keep_tok_set and b in keep_tok_set and merged in keep_tok_set:
                kept_merges.append([a, b])

    kept_old_ids = sorted(tid for tid, tok in id_to_tok.items() if tok in keep_tok_set)
    old_to_new: dict[int, int] = {old_id: new_id for new_id, old_id in enumerate(kept_old_ids)}
    model["vocab"] = {id_to_tok[old_id]: new_id for new_id, old_id in enumerate(kept_old_ids)}
    model["merges"] = kept_merges

    if "added_tokens" in pruned:
        remapped_added: list[dict[str, Any]] = []
        for entry in added_tokens:
            if not isinstance(entry, dict):
                continue
            oid = entry.get("id")
            if isinstance(oid, int) and oid in old_to_new:
                item = dict(entry)
                item["id"] = old_to_new[oid]
                remapped_added.append(item)
        pruned["added_tokens"] = remapped_added

    # Remap TemplateProcessing / Sequence post_processor special_tokens IDs if present
    def _remap_pp(node: Any) -> None:
        if not isinstance(node, dict):
            return
        st = node.get("special_tokens")
        if isinstance(st, dict):
            for spec in st.values():
                if isinstance(spec, dict) and isinstance(spec.get("ids"), list):
                    spec["ids"] = [old_to_new.get(int(i), int(i)) for i in spec["ids"]]
        if isinstance(node.get("processors"), list):
            for child in node["processors"]:
                _remap_pp(child)

    _remap_pp(pruned.get("post_processor"))

    stats = {
        "originalVocabSize": orig_size,
        "prunedVocabSize": len(kept_old_ids),
        "removedTokens": orig_size - len(kept_old_ids),
        "originalMerges": len(raw_merges),
        "prunedMerges": len(kept_merges),
        "retentionRatio": round(len(kept_old_ids) / float(max(orig_size, 1)), 4),
    }
    return pruned, kept_old_ids, stats


def convert_onnx_model_weights_to_fp16_storage_in_memory(
    model: Any,
    *,
    min_elements: int = 4096,
) -> dict[str, int]:
    """In-memory version of `convert_onnx_weights_to_fp16_storage` (avoids >2 GiB FP32 save)."""
    from onnx import TensorProto, helper, numpy_helper

    graph = model.graph

    init_by_name = {init.name: init for init in graph.initializer}
    consumers: dict[str, list[tuple[int, int]]] = {}
    for n_idx, node in enumerate(graph.node):
        for i_idx, inp_name in enumerate(node.input):
            if inp_name in init_by_name:
                consumers.setdefault(inp_name, []).append((n_idx, i_idx))

    used_names: set[str] = (
        set(init_by_name.keys())
        | {vi.name for vi in graph.input}
        | {vi.name for vi in graph.output}
        | {vi.name for vi in graph.value_info}
    )
    for node in graph.node:
        used_names.update(node.input)
        used_names.update(node.output)

    def _fresh_name(base: str) -> str:
        cand = base
        suffix = 0
        while cand in used_names:
            suffix += 1
            cand = f"{base}_{suffix}"
        used_names.add(cand)
        return cand

    converted_gather_tables = 0
    converted_cast_before = 0
    skipped_overflow = 0
    bytes_saved = 0

    new_initializers = []
    casts_before_node: dict[int, list[Any]] = {}
    casts_after_node: dict[int, list[Any]] = {}

    for init in graph.initializer:
        if init.data_type != TensorProto.FLOAT or len(init.dims) < 2:
            new_initializers.append(init)
            continue
        n_elem = 1
        for d in init.dims:
            n_elem *= int(d)
        if n_elem < min_elements:
            new_initializers.append(init)
            continue
        usage = consumers.get(init.name)
        if not usage:
            new_initializers.append(init)
            continue

        arr_f32 = numpy_helper.to_array(init)
        arr_f16 = arr_f32.astype(np.float16)
        if not np.isfinite(arr_f16).all():
            skipped_overflow += 1
            new_initializers.append(init)
            continue

        all_gather_data = all(
            graph.node[n_idx].op_type == "Gather" and i_idx == 0
            for n_idx, i_idx in usage
        )
        bytes_saved += n_elem * 2

        if all_gather_data:
            fp16_init = numpy_helper.from_array(arr_f16, name=init.name)
            new_initializers.append(fp16_init)
            for n_idx, _ in usage:
                g_node = graph.node[n_idx]
                orig_out = g_node.output[0]
                fp16_out = _fresh_name(f"{orig_out}__fp16")
                g_node.output[0] = fp16_out
                cast_node = helper.make_node(
                    "Cast",
                    inputs=[fp16_out],
                    outputs=[orig_out],
                    to=TensorProto.FLOAT,
                    name=_fresh_name(f"{g_node.name or 'Gather'}_cast_fp32"),
                )
                casts_after_node.setdefault(n_idx, []).append(cast_node)
            converted_gather_tables += 1
        else:
            fp16_name = _fresh_name(f"{init.name}__fp16")
            fp16_init = numpy_helper.from_array(arr_f16, name=fp16_name)
            new_initializers.append(fp16_init)
            first_consumer_idx = min(n_idx for n_idx, _ in usage)
            cast_node = helper.make_node(
                "Cast",
                inputs=[fp16_name],
                outputs=[init.name],
                to=TensorProto.FLOAT,
                name=_fresh_name(f"CastWeight_{init.name}_fp32"),
            )
            casts_before_node.setdefault(first_consumer_idx, []).append(cast_node)
            converted_cast_before += 1

    rebuilt_nodes = []
    for n_idx, node in enumerate(graph.node):
        if n_idx in casts_before_node:
            rebuilt_nodes.extend(casts_before_node[n_idx])
        rebuilt_nodes.append(node)
        if n_idx in casts_after_node:
            rebuilt_nodes.extend(casts_after_node[n_idx])

    del graph.initializer[:]
    graph.initializer.extend(new_initializers)
    del graph.node[:]
    graph.node.extend(rebuilt_nodes)
    fp16_init_names = {i.name for i in new_initializers if i.data_type == TensorProto.FLOAT16}
    kept_vi = [vi for vi in graph.value_info if vi.name not in fp16_init_names]
    del graph.value_info[:]
    graph.value_info.extend(kept_vi)

    model.ir_version = min(model.ir_version, 10)
    return {
        "convertedGatherTables": converted_gather_tables,
        "convertedWeightTensors": converted_cast_before,
        "skippedOverflow": skipped_overflow,
        "bytesSaved": bytes_saved,
    }


def convert_onnx_weights_to_fp16_storage(
    src_onnx: Path,
    dst_onnx: Path,
    *,
    min_elements: int = 4096,
) -> dict[str, int]:
    """Store large FP32 ONNX weight initializers as FP16 while executing all math in FP32 on CPU."""
    import onnx

    model = onnx.load(str(src_onnx), load_external_data=True)
    stats = convert_onnx_model_weights_to_fp16_storage_in_memory(model, min_elements=min_elements)
    onnx.save_model(model, str(dst_onnx), save_as_external_data=False)
    return stats


def _write_package_zip_or_dir(
    out_root: Path,
    package_name: str,
    manifest: dict[str, Any],
    members: dict[str, Path | bytes],
    *,
    compress_level: int = 1,
    allow_dir_fallback: bool = True,
) -> Path:
    out_root.mkdir(parents=True, exist_ok=True)
    manifest_bytes = json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8")
    total_bytes = len(manifest_bytes)
    for src in members.values():
        total_bytes += len(src) if isinstance(src, (bytes, bytearray)) else Path(src).stat().st_size

    if total_bytes > MAX_ANDROID_ZIP_BYTES and allow_dir_fallback:
        pkg_dir = out_root / package_name
        tmp_dir = out_root / f".tmp_{package_name}"
        if tmp_dir.exists():
            shutil.rmtree(tmp_dir)
        tmp_dir.mkdir(parents=True, exist_ok=True)
        (tmp_dir / "manifest.json").write_bytes(manifest_bytes)
        for rel, src in members.items():
            dst = tmp_dir / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            if isinstance(src, (bytes, bytearray)):
                dst.write_bytes(bytes(src))
            else:
                shutil.copy2(src, dst)
        if pkg_dir.exists():
            shutil.rmtree(pkg_dir)
        tmp_dir.rename(pkg_dir)
        print(
            f"[OK] Wrote unpacked model package directory {pkg_dir} "
            f"({total_bytes / (1024**2):.1f} MiB; > 2 GiB zip cap, directly supported by pc_scanner)"
        )
        return pkg_dir

    zip_path = out_root / f"{package_name}.zip"
    tmp_zip = out_root / f".tmp_{package_name}.zip"
    with zipfile.ZipFile(tmp_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=compress_level) as zf:
        zf.writestr("manifest.json", manifest_bytes)
        for rel, src in members.items():
            if isinstance(src, (bytes, bytearray)):
                zf.writestr(rel, bytes(src))
            else:
                zf.write(src, arcname=rel)
    tmp_zip.replace(zip_path)
    print(f"[OK] Wrote model package {zip_path} ({zip_path.stat().st_size / (1024**2):.1f} MiB)")
    return zip_path


# ---------------------------------------------------------------------------
# Subcommand 1: xlm-roberta-large-vit-h-14 (lossless CN/EN/JP vocab pruning)
# ---------------------------------------------------------------------------


def cmd_xlmr_clip(args: argparse.Namespace) -> int:
    try:
        import onnx
        import open_clip
        import torch
        from transformers import AutoTokenizer
    except ImportError as exc:
        print(
            f"Missing dependency ({exc}). Install on your 4070 workstation:\n"
            "  pip install torch open_clip_torch transformers onnx onnxruntime-gpu onnxconverter-common",
            file=sys.stderr,
        )
        return 2

    model_name = "xlm-roberta-large-ViT-H-14"
    pretrained = args.pretrained or "frozen_laion5b_s13b_b90k"
    hf_tok_id = args.hf_tokenizer or "xlm-roberta-large"
    max_seq_len = int(args.max_seq_len)

    print(f"[1/5] Loading OpenCLIP {model_name} ({pretrained}) ...")
    model, _, preprocess = open_clip.create_model_and_transforms(model_name, pretrained=pretrained)
    model.eval()

    # Extract exact normalization mean/std/imageSize from preprocess pipeline
    image_size = 224
    mean = [0.48145466, 0.4578275, 0.40821073]
    std = [0.26862954, 0.26130258, 0.27577711]
    for tfm in getattr(preprocess, "transforms", []):
        cls_name = tfm.__class__.__name__.lower()
        if "normalize" in cls_name:
            mean = [float(x) for x in tfm.mean]
            std = [float(x) for x in tfm.std]
        elif "centercrop" in cls_name:
            sz = tfm.size
            image_size = int(sz[0] if isinstance(sz, (tuple, list)) else sz)

    print(f"[2/5] Pruning Unigram vocabulary (CN={not args.no_cjk}, EN=True, JP={not args.no_jp}, KO={args.keep_ko}) ...")
    tok = AutoTokenizer.from_pretrained(hf_tok_id, use_fast=True)
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        tok_path = tmp / "orig_tokenizer.json"
        tok.backend_tokenizer.save(str(tok_path))
        orig_tok_json = json.loads(tok_path.read_text(encoding="utf-8"))
        pruned_tok_json, kept_old_ids, stats = prune_unigram_tokenizer_json(
            orig_tok_json,
            keep_cjk=not args.no_cjk,
            keep_japanese=not args.no_jp,
            keep_latin=True,
            keep_korean=bool(args.keep_ko),
        )
        print(
            f"      Vocab pruned losslessly: {stats['originalVocabSize']} -> {stats['prunedVocabSize']} "
            f"(removed {stats['removedTokens']} tokens, kept {stats['retentionRatio']*100:.1f}%)"
        )
        pruned_tok_bytes = json.dumps(pruned_tok_json, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if len(pruned_tok_bytes) > MAX_TEXT_ASSET_BYTES:
            raise RuntimeError(f"Pruned tokenizer.json exceeds 32 MiB: {len(pruned_tok_bytes)} bytes")

        hf_transformer = model.text.transformer
        # Ensure standard eager attention for clean static/dynamic ONNX export
        if hasattr(hf_transformer, "set_attn_implementation"):
            try:
                hf_transformer.set_attn_implementation("eager")
            except Exception:
                pass

        # Slice XLM-RoBERTa word embedding table losslessly
        old_emb = hf_transformer.embeddings.word_embeddings
        with torch.no_grad():
            new_weight = torch.from_numpy(
                slice_embedding_matrix(old_emb.weight.detach().cpu().numpy(), kept_old_ids)
            ).to(dtype=old_emb.weight.dtype)
        new_emb = torch.nn.Embedding(
            num_embeddings=new_weight.shape[0],
            embedding_dim=new_weight.shape[1],
            padding_idx=1,
        )
        with torch.no_grad():
            new_emb.weight.copy_(new_weight)
        hf_transformer.embeddings.word_embeddings = new_emb

        vis_fp16 = args.visual_precision == "fp16"
        txt_fp16 = args.text_precision == "fp16"

        class _VisualWrapper(torch.nn.Module):
            def __init__(self, visual: torch.nn.Module, use_fp16: bool) -> None:
                super().__init__()
                self.visual = visual.half() if use_fp16 else visual
                self.use_fp16 = use_fp16

            def forward(self, image: torch.Tensor) -> torch.Tensor:
                x = image.half() if self.use_fp16 else image
                feats = self.visual(x)
                return torch.nn.functional.normalize(feats.float(), dim=-1)

        class _TextWrapper(torch.nn.Module):
            def __init__(self, text_tower: Any, use_fp16: bool) -> None:
                super().__init__()
                self.text = text_tower.half() if use_fp16 else text_tower
                self.use_fp16 = use_fp16

            def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
                out = self.text.transformer(input_ids=input_ids, attention_mask=attention_mask)
                pooled = self.text.pooler(out, attention_mask)
                if self.use_fp16:
                    pooled = pooled.half()
                projected = self.text.proj(pooled)
                return torch.nn.functional.normalize(projected.float(), dim=-1)

        companion_prec = getattr(args, "companion_precision", "fp16_weights") or "fp16_weights"
        if companion_prec == "same":
            companion_prec = args.text_precision
        companion_only = bool(getattr(args, "companion_only", False))
        need_companion = companion_only or companion_prec != args.text_precision or txt_fp16
        if need_companion and companion_prec == "fp16":
            # Android ONNX Runtime 1.19.2 CPUExecutionProvider lacks MLFloat16 compute kernels for
            # LayerNormalization/Erf/Softmax/MatMul; use lossless FP16-weight storage + FP32 compute.
            companion_prec = "fp16_weights"

        comp_raw = tmp / "text_companion_fp32_raw.onnx"
        if need_companion:
            # Export companion text encoder BEFORE _TextWrapper(..., use_fp16=True) mutates model.text in-place.
            txt_fp32_wrapper = _TextWrapper(model.text, use_fp16=False).eval()
        else:
            txt_fp32_wrapper = None

        with torch.no_grad():
            dummy_img = torch.randn(1, 3, image_size, image_size, dtype=torch.float32)
            # XLM-RoBERTa uses <pad>=1 (NOT 0, which is <s>)
            dummy_ids = torch.full((1, max_seq_len), 1, dtype=torch.long)
            dummy_ids[0, 0] = 0
            dummy_ids[0, 1] = 2
            dummy_mask = torch.zeros(1, max_seq_len, dtype=torch.long)
            dummy_mask[0, :2] = 1

        if txt_fp32_wrapper is not None:
            print(f"[2b/5] Exporting Android-CPU companion text encoder from pristine FP32 (target={companion_prec}) ...")
            torch.onnx.export(
                txt_fp32_wrapper,
                (dummy_ids, dummy_mask),
                str(comp_raw),
                input_names=["input_ids", "attention_mask"],
                output_names=["text_embeddings"],
                dynamic_axes={
                    "input_ids": {0: "batch_size"},
                    "attention_mask": {0: "batch_size"},
                    "text_embeddings": {0: "batch_size"},
                },
                opset_version=17,
                do_constant_folding=True,
            )

        def _finalize_onnx(src_onnx: Path, dst_onnx: Path, precision: str) -> Path:
            if precision in ("fp32", "fp16"):
                m = onnx.load(str(src_onnx), load_external_data=True)
                m.ir_version = min(m.ir_version, 10)
                onnx.save_model(m, str(dst_onnx), save_as_external_data=False)
                return dst_onnx
            if precision == "fp16_weights":
                stats_fp16 = convert_onnx_weights_to_fp16_storage(src_onnx, dst_onnx)
                print(
                    f"      fp16_weights: gather_tables={stats_fp16['convertedGatherTables']}, "
                    f"weight_tensors={stats_fp16['convertedWeightTensors']}, "
                    f"saved={stats_fp16['bytesSaved'] / (1024**2):.1f} MiB"
                )
                return dst_onnx
            if precision == "int8":
                from onnxruntime.quantization import QuantType, quantize_dynamic

                # Exclude Gather (word_embeddings) and final CLIP projection head to avoid
                # severe per-tensor quantization collapse; use per-channel symmetric QInt8 on MatMul.
                m_inspect = onnx.load(str(src_onnx), load_external_data=False)
                exclude_nodes = [
                    n.name for n in m_inspect.graph.node if n.name and "/proj/" in n.name
                ]
                quantize_dynamic(
                    model_input=str(src_onnx),
                    model_output=str(dst_onnx),
                    weight_type=QuantType.QInt8,
                    per_channel=True,
                    op_types_to_quantize=["MatMul"],
                    nodes_to_exclude=exclude_nodes,
                    use_external_data_format=False,
                )
                m = onnx.load(str(dst_onnx), load_external_data=True)
                m.ir_version = min(m.ir_version, 10)
                onnx.save_model(m, str(dst_onnx), save_as_external_data=False)
                return dst_onnx
            raise ValueError(f"Unsupported precision: {precision}")

        if companion_only:
            with torch.no_grad():
                emb_dim = int(txt_fp32_wrapper(dummy_ids, dummy_mask).shape[-1])
            comp_final = _finalize_onnx(comp_raw, tmp / "text_model.onnx", companion_prec)
            print(
                f"[4/5] Finalized standalone companion text encoder: "
                f"{comp_final.stat().st_size / (1024**2):.1f} MiB ({companion_prec})"
            )
            companion_manifest = {
                "schemaVersion": 2,
                "slotId": "semantic",
                "mode": "text_only_companion",
                "architectureFamily": "clip_dual_encoder_onnx",
                "providerId": "imported:semantic:xlmr_large_vith14",
                "modelId": "xlm-roberta-large-vit-h-14",
                "displayName": "XLM-R-Large ViT-H/14 (LAION-5B, CN/EN/JP Pruned)",
                "modelVersion": int(args.model_version),
                "runtime": "onnx",
                "files": {
                    "textModel": "text_model.onnx",
                    "tokenizerJson": "tokenizer.json",
                },
                "contract": {
                    "embeddingDim": emb_dim,
                    "contextLength": max_seq_len,
                    "maxSeqLen": max_seq_len,
                    "tokenizerType": "sentencepiece",
                    "lowercase": False,
                    "nfkcNormalize": True,
                    "skipEnglishTranslation": True,
                    "l2Normalize": True,
                    "pooling": "first_output",
                    "sotTokenId": 0,
                    "eotTokenId": 2,
                    "inputBindings": {
                        "input_ids": "input_ids",
                        "attention_mask": "attention_mask",
                        "token_type_ids": None,
                        "dtype": "int64",
                    },
                },
                "description": (
                    f"OpenCLIP {model_name} ({pretrained}), lossless CN/EN/JP vocab-pruned "
                    f"({stats['originalVocabSize']}->{stats['prunedVocabSize']}), "
                    f"companion={companion_prec}"
                ),
            }
            print("[5/5] Packaging standalone text_only_companion ZIP ...")
            _write_package_zip_or_dir(
                Path(args.out_dir),
                "xlm-roberta-large-vit-h-14_text_package",
                companion_manifest,
                {"text_model.onnx": comp_final, "tokenizer.json": pruned_tok_bytes},
                allow_dir_fallback=False,
            )
            return 0

        vis_wrapper = _VisualWrapper(model.visual, vis_fp16).eval()
        txt_wrapper = _TextWrapper(model.text, txt_fp16).eval()

        with torch.no_grad():
            emb_dim = int(vis_wrapper(dummy_img).shape[-1])
            txt_dim = int(txt_wrapper(dummy_ids, dummy_mask).shape[-1])
            assert emb_dim == txt_dim, f"Dim mismatch visual={emb_dim} vs text={txt_dim}"

        vis_raw = tmp / "visual_raw.onnx"
        txt_raw = tmp / "text_raw.onnx"

        print(f"[3/5] Exporting visual encoder (dim={emb_dim}, {image_size}x{image_size}, precision={args.visual_precision}) ...")
        torch.onnx.export(
            vis_wrapper,
            (dummy_img,),
            str(vis_raw),
            input_names=["image"],
            output_names=["image_embeddings"],
            dynamic_axes={"image": {0: "batch_size"}, "image_embeddings": {0: "batch_size"}},
            opset_version=17,
            do_constant_folding=True,
        )

        print(f"[4/5] Exporting pruned text encoder (vocab={stats['prunedVocabSize']}, max_seq_len={max_seq_len}, precision={args.text_precision}) ...")
        torch.onnx.export(
            txt_wrapper,
            (dummy_ids, dummy_mask),
            str(txt_raw),
            input_names=["input_ids", "attention_mask"],
            output_names=["text_embeddings"],
            dynamic_axes={
                "input_ids": {0: "batch_size"},
                "attention_mask": {0: "batch_size"},
                "text_embeddings": {0: "batch_size"},
            },
            opset_version=17,
            do_constant_folding=True,
        )

        vis_name = f"xlmr_vith14_visual_{args.visual_precision}.onnx"
        txt_name = f"xlmr_vith14_text_pruned_{args.text_precision}.onnx"
        vis_final = _finalize_onnx(vis_raw, tmp / vis_name, args.visual_precision)
        txt_final = _finalize_onnx(txt_raw, tmp / txt_name, args.text_precision)

        comp_name: str | None = None
        comp_final: Path | None = None
        if need_companion:
            print(f"[4b/5] Finalizing Android-CPU companion text encoder (precision={companion_prec}) ...")
            comp_name = f"xlmr_vith14_text_pruned_{companion_prec}.onnx"
            comp_final = _finalize_onnx(comp_raw, tmp / comp_name, companion_prec)
            print(
                f"      companion={comp_final.stat().st_size / (1024**2):.1f} MiB ({companion_prec})"
            )

        print(
            f"      visual={vis_final.stat().st_size / (1024**2):.1f} MiB ({args.visual_precision}), "
            f"text={txt_final.stat().st_size / (1024**2):.1f} MiB ({args.text_precision})"
        )

        files_map: dict[str, str] = {
            "visualModel": vis_name,
            "textModel": txt_name,
            "tokenizerJson": "tokenizer.json",
        }
        if comp_name is not None:
            files_map["companionTextModel"] = comp_name

        manifest = {
            "schemaVersion": 2,
            "slotId": "semantic",
            "mode": "full_dual_encoder",
            "architectureFamily": "clip_dual_encoder_onnx",
            "providerId": "imported:semantic:xlmr_large_vith14",
            "modelId": "xlm-roberta-large-vit-h-14",
            "displayName": "XLM-R-Large ViT-H/14 (LAION-5B, CN/EN/JP Pruned)",
            "modelVersion": int(args.model_version),
            "runtime": "onnx",
            "description": (
                f"OpenCLIP {model_name} ({pretrained}), lossless CN/EN/JP vocab-pruned "
                f"({stats['originalVocabSize']}->{stats['prunedVocabSize']}), "
                f"visual={args.visual_precision}, text={args.text_precision}"
                + (f", companion={companion_prec}" if comp_name else "")
            ),
            "files": files_map,
            "contract": {
                "imageSize": image_size,
                "embeddingDim": emb_dim,
                "tokenizerType": "sentencepiece",
                "maxSeqLen": max_seq_len,
                "contextLength": max_seq_len,
                "pooling": "first_output",
                "lowercase": False,
                "nfkcNormalize": True,
                "skipEnglishTranslation": True,
                "l2Normalize": True,
                "sotTokenId": 0,
                "eotTokenId": 2,
                "mean": mean,
                "std": std,
                "inputBindings": {
                    "input_ids": "input_ids",
                    "attention_mask": "attention_mask",
                    "dtype": "int64",
                },
            },
        }
        print("[5/5] Packaging ...")
        members: dict[str, Path | bytes] = {
            vis_name: vis_final,
            txt_name: txt_final,
            "tokenizer.json": pruned_tok_bytes,
        }
        if comp_name is not None and comp_final is not None:
            members[comp_name] = comp_final
        _write_package_zip_or_dir(
            Path(args.out_dir),
            "xlm-roberta-large-vit-h-14",
            manifest,
            members,
        )
    return 0


# ---------------------------------------------------------------------------
# Subcommand 2: SmilingWolf/wd-eva02-large-tagger-v3
# ---------------------------------------------------------------------------


def cmd_wd_tagger(args: argparse.Namespace) -> int:
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        if args.src_dir:
            src = Path(args.src_dir).expanduser().resolve()
            model_file = src / "model.onnx"
            tags_file = src / "selected_tags.csv"
        elif args.download:
            repo_id = args.repo_id or "SmilingWolf/wd-eva02-large-tagger-v3"
            print(f"Downloading {repo_id} ...")
            model_file = _hf_download(repo_id, "model.onnx", tmp)
            tags_file = _hf_download(repo_id, "selected_tags.csv", tmp)
        else:
            print("Provide --src-dir <dir with model.onnx & selected_tags.csv> or --download", file=sys.stderr)
            return 2

        if not model_file.is_file() or not tags_file.is_file():
            print(f"Missing model.onnx or selected_tags.csv under {model_file.parent}", file=sys.stderr)
            return 2

        files_map: dict[str, str] = {
            "model": "model.onnx",
            "tags": "selected_tags.csv",
        }
        members: dict[str, Path | bytes] = {
            "model.onnx": model_file,
            "selected_tags.csv": tags_file,
        }
        if args.zh_csv:
            zh_path = Path(args.zh_csv).expanduser().resolve()
            if not zh_path.is_file():
                print(f"ZH translation CSV not found: {zh_path}", file=sys.stderr)
                return 2
            files_map["tagTranslations"] = "tag_translations_zh.csv"
            members["tag_translations_zh.csv"] = zh_path
        else:
            default_zh = (
                Path(__file__).resolve().parent.parent
                / "pc_scanner"
                / "src"
                / "localalbum_scanner"
                / "data"
                / "wd_tag_translations_zh.csv"
            )
            if default_zh.is_file():
                files_map["tagTranslations"] = "tag_translations_zh.csv"
                members["tag_translations_zh.csv"] = default_zh

        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "multilabel_tagger_onnx",
            "providerId": "imported:scene:wd_eva02_large_tagger_v3",
            "modelId": "wd-eva02-large-tagger-v3",
            "displayName": "WD EVA02-Large Tagger v3 (448, Danbooru)",
            "modelVersion": 4,
            "runtime": "onnx",
            "description": "Uncensored multi-label Danbooru tagger (general, character, rating)",
            "files": files_map,
            "contract": {
                "imageSize": 448,
                "colorOrder": "bgr",
                "scale": 1.0,
                "generalThreshold": float(args.general_threshold),
                "characterThreshold": float(args.character_threshold),
                "maxTags": int(args.max_tags),
                "includeRating": True,
            },
        }
        _write_package_zip_or_dir(Path(args.out_dir), "wd-eva02-large-tagger-v3", manifest, members)
    return 0


# ---------------------------------------------------------------------------
# Subcommand 3: InsightFace antelopev2 (SCRFD-10G + Glint360k-R100, 512-d)
# ---------------------------------------------------------------------------


def _hf_download(repo_id: str, filename: str, local_dir: Path) -> Path:
    from huggingface_hub import hf_hub_download

    endpoint = os.environ.get("HF_ENDPOINT") or None
    downloaded = hf_hub_download(
        repo_id=repo_id,
        filename=filename,
        endpoint=endpoint,
    )
    return Path(downloaded)


def cmd_antelopev2(args: argparse.Namespace) -> int:
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        if args.src_dir:
            src = Path(args.src_dir).expanduser().resolve()
            if not src.is_dir():
                print(f"antelopev2 --src-dir does not exist: {src}", file=sys.stderr)
                return 2
            det = next(
                (
                    src / n
                    for n in ("scrfd_10g_bnkps.onnx", "det_10g.onnx", "detection/model.onnx")
                    if (src / n).is_file()
                ),
                None,
            )
            rec = next(
                (
                    src / n
                    for n in ("glintr100.onnx", "w600k_r50.onnx", "recognition/model.onnx")
                    if (src / n).is_file()
                ),
                None,
            )
            if det is None or rec is None:
                print(f"Missing SCRFD detector or glintr100.onnx in {src}", file=sys.stderr)
                return 2
            det_name = "scrfd_10g_bnkps.onnx" if det.name == "model.onnx" else det.name
            rec_name = "glintr100.onnx" if rec.name == "model.onnx" else rec.name
        elif args.download:
            repo_id = args.repo_id or "immich-app/antelopev2"
            print(f"Downloading antelopev2 from {repo_id} ...")
            det = _hf_download(repo_id, "detection/model.onnx", tmp)
            rec = _hf_download(repo_id, "recognition/model.onnx", tmp)
            det_name = "scrfd_10g_bnkps.onnx"
            rec_name = "glintr100.onnx"
        else:
            print(
                "Provide --src-dir <extracted antelopev2 dir> or --download",
                file=sys.stderr,
            )
            return 2

        manifest = {
            "schemaVersion": 1,
            "slotId": "face",
            "architectureFamily": "scrfd_arcface_onnx",
            "providerId": "imported:face:insightface_antelopev2",
            "modelId": "insightface-antelopev2",
            "displayName": "InsightFace AntelopeV2 (SCRFD-10G + Glint360K-R100)",
            "modelVersion": 1,
            "runtime": "onnx",
            "description": "High-accuracy 512-d face detection & recognition (drop-in compatible with Android & PC)",
            "files": {
                "detectorModel": det_name,
                "recognizerModel": rec_name,
            },
            "contract": {
                "detInputSize": 640,
                "recInputSize": 112,
                "embeddingDim": 512,
                "supportsFivePointLandmarks": True,
                "scrfdStrides": [8, 16, 32],
                "scrfdNumAnchors": 2,
            },
        }
        _write_package_zip_or_dir(
            Path(args.out_dir),
            "insightface-antelopev2",
            manifest,
            {det_name: det, rec_name: rec},
        )
    return 0


# ---------------------------------------------------------------------------
# Subcommand 4: SenseVoice-Small + Silero VAD (pure ONNX ASR)
# ---------------------------------------------------------------------------


def cmd_sensevoice(args: argparse.Namespace) -> int:
    with tempfile.TemporaryDirectory() as td:
        tmp = Path(td)
        cmvn: Path | None = None
        if args.src_dir:
            src = Path(args.src_dir).expanduser().resolve()
            if not src.is_dir():
                print(f"sensevoice --src-dir does not exist: {src}", file=sys.stderr)
                return 2
            pref_order = (
                ("model.int8.onnx", "model_quant.onnx", "model.onnx")
                if getattr(args, "precision", "int8") == "int8"
                else ("model.onnx", "model.int8.onnx", "model_quant.onnx")
            )
            asr = next((src / n for n in pref_order if (src / n).is_file()), None)
            tokens = src / "tokens.txt"
            if asr is None or not tokens.is_file():
                print(f"Missing SenseVoice model ONNX or tokens.txt in {src}", file=sys.stderr)
                return 2
            cand_cmvn = src / "am.mvn"
            if cand_cmvn.is_file():
                cmvn = cand_cmvn
            vad = Path(args.vad_onnx).expanduser().resolve() if args.vad_onnx else (src / "silero_vad.onnx")
        elif args.download:
            repo_id = args.repo_id or "csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
            precision = getattr(args, "precision", "int8")
            asr_filename = "model.int8.onnx" if precision == "int8" else "model.onnx"
            print(f"Downloading SenseVoice-Small ({asr_filename}) from {repo_id} ...")
            asr = _hf_download(repo_id, asr_filename, tmp)
            tokens = _hf_download(repo_id, "tokens.txt", tmp)
            if args.vad_onnx:
                vad = Path(args.vad_onnx).expanduser().resolve()
            else:
                vad_repo = args.vad_repo_id or "onnx-community/silero-vad"
                print(f"Downloading Silero VAD from {vad_repo} ...")
                vad = _hf_download(vad_repo, "onnx/model.onnx", tmp)
        else:
            print(
                "Provide --src-dir <SenseVoice folder> or --download",
                file=sys.stderr,
            )
            return 2

        files_map: dict[str, str] = {"asrModel": asr.name, "tokens": "tokens.txt"}
        members: dict[str, Path | bytes] = {asr.name: asr, "tokens.txt": tokens}

        if cmvn is not None and cmvn.is_file():
            files_map["cmvn"] = "am.mvn"
            members["am.mvn"] = cmvn

        if vad.is_file():
            files_map["vadModel"] = "silero_vad.onnx"
            members["silero_vad.onnx"] = vad
        else:
            print("[WARN] silero_vad.onnx not found; package will fall back to energy-based segmentation.")

        manifest = {
            "schemaVersion": 1,
            "slotId": "asr",
            "architectureFamily": "sensevoice_vad_onnx",
            "providerId": "imported:asr:sensevoice_small_vad",
            "modelId": "sensevoice-small-vad",
            "displayName": "SenseVoice-Small + Silero VAD (zh/en/ja/ko/yue)",
            "modelVersion": 1,
            "runtime": "onnx",
            "description": "100% offline pure-ONNX video speech recognition with VAD timestamps",
            "files": files_map,
            "contract": {
                "numMels": 80,
                "lfrM": 7,
                "lfrN": 6,
                "blankIndex": 0,
                "languageId": 0,
                "textNormId": 14,
                "vadThreshold": 0.5,
                "minSpeechMs": 250,
                "minSilenceMs": 350,
                "maxSegmentMs": 28000,
            },
        }
        _write_package_zip_or_dir(Path(args.out_dir), "sensevoice-small-vad", manifest, members)
    return 0


def _ensure_ppocr_manifest_v2(zip_path: Path) -> bool:
    """Ensure `ppocr-v6det-v5rec.zip` carries v2 BGR contract fields and modelVersion >= 2."""
    with zipfile.ZipFile(zip_path, "r") as zin:
        if "manifest.json" not in zin.namelist():
            raise SystemExit(f"Invalid PP-OCR package (missing manifest.json): {zip_path}")
        manifest = json.loads(zin.read("manifest.json").decode("utf-8"))
        cur_ver = int(manifest.get("modelVersion", 1))
        contract = manifest.setdefault("contract", {})
        needs_update = (
            cur_ver < 2
            or contract.get("colorOrder") != "bgr"
            or contract.get("detThresh") != 0.2
            or contract.get("boxThresh") != 0.45
            or contract.get("unclipRatio") != 1.4
        )
        if not needs_update:
            return False
        manifest["modelVersion"] = max(2, cur_ver)
        contract["colorOrder"] = "bgr"
        contract["detThresh"] = 0.2
        contract["boxThresh"] = 0.45
        contract["unclipRatio"] = 1.4
        new_manifest_bytes = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode(
            "utf-8"
        )
        tmp_path = zip_path.with_suffix(".zip.rewrite.tmp")
        try:
            with zipfile.ZipFile(tmp_path, "w") as zout:
                for info in zin.infolist():
                    out_info = zipfile.ZipInfo(info.filename, date_time=info.date_time)
                    out_info.compress_type = info.compress_type
                    out_info.external_attr = info.external_attr
                    if info.filename == "manifest.json":
                        zout.writestr(out_info, new_manifest_bytes)
                    else:
                        with (
                            zin.open(info, "r") as src,
                            zout.open(out_info, "w", force_zip64=True) as dst,
                        ):
                            shutil.copyfileobj(src, dst, length=1024 * 1024)
            os.replace(tmp_path, zip_path)
        finally:
            tmp_path.unlink(missing_ok=True)
    return True


def cmd_ppocr(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    out_path = out_dir / "ppocr-v6det-v5rec.zip"

    src_zip = getattr(args, "src_zip", None)
    force = bool(getattr(args, "force", False))
    download = bool(getattr(args, "download", False))
    url = str(getattr(args, "url", DEFAULT_PPOCR_URL) or DEFAULT_PPOCR_URL).strip()

    if src_zip:
        src_p = Path(src_zip).expanduser().resolve()
        if not src_p.is_file():
            raise SystemExit(f"PP-OCR source zip not found: {src_p}")
        tmp_path = out_path.with_suffix(".zip.tmp")
        try:
            shutil.copyfile(src_p, tmp_path)
            if not zipfile.is_zipfile(tmp_path):
                raise SystemExit(f"Invalid zip file: {src_p}")
            _ensure_ppocr_manifest_v2(tmp_path)
            os.replace(tmp_path, out_path)
        finally:
            tmp_path.unlink(missing_ok=True)
        print(f"[OK] Wrote model package: {out_path}")
        return 0

    if out_path.is_file() and not force:
        if not zipfile.is_zipfile(out_path):
            raise SystemExit(f"Existing PP-OCR file is corrupted (re-run with --force): {out_path}")
        updated = _ensure_ppocr_manifest_v2(out_path)
        suffix = " (updated manifest to v2)" if updated else ""
        print(f"[OK] Verified model package: {out_path}{suffix}")
        return 0

    if download:
        tmp_path = out_path.with_suffix(".zip.tmp")
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "LocalAlbum-Model-Exporter/1.0"},
        )
        print(f"Downloading PP-OCR package from {url} ...")
        try:
            with urllib.request.urlopen(req, timeout=120) as resp, open(tmp_path, "wb") as dst:
                shutil.copyfileobj(resp, dst, length=1024 * 1024)
            if not zipfile.is_zipfile(tmp_path):
                raise SystemExit(f"Downloaded file is not a valid zip: {url}")
            _ensure_ppocr_manifest_v2(tmp_path)
            os.replace(tmp_path, out_path)
        finally:
            tmp_path.unlink(missing_ok=True)
        print(f"[OK] Wrote model package: {out_path}")
        return 0

    raise SystemExit("Pass --download or --src-zip <path> to package ppocr-v6det-v5rec.zip")


def cmd_all(args: argparse.Namespace) -> int:
    for label, fn, sub_ns in (
        (
            "1/5 xlm-roberta-large-vit-h-14",
            cmd_xlmr_clip,
            argparse.Namespace(
                out_dir=args.out_dir,
                pretrained="frozen_laion5b_s13b_b90k",
                hf_tokenizer="xlm-roberta-large",
                max_seq_len=77,
                visual_precision=args.visual_precision,
                text_precision=args.text_precision,
                companion_precision=args.companion_precision,
                model_version=1,
                no_cjk=False,
                no_jp=False,
                keep_ko=False,
            ),
        ),
        (
            "2/5 wd-eva02-large-tagger-v3",
            cmd_wd_tagger,
            argparse.Namespace(
                out_dir=args.out_dir,
                src_dir=None,
                download=True,
                repo_id="SmilingWolf/wd-eva02-large-tagger-v3",
                zh_csv=args.zh_csv,
                general_threshold=0.35,
                character_threshold=0.85,
                max_tags=32,
            ),
        ),
        (
            "3/5 antelopev2",
            cmd_antelopev2,
            argparse.Namespace(
                out_dir=args.out_dir,
                src_dir=None,
                download=True,
                repo_id="immich-app/antelopev2",
            ),
        ),
        (
            "4/5 sensevoice-small-vad",
            cmd_sensevoice,
            argparse.Namespace(
                out_dir=args.out_dir,
                src_dir=None,
                download=True,
                repo_id="csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17",
                vad_repo_id="onnx-community/silero-vad",
                vad_onnx=None,
                precision=args.asr_precision,
            ),
        ),
        (
            "5/5 ppocr-v6det-v5rec",
            cmd_ppocr,
            argparse.Namespace(
                out_dir=args.out_dir,
                src_zip=None,
                download=True,
                url=getattr(args, "ppocr_url", DEFAULT_PPOCR_URL),
                force=False,
            ),
        ),
    ):
        print(f"\n=== [{label}] ===")
        rc = fn(sub_ns)
        if rc != 0:
            return rc
    return 0


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description="Export & package LocalAlbum offline PC ONNX models.")
    p.add_argument("--out-dir", default="dist/model_packages", help="Output model packages directory")
    p.add_argument(
        "--hf-endpoint",
        default=None,
        help="Optional HuggingFace endpoint/mirror URL (e.g. https://hf-mirror.com)",
    )
    sub = p.add_subparsers(dest="cmd", required=True)

    p_xlmr = sub.add_parser("xlmr-clip", help="Export xlm-roberta-large-vit-h-14 with lossless vocab pruning")
    p_xlmr.add_argument("--pretrained", default="frozen_laion5b_s13b_b90k")
    p_xlmr.add_argument("--hf-tokenizer", default="xlm-roberta-large")
    p_xlmr.add_argument("--max-seq-len", type=int, default=77)
    p_xlmr.add_argument("--visual-precision", choices=["fp16", "fp32", "int8"], default="fp16")
    p_xlmr.add_argument("--text-precision", choices=["fp16", "fp32", "int8"], default="fp16")
    p_xlmr.add_argument(
        "--companion-precision",
        choices=["fp16_weights", "int8", "fp32", "same"],
        default="fp16_weights",
        help=(
            "Precision of Android-CPU text_package.zip encoder "
            "(fp16_weights stores weights in FP16 and runs all math in FP32 for >0.9999 fidelity under 1 GiB)"
        ),
    )
    p_xlmr.add_argument(
        "--companion-only",
        action="store_true",
        help="Export only the standalone Android text_only_companion ZIP without re-exporting the visual encoder",
    )
    p_xlmr.add_argument("--model-version", type=int, default=1)
    p_xlmr.add_argument("--no-cjk", action="store_true")
    p_xlmr.add_argument("--no-jp", action="store_true")
    p_xlmr.add_argument("--keep-ko", action="store_true")
    p_xlmr.set_defaults(func=cmd_xlmr_clip)

    p_wd = sub.add_parser("wd-tagger", help="Package SmilingWolf wd-eva02-large-tagger-v3 ONNX")
    p_wd.add_argument("--src-dir", default=None, help="Local directory with model.onnx & selected_tags.csv")
    p_wd.add_argument("--download", action="store_true", help="Download weights from Hugging Face")
    p_wd.add_argument("--repo-id", default="SmilingWolf/wd-eva02-large-tagger-v3")
    p_wd.add_argument("--zh-csv", default=None, help="Optional static local EN->ZH tag translation CSV")
    p_wd.add_argument("--general-threshold", type=float, default=0.35)
    p_wd.add_argument("--character-threshold", type=float, default=0.85)
    p_wd.add_argument("--max-tags", type=int, default=32)
    p_wd.set_defaults(func=cmd_wd_tagger)

    p_ant = sub.add_parser("antelopev2", help="Package InsightFace antelopev2 (SCRFD-10G + Glint360K-R100)")
    p_ant.add_argument("--src-dir", default=None, help="Extracted antelopev2 folder")
    p_ant.add_argument("--download", action="store_true", help="Download weights from Hugging Face")
    p_ant.add_argument("--repo-id", default="immich-app/antelopev2")
    p_ant.set_defaults(func=cmd_antelopev2)

    p_sv = sub.add_parser("sensevoice", help="Package SenseVoice-Small + Silero VAD ONNX")
    p_sv.add_argument("--src-dir", default=None, help="Folder containing SenseVoice ONNX + tokens.txt")
    p_sv.add_argument("--download", action="store_true", help="Download SenseVoice + Silero VAD from Hugging Face")
    p_sv.add_argument("--repo-id", default="csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17")
    p_sv.add_argument("--vad-repo-id", default="onnx-community/silero-vad")
    p_sv.add_argument("--vad-onnx", default=None, help="Optional path to silero_vad.onnx")
    p_sv.add_argument("--precision", choices=["int8", "fp32"], default="int8")
    p_sv.set_defaults(func=cmd_sensevoice)

    p_ppocr = sub.add_parser("ppocr", help="Download or verify PP-OCR v6 Det + v5 Rec package")
    p_ppocr.add_argument("--src-zip", default=None, help="Existing local ppocr-v6det-v5rec.zip to import & align")
    p_ppocr.add_argument("--download", action="store_true", help="Download official ppocr-v6det-v5rec.zip")
    p_ppocr.add_argument("--url", default=DEFAULT_PPOCR_URL, help="Source URL for ppocr-v6det-v5rec.zip")
    p_ppocr.add_argument("--force", action="store_true", help="Re-download even if ppocr-v6det-v5rec.zip exists")
    p_ppocr.set_defaults(func=cmd_ppocr)

    p_all = sub.add_parser(
        "all",
        help="Download & package all 5 offline PC models (including PP-OCR) into --out-dir",
    )
    p_all.add_argument("--visual-precision", choices=["fp16", "fp32", "int8"], default="fp16")
    p_all.add_argument("--text-precision", choices=["fp16", "fp32", "int8"], default="fp16")
    p_all.add_argument("--companion-precision", choices=["fp16_weights", "int8", "fp32", "same"], default="fp16_weights")
    p_all.add_argument("--asr-precision", choices=["int8", "fp32"], default="int8")
    p_all.add_argument("--zh-csv", default=None, help="Optional static EN->ZH CSV for wd-tagger")
    p_all.add_argument("--ppocr-url", default=DEFAULT_PPOCR_URL, help="Source URL for ppocr-v6det-v5rec.zip")
    p_all.set_defaults(func=cmd_all)

    # Batch A/B/C expanded model recipes (registry + guided export/packaging entrypoints)
    _register_expanded_model_subcommands(sub)
    return p


EXPANDED_MODEL_RECIPES: dict[str, dict[str, Any]] = {
    # ── Batch A: Zero-code drop-in packs ──
    "antelopev2-mobile": {
        "batch": "A",
        "platform": "mobile",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "repoId": "immich-app/antelopev2",
        "outZip": "antelopev2-mobile.zip",
        "notes": "InsightFace antelopev2 (SCRFD-10G + Glint360K-R100) mobile package",
    },
    "buffalo-s": {
        "batch": "A",
        "platform": "both",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "repoId": "deepghs/insightface",
        "outZip": "insightface-buffalo-s.zip",
        "notes": "Lightweight ~16 MB face detection & recognition (SCRFD-500M + MobileFaceNet)",
    },
    "buffalo-m": {
        "batch": "A",
        "platform": "both",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "repoId": "deepghs/insightface",
        "outZip": "insightface-buffalo-m.zip",
        "notes": "Balanced ~110 MB face detection & recognition",
    },
    "auraface-v1": {
        "batch": "A",
        "platform": "both",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "repoId": "fal/AuraFace-v1",
        "detRepoId": "immich-app/antelopev2",
        "outZip": "auraface-v1.zip",
        "notes": "Apache-2.0 commercial-friendly face recognizer paired with SCRFD-10G",
    },
    "ppocr-v5-server": {
        "batch": "A",
        "platform": "pc",
        "slotId": "ocr",
        "architectureFamily": "ppocr_db_ctc_onnx",
        "repoId": "PaddlePaddle/PP-OCRv5_server_det",
        "outZip": "ppocr-v5-server.zip",
        "notes": "PC high-accuracy PP-OCRv5 Server Det + Server Rec (~170 MB)",
    },
    "ppocr-mobile-hybrid": {
        "batch": "A",
        "platform": "mobile",
        "slotId": "ocr",
        "architectureFamily": "ppocr_db_ctc_onnx",
        "repoId": "PaddlePaddle/PP-OCRv5_server_rec",
        "outZip": "ppocr-mobile-v6det-v5srvrec.zip",
        "notes": "Mobile hybrid PP-OCRv6 Small Det + PP-OCRv5 Server Rec (~86 MB)",
    },
    "places365": {
        "batch": "A",
        "platform": "both",
        "slotId": "scene",
        "architectureFamily": "image_classifier_onnx",
        "repoId": "CSAILVision/places365",
        "outZip": "places365-resnet50-zh.zip",
        "labelsFile": "scripts/data/places365_labels_zh.txt",
        "notes": "MIT Places365 365-class scene classifier with bilingual Chinese labels",
    },
    "wd-swinv2-v3": {
        "batch": "A",
        "platform": "pc",
        "slotId": "scene",
        "architectureFamily": "multilabel_tagger_onnx",
        "repoId": "SmilingWolf/wd-swinv2-tagger-v3",
        "outZip": "wd-swinv2-tagger-v3.zip",
        "notes": "PC WD-SwinV2-v3 multi-label tagger (~380 MB)",
    },
    "wd-convnext-v3": {
        "batch": "A",
        "platform": "pc",
        "slotId": "scene",
        "architectureFamily": "multilabel_tagger_onnx",
        "repoId": "SmilingWolf/wd-convnext-tagger-v3",
        "outZip": "wd-convnext-tagger-v3.zip",
        "notes": "PC WD-ConvNeXt-v3 multi-label tagger (~350 MB)",
    },
    "mobileclip2-s2": {
        "batch": "A",
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "apple/MobileCLIP2-S2",
        "outZip": "mobileclip2-s2.zip",
        "notes": "Fast Apple MobileCLIP2-S2 dual encoder for mobile",
    },
    "mobileclip2-s4": {
        "batch": "A",
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "apple/MobileCLIP2-S4",
        "outZip": "mobileclip2-s4.zip",
        "notes": "Apple MobileCLIP2-S4 high-speed PC semantic encoder + text companion",
    },
    "cn-clip-vit-l14-336": {
        "batch": "A",
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "OFA-Sys/chinese-clip-vit-large-patch14-336px",
        "outZip": "cn-clip-vit-l14-336.zip",
        "notes": "Chinese-CLIP ViT-L/14-336 with WordPiece text_package.zip companion",
    },
    # ── Batch B: Unlocked capabilities ──
    "cn-clip-vit-b16-mobile": {
        "batch": "B",
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "OFA-Sys/chinese-clip-vit-base-patch16",
        "outZip": "cn-clip-vit-b16-mobile.zip",
        "tokenizerType": "wordpiece",
        "pooling": "cls",
        "notes": "Native Chinese-CLIP ViT-B/16 for mobile (schema v2 WordPiece)",
    },
    "xlm-roberta-base-mobile": {
        "batch": "B",
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "laion/CLIP-ViT-B-32-xlm-roberta-base-laion5B-s13B-b90k",
        "outZip": "xlm-roberta-base-vit-b32-mobile.zip",
        "tokenizerType": "sentencepiece",
        "pooling": "mean",
        "notes": "Low-filter multilingual LAION-5B ViT-B/32 (pruned Unigram + FP16 weights)",
    },
    "siglip2-base-mobile": {
        "batch": "B",
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "google/siglip2-base-patch16-224",
        "outZip": "siglip2-base-224-mobile.zip",
        "tokenizerType": "sentencepiece",
        "resizeMode": "squash",
        "addBos": False,
        "padTokenId": 0,
        "mean": [0.5, 0.5, 0.5],
        "std": [0.5, 0.5, 0.5],
        "maxSeqLen": 64,
        "notes": "Google SigLIP 2 Base 224 (squash resize, Gemma tokenizer no-BOS)",
    },
    "siglip2-so400m-384": {
        "batch": "B",
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "google/siglip2-so400m-patch14-384",
        "outZip": "siglip2-so400m-384.zip",
        "tokenizerType": "sentencepiece",
        "resizeMode": "squash",
        "addBos": False,
        "padTokenId": 0,
        "mean": [0.5, 0.5, 0.5],
        "std": [0.5, 0.5, 0.5],
        "maxSeqLen": 64,
        "notes": "Google SigLIP 2 SO400M-384 + pruned Android text companion",
    },
    "fg-clip2-base-mobile": {
        "batch": "B",
        "platform": "mobile",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "qihoo360/fg-clip2-base",
        "outZip": "fg-clip2-base-mobile.zip",
        "tokenizerType": "sentencepiece",
        "resizeMode": "squash",
        "addBos": False,
        "padTokenId": 0,
        "mean": [0.5, 0.5, 0.5],
        "std": [0.5, 0.5, 0.5],
        "maxSeqLen": 64,
        "notes": "Qihoo360 FG-CLIP 2 Base fine-grained bilingual mobile encoder",
    },
    "fg-clip2-so400m": {
        "batch": "B",
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "qihoo360/fg-clip2-so400m",
        "outZip": "fg-clip2-so400m.zip",
        "tokenizerType": "sentencepiece",
        "resizeMode": "squash",
        "addBos": False,
        "padTokenId": 0,
        "mean": [0.5, 0.5, 0.5],
        "std": [0.5, 0.5, 0.5],
        "maxSeqLen": 64,
        "notes": "Qihoo360 FG-CLIP 2 SO400M + pruned Android text companion",
    },
    "adaface-ir101": {
        "batch": "B",
        "platform": "both",
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "repoId": "yakhyo/adaface-onnx",
        "outZip": "adaface-ir101.zip",
        "recColorOrder": "bgr",
        "notes": "AdaFace IR-101 (recColorOrder=bgr) for low-light/blurry face clustering",
    },
    "wd-vit-v3-mobile": {
        "batch": "B",
        "platform": "mobile",
        "slotId": "scene",
        "architectureFamily": "multilabel_tagger_onnx",
        "repoId": "SmilingWolf/wd-vit-tagger-v3",
        "outZip": "wd-vit-tagger-v3-mobile-int8.zip",
        "notes": "Mobile WD-ViT-v3 INT8 multi-label tagger",
    },
    "paraformer-zh": {
        "batch": "B",
        "platform": "pc",
        "slotId": "asr",
        "architectureFamily": "paraformer_vad_onnx",
        "repoId": "csukuangfj/sherpa-onnx-paraformer-zh-2024-03-09",
        "vadRepoId": "onnx-community/silero-vad",
        "outZip": "paraformer-zh-vad.zip",
        "notes": "FunASR Paraformer-Zh + Silero VAD (pure ONNX)",
    },
    "firered-asr2-ctc": {
        "batch": "B",
        "platform": "pc",
        "slotId": "asr",
        "architectureFamily": "firered_ctc_vad_onnx",
        "repoId": "csukuangfj2/sherpa-onnx-fire-red-asr2-ctc-zh_en-int8-2026-02-25",
        "vadRepoId": "onnx-community/silero-vad",
        "outZip": "firered-asr2-ctc-vad.zip",
        "notes": "FireRedASR2-CTC zh/en + Silero VAD (pure ONNX)",
    },
    # ── Batch C: New PC architecture families ──
    "ram-plus": {
        "batch": "C",
        "platform": "pc",
        "slotId": "scene",
        "architectureFamily": "ram_tagger_onnx",
        "repoId": "xinyu1205/recognize-anything-plus-model",
        "outZip": "ram-plus-swin-large.zip",
        "notes": "RAM++ Swin-Large 4,585+ bilingual real-world tags (PC only)",
    },
    "whisper-large-v3-turbo": {
        "batch": "C",
        "platform": "pc",
        "slotId": "asr",
        "architectureFamily": "whisper_vad_onnx",
        "repoId": "csukuangfj/sherpa-onnx-whisper-turbo",
        "vadRepoId": "onnx-community/silero-vad",
        "outZip": "whisper-large-v3-turbo-vad.zip",
        "notes": "Whisper Large-v3-Turbo (128-mel, 99 languages) + Silero VAD via sherpa-onnx",
    },
    "metaclip2-worldwide-huge-378": {
        "batch": "C",
        "platform": "pc",
        "slotId": "semantic",
        "architectureFamily": "clip_dual_encoder_onnx",
        "repoId": "onnx-community/metaclip-2-worldwide-huge-378-ONNX",
        "outZip": "metaclip2-worldwide-huge-378.zip",
        "tokenizerType": "sentencepiece",
        "bpePrune": True,
        "notes": "MetaCLIP 2 Worldwide Huge-378 + lossless XLM-V BPE pruned Android companion",
    },
}


def _cmd_package_recipe(recipe_name: str, args: argparse.Namespace) -> int:
    recipe = EXPANDED_MODEL_RECIPES[recipe_name]
    if getattr(args, "describe", False):
        print(json.dumps({"recipe": recipe_name, **recipe}, indent=2, ensure_ascii=False))
        return 0

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    out_zip = out_dir / str(recipe["outZip"])
    arch = str(recipe["architectureFamily"])
    slot = str(recipe["slotId"])
    src_dir = Path(args.src_dir) if getattr(args, "src_dir", None) else None

    # Allow clean packaging from a local exported directory (`--src-dir`) or downloading HF assets
    if arch in ("paraformer_vad_onnx", "firered_ctc_vad_onnx", "whisper_vad_onnx"):
        return _package_sherpa_asr_recipe(recipe_name, recipe, out_zip, src_dir=src_dir, download=bool(args.download), vad_onnx=getattr(args, "vad_onnx", None))
    if arch == "ram_tagger_onnx":
        return _package_ram_plus_recipe(recipe_name, recipe, out_zip, src_dir=src_dir, download=bool(args.download))
    if arch == "scrfd_arcface_onnx":
        return _package_face_recipe(recipe_name, recipe, out_zip, src_dir=src_dir, download=bool(args.download))
    if arch == "multilabel_tagger_onnx":
        return cmd_wd_tagger(
            argparse.Namespace(
                out_dir=str(out_dir),
                src_dir=str(src_dir) if src_dir else None,
                download=bool(args.download),
                repo_id=recipe["repoId"],
                zh_csv=getattr(args, "zh_csv", None),
                general_threshold=0.35,
                character_threshold=0.85,
                max_tags=32,
            )
        )
    if src_dir is None:
        print(
            json.dumps(
                {
                    "recipe": recipe_name,
                    "status": "needs_export_env",
                    "hint": "Run on a GPU workstation with torch/transformers/optimum installed and pass --src-dir <exported_dir> (or use `scripts/model_hub.py download` once published to Hugging Face).",
                    **recipe,
                },
                indent=2,
                ensure_ascii=False,
            )
        )
        return 0
    return _package_generic_dir_recipe(recipe_name, recipe, src_dir, out_zip)


def _package_sherpa_asr_recipe(
    recipe_name: str,
    recipe: dict[str, Any],
    out_zip: Path,
    *,
    src_dir: Path | None,
    download: bool,
    vad_onnx: str | None = None,
) -> int:
    work_dir = src_dir
    if work_dir is None:
        if not download:
            raise SystemExit(f"Pass --src-dir or --download for recipe {recipe_name}")
        from huggingface_hub import snapshot_download  # type: ignore

        work_dir = Path(snapshot_download(repo_id=recipe["repoId"]))
    arch = str(recipe["architectureFamily"])
    manifest_files: dict[str, str] = {}
    payloads: dict[str, Path] = {}
    contract: dict[str, Any] = {"vadThreshold": 0.5, "minSpeechMs": 250, "minSilenceMs": 350}

    tokens = next(iter(sorted(work_dir.rglob("*tokens.txt"))), None)
    if tokens is None:
        raise SystemExit(f"tokens.txt not found in {work_dir}")
    manifest_files["tokens"] = "tokens.txt"
    payloads["tokens.txt"] = tokens

    if arch == "whisper_vad_onnx":
        enc = next(iter(sorted(work_dir.rglob("*encoder*.int8.onnx"))), None) or next(iter(sorted(work_dir.rglob("*encoder*.onnx"))), None)
        dec = next(iter(sorted(work_dir.rglob("*decoder*.int8.onnx"))), None) or next(iter(sorted(work_dir.rglob("*decoder*.onnx"))), None)
        if enc is None or dec is None:
            raise SystemExit(f"Whisper encoder/decoder ONNX not found in {work_dir}")
        manifest_files["encoderModel"] = "encoder.onnx"
        manifest_files["decoderModel"] = "decoder.onnx"
        payloads["encoder.onnx"] = enc
        payloads["decoder.onnx"] = dec
        contract["numMels"] = 128
        contract["language"] = "auto"
    else:
        asr_model = next(iter(sorted(work_dir.rglob("*.int8.onnx"))), None) or next(iter(sorted(work_dir.rglob("model.onnx"))), None)
        if asr_model is None:
            raise SystemExit(f"ASR ONNX model not found in {work_dir}")
        manifest_files["asrModel"] = asr_model.name
        payloads[asr_model.name] = asr_model
        contract["numMels"] = 80
        if arch == "paraformer_vad_onnx":
            contract["lfrM"] = 7
            contract["lfrN"] = 6
        else:
            contract["lfrM"] = 1
            contract["lfrN"] = 1
            contract["blankIndex"] = 0
        mvn = next(iter(sorted(work_dir.rglob("am.mvn"))), None)
        if mvn is not None:
            manifest_files["cmvn"] = "am.mvn"
            payloads["am.mvn"] = mvn

    if vad_onnx:
        vad_p = Path(vad_onnx)
        if vad_p.is_file():
            manifest_files["vadModel"] = "silero_vad.onnx"
            payloads["silero_vad.onnx"] = vad_p
    elif download and recipe.get("vadRepoId"):
        from huggingface_hub import hf_hub_download  # type: ignore

        vad_dl = Path(hf_hub_download(repo_id=str(recipe["vadRepoId"]), filename="onnx/model.onnx"))
        manifest_files["vadModel"] = "silero_vad.onnx"
        payloads["silero_vad.onnx"] = vad_dl

    manifest = {
        "schemaVersion": 1,
        "slotId": "asr",
        "architectureFamily": arch,
        "providerId": f"imported:asr:{recipe_name.replace('-', '_')}",
        "modelId": recipe_name,
        "displayName": recipe["notes"][:80],
        "modelVersion": 1,
        "runtime": "onnx",
        "files": manifest_files,
        "contract": contract,
        "description": recipe["notes"],
    }
    _write_zip_atomic(out_zip, manifest, payloads)
    print(f"[OK] Wrote {out_zip}")
    return 0


def _package_ram_plus_recipe(
    recipe_name: str,
    recipe: dict[str, Any],
    out_zip: Path,
    *,
    src_dir: Path | None,
    download: bool,
) -> int:
    if src_dir is None:
        raise SystemExit(
            "ram-plus requires --src-dir containing exported model.onnx, ram_tag_list.txt "
            "(and optional ram_tag_list_chinese.txt / ram_tag_list_threshold.txt)."
        )
    model_p = src_dir / "model.onnx"
    tags_p = next((p for p in [src_dir / "ram_tag_list.txt", src_dir / "tags.txt"] if p.is_file()), None)
    if not model_p.is_file() or tags_p is None:
        raise SystemExit(f"Expected model.onnx and ram_tag_list.txt in {src_dir}")
    files = {"model": "model.onnx", "tags": "ram_tag_list.txt"}
    payloads: dict[str, Path] = {"model.onnx": model_p, "ram_tag_list.txt": tags_p}
    zh_p = src_dir / "ram_tag_list_chinese.txt"
    if zh_p.is_file():
        files["tagsZh"] = "ram_tag_list_chinese.txt"
        payloads["ram_tag_list_chinese.txt"] = zh_p
    th_p = src_dir / "ram_tag_list_threshold.txt"
    if th_p.is_file():
        files["tagThresholds"] = "ram_tag_list_threshold.txt"
        payloads["ram_tag_list_threshold.txt"] = th_p
    manifest = {
        "schemaVersion": 1,
        "slotId": "scene",
        "architectureFamily": "ram_tagger_onnx",
        "providerId": "imported:scene:ram_plus",
        "modelId": "ram-plus-swin-large",
        "displayName": "RAM++ Swin-Large (4585 tags)",
        "modelVersion": 1,
        "runtime": "onnx",
        "files": files,
        "contract": {
            "imageSize": 384,
            "colorOrder": "rgb",
            "mean": [0.485, 0.456, 0.406],
            "std": [0.229, 0.224, 0.225],
            "defaultThreshold": 0.68,
            "maxTags": 32,
        },
        "description": recipe["notes"],
    }
    _write_zip_atomic(out_zip, manifest, payloads)
    print(f"[OK] Wrote {out_zip}")
    return 0


def _package_face_recipe(
    recipe_name: str,
    recipe: dict[str, Any],
    out_zip: Path,
    *,
    src_dir: Path | None,
    download: bool,
) -> int:
    work_dir = src_dir
    if work_dir is None:
        if not download:
            raise SystemExit(f"Pass --src-dir or --download for face recipe {recipe_name}")
        from huggingface_hub import snapshot_download  # type: ignore

        work_dir = Path(snapshot_download(repo_id=recipe["repoId"]))
    det_p = next(iter(sorted(work_dir.rglob("det_*.onnx"))), None)
    rec_p = next(iter(sorted(work_dir.rglob("*.onnx"))), None)
    # Prefer recognizer names over detector
    for cand in sorted(work_dir.rglob("*.onnx")):
        low = cand.name.lower()
        if any(k in low for k in ("glintr", "w600k", "adaface", "rec", "auraface")) and "det" not in low:
            rec_p = cand
            break
    if det_p is None and download and recipe.get("detRepoId"):
        from huggingface_hub import hf_hub_download  # type: ignore

        det_p = Path(hf_hub_download(repo_id=str(recipe["detRepoId"]), filename="scrfd_10g_bnkps.onnx"))
    if det_p is None or rec_p is None:
        raise SystemExit(f"Could not locate detector & recognizer ONNX in {work_dir}")
    contract: dict[str, Any] = {
        "detInputSize": 640,
        "recInputSize": 112,
        "embeddingDim": 512,
        "supportsFivePointLandmarks": True,
        "scrfdStrides": [8, 16, 32],
        "scrfdNumAnchors": 2,
    }
    if recipe.get("recColorOrder"):
        contract["recColorOrder"] = recipe["recColorOrder"]
    manifest = {
        "schemaVersion": 1,
        "slotId": "face",
        "architectureFamily": "scrfd_arcface_onnx",
        "providerId": f"imported:face:{recipe_name.replace('-', '_')}",
        "modelId": recipe_name,
        "displayName": recipe["notes"][:80],
        "modelVersion": 1,
        "runtime": "onnx",
        "files": {"detectorModel": det_p.name, "recognizerModel": rec_p.name},
        "contract": contract,
        "description": recipe["notes"],
    }
    _write_zip_atomic(out_zip, manifest, {det_p.name: det_p, rec_p.name: rec_p})
    print(f"[OK] Wrote {out_zip}")
    return 0


def _package_generic_dir_recipe(
    recipe_name: str,
    recipe: dict[str, Any],
    src_dir: Path,
    out_zip: Path,
) -> int:
    manifest_path = src_dir / "manifest.json"
    if manifest_path.is_file():
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        payloads = {rel: src_dir / rel for rel in manifest["files"].values()}
        _write_zip_atomic(out_zip, manifest, payloads)
        print(f"[OK] Wrote {out_zip}")
        return 0
    if recipe.get("slotId") == "scene" and recipe.get("architectureFamily") == "image_classifier_onnx":
        model_p = next(iter(sorted(src_dir.rglob("*.onnx"))), None)
        labels_default = Path(__file__).resolve().parent / "data" / "places365_labels_zh.txt"
        labels_p = next(iter(sorted(src_dir.rglob("*labels*.txt"))), labels_default)
        if model_p is None or not labels_p.is_file():
            raise SystemExit(f"Expected ONNX model and labels file in {src_dir}")
        num_classes = len([ln for ln in labels_p.read_text(encoding="utf-8").splitlines() if ln.strip()])
        manifest = {
            "schemaVersion": 1,
            "slotId": "scene",
            "architectureFamily": "image_classifier_onnx",
            "providerId": f"imported:scene:{recipe_name.replace('-', '_')}",
            "modelId": recipe_name,
            "displayName": recipe["notes"][:80],
            "modelVersion": 1,
            "runtime": "onnx",
            "files": {"model": model_p.name, "labels": labels_p.name},
            "contract": {
                "inputWidth": 224,
                "inputHeight": 224,
                "numClasses": num_classes,
                "normalizeMean": [0.485, 0.456, 0.406],
                "normalizeStd": [0.229, 0.224, 0.225],
                "bgrToRgb": False,
                "cropToSquare": True,
                "hasBackgroundClass": False,
            },
            "description": recipe["notes"],
        }
        _write_zip_atomic(out_zip, manifest, {model_p.name: model_p, labels_p.name: labels_p})
        print(f"[OK] Wrote {out_zip}")
        return 0
    raise SystemExit(f"No manifest.json found in {src_dir} for recipe {recipe_name}")


def _write_zip_atomic(out_zip: Path, manifest: dict[str, Any], payloads: dict[str, Path]) -> None:
    tmp_path = out_zip.with_suffix(".zip.tmp")
    try:
        with zipfile.ZipFile(tmp_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            zf.writestr("manifest.json", json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
            for rel, fp in sorted(payloads.items()):
                zf.write(fp, arcname=rel)
        os.replace(tmp_path, out_zip)
    finally:
        tmp_path.unlink(missing_ok=True)


def _register_expanded_model_subcommands(sub: argparse._SubParsersAction[argparse.ArgumentParser]) -> None:
    for r_name, meta in EXPANDED_MODEL_RECIPES.items():
        sp = sub.add_parser(r_name, help=f"[Batch {meta['batch']}] {meta['notes']}")
        sp.add_argument("--src-dir", default=None, help="Local directory containing exported model files")
        sp.add_argument("--download", action="store_true", help="Download upstream weights from Hugging Face")
        sp.add_argument("--vad-onnx", default=None, help="Optional local silero_vad.onnx path (ASR recipes)")
        sp.add_argument("--zh-csv", default=None, help="Optional EN->ZH tag translation CSV")
        sp.add_argument("--describe", action="store_true", help="Print recipe JSON metadata and exit")
        sp.set_defaults(func=lambda ns, _rn=r_name: _cmd_package_recipe(_rn, ns))


def cmd_list_recipes(_args: argparse.Namespace) -> int:
    rows = [{"recipe": k, **v} for k, v in EXPANDED_MODEL_RECIPES.items()]
    print(json.dumps(rows, indent=2, ensure_ascii=False))
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    if getattr(args, "hf_endpoint", None):
        os.environ["HF_ENDPOINT"] = str(args.hf_endpoint).strip().rstrip("/")
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
