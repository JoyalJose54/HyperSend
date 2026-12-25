package com.hypersend.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import com.hypersend.service.TransferForegroundService
import com.hypersend.session.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

sealed interface Stage {
    data object Home : Stage
    data class Waiting(val title: String, val detail: String, val code: String?) : Stage
    data class Incoming(val offer: IncomingOffer) : Stage
    data class Moving(val title: String, val progress: Progress?) : Stage
    data class Finished(val title: String, val detail: String, val mbps: Double) : Stage
    data class Failed(val message: String) : Stage
}

/** Owns the engine for the whole process, so a transfer survives the screen being closed. */
@SuppressLint("StaticFieldLeak") // holds the application context only
object TransferManager : ReceiverEvents {
    private lateinit var ctx: Context
    private val prefs by lazy { ctx.getSharedPreferences("hypersend", Context.MODE_PRIVATE) }
    private val _stage = MutableStateFlow<Stage>(Stage.Home); val stage: StateFlow<Stage> = _stage
    private val _peers = MutableStateFlow<List<Peer>>(emptyList()); val peers: StateFlow<List<Peer>> = _peers
    private val _picked = MutableStateFlow<List<PickedFile>>(emptyList()); val picked: StateFlow<List<PickedFile>> = _picked
    private val _notice = MutableStateFlow<String?>(null); val notice: StateFlow<String?> = _notice
    private var server: ReceiverServer? = null; private var discovery: Discovery? = null; private var multicast: WifiManager.MulticastLock? = null
    private var sender: TransferSender? = null; private var answer: ((Boolean) -> Unit)? = null; private var visible = false; private var generation = 0
    val deviceName: String get() = runCatching { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.takeIf { it.isNotBlank() } ?: Build.MODEL
    private val saveDir get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "HyperSend")
    private val active get() = when (_stage.value) { is Stage.Waiting, is Stage.Incoming, is Stage.Moving -> true; else -> false }

    fun init(context: Context) { ctx = context.applicationContext }

    @Synchronized fun onVisible() {
        visible = true; if (server != null) return
        multicast = (ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("hypersend").apply { setReferenceCounted(false); acquire() }
        val srv = try { ReceiverServer({ saveDir }, this, scratch = File(ctx.filesDir, "incoming")) } catch (_: Exception) { _notice.value = "Cannot receive: port ${Proto.TCP_PORT} is in use by another app"; null }
        server = srv; if (srv != null) _notice.value = null
        val id = prefs.getString("id", null) ?: UUID.randomUUID().toString().replace("-", "").also { prefs.edit().putString("id", it).apply() }
        val d = Discovery(id, deviceName, "phone", srv?.port ?: 0); discovery = d; val mine = ++generation
        thread(isDaemon = true, name = "hs-search") { while (mine == generation) { if (!active) _peers.value = d.scan(1200); Thread.sleep(1500) } }
    }

    /** Stops listening when the app is not on screen, unless something is running. */
    @Synchronized fun onHidden() { visible = false; if (!active) shutDown() }
    private fun shutDown() { generation++; server?.close(); server = null; discovery?.close(); discovery = null; multicast?.release(); multicast = null; _peers.value = emptyList() }
    @Synchronized private fun ended(s: Stage) { _stage.value = s; sender = null; answer = null; TransferForegroundService.stop(ctx); if (!visible) shutDown() }

    fun pick(uris: List<android.net.Uri>) { thread { val add = uris.map { describe(ctx, it) }; synchronized(this) { _picked.value = (_picked.value + add).distinctBy { it.uri } } } }
    fun clearPicked() { _picked.value = emptyList() }

    fun send(peer: Peer) = start("Waiting for ${peer.name}", peer) { tx ->
        val files = _picked.value
        ContentSource(ctx, files).use { src ->
            _stage.value = Stage.Waiting("Waiting for ${peer.name}", "${count(files.size)}, ${size(src.files.sumOf { it.size })}. Accept it on the other device.", null)
            val r = tx.send(src, prefs.getInt("streams", Proto.DEFAULT_STREAMS))
            _picked.value = emptyList(); Stage.Finished("Sent to ${peer.name}", "${count(files.size)}, ${size(r.bytes)} in ${secs(r.seconds)}", r.mbps)
        }
    }

    fun speedTest(peer: Peer) = start("Speed test with ${peer.name}", peer) { tx ->
        val r = tx.speedTest(listOf(2, 4, 6, 8, 12)); val best = TransferSender.best(r); prefs.edit().putInt("streams", best).apply()
        Stage.Finished("Speed test finished", r.joinToString("\n") { "${it.streams} streams: ${"%.0f".format(it.mbps)} MB/s" } + "\nHyperSend will use $best streams when sending from this phone.", r.maxOf { it.mbps })
    }

    private fun start(title: String, peer: Peer, job: (TransferSender) -> Stage) {
        val tx = synchronized(this) {
            if (active) return
            _stage.value = Stage.Waiting(title, "Accept it on the other device.", null)
            TransferSender(peer.host, deviceName, peer.port).also { sender = it }
        }
        tx.onCode = { c -> (_stage.value as? Stage.Waiting)?.let { _stage.value = it.copy(code = c) } }
        tx.onProgress = { _stage.value = Stage.Moving(if (title.startsWith("Speed")) title else "Sending to ${peer.name}", it) }
        TransferForegroundService.start(ctx)
        thread(name = "hs-send-main") { ended(try { job(tx) } catch (_: TransferCancelled) { Stage.Home } catch (e: Exception) { Stage.Failed(e.message ?: "Something went wrong") }) }
    }

    fun respond(ok: Boolean) { val a = answer ?: return; answer = null; if (ok) _stage.value = Stage.Moving("Starting", null) else _stage.value = Stage.Home; thread { a(ok) } }
    fun cancel() { sender?.cancel() ?: server?.let { thread { it.cancelCurrent() } } }
    fun home() { if (!active) _stage.value = Stage.Home }

    override fun onOffer(offer: IncomingOffer, answer: (Boolean) -> Unit) {
        val free = synchronized(this) { if (active) false else { this.answer = answer; _stage.value = Stage.Incoming(offer); true } }
        if (!free) answer(false)
    }
    override fun onAccepted(offer: IncomingOffer) { TransferForegroundService.start(ctx) }
    @Synchronized override fun onProgress(p: Progress) {
        // A late report must not replace the finished screen.
        if (_stage.value is Stage.Moving) _stage.value = Stage.Moving("Receiving", p)
    }
    override fun onFinished(offer: IncomingOffer, result: TransferResult) {
        if (result.savedFiles.isNotEmpty()) MediaScannerConnection.scanFile(ctx, result.savedFiles.map { it.path }.toTypedArray(), null, null)
        ended(if (offer.isSpeedTest) Stage.Finished("Speed test finished", "Details are on the other device.", result.mbps)
        else Stage.Finished("Received from ${offer.deviceName}", "${count(result.savedFiles.size)}, ${size(result.bytes)} in ${secs(result.seconds)}\nSaved in Downloads/HyperSend", result.mbps))
    }
    override fun onFailed(message: String) { if (sender == null) ended(Stage.Failed(message)) }

    fun count(n: Int) = if (n == 1) "1 file" else "$n files"
    private fun secs(s: Double) = "%.1f s".format(s)
    fun size(b: Long) = when { b < 1000 -> "$b B"; b < 1_000_000 -> "${b / 1000} KB"; b < 1_000_000_000 -> "%.1f MB".format(b / 1e6); else -> "%.2f GB".format(b / 1e9) }
}
