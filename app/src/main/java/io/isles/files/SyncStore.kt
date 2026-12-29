package io.isles.files

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.text.SimpleDateFormat
import java.util.*
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Login(val protocol: Protocol, val address: String, val user: String, val password: String) {
    fun connect(): NetworkVolume = when (protocol) {
        Protocol.SMB -> SmbVolume(address, user, password)
        Protocol.DAV -> DavVolume(address, user, password)
    }
}

data class SyncPlan(
    val id: String, val name: String, val local: String, val remote: String, val server: String,
    val secret: String, val mode: Direction, val timing: Timing, val minutes: Int,
    val wifi: Boolean, val charging: Boolean, val paused: Boolean = false,
    val propagateDeletes: Boolean = mode == Direction.BOTH,
    val trash: TrashPolicy = TrashPolicy()
) {
    fun json() = JSONObject().put("id", id).put("name", name).put("local", local)
        .put("remote", remote).put("server", server).put("secret", secret).put("mode", mode.name)
        .put("timing", timing.name).put("minutes", minutes).put("wifi", wifi)
        .put("charging", charging).put("paused", paused).put("propagateDeletes", propagateDeletes)
        .put("trashEnabled", trash.enabled).put("deletedDays", trash.deletedDays)
        .put("versionDays", trash.versionDays).put("trashLimit", trash.limit).toString()

    companion object {
        fun parse(text: String) = JSONObject(text).run {
            SyncPlan(getString("id"),getString("name"),getString("local"),getString("remote"),
                getString("server"),getString("secret"),Direction.valueOf(getString("mode")),
                Timing.valueOf(getString("timing")),getInt("minutes"),getBoolean("wifi"),
                getBoolean("charging"),getBoolean("paused"),optBoolean("propagateDeletes",getString("mode") == "BOTH"),
                TrashPolicy(optBoolean("trashEnabled", true),optInt("deletedDays",7),optInt("versionDays",7),
                    optLong("trashLimit",5*GIB)))
        }
    }
}

internal object SyncKeys : LoginVault {
    private const val alias = "isles.task.credentials.v1"
    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }
    override fun seal(login: Login, id: String): String {
        val plain = JSONObject().put("protocol",login.protocol.name).put("address",login.address)
            .put("user",login.user).put("password",login.password).toString().toByteArray()
        return sealBytes(plain,id)
    }

    fun sealBytes(plain: ByteArray, id: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(id.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain), Base64.NO_WRAP)
    }

    fun openBytes(secret: String, id: String): ByteArray {
        val raw = Base64.decode(secret, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12))
        cipher.updateAAD(id.toByteArray())
        return cipher.doFinal(raw, 12, raw.size - 12)
    }

    override fun open(secret: String, id: String): Login {
        return JSONObject(String(openBytes(secret,id), Charsets.UTF_8)).run {
            Login(Protocol.valueOf(getString("protocol")),getString("address"),getString("user"),getString("password"))
        }
    }
}

class SyncStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("sync-v1", Context.MODE_PRIVATE)
    fun plans() = prefs.all.filterKeys { it.startsWith("plan/") }.values.map { SyncPlan.parse(it as String) }.sortedBy { it.name }
    fun find(id: String) = prefs.getString("plan/$id", null)?.let(SyncPlan::parse)
    fun create(name: String, local: File, remote: File, volume: NetworkVolume, login: Login,
               mode: Direction, timing: Timing, minutes: Int, wifi: Boolean, charging: Boolean): SyncPlan {
        val id = UUID.randomUUID().toString()
        require(volume.owns(remote) && !(volume is SmbVolume && volume.serverRoot(remote))) { "请选择共享内的文件夹" }
        require(local.isDirectory && local.canonicalFile == local) { "本机文件夹不可访问" }
        val relative = remote.relativeTo(volume.root).invariantSeparatorsPath
        val title = login.protocol.title + " · " + login.address
        require(plans().none { it.server == title && it.local == local.path && it.remote == relative }) { "这对文件夹已有任务" }
        return SyncPlan(id,name,local.path,relative,title,SyncKeys.seal(login,id),mode,timing,minutes,wifi,charging)
    }
    fun connect(plan: SyncPlan) = SyncKeys.open(plan.secret, plan.id).connect()
    fun book(id: String) = SyncBook(File(context.filesDir, "sync-v1/$id"))
    // Multiple tasks may share a phone directory, or reach the same remote
    // directory via different protocols and aliases. Include paused tasks too.
    fun otherTrashIds(id: String): Set<String> = plans().asSequence().filter { it.id != id }
        .flatMap { TrashIndex(book(it.id)).reservedIds().asSequence() }.toSet()
    fun save(plan: SyncPlan) { check(prefs.edit().putString("plan/${plan.id}", plan.json()).commit()) }
    fun status(id: String) = prefs.getString("state/$id", "尚未运行").orEmpty()
    fun progress(id: String) = prefs.getFloat("progress/$id", -1f)
    fun history(id: String) = prefs.getString("log/$id", "").orEmpty()
    fun update(id: String, message: String, fraction: Float = -1f, log: Boolean = false) {
        if (!prefs.contains("plan/$id")) return
        val edit = prefs.edit().putString("state/$id", message).putFloat("progress/$id", fraction)
        if (log) {
            val time = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date())
            edit.putString("log/$id", ("$time  $message\n\n" + history(id)).take(6000))
        }
        edit.apply()
    }
    fun remove(id: String) {
        check(prefs.edit().remove("plan/$id").remove("state/$id").remove("progress/$id").remove("log/$id").commit())
    }
}
