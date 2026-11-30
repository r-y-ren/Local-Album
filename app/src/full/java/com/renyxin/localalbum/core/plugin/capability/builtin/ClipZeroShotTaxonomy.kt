package com.renyxin.localalbum.core.plugin.capability.builtin

import kotlin.math.sqrt

/**
 * 面向无审查双域相册（现实照片 + 二次元插画 / 漫画 / Cosplay / AIGC）的 CLIP 零样本分类体系。
 *
 * 所有锚点均通过已有 EVA02-CLIP 文本编码器一次性编码后持久化，推理阶段仅对图像嵌入向量做
 * 余弦点积（单图 < 0.1ms，零图像解码），同时服务：
 * - [ClipZeroShotSceneProvider]：实时产出 `mediaDomain` + `sceneType` + 多标签 `aiLabels`
 * - [com.renyxin.localalbum.core.pipeline.stages.FaceStage]：按 `mediaDomain` 智能跳过插画/漫画/文档/截图
 * - [com.renyxin.localalbum.core.pipeline.stages.OcrStage]：按 `mediaDomain` + 标签智能门控文字识别
 * - [com.renyxin.localalbum.data.worker.SemanticClusterMaintenanceWorker]：按簇质心自动命名语义主题
 */
object ClipZeroShotTaxonomy {

    /** 锚点体系版本号；增删锚点或修复分词器时递增，使本地缓存的文本锚点文件自动刷新。
     *  v2: 修复 ClipBpeTokenizer 缺失 </w> 词尾标记，强制按标准 open_clip 分词重算锚点。 */
    const val TAXONOMY_VERSION = 2

    data class DomainSpec(
        val id: String,
        val displayZh: String,
        val prompt: String,
    )

    data class TagSpec(
        val id: String,
        val displayZh: String,
        val prompt: String,
        val scenePriority: Boolean = true,
    )

    data class ClassificationResult(
        val mediaDomain: String,
        val domainConfidence: Float,
        val topSceneLabel: String,
        val topSceneConfidence: Float,
        val topTags: List<String>,
        val allScores: Map<String, Float>,
    )

    /** 7 大媒体域：区分真人摄影、二次元插画、Cosplay、漫画、3D 渲染、屏幕截图、纸质/电子文档。 */
    val DOMAINS: List<DomainSpec> = listOf(
        DomainSpec(
            id = "photo",
            displayZh = "实拍照片",
            prompt = "a real-life candid photograph taken with a camera, realistic natural photo",
        ),
        DomainSpec(
            id = "illustration",
            displayZh = "插画图画",
            prompt = "anime illustration, digital painting, 2D drawn artwork, fanart drawing",
        ),
        DomainSpec(
            id = "cosplay",
            displayZh = "Cosplay",
            prompt = "cosplay photography, real person wearing anime character costume and wig",
        ),
        DomainSpec(
            id = "comic",
            displayZh = "漫画",
            prompt = "manga comic book page, drawn panel comic strip with speech bubbles",
        ),
        DomainSpec(
            id = "render3d",
            displayZh = "3D渲染",
            prompt = "3D CG computer graphics render, Blender Unreal Engine 3D model art",
        ),
        DomainSpec(
            id = "screenshot",
            displayZh = "屏幕截图",
            prompt = "mobile phone or computer screen capture screenshot, app UI interface, chat window",
        ),
        DomainSpec(
            id = "document",
            displayZh = "文档资料",
            prompt = "scanned paper document, receipt, invoice, book page, whiteboard notes with text",
        ),
    )

    /** 覆盖实拍场景、二次元/创作画风与文档工具的双域内容标签。 */
    val TAGS: List<TagSpec> = listOf(
        // 实拍与通用场景
        TagSpec("landscape", "风景", "scenic natural landscape mountains valleys sky outdoor view"),
        TagSpec("beach", "海滩", "ocean beach coastline waves sandy seashore"),
        TagSpec("mountain", "山峰", "mountain peaks snowy alpine highland landscape"),
        TagSpec("sunset", "日落", "sunset sunrise golden hour orange glowing sky"),
        TagSpec("night", "夜景", "night scene glowing lights dark sky starry night"),
        TagSpec("city", "城市", "city street urban buildings skyline architecture"),
        TagSpec("architecture", "建筑", "building architecture temple castle historic landmark"),
        TagSpec("flower", "花卉", "blooming flowers cherry blossoms botanical garden"),
        TagSpec("forest", "森林", "forest green woods trees nature trail"),
        TagSpec("snow", "雪景", "winter snow snowy landscape ice"),
        TagSpec("food", "美食", "delicious food dish meal restaurant cuisine"),
        TagSpec("drink", "饮品", "coffee tea milk tea beverage cup drink"),
        TagSpec("pet", "宠物", "cute pet animal companion cat or dog"),
        TagSpec("cat", "猫咪", "cute cat kitten feline pet"),
        TagSpec("dog", "狗狗", "cute dog puppy canine pet"),
        TagSpec("selfie", "自拍", "close-up selfie portrait of a person looking at camera"),
        TagSpec("portrait", "人像", "portrait photography of a person face and upper body"),
        TagSpec("group_photo", "合照", "group photo of multiple people friends or family together"),
        TagSpec("sports", "运动", "sports athletic outdoor exercise activity"),
        TagSpec("vehicle", "交通", "car sports car motorcycle train airplane ship vehicle"),
        TagSpec("indoor", "室内", "indoor home room cafe interior furniture"),
        TagSpec("macro", "微距", "macro close-up detail photography shallow depth of field"),
        TagSpec("travel", "旅行", "travel vacation sightseeing tourist landmark"),
        // 二次元、Cosplay、艺术创作与手办
        TagSpec("anime", "二次元", "anime style character artwork japanese animation art"),
        TagSpec("illustration", "插画", "digital illustration painting artwork concept art"),
        TagSpec("cosplay", "Cosplay", "cosplay photography person dressed as anime game character"),
        TagSpec("comic", "漫画", "manga comic strip panels drawn ink art"),
        TagSpec("sketch", "线稿素描", "pencil sketch monochrome lineart hand drawing"),
        TagSpec("watercolor", "水彩油画", "watercolor or oil painting traditional fine art brush strokes"),
        TagSpec("cyberpunk", "赛博朋克", "cyberpunk neon futuristic sci-fi city glow"),
        TagSpec("fantasy", "奇幻", "fantasy magical epic world castle wings dragon"),
        TagSpec("mecha", "机甲", "mecha giant robot sci-fi armor gundam"),
        TagSpec("traditional_outfit", "古风服饰", "traditional hanfu kimono yukata qipao outfit"),
        TagSpec("figurine", "手办模型", "anime figurine pvc statue toy collectible model"),
        TagSpec("wallpaper", "壁纸", "scenic artistic aesthetic background wallpaper"),
        // 文档、截图与文字类
        TagSpec("screenshot", "截图", "smartphone or computer screen capture app user interface"),
        TagSpec("document", "文档", "paper document receipt invoice form book page text"),
        TagSpec("poster", "海报", "graphic design poster movie cover typography banner"),
        TagSpec("whiteboard", "白板笔记", "whiteboard blackboard handwritten lecture notes slide"),
    )

    val ALL_LABEL_IDS: List<String> = TAGS.map { it.id }

    private val DISPLAY_NAME_ZH: Map<String, String> =
        (DOMAINS.associate { it.id to it.displayZh } + TAGS.associate { it.id to it.displayZh })

    fun displayNameZh(id: String): String = DISPLAY_NAME_ZH[id.lowercase()] ?: id

    /** 所有需要编码的锚点 key → 英文提示词（按固定顺序，便于二进制缓存序列化）。 */
    fun orderedPrompts(): List<Pair<String, String>> = buildList {
        DOMAINS.forEach { add("domain:${it.id}" to it.prompt) }
        TAGS.forEach { add("tag:${it.id}" to it.prompt) }
    }

    /**
     * 纯向量零样本分类：输入归一化图像向量与预计算锚点映射，输出域、主场景与 Top 标签。
     */
    fun classifyEmbedding(
        imageVec: FloatArray,
        anchors: Map<String, FloatArray>,
        maxTags: Int = 5,
        minTagScore: Float = 0.18f,
    ): ClassificationResult? {
        if (imageVec.isEmpty() || anchors.isEmpty()) return null

        var bestDomainId = "photo"
        var bestDomainScore = Float.NEGATIVE_INFINITY
        val allScores = LinkedHashMap<String, Float>()

        for (domain in DOMAINS) {
            val anchor = anchors["domain:${domain.id}"] ?: continue
            val sim = cosine(imageVec, anchor)
            if (sim > bestDomainScore) {
                bestDomainScore = sim
                bestDomainId = domain.id
            }
        }
        if (bestDomainScore == Float.NEGATIVE_INFINITY) return null

        val scoredTags = ArrayList<Pair<TagSpec, Float>>(TAGS.size)
        for (tag in TAGS) {
            val anchor = anchors["tag:${tag.id}"] ?: continue
            val sim = cosine(imageVec, anchor)
            allScores[tag.id] = sim
            scoredTags += tag to sim
        }
        if (scoredTags.isEmpty()) return null
        scoredTags.sortByDescending { it.second }

        val topTag = scoredTags.first()
        val topTags = scoredTags
            .filter { it.second >= minTagScore }
            .take(maxTags)
            .map { it.first.id }
            .ifEmpty { listOf(topTag.first.id) }

        // 若图像明确属于 screenshot / document / comic / cosplay，优先以域或高置信度标签作为主场景，
        // 避免漫画页或截图被误标成 indoor/portrait。
        val topSceneLabel = when {
            bestDomainId in setOf("screenshot", "document", "comic") && bestDomainScore >= 0.22f -> bestDomainId
            bestDomainId == "cosplay" && bestDomainScore >= topTag.second - 0.01f -> "cosplay"
            bestDomainId == "illustration" && topTag.first.id in setOf("portrait", "selfie", "indoor") -> "illustration"
            else -> topTag.first.id
        }
        val topSceneConfidence = allScores[topSceneLabel] ?: topTag.second

        return ClassificationResult(
            mediaDomain = bestDomainId,
            domainConfidence = bestDomainScore.coerceIn(0f, 1f),
            topSceneLabel = topSceneLabel,
            topSceneConfidence = topSceneConfidence.coerceIn(0f, 1f),
            topTags = topTags,
            allScores = allScores,
        )
    }

    /**
     * 为语义主题聚类的质心向量生成可读中文标题（例如「海滩 · 日落」或「二次元 · 奇幻」）。
     */
    fun bestClusterTitle(
        centroid: FloatArray,
        anchors: Map<String, FloatArray>,
        fallbackIndex: Int,
    ): String {
        val ranked = TAGS.mapNotNull { tag ->
            val anchor = anchors["tag:${tag.id}"] ?: return@mapNotNull null
            tag to cosine(centroid, anchor)
        }.sortedByDescending { it.second }
        if (ranked.isEmpty() || ranked.first().second < 0.14f) {
            return "语义主题 ${fallbackIndex + 1}"
        }
        val primary = ranked[0]
        val secondary = ranked.getOrNull(1)
        return if (
            secondary != null &&
            secondary.second >= primary.second - 0.03f &&
            secondary.second >= 0.16f &&
            secondary.first.displayZh != primary.first.displayZh
        ) {
            "${primary.first.displayZh} · ${secondary.first.displayZh}"
        } else {
            "${primary.first.displayZh}主题"
        }
    }

    internal fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normA += av * av
            normB += bv * bv
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-9) (dot / denom).toFloat() else 0f
    }
}
