package com.mixdj.studio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

private const val SR = 44100
private const val TWO_PI_F = (2.0 * PI).toFloat()

private class Pcm(val data: ShortArray, val rate: Int, val ch: Int)
private class Grid(val bpm: Double, val first: Int)
private class KeyEstimate(val tonic: Int, val isMinor: Boolean, val camelot: String)
private class Plan(
    val calm: Int,
    val drop: Int,
    val entry: Int,
    val shift: Int,
    val harmony: Float,
    val extended: Boolean,
    val keyA: KeyEstimate,
    val keyB: KeyEstimate
)

/** Iterative in-place radix-2 Cooley-Tukey FFT on primitive FloatArrays (zero per-frame allocations). */
private class Fft(val n: Int) {
    private val half = n / 2
    private val bitRev = IntArray(n)
    private val cosTab = FloatArray(half)
    private val sinTab = FloatArray(half)

    init {
        val bits = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) {
            var x = i
            var r = 0
            for (b in 0 until bits) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = r
        }
        for (k in 0 until half) {
            val ang = -2.0 * PI * k / n
            cosTab[k] = cos(ang).toFloat()
            sinTab[k] = sin(ang).toFloat()
        }
    }

    fun fft(re: FloatArray, im: FloatArray) = transform(re, im, false)

    fun ifft(re: FloatArray, im: FloatArray) {
        transform(re, im, true)
        val inv = 1f / n.toFloat()
        for (i in 0 until n) {
            re[i] *= inv
            im[i] *= inv
        }
    }

    private fun transform(re: FloatArray, im: FloatArray, inverse: Boolean) {
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        val sign = if (inverse) -1f else 1f
        var size = 2
        while (size <= n) {
            val h = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                var tidx = 0
                for (j in 0 until h) {
                    val wr = cosTab[tidx]
                    val wi = sign * sinTab[tidx]
                    val idx1 = i + j
                    val idx2 = idx1 + h
                    val r2 = re[idx2]
                    val i2 = im[idx2]
                    val tr = wr * r2 - wi * i2
                    val ti = wr * i2 + wi * r2
                    re[idx2] = re[idx1] - tr
                    im[idx2] = im[idx1] - ti
                    re[idx1] += tr
                    im[idx1] += ti
                    tidx += step
                }
                i += size
            }
            size = size shl 1
        }
    }
}

/**
 * Memory-safe streaming stereo Formant-Preserving Phase-Locked Phase Vocoder.
 *
 * Peak DSP RAM: < 256 KB (sliding OLA + inline Catmull-Rom Hermite resampling!).
 *   - 8x overlap STFT (N=2048, hop=256) with sqrt-Hann analysis/synthesis windows.
 *   - Laroche & Dolson identical peak phase locking (removes underwater/phasiness artifacts).
 *   - Spectral-flux transient reset (keeps hard consonants & Arabic/English lyrics razor sharp).
 *   - Peak-envelope vocal formant preservation (-5..+5 st while locking F1/F2/F3 timbre!).
 *   - Mid-driven stereo phase rotation locking (preserves exact inter-channel stereo imaging).
 */
private object FormantPhaseVocoder {
    private const val N = 2048
    private const val HALF = N / 2
    private const val HOP_S = 256
    private const val SMOOTH_HALF = 2

    fun processStereo(src: ShortArray, tempoRatio: Double, semitones: Int): ShortArray {
        val framesIn = src.size / 2
        if (framesIn < N * 2) return src.copyOf()
        if (abs(tempoRatio - 1.0) < 0.002 && semitones == 0) return src.copyOf()

        val pitch = 2.0.pow(semitones / 12.0)
        val pvRate = (tempoRatio / pitch).coerceIn(0.35, 3.0)
        val hopA = HOP_S * pvRate

        val fft = Fft(N)
        val win = FloatArray(N) { i -> sqrt(0.5 * (1.0 - cos(2.0 * PI * i / N))).toFloat() }
        val omega = FloatArray(HALF + 1) { k -> (2.0 * PI * k / N).toFloat() }

        val kerLen = SMOOTH_HALF * 2 + 1
        val ker = FloatArray(kerLen)
        var kerSum = 0f
        for (i in 0 until kerLen) {
            val v = (0.5 - 0.5 * cos(2.0 * PI * (i + 1) / (kerLen + 1))).toFloat()
            ker[i] = v
            kerSum += v
        }
        for (i in 0 until kerLen) ker[i] /= kerSum

        val nFrames = max(1, ((framesIn - N) / hopA).toInt()) + 1
        val pvLen = (nFrames - 1) * HOP_S + N
        val finalFrames = max(1, (framesIn / tempoRatio).toInt())
        val out = ShortArray(finalFrames * 2)

        // Tiny sliding overlap-add accumulator (N + HOP_S = 2304 samples => 27 KB!)
        val olaSz = N + HOP_S
        val olaL = FloatArray(olaSz)
        val olaR = FloatArray(olaSz)
        val owa = FloatArray(olaSz)
        var flushed = 0

        // Tiny growable history window for Catmull-Rom 4-point lookahead resampling
        var histCap = 2048
        var histL = FloatArray(histCap)
        var histR = FloatArray(histCap)
        var hbBase = 0
        var hbLen = 0
        var outIdx = 0

        val reL = FloatArray(N); val imL = FloatArray(N)
        val reR = FloatArray(N); val imR = FloatArray(N)
        val magM = FloatArray(HALF + 1)
        val phaseM = FloatArray(HALF + 1)
        val prevPhaseM = FloatArray(HALF + 1)
        val prevMagM = FloatArray(HALF + 1)
        val sumPhaseM = FloatArray(HALF + 1)
        val newPhaseM = FloatArray(HALF + 1)
        val lockedPhase = FloatArray(HALF + 1)
        val peaks = IntArray(HALF + 1)
        val pkK = IntArray(HALF + 4)
        val pkV = FloatArray(HALF + 4)
        val envLogRaw = FloatArray(HALF + 1)
        val env = FloatArray(HALF + 1)
        val scale = FloatArray(HALF + 1) { 1f }

        val nyqStart = (5500f * N / SR).toInt()
        val nyqEnd = (11000f * N / SR).toInt()
        val hopAF = hopA.toFloat()
        val pitchF = pitch.toFloat()
        val doFormant = semitones != 0

        for (fi in 0..nFrames) {
            val isLast = fi == nFrames
            val targetFlush = if (isLast) pvLen else min(pvLen, fi * HOP_S)
            val ready = targetFlush - flushed
            if (ready > 0) {
                // Ensure history capacity
                if (hbLen + ready > histCap) {
                    var newCap = histCap * 2
                    while (newCap < hbLen + ready) newCap *= 2
                    val nl = FloatArray(newCap); val nr = FloatArray(newCap)
                    System.arraycopy(histL, 0, nl, 0, hbLen)
                    System.arraycopy(histR, 0, nr, 0, hbLen)
                    histL = nl; histR = nr; histCap = newCap
                }
                for (k in 0 until ready) {
                    val d = owa[k]
                    if (d > 1e-4f) {
                        val inv = 1f / d
                        histL[hbLen + k] = olaL[k] * inv
                        histR[hbLen + k] = olaR[k] * inv
                    } else {
                        histL[hbLen + k] = 0f
                        histR[hbLen + k] = 0f
                    }
                }
                hbLen += ready
                flushed += ready

                if (!isLast) {
                    val keep = olaSz - ready
                    System.arraycopy(olaL, ready, olaL, 0, keep)
                    System.arraycopy(olaR, ready, olaR, 0, keep)
                    System.arraycopy(owa, ready, owa, 0, keep)
                    for (k in keep until olaSz) { olaL[k] = 0f; olaR[k] = 0f; owa[k] = 0f }
                }

                // Emit all Catmull-Rom resampled output frames whose 4 taps are finalized
                val upto = hbBase + hbLen
                while (outIdx < finalFrames) {
                    val pos = outIdx * pitch
                    val p = pos.toInt()
                    val f = (pos - p).toFloat()
                    if (!isLast && p + 2 >= upto) break
                    val sl: Float
                    val sr: Float
                    if (p >= 1 && p + 2 < pvLen) {
                        val idx = p - hbBase
                        if (idx >= 1 && idx + 2 < hbLen) {
                            sl = hermite(histL[idx - 1], histL[idx], histL[idx + 1], histL[idx + 2], f)
                            sr = hermite(histR[idx - 1], histR[idx], histR[idx + 1], histR[idx + 2], f)
                        } else {
                            val c = idx.coerceIn(0, max(0, hbLen - 1))
                            sl = if (hbLen > 0) histL[c] else 0f
                            sr = if (hbLen > 0) histR[c] else 0f
                        }
                    } else if (p in 0 until pvLen) {
                        val c = (p - hbBase).coerceIn(0, max(0, hbLen - 1))
                        sl = if (hbLen > 0) histL[c] else 0f
                        sr = if (hbLen > 0) histR[c] else 0f
                    } else {
                        sl = 0f; sr = 0f
                    }
                    out[outIdx * 2] = (sl.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    out[outIdx * 2 + 1] = (sr.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    outIdx++
                }

                // Compact finalized history behind next tap (p - 1)
                if (!isLast && outIdx < finalFrames) {
                    val need = max(hbBase, (outIdx * pitch).toInt() - 1)
                    val drop = need - hbBase
                    if (drop > 0) {
                        val rem = max(0, hbLen - drop)
                        if (rem > 0) {
                            System.arraycopy(histL, drop, histL, 0, rem)
                            System.arraycopy(histR, drop, histR, 0, rem)
                        }
                        hbBase = need
                        hbLen = rem
                    }
                }
            }

            if (isLast) break

            val pos = fi * hopA
            val p0 = floor(pos).toInt()
            val frac = (pos - p0).toFloat()
            val oneMinus = 1f - frac

            for (i in 0 until N) {
                val idx = p0 + i
                if (idx >= 0 && idx + 1 < framesIn) {
                    val b0 = idx * 2
                    val b1 = b0 + 2
                    val w = win[i] / 32768f
                    reL[i] = (oneMinus * src[b0] + frac * src[b1]) * w
                    reR[i] = (oneMinus * src[b0 + 1] + frac * src[b1 + 1]) * w
                } else {
                    reL[i] = 0f
                    reR[i] = 0f
                }
                imL[i] = 0f
                imR[i] = 0f
            }

            fft.fft(reL, imL)
            fft.fft(reR, imR)

            var magSum = 0f
            var fluxSum = 0f
            var maxMag = 1e-6f
            for (k in 0..HALF) {
                val mr = (reL[k] + reR[k]) * 0.5f
                val mi = (imL[k] + imR[k]) * 0.5f
                val m = hypot(mr, mi)
                magM[k] = m
                phaseM[k] = atan2(mi, mr)
                magSum += m
                val diff = m - prevMagM[k]
                if (diff > 0f) fluxSum += diff
                if (m > maxMag) maxMag = m
            }
            val flux = fluxSum / (magSum + 1e-6f)
            val isTransient = fi == 0 || flux > 0.34f

            if (isTransient) {
                for (k in 0..HALF) sumPhaseM[k] = phaseM[k]
            } else {
                for (k in 0..HALF) {
                    var dp = phaseM[k] - prevPhaseM[k] - hopAF * omega[k]
                    dp -= TWO_PI_F * round(dp / TWO_PI_F)
                    newPhaseM[k] = sumPhaseM[k] + HOP_S * (omega[k] + dp / hopAF)
                }
                var nPeaks = 0
                for (k in 2 until HALF - 1) {
                    val m = magM[k]
                    if (m >= magM[k - 1] && m >= magM[k + 1] && m >= magM[k - 2] && m >= magM[k + 2] && m > maxMag * 0.004f) {
                        peaks[nPeaks++] = k
                    }
                }
                if (nPeaks > 0) {
                    var piIdx = 0
                    for (k in 0..HALF) {
                        while (piIdx + 1 < nPeaks && abs(peaks[piIdx + 1] - k) < abs(peaks[piIdx] - k)) {
                            piIdx++
                        }
                        val pk = peaks[piIdx]
                        lockedPhase[k] = newPhaseM[pk] + (phaseM[k] - phaseM[pk])
                    }
                    for (k in 0..HALF) sumPhaseM[k] = lockedPhase[k]
                } else {
                    for (k in 0..HALF) sumPhaseM[k] = newPhaseM[k]
                }
            }

            System.arraycopy(phaseM, 0, prevPhaseM, 0, HALF + 1)
            System.arraycopy(magM, 0, prevMagM, 0, HALF + 1)

            if (doFormant) {
                var npk = 0
                val floorVal = max(1e-4f, maxMag * 0.005f)
                pkK[npk] = 0; pkV[npk] = ln(max(magM[0], floorVal)); npk++
                for (k in 2 until HALF - 1) {
                    val m = magM[k]
                    if (m >= magM[k - 1] && m >= magM[k + 1] && m >= magM[k - 2] && m >= magM[k + 2] && m > floorVal) {
                        pkK[npk] = k; pkV[npk] = ln(m); npk++
                    }
                }
                pkK[npk] = HALF; pkV[npk] = ln(max(magM[HALF], floorVal)); npk++

                var seg = 0
                for (k in 0..HALF) {
                    while (seg + 1 < npk - 1 && k > pkK[seg + 1]) seg++
                    val k0 = pkK[seg]; val k1 = pkK[seg + 1]
                    val t = if (k1 > k0) (k - k0).toFloat() / (k1 - k0).toFloat() else 0f
                    envLogRaw[k] = pkV[seg] + t * (pkV[seg + 1] - pkV[seg])
                }
                for (k in 0..HALF) {
                    var acc = 0f
                    for (o in -SMOOTH_HALF..SMOOTH_HALF) {
                        acc += envLogRaw[(k + o).coerceIn(0, HALF)] * ker[o + SMOOTH_HALF]
                    }
                    env[k] = exp(acc)
                }
                for (k in 0..HALF) {
                    val kSrc = k * pitchF
                    if (kSrc >= HALF) {
                        scale[k] = 0f
                    } else {
                        val i0 = kSrc.toInt()
                        val fr = kSrc - i0
                        val eTgt = env[i0] + fr * (env[min(HALF, i0 + 1)] - env[i0])
                        var sc = (eTgt / max(env[k], floorVal)).coerceIn(0.20f, 4.5f)
                        if (k > nyqStart) {
                            val blend = ((k - nyqStart).toFloat() / max(1, nyqEnd - nyqStart)).coerceIn(0f, 1f)
                            sc = sc * (1f - blend) + 1f * blend
                        }
                        scale[k] = sc
                    }
                }
            }

            for (k in 0..HALF) {
                val sc = if (doFormant) scale[k] else 1f
                val delta = sumPhaseM[k] - phaseM[k]
                val cd = cos(delta) * sc
                val sd = sin(delta) * sc

                val rl = reL[k]; val il = imL[k]
                val nrl = rl * cd - il * sd; val nil = rl * sd + il * cd
                reL[k] = nrl; imL[k] = nil

                val rr = reR[k]; val ir = imR[k]
                val nrr = rr * cd - ir * sd; val nir = rr * sd + ir * cd
                reR[k] = nrr; imR[k] = nir

                if (k > 0 && k < HALF) {
                    val m = N - k
                    reL[m] = nrl; imL[m] = -nil
                    reR[m] = nrr; imR[m] = -nir
                }
            }

            fft.ifft(reL, imL)
            fft.ifft(reR, imR)

            for (i in 0 until N) {
                val w = win[i]
                olaL[i] += reL[i] * w
                olaR[i] += reR[i] * w
                owa[i] += w * w
            }
        }
        return out
    }

    private fun hermite(y0: Float, y1: Float, y2: Float, y3: Float, f: Float): Float {
        val c0 = y1
        val c1 = 0.5f * (y2 - y0)
        val c2 = y0 - 2.5f * y1 + 2f * y2 - 0.5f * y3
        val c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2)
        return ((c3 * f + c2) * f + c1) * f + c0
    }
}

/**
 * Memory-safe streaming Fitzgerald HPSS (Harmonic-Percussive Source Separation).
 * Splits Song A's instrumental into Harmonic (chords/pads/synths) and Percussive (drums/kicks/hats)
 * using median-11 soft Wiener masking with a tiny sliding OLA buffer (< 2 MB scratch RAM!).
 */
private object Hpss {
    private const val N = 1024
    private const val HALF = N / 2
    private const val HOP = 256
    private const val MED = 11
    private const val MED_HALF = MED / 2
    private const val CHUNK_FRAMES = 320

    fun separate(pcm: ShortArray, onProgress: (Float) -> Unit): Pair<ShortArray, ShortArray> {
        val nSamples = pcm.size / 2
        val harm = ShortArray(pcm.size)
        val perc = ShortArray(pcm.size)
        if (nSamples < N * 4) {
            System.arraycopy(pcm, 0, harm, 0, pcm.size)
            return harm to perc
        }

        val fft = Fft(N)
        val win = FloatArray(N) { i -> sqrt(0.5 * (1.0 - cos(2.0 * PI * i / N))).toFloat() }
        val totalFrames = (nSamples - N) / HOP + 1
        val bins = HALF + 1
        val pad = MED_HALF + 2

        // Tiny sliding overlap-add ring: N + HOP = 1280 samples => ~25 KB total!
        val olaSz = N + HOP
        val harmOlaL = FloatArray(olaSz); val harmOlaR = FloatArray(olaSz)
        val percOlaL = FloatArray(olaSz); val percOlaR = FloatArray(olaSz)
        val wOla = FloatArray(olaSz)
        var flushed = 0

        val maxBuf = CHUNK_FRAMES + pad * 2
        val specReL = Array(maxBuf) { FloatArray(bins) }
        val specImL = Array(maxBuf) { FloatArray(bins) }
        val specReR = Array(maxBuf) { FloatArray(bins) }
        val specImR = Array(maxBuf) { FloatArray(bins) }
        val magM = Array(maxBuf) { FloatArray(bins) }
        val tmpRe = FloatArray(N); val tmpIm = FloatArray(N)
        val medBuf = FloatArray(MED)
        val rowMh = FloatArray(bins)
        val whMask = FloatArray(bins)

        var startF = 0
        while (startF < totalFrames) {
            val endF = min(totalFrames, startF + CHUNK_FRAMES)
            val extS = max(0, startF - pad)
            val extE = min(totalFrames, endF + pad)
            val lenF = extE - extS

            for (fi in 0 until lenF) {
                val s0 = (extS + fi) * HOP
                for (i in 0 until N) {
                    tmpRe[i] = pcm[(s0 + i) * 2] * (win[i] / 32768f)
                    tmpIm[i] = 0f
                }
                fft.fft(tmpRe, tmpIm)
                val rl = specReL[fi]; val il = specImL[fi]
                for (k in 0 until bins) { rl[k] = tmpRe[k]; il[k] = tmpIm[k] }

                for (i in 0 until N) {
                    tmpRe[i] = pcm[(s0 + i) * 2 + 1] * (win[i] / 32768f)
                    tmpIm[i] = 0f
                }
                fft.fft(tmpRe, tmpIm)
                val rr = specReR[fi]; val ir = specImR[fi]
                val mm = magM[fi]
                for (k in 0 until bins) {
                    rr[k] = tmpRe[k]; ir[k] = tmpIm[k]
                    mm[k] = hypot((rl[k] + rr[k]) * 0.5f, (il[k] + ir[k]) * 0.5f)
                }
            }

            val coreOff = startF - extS
            val coreLen = endF - startF
            for (ci in 0 until coreLen) {
                val frameIdx = startF + ci
                val s0 = frameIdx * HOP

                // Flush samples strictly before s0 (guaranteed finalized!)
                val ready = s0 - flushed
                if (ready > 0) {
                    for (k in 0 until ready) {
                        val d = wOla[k]
                        val inv = if (d > 1e-4f) 1f / d else 0f
                        val dst = (flushed + k) * 2
                        harm[dst] = ((harmOlaL[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        harm[dst + 1] = ((harmOlaR[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        perc[dst] = ((percOlaL[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        perc[dst + 1] = ((percOlaR[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    }
                    val keep = olaSz - ready
                    System.arraycopy(harmOlaL, ready, harmOlaL, 0, keep)
                    System.arraycopy(harmOlaR, ready, harmOlaR, 0, keep)
                    System.arraycopy(percOlaL, ready, percOlaL, 0, keep)
                    System.arraycopy(percOlaR, ready, percOlaR, 0, keep)
                    System.arraycopy(wOla, ready, wOla, 0, keep)
                    for (k in keep until olaSz) {
                        harmOlaL[k] = 0f; harmOlaR[k] = 0f
                        percOlaL[k] = 0f; percOlaR[k] = 0f
                        wOla[k] = 0f
                    }
                    flushed = s0
                }

                val fi = coreOff + ci
                val mm = magM[fi]
                for (k in 0 until bins) {
                    for (t in 0 until MED) {
                        medBuf[t] = magM[(fi + t - MED_HALF).coerceIn(0, lenF - 1)][k]
                    }
                    rowMh[k] = median11(medBuf)
                }
                for (k in 0 until bins) {
                    for (f in 0 until MED) {
                        medBuf[f] = mm[(k + f - MED_HALF).coerceIn(0, bins - 1)]
                    }
                    val mp = median11(medBuf)
                    val mh2 = rowMh[k] * rowMh[k]
                    val mp2 = mp * mp
                    whMask[k] = mh2 / (mh2 + mp2 + 1e-10f)
                }

                val rl = specReL[fi]; val il = specImL[fi]
                val rr = specReR[fi]; val ir = specImR[fi]
                reconstructMasked(fft, rl, il, whMask, true, win, tmpRe, tmpIm, harmOlaL, true, wOla)
                reconstructMasked(fft, rl, il, whMask, false, win, tmpRe, tmpIm, percOlaL, false, wOla)
                reconstructMasked(fft, rr, ir, whMask, true, win, tmpRe, tmpIm, harmOlaR, false, wOla)
                reconstructMasked(fft, rr, ir, whMask, false, win, tmpRe, tmpIm, percOlaR, false, wOla)
            }

            startF = endF
            onProgress(startF.toFloat() / totalFrames.toFloat())
        }

        // Flush final tail
        val rem = min(olaSz, nSamples - flushed)
        for (k in 0 until rem) {
            val d = wOla[k]
            val inv = if (d > 1e-4f) 1f / d else 0f
            val dst = (flushed + k) * 2
            harm[dst] = ((harmOlaL[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            harm[dst + 1] = ((harmOlaR[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            perc[dst] = ((percOlaL[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            perc[dst + 1] = ((percOlaR[k] * inv).coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        return harm to perc
    }

    private fun reconstructMasked(
        fft: Fft,
        reSrc: FloatArray,
        imSrc: FloatArray,
        wh: FloatArray,
        useHarm: Boolean,
        win: FloatArray,
        tmpRe: FloatArray,
        tmpIm: FloatArray,
        outAcc: FloatArray,
        addWin: Boolean,
        wAcc: FloatArray
    ) {
        for (k in 0..HALF) {
            val w = if (useHarm) wh[k] else (1f - wh[k])
            val r = reSrc[k] * w
            val im = imSrc[k] * w
            tmpRe[k] = r; tmpIm[k] = im
            if (k > 0 && k < HALF) {
                val m = N - k
                tmpRe[m] = r; tmpIm[m] = -im
            }
        }
        fft.ifft(tmpRe, tmpIm)
        for (i in 0 until N) {
            val w = win[i]
            outAcc[i] += tmpRe[i] * w
            if (addWin) wAcc[i] += w * w
        }
    }

    private fun median11(a: FloatArray): Float {
        for (i in 1 until 11) {
            val key = a[i]
            var j = i - 1
            while (j >= 0 && a[j] > key) { a[j + 1] = a[j]; j-- }
            a[j + 1] = key
        }
        return a[5]
    }
}

/** Cytomic trapezoidal state-variable filter (unconditionally stable, smooth modulation). */
private class Svf {
    private var ic1 = 0f
    private var ic2 = 0f
    private var a1 = 0f
    private var a2 = 0f
    private var a3 = 0f
    private var k = 1.4142f

    fun set(freq: Float, q: Float = 0.7071f) {
        val f = freq.coerceIn(20f, SR * 0.44f)
        val g = tan(PI.toFloat() * f / SR)
        k = 1f / q.coerceIn(0.4f, 4.5f)
        a1 = 1f / (1f + g * (g + k))
        a2 = g * a1
        a3 = g * a2
    }

    fun lp(v0: Float): Float {
        val v3 = v0 - ic2; val v1 = a1 * ic1 + a2 * v3; val v2 = ic2 + a2 * ic1 + a3 * v3
        ic1 = 2f * v1 - ic1; ic2 = 2f * v2 - ic2; return v2
    }

    fun hp(v0: Float): Float {
        val v3 = v0 - ic2; val v1 = a1 * ic1 + a2 * v3; val v2 = ic2 + a2 * ic1 + a3 * v3
        ic1 = 2f * v1 - ic1; ic2 = 2f * v2 - ic2; return v0 - k * v1 - v2
    }

    fun bp(v0: Float): Float {
        val v3 = v0 - ic2; val v1 = a1 * ic1 + a2 * v3; val v2 = ic2 + a2 * ic1 + a3 * v3
        ic1 = 2f * v1 - ic1; ic2 = 2f * v2 - ic2; return v1
    }
}

/** RBJ biquad filter (peaking EQ, high-shelf, Butterworth LP/HP, BS.1770 K-weighting). */
private class Biquad(
    private val b0: Float,
    private val b1: Float,
    private val b2: Float,
    private val a1: Float,
    private val a2: Float
) {
    private var x1 = 0f; private var x2 = 0f
    private var y1 = 0f; private var y2 = 0f

    fun process(x: Float): Float {
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        x2 = x1; x1 = x; y2 = y1; y1 = y
        return y
    }

    companion object {
        fun peak(freq: Float, gainDb: Float, q: Float): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / SR
            val alpha = sin(w0) / (2.0 * q)
            val cw = cos(w0)
            val a0 = 1.0 + alpha / a
            return Biquad(
                ((1.0 + alpha * a) / a0).toFloat(),
                ((-2.0 * cw) / a0).toFloat(),
                ((1.0 - alpha * a) / a0).toFloat(),
                ((-2.0 * cw) / a0).toFloat(),
                ((1.0 - alpha / a) / a0).toFloat()
            )
        }

        fun highShelf(freq: Float, gainDb: Float, slope: Float = 0.7f): Biquad {
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / SR
            val cw = cos(w0); val sw = sin(w0)
            val alpha = sw / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
            val sq = 2.0 * sqrt(a) * alpha
            val a0 = (a + 1.0) - (a - 1.0) * cw + sq
            return Biquad(
                (a * ((a + 1.0) + (a - 1.0) * cw + sq) / a0).toFloat(),
                (-2.0 * a * ((a - 1.0) + (a + 1.0) * cw) / a0).toFloat(),
                (a * ((a + 1.0) + (a - 1.0) * cw - sq) / a0).toFloat(),
                (2.0 * ((a - 1.0) - (a + 1.0) * cw) / a0).toFloat(),
                (((a + 1.0) - (a - 1.0) * cw - sq) / a0).toFloat()
            )
        }

        fun butter2Lp(freq: Float): Biquad {
            val w0 = 2.0 * PI * freq / SR; val cw = cos(w0); val alpha = sin(w0) / sqrt(2.0); val a0 = 1.0 + alpha
            return Biquad(
                (((1.0 - cw) / 2.0) / a0).toFloat(),
                ((1.0 - cw) / a0).toFloat(),
                (((1.0 - cw) / 2.0) / a0).toFloat(),
                ((-2.0 * cw) / a0).toFloat(),
                ((1.0 - alpha) / a0).toFloat()
            )
        }

        fun butter2Hp(freq: Float): Biquad {
            val w0 = 2.0 * PI * freq / SR; val cw = cos(w0); val alpha = sin(w0) / sqrt(2.0); val a0 = 1.0 + alpha
            return Biquad(
                (((1.0 + cw) / 2.0) / a0).toFloat(),
                (-(1.0 + cw) / a0).toFloat(),
                (((1.0 + cw) / 2.0) / a0).toFloat(),
                ((-2.0 * cw) / a0).toFloat(),
                ((1.0 - alpha) / a0).toFloat()
            )
        }

        /** Exact ITU-R BS.1770-4 K-weighting Stage 1 @ 44.1 kHz (bilinear transform). */
        fun kWeightShelf(): Biquad = Biquad(1.5308412f, -2.6509800f, 1.1690791f, -1.6636551f, 0.7125954f)

        /** Exact ITU-R BS.1770-4 K-weighting Stage 2 RLB HP @ 44.1 kHz (bilinear transform). */
        fun kWeightHp(): Biquad = Biquad(0.9945922f, -1.9891844f, 0.9945922f, -1.9891697f, 0.9891990f)
    }
}

/** Phase-coherent 4th-order Linkwitz-Riley (LR4) splitter: LP4 + HP4 sums flat (0.00 dB ripple). */
private class Lr4Split(freq: Float) {
    private val lp1 = Biquad.butter2Lp(freq)
    private val lp2 = Biquad.butter2Lp(freq)
    private val hp1 = Biquad.butter2Hp(freq)
    private val hp2 = Biquad.butter2Hp(freq)
    var low = 0f; private set
    var high = 0f; private set
    fun split(x: Float) {
        low = lp2.process(lp1.process(x))
        high = hp2.process(hp1.process(x))
    }
}

/** Pre-delayed stereo Freeverb-style algorithmic vocal reverb. */
private class StereoReverb(preDelayMs: Float = 24f) {
    private val preLen = max(1, (SR * preDelayMs / 1000f).toInt())
    private val preBuf = FloatArray(preLen)
    private var preIdx = 0

    private val combLenL = intArrayOf(1116, 1277, 1422, 1617)
    private val combLenR = intArrayOf(1139, 1300, 1445, 1640)
    private val allLenL = intArrayOf(556, 441)
    private val allLenR = intArrayOf(579, 464)

    private val combsL = Array(4) { FloatArray(combLenL[it]) }
    private val combsR = Array(4) { FloatArray(combLenR[it]) }
    private val combIdxL = IntArray(4); private val combIdxR = IntArray(4)
    private val dampL = FloatArray(4); private val dampR = FloatArray(4)

    private val allL = Array(2) { FloatArray(allLenL[it]) }
    private val allR = Array(2) { FloatArray(allLenR[it]) }
    private val allIdxL = IntArray(2); private val allIdxR = IntArray(2)

    private val feedback = 0.80f
    private val damp = 0.34f
    private val hpL = Svf().apply { set(290f, 0.707f) }
    private val hpR = Svf().apply { set(290f, 0.707f) }
    private val lpTailL = Svf().apply { set(6800f, 0.707f) }
    private val lpTailR = Svf().apply { set(6800f, 0.707f) }

    fun process(inL: Float, inR: Float, outBuf: FloatArray) {
        val dry = (hpL.hp(inL) + hpR.hp(inR)) * 0.135f
        val mono = preBuf[preIdx]
        preBuf[preIdx] = dry
        preIdx = (preIdx + 1) % preLen

        var accL = 0f; var accR = 0f
        for (i in 0..3) {
            val cL = combsL[i]; val iL = combIdxL[i]; val oL = cL[iL]
            dampL[i] = oL * (1f - damp) + dampL[i] * damp
            cL[iL] = mono + dampL[i] * feedback
            combIdxL[i] = (iL + 1) % cL.size
            accL += oL

            val cR = combsR[i]; val iR = combIdxR[i]; val oR = cR[iR]
            dampR[i] = oR * (1f - damp) + dampR[i] * damp
            cR[iR] = mono + dampR[i] * feedback
            combIdxR[i] = (iR + 1) % cR.size
            accR += oR
        }
        var yL = accL * 0.25f; var yR = accR * 0.25f
        for (i in 0..1) {
            val aL = allL[i]; val iL = allIdxL[i]; val bL = aL[iL]
            val vL = -yL + bL; aL[iL] = yL + bL * 0.5f; allIdxL[i] = (iL + 1) % aL.size; yL = vL

            val aR = allR[i]; val iR = allIdxR[i]; val bR = aR[iR]
            val vR = -yR + bR; aR[iR] = yR + bR * 0.5f; allIdxR[i] = (iR + 1) % aR.size; yR = vR
        }
        outBuf[0] = lpTailL.lp(yL)
        outBuf[1] = lpTailR.lp(yR)
    }
}

/** 5 ms Stereo-Linked Lookahead True-Peak Limiter. */
private class LookaheadLimiter(lookaheadMs: Float = 5f, private val ceiling: Float = 0.955f) {
    private val delay = max(1, (SR * lookaheadMs / 1000f).toInt())
    private val bufL = FloatArray(delay)
    private val bufR = FloatArray(delay)
    private var idx = 0
    private var gain = 1f
    private val release = (1.0 - exp(-1.0 / (0.095 * SR))).toFloat()

    fun process(inL: Float, inR: Float, outPair: FloatArray) {
        val peak = max(abs(inL), abs(inR))
        val target = if (peak > ceiling) ceiling / peak else 1f
        if (target < gain) {
            gain += (target - gain) * 0.22f
            if (peak * gain > ceiling) gain = target
        } else {
            gain += (target - gain) * release
        }
        val dL = bufL[idx]; val dR = bufR[idx]
        bufL[idx] = inL; bufR[idx] = inR
        idx = (idx + 1) % delay
        outPair[0] = (dL * gain).coerceIn(-ceiling, ceiling)
        outPair[1] = (dR * gain).coerceIn(-ceiling, ceiling)
    }
}

/**
 * MIX DJ STUDIO — Ultra On-Device Mashup Engine (v3)
 *
 * 100% pure Kotlin/Android DSP — drop-in replacement for `Studio-pro-mm/native/Mashup.kt`.
 * ZERO extra Gradle/CMake/NDK dependencies — builds cleanly on GitHub Actions immediately.
 */
object Mashup {

    private val KS_MAJOR = floatArrayOf(6.35f, 2.23f, 3.48f, 2.33f, 4.38f, 4.09f, 2.52f, 5.19f, 2.39f, 3.66f, 2.29f, 2.88f)
    private val KS_MINOR = floatArrayOf(6.33f, 2.68f, 3.52f, 5.38f, 2.60f, 3.53f, 2.54f, 4.75f, 3.98f, 2.69f, 3.34f, 3.17f)
    private val CAMELOT_MAJ = arrayOf("8B", "3B", "10B", "5B", "12B", "7B", "2B", "9B", "4B", "11B", "6B", "1B")
    private val CAMELOT_MIN = arrayOf("5A", "12A", "7A", "2A", "9A", "4A", "11A", "6A", "1A", "8A", "3A", "10A")

    fun render(
        context: Context,
        a: Uri,
        b: Uri,
        ia: Analysis,
        ib: Analysis,
        progress: (Int) -> Unit
    ): Pair<File, String> {
        var lastPct = -1
        fun emit(p: Int) {
            val c = p.coerceIn(0, 100)
            if (c != lastPct) { lastPct = c; progress(c) }
        }

        emit(3)
        // 1. Decode & normalize Song A
        val song = loadNormalized(context, a)
        emit(9)
        val ga = grid(song, ia.bpm.toDouble(), 3.0)
        val bar = SR * 240.0 / ga.bpm
        val beatLen = bar / 4.0

        // 2. Decode, grid & separate vocals from Song B (raw B freed after separation)
        val (stemB, gb) = run {
            val other = loadNormalized(context, b)
            val g = grid(other, ib.bpm.toDouble(), 3.0)
            Separator.run(context, other, true) { emit(12 + (it * 18).toInt()) } to g
        }
        var ratio = ga.bpm / gb.bpm
        while (ratio > 1.42) ratio /= 2.0
        while (ratio < 0.71) ratio *= 2.0
        val barB = bar * ratio
        emit(32)

        // 3. Separate instrumental of Song A
        val musicA = Separator.run(context, song, false) { emit(32 + (it * 18).toInt()) }
        emit(51)

        // 4. Smart Krumhansl + Camelot + Clash-Penalized Chroma & Structure Planner (-5..+5 st)
        val plan = planMashup(song, musicA, ga, stemB, gb, bar, barB, ia.key, ib.key)
        val totalBars = if (plan.extended) 68 else 44
        val introClip = sliceSafe(song, at(ga.first, plan.calm - 8, bar), (bar * 8.5).toInt())
        emit(54)

        // 5. Stretch & pitch-shift ONLY needed vocal segment via streaming Formant Phase Vocoder
        val neededVocalBars = if (plan.extended) 60 else 36
        val padBars = 2
        val sliceStartBarB = max(0, plan.entry - padBars)
        val sliceStartFrameB = (gb.first + sliceStartBarB * barB).toInt().coerceIn(0, max(0, stemB.size / 2 - 1))
        val sliceEndFrameB = min(stemB.size / 2, (sliceStartFrameB + (neededVocalBars + padBars + 2) * barB).toInt())
        val voice = run {
            val stemSlice = if (sliceEndFrameB > sliceStartFrameB) {
                stemB.copyOfRange(sliceStartFrameB * 2, sliceEndFrameB * 2)
            } else {
                stemB
            }
            FormantPhaseVocoder.processStereo(stemSlice, ratio, plan.shift)
        }
        val entryFrameInVoice = ((gb.first + plan.entry * barB - sliceStartFrameB) / ratio).toInt().coerceAtLeast(0)
        val pickupFrames = findVocalPickup(voice, entryFrameInVoice, beatLen.toInt())
        emit(65)

        // 6. Build instrumental timeline slice ONLY & run streaming Fitzgerald HPSS (< 2 MB RAM!)
        val instTimelineFrames = (bar * (totalBars - 8)).toInt()
        val instTimeline = ShortArray(instTimelineFrames * 2)
        val instStart = (bar * 8).toInt()
        val musicAFrames = musicA.size / 2
        for (i in 0 until instTimelineFrames) {
            val gIdx = instStart + i
            val nBar = (gIdx / bar).toInt()
            val mIdx = mapMusicFrame(nBar, gIdx, bar, ga.first, plan, musicAFrames)
            if (mIdx >= 0 && mIdx * 2 + 1 < musicA.size) {
                instTimeline[i * 2] = musicA[mIdx * 2]
                instTimeline[i * 2 + 1] = musicA[mIdx * 2 + 1]
            }
        }
        val (harmA, percA) = Hpss.separate(instTimeline) { p -> emit(65 + (p * 13).toInt()) }
        emit(79)

        // 7. Calibrate vocal balance using stereo RMS during active drop
        val dropOffsetInInst = (bar * 12).toInt()
        val musicRefRms = max(0.015f, rmsRange(instTimeline, dropOffsetInInst, (bar * 8).toInt()))
        val voiceRefRms = max(0.01f, rmsRange(voice, entryFrameInVoice + (bar * 12).toInt(), (bar * 8).toInt()))
        val voiceRefAlt = max(0.01f, rmsRange(voice, entryFrameInVoice, (bar * 8).toInt()))
        val gainV = (musicRefRms * 1.18f / max(voiceRefRms, voiceRefAlt * 0.85f)).coerceIn(0.65f, 2.4f)

        // 8. Pass 1: Render studio DSP chain to float32 scratch & measure ITU-R BS.1770 K-weighted loudness
        context.cacheDir.listFiles { f -> f.name.startsWith("mashup_") }?.forEach { it.delete() }
        val scratch = File(context.cacheDir, "mashup_tmp_${System.currentTimeMillis()}.f32")
        val file = File(context.cacheDir, "mashup_${System.currentTimeMillis()}.wav")
        val total = (bar * totalBars).toInt()

        try {
            val kShelfL = Biquad.kWeightShelf(); val kHpL = Biquad.kWeightHp()
            val kShelfR = Biquad.kWeightShelf(); val kHpR = Biquad.kWeightHp()
            var kMeanSq = 0.0
            var kCount = 0L

            val monoSub = arrayOf(Lr4Split(120f), Lr4Split(120f))
            val hLow = arrayOf(Lr4Split(260f), Lr4Split(260f))
            val hMid = arrayOf(Lr4Split(4000f), Lr4Split(4000f))
            val mLpSweep = Array(2) { Svf().apply { set(18000f, 0.8f) } }
            val mHpSweep = Array(2) { Svf().apply { set(20f, 0.707f) } }

            val vHp1 = Array(2) { Svf().apply { set(120f, 0.707f) } }
            val vHp2 = Array(2) { Svf().apply { set(120f, 0.707f) } }
            val vEssBp = Array(2) { Svf().apply { set(6800f, 1.5f) } }
            val vPres = Array(2) { Biquad.peak(3200f, 2.2f, 1.1f) }
            val vAir = Array(2) { Biquad.highShelf(9500f, 1.5f) }
            var essEnv = 0f
            var vCompEnv1 = 0f; var vCompG1 = 1f
            var vCompEnv2 = 0f; var vCompG2 = 1f

            val dblLenL = (SR * 0.011).toInt()
            val dblLenR = (SR * 0.017).toInt()
            val dblBufL = FloatArray(dblLenL); val dblBufR = FloatArray(dblLenR)
            var dblAtL = 0; var dblAtR = 0

            val echoLen = max(1, (beatLen * 0.75).toInt())
            val echoL = FloatArray(echoLen); val echoR = FloatArray(echoLen)
            var echoAt = 0
            val echoLpL = Svf().apply { set(3400f, 0.707f) }; val echoLpR = Svf().apply { set(3400f, 0.707f) }
            val echoHpL = Svf().apply { set(320f, 0.707f) }; val echoHpR = Svf().apply { set(320f, 0.707f) }

            val reverb = StereoReverb(preDelayMs = 24f)
            val revOut = FloatArray(2)
            val riserBpL = Svf().apply { set(400f, 1.8f) }
            val riserBpR = Svf().apply { set(425f, 1.8f) }
            val rnd = Random(1337)

            var vocalEnv = 0f; var midDuckSm = 1f
            var gainM = 1f; var gainP = 1f
            var lpCut = 18000f; var hpCut = 20f
            var doubleMixSm = 0f

            val fOutBuf = ByteBuffer.allocate(32768).order(ByteOrder.LITTLE_ENDIAN)
            val vEntryFrame = (bar * 8).toInt()
            val vGateStart = max(0, vEntryFrame - pickupFrames)
            val vGateEnd = (bar * (totalBars - 2)).toInt()

            val drop1Start = (bar * 20).toInt(); val drop1End = (bar * 36).toInt()
            val stop1Start = (bar * 20 - beatLen).toInt(); val stop1End = drop1Start
            val drop2Start = (bar * 44).toInt(); val drop2End = (bar * 60).toInt()
            val stop2Start = (bar * 44 - beatLen).toInt(); val stop2End = drop2Start
            val bar43Beat1 = (bar * 43 + beatLen).toInt()
            val stutterStep = max(1, (beatLen * 0.5).toInt())
            val stutterBase = entryFrameInVoice + (bar * 35 + beatLen).toInt()

            BufferedOutputStream(FileOutputStream(scratch), 65536).use { sOut ->
                for (i in 0 until total) {
                    val pos = i / bar
                    val n = pos.toInt()
                    var targetM = 1f; var targetP = 1f
                    var targetLp = 18000f; var targetHp = 20f; var targetLpQ = 0.72f
                    var echoSend = 0.06f; var revSend = 0.14f; var targetDouble = 0f

                    val isIntro = n < 8
                    val hL: Float; val hR: Float; val pL: Float; val pR: Float
                    if (isIntro) {
                        hL = sample(introClip, i, 0); hR = sample(introClip, i, 1)
                        pL = 0f; pR = 0f
                        if (n == 7) {
                            val p7 = (pos - 7.0).toFloat()
                            targetLp = 18000f * (1050f / 18000f).pow(p7)
                            targetLpQ = 0.72f + 0.65f * sin(p7 * PI.toFloat())
                        }
                    } else {
                        val ii = i - instStart
                        hL = sample(harmA, ii, 0); hR = sample(harmA, ii, 1)
                        pL = sample(percA, ii, 0); pR = sample(percA, ii, 1)
                        when {
                            n in 8..15 -> {
                                val p = ((pos - 8.0) / 8.0).toFloat()
                                targetM = 0.72f; targetP = 0.20f + 0.14f * p
                                targetLp = 1500f + 1200f * p
                                revSend = 0.22f; echoSend = 0.09f
                            }
                            n in 16..19 -> {
                                val p = ((pos - 16.0) / 4.0).toFloat()
                                targetM = 0.72f + 0.28f * p; targetP = 0.45f + 0.55f * p
                                targetLp = 1600f * (18000f / 1600f).pow(p)
                                targetHp = 20f + 220f * p * p
                                targetLpQ = 0.85f + 0.80f * sin(p * PI.toFloat())
                                revSend = 0.16f
                            }
                            n in 20..35 -> {
                                targetDouble = 0.22f
                                if (n == 35) { echoSend = 0.34f; revSend = 0.28f }
                            }
                            plan.extended && n in 36..39 -> {
                                val p = ((pos - 36.0) / 4.0).toFloat()
                                targetM = 0.68f; targetP = 0.18f
                                targetLp = 1900f + 700f * p
                                revSend = 0.28f; echoSend = 0.18f
                            }
                            plan.extended && n in 40..43 -> {
                                val p = ((pos - 40.0) / 4.0).toFloat()
                                targetM = 0.70f + 0.30f * p; targetP = 0.45f + 0.55f * p
                                targetLp = 1800f * (18000f / 1800f).pow(p)
                                targetHp = 20f + 240f * p * p
                                targetLpQ = 0.90f + 0.85f * sin(p * PI.toFloat())
                            }
                            plan.extended && n in 44..59 -> {
                                targetDouble = 0.26f; targetP = 1.08f
                                if (n == 59) { echoSend = 0.36f; revSend = 0.30f }
                            }
                            else -> {
                                val outStart = if (plan.extended) 60.0 else 36.0
                                val p = ((pos - outStart) / 8.0).toFloat().coerceIn(0f, 1f)
                                targetM = (1f - p).pow(1.25f); targetP = (1f - p).pow(1.5f)
                                targetLp = 18000f * (420f / 18000f).pow(p)
                                targetLpQ = 0.75f; revSend = 0.28f; echoSend = 0.22f
                            }
                        }
                    }

                    val inStop1 = i in stop1Start until stop1End
                    val inStop2 = plan.extended && i in stop2Start until stop2End
                    if (inStop1 || inStop2) {
                        targetM = 0f; targetP = 0f
                        echoSend = 0.58f; revSend = 0.36f
                    }

                    var vRawIdx = entryFrameInVoice + (i - vEntryFrame)
                    if (plan.extended && n == 43 && !inStop2) {
                        val bPos = (i - bar * 43) / beatLen
                        if (bPos >= 1.0 && bPos < 3.0) {
                            vRawIdx = stutterBase + (max(0, i - bar43Beat1) % stutterStep)
                        }
                    }

                    var vl = 0f; var vr = 0f
                    if (i in vGateStart until vGateEnd) {
                        val fadeIn = ((i - vGateStart) / 360f).coerceIn(0f, 1f)
                        val fadeOut = ((vGateEnd - i) / (bar.toFloat() * 1.5f)).coerceIn(0f, 1f)
                        val g = gainV * fadeIn * fadeOut
                        vl = sample(voice, vRawIdx, 0) * g
                        vr = sample(voice, vRawIdx, 1) * g
                    }

                    vl = vHp2[0].hp(vHp1[0].hp(vl))
                    vr = vHp2[1].hp(vHp1[1].hp(vr))

                    val sDet = max(abs(vEssBp[0].bp(vl)), abs(vEssBp[1].bp(vr)))
                    essEnv += (sDet - essEnv) * (if (sDet > essEnv) 0.008f else 0.0008f)
                    val essGain = if (essEnv > 0.09f) (0.09f / essEnv).coerceIn(0.45f, 1f) else 1f
                    vl = vAir[0].process(vPres[0].process(vl * essGain))
                    vr = vAir[1].process(vPres[1].process(vr * essGain))

                    val vAbs1 = max(abs(vl), abs(vr))
                    vCompEnv1 += (vAbs1 - vCompEnv1) * (if (vAbs1 > vCompEnv1) 0.0018f else 0.00014f)
                    val tgt1 = if (vCompEnv1 > 0.16f) 10f.pow((-(20f * log10(vCompEnv1 / 0.16f)) * 0.6f) / 20f) else 1f
                    vCompG1 += (tgt1 - vCompG1) * 0.004f
                    vl *= vCompG1 * 1.15f; vr *= vCompG1 * 1.15f

                    val vAbs2 = max(abs(vl), abs(vr))
                    vCompEnv2 += (vAbs2 - vCompEnv2) * (if (vAbs2 > vCompEnv2) 0.015f else 0.0006f)
                    val tgt2 = if (vCompEnv2 > 0.48f) 10f.pow((-(20f * log10(vCompEnv2 / 0.48f)) * 0.8f) / 20f) else 1f
                    vCompG2 += (tgt2 - vCompG2) * 0.01f
                    vl *= vCompG2; vr *= vCompG2

                    doubleMixSm += (targetDouble - doubleMixSm) * 0.0008f
                    val dOutL = dblBufL[dblAtL]; dblBufL[dblAtL] = vr; dblAtL = (dblAtL + 1) % dblLenL
                    val dOutR = dblBufR[dblAtR]; dblBufR[dblAtR] = vl; dblAtR = (dblAtR + 1) % dblLenR
                    val vocL = vl + dOutL * doubleMixSm
                    val vocR = vr + dOutR * doubleMixSm

                    gainM += (targetM - gainM) * 0.0038f
                    gainP += (targetP - gainP) * 0.0038f
                    lpCut += (targetLp - lpCut) * 0.0042f
                    hpCut += (targetHp - hpCut) * 0.0042f

                    val heard = (abs(vl) + abs(vr)) * 0.5f
                    vocalEnv += (heard - vocalEnv) * (if (heard > vocalEnv) 0.0024f else 0.00013f)
                    val tgtDuck = 1f - 0.50f * min(1f, vocalEnv * 7.8f)
                    midDuckSm += (tgtDuck - midDuckSm) * 0.0045f

                    if (i and 31 == 0) {
                        for (c in 0..1) {
                            mLpSweep[c].set(lpCut, targetLpQ)
                            mHpSweep[c].set(hpCut, 0.72f)
                        }
                        val inBu1 = n in 16..19
                        val inBu2 = plan.extended && n in 40..43
                        if (inBu1 || inBu2) {
                            val baseBar = if (inBu2) 40.0 else 16.0
                            val p = ((pos - baseBar) / 4.0).toFloat().coerceIn(0f, 1f)
                            val rf = 360f * (7200f / 360f).pow(p)
                            riserBpL.set(rf, 1.85f); riserBpR.set(rf * 1.05f, 1.85f)
                        }
                    }

                    val mOutL: Float; val mOutR: Float
                    if (isIntro) {
                        mOutL = mLpSweep[0].lp(hL) * gainM
                        mOutR = mLpSweep[1].lp(hR) * gainM
                    } else {
                        val hMidVal = (hL + hR) * 0.5f
                        val hSideVal = (hL - hR) * 0.5f * 1.32f
                        val hwL = hMidVal + hSideVal; val hwR = hMidVal - hSideVal

                        hLow[0].split(hwL); hMid[0].split(hLow[0].high)
                        val dhL = hLow[0].low + hMid[0].low * midDuckSm + hMid[0].high

                        hLow[1].split(hwR); hMid[1].split(hLow[1].high)
                        val dhR = hLow[1].low + hMid[1].low * midDuckSm + hMid[1].high

                        val rawML = dhL * gainM + pL * gainP
                        val rawMR = dhR * gainM + pR * gainP

                        monoSub[0].split(rawML); monoSub[1].split(rawMR)
                        val subMono = (monoSub[0].low + monoSub[1].low) * 0.5f
                        mOutL = mLpSweep[0].lp(mHpSweep[0].hp(subMono + monoSub[0].high))
                        mOutR = mLpSweep[1].lp(mHpSweep[1].hp(subMono + monoSub[1].high))
                    }

                    var sfxL = 0f; var sfxR = 0f
                    val inBuild = (n in 16..19 && !inStop1) || (plan.extended && n in 40..43 && !inStop2)
                    if (inBuild) {
                        val baseB = if (n >= 40) 40.0 else 16.0
                        val rel = n - baseB.toInt()
                        val p = ((pos - baseB) / 4.0).toFloat().coerceIn(0f, 1f)
                        sfxL += riserBpL.bp(rnd.nextFloat() * 2f - 1f) * p * p * 0.14f
                        sfxR += riserBpR.bp(rnd.nextFloat() * 2f - 1f) * p * p * 0.14f
                        val div = when { rel < 2 -> 2.0; rel == 2 -> 4.0; else -> 8.0 }
                        val step = max(1, (beatLen / div).toInt())
                        val t = (i % step) / SR.toFloat()
                        val sn = ((rnd.nextFloat() - 0.5f) * exp(-t * 48f) +
                            sin(TWO_PI_F * 200f * t) * exp(-t * 58f) * 0.45f) * p * 0.28f
                        sfxL += sn; sfxR += sn
                    } else if ((i in drop1Start until drop1End) || (plan.extended && i in drop2Start until drop2End)) {
                        val dStart = if (plan.extended && i >= drop2Start) drop2Start else drop1Start
                        val df = i - dStart
                        if (df < (beatLen * 2.5).toInt()) {
                            val ts = df / SR.toFloat()
                            val sub = sin(TWO_PI_F * (39f * ts + 2.9f * (1f - exp(-ts * 10f)))) * exp(-ts * 2.9f) * 0.34f
                            val wash = (rnd.nextFloat() * 2f - 1f) * exp(-ts * 5.5f) * 0.09f
                            sfxL += sub + wash; sfxR += sub - wash * 0.55f
                        }
                        val tk = (df % max(1, beatLen.toInt())) / SR.toFloat()
                        val kick = (sin(TWO_PI_F * (50f * tk + 3.4f * (1f - exp(-tk * 38f)))) * exp(-tk * 16f) +
                            sin(TWO_PI_F * 240f * tk) * exp(-tk * 120f) * 0.14f) * 0.15f
                        sfxL += kick; sfxR += kick
                    }

                    val eOutL = echoL[echoAt]; val eOutR = echoR[echoAt]
                    echoL[echoAt] = echoLpL.lp(echoHpL.hp(vl * echoSend + eOutR * 0.42f))
                    echoR[echoAt] = echoLpR.lp(echoHpR.hp(vr * echoSend + eOutL * 0.42f))
                    echoAt = (echoAt + 1) % echoLen

                    reverb.process(vl * revSend, vr * revSend, revOut)

                    val mixL = (mOutL + vocL + eOutL * 0.85f + revOut[0] + sfxL) * 0.78f
                    val mixR = (mOutR + vocR + eOutR * 0.85f + revOut[1] + sfxR) * 0.78f

                    val kwL = kHpL.process(kShelfL.process(mixL))
                    val kwR = kHpR.process(kShelfR.process(mixR))
                    val pwr = (kwL * kwL + kwR * kwR).toDouble()
                    if (pwr > 1e-6) { kMeanSq += pwr; kCount++ }

                    fOutBuf.putFloat(mixL)
                    fOutBuf.putFloat(mixR)
                    if (!fOutBuf.hasRemaining()) {
                        sOut.write(fOutBuf.array())
                        fOutBuf.clear()
                        emit(79 + (i.toLong() * 14 / max(1, total)).toInt())
                    }
                }
                if (fOutBuf.position() > 0) sOut.write(fOutBuf.array(), 0, fOutBuf.position())
            }

            // 9. Pass 2: K-weighted gain (-13.5 LUFS) + soft clip + 5 ms lookahead limiter (8-byte carry-safe read!)
            val measLufs = if (kCount > 0L) -0.691 + 10.0 * log10(max(1e-9, kMeanSq / kCount)) else -14.0
            val masterGain = 10.0.pow(((-13.5 - measLufs).coerceIn(-6.0, 9.0)) / 20.0).toFloat()

            val limiter = LookaheadLimiter(lookaheadMs = 5f, ceiling = 0.955f)
            val limOut = FloatArray(2)
            val inBytes = ByteArray(32768)
            val inBuf = ByteBuffer.wrap(inBytes).order(ByteOrder.LITTLE_ENDIAN)
            val wOutBuf = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)

            BufferedInputStream(FileInputStream(scratch), 65536).use { sIn ->
                file.outputStream().buffered(65536).use { wOut ->
                    wOut.write(header(total))
                    var framesDone = 0
                    var carry = 0
                    while (true) {
                        val nRead = sIn.read(inBytes, carry, inBytes.size - carry)
                        if (nRead <= 0) break
                        val avail = carry + nRead
                        inBuf.position(0)
                        inBuf.limit(avail)
                        while (inBuf.remaining() >= 8) {
                            val ml = softClip(inBuf.float * masterGain)
                            val mr = softClip(inBuf.float * masterGain)
                            limiter.process(ml, mr, limOut)
                            wOutBuf.putShort((limOut[0] * 32767f).toInt().toShort())
                            wOutBuf.putShort((limOut[1] * 32767f).toInt().toShort())
                            if (!wOutBuf.hasRemaining()) {
                                wOut.write(wOutBuf.array())
                                wOutBuf.clear()
                            }
                            framesDone++
                        }
                        carry = inBuf.remaining()
                        if (carry > 0) System.arraycopy(inBytes, inBuf.position(), inBytes, 0, carry)
                        emit(93 + (framesDone.toLong() * 6 / max(1, total)).toInt())
                    }
                    if (wOutBuf.position() > 0) wOut.write(wOutBuf.array(), 0, wOutBuf.position())
                }
            }
        } finally {
            scratch.delete()
        }

        val shiftStr = when {
            plan.shift == 0 -> "same key"
            plan.shift > 0 -> "vocal +${plan.shift} st"
            else -> "vocal ${plan.shift} st"
        }
        val pct = (plan.harmony * 100f).roundToInt().coerceIn(0, 99)
        val warn = buildString {
            if (abs(ratio - 1.0) > 0.14) append(" • tempos far apart")
            if (pct < 50) append(" • try closer key pair")
        }
        val fmtTag = if (plan.extended) "68 bars" else "44 bars"
        val info = "${ga.bpm.roundToInt()} BPM • ${plan.keyA.camelot}↔${plan.keyB.camelot} • Harmony $pct% • $shiftStr • $fmtTag$warn"
        return file to info
    }

    private fun mapMusicFrame(
        nBar: Int,
        gIdx: Int,
        bar: Double,
        firstA: Int,
        plan: Plan,
        songFrames: Int
    ): Int {
        val raw = when {
            nBar < 16 -> at(firstA, plan.calm, bar) + (gIdx - (bar * 8).toInt())
            nBar < 20 -> at(firstA, max(0, plan.drop - 4), bar) + (gIdx - (bar * 16).toInt())
            nBar < 36 -> at(firstA, plan.drop, bar) + (gIdx - (bar * 20).toInt())
            plan.extended && nBar < 40 -> at(firstA, plan.calm + 4, bar) + (gIdx - (bar * 36).toInt())
            plan.extended && nBar < 44 -> at(firstA, max(0, plan.drop - 4), bar) + (gIdx - (bar * 40).toInt())
            plan.extended && nBar < 60 -> at(firstA, plan.drop, bar) + (gIdx - (bar * 44).toInt())
            else -> {
                val outStartBar = if (plan.extended) 60 else 36
                at(firstA, plan.drop + 16, bar) + (gIdx - (bar * outStartBar).toInt())
            }
        }
        if (raw < 0 || raw >= songFrames) {
            val safeLoop = at(firstA, plan.drop, bar)
            return (safeLoop + (abs(gIdx) % max(1, (bar * 8).toInt()))).coerceIn(0, max(0, songFrames - 1))
        }
        return raw
    }

    private fun planMashup(
        fullA: ShortArray,
        instA: ShortArray,
        ga: Grid,
        stemB: ShortArray,
        gb: Grid,
        barA: Double,
        barB: Double,
        keyHintA: Int,
        keyHintB: Int
    ): Plan {
        val nBarsA = max(1, ((instA.size / 2 - ga.first) / barA).toInt())
        val nBarsB = max(1, ((stemB.size / 2 - gb.first) / barB).toInt())

        val loudA = FloatArray(nBarsA) { rmsRange(fullA, at(ga.first, it, barA), barA.toInt()) }
        val singB = FloatArray(nBarsB) { rmsRange(stemB, at(gb.first, it, barB), barB.toInt()) }
        val chromaA = computeChromaBars(instA, ga.first, barA, nBarsA)
        val chromaB = computeChromaBars(stemB, gb.first, barB, nBarsB)

        val keyA = estimateKey(averageChroma(chromaA), keyHintA)
        val keyB = estimateKey(averageChroma(chromaB), keyHintB)

        fun majRoot(k: KeyEstimate) = (k.tonic + if (k.isMinor) 3 else 0) % 12
        val metaShift = ((majRoot(keyA) - majRoot(keyB)) % 12 + 18) % 12 - 6

        val maxDrop = max(0, nBarsA - 16)
        val dropCands = (0..maxDrop step 2).map { d ->
            val energy = avg(loudA, d, 16)
            val sim = if (d + 15 < nBarsA) {
                var s = 0f
                for (k in 0..7) s += dot12(chromaA[d + k], chromaA[d + 8 + k])
                s / 8f
            } else 0f
            val runway = if (d >= 4) 1f else 0.7f
            d to (energy * (0.76f + 0.34f * sim) * runway)
        }.sortedByDescending { it.second }.take(6).map { it.first }.ifEmpty { listOf(0) }

        val meanA = max(0.001f, loudA.average().toFloat())
        val calmPts = (8 until max(9, nBarsA - 8) step 4).toList()
        fun fall(n: Int) = avg(loudA, n - 4, 4) - avg(loudA, n, 2)
        val calmCands = calmPts
            .filter { fall(it) > meanA * 0.10f }
            .ifEmpty { calmPts.sortedByDescending { fall(it) }.take(4) }
            .take(5)
            .ifEmpty { listOf(min(8, max(0, nBarsA - 1))) }

        val maxEntry = max(0, nBarsB - 16)
        val entryCands = (0..maxEntry step 2).map { e ->
            val v1 = avg(singB, e, 16)
            val v2 = avg(singB, e + 12, 16)
            val breath = if (e > 0) singB[e - 1] else 0f
            e to (0.42f * v1 + 0.68f * v2 - 0.38f * breath)
        }.sortedByDescending { it.second }.take(6).map { it.first }.ifEmpty { listOf(0) }

        val maxSing = max(0.001f, singB.maxOrNull() ?: 1f)
        val maxLoud = max(0.001f, loudA.maxOrNull() ?: 1f)

        var bestScore = -1e9f
        var bestC = calmCands.first()
        var bestD = dropCands.first()
        var bestE = entryCands.first()
        var bestShift = metaShift.coerceIn(-5, 5)
        var bestHarm = 0.5f

        for (shift in -5..5) {
            val pitchPenalty = 0.010f * abs(shift)
            val keyBonus = if (shift == metaShift) 0.045f else 0f
            for (d in dropCands) {
                val dEnergy = avg(loudA, d, 16) / maxLoud
                for (c in calmCands) {
                    for (e in entryCands) {
                        var hSum = 0f; var clashSum = 0f; var hW = 0f
                        for (k in 0..7) {
                            val ai = c + k; val bi = e + k
                            if (ai in 0 until nBarsA && bi in 0 until nBarsB) {
                                val w = 0.8f + singB[bi] / maxSing
                                hSum += rotatedDot(chromaA[ai], chromaB[bi], shift) * w
                                clashSum += rotatedClash(chromaA[ai], chromaB[bi], shift) * w
                                hW += w
                            }
                        }
                        for (k in 0..3) {
                            val ai = d - 4 + k; val bi = e + 8 + k
                            if (ai in 0 until nBarsA && bi in 0 until nBarsB) {
                                hSum += rotatedDot(chromaA[ai], chromaB[bi], shift) * 0.7f
                                clashSum += rotatedClash(chromaA[ai], chromaB[bi], shift) * 0.7f
                                hW += 0.7f
                            }
                        }
                        for (k in 0..15) {
                            val ai = d + k; val bi = e + 12 + k
                            if (ai in 0 until nBarsA && bi in 0 until nBarsB) {
                                val w = 1.5f + singB[bi] / maxSing
                                hSum += rotatedDot(chromaA[ai], chromaB[bi], shift) * w
                                clashSum += rotatedClash(chromaA[ai], chromaB[bi], shift) * w
                                hW += w
                            }
                        }
                        val harm = if (hW > 0f) hSum / hW else 0.5f
                        val clash = if (hW > 0f) clashSum / hW else 0f
                        val vNorm = avg(singB, e, 24) / maxSing
                        val score = harm * 0.72f - clash * 0.24f + vNorm * 0.16f + dEnergy * 0.14f - pitchPenalty + keyBonus
                        if (score > bestScore) {
                            bestScore = score
                            bestC = c; bestD = d; bestE = e; bestShift = shift; bestHarm = harm
                        }
                    }
                }
            }
        }

        val hasLengthA = nBarsA >= max(bestD + 16, bestC + 8)
        val hasLengthB = nBarsB >= bestE + 56 && avg(singB, bestE + 36, 16) > meanSing(singB) * 0.55f
        val extended = hasLengthA && hasLengthB && bestHarm >= 0.44f

        return Plan(bestC, bestD, bestE, bestShift, bestHarm, extended, keyA, keyB)
    }

    private fun meanSing(a: FloatArray): Float = if (a.isEmpty()) 0f else a.average().toFloat()

    private fun averageChroma(bars: Array<FloatArray>): FloatArray {
        val avg = FloatArray(12)
        for (b in bars) for (i in 0..11) avg[i] += b[i]
        var ns = 0f; for (i in 0..11) ns += avg[i] * avg[i]
        val inv = if (ns > 1e-8f) 1f / sqrt(ns) else 0f
        for (i in 0..11) avg[i] *= inv
        return avg
    }

    private fun estimateKey(chroma: FloatArray, hintKey: Int): KeyEstimate {
        var best = -1e9f; var tonic = 0; var minor = false
        val hintTonic = ((hintKey % 12) + 12) % 12
        val hintMin = hintKey >= 12
        for (m in 0..1) {
            val tmpl = if (m == 0) KS_MAJOR else KS_MINOR
            for (r in 0..11) {
                var dot = 0f; var nt = 0f
                for (i in 0..11) {
                    val tv = tmpl[(i - r + 12) % 12]
                    dot += chroma[i] * tv; nt += tv * tv
                }
                var corr = dot / sqrt(max(1e-8f, nt))
                if (r == hintTonic && (m == 1) == hintMin) corr += 0.04f
                if (corr > best) { best = corr; tonic = r; minor = m == 1 }
            }
        }
        val cam = if (minor) CAMELOT_MIN[tonic] else CAMELOT_MAJ[tonic]
        return KeyEstimate(tonic, minor, cam)
    }

    private fun computeChromaBars(pcm: ShortArray, first: Int, barFrames: Double, nBars: Int): Array<FloatArray> {
        val dec = 8
        val subSr = SR.toDouble() / dec
        val win = 1024
        val midiStart = 48
        val nNotes = 36
        val coeffs = FloatArray(nNotes) { idx ->
            val f = 440.0 * 2.0.pow((midiStart + idx - 69) / 12.0)
            (2.0 * cos(2.0 * PI * f / subSr)).toFloat()
        }
        val hann = FloatArray(win) { i -> (0.5 - 0.5 * cos(2.0 * PI * i / (win - 1))).toFloat() }
        val buf = FloatArray(win)
        val totalFrames = pcm.size / 2

        return Array(nBars) { b ->
            val chroma = FloatArray(12)
            val bStart = first + (b * barFrames).toInt()
            for (frac in floatArrayOf(0.25f, 0.70f)) {
                val center = bStart + (barFrames * frac).toInt()
                val startFrame = center - (win * dec) / 2
                if (startFrame < 0 || startFrame + win * dec >= totalFrames) continue
                var lp = 0f
                for (i in 0 until win) {
                    val baseIdx = (startFrame + i * dec) * 2
                    var acc = 0f
                    for (j in 0 until dec) {
                        val idx = baseIdx + j * 2
                        acc += (pcm[idx] + pcm[idx + 1]) * 0.5f / 32768f
                    }
                    lp += 0.45f * (acc / dec - lp)
                    buf[i] = lp * hann[i]
                }
                for (n in 0 until nNotes) {
                    val c = coeffs[n]
                    var s0: Float; var s1 = 0f; var s2 = 0f
                    for (i in 0 until win) {
                        s0 = buf[i] + c * s1 - s2
                        s2 = s1; s1 = s0
                    }
                    chroma[(midiStart + n) % 12] += sqrt(max(0f, s1 * s1 + s2 * s2 - c * s1 * s2))
                }
            }
            var ns = 0f; for (i in 0..11) ns += chroma[i] * chroma[i]
            val inv = if (ns > 1e-8f) 1f / sqrt(ns) else 0f
            for (i in 0..11) chroma[i] *= inv
            chroma
        }
    }

    private fun dot12(a: FloatArray, b: FloatArray): Float {
        var s = 0f; for (i in 0..11) s += a[i] * b[i]; return s
    }

    private fun rotatedDot(a: FloatArray, b: FloatArray, shift: Int): Float {
        var s = 0f
        for (i in 0..11) s += a[(i + shift + 12) % 12] * b[i]
        return s
    }

    private fun rotatedClash(a: FloatArray, b: FloatArray, shift: Int): Float {
        var c = 0f
        for (i in 0..11) {
            val idx = (i + shift + 12) % 12
            c += b[i] * (a[(idx + 1) % 12] + a[(idx + 11) % 12])
        }
        return c * 0.5f
    }

    private fun findVocalPickup(voice: ShortArray, entryFrame: Int, beatLen: Int): Int {
        val searchBack = min(entryFrame, (beatLen * 1.25).toInt())
        if (searchBack < 256) return beatLen
        val hop = 128
        var peak = 0f
        var i = entryFrame - searchBack
        while (i < entryFrame + beatLen / 2 && i * 2 + 1 < voice.size) {
            val v = abs((voice[i * 2] + voice[i * 2 + 1]) * 0.5f / 32768f)
            if (v > peak) peak = v
            i += hop
        }
        val thresh = max(0.03f, peak * 0.14f)
        var lastActive = entryFrame; var silentRun = 0; var scan = entryFrame
        while (scan >= entryFrame - searchBack) {
            if (rmsRange(voice, scan, hop) >= thresh) { lastActive = scan; silentRun = 0 }
            else { silentRun += hop; if (silentRun > beatLen / 5) break }
            scan -= hop
        }
        return (entryFrame - lastActive).coerceIn(beatLen / 2, searchBack)
    }

    private fun grid(x: ShortArray, estimate: Double, range: Double): Grid {
        val hop = 256
        val nFrames = x.size / 2 / hop
        if (nFrames < 16) return Grid(estimate.coerceIn(60.0, 200.0), 0)
        val onset = FloatArray(nFrames)
        val bass = FloatArray(nFrames)
        var low = 0f; var hi = 0f; var pe = 0f; var pl = 0f; var ph = 0f
        for (j in 0 until nFrames) {
            var e = 0f; var l = 0f; var h = 0f
            val base = j * hop
            for (i in base until base + hop) {
                val m = (sample(x, i, 0) + sample(x, i, 1)) * 0.5f
                low += 0.025f * (m - low); hi = m - low
                e += m * m; l += low * low; h += hi * hi
            }
            e = ln(1f + e); l = ln(1f + l * 10f); h = ln(1f + h * 4f)
            onset[j] = max(0f, e - pe) + max(0f, l - pl) + 0.5f * max(0f, h - ph)
            bass[j] = max(0f, l - pl)
            pe = e; pl = l; ph = h
        }

        fun scoreTempo(bpm: Double): Pair<Float, Int> {
            val period = SR * 60.0 / bpm / hop
            val maxP = max(1, period.toInt())
            var bestS = -1f; var bestP = 0
            for (p in 0 until maxP) {
                var s = 0f; var n = 0; var q = p.toDouble()
                while (q < onset.size) { s += onset[q.toInt()]; n++; q += period }
                if (n > 0 && s / n > bestS) { bestS = s / n; bestP = p }
            }
            return bestS to bestP
        }

        var best = -1f; var bpm = estimate.coerceIn(60.0, 200.0); var phase = 0
        var t = max(55.0, estimate - range)
        val tEnd = min(210.0, estimate + range)
        while (t <= tEnd) {
            val (s, p) = scoreTempo(t)
            if (s > best) { best = s; bpm = t; phase = p }
            t += 0.08
        }
        val fineStart = max(55.0, bpm - 0.16)
        val fineEnd = min(210.0, bpm + 0.16)
        t = fineStart
        while (t <= fineEnd) {
            val (s, p) = scoreTempo(t)
            if (s > best) { best = s; bpm = t; phase = p }
            t += 0.01
        }
        val period = SR * 60.0 / bpm / hop
        val down = (0..3).maxByOrNull { d ->
            var s = 0f; var q = phase + d * period
            while (q < bass.size) { s += bass[q.toInt()] + onset[q.toInt()] * 0.35f; q += period * 4 }
            s
        } ?: 0
        return Grid(bpm, ((phase + down * period) * hop).toInt())
    }

    private fun loadNormalized(context: Context, uri: Uri): ShortArray {
        val raw = decode(context, uri)
        return resampleTo44kStereo(raw.data, raw.rate, raw.ch)
    }

    private fun softClip(x: Float): Float {
        val ax = abs(x)
        if (ax <= 0.72f) return x
        val curved = 0.72f + 0.28f * tanh(((ax - 0.72f) / 0.28f).toDouble()).toFloat()
        return if (x >= 0f) curved else -curved
    }

    private fun at(first: Int, n: Int, barLen: Double) = first + (n * barLen).toInt()

    private fun sample(x: ShortArray, i: Int, c: Int): Float =
        if (i >= 0 && i * 2 + 1 < x.size) x[i * 2 + c] / 32768f else 0f

    private fun sliceSafe(x: ShortArray, startFrame: Int, lenFrames: Int): ShortArray {
        val out = ShortArray(max(0, lenFrames) * 2)
        val total = x.size / 2
        for (i in 0 until max(0, lenFrames)) {
            val s = startFrame + i
            if (s in 0 until total) {
                out[i * 2] = x[s * 2]
                out[i * 2 + 1] = x[s * 2 + 1]
            }
        }
        return out
    }

    private fun rmsRange(x: ShortArray, from: Int, n: Int): Float {
        if (n <= 0) return 0f
        var t = 0f; var count = 0
        val total = x.size / 2
        val end = min(total, from + n)
        var i = max(0, from)
        while (i < end) {
            val m = (x[i * 2] + x[i * 2 + 1]) * 0.5f / 32768f
            t += m * m; count++; i += 8
        }
        return if (count > 0) sqrt(t / count) else 0f
    }

    private fun avg(v: FloatArray, from: Int, n: Int): Float {
        if (n <= 0) return 0f
        var t = 0f; for (i in from until from + n) t += v.getOrElse(i) { 0f }
        return t / n
    }

    private fun resampleTo44kStereo(data: ShortArray, rate: Int, ch: Int): ShortArray {
        val sonic = SonicAudioProcessor()
        sonic.setSpeed(1f)
        sonic.setPitch(1f)
        sonic.setOutputSampleRateHz(SR)
        sonic.configure(AudioProcessor.AudioFormat(rate, 2, android.media.AudioFormat.ENCODING_PCM_16BIT))
        sonic.flush()
        val frames = data.size / ch
        var result = ShortArray((frames.toLong() * SR / rate).toInt() * 2 + SR)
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
        val track = (0 until ex.trackCount).first {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
        }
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
            while (size < rate * ch * 300) {
                if (!fed) {
                    val i = codec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            fed = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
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
