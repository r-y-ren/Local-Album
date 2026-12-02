package com.renyxin.localalbum.core.plugin.modelimport

import android.content.Context
import com.renyxin.localalbum.core.plugin.PluginManifest.TensorDataType
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedProviderRegistryHelper
import com.renyxin.localalbum.edition.EditionConfiguration
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File

class FullImportedProviderRegistryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `full EditionConfiguration registers all 4 imported slots lazily as IMPORTED and READY`() = runBlocking {
        val filesDir = tempFolder.newFolder("full_files")
        val codeCacheDir = tempFolder.newFolder("full_cache")
        val storage = ImportedModelStorage(filesDir, codeCacheDir)

        val passthroughVerifier = object : ModelRuntimeVerifier {
            override suspend fun verifyOnnx(
                modelFile: File,
                timeoutMs: Long,
                planInputs: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> Map<String, ModelRuntimeVerifier.DummyInputSpec>,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) {
                val inspected = OnnxGraphInspector.inspect(modelFile)
                val inputs = inspected.inputs.map {
                    ModelRuntimeVerifier.ProbedTensor(it.name, it.elemType.manifestType ?: TensorDataType.FLOAT32, it.dims.map { d -> d.value ?: -1L }.toLongArray())
                }
                val outputs = inspected.outputs.map {
                    ModelRuntimeVerifier.ProbedTensor(it.name, it.elemType.manifestType ?: TensorDataType.FLOAT32, it.dims.map { d -> d.value ?: -1L }.toLongArray())
                }
                val feed = planInputs(inputs, outputs)
                val firstShape = when (val first = feed.values.first()) {
                    is ModelRuntimeVerifier.DummyInputSpec.Float4d -> first.shape
                    is ModelRuntimeVerifier.DummyInputSpec.Uint84d -> first.shape
                    is ModelRuntimeVerifier.DummyInputSpec.TokenIds2d -> first.shape
                }
                validateOutputs(
                    outputs.map { out ->
                        val shape = LongArray(out.shape.size) { i ->
                            when {
                                out.shape[i] > 0L -> out.shape[i]
                                i == 0 -> 1L
                                out.shape.size == 4 && i >= 2 && firstShape.size == 4 -> firstShape[i]
                                out.shape.size == 3 && i == 1 -> 8L
                                else -> 1L
                            }
                        }
                        val cnt = shape.fold(1L) { a, b -> a * b }.toInt().coerceAtMost(100_000)
                        ModelRuntimeVerifier.ProbedOutput(out.name, out.dataType, shape, FloatArray(cnt) { 0.1f })
                    },
                )
            }

            override suspend fun verifyTflite(
                modelFile: File,
                timeoutMs: Long,
                planInput: (List<ModelRuntimeVerifier.ProbedTensor>, List<ModelRuntimeVerifier.ProbedTensor>) -> ModelRuntimeVerifier.DummyInputSpec,
                validateOutputs: (List<ModelRuntimeVerifier.ProbedOutput>) -> Unit,
            ) = Unit
        }

        val importer = ModelPackageImporter(
            context = null,
            storage = storage,
            contractValidator = ModelContractAndSmokeValidator(runtimeVerifier = passthroughVerifier),
        )
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidSemanticZip(tempFolder.newFile("sem.zip"))).isSuccess)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidSceneOnnxZip(tempFolder.newFile("sc.zip"))).isSuccess)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidFaceZip(tempFolder.newFile("fa.zip"))).isSuccess)
        assertTrue(importer.importFromZipFile(ModelImportUnitTestFixtures.createValidOcrZip(tempFolder.newFile("oc.zip"))).isSuccess)

        val mockCtx = Mockito.mock(Context::class.java)
        Mockito.`when`(mockCtx.applicationContext).thenReturn(mockCtx)
        Mockito.`when`(mockCtx.filesDir).thenReturn(filesDir)
        Mockito.`when`(mockCtx.codeCacheDir).thenReturn(codeCacheDir)

        val registry = CapabilityRegistryV2().apply {
            registerSlot(CapabilitySlot("semantic", "语义", "", SemanticEmbedProvider::class, "builtin:sem", "🔍", false))
            registerSlot(CapabilitySlot("scene", "场景", "", SceneProvider::class, "builtin:sc", "🏷️", false))
            registerSlot(CapabilitySlot("face", "人脸", "", FaceProvider::class, "builtin:fa", "🧑", true))
            registerSlot(CapabilitySlot("ocr", "OCR", "", OcrProvider::class, "builtin:oc", "📝", false))
        }

        val count = ImportedProviderRegistryHelper.registerImportedProviders(
            context = mockCtx,
            registry = registry,
            storage = storage,
            editionFeatures = EditionConfiguration.features,
        )
        assertEquals(4, count)
        for (slot in listOf("semantic", "scene", "face", "ocr")) {
            val imported = registry.slotMetadataList.value.first { it.slotId == slot }
                .availableProviders.single()
            assertEquals(ProviderType.IMPORTED, imported.providerType)
            assertEquals(ModelReadiness.READY, imported.modelStatus)
            assertEquals(emptyList<String>(), registry.getProviderModelIds(imported.providerId))
        }
    }
}
