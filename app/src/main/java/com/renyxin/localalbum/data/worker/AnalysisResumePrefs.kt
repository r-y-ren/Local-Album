package com.renyxin.localalbum.data.worker

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Explicit user/import analysis admission and crash-resume marker.
 *
 * Scan-owned tasks derive admission from scan lifecycle state. Only explicit null-scanId work uses
 * this marker, so a later automatic scan cannot silently undo a user pause. Process death preserves
 * true; the final bounded user-task window or explicit cancellation clears it.
 */
object AnalysisResumePrefs {

    private const val PREFS_NAME = "analysis_resume"
    private const val KEY_PENDING = "analysis_pending"
    private const val KEY_USER_PAUSED = "analysis_user_paused"
    private const val KEY_CHARGING_ONLY = "analysis_charging_only"
    private const val KEY_PC_ONLY_AI_MODE = "analysis_pc_only_ai_mode"
    private const val KEY_FORCE_UNPLUGGED_UNTIL_MS = "analysis_force_unplugged_until_ms"

    /** 点击“立即在后台分析（忽略充电限制）”后的默认豁免窗口（2 小时）。 */
    const val DEFAULT_UNPLUGGED_OVERRIDE_MS = 2L * 60L * 60L * 1000L

    fun setPending(context: Context, pending: Boolean) {
        preferences(context)
            .edit()
            .putBoolean(KEY_PENDING, pending)
            .apply()
    }

    fun isPending(context: Context): Boolean =
        preferences(context).getBoolean(KEY_PENDING, false)

    fun setUserPaused(context: Context, paused: Boolean) {
        preferences(context)
            .edit()
            .putBoolean(KEY_USER_PAUSED, paused)
            .commit()
    }

    fun isUserPaused(context: Context): Boolean =
        preferences(context).getBoolean(KEY_USER_PAUSED, false)

    fun observeUserPaused(context: Context): Flow<Boolean> =
        observeBoolean(context, KEY_USER_PAUSED, defaultValue = false)

    /** 同步写入“仅充电时自动分析”开关，供 WorkManager 入队同步读取（默认 true）。 */
    fun setAnalyzeOnlyWhenCharging(context: Context, chargingOnly: Boolean) {
        preferences(context)
            .edit()
            .putBoolean(KEY_CHARGING_ONLY, chargingOnly)
            .apply()
    }

    fun isAnalyzeOnlyWhenCharging(context: Context): Boolean =
        preferences(context).getBoolean(KEY_CHARGING_ONLY, true)

    /** 开启后手机本地扫描仅做轻量入库与缩略图，跳过本机自动 AI 分析，交由电脑伴侣统一升级。 */
    fun setPcOnlyAiMode(context: Context, enabled: Boolean) {
        preferences(context)
            .edit()
            .putBoolean(KEY_PC_ONLY_AI_MODE, enabled)
            .commit()
    }

    fun isPcOnlyAiMode(context: Context): Boolean =
        preferences(context).getBoolean(KEY_PC_ONLY_AI_MODE, false)

    fun observePcOnlyAiMode(context: Context): Flow<Boolean> =
        observeBoolean(context, KEY_PC_ONLY_AI_MODE, defaultValue = false)

    private fun observeBoolean(
        context: Context,
        key: String,
        defaultValue: Boolean,
    ): Flow<Boolean> = callbackFlow {
        val prefs = preferences(context)
        trySend(prefs.getBoolean(key, defaultValue))
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, changedKey ->
            if (changedKey == key || changedKey == null) {
                trySend(sp.getBoolean(key, defaultValue))
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /** 用户手动要求立即分析时，允许在 [durationMs] 内跳过充电约束。 */
    fun grantUnpluggedRunOverride(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = DEFAULT_UNPLUGGED_OVERRIDE_MS,
    ) {
        preferences(context)
            .edit()
            .putLong(KEY_FORCE_UNPLUGGED_UNTIL_MS, nowMs + durationMs.coerceAtLeast(0L))
            .apply()
    }

    fun clearUnpluggedRunOverride(context: Context) {
        preferences(context)
            .edit()
            .remove(KEY_FORCE_UNPLUGGED_UNTIL_MS)
            .apply()
    }

    fun hasActiveUnpluggedOverride(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = preferences(context).getLong(KEY_FORCE_UNPLUGGED_UNTIL_MS, 0L) > nowMs

    /**
     * Durably publishes explicit user-work admission before its Room ownership transition commits.
     * A stale true marker is harmless when the database mutation later fails; the reverse ordering
     * could strand null-scan tasks after process death.
     */
    fun resumeUserWork(context: Context): Boolean =
        preferences(context)
            .edit()
            .putBoolean(KEY_USER_PAUSED, false)
            .putBoolean(KEY_PENDING, true)
            .commit()

    private fun preferences(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
