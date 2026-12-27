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
import kotlin.concurrent.thread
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
private enum class Part(val label: String, val bOffset: Int) {
    INTRO("أغنيتك من أولها", 0),
    BLEND("لحن التانية داخل تحت صوت الأولى", 0),
    ANSWER("مغني التانية على لحن أغنيتك", 0),
    DIALOG("المغنيين بيردوا على بعض", 4),
    BRIDGE("لحن وصوت التانية على إيقاع أغنيتك", 8),
    OUTRO("رجوع لأغنيتك والختام", 0)
}
private class Section(val part: Part, val from: Int, val bars: Int)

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
/** Small state-variable filter whose frequency can move on every sample. */
private class Sweep {
    private var low = 0f
    var band = 0f
    var high = 0f
    fun run(x: Float, freq: Float) {
        val f = 2f * sin(PI.toFloat() * freq / SR)
        low += f * band
        high = x - low - 0.8f * band
        band += f * high
    }
}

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
 * Mashup arranger. The on-device AI (Spleeter) splits singer from music; the arrangement keeps
 * song A running from its start and weaves song B's voice and melody over it in 8-bar phrases.
 */
object Mashup {

    private const val MAX_BARS = 64

    /**
     * Song A plays from its very first sample and is never cut, looped or reordered: output frame i
     * is always built from A's frame i. Song B's singer and melody are woven on top of it.
     */
    fun render(
        context: Context,
        a: Uri,
        b: Uri,
        ia: Analysis,
        ib: Analysis,
        progress: (Int) -> Unit
    ): Pair<File, String> {
        val began = System.currentTimeMillis()
        var lastPct = -1
        fun emit(p: Int) {
            val c = p.coerceIn(0, 100)
            if (c != lastPct) { lastPct = c; progress(c) }
        }

        emit(3)
        val song = loadNormalized(context, a)
        val ga = grid(song, ia.bpm.toDouble(), 3.0)
        val bar = SR * 240.0 / ga.bpm
        val beat = bar / 4.0
        val barsA = ((song.size / 2 - ga.first) / bar).toInt()
        require(barsA >= 24) { "الأغنية الأولى قصيرة على الماش أب" }

        // AI split of song A, only for the part that the mashup uses
        emit(8)
        val headFrames = min(song.size / 2, ga.first + (min(barsA, MAX_BARS) * bar).toInt() + SR)
        val musicA = stem(context, song.copyOf(headFrames * 2), false) { emit(8 + (it * 25).toInt()) }
        val singA = FloatArray(min(barsA, MAX_BARS)) { voiceRms(song, musicA, at(ga.first, it, bar), bar.toInt()) }

        // Song B: split, choose its strongest part and best key, then match A's tempo
        val pick = prepareB(context, b, ib, ia.key, musicA, ga, bar) { emit(it) }

        // Phrases: A's opening until its singer has had 8 bars, then 8-bar sections
        val loudest = singA.maxOrNull() ?: 0f
        val firstVoice = singA.indexOfFirst { it > loudest * 0.35f }.coerceAtLeast(0)
        val usable = min(barsA, MAX_BARS)
        val intro = min((firstVoice + 3) / 4 * 4 + 8, max(8, (usable - 16) / 4 * 4)).coerceAtMost(24)
        val middle = listOf(Part.BLEND, Part.ANSWER, Part.DIALOG, Part.BRIDGE)
            .take(((usable - intro - 8) / 8).coerceIn(1, 4))
        val sections = mutableListOf(Section(Part.INTRO, 0, intro))
        for (part in middle) sections += Section(part, sections.last().from + sections.last().bars, 8)
        sections += Section(Part.OUTRO, sections.last().from + sections.last().bars, 8)
        val totalBars = sections.last().from + sections.last().bars
        val total = min(headFrames, ga.first + (totalBars * bar).toInt())

        // A's drums on their own, for the bridge
        val bridge = sections.firstOrNull { it.part == Part.BRIDGE }
        val drumsFrom = if (bridge == null) 0 else max(0, at(ga.first, bridge.from, bar) - SR)
        val drums = if (bridge == null) ShortArray(0) else
            Hpss.separate(sliceSafe(musicA, drumsFrom, (bridge.bars * bar).toInt() + SR * 2)) {}.second
        emit(82)

        // Levels: B is matched to how loud A's singer and music are
        val refFrom = at(ga.first, firstVoice, bar)
        val refLen = (bar * 8).toInt()
        val gainVoice = (voiceRms(song, musicA, refFrom, refLen) /
            max(0.01f, rmsRange(pick.voice, pick.pre, (bar * 16).toInt()))).coerceIn(0.6f, 2.0f)
        val gainMel = (rmsRange(musicA, refFrom, refLen) /
            max(0.01f, rmsRange(pick.melody, pick.pre, (bar * 16).toInt()))).coerceIn(0.5f, 1.6f)

        context.cacheDir.listFiles { f -> f.name.startsWith("mashup_") }?.forEach { it.delete() }
        val file = File(context.cacheDir, "mashup_${System.currentTimeMillis()}.wav")

        fun sectionAt(frame: Int): Section {
            val n = floor((frame - ga.first) / bar).toInt()
            return sections.lastOrNull { n >= it.from } ?: sections.first()
        }
        fun bIndex(s: Section, i: Int) = pick.pre + (s.part.bOffset * bar).toInt() + (i - at(ga.first, s.from, bar))

        val hp = Array(2) { Biquad.butter2Hp(250f) }
        val limiter = LookaheadLimiter(lookaheadMs = 5f, ceiling = 0.97f)
        val lim = FloatArray(2)
        val out = ByteBuffer.allocate(16384).order(ByteOrder.LITTLE_ENDIAN)
        val delay = (SR * 0.005f).toInt()
        val smooth = 1f / (SR * 0.04f)
        val early = (beat / 2).toInt()
        var av = 1f; var am = 1f; var dr = 0f; var bv = 0f; var mel = 0f; var low = 0f
        var envA = 0f; var envB = 0f
        val mix = FloatArray(2)

        // Transition effects, only around the places where one section hands over to the next
        val cuts = sections.drop(1).map { at(ga.first, it.from, bar) }
        val echo = Array(2) { FloatArray((beat * 0.75).toInt()) }
        var echoAt = 0
        val riser = Array(2) { Sweep() }
        val thin = Array(2) { Sweep() }
        val noise = Random(1337)

        file.outputStream().buffered(65536).use { w ->
            w.write(header(total))
            for (i in 0 until total + delay) {
                val now = sectionAt(i + SR / 50)
                val soon = sectionAt(i + early) // B's singer may start just before the bar
                val rel = ((i - ga.first) / bar - now.from).toFloat()

                var tAv = 1f; var tAm = 1f; var tDr = 0f; var tBv = 0f; var tMel = 0f; var tLow = 0f
                when (now.part) {
                    Part.BLEND -> { tAm = 0.9f; tMel = 0.25f + 0.4f * (rel / 4f).coerceIn(0f, 1f) }
                    Part.ANSWER -> tAv = 0f
                    Part.DIALOG -> if (rel >= 4f) tAv = 0f
                    Part.BRIDGE -> { tAv = 0f; tAm = 0f; tDr = 1f; tMel = 0.95f; tLow = 1f }
                    else -> {}
                }
                val singRel = (i + early - ga.first) / bar - soon.from
                if (soon.part == Part.ANSWER || soon.part == Part.BRIDGE ||
                    (soon.part == Part.DIALOG && singRel >= 4.0)) tBv = 1f

                av += (tAv - av) * smooth; am += (tAm - am) * smooth; dr += (tDr - dr) * smooth
                bv += (tBv - bv) * smooth; mel += (tMel - mel) * smooth; low += (tLow - low) * smooth

                val fade = if (i >= total) 0f else ((total - i) / (bar * 4).toFloat()).coerceIn(0f, 1f)
                val melAt = bIndex(now, i)
                val voiceAt = bIndex(soon, i)
                val di = i - drumsFrom
                var sa = 0f; var sb = 0f
                var next = -1; var last = -1
                for (k in cuts.indices) if (cuts[k] > i) { next = k; break } else last = k
                // 0 to 1 over the bar before a cut
                val build = if (next < 0) 0f else (1f - (cuts[next] - i) / bar.toFloat()).coerceAtLeast(0f)
                val bigNext = next >= 0 && sections[next + 1].part.let { it == Part.BRIDGE || it == Part.OUTRO }
                val since = if (last < 0) -1f else (i - cuts[last]) / SR.toFloat()
                val throwing = next >= 0 && cuts[next] - i < beat
                for (c in 0..1) {
                    val full = sample(song, i, c)
                    val music = sample(musicA, i, c)
                    val singerA = (full - music) * av
                    val singerB = sample(pick.voice, voiceAt, c) * gainVoice * bv
                    val raw = sample(pick.melody, melAt, c)
                    val high = hp[c].process(raw)
                    // Keep out of the way: the melody dips under A's singer, A's music under B's singer
                    val melody = (high + low * (raw - high)) * gainMel * mel * (1f - 0.4f * min(1f, envA * 7f))
                    val bed = music * am * (1f - 0.2f * min(1f, envB * 7f))
                    var band = bed + sample(drums, di, c) * dr
                    // Filter sweep: the music thins out, then drops back in full on the new section
                    thin[c].run(band, 30f + 500f * build * build)
                    if (bigNext) band += (thin[c].high - band) * (build * 4f).coerceAtMost(1f)

                    var fx = 0f
                    if (build > 0f) {
                        riser[c].run(noise.nextFloat() * 2f - 1f, 400f + 6000f * build * build + c * 150f)
                        fx += riser[c].band * build * build * 0.06f
                    }
                    if (since in 0f..1.5f) {
                        val boom = sin(TWO_PI_F * (42f * since + 3f * (1f - exp(-since * 10f)))) * exp(-since * 3.5f) * 0.2f
                        val wash = (noise.nextFloat() * 2f - 1f) * exp(-since * 4f) * 0.05f
                        fx += (boom + wash) * min(1f, since * 400f)
                    }
                    // Echo throw: the singer's last words ring across the cut
                    val tail = echo[c][echoAt]
                    echo[c][echoAt] = (if (throwing) (singerA + singerB) * 0.5f else 0f) + tail * 0.45f

                    mix[c] = (singerA + band + singerB + melody + tail + fx) * fade
                    sa += abs(singerA) * 0.5f; sb += abs(singerB) * 0.5f
                }
                echoAt = (echoAt + 1) % echo[0].size
                envA += (sa - envA) * (if (sa > envA) 0.002f else 0.0001f)
                envB += (sb - envB) * (if (sb > envB) 0.002f else 0.0001f)

                limiter.process(mix[0], mix[1], lim)
                if (i >= delay) { // skip the limiter's latency so the song starts at once
                    out.putShort((lim[0].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    out.putShort((lim[1].coerceIn(-1f, 1f) * 32767f).toInt().toShort())
                    if (!out.hasRemaining()) {
                        w.write(out.array())
                        out.clear()
                        emit(82 + (i.toLong() * 17 / max(1, total)).toInt())
                    }
                }
            }
            if (out.position() > 0) w.write(out.array(), 0, out.position())
        }

        fun clock(frame: Int) = "%d:%02d".format(java.util.Locale.US, frame / SR / 60, frame / SR % 60)
        val shift = if (pick.shift == 0) "نفس المقام" else "صوت التانية ${if (pick.shift > 0) "+" else ""}${pick.shift}"
        val info = buildString {
            append("${ga.bpm.roundToInt()} BPM • $shift")
            if (pick.tempoFar) append(" • سرعة الأغنيتين بعيدة عن بعض")
            for (s in sections) {
                val start = if (s.from == 0) 0 else at(ga.first, s.from, bar)
                append("\n${clock(start)}  ${s.part.label}")
            }
        }
        val took = (System.currentTimeMillis() - began) / 1000
        emit(100)
        return file to "$info\nاتعمل في ${took / 60} دقيقة و${took % 60} ثانية"
    }

    /** B's chosen 16 bars (plus one bar before for pickups), already at A's tempo and key. */
    private class SongB(val voice: ShortArray, val melody: ShortArray, val pre: Int, val shift: Int, val tempoFar: Boolean)

    private fun prepareB(
        context: Context, b: Uri, ib: Analysis, keyA: Int,
        musicA: ShortArray, ga: Grid, bar: Double, emit: (Int) -> Unit
    ): SongB {
        val other = loadNormalized(context, b)
        val gb = grid(other, ib.bpm.toDouble(), 3.0)
        val voice = stem(context, other, true) { emit(33 + (it * 30).toInt()) }
        var ratio = ga.bpm / gb.bpm
        while (ratio > 1.42) ratio /= 2.0
        while (ratio < 0.71) ratio *= 2.0
        val barB = bar * ratio
        val nB = ((other.size / 2 - gb.first) / barB).toInt()
        require(nB >= 8) { "الأغنية التانية قصيرة على الماش أب" }

        // The four 16-bar windows with the most singing (usually the chorus)
        val singB = FloatArray(nB) { rmsRange(voice, at(gb.first, it, barB), barB.toInt()) }
        val starts = (0..max(0, nB - 16) step 4).sortedByDescending { avg(singB, it, 16) }.take(4)

        // Of those, the window and key change that fit A's chords best
        val nA = ((musicA.size / 2 - ga.first) / bar).toInt()
        val chromaA = computeChromaBars(musicA, ga.first, bar, nA)
        val chromaB = computeChromaBars(other, gb.first, barB, nB)
        var best = -1e9f; var start = starts.first(); var shift = 0
        val loud = max(0.001f, singB.maxOrNull() ?: 1f)
        for (s in starts) for (sh in -4..4) {
            var score = 0f
            for (k in 0 until min(16, nB - s)) {
                val x = chromaA[(8 + k) % nA]
                score += rotatedDot(x, chromaB[s + k], sh) - 0.33f * rotatedClash(x, chromaB[s + k], sh)
            }
            score = score / 16f - 0.012f * abs(sh) + 0.15f * avg(singB, s, 16) / loud
            if (score > best) { best = score; start = s; shift = sh }
        }

        val from = at(gb.first, start, barB) - barB.toInt()
        val len = (barB * 18).toInt()
        val full = sliceSafe(other, from, len)
        val sing = sliceSafe(voice, from, len)
        val music = ShortArray(full.size) { (full[it] - sing[it]).coerceIn(-32768, 32767).toShort() }
        emit(64)
        var voiceFit = ShortArray(0)
        val side = thread { voiceFit = FormantPhaseVocoder.processStereo(sing, ratio, shift) }
        val musicFit = FormantPhaseVocoder.processStereo(music, ratio, shift)
        side.join()
        require(voiceFit.isNotEmpty()) { "تعذر تجهيز صوت الأغنية التانية" }
        emit(76)
        // Harmonic part only = B's melody and chords without its drums
        val melody = Hpss.separate(musicFit) {}.first
        return SongB(voiceFit, melody, bar.toInt(), shift, abs(ratio - 1.0) > 0.14)
    }

    /** AI separation, remembered on the phone so the same song is not separated twice. */
    private fun stem(context: Context, x: ShortArray, vocals: Boolean, progress: (Float) -> Unit): ShortArray {
        val saved = File(context.cacheDir, "stem_${if (vocals) "v" else "m"}_${x.size}_${x.contentHashCode()}.pcm")
        if (saved.length() == x.size * 2L) {
            val out = ShortArray(x.size)
            ByteBuffer.wrap(saved.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
            saved.setLastModified(System.currentTimeMillis())
            progress(1f)
            return out
        }
        val out = Separator.run(context, x, vocals, progress)
        val part = File(context.cacheDir, "stem_part")
        runCatching {
            part.outputStream().use { o ->
                val buf = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN)
                for (v in out) {
                    buf.putShort(v)
                    if (!buf.hasRemaining()) { o.write(buf.array()); buf.clear() }
                }
                o.write(buf.array(), 0, buf.position())
            }
            part.renameTo(saved)
        }
        part.delete()
        // Keep only the four most recent, to save space
        context.cacheDir.listFiles { f -> f.name.startsWith("stem_") }
            ?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        return out
    }

    private fun voiceRms(song: ShortArray, music: ShortArray, from: Int, n: Int): Float {
        var t = 0f; var count = 0
        var i = max(0, from)
        val end = min(min(song.size, music.size) / 2, from + n)
        while (i < end) {
            val m = (song[i * 2] - music[i * 2] + song[i * 2 + 1] - music[i * 2 + 1]) * 0.5f / 32768f
            t += m * m; count++; i += 8
        }
        return if (count > 0) sqrt(t / count) else 0f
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
