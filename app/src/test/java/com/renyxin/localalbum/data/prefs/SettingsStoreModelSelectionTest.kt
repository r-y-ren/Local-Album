package com.renyxin.localalbum.data.prefs

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsStoreModelSelectionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `activeProviderIds persist across fresh SettingsStore instances for all 4 slots`() = runBlocking {
        val storeFile = File(tempFolder.newFolder("ds_persist"), "local_album_settings.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds1 = PreferenceDataStoreFactory.create(scope = scope1, produceFile = { storeFile })
        val store1 = SettingsStore(ds1)

        store1.setActiveProviderId("semantic", "imported:semantic:eva02_b16")
        store1.setActiveProviderId("scene", "imported:scene:mobilenet_v3")
        store1.setActiveProviderId("face", "imported:face:buffalo_l")
        store1.setActiveProviderId("ocr", "imported:ocr:ppocr_v5")
        store1.setActiveProviderId("quality", "ignored_unsupported_slot")

        val snap1 = store1.getActiveProviderIdsSnapshot()
        assertEquals(
            mapOf(
                "semantic" to "imported:semantic:eva02_b16",
                "scene" to "imported:scene:mobilenet_v3",
                "face" to "imported:face:buffalo_l",
                "ocr" to "imported:ocr:ppocr_v5",
            ),
            snap1,
        )
        scope1.coroutineContext.job.cancelAndJoin()

        // Simulate process restart by opening a fresh DataStore + SettingsStore over the same file
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds2 = PreferenceDataStoreFactory.create(scope = scope2, produceFile = { storeFile })
        val store2 = SettingsStore(ds2)

        assertEquals("imported:semantic:eva02_b16", store2.activeProviderId("semantic").first())
        assertEquals("imported:scene:mobilenet_v3", store2.activeProviderId("scene").first())
        assertEquals("imported:face:buffalo_l", store2.activeProviderId("face").first())
        assertEquals("imported:ocr:ppocr_v5", store2.activeProviderId("ocr").first())
        assertNull(store2.activeProviderId("quality").first())

        store2.setActiveProviderId("face", null)
        assertNull(store2.activeProviderId("face").first())
        assertEquals(3, store2.getActiveProviderIdsSnapshot().size)
        scope2.coroutineContext.job.cancelAndJoin()
    }

    @Test
    fun `pendingRebuildStages supports add, single clear, full dismiss, and restart persistence`() = runBlocking {
        val storeFile = File(tempFolder.newFolder("ds_rebuild"), "local_album_settings.preferences_pb")
        val scope1 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store1 = SettingsStore(PreferenceDataStoreFactory.create(scope = scope1, produceFile = { storeFile }))

        store1.addPendingRebuildStages(listOf("core:semantic", "core:scene"))
        store1.addPendingRebuildStages(listOf("core:ocr"))
        assertEquals(setOf("core:semantic", "core:scene", "core:ocr"), store1.pendingRebuildStages.first())
        scope1.coroutineContext.job.cancelAndJoin()

        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store2 = SettingsStore(PreferenceDataStoreFactory.create(scope = scope2, produceFile = { storeFile }))
        assertEquals(setOf("core:semantic", "core:scene", "core:ocr"), store2.pendingRebuildStages.first())

        store2.clearPendingRebuildStage("core:semantic")
        assertEquals(setOf("core:scene", "core:ocr"), store2.pendingRebuildStages.first())

        store2.clearAllPendingRebuildStages()
        assertEquals(emptySet<String>(), store2.pendingRebuildStages.first())
        scope2.coroutineContext.job.cancelAndJoin()
    }
}
