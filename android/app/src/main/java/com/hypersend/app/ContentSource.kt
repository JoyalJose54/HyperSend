package com.hypersend.app

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import com.hypersend.session.ManifestEntry
import com.hypersend.session.TransferException
import com.hypersend.session.TransferSource
import com.hypersend.session.WireWriter
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

data class PickedFile(val uri: Uri, val name: String, val size: Long, val modified: Long)

fun describe(context: Context, uri: Uri): PickedFile {
    var name: String? = null; var size = -1L; var modified = 0L
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                fun col(n: String) = c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }
                col(OpenableColumns.DISPLAY_NAME)?.let { name = c.getString(it) }; col(OpenableColumns.SIZE)?.let { size = c.getLong(it) }
                (col(DocumentsContract.Document.COLUMN_LAST_MODIFIED) ?: col("date_modified"))?.let { modified = c.getLong(it) }
            }
        }
    }
    return PickedFile(uri, name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file", size, modified)
}

/** Reads picked or shared files. Files that cannot be read at any position (some cloud files) are copied first. */
class ContentSource(private val context: Context, picked: List<PickedFile>) : TransferSource {
    private class Open(val pfd: ParcelFileDescriptor) { val channel = FileInputStream(pfd.fileDescriptor).channel; var users = 0 }
    private val copies = File(context.cacheDir, "outgoing/${System.nanoTime()}")
    private val openers: List<() -> ParcelFileDescriptor>
    private val open = LinkedHashMap<Int, Open>(16, 0.75f, true)
    override val files: List<ManifestEntry>
    override val transferId: ByteArray

    init {
        val list = ArrayList<ManifestEntry>(); val how = ArrayList<() -> ParcelFileDescriptor>(); val id = WireWriter()
        picked.forEachIndexed { i, p ->
            val direct = try { context.contentResolver.openFileDescriptor(p.uri, "r") } catch (_: Exception) { null } ?: throw TransferException("Could not open ${p.name}")
            val size = direct.use { d -> if (d.statSize >= 0 && runCatching { Os.lseek(d.fileDescriptor, 0, OsConstants.SEEK_CUR) }.isSuccess) d.statSize else -1L }
            if (size >= 0) { how += { context.contentResolver.openFileDescriptor(p.uri, "r")!! }; list += ManifestEntry(p.name, size) }
            else {
                copies.mkdirs(); val f = File(copies, "$i")
                context.contentResolver.openInputStream(p.uri)!!.use { a -> f.outputStream().use { a.copyTo(it, 1 shl 20) } }
                how += { ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY) }; list += ManifestEntry(p.name, f.length())
            }
            // Without a modified time an edited file could look unchanged, so it is never resumed.
            id.str(p.uri.toString()).str(p.name).i64(list.last().size).i64(if (p.modified > 0) p.modified else System.nanoTime())
        }
        files = list; openers = how; transferId = MessageDigest.getInstance("SHA-256").digest(id.bytes()).copyOf(16)
    }

    override fun read(file: Int, offset: Long, dest: ByteBuffer) {
        val o = synchronized(open) {
            open.getOrPut(file) { Open(openers[file]()) }.also { it.users++ }.also {
                if (open.size > 64) { val e = open.entries.firstOrNull { x -> x.value.users == 0 }; if (e != null) { open.remove(e.key); e.value.pfd.close() } }
            }
        }
        try {
            var at = offset
            while (dest.hasRemaining()) { val n = o.channel.read(dest, at); if (n <= 0) throw TransferException("${files[file].path} changed while it was being sent"); at += n }
        } finally { synchronized(open) { o.users-- } }
    }

    override fun close() { synchronized(open) { open.values.forEach { runCatching { it.pfd.close() } }; open.clear() }; copies.deleteRecursively() }
}
