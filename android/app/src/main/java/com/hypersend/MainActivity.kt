package com.hypersend

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.IntentCompat
import com.hypersend.app.HyperSendMain
import com.hypersend.app.TransferManager

class MainActivity : ComponentActivity() {
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TransferManager.init(this)
        val clear = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT); enableEdgeToEdge(clear, clear)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // the radio is fastest with the screen on
        if (savedInstanceState == null) { takeShared(intent); if (Build.VERSION.SDK_INT >= 33) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
        setContent { HyperSendMain() }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); takeShared(intent) }
    override fun onStart() { super.onStart(); TransferManager.onVisible() }
    override fun onStop() { TransferManager.onHidden(); super.onStop() }

    private fun takeShared(i: Intent?) {
        val uris = when (i?.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
            else -> emptyList()
        }.filter { it.scheme == "content" }
        if (uris.isNotEmpty()) TransferManager.pick(uris)
    }
}
