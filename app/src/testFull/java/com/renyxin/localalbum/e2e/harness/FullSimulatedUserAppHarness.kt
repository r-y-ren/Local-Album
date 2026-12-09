package com.renyxin.localalbum.e2e.harness

import android.graphics.Color
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.data.db.entity.FaceClusterMetaEntity
import com.renyxin.localalbum.data.db.entity.MediaEntity
import com.renyxin.localalbum.data.db.entity.SemanticIndexMetaEntity
import com.renyxin.localalbum.ui.vm.PluginViewModel
import java.io.File

/**
 * Full-edition simulated-user harness (`app/src/testFull/`).
 *
 * Guarantees `isFullEdition == true` and non-null [requiredPluginViewModel], plus ergonomic
 * Full-only AI fixture seeders for People/Faces clusters, deterministic CLIP semantic search
 * corpora, `render3d` domain items, and on-demand OCR responses.
 */
class FullSimulatedUserAppHarness(
    config: HarnessConfig = HarnessConfig(),
) : SimulatedUserAppHarness(config) {

    init {
        check(isFullEdition) {
            "FullSimulatedUserAppHarness must only run on fullDebug (editionId=${editionFeatures.editionId})"
        }
    }

    val requiredPluginViewModel: PluginViewModel
        get() = requireNotNull(pluginViewModel) {
            "PluginViewModel must be non-null in Full edition"
        }

    val textCompanionRegistry: TextCompanionRegistry?
        get() = textCompanionLookup as? TextCompanionRegistry

    data class PersonClusterSpec(
        val clusterId: String,
        val personName: String?,
        val relativePaths: List<String>,
        val status: String = FaceClusterMetaEntity.STATUS_ACTIVE,
        val embedding: FloatArray = RoomLibrarySeeder.defaultFaceEmbedding(clusterId),
    )

    override fun closeAndCreateFreshCompanionHarness(
        configOverride: HarnessConfig,
    ): FullSimulatedUserAppHarness = closeAndCreateFreshCompanionHarness(
        preserveModelState = false,
        configOverride = configOverride,
    )

    override fun closeAndCreateFreshCompanionHarness(
        preserveModelState: Boolean,
        configOverride: HarnessConfig,
    ): FullSimulatedUserAppHarness {
        val sharedRoot = mediaFactory.tempRoot
        val existingPrefs = settingsPrefsFile
        close(deleteTempRoot = false)
        val nextConfig = if (preserveModelState) {
            configOverride.copy(
                sharedTempRoot = sharedRoot,
                ownsSharedTempRoot = true,
                persistedSettingsFile = existingPrefs,
                reapplyInitialSettingsOnExistingStore = false,
                restorePersistedModelSelections = true,
            )
        } else {
            configOverride.copy(
                sharedTempRoot = sharedRoot,
                ownsSharedTempRoot = true,
            )
        }
        return FullSimulatedUserAppHarness(nextConfig)
    }

    override fun createFreshCompanionHarness(
        configOverride: HarnessConfig,
    ): FullSimulatedUserAppHarness = closeAndCreateFreshCompanionHarness(configOverride)

    /**
     * Registers the real Full-edition [ClipZeroShotSceneProvider] backed by [database.embeddingDao]
     * and the active [SemanticEmbedProvider] in [capabilityRegistry], enabling tests to verify
     * real in-memory + disk (`filesDir/models/clip_anchors_*.bin`) anchor invalidation on switch.
     */
    fun registerClipZeroShotSceneProvider(asDefault: Boolean = true): ClipZeroShotSceneProvider {
        val provider = ClipZeroShotSceneProvider(
            context = context,
            embeddingDao = database.embeddingDao(),
            semanticProviderFactory = { capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic") },
            fallbackProvider = fakeSceneProvider,
        )
        capabilityRegistry.registerProvider(
            slotId = "scene",
            providerId = provider.providerId,
            provider = provider,
            isDefault = asDefault,
            providerType = ProviderType.BUILTIN,
        )
        capabilityRegistry.updateProviderModelStatus("scene", provider.providerId, ModelReadiness.READY)
        if (asDefault) {
            rebuildPluginAnalysisPipeline()
        }
        return provider
    }

    /**
     * Seeds a single named person cluster with [relativePaths.size] photos, matching `faces` rows,
     * active `face_cluster_meta`, optional prototypes, and sets `faceClusterId` on the media rows.
     *
     * Note: Setting `withPrototypes = true` publishes a new `TASK_FACE_PROTOTYPES` generation that
     * deactivates prior prototype generations. When seeding multiple clusters that must all remain
     * active simultaneously (e.g., merge-suggestion tests), use [seedNamedPersonClusters] instead.
     */
    suspend fun seedNamedPersonCluster(
        clusterId: String,
        personName: String?,
        relativePaths: List<String>,
        status: String = FaceClusterMetaEntity.STATUS_ACTIVE,
        embedding: FloatArray = RoomLibrarySeeder.defaultFaceEmbedding(clusterId),
        withPrototypes: Boolean = false,
    ): List<MediaEntity> {
        val entities = relativePaths.mapIndexed { idx, rel ->
            seeder.seedPhoto(
                relativePath = rel,
                color = Color.rgb(
                    (180 - idx * 20).coerceIn(0, 255),
                    (120 + idx * 15).coerceIn(0, 255),
                    160,
                ),
                faceClusterId = clusterId,
                mediaDomain = "photo",
            )
        }
        seeder.seedFaceClusterMeta(
            clusterId = clusterId,
            personName = personName,
            status = status,
        )
        for (entity in entities) {
            seeder.seedFace(
                filePath = entity.filePath,
                clusterId = clusterId,
                personName = personName,
                embedding = embedding,
                thumbnailPath = entity.filePath,
            )
        }
        if (withPrototypes) {
            seeder.seedFacePrototypes(
                prototypesByCluster = mapOf(clusterId to listOf(embedding)),
            )
        }
        return entities
    }

    /**
     * Batch-seeds multiple person clusters and publishes a SINGLE active `TASK_FACE_PROTOTYPES`
     * generation across all clusters so every cluster's prototype stays active simultaneously.
     */
    suspend fun seedNamedPersonClusters(
        clusters: List<PersonClusterSpec>,
        withPrototypes: Boolean = true,
    ): Map<String, List<MediaEntity>> {
        val result = LinkedHashMap<String, List<MediaEntity>>(clusters.size)
        val prototypes = LinkedHashMap<String, List<FloatArray>>(clusters.size)
        for (spec in clusters) {
            result[spec.clusterId] = seedNamedPersonCluster(
                clusterId = spec.clusterId,
                personName = spec.personName,
                relativePaths = spec.relativePaths,
                status = spec.status,
                embedding = spec.embedding,
                withPrototypes = false,
            )
            prototypes[spec.clusterId] = listOf(spec.embedding)
        }
        if (withPrototypes && prototypes.isNotEmpty()) {
            seeder.seedFacePrototypes(prototypesByCluster = prototypes)
        }
        return result
    }

    /**
     * Seeds deterministic semantic embeddings + active `SemanticIndexMetaEntity` matching
     * [fakeSemanticProvider], and registers [queryToVector] entries on [fakeSemanticProvider].
     */
    suspend fun seedDeterministicSemanticCorpus(
        mediaToVector: Map<MediaEntity, FloatArray>,
        queryToVector: Map<String, FloatArray>,
        quantized: Boolean = false,
        overrideSpaceId: String? = null,
        indexStatus: String = SemanticIndexMetaEntity.STATUS_READY,
    ) {
        for ((query, vec) in queryToVector) {
            fakeSemanticProvider.setQueryVector(query, vec)
        }
        val byPath = mediaToVector.entries.associate { (entity, vec) ->
            fakeSemanticProvider.setImageVector(entity.filePath, vec)
            entity.filePath to vec
        }
        seeder.seedSemanticEmbeddings(
            provider = fakeSemanticProvider,
            vectorsByPath = byPath,
            activateMeta = true,
            overrideSpaceId = overrideSpaceId,
            quantized = quantized,
            indexStatus = indexStatus,
        )
    }

    /**
     * Seeds a `render3d` domain media item for Full zero-shot domain / smart-tag / label tests.
     */
    suspend fun seedRender3dMedia(
        relativePath: String = "Pictures/3D/cyber_character.png",
        aiLabels: String = "render3d,cyberpunk,neon",
    ): MediaEntity = seeder.seedPhoto(
        relativePath = relativePath,
        mediaDomain = "render3d",
        aiLabels = aiLabels,
    )

    /**
     * Configures deterministic on-demand OCR text (or failure) for a seeded media file.
     */
    fun configureOcrResult(
        filePath: String,
        text: String? = null,
        failure: Throwable? = null,
    ) {
        if (failure != null) {
            fakeOcrProvider.failureByPath[filePath] = failure
            fakeOcrProvider.textByPath.remove(filePath)
        } else if (text != null) {
            fakeOcrProvider.failureByPath.remove(filePath)
            fakeOcrProvider.textByPath[filePath] = text
        }
    }

    companion object {
        /**
         * Creates a host-JVM-safe [TextCompanionRegistry] executing real ZIP security validation,
         * manifest/ONNX graph contract checks, and pure-Kotlin WordPiece/SentencePiece/BPE tokenizers
         * with a deterministic session runner (avoiding `libonnxruntime.so` on Robolectric host JVM).
         */
        internal fun createTestTextCompanionRegistry(
            modelsRootDir: File,
            tempStagingRootDir: File = File(modelsRootDir, ".staging"),
            embeddingDim: Int = 4,
            queryVectorProvider: (spaceId: String, inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>) -> FloatArray = { _, _ ->
                FloatArray(embeddingDim) { idx -> if (idx == 0) 1f else 0f }
            },
        ): TextCompanionRegistry {
            val sessionFactory = object : TextCompanionRegistry.CompanionSessionFactory {
                override fun openSession(
                    spaceId: String,
                    textModelFile: File,
                ): TextCompanionRegistry.CompanionSessionHandle =
                    object : TextCompanionRegistry.CompanionSessionHandle {
                        override val inputNames: Set<String> = setOf("input_ids", "attention_mask")
                        override fun inputDataType(inputName: String): TensorDataType = TensorDataType.INT64
                        override fun run(inputs: Map<String, TextCompanionRegistry.CompanionTensorInput>): Any {
                            val vec = queryVectorProvider(spaceId, inputs)
                            return arrayOf(arrayOf(vec))
                        }

                        override fun close() = Unit
                    }
            }
            val verifier = object : ModelRuntimeVerifier {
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
                    val outShape = firstOut.shape.map { if (it <= 0L) 1L else it }.toLongArray()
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
            return TextCompanionRegistry(
                modelsRootDir = modelsRootDir,
                sessionFactory = sessionFactory,
                zipValidator = ZipModelSecurityValidator(),
                contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = verifier),
                tempStagingRootDir = tempStagingRootDir,
            )
        }
    }
}
