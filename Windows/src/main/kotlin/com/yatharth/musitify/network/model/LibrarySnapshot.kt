package com.yatharth.musitify.network.model

import kotlinx.serialization.Serializable

/**
 * `GET {base}/sync` response (decode-only, lenient: every field optional / nullable).
 * Field names follow the server exactly: `likedSongs` is camelCase, the rest snake_case.
 * Known server issue: soft-deleted rows (unliked songs, deleted playlists, removed entries) are
 * still included; the client relies on the action log's timestamps to hide them.
 */
@Suppress("PropertyName", "ConstructorParameterNaming")
@Serializable
data class LibrarySnapshot(
    val likedSongs: List<SnapshotSong>? = null,
    val playlists: List<SnapshotPlaylist>? = null,
    val playlist_songs: List<SnapshotPlaylistSong>? = null,
)

@Suppress("PropertyName", "ConstructorParameterNaming")
@Serializable
data class SnapshotSong(
    val id: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val url: String? = null,
    val downloaded_at: Long? = null,
)

@Suppress("PropertyName", "ConstructorParameterNaming")
@Serializable
data class SnapshotPlaylist(
    val id: String? = null,
    val name: String? = null,
    val created_on: Long? = null,
)

@Suppress("PropertyName", "ConstructorParameterNaming")
@Serializable
data class SnapshotPlaylistSong(
    val playlist_id: String? = null,
    val song_id: String? = null,
    val position: Int? = null,
    val added_on: Long? = null,
)
