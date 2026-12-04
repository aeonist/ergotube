package app.freshtuber.player.music

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import app.freshtuber.BuildConfig
import app.freshtuber.core.connectivity.NetworkMonitor
import app.freshtuber.data.downloads.Downloads
import app.freshtuber.data.music.MusicDiscovery
import app.freshtuber.data.music.MusicLibrary
import app.freshtuber.data.music.MusicSource
import app.freshtuber.data.music.MusicTrack
import app.freshtuber.data.settings.AppSettings
import app.freshtuber.data.settings.MusicQuality
import app.freshtuber.player.Chapter
import app.freshtuber.player.PlayerController
import app.freshtuber.player.StreamResolver
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

sealed interface MusicSleep {
    data object Off : MusicSleep
    /** Stops when the current song ends. */
    data object EndOfSong : MusicSleep
    data class Minutes(val value: Int) : MusicSleep
}

data class MusicState(
    val queue: MusicQueue = MusicQueue(),
    /** Playing, or about to (buffering while it should play). */
    val playing: Boolean = false,
    val buffering: Boolean = false,
    /** Songs that failed to load in this run; the queue skips them. */
    val unavailable: Set<String> = emptySet(),
    val sleep: MusicSleep = MusicSleep.Off,
    /** When the minutes timer ends, wall clock ms. */
    val sleepEndsAt: Long = 0,
    /** Chapters of a long mix, from the timestamps in its description. */
    val chapters: List<Chapter> = emptyList(),
    val radioLoading: Boolean = false,
) {
    val active get() = queue.current != null
}

sealed interface MusicEvent {
    /** [count] songs could not be played and were skipped. */
    data class Skipped(val count: Int) : MusicEvent
    /** Music was stopped from the dock; it can come back with «Вернуть». */
    data object Stopped : MusicEvent
    data object Failed : MusicEvent
    /**
     * Songs cannot load at all right now, so music stopped instead of running through the list:
     * YouTube refuses this address ([botCheck], often a VPN) or the connection is too weak.
     */
    data class Blocked(val botCheck: Boolean) : MusicEvent
}

/**
 * The music player: its own ExoPlayer for audio only, apart from the video player, so a video
 * can start while a song waits paused in the dock. Only one of them sounds at a time. The
 * player holds the current song and up to two prepared successors, so songs follow
 * each other without a gap; the rest of the queue lives in [MusicQueue].
 */
@OptIn(UnstableApi::class)
@Singleton
class MusicPlayer @Inject constructor(
    @param:ApplicationContext private val context: Context,
    okHttp: okhttp3.OkHttpClient,
    private val resolver: StreamResolver,
    private val downloads: Downloads,
    private val library: MusicLibrary,
    private val discovery: MusicDiscovery,
    private val settings: AppSettings,
    private val network: NetworkMonitor,
    private val video: PlayerController,
    /** The song's loudness for the light behind the music player. */
    val pulse: AudioPulse,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)


    val player: ExoPlayer by lazy {
        // Whole songs: the buffer takes up to 15 minutes, so a song arrives in one or two
        // requests and the radio sleeps until the next one.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(60_000, 15 * 60_000, 1_000, 2_000)
            .setTargetBufferBytes(48 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val upstream = okHttp.newBuilder().apply { interceptors().clear() }.addInterceptor(app.freshtuber.player.GoogleVideoInterceptor()).build()
        val audioSource = app.freshtuber.player.ChunkedDataSource.Factory(androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(upstream))
        val sources = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, video.cachedPlayback(audioSource)))
        // The pulse tap sits in the audio chain: it reads the sound on its way out, unchanged.
        ExoPlayer.Builder(context, pulse.renderers(context))
            .setMediaSourceFactory(sources)
            .setLoadControl(load)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
            .also { it.addListener(listener) }
    }

    private val _state = MutableStateFlow(MusicState())
    val state: StateFlow<MusicState> = _state.asStateFlow()
    private val _events = MutableSharedFlow<MusicEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<MusicEvent> = _events.asSharedFlow()

    val favoriteIds: StateFlow<Set<String>> = library.favorites.map { list -> list.map { it.id }.toSet() }
        .stateIn(scope, SharingStarted.Eagerly, emptySet())

    private val queue get() = _state.value.queue
    /** The player holds [MusicQueue.current] (false after a restart until Play). */
    private var loaded = false
    private var loadJob: Job? = null
    /** «Как музыку» until the song's sound plays; meanwhile the video goes on sounding. */
    private var handOver: MusicHandOver? = null
    private var nextJob: Job? = null
    private var tickJob: Job? = null
    private var sleepJob: Job? = null
    private var radioJob: Job? = null
    private var saveJob: Job? = null
    private var scanJob: Job? = null
    private val gapLock = app.freshtuber.player.GapLock(context, "music")
    private var retried: String? = null
    private var skippedInRow = 0
    private var stoppedSnapshot: MusicQueue? = null
    private var controller: ListenableFuture<MediaController>? = null
    /** Headphones went away and paused the song; with the setting on, their return resumes it. */
    private var pausedByUnplug = false

    init {
        scope.launch {
            library.readState<MusicQueue>(STATE_KEY)?.takeIf { it.current != null }?.let { saved ->
                if (_state.value.queue.current == null) _state.update { it.copy(queue = saved) }
            }
        }
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        audio.registerAudioDeviceCallback(object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>) {
                if (!pausedByUnplug || added.none { it.isSink && it.type in HEADPHONES }) return
                scope.launch { if (settings.preferences.first().enabled(app.freshtuber.data.settings.AppFeature.MusicResumeOnConnect)) play() }
            }
        }, android.os.Handler(android.os.Looper.getMainLooper()))
        // Only one thing sounds: a video starting pauses the song, which waits in the dock.
        video.player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                // While «Как музыку» hands over, the video sounds until the song plays: it must not pause it.
                if (isPlaying && player.playWhenReady && handOver == null) player.pause()
            }
        })
    }

    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            refreshPlaying()
            if (isPlaying) {
                startTicking()
                // The song took over: the video it came from stops at this moment, not earlier.
                if (handOver != null) { handOver = null; video.stop() }
                else if (video.player.isPlaying) video.player.pause()
            } else saveSoon(immediate = true)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            refreshPlaying()
            if (playbackState == Player.STATE_ENDED) onEnded()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            pausedByUnplug = !playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
            refreshPlaying()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT || mediaItem == null) return
            val id = mediaItem.mediaId
            when (id) {
                queue.track?.id -> Unit
                queue.next?.id -> queue.advance(explicit = false)?.let { setQueue(it) }
                else -> return
            }
            // The previous song leaves the player; the new one is item 0.
            val index = player.currentMediaItemIndex
            if (index > 0) player.removeMediaItems(0, index)
            nextJob?.cancel()
            onSongStarted()
            if (_state.value.sleep == MusicSleep.EndOfSong) finishSleep()
        }

        override fun onPlayerError(error: PlaybackException) {
            val track = queue.track ?: return
            val position = player.currentPosition
            if (BuildConfig.DEBUG) Log.w("MusicPlayer", "error ${error.errorCodeName} on ${track.id}")
            // Stream addresses expire after some hours: look the song up once more.
            val pending = handOver?.takeIf { it.trackId == track.id }
            if (track.isYouTube && retried != track.id && error.errorCode in RETRYABLE) {
                retried = track.id
                resolver.invalidate(track.videoId)
                loadCurrent(position, play = pending?.play ?: true, keepHandOver = pending != null)
                return
            }
            // The song never took over from the video: the video simply goes on.
            if (pending != null) { abandonHandOver(pending); return }
            // The connection, not the song: the next one would fail the same way.
            if (track.isYouTube && error.errorCode in CONNECTION_ERRORS) { stopBlocked(botCheck = false); return }
            markUnavailable(track)
            skipUnavailable()
        }
    }

    private fun refreshPlaying() {
        val playing = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
        _state.update { it.copy(playing = playing, buffering = player.playbackState == Player.STATE_BUFFERING) }
    }

    // Starting music.

    /** Plays [tracks] from [start] as the collection («Перемешать» reorders only these). */
    fun playCollection(tracks: List<MusicTrack>, start: Int = 0, title: String? = null, shuffle: Boolean? = null) {
        if (tracks.isEmpty()) return
        // Tapping the song that is already on, in the list it was started from, goes on with it.
        if (shuffle == null && isCurrent(tracks.getOrNull(start), title)) { resume(); return }
        val next = MusicQueue.start(tracks, start, title, queue.takeIf { it.current != null }, shuffle ?: queue.shuffle)
        setQueue(next)
        loadCurrent(0, play = true)
    }

    /** One song and radio after it. */
    fun playRadio(track: MusicTrack, title: String? = null, startMs: Long = 0) {
        if (startMs == 0L && queue.collectionAll.size == 1 && isCurrent(track, title)) { resume(); return }
        setQueue(MusicQueue.radio(track, title, queue.takeIf { it.current != null }))
        loadCurrent(startMs, play = true)
    }

    private fun isCurrent(track: MusicTrack?, title: String?): Boolean =
        track != null && queue.track?.id == track.id && queue.title == title

    /** The current song keeps its second: nothing happens while it plays, Play when it is paused. */
    private fun resume() {
        if (!_state.value.playing) play()
    }

    /**
     * «Как музыку» on the watch page: the song goes on as audio from the same second, with
     * radio after it. Everything is read from the video at the tap, before the watch page goes,
     * and the hand-over lives here, not on that page. The video keeps sounding until the song
     * really plays, then it stops; if the song cannot be found the video goes on and the queue
     * is put back as it was.
     */
    fun takeOverFromVideo(track: MusicTrack, title: String?) {
        val holdsVideo = video.player.currentMediaItem?.mediaId == track.videoId
        val tapPosition = if (holdsVideo) video.player.currentPosition.coerceAtLeast(0) else 0L
        // The video's own audio stream: the song starts without a second lookup.
        val streamUrl = if (holdsVideo) video.streamingAudioUrl(track.videoId) else null
        val previous = queue.takeIf { it.current != null }?.let { it.copy(positionMs = if (loaded) player.currentPosition else it.positionMs) }
        clearPlayer()
        val pending = MusicHandOver(track.id, track.videoId, tapPosition, previous)
        handOver = pending
        // The song shows at once (dock line, player) at the video's second, so Play resumes there.
        setQueue(MusicQueue.radio(track, title, previous).copy(positionMs = tapPosition))
        _state.update { it.copy(playing = true, buffering = true, chapters = emptyList()) }
        ensureSession()
        loadJob = scope.launch {
            val item = try { handOverItem(track, streamUrl) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.w("MusicPlayer", "hand-over failed ${track.id}: ${e.javaClass.simpleName}")
                if (handOver === pending) abandonHandOver(pending)
                return@launch
            }
            if (handOver !== pending) return@launch
            player.setMediaItem(item, pending.startMs(video.player.currentMediaItem?.mediaId, video.player.currentPosition))
            player.prepare()
            player.playWhenReady = pending.play
            loaded = true
            // Paused meanwhile: nothing will take over by playing, so the video goes now.
            if (!pending.play) { handOver = null; video.stop() }
            onSongStarted()
        }
    }

    private suspend fun handOverItem(track: MusicTrack, streamUrl: String?): MediaItem {
        val quick = streamUrl?.takeIf {
            downloads.localAudio(track.videoId) == null && settings.preferences.first().musicQuality(network.wifi.value) != MusicQuality.Economy
        }
        return if (quick != null) item(track, quick) else mediaItem(track)
    }

    /** The song could not take over: the video goes on, the queue is as before, and the listener is told. */
    private fun abandonHandOver(pending: MusicHandOver) {
        handOver = null
        clearPlayer()
        setQueue(pending.previous ?: MusicQueue(shuffle = queue.shuffle, repeat = queue.repeat, endless = queue.endless))
        _state.update { it.copy(playing = false, buffering = false) }
        _events.tryEmit(MusicEvent.Failed)
    }

    fun playNext(track: MusicTrack) {
        if (queue.current == null) { playRadio(track); return }
        setQueue(queue.playNext(track))
    }

    fun playLast(track: MusicTrack) {
        if (queue.current == null) { playCollection(listOf(track)); return }
        setQueue(queue.playLast(track))
    }

    // Transport.

    fun play() {
        if (queue.current == null) return
        // The hand-over is on its way: Play waits for it instead of loading the song again from 0.
        handOver?.takeIf { !loaded }?.let { it.play = true; _state.update { s -> s.copy(playing = true) }; return }
        if (video.player.isPlaying) video.player.pause()
        ensureSession()
        if (!loaded) { loadCurrent(queue.positionMs, play = true); return }
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    fun pause() {
        handOver?.let { pending ->
            // Paused before the song took over: both fall silent, the song waits at its second.
            pending.play = false
            video.player.pause()
            if (!loaded) { _state.update { it.copy(playing = false) }; return }
            handOver = null
            video.stop()
        }
        player.pause()
    }

    fun toggle() { if (_state.value.playing) pause() else play() }

    fun seekTo(ms: Long) {
        if (!loaded) { handOver?.seek(ms); setQueue(queue.copy(positionMs = ms)); return }
        player.seekTo(ms)
    }

    fun seekBy(ms: Long) {
        val duration = player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        seekTo((player.currentPosition + ms).coerceIn(0, duration))
    }

    /** Next song, or in a long mix with chapters the next chapter. */
    fun next() {
        val chapters = _state.value.chapters
        if (chapters.isNotEmpty() && loaded) {
            val seconds = player.currentPosition / 1000
            chapters.firstOrNull { it.startSeconds > seconds }?.let { player.seekTo(it.startSeconds * 1000); return }
        }
        val advanced = queue.advance(explicit = true) ?: return
        val target = advanced.track ?: return
        setQueue(advanced)
        if (loaded && player.mediaItemCount > 1 && player.getMediaItemAt(1).mediaId == target.id) {
            player.seekTo(1, 0)
            if (!player.playWhenReady) player.play()
        } else loadCurrent(0, play = true)
    }

    /** Back to the start of the song (or chapter), or to the previous song near the start. */
    fun previous() {
        val position = if (loaded) player.currentPosition else queue.positionMs
        val chapters = _state.value.chapters
        if (chapters.isNotEmpty() && loaded) {
            val seconds = position / 1000
            val current = Chapter.at(chapters, seconds)
            val index = chapters.indexOf(current)
            if (current != null && seconds - current.startSeconds > 3) { player.seekTo(current.startSeconds * 1000); return }
            if (index > 0) { player.seekTo(chapters[index - 1].startSeconds * 1000); return }
        }
        if (position > 3_000 || queue.history.isEmpty()) { seekTo(0); return }
        val back = queue.back() ?: return
        setQueue(back)
        loadCurrent(0, play = true)
    }

    fun jump(index: Int) {
        val next = queue.jump(index) ?: return
        setQueue(next)
        loadCurrent(0, play = true)
    }

    /** Plays a song from the played part of the queue again (index into the history). */
    fun replay(index: Int) {
        val back = queue.backTo(index) ?: return
        setQueue(back)
        loadCurrent(0, play = true)
    }

    /** Hold Next: scans forward while the finger stays down. */
    fun scan(on: Boolean) {
        scanJob?.cancel()
        if (!on || !loaded) return
        scanJob = scope.launch {
            while (isActive) {
                val duration = player.duration.takeIf { it > 0 } ?: break
                player.seekTo((player.currentPosition + 2_500).coerceAtMost(duration - 500))
                delay(160)
            }
        }
    }

    fun setShuffle(on: Boolean) = setQueue(queue.withShuffle(on))
    fun toggleShuffle() = setShuffle(!queue.shuffle)
    fun cycleRepeat() = setQueue(queue.copy(repeat = queue.repeat.next()))
    fun setEndless(on: Boolean) = setQueue(queue.withEndless(on))
    fun remove(layer: QueueLayer, index: Int) = setQueue(queue.remove(layer, index))
    fun restore(layer: QueueLayer, index: Int, track: MusicTrack) = setQueue(queue.restore(layer, index, track))
    fun move(layer: QueueLayer, from: Int, to: Int) = setQueue(queue.move(layer, from, to))

    /** Stops the music; «Вернуть» brings it back with [undoStop]. */
    fun stop() {
        if (queue.current == null) return
        stoppedSnapshot = queue.copy(positionMs = if (loaded) player.currentPosition else queue.positionMs)
        clearPlayer()
        setQueue(MusicQueue(shuffle = queue.shuffle, repeat = queue.repeat, endless = queue.endless))
        _events.tryEmit(MusicEvent.Stopped)
        releaseSession()
    }

    fun undoStop() {
        val snapshot = stoppedSnapshot ?: return
        stoppedSnapshot = null
        setQueue(snapshot)
        loadCurrent(snapshot.positionMs, play = true)
    }

    fun setSleep(timer: MusicSleep) {
        sleepJob?.cancel()
        player.volume = 1f
        _state.update { it.copy(sleep = timer, sleepEndsAt = (timer as? MusicSleep.Minutes)?.let { m -> System.currentTimeMillis() + m.value * 60_000L } ?: 0) }
        val minutes = (timer as? MusicSleep.Minutes)?.value ?: return
        sleepJob = scope.launch {
            delay(minutes * 60_000L - FADE_MS)
            // The last 30 seconds fade out.
            val steps = 30
            repeat(steps) { step ->
                player.volume = 1f - (step + 1f) / steps
                delay(FADE_MS / steps)
            }
            finishSleep()
        }
    }

    private fun finishSleep() {
        sleepJob?.cancel()
        player.pause()
        player.volume = 1f
        _state.update { it.copy(sleep = MusicSleep.Off, sleepEndsAt = 0) }
    }

    suspend fun toggleFavorite(track: MusicTrack): Boolean = library.toggleFavorite(track)

    // Loading.

    private fun setQueue(next: MusicQueue) {
        val before = queue
        _state.update { it.copy(queue = next) }
        if (before.upcomingPair() != next.upcomingPair() || before.track?.id != next.track?.id) syncNext()
        player.repeatMode = if (next.repeat == RepeatMode.One) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        fillRadio()
        saveSoon()
    }

    /** Loads the current song into the player and plays it from [startMs]. */
    private fun loadCurrent(startMs: Long, play: Boolean, keepHandOver: Boolean = false) {
        val track = queue.track ?: return
        // Another song (or a fresh start) replaces the hand-over; the video is paused once it plays.
        if (!keepHandOver) handOver = null
        loadJob?.cancel()
        nextJob?.cancel()
        // The old song falls silent at once while the new one is looked up. The player keeps an
        // item meanwhile (the new song's name, not loaded yet): an empty player loses its
        // notification and the service its foreground, and in the background the next song then
        // never starts.
        if (loaded) { player.stop(); loaded = false }
        if (player.mediaItemCount > 0) player.setMediaItem(pendingItem(track))
        _state.update { it.copy(buffering = true, playing = play, chapters = emptyList()) }
        // With the screen off nothing else keeps the phone awake during the lookup.
        gapLock.hold()
        loadJob = scope.launch {
            // A skip starts the next lookup from inside this one: only the latest lets go.
            try { loadInto(track, startMs, play, keepHandOver) } finally { if (loadJob === coroutineContext[Job]) gapLock.release() }
        }
    }

    private suspend fun loadInto(track: MusicTrack, startMs: Long, play: Boolean, keepHandOver: Boolean) {
        ensureSession()
        val item = try { patientMediaItem(track) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("MusicPlayer", "unavailable ${track.id}: ${e.javaClass.simpleName}")
            handOver?.takeIf { keepHandOver && it.trackId == track.id }?.let { abandonHandOver(it); return }
            // YouTube refusing this address or a dead connection is not about this song:
            // skipping would only mark the whole list unavailable in a few seconds.
            val botCheck = app.freshtuber.player.BotCheck.matches(e)
            if (track.isYouTube && (botCheck || e is java.io.IOException)) { stopBlocked(botCheck); return }
            markUnavailable(track)
            skipUnavailable()
            return
        }
        player.setMediaItem(item, startMs)
        player.prepare()
        player.playWhenReady = play
        loaded = true
        onSongStarted()
    }

    private fun onSongStarted() {
        val track = queue.track ?: return
        skippedInRow.takeIf { it > 0 }?.let { _events.tryEmit(MusicEvent.Skipped(it)) }
        skippedInRow = 0
        _state.update { it.copy(chapters = emptyList()) }
        scope.launch { library.recordPlay(track) }
        if (track.isYouTube && track.durationMs > LONG_TRACK_MS) loadChapters(track)
        startTicking()
        saveSoon()
    }

    /** Long mixes: chapters from the description, once the song plays. */
    private fun loadChapters(track: MusicTrack) {
        scope.launch {
            delay(3_000)
            try {
                val chapters = resolver.completed(resolver.resolveAudio(track.videoId)).chapters
                if (queue.track?.id == track.id) _state.update { it.copy(chapters = chapters) }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    private fun markUnavailable(track: MusicTrack) {
        _state.update { it.copy(unavailable = it.unavailable + track.id) }
    }

    /** The current song cannot play: go on with the next playable one, and say so once. */
    private fun skipUnavailable() {
        skippedInRow++
        if (skippedInRow > MAX_SKIPS) {
            _events.tryEmit(MusicEvent.Skipped(skippedInRow)); skippedInRow = 0
            clearPlayer(); return
        }
        val next = queue.advance(explicit = true)
        if (next?.current == null) {
            _events.tryEmit(MusicEvent.Skipped(skippedInRow)); skippedInRow = 0
            clearPlayer(); return
        }
        setQueue(next)
        loadCurrent(0, play = true)
    }

    private fun clearPlayer() {
        handOver = null
        loadJob?.cancel(); nextJob?.cancel(); tickJob?.cancel(); scanJob?.cancel()
        gapLock.release()
        player.stop()
        player.clearMediaItems()
        loaded = false
        // A song that never loaded fires no player event, so the dock would keep showing «pause».
        _state.update { it.copy(chapters = emptyList(), playing = false, buffering = false) }
    }

    /** Songs cannot load at all: stop on the current one (play tries again) and say why. */
    private fun stopBlocked(botCheck: Boolean) {
        skippedInRow = 0
        clearPlayer()
        // The song stays in the notification, paused: in the background that is where Play tries again.
        queue.track?.let { player.playWhenReady = false; player.setMediaItem(pendingItem(it)) }
        _events.tryEmit(MusicEvent.Blocked(botCheck))
    }

    /** A slow mobile network often drops one lookup: one quiet second try before giving up. */
    private suspend fun patientMediaItem(track: MusicTrack): MediaItem = try {
        mediaItem(track)
    } catch (e: java.io.IOException) {
        if (!track.isYouTube) throw e
        delay(1_000)
        resolver.invalidate(track.videoId)
        mediaItem(track)
    }

    @Throws(Exception::class)
    private suspend fun mediaItem(track: MusicTrack): MediaItem {
        val uri: String = when (track.source) {
            MusicSource.Phone -> track.uri ?: throw IllegalStateException("no uri")
            MusicSource.YouTube -> downloads.localAudio(track.videoId)?.second ?: track.uri?.takeIf(library::readable) ?: run {
                if (!network.online.value) throw java.io.IOException("offline")
                val resolved = resolver.resolveAudio(track.videoId)
                val economy = settings.preferences.first().musicQuality(network.wifi.value) == MusicQuality.Economy
                (if (economy) resolved.economyAudioUrl else null) ?: resolved.audioUrl ?: throw IllegalStateException("no audio")
            }
        }
        return item(track, uri)
    }

    /**
     * Stands in the stopped player while [track] is looked up, so the notification stays and
     * already shows the coming song. Never prepared; its id is not a song's, so the
     * transition listener leaves it alone.
     */
    private fun pendingItem(track: MusicTrack): MediaItem =
        item(track, "").buildUpon().setUri(Uri.EMPTY).setMediaId(PENDING_PREFIX + track.id).build()

    private fun item(track: MusicTrack, uri: String): MediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album ?: queue.title)
            .setArtworkUri(track.artwork?.let(Uri::parse))
            .setIsPlayable(true)
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .build()
        return MediaItem.Builder().setUri(uri).setMediaId(track.id).setMediaMetadata(metadata).build()
    }

    /** True when the song cannot play right now (offline and not on the phone). */
    suspend fun unplayableOffline(track: MusicTrack): Boolean =
        track.isYouTube && !network.online.value && downloads.localAudio(track.videoId) == null && !library.readable(track.uri)

    /** Keep the matching prefix, including the already buffered first successor. */
    private fun syncNext() {
        nextJob?.cancel()
        if (!loaded || player.currentMediaItem?.mediaId != queue.track?.id) return
        val first = player.currentMediaItemIndex + 1
        val expected = queue.upcomingPair()
        var index = first
        while (index < player.mediaItemCount && player.getMediaItemAt(index).mediaId == expected.getOrNull(index - first)?.id) index++
        if (index < player.mediaItemCount) player.removeMediaItems(index, player.mediaItemCount)
    }

    private fun startTicking() {
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            var ticks = 0
            while (isActive && (player.isPlaying || player.playbackState == Player.STATE_BUFFERING)) {
                val duration = player.duration
                val position = player.currentPosition
                val buffered = player.bufferedPosition - position
                val ready = player.isPlaying && (buffered >= 8_000L || (duration > 0 && player.bufferedPosition >= duration - 250))
                if (ready) prefetchNext() else nextJob?.cancel()
                if (_state.value.sleep == MusicSleep.EndOfSong && duration > 0) {
                    player.volume = ((duration - position).toFloat() / FADE_MS).coerceIn(0f, 1f)
                }
                if (++ticks % 10 == 0) saveSoon(immediate = true)
                delay(1_000)
            }
        }
    }

    private fun prefetchNext() {
        if (nextJob?.isActive == true || !loaded || player.mediaItemCount >= 3) return
        val expected = queue.upcomingPair()
        val offset = player.mediaItemCount - player.currentMediaItemIndex - 1
        if (offset !in expected.indices) return
        val currentId = queue.track?.id ?: return
        nextJob = scope.launch {
            for (index in offset until expected.size) {
                val track = expected[index]
                try {
                    val item = mediaItem(track)
                    val uri = item.localConfiguration?.uri
                    if (uri?.scheme == "https") video.preloadAudio(uri.toString())
                    if (player.currentMediaItem?.mediaId != currentId || queue.upcomingPair().getOrNull(index)?.id != track.id) return@launch
                    player.addMediaItem(item)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A speculative read can fail on a weak connection. Keep the song in the queue.
                    delay(15_000)
                    return@launch
                }
            }
        }
    }

    private fun onEnded() {
        if (_state.value.sleep == MusicSleep.EndOfSong) { finishSleep(); return }
        val next = queue.advance(explicit = false)
        if (next?.current == null) {
            // End of everything: stay on the last song, ready to play again.
            setQueue(queue.copy(positionMs = 0))
            player.seekTo(0)
            player.pause()
            return
        }
        setQueue(next)
        loadCurrent(0, play = true)
    }

    /** «Бесконечно»: radio from the last song of the collection before the listener's songs run out. */
    private fun fillRadio() {
        val q = queue
        if (!q.needsRadio || radioJob?.isActive == true || !network.online.value) return
        val seed = (q.collection.lastOrNull() ?: q.radio.lastOrNull() ?: q.track)?.takeIf { it.isYouTube }
            ?: q.history.lastOrNull { it.track.isYouTube }?.track ?: return
        radioJob = scope.launch {
            _state.update { it.copy(radioLoading = true) }
            try {
                val tracks = discovery.radio(seed).take(25)
                if (tracks.isNotEmpty()) setQueue(queue.withRadio(tracks))
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
            } finally { _state.update { it.copy(radioLoading = false) } }
        }
    }

    private fun saveSoon(immediate: Boolean = false) {
        saveJob?.cancel()
        saveJob = scope.launch {
            if (!immediate) delay(800)
            val position = if (loaded) player.currentPosition else queue.positionMs
            val snapshot = queue.copy(positionMs = position)
            _state.update { it.copy(queue = it.queue.copy(positionMs = position)) }
            try { library.writeState(STATE_KEY, snapshot) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    /** The music service runs (and shows its notification) while a controller is connected. */
    private fun ensureSession() {
        if (controller != null) return
        controller = MediaController.Builder(context, SessionToken(context, ComponentName(context, MusicService::class.java))).buildAsync()
    }

    private fun releaseSession() {
        controller?.let(MediaController::releaseFuture)
        controller = null
    }

    private companion object {
        const val STATE_KEY = "queue_v2"
        const val PENDING_PREFIX = "pending:"
        const val FADE_MS = 30_000L
        const val MAX_SKIPS = 6
        /** Longer than this, a song is a mix: chapters and ±10 s. */
        const val LONG_TRACK_MS = 20 * 60_000L
        val HEADPHONES = setOf(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES, android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, android.media.AudioDeviceInfo.TYPE_USB_HEADSET, 26 /* TYPE_BLE_HEADSET */)
        /** The connection failed (after the quiet retry): stop rather than skip every song. */
        val CONNECTION_ERRORS = setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        )
        val RETRYABLE = setOf(
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        )
    }
}
