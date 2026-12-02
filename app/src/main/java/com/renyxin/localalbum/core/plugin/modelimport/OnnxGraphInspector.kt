package com.renyxin.localalbum.core.plugin.modelimport

import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorSpec
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * 纯 Kotlin ONNX `ModelProto` 线格式 Protobuf 检查器（零 native / 外部 protobuf 依赖）。
 *
 * 职责：
 * 1. 严格校验二进制 Protobuf `ModelProto` 结构（拒绝伪造 `"ONNX"` 头、损坏 varint、非法 wire-type、截断消息）
 * 2. 校验 `ir_version`（必须在 `1..10` 之间，匹配 Android ONNX Runtime 1.19.2 兼容性）及必需的 `graph`
 * 3. 检查 `ModelProto.opset_import`、`FunctionProto`、以及 `GraphProto` 与嵌套子图
 *    （`If`/`Loop`/`Scan` 的 `AttributeProto.g` / `graphs`）中的所有 `NodeProto.domain`，
 *    严格仅允许 `""`、`"ai.onnx"`、`"ai.onnx.ml"`，在加载进 `OrtEnvironment` 前阻断 custom ops
 * 4. 拒绝任何 `data_location == EXTERNAL` 的外部权重引用
 * 5. 提取真实输入（已过滤 `initializer`）与输出张量 `ValueInfoProto` 的 `name`、真实 `dtype` 与 `shape`
 *    （动态/符号维度标记为 `-1`），跳过权重数据体不分配大内存
 */
object OnnxGraphInspector {

    val ALLOWED_DOMAINS: Set<String> = setOf("", "ai.onnx", "ai.onnx.ml")
    const val MIN_IR_VERSION: Long = 1L
    const val MAX_IR_VERSION: Long = 10L
    private const val MAX_SUBGRAPH_DEPTH = 16
    private const val MAX_SMALL_STRING_BYTES = 1024 * 1024

    // TensorProto.DataLocation enum value
    private const val DATA_LOCATION_EXTERNAL = 1L

    enum class OnnxElemType(val code: Int, val manifestType: TensorDataType?) {
        UNDEFINED(0, null),
        FLOAT(1, TensorDataType.FLOAT32),
        UINT8(2, TensorDataType.UINT8),
        INT8(3, TensorDataType.INT8),
        UINT16(4, null),
        INT16(5, TensorDataType.INT32),
        INT32(6, TensorDataType.INT32),
        INT64(7, TensorDataType.INT64),
        STRING(8, TensorDataType.STRING),
        BOOL(9, TensorDataType.BOOL),
        FLOAT16(10, TensorDataType.FLOAT16),
        DOUBLE(11, TensorDataType.FLOAT32),
        UINT32(12, TensorDataType.INT64),
        UINT64(13, TensorDataType.INT64),
        BFLOAT16(16, TensorDataType.FLOAT16),
        ;

        companion object {
            fun fromProtoCode(code: Int): OnnxElemType =
                entries.firstOrNull { it.code == code } ?: UNDEFINED
        }
    }

    data class DimInfo(
        val value: Long?,
        val symbolicParam: String?,
    ) {
        val isDynamic: Boolean get() = value == null || value < 0L || !symbolicParam.isNullOrEmpty()
        fun toIntDim(): Int = if (value != null && value >= 0L && value <= Int.MAX_VALUE) value.toInt() else -1
    }

    data class OnnxTensorInfo(
        val name: String,
        val elemType: OnnxElemType,
        val dims: List<DimInfo>,
    ) {
        fun toTensorSpec(): TensorSpec = TensorSpec(
            name = name,
            dataType = elemType.manifestType
                ?: throw ModelImportException("张量 '$name' 使用了不支持的 ONNX 数据类型: $elemType"),
            shape = dims.map { it.toIntDim() },
        )
    }

    data class OpsetImport(
        val domain: String,
        val version: Long,
    )

    data class OnnxInspectionResult(
        val irVersion: Long,
        val producerName: String?,
        val opsetImports: List<OpsetImport>,
        val inputs: List<OnnxTensorInfo>,
        val outputs: List<OnnxTensorInfo>,
    )

    fun inspect(file: File): OnnxInspectionResult {
        if (!file.isFile || file.length() <= 0L) {
            throw ModelImportException("ONNX 文件不存在或为空: ${file.name}")
        }
        return RandomAccessFile(file, "r").use { raf ->
            val reader = FileSliceReader(raf)
            parseModelProto(reader, 0L, raf.length())
        }
    }

    fun inspect(bytes: ByteArray): OnnxInspectionResult {
        if (bytes.isEmpty()) {
            throw ModelImportException("ONNX 数据为空")
        }
        val reader = ByteArraySliceReader(bytes)
        return parseModelProto(reader, 0L, bytes.size.toLong())
    }

    private fun parseModelProto(reader: SliceReader, start: Long, end: Long): OnnxInspectionResult {
        var pos = start
        var irVersion = -1L
        var producerName: String? = null
        var hasGraph = false
        var graphInputs: List<OnnxTensorInfo> = emptyList()
        var graphOutputs: List<OnnxTensorInfo> = emptyList()
        val opsetImports = ArrayList<OpsetImport>()

        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "ModelProto")
            pos = nextPos

            when (fieldNumber) {
                1 -> { // ir_version (int64)
                    expectWireType(wireType, 0, "ModelProto.ir_version")
                    val (v, p) = reader.readVarint(pos, end)
                    irVersion = v
                    pos = p
                }
                2 -> { // producer_name (string)
                    expectWireType(wireType, 2, "ModelProto.producer_name")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    producerName = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                7 -> { // graph (GraphProto)
                    expectWireType(wireType, 2, "ModelProto.graph")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    val bodyEnd = bodyStart + len
                    val graph = parseGraphProto(reader, bodyStart, bodyEnd, depth = 0)
                    hasGraph = true
                    graphInputs = graph.inputs
                    graphOutputs = graph.outputs
                    pos = bodyEnd
                }
                8 -> { // opset_import (OperatorSetIdProto)
                    expectWireType(wireType, 2, "ModelProto.opset_import")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    val opset = parseOpsetImport(reader, bodyStart, bodyStart + len)
                    if (opset.domain !in ALLOWED_DOMAINS) {
                        throw ModelImportException(
                            "检测到受限 ONNX opset_import domain '${opset.domain}'（仅允许标准算子域）",
                        )
                    }
                    opsetImports.add(opset)
                    pos = bodyStart + len
                }
                20 -> { // training_info (TrainingInfoProto)
                    expectWireType(wireType, 2, "ModelProto.training_info")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectTrainingInfoProto(reader, bodyStart, bodyStart + len, depth = 0)
                    pos = bodyStart + len
                }
                25 -> { // functions (FunctionProto)
                    expectWireType(wireType, 2, "ModelProto.functions")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectFunctionProto(reader, bodyStart, bodyStart + len, depth = 0)
                    pos = bodyStart + len
                }
                else -> {
                    pos = skipField(reader, wireType, pos, end)
                }
            }
        }

        if (irVersion !in MIN_IR_VERSION..MAX_IR_VERSION) {
            throw ModelImportException(
                "ONNX ir_version=$irVersion 不合法或不被支持（要求 $MIN_IR_VERSION..$MAX_IR_VERSION）",
            )
        }
        if (!hasGraph) {
            throw ModelImportException("ONNX ModelProto 缺少 graph 定义")
        }
        if (opsetImports.isEmpty()) {
            throw ModelImportException("ONNX ModelProto 缺少 opset_import 定义")
        }

        return OnnxInspectionResult(
            irVersion = irVersion,
            producerName = producerName,
            opsetImports = opsetImports,
            inputs = graphInputs,
            outputs = graphOutputs,
        )
    }

    private data class ParsedGraph(
        val inputs: List<OnnxTensorInfo>,
        val outputs: List<OnnxTensorInfo>,
    )

    private fun parseGraphProto(
        reader: SliceReader,
        start: Long,
        end: Long,
        depth: Int,
    ): ParsedGraph {
        if (depth > MAX_SUBGRAPH_DEPTH) {
            throw ModelImportException("ONNX 子图嵌套深度超过限制 ($MAX_SUBGRAPH_DEPTH)")
        }
        var pos = start
        var nodeCount = 0
        val rawInputs = ArrayList<OnnxTensorInfo>()
        val outputs = ArrayList<OnnxTensorInfo>()
        val initializerNames = HashSet<String>()

        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "GraphProto")
            pos = nextPos

            when (fieldNumber) {
                1 -> { // node (NodeProto)
                    expectWireType(wireType, 2, "GraphProto.node")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectNodeProto(reader, bodyStart, bodyStart + len, depth)
                    nodeCount++
                    pos = bodyStart + len
                }
                5 -> { // initializer (TensorProto)
                    expectWireType(wireType, 2, "GraphProto.initializer")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    val initName = inspectTensorProto(reader, bodyStart, bodyStart + len)
                    if (!initName.isNullOrEmpty()) {
                        initializerNames.add(initName)
                    }
                    pos = bodyStart + len
                }
                11 -> { // input (ValueInfoProto)
                    expectWireType(wireType, 2, "GraphProto.input")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    rawInputs.add(parseValueInfoProto(reader, bodyStart, bodyStart + len))
                    pos = bodyStart + len
                }
                12 -> { // output (ValueInfoProto)
                    expectWireType(wireType, 2, "GraphProto.output")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    outputs.add(parseValueInfoProto(reader, bodyStart, bodyStart + len))
                    pos = bodyStart + len
                }
                15 -> { // sparse_initializer (SparseTensorProto)
                    expectWireType(wireType, 2, "GraphProto.sparse_initializer")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectSparseTensorProto(reader, bodyStart, bodyStart + len)?.let { initializerNames.add(it) }
                    pos = bodyStart + len
                }
                else -> {
                    pos = skipField(reader, wireType, pos, end)
                }
            }
        }

        if (depth == 0 && nodeCount == 0) {
            throw ModelImportException("ONNX 顶层 GraphProto 不包含任何计算节点")
        }

        val filteredInputs = rawInputs.filter { it.name !in initializerNames }
        return ParsedGraph(inputs = filteredInputs, outputs = outputs)
    }

    private fun inspectNodeProto(
        reader: SliceReader,
        start: Long,
        end: Long,
        depth: Int,
    ) {
        var pos = start
        var domain = ""
        var opType = ""
        val attributes = ArrayList<Pair<Long, Long>>()

        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "NodeProto")
            pos = nextPos

            when (fieldNumber) {
                4 -> { // op_type
                    expectWireType(wireType, 2, "NodeProto.op_type")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    opType = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                5 -> { // attribute (AttributeProto)
                    expectWireType(wireType, 2, "NodeProto.attribute")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    attributes.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                7 -> { // domain
                    expectWireType(wireType, 2, "NodeProto.domain")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    domain = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                else -> {
                    pos = skipField(reader, wireType, pos, end)
                }
            }
        }

        if (domain !in ALLOWED_DOMAINS) {
            throw ModelImportException(
                "检测到受限 ONNX 节点 domain '$domain'（op='$opType'，仅允许标准算子域）",
            )
        }

        for ((attrStart, attrEnd) in attributes) {
            inspectAttributeProto(reader, attrStart, attrEnd, depth)
        }
    }

    private fun inspectTrainingInfoProto(
        reader: SliceReader,
        start: Long,
        end: Long,
        depth: Int,
    ) {
        var pos = start
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "TrainingInfoProto")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // initialization (GraphProto)
                    expectWireType(wireType, 2, "TrainingInfoProto.initialization")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    parseGraphProto(reader, bodyStart, bodyStart + len, depth + 1)
                    pos = bodyStart + len
                }
                2 -> { // algorithm (GraphProto)
                    expectWireType(wireType, 2, "TrainingInfoProto.algorithm")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    parseGraphProto(reader, bodyStart, bodyStart + len, depth + 1)
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
    }

    private fun inspectAttributeProto(
        reader: SliceReader,
        start: Long,
        end: Long,
        depth: Int,
    ) {
        var pos = start
        val field5Ranges = ArrayList<Pair<Long, Long>>()
        val field6Ranges = ArrayList<Pair<Long, Long>>()
        val field10Ranges = ArrayList<Pair<Long, Long>>()
        val field11Ranges = ArrayList<Pair<Long, Long>>()
        val field22Ranges = ArrayList<Pair<Long, Long>>()
        val field23Ranges = ArrayList<Pair<Long, Long>>()

        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "AttributeProto")
            pos = nextPos

            when (fieldNumber) {
                5 -> { // t (TensorProto)
                    expectWireType(wireType, 2, "AttributeProto.t")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    field5Ranges.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                6 -> { // g (GraphProto)
                    expectWireType(wireType, 2, "AttributeProto.g")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    field6Ranges.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                10 -> { // tensors (repeated TensorProto)
                    expectWireType(wireType, 2, "AttributeProto.tensors")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    field10Ranges.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                11 -> { // graphs (repeated GraphProto)
                    expectWireType(wireType, 2, "AttributeProto.graphs")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    field11Ranges.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                20 -> { // type (AttributeType)
                    expectWireType(wireType, 0, "AttributeProto.type")
                    pos = reader.readVarint(pos, end).second
                }
                22 -> { // sparse_tensor (SparseTensorProto)
                    expectWireType(wireType, 2, "AttributeProto.sparse_tensor")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    field22Ranges.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                23 -> { // sparse_tensors (repeated SparseTensorProto)
                    expectWireType(wireType, 2, "AttributeProto.sparse_tensors")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    field23Ranges.add(bodyStart to (bodyStart + len))
                    pos = bodyStart + len
                }
                else -> {
                    pos = skipField(reader, wireType, pos, end)
                }
            }
        }

        // 标准 onnx.proto: g=6, graphs=11, t=5, tensors=10, sparse_tensor=22, sparse_tensors=23
        // 不信任 AttributeProto.type，始终按字段号无条件校验（防止通过伪造 type=GRAPH 绕过外部张量检查）
        for ((gStart, gEnd) in field6Ranges) {
            parseGraphProto(reader, gStart, gEnd, depth + 1)
        }
        for ((gStart, gEnd) in field11Ranges) {
            parseGraphProto(reader, gStart, gEnd, depth + 1)
        }
        for ((tStart, tEnd) in field5Ranges) {
            inspectTensorProto(reader, tStart, tEnd)
        }
        for ((tStart, tEnd) in field10Ranges) {
            inspectTensorProto(reader, tStart, tEnd)
        }
        for ((stStart, stEnd) in field22Ranges) {
            inspectSparseTensorProto(reader, stStart, stEnd)
        }
        for ((stStart, stEnd) in field23Ranges) {
            inspectSparseTensorProto(reader, stStart, stEnd)
        }
    }

    private fun inspectFunctionProto(
        reader: SliceReader,
        start: Long,
        end: Long,
        depth: Int,
    ) {
        var pos = start
        var domain = ""
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "FunctionProto")
            pos = nextPos

            when (fieldNumber) {
                7 -> { // node (NodeProto)
                    expectWireType(wireType, 2, "FunctionProto.node")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectNodeProto(reader, bodyStart, bodyStart + len, depth + 1)
                    pos = bodyStart + len
                }
                9 -> { // opset_import (OperatorSetIdProto)
                    expectWireType(wireType, 2, "FunctionProto.opset_import")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    val opset = parseOpsetImport(reader, bodyStart, bodyStart + len)
                    if (opset.domain !in ALLOWED_DOMAINS) {
                        throw ModelImportException(
                            "检测到 FunctionProto 受限 opset_import domain '${opset.domain}'",
                        )
                    }
                    pos = bodyStart + len
                }
                10 -> { // domain (string)
                    expectWireType(wireType, 2, "FunctionProto.domain")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    domain = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                11 -> { // attribute_proto (AttributeProto)
                    expectWireType(wireType, 2, "FunctionProto.attribute_proto")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectAttributeProto(reader, bodyStart, bodyStart + len, depth + 1)
                    pos = bodyStart + len
                }
                else -> {
                    pos = skipField(reader, wireType, pos, end)
                }
            }
        }
        if (domain !in ALLOWED_DOMAINS) {
            throw ModelImportException("检测到受限 FunctionProto domain '$domain'（仅允许标准算子域）")
        }
    }

    private fun inspectTensorProto(reader: SliceReader, start: Long, end: Long): String? {
        var pos = start
        var name: String? = null
        var dataLocation = 0L
        var hasExternalData = false

        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "TensorProto")
            pos = nextPos

            when (fieldNumber) {
                8 -> { // name
                    expectWireType(wireType, 2, "TensorProto.name")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    name = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                13 -> { // external_data (repeated StringStringEntryProto)
                    expectWireType(wireType, 2, "TensorProto.external_data")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    hasExternalData = true
                    pos = bodyStart + len
                }
                14 -> { // data_location
                    expectWireType(wireType, 0, "TensorProto.data_location")
                    val (v, p) = reader.readVarint(pos, end)
                    dataLocation = v
                    pos = p
                }
                else -> {
                    pos = skipField(reader, wireType, pos, end)
                }
            }
        }

        if (dataLocation == DATA_LOCATION_EXTERNAL || hasExternalData) {
            throw ModelImportException("检测到外部张量权重引用 (data_location=EXTERNAL): '$name'，出于安全已拒绝")
        }
        return name
    }

    private fun inspectSparseTensorProto(reader: SliceReader, start: Long, end: Long): String? {
        var pos = start
        var name: String? = null
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "SparseTensorProto")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // values (TensorProto)
                    expectWireType(wireType, 2, "SparseTensorProto.values")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    name = inspectTensorProto(reader, bodyStart, bodyStart + len)
                    pos = bodyStart + len
                }
                2 -> { // indices (TensorProto)
                    expectWireType(wireType, 2, "SparseTensorProto.indices")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    inspectTensorProto(reader, bodyStart, bodyStart + len)
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        return name
    }

    private fun parseOpsetImport(reader: SliceReader, start: Long, end: Long): OpsetImport {
        var pos = start
        var domain = ""
        var version = 0L
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "OperatorSetIdProto")
            pos = nextPos
            when (fieldNumber) {
                1 -> {
                    expectWireType(wireType, 2, "OperatorSetIdProto.domain")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    domain = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                2 -> {
                    expectWireType(wireType, 0, "OperatorSetIdProto.version")
                    val (v, p) = reader.readVarint(pos, end)
                    version = v
                    pos = p
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        if (version <= 0L) {
            throw ModelImportException("OperatorSetIdProto.version=$version 非法（必须 > 0，domain='$domain'）")
        }
        return OpsetImport(domain = domain, version = version)
    }

    private fun parseValueInfoProto(reader: SliceReader, start: Long, end: Long): OnnxTensorInfo {
        var pos = start
        var name = ""
        var elemType = OnnxElemType.UNDEFINED
        var dims: List<DimInfo> = emptyList()

        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "ValueInfoProto")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // name
                    expectWireType(wireType, 2, "ValueInfoProto.name")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    name = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                2 -> { // type (TypeProto)
                    expectWireType(wireType, 2, "ValueInfoProto.type")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    val parsedType = parseTypeProto(reader, bodyStart, bodyStart + len)
                    elemType = parsedType.first
                    dims = parsedType.second
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        return OnnxTensorInfo(name = name, elemType = elemType, dims = dims)
    }

    private fun parseTypeProto(reader: SliceReader, start: Long, end: Long): Pair<OnnxElemType, List<DimInfo>> {
        var pos = start
        var elemType = OnnxElemType.UNDEFINED
        var dims: List<DimInfo> = emptyList()
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "TypeProto")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // tensor_type (TypeProto.Tensor)
                    expectWireType(wireType, 2, "TypeProto.tensor_type")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    val parsed = parseTensorType(reader, bodyStart, bodyStart + len)
                    elemType = parsed.first
                    dims = parsed.second
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        return elemType to dims
    }

    private fun parseTensorType(reader: SliceReader, start: Long, end: Long): Pair<OnnxElemType, List<DimInfo>> {
        var pos = start
        var elemType = OnnxElemType.UNDEFINED
        var dims: List<DimInfo> = emptyList()
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "TypeProto.Tensor")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // elem_type
                    expectWireType(wireType, 0, "TypeProto.Tensor.elem_type")
                    val (v, p) = reader.readVarint(pos, end)
                    elemType = OnnxElemType.fromProtoCode(v.toInt())
                    pos = p
                }
                2 -> { // shape (TensorShapeProto)
                    expectWireType(wireType, 2, "TypeProto.Tensor.shape")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    dims = parseTensorShape(reader, bodyStart, bodyStart + len)
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        return elemType to dims
    }

    private fun parseTensorShape(reader: SliceReader, start: Long, end: Long): List<DimInfo> {
        var pos = start
        val dims = ArrayList<DimInfo>()
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "TensorShapeProto")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // dim (TensorShapeProto.Dimension)
                    expectWireType(wireType, 2, "TensorShapeProto.dim")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    dims.add(parseDimension(reader, bodyStart, bodyStart + len))
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        return dims
    }

    private fun parseDimension(reader: SliceReader, start: Long, end: Long): DimInfo {
        var pos = start
        var dimValue: Long? = null
        var dimParam: String? = null
        while (pos < end) {
            val (tag, nextPos) = reader.readVarint(pos, end)
            val (fieldNumber, wireType) = decodeTag(tag, "Dimension")
            pos = nextPos
            when (fieldNumber) {
                1 -> { // dim_value
                    expectWireType(wireType, 0, "Dimension.dim_value")
                    val (v, p) = reader.readVarint(pos, end)
                    dimValue = v
                    pos = p
                }
                2 -> { // dim_param
                    expectWireType(wireType, 2, "Dimension.dim_param")
                    val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
                    dimParam = reader.readBoundedUtf8(bodyStart, len)
                    pos = bodyStart + len
                }
                else -> pos = skipField(reader, wireType, pos, end)
            }
        }
        return DimInfo(value = dimValue, symbolicParam = dimParam)
    }

    private fun decodeTag(tag: Long, protoName: String): Pair<Int, Int> {
        val fieldLong = tag ushr 3
        if (fieldLong <= 0L || fieldLong > Int.MAX_VALUE.toLong()) {
            throw ModelImportException("$protoName 存在非法字段号: $fieldLong")
        }
        return fieldLong.toInt() to (tag and 0x7L).toInt()
    }

    private fun expectWireType(actual: Int, expected: Int, fieldName: String) {
        if (actual != expected) {
            throw ModelImportException("ONNX Protobuf 字段 $fieldName wireType=$actual 与期望 $expected 不符")
        }
    }

    private fun skipField(reader: SliceReader, wireType: Int, pos: Long, end: Long): Long = when (wireType) {
        0 -> reader.readVarint(pos, end).second
        1 -> {
            if (end - pos < 8L) throw ModelImportException("ONNX Protobuf 64-bit 字段越界截断")
            pos + 8L
        }
        2 -> {
            val (len, bodyStart) = reader.readLengthDelimitedBounds(pos, end)
            bodyStart + len
        }
        5 -> {
            if (end - pos < 4L) throw ModelImportException("ONNX Protobuf 32-bit 字段越界截断")
            pos + 4L
        }
        else -> throw ModelImportException("ONNX Protobuf 存在非法 wireType: $wireType")
    }

    private interface SliceReader {
        fun readByte(offset: Long): Int
        fun readBytes(offset: Long, length: Int): ByteArray

        fun readVarint(offset: Long, end: Long): Pair<Long, Long> {
            var pos = offset
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= end) {
                    throw ModelImportException("ONNX Protobuf varint 意外截断")
                }
                val b = readByte(pos++)
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) {
                    return result to pos
                }
                shift += 7
            }
            throw ModelImportException("ONNX Protobuf varint 超过 10 字节，格式损坏")
        }

        fun readLengthDelimitedBounds(offset: Long, end: Long): Pair<Long, Long> {
            val (len, bodyStart) = readVarint(offset, end)
            if (len < 0L || bodyStart > end || len > end - bodyStart) {
                throw ModelImportException("ONNX Protobuf 长度分隔字段越界 (len=$len, remain=${end - bodyStart})")
            }
            return len to bodyStart
        }

        fun readBoundedUtf8(offset: Long, length: Long): String {
            if (length == 0L) return ""
            if (length > MAX_SMALL_STRING_BYTES) {
                throw ModelImportException("ONNX Protobuf 字符串字段超长: $length")
            }
            return String(readBytes(offset, length.toInt()), StandardCharsets.UTF_8)
        }
    }

    private class ByteArraySliceReader(private val bytes: ByteArray) : SliceReader {
        override fun readByte(offset: Long): Int {
            if (offset < 0L || offset >= bytes.size.toLong()) {
                throw ModelImportException("ONNX 字节读取越界 (offset=$offset, size=${bytes.size})")
            }
            return bytes[offset.toInt()].toInt() and 0xFF
        }

        override fun readBytes(offset: Long, length: Int): ByteArray {
            if (offset < 0L || length < 0 || length.toLong() > bytes.size.toLong() - offset) {
                throw ModelImportException("ONNX 字节区间读取越界 (offset=$offset, len=$length, size=${bytes.size})")
            }
            val start = offset.toInt()
            return bytes.copyOfRange(start, start + length)
        }
    }

    private class FileSliceReader(private val raf: RandomAccessFile) : SliceReader {
        private val fileLength: Long = try {
            raf.length()
        } catch (e: IOException) {
            throw ModelImportException("无法读取 ONNX 文件长度: ${e.message}", e)
        }
        private val buf = ByteArray(64 * 1024)
        private var bufStart = -1L
        private var bufLen = 0

        override fun readByte(offset: Long): Int {
            if (offset < 0L || offset >= fileLength) {
                throw ModelImportException("ONNX 文件读取越界 (offset=$offset, len=$fileLength)")
            }
            if (offset < bufStart || offset >= bufStart + bufLen) {
                try {
                    raf.seek(offset)
                    val read = raf.read(buf)
                    if (read <= 0) throw ModelImportException("ONNX 文件读取越界 (offset=$offset)")
                    bufStart = offset
                    bufLen = read
                } catch (e: IOException) {
                    throw ModelImportException("ONNX 文件读取失败 (offset=$offset): ${e.message}", e)
                }
            }
            return buf[(offset - bufStart).toInt()].toInt() and 0xFF
        }

        override fun readBytes(offset: Long, length: Int): ByteArray {
            if (offset < 0L || length < 0 || length.toLong() > fileLength - offset) {
                throw ModelImportException("ONNX 文件区间读取越界 (offset=$offset, len=$length, fileLen=$fileLength)")
            }
            return try {
                val out = ByteArray(length)
                raf.seek(offset)
                raf.readFully(out)
                out
            } catch (e: IOException) {
                throw ModelImportException("ONNX 文件区间读取失败 (offset=$offset, len=$length): ${e.message}", e)
            }
        }
    }
}
