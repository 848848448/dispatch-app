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
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Update.check(this)
        if (Api.token(this).isEmpty()) showLogin() else showHome()
    }
    override fun onDestroy() {
        poller?.let { handler.removeCallbacks(it) }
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
        unitSegBtns.clear(); channelBtns.clear()
        formSig = ""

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
        } else {
            buildUnitCallsTab(frame)
        }
        buildTalkTab(frame)
        buildListenTab(frame)

        if (isDisp) {
            addNav(nav, "calls", R.drawable.ic_list, "Calls")
            addNav(nav, "talk", R.drawable.ic_mic, "Talk")
            addNav(nav, "listen", R.drawable.ic_radio, "Listen")
            addNav(nav, "units", R.drawable.ic_person, "Units")
        } else {
            addNav(nav, "calls", R.drawable.ic_list, "Calls")
            addNav(nav, "talk", R.drawable.ic_mic, "Talk")
            addNav(nav, "listen", R.drawable.ic_radio, "Listen")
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
        for ((key, cell) in navCells) {
            val on = key == currentTab
            val color = if (on) Ui.GREEN else Ui.MUTED
            val iv = (cell.getChildAt(0) as LinearLayout).getChildAt(0) as android.widget.ImageView
            iv.setColorFilter(color)
            (cell.getChildAt(1) as TextView).setTextColor(color)
            cell.background = if (on) Ui.rounded(this, Ui.SURFACE, 12) else null
        }
    }

    private fun showTab(key: String) {
        if (currentTab == "listen" && key != "listen") listenPlayer?.onHide()
        currentTab = key
        for ((k, v) in tabViews) v.visibility = if (k == key) View.VISIBLE else View.GONE
        paintNav()
        if (key == "talk") buildTalkOnce()
        if (key == "listen") { buildListenOnce(); listenPlayer?.onShow() }
        if (key == "calls" || key == "units") renderFromState()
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
        Api.clear(this)
        poller?.let { handler.removeCallbacks(it) }
        showLogin()
    }

    // ================= state polling =================
    private fun startStatePolling() {
        poller?.let { handler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                Api.call(this@MainActivity, "GET", "/api/state?since=0") { code, j ->
                    if (code == 200) runOnUiThread {
                        stateUnits = j.optJSONArray("units") ?: JSONArray()
                        stateCalls = j.optJSONArray("calls") ?: JSONArray()
                        stateRadios = j.optJSONArray("radios") ?: JSONArray()
                        val ct = j.optJSONArray("call_types")
                        if (ct != null && ct.length() > 0) callTypes = List(ct.length()) { ct.optString(it) }
                        isOwner = j.optBoolean("isOwner", false)
                        statePeers = j.optJSONArray("peers") ?: JSONArray()
                        stateMode = j.optString("mode", "dispatch")
                        val me = j.optJSONObject("me")
                        if (me != null) myStatus = me.optString("status", myStatus)
                        renderFromState()
                    }
                }
                handler.postDelayed(this, 8000)
            }
        }
        poller = r; handler.post(r)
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
            }
            talkGateway = gw
            col.addView(gw)
            val note = Ui.muted(this, "Gateway mode: this phone bridges one radio into the channel. Keep the phone near the radio (cable or Bluetooth) and it holds the channel open for the radio.", 12.5f)
            note.setPadding(0, Ui.dp(this, 2), 0, Ui.dp(this, 4))
            col.addView(note)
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
                val b = Ui.segment(this, ch.label) { player.selectChannel(ch); paintChannels() }
                channelBtns[ch.key] = b
                r.addView(b, Ui.lp(0, LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 3), 0, Ui.dp(this, 3), 0, 1f))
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
        listenScroll?.post { listenScroll?.scrollTo(0, scrollY) }
    }
}
