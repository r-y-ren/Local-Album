package com.renyxin.localalbum.core.portable

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class)
class VolumeMountMonitorGraceWindowTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var prefsStore: ExternalVolumePreferencesStore
    private lateinit var registry: StorageBackendRegistry

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val dsFile = File(tempFolder.newFolder("ds"), "grace_prefs.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { dsFile },
        )
        prefsStore = ExternalVolumePreferencesStore(ds)
        registry = StorageBackendRegistry()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun transientSmbFailure_2FailsThenSuccess_keepsVolumeOnline() = runTest {
        val libId = "smb-transient"
        insertOnlineSmb(libId, clearOnDisconnect = false)
        val probes = AtomicInteger(0)
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = scope,
            tcpProbe = TcpProbe { _, _, _ -> probes.incrementAndGet() >= 3 },
            syncExecutor = VolumeSyncExecutor { _, _ -> VolumeSyncOutcome.FastReconnected },
            debounceMs = 0L,
            smbDisconnectGraceAttempts = 3,
            smbDisconnectGraceIntervalMs = 10L,
        )

        monitor.triggerProbeNow(libId)
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(3, probes.get())
        assertTrue(db.libraryVolumeDao().getById(libId)!!.isOnline)
        monitor.close()
        scope.cancel()
    }

    @Test
    fun sustainedSmbFailure_all3Fail_disconnectsVolume() = runTest {
        val libId = "smb-down"
        insertOnlineSmb(libId, clearOnDisconnect = false)
        val probes = AtomicInteger(0)
        val disconnected = AtomicBoolean(false)
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = scope,
            tcpProbe = TcpProbe { _, _, _ ->
                probes.incrementAndGet()
                false
            },
            onVolumeDisconnected = { _, _ -> disconnected.set(true) },
            debounceMs = 0L,
            smbDisconnectGraceAttempts = 3,
            smbDisconnectGraceIntervalMs = 10L,
        )

        monitor.triggerProbeNow(libId)
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(3, probes.get())
        assertTrue(disconnected.get())
        assertFalse(db.libraryVolumeDao().getById(libId)!!.isOnline)
        monitor.close()
        scope.cancel()
    }

    @Test
    fun onWifiLost_noNetworkDisconnectsImmediately_activeOtherNetworkProbesGraceWindow() = runTest {
        val libOff = "smb-off"
        insertOnlineSmb(libOff, clearOnDisconnect = false)
        val probesOff = AtomicInteger(0)
        val scope1 = TestScope(StandardTestDispatcher(testScheduler))
        val monitorOff = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = scope1,
            tcpProbe = TcpProbe { _, _, _ ->
                probesOff.incrementAndGet()
                true
            },
            anyNetworkConnectedChecker = { false },
            debounceMs = 0L,
            smbDisconnectGraceAttempts = 3,
            smbDisconnectGraceIntervalMs = 10L,
        )
        monitorOff.onWifiLost(hasActiveWifi = false).join()
        advanceTimeBy(100L)
        runCurrent()
        var waitOff = 0
        while (db.libraryVolumeDao().getById(libOff)?.isOnline == true && waitOff < 50) {
            kotlinx.coroutines.delay(10L)
            advanceTimeBy(10L)
            runCurrent()
            waitOff++
        }
        assertEquals(0, probesOff.get())
        assertFalse(db.libraryVolumeDao().getById(libOff)!!.isOnline)
        monitorOff.close()
        scope1.cancel()

        val libVpn = "smb-vpn"
        insertOnlineSmb(libVpn, clearOnDisconnect = false)
        val probesVpn = AtomicInteger(0)
        val scope2 = TestScope(StandardTestDispatcher(testScheduler))
        val monitorVpn = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = scope2,
            tcpProbe = TcpProbe { _, _, _ ->
                probesVpn.incrementAndGet() >= 2
            },
            syncExecutor = VolumeSyncExecutor { _, _ -> VolumeSyncOutcome.FastReconnected },
            anyNetworkConnectedChecker = { true },
            debounceMs = 0L,
            smbDisconnectGraceAttempts = 3,
            smbDisconnectGraceIntervalMs = 10L,
        )
        monitorVpn.onWifiLost(hasActiveWifi = false).join()
        advanceTimeBy(100L)
        runCurrent()
        var waitVpn = 0
        while (probesVpn.get() < 2 && waitVpn < 50) {
            kotlinx.coroutines.delay(10L)
            advanceTimeBy(10L)
            runCurrent()
            waitVpn++
        }
        assertEquals(2, probesVpn.get())
        assertTrue(db.libraryVolumeDao().getById(libVpn)!!.isOnline)
        monitorVpn.close()
        scope2.cancel()
    }

    @Test
    fun globalClearDefaultTrue_doesNotWipeExistingVolumeWithFalseToggle() = runTest {
        prefsStore.setClearThumbsOnDisconnectDefault(true)
        val libId = "smb-keep"
        insertOnlineSmb(libId, clearOnDisconnect = false)
        var capturedClear: Boolean? = null
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val monitor = VolumeMountMonitor(
            context = context,
            database = db,
            prefsStore = prefsStore,
            storageBackendRegistry = registry,
            monitorScope = scope,
            onVolumeDisconnected = { _, clear -> capturedClear = clear },
            debounceMs = 0L,
        )
        monitor.disconnectNow(libId)
        assertEquals(false, capturedClear)
        monitor.close()
        scope.cancel()
    }

    private suspend fun insertOnlineSmb(libId: String, clearOnDisconnect: Boolean) {
        db.libraryVolumeDao().upsert(
            LibraryVolumeEntity(
                libraryId = libId,
                alias = libId,
                transportKind = LibraryVolumeEntity.TRANSPORT_SMB,
                smbHost = "192.168.1.20",
                smbPort = 445,
                smbShare = "photos",
                clearThumbsOnDisconnect = clearOnDisconnect,
                isOnline = true,
            ),
        )
    }
}
