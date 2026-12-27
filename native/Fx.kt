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
    private val ear = arrayOf(FloatArray(256), FloatArray(256))
    @Volatile var orbit = 0.125f // turns per second
    private val shade = FloatArray(2)
    private val rear = FloatArray(2)
    private val centre = FloatArray(2)
    private val centre2 = FloatArray(2)
    private var earAt = 0
    private var channels = 2
    private var rate = 44100
    // Stereo reverb: 8 damped combs + 4 all-passes per side, fed through pre-delay and filters
    private var combs = arrayOf<FloatArray>()
    private var passes = arrayOf<FloatArray>()
    private var pre = arrayOf<FloatArray>()
    private var preAt = 0
    private val at = IntArray(16)
    private val passAt = IntArray(8)
    private val damp = FloatArray(16)
    private val gains = FloatArray(16)
    private val feeds = FloatArray(16)
    private val sendLow = FloatArray(2)
    private val sendTop = FloatArray(2)
    private val send = FloatArray(2)
    private val tail = FloatArray(2)
    private var envelope = 0f
    private var phase = 0.0
    private val low = FloatArray(2)
    private val low2 = FloatArray(2)
    // Kick engine: low band, hit detector and a synthesized sub layer
    private val kickLow = FloatArray(2)
    private val kickLow2 = FloatArray(2)
    private var fast = 0f
    private var slow = 0f
    private var thump = 0f
    private var subLevel = 0f
    private var subGain = 0f
    private var subPhase = 0.0
    private var sinceHit = 0
    private var limiter = 1f
    // Values in use: they glide to the targets so moving a slider never clicks
    private val now = floatArrayOf(0f, 0f, 0f, 0f, 1f, 1f, 0.6f)

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount > 2)
            throw UnhandledAudioFormatException(inputAudioFormat)
        channels = inputAudioFormat.channelCount
        rate = inputAudioFormat.sampleRate
        // Freeverb tunings (samples at 44.1 kHz); the right side is offset for width
        val comb = intArrayOf(1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617)
        val allPass = intArrayOf(556, 441, 341, 225)
        fun scaled(n: Int) = (n.toLong() * rate / 44100).toInt()
        combs = Array(16) { FloatArray(scaled(comb[it % 8] + it / 8 * 23)) }
        passes = Array(8) { FloatArray(scaled(allPass[it % 4] + it / 4 * 23)) }
        pre = Array(2) { FloatArray(rate / 10) }
        preAt = 0
        at.fill(0)
        passAt.fill(0)
        return AudioFormat(rate, 2, C.ENCODING_PCM_16BIT)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val frames = inputBuffer.remaining() / (2 * channels)
        if (frames == 0) return
        val out = replaceOutputBuffer(frames * 4)
        val coef = (2 * PI * 150 / rate).toFloat()
        val s = FloatArray(2)
        val target = floatArrayOf(d8, reverb, bass, beat, gain, size, time)
        // Decay time in seconds: each comb gets the gain that reaches -60 dB after it
        val rt60 = (0.8f + now[6] * 3f) * now[5]
        for (k in 0 until 16) {
            gains[k] = 10f.pow(-3f * combs[k].size / (rt60 * rate))
            feeds[k] = sqrt(1f - gains[k] * gains[k]) * 0.35f
        }
        val preDelay = (rate * 0.024f * now[5]).toInt().coerceIn(1, pre[0].size - 1)
        val lowCut = (2 * PI * 220 / rate).toFloat()
        val highCut = 1f - exp(-2 * PI * 7500 / rate).toFloat()
        fun follow(ms: Float) = 1f - exp(-1000f / (ms * rate))
        val kickCut = follow(1.3f) // about 120 Hz
        val fastUp = follow(2f)
        val fastDown = follow(60f)
        val slowUp = follow(45f)
        val slowDown = follow(220f)
        val thumpUp = follow(3f)
        val thumpDown = follow(90f)
        val subFade = exp(-1000f / (110f * rate))
        val subSmooth = follow(4f)
        val maxDelay = (rate * 0.00066f).coerceAtMost(250f) // time between the two ears
        val anchor = follow(1.1f) // about 150 Hz
        val shadeCut = follow(0.09f) // about 1.8 kHz
        val rearCut = follow(0.035f) // about 4.5 kHz
        val turn = 2 * PI * orbit / rate
        repeat(frames) {
            for (i in now.indices) now[i] += (target[i] - now[i]) * 0.001f
            val (wide, room, boost, kick, volume) = now
            s[0] = inputBuffer.short / 32768f
            s[1] = if (channels == 2) inputBuffer.short / 32768f else s[0]
            for (ch in 0..1) {
                kickLow[ch] += kickCut * (s[ch] - kickLow[ch])
                kickLow2[ch] += kickCut * (kickLow[ch] - kickLow2[ch])
            }
            // A hit is a sudden rise of the low band above its own average
            val level = abs(kickLow2[0] + kickLow2[1]) / 2
            fast += (level - fast) * (if (level > fast) fastUp else fastDown)
            slow += (level - slow) * (if (level > slow) slowUp else slowDown)
            val hit = ((fast - slow * 1.15f) / (slow + 0.02f)).coerceIn(0f, 1f)
            thump += (hit - thump) * (if (hit > thump) thumpUp else thumpDown)
            sinceHit++
            if (hit > 0.35f && fast > 0.04f && sinceHit > rate * 0.18f) {
                sinceHit = 0
                subLevel = (fast * 1.6f).coerceAtMost(0.55f)
            }
            // The sub drops from 95 Hz to 45 Hz like a real kick drum
            val drop = exp(-sinceHit / (rate * 0.035f))
            subPhase = (subPhase + 2 * PI * (45f + 50f * drop) / rate) % (2 * PI)
            subGain += (subLevel - subGain) * subSmooth
            subLevel *= subFade
            val deep = sin(subPhase).toFloat() * subGain
            for (ch in 0..1) {
                val body = kickLow2[ch]
                // Saturation adds harmonics, so small speakers can play the hit too
                val added = body * (0.4f + 1.4f * thump) + tanh(body * 6f) * 0.14f * thump + deep * 0.6f
                // The rest of the song dips for an instant to leave room for the hit
                s[ch] = (s[ch] * (1f - kick * thump * 0.14f) + added * kick) / (1f + kick * 0.3f)
            }
            for (ch in 0..1) {
                low[ch] += coef * (s[ch] - low[ch])
                low2[ch] += coef * (low[ch] - low2[ch])
                s[ch] = (s[ch] + low2[ch] * boost) / (1f + boost * 0.3f)
                // No bass or harsh highs go into the reverb, so it never turns muddy
                sendLow[ch] += lowCut * (s[ch] - sendLow[ch])
                sendTop[ch] += highCut * (s[ch] - sendLow[ch] - sendTop[ch])
                send[ch] = pre[ch][(preAt - preDelay + pre[ch].size) % pre[ch].size]
                pre[ch][preAt] = sendTop[ch]
            }
            preAt = (preAt + 1) % pre[0].size
            for (ch in 0..1) {
                val input = send[ch] * 0.7f + send[1 - ch] * 0.3f
                var wet = 0f
                for (k in ch * 8 until ch * 8 + 8) {
                    val line = combs[k]
                    val d = line[at[k]]
                    damp[k] = d * 0.7f + damp[k] * 0.3f
                    line[at[k]] = input * feeds[k] + damp[k] * gains[k]
                    at[k] = (at[k] + 1) % line.size
                    wet += d
                }
                for (k in ch * 4 until ch * 4 + 4) {
                    val line = passes[k]
                    val d = line[passAt[k]]
                    line[passAt[k]] = wet + d * 0.5f
                    passAt[k] = (passAt[k] + 1) % line.size
                    wet = d - wet
                }
                tail[ch] = wet
            }
            // Ducking: the reverb steps back while the song is loud and blooms in the gaps
            val loud = abs(s[0] + s[1]) / 2
            envelope += (loud - envelope) * (if (loud > envelope) 0.005f else 0.0002f)
            val space = room * 0.8f / (1f + envelope * 1.5f)
            for (ch in 0..1) s[ch] = s[ch] * (1f - room * 0.2f) + tail[ch] * space
            // 8D: the source circles the head (side = left/right, front = ahead/behind)
            phase = (phase + turn) % (2 * PI)
            val side = sin(phase).toFloat()
            val behind = max(0f, -cos(phase).toFloat()) * wide
            for (ch in 0..1) {
                centre[ch] += anchor * (s[ch] - centre[ch])
                centre2[ch] += anchor * (centre[ch] - centre2[ch])
            }
            // Bass stays in the middle so the beat keeps its weight
            val bassMid = (centre2[0] + centre2[1]) / 2
            val highMid = (s[0] - centre2[0] + s[1] - centre2[1]) / 2
            for (ch in 0..1) ear[ch][earAt] = (s[ch] - centre2[ch]) * (1f - wide * 0.7f) + highMid * wide * 0.7f
            for (ch in 0..1) {
                val toward = if (ch == 0) -side else side
                val far = max(0f, -toward) * wide
                val near = max(0f, toward) * wide
                // The far ear hears it later, quieter and duller (the head is in the way)
                val delay = far * maxDelay
                val whole = delay.toInt()
                val part = delay - whole
                var v = ear[ch][(earAt - whole + 256) % 256] * (1f - part) +
                    ear[ch][(earAt - whole - 1 + 256) % 256] * part
                shade[ch] += shadeCut * (v - shade[ch])
                v += (shade[ch] - v) * far
                v *= 1f - far * 0.45f + near * 0.15f
                // Behind the head sounds softer and darker
                rear[ch] += rearCut * (v - rear[ch])
                v += (rear[ch] - v) * behind * 0.7f
                v *= 1f - behind * 0.15f
                s[ch] = v + centre2[ch] * (1f - wide) + bassMid * wide
            }
            earAt = (earAt + 1) % 256
            val l = s[0] * volume
            val r = s[1] * volume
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
        pre.forEach { it.fill(0f) }
        sendLow.fill(0f)
        sendTop.fill(0f)
        envelope = 0f
        low.fill(0f)
        low2.fill(0f)
        ear.forEach { it.fill(0f) }
        shade.fill(0f)
        rear.fill(0f)
        centre.fill(0f)
        centre2.fill(0f)
        limiter = 1f
        kickLow.fill(0f)
        kickLow2.fill(0f)
        fast = 0f
        slow = 0f
        thump = 0f
        subLevel = 0f
        subGain = 0f
        sinceHit = 0
    }
}

fun Fx.apply(p: Project) {
    // One full circle every 16 beats, so the movement follows the song
    orbit = if (p.bpm > 0f) (p.bpm * p.speed / 960f).coerceIn(0.06f, 0.2f) else 0.125f
    d8 = p.d8; reverb = p.reverb; bass = p.bass; beat = p.beat; size = p.size; time = p.time }
