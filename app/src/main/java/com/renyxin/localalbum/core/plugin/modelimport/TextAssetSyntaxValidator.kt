package com.renyxin.localalbum.core.plugin.modelimport

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * 纯 Kotlin 轻量文本词表与 SentencePiece `ModelProto` 线格式校验辅助（零 `full`-only 依赖）。
 */
internal object TextAssetSyntaxValidator {

    fun decodeStrictUtf8(file: File, role: String): String {
        val bytes = file.readBytes()
        return decodeStrictUtf8(bytes, role)
    }

    fun decodeStrictUtf8(bytes: ByteArray, role: String): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: Exception) {
            throw ModelImportException("$role 包含非法 UTF-8 字节序列: ${e.message}", e)
        }
    }

    /**
     * 校验 SentencePiece `.model` 二进制 `ModelProto` 线格式，确保包含至少一条有效 UTF-8 `pieces` 条目。
     */
    fun validateSentencePieceModelProto(file: File): Int {
        if (!file.isFile || file.length() <= 0L) {
            throw ModelImportException("spModel 文件不存在或为空: ${file.name}")
        }
        return validateSentencePieceModelProto(file.readBytes())
    }

    fun validateSentencePieceModelProto(bytes: ByteArray): Int {
        if (bytes.isEmpty()) {
            throw ModelImportException("spModel 不能为空")
        }
        var pos = 0
        val end = bytes.size
        var piecesCount = 0
        while (pos < end) {
            val (tag, nextPos) = readVarint(bytes, pos, end, "spModel")
            pos = nextPos
            val fieldNum = tag ushr 3
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum <= 0L) {
                throw ModelImportException("spModel 包含非法字段号 $fieldNum")
            }
            if (fieldNum == 1L && wireType != 2) {
                throw ModelImportException("spModel pieces 条目必须为 wireType=2，实际 wireType=$wireType")
            }
            if (fieldNum == 2L && wireType != 2) {
                throw ModelImportException("spModel TrainerSpec 必须为 wireType=2，实际 wireType=$wireType")
            }
            when (wireType) {
                0 -> {
                    pos = readVarint(bytes, pos, end, "spModel").second
                }
                1 -> {
                    if (pos + 8 > end) throw ModelImportException("spModel 64-bit 字段 $fieldNum 截断")
                    pos += 8
                }
                2 -> {
                    val (lenLong, bodyStart) = readVarint(bytes, pos, end, "spModel")
                    if (lenLong < 0L || lenLong > (end - bodyStart).toLong()) {
                        throw ModelImportException("spModel 字段 $fieldNum 长度越界")
                    }
                    val len = lenLong.toInt()
                    if (fieldNum == 1L) {
                        if (len <= 0) {
                            throw ModelImportException("spModel pieces 条目不能为空")
                        }
                        validateSentencePieceEntry(bytes, bodyStart, bodyStart + len)
                        piecesCount++
                    } else if (fieldNum == 2L) {
                        validateWireFraming(bytes, bodyStart, bodyStart + len, "spModel.trainerSpec")
                    }
                    pos = bodyStart + len
                }
                5 -> {
                    if (pos + 4 > end) throw ModelImportException("spModel 32-bit 字段 $fieldNum 截断")
                    pos += 4
                }
                else -> {
                    throw ModelImportException("spModel 包含不支持的 Protobuf wireType=$wireType (field=$fieldNum)")
                }
            }
        }
        if (piecesCount <= 0) {
            throw ModelImportException("spModel ModelProto 未包含任何 SentencePiece pieces")
        }
        return piecesCount
    }

    private fun validateWireFraming(bytes: ByteArray, start: Int, end: Int, context: String) {
        var pos = start
        while (pos < end) {
            val (tag, nextPos) = readVarint(bytes, pos, end, context)
            pos = nextPos
            val fieldNum = tag ushr 3
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum <= 0L) {
                throw ModelImportException("$context 包含非法字段号 $fieldNum")
            }
            when (wireType) {
                0 -> pos = readVarint(bytes, pos, end, context).second
                1 -> {
                    if (pos + 8 > end) throw ModelImportException("$context 64-bit 字段 $fieldNum 截断")
                    pos += 8
                }
                2 -> {
                    val (lenLong, bodyStart) = readVarint(bytes, pos, end, context)
                    if (lenLong < 0L || lenLong > (end - bodyStart).toLong()) {
                        throw ModelImportException("$context 字段 $fieldNum 长度越界")
                    }
                    pos = bodyStart + lenLong.toInt()
                }
                5 -> {
                    if (pos + 4 > end) throw ModelImportException("$context 32-bit 字段 $fieldNum 截断")
                    pos += 4
                }
                else -> {
                    throw ModelImportException("$context 包含不支持的 Protobuf wireType=$wireType (field=$fieldNum)")
                }
            }
        }
    }

    private fun validateSentencePieceEntry(bytes: ByteArray, start: Int, end: Int) {
        var pos = start
        var foundPiece = false
        while (pos < end) {
            val (tag, nextPos) = readVarint(bytes, pos, end, "spModel.pieces")
            pos = nextPos
            val fieldNum = tag ushr 3
            val wireType = (tag and 0x7L).toInt()
            if (fieldNum <= 0L) {
                throw ModelImportException("spModel.pieces 包含非法字段号 $fieldNum")
            }
            when (wireType) {
                0 -> pos = readVarint(bytes, pos, end, "spModel.pieces").second
                1 -> {
                    if (pos + 8 > end) throw ModelImportException("spModel.pieces 64-bit 字段截断")
                    pos += 8
                }
                2 -> {
                    val (lenLong, bodyStart) = readVarint(bytes, pos, end, "spModel.pieces")
                    if (lenLong < 0L || lenLong > (end - bodyStart).toLong()) {
                        throw ModelImportException("spModel.pieces 字段长度越界")
                    }
                    val len = lenLong.toInt()
                    if (fieldNum == 1L) {
                        decodeStrictUtf8(bytes.copyOfRange(bodyStart, bodyStart + len), "spModel.pieces.piece")
                        foundPiece = true
                    }
                    pos = bodyStart + len
                }
                5 -> {
                    if (pos + 4 > end) throw ModelImportException("spModel.pieces 32-bit 字段截断")
                    pos += 4
                }
                else -> {
                    throw ModelImportException("spModel.pieces 包含不支持的 wireType=$wireType")
                }
            }
        }
        if (!foundPiece) {
            throw ModelImportException("spModel.pieces 条目缺少 piece 文本字段")
        }
    }

    private fun readVarint(bytes: ByteArray, offset: Int, end: Int, context: String): Pair<Long, Int> {
        var pos = offset
        var value = 0L
        var shift = 0
        for (i in 0 until 10) {
            if (pos >= end) {
                throw ModelImportException("$context Protobuf varint 意外截断")
            }
            val b = bytes[pos++].toInt() and 0xFF
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return value to pos
            }
            shift += 7
        }
        throw ModelImportException("$context Protobuf varint 超过 10 字节")
    }
}
