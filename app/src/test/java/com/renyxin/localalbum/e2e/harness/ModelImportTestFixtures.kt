package com.renyxin.localalbum.e2e.harness

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-JVM E2E test fixture factory for standardized `.zip` model packages (Phase A/B).
 *
 * Synthesizes:
 * 1. Valid `manifest.json` v1 descriptors for `semantic`, `scene` (ONNX/TFLite), `face`, and `ocr`.
 * 2. Real ONNX `ModelProto` binary Protobuf payloads (zero external protobuf dependency), including
 *    `FunctionProto` (field 25/7), nested subgraph `AttributeProto.g`/`graphs` (field 6/11),
 *    `TensorProto.data_location = EXTERNAL` (field 14), and truncated/overlong varints.
 * 3. Genuine pure-Kotlin TFLite FlatBuffer (`TFL3`) binaries (`operator_codes` + `subgraphs[0]`)
 *    for both valid classifiers and `BuiltinOperator.CUSTOM = 32` / `custom_code` negatives.
 * 4. Valid 4-slot `.zip` archives and adversarial `.zip` packages (Zip Slip, Zip Bomb with unknown
 *    `ZipEntry.size`, excess entry count, Unix symlinks, bogus `"ONNX"` headers, disallowed
 *    custom-op domains, contract mismatches).
 *
 * Compiles cleanly across both `fullDebug` and `liteDebug` without referencing M2/M3/M4 classes.
 */
object ModelImportTestFixtures {

    enum class OnnxElemType(val protoCode: Int) {
        FLOAT(1),
        UINT8(2),
        INT8(3),
        INT32(6),
        INT64(7),
    }

    sealed interface OnnxDim {
        data class Fixed(val value: Long) : OnnxDim
        data class Symbolic(val name: String) : OnnxDim
    }

    data class OnnxTensorDef(
        val name: String,
        val elemType: OnnxElemType,
        val dims: List<OnnxDim>,
    )

    data class OnnxAttributeDef(
        val name: String,
        val graph: OnnxGraphDef? = null,
        val graphs: List<OnnxGraphDef> = emptyList(),
    )

    data class OnnxGraphDef(
        val name: String = "subgraph",
        val nodes: List<OnnxNodeDef> = emptyList(),
        val inputs: List<OnnxTensorDef> = emptyList(),
        val outputs: List<OnnxTensorDef> = emptyList(),
    )

    data class OnnxNodeDef(
        val opType: String,
        val domain: String = "",
        val inputs: List<String> = emptyList(),
        val outputs: List<String> = emptyList(),
        val name: String = opType,
        val attributes: List<OnnxAttributeDef> = emptyList(),
    )

    data class OnnxFunctionDef(
        val name: String,
        val domain: String = "local.test",
        val inputs: List<String>,
        val outputs: List<String>,
        val nodes: List<OnnxNodeDef>,
        val opsetDomains: List<Pair<String, Long>> = listOf("" to 17L),
    )

    data class OnnxExternalInitializerDef(
        val name: String,
        val elemType: OnnxElemType = OnnxElemType.FLOAT,
        val dims: List<Long> = listOf(1L),
        val externalLocation: String = "../../../../etc/passwd",
    )

    enum class ContractMismatchKind {
        MISSING_AUXILIARY_FILE,
        WRONG_LABELS_COUNT,
        WRONG_DICT_SIZE,
        WRONG_TENSOR_DTYPE,
        WRONG_TENSOR_DIM,
        WRONG_FACE_DETECTOR_OUTPUT_COUNT,
        UNSUPPORTED_SCHEMA_VERSION,
        SLOT_ARCH_MISMATCH,
        INVALID_PROVIDER_PREFIX,
        MANIFEST_IN_SUBDIR,
        MANIFEST_FILES_PATH_TRAVERSAL,
        SCENE_BACKGROUND_OFF_BY_ONE,
        SEMANTIC_IMAGE_SIZE_MISMATCH,
        FACE_RECOGNIZER_INPUT_MISMATCH,
        FACE_EMBEDDING_DIM_MISMATCH,
        FACE_NO_FIVE_POINT_LANDMARKS,
        FACE_SCRFD_STRIDES_MISMATCH,
        OCR_REC_HEIGHT_MISMATCH,
        OCR_DET_OUTPUT_SHAPE_MISMATCH,
    }

    // =========================================================================
    // Pure-JVM ONNX ModelProto Binary Protobuf Builder & TFLite TFL3 FlatBuffer
    // =========================================================================

    /**
     * Builds a valid binary ONNX `ModelProto` matching `onnx.proto3` wire format:
     * - `ir_version` (field 1, varint)
     * - `producer_name` (field 2, string)
     * - `graph` (field 7, `GraphProto`) -> `node` (1), `name` (2), `initializer` (5), `input` (11), `output` (12)
     * - `opset_import` (field 8, `OperatorSetIdProto`) -> `domain` (1), `version` (2)
     * - `functions` (field 25, repeated `FunctionProto`) -> `name` (1), `input` (4), `output` (5), `node` (7), `opset_import` (9), `domain` (10)
     */
    fun buildMinimalOnnxProtoBytes(
        irVersion: Long = 9L,
        producerName: String = "LocalAlbumTestFixture",
        opsetDomains: List<Pair<String, Long>> = listOf("" to 17L),
        nodes: List<OnnxNodeDef> = listOf(OnnxNodeDef(opType = "Identity", domain = "")),
        inputs: List<OnnxTensorDef> = listOf(
            OnnxTensorDef(
                name = "input",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3), OnnxDim.Fixed(224), OnnxDim.Fixed(224)),
            ),
        ),
        outputs: List<OnnxTensorDef> = listOf(
            OnnxTensorDef(
                name = "output",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(512)),
            ),
        ),
        initializers: List<OnnxExternalInitializerDef> = emptyList(),
        functions: List<OnnxFunctionDef> = emptyList(),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        // ModelProto.ir_version = 1 (varint)
        writeVarintField(out, fieldNumber = 1, value = irVersion)
        // ModelProto.producer_name = 2 (string)
        writeStringField(out, fieldNumber = 2, value = producerName)
        // ModelProto.graph = 7 (GraphProto)
        val graphBytes = buildGraphProtoBytes(
            graphName = "test_graph",
            nodes = nodes,
            inputs = inputs,
            outputs = outputs,
            initializers = initializers,
        )
        writeBytesField(out, fieldNumber = 7, value = graphBytes)
        // ModelProto.opset_import = 8 (repeated OperatorSetIdProto)
        for ((domain, version) in opsetDomains) {
            writeBytesField(out, fieldNumber = 8, value = buildOpsetImportBytes(domain, version))
        }
        // ModelProto.functions = 25 (repeated FunctionProto)
        for (fn in functions) {
            writeBytesField(out, fieldNumber = 25, value = buildFunctionProtoBytes(fn))
        }
        return out.toByteArray()
    }

    /**
     * Builds a genuine minimal TFLite FlatBuffer (`"TFL3"` at bytes `4..7`) containing
     * `Model.version` (field 0), `Model.operator_codes` (field 1), and `Model.subgraphs[0]`
     * (field 2 -> `tensors`, `inputs`, `outputs`).
     * Total payload exceeds 256 bytes so both `package_model_zip.py` and `TfliteModelInspector`
     * exercise full FlatBuffer table/opcode/shape/dtype parsing rather than stub bypass.
     */
    fun buildTfliteClassifierBytes(
        inputHeight: Int = 224,
        inputWidth: Int = 224,
        numClasses: Int = 4,
        inputType: Int = 0, // 0 = FLOAT32, 3 = UINT8
        outputType: Int = 0, // 0 = FLOAT32
        builtinOpCode: Int = 25, // 25 = SOFTMAX, 32 = CUSTOM
        customCode: String? = null,
    ): ByteArray {
        val fb = MiniFlatBufferBuilder()

        val inNameOff = fb.createString("serving_default_images:0")
        val inShapeOff = fb.createInt32Vector(listOf(1, inputHeight, inputWidth, 3))
        val inTensor = fb.createTable(
            numFields = 4,
            fields = listOf(
                Triple(0, 'O', inShapeOff),
                Triple(1, 'B', inputType),
                Triple(3, 'O', inNameOff),
            ),
        )

        val outNameOff = fb.createString("StatefulPartitionedCall:0")
        val outShapeOff = fb.createInt32Vector(listOf(1, numClasses))
        val outTensor = fb.createTable(
            numFields = 4,
            fields = listOf(
                Triple(0, 'O', outShapeOff),
                Triple(1, 'B', outputType),
                Triple(3, 'O', outNameOff),
            ),
        )

        val tensorsVec = fb.createOffsetVector(listOf(inTensor, outTensor))
        val inputsVec = fb.createInt32Vector(listOf(0))
        val outputsVec = fb.createInt32Vector(listOf(1))
        val sg0 = fb.createTable(
            numFields = 3,
            fields = listOf(
                Triple(0, 'O', tensorsVec),
                Triple(1, 'O', inputsVec),
                Triple(2, 'O', outputsVec),
            ),
        )
        val subgraphsVec = fb.createOffsetVector(listOf(sg0))

        val opCodeFields = buildList {
            if (builtinOpCode in -128..127) {
                add(Triple(0, 'B', builtinOpCode))
            }
            if (!customCode.isNullOrEmpty()) {
                add(Triple(1, 'O', fb.createString(customCode)))
            }
            add(Triple(3, 'I', builtinOpCode))
        }
        val opCode = fb.createTable(numFields = 4, fields = opCodeFields)
        val opCodesVec = fb.createOffsetVector(listOf(opCode))

        val model = fb.createTable(
            numFields = 3,
            fields = listOf(
                Triple(0, 'I', 3),
                Triple(1, 'O', opCodesVec),
                Triple(2, 'O', subgraphsVec),
            ),
        )
        return fb.finishTfl3(model)
    }

    /**
     * Lightweight `"TFL3"` header stub (`<= 256` bytes, no FlatBuffer vtable) kept for
     * `TfliteModelInspectorTest` stub-bypass compatibility. For genuine FlatBuffer `.tflite`
     * models (used by `createValidSceneTfliteZip`), see [buildTfliteClassifierBytes].
     */
    fun buildMinimalTfliteStubBytes(payloadSize: Int = 64): ByteArray {
        val totalSize = payloadSize.coerceAtLeast(32)
        val bytes = ByteArray(totalSize)
        bytes[0] = 0x1C
        bytes[1] = 0x00
        bytes[2] = 0x00
        bytes[3] = 0x00
        bytes[4] = 'T'.code.toByte()
        bytes[5] = 'F'.code.toByte()
        bytes[6] = 'L'.code.toByte()
        bytes[7] = '3'.code.toByte()
        bytes[28] = 0x03
        return bytes
    }

    /**
     * Intentionally bogus `"ONNX"` ASCII header bytes to verify production code never accepts the
     * broken magic check from legacy `TensorMetadataParser`.
     */
    fun buildBogusOnnxMagicBytes(): ByteArray =
        "ONNX\u0000\u0000\u0000\u0001not_a_real_protobuf_model".toByteArray(StandardCharsets.UTF_8)

    /**
     * Builds an ONNX `ModelProto` whose main `graph` is clean, but `ModelProto.functions` (field 25)
     * contains a `FunctionProto` whose `node` (field 7) uses a disallowed custom-op domain.
     */
    fun buildCustomOpInFunctionOnnxBytes(
        customDomain: String = "com.evil.fn",
        includeCustomOpsetInFunction: Boolean = false,
    ): ByteArray {
        val fnOpsets = if (includeCustomOpsetInFunction) {
            listOf("" to 17L, customDomain to 1L)
        } else {
            listOf("" to 17L)
        }
        return buildMinimalOnnxProtoBytes(
            opsetDomains = listOf("" to 17L),
            nodes = listOf(OnnxNodeDef("Softmax", domain = "", inputs = listOf("input"), outputs = listOf("logits"))),
            inputs = listOf(
                OnnxTensorDef(
                    name = "input",
                    elemType = OnnxElemType.FLOAT,
                    dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3), OnnxDim.Fixed(224), OnnxDim.Fixed(224)),
                ),
            ),
            outputs = listOf(
                OnnxTensorDef(
                    name = "logits",
                    elemType = OnnxElemType.FLOAT,
                    dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3)),
                ),
            ),
            functions = listOf(
                OnnxFunctionDef(
                    name = "custom_fn",
                    domain = "local.test",
                    inputs = listOf("x"),
                    outputs = listOf("y"),
                    nodes = listOf(
                        OnnxNodeDef(
                            opType = "EvilFnOp",
                            domain = customDomain,
                            inputs = listOf("x"),
                            outputs = listOf("y"),
                            name = "evil_fn_node",
                        ),
                    ),
                    opsetDomains = fnOpsets,
                ),
            ),
        )
    }

    /**
     * Builds an ONNX `ModelProto` whose top-level `opset_import` and `graph.node.domain` are clean,
     * but a nested subgraph in `AttributeProto.g` (field 6) or `AttributeProto.graphs` (field 11)
     * contains a disallowed custom-op domain.
     */
    fun buildCustomOpInSubgraphOnnxBytes(
        customDomain: String = "com.evil.sub",
        useGraphsList: Boolean = false,
    ): ByteArray {
        val subgraph = OnnxGraphDef(
            name = "evil_subgraph",
            nodes = listOf(
                OnnxNodeDef(
                    opType = "EvilSubOp",
                    domain = customDomain,
                    inputs = listOf("sub_in"),
                    outputs = listOf("sub_out"),
                    name = "evil_sub_node",
                ),
            ),
            inputs = listOf(
                OnnxTensorDef("sub_in", OnnxElemType.FLOAT, listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3))),
            ),
            outputs = listOf(
                OnnxTensorDef("sub_out", OnnxElemType.FLOAT, listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3))),
            ),
        )
        val attr = if (useGraphsList) {
            OnnxAttributeDef(name = "branches", graphs = listOf(subgraph))
        } else {
            OnnxAttributeDef(name = "then_branch", graph = subgraph)
        }
        return buildMinimalOnnxProtoBytes(
            opsetDomains = listOf("" to 17L),
            nodes = listOf(
                OnnxNodeDef(
                    opType = if (useGraphsList) "Loop" else "If",
                    domain = "",
                    inputs = listOf("input"),
                    outputs = listOf("logits"),
                    name = "control_flow_node",
                    attributes = listOf(attr),
                ),
            ),
            inputs = listOf(
                OnnxTensorDef(
                    name = "input",
                    elemType = OnnxElemType.FLOAT,
                    dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3), OnnxDim.Fixed(224), OnnxDim.Fixed(224)),
                ),
            ),
            outputs = listOf(
                OnnxTensorDef(
                    name = "logits",
                    elemType = OnnxElemType.FLOAT,
                    dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3)),
                ),
            ),
        )
    }

    /**
     * Builds an ONNX `ModelProto` whose `GraphProto.initializer` declares
     * `TensorProto.data_location = EXTERNAL` (field 14 = 1) pointing outside the archive.
     */
    fun buildExternalDataOnnxBytes(
        externalLocation: String = "../../../../etc/passwd",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = listOf("" to 17L),
        nodes = listOf(OnnxNodeDef("Softmax", domain = "", inputs = listOf("input"), outputs = listOf("logits"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "input",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3), OnnxDim.Fixed(224), OnnxDim.Fixed(224)),
            ),
            OnnxTensorDef(
                name = "ext_weight",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Fixed(1)),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "logits",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3)),
            ),
        ),
        initializers = listOf(
            OnnxExternalInitializerDef(
                name = "ext_weight",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(1L),
                externalLocation = externalLocation,
            ),
        ),
    )

    /**
     * Builds malformed ONNX Protobuf bytes: either a truncated varint ending with continuation bit `0x80`
     * or an overlong >10-byte varint.
     */
    fun buildTruncatedVarintOnnxBytes(overlong: Boolean = false): ByteArray = if (overlong) {
        byteArrayOf(0x08) + ByteArray(11) { 0x80.toByte() } + byteArrayOf(0x01)
    } else {
        // ir_version=9 (0x08 0x09), field 7 GraphProto tag (0x3A), truncated length varint (0x80)
        byteArrayOf(0x08, 0x09, 0x3A, 0x80.toByte())
    }

    // =========================================================================
    // Slot-Specific ONNX Payload Builders (Aligned with PROJECT.md §1)
    // =========================================================================

    fun buildSemanticVisualOnnxBytes(
        imageSize: Int = 224,
        embeddingDim: Int = 512,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 17L),
        nodeDomain: String = "",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = opsetDomains,
        nodes = listOf(OnnxNodeDef("Identity", domain = nodeDomain, inputs = listOf("image"), outputs = listOf("image_embeddings"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "image",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(
                    OnnxDim.Symbolic("batch_size"),
                    OnnxDim.Fixed(3),
                    OnnxDim.Fixed(imageSize.toLong()),
                    OnnxDim.Fixed(imageSize.toLong()),
                ),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "image_embeddings",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Symbolic("batch_size"), OnnxDim.Fixed(embeddingDim.toLong())),
            ),
        ),
    )

    fun buildSemanticTextOnnxBytes(
        contextLength: Int = 77,
        embeddingDim: Int = 512,
        inputElemType: OnnxElemType = OnnxElemType.INT64,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 17L),
        nodeDomain: String = "",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = opsetDomains,
        nodes = listOf(OnnxNodeDef("Identity", domain = nodeDomain, inputs = listOf("text"), outputs = listOf("text_embeddings"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "text",
                elemType = inputElemType,
                dims = listOf(OnnxDim.Symbolic("batch_size"), OnnxDim.Fixed(contextLength.toLong())),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "text_embeddings",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Symbolic("batch_size"), OnnxDim.Fixed(embeddingDim.toLong())),
            ),
        ),
    )

    fun buildMultiInputTextOnnxBytes(
        inputSpecs: List<Pair<String, OnnxElemType>> = listOf(
            "input_ids" to OnnxElemType.INT64,
            "attention_mask" to OnnxElemType.INT64,
        ),
        seqLen: Int = 64,
        embeddingDim: Int = 768,
        outputRank: Int = 2,
        irVersion: Long = 9L,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 17L),
        nodeDomain: String = "",
        externalInitializer: OnnxExternalInitializerDef? = null,
    ): ByteArray {
        val outputDims = if (outputRank == 3) {
            listOf(
                OnnxDim.Symbolic("batch_size"),
                OnnxDim.Fixed(seqLen.toLong()),
                OnnxDim.Fixed(embeddingDim.toLong()),
            )
        } else {
            listOf(
                OnnxDim.Symbolic("batch_size"),
                OnnxDim.Fixed(embeddingDim.toLong()),
            )
        }
        return buildMinimalOnnxProtoBytes(
            irVersion = irVersion,
            opsetDomains = opsetDomains,
            nodes = listOf(
                OnnxNodeDef(
                    opType = "Identity",
                    domain = nodeDomain,
                    inputs = listOf(inputSpecs.first().first),
                    outputs = listOf("last_hidden_state"),
                ),
            ),
            inputs = inputSpecs.map { (name, elemType) ->
                OnnxTensorDef(
                    name = name,
                    elemType = elemType,
                    dims = listOf(OnnxDim.Symbolic("batch_size"), OnnxDim.Fixed(seqLen.toLong())),
                )
            },
            outputs = listOf(
                OnnxTensorDef(
                    name = "last_hidden_state",
                    elemType = OnnxElemType.FLOAT,
                    dims = outputDims,
                ),
            ),
            initializers = listOfNotNull(externalInitializer),
        )
    }

    /**
     * Builds a valid binary SentencePiece `ModelProto` containing `pieces` (field 1)
     * and optional `TrainerSpec` (field 2).
     */
    fun buildMinimalSentencePieceProtoBytes(
        pieces: List<Pair<String, Float>> = listOf(
            "<unk>" to 0.0f,
            "<s>" to 0.0f,
            "</s>" to 0.0f,
            "\u2581hello" to -1.5f,
            "\u2581world" to -2.0f,
        ),
        unkId: Int = 0,
        bosId: Int = 1,
        eosId: Int = 2,
        padId: Int = -1,
        modelType: Int = 1, // 1 = UNIGRAM
    ): ByteArray {
        val out = ByteArrayOutputStream()
        for ((idx, pair) in pieces.withIndex()) {
            val (piece, score) = pair
            val spEntry = ByteArrayOutputStream().apply {
                writeStringField(this, fieldNumber = 1, value = piece)
                // score: field 2, wireType 5 (fixed32)
                writeRawVarint(this, (2L shl 3) or 5L)
                val bits = java.lang.Float.floatToIntBits(score)
                write(bits and 0xFF)
                write((bits ushr 8) and 0xFF)
                write((bits ushr 16) and 0xFF)
                write((bits ushr 24) and 0xFF)
                // type: field 3 (UNKNOWN=2 for <unk>, CONTROL=3 for <s>/</s>, NORMAL=1 otherwise)
                val pieceType = when {
                    idx == unkId -> 2L
                    idx == bosId || idx == eosId || idx == padId -> 3L
                    else -> 1L
                }
                writeVarintField(this, fieldNumber = 3, value = pieceType)
            }.toByteArray()
            writeBytesField(out, fieldNumber = 1, value = spEntry)
        }
        val trainerSpec = ByteArrayOutputStream().apply {
            writeVarintField(this, fieldNumber = 3, value = modelType.toLong())
            if (unkId >= 0) writeVarintField(this, fieldNumber = 40, value = unkId.toLong())
            if (bosId >= 0) writeVarintField(this, fieldNumber = 41, value = bosId.toLong())
            if (eosId >= 0) writeVarintField(this, fieldNumber = 42, value = eosId.toLong())
            if (padId >= 0) writeVarintField(this, fieldNumber = 43, value = padId.toLong())
        }.toByteArray()
        writeBytesField(out, fieldNumber = 2, value = trainerSpec)
        return out.toByteArray()
    }

    fun buildSceneOnnxBytes(
        inputWidth: Int = 224,
        inputHeight: Int = 224,
        numClasses: Int = 3,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 14L),
        nodeDomain: String = "",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = opsetDomains,
        nodes = listOf(OnnxNodeDef("Softmax", domain = nodeDomain, inputs = listOf("input"), outputs = listOf("logits"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "input",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(
                    OnnxDim.Fixed(1),
                    OnnxDim.Fixed(3),
                    OnnxDim.Fixed(inputHeight.toLong()),
                    OnnxDim.Fixed(inputWidth.toLong()),
                ),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "logits",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(numClasses.toLong())),
            ),
        ),
    )

    fun buildFaceDetectorOnnxBytes(
        detInputSize: Int = 640,
        outputSetsCount: Int = 9,
        scrfdStrides: List<Int> = listOf(8, 16, 32),
        scrfdNumAnchors: Int = 2,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 11L),
        nodeDomain: String = "",
    ): ByteArray {
        require(outputSetsCount > 0) { "outputSetsCount must be > 0" }
        val anchorCounts = scrfdStrides.map { stride ->
            val cells = (detInputSize / stride).toLong()
            cells * cells * scrfdNumAnchors.toLong()
        }
        val allOutputs = buildList {
            anchorCounts.forEachIndexed { idx, count ->
                add(OnnxTensorDef("score_$idx", OnnxElemType.FLOAT, listOf(OnnxDim.Fixed(count), OnnxDim.Fixed(1))))
                add(OnnxTensorDef("bbox_$idx", OnnxElemType.FLOAT, listOf(OnnxDim.Fixed(count), OnnxDim.Fixed(4))))
                add(OnnxTensorDef("kps_$idx", OnnxElemType.FLOAT, listOf(OnnxDim.Fixed(count), OnnxDim.Fixed(10))))
            }
        }.take(outputSetsCount)

        return buildMinimalOnnxProtoBytes(
            opsetDomains = opsetDomains,
            nodes = allOutputs.mapIndexed { idx, outTensor ->
                OnnxNodeDef(
                    opType = "Identity",
                    domain = nodeDomain,
                    inputs = listOf("input.1"),
                    outputs = listOf(outTensor.name),
                    name = "identity_$idx",
                )
            },
            inputs = listOf(
                OnnxTensorDef(
                    name = "input.1",
                    elemType = OnnxElemType.FLOAT,
                    dims = listOf(
                        OnnxDim.Fixed(1),
                        OnnxDim.Fixed(3),
                        OnnxDim.Fixed(detInputSize.toLong()),
                        OnnxDim.Fixed(detInputSize.toLong()),
                    ),
                ),
            ),
            outputs = allOutputs,
        )
    }

    fun buildFaceRecognizerOnnxBytes(
        recInputSize: Int = 112,
        embeddingDim: Int = 512,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 11L),
        nodeDomain: String = "",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = opsetDomains,
        nodes = listOf(OnnxNodeDef("Identity", domain = nodeDomain, inputs = listOf("input.1"), outputs = listOf("embedding"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "input.1",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(
                    OnnxDim.Symbolic("batch"),
                    OnnxDim.Fixed(3),
                    OnnxDim.Fixed(recInputSize.toLong()),
                    OnnxDim.Fixed(recInputSize.toLong()),
                ),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "embedding",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Symbolic("batch"), OnnxDim.Fixed(embeddingDim.toLong())),
            ),
        ),
    )

    fun buildOcrDetectorOnnxBytes(
        outputChannels: Int = 1,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 11L),
        nodeDomain: String = "",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = opsetDomains,
        nodes = listOf(OnnxNodeDef("Sigmoid", domain = nodeDomain, inputs = listOf("x"), outputs = listOf("prob_map"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "x",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Symbolic("B"), OnnxDim.Fixed(3), OnnxDim.Symbolic("H"), OnnxDim.Symbolic("W")),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "prob_map",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Symbolic("B"), OnnxDim.Fixed(outputChannels.toLong()), OnnxDim.Symbolic("H"), OnnxDim.Symbolic("W")),
            ),
        ),
    )

    fun buildOcrRecognizerOnnxBytes(
        recInputHeight: Int = 48,
        vocabOutputDim: Int = 11,
        opsetDomains: List<Pair<String, Long>> = listOf("" to 11L),
        nodeDomain: String = "",
    ): ByteArray = buildMinimalOnnxProtoBytes(
        opsetDomains = opsetDomains,
        nodes = listOf(OnnxNodeDef("Softmax", domain = nodeDomain, inputs = listOf("x"), outputs = listOf("ctc_logits"))),
        inputs = listOf(
            OnnxTensorDef(
                name = "x",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(
                    OnnxDim.Symbolic("B"),
                    OnnxDim.Fixed(3),
                    OnnxDim.Fixed(recInputHeight.toLong()),
                    OnnxDim.Symbolic("W"),
                ),
            ),
        ),
        outputs = listOf(
            OnnxTensorDef(
                name = "ctc_logits",
                elemType = OnnxElemType.FLOAT,
                dims = listOf(OnnxDim.Symbolic("B"), OnnxDim.Symbolic("T"), OnnxDim.Fixed(vocabOutputDim.toLong())),
            ),
        ),
    )

    // =========================================================================
    // Manifest v1 JSON Builders (Aligned with PROJECT.md Interface Contract §1)
    // =========================================================================

    fun semanticManifestJson(
        providerId: String = "imported:semantic:eva02_b16_test",
        modelId: String = "eva02_b16_224",
        displayName: String = "EVA02-CLIP-B/16@224 (测试)",
        imageSize: Int = 224,
        contextLength: Int = 77,
        embeddingDim: Int = 512,
        schemaVersion: Int = 1,
        architectureFamily: String = "clip_dual_encoder_onnx",
        visualPath: String = "visual.onnx",
        textPath: String = "text.onnx",
        vocabPath: String = "vocab.json",
        mergesPath: String = "merges.txt",
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "semantic")
        put("architectureFamily", architectureFamily)
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put("description", "Standardized semantic test package")
        put(
            "files",
            JSONObject().apply {
                put("visualModel", visualPath)
                put("textModel", textPath)
                put("vocab", vocabPath)
                put("merges", mergesPath)
                put("tokenizerConfig", "tokenizer_config.json")
            },
        )
        put(
            "contract",
            JSONObject().apply {
                put("imageSize", imageSize)
                put("contextLength", contextLength)
                put("embeddingDim", embeddingDim)
                put("mean", JSONArray(listOf(0.48145466, 0.4578275, 0.40821073)))
                put("std", JSONArray(listOf(0.26862954, 0.26130258, 0.27577711)))
                put("sotTokenId", 49406)
                put("eotTokenId", 49407)
                put("l2Normalize", true)
            },
        )
    }.toString(2)

    fun sceneOnnxManifestJson(
        providerId: String = "imported:scene:places_onnx_test",
        modelId: String = "scene_onnx_test",
        displayName: String = "场景分类 ONNX (测试)",
        inputWidth: Int = 224,
        inputHeight: Int = 224,
        numClasses: Int = 3,
        hasBackgroundClass: Boolean = false,
        schemaVersion: Int = 1,
        modelPath: String = "scene.onnx",
        labelsPath: String = "labels.txt",
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "scene")
        put("architectureFamily", "image_classifier_onnx")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put(
            "files",
            JSONObject().apply {
                put("model", modelPath)
                put("labels", labelsPath)
            },
        )
        put(
            "contract",
            JSONObject().apply {
                put("inputWidth", inputWidth)
                put("inputHeight", inputHeight)
                put("numClasses", numClasses)
                put("normalizeMean", JSONArray(listOf(0.485, 0.456, 0.406)))
                put("normalizeStd", JSONArray(listOf(0.229, 0.224, 0.225)))
                put("bgrToRgb", true)
                put("cropToSquare", true)
                put("hasBackgroundClass", hasBackgroundClass)
            },
        )
    }.toString(2)

    fun sceneTfliteManifestJson(
        providerId: String = "imported:scene:mobilenet_tflite_test",
        modelId: String = "scene_tflite_test",
        displayName: String = "场景分类 TFLite (测试)",
        inputWidth: Int = 224,
        inputHeight: Int = 224,
        numClasses: Int = 4,
        hasBackgroundClass: Boolean = true,
        schemaVersion: Int = 1,
        modelPath: String = "scene.tflite",
        labelsPath: String = "labels.txt",
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "scene")
        put("architectureFamily", "image_classifier_tflite")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "tflite")
        put(
            "files",
            JSONObject().apply {
                put("model", modelPath)
                put("labels", labelsPath)
            },
        )
        put(
            "contract",
            JSONObject().apply {
                put("inputWidth", inputWidth)
                put("inputHeight", inputHeight)
                put("numClasses", numClasses)
                put("normalizeMean", JSONArray(listOf(0.5, 0.5, 0.5)))
                put("normalizeStd", JSONArray(listOf(0.5, 0.5, 0.5)))
                put("bgrToRgb", true)
                put("cropToSquare", true)
                put("hasBackgroundClass", hasBackgroundClass)
            },
        )
    }.toString(2)

    fun faceManifestJson(
        providerId: String = "imported:face:scrfd_arcface_test",
        modelId: String = "scrfd_arcface_test",
        displayName: String = "SCRFD + ArcFace (测试)",
        detInputSize: Int = 640,
        recInputSize: Int = 112,
        embeddingDim: Int = 512,
        supportsFivePointLandmarks: Boolean = true,
        scrfdStrides: List<Int> = listOf(8, 16, 32),
        schemaVersion: Int = 1,
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "face")
        put("architectureFamily", "scrfd_arcface_onnx")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put(
            "files",
            JSONObject().apply {
                put("detectorModel", "det_10g.onnx")
                put("recognizerModel", "w600k_r50.onnx")
            },
        )
        put(
            "contract",
            JSONObject().apply {
                put("detInputSize", detInputSize)
                put("recInputSize", recInputSize)
                put("embeddingDim", embeddingDim)
                put("supportsFivePointLandmarks", supportsFivePointLandmarks)
                put("scrfdStrides", JSONArray(scrfdStrides))
                put("scrfdNumAnchors", 2)
            },
        )
    }.toString(2)

    fun ocrManifestJson(
        providerId: String = "imported:ocr:ppocr_test",
        modelId: String = "ppocr_v5_test",
        displayName: String = "PP-OCR 测试包",
        detMaxSide: Int = 960,
        recInputHeight: Int = 48,
        recMaxWidth: Int = 1280,
        dictSize: Int = 10,
        schemaVersion: Int = 1,
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "ocr")
        put("architectureFamily", "ppocr_db_ctc_onnx")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put(
            "files",
            JSONObject().apply {
                put("detectorModel", "det.onnx")
                put("recognizerModel", "rec.onnx")
                put("dictionary", "dict.txt")
            },
        )
        put(
            "contract",
            JSONObject().apply {
                put("detMaxSide", detMaxSide)
                put("detMean", JSONArray(listOf(0.485, 0.456, 0.406)))
                put("detStd", JSONArray(listOf(0.229, 0.224, 0.225)))
                put("recInputHeight", recInputHeight)
                put("recMaxWidth", recMaxWidth)
                put("blankIndex", 0)
                put("dictSize", dictSize)
            },
        )
    }.toString(2)

    // =========================================================================
    // Minimal Valid Auxiliary Files (CLIP BPE, Scene Labels, OCR Dictionary)
    // =========================================================================

    fun minimalClipVocabJson(): String = JSONObject().apply {
        put("!", 0)
        put("a</w>", 1)
        put("photo</w>", 2)
        put("cat</w>", 3)
        put("dog</w>", 4)
        put("海边</w>", 5)
        put("<|startoftext|>", 49406)
        put("<|endoftext|>", 49407)
    }.toString()

    fun minimalClipMergesTxt(): String = listOf(
        "#version: 0.2",
        "c a",
        "ca t</w>",
        "p h",
    ).joinToString("\n")

    fun minimalClipTokenizerConfigJson(contextLength: Int = 77): String = JSONObject().apply {
        put("model_max_length", contextLength)
        put("do_lower_case", true)
        put("tokenizer_class", "CLIPTokenizer")
    }.toString()

    fun minimalLabelsTxt(count: Int = 3): String =
        (1..count).joinToString("\n") { idx -> "scene_label_$idx" }

    fun minimalOcrDictionaryTxt(count: Int = 10): String =
        listOf("　", "0", "1", "2", "3", "4", "A", "B", "中", "文")
            .take(count)
            .let { base ->
                if (base.size >= count) base else base + (base.size until count).map { "c$it" }
            }
            .joinToString("\n")

    fun minimalVocabTxt(): String = listOf(
        "[PAD]",
        "[UNK]",
        "[CLS]",
        "[SEP]",
        "hello",
        "world",
        "##s",
        "日",
        "落",
    ).joinToString("\n")

    fun minimalTokenizerJson(
        modelType: String = "Unigram",
        unigramVocab: List<Pair<String, Double>> = listOf(
            "<unk>" to 0.0,
            "<s>" to 0.0,
            "</s>" to 0.0,
            "\u2581hello" to -1.2,
            "\u2581world" to -1.5,
        ),
        wordPieceVocab: Map<String, Int> = mapOf(
            "[PAD]" to 0,
            "[UNK]" to 100,
            "[CLS]" to 101,
            "[SEP]" to 102,
            "hello" to 103,
            "world" to 104,
            "##s" to 105,
        ),
    ): String {
        val modelObj = JSONObject().apply {
            put("type", modelType)
            if (modelType.equals("Unigram", ignoreCase = true)) {
                put("unk_id", 0)
                put(
                    "vocab",
                    JSONArray().apply {
                        unigramVocab.forEach { (piece, score) ->
                            put(JSONArray().apply { put(piece); put(score) })
                        }
                    },
                )
            } else {
                put(
                    "vocab",
                    JSONObject().apply {
                        wordPieceVocab.forEach { (tok, id) -> put(tok, id) }
                    },
                )
            }
        }
        return JSONObject().apply {
            put("version", "1.0")
            put("model", modelObj)
            put("added_tokens", JSONArray())
        }.toString(2)
    }

    fun v2CompanionManifestJson(
        providerId: String = "imported:semantic:siglip2_base_test",
        modelId: String = "siglip2-base-patch16-224",
        displayName: String = "SigLIP2 Base (Text Companion)",
        tokenizerType: String = "sentencepiece",
        embeddingDim: Int = 768,
        maxSeqLen: Int = 64,
        pooling: String = "eos",
        skipEnglishTranslation: Boolean = true,
        lowercase: Boolean = true,
        nfkcNormalize: Boolean = true,
        inputIdsName: String = "input_ids",
        attentionMaskName: String? = "attention_mask",
        tokenTypeIdsName: String? = null,
        dtype: String? = "int64",
        filesOverride: Map<String, String>? = null,
    ): String = JSONObject().apply {
        put("schemaVersion", 2)
        put("slotId", "semantic")
        put("mode", "text_only_companion")
        put("architectureFamily", "clip_dual_encoder_onnx")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put(
            "files",
            JSONObject().apply {
                if (filesOverride != null) {
                    filesOverride.forEach { (k, v) -> put(k, v) }
                } else {
                    put("textModel", "text_model.onnx")
                    when (tokenizerType) {
                        "wordpiece" -> put("vocabTxt", "vocab.txt")
                        "sentencepiece" -> put("tokenizerJson", "tokenizer.json")
                        else -> {
                            put("vocab", "vocab.json")
                            put("merges", "merges.txt")
                        }
                    }
                }
            },
        )
        put(
            "contract",
            JSONObject().apply {
                put("embeddingDim", embeddingDim)
                put("contextLength", maxSeqLen)
                put("maxSeqLen", maxSeqLen)
                put("tokenizerType", tokenizerType)
                put("lowercase", lowercase)
                put("nfkcNormalize", nfkcNormalize)
                put("skipEnglishTranslation", skipEnglishTranslation)
                put("l2Normalize", true)
                put("pooling", pooling)
                put(
                    "inputBindings",
                    JSONObject().apply {
                        put("input_ids", inputIdsName)
                        put("attention_mask", attentionMaskName ?: JSONObject.NULL)
                        put("token_type_ids", tokenTypeIdsName ?: JSONObject.NULL)
                        put("dtype", dtype ?: JSONObject.NULL)
                    },
                )
            },
        )
    }.toString(2)

    fun createValidV2CompanionZip(
        targetFile: File,
        providerId: String = "imported:semantic:siglip2_base_test",
        modelId: String = "siglip2-base-patch16-224",
        displayName: String = "SigLIP2 Base (Text Companion)",
        tokenizerType: String = "sentencepiece",
        embeddingDim: Int = 768,
        maxSeqLen: Int = 64,
        pooling: String = "eos",
        skipEnglishTranslation: Boolean = true,
        outputRank: Int = 2,
        includeTokenTypeIds: Boolean = (tokenizerType == "wordpiece"),
        elemType: OnnxElemType = OnnxElemType.INT64,
        useSpModelFile: Boolean = false,
    ): File {
        val dtypeStr = if (elemType == OnnxElemType.INT32) "int32" else "int64"
        val tokenTypeName = if (includeTokenTypeIds) "token_type_ids" else null
        val inputSpecs = buildList {
            add("input_ids" to elemType)
            add("attention_mask" to elemType)
            if (includeTokenTypeIds) add("token_type_ids" to elemType)
        }
        val filesMap = linkedMapOf("textModel" to "text_model.onnx")
        val entries = linkedMapOf<String, ByteArray>()
        when (tokenizerType) {
            "wordpiece" -> {
                filesMap["vocabTxt"] = "vocab.txt"
                entries["vocab.txt"] = minimalVocabTxt().toByteArray(StandardCharsets.UTF_8)
            }
            "sentencepiece" -> {
                if (useSpModelFile) {
                    filesMap["spModel"] = "spiece.model"
                    entries["spiece.model"] = buildMinimalSentencePieceProtoBytes()
                } else {
                    filesMap["tokenizerJson"] = "tokenizer.json"
                    entries["tokenizer.json"] = minimalTokenizerJson(modelType = "Unigram").toByteArray(StandardCharsets.UTF_8)
                }
            }
            else -> {
                filesMap["vocab"] = "vocab.json"
                filesMap["merges"] = "merges.txt"
                entries["vocab.json"] = minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8)
                entries["merges.txt"] = minimalClipMergesTxt().toByteArray(StandardCharsets.UTF_8)
            }
        }
        val manifestJson = v2CompanionManifestJson(
            providerId = providerId,
            modelId = modelId,
            displayName = displayName,
            tokenizerType = tokenizerType,
            embeddingDim = embeddingDim,
            maxSeqLen = maxSeqLen,
            pooling = pooling,
            skipEnglishTranslation = skipEnglishTranslation,
            tokenTypeIdsName = tokenTypeName,
            dtype = dtypeStr,
            filesOverride = filesMap,
        )
        val orderedEntries = linkedMapOf<String, ByteArray>(
            "manifest.json" to manifestJson.toByteArray(StandardCharsets.UTF_8),
            "text_model.onnx" to buildMultiInputTextOnnxBytes(
                inputSpecs = inputSpecs,
                seqLen = maxSeqLen,
                embeddingDim = embeddingDim,
                outputRank = outputRank,
            ),
        )
        orderedEntries.putAll(entries)
        return writeZipEntries(targetFile, orderedEntries)
    }

    // =========================================================================
    // Valid 4-Slot .zip Package Builders
    // =========================================================================

    fun createValidSemanticZip(
        targetFile: File,
        providerId: String = "imported:semantic:eva02_b16_test",
        displayName: String = "EVA02-CLIP-B/16@224 (测试)",
        imageSize: Int = 224,
        embeddingDim: Int = 512,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to semanticManifestJson(
                providerId = providerId,
                displayName = displayName,
                imageSize = imageSize,
                embeddingDim = embeddingDim,
            ).toByteArray(StandardCharsets.UTF_8),
            "visual.onnx" to buildSemanticVisualOnnxBytes(imageSize = imageSize, embeddingDim = embeddingDim),
            "text.onnx" to buildSemanticTextOnnxBytes(embeddingDim = embeddingDim),
            "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
            "merges.txt" to minimalClipMergesTxt().toByteArray(StandardCharsets.UTF_8),
            "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createValidSceneOnnxZip(
        targetFile: File,
        providerId: String = "imported:scene:places_onnx_test",
        displayName: String = "场景分类 ONNX (测试)",
        numClasses: Int = 3,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(
                providerId = providerId,
                displayName = displayName,
                numClasses = numClasses,
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildSceneOnnxBytes(numClasses = numClasses),
            "labels.txt" to minimalLabelsTxt(numClasses).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createValidSceneTfliteZip(
        targetFile: File,
        providerId: String = "imported:scene:mobilenet_tflite_test",
        displayName: String = "场景分类 TFLite (测试)",
        numClasses: Int = 4,
        hasBackgroundClass: Boolean = true,
        inputType: Int = 0, // 0 = FLOAT32, 3 = UINT8
        labelsCount: Int = if (hasBackgroundClass) numClasses - 1 else numClasses,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneTfliteManifestJson(
                providerId = providerId,
                displayName = displayName,
                numClasses = numClasses,
                hasBackgroundClass = hasBackgroundClass,
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.tflite" to buildTfliteClassifierBytes(
                numClasses = numClasses,
                inputType = inputType,
            ),
            "labels.txt" to minimalLabelsTxt(labelsCount).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createValidFaceZip(
        targetFile: File,
        providerId: String = "imported:face:scrfd_arcface_test",
        displayName: String = "SCRFD + ArcFace (测试)",
        embeddingDim: Int = 512,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to faceManifestJson(
                providerId = providerId,
                displayName = displayName,
                embeddingDim = embeddingDim,
            ).toByteArray(StandardCharsets.UTF_8),
            "det_10g.onnx" to buildFaceDetectorOnnxBytes(),
            "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(embeddingDim = embeddingDim),
        ),
    )

    fun createValidOcrZip(
        targetFile: File,
        providerId: String = "imported:ocr:ppocr_test",
        displayName: String = "PP-OCR 测试包",
        dictSize: Int = 10,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to ocrManifestJson(
                providerId = providerId,
                displayName = displayName,
                dictSize = dictSize,
            ).toByteArray(StandardCharsets.UTF_8),
            "det.onnx" to buildOcrDetectorOnnxBytes(),
            "rec.onnx" to buildOcrRecognizerOnnxBytes(vocabOutputDim = dictSize + 2),
            "dict.txt" to minimalOcrDictionaryTxt(dictSize).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    // =========================================================================
    // Adversarial / Security / Contract-Mismatch .zip Builders
    // =========================================================================

    fun createZipSlipPackage(
        targetFile: File,
        traversalEntry: String = "../../evil.onnx",
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildSceneOnnxBytes(),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            traversalEntry to buildSceneOnnxBytes(),
        ),
    )

    /**
     * Produces a valid ZIP archive whose [symlinkEntryName] central directory header carries Unix
     * symlink mode (`0120777` -> `0xA1FF shl 16`) and `version made by = Unix (0x031E)`.
     */
    fun createSymlinkZipPackage(
        targetFile: File,
        symlinkEntryName: String = "scene.onnx",
    ): File {
        val rawZip = buildZipBytes(
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                symlinkEntryName to "/etc/passwd".toByteArray(StandardCharsets.UTF_8),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val patched = patchCentralDirectoryUnixMode(
            zipBytes = rawZip,
            targetEntryName = symlinkEntryName,
            unixMode = 0xA1FF,
        )
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(patched)
        return targetFile
    }

    fun createZipBombPackage(
        targetFile: File,
        uncompressedBytes: Int = 64 * 1024 * 1024,
    ): File {
        targetFile.parentFile?.mkdirs()
        ZipOutputStream(targetFile.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("labels.txt"))
            zos.write(minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("scene.onnx"))
            val chunk = ByteArray(64 * 1024)
            var remaining = uncompressedBytes
            while (remaining > 0) {
                val writeLen = minOf(chunk.size, remaining)
                zos.write(chunk, 0, writeLen)
                remaining -= writeLen
            }
            zos.closeEntry()
        }
        return targetFile
    }

    fun createZipBombUnknownSizePackage(
        targetFile: File,
        uncompressedBytes: Int = 8 * 1024 * 1024,
        spoofedCentralDirSize: Int = 1024,
    ): File {
        targetFile.parentFile?.mkdirs()
        val rawZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write(sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("labels.txt"))
                zos.write(minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()

                // Writing without setSize() emits data-descriptor bit 0x08 -> ZipInputStream sees entry.size == -1
                zos.putNextEntry(ZipEntry("scene.onnx"))
                val chunk = ByteArray(64 * 1024)
                var remaining = uncompressedBytes
                while (remaining > 0) {
                    val writeLen = minOf(chunk.size, remaining)
                    zos.write(chunk, 0, writeLen)
                    remaining -= writeLen
                }
                zos.closeEntry()
            }
            baos.toByteArray()
        }
        val patched = patchCentralDirectoryUncompressedSize(
            zipBytes = rawZip,
            targetEntryName = "scene.onnx",
            uncompressedSize = spoofedCentralDirSize,
        )
        targetFile.writeBytes(patched)
        return targetFile
    }

    fun createTooManyEntriesZipPackage(
        targetFile: File,
        entryCount: Int = 512,
    ): File {
        val entries = LinkedHashMap<String, ByteArray>(entryCount + 3)
        entries["manifest.json"] = sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8)
        entries["scene.onnx"] = buildSceneOnnxBytes()
        entries["labels.txt"] = minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8)
        for (i in 0 until entryCount) {
            entries["extra/file_$i.txt"] = byteArrayOf(0x41)
        }
        return writeZipEntries(targetFile, entries)
    }

    fun createBogusOnnxMagicZipPackage(targetFile: File): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(
                providerId = "imported:scene:bogus_onnx_magic",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildBogusOnnxMagicBytes(),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createCustomOpOnnxZipPackage(
        targetFile: File,
        customDomain: String = "com.evil.custom",
        inOpsetImport: Boolean = true,
        inNodeDomain: Boolean = true,
    ): File {
        val opsets = if (inOpsetImport) {
            listOf("" to 17L, customDomain to 1L)
        } else {
            listOf("" to 17L)
        }
        val nodeDomain = if (inNodeDomain) customDomain else ""
        return writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson(
                    providerId = "imported:scene:custom_op_rejected",
                ).toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(opsetDomains = opsets, nodeDomain = nodeDomain),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
    }

    fun createCustomOpFunctionZipPackage(
        targetFile: File,
        customDomain: String = "com.evil.fn",
        includeCustomOpsetInFunction: Boolean = false,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(
                providerId = "imported:scene:custom_op_fn_rejected",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildCustomOpInFunctionOnnxBytes(
                customDomain = customDomain,
                includeCustomOpsetInFunction = includeCustomOpsetInFunction,
            ),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createCustomOpSubgraphZipPackage(
        targetFile: File,
        customDomain: String = "com.evil.sub",
        useGraphsList: Boolean = false,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(
                providerId = "imported:scene:custom_op_sub_rejected",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildCustomOpInSubgraphOnnxBytes(
                customDomain = customDomain,
                useGraphsList = useGraphsList,
            ),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createExternalDataZipPackage(
        targetFile: File,
        externalLocation: String = "../../../../etc/passwd",
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(
                providerId = "imported:scene:external_data_rejected",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildExternalDataOnnxBytes(externalLocation = externalLocation),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createTruncatedVarintZipPackage(
        targetFile: File,
        overlong: Boolean = false,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(
                providerId = "imported:scene:truncated_varint_rejected",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.onnx" to buildTruncatedVarintOnnxBytes(overlong = overlong),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createCustomOpTfliteZipPackage(
        targetFile: File,
        builtinOpCode: Int = 32,
        customCode: String? = "evil_custom_op",
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneTfliteManifestJson(
                providerId = "imported:scene:tflite_custom_op_rejected",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.tflite" to buildTfliteClassifierBytes(
                numClasses = 4,
                builtinOpCode = builtinOpCode,
                customCode = customCode,
            ),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createInvalidTfliteHeaderZipPackage(targetFile: File): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneTfliteManifestJson(
                providerId = "imported:scene:bad_tflite_header",
            ).toByteArray(StandardCharsets.UTF_8),
            "scene.tflite" to "NOT_TFLITE_PAYLOAD_1234567890".toByteArray(StandardCharsets.UTF_8),
            "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createContractMismatchZipPackage(
        targetFile: File,
        slotId: String,
        mismatchKind: ContractMismatchKind,
    ): File = when (mismatchKind) {
        ContractMismatchKind.UNSUPPORTED_SCHEMA_VERSION -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson(schemaVersion = 99).toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.SLOT_ARCH_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to semanticManifestJson(
                    architectureFamily = "scrfd_arcface_onnx",
                ).toByteArray(StandardCharsets.UTF_8),
                "visual.onnx" to buildSemanticVisualOnnxBytes(),
                "text.onnx" to buildSemanticTextOnnxBytes(),
                "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
                "merges.txt" to minimalClipMergesTxt().toByteArray(StandardCharsets.UTF_8),
                "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.INVALID_PROVIDER_PREFIX -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson(providerId = "builtin:spoofed").toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.MANIFEST_IN_SUBDIR -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "nested/manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "nested/scene.onnx" to buildSceneOnnxBytes(),
                "nested/labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.MANIFEST_FILES_PATH_TRAVERSAL -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson(
                    modelPath = "../secret.onnx",
                ).toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.MISSING_AUXILIARY_FILE -> when (slotId) {
            "semantic" -> writeZipEntries(
                targetFile,
                linkedMapOf(
                    "manifest.json" to semanticManifestJson().toByteArray(StandardCharsets.UTF_8),
                    "visual.onnx" to buildSemanticVisualOnnxBytes(),
                    "text.onnx" to buildSemanticTextOnnxBytes(),
                    "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
                    "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
                    // Missing merges.txt
                ),
            )
            "ocr" -> writeZipEntries(
                targetFile,
                linkedMapOf(
                    "manifest.json" to ocrManifestJson().toByteArray(StandardCharsets.UTF_8),
                    "det.onnx" to buildOcrDetectorOnnxBytes(),
                    "rec.onnx" to buildOcrRecognizerOnnxBytes(),
                    // Missing dict.txt
                ),
            )
            else -> writeZipEntries(
                targetFile,
                linkedMapOf(
                    "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                    "scene.onnx" to buildSceneOnnxBytes(),
                    // Missing labels.txt
                ),
            )
        }

        ContractMismatchKind.WRONG_LABELS_COUNT -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson(numClasses = 5).toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(numClasses = 5),
                "labels.txt" to minimalLabelsTxt(2).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.SCENE_BACKGROUND_OFF_BY_ONE -> writeZipEntries(
            targetFile,
            linkedMapOf(
                // When hasBackgroundClass=true, numClasses must equal labels or labels+1.
                // numClasses=4 with labels=2 (labels+1=3 != 4) is off-by-one.
                "manifest.json" to sceneTfliteManifestJson(
                    numClasses = 4,
                    hasBackgroundClass = true,
                ).toByteArray(StandardCharsets.UTF_8),
                "scene.tflite" to buildTfliteClassifierBytes(numClasses = 4),
                "labels.txt" to minimalLabelsTxt(2).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.WRONG_DICT_SIZE -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to ocrManifestJson(dictSize = 20).toByteArray(StandardCharsets.UTF_8),
                "det.onnx" to buildOcrDetectorOnnxBytes(),
                "rec.onnx" to buildOcrRecognizerOnnxBytes(vocabOutputDim = 12),
                "dict.txt" to minimalOcrDictionaryTxt(10).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.WRONG_TENSOR_DTYPE -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to semanticManifestJson().toByteArray(StandardCharsets.UTF_8),
                "visual.onnx" to buildSemanticVisualOnnxBytes(),
                "text.onnx" to buildSemanticTextOnnxBytes(inputElemType = OnnxElemType.FLOAT),
                "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
                "merges.txt" to minimalClipMergesTxt().toByteArray(StandardCharsets.UTF_8),
                "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.WRONG_TENSOR_DIM -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to semanticManifestJson(embeddingDim = 512).toByteArray(StandardCharsets.UTF_8),
                "visual.onnx" to buildSemanticVisualOnnxBytes(embeddingDim = 768),
                "text.onnx" to buildSemanticTextOnnxBytes(embeddingDim = 512),
                "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
                "merges.txt" to minimalClipMergesTxt().toByteArray(StandardCharsets.UTF_8),
                "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.SEMANTIC_IMAGE_SIZE_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to semanticManifestJson(imageSize = 224).toByteArray(StandardCharsets.UTF_8),
                "visual.onnx" to buildSemanticVisualOnnxBytes(imageSize = 336),
                "text.onnx" to buildSemanticTextOnnxBytes(),
                "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
                "merges.txt" to minimalClipMergesTxt().toByteArray(StandardCharsets.UTF_8),
                "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.WRONG_FACE_DETECTOR_OUTPUT_COUNT -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to faceManifestJson().toByteArray(StandardCharsets.UTF_8),
                "det_10g.onnx" to buildFaceDetectorOnnxBytes(outputSetsCount = 6),
                "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(),
            ),
        )

        ContractMismatchKind.FACE_RECOGNIZER_INPUT_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to faceManifestJson(recInputSize = 112).toByteArray(StandardCharsets.UTF_8),
                "det_10g.onnx" to buildFaceDetectorOnnxBytes(),
                "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(recInputSize = 96),
            ),
        )

        ContractMismatchKind.FACE_EMBEDDING_DIM_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to faceManifestJson(embeddingDim = 256).toByteArray(StandardCharsets.UTF_8),
                "det_10g.onnx" to buildFaceDetectorOnnxBytes(),
                "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(embeddingDim = 512),
            ),
        )

        ContractMismatchKind.FACE_NO_FIVE_POINT_LANDMARKS -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to faceManifestJson(supportsFivePointLandmarks = false).toByteArray(StandardCharsets.UTF_8),
                "det_10g.onnx" to buildFaceDetectorOnnxBytes(),
                "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(),
            ),
        )

        ContractMismatchKind.FACE_SCRFD_STRIDES_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to faceManifestJson(detInputSize = 640, scrfdStrides = listOf(16, 32, 64)).toByteArray(StandardCharsets.UTF_8),
                "det_10g.onnx" to buildFaceDetectorOnnxBytes(),
                "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(),
            ),
        )

        ContractMismatchKind.OCR_REC_HEIGHT_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to ocrManifestJson(recInputHeight = 48).toByteArray(StandardCharsets.UTF_8),
                "det.onnx" to buildOcrDetectorOnnxBytes(),
                "rec.onnx" to buildOcrRecognizerOnnxBytes(recInputHeight = 32, vocabOutputDim = 12),
                "dict.txt" to minimalOcrDictionaryTxt(10).toByteArray(StandardCharsets.UTF_8),
            ),
        )

        ContractMismatchKind.OCR_DET_OUTPUT_SHAPE_MISMATCH -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to ocrManifestJson().toByteArray(StandardCharsets.UTF_8),
                "det.onnx" to buildOcrDetectorOnnxBytes(outputChannels = 2),
                "rec.onnx" to buildOcrRecognizerOnnxBytes(vocabOutputDim = 12),
                "dict.txt" to minimalOcrDictionaryTxt(10).toByteArray(StandardCharsets.UTF_8),
            ),
        )
    }

    // =========================================================================
    // Low-Level Zip, Protobuf & FlatBuffer Helpers
    // =========================================================================

    fun writeZipEntries(targetFile: File, entries: Map<String, ByteArray>): File {
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(buildZipBytes(entries))
        return targetFile
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun patchCentralDirectoryUncompressedSize(
        zipBytes: ByteArray,
        targetEntryName: String,
        uncompressedSize: Int,
    ): ByteArray {
        val copy = zipBytes.copyOf()
        val buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        var eocdPos = -1
        for (i in copy.size - 22 downTo 0) {
            if (copy[i] == 0x50.toByte() &&
                copy[i + 1] == 0x4B.toByte() &&
                copy[i + 2] == 0x05.toByte() &&
                copy[i + 3] == 0x06.toByte()
            ) {
                eocdPos = i
                break
            }
        }
        require(eocdPos >= 0) { "EOCD signature not found in zip bytes" }
        val entryCount = buf.getShort(eocdPos + 10).toInt() and 0xFFFF
        var offset = buf.getInt(eocdPos + 16)
        var patched = false
        repeat(entryCount) {
            require(
                copy[offset] == 0x50.toByte() &&
                    copy[offset + 1] == 0x4B.toByte() &&
                    copy[offset + 2] == 0x01.toByte() &&
                    copy[offset + 3] == 0x02.toByte(),
            ) { "Invalid Central Directory Header at offset $offset" }
            val nameLen = buf.getShort(offset + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(offset + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(offset + 32).toInt() and 0xFFFF
            val name = String(copy, offset + 46, nameLen, StandardCharsets.UTF_8)
            if (name == targetEntryName) {
                buf.putInt(offset + 24, uncompressedSize)
                patched = true
            }
            offset += 46 + nameLen + extraLen + commentLen
        }
        require(patched) { "Entry '$targetEntryName' not found in Central Directory" }
        return copy
    }

    private fun patchCentralDirectoryUnixMode(
        zipBytes: ByteArray,
        targetEntryName: String,
        unixMode: Int,
    ): ByteArray {
        val copy = zipBytes.copyOf()
        val buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        // Locate End of Central Directory (PK\x05\x06) from the end
        var eocdPos = -1
        for (i in copy.size - 22 downTo 0) {
            if (copy[i] == 0x50.toByte() &&
                copy[i + 1] == 0x4B.toByte() &&
                copy[i + 2] == 0x05.toByte() &&
                copy[i + 3] == 0x06.toByte()
            ) {
                eocdPos = i
                break
            }
        }
        require(eocdPos >= 0) { "EOCD signature not found in zip bytes" }
        val entryCount = buf.getShort(eocdPos + 10).toInt() and 0xFFFF
        var offset = buf.getInt(eocdPos + 16)
        var patched = false
        repeat(entryCount) {
            require(
                copy[offset] == 0x50.toByte() &&
                    copy[offset + 1] == 0x4B.toByte() &&
                    copy[offset + 2] == 0x01.toByte() &&
                    copy[offset + 3] == 0x02.toByte(),
            ) { "Invalid Central Directory Header at offset $offset" }
            val nameLen = buf.getShort(offset + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(offset + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(offset + 32).toInt() and 0xFFFF
            val name = String(copy, offset + 46, nameLen, StandardCharsets.UTF_8)
            if (name == targetEntryName) {
                // version made by: Unix (0x03) + PKZIP 3.0 (0x1E)
                buf.putShort(offset + 4, 0x031E.toShort())
                // external file attributes: upper 16 bits = Unix mode
                buf.putInt(offset + 38, unixMode shl 16)
                patched = true
            }
            offset += 46 + nameLen + extraLen + commentLen
        }
        require(patched) { "Entry '$targetEntryName' not found in Central Directory" }
        return copy
    }

    private fun buildOpsetImportBytes(domain: String, version: Long): ByteArray = ByteArrayOutputStream().apply {
        if (domain.isNotEmpty()) {
            writeStringField(this, fieldNumber = 1, value = domain)
        }
        writeVarintField(this, fieldNumber = 2, value = version)
    }.toByteArray()

    private fun buildFunctionProtoBytes(fn: OnnxFunctionDef): ByteArray = ByteArrayOutputStream().apply {
        writeStringField(this, fieldNumber = 1, value = fn.name)
        fn.inputs.forEach { writeStringField(this, fieldNumber = 4, value = it) }
        fn.outputs.forEach { writeStringField(this, fieldNumber = 5, value = it) }
        fn.nodes.forEach { writeBytesField(this, fieldNumber = 7, value = buildNodeProtoBytes(it)) }
        for ((domain, version) in fn.opsetDomains) {
            writeBytesField(this, fieldNumber = 9, value = buildOpsetImportBytes(domain, version))
        }
        if (fn.domain.isNotEmpty()) {
            writeStringField(this, fieldNumber = 10, value = fn.domain)
        }
    }.toByteArray()

    private fun buildNodeProtoBytes(node: OnnxNodeDef): ByteArray = ByteArrayOutputStream().apply {
        node.inputs.forEach { writeStringField(this, 1, it) }
        node.outputs.forEach { writeStringField(this, 2, it) }
        if (node.name.isNotEmpty()) writeStringField(this, 3, node.name)
        writeStringField(this, 4, node.opType)
        node.attributes.forEach { writeBytesField(this, 5, buildAttributeProtoBytes(it)) }
        if (node.domain.isNotEmpty()) writeStringField(this, 7, node.domain)
    }.toByteArray()

    private fun buildAttributeProtoBytes(attr: OnnxAttributeDef): ByteArray = ByteArrayOutputStream().apply {
        writeStringField(this, fieldNumber = 1, value = attr.name)
        if (attr.graph != null) {
            writeBytesField(
                this,
                fieldNumber = 6,
                value = buildGraphProtoBytes(
                    graphName = attr.graph.name,
                    nodes = attr.graph.nodes,
                    inputs = attr.graph.inputs,
                    outputs = attr.graph.outputs,
                ),
            )
            // AttributeProto.AttributeType.GRAPH = 5
            writeVarintField(this, fieldNumber = 20, value = 5L)
        } else if (attr.graphs.isNotEmpty()) {
            attr.graphs.forEach { sub ->
                writeBytesField(
                    this,
                    fieldNumber = 11,
                    value = buildGraphProtoBytes(
                        graphName = sub.name,
                        nodes = sub.nodes,
                        inputs = sub.inputs,
                        outputs = sub.outputs,
                    ),
                )
            }
            // AttributeProto.AttributeType.GRAPHS = 10
            writeVarintField(this, fieldNumber = 20, value = 10L)
        }
    }.toByteArray()

    private fun buildExternalTensorProtoBytes(ext: OnnxExternalInitializerDef): ByteArray = ByteArrayOutputStream().apply {
        ext.dims.forEach { writeVarintField(this, fieldNumber = 1, value = it) }
        writeVarintField(this, fieldNumber = 2, value = ext.elemType.protoCode.toLong())
        writeStringField(this, fieldNumber = 8, value = ext.name)
        val entryBytes = ByteArrayOutputStream().apply {
            writeStringField(this, fieldNumber = 1, value = "location")
            writeStringField(this, fieldNumber = 2, value = ext.externalLocation)
        }.toByteArray()
        writeBytesField(this, fieldNumber = 13, value = entryBytes)
        // TensorProto.DataLocation.EXTERNAL = 1
        writeVarintField(this, fieldNumber = 14, value = 1L)
    }.toByteArray()

    private fun buildGraphProtoBytes(
        graphName: String,
        nodes: List<OnnxNodeDef>,
        inputs: List<OnnxTensorDef>,
        outputs: List<OnnxTensorDef>,
        initializers: List<OnnxExternalInitializerDef> = emptyList(),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        for (node in nodes) {
            writeBytesField(out, fieldNumber = 1, value = buildNodeProtoBytes(node))
        }
        writeStringField(out, fieldNumber = 2, value = graphName)
        for (init in initializers) {
            writeBytesField(out, fieldNumber = 5, value = buildExternalTensorProtoBytes(init))
        }
        for (tensor in inputs) {
            writeBytesField(out, fieldNumber = 11, value = buildValueInfoProtoBytes(tensor))
        }
        for (tensor in outputs) {
            writeBytesField(out, fieldNumber = 12, value = buildValueInfoProtoBytes(tensor))
        }
        return out.toByteArray()
    }

    private fun buildValueInfoProtoBytes(tensor: OnnxTensorDef): ByteArray {
        val shapeBytes = ByteArrayOutputStream().apply {
            for (dim in tensor.dims) {
                val dimBytes = ByteArrayOutputStream().apply {
                    when (dim) {
                        is OnnxDim.Fixed -> writeVarintField(this, fieldNumber = 1, value = dim.value)
                        is OnnxDim.Symbolic -> writeStringField(this, fieldNumber = 2, value = dim.name)
                    }
                }.toByteArray()
                writeBytesField(this, fieldNumber = 1, value = dimBytes)
            }
        }.toByteArray()

        val tensorTypeBytes = ByteArrayOutputStream().apply {
            writeVarintField(this, fieldNumber = 1, value = tensor.elemType.protoCode.toLong())
            writeBytesField(this, fieldNumber = 2, value = shapeBytes)
        }.toByteArray()

        val typeProtoBytes = ByteArrayOutputStream().apply {
            writeBytesField(this, fieldNumber = 1, value = tensorTypeBytes)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            writeStringField(this, fieldNumber = 1, value = tensor.name)
            writeBytesField(this, fieldNumber = 2, value = typeProtoBytes)
        }.toByteArray()
    }

    private fun writeVarintField(out: ByteArrayOutputStream, fieldNumber: Int, value: Long) {
        writeRawVarint(out, ((fieldNumber.toLong() shl 3) or 0L))
        writeRawVarint(out, value)
    }

    private fun writeStringField(out: ByteArrayOutputStream, fieldNumber: Int, value: String) {
        writeBytesField(out, fieldNumber, value.toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeBytesField(out: ByteArrayOutputStream, fieldNumber: Int, value: ByteArray) {
        writeRawVarint(out, ((fieldNumber.toLong() shl 3) or 2L))
        writeRawVarint(out, value.size.toLong())
        out.write(value)
    }

    private fun writeRawVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }

    private class MiniFlatBufferBuilder(initialCap: Int = 1024) {
        private var buf = ByteArray(initialCap)
        private var space = initialCap

        private fun ensure(extra: Int) {
            if (space >= extra) return
            val used = buf.size - space
            var newCap = buf.size * 2
            while (newCap - used < extra) newCap *= 2
            val next = ByteArray(newCap)
            buf.copyInto(next, destinationOffset = newCap - used, startIndex = space, endIndex = buf.size)
            space = newCap - used
            buf = next
        }

        fun offset(): Int = buf.size - space

        private fun prep(align: Int, additional: Int) {
            val alignSize = ((offset() + additional).inv() + 1) and (align - 1)
            ensure(alignSize + additional)
            space -= alignSize
            for (i in 0 until alignSize) buf[space + i] = 0
        }

        private fun putByte(v: Byte) {
            ensure(1)
            buf[--space] = v
        }

        private fun putShortLE(v: Int) {
            ensure(2)
            space -= 2
            buf[space] = v.toByte()
            buf[space + 1] = (v ushr 8).toByte()
        }

        private fun putIntLE(v: Int) {
            ensure(4)
            space -= 4
            buf[space] = v.toByte()
            buf[space + 1] = (v ushr 8).toByte()
            buf[space + 2] = (v ushr 16).toByte()
            buf[space + 3] = (v ushr 24).toByte()
        }

        private fun putBytes(src: ByteArray) {
            ensure(src.size)
            space -= src.size
            src.copyInto(buf, space)
        }

        fun createString(s: String): Int {
            val raw = s.toByteArray(StandardCharsets.UTF_8)
            prep(4, 4 + raw.size + 1)
            putByte(0)
            putBytes(raw)
            putIntLE(raw.size)
            return offset()
        }

        fun createInt32Vector(vals: List<Int>): Int {
            prep(4, 4 + 4 * vals.size)
            for (i in vals.indices.reversed()) putIntLE(vals[i])
            putIntLE(vals.size)
            return offset()
        }

        fun createOffsetVector(offsets: List<Int>): Int {
            prep(4, 4 + 4 * offsets.size)
            for (i in offsets.indices.reversed()) putIntLE(offset() - offsets[i] + 4)
            putIntLE(offsets.size)
            return offset()
        }

        fun createTable(numFields: Int, fields: List<Triple<Int, Char, Int>>): Int {
            prep(4, 0)
            val tableEnd = offset()
            val slots = IntArray(numFields)
            for ((idx, kind, value) in fields.sortedByDescending { it.first }) {
                when (kind) {
                    'B' -> putByte(value.toByte())
                    'I' -> {
                        prep(4, 0)
                        putIntLE(value)
                    }
                    'O' -> {
                        prep(4, 0)
                        putIntLE(offset() - value + 4)
                    }
                }
                slots[idx] = offset()
            }
            prep(4, 4)
            val tableStart = offset() + 4
            val tableSize = tableStart - tableEnd
            putIntLE(0)
            val vtableSize = 4 + 2 * numFields
            prep(2, vtableSize)
            for (idx in (numFields - 1) downTo 0) {
                putShortLE(if (slots[idx] != 0) tableStart - slots[idx] else 0)
            }
            putShortLE(tableSize)
            putShortLE(vtableSize)
            val vtableStart = offset()
            val soffset = vtableStart - tableStart
            val pos = buf.size - tableStart
            buf[pos] = soffset.toByte()
            buf[pos + 1] = (soffset ushr 8).toByte()
            buf[pos + 2] = (soffset ushr 16).toByte()
            buf[pos + 3] = (soffset ushr 24).toByte()
            return tableStart
        }

        fun finishTfl3(rootTable: Int): ByteArray {
            prep(4, 8)
            putBytes("TFL3".toByteArray(StandardCharsets.US_ASCII))
            putIntLE(offset() - rootTable + 4)
            return buf.copyOfRange(space, buf.size)
        }
    }
}
