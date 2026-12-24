package com.renyxin.localalbum.data.repo

import com.renyxin.localalbum.core.analysis.AiAnalysisPreferences
import com.renyxin.localalbum.core.analysis.FaceGroupingStrictness
import com.renyxin.localalbum.core.analysis.OcrAnalysisScope
import com.renyxin.localalbum.core.analysis.RecommendationPreference
import com.renyxin.localalbum.core.analysis.SemanticSearchStrictness
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingMode
import com.renyxin.localalbum.core.recommendation.DiscoveryMediaFilter
import com.renyxin.localalbum.core.recommendation.RecommendationQuadrantPolicy
import com.renyxin.localalbum.data.prefs.SettingsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 对外统一的设置状态。
 */
data class SettingsState(
    val scanRoots: List<String>,
    val ignoreDirNames: List<String>,
    val themeMode: Int = 0,
    val analysisSchedulingMode: AnalysisSchedulingMode = AnalysisSchedulingMode.AUTO,
    val analyzeOnlyWhenCharging: Boolean = true,
    val aiAnalysisPreferences: AiAnalysisPreferences = AiAnalysisPreferences(),
    val onboardingCompleted: Boolean = false,
    val showNomediaDirectories: Boolean = false,
    val showAnalysisProgressUi: Boolean = true,
    /** 相册排序模式: 0=名称, 1=日期, 2=大小, 3=数量 */
    val albumSortMode: Int = 0,
    val recommendationTasteExploreX: Float = 0f,
    val recommendationVarietyFocusY: Float = 0f,
    val recommendationHideUtilityMedia: Boolean = true,
    val recommendationMediaFilter: DiscoveryMediaFilter = DiscoveryMediaFilter.ALL,
)

/** [SettingsRepository.state] 的中间层之一：扫描与基础显示设置（命名解构，字段与流一一对应）。 */
private data class ScanAndBasicSettings(
    val scanRoots: List<String>,
    val ignoreDirNames: List<String>,
    val themeMode: Int,
    val analysisSchedulingMode: AnalysisSchedulingMode,
    val onboardingCompleted: Boolean,
)

/** [SettingsRepository.state] 的中间层之一：AI 分析偏好的原始持久化值（推荐偏好单独在 [MiscSettings]）。 */
private data class AiRawSettings(
    val faceGroupingStrictness: Int,
    val faceMinimumGroupSize: Int,
    val ocrAnalysisScope: Int,
    val semanticSearchStrictness: Int,
    val semanticSearchResultCount: Int,
)

/** [SettingsRepository.state] 的中间层之一：推荐偏好与显示开关。 */
private data class MiscSettings(
    val recommendationPreference: Int,
    val showNomediaDirectories: Boolean,
    val showAnalysisProgressUi: Boolean,
    val albumSortMode: Int,
)

/** [SettingsRepository.state] 的中间层之一：功耗门控与智能跳过开关。 */
private data class PowerAndSmartSettings(
    val skipNonPhotoFaceDetection: Boolean,
    val analyzeOnlyWhenCharging: Boolean,
)

/** [SettingsRepository.state] 的中间层之一：二维象限探索推荐设置。 */
private data class DiscoveryPrefSettings(
    val rawX: Float?,
    val rawY: Float?,
    val hideUtilityMedia: Boolean,
    val mediaFilter: Int,
)

/**
 * 设置仓库：封装 [SettingsStore]，对外提供合并后的 [SettingsState] 流与增删操作。
 * 扫描域实际变化只提交持久“需要重建”提示；是否开始全库遍历仍由用户显式确认。
 */
class SettingsRepository(
    private val store: SettingsStore,
    private val onScanScopeChanged: suspend (reason: String) -> Unit,
) {
    private val scanScopeMutex = Mutex()

    val state: Flow<SettingsState> = combine(
        combine(
            store.scanRoots,
            store.ignoreDirNames,
            store.themeMode,
            store.analysisSchedulingMode,
            store.onboardingCompleted,
        ) { scanRoots, ignoreDirNames, themeMode, analysisSchedulingMode, onboardingCompleted ->
            ScanAndBasicSettings(
                scanRoots = scanRoots,
                ignoreDirNames = ignoreDirNames,
                themeMode = themeMode,
                analysisSchedulingMode = AnalysisSchedulingMode.fromPersistedValue(analysisSchedulingMode),
                onboardingCompleted = onboardingCompleted,
            )
        },
        combine(
            store.faceGroupingStrictness,
            store.faceMinimumGroupSize,
            store.ocrAnalysisScope,
            store.semanticSearchStrictness,
            store.semanticSearchResultCount,
        ) { faceGroupingStrictness, faceMinimumGroupSize, ocrAnalysisScope, semanticSearchStrictness, semanticSearchResultCount ->
            AiRawSettings(
                faceGroupingStrictness = faceGroupingStrictness,
                faceMinimumGroupSize = faceMinimumGroupSize,
                ocrAnalysisScope = ocrAnalysisScope,
                semanticSearchStrictness = semanticSearchStrictness,
                semanticSearchResultCount = semanticSearchResultCount,
            )
        },
        combine(
            store.recommendationPreference,
            store.showNomediaDirectories,
            store.showAnalysisProgressUi,
            store.albumSortMode,
        ) { recommendationPreference, showNomediaDirectories, showAnalysisProgressUi, albumSortMode ->
            MiscSettings(
                recommendationPreference = recommendationPreference,
                showNomediaDirectories = showNomediaDirectories,
                showAnalysisProgressUi = showAnalysisProgressUi,
                albumSortMode = albumSortMode,
            )
        },
        combine(
            store.skipNonPhotoFaceDetection,
            store.analyzeOnlyWhenCharging,
        ) { skipNonPhotoFaceDetection, analyzeOnlyWhenCharging ->
            PowerAndSmartSettings(
                skipNonPhotoFaceDetection = skipNonPhotoFaceDetection,
                analyzeOnlyWhenCharging = analyzeOnlyWhenCharging,
            )
        },
        combine(
            store.recommendationTasteExploreX,
            store.recommendationVarietyFocusY,
            store.recommendationHideUtilityMedia,
            store.recommendationMediaFilter,
        ) { rawX, rawY, hideUtilityMedia, mediaFilter ->
            DiscoveryPrefSettings(
                rawX = rawX,
                rawY = rawY,
                hideUtilityMedia = hideUtilityMedia,
                mediaFilter = mediaFilter,
            )
        },
    ) { basic, ai, misc, power, discovery ->
        val legacyRecPref = RecommendationPreference.fromPersistedValue(misc.recommendationPreference)
        val aiPreferences = AiAnalysisPreferences(
            faceGroupingStrictness = FaceGroupingStrictness.fromPersistedValue(ai.faceGroupingStrictness),
            faceMinimumGroupSize = ai.faceMinimumGroupSize,
            ocrAnalysisScope = OcrAnalysisScope.fromPersistedValue(ai.ocrAnalysisScope),
            semanticSearchStrictness = SemanticSearchStrictness.fromPersistedValue(ai.semanticSearchStrictness),
            semanticSearchResultCount = ai.semanticSearchResultCount,
            recommendationPreference = legacyRecPref,
            skipNonPhotoFaceDetection = power.skipNonPhotoFaceDetection,
        ).normalized()
        val (resolvedX, resolvedY) = if (discovery.rawX == null && discovery.rawY == null && legacyRecPref != RecommendationPreference.BALANCED) {
            RecommendationQuadrantPolicy.fromLegacyPreference(legacyRecPref)
        } else {
            (discovery.rawX ?: 0f).coerceIn(-1f, 1f) to (discovery.rawY ?: 0f).coerceIn(-1f, 1f)
        }
        SettingsState(
            scanRoots = basic.scanRoots,
            ignoreDirNames = basic.ignoreDirNames,
            themeMode = basic.themeMode,
            analysisSchedulingMode = basic.analysisSchedulingMode,
            analyzeOnlyWhenCharging = power.analyzeOnlyWhenCharging,
            aiAnalysisPreferences = aiPreferences,
            onboardingCompleted = basic.onboardingCompleted,
            showNomediaDirectories = misc.showNomediaDirectories,
            showAnalysisProgressUi = misc.showAnalysisProgressUi,
            albumSortMode = misc.albumSortMode,
            recommendationTasteExploreX = resolvedX,
            recommendationVarietyFocusY = resolvedY,
            recommendationHideUtilityMedia = discovery.hideUtilityMedia,
            recommendationMediaFilter = DiscoveryMediaFilter.fromPersistedValue(discovery.mediaFilter),
        )
    }

    val gestureGuideShown: Flow<Boolean> = store.gestureGuideShown
    val quickAccessOrder: Flow<List<String>> = store.quickAccessOrder
    val activeProviderIds: Flow<Map<String, String>> = store.activeProviderIds
    fun activeProviderId(slotId: String): Flow<String?> = store.activeProviderId(slotId)
    val pendingRebuildStages: Flow<Set<String>> = store.pendingRebuildStages

    suspend fun setThemeMode(mode: Int) = store.setThemeMode(mode)
    suspend fun setAnalysisSchedulingMode(mode: AnalysisSchedulingMode) =
        store.setAnalysisSchedulingMode(mode.persistedValue)
    suspend fun setAnalyzeOnlyWhenCharging(onlyWhenCharging: Boolean) =
        store.setAnalyzeOnlyWhenCharging(onlyWhenCharging)
    suspend fun setAiAnalysisPreferences(preferences: AiAnalysisPreferences) {
        val value = preferences.normalized()
        store.setAiAnalysisPreferences(
            value.faceGroupingStrictness.persistedValue,
            value.faceMinimumGroupSize,
            value.ocrAnalysisScope.persistedValue,
            value.semanticSearchStrictness.persistedValue,
            value.semanticSearchResultCount,
            value.recommendationPreference.persistedValue,
            value.skipNonPhotoFaceDetection,
        )
    }
    suspend fun setOnboardingCompleted(completed: Boolean) = store.setOnboardingCompleted(completed)

    // 作用域变更提交：DataStore 写在 scanScopeMutex 内序列化，协调器回调（可能携带
    // 分钟级的流水线收敛事务）在锁外执行——持锁回调会饿死 withStableScanSettings，
    // 使所有扫描在 5s 读取窗内反复超时（历史增量"一直加载"的触发链）。
    suspend fun addScanRoot(path: String) {
        val changed = scanScopeMutex.withLock { store.addScanRoot(path) }
        if (changed) submitScanScopeChange("scan_root_added")
    }

    suspend fun removeScanRoot(path: String) {
        val changed = scanScopeMutex.withLock { store.removeScanRoot(path) }
        if (changed) submitScanScopeChange("scan_root_removed")
    }

    suspend fun addIgnoreDir(name: String) {
        val changed = scanScopeMutex.withLock { store.addIgnoreDir(name) }
        if (changed) submitScanScopeChange("ignore_rule_added")
    }

    suspend fun removeIgnoreDir(name: String) {
        val changed = scanScopeMutex.withLock { store.removeIgnoreDir(name) }
        if (changed) submitScanScopeChange("ignore_rule_removed")
    }

    suspend fun setShowNomediaDirectories(show: Boolean) {
        val changed = scanScopeMutex.withLock { store.setShowNomediaDirectories(show) }
        if (changed) submitScanScopeChange("nomedia_policy_changed")
    }

    /** Replays the DataStore half of an interrupted DataStore -> Room scope-change commit. */
    suspend fun replayPendingScanScopeChange() {
        val pending = scanScopeMutex.withLock { store.pendingScanScopeChangeReason.first() }
        pending?.let { reason -> submitScanScopeChange(reason) }
    }

    /**
     * Linearization boundary shared with scope mutations. Callers may reserve a persistent scan run
     * inside [block], guaranteeing the returned settings cannot change between read and reservation.
     */
    suspend fun <T> withStableScanSettings(block: suspend (SettingsState) -> T): T =
        scanScopeMutex.withLock {
            block(state.first())
        }

    /**
     * 设置快照：只持锁读值即释放，供长时间任务（如 MediaStore 全量发现遍历）使用。
     * 这类任务若走 [withStableScanSettings]，分钟级的遍历会全程占住设置互斥，
     * 使扫描侧 5s 的设置读取窗反复超时（增量"一直加载"的触发链之一）。
     * 根集合在遍历期间被用户修改的竞态由下一次发现的增量收敛，无需持锁防护。
     */
    suspend fun stableScanSettingsSnapshot(): SettingsState = scanScopeMutex.withLock {
        state.first()
    }

    private suspend fun submitScanScopeChange(reason: String) {
        onScanScopeChanged(reason)
        // Conditional acknowledgement cannot erase a newer concurrent scope change.
        store.acknowledgeScanScopeChange(reason)
    }

    suspend fun setShowAnalysisProgressUi(show: Boolean) = store.setShowAnalysisProgressUi(show)
    suspend fun setRecommendationQuadrant(x: Float, y: Float) = store.setRecommendationQuadrant(x, y)
    suspend fun setRecommendationHideUtilityMedia(hide: Boolean) = store.setRecommendationHideUtilityMedia(hide)
    suspend fun setRecommendationMediaFilter(filter: DiscoveryMediaFilter) =
        store.setRecommendationMediaFilter(filter.persistedValue)
    suspend fun setAlbumSortMode(mode: Int) = store.setAlbumSortMode(mode)
    suspend fun setGestureGuideShown(shown: Boolean) = store.setGestureGuideShown(shown)
    suspend fun setQuickAccessOrder(order: List<String>) = store.setQuickAccessOrder(order)
    suspend fun getActiveProviderIdsSnapshot(): Map<String, String> = store.getActiveProviderIdsSnapshot()
    suspend fun setActiveProviderId(slotId: String, providerId: String?) =
        store.setActiveProviderId(slotId, providerId)
    suspend fun addPendingRebuildStages(stageIds: Collection<String>) =
        store.addPendingRebuildStages(stageIds)
    suspend fun clearPendingRebuildStage(stageId: String) =
        store.clearPendingRebuildStage(stageId)
    suspend fun clearAllPendingRebuildStages() = store.clearAllPendingRebuildStages()
}