package com.suna.player.playback

import androidx.media3.common.C
import com.suna.player.SunaApp
import com.suna.player.ui.common.TrackArt
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import androidx.media3.session.SessionCommand
import android.os.Bundle
import java.text.NumberFormat
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.suna.player.data.Song
import com.suna.player.data.albumArtUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class QueueEntry(
    val mediaId: String,
    val title: String,
    val artist: String,
    /** The track's own cover, for the image loader. */
    val artUri: Any?,
    val playNext: Boolean,
)

data class PlayerUiState(
    val queue: List<QueueEntry> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val durationMs: Long = 0,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val shuffle: Boolean = false,
    /** Extra plays left of the current track, from holding the play button. */
    val repeatsLeft: Int = 0,
    /**
     * Queue positions in the order they will play: with shuffle on, the player's shuffled
     * order; otherwise simply first to last.
     */
    val playOrder: List<Int> = emptyList(),
) {
    val current: QueueEntry? get() = queue.getOrNull(currentIndex)

    /** Where the current track is in [playOrder]. */
    val currentOrderPosition: Int get() = playOrder.indexOf(currentIndex)
}

/**
 * The UI's handle on the playback service. Connected while the app is on screen and released
 * when it is not, so nothing stays bound in the background.
 */
class PlayerConnection(private val context: Context) {

    companion object {
        /** Start index meaning "the play button above a list": see [play]. */
        const val PLAY_ALL = -1
    }

    private var controller: MediaController? = null

    /** A play request made before the link to the player was up; run once it is. */
    private var waitingPlay: (() -> Unit)? = null

    /** Whether a failed link has already been tried a second time. */
    private var retried = false
    private var future: ListenableFuture<MediaController>? = null

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    /** Short messages for the user, shown by the app just above the mini player. */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            publish(player, rebuildQueue = events.contains(Player.EVENT_TIMELINE_CHANGED))
        }
    }

    fun connect() {
        if (future != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val pending = MediaController.Builder(context, token)
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
                    publish(controller, rebuildQueue = false)
                }
            })
            .buildAsync()
        future = pending
        pending.addListener(
            {
                if (future !== pending) return@addListener
                try {
                    val c = pending.get()
                    controller = c
                    c.addListener(listener)
                    publish(c, rebuildQueue = true)
                    retried = false
                    waitingPlay?.let { waitingPlay = null; it() }
                } catch (_: Exception) {
                    future = null
                    // One more try: the service may simply have been starting up.
                    if (!retried) {
                        retried = true
                        connect()
                    }
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    /** Shows a short message above the mini player. */
    fun notify(message: String) {
        _notices.tryEmit(message)
    }

    /** The audio session the music plays in, for the phone's sound effects; 0 if not known. */
    val audioSessionId: Int
        get() = controller?.sessionExtras?.getInt(PlaybackService.EXTRA_AUDIO_SESSION, 0) ?: 0

    fun release() {
        controller?.removeListener(listener)
        controller = null
        waitingPlay = null
        retried = false
        future?.let { MediaController.releaseFuture(it) }
        future = null
    }

    private fun publish(player: Player, rebuildQueue: Boolean) {
        val queue = if (rebuildQueue) {
            List(player.mediaItemCount) { player.getMediaItemAt(it).toEntry() }
        } else {
            _state.value.queue
        }
        _state.value = PlayerUiState(
            queue = queue,
            currentIndex = if (queue.isEmpty()) -1 else player.currentMediaItemIndex,
            isPlaying = player.showsPause(),
            // Before the file is read (a restored queue, not played yet) the player doesn't know
            // the length; show the library's instead of 0:00.
            durationMs = player.duration.takeIf { it > 0 }
                ?: player.currentMediaItem?.knownDurationMs() ?: 0L,
            repeatMode = player.repeatMode,
            shuffle = player.shuffleModeEnabled,
            repeatsLeft = (player as? MediaController)?.sessionExtras
                ?.getInt(PlaybackService.EXTRA_REPEATS_LEFT) ?: 0,
            playOrder = if (!rebuildQueue && player.shuffleModeEnabled == _state.value.shuffle &&
                _state.value.playOrder.size == queue.size
            ) {
                _state.value.playOrder
            } else {
                playOrder(player, queue.size)
            },
        )
    }

    /** The order the player will go through the queue, read from its timeline. */
    private fun playOrder(player: Player, size: Int): List<Int> {
        val timeline = player.currentTimeline
        if (!player.shuffleModeEnabled || timeline.windowCount != size) return List(size) { it }
        val order = ArrayList<Int>(size)
        var i = timeline.getFirstWindowIndex(true)
        while (i != C.INDEX_UNSET && order.size < size) {
            order += i
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
        }
        // Anything the walk missed goes at the end, so every track is still listed.
        if (order.size < size) {
            val seen = order.toHashSet()
            (0 until size).filterTo(order) { it !in seen }
        }
        return order
    }

    // --- Starting playback ---

    /**
     * Plays [songs] from [startIndex]. With [PLAY_ALL] (the play button above a list) it works
     * like Samsung's: with shuffle on it starts on a random track, so every press brings a new
     * song, and with shuffle off it starts at the top; a short message says how many tracks.
     */
    /** Where the current queue was started from, such as "playlist:12", for the playing bars. */
    private val _source = MutableStateFlow<String?>(null)
    val source: StateFlow<String?> = _source.asStateFlow()

    private val hiddenIds: Set<Long> get() = (context.applicationContext as SunaApp).hidden.ids.value

    fun play(all: List<Song>, startIndex: Int, source: String? = null) {
        val c = controller ?: run {
            // Tapped before the link to the player is up: play it as soon as it is.
            waitingPlay = { play(all, startIndex, source) }
            connect()
            return
        }
        // Hidden tracks never play from a list; only the very track tapped is kept.
        val tapped = all.getOrNull(startIndex)
        val songs = all.filter { it.id !in hiddenIds || it == tapped }
        val startIndex = if (tapped != null) songs.indexOf(tapped) else startIndex
        if (songs.isEmpty()) return
        _source.value = source
        val start = when {
            startIndex != PLAY_ALL -> startIndex.coerceIn(0, songs.lastIndex)
            c.shuffleModeEnabled -> songs.indices.random()
            else -> 0
        }
        c.setMediaItems(songs.map { it.toMediaItem() }, start, 0L)
        c.prepare()
        c.play()
        if (startIndex == PLAY_ALL) {
            val count = NumberFormat.getIntegerInstance().format(songs.size)
            val what = if (songs.size == 1) "1 track" else "$count tracks"
            val message = if (c.shuffleModeEnabled) "Playing $what in shuffle" else "Playing $what"
            _notices.tryEmit(message)
        }
    }

    fun shuffleAll(songs: List<Song>, source: String? = null) {
        val playable = songs.filter { it.id !in hiddenIds }
        if (playable.isNotEmpty()) play(playable.shuffled(), 0, source)
    }

    // --- Queue ---

    fun playNext(songs: List<Song>) {
        val c = controller ?: return
        if (songs.isEmpty()) return
        if (c.mediaItemCount == 0) {
            play(songs, 0)
            return
        }
        val index = playNextInsertIndex(c.currentMediaItemIndex, c.mediaItemCount) {
            c.getMediaItemAt(it).isPlayNext()
        }
        c.addMediaItems(index, songs.map { it.toMediaItem(playNext = true) })
        _notices.tryEmit(if (songs.size == 1) "\"${songs[0].title}\" will play next" else "${songs.size} tracks will play next")
    }

    fun addToQueue(songs: List<Song>) {
        val c = controller ?: return
        if (songs.isEmpty()) return
        if (c.mediaItemCount == 0) {
            play(songs, 0)
            return
        }
        c.addMediaItems(songs.map { it.toMediaItem() })
        _notices.tryEmit(if (songs.size == 1) "Added to the queue" else "${songs.size} tracks added to the queue")
    }

    fun playQueueItem(index: Int) {
        val c = controller ?: return
        if (index !in 0 until c.mediaItemCount) return
        c.seekTo(index, 0L)
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    fun removeFromQueue(index: Int) {
        val c = controller ?: return
        if (index in 0 until c.mediaItemCount) c.removeMediaItem(index)
    }

    /** Takes these tracks out of the queue, except the one playing now. */
    fun removeFromQueue(ids: Set<Long>) {
        val c = controller ?: return
        for (i in c.mediaItemCount - 1 downTo 0) {
            if (i != c.currentMediaItemIndex && c.getMediaItemAt(i).mediaId.toLongOrNull() in ids) c.removeMediaItem(i)
        }
    }

    fun moveInQueue(from: Int, to: Int) {
        val c = controller ?: return
        val range = 0 until c.mediaItemCount
        if (from in range && to in range && from != to) c.moveMediaItem(from, to)
    }

    /** Reshuffles everything that comes after the current song. */
    fun shuffleUpcoming() {
        val c = controller ?: return
        val from = c.currentMediaItemIndex + 1
        val count = c.mediaItemCount
        if (count - from < 2) return
        val shuffled = (from until count).map { c.getMediaItemAt(it).withPlayNext(false) }.shuffled()
        c.replaceMediaItems(from, count, shuffled)
    }

    // --- Transport ---

    fun togglePlay() {
        val c = controller ?: return
        if (c.showsPause()) {
            c.pause()
            return
        }
        when (c.playbackState) {
            // A restored queue, or one stopped by an error, has to be prepared first.
            Player.STATE_IDLE -> c.prepare()
            // The queue finished: start again from the top.
            Player.STATE_ENDED -> c.seekTo(0, 0L)
            else -> Unit
        }
        c.play()
    }

    fun next() {
        controller?.seekToNextMediaItem()
    }

    fun previous() {
        controller?.seekToPrevious()
    }

    fun seekTo(positionMs: Long) {
        val c = controller ?: return
        // Named with its track, because a queue restored at launch isn't loaded until play is
        // pressed, and until then the player ignores a plain seek within the track.
        c.seekTo(c.currentMediaItemIndex, positionMs)
    }

    fun positionMs(): Long = controller?.currentPosition?.coerceAtLeast(0) ?: 0L

    fun toggleShuffle() {
        val c = controller ?: return
        c.shuffleModeEnabled = !c.shuffleModeEnabled
    }

    /** Plays the current track [times] more times (1 to 3), starting playback if paused. */
    fun repeatCurrent(times: Int) {
        val c = controller ?: return
        if (c.mediaItemCount == 0) return
        c.sendCustomCommand(
            SessionCommand(PlaybackService.COMMAND_REPEAT_TIMES, Bundle.EMPTY),
            Bundle().apply { putInt(PlaybackService.EXTRA_TIMES, times) },
        )
        if (!c.showsPause()) togglePlay()
    }

    /** Jumps forward or back within the track, for holding the next and previous buttons. */
    fun nudge(deltaMs: Long) {
        val c = controller ?: return
        val duration = c.duration.takeIf { it > 0 } ?: return
        c.seekTo((c.currentPosition + deltaMs).coerceIn(0, (duration - 500).coerceAtLeast(0)))
    }

    fun cycleRepeat() {
        val c = controller ?: return
        c.repeatMode = when (c.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
    }
}

private fun MediaItem.toEntry(): QueueEntry {
    return QueueEntry(
        mediaId = mediaId,
        title = mediaMetadata.title?.toString() ?: "Unknown title",
        artist = mediaMetadata.artist?.toString() ?: "Unknown artist",
        artUri = playableUri()?.let { TrackArt(it) },
        playNext = isPlayNext(),
    )
}
