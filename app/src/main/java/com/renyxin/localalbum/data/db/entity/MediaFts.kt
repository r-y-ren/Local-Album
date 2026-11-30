package com.renyxin.localalbum.data.db.entity

import androidx.room.Entity
import androidx.room.Fts4
import com.renyxin.localalbum.core.search.FtsTextCodec

/**
 * FTS4 全文索引虚拟表 (独立表, 带 Unicode 分词器)。
 * 对 fileName、parentPath、ocrText、make、model 建立全文索引以支持高速搜索。
 * 使用 unicode61 分词器，支持中文等 Unicode 字符的 tokenization。
 * kapt 不支持 @Fts4(contentEntity=...) 跨类引用，
 * 因此使用独立 FTS4 表，由 DAO 手动维护索引数据。
 */
@Fts4(tokenizer = "unicode61")
@Entity(tableName = "media_items_fts")
data class MediaFts(
    val filePath: String,
    val fileName: String,
    val parentPath: String,
    val ocrText: String?,
    val make: String?,
    val model: String?,
)

/**
 * 统一的 FTS 行构造入口：所有文本列先经 [FtsTextCodec.indexable] 展开
 * （汉字按字 + 二元词组），使中文子串可通过短语查询命中；拉丁片段原样保留。
 * 原始文本以 media_items 主表为准，FTS 内容是可再生的派生数据。
 */
fun indexedMediaFts(
    filePath: String,
    fileName: String?,
    parentPath: String?,
    ocrText: String?,
    make: String?,
    model: String?,
): MediaFts = MediaFts(
    filePath = filePath,
    fileName = FtsTextCodec.indexable(fileName),
    parentPath = FtsTextCodec.indexable(parentPath),
    ocrText = FtsTextCodec.indexable(ocrText),
    make = make,
    model = model,
)

/** 域标识到中文检索别名的映射，使关键词搜索直接命中英文 `mediaDomain` 字段。 */
private val DOMAIN_SEARCH_ALIASES: Map<String, String> = mapOf(
    "photo" to "实拍 照片 摄影",
    "illustration" to "二次元 插画 动漫 绘画 图画",
    "cosplay" to "角色扮演 漫展",
    "comic" to "漫画 黑白漫",
    "render3d" to "3D 渲染 CG",
    "screenshot" to "截图 截屏",
    "document" to "文档 扫描 资料",
)

/** 场景标识到中文检索别名的映射，使关键词搜索直接命中英文 `sceneType` 字段。 */
private val SCENE_SEARCH_ALIASES: Map<String, String> = mapOf(
    "nature" to "自然 风景 户外",
    "landscape" to "风景 自然 山水",
    "beach" to "海滩 海边 沙滩 大海",
    "mountain" to "山脉 高山 雪山",
    "sunset" to "日落 夕阳 晚霞",
    "flower" to "花朵 鲜花 植物 花卉",
    "food" to "美食 食物 餐饮",
    "drink" to "饮品 咖啡 奶茶",
    "animal" to "动物 宠物 猫咪 狗狗",
    "pet" to "宠物 动物",
    "cat" to "猫咪 猫 宠物",
    "dog" to "狗狗 狗 宠物",
    "architecture" to "建筑 城市 街景",
    "city" to "城市 街景 建筑",
    "vehicle" to "交通 汽车 载具",
    "people" to "人物 人像 肖像",
    "portrait" to "人像 肖像 人物",
    "selfie" to "自拍 人像",
    "group_photo" to "合照 全家福",
    "night" to "夜景 夜晚 星空",
    "water" to "水景 湖泊 河流",
    "document" to "文档 纸质",
    "screenshot" to "截图 屏幕",
    "anime" to "二次元 动漫 插画",
    "illustration" to "插画 二次元",
    "comic" to "漫画",
    "cosplay" to "角色扮演",
)

/**
 * 主表实体 → FTS 行的便捷入口（扫描提交与 AI/人物/AIGC 同步路径统一使用）。
 *
 * 将 OCR、场景、域标签（含中文检索别名）、AI 标签、AIGC 提示词与模型名以及可选的人物名称合并写入
 * 派生列 `media_items_fts.ocrText`：Full 版关键词与混合搜索可一步命中全部元数据，
 * Lite 版 [com.renyxin.localalbum.core.search.KeywordSearchProfile.LITE] 仍按既有契约跳过该列。
 */
fun indexedMediaFtsOf(
    entity: MediaEntity,
    personNames: String? = null,
    userTagNames: String? = null,
): MediaFts {
    val domainAlias = entity.mediaDomain?.lowercase()?.let(DOMAIN_SEARCH_ALIASES::get)
    val sceneAlias = entity.sceneType?.lowercase()?.let(SCENE_SEARCH_ALIASES::get)
    val aigcAlias = if (!entity.aigcModel.isNullOrBlank() || !entity.aigcPrompt.isNullOrBlank()) {
        "aigc AI绘画"
    } else {
        null
    }
    val enrichedText = listOfNotNull(
        entity.ocrText,
        entity.sceneType,
        sceneAlias,
        entity.mediaDomain,
        domainAlias,
        entity.aiLabels,
        entity.aigcPrompt,
        entity.aigcModel,
        aigcAlias,
        personNames,
        userTagNames,
    ).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null }
    return indexedMediaFts(
        filePath = entity.filePath,
        fileName = entity.fileName,
        parentPath = entity.parentPath,
        ocrText = enrichedText,
        make = entity.make,
        model = entity.model,
    )
}
