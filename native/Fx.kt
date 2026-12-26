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
    private val at = IntArray(8)
    private var phase = 0.0
    private val low = FloatArray(2)
    private var fast = 0f
    private var slow = 0f

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount > 2)
            throw UnhandledAudioFormatException(inputAudioFormat)
        channels = inputAudioFormat.channelCount
        rate = inputAudioFormat.sampleRate
        val ms = floatArrayOf(29.7f, 37.1f, 41.1f, 43.7f, 30.9f, 38.3f, 42.3f, 44.9f)
        combs = Array(8) { FloatArray((ms[it] * 1.5f * rate / 1000).toInt()) }
        at.fill(0)
        return AudioFormat(rate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / (2 * channels)
        if (frames == 0) return
        val out = replaceOutputBuffer(frames * 4)
        val coef = (2 * PI * 150 / rate).toFloat()
        val s = FloatArray(2)
        repeat(frames) {
            s[0] = inputBuffer.short / 32768f
            s[1] = if (channels == 2) inputBuffer.short / 32768f else s[0]
            val level = abs(s[0] + s[1]) / 2
            fast += (level - fast) * 0.01f
            slow += (level - slow) * 0.0002f
            val punch = 1f + beat * (fast - slow).coerceIn(0f, 0.4f) * 2f
            for (ch in 0..1) {
                low[ch] += coef * (s[ch] - low[ch])
                var v = (s[ch] + low[ch] * bass * 1.5f) * punch
                var wet = 0f
                for (k in ch * 4 until ch * 4 + 4) {
                    val line = combs[k]
                    val length = (line.size * size / 1.5f).toInt().coerceIn(1, line.size)
                    if (at[k] >= length) at[k] = 0
                    val d = line[at[k]]
                    wet += d
                    line[at[k]] = v * 0.3f + d * (0.6f + time * 0.28f)
                    at[k] = (at[k] + 1) % length
                }
                v += wet * reverb * 0.6f
                s[ch] = v
            }
            phase = (phase + 2 * PI * 0.125 / rate) % (2 * PI)
            val pan = sin(phase).toFloat() * d8
            // The far ear hears a slightly later, duller copy (about 0.6 ms)
            val lag = (rate * 0.0006f).toInt().coerceAtMost(127)
            for (ch in 0..1) {
                ear[ch][earAt] = s[ch]
                val far = if (ch == 0) max(0f, pan) else max(0f, -pan)
                muffled[ch] += 0.25f * (ear[ch][(earAt - lag + 128) % 128] - muffled[ch])
                s[ch] = s[ch] * (1f - far) + muffled[ch] * far
            }
            earAt = (earAt + 1) % 128
            val l = s[0] * (1f - max(0f, pan) * 0.85f)
            val r = s[1] * (1f + min(0f, pan) * 0.85f)
            out.putShort((limit(l * gain) * 32767).toInt().toShort())
            out.putShort((limit(r * gain) * 32767).toInt().toShort())
        }
        out.flip()
    }

    /** Rounds off peaks instead of clipping them when many effects stack up. */
    private fun limit(v: Float): Float {
        val a = abs(v)
        return if (a <= 0.8f) v else sign(v) * (0.8f + 0.2f * tanh((a - 0.8f) / 0.2f))
    }

    override fun onFlush() {
        combs.forEach { it.fill(0f) }
        low.fill(0f)
        ear.forEach { it.fill(0f) }
        muffled.fill(0f)
    }
}

fun Fx.apply(p: Project) { d8 = p.d8; reverb = p.reverb; bass = p.bass; beat = p.beat; size = p.size; time = p.time }
