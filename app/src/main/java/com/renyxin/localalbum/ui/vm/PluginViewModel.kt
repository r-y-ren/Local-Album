package com.renyxin.localalbum.ui.vm

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorSpec
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SlotMetadata
import com.renyxin.localalbum.core.plugin.extension.ExtensionPluginRegistry
import com.renyxin.localalbum.core.plugin.model.ModelCatalog
import com.renyxin.localalbum.core.plugin.model.ModelDownloadManagerV2
import com.renyxin.localalbum.core.plugin.model.ModelStorageManager
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportException
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.ModelPackageImporter
import com.renyxin.localalbum.core.plugin.modelimport.ModelSelectionCoordinator
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionSpaceInfo
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionFeatures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

/**
 * AI 模型管理与 SAF 本地导入中心 ViewModel（`full` 版专用）。
 *
 * - 覆盖 `semantic`、`scene`、`face`、`ocr` 四大能力槽位；
 * - 通过 [ModelSelectionCoordinator] 执行 SAF `.zip` 安全导入、运行时切换、恢复默认与删除回退；
 * - 暴露 [pendingRebuildStages] 以提示用户按需前往「分析重建」手动重跑受影响阶段，
 *   不支持应用内远程下载，也不自动入队后台重建任务。
 */
@Suppress("UNUSED_PARAMETER")
class PluginViewModel(
    private val appContext: Context,
    private val database: AppDatabase,
    private val capabilityRegistry: CapabilityRegistryV2,
    private val extensionRegistry: ExtensionPluginRegistry,
    private val modelManager: com.renyxin.localalbum.core.plugin.model.ModelManager? = null,
    private val modelStorageManager: ModelStorageManager? = null,
    private val modelDownloadManager: ModelDownloadManagerV2? = null,
    private val modelCatalog: ModelCatalog? = null,
    private val modelSelectionCoordinator: ModelSelectionCoordinator? = null,
    private val modelPackageImporter: ModelPackageImporter? = null,
    editionFeatures: EditionFeatures? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val textCompanionLookup: TextCompanionLookup? = null,
) : ViewModel() {

    private val resolvedEditionFeatures: EditionFeatures =
        editionFeatures ?: EditionConfiguration.features

    private val operationMutex = Mutex()

    private val _importedRecords = MutableStateFlow<Map<String, ImportedModelRecord>>(emptyMap())
    private val _textCompanions = MutableStateFlow<List<TextCompanionSpaceInfo>>(emptyList())
    val textCompanions: StateFlow<List<TextCompanionSpaceInfo>> = _textCompanions.asStateFlow()

    private val _selectedSlotId = MutableStateFlow(ModelImportSpec.SLOT_SEMANTIC)
    val selectedSlotId: StateFlow<String> = _selectedSlotId.asStateFlow()

    private val _importState = MutableStateFlow<ModelImportUiState>(ModelImportUiState.Idle)
    val importState: StateFlow<ModelImportUiState> = _importState.asStateFlow()

    private val _busyOperation = MutableStateFlow(false)
    val busyOperation: StateFlow<Boolean> = _busyOperation.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _rebuildBannerPulse = MutableStateFlow(0L)
    val rebuildBannerPulse: StateFlow<Long> = _rebuildBannerPulse.asStateFlow()

    // ---- Capability Slot & Extension Delegates ----

    val slotMetadataList: StateFlow<List<SlotMetadata>> = capabilityRegistry.slotMetadataList

    val extPluginStates: StateFlow<List<ExtensionPluginRegistry.PluginState>> =
        extensionRegistry.pluginStates

    val pendingRebuildStages: StateFlow<Set<String>> =
        (modelSelectionCoordinator?.pendingRebuildStages ?: flowOf(emptySet()))
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val totalImportedBytes: StateFlow<Long> = combine(_importedRecords, _textCompanions) { records, companions ->
        records.values.sumOf { it.totalBytes } + companions.sumOf { it.storageBytes }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, 0L)

    val managedSlots: StateFlow<List<ManagedSlotUiState>> =
        combine(slotMetadataList, _importedRecords) { slots, importedById ->
            buildManagedSlots(slots, importedById)
        }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            buildManagedSlots(slotMetadataList.value, emptyMap()),
        )

    init {
        if (resolvedEditionFeatures.showPluginManager && (modelPackageImporter != null || textCompanionLookup != null)) {
            viewModelScope.launch {
                operationMutex.withLock {
                    refreshImportedModelsLocked()
                    refreshTextCompanionsLocked()
                }
            }
        }
    }

    // ---- 核心功能状态看板（人脸聚类 / 语义识别 / 换脸）----

    data class CoreFeatureStatus(
        val featureId: String,
        val displayName: String,
        val icon: String,
        val description: String,
        val readiness: ModelReadiness,
        val modelDetail: String,
        val actionable: Boolean,
    )

    val coreFeatureStatuses: StateFlow<List<CoreFeatureStatus>> =
        combine(slotMetadataList, extPluginStates) { slots, extStates ->
            buildCoreFeatureStatuses(slots, extStates)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private fun buildCoreFeatureStatuses(
        slots: List<SlotMetadata>,
        extStates: List<ExtensionPluginRegistry.PluginState>,
    ): List<CoreFeatureStatus> {
        val faceSlot = slots.firstOrNull { it.slotId == ModelImportSpec.SLOT_FACE }
        val semanticSlot = slots.firstOrNull { it.slotId == ModelImportSpec.SLOT_SEMANTIC }

        val faceActive = faceSlot?.availableProviders
            ?.firstOrNull { it.providerId == faceSlot.activeProviderId }
        val faceReadiness = faceActive?.modelStatus ?: ModelReadiness.NOT_DOWNLOADED

        val semanticActive = semanticSlot?.availableProviders
            ?.firstOrNull { it.providerId == semanticSlot.activeProviderId }
        val semanticReadiness = semanticActive?.modelStatus ?: ModelReadiness.NOT_DOWNLOADED

        val semanticDetail = when {
            semanticActive == null -> "未配置"
            semanticActive.providerId == "builtin:eva02_clip" ->
                if (semanticReadiness == ModelReadiness.READY ||
                    semanticReadiness == ModelReadiness.ALWAYS_READY
                ) {
                    "EVA02-CLIP 已就绪"
                } else {
                    "语义模型加载中"
                }
            else -> semanticActive.displayName
        }

        val inswapperReady = extStates.any {
            it.pluginId == "plugin.inswapper" && it.isReady
        }
        val activeFaceProvider = capabilityRegistry.getActiveProvider<FaceProvider>(ModelImportSpec.SLOT_FACE)
        val faceSwapReadiness = when {
            inswapperReady &&
                activeFaceProvider?.embeddingDim == 512 &&
                activeFaceProvider.supportsFivePointLandmarks -> ModelReadiness.READY
            else -> ModelReadiness.ERROR
        }

        return listOf(
            CoreFeatureStatus(
                featureId = "face",
                displayName = "人脸聚类",
                icon = "🧑",
                description = "检测人脸并提取特征向量用于聚类",
                readiness = faceReadiness,
                modelDetail = faceActive?.displayName ?: "未配置",
                actionable = false,
            ),
            CoreFeatureStatus(
                featureId = "semantic",
                displayName = "语义识别",
                icon = "🔍",
                description = "EVA02-CLIP 跨模态语义嵌入，支持自然语言搜索",
                readiness = semanticReadiness,
                modelDetail = semanticDetail,
                actionable = false,
            ),
            CoreFeatureStatus(
                featureId = "face_swap",
                displayName = "换脸功能",
                icon = "🔄",
                description = "InSwapper 交互换脸；点击后按需加载，操作结束即释放",
                readiness = faceSwapReadiness,
                modelDetail = "inswapper_128.onnx（按需，不常驻）",
                actionable = true,
            ),
        )
    }

    data class FaceSwapExtensionUiState(
        val isReady: Boolean,
        val statusText: String,
        val detailText: String,
    )

    val faceSwapExtensionState: StateFlow<FaceSwapExtensionUiState> =
        combine(slotMetadataList, extPluginStates) { slots, extStates ->
            buildFaceSwapExtensionState(slots, extStates)
        }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            FaceSwapExtensionUiState(
                isReady = false,
                statusText = "按需加载",
                detailText = "InSwapper 按需加载换脸，操作结束自动释放内存",
            ),
        )

    private fun buildFaceSwapExtensionState(
        slots: List<SlotMetadata>,
        extStates: List<ExtensionPluginRegistry.PluginState>,
    ): FaceSwapExtensionUiState {
        val inswapperReady = extStates.any {
            it.pluginId == "plugin.inswapper" && it.isReady
        }
        val faceSlot = slots.firstOrNull { it.slotId == ModelImportSpec.SLOT_FACE }
        val activeFaceProvider = capabilityRegistry.getActiveProvider<FaceProvider>(ModelImportSpec.SLOT_FACE)
        val isCompatibleFaceModel = activeFaceProvider?.let {
            it.embeddingDim == 512 && it.supportsFivePointLandmarks
        } ?: false
        val isReady = inswapperReady && isCompatibleFaceModel
        val statusText = when {
            isReady -> "按需可用"
            !inswapperReady -> "组件未就绪"
            else -> "需兼容人脸模型"
        }
        val detailText = when {
            isReady -> "InSwapper 按需加载换脸，用完即释放内存"
            !inswapperReady -> "换脸核心组件暂未就绪"
            else -> {
                val activeName = faceSlot?.availableProviders
                    ?.firstOrNull { it.providerId == faceSlot.activeProviderId }
                    ?.displayName ?: "当前人脸模型"
                "$activeName 不支持 512 维 5 点特征，请切换兼容的人脸模型"
            }
        }
        return FaceSwapExtensionUiState(
            isReady = isReady,
            statusText = statusText,
            detailText = detailText,
        )
    }

    // ---- 4-Slot Model Management & SAF Import ----

    data class ManagedProviderUiState(
        val slotId: String,
        val providerId: String,
        val displayName: String,
        val providerType: ProviderType,
        val readiness: ModelReadiness,
        val isActive: Boolean,
        val isDefault: Boolean,
        val isImported: Boolean,
        val modelVersion: Int? = null,
        val storageBytes: Long? = null,
        val description: String? = null,
        val architectureFamily: String? = null,
    )

    data class ManagedSlotUiState(
        val slotId: String,
        val displayName: String,
        val description: String,
        val icon: String,
        val activeProviderId: String,
        val activeDisplayName: String,
        val activeProviderType: ProviderType,
        val activeReadiness: ModelReadiness,
        val isDefault: Boolean,
        val defaultProviderId: String?,
        val canFallbackToDefault: Boolean,
        val providers: List<ManagedProviderUiState>,
    ) {
        /** 已导入模型包数量（不含默认内置模型）。 */
        val importedCount: Int get() = providers.count { it.isImported }

        /** 是否存在多个可切换选项（仅导入外部模型包或存在非默认激活项时为 true）。 */
        val hasSelectableOptions: Boolean get() = providers.size > 1
    }

    sealed interface ModelImportUiState {
        data object Idle : ModelImportUiState
        data object Importing : ModelImportUiState
        data class Success(val record: ImportedModelRecord) : ModelImportUiState
        data class CompanionSuccess(val info: TextCompanionSpaceInfo) : ModelImportUiState
        data class Error(val message: String) : ModelImportUiState
    }

    private fun buildManagedSlots(
        slots: List<SlotMetadata>,
        importedById: Map<String, ImportedModelRecord>,
    ): List<ManagedSlotUiState> {
        if (!resolvedEditionFeatures.showPluginManager) return emptyList()
        val byId = slots.associateBy { it.slotId }
        return MANAGED_SLOT_ORDER.mapNotNull { slotId ->
            if (slotId !in ModelImportSpec.ALLOWED_SLOTS ||
                !resolvedEditionFeatures.allowsCapabilitySlot(slotId)
            ) {
                return@mapNotNull null
            }
            val slot = byId[slotId] ?: return@mapNotNull null
            val defaultId = capabilityRegistry.getDefaultProviderId(slotId)
            // 仅展示槽位默认内置模型与用户本地导入的模型包（以及兜底保留当前已激活项），
            // 隐藏未预置权重的历史占位与内部降级算法，避免界面出现“未预置模型/内置/内置模型”混淆。
            val providers = slot.availableProviders
                .filter { info ->
                    val isDefault = defaultId != null && info.providerId == defaultId
                    isDefault || info.providerType == ProviderType.IMPORTED || info.isActive
                }
                .map { info ->
                    val record = importedById[info.providerId]
                    ManagedProviderUiState(
                        slotId = slotId,
                        providerId = info.providerId,
                        displayName = info.displayName,
                        providerType = info.providerType,
                        readiness = info.modelStatus,
                        isActive = info.isActive,
                        isDefault = defaultId != null && info.providerId == defaultId,
                        isImported = info.providerType == ProviderType.IMPORTED,
                        modelVersion = record?.modelVersion,
                        storageBytes = record?.totalBytes,
                        description = record?.manifest?.description,
                        architectureFamily = record?.architectureFamily,
                    )
                }
                .sortedWith(
                    compareByDescending<ManagedProviderUiState> { it.isDefault }
                        .thenBy { it.displayName },
                )

            val activeProvider = providers.firstOrNull { it.isActive }
                ?: providers.firstOrNull { it.providerId == slot.activeProviderId }
            val isDefaultActive = defaultId != null && slot.activeProviderId == defaultId
            val canFallback = defaultId != null &&
                slot.activeProviderId != defaultId &&
                providers.any { it.providerId == defaultId }

            ManagedSlotUiState(
                slotId = slotId,
                displayName = slotDisplayTitle(slotId, slot.displayName),
                description = slot.description,
                icon = slot.icon,
                activeProviderId = slot.activeProviderId,
                activeDisplayName = activeProvider?.displayName ?: slot.activeProviderId.ifBlank { "未配置" },
                activeProviderType = activeProvider?.providerType ?: ProviderType.BUILTIN,
                activeReadiness = activeProvider?.readiness ?: ModelReadiness.NOT_DOWNLOADED,
                isDefault = isDefaultActive,
                defaultProviderId = defaultId,
                canFallbackToDefault = canFallback,
                providers = providers,
            )
        }
    }

    fun selectSlot(slotId: String) {
        if (slotId in ModelImportSpec.ALLOWED_SLOTS &&
            resolvedEditionFeatures.allowsCapabilitySlot(slotId)
        ) {
            _selectedSlotId.value = slotId
        }
    }

    fun refreshImportedModels() {
        if (!resolvedEditionFeatures.showPluginManager || modelPackageImporter == null) return
        viewModelScope.launch {
            operationMutex.withLock {
                refreshImportedModelsLocked()
            }
        }
    }

    fun refreshTextCompanions() {
        if (!resolvedEditionFeatures.showPluginManager || textCompanionLookup == null) return
        viewModelScope.launch {
            operationMutex.withLock {
                refreshTextCompanionsLocked()
            }
        }
    }

    private suspend fun refreshImportedModelsLocked() {
        val importer = modelPackageImporter
        if (!resolvedEditionFeatures.showPluginManager || importer == null) {
            _importedRecords.value = emptyMap()
            return
        }
        val records = withContext(ioDispatcher) {
            importer.listImportedModels()
        }
        _importedRecords.value = records.associateBy { it.providerId }
    }

    private suspend fun refreshTextCompanionsLocked() {
        val lookup = textCompanionLookup
        if (!resolvedEditionFeatures.showPluginManager || lookup == null) {
            _textCompanions.value = emptyList()
            return
        }
        val spaces = withContext(ioDispatcher) {
            lookup.activeCompanionSpaces().sortedBy { it.displayName.lowercase(Locale.ROOT) }
        }
        _textCompanions.value = spaces
    }

    fun importModelPackage(uri: Uri) {
        if (!resolvedEditionFeatures.showPluginManager) {
            val err = "当前版本未启用本地模型包导入功能"
            _importState.value = ModelImportUiState.Error(err)
            _message.value = err
            return
        }
        val coordinator = modelSelectionCoordinator
        val companionLookup = textCompanionLookup
        if (coordinator == null && companionLookup == null) {
            val err = "模型管理协调器未初始化，无法导入模型包"
            _importState.value = ModelImportUiState.Error(err)
            _message.value = err
            return
        }
        if (companionLookup == null) {
            val activeCoord = checkNotNull(coordinator)
            if (!_busyOperation.compareAndSet(expect = false, update = true)) return
            _importState.value = ModelImportUiState.Importing
            viewModelScope.launch {
                try {
                    operationMutex.withLock {
                        val result = activeCoord.importModelPackage(uri)
                        handleStandardImportResultLocked(result)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "模型包导入异常"
                    _importState.value = ModelImportUiState.Error(errMsg)
                    _message.value = "导入失败: $errMsg"
                } finally {
                    _busyOperation.value = false
                }
            }
            return
        }
        if (!_busyOperation.compareAndSet(expect = false, update = true)) return
        _importState.value = ModelImportUiState.Importing
        viewModelScope.launch {
            var tempZip: File? = null
            try {
                operationMutex.withLock {
                    tempZip = withContext(ioDispatcher) { copyUriToTempZip(uri) }
                    val archiveFile = checkNotNull(tempZip)
                    val isCompanion = withContext(ioDispatcher) { isTextCompanionArchive(archiveFile) }
                    if (isCompanion) {
                        val result = companionLookup.importCompanionZip(archiveFile)
                        handleCompanionImportResultLocked(result)
                    } else if (coordinator != null) {
                        val result = coordinator.importModelPackageFromZipFile(archiveFile)
                        handleStandardImportResultLocked(result)
                    } else {
                        val err = "模型管理协调器未初始化，无法导入该模型包"
                        _importState.value = ModelImportUiState.Error(err)
                        _message.value = err
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val errMsg = e.message?.takeIf { it.isNotBlank() } ?: "模型包导入异常"
                _importState.value = ModelImportUiState.Error(errMsg)
                _message.value = "导入失败: $errMsg"
            } finally {
                runCatching { tempZip?.delete() }
                _busyOperation.value = false
            }
        }
    }

    fun deleteTextCompanion(spaceId: String) {
        if (!resolvedEditionFeatures.showPluginManager) {
            _message.value = "当前版本未启用模型管理功能"
            return
        }
        val companionLookup = textCompanionLookup
        if (companionLookup == null) {
            _message.value = "文本伴侣管理未就绪，无法删除"
            return
        }
        val target = _textCompanions.value.firstOrNull { it.spaceId == spaceId }
        val displayName = target?.displayName ?: spaceId
        val freedText = target?.storageBytes?.takeIf { it > 0L }
            ?.let { "（释放 ${formatStorageBytes(it)}）" }
            .orEmpty()

        launchGuardedOperation {
            val removed = withContext(ioDispatcher) {
                companionLookup.removeCompanionSpace(spaceId)
            }
            refreshTextCompanionsLocked()
            _message.value = if (removed) {
                "已删除文本伴侣「$displayName」$freedText"
            } else {
                "未找到文本伴侣「$displayName」"
            }
        }
    }

    private suspend fun handleStandardImportResultLocked(result: Result<ImportedModelRecord>) {
        result.fold(
            onSuccess = { record ->
                refreshImportedModelsLocked()
                _selectedSlotId.value = record.slotId
                _importState.value = ModelImportUiState.Success(record)
                _message.value =
                    "已导入「${record.displayName}」至${slotDisplayTitle(record.slotId, record.slotId)}（可按需手动切换启用）"
            },
            onFailure = { error ->
                refreshImportedModelsLocked()
                val errMsg = error.message?.takeIf { it.isNotBlank() } ?: "模型包导入校验失败"
                _importState.value = ModelImportUiState.Error(errMsg)
                _message.value = "导入失败: $errMsg"
            },
        )
    }

    private suspend fun handleCompanionImportResultLocked(result: Result<TextCompanionSpaceInfo>) {
        result.fold(
            onSuccess = { info ->
                refreshTextCompanionsLocked()
                _importState.value = ModelImportUiState.CompanionSuccess(info)
                _message.value = "已导入文本伴侣「${info.displayName}」（可用于电脑伴侣库语义搜索）"
            },
            onFailure = { error ->
                refreshTextCompanionsLocked()
                val errMsg = error.message?.takeIf { it.isNotBlank() } ?: "文本伴侣包校验失败"
                _importState.value = ModelImportUiState.Error(errMsg)
                _message.value = "导入失败: $errMsg"
            },
        )
    }

    private fun copyUriToTempZip(uri: Uri): File {
        val stream = try {
            appContext.contentResolver.openInputStream(uri)
                ?: throw ModelImportException("无法通过 SAF 打开文件流: $uri")
        } catch (e: ModelImportException) {
            throw e
        } catch (e: Exception) {
            throw ModelImportException("无法读取所选模型文件: ${e.message}", e)
        }
        val tmpDir = File(appContext.codeCacheDir, "plugin_import_tmp").apply { mkdirs() }
        val tmpFile = File(tmpDir, "import_${UUID.randomUUID()}.zip")
        try {
            stream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(32 * 1024)
                    var copied = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        copied += n
                        if (copied > ZipModelSecurityValidator.DEFAULT_MAX_ARCHIVE_BYTES) {
                            throw ModelImportException("模型压缩包超出最大体积限制 (${ZipModelSecurityValidator.DEFAULT_MAX_ARCHIVE_BYTES} B)")
                        }
                        output.write(buf, 0, n)
                    }
                    output.flush()
                }
            }
            if (!tmpFile.isFile || tmpFile.length() <= 0L) {
                throw ModelImportException("模型压缩包为空")
            }
            return tmpFile
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
    }

    private fun isTextCompanionArchive(zipFile: File): Boolean =
        runCatching {
            ZipFile(zipFile).use { zip ->
                val manifestEntry = zip.getEntry("manifest.json") ?: return false
                val bytes = zip.getInputStream(manifestEntry).use { input ->
                    val buf = ByteArray(minOf(256 * 1024, ZipModelSecurityValidator.DEFAULT_MAX_MANIFEST_BYTES.toInt()))
                    var total = 0
                    while (total < buf.size) {
                        val n = input.read(buf, total, buf.size - total)
                        if (n <= 0) break
                        total += n
                    }
                    buf.copyOf(total)
                }
                val json = JSONObject(String(bytes, StandardCharsets.UTF_8))
                json.optString("slotId").trim() == ModelImportSpec.SLOT_SEMANTIC &&
                    json.optString("mode").trim() == ModelImportSpec.MODE_TEXT_ONLY_COMPANION
            }
        }.getOrDefault(false)

    fun activateProvider(slotId: String, providerId: String) {
        switchProvider(slotId, providerId)
    }

    fun switchProvider(slotId: String, providerId: String) {
        if (!resolvedEditionFeatures.showPluginManager) {
            _message.value = "当前版本未启用模型管理功能"
            return
        }
        if (slotId !in ModelImportSpec.ALLOWED_SLOTS ||
            !resolvedEditionFeatures.allowsCapabilitySlot(slotId)
        ) {
            _message.value = "当前版本不支持管理槽位: $slotId"
            return
        }
        val coordinator = modelSelectionCoordinator
        if (coordinator == null) {
            val success = capabilityRegistry.activateProvider(slotId, providerId)
            _message.value = if (success) {
                "已切换至: ${getProviderDisplayName(slotId, providerId)}"
            } else {
                "切换失败: Provider 不存在于槽位 $slotId"
            }
            return
        }
        launchGuardedOperation {
            val result = coordinator.switchActiveProvider(slotId, providerId)
            result.fold(
                onSuccess = { outcome ->
                    if (outcome.affectedStages.isNotEmpty() || pendingRebuildStages.value.isNotEmpty()) {
                        _rebuildBannerPulse.value = _rebuildBannerPulse.value + 1L
                    }
                    val name = getProviderDisplayName(slotId, outcome.activeProviderId)
                    _message.value = if (!outcome.changed) {
                        "当前已启用: $name"
                    } else {
                        val stagesText = formatStageLabels(outcome.affectedStages)
                        if (stagesText.isNotEmpty()) {
                            "已切换至「$name」，建议手动重建: $stagesText"
                        } else {
                            "已切换至: $name"
                        }
                    }
                },
                onFailure = { error ->
                    _message.value = "切换失败: ${error.message ?: "未知错误"}"
                },
            )
        }
    }

    fun fallbackToDefault(slotId: String) {
        if (!resolvedEditionFeatures.showPluginManager) {
            _message.value = "当前版本未启用模型管理功能"
            return
        }
        if (slotId !in ModelImportSpec.ALLOWED_SLOTS ||
            !resolvedEditionFeatures.allowsCapabilitySlot(slotId)
        ) {
            _message.value = "当前版本不支持管理槽位: $slotId"
            return
        }
        val coordinator = modelSelectionCoordinator
        if (coordinator == null) {
            val defaultId = capabilityRegistry.getDefaultProviderId(slotId)
            if (defaultId != null && capabilityRegistry.activateProvider(slotId, defaultId)) {
                _message.value = "已恢复默认: ${getProviderDisplayName(slotId, defaultId)}"
            } else {
                _message.value = "恢复默认失败: 未配置默认模型"
            }
            return
        }
        launchGuardedOperation {
            val result = coordinator.fallbackToDefaultProvider(slotId)
            result.fold(
                onSuccess = { outcome ->
                    if (outcome.affectedStages.isNotEmpty() || pendingRebuildStages.value.isNotEmpty()) {
                        _rebuildBannerPulse.value = _rebuildBannerPulse.value + 1L
                    }
                    val name = getProviderDisplayName(slotId, outcome.activeProviderId)
                    _message.value = if (!outcome.changed) {
                        "当前已使用默认内置模型: $name"
                    } else {
                        val stagesText = formatStageLabels(outcome.affectedStages)
                        if (stagesText.isNotEmpty()) {
                            "已恢复默认「$name」，建议手动重建: $stagesText"
                        } else {
                            "已恢复默认「$name」"
                        }
                    }
                },
                onFailure = { error ->
                    _message.value = "恢复默认失败: ${error.message ?: "未知错误"}"
                },
            )
        }
    }

    fun deleteImportedModel(slotId: String, providerId: String) {
        if (!resolvedEditionFeatures.showPluginManager) {
            _message.value = "当前版本未启用模型管理功能"
            return
        }
        if (slotId !in ModelImportSpec.ALLOWED_SLOTS ||
            !resolvedEditionFeatures.allowsCapabilitySlot(slotId)
        ) {
            _message.value = "当前版本不支持管理槽位: $slotId"
            return
        }
        if (capabilityRegistry.getProviderType(slotId, providerId) != ProviderType.IMPORTED) {
            _message.value = "仅允许删除本地已导入的模型包"
            return
        }
        val coordinator = modelSelectionCoordinator
        if (coordinator == null) {
            _message.value = "模型管理协调器未初始化，无法删除模型"
            return
        }
        val recordBefore = _importedRecords.value[providerId]
        val displayName = recordBefore?.displayName ?: getProviderDisplayName(slotId, providerId)
        val freedText = recordBefore?.totalBytes?.let { "（释放 ${formatStorageBytes(it)}）" }.orEmpty()

        launchGuardedOperation {
            val result = coordinator.deleteImportedModelAndFallback(slotId, providerId)
            result.fold(
                onSuccess = { outcome ->
                    refreshImportedModelsLocked()
                    if (outcome.affectedStages.isNotEmpty() || pendingRebuildStages.value.isNotEmpty()) {
                        _rebuildBannerPulse.value = _rebuildBannerPulse.value + 1L
                    }
                    val fallbackName = getProviderDisplayName(slotId, outcome.activeProviderId)
                    _message.value = if (outcome.fellBackToDefault) {
                        "已删除「$displayName」$freedText，已自动回退至默认模型「$fallbackName」"
                    } else {
                        "已删除「$displayName」$freedText"
                    }
                },
                onFailure = { error ->
                    refreshImportedModelsLocked()
                    _message.value = "删除失败: ${error.message ?: "未知错误"}"
                },
            )
        }
    }

    fun dismissPendingRebuildStages() {
        if (!resolvedEditionFeatures.showPluginManager) return
        val coordinator = modelSelectionCoordinator ?: return
        viewModelScope.launch {
            coordinator.dismissPendingRebuildStages()
        }
    }

    fun clearPendingRebuildStage(stageId: String) {
        if (!resolvedEditionFeatures.showPluginManager) return
        val coordinator = modelSelectionCoordinator ?: return
        viewModelScope.launch {
            coordinator.clearPendingRebuildStage(stageId)
        }
    }

    fun clearImportState() {
        _importState.value = ModelImportUiState.Idle
    }

    fun clearMessage() {
        _message.value = null
    }

    private inline fun launchGuardedOperation(
        crossinline block: suspend () -> Unit,
    ) {
        if (!resolvedEditionFeatures.showPluginManager) {
            _message.value = "当前版本未启用模型管理功能"
            return
        }
        if (!_busyOperation.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                operationMutex.withLock {
                    block()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _message.value = "操作失败: ${e.message ?: "未知错误"}"
            } finally {
                _busyOperation.value = false
            }
        }
    }

    private fun getProviderDisplayName(slotId: String, providerId: String): String {
        val slotMeta = capabilityRegistry.slotMetadataList.value.find { it.slotId == slotId }
        return slotMeta?.availableProviders?.find { it.providerId == providerId }?.displayName
            ?: providerId
    }

    private fun formatStageLabels(stageIds: Set<String>): String =
        stageIds.map { stageDisplayName(it) }.distinct().joinToString("、")

    companion object {
        val MANAGED_SLOT_ORDER: List<String> = listOf(
            ModelImportSpec.SLOT_SEMANTIC,
            ModelImportSpec.SLOT_SCENE,
            ModelImportSpec.SLOT_FACE,
            ModelImportSpec.SLOT_OCR,
        )

        fun slotDisplayTitle(slotId: String, fallback: String = slotId): String = when (slotId) {
            ModelImportSpec.SLOT_SEMANTIC -> "语义检索"
            ModelImportSpec.SLOT_SCENE -> "场景识别"
            ModelImportSpec.SLOT_FACE -> "人脸识别与聚类"
            ModelImportSpec.SLOT_OCR -> "文字识别"
            else -> fallback
        }

        fun slotShortSummary(slotId: String): String = when (slotId) {
            ModelImportSpec.SLOT_SEMANTIC -> "自然语言搜图与相似推荐"
            ModelImportSpec.SLOT_SCENE -> "照片场景主题自动分类"
            ModelImportSpec.SLOT_FACE -> "人物检测与特征聚类"
            ModelImportSpec.SLOT_OCR -> "图片文字提取与检索"
            else -> ""
        }

        fun stageDisplayName(stageId: String): String = when (stageId) {
            AnalysisStage.STAGE_SEMANTIC -> "语义索引"
            AnalysisStage.STAGE_SCENE -> "场景识别"
            AnalysisStage.STAGE_FACE -> "人脸识别"
            AnalysisStage.STAGE_OCR -> "文字识别"
            AnalysisStage.STAGE_QUALITY -> "画质评估"
            else -> stageId
        }

        fun formatStorageBytes(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
            val gb = mb / 1024.0
            return String.format(Locale.US, "%.2f GB", gb)
        }
    }

    // ---- Factory ----

    class Factory(
        private val appContext: Context,
        private val database: AppDatabase,
        private val capabilityRegistry: CapabilityRegistryV2,
        private val extensionRegistry: ExtensionPluginRegistry,
        private val modelManager: com.renyxin.localalbum.core.plugin.model.ModelManager? = null,
        private val modelStorageManager: ModelStorageManager? = null,
        private val modelDownloadManager: ModelDownloadManagerV2? = null,
        private val modelCatalog: ModelCatalog? = null,
        private val modelSelectionCoordinator: ModelSelectionCoordinator? = null,
        private val modelPackageImporter: ModelPackageImporter? = null,
        private val editionFeatures: EditionFeatures? = null,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        private val textCompanionLookup: TextCompanionLookup? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(PluginViewModel::class.java)) {
                return PluginViewModel(
                    appContext = appContext,
                    database = database,
                    capabilityRegistry = capabilityRegistry,
                    extensionRegistry = extensionRegistry,
                    modelManager = modelManager,
                    modelStorageManager = modelStorageManager,
                    modelDownloadManager = modelDownloadManager,
                    modelCatalog = modelCatalog,
                    modelSelectionCoordinator = modelSelectionCoordinator,
                    modelPackageImporter = modelPackageImporter,
                    editionFeatures = editionFeatures,
                    ioDispatcher = ioDispatcher,
                    textCompanionLookup = textCompanionLookup,
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}

// ---- State Classes (kept for PluginViewModelStateTest compatibility) ----

/** 张量解析状态 */
sealed class TensorParseState {
    object Idle : TensorParseState()
    object Loading : TensorParseState()
    data class Success(val inputTensors: List<TensorSpec>, val outputTensors: List<TensorSpec>) : TensorParseState()
    data class Error(val message: String) : TensorParseState()
}

/** JSON 校验状态 */
sealed class JsonValidationState {
    object Idle : JsonValidationState()
    data class Valid(val manifest: PluginManifest) : JsonValidationState()
    data class Error(val message: String) : JsonValidationState()
}

/** 保存操作状态 */
sealed class SaveState {
    object Idle : SaveState()
    object Saving : SaveState()
    data class Success(val message: String) : SaveState()
    data class Error(val message: String) : SaveState()
}
