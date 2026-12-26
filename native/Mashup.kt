package com.mixdj.studio

import android.content.Context
import android.media.*
import android.net.Uri
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

private const val SR = 44100
private class Pcm(val data: ShortArray, val rate: Int, val ch: Int)
private class Grid(val bpm: Double, val first: Int)

/** Arranges two songs into one track: acapella intro, build, drop, breakdown, drop, outro. */
object Mashup {
    /** Song A opens. At its first calm point the singer of song B takes over, then builds to a drop. */
    fun render(context: Context, a: Uri, b: Uri, ia: Analysis, ib: Analysis, progress: (Int) -> Unit): Pair<File, String> {
        progress(5)
        val rawA = decode(context, a)
        progress(12)
        val rawB = decode(context, b)
        progress(20)
        val song = convert(rawA, 1f, 1f)
        val other = convert(rawB, 1f, 1f)
        val ga = grid(song, ia.bpm.toDouble(), 2.0)
        val gb = grid(other, ib.bpm.toDouble(), 2.0)
        var ratio = ga.bpm / gb.bpm
        while (ratio > 1.42) ratio /= 2
        while (ratio < 0.71) ratio *= 2
        fun root(k: Int) = k % 12 + if (k >= 12) 3 else 0
        var shift = ((root(ia.key) - root(ib.key)) % 12 + 18) % 12 - 6
        if (abs(shift) > 2) shift = 0
        val music = Separator.run(context, song, false) { progress(20 + (it * 22).toInt()) }
        val stem = Separator.run(context, other, true) { progress(42 + (it * 22).toInt()) }
        val voice = convert(stem, SR, 2, ratio.toFloat(), 2f.pow(shift / 12f))
        val gv = Grid(ga.bpm, (gb.first / ratio).toInt())
        progress(65)

        val bar = SR * 240 / ga.bpm
        val beatLen = bar / 4
        fun at(first: Int, n: Int) = first + (n * bar).toInt()
        fun bars(x: ShortArray, first: Int) = max(1, ((x.size / 2 - first) / bar).toInt())
        val loud = FloatArray(bars(song, ga.first)) { level(song, at(ga.first, it), bar.toInt()) }
        val sing = FloatArray(bars(voice, gv.first)) { level(voice, at(gv.first, it), bar.toInt()) }
        fun avg(v: FloatArray, from: Int, n: Int): Float {
            var t = 0f
            for (i in from until from + n) t += v.getOrElse(i) { 0f }
            return t / n
        }
        // First real calm point of song A, on a 4 bar phrase
        val points = (8 until max(9, loud.size - 8) step 4).toList()
        fun fall(n: Int) = avg(loud, n - 4, 4) - avg(loud, n, 2)
        val mean = loud.average().toFloat()
        val calm = points.firstOrNull { fall(it) > mean * 0.15f } ?: points.maxByOrNull { fall(it) } ?: 8
        // Strongest sung part of song B that starts after a breath
        val entry = (0..max(0, sing.size - 8)).maxByOrNull { avg(sing, it, 8) - 0.5f * sing.getOrElse(it - 1) { 0f } } ?: 0
        val drop = (0..max(0, loud.size - 16)).maxByOrNull { avg(loud, it, 16) } ?: 0
        val gainV = (level(music, at(ga.first, drop), (bar * 8).toInt()) * 1.1f /
            max(0.01f, level(voice, at(gv.first, entry), (bar * 8).toInt()))).coerceIn(0.6f, 2.2f)

        val total = (bar * 44).toInt()
        context.cacheDir.listFiles { f -> f.name.startsWith("mashup_") }?.forEach { it.delete() }
        val file = File(context.cacheDir, "mashup_${System.currentTimeMillis()}.wav")
        val echo = Array(2) { FloatArray((beatLen * 0.75).toInt()) }
        var echoAt = 0
        val vf = Array(2) { FloatArray(2) }
        val bf = Array(2) { FloatArray(2) }
        var lim = 1f
        var envelope = 0f
        var gainM = 1f
        var cut = 18000f
        var coef = 1f
        val rnd = java.util.Random(1)
        val out = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
        val src = arrayOf(song, music)
        file.outputStream().buffered().use { stream ->
            stream.write(header(total))
            for (i in 0 until total) {
                val pos = i / bar
                val n = pos.toInt()
                var which = 1
                var from = 0
                var level = 1f
                var low = 18000f
                var echoSend = 0.05f
                if (n < 8) {
                    // Song A as it is, closing down into its calm point
                    which = 0
                    from = at(ga.first, calm - 8) + i
                    if (n == 7) low = 18000f * 0.08f.pow((pos - 7).toFloat())
                } else if (n < 16) {
                    from = at(ga.first, calm) + i - (bar * 8).toInt()
                    level = 0.55f
                    low = 1400f
                } else if (n < 20) {
                    val p = ((pos - 16) / 4).toFloat()
                    from = at(ga.first, drop - 4) + i - (bar * 16).toInt()
                    level = 0.55f + 0.45f * p
                    low = 900f * 20f.pow(p)
                } else if (n < 36) {
                    from = at(ga.first, drop) + i - (bar * 20).toInt()
                } else {
                    val p = ((pos - 36) / 8).toFloat()
                    from = at(ga.first, drop + 16) + i - (bar * 36).toInt()
                    level = 1f - p
                    low = 14000f * 0.04f.pow(p)
                }
                if (from >= song.size / 2) from = at(ga.first, drop) + i % (bar * 8).toInt()
                // Silence for one beat right before the drop
                val stop = i >= bar * 20 - beatLen && i < bar * 20
                if (stop) { level = 0f; echoSend = 0.6f }
                if (n == 35) echoSend = 0.35f

                // Voice of B, with one beat of pick-up so the first word is whole
                val vAt = at(gv.first, entry) + i - (bar * 8).toInt()
                val singing = i >= bar * 8 - beatLen && n < 42
                val vl = if (singing) sample(voice, vAt, 0) * gainV else 0f
                val vr = if (singing) sample(voice, vAt, 1) * gainV else 0f
                // The music steps back while he sings and returns in the gaps
                val heard = abs(vl + vr) / 2
                envelope += (heard - envelope) * (if (heard > envelope) 0.002f else 0.0001f)
                val room = 1f - 0.45f * min(1f, envelope * 8f)

                gainM += (level * room - gainM) * 0.003f
                cut += (low - cut) * 0.003f
                if (i % 32 == 0) coef = 1f - exp(-2f * PI.toFloat() * cut / SR)

                // Drums: a roll that speeds up in the build, a soft kick on the drop
                var drums = 0f
                if (n in 16..19 && !stop) {
                    val step = beatLen / (if (n < 18) 2 else if (n == 18) 4 else 8)
                    val t = (i % step) / SR
                    drums = (rnd.nextFloat() - 0.5f) * exp(-t * 40).toFloat() * ((pos - 16) / 4).toFloat() * 0.45f
                } else if (n in 20..35) {
                    val t = (i - bar * 20) % beatLen / SR
                    drums = (sin(2 * PI * (50 * t + 3 * (1 - exp(-t * 30)))) * exp(-t * 14)).toFloat() * 0.22f
                }

                val al = sample(src[which], from, 0)
                val ar = sample(src[which], from, 1)
                val mid = (al + ar) / 2
                // Wider music leaves the middle to the singer
                val side = (al - ar) / 2 * (if (which == 1) 1.3f else 1f)
                for (c in 0..1) {
                    var m = if (c == 0) mid + side else mid - side
                    for (k in 0..1) { bf[c][k] += coef * (m - bf[c][k]); m = bf[c][k] }
                    var v = if (c == 0) vl else vr
                    for (k in 0..1) { vf[c][k] += 0.02f * (v - vf[c][k]); v -= vf[c][k] }
                    val e = echo[c][echoAt]
                    echo[c][echoAt] = v * echoSend + e * 0.4f
                    val mix = (m * gainM + v + e + drums) * 0.8f
                    val peak = abs(mix)
                    val safe = if (peak > 0.96f) 0.96f / peak else 1f
                    lim = if (safe < lim) safe else min(safe, lim + (1f - lim) * 0.00004f)
                    out.putShort((mix * lim * 32767).toInt().toShort())
                }
                echoAt = (echoAt + 1) % echo[0].size
                if (!out.hasRemaining()) {
                    stream.write(out.array())
                    out.clear()
                    progress(65 + (i.toLong() * 34 / total).toInt())
                }
            }
            stream.write(out.array(), 0, out.position())
        }
        val far = if (abs(ratio - 1) > 0.12) " • tempos are far apart, try another pair" else ""
        return file to "${ga.bpm.roundToInt()} BPM • this song opens, the other singer joins$far"
    }

    private fun sample(x: ShortArray, i: Int, c: Int) = if (i >= 0 && i * 2 + 1 < x.size) x[i * 2 + c] / 32768f else 0f

    private fun level(x: ShortArray, from: Int, n: Int): Float {
        var t = 0f
        for (i in from until from + n step 8) { val s = sample(x, i, 0); t += s * s }
        return sqrt(t * 8 / n)
    }

    /** Exact tempo, first beat of a bar. */
    private fun grid(x: ShortArray, estimate: Double, range: Double): Grid {
        val hop = 256
        val onset = FloatArray(x.size / 2 / hop)
        val bass = FloatArray(onset.size)
        var low = 0f; var pe = 0f; var pl = 0f
        for (j in onset.indices) {
            var e = 0f; var l = 0f
            for (i in j * hop until (j + 1) * hop) {
                val m = sample(x, i, 0)
                low += 0.02f * (m - low)
                e += m * m; l += low * low
            }
            e = ln(1f + e); l = ln(1f + l * 10)
            onset[j] = max(0f, e - pe) + max(0f, l - pl)
            bass[j] = max(0f, l - pl)
            pe = e; pl = l
        }
        var best = -1f; var bpm = estimate; var phase = 0
        var t = estimate - range
        while (t <= estimate + range) {
            val period = SR * 60.0 / t / hop
            for (p in 0 until period.toInt()) {
                var s = 0f; var n = 0; var q = p.toDouble()
                while (q < onset.size) { s += onset[q.toInt()]; n++; q += period }
                if (n > 0 && s / n > best) { best = s / n; bpm = t; phase = p }
            }
            t += 0.02
        }
        val period = SR * 60.0 / bpm / hop
        val down = (0..3).maxByOrNull { d ->
            var s = 0f; var q = phase + d * period
            while (q < bass.size) { s += bass[q.toInt()]; q += period * 4 }
            s
        } ?: 0
        return Grid(bpm, ((phase + down * period) * hop).toInt())
    }

    /** To 44.1 kHz stereo, with tempo and pitch changed. */
    private fun convert(p: Pcm, speed: Float, pitch: Float): ShortArray = convert(p.data, p.rate, p.ch, speed, pitch)

    private fun convert(data: ShortArray, rate: Int, ch: Int, speed: Float, pitch: Float): ShortArray {
        val sonic = SonicAudioProcessor()
        sonic.setSpeed(speed)
        sonic.setPitch(pitch)
        sonic.setOutputSampleRateHz(SR)
        sonic.configure(AudioProcessor.AudioFormat(rate, 2, android.media.AudioFormat.ENCODING_PCM_16BIT))
        sonic.flush()
        val frames = data.size / ch
        var result = ShortArray((frames.toLong() * SR / rate / speed).toInt() * 2 + SR)
        var size = 0
        fun drain() {
            val o = sonic.output.asShortBuffer()
            val n = o.remaining()
            if (size + n > result.size) result = result.copyOf(size + n + SR)
            o.get(result, size, n)
            size += n
        }
        val input = ByteBuffer.allocateDirect(4096 * 4).order(ByteOrder.nativeOrder())
        var i = 0
        while (i < frames) {
            input.clear()
            val end = min(frames, i + 4096)
            while (i < end) {
                input.putShort(data[i * ch])
                input.putShort(data[i * ch + if (ch > 1) 1 else 0])
                i++
            }
            input.flip()
            if (sonic.isActive) {
                while (input.hasRemaining()) { sonic.queueInput(input); drain() }
            } else {
                val s = input.asShortBuffer()
                val n = s.remaining()
                if (size + n > result.size) result = result.copyOf(size + n + SR)
                s.get(result, size, n)
                size += n
            }
        }
        if (sonic.isActive) {
            sonic.queueEndOfStream()
            while (!sonic.isEnded) drain()
        }
        return result.copyOf(size)
    }

    private fun decode(context: Context, uri: Uri): Pcm {
        val ex = MediaExtractor()
        ex.setDataSource(context, uri, null)
        val track = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        var format = ex.getTrackFormat(track)
        ex.selectTrack(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var data = ShortArray(rate * ch * 60)
        var size = 0
        val info = MediaCodec.BufferInfo()
        var fed = false
        try {
            while (size < rate * ch * 240) {
                if (!fed) {
                    val i = codec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    format = codec.outputFormat
                    rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    val buf = codec.getOutputBuffer(o)!!
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val s = buf.order(ByteOrder.nativeOrder()).asShortBuffer()
                    val n = s.remaining()
                    if (size + n > data.size) data = data.copyOf((size + n) * 3 / 2)
                    s.get(data, size, n)
                    size += n
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally {
            codec.stop(); codec.release(); ex.release()
        }
        return Pcm(data.copyOf(size), rate, ch)
    }

    private fun header(frames: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + frames * 4); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(2); putInt(SR); putInt(SR * 4); putShort(4); putShort(16)
        put("data".toByteArray()); putInt(frames * 4)
    }.array()
}
