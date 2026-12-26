package com.mixdj.studio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.*

data class Analysis(val bpm: Float, val key: Int, val energy: Float, val beatMs: Long = 0)

val keyNames = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
fun keyName(k: Int) = if (k < 0) "?" else keyNames[k % 12] + if (k >= 12) "m" else ""

/** Decodes 60 s to mono, skipping the intro of long songs. */
private fun decode(context: Context, uri: Uri): Triple<FloatArray, Int, Long> {
    val ex = MediaExtractor()
    ex.setDataSource(context, uri, null)
    val track = (0 until ex.trackCount).first {
        ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
    }
    val format = ex.getTrackFormat(track)
    ex.selectTrack(track)
    if (format.containsKey(MediaFormat.KEY_DURATION) && format.getLong(MediaFormat.KEY_DURATION) > 100_000_000L)
        ex.seekTo(30_000_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    val startMs = max(0L, ex.sampleTime / 1000)
    val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
    codec.configure(format, null, null, 0)
    codec.start()
    var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    var ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    var data = FloatArray(rate * 60)
    var n = 0
    var inputDone = false
    var idle = 0
    val info = MediaCodec.BufferInfo()
    try {
        while (n < data.size && idle < 500) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(5000)
                if (i >= 0) {
                    val size = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, size, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 5000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                ch = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (n == 0) data = FloatArray(rate * 60)
            } else if (o >= 0) {
                idle = 0
                val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder()).asShortBuffer()
                while (buf.remaining() >= ch && n < data.size) {
                    var sum = 0f
                    repeat(ch) { sum += buf.get() / 32768f }
                    data[n++] = sum / ch
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else idle++
        }
    } finally {
        codec.release()
        ex.release()
    }
    return Triple(data.copyOf(n), rate, startMs)
}

fun analyze(context: Context, uri: Uri): Analysis {
    val (x, rate, startMs) = decode(context, uri)
    val hop = 512
    val env = FloatArray(x.size / hop) { f ->
        var e = 0f
        for (i in 0 until hop) e += x[f * hop + i] * x[f * hop + i]
        sqrt(e / hop)
    }
    require(env.size > 200) { "Song is too short" }
    val onset = FloatArray(env.size) { if (it == 0) 0f else max(0f, env[it] - env[it - 1]) }
    // Smooth and centre the onsets before comparing them with themselves
    val smooth = FloatArray(onset.size) {
        0.25f * onset[max(0, it - 1)] + 0.5f * onset[it] + 0.25f * onset[min(onset.size - 1, it + 1)]
    }
    val average = smooth.average().toFloat()
    for (i in smooth.indices) smooth[i] -= average
    val fps = rate.toFloat() / hop
    var bpm = 100f
    var best = -Float.MAX_VALUE
    for (step in 240..720) {
        val b = step / 4f
        val lag = fps * 60 / b
        var sum = 0f
        var i = lag.toInt() + 1
        while (i < smooth.size) {
            val p = i - lag
            val j = p.toInt()
            val t = p - j
            sum += smooth[i] * (smooth[j] * (1 - t) + smooth[j + 1] * t)
            i++
        }
        // Average per pair, with a gentle preference for common tempos
        val octaves = ln(b / 125f) / ln(2f)
        val score = sum / (smooth.size - lag.toInt() - 1) * exp(-0.5f * octaves * octaves)
        if (score > best) { best = score; bpm = b }
    }
    // Where the beats fall inside the analysed part
    val period = fps * 60 / bpm
    val phase = (0 until period.toInt()).maxByOrNull { first ->
        var sum = 0f
        var at = first.toFloat()
        while (at < onset.size) { sum += onset[at.toInt()]; at += period }
        sum
    } ?: 0
    val beatMs = startMs + (phase * hop * 1000L) / rate
    // Chroma with Goertzel, then Krumhansl key profiles
    val chroma = FloatArray(12)
    val size = 8192
    var start = 0
    val window = FloatArray(size) { (0.5 - 0.5 * cos(2 * PI * it / (size - 1))).toFloat() }
    val frame = FloatArray(12)
    while (start + size <= x.size) {
        frame.fill(0f)
        for (midi in 48..83) {
            val f = 440.0 * 2.0.pow((midi - 69) / 12.0)
            val c = (2 * cos(2 * PI * f / rate)).toFloat()
            var s1 = 0f
            var s2 = 0f
            for (i in start until start + size) {
                val s = x[i] * window[i - start] + c * s1 - s2
                s2 = s1
                s1 = s
            }
            frame[midi % 12] += sqrt(max(0f, s1 * s1 + s2 * s2 - c * s1 * s2))
        }
        // Every part of the minute counts, and loud parts do not drown the rest
        val norm = sqrt(frame.fold(0f) { acc, v -> acc + v * v })
        if (norm > 1e-3f) for (i in 0 until 12) chroma[i] += frame[i] / norm
        start += size
    }
    val major = floatArrayOf(6.35f, 2.23f, 3.48f, 2.33f, 4.38f, 4.09f, 2.52f, 5.19f, 2.39f, 3.66f, 2.29f, 2.88f)
    val minor = floatArrayOf(6.33f, 2.68f, 3.52f, 5.38f, 2.6f, 3.53f, 2.54f, 4.75f, 3.98f, 2.69f, 3.34f, 3.17f)
    val mean = chroma.average().toFloat()
    val key = (0 until 24).maxByOrNull { k ->
        val profile = if (k < 12) major else minor
        val pm = profile.average().toFloat()
        var dot = 0f
        var norm = 0f
        for (i in 0 until 12) {
            val d = profile[i] - pm
            dot += (chroma[(i + k) % 12] - mean) * d
            norm += d * d
        }
        dot / sqrt(norm)
    }!!
    val energy = (env.average().toFloat() * 4).coerceIn(0f, 1f)
    return Analysis(bpm, key, energy, beatMs)
}

fun autoTune(p: Project, a: Analysis): Project {
    val base = p.copy(bpm = a.bpm, key = a.key, energy = a.energy, pitch = 1f)
    return when {
        a.bpm >= 115 && a.energy > 0.5f -> base.copy(speed = 1.1f, pitch = 1.1f, linked = true, d8 = 0.5f, reverb = 0.1f, bass = 0.5f, beat = 0.6f)
        a.bpm <= 100 || a.energy < 0.35f -> base.copy(speed = 0.85f, pitch = 0.85f, linked = true, d8 = 0.6f, reverb = 0.6f, bass = 0.3f, beat = 0f)
        else -> base.copy(speed = 1f, linked = true, d8 = 0.6f, reverb = 0.3f, bass = 0.4f, beat = 0.3f)
    }
}
