package com.litho.cairn.data.model

data class AlbumGroup(
    val albumId: Long,
    val name: String,
    val artist: String,
    val trackCount: Int,
    val artworkUri: String?
)

data class ArtistGroup(
    val name: String,
    val trackCount: Int,
    val albumCount: Int
)

data class FolderGroup(
    val path: String,
    val displayName: String,
    val trackCount: Int
)
