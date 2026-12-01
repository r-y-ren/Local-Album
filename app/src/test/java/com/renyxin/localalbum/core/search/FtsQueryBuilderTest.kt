package com.renyxin.localalbum.core.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FtsQueryBuilderTest {
    @Test
    fun `lite query includes basic and directory columns with AND between words and never imported AI columns`() {
        val query = FtsQueryBuilder.build("Camera Trips", KeywordSearchProfile.LITE)

        listOf("fileName", "parentPath", "make", "model").forEach { column ->
            assertTrue("Lite query must include $column", "$column:camera*" in query)
            assertTrue("Lite query must include $column for every token", "$column:trips*" in query)
        }
        assertFalse("AOSP Android FTS4 standard syntax must not emit parentheses", '(' in query || ')' in query)
        assertTrue("Multi-word queries must separate token OR-groups by implicit AND space", "model:camera* fileName:trips*" in query)
        assertFalse("Lite query must not match imported OCR", "ocrText:" in query)
        assertFalse("Lite query must not match scene data", "sceneType:" in query)
        assertFalse("Lite query must not match semantic data", "embedding" in query)
    }

    @Test
    fun `full query retains OCR while sharing parent path search`() {
        val query = FtsQueryBuilder.build("sunset", KeywordSearchProfile.FULL)

        assertTrue("parentPath:sunset*" in query)
        assertTrue("ocrText:sunset*" in query)
        assertFalse("Single token does not need outer parens", query.startsWith("("))
    }

    @Test
    fun `untrusted syntax is reduced to safe qualified prefix tokens`() {
        val query = FtsQueryBuilder.build("ocrText:\"secret\" OR *", KeywordSearchProfile.LITE)

        assertFalse("Lite profile cannot be escaped into the OCR column", "ocrText:secret" in query)
        assertFalse("user query grammar must be removed", '"' in query)
        assertFalse("parentheses must not appear in query", '(' in query || ')' in query)
        val clauses = query
            .split(" ")
            .filter { it.isNotBlank() && it != "OR" }
        assertTrue(clauses.isNotEmpty())
        assertTrue(clauses.all { clause ->
            clause.startsWith("fileName:") || clause.startsWith("parentPath:") ||
                clause.startsWith("make:") || clause.startsWith("model:")
        })
        assertTrue("operator-shaped input must remain a lowercase token", "fileName:or*" in query)
    }

    @Test
    fun `underscore filenames split into AND token groups matching unicode61`() {
        val query = FtsQueryBuilder.build("IMG_2025_1200", KeywordSearchProfile.LITE)
        assertTrue("fileName:img*" in query)
        assertTrue("fileName:2025*" in query)
        assertTrue("fileName:1200*" in query)
        assertFalse("underscore must not stay glued in prefix token", "img_2025" in query)
        assertFalse('(' in query || ')' in query)
    }

    @Test
    fun `blank or punctuation only returns null from buildOrNull`() {
        assertNull(FtsQueryBuilder.buildOrNull("   ", KeywordSearchProfile.FULL))
        assertNull(FtsQueryBuilder.buildOrNull("*** \"\" ---", KeywordSearchProfile.LITE))
        assertEquals("", FtsQueryBuilder.build("   ", KeywordSearchProfile.FULL))
    }

    @Test
    fun `single cjk char queries exact column-qualified token without prefix star`() {
        val query = FtsQueryBuilder.build("天", KeywordSearchProfile.FULL)
        // 单字走 FTS4 原生列限定精确 token（不带 * 前缀，避免二元词组大量误命中）
        assertTrue("fileName:天" in query)
        assertTrue("ocrText:天" in query)
        assertFalse("*" in query)
    }

    @Test
    fun `two cjk char queries exact column-qualified bigram and excludes ocrText on lite`() {
        val query = FtsQueryBuilder.build("天气", KeywordSearchProfile.LITE)
        assertTrue("fileName:天气" in query)
        assertTrue("parentPath:天气" in query)
        assertFalse("Lite CJK query must never match ocrText", "ocrText:" in query)
        assertFalse("*" in query)
    }

    @Test
    fun `long cjk phrase becomes column-qualified adjacent bigram phrase query`() {
        val fullQuery = FtsQueryBuilder.build("天气很好", KeywordSearchProfile.FULL)
        assertTrue("fileName:天气 NEAR/0 fileName:气很 NEAR/0 fileName:很好" in fullQuery)
        assertTrue("ocrText:天气 NEAR/0 ocrText:气很 NEAR/0 ocrText:很好" in fullQuery)
        assertFalse('(' in fullQuery || ')' in fullQuery)

        val liteQuery = FtsQueryBuilder.build("天气很好", KeywordSearchProfile.LITE)
        assertTrue("fileName:天气 NEAR/0 fileName:气很 NEAR/0 fileName:很好" in liteQuery)
        assertFalse("Lite CJK phrase must never match ocrText", "ocrText:" in liteQuery)
        assertFalse('(' in liteQuery || ')' in liteQuery)
    }

    @Test
    fun `multi cjk words use implicit AND instead of OR`() {
        val query = FtsQueryBuilder.build("东京 夜景", KeywordSearchProfile.FULL)
        assertTrue("fileName:东京" in query)
        assertTrue("fileName:夜景" in query)
        assertTrue("Multi-word CJK queries must separate OR-groups by implicit AND space", "ocrText:东京 fileName:夜景" in query)
        assertFalse('(' in query || ')' in query)
    }

    @Test
    fun `mixed latin and cjk tokens keep their respective strategies with AND`() {
        val query = FtsQueryBuilder.build("sunset 天气", KeywordSearchProfile.FULL)
        assertTrue("ocrText:sunset*" in query)
        assertTrue("ocrText:天气" in query)
        assertTrue("ocrText:sunset* fileName:天气" in query)
        assertFalse('(' in query || ')' in query)
    }
}
