package com.mixdj.studio

data class Project(
    val songId: Long,
    val speed: Float = 1f, val pitch: Float = 1f,
    val d8: Float = 0f, val reverb: Float = 0f, val bass: Float = 0f, val beat: Float = 0f,
    val bpm: Float = 0f, val key: Int = -1, val energy: Float = 0.5f,
    val size: Float = 1f, val time: Float = 0.6f, val linked: Boolean = false
)

fun Project.toMap(): Map<String, Any> = mapOf(
    "id" to songId, "speed" to speed.toDouble(), "pitch" to pitch.toDouble(), "d8" to d8.toDouble(),
    "reverb" to reverb.toDouble(), "bass" to bass.toDouble(), "beat" to beat.toDouble(),
    "bpm" to bpm.toDouble(), "key" to key, "energy" to energy.toDouble(),
    "size" to size.toDouble(), "time" to time.toDouble(), "linked" to linked
)

fun projectOf(m: Map<*, *>): Project {
    fun f(k: String) = (m[k] as Number).toFloat()
    return Project((m["id"] as Number).toLong(), f("speed"), f("pitch"), f("d8"), f("reverb"), f("bass"),
        f("beat"), f("bpm"), (m["key"] as Number).toInt(), f("energy"), f("size"), f("time"), m["linked"] as Boolean)
}
