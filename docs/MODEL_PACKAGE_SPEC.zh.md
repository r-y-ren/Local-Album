# LocalAlbum 标准化 AI 模型包规范（`manifest.json` v1 & v2）

[English](MODEL_PACKAGE_SPEC.md)

**状态：** 权威 v1 & v2 规范（Milestone M1 + 电脑伴侣扩展）  
**适用范围：** LocalAlbum（`full` 版）四个能力槽位（`semantic`、`scene`、`face`、`ocr`）的本地离线 `.zip` 模型包导入，v2 `text_only_companion` 纯文本搜索伴侣包（`.localalbum/models/<spaceId>/text_package.zip` 与局域网升级包），以及电脑伴侣（`pc_scanner`）离线扩展包。  
**目标运行时：** ONNX Runtime（Android 端 `1.19.2`，电脑伴侣按本机环境）与 TensorFlow Lite（Android 端 `2.17.0`）。

---

## 1. 概述与设计原则

LocalAlbum（`full` 版）默认保留打包在 `app/src/main/assets/models/` 内的内置模型不变，同时支持用户通过 Android 存储访问框架（SAF）离线导入外部或社区封装的 `.zip` 模型包。每个模型包均需自包含、声明式描述并在启用前通过强制安全与契约校验：

1. **完全自包含：** 模型权重、词表、标签列表、字典和可选配置文件必须全部打包在单个 `.zip` 内，根目录放置 `manifest.json`。手机端严禁引用外部权重分片（`.onnx.data`）或触发网络下载。
2. **默认拒绝的安全校验（Fail-closed）：** 必须在创建推理会话或提交 Staging 状态前，严格校验证书路径安全性、压缩率、ONNX Protobuf 算子域以及 TFLite FlatBuffer 算子类型。
3. **架构族契约：** 每个槽位绑定明确的 `architectureFamily` 与 `runtime`，确保张量排布、前后处理与 Android 端 Provider（`Eva02ClipProvider`、`MobileNetSceneProvider`/通用场景分类器、`InsightFaceProvider`、`PaddleOCRProvider`）及电脑伴侣保持一致。

---

## 2. 压缩包布局与安全上限

### 2.1 目录结构要求

```text
<package>.zip
├── manifest.json            # 必须位于压缩包根目录
└── <relative/asset/paths>   # 模型权重、vocab/merges、标签、字典、配置文件等
```

- `manifest.json` **必须** 位于 `.zip` 根目录（即条目的完整归档路径为 `manifest.json`）。
- `manifest.json` 中 `files` 字段引用的全部路径 **必须** 为安全的相对 POSIX 路径：
  - 统一使用 `/` 作为分隔符，禁止出现反斜杠 `\`；
  - 归一化后不得包含 `..` 或 `.` 路径段；
  - 不得以 `/` 开头（禁止绝对路径）；
  - 禁止包含 Windows 盘符前缀（如 `C:`）或冒号 URI 协议前缀；
  - 禁止包含 NUL（`\x00`）及 ASCII 控制字符（`0x00–0x1F`、`0x7F`）；
  - 禁止包含符号链接条目（拒绝 UNIX 模式 `(external_attr >> 16) & 0o170000 == 0o120000`）；
  - 压缩包内归一化后不得存在重复路径条目；
  - `manifest.json` `files` 引用的所有路径**必须**在归档中真实存在且为非空常规文件。

### 2.2 资源、防炸弹与超时限制

Python 打包校验工具（`scripts/package_model_zip.py`）与 Android SAF 导入器均执行以下上限约束：

| 限制项 | 数值 | 目的 |
|---|---:|---|
| `MAX_ZIP_ENTRIES` | `64` | 防止海量文件条目淹没中央目录 |
| `MAX_UNCOMPRESSED_BYTES` | `2,147,483,648`（`2 GiB`） | 限制手机端单包解压总体积 |
| `MAX_COMPRESSION_RATIO` | `50x`（针对 `> 1 MiB` 条目） | 拦截高压缩率 Zip Bomb |
| `MAX_MANIFEST_BYTES` | `1,048,576`（`1 MiB`） | 限制 `manifest.json` 解析内存 |
| `MAX_TEXT_ASSET_BYTES` | `33,554,432`（`32 MiB`） | 限制 `vocab`、`merges`、`tokenizerJson`、`vocabTxt`、`spModel`、`labels`、`tags`、`tagTranslations`、`dictionary` 及配置文件体积 |
| 导入 / 冒烟推理超时 | 分阶段限时（如解压 `60s`、冒烟推理 `30s`） | 防止异常计算图卡死 UI 或 Worker |

---

## 3. `manifest.json` 结构定义（v1 & v2）

### 3.1 顶层字段

```json
{
  "schemaVersion": "1 | 2",
  "slotId": "semantic | scene | face | ocr",
  "mode": "full_dual_encoder | text_only_companion（仅 v2 semantic）",
  "architectureFamily": "clip_dual_encoder_onnx | image_classifier_onnx | image_classifier_tflite | multilabel_tagger_onnx | scrfd_arcface_onnx | ppocr_db_ctc_onnx",
  "providerId": "imported:<slotId>:<id>",
  "modelId": "<string>",
  "displayName": "<string>",
  "modelVersion": 1,
  "runtime": "onnx | tflite",
  "description": "<可选描述>",
  "files": { "<role>": "<相对 posix 路径>" },
  "contract": { "...": "..." }
}
```

| 字段 | 类型 | 必填 | 约束说明 |
|---|---|---|---|
| `schemaVersion` | `int` | 是 | 必须为 `1` 或 `2`。 |
| `slotId` | `string` | 是 | 手机端取 `"semantic"`、`"scene"`、`"face"`、`"ocr"`（电脑伴侣另见第 7 节 `"asr"`）。 |
| `mode` | `string \| null` | 否 | 仅 v2 `semantic` 可用：`"full_dual_encoder"`（默认）或 `"text_only_companion"`。`schemaVersion == 1` 时必须省略或为 `"full_dual_encoder"`。 |
| `architectureFamily` | `string` | 是 | 必须符合 3.2 节 `(slotId, runtime)` 对应关系。 |
| `providerId` | `string` | 是 | 必须匹配 `^imported:(semantic\|scene\|face\|ocr):[a-z0-9][a-z0-9._-]{0,63}$`，且 `<slotId>` 段必须与 `manifest.slotId` 一致。 |
| `modelId` | `string` | 是 | 非空字符串，匹配 `^[a-zA-Z0-9][a-zA-Z0-9._:@/-]{0,127}$`。 |
| `displayName` | `string` | 是 | 非空字符串，长度 `1..120`。 |
| `modelVersion` | `int` | 是 | 整数 `>= 1`（参与语义空间 ID 与阶段升级状态隔离）。 |
| `runtime` | `string` | 是 | `"onnx"` 或 `"tflite"`，与 `architectureFamily` 对应。 |
| `description` | `string \| null` | 否 | 可选可读描述。 |
| `files` | `object<string, string>` | 是 | 按槽位声明必需和可选的包内相对路径。禁止使用保留名称 `"manifest.json"`、`"import_meta.json"`。 |
| `contract` | `object` | 是 | 按槽位声明前后处理与张量契约参数。 |

### 3.2 槽位 ↔ `architectureFamily` ↔ `runtime` 合法矩阵

| `slotId` | `architectureFamily` | `runtime` |
|---|---|---|
| `semantic` | `clip_dual_encoder_onnx` | `onnx` |
| `scene` | `image_classifier_onnx` | `onnx` |
| `scene` | `image_classifier_tflite` | `tflite` |
| `scene` | `multilabel_tagger_onnx` | `onnx` |
| `face` | `scrfd_arcface_onnx` | `onnx` |
| `ocr` | `ppocr_db_ctc_onnx` | `onnx` |

其余任何组合在导入校验时**必须**被拒绝（电脑伴侣专用扩展见第 7 节）。

### 3.3 `manifest.json` v2 扩展（`mode`、分词器与输入绑定）

`schemaVersion: 2` 将 `semantic` 槽位扩展至支持轻量级**纯文本伴侣查询编码器**（`mode = "text_only_companion"`），并支持 `WordPiece` 与 `SentencePiece` 分词器、多张量文本输入、池化策略（`pooling`）以及 `skipEnglishTranslation`。

#### v1 与 v2 兼容性规则
1. **`schemaVersion == 1`（严格向后兼容）**：
   - `mode` **必须** 省略或为 `"full_dual_encoder"`；若设置为 `"text_only_companion"` 必须拒绝。
   - `visualModel`、`vocab`、`merges` 与 `contract.imageSize` 仍为必填。
   - v2 专属 `files` 角色（`tokenizerJson`、`vocabTxt`、`spModel`）以及 v2 专属 `contract` 键（`tokenizerType`、`maxSeqLen`、`lowercase`、`nfkcNormalize`、`skipEnglishTranslation`、`pooling`、`inputBindings`、`resizeMode`、`addBos`、`padTokenId`）在 `schemaVersion == 1` 下必须拒绝。
2. **`schemaVersion == 2`**：
   - `semantic` 槽位 `mode` 默认为 `"full_dual_encoder"`（`scene`/`face`/`ocr` 保持省略）。
   - `mode = "text_only_companion"` **仅限** `slotId == "semantic"`（`architectureFamily == "clip_dual_encoder_onnx"`、`runtime == "onnx"`）；用于其他槽位必须拒绝。
   - `text_only_companion` 包**严禁**在 `manifest.files` 中包含 `visualModel`，且仅注册至手机端 `TextCompanionRegistry`（供搜索词编码），不会覆盖手机本地的 `CapabilityRegistryV2` `"semantic"` 图片端推理模型。

#### 标准 v2 `text_only_companion` 示例

```json
{
  "schemaVersion": 2,
  "slotId": "semantic",
  "mode": "text_only_companion",
  "architectureFamily": "clip_dual_encoder_onnx",
  "providerId": "imported:semantic:siglip2_base",
  "modelId": "siglip2-base-patch16-224",
  "displayName": "SigLIP2 Base (Text Companion)",
  "modelVersion": 1,
  "runtime": "onnx",
  "files": {
    "textModel": "text_model.onnx",
    "tokenizerJson": "tokenizer.json"
  },
  "contract": {
    "embeddingDim": 768,
    "contextLength": 64,
    "maxSeqLen": 64,
    "tokenizerType": "sentencepiece",
    "lowercase": true,
    "nfkcNormalize": true,
    "skipEnglishTranslation": true,
    "l2Normalize": true,
    "pooling": "eos",
    "inputBindings": {
      "input_ids": "input_ids",
      "attention_mask": "attention_mask",
      "token_type_ids": null,
      "dtype": "int64"
    }
  }
}
```

---

## 4. 各槽位契约与张量/前后处理不变量

### 4.1 槽位 `semantic` — `clip_dual_encoder_onnx`（`runtime = "onnx"`）

双塔 CLIP / EVA02-CLIP 架构（`mode = "full_dual_encoder"`）或纯文本搜索伴侣（`mode = "text_only_companion"`，仅 v2），在由 `(providerId, modelId, modelVersion, embeddingDim)` 共同隔离的 `SemanticVectorSpace` 内产出归一化嵌入向量。

#### 按 `(mode, tokenizerType)` 划分的 `files` 矩阵
- `visualModel` *（条件必填）*：ONNX 视觉编码器（`.onnx`）。`mode == "full_dual_encoder"` 时**必填**；`mode == "text_only_companion"` 时**禁止出现**。
- `textModel` *（必填）*：ONNX 文本编码器（`.onnx`）。
- 分词器资源（单文件均不得超过 `MAX_TEXT_ASSET_BYTES = 32 MiB`）：
  - `tokenizerType == "byte_bpe"` *（默认）*：
    - `vocab` *（必填）*：BPE token 到整数 ID 的 JSON 映射文件（`vocab.json`），需包含 `sotTokenId` 与 `eotTokenId`。
    - `merges` *（必填）*：UTF-8 BPE 合并表（`merges.txt`），至少包含一条非注释合并规则。
    - `tokenizerConfig` *（可选）*：JSON 分词器配置（`tokenizer_config.json`）。
  - `tokenizerType == "wordpiece"` *（仅 v2）*：
    - `vocabTxt` 与/或 `tokenizerJson` *（至少填其一）*：`vocabTxt` 为按行分隔的 UTF-8 词表（`vocab.txt`）；`tokenizerJson` 为含非空 `model.vocab` 的 HuggingFace `tokenizer.json`。（禁止出现 `vocab`、`merges`、`spModel`。）
    - `tokenizerConfig` *（可选）*。
  - `tokenizerType == "sentencepiece"` *（仅 v2）*：
    - `spModel` 与/或 `tokenizerJson` *（至少填其一）*：`spModel` 为含 `pieces` 的有效 Protobuf `ModelProto`（`.model`）；`tokenizerJson` 为含非空 `model.vocab` 的 `tokenizer.json`。（禁止出现 `vocab`、`merges`、`vocabTxt`。）
    - `tokenizerConfig` *（可选）*。

#### `contract` 参数表
| 键名 | 类型 | 默认值 | 约束 |
|---|---|---|---|
| `imageSize` | `int` | *(`full_dual_encoder` 必填；`text_only_companion` 可选)* | `> 0`（如 `224`、`336`） |
| `contextLength` | `int` | `77`（或 v2 中的 `maxSeqLen`） | `> 0` |
| `embeddingDim` | `int` | *(必填)* | `> 0`（如 `512`、`768`、`1024`） |
| `mean` | `float[3]` | `[0.48145466, 0.4578275, 0.40821073]` | 3 个有限浮点数 |
| `std` | `float[3]` | `[0.26862954, 0.26130258, 0.27577711]` | 3 个有限浮点数且 `> 0` |
| `sotTokenId` | `int` | `49406` | `>= 0` |
| `eotTokenId` | `int` | `49407` | `>= 0` |
| `l2Normalize` | `bool` | `true` | 布尔值 |
| `tokenizerType` *(v2)* | `string` | `"byte_bpe"` | `"byte_bpe"`、`"wordpiece"` 或 `"sentencepiece"` |
| `maxSeqLen` *(v2)* | `int` | `contextLength` | `> 0`（同时存在时 `maxSeqLen <= contextLength`） |
| `lowercase` *(v2)* | `bool` | `true` | 布尔值 |
| `nfkcNormalize` *(v2)* | `bool` | `false` | 布尔值 |
| `skipEnglishTranslation` *(v2)* | `bool` | `false` | 为 `true` 时，Android 跳过英文翻译桥，直接把原生中文/多语言查询送入分词器 |
| `pooling` *(v2)* | `string` | `"eos"` | `"eos"`、`"cls"`、`"mean"` 或 `"first_output"` |
| `inputBindings` *(v2)* | `object` | *(单输入可选；2–3 个输入时必填)* | `{ "input_ids": "<name>", "attention_mask": "<name\|null>", "token_type_ids": "<name\|null>", "dtype": "int64\|int32" }` |

#### 张量与前后处理不变量
- **`visualModel`** *（仅 `mode == "full_dual_encoder"`）*：
  - 输入：恰好 1 个 `FLOAT`（`float32`）输入，4 维 NCHW `[B, 3, imageSize, imageSize]`（`C == 3`）。
  - 输出：主 `FLOAT` 输出为 2 维 `[B, embeddingDim]` 或 3 维 `[B, N, embeddingDim]`（3 维序列沿轴 `1` 做均值池化）。
  - 预处理：短边缩放到 `imageSize` → 中心裁剪 `imageSize × imageSize` → RGB `float32` `[0, 1]`（`pixel / 255.0`）→ 按通道 `(x - mean[c]) / std[c]` 归一化 → NCHW 排布。
- **`textModel`**：
  - 输入：
    - **v1**：1 个 `INT64`/`INT32` 输入，2 维 `[B, contextLength]`。
    - **v2**：`1..3` 个 `INT64`/`INT32` 输入，2 维 `[B, L]`；多于 1 个输入时**必须**在 `inputBindings` 中显式绑定全部非初始化器输入。
  - 输出：
    - **v1**：1 个 2 维 `FLOAT` 输出 `[B, embeddingDim]`。
    - **v2**：2 维 `[B, embeddingDim]` 或 3 维 `[B, L, embeddingDim]`（3 维按 `contract.pooling` 池化）。
  - 后处理：按 `pooling` 聚合并在 `l2Normalize = true` 时执行 L2 归一化。

---

### 4.2 槽位 `scene` — `image_classifier_onnx` / `image_classifier_tflite`

单输入图像分类器，将 RGB/BGR 图像映射为 `numClasses` 个类别 logits/概率与标签名。

#### `files`
- `model` *（必填）*：`.onnx`（`image_classifier_onnx`）或 `.tflite`（`image_classifier_tflite`）。
- `labels` *（必填）*：按行分隔的 UTF-8 标签文件（`labels.txt`），拒绝中间空行（仅忽略文件末尾单个换行符）。

#### `contract`
| 键名 | 类型 | 默认值 | 约束 |
|---|---|---|---|
| `inputWidth` | `int` | *(必填)* | `> 0`（如 `224`） |
| `inputHeight` | `int` | *(必填)* | `> 0`（如 `224`） |
| `numClasses` | `int` | *(必填)* | `> 0` |
| `normalizeMean` | `float[3]` | `[0.0, 0.0, 0.0]` | 3 个有限浮点数 |
| `normalizeStd` | `float[3]` | `[1.0, 1.0, 1.0]` | 3 个有限浮点数且 `> 0` |
| `bgrToRgb` | `bool` | `false` | `true` 时交换 R/B 通道 |
| `cropToSquare` | `bool` | `true` | `true` = 短边缩放+中心裁剪；`false` = 直接缩放 |
| `hasBackgroundClass` | `bool` | `false` | 控制 `labels` 与类别索引映射 |

#### `hasBackgroundClass` 与像素缩放规则
- **`hasBackgroundClass = false`**：`numClasses` **必须** 等于 `labelsCount`，输出索引 `i` 对应 `labels[i]`。
- **`hasBackgroundClass = true`**：满足 `numClasses == labelsCount`（第 0 行为背景类）或 `numClasses == labelsCount + 1`（索引 `0` 为隐式背景，`i >= 1` 映射 `labels[i - 1]`）。
- **像素缩放不变量**：`FLOAT` / `FLOAT32` 模型先将 `[0..255]` 乘 `1 / 255.0` 缩放到 `[0.0, 1.0]`，再做 `(x - normalizeMean[c]) / normalizeStd[c]`；`UINT8` 量化模型直接输入原始 `[0..255]` 字节。
- **张量布局**：ONNX 为 NCHW `[B, 3, H, W]`，输出 `[B, numClasses]`；TFLite 为 NHWC `[1, H, W, 3]`，输出 `[1, numClasses]`。

---

### 4.3 槽位 `face` — `scrfd_arcface_onnx`（`runtime = "onnx"`）

两阶段人脸检测 + 5 点关键点仿射对齐 + 人脸识别特征提取管线，兼容 `InsightFaceProvider` 与 `InSwapperPlugin`。

#### `files`
- `detectorModel` *（必填）*：SCRFD ONNX 检测器（如 `det_10g.onnx`）。
- `recognizerModel` *（必填）*：ArcFace ONNX 识别器（如 `w600k_r50.onnx`）。

#### `contract`
| 键名 | 类型 | 默认值 | 约束 |
|---|---|---|---|
| `detInputSize` | `int` | `640` | `> 0`，可被 `max(scrfdStrides)` 整除 |
| `recInputSize` | `int` | `112` | `> 0`（ArcFace / InSwapper 模板要求 `112`） |
| `embeddingDim` | `int` | `512` | `> 0`（换脸策略要求 `512`） |
| `supportsFivePointLandmarks` | `bool` | `true` | `scrfd_arcface_onnx` 必须为 `true` |
| `scrfdStrides` | `int[]` | `[8, 16, 32]` | 非空正整数数组 |
| `scrfdNumAnchors` | `int` | `2` | `> 0` |

- **InSwapper 兼容提示**：要求 `embeddingDim == 512`、`supportsFivePointLandmarks == true`，且 5 点关键点顺序为 `[左眼, 右眼, 鼻尖, 左嘴角, 右嘴角]`（对齐到 `112 × 112`）。
- **张量与前后处理**：
  - `detectorModel`：信封缩放到 `detInputSize × detInputSize`（右下黑边填充），RGB NCHW `(pixel - 127.5) / 128.0`；输出 `3 * len(scrfdStrides)` 个张量（对应每个 stride 的得分/边框/5 点）。
  - `recognizerModel`：5 点相似变换对齐到 `recInputSize × recInputSize`，RGB NCHW `pixel / 127.5 - 1.0`，输出 L2 归一化特征 `[B, embeddingDim]`。

---

### 4.4 槽位 `ocr` — `ppocr_db_ctc_onnx`（`runtime = "onnx"`）

两阶段 PaddleOCR 管线，结合 DBNet 文本检测与 CTC 文本识别。

#### `files`
- `detectorModel` *（必填）*：DBNet ONNX 检测器（`.onnx`）。
- `recognizerModel` *（必填）*：CTC ONNX 识别器（`.onnx`）。
- `dictionary` *（必填）*：按行分隔的 UTF-8 字符字典（`ppocrv5_dict.txt`）。
- `detectorConfig` / `recognizerConfig` *（可选）*：YAML/JSON 推理配置（如 `inference.yml`）。

#### `contract`
| 键名 | 类型 | 默认值 | 约束 |
|---|---|---|---|
| `detMaxSide` | `int` | `960` | `> 0` 且为 `32` 的倍数 |
| `detMean` | `float[3]` | `[0.485, 0.456, 0.406]` | 3 个有限浮点数 |
| `detStd` | `float[3]` | `[0.229, 0.224, 0.225]` | 3 个有限浮点数且 `> 0` |
| `recInputHeight` | `int` | `48` | `> 0` |
| `recMaxWidth` | `int` | `1280` | `> 0` |
| `blankIndex` | `int` | `0` | `>= 0` |
| `dictSize` | `int` | *(必填)* | `> 0`，必须等于解析后的词表行数 |

#### 词典与符号维度不变量
- **保留全角空格 `\u3000`**：`ppocrv5_dict.txt` 第 1 行是全角空格 `'\u3000'`（共 `18,383` 行）。解析时**只能**按 `\n` / `\r\n` 拆分并去除行尾 `\r\n`，**严禁**对每行调用 `.strip()`，仅丢弃真正的空行 `""`。
- **词表对齐（`V >= dictSize + 1`）**：CTC 解码保留 `blankIndex`（`0`），并将 `1..dictSize` 映射到 `dictionary[idx - 1]`。
- **静态图符号维度**：`PP-OCRv6_small_det_infer/inference.onnx` 等导出模型可能在通道维带有符号维度（如 `ConvTranspose_459_o0__d1`）。静态校验接受 `dim == 1` 或符号维度，拒绝非 `1` 的具体整型通道数，并通过运行时冒烟推理确认 `[1, 1, H, W]`。

---

## 5. 安全与运行时兼容性规范

### 5.1 ONNX Protobuf 校验
1. **标准 Protobuf 解析**：ONNX 文件以二进制 `ModelProto` 开头（`0x08 <ir_version> ...`），并非 ASCII `"ONNX"` 头。Python 侧使用 `onnx.load_model_from_string(..., load_external_data=False)` 解析。
2. **算子域白名单（仅允许 `""`、`"ai.onnx"`、`"ai.onnx.ml"`）**：递归检查 `model.opset_import[].domain` 及主图/嵌套子图（`If`/`Loop`/`Scan`）中所有节点的 `node.domain`，拒绝微软/PyTorch 等自定义算子域。
3. **禁止外部张量分片**：拒绝任何 `data_location == EXTERNAL`（`TensorProto.EXTERNAL = 1`）的权重或属性张量，防止模型读取任意本地文件。
4. **ONNX Runtime 1.19.2 IR 版本兼容**：`model.ir_version` **必须** 满足 `1 <= ir_version <= 10`（IR `v11+` 在 Android ORT `1.19.2` 上无法加载）。使用 PyTorch 2.x 导出时需传入 `dynamo=False` 和 `external_data=False`。

### 5.2 TFLite FlatBuffer 校验
1. 校验文件最小长度及魔数 `buf[4:8] == b"TFL3"`。
2. 安全校验表偏移并要求 `subgraphs.length >= 1`。
3. 拒绝一切 `CUSTOM` 自定义算子（要求 `custom_code` 为空且有效 `builtin_code != 32`）。
4. 校验子图 `0` 的输入输出张量形状与数据类型满足对应槽位契约。

---

## 6. CLI 打包与校验示例

### 校验已有 `.zip` 模型包
```bash
/usr/bin/python3 scripts/package_model_zip.py validate dist/model_packages/eva02-clip-l14-336.zip
```

### 校验并执行 ONNX Runtime 冒烟推理
```bash
python scripts/package_model_zip.py validate dist/model_packages/ppocr-v6det-v5rec.zip --verify-ort
```

### 打包 `scene` TFLite 模型包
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

### 打包 v2 `text_only_companion`（SentencePiece）伴侣包
```bash
/usr/bin/python3 scripts/package_model_zip.py pack \
  --schema-version 2 \
  --slot semantic \
  --mode text_only_companion \
  --provider-id imported:semantic:siglip2_base \
  --model-id siglip2-base-patch16-224 \
  --display-name "SigLIP2 Base (Text Companion)" \
  --model-version 1 \
  --text-model path/to/text_model.onnx \
  --tokenizer-type sentencepiece \
  --tokenizer-json path/to/tokenizer.json \
  --embedding-dim 768 \
  --max-seq-len 64 \
  --lowercase \
  --nfkc-normalize \
  --skip-english-translation \
  --pooling eos \
  --input-bindings '{"input_ids":"input_ids","attention_mask":"attention_mask","token_type_ids":null,"dtype":"int64"}' \
  --output dist/model_packages/siglip2-base-text-companion.zip
```

---

## 7. 电脑伴侣扩展规范（`pc_scanner`）

运行电脑伴侣（`LocalAlbum.py` / `pc_scanner`）时，除原生兼容上述 Android `.zip` 模型包（第 1–6 节）外，额外支持以下桌面端扩展能力：

### 7.1 大体积解包目录模型（`> 2 GiB`）
Android `.zip` 导入器将单包限制在 `2 GiB` 以内，而电脑端高精度视觉编码器（如 FP16/FP32 `xlm-roberta-large-vit-h-14`）经常超过 `2 GiB`。`pc_scanner` 支持直接加载根目录包含 `manifest.json` 的解包目录（`<model_dir>/<package_name>/manifest.json`），其 `files` 与 `contract` 结构与 `.zip` 完全一致。

### 7.2 `companionTextModel`（`clip_dual_encoder_onnx`）
电脑端 `clip_dual_encoder_onnx`（`mode = "full_dual_encoder"`）可在 `manifest.files` 中声明可选字段 `"companionTextModel"`：

```json
"files": {
  "visualModel": "visual_fp16.onnx",
  "textModel": "text_fp32.onnx",
  "tokenizerJson": "tokenizer.json",
  "companionTextModel": "companion_text_int8.onnx"
}
```

声明后，`pc_scanner` 会自动将该 Android-CPU INT8 量化文本编码器、分词器与 `contract` 导出为独立的 **`schemaVersion: 2`**、**`mode: "text_only_companion"`** 的 `text_package.zip`（IR `<= 10`，兼容 Android ORT `1.19.2`）：在局域网/USB 升级时一次性下发给手机并由手机持久化缓存，在扫描便携库时也会写入 `.localalbum/models/<spaceId>/text_package.zip`。

### 7.3 `multilabel_tagger_onnx`（`slotId = "scene"`，`runtime = "onnx"`，手机端 & 电脑端）
面向 Danbooru 体系多标签场景/内容打标模型（如 `wd-eva02-large-tagger-v3`、`wd-swinv2-tagger-v3`、`wd-convnext-tagger-v3` 以及手机端 `wd-vit-tagger-v3-mobile-int8`）：

- **`files`**：
  - `model` *（必填）*：ONNX 分类器（4 维 `NCHW` 或 `NHWC` 浮点输入；输出 `[B, numTags]` logits 或概率）。
  - `tags` 或 `labels` *（必填）*：SmilingWolf 格式 `selected_tags.csv`（`tag_id,name,category,count`，其中 category `0` = 通用、`4` = 角色、`9` = 评级）或纯文本 `labels.txt`。
  - `tagTranslations` *（可选）*：英文标签到中文等本地化关键词的静态翻译 CSV，用于丰富全文索引。
- **`contract`**：`imageSize`（如 `448`）、`colorOrder`（`"bgr"`/`"rgb"`）、`scale`（如 `1.0`）、可选 `mean`/`std`/`layout`（`"auto"`/`"nhwc"`/`"nchw"`）/`applySigmoid`、`generalThreshold`（`0.35`）、`characterThreshold`（`0.85`）、`maxTags`（`32`）、`includeRating`（`true`）。

### 7.3b 新增字段速查（`semantic` v2 与 `face`）
- **`semantic` v2 `contract` 可选字段**（`schemaVersion == 1` 禁止）：
  - `resizeMode`：`"center_crop"`（默认）或 `"squash"`（SigLIP 2 / FG-CLIP 2 直接缩放）。
  - `addBos`：`bool | null`（Gemma 分词器的 SigLIP 2 / FG-CLIP 2 设 `false` 禁用前置 `<bos>`）。
  - `padTokenId`：`int >= 0 | null`（显式覆盖填充 token ID）。
- **`face` `contract` 可选字段**：
  - `recColorOrder`：`"rgb"`（默认，InsightFace）或 `"bgr"`（`AdaFace IR-101`）。

### 7.3c 电脑端扩展架构族（`ram_tagger_onnx`、`paraformer_vad_onnx`、`firered_ctc_vad_onnx`、`whisper_vad_onnx`）
- **`ram_tagger_onnx`**（`scene`，仅电脑端）：RAM++ Swin-Large 4,585+ 中英双语写实标签；支持 `tags`、`tagsZh`、`tagThresholds`、`tagTranslations` 与 `defaultThreshold`/`maxTags`。
- **`paraformer_vad_onnx`**（`asr`，仅电脑端）：FunASR `Paraformer-Zh` + Silero VAD（Kaldi 80-mel FBANK + LFR `7/6` + 可选 CIF `token_num` 与 `@@` 子词合并）。
- **`firered_ctc_vad_onnx`**（`asr`，仅电脑端）：`FireRedASR2-CTC` zh/en + Silero VAD（80-mel FBANK + 通用 CTC 贪心解码与 `▁` 子词合并）。
- **`whisper_vad_onnx`**（`asr`，仅电脑端）：`sherpa-onnx` Whisper（如 `Large-v3-Turbo`，128-mel 对数梅尔频谱、encoder/decoder KV-cache 贪心解码、base64 `tokens.txt`、自动语种检测与 Silero VAD）。

### 7.4 `sensevoice_vad_onnx`（`slotId = "asr"`，`runtime = "onnx"`，仅电脑端）
结合 `Silero VAD` 语音分段与 `SenseVoice-Small` 多语言 CTC 转写（`zh/en/ja/ko/yue`）的纯 ONNX 离线视频语音识别包：

- **`files`**：
  - `asrModel` *（必填）*：SenseVoice ONNX CTC 模型（16 kHz 80 维 Kaldi FBANK + LFR `7/6` 特征输入）。
  - `tokens` *（必填）*：词表文件（`tokens.txt`）。
  - `cmvn` *（可选）*：Kaldi `am.mvn` 倒谱均值方差归一化表。
  - `vadModel` *（可选）*：Silero VAD v4 或 v5 `.onnx`（缺失时自动回退至短时能量分段）。
- **`contract`**：`numMels`（`80`）、`lfrM`（`7`）、`lfrN`（`6`）、`blankIndex`（`0`）、`languageId`（`0` 自动）、`textNormId`（`14` ITN）、`vadThreshold`（`0.5`）、`minSpeechMs`（`250`）、`minSilenceMs`（`350`）、`maxSegmentMs`（`28000`），可选 `preferCpu`（`bool`）。
- **自动 CPU 分流**：当 `asrModel` 文件名包含 `int8` / `quant` 或 `contract.preferCpu = true` 时，即使主设备为 CUDA，`pc_scanner` 也会自动把语音模型绑定至 `CPUExecutionProvider`（限制 intra-op 线程数），并将 Silero VAD 锁定单线程放在后台视频预取线程池执行，从而释放显存并与 GPU 视觉推理并行重叠。
