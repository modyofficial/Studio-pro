package com.mixdj.studio

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.*
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.transformer.*
import java.io.File

/** Speed/pitch first, then effects: the preview sounds like the exported file. */
private class Chain(fx: Fx) : DefaultAudioSink.AudioProcessorChain {
    private val sonic = SonicAudioProcessor()
    private val processors = arrayOf<AudioProcessor>(sonic, fx)
    override fun getAudioProcessors(): Array<AudioProcessor> = processors
    override fun applyPlaybackParameters(playbackParameters: PlaybackParameters): PlaybackParameters {
        sonic.setSpeed(playbackParameters.speed)
        sonic.setPitch(playbackParameters.pitch)
        return playbackParameters
    }
    override fun applySkipSilenceEnabled(skipSilenceEnabled: Boolean) = false
    override fun getMediaDuration(playoutDuration: Long): Long =
        if (sonic.isActive) sonic.getMediaDuration(playoutDuration) else playoutDuration
    override fun getSkippedOutputFrameCount() = 0L
}

class Engine(private val context: Context) {
    val fx = Fx()
    private val fx2 = Fx()
    private var retries = 0
    var lastError: String? = null
        private set
    private var exporter: Transformer? = null
    val player = build(fx, true)
    val second = build(fx2, false)

    private fun build(processor: Fx, focus: Boolean): ExoPlayer {
        val factory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context).setAudioProcessorChain(Chain(processor)).build()
        }
        val attrs = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build()
        return ExoPlayer.Builder(context, factory).build().apply {
            setAudioAttributes(attrs, focus)
            // An error leaves the player dead until prepare() is called again
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    lastError = "${error.errorCodeName} ${error.cause?.message ?: ""}"
                    if (retries++ < 3) prepare()
                }
            })
        }
    }

    private var mixed: Project? = null

    fun apply(p: Project) {
        // Keep the second song in time and in key when the first one changes
        mixed?.let { setParams(second, matched(p, it), p.pitch * ratio) }
        fx.apply(p)
        setParams(player, p.speed, p.pitch)
        if (player.playerError != null) player.prepare()
    }

    private fun setParams(target: ExoPlayer, speed: Float, pitch: Float) {
        val next = PlaybackParameters(speed, pitch)
        if (target.playbackParameters != next) target.playbackParameters = next
    }

    var startA = 0L
        private set
    var startB = 0L
        private set
    private var ratio = 1f
    private var waiting: Player.Listener? = null

    private fun cancelWaiting() {
        waiting?.let { player.removeListener(it); second.removeListener(it) }
        waiting = null
    }

    @Volatile var renderPercent = -1
    private var mix: File? = null

    fun playMix(song: Song, file: File, p: Project) {
        load(Song(-1, song.title, "", Uri.fromFile(file)), p)
        mix = file
    }

    fun load(song: Song, p: Project) {
        mix = null
        retries = 0
        lastError = null
        cancelWaiting()
        second.stop()
        mixed = null
        startA = 0L
        startB = 0L
        fx.gain = 1f
        apply(p)
        val same = player.currentMediaItem?.localConfiguration?.uri == song.uri &&
            player.playbackState != Player.STATE_IDLE
        if (!same) {
            player.setMediaItem(MediaItem.fromUri(song.uri))
            player.prepare()
        } else if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        player.play()
    }

    /** The second song is only a layer: no extra effects, so the mix stays clear. */
    private fun layer(p: Project) = p.copy(d8 = 0f, reverb = 0f, bass = 0f, beat = 0f)

    /** Matches tempo and key, then starts both songs together on a detected beat. */
    fun mashup(a: Song, pa: Project, b: Song, pb: Project, aMs: Long, bMs: Long) {
        load(a, pa)
        player.pause()
        mixed = pb
        startA = aMs
        startB = bMs
        ratio = pb.pitch / pa.pitch
        fx.gain = 0.6f
        fx2.apply(layer(pb))
        fx2.gain = 0.45f
        setParams(second, matched(pa, pb), pb.pitch)
        second.setMediaItem(MediaItem.fromUri(b.uri), bMs)
        second.prepare()
        player.seekTo(aMs)
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player.playbackState == Player.STATE_READY && second.playbackState == Player.STATE_READY) {
                    cancelWaiting()
                    player.play()
                    second.play()
                }
            }
        }
        waiting = listener
        player.addListener(listener)
        second.addListener(listener)
    }

    fun matched(pa: Project, pb: Project): Float {
        var r = pa.bpm * pa.speed / pb.bpm
        while (r > 1.42f) r /= 2
        while (r < 0.71f) r *= 2
        return r
    }

    private fun item(song: Song, p: Project, speed: Float, gain: Float, startMs: Long): EditedMediaItem {
        val sonic = SonicAudioProcessor().apply {
            setSpeed(speed)
            setPitch(p.pitch)
            setOutputSampleRateHz(44100)
        }
        val effect = Fx().also { it.apply(p); it.gain = gain }
        val clip = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs).build()
        return EditedMediaItem.Builder(MediaItem.Builder().setUri(song.uri).setClippingConfiguration(clip).build())
            .setRemoveVideo(true)
            .setEffects(Effects(listOf(sonic, effect), emptyList()))
            .build()
    }

    fun export(a: Song, pa: Project, b: Song?, pb: Project?, done: (String) -> Unit) {
        val made = mix
        if (made != null) {
            val plain = pa.speed == 1f && pa.pitch == 1f && pa.d8 == 0f && pa.reverb == 0f && pa.bass == 0f && pa.beat == 0f
            if (plain) {
                val main = android.os.Handler(android.os.Looper.getMainLooper())
                kotlin.concurrent.thread {
                    val text = runCatching { publish(made, "mashup_${System.currentTimeMillis()}.wav") }
                        .getOrElse { "Export failed: ${it.message}" }
                    main.post { done(text) }
                }
            } else render(Song(-1, a.title, "", Uri.fromFile(made)), pa, null, null, done)
        } else render(a, pa, b, pb, done)
    }

    private fun render(a: Song, pa: Project, b: Song?, pb: Project?, done: (String) -> Unit) {
        val title = a.title.replace(Regex("[\\\\/:*?\"<>|]"), " ").trim().take(40)
        val name = "${title}_mixdj_${System.currentTimeMillis()}.m4a"
        val temp = File(context.cacheDir, name)
        val gain = if (b == null) 1f else 0.6f
        val from = if (b == null) 0L else startA
        val sequences = mutableListOf(EditedMediaItemSequence(listOf(item(a, pa, pa.speed, gain, from))))
        if (b != null && pb != null)
            sequences += EditedMediaItemSequence(listOf(item(b, layer(pb).copy(pitch = pa.pitch * ratio), matched(pa, pb), 0.45f, startB)))
        // Free the players' decoders while exporting
        player.pause()
        second.pause()
        player.stop()
        second.stop()
        fun finish(text: String) {
            exporter = null
            player.prepare()
            if (mixed != null) second.prepare()
            done(text)
        }
        val transformer = Transformer.Builder(context)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    // Copy off the main thread so the screen does not freeze
                    kotlin.concurrent.thread {
                        val text = runCatching { publish(temp, name) }.getOrElse { "Save failed: ${it.message}" }
                        temp.delete()
                        android.os.Handler(context.mainLooper).post { finish(text) }
                    }
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    temp.delete()
                    finish("Export failed: ${exportException.errorCodeName} ${exportException.cause?.message ?: ""}")
                }
            }).build()
        exporter = transformer
        transformer.start(Composition.Builder(sequences).build(), temp.absolutePath)
    }

    /** 0..99 while encoding; must be called on the main thread. */
    fun progress(): Int {
        if (renderPercent >= 0) return renderPercent
        val holder = ProgressHolder()
        val state = exporter?.getProgress(holder) ?: return 99
        return if (state == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress.coerceAtMost(99) else 0
    }

    private fun publish(temp: File, name: String): String {
        if (Build.VERSION.SDK_INT < 29) {
            val target = File(context.getExternalFilesDir(Environment.DIRECTORY_MUSIC), name)
            temp.copyTo(target, true)
            return "Saved to ${target.path}"
        }
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, if (name.endsWith(".wav")) "audio/x-wav" else "audio/mp4")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/MixDJ")
        }
        val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)!!
        try {
            context.contentResolver.openOutputStream(uri)!!.use { out -> temp.inputStream().use { it.copyTo(out) } }
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null) // no half-written songs
            throw e
        }
        return "Saved to Music/MixDJ"
    }

    fun release() { player.release(); second.release() }
}
