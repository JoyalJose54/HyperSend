package com.hypersend.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size as PixelSize
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hypersend.session.Peer
import com.hypersend.session.Progress
import com.hypersend.ui.theme.HyperSendTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Blue = Color(0xFF387AFF)
private val Bright = Color(0xFFF2F3F4)
private val Soft = Color(0xFFC3C8CC)
private val Pill = Color(0xF03A3B3E)
private val PillOn = Color(0xFF515356)
private val Glow = Color(0xFF3B444C)
private val Slate = Color(0xFF3C474A)

@Composable
fun HyperSendMain() = HyperSendTheme {
    val stage by TransferManager.stage.collectAsState(); val picked by TransferManager.picked.collectAsState()
    var sending by rememberSaveable { mutableStateOf(false) }
    // Files shared from Gallery or another app open straight on the Send side.
    LaunchedEffect(picked.isNotEmpty()) { if (picked.isNotEmpty()) sending = true }
    val home = stage == Stage.Home
    val fill by animateFloatAsState(if (home && sending) 1f else 0f, tween(500), label = "fill")
    Box(Modifier.fillMaxSize().drawBehind {
        // Receive glows from the middle; Send fills the whole screen.
        drawRect(Color(0xFF070808))
        drawRect(Brush.radialGradient(0f to Glow, 0.55f to Color(0xFF30383D), 1f to Color(0x00101213), center = Offset(size.width / 2, size.height * 0.5f), radius = size.height * 0.52f))
        if (fill > 0f) drawRect(Brush.verticalGradient(listOf(Color(0xFF343B42), Slate, Color(0xFF343D40))), alpha = fill)
    }.systemBarsPadding()) {
        when (val s = stage) {
            Stage.Home -> Home(sending) { sending = it }
            is Stage.Waiting -> Panel(s.title, s.detail, "Cancel", TransferManager::cancel) { if (s.code != null) Code(s.code) else CircularProgressIndicator(color = Blue) }
            is Stage.Incoming -> Panel(
                "${s.offer.deviceName} wants to ${if (s.offer.isSpeedTest) "run a speed test" else "share with you"}",
                if (s.offer.isSpeedTest) "Nothing is saved during a speed test." else "${if (s.offer.files.size == 1) s.offer.files[0].path else TransferManager.count(s.offer.files.size)}, ${TransferManager.size(s.offer.totalBytes)}",
                "Decline", { TransferManager.respond(false) }, "Accept", { TransferManager.respond(true) }
            ) { Code(s.offer.code) }
            is Stage.Moving -> Panel(s.title, "", "Cancel", TransferManager::cancel) { Speed(s.progress) }
            is Stage.Finished -> Panel(s.title, s.detail, "Done", TransferManager::home) { Ring(1f) { SpeedText(s.mbps, "Average speed") } }
            is Stage.Failed -> Panel("Transfer stopped", s.message, "Close", TransferManager::home) {}
        }
    }
    if (stage is Stage.Finished || stage is Stage.Failed) BackHandler { TransferManager.home() }
    else if (home && sending) BackHandler { if (picked.isNotEmpty()) TransferManager.clearPicked() else sending = false }
}

@Composable
private fun Home(sending: Boolean, choose: (Boolean) -> Unit) {
    val peers by TransferManager.peers.collectAsState(); val picked by TransferManager.picked.collectAsState(); val notice by TransferManager.notice.collectAsState()
    Column(Modifier.fillMaxSize().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar(peers)
        Crossfade(sending, Modifier.weight(1f).fillMaxWidth(), label = "side") { if (it) SendSide(peers, picked) else ReceiveSide(notice) }
        Row(Modifier.shadow(8.dp, CircleShape).background(Pill, CircleShape).padding(4.dp)) {
            Side("Receive", false, !sending) { choose(false) }
            Side("Send", true, sending) { choose(true) }
        }
    }
}

@Composable
private fun TopBar(peers: List<Peer>) = Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
    val context = LocalContext.current; var open by remember { mutableStateOf(false) }
    Row(Modifier.align(Alignment.Center).widthIn(max = 260.dp).background(Pill, CircleShape).padding(start = 10.dp, end = 14.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(32.dp).background(Brush.linearGradient(listOf(Blue, Color(0xFF7A4DFF))), CircleShape), Alignment.Center) {
            Text(TransferManager.deviceName.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        }
        Text(TransferManager.deviceName, Modifier.padding(start = 10.dp), color = Bright, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Box(Modifier.align(Alignment.CenterEnd)) {
        Box(Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { open = true }.semantics { contentDescription = "More options" }, Alignment.Center) {
            Canvas(Modifier.size(20.dp)) { for (i in -1..1) drawCircle(Bright, 2.dp.toPx(), center.copy(y = center.y + i * 7.dp.toPx())) }
        }
        DropdownMenu(open, { open = false }, Modifier.background(Color(0xFF3A3B3E))) {
            if (peers.isEmpty()) DropdownMenuItem({ Text("Speed test (no device found)") }, {}, enabled = false)
            else peers.forEach { p -> DropdownMenuItem({ Text("Speed test with ${p.name}") }, { open = false; TransferManager.speedTest(p) }) }
            DropdownMenuItem({ Text("Hotspot settings") }, { open = false; hotspotSettings(context) })
        }
    }
}

@Composable
private fun Side(label: String, up: Boolean, on: Boolean, click: () -> Unit) {
    val back by animateColorAsState(if (on) PillOn else Color.Transparent, label = "tab"); val tint = if (on) Bright else Soft
    Column(Modifier.width(104.dp).clip(CircleShape).background(back).selectable(on, role = Role.Tab, onClick = click).padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.size(20.dp)) {
            val w = 1.8.dp.toPx(); val x = center.x; val top = 1.5.dp.toPx(); val low = size.height * 0.74f; val wing = 5.5.dp.toPx(); val tip = if (up) top else low; val back2 = if (up) wing else -wing
            drawLine(tint, Offset(x, top), Offset(x, low), w, StrokeCap.Round)
            drawLine(tint, Offset(x, tip), Offset(x - wing, tip + back2), w, StrokeCap.Round); drawLine(tint, Offset(x, tip), Offset(x + wing, tip + back2), w, StrokeCap.Round)
            drawLine(tint, Offset(2.dp.toPx(), size.height - w), Offset(size.width - 2.dp.toPx(), size.height - w), w, StrokeCap.Round)
        }
        Text(label, Modifier.padding(top = 5.dp), color = tint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ReceiveSide(notice: String?) = Box(Modifier.fillMaxSize()) {
    val context = LocalContext.current
    val beat by rememberInfiniteTransition(label = "beat").animateFloat(0f, 1f, infiniteRepeatable(tween(3200, easing = LinearEasing)), label = "beat")
    Canvas(Modifier.fillMaxSize()) {
        for (i in 0..1) { val t = (beat + i / 2f) % 1f; drawCircle(Color.White, size.width * (0.25f + 0.4f * t), alpha = 0.05f * (1 - t)) }
    }
    Column(Modifier.align(Alignment.Center).padding(horizontal = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (notice == null) "Ready to receive…" else "Cannot receive", color = Bright, fontSize = 26.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Text(notice ?: "Your PC can share with you while you're on this screen.", Modifier.padding(top = 12.dp), color = Bright, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
    Column(Modifier.align(Alignment.BottomCenter).padding(horizontal = 32.dp).padding(bottom = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("No internet needed. Connect the PC to this phone's hotspot, or put both on the same Wi-Fi.", color = Soft, fontSize = 13.sp, textAlign = TextAlign.Center)
        TextButton({ hotspotSettings(context) }) { Text("Hotspot settings", color = Color(0xFF6FA0FF), fontSize = 14.sp) }
    }
}

@Composable
private fun SendSide(peers: List<Peer>, picked: List<PickedFile>) {
    val context = LocalContext.current
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { TransferManager.pick(it) }
    var recent by remember { mutableStateOf<List<Uri>>(emptyList()) }; var asked by remember { mutableIntStateOf(0) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { asked++ }
    LaunchedEffect(Unit) {
        // Only for the preview cards. Choosing and sending files works without this permission, so it is asked once. Tapping the cards asks again.
        val prefs = context.getSharedPreferences("hypersend", Context.MODE_PRIVATE)
        if (!canSeePhotos(context) && !prefs.getBoolean("askedPhotos", false)) { prefs.edit().putBoolean("askedPhotos", true).apply(); ask.launch(photoPermissions) }
    }
    LaunchedEffect(asked) { recent = withContext(Dispatchers.IO) { recentPhotos(context) } }

    // Centred when it fits, scrollable when large text or a small screen makes it too tall.
    BoxWithConstraints { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 24.dp, vertical = 12.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Fan(if (picked.isEmpty()) recent else picked.take(3).map { it.uri }, picked.isNotEmpty(), if (picked.isEmpty() && !canSeePhotos(context)) ({ ask.launch(photoPermissions) }) else null)
        if (picked.isEmpty()) {
            Text("Choose what to share", Modifier.padding(top = 24.dp, bottom = 16.dp), color = Bright, fontSize = 26.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Button({ pick.launch(arrayOf("*/*")) }, Modifier.height(52.dp), colors = ButtonDefaults.buttonColors(Blue, Color.White), contentPadding = PaddingValues(horizontal = 28.dp)) { Text("Select files", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
        } else {
            Text(if (picked.size == 1) picked[0].name else TransferManager.count(picked.size), Modifier.padding(top = 20.dp), color = Bright, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(TransferManager.size(picked.sumOf { maxOf(it.size, 0) }), color = Soft, fontSize = 15.sp)
            Row {
                TextButton({ pick.launch(arrayOf("*/*")) }) { Text("Add more", color = Color(0xFF8DB4FF)) }
                TextButton(TransferManager::clearPicked) { Text("Clear", color = Color(0xFF8DB4FF)) }
            }
            Text(if (peers.isEmpty()) "Looking for your PC…" else "Tap a device to send", Modifier.padding(top = 12.dp, bottom = 12.dp), color = Bright, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (peers.isEmpty()) {
                Text("Open HyperSend on it and connect it to this phone's hotspot, or put both on the same Wi-Fi.", color = Soft, fontSize = 14.sp, textAlign = TextAlign.Center)
                TextButton({ hotspotSettings(context) }) { Text("Hotspot settings", color = Color(0xFF8DB4FF)) }
            } else LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) { items(peers, key = { it.id }) { Device(it) } }
        }
    } }
}

@Composable
private fun Device(p: Peer) = Column(Modifier.width(168.dp).clip(RoundedCornerShape(20.dp)).clickable(role = Role.Button, onClickLabel = "Send to ${p.name}") { TransferManager.send(p) }.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Box(Modifier.size(64.dp).background(Blue, CircleShape), Alignment.Center) {
        Canvas(Modifier.size(30.dp)) {
            val w = 2.dp.toPx(); val s = Stroke(w, cap = StrokeCap.Round); val r = CornerRadius(3.dp.toPx())
            if (p.kind == "phone") drawRoundRect(Color.White, Offset(size.width * 0.25f, w), Size(size.width * 0.5f, size.height - 2 * w), r, s)
            else {
                drawRoundRect(Color.White, Offset(size.width * 0.12f, size.height * 0.16f), Size(size.width * 0.76f, size.height * 0.52f), r, s)
                drawLine(Color.White, Offset(w, size.height * 0.84f), Offset(size.width - w, size.height * 0.84f), w, StrokeCap.Round)
            }
        }
    }
    Text(p.name, Modifier.padding(top = 8.dp), color = Bright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    Text("over ${p.link}", color = Soft, fontSize = 12.sp)
}

/** Three tilted cards, the first one in front. */
@Composable
private fun Fan(uris: List<Uri>, picked: Boolean, onClick: (() -> Unit)?) = Box(Modifier.size(300.dp, 262.dp).then(if (onClick == null) Modifier else Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClickLabel = "Show recent photos", role = Role.Button, onClick = onClick))) {
    // Without previews all three cards show; once files are picked, one card each.
    val n = if (picked) uris.size else 3
    if (n > 2) Card(uris.getOrNull(2), 6f, 150.dp, 0.dp)
    if (n > 1) Card(uris.getOrNull(1), -10f, 8.dp, 38.dp)
    Card(uris.getOrNull(0), 0f, if (n == 1) 80.dp else 72.dp, if (n == 1) 51.dp else 76.dp)
}

@Composable
private fun Card(uri: Uri?, tilt: Float, x: Dp, y: Dp) {
    val context = LocalContext.current
    val picture by produceState<ImageBitmap?>(null, uri) { value = null; if (uri != null) value = withContext(Dispatchers.IO) { thumbnail(context, uri)?.asImageBitmap() } }
    Box(Modifier.offset(x, y).size(140.dp, 160.dp).rotate(tilt).shadow(6.dp, RoundedCornerShape(20.dp)).background(Color(0xFF4A545A), RoundedCornerShape(20.dp)).border(4.dp, Color(0xFF2A2C2F), RoundedCornerShape(20.dp)).padding(4.dp).clip(RoundedCornerShape(16.dp))) {
        picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        Canvas(Modifier.padding(6.dp).size(24.dp)) {
            val ink = Color(0xFF3A3D40); val w = 1.6.dp.toPx(); val a = size.width
            drawCircle(Color(0xD9D5D7D9))
            if (picture != null || uri == null) { // a picture
                drawRoundRect(ink, Offset(a * 0.27f, a * 0.27f), Size(a * 0.46f, a * 0.46f), CornerRadius(a * 0.09f), Stroke(w)); drawCircle(ink, a * 0.05f, Offset(a * 0.41f, a * 0.41f))
                drawPath(Path().apply { moveTo(a * 0.3f, a * 0.7f); lineTo(a * 0.46f, a * 0.52f); lineTo(a * 0.55f, a * 0.6f); lineTo(a * 0.62f, a * 0.5f); lineTo(a * 0.71f, a * 0.62f); lineTo(a * 0.71f, a * 0.7f); close() }, ink)
            } else { // any other file
                drawRoundRect(ink, Offset(a * 0.32f, a * 0.24f), Size(a * 0.36f, a * 0.52f), CornerRadius(a * 0.06f), Stroke(w))
                for (i in 0..1) drawLine(ink, Offset(a * 0.41f, a * (0.44f + i * 0.13f)), Offset(a * 0.59f, a * (0.44f + i * 0.13f)), w, StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun Panel(title: String, detail: String, close: String, onClose: () -> Unit, ok: String? = null, onOk: () -> Unit = {}, middle: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        Text(title, color = Bright, fontSize = 26.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        if (detail.isNotEmpty()) Text(detail, Modifier.padding(top = 10.dp), color = Soft, fontSize = 16.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(32.dp)); middle(); Spacer(Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClose, Modifier.weight(1f).height(54.dp), colors = ButtonDefaults.buttonColors(PillOn, Bright)) { Text(close, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
            if (ok != null) Button(onOk, Modifier.weight(1f).height(54.dp), colors = ButtonDefaults.buttonColors(Blue, Color.White)) { Text(ok, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
        }
    }

@Composable
private fun Code(c: String) {
    Text(c, color = Color.White, fontSize = 52.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    Text("Check that both devices show this code", color = Soft, textAlign = TextAlign.Center)
}

/** Null means the total is unknown. */
@Composable
private fun Ring(part: Float?, middle: @Composable ColumnScope.() -> Unit) = Box(Modifier.size(240.dp), Alignment.Center) {
    if (part == null) CircularProgressIndicator(Modifier.fillMaxSize(), color = Blue, strokeWidth = 8.dp, trackColor = Color(0x33FFFFFF))
    else CircularProgressIndicator({ part }, Modifier.fillMaxSize(), color = Blue, strokeWidth = 8.dp, trackColor = Color(0x33FFFFFF))
    Column(horizontalAlignment = Alignment.CenterHorizontally, content = middle)
}

@Composable
private fun SpeedText(mbps: Double, under: String) {
    Text("%.0f".format(mbps), color = Color.White, fontSize = 60.sp, fontWeight = FontWeight.Bold); Text("MB/s", color = Bright, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    Text(under, color = Soft, fontSize = 13.sp)
}

@Composable
private fun Speed(p: Progress?) {
    val known = p != null && p.total > 0
    Ring(if (known) p!!.done.toFloat() / p.total else null) { SpeedText(p?.currentMBps ?: 0.0, if (known) "${p!!.done * 100 / p.total}%" else "Now") }
    if (p == null) return
    val left = if (p.averageMBps > 0.1) (p.total - p.done) / 1e6 / p.averageMBps else 0.0
    Text(if (!known) "Average %.0f MB/s".format(p.averageMBps) else "${TransferManager.size(p.done)} of ${TransferManager.size(p.total)}, average %.0f MB/s\n%s left".format(p.averageMBps, if (left < 90) "%.0f s".format(left) else "%.0f min".format(left / 60)),
        Modifier.padding(top = 24.dp), color = Soft, fontSize = 15.sp, textAlign = TextAlign.Center)
}

// Android 14 and later can also grant just some photos.
private val photoPermissions: Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
    Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}
private fun canSeePhotos(c: Context) = photoPermissions.any { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

private fun recentPhotos(c: Context): List<Uri> {
    if (!canSeePhotos(c)) return emptyList()
    val all = MediaStore.Images.Media.EXTERNAL_CONTENT_URI; val out = ArrayList<Uri>()
    runCatching {
        c.contentResolver.query(all, arrayOf(MediaStore.Images.Media._ID), null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { while (out.size < 3 && it.moveToNext()) out += ContentUris.withAppendedId(all, it.getLong(0)) }
    }
    return out
}

private fun thumbnail(c: Context, uri: Uri): Bitmap? = runCatching { c.contentResolver.loadThumbnail(uri, PixelSize(420, 480), null) }.getOrNull()

private fun hotspotSettings(c: Context) {
    // The hotspot page has no public name, so fall back to the network page if a phone lacks it.
    try { c.startActivity(Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings")) }
    catch (e: Exception) { if (e is ActivityNotFoundException || e is SecurityException) runCatching { c.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } else throw e }
}
