package com.suna.player.playback

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import com.suna.player.widget.WidgetInfo
import androidx.media3.exoplayer.DefaultLoadControl
import android.media.audiofx.AudioEffect
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionCommand
import android.os.Bundle
import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.suna.player.MainActivity
import com.suna.player.R
import com.suna.player.SunaApp
import com.suna.player.widget.WidgetRenderer
import com.suna.player.widget.toWidgetInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the player. Media3 keeps it in the foreground (with the media notification) only while
 * music is playing, and provides lock screen, Bluetooth and headset controls.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private lateinit var store: QueueStore
    private val app get() = application as SunaApp

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val io = Dispatchers.IO.limitedParallelism(1) // keeps saves in order
    private var restoreDone = false

    override fun onCreate() {
        super.onCreate()
        store = QueueStore(this)

        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(
                        DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                        DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                        /* bufferForPlaybackMs = */ 500,
                        /* bufferForPlaybackAfterRebufferMs = */ 1000,
                    )
                    .build(),
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        player.repeatMode = store.repeatMode
        player.shuffleModeEnabled = store.shuffle
        player.addListener(PlayerEvents())

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        // The status bar and notification show an electric guitar instead of a play symbol.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply {
                setSmallIcon(R.drawable.ic_stat_guitar)
            },
        )

        session = MediaSession.Builder(this, player)
            .setSessionActivity(openApp)
            .setCallback(SessionCallback())
            .setBitmapLoader(TrackBitmapLoader(this))
            .build()

        // Tells the phone's sound effects (Samsung's "Sound quality and effects", an equalizer
        // app) which audio to work on, and lets the app open their settings for it.
        sendBroadcast(effectsIntent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION))
        publishExtras()

        scope.launch {
            app.settings.skipSilence.collect { player.skipSilenceEnabled = it }
        }
        scope.launch {
            app.settings.audioOffload.collect { setAudioOffload(it) }
        }
        scope.launch {
            app.settings.endlessPlay.collect { on ->
                endless = on
                if (on) topUpQueue()
            }
        }
        // Endless play picks from the library, which may not be loaded if the app's screen
        // was never opened in this run (for example, play was pressed on the widget).
        if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            app.library.start()
        }

        restoreQueue()
    }

    /**
     * Puts the last queue back without preparing it: nothing is decoded and no notification
     * appears until the user actually presses play.
     */
    private fun restoreQueue() {
        scope.launch {
            val saved = withContext(io) { store.load() }
            if (saved != null && saved.items.isNotEmpty() && player.mediaItemCount == 0) {
                player.setMediaItems(
                    saved.items,
                    saved.index.coerceIn(0, saved.items.lastIndex),
                    saved.positionMs.coerceAtLeast(0),
                )
            }
            restoreDone = true
            // If the user started something before the restore finished, record that instead.
            if (player.mediaItemCount > 0) saveQueue()
            updateWidget()
        }
    }

    /**
     * With offload on, the phone's audio chip decodes while the screen is off and the CPU can
     * sleep. It is a setting because some phones skip or stutter with it.
     */
    private fun setAudioOffload(on: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(
                AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(
                        if (on) {
                            AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                        } else {
                            AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                        },
                    )
                    .setIsGaplessSupportRequired(true)
                    .build(),
            )
            .build()
    }

    private fun saveQueue() {
        val snapshot = List(player.mediaItemCount) { player.getMediaItemAt(it) }
        scope.launch(io) { store.saveQueue(snapshot) }
    }

    private fun savePosition() {
        if (!restoreDone) return
        store.savePosition(player.currentMediaItemIndex, player.currentPosition.coerceAtLeast(0))
    }

    // --- Endless play ---

    private var endless = true

    /**
     * When the last track of the queue starts and nothing repeats, adds a batch of library
     * tracks that aren't already in the queue, so playback carries on by itself. Returns true
     * if tracks were added.
     */
    private fun topUpQueue(): Boolean {
        if (!endless || !restoreDone) return false
        if (player.mediaItemCount == 0 || player.hasNextMediaItem()) return false
        if (player.repeatMode != Player.REPEAT_MODE_OFF || repeatsLeft > 0) return false
        val hidden = app.hidden.ids.value
        val library = app.library.songs.value.filter { it.id !in hidden }
        if (library.isEmpty()) return false
        val inQueue = HashSet<String>(player.mediaItemCount)
        for (i in 0 until player.mediaItemCount) inQueue += player.getMediaItemAt(i).mediaId
        // Prefer tracks not heard in this queue; with a small library, allow repeats again.
        val fresh = library.filter { it.id.toString() !in inQueue }.ifEmpty { library }
        val batch = fresh.shuffled().take(ENDLESS_BATCH).map { song ->
            song.toMediaItem().let { it.buildUpon().setUri(it.playableUri()).build() }
        }
        // In shuffle mode the player would scatter new tracks through the whole shuffle order,
        // mostly before the current one, where they'd never play. Keep the order as it was and
        // put the (already random) batch after it instead.
        val order = if (player.shuffleModeEnabled) shuffleSequence() else null
        val start = player.mediaItemCount
        player.addMediaItems(batch)
        if (order != null) {
            val indices = (order + (start until start + batch.size)).toIntArray()
            player.setShuffleOrder(DefaultShuffleOrder(indices, System.nanoTime()))
        }
        return true
    }

    /**
     * "Play next" puts tracks right after the current one in the queue. In shuffle mode the
     * player follows its own shuffled order instead, where new tracks land at random; this moves
     * them to come straight after the current track in that order too. Does nothing when the
     * order is already right, so it can run after every queue change.
     */
    private fun keepPlayNextUpNext() {
        if (!player.shuffleModeEnabled || player.mediaItemCount < 2) return
        val current = player.currentMediaItemIndex
        val upNext = ArrayList<Int>()
        var i = current + 1
        while (i < player.mediaItemCount && player.getMediaItemAt(i).isPlayNext()) upNext += i++
        if (upNext.isEmpty()) return
        val order = shuffleSequence()
        val rest = order.filter { it !in upNext }
        val at = rest.indexOf(current)
        if (at < 0) return
        val wanted = rest.take(at + 1) + upNext + rest.drop(at + 1)
        if (wanted != order) {
            player.setShuffleOrder(DefaultShuffleOrder(wanted.toIntArray(), System.nanoTime()))
        }
    }

    /**
     * A "play next" track that has been played is an ordinary queue track again; otherwise in
     * shuffle mode it would keep being pulled up to play next.
     */
    private fun clearPlayNext(index: Int, mediaId: String) {
        if (index !in 0 until player.mediaItemCount) return
        val item = player.getMediaItemAt(index)
        if (item.mediaId == mediaId && item.isPlayNext()) {
            player.replaceMediaItem(index, item.withPlayNext(false))
        }
    }

    /**
     * The player shuffles a new list with its first track at a random place in the order, so
     * the tracks placed before it were skipped (with endless play off, a shuffled album of 8
     * could stop after 4). This makes the current track first and keeps the rest as shuffled.
     */
    private fun putCurrentFirst() {
        if (!player.shuffleModeEnabled || player.mediaItemCount < 2) return
        val current = player.currentMediaItemIndex
        val order = shuffleSequence()
        if (order.firstOrNull() == current) return
        val wanted = listOf(current) + order.filter { it != current }
        player.setShuffleOrder(DefaultShuffleOrder(wanted.toIntArray(), System.nanoTime()))
    }

    /** The queue's tracks as the player knew them at the last change, to spot added ones. */
    private var knownTracks: Set<Any> = emptySet()

    /**
     * "Add to queue" in shuffle mode: the player would drop the new tracks at random places in
     * its shuffled order, often before the current one, where they'd never play this round. They
     * go to the end of the order instead, as they would with shuffle off. "Play next" tracks are
     * placed by [keepPlayNextUpNext], and a whole new list is left to [putCurrentFirst].
     */
    private fun keepAddedAtEnd() {
        val timeline = player.currentTimeline
        val window = Timeline.Window()
        val tracks = List(timeline.windowCount) { timeline.getWindow(it, window).uid }
        val before = knownTracks
        knownTracks = tracks.toHashSet()
        if (!player.shuffleModeEnabled || before.isEmpty() || tracks.isEmpty()) return
        // The playing track is new as well: that's a whole new list, not an addition.
        if (tracks.getOrNull(player.currentMediaItemIndex) !in before) return
        val added = tracks.indices.filter { tracks[it] !in before && !player.getMediaItemAt(it).isPlayNext() }
        if (added.isEmpty()) return
        val addedSet = added.toHashSet()
        val order = shuffleSequence()
        val wanted = order.filter { it !in addedSet } + added
        if (wanted != order) {
            player.setShuffleOrder(DefaultShuffleOrder(wanted.toIntArray(), System.nanoTime()))
        }
    }

    /** Queue positions in the order shuffle mode plays them. */
    private fun shuffleSequence(): List<Int> {
        val timeline = player.currentTimeline
        val out = ArrayList<Int>(timeline.windowCount)
        var i = timeline.getFirstWindowIndex(true)
        while (i != C.INDEX_UNSET) {
            out += i
            i = timeline.getNextWindowIndex(i, Player.REPEAT_MODE_OFF, true)
        }
        return out
    }

    /** Counts a play for the statistics and the "most played" page. */
    private fun recordPlay(item: MediaItem, listenedMs: Long) {
        val songId = item.mediaId.toLongOrNull() ?: return
        scope.launch(Dispatchers.IO) { app.db.stats().recordPlay(songId, listenedMs) }
    }

    /** The track and play state the widget last showed, so it's redrawn only on a real change. */
    private var widgetShows: Pair<WidgetInfo?, Boolean>? = null

    /** Refreshes home screen widgets, if there are any. */
    private fun updateWidget() {
        val playing = player.showsPause()
        val info = player.currentMediaItem?.toWidgetInfo()
        val shows = info to playing
        if (shows == widgetShows) return
        widgetShows = shows
        val context = applicationContext
        scope.launch(Dispatchers.IO) { WidgetRenderer.render(context, info, playing) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    /** Swiping the app away stops everything unless music is actually playing. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        savePosition()
        val stopped = player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE
        if (!player.playWhenReady || player.mediaItemCount == 0 || stopped) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        sendBroadcast(effectsIntent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION))
        savePosition()
        positionSaver?.cancel()
        val info = player.currentMediaItem?.toWidgetInfo()
        val context = applicationContext
        Thread { WidgetRenderer.render(context, info, isPlaying = false) }.start()
        session?.release()
        session = null
        player.release()
        scope.cancel()
        super.onDestroy()
    }

    /** The track whose play was counted when the queue ended, so it isn't counted again. */
    private var countedAtEnd: String? = null

    /** Files that failed one after another; reset once something plays. */
    private var errorsInRow = 0

    /** Saves the position every 10 seconds while playing, so a crash resumes close to it. */
    private var positionSaver: Job? = null

    private fun keepSavingPosition(playing: Boolean) {
        positionSaver?.cancel()
        positionSaver = if (playing) {
            scope.launch {
                while (true) {
                    delay(10_000)
                    savePosition()
                }
            }
        } else {
            null
        }
    }

    private inner class PlayerEvents : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                )
            ) {
                updateWidget()
            }
            if (!restoreDone) return
            if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) keepSavingPosition(player.isPlaying)
            // Topping up while the last track plays keeps the change of track gapless.
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_REPEAT_MODE_CHANGED)) {
                topUpQueue()
            }
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) saveQueue()
            if (events.contains(Player.EVENT_REPEAT_MODE_CHANGED)) {
                if (changingRepeat) {
                    changingRepeat = false
                } else {
                    // The listener chose a repeat mode themselves: that ends a "repeat N times".
                    stopRepeats(restore = false)
                    store.repeatMode = player.repeatMode
                }
            }
            if (events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
                store.shuffle = player.shuffleModeEnabled
            }
            // Shuffle switched on: the current track starts the shuffled round.
            if (events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) && player.shuffleModeEnabled) {
                putCurrentFirst()
            }
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) keepAddedAtEnd()
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
                keepPlayNextUpNext()
            }
            if (events.containsAny(
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                )
            ) {
                savePosition()
            }
        }

        /**
         * A song counts as played when it finishes, or when it is left after 30 seconds or more.
         */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            val item = oldPosition.mediaItem ?: return
            val finished = reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
            // A new list can put a different track at the same position number, so the track
            // itself is compared too. A repeat loop keeps both the same.
            val left = oldPosition.mediaItemIndex != newPosition.mediaItemIndex ||
                reason == Player.DISCONTINUITY_REASON_REMOVE ||
                item.mediaId != newPosition.mediaItem?.mediaId
            if (left) clearPlayNext(oldPosition.mediaItemIndex, item.mediaId)
            if (repeatsLeft > 0) {
                when {
                    // One more time through the same track.
                    finished && !left -> setRepeatsLeft(repeatsLeft - 1)
                    // Skipping to another track cancels the remaining repeats.
                    left -> stopRepeats(restore = true)
                }
            }
            // The last track of a queue was already counted when the queue ended; starting over
            // isn't a second play of it.
            val alreadyCounted = !finished && countedAtEnd == item.mediaId
            if (!alreadyCounted && (finished || (left && oldPosition.positionMs >= MIN_COUNTED_MS))) {
                recordPlay(item, oldPosition.positionMs)
            }
            countedAtEnd = null
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                // A new list: the track it starts on starts the shuffled round too, and files
                // that failed in the old list don't count against the new one.
                putCurrentFirst()
                errorsInRow = 0
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) errorsInRow = 0
        }

        /** The last song of the queue ends without a transition, so it is counted here. */
        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                player.currentMediaItem?.let {
                    recordPlay(it, player.duration.coerceAtLeast(0))
                    countedAtEnd = it.mediaId
                }
                // Normally the queue was topped up earlier; this catches a queue that reached
                // its end some other way (for example, endless play was just switched on).
                if (topUpQueue() && player.hasNextMediaItem()) {
                    player.seekToNextMediaItem()
                    player.play()
                }
            }
        }

        /** A file that was deleted or cannot be decoded is skipped instead of stopping. */
        override fun onPlayerError(error: PlaybackException) {
            // Every track failing (a folder deleted, an SD card out) would otherwise skip round
            // and round for ever with repeat on.
            errorsInRow++
            if (errorsInRow >= player.mediaItemCount) return
            if (player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
            }
        }
    }

    // --- "Repeat this track N times", started by holding the play button ---

    private var repeatsLeft = 0
    private var repeatModeBefore = Player.REPEAT_MODE_OFF
    private var changingRepeat = false

    /** Plays the current track [times] more times, then goes back to the previous repeat mode. */
    private fun startRepeats(times: Int) {
        if (times <= 0) return stopRepeats(restore = true)
        if (repeatsLeft == 0) repeatModeBefore = player.repeatMode
        if (player.repeatMode != Player.REPEAT_MODE_ONE) {
            changingRepeat = true
            player.repeatMode = Player.REPEAT_MODE_ONE
        }
        setRepeatsLeft(times)
    }

    private fun setRepeatsLeft(n: Int) {
        repeatsLeft = n
        if (n == 0) restoreRepeatMode()
        publishExtras()
    }

    private fun stopRepeats(restore: Boolean) {
        if (repeatsLeft == 0) return
        repeatsLeft = 0
        if (restore) restoreRepeatMode()
        publishExtras()
    }

    /** What the app's screens read from the session: repeats left and the audio session. */
    private fun publishExtras() {
        session?.setSessionExtras(
            Bundle().apply {
                putInt(EXTRA_REPEATS_LEFT, repeatsLeft)
                putInt(EXTRA_AUDIO_SESSION, player.audioSessionId)
            },
        )
    }

    private fun effectsIntent(action: String) = Intent(action)
        .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, player.audioSessionId)
        .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
        .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)

    private fun restoreRepeatMode() {
        if (player.repeatMode != repeatModeBefore) {
            changingRepeat = true
            player.repeatMode = repeatModeBefore
        }
    }

    private inner class SessionCallback : MediaSession.Callback {
        /** Lets the app's own screens send the "repeat N times" command. */
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(COMMAND_REPEAT_TIMES, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == COMMAND_REPEAT_TIMES) {
                startRepeats(args.getInt(EXTRA_TIMES))
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            return super.onCustomCommand(session, controller, customCommand, args)
        }

        /** Items sent from the UI lose their playable address on the way; restore it here. */
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
            val resolved = mediaItems.map { item ->
                item.buildUpon().setUri(item.playableUri()).build()
            }.toMutableList()
            return Futures.immediateFuture(resolved)
        }

        /**
         * Headphone buttons and the system can ask to resume after the app was closed:
         * hand back the saved queue and position.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val result = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            scope.launch {
                val saved = withContext(io) { store.load() }
                if (saved == null || saved.items.isEmpty()) {
                    result.setException(UnsupportedOperationException("Nothing to resume"))
                } else {
                    result.set(
                        MediaSession.MediaItemsWithStartPosition(
                            saved.items,
                            saved.index.coerceIn(0, saved.items.lastIndex),
                            saved.positionMs.coerceAtLeast(0),
                        ),
                    )
                }
            }
            return result
        }
    }

    companion object {
        const val COMMAND_REPEAT_TIMES = "com.suna.player.REPEAT_TIMES"
        const val EXTRA_TIMES = "times"
        const val EXTRA_REPEATS_LEFT = "repeats_left"
        const val EXTRA_AUDIO_SESSION = "audio_session"

        const val MIN_COUNTED_MS = 30_000L
        const val ENDLESS_BATCH = 20
    }
}
