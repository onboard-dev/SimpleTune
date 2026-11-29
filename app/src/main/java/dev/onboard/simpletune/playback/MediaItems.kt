package dev.onboard.simpletune.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import dev.onboard.simpletune.data.Folder
import dev.onboard.simpletune.data.Hit
import dev.onboard.simpletune.data.Track

fun Track.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(mediaId)
    .setUri(uri)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(name)
            .setArtist(folder.name)
            .setAlbumTitle(folder.name)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
    )
    .build()

fun Folder.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(mediaId)
    .setMediaMetadata(
        MediaMetadata.Builder()
            .setTitle(name.ifEmpty { "SimpleTune" })
            .setIsBrowsable(true)
            .setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
            .build()
    )
    .build()

fun Hit.toMediaItem(): MediaItem = when (this) {
    is Hit.FolderHit -> folder.toMediaItem()
    is Hit.TrackHit -> track.toMediaItem()
}
