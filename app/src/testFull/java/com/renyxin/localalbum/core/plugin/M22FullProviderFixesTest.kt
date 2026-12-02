package com.renyxin.localalbum.core.plugin

import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.ClipZeroShotSceneProvider
import com.renyxin.localalbum.core.plugin.capability.builtin.MlKitOcrProvider
import com.renyxin.localalbum.data.db.AppDatabase
import androidx.room.Room
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M22FullProviderFixesTest {

    @Test
    fun mlKitOcrProvider_hasCanonicalProviderId() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val provider = MlKitOcrProvider(context)
        assertEquals("builtin:mlkit_ocr", provider.providerId)
    }

    @Test
    fun clipZeroShotSceneProvider_releaseReleasesFallbackWithoutReleasingSemanticProvider() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            var semanticReleased = false
            var fallbackReleased = false
            val fakeSemantic = object : SemanticEmbedProvider {
                override val providerId: String = "fake:semantic"
                override val displayName: String = "Fake Semantic"
                override val embeddingDim: Int = 8
                override suspend fun embedImage(file: File, context: SemanticEmbedProvider.ImageContext?): FloatArray? = null
                override suspend fun embedText(query: String): FloatArray = FloatArray(8)
                override suspend fun release() {
                    semanticReleased = true
                }
            }
            val fakeFallback = object : SceneProvider {
                override val providerId: String = "fake:scene"
                override val displayName: String = "Fake Scene"
                override val labels: List<String> = emptyList()
                override suspend fun classify(file: File): SceneProvider.SceneResult =
                    SceneProvider.SceneResult("其他", 0f, emptyMap())
                override suspend fun release() {
                    fallbackReleased = true
                }
            }
            val provider = ClipZeroShotSceneProvider(
                context = context,
                embeddingDao = db.embeddingDao(),
                semanticProviderFactory = { fakeSemantic },
                fallbackProvider = fakeFallback,
            )
            provider.release()
            assertFalse("ClipZeroShotSceneProvider.release() must not release active semantic provider", semanticReleased)
            assertTrue("ClipZeroShotSceneProvider.release() must release fallback scene provider", fallbackReleased)
        } finally {
            db.close()
        }
    }
}
