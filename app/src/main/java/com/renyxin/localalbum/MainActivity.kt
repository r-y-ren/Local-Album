package com.renyxin.localalbum

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.renyxin.localalbum.ui.LocalAlbumApp
import com.renyxin.localalbum.ui.SectionCard
import com.renyxin.localalbum.ui.theme.LocalAlbumRadius
import com.renyxin.localalbum.ui.theme.LocalAlbumSpacing
import com.renyxin.localalbum.ui.theme.LocalAlbumTheme
import com.renyxin.localalbum.ui.theme.LocalAlbumTouchTarget
import com.renyxin.localalbum.ui.theme.ThemeMode
import com.renyxin.localalbum.ui.vm.AlbumViewModel
import com.renyxin.localalbum.ui.vm.FaceSwapViewModel
import com.renyxin.localalbum.ui.vm.PluginViewModel
import com.renyxin.localalbum.ui.vm.SettingsViewModel

class MainActivity : ComponentActivity() {

    private val container by lazy {
        (application as LocalAlbumApplication).container
    }

    private val albumViewModel: AlbumViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                AlbumViewModel(
                    repository = container.albumRepository,
                    application = application,
                    progressManager = container.analysisProgressManager,
                ) as T
        }
    }

    private val settingsViewModel: SettingsViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                SettingsViewModel(
                    repository = container.settingsRepository,
                    externalVolumePreferencesStore = container.externalVolumePreferencesStore,
                    remoteCacheManager = container.remoteCacheManager,
                    remoteCachePrewarmer = container.remoteCachePrewarmer,
                ) as T
        }
    }

    private val pluginViewModel: PluginViewModel by viewModels {
        PluginViewModel.Factory(
            appContext = application,
            database = container.database,
            capabilityRegistry = container.capabilityRegistry,
            extensionRegistry = container.extensionPluginRegistry,
            modelManager = container.modelManager,
            modelStorageManager = container.modelStorageManager,
            modelDownloadManager = container.modelDownloadManager,
            modelCatalog = container.modelCatalog,
            modelSelectionCoordinator = container.modelSelectionCoordinator,
            modelPackageImporter = container.modelPackageImporter,
            editionFeatures = container.editionFeatures,
            textCompanionLookup = container.textCompanionLookup,
        )
    }

    private val faceSwapViewModel: FaceSwapViewModel by viewModels {
        FaceSwapViewModel.Factory(
            capabilityRegistry = container.capabilityRegistry,
            extensionRegistry = container.extensionPluginRegistry,
        )
    }

    private var hasPermission = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 权限检查必须在 onCreate 中进行，此时 Activity 上下文已就绪
        hasPermission.value = checkPermission()
        setContent {
            val settingsState by settingsViewModel.state.collectAsStateWithLifecycle()
            val themeMode = com.renyxin.localalbum.ui.theme.themeModeFromPersisted(settingsState.themeMode)
            LocalAlbumTheme(themeMode = themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val granted by hasPermission
                    if (!granted) {
                        PermissionGate(onRequest = { requestPermission() })
                    } else {
                        LocalAlbumApp(
                            albumViewModel = albumViewModel,
                            settingsViewModel = settingsViewModel,
                            pluginViewModel = if (container.editionFeatures.showPluginManager) {
                                pluginViewModel
                            } else {
                                null
                            },
                            faceSwapViewModel = faceSwapViewModel,
                            editionFeatures = container.editionFeatures,
                            progressManager = container.analysisProgressManager,
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasPermission.value = checkPermission()
    }

    /**
     * 权限检查策略：
     * - Android 13+ (API 33+): 同时持有 READ_MEDIA_IMAGES + READ_MEDIA_VIDEO
     * - Android 11-12 (API 30-32): MANAGE_EXTERNAL_STORAGE（isExternalStorageManager 为 API 30+ 方法，不得下探到 29）
     * - Android 10 (API 29): READ_EXTERNAL_STORAGE 运行时权限
     */
    private fun checkPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // P0-1: 必须同时拥有图片和视频权限，否则扫描结果不完整
            checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(android.Manifest.permission.READ_MEDIA_VIDEO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+: 请求细粒度媒体权限 + 通知权限（Phase 0 扫描前台服务通知）
            // 通知权限被拒时降级为仅应用内进度，不阻塞扫描功能
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.READ_MEDIA_IMAGES,
                    android.Manifest.permission.READ_MEDIA_VIDEO,
                    android.Manifest.permission.POST_NOTIFICATIONS,
                ),
                REQUEST_CODE_MEDIA_PERMISSIONS,
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11-12: 跳转系统设置页授予 MANAGE_EXTERNAL_STORAGE
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } else {
            // Android 10: READ_EXTERNAL_STORAGE 是运行时权限
            requestPermissions(
                arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE),
                REQUEST_CODE_MEDIA_PERMISSIONS,
            )
        }
    }

    @Deprecated("使用 Activity Result API；保留此回调用于兼容当前权限请求流程")
    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_MEDIA_PERMISSIONS) {
            hasPermission.value = checkPermission()
        }
    }

    companion object {
        private const val REQUEST_CODE_MEDIA_PERMISSIONS = 1001
    }
}

@Composable
internal fun PermissionGate(onRequest: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(LocalAlbumSpacing.Large),
        contentAlignment = Alignment.Center,
    ) {
        SectionCard(
            contentPadding = PaddingValues(LocalAlbumSpacing.Large),
            verticalArrangement = Arrangement.Center,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = Icons.Outlined.PhotoLibrary,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(56.dp),
                )
                Spacer(Modifier.height(LocalAlbumSpacing.Standard))
                Text(
                    text = "需要存储权限",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(LocalAlbumSpacing.Small))
                Text(
                    text = when {
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                            "需要“照片和视频”权限以扫描本地媒体"
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                            "需要“所有文件访问权限”以扫描本地媒体"
                        else ->
                            "需要“存储读取权限”以扫描本地媒体"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(LocalAlbumSpacing.Large))
                Button(
                    onClick = onRequest,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = LocalAlbumTouchTarget.MinSize),
                    shape = RoundedCornerShape(LocalAlbumRadius.Button),
                ) {
                    Text("去授权")
                }
            }
        }
    }
}
