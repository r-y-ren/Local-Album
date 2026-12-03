package com.renyxin.localalbum.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class DescribeFailureTest {
    @Test
    fun `null or blank errors are unknown`() {
        assertEquals("未知错误", describeFailure(null))
        assertEquals("未知错误", describeFailure(""))
        assertEquals("未知错误", describeFailure("  "))
    }

    @Test
    fun `single stage batch summary expands to readable text`() {
        assertEquals(
            "语义分析 失败（该批共 19 个文件）",
            describeFailure("core:semantic:19"),
        )
        assertEquals(
            "文字识别 失败（该批共 2 个文件）",
            describeFailure("core:ocr:2"),
        )
    }

    @Test
    fun `multi stage batch summaries are split and deduplicated`() {
        assertEquals(
            "语义分析 失败（该批共 1 个文件）；人脸识别 失败（该批共 3 个文件）",
            describeFailure("core:semantic:1,core:face:3"),
        )
        assertEquals(
            "语义分析 失败（该批共 1 个文件）",
            describeFailure("core:semantic:1,core:semantic:1"),
        )
    }

    @Test
    fun `known single point error codes are translated`() {
        assertEquals("图像解码失败或模型未产出结果", describeFailure("semantic_empty_vector"))
        assertEquals("图像解码失败", describeFailure("decode_failed"))
        assertEquals("缩略图解码或源文件校验失败", describeFailure("decode_or_source_validation_failed"))
        assertEquals("无权限读取（可能位于隐私空间或受系统限制）", describeFailure("permission_denied"))
        assertEquals("源文件不存在或已被移动", describeFailure("source_missing"))
        assertEquals("无法打开源文件", describeFailure("source_open_failed"))
        assertEquals("文件在读取期间已变更，重新扫描即可恢复", describeFailure("source_changed_before_decode"))
        assertEquals("文件在读取期间已变更，重新扫描即可恢复", describeFailure("source_changed_after_decode"))
        assertEquals("视频抽帧超时", describeFailure("video_decode_timeout"))
        assertEquals("视频解码失败或格式不受支持", describeFailure("video_decode_failed"))
        assertEquals("内存不足，可稍后重试", describeFailure("out_of_memory"))
        assertEquals("缩略图缓存写入失败", describeFailure("staging_validation_failed"))
        assertEquals("缩略图缓存写入失败", describeFailure("atomic_install_failed"))
    }

    @Test
    fun `preview failure labels distinguish permission, missing, timeout, and decode`() {
        assertEquals("无权访问", previewFailureLabel("permission_denied"))
        assertEquals("文件缺失", previewFailureLabel("source_missing"))
        assertEquals("加载超时", previewFailureLabel("video_decode_timeout"))
        assertEquals("无法解码", previewFailureLabel("decode_failed"))
        assertEquals("无法解码", previewFailureLabel(null))
    }

    @Test
    fun `unknown tokens pass through verbatim`() {
        assertEquals("IllegalStateException", describeFailure("IllegalStateException"))
        assertEquals(
            "missing_stages:core:face",
            describeFailure("missing_stages:core:face"),
        )
    }
}
