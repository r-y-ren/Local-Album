package com.renyxin.localalbum.e2e.requirements

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.Looper
import androidx.media3.common.Player
import com.renyxin.localalbum.core.analysis.FaceClusterer
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.e2e.harness.FullSimulatedUserAppHarness
import com.renyxin.localalbum.e2e.harness.ModelImportTestFixtures
import com.renyxin.localalbum.e2e.harness.PortableLibraryFixtures
import com.renyxin.localalbum.e2e.harness.SimulatedUserAppHarness
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import kotlin.math.sqrt

/**
 * Self-contained shared fixtures for the Android Full-only E2E requirements suite
 * (`app/src/testFull/java/com/renyxin/localalbum/e2e/requirements/`).
 *
 * Strictly decoupled from `RequirementsSharedFixtures.kt`; reuses only existing
 * `test/` and `testFull/` harnesses.
 */
object RequirementsFullFixtures {

    class FakeVideoPlayerController(
        private val durationMs: Long = 60_000L,
    ) {
        val listeners = mutableListOf<Player.Listener>()
        val seeks = mutableListOf<Long>()

        @Volatile
        var playbackState: Int = Player.STATE_IDLE

        val player: Player = Proxy.newProxyInstance(
            Player::class.java.classLoader,
            arrayOf(Player::class.java),
        ) { _, method, args ->
            when (method.name) {
                "addListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.add(it) }
                    Unit
                }
                "removeListener" -> {
                    (args?.getOrNull(0) as? Player.Listener)?.let { listeners.remove(it) }
                    Unit
                }
                "getPlaybackState" -> playbackState
                "getDuration" -> durationMs
                "getCurrentPosition" -> seeks.lastOrNull() ?: 0L
                "seekTo" -> {
                    (args?.getOrNull(0) as? Number)?.toLong()?.let { seeks.add(it) }
                    Unit
                }
                "getApplicationLooper" -> Looper.getMainLooper()
                "isPlaying" -> false
                "getPlayWhenReady" -> true
                "getIsLoading" -> false
                "getVolume" -> 1f
                "getRepeatMode" -> Player.REPEAT_MODE_OFF
                "getShuffleModeEnabled" -> false
                "getMediaItemCount" -> 0
                "isCommandAvailable" -> false
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as Player

        fun emitStateReady() {
            playbackState = Player.STATE_READY
            listeners.toList().forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
        }
    }

    internal fun createStaticOnnxRuntimeVerifier(
        outputRank: Int = 3,
        seqLen: Int = 16,
    ): ModelRuntimeVerifier = object : ModelRuntimeVerifier {
        override suspend fun verifyOnnx(
            modelFile: File,
            timeoutMs: Long,
            planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) {
            val inspected = OnnxGraphInspector.inspect(modelFile)
            val inputs = inspected.inputs.map {
                ModelRuntimeVerifier.ProbedTensor(
                    it.name,
                    it.elemType.manifestType ?: TensorDataType.INT64,
                    it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                )
            }
            val outputs = inspected.outputs.map {
                ModelRuntimeVerifier.ProbedTensor(
                    it.name,
                    it.elemType.manifestType ?: TensorDataType.FLOAT32,
                    it.dims.map { d -> d.value ?: -1L }.toLongArray(),
                )
            }
            planInputs(inputs, outputs)
            val firstOut = outputs.first()
            val outShape = firstOut.shape.map { if (it <= 0L) 1L else it }.toLongArray().let { s ->
                if (outputRank == 3 && s.size == 2) longArrayOf(1L, seqLen.toLong(), s.last()) else s
            }
            val count = outShape.fold(1L) { acc, v -> acc * v }.toInt().coerceAtLeast(1)
            validateOutputs(
                listOf(
                    ModelRuntimeVerifier.ProbedOutput(
                        name = firstOut.name,
                        dataType = TensorDataType.FLOAT32,
                        shape = outShape,
                        floatValues = FloatArray(count) { 0.1f },
                    ),
                ),
            )
        }

        override suspend fun verifyTflite(
            modelFile: File,
            timeoutMs: Long,
            planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
            validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
        ) = error("Unused")
    }

    internal fun createTestCompanionRegistry(
        tempFolder: TemporaryFolder,
        embeddingDim: Int = 4,
        queryVectorProvider: (spaceId: String, inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>) -> FloatArray = { _, _ ->
            FloatArray(embeddingDim) { idx -> if (idx == 0) 1f else 0f }
        },
    ): Pair<File, TextCompanionRegistry> {
        val modelsRoot = tempFolder.newFolder("companion_models_${System.nanoTime()}")
        val stagingRoot = tempFolder.newFolder("companion_staging_${System.nanoTime()}")
        val registry = FullSimulatedUserAppHarness.createTestTextCompanionRegistry(
            modelsRootDir = modelsRoot,
            tempStagingRootDir = stagingRoot,
            embeddingDim = embeddingDim,
            queryVectorProvider = queryVectorProvider,
        )
        return modelsRoot to registry
    }

    internal fun createCustomCompanionRegistry(
        modelsRootDir: File,
        tempStagingRootDir: File,
        sessionFactory: TextCompanionRegistry.CompanionSessionFactory,
    ): TextCompanionRegistry = TextCompanionRegistry(
        modelsRootDir = modelsRootDir,
        sessionFactory = sessionFactory,
        zipValidator = ZipModelSecurityValidator(),
        contractValidator = ModelContractAndSmokeValidator(
            runtimeVerifier = createStaticOnnxRuntimeVerifier(),
        ),
        tempStagingRootDir = tempStagingRootDir,
    )

    fun createFakeFallbackCapabilities(
        faceBox: RectF = RectF(0.1f, 0.2f, 0.5f, 0.7f),
        faceEmbedding: FloatArray = floatArrayOf(1f, 0f, 0f, 0f),
        semanticVec: FloatArray = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f),
        sceneLabel: String = "landscape",
        aiLabels: List<String> = listOf("mountain", "sunset"),
        ocrText: String = "HELLO FALLBACK",
    ): CapabilityRegistryV2 {
        val reg = CapabilityRegistryV2()
        reg.registerSlot(CapabilitySlot("face", "Face", "", FaceProvider::class, "fake:face"))
        reg.registerProvider(
            "face",
            "fake:face",
            object : FaceProvider {
                override val providerId = "fake:face"
                override val displayName = "FakeFace"
                override val embeddingDim = faceEmbedding.size
                override suspend fun detectFaces(file: File) = listOf(
                    FaceProvider.DetectedFace(box = faceBox, embedding = faceEmbedding),
                )
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(CapabilitySlot("semantic", "Semantic", "", SemanticEmbedProvider::class, "fake:sem"))
        reg.registerProvider(
            "semantic",
            "fake:sem",
            object : SemanticEmbedProvider {
                override val providerId = "fake:sem"
                override val modelId = "fake-clip"
                override val modelVersion = 1
                override val displayName = "FakeSem"
                override val embeddingDim = semanticVec.size
                override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?) = semanticVec
                override suspend fun embedText(query: String) = semanticVec
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(CapabilitySlot("scene", "Scene", "", SceneProvider::class, "fake:scene"))
        reg.registerProvider(
            "scene",
            "fake:scene",
            object : SceneProvider {
                override val providerId = "fake:scene"
                override val displayName = "FakeScene"
                override val labels = listOf(sceneLabel)
                override suspend fun classify(file: File) = SceneProvider.SceneResult(
                    topLabel = sceneLabel,
                    confidence = 0.9f,
                    mediaDomain = "photo",
                    aiLabels = aiLabels,
                )
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(CapabilitySlot("quality", "Quality", "", QualityProvider::class, "fake:qual"))
        reg.registerProvider(
            "quality",
            "fake:qual",
            object : QualityProvider {
                override val providerId = "fake:qual"
                override val displayName = "FakeQuality"
                override suspend fun assess(file: File) =
                    QualityProvider.QualityResult(0.88f, 0.9f, 0.85f, 0.8f, 0.9f, false)
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        reg.registerSlot(CapabilitySlot("ocr", "OCR", "", OcrProvider::class, "fake:ocr"))
        reg.registerProvider(
            "ocr",
            "fake:ocr",
            object : OcrProvider {
                override val providerId = "fake:ocr"
                override val displayName = "FakeOCR"
                override suspend fun recognize(file: File) = OcrProvider.OcrResult(ocrText)
                override suspend fun release() = Unit
            },
            isDefault = true,
        )
        return reg
    }

    fun writeJpeg(
        file: File,
        width: Int = 320,
        height: Int = 240,
        color: Int = Color.BLUE,
    ): File {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(color)
        }
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return file
    }

    suspend fun insertLocalMedia(
        database: AppDatabase,
        file: File,
        mediaType: MediaType = MediaType.IMAGE,
        durationMs: Long = 0L,
        syncTier: String = "LOCAL",
    ): MediaEntity {
        val entity = MediaEntity(
            filePath = file.absolutePath,
            fileName = file.name,
            mediaType = mediaType,
            capturedAtMs = 1_700_000_000_000L,
            modifiedAtMs = 1_700_000_000_000L,
            parentPath = file.parent ?: "/",
            fileSize = file.length(),
            durationMs = durationMs,
            libraryId = null,
            isOnline = true,
            isTrashed = false,
            syncTier = syncTier,
        )
        database.mediaDao().insertAll(listOf(entity))
        return entity
    }

    fun buildMarkersArrayJson(
        vararg markers: Triple<Long, String, String>,
    ): String = JSONArray().apply {
        markers.forEach { (ts, kind, label) ->
            put(
                JSONObject().apply {
                    put("timestampMs", ts)
                    put("kind", kind)
                    put("label", label)
                },
            )
        }
    }.toString()

    fun unitVec(vararg values: Float): FloatArray {
        val sum = values.sumOf { (it * it).toDouble() }
        val norm = sqrt(sum).toFloat()
        if (norm <= 1e-6f) return values.copyOf()
        return FloatArray(values.size) { i -> values[i] / norm }
    }

    fun l2Norm(vec: FloatArray): Float =
        sqrt(vec.sumOf { (it * it).toDouble() }).toFloat()

    fun buildSentencePieceProtoWithTypes(
        pieces: List<Triple<String, Float, Int>>,
        modelType: Int = 1,
        unkId: Int = 0,
        bosId: Int = 1,
        eosId: Int = 2,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        for ((piece, score, type) in pieces) {
            val spEntry = ByteArrayOutputStream().apply {
                val pieceBytes = piece.toByteArray(StandardCharsets.UTF_8)
                writeProtoVarint(this, (1L shl 3) or 2L)
                writeProtoVarint(this, pieceBytes.size.toLong())
                write(pieceBytes)
                writeProtoVarint(this, (2L shl 3) or 5L)
                val bits = java.lang.Float.floatToIntBits(score)
                write(bits and 0xFF)
                write((bits ushr 8) and 0xFF)
                write((bits ushr 16) and 0xFF)
                write((bits ushr 24) and 0xFF)
                writeProtoVarint(this, (3L shl 3) or 0L)
                writeProtoVarint(this, type.toLong())
            }.toByteArray()
            writeProtoVarint(out, (1L shl 3) or 2L)
            writeProtoVarint(out, spEntry.size.toLong())
            out.write(spEntry)
        }
        val trainerSpec = ByteArrayOutputStream().apply {
            writeProtoVarint(this, (3L shl 3) or 0L)
            writeProtoVarint(this, modelType.toLong())
            writeProtoVarint(this, (40L shl 3) or 0L)
            writeProtoVarint(this, unkId.toLong())
            writeProtoVarint(this, (41L shl 3) or 0L)
            writeProtoVarint(this, bosId.toLong())
            writeProtoVarint(this, (42L shl 3) or 0L)
            writeProtoVarint(this, eosId.toLong())
        }.toByteArray()
        writeProtoVarint(out, (2L shl 3) or 2L)
        writeProtoVarint(out, trainerSpec.size.toLong())
        out.write(trainerSpec)
        return out.toByteArray()
    }

    private fun writeProtoVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while ((v and 0x7FL.inv()) != 0L) {
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
        out.write(v.toInt() and 0x7F)
    }

    fun faceJson(
        left: Double,
        top: Double,
        right: Double,
        bottom: Double,
        emb: List<Double> = listOf(1.0, 0.0, 0.0, 0.0),
        faceKey: String? = null,
    ): JSONObject = JSONObject().apply {
        put("boxLeft", left)
        put("boxTop", top)
        put("boxRight", right)
        put("boxBottom", bottom)
        put("embedding", JSONArray(emb))
        put("confidence", 0.98)
        if (!faceKey.isNullOrBlank()) {
            put("faceKey", faceKey)
        }
    }

    fun serializeFaceEmbedding(vec: FloatArray): String = FaceClusterer().serializeEmbedding(vec)

    fun buildCompanionZipForSpace(
        targetFile: File,
        providerId: String,
        modelId: String = "siglip2-base",
        displayName: String = "Companion",
        tokenizerType: String = "sentencepiece",
        embeddingDim: Int = 4,
        maxSeqLen: Int = 16,
        pooling: String = "eos",
        skipEnglishTranslation: Boolean = true,
        outputRank: Int = 3,
        useSpModelFile: Boolean = false,
    ): File = ModelImportTestFixtures.createValidV2CompanionZip(
        targetFile = targetFile,
        providerId = providerId,
        modelId = modelId,
        displayName = displayName,
        tokenizerType = tokenizerType,
        embeddingDim = embeddingDim,
        maxSeqLen = maxSeqLen,
        pooling = pooling,
        skipEnglishTranslation = skipEnglishTranslation,
        includeTokenTypeIds = (tokenizerType == "wordpiece"),
        outputRank = outputRank,
        useSpModelFile = useSpModelFile,
    )
}
