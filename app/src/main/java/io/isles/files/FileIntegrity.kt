package io.isles.files

import java.io.EOFException
import java.io.File
import java.security.MessageDigest
import java.util.Base64

internal fun MessageDigest.finishHash(): String = Base64.getEncoder().encodeToString(digest())

internal fun SyncFolder.digest(file: File, length: Long, check: () -> Unit = {},
                               alsoUpdate: MessageDigest? = null, davVersion: DavVersion? = null): String {
    require(length >= 0)
    val hash = MessageDigest.getInstance("SHA-256")
    if (volume is DavVolume && alsoUpdate == null) volume.hashPrefix(file, length, hash, check, davVersion ?: DavVersion())
    else if (length > 0) transferReader(file, length).use { input ->
        val block = ByteArray(256 * 1024)
        var pos = 0L
        while (pos < length) {
            check()
            val n = input.readAt(pos, block, 0, minOf(length-pos, block.size.toLong()).toInt())
            if (n <= 0) throw EOFException("校验时文件长度变化")
            hash.update(block, 0, n)
            alsoUpdate?.update(block, 0, n)
            pos += n
        }
    }
    return hash.finishHash()
}
