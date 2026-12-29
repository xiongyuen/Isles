package io.isles.files

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.*

private fun limitedProfile(input: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (true) {
        val n = input.read(chunk)
        if (n < 0) break
        if (output.size() + n > MAX_PROFILE_BYTES) throw MeshFailure("配置文件不能超过 256 KiB")
        output.write(chunk,0,n)
    }
    return output.toByteArray()
}

@Composable
internal fun MeshImportDialog(dismiss: () -> Unit, onReady: (MeshConfig) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var raw by remember { mutableStateOf("") }
    var reveal by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var reading by remember { mutableStateOf(false) }

    fun load(bytes: () -> ByteArray) {
        if (reading) return
        reading = true
        reveal = false
        error = ""
        scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { MeshStore.readProfile(bytes()) }
                raw = ""
                onReady(next)
            } catch (e: CancellationException) { throw e }
            catch (e: MeshFailure) { error = e.message.orEmpty() }
            catch (_: Exception) { error = "无法导入，请检查文件权限、节点入口和配置格式" }
            finally { reading = false }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load {
            requireNotNull(resolver.openInputStream(uri)).use(::limitedProfile)
        }
    }
    AlertDialog(onDismissRequest = { if (!reading) dismiss() },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("导入 EasyTier 配置") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("优先选择手机上的 TOML 文件。也可以在 EasyTier 中点「编辑为文件」，复制配置全文并在下方粘贴。",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedButton({ picker.launch(arrayOf("*/*")) },Modifier.fillMaxWidth(),enabled = !reading) {
                Text("选择配置文件")
            }
            OutlinedTextField(raw,{ if (it.length <= MAX_PROFILE_BYTES) { raw = it; error = "" }
                  else { raw = ""; error = "配置过长，请选择文件" } },
                Modifier.fillMaxWidth(),label = { Text("粘贴 TOML 全文") },enabled = !reading,
                visualTransformation = if (reveal) VisualTransformation.None else VisualTransformation {
                    TransformedText(AnnotatedString(maskMeshProfile(it.text)),OffsetMapping.Identity)
                },minLines = 3,maxLines = 7,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (raw.isNotBlank()) {
                Text("已粘贴 " + raw.lineSequence().count() + " 行。解析后可核对网络和节点。",
                    style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton({ reveal = !reveal },enabled = !reading) {
                        Text(if (reveal) "隐藏原文" else "显示原文（含密钥）")
                    }
                    TextButton({ raw = ""; reveal = false; error = "" },enabled = !reading) { Text("清空粘贴") }
                }
            }
            Text("只在手机上解析。导入节点公钥、本机所属的访问组和高性能参数（KCP、smoltcp、MTU）。忽略原设备私钥、虚拟地址、服务监听和转发规则。粘贴后请清除剪贴板。",
                style = MaterialTheme.typography.bodySmall)
            if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (error.isNotEmpty()) Text(error,color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton({
            val contents = raw
            load { contents.toByteArray() }
        },enabled = !reading && raw.isNotBlank()) { Text("解析并预览") } },
        dismissButton = { TextButton(dismiss,enabled = !reading) { Text("取消") } })
}
