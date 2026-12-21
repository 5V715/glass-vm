package dev.silas.glassvm.vm

import java.util.concurrent.TimeUnit

/**
 * The VM monitor (crosvm) and its manager (virtmgr) explain failures only in Android's system log.
 * They run under this app's user ID, and an app may read the entries of its own user ID.
 */
object SystemLog {
    private val TAGS = Regex("crosvm|virtmgr|virtualization|rutabaga|virgl|gfxstream|^libc$|^DEBUG$", RegexOption.IGNORE_CASE)
    private val LINE = Regex("""^([VDIWEF])/(.+?)\s*(?:\(\s*\d+\))?: (.*)$""")
    private val NOISE = Regex("""^    [ x]|^esr|_enabled_keys|tagged_addr_ctrl|^\*\*\*|unknown partition|VIRGL_FORMAT_|Graphics API Extensions|vk_common_operations|^    at |^dontcache|renderer\.cpp\(\d+\)\]     |SharedLibrary::open|^Cmdline|^$""")
    private const val LIMIT = 70

    /** Messages of the VM's processes since [sinceMillis]. Never throws. */
    fun read(sinceMillis: Long): List<String> = try {
        val since = "%d.%03d".format(sinceMillis / 1000, sinceMillis % 1000)
        val process = ProcessBuilder("logcat", "-d", "-b", "main,system,crash", "-v", "brief", "-T", since)
            .redirectErrorStream(true).start()
        val lines = process.inputStream.bufferedReader().readLines()
        process.waitFor(5, TimeUnit.SECONDS)
        select(lines).ifEmpty { listOf("no entries from the VM monitor (${lines.size} lines read)") }
    } catch (e: Exception) {
        listOf("not readable: ${e.message}")
    }

    fun select(lines: List<String>): List<String> = lines.mapNotNull { line ->
        val (level, tag, message) = LINE.find(line)?.destructured ?: return@mapNotNull null
        "$level $tag: ${message.take(4000)}".takeIf { TAGS.containsMatchIn(tag) && !NOISE.containsMatchIn(message) }
    }.takeLast(LIMIT)
}
