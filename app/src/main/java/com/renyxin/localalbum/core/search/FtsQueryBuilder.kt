package com.renyxin.localalbum.core.search

import java.util.Locale

/**
 * Keyword-search columns are an edition capability, not a property of imported data.
 *
 * Both editions share one FTS table so Full AI rows can survive a Full -> Lite -> Full backup
 * round-trip. Lite deliberately omits OCR from MATCH expressions even when an imported row still
 * contains ocrText.
 */
enum class KeywordSearchProfile(internal val columns: List<String>) {
    FULL(listOf("fileName", "parentPath", "make", "model", "ocrText")),
    LITE(listOf("fileName", "parentPath", "make", "model")),
}

/** Builds a column-qualified FTS4 query from untrusted user text. */
internal object FtsQueryBuilder {
    /**
     * 将用户输入构造成安全的 FTS4 MATCH 表达式；若输入不含任何可检索词元（空白/纯符号），返回 null，
     * 供调用方安全跳过 `MATCH` 子句（例如执行“纯条件筛选浏览”）。
     *
     * 多词语义：每个词在允许列间按 `OR` 匹配，词与词之间用空格（FTS4 隐式 `AND`）取交集，
     * 避免搜索 "东京 夜景" 或 "Sony 2025" 退化为全库并集噪音。
     */
    fun buildOrNull(input: String, profile: KeywordSearchProfile): String? {
        val tokens = SEARCH_TOKEN.findAll(input)
            .map { match -> match.value.lowercase(Locale.ROOT) }
            .toList()
        if (tokens.isEmpty()) return null

        val termGroups = tokens.flatMap { token -> termClauses(token, profile) }
        if (termGroups.isEmpty()) return null

        if (termGroups.size == 1) {
            return termGroups.first().joinToString(" OR ")
        }
        return termGroups.joinToString(" ") { group ->
            if (group.size == 1) group.first() else "(${group.joinToString(" OR ")})"
        }
    }

    fun build(input: String, profile: KeywordSearchProfile): String =
        buildOrNull(input, profile) ?: ""

    /**
     * CJK 片段（unicode61 分词不可拆）走 [FtsTextCodec] 的字/二元词组方案：
     * 短语不带列过滤——FTS4 不支持 `col:"..."` 组合，且中文本就应跨列命中
     * （搜"真人"同时找文件夹名与 OCR 文本）。拉丁片段保持列限定前缀匹配。
     */
    private fun termClauses(token: String, profile: KeywordSearchProfile): List<List<String>> =
        FtsTextCodec.queryTerms(token).map { term ->
            when (term) {
                is FtsTextCodec.QueryTerm.CjkExact -> listOf("\"${term.token}\"")
                is FtsTextCodec.QueryTerm.CjkPhrase ->
                    listOf("\"${term.bigrams.joinToString(" ")}\"")
                is FtsTextCodec.QueryTerm.Other ->
                    profile.columns.map { column -> "$column:${term.token}*" }
            }
        }

    // 与 SQLite unicode61 分词器对齐：下划线视为词分隔符，使 IMG_2025_1200 等文件名分段命中
    private val SEARCH_TOKEN = Regex("""[\p{L}\p{N}][\p{L}\p{N}\p{M}]*""")
}
