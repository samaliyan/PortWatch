package com.samaliyan.portwatch

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class UpdateInfo(val version: String, val apkUrl: String, val notes: String, val sha256: String?)

/** Download progress, kept outside the UI so rotation or leaving the screen does not cancel it. */
sealed class DownloadState {
    data object Idle : DownloadState()
    data class Running(val progress: Float) : DownloadState() // -1 = size unknown
    data class Done(val file: File) : DownloadState()
    data class Failed(val message: String) : DownloadState()
}

/** Checks GitHub Releases for a newer version, downloads it, checks it and opens the installer. */
object Updater {
    private const val LATEST = "https://api.github.com/repos/samaliyan/PortWatch/releases/latest"
    private const val AUTO_CHECK_EVERY = 12 * 3600 * 1000L

    val currentVersion: String get() = BuildConfig.VERSION_NAME
    val download = MutableStateFlow<DownloadState>(DownloadState.Idle)

    class RateLimited : IOException(en("GitHub limit reached"))

    /** Automatic check when the app opens: at most every 12 hours, never for a skipped version. */
    fun autoCheck(ctx: Context) {
        val app = ctx.applicationContext
        if (System.currentTimeMillis() - Store.lastUpdateCheck(app) < AUTO_CHECK_EVERY) return
        AppScope.launch {
            try {
                val u = findUpdate()
                Store.setLastUpdateCheck(app, System.currentTimeMillis())
                if (u != null && u.version != Store.skippedVersion(app)) Live.update.value = u
            } catch (_: Exception) {
            }
        }
    }

    /** Newest release if it is newer than this app, otherwise null. Throws on network errors. */
    suspend fun findUpdate(): UpdateInfo? = withContext(Dispatchers.IO) {
        val conn = (URL(LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "PortWatch")
        }
        try {
            val code = conn.responseCode
            if (code == 403 || code == 429) throw RateLimited()
            if (code != 200) throw IOException("GitHub returned $code")
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val version = json.getString("tag_name").trim().removePrefix("v").removePrefix("V")
            val assets = json.optJSONArray("assets")
            var url: String? = null
            var sha: String? = null
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                        url = a.getString("browser_download_url")
                        // GitHub gives "sha256:<hex>" for each asset.
                        sha = a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
                        break
                    }
                }
            }
            if (url != null && url.startsWith("https://") && isNewer(version, currentVersion)) {
                UpdateInfo(version, url, json.optString("body", "").trim(), sha)
            } else null
        } finally {
            conn.disconnect()
        }
    }

    /** "1.10.0" > "1.9.2". A pre-release ("1.3.0-rc1") is older than the release ("1.3.0"). */
    fun isNewer(remote: String, local: String): Boolean {
        fun parse(v: String): Pair<List<Int>, Boolean> {
            val clean = v.trim().removePrefix("v").removePrefix("V")
            val main = clean.substringBefore('-')
            return main.split('.').map { it.toIntOrNull() ?: 0 } to clean.contains('-')
        }
        val (r, rPre) = parse(remote)
        val (l, lPre) = parse(local)
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return !rPre && lPre
    }

    fun startDownload(ctx: Context, info: UpdateInfo) {
        if (download.value is DownloadState.Running) return
        val app = ctx.applicationContext
        download.value = DownloadState.Running(-1f)
        AppScope.launch {
            download.value = try {
                DownloadState.Done(fetch(app, info) { download.value = DownloadState.Running(it) })
            } catch (e: Exception) {
                DownloadState.Failed(e.message ?: en("Download failed"))
            }
        }
    }

    /** Downloads over HTTPS only, checks size, SHA-256 and that the APK really is a newer PortWatch. */
    private suspend fun fetch(ctx: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            val file = File(dir, "PortWatch-${info.version}.apk")
            val tmp = File.createTempFile("download", ".tmp", dir)
            try {
                var url = URL(info.apkUrl)
                var hops = 0
                var conn: HttpURLConnection
                while (true) {
                    if (url.protocol != "https") throw IOException(en("Insecure download link"))
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15_000
                        readTimeout = 30_000
                        instanceFollowRedirects = false
                        setRequestProperty("User-Agent", "PortWatch")
                    }
                    val code = try {
                        conn.responseCode
                    } catch (e: Exception) {
                        conn.disconnect()
                        throw e
                    }
                    if (code in 300..399) {
                        val next = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (next == null || ++hops > 5) throw IOException(en("Bad redirect"))
                        url = URL(url, next)
                        continue
                    }
                    if (code != 200) {
                        conn.disconnect()
                        throw IOException("Download failed ($code)")
                    }
                    break
                }
                val md = MessageDigest.getInstance("SHA-256")
                try {
                    val total = conn.contentLengthLong
                    var done = 0L
                    var lastReport = 0L
                    conn.inputStream.use { input ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                md.update(buf, 0, n)
                                done += n
                                val now = System.nanoTime()
                                if (now - lastReport > 100_000_000L) {
                                    lastReport = now
                                    onProgress(if (total > 0) done.toFloat() / total else -1f)
                                }
                            }
                        }
                    }
                    if (total > 0 && done != total) throw IOException(en("Download incomplete"))
                } finally {
                    conn.disconnect()
                }
                val hex = md.digest().joinToString("") { "%02x".format(it) }
                if (info.sha256 != null && !hex.equals(info.sha256, ignoreCase = true)) {
                    throw IOException(en("Download damaged (checksum mismatch)"))
                }
                verifyApk(ctx, tmp)
                file.delete()
                if (!tmp.renameTo(file)) throw IOException(en("Could not save update"))
                // Remove older downloads.
                dir.listFiles()?.filter { it != file }?.forEach { it.delete() }
                file
            } finally {
                tmp.delete()
            }
        }

    /** Refuses an APK that is not PortWatch, not newer, or signed by someone else. */
    private fun verifyApk(ctx: Context, apk: File) {
        val pm = ctx.packageManager
        // On Android 9-12 an APK file's certificates are only read with GET_SIGNATURES, so ask for both.
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SIGNATURES or
            (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)
        val archive = pm.getPackageArchiveInfo(apk.path, flags) ?: throw IOException(en("Not a valid app file"))
        if (archive.packageName != ctx.packageName) throw IOException(en("Wrong app in download"))
        val installed = pm.getPackageInfo(ctx.packageName, flags)
        if (versionCode(archive) <= versionCode(installed)) throw IOException(en("Download is not newer than this app"))
        val a = signers(archive)
        val b = signers(installed)
        // If Android cannot read the signature here, the installer still enforces it.
        if (a.isNotEmpty() && b.isNotEmpty() && a.intersect(b).isEmpty()) {
            throw IOException(en("Update is signed with a different key"))
        }
    }

    @Suppress("DEPRECATION")
    private fun versionCode(p: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> {
        val si = if (Build.VERSION.SDK_INT >= 28) p.signingInfo else null
        val sigs = when {
            si == null -> p.signatures
            si.hasMultipleSigners() -> si.apkContentsSigners
            else -> si.signingCertificateHistory
        }
        return sigs.orEmpty().map { s ->
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    /**
     * Deletes leftover downloads that are no longer newer than this app (installed or outdated).
     * A newer verified APK is kept, so it survives Android restarting the app while the user
     * allows installs, and the update can be installed without downloading again.
     */
    fun cleanup(ctx: Context) {
        if (download.value is DownloadState.Running) return
        File(ctx.cacheDir, "updates").listFiles()?.forEach { f ->
            val v = f.name.removePrefix("PortWatch-").removeSuffix(".apk")
            if (!f.name.startsWith("PortWatch-") || !isNewer(v, currentVersion)) f.delete()
        }
    }

    /** True if Android lets PortWatch open the installer; otherwise the user must allow it first. */
    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    fun allowInstallIntent(ctx: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
