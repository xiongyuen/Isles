package io.isles.files

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.io.DataInputStream
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

class IslesApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        MeshMobile.init(this)
        MeshStore.init(this)
    }
}

internal object MeshStore {
    private const val ID = "isles/easytier/profile/1"
    private lateinit var prefs: SharedPreferences
    private lateinit var executable: File
    private val profiles = MutableStateFlow<MeshConfig?>(null)
    val changes = profiles.asStateFlow()
    val saved get() = profiles.value
    @Volatile var unreadable = false
        private set
    var repairedAddress = false
        private set

    fun readProfile(raw: ByteArray) = parseMeshProfile(executable,raw)

    fun init(context: Context) {
        prefs = context.getSharedPreferences("mesh-v1",Context.MODE_PRIVATE)
        executable = File(context.applicationInfo.nativeLibraryDir,"libisles_et.so")
        try {
            val blob = prefs.getString("network",null) ?: return
            val config = JSONObject(String(SyncKeys.openBytes(blob,ID),Charsets.UTF_8)).run {
                val policy = if (!has("policy")) MeshPolicy() else {
                    val input = Base64.decode(getString("policy"),Base64.NO_WRAP)
                    DataInputStream(input.inputStream()).use { MeshPolicy.read(it) }
                }
                val oldAddress = getString("local").trim()
                repairedAddress = !phoneHostValid(oldAddress)
                MeshConfig(getString("name"),getString("key"),getString("peers"),
                    if (repairedAddress) "" else oldAddress,getString("devices"),getBoolean("enabled"),policy,
                    optString("vpnAddress","").ifBlank { null },optBoolean("highPerformance",false),
                    NativeTuning(optBoolean("kcp",false),optBoolean("smoltcp",false),
                        optInt("mtu",NativeTuning.DEFAULT_MTU)))
            }
            MeshNetwork.install(config,executable)
            profiles.value = config
        } catch (_: Exception) {
            unreadable = true
            MeshNetwork.install(null,null,true)
        }
    }

    // Do not change routing during reconciliation, deletion, or a recycle bin operation.
    suspend fun save(config: MeshConfig?) {
        if (!SyncWorker.serial.tryLock()) throw MeshFailure("同步或回收站正在操作文件，请完成后再修改组网")
        try {
            val blob = config?.run {
                val data = JSONObject().put("name",name).put("key",secret).put("peers",peers)
                    .put("policy",Base64.encodeToString(policy.bytes(),Base64.NO_WRAP))
                    .put("local",local).put("devices",devices).put("enabled",enabled)
                    .put("vpnAddress",vpnAddress.orEmpty())
                    .put("highPerformance",highPerformance)
                    .put("kcp",tuning.kcp).put("smoltcp",tuning.smoltcp).put("mtu",tuning.mtu)
                SyncKeys.sealBytes(data.toString().toByteArray(),ID)
            }
            val edit = prefs.edit()
            if (config == null) edit.remove("network") else edit.putString("network",requireNotNull(blob))
            if (!edit.commit() || prefs.getString("network",null) != blob)
                throw MeshFailure(if (config == null) "清除配置失败，请重试" else "组网配置未能保存")
            MeshNetwork.install(config,executable)
            unreadable = false
            repairedAddress = false
            profiles.value = config
            NativeMesh.changed(config)
        } finally { SyncWorker.serial.unlock() }
    }
}
