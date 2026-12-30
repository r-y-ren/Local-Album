package com.renyxin.localalbum.edition

import androidx.compose.runtime.Composable
import com.renyxin.localalbum.core.media.VideoTimelineMarker
import com.renyxin.localalbum.core.model.MediaItem
import com.renyxin.localalbum.core.model.MediaQueryContext
import com.renyxin.localalbum.data.repo.ScanState
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

/** Lite registers no people-album, semantic-search, or AI-analysis-preference destination. */
object EditionUiContribution {
    internal val registeredDestinationIds: Set<String> = emptySet()

    fun acceptsDestination(destinationId: String): Boolean = destinationId in registeredDestinationIds

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun renderDestination(
        destinationId: String,
        albumViewModel: AlbumViewModel,
        settingsViewModel: SettingsViewModel,
        scanState: ScanState,
        showAnalysisProgressUi: Boolean,
        onBack: () -> Unit,
        onMediaClick: (MediaItem, MediaQueryContext) -> Unit,
    ): Boolean = false

    const val hasPrimaryQuickAccessEntry: Boolean = false

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun primaryQuickAccessEntry(
        onNavigate: (String) -> Unit,
        isDragging: Boolean = false,
        onClickEnabled: Boolean = true,
    ) = Unit

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun settingsFeatureEntries(onNavigate: (String) -> Unit) = Unit

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun storageCompanionEntry(onNavigate: (String) -> Unit) = Unit

    @Suppress("UNUSED_PARAMETER")
    suspend fun loadVideoMarkers(
        albumViewModel: AlbumViewModel,
        filePath: String,
    ): List<VideoTimelineMarker> = emptyList()

    fun supportsPortableMobileFallback(): Boolean = false

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun PortableMobileFallbackAction(
        volume: com.renyxin.localalbum.data.db.entity.LibraryVolumeEntity,
        activeLease: com.renyxin.localalbum.core.portable.PortableLeaseStatus?,
        isRunning: Boolean,
        isWritable: Boolean,
        onRunFallback: (String) -> Unit,
    ) = Unit

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun ExternalVolumesCompanionSection(
        externalPrefs: com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesSnapshot,
        settingsViewModel: SettingsViewModel,
    ) = Unit

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun ScanRootsPcOnlyAiToggle(
        externalPrefs: com.renyxin.localalbum.data.prefs.ExternalVolumePreferencesSnapshot,
        settingsViewModel: SettingsViewModel,
    ) = Unit

    @Composable
    @Suppress("UNUSED_PARAMETER")
    fun LanUpgradeGlobalProgressOverlay(
        visible: Boolean,
        modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
    ) = Unit
}
