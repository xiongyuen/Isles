package io.isles.files

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : ComponentActivity() {
    private val model by viewModels<BrowserModel>()
    private var allowed by mutableStateOf(false)
    private var requested by mutableStateOf(false)
    private val legacy = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        updateAccess()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MeshStore.changes.collect { config ->
                    if (config?.nativeVpn == true) NativeMesh.start(this@MainActivity,config)
                }
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MeshMobile.refreshVpn()
                maintainForegroundMesh(combine(MeshStore.changes,MeshNetwork.vpn) { cfg,vpn ->
                    cfg?.takeIf { it.embedded && it.vpnProblem(vpn) == null }
                }.distinctUntilChanged())
            }
        }
        SyncSchedule.scheduleCleanup(applicationContext)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme(
                primary = Color(0xFFB7C5FF), onPrimary = Color(0xFF122C82),
                primaryContainer = Color(0xFF283D74), onPrimaryContainer = Color(0xFFE2E8FF),
                background = Color(0xFF10141E), surface = Color(0xFF191E29),
                surfaceVariant = Color(0xFF262D3C), onSurfaceVariant = Color(0xFFAFB9D0),
                outlineVariant = Color(0xFF333B4D)
            ) else lightColorScheme(
                primary = Color(0xFF3454CD), onPrimary = Color.White,
                primaryContainer = Color(0xFFE4EBFF), onPrimaryContainer = Color(0xFF193CA4),
                background = Color(0xFFF4F6FB), surface = Color.White, onSurface = Color(0xFF18243C),
                surfaceVariant = Color(0xFFEFF2F8), onSurfaceVariant = Color(0xFF606D86),
                outlineVariant = Color(0xFFE5EAF3)
            )
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize(), color = colors.background) {
                    if (allowed) Browser(model, ::openFile)
                    else Welcome(requested, ::requestAccess, ::appSettings)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateAccess()
    }

    private fun updateAccess() {
        allowed = if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (allowed) model.refresh()
    }

    private fun requestAccess() {
        requested = true
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            }.recoverCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                .onFailure { appSettings() }
        } else legacy.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
    }

    private fun appSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            .onFailure { Toast.makeText(this, "请从系统设置中授权", Toast.LENGTH_LONG).show() }
    }

    private fun openFile(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { Toast.makeText(this, "无法读取文件，或未安装可打开此格式的应用", Toast.LENGTH_LONG).show() }
    }
}

@Composable
private fun Welcome(requested: Boolean, grant: () -> Unit, settings: () -> Unit) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 30.dp),
        verticalArrangement = Arrangement.Center) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFF3554CB)) {
            Icon(painterResource(R.drawable.isles), null, Modifier.size(84.dp), tint = Color.Unspecified)
        }
        Spacer(Modifier.height(28.dp))
        Text("双屿文件", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("左右滑动，在两个文件夹之间整理文件", Modifier.padding(top = 10.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
        Spacer(Modifier.height(32.dp))
        Surface(shape = RoundedCornerShape(20.dp)) {
            Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(Icons.Rounded.Shield, null, tint = MaterialTheme.colorScheme.primary)
                Column {
                    Text("允许访问存储空间", fontWeight = FontWeight.SemiBold)
                    Text(if (Build.VERSION.SDK_INT >= 30) "请在设置中开启「允许管理所有文件」，然后返回。授权后可浏览、复制和移动手机中的共享文件。"
                        else "请授予存储权限，以便浏览和整理手机中的共享文件。",
                        Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("支持本地文件及 SMB、WebDAV 共享", style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Spacer(Modifier.height(28.dp))
        Button(grant, Modifier.fillMaxWidth().height(54.dp), shape = RoundedCornerShape(16.dp)) {
            Text(if (requested) "重新授权" else "前往授权", fontSize = 16.sp)
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Rounded.ArrowForward, null, Modifier.size(20.dp))
        }
        if (requested) TextButton(settings, Modifier.align(Alignment.CenterHorizontally)) { Text("打开应用设置") }
    }
}
