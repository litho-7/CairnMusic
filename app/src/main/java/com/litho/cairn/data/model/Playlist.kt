package com.litho.cairn.data.model

data class Playlist(
    val id: Long,
    val name: String,
    val createdAt: Long,
    val trackCount: Int = 0,
    val isSystemFavorites: Boolean = false
) {
    companion object {
        const val FAVORITES_ID = 1L
    }
}
