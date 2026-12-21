package com.suna.player.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** The default name offered for a new playlist: "Playlist 001", or the next number not taken. */
class PlaylistNameTest {

    private fun named(vararg names: String) =
        names.mapIndexed { i, name -> Playlist(id = i.toLong(), name = name, songIds = emptyList()) }

    @Test
    fun firstPlaylistIsNumberOne() {
        assertEquals("Playlist 001", PlaylistStore.nextName(emptyList()))
    }

    @Test
    fun countsOnFromTheOnesTaken() {
        assertEquals("Playlist 003", PlaylistStore.nextName(named("Playlist 001", "Playlist 002")))
    }

    @Test
    fun fillsAGapLeftByADeletedPlaylist() {
        assertEquals("Playlist 002", PlaylistStore.nextName(named("Playlist 001", "Playlist 003")))
    }

    @Test
    fun namesTheUserChoseDoNotCount() {
        val existing = named("Road trip", "My Playlist 001", "Playlist 001b", "playlist 001")
        assertEquals("Playlist 001", PlaylistStore.nextName(existing))
    }

    @Test
    fun aNumberWithoutLeadingZerosStillCounts() {
        assertEquals("Playlist 002", PlaylistStore.nextName(named("Playlist 1")))
    }

    @Test
    fun goesPastThreeDigits() {
        val existing = named(*(1..999).map { "Playlist %03d".format(it) }.toTypedArray())
        assertEquals("Playlist 1000", PlaylistStore.nextName(existing))
    }
}
