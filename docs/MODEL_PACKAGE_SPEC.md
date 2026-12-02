# LocalAlbum Standardized AI Model Package Specification (`manifest.json` v1)

**Status:** Canonical v1 Specification (Milestone M1)  
**Scope:** LocalAlbum (`full` edition) offline/local `.zip` model import across all 4 capability slots (`semantic`, `scene`, `face`, `ocr`).  
**Runtimes Targeted:** ONNX Runtime (`1.19.2` on Android) and TensorFlow Lite (`2.17.0` on Android).

---

## 1. Overview & Design Principles

LocalAlbum (`full` edition) retains all bundled default models under `app/src/main/assets/models/` unchanged and supports importing user-supplied or community-packaged `.zip` model bundles via Android's Storage Access Framework (SAF). Every `.zip` model package is self-contained, declarative, and validated before activation:

1. **Self-contained archive:** All model binaries, vocabularies, label lists, character dictionaries, and optional metadata configs reside inside a single `.zip` file with `manifest.json` at the archive root. No external weight sidecars (`.onnx.data`) or network downloads are permitted.
2. **Fail-closed security:** Archive paths, compression ratios, ONNX Protobuf operator domains, and TFLite FlatBuffer opcodes are strictly validated before any runtime session or staging commit occurs.
3. **Architecture-family contracts:** Each slot binds to an explicit `architectureFamily` and `runtime` so tensor layouts, preprocessing, and postprocessing match the Android runtime providers (`Eva02ClipProvider`, `MobileNetSceneProvider` / scene classifiers, `InsightFaceProvider`, `PaddleOCRProvider`).

---

## 2. Archive Layout & Security Limits

### 2.1 Required Archive Structure

```text
<package>.zip
├── manifest.json            # REQUIRED at archive root
└── <relative/asset/paths>   # Models, vocab/merges, labels, dictionaries, configs
```

- `manifest.json` **MUST** reside at the root of the `.zip` archive (`manifest.json`).
- All paths referenced in `manifest.json` `files` **MUST** be safe relative POSIX paths:
  - Use `/` as the path separator; backslashes (`\`) are forbidden.
  - No `..` path segments and no `.` segments after normalization.
  - No leading `/` (absolute POSIX paths forbidden).
  - No Windows drive prefixes (e.g. `C:`) or colon-prefixed URI schemes.
  - No NUL (`\x00`) or ASCII control characters (`0x00–0x1F`, `0x7F`).
  - No symlink entries (UNIX mode `(external_attr >> 16) & 0o170000 == 0o120000` is rejected).
  - No duplicate normalized entry paths inside the archive.
  - Every file referenced in `manifest.json` `files` **MUST** exist in the archive as a regular, non-empty file.

### 2.2 Resource, Zip-Bomb, and Timeout Limits

Both the Python packager/validator (`scripts/package_model_zip.py`) and the Android SAF importer enforce bounded resource limits:

| Limit | Value | Purpose |
|---|---:|---|
| `MAX_ZIP_ENTRIES` | `64` | Prevent central-directory / entry-count floods |
| `MAX_UNCOMPRESSED_BYTES` | `2,147,483,648` (`2 GiB`) | Cap total extracted payload size |
| `MAX_COMPRESSION_RATIO` | `50x` (for entries `> 1 MiB`) | Reject Zip Bomb decompression expansion |
| `MAX_MANIFEST_BYTES` | `1,048,576` (`1 MiB`) | Bound JSON parsing memory |
| `MAX_TEXT_ASSET_BYTES` | `33,554,432` (`32 MiB`) | Bound `vocab`, `merges`, `labels`, `dictionary`, configs |
| Import / dummy-inference timeout | Bounded per-stage (e.g., `60s` extract, `30s` smoke test) | Prevent UI/worker hangs on malformed graphs |

---

## 3. `manifest.json` v1 Schema

### 3.1 Top-Level Fields

```json
{
  "schemaVersion": 1,
  "slotId": "semantic | scene | face | ocr",
  "architectureFamily": "clip_dual_encoder_onnx | image_classifier_onnx | image_classifier_tflite | scrfd_arcface_onnx | ppocr_db_ctc_onnx",
  "providerId": "imported:<slotId>:<id>",
  "modelId": "<string>",
  "displayName": "<string>",
  "modelVersion": 1,
  "runtime": "onnx | tflite",
  "description": "<optional string>",
  "files": { "<role>": "<relative posix path>" },
  "contract": { "...": "..." }
}
```

| Field | Type | Required | Constraints |
|---|---|---|---|
| `schemaVersion` | `int` | Yes | Must equal `1`. |
| `slotId` | `string` | Yes | One of `"semantic"`, `"scene"`, `"face"`, `"ocr"`. |
| `architectureFamily` | `string` | Yes | Must match `(slotId, runtime)` per Section 3.2. |
| `providerId` | `string` | Yes | Must match `^imported:(semantic\|scene\|face\|ocr):[a-z0-9][a-z0-9._-]{0,63}$` and its `<slotId>` segment **MUST** equal `manifest.slotId`. |
| `modelId` | `string` | Yes | Non-blank string matching `^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$`. |
| `displayName` | `string` | Yes | Non-blank string, length `1..120`. |
| `modelVersion` | `int` | Yes | Integer `>= 1` (used for vector-space and pipeline-scope isolation). |
| `runtime` | `string` | Yes | `"onnx"` or `"tflite"`, matching `architectureFamily`. |
| `description` | `string \| null` | No | Optional human-readable description. |
| `files` | `object<string, string>` | Yes | Slot-specific required and optional relative zip paths. |
| `contract` | `object` | Yes | Slot-specific contract parameters. |

### 3.2 Slot ↔ `architectureFamily` ↔ `runtime` Matrix

| `slotId` | `architectureFamily` | `runtime` |
|---|---|---|
| `semantic` | `clip_dual_encoder_onnx` | `onnx` |
| `scene` | `image_classifier_onnx` | `onnx` |
| `scene` | `image_classifier_tflite` | `tflite` |
| `face` | `scrfd_arcface_onnx` | `onnx` |
| `ocr` | `ppocr_db_ctc_onnx` | `onnx` |

Any other combination is invalid and **MUST** be rejected.

---

## 4. Per-Slot Contracts & Tensor / Pre-Postprocessing Invariants

### 4.1 Slot `semantic` — `clip_dual_encoder_onnx` (`runtime = "onnx"`)

Dual-encoder CLIP / EVA02-CLIP architecture providing normalized image and text embeddings in a shared vector space isolated by `SemanticVectorSpace` (`providerId`, `modelId`, `modelVersion`, `embeddingDim`).

#### `files`
- `visualModel` *(required)*: ONNX visual encoder (`.onnx`).
- `textModel` *(required)*: ONNX text encoder (`.onnx`).
- `vocab` *(required)*: JSON object mapping BPE token strings to integer IDs (`vocab.json`). Must contain entries for `sotTokenId` and `eotTokenId`.
- `merges` *(required)*: UTF-8 BPE merge table (`merges.txt`) containing at least one non-comment merge pair.
- `tokenizerConfig` *(optional)*: JSON tokenizer metadata (`tokenizer_config.json`).

#### `contract`
| Key | Type | Default | Constraint |
|---|---|---|---|
| `imageSize` | `int` | *(required)* | `> 0` (e.g. `224` or `336`) |
| `contextLength` | `int` | `77` | `> 0` |
| `embeddingDim` | `int` | *(required)* | `> 0` (e.g. `512` or `768`) |
| `mean` | `float[3]` | `[0.48145466, 0.4578275, 0.40821073]` | 3 finite floats |
| `std` | `float[3]` | `[0.26862954, 0.26130258, 0.27577711]` | 3 finite floats `> 0` |
| `sotTokenId` | `int` | `49406` | `>= 0` (present in `vocab` values) |
| `eotTokenId` | `int` | `49407` | `>= 0` (present in `vocab` values) |
| `l2Normalize` | `bool` | `true` | boolean |

#### Tensor & Pre/Postprocessing Invariants
- **`visualModel`**:
  - Inputs: exactly 1 non-initializer input of type `FLOAT` (`float32`), rank 4 NCHW `[B, 3, imageSize, imageSize]` (`C == 3`; `H` and `W` must equal `imageSize` if statically specified, or be dynamic/symbolic).
  - Outputs: 1 primary `FLOAT` output of rank 2 `[B, embeddingDim]` or rank 3 `[B, N, embeddingDim]` (trailing dim must equal `embeddingDim` if static; rank-3 tokens are mean-pooled along axis `1`).
  - Preprocessing: scale short side to `imageSize`, center-crop `imageSize × imageSize`, convert to RGB `float32` in `[0, 1]` (`pixel / 255.0`), normalize `(x - mean[c]) / std[c]`, pack NCHW.
- **`textModel`**:
  - Inputs: exactly 1 non-initializer input of type `INT64` (preferred) or `INT32`, rank 2 `[B, contextLength]` (`L == contextLength` if static, or dynamic).
  - Outputs: 1 primary `FLOAT` output of rank 2 `[B, embeddingDim]` (trailing dim must equal `embeddingDim` if static).
  - Preprocessing: BPE-encode text wrapped in `[sotTokenId, ..., eotTokenId]` and pad trailing positions to `contextLength` with `0`.
- Postprocessing: apply L2 normalization when `l2Normalize = true`.

---

### 4.2 Slot `scene` — `image_classifier_onnx` / `image_classifier_tflite`

Single-input image classifier mapping RGB/BGR images to `numClasses` class logits/probabilities and human-readable labels.

#### `files`
- `model` *(required)*: `.onnx` (for `image_classifier_onnx`) or `.tflite` (for `image_classifier_tflite`).
- `labels` *(required)*: UTF-8 newline-delimited label file (`labels.txt`). Lines are split on `\n`/`\r\n`; empty/whitespace-only lines are rejected (ignoring a single trailing EOF newline).

#### `contract`
| Key | Type | Default | Constraint |
|---|---|---|---|
| `inputWidth` | `int` | *(required)* | `> 0` (e.g. `224`) |
| `inputHeight` | `int` | *(required)* | `> 0` (e.g. `224`) |
| `numClasses` | `int` | *(required)* | `> 0` |
| `normalizeMean` | `float[3]` | `[0.0, 0.0, 0.0]` | 3 finite floats |
| `normalizeStd` | `float[3]` | `[1.0, 1.0, 1.0]` | 3 finite floats `> 0` |
| `bgrToRgb` | `bool` | `false` | `true` swaps R/B channels |
| `cropToSquare` | `bool` | `true` | `true` = short-side scale + center crop; `false` = direct resize |
| `hasBackgroundClass` | `bool` | `false` | Controls `labels` ↔ class-index mapping |

#### `hasBackgroundClass` & Label Mapping Rules
- **`hasBackgroundClass = false`**: `numClasses` **MUST** equal `labelsCount`. Output index `i` maps directly to `labels[i]`.
  - Example: `MobileNet-v3-Large.tflite` outputs `[1, 1000]` with `hasBackgroundClass = false` and a 1000-line ILSVRC2012 `labels.txt` (`tench`..`toilet tissue`).
- **`hasBackgroundClass = true`**: Either:
  - `numClasses == labelsCount` (line `0` of `labels` is the background label, e.g. `"background"`), OR
  - `numClasses == labelsCount + 1` (class index `0` is implicit background, and output index `i >= 1` maps to `labels[i - 1]`).

#### Pixel Scaling Invariant
- For `FLOAT` / `FLOAT32` model inputs, raw 8-bit pixel values `[0..255]` are **first scaled by `1 / 255.0` into `[0.0, 1.0]`**, and **then** channel-normalized via `(x - normalizeMean[c]) / normalizeStd[c]`.
  - `[0, 1]` scaling (`MobileNet-v3-Large.tflite`): `normalizeMean = [0.0, 0.0, 0.0]`, `normalizeStd = [1.0, 1.0, 1.0]`.
  - Standard ImageNet normalization: `normalizeMean = [0.485, 0.456, 0.406]`, `normalizeStd = [0.229, 0.224, 0.225]`.
- For `UINT8` quantized models, raw `[0..255]` `uint8` bytes are fed directly without float scaling.

#### Tensor Rules
- **`image_classifier_onnx`** (`runtime = "onnx"`):
  - Input: 1 input (`FLOAT` or `UINT8`), rank 4 NCHW `[B, 3, inputHeight, inputWidth]`.
  - Output: 1 output (`FLOAT`), rank 2 `[B, numClasses]`.
- **`image_classifier_tflite`** (`runtime = "tflite"`):
  - Input: 1 input (`FLOAT32` or `UINT8`), rank 4 NHWC `[1, inputHeight, inputWidth, 3]` (batch `1` or dynamic `-1`).
  - Output: 1 output (`FLOAT32`), rank 2 `[1, numClasses]` (or `[B, numClasses]`).

---

### 4.3 Slot `face` — `scrfd_arcface_onnx` (`runtime = "onnx"`)

Two-stage face detection + 5-point landmark alignment + face recognition embedding pipeline compatible with `InsightFaceProvider` and `InSwapperPlugin`.

#### `files`
- `detectorModel` *(required)*: SCRFD ONNX detector (e.g. `det_10g.onnx`).
- `recognizerModel` *(required)*: ArcFace ONNX recognizer (e.g. `w600k_r50.onnx`).

#### `contract`
| Key | Type | Default | Constraint |
|---|---|---|---|
| `detInputSize` | `int` | `640` | `> 0`, divisible by `max(scrfdStrides)` |
| `recInputSize` | `int` | `112` | `> 0` (`112` for ArcFace / InSwapper template) |
| `embeddingDim` | `int` | `512` | `> 0` (`512` required by `InSwapperPlugin` / `FaceSwapExecutionPolicy`) |
| `supportsFivePointLandmarks` | `bool` | `true` | Must be `true` for `scrfd_arcface_onnx` |
| `scrfdStrides` | `int[]` | `[8, 16, 32]` | Non-empty unique positive ints |
| `scrfdNumAnchors` | `int` | `2` | `> 0` |

#### InSwapper Compatibility Note
- `FaceSwapExecutionPolicy` requires `embeddingDim == 512`, `supportsFivePointLandmarks == true`, and 5-point ArcFace landmark ordering `[leftEye, rightEye, nose, leftMouth, rightMouth]` (aligned to `112 × 112`).

#### Tensor & Pre/Postprocessing Invariants
- **`detectorModel`**:
  - Input: 1 `FLOAT` input, rank 4 NCHW `[B, 3, H, W]` (`B` dynamic or `1`; `C == 3`; `H/W` dynamic or `== detInputSize`).
  - Outputs: `3 * len(scrfdStrides)` `FLOAT` tensors (e.g. `9` outputs for `[8, 16, 32]`), each rank-2 `[N, C]` or rank-3 `[1, N, C]`, covering `C ∈ {1, 4, 10}` (`scores[N,1]`, `bboxes[N,4]`, `kps[N,10]`) for every stride's `N = (detInputSize / stride)^2 * scrfdNumAnchors` (or dynamic `N` verified during dummy inference).
  - Preprocessing: letterbox resize (aspect-preserving, black padding bottom/right) into `detInputSize × detInputSize`, RGB NCHW `FLOAT`, `(pixel - 127.5) / 128.0`.
- **`recognizerModel`**:
  - Input: 1 `FLOAT` input, rank 4 NCHW `[B, 3, recInputSize, recInputSize]`.
  - Output: 1 `FLOAT` output, rank 2 `[B, embeddingDim]` or rank 1 `[embeddingDim]`.
  - Preprocessing: 5-point similarity affine warp to `recInputSize × recInputSize`, RGB NCHW `FLOAT`, `pixel / 127.5 - 1.0`; output L2-normalized.

---

### 4.4 Slot `ocr` — `ppocr_db_ctc_onnx` (`runtime = "onnx"`)

Two-stage PaddleOCR pipeline combining a differentiable binarization (DBNet) text detector and a CTC text recognizer.

#### `files`
- `detectorModel` *(required)*: DBNet ONNX detector (`.onnx`).
- `recognizerModel` *(required)*: CTC ONNX recognizer (`.onnx`).
- `dictionary` *(required)*: UTF-8 newline-delimited character dictionary (`ppocrv5_dict.txt`).
- `detectorConfig` *(optional)*: YAML/JSON detector configuration (e.g. `inference.yml`).
- `recognizerConfig` *(optional)*: YAML/JSON recognizer configuration (e.g. `inference.yml`).

#### `contract`
| Key | Type | Default | Constraint |
|---|---|---|---|
| `detMaxSide` | `int` | `960` | `> 0` and multiple of `32` |
| `detMean` | `float[3]` | `[0.485, 0.456, 0.406]` | 3 finite floats |
| `detStd` | `float[3]` | `[0.229, 0.224, 0.225]` | 3 finite floats `> 0` |
| `recInputHeight` | `int` | `48` | `> 0` |
| `recMaxWidth` | `int` | `1280` | `> 0` |
| `blankIndex` | `int` | `0` | `>= 0` |
| `dictSize` | `int` | *(required)* | `> 0`, must equal parsed `dictionary` token count |

#### Dictionary & Symbolic-Dimension Invariants
- **Preserving `\u3000` in `dictionary`:** Line 1 of `ppocrv5_dict.txt` is the fullwidth ideographic space `'\u3000'` (`18,383` lines total). Parsers **MUST** split lines by `\n` / `\r\n` (stripping only `\r\n`), **MUST NOT** call `.strip()` on token lines, and drop only truly empty `""` lines (such as a trailing EOF newline).
- **Vocabulary alignment (`V >= dictSize + 1`):** CTC decoding reserves `blankIndex` (`0`) and maps `1..dictSize` to `dictionary[idx - 1]` (PaddleOCR exports often include an extra trailing space class, e.g. `V = 18385 >= 18383 + 1`). Static recognizer output dim `V` **MUST** satisfy `V >= dictSize + 1` and `blankIndex < V` (or be dynamic/symbolic and verified via dummy inference).
- **Symbolic channel dimensions on static ONNX protobufs:** Some exported DBNet graphs (e.g. `PP-OCRv6_small_det_infer/inference.onnx`) emit symbolic output shape parameters such as `['ConvTranspose_459_o0__d0', 'ConvTranspose_459_o0__d1', 'ConvTranspose_459_o0__d2', 'ConvTranspose_459_o0__d3']` in the static ONNX `ValueInfoProto`. Static protobuf inspection accepts `dim == 1` OR a symbolic/dynamic dim at channel index `1`, while rejecting any concrete static integer `!= 1`; runtime dummy inference confirms `[1, 1, H, W]`.

#### Tensor & Pre/Postprocessing Invariants
- **`detectorModel`**:
  - Input: 1 `FLOAT` input, rank 4 NCHW `[B, 3, H, W]` (`C == 3`; `H/W` dynamic or positive multiples of `32`).
  - Output: 1 `FLOAT` output, rank 4 `[B, 1, H, W]` (channel `1` or symbolic).
  - Preprocessing: aspect-preserving resize with longest side `<= detMaxSide`, round `H`/`W` to multiples of `32` (`>= 32`), RGB NCHW `FLOAT`, `((pixel / 255.0) - detMean[c]) / detStd[c]`.
- **`recognizerModel`**:
  - Input: 1 `FLOAT` input, rank 4 NCHW `[B, 3, recInputHeight, W]` (`C == 3`, `H == recInputHeight` or dynamic, `W` dynamic or `> 0`).
  - Output: 1 `FLOAT` output, rank 3 `[B, T, V]` (`V >= dictSize + 1` if static).
  - Preprocessing: aspect-preserving resize to height `recInputHeight` and width clamped to `[1, recMaxWidth]`, RGB NCHW `FLOAT`, `pixel / 127.5 - 1.0`, batch right-padded with `0.0`.

---

## 5. Security & Runtime Compatibility Rules

### 5.1 ONNX Protobuf Validation
1. **Real Protobuf parsing (no `"ONNX"` magic header):** Standard ONNX files are binary Protobuf `ModelProto` messages (`0x08 <ir_version> ...`) and do **NOT** start with ASCII `"ONNX"`. Always parse via Protobuf (`onnx.load_model_from_string(..., load_external_data=False)` in Python; wire parser / `OrtSession` in Kotlin).
2. **Allowed domains ONLY (`""`, `"ai.onnx"`, `"ai.onnx.ml"`):**
   - Inspect **both** `model.opset_import[].domain` **and** every `node.domain` across `model.graph` and all nested `GraphProto` attributes (`If`, `Loop`, `Scan` `g`/`graphs` attributes recursively).
   - Reject any custom or vendor domain such as `"com.microsoft"`, `"org.pytorch"`, `"com.example"`, `"trt"`, etc.
   - Android `OrtSession.SessionOptions` must likewise refuse custom operator libraries.
3. **No external tensor data:** Reject any initializer or attribute tensor with `data_location == EXTERNAL` (`TensorProto.EXTERNAL = 1`) so crafted models cannot probe arbitrary device file paths.
4. **ONNX Runtime 1.19.2 IR version compatibility:** `model.ir_version` **MUST** satisfy `1 <= ir_version <= 10` (ONNX IR `v11+` fails to load on Android ORT `1.19.2`). PyTorch 2.x exports must pass `dynamo=False` and `external_data=False` (and `use_external_data_format=False` during quantization).

### 5.2 TFLite FlatBuffer Validation
1. Verify minimum length and FlatBuffer file identifier `buf[4:8] == b"TFL3"`.
2. Validate table offsets and bounds safely; require `subgraphs.length >= 1`.
3. Reject all `CUSTOM` operators: every `OperatorCode` entry must have an empty `custom_code` and effective `builtin_code != 32` (`CUSTOM`).
4. Extract subgraph `0` input/output tensor shapes and dtypes (`FLOAT32`, `UINT8`, etc.) and enforce the slot contract.

---

## 6. CLI Packaging & Validation Examples

### Validate an existing `.zip` model package
```bash
/usr/bin/python3 scripts/package_model_zip.py validate dist/model_packages/eva02-clip-l14-336.zip
```

### Validate + run ONNX Runtime dummy inference (in an environment with both `onnx` and `onnxruntime`)
```bash
# Requires a Python environment with both `onnx` and `onnxruntime` installed:
python scripts/package_model_zip.py validate dist/model_packages/ppocr-v6det-v5rec.zip --verify-ort

# If `onnx` and `onnxruntime` live in separate environments, run validation and ORT probe separately:
python3 scripts/package_model_zip.py validate dist/model_packages/ppocr-v6det-v5rec.zip
<venv>/bin/python -c "import onnxruntime; print(onnxruntime.__version__)"
```

### Pack a `scene` TFLite model package
```bash
/usr/bin/python3 scripts/package_model_zip.py pack \
  --slot scene \
  --architecture image_classifier_tflite \
  --provider-id imported:scene:mobilenet_v3_large \
  --model-id mobilenet-v3-large \
  --display-name "MobileNet V3 Large (ImageNet-1K)" \
  --model-version 1 \
  --model app/src/main/assets/models/MobileNet-v3-Large.tflite \
  --labels scripts/imagenet1k_labels.txt \
  --input-width 224 \
  --input-height 224 \
  --num-classes 1000 \
  --output dist/model_packages/mobilenet-v3-large.zip
```

### Export & package `EVA02-CLIP-B/16@224` directly
```bash
python scripts/export_eva02_b16_onnx.py \
  --output-dir /path/to/export_tmp \
  --package-zip dist/model_packages/eva02-clip-b16-224.zip
```
