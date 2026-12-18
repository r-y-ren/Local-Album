package com.renyxin.localalbum.core.plugin.modelimport

import android.content.Context
import android.net.Uri
import android.util.Log
import com.renyxin.localalbum.core.concurrent.EnhancementResourceGate
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.plugin.capability.AnchorCacheableSceneProvider
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedProviderRegistryHelper
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.worker.AnalysisWorker
import com.renyxin.localalbum.edition.EditionFeatures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 协调 `full` 版四大能力槽（`semantic` / `scene` / `face` / `ocr`）的运行时模型切换、
 * 默认回退、已导入模型包删除、缓存/索引失效、管线重建与待手动重建阶段提示。
 *
 * 严格契约：
 * - 仅在 `editionFeatures.showPluginManager == true` 且槽位允许时生效（`lite` 版快速失败）。
 * - 切换/回退/删除期间通过 [quiesceAnalysis] 与 [runExclusive] 排空后台分析与交互推理，
 *   先切换注册表与持久化，再释放旧 Provider 会话并显式驱逐 [ModelManager] 缓存，
 *   最后失效向量索引、CLIP 锚点与推荐快照并重建管线作用域。
 * - 仅将受影响阶段写入 [SettingsStore.pendingRebuildStages] 提示用户手动按阶段重建，
 *   **绝不** 自动调用 `requestStageRerun`、`requestFullReanalysis` 或入队 `AnalysisWorker`。
 */
class ModelSelectionCoordinator(
    private val context: Context,
    private val editionFeatures: EditionFeatures,
    private val capabilityRegistry: CapabilityRegistryV2,
    private val modelManager: ModelManager,
    private val settingsStore: SettingsStore,
    private val modelPackageImporter: ModelPackageImporter,
    private val rebuildPipeline: () -> Unit,
    private val invalidateRecommendations: suspend () -> Unit,
    private val invalidateVectorIndex: () -> Unit = { CompactQuantizedVectorIndex.invalidate() },
    private val quiesceAnalysis: suspend () -> Unit = {
        AnalysisWorker.cancelForCorePreemption(context.applicationContext)
    },
    private val runExclusive: suspend (
        onRequested: suspend () -> Unit,
        block: suspend () -> Unit,
    ) -> Unit = { onRequested, block ->
        EnhancementResourceGate.withExclusiveMaintenance(
            onRequested = onRequested,
            block = block,
        )
    },
    private val onPipelineRebuilt: suspend () -> Unit = {},
) {
    companion object {
        private const val TAG = "ModelSelectionCoord"
    }

    data class SwitchOutcome(
        val slotId: String,
        val previousProviderId: String?,
        val activeProviderId: String,
        val changed: Boolean,
        val affectedStages: Set<String>,
    )

    data class DeleteOutcome(
        val slotId: String,
        val deletedProviderId: String,
        val activeProviderId: String,
        val fellBackToDefault: Boolean,
        val affectedStages: Set<String>,
    )

    private val switchMutex = Mutex()

    val pendingRebuildStages: Flow<Set<String>> = settingsStore.pendingRebuildStages

    suspend fun switchActiveProvider(
        slotId: String,
        providerId: String,
    ): Result<SwitchOutcome> = switchMutex.withLock {
        try {
            validateSlot(slotId)
            if (!capabilityRegistry.hasProvider(slotId, providerId)) {
                return Result.failure(
                    IllegalArgumentException("槽位 '$slotId' 未注册 Provider: $providerId"),
                )
            }
            val currentActive = capabilityRegistry.getActiveProviderId(slotId)
            if (currentActive == providerId) {
                return Result.success(
                    SwitchOutcome(
                        slotId = slotId,
                        previousProviderId = currentActive,
                        activeProviderId = providerId,
                        changed = false,
                        affectedStages = emptySet(),
                    ),
                )
            }

            var outcome: SwitchOutcome? = null
            var quiesced = false
            try {
                runExclusive({
                    quiesced = true
                    quiesceAnalysis()
                }) {
                    outcome = switchActiveProviderExclusiveLocked(slotId, providerId)
                }
            } finally {
                // 只要 quiesceAnalysis 曾取消正在运行的 AnalysisWorker，无论切换是否变更或中途异常，
                // 都必须触发 onPipelineRebuilt() 恢复可能处于 ANALYZING 态的扫描（空闲态为安全空操作）。
                if (quiesced) {
                    withContext(NonCancellable) {
                        runCatching { onPipelineRebuilt() }
                            .onFailure { err -> Log.w(TAG, "切换后恢复分析调度失败", err) }
                    }
                }
            }
            val finalOutcome = checkNotNull(outcome)
            Result.success(finalOutcome)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "切换 Provider 失败: slot=$slotId, provider=$providerId", e)
            Result.failure(e)
        }
    }

    suspend fun fallbackToDefaultProvider(slotId: String): Result<SwitchOutcome> {
        val defaultId = try {
            validateSlot(slotId)
            capabilityRegistry.getDefaultProviderId(slotId)
                ?: return Result.failure(IllegalStateException("槽位 '$slotId' 未配置默认 Provider"))
        } catch (e: Throwable) {
            return Result.failure(e)
        }
        return switchActiveProvider(slotId, defaultId)
    }

    suspend fun deleteImportedModelAndFallback(
        slotId: String,
        providerId: String,
    ): Result<DeleteOutcome> = switchMutex.withLock {
        try {
            validateSlot(slotId)
            if (!capabilityRegistry.hasProvider(slotId, providerId)) {
                return Result.failure(
                    IllegalArgumentException("槽位 '$slotId' 未注册 Provider: $providerId"),
                )
            }
            if (capabilityRegistry.getProviderType(slotId, providerId) != ProviderType.IMPORTED) {
                return Result.failure(
                    IllegalArgumentException("仅允许删除已导入的模型包: $providerId"),
                )
            }

            var outcome: DeleteOutcome? = null
            var quiesced = false
            try {
                runExclusive({
                    quiesced = true
                    quiesceAnalysis()
                }) {
                    val wasActive = capabilityRegistry.getActiveProviderId(slotId) == providerId
                    var affectedStages: Set<String> = emptySet()
                    val activeAfter: String

                    if (wasActive) {
                        val defaultId = capabilityRegistry.getDefaultProviderId(slotId)
                            ?: throw IllegalStateException("槽位 '$slotId' 未配置默认 Provider，无法回退")
                        val switchOutcome = switchActiveProviderExclusiveLocked(slotId, defaultId)
                        affectedStages = switchOutcome.affectedStages
                        activeAfter = switchOutcome.activeProviderId
                    } else {
                        val inactiveInstance = getProviderInstance(slotId, providerId)
                        releaseProviderInstance(slotId, providerId, inactiveInstance)
                        evictProviderModels(providerId)
                        activeAfter = capabilityRegistry.getActiveProviderId(slotId)
                            ?: capabilityRegistry.getDefaultProviderId(slotId)
                            ?: ""
                    }

                    modelPackageImporter.deleteImportedModel(providerId).getOrThrow()
                    val unregistered = capabilityRegistry.unregisterProvider(slotId, providerId)
                    if (!unregistered) {
                        throw IllegalStateException("注销已导入 Provider 失败: $providerId")
                    }

                    outcome = DeleteOutcome(
                        slotId = slotId,
                        deletedProviderId = providerId,
                        activeProviderId = activeAfter,
                        fellBackToDefault = wasActive,
                        affectedStages = affectedStages,
                    )
                }
            } finally {
                // 即使删除的是未激活模型或删除中途出错，只要 quiesceAnalysis 取消了后台 AnalysisWorker，
                // 仍须在 finally 中调用 onPipelineRebuilt() 唤醒进行中的 ANALYZING 扫描。
                if (quiesced) {
                    withContext(NonCancellable) {
                        runCatching { onPipelineRebuilt() }
                            .onFailure { err -> Log.w(TAG, "删除模型后恢复分析调度失败", err) }
                    }
                }
            }
            val finalOutcome = checkNotNull(outcome)
            Result.success(finalOutcome)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "删除导入模型失败: slot=$slotId, provider=$providerId", e)
            Result.failure(e)
        }
    }

    suspend fun importModelPackage(uri: Uri): Result<ImportedModelRecord> = switchMutex.withLock {
        if (!editionFeatures.showPluginManager) {
            return@withLock Result.failure(IllegalStateException("当前版本未启用本地模型包导入功能"))
        }
        registerImportedRecordLocked(modelPackageImporter.importFromUri(uri))
    }

    suspend fun importModelPackageFromZipFile(zipFile: java.io.File): Result<ImportedModelRecord> = switchMutex.withLock {
        if (!editionFeatures.showPluginManager) {
            return@withLock Result.failure(IllegalStateException("当前版本未启用本地模型包导入功能"))
        }
        registerImportedRecordLocked(modelPackageImporter.importFromZipFile(zipFile))
    }

    private suspend fun registerImportedRecordLocked(
        importResult: Result<ImportedModelRecord>,
    ): Result<ImportedModelRecord> {
        val record = importResult.getOrElse { return Result.failure(it) }
        if (!editionFeatures.allowsCapabilitySlot(record.slotId)) {
            modelPackageImporter.deleteImportedModel(record.providerId)
            return Result.failure(IllegalArgumentException("当前版本不支持导入槽位: ${record.slotId}"))
        }
        val registered = ImportedProviderRegistryHelper.registerSingleRecord(
            context = context.applicationContext,
            registry = capabilityRegistry,
            record = record,
            editionFeatures = editionFeatures,
        )
        if (!registered) {
            modelPackageImporter.deleteImportedModel(record.providerId)
            return Result.failure(IllegalStateException("无法注册导入模型 Provider: ${record.providerId}"))
        }
        return Result.success(record)
    }

    suspend fun clearPendingRebuildStage(stageId: String) {
        settingsStore.clearPendingRebuildStage(stageId)
    }

    suspend fun dismissPendingRebuildStages() {
        settingsStore.clearAllPendingRebuildStages()
    }

    private suspend fun switchActiveProviderExclusiveLocked(
        slotId: String,
        targetProviderId: String,
    ): SwitchOutcome {
        val previousProviderId = capabilityRegistry.getActiveProviderId(slotId)
        if (previousProviderId == targetProviderId) {
            return SwitchOutcome(
                slotId = slotId,
                previousProviderId = previousProviderId,
                activeProviderId = targetProviderId,
                changed = false,
                affectedStages = emptySet(),
            )
        }

        val oldProvider = previousProviderId?.let { getProviderInstance(slotId, it) }
        val activated = capabilityRegistry.activateProvider(slotId, targetProviderId)
        if (!activated) {
            throw IllegalStateException("激活目标 Provider 失败: slot=$slotId, provider=$targetProviderId")
        }

        try {
            settingsStore.setActiveProviderId(slotId, targetProviderId)
        } catch (e: Throwable) {
            if (previousProviderId != null) {
                capabilityRegistry.activateProvider(slotId, previousProviderId)
            }
            throw e
        }

        if (previousProviderId != null) {
            releaseProviderInstance(slotId, previousProviderId, oldProvider)
            evictProviderModels(previousProviderId)
        }
        runCatching { modelManager.evictUnusedModels() }
            .onFailure { Log.w(TAG, "evictUnusedModels 失败", it) }

        when (slotId) {
            ModelImportSpec.SLOT_SEMANTIC -> {
                runCatching { invalidateVectorIndex() }
                    .onFailure { Log.w(TAG, "CompactQuantizedVectorIndex.invalidate 失败", it) }
                invalidateSceneAnchors()
                runCatching { invalidateRecommendations() }
                    .onFailure { Log.w(TAG, "invalidateRecommendations 失败", it) }
            }
            ModelImportSpec.SLOT_SCENE -> {
                invalidateSceneAnchors()
                runCatching { invalidateRecommendations() }
                    .onFailure { Log.w(TAG, "invalidateRecommendations 失败", it) }
            }
        }

        rebuildPipeline()

        val affectedStages = computeAffectedStages(slotId)
        settingsStore.addPendingRebuildStages(affectedStages)

        Log.i(
            TAG,
            "运行时切换模型完成: slot=$slotId, $previousProviderId -> $targetProviderId, affectedStages=$affectedStages",
        )
        return SwitchOutcome(
            slotId = slotId,
            previousProviderId = previousProviderId,
            activeProviderId = targetProviderId,
            changed = true,
            affectedStages = affectedStages,
        )
    }

    private fun validateSlot(slotId: String) {
        if (!editionFeatures.showPluginManager) {
            throw IllegalStateException("当前版本未启用模型管理与导入功能")
        }
        if (!editionFeatures.allowsCapabilitySlot(slotId) || slotId !in ModelImportSpec.ALLOWED_SLOTS) {
            throw IllegalArgumentException("当前版本不支持管理能力槽位: $slotId")
        }
    }

    private fun getProviderInstance(slotId: String, providerId: String): Any? = when (slotId) {
        ModelImportSpec.SLOT_SEMANTIC ->
            capabilityRegistry.getProvider<SemanticEmbedProvider>(slotId, providerId)
        ModelImportSpec.SLOT_SCENE ->
            capabilityRegistry.getProvider<SceneProvider>(slotId, providerId)
        ModelImportSpec.SLOT_FACE ->
            capabilityRegistry.getProvider<FaceProvider>(slotId, providerId)
        ModelImportSpec.SLOT_OCR ->
            capabilityRegistry.getProvider<OcrProvider>(slotId, providerId)
        else -> null
    }

    private suspend fun releaseProviderInstance(
        slotId: String,
        providerId: String,
        instance: Any?,
    ) {
        if (instance == null) return
        runCatching {
            when (instance) {
                is SemanticEmbedProvider -> instance.release()
                is SceneProvider -> instance.release()
                is FaceProvider -> instance.release()
                is OcrProvider -> instance.release()
            }
        }.onFailure {
            Log.w(TAG, "释放旧 Provider 会话失败: slot=$slotId, provider=$providerId", it)
        }
    }

    private fun evictProviderModels(providerId: String) {
        val modelIds = capabilityRegistry.getProviderModelIds(providerId)
        for (modelId in modelIds) {
            runCatching { modelManager.evictModel(modelId) }
                .onFailure { Log.w(TAG, "驱逐模型缓存失败: modelId=$modelId", it) }
        }
    }

    private suspend fun invalidateSceneAnchors() {
        val sceneProviders = capabilityRegistry.getProviders<SceneProvider>(ModelImportSpec.SLOT_SCENE)
        for (provider in sceneProviders) {
            if (provider is AnchorCacheableSceneProvider) {
                runCatching { provider.invalidateAnchors(null) }
                    .onFailure { Log.w(TAG, "清理场景零样本锚点缓存失败: ${provider.providerId}", it) }
            }
        }
    }

    private fun computeAffectedStages(slotId: String): Set<String> = when (slotId) {
        ModelImportSpec.SLOT_SEMANTIC -> {
            val stages = linkedSetOf(AnalysisStage.STAGE_SEMANTIC)
            val activeScene = capabilityRegistry.getActiveProvider<SceneProvider>(ModelImportSpec.SLOT_SCENE)
            if (activeScene?.requiresSemanticEmbedding == true) {
                stages += AnalysisStage.STAGE_SCENE
            }
            stages
        }
        ModelImportSpec.SLOT_SCENE -> setOf(AnalysisStage.STAGE_SCENE)
        ModelImportSpec.SLOT_FACE -> setOf(AnalysisStage.STAGE_FACE)
        ModelImportSpec.SLOT_OCR -> setOf(AnalysisStage.STAGE_OCR)
        else -> emptySet()
    }
}
