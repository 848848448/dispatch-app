package com.dispatch.app

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Gateway radio recorder (dispatcher app, gateway mode).
 *
 * While gateway mode is ON, this watches the phone's microphone route —
 * the same audio path the gateway radio feeds (cable / Bluetooth /
 * speaker) — with a VOX: when the level crosses the threshold a segment
 * starts (with ~1 s of pre-roll from a ring buffer, so the beginning of
 * a transmission is not clipped), and it ends after ~1.2 s of silence
 * (120 s hard cap). Each segment is encoded to AAC/M4A and uploaded to
 * POST /api/rec as a voice note.
 *
 * WHO spoke: a fleet radio chirps its ANI number (DTMF) at the start of
 * every transmission (PTT-ID, programmed into the radios). The first
 * ~1.5 s of each segment is run through a Goertzel DTMF decode; decoded
 * digits make who = "Radio N". No ANI heard -> who = "Radio".
 *
 * AUDIO SOURCE CHOICE: the WebRTC gateway uplink (VoiceClient's
 * JavaAudioDeviceModule) does not expose raw samples to the app, so —
 * as designed — this recorder taps the mic route independently with
 * AudioRecord (VOICE_COMMUNICATION, MIC fallback) while gateway mode is
 * active. Both captures run at once; on most phones both hear the
 * radio, but a phone that hands the mic to a single consumer could
 * starve one of them — unproven until a real gateway radio is attached.
 *
 * Uploads are queued on disk (cacheDir/recqueue) and retried; a file is
 * dropped after 3 failed tries so a dead network can't grow the queue
 * forever. Nothing is recorded while gateway mode is off.
 */
class GatewayRecorder(private val ctx: Context, private val token: String) {

    interface Listener {
        /** A segment is being captured right now (show the ● indicator). */
        fun onCapturing(capturing: Boolean)
        /** Human-readable status worth surfacing (mic problems). */
        fun onStatus(text: String)
    }

    var listener: Listener? = null

    @Volatile private var running = false
    private var worker: Thread? = null
    private val main = Handler(Looper.getMainLooper())
    private val flushing = AtomicBoolean(false)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    companion object {
        private const val TAG = "GatewayRecorder"
        private const val SAMPLE_RATE = 16000
        private const val CHUNK = 320                 // 20 ms per read
        private const val RING_SAMPLES = SAMPLE_RATE  // 1 s pre-roll
        private const val HEAD_SAMPLES = SAMPLE_RATE * 3 / 2  // 1.5 s ANI window
        private const val THRESH = 800.0              // VOX trigger, RMS of PCM16
        private const val HANG_MS = 1200              // silence that ends a segment
        private const val MAX_SEG_MS = 120000         // hard cap per segment
        private const val MIN_SEG_MS = 600            // shorter = a click, drop it
        private const val BIT_RATE = 24000            // AAC: ~3 KB/s, 120 s ≈ 360 KB < 400 KB cap
        private const val MAX_TRIES = 3
    }

    fun start() {
        if (running) return
        running = true
        worker = thread(name = "GatewayRecorder") { recordLoop() }
        flushQueue()
    }

    fun stop() {
        running = false
        try { worker?.interrupt() } catch (e: Exception) {}
        worker = null
    }

    private fun queueDir(): File {
        val d = File(ctx.cacheDir, "recqueue")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun postCap(b: Boolean) { main.post { listener?.onCapturing(b) } }
    private fun postStatus(t: String) { main.post { listener?.onStatus(t) } }

    // ---------------- capture loop ----------------
    private fun recordLoop() {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufBytes = maxOf(if (minBuf > 0) minBuf else 4096, CHUNK * 8)
        var rec: AudioRecord? = null
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.MIC)) {
            try {
                val r = AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes)
                if (r.state == AudioRecord.STATE_INITIALIZED) { rec = r; break }
                r.release()
            } catch (e: Exception) { /* try the next source */ }
        }
        if (rec == null) {
            postStatus("Gateway recording: microphone unavailable — check the mic permission.")
            running = false
            return
        }

        val ring = ShortArray(RING_SAMPLES)
        var ringPos = 0
        var ringCount = 0
        val chunk = ShortArray(CHUNK)

        var capturing = false
        var baos: ByteArrayOutputStream? = null
        var head = ShortArray(HEAD_SAMPLES)
        var headCount = 0
        var silenceMs = 0
        var segMs = 0
        var segStartMs = 0L

        fun append(s: Short) {
            val b = baos ?: return
            b.write(s.toInt() and 0xFF)
            b.write((s.toInt() shr 8) and 0xFF)
            if (headCount < HEAD_SAMPLES) { head[headCount] = s; headCount++ }
        }

        try {
            rec.startRecording()
            while (running) {
                val read = rec.read(chunk, 0, chunk.size)
                if (read <= 0) { Thread.sleep(10); continue }
                var sum = 0.0
                for (i in 0 until read) {
                    val v = chunk[i].toDouble()
                    sum += v * v
                    ring[ringPos] = chunk[i]
                    ringPos = (ringPos + 1) % RING_SAMPLES
                    if (ringCount < RING_SAMPLES) ringCount++
                }
                val rms = sqrt(sum / read)
                val chunkMs = read * 1000 / SAMPLE_RATE
                if (!capturing) {
                    if (rms >= THRESH) {
                        capturing = true
                        silenceMs = 0
                        baos = ByteArrayOutputStream()
                        head = ShortArray(HEAD_SAMPLES)
                        headCount = 0
                        // Pre-roll: everything the ring holds (it already
                        // includes the chunk that tripped the VOX).
                        val n = ringCount
                        val startIdx = (ringPos - n + RING_SAMPLES) % RING_SAMPLES
                        segStartMs = System.currentTimeMillis() - n * 1000L / SAMPLE_RATE
                        for (i in 0 until n) append(ring[(startIdx + i) % RING_SAMPLES])
                        segMs = n * 1000 / SAMPLE_RATE
                        postCap(true)
                    }
                } else {
                    for (i in 0 until read) append(chunk[i])
                    segMs += chunkMs
                    silenceMs = if (rms < THRESH) silenceMs + chunkMs else 0
                    if (silenceMs >= HANG_MS || segMs >= MAX_SEG_MS) {
                        capturing = false
                        postCap(false)
                        val doneBaos = baos; baos = null
                        val doneHead = head; val doneHeadCount = headCount
                        val doneStart = segStartMs; val doneMs = segMs
                        if (doneBaos != null && doneMs >= MIN_SEG_MS) {
                            thread(name = "GatewayRecEncode") { finishSegment(doneBaos, doneHead, doneHeadCount, doneStart, doneMs) }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "record loop ended", e)
        } finally {
            try { rec.stop() } catch (e: Exception) {}
            try { rec.release() } catch (e: Exception) {}
            if (capturing) postCap(false)
        }
    }

    // ---------------- segment finish: ANI decode + encode + queue ----------------
    private fun finishSegment(baos: ByteArrayOutputStream, head: ShortArray, headCount: Int, startMs: Long, segMs: Int) {
        val raw = baos.toByteArray()
        if (raw.size < 2) return
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val shorts = ShortArray(bb.remaining() / 2)
        bb.asShortBuffer().get(shorts)
        val digits = decodeAni(head, headCount)
        val who = if (digits.isNotEmpty()) "Radio $digits" else "Radio"
        val secs = ((segMs + 500) / 1000).coerceAtLeast(1)
        val ts = startMs / 1000
        val name = "rec_" + ts + "_" + secs + "_" + URLEncoder.encode(who, "UTF-8") + "_t0.m4a"
        val f = File(queueDir(), name)
        if (encodeM4a(shorts, f)) flushQueue()
        else { try { f.delete() } catch (e: Exception) {} }
    }

    /** Goertzel DTMF decode over the first ~1.5 s: the caller's ANI digits. */
    private fun decodeAni(samples: ShortArray, count: Int): String {
        val win = 640 // 40 ms at 16 kHz
        if (count < win) return ""
        val rows = doubleArrayOf(697.0, 770.0, 852.0, 941.0)
        val cols = doubleArrayOf(1209.0, 1336.0, 1477.0, 1633.0)
        val grid = arrayOf(
            charArrayOf('1', '2', '3', 'A'),
            charArrayOf('4', '5', '6', 'B'),
            charArrayOf('7', '8', '9', 'C'),
            charArrayOf('*', '0', '#', 'D')
        )
        val out = StringBuilder()
        var off = 0
        while (off + win <= count && out.length < 5) {
            val rm = DoubleArray(4); val cm = DoubleArray(4)
            for (i in 0..3) {
                rm[i] = goertzel(samples, off, win, rows[i])
                cm[i] = goertzel(samples, off, win, cols[i])
            }
            val r = argMax(rm); val c = argMax(cm)
            val rSecond = secondMax(rm, r); val cSecond = secondMax(cm, c)
            val magOk = rm[r] > 150000.0 && cm[c] > 150000.0
            val selOk = rm[r] > 1.8 * rSecond && cm[c] > 1.8 * cSecond
            val twistOk = rm[r] < 4 * cm[c] && cm[c] < 4 * rm[r]
            if (magOk && selOk && twistOk) {
                val d = grid[r][c]
                if (d in '0'..'9' && (out.isEmpty() || out[out.length - 1] != d)) out.append(d)
            }
            off += win
        }
        return out.toString()
    }

    private fun argMax(a: DoubleArray): Int {
        var best = 0
        for (i in a.indices) if (a[i] > a[best]) best = i
        return best
    }

    private fun secondMax(a: DoubleArray, skip: Int): Double {
        var best = 0.0
        for (i in a.indices) if (i != skip && a[i] > best) best = a[i]
        return best
    }

    private fun goertzel(samples: ShortArray, offset: Int, len: Int, freq: Double): Double {
        val k = len * freq / SAMPLE_RATE
        val w = 2.0 * PI * k / len
        val coeff = 2.0 * cos(w)
        var s1 = 0.0
        var s2 = 0.0
        for (i in 0 until len) {
            val s0 = samples[offset + i] + coeff * s1 - s2
            s2 = s1
            s1 = s0
        }
        return sqrt(s1 * s1 + s2 * s2 - coeff * s1 * s2)
    }

    // ---------------- PCM -> AAC/M4A (MediaCodec + MediaMuxer) ----------------
    private fun encodeM4a(pcm: ShortArray, outFile: File): Boolean {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec.start()

            val bytes = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val v = pcm[i].toInt()
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            val info = MediaCodec.BufferInfo()
            var track = -1
            var muxerStarted = false
            var inputOffset = 0
            var samplesFed = 0L
            var inputDone = false
            var outputDone = false
            var guard = 0
            while (!outputDone && ++guard < 20000) {
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10000)
                    if (idx >= 0) {
                        val inBuf = codec.getInputBuffer(idx)!!
                        inBuf.clear()
                        val remaining = bytes.size - inputOffset
                        if (remaining <= 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val n = minOf(remaining, inBuf.capacity())
                            inBuf.put(bytes, inputOffset, n)
                            val ptsUs = samplesFed * 1000000L / SAMPLE_RATE
                            codec.queueInputBuffer(idx, 0, n, ptsUs, 0)
                            inputOffset += n
                            samplesFed += n / 2
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && muxerStarted) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(track, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            return muxerStarted && outFile.length() > 0
        } catch (e: Exception) {
            Log.w(TAG, "encode failed", e)
            return false
        } finally {
            try { codec?.stop() } catch (e: Exception) {}
            try { codec?.release() } catch (e: Exception) {}
            try { muxer?.stop() } catch (e: Exception) {}
            try { muxer?.release() } catch (e: Exception) {}
        }
    }

    // ---------------- upload queue (max 3 tries, then drop) ----------------
    private fun flushQueue() {
        if (!flushing.compareAndSet(false, true)) return
        thread(name = "GatewayRecUpload") {
            try {
                val dir = queueDir()
                val files = (dir.listFiles() ?: emptyArray())
                    .filter { it.name.startsWith("rec_") && it.name.endsWith(".m4a") }
                    .sortedBy { it.name }
                for (f in files) {
                    // rec_<ts>_<secs>_<whoEnc>_t<tries>.m4a
                    val parts = f.name.removeSuffix(".m4a").split("_")
                    if (parts.size < 5) { try { f.delete() } catch (e: Exception) {}; continue }
                    val ts = parts[1]
                    val secs = parts[2]
                    val whoEnc = parts[3]
                    val who = try { URLDecoder.decode(whoEnc, "UTF-8") } catch (e: Exception) { "Radio" }
                    val tries = parts[4].removePrefix("t").toIntOrNull() ?: 0
                    if (upload(f, who, secs, ts)) {
                        try { f.delete() } catch (e: Exception) {}
                    } else if (tries + 1 >= MAX_TRIES) {
                        Log.w(TAG, "dropping recording after $MAX_TRIES failed uploads: " + f.name)
                        try { f.delete() } catch (e: Exception) {}
                    } else {
                        try { f.renameTo(File(dir, "rec_" + ts + "_" + secs + "_" + whoEnc + "_t" + (tries + 1) + ".m4a")) } catch (e: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "upload flush failed", e)
            } finally {
                flushing.set(false)
            }
        }
    }

    private fun upload(f: File, who: String, secs: String, ts: String): Boolean {
        return try {
            val url = Api.BASE + "/api/rec?who=" + URLEncoder.encode(who, "UTF-8") +
                "&secs=" + secs + "&ts=" + ts
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $token")
                .post(f.asRequestBody("audio/mp4".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }
}
