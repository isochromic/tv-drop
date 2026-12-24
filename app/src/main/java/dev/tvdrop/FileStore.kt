package dev.tvdrop

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** One upload in progress. */
class Transfer(val name: String, val total: Long) {
    @Volatile var received = 0L
    val percent: Int get() = if (total == 0L) 100 else (received * 100 / total).toInt()
}

/** The folder that received files land in. Files appear under their final name only once complete. */
class FileStore(val dir: File, private val onChanged: (File) -> Unit = {}) {

    val transfers = CopyOnWriteArrayList<Transfer>()
    private val changes = AtomicInteger()

    /** Goes up whenever a file is added or removed. */
    val version: Int get() = changes.get()

    val freeBytes: Long get() = (if (dir.exists()) dir else dir.parentFile ?: dir).usableSpace

    fun prepare() {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("Can't create ${dir.path}")
        // Leftovers from a run that was killed in the middle of an upload.
        dir.listFiles()?.filter { it.name.endsWith(PARTIAL) }?.forEach { it.delete() }
    }

    fun list(): List<File> = dir.listFiles().orEmpty()
        .filter { it.isFile && !it.name.endsWith(PARTIAL) }
        .sortedByDescending { it.lastModified() }

    /** Looks a name up in the listing, so a crafted name can never leave the folder. */
    fun find(name: String): File? = list().find { it.name == name }

    fun delete(name: String): Boolean {
        val file = find(name) ?: return false
        return file.delete().also { if (it) changed(file) }
    }

    /** Reads exactly [length] bytes from [input] into a new file and returns it. */
    fun receive(requestedName: String, length: Long, input: InputStream): File {
        val name = cleanName(requestedName)
        val transfer = Transfer(name, length)
        val partial = File.createTempFile("upload-", PARTIAL, dir)
        transfers += transfer
        try {
            partial.outputStream().use { out ->
                val buffer = ByteArray(128 * 1024)
                while (transfer.received < length) {
                    val want = minOf(buffer.size.toLong(), length - transfer.received).toInt()
                    val n = input.read(buffer, 0, want)
                    if (n < 0) throw IOException("Connection closed before the file finished")
                    out.write(buffer, 0, n)
                    transfer.received += n
                }
            }
            return synchronized(this) {
                val target = freeName(name)
                if (!partial.renameTo(target)) throw IOException("Can't save ${target.name}")
                target
            }.also(::changed)
        } finally {
            partial.delete()
            transfers -= transfer
        }
    }

    private fun changed(file: File) {
        changes.incrementAndGet()
        onChanged(file)
    }

    private fun freeName(name: String): File {
        val (base, ext) = splitExtension(name)
        return generateSequence(1) { it + 1 }
            .map { File(dir, if (it == 1) name else "$base ($it)$ext") }
            .first { !it.exists() }
    }

    companion object {
        private const val PARTIAL = ".tvdrop-part"

        /** Makes a name from the phone safe for any Android file system. */
        fun cleanName(raw: String): String {
            val name = raw.substringAfterLast('/').substringAfterLast('\\')
                .map { if (it < ' ' || it == '\u007f' || it in ":*?\"<>|") '_' else it }
                .joinToString("")
                .trim(' ', '.')
                .removeSuffix(PARTIAL)
                .ifEmpty { "file" }
            val (base, ext) = splitExtension(name)
            // File names are limited to 255 bytes; leave room for " (2)".
            var short = base
            while ((short + ext).toByteArray().size > 200) {
                short = short.dropLast(if (short.last().isLowSurrogate()) 2 else 1)
            }
            return short + ext
        }

        private fun splitExtension(name: String): Pair<String, String> {
            val dot = name.lastIndexOf('.')
            return if (dot > 0 && name.length - dot <= 10) name.take(dot) to name.drop(dot) else name to ""
        }
    }
}
