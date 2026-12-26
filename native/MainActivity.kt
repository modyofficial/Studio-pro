package com.mixdj.studio

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.util.Size
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.concurrent.thread

class MainActivity : FlutterActivity() {
    private val audio by lazy { Engine(applicationContext) }
    private val prefs by lazy { getSharedPreferences("projects", MODE_PRIVATE) }
    private var songs = listOf<Song>()
    private var pending: MethodChannel.Result? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "mixdj").setMethodCallHandler { call, result ->
            try { handle(call, result) } catch (e: Exception) { result.error("native", e.message, null) }
        }
    }

    private fun song(id: Any?) = songs.first { it.id == (id as Number).toLong() }

    private fun background(result: MethodChannel.Result, work: () -> Any?) {
        thread {
            val out = runCatching(work)
            runOnUiThread {
                out.fold({ result.success(it) }, { result.error("native", it.message, null) })
            }
        }
    }

    private fun handle(call: MethodCall, result: MethodChannel.Result) {
        fun map(k: String) = projectOf(call.argument<Map<String, Any>>(k)!!)
        when (call.method) {
            "permission" -> {
                val name = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                    else Manifest.permission.READ_EXTERNAL_STORAGE
                if (checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED) result.success(true)
                else { pending = result; requestPermissions(arrayOf(name), 1) }
            }
            "songs" -> background(result) {
                songs = loadSongs(applicationContext)
                songs.map { mapOf("id" to it.id, "title" to it.title, "artist" to it.artist) }
            }
            "art" -> {
                val uri = song(call.argument("id")).uri
                background(result) {
                    if (Build.VERSION.SDK_INT < 29) null else runCatching {
                        val bytes = ByteArrayOutputStream()
                        contentResolver.loadThumbnail(uri, Size(128, 128), null)
                            .compress(Bitmap.CompressFormat.PNG, 100, bytes)
                        bytes.toByteArray()
                    }.getOrNull()
                }
            }
            "projects" -> result.success(prefs.all.values.map { text ->
                val json = JSONObject(text as String)
                json.keys().asSequence().associateWith { json.get(it) }
            })
            "save" -> {
                val p = map("p")
                prefs.edit().putString("${p.songId}", JSONObject(p.toMap()).toString()).apply()
                result.success(null)
            }
            "delete" -> { prefs.edit().remove("${call.argument<Number>("id")}").apply(); result.success(null) }
            "load" -> { audio.load(song(call.argument("id")), map("p")); result.success(null) }
            "apply" -> { audio.apply(map("p")); result.success(null) }
            "play" -> { audio.player.play(); result.success(null) }
            "progress" -> result.success(audio.progress())
            "toggle" -> {
                if (audio.player.playbackState == 1) audio.player.prepare()
                if (audio.player.playWhenReady && audio.player.playbackState != 4) { audio.player.pause(); audio.second.pause() }
                else {
                    if (audio.player.playbackState == 4) { audio.player.seekTo(audio.startA); audio.second.seekTo(audio.startB) }
                    audio.player.play()
                    if (audio.second.playbackState != 1) audio.second.play()
                }
                result.success(audio.player.playWhenReady)
            }
            "stop" -> { audio.player.stop(); audio.second.stop(); result.success(null) }
            "state" -> {
                if (audio.player.playbackState == 4) audio.second.pause()
                result.success(mapOf("playing" to audio.player.isPlaying, "error" to audio.lastError,
                    "position" to audio.player.currentPosition,
                    "duration" to audio.player.duration.coerceAtLeast(0)))
            }
            "auto" -> {
                val uri = song(call.argument("id")).uri
                val p = map("p")
                background(result) { autoTune(p, analyze(applicationContext, uri)).toMap() }
            }
            "mashup" -> {
                val a = song(call.argument("a"))
                val b = song(call.argument("b"))
                val pa = map("pa")
                val pb = map("pb")
                thread {
                    val both = runCatching { analyze(applicationContext, a.uri) to analyze(applicationContext, b.uri) }
                    runOnUiThread {
                        both.fold({ (x, y) ->
                            val first = pa.copy(bpm = x.bpm, key = x.key, energy = x.energy)
                            var second = pb.copy(bpm = y.bpm, key = y.key)
                            fun root(k: Int) = k % 12 + if (k >= 12) 3 else 0
                            val shift = ((root(x.key) - root(y.key)) % 12 + 18) % 12 - 6
                            val ok = shift in -2..2
                            if (ok) second = second.copy(pitch = first.pitch * Math.pow(2.0, shift / 12.0).toFloat())
                            audio.mashup(a, first, b, second, x.beatMs, y.beatMs)
                            result.success(mapOf("pa" to first.toMap(), "pb" to second.toMap(), "ok" to ok))
                        }, { result.error("native", it.message, null) })
                    }
                }
            }
            "export" -> {
                val b = call.argument<Any>("b")?.let { song(it) }
                audio.export(song(call.argument("a")), map("pa"), b, b?.let { map("pb") }) { result.success(it) }
            }
            else -> result.notImplemented()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            pending?.success(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            pending = null
        }
    }

    override fun onDestroy() { audio.release(); super.onDestroy() }
}
