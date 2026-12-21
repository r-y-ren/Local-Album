package com.renyxin.localalbum.e2e.harness

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.PowerManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.renyxin.localalbum.core.album.AlbumBuilder
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferences
import com.renyxin.localalbum.core.analysis.AiAnalysisPreferencesRuntime
import com.renyxin.localalbum.core.concurrent.AnalysisDeviceCapabilities
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingMode
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingResolver
import com.renyxin.localalbum.core.concurrent.AnalysisSchedulingRuntime
import com.renyxin.localalbum.core.concurrent.InferenceMetrics
import com.renyxin.localalbum.core.concurrent.ThermalGuard
import com.renyxin.localalbum.core.image.AnalysisBitmapResolver
import com.renyxin.localalbum.core.index.HybridIndexer
import com.renyxin.localalbum.core.pipeline.AnalysisPlanType
import com.renyxin.localalbum.core.pipeline.AnalysisStage
import com.renyxin.localalbum.core.pipeline.AnalysisStageFactory
import com.renyxin.localalbum.core.pipeline.PluginAnalysisPipeline
import com.renyxin.localalbum.core.pipeline.ProgressManager
import com.renyxin.localalbum.core.pipeline.StageInclusionPolicy
import com.renyxin.localalbum.core.plugin.capability.CapabilityRegistryV2
import com.renyxin.localalbum.core.plugin.capability.CapabilitySlot
import com.renyxin.localalbum.core.plugin.capability.FaceProvider
import com.renyxin.localalbum.core.plugin.capability.ModelReadiness
import com.renyxin.localalbum.core.plugin.capability.OcrProvider
import com.renyxin.localalbum.core.plugin.capability.ProviderType
import com.renyxin.localalbum.core.plugin.capability.QualityProvider
import com.renyxin.localalbum.core.plugin.capability.SceneProvider
import com.renyxin.localalbum.core.plugin.capability.SemanticEmbedProvider
import com.renyxin.localalbum.core.plugin.extension.ExtensionPluginRegistry
import com.renyxin.localalbum.core.plugin.modelimport.ImportedModelStorage
import com.renyxin.localalbum.core.plugin.modelimport.ModelContractAndSmokeValidator
import com.renyxin.localalbum.core.plugin.modelimport.ModelImportSpec
import com.renyxin.localalbum.core.plugin.modelimport.ModelPackageImporter
import com.renyxin.localalbum.core.plugin.modelimport.ModelRuntimeVerifier
import com.renyxin.localalbum.core.plugin.modelimport.ModelSelectionCoordinator
import com.renyxin.localalbum.core.plugin.modelimport.NoOpTextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.TextCompanionLookup
import com.renyxin.localalbum.core.plugin.modelimport.ZipModelSecurityValidator
import com.renyxin.localalbum.core.plugin.modelimport.providers.ImportedProviderRegistryHelper
import com.renyxin.localalbum.core.portable.ColdArchiveMigrator
import com.renyxin.localalbum.core.portable.ExternalTrashPurgePort
import com.renyxin.localalbum.core.portable.MobileFallbackOutcome
import com.renyxin.localalbum.core.portable.PortableLibraryProbe
import com.renyxin.localalbum.core.portable.PortableMobileFallbackRunner
import com.renyxin.localalbum.core.portable.PortableSnapshotSyncEngine
import com.renyxin.localalbum.core.portable.StorageBackendFactory
import com.renyxin.localalbum.core.portable.TcpProbe
import com.renyxin.localalbum.core.portable.VolumeMountMonitor
import com.renyxin.localalbum.core.recommendation.RecommendationEngine
import com.renyxin.localalbum.core.recommendation.RecommendationSnapshotStore
import com.renyxin.localalbum.core.recommendation.SemanticClusterRecommender
import com.renyxin.localalbum.core.search.CompactQuantizedVectorIndex
import com.renyxin.localalbum.core.storage.ExternalShareCache
import com.renyxin.localalbum.core.storage.SmbConnectionPool
import com.renyxin.localalbum.core.storage.SmbCredentialStore
import com.renyxin.localalbum.core.storage.StorageBackendRegistry
import com.renyxin.localalbum.data.backup.DatabaseExporter
import com.renyxin.localalbum.data.backup.DatabaseImporter
import com.renyxin.localalbum.data.backup.PortableArchiveExporter
import com.renyxin.localalbum.data.backup.PortableArchiveImporter
import com.renyxin.localalbum.data.db.AppDatabase
import com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity
import com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesStore
import com.renyxin.localalbum.data.prefs.SettingsStore
import com.renyxin.localalbum.data.repo.AlbumRepository
import com.renyxin.localalbum.data.repo.LibraryPipelineCoordinator
import com.renyxin.localalbum.data.repo.MediaDeletionCoordinator
import com.renyxin.localalbum.data.repo.PersistentDeletionService
import com.renyxin.localalbum.data.repo.SettingsRepository
import com.renyxin.localalbum.data.repo.SettingsState
import com.renyxin.localalbum.data.repo.ThumbnailScheduler
import com.renyxin.localalbum.data.source.MediaSource
import com.renyxin.localalbum.edition.EditionConfiguration
import com.renyxin.localalbum.edition.EditionFeatures
import com.renyxin.localalbum.ui.LocalAlbumApp
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.themeModeFromPersisted
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.FaceSwapViewModel
import com.renyxin.localalbum.ui.vm.PluginViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reusable simulated-user E2E application harness wiring the 100% REAL production stack:
 * - Real in-memory Room v36 [AppDatabase] (SQLite, FTS4, Paging 3, snapshots, user organization)
 * - Real isolated temporary Preferences DataStore → [SettingsStore] → [SettingsRepository]
 * - Real [CapabilityRegistryV2], [ExtensionPluginRegistry], [AnalysisStageFactory],
 *   [PluginAnalysisPipeline], [ThumbnailScheduler], [MediaDeletionCoordinator],
 *   [PersistentDeletionService], [HybridIndexer], [LibraryPipelineCoordinator], [AlbumRepository]
 * - Real `ViewModelStore`-owned [AlbumViewModel], [SettingsViewModel], [FaceSwapViewModel], and
 *   (when `editionFeatures.showPluginManager`) [PluginViewModel]
 * - Real [LocalAlbumApp] mounted inside [LocalAlbumTheme] + [Surface]
 *
 * Deterministic fakes are injected ONLY at hardware/native ML/WorkManager/Coil OS boundaries.
 * Compiles cleanly across BOTH `fullDebug` and `liteDebug` without referencing any Full-only symbol.
 */
open class SimulatedUserAppHarness(
    val config: HarnessConfig = HarnessConfig(),
) : AutoCloseable {

    data class HarnessConfig(
        val onboardingCompleted: Boolean = true,
        val gestureGuideShown: Boolean = true,
        val initialThemeMode: Int = 0,
        val scanRoots: List<String> = emptyList(),
        val ignoreDirNames: List<String> = emptyList(),
        val showNomediaDirectories: Boolean = false,
        val showAnalysisProgressUi: Boolean = true,
        val albumSortMode: Int = 0,
        val analysisSchedulingMode: Int = 0,
        val analyzeOnlyWhenCharging: Boolean = true,
        val aiAnalysisPreferences: AiAnalysisPreferences = AiAnalysisPreferences(),
        val includeProgressManager: Boolean = false,
        val withRecommendationSnapshotStore: Boolean = true,
        val faceProviderReady: Boolean = true,
        val semanticProviderReady: Boolean = true,
        val registerFakeInSwapper: Boolean = true,
        val includeTempRootAsScanRoot: Boolean = false,
        val sharedTempRoot: File? = null,
        val ownsSharedTempRoot: Boolean = false,
        val persistedSettingsFile: File? = null,
        val reapplyInitialSettingsOnExistingStore: Boolean = true,
        val modelRuntimeVerifier: ModelRuntimeVerifier? = null,
        val smokeTimeoutMs: Long = ModelContractAndSmokeValidator.DEFAULT_SMOKE_TIMEOUT_MS,
        val restorePersistedModelSelections: Boolean = true,
        val textCompanionLookupOverride: TextCompanionLookup? = null,
        val volumeMountMonitorDebounceMs: Long = VolumeMountMonitor.DEFAULT_DEBOUNCE_MS,
        val tcpProbe: TcpProbe = TcpProbe { _, _, _ -> false },
        val safAvailabilityChecker: (suspend (LibraryVolumeEntity) -> Boolean)? = null,
        val wifiConnectedChecker: (() -> Boolean)? = null,
        val volumeBackendFactory: StorageBackendFactory? = null,
        val coldArchiveCleanupHandler: ColdArchiveMigrator.LocalFileCleanupHandler? = null,
        val registerVolumeMountMonitorReceivers: Boolean = false,
    )

    val context: Application = ApplicationProvider.getApplicationContext()
    val editionFeatures: EditionFeatures = EditionConfiguration.features
    val isFullEdition: Boolean get() = editionFeatures.editionId == "full"

    val workManagerHelper: RecordingWorkManagerHelper = RecordingWorkManagerHelper()
    val activityResultRegistryOwner: TestActivityResultRegistryOwner = TestActivityResultRegistryOwner()
    val activityResultRegistry: TestActivityResultRegistry
        get() = activityResultRegistryOwner.activityResultRegistry
    val coilImageLoader: TestCoilImageLoader
    val mediaFactory: TempMediaFileFactory
    val faceThumbDir: File

    val database: AppDatabase
    private val dataStoreScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val portableScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val settingsPrefsFile: File
    val settingsDataStore: DataStore<Preferences>
    val settingsStore: SettingsStore
    val externalVolumePrefsFile: File
    val externalVolumePrefsDataStore: DataStore<Preferences>
    val externalVolumePreferencesStore: ExternalVolumePreferencesStore
    val smbCredsDir: File
    val smbCredentialStore: SmbCredentialStore
    val smbConnectionPool: SmbConnectionPool
    val storageBackendRegistry: StorageBackendRegistry
    val externalShareCache: ExternalShareCache
    val portableLibraryProbe: PortableLibraryProbe
    val textCompanionLookup: TextCompanionLookup
    val portableArchiveExporter: PortableArchiveExporter
    val portableArchiveImporter: PortableArchiveImporter
    val portableSnapshotSyncEngine: PortableSnapshotSyncEngine
    val coldArchiveMigrator: ColdArchiveMigrator
    val volumeMountMonitor: VolumeMountMonitor
    val settingsRepository: SettingsRepository

    val fakeFaceProvider: FakeFaceProvider = FakeFaceProvider()
    val fakeSceneProvider: FakeSceneProvider = FakeSceneProvider()
    val fakeQualityProvider: FakeQualityProvider = FakeQualityProvider()
    val fakeSemanticProvider: FakeSemanticEmbedProvider = FakeSemanticEmbedProvider()
    val fakeOcrProvider: FakeOcrProvider = FakeOcrProvider()
    val fakeInSwapperPlugin: FakeInSwapperPlugin = FakeInSwapperPlugin()

    val capabilityRegistry: CapabilityRegistryV2
    val extensionPluginRegistry: ExtensionPluginRegistry
    val analysisStageFactory: AnalysisStageFactory
    val analysisProgressManager: ProgressManager = ProgressManager()
    @Volatile private var _pluginAnalysisPipeline: PluginAnalysisPipeline
    val pluginAnalysisPipeline: PluginAnalysisPipeline
        get() = _pluginAnalysisPipeline

    val testModelRuntimeVerifier: ConfigurableTestModelRuntimeVerifier =
        (config.modelRuntimeVerifier as? ConfigurableTestModelRuntimeVerifier)
            ?: ConfigurableTestModelRuntimeVerifier()
    private val effectiveModelRuntimeVerifier: ModelRuntimeVerifier =
        config.modelRuntimeVerifier ?: testModelRuntimeVerifier
    val importedModelStorage: ImportedModelStorage
    val modelPackageImporter: ModelPackageImporter
    val testModelManager: RecordingTestModelManager = RecordingTestModelManager()
    val vectorIndexInvalidationCount: AtomicInteger = AtomicInteger(0)
    val quiesceCount: AtomicInteger = AtomicInteger(0)
    val recommendationInvalidationCount: AtomicInteger = AtomicInteger(0)
    val modelSelectionCoordinator: ModelSelectionCoordinator

    val thumbnailKickCount: AtomicInteger = AtomicInteger(0)
    val thumbnailScheduler: ThumbnailScheduler
    val mediaDeletionCoordinator: MediaDeletionCoordinator
    val deletionService: PersistentDeletionService
    val mediaSource: MediaSource
    val hybridIndexer: HybridIndexer
    val libraryPipelineCoordinator: LibraryPipelineCoordinator
    val albumRepository: AlbumRepository
    val databaseExporter: DatabaseExporter
    val databaseImporter: DatabaseImporter

    val viewModelStore: ViewModelStore = ViewModelStore()
    val albumViewModel: AlbumViewModel
    val settingsViewModel: SettingsViewModel
    val faceSwapViewModel: FaceSwapViewModel
    val pluginViewModel: PluginViewModel?

    val seeder: RoomLibrarySeeder

    private val closed: AtomicBoolean = AtomicBoolean(false)

    init {
        acquireWindowRequestedSizeProperty()
        try {
            resetProcessSingletons(context)
            workManagerHelper.install(context)
            coilImageLoader = TestCoilImageLoader(context).apply { install() }
            mediaFactory = TempMediaFileFactory(
                existingRoot = config.sharedTempRoot,
                ownsTempRoot = config.sharedTempRoot == null || config.ownsSharedTempRoot,
            )

            database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()

            AnalysisBitmapResolver.initialize(
                mediaDao = database.mediaDao(),
                thumbnailCacheDao = database.thumbnailCacheDao(),
            )

            settingsPrefsFile = config.persistedSettingsFile
                ?: File(mediaFactory.tempRoot, "settings_${UUID.randomUUID()}.preferences_pb")
            val existedBeforeInit = settingsPrefsFile.exists()
            settingsDataStore = PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { settingsPrefsFile },
            )
            settingsStore = SettingsStore(settingsDataStore)
            if (!existedBeforeInit || config.reapplyInitialSettingsOnExistingStore) {
                applyInitialSettings(settingsStore, config, mediaFactory.tempRoot)
            }

            externalVolumePrefsFile = File(mediaFactory.tempRoot, "ext_volumes_${UUID.randomUUID()}.preferences_pb")
            externalVolumePrefsDataStore = PreferenceDataStoreFactory.create(
                scope = dataStoreScope,
                produceFile = { externalVolumePrefsFile },
            )
            externalVolumePreferencesStore = ExternalVolumePreferencesStore(externalVolumePrefsDataStore)
            smbCredsDir = File(mediaFactory.tempRoot, "smb_creds_${UUID.randomUUID()}").apply { mkdirs() }
            smbCredentialStore = SmbCredentialStore(
                storageDir = smbCredsDir,
                cipherDelegate = SmbCredentialStore.InMemoryAeadCipherDelegate(),
            )
            smbConnectionPool = SmbConnectionPool(credentialStore = smbCredentialStore)
            storageBackendRegistry = StorageBackendRegistry()
            externalShareCache = ExternalShareCache(
                cacheDir = File(mediaFactory.tempRoot, "ext_share_${UUID.randomUUID()}").apply { mkdirs() },
                backendRegistry = storageBackendRegistry,
            )
            portableLibraryProbe = PortableLibraryProbe(
                database = database,
                storageBackendRegistry = storageBackendRegistry,
                smbCredentialStore = smbCredentialStore,
            )
            textCompanionLookup = config.textCompanionLookupOverride
                ?: EditionConfiguration.createTextCompanionLookup(context)

            importedModelStorage = ImportedModelStorage(context.filesDir, context.codeCacheDir)
            modelPackageImporter = ModelPackageImporter(
                context = context,
                storage = importedModelStorage,
                zipValidator = ZipModelSecurityValidator(),
                contractValidator = ModelContractAndSmokeValidator(
                    runtimeVerifier = effectiveModelRuntimeVerifier,
                    smokeTimeoutMs = config.smokeTimeoutMs,
                ),
            )

        capabilityRegistry = CapabilityRegistryV2().apply {
            if (editionFeatures.allowsCapabilitySlot("face")) {
                registerSlot(
                    CapabilitySlot(
                        slotId = "face",
                        displayName = "人脸检测与聚类",
                        description = "测试人脸检测与 512D 特征提取",
                        interfaceClass = FaceProvider::class,
                        defaultProviderId = fakeFaceProvider.providerId,
                        icon = "🧑",
                        required = true,
                    ),
                )
                registerProvider(
                    slotId = "face",
                    providerId = fakeFaceProvider.providerId,
                    provider = fakeFaceProvider,
                    isDefault = true,
                    providerType = ProviderType.BUILTIN,
                )
                updateProviderModelStatus(
                    slotId = "face",
                    providerId = fakeFaceProvider.providerId,
                    readiness = if (config.faceProviderReady) ModelReadiness.READY else ModelReadiness.NOT_DOWNLOADED,
                )
            }

            if (editionFeatures.allowsCapabilitySlot("scene")) {
                registerSlot(
                    CapabilitySlot(
                        slotId = "scene",
                        displayName = "场景分类",
                        description = "测试场景分类",
                        interfaceClass = SceneProvider::class,
                        defaultProviderId = fakeSceneProvider.providerId,
                        icon = "🏷️",
                        required = false,
                    ),
                )
                registerProvider(
                    slotId = "scene",
                    providerId = fakeSceneProvider.providerId,
                    provider = fakeSceneProvider,
                    isDefault = true,
                    providerType = ProviderType.BUILTIN,
                )
                updateProviderModelStatus(
                    slotId = "scene",
                    providerId = fakeSceneProvider.providerId,
                    readiness = ModelReadiness.READY,
                )
            }

            if (editionFeatures.allowsCapabilitySlot("quality")) {
                registerSlot(
                    CapabilitySlot(
                        slotId = "quality",
                        displayName = "质量评估",
                        description = "测试质量评估",
                        interfaceClass = QualityProvider::class,
                        defaultProviderId = fakeQualityProvider.providerId,
                        icon = "⭐",
                        required = false,
                    ),
                )
                registerProvider(
                    slotId = "quality",
                    providerId = fakeQualityProvider.providerId,
                    provider = fakeQualityProvider,
                    isDefault = true,
                    providerType = ProviderType.BUILTIN,
                )
                updateProviderModelStatus(
                    slotId = "quality",
                    providerId = fakeQualityProvider.providerId,
                    readiness = ModelReadiness.READY,
                )
            }

            if (editionFeatures.allowsCapabilitySlot("semantic")) {
                registerSlot(
                    CapabilitySlot(
                        slotId = "semantic",
                        displayName = "语义嵌入",
                        description = "测试跨模态语义嵌入",
                        interfaceClass = SemanticEmbedProvider::class,
                        defaultProviderId = fakeSemanticProvider.providerId,
                        icon = "🔍",
                        required = false,
                    ),
                )
                registerProvider(
                    slotId = "semantic",
                    providerId = fakeSemanticProvider.providerId,
                    provider = fakeSemanticProvider,
                    isDefault = true,
                    providerType = ProviderType.BUILTIN,
                )
                updateProviderModelStatus(
                    slotId = "semantic",
                    providerId = fakeSemanticProvider.providerId,
                    readiness = if (config.semanticProviderReady) ModelReadiness.READY else ModelReadiness.NOT_DOWNLOADED,
                )
            }

            if (editionFeatures.allowsCapabilitySlot("ocr")) {
                registerSlot(
                    CapabilitySlot(
                        slotId = "ocr",
                        displayName = "文字识别",
                        description = "测试文字识别",
                        interfaceClass = OcrProvider::class,
                        defaultProviderId = fakeOcrProvider.providerId,
                        icon = "📝",
                        required = false,
                    ),
                )
                registerProvider(
                    slotId = "ocr",
                    providerId = fakeOcrProvider.providerId,
                    provider = fakeOcrProvider,
                    isDefault = true,
                    providerType = ProviderType.BUILTIN,
                )
                updateProviderModelStatus(
                    slotId = "ocr",
                    providerId = fakeOcrProvider.providerId,
                    readiness = ModelReadiness.READY,
                )
            }

            if (editionFeatures.showPluginManager) {
                ImportedProviderRegistryHelper.registerImportedProviders(
                    context = context,
                    registry = this,
                    storage = importedModelStorage,
                    editionFeatures = editionFeatures,
                )
                if (config.restorePersistedModelSelections) {
                    restorePersistedProviderSelections(this, settingsStore, editionFeatures)
                }
            }
        }

        extensionPluginRegistry = ExtensionPluginRegistry(
            loader = NoOpPluginLoader(),
            appContext = context,
        )
        if (config.registerFakeInSwapper && editionFeatures.showFaceSwap) {
            extensionPluginRegistry.registerBuiltin(
                fakeInSwapperPlugin,
                fakeInSwapperPlugin.getManifest(),
            )
        }

        faceThumbDir = File(mediaFactory.tempRoot, "face_thumbs").apply { mkdirs() }
        analysisStageFactory = AnalysisStageFactory(
            mediaDao = database.mediaDao(),
            faceDao = database.faceDao(),
            faceClusterDao = database.faceClusterDao(),
            embeddingDao = database.embeddingDao(),
            capabilityRegistry = capabilityRegistry,
            semanticDao = database.semanticDao(),
            database = database,
            faceThumbDir = faceThumbDir,
        )
        _pluginAnalysisPipeline = createPipelineInstance()

        val thumbTaskDao = database.thumbnailTaskDao()
        val thumbCacheDao = database.thumbnailCacheDao()
        thumbnailScheduler = ThumbnailScheduler(
            enqueueInteractive = thumbTaskDao::enqueueInteractive,
            reactivateInfrastructureDone = thumbTaskDao::reactivateInfrastructureDone,
            findExact = thumbCacheDao::getExact,
            touchReady = { path, type, version, size, format, timestamp, touchBefore ->
                thumbCacheDao.touchThrottled(path, type, version, size, format, timestamp, touchBefore)
            },
            resolveCanonicalSourceVersion = thumbTaskDao::resolveCanonicalSourceVersion,
            kickDispatcher = { thumbnailKickCount.incrementAndGet() },
        )

        mediaDeletionCoordinator = MediaDeletionCoordinator(
            database = database,
            profileId = editionFeatures.editionId,
            faceThumbDir = faceThumbDir,
        )
        deletionService = PersistentDeletionService(
            database.deletionTombstoneDao(),
            mediaDeletionCoordinator,
        )
        mediaSource = MediaSource(context)

        hybridIndexer = HybridIndexer(
            context = context,
            profileId = editionFeatures.editionId,
            mediaDao = database.mediaDao(),
            database = database,
            faceDao = database.faceDao(),
            embeddingDao = database.embeddingDao(),
            mediaSource = mediaSource,
            analysisStateDao = database.analysisStateDao(),
            analysisTaskDao = database.analysisTaskDao(),
            featureStoreDao = database.featureStoreDao(),
            enhancementOutboxDao = database.enhancementOutboxDao(),
            scanRunDao = database.scanRunDao(),
            scanStagingDao = database.scanStagingDao(),
            mediaChangeDao = database.mediaChangeDao(),
            deletionTombstoneDao = database.deletionTombstoneDao(),
            mediaDeletionCoordinator = mediaDeletionCoordinator,
            pluginPipelineSupplier = { _pluginAnalysisPipeline },
            onStageRerunPrepared = { stageId -> settingsStore.clearPendingRebuildStage(stageId) },
        )

        libraryPipelineCoordinator = LibraryPipelineCoordinator(
            context = context,
            database = database,
            indexer = hybridIndexer,
            analysisPipeline = { _pluginAnalysisPipeline },
        )

        settingsRepository = SettingsRepository(
            store = settingsStore,
            onScanScopeChanged = { reason ->
                libraryPipelineCoordinator.markScanScopeChanged(reason)
                libraryPipelineCoordinator.wake()
            },
        )

        val snapshotStore = if (config.withRecommendationSnapshotStore) {
            RecommendationSnapshotStore(
                file = File(mediaFactory.tempRoot, "recommendations_snapshot_${UUID.randomUUID()}.json"),
            )
        } else {
            null
        }

        portableArchiveExporter = PortableArchiveExporter(
            database = database,
            isLite = !isFullEdition,
        )
        portableArchiveImporter = PortableArchiveImporter(
            database = database,
            isLite = !isFullEdition,
        )

        lateinit var lateSyncEngine: PortableSnapshotSyncEngine
        lateinit var lateMountMonitor: VolumeMountMonitor

        val delegatingExternalTrashPurgePort = object : ExternalTrashPurgePort {
            override suspend fun purgeExternalTrashItems(
                extPaths: List<String>,
            ): ExternalTrashPurgePort.PurgeOutcome =
                lateSyncEngine.purgeExternalTrashItems(extPaths)
        }

        coldArchiveMigrator = if (config.coldArchiveCleanupHandler != null) {
            ColdArchiveMigrator(
                database = database,
                mediaDeletionCoordinator = mediaDeletionCoordinator,
                prefsStore = externalVolumePreferencesStore,
                syncEngineSupplier = { lateSyncEngine },
                isLite = !isFullEdition,
                cleanupHandler = config.coldArchiveCleanupHandler,
            )
        } else {
            ColdArchiveMigrator(
                database = database,
                mediaDeletionCoordinator = mediaDeletionCoordinator,
                prefsStore = externalVolumePreferencesStore,
                syncEngineSupplier = { lateSyncEngine },
                isLite = !isFullEdition,
            )
        }

        val portableMobileFallbackRunnerInstance = EditionConfiguration.createMobileFallbackRunner(
            appContext = context,
            database = database,
            storageBackendRegistry = storageBackendRegistry,
            capabilityRegistry = capabilityRegistry,
            prefsStore = externalVolumePreferencesStore,
            externalShareCache = externalShareCache,
            syncEngineSupplier = { lateSyncEngine },
        )
        val delegatingMobileFallbackRunner = PortableMobileFallbackRunner { libraryId ->
            portableMobileFallbackRunnerInstance?.runManualFallback(libraryId)
                ?: MobileFallbackOutcome(
                    success = false,
                    errorMessage = "当前版本不支持本机兜底识别",
                )
        }

        albumRepository = AlbumRepository(
            settingsRepository = settingsRepository,
            mediaDao = database.mediaDao(),
            database = database,
            faceDao = database.faceDao(),
            embeddingDao = database.embeddingDao(),
            mediaSource = mediaSource,
            albumBuilder = AlbumBuilder(),
            recommendationEngine = RecommendationEngine(
                semanticClusterRecommender = if (editionFeatures.enableSemanticSearch) {
                    SemanticClusterRecommender(
                        embeddingDao = database.embeddingDao(),
                        mediaDao = database.mediaDao(),
                        semanticDao = database.semanticDao(),
                    )
                } else {
                    null
                },
            ),
            recommendationSnapshotStore = snapshotStore,
            hybridIndexer = hybridIndexer,
            libraryPipelineCoordinator = libraryPipelineCoordinator,
            thumbnailScheduler = thumbnailScheduler,
            deletionService = deletionService,
            mediaDeletionCoordinator = mediaDeletionCoordinator,
            keywordSearchProfile = editionFeatures.keywordSearchProfile,
            semanticSearchEnabled = editionFeatures.enableSemanticSearch,
            semanticProviderFactory = if (editionFeatures.enableSemanticSearch) {
                { capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic") }
            } else {
                null
            },
            ocrProviderFactory = if (editionFeatures.allowsCapabilitySlot("ocr")) {
                { capabilityRegistry.getActiveProvider<OcrProvider>("ocr") }
            } else {
                null
            },
            faceProviderFactory = if (editionFeatures.allowsCapabilitySlot("face")) {
                { capabilityRegistry.getActiveProvider<FaceProvider>("face") }
            } else {
                null
            },
            allowFaceClusterMaintenance = editionFeatures.allowFaceClusterMaintenance,
            context = context,
            textCompanionLookup = if (editionFeatures.enableSemanticSearch) {
                textCompanionLookup
            } else {
                NoOpTextCompanionLookup
            },
            externalShareCache = externalShareCache,
            externalTrashPurgePort = delegatingExternalTrashPurgePort,
            smbCredentialStore = smbCredentialStore,
            onVolumeRemoved = { libraryId -> lateMountMonitor.onVolumeRemoved(libraryId) },
            onPortableDeltasEnqueued = { libraryIds ->
                lateSyncEngine.flushPendingIfOnlineAndWritable(libraryIds)
            },
            storageBackendRegistry = storageBackendRegistry,
            portableLibraryProbe = portableLibraryProbe,
            portableMobileFallbackRunner = delegatingMobileFallbackRunner,
            coldArchiveMigrator = coldArchiveMigrator,
            portableArchiveExporter = portableArchiveExporter,
            portableArchiveImporter = portableArchiveImporter,
            onSyncVolumeNow = { libraryId -> lateMountMonitor.triggerProbeNow(libraryId) },
            smbConnectionPool = smbConnectionPool,
        )

        lateSyncEngine = PortableSnapshotSyncEngine(
            database = database,
            storageBackendRegistry = storageBackendRegistry,
            mediaDeletionCoordinator = mediaDeletionCoordinator,
            prefsStore = externalVolumePreferencesStore,
            isLite = !isFullEdition,
            onVolumeUiRefresh = { libraryId ->
                albumRepository.onExternalVolumeMounted(libraryId)
            },
            onLeaseObserved = { libraryId, lease ->
                albumRepository.updatePortableLease(libraryId, lease)
            },
            onPreliminaryMediaReady = { libraryId ->
                albumRepository.onExternalVolumeMediaReady(libraryId)
            },
            onSyncProgress = { libraryId, progress ->
                albumRepository.updatePortableSyncProgress(libraryId, progress)
            },
        )
        portableSnapshotSyncEngine = lateSyncEngine

        lateMountMonitor = VolumeMountMonitor(
            context = context,
            database = database,
            prefsStore = externalVolumePreferencesStore,
            storageBackendRegistry = storageBackendRegistry,
            smbConnectionPool = smbConnectionPool,
            monitorScope = portableScope,
            tcpProbe = config.tcpProbe,
            safAvailabilityChecker = config.safAvailabilityChecker ?: { vol ->
                if (storageBackendRegistry.getBackend(vol.libraryId, com.renyxin.localalbum.core.storage.StorageChannel.SAF) != null) {
                    true
                } else {
                    val uriStr = vol.safTreeUri?.trim()?.takeIf { it.isNotEmpty() }
                    val doc = uriStr?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
                        ?.let { runCatching { androidx.documentfile.provider.DocumentFile.fromTreeUri(context, it) }.getOrNull() }
                    doc != null && doc.exists() && doc.isDirectory && doc.canRead()
                }
            },
            wifiConnectedChecker = config.wifiConnectedChecker ?: { true },
            backendFactory = config.volumeBackendFactory,
            onVolumeUiRefresh = { libraryId ->
                albumRepository.onExternalVolumeMounted(libraryId)
            },
            onVolumeDisconnected = { libraryId, clearExternalThumbs ->
                albumRepository.onExternalVolumeDisconnected(libraryId, clearExternalThumbs)
            },
            debounceMs = config.volumeMountMonitorDebounceMs,
        ).apply {
            setFullSyncDelegate(portableSnapshotSyncEngine)
            setCancelSyncDelegate { libraryId ->
                portableSnapshotSyncEngine.cancelActiveSync(libraryId)
            }
            if (config.registerVolumeMountMonitorReceivers) {
                start()
            }
        }
        volumeMountMonitor = lateMountMonitor

        databaseExporter = DatabaseExporter(
            mediaDao = database.mediaDao(),
            faceDao = database.faceDao(),
            embeddingDao = database.embeddingDao(),
            database = database,
        )
        databaseImporter = DatabaseImporter(
            mediaDao = database.mediaDao(),
            faceDao = database.faceDao(),
            embeddingDao = database.embeddingDao(),
            database = database,
        )

        modelSelectionCoordinator = ModelSelectionCoordinator(
            context = context,
            editionFeatures = editionFeatures,
            capabilityRegistry = capabilityRegistry,
            modelManager = testModelManager,
            settingsStore = settingsStore,
            modelPackageImporter = modelPackageImporter,
            rebuildPipeline = { rebuildPluginAnalysisPipeline() },
            invalidateRecommendations = {
                recommendationInvalidationCount.incrementAndGet()
                albumRepository.invalidateRecommendations()
            },
            invalidateVectorIndex = {
                vectorIndexInvalidationCount.incrementAndGet()
                CompactQuantizedVectorIndex.invalidate()
            },
            quiesceAnalysis = {
                quiesceCount.incrementAndGet()
                com.renyxin.localalbum.data.worker.AnalysisWorker.cancelForCorePreemption(context.applicationContext)
            },
            onPipelineRebuilt = { libraryPipelineCoordinator.reconcileActiveAnalysisScopes() },
        )

        val vmProvider = ViewModelProvider(
            viewModelStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = when (modelClass) {
                    AlbumViewModel::class.java -> AlbumViewModel(
                        repository = albumRepository,
                        application = context,
                        progressManager = analysisProgressManager,
                    ) as T
                    SettingsViewModel::class.java -> SettingsViewModel(
                        repository = settingsRepository,
                        externalVolumePreferencesStore = externalVolumePreferencesStore,
                    ) as T
                    FaceSwapViewModel::class.java -> FaceSwapViewModel(
                        capabilityRegistry = capabilityRegistry,
                        extensionRegistry = extensionPluginRegistry,
                    ) as T
                    PluginViewModel::class.java -> PluginViewModel(
                        appContext = context,
                        database = database,
                        capabilityRegistry = capabilityRegistry,
                        extensionRegistry = extensionPluginRegistry,
                        modelManager = testModelManager,
                        modelSelectionCoordinator = modelSelectionCoordinator,
                        modelPackageImporter = modelPackageImporter,
                        editionFeatures = editionFeatures,
                    ) as T
                    else -> throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            },
        )

        albumViewModel = vmProvider[AlbumViewModel::class.java]
        settingsViewModel = vmProvider[SettingsViewModel::class.java]
        faceSwapViewModel = vmProvider[FaceSwapViewModel::class.java]
        pluginViewModel = if (editionFeatures.showPluginManager) {
            vmProvider[PluginViewModel::class.java]
        } else {
            null
        }

        seeder = RoomLibrarySeeder(
            database = database,
            mediaFactory = mediaFactory,
            albumRepository = albumRepository,
            editionFeatures = editionFeatures,
        )
        } catch (t: Throwable) {
            releaseWindowRequestedSizeProperty()
            throw t
        }
    }

    private val pipelineLock = Any()

    private fun createPipelineInstance(): PluginAnalysisPipeline = PluginAnalysisPipeline.create(
        plan = analysisStageFactory.createPlan(
            inclusionPolicy = StageInclusionPolicy(editionFeatures.scanFeaturePolicy),
            planType = AnalysisPlanType.ENHANCEMENT,
        ),
        analysisStateDao = database.analysisStateDao(),
        releaseStageResources = { stageId ->
            when (stageId) {
                AnalysisStage.STAGE_SEMANTIC ->
                    capabilityRegistry.getActiveProvider<SemanticEmbedProvider>("semantic")?.release()
                AnalysisStage.STAGE_FACE ->
                    capabilityRegistry.getActiveProvider<FaceProvider>("face")?.release()
                AnalysisStage.STAGE_SCENE ->
                    capabilityRegistry.getActiveProvider<SceneProvider>("scene")?.release()
                AnalysisStage.STAGE_OCR ->
                    capabilityRegistry.getActiveProvider<OcrProvider>("ocr")?.release()
            }
            testModelManager.evictUnusedModels()
        },
        progressManager = analysisProgressManager,
    )

    fun currentPluginAnalysisPipeline(): PluginAnalysisPipeline = _pluginAnalysisPipeline

    fun rebuildPluginAnalysisPipeline(): PluginAnalysisPipeline = synchronized(pipelineLock) {
        val next = createPipelineInstance()
        _pluginAnalysisPipeline = next
        next
    }

    /** Reads the current persisted [SettingsState] directly from DataStore. */
    fun readSettingsState(): SettingsState = runBlocking { settingsRepository.state.first() }

    /**
     * Cleanly closes this harness WITHOUT deleting [mediaFactory.tempRoot], then constructs a
     * brand-new companion harness (fresh Room DB + fresh DataStore + freshly installed Coil &
     * WorkManager) that takes ownership of [mediaFactory.tempRoot] (for Tier 4 J5 Backup &
     * Disaster Recovery flows).
     *
     * Calling [close] again on the old harness afterwards is a safe no-op, and closing the
     * returned companion harness recursively deletes the shared temp root.
     */
    open fun closeAndCreateFreshCompanionHarness(
        configOverride: HarnessConfig = config.copy(sharedTempRoot = mediaFactory.tempRoot),
    ): SimulatedUserAppHarness = closeAndCreateFreshCompanionHarness(
        preserveModelState = false,
        configOverride = configOverride,
    )

    open fun closeAndCreateFreshCompanionHarness(
        preserveModelState: Boolean,
        configOverride: HarnessConfig = config,
    ): SimulatedUserAppHarness {
        val sharedRoot = mediaFactory.tempRoot
        val existingPrefs = settingsPrefsFile
        close(deleteTempRoot = false)
        val nextConfig = if (preserveModelState) {
            configOverride.copy(
                sharedTempRoot = sharedRoot,
                ownsSharedTempRoot = true,
                persistedSettingsFile = existingPrefs,
                reapplyInitialSettingsOnExistingStore = false,
                restorePersistedModelSelections = true,
            )
        } else {
            configOverride.copy(
                sharedTempRoot = sharedRoot,
                ownsSharedTempRoot = true,
            )
        }
        return SimulatedUserAppHarness(nextConfig)
    }

    /**
     * Alias for [closeAndCreateFreshCompanionHarness] so callers cannot accidentally leak or
     * clobber process singletons (`Coil`, `WorkManager`, `AnalysisBitmapResolver`) across two
     * concurrently open harnesses.
     */
    open fun createFreshCompanionHarness(
        configOverride: HarnessConfig = config.copy(sharedTempRoot = mediaFactory.tempRoot),
    ): SimulatedUserAppHarness = closeAndCreateFreshCompanionHarness(configOverride)

    /**
     * Pre-warms `SettingsViewModel` DataStore emission and `AlbumRepository` DB restoration, then
     * mounts the real [LocalAlbumApp] inside [LocalAlbumTheme] + [Surface] matching
     * `MainActivity.kt:91-118`.
     *
     * Relies natively on Robolectric `@Config(qualifiers = ...)` without wrapping a fixed-size
     * `Box` or un-remembered `LocalConfiguration` (`neverEqualPolicy()`). Only applies a
     * `remember`-ed `LocalConfiguration` override if [widthDp] or [heightDp] is explicitly passed
     * and differs from `LocalConfiguration.current`.
     */
    fun mountApp(
        composeRule: ComposeContentTestRule,
        widthDp: Int? = null,
        heightDp: Int? = null,
        includeProgressManager: Boolean = config.includeProgressManager,
        autoAdvanceClock: Boolean = true,
        useActivityResultRegistry: Boolean = true,
    ) {
        runBlocking {
            albumRepository.restoreFromDbIfNeeded()
        }
        awaitSettingsViewModelSync()
        composeRule.mainClock.autoAdvance = autoAdvanceClock

        composeRule.setContent {
            val settingsState by settingsViewModel.state.collectAsStateWithLifecycle()
            val themeMode = themeModeFromPersisted(settingsState.themeMode)
            val baseConfig = LocalConfiguration.current
            val needsConfigOverride = (widthDp != null && baseConfig.screenWidthDp != widthDp) ||
                (heightDp != null && baseConfig.screenHeightDp != heightDp)
            val overrideConfig = if (needsConfigOverride) {
                val targetW = widthDp ?: baseConfig.screenWidthDp
                val targetH = heightDp ?: baseConfig.screenHeightDp
                remember(baseConfig, targetW, targetH) {
                    Configuration(baseConfig).apply {
                        screenWidthDp = targetW
                        screenHeightDp = targetH
                        smallestScreenWidthDp = minOf(targetW, targetH)
                    }
                }
            } else {
                null
            }

            val renderApp: @Composable () -> Unit = {
                LocalAlbumTheme(themeMode = themeMode) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        LocalAlbumApp(
                            albumViewModel = albumViewModel,
                            settingsViewModel = settingsViewModel,
                            pluginViewModel = if (editionFeatures.showPluginManager) pluginViewModel else null,
                            faceSwapViewModel = faceSwapViewModel,
                            editionFeatures = editionFeatures,
                            progressManager = if (includeProgressManager) {
                                pluginAnalysisPipeline.progressManager
                            } else {
                                null
                            },
                        )
                    }
                }
            }

            when {
                useActivityResultRegistry && overrideConfig != null -> {
                    CompositionLocalProvider(
                        LocalActivityResultRegistryOwner provides activityResultRegistryOwner,
                        LocalConfiguration provides overrideConfig,
                    ) {
                        renderApp()
                    }
                }
                useActivityResultRegistry -> {
                    CompositionLocalProvider(
                        LocalActivityResultRegistryOwner provides activityResultRegistryOwner,
                    ) {
                        renderApp()
                    }
                }
                overrideConfig != null -> {
                    CompositionLocalProvider(
                        LocalConfiguration provides overrideConfig,
                    ) {
                        renderApp()
                    }
                }
                else -> renderApp()
            }
        }
        ComposeE2eUtils.pumpAndSettle(composeRule)
    }

    fun mountPhoneApp(
        composeRule: ComposeContentTestRule,
        includeProgressManager: Boolean = config.includeProgressManager,
        useActivityResultRegistry: Boolean = true,
    ) = mountApp(
        composeRule = composeRule,
        widthDp = null,
        heightDp = null,
        includeProgressManager = includeProgressManager,
        useActivityResultRegistry = useActivityResultRegistry,
    )

    fun mountTabletApp(
        composeRule: ComposeContentTestRule,
        includeProgressManager: Boolean = config.includeProgressManager,
        useActivityResultRegistry: Boolean = true,
    ) = mountApp(
        composeRule = composeRule,
        widthDp = ComposeE2eUtils.TABLET_WIDTH_DP,
        heightDp = ComposeE2eUtils.TABLET_HEIGHT_DP,
        includeProgressManager = includeProgressManager,
        useActivityResultRegistry = useActivityResultRegistry,
    )

    private fun awaitSettingsViewModelSync(timeoutMs: Long = 3_000L) {
        val expected = readSettingsState()
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            ShadowLooper.idleMainLooper()
            val current = settingsViewModel.state.value
            if (
                current.onboardingCompleted == expected.onboardingCompleted &&
                current.themeMode == expected.themeMode &&
                current.albumSortMode == expected.albumSortMode &&
                current.showNomediaDirectories == expected.showNomediaDirectories &&
                current.showAnalysisProgressUi == expected.showAnalysisProgressUi &&
                current.scanRoots == expected.scanRoots &&
                current.ignoreDirNames == expected.ignoreDirNames
            ) {
                return
            }
            Thread.sleep(10L)
        }
    }

    override fun close() {
        close(deleteTempRoot = true)
    }

    fun close(deleteTempRoot: Boolean) {
        if (!closed.compareAndSet(false, true)) return
        try {
            runCatching { volumeMountMonitor.close() }
            runCatching {
                portableScope.cancel()
                runBlocking { portableScope.coroutineContext[Job]?.join() }
            }
            runCatching { smbConnectionPool.close() }
            runCatching { runBlocking { externalShareCache.evictAll() } }
            runCatching { viewModelStore.clear() }
            runCatching { albumRepository.dispose() }
            runCatching { extensionPluginRegistry.shutdown() }
            runCatching { runBlocking { capabilityRegistry.shutdown() } }
            runCatching {
                dataStoreScope.cancel()
                runBlocking { dataStoreScope.coroutineContext[Job]?.join() }
            }
            runCatching { database.close() }
            runCatching { workManagerHelper.close(context) }
            runCatching { activityResultRegistry.clear() }
            runCatching { coilImageLoader.close() }
            runCatching { resetProcessSingletons(context) }
            if (deleteTempRoot) {
                runCatching { File(context.filesDir, ImportedModelStorage.ROOT_DIR_NAME).deleteRecursively() }
                runCatching { File(context.codeCacheDir, "ort_opt").deleteRecursively() }
                runCatching { File(context.filesDir, "models").deleteRecursively() }
                runCatching { mediaFactory.close() }
            } else {
                mediaFactory.releaseTempRootOwnership()
            }
        } finally {
            releaseWindowRequestedSizeProperty()
        }
    }

    companion object {
        private const val ROBOLECTRIC_USE_REQUESTED_SIZE_PROP = "robolectric.windowManager.useRequestedSize"

        private fun restorePersistedProviderSelections(
            registry: CapabilityRegistryV2,
            store: SettingsStore,
            features: EditionFeatures,
        ) {
            val persisted = runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(2_000L) {
                        store.getActiveProviderIdsSnapshot()
                    }.orEmpty()
                }
            }.getOrElse { emptyMap() }
            if (persisted.isEmpty()) return

            val staleSlots = mutableListOf<String>()
            persisted.forEach { (slotId, savedProviderId) ->
                if (!features.allowsCapabilitySlot(slotId) ||
                    slotId !in ModelImportSpec.ALLOWED_SLOTS
                ) {
                    return@forEach
                }
                if (!registry.activateProvider(slotId, savedProviderId)) {
                    val defaultId = registry.getDefaultProviderId(slotId)
                    if (defaultId != null) {
                        registry.activateProvider(slotId, defaultId)
                    }
                    staleSlots += slotId
                }
            }
            if (staleSlots.isNotEmpty()) {
                runCatching {
                    runBlocking(Dispatchers.IO) {
                        withTimeoutOrNull(2_000L) {
                            staleSlots.forEach { slotId ->
                                store.setActiveProviderId(slotId, null)
                            }
                        }
                    }
                }
            }
        }
        private val windowSizePropLock = Any()
        private var activeHarnessCount = 0
        private var previousUseRequestedSizeProp: String? = null

        private fun acquireWindowRequestedSizeProperty() {
            synchronized(windowSizePropLock) {
                if (activeHarnessCount == 0) {
                    previousUseRequestedSizeProp = System.getProperty(ROBOLECTRIC_USE_REQUESTED_SIZE_PROP)
                    System.setProperty(ROBOLECTRIC_USE_REQUESTED_SIZE_PROP, "true")
                }
                activeHarnessCount++
            }
        }

        private fun releaseWindowRequestedSizeProperty() {
            synchronized(windowSizePropLock) {
                if (activeHarnessCount > 0) {
                    activeHarnessCount--
                    if (activeHarnessCount == 0) {
                        val prev = previousUseRequestedSizeProp
                        if (prev == null) {
                            System.clearProperty(ROBOLECTRIC_USE_REQUESTED_SIZE_PROP)
                        } else {
                            System.setProperty(ROBOLECTRIC_USE_REQUESTED_SIZE_PROP, prev)
                        }
                        previousUseRequestedSizeProp = null
                    }
                }
            }
        }

        private fun applyInitialSettings(
            store: SettingsStore,
            config: HarnessConfig,
            tempRoot: File,
        ) {
            runBlocking {
                store.setOnboardingCompleted(config.onboardingCompleted)
                store.setGestureGuideShown(config.gestureGuideShown)
                store.setThemeMode(config.initialThemeMode)
                store.setShowAnalysisProgressUi(config.showAnalysisProgressUi)
                store.setAlbumSortMode(config.albumSortMode)
                store.setAnalysisSchedulingMode(config.analysisSchedulingMode)
                store.setAnalyzeOnlyWhenCharging(config.analyzeOnlyWhenCharging)
                val prefs = config.aiAnalysisPreferences.normalized()
                store.setAiAnalysisPreferences(
                    faceGroupingStrictness = prefs.faceGroupingStrictness.persistedValue,
                    faceMinimumGroupSize = prefs.faceMinimumGroupSize,
                    ocrAnalysisScope = prefs.ocrAnalysisScope.persistedValue,
                    semanticSearchStrictness = prefs.semanticSearchStrictness.persistedValue,
                    semanticSearchResultCount = prefs.semanticSearchResultCount,
                    recommendationPreference = prefs.recommendationPreference.persistedValue,
                    skipNonPhotoFaceDetection = prefs.skipNonPhotoFaceDetection,
                )
                AiAnalysisPreferencesRuntime.update(prefs)
                val effectiveScanRoots = buildList {
                    if (config.includeTempRootAsScanRoot) {
                        add(tempRoot.absolutePath)
                    }
                    addAll(config.scanRoots)
                }.distinct()
                for (root in effectiveScanRoots) {
                    if (store.addScanRoot(root)) {
                        store.acknowledgeScanScopeChange("scan_root_added")
                    }
                }
                for (ignore in config.ignoreDirNames) {
                    if (store.addIgnoreDir(ignore)) {
                        store.acknowledgeScanScopeChange("ignore_rule_added")
                    }
                }
                if (store.setShowNomediaDirectories(config.showNomediaDirectories)) {
                    store.acknowledgeScanScopeChange("nomedia_policy_changed")
                }
            }
        }

        fun resetProcessSingletons(context: Context) {
            CompactQuantizedVectorIndex.invalidate()
            InferenceMetrics.reset()
            AiAnalysisPreferencesRuntime.update(AiAnalysisPreferences())
            AnalysisSchedulingRuntime.update(
                AnalysisSchedulingResolver.resolve(
                    AnalysisSchedulingMode.AUTO,
                    AnalysisDeviceCapabilities(
                        logicalCpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                        totalMemoryBytes = 6L * 1024L * 1024L * 1024L,
                        availableMemoryBytes = 2L * 1024L * 1024L * 1024L,
                        lowMemory = false,
                        thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    ),
                ),
            )
            ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_NONE }
            ThermalGuard.sleeper = { ms -> delay(ms) }
            AnalysisBitmapResolver.resetForTest()
            listOf(
                "core_scan_pause",
                "analysis_resume",
                "fts_maintenance_prefs",
                "acceleration_policy",
            ).forEach { name ->
                runCatching {
                    context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                }
            }
        }
    }
}
