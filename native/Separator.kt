package com.mixdj.studio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.*

/** On-device AI (Spleeter 2 stems): keeps only the singer, or only the music. 44.1 kHz stereo. */
object Separator {
    private const val N = 4096
    private const val HOP = 1024
    private const val FRAMES = 512
    private const val BINS = 1024
    private val window = FloatArray(N) { (0.5 - 0.5 * cos(2 * PI * it / N)).toFloat() }
    private val cosT = FloatArray(N / 2) { cos(2 * PI * it / N).toFloat() }
    private val sinT = FloatArray(N / 2) { sin(2 * PI * it / N).toFloat() }

    fun run(context: Context, x: ShortArray, vocals: Boolean, progress: (Float) -> Unit): ShortArray {
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads((Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)) }
        fun open(name: String) = env.createSession(context.assets.open("$name.int8.onnx").use { it.readBytes() }, options)
        val voice = open("vocals")
        val music = open("accompaniment")
        val frames = x.size / 2
        val out = ShortArray(frames * 2)
        // Overlap-add buffer that slides along the song, so memory stays small
        val span = FRAMES * HOP + N
        val acc = Array(2) { FloatArray(span) }
        val re = Array(2) { Array(FRAMES) { FloatArray(N) } }
        val im = Array(2) { Array(FRAMES) { FloatArray(N) } }
        val input = ByteBuffer.allocateDirect(2 * FRAMES * BINS * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        // Two workers: one per channel for the FFTs, one per model for the AI. Same maths, less waiting
        val pool = Executors.newFixedThreadPool(2)
        fun <T> both(job: (Int) -> T): List<T> = pool.invokeAll(listOf(Callable { job(0) }, Callable { job(1) })).map { it.get() }
        // Start 3 hops early so the first samples are fully covered
        var start = -3 * HOP
        try {
            while (start < frames) {
                both { c -> for (t in 0 until FRAMES) {
                    val r = re[c][t]
                    val m = im[c][t]
                    m.fill(0f)
                    for (i in 0 until N) {
                        val at = start + t * HOP + i
                        r[i] = if (at in 0 until frames) x[at * 2 + c] / 32768f * window[i] else 0f
                    }
                    fft(r, m)
                    for (k in 0 until BINS) input.put((c * FRAMES + t) * BINS + k, hypot(r[k], m[k]))
                } }
                fun infer(s: OrtSession): FloatArray =
                    OnnxTensor.createTensor(env, input.duplicate(), longArrayOf(2, 1, FRAMES.toLong(), BINS.toLong())).use { tensor ->
                        s.run(mapOf("x" to tensor)).use { res ->
                            val b = (res[0] as OnnxTensor).floatBuffer
                            FloatArray(b.remaining()).also { b.get(it) }
                        }
                    }
                val (v, a) = both { m -> infer(if (m == 0) voice else music) }
                both { c -> for (t in 0 until FRAMES) {
                    val r = re[c][t]
                    val m = im[c][t]
                    val base = (c * FRAMES + t) * BINS
                    var top = 0f
                    for (k in 0..N / 2) {
                        val gain = if (k < BINS) {
                            val p = v[base + k] * v[base + k] + 1e-10f
                            val q = a[base + k] * a[base + k] + 1e-10f
                            val g = (if (vocals) p else q) / (p + q)
                            if (k >= BINS - 100) top += g / 100
                            g
                        } else top // above 11 kHz: follow the mask just below
                        r[k] *= gain
                        m[k] *= gain
                        if (k in 1 until N / 2) { r[N - k] = r[k]; m[N - k] = -m[k] }
                    }
                    // Inverse FFT through the forward one
                    for (i in 0 until N) m[i] = -m[i]
                    fft(r, m)
                    for (i in 0 until N) acc[c][t * HOP + i] += r[i] / N * window[i] / 1.5f
                } }
                val done = FRAMES * HOP
                for (c in 0..1) {
                    for (i in 0 until done) {
                        val at = start + i
                        if (at in 0 until frames) out[at * 2 + c] = (acc[c][i].coerceIn(-1f, 1f) * 32767).toInt().toShort()
                    }
                    acc[c].copyInto(acc[c], 0, done, span)
                    acc[c].fill(0f, span - done, span)
                }
                start += done
                progress(min(1f, start.toFloat() / frames))
            }
        } finally {
            pool.shutdown()
            voice.close()
            music.close()
        }
        return out
    }

    private fun fft(re: FloatArray, im: FloatArray) {
        var j = 0
        for (i in 1 until N) {
            var bit = N shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j or bit
            if (i < j) {
                re[i] = re[j].also { re[j] = re[i] }
                im[i] = im[j].also { im[j] = im[i] }
            }
        }
        var len = 2
        while (len <= N) {
            val step = N / len
            for (i in 0 until N step len) for (k in 0 until len / 2) {
                val a = i + k
                val b = a + len / 2
                val c = cosT[k * step]
                val s = sinT[k * step]
                val tr = re[b] * c + im[b] * s
                val ti = im[b] * c - re[b] * s
                re[b] = re[a] - tr; im[b] = im[a] - ti
                re[a] += tr; im[a] += ti
            }
            len = len shl 1
        }
    }
}
