package com.dispatch.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.concurrent.thread
import kotlin.math.sin

/**
 * The incoming ring-all alert: the classic two-tone sequential pager alert
 * used by fire / EMS dispatch (Hatzolah-style) — a steady high tone (~1s),
 * then a steady lower tone (~2s), played twice through. Matches the console's
 * alertTone(). Synthesized locally; nothing is recorded or stored.
 */
object AlertTone {
    private const val SR = 16000

    fun play(ctx: Context) {
        thread {
            try {
                val pcm = build()
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(SR).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()
                track.write(pcm, 0, pcm.size)
                track.play()
                // block until done, then release
                val ms = (pcm.size * 1000L) / SR
                Thread.sleep(ms + 200)
                track.stop()
                track.release()
            } catch (e: Exception) {}
        }
    }

    private fun build(): ShortArray {
        val out = ArrayList<Short>()
        fun tone(freq: Double, secs: Double) {
            val n = (SR * secs).toInt()
            for (i in 0 until n) {
                val env = when {
                    i < SR * 0.03 -> i / (SR * 0.03)          // fade in
                    i > n - SR * 0.06 -> (n - i) / (SR * 0.06) // fade out
                    else -> 1.0
                }
                out.add((sin(2.0 * Math.PI * freq * i / SR) * 0.5 * 32767 * env).toInt().toShort())
            }
        }
        fun silence(secs: Double) {
            repeat((SR * secs).toInt()) { out.add(0) }
        }
        repeat(2) {
            tone(1000.0, 1.0)   // tone A — steady, 1s
            silence(0.15)
            tone(750.0, 2.0)    // tone B — lower, steady, 2s
            silence(0.3)
        }
        return out.toShortArray()
    }
}
