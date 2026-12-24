package com.renyxin.localalbum.core.plugin.modelimport.providers

import android.content.Context
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelRecord
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.edition.EditionFeatures

/**
 * 负责将本地已持久化校验通过的模型包按需懒加载形式注册到 [CapabilityRegistryV2]。
 *
 * - 严格门控：`!editionFeatures.showPluginManager`（`lite` 版）直接空操作返回；
 *   并跳过 `!editionFeatures.allowsCapabilitySlot(slotId)` 的任何槽位。
 * - 纯磁盘元数据扫描 + 构造懒加载 Provider 实例，绝不触碰 `NativeAiRuntime` / ONNX / TFLite，
 *   满足冷启动零原生加载约束。
 */
object ImportedProviderRegistryHelper {

    fun registerImportedProviders(
        context: Context,
        registry: CapabilityRegistryV2,
        storage: ImportedModelStorage = ImportedModelStorage(context.applicationContext),
        editionFeatures: EditionFeatures,
    ): Int {
        if (!editionFeatures.showPluginManager) return 0
        val records = storage.listImportedModels()
        var registeredCount = 0
        for (record in records) {
            if (!editionFeatures.allowsCapabilitySlot(record.slotId)) continue
            if (registerSingleRecord(context, registry, record, editionFeatures)) {
                registeredCount++
            }
        }
        return registeredCount
    }

    fun registerSingleRecord(
        context: Context,
        registry: CapabilityRegistryV2,
        record: ImportedModelRecord,
        editionFeatures: EditionFeatures,
    ): Boolean {
        if (!editionFeatures.showPluginManager) return false
        if (!editionFeatures.allowsCapabilitySlot(record.slotId)) return false
        if (record.manifest.mode == ModelImportSpec.MODE_TEXT_ONLY_COMPANION) return false
        val provider = createProviderForRecord(context, record) ?: return false
        registry.registerProvider(
            slotId = record.slotId,
            providerId = record.providerId,
            provider = provider,
            isDefault = false,
            providerType = ProviderType.IMPORTED,
        )
        registry.registerProviderModelIds(record.slotId, record.providerId, emptyList())
        return true
    }

    fun createProviderForRecord(
        context: Context,
        record: ImportedModelRecord,
    ): Any? = when (record.slotId) {
        ModelImportSpec.SLOT_SEMANTIC -> {
            if (record.manifest.mode == ModelImportSpec.MODE_TEXT_ONLY_COMPANION) {
                null
            } else {
                ImportedClipSemanticProvider(context, record)
            }
        }
        ModelImportSpec.SLOT_SCENE -> {
            if (record.manifest.architectureFamily == ModelImportSpec.ARCH_MULTILABEL_TAGGER_ONNX) {
                ImportedMultilabelTaggerSceneProvider(context, record)
            } else {
                ImportedImageClassifierSceneProvider(context, record)
            }
        }
        ModelImportSpec.SLOT_FACE -> ImportedScrfdArcFaceProvider(context, record)
        ModelImportSpec.SLOT_OCR -> ImportedPpOcrDbCtcProvider(context, record)
        else -> null
    }
}
