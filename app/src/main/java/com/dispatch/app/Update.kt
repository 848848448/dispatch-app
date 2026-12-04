package com.dispatch.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// Self-update from GitHub Releases, the YidPlus pattern:
// version.json is the source of truth; DISPATCH.apk is downloaded and handed
// to the system installer. As of v0.3.1 this is a small state/callback API —
// the presentation lives in UpdateActivity (the App updates screen); the
// startup auto-check stays silent unless a newer version actually exists.
object Update {
    private const val VERSION_URL = "https://github.com/848848448/dispatch-app/releases/latest/download/version.json"
    private const val APK_URL = "https://github.com/848848448/dispatch-app/releases/latest/download/DISPATCH.apk"

    sealed class CheckResult {
        object UpToDate : CheckResult()
        data class Available(
            val versionName: String,
            val versionCode: Int,
            val notes: String,
            val sizeBytes: Long   // -1 when the size could not be read
        ) : CheckResult()
        object Failed : CheckResult()
    }

    fun currentVersionName(act: Activity): String =
        try { act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "" } catch (e: Exception) { "" }

    fun currentVersionCode(act: Activity): Int =
        try { act.packageManager.getPackageInfo(act.packageName, 0).longVersionCode.toInt() } catch (e: Exception) { 0 }

    /**
     * Startup auto-check: silent when up to date or offline; when a newer
     * version exists it opens the App updates screen with the result ready.
     */
    fun check(act: Activity) {
        checkNow(act) { r ->
            if (r is CheckResult.Available && !act.isFinishing && !act.isDestroyed) {
                act.startActivity(UpdateActivity.intentFor(act, r))
            }
        }
    }

    /** Full check; the callback always runs on the UI thread. */
    fun checkNow(act: Activity, cb: (CheckResult) -> Unit) {
        thread {
            val r = try { fetchCheck(act) } catch (e: Exception) { CheckResult.Failed }
            act.runOnUiThread { cb(r) }
        }
    }

    private fun fetchCheck(act: Activity): CheckResult {
        val c = URL(VERSION_URL).openConnection() as HttpURLConnection
        c.connectTimeout = 10000; c.readTimeout = 10000; c.instanceFollowRedirects = true
        if (c.responseCode != 200) return CheckResult.Failed
        val j = JSONObject(c.inputStream.bufferedReader().readText())
        val remote = j.optInt("versionCode", 0)
        if (remote <= currentVersionCode(act)) return CheckResult.UpToDate
        return CheckResult.Available(
            j.optString("versionName", ""),
            remote,
            j.optString("notes", ""),
            apkSize()
        )
    }

    /** Size of DISPATCH.apk in bytes (HEAD, falling back to a GET header read); -1 if unknown. */
    private fun apkSize(): Long {
        try {
            val c = URL(APK_URL).openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            c.instanceFollowRedirects = true
            c.connectTimeout = 10000; c.readTimeout = 10000
            if (c.responseCode == 200) {
                val n = c.contentLengthLong
                if (n > 0) return n
            }
        } catch (e: Exception) { /* fall through to the GET probe */ }
        try {
            val c = URL(APK_URL).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true
            c.connectTimeout = 10000; c.readTimeout = 10000
            if (c.responseCode == 200) {
                val n = c.contentLengthLong
                c.disconnect()
                if (n > 0) return n
            }
        } catch (e: Exception) { /* size unknown — the screen just omits it */ }
        return -1L
    }

    /**
     * Download DISPATCH.apk to the cache. [onProgress] gets a percentage
     * (0–100, or -1 while the total is unknown); [onDone] gets the file, or
     * null on failure. Both callbacks run on the UI thread.
     */
    fun download(act: Activity, onProgress: (Int) -> Unit, onDone: (File?) -> Unit) {
        thread {
            var out: File? = null
            try {
                val dir = File(act.cacheDir, "updates"); dir.mkdirs()
                val f = File(dir, "DISPATCH.apk")
                val c = URL(APK_URL).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = true
                c.connectTimeout = 15000; c.readTimeout = 30000
                val total = c.contentLengthLong
                var copied = 0L
                var lastPct = -2
                c.inputStream.use { input ->
                    f.outputStream().use { os ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            os.write(buf, 0, n)
                            copied += n
                            val pct = if (total > 0) (copied * 100 / total).toInt() else -1
                            if (pct != lastPct) {
                                lastPct = pct
                                act.runOnUiThread { onProgress(pct) }
                            }
                        }
                    }
                }
                out = f
            } catch (e: Exception) { out = null }
            val done = out
            act.runOnUiThread { onDone(done) }
        }
    }

    /**
     * Hand the APK to the system installer. Returns true when the installer
     * was launched; false when the user was first sent to the unknown-sources
     * settings (they allow it there, then tap Update again).
     */
    fun install(act: Activity, apk: File): Boolean {
        if (!act.packageManager.canRequestPackageInstalls()) {
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            return false
        }
        val uri = FileProvider.getUriForFile(act, act.packageName + ".files", apk)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        act.startActivity(i)
        return true
    }
}
