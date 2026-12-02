package com.renyxin.localalbum.core.plugin.modelimport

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
 * Self-contained pure-JVM unit test fixture factory for Milestone M2 tests.
 * Fully isolated from any cross-track test harness packages.
 */
object ModelImportUnitTestFixtures {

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

    data class OnnxNodeDef(
        val opType: String,
        val domain: String = "",
        val inputs: List<String> = emptyList(),
        val outputs: List<String> = emptyList(),
        val name: String = opType,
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
    }

    // =========================================================================
    // ONNX Protobuf Builders
    // =========================================================================

    fun buildMinimalOnnxProtoBytes(
        irVersion: Long = 9L,
        producerName: String = "LocalAlbumUnitFixture",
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
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarintField(out, fieldNumber = 1, value = irVersion)
        writeStringField(out, fieldNumber = 2, value = producerName)
        writeBytesField(
            out,
            fieldNumber = 7,
            value = buildGraphProtoBytes("test_graph", nodes, inputs, outputs),
        )
        for ((domain, version) in opsetDomains) {
            writeBytesField(out, fieldNumber = 8, value = buildOpsetImportBytes(domain, version))
        }
        return out.toByteArray()
    }

    fun buildBogusOnnxMagicBytes(): ByteArray =
        "ONNX\u0000\u0000\u0000\u0001not_a_real_protobuf_model".toByteArray(StandardCharsets.UTF_8)

    fun buildOnnxWithAttributeSparseTensorExternal(
        useRepeatedSparseTensors: Boolean = false,
        externalInIndices: Boolean = false,
    ): ByteArray {
        val extTensor = ByteArrayOutputStream().apply {
            writeStringField(this, 8, if (externalInIndices) "sparse_idx" else "sparse_vals")
            writeVarintField(this, 14, 1L) // EXTERNAL
        }.toByteArray()
        val normalTensor = ByteArrayOutputStream().apply {
            writeStringField(this, 8, "normal_vals")
        }.toByteArray()
        val sparseTensor = ByteArrayOutputStream().apply {
            if (externalInIndices) {
                writeBytesField(this, 1, normalTensor) // values = 1
                writeBytesField(this, 2, extTensor) // indices = 2
            } else {
                writeBytesField(this, 1, extTensor) // values = 1
            }
        }.toByteArray()
        val attr = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "sparse_attr")
            writeBytesField(this, if (useRepeatedSparseTensors) 23 else 22, sparseTensor)
            writeVarintField(this, 20, if (useRepeatedSparseTensors) 11L else 6L)
        }.toByteArray()
        val node = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "Constant")
            writeBytesField(this, 5, attr)
        }.toByteArray()
        val graph = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, node)
            writeStringField(this, 2, "main")
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeVarintField(this, 1, 9L)
            writeBytesField(this, 7, graph)
            writeBytesField(this, 8, buildOpsetImportBytes("", 17L))
        }.toByteArray()
    }

    fun buildOnnxWithFunctionDomain(functionDomain: String = "com.evil.fndomain"): ByteArray {
        val fnBytes = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "evil_fn")
            writeStringField(this, 10, functionDomain) // FunctionProto.domain = 10
        }.toByteArray()
        val base = buildSceneOnnxBytes()
        return ByteArrayOutputStream().apply {
            write(base)
            writeBytesField(this, 25, fnBytes)
        }.toByteArray()
    }

    fun buildOnnxWithTrainingInfoEvilDomain(
        customDomain: String = "com.evil.train",
        inAlgorithm: Boolean = true,
    ): ByteArray {
        val evilGraph = buildGraphProtoBytes(
            graphName = "train_graph",
            nodes = listOf(OnnxNodeDef("EvilTrainOp", domain = customDomain)),
            inputs = emptyList(),
            outputs = emptyList(),
        )
        val trainingInfo = ByteArrayOutputStream().apply {
            writeBytesField(this, if (inAlgorithm) 2 else 1, evilGraph)
        }.toByteArray()
        val base = buildSceneOnnxBytes()
        return ByteArrayOutputStream().apply {
            write(base)
            writeBytesField(this, 20, trainingInfo)
        }.toByteArray()
    }

    fun buildOnnxWithExternalDataField13Only(): ByteArray {
        val extEntry = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "location")
            writeStringField(this, 2, "../../../../etc/passwd")
        }.toByteArray()
        val tensorProto = ByteArrayOutputStream().apply {
            writeStringField(this, 8, "weight_ext13")
            writeBytesField(this, 13, extEntry)
        }.toByteArray()
        val graph = ByteArrayOutputStream().apply {
            writeBytesField(this, 5, tensorProto)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeVarintField(this, 1, 9L)
            writeBytesField(this, 7, graph)
        }.toByteArray()
    }

    fun buildOnnxWithLongMaxLenVarint(): ByteArray {
        val base = buildSceneOnnxBytes()
        return ByteArrayOutputStream().apply {
            write(base)
            // Unknown field 99, wireType 2 -> tag = (99 shl 3) or 2 = 794
            writeRawVarint(this, (99L shl 3) or 2L)
            writeRawVarint(this, Long.MAX_VALUE)
        }.toByteArray()
    }

    // =========================================================================
    // TFLite FlatBuffer Builders
    // =========================================================================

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

    fun buildTfliteClassifierBytes(
        inputHeight: Int = 224,
        inputWidth: Int = 224,
        numClasses: Int = 4,
        inputType: Int = 0,
        outputType: Int = 0,
        builtinOpCode: Int = 25,
        customCode: String? = null,
        deprecatedBuiltinOpCode: Int = builtinOpCode,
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
            if (deprecatedBuiltinOpCode in -128..127) add(Triple(0, 'B', deprecatedBuiltinOpCode))
            if (!customCode.isNullOrEmpty()) add(Triple(1, 'O', fb.createString(customCode)))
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

    fun buildTfliteWithManyOpsAndCustomAtEnd(
        totalOps: Int = 10_005,
        customAtIndex: Int = 10_001,
    ): ByteArray {
        val fb = MiniFlatBufferBuilder(initialCap = 256 * 1024)
        val inNameOff = fb.createString("input")
        val inShapeOff = fb.createInt32Vector(listOf(1, 224, 224, 3))
        val inTensor = fb.createTable(4, listOf(Triple(0, 'O', inShapeOff), Triple(1, 'B', 0), Triple(3, 'O', inNameOff)))
        val outNameOff = fb.createString("output")
        val outShapeOff = fb.createInt32Vector(listOf(1, 4))
        val outTensor = fb.createTable(4, listOf(Triple(0, 'O', outShapeOff), Triple(1, 'B', 0), Triple(3, 'O', outNameOff)))
        val tensorsVec = fb.createOffsetVector(listOf(inTensor, outTensor))
        val sg0 = fb.createTable(
            3,
            listOf(
                Triple(0, 'O', tensorsVec),
                Triple(1, 'O', fb.createInt32Vector(listOf(0))),
                Triple(2, 'O', fb.createInt32Vector(listOf(1))),
            ),
        )
        val subgraphsVec = fb.createOffsetVector(listOf(sg0))
        val normalOp = fb.createTable(4, listOf(Triple(0, 'B', 25), Triple(3, 'I', 25)))
        val customOp = fb.createTable(
            4,
            listOf(Triple(0, 'B', 32), Triple(1, 'O', fb.createString("EvilOp")), Triple(3, 'I', 32)),
        )
        val opList = List(totalOps) { idx -> if (idx == customAtIndex) customOp else normalOp }
        val opCodesVec = fb.createOffsetVector(opList)
        val model = fb.createTable(3, listOf(Triple(0, 'I', 3), Triple(1, 'O', opCodesVec), Triple(2, 'O', subgraphsVec)))
        return fb.finishTfl3(model)
    }

    fun buildTruncatedTfliteVtableBytes(): ByteArray {
        val bytes = ByteArray(108)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 100) // root table at 100
        bytes[4] = 'T'.code.toByte(); bytes[5] = 'F'.code.toByte(); bytes[6] = 'L'.code.toByte(); bytes[7] = '3'.code.toByte()
        // vtable at 96: vtableRel = 100 - 96 = 4
        bb.putInt(100, 4)
        bb.putShort(96, 64) // vtableSize = 64 extends past 108!
        bb.putShort(98, 8)
        return bytes
    }

    fun buildTruncatedTfliteInt32EofBytes(): ByteArray {
        val bytes = ByteArray(120)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, 32)
        bytes[4] = 'T'.code.toByte(); bytes[5] = 'F'.code.toByte(); bytes[6] = 'L'.code.toByte(); bytes[7] = '3'.code.toByte()
        // vtable at 16 (size 10, tableSize 88 -> 32 + 88 = 120)
        bb.putShort(16, 10)
        bb.putShort(18, 88)
        bb.putShort(20, 0)
        bb.putShort(22, 87) // field 1 points at 32 + 87 = 119 -> only 1 byte before EOF 120!
        bb.putShort(24, 0)
        bb.putInt(32, 16) // 32 - 16 = 16
        return bytes
    }

    // =========================================================================
    // Slot-Specific ONNX Builders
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
                OnnxNodeDef("Identity", domain = nodeDomain, inputs = listOf("input.1"), outputs = listOf(outTensor.name), name = "id_$idx")
            },
            inputs = listOf(
                OnnxTensorDef(
                    name = "input.1",
                    elemType = OnnxElemType.FLOAT,
                    dims = listOf(OnnxDim.Fixed(1), OnnxDim.Fixed(3), OnnxDim.Fixed(detInputSize.toLong()), OnnxDim.Fixed(detInputSize.toLong())),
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
                dims = listOf(OnnxDim.Symbolic("batch"), OnnxDim.Fixed(3), OnnxDim.Fixed(recInputSize.toLong()), OnnxDim.Fixed(recInputSize.toLong())),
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
            OnnxTensorDef("x", OnnxElemType.FLOAT, listOf(OnnxDim.Symbolic("B"), OnnxDim.Fixed(3), OnnxDim.Symbolic("H"), OnnxDim.Symbolic("W"))),
        ),
        outputs = listOf(
            OnnxTensorDef("prob_map", OnnxElemType.FLOAT, listOf(OnnxDim.Symbolic("B"), OnnxDim.Fixed(outputChannels.toLong()), OnnxDim.Symbolic("H"), OnnxDim.Symbolic("W"))),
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
            OnnxTensorDef("x", OnnxElemType.FLOAT, listOf(OnnxDim.Symbolic("B"), OnnxDim.Fixed(3), OnnxDim.Fixed(recInputHeight.toLong()), OnnxDim.Symbolic("W"))),
        ),
        outputs = listOf(
            OnnxTensorDef("ctc_logits", OnnxElemType.FLOAT, listOf(OnnxDim.Symbolic("B"), OnnxDim.Symbolic("T"), OnnxDim.Fixed(vocabOutputDim.toLong()))),
        ),
    )

    // =========================================================================
    // Manifest v1 JSON Builders & Auxiliary Files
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
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "semantic")
        put("architectureFamily", architectureFamily)
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put("files", JSONObject().apply {
            put("visualModel", "visual.onnx")
            put("textModel", "text.onnx")
            put("vocab", "vocab.json")
            put("merges", "merges.txt")
            put("tokenizerConfig", "tokenizer_config.json")
        })
        put("contract", JSONObject().apply {
            put("imageSize", imageSize)
            put("contextLength", contextLength)
            put("embeddingDim", embeddingDim)
            put("mean", JSONArray(listOf(0.48145466, 0.4578275, 0.40821073)))
            put("std", JSONArray(listOf(0.26862954, 0.26130258, 0.27577711)))
            put("sotTokenId", 49406)
            put("eotTokenId", 49407)
            put("l2Normalize", true)
        })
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
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "scene")
        put("architectureFamily", "image_classifier_onnx")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "onnx")
        put("files", JSONObject().apply {
            put("model", "scene.onnx")
            put("labels", "labels.txt")
        })
        put("contract", JSONObject().apply {
            put("inputWidth", inputWidth)
            put("inputHeight", inputHeight)
            put("numClasses", numClasses)
            put("normalizeMean", JSONArray(listOf(0.485, 0.456, 0.406)))
            put("normalizeStd", JSONArray(listOf(0.229, 0.224, 0.225)))
            put("bgrToRgb", true)
            put("cropToSquare", true)
            put("hasBackgroundClass", hasBackgroundClass)
        })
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
    ): String = JSONObject().apply {
        put("schemaVersion", schemaVersion)
        put("slotId", "scene")
        put("architectureFamily", "image_classifier_tflite")
        put("providerId", providerId)
        put("modelId", modelId)
        put("displayName", displayName)
        put("modelVersion", 1)
        put("runtime", "tflite")
        put("files", JSONObject().apply {
            put("model", "scene.tflite")
            put("labels", "labels.txt")
        })
        put("contract", JSONObject().apply {
            put("inputWidth", inputWidth)
            put("inputHeight", inputHeight)
            put("numClasses", numClasses)
            put("normalizeMean", JSONArray(listOf(0.5, 0.5, 0.5)))
            put("normalizeStd", JSONArray(listOf(0.5, 0.5, 0.5)))
            put("bgrToRgb", true)
            put("cropToSquare", true)
            put("hasBackgroundClass", hasBackgroundClass)
        })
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
        put("files", JSONObject().apply {
            put("detectorModel", "det_10g.onnx")
            put("recognizerModel", "w600k_r50.onnx")
        })
        put("contract", JSONObject().apply {
            put("detInputSize", detInputSize)
            put("recInputSize", recInputSize)
            put("embeddingDim", embeddingDim)
            put("supportsFivePointLandmarks", supportsFivePointLandmarks)
            put("scrfdStrides", JSONArray(scrfdStrides))
            put("scrfdNumAnchors", 2)
        })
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
        put("files", JSONObject().apply {
            put("detectorModel", "det.onnx")
            put("recognizerModel", "rec.onnx")
            put("dictionary", "dict.txt")
        })
        put("contract", JSONObject().apply {
            put("detMaxSide", detMaxSide)
            put("detMean", JSONArray(listOf(0.485, 0.456, 0.406)))
            put("detStd", JSONArray(listOf(0.229, 0.224, 0.225)))
            put("recInputHeight", recInputHeight)
            put("recMaxWidth", recMaxWidth)
            put("blankIndex", 0)
            put("dictSize", dictSize)
        })
    }.toString(2)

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

    fun minimalClipMergesTxt(): String = listOf("#version: 0.2", "c a", "ca t</w>", "p h").joinToString("\n")

    fun minimalClipTokenizerConfigJson(contextLength: Int = 77): String = JSONObject().apply {
        put("model_max_length", contextLength)
        put("do_lower_case", true)
        put("tokenizer_class", "CLIPTokenizer")
    }.toString()

    fun minimalLabelsTxt(count: Int = 3): String = (1..count).joinToString("\n") { idx -> "scene_label_$idx" }

    fun minimalOcrDictionaryTxt(count: Int = 10): String =
        listOf("　", "0", "1", "2", "3", "4", "A", "B", "中", "文")
            .take(count)
            .let { base -> if (base.size >= count) base else base + (base.size until count).map { "c$it" } }
            .joinToString("\n")

    // =========================================================================
    // Valid & Adversarial .zip Package Builders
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
            "manifest.json" to semanticManifestJson(providerId = providerId, displayName = displayName, imageSize = imageSize, embeddingDim = embeddingDim).toByteArray(StandardCharsets.UTF_8),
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
            "manifest.json" to sceneOnnxManifestJson(providerId = providerId, displayName = displayName, numClasses = numClasses).toByteArray(StandardCharsets.UTF_8),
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
        inputType: Int = 0,
        labelsCount: Int = if (hasBackgroundClass) numClasses - 1 else numClasses,
    ): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneTfliteManifestJson(providerId = providerId, displayName = displayName, numClasses = numClasses, hasBackgroundClass = hasBackgroundClass).toByteArray(StandardCharsets.UTF_8),
            "scene.tflite" to buildTfliteClassifierBytes(numClasses = numClasses, inputType = inputType),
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
            "manifest.json" to faceManifestJson(providerId = providerId, displayName = displayName, embeddingDim = embeddingDim).toByteArray(StandardCharsets.UTF_8),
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
            "manifest.json" to ocrManifestJson(providerId = providerId, displayName = displayName, dictSize = dictSize).toByteArray(StandardCharsets.UTF_8),
            "det.onnx" to buildOcrDetectorOnnxBytes(),
            "rec.onnx" to buildOcrRecognizerOnnxBytes(vocabOutputDim = dictSize + 2),
            "dict.txt" to minimalOcrDictionaryTxt(dictSize).toByteArray(StandardCharsets.UTF_8),
        ),
    )

    fun createZipSlipPackage(targetFile: File, traversalEntry: String = "../../evil.onnx"): File =
        writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
                traversalEntry to buildSceneOnnxBytes(),
            ),
        )

    fun createSymlinkZipPackage(targetFile: File, symlinkEntryName: String = "scene.onnx"): File {
        val rawZip = buildZipBytes(
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                symlinkEntryName to "/etc/passwd".toByteArray(StandardCharsets.UTF_8),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val patched = patchCentralDirectoryUnixMode(rawZip, symlinkEntryName, 0xA1FF)
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(patched)
        return targetFile
    }

    fun createZipBombPackage(targetFile: File, uncompressedBytes: Int = 64 * 1024 * 1024): File {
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

    fun createSpoofedCompressedSizeZipBombPackage(
        targetFile: File,
        uncompressedBytes: Int = 12 * 1024 * 1024,
        spoofedCompressedSize: Int = 2_000_000,
    ): File {
        val rawZip = ByteArrayOutputStream().use { baos ->
            ZipOutputStream(baos).use { zos ->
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
            baos.toByteArray()
        }
        val patched = patchCentralDirectoryFieldInt(rawZip, "scene.onnx", fieldOffset = 20, value = spoofedCompressedSize)
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(patched)
        return targetFile
    }

    fun createSplitEntryZipBombPackage(
        targetFile: File,
        partCount: Int = 16,
        partUncompressedBytes: Int = 800 * 1024,
    ): File {
        targetFile.parentFile?.mkdirs()
        ZipOutputStream(targetFile.outputStream().buffered()).use { zos ->
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            val zeros = ByteArray(partUncompressedBytes)
            for (i in 0 until partCount) {
                zos.putNextEntry(ZipEntry("part_$i.bin"))
                zos.write(zeros)
                zos.closeEntry()
            }
        }
        return targetFile
    }

    fun createZip64SentinelSymlinkPackage(targetFile: File): File {
        val rawZip = buildZipBytes(
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to "/etc/passwd".toByteArray(StandardCharsets.UTF_8),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val withSymlink = patchCentralDirectoryUnixMode(rawZip, "scene.onnx", 0xA1FF)
        val eocdPos = findEocdOffset(withSymlink)
        val buf = ByteBuffer.wrap(withSymlink).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(eocdPos + 10, 0xFFFF.toShort())
        buf.putInt(eocdPos + 12, -1)
        buf.putInt(eocdPos + 16, -1)
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(withSymlink)
        return targetFile
    }

    fun createCommentPaddedSymlinkPackage(targetFile: File): File {
        val rawZip = buildZipBytes(
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to "/etc/passwd".toByteArray(StandardCharsets.UTF_8),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val withSymlink = patchCentralDirectoryUnixMode(rawZip, "scene.onnx", 0xA1FF)
        val eocdPos = findEocdOffset(withSymlink)
        // Append a ZIP comment containing a fake EOCD signature + 0xFFFF sentinels + "TRAIL"
        val fakeEocd = ByteArray(22).apply {
            val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, 0x06054B50)
            bb.putShort(10, 0xFFFF.toShort())
            bb.putInt(12, -1)
            bb.putInt(16, -1)
        }
        val comment = fakeEocd + "TRAIL".toByteArray(StandardCharsets.US_ASCII)
        val result = ByteArray(withSymlink.size + comment.size)
        System.arraycopy(withSymlink, 0, result, 0, withSymlink.size)
        System.arraycopy(comment, 0, result, withSymlink.size, comment.size)
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putShort(eocdPos + 20, comment.size.toShort())
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(result)
        return targetFile
    }

    fun createTruncatedEocdEntriesSymlinkPackage(targetFile: File): File {
        val rawZip = buildZipBytes(
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val withSymlink = patchCentralDirectoryUnixMode(rawZip, "labels.txt", 0xA1FF)
        val eocdPos = findEocdOffset(withSymlink)
        val buf = ByteBuffer.wrap(withSymlink).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(eocdPos + 8, 1.toShort())
        buf.putShort(eocdPos + 10, 1.toShort())
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(withSymlink)
        return targetFile
    }

    fun createSplitCentralDirectorySymlinkPackage(targetFile: File): File {
        val rawZip = buildZipBytes(
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
        val eocdPos = findEocdOffset(rawZip)
        val rawBuf = ByteBuffer.wrap(rawZip).order(ByteOrder.LITTLE_ENDIAN)
        val origCdOffset = rawBuf.getInt(eocdPos + 16)
        val origCdSize = rawBuf.getInt(eocdPos + 12)
        val locs = rawZip.copyOfRange(0, origCdOffset)

        val cleanCd = rawZip.copyOfRange(origCdOffset, eocdPos)
        val cleanCdBuf = ByteBuffer.wrap(cleanCd).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos < cleanCd.size) {
            val nameLen = cleanCdBuf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = cleanCdBuf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = cleanCdBuf.getShort(pos + 32).toInt() and 0xFFFF
            val origLocOff = cleanCdBuf.getInt(pos + 42)
            cleanCdBuf.putInt(pos + 42, origLocOff + origCdSize)
            pos += 46 + nameLen + extraLen + commentLen
        }

        val evilZip = patchCentralDirectoryUnixMode(rawZip, "labels.txt", 0xA1FF)
        val evilCd = evilZip.copyOfRange(origCdOffset, eocdPos)

        val pad = ByteArray(origCdSize)
        val eocd = rawZip.copyOfRange(eocdPos, rawZip.size)
        val eocdBuf = ByteBuffer.wrap(eocd).order(ByteOrder.LITTLE_ENDIAN)
        eocdBuf.putInt(12, origCdSize)
        eocdBuf.putInt(16, origCdSize + locs.size)

        val combined = ByteArrayOutputStream().apply {
            write(pad)
            write(locs)
            write(cleanCd)
            write(evilCd)
            write(eocd)
        }.toByteArray()
        targetFile.parentFile?.mkdirs()
        targetFile.writeBytes(combined)
        return targetFile
    }

    fun createTooManyEntriesZipPackage(targetFile: File, entryCount: Int = 512): File {
        val entries = LinkedHashMap<String, ByteArray>(entryCount + 3)
        entries["manifest.json"] = sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8)
        entries["scene.onnx"] = buildSceneOnnxBytes()
        entries["labels.txt"] = minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8)
        for (i in 0 until entryCount) entries["extra/file_$i.txt"] = byteArrayOf(0x41)
        return writeZipEntries(targetFile, entries)
    }

    fun createBogusOnnxMagicZipPackage(targetFile: File): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneOnnxManifestJson(providerId = "imported:scene:bogus_onnx_magic").toByteArray(StandardCharsets.UTF_8),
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
        val opsets = if (inOpsetImport) listOf("" to 17L, customDomain to 1L) else listOf("" to 17L)
        val nodeDomain = if (inNodeDomain) customDomain else ""
        return writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to sceneOnnxManifestJson(providerId = "imported:scene:custom_op_rejected").toByteArray(StandardCharsets.UTF_8),
                "scene.onnx" to buildSceneOnnxBytes(opsetDomains = opsets, nodeDomain = nodeDomain),
                "labels.txt" to minimalLabelsTxt(3).toByteArray(StandardCharsets.UTF_8),
            ),
        )
    }

    fun createInvalidTfliteHeaderZipPackage(targetFile: File): File = writeZipEntries(
        targetFile,
        linkedMapOf(
            "manifest.json" to sceneTfliteManifestJson(providerId = "imported:scene:bad_tflite_header").toByteArray(StandardCharsets.UTF_8),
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
                "manifest.json" to semanticManifestJson(architectureFamily = "scrfd_arcface_onnx").toByteArray(StandardCharsets.UTF_8),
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
        ContractMismatchKind.MISSING_AUXILIARY_FILE -> when (slotId) {
            "semantic" -> writeZipEntries(
                targetFile,
                linkedMapOf(
                    "manifest.json" to semanticManifestJson().toByteArray(StandardCharsets.UTF_8),
                    "visual.onnx" to buildSemanticVisualOnnxBytes(),
                    "text.onnx" to buildSemanticTextOnnxBytes(),
                    "vocab.json" to minimalClipVocabJson().toByteArray(StandardCharsets.UTF_8),
                    "tokenizer_config.json" to minimalClipTokenizerConfigJson().toByteArray(StandardCharsets.UTF_8),
                ),
            )
            "ocr" -> writeZipEntries(
                targetFile,
                linkedMapOf(
                    "manifest.json" to ocrManifestJson().toByteArray(StandardCharsets.UTF_8),
                    "det.onnx" to buildOcrDetectorOnnxBytes(),
                    "rec.onnx" to buildOcrRecognizerOnnxBytes(),
                ),
            )
            else -> writeZipEntries(
                targetFile,
                linkedMapOf(
                    "manifest.json" to sceneOnnxManifestJson().toByteArray(StandardCharsets.UTF_8),
                    "scene.onnx" to buildSceneOnnxBytes(),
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
        ContractMismatchKind.WRONG_FACE_DETECTOR_OUTPUT_COUNT -> writeZipEntries(
            targetFile,
            linkedMapOf(
                "manifest.json" to faceManifestJson().toByteArray(StandardCharsets.UTF_8),
                "det_10g.onnx" to buildFaceDetectorOnnxBytes(outputSetsCount = 6),
                "w600k_r50.onnx" to buildFaceRecognizerOnnxBytes(),
            ),
        )
    }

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

    private fun findEocdOffset(zipBytes: ByteArray): Int {
        for (i in zipBytes.size - 22 downTo 0) {
            if (zipBytes[i] == 0x50.toByte() &&
                zipBytes[i + 1] == 0x4B.toByte() &&
                zipBytes[i + 2] == 0x05.toByte() &&
                zipBytes[i + 3] == 0x06.toByte()
            ) {
                return i
            }
        }
        error("EOCD signature not found")
    }

    private fun patchCentralDirectoryFieldInt(
        zipBytes: ByteArray,
        targetEntryName: String,
        fieldOffset: Int,
        value: Int,
    ): ByteArray {
        val copy = zipBytes.copyOf()
        val buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        val eocdPos = findEocdOffset(copy)
        val entryCount = buf.getShort(eocdPos + 10).toInt() and 0xFFFF
        var offset = buf.getInt(eocdPos + 16)
        repeat(entryCount) {
            val nameLen = buf.getShort(offset + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(offset + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(offset + 32).toInt() and 0xFFFF
            val name = String(copy, offset + 46, nameLen, StandardCharsets.UTF_8)
            if (name == targetEntryName) {
                buf.putInt(offset + fieldOffset, value)
            }
            offset += 46 + nameLen + extraLen + commentLen
        }
        return copy
    }

    private fun patchCentralDirectoryUnixMode(
        zipBytes: ByteArray,
        targetEntryName: String,
        unixMode: Int,
    ): ByteArray {
        val copy = zipBytes.copyOf()
        val buf = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        val eocdPos = findEocdOffset(copy)
        val entryCount = buf.getShort(eocdPos + 10).toInt() and 0xFFFF
        var offset = buf.getInt(eocdPos + 16)
        repeat(entryCount) {
            val nameLen = buf.getShort(offset + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(offset + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(offset + 32).toInt() and 0xFFFF
            val name = String(copy, offset + 46, nameLen, StandardCharsets.UTF_8)
            if (name == targetEntryName) {
                buf.putShort(offset + 4, 0x031E.toShort())
                buf.putInt(offset + 38, unixMode shl 16)
            }
            offset += 46 + nameLen + extraLen + commentLen
        }
        return copy
    }

    private fun buildOpsetImportBytes(domain: String, version: Long): ByteArray = ByteArrayOutputStream().apply {
        if (domain.isNotEmpty()) writeStringField(this, 1, domain)
        writeVarintField(this, 2, version)
    }.toByteArray()

    private fun buildNodeProtoBytes(node: OnnxNodeDef): ByteArray = ByteArrayOutputStream().apply {
        node.inputs.forEach { writeStringField(this, 1, it) }
        node.outputs.forEach { writeStringField(this, 2, it) }
        if (node.name.isNotEmpty()) writeStringField(this, 3, node.name)
        writeStringField(this, 4, node.opType)
        if (node.domain.isNotEmpty()) writeStringField(this, 7, node.domain)
    }.toByteArray()

    private fun buildGraphProtoBytes(
        graphName: String,
        nodes: List<OnnxNodeDef>,
        inputs: List<OnnxTensorDef>,
        outputs: List<OnnxTensorDef>,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        for (node in nodes) writeBytesField(out, 1, buildNodeProtoBytes(node))
        writeStringField(out, 2, graphName)
        for (tensor in inputs) writeBytesField(out, 11, buildValueInfoProtoBytes(tensor))
        for (tensor in outputs) writeBytesField(out, 12, buildValueInfoProtoBytes(tensor))
        return out.toByteArray()
    }

    private fun buildValueInfoProtoBytes(tensor: OnnxTensorDef): ByteArray {
        val shapeBytes = ByteArrayOutputStream().apply {
            for (dim in tensor.dims) {
                val dimBytes = ByteArrayOutputStream().apply {
                    when (dim) {
                        is OnnxDim.Fixed -> writeVarintField(this, 1, dim.value)
                        is OnnxDim.Symbolic -> writeStringField(this, 2, dim.name)
                    }
                }.toByteArray()
                writeBytesField(this, 1, dimBytes)
            }
        }.toByteArray()
        val tensorTypeBytes = ByteArrayOutputStream().apply {
            writeVarintField(this, 1, tensor.elemType.protoCode.toLong())
            writeBytesField(this, 2, shapeBytes)
        }.toByteArray()
        val typeProtoBytes = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, tensorTypeBytes)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeStringField(this, 1, tensor.name)
            writeBytesField(this, 2, typeProtoBytes)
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
