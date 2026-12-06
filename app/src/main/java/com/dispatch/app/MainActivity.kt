package com.dispatch.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import android.widget.AdapterView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Dispatch — one app for both roles.
 *
 * v0.3.0: full design pass (design system in Ui.kt) — branded sign-in,
 * bottom navigation (dispatcher: Calls / Talk / Listen / Units; unit:
 * Calls / Talk / Listen), call cards with colour-coded status chips, a real
 * create-call form, unit cards with radio + last location, the Talk channel
 * with a big hold-to-talk button, and the new Listen (scanner) screen.
 * All backend calls, the voice protocol and the self-update flow are
 * unchanged from v0.2.0.
 *
 * v0.4.0: console parity — a More tab (both roles) leading to the Map
 * (dispatcher: units + open calls, Leaflet/OSM in a WebView), Messages
 * (the console's per-unit threads for dispatchers; unit ↔ dispatch for
 * units), History (dispatcher: GET /api/history) and Settings (mode +
 * call types, editable by the owner through POST /api/settings). A
 * two-tone alert + card highlight fire for genuinely new calls, and
 * Listen gains the console's channel activity lights.
 */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var poller: Runnable? = null

    // ---- shared state (from the 8s /api/state poll) ----
    private var stateUnits = JSONArray()
    private var stateCalls = JSONArray()
    private var stateRadios = JSONArray()
    private var callTypes: List<String> = listOf("General")
    private var isOwner = false
    private var myStatus = ""
    private var statePeers = JSONArray()
    private var stateMode = "dispatch"

    // ---- shell ----
    private var contentFrame: FrameLayout? = null
    private val tabViews = HashMap<String, View>()
    private val navCells = HashMap<String, LinearLayout>()
    private var currentTab = ""

    // ---- talk ----
    private var voice: VoiceClient? = null
    private var talkBuilt = false
    private var talkWho: TextView? = null
    private var talkPeersBox: LinearLayout? = null
    private var talkPtt: Button? = null
    private var talkGateway: Button? = null
    private var gatewayOn = false
    private var gatewayRecorder: GatewayRecorder? = null
    private var recToggleBtn: Button? = null
    private var recOn = true
    private var recIndicator: TextView? = null

    // ---- recordings ----
    private var recBox: LinearLayout? = null
    private var recStatus: TextView? = null
    private var recListData = JSONArray()
    private var recPlayer: android.media.MediaPlayer? = null
    private var recPlayingId = -1
    private val recHttp = okhttp3.OkHttpClient()

    // ---- dispatcher calls tab ----
    private var dispCallsBox: LinearLayout? = null
    private var createCard: LinearLayout? = null
    private var typeSpinner: Spinner? = null
    private var assignSpinner: Spinner? = null
    private var prioritySpinner: Spinner? = null
    private var formSig = ""
    private var assignIds: List<Int> = listOf(-1)

    // ---- dispatcher units tab ----
    private var unitsBox: LinearLayout? = null

    // ---- unit calls tab ----
    private val unitSegBtns = HashMap<String, Button>()
    private var unitCallsBox: LinearLayout? = null
    private var groupTitle: TextView? = null
    private var groupBox: LinearLayout? = null

    // ---- listen tab ----
    private var listenPlayer: ListenPlayer? = null
    private var listenBuilt = false
    private var listenScroll: ScrollView? = null
    private var listenStatus: TextView? = null
    private var listenListBox: LinearLayout? = null
    private var listenLiveBtn: Button? = null
    private var listenRealBtn: Button? = null
    private var listenRealCap: TextView? = null
    private val channelBtns = HashMap<String, Button>()
    private val channelDots = HashMap<String, View>()
    private val blinkKeys = HashSet<String>()
    private var blinkPhase = false
    private val blinkTicker = object : Runnable {
        override fun run() {
            blinkPhase = !blinkPhase
            paintBlinkDots()
            if (blinkKeys.isNotEmpty()) handler.postDelayed(this, 550)
        }
    }

    // ---- messages (accumulated from the state poll, console-style cursor) ----
    private var stateMessages = JSONArray()
    private var lastMsgId = 0
    private var myId = -1

    // ---- new-call alert ----
    private var alertBaselineDone = false
    private val alertedCallIds = HashSet<Int>()
    private val newCallIds = HashSet<Int>()       // highlighted until Calls is opened

    // ---- more tab + map / messages / history / settings ----
    private var moreBox: LinearLayout? = null
    private var mapWeb: WebView? = null
    private var mapInfo: TextView? = null
    private var mapSig = ""
    private val geoCache = HashMap<String, DoubleArray?>()
    private val geoInFlight = HashSet<String>()
    private var msgThreadBox: LinearLayout? = null
    private var msgSpinnerCard: LinearLayout? = null
    private var msgInput: EditText? = null
    private var msgUnitIds: List<Int> = emptyList()
    private var msgSelectedUnit = -1
    private var msgSpinnerSig = ""
    private var histBox: LinearLayout? = null
    private var settingsBox: LinearLayout? = null
    private var settingsSig = ""
    private var settingsModeSel: String? = null
    private val settingsModeBtns = HashMap<String, Button>()
    private var settingsTypesField: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Update.check(this)
        if (Api.token(this).isEmpty()) showLogin() else showHome()
    }
    override fun onDestroy() {
        poller?.let { handler.removeCallbacks(it) }
        handler.removeCallbacks(blinkTicker)
        voice?.disconnect()
        listenPlayer?.release()
        super.onDestroy()
    }
    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 9 && res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) {
            voice?.connect()
        }
    }

    // ================= sign-in =================
    private fun showLogin() {
        var role = "unit"
        val sc = ScrollView(this)
        sc.setBackgroundColor(Ui.BG)
        val col = Ui.col(this)
        col.setPadding(Ui.dp(this, 22), Ui.dp(this, 30), Ui.dp(this, 22), Ui.dp(this, 22))
        sc.addView(col)
        setContentView(sc)

        // brand: red circle with the radio icon
        val badgeRow = Ui.row(this)
        badgeRow.gravity = Gravity.CENTER
        val badge = FrameLayout(this)
        badge.background = Ui.circle(Ui.RED)
        val bIcon = Ui.icon(this, R.drawable.ic_radio, Color.WHITE, 38)
        bIcon.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 38), Ui.dp(this, 38), Gravity.CENTER)
        badge.addView(bIcon)
        badgeRow.addView(badge, LinearLayout.LayoutParams(Ui.dp(this, 74), Ui.dp(this, 74)))
        col.addView(badgeRow)
        val name = Ui.text(this, "DISPATCH", 28f, Ui.TEXT, true)
        name.gravity = Gravity.CENTER
        name.setPadding(0, Ui.dp(this, 12), 0, 0)
        col.addView(name)
        val sub = Ui.muted(this, "Sign in to your dispatch system", 14f)
        sub.gravity = Gravity.CENTER
        col.addView(sub)
        col.addView(Ui.spacer(this, 22))

        // role segmented control
        val segRow = Ui.row(this)
        segRow.background = Ui.rounded(this, Ui.SURFACE2, 12, Ui.STROKE)
        segRow.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4))
        val bUnit = Ui.segment(this, "Unit") {}
        val bDisp = Ui.segment(this, "Dispatcher") {}
        segRow.addView(bUnit, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        segRow.addView(bDisp, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        col.addView(segRow)
        col.addView(Ui.spacer(this, 14))

        val formCard = Ui.card(this)
        col.addView(formCard)
        val f1 = Ui.labelledField(this, formCard, "Name / Callsign", "e.g. U1")
        val f2 = Ui.labelledField(this, formCard, "PIN / Password", "Your PIN", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        val err = Ui.text(this, "", 13.5f, Ui.RED)
        err.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2))
        col.addView(err)
        fun paintRole() {
            Ui.paintSegment(this, bUnit, role == "unit", Ui.GREEN)
            Ui.paintSegment(this, bDisp, role == "dispatch", Ui.GREEN)
            f1.hint = if (role == "unit") "e.g. U1" else "Dispatcher name"
            f2.hint = if (role == "unit") "Your PIN" else "Your password"
            f2.inputType = if (role == "unit") InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                           else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        bUnit.setOnClickListener { role = "unit"; paintRole() }
        bDisp.setOnClickListener { role = "dispatch"; paintRole() }
        col.addView(Ui.button(this, "Sign in") {
            val path = if (role == "unit") "/api/unit/login" else "/api/dispatch/login"
            val body = if (role == "unit") JSONObject().put("callsign", f1.text.toString().trim()).put("pin", f2.text.toString())
                       else JSONObject().put("name", f1.text.toString().trim()).put("password", f2.text.toString())
            Api.call(this, "POST", path, body) { code, j ->
                runOnUiThread {
                    if (code == 200 && j.has("token")) {
                        Api.save(this, j.getString("token"), role, j.optString("callsign", j.optString("name", "")))
                        if (role == "unit") ensureLocationPermission()
                        showHome()
                    } else err.text = j.optString("error", "Sign-in failed")
                }
            }
        })
        paintRole()
        val ver = Ui.text(this, "Version " + (packageManager.getPackageInfo(packageName, 0).versionName ?: "") + " · Check for updates", 13f, Ui.MUTED)
        ver.gravity = Gravity.CENTER
        ver.minHeight = Ui.dp(this, 48)
        ver.setPadding(0, Ui.dp(this, 14), 0, 0)
        ver.setOnClickListener { UpdateActivity.open(this) }
        col.addView(ver)
    }

    private fun ensureLocationPermission() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS), 7)
    }
    private fun ensureMicPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 9)
    }

    // ================= shell =================
    private fun showHome() {
        val isDisp = Api.role(this) == "dispatch"
        tabViews.clear(); navCells.clear(); currentTab = ""
        talkBuilt = false; listenBuilt = false
        dispCallsBox = null; unitsBox = null; unitCallsBox = null; groupBox = null
        unitSegBtns.clear(); channelBtns.clear(); channelDots.clear()
        blinkKeys.clear(); handler.removeCallbacks(blinkTicker)
        formSig = ""
        stateMessages = JSONArray(); lastMsgId = 0; myId = -1
        alertBaselineDone = false; alertedCallIds.clear(); newCallIds.clear()
        moreBox = null; mapWeb = null; mapInfo = null; mapSig = ""
        geoCache.clear(); geoInFlight.clear()
        msgThreadBox = null; msgSpinnerCard = null; msgInput = null
        msgUnitIds = emptyList(); msgSelectedUnit = -1; msgSpinnerSig = ""
        histBox = null; settingsBox = null; settingsSig = ""; settingsModeSel = null
        settingsModeBtns.clear(); settingsTypesField = null
        recBox = null; recStatus = null; recListData = JSONArray(); recPlayingId = -1
        gatewayRecorder?.stop(); gatewayRecorder = null; recToggleBtn = null; recIndicator = null; recOn = true

        val rootCol = Ui.col(this)
        rootCol.setBackgroundColor(Ui.BG)
        // app bar
        val bar = Ui.row(this)
        bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10))
        val dotBadge = FrameLayout(this)
        dotBadge.background = Ui.circle(Ui.RED)
        val dIcon = Ui.icon(this, R.drawable.ic_radio, Color.WHITE, 20)
        dIcon.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20), Gravity.CENTER)
        dotBadge.addView(dIcon)
        bar.addView(dotBadge, Ui.lp(Ui.dp(this, 36), Ui.dp(this, 36)))
        val titles = Ui.col(this)
        titles.addView(Ui.text(this, "Dispatch", 18f, Ui.TEXT, true))
        titles.addView(Ui.text(this, (if (isDisp) "Dispatcher · " else "Unit · ") + (Api.prefs(this).getString("label", "") ?: ""), 12f, Ui.MUTED))
        bar.addView(titles, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 10), 0, 0, 0, 1f))
        val updBtn = FrameLayout(this)
        updBtn.background = Ui.rounded(this, Ui.SURFACE2, 12, Ui.STROKE)
        val updIcon = Ui.icon(this, R.drawable.ic_update, Ui.MUTED, 24)
        updIcon.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24), Gravity.CENTER)
        updBtn.addView(updIcon)
        updBtn.setOnClickListener { UpdateActivity.open(this) }
        bar.addView(updBtn, Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48), 0, 0, Ui.dp(this, 8), 0))
        val out = Ui.smallButton(this, "Sign out", Ui.SURFACE2) { signOut() }
        out.setTextColor(Ui.MUTED)
        bar.addView(out)
        rootCol.addView(bar)
        val div = View(this); div.setBackgroundColor(Ui.STROKE)
        rootCol.addView(div, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))

        val frame = FrameLayout(this)
        contentFrame = frame
        rootCol.addView(frame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // bottom navigation
        val navDiv = View(this); navDiv.setBackgroundColor(Ui.STROKE)
        rootCol.addView(navDiv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1))
        val nav = Ui.row(this)
        nav.setBackgroundColor(Ui.SURFACE2)
        nav.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 6))
        rootCol.addView(nav)

        if (isDisp) {
            buildDispatchCallsTab(frame)
            buildUnitsTab(frame)
            buildMapTab(frame)
        } else {
            buildUnitCallsTab(frame)
        }
        buildTalkTab(frame)
        buildListenTab(frame)
        buildMessagesTab(frame)
        buildHistoryTab(frame)
        buildRecordingsTab(frame)
        buildSettingsTab(frame)
        buildMoreTab(frame)

        if (isDisp) {
            addNav(nav, "calls", R.drawable.ic_list, "Calls")
            addNav(nav, "talk", R.drawable.ic_mic, "Talk")
            addNav(nav, "listen", R.drawable.ic_radio, "Listen")
            addNav(nav, "units", R.drawable.ic_person, "Units")
            addNav(nav, "more", R.drawable.ic_more, "More")
        } else {
            addNav(nav, "calls", R.drawable.ic_list, "Calls")
            addNav(nav, "talk", R.drawable.ic_mic, "Talk")
            addNav(nav, "listen", R.drawable.ic_radio, "Listen")
            addNav(nav, "more", R.drawable.ic_more, "More")
        }
        setContentView(rootCol)
        // Connect the voice channel right away (as v0.2 did) so presence and
        // ring-all reach this phone even before the Talk tab is first opened;
        // the Talk views themselves are still built lazily and the listener
        // only touches them through null-safe references.
        if (voice == null) {
            ensureMicPermission()
            voice = VoiceClient(this, Api.token(this), isDisp, makeVoiceListener())
            voice?.connect()
        }
        showTab("calls")
        startStatePolling()
    }

    private fun makeVoiceListener(): VoiceClient.Listener = object : VoiceClient.Listener {
        override fun onStatus(text: String) {
            runOnUiThread { talkWho?.text = text; paintTalk() }
        }
        override fun onPeers(peers: List<VoiceClient.Peer>, talkerId: String?) {
            runOnUiThread { renderPeers(peers, talkerId); paintTalk() }
        }
        override fun onRing(from: String) {
            runOnUiThread { talkWho?.text = from + " is ringing ALL units — announcement coming." }
        }
    }

    private fun addNav(nav: LinearLayout, key: String, iconRes: Int, label: String) {
        val cell = Ui.col(this)
        cell.gravity = Gravity.CENTER
        cell.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7))
        val iv = Ui.icon(this, iconRes, Ui.MUTED, 24)
        val ivWrap = Ui.row(this); ivWrap.gravity = Gravity.CENTER; ivWrap.addView(iv)
        cell.addView(ivWrap)
        val lab = Ui.text(this, label, 11.5f, Ui.MUTED, true)
        lab.gravity = Gravity.CENTER
        cell.addView(lab)
        cell.setOnClickListener { showTab(key) }
        nav.addView(cell, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        navCells[key] = cell
        cell.tag = iconRes
    }

    private fun paintNav() {
        // The More sub-screens (map / messages / history / settings) light
        // up the More cell — they have no bottom-nav cell of their own.
        val subScreen = currentTab == "map" || currentTab == "messages" ||
            currentTab == "history" || currentTab == "recordings" || currentTab == "settings"
        for ((key, cell) in navCells) {
            val on = key == currentTab || (subScreen && key == "more")
            val color = if (on) Ui.GREEN else Ui.MUTED
            val iv = (cell.getChildAt(0) as LinearLayout).getChildAt(0) as android.widget.ImageView
            iv.setColorFilter(color)
            (cell.getChildAt(1) as TextView).setTextColor(color)
            cell.background = if (on) Ui.rounded(this, Ui.SURFACE, 12) else null
        }
    }

    private fun showTab(key: String) {
        if (currentTab == "listen" && key != "listen") {
            listenPlayer?.onHide()
            listenPlayer?.stopWatcher()
        }
        currentTab = key
        for ((k, v) in tabViews) v.visibility = if (k == key) View.VISIBLE else View.GONE
        paintNav()
        if (key == "talk") buildTalkOnce()
        if (key == "listen") { buildListenOnce(); listenPlayer?.onShow(); listenPlayer?.startWatcher() }
        if (key == "calls") {
            // Opening Calls acknowledges the new-call highlights.
            if (newCallIds.isNotEmpty()) newCallIds.clear()
            renderFromState()
        }
        if (key == "units") renderFromState()
        if (key == "more") renderMore()
        if (key == "map") renderMap()
        if (key == "messages") renderMessages()
        if (key == "history") loadHistory()
        if (key == "recordings") loadRecordings()
        if (key == "settings") renderSettings()
    }

    private fun tabScroll(key: String, frame: FrameLayout, build: (LinearLayout) -> Unit): ScrollView {
        val sc = ScrollView(this)
        sc.setBackgroundColor(Ui.BG)
        val col = Ui.col(this)
        col.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 16), Ui.dp(this, 20))
        sc.addView(col)
        sc.visibility = View.GONE
        frame.addView(sc, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        tabViews[key] = sc
        build(col)
        return sc
    }

    private fun signOut() {
        try { stopService(Intent(this, LocationService::class.java)) } catch (e: Exception) {}
        voice?.disconnect(); voice = null
        listenPlayer?.release(); listenPlayer = null
        gatewayRecorder?.stop(); gatewayRecorder = null
        try { recPlayer?.release() } catch (e: Exception) {}
        recPlayer = null; recPlayingId = -1
        blinkKeys.clear(); handler.removeCallbacks(blinkTicker)
        Api.clear(this)
        poller?.let { handler.removeCallbacks(it) }
        showLogin()
    }

    // ================= state polling =================
    private fun startStatePolling() {
        poller?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                refreshState()
                handler.postDelayed(this, 8000)
            }
        }
        poller = r; handler.post(r)
    }

    /** One state fetch, on demand (also used right after sending a message). */
    private fun refreshState() {
        Api.call(this, "GET", "/api/state?since=" + lastMsgId) { code, j ->
            if (code == 200) runOnUiThread { applyState(j) }
        }
    }

    private fun applyState(j: JSONObject) {
        stateUnits = j.optJSONArray("units") ?: JSONArray()
        stateCalls = j.optJSONArray("calls") ?: JSONArray()
        stateRadios = j.optJSONArray("radios") ?: JSONArray()
        val ct = j.optJSONArray("call_types")
        if (ct != null && ct.length() > 0) callTypes = List(ct.length()) { ct.optString(it) }
        isOwner = j.optBoolean("isOwner", false)
        statePeers = j.optJSONArray("peers") ?: JSONArray()
        stateMode = j.optString("mode", "dispatch")
        val me = j.optJSONObject("me")
        if (me != null) {
            myStatus = me.optString("status", myStatus)
            myId = me.optInt("id", myId)
        }
        // Messages arrive by cursor (id > since), exactly like the console:
        // accumulate them and advance the cursor to the highest id seen.
        val msgs = j.optJSONArray("messages")
        if (msgs != null) {
            for (i in 0 until msgs.length()) {
                val m = msgs.getJSONObject(i)
                stateMessages.put(m)
                val id = m.optInt("id")
                if (id > lastMsgId) lastMsgId = id
            }
        }
        detectNewCalls(stateCalls)
        renderFromState()
    }

    /**
     * New-call alert: the FIRST successful poll is the baseline (nothing
     * alerts for calls already there). After that, a call id appearing for
     * the first time alerts ONCE — the two-tone AlertTone plus a highlight
     * that lasts until the Calls screen is opened. A dispatcher never
     * alerts for calls he created himself; for a unit, every call in its
     * list is assigned to it, so any new id is a new assignment.
     */
    private fun detectNewCalls(calls: JSONArray) {
        val isDisp = Api.role(this) == "dispatch"
        for (i in 0 until calls.length()) {
            val c = calls.getJSONObject(i)
            val st = c.optString("status")
            if (st == "done" || st == "cancelled") continue
            val id = c.optInt("id")
            if (alertedCallIds.contains(id)) continue
            alertedCallIds.add(id)
            if (!alertBaselineDone) continue
            val mine = isDisp && myId > 0 && c.optInt("created_by", -1) == myId
            if (!mine) {
                newCallIds.add(id)
                AlertTone.play(this)
            }
        }
        alertBaselineDone = true
    }

    private fun renderFromState() {
        if (Api.role(this) == "dispatch") {
            renderDispatchCalls()
            renderUnits()
            refreshFormSpinners()
            createCard?.visibility = if (isOwner) View.VISIBLE else View.GONE
        } else {
            renderUnitHome()
        }
        // Keep the More sub-screens live while they are the visible tab
        // (each render is guarded: map by marker signature, settings by a
        // content signature, messages rebuild only the thread).
        if (currentTab == "messages") renderMessages()
        if (currentTab == "settings") renderSettings()
        if (currentTab == "map") renderMap()
    }

    // ---- small shared helpers ----
    private fun fmtClock(epochSec: Long): String =
        SimpleDateFormat("h:mm a", Locale.US).format(Date(epochSec * 1000))

    private fun agoText(epochSec: Long): String {
        if (epochSec <= 0) return "never"
        val diff = System.currentTimeMillis() / 1000 - epochSec
        return when {
            diff < 90 -> "just now"
            diff < 3600 -> (diff / 60).toString() + " min ago"
            diff < 86400 -> fmtClock(epochSec)
            else -> (diff / 86400).toString() + "d ago"
        }
    }

    private fun unitLabel(id: Int): String {
        for (i in 0 until stateUnits.length()) {
            val u = stateUnits.getJSONObject(i)
            if (u.getInt("id") == id) return u.optString("callsign")
        }
        return "?"
    }
    private fun unitById(id: Int): JSONObject? {
        for (i in 0 until stateUnits.length()) {
            val u = stateUnits.getJSONObject(i)
            if (u.getInt("id") == id) return u
        }
        return null
    }
    private fun radioLabelFor(unitId: Int): String? {
        for (i in 0 until stateRadios.length()) {
            val r = stateRadios.getJSONObject(i)
            if (!r.isNull("unit_id") && r.getInt("unit_id") == unitId) {
                val m = r.optString("model")
                return r.optString("label") + if (m.isNotEmpty()) " · " + m else ""
            }
        }
        return null
    }

    private fun iconDrawable(res: Int, color: Int): Drawable? {
        val d = getDrawable(res)
        d?.setTint(color)
        return d
    }

    private fun darkSpinner(items: List<String>): ArrayAdapter<String> {
        val ad = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Ui.TEXT); v.textSize = 15f
                v.setPadding(Ui.dp(this@MainActivity, 6), Ui.dp(this@MainActivity, 12), Ui.dp(this@MainActivity, 6), Ui.dp(this@MainActivity, 12))
                return v
            }
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getDropDownView(position, convertView, parent) as TextView
                v.setTextColor(Ui.TEXT); v.setBackgroundColor(Ui.SURFACE); v.textSize = 15f
                v.setPadding(Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 13), Ui.dp(this@MainActivity, 16), Ui.dp(this@MainActivity, 13))
                return v
            }
        }
        ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        return ad
    }
    private fun styleSpinner(sp: Spinner) {
        sp.background = Ui.rounded(this, Ui.SURFACE2, 10, Ui.STROKE)
        sp.minimumHeight = Ui.dp(this, 52)
        sp.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0)
        sp.layoutParams = Ui.matchWrap(0, Ui.dp(this, 10))
    }

    // ================= dispatcher: Calls tab =================
    private fun buildDispatchCallsTab(frame: FrameLayout) {
        tabScroll("calls", frame) { col ->
            val create = Ui.card(this)
            create.visibility = View.GONE   // shown by the state poll for the owner only
            createCard = create
            val head = Ui.row(this)
            head.addView(Ui.icon(this, R.drawable.ic_phone, Ui.GREEN, 22))
            val ht = Ui.text(this, "New call", 17f, Ui.TEXT, true)
            ht.setPadding(Ui.dp(this, 8), 0, 0, 0)
            head.addView(ht)
            create.addView(head)
            val typeLab = Ui.text(this, "Type", 13f, Ui.MUTED, true)
            typeLab.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 4))
            create.addView(typeLab)
            val tsp = Spinner(this); styleSpinner(tsp); typeSpinner = tsp
            create.addView(tsp)
            val addr = Ui.labelledField(this, create, "Address", "Street address")
            val caller = Ui.labelledField(this, create, "Caller name", "Who is calling")
            val phone = Ui.labelledField(this, create, "Caller phone", "Phone number", InputType.TYPE_CLASS_PHONE)
            val det = Ui.labelledField(this, create, "Details", "What is happening")
            val priLab = Ui.text(this, "Priority", 13f, Ui.MUTED, true)
            priLab.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4))
            create.addView(priLab)
            val psp = Spinner(this); styleSpinner(psp); prioritySpinner = psp
            psp.adapter = darkSpinner(listOf("Normal", "Urgent", "Low"))
            create.addView(psp)
            val asgLab = Ui.text(this, "Assign to", 13f, Ui.MUTED, true)
            asgLab.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4))
            create.addView(asgLab)
            val asp = Spinner(this); styleSpinner(asp); assignSpinner = asp
            create.addView(asp)
            val formErr = Ui.text(this, "", 13.5f, Ui.RED)
            create.addView(formErr)
            create.addView(Ui.button(this, "Create call") {
                if (addr.text.toString().trim().isEmpty()) { formErr.text = "An address is needed."; return@button }
                formErr.text = ""
                val pri = when (psp.selectedItemPosition) { 1 -> 1; 2 -> 3; else -> 2 }
                val b = JSONObject()
                    .put("caller_name", caller.text.toString())
                    .put("caller_phone", phone.text.toString())
                    .put("address", addr.text.toString())
                    .put("details", det.text.toString())
                    .put("type", tsp.selectedItem?.toString() ?: "General")
                    .put("priority", pri)
                val assignTo = assignIds.getOrNull(asp.selectedItemPosition) ?: -1
                Api.call(this, "POST", "/api/calls", b) { code, j ->
                    runOnUiThread {
                        if (code == 200 && j.has("id")) {
                            if (assignTo > 0) {
                                Api.call(this, "POST", "/api/calls/" + j.getInt("id") + "/assign", JSONObject().put("unit_id", assignTo)) { _, _ -> }
                            }
                            addr.text.clear(); caller.text.clear(); phone.text.clear(); det.text.clear()
                            formErr.setTextColor(Ui.GREEN)
                            formErr.text = "Call created."
                        } else {
                            formErr.setTextColor(Ui.RED)
                            formErr.text = j.optString("error", "Could not create the call")
                        }
                    }
                }
            })
            col.addView(create)
            col.addView(Ui.section(this, "Calls"))
            val box = Ui.col(this)
            dispCallsBox = box
            col.addView(box)
        }
    }

    private fun refreshFormSpinners() {
        val unitNames = ArrayList<String>()
        val ids = ArrayList<Int>()
        unitNames.add("Unassigned"); ids.add(-1)
        for (i in 0 until stateUnits.length()) {
            val u = stateUnits.getJSONObject(i)
            unitNames.add(u.optString("callsign") + " — " + u.optString("name"))
            ids.add(u.getInt("id"))
        }
        val sig = callTypes.joinToString(",") + "|" + unitNames.joinToString(",")
        if (sig == formSig) return
        formSig = sig
        val tPos = typeSpinner?.selectedItemPosition ?: 0
        typeSpinner?.adapter = darkSpinner(callTypes)
        if (tPos in callTypes.indices) typeSpinner?.setSelection(tPos)
        val aPos = assignSpinner?.selectedItemPosition ?: 0
        assignIds = ids
        assignSpinner?.adapter = darkSpinner(unitNames)
        if (aPos in unitNames.indices) assignSpinner?.setSelection(aPos)
    }

    private fun renderDispatchCalls() {
        val box = dispCallsBox ?: return
        box.removeAllViews()
        var any = false
        for (i in 0 until stateCalls.length()) {
            val c = stateCalls.getJSONObject(i)
            val st = c.optString("status")
            if (st == "done" || st == "cancelled") continue
            any = true
            box.addView(dispatchCallCard(c))
        }
        if (!any) box.addView(Ui.muted(this, "No active calls."))
    }

    private fun dispatchCallCard(c: JSONObject): LinearLayout {
        val card = Ui.card(this)
        val st = c.optString("status")
        val head = Ui.row(this)
        val title = Ui.text(this, c.optString("type", "General"), 16.5f, Ui.TEXT, true)
        head.addView(title, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        if (newCallIds.contains(c.optInt("id"))) {
            card.background = Ui.rounded(this, Ui.SURFACE, 14, Ui.AMBER)
            head.addView(Ui.chip(this, "NEW", Ui.RED),
                Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, Ui.dp(this, 6), 0))
        }
        if (c.optInt("priority", 2) == 1) {
            val urg = Ui.chip(this, "URGENT", Ui.RED)
            head.addView(urg, Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, Ui.dp(this, 6), 0))
        }
        head.addView(Ui.chip(this, Ui.statusLabel(st), Ui.statusColor(st)))
        card.addView(head)
        val addr = Ui.text(this, c.optString("address").ifEmpty { "—" }, 15f)
        addr.setPadding(0, Ui.dp(this, 5), 0, 0)
        card.addView(addr)
        if (c.optString("details").isNotEmpty()) {
            val d = Ui.text(this, c.optString("details"), 13.5f, Ui.MUTED)
            d.setPadding(0, Ui.dp(this, 2), 0, 0)
            card.addView(d)
        }
        val meta = StringBuilder()
        meta.append("#").append(c.getInt("id")).append(" · ").append(fmtClock(c.optLong("created_at")))
        if (c.optString("caller_name").isNotEmpty()) meta.append(" · ").append(c.optString("caller_name"))
        if (c.optString("caller_phone").isNotEmpty()) meta.append(" · ").append(c.optString("caller_phone"))
        val assigned = if (c.has("assigned_unit_id") && !c.isNull("assigned_unit_id")) {
            val u = unitById(c.getInt("assigned_unit_id"))
            "Unit " + unitLabel(c.getInt("assigned_unit_id")) + if (u != null) " — " + u.optString("name") else ""
        } else "Unassigned"
        val m = Ui.muted(this, meta.toString() + "\n" + assigned, 12.5f)
        m.setPadding(0, Ui.dp(this, 5), 0, 0)
        card.addView(m)
        card.setOnClickListener { callActions(c) }
        return card
    }

    private fun callActions(c: JSONObject) {
        val st = c.optString("status")
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun statusItem(label: String, to: String) {
            labels.add(label)
            actions.add { Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/status", JSONObject().put("status", to)) { _, _ -> } }
        }
        if (stateUnits.length() > 0) {
            labels.add("Assign to unit…")
            actions.add {
                val names = Array(stateUnits.length()) {
                    unitLabel(stateUnits.getJSONObject(it).getInt("id")) + " — " + stateUnits.getJSONObject(it).optString("name")
                }
                AlertDialog.Builder(this).setTitle("Assign call #" + c.getInt("id") + " to")
                    .setItems(names) { _, k ->
                        Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/assign",
                            JSONObject().put("unit_id", stateUnits.getJSONObject(k).getInt("id"))) { _, _ -> }
                    }.show()
            }
        }
        if (st == "assigned") statusItem("Mark accepted", "accepted")
        if (st == "accepted" || st == "assigned") statusItem("Mark en route", "en_route")
        if (st == "en_route" || st == "accepted") statusItem("Mark on scene", "on_scene")
        if (st == "on_scene" || st == "en_route" || st == "accepted") statusItem("Mark done", "done")
        if (c.optString("address").isNotEmpty()) {
            labels.add("Navigate to address")
            actions.add {
                val q = Uri.encode(c.optString("address"))
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")))
            }
        }
        if (c.optString("caller_phone").isNotEmpty()) {
            labels.add("Call caller")
            actions.add { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + c.optString("caller_phone")))) }
        }
        if (st != "done" && st != "cancelled") statusItem("Cancel call", "cancelled")
        val msg = StringBuilder()
        msg.append(c.optString("address"))
        if (c.optString("details").isNotEmpty()) msg.append("\n").append(c.optString("details"))
        msg.append("\nStatus: ").append(Ui.statusLabel(st))
        AlertDialog.Builder(this)
            .setTitle("Call #" + c.getInt("id") + " — " + c.optString("type", "General"))
            .setMessage(msg.toString())
            .setItems(labels.toTypedArray()) { _, which -> actions[which].invoke() }
            .setNegativeButton("Close", null)
            .show()
    }

    // ================= dispatcher: Units tab =================
    private fun buildUnitsTab(frame: FrameLayout) {
        tabScroll("units", frame) { col ->
            col.addView(Ui.text(this, "Units", 20f, Ui.TEXT, true))
            col.addView(Ui.muted(this, "Every unit, its radio and its last known location."))
            col.addView(Ui.spacer(this, 8))
            val box = Ui.col(this)
            unitsBox = box
            col.addView(box)
        }
    }

    private fun renderUnits() {
        val box = unitsBox ?: return
        box.removeAllViews()
        if (stateUnits.length() == 0) {
            box.addView(Ui.muted(this, "No units yet. Add units in the console (owner only)."))
            return
        }
        for (i in 0 until stateUnits.length()) {
            val u = stateUnits.getJSONObject(i)
            val card = Ui.card(this)
            val st = u.optString("status")
            val head = Ui.row(this)
            head.addView(Ui.dot(this, Ui.statusColor(st), 13))
            val nm = Ui.text(this, u.optString("name"), 16.5f, Ui.TEXT, true)
            nm.setPadding(Ui.dp(this, 9), 0, 0, 0)
            head.addView(nm, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
            head.addView(Ui.chip(this, Ui.statusLabel(st), Ui.statusColor(st)))
            card.addView(head)
            val line1 = Ui.muted(this, u.optString("callsign") + if (u.optString("phone").isNotEmpty()) " · " + u.optString("phone") else "", 13f)
            line1.setPadding(0, Ui.dp(this, 5), 0, 0)
            card.addView(line1)
            val radio = radioLabelFor(u.getInt("id"))
            val rl = Ui.row(this)
            rl.setPadding(0, Ui.dp(this, 6), 0, 0)
            rl.addView(Ui.icon(this, R.drawable.ic_radio, Ui.MUTED, 17))
            val rt = Ui.muted(this, radio ?: "No radio assigned", 13f)
            rt.setPadding(Ui.dp(this, 6), 0, 0, 0)
            rl.addView(rt)
            card.addView(rl)
            val ll = Ui.row(this)
            ll.setPadding(0, Ui.dp(this, 4), 0, 0)
            ll.addView(Ui.icon(this, R.drawable.ic_pin, Ui.MUTED, 17))
            val locTxt = if (u.isNull("lat")) "No location yet" else "Last location · " + agoText(u.optLong("last_seen", 0))
            val lt = Ui.muted(this, locTxt, 13f)
            lt.setPadding(Ui.dp(this, 6), 0, 0, 0)
            ll.addView(lt)
            card.addView(ll)
            if (u.optString("phone").isNotEmpty()) {
                card.addView(Ui.spacer(this, 6))
                val callBtn = Ui.smallButton(this, "Call unit", Ui.GREEN_DARK) {
                    startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + u.optString("phone"))))
                }
                callBtn.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_phone, Color.WHITE), null, null, null)
                callBtn.compoundDrawablePadding = Ui.dp(this, 8)
                card.addView(callBtn, Ui.matchWrap())
            }
            box.addView(card)
        }
    }

    // ================= unit: Calls tab =================
    private fun buildUnitCallsTab(frame: FrameLayout) {
        tabScroll("calls", frame) { col ->
            col.addView(Ui.text(this, "My status", 17f, Ui.TEXT, true))
            col.addView(Ui.spacer(this, 6))
            val segRow = Ui.row(this)
            segRow.background = Ui.rounded(this, Ui.SURFACE2, 12, Ui.STROKE)
            segRow.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4))
            fun seg(label: String, st: String, color: Int) {
                val b = Ui.segment(this, label) {
                    Api.call(this, "POST", "/api/unit/status", JSONObject().put("status", st)) { _, _ ->
                        runOnUiThread {
                            if (st == "off_duty") stopService(Intent(this, LocationService::class.java))
                            else startForegroundService(Intent(this, LocationService::class.java))
                        }
                    }
                }
                unitSegBtns[st] = b
                segRow.addView(b, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 2), 0, Ui.dp(this, 2), 0, 1f))
                Ui.paintSegment(this, b, false, color)
            }
            seg("Available", "available", Ui.GREEN)
            seg("Busy", "busy", Ui.AMBER)
            seg("Off duty", "off_duty", Ui.GREY)
            col.addView(segRow)
            col.addView(Ui.section(this, "My calls"))
            val box = Ui.col(this)
            unitCallsBox = box
            col.addView(box)
            val gt = Ui.section(this, "Group")
            gt.visibility = View.GONE
            groupTitle = gt
            col.addView(gt)
            val gb = Ui.col(this)
            groupBox = gb
            col.addView(gb)
        }
    }

    private fun paintUnitSegments() {
        val colors = mapOf("available" to Ui.GREEN, "busy" to Ui.AMBER, "off_duty" to Ui.GREY)
        for ((st, b) in unitSegBtns) Ui.paintSegment(this, b, myStatus == st, colors[st] ?: Ui.GREY)
    }

    private fun renderUnitHome() {
        paintUnitSegments()
        val box = unitCallsBox ?: return
        box.removeAllViews()
        if (stateCalls.length() == 0) box.addView(Ui.muted(this, "No active call."))
        for (i in 0 until stateCalls.length()) box.addView(unitCallCard(stateCalls.getJSONObject(i)))
        renderGroupPeers(statePeers, stateMode == "group")
    }

    private fun unitCallCard(c: JSONObject): LinearLayout {
        val card = Ui.card(this)
        val st = c.optString("status")
        val head = Ui.row(this)
        head.addView(Ui.text(this, c.optString("type", "General"), 16.5f, Ui.TEXT, true),
            Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        if (newCallIds.contains(c.optInt("id"))) {
            card.background = Ui.rounded(this, Ui.SURFACE, 14, Ui.AMBER)
            head.addView(Ui.chip(this, "NEW", Ui.RED),
                Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, Ui.dp(this, 6), 0))
        }
        if (c.optInt("priority", 2) == 1) {
            val urg = Ui.chip(this, "URGENT", Ui.RED)
            head.addView(urg, Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, Ui.dp(this, 6), 0))
        }
        head.addView(Ui.chip(this, Ui.statusLabel(st), Ui.statusColor(st)))
        card.addView(head)
        val addr = Ui.text(this, c.optString("address").ifEmpty { "—" }, 16f)
        addr.setPadding(0, Ui.dp(this, 5), 0, 0)
        card.addView(addr)
        if (c.optString("caller_name").isNotEmpty()) {
            val cl = Ui.muted(this, c.optString("caller_name") + "  " + c.optString("caller_phone"), 13f)
            cl.setPadding(0, Ui.dp(this, 3), 0, 0)
            card.addView(cl)
        }
        if (c.optString("details").isNotEmpty()) {
            val d = Ui.text(this, c.optString("details"), 13.5f, Ui.MUTED)
            d.setPadding(0, Ui.dp(this, 2), 0, 0)
            card.addView(d)
        }
        val next = when (st) {
            "assigned" -> "Accept" to "accepted"
            "accepted" -> "En route" to "en_route"
            "en_route" -> "On scene" to "on_scene"
            "on_scene" -> "Done" to "done"
            else -> null
        }
        if (next != null) {
            card.addView(Ui.spacer(this, 6))
            card.addView(Ui.button(this, next.first) {
                Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/status", JSONObject().put("status", next.second)) { _, _ -> }
            })
        }
        val navRow = Ui.row(this)
        navRow.setPadding(0, Ui.dp(this, 4), 0, 0)
        val nav = Ui.smallButton(this, "Navigate", Ui.GREEN_DARK) {
            val q = Uri.encode(c.optString("address", ""))
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")))
        }
        nav.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_pin, Color.WHITE), null, null, null)
        nav.compoundDrawablePadding = Ui.dp(this, 6)
        navRow.addView(nav, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        if (c.optString("caller_phone").isNotEmpty()) {
            val call = Ui.smallButton(this, "Call caller", Ui.GREEN_DARK) {
                startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + c.optString("caller_phone"))))
            }
            call.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_phone, Color.WHITE), null, null, null)
            call.compoundDrawablePadding = Ui.dp(this, 6)
            navRow.addView(call, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 8), 0, 0, 0, 1f))
        }
        card.addView(navRow)
        return card
    }

    private fun renderGroupPeers(peers: JSONArray, isGroup: Boolean) {
        val gt = groupTitle ?: return
        val gb = groupBox ?: return
        gt.visibility = if (isGroup) View.VISIBLE else View.GONE
        gb.removeAllViews()
        if (!isGroup) return
        for (i in 0 until peers.length()) {
            val u = peers.getJSONObject(i)
            val card = Ui.card(this)
            val r = Ui.row(this)
            r.addView(Ui.dot(this, Ui.statusColor(u.optString("status")), 12))
            val nm = Ui.text(this, u.optString("callsign") + "  " + u.optString("name"), 15.5f, Ui.TEXT, true)
            nm.setPadding(Ui.dp(this, 9), 0, 0, 0)
            r.addView(nm, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
            r.addView(Ui.muted(this, Ui.statusLabel(u.optString("status")), 13f))
            card.addView(r)
            if (u.optString("phone").isNotEmpty()) {
                card.setOnClickListener { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + u.optString("phone")))) }
            }
            gb.addView(card)
        }
    }

    // ================= Talk tab =================
    private fun buildTalkTab(frame: FrameLayout) {
        tabScroll("talk", frame) { col ->
            col.addView(Ui.text(this, "Talk channel", 20f, Ui.TEXT, true))
            col.addView(Ui.muted(this, "Everyone on the channel hears the one who holds the button."))
        }
    }

    private fun buildTalkOnce() {
        if (talkBuilt) return
        talkBuilt = true
        val sc = tabViews["talk"] as? ScrollView ?: return
        val col = sc.getChildAt(0) as LinearLayout
        val isDisp = Api.role(this) == "dispatch"

        val statusCard = Ui.card(this)
        talkWho = Ui.text(this, "Connecting to the talk channel…", 15f, Ui.TEXT)
        statusCard.addView(talkWho)
        col.addView(statusCard)

        val ptt = Ui.button(this, "HOLD TO TALK", Ui.GREEN) {}
        ptt.textSize = 19f
        ptt.minHeight = Ui.dp(this, 104)
        ptt.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_mic, Color.WHITE), null, null, null)
        ptt.compoundDrawablePadding = Ui.dp(this, 10)
        ptt.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { voice?.requestFloor(); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { voice?.releaseFloor(); true }
                else -> false
            }
        }
        talkPtt = ptt
        col.addView(ptt)

        if (isDisp) {
            val ring = Ui.button(this, "Ring all units", Ui.AMBER) { voice?.ringAll() }
            ring.setTextColor(Color.rgb(26, 20, 4))
            ring.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_bell, Color.rgb(26, 20, 4)), null, null, null)
            ring.compoundDrawablePadding = Ui.dp(this, 8)
            col.addView(ring)
            val over = Ui.ghostButton(this, "Override — take the floor") { voice?.takeFloor() }
            over.setTextColor(Ui.RED)
            col.addView(over)
            val gw = Ui.ghostButton(this, "Gateway mode: OFF") {
                gatewayOn = !gatewayOn
                voice?.setGateway(gatewayOn)
                paintTalk()
                syncGatewayRecorder()
            }
            talkGateway = gw
            col.addView(gw)
            val note = Ui.muted(this, "Gateway mode: this phone bridges one radio into the channel. Keep the phone near the radio (cable or Bluetooth) and it holds the channel open for the radio.", 12.5f)
            note.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4))
            col.addView(note)
            val recT = Ui.ghostButton(this, "Gateway recording: ON") {
                recOn = !recOn
                paintTalk()
                syncGatewayRecorder()
            }
            recToggleBtn = recT
            col.addView(recT)
            val recNote = Ui.muted(this, "While gateway mode is on, every transmission this phone hears on the radio is saved as a voice note in Recordings (More tab) — with the time and who spoke.", 12.5f)
            recNote.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4))
            col.addView(recNote)
            val ind = Ui.text(this, "", 13.5f, Ui.RED, true)
            ind.visibility = View.GONE
            recIndicator = ind
            col.addView(ind)
        }

        col.addView(Ui.section(this, "On the channel"))
        val peersCard = Ui.card(this)
        val pb = Ui.col(this)
        talkPeersBox = pb
        peersCard.addView(pb)
        col.addView(peersCard)

        if (voice == null) {
            ensureMicPermission()
            voice = VoiceClient(this, Api.token(this), isDisp, makeVoiceListener())
            voice?.connect()
        }
        paintTalk()
    }

    private fun renderPeers(peers: List<VoiceClient.Peer>, talkerId: String?) {
        val box = talkPeersBox ?: return
        box.removeAllViews()
        if (peers.isEmpty()) {
            box.addView(Ui.muted(this, "Nobody on the voice channel yet."))
            return
        }
        val me = voice?.myId()
        for (p in peers) {
            val r = Ui.row(this)
            r.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7))
            val talking = p.id == talkerId
            r.addView(Ui.dot(this, if (talking) Ui.RED else Ui.GREEN, 11))
            val nm = Ui.text(this, p.name + if (p.id == me) " (you)" else "", 15f, Ui.TEXT, talking)
            nm.setPadding(Ui.dp(this, 9), 0, 0, 0)
            r.addView(nm, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
            if (talking) r.addView(Ui.chip(this, "TALKING", Ui.RED))
            else r.addView(Ui.muted(this, if (p.role == "dispatch") "Dispatch" else "Unit", 12.5f))
            box.addView(r)
        }
    }

    private fun paintTalk() {
        val v = voice ?: return
        val me = v.myId(); val t = v.talkerId()
        talkWho?.text = when {
            t == null -> "Channel is quiet — hold the button to talk."
            t == me -> "You are talking — everyone on the channel hears you."
            else -> (v.talkerName() ?: "Someone") + " is talking…"
        }
        talkPtt?.let { b ->
            val talking = t != null && t == me
            b.background = Ui.rounded(this, if (talking) Ui.RED else Ui.GREEN, 12)
            b.text = if (talking) "YOU ARE TALKING — RELEASE TO STOP" else "HOLD TO TALK"
        }
        talkGateway?.let { b -> b.text = if (gatewayOn) "Gateway mode: ON — tap to turn off" else "Gateway mode: OFF" }
        recToggleBtn?.let { b -> b.text = if (recOn) "Gateway recording: ON" else "Gateway recording: OFF" }
    }

    /** Recording runs only while gateway mode AND the recording switch are on. */
    private fun syncGatewayRecorder() {
        val want = gatewayOn && recOn
        if (want && gatewayRecorder == null) {
            val rec = GatewayRecorder(this, Api.token(this))
            rec.listener = object : GatewayRecorder.Listener {
                override fun onCapturing(capturing: Boolean) {
                    runOnUiThread {
                        recIndicator?.visibility = if (capturing) View.VISIBLE else View.GONE
                        if (capturing) recIndicator?.text = "● RECORDING — radio transmission"
                    }
                }
                override fun onStatus(text: String) {
                    runOnUiThread { Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show() }
                }
            }
            gatewayRecorder = rec
            rec.start()
        } else if (!want && gatewayRecorder != null) {
            gatewayRecorder?.stop()
            gatewayRecorder = null
            recIndicator?.visibility = View.GONE
        }
    }

    // ================= Listen tab =================
    private fun buildListenTab(frame: FrameLayout) {
        val sc = tabScroll("listen", frame) { col ->
            col.addView(Ui.text(this, "Listen", 20f, Ui.TEXT, true))
            col.addView(Ui.muted(this, "County scanner — Fire, Police, EMS and Hatzolah. Audio comes from OpenMHz; nothing is recorded or stored here."))
        }
        listenScroll = sc
    }

    private fun buildListenOnce() {
        if (listenBuilt) return
        listenBuilt = true
        val sc = tabViews["listen"] as? ScrollView ?: return
        val col = sc.getChildAt(0) as LinearLayout
        if (listenPlayer == null) listenPlayer = ListenPlayer(this)
        val player = listenPlayer!!

        // channel picker: two rows of big chips
        val channels = listOf(
            ListenPlayer.Channel.ALL, ListenPlayer.Channel.FIRE, ListenPlayer.Channel.POLICE,
            ListenPlayer.Channel.EMS, ListenPlayer.Channel.HATZ
        )
        fun chanRow(sub: List<ListenPlayer.Channel>) {
            val r = Ui.row(this)
            r.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3))
            for (ch in sub) {
                // Each channel cell: an activity dot above the button. The
                // dot blinks amber when a NEW call lands on a channel that
                // is not selected (console parity); invisible otherwise.
                val cell = Ui.col(this)
                val dotRow = Ui.row(this)
                dotRow.gravity = Gravity.CENTER
                val dot = Ui.dot(this, Ui.AMBER, 10)
                dot.visibility = View.INVISIBLE
                dotRow.addView(dot)
                cell.addView(dotRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 14)))
                channelDots[ch.key] = dot
                val b = Ui.segment(this, ch.label) { player.selectChannel(ch); paintChannels() }
                channelBtns[ch.key] = b
                cell.addView(b, Ui.matchWrap())
                r.addView(cell, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 3), 0, Ui.dp(this, 3), 0, 1f))
            }
            col.addView(r)
        }
        chanRow(channels.subList(0, 3))
        chanRow(channels.subList(3, 5))
        col.addView(Ui.spacer(this, 6))

        // player card
        val pcard = Ui.card(this)
        listenStatus = Ui.text(this, "Pick a channel, then tap LISTEN.", 14.5f, Ui.TEXT)
        pcard.addView(listenStatus)
        val liveBtn = Ui.button(this, "LISTEN", Ui.GREEN) { player.toggleLive() }
        liveBtn.textSize = 18f
        liveBtn.minHeight = Ui.dp(this, 72)
        liveBtn.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_play, Color.WHITE), null, null, null)
        liveBtn.compoundDrawablePadding = Ui.dp(this, 8)
        listenLiveBtn = liveBtn
        pcard.addView(liveBtn)
        val almost = Ui.muted(this, "Almost live: each call plays right after it ends on the radio.", 12.5f)
        almost.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 2))
        pcard.addView(almost)
        val realBtn = Ui.ghostButton(this, "REAL LIVE — true live stream") {
            val url = player.channel.realLiveUrl
            if (url != null) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
        realBtn.setTextColor(Ui.RED)
        realBtn.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_radio, Ui.RED), null, null, null)
        realBtn.compoundDrawablePadding = Ui.dp(this, 8)
        listenRealBtn = realBtn
        pcard.addView(realBtn)
        listenRealCap = Ui.muted(this, "", 12.5f)
        pcard.addView(listenRealCap)
        col.addView(pcard)

        col.addView(Ui.section(this, "Recent calls"))
        val box = Ui.col(this)
        listenListBox = box
        col.addView(box)

        player.listener = object : ListenPlayer.Listener {
            override fun onStatus(text: String) { listenStatus?.text = text }
            override fun onCallsChanged() { renderListenList() }
            override fun onPlayingChanged() { paintListenButton(); renderListenList() }
            override fun onActivityBlink(channelKey: String, on: Boolean) {
                val wasEmpty = blinkKeys.isEmpty()
                if (on) blinkKeys.add(channelKey) else blinkKeys.remove(channelKey)
                if (blinkKeys.isEmpty()) {
                    handler.removeCallbacks(blinkTicker)
                } else if (wasEmpty) {
                    blinkPhase = true
                    handler.post(blinkTicker)
                }
                paintBlinkDots()
            }
        }
        paintChannels()
        paintListenReal()
        paintListenButton()
    }

    private fun paintChannels() {
        val player = listenPlayer ?: return
        for ((key, b) in channelBtns) {
            Ui.paintSegment(this, b, player.channel.key == key, Ui.GREEN)
        }
        paintListenReal()
    }

    /** Amber blink for channels in [blinkKeys]; steady invisible otherwise. */
    private fun paintBlinkDots() {
        for ((key, dot) in channelDots) {
            val active = blinkKeys.contains(key)
            dot.visibility = if (active) View.VISIBLE else View.INVISIBLE
            dot.alpha = if (!active || blinkPhase) 1f else 0.2f
        }
    }

    private fun paintListenReal() {
        val player = listenPlayer ?: return
        val btn = listenRealBtn ?: return
        val cap = listenRealCap ?: return
        when (player.channel) {
            ListenPlayer.Channel.FIRE -> {
                btn.visibility = View.VISIBLE
                cap.text = "Orange County Fire — Broadcastify's own live player, truly in the moment (it starts with a short ad)."
            }
            ListenPlayer.Channel.EMS -> {
                btn.visibility = View.VISIBLE
                cap.text = "Orange County EMS — Broadcastify's own live player, truly in the moment (it starts with a short ad)."
            }
            ListenPlayer.Channel.POLICE -> {
                btn.visibility = View.VISIBLE
                cap.text = "No separate police stream (mostly encrypted) — REAL LIVE opens the page listing every live county feed."
            }
            ListenPlayer.Channel.ALL -> {
                btn.visibility = View.VISIBLE
                cap.text = "Every live county feed — Broadcastify's county page."
            }
            ListenPlayer.Channel.HATZ -> {
                btn.visibility = View.GONE
                cap.text = "Hatzolah has no internet live stream — Kiryas Joel Hatzolah is radio-only (155.955). This channel plays each NYC Hatzolah call right after it ends."
            }
        }
    }

    private fun paintListenButton() {
        val player = listenPlayer ?: return
        val b = listenLiveBtn ?: return
        if (player.live) {
            b.background = Ui.rounded(this, Ui.RED, 12)
            b.text = "ON AIR — TAP TO STOP"
            b.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_stop, Color.WHITE), null, null, null)
        } else {
            b.background = Ui.rounded(this, Ui.GREEN, 12)
            b.text = "LISTEN"
            b.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_play, Color.WHITE), null, null, null)
        }
    }

    private fun renderListenList() {
        val player = listenPlayer ?: return
        val box = listenListBox ?: return
        val scrollY = listenScroll?.scrollY ?: 0
        box.removeAllViews()
        if (player.calls.isEmpty()) {
            box.addView(Ui.muted(this, "No calls yet on this channel — press LISTEN and new calls will appear here."))
            return
        }
        val countLine = Ui.muted(this, player.calls.size.toString() + " calls since you started listening", 12.5f)
        countLine.setPadding(0, 0, 0, Ui.dp(this, 8))
        box.addView(countLine)
        for (c in player.calls) {
            val rowCard = Ui.card(this)
            val r = Ui.row(this)
            val isThis = player.playing?.id == c.id
            val sounding = isThis && player.isPlayingAudio
            val playBtn = Ui.icon(this, if (sounding) R.drawable.ic_stop else R.drawable.ic_play,
                if (isThis) Ui.RED else Ui.GREEN, 26)
            val playWrap = FrameLayout(this)
            playWrap.background = Ui.circle(if (isThis) Ui.RED_DARK else Ui.SURFACE2)
            playBtn.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26), Gravity.CENTER)
            playWrap.addView(playBtn)
            r.addView(playWrap, Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48)))
            val texts = Ui.col(this)
            val line1 = Ui.row(this)
            if (player.channel == ListenPlayer.Channel.ALL) {
                val tag = Ui.chip(this, ListenPlayer.Channel.labelOf(c.ch).uppercase(Locale.US), Ui.SURFACE2, Ui.MUTED)
                line1.addView(tag, Ui.lp(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT, 0, 0, Ui.dp(this, 7), 0))
            }
            line1.addView(Ui.text(this, player.tgName(c), 15f, if (isThis) Ui.RED else Ui.TEXT, true))
            texts.addView(line1)
            val meta = StringBuilder()
            meta.append(ListenPlayer.fmtTime(c.timeMs))
            if (c.units.isNotEmpty()) meta.append(" · ").append(c.units.joinToString(" · "))
            meta.append(" · ").append(c.lenSec).append("s")
            val m = Ui.muted(this, meta.toString(), 12.5f)
            m.setPadding(0, Ui.dp(this, 3), 0, 0)
            texts.addView(m)
            r.addView(texts, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 10), 0, 0, 0, 1f))
            val share = Ui.icon(this, R.drawable.ic_share, Ui.MUTED, 22)
            val shareWrap = FrameLayout(this)
            share.layoutParams = FrameLayout.LayoutParams(Ui.dp(this, 22), Ui.dp(this, 22), Gravity.CENTER)
            shareWrap.addView(share)
            shareWrap.minimumWidth = Ui.dp(this, 48)
            shareWrap.minimumHeight = Ui.dp(this, 48)
            shareWrap.setOnClickListener {
                // Share the RECORDING ITSELF as a voice note — never a link.
                if (!shareWrap.isEnabled) return@setOnClickListener
                shareWrap.isEnabled = false
                shareWrap.alpha = 0.35f
                Toast.makeText(this, "Preparing recording…", Toast.LENGTH_SHORT).show()
                player.downloadForShare(c) { f ->
                    shareWrap.isEnabled = true
                    shareWrap.alpha = 1f
                    if (f == null) {
                        Toast.makeText(this, "Couldn't get the recording — nothing sent.", Toast.LENGTH_LONG).show()
                        return@downloadForShare
                    }
                    try {
                        val uri = FileProvider.getUriForFile(this, packageName + ".files", f)
                        val send = Intent(Intent.ACTION_SEND)
                        send.type = "audio/mp4"
                        send.putExtra(Intent.EXTRA_STREAM, uri)
                        send.clipData = ClipData.newRawUri(f.name, uri)
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startActivity(Intent.createChooser(send, "Share recording"))
                    } catch (e: Exception) {
                        Toast.makeText(this, "Couldn't get the recording — nothing sent.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            r.addView(shareWrap, Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48)))
            rowCard.addView(r)
            rowCard.setOnClickListener { player.replay(c) }
            box.addView(rowCard)
        }
        // The archive always reaches further back (~30 days) — Load more
        // pages the window ~2 hours older per tap, like the console.
        box.addView(Ui.ghostButton(this, "Load more calls") { player.loadMore() })
        listenScroll?.post { listenScroll?.scrollTo(0, scrollY) }
    }

    // ================= More tab =================
    private fun buildMoreTab(frame: FrameLayout) {
        tabScroll("more", frame) { col ->
            col.addView(Ui.text(this, "More", 20f, Ui.TEXT, true))
            col.addView(Ui.muted(this, "Everything else in the system — the same screens the console has."))
            col.addView(Ui.spacer(this, 8))
            val box = Ui.col(this)
            moreBox = box
            col.addView(box)
        }
    }

    private fun renderMore() {
        val box = moreBox ?: return
        box.removeAllViews()
        val isDisp = Api.role(this) == "dispatch"
        if (isDisp) box.addView(moreItem(R.drawable.ic_map, "Map", "Units and open calls on the map") { showTab("map") })
        box.addView(moreItem(R.drawable.ic_msg, "Messages", if (isDisp) "Message any unit" else "Messages with dispatch") { showTab("messages") })
        box.addView(moreItem(R.drawable.ic_history, "History", "Finished calls, newest first") { showTab("history") })
        if (isDisp) box.addView(moreItem(R.drawable.ic_mic, "Recordings", "Hear back every radio transmission") { showTab("recordings") })
        box.addView(moreItem(R.drawable.ic_settings, "Settings", "System mode and call types") { showTab("settings") })
        box.addView(moreItem(R.drawable.ic_update, "App updates", "Check for a newer version") { UpdateActivity.open(this) })
    }

    private fun moreItem(iconRes: Int, label: String, sub: String, go: () -> Unit): LinearLayout {
        val card = Ui.card(this)
        val r = Ui.row(this)
        r.addView(Ui.icon(this, iconRes, Ui.GREEN, 26))
        val texts = Ui.col(this)
        texts.addView(Ui.text(this, label, 16.5f, Ui.TEXT, true))
        texts.addView(Ui.muted(this, sub, 12.5f))
        r.addView(texts, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 12), 0, 0, 0, 1f))
        r.addView(Ui.text(this, "›", 24f, Ui.FAINT, true))
        card.addView(r)
        card.setOnClickListener { go() }
        return card
    }

    // ================= Map tab (dispatcher) =================
    private fun buildMapTab(frame: FrameLayout) {
        val root = Ui.col(this)
        root.setBackgroundColor(Ui.BG)
        val info = Ui.text(this, "", 12.5f, Ui.MUTED)
        info.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 8))
        mapInfo = info
        root.addView(info)
        val wv = WebView(this)
        wv.settings.javaScriptEnabled = true
        mapWeb = wv
        root.addView(wv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.visibility = View.GONE
        frame.addView(root, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        tabViews["map"] = root
    }

    private fun statusHex(status: String): String = when (status) {
        "available", "done" -> "#00A884"
        "busy", "on_scene", "new" -> "#E09C2C"
        "en_route", "assigned" -> "#4AA3DF"
        "accepted" -> "#9278E0"
        else -> "#607484"
    }

    private fun renderMap() {
        val wv = mapWeb ?: return
        // Units plot from their last GPS in state. Open calls plot from
        // their stored coordinates; a call without any (the app's create
        // form does not geocode) is geocoded by address — Nominatim,
        // cached in memory per address, the console's geocoder.
        class Pt(val lat: Double, val lng: Double, val unit: Boolean, val tag: String,
                 val color: String, val title: String, val sub: String)
        val pts = ArrayList<Pt>()
        var noLoc = 0
        for (i in 0 until stateUnits.length()) {
            val u = stateUnits.getJSONObject(i)
            if (u.isNull("lat") || u.isNull("lng")) { noLoc++; continue }
            val cs = u.optString("callsign")
            pts.add(Pt(u.optDouble("lat"), u.optDouble("lng"), true, cs.take(3), statusHex(u.optString("status")),
                cs + " " + u.optString("name"),
                Ui.statusLabel(u.optString("status")) + " · " + agoText(u.optLong("last_seen", 0))))
        }
        var callPts = 0
        for (i in 0 until stateCalls.length()) {
            val c = stateCalls.getJSONObject(i)
            val st = c.optString("status")
            if (st == "done" || st == "cancelled") continue
            var la: Double? = null
            var ln: Double? = null
            if (!c.isNull("lat") && !c.isNull("lng")) {
                la = c.optDouble("lat"); ln = c.optDouble("lng")
            } else {
                val addr = c.optString("address")
                if (addr.isNotEmpty()) {
                    val g = geoCache[addr]
                    if (g != null) { la = g[0]; ln = g[1] } else geocode(addr)
                }
            }
            if (la != null && ln != null) {
                callPts++
                pts.add(Pt(la, ln, false, "", "", "Call #" + c.optInt("id") + " " + c.optString("type", "General"),
                    c.optString("address") + " · " + Ui.statusLabel(st)))
            }
        }
        mapInfo?.text = pts.size.toString() + " on the map · " + callPts + " open calls" +
            (if (noLoc > 0) "\n" + noLoc + " units without a location yet" else "") +
            "\n● Available  ● Busy  ● En route  ● On scene — pins are open calls"
        // Reload the page only when the markers actually changed, so the
        // 8-second poll doesn't churn the map under the user's fingers.
        val sig = pts.joinToString("|") { it.lat.toString() + "," + it.lng.toString() + "," + it.title + "," + it.sub }
        if (sig == mapSig) return
        mapSig = sig
        val arr = JSONArray()
        for (p in pts) {
            arr.put(JSONObject()
                .put("lat", p.lat).put("lng", p.lng).put("unit", p.unit)
                .put("tag", p.tag).put("color", p.color).put("title", p.title).put("sub", p.sub))
        }
        wv.loadDataWithBaseURL("https://unpkg.com/", mapHtml(arr.toString()), "text/html", "UTF-8", null)
    }

    private fun geocode(addr: String) {
        if (geoCache.containsKey(addr)) return
        if (!geoInFlight.add(addr)) return
        thread {
            var pt: DoubleArray? = null
            try {
                val conn = URL("https://nominatim.openstreetmap.org/search?format=json&limit=1&q=" +
                    URLEncoder.encode(addr, "UTF-8")).openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.setRequestProperty("User-Agent", "DispatchApp")
                val text = conn.inputStream.bufferedReader().readText()
                val arr = JSONArray(text)
                if (arr.length() > 0) {
                    val o = arr.getJSONObject(0)
                    pt = doubleArrayOf(o.getDouble("lat"), o.getDouble("lon"))
                }
            } catch (e: Exception) { /* no pin for this address */ }
            geoCache[addr] = pt
            geoInFlight.remove(addr)
            runOnUiThread { if (currentTab == "map") renderMap() }
        }
    }

    private fun mapHtml(pointsJson: String): String = """
<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width, initial-scale=1.0">
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<style>html,body{margin:0;padding:0;background:#0B1520}#map{position:absolute;top:0;bottom:0;left:0;right:0}</style>
</head><body><div id="map"></div><script>
var map = L.map('map').setView([40.7,-73.95], 11);
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png',{attribution:'© OpenStreetMap'}).addTo(map);
L.Icon.Default.prototype.options.imagePath = 'https://unpkg.com/leaflet@1.9.4/dist/images/';
var pts = $pointsJson;
var bounds = [];
pts.forEach(function(p){
  var m;
  if (p.unit) {
    var html = '<div style="background:'+p.color+';color:#fff;font-weight:800;border-radius:50%;width:26px;height:26px;display:flex;align-items:center;justify-content:center;border:2px solid #fff;font-size:11px">'+p.tag+'</div>';
    m = L.marker([p.lat,p.lng],{icon:L.divIcon({html:html,className:'',iconSize:[26,26]})});
  } else { m = L.marker([p.lat,p.lng]); }
  m.addTo(map).bindPopup('<b>'+p.title+'</b><br>'+p.sub);
  bounds.push([p.lat,p.lng]);
});
if (bounds.length === 1) map.setView(bounds[0], 14);
else if (bounds.length > 1) map.fitBounds(bounds, {padding:[30,30]});
</script></body></html>
"""

    // ================= Messages tab =================
    private fun buildMessagesTab(frame: FrameLayout) {
        val isDisp = Api.role(this) == "dispatch"
        tabScroll("messages", frame) { col ->
            col.addView(Ui.text(this, "Messages", 20f, Ui.TEXT, true))
            col.addView(Ui.spacer(this, 6))
            if (isDisp) {
                val card = Ui.card(this)
                msgSpinnerCard = card
                col.addView(card)
            }
            val threadBox = Ui.col(this)
            msgThreadBox = threadBox
            col.addView(threadBox)
            col.addView(Ui.spacer(this, 4))
            val compose = Ui.card(this)
            val input = Ui.field(this, "Message", if (isDisp) "Message to the unit" else "Message to dispatch")
            msgInput = input
            compose.addView(input)
            compose.addView(Ui.button(this, "Send") { sendMessage() })
            col.addView(compose)
        }
    }

    private fun sendMessage() {
        val input = msgInput ?: return
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        val b = JSONObject().put("body", text)
        if (Api.role(this) == "dispatch") {
            if (msgSelectedUnit <= 0) {
                Toast.makeText(this, "Pick a unit first", Toast.LENGTH_SHORT).show()
                return
            }
            b.put("to_unit_id", msgSelectedUnit)
        }
        // A unit's message always goes to dispatch: the backend forces
        // to_unit_id to null for unit senders.
        Api.call(this, "POST", "/api/messages", b) { code, _ ->
            runOnUiThread {
                if (code == 200) {
                    input.text.clear()
                    refreshState()
                } else Toast.makeText(this, "Could not send the message", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderMessages() {
        val threadBox = msgThreadBox ?: return
        val isDisp = Api.role(this) == "dispatch"
        if (isDisp) renderMsgSpinner()
        threadBox.removeAllViews()
        if (isDisp && stateUnits.length() == 0) {
            threadBox.addView(Ui.muted(this, "No units yet."))
            return
        }
        if (isDisp && msgSelectedUnit <= 0) {
            threadBox.addView(Ui.muted(this, "Pick a unit to see your messages with them."))
            return
        }
        var any = false
        for (i in 0 until stateMessages.length()) {
            val m = stateMessages.getJSONObject(i)
            if (!messageVisible(m, isDisp)) continue
            any = true
            threadBox.addView(messageRow(m))
        }
        if (!any) threadBox.addView(Ui.muted(this,
            if (isDisp) "No messages with this unit yet." else "No messages yet — write to dispatch below."))
    }

    /** The console's thread rule: a dispatcher's thread with unit U holds
     *  U's messages and dispatch's messages TO U; a unit sees its own sent
     *  messages and dispatch's messages to it (the backend scopes the
     *  unit's state the same way). */
    private fun messageVisible(m: JSONObject, isDisp: Boolean): Boolean {
        val fk = m.optString("from_kind")
        val toMe = !m.isNull("to_unit_id") && m.optInt("to_unit_id") == (if (isDisp) msgSelectedUnit else myId)
        return if (isDisp)
            (fk == "unit" && m.optInt("from_id") == msgSelectedUnit) || (fk == "dispatch" && toMe)
        else
            (fk == "unit" && m.optInt("from_id") == myId) || (fk == "dispatch" && toMe)
    }

    private fun messageRow(m: JSONObject): LinearLayout {
        val fk = m.optString("from_kind")
        val mine = fk == Api.role(this)
        val card = Ui.card(this)
        if (mine) card.background = Ui.rounded(this, Ui.SURFACE2, 14, Ui.STROKE)
        val who = when {
            fk == "dispatch" -> "Dispatch"
            myId > 0 && m.optInt("from_id") == myId -> "You"
            else -> unitLabel(m.optInt("from_id"))
        }
        card.addView(Ui.text(this, who + " · " + fmtClock(m.optLong("at")), 12f, if (mine) Ui.GREEN else Ui.MUTED, true))
        val bodyT = Ui.text(this, m.optString("body"), 15f)
        bodyT.setPadding(0, Ui.dp(this, 3), 0, 0)
        card.addView(bodyT)
        return card
    }

    private fun renderMsgSpinner() {
        val card = msgSpinnerCard ?: return
        val ids = ArrayList<Int>()
        val names = ArrayList<String>()
        for (i in 0 until stateUnits.length()) {
            val u = stateUnits.getJSONObject(i)
            ids.add(u.getInt("id"))
            names.add(u.optString("callsign") + " — " + u.optString("name"))
        }
        val sig = ids.joinToString(",")
        if (sig == msgSpinnerSig && card.childCount > 0) return
        msgSpinnerSig = sig
        msgUnitIds = ids
        if (!ids.contains(msgSelectedUnit)) msgSelectedUnit = ids.firstOrNull() ?: -1
        card.removeAllViews()
        val lab = Ui.text(this, "Unit", 13f, Ui.MUTED, true)
        lab.setPadding(0, 0, 0, Ui.dp(this, 4))
        card.addView(lab)
        if (ids.isEmpty()) {
            card.addView(Ui.muted(this, "No units yet."))
            return
        }
        val sp = Spinner(this)
        styleSpinner(sp)
        sp.adapter = darkSpinner(names)
        val sel = ids.indexOf(msgSelectedUnit)
        if (sel >= 0) sp.setSelection(sel)
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val nu = msgUnitIds.getOrNull(pos) ?: -1
                if (nu != msgSelectedUnit) { msgSelectedUnit = nu; renderMessages() }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        card.addView(sp)
    }

    // ================= History tab =================
    private fun buildHistoryTab(frame: FrameLayout) {
        tabScroll("history", frame) { col ->
            col.addView(Ui.text(this, "History", 20f, Ui.TEXT, true))
            col.addView(Ui.muted(this, "Every call, newest first — finished ones included."))
            col.addView(Ui.spacer(this, 8))
            val box = Ui.col(this)
            histBox = box
            col.addView(box)
        }
    }

    private fun loadHistory() {
        val box = histBox ?: return
        if (Api.role(this) != "dispatch") {
            // The backend's history endpoint is dispatcher-only and a
            // unit's state never includes its finished calls — there is
            // nothing honest to list for a unit, so say so plainly.
            box.removeAllViews()
            box.addView(Ui.muted(this, "History is kept at dispatch — finished calls are not listed for units."))
            return
        }
        box.removeAllViews()
        box.addView(Ui.muted(this, "Loading…"))
        Api.call(this, "GET", "/api/history?since=0") { code, j ->
            runOnUiThread {
                box.removeAllViews()
                val arr = if (code == 200) j.optJSONArray("calls") ?: JSONArray() else JSONArray()
                if (arr.length() == 0) {
                    box.addView(Ui.muted(this, "No calls yet."))
                    return@runOnUiThread
                }
                for (i in 0 until arr.length()) box.addView(historyCard(arr.getJSONObject(i)))
            }
        }
    }

    private fun historyCard(c: JSONObject): LinearLayout {
        val card = Ui.card(this)
        val st = c.optString("status")
        val r = Ui.row(this)
        val bar = View(this)
        bar.background = Ui.rounded(this, Ui.statusColor(st), 3)
        r.addView(bar, LinearLayout.LayoutParams(Ui.dp(this, 5), LinearLayout.LayoutParams.MATCH_PARENT))
        val texts = Ui.col(this)
        val head = Ui.row(this)
        head.addView(Ui.text(this, c.optString("type", "General"), 16f, Ui.TEXT, true),
            Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight = 1f))
        head.addView(Ui.chip(this, Ui.statusLabel(st), Ui.statusColor(st)))
        texts.addView(head)
        val addr = Ui.text(this, c.optString("address").ifEmpty { "—" }, 15f)
        addr.setPadding(0, Ui.dp(this, 4), 0, 0)
        texts.addView(addr)
        val unitTxt = if (c.has("assigned_unit_id") && !c.isNull("assigned_unit_id"))
            "Unit " + unitLabel(c.getInt("assigned_unit_id")) else "Unassigned"
        val meta = Ui.muted(this, "#" + c.optInt("id") + " · " + fmtDayTime(c.optLong("created_at")) + " · " + unitTxt, 12.5f)
        meta.setPadding(0, Ui.dp(this, 3), 0, 0)
        texts.addView(meta)
        if (c.optString("details").isNotEmpty()) {
            val d = Ui.text(this, c.optString("details"), 13.5f, Ui.MUTED)
            d.setPadding(0, Ui.dp(this, 2), 0, 0)
            texts.addView(d)
        }
        if (c.optString("caller_name").isNotEmpty()) {
            texts.addView(Ui.muted(this, c.optString("caller_name") + "  " + c.optString("caller_phone"), 12.5f))
        }
        r.addView(texts, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 10), 0, 0, 0, 1f))
        card.addView(r)
        return card
    }

    private fun fmtDayTime(epochSec: Long): String =
        SimpleDateFormat("MMM d, h:mm a", Locale.US).format(Date(epochSec * 1000))

    // ================= Recordings tab =================
    private fun buildRecordingsTab(frame: FrameLayout) {
        tabScroll("recordings", frame) { col ->
            col.addView(Ui.text(this, "Recordings", 20f, Ui.TEXT, true))
            col.addView(Ui.muted(this, "Every transmission the desk gateway hears on the fleet channel, as a voice note — who spoke and when. Recordings exist only while a gateway phone is connected with gateway mode on."))
            col.addView(Ui.spacer(this, 8))
            val st = Ui.muted(this, "", 12.5f)
            recStatus = st
            col.addView(st)
            val box = Ui.col(this)
            recBox = box
            col.addView(box)
        }
    }

    private fun loadRecordings() {
        val box = recBox ?: return
        if (Api.role(this) != "dispatch") {
            // The recordings endpoints are dispatcher-only (they are the
            // dispatch desk's voice notes) — say so plainly for units.
            box.removeAllViews()
            box.addView(Ui.muted(this, "Recordings are kept at dispatch — gateway voice notes are not listed for units."))
            return
        }
        recStatus?.text = "Loading…"
        Api.call(this, "GET", "/api/recs?limit=100") { code, j ->
            runOnUiThread {
                if (code == 200) {
                    recListData = j.optJSONArray("recs") ?: JSONArray()
                    recStatus?.text = if (recListData.length() == 0) "" else
                        recListData.length().toString() + " recordings · newest first · the newest 500 are kept"
                } else {
                    recStatus?.text = "Couldn't load recordings."
                }
                renderRecList()
            }
        }
    }

    private fun renderRecList() {
        val box = recBox ?: return
        box.removeAllViews()
        if (recListData.length() == 0) {
            box.addView(Ui.muted(this, "No recordings yet. When the gateway phone hears a transmission on the fleet channel, it lands here as a voice note."))
            return
        }
        for (i in 0 until recListData.length()) box.addView(recCard(recListData.getJSONObject(i)))
    }

    private fun recCard(r: JSONObject): LinearLayout {
        val card = Ui.card(this)
        val id = r.getInt("id")
        val isPlaying = id == recPlayingId && (try { recPlayer?.isPlaying == true } catch (e: Exception) { false })
        val row = Ui.row(this)
        val btn = Ui.smallButton(this, if (isPlaying) "Pause" else "Play", if (isPlaying) Ui.RED else Ui.GREEN) { toggleRecPlay(id) }
        btn.setCompoundDrawablesWithIntrinsicBounds(iconDrawable(R.drawable.ic_play, Color.WHITE), null, null, null)
        btn.compoundDrawablePadding = Ui.dp(this, 6)
        row.addView(btn)
        val texts = Ui.col(this)
        texts.addView(Ui.text(this, r.optString("who", "Radio"), 15.5f, Ui.TEXT, true))
        val kb = maxOf(1, (r.optInt("bytes") + 1023) / 1024)
        texts.addView(Ui.muted(this, fmtDayTime(r.optLong("ts")) + " · " + fmtDur(r.optInt("secs")) + " · " + kb + " KB", 12.5f))
        row.addView(texts, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 10), 0, 0, 0, 1f))
        if (isPlaying) row.addView(Ui.chip(this, "PLAYING", Ui.RED))
        card.addView(row)
        return card
    }

    private fun fmtDur(secs: Int): String =
        (secs / 60).toString() + ":" + (secs % 60).toString().padStart(2, '0')

    /**
     * Playback streams through a small cache file: the audio endpoint
     * needs the session token, which a bare MediaPlayer URL cannot send —
     * so the file is fetched with OkHttp (Authorization header) into
     * cacheDir/recplay and played from disk, the same fetch-then-play
     * shape as Listen's share download.
     */
    private fun toggleRecPlay(id: Int) {
        val mp = recPlayer ?: android.media.MediaPlayer().also { recPlayer = it }
        if (recPlayingId == id) {
            try { if (mp.isPlaying) mp.pause() else mp.start() } catch (e: Exception) {}
            renderRecList()
            return
        }
        recPlayingId = id
        renderRecList()
        thread {
            var file: File? = null
            try {
                val dir = File(cacheDir, "recplay")
                dir.mkdirs()
                val out = File(dir, "rec_" + id + ".m4a")
                val req = okhttp3.Request.Builder()
                    .url(Api.BASE + "/api/rec/" + id + "/audio")
                    .header("Authorization", "Bearer " + Api.token(this))
                    .build()
                recHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("HTTP " + resp.code)
                    val body = resp.body ?: throw Exception("empty body")
                    body.byteStream().use { input -> out.outputStream().use { input.copyTo(it) } }
                }
                if (out.length() > 0) file = out
            } catch (e: Exception) { file = null }
            val f = file
            runOnUiThread {
                if (f == null) {
                    if (recPlayingId == id) recPlayingId = -1
                    Toast.makeText(this, "Couldn't play that recording.", Toast.LENGTH_SHORT).show()
                    renderRecList()
                    return@runOnUiThread
                }
                if (recPlayingId != id) return@runOnUiThread // user moved on while it downloaded
                try {
                    mp.reset()
                    mp.setDataSource(f.absolutePath)
                    mp.setOnCompletionListener { recPlayingId = -1; renderRecList() }
                    mp.setOnErrorListener { _, _, _ -> recPlayingId = -1; renderRecList(); true }
                    mp.prepare()
                    mp.start()
                } catch (e: Exception) { recPlayingId = -1 }
                renderRecList()
            }
        }
    }

    // ================= Settings tab =================
    private fun buildSettingsTab(frame: FrameLayout) {
        tabScroll("settings", frame) { col ->
            col.addView(Ui.text(this, "Settings", 20f, Ui.TEXT, true))
            col.addView(Ui.spacer(this, 6))
            val box = Ui.col(this)
            settingsBox = box
            col.addView(box)
        }
    }

    private fun modeLabel(mode: String): String = when (mode) {
        "group" -> "Group trip"
        "radio" -> "Radio / dispatch voice"
        else -> "Dispatch"
    }
    private fun modeDesc(mode: String): String = when (mode) {
        "group" -> "Everyone travelling together: member directory, tap-to-call anyone, see the group on the map."
        "radio" -> "Talk channel: see who is talking, dispatcher can break in over anyone, broadcast to all."
        else -> "Calls go out to units; a unit accepts and works the call."
    }

    private fun renderSettings() {
        val box = settingsBox ?: return
        val isDisp = Api.role(this) == "dispatch"
        val label = Api.prefs(this).getString("label", "") ?: ""
        // Rebuild only when the underlying facts change — a poll must never
        // wipe the owner's half-typed call types or mode pick.
        val sig = label + "|" + isDisp + "|" + isOwner + "|" + stateMode + "|" + callTypes.joinToString(",")
        if (sig == settingsSig && box.childCount > 0) return
        settingsSig = sig
        box.removeAllViews()
        settingsModeBtns.clear()
        settingsTypesField = null

        // account
        val acct = Ui.card(this)
        acct.addView(Ui.text(this, label.ifEmpty { "Signed in" }, 17f, Ui.TEXT, true))
        acct.addView(Ui.muted(this, (if (isDisp) "Dispatcher" else "Unit") + (if (isDisp && isOwner) " · Owner" else ""), 13f))
        box.addView(acct)

        // system mode
        val modeCard = Ui.card(this)
        modeCard.addView(Ui.text(this, "System mode", 16f, Ui.TEXT, true))
        modeCard.addView(Ui.muted(this, "How the whole system works — console and apps follow this.", 12.5f))
        if (isDisp && isOwner) {
            settingsModeSel = stateMode
            val desc = Ui.muted(this, modeDesc(stateMode), 12.5f)
            val segRow = Ui.row(this)
            segRow.background = Ui.rounded(this, Ui.SURFACE2, 12, Ui.STROKE)
            segRow.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4))
            for ((m, lab) in listOf("dispatch" to "Dispatch", "group" to "Group", "radio" to "Radio")) {
                val b = Ui.segment(this, lab) {
                    settingsModeSel = m
                    desc.text = modeDesc(m)
                    paintSettingsMode()
                }
                settingsModeBtns[m] = b
                segRow.addView(b, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 2), 0, Ui.dp(this, 2), 0, 1f))
            }
            modeCard.addView(Ui.spacer(this, 8))
            modeCard.addView(segRow)
            desc.setPadding(0, Ui.dp(this, 8), 0, 0)
            modeCard.addView(desc)
            modeCard.addView(Ui.button(this, "Save mode") {
                val m = settingsModeSel ?: stateMode
                Api.call(this, "POST", "/api/settings", JSONObject().put("mode", m)) { code, j ->
                    runOnUiThread {
                        if (code == 200) {
                            Toast.makeText(this, "Saved — the whole system now works in " + m + " mode.", Toast.LENGTH_LONG).show()
                            settingsSig = ""
                            refreshState()
                        } else Toast.makeText(this, j.optString("error", "Could not save"), Toast.LENGTH_LONG).show()
                    }
                }
            })
            paintSettingsMode()
        } else {
            val cur = Ui.text(this, modeLabel(stateMode), 15f, Ui.TEXT, true)
            cur.setPadding(0, Ui.dp(this, 8), 0, 0)
            modeCard.addView(cur)
            modeCard.addView(Ui.muted(this, modeDesc(stateMode), 12.5f))
            if (isDisp) {
                val note = Ui.muted(this, "Owner only — change in the console.", 12.5f)
                note.setPadding(0, Ui.dp(this, 6), 0, 0)
                modeCard.addView(note)
            }
        }
        box.addView(modeCard)

        // call types — only dispatchers receive them in state
        if (isDisp) {
            val typesCard = Ui.card(this)
            typesCard.addView(Ui.text(this, "Call types", 16f, Ui.TEXT, true))
            typesCard.addView(Ui.muted(this, "One type per line. These appear in the New Call form and in the unit app.", 12.5f))
            if (isOwner) {
                val field = Ui.field(this, "Call types", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
                field.setText(callTypes.joinToString("\n"))
                field.minHeight = Ui.dp(this, 130)
                field.gravity = Gravity.TOP or Gravity.START
                settingsTypesField = field
                typesCard.addView(Ui.spacer(this, 6))
                typesCard.addView(field)
                typesCard.addView(Ui.button(this, "Save call types") {
                    val types = field.text.toString().split("\n").map { it.trim() }.filter { it.isNotEmpty() }
                    if (types.isEmpty()) {
                        Toast.makeText(this, "Keep at least one call type", Toast.LENGTH_SHORT).show()
                        return@button
                    }
                    val arr = JSONArray()
                    for (t in types) arr.put(t)
                    Api.call(this, "POST", "/api/settings", JSONObject().put("call_types", arr)) { code, j ->
                        runOnUiThread {
                            if (code == 200) {
                                Toast.makeText(this, "Saved.", Toast.LENGTH_SHORT).show()
                                settingsSig = ""
                                refreshState()
                            } else Toast.makeText(this, j.optString("error", "Could not save"), Toast.LENGTH_LONG).show()
                        }
                    }
                })
            } else {
                val list = Ui.muted(this, callTypes.joinToString("\n"), 13.5f)
                list.setPadding(0, Ui.dp(this, 6), 0, 0)
                typesCard.addView(list)
                val note = Ui.muted(this, "Owner only — change in the console.", 12.5f)
                note.setPadding(0, Ui.dp(this, 6), 0, 0)
                typesCard.addView(note)
            }
            box.addView(typesCard)
        }
    }

    private fun paintSettingsMode() {
        for ((m, b) in settingsModeBtns) Ui.paintSegment(this, b, (settingsModeSel ?: stateMode) == m, Ui.GREEN)
    }
}
