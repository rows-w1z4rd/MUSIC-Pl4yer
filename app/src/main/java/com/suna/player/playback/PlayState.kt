package com.suna.player.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util

/**
 * Whether play buttons should show "pause": the player is set to play, even if the next track
 * is still loading. [Player.isPlaying] is briefly false while a track changes, which made the
 * buttons blink between play and pause on every skip. Same rule as the phone's media controls.
 */
@OptIn(UnstableApi::class)
fun Player.showsPause(): Boolean = !Util.shouldShowPlayButton(this)
