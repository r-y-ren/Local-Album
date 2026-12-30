package com.renyxin.localalbum.data.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.renyxin.localalbum.LocalAlbumApplication
import com.renyxin.localalbum.core.lan.LanMediaUpgradeClient
import com.renyxin.localalbum.core.model.MediaType
import com.renyxin.localalbum.data.prefs.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/**
 * `full`-only WorkManager worker that upgrades eligible local media (`syncTier != 'PC_HIGH'`)
 * over unmetered LAN Wi-Fi using [LanMediaUpgradeClient] and chains resumable batches via
 * [ExistingWorkPolicy.APPEND_OR_REPLACE].
 */
class LanUpgradeWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val serverBaseUrl = inputData.getString(KEY_SERVER_BASE_URL)?.trim()?.takeIf { it.isNotEmpty() }
            ?: loadSavedServerUrl(applicationContext)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return Result.failure(workDataOf(KEY_STATUS_MESSAGE to "请先填写电脑伴侣局域网地址"))

        val client = resolveClient(applicationContext)
            ?: return Result.failure(workDataOf(KEY_STATUS_MESSAGE to "当前版本不支持局域网 AI 升级"))
        val maxItems = inputData.getInt(KEY_MAX_ITEMS_PER_BATCH, DEFAULT_MAX_ITEMS_PER_BATCH)
            .coerceAtLeast(1)
        val runVlm = inputData.getBoolean(KEY_RUN_VLM, false)
        val requiresCharging = inputData.getBoolean(KEY_REQUIRES_CHARGING, false)
        val inputJobTotal = inputData.getInt(KEY_JOB_TOTAL, 0)
        val completedOffset = inputData.getInt(KEY_COMPLETED_OFFSET, 0)
        val failedOffset = inputData.getInt(KEY_FAILED_OFFSET, 0)
        val skippedCompanionSpaces = inputData.getStringArray(KEY_SKIPPED_COMPANION_SPACES)
            ?.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
            ?.toSet()
            ?: emptySet()
        val inputLastCompanionError = inputData.getString(KEY_LAST_COMPANION_ERROR)
            ?.trim()
            ?.takeIf(String::isNotEmpty)
        val pendingCounts = runCatching { client.queryPendingCounts() }.getOrNull()
        val effectiveTotal = maxOf(
            if (inputJobTotal > 0) inputJobTotal else (pendingCounts?.total ?: 0),
            completedOffset + (pendingCounts?.total ?: 0),
        )
        val jobImagesTotal = inputData.getInt(KEY_JOB_IMAGES_TOTAL, 0).let {
            if (it > 0) it else (pendingCounts?.images ?: 0)
        }
        val jobVideosTotal = inputData.getInt(KEY_JOB_VIDEOS_TOTAL, 0).let {
            if (it > 0) it else (pendingCounts?.videos ?: 0)
        }
        val deviceName = android.os.Build.MODEL?.trim()?.takeIf { it.isNotEmpty() } ?: "Android"

        val startMsg = if (effectiveTotal > 0 && completedOffset == 0) {
            "正在连接电脑伴侣（待处理 $effectiveTotal 项）…"
        } else if (effectiveTotal > 0) {
            "正在继续由电脑识别（$completedOffset/$effectiveTotal）…"
        } else {
            "正在连接电脑伴侣并升级本机索引…"
        }
        runCatching {
            setProgress(
                workDataOf(
                    KEY_STATUS_MESSAGE to startMsg,
                    KEY_PROGRESS_PERCENT to progressPercent(completedOffset, effectiveTotal),
                    KEY_COMPLETED_ITEMS to completedOffset,
                    KEY_TOTAL_ITEMS to effectiveTotal,
                    KEY_CURRENT_PHASE to "start",
                    KEY_UPGRADED_COUNT to completedOffset,
                    KEY_FAILED_COUNT to failedOffset,
                ),
            )
        }

        return try {
            // 将手机端忽略规则（正则 + .nomedia）尽力同步至电脑伴侣（失败不影响升级主流程）
            runCatching {
                val appSettings = (applicationContext as? LocalAlbumApplication)
                    ?.container
                    ?.settingsRepository
                    ?.state
                    ?.first()
                if (appSettings != null) {
                    client.syncIgnoreRulesBestEffort(
                        serverBaseUrl = serverBaseUrl,
                        ignorePatterns = appSettings.ignoreDirNames,
                        respectNomedia = !appSettings.showNomediaDirectories,
                    )
                } else {
                    val store = SettingsStore(applicationContext)
                    client.syncIgnoreRulesBestEffort(
                        serverBaseUrl = serverBaseUrl,
                        ignorePatterns = store.ignoreDirNames.first(),
                        respectNomedia = !store.showNomediaDirectories.first(),
                    )
                }
            }

            if (completedOffset == 0 && effectiveTotal > 0) {
                client.reportClientStatusBestEffort(
                    serverBaseUrl = serverBaseUrl,
                    payload = JSONObject().apply {
                        put("phase", "start")
                        put("deviceName", deviceName)
                        put("clientTotal", effectiveTotal)
                        put("clientImagesTotal", jobImagesTotal)
                        put("clientVideosTotal", jobVideosTotal)
                        put("phaseLabel", "开始手机 AI 升级（共 $effectiveTotal 项）")
                    },
                )
            }

            var lastCompanionReportMs = 0L
            val summary = coroutineScope {
                val statusChannel = Channel<JSONObject>(Channel.CONFLATED)
                val reporterJob = launch(Dispatchers.IO) {
                    for (payload in statusChannel) {
                        client.reportClientStatusBestEffort(serverBaseUrl, payload)
                    }
                }
                try {
                    client.upgradePendingBatch(
                        serverBaseUrl = serverBaseUrl,
                        maxItems = maxItems,
                        runVlm = runVlm,
                        skipCompanionSpaces = skippedCompanionSpaces,
                        shouldStop = { isStopped },
                        onCompanionProgress = { spaceId, bytesRead, totalBytes ->
                            val pct = if (totalBytes > 0L) {
                                ((bytesRead * 15L) / totalBytes).toInt().coerceIn(1, 15)
                            } else {
                                5
                            }
                            val readMb = bytesRead / (1024L * 1024L)
                            val totalMb = totalBytes / (1024L * 1024L)
                            val compMsg = if (totalBytes > 0L) {
                                "正在下载文本伴侣包 $readMb / $totalMb MB…"
                            } else {
                                "正在同步文本伴侣包 ($spaceId)…"
                            }
                            runCatching {
                                setProgressAsync(
                                    workDataOf(
                                        KEY_STATUS_MESSAGE to compMsg,
                                        KEY_PROGRESS_PERCENT to pct,
                                        KEY_CURRENT_PHASE to "sync_companion",
                                        KEY_COMPLETED_ITEMS to completedOffset,
                                        KEY_TOTAL_ITEMS to effectiveTotal,
                                        KEY_COMPANION_BYTES_READ to bytesRead,
                                        KEY_COMPANION_BYTES_TOTAL to totalBytes,
                                    ),
                                )
                            }
                            val now = System.currentTimeMillis()
                            if (now - lastCompanionReportMs >= 450L || (totalBytes > 0L && bytesRead >= totalBytes)) {
                                lastCompanionReportMs = now
                                statusChannel.trySend(
                                    JSONObject().apply {
                                        put("phase", "sync_companion")
                                        put("deviceName", deviceName)
                                        put("companionBytesRead", bytesRead)
                                        put("companionBytesTotal", totalBytes)
                                        put("clientTotal", effectiveTotal)
                                        put("clientImagesTotal", jobImagesTotal)
                                        put("clientVideosTotal", jobVideosTotal)
                                        put("phaseLabel", compMsg)
                                    },
                                )
                            }
                        },
                        onCompanionAlreadyCached = { spaceId ->
                            val cachedMsg = "手机端已存在伴侣包（${spaceId.take(16)}…），跳过下载"
                            runCatching {
                                setProgressAsync(
                                    workDataOf(
                                        KEY_STATUS_MESSAGE to cachedMsg,
                                        KEY_CURRENT_PHASE to "companion_cached",
                                        KEY_COMPLETED_ITEMS to completedOffset,
                                        KEY_TOTAL_ITEMS to effectiveTotal,
                                    ),
                                )
                            }
                            statusChannel.trySend(
                                JSONObject().apply {
                                    put("phase", "upgrading")
                                    put("deviceName", deviceName)
                                    put("clientTotal", effectiveTotal)
                                    put("phaseLabel", cachedMsg)
                                },
                            )
                        },
                        clientTotalHint = effectiveTotal,
                        completedOffset = completedOffset,
                        clientImagesTotalHint = jobImagesTotal,
                        clientVideosTotalHint = jobVideosTotal,
                        deviceName = deviceName,
                        onItemProgress = { attempted, batchTotal, upgraded, failed, mediaType ->
                            val kind = if (mediaType == MediaType.VIDEO) "视频" else "图片"
                            val overallDone = completedOffset + upgraded
                            val overallAttempted = completedOffset + attempted
                            val overallTotal = maxOf(effectiveTotal, batchTotal + completedOffset, overallAttempted)
                            val overallFailed = failedOffset + failed
                            val pct = progressPercent(overallDone, overallTotal).coerceIn(0, 99)
                            val failPart = if (overallFailed > 0) "，失败 $overallFailed" else ""
                            val msg = "正在由电脑识别$kind $overallAttempted/$overallTotal（已完成 $overallDone$failPart）…"
                            runCatching {
                                setProgress(
                                    workDataOf(
                                        KEY_STATUS_MESSAGE to msg,
                                        KEY_PROGRESS_PERCENT to pct,
                                        KEY_COMPLETED_ITEMS to overallDone,
                                        KEY_TOTAL_ITEMS to overallTotal,
                                        KEY_UPGRADED_COUNT to overallDone,
                                        KEY_FAILED_COUNT to overallFailed,
                                        KEY_CURRENT_PHASE to "upgrading",
                                    ),
                                )
                            }
                        },
                    )
                } finally {
                    statusChannel.close()
                    reporterJob.join()
                }
            }
            val finalDone = completedOffset + summary.upgradedCount
            val finalFailed = failedOffset + summary.failedCount
            val finalTotal = maxOf(effectiveTotal, finalDone + summary.skippedMissingCount)
            if (summary.failedCount > 0 && summary.upgradedCount == 0) {
                val failMsg = "升级失败：${summary.failedCount} 项未成功（请检查电脑伴侣服务与模型状态）"
                if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
                    runCatching {
                        setProgress(
                            workDataOf(
                                KEY_STATUS_MESSAGE to "$failMsg，准备重试…",
                                KEY_PROGRESS_PERCENT to progressPercent(finalDone, finalTotal),
                                KEY_COMPLETED_ITEMS to finalDone,
                                KEY_TOTAL_ITEMS to finalTotal,
                                KEY_CURRENT_PHASE to "upgrading",
                            ),
                        )
                    }
                    Result.retry()
                } else {
                    client.reportClientStatusBestEffort(
                        serverBaseUrl = serverBaseUrl,
                        payload = JSONObject().apply {
                            put("phase", "failed")
                            put("status", "failed")
                            put("deviceName", deviceName)
                            put("clientTotal", finalTotal)
                            put("clientCompleted", finalDone)
                            put("clientFailed", finalFailed)
                            put("phaseLabel", failMsg)
                        },
                    )
                    Result.failure(
                        workDataOf(
                            KEY_STATUS_MESSAGE to failMsg,
                            KEY_UPGRADED_COUNT to finalDone,
                            KEY_FAILED_COUNT to finalFailed,
                            KEY_SKIPPED_COUNT to summary.skippedMissingCount,
                            KEY_COMPLETED_ITEMS to finalDone,
                            KEY_TOTAL_ITEMS to finalTotal,
                        ),
                    )
                }
            } else {
                val hasNext = summary.hasMorePending && !isStopped &&
                    (summary.upgradedCount > 0 || summary.skippedMissingCount > 0)
                val nextCompletedOffset = completedOffset + summary.upgradedCount + summary.skippedMissingCount
                val mergedSkippedCompanions = (skippedCompanionSpaces + summary.failedCompanionSpaces).toList()
                val effectiveCompanionError = summary.lastCompanionError ?: inputLastCompanionError
                if (hasNext) {
                    if (summary.failedCompanionSpaces.isNotEmpty() && !summary.lastCompanionError.isNullOrBlank()) {
                        client.reportClientStatusBestEffort(
                            serverBaseUrl = serverBaseUrl,
                            payload = JSONObject().apply {
                                put("phase", "upgrading")
                                put("deviceName", deviceName)
                                put("clientTotal", finalTotal)
                                put("clientCompleted", finalDone)
                                put("clientFailed", finalFailed)
                                put("phaseLabel", "文本伴侣包注册失败（后续批次将跳过重下）：${summary.lastCompanionError}")
                            },
                        )
                    }
                    appendSuccessor(
                        context = applicationContext,
                        serverBaseUrl = serverBaseUrl,
                        requiresCharging = requiresCharging,
                        maxItemsPerBatch = maxItems,
                        runVlm = runVlm,
                        jobTotal = finalTotal,
                        completedOffset = nextCompletedOffset,
                        failedOffset = finalFailed,
                        jobImagesTotal = jobImagesTotal,
                        jobVideosTotal = jobVideosTotal,
                        skippedCompanionSpaces = mergedSkippedCompanions,
                        lastCompanionError = effectiveCompanionError,
                    )
                } else {
                    val compWarn = if (mergedSkippedCompanions.isNotEmpty() && !effectiveCompanionError.isNullOrBlank()) {
                        "；伴侣包同步失败：$effectiveCompanionError"
                    } else {
                        ""
                    }
                    val endPhase = when {
                        isStopped -> "cancelled"
                        mergedSkippedCompanions.isNotEmpty() && summary.totalAttempted == 0 -> "failed"
                        else -> "completed"
                    }
                    val endLabel = when {
                        isStopped -> "手机端已暂停升级（已完成 $finalDone/$finalTotal，已保存断点）"
                        summary.totalAttempted == 0 && completedOffset == 0 ->
                            "本机暂无待升级的媒体文件$compWarn"
                        else -> "手机端 AI 升级已完成（$finalDone/$finalTotal）$compWarn"
                    }
                    client.reportClientStatusBestEffort(
                        serverBaseUrl = serverBaseUrl,
                        payload = JSONObject().apply {
                            put("phase", endPhase)
                            put("status", endPhase)
                            put("deviceName", deviceName)
                            put("clientTotal", finalTotal)
                            put("clientCompleted", finalDone)
                            put("clientFailed", finalFailed)
                            put("phaseLabel", endLabel)
                        },
                    )
                }
                val compWarn = if (mergedSkippedCompanions.isNotEmpty() && !effectiveCompanionError.isNullOrBlank()) {
                    "（注意：文本伴侣包注册失败：$effectiveCompanionError）"
                } else {
                    ""
                }
                val doneMsg = when {
                    summary.totalAttempted == 0 && completedOffset == 0 ->
                        if (mergedSkippedCompanions.isNotEmpty() && !effectiveCompanionError.isNullOrBlank()) {
                            "文本伴侣包同步失败：$effectiveCompanionError"
                        } else {
                            "本机暂无待升级的媒体文件（已全部为最新或无本地媒体）"
                        }
                    hasNext -> "本批已升级 ${summary.upgradedCount} 项（总进度 $finalDone/$finalTotal），继续处理剩余媒体…"
                    else -> buildString {
                        append("升级完成：已升级 $finalDone 项")
                        if (summary.skippedMissingCount > 0) append("，跳过 ${summary.skippedMissingCount} 项")
                        if (finalFailed > 0) append("，失败 $finalFailed 项")
                        append(compWarn)
                    }
                }
                if (summary.totalAttempted == 0 && completedOffset == 0 &&
                    mergedSkippedCompanions.isNotEmpty() && !effectiveCompanionError.isNullOrBlank()
                ) {
                    Result.failure(workDataOf(KEY_STATUS_MESSAGE to doneMsg))
                } else {
                    Result.success(
                        workDataOf(
                            KEY_STATUS_MESSAGE to doneMsg,
                            KEY_UPGRADED_COUNT to finalDone,
                            KEY_FAILED_COUNT to finalFailed,
                            KEY_SKIPPED_COUNT to summary.skippedMissingCount,
                            KEY_PROGRESS_PERCENT to if (hasNext) progressPercent(finalDone, finalTotal) else 100,
                            KEY_COMPLETED_ITEMS to finalDone,
                            KEY_TOTAL_ITEMS to finalTotal,
                            KEY_CURRENT_PHASE to if (hasNext) "upgrading" else "completed",
                        ),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    client.reportClientStatusBestEffort(
                        serverBaseUrl = serverBaseUrl,
                        payload = JSONObject().apply {
                            put("phase", "cancelled")
                            put("status", "cancelled")
                            put("deviceName", deviceName)
                            put("phaseLabel", "手机端已暂停升级（已保存断点）")
                        },
                    )
                }
            }
            throw cancelled
        } catch (io: IOException) {
            android.util.Log.w("LanUpgradeWorker", "LAN upgrade IO error: ${io.message}", io)
            val errMsg = "网络通信失败：${io.message ?: io::class.java.simpleName}"
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
                runCatching { setProgress(workDataOf(KEY_STATUS_MESSAGE to "$errMsg，等待重试…")) }
                Result.retry()
            } else {
                client.reportClientStatusBestEffort(
                    serverBaseUrl = serverBaseUrl,
                    payload = JSONObject().apply {
                        put("phase", "failed")
                        put("status", "failed")
                        put("deviceName", deviceName)
                        put("phaseLabel", errMsg)
                    },
                )
                Result.failure(workDataOf(KEY_STATUS_MESSAGE to errMsg))
            }
        } catch (t: Throwable) {
            android.util.Log.w("LanUpgradeWorker", "LAN upgrade failed: ${t.message}", t)
            val errMsg = "升级失败：${t.message ?: t::class.java.simpleName}"
            client.reportClientStatusBestEffort(
                serverBaseUrl = serverBaseUrl,
                payload = JSONObject().apply {
                    put("phase", "failed")
                    put("status", "failed")
                    put("deviceName", deviceName)
                    put("phaseLabel", errMsg)
                },
            )
            Result.failure(
                workDataOf(KEY_STATUS_MESSAGE to errMsg),
            )
        }
    }

    private fun resolveClient(context: Context): LanMediaUpgradeClient? {
        testClientProvider?.invoke(context)?.let { return it }
        val app = context.applicationContext as? LocalAlbumApplication ?: return null
        return app.container.editionMediaUpgradeSupport as? LanMediaUpgradeClient
    }

    companion object {
        const val UNIQUE_WORK_NAME = "lan_full_media_upgrade"
        const val KEY_SERVER_BASE_URL = "server_base_url"
        const val KEY_MAX_ITEMS_PER_BATCH = "max_items_per_batch"
        const val KEY_RUN_VLM = "run_vlm"
        const val KEY_REQUIRES_CHARGING = "requires_charging"
        const val KEY_STATUS_MESSAGE = "status_message"
        const val KEY_UPGRADED_COUNT = "upgraded_count"
        const val KEY_FAILED_COUNT = "failed_count"
        const val KEY_SKIPPED_COUNT = "skipped_count"
        const val KEY_PROGRESS_PERCENT = "progress_percent"
        const val KEY_COMPLETED_ITEMS = "completed_items"
        const val KEY_TOTAL_ITEMS = "total_items"
        const val KEY_CURRENT_PHASE = "current_phase"
        const val KEY_COMPANION_BYTES_READ = "companion_bytes_read"
        const val KEY_COMPANION_BYTES_TOTAL = "companion_bytes_total"
        const val KEY_JOB_TOTAL = "job_total"
        const val KEY_COMPLETED_OFFSET = "completed_offset"
        const val KEY_FAILED_OFFSET = "failed_offset"
        const val KEY_JOB_IMAGES_TOTAL = "job_images_total"
        const val KEY_JOB_VIDEOS_TOTAL = "job_videos_total"
        const val KEY_SKIPPED_COMPANION_SPACES = "skipped_companion_spaces"
        const val KEY_LAST_COMPANION_ERROR = "last_companion_error"
        internal const val DEFAULT_MAX_ITEMS_PER_BATCH = 20

        private fun progressPercent(completed: Int, total: Int): Int {
            if (total <= 0) return 0
            return ((completed.toLong() * 100L) / total.toLong()).toInt().coerceIn(0, 100)
        }

        fun cancel(context: Context) {
            val app = context.applicationContext
            runCatching {
                ((app as? LocalAlbumApplication)?.container?.editionMediaUpgradeSupport as? LanMediaUpgradeClient)
                    ?.abortActiveRequests()
            }
            WorkManager.getInstance(app).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val PREFS_NAME = "lan_upgrade_prefs"
        private const val PREFS_KEY_SERVER_URL = "server_base_url"

        @Volatile
        internal var testClientProvider: ((Context) -> LanMediaUpgradeClient?)? = null

        fun loadSavedServerUrl(context: Context): String? =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREFS_KEY_SERVER_URL, null)

        fun saveServerUrl(context: Context, serverBaseUrl: String) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREFS_KEY_SERVER_URL, serverBaseUrl.trim())
                .apply()
        }

        fun enqueue(
            context: Context,
            serverBaseUrl: String,
            existingWorkPolicy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
            requiresCharging: Boolean = false,
            maxItemsPerBatch: Int = DEFAULT_MAX_ITEMS_PER_BATCH,
            runVlm: Boolean = true,
        ) {
            val trimmedUrl = serverBaseUrl.trim()
            if (trimmedUrl.isNotEmpty()) {
                saveServerUrl(context, trimmedUrl)
            }
            val request = buildRequest(
                serverBaseUrl = trimmedUrl,
                requiresCharging = requiresCharging,
                maxItemsPerBatch = maxItemsPerBatch,
                runVlm = runVlm,
            )
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                existingWorkPolicy,
                request,
            )
        }

        fun appendSuccessor(
            context: Context,
            serverBaseUrl: String,
            requiresCharging: Boolean = false,
            maxItemsPerBatch: Int = DEFAULT_MAX_ITEMS_PER_BATCH,
            runVlm: Boolean = true,
            jobTotal: Int = 0,
            completedOffset: Int = 0,
            failedOffset: Int = 0,
            jobImagesTotal: Int = 0,
            jobVideosTotal: Int = 0,
            skippedCompanionSpaces: List<String> = emptyList(),
            lastCompanionError: String? = null,
        ) {
            val request = buildRequest(
                serverBaseUrl = serverBaseUrl.trim(),
                requiresCharging = requiresCharging,
                maxItemsPerBatch = maxItemsPerBatch,
                runVlm = runVlm,
                jobTotal = jobTotal,
                completedOffset = completedOffset,
                failedOffset = failedOffset,
                jobImagesTotal = jobImagesTotal,
                jobVideosTotal = jobVideosTotal,
                skippedCompanionSpaces = skippedCompanionSpaces,
                lastCompanionError = lastCompanionError,
            )
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            )
        }

        private fun buildRequest(
            serverBaseUrl: String,
            requiresCharging: Boolean,
            maxItemsPerBatch: Int,
            runVlm: Boolean,
            jobTotal: Int = 0,
            completedOffset: Int = 0,
            failedOffset: Int = 0,
            jobImagesTotal: Int = 0,
            jobVideosTotal: Int = 0,
            skippedCompanionSpaces: List<String> = emptyList(),
            lastCompanionError: String? = null,
        ) = OneTimeWorkRequestBuilder<LanUpgradeWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresCharging(requiresCharging)
                    .build(),
            )
            .setInputData(
                workDataOf(
                    KEY_SERVER_BASE_URL to serverBaseUrl,
                    KEY_MAX_ITEMS_PER_BATCH to maxItemsPerBatch,
                    KEY_RUN_VLM to runVlm,
                    KEY_REQUIRES_CHARGING to requiresCharging,
                    KEY_JOB_TOTAL to jobTotal,
                    KEY_COMPLETED_OFFSET to completedOffset,
                    KEY_FAILED_OFFSET to failedOffset,
                    KEY_JOB_IMAGES_TOTAL to jobImagesTotal,
                    KEY_JOB_VIDEOS_TOTAL to jobVideosTotal,
                    KEY_SKIPPED_COMPANION_SPACES to skippedCompanionSpaces.toTypedArray(),
                    KEY_LAST_COMPANION_ERROR to (lastCompanionError ?: ""),
                ),
            )
            .build()
    }
}
