package moe.matsuri.nb4a.utils

import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.ktx.app
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// Shared by both processes: every line is an O_APPEND write on one inode. At the size cap the newest half is kept in
// place under a file lock (both processes may hit the cap; the loser re-checks the size), so a process that opened
// the file earlier keeps appending to it. A new :bg process keeps the previous session in core.log.prev.
object CoreLog {

    private const val FILE_NAME = "core.log"
    private const val PREVIOUS_FILE_NAME = "core.log.prev"
    const val DEFAULT_SIZE_KB = 8192
    private const val MIN_SIZE_KB = 50
    private const val MAX_SIZE_KB = 16384
    private const val HISTORY_SIZE_BYTES = 16 * 1024 * 1024
    // Startup runs in the foreground service process. Never make it scan multi-megabyte
    // logs through the secret redactor before Android considers that process started.
    private const val MAX_ARCHIVED_SESSION_BYTES = 128 * 1024L

    private val lock = Any()
    // Core logs include DNS lookups and connection destinations; keep credentials and browsing
    // destinations out of the private log file itself, not only out of exported copies.
    private val secretRedactor = LogRedactor(true)
    private var stream: FileOutputStream? = null
    // Local time like the desktop's log.
    private val timestamp = SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US)

    val file: File get() = File(app.filesDir, FILE_NAME)
    val previousFile: File get() = File(app.filesDir, PREVIOUS_FILE_NAME)

    /** logBufSize KB (the long-press setting), [DEFAULT_SIZE_KB] while unset. */
    private fun readMaxSizeBytes(): Long {
        val kb = runCatching { DataStore.logBufSize }.getOrDefault(0)
        return (if (kb <= 0) DEFAULT_SIZE_KB else kb.coerceIn(MIN_SIZE_KB, MAX_SIZE_KB)) * 1024L
    }

    // "panic" keeps the file empty, the way the old "none" level did.
    private data class Policy(val enabled: Boolean, val maxBytes: Long, val checkedAt: Long)
    @Volatile private var cachedPolicy = Policy(true, DEFAULT_SIZE_KB * 1024L, 0)
    private fun policy(): Policy {
        val now = System.nanoTime()
        val current = cachedPolicy
        if (current.checkedAt != 0L && now - current.checkedAt < 1_000_000_000L) return current
        return Policy(runCatching { DataStore.logLevel != "panic" }.getOrDefault(true), readMaxSizeBytes(), now)
            .also { cachedPolicy = it }
    }

    private fun stream(): FileOutputStream {
        stream?.let { return it }
        return FileOutputStream(file, true).also { stream = it }
    }

    // The core colours its lines for terminals; the Log screen and exports are plain text.
    private val ansiColor = Regex("\u001B\\[[0-9;]*m")

    fun write(line: String) {
        val policy = policy()
        if (!policy.enabled) return
        val stamp = synchronized(timestamp) { timestamp.format(Date()) }
        val clean = if (line.indexOf('\u001B') >= 0) ansiColor.replace(line, "") else line
        // Sanitize before persistence so raw core config dumps and native diagnostics are safe
        // in both app variants, including logs viewed before export.
        val text = clean.split('\n').joinToString("\n", transform = secretRedactor::redact)
        val bytes = "$stamp $text\n".toByteArray()
        synchronized(lock) {
            runCatching {
                val out = stream()
                val max = policy.maxBytes
                if (out.channel.size() + bytes.size > max) rotate(out.channel, max, bytes.size)
                out.write(bytes)
            }.onFailure { stream = null }
        }
    }

    private fun rotate(channel: FileChannel, max: Long, incoming: Int) {
        val fileLock = channel.lock()
        try {
            val size = channel.size()
            if (size + incoming <= max) return
            val keep = minOf(size, max / 2).toInt()
            val tail = ByteArray(keep)
            RandomAccessFile(file, "r").use {
                it.seek(size - keep)
                it.readFully(tail)
            }
            val start = if (keep.toLong() == size) 0 else tail.indexOf('\n'.code.toByte()) + 1
            channel.truncate(0)
            channel.write(ByteBuffer.wrap(tail, start, keep - start))
        } finally {
            fileLock.release()
        }
    }

    /** A new :bg process archives this session; keep a bounded history across repeated crashes/restarts. */
    fun newSession() {
        synchronized(lock) {
            runCatching {
                val channel = stream().channel
                val fileLock = channel.lock()
                try {
                    if (channel.size() > 0) {
                        // Migrate logs written by older app versions, which persisted raw configs.
                        val oldHistory = if (previousFile.isFile) readSanitizedTail(previousFile) else ByteArray(0)
                        val session = readSanitizedTail(file)
                        val marker = "\n[Info] ----- Previous service session -----\n".toByteArray()
                        val combined = ByteArray(oldHistory.size + marker.size + session.size)
                        oldHistory.copyInto(combined)
                        marker.copyInto(combined, oldHistory.size)
                        session.copyInto(combined, oldHistory.size + marker.size)
                        previousFile.writeBytes(trimHistory(combined, HISTORY_SIZE_BYTES))
                        channel.truncate(0)
                    } else if (previousFile.isFile) {
                        // A previous log may outlive a process restart even when this session has no entries.
                        previousFile.writeBytes(readSanitizedTail(previousFile))
                    }
                } finally {
                    fileLock.release()
                }
            }.onFailure { stream = null }
        }
    }

    private fun trimHistory(bytes: ByteArray, maxBytes: Int): ByteArray {
        if (bytes.size <= maxBytes) return bytes
        val offset = bytes.size - maxBytes
        var start = offset
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        if (start < bytes.size) start++
        return bytes.copyOfRange(start, bytes.size)
    }

    /** Read only recent complete lines; old history is expendable, service startup is not. */
    private fun readSanitizedTail(target: File): ByteArray {
        val length = target.length()
        if (length <= 0L) return ByteArray(0)
        val count = minOf(length, MAX_ARCHIVED_SESSION_BYTES).toInt()
        val tail = ByteArray(count)
        RandomAccessFile(target, "r").use { input ->
            input.seek(length - count)
            input.readFully(tail)
        }
        val start = if (length > count) tail.indexOf('\n'.code.toByte()) + 1 else 0
        return sanitize(if (start in 1 until tail.size) tail.copyOfRange(start, tail.size) else tail)
    }

    /** Clears both the current and the previous session. */
    fun clear() {
        synchronized(lock) {
            runCatching { stream().channel.truncate(0) }.onFailure { stream = null }
            runCatching { previousFile.delete() }
        }
    }

    fun read(maxBytes: Long): ByteArray = read(file, maxBytes)

    fun readPrevious(): ByteArray = read(previousFile, 0)

    private fun read(target: File, maxBytes: Long): ByteArray {
        return try {
            val length = target.length()
            FileInputStream(target).use { input ->
                if (maxBytes !in 1 until length) return sanitize(input.readBytes())
                input.skip(length - maxBytes)
                val tail = input.readBytes()
                // The cut lands mid-line: start at the next full line.
                val start = tail.indexOf('\n'.code.toByte()) + 1
                sanitize(tail.copyOfRange(start, tail.size))
            }
        } catch (e: Exception) {
            sanitize(e.stackTraceToString().toByteArray())
        }
    }

    private fun sanitize(bytes: ByteArray): ByteArray = String(bytes).split('\n')
        .joinToString("\n", transform = secretRedactor::redact).toByteArray()
}
