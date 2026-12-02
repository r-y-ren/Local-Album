package com.renyxin.localalbum.e2e.harness

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.util.Log
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.SuccessResult
import coil.transition.Transition
import com.renyxin.localalbum.core.plugin.FeatureSchema
import com.renyxin.localalbum.core.plugin.PluginContext
import com.renyxin.localalbum.core.plugin.PluginInput
import com.renyxin.localalbum.core.plugin.PluginLoader
import com.renyxin.localalbum.core.plugin.PluginManifest
import com.renyxin.localalbum.core.plugin.PluginOutput
import com.renyxin.localalbum.core.plugin.capability.AnchorCacheableSceneProvider
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.extension.OnDemandGenerativePlugin
import com.renyxin.localalbum.core.plugin.extension.OnDemandRuntimeState
import com.renyxin.localalbum.core.plugin.model.ModelManager
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportException
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.OnnxGraphInspector
import com.renyxin.localalbum.core.plugin.modelimport.TfliteModelInspector
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import org.tensorflow.lite.Interpreter
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

// ============================================================================
// 1. WorkManager OS-Boundary Test Harness
// ============================================================================

/**
 * Deterministic WorkManager test boundary using `WorkManagerTestInitHelper` + `SynchronousExecutor`
 * and a recording no-op `WorkerFactory`.
 *
 * Ensures production calls to `WorkManager.getInstance(context)` succeed without crashing or
 * casting `applicationContext as LocalAlbumApplication`, while letting E2E tests assert which
 * workers were enqueued by user actions.
 */
class RecordingWorkManagerHelper {

    data class EnqueuedWorkRecord(
        val workerClassName: String,
        val inputData: Map<String, Any?>,
        val enqueuedAtMs: Long,
    )

    private val _records = CopyOnWriteArrayList<EnqueuedWorkRecord>()
    val enqueuedWorkers: List<EnqueuedWorkRecord> get() = _records.toList()
    val enqueuedClassNames: List<String> get() = _records.map { it.workerClassName }

    fun hasEnqueued(simpleOrFqcn: String): Boolean =
        _records.any { it.workerClassName == simpleOrFqcn || it.workerClassName.endsWith(".$simpleOrFqcn") }

    /**
     * Queries the real `WorkManager` database for all [WorkInfo]s under [uniqueWorkName] —
     * catches constrained requests (such as `requiresCharging = true`) that `GreedyScheduler`
     * keeps in `ENQUEUED` state without invoking `WorkerFactory.createWorker`.
     */
    fun getWorkInfosForUniqueWork(context: Context, uniqueWorkName: String): List<WorkInfo> =
        runCatching {
            WorkManager.getInstance(context)
                .getWorkInfosForUniqueWork(uniqueWorkName)
                .get(2L, TimeUnit.SECONDS)
        }.getOrDefault(emptyList())

    fun getWorkInfosByTag(context: Context, tag: String): List<WorkInfo> =
        runCatching {
            WorkManager.getInstance(context)
                .getWorkInfosByTag(tag)
                .get(2L, TimeUnit.SECONDS)
        }.getOrDefault(emptyList())

    fun hasEnqueuedUniqueWork(context: Context, uniqueWorkName: String): Boolean =
        getWorkInfosForUniqueWork(context, uniqueWorkName).any { info ->
            info.state != WorkInfo.State.CANCELLED && info.state != WorkInfo.State.FAILED
        }

    fun hasPendingUniqueWork(context: Context, uniqueWorkName: String): Boolean =
        getWorkInfosForUniqueWork(context, uniqueWorkName).any { info -> !info.state.isFinished }

    fun clear() {
        _records.clear()
    }

    private val workerFactory = object : WorkerFactory() {
        override fun createWorker(
            appContext: Context,
            workerClassName: String,
            workerParameters: WorkerParameters,
        ): ListenableWorker {
            _records.add(
                EnqueuedWorkRecord(
                    workerClassName = workerClassName,
                    inputData = workerParameters.inputData.keyValueMap.toMap(),
                    enqueuedAtMs = System.currentTimeMillis(),
                ),
            )
            return RecordingNoOpWorker(appContext, workerParameters)
        }
    }

    fun install(context: Context) {
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(Log.ERROR)
            .setExecutor(SynchronousExecutor())
            .setTaskExecutor(SynchronousExecutor())
            .setWorkerFactory(workerFactory)
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    fun close(context: Context) {
        runCatching {
            WorkManager.getInstance(context).cancelAllWork().result.get(2L, TimeUnit.SECONDS)
        }
        runCatching {
            WorkManagerTestInitHelper.closeWorkDatabase()
        }
        clear()
    }

    private class RecordingNoOpWorker(
        appContext: Context,
        params: WorkerParameters,
    ) : Worker(appContext, params) {
        override fun doWork(): Result = Result.success()
    }
}

// ============================================================================
// 1b. ActivityResultRegistry OS-Boundary Test Double (SAF & System Delete Pickers)
// ============================================================================

/**
 * Deterministic [ActivityResultRegistry] test double for Android SAF / MediaStore system pickers
 * (`CreateDocument`, `OpenDocument`, `OpenDocumentTree`, `StartIntentSenderForResult`).
 *
 * Wired into `SimulatedUserAppHarness.mountApp(...)` via `LocalActivityResultRegistryOwner` so
 * real Compose buttons in `BackupRestoreSection`, `TrashScreen`, and `FaceSwapScreen` dispatch
 * deterministic results without launching external system picker Activities.
 */
class TestActivityResultRegistry : ActivityResultRegistry() {

    data class LaunchRecord(
        val requestCode: Int,
        val contractClass: Class<*>,
        val input: Any?,
        val dispatchedResult: Any?,
        val deferred: Boolean,
    )

    private data class PendingDispatch(
        val requestCode: Int,
        val result: Any?,
    )

    private val lock = Any()
    private val createDocumentQueue = ArrayDeque<Uri?>()
    private val openDocumentQueue = ArrayDeque<Uri?>()
    private val openDocumentTreeQueue = ArrayDeque<Uri?>()
    private val intentSenderQueue = ArrayDeque<ActivityResult>()
    private val customQueues = mutableMapOf<Class<*>, ArrayDeque<Any?>>()
    private val customHandlers = mutableMapOf<Class<*>, (Any?) -> Any?>()
    private val pendingDispatches = ArrayDeque<PendingDispatch>()

    private val _launches = CopyOnWriteArrayList<LaunchRecord>()
    val launches: List<LaunchRecord> get() = _launches.toList()

    /**
     * When `true`, [onLaunch] queues the dispatch instead of firing synchronously so tests can
     * inspect in-flight UI states (e.g., pending Trash deletion spinner) before calling
     * [dispatchNextPending] or [dispatchAllPending].
     */
    @Volatile
    var deferDispatch: Boolean = false

    fun enqueueCreateDocumentResult(uri: Uri?) {
        synchronized(lock) { createDocumentQueue.addLast(uri) }
    }

    fun enqueueOpenDocumentResult(uri: Uri?) {
        synchronized(lock) { openDocumentQueue.addLast(uri) }
    }

    fun enqueueOpenDocumentTreeResult(uri: Uri?) {
        synchronized(lock) { openDocumentTreeQueue.addLast(uri) }
    }

    fun enqueueIntentSenderResult(result: ActivityResult) {
        synchronized(lock) { intentSenderQueue.addLast(result) }
    }

    fun enqueueIntentSenderResult(resultCode: Int, data: Intent? = null) {
        enqueueIntentSenderResult(ActivityResult(resultCode, data))
    }

    fun <C : ActivityResultContract<*, O>, O> enqueueResult(contractClass: Class<C>, result: O) {
        synchronized(lock) {
            customQueues.getOrPut(contractClass) { ArrayDeque() }.addLast(result)
        }
    }

    fun <C : ActivityResultContract<I, O>, I, O> setHandler(
        contractClass: Class<C>,
        handler: (I) -> O,
    ) {
        synchronized(lock) {
            @Suppress("UNCHECKED_CAST")
            customHandlers[contractClass] = { input -> handler(input as I) }
        }
    }

    fun hasPendingDispatches(): Boolean = synchronized(lock) { pendingDispatches.isNotEmpty() }

    fun dispatchNextPending(): Boolean {
        val next = synchronized(lock) { pendingDispatches.removeFirstOrNull() } ?: return false
        dispatchResult(next.requestCode, next.result)
        return true
    }

    fun dispatchAllPending(): Int {
        var count = 0
        while (dispatchNextPending()) {
            count++
        }
        return count
    }

    fun clear() {
        synchronized(lock) {
            createDocumentQueue.clear()
            openDocumentQueue.clear()
            openDocumentTreeQueue.clear()
            intentSenderQueue.clear()
            customQueues.clear()
            customHandlers.clear()
            pendingDispatches.clear()
        }
        _launches.clear()
    }

    @Suppress("UNCHECKED_CAST")
    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        val result: Any? = synchronized(lock) {
            val customQueue = customQueues[contract.javaClass]
            when {
                customQueue != null && customQueue.isNotEmpty() -> customQueue.removeFirst()
                customHandlers.containsKey(contract.javaClass) -> customHandlers[contract.javaClass]?.invoke(input)
                contract is ActivityResultContracts.CreateDocument ->
                    if (createDocumentQueue.isNotEmpty()) createDocumentQueue.removeFirst() else null
                contract is ActivityResultContracts.OpenDocument ->
                    if (openDocumentQueue.isNotEmpty()) openDocumentQueue.removeFirst() else null
                contract is ActivityResultContracts.OpenDocumentTree ->
                    if (openDocumentTreeQueue.isNotEmpty()) openDocumentTreeQueue.removeFirst() else null
                contract is ActivityResultContracts.StartIntentSenderForResult ->
                    if (intentSenderQueue.isNotEmpty()) {
                        intentSenderQueue.removeFirst()
                    } else {
                        ActivityResult(Activity.RESULT_CANCELED, null)
                    }
                else -> null
            }
        }
        val deferred = deferDispatch
        _launches.add(
            LaunchRecord(
                requestCode = requestCode,
                contractClass = contract.javaClass,
                input = input,
                dispatchedResult = result,
                deferred = deferred,
            ),
        )
        if (deferred) {
            synchronized(lock) {
                pendingDispatches.addLast(PendingDispatch(requestCode, result))
            }
        } else {
            dispatchResult(requestCode, result as O)
        }
    }
}

class TestActivityResultRegistryOwner(
    override val activityResultRegistry: TestActivityResultRegistry = TestActivityResultRegistry(),
) : ActivityResultRegistryOwner

// ============================================================================
// 2. Coil 2 Deterministic Real-File Magic-Byte ImageLoader
// ============================================================================

/**
 * Deterministic Coil 2 (`io.coil-kt:coil-compose:2.7.0`) test `ImageLoader`.
 *
 * - Disables memory/disk caches and crossfade animations to prevent cross-test leaks and flaky
 *   100ms transitions.
 * - Faithfully inspects `Uri.path` (preserving `#`/`?` truncation behavior so H9 URI bugs are
 *   accurately caught instead of hidden!).
 * - Verifies the target file actually exists on disk and starts with valid PNG, JPEG, WebP, GIF,
 *   or MP4 (`ftyp`) magic bytes; returns [SuccessResult] with `DataSource.MEMORY` for valid files
 *   and [ErrorResult] for missing/corrupted/truncated files (preserving `FailedTasksScreen`
 *   `"无法显示"` / `"文件损坏"` fidelity).
 */
class TestCoilImageLoader(
    private val context: Context,
) {
    private val _requestedModels = CopyOnWriteArrayList<Any>()
    val requestedModels: List<Any> get() = _requestedModels.toList()

    private val _succeededPaths = CopyOnWriteArrayList<String>()
    val succeededPaths: List<String> get() = _succeededPaths.toList()

    private val _failedPaths = CopyOnWriteArrayList<String>()
    val failedPaths: List<String> get() = _failedPaths.toList()

    private val _failedModels = CopyOnWriteArrayList<Any>()
    val failedModels: List<Any> get() = _failedModels.toList()

    private val placeholderBitmap: Bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(100, 140, 200))
    }

    private val magicByteInterceptor = Interceptor { chain ->
        val request = chain.request
        val data = request.data
        _requestedModels.add(data)

        val resolvedFile = resolveFilePreservingUriSemantics(data)
            ?: return@Interceptor chain.proceed(request)

        if (isValidMediaMagicBytes(resolvedFile)) {
            _succeededPaths.add(resolvedFile.path)
            SuccessResult(
                drawable = BitmapDrawable(context.resources, placeholderBitmap),
                request = request,
                dataSource = DataSource.MEMORY,
            )
        } else {
            _failedPaths.add(resolvedFile.path)
            _failedModels.add(data)
            ErrorResult(
                drawable = null,
                request = request,
                throwable = IOException("Unreadable or corrupted media file: ${resolvedFile.path}"),
            )
        }
    }

    val imageLoader: ImageLoader = ImageLoader.Builder(context)
        .memoryCache(null)
        .diskCache(null)
        .transitionFactory(Transition.Factory.NONE)
        .components {
            add(magicByteInterceptor)
        }
        .build()

    fun install() {
        Coil.setImageLoader(imageLoader)
    }

    fun clearRecords() {
        _requestedModels.clear()
        _succeededPaths.clear()
        _failedPaths.clear()
        _failedModels.clear()
    }

    fun close() {
        Coil.reset()
        imageLoader.shutdown()
        // Do NOT recycle placeholderBitmap here: in JUnit 4, @After runs before composeRule
        // tears down Compose AsyncImage nodes that may still draw this 16x16 BitmapDrawable.
    }

    companion object {
        private fun resolveFilePreservingUriSemantics(data: Any): File? = when (data) {
            is File -> data
            is Uri -> {
                when (data.scheme?.lowercase()) {
                    null, "", "file" -> data.path?.let(::File)
                    else -> null
                }
            }
            is String -> {
                when {
                    data.startsWith("content://", ignoreCase = true) ||
                        data.startsWith("http://", ignoreCase = true) ||
                        data.startsWith("https://", ignoreCase = true) -> null
                    else -> {
                        // Faithfully mirror Coil 2.7.0 StringMapper (`data.toUri()` = `Uri.parse(data)`):
                        // raw unencoded paths containing `#`, `?`, or `%` are truncated/decoded by Uri.parse,
                        // catching H9 URI bugs while File(...) and Uri.fromFile(File(...)) succeed.
                        Uri.parse(data).path?.let(::File)
                    }
                }
            }
            else -> null
        }

        internal fun isValidMediaMagicBytes(file: File): Boolean {
            if (!file.isFile || file.length() < 8L) return false
            val header = ByteArray(16)
            val read = runCatching {
                file.inputStream().use { it.read(header) }
            }.getOrDefault(-1)
            if (read < 8) return false

            // PNG: 89 50 4E 47 0D 0A 1A 0A
            if (
                header[0] == 0x89.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte() &&
                header[4] == 0x0D.toByte() &&
                header[5] == 0x0A.toByte() &&
                header[6] == 0x1A.toByte() &&
                header[7] == 0x0A.toByte()
            ) return true

            // JPEG: FF D8 FF
            if (
                header[0] == 0xFF.toByte() &&
                header[1] == 0xD8.toByte() &&
                header[2] == 0xFF.toByte()
            ) return true

            // WebP: RIFF....WEBP
            if (
                read >= 12 &&
                header[0] == 'R'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == 'F'.code.toByte() &&
                header[8] == 'W'.code.toByte() &&
                header[9] == 'E'.code.toByte() &&
                header[10] == 'B'.code.toByte() &&
                header[11] == 'P'.code.toByte()
            ) return true

            // GIF: GIF8
            if (
                header[0] == 'G'.code.toByte() &&
                header[1] == 'I'.code.toByte() &&
                header[2] == 'F'.code.toByte() &&
                header[3] == '8'.code.toByte()
            ) return true

            // MP4 / ISO BMFF: ....ftyp
            if (
                header[4] == 'f'.code.toByte() &&
                header[5] == 't'.code.toByte() &&
                header[6] == 'y'.code.toByte() &&
                header[7] == 'p'.code.toByte()
            ) return true

            return false
        }
    }
}

// ============================================================================
// 3. Deterministic Native ML Boundary Fakes (Face / Semantic / OCR / Scene / Quality / InSwapper)
// ============================================================================

/**
 * Deterministic [FaceProvider] boundary fake.
 *
 * Defaults to `embeddingDim = 512` and `supportsFivePointLandmarks = true` so `FaceSwapViewModel`
 * and `PluginViewModel` report Ready status by default, while allowing tests to customize
 * detections or simulate failures per file.
 */
class FakeFaceProvider(
    override val providerId: String = "fake:insightface",
    override val displayName: String = "测试 InsightFace 512D",
    override val embeddingDim: Int = 512,
    override val supportsFivePointLandmarks: Boolean = true,
) : FaceProvider {

    val detectionsByPath: MutableMap<String, List<FaceProvider.DetectedFace>> = mutableMapOf()
    val failureByPath: MutableMap<String, Throwable> = mutableMapOf()
    var defaultDetections: List<FaceProvider.DetectedFace> = emptyList()
    val releaseCount: AtomicInteger = AtomicInteger(0)

    override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> {
        failureByPath[file.absolutePath]?.let { throw it }
        return detectionsByPath[file.absolutePath] ?: defaultDetections
    }

    override suspend fun release() {
        releaseCount.incrementAndGet()
    }
}

/**
 * Deterministic [SemanticEmbedProvider] boundary fake.
 *
 * Supports exact/substring query-to-vector mappings, image-to-vector mappings, and an [unavailable]
 * switch returning all-zero vectors (simulating `MODEL_NOT_READY` / `UNAVAILABLE`).
 */
class FakeSemanticEmbedProvider(
    override val providerId: String = "fake:eva02_clip",
    override val modelId: String = "fake:eva02_clip_l14",
    override val modelVersion: Int = 3,
    override val displayName: String = "测试 EVA02-CLIP",
    override val embeddingDim: Int = 64,
) : SemanticEmbedProvider {

    val queryVectors: MutableMap<String, FloatArray> = LinkedHashMap()
    val imageVectors: MutableMap<String, FloatArray> = LinkedHashMap()
    var unavailable: Boolean = false
    val releaseCount: AtomicInteger = AtomicInteger(0)
    val embedTextQueries: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()

    fun vectorSpace(): SemanticVectorSpace = SemanticVectorSpace.from(this)

    fun setQueryVector(query: String, vector: FloatArray) {
        require(vector.size == embeddingDim) {
            "Expected vector dim $embeddingDim, got ${vector.size}"
        }
        queryVectors[query] = normalize(vector)
    }

    fun setImageVector(filePath: String, vector: FloatArray) {
        require(vector.size == embeddingDim) {
            "Expected vector dim $embeddingDim, got ${vector.size}"
        }
        imageVectors[filePath] = normalize(vector)
    }

    fun basisVector(index: Int): FloatArray {
        require(index in 0 until embeddingDim) { "Index $index out of range 0..<$embeddingDim" }
        return FloatArray(embeddingDim).apply { this[index] = 1f }
    }

    fun sparseNormalizedVector(vararg entries: Pair<Int, Float>): FloatArray {
        val vec = FloatArray(embeddingDim)
        for ((idx, value) in entries) {
            require(idx in 0 until embeddingDim) { "Index $idx out of range 0..<$embeddingDim" }
            vec[idx] = value
        }
        return normalize(vec)
    }

    override suspend fun embedImage(
        file: File,
        context: SemanticEmbedProvider.ImageContext?,
    ): FloatArray? {
        if (unavailable) return null
        return imageVectors[file.absolutePath]?.copyOf() ?: basisVector(0)
    }

    override suspend fun embedText(query: String): FloatArray {
        embedTextQueries.add(query)
        if (unavailable) return FloatArray(embeddingDim)
        val trimmed = query.trim()
        queryVectors[trimmed]?.let { return it.copyOf() }
        queryVectors.entries.firstOrNull { (key, _) ->
            trimmed.contains(key, ignoreCase = true) || key.contains(trimmed, ignoreCase = true)
        }?.let { return it.value.copyOf() }
        return basisVector(embeddingDim - 1)
    }

    override suspend fun release() {
        releaseCount.incrementAndGet()
    }

    companion object {
        fun normalize(vector: FloatArray): FloatArray {
            var normSq = 0.0
            for (v in vector) normSq += (v * v).toDouble()
            val norm = sqrt(normSq)
            if (norm <= 1e-12) return FloatArray(vector.size)
            val inv = (1.0 / norm).toFloat()
            return FloatArray(vector.size) { vector[it] * inv }
        }
    }
}

/**
 * Deterministic [OcrProvider] boundary fake for Full-edition OCR and Viewer on-demand OCR.
 */
class FakeOcrProvider(
    override val providerId: String = "fake:ocr",
    override val displayName: String = "测试 OCR",
) : OcrProvider {

    val textByPath: MutableMap<String, String> = mutableMapOf()
    val textByFileName: MutableMap<String, String> = mutableMapOf()
    val rawResultByPath: MutableMap<String, OcrProvider.OcrResult> = mutableMapOf()
    val failureByPath: MutableMap<String, Throwable> = mutableMapOf()
    var delayMs: Long = 0L
    val recognizedPaths: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
    val releaseCount: AtomicInteger = AtomicInteger(0)

    override suspend fun recognize(file: File): OcrProvider.OcrResult {
        recognizedPaths.add(file.absolutePath)
        if (delayMs > 0L) delay(delayMs)
        failureByPath[file.absolutePath]?.let { throw it }
        rawResultByPath[file.absolutePath]?.let { return it }
        val text = textByPath[file.absolutePath] ?: textByFileName[file.name].orEmpty()
        val lines = text.lines().filter { it.isNotBlank() }
        return OcrProvider.OcrResult(
            fullText = text,
            lines = lines,
            blocks = if (lines.isEmpty()) emptyList() else listOf(OcrProvider.TextBlock(text, lines, 0.96f)),
            averageConfidence = if (text.isBlank()) 0f else 0.96f,
        )
    }

    override suspend fun release() {
        releaseCount.incrementAndGet()
    }
}

/**
 * Lightweight deterministic [SceneProvider] boundary fake.
 */
class FakeSceneProvider(
    override val providerId: String = "fake:scene",
    override val displayName: String = "测试场景分类",
) : SceneProvider, AnchorCacheableSceneProvider {

    override val labels: List<String> = listOf("landscape", "portrait", "food", "document", "illustration")
    override var requiresSemanticEmbedding: Boolean = false
    val resultsByPath: MutableMap<String, SceneProvider.SceneResult> = mutableMapOf()
    val releaseCount: AtomicInteger = AtomicInteger(0)
    val anchorInvalidationCount: AtomicInteger = AtomicInteger(0)
    @Volatile var lastInvalidatedSpaceId: String? = null

    override suspend fun classify(file: File): SceneProvider.SceneResult =
        resultsByPath[file.absolutePath] ?: SceneProvider.SceneResult(
            topLabel = "landscape",
            confidence = 0.85f,
            allScores = mapOf("landscape" to 0.85f),
            mediaDomain = "photo",
            aiLabels = listOf("landscape"),
        )

    override suspend fun invalidateAnchors(spaceId: String?) {
        lastInvalidatedSpaceId = spaceId
        anchorInvalidationCount.incrementAndGet()
    }

    override suspend fun release() {
        releaseCount.incrementAndGet()
    }
}

/**
 * Lightweight deterministic [QualityProvider] boundary fake.
 */
class FakeQualityProvider(
    override val providerId: String = "fake:quality",
    override val displayName: String = "测试质量评估",
) : QualityProvider {

    val resultsByPath: MutableMap<String, QualityProvider.QualityResult> = mutableMapOf()
    val releaseCount: AtomicInteger = AtomicInteger(0)

    override suspend fun assess(file: File): QualityProvider.QualityResult =
        resultsByPath[file.absolutePath] ?: QualityProvider.QualityResult(
            overall = 0.85f,
            blurScore = 0.9f,
            exposureScore = 0.85f,
            contrastScore = 0.85f,
            colorScore = 0.8f,
            isTooBlurry = false,
        )

    override suspend fun release() {
        releaseCount.incrementAndGet()
    }
}

/**
 * Deterministic [OnDemandGenerativePlugin] boundary fake for `"plugin.inswapper"` (FaceSwap).
 */
class FakeInSwapperPlugin : OnDemandGenerativePlugin {

    private val _runtimeState = MutableStateFlow(OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD)
    override val runtimeState: StateFlow<OnDemandRuntimeState> = _runtimeState.asStateFlow()

    @Volatile var ready: Boolean = true
    @Volatile var executeDelayMs: Long = 0L
    @Volatile var executeError: Throwable? = null
    @Volatile var outputColor: Int = Color.rgb(180, 120, 220)

    val executeCount: AtomicInteger = AtomicInteger(0)
    val releaseRuntimeResourcesCount: AtomicInteger = AtomicInteger(0)
    val releaseCount: AtomicInteger = AtomicInteger(0)

    fun setRuntimeState(state: OnDemandRuntimeState) {
        _runtimeState.value = state
    }

    override fun getId(): String = IN_SWAPPER_ID

    override fun getManifest(): PluginManifest = PluginManifest(
        pluginId = IN_SWAPPER_ID,
        name = "InSwapper 换脸",
        version = "1.0.0",
        author = "LocalAlbum Test",
        taskType = PluginManifest.TaskType.GENERATIVE,
        modelFormat = PluginManifest.ModelFormat.ONNX,
        modelFilePath = "inswapper_128.onnx",
        entryClass = FakeInSwapperPlugin::class.java.name,
        inputTensors = emptyList(),
        outputTensors = emptyList(),
        description = "测试用交互式换脸插件",
    )

    override fun getInputSchema(): List<FeatureSchema.FieldSpec> = emptyList()

    override fun getOutputSchema(): FeatureSchema = FeatureSchema(
        pluginId = IN_SWAPPER_ID,
        featureType = "image",
        fields = emptyList(),
    )

    override suspend fun initialize(context: Context, pluginContext: PluginContext) {
        ready = true
    }

    override fun isReady(): Boolean = ready

    override suspend fun execute(input: PluginInput): PluginOutput.ImageOutput {
        executeCount.incrementAndGet()
        _runtimeState.value = OnDemandRuntimeState.LOADING
        try {
            if (executeDelayMs > 0L) {
                delay(executeDelayMs)
            }
            executeError?.let { err ->
                _runtimeState.value = OnDemandRuntimeState.ERROR
                throw err
            }
            _runtimeState.value = OnDemandRuntimeState.READY
            val sourcePath = when (input) {
                is PluginInput.ImageInput -> input.filePath
                is PluginInput.MultiModalInput ->
                    (input.inputs.firstOrNull() as? PluginInput.ImageInput)?.filePath.orEmpty()
                else -> ""
            }
            val resultBitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(outputColor)
            }
            return PluginOutput.ImageOutput(
                bitmap = resultBitmap,
                sourcePath = sourcePath,
            )
        } catch (e: CancellationException) {
            _runtimeState.value = OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD
            throw e
        }
    }

    override suspend fun releaseRuntimeResources() {
        releaseRuntimeResourcesCount.incrementAndGet()
        _runtimeState.value = OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD
    }

    override suspend fun release() {
        releaseCount.incrementAndGet()
        _runtimeState.value = OnDemandRuntimeState.AVAILABLE_NEEDS_LOAD
    }

    companion object {
        const val IN_SWAPPER_ID = "plugin.inswapper"
    }
}

/**
 * No-op [PluginLoader] preventing `DexClassLoader` / `filesDir/plugins/` filesystem scanning in
 * unit tests.
 */
class NoOpPluginLoader : PluginLoader(null) {
    override suspend fun loadAll(): List<LoadResult> = emptyList()
}

// ============================================================================
// 4. Model Runtime Verifier & ModelManager Boundary Doubles (Phase B)
// ============================================================================

/**
 * Deterministic [ModelRuntimeVerifier] boundary double for host JVM / Robolectric E2E tests
 * (where Android bionic `.so`s for ONNX Runtime & TFLite cannot load).
 *
 * Uses real [OnnxGraphInspector.inspect] and [TfliteModelInspector.inspect], executes both
 * `planInputs`/`planInput` and `validateOutputs` contract callbacks inside `withTimeout(timeoutMs)`,
 * and exposes configurable failure & delay hooks for `T2-F6-05` and `T3-10`.
 */
class ConfigurableTestModelRuntimeVerifier(
    @Volatile var delayMs: Long = 0L,
    @Volatile var failWithMessage: String? = null,
    @Volatile var tfliteDelayMs: Long = 0L,
    @Volatile var tfliteFailWithMessage: String? = null,
    @Volatile var tfliteNumClassesHint: Int = 4,
    @Volatile var tfliteSizeHint: Int = 224,
    var overrideOnnxOutputs: ((File, List<ModelRuntimeVerifier.ProbedOutput>) -> List<ModelRuntimeVerifier.ProbedOutput>)? = null,
    var onVerifyOnnxInvoked: ((File) -> Unit)? = null,
    var onVerifyTfliteInvoked: ((File) -> Unit)? = null,
) : ModelRuntimeVerifier {

    val onnxVerifyCount: AtomicInteger = AtomicInteger(0)
    val tfliteVerifyCount: AtomicInteger = AtomicInteger(0)

    override suspend fun verifyOnnx(
        modelFile: File,
        timeoutMs: Long,
        planInputs: (
            inputs: List<ModelRuntimeVerifier.ProbedTensor>,
            outputs: List<ModelRuntimeVerifier.ProbedTensor>,
        ) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
        validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
    ) {
        onnxVerifyCount.incrementAndGet()
        onVerifyOnnxInvoked?.invoke(modelFile)
        withTimeout(timeoutMs) {
            if (delayMs > 0L) delay(delayMs)
            failWithMessage?.let { throw ModelImportException(it) }

            val inspected = OnnxGraphInspector.inspect(modelFile)
            val inputs = inspected.inputs.map { t ->
                ModelRuntimeVerifier.ProbedTensor(
                    name = t.name,
                    dataType = t.elemType.manifestType ?: PluginManifest.TensorDataType.FLOAT32,
                    shape = t.dims.map { it.value ?: -1L }.toLongArray(),
                )
            }
            val outputs = inspected.outputs.map { t ->
                ModelRuntimeVerifier.ProbedTensor(
                    name = t.name,
                    dataType = t.elemType.manifestType ?: PluginManifest.TensorDataType.FLOAT32,
                    shape = t.dims.map { it.value ?: -1L }.toLongArray(),
                )
            }

            val feed = planInputs(inputs, outputs)
            val firstSpecShape = when (val first = feed.values.firstOrNull()) {
                is ModelRuntimeVerifier.DummyInputSpec.Float4d -> first.shape
                is ModelRuntimeVerifier.DummyInputSpec.Uint84d -> first.shape
                is ModelRuntimeVerifier.DummyInputSpec.TokenIds2d -> first.shape
                null -> longArrayOf(1L, 3L, 224L, 224L)
            }

            val runOutputs = outputs.map { out ->
                val resolvedShape = LongArray(out.shape.size) { idx ->
                    val d = out.shape[idx]
                    when {
                        d > 0L -> d
                        idx == 0 -> 1L
                        out.shape.size == 4 && idx >= 2 && firstSpecShape.size == 4 -> firstSpecShape[idx]
                        out.shape.size == 3 && idx == 1 -> 16L
                        else -> 1L
                    }
                }
                val count = resolvedShape.fold(1L) { acc, v -> acc * v }.toInt().coerceAtMost(200_000)
                ModelRuntimeVerifier.ProbedOutput(
                    name = out.name,
                    dataType = out.dataType,
                    shape = resolvedShape,
                    floatValues = FloatArray(count) { 0.1f },
                )
            }
            val finalOutputs = overrideOnnxOutputs?.invoke(modelFile, runOutputs) ?: runOutputs
            validateOutputs(finalOutputs)
        }
    }

    override suspend fun verifyTflite(
        modelFile: File,
        timeoutMs: Long,
        planInput: (
            inputs: List<ModelRuntimeVerifier.ProbedTensor>,
            outputs: List<ModelRuntimeVerifier.ProbedTensor>,
        ) -> ModelRuntimeVerifier.DummyInputSpec,
        validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
    ) {
        tfliteVerifyCount.incrementAndGet()
        onVerifyTfliteInvoked?.invoke(modelFile)
        withTimeout(timeoutMs) {
            val effectiveDelay = if (tfliteDelayMs > 0L) tfliteDelayMs else delayMs
            if (effectiveDelay > 0L) delay(effectiveDelay)
            (tfliteFailWithMessage ?: failWithMessage)?.let { throw ModelImportException(it) }

            val inspected = TfliteModelInspector.inspect(modelFile)
            val inputs = if (inspected.hasParsedGraph) {
                inspected.inputTensors.map {
                    ModelRuntimeVerifier.ProbedTensor(
                        name = it.name,
                        dataType = it.dataType,
                        shape = it.shape.map { d -> d.toLong() }.toLongArray(),
                    )
                }
            } else {
                listOf(
                    ModelRuntimeVerifier.ProbedTensor(
                        name = "input_0",
                        dataType = PluginManifest.TensorDataType.FLOAT32,
                        shape = longArrayOf(1L, tfliteSizeHint.toLong(), tfliteSizeHint.toLong(), 3L),
                    ),
                )
            }
            val outputs = if (inspected.hasParsedGraph) {
                inspected.outputTensors.map {
                    ModelRuntimeVerifier.ProbedTensor(
                        name = it.name,
                        dataType = it.dataType,
                        shape = it.shape.map { d -> d.toLong() }.toLongArray(),
                    )
                }
            } else {
                listOf(
                    ModelRuntimeVerifier.ProbedTensor(
                        name = "output_0",
                        dataType = PluginManifest.TensorDataType.FLOAT32,
                        shape = longArrayOf(1L, tfliteNumClassesHint.toLong()),
                    ),
                )
            }

            planInput(inputs, outputs)
            val outShape = outputs[0].shape
            val count = outShape.fold(1L) { acc, d -> acc * d.coerceAtLeast(1L) }.toInt()
            validateOutputs(
                listOf(
                    ModelRuntimeVerifier.ProbedOutput(
                        name = outputs[0].name,
                        dataType = PluginManifest.TensorDataType.FLOAT32,
                        shape = outShape,
                        floatValues = FloatArray(count) { 0.25f },
                    ),
                ),
            )
        }
    }
}

/**
 * Pure-Kotlin recording [ModelManager] boundary double for [ModelSelectionCoordinator] &
 * [PluginViewModel] E2E verification.
 */
class RecordingTestModelManager : ModelManager {
    private val descriptors = ConcurrentHashMap<String, ModelManager.ModelDescriptor>()
    private val states = ConcurrentHashMap<String, MutableStateFlow<ModelManager.ModelState>>()
    private val allStatesFlow = MutableStateFlow<List<ModelManager.ModelState>>(emptyList())
    private val consumersByModel = ConcurrentHashMap<String, MutableSet<String>>()

    val evictedModelIds: CopyOnWriteArrayList<String> = CopyOnWriteArrayList()
    val evictUnusedCount: AtomicInteger = AtomicInteger(0)

    override fun registerModel(descriptor: ModelManager.ModelDescriptor) {
        descriptors[descriptor.modelId] = descriptor
        states.putIfAbsent(
            descriptor.modelId,
            MutableStateFlow(
                ModelManager.ModelState(
                    modelId = descriptor.modelId,
                    status = ModelManager.ModelStatus.NOT_DOWNLOADED,
                ),
            ),
        )
        publishAllStates()
    }

    override suspend fun ensureModelReady(modelId: String): Result<File> =
        Result.failure(UnsupportedOperationException("RecordingTestModelManager does not load native models: $modelId"))

    @Deprecated("Interpreter is not thread-safe")
    override fun getInterpreter(modelId: String): Interpreter? = null

    override suspend fun <T> withInterpreter(modelId: String, block: (Interpreter) -> T): T {
        throw IllegalStateException("Model not ready in test double: $modelId")
    }

    @Deprecated("Single OrtSession is serialized")
    override fun getOnnxSession(modelId: String): OrtSession? = null

    override suspend fun <T> withOnnxSession(modelId: String, block: (OrtSession) -> T): T {
        throw IllegalStateException("Model not ready in test double: $modelId")
    }

    override suspend fun runInference(
        modelId: String,
        inputs: Map<String, Any>,
        outputNames: List<String>,
    ): Map<String, Any> = emptyMap()

    override fun getModelState(modelId: String): StateFlow<ModelManager.ModelState> =
        states.computeIfAbsent(modelId) {
            MutableStateFlow(
                ModelManager.ModelState(
                    modelId = modelId,
                    status = ModelManager.ModelStatus.NOT_DOWNLOADED,
                ),
            )
        }.asStateFlow()

    override fun getAllModelStates(): StateFlow<List<ModelManager.ModelState>> = allStatesFlow.asStateFlow()

    override fun evictModel(modelId: String) {
        evictedModelIds.add(modelId)
        states[modelId]?.let { flow ->
            flow.value = flow.value.copy(loadedInMemory = false)
        }
        publishAllStates()
    }

    override fun evictModelIfUnused(modelId: String): Boolean {
        val active = consumersByModel[modelId]?.isNotEmpty() == true
        if (active) return false
        evictModel(modelId)
        return true
    }

    override fun evictUnusedModels() {
        evictUnusedCount.incrementAndGet()
        states.keys.forEach { id ->
            if (consumersByModel[id]?.isNotEmpty() != true) {
                states[id]?.let { it.value = it.value.copy(loadedInMemory = false) }
            }
        }
        publishAllStates()
    }

    override fun getTotalMemoryFootprint(): Long = 0L

    override fun registerConsumer(modelId: String, consumerId: String) {
        consumersByModel.computeIfAbsent(modelId) { ConcurrentHashMap.newKeySet() }.add(consumerId)
        publishAllStates()
    }

    override fun unregisterConsumer(modelId: String, consumerId: String) {
        consumersByModel[modelId]?.remove(consumerId)
        publishAllStates()
    }

    override fun getRegisteredModelIds(): List<String> = descriptors.keys.toList()

    override suspend fun copyBundledModels(): Int = 0

    override suspend fun prepareBundledModels(modelIds: Collection<String>): Int = 0

    private fun publishAllStates() {
        allStatesFlow.value = states.values.map { it.value }
    }
}
