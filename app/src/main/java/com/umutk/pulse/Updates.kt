package com.umutk.pulse

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.umutk.pulse.features.Downloads
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.net.HttpURLConnection
import java.net.URL

/** Start-up and manual update check against the latest GitHub release. Any failure (no network, rate limit) is silent. */
object Updates {
    private const val PREFS = "pulse_updates"
    private const val ENDPOINT = "https://api.github.com/repos/xUmutKx/Pulse/releases/latest"
    private const val GAP = 12L * 3600_000L

    /** version is the tag without its "v"; url, digest and size describe the ABI-matched APK. */
    data class Release(val version: String, val notes: List<String>, val url: String, val digest: String?, val size: Long)

    fun installed(ctx: Context): String = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty() }.getOrDefault("")

    /** True when remote is a higher dotted version than local ("0.10.117" > "0.10.116"). */
    fun newer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trimStart('v', 'V').substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(remote); val b = parts(local)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Reads the latest release now. Null when offline, on an error, or when the release has no tag. */
    suspend fun fetch(): Release? = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL(ENDPOINT).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 10_000; c.readTimeout = 10_000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "Pulse")
                if (c.responseCode != 200) return@runCatching null
                val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
                val tag = j.optString("tag_name")
                if (tag.isEmpty()) return@runCatching null
                val assets = j.optJSONArray("assets")?.let { a ->
                    (0 until a.length()).map { index ->
                        val asset = a.getJSONObject(index)
                        UpdateArtifact.Asset(
                            asset.optString("name"),
                            asset.optString("browser_download_url"),
                            asset.optString("digest").takeIf { it.isNotBlank() },
                            asset.optLong("size"),
                        )
                    }
                }.orEmpty()
                val asset = UpdateArtifact.select(assets, Build.SUPPORTED_64_BIT_ABIS.isNotEmpty())
                val notes = j.optString("body").lines().map { it.trim().trimStart('#', '-', '*', ' ') }.filter { it.isNotEmpty() }.take(6)
                Release(tag.trimStart('v', 'V'), notes, asset?.url?.takeIf { it.isNotBlank() } ?: j.optString("html_url"), asset?.digest, asset?.size ?: 0L)
            } finally { c.disconnect() }
        }.getOrNull()
    }

    suspend fun downloadVerifiedApk(ctx: Context, release: Release, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            if (release.digest == null) throw IOException("The release does not provide a SHA-256 digest")
            val url = URL(release.url)
            if (url.protocol != "https" || url.host != "github.com") throw IOException("The update URL is not a trusted GitHub release URL")
            val apk = File(ctx.cacheDir, "updates/Pulse-${release.version}.apk")
            val parent = apk.parentFile ?: throw IOException("Cannot create the update cache")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create the update cache")
            Downloads.fetchFile(ctx, release.url, apk, release.size.coerceAtLeast(1L), onProgress)

            val actualDigest = apk.inputStream().buffered().use { input ->
                val md = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    md.update(buffer, 0, count)
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }
            if (!UpdateArtifact.sha256Matches(release.digest, actualDigest)) {
                apk.delete()
                throw SecurityException("The update checksum does not match the GitHub release")
            }

            val pm = ctx.packageManager
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val candidate = pm.getPackageArchiveInfo(apk.path, flags)
            if (candidate == null) {
                apk.delete()
                throw IOException("The downloaded update is not a readable APK")
            }
            if (candidate.packageName != ctx.packageName) {
                apk.delete()
                throw SecurityException("The downloaded APK is not Pulse")
            }
            val installed = try {
                pm.getPackageInfo(ctx.packageName, flags)
            } catch (e: PackageManager.NameNotFoundException) {
                apk.delete()
                throw IOException("The installed Pulse package could not be verified", e)
            }
            val installedSigners = signerDigests(installed)
            val candidateSigners = signerDigests(candidate)
            if (!UpdateArtifact.sameSigners(installedSigners, candidateSigners)) {
                apk.delete()
                throw SecurityException("The update signer differs from the installed Pulse app; refusing to install")
            }
            apk
        }

    private fun signerDigests(info: PackageInfo): List<String> =
        Compat.signers(info).orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }

    /** The start-up check: at most once per 12 hours, and not for a version the user already dismissed. */
    suspend fun due(ctx: Context): Release? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong("last", 0L) < GAP) return null
        p.edit().putLong("last", now).apply()
        val r = fetch() ?: return null
        return r.takeIf { newer(it.version, installed(ctx)) && it.version != p.getString("skip", null) }
    }

    fun skip(ctx: Context, version: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("skip", version).apply()
    }
}

/** Start-up popup: shown once the splash and welcome are done, only when a newer release exists. */
@Composable
fun UpdatePrompt() {
    val ctx = LocalContext.current
    var rel by remember { mutableStateOf<Updates.Release?>(null) }
    LaunchedEffect(Unit) { rel = Updates.due(ctx) }
    rel?.let { r -> UpdateDialog(r) { rel = null } }
}

/** The "New update available" window: the Pulse icon, version and notes; APK installs are checked before handoff. */
@Composable
fun UpdateDialog(r: Updates.Release, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val w = LocalWindowLook.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun close(skip: Boolean = true) {
        if (skip) Updates.skip(ctx, r.version)
        onDone()
    }
    WinAlert(
        onDismissRequest = { close() },
        title = { Text(tr("New update available", "Yeni güncelleme var"), color = w.text) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Image(rememberLauncherLogo(), null, Modifier.size(64.dp))
                Text("Pulse ${r.version}", color = w.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                r.notes.forEach { Text("•  $it", color = w.sub, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
                error?.let { Text(it, color = w.sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
            }
        },
        confirmButton = {
            PButton(if (downloading) tr("Downloading and verifying…", "İndiriliyor ve doğrulanıyor…") else tr("Download", "İndir")) {
                if (downloading) return@PButton
                if (!BuildConfig.APK_INSTALL || !r.url.contains("/releases/download/")) {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    close()
                } else {
                    downloading = true
                    error = null
                    scope.launch {
                        try {
                            val apk = Updates.downloadVerifiedApk(ctx, r) {}
                            ctx.startActivity(Downloads.openIntent(ctx, apk))
                            close(skip = false)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: e.javaClass.simpleName
                        } finally {
                            downloading = false
                        }
                    }
                }
            }
        },
        dismissButton = { PButton(tr("Later", "Sonra")) { close() } },
    )
}
