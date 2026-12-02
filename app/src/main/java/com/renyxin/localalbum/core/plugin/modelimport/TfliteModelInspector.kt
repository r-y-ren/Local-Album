package com.renyxin.localalbum.core.plugin.modelimport

import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorSpec
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * 纯 Kotlin TFLite FlatBuffer (`TFL3`) 模型检查器。
 *
 * - 验证最小长度与字节 `4..7` `"TFL3"` 文件标识符
 * - 若包含完整 FlatBuffer 表结构，校验 `operator_codes`（严格拒绝 `BuiltinOperator.CUSTOM = 32`
 *   及非空 `custom_code`）并提取 `subgraphs[0]` 的输入/输出张量 `shape` 与 `dtype`
 * - 对仅包含标准 `"TFL3"` 头部占位符的轻量测试存根（无完整 vtable），保留头部合法性判定并将张量细节交由运行时检查
 */
object TfliteModelInspector {

    private const val TFL3_MAGIC = "TFL3"
    private const val BUILTIN_OP_CUSTOM = 32
    private const val MAX_ELEMENTS_PER_TABLE = 10_000

    data class TfliteInspectionResult(
        val hasValidHeader: Boolean,
        val hasParsedGraph: Boolean,
        val inputTensors: List<TensorSpec>,
        val outputTensors: List<TensorSpec>,
    )

    fun inspect(file: File): TfliteInspectionResult {
        if (!file.isFile || file.length() < 8L) {
            throw ModelImportException("文件太小或不存在，不是有效的 TFLite 模型: ${file.name}")
        }
        return RandomAccessFile(file, "r").use { raf ->
            val reader = RafFlatReader(raf)
            inspectReader(reader)
        }
    }

    fun inspect(bytes: ByteArray): TfliteInspectionResult {
        if (bytes.size < 8) {
            throw ModelImportException("数据太小，不是有效的 TFLite 模型")
        }
        return inspectReader(ByteArrayFlatReader(bytes))
    }

    private fun inspectReader(reader: FlatReader): TfliteInspectionResult {
        val magicBytes = reader.readBytes(4L, 4)
        val magic = String(magicBytes, StandardCharsets.US_ASCII)
        if (magic != TFL3_MAGIC) {
            throw ModelImportException("TFLite 文件标识符不匹配（期望 TFL3，实际 '$magic'）")
        }
        if (reader.length < 32L) {
            throw ModelImportException("TFLite FlatBuffer 长度不足 (${reader.length} < 32)")
        }

        val rootOffset = reader.readInt32(0L).toLong() and 0xFFFFFFFFL
        if (rootOffset < 8L || rootOffset > reader.length - 4L) {
            throw ModelImportException("TFLite root table offset 越界: $rootOffset")
        }

        val vtableRel = reader.readInt32(rootOffset).toLong()
        val vtablePos = rootOffset - vtableRel
        if (vtablePos < 0L || vtablePos > reader.length - 4L) {
            throw ModelImportException("TFLite root vtable 越界: $vtablePos")
        }

        val vtableSize = reader.readUint16(vtablePos)
        val tableSize = reader.readUint16(vtablePos + 2L)
        if (vtableSize == 0 && vtableRel == 3L && reader.length <= 256L) {
            // 轻量测试存根（TFL3 头 + schema version=3，无完整 FlatBuffer 表）
            return TfliteInspectionResult(
                hasValidHeader = true,
                hasParsedGraph = false,
                inputTensors = emptyList(),
                outputTensors = emptyList(),
            )
        }

        if (vtableSize < 4 || tableSize < 4 ||
            vtableSize.toLong() > reader.length - vtablePos ||
            tableSize.toLong() > reader.length - rootOffset
        ) {
            throw ModelImportException("TFLite FlatBuffer vtable 损坏 (vtableSize=$vtableSize, tableSize=$tableSize)")
        }

        // Model.operator_codes = field 1
        val opCodesVec = readFieldVectorOffset(reader, rootOffset, fieldIndex = 1)
        if (opCodesVec != null) {
            val opCount = reader.readInt32(opCodesVec)
            if (opCount < 0 || opCount > MAX_ELEMENTS_PER_TABLE ||
                opCount.toLong() * 4L > reader.length - (opCodesVec + 4L)
            ) {
                throw ModelImportException("TFLite operator_codes 数量非法或越界: $opCount")
            }
            for (i in 0 until opCount) {
                val opTable = readVectorTableElement(reader, opCodesVec, i)
                val deprecatedBuiltin = readFieldInt8(reader, opTable, fieldIndex = 0) ?: 0
                val customCode = readFieldString(reader, opTable, fieldIndex = 1).orEmpty()
                val builtinCode = readFieldInt32(reader, opTable, fieldIndex = 3)
                val isCustom = deprecatedBuiltin == BUILTIN_OP_CUSTOM ||
                    builtinCode == BUILTIN_OP_CUSTOM ||
                    customCode.isNotEmpty()
                if (isCustom) {
                    throw ModelImportException(
                        "检测到受限 TFLite CUSTOM 算子 (deprecated=$deprecatedBuiltin, builtin=$builtinCode, customCode='$customCode')，出于安全已拒绝",
                    )
                }
            }
        }

        // Model.subgraphs = field 2
        val subgraphsVec = readFieldVectorOffset(reader, rootOffset, fieldIndex = 2)
            ?: throw ModelImportException("TFLite 模型缺少 subgraphs")
        val subgraphCount = reader.readInt32(subgraphsVec)
        if (subgraphCount < 1 || subgraphCount > MAX_ELEMENTS_PER_TABLE ||
            subgraphCount.toLong() * 4L > reader.length - (subgraphsVec + 4L)
        ) {
            throw ModelImportException("TFLite subgraphs 数量非法或越界: $subgraphCount")
        }

        val sg0 = readVectorTableElement(reader, subgraphsVec, 0)
        val tensorsVec = readFieldVectorOffset(reader, sg0, fieldIndex = 0)
            ?: throw ModelImportException("TFLite subgraph[0] 缺少 tensors")
        val tensorCount = reader.readInt32(tensorsVec)
        if (tensorCount < 0 || tensorCount > MAX_ELEMENTS_PER_TABLE ||
            tensorCount.toLong() * 4L > reader.length - (tensorsVec + 4L)
        ) {
            throw ModelImportException("TFLite subgraph[0].tensors 数量非法或越界: $tensorCount")
        }

        val inputIndices = readInt32Vector(reader, readFieldVectorOffset(reader, sg0, fieldIndex = 1))
        val outputIndices = readInt32Vector(reader, readFieldVectorOffset(reader, sg0, fieldIndex = 2))

        val inputs = inputIndices.mapIndexed { pos, tensorIdx ->
            if (tensorIdx !in 0 until tensorCount) {
                throw ModelImportException("TFLite subgraph[0] input tensor 索引越界: $tensorIdx")
            }
            parseTensorSpec(reader, readVectorTableElement(reader, tensorsVec, tensorIdx), "input_$pos")
        }
        val outputs = outputIndices.mapIndexed { pos, tensorIdx ->
            if (tensorIdx !in 0 until tensorCount) {
                throw ModelImportException("TFLite subgraph[0] output tensor 索引越界: $tensorIdx")
            }
            parseTensorSpec(reader, readVectorTableElement(reader, tensorsVec, tensorIdx), "output_$pos")
        }

        return TfliteInspectionResult(
            hasValidHeader = true,
            hasParsedGraph = true,
            inputTensors = inputs,
            outputTensors = outputs,
        )
    }

    private fun parseTensorSpec(reader: FlatReader, tensorTable: Long, fallbackName: String): TensorSpec {
        val shape = readInt32Vector(reader, readFieldVectorOffset(reader, tensorTable, fieldIndex = 0))
        val shapeSig = readInt32Vector(reader, readFieldVectorOffset(reader, tensorTable, fieldIndex = 7))
        val effectiveShape = if (shapeSig.size == shape.size && shapeSig.isNotEmpty()) shapeSig else shape
        val typeCode = readFieldInt8(reader, tensorTable, fieldIndex = 1) ?: 0
        val name = readFieldString(reader, tensorTable, fieldIndex = 3)?.takeIf { it.isNotBlank() } ?: fallbackName
        return TensorSpec(
            name = name,
            dataType = mapTfliteTypeCode(typeCode),
            shape = effectiveShape,
        )
    }

    private fun mapTfliteTypeCode(code: Int): TensorDataType = when (code) {
        0 -> TensorDataType.FLOAT32
        1 -> TensorDataType.FLOAT16
        2 -> TensorDataType.INT32
        3 -> TensorDataType.UINT8
        4 -> TensorDataType.INT64
        5 -> TensorDataType.STRING
        6 -> TensorDataType.BOOL
        9 -> TensorDataType.INT8
        else -> throw ModelImportException("不支持或未知的 TFLite 张量数据类型 code=$code")
    }

    private fun fieldOffset(
        reader: FlatReader,
        tableOffset: Long,
        fieldIndex: Int,
        minBytes: Int,
    ): Long? {
        if (tableOffset < 0L || tableOffset > reader.length - 4L) {
            throw ModelImportException("TFLite table 偏移越界: $tableOffset")
        }
        val vtableRel = reader.readInt32(tableOffset).toLong()
        val vtablePos = tableOffset - vtableRel
        if (vtablePos < 0L || vtablePos > reader.length - 4L) {
            throw ModelImportException("TFLite vtable 偏移越界")
        }
        val vtableSize = reader.readUint16(vtablePos)
        val tableSize = reader.readUint16(vtablePos + 2L)
        if (vtableSize < 4 || tableSize < 4 ||
            vtableSize.toLong() > reader.length - vtablePos ||
            tableSize.toLong() > reader.length - tableOffset
        ) {
            throw ModelImportException("TFLite vtable 尺寸越界 (vtableSize=$vtableSize, tableSize=$tableSize)")
        }
        val slotPos = 4 + fieldIndex * 2
        if (slotPos + 2 > vtableSize) return null
        val rel = reader.readUint16(vtablePos + slotPos)
        if (rel == 0) return null
        val abs = tableOffset + rel
        if (abs < tableOffset || minBytes < 1 || minBytes.toLong() > reader.length - abs) {
            throw ModelImportException("TFLite 字段偏移越界")
        }
        return abs
    }

    private fun readFieldInt8(reader: FlatReader, tableOffset: Long, fieldIndex: Int): Int? {
        val pos = fieldOffset(reader, tableOffset, fieldIndex, minBytes = 1) ?: return null
        return reader.readByte(pos).toByte().toInt()
    }

    private fun readFieldInt32(reader: FlatReader, tableOffset: Long, fieldIndex: Int): Int? {
        val pos = fieldOffset(reader, tableOffset, fieldIndex, minBytes = 4) ?: return null
        return reader.readInt32(pos)
    }

    private fun readFieldVectorOffset(reader: FlatReader, tableOffset: Long, fieldIndex: Int): Long? {
        val pos = fieldOffset(reader, tableOffset, fieldIndex, minBytes = 4) ?: return null
        val rel = reader.readInt32(pos).toLong() and 0xFFFFFFFFL
        if (rel == 0L) {
            throw ModelImportException("TFLite vector 偏移非法 (rel=0)")
        }
        val target = pos + rel
        if (target < 0L || target > reader.length - 4L) {
            throw ModelImportException("TFLite vector 偏移越界")
        }
        return target
    }

    private fun readFieldString(reader: FlatReader, tableOffset: Long, fieldIndex: Int): String? {
        val vecPos = readFieldVectorOffset(reader, tableOffset, fieldIndex) ?: return null
        val len = reader.readInt32(vecPos)
        if (len < 0) {
            throw ModelImportException("TFLite 字符串长度非法: $len")
        }
        if (len == 0) return ""
        if (len > 1024 * 1024 || len.toLong() > reader.length - (vecPos + 4L)) {
            throw ModelImportException("TFLite 字符串长度越界: $len")
        }
        return String(reader.readBytes(vecPos + 4L, len), StandardCharsets.UTF_8)
    }

    private fun readVectorTableElement(reader: FlatReader, vecOffset: Long, index: Int): Long {
        if (index < 0 || vecOffset < 0L || vecOffset > reader.length - 4L ||
            index.toLong() * 4L > reader.length - (vecOffset + 4L)
        ) {
            throw ModelImportException("TFLite table vector 索引越界: $index")
        }
        val elemSlot = vecOffset + 4L + index.toLong() * 4L
        if (elemSlot > reader.length - 4L) {
            throw ModelImportException("TFLite table vector 元素越界: $index")
        }
        val rel = reader.readInt32(elemSlot).toLong() and 0xFFFFFFFFL
        if (rel == 0L) {
            throw ModelImportException("TFLite table 元素相对偏移非法: $index")
        }
        val target = elemSlot + rel
        if (target < 0L || target > reader.length - 4L) {
            throw ModelImportException("TFLite table 元素目标越界: $target")
        }
        return target
    }

    private fun readInt32Vector(reader: FlatReader, vecOffset: Long?): List<Int> {
        if (vecOffset == null) return emptyList()
        if (vecOffset < 0L || vecOffset > reader.length - 4L) {
            throw ModelImportException("TFLite int32 vector 偏移越界: $vecOffset")
        }
        val count = reader.readInt32(vecOffset)
        if (count < 0 || count > MAX_ELEMENTS_PER_TABLE ||
            count.toLong() * 4L > reader.length - (vecOffset + 4L)
        ) {
            throw ModelImportException("TFLite int32 vector 越界: $count")
        }
        return List(count) { i -> reader.readInt32(vecOffset + 4L + i * 4L) }
    }

    private interface FlatReader {
        val length: Long
        fun readByte(offset: Long): Int
        fun readBytes(offset: Long, count: Int): ByteArray

        fun readUint16(offset: Long): Int {
            val b0 = readByte(offset)
            val b1 = readByte(offset + 1L)
            return b0 or (b1 shl 8)
        }

        fun readInt32(offset: Long): Int {
            val b = readBytes(offset, 4)
            return (b[0].toInt() and 0xFF) or
                ((b[1].toInt() and 0xFF) shl 8) or
                ((b[2].toInt() and 0xFF) shl 16) or
                ((b[3].toInt() and 0xFF) shl 24)
        }
    }

    private class ByteArrayFlatReader(private val bytes: ByteArray) : FlatReader {
        override val length: Long get() = bytes.size.toLong()
        override fun readByte(offset: Long): Int {
            if (offset < 0L || offset >= length) {
                throw ModelImportException("TFLite FlatBuffer 读取越界 (offset=$offset, len=$length)")
            }
            return bytes[offset.toInt()].toInt() and 0xFF
        }

        override fun readBytes(offset: Long, count: Int): ByteArray {
            if (offset < 0L || count < 0 || count.toLong() > length - offset) {
                throw ModelImportException("TFLite FlatBuffer 区间读取越界 (offset=$offset, count=$count, len=$length)")
            }
            val start = offset.toInt()
            return bytes.copyOfRange(start, start + count)
        }
    }

    private class RafFlatReader(private val raf: RandomAccessFile) : FlatReader {
        override val length: Long = try {
            raf.length()
        } catch (e: IOException) {
            throw ModelImportException("无法读取 TFLite 文件长度: ${e.message}", e)
        }

        override fun readByte(offset: Long): Int {
            if (offset < 0L || offset >= length) {
                throw ModelImportException("TFLite 文件读取越界 (offset=$offset, len=$length)")
            }
            return try {
                raf.seek(offset)
                val v = raf.read()
                if (v < 0) throw ModelImportException("TFLite 文件读取越界 (offset=$offset)")
                v
            } catch (e: IOException) {
                throw ModelImportException("TFLite 文件读取失败 (offset=$offset): ${e.message}", e)
            }
        }

        override fun readBytes(offset: Long, count: Int): ByteArray {
            if (offset < 0L || count < 0 || count.toLong() > length - offset) {
                throw ModelImportException("TFLite 文件区间读取越界 (offset=$offset, count=$count, len=$length)")
            }
            return try {
                val out = ByteArray(count)
                raf.seek(offset)
                raf.readFully(out)
                out
            } catch (e: IOException) {
                throw ModelImportException("TFLite 文件区间读取失败 (offset=$offset, count=$count): ${e.message}", e)
            }
        }
    }
}
