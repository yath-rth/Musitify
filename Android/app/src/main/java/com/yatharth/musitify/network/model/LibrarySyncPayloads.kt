package com.yatharth.musitify.network.model

import kotlinx.serialization.Serializable

/** GET /sync. Note: the server currently also returns soft-deleted rows here. */
@Serializable
data class FetchLibraryPayload(
    val playlists: List<NPlaylist> = emptyList(),
    val likedSongs: List<NSong> = emptyList(),
    val playlist_songs: List<MPlaylist_Song> = emptyList(),
)
