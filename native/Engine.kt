package com.mixdj.studio

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.*
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.transformer.*
import java.io.File

class Engine(private val context: Context) {
    val fx = Fx()
    private val fx2 = Fx()
    val player = build(fx, true)
    val second = build(fx2, false)

    private fun build(processor: Fx, focus: Boolean): ExoPlayer {
        val factory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf(processor)).build()
        }
        val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        return ExoPlayer.Builder(context, factory).build().apply { setAudioAttributes(attrs, focus) }
    }

    private var mixed: Project? = null

    fun apply(p: Project) {
        // Keep the second song in time when the first one changes speed
        mixed?.let { second.playbackParameters = PlaybackParameters(matched(p, it), it.pitch) }
        fx.apply(p)
        player.playbackParameters = PlaybackParameters(p.speed, p.pitch)
    }

    fun load(song: Song, p: Project) {
        second.stop()
        mixed = null
        fx.gain = 1f
        apply(p)
        player.setMediaItem(MediaItem.fromUri(song.uri))
        player.prepare()
    }

    /** Plays two songs together; the second is stretched to the first one's BPM. */
    fun mashup(a: Song, pa: Project, b: Song, pb: Project) {
        load(a, pa)
        mixed = pb
        fx.gain = 0.6f
        fx2.apply(pb)
        fx2.gain = 0.6f
        second.playbackParameters = PlaybackParameters(matched(pa, pb), pb.pitch)
        second.setMediaItem(MediaItem.fromUri(b.uri))
        second.prepare()
        player.play()
        second.play()
    }

    fun matched(pa: Project, pb: Project): Float {
        var r = pa.bpm * pa.speed / pb.bpm
        while (r > 1.5f) r /= 2
        while (r < 0.67f) r *= 2
        return r
    }

    private fun item(song: Song, p: Project, speed: Float, gain: Float): EditedMediaItem {
        val sonic = SonicAudioProcessor().apply {
            setSpeed(speed)
            setPitch(p.pitch)
            setOutputSampleRateHz(44100)
        }
        val effect = Fx().also { it.apply(p); it.gain = gain }
        return EditedMediaItem.Builder(MediaItem.fromUri(song.uri))
            .setRemoveVideo(true)
            .setEffects(Effects(listOf(sonic, effect), emptyList()))
            .build()
    }

    fun export(a: Song, pa: Project, b: Song?, pb: Project?, done: (String) -> Unit) {
        val title = a.title.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().take(40)
        val name = "${title}_mixdj_${System.currentTimeMillis()}.m4a"
        val temp = File(context.cacheDir, name)
        val gain = if (b == null) 1f else 0.6f
        val sequences = mutableListOf(EditedMediaItemSequence(listOf(item(a, pa, pa.speed, gain))))
        if (b != null && pb != null)
            sequences += EditedMediaItemSequence(listOf(item(b, pb, matched(pa, pb), gain)))
        val transformer = Transformer.Builder(context)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    // Copy off the main thread so the screen does not freeze
                    kotlin.concurrent.thread {
                        val text = runCatching { publish(temp, name) }.getOrElse { "فشل الحفظ: ${it.message}" }
                        temp.delete()
                        android.os.Handler(context.mainLooper).post { done(text) }
                    }
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    temp.delete()
                    done("فشل التصدير: ${exportException.message}")
                }
            }).build()
        transformer.start(Composition.Builder(sequences).build(), temp.absolutePath)
    }

    private fun publish(temp: File, name: String): String {
        if (Build.VERSION.SDK_INT < 29) {
            val target = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), name)
            temp.copyTo(target, true)
            return "اتحفظت في ${target.path}"
        }
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/MixDJ")
        }
        val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)!!
        try {
            context.contentResolver.openOutputStream(uri)!!.use { out -> temp.inputStream().use { it.copyTo(out) } }
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null) // no half-written songs
            throw e
        }
        return "اتحفظت في Music/MixDJ"
    }

    fun release() { player.release(); second.release() }
}
