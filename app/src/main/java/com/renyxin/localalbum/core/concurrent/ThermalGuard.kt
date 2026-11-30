package com.renyxin.localalbum.core.concurrent

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.delay

/**
 * 温控处置动作：在分析批次波次间实时决策降速、冷却休眠或暂停续跑。
 */
enum class ThermalAction {
    /** 正常执行，无额外限制。 */
    NORMAL,
    /** 轻度温升：缩短并发度并短暂让出 CPU。 */
    THROTTLE,
    /** 中度发热：每波推理后执行占空比休眠冷却。 */
    COOLDOWN_SLEEP,
    /** 严重发热及以上：优雅释放租约与模型，延迟降温后续跑，绝不记为文件失败。 */
    PAUSE_AND_DEFER,
}

/**
 * 主动温控暂停信号：由 [ParallelFileProcessor] 在波次边界抛出，
 * 经 [com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline] 透传给
 * [com.renyxin.localalbum.data.worker.AnalysisWorker]，触发释放模型并延迟降温续跑。
 */
class ThermalThrottlePauseException(
    val thermalStatus: Int,
    val cooldownSeconds: Long,
) : RuntimeException("Thermal protection pause: status=$thermalStatus, defer=${cooldownSeconds}s")

/** 单次温控评估快照。 */
data class ThermalDecision(
    val action: ThermalAction,
    val thermalStatus: Int,
    val cooldownDelayMs: Long = 0L,
    val deferSeconds: Long = 0L,
)

/**
 * 细粒度主动温控守卫。
 *
 * 与原先仅在 Worker 启动时（每 1000 张图）采样一次且从不休眠的静态策略不同，
 * 本守卫在每一波文件推理边界实时采样 `PowerManager.currentThermalStatus`：
 * - `THERMAL_STATUS_LIGHT` → 轻度降速让出（[LIGHT_COOLDOWN_MS]）；
 * - `THERMAL_STATUS_MODERATE` → 占空比冷却休眠（按模式 1.2s~3.0s）；
 * - `>= THERMAL_STATUS_SEVERE` → 立即暂停释放模型并延迟 180s 降温续跑。
 */
object ThermalGuard {
    private const val TAG = "ThermalGuard"

    const val LIGHT_COOLDOWN_MS = 400L
    const val MODERATE_COOLDOWN_PERFORMANCE_MS = 1_200L
    const val MODERATE_COOLDOWN_BALANCED_MS = 2_000L
    const val MODERATE_COOLDOWN_STABILITY_MS = 3_000L
    const val SEVERE_DEFER_SECONDS = 180L
    const val CRITICAL_DEFER_SECONDS = 300L

    /** 实时热状态采样源；Android 进程由 [bindContext] 注入，JVM 单测可直接替换。 */
    @Volatile
    var statusProvider: () -> Int = { PowerManager.THERMAL_STATUS_NONE }

    /** 休眠函数，便于单测无延迟验证占空比行为。 */
    @Volatile
    var sleeper: suspend (Long) -> Unit = { ms -> delay(ms) }

    /** 安全读取当前系统热状态档位（异常或非 Android 环境回退 NORMAL）。 */
    fun currentStatus(): Int = runCatching { statusProvider() }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)

    /** 绑定 Application Context 对应的 PowerManager 实时温度采样。 */
    fun bindContext(context: Context) {
        val appContext = context.applicationContext
        statusProvider = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                        ?.currentThermalStatus
                        ?: PowerManager.THERMAL_STATUS_NONE
                }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
            } else {
                PowerManager.THERMAL_STATUS_NONE
            }
        }
    }

    /** 纯函数评估：便于 JVM 单测完整覆盖各档位与调度模式组合。 */
    fun evaluate(
        thermalStatus: Int,
        mode: AnalysisSchedulingMode,
    ): ThermalDecision = when {
        thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL -> ThermalDecision(
            action = ThermalAction.PAUSE_AND_DEFER,
            thermalStatus = thermalStatus,
            deferSeconds = CRITICAL_DEFER_SECONDS,
        )
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> ThermalDecision(
            action = ThermalAction.PAUSE_AND_DEFER,
            thermalStatus = thermalStatus,
            deferSeconds = SEVERE_DEFER_SECONDS,
        )
        thermalStatus == PowerManager.THERMAL_STATUS_MODERATE -> ThermalDecision(
            action = ThermalAction.COOLDOWN_SLEEP,
            thermalStatus = thermalStatus,
            cooldownDelayMs = when (mode) {
                AnalysisSchedulingMode.PERFORMANCE -> MODERATE_COOLDOWN_PERFORMANCE_MS
                AnalysisSchedulingMode.BALANCED,
                AnalysisSchedulingMode.AUTO,
                -> MODERATE_COOLDOWN_BALANCED_MS
                AnalysisSchedulingMode.STABILITY -> MODERATE_COOLDOWN_STABILITY_MS
            },
        )
        thermalStatus == PowerManager.THERMAL_STATUS_LIGHT -> ThermalDecision(
            action = ThermalAction.THROTTLE,
            thermalStatus = thermalStatus,
            cooldownDelayMs = LIGHT_COOLDOWN_MS,
        )
        else -> ThermalDecision(
            action = ThermalAction.NORMAL,
            thermalStatus = thermalStatus,
        )
    }

    /** 根据当前热状态计算允许的并发度上限。 */
    fun adjustConcurrency(requestedConcurrency: Int, thermalStatus: Int = statusProvider()): Int {
        val safe = requestedConcurrency.coerceAtLeast(1)
        return when {
            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE -> 1
            thermalStatus == PowerManager.THERMAL_STATUS_LIGHT -> (safe / 2).coerceAtLeast(1)
            else -> safe
        }
    }

    /** 在每个推理波次开始前执行温控检查与必要的占空比冷却。 */
    suspend fun checkAndApplyBeforeWave(
        mode: AnalysisSchedulingMode = AnalysisSchedulingRuntime.profile.effectiveMode,
    ): ThermalDecision {
        val status = runCatching { statusProvider() }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        val decision = evaluate(status, mode)
        when (decision.action) {
            ThermalAction.PAUSE_AND_DEFER -> {
                Log.w(TAG, "检测到严重发热(status=$status)，主动暂停并延迟 ${decision.deferSeconds}s 降温")
                throw ThermalThrottlePauseException(status, decision.deferSeconds)
            }
            ThermalAction.COOLDOWN_SLEEP,
            ThermalAction.THROTTLE,
            -> {
                if (decision.cooldownDelayMs > 0L) {
                    sleeper(decision.cooldownDelayMs)
                }
            }
            ThermalAction.NORMAL -> Unit
        }
        return decision
    }
}
