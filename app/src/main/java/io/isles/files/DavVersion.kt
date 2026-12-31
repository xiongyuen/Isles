package io.isles.files

import java.io.IOException
import okhttp3.Request
import okhttp3.Response

/** One instance for the whole read, including seeks and reopened ranges. */
internal class DavVersion(expectedSize: Long? = null) {
    private var tag: String? = null
    private var modified: String? = null
    private var size: Long? = expectedSize?.takeIf { it >= 0 }

    @Synchronized fun endOfFile(pos: Long) {
        if (size != null && pos < requireNotNull(size)) throw IOException("WebDAV 文件已缩短，请重新打开")
    }

    @Synchronized fun condition(req: Request.Builder) {
        val etag = tag
        if (etag != null && etag.startsWith('"')) req.header("If-Match", etag)
        else modified?.let { req.header("If-Unmodified-Since", it) }
    }

    @Synchronized fun verify(response: Response, pos: Long, count: Long): Long? {
        fun changed(): Nothing = throw IOException("WebDAV 文件版本变化，请重新打开")
        fun invalid(): Nothing = throw IOException("服务器不支持分段读取或响应范围异常")
        if (response.code == 412) changed()
        val length = response.header("Content-Length")?.toLongOrNull()
        val total: Long?
        val expected: Long?
        if (response.code == 206) {
            val fields = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|[*])", RegexOption.IGNORE_CASE)
                .matchEntire(response.header("Content-Range").orEmpty())?.groupValues ?: invalid()
            val end = fields[2].toLongOrNull() ?: invalid()
            total = if (fields[3] == "*") null else fields[3].toLongOrNull() ?: invalid()
            if (fields[1].toLongOrNull() != pos || end < pos || end-pos >= count || total != null && end >= total) invalid()
            expected = end-pos+1
            if (length != null && length != expected) invalid()
        } else if (pos == 0L && response.code == 200) {
            total = length
            expected = length?.let { minOf(count, it) }
        } else invalid()
        val next = response.header("ETag")
        val time = response.header("Last-Modified")
        if (tag != null && tag != next || modified != null && modified != time ||
            size != null && total != null && size != total) changed()
        tag = next
        modified = time
        if (total != null) size = total
        return expected
    }
}
