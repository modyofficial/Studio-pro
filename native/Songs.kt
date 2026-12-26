package com.mixdj.studio

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

data class Song(val id: Long, val title: String, val artist: String, val uri: Uri)

fun loadSongs(context: Context): List<Song> {
    val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val columns = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST
    )
    val songs = mutableListOf<Song>()
    context.contentResolver.query(
        collection, columns,
        "${MediaStore.Audio.Media.IS_MUSIC} != 0", null,
        "${MediaStore.Audio.Media.TITLE} ASC"
    )?.use { c ->
        while (c.moveToNext()) {
            val id = c.getLong(0)
            songs += Song(
                id,
                c.getString(1) ?: "بدون اسم",
                c.getString(2) ?: "غير معروف",
                ContentUris.withAppendedId(collection, id)
            )
        }
    }
    return songs
}
