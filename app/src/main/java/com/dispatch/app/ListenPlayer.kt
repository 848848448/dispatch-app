package com.dispatch.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * The Listen (scanner) engine — a port of the console's Listen screen.
 *
 * Source: OpenMHz (https://api.openmhz.com). Nothing is recorded or stored on
 * the device: calls stream from OpenMHz's archive, and the only state kept is
 * in memory for this session. The one exception is sharing: the recording is
 * fetched into a transient cache file just long enough to hand to the share
 * target, and that folder is wiped before every new share download.
 *
 * Near-live model (same as the console): press Listen → the newest call plays
 * once as a catch-up, then a 6-second poll queues every NEW call and they
 * play back-to-back in broadcast order — one MediaPlayer, a strict FIFO
 * queue, a forward-only watermark, and dedupe by id AND by simulcast copy
 * (same transmission under another talkgroup: start within 3s and duration
 * within 2s = the same call, played once).
 */
class ListenPlayer(private val ctx: Context) {

    data class ScanCall(
        val id: String,
        val sys: String,
        val ch: String,          // classified channel key: fire / ems / police / hatz
        val tgNum: Int,
        val timeMs: Long,
        val lenSec: Int,
        val url: String,
        val units: List<String>
    )

    enum class Channel(val key: String, val label: String, val systems: List<String>, val realLiveUrl: String?) {
        ALL("all", "All", listOf("ocp25trs", "hatz"), "https://www.broadcastify.com/listen/ctid/1860"),
        FIRE("fire", "Fire", listOf("ocp25trs"), "https://www.broadcastify.com/listen/feed/33751"),
        POLICE("police", "Police", listOf("ocp25trs"), "https://www.broadcastify.com/listen/ctid/1860"),
        EMS("ems", "EMS", listOf("ocp25trs"), "https://www.broadcastify.com/listen/feed/33764"),
        HATZ("hatz", "Hatzolah", listOf("hatz"), null);

        fun accepts(sys: String, tg: Int): Boolean = when (this) {
            ALL -> classify(sys, tg) != null
            FIRE -> sys == "ocp25trs" && tg in 4000..4999
            EMS -> sys == "ocp25trs" && tg in 3000..3999
            POLICE -> sys == "ocp25trs" && (tg in 2000..2999 || tg in 20000..29999 || tg in 60000..69999)
            HATZ -> sys == "hatz"
        }
        companion object {
            fun classify(sys: String, tg: Int): String? = when {
                sys == "hatz" -> "hatz"
                tg in 4000..4999 -> "fire"
                tg in 3000..3999 -> "ems"
                tg in 2000..2999 || tg in 20000..29999 || tg in 60000..69999 -> "police"
                else -> null
            }
            fun labelOf(key: String): String = entries.firstOrNull { it.key == key }?.label ?: key
        }
    }

    interface Listener {
        fun onStatus(text: String)
        fun onCallsChanged()
        fun onPlayingChanged()
    }
    var listener: Listener? = null

    var channel: Channel = Channel.FIRE
        private set
    val calls = ArrayList<ScanCall>()           // newest first — the replay list
    var live = false
        private set
    var playing: ScanCall? = null
        private set
    var playingMode: String? = null             // "live" | "replay"
        private set
    val isPlayingAudio: Boolean get() = try { mp.isPlaying } catch (e: Exception) { false }

    private val main = Handler(Looper.getMainLooper())
    private val mp = MediaPlayer()
    private val queue = ArrayList<ScanCall>()
    private val seenIds = HashSet<String>()
    private var lastTime = 0L
    private var playGen = 0
    private var polling = false
    private var loading = false
    private var liveWanted = false
    private val tgNames = HashMap<String, HashMap<Int, String>>()

    private val pollRunnable = object : Runnable {
        override fun run() {
            poll()
            if (live) main.postDelayed(this, 6000)
        }
    }

    init {
        mp.setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        mp.setOnCompletionListener { currentDone() }
        mp.setOnErrorListener { _, _, _ -> currentDone(); true }
    }

    // ---------------- public control ----------------
    fun selectChannel(ch: Channel) {
        if (ch == channel && calls.isNotEmpty()) return
        val wasLive = live
        stopAll()
        channel = ch
        loadRecent { if (wasLive) startLive() }
    }

    fun onShow() {
        if (calls.isEmpty() && !loading) loadRecent(null)
    }

    fun onHide() { stopAll() }

    fun release() {
        stopAll()
        try { mp.release() } catch (e: Exception) {}
    }

    fun toggleLive() {
        if (live) stopAll() else startLive()
    }

    fun startLive() {
        if (live) return
        liveWanted = true
        // Fresh list first, so the catch-up call really is the newest one.
        loadRecent {
            if (!liveWanted) return@loadRecent
            live = true
            queue.clear()
            seenIds.clear()
            for (c in calls) seenIds.add(c.id)
            val latest = calls.firstOrNull()
            if (latest != null) {
                lastTime = latest.timeMs
                queue.add(latest)
            } else lastTime = System.currentTimeMillis()
            pushStatus()
            listener?.onPlayingChanged()
            main.removeCallbacks(pollRunnable)
            main.post(pollRunnable)
            advance()
        }
    }

    fun stopAll() {
        liveWanted = false
        live = false
        main.removeCallbacks(pollRunnable)
        queue.clear()
        playGen++
        playing = null
        playingMode = null
        try { mp.reset() } catch (e: Exception) {}
        pushStatus()
        listener?.onPlayingChanged()
    }

    fun replay(c: ScanCall) {
        val p = playing
        if (p != null && p.id == c.id) {
            if (playingMode == "live") return            // already hearing it live
            try { if (mp.isPlaying) mp.pause() else mp.start() } catch (e: Exception) {}
            listener?.onPlayingChanged()
            return
        }
        stopAll()                                          // replay stops live — one thing at a time
        play(c, "replay")
    }

    // ---------------- share: the recording itself, never a link ----------------
    private val shareHttp = OkHttpClient()

    /**
     * Downloads the call's audio into a transient cache file
     * (cacheDir/share/<channel>-<talkgroup>-<hhmm>.m4a) so it can be shared
     * as a voice note. The share folder is wiped before each download —
     * files live only long enough to hand to the share target. The callback
     * runs on the main thread with the file, or null on ANY failure (the UI
     * then sends nothing — there is no link fallback).
     */
    fun downloadForShare(c: ScanCall, cb: (File?) -> Unit) {
        thread {
            var out: File? = null
            try {
                val dir = File(ctx.cacheDir, "share")
                if (dir.exists()) dir.listFiles()?.forEach { try { it.delete() } catch (e: Exception) {} }
                dir.mkdirs()
                val name = c.ch + "-" + c.tgNum + "-" + shareTimeFmt.format(Date(c.timeMs)) + ".m4a"
                val f = File(dir, name)
                val req = Request.Builder().url(c.url).header("User-Agent", "DispatchApp").build()
                shareHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("HTTP " + resp.code)
                    val body = resp.body ?: throw Exception("empty body")
                    body.byteStream().use { input -> f.outputStream().use { input.copyTo(it) } }
                }
                if (f.length() > 0) out = f
            } catch (e: Exception) { out = null }
            val result = out
            main.post { cb(result) }
        }
    }

    fun tgName(c: ScanCall): String = tgNames[c.sys]?.get(c.tgNum) ?: ("TG " + c.tgNum)

    fun statusText(): String {
        val p = playing
        if (live && p != null && playingMode == "live") {
            val tag = if (channel == Channel.ALL) Channel.labelOf(p.ch) + " · " else ""
            return "LIVE — playing: " + tag + tgName(p) + " · " + fmtTime(p.timeMs) +
                if (queue.isNotEmpty()) " · " + queue.size + " waiting" else ""
        }
        if (live) return "LIVE — listening…"
        if (p != null && playingMode == "replay") {
            val tag = if (channel == Channel.ALL) Channel.labelOf(p.ch) + " · " else ""
            return "Playing: " + tag + tgName(p) + " · " + fmtTime(p.timeMs)
        }
        return if (calls.isEmpty()) "Pick a channel, then tap LISTEN."
        else "Tap LISTEN to hear new calls as they come in — or tap any call below to hear it again."
    }

    // ---------------- playback core ----------------
    private fun play(c: ScanCall, mode: String) {
        val gen = ++playGen
        playing = c
        playingMode = mode
        seenIds.add(c.id)
        try {
            mp.reset()
            mp.setDataSource(c.url)
            mp.setOnPreparedListener { m ->
                if (gen == playGen && playing?.id == c.id) {
                    try { m.start() } catch (e: Exception) { currentDone() }
                }
            }
            mp.prepareAsync()
        } catch (e: Exception) { currentDone(); return }
        pushStatus()
        listener?.onPlayingChanged()
        listener?.onCallsChanged()
    }

    /** The single handoff point: the current call ended or failed — move on. */
    private fun currentDone() {
        if (playing == null) return
        if (playingMode == "live") { advance(); return }
        playing = null
        playingMode = null
        playGen++
        try { mp.reset() } catch (e: Exception) {}
        pushStatus()
        listener?.onPlayingChanged()
        listener?.onCallsChanged()
    }

    private fun advance() {
        if (queue.isEmpty()) {
            playing = null
            playingMode = null
            pushStatus()
            listener?.onPlayingChanged()
            listener?.onCallsChanged()
            return
        }
        play(queue.removeAt(0), "live")
    }

    private fun pushStatus() { listener?.onStatus(statusText()) }

    // ---------------- live poll ----------------
    private fun poll() {
        if (!live || polling) return
        polling = true
        val ch = channel
        thread {
            val fresh = ArrayList<ScanCall>()
            try {
                for (sys in ch.systems) {
                    val j = getJson(BASE + "/" + sys + "/calls?time=" + URLEncoder.encode(iso(lastTime), "UTF-8"))
                    val arr = j.optJSONArray("calls") ?: continue
                    for (i in 0 until arr.length()) {
                        val c = parseCall(sys, arr.getJSONObject(i)) ?: continue
                        if (ch.accepts(sys, c.tgNum)) fresh.add(c)
                    }
                }
            } catch (e: Exception) { /* next poll retries */ }
            main.post {
                polling = false
                if (!live || channel != ch) return@post
                // The /calls endpoint ignores its time param — the watermark is
                // enforced HERE, and it only moves forward.
                val refs = ArrayList<ScanCall>()
                refs.addAll(calls); refs.addAll(queue); playing?.let { refs.add(it) }
                val batch = ArrayList<ScanCall>()
                for (c in fresh.filter { it.timeMs > lastTime && !seenIds.contains(it.id) }.sortedBy { it.timeMs }) {
                    if (refs.any { sameCall(it, c) }) continue
                    if (batch.any { sameCall(it, c) }) continue   // twins inside one batch play once
                    batch.add(c)
                }
                if (batch.isNotEmpty()) {
                    for (c in batch) seenIds.add(c.id)
                    lastTime = maxOf(lastTime, batch[batch.size - 1].timeMs)
                    queue.addAll(batch)
                    calls.addAll(0, batch.sortedByDescending { it.timeMs })
                    trimCalls()
                    listener?.onCallsChanged()
                    pushStatus()
                    if (playing == null) advance()
                }
            }
        }
    }

    // ---------------- recent list ----------------
    fun loadRecent(after: (() -> Unit)?) {
        if (loading) { after?.invoke(); return }
        loading = true
        val ch = channel
        thread {
            val got = ArrayList<ScanCall>()
            try {
                for (sys in ch.systems) ensureTgNames(sys)
                for (sys in ch.systems) {
                    var before = System.currentTimeMillis() + 1000
                    var pages = 0
                    while (pages < 3) {
                        pages++
                        val j = getJson(BASE + "/" + sys + "/calls/older?time=" + before)
                        val arr = j.optJSONArray("calls") ?: break
                        if (arr.length() == 0) break
                        var oldest = Long.MAX_VALUE
                        for (i in 0 until arr.length()) {
                            val raw = arr.getJSONObject(i)
                            val c = parseCall(sys, raw) ?: continue
                            if (c.timeMs < oldest) oldest = c.timeMs
                            if (ch.accepts(sys, c.tgNum)) got.add(c)
                        }
                        if (arr.length() < 50 || oldest == Long.MAX_VALUE) break
                        before = oldest
                        if (got.size >= 50) break
                    }
                }
            } catch (e: Exception) { /* keep whatever we have; UI shows the empty note */ }
            main.post {
                loading = false
                if (channel != ch) { after?.invoke(); return@post }
                val byId = HashSet<String>()
                val dedup = ArrayList<ScanCall>()
                for (c in got.sortedByDescending { it.timeMs }) {
                    if (!byId.add(c.id)) continue
                    if (dedup.any { sameCall(it, c) }) continue
                    dedup.add(c)
                }
                calls.clear()
                calls.addAll(dedup)
                trimCalls()
                listener?.onCallsChanged()
                pushStatus()
                after?.invoke()
            }
        }
    }

    private fun trimCalls() {
        while (calls.size > LIST_CAP) calls.removeAt(calls.size - 1)
    }

    // ---------------- OpenMHz plumbing ----------------
    private fun ensureTgNames(sys: String) {
        if (tgNames.containsKey(sys)) return
        val map = HashMap<Int, String>()
        try {
            val j = getJson(BASE + "/" + sys + "/talkgroups")
            val tgs = j.optJSONObject("talkgroups") ?: return
            val keys = tgs.keys()
            while (keys.hasNext()) {
                val t = tgs.optJSONObject(keys.next()) ?: continue
                val num = t.optInt("num", -1)
                if (num < 0) continue
                val name = t.optString("description").ifEmpty { t.optString("alpha") }
                if (name.isNotEmpty()) map[num] = name
            }
        } catch (e: Exception) { /* names are a nicety — TG numbers still show */ }
        tgNames[sys] = map
    }

    private fun parseCall(sys: String, o: JSONObject): ScanCall? {
        val id = o.optString("_id")
        val url = o.optString("url")
        if (id.isEmpty() || url.isEmpty()) return null
        val tg = o.optInt("talkgroupNum", -1)
        val chKey = Channel.classify(sys, tg) ?: return null
        val timeMs = parseTime(o.optString("time"))
        if (timeMs <= 0) return null
        val units = ArrayList<String>()
        val src = o.optJSONArray("srcList")
        if (src != null) {
            for (i in 0 until src.length()) {
                val tag = (src.optJSONObject(i)?.optString("tag") ?: "").replace(Regex("\\s+"), " ").trim()
                if (tag.isNotEmpty() && !units.contains(tag)) units.add(tag)
                if (units.size >= 3) break
            }
        }
        return ScanCall(id, sys, chKey, tg, timeMs, o.optInt("len", 0), url, units)
    }

    private fun getJson(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 12000
        c.readTimeout = 12000
        c.setRequestProperty("User-Agent", "DispatchApp")
        val text = c.inputStream.bufferedReader().readText()
        return JSONObject(text)
    }

    companion object {
        private const val BASE = "https://api.openmhz.com"
        private const val LIST_CAP = 80

        /** Simulcast dedupe: same transmission, different talkgroup/id —
         *  start times within 3s AND durations within 2s = the same call. */
        fun sameCall(a: ScanCall, b: ScanCall): Boolean {
            if (a.id == b.id) return true
            if (abs(a.timeMs - b.timeMs) > 3000) return false
            return abs(a.lenSec - b.lenSec) <= 2
        }

        private val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        fun iso(ms: Long): String = isoFmt.format(Date(ms))

        private val timeFmt = SimpleDateFormat("h:mm a", Locale.US)
        fun fmtTime(ms: Long): String = timeFmt.format(Date(ms))

        private val shareTimeFmt = SimpleDateFormat("HHmm", Locale.US)

        fun parseTime(s: String): Long {
            if (s.isEmpty()) return 0
            for (pat in arrayOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
                try {
                    val f = SimpleDateFormat(pat, Locale.US)
                    f.timeZone = TimeZone.getTimeZone("UTC")
                    return f.parse(s)?.time ?: 0
                } catch (e: Exception) { /* try the next pattern */ }
            }
            return 0
        }
    }
}
