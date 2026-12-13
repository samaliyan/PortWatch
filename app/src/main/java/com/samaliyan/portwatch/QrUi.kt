package com.samaliyan.portwatch

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Shows servers as a QR code another phone can scan, plus the same data as a link to send. */
@Composable
fun QrDialog(servers: List<Server>, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val link = remember(servers) { Share.encode(servers) }
    val fits = link.length <= Share.MAX_LENGTH
    val bitmap by produceState<android.graphics.Bitmap?>(null, link) {
        value = if (fits) withContext(Dispatchers.Default) { runCatching { Qr.bitmap(link) }.getOrNull() } else null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (servers.size == 1) servers[0].name else t("%d servers", servers.size)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (fits) {
                    Box(
                        // A QR code needs dark on light to scan, also in dark theme.
                        Modifier.size(240.dp).background(Color.White, MaterialTheme.shapes.medium),
                        contentAlignment = Alignment.Center,
                    ) {
                        val b = bitmap
                        if (b == null) CircularProgressIndicator()
                        else Image(
                            b.asImageBitmap(), t("QR code"), Modifier.fillMaxSize(),
                            filterQuality = FilterQuality.None,
                        )
                    }
                    Text(
                        t("On the other phone, open PortWatch → Settings → Scan QR code. Request headers, Telegram and webhook settings are not included."),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    Text(
                        t("Too many servers for one QR code. Send the link instead, or export a file."),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(t("Done")) } },
        dismissButton = {
            TextButton(onClick = {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                safeStart(ctx, Intent.createChooser(send, t("Send link")))
            }) { Text(t("Send link")) }
        },
    )
}
