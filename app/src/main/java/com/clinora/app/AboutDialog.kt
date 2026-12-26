package com.clinora.app

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.pm.PackageInfoCompat

private val Panel = Color(0xFF1E1F22)
private val Soft = Color(0xFFB8C4C3)

/** Works offline: the license text is packaged inside the app. */
@Composable
fun AboutDialog(ctx: Context, onClose: () -> Unit, onInstall: () -> Unit) {
    val info = remember { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }
    val license = remember { runCatching { ctx.assets.open("license.txt").bufferedReader().use { it.readText() } }.getOrNull() }
    val prefs = remember { ctx.getSharedPreferences("updates", Context.MODE_PRIVATE) }
    var auto by remember { mutableStateOf(prefs.getBoolean("auto", true)) }
    var showLicense by remember { mutableStateOf(false) }
    val s = Updater.state
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(16.dp), shape = RoundedCornerShape(24.dp), color = Panel) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(80.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF0E7C86))) {
                    Canvas(Modifier.fillMaxSize()) {
                        val c = center; val r = size.minDimension * 0.27f; val w = size.minDimension * 0.17f
                        drawLine(Color.White, Offset(c.x - r, c.y), Offset(c.x + r, c.y), w, StrokeCap.Round)
                        drawLine(Color.White, Offset(c.x, c.y - r), Offset(c.x, c.y + r), w, StrokeCap.Round)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("Clinora", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = Color.White)
                Text("Version ${info.versionName} (${PackageInfoCompat.getLongVersionCode(info)})", color = Soft, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(12.dp))
                Text("An offline medical AI assistant. Your cases are analyzed on your device with MedGemma.",
                    color = Soft, textAlign = TextAlign.Center)
                HorizontalDivider(Modifier.padding(vertical = 16.dp), color = Color(0xFF3A3C40))
                Text("Free and open source", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.Start))
                Text("You may use, study, change and share Clinora under the terms of the license.",
                    color = Soft, modifier = Modifier.align(Alignment.Start).padding(top = 4.dp))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("License", color = Soft, modifier = Modifier.weight(1f))
                    Text("Apache-2.0", color = Color.White, fontWeight = FontWeight.Medium)
                }
                TextButton({ showLicense = !showLicense }, Modifier.align(Alignment.Start)) {
                    Text(if (showLicense) "Hide license text" else "View license text", color = Color(0xFF4DB6AC))
                }
                if (showLicense) Text(license ?: "Apache License, Version 2.0. The full text is at https://www.apache.org/licenses/LICENSE-2.0",
                    color = Soft, style = MaterialTheme.typography.bodySmall)
                HorizontalDivider(Modifier.padding(vertical = 16.dp), color = Color(0xFF3A3C40))
                Button({ Updater.check(ctx, manual = true) }, enabled = s !is UpdateState.Checking && s !is UpdateState.Downloading,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0E7C86))) { Text("Check for updates") }
                Spacer(Modifier.height(8.dp))
                Text(when (s) {
                    UpdateState.Idle -> ""
                    UpdateState.Checking -> "Checking…"
                    UpdateState.UpToDate -> "You have the latest version."
                    is UpdateState.Downloading -> "Downloading ${s.version}… ${s.percent}%"
                    is UpdateState.Ready -> "Update ${s.version} is ready. Installing closes Clinora briefly."
                    is UpdateState.Failed -> s.message
                }, color = if (s is UpdateState.Failed) Color(0xFFEF9A9A) else Soft, textAlign = TextAlign.Center)
                if (s is UpdateState.Ready) TextButton(onInstall) { Text("Install update", color = Color(0xFF4DB6AC)) }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Check automatically (Wi-Fi)", color = Soft, modifier = Modifier.weight(1f))
                    Switch(auto, { auto = it; prefs.edit().putBoolean("auto", it).apply() })
                }
                TextButton(onClose) { Text("Close", color = Color.White) }
            }
        }
    }
}

/** Slim, non-blocking notice at the top of the chat screen. */
@Composable
fun UpdateBanner(onInstall: () -> Unit) {
    val s = Updater.state
    if (Updater.dismissed || !(s is UpdateState.Ready || s is UpdateState.Downloading)) return
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primaryContainer) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (s is UpdateState.Ready) "Update ${s.version} is ready. Installing closes Clinora briefly."
                else "Downloading update… ${(s as UpdateState.Downloading).percent}%",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            if (s is UpdateState.Ready) {
                TextButton(onInstall) { Text("Install") }
                TextButton({ Updater.dismissed = true }) { Text("Later") }
            }
        }
    }
}
