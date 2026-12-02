package com.renyxin.localalbum.core.plugin.modelimport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class OnnxGraphInspectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `inspects valid ModelProto with diverse dtypes dynamic dims allowed domains and filters initializers`() {
        val bytes = buildComplexValidModelProto()
        val file = tempFolder.newFile("valid.onnx").apply { writeBytes(bytes) }

        val result = OnnxGraphInspector.inspect(file)

        assertEquals(9L, result.irVersion)
        assertEquals(3, result.opsetImports.size)
        // weight_init was in graph.input AND graph.initializer -> must be filtered out
        assertEquals(3, result.inputs.size)
        assertEquals("img", result.inputs[0].name)
        assertEquals(OnnxGraphInspector.OnnxElemType.FLOAT, result.inputs[0].elemType)
        assertTrue(result.inputs[0].dims[0].isDynamic)
        assertEquals(-1, result.inputs[0].dims[0].toIntDim())
        assertEquals(224, result.inputs[0].dims[2].toIntDim())

        assertEquals("tokens", result.inputs[1].name)
        assertEquals(OnnxGraphInspector.OnnxElemType.INT64, result.inputs[1].elemType)

        assertEquals("mask_i32", result.inputs[2].name)
        assertEquals(OnnxGraphInspector.OnnxElemType.INT32, result.inputs[2].elemType)

        assertEquals(2, result.outputs.size)
        assertEquals("raw_u8", result.outputs[0].name)
        assertEquals(OnnxGraphInspector.OnnxElemType.UINT8, result.outputs[0].elemType)
        assertEquals("emb", result.outputs[1].name)
        assertEquals(OnnxGraphInspector.OnnxElemType.FLOAT, result.outputs[1].elemType)
    }

    @Test
    fun `rejects bogus ONNX ASCII header`() {
        val bogus = ModelImportUnitTestFixtures.buildBogusOnnxMagicBytes()
        try {
            OnnxGraphInspector.inspect(bogus)
            fail("Expected ModelImportException for bogus ONNX header")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun `rejects truncated or corrupt protobuf`() {
        val valid = ModelImportUnitTestFixtures.buildSceneOnnxBytes()
        val truncated = valid.copyOf(valid.size / 2)
        try {
            OnnxGraphInspector.inspect(truncated)
            fail("Expected ModelImportException for truncated protobuf")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun `rejects unsupported ir_version above 10`() {
        val bytes = ModelImportUnitTestFixtures.buildMinimalOnnxProtoBytes(irVersion = 11L)
        try {
            OnnxGraphInspector.inspect(bytes)
            fail("Expected ModelImportException for ir_version=11")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("ir_version"))
        }
    }

    @Test
    fun `rejects custom domain in opset_import`() {
        val bytes = ModelImportUnitTestFixtures.buildMinimalOnnxProtoBytes(
            opsetDomains = listOf("" to 17L, "com.microsoft" to 1L),
        )
        try {
            OnnxGraphInspector.inspect(bytes)
            fail("Expected ModelImportException for custom opset_import domain")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("com.microsoft"))
        }
    }

    @Test
    fun `rejects custom domain in top-level NodeProto`() {
        val bytes = ModelImportUnitTestFixtures.buildMinimalOnnxProtoBytes(
            opsetDomains = listOf("" to 17L),
            nodes = listOf(ModelImportUnitTestFixtures.OnnxNodeDef("EvilOp", domain = "com.evil.custom")),
        )
        try {
            OnnxGraphInspector.inspect(bytes)
            fail("Expected ModelImportException for custom node domain")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("com.evil.custom"))
        }
    }

    @Test
    fun `rejects custom domain hidden inside nested If subgraph AttributeProto g and graphs`() {
        // Build nested GraphProto containing a node with custom domain "com.evil.nested"
        val evilNodeBytes = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "CustomKernel")
            writeStringField(this, 7, "com.evil.nested")
        }.toByteArray()
        val subGraphBytes = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, evilNodeBytes)
            writeStringField(this, 2, "then_branch")
        }.toByteArray()

        // Test AttributeProto.g (field 6)
        val attrWithG = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "then_branch")
            writeBytesField(this, 6, subGraphBytes)
            writeVarintField(this, 20, 5L) // GRAPH
        }.toByteArray()
        val ifNodeWithG = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "If")
            writeBytesField(this, 5, attrWithG)
        }.toByteArray()
        val modelWithG = buildRawModel(ifNodeWithG)
        try {
            OnnxGraphInspector.inspect(modelWithG)
            fail("Expected ModelImportException for nested subgraph AttributeProto.g")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("com.evil.nested"))
        }

        // Test AttributeProto.graphs (field 11)
        val attrWithGraphs = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "branches")
            writeBytesField(this, 11, subGraphBytes)
            writeVarintField(this, 20, 10L) // GRAPHS
        }.toByteArray()
        val ifNodeWithGraphs = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "If")
            writeBytesField(this, 5, attrWithGraphs)
        }.toByteArray()
        val modelWithGraphs = buildRawModel(ifNodeWithGraphs)
        try {
            OnnxGraphInspector.inspect(modelWithGraphs)
            fail("Expected ModelImportException for nested subgraph AttributeProto.graphs")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("com.evil.nested"))
        }
    }

    @Test
    fun `rejects external tensor data_location`() {
        val tensorProto = ByteArrayOutputStream().apply {
            writeStringField(this, 8, "external_weight")
            writeVarintField(this, 14, 1L) // EXTERNAL = 1
        }.toByteArray()
        val graphBytes = ByteArrayOutputStream().apply {
            writeBytesField(this, 5, tensorProto)
        }.toByteArray()
        val model = ByteArrayOutputStream().apply {
            writeVarintField(this, 1, 9L)
            writeBytesField(this, 7, graphBytes)
        }.toByteArray()
        try {
            OnnxGraphInspector.inspect(model)
            fail("Expected ModelImportException for external data_location")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("EXTERNAL"))
        }
    }

    @Test
    fun `rejects custom domain inside ModelProto functions FunctionProto node 7 and opset_import 9`() {
        val evilNodeBytes = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "EvilFuncKernel")
            writeStringField(this, 7, "com.evil.func")
        }.toByteArray()
        val funcWithEvilNode = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "my_func")
            writeBytesField(this, 7, evilNodeBytes) // FunctionProto.node = 7
            writeStringField(this, 8, "doc") // FunctionProto.doc_string = 8
        }.toByteArray()
        val baseModel = ModelImportUnitTestFixtures.buildSceneOnnxBytes()
        val modelWithEvilFuncNode = ByteArrayOutputStream().apply {
            write(baseModel)
            writeBytesField(this, 25, funcWithEvilNode) // ModelProto.functions = 25
        }.toByteArray()

        try {
            OnnxGraphInspector.inspect(modelWithEvilFuncNode)
            fail("Expected ModelImportException for custom node inside FunctionProto.node(7)")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("com.evil.func"))
        }

        val evilOpset = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "org.evil.opset")
            writeVarintField(this, 2, 1L)
        }.toByteArray()
        val funcWithEvilOpset = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "my_func2")
            writeBytesField(this, 9, evilOpset) // FunctionProto.opset_import = 9
        }.toByteArray()
        val modelWithEvilFuncOpset = ByteArrayOutputStream().apply {
            write(baseModel)
            writeBytesField(this, 25, funcWithEvilOpset)
        }.toByteArray()

        try {
            OnnxGraphInspector.inspect(modelWithEvilFuncOpset)
            fail("Expected ModelImportException for custom opset_import inside FunctionProto.opset_import(9)")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("org.evil.opset"))
        }
    }

    @Test
    fun `rejects external tensor inside AttributeProto sparse_tensor sparse_tensors and indices`() {
        val cases = listOf(
            ModelImportUnitTestFixtures.buildOnnxWithAttributeSparseTensorExternal(useRepeatedSparseTensors = false, externalInIndices = false),
            ModelImportUnitTestFixtures.buildOnnxWithAttributeSparseTensorExternal(useRepeatedSparseTensors = true, externalInIndices = false),
            ModelImportUnitTestFixtures.buildOnnxWithAttributeSparseTensorExternal(useRepeatedSparseTensors = false, externalInIndices = true),
            ModelImportUnitTestFixtures.buildOnnxWithExternalDataField13Only(),
        )
        for (bytes in cases) {
            try {
                OnnxGraphInspector.inspect(bytes)
                fail("Expected ModelImportException for external sparse/tensor data")
            } catch (e: ModelImportException) {
                assertTrue(e.message!!.contains("EXTERNAL"))
            }
        }
    }

    @Test
    fun `rejects custom domain in FunctionProto domain and TrainingInfoProto graphs`() {
        val fnDomainModel = ModelImportUnitTestFixtures.buildOnnxWithFunctionDomain("com.evil.fndomain")
        try {
            OnnxGraphInspector.inspect(fnDomainModel)
            fail("Expected ModelImportException for FunctionProto.domain")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("com.evil.fndomain"))
        }

        for (inAlgorithm in listOf(false, true)) {
            val trainModel = ModelImportUnitTestFixtures.buildOnnxWithTrainingInfoEvilDomain("com.evil.train", inAlgorithm)
            try {
                OnnxGraphInspector.inspect(trainModel)
                fail("Expected ModelImportException for TrainingInfoProto")
            } catch (e: ModelImportException) {
                assertTrue(e.message!!.contains("com.evil.train"))
            }
        }
    }

    @Test
    fun `rejects unknown length-delimited field with Long MAX_VALUE varint cleanly`() {
        val crafted = ModelImportUnitTestFixtures.buildOnnxWithLongMaxLenVarint()
        try {
            OnnxGraphInspector.inspect(crafted)
            fail("Expected ModelImportException for Long.MAX_VALUE varint length on ByteArray")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
        val file = tempFolder.newFile("overflow_len.onnx").apply { writeBytes(crafted) }
        try {
            OnnxGraphInspector.inspect(file)
            fail("Expected ModelImportException for Long.MAX_VALUE varint length on File")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun `rejects external tensor in AttributeProto t and tensors even when type spoofs GRAPH or GRAPHS`() {
        val extLocTensor = ByteArrayOutputStream().apply {
            writeStringField(this, 8, "spoofed_t_weight")
            writeVarintField(this, 14, 1L) // data_location = EXTERNAL
        }.toByteArray()
        val attrTWithGraphType = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "spoofed_attr_t")
            writeBytesField(this, 5, extLocTensor) // field 5 = AttributeProto.t (TensorProto)
            writeVarintField(this, 20, 5L) // type = ATTR_TYPE_GRAPH (5)
        }.toByteArray()
        val nodeT = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "Constant")
            writeBytesField(this, 5, attrTWithGraphType)
        }.toByteArray()
        try {
            OnnxGraphInspector.inspect(buildRawModel(nodeT))
            fail("Expected ModelImportException for external tensor in AttributeProto.t with spoofed type=GRAPH")
        } catch (e: ModelImportException) {
            assertTrue("Expected EXTERNAL in message, got: ${e.message}", e.message!!.contains("EXTERNAL"))
        }

        val extDataEntry = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "location")
            writeStringField(this, 2, "../../../../etc/passwd")
        }.toByteArray()
        val extDataTensor = ByteArrayOutputStream().apply {
            writeStringField(this, 8, "spoofed_tensors_weight")
            writeBytesField(this, 13, extDataEntry) // external_data
        }.toByteArray()
        val attrTensorsWithGraphsType = ByteArrayOutputStream().apply {
            writeStringField(this, 1, "spoofed_attr_tensors")
            writeBytesField(this, 10, extDataTensor) // field 10 = AttributeProto.tensors (TensorProto)
            writeVarintField(this, 20, 10L) // type = ATTR_TYPE_GRAPHS (10)
        }.toByteArray()
        val nodeTensors = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "Constant")
            writeBytesField(this, 5, attrTensorsWithGraphsType)
        }.toByteArray()
        try {
            OnnxGraphInspector.inspect(buildRawModel(nodeTensors))
            fail("Expected ModelImportException for external tensor in AttributeProto.tensors with spoofed type=GRAPHS")
        } catch (e: ModelImportException) {
            assertTrue("Expected EXTERNAL in message, got: ${e.message}", e.message!!.contains("EXTERNAL"))
        }
    }

    @Test
    fun `rejects empty opset_import and zero-node top-level GraphProto`() {
        val noOpsetModel = ModelImportUnitTestFixtures.buildMinimalOnnxProtoBytes(
            opsetDomains = emptyList(),
        )
        try {
            OnnxGraphInspector.inspect(noOpsetModel)
            fail("Expected ModelImportException for empty opset_import")
        } catch (e: ModelImportException) {
            assertTrue("Expected opset_import in message, got: ${e.message}", e.message!!.contains("opset_import"))
        }

        val zeroNodeModel = ModelImportUnitTestFixtures.buildMinimalOnnxProtoBytes(
            nodes = emptyList(),
        )
        try {
            OnnxGraphInspector.inspect(zeroNodeModel)
            fail("Expected ModelImportException for zero-node top-level GraphProto")
        } catch (e: ModelImportException) {
            assertTrue("Expected 节点 in message, got: ${e.message}", e.message!!.contains("节点"))
        }
    }

    // ---- Helpers ----

    private fun buildRawModel(nodeBytes: ByteArray): ByteArray {
        val graphBytes = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, nodeBytes)
            writeStringField(this, 2, "main")
        }.toByteArray()
        val opsetBytes = ByteArrayOutputStream().apply {
            writeVarintField(this, 2, 17L)
        }.toByteArray()
        return ByteArrayOutputStream().apply {
            writeVarintField(this, 1, 9L)
            writeBytesField(this, 7, graphBytes)
            writeBytesField(this, 8, opsetBytes)
        }.toByteArray()
    }

    private fun buildComplexValidModelProto(): ByteArray {
        val initTensor = ByteArrayOutputStream().apply {
            writeStringField(this, 8, "weight_init")
            writeBytesField(this, 9, ByteArray(128))
        }.toByteArray()
        val node = ByteArrayOutputStream().apply {
            writeStringField(this, 4, "Identity")
            writeStringField(this, 7, "ai.onnx")
        }.toByteArray()

        fun valueInfo(name: String, elemType: Int, dims: List<Pair<Long?, String?>>): ByteArray {
            val shape = ByteArrayOutputStream().apply {
                for ((v, p) in dims) {
                    val d = ByteArrayOutputStream().apply {
                        if (v != null) writeVarintField(this, 1, v)
                        if (p != null) writeStringField(this, 2, p)
                    }.toByteArray()
                    writeBytesField(this, 1, d)
                }
            }.toByteArray()
            val tensorType = ByteArrayOutputStream().apply {
                writeVarintField(this, 1, elemType.toLong())
                writeBytesField(this, 2, shape)
            }.toByteArray()
            val typeProto = ByteArrayOutputStream().apply {
                writeBytesField(this, 1, tensorType)
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                writeStringField(this, 1, name)
                writeBytesField(this, 2, typeProto)
            }.toByteArray()
        }

        val graph = ByteArrayOutputStream().apply {
            writeBytesField(this, 1, node)
            writeStringField(this, 2, "complex_graph")
            writeBytesField(this, 5, initTensor)
            writeBytesField(this, 11, valueInfo("img", 1, listOf(null to "B", 3L to null, 224L to null, 224L to null)))
            writeBytesField(this, 11, valueInfo("tokens", 7, listOf(null to "B", 77L to null)))
            writeBytesField(this, 11, valueInfo("mask_i32", 6, listOf(null to "B", 77L to null)))
            writeBytesField(this, 11, valueInfo("weight_init", 1, listOf(16L to null, 16L to null)))
            writeBytesField(this, 12, valueInfo("raw_u8", 2, listOf(1L to null, 3L to null)))
            writeBytesField(this, 12, valueInfo("emb", 1, listOf(null to "B", 512L to null)))
        }.toByteArray()

        val out = ByteArrayOutputStream()
        writeVarintField(out, 1, 9L)
        writeBytesField(out, 7, graph)
        for ((d, v) in listOf("" to 17L, "ai.onnx" to 17L, "ai.onnx.ml" to 3L)) {
            val opset = ByteArrayOutputStream().apply {
                if (d.isNotEmpty()) writeStringField(this, 1, d)
                writeVarintField(this, 2, v)
            }.toByteArray()
            writeBytesField(out, 8, opset)
        }
        return out.toByteArray()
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
}
