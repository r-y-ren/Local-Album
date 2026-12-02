package com.renyxin.localalbum.core.plugin

import android.content.Context
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportUnitTestFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.ByteArrayInputStream
import java.io.File

/**
 * [TensorMetadataParser] 单元测试（Phase 4.7）。
 *
 * 测试模型格式检测、文件扩展名解析、异常路径等纯逻辑。
 * TFLite/ONNX/PyTorch 的实际模型文件解析需 Android Instrumentation 测试
 * （依赖 TensorFlow Lite / ONNX Runtime / PyTorch Mobile 原生库）。
 */
class TensorMetadataParserTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---- detectFormat (文件扩展名) ----

    @Test
    fun `detectFormat returns TFLITE for dot tflite`() {
        val format = TensorMetadataParser.detectFormat("model.tflite")
        assertEquals(PluginManifest.ModelFormat.TFLITE, format)
    }

    @Test
    fun `detectFormat returns TFLITE for uppercase extension`() {
        val format = TensorMetadataParser.detectFormat("MODEL.TFLITE")
        assertEquals(PluginManifest.ModelFormat.TFLITE, format)
    }

    @Test
    fun `detectFormat returns ONNX for dot onnx`() {
        val format = TensorMetadataParser.detectFormat("resnet.onnx")
        assertEquals(PluginManifest.ModelFormat.ONNX, format)
    }

    @Test
    fun `detectFormat returns PYTORCH for dot pt`() {
        val format = TensorMetadataParser.detectFormat("model.pt")
        assertEquals(PluginManifest.ModelFormat.PYTORCH, format)
    }

    @Test
    fun `detectFormat returns PYTORCH for dot ptl`() {
        val format = TensorMetadataParser.detectFormat("model_lite.ptl")
        assertEquals(PluginManifest.ModelFormat.PYTORCH, format)
    }

    @Test
    fun `detectFormat returns PYTORCH for dot pth`() {
        val format = TensorMetadataParser.detectFormat("weights.pth")
        assertEquals(PluginManifest.ModelFormat.PYTORCH, format)
    }

    @Test(expected = UnsupportedModelFormatException::class)
    fun `detectFormat throws for unsupported extension`() {
        TensorMetadataParser.detectFormat("model.bin")
    }

    @Test(expected = UnsupportedModelFormatException::class)
    fun `detectFormat throws for no extension`() {
        TensorMetadataParser.detectFormat("model")
    }

    @Test(expected = UnsupportedModelFormatException::class)
    fun `detectFormat throws for txt file`() {
        TensorMetadataParser.detectFormat("readme.txt")
    }

    // ---- TensorParseException ----

    @Test
    fun `TensorParseException holds message and cause`() {
        val cause = RuntimeException("root cause")
        val ex = TensorParseException("parse failed", cause)
        assertEquals("parse failed", ex.message)
        assertEquals(cause, ex.cause)
    }

    @Test
    fun `TensorParseException holds message without cause`() {
        val ex = TensorParseException("parse failed")
        assertEquals("parse failed", ex.message)
        assertNull(ex.cause)
    }

    // ---- UnsupportedModelFormatException ----

    @Test
    fun `UnsupportedModelFormatException holds message`() {
        val ex: IllegalArgumentException = UnsupportedModelFormatException("unsupported format: .abc")
        assertEquals("unsupported format: .abc", ex.message)
    }

    // ---- ParseResult ----

    @Test
    fun `ParseResult copy preserves input and output tensors`() {
        val input = listOf(
            PluginManifest.TensorSpec(
                name = "input",
                dataType = PluginManifest.TensorDataType.FLOAT32,
                shape = listOf(1, 224, 224, 3),
            )
        )
        val output = listOf(
            PluginManifest.TensorSpec(
                name = "output",
                dataType = PluginManifest.TensorDataType.FLOAT32,
                shape = listOf(1, 1000),
            )
        )
        val result = TensorMetadataParser.ParseResult(
            inputTensors = input,
            outputTensors = output,
        )
        assertEquals(input, result.inputTensors)
        assertEquals(output, result.outputTensors)
        assertNull(result.modelFormatHint)
    }

    @Test
    fun `ParseResult with modelFormatHint`() {
        val result = TensorMetadataParser.ParseResult(
            inputTensors = emptyList(),
            outputTensors = emptyList(),
            modelFormatHint = PluginManifest.ModelFormat.ONNX,
        )
        assertEquals(PluginManifest.ModelFormat.ONNX, result.modelFormatHint)
    }

    // ---- TensorSpec elementCount ----

    @Test
    fun `TensorSpec elementCount for 4D shape`() {
        val spec = PluginManifest.TensorSpec(
            name = "input",
            dataType = PluginManifest.TensorDataType.FLOAT32,
            shape = listOf(1, 3, 224, 224),
        )
        assertEquals(1 * 3 * 224 * 224, spec.elementCount)
    }

    @Test
    fun `TensorSpec elementCount for 1D shape`() {
        val spec = PluginManifest.TensorSpec(
            name = "embedding",
            dataType = PluginManifest.TensorDataType.FLOAT32,
            shape = listOf(512),
        )
        assertEquals(512, spec.elementCount)
    }

    @Test
    fun `TensorSpec elementCount for empty shape is 0`() {
        val spec = PluginManifest.TensorSpec(
            name = "scalar",
            dataType = PluginManifest.TensorDataType.FLOAT32,
            shape = emptyList(),
        )
        assertEquals(0, spec.elementCount)
    }

    // ---- parse fails gracefully for non-existent file ----

    @Test
    fun `detectFormat accepts valid extension without reading file`() {
        try {
            // This will throw because the file doesn't exist
            TensorMetadataParser.detectFormat("dummy.tflite")
            // The detectFormat only uses extension, so it should work
            // But actual parse() would fail - we test detectFormat separately
            val format = TensorMetadataParser.detectFormat("test.tflite")
            assertEquals(PluginManifest.ModelFormat.TFLITE, format)
        } catch (e: Exception) {
            fail("detectFormat should not throw for valid extension")
        }
    }

    // ---- Real ONNX Protobuf parsing & no fake fallback ----

    @Test
    fun `parse ONNX extracts real INT64 and FLOAT32 tensor specs from valid protobuf`() {
        val ctx = Mockito.mock(Context::class.java)
        val onnxBytes = ModelImportUnitTestFixtures.buildSemanticTextOnnxBytes(
            contextLength = 77,
            embeddingDim = 512,
            inputElemType = ModelImportUnitTestFixtures.OnnxElemType.INT64,
        )
        val file = tempFolder.newFile("text_encoder.onnx").apply { writeBytes(onnxBytes) }

        val parsed = TensorMetadataParser.parse(ctx, file, PluginManifest.ModelFormat.ONNX)

        assertEquals(PluginManifest.ModelFormat.ONNX, parsed.modelFormatHint)
        assertEquals(1, parsed.inputTensors.size)
        assertEquals("text", parsed.inputTensors[0].name)
        assertEquals(PluginManifest.TensorDataType.INT64, parsed.inputTensors[0].dataType)
        assertEquals(listOf(-1, 77), parsed.inputTensors[0].shape)

        assertEquals(1, parsed.outputTensors.size)
        assertEquals("text_embeddings", parsed.outputTensors[0].name)
        assertEquals(PluginManifest.TensorDataType.FLOAT32, parsed.outputTensors[0].dataType)
        assertEquals(listOf(-1, 512), parsed.outputTensors[0].shape)
        // Must NEVER return legacy fake 224x224 / 1000 placeholder
        assertNotEquals(listOf(1, 3, 224, 224), parsed.inputTensors[0].shape)
        assertNotEquals(listOf(1, 1000), parsed.outputTensors[0].shape)
    }

    @Test
    fun `parse ONNX rejects bogus ONNX magic header and throws TensorParseException`() {
        val ctx = Mockito.mock(Context::class.java)
        val bogusFile = tempFolder.newFile("bogus.onnx").apply {
            writeBytes(ModelImportUnitTestFixtures.buildBogusOnnxMagicBytes())
        }
        try {
            TensorMetadataParser.parse(ctx, bogusFile, PluginManifest.ModelFormat.ONNX)
            fail("Expected TensorParseException for bogus ONNX header")
        } catch (e: TensorParseException) {
            assertNotNull(e.message)
        }
    }

    @Test
    fun `parse ONNX rejects custom op domain and throws TensorParseException`() {
        val ctx = Mockito.mock(Context::class.java)
        val customOpBytes = ModelImportUnitTestFixtures.buildSceneOnnxBytes(
            opsetDomains = listOf("" to 17L, "com.custom.ops" to 1L),
            nodeDomain = "com.custom.ops",
        )
        val file = tempFolder.newFile("custom.onnx").apply { writeBytes(customOpBytes) }
        try {
            TensorMetadataParser.parse(ctx, file, PluginManifest.ModelFormat.ONNX)
            fail("Expected TensorParseException for custom op ONNX")
        } catch (e: TensorParseException) {
            assertTrue(e.message?.contains("com.custom.ops") == true)
        }
    }

    @Test
    fun `parse InputStream supports real ONNX bytes and cleans temp file`() {
        val ctx = Mockito.mock(Context::class.java)
        val onnxBytes = ModelImportUnitTestFixtures.buildOcrRecognizerOnnxBytes(
            recInputHeight = 48,
            vocabOutputDim = 6625,
        )
        val parsed = TensorMetadataParser.parse(
            ctx,
            ByteArrayInputStream(onnxBytes),
            "../../evil/rec.onnx",
        )
        assertEquals(listOf(-1, 3, 48, -1), parsed.inputTensors[0].shape)
        assertEquals(listOf(-1, -1, 6625), parsed.outputTensors[0].shape)
    }
}
