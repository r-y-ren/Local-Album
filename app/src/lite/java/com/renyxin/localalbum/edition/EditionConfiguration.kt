package com.renyxin.localalbum.edition

import android.content.Context
import com.renyxin.localalbum.core.pipeline.LiteScanFeaturePolicy
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.plugin.modelimport.ByteBpeOnlySemanticTextTokenizerLoader
import com.renyxin.localalbum.core.plugin.modelimport.NoOpTextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.SemanticTextTokenizerLoader
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup
import com.renyxin.localalbum.core.search.KeywordSearchProfile
import com.renyxin.localalbum.data.db.dao.EmbeddingDao

/**
 * Lite 版 edition 配置（本文件仅存在于 lite 源集）。
 *
 * - [features]：lite 功能开关矩阵（裁剪槽位 face/scene/quality，无语义搜索与插件管理）；
 * - [registerEditionCapabilityProviders] / [enqueueFaceClusterMaintenance]：保持与 full 版
 *   相同的签名以便 AppContainer 统一调用，lite 下均为 no-op（参数标记 UNUSED_PARAMETER）。
 */
object EditionConfiguration {
    val features = EditionFeatures(
        editionId = "lite",
        scanFeaturePolicy = LiteScanFeaturePolicy,
        registeredCapabilitySlots = EditionFeatures.LITE_CAPABILITY_SLOTS,
        keywordSearchProfile = KeywordSearchProfile.LITE,
        showPeopleAlbums = false,
        enableSemanticSearch = false,
        showAiAnalysisPreferences = false,
        showPluginManager = false,
        showFaceSwap = true,
        allowFaceClusterMaintenance = false,
    )

    @Suppress("UNUSED_PARAMETER")
    fun registerEditionCapabilityProviders(
        registry: CapabilityRegistryV2,
        modelManager: ModelManager,
        appContext: Context,
        embeddingDao: EmbeddingDao? = null,
    ) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun enqueueFaceClusterMaintenance(context: Context) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun enqueueSemanticClusterMaintenance(context: Context) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun enqueueSemanticMaintenance(context: Context) = Unit

    @Suppress("UNUSED_PARAMETER")
    fun createTextCompanionLookup(appContext: Context): TextCompanionLookup =
        NoOpTextCompanionLookup

    fun createSemanticTextTokenizerLoader(): SemanticTextTokenizerLoader =
        ByteBpeOnlySemanticTextTokenizerLoader

    @Suppress("UNUSED_PARAMETER")
    fun createMobileFallbackRunner(
        appContext: Context,
        database: com.renyxin.localalbum.data.db.AppDatabase,
        storageBackendRegistry: com.renyxin.localalbum.core.storage.StorageBackendRegistry,
        capabilityRegistry: CapabilityRegistryV2,
        prefsStore: com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore,
        externalShareCache: com.renyxin.localalbum.core.storage.ExternalShareCache?,
        syncEngineSupplier: () -> com.renyxin.localalbum.core.portable.PortableSnapshotSyncEngine,
    ): com.renyxin.localalbum.core.portable.PortableMobileFallbackRunner? = null

    @Suppress("UNUSED_PARAMETER")
    fun createMediaUpgradeSupport(
        appContext: Context,
        database: com.renyxin.localalbum.data.db.AppDatabase,
        textCompanionLookup: TextCompanionLookup,
    ): Any? = null
}
