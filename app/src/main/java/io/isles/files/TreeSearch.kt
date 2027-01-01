package io.isles.files

import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.CancellationException

data class SearchStatus(val folders: Int, val skipped: Int, val hits: Int)

// Only list directories. Searching a network share never reads individual file bodies.
suspend fun searchTree(
    start: File, query: String, hidden: Boolean,
    list: (File) -> List<Entry>,
    check: () -> Unit,
    progress: suspend (SearchStatus, List<Entry>) -> Unit
): List<Entry> {
    require(query.isNotBlank())
    val queue = ArrayDeque<Pair<File, Int>>()
    queue.add(start to 0)
    val hits = ArrayList<Entry>()
    var skipped = 0
    var scanned = 0
    var last = System.nanoTime()
    while (queue.isNotEmpty()) {
        check()
        val (dir, depth) = queue.removeFirst()
        val entries = try {
            list(dir)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (dir == start || (e !is IOException && e !is SecurityException && e !is IllegalArgumentException)) throw e
            skipped++
            emptyList()
        }
        scanned++
        entries.forEach { item ->
            check()
            if (!hidden && item.name.startsWith('.')) return@forEach
            if (item.file.parentFile != dir || item.name in listOf(".", "..")) return@forEach
            if (item.name.contains(query, ignoreCase = true)) hits.add(item)
            if (item.folder && !item.reparse) {
                if (depth < 128) queue.add(item.file to depth + 1) else skipped++
            }
        }
        val now = System.nanoTime()
        if (now - last >= 300_000_000L || queue.isEmpty() || scanned == 1) {
            progress(SearchStatus(scanned, skipped, hits.size), hits)
            last = now
        }
    }
    return hits
}

// If a search matched both a folder and a descendant, process that tree only once.
fun topLevelSelection(files: Set<File>): List<File> = files.filter { file ->
    generateSequence(file.parentFile) { it.parentFile }.none { it in files }
}
