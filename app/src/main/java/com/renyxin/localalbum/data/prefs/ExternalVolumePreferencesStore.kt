package com.renyxin.localalbum.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

private val Context.externalVolumePreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "local_album_external_volumes",
)

data class ExternalVolumePreferencesSnapshot(
    val autoMountSmbOnWifi: Boolean = true,
    val autoMountUsbOnAttach: Boolean = true,
    val foregroundProbeEnabled: Boolean = true,
    val clearThumbsOnDisconnectDefault: Boolean = false,
    val autoLanUpgradeOnWifiCharging: Boolean = false,
    val pcOnlyAiMode: Boolean = false,
)

/**
 * Dedicated DataStore (`local_album_external_volumes`) for external volume mount/cache
 * preferences so [SettingsStore] and [com.renyxin.localalbum.data.repo.SettingsRepository]
 * scan-scope boundaries remain isolated.
 */
class ExternalVolumePreferencesStore internal constructor(
    private val store: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.externalVolumePreferencesDataStore)

    val preferences: Flow<ExternalVolumePreferencesSnapshot> = store.data.map { prefs ->
        ExternalVolumePreferencesSnapshot(
            autoMountSmbOnWifi = prefs[KEY_AUTO_MOUNT_SMB_ON_WIFI] ?: true,
            autoMountUsbOnAttach = prefs[KEY_AUTO_MOUNT_USB_ON_ATTACH] ?: true,
            foregroundProbeEnabled = prefs[KEY_FOREGROUND_PROBE_ENABLED] ?: true,
            clearThumbsOnDisconnectDefault = prefs[KEY_CLEAR_THUMBS_ON_DISCONNECT_DEFAULT] ?: false,
            autoLanUpgradeOnWifiCharging = prefs[KEY_AUTO_LAN_UPGRADE_ON_WIFI_CHARGING] ?: false,
            pcOnlyAiMode = prefs[KEY_PC_ONLY_AI_MODE] ?: false,
        )
    }

    val autoMountSmbOnWifi: Flow<Boolean> = preferences.map { it.autoMountSmbOnWifi }
    val autoMountUsbOnAttach: Flow<Boolean> = preferences.map { it.autoMountUsbOnAttach }
    val foregroundProbeEnabled: Flow<Boolean> = preferences.map { it.foregroundProbeEnabled }
    val clearThumbsOnDisconnectDefault: Flow<Boolean> = preferences.map { it.clearThumbsOnDisconnectDefault }
    val autoLanUpgradeOnWifiCharging: Flow<Boolean> = preferences.map { it.autoLanUpgradeOnWifiCharging }
    val pcOnlyAiMode: Flow<Boolean> = preferences.map { it.pcOnlyAiMode }

    suspend fun currentSnapshot(): ExternalVolumePreferencesSnapshot = preferences.first()

    suspend fun setAutoMountSmbOnWifi(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_AUTO_MOUNT_SMB_ON_WIFI] = enabled
        }
    }

    suspend fun setAutoMountUsbOnAttach(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_AUTO_MOUNT_USB_ON_ATTACH] = enabled
        }
    }

    suspend fun setForegroundProbeEnabled(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_FOREGROUND_PROBE_ENABLED] = enabled
        }
    }

    suspend fun setClearThumbsOnDisconnectDefault(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_CLEAR_THUMBS_ON_DISCONNECT_DEFAULT] = enabled
        }
    }

    suspend fun setAutoLanUpgradeOnWifiCharging(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_AUTO_LAN_UPGRADE_ON_WIFI_CHARGING] = enabled
        }
    }

    suspend fun setPcOnlyAiMode(enabled: Boolean) {
        store.edit { prefs ->
            prefs[KEY_PC_ONLY_AI_MODE] = enabled
        }
    }

    suspend fun getOrCreateDeviceId(): String {
        val current = store.data.map { it[KEY_PORTABLE_DEVICE_ID] }.first()
        if (!current.isNullOrBlank()) return current
        val generated = "and-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        var resolved = generated
        store.edit { prefs ->
            val existing = prefs[KEY_PORTABLE_DEVICE_ID]
            if (!existing.isNullOrBlank()) {
                resolved = existing
            } else {
                prefs[KEY_PORTABLE_DEVICE_ID] = generated
            }
        }
        return resolved
    }

    suspend fun getAppliedPatchIds(libraryId: String): Set<String> {
        val key = appliedPatchesKey(libraryId)
        return store.data.map { it[key] }.first()
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            ?: emptySet()
    }

    suspend fun setAppliedPatchIds(libraryId: String, patchIds: Set<String>) {
        val key = appliedPatchesKey(libraryId)
        store.edit { prefs ->
            if (patchIds.isEmpty()) {
                prefs.remove(key)
            } else {
                prefs[key] = patchIds.sorted().joinToString("\n")
            }
        }
    }

    companion object {
        const val DATASTORE_NAME = "local_album_external_volumes"
        private val KEY_AUTO_MOUNT_SMB_ON_WIFI = booleanPreferencesKey("auto_mount_smb_on_wifi")
        private val KEY_AUTO_MOUNT_USB_ON_ATTACH = booleanPreferencesKey("auto_mount_usb_on_attach")
        private val KEY_FOREGROUND_PROBE_ENABLED = booleanPreferencesKey("foreground_probe_enabled")
        private val KEY_CLEAR_THUMBS_ON_DISCONNECT_DEFAULT =
            booleanPreferencesKey("clear_thumbs_on_disconnect_default")
        private val KEY_AUTO_LAN_UPGRADE_ON_WIFI_CHARGING =
            booleanPreferencesKey("auto_lan_upgrade_on_wifi_charging")
        private val KEY_PC_ONLY_AI_MODE = booleanPreferencesKey("pc_only_ai_mode")
        private val KEY_PORTABLE_DEVICE_ID = stringPreferencesKey("portable_device_id")

        private fun appliedPatchesKey(libraryId: String): Preferences.Key<String> =
            stringPreferencesKey("applied_patches_$libraryId")
    }
}
