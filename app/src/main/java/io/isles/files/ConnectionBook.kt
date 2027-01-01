package io.isles.files

import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

internal interface LoginVault {
    fun seal(login: Login, id: String): String
    fun open(secret: String, id: String): Login
}

// Used only in memory. Account, path, port and protocol must not be conflated.
internal data class ConnectionKey(val kind: Protocol, val endpoint: String, val user: String)

internal fun Login.identity(): ConnectionKey {
    if (protocol == Protocol.DAV) {
        val url = (davAddress(address).trimEnd('/') + "/").toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        return ConnectionKey(protocol, url.toString(), user)
    }
    val raw = address.trim().replace('\\', '/').removePrefixIgnoreCase("smb://").trimStart('/')
    val uri = URI("smb://" + raw.replace(" ", "%20"))
    require(uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null)
    val port = if (uri.port < 0) 445 else uri.port
    val path = uri.path.orEmpty().trim('/').split('/').mapIndexed { i, s -> if (i == 0) s.lowercase() else s }
    return ConnectionKey(protocol, "${uri.host.lowercase()}:$port/" + path.joinToString("/"), user.lowercase())
}

private fun String.removePrefixIgnoreCase(prefix: String) =
    if (startsWith(prefix, true)) substring(prefix.length) else this

internal data class ConnectionProfile(val login: Login, val id: String? = null, val tasks: Set<String> = emptySet()) {
    val identity = login.identity()
    val retained get() = id != null || tasks.isNotEmpty()
}

internal data class ConnectionList(val profiles: List<ConnectionProfile>, val failures: Int, val hiddenTasks: Boolean)

// Store only sealed logins and opaque IDs. A task shortcut references the task's
// own credentials without making a second persistent copy of its password.
internal class ConnectionBook(directory: File, private val vault: LoginVault = SyncKeys) {
    private val file = File(directory, "connections-v1.properties")
    private companion object {
        val lock = Any()
        const val SAVED = "browser/"
        const val HIDDEN = "hidden/"
    }

    private fun records(): Properties = Properties().apply {
        if (!Files.notExists(file.toPath())) file.inputStream().use { load(it) }
    }

    private fun change(action: Properties.() -> Unit) = synchronized(lock) {
        val next = records().apply(action)
        val temp = File(file.parentFile, file.name + ".new")
        FileOutputStream(temp).use { next.store(it, null); it.fd.sync() }
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun load(tasks: List<SyncPlan>): ConnectionList {
        val state = synchronized(lock) { records() }
        val found = linkedMapOf<ConnectionKey, ConnectionProfile>()
        var failures = 0
        for (id in state.stringPropertyNames().filter { it.startsWith(SAVED) }.sorted()) {
            try {
                val profile = ConnectionProfile(vault.open(state.getProperty(id), id), id)
                found[profile.identity] = profile
            } catch (_: Exception) { failures++ }
        }
        for (task in tasks.sortedBy { it.paused }) {
            if (state.containsKey(HIDDEN + task.id)) continue
            try {
                val profile = ConnectionProfile(vault.open(task.secret, task.id))
                val current = found[profile.identity] ?: profile
                found[profile.identity] = current.copy(tasks = current.tasks + task.id)
            } catch (_: Exception) { failures++ }
        }
        return ConnectionList(found.values.toList(), failures, tasks.any { state.containsKey(HIDDEN + it.id) })
    }

    fun save(profile: ConnectionProfile): ConnectionProfile {
        val id = profile.id ?: SAVED + UUID.randomUUID()
        require(id.startsWith(SAVED))
        val ciphertext = vault.seal(profile.login, id)
        change { setProperty(id, ciphertext) }
        return profile.copy(id = id)
    }

    fun forget(profile: ConnectionProfile) {
        change {
            profile.id?.let { remove(it) }
            for (task in profile.tasks) setProperty(HIDDEN + task, "1")
        }
    }

    fun showTaskShortcuts() {
        change { stringPropertyNames().filter { it.startsWith(HIDDEN) }.forEach { remove(it) } }
    }
}
