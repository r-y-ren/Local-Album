package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.graphics.Bitmap
import android.graphics.Color
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelManifest
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedSlotContract
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportUnitTestFixtures
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.math.abs
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ImportedProvidersBehaviorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ImportedClipSemanticProvider is lazy isolates VectorSpace and handles INT32 plus mean pool`() = runBlocking {
        val dir = tempFolder.newFolder("semantic_dir")
        File(dir, "visual.onnx").writeBytes(byteArrayOf(1))
        File(dir, "text.onnx").writeBytes(byteArrayOf(2))
        File(dir, "vocab.json").writeText(ModelImportUnitTestFixtures.minimalClipVocabJson(), StandardCharsets.UTF_8)
        File(dir, "merges.txt").writeText(ModelImportUnitTestFixtures.minimalClipMergesTxt(), StandardCharsets.UTF_8)

        val record = ImportedModelRecord(
            providerId = "imported:semantic:custom_clip",
            slotId = "semantic",
            modelId = "custom-clip-b16",
            displayName = "Custom CLIP B/16",
            modelVersion = 2,
            architectureFamily = "clip_dual_encoder_onnx",
            runtime = "onnx",
            storageDirPath = dir.absolutePath,
            importedAtMs = 100L,
            totalBytes = 1024L,
            manifest = ImportedModelManifest(
                schemaVersion = 1,
                slotId = "semantic",
                architectureFamily = "clip_dual_encoder_onnx",
                providerId = "imported:semantic:custom_clip",
                modelId = "custom-clip-b16",
                displayName = "Custom CLIP B/16",
                modelVersion = 2,
                runtime = "onnx",
                description = null,
                files = mapOf(
                    "visualModel" to "visual.onnx",
                    "textModel" to "text.onnx",
                    "vocab" to "vocab.json",
                    "merges" to "merges.txt",
                ),
                contract = ImportedSlotContract.SemanticClipContract(
                    imageSize = 224,
                    contextLength = 77,
                    embeddingDim = 4,
                    l2Normalize = true,
                ),
            ),
        )

        var createdSessions = 0
        var closedSessions = 0
        var sawInt32Input = false

        val fakeFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle {
                createdSessions++
                val isText = cacheKey.endsWith("_text")
                return object : ImportedOnnxSessionHandle {
                    override val inputNames = setOf(if (isText) "text" else "image")
                    override fun inputDataType(inputName: String) =
                        if (isText) TensorDataType.INT32 else TensorDataType.FLOAT32

                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        val tensor = inputs.values.first()
                        val outVal: Any = if (isText) {
                            sawInt32Input = tensor is ImportedOnnxTensorInput.Int32Tensor
                            arrayOf(floatArrayOf(3f, 4f, 0f, 0f))
                        } else {
                            // [1, 2, 4] token embeddings -> mean pool -> [2f, 0f, 0f, 0f] -> L2 norm -> [1, 0, 0, 0]
                            arrayOf(
                                arrayOf(
                                    floatArrayOf(1f, 0f, 0f, 0f),
                                    floatArrayOf(3f, 0f, 0f, 0f),
                                ),
                            )
                        }
                        return object : ImportedOnnxRunResult {
                            override val outputs = mapOf("out" to outVal)
                            override val firstOutputValue = outVal
                            override fun close() {}
                        }
                    }

                    override fun close() {
                        closedSessions++
                    }
                }
            }
        }

        val provider = ImportedClipSemanticProvider(
            record = record,
            sessionFactory = fakeFactory,
            bitmapDecoder = { _, _ -> Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888) },
        )

        // Lazy check: constructor must create 0 sessions
        assertEquals(0, createdSessions)

        val space = SemanticVectorSpace.from(provider)
        assertEquals("imported:semantic:custom_clip", space.providerId)
        assertEquals("custom-clip-b16", space.modelId)
        assertEquals(2, space.modelVersion)
        assertEquals(4, space.dimension)

        val imgEmb = provider.embedImage(File(dir, "dummy.jpg"))
        assertNotNull(imgEmb)
        assertEquals(1, createdSessions) // text session still not loaded
        assertEquals(1f, imgEmb!![0], 1e-4f)
        assertEquals(0f, imgEmb[1], 1e-4f)

        val txtEmb = provider.embedText("海边")
        assertTrue(sawInt32Input)
        assertEquals(2, createdSessions)
        val norm = sqrt(txtEmb.sumOf { (it * it).toDouble() }).toFloat()
        assertEquals(1f, norm, 1e-4f)
        assertEquals(0.6f, txtEmb[0], 1e-4f)
        assertEquals(0.8f, txtEmb[1], 1e-4f)

        // Idempotent release
        provider.release()
        provider.release()
        assertEquals(2, closedSessions)
    }

    @Test
    fun `ImportedClipSemanticProvider preserves real token 49406 and 49407 when remapping non-CLIP SOT and EOT`() = runBlocking {
        val dir = tempFolder.newFolder("semantic_remap_dir")
        File(dir, "visual.onnx").writeBytes(byteArrayOf(1))
        File(dir, "text.onnx").writeBytes(byteArrayOf(2))
        File(dir, "vocab.json").writeText(
            """{"<s>":0,"</s>":2,"a</w>":49406,"b</w>":49407}""",
            StandardCharsets.UTF_8,
        )
        File(dir, "merges.txt").writeText("#version: 0.2\nx y\n", StandardCharsets.UTF_8)

        val record = ImportedModelRecord(
            providerId = "imported:semantic:non_clip_vocab",
            slotId = "semantic",
            modelId = "non-clip-vocab",
            displayName = "Non-CLIP Vocab",
            modelVersion = 1,
            architectureFamily = "clip_dual_encoder_onnx",
            runtime = "onnx",
            storageDirPath = dir.absolutePath,
            importedAtMs = 1L,
            totalBytes = 100L,
            manifest = ImportedModelManifest(
                schemaVersion = 1,
                slotId = "semantic",
                architectureFamily = "clip_dual_encoder_onnx",
                providerId = "imported:semantic:non_clip_vocab",
                modelId = "non-clip-vocab",
                displayName = "Non-CLIP Vocab",
                modelVersion = 1,
                runtime = "onnx",
                description = null,
                files = mapOf(
                    "visualModel" to "visual.onnx",
                    "textModel" to "text.onnx",
                    "vocab" to "vocab.json",
                    "merges" to "merges.txt",
                ),
                contract = ImportedSlotContract.SemanticClipContract(
                    imageSize = 224,
                    contextLength = 8,
                    embeddingDim = 4,
                    sotTokenId = 0,
                    eotTokenId = 2,
                    l2Normalize = true,
                ),
            ),
        )

        var capturedIds: LongArray? = null
        val fakeFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle = object : ImportedOnnxSessionHandle {
                override val inputNames = setOf("text")
                override fun inputDataType(inputName: String) = TensorDataType.INT64
                override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                    val tensor = inputs.values.first() as ImportedOnnxTensorInput.Int64Tensor
                    val buf = tensor.buffer.duplicate()
                    val arr = LongArray(buf.remaining())
                    buf.get(arr)
                    capturedIds = arr
                    return object : ImportedOnnxRunResult {
                        override val outputs = mapOf("out" to arrayOf(floatArrayOf(1f, 0f, 0f, 0f)))
                        override val firstOutputValue = arrayOf(floatArrayOf(1f, 0f, 0f, 0f))
                        override fun close() {}
                    }
                }
                override fun close() {}
            }
        }

        val provider = ImportedClipSemanticProvider(
            record = record,
            sessionFactory = fakeFactory,
            bitmapDecoder = { _, _ -> null },
        )
        provider.embedText("a b")
        assertNotNull(capturedIds)
        assertEquals(listOf(0L, 49406L, 49407L, 2L, 0L, 0L, 0L, 0L), capturedIds!!.toList())
        provider.release()
    }

    @Test
    fun `ImportedImageClassifierSceneProvider supports ONNX and TFLite with softmax and background offset`() = runBlocking {
        val dir = tempFolder.newFolder("scene_dir")
        File(dir, "model.tflite").writeBytes(byteArrayOf(1))
        File(dir, "labels.txt").writeText("cat\ndog\n", StandardCharsets.UTF_8)

        val tfliteRecord = ImportedModelRecord(
            providerId = "imported:scene:tfl_scene",
            slotId = "scene",
            modelId = "tfl-scene",
            displayName = "TFLite Scene",
            modelVersion = 1,
            architectureFamily = "image_classifier_tflite",
            runtime = "tflite",
            storageDirPath = dir.absolutePath,
            importedAtMs = 1L,
            totalBytes = 100L,
            manifest = ImportedModelManifest(
                schemaVersion = 1,
                slotId = "scene",
                architectureFamily = "image_classifier_tflite",
                providerId = "imported:scene:tfl_scene",
                modelId = "tfl-scene",
                displayName = "TFLite Scene",
                modelVersion = 1,
                runtime = "tflite",
                description = null,
                files = mapOf("model" to "model.tflite", "labels" to "labels.txt"),
                contract = ImportedSlotContract.SceneClassifierContract(
                    inputWidth = 32,
                    inputHeight = 32,
                    numClasses = 3,
                    hasBackgroundClass = true,
                ),
            ),
        )

        var createdInterpreters = 0
        var closedInterpreters = 0
        val tfliteFactory = object : ImportedTfliteInterpreterFactory {
            override fun createInterpreter(modelFile: File): ImportedTfliteInterpreterHandle {
                createdInterpreters++
                return object : ImportedTfliteInterpreterHandle {
                    override val inputDataType = TensorDataType.FLOAT32
                    override val outputElementCount = 3
                    override fun run(inputBuffer: ByteBuffer, outputArray: Array<FloatArray>) {
                        // Raw logits: class 0=background (0.1), class 1=cat (1.0), class 2=dog (4.0)
                        outputArray[0][0] = 0.1f
                        outputArray[0][1] = 1.0f
                        outputArray[0][2] = 4.0f
                    }
                    override fun close() { closedInterpreters++ }
                }
            }
        }

        val provider = ImportedImageClassifierSceneProvider(
            record = tfliteRecord,
            onnxSessionFactory = object : ImportedOnnxSessionFactory {
                override fun createSession(cacheKey: String, modelFile: File, disableXnnpack: Boolean, intraOpThreads: Int) =
                    error("Unused")
            },
            tfliteInterpreterFactory = tfliteFactory,
            bitmapDecoder = { _, _, _ -> Bitmap.createBitmap(48, 32, Bitmap.Config.ARGB_8888) },
        )

        assertEquals(0, createdInterpreters)
        assertFalse(provider.requiresSemanticEmbedding)
        val result = provider.classify(File(dir, "img.jpg"))
        assertEquals(1, createdInterpreters)
        assertEquals("dog", result.topLabel)
        assertTrue(result.confidence > 0.9f && result.confidence < 1.0f)
        assertTrue(result.allScores.containsKey("cat"))
        assertTrue(result.allScores.containsKey("background"))

        provider.release()
        provider.release()
        assertEquals(1, closedInterpreters)
    }

    @Test
    fun `ImportedScrfdArcFaceProvider disables XNNPACK decodes SCRFD and preserves sourceBitmap`() = runBlocking {
        val dir = tempFolder.newFolder("face_dir")
        File(dir, "det.onnx").writeBytes(byteArrayOf(1))
        File(dir, "rec.onnx").writeBytes(byteArrayOf(2))

        val record = ImportedModelRecord(
            providerId = "imported:face:scrfd_custom",
            slotId = "face",
            modelId = "scrfd-custom",
            displayName = "SCRFD Custom",
            modelVersion = 1,
            architectureFamily = "scrfd_arcface_onnx",
            runtime = "onnx",
            storageDirPath = dir.absolutePath,
            importedAtMs = 1L,
            totalBytes = 100L,
            manifest = ImportedModelManifest(
                schemaVersion = 1,
                slotId = "face",
                architectureFamily = "scrfd_arcface_onnx",
                providerId = "imported:face:scrfd_custom",
                modelId = "scrfd-custom",
                displayName = "SCRFD Custom",
                modelVersion = 1,
                runtime = "onnx",
                description = null,
                files = mapOf("detectorModel" to "det.onnx", "recognizerModel" to "rec.onnx"),
                contract = ImportedSlotContract.FaceScrfdArcFaceContract(
                    detInputSize = 640,
                    recInputSize = 112,
                    embeddingDim = 512,
                    supportsFivePointLandmarks = true,
                ),
            ),
        )

        val xnnpackDisabledFlags = mutableListOf<Boolean>()
        var closedCount = 0

        val fakeFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle {
                xnnpackDisabledFlags.add(disableXnnpack)
                val isRec = cacheKey.endsWith("_rec")
                return object : ImportedOnnxSessionHandle {
                    override val inputNames = setOf("input")
                    override fun inputDataType(inputName: String) = TensorDataType.FLOAT32
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        return if (!isRec) {
                            // Stride 32 -> 20x20x2 = 800 anchors. Put 1 strong face at anchor 0 (cx=0, cy=0 -> use anchor 210: pos=105 -> col=5, row=5 -> cx=160, cy=160)
                            val scores32 = Array(800) { floatArrayOf(0.01f) }
                            val bboxes32 = Array(800) { floatArrayOf(1f, 1f, 1f, 1f) }
                            val kps32 = Array(800) { FloatArray(10) }
                            scores32[210] = floatArrayOf(0.95f)
                            bboxes32[210] = floatArrayOf(2f, 2f, 2f, 2f) // [96, 96, 224, 224] on 640 canvas
                            kps32[210] = floatArrayOf(-1f, -0.5f, 1f, -0.5f, 0f, 0f, -0.8f, 0.8f, 0.8f, 0.8f)

                            val outMap = linkedMapOf<String, Any?>(
                                "s8" to Array(12800) { floatArrayOf(0.01f) },
                                "b8" to Array(12800) { floatArrayOf(1f, 1f, 1f, 1f) },
                                "k8" to Array(12800) { FloatArray(10) },
                                "s16" to Array(3200) { floatArrayOf(0.01f) },
                                "b16" to Array(3200) { floatArrayOf(1f, 1f, 1f, 1f) },
                                "k16" to Array(3200) { FloatArray(10) },
                                "s32" to scores32,
                                "b32" to bboxes32,
                                "k32" to kps32,
                            )
                            object : ImportedOnnxRunResult {
                                override val outputs = outMap
                                override val firstOutputValue = scores32
                                override fun close() {}
                            }
                        } else {
                            val rawEmb = FloatArray(512) { idx -> if (idx == 0) 3f else if (idx == 1) 4f else 0f }
                            val out = arrayOf(rawEmb)
                            object : ImportedOnnxRunResult {
                                override val outputs = mapOf("emb" to out)
                                override val firstOutputValue = out
                                override fun close() {}
                            }
                        }
                    }

                    override fun close() { closedCount++ }
                }
            }
        }

        val srcBitmap = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
        var batchDecodeCalls = 0
        var highResDecodeCalls = 0
        val provider = ImportedScrfdArcFaceProvider(
            record = record,
            sessionFactory = fakeFactory,
            bitmapDecoder = {
                batchDecodeCalls++
                srcBitmap
            },
            faceCropper = { _, _, size -> Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888) },
            highResBitmapDecoder = {
                highResDecodeCalls++
                srcBitmap
            },
        )

        assertEquals(512, provider.embeddingDim)
        assertTrue(provider.supportsFivePointLandmarks)
        assertTrue(xnnpackDisabledFlags.isEmpty())

        val result = provider.detectFacesWithSource(File(dir, "face.jpg"))
        assertEquals(listOf(true, true), xnnpackDisabledFlags)
        assertEquals(1, result.faces.size)
        assertNotNull(result.sourceBitmap)
        assertFalse(result.sourceBitmap!!.isRecycled)
        assertNotNull(result.faces[0].landmarks)
        assertEquals(0.6f, result.faces[0].embedding[0], 1e-4f)
        assertEquals(0.8f, result.faces[0].embedding[1], 1e-4f)
        assertEquals(1, batchDecodeCalls)
        assertEquals(0, highResDecodeCalls)

        val highResFaces = provider.detectFacesHighRes(File(dir, "face.jpg"))
        assertEquals(1, highResFaces.size)
        assertEquals(1, batchDecodeCalls)
        assertEquals(1, highResDecodeCalls)

        provider.release()
        assertEquals(2, closedCount)
    }

    @Test
    fun `ImportedPpOcrDbCtcProvider disables XNNPACK decodes CTC and propagates runtime errors`() = runBlocking {
        val dir = tempFolder.newFolder("ocr_dir")
        File(dir, "det.onnx").writeBytes(byteArrayOf(1))
        File(dir, "rec.onnx").writeBytes(byteArrayOf(2))
        File(dir, "dict.txt").writeText("\u3000\nA\nB\n", StandardCharsets.UTF_8)

        val record = ImportedModelRecord(
            providerId = "imported:ocr:ppocr_custom",
            slotId = "ocr",
            modelId = "ppocr-custom",
            displayName = "PP-OCR Custom",
            modelVersion = 1,
            architectureFamily = "ppocr_db_ctc_onnx",
            runtime = "onnx",
            storageDirPath = dir.absolutePath,
            importedAtMs = 1L,
            totalBytes = 100L,
            manifest = ImportedModelManifest(
                schemaVersion = 1,
                slotId = "ocr",
                architectureFamily = "ppocr_db_ctc_onnx",
                providerId = "imported:ocr:ppocr_custom",
                modelId = "ppocr-custom",
                displayName = "PP-OCR Custom",
                modelVersion = 1,
                runtime = "onnx",
                description = null,
                files = mapOf(
                    "detectorModel" to "det.onnx",
                    "recognizerModel" to "rec.onnx",
                    "dictionary" to "dict.txt",
                ),
                contract = ImportedSlotContract.OcrPpOcrContract(
                    detMaxSide = 64,
                    recInputHeight = 48,
                    recMaxWidth = 256,
                    blankIndex = 0,
                    dictSize = 3,
                ),
            ),
        )

        val xnnpackDisabledFlags = mutableListOf<Boolean>()
        var shouldThrow = false

        val fakeFactory = object : ImportedOnnxSessionFactory {
            override fun createSession(
                cacheKey: String,
                modelFile: File,
                disableXnnpack: Boolean,
                intraOpThreads: Int,
            ): ImportedOnnxSessionHandle {
                xnnpackDisabledFlags.add(disableXnnpack)
                val isRec = cacheKey.endsWith("_rec")
                return object : ImportedOnnxSessionHandle {
                    override val inputNames = setOf("x")
                    override fun inputDataType(inputName: String) = TensorDataType.FLOAT32
                    override fun run(inputs: Map<String, ImportedOnnxTensorInput>): ImportedOnnxRunResult {
                        if (shouldThrow) throw IllegalStateException("ORT boom")
                        val outVal: Any = if (!isRec) {
                            // [1, 1, 64, 64] probability map with a solid text box [10..50, 10..26]
                            val map = Array(64) { y ->
                                FloatArray(64) { x -> if (x in 10..50 && y in 10..26) 0.95f else 0.0f }
                            }
                            arrayOf(arrayOf(map))
                        } else {
                            // [1, T=5, V=4] -> blank(0), '\u3000'(1), 'A'(2), 'B'(3) -> "A" + "B" + "\u3000"
                            val steps = arrayOf(
                                floatArrayOf(0.1f, 0.1f, 5.0f, 0.1f), // A
                                floatArrayOf(0.1f, 0.1f, 5.0f, 0.1f), // A (collapsed)
                                floatArrayOf(5.0f, 0.1f, 0.1f, 0.1f), // blank
                                floatArrayOf(0.1f, 0.1f, 0.1f, 5.0f), // B
                                floatArrayOf(0.1f, 5.0f, 0.1f, 0.1f), // '\u3000'
                            )
                            arrayOf(steps)
                        }
                        return object : ImportedOnnxRunResult {
                            override val outputs = mapOf("out" to outVal)
                            override val firstOutputValue = outVal
                            override fun close() {}
                        }
                    }

                    override fun close() {}
                }
            }
        }

        val provider = ImportedPpOcrDbCtcProvider(
            record = record,
            sessionFactory = fakeFactory,
            bitmapDecoder = {
                Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            },
        )

        val res: OcrProvider.OcrResult = provider.recognize(File(dir, "doc.png"))
        assertEquals(listOf(true, true), xnnpackDisabledFlags)
        assertEquals("AB\u3000", res.fullText)
        assertEquals(listOf("AB\u3000"), res.lines)

        // Runtime error MUST throw rather than returning error text in OcrResult.fullText
        shouldThrow = true
        try {
            provider.recognize(File(dir, "doc.png"))
            fail("Expected exception on OCR runtime failure")
        } catch (e: IllegalStateException) {
            assertNotEquals("", e.message)
        }
        provider.release()
    }
}
