package io.isles.files

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun MeshSeedFields(value: String, update: (String) -> Unit, enabled: Boolean, pins: Map<String,String>) {
    val rows = remember(value) { value.lines() }
    var focus by remember { mutableIntStateOf(-1) }
    var error by remember { mutableStateOf("") }
    fun edit(index: Int, text: String?) {
        try {
            update(editMeshSeed(value,index,text))
            error = ""
        } catch (e: IllegalArgumentException) {
            error = e.message.orEmpty()
        }
    }
    rows.forEachIndexed { index, address ->
        val label = "节点入口 " + (index + 1)
        val requester = remember { FocusRequester() }
        val pinned = address.trim() in pins && rows.indexOfFirst { it.trim() == address.trim() } == index
        OutlinedTextField(address,{ edit(index,it) },Modifier.fillMaxWidth().focusRequester(requester),
            enabled = enabled,readOnly = pinned,maxLines = 3,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri,imeAction = ImeAction.Done),
            label = { Text(label) },
            placeholder = { Text(if (index == 0) "tcp://example.com:11010" else "udp://example.com:11010") },
            trailingIcon = {
                if (pinned) Icon(Icons.Rounded.Lock,"已绑定入口公钥")
                else if (rows.size > 1) IconButton({ edit(index,null) },enabled = enabled) {
                    Icon(Icons.Rounded.Close,"移除" + label)
                }
            })
        if (index == focus) LaunchedEffect(index) {
            requester.requestFocus()
            focus = -1
        }
    }
    OutlinedButton({
        focus = rows.size
        error = ""
        update(value + "\n")
    },enabled = enabled && rows.size < MAX_MESH_SEEDS) {
        Icon(Icons.Rounded.Add,null)
        Spacer(Modifier.width(6.dp))
        Text("添加入口  (" + rows.size + "/8)")
    }
    if (error.isNotBlank()) Text(error,color = MaterialTheme.colorScheme.error,style = MaterialTheme.typography.bodySmall)
    Text("每栏一个地址，也可以一次粘贴多行。支持 TCP 和 UDP，省略协议默认 TCP。IPv6 地址请加方括号。",
        style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (pins.isNotEmpty()) Text("锁定的入口已绑定公钥，需重新导入才能更改。仍需至少一个已验证入口在线。",
        style = MaterialTheme.typography.bodySmall)
}
