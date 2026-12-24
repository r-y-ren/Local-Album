package com.renyxin.localalbum.core.plugin.modelimport

import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipBpeTokenizer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * 按四大能力槽位（`semantic`, `scene`, `face`, `ocr`）的架构契约执行：
 * 1. 辅助文件（词表 / merges / 标签 / 字典）完整性与对齐校验
 * 2. ONNX Protobuf / TFLite FlatBuffer 静态安全与张量契约校验
 * 3. 有界超时的运行时张量探测与哑推理自检（[ModelRuntimeVerifier]）
 */
class ModelContractAndSmokeValidator(
    private val runtimeVerifier: ModelRuntimeVerifier = AndroidModelRuntimeVerifier(),
    private val smokeTimeoutMs: Long = DEFAULT_SMOKE_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_SMOKE_TIMEOUT_MS: Long = 30_000L

        internal fun loadLabelLines(file: File): List<String> {
            val raw = file.readText(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
            val trimmedEnd = if (raw.endsWith("\n")) raw.dropLast(1) else raw
            if (trimmedEnd.isEmpty()) return emptyList()
            val lines = trimmedEnd.split('\n')
            for ((idx, line) in lines.withIndex()) {
                if (line.isBlank()) {
                    throw ModelImportException("labels 文件第 ${idx + 1} 行为空")
                }
            }
            return lines.map { it.trim() }
        }

        /**
         * 严格按行解析 OCR 字典：绝不调用 `trim()`/`strip()`，完整保留全角空格 `\u3000` 等字符；
         * 仅丢弃因末尾换行产生的真正空行 `""`。
         */
        internal fun loadDictionaryLines(file: File): List<String> {
            val raw = file.readText(StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
            return raw.split('\n').filter { it.isNotEmpty() }
        }
    }

    suspend fun validateAndSmokeTest(
        contentDir: File,
        manifest: ImportedModelManifest,
    ) {
        when (val contract = manifest.contract) {
            is ImportedSlotContract.SemanticClipContract ->
                validateSemantic(contentDir, manifest, contract)
            is ImportedSlotContract.SceneClassifierContract ->
                validateScene(contentDir, manifest, contract)
            is ImportedSlotContract.SceneMultilabelTaggerContract ->
                validateMultilabelTaggerScene(contentDir, manifest, contract)
            is ImportedSlotContract.FaceScrfdArcFaceContract ->
                validateFace(contentDir, manifest, contract)
            is ImportedSlotContract.OcrPpOcrContract ->
                validateOcr(contentDir, manifest, contract)
        }
    }

    // ===================== 1. Semantic =====================

    private suspend fun validateSemantic(
        contentDir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.SemanticClipContract,
    ) {
        val effectiveMode = manifest.mode ?: contract.mode
        val isV2 = manifest.schemaVersion >= 2
        val seqLen = if (isV2) contract.maxSeqLen else contract.contextLength
        val textFile = resolveDeclaredFile(contentDir, manifest, "textModel")

        if (effectiveMode == ModelImportSpec.MODE_TEXT_ONLY_COMPANION &&
            manifest.files.containsKey("visualModel")
        ) {
            throw ModelImportException("semantic text_only_companion 禁止包含 visualModel")
        }

        val visualFile = if (effectiveMode == ModelImportSpec.MODE_FULL_DUAL_ENCODER) {
            resolveDeclaredFile(contentDir, manifest, "visualModel")
        } else {
            null
        }

        // 1) 分词器资产校验（不导入 full-only 分词器实现类）
        when (contract.tokenizerType) {
            ModelImportSpec.TOKENIZER_BYTE_BPE -> {
                val vocabFile = resolveDeclaredFile(contentDir, manifest, "vocab")
                val mergesFile = resolveDeclaredFile(contentDir, manifest, "merges")
                val vocabObj = try {
                    JSONObject(TextAssetSyntaxValidator.decodeStrictUtf8(vocabFile, "vocab"))
                } catch (e: ModelImportException) {
                    throw e
                } catch (e: Exception) {
                    throw ModelImportException("semantic vocab.json 解析失败: ${e.message}", e)
                }
                if (vocabObj.length() == 0) {
                    throw ModelImportException("semantic vocab.json 不能为空")
                }
                var hasSot = false
                var hasEot = false
                val keys = vocabObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val id = vocabObj.optInt(k, -1)
                    if (id < 0) throw ModelImportException("vocab 条目 '$k' token id 非法")
                    if (id == contract.sotTokenId) hasSot = true
                    if (id == contract.eotTokenId) hasEot = true
                }
                if (!hasSot || !hasEot) {
                    throw ModelImportException(
                        "semantic vocab.json 缺少 contract 声明的特殊 token (sot=${contract.sotTokenId}, eot=${contract.eotTokenId})",
                    )
                }

                val mergesText = TextAssetSyntaxValidator.decodeStrictUtf8(mergesFile, "merges")
                val mergeCount = mergesText.lineSequence().count { line ->
                    val t = line.trim()
                    t.isNotEmpty() && !t.startsWith("#") && t.contains(' ')
                }
                if (mergeCount <= 0) {
                    throw ModelImportException("semantic merges.txt 不包含有效 BPE 合并规则")
                }
                try {
                    vocabFile.bufferedReader(StandardCharsets.UTF_8).use { vr ->
                        mergesFile.bufferedReader(StandardCharsets.UTF_8).use { mr ->
                            val tk = ClipBpeTokenizer(vr, mr, seqLen)
                            val encoded = tk.encode("a photo of a cat")
                            if (encoded.size != seqLen) {
                                throw ModelImportException("BPE 编码长度异常: ${encoded.size}")
                            }
                        }
                    }
                } catch (e: ModelImportException) {
                    throw e
                } catch (e: Exception) {
                    throw ModelImportException("CLIP BPE 分词器初始化失败: ${e.message}", e)
                }
            }
            ModelImportSpec.TOKENIZER_WORDPIECE -> {
                val hasVocabTxt = manifest.files.containsKey("vocabTxt")
                val hasTokenizerJson = manifest.files.containsKey("tokenizerJson")
                if (!hasVocabTxt && !hasTokenizerJson) {
                    throw ModelImportException("wordpiece semantic 模型必须提供 vocabTxt 或 tokenizerJson")
                }
                if (hasVocabTxt) {
                    validateVocabTxtFile(resolveDeclaredFile(contentDir, manifest, "vocabTxt"))
                }
                if (hasTokenizerJson) {
                    validateTokenizerJsonFile(resolveDeclaredFile(contentDir, manifest, "tokenizerJson"))
                }
            }
            ModelImportSpec.TOKENIZER_SENTENCEPIECE -> {
                val hasSpModel = manifest.files.containsKey("spModel")
                val hasTokenizerJson = manifest.files.containsKey("tokenizerJson")
                if (!hasSpModel && !hasTokenizerJson) {
                    throw ModelImportException("sentencepiece semantic 模型必须提供 spModel 或 tokenizerJson")
                }
                if (hasSpModel) {
                    val spFile = resolveDeclaredFile(contentDir, manifest, "spModel")
                    TextAssetSyntaxValidator.validateSentencePieceModelProto(spFile)
                }
                if (hasTokenizerJson) {
                    validateTokenizerJsonFile(resolveDeclaredFile(contentDir, manifest, "tokenizerJson"))
                }
            }
            else -> throw ModelImportException("不支持的 tokenizerType: ${contract.tokenizerType}")
        }

        if (manifest.files.containsKey("tokenizerConfig")) {
            val cfgFile = resolveDeclaredFile(contentDir, manifest, "tokenizerConfig")
            val cfgText = TextAssetSyntaxValidator.decodeStrictUtf8(cfgFile, "tokenizerConfig")
            try {
                JSONObject(cfgText)
            } catch (e: Exception) {
                throw ModelImportException("tokenizerConfig JSON 解析失败: ${e.message}", e)
            }
        }

        // 2) Visual ONNX 静态校验（仅 full_dual_encoder）
        if (visualFile != null) {
            val visualGraph = OnnxGraphInspector.inspect(visualFile)
            val vIn = visualGraph.inputs.singleOrNull()
                ?: throw ModelImportException("semantic visualModel 必须仅有 1 个输入，实际=${visualGraph.inputs.size}")
            if (vIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
                throw ModelImportException("semantic visualModel 输入类型必须为 FLOAT，实际=${vIn.elemType}")
            }
            if (vIn.dims.size != 4) {
                throw ModelImportException("semantic visualModel 输入 rank 必须为 4 (NCHW)，实际=${vIn.dims.size}")
            }
            checkStaticDim(vIn.dims[1], 3L, "visualModel channel")
            checkStaticDim(vIn.dims[2], contract.imageSize.toLong(), "visualModel height")
            checkStaticDim(vIn.dims[3], contract.imageSize.toLong(), "visualModel width")

            val vOut = visualGraph.outputs.firstOrNull()
                ?: throw ModelImportException("semantic visualModel 缺少输出张量")
            if (vOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
                throw ModelImportException("semantic visualModel 输出类型必须为 FLOAT，实际=${vOut.elemType}")
            }
            if (vOut.dims.size !in 2..3) {
                throw ModelImportException("semantic visualModel 输出 rank 必须为 2 或 3，实际=${vOut.dims.size}")
            }
            checkStaticDim(vOut.dims.last(), contract.embeddingDim.toLong(), "visualModel embeddingDim")
        }

        // 3) Text ONNX 静态校验
        val textGraph = OnnxGraphInspector.inspect(textFile)
        val bindings = contract.inputBindings
        if (!isV2) {
            val tIn = textGraph.inputs.singleOrNull()
                ?: throw ModelImportException("semantic textModel 必须仅有 1 个输入，实际=${textGraph.inputs.size}")
            if (tIn.elemType != OnnxGraphInspector.OnnxElemType.INT64 &&
                tIn.elemType != OnnxGraphInspector.OnnxElemType.INT32
            ) {
                throw ModelImportException("semantic textModel 输入类型必须为 INT64 或 INT32，实际=${tIn.elemType}")
            }
            if (tIn.dims.size != 2) {
                throw ModelImportException("semantic textModel 输入 rank 必须为 2 [B, L]，实际=${tIn.dims.size}")
            }
            checkStaticDim(tIn.dims[1], seqLen.toLong(), "textModel contextLength")

            val tOut = textGraph.outputs.singleOrNull()
                ?: throw ModelImportException("v1 semantic textModel 必须仅有 1 个输出，实际=${textGraph.outputs.size}")
            if (tOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
                throw ModelImportException("semantic textModel 输出类型必须为 FLOAT，实际=${tOut.elemType}")
            }
            if (tOut.dims.size != 2) {
                throw ModelImportException("v1 semantic textModel 输出 rank 必须为 2，实际=${tOut.dims.size}")
            }
            checkStaticDim(tOut.dims.last(), contract.embeddingDim.toLong(), "textModel embeddingDim")
        } else {
            if (textGraph.inputs.size !in 1..3) {
                throw ModelImportException("v2 semantic textModel 输入数量必须为 1..3，实际=${textGraph.inputs.size}")
            }
            val expectedStaticElem = when (bindings?.dtype) {
                "int64" -> OnnxGraphInspector.OnnxElemType.INT64
                "int32" -> OnnxGraphInspector.OnnxElemType.INT32
                else -> null
            }
            val modelInputNames = ArrayList<String>(textGraph.inputs.size)
            for (tIn in textGraph.inputs) {
                if (tIn.elemType != OnnxGraphInspector.OnnxElemType.INT64 &&
                    tIn.elemType != OnnxGraphInspector.OnnxElemType.INT32
                ) {
                    throw ModelImportException("v2 semantic textModel 输入 '${tIn.name}' 类型必须为 INT64 或 INT32，实际=${tIn.elemType}")
                }
                if (expectedStaticElem != null && tIn.elemType != expectedStaticElem) {
                    throw ModelImportException(
                        "v2 semantic textModel 输入 '${tIn.name}' 类型 ${tIn.elemType} 与 inputBindings.dtype=${bindings?.dtype} 不匹配",
                    )
                }
                if (tIn.dims.size != 2) {
                    throw ModelImportException("v2 semantic textModel 输入 '${tIn.name}' rank 必须为 2 [B, L]，实际=${tIn.dims.size}")
                }
                checkStaticDim(tIn.dims[1], seqLen.toLong(), "textModel input '${tIn.name}' maxSeqLen")
                modelInputNames.add(tIn.name)
            }
            val modelInputSet = modelInputNames.toSet()
            if (modelInputSet.size != modelInputNames.size) {
                throw ModelImportException("v2 semantic textModel 存在重复输入张量名: $modelInputNames")
            }
            if (bindings != null) {
                val boundNames = listOfNotNull(
                    bindings.inputIdsName,
                    bindings.attentionMaskName,
                    bindings.tokenTypeIdsName,
                ).toSet()
                val missingInModel = boundNames - modelInputSet
                if (missingInModel.isNotEmpty()) {
                    throw ModelImportException(
                        "contract.inputBindings 引用了 textModel 中不存在的输入张量: ${missingInModel.sorted().joinToString()}",
                    )
                }
                val unboundInModel = modelInputSet - boundNames
                if (unboundInModel.isNotEmpty()) {
                    throw ModelImportException(
                        "textModel 存在未被 contract.inputBindings 绑定的输入张量: ${unboundInModel.sorted().joinToString()}",
                    )
                }
            } else if (textGraph.inputs.size > 1) {
                throw ModelImportException(
                    "v2 semantic textModel 有 ${textGraph.inputs.size} 个输入，必须声明 contract.inputBindings",
                )
            }

            val tOut = textGraph.outputs.firstOrNull()
                ?: throw ModelImportException("v2 semantic textModel 缺少输出张量")
            if (tOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
                throw ModelImportException("v2 semantic textModel 输出类型必须为 FLOAT，实际=${tOut.elemType}")
            }
            if (tOut.dims.size !in 2..3) {
                throw ModelImportException("v2 semantic textModel 主输出 rank 必须为 2 或 3，实际=${tOut.dims.size}")
            }
            checkStaticDim(tOut.dims.last(), contract.embeddingDim.toLong(), "textModel embeddingDim")
        }

        // 4) 运行时哑推理自检
        if (visualFile != null) {
            runtimeVerifier.verifyOnnx(
                modelFile = visualFile,
                timeoutMs = smokeTimeoutMs,
                planInputs = { inputs, outputs ->
                    val pIn = inputs.singleOrNull()
                        ?: throw ModelImportException("visualModel 运行时输入数量异常: ${inputs.size}")
                    if (pIn.dataType != TensorDataType.FLOAT32 || pIn.shape.size != 4) {
                        throw ModelImportException("visualModel 运行时输入契约不匹配: ${pIn.dataType} ${pIn.shape.contentToString()}")
                    }
                    checkRuntimeDim(pIn.shape[1], 3L, "visualModel channel")
                    checkRuntimeDim(pIn.shape[2], contract.imageSize.toLong(), "visualModel height")
                    checkRuntimeDim(pIn.shape[3], contract.imageSize.toLong(), "visualModel width")

                    val pOut = outputs.firstOrNull()
                        ?: throw ModelImportException("visualModel 运行时缺少输出")
                    if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size !in 2..3) {
                        throw ModelImportException("visualModel 运行时输出契约不匹配: ${pOut.dataType} ${pOut.shape.contentToString()}")
                    }
                    checkRuntimeDim(pOut.shape.last(), contract.embeddingDim.toLong(), "visualModel embeddingDim")

                    mapOf(
                        pIn.name to ModelRuntimeVerifier.DummyInputSpec.Float4d(
                            longArrayOf(1L, 3L, contract.imageSize.toLong(), contract.imageSize.toLong()),
                        ),
                    )
                },
                validateOutputs = { outputs ->
                    val out = outputs.firstOrNull()
                        ?: throw ModelImportException("visualModel 哑推理无输出")
                    if (out.shape.size !in 2..3 || out.shape.last() != contract.embeddingDim.toLong()) {
                        throw ModelImportException(
                            "visualModel 哑推理输出维度不匹配: ${out.shape.contentToString()} 期望末尾=${contract.embeddingDim}",
                        )
                    }
                    val floats = out.floatValues
                    if (floats == null || floats.size < contract.embeddingDim) {
                        throw ModelImportException("visualModel 哑推理输出数值无效")
                    }
                },
            )
        }

        runtimeVerifier.verifyOnnx(
            modelFile = textFile,
            timeoutMs = smokeTimeoutMs,
            planInputs = { inputs, outputs ->
                if (!isV2) {
                    val pIn = inputs.singleOrNull()
                        ?: throw ModelImportException("textModel 运行时输入数量异常: ${inputs.size}")
                    if ((pIn.dataType != TensorDataType.INT64 && pIn.dataType != TensorDataType.INT32) ||
                        pIn.shape.size != 2
                    ) {
                        throw ModelImportException("textModel 运行时输入契约不匹配: ${pIn.dataType} ${pIn.shape.contentToString()}")
                    }
                    checkRuntimeDim(pIn.shape[1], seqLen.toLong(), "textModel contextLength")

                    val pOut = outputs.singleOrNull()
                        ?: throw ModelImportException("v1 textModel 运行时输出数量异常: ${outputs.size}")
                    if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size != 2) {
                        throw ModelImportException("v1 textModel 运行时输出契约不匹配: ${pOut.dataType} ${pOut.shape.contentToString()}")
                    }
                    checkRuntimeDim(pOut.shape.last(), contract.embeddingDim.toLong(), "textModel embeddingDim")

                    val dummyIds = LongArray(seqLen)
                    dummyIds[0] = contract.sotTokenId.toLong()
                    if (seqLen > 1) {
                        dummyIds[1] = contract.eotTokenId.toLong()
                    }
                    mapOf(
                        pIn.name to ModelRuntimeVerifier.DummyInputSpec.TokenIds2d(
                            shape = longArrayOf(1L, seqLen.toLong()),
                            tokenIds = dummyIds,
                            dataType = pIn.dataType,
                        ),
                    )
                } else {
                    if (inputs.size !in 1..3) {
                        throw ModelImportException("v2 textModel 运行时输入数量异常: ${inputs.size}")
                    }
                    val expectedDtype = when (bindings?.dtype) {
                        "int64" -> TensorDataType.INT64
                        "int32" -> TensorDataType.INT32
                        else -> null
                    }
                    val inputByName = LinkedHashMap<String, ModelRuntimeVerifier.ProbedTensor>(inputs.size)
                    for (pIn in inputs) {
                        if ((pIn.dataType != TensorDataType.INT64 && pIn.dataType != TensorDataType.INT32) ||
                            pIn.shape.size != 2
                        ) {
                            throw ModelImportException("v2 textModel 运行时输入契约不匹配 '${pIn.name}': ${pIn.dataType} ${pIn.shape.contentToString()}")
                        }
                        if (expectedDtype != null && pIn.dataType != expectedDtype) {
                            throw ModelImportException("v2 textModel 运行时输入 '${pIn.name}' dtype=${pIn.dataType} 与 $expectedDtype 不匹配")
                        }
                        checkRuntimeDim(pIn.shape[1], seqLen.toLong(), "textModel '${pIn.name}' maxSeqLen")
                        inputByName[pIn.name] = pIn
                    }
                    if (bindings != null) {
                        val boundNames = listOfNotNull(
                            bindings.inputIdsName,
                            bindings.attentionMaskName,
                            bindings.tokenTypeIdsName,
                        ).toSet()
                        if (boundNames != inputByName.keys) {
                            throw ModelImportException("v2 textModel 运行时输入名 ${inputByName.keys} 与 inputBindings $boundNames 不匹配")
                        }
                    } else if (inputs.size > 1) {
                        throw ModelImportException("v2 textModel 有 ${inputs.size} 个运行时输入，必须提供 inputBindings")
                    }

                    val pOut = outputs.firstOrNull()
                        ?: throw ModelImportException("v2 textModel 运行时缺少输出")
                    if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size !in 2..3) {
                        throw ModelImportException("v2 textModel 运行时输出契约不匹配: ${pOut.dataType} ${pOut.shape.contentToString()}")
                    }
                    checkRuntimeDim(pOut.shape.last(), contract.embeddingDim.toLong(), "textModel embeddingDim")

                    val dummyShape = longArrayOf(1L, seqLen.toLong())
                    val dummyIds = LongArray(seqLen).apply {
                        if (contract.tokenizerType == ModelImportSpec.TOKENIZER_BYTE_BPE) {
                            this[0] = contract.sotTokenId.toLong()
                            if (seqLen > 1) this[1] = contract.eotTokenId.toLong()
                        } else {
                            this[0] = 1L
                            if (seqLen > 1) this[1] = 2L
                        }
                    }
                    val dummyMask = LongArray(seqLen).apply {
                        this[0] = 1L
                        if (seqLen > 1) this[1] = 1L
                    }
                    val dummyTypes = LongArray(seqLen)

                    val feed = LinkedHashMap<String, ModelRuntimeVerifier.DummyInputSpec>(inputs.size)
                    if (bindings != null) {
                        val idsIn = inputByName.getValue(bindings.inputIdsName)
                        feed[bindings.inputIdsName] = ModelRuntimeVerifier.DummyInputSpec.TokenIds2d(
                            shape = dummyShape,
                            tokenIds = dummyIds,
                            dataType = idsIn.dataType,
                        )
                        bindings.attentionMaskName?.let { maskName ->
                            val maskIn = inputByName.getValue(maskName)
                            feed[maskName] = ModelRuntimeVerifier.DummyInputSpec.TokenIds2d(
                                shape = dummyShape,
                                tokenIds = dummyMask,
                                dataType = maskIn.dataType,
                            )
                        }
                        bindings.tokenTypeIdsName?.let { typeName ->
                            val typeIn = inputByName.getValue(typeName)
                            feed[typeName] = ModelRuntimeVerifier.DummyInputSpec.TokenIds2d(
                                shape = dummyShape,
                                tokenIds = dummyTypes,
                                dataType = typeIn.dataType,
                            )
                        }
                    } else {
                        val pIn = inputs.single()
                        feed[pIn.name] = ModelRuntimeVerifier.DummyInputSpec.TokenIds2d(
                            shape = dummyShape,
                            tokenIds = dummyIds,
                            dataType = pIn.dataType,
                        )
                    }
                    feed
                }
            },
            validateOutputs = { outputs ->
                val out = if (!isV2) outputs.singleOrNull() else outputs.firstOrNull()
                if (out == null) {
                    throw ModelImportException("textModel 哑推理无输出")
                }
                val validRank = if (!isV2) out.shape.size == 2 else out.shape.size in 2..3
                if (!validRank || out.shape.last() != contract.embeddingDim.toLong()) {
                    throw ModelImportException(
                        "textModel 哑推理输出维度不匹配: ${out.shape.contentToString()} 期望末尾=${contract.embeddingDim}",
                    )
                }
                val floats = out.floatValues
                if (floats == null || floats.size < contract.embeddingDim) {
                    throw ModelImportException("textModel 哑推理输出数值无效")
                }
            },
        )
    }

    private fun validateVocabTxtFile(file: File) {
        val text = TextAssetSyntaxValidator.decodeStrictUtf8(file, "vocabTxt")
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
        val lines = normalized.split('\n').toMutableList()
        while (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }
        if (lines.isEmpty()) {
            throw ModelImportException("semantic vocabTxt 不能为空")
        }
        for ((idx, line) in lines.withIndex()) {
            if (line.isBlank()) {
                throw ModelImportException("semantic vocabTxt 第 ${idx + 1} 行为空白行")
            }
        }
    }

    private fun validateTokenizerJsonFile(file: File) {
        val text = TextAssetSyntaxValidator.decodeStrictUtf8(file, "tokenizerJson")
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw ModelImportException("tokenizerJson JSON 解析失败: ${e.message}", e)
        }
        val model = root.optJSONObject("model")
            ?: throw ModelImportException("tokenizerJson 缺少非空 'model' 对象")
        if (model.length() == 0) {
            throw ModelImportException("tokenizerJson 'model' 对象不能为空")
        }
        val vocabRaw = model.opt("vocab")
        when (vocabRaw) {
            is JSONObject -> {
                if (vocabRaw.length() == 0) {
                    throw ModelImportException("tokenizerJson model.vocab 对象不能为空")
                }
                val keys = vocabRaw.keys()
                while (keys.hasNext()) {
                    val tok = keys.next()
                    val rawId = vocabRaw.opt(tok)
                    val id = when (rawId) {
                        is Int -> rawId.toLong()
                        is Long -> rawId
                        else -> -1L
                    }
                    if (id < 0L) {
                        throw ModelImportException("tokenizerJson model.vocab['$tok'] token id 非法: $rawId")
                    }
                }
            }
            is JSONArray -> {
                if (vocabRaw.length() == 0) {
                    throw ModelImportException("tokenizerJson model.vocab 数组不能为空")
                }
                for (i in 0 until vocabRaw.length()) {
                    val item = vocabRaw.opt(i) as? JSONArray
                    if (item == null || item.length() != 2 || item.opt(0) !is String) {
                        throw ModelImportException("tokenizerJson Unigram model.vocab[$i] 格式无效")
                    }
                    val scoreNum = item.opt(1) as? Number
                        ?: throw ModelImportException("tokenizerJson Unigram model.vocab[$i] 分数必须为数值")
                    if (!scoreNum.toDouble().isFinite()) {
                        throw ModelImportException("tokenizerJson Unigram model.vocab[$i] 分数非有限值")
                    }
                }
            }
            else -> {
                throw ModelImportException("tokenizerJson model.vocab 必须是非空 JSON 对象或 Unigram 词条数组")
            }
        }
        if (root.has("added_tokens") && !root.isNull("added_tokens") && root.opt("added_tokens") !is JSONArray) {
            throw ModelImportException("tokenizerJson added_tokens 必须为数组")
        }
    }

    // ===================== 2. Scene =====================

    private suspend fun validateScene(
        contentDir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.SceneClassifierContract,
    ) {
        val modelFile = resolveDeclaredFile(contentDir, manifest, "model")
        val labelsFile = resolveDeclaredFile(contentDir, manifest, "labels")
        val labels = loadLabelLines(labelsFile)
        if (labels.isEmpty()) {
            throw ModelImportException("scene labels 文件为空")
        }
        val labelsValid = if (contract.hasBackgroundClass) {
            contract.numClasses == labels.size || contract.numClasses == labels.size + 1
        } else {
            contract.numClasses == labels.size
        }
        if (!labelsValid) {
            throw ModelImportException(
                "scene labels 行数 (${labels.size}) 与 numClasses (${contract.numClasses}, hasBackgroundClass=${contract.hasBackgroundClass}) 不匹配",
            )
        }

        if (manifest.runtime == ModelImportSpec.RUNTIME_ONNX) {
            val graph = OnnxGraphInspector.inspect(modelFile)
            val sIn = graph.inputs.singleOrNull()
                ?: throw ModelImportException("scene ONNX 模型必须仅有 1 个输入，实际=${graph.inputs.size}")
            if (sIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT &&
                sIn.elemType != OnnxGraphInspector.OnnxElemType.UINT8
            ) {
                throw ModelImportException("scene ONNX 输入类型必须为 FLOAT 或 UINT8，实际=${sIn.elemType}")
            }
            if (sIn.dims.size != 4) {
                throw ModelImportException("scene ONNX 输入 rank 必须为 4 (NCHW)，实际=${sIn.dims.size}")
            }
            checkStaticDim(sIn.dims[1], 3L, "scene channel")
            checkStaticDim(sIn.dims[2], contract.inputHeight.toLong(), "scene height")
            checkStaticDim(sIn.dims[3], contract.inputWidth.toLong(), "scene width")

            val sOut = graph.outputs.singleOrNull()
                ?: throw ModelImportException("scene ONNX 模型必须仅有 1 个输出，实际=${graph.outputs.size}")
            if (sOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
                throw ModelImportException("scene ONNX 输出类型必须为 FLOAT，实际=${sOut.elemType}")
            }
            if (sOut.dims.size != 2) {
                throw ModelImportException("scene ONNX 输出 rank 必须为 2 [B, numClasses]，实际=${sOut.dims.size}")
            }
            checkStaticDim(sOut.dims[1], contract.numClasses.toLong(), "scene numClasses")

            runtimeVerifier.verifyOnnx(
                modelFile = modelFile,
                timeoutMs = smokeTimeoutMs,
                planInputs = { inputs, outputs ->
                    val pIn = inputs.singleOrNull()
                        ?: throw ModelImportException("scene ONNX 运行时输入数量异常")
                    if ((pIn.dataType != TensorDataType.FLOAT32 && pIn.dataType != TensorDataType.UINT8) ||
                        pIn.shape.size != 4
                    ) {
                        throw ModelImportException("scene ONNX 运行时输入契约不匹配: ${pIn.dataType} ${pIn.shape.contentToString()}")
                    }
                    checkRuntimeDim(pIn.shape[1], 3L, "scene channel")
                    checkRuntimeDim(pIn.shape[2], contract.inputHeight.toLong(), "scene height")
                    checkRuntimeDim(pIn.shape[3], contract.inputWidth.toLong(), "scene width")

                    val pOut = outputs.singleOrNull()
                        ?: throw ModelImportException("scene ONNX 运行时输出数量异常")
                    if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size != 2) {
                        throw ModelImportException("scene ONNX 运行时输出契约不匹配: ${pOut.dataType} ${pOut.shape.contentToString()}")
                    }
                    checkRuntimeDim(pOut.shape[1], contract.numClasses.toLong(), "scene numClasses")

                    val shape = longArrayOf(1L, 3L, contract.inputHeight.toLong(), contract.inputWidth.toLong())
                    val dummy = if (pIn.dataType == TensorDataType.UINT8) {
                        ModelRuntimeVerifier.DummyInputSpec.Uint84d(shape)
                    } else {
                        ModelRuntimeVerifier.DummyInputSpec.Float4d(shape)
                    }
                    mapOf(pIn.name to dummy)
                },
                validateOutputs = { outputs ->
                    val out = outputs.singleOrNull()
                        ?: throw ModelImportException("scene ONNX 哑推理输出数量异常")
                    if (out.shape.size != 2 || out.shape[1] != contract.numClasses.toLong()) {
                        throw ModelImportException("scene ONNX 哑推理输出形状不匹配: ${out.shape.contentToString()}")
                    }
                    if ((out.floatValues?.size ?: 0) != contract.numClasses) {
                        throw ModelImportException("scene ONNX 哑推理输出元素数不匹配")
                    }
                },
            )
        } else {
            val inspected = TfliteModelInspector.inspect(modelFile)
            if (inspected.hasParsedGraph) {
                val tIn = inspected.inputTensors.singleOrNull()
                    ?: throw ModelImportException("scene TFLite 必须仅有 1 个输入")
                if (tIn.dataType != TensorDataType.FLOAT32 && tIn.dataType != TensorDataType.UINT8) {
                    throw ModelImportException("scene TFLite 输入类型必须为 FLOAT32 或 UINT8，实际=${tIn.dataType}")
                }
                if (tIn.shape.size != 4) {
                    throw ModelImportException("scene TFLite 输入 rank 必须为 4 (NHWC)，实际=${tIn.shape.size}")
                }
                checkRuntimeDim(tIn.shape[0].toLong(), 1L, "scene TFLite batch")
                checkRuntimeDim(tIn.shape[1].toLong(), contract.inputHeight.toLong(), "scene TFLite height")
                checkRuntimeDim(tIn.shape[2].toLong(), contract.inputWidth.toLong(), "scene TFLite width")
                checkRuntimeDim(tIn.shape[3].toLong(), 3L, "scene TFLite channel")

                val tOut = inspected.outputTensors.singleOrNull()
                    ?: throw ModelImportException("scene TFLite 必须仅有 1 个输出")
                if (tOut.dataType != TensorDataType.FLOAT32 || tOut.shape.size != 2) {
                    throw ModelImportException("scene TFLite 输出契约不匹配: ${tOut.dataType} ${tOut.shape}")
                }
                checkRuntimeDim(tOut.shape[1].toLong(), contract.numClasses.toLong(), "scene TFLite numClasses")
            }

            runtimeVerifier.verifyTflite(
                modelFile = modelFile,
                timeoutMs = smokeTimeoutMs,
                planInput = { inputs, outputs ->
                    val pIn = inputs.singleOrNull()
                        ?: throw ModelImportException("scene TFLite 运行时输入数量异常")
                    if ((pIn.dataType != TensorDataType.FLOAT32 && pIn.dataType != TensorDataType.UINT8) ||
                        pIn.shape.size != 4
                    ) {
                        throw ModelImportException("scene TFLite 运行时输入契约不匹配: ${pIn.dataType} ${pIn.shape.contentToString()}")
                    }
                    checkRuntimeDim(pIn.shape[0], 1L, "scene TFLite batch")
                    checkRuntimeDim(pIn.shape[1], contract.inputHeight.toLong(), "scene TFLite height")
                    checkRuntimeDim(pIn.shape[2], contract.inputWidth.toLong(), "scene TFLite width")
                    checkRuntimeDim(pIn.shape[3], 3L, "scene TFLite channel")

                    val pOut = outputs.singleOrNull()
                        ?: throw ModelImportException("scene TFLite 运行时输出数量异常")
                    if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size != 2) {
                        throw ModelImportException("scene TFLite 运行时输出契约不匹配: ${pOut.dataType} ${pOut.shape.contentToString()}")
                    }
                    checkRuntimeDim(pOut.shape[1], contract.numClasses.toLong(), "scene TFLite numClasses")

                    val shape = longArrayOf(1L, contract.inputHeight.toLong(), contract.inputWidth.toLong(), 3L)
                    if (pIn.dataType == TensorDataType.UINT8) {
                        ModelRuntimeVerifier.DummyInputSpec.Uint84d(shape)
                    } else {
                        ModelRuntimeVerifier.DummyInputSpec.Float4d(shape)
                    }
                },
                validateOutputs = { outputs ->
                    val out = outputs.singleOrNull()
                        ?: throw ModelImportException("scene TFLite 哑推理输出数量异常")
                    if (out.shape.size != 2 || out.shape[1] != contract.numClasses.toLong()) {
                        throw ModelImportException("scene TFLite 哑推理输出形状不匹配: ${out.shape.contentToString()}")
                    }
                    if ((out.floatValues?.size ?: 0) != contract.numClasses) {
                        throw ModelImportException("scene TFLite 哑推理输出元素数不匹配")
                    }
                },
            )
        }
    }

    // ===================== 2b. Scene Multilabel Tagger =====================

    internal fun parseMultilabelTagCount(file: File): Int {
        val raw = TextAssetSyntaxValidator.decodeStrictUtf8(file, "tags")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        val lines = raw.split('\n').filter { it.isNotBlank() }
        if (lines.isEmpty()) {
            throw ModelImportException("multilabel_tagger_onnx 标签文件为空")
        }
        val firstLower = lines.first().trim().lowercase(java.util.Locale.ROOT)
        val hasCsvHeader = firstLower.startsWith("tag_id,") || firstLower == "tag_id,name,category,count"
        val count = if (hasCsvHeader) lines.size - 1 else lines.size
        if (count <= 0) {
            throw ModelImportException("multilabel_tagger_onnx 标签文件不包含有效标签行")
        }
        return count
    }

    private suspend fun validateMultilabelTaggerScene(
        contentDir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.SceneMultilabelTaggerContract,
    ) {
        val modelFile = resolveDeclaredFile(contentDir, manifest, "model")
        val tagsKey = if (manifest.files.containsKey("tags")) "tags" else "labels"
        val tagsFile = resolveDeclaredFile(contentDir, manifest, tagsKey)
        val tagCount = parseMultilabelTagCount(tagsFile)
        if (manifest.files.containsKey("tagTranslations")) {
            val transFile = resolveDeclaredFile(contentDir, manifest, "tagTranslations")
            val transText = TextAssetSyntaxValidator.decodeStrictUtf8(transFile, "tagTranslations")
            if (transText.isBlank()) {
                throw ModelImportException("multilabel_tagger_onnx tagTranslations 不能为空")
            }
        }

        val graph = OnnxGraphInspector.inspect(modelFile)
        val sIn = graph.inputs.singleOrNull()
            ?: throw ModelImportException("multilabel_tagger_onnx 必须仅有 1 个输入，实际=${graph.inputs.size}")
        if (sIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
            throw ModelImportException("multilabel_tagger_onnx 输入类型必须为 FLOAT，实际=${sIn.elemType}")
        }
        if (sIn.dims.size != 4) {
            throw ModelImportException("multilabel_tagger_onnx 输入 rank 必须为 4，实际=${sIn.dims.size}")
        }
        val isNhwc = when (contract.layout) {
            ModelImportSpec.LAYOUT_NHWC -> true
            ModelImportSpec.LAYOUT_NCHW -> false
            else -> sIn.dims[3].value == 3L && sIn.dims[1].value != 3L
        }
        val imgSz = contract.imageSize.toLong()
        if (isNhwc) {
            checkStaticDim(sIn.dims[1], imgSz, "tagger height")
            checkStaticDim(sIn.dims[2], imgSz, "tagger width")
            checkStaticDim(sIn.dims[3], 3L, "tagger channel")
        } else {
            checkStaticDim(sIn.dims[1], 3L, "tagger channel")
            checkStaticDim(sIn.dims[2], imgSz, "tagger height")
            checkStaticDim(sIn.dims[3], imgSz, "tagger width")
        }

        val sOut = graph.outputs.singleOrNull()
            ?: throw ModelImportException("multilabel_tagger_onnx 必须仅有 1 个输出，实际=${graph.outputs.size}")
        if (sOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
            throw ModelImportException("multilabel_tagger_onnx 输出类型必须为 FLOAT，实际=${sOut.elemType}")
        }
        if (sOut.dims.size != 2) {
            throw ModelImportException("multilabel_tagger_onnx 输出 rank 必须为 2 [B, numTags]，实际=${sOut.dims.size}")
        }
        checkStaticDim(sOut.dims[1], tagCount.toLong(), "tagger numTags")

        val expectedShape = if (isNhwc) {
            longArrayOf(1L, imgSz, imgSz, 3L)
        } else {
            longArrayOf(1L, 3L, imgSz, imgSz)
        }

        runtimeVerifier.verifyOnnx(
            modelFile = modelFile,
            timeoutMs = smokeTimeoutMs,
            planInputs = { inputs, outputs ->
                val pIn = inputs.singleOrNull()
                    ?: throw ModelImportException("multilabel_tagger_onnx 运行时输入数量异常")
                if (pIn.dataType != TensorDataType.FLOAT32 || pIn.shape.size != 4) {
                    throw ModelImportException("multilabel_tagger_onnx 运行时输入契约不匹配: ${pIn.dataType} ${pIn.shape.contentToString()}")
                }
                val rtNhwc = when (contract.layout) {
                    ModelImportSpec.LAYOUT_NHWC -> true
                    ModelImportSpec.LAYOUT_NCHW -> false
                    else -> pIn.shape[3] == 3L && pIn.shape[1] != 3L
                }
                val rtShape = if (rtNhwc) {
                    checkRuntimeDim(pIn.shape[1], imgSz, "tagger height")
                    checkRuntimeDim(pIn.shape[2], imgSz, "tagger width")
                    checkRuntimeDim(pIn.shape[3], 3L, "tagger channel")
                    longArrayOf(1L, imgSz, imgSz, 3L)
                } else {
                    checkRuntimeDim(pIn.shape[1], 3L, "tagger channel")
                    checkRuntimeDim(pIn.shape[2], imgSz, "tagger height")
                    checkRuntimeDim(pIn.shape[3], imgSz, "tagger width")
                    longArrayOf(1L, 3L, imgSz, imgSz)
                }
                val pOut = outputs.singleOrNull()
                    ?: throw ModelImportException("multilabel_tagger_onnx 运行时输出数量异常")
                if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size != 2) {
                    throw ModelImportException("multilabel_tagger_onnx 运行时输出契约不匹配: ${pOut.dataType} ${pOut.shape.contentToString()}")
                }
                checkRuntimeDim(pOut.shape[1], tagCount.toLong(), "tagger numTags")
                mapOf(pIn.name to ModelRuntimeVerifier.DummyInputSpec.Float4d(rtShape))
            },
            validateOutputs = { outputs ->
                val out = outputs.singleOrNull()
                    ?: throw ModelImportException("multilabel_tagger_onnx 哑推理输出数量异常")
                if (out.shape.size != 2 || out.shape[1] != tagCount.toLong()) {
                    throw ModelImportException("multilabel_tagger_onnx 哑推理输出形状不匹配: ${out.shape.contentToString()} (期望 [1, $tagCount], input=${expectedShape.contentToString()})")
                }
                if ((out.floatValues?.size ?: 0) != tagCount) {
                    throw ModelImportException("multilabel_tagger_onnx 哑推理输出元素数不匹配")
                }
            },
        )
    }

    // ===================== 3. Face =====================

    private suspend fun validateFace(
        contentDir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.FaceScrfdArcFaceContract,
    ) {
        val detFile = resolveDeclaredFile(contentDir, manifest, "detectorModel")
        val recFile = resolveDeclaredFile(contentDir, manifest, "recognizerModel")

        // 1) Detector 静态校验
        val detGraph = OnnxGraphInspector.inspect(detFile)
        val dIn = detGraph.inputs.singleOrNull()
            ?: throw ModelImportException("face detectorModel 必须仅有 1 个输入，实际=${detGraph.inputs.size}")
        if (dIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || dIn.dims.size != 4) {
            throw ModelImportException("face detectorModel 输入必须为 4D FLOAT (NCHW)")
        }
        checkStaticDim(dIn.dims[1], 3L, "face detector channel")
        checkStaticDim(dIn.dims[2], contract.detInputSize.toLong(), "face detector height")
        checkStaticDim(dIn.dims[3], contract.detInputSize.toLong(), "face detector width")

        val expectedMinOutputs = 3 * contract.scrfdStrides.size
        if (detGraph.outputs.size < expectedMinOutputs) {
            throw ModelImportException(
                "face detectorModel 输出张量不足：实际=${detGraph.outputs.size}，SCRFD 要求 >= $expectedMinOutputs",
            )
        }
        val staticOutputShapes = detGraph.outputs.map { out ->
            if (out.elemType != OnnxGraphInspector.OnnxElemType.FLOAT) {
                throw ModelImportException("face detectorModel 输出 '${out.name}' 类型必须为 FLOAT")
            }
            out.dims.map { it.value ?: -1L }.toLongArray()
        }
        validateScrfdOutputShapes(
            shapes = staticOutputShapes,
            detInputSize = contract.detInputSize,
            strides = contract.scrfdStrides,
            numAnchors = contract.scrfdNumAnchors,
            requireKps = contract.supportsFivePointLandmarks,
            allowDynamicN = true,
        )

        // 2) Recognizer 静态校验
        val recGraph = OnnxGraphInspector.inspect(recFile)
        val rIn = recGraph.inputs.singleOrNull()
            ?: throw ModelImportException("face recognizerModel 必须仅有 1 个输入，实际=${recGraph.inputs.size}")
        if (rIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || rIn.dims.size != 4) {
            throw ModelImportException("face recognizerModel 输入必须为 4D FLOAT (NCHW)")
        }
        checkStaticDim(rIn.dims[1], 3L, "face recognizer channel")
        checkStaticDim(rIn.dims[2], contract.recInputSize.toLong(), "face recognizer height")
        checkStaticDim(rIn.dims[3], contract.recInputSize.toLong(), "face recognizer width")

        val rOut = recGraph.outputs.singleOrNull()
            ?: throw ModelImportException("face recognizerModel 必须仅有 1 个输出")
        if (rOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || rOut.dims.size !in 1..2) {
            throw ModelImportException("face recognizerModel 输出契约不匹配")
        }
        checkStaticDim(rOut.dims.last(), contract.embeddingDim.toLong(), "face embeddingDim")

        // 3) 运行时哑推理自检（禁用 XNNPACK）
        runtimeVerifier.verifyOnnx(
            modelFile = detFile,
            timeoutMs = smokeTimeoutMs,
            planInputs = { inputs, outputs ->
                val pIn = inputs.singleOrNull()
                    ?: throw ModelImportException("face detector 运行时输入数量异常")
                if (pIn.dataType != TensorDataType.FLOAT32 || pIn.shape.size != 4) {
                    throw ModelImportException("face detector 运行时输入类型/维度不匹配")
                }
                checkRuntimeDim(pIn.shape[1], 3L, "face detector channel")
                checkRuntimeDim(pIn.shape[2], contract.detInputSize.toLong(), "face detector height")
                checkRuntimeDim(pIn.shape[3], contract.detInputSize.toLong(), "face detector width")
                if (outputs.size < expectedMinOutputs) {
                    throw ModelImportException("face detector 运行时输出张量不足: ${outputs.size} < $expectedMinOutputs")
                }
                mapOf(
                    pIn.name to ModelRuntimeVerifier.DummyInputSpec.Float4d(
                        longArrayOf(1L, 3L, contract.detInputSize.toLong(), contract.detInputSize.toLong()),
                    ),
                )
            },
            validateOutputs = { outputs ->
                validateScrfdOutputShapes(
                    shapes = outputs.map { it.shape },
                    detInputSize = contract.detInputSize,
                    strides = contract.scrfdStrides,
                    numAnchors = contract.scrfdNumAnchors,
                    requireKps = contract.supportsFivePointLandmarks,
                    allowDynamicN = false,
                )
            },
        )

        runtimeVerifier.verifyOnnx(
            modelFile = recFile,
            timeoutMs = smokeTimeoutMs,
            planInputs = { inputs, outputs ->
                val pIn = inputs.singleOrNull()
                    ?: throw ModelImportException("face recognizer 运行时输入数量异常")
                if (pIn.dataType != TensorDataType.FLOAT32 || pIn.shape.size != 4) {
                    throw ModelImportException("face recognizer 运行时输入契约不匹配")
                }
                checkRuntimeDim(pIn.shape[1], 3L, "face recognizer channel")
                checkRuntimeDim(pIn.shape[2], contract.recInputSize.toLong(), "face recognizer height")
                checkRuntimeDim(pIn.shape[3], contract.recInputSize.toLong(), "face recognizer width")

                val pOut = outputs.singleOrNull()
                    ?: throw ModelImportException("face recognizer 运行时输出数量异常")
                if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size !in 1..2) {
                    throw ModelImportException("face recognizer 运行时输出契约不匹配")
                }
                checkRuntimeDim(pOut.shape.last(), contract.embeddingDim.toLong(), "face embeddingDim")

                mapOf(
                    pIn.name to ModelRuntimeVerifier.DummyInputSpec.Float4d(
                        longArrayOf(1L, 3L, contract.recInputSize.toLong(), contract.recInputSize.toLong()),
                    ),
                )
            },
            validateOutputs = { outputs ->
                val out = outputs.singleOrNull()
                    ?: throw ModelImportException("face recognizer 哑推理输出数量异常")
                if (out.shape.last() != contract.embeddingDim.toLong() ||
                    (out.floatValues?.size ?: 0) != contract.embeddingDim
                ) {
                    throw ModelImportException("face recognizer 哑推理输出嵌入维度不匹配")
                }
            },
        )
    }

    private fun validateScrfdOutputShapes(
        shapes: List<LongArray>,
        detInputSize: Int,
        strides: List<Int>,
        numAnchors: Int,
        requireKps: Boolean,
        allowDynamicN: Boolean,
    ) {
        val pairs = shapes.mapNotNull { shape ->
            when (shape.size) {
                2 -> shape[0] to shape[1]
                3 -> if (shape[0] == 1L || shape[0] == -1L) shape[1] to shape[2] else null
                else -> null
            }
        }
        val expectedNs = strides.map { s ->
            val cells = (detInputSize / s).toLong()
            cells * cells * numAnchors.toLong()
        }
        val scorePairs = pairs.filter { it.second == 1L }
        val bboxPairs = pairs.filter { it.second == 4L }
        val kpsPairs = pairs.filter { it.second == 10L }

        if (scorePairs.size < strides.size || bboxPairs.size < strides.size) {
            throw ModelImportException("SCRFD 输出缺少 score(C=1) 或 bbox(C=4) 分支")
        }
        if (requireKps && kpsPairs.size < strides.size) {
            throw ModelImportException("SCRFD 输出缺少 5 点关键点 kps(C=10) 分支")
        }
        if (!allowDynamicN || pairs.all { it.first > 0L }) {
            for (expectedN in expectedNs) {
                if (scorePairs.none { it.first == expectedN } ||
                    bboxPairs.none { it.first == expectedN } ||
                    (requireKps && kpsPairs.none { it.first == expectedN })
                ) {
                    throw ModelImportException("SCRFD 输出缺少 anchorCount=$expectedN 对应的 stride 张量")
                }
            }
        }
    }

    // ===================== 4. OCR =====================

    private suspend fun validateOcr(
        contentDir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.OcrPpOcrContract,
    ) {
        val detFile = resolveDeclaredFile(contentDir, manifest, "detectorModel")
        val recFile = resolveDeclaredFile(contentDir, manifest, "recognizerModel")
        val dictFile = resolveDeclaredFile(contentDir, manifest, "dictionary")

        val dictLines = loadDictionaryLines(dictFile)
        if (dictLines.isEmpty()) {
            throw ModelImportException("ocr 字典文件为空")
        }
        if (dictLines.size != contract.dictSize) {
            throw ModelImportException(
                "ocr 字典行数 (${dictLines.size}) 与 contract.dictSize (${contract.dictSize}) 不匹配",
            )
        }

        // 1) Detector 静态校验
        val detGraph = OnnxGraphInspector.inspect(detFile)
        val dIn = detGraph.inputs.singleOrNull()
            ?: throw ModelImportException("ocr detectorModel 必须仅有 1 个输入，实际=${detGraph.inputs.size}")
        if (dIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || dIn.dims.size != 4) {
            throw ModelImportException("ocr detectorModel 输入必须为 4D FLOAT (NCHW)")
        }
        checkStaticDim(dIn.dims[1], 3L, "ocr detector channel")
        checkMultipleOf32IfStatic(dIn.dims[2], "ocr detector height")
        checkMultipleOf32IfStatic(dIn.dims[3], "ocr detector width")

        val dOut = detGraph.outputs.singleOrNull()
            ?: throw ModelImportException("ocr detectorModel 必须仅有 1 个输出")
        if (dOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || dOut.dims.size != 4) {
            throw ModelImportException("ocr detectorModel 输出必须为 4D FLOAT [B, 1, H, W]")
        }
        // 允许静态 dim == 1 或符号/动态维度（PP-OCRv6 DBNet 常见符号输出维度）
        checkStaticDim(dOut.dims[1], 1L, "ocr detector output channel")

        // 2) Recognizer 静态校验
        val recGraph = OnnxGraphInspector.inspect(recFile)
        val rIn = recGraph.inputs.singleOrNull()
            ?: throw ModelImportException("ocr recognizerModel 必须仅有 1 个输入，实际=${recGraph.inputs.size}")
        if (rIn.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || rIn.dims.size != 4) {
            throw ModelImportException("ocr recognizerModel 输入必须为 4D FLOAT (NCHW)")
        }
        checkStaticDim(rIn.dims[1], 3L, "ocr recognizer channel")
        checkStaticDim(rIn.dims[2], contract.recInputHeight.toLong(), "ocr recognizer height")
        val staticRecWidth = rIn.dims[3].value
        if (!rIn.dims[3].isDynamic && staticRecWidth != null && staticRecWidth <= 0L) {
            throw ModelImportException("ocr recognizer 静态宽度必须 > 0，实际=$staticRecWidth")
        }

        val rOut = recGraph.outputs.singleOrNull()
            ?: throw ModelImportException("ocr recognizerModel 必须仅有 1 个输出")
        if (rOut.elemType != OnnxGraphInspector.OnnxElemType.FLOAT || rOut.dims.size != 3) {
            throw ModelImportException("ocr recognizerModel 输出必须为 3D FLOAT [B, T, V]")
        }
        val staticVocab = rOut.dims[2]
        if (!staticVocab.isDynamic && staticVocab.value != null) {
            val v = staticVocab.value
            if (v < contract.dictSize + 1L || contract.blankIndex >= v) {
                throw ModelImportException(
                    "ocr recognizer 输出词表维度 V=$v 必须 >= dictSize+1 (${contract.dictSize + 1}) 且 > blankIndex (${contract.blankIndex})",
                )
            }
        }

        // 3) 运行时哑推理自检（禁用 XNNPACK）
        runtimeVerifier.verifyOnnx(
            modelFile = detFile,
            timeoutMs = smokeTimeoutMs,
            planInputs = { inputs, outputs ->
                val pIn = inputs.singleOrNull()
                    ?: throw ModelImportException("ocr detector 运行时输入数量异常")
                if (pIn.dataType != TensorDataType.FLOAT32 || pIn.shape.size != 4) {
                    throw ModelImportException("ocr detector 运行时输入契约不匹配")
                }
                checkRuntimeDim(pIn.shape[1], 3L, "ocr detector channel")
                val dummyH = when {
                    pIn.shape[2] < 0L -> 64L
                    pIn.shape[2] == 0L -> throw ModelImportException("ocr detector 静态高度不能为 0")
                    else -> pIn.shape[2]
                }
                val dummyW = when {
                    pIn.shape[3] < 0L -> 64L
                    pIn.shape[3] == 0L -> throw ModelImportException("ocr detector 静态宽度不能为 0")
                    else -> pIn.shape[3]
                }
                if (dummyH % 32L != 0L || dummyW % 32L != 0L) {
                    throw ModelImportException("ocr detector 静态输入尺寸 ${dummyH}x$dummyW 必须是 32 的倍数")
                }
                if (dummyH > 4096L || dummyW > 4096L) {
                    throw ModelImportException("ocr detector 静态输入尺寸 ${dummyH}x$dummyW 超出上限 (4096)")
                }

                val pOut = outputs.singleOrNull()
                    ?: throw ModelImportException("ocr detector 运行时输出数量异常")
                if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size != 4) {
                    throw ModelImportException("ocr detector 运行时输出契约不匹配")
                }
                checkRuntimeDim(pOut.shape[1], 1L, "ocr detector output channel")

                mapOf(
                    pIn.name to ModelRuntimeVerifier.DummyInputSpec.Float4d(
                        longArrayOf(1L, 3L, dummyH, dummyW),
                    ),
                )
            },
            validateOutputs = { outputs ->
                val out = outputs.singleOrNull()
                    ?: throw ModelImportException("ocr detector 哑推理输出数量异常")
                if (out.shape.size != 4 || out.shape[1] != 1L) {
                    throw ModelImportException("ocr detector 哑推理输出形状必须为 [1, 1, H, W]，实际=${out.shape.contentToString()}")
                }
                if (out.floatValues == null || out.floatValues.isEmpty()) {
                    throw ModelImportException("ocr detector 哑推理输出为空")
                }
            },
        )

        runtimeVerifier.verifyOnnx(
            modelFile = recFile,
            timeoutMs = smokeTimeoutMs,
            planInputs = { inputs, outputs ->
                val pIn = inputs.singleOrNull()
                    ?: throw ModelImportException("ocr recognizer 运行时输入数量异常")
                if (pIn.dataType != TensorDataType.FLOAT32 || pIn.shape.size != 4) {
                    throw ModelImportException("ocr recognizer 运行时输入契约不匹配")
                }
                checkRuntimeDim(pIn.shape[1], 3L, "ocr recognizer channel")
                checkRuntimeDim(pIn.shape[2], contract.recInputHeight.toLong(), "ocr recognizer height")
                val dummyW = when {
                    pIn.shape[3] < 0L -> 128L
                    pIn.shape[3] == 0L -> throw ModelImportException("ocr recognizer 静态输入宽度不能为 0")
                    else -> pIn.shape[3]
                }
                if (dummyW > contract.recMaxWidth.toLong()) {
                    throw ModelImportException("ocr recognizer 静态输入宽度 $dummyW 超出 contract.recMaxWidth=${contract.recMaxWidth}")
                }

                val pOut = outputs.singleOrNull()
                    ?: throw ModelImportException("ocr recognizer 运行时输出数量异常")
                if (pOut.dataType != TensorDataType.FLOAT32 || pOut.shape.size != 3) {
                    throw ModelImportException("ocr recognizer 运行时输出契约不匹配")
                }
                if (pOut.shape[2] > 0L &&
                    (pOut.shape[2] < contract.dictSize + 1L || contract.blankIndex >= pOut.shape[2])
                ) {
                    throw ModelImportException("ocr recognizer 运行时词表维度 ${pOut.shape[2]} 与 dictSize=${contract.dictSize} 不匹配")
                }

                mapOf(
                    pIn.name to ModelRuntimeVerifier.DummyInputSpec.Float4d(
                        longArrayOf(1L, 3L, contract.recInputHeight.toLong(), dummyW),
                    ),
                )
            },
            validateOutputs = { outputs ->
                val out = outputs.singleOrNull()
                    ?: throw ModelImportException("ocr recognizer 哑推理输出数量异常")
                if (out.shape.size != 3 || out.shape[1] <= 0L) {
                    throw ModelImportException("ocr recognizer 哑推理输出形状必须为 [B, T, V]，实际=${out.shape.contentToString()}")
                }
                val v = out.shape[2]
                if (v < contract.dictSize + 1L || contract.blankIndex >= v) {
                    throw ModelImportException(
                        "ocr recognizer 哑推理输出词表维度 V=$v 与 dictSize=${contract.dictSize} / blankIndex=${contract.blankIndex} 不匹配",
                    )
                }
                if (out.floatValues == null || out.floatValues.isEmpty()) {
                    throw ModelImportException("ocr recognizer 哑推理输出为空")
                }
            },
        )
    }

    // ===================== Helpers =====================

    private fun resolveDeclaredFile(
        contentDir: File,
        manifest: ImportedModelManifest,
        key: String,
    ): File {
        val rel = manifest.files[key]
            ?: throw ModelImportException("manifest.files 缺少 '$key'")
        val file = File(contentDir, rel)
        if (!file.isFile || file.length() <= 0L) {
            throw ModelImportException("声明的文件 '$key' -> '$rel' 不存在或为空")
        }
        return file
    }

    private fun checkStaticDim(dim: OnnxGraphInspector.DimInfo, expected: Long, label: String) {
        if (!dim.isDynamic && dim.value != null && dim.value != expected) {
            throw ModelImportException("$label 维度不匹配：期望 $expected，实际=${dim.value}")
        }
    }

    private fun checkRuntimeDim(actual: Long, expected: Long, label: String) {
        if (actual > 0L && actual != expected) {
            throw ModelImportException("$label 运行时维度不匹配：期望 $expected，实际=$actual")
        }
    }

    private fun checkMultipleOf32IfStatic(dim: OnnxGraphInspector.DimInfo, label: String) {
        if (!dim.isDynamic && dim.value != null) {
            if (dim.value < 32L || dim.value % 32L != 0L) {
                throw ModelImportException("$label 静态维度=${dim.value} 必须 >= 32 且为 32 的倍数")
            }
        }
    }
}
