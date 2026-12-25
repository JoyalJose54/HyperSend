package com.hypersend.session

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Writes chunks into part files and only moves them to their real names once every byte
 * has arrived. Progress is saved so an interrupted transfer continues where it stopped.
 *
 * Android indexes each create and each rename in shared storage, one at a time, at roughly
 * 20 ms apiece. Small files therefore wait in [scratch], the app's own unindexed storage, and
 * are created in the download folder once, already complete.
 */
class IncomingStore(dest: File, private val layout: Layout, transferId: ByteArray, scratch: File? = null) : AutoCloseable {
    private class Slot { var file: RandomAccessFile? = null; var left = 0L }

    private val dest = dest.canonicalFile
    private val names = layout.files.map { SafeNames.clean(it.path) }
    private val partDir: File
    private val smallDir: File?
    private val slots = Array(layout.files.size) { Slot() }
    private val saveLock = Any()
    @Volatile private var lastSave = System.nanoTime()
    val map: ChunkMap
    var savedFiles: List<File> = emptyList(); private set

    init {
        val root = File(this.dest, ".incoming")
        removeStale(root)
        partDir = File(root, transferId.joinToString("") { "%02X".format(it) })
        if (!partDir.isDirectory && !partDir.mkdirs()) throw TransferException("Could not create the download folder")
        scratch?.let { removeStale(it) }
        smallDir = scratch?.let { File(it, partDir.name) }
        if (smallDir != null && !smallDir.isDirectory && !smallDir.mkdirs()) throw TransferException("Could not create a temporary folder")
        var m = runCatching { File(partDir, "state").takeIf { it.isFile }?.let { ChunkMap(layout.chunkCount, it.readBytes()) } }.getOrNull()
        // A part file that vanished cannot be resumed; a fully finished map means only the final move is left.
        if (m != null && !m.full && layout.files.indices.any { i -> !part(i).exists() && layout.chunksOf(i).any { c -> m!!.has(c) } }) m = null
        map = m ?: ChunkMap(layout.chunkCount)
        var missing = 0L
        for (c in 0 until layout.chunkCount) if (!map.has(c)) {
            missing += layout.chunkLength(c); layout.segments(c).forEach { slots[it.file].left += it.length }
        }
        if (partDir.usableSpace < missing + 100L * 1024 * 1024) throw TransferException("Not enough free space on the phone")
    }

    private fun small(i: Int) = smallDir != null && layout.files[i].size <= SMALL
    private fun part(i: Int) = File(if (small(i)) smallDir!! else partDir, "$i.part")

    fun write(chunk: Int, data: ByteBuffer) {
        for (s in layout.segments(chunk)) {
            val slot = slots[s.file]
            val ch = synchronized(slot) {
                (slot.file ?: RandomAccessFile(part(s.file), "rw").also {
                    if (it.length() != layout.files[s.file].size) it.setLength(layout.files[s.file].size)
                    slot.file = it
                }).channel
            }
            val view = data.duplicate(); view.position(s.chunkOffset); view.limit(s.chunkOffset + s.length)
            var at = s.fileOffset
            while (view.hasRemaining()) at += ch.write(view, at)
        }
    }

    /** Call once per chunk after write. Closes files that need nothing more. */
    fun commit(chunk: Int) {
        for (s in layout.segments(chunk)) {
            val slot = slots[s.file]
            synchronized(slot) { slot.left -= s.length; if (slot.left == 0L) { slot.file?.close(); slot.file = null } }
        }
        if (System.nanoTime() - lastSave > 1_000_000_000L) save()
    }

    private fun save() = synchronized(saveLock) {
        lastSave = System.nanoTime()
        val tmp = File(partDir, "state.tmp"); tmp.writeBytes(map.toBytes())
        val state = File(partDir, "state")
        if (!tmp.renameTo(state)) { state.delete(); tmp.renameTo(state) }
    }

    fun finish() {
        if (!map.full) throw TransferException("Some data is missing")
        closeAll(); save()
        val roots = HashMap<String, File>(); val taken = HashSet<String>(); val moves = ArrayList<Pair<Int, File>>()
        val wanted = names.map { n ->
            val top = n.substringBefore('/', "")
            if (top.isEmpty()) File(dest, n) else File(roots.getOrPut(top.lowercase()) { unique(File(dest, top), taken) }, n.substringAfter('/'))
        }
        val folders = wanted.mapNotNull { it.parentFile }.distinct()
        for (f in folders) {
            if (f != dest && !f.canonicalPath.startsWith(dest.path + File.separator)) throw TransferException("Unsafe file name rejected")
            f.mkdirs()
        }
        for (i in names.indices) {
            if (!part(i).exists()) {
                if (layout.files[i].size > 0) continue // moved before an earlier interruption
                part(i).createNewFile()
            }
            moves += i to unique(wanted[i], taken)
        }
        for ((i, target) in moves) if (small(i)) {
            try { part(i).copyTo(target) } catch (e: java.io.IOException) {
                if (e !is FileAlreadyExistsException) target.delete() // never remove a file another app just made
                throw TransferException("Could not save ${target.name}: ${e.message}", e)
            }
            part(i).delete()
        } else if (!part(i).renameTo(target)) throw TransferException("Could not save ${target.name}")
        val saved = moves.map { it.second }
        savedFiles = saved
        partDir.deleteRecursively(); smallDir?.deleteRecursively()
    }

    /** A free name, also avoiding names already promised to other files in this transfer. */
    private fun unique(f: File, taken: HashSet<String>): File {
        fun free(x: File) = !x.exists() && taken.add(x.path.lowercase())
        if (free(f)) return f
        val ext = f.extension.let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(1) { it + 1 }.map { File(f.parentFile, "${f.nameWithoutExtension} ($it)$ext") }.first { free(it) }
    }

    private fun removeStale(root: File) {
        // Only folders this class made: 32 hex digits, untouched for a week.
        val limit = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        root.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("[0-9A-F]{32}")) && it.lastModified() < limit }?.forEach { it.deleteRecursively() }
    }

    private fun closeAll() = slots.forEach { s -> synchronized(s) { runCatching { s.file?.close() }; s.file = null } }
    override fun close() { closeAll(); if (!map.full && map.count > 0) runCatching { save() } }

    private companion object { const val SMALL = 1L shl 20 }
}
