package com.dispatch.app

import android.app.Activity
import android.app.AlertDialog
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
// check version.json at startup -> if newer, offer -> download DISPATCH.apk -> install.
object Update {
    private const val VERSION_URL = "https://github.com/848848448/dispatch-app/releases/latest/download/version.json"
    private const val APK_URL = "https://github.com/848848448/dispatch-app/releases/latest/download/DISPATCH.apk"

    fun check(act: Activity) {
        thread {
            try {
                val c = URL(VERSION_URL).openConnection() as HttpURLConnection
                c.connectTimeout = 10000; c.readTimeout = 10000; c.instanceFollowRedirects = true
                if (c.responseCode != 200) return@thread
                val j = JSONObject(c.inputStream.bufferedReader().readText())
                val remote = j.optInt("versionCode", 0)
                val mine = act.packageManager.getPackageInfo(act.packageName, 0).longVersionCode.toInt()
                if (remote > mine) {
                    val notes = j.optString("notes", "")
                    act.runOnUiThread {
                        AlertDialog.Builder(act).setTitle("Update available")
                            .setMessage("A new version of Dispatch is ready." + if (notes.isNotEmpty()) "\n\n" + notes else "")
                            .setNegativeButton("Later", null)
                            .setPositiveButton("Update") { _, _ -> download(act) }.show()
                    }
                }
            } catch (e: Exception) { /* offline or no release yet — stay quiet */ }
        }
    }

    private fun download(act: Activity) {
        thread {
            try {
                val dir = File(act.cacheDir, "updates"); dir.mkdirs()
                val out = File(dir, "DISPATCH.apk")
                val c = URL(APK_URL).openConnection() as HttpURLConnection
                c.instanceFollowRedirects = true
                c.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
                act.runOnUiThread { install(act, out) }
            } catch (e: Exception) { }
        }
    }

    private fun install(act: Activity, apk: File) {
        if (!act.packageManager.canRequestPackageInstalls()) {
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            return
        }
        val uri = FileProvider.getUriForFile(act, act.packageName + ".files", apk)
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        act.startActivity(i)
    }
}
