package com.clinora.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Downloading(val version: String, val percent: Int) : UpdateState
    data class Ready(val version: String) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Looks for a newer GitHub release, downloads it quietly, checks the checksum and the signing
 * certificate, and installs it only when the user taps Install. Android closes an app while it
 * is being replaced, so the app cannot keep running through its own update.
 */
object Updater {
    private const val REPO = "NoumanAsghar3000/Clinora-Android"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var running = false

    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
    var dismissed by mutableStateOf(false)

    private class Release(val version: String, val apkUrl: String, val shaUrl: String)

    private fun prefs(c: Context) = c.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private fun dir(c: Context) = File(c.filesDir, "update").apply { mkdirs() }
    fun cleanup(c: Context) { dir(c).listFiles()?.forEach { it.delete() } }

    /** manual = the user pressed the button; otherwise at most once a day, and only if switched on. */
    fun check(c: Context, manual: Boolean) {
        val app = c.applicationContext
        if (running) return
        if (!manual && (!prefs(app).getBoolean("auto", true) ||
                System.currentTimeMillis() - prefs(app).getLong("last", 0) < 86_400_000)) return
        running = true
        if (manual) state = UpdateState.Checking
        scope.launch {
            try {
                val rel = latest()
                prefs(app).edit().putLong("last", System.currentTimeMillis()).apply()
                val mine = app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
                if (!newer(rel.version, mine)) { state = if (manual) UpdateState.UpToDate else UpdateState.Idle; return@launch }
                if (File(dir(app), "ready-${rel.version}.apk").exists()) { state = UpdateState.Ready(rel.version); return@launch }
                val metered = app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered
                if (!manual && metered) { state = UpdateState.Idle; return@launch } // big download: Wi-Fi only
                download(app, rel)
            } catch (e: Exception) {
                cleanupPartial(app)
                state = if (manual) UpdateState.Failed("Could not check for updates. Are you online?") else UpdateState.Idle
            } finally { running = false }
        }
    }

    private fun cleanupPartial(c: Context) { File(dir(c), "download.part").delete() }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000; readTimeout = 20_000
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("User-Agent", "Clinora-Android")
    }

    private fun latest(): Release {
        val json = JSONObject(open("https://api.github.com/repos/$REPO/releases/latest").inputStream.bufferedReader().use { it.readText() })
        val assets = json.getJSONArray("assets")
        val list = List(assets.length()) { assets.getJSONObject(it) }
        val apk = list.first { it.getString("name").endsWith(".apk") && "arm64-v8a" in it.getString("name") }
        val sha = list.first { it.getString("name") == apk.getString("name") + ".sha256" }
        return Release(json.getString("tag_name").removePrefix("v"), apk.getString("browser_download_url"), sha.getString("browser_download_url"))
    }

    private fun parts(v: String) = Regex("\\d+").findAll(v.substringBefore('-')).map { it.value.toInt() }.toList()
    private fun newer(a: String, b: String): Boolean {
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    private fun download(app: Context, r: Release) {
        cleanup(app)
        state = UpdateState.Downloading(r.version, 0)
        val expected = open(r.shaUrl).inputStream.bufferedReader().use { it.readText() }.trim().split(Regex("\\s+"))[0].lowercase()
        val part = File(dir(app), "download.part")
        val md = MessageDigest.getInstance("SHA-256")
        val conn = open(r.apkUrl)
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(65536)
                var done = 0L
                var shown = -1
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n); md.update(buf, 0, n); done += n
                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                    if (pct != shown) { shown = pct; state = UpdateState.Downloading(r.version, pct) }
                }
            }
        }
        require(md.digest().joinToString("") { "%02x".format(it) } == expected) { "Checksum mismatch" }
        require(sameSigner(app, part)) { "Signature mismatch" }
        part.renameTo(File(dir(app), "ready-${r.version}.apk"))
        state = UpdateState.Ready(r.version)
        dismissed = false
    }

    @Suppress("DEPRECATION")
    private fun signers(pi: PackageInfo?): Set<String> {
        val s = if (pi == null) null else if (Build.VERSION.SDK_INT >= 28) pi.signingInfo?.apkContentsSigners else pi.signatures
        return s.orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { b -> "%02x".format(b) } }.toSet()
    }

    /** Only an APK signed with the same key as the installed app is accepted. */
    @Suppress("DEPRECATION")
    private fun sameSigner(c: Context, apk: File): Boolean {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val mine = c.packageManager.getPackageInfo(c.packageName, flags)
        val theirs = c.packageManager.getPackageArchiveInfo(apk.path, flags)
        return theirs?.packageName == c.packageName && signers(mine).isNotEmpty() && signers(mine) == signers(theirs)
    }

    /** Needs the user's tap. Android may ask once to allow installs from Clinora, and then confirms. */
    fun install(c: android.app.Activity) {
        val app = c.applicationContext
        val version = (state as? UpdateState.Ready)?.version ?: return
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${c.packageName}")))
            return
        }
        val file = File(dir(app), "ready-$version.apk")
        scope.launch {
            try {
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                installer.openSession(id).use { s ->
                    file.inputStream().use { i -> s.openWrite("clinora", 0, file.length()).use { o -> i.copyTo(o); s.fsync(o) } }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    val pending = PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java).setPackage(app.packageName), flags)
                    s.commit(pending.intentSender)
                }
            } catch (e: Exception) {
                state = UpdateState.Failed("Could not start the installation.")
            }
        }
    }
}

/** Receives the installer's progress. */
class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { c.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> Updater.state = UpdateState.Failed(i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "The installation did not finish.")
        }
    }
}

/** Runs in the new version right after an update and offers a Relaunch notification. */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        Updater.cleanup(c)
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val version = c.packageManager.getPackageInfo(c.packageName, 0).versionName
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(1, NotificationCompat.Builder(c, "updates").setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Clinora updated").setContentText("Version $version is installed. Tap to relaunch.")
            .setContentIntent(open).addAction(0, "Relaunch", open).setAutoCancel(true).build())
    }
}
