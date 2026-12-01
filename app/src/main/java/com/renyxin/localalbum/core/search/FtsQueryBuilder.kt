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
     * Android AOSP SQLite 采用标准 FTS4 语法（未启用 `SQLITE_ENABLE_FTS3_PARENTHESIS`），
     * 括号 `()` 会被视为非法/普通字符导致匹配归零；标准语法原生优先级为 `NEAR > OR > 空格(AND)`，
     * 因此无需括号即可精确表达「每词内部按允许列 `OR` / 相邻 `NEAR/0`，词与词之间空格 `AND` 交集」。
     */
    fun buildOrNull(input: String, profile: KeywordSearchProfile): String? {
        val tokens = SEARCH_TOKEN.findAll(input)
            .map { match -> match.value.lowercase(Locale.ROOT) }
            .toList()
        if (tokens.isEmpty()) return null

        val termGroups = tokens.flatMap { token -> termClauses(token, profile) }
        if (termGroups.isEmpty()) return null

        return termGroups.joinToString(" ") { group ->
            group.joinToString(" OR ")
        }
    }

    fun build(input: String, profile: KeywordSearchProfile): String =
        buildOrNull(input, profile) ?: ""

    /**
     * CJK 片段（unicode61 分词不可拆）走 [FtsTextCodec] 的字/二元词组方案，并严格限定到 [KeywordSearchProfile.columns]：
     * - 1~2 字精确词元：`col:词`（SQLite FTS4 不支持 FTS5 的 `col:"..."` 短语前缀语法）；
     * - ≥3 字连续串：`col:bg1 NEAR/0 col:bg2 ...`，同时保证列隔离与 0 间隔相邻匹配（`NEAR/0` 优先级高于 `OR`）；
     * Full 版覆盖 `fileName/parentPath/make/model/ocrText`，Lite 版绝不命中导入的 `ocrText`。
     */
    private fun termClauses(token: String, profile: KeywordSearchProfile): List<List<String>> =
        FtsTextCodec.queryTerms(token).map { term ->
            when (term) {
                is FtsTextCodec.QueryTerm.CjkExact ->
                    profile.columns.map { column -> "$column:${term.token}" }
                is FtsTextCodec.QueryTerm.CjkPhrase ->
                    profile.columns.map { column ->
                        term.bigrams.joinToString(" NEAR/0 ") { "$column:$it" }
                    }
                is FtsTextCodec.QueryTerm.Other ->
                    profile.columns.map { column -> "$column:${term.token}*" }
            }
        }

    // 与 SQLite unicode61 分词器对齐：下划线视为词分隔符，使 IMG_2025_1200 等文件名分段命中
    private val SEARCH_TOKEN = Regex("""[\p{L}\p{N}][\p{L}\p{N}\p{M}]*""")
}
