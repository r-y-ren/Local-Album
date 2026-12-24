package com.renyxin.localalbum.core.plugin.modelimport

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.ComponentCallbacks2
import android.content.Context
import android.util.Log
import androidx.collection.LruCache
import com.renyxin.localalbum.core.concurrent.OnnxOptimizationCache
import com.renyxin.localalbum.core.concurrent.OnnxThreadPolicy
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipBpeTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.EncodedTokens
import com.renyxin.localalbum.core.plugin.tokenizer.SentencePieceTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.TextTokenizer
import com.renyxin.localalbum.core.plugin.tokenizer.WordPieceTokenizer
import com.renyxin.localalbum.core.runtime.NativeAiRuntime
import com.renyxin.localalbum.core.search.SemanticVectorSpace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlin.math.sqrt

/**
 * `full` 版独占的文本伴侣模型注册与推理中心（`mode = "text_only_companion"`）。
 *
 * - 资产根目录：`filesDir/models/<spaceId>/`，跳过无 `manifest.json` 的目录（如内置 `eva02_clip/`）；
 * - 仅按需懒加载纯 Kotlin 分词器与 `OrtSession`（最多缓存 3 个空间，`LruCache(3)` 淘汰时关闭 `OrtSession`）；
 * - `onTrimMemory(TRIM_MEMORY_RUNNING_MODERATE)` 立即驱逐并关闭全部伴侣会话；
 * - 绝不向 `CapabilityRegistryV2` `"semantic"` 槽位注册或替换 `EVA02-CLIP`。
 */
class TextCompanionRegistry internal constructor(
    private val modelsRootDir: File,
    private val sessionFactory: CompanionSessionFactory,
    private val zipValidator: ZipModelSecurityValidator = ZipModelSecurityValidator(),
    private val contractValidator: ModelContractAndSmokeValidator = ModelContractAndSmokeValidator(),
    private val tempStagingRootDir: File = File(modelsRootDir, ".staging"),
) : TextCompanionLookup {

    constructor(context: Context) : this(
        modelsRootDir = File(context.applicationContext.filesDir, "models"),
        sessionFactory = AndroidCompanionSessionFactory(context.applicationContext),
        zipValidator = ZipModelSecurityValidator(extractTimeoutMs = 300_000L),
        contractValidator = ModelContractAndSmokeValidator(smokeTimeoutMs = 180_000L),
        tempStagingRootDir = File(context.applicationContext.codeCacheDir, "companion_staging"),
    )

    companion object {
        private const val TAG = "TextCompanionRegistry"
        const val MAX_CACHED_SPACES = 3

        fun computeSpaceId(
            manifest: ImportedModelManifest,
            contract: ImportedSlotContract.SemanticClipContract,
        ): String = SemanticVectorSpace(
            providerId = manifest.providerId,
            modelId = manifest.modelId,
            modelVersion = manifest.modelVersion,
            dimension = contract.embeddingDim,
        ).spaceId
    }

    internal sealed interface CompanionTensorInput {
        data class Int64(val data: LongArray, val shape: LongArray) : CompanionTensorInput
        data class Int32(val data: IntArray, val shape: LongArray) : CompanionTensorInput
    }

    internal interface CompanionSessionHandle : AutoCloseable {
        val inputNames: Set<String>
        fun inputDataType(inputName: String): TensorDataType
        fun run(inputs: Map<String, CompanionTensorInput>): Any?
    }

    internal interface CompanionSessionFactory {
        fun openSession(spaceId: String, textModelFile: File): CompanionSessionHandle
    }

    private class AndroidCompanionSessionFactory(
        private val context: Context,
    ) : CompanionSessionFactory {
        override fun openSession(spaceId: String, textModelFile: File): CompanionSessionHandle {
            NativeAiRuntime.ensureNativePrerequisite()
            val env = NativeAiRuntime.getOrtEnvironment()
            val session = OnnxOptimizationCache.createCachedSession(
                context = context,
                env = env,
                cacheKey = "companion_${spaceId}_text",
                sourcePath = textModelFile.absolutePath,
            ) { optLevel, optimizedOutPath ->
                OrtSession.SessionOptions().apply {
                    setOptimizationLevel(optLevel)
                    if (!optimizedOutPath.isNullOrBlank()) {
                        setOptimizedModelFilePath(optimizedOutPath)
                    }
                    val threads = OnnxThreadPolicy.resolve(OnnxThreadPolicy.WorkloadKind.LIGHTWEIGHT_TEXT)
                    setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    setIntraOpNumThreads(threads)
                    setInterOpNumThreads(1)
                    setMemoryPatternOptimization(false)
                    setCPUArenaAllocator(false)
                }
            }
            return OrtCompanionSessionHandle(session, env)
        }
    }

    private class OrtCompanionSessionHandle(
        private val session: OrtSession,
        private val env: OrtEnvironment,
    ) : CompanionSessionHandle {
        override val inputNames: Set<String>
            get() = session.inputNames

        override fun inputDataType(inputName: String): TensorDataType {
            val info = session.inputInfo[inputName]?.info as? TensorInfo
            return when (info?.type) {
                OnnxJavaType.INT32, OnnxJavaType.INT16 -> TensorDataType.INT32
                OnnxJavaType.INT64 -> TensorDataType.INT64
                else -> TensorDataType.INT64
            }
        }

        override fun run(inputs: Map<String, CompanionTensorInput>): Any? {
            val tensors = ArrayList<OnnxTensor>(inputs.size)
            val feed = LinkedHashMap<String, OnnxTensor>(inputs.size)
            try {
                for ((name, input) in inputs) {
                    val tensor = when (input) {
                        is CompanionTensorInput.Int64 ->
                            OnnxTensor.createTensor(env, LongBuffer.wrap(input.data), input.shape)
                        is CompanionTensorInput.Int32 ->
                            OnnxTensor.createTensor(env, IntBuffer.wrap(input.data), input.shape)
                    }
                    tensors.add(tensor)
                    feed[name] = tensor
                }
                return session.run(feed).use { result ->
                    val it = result.iterator()
                    if (it.hasNext()) deepCopyOutput(it.next().value?.value) else null
                }
            } finally {
                tensors.forEach { runCatching { it.close() } }
            }
        }

        override fun close() {
            session.close()
        }

        private fun deepCopyOutput(raw: Any?): Any? = when (raw) {
            is FloatArray -> raw.copyOf()
            is Array<*> -> Array<Any?>(raw.size) { idx -> deepCopyOutput(raw[idx]) }
            else -> raw
        }
    }

    private data class RegisteredCompanion(
        val info: TextCompanionSpaceInfo,
        val spaceDir: File,
        val manifest: ImportedModelManifest,
        val contract: ImportedSlotContract.SemanticClipContract,
    )

    internal class LoadedTextCompanion(
        val info: TextCompanionSpaceInfo,
        val contract: ImportedSlotContract.SemanticClipContract,
        val tokenizer: TextTokenizer,
        val session: CompanionSessionHandle,
    ) {
        private var activeUsers: Int = 0
        private var retired: Boolean = false
        private var closed: Boolean = false

        fun acquireInitialLocked() {
            check(!retired && !closed) { "Cannot acquire retired companion session" }
            activeUsers++
        }

        fun tryAcquireLocked(): Boolean {
            if (retired || closed) return false
            activeUsers++
            return true
        }

        fun retireAndShouldCloseLocked(): Boolean {
            retired = true
            if (activeUsers == 0 && !closed) {
                closed = true
                return true
            }
            return false
        }

        fun releaseAndShouldCloseLocked(): Boolean {
            if (activeUsers > 0) {
                activeUsers--
            }
            if (retired && activeUsers == 0 && !closed) {
                closed = true
                return true
            }
            return false
        }
    }

    private val metadataLock = Any()
    private val cacheLock = Any()
    private val loadMutex = Mutex()

    @Volatile
    private var discovered = false
    private val companionsBySpace = LinkedHashMap<String, RegisteredCompanion>()

    private val sessionCache = object : LruCache<String, LoadedTextCompanion>(MAX_CACHED_SPACES) {
        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: LoadedTextCompanion,
            newValue: LoadedTextCompanion?,
        ) {
            if (oldValue !== newValue && oldValue.retireAndShouldCloseLocked()) {
                runCatching { oldValue.session.close() }
            }
        }
    }

    override fun activeCompanionSpaces(): List<TextCompanionSpaceInfo> {
        ensureDiscovered()
        synchronized(metadataLock) {
            return companionsBySpace.values.map { it.info }
        }
    }

    fun hasSpace(spaceId: String): Boolean {
        ensureDiscovered()
        synchronized(metadataLock) {
            return spaceId in companionsBySpace
        }
    }

    internal fun cachedSpaceKeys(): Set<String> = synchronized(cacheLock) {
        sessionCache.snapshot().keys.toSet()
    }

    suspend fun registerFromZip(zipFile: File): Result<TextCompanionSpaceInfo> = withContext(Dispatchers.IO) {
        val stagingDir = File(tempStagingRootDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            val contentDir = File(stagingDir, "content")
            val staged = zipValidator.extractAndValidateZipFile(zipFile, contentDir)
            if (staged.manifest.slotId != ModelImportSpec.SLOT_SEMANTIC ||
                staged.manifest.mode != ModelImportSpec.MODE_TEXT_ONLY_COMPANION
            ) {
                throw ModelImportException("伴侣注册仅接受 mode=text_only_companion 的 semantic 模型包")
            }
            contractValidator.validateAndSmokeTest(staged.contentDir, staged.manifest)
            val contract = staged.manifest.contract as ImportedSlotContract.SemanticClipContract
            val spaceId = computeSpaceId(staged.manifest, contract)
            val targetDir = File(modelsRootDir, spaceId)
            installAtomically(staged.contentDir, targetDir)

            val registered = buildRegisteredCompanion(targetDir, staged.manifest, contract, spaceId)
            synchronized(cacheLock) {
                sessionCache.remove(spaceId)
            }
            synchronized(metadataLock) {
                companionsBySpace[spaceId] = registered
                discovered = true
            }
            Result.success(registered.info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        } finally {
            runCatching { stagingDir.deleteRecursively() }
        }
    }

    suspend fun registerFromDirectory(dir: File): Result<TextCompanionSpaceInfo> = withContext(Dispatchers.IO) {
        try {
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.isFile) {
                throw ModelImportException("目录缺少 manifest.json: ${dir.absolutePath}")
            }
            val manifest = ImportedModelManifestParser.parse(
                TextAssetSyntaxValidator.decodeStrictUtf8(manifestFile, "manifest.json"),
            )
            if (manifest.slotId != ModelImportSpec.SLOT_SEMANTIC ||
                manifest.mode != ModelImportSpec.MODE_TEXT_ONLY_COMPANION
            ) {
                throw ModelImportException("目录不是 text_only_companion semantic 模型")
            }
            contractValidator.validateAndSmokeTest(dir, manifest)
            val contract = manifest.contract as ImportedSlotContract.SemanticClipContract
            val spaceId = computeSpaceId(manifest, contract)
            val targetDir = File(modelsRootDir, spaceId)
            if (dir.canonicalFile != targetDir.canonicalFile) {
                installAtomically(dir, targetDir)
            }
            val registered = buildRegisteredCompanion(targetDir, manifest, contract, spaceId)
            synchronized(cacheLock) {
                sessionCache.remove(spaceId)
            }
            synchronized(metadataLock) {
                companionsBySpace[spaceId] = registered
                discovered = true
            }
            Result.success(registered.info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    override suspend fun importCompanionZip(zipFile: File): Result<TextCompanionSpaceInfo> =
        registerFromZip(zipFile)

    override fun removeCompanionSpace(spaceId: String): Boolean {
        ensureDiscovered()
        if (!hasSpace(spaceId)) return false
        unregisterSpace(spaceId)
        return true
    }

    fun unregisterSpace(spaceId: String) {
        synchronized(cacheLock) {
            sessionCache.remove(spaceId)
        }
        synchronized(metadataLock) {
            companionsBySpace.remove(spaceId)
        }
        runCatching { File(modelsRootDir, spaceId).deleteRecursively() }
        pruneCompanionOrtCache(spaceId)
    }

    override suspend fun embedQuery(spaceId: String, query: String): FloatArray? = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext null
        ensureDiscovered()
        val registered = synchronized(metadataLock) { companionsBySpace[spaceId] } ?: return@withContext null
        val loaded = acquireLoadedCompanion(registered) ?: return@withContext null

        try {
            val seqLen = loaded.contract.maxSeqLen.coerceAtLeast(1)
            val encoded = loaded.tokenizer.encode(query, seqLen)
            val feed = buildFeedInputs(loaded, encoded, seqLen)
            val rawOut = loaded.session.run(feed)
            val pooled = poolOutput(
                rawOutput = rawOut,
                dim = loaded.contract.embeddingDim,
                pooling = loaded.contract.pooling,
                attentionMask = encoded.attentionMask,
            ) ?: return@withContext null
            if (loaded.contract.l2Normalize) l2Normalize(pooled) else pooled
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "文本伴侣查询推理失败: space=$spaceId", e)
            null
        } finally {
            releaseLoadedCompanion(loaded)
        }
    }

    override fun trimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            synchronized(cacheLock) {
                sessionCache.evictAll()
            }
        }
    }

    private fun ensureDiscovered() {
        if (discovered) return
        synchronized(metadataLock) {
            if (discovered) return
            val children = modelsRootDir.listFiles().orEmpty()
            for (dir in children) {
                if (!dir.isDirectory || dir.name.startsWith(".")) continue
                val manifestFile = File(dir, "manifest.json")
                if (!manifestFile.isFile) continue
                runCatching {
                    val manifest = ImportedModelManifestParser.parse(
                        TextAssetSyntaxValidator.decodeStrictUtf8(manifestFile, "manifest.json"),
                    )
                    if (manifest.slotId == ModelImportSpec.SLOT_SEMANTIC &&
                        manifest.mode == ModelImportSpec.MODE_TEXT_ONLY_COMPANION
                    ) {
                        val contract = manifest.contract as ImportedSlotContract.SemanticClipContract
                        val spaceId = computeSpaceId(manifest, contract)
                        companionsBySpace[spaceId] = buildRegisteredCompanion(dir, manifest, contract, spaceId)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "跳过无效伴侣模型目录 ${dir.name}: ${err.message}")
                }
            }
            discovered = true
        }
    }

    private suspend fun acquireLoadedCompanion(registered: RegisteredCompanion): LoadedTextCompanion? {
        val spaceId = registered.info.spaceId
        synchronized(cacheLock) {
            sessionCache[spaceId]?.let { cached ->
                if (cached.tryAcquireLocked()) return cached
            }
        }
        return loadMutex.withLock {
            synchronized(cacheLock) {
                sessionCache[spaceId]?.let { cached ->
                    if (cached.tryAcquireLocked()) return@withLock cached
                }
            }
            var openedSession: CompanionSessionHandle? = null
            var cachedInLru = false
            try {
                val tokenizer = createTokenizer(registered.spaceDir, registered.manifest, registered.contract)
                val textModelFile = File(registered.spaceDir, registered.manifest.files.getValue("textModel"))
                val session = sessionFactory.openSession(spaceId, textModelFile)
                openedSession = session
                val loaded = LoadedTextCompanion(
                    info = registered.info,
                    contract = registered.contract,
                    tokenizer = tokenizer,
                    session = session,
                )
                synchronized(cacheLock) {
                    loaded.acquireInitialLocked()
                    sessionCache.put(spaceId, loaded)
                    cachedInLru = true
                }
                loaded
            } catch (e: CancellationException) {
                if (!cachedInLru) {
                    runCatching { openedSession?.close() }
                }
                throw e
            } catch (e: Throwable) {
                if (!cachedInLru) {
                    runCatching { openedSession?.close() }
                }
                Log.w(TAG, "加载文本伴侣模型失败: space=$spaceId", e)
                null
            }
        }
    }

    private fun releaseLoadedCompanion(loaded: LoadedTextCompanion) {
        val shouldClose = synchronized(cacheLock) {
            loaded.releaseAndShouldCloseLocked()
        }
        if (shouldClose) {
            runCatching { loaded.session.close() }
        }
    }

    private fun createTokenizer(
        spaceDir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.SemanticClipContract,
    ): TextTokenizer = when (contract.tokenizerType) {
        ModelImportSpec.TOKENIZER_WORDPIECE -> {
            val vocabTxt = manifest.files["vocabTxt"]?.let { File(spaceDir, it) }
            val tokenizerJson = manifest.files["tokenizerJson"]?.let { File(spaceDir, it) }
            when {
                vocabTxt != null && vocabTxt.isFile -> WordPieceTokenizer.fromVocabTxt(
                    vocabFile = vocabTxt,
                    lowercase = contract.lowercase,
                    nfkcNormalize = contract.nfkcNormalize,
                )
                tokenizerJson != null && tokenizerJson.isFile -> WordPieceTokenizer.fromTokenizerJson(
                    tokenizerJsonFile = tokenizerJson,
                    lowercase = contract.lowercase,
                    nfkcNormalize = contract.nfkcNormalize,
                )
                else -> throw ModelImportException("wordpiece 缺少词表文件")
            }
        }
        ModelImportSpec.TOKENIZER_SENTENCEPIECE -> {
            val spModel = manifest.files["spModel"]?.let { File(spaceDir, it) }
            val tokenizerJson = manifest.files["tokenizerJson"]?.let { File(spaceDir, it) }
            when {
                tokenizerJson != null && tokenizerJson.isFile -> SentencePieceTokenizer.fromTokenizerJson(
                    tokenizerJsonFile = tokenizerJson,
                    lowercase = contract.lowercase,
                    nfkcNormalize = contract.nfkcNormalize,
                    addBosOverride = contract.addBos,
                    padIdOverride = contract.padTokenId,
                )
                spModel != null && spModel.isFile -> SentencePieceTokenizer.fromModelProto(
                    modelFile = spModel,
                    lowercase = contract.lowercase,
                    nfkcNormalize = contract.nfkcNormalize,
                    addBosOverride = contract.addBos,
                    padIdOverride = contract.padTokenId,
                )
                else -> throw ModelImportException("sentencepiece 缺少模型或 tokenizer.json 文件")
            }
        }
        ModelImportSpec.TOKENIZER_BYTE_BPE -> {
            val vocabFile = File(spaceDir, manifest.files.getValue("vocab"))
            val mergesFile = File(spaceDir, manifest.files.getValue("merges"))
            val bpe = vocabFile.bufferedReader(StandardCharsets.UTF_8).use { vr ->
                mergesFile.bufferedReader(StandardCharsets.UTF_8).use { mr ->
                    ClipBpeTokenizer(vr, mr, contract.maxSeqLen)
                }
            }
            val eotId = contract.eotTokenId.toLong()
            object : TextTokenizer {
                override fun encode(text: String, maxSeqLen: Int): EncodedTokens {
                    val ids = bpe.encode(text)
                    val mask = LongArray(ids.size)
                    for (i in ids.indices) {
                        mask[i] = 1L
                        if (i > 0 && ids[i] == eotId) break
                    }
                    return EncodedTokens(
                        inputIds = ids,
                        attentionMask = mask,
                        tokenTypeIds = LongArray(ids.size),
                    )
                }
            }
        }
        else -> throw ModelImportException("不支持的伴侣分词器类型: ${contract.tokenizerType}")
    }

    private fun buildFeedInputs(
        loaded: LoadedTextCompanion,
        encoded: EncodedTokens,
        seqLen: Int,
    ): Map<String, CompanionTensorInput> {
        val shape = longArrayOf(1L, seqLen.toLong())
        val bindings = loaded.contract.inputBindings
        val forcedType = when (bindings?.dtype) {
            "int32" -> TensorDataType.INT32
            "int64" -> TensorDataType.INT64
            else -> null
        }

        fun toTensorInput(name: String, values: LongArray): CompanionTensorInput {
            val dt = forcedType ?: loaded.session.inputDataType(name)
            return if (dt == TensorDataType.INT32) {
                CompanionTensorInput.Int32(IntArray(values.size) { i -> values[i].toInt() }, shape)
            } else {
                CompanionTensorInput.Int64(values, shape)
            }
        }

        val feed = LinkedHashMap<String, CompanionTensorInput>(3)
        if (bindings != null) {
            feed[bindings.inputIdsName] = toTensorInput(bindings.inputIdsName, encoded.inputIds)
            bindings.attentionMaskName?.let { maskName ->
                feed[maskName] = toTensorInput(maskName, encoded.attentionMask)
            }
            bindings.tokenTypeIdsName?.let { typeName ->
                feed[typeName] = toTensorInput(typeName, encoded.tokenTypeIds)
            }
        } else {
            val singleName = loaded.session.inputNames.firstOrNull() ?: "input_ids"
            feed[singleName] = toTensorInput(singleName, encoded.inputIds)
        }
        return feed
    }

    private fun poolOutput(
        rawOutput: Any?,
        dim: Int,
        pooling: String,
        attentionMask: LongArray,
    ): FloatArray? {
        if (rawOutput !is Array<*> || rawOutput.isEmpty()) return null
        val firstBatch = rawOutput[0]
        if (firstBatch is FloatArray) {
            return if (firstBatch.size == dim) firstBatch.copyOf() else null
        }
        if (firstBatch is Array<*> && firstBatch.isNotEmpty()) {
            val tokens = firstBatch
            val firstTok = tokens[0] as? FloatArray ?: return null
            if (firstTok.size != dim) return null
            return when (pooling) {
                ModelImportSpec.POOLING_CLS,
                ModelImportSpec.POOLING_FIRST_OUTPUT,
                -> firstTok.copyOf()
                ModelImportSpec.POOLING_EOS -> {
                    val lastActive = attentionMask.indexOfLast { it == 1L }
                    val idx = if (lastActive in tokens.indices) lastActive else tokens.lastIndex
                    (tokens[idx] as? FloatArray)?.copyOf()
                }
                ModelImportSpec.POOLING_MEAN -> {
                    val out = FloatArray(dim)
                    var count = 0
                    for (tIdx in tokens.indices) {
                        if (tIdx < attentionMask.size && attentionMask[tIdx] != 1L) continue
                        val tok = tokens[tIdx] as? FloatArray ?: continue
                        if (tok.size != dim) continue
                        for (d in 0 until dim) out[d] += tok[d]
                        count++
                    }
                    if (count == 0) {
                        for (tIdx in tokens.indices) {
                            val tok = tokens[tIdx] as? FloatArray ?: continue
                            if (tok.size != dim) continue
                            for (d in 0 until dim) out[d] += tok[d]
                            count++
                        }
                    }
                    if (count <= 0) return null
                    val inv = 1f / count
                    for (d in 0 until dim) out[d] *= inv
                    out
                }
                else -> firstTok.copyOf()
            }
        }
        return null
    }

    private fun l2Normalize(vec: FloatArray): FloatArray {
        var sum = 0.0
        for (v in vec) sum += (v * v).toDouble()
        val norm = sqrt(sum)
        if (norm > 1e-6) {
            val inv = (1.0 / norm).toFloat()
            for (i in vec.indices) vec[i] *= inv
        }
        return vec
    }

    private fun buildRegisteredCompanion(
        dir: File,
        manifest: ImportedModelManifest,
        contract: ImportedSlotContract.SemanticClipContract,
        spaceId: String,
    ): RegisteredCompanion = RegisteredCompanion(
        info = TextCompanionSpaceInfo(
            spaceId = spaceId,
            providerId = manifest.providerId,
            modelId = manifest.modelId,
            modelVersion = manifest.modelVersion,
            displayName = manifest.displayName,
            embeddingDim = contract.embeddingDim,
            skipEnglishTranslation = contract.skipEnglishTranslation,
            tokenizerType = contract.tokenizerType,
            storageBytes = computeDirectoryBytes(dir),
        ),
        spaceDir = dir,
        manifest = manifest,
        contract = contract,
    )

    private fun computeDirectoryBytes(dir: File): Long =
        runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)

    private fun pruneCompanionOrtCache(spaceId: String) {
        val ortCacheDir = File(tempStagingRootDir.parentFile ?: return, "ort_opt")
        if (!ortCacheDir.isDirectory) return
        val safeKey = "companion_${spaceId}_text".replace(Regex("[^A-Za-z0-9_.-]"), "_")
        ortCacheDir.listFiles { file ->
            file.isFile && file.name.contains("_${safeKey}_")
        }?.forEach { stale -> runCatching { stale.delete() } }
    }

    private fun installAtomically(sourceDir: File, targetDir: File) {
        modelsRootDir.mkdirs()
        val backupDir = File(modelsRootDir, ".backup_${targetDir.name}_${UUID.randomUUID()}")
        val tmpTarget = File(modelsRootDir, ".tmp_${targetDir.name}_${UUID.randomUUID()}")
        try {
            sourceDir.copyRecursively(tmpTarget, overwrite = true)
            if (targetDir.exists()) {
                if (!targetDir.renameTo(backupDir)) {
                    targetDir.deleteRecursively()
                }
            }
            if (!tmpTarget.renameTo(targetDir)) {
                tmpTarget.copyRecursively(targetDir, overwrite = true)
                tmpTarget.deleteRecursively()
            }
            if (backupDir.exists()) {
                backupDir.deleteRecursively()
            }
        } catch (e: Throwable) {
            if (!targetDir.exists() && backupDir.exists()) {
                backupDir.renameTo(targetDir)
            }
            tmpTarget.deleteRecursively()
            throw e
        }
    }
}
