package com.renyxin.localalbum.core.plugin.capability.builtin

import android.content.Context
import com.renyxin.localalbum.core.analysis.FaceDetector
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import java.io.File

/**
 * 基于 ML Kit 的内置默认人脸 Provider（Phase 3 重构）。
 *
 * 使用单个惰性 [FaceDetector] 单次完成检测与 21 维几何特征提取，
 * 避免冷启动预先初始化 ML Kit、重复解码及紧框二次检测漏检。
 */
class MlKitFaceProvider internal constructor(
    private val detectorFactory: () -> FaceDetector,
) : FaceProvider {

    constructor(context: Context) : this(
        detectorFactory = { FaceDetector(context, extractEmbeddings = true) },
    )

    private val detectorDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        detectorFactory()
    }

    override val providerId = "builtin:mlkit"
    override val displayName = "ML Kit 人脸检测 (默认)"
    override val embeddingDim = FaceDetector.EMBEDDING_DIM

    override suspend fun detectFaces(file: File): List<FaceProvider.DetectedFace> =
        detectFacesWithSource(file).faces

    override suspend fun detectFacesWithSource(file: File): FaceProvider.DetectionWithSource {
        val detected = detectorDelegate.value.detectWithSource(file)
        val faces = detected.result.faces.map { face ->
            FaceProvider.DetectedFace(
                box = face.box,
                embedding = face.embedding,
            )
        }
        return FaceProvider.DetectionWithSource(
            faces = faces,
            sourceBitmap = detected.sourceBitmap,
        )
    }

    override suspend fun release() {
        if (detectorDelegate.isInitialized()) {
            detectorDelegate.value.close()
        }
    }
}
