package com.dispatch.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var poller: Runnable? = null
    private var root: LinearLayout? = null
    private var stateUnits = JSONArray()
    private var stateCalls = JSONArray()
    private var voice: VoiceClient? = null
    private var talkWho: TextView? = null
    private var talkPeers: TextView? = null
    private var talkPtt: Button? = null
    private var talkGateway: Button? = null
    private var gatewayOn = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun tv(text: String, size: Float = 15f, bold: Boolean = false, color: Int = Color.rgb(232, 241, 244)): TextView {
        val t = TextView(this); t.text = text; t.textSize = size; t.setTextColor(color)
        if (bold) t.setTypeface(null, android.graphics.Typeface.BOLD)
        t.setPadding(0, dp(3), 0, dp(3)); return t
    }
    private fun btn(text: String, bg: Int = Color.rgb(0, 168, 132), onClick: () -> Unit): Button {
        val b = Button(this); b.text = text; b.setTextColor(Color.WHITE); b.setBackgroundColor(bg)
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(4), 0, dp(4)) }
        return b
    }
    private fun field(hint: String, inputType: Int = 1): EditText {
        val e = EditText(this); e.hint = hint; e.inputType = inputType; e.setTextColor(Color.rgb(232, 241, 244)); e.setHintTextColor(Color.rgb(147, 174, 186))
        return e
    }
    private fun screen(build: (LinearLayout) -> Unit) {
        val sc = ScrollView(this); val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(18), dp(18), dp(18), dp(18)); sc.addView(col); sc.setBackgroundColor(Color.rgb(15, 28, 36))
        build(col); root = col; setContentView(sc)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Update.check(this)
        if (Api.token(this).isEmpty()) showLogin() else showHome()
    }
    override fun onDestroy() { poller?.let { handler.removeCallbacks(it) }; voice?.disconnect(); super.onDestroy() }
    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 9 && res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) {
            voice?.connect()
        }
    }

    // ---------------- login (both roles, one app) ----------------
    private fun showLogin() {
        var role = "unit"
        screen { col ->
            col.addView(tv("Dispatch", 26f, true))
            col.addView(tv("Sign in as:", 14f, false, Color.rgb(147, 174, 186)))
            val roleRow = LinearLayout(this); roleRow.orientation = LinearLayout.HORIZONTAL
            val bUnit = btn("UNIT") {}; val bDisp = btn("DISPATCHER", Color.rgb(24, 51, 63)) {}
            val f1 = field("Name / Callsign"); val f2 = field("Password / PIN", 2 or 0x80)
            fun paint() {
                bUnit.setBackgroundColor(if (role == "unit") Color.rgb(0, 168, 132) else Color.rgb(24, 51, 63))
                bDisp.setBackgroundColor(if (role == "dispatch") Color.rgb(0, 168, 132) else Color.rgb(24, 51, 63))
                f1.hint = if (role == "unit") "Callsign (e.g. U1)" else "Dispatcher name"
                f2.hint = if (role == "unit") "PIN" else "Password"
            }
            bUnit.setOnClickListener { role = "unit"; paint() }; bDisp.setOnClickListener { role = "dispatch"; paint() }
            roleRow.addView(bUnit, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            roleRow.addView(bDisp, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            col.addView(roleRow); col.addView(f1); col.addView(f2)
            val err = tv("", 13f, false, Color.rgb(255, 156, 159)); col.addView(err)
            col.addView(btn("SIGN IN") {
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
            paint()
        }
    }
    private fun ensureLocationPermission() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS), 7)
    }

    // ---------------- talk channel (voice) ----------------
    private fun ensureMicPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 9)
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
            b.setBackgroundColor(if (talking) Color.rgb(198, 40, 40) else Color.rgb(0, 168, 132))
            b.text = if (talking) "YOU ARE TALKING — RELEASE TO STOP" else "HOLD TO TALK"
        }
        talkGateway?.let { b -> b.text = if (gatewayOn) "GATEWAY MODE: ON — tap to turn off" else "GATEWAY MODE: OFF" }
    }
    private fun startVoice(col: LinearLayout) {
        ensureMicPermission()
        voice?.disconnect()
        talkWho = tv("Connecting to the talk channel…", 14f, false, Color.rgb(147, 174, 186))
        talkPeers = tv("", 13f, false, Color.rgb(147, 174, 186))
        talkPtt = btn("HOLD TO TALK") {}
        talkPtt?.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { voice?.requestFloor(); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { voice?.releaseFloor(); true }
                else -> false
            }
        }
        val isDisp = Api.role(this) == "dispatch"
        col.addView(tv("Talk channel", 18f, true))
        col.addView(talkWho); col.addView(talkPeers); col.addView(talkPtt)
        if (isDisp) {
            col.addView(btn("RING ALL UNITS") { voice?.ringAll() })
            talkGateway = btn("GATEWAY MODE: OFF") {
                gatewayOn = !gatewayOn
                voice?.setGateway(gatewayOn)
                paintTalk()
            }
            col.addView(talkGateway)
            col.addView(tv("Gateway mode: this phone bridges one radio into the channel. Keep the phone near the radio (cable or Bluetooth).", 12f, false, Color.rgb(147, 174, 186)))
        }
        voice = VoiceClient(this, Api.token(this), isDisp, object : VoiceClient.Listener {
            override fun onStatus(text: String) { runOnUiThread { talkWho?.text = text; paintTalk() } }
            override fun onPeers(peers: List<VoiceClient.Peer>, talkerId: String?) {
                runOnUiThread {
                    talkPeers?.text = if (peers.isEmpty()) "Nobody on the voice channel yet."
                        else peers.joinToString("  ·  ") { p -> p.name + (if (p.id == voice?.myId()) " (you)" else "") + if (p.id == talkerId) " — TALKING" else "" }
                    paintTalk()
                }
            }
            override fun onRing(from: String) {
                runOnUiThread { talkWho?.text = from + " is ringing ALL units — announcement coming." }
            }
        })
        voice?.connect()
        paintTalk()
    }

    // ---------------- homes ----------------
    private fun showHome() { if (Api.role(this) == "dispatch") showDispatchHome() else showUnitHome() }

    private fun startPolling(everyMs: Long, action: () -> Unit) {
        poller?.let { handler.removeCallbacks(it) }
        val r = object : Runnable { override fun run() { action(); handler.postDelayed(this, everyMs) } }
        poller = r; handler.post(r)
    }
    private fun signOut() {
        try { stopService(Intent(this, LocationService::class.java)) } catch (e: Exception) {}
        voice?.disconnect(); voice = null
        Api.clear(this); poller?.let { handler.removeCallbacks(it) }; showLogin()
    }

    // ---- unit home ----
    private fun showUnitHome() {
        screen { col ->
            col.addView(tv("Unit " + Api.prefs(this).getString("label", ""), 22f, true))
            val statusLine = tv("Status: …", 14f, false, Color.rgb(147, 174, 186)); col.addView(statusLine)
            val row = LinearLayout(this); row.orientation = LinearLayout.HORIZONTAL
            fun statusBtn(label: String, st: String, color: Int) {
                val b = btn(label, color) {
                    Api.call(this, "POST", "/api/unit/status", JSONObject().put("status", st)) { _, _ ->
                        runOnUiThread {
                            if (st == "off_duty") stopService(Intent(this, LocationService::class.java))
                            else startForegroundService(Intent(this, LocationService::class.java))
                        }
                    }
                }
                row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            statusBtn("AVAILABLE", "available", Color.rgb(0, 168, 132)); statusBtn("BUSY", "busy", Color.rgb(190, 130, 20)); statusBtn("OFF DUTY", "off_duty", Color.rgb(90, 110, 125))
            col.addView(row)
            col.addView(tv("My call", 18f, true))
            val callBox = LinearLayout(this); callBox.orientation = LinearLayout.VERTICAL; col.addView(callBox)
            val groupTitle = tv("Group", 18f, true); groupTitle.visibility = View.GONE; col.addView(groupTitle)
            val groupBox = LinearLayout(this); groupBox.orientation = LinearLayout.VERTICAL; col.addView(groupBox)
            startVoice(col)
            col.addView(btn("SIGN OUT", Color.rgb(24, 51, 63)) { signOut() })
            startPolling(8000) {
                Api.call(this, "GET", "/api/state?since=0") { code, j ->
                    if (code != 200) return@call
                    runOnUiThread {
                        val me = j.optJSONObject("me"); if (me != null) statusLine.text = "Status: " + me.optString("status").replace("_", " ")
                        callBox.removeAllViews()
                        val calls = j.optJSONArray("calls") ?: JSONArray()
                        if (calls.length() == 0) callBox.addView(tv("No active call.", 14f, false, Color.rgb(147, 174, 186)))
                        for (i in 0 until calls.length()) renderUnitCall(callBox, calls.getJSONObject(i))
                        val isGroup = j.optString("mode") == "group"
                        groupTitle.visibility = if (isGroup) View.VISIBLE else View.GONE
                        groupBox.removeAllViews()
                        if (isGroup) {
                            val peers = j.optJSONArray("peers") ?: JSONArray()
                            for (i in 0 until peers.length()) { val u = peers.getJSONObject(i)
                                val rowB = btn(u.optString("callsign") + "  " + u.optString("name") + " — " + u.optString("status").replace("_", " "), Color.rgb(24, 51, 63)) {
                                    val ph = u.optString("phone"); if (ph.isNotEmpty()) startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + ph)))
                                }
                                groupBox.addView(rowB)
                            }
                        }
                    }
                }
            }
        }
    }
    private fun renderUnitCall(box: LinearLayout, c: JSONObject) {
        val card = LinearLayout(this); card.orientation = LinearLayout.VERTICAL
        card.setBackgroundColor(Color.rgb(24, 51, 63)); card.setPadding(dp(12), dp(12), dp(12), dp(12))
        card.addView(tv("Call #" + c.getInt("id") + " — " + c.optString("type", "General"), 16f, true))
        card.addView(tv(c.optString("address", ""), 15f))
        if (c.optString("caller_name").isNotEmpty()) card.addView(tv(c.optString("caller_name") + "  " + c.optString("caller_phone"), 13f, false, Color.rgb(147, 174, 186)))
        if (c.optString("details").isNotEmpty()) card.addView(tv(c.optString("details"), 13f))
        card.addView(tv("Status: " + c.optString("status").replace("_", " "), 13f, true, Color.rgb(62, 155, 220)))
        val next = when (c.optString("status")) { "assigned" -> "ACCEPT" to "accepted"; "accepted" -> "EN ROUTE" to "en_route"; "en_route" -> "ON SCENE" to "on_scene"; "on_scene" -> "DONE" to "done"; else -> null }
        if (next != null) card.addView(btn(next.first) {
            Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/status", JSONObject().put("status", next.second)) { _, _ -> }
        })
        val navRow = LinearLayout(this); navRow.orientation = LinearLayout.HORIZONTAL
        val nav = btn("NAVIGATE", Color.rgb(43, 138, 115)) {
            val q = Uri.encode(c.optString("address", "")); startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")))
        }
        navRow.addView(nav, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (c.optString("caller_phone").isNotEmpty()) {
            val call = btn("CALL CALLER", Color.rgb(43, 138, 115)) { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + c.optString("caller_phone")))) }
            navRow.addView(call, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        card.addView(navRow); box.addView(card)
    }

    // ---- dispatcher home (mobile console) ----
    private fun showDispatchHome() {
        screen { col ->
            col.addView(tv("Dispatch", 22f, true))
            col.addView(btn("+ NEW CALL") { newCallDialog() })
            col.addView(tv("Calls", 18f, true))
            val callsBox = LinearLayout(this); callsBox.orientation = LinearLayout.VERTICAL; col.addView(callsBox)
            col.addView(tv("Units", 18f, true))
            val unitsBox = LinearLayout(this); unitsBox.orientation = LinearLayout.VERTICAL; col.addView(unitsBox)
            startVoice(col)
            col.addView(btn("SIGN OUT", Color.rgb(24, 51, 63)) { signOut() })
            startPolling(8000) {
                Api.call(this, "GET", "/api/state?since=0") { code, j ->
                    if (code != 200) return@call
                    runOnUiThread {
                        stateUnits = j.optJSONArray("units") ?: JSONArray(); stateCalls = j.optJSONArray("calls") ?: JSONArray()
                        callsBox.removeAllViews(); unitsBox.removeAllViews()
                        var any = false
                        for (i in 0 until stateCalls.length()) { val c = stateCalls.getJSONObject(i); if (c.optString("status") == "done" || c.optString("status") == "cancelled") continue; any = true; renderDispatchCall(callsBox, c) }
                        if (!any) callsBox.addView(tv("No active calls.", 14f, false, Color.rgb(147, 174, 186)))
                        for (i in 0 until stateUnits.length()) { val u = stateUnits.getJSONObject(i)
                            unitsBox.addView(tv("● " + u.optString("callsign") + "  " + u.optString("name") + " — " + u.optString("status").replace("_", " "), 14f)) }
                    }
                }
            }
        }
    }
    private fun unitLabel(id: Int): String { for (i in 0 until stateUnits.length()) { val u = stateUnits.getJSONObject(i); if (u.getInt("id") == id) return u.optString("callsign") }; return "?" }
    private fun renderDispatchCall(box: LinearLayout, c: JSONObject) {
        val line = tv("#" + c.getInt("id") + " " + c.optString("type", "General") + " — " + c.optString("address", "") + "\n" + c.optString("status").replace("_", " ") + (if (c.has("assigned_unit_id") && !c.isNull("assigned_unit_id")) " · Unit " + unitLabel(c.getInt("assigned_unit_id")) else " · unassigned"), 14f)
        line.setBackgroundColor(Color.rgb(24, 51, 63)); line.setPadding(dp(10), dp(8), dp(10), dp(8))
        line.setOnClickListener { callActions(c) }
        box.addView(line)
    }
    private fun callActions(c: JSONObject) {
        val items = arrayOf("Assign to unit…", "Mark done", "Cancel call")
        AlertDialog.Builder(this).setTitle("Call #" + c.getInt("id")).setItems(items) { _, which ->
            when (which) {
                0 -> { val names = Array(stateUnits.length()) { unitLabel(stateUnits.getJSONObject(it).getInt("id")) + " — " + stateUnits.getJSONObject(it).optString("name") }
                    AlertDialog.Builder(this).setTitle("Assign to").setItems(names) { _, k ->
                        Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/assign", JSONObject().put("unit_id", stateUnits.getJSONObject(k).getInt("id"))) { _, _ -> } }.show() }
                1 -> Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/status", JSONObject().put("status", "done")) { _, _ -> }
                2 -> Api.call(this, "POST", "/api/calls/" + c.getInt("id") + "/status", JSONObject().put("status", "cancelled")) { _, _ -> }
            }
        }.show()
    }
    private fun newCallDialog() {
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL; col.setPadding(dp(16), dp(8), dp(16), 0)
        val name = field("Caller name"); val phone = field("Caller phone", 3); val addr = field("Address"); val det = field("Details")
        col.addView(name); col.addView(phone); col.addView(addr); col.addView(det)
        AlertDialog.Builder(this).setTitle("New call").setView(col).setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val b = JSONObject().put("caller_name", name.text.toString()).put("caller_phone", phone.text.toString())
                    .put("address", addr.text.toString()).put("details", det.text.toString()).put("type", "General").put("priority", 2)
                Api.call(this, "POST", "/api/calls", b) { _, _ -> }
            }.show()
    }
}
