package com.dispatch.app

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import java.io.File
import java.util.Locale

/**
 * The App updates screen (v0.3.1) — one proper home for the whole
 * self-update flow: the version you have, a check you can run any time,
 * exactly what's new before you install, the download size up front, a
 * progress bar while it downloads, and a plain explanation if Android
 * asks for install permission. Reachable from the app bar, from the
 * sign-in screen footer, and from the startup auto-check (which opens
 * this screen only when an update actually exists).
 */
class UpdateActivity : Activity() {

    private var stateBox: LinearLayout? = null
    private var actionBox: LinearLayout? = null
    private var available: Update.CheckResult.Available? = null
    private var downloadedApk: File? = null
    private var downloading = false
    @Volatile private var closed = false

    companion object {
        /** Open the screen fresh (it runs its own check). */
        fun open(act: Activity) {
            act.startActivity(Intent(act, UpdateActivity::class.java))
        }

        /** Open the screen with a check result already in hand (auto-check path). */
        fun intentFor(act: Activity, r: Update.CheckResult.Available): Intent {
            val i = Intent(act, UpdateActivity::class.java)
            i.putExtra("avail", true)
            i.putExtra("vname", r.versionName)
            i.putExtra("vcode", r.versionCode)
            i.putExtra("notes", r.notes)
            i.putExtra("size", r.sizeBytes)
            return i
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val ex = intent
        if (ex != null && ex.getBooleanExtra("avail", false)) {
            showAvailable(
                Update.CheckResult.Available(
                    ex.getStringExtra("vname") ?: "",
                    ex.getIntExtra("vcode", 0),
                    ex.getStringExtra("notes") ?: "",
                    ex.getLongExtra("size", -1L)
                )
            )
        } else {
            runCheck()
        }
    }

    override fun onDestroy() {
        closed = true
        super.onDestroy()
    }

    // ================= layout =================
    private fun buildUi() {
        val sc = ScrollView(this)
        sc.setBackgroundColor(Ui.BG)
        val col = Ui.col(this)
        col.setPadding(Ui.dp(this, 22), Ui.dp(this, 30), Ui.dp(this, 22), Ui.dp(this, 22))
        sc.addView(col)
        setContentView(sc)

        // header: red badge + radio icon, like the sign-in brand
        val badgeRow = Ui.row(this)
        badgeRow.gravity = Gravity.CENTER
        val badge = FrameLayout(this)
        badge.background = Ui.circle(Ui.RED)
        val bIcon = Ui.icon(this, R.drawable.ic_radio, Color.WHITE, 38)
        bIcon.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38), Gravity.CENTER)
        badge.addView(bIcon)
        badgeRow.addView(badge, LinearLayout.LayoutParams(Ui.dp(this, 74), Ui.dp(this, 74)))
        col.addView(badgeRow)
        val name = Ui.text(this, "App updates", 24f, Ui.TEXT, true)
        name.gravity = Gravity.CENTER
        name.setPadding(0, Ui.dp(this, 12), 0, 0)
        col.addView(name)
        val sub = Ui.muted(this, "You have version " + Update.currentVersionName(this), 14f)
        sub.gravity = Gravity.CENTER
        col.addView(sub)
        col.addView(Ui.spacer(this, 20))

        val cardBox = Ui.card(this)
        col.addView(cardBox)
        val inner = Ui.col(this)
        cardBox.addView(inner)
        stateBox = inner

        val actions = Ui.col(this)
        col.addView(actions)
        actionBox = actions
    }

    private fun clearBoxes() {
        stateBox?.removeAllViews()
        actionBox?.removeAllViews()
    }

    // ================= states =================
    private fun runCheck() {
        downloadedApk = null   // a fresh check supersedes any earlier download
        showChecking()
        Update.checkNow(this) { r ->
            if (!closed && !isFinishing) {
                when (r) {
                    is Update.CheckResult.Available -> showAvailable(r)
                    Update.CheckResult.UpToDate -> showUpToDate()
                    Update.CheckResult.Failed -> showError()
                }
            }
        }
    }

    private fun showChecking() {
        clearBoxes()
        val box = stateBox ?: return
        val pb = ProgressBar(this)
        pb.indeterminateTintList = ColorStateList.valueOf(Ui.GREEN)
        val pbRow = Ui.row(this)
        pbRow.gravity = Gravity.CENTER
        pbRow.addView(pb)
        box.addView(pbRow)
        val t = Ui.text(this, "Checking for updates…", 16f, Ui.TEXT, true)
        t.gravity = Gravity.CENTER
        t.setPadding(0, Ui.dp(this, 10), 0, 0)
        box.addView(t)
        actionBox?.addView(Ui.ghostButton(this, "Close") { finish() })
    }

    private fun showUpToDate() {
        clearBoxes()
        val box = stateBox ?: return
        val row = Ui.row(this)
        row.gravity = Gravity.CENTER
        val badge = FrameLayout(this)
        badge.background = Ui.circle(Ui.GREEN)
        val ic = Ui.icon(this, R.drawable.ic_check, Color.WHITE, 30)
        ic.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 30), Ui.dp(this, 30), Gravity.CENTER)
        badge.addView(ic)
        row.addView(badge, LinearLayout.LayoutParams(Ui.dp(this, 56), Ui.dp(this, 56)))
        box.addView(row)
        val t = Ui.text(this, "You're up to date", 18f, Ui.TEXT, true)
        t.gravity = Gravity.CENTER
        t.setPadding(0, Ui.dp(this, 12), 0, 0)
        box.addView(t)
        val s = Ui.muted(this, "You have the newest version.", 14f)
        s.gravity = Gravity.CENTER
        box.addView(s)
        val ab = actionBox ?: return
        ab.addView(Ui.ghostButton(this, "Check again") { runCheck() })
        ab.addView(Ui.button(this, "Close") { finish() })
    }

    private fun showAvailable(r: Update.CheckResult.Available) {
        available = r
        clearBoxes()
        val box = stateBox ?: return
        box.addView(Ui.text(this, "Version " + r.versionName + " is ready", 19f, Ui.TEXT, true))
        if (r.sizeBytes > 0) {
            val sz = Ui.muted(this, "Download size: " + String.format(Locale.US, "%.1f MB", r.sizeBytes / 1048576.0), 13.5f)
            sz.setPadding(0, Ui.dp(this, 4), 0, 0)
            box.addView(sz)
        }
        if (r.notes.isNotBlank()) {
            box.addView(Ui.section(this, "What's new"))
            for (line in r.notes.lines()) {
                val s = line.trim().removePrefix("-").trim()
                if (s.isEmpty()) continue
                val brow = Ui.row(this)
                val b = Ui.text(this, "•", 15f, Ui.GREEN, true)
                b.setPadding(0, 0, Ui.dp(this, 8), 0)
                brow.addView(b)
                brow.addView(Ui.text(this, s, 14.5f, Ui.TEXT), Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
                brow.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2))
                box.addView(brow)
            }
        }
        val ab = actionBox ?: return
        ab.addView(Ui.button(this, "Update now") { startDownloadOrInstall() })
        ab.addView(Ui.ghostButton(this, "Later") { finish() })
    }

    private fun showDownloading(pct: Int) {
        clearBoxes()
        val box = stateBox ?: return
        box.addView(Ui.text(this, if (pct >= 0) "Downloading… $pct%" else "Downloading…", 16f, Ui.TEXT, true))
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        pb.max = 100
        pb.isIndeterminate = pct < 0
        if (pct >= 0) pb.progress = pct
        pb.progressTintList = ColorStateList.valueOf(Ui.GREEN)
        pb.indeterminateTintList = ColorStateList.valueOf(Ui.GREEN)
        pb.layoutParams = Ui.matchWrap(Ui.dp(this, 14), Ui.dp(this, 6))
        box.addView(pb)
        box.addView(Ui.muted(this, "The install screen opens when the download finishes.", 13.5f))
        actionBox?.addView(Ui.ghostButton(this, "Close") { finish() })
    }

    private fun showPermissionNote() {
        clearBoxes()
        val box = stateBox ?: return
        box.addView(Ui.text(this, "One more step", 17f, Ui.TEXT, true))
        val body = Ui.text(this, "Android needs you to allow installs from Dispatch. Allow it on the settings screen that just opened, then come back and tap Update now again — your download is already saved.", 14.5f, Ui.MUTED)
        body.setPadding(0, Ui.dp(this, 6), 0, 0)
        box.addView(body)
        val ab = actionBox ?: return
        ab.addView(Ui.button(this, "Update now") { startDownloadOrInstall() })
        ab.addView(Ui.ghostButton(this, "Later") { finish() })
    }

    private fun showError() {
        clearBoxes()
        val box = stateBox ?: return
        box.addView(Ui.text(this, "Couldn't check — no connection. Try again.", 15.5f, Ui.TEXT))
        val ab = actionBox ?: return
        ab.addView(Ui.button(this, "Try again") { runCheck() })
        ab.addView(Ui.ghostButton(this, "Close") { finish() })
    }

    // ================= download + install =================
    private fun startDownloadOrInstall() {
        val f = downloadedApk
        if (f != null && f.exists()) {
            doInstall(f)
        } else if (!downloading) {
            downloading = true
            showDownloading(-1)
            Update.download(this,
                onProgress = { pct -> if (!closed && !isFinishing) showDownloading(pct) },
                onDone = { file ->
                    downloading = false
                    if (!closed && !isFinishing) {
                        if (file != null) {
                            downloadedApk = file
                            doInstall(file)
                        } else {
                            showError()
                        }
                    }
                })
        }
    }

    private fun doInstall(f: File) {
        if (Update.install(this, f)) {
            finish()
        } else {
            showPermissionNote()
        }
    }
}
