package com.renyxin.localalbum.core.concurrent

import android.os.PowerManager

/**
 * 面向所有设备的 ONNX Runtime 线程调度策略。
 *
 * 原则：
 * - 单飞后台阶段（Semantic、OCR）按设备核心数、调度模式与实时温控弹性使用 2~4 核，
 *   避免 4~8+ 核设备长期仅用单核造成吞吐浪费；
 * - 双路文件并发阶段（Face：BALANCED/PERFORMANCE 下并发 2 会话、STABILITY 下 1 会话）
 *   总线程数控制在安全上限内（最多 2×2=4 核），不增加额外模型权重内存且不超订；
 * - 多线程会话统一关闭 `allow_spinning`，避免空闲自旋引发的额外发热与耗电；
 * - 绝不改动 XNNPACK 黑名单。
 */
object OnnxThreadPolicy {

    enum class WorkloadKind {
        /** 交互式单次推理（如换脸 InSwapper），优先降低用户等待时延。 */
        INTERACTIVE_SINGLE_SHOT,
        /** 单飞后台推理（如 EVA02-CLIP 视觉、PaddleOCR 检测/识别）。 */
        SINGLE_FLIGHT_BACKGROUND,
        /** 文件级双路并发后台推理（如 InsightFace 检测/识别）。 */
        CONCURRENT_PAIR_BACKGROUND,
        /** 轻量单次文本编码（如 CLIP text encoder）。 */
        LIGHTWEIGHT_TEXT,
    }

    fun workloadKindForModel(modelId: String): WorkloadKind? = when (modelId) {
        "model:inswapper" -> WorkloadKind.INTERACTIVE_SINGLE_SHOT
        "model:paddleocr_det",
        "model:paddleocr_rec",
        -> WorkloadKind.SINGLE_FLIGHT_BACKGROUND
        "model:insightface_det",
        "model:insightface_rec",
        -> WorkloadKind.CONCURRENT_PAIR_BACKGROUND
        else -> null
    }

    fun resolveForModel(
        modelId: String,
        logicalCpuCores: Int = Runtime.getRuntime().availableProcessors(),
        mode: AnalysisSchedulingMode = AnalysisSchedulingRuntime.profile.effectiveMode,
        thermalStatus: Int = ThermalGuard.currentStatus(),
    ): Int {
        val kind = workloadKindForModel(modelId) ?: return 1
        return resolve(kind, logicalCpuCores, mode, thermalStatus)
    }

    fun resolve(
        kind: WorkloadKind,
        logicalCpuCores: Int = Runtime.getRuntime().availableProcessors(),
        mode: AnalysisSchedulingMode = AnalysisSchedulingRuntime.profile.effectiveMode,
        thermalStatus: Int = ThermalGuard.currentStatus(),
    ): Int {
        val cores = logicalCpuCores.coerceAtLeast(1)
        return when (kind) {
            WorkloadKind.INTERACTIVE_SINGLE_SHOT ->
                minOf(4, (cores / 2).coerceAtLeast(2)).coerceAtMost(cores)

            WorkloadKind.LIGHTWEIGHT_TEXT ->
                minOf(2, cores)

            WorkloadKind.SINGLE_FLIGHT_BACKGROUND -> {
                if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return 1
                val base = when (mode) {
                    AnalysisSchedulingMode.STABILITY -> minOf(2, (cores / 2).coerceAtLeast(1))
                    AnalysisSchedulingMode.BALANCED -> minOf(3, (cores / 2).coerceAtLeast(2))
                    AnalysisSchedulingMode.PERFORMANCE,
                    AnalysisSchedulingMode.AUTO,
                    -> minOf(4, (cores / 2).coerceAtLeast(2))
                }.coerceAtMost(cores)
                if (thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT) {
                    val lightCap = if (mode == AnalysisSchedulingMode.STABILITY) 1 else 2
                    base.coerceAtMost(lightCap)
                } else {
                    base
                }
            }

            WorkloadKind.CONCURRENT_PAIR_BACKGROUND -> {
                if (thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT) return 1
                when (mode) {
                    // STABILITY 下 FaceStage 仅并发 1 路会话，凉机时单会话可用 2 核不超订
                    AnalysisSchedulingMode.STABILITY -> minOf(2, (cores / 2).coerceAtLeast(1)).coerceAtMost(cores)
                    // BALANCED/PERFORMANCE 下 FaceStage 并发 2 路会话：6+ 核设备 2×2=4 核，4 核设备 2×1=2 核
                    AnalysisSchedulingMode.BALANCED,
                    AnalysisSchedulingMode.PERFORMANCE,
                    AnalysisSchedulingMode.AUTO,
                    -> if (cores >= 6) 2 else 1
                }
            }
        }
    }
}
