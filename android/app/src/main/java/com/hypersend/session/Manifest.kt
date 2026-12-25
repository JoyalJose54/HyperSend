package com.hypersend.session

import java.nio.ByteBuffer

data class ManifestEntry(val path: String, val size: Long)
class Segment(val file: Int, val fileOffset: Long, val chunkOffset: Int, val length: Int)

/**
 * Treats all files as one continuous byte range cut into equal chunks, so thousands
 * of small files share chunks and cost no extra round trips.
 */
class Layout(val files: List<ManifestEntry>, val chunkSize: Int) {
    private val start = LongArray(files.size)
    val totalBytes: Long
    val chunkCount: Int

    init {
        if (chunkSize !in 64 * 1024..8 * 1024 * 1024) throw TransferException("Unsupported chunk size")
        var t = 0L
        files.forEachIndexed { i, f ->
            if (f.size < 0 || t > Long.MAX_VALUE / 2 - f.size) throw TransferException("Invalid file size")
            start[i] = t; t += f.size
        }
        totalBytes = t
        val n = (t + chunkSize - 1) / chunkSize
        if (n > Int.MAX_VALUE) throw TransferException("Transfer is too large")
        chunkCount = n.toInt()
    }

    fun chunkLength(i: Int): Int = minOf(chunkSize.toLong(), totalBytes - i.toLong() * chunkSize).toInt()
    fun chunksOf(file: Int): IntRange =
        if (files[file].size == 0L) IntRange.EMPTY else (start[file] / chunkSize).toInt()..((start[file] + files[file].size - 1) / chunkSize).toInt()

    fun segments(chunk: Int): List<Segment> {
        val begin = chunk.toLong() * chunkSize; val end = begin + chunkLength(chunk); var pos = begin
        var f = start.binarySearch(pos)
        if (f < 0) f = -f - 2 else while (f > 0 && start[f - 1] == pos) f--
        val out = ArrayList<Segment>()
        while (pos < end) {
            val inFile = pos - start[f]; val n = minOf(end - pos, files[f].size - inFile).toInt()
            if (n > 0) { out += Segment(f, inFile, (pos - begin).toInt(), n); pos += n }
            f++
        }
        return out
    }
}

/** Thread-safe set of finished chunks. */
class ChunkMap(val total: Int, saved: ByteArray? = null) {
    private val bits = ByteArray((total + 7) / 8)
    var count = 0; private set
    init {
        if (saved != null) {
            if (saved.size != bits.size) throw TransferException("Resume data does not match")
            for (i in 0 until total) if (saved[i shr 3].toInt() and (1 shl (i and 7)) != 0) set(i)
        }
    }
    @Synchronized fun set(i: Int): Boolean {
        val m = 1 shl (i and 7); val b = bits[i shr 3].toInt()
        if (b and m != 0) return false
        bits[i shr 3] = (b or m).toByte(); count++; return true
    }
    @Synchronized fun has(i: Int) = bits[i shr 3].toInt() and (1 shl (i and 7)) != 0
    val full: Boolean @Synchronized get() = count == total
    @Synchronized fun toBytes(): ByteArray = bits.clone()
}

interface TransferSource : AutoCloseable {
    val files: List<ManifestEntry>
    val transferId: ByteArray
    /** Fills dest from its position to its limit. Must be safe to call from several threads. */
    fun read(file: Int, offset: Long, dest: ByteBuffer)
}

/** Turns names from another device into names that are valid everywhere, without leaving the folder. */
object SafeNames {
    private val reserved = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }
    fun clean(path: String): String {
        val parts = path.replace('\\', '/').split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 64) throw TransferException("Unsafe file name rejected")
        return parts.mapIndexed { i, raw ->
            if (raw == "." || raw == "..") throw TransferException("Unsafe file name rejected")
            var s = raw.map { if (it.code < 32 || it in "<>:\"|?*") '_' else it }.joinToString("").trimEnd('.', ' ').trimStart(' ')
            if (s.isEmpty()) s = "_"
            if (s.substringBefore('.').trimEnd().uppercase(java.util.Locale.US) in reserved) s = "_$s"
            if (i == 0 && s.equals(".incoming", true)) s = "_incoming"
            s
        }.joinToString("/")
    }
}
