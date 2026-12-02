package com.renyxin.localalbum.core.plugin.modelimport

import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class TfliteModelInspectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `accepts minimal TFL3 stub and rejects non-TFL3 payload`() {
        val stub = ModelImportUnitTestFixtures.buildMinimalTfliteStubBytes()
        val ok = TfliteModelInspector.inspect(stub)
        assertTrue(ok.hasValidHeader)
        assertFalse(ok.hasParsedGraph)

        try {
            TfliteModelInspector.inspect("NOT_TFLITE_12345678901234567890".toByteArray(StandardCharsets.UTF_8))
            fail("Expected ModelImportException for bad TFL3 header")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("TFL3"))
        }
    }

    @Test
    fun `inspects real MobileNet-v3-Large tflite FlatBuffer tensors and rejects custom ops`() {
        val projectRoot = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).absoluteFile) { cur ->
            cur.parentFile?.takeUnless { it == cur }
        }.firstOrNull { File(it, "app/src/main/assets/models/MobileNet-v3-Large.tflite").isFile }

        if (projectRoot != null) {
            val realModel = File(projectRoot, "app/src/main/assets/models/MobileNet-v3-Large.tflite")
            val result = TfliteModelInspector.inspect(realModel)
            assertTrue(result.hasValidHeader)
            assertTrue(result.hasParsedGraph)
            assertEquals(1, result.inputTensors.size)
            assertEquals(TensorDataType.FLOAT32, result.inputTensors[0].dataType)
            assertEquals(listOf(1, 224, 224, 3), result.inputTensors[0].shape)
            assertEquals(1, result.outputTensors.size)
            assertEquals(TensorDataType.FLOAT32, result.outputTensors[0].dataType)
            assertEquals(listOf(1, 1000), result.outputTensors[0].shape)
        }

        // Synthetic FlatBuffer Model with OperatorCode(builtin_code = 32 = CUSTOM, custom_code = "EvilOp")
        val customOpModel = buildMinimalFlatBufferWithCustomOp("EvilOp")
        try {
            TfliteModelInspector.inspect(customOpModel)
            fail("Expected ModelImportException for TFLite CUSTOM op")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("CUSTOM"))
        }
    }

    @Test
    fun `rejects tflite with over 10000 operator_codes containing CUSTOM op at index 10001`() {
        val manyOps = ModelImportUnitTestFixtures.buildTfliteWithManyOpsAndCustomAtEnd(
            totalOps = 10_005,
            customAtIndex = 10_001,
        )
        try {
            TfliteModelInspector.inspect(manyOps)
            fail("Expected ModelImportException for >10000 operator_codes")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
        val file = tempFolder.newFile("many_ops.tflite").apply { writeBytes(manyOps) }
        try {
            TfliteModelInspector.inspect(file)
            fail("Expected ModelImportException for >10000 operator_codes on File")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.isNotEmpty())
        }
    }

    @Test
    fun `rejects truncated vtable or EOF int32 with ModelImportException instead of IO or OOB crash`() {
        val badPayloads = listOf(
            "oob_vtable.tflite" to ModelImportUnitTestFixtures.buildTruncatedTfliteVtableBytes(),
            "oob_int32_eof.tflite" to ModelImportUnitTestFixtures.buildTruncatedTfliteInt32EofBytes(),
        )
        for ((name, bytes) in badPayloads) {
            try {
                TfliteModelInspector.inspect(bytes)
                fail("Expected ModelImportException for $name ByteArray")
            } catch (e: ModelImportException) {
                assertTrue(e.message!!.isNotEmpty())
            }
            val file = tempFolder.newFile(name).apply { writeBytes(bytes) }
            try {
                TfliteModelInspector.inspect(file)
                fail("Expected ModelImportException for $name File")
            } catch (e: ModelImportException) {
                assertTrue(e.message!!.isNotEmpty())
            }
        }
    }

    @Test
    fun `rejects tflite when deprecated_builtin_code is CUSTOM 32 even if builtin_code is SOFTMAX 25`() {
        val bytes = ModelImportUnitTestFixtures.buildTfliteClassifierBytes(
            builtinOpCode = 25,
            deprecatedBuiltinOpCode = 32,
            customCode = null,
        )
        try {
            TfliteModelInspector.inspect(bytes)
            fail("Expected ModelImportException for deprecated_builtin_code = 32")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("CUSTOM"))
        }
        val file = tempFolder.newFile("deprecated_32_override.tflite").apply { writeBytes(bytes) }
        try {
            TfliteModelInspector.inspect(file)
            fail("Expected ModelImportException for deprecated_builtin_code = 32 on File")
        } catch (e: ModelImportException) {
            assertTrue(e.message!!.contains("CUSTOM"))
        }
    }

    private fun buildMinimalFlatBufferWithCustomOp(customCode: String): ByteArray {
        // Build simple forward-offset FlatBuffer containing Model -> operator_codes[0] -> custom_code
        val buf = ByteArray(256)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)

        // Header: root table offset = 32, file_identifier = "TFL3"
        bb.putInt(0, 32)
        buf[4] = 'T'.code.toByte(); buf[5] = 'F'.code.toByte(); buf[6] = 'L'.code.toByte(); buf[7] = '3'.code.toByte()

        // Model vtable at 16 (size = 10, tableSize = 12): field 0=0, field 1=4(opCodes vec), field 2=8(subgraphs vec)
        bb.putShort(16, 10)
        bb.putShort(18, 12)
        bb.putShort(20, 0)
        bb.putShort(22, 4)
        bb.putShort(24, 0)

        // Model table at 32: soffset to vtable = 32 - 16 = 16
        bb.putInt(32, 16)
        // field 1 (offset 36) -> vector at 48 (rel = 12)
        bb.putInt(36, 12)

        // Vector at 48: count = 1, elem[0] at 52 -> table at 64 (rel = 12)
        bb.putInt(48, 1)
        bb.putInt(52, 12)

        // OperatorCode vtable at 80 (size = 12, tableSize = 12): field 0=0, field 1=4 (custom_code), field 3=8 (builtin_code=32)
        bb.putShort(80, 12)
        bb.putShort(82, 12)
        bb.putShort(84, 0)
        bb.putShort(86, 4)
        bb.putShort(88, 0)
        bb.putShort(90, 8)

        // OperatorCode table at 64: soffset to vtable = 64 - 80 = -16
        bb.putInt(64, -16)
        // field 1 at 68 -> string at 100 (rel = 32)
        bb.putInt(68, 32)
        // field 3 at 72 -> builtin_code = 32 (CUSTOM)
        bb.putInt(72, 32)

        // String at 100
        val nameBytes = customCode.toByteArray(StandardCharsets.UTF_8)
        bb.putInt(100, nameBytes.size)
        System.arraycopy(nameBytes, 0, buf, 104, nameBytes.size)

        return buf
    }
}
