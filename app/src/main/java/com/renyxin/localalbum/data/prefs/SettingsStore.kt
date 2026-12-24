package com.renyxin.localalbum.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "local_album_settings"
)

/**
 * 持久化用户设置（DataStore Preferences）。
 *  - 扫描根目录列表、忽略目录名规则
 *  - 主题模式 (0=System, 1=Light, 2=Dark)
 *  - 扫描与 AI 识别进度 UI 是否显示
 *  - 首次引导是否已完成
 *
 * 各 Flow 属性与 [com.renyxin.localalbum.data.repo.SettingsRepository.state] 的嵌套
 * combine 分组（ScanAndBasicSettings / AiRawSettings / MiscSettings）按字段一一对应；
 * 新增设置项时需同步：本类 Flow + KEY + setter + Repository 对应中间数据类，
 * 全部为类型安全命名解构，无下标对应关系。
 */
class SettingsStore internal constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.settingsDataStore)

    /** 扫描根目录绝对路径列表（去重、尾部 `/` 修剪，输出按字典序排序）。默认空列表 = 使用默认扫描策略。 */
    val scanRoots: Flow<List<String>> = store.data.map { prefs ->
        prefs[KEY_SCAN_ROOTS]?.toList()?.sorted() ?: emptyList()
    }

    /** 忽略的目录名规则列表（按目录名精确/模式匹配，输出按字典序排序）。默认空列表。 */
    val ignoreDirNames: Flow<List<String>> = store.data.map { prefs ->
        prefs[KEY_IGNORE_DIRS]?.toList()?.sorted() ?: emptyList()
    }

    /** 主题模式：0=跟随系统（默认），1=浅色，2=深色。写入时 coerceIn(0, 2)。 */
    val themeMode: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_THEME_MODE] ?: 0
    }

    /** 分析调度模式: 0=自动, 1=稳定, 2=均衡, 3=性能 */
    val analysisSchedulingMode: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_ANALYSIS_SCHEDULING_MODE] ?: 0
    }

    /** 人脸聚类严格度：0=宽松，1=标准（默认），2=严格。写入时 coerceIn(0, 2)。 */
    val faceGroupingStrictness: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_FACE_GROUPING_STRICTNESS] ?: 1
    }

    /** 人脸最小成组人数：少于该值的簇不展示为分组。默认 2，范围 1..5。 */
    val faceMinimumGroupSize: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_FACE_MINIMUM_GROUP_SIZE] ?: 2
    }

    /** OCR 分析范围：0=所有媒体，1=仅截图和文档（默认），2=关闭。写入时 coerceIn(0, 2)。 */
    val ocrAnalysisScope: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_OCR_ANALYSIS_SCOPE] ?: 1
    }

    /** 非真人照片（插画/漫画/文档/截图）是否跳过 InsightFace 人脸识别。默认 true。 */
    val skipNonPhotoFaceDetection: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SKIP_NON_PHOTO_FACE_DETECTION] ?: true
    }

    /** 后台 AI 分析是否默认仅在充电时自动执行（降低日常使用发热与耗电）。默认 true。 */
    val analyzeOnlyWhenCharging: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_ANALYZE_ONLY_WHEN_CHARGING] ?: true
    }

    /** 语义搜索严格度：0=宽松，1=标准（默认），2=严格。写入时 coerceIn(0, 2)。 */
    val semanticSearchStrictness: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_SEMANTIC_SEARCH_STRICTNESS] ?: 1
    }

    /** 语义搜索返回结果数上限。默认 50，范围 20..100。 */
    val semanticSearchResultCount: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_SEMANTIC_SEARCH_RESULT_COUNT] ?: 50
    }

    /** 推荐偏好：0..4 枚举索引（由 RecommendationPreference.fromPersistedValue 解码）。默认 0。 */
    val recommendationPreference: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_RECOMMENDATION_PREFERENCE] ?: 0
    }

    /** 二维象限推荐偏好 X 轴（-1 贴合品味 .. +1 探索冷门）；null 表示尚未显式设置。 */
    val recommendationTasteExploreX: Flow<Float?> = store.data.map { prefs ->
        prefs[KEY_RECOMMENDATION_TASTE_EXPLORE_X]
    }

    /** 二维象限推荐偏好 Y 轴（-1 多元混搭 .. +1 风格聚焦）；null 表示尚未显式设置。 */
    val recommendationVarietyFocusY: Flow<Float?> = store.data.map { prefs ->
        prefs[KEY_RECOMMENDATION_VARIETY_FOCUS_Y]
    }

    /** 精选推荐默认屏蔽截图/文档/白板等实用图。默认 true。 */
    val recommendationHideUtilityMedia: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_RECOMMENDATION_HIDE_UTILITY_MEDIA] ?: true
    }

    /** 精选探索媒体类型筛选：0=ALL, 1=PHOTO, 2=VIDEO。默认 0。 */
    val recommendationMediaFilter: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_RECOMMENDATION_MEDIA_FILTER] ?: 0
    }

    /** 首次引导是否已完成。默认 false（未完成时 OnboardingScreen 接管首屏）。 */
    val onboardingCompleted: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_ONBOARDING_COMPLETED] ?: false
    }

    /** 扫描目录树时是否显示含 .nomedia 的目录。默认 false（遵循 .nomedia 约定跳过）。 */
    val showNomediaDirectories: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SHOW_NOMEDIA] ?: false
    }

    /** 跨 DataStore/Room 提交窗口的持久重放标记；成功写入流水线控制面后才确认清除。 */
    val pendingScanScopeChangeReason: Flow<String?> = store.data.map { prefs ->
        prefs[KEY_PENDING_SCAN_SCOPE_CHANGE]
    }

    /** 默认保持现有行为：显示扫描与 AI 识别进度 UI。 */
    val showAnalysisProgressUi: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_SHOW_ANALYSIS_PROGRESS_UI] ?: true
    }

    /** 相册排序模式: 0=名称, 1=日期, 2=大小, 3=数量 */
    val albumSortMode: Flow<Int> = store.data.map { prefs ->
        prefs[KEY_ALBUM_SORT] ?: 0
    }

    /** 手势引导是否已展示过（仅首次安装后展示一次） */
    val gestureGuideShown: Flow<Boolean> = store.data.map { prefs ->
        prefs[KEY_GESTURE_GUIDE_SHOWN] ?: false
    }

    /** 照片页顶部快捷入口顺序（始终包含全部规范 key）。 */
    val quickAccessOrder: Flow<List<String>> = store.data.map { prefs ->
        normalizeQuickAccessOrder(
            prefs[KEY_QUICK_ACCESS_ORDER]?.split(",")?.map { it.trim() }.orEmpty(),
        )
    }

    /** 各能力槽位（semantic/scene/face/ocr）持久化的激活 Provider ID 映射。 */
    val activeProviderIds: Flow<Map<String, String>> = store.data.map { prefs ->
        buildMap {
            prefs[KEY_ACTIVE_PROVIDER_SEMANTIC]?.takeIf { it.isNotBlank() }?.let { put("semantic", it) }
            prefs[KEY_ACTIVE_PROVIDER_SCENE]?.takeIf { it.isNotBlank() }?.let { put("scene", it) }
            prefs[KEY_ACTIVE_PROVIDER_FACE]?.takeIf { it.isNotBlank() }?.let { put("face", it) }
            prefs[KEY_ACTIVE_PROVIDER_OCR]?.takeIf { it.isNotBlank() }?.let { put("ocr", it) }
        }
    }

    fun activeProviderId(slotId: String): Flow<String?> = activeProviderIds.map { it[slotId] }

    /** 切换或回退模型后待用户手动触发重建的分析阶段 ID 集合（不会自动入队）。 */
    val pendingRebuildStages: Flow<Set<String>> = store.data.map { prefs ->
        prefs[KEY_PENDING_REBUILD_STAGES]?.filterTo(linkedSetOf()) { it.isNotBlank() } ?: emptySet()
    }

    suspend fun getActiveProviderIdsSnapshot(): Map<String, String> = activeProviderIds.first()

    suspend fun setActiveProviderId(slotId: String, providerId: String?) {
        val key = activeProviderKey(slotId) ?: return
        store.edit { prefs ->
            if (providerId.isNullOrBlank()) {
                prefs.remove(key)
            } else {
                prefs[key] = providerId
            }
        }
    }

    suspend fun addPendingRebuildStages(stageIds: Collection<String>) {
        val clean = stageIds.filter { it.isNotBlank() }
        if (clean.isEmpty()) return
        store.edit { prefs ->
            val current = prefs[KEY_PENDING_REBUILD_STAGES] ?: emptySet()
            prefs[KEY_PENDING_REBUILD_STAGES] = current + clean
        }
    }

    suspend fun clearPendingRebuildStage(stageId: String) {
        if (stageId.isBlank()) return
        store.edit { prefs ->
            val current = prefs[KEY_PENDING_REBUILD_STAGES] ?: return@edit
            if (stageId in current) {
                val remaining = current - stageId
                if (remaining.isEmpty()) {
                    prefs.remove(KEY_PENDING_REBUILD_STAGES)
                } else {
                    prefs[KEY_PENDING_REBUILD_STAGES] = remaining
                }
            }
        }
    }

    suspend fun clearAllPendingRebuildStages() {
        store.edit { prefs ->
            prefs.remove(KEY_PENDING_REBUILD_STAGES)
        }
    }

    suspend fun setShowNomediaDirectories(show: Boolean): Boolean {
        var changed = false
        store.edit { prefs ->
            if ((prefs[KEY_SHOW_NOMEDIA] ?: false) != show) {
                prefs[KEY_SHOW_NOMEDIA] = show
                prefs[KEY_PENDING_SCAN_SCOPE_CHANGE] = "nomedia_policy_changed"
                changed = true
            }
        }
        return changed
    }

    suspend fun setShowAnalysisProgressUi(show: Boolean) {
        store.edit { prefs ->
            prefs[KEY_SHOW_ANALYSIS_PROGRESS_UI] = show
        }
    }

    suspend fun setRecommendationQuadrant(x: Float, y: Float) {
        val cx = if (x.isFinite()) x.coerceIn(-1f, 1f) else 0f
        val cy = if (y.isFinite()) y.coerceIn(-1f, 1f) else 0f
        store.edit { prefs ->
            prefs[KEY_RECOMMENDATION_TASTE_EXPLORE_X] = cx
            prefs[KEY_RECOMMENDATION_VARIETY_FOCUS_Y] = cy
        }
    }

    suspend fun setRecommendationHideUtilityMedia(hide: Boolean) {
        store.edit { prefs ->
            prefs[KEY_RECOMMENDATION_HIDE_UTILITY_MEDIA] = hide
        }
    }

    suspend fun setRecommendationMediaFilter(filter: Int) {
        store.edit { prefs ->
            prefs[KEY_RECOMMENDATION_MEDIA_FILTER] = filter.coerceIn(0, 2)
        }
    }

    suspend fun setAlbumSortMode(mode: Int) {
        store.edit { prefs ->
            prefs[KEY_ALBUM_SORT] = mode.coerceIn(0, 3)
        }
    }

    suspend fun setThemeMode(mode: Int) {
        store.edit { prefs ->
            prefs[KEY_THEME_MODE] = mode.coerceIn(0, 2)
        }
    }

    suspend fun setAnalysisSchedulingMode(mode: Int) {
        store.edit { prefs ->
            prefs[KEY_ANALYSIS_SCHEDULING_MODE] = mode.coerceIn(0, 3)
        }
    }

    suspend fun setAnalyzeOnlyWhenCharging(onlyWhenCharging: Boolean) {
        store.edit { prefs ->
            prefs[KEY_ANALYZE_ONLY_WHEN_CHARGING] = onlyWhenCharging
        }
    }

    suspend fun setAiAnalysisPreferences(
        faceGroupingStrictness: Int,
        faceMinimumGroupSize: Int,
        ocrAnalysisScope: Int,
        semanticSearchStrictness: Int,
        semanticSearchResultCount: Int,
        recommendationPreference: Int,
        skipNonPhotoFaceDetection: Boolean = true,
    ) {
        store.edit { prefs ->
            prefs[KEY_FACE_GROUPING_STRICTNESS] = faceGroupingStrictness.coerceIn(0, 2)
            prefs[KEY_FACE_MINIMUM_GROUP_SIZE] = faceMinimumGroupSize.coerceIn(1, 5)
            prefs[KEY_OCR_ANALYSIS_SCOPE] = ocrAnalysisScope.coerceIn(0, 2)
            prefs[KEY_SEMANTIC_SEARCH_STRICTNESS] = semanticSearchStrictness.coerceIn(0, 2)
            prefs[KEY_SEMANTIC_SEARCH_RESULT_COUNT] = semanticSearchResultCount.coerceIn(20, 100)
            prefs[KEY_RECOMMENDATION_PREFERENCE] = recommendationPreference.coerceIn(0, 4)
            prefs[KEY_SKIP_NON_PHOTO_FACE_DETECTION] = skipNonPhotoFaceDetection
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        store.edit { prefs ->
            prefs[KEY_ONBOARDING_COMPLETED] = completed
        }
    }

    suspend fun setGestureGuideShown(shown: Boolean) {
        store.edit { prefs ->
            prefs[KEY_GESTURE_GUIDE_SHOWN] = shown
        }
    }

    suspend fun setQuickAccessOrder(order: List<String>) {
        val normalized = normalizeQuickAccessOrder(order)
        store.edit { prefs ->
            prefs[KEY_QUICK_ACCESS_ORDER] = normalized.joinToString(",")
        }
    }

    suspend fun addScanRoot(path: String): Boolean {
        val normalized = path.trimEnd('/')
        var changed = false
        store.edit { prefs ->
            val current = prefs[KEY_SCAN_ROOTS] ?: emptySet()
            if (normalized !in current) {
                prefs[KEY_SCAN_ROOTS] = current + normalized
                prefs[KEY_PENDING_SCAN_SCOPE_CHANGE] = "scan_root_added"
                changed = true
            }
        }
        return changed
    }

    suspend fun removeScanRoot(path: String): Boolean {
        val normalized = path.trimEnd('/')
        var changed = false
        store.edit { prefs ->
            val current = prefs[KEY_SCAN_ROOTS] ?: emptySet()
            if (normalized in current) {
                prefs[KEY_SCAN_ROOTS] = current - normalized
                prefs[KEY_PENDING_SCAN_SCOPE_CHANGE] = "scan_root_removed"
                changed = true
            }
        }
        return changed
    }

    suspend fun addIgnoreDir(name: String): Boolean {
        val normalized = name.trim()
        var changed = false
        store.edit { prefs ->
            val current = prefs[KEY_IGNORE_DIRS] ?: emptySet()
            if (normalized !in current) {
                prefs[KEY_IGNORE_DIRS] = current + normalized
                prefs[KEY_PENDING_SCAN_SCOPE_CHANGE] = "ignore_rule_added"
                changed = true
            }
        }
        return changed
    }

    suspend fun removeIgnoreDir(name: String): Boolean {
        val normalized = name.trim()
        var changed = false
        store.edit { prefs ->
            val current = prefs[KEY_IGNORE_DIRS] ?: emptySet()
            if (normalized in current) {
                prefs[KEY_IGNORE_DIRS] = current - normalized
                prefs[KEY_PENDING_SCAN_SCOPE_CHANGE] = "ignore_rule_removed"
                changed = true
            }
        }
        return changed
    }

    suspend fun acknowledgeScanScopeChange(reason: String) {
        store.edit { prefs ->
            if (prefs[KEY_PENDING_SCAN_SCOPE_CHANGE] == reason) {
                prefs.remove(KEY_PENDING_SCAN_SCOPE_CHANGE)
            }
        }
    }

    companion object {
        const val QUICK_ACCESS_FAVORITES = "favorites"
        const val QUICK_ACCESS_RECOMMENDATIONS = "recommendations"
        const val QUICK_ACCESS_DUPLICATE = "duplicate"
        const val QUICK_ACCESS_EDITION_PRIMARY = "edition-primary"
        const val QUICK_ACCESS_SEARCH = "search"

        val DEFAULT_QUICK_ACCESS_ORDER: List<String> = listOf(
            QUICK_ACCESS_FAVORITES,
            QUICK_ACCESS_RECOMMENDATIONS,
            QUICK_ACCESS_DUPLICATE,
            QUICK_ACCESS_EDITION_PRIMARY,
            QUICK_ACCESS_SEARCH,
        )

        private val VALID_QUICK_ACCESS_KEYS = DEFAULT_QUICK_ACCESS_ORDER.toSet()

        fun normalizeQuickAccessOrder(raw: List<String>): List<String> {
            val result = ArrayList<String>(DEFAULT_QUICK_ACCESS_ORDER.size)
            val seen = HashSet<String>(DEFAULT_QUICK_ACCESS_ORDER.size)
            for (key in raw) {
                if (key in VALID_QUICK_ACCESS_KEYS && seen.add(key)) {
                    result.add(key)
                }
            }
            for (fallback in DEFAULT_QUICK_ACCESS_ORDER) {
                if (seen.add(fallback)) {
                    result.add(fallback)
                }
            }
            return result
        }

        fun reorderQuickAccessOrder(
            current: List<String>,
            fromIndex: Int,
            toIndex: Int,
        ): List<String> {
            if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) {
                return current
            }
            return current.toMutableList().apply {
                add(toIndex, removeAt(fromIndex))
            }
        }

        private val KEY_SCAN_ROOTS = stringSetPreferencesKey("scan_roots")
        private val KEY_IGNORE_DIRS = stringSetPreferencesKey("ignore_dirs")
        private val KEY_PENDING_SCAN_SCOPE_CHANGE = stringPreferencesKey("pending_scan_scope_change")
        private val KEY_THEME_MODE = intPreferencesKey("theme_mode")
        private val KEY_ANALYSIS_SCHEDULING_MODE = intPreferencesKey("analysis_scheduling_mode")
        private val KEY_FACE_GROUPING_STRICTNESS = intPreferencesKey("face_grouping_strictness")
        private val KEY_FACE_MINIMUM_GROUP_SIZE = intPreferencesKey("face_minimum_group_size")
        private val KEY_OCR_ANALYSIS_SCOPE = intPreferencesKey("ocr_analysis_scope")
        private val KEY_SKIP_NON_PHOTO_FACE_DETECTION = booleanPreferencesKey("skip_non_photo_face_detection")
        private val KEY_ANALYZE_ONLY_WHEN_CHARGING = booleanPreferencesKey("analyze_only_when_charging")
        private val KEY_SEMANTIC_SEARCH_STRICTNESS = intPreferencesKey("semantic_search_strictness")
        private val KEY_SEMANTIC_SEARCH_RESULT_COUNT = intPreferencesKey("semantic_search_result_count")
        private val KEY_RECOMMENDATION_PREFERENCE = intPreferencesKey("recommendation_preference")
        private val KEY_RECOMMENDATION_TASTE_EXPLORE_X = floatPreferencesKey("recommendation_taste_explore_x")
        private val KEY_RECOMMENDATION_VARIETY_FOCUS_Y = floatPreferencesKey("recommendation_variety_focus_y")
        private val KEY_RECOMMENDATION_HIDE_UTILITY_MEDIA = booleanPreferencesKey("recommendation_hide_utility_media")
        private val KEY_RECOMMENDATION_MEDIA_FILTER = intPreferencesKey("recommendation_media_filter")
        private val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        private val KEY_SHOW_NOMEDIA = booleanPreferencesKey("show_nomedia")
        private val KEY_SHOW_ANALYSIS_PROGRESS_UI = booleanPreferencesKey("show_analysis_progress_ui")
        private val KEY_ALBUM_SORT = intPreferencesKey("album_sort")
        private val KEY_GESTURE_GUIDE_SHOWN = booleanPreferencesKey("gesture_guide_shown")
        private val KEY_QUICK_ACCESS_ORDER = stringPreferencesKey("quick_access_order")
        private val KEY_ACTIVE_PROVIDER_SEMANTIC = stringPreferencesKey("active_provider_semantic")
        private val KEY_ACTIVE_PROVIDER_SCENE = stringPreferencesKey("active_provider_scene")
        private val KEY_ACTIVE_PROVIDER_FACE = stringPreferencesKey("active_provider_face")
        private val KEY_ACTIVE_PROVIDER_OCR = stringPreferencesKey("active_provider_ocr")
        private val KEY_PENDING_REBUILD_STAGES = stringSetPreferencesKey("pending_rebuild_stages")

        fun activeProviderKey(slotId: String): Preferences.Key<String>? = when (slotId) {
            "semantic" -> KEY_ACTIVE_PROVIDER_SEMANTIC
            "scene" -> KEY_ACTIVE_PROVIDER_SCENE
            "face" -> KEY_ACTIVE_PROVIDER_FACE
            "ocr" -> KEY_ACTIVE_PROVIDER_OCR
            else -> null
        }
    }
}