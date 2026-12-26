package com.mixdj.studio

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.*

/** 8D + reverb + bass + beat punch. Output is always stereo 16-bit. */
class Fx : BaseAudioProcessor() {
    @Volatile var d8 = 0f
    @Volatile var reverb = 0f
    @Volatile var bass = 0f
    @Volatile var beat = 0f
    @Volatile var gain = 1f
    @Volatile var size = 1f
    @Volatile var time = 0.6f
    private val ear = arrayOf(FloatArray(128), FloatArray(128))
    private val muffled = FloatArray(2)
    private var earAt = 0
    private var channels = 2
    private var rate = 44100
    private var combs = arrayOf<FloatArray>()
    private var passes = arrayOf<FloatArray>()
    private val at = IntArray(8)
    private val passAt = IntArray(4)
    private val damp = FloatArray(8)
    private var phase = 0.0
    private val low = FloatArray(2)
    private val low2 = FloatArray(2)
    private var fast = 0f
    private var slow = 0f
    private var punch = 1f
    private var limiter = 1f
    // Values in use: they glide to the targets so moving a slider never clicks
    private val now = floatArrayOf(0f, 0f, 0f, 0f, 1f, 1f, 0.6f)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount > 2)
            throw UnhandledAudioFormatException(inputAudioFormat)
        channels = inputAudioFormat.channelCount
        rate = inputAudioFormat.sampleRate
        val ms = floatArrayOf(29.7f, 37.1f, 41.1f, 43.7f, 30.9f, 38.3f, 42.3f, 44.9f)
        combs = Array(8) { FloatArray((ms[it] * rate / 1000).toInt()) }
        val short = floatArrayOf(12.6f, 5.1f, 13.1f, 5.6f)
        passes = Array(4) { FloatArray((short[it] * rate / 1000).toInt()) }
        at.fill(0)
        passAt.fill(0)
        return AudioFormat(rate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / (2 * channels)
        if (frames == 0) return
        val out = replaceOutputBuffer(frames * 4)
        val coef = (2 * PI * 150 / rate).toFloat()
        val lag = (rate * 0.0006f).toInt().coerceAtMost(127)
        val s = FloatArray(2)
        val target = floatArrayOf(d8, reverb, bass, beat, gain, size, time)
        repeat(frames) {
            for (i in now.indices) now[i] += (target[i] - now[i]) * 0.001f
            val (wide, room, boost, kick, volume) = now
            val feedback = (0.7f + now[6] * 0.15f + (now[5] - 1f) * 0.08f).coerceIn(0.6f, 0.88f)
            val feed = sqrt(1f - feedback * feedback) * 0.5f
            s[0] = inputBuffer.short / 32768f
            s[1] = if (channels == 2) inputBuffer.short / 32768f else s[0]
            val level = abs(s[0] + s[1]) / 2
            fast += (level - fast) * 0.002f
            slow += (level - slow) * 0.0001f
            punch += (1f + kick * ((fast - slow) * 2f).coerceIn(0f, 0.35f) - punch) * 0.002f
            for (ch in 0..1) {
                low[ch] += coef * (s[ch] - low[ch])
                low2[ch] += coef * (low[ch] - low2[ch])
                val dry = (s[ch] + low2[ch] * boost) / (1f + boost * 0.3f) * punch
                var wet = 0f
                for (k in ch * 4 until ch * 4 + 4) {
                    val line = combs[k]
                    val d = line[at[k]]
                    // Damping removes the metallic ringing from the echoes
                    damp[k] = d * 0.65f + damp[k] * 0.35f
                    line[at[k]] = dry * feed + damp[k] * feedback
                    at[k] = (at[k] + 1) % line.size
                    wet += d
                }
                for (k in ch * 2 until ch * 2 + 2) {
                    val line = passes[k]
                    val d = line[passAt[k]]
                    line[passAt[k]] = wet + d * 0.5f
                    passAt[k] = (passAt[k] + 1) % line.size
                    wet = d - wet * 0.5f
                }
                s[ch] = dry * (1f - room * 0.25f) + wet * room * 0.6f
            }
            phase = (phase + 2 * PI * 0.125 / rate) % (2 * PI)
            val pan = sin(phase).toFloat() * wide
            for (ch in 0..1) {
                ear[ch][earAt] = s[ch]
                val far = if (ch == 0) max(0f, pan) else max(0f, -pan)
                muffled[ch] += 0.25f * (ear[ch][(earAt - lag + 128) % 128] - muffled[ch])
                s[ch] = s[ch] * (1f - far) + muffled[ch] * far
            }
            earAt = (earAt + 1) % 128
            val l = s[0] * (1f - max(0f, pan) * 0.85f) * volume
            val r = s[1] * (1f + min(0f, pan) * 0.85f) * volume
            // Turns the volume down on peaks instead of bending the wave
            val peak = max(abs(l), abs(r))
            val safe = if (peak > 0.97f) 0.97f / peak else 1f
            limiter = if (safe < limiter) safe else min(safe, limiter + (1f - limiter) * 0.00008f)
            out.putShort((l * limiter * 32767).toInt().toShort())
            out.putShort((r * limiter * 32767).toInt().toShort())
        }
        out.flip()
    }

    override fun onFlush() {
        floatArrayOf(d8, reverb, bass, beat, gain, size, time).copyInto(now)
        combs.forEach { it.fill(0f) }
        passes.forEach { it.fill(0f) }
        damp.fill(0f)
        low.fill(0f)
        low2.fill(0f)
        ear.forEach { it.fill(0f) }
        muffled.fill(0f)
        limiter = 1f
        punch = 1f
    }
}

fun Fx.apply(p: Project) { d8 = p.d8; reverb = p.reverb; bass = p.bass; beat = p.beat; size = p.size; time = p.time }
