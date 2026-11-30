package com.themoon.y1.managers

import com.themoon.y1.Prefs
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.google.android.exoplayer2.C
import com.google.android.exoplayer2.DefaultLoadControl
import com.google.android.exoplayer2.DefaultRenderersFactory
import com.google.android.exoplayer2.ExoPlaybackException
import com.google.android.exoplayer2.MediaItem
import com.google.android.exoplayer2.PlaybackParameters
import com.google.android.exoplayer2.Player
import com.google.android.exoplayer2.SimpleExoPlayer
import com.google.android.exoplayer2.audio.AudioCapabilities
import com.google.android.exoplayer2.audio.AudioProcessor
import com.google.android.exoplayer2.audio.AudioRendererEventListener
import com.google.android.exoplayer2.audio.AudioSink
import com.google.android.exoplayer2.audio.DefaultAudioSink
import com.google.android.exoplayer2.audio.SonicAudioProcessor
import com.google.android.exoplayer2.ext.okhttp.OkHttpDataSource
import com.google.android.exoplayer2.extractor.DefaultExtractorsFactory
import com.google.android.exoplayer2.extractor.Extractor
import com.google.android.exoplayer2.extractor.ExtractorsFactory
import com.google.android.exoplayer2.extractor.flac.FlacExtractor
import com.google.android.exoplayer2.mediacodec.MediaCodecInfo
import com.google.android.exoplayer2.mediacodec.MediaCodecSelector
import com.google.android.exoplayer2.mediacodec.MediaCodecUtil
import com.google.android.exoplayer2.source.DefaultMediaSourceFactory
import com.google.android.exoplayer2.source.ProgressiveMediaSource
import com.google.android.exoplayer2.upstream.DefaultAllocator
import com.google.android.exoplayer2.upstream.DefaultDataSourceFactory
import com.google.android.exoplayer2.util.Util
import com.themoon.y1.MainActivity
import com.themoon.y1.controllers.coverflow.AudiobookSeriesIndex
import com.themoon.y1.R
import com.themoon.y1.StoragePaths
import com.themoon.y1.core.TimeFormat
import com.themoon.y1.io.SafeFiles
import com.themoon.y1.podcasts.PodcastCover
import com.themoon.y1.podcasts.PodcastHttp
import com.themoon.y1.podcasts.PodcastStreamError
import com.themoon.y1.views.Notice
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Audio playback coordinator managing ExoPlayer (all music, podcasts and audiobooks),
 * and audio metadata extraction across formats (Opus, OGG Vorbis, FLAC, ALAC/M4A).
 */
class AudioPlayerManager private constructor() {
    var exoPlayer: SimpleExoPlayer? = null
    /** Episode title and channel of the last podcast stream, for Now Playing after a retry. */
    private var streamInfo: Pair<String, String>? = null
    val customEqProcessor: Y1EqAudioProcessor = Y1EqAudioProcessor()
    val crossfeedProcessor: Y1CrossfeedAudioProcessor = Y1CrossfeedAudioProcessor()
    /** Settings → Playback → Mono Audio ([AudioEffectManager.syncAudioEffects] sets it). */
    val monoProcessor: MonoAudioProcessor = MonoAudioProcessor()
    private var isGaplessQueueActive: Boolean = false
    // The last playback state of the player listener: see onPlayerStateChanged
    private var lastPlaybackState: Int = Player.STATE_IDLE

    private var currentSpeed: Float = 1.0f
    /** The speed of everything but audiobooks (Settings → Playback Speed). */
    private var generalSpeed: Float = 1.0f
    private var currentMasterVolume: Float = 1.0f

    private var pendingScrobbleArtist: String? = null
    private var pendingScrobbleTitle: String? = null
    private var pendingScrobbleAlbum: String? = null
    private var pendingScrobblePath: String? = null

    // The cover of a new track: read and decoded on its own thread, shown only for the track that is still loaded
    private val artRequests = TrackArtRequests()
    private val artExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "y1-track-art") }

    // The covers of the current track and of the 2 tracks after and before it in the queue: a skip shows the
    // cover with the title. Read one at a time on a low-priority thread, from 1 s after the last track change.
    private val neighbourCovers = NeighbourCovers<TrackArt>(NeighbourCovers.SIZE)
    private val coverPrefetch = Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST)
            r.run()
        }, "y1-cover-prefetch")
    }
    private val coverPrefetchHandler = Handler(Looper.getMainLooper())

    /**
     * The delayed skip after a track that cannot play. A new track (Next, Previous, a jump, a list row) cancels it: the
     * skip belongs to the track that failed, not to the one the user chose.
     */
    private val errorSkipHandler = Handler(Looper.getMainLooper())
    @Volatile private var coverPrefetchRun = 0

    @Volatile var isPlayingActive: Boolean = false
        set(value) {
            if (field != value) com.themoon.y1.battery.BatteryHistory.setPlaying(com.themoon.y1.battery.BatteryHistory.MUSIC, value)
            field = value
        }
    @Volatile var currentlyPlayingFilePath: String? = null

    internal var isRestoringPlaybackState: Boolean = false
    private val positionSaveHandler = Handler(Looper.getMainLooper())
    private val positionSaveRunnable = object : Runnable {
        override fun run() {
            if (isPlaying()) {
                savePlaybackPositionOnly(false)
                positionSaveHandler.postDelayed(this, positionSaveIntervalMs())
            }
        }
    }

    /** An audiobook saves its place less often (fewer wake-ups and writes); a pause or a stop saves at once. */
    private fun positionSaveIntervalMs(): Long =
        if (StoragePaths.isUnderAudiobooks(currentlyPlayingFilePath)) 15_000L else 5_000L

    private fun startPeriodicPositionSaver() {
        positionSaveHandler.removeCallbacks(positionSaveRunnable)
        positionSaveHandler.postDelayed(positionSaveRunnable, positionSaveIntervalMs())
        MainActivity.instance?.let { PlayHistoryManager.getInstance(it).onPlaybackStarted() }
    }

    private fun stopPeriodicPositionSaver() {
        positionSaveHandler.removeCallbacks(positionSaveRunnable)
    }

    fun setMasterVolume(volume: Float) {
        currentMasterVolume = volume.coerceIn(0.0f, 1.0f)
        applyMasterVolume()
    }

    fun getMasterVolume(): Float = currentMasterVolume

    fun applyMasterVolume() {
        // Play On: a speaker plays the track, the Y2 plays it with no sound (not a podcast stream: the Y2 plays it)
        val volume = if (com.themoon.y1.cast.CastManager.playsCurrentTrack()) 0f else currentMasterVolume
        try {
            exoPlayer?.volume = volume
        } catch (ignored: Throwable) {}
    }

    fun initPlayer(context: Context) {
        if (exoPlayer != null) return

        // Set before the first track: the sink mixes the first buffers before STATE_READY applies the effects
        monoProcessor.isEnabled = MainActivity.instance?.prefs?.let { Prefs.MONO_AUDIO.get(it) } ?: false

        lastPlaybackState = Player.STATE_IDLE
        // Mono Audio after the effects that can make the two channels different, so that the output is mono
        exoPlayer = newAudioPlayer(context, listOf(customEqProcessor, crossfeedProcessor, monoProcessor)).apply {
            // Partial wake lock while it plays: music continues when Android turns the screen off.
            setWakeMode(C.WAKE_MODE_LOCAL)
            val initialRepeatMode = MainActivity.instance?.prefs?.let { Prefs.REPEAT_MODE.get(it) } ?: 0
            repeatMode = exoRepeatMode(initialRepeatMode, exoHoldsWholeQueue())
            addListener(object : Player.EventListener {
                override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
                    // This call also comes for a change of playWhenReady: the end of a track is handled once,
                    // also when handleTrackCompletion pauses the player in STATE_ENDED
                    val ended = playbackState == Player.STATE_ENDED && lastPlaybackState != Player.STATE_ENDED
                    lastPlaybackState = playbackState
                    isPlayingActive = playWhenReady && (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING)
                    if (isPlayingActive) {
                        AudioSources.app.musicStarts()
                        com.themoon.y1.cast.CastManager.onLocalPlay()
                    }
                    if (playbackState == Player.STATE_READY) {
                        // The track loaded: the count of tracks that do not play starts again
                        MainActivity.instance?.consecutiveErrorCount = 0
                        if (playWhenReady) {
                            startPeriodicPositionSaver()
                        } else {
                            stopPeriodicPositionSaver()
                        }
                        MainActivity.instance?.let { main ->
                            main.runOnUiThread {
                                try {
                                    AudioEffectManager.getInstance().applyAudioEffects()
                                    AudioEffectManager.getInstance().applyEqProfile()
                                    main.setupVisualizer()

                                    val duration = getDuration()
                                    main.tvPlayerTimeTotal.text = main.playerController.rightTimeText(getCurrentPosition().toInt(), duration.toInt())
                                    if (playWhenReady) {
                                        LastFmScrobbler.getInstance(main).onTrackStart(
                                            pendingScrobbleArtist,
                                            pendingScrobbleTitle,
                                            pendingScrobbleAlbum,
                                            duration.toLong(),
                                            pendingScrobblePath
                                        )
                                    }
                                    if (main.currentPlaylist.isNotEmpty()) {
                                        main.updateAudioQualityInfo(main.currentPlaylist[main.currentIndex])
                                    }
                                } catch (ignored: Exception) {}
                            }
                        }
                    } else if (ended) {
                        isPlayingActive = false
                        stopPeriodicPositionSaver()
                        handleTrackCompletion()
                    }

                    MainActivity.instance?.let { main ->
                        main.runOnUiThread {
                            main.updatePlayerUI()
                        }
                    }
                }

                override fun onPlayerError(error: ExoPlaybackException) {
                    isPlayingActive = false
                    val currentPath = MainActivity.instance?.let { it.currentPlaylist.getOrNull(it.currentIndex)?.absolutePath }
                    android.util.Log.e("AudioPlayerManager", "ExoPlayer playback error on $currentPath: ${error.message}", error)
                    if (currentPath?.startsWith("/PODCAST_STREAM") == true) {
                        handleStreamError(PodcastStreamError.reason(error))
                    } else {
                        handleTrackError("Cannot play this file.")
                    }
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (!isGaplessQueueActive || MainActivity.instance == null) return
                    if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) return

                    val main = MainActivity.instance ?: return
                    val newIndex = exoPlayer?.currentWindowIndex ?: return
                    if (newIndex < 0 || newIndex >= main.currentPlaylist.size) return

                    main.currentIndex = newIndex
                    main.runOnUiThread {
                        prepareMusicTrack(newIndex)
                        main.updatePlayerUI()
                    }
                }
            })
        }
        applyMasterVolume()
    }

    /**
     * The speed of Settings → Playback Speed. While an audiobook plays it is the audiobook speed (kept for
     * audiobooks only); otherwise it is the speed of music and podcasts, which audiobooks never change.
     */
    fun setPlaybackSpeed(speed: Float) {
        if (StoragePaths.isUnderAudiobooks(currentlyPlayingFilePath)) {
            setAudiobookSpeed(speed)
            return
        }
        generalSpeed = speed
        currentSpeed = speed
        exoPlayer?.setPlaybackParameters(PlaybackParameters(speed, 1.0f))
    }

    /** The speed of the audiobooks: saved, so it stays after a restart, and never used by music. */
    fun audiobookSpeed(): Float = MainActivity.instance?.prefs?.getFloat(AUDIOBOOK_SPEED_KEY, 1.0f) ?: 1.0f

    /** Sets the audiobook speed now (when an audiobook plays) and for every audiobook after it. */
    fun setAudiobookSpeed(speed: Float) {
        MainActivity.instance?.prefs?.edit()?.putFloat(AUDIOBOOK_SPEED_KEY, speed)?.apply()
        if (StoragePaths.isUnderAudiobooks(currentlyPlayingFilePath)) {
            currentSpeed = speed
            exoPlayer?.setPlaybackParameters(PlaybackParameters(speed, 1.0f))
        }
    }

    /** The speed that [path] plays at: the audiobook speed for an audiobook, else the speed of Settings. */
    private fun speedFor(path: String?): Float =
        if (StoragePaths.isUnderAudiobooks(path)) audiobookSpeed() else generalSpeed

    fun setShuffleMode(isShuffle: Boolean) {
        exoPlayer?.shuffleModeEnabled = isShuffle && !StoragePaths.isUnderAudiobooks(currentlyPlayingFilePath)
    }

    fun setRepeatMode(mode: Int) {
        exoPlayer?.repeatMode = exoRepeatMode(mode, exoHoldsWholeQueue())
    }

    /** ExoPlayer holds the whole play queue: the gapless queue, or the one track of a podcast stream. */
    private fun exoHoldsWholeQueue(): Boolean =
        isGaplessQueueActive ||
            MainActivity.instance?.currentPlaylist?.singleOrNull()?.absolutePath?.startsWith("/PODCAST_STREAM") == true

    fun getCurrentSpeed(): Float = currentSpeed

    /** A bookmark this close to the end of a chapter counts as heard to the end. */
    private val FINISHED_MARGIN_MS = 3000L

    private fun handleTrackCompletion() {
        val main = MainActivity.instance ?: return
        main.runOnUiThread {
            try {
                val repeatMode = Prefs.REPEAT_MODE.get(main.prefs)
                if (repeatMode == 1) {
                    exoPlayer?.seekTo(0)
                    exoPlayer?.playWhenReady = true
                    LastFmScrobbler.getInstance(main).rearmCurrentTrack()
                } else if (repeatMode == 2) {
                    // A track that ended has its bookmark at its end: the next pass must start each track at 0.
                    nextTrack(fromStart = true)
                } else {
                    if (main.currentIndex < main.currentPlaylist.size - 1) {
                        nextTrack()
                    } else {
                        stopAtQueueEnd(main)
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("AudioPlayerManager", "Error in handleTrackCompletion: ${e.message}", e)
            }
        }
    }

    /** The end of the queue (Repeat Off): pause at the start of the first track. */
    private fun stopAtQueueEnd(main: MainActivity) {
        isPlayingActive = false
        stopPeriodicPositionSaver()
        main.isPausedByHand = true
        main.currentIndex = 0

        exoPlayer?.playWhenReady = false
        if (isGaplessQueueActive) {
            exoPlayer?.seekTo(0, 0L)
        }

        prepareMusicTrack(0, initialSeekMs = 0L)
        main.updatePlayerUI()
        savePlaybackState(sync = true)
    }

    /**
     * The player cannot play the current track: skip to the next track ([afterTrackError]). The last track of the
     * queue stops at the queue end as a track end does, except with Repeat All. After one error for each track of the
     * queue with no track that played, stop, so that a queue of files that do not play does not skip round and round.
     */
    private fun handleTrackError(errorMsg: String) {
        val main = MainActivity.instance ?: return
        main.runOnUiThread {
            main.consecutiveErrorCount++
            val repeatMode = Prefs.REPEAT_MODE.get(main.prefs)
            when (afterTrackError(main.consecutiveErrorCount, main.currentPlaylist.size, main.currentIndex, repeatMode)) {
                TrackErrorAction.STOP_ALL_FAILED -> stopAfterErrors(main)
                TrackErrorAction.STOP_AT_END -> {
                    Notice.error(main, errorMsg)
                    main.consecutiveErrorCount = 0
                    stopAtQueueEnd(main)
                }
                TrackErrorAction.NEXT -> {
                    Notice.error(main, "$errorMsg Skipping...")
                    nextTrack()
                }
            }
        }
    }

    /** No track of the queue plays: pause and say so. Play tries the current track again. */
    private fun stopAfterErrors(main: MainActivity) {
        exoPlayer?.playWhenReady = false
        isPlayingActive = false
        stopPeriodicPositionSaver()
        main.isPausedByHand = true
        main.consecutiveErrorCount = 0
        Notice.error(main, "All tracks failed. Playback stopped.")
        main.updatePlayerUI()
    }

    /**
     * A podcast stream that does not play: show why and stop. The stream is the whole queue, and its "/PODCAST_STREAM"
     * name is not a file, so the next track would only show "Corrupted File". Play tries the stream again.
     */
    private fun handleStreamError(reason: String) {
        val main = MainActivity.instance ?: return
        main.runOnUiThread {
            exoPlayer?.playWhenReady = false
            stopPeriodicPositionSaver()
            main.isPausedByHand = true
            main.tvPlayerTitle.text = "Load Failed"
            main.tvPlayerArtist.text = reason
            main.tvPlayerAlbum.text = ""
            Notice.error(main, reason)
            main.updatePlayerUI()
        }
    }

    /** The episode and the channel of the stream, in place of the error text of [handleStreamError]. */
    private fun restoreStreamInfo() {
        val main = MainActivity.instance ?: return
        if (main.currentPlaylist.singleOrNull()?.absolutePath?.startsWith("/PODCAST_STREAM") != true) return
        val (title, channel) = streamInfo ?: return
        main.runOnUiThread {
            main.tvPlayerTitle.text = title
            main.tvPlayerArtist.text = channel
        }
    }

    fun playTrackList(list: List<File>, index: Int, initialSeekMs: Long = -1L) {
        saveAudiobookBookmarkIfNeeded()

        val main = MainActivity.instance ?: return
        initPlayer(main)

        val newList = ArrayList(list)
        if (newList.isEmpty()) return

        var targetIndex = index
        if (targetIndex < 0 || targetIndex >= newList.size) targetIndex = 0
        val targetSong = newList[targetIndex]

        main.originalPlaylist.clear()
        main.originalPlaylist.addAll(newList)
        main.currentPlaylist.clear()
        main.currentPlaylist.addAll(newList)

        // Shuffle never changes the order of an audiobook
        val isShuffle = Prefs.SHUFFLE.get(main.prefs) && !StoragePaths.isUnderAudiobooks(targetSong.absolutePath)
        val repeatPref = Prefs.REPEAT_MODE.get(main.prefs)
        if (isShuffle) {
            shuffleWithFirst(main.currentPlaylist, targetSong)
            main.currentIndex = 0
        } else {
            main.currentIndex = targetIndex
        }

        isGaplessQueueActive = !isShuffle && shouldUseGaplessQueue(main.currentPlaylist)
        exoPlayer?.shuffleModeEnabled = isShuffle
        setRepeatMode(repeatPref)
        main.isPausedByHand = false

        if (isGaplessQueueActive) {
            loadGaplessQueue(main, if (initialSeekMs > 0) initialSeekMs else 0L, repeatPref, play = true)
        }

        val seekParam = if (initialSeekMs >= 0) initialSeekMs else 0L
        prepareMusicTrack(main.currentIndex, initialSeekMs = seekParam)
        main.updatePlayerUI()
    }

    /**
     * Loads the whole play queue into ExoPlayer for gapless play, at [startMs] of the current track, with the Repeat
     * setting [repeatPref]. [play]: start to play; otherwise the queue stays paused.
     */
    private fun loadGaplessQueue(main: MainActivity, startMs: Long, repeatPref: Int, play: Boolean) {
        val exo = exoPlayer ?: return
        exo.stop()
        exo.setMediaItems(main.currentPlaylist.map { MediaItem.fromUri(Uri.fromFile(it)) }, main.currentIndex, startMs)
        exo.shuffleModeEnabled = false
        exo.repeatMode = exoRepeatMode(repeatPref, gapless = true)
        currentSpeed = speedFor(main.currentPlaylist.getOrNull(main.currentIndex)?.absolutePath)
        exo.setPlaybackParameters(PlaybackParameters(currentSpeed, 1.0f))
        exo.playWhenReady = play
        exo.prepare()
    }

    /**
     * Adds [files] to the end of the playing queue; with nothing playing (or only a podcast stream, which is a queue
     * of its own), starts them. Returns true when it started them.
     */
    fun enqueue(files: List<File>): Boolean {
        val main = MainActivity.instance ?: return false
        if (files.isEmpty()) return false
        if (queueIsEmpty(main.currentPlaylist, main.currentIndex)) {
            playTrackList(files, 0)
            return true
        }
        main.originalPlaylist.addAll(files)
        main.currentPlaylist.addAll(files)
        if (isGaplessQueueActive && shouldUseGaplessQueue(main.currentPlaylist)) {
            exoPlayer?.addMediaItems(files.map { MediaItem.fromUri(Uri.fromFile(it)) })
        } else {
            // The longer queue is not for gapless play (an audiobook, too many tracks): from now on ExoPlayer
            // holds the playing track only, and Repeat All is ours
            if (isGaplessQueueActive) leaveGaplessQueue(main.currentIndex)
            setRepeatMode(Prefs.REPEAT_MODE.get(main.prefs))
        }
        main.updatePlayerUI() // the "3 of 10" of Now Playing
        return false
    }

    /** ExoPlayer keeps only the playing track [index]: the position and the pause state do not change. */
    private fun leaveGaplessQueue(index: Int) {
        val exo = exoPlayer ?: return
        isGaplessQueueActive = false
        if (index < exo.mediaItemCount - 1) exo.removeMediaItems(index + 1, exo.mediaItemCount)
        if (index > 0) exo.removeMediaItems(0, index)
    }

    internal fun shouldUseGaplessQueue(list: List<File>): Boolean {
        val main = MainActivity.instance
        if (main?.isAudiobookLibraryMode == true) return false
        if (list.size > 15) return false
        for (f in list) {
            val p = f.absolutePath
            if (p.contains("/Audiobooks", ignoreCase = true) || p.contains("/Podcasts", ignoreCase = true) || p.startsWith("/PODCAST_STREAM")) {
                return false
            }
        }
        return true
    }

    fun playPodcastStream(url: String, title: String, channelName: String, offsetMs: Int) {
        val main = MainActivity.instance ?: return

        try {
            if (exoPlayer == null) {
                initPlayer(main.applicationContext)
            } else {
                exoPlayer?.stop()
                exoPlayer?.clearMediaItems()
            }

            isGaplessQueueActive = false
            streamInfo = title to channelName

            val safeChannel = channelName.replace("[\\\\/:*?\"<>|]".toRegex(), "_")
            val safeTitle = title.replace("[\\\\/:*?\"<>|]".toRegex(), "_") + ".mp3"
            val stream = File("/PODCAST_STREAM/$safeChannel", safeTitle)
            main.currentPlaylist.clear()
            main.currentPlaylist.add(stream)
            main.currentIndex = 0
            // The play history and Last.fm skip this path. An older track would count the stream as its play,
            // and Last.fm would get it as now playing when the stream is ready
            currentlyPlayingFilePath = stream.absolutePath
            pendingScrobbleArtist = channelName
            pendingScrobbleTitle = title
            pendingScrobbleAlbum = null
            pendingScrobblePath = stream.absolutePath

            val mediaItem = MediaItem.fromUri(Uri.parse(url))
            // Android 4.4 HTTPS has no TLS 1.2, which most podcast hosts need: load the stream with the
            // Conscrypt client of the podcast downloads
            val httpFactory = OkHttpDataSource.Factory(PodcastHttp.client)
                .setUserAgent(Util.getUserAgent(main, "Y1_Launcher"))
            val dataSourceFactory = DefaultDataSourceFactory(main, httpFactory)
            val extractorsFactory = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
            val mediaSource = ProgressiveMediaSource.Factory(dataSourceFactory, extractorsFactory).createMediaSource(mediaItem)

            exoPlayer?.setMediaSource(mediaSource)
            exoPlayer?.prepare()
            // The stream is the whole queue: Repeat All repeats the stream.
            exoPlayer?.repeatMode = exoRepeatMode(Prefs.REPEAT_MODE.get(main.prefs), gapless = true)
            applyMasterVolume()

            if (offsetMs > 0) {
                exoPlayer?.seekTo(offsetMs.toLong())
            }
            currentSpeed = speedFor(main.currentPlaylist.getOrNull(main.currentIndex)?.absolutePath)
            exoPlayer?.setPlaybackParameters(PlaybackParameters(currentSpeed, 1.0f))

            main.runOnUiThread {
                main.isPausedByHand = false
                main.tvPlayerTitle.text = title
                main.tvPlayerArtist.text = channelName
                main.tvPlayerAlbum.text = ""
                main.ivAlbumArt.setImageResource(R.drawable.default_album)
                // The home widgets drop the older track's cover until the show cover comes
                main.lastAlbumArtBytes = null
                // The art comes as for any track (readTrackArt: the show cover, as for a downloaded episode), so a
                // newer track drops it and Spectrum waits for it
                loadTrackArt(main, artRequests.start(stream.absolutePath), stream) { art, later ->
                    val cover = art.podcastCover ?: return@loadTrackArt
                    main.ivAlbumArt.setImageBitmap(cover)
                    main.lastAlbumArtBytes = art.podcastBytes
                    offerWidgetArt(main, art)
                    main.refreshNowPlayingPreview()
                    if (later) main.updatePlayerUI()
                }
                main.updatePlayerUI()
            }

            exoPlayer?.playWhenReady = true
        } catch (ignored: Exception) {}
    }

    fun playTrackListWithOffset(list: List<File>, index: Int, offsetMs: Int) {
        val initialSeek = if (offsetMs > 0) offsetMs.toLong() else -1L
        playTrackList(list, index, initialSeekMs = initialSeek)
        if (offsetMs > 0) {
            val totalSec = offsetMs / 1000
            val min = totalSec / 60
            val sec = totalSec % 60
            MainActivity.instance?.let { main ->
                main.runOnUiThread {
                    Notice.show(main, "Resuming playback from ${min}m ${sec}s")
                }
            }
        }
    }

    fun setupFolderPlaylist(clickedFile: File, parentFolder: File) {
        val main = MainActivity.instance ?: return

        val folderAudio = ArrayList<File>()
        val files = parentFolder.listFiles()
        if (files != null) {
            for (f in files) {
                if (f.isFile && isAudioFile(f.name)) folderAudio.add(f)
            }
            folderAudio.sortWith { f1, f2 -> f1.name.compareTo(f2.name, ignoreCase = true) }
        }
        var idx = folderAudio.indexOf(clickedFile)
        if (idx == -1) idx = 0
        playTrackList(folderAudio, idx)
    }

    private fun isAudioFile(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".mp3") || lower.endsWith(".flac") || lower.endsWith(".wav") ||
                lower.endsWith(".ogg") || lower.endsWith(".m4a") || lower.endsWith(".aac") ||
                lower.endsWith(".ape") || lower.endsWith(".wma") || lower.endsWith(".opus") ||
                lower.endsWith(".m4b")
    }

    fun playOrPauseMusic() {
        val player = exoPlayer ?: return
        if (player.playWhenReady) {
            if (AudioOutputLossManager.ignoresPause()) return
            isPlayingActive = false
            saveAudiobookBookmarkIfNeeded()
            player.playWhenReady = false
            stopPeriodicPositionSaver()
            MainActivity.instance?.isPausedByHand = true
            savePlaybackState(sync = true)
        } else {
            isPlayingActive = true
            // After an error (for example a stream with no connection) the player is idle: load it again
            if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
                restoreStreamInfo()
                player.prepare()
            }
            player.playWhenReady = true
            startPeriodicPositionSaver()
            MainActivity.instance?.isPausedByHand = false
            savePlaybackPositionOnly(sync = false)
        }
        MainActivity.instance?.updatePlayerUI()
    }

    /**
     * Stop: pause and go back to the start of the current track. The queue is kept.
     * Audiobooks and podcasts keep their position (bookmark), so for them Stop only pauses.
     */
    fun stopMusic() {
        val main = MainActivity.instance
        val keepPosition = main != null && main.currentIndex in main.currentPlaylist.indices &&
            tracksBookmark(main.currentPlaylist[main.currentIndex].absolutePath, main)
        val player = exoPlayer ?: return
        try {
            if (player.playWhenReady) {
                saveAudiobookBookmarkIfNeeded()
                player.playWhenReady = false
            }
            if (!keepPosition) player.seekTo(0)
        } catch (e: Exception) {
            android.util.Log.e("AudioPlayerManager", "Failed to stop: ${e.message}")
        }
        isPlayingActive = false
        stopPeriodicPositionSaver()
        main?.isPausedByHand = true
        savePlaybackState(sync = true)
        main?.updatePlayerUI()
    }

    /** [fromStart]: start the next track at 0, not at its audiobook or podcast bookmark. */
    fun nextTrack(fromStart: Boolean = false) {
        saveAudiobookBookmarkIfNeeded()
        val main = MainActivity.instance ?: return
        if (main.currentPlaylist.isEmpty()) return

        if (isGaplessQueueActive && exoPlayer != null) {
            val exo = exoPlayer ?: return
            if (exo.hasNext()) {
                exo.next()
            } else {
                exo.seekTo(0, 0)
            }
            // After an error the player is idle: load the new track
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            return
        }

        main.currentIndex = (main.currentIndex + 1) % main.currentPlaylist.size
        prepareMusicTrack(main.currentIndex, fromStart = fromStart)
        main.updatePlayerUI()
    }

    /** Plays queue entry [index] (the Queue list of the Now Playing menu), also when the player was paused. */
    fun jumpTo(index: Int) {
        saveAudiobookBookmarkIfNeeded()
        val main = MainActivity.instance ?: return
        if (!canJumpTo(index, main.currentPlaylist.size)) return
        // The gapless path below does not prepare a track: cancel a pending error skip here too
        errorSkipHandler.removeCallbacksAndMessages(null)
        main.isPausedByHand = false
        isPlayingActive = true
        val exo = exoPlayer
        if (isGaplessQueueActive && exo != null) {
            exo.seekTo(index, 0)
            // After an error the player is idle: load the queue again
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            exo.playWhenReady = true
            startPeriodicPositionSaver()
            return
        }
        main.currentIndex = index
        prepareMusicTrack(index)
        main.updatePlayerUI()
    }

    fun prevTrack() {
        saveAudiobookBookmarkIfNeeded()
        val main = MainActivity.instance ?: return
        if (main.currentPlaylist.isEmpty()) return

        if (isGaplessQueueActive && exoPlayer != null) {
            val exo = exoPlayer ?: return
            if (exo.hasPrevious()) {
                exo.previous()
            } else {
                exo.seekTo(main.currentPlaylist.size - 1, 0)
            }
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            return
        }

        main.currentIndex--
        if (main.currentIndex < 0) main.currentIndex = main.currentPlaylist.size - 1
        // Going back a chapter on purpose: it starts at its beginning
        prepareMusicTrack(main.currentIndex, fromStart = true)
        main.updatePlayerUI()
    }

    /** Seeks the current track to [positionMs] (a chapter of an .m4b) and saves the place. */
    fun seekToMs(positionMs: Long) {
        exoPlayer?.seekTo(positionMs.coerceAtLeast(0L))
        savePlaybackPositionOnly(sync = true)
    }

    fun seekRelative(offsetMs: Int, savePosition: Boolean = true) {
        val currentPos = getCurrentPosition().toLong()
        val duration = getDuration().toLong()
        var targetPos = currentPos + offsetMs
        if (targetPos < 0) targetPos = 0
        if (targetPos > duration && duration > 0) targetPos = duration

        exoPlayer?.seekTo(targetPos)
        if (savePosition) savePlaybackPositionOnly(sync = true)
    }

    fun prepareMusicTrack(index: Int, initialSeekMs: Long = 0L, initialDurationMs: Long = 0L, fromStart: Boolean = false) {
        // A skip that an earlier failed track scheduled must not skip this track; a failure of this track posts its own
        errorSkipHandler.removeCallbacksAndMessages(null)
        val main = MainActivity.instance ?: return
        if (main.currentPlaylist.isEmpty()) return

        val track = main.currentPlaylist[index]
        currentlyPlayingFilePath = track.absolutePath
        currentSpeed = speedFor(track.absolutePath)
        main.lastAlbumArtBytes = null

        if (!track.exists() || track.length() < 1024) {
            val size = if (track.exists()) track.length() else -1L
            android.util.Log.e("AudioPlayerManager", "Track is missing or corrupt (<1024 bytes, size=$size): ${track.absolutePath}")
            main.tvPlayerTitle.text = "Corrupted File"
            main.tvPlayerArtist.text = "Skipping..."
            main.tvPlayerAlbum.text = ""
            main.ivAlbumArt.setImageResource(R.drawable.default_album)

            // The gapless queue has the file in ExoPlayer: its error (handleTrackError) counts the file and skips it
            if (isGaplessQueueActive) return

            main.consecutiveErrorCount++
            when (afterTrackError(main.consecutiveErrorCount, main.currentPlaylist.size, index, Prefs.REPEAT_MODE.get(main.prefs))) {
                TrackErrorAction.STOP_ALL_FAILED -> stopAfterErrors(main)
                TrackErrorAction.STOP_AT_END -> {
                    Notice.error(main, "Corrupted file detected.")
                    main.consecutiveErrorCount = 0
                    stopAtQueueEnd(main)
                }
                TrackErrorAction.NEXT -> {
                    Notice.error(main, "Corrupted file detected. Skipping...")
                    errorSkipHandler.postDelayed({ nextTrack(fromStart) }, 1500)
                }
            }
            return
        }

        main.tvPlayerTitle.text = track.name
        main.tvPlayerArtist.text = "Loading..."
        main.tvPlayerAlbum.text = ""
        main.ivAlbumArt.setImageResource(R.drawable.default_album)
        val isAudiobookOrPodcast = main.isAudiobookLibraryMode ||
                StoragePaths.isUnderAudiobooks(track.absolutePath) ||
                track.absolutePath.contains("/Audiobooks", ignoreCase = true) ||
                track.absolutePath.contains("/Podcasts", ignoreCase = true) ||
                track.absolutePath.startsWith("/PODCAST_STREAM")

        // A track that plays again from 0: its bookmark from the last play is old, so a retry must not use it.
        if (fromStart && isAudiobookOrPodcast && initialSeekMs <= 0) {
            main.prefs.edit().putInt("book_pos_" + track.absolutePath, 0).apply()
        }
        val effectiveSeekMs = if (initialSeekMs > 0) {
            initialSeekMs
        } else if (isAudiobookOrPodcast && !fromStart) {
            // A chapter that was heard to its end has its bookmark at the end: it plays again from its start,
            // not from its last seconds (which ended it at once and moved on to the next chapter).
            val savedMs = main.prefs.getInt("book_pos_" + track.absolutePath, 0).toLong()
            val savedDurMs = main.prefs.getInt("book_dur_" + track.absolutePath, 0).toLong()
            if (savedDurMs > 0 && savedMs >= savedDurMs - FINISHED_MARGIN_MS) 0L else savedMs
        } else {
            0L
        }

        val effectiveDurMs = if (initialDurationMs > 0) {
            initialDurationMs
        } else if (isAudiobookOrPodcast) {
            main.prefs.getInt("book_dur_" + track.absolutePath, 0).toLong()
        } else {
            0L
        }

        if (effectiveSeekMs > 0) {
            main.tvPlayerTimeCurrent.text = TimeFormat.format(effectiveSeekMs)
            if (effectiveDurMs > 0) {
                main.tvPlayerTimeTotal.text = main.playerController.rightTimeText(effectiveSeekMs.toInt(), effectiveDurMs.toInt())
                main.playerProgress.progress = ((effectiveSeekMs * 1000) / effectiveDurMs).toInt()
            } else {
                main.tvPlayerTimeTotal.text = main.playerController.rightTimeText(0, 0)
                main.playerProgress.progress = 0
            }
        } else {
            main.playerProgress.progress = 0
            main.tvPlayerTimeCurrent.text = "0:00"
            main.tvPlayerTimeTotal.text = main.playerController.rightTimeText(0, 0)
        }

        var t: String? = null
        var a: String? = null
        var album: String? = null
        main.lastAlbumArtBytes = null

        var safeFileName = track.name
        val safeFileNameDot = safeFileName.lastIndexOf(".")
        if (safeFileNameDot > 0) {
            safeFileName = safeFileName.substring(0, safeFileNameDot)
        }
        val coverFile = File(StoragePaths.getCoversDir(), "$safeFileName.jpg")

        val isPodcast = track.absolutePath.contains("/Podcasts/")
        var podcastCoverFile: File? = null
        if (isPodcast) {
            val podcastFolder = track.parentFile
            podcastCoverFile = File(podcastFolder, "cover.jpg")
        }

        try {
            // Title, artist and album from the library, so that a track change does not wait for a file read.
            // Only a file that is not in the library (for example a podcast episode) is read here, without its cover.
            val song = LibrarySongs.byPath(track.absolutePath)
            if (song != null) {
                t = song.title
                a = song.artist.takeUnless { it == "Unknown Artist" || it == "Unknown Author" }
                album = song.album.takeUnless { it == "Unknown Album" || it == "Unknown Book" }
            } else {
                val tags = readTrackTags(track, includeArt = false)
                t = tags.title
                a = tags.artist
                album = tags.album
            }

            if (main.prefs.contains("meta_title_" + track.absolutePath)) {
                t = main.prefs.getString("meta_title_" + track.absolutePath, t)
                a = main.prefs.getString("meta_artist_" + track.absolutePath, a)
            }

            if (a.isNullOrBlank() || a.equals("Unknown Artist", ignoreCase = true) || a.equals("Unknown Author", ignoreCase = true)) {
                try {
                    val parentName = track.parentFile?.parentFile?.name
                    val folderName = track.parentFile?.name

                    if (parentName != null && parentName != "Music" && parentName != "Audiobooks" &&
                        !StoragePaths.isStorageVolumeName(parentName) && parentName != "Y1_Playlists" && parentName != "Playlists"
                    ) {
                        a = parentName
                    } else if (folderName != null && folderName != "Music" && folderName != "Audiobooks" &&
                        !StoragePaths.isStorageVolumeName(folderName) && folderName != "Y1_Playlists" && folderName != "Playlists"
                    ) {
                        a = folderName
                    }
                } catch (ignored: Exception) {}
            }

            if (!t.isNullOrBlank()) main.tvPlayerTitle.text = t
            else main.tvPlayerTitle.text = safeFileName

            if (!a.isNullOrBlank()) main.tvPlayerArtist.text = a
            else main.tvPlayerArtist.text = if (track.absolutePath.contains("/Audiobooks") || main.isAudiobookLibraryMode) main.t("Unknown Author") else main.t("Unknown Artist")

            main.tvPlayerAlbum.text = if (!album.isNullOrBlank()) album.trim() else ""

            pendingScrobbleArtist = a
            pendingScrobbleTitle = if (!t.isNullOrBlank()) t else safeFileName
            pendingScrobbleAlbum = album
            pendingScrobblePath = track.absolutePath
        } catch (ignored: Throwable) {}

        // The cover is read and decoded on the art thread, and shows here if the track is still the same
        loadTrackArt(main, artRequests.start(track.absolutePath), track) { art, later ->
            main.lastAlbumArtBytes = art.bytes
            offerWidgetArt(main, art)
            var artApplied = false
            if (main.lastAlbumArtBytes != null && (main.lastAlbumArtBytes?.size ?: 0) > 0) {
                try {
                    val bmpCenter = art.embedded
                    if (bmpCenter != null) {
                        main.ivAlbumArt.setImageBitmap(bmpCenter)
                        main.refreshNowPlayingPreview()
                        artApplied = true
                    }
                } catch (ignored: Throwable) {}
            }

            if (!artApplied) {
                if (isPodcast && podcastCoverFile != null && podcastCoverFile.exists()) {
                    try {
                        val bmp = art.podcastCover
                        if (bmp != null) {
                            main.ivAlbumArt.setImageBitmap(bmp)
                            // The home widgets get the show cover too (offerWidgetArt gave them its bitmap)
                            main.lastAlbumArtBytes = art.podcastBytes
                            main.refreshNowPlayingPreview()
                            artApplied = true
                        }
                    } catch (e: Exception) {
                        main.applyCachedCoverArt(podcastCoverFile.absolutePath)
                        artApplied = true
                    }
                } else if (coverFile.exists()) {
                    showCoverFile(main, art)
                    artApplied = true
                } else {
                    val folderCover = art.folderCover
                    if (folderCover != null && folderCover.exists()) {
                        showCoverFile(main, art)
                        artApplied = true
                    } else {
                        main.ivAlbumArt.setImageResource(R.drawable.default_album)
                        main.refreshNowPlayingPreview()
                    }
                }
            }
            // The art reflection, and the cover in the AVRCP track data
            // (A cover from the cache shows before the caller updates the player UI)
            if (artApplied && later) main.updatePlayerUI()
        }

        try {
            if (isGaplessQueueActive) {
                exoPlayer?.setPlaybackParameters(PlaybackParameters(currentSpeed, 1.0f))
            } else {
                if (exoPlayer == null) {
                    initPlayer(main.applicationContext)
                } else {
                    exoPlayer?.stop()
                }

                exoPlayer?.setMediaItem(MediaItem.fromUri(Uri.fromFile(track)))
                exoPlayer?.prepare()
                // Only this track is in ExoPlayer: Repeat All goes to the next track in handleTrackCompletion.
                exoPlayer?.repeatMode = exoRepeatMode(Prefs.REPEAT_MODE.get(main.prefs), gapless = false)

                val isShuffle = Prefs.SHUFFLE.get(main.prefs) && !StoragePaths.isUnderAudiobooks(track.absolutePath)
                exoPlayer?.shuffleModeEnabled = isShuffle

                if (effectiveSeekMs > 0) {
                    exoPlayer?.seekTo(effectiveSeekMs)
                }

                exoPlayer?.setPlaybackParameters(PlaybackParameters(currentSpeed, 1.0f))

                if (!main.isPausedByHand) {
                    exoPlayer?.playWhenReady = true
                    startPeriodicPositionSaver()
                } else {
                    exoPlayer?.playWhenReady = false
                    stopPeriodicPositionSaver()
                }
                applyMasterVolume()
            }

            main.tvPlayerTrackCount.text = "${index + 1} of ${main.currentPlaylist.size}"
            if (!isRestoringPlaybackState) {
                savePlaybackState(sync = false)
            }
        } catch (e: Throwable) {
            main.consecutiveErrorCount++
            val failReason = when (e) {
                is OutOfMemoryError -> "Album Art is too huge!"
                is java.io.FileNotFoundException -> "File not found"
                is java.io.IOException -> "Broken file"
                else -> "Unknown Error"
            }

            main.tvPlayerTitle.text = "Load Failed"
            main.tvPlayerArtist.text = failReason
            main.tvPlayerAlbum.text = ""
            Notice.error(main, failReason)

            when (afterTrackError(main.consecutiveErrorCount, main.currentPlaylist.size, index, Prefs.REPEAT_MODE.get(main.prefs))) {
                TrackErrorAction.STOP_ALL_FAILED -> stopAfterErrors(main)
                TrackErrorAction.STOP_AT_END -> {
                    main.consecutiveErrorCount = 0
                    stopAtQueueEnd(main)
                }
                TrackErrorAction.NEXT -> errorSkipHandler.postDelayed({ nextTrack(fromStart) }, 2000)
            }
        }
    }

    /** Title, artist and album of a file, and with [includeArt] its embedded cover. Any thread. */
    internal class TrackTags(val title: String?, val artist: String?, val album: String?, val art: ByteArray?)

    internal fun readTrackTags(track: File, includeArt: Boolean): TrackTags {
        val name = track.name.lowercase(Locale.US)
        val tags = when {
            name.endsWith(".opus") -> extractOpusMetadata(track, includeArt)
            name.endsWith(".flac") -> extractFlacMetadata(track, includeArt)
            name.endsWith(".m4a") || name.endsWith(".alac") -> extractAlacMetadata(track, includeArt)
            name.endsWith(".ogg") -> extractOggVorbisMetadata(track, includeArt)
            else -> null
        }
        if (tags != null) {
            return TrackTags(tags[0] as? String, tags[1] as? String, tags[2] as? String, if (includeArt) tags[5] as? ByteArray else null)
        }
        var mmr: MediaMetadataRetriever? = null
        var fis: FileInputStream? = null
        return try {
            mmr = MediaMetadataRetriever()
            fis = FileInputStream(track)
            mmr.setDataSource(fis.fd)
            var artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            if (artist.isNullOrEmpty()) {
                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR)
            }
            TrackTags(
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist,
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                if (includeArt) mmr.embeddedPicture else null
            )
        } catch (ignored: Throwable) {
            TrackTags(null, null, null, null)
        } finally {
            try { fis?.close() } catch (ignored: Throwable) {}
            try { mmr?.release() } catch (ignored: Throwable) {}
        }
    }

    /** True while the cover of a new track is still loading (Now Playing shows the default cover). */
    fun isArtLoading(): Boolean = artRequests.isLoading

    /**
     * The cover of a track, read and decoded on the art thread, in the order that prepareMusicTrack uses:
     * the embedded cover ([bytes], [embedded]), the podcast cover, the cached cover or the folder cover ([fileCover]).
     */
    internal class TrackArt {
        var bytes: ByteArray? = null
        var embedded: Bitmap? = null
        var podcastCover: Bitmap? = null
        /** The bytes of [podcastCover] for the home widgets, when it is a kept cover (PodcastCover.isKept). */
        var podcastBytes: ByteArray? = null
        var folderCover: File? = null
        var fileCover: Bitmap? = null
        var fileBytes: ByteArray? = null

        /** A cover to show; without one the cache keeps nothing (a cover file can come later). */
        val isFound: Boolean get() = embedded != null || podcastCover != null || fileCover != null
    }

    /**
     * Shows the cover of [track]: at once from the cache of the neighbour tracks, else read and decoded on the
     * art thread and shown on the main thread if the track is still the same ([show] gets later = true).
     * Until then Now Playing shows the default cover.
     */
    private fun loadTrackArt(main: MainActivity, ticket: TrackArtRequests.Ticket, track: File, show: (TrackArt, Boolean) -> Unit) {
        scheduleCoverPrefetch()
        val cached = neighbourCovers.get(ticket.path)
        if (cached != null) {
            artRequests.finish(ticket)
            show(cached, false)
            return
        }
        artExecutor.execute {
            // A newer track came while this one waited: do not read its cover
            if (!artRequests.isCurrent(ticket)) return@execute
            val art = TrackArt()
            try {
                readTrackArt(main, art, track)
            } catch (ignored: Throwable) {}
            if (art.isFound) neighbourCovers.put(ticket.path, art)
            main.runOnUiThread {
                if (!artRequests.finish(ticket) || currentlyPlayingFilePath != ticket.path) return@runOnUiThread
                if (MainActivity.instance !== main) return@runOnUiThread
                try {
                    show(art, true)
                } catch (ignored: Throwable) {}
            }
        }
    }

    /** Reads the covers of the neighbour tracks 1 s after the last track change (a fast run of skips waits). */
    private fun scheduleCoverPrefetch() {
        val run = ++coverPrefetchRun
        coverPrefetchHandler.removeCallbacksAndMessages(null)
        coverPrefetchHandler.postDelayed({ prefetchNeighbourCovers(run) }, NeighbourCovers.PREFETCH_DELAY_MS)
    }

    private fun prefetchNeighbourCovers(run: Int) {
        val main = MainActivity.instance ?: return
        val queue = main.currentPlaylist
        val window = NeighbourCovers.window(main.currentIndex, queue.size, NeighbourCovers.RADIUS).map { queue[it] }
        neighbourCovers.keepOnly(window.map { it.absolutePath })
        for (track in window) {
            if (neighbourCovers.contains(track.absolutePath)) continue
            coverPrefetch.execute {
                // A track change came: its own prefetch reads the covers of its neighbours
                if (run != coverPrefetchRun) return@execute
                val art = TrackArt()
                try {
                    readTrackArt(main, art, track)
                } catch (ignored: Throwable) {}
                if (art.isFound && run == coverPrefetchRun) neighbourCovers.put(track.absolutePath, art)
            }
        }
    }

    /** Any thread: the cover of [track], in the order that prepareMusicTrack shows it. */
    private fun readTrackArt(main: MainActivity, art: TrackArt, track: File) {
        // A stream has no file to read: its art is the cover that opening the show kept (PodcastCover)
        if (track.absolutePath.startsWith("/PODCAST_STREAM/")) {
            val show = track.parentFile?.name ?: return
            readPodcastCover(art, File(StoragePaths.getPodcastChannelDir(show), PodcastCover.FILE_NAME))
            return
        }
        art.bytes = readTrackTags(track, includeArt = true).art
        val bytes = art.bytes
        if (bytes != null && bytes.isNotEmpty()) {
            try {
                val optsCenter = BitmapFactory.Options().apply { inSampleSize = 2 }
                art.embedded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, optsCenter)
            } catch (ignored: Throwable) {}
            if (art.embedded != null) return
        }

        var safeFileName = track.name
        val safeFileNameDot = safeFileName.lastIndexOf(".")
        if (safeFileNameDot > 0) safeFileName = safeFileName.substring(0, safeFileNameDot)
        val coverFile = File(StoragePaths.getCoversDir(), "$safeFileName.jpg")
        val podcastCoverFile = if (track.absolutePath.contains("/Podcasts/")) File(track.parentFile, PodcastCover.FILE_NAME) else null

        if (podcastCoverFile != null && podcastCoverFile.exists()) {
            readPodcastCover(art, podcastCoverFile)
        } else if (coverFile.exists()) {
            readCoverFile(art, coverFile)
        } else {
            art.folderCover = main.findFolderCover(track.parentFile)
            art.folderCover?.let { if (it.exists()) readCoverFile(art, it) }
        }
    }

    /**
     * Main thread: the home-screen widgets get the cover bytes of [art] (the embedded cover, the show cover of a podcast
     * or the cover file) with the bitmap that Now Playing shows, in place of a second decode on the main thread. Their
     * own (larger) bitmap is decoded on the prefetch thread when the track change settles, and replaces it if the cover
     * is still the same.
     */
    private fun offerWidgetArt(main: MainActivity, art: TrackArt) {
        val hwc = main.homeWidgetsController ?: return
        val (bytes, shown) = when {
            art.embedded != null -> art.bytes to art.embedded
            art.podcastCover != null -> art.podcastBytes to art.podcastCover
            art.fileCover != null -> art.fileBytes to art.fileCover
            else -> return
        }
        if (bytes == null || bytes.isEmpty() || shown == null) return
        hwc.offerDecodedArt(bytes, shown)
        val run = coverPrefetchRun
        coverPrefetchHandler.postDelayed({
            coverPrefetch.execute {
                // A track change came: the widgets get the cover of the new track
                if (run != coverPrefetchRun) return@execute
                val bmp = com.themoon.y1.controllers.home.HomeWidgetsController.decodeAlbumArtSmart(bytes) ?: return@execute
                main.runOnUiThread { main.homeWidgetsController?.setDecodedArt(bytes, bmp) }
            }
        }, NeighbourCovers.PREFETCH_DELAY_MS)
    }

    /**
     * The show cover of a podcast episode, at most 500 px: PodcastCover keeps it that size. One that an older version
     * kept as the feed gave it is sampled, or not decoded when it is too big (it stays until the show opens again).
     */
    private fun readPodcastCover(art: TrackArt, file: File) {
        if (!file.isFile) return
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        val head = ByteArray(PodcastCover.HEAD_BYTES)
        try {
            file.inputStream().use { it.read(head) }
        } catch (ignored: Exception) {
            return
        }
        if (!PodcastCover.canDecode(opts.outMimeType, opts.outWidth, opts.outHeight, head)) return
        // The home widgets decode the bytes they get: only a kept cover is small enough to give them
        val kept = PodcastCover.isKept(opts.outMimeType, opts.outWidth, opts.outHeight)

        var scale = 1
        while (opts.outWidth / scale > PodcastCover.MAX_SIDE || opts.outHeight / scale > PodcastCover.MAX_SIDE) {
            scale *= 2
        }

        opts.inJustDecodeBounds = false
        opts.inSampleSize = scale
        art.podcastCover = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return
        if (kept) art.podcastBytes = SafeFiles.readBytesFromFile(file)
    }

    /** Art thread: a cover image file, as MainActivity.applyCachedCoverArt reads it. */
    private fun readCoverFile(art: TrackArt, file: File) {
        art.fileCover = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return
        art.fileBytes = try { file.readBytes() } catch (ignored: Exception) { null }
    }

    /** Main thread: a cover file that the art thread read, as MainActivity.applyCachedCoverArt shows it. */
    private fun showCoverFile(main: MainActivity, art: TrackArt) {
        val bmp = art.fileCover ?: return
        main.ivAlbumArt.setImageBitmap(bmp)
        main.lastAlbumArtBytes = art.fileBytes
        main.refreshNowPlayingPreview()
        main.sendBluetoothMetaToCar()
    }

    /** Changes when the play queue or its order changes (a shuffle), not when only the track changes. */
    internal fun queueStamp(queue: List<File>, original: List<File>): List<Int> =
        listOf(queue.size, queue.hashCode(), original.size, original.hashCode())

    private fun isAudiobookPath(filePath: String, main: MainActivity): Boolean =
        StoragePaths.isUnderAudiobooks(filePath) || filePath.contains("/Audiobooks", ignoreCase = true) || main.isAudiobookLibraryMode

    /** Audiobooks and podcasts keep a bookmark of their position. */
    private fun tracksBookmark(filePath: String, main: MainActivity): Boolean =
        isAudiobookPath(filePath, main) || filePath.contains("/Podcasts") || filePath.startsWith("/PODCAST_STREAM")

    private fun saveAudiobookBookmarkIfNeeded() {
        try {
            val main = MainActivity.instance
            if (main != null && main.currentPlaylist.isNotEmpty()) {
                if (main.currentIndex in 0 until main.currentPlaylist.size) {
                    val filePath = main.currentPlaylist[main.currentIndex].absolutePath
                    val isAudiobook = isAudiobookPath(filePath, main)
                    if (tracksBookmark(filePath, main)) {
                        val editor = main.prefs.edit()
                            .putInt("book_pos_$filePath", getCurrentPosition())
                            .putInt("book_dur_$filePath", getDuration())
                        // Only a file of the Audiobooks folders: music played while the audiobook mode flag was still
                        // set must not become the audiobook that Continue opens.
                        if (isAudiobook && StoragePaths.isUnderAudiobooks(filePath)) {
                            editor.putString("last_played_audiobook_path", filePath)
                            // Each book folder remembers its own current file, so reopening a book from the
                            // Series Cover Flow resumes at its chapter even after other books were played.
                            for (dir in AudiobookSeriesIndex.foldersAbove(StoragePaths.getAudiobooksDirs(), java.io.File(filePath))) {
                                editor.putString("audiobook_last_in_" + dir.absolutePath, filePath)
                            }
                        }
                        editor.apply()
                    }
                }
            }
        } catch (ignored: Exception) {}
    }

    fun getCurrentPosition(): Int = (exoPlayer?.currentPosition ?: 0L).coerceAtLeast(0L).toInt()

    /** The duration in ms, or 0 while ExoPlayer does not know it ([C.TIME_UNSET] is negative). */
    fun getDuration(): Int = (exoPlayer?.duration ?: 0L).coerceAtLeast(0L).toInt()

    /**
     * The duration of the file at [path] in ms, or 0 when the player does not know it. During a track
     * change the player can still hold the previous file; then it is 0, not the previous duration.
     */
    fun getDurationOf(path: String): Int {
        val uri = exoPlayer?.currentMediaItem?.playbackProperties?.uri ?: return 0
        // A podcast stream has a web address, not the "/PODCAST_STREAM/..." name of the playlist.
        val isStream = path.startsWith("/PODCAST_STREAM")
        val same = if (isStream) uri.scheme != "file" else uri.path == path
        return if (same) getDuration() else 0
    }

    /**
     * A podcast stream that should play but waits for data (connecting, or the network is slower than the audio):
     * Now Playing shows the spinner over the art. Main thread only.
     */
    fun isStreamLoading(): Boolean {
        val player = exoPlayer ?: return false
        if (!player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) return false
        return MainActivity.instance?.currentPlaylist?.singleOrNull()?.absolutePath?.startsWith("/PODCAST_STREAM") == true
    }

    fun isPlaying(): Boolean {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper != null && Looper.myLooper() == mainLooper) {
            val playing = exoPlayer?.playWhenReady == true
            isPlayingActive = playing
            return playing
        }
        return isPlayingActive
    }

    fun isFileCurrentlyPlaying(file: File?): Boolean {
        if (file == null) return false
        if (!isPlaying()) return false
        val currentPath = currentlyPlayingFilePath ?: MainActivity.instance?.let { main ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                main.currentPlaylist.getOrNull(main.currentIndex)?.absolutePath
            } else {
                synchronized(main.currentPlaylist) {
                    main.currentPlaylist.getOrNull(main.currentIndex)?.absolutePath
                }
            }
        }
        return currentPath != null && currentPath == file.absolutePath
    }

    /** The audio session of the player: the same for all tracks, so that the effects and the Visualizer stay. */
    fun getAudioSessionId(): Int = exoPlayer?.audioSessionId ?: 0

    fun releasePlayer() {
        isPlayingActive = false
        currentlyPlayingFilePath = null
        stopPeriodicPositionSaver()
        exoPlayer?.release()
        exoPlayer = null
    }

    /** True while the player is closed for a USB storage share; see [releaseForUsbStorage]. */
    private var releasedForUsbStorage = false
    /** Music played when the share started: it plays again after Eject ([reloadAfterUsbStorage]). */
    private var resumeAfterUsbStorage = false

    /**
     * Before a USB storage share: saves the queue and the position, and closes the track file.
     * MountService kills each process that has a file open on the volume that it unmounts for the share.
     * [wasPlaying]: music played before the share paused it.
     */
    fun releaseForUsbStorage(wasPlaying: Boolean) {
        resumeAfterUsbStorage = wasPlaying
        if (exoPlayer == null) return
        val main = MainActivity.instance
        val hasTrack = main != null && main.currentIndex in main.currentPlaylist.indices
        if (hasTrack) savePlaybackState(sync = true)
        releasePlayer()
        releasedForUsbStorage = hasTrack
    }

    /**
     * After the share: loads the saved track again, paused. When the card is not mounted yet, the mount listener does it.
     * Also a queue that the restore loaded incomplete during the share loads again, now with all its files.
     * [resume]: the music plays again if it played before the share (after Eject; not when the cable came out first).
     */
    fun reloadAfterUsbStorage(main: MainActivity, resume: Boolean) {
        resumeAfterUsbStorage = resumeAfterUsbStorage && resume
        val incomplete = incompleteQueueStamp?.let { it == queueStamp(main.currentPlaylist, main.originalPlaylist) } == true
        if (!releasedForUsbStorage && !incomplete) {
            resumeAfterUsbStorage = false
            return
        }
        releasedForUsbStorage = false
        // Each file look-up on the card takes ~4.5 ms (FUSE), so the restore's look-up of each queue file on the UI
        // thread took 25-37 s for 5354 files (an ANR). The queue in memory is the saved one: its files are known.
        // Only a queue that the restore loaded incomplete needs the look-ups, on this worker thread.
        val known = if (incomplete) null else (main.currentPlaylist + main.originalPlaylist).mapTo(HashSet()) { it.path }
        Thread({
            // Wait for the card: it is mounted again a few seconds after the share
            val deadline = android.os.SystemClock.uptimeMillis() + CARD_WAIT_MS
            while (ExternalSdMountMonitor.hasSecondarySlot() && !ExternalSdMountMonitor.isSecondaryReady() &&
                android.os.SystemClock.uptimeMillis() < deadline
            ) {
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
            val existing = known ?: HashSet<String>().also { found ->
                for (name in listOf("last_playback_playlist.txt", "last_playback_original.txt")) {
                    try {
                        File(main.filesDir, name).forEachLine { line ->
                            val path = line.trim()
                            if (path.isNotEmpty() && path !in found && File(path).exists()) found.add(path)
                        }
                    } catch (_: Exception) {}
                }
            }
            main.runOnUiThread {
                if (restoreLastPlaybackState(main, existing)) resumeAfterUsbStorage() else main.isPendingRestorePlayback = true
            }
        }, "y1-ums-reload").start()
    }

    /** Plays the track that [reloadAfterUsbStorage] loaded, if the music played before the share (also after a later restore). */
    fun resumeAfterUsbStorage() {
        if (!resumeAfterUsbStorage) return
        resumeAfterUsbStorage = false
        if (!isPlaying()) playOrPauseMusic()
    }

    fun extractOpusMetadata(file: File): Array<Any?> = extractOpusMetadata(file, true)

    fun extractOpusMetadata(file: File, includeArt: Boolean): Array<Any?> {
        val tags = arrayOfNulls<Any>(13)
        try {
            val fis = FileInputStream(file)
            val bos = ByteArrayOutputStream()
            val header = ByteArray(27)
            var totalRead = 0

            var serial: Int? = null
            while (totalRead < 1500000 && fis.read(header) == 27) {
                if (header[0] != 'O'.code.toByte() || header[1] != 'g'.code.toByte() || header[2] != 'g'.code.toByte() || header[3] != 'S'.code.toByte()) break
                if (serial == null) {
                    serial = (header[14].toInt() and 0xFF) or ((header[15].toInt() and 0xFF) shl 8) or
                        ((header[16].toInt() and 0xFF) shl 16) or ((header[17].toInt() and 0xFF) shl 24)
                }

                val pageSegments = header[26].toInt() and 0xFF
                val segmentTable = ByteArray(pageSegments)
                fis.read(segmentTable)

                var pageSize = 0
                for (i in 0 until pageSegments) pageSize += (segmentTable[i].toInt() and 0xFF)

                val pageData = ByteArray(pageSize)
                val read = fis.read(pageData)
                if (read > 0) bos.write(pageData, 0, read)

                totalRead += (27 + pageSegments + pageSize)
            }
            fis.close()

            val buffer = bos.toByteArray()
            // [11]: the length (ms), from the last page; Android 4.4 cannot give it for Opus
            val preSkip = AudioLength.opusPreSkip(buffer, 0)
            if (preSkip >= 0) {
                val granule = AudioLength.lastGranule(file, serial)
                if (granule >= 0) tags[11] = AudioLength.opusMs(granule, preSkip)
            }
            val magic = "OpusTags".toByteArray(Charsets.UTF_8)
            var p = -1
            for (i in 0..(buffer.size - magic.size)) {
                var match = true
                for (j in magic.indices) {
                    if (buffer[i + j] != magic[j]) {
                        match = false
                        break
                    }
                }
                if (match) {
                    p = i
                    break
                }
            }

            if (p != -1) {
                p += 8
                val vendorLen = (buffer[p].toInt() and 0xFF) or
                        ((buffer[p + 1].toInt() and 0xFF) shl 8) or
                        ((buffer[p + 2].toInt() and 0xFF) shl 16) or
                        ((buffer[p + 3].toInt() and 0xFF) shl 24)
                p += 4 + vendorLen

                val commentsCount = (buffer[p].toInt() and 0xFF) or
                        ((buffer[p + 1].toInt() and 0xFF) shl 8) or
                        ((buffer[p + 2].toInt() and 0xFF) shl 16) or
                        ((buffer[p + 3].toInt() and 0xFF) shl 24)
                p += 4

                var i = 0
                while (i < commentsCount && p < buffer.size - 4) {
                    val commentLen = (buffer[p].toInt() and 0xFF) or
                            ((buffer[p + 1].toInt() and 0xFF) shl 8) or
                            ((buffer[p + 2].toInt() and 0xFF) shl 16) or
                            ((buffer[p + 3].toInt() and 0xFF) shl 24)
                    p += 4
                    if (commentLen <= 0 || p + commentLen > buffer.size) break

                    val comment = String(buffer, p, commentLen, Charsets.UTF_8)
                    p += commentLen
                    val upper = comment.uppercase(Locale.US)

                    if (upper.startsWith("TITLE=")) {
                        tags[0] = comment.substring(6)
                    } else if (upper.startsWith("ARTIST=") || upper.startsWith("AUTHOR=")) {
                        tags[1] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("ALBUM=")) {
                        tags[2] = comment.substring(6)
                    } else if (upper.startsWith("DATE=") || upper.startsWith("YEAR=")) {
                        tags[3] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("GENRE=")) {
                        val g = comment.substring(6).trim()
                        if (g.isNotEmpty()) {
                            val existing = tags[4] as? String
                            tags[4] = if (existing.isNullOrBlank()) g else "$existing; $g"
                        }
                    } else if (upper.startsWith("TRACKNUMBER=") || upper.startsWith("TRACKNUM=")) {
                        tags[6] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("ALBUMARTIST=") || upper.startsWith("ALBUM_ARTIST=")) {
                        tags[8] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("COMPOSER=")) {
                        tags[9] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("COMPILATION=")) {
                        tags[10] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("MOOD=") || upper.startsWith("AB:MOOD=")) {
                        appendMood(tags, comment)
                    } else if (includeArt && upper.startsWith("METADATA_BLOCK_PICTURE=")) {
                        try {
                            val base64Data = comment.substring(23).replace("\\s".toRegex(), "")
                            val flacPic = Base64.decode(base64Data, Base64.DEFAULT)

                            var ptr = 4
                            val mimeLen = ((flacPic[ptr].toInt() and 0xFF) shl 24) or
                                    ((flacPic[ptr + 1].toInt() and 0xFF) shl 16) or
                                    ((flacPic[ptr + 2].toInt() and 0xFF) shl 8) or
                                    (flacPic[ptr + 3].toInt() and 0xFF)
                            ptr += 4 + mimeLen

                            val descLen = ((flacPic[ptr].toInt() and 0xFF) shl 24) or
                                    ((flacPic[ptr + 1].toInt() and 0xFF) shl 16) or
                                    ((flacPic[ptr + 2].toInt() and 0xFF) shl 8) or
                                    (flacPic[ptr + 3].toInt() and 0xFF)
                            ptr += 4 + descLen
                            ptr += 16

                            val picDataLen = ((flacPic[ptr].toInt() and 0xFF) shl 24) or
                                    ((flacPic[ptr + 1].toInt() and 0xFF) shl 16) or
                                    ((flacPic[ptr + 2].toInt() and 0xFF) shl 8) or
                                    (flacPic[ptr + 3].toInt() and 0xFF)
                            ptr += 4

                            if (ptr + picDataLen <= flacPic.size) {
                                val img = ByteArray(picDataLen)
                                System.arraycopy(flacPic, ptr, img, 0, picDataLen)
                                tags[5] = img
                            }
                        } catch (ignored: Exception) {}
                    }
                    i++
                }
            }
        } catch (ignored: Exception) {}
        return tags
    }

    fun extractOggVorbisMetadata(file: File): Array<Any?> = extractOggVorbisMetadata(file, true)

    fun extractOggVorbisMetadata(file: File, includeArt: Boolean): Array<Any?> {
        val tags = arrayOfNulls<Any>(13)
        try {
            val fis = FileInputStream(file)
            val bos = ByteArrayOutputStream()
            val header = ByteArray(27)
            var totalRead = 0

            var serial: Int? = null
            while (totalRead < 1500000 && fis.read(header) == 27) {
                if (header[0] != 'O'.code.toByte() || header[1] != 'g'.code.toByte() || header[2] != 'g'.code.toByte() || header[3] != 'S'.code.toByte()) break
                if (serial == null) {
                    serial = (header[14].toInt() and 0xFF) or ((header[15].toInt() and 0xFF) shl 8) or
                        ((header[16].toInt() and 0xFF) shl 16) or ((header[17].toInt() and 0xFF) shl 24)
                }

                val pageSegments = header[26].toInt() and 0xFF
                val segmentTable = ByteArray(pageSegments)
                fis.read(segmentTable)

                var pageSize = 0
                for (i in 0 until pageSegments) pageSize += (segmentTable[i].toInt() and 0xFF)

                val pageData = ByteArray(pageSize)
                val read = fis.read(pageData)
                if (read > 0) bos.write(pageData, 0, read)

                totalRead += (27 + pageSegments + pageSize)
            }
            fis.close()

            val buffer = bos.toByteArray()
            val opusMagic = "OpusHead".toByteArray(Charsets.UTF_8)
            if (buffer.size >= opusMagic.size) {
                var isActuallyOpus = true
                for (j in opusMagic.indices) {
                    if (buffer[j] != opusMagic[j]) {
                        isActuallyOpus = false
                        break
                    }
                }
                if (isActuallyOpus) {
                    return extractOpusMetadata(file, includeArt)
                }
            }

            // [11]: the length (ms), from the last page
            val rate = AudioLength.vorbisRate(buffer, 0)
            if (rate > 0) {
                val granule = AudioLength.lastGranule(file, serial)
                if (granule >= 0) tags[11] = AudioLength.vorbisMs(granule, rate)
            }

            val magic = byteArrayOf(0x03, 'v'.code.toByte(), 'o'.code.toByte(), 'r'.code.toByte(), 'b'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte())
            var p = -1
            for (i in 0..(buffer.size - magic.size)) {
                var match = true
                for (j in magic.indices) {
                    if (buffer[i + j] != magic[j]) {
                        match = false
                        break
                    }
                }
                if (match) {
                    p = i
                    break
                }
            }

            if (p != -1) {
                p += magic.size
                val vendorLen = (buffer[p].toInt() and 0xFF) or
                        ((buffer[p + 1].toInt() and 0xFF) shl 8) or
                        ((buffer[p + 2].toInt() and 0xFF) shl 16) or
                        ((buffer[p + 3].toInt() and 0xFF) shl 24)
                p += 4 + vendorLen

                val commentsCount = (buffer[p].toInt() and 0xFF) or
                        ((buffer[p + 1].toInt() and 0xFF) shl 8) or
                        ((buffer[p + 2].toInt() and 0xFF) shl 16) or
                        ((buffer[p + 3].toInt() and 0xFF) shl 24)
                p += 4

                var i = 0
                while (i < commentsCount && p < buffer.size - 4) {
                    val commentLen = (buffer[p].toInt() and 0xFF) or
                            ((buffer[p + 1].toInt() and 0xFF) shl 8) or
                            ((buffer[p + 2].toInt() and 0xFF) shl 16) or
                            ((buffer[p + 3].toInt() and 0xFF) shl 24)
                    p += 4
                    if (commentLen <= 0 || p + commentLen > buffer.size) break

                    val comment = String(buffer, p, commentLen, Charsets.UTF_8)
                    p += commentLen
                    val upper = comment.uppercase(Locale.US)

                    if (upper.startsWith("TITLE=")) {
                        tags[0] = comment.substring(6)
                    } else if (upper.startsWith("ARTIST=") || upper.startsWith("AUTHOR=")) {
                        tags[1] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("ALBUM=")) {
                        tags[2] = comment.substring(6)
                    } else if (upper.startsWith("DATE=") || upper.startsWith("YEAR=")) {
                        tags[3] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("GENRE=")) {
                        val g = comment.substring(6).trim()
                        if (g.isNotEmpty()) {
                            val existing = tags[4] as? String
                            tags[4] = if (existing.isNullOrBlank()) g else "$existing; $g"
                        }
                    } else if (upper.startsWith("TRACKNUMBER=") || upper.startsWith("TRACKNUM=")) {
                        tags[6] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("ALBUMARTIST=") || upper.startsWith("ALBUM_ARTIST=")) {
                        tags[8] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("COMPOSER=")) {
                        tags[9] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("COMPILATION=")) {
                        tags[10] = comment.substring(comment.indexOf("=") + 1)
                    } else if (upper.startsWith("MOOD=") || upper.startsWith("AB:MOOD=")) {
                        appendMood(tags, comment)
                    } else if (includeArt && upper.startsWith("METADATA_BLOCK_PICTURE=")) {
                        try {
                            val base64Data = comment.substring(23).replace("\\s".toRegex(), "")
                            val flacPic = Base64.decode(base64Data, Base64.DEFAULT)

                            var ptr = 4
                            val mimeLen = ((flacPic[ptr].toInt() and 0xFF) shl 24) or
                                    ((flacPic[ptr + 1].toInt() and 0xFF) shl 16) or
                                    ((flacPic[ptr + 2].toInt() and 0xFF) shl 8) or
                                    (flacPic[ptr + 3].toInt() and 0xFF)
                            ptr += 4 + mimeLen

                            val descLen = ((flacPic[ptr].toInt() and 0xFF) shl 24) or
                                    ((flacPic[ptr + 1].toInt() and 0xFF) shl 16) or
                                    ((flacPic[ptr + 2].toInt() and 0xFF) shl 8) or
                                    (flacPic[ptr + 3].toInt() and 0xFF)
                            ptr += 4 + descLen
                            ptr += 16

                            val picDataLen = ((flacPic[ptr].toInt() and 0xFF) shl 24) or
                                    ((flacPic[ptr + 1].toInt() and 0xFF) shl 16) or
                                    ((flacPic[ptr + 2].toInt() and 0xFF) shl 8) or
                                    (flacPic[ptr + 3].toInt() and 0xFF)
                            ptr += 4

                            if (ptr + picDataLen <= flacPic.size) {
                                val img = ByteArray(picDataLen)
                                System.arraycopy(flacPic, ptr, img, 0, picDataLen)
                                tags[5] = img
                            }
                        } catch (ignored: Exception) {}
                    } else if (includeArt && upper.startsWith("COVERART=")) {
                        try {
                            val base64Data = comment.substring(9).replace("\\s".toRegex(), "")
                            tags[5] = Base64.decode(base64Data, Base64.DEFAULT)
                        } catch (ignored: Exception) {}
                    }
                    i++
                }
            }
        } catch (ignored: Exception) {}
        return tags
    }

    fun extractFlacMetadata(file: File): Array<Any?> = extractFlacMetadata(file, true)

    fun extractFlacMetadata(file: File, includeArt: Boolean): Array<Any?> {
        val tags = arrayOfNulls<Any>(13)
        try {
            val raf = RandomAccessFile(file, "r")
            val header = ByteArray(4)
            raf.readFully(header)

            if (header[0] != 'f'.code.toByte() || header[1] != 'L'.code.toByte() || header[2] != 'a'.code.toByte() || header[3] != 'C'.code.toByte()) {
                raf.close()
                return tags
            }

            var isLast = false
            while (!isLast) {
                val blockHeader = raf.readUnsignedByte()
                isLast = (blockHeader and 0x80) != 0
                val blockType = blockHeader and 0x7F
                val length = (raf.readUnsignedByte() shl 16) or (raf.readUnsignedByte() shl 8) or raf.readUnsignedByte()

                if (blockType == 0) {
                    // STREAMINFO (34 bytes): [11] = the length (ms). A bad block length does not get a large buffer.
                    val info = ByteArray(minOf(length, 34))
                    raf.readFully(info)
                    raf.skipBytes(length - info.size)
                    val ms = AudioLength.flacStreamInfoMs(info)
                    if (ms > 0) tags[11] = ms
                } else if (blockType == 4) {
                    val commentData = ByteArray(length)
                    raf.readFully(commentData)
                    try {
                        var p = 0
                        val vendorLen = (commentData[p].toInt() and 0xFF) or
                                ((commentData[p + 1].toInt() and 0xFF) shl 8) or
                                ((commentData[p + 2].toInt() and 0xFF) shl 16) or
                                ((commentData[p + 3].toInt() and 0xFF) shl 24)
                        p += 4 + vendorLen
                        val listLen = (commentData[p].toInt() and 0xFF) or
                                ((commentData[p + 1].toInt() and 0xFF) shl 8) or
                                ((commentData[p + 2].toInt() and 0xFF) shl 16) or
                                ((commentData[p + 3].toInt() and 0xFF) shl 24)
                        p += 4
                        var i = 0
                        while (i < listLen && p < commentData.size - 4) {
                            val strLen = (commentData[p].toInt() and 0xFF) or
                                    ((commentData[p + 1].toInt() and 0xFF) shl 8) or
                                    ((commentData[p + 2].toInt() and 0xFF) shl 16) or
                                    ((commentData[p + 3].toInt() and 0xFF) shl 24)
                            p += 4
                            val comment = String(commentData, p, strLen, Charsets.UTF_8)
                            p += strLen
                            val upper = comment.uppercase(Locale.US)

                            if (upper.startsWith("TITLE=")) {
                                tags[0] = comment.substring(6)
                            } else if (upper.startsWith("ARTIST=") || upper.startsWith("AUTHOR=")) {
                                tags[1] = comment.substring(comment.indexOf("=") + 1)
                            } else if (upper.startsWith("ALBUM=")) {
                                tags[2] = comment.substring(6)
                            } else if (upper.startsWith("DATE=") || upper.startsWith("YEAR=")) {
                                tags[3] = comment.substring(comment.indexOf("=") + 1)
                            } else if (upper.startsWith("GENRE=")) {
                                val g = comment.substring(6).trim()
                                if (g.isNotEmpty()) {
                                    val existing = tags[4] as? String
                                    tags[4] = if (existing.isNullOrBlank()) g else "$existing; $g"
                                }
                            } else if (upper.startsWith("TRACKNUMBER=") || upper.startsWith("TRACKNUM=")) {
                                tags[6] = comment.substring(comment.indexOf("=") + 1)
                            } else if (upper.startsWith("LYRICS=")) {
                                tags[7] = comment.substring(7)
                            } else if (upper.startsWith("ALBUMARTIST=") || upper.startsWith("ALBUM_ARTIST=")) {
                                tags[8] = comment.substring(comment.indexOf("=") + 1)
                            } else if (upper.startsWith("COMPOSER=")) {
                                tags[9] = comment.substring(comment.indexOf("=") + 1)
                            } else if (upper.startsWith("COMPILATION=")) {
                                tags[10] = comment.substring(comment.indexOf("=") + 1)
                            } else if (upper.startsWith("MOOD=") || upper.startsWith("AB:MOOD=")) {
                                appendMood(tags, comment)
                            }
                            i++
                        }
                    } catch (ignored: Exception) {}
                } else if (blockType == 6) {
                    if (includeArt) {
                        raf.readInt() // picType
                        val mimeLen = raf.readInt()
                        raf.skipBytes(mimeLen)
                        val descLen = raf.readInt()
                        raf.skipBytes(descLen)
                        raf.skipBytes(16)
                        val picDataLen = raf.readInt()
                        val picData = ByteArray(picDataLen)
                        raf.readFully(picData)
                        tags[5] = picData
                    } else {
                        raf.skipBytes(length)
                    }
                } else {
                    raf.skipBytes(length)
                }
            }
            raf.close()
        } catch (ignored: Exception) {}
        return tags
    }

    fun extractAlacMetadata(file: File): Array<Any?> = extractAlacMetadata(file, true)

    fun extractAlacMetadata(file: File, includeArt: Boolean): Array<Any?> {
        val tags = arrayOfNulls<Any>(12)
        try {
            val raf = RandomAccessFile(file, "r")
            val fileSize = raf.length()
            var pos = 0L
            val iso88591 = Charset.forName("ISO-8859-1")

            while (pos < fileSize) {
                raf.seek(pos)
                val size = raf.readInt()
                if (size <= 0) break

                val typeBytes = ByteArray(4)
                raf.readFully(typeBytes)
                val type = String(typeBytes, iso88591)

                if (type == "moov" || type == "udta" || type == "meta" || type == "ilst") {
                    if (type == "meta") pos += 4
                    pos += 8
                    continue
                }

                if (type == "mvhd" && size >= 28) {
                    // [11]: the length (ms) = duration / timescale
                    val box = ByteArray(minOf(size - 8, 32))
                    raf.readFully(box)
                    val ms = AudioLength.mvhdMs(box)
                    if (ms > 0) tags[11] = ms
                }

                if (type == "\u00A9nam" || type == "\u00A9ART" || type == "\u00A9alb" ||
                    type == "\u00A9day" || type == "\u00A9gen" || (includeArt && type == "covr") ||
                    type == "trkn" || type == "\u00A9lyr" || type == "aART" || type == "\u00A9wrt" ||
                    type == "cpil"
                ) {
                    raf.seek(pos + 8)
                    val dataSize = raf.readInt()
                    val dataTypeBytes = ByteArray(4)
                    raf.readFully(dataTypeBytes)
                    val dataType = String(dataTypeBytes, iso88591)

                    if (dataType == "data") {
                        raf.skipBytes(8)
                        val actualDataSize = dataSize - 16
                        if (actualDataSize in 1..10485759) {
                            val data = ByteArray(actualDataSize)
                            raf.readFully(data)

                            when (type) {
                                "\u00A9nam" -> tags[0] = String(data, Charsets.UTF_8)
                                "\u00A9ART" -> tags[1] = String(data, Charsets.UTF_8)
                                "\u00A9alb" -> tags[2] = String(data, Charsets.UTF_8)
                                "\u00A9day" -> tags[3] = String(data, Charsets.UTF_8)
                                "\u00A9gen" -> {
                                    val g = String(data, Charsets.UTF_8).trim()
                                    if (g.isNotEmpty()) {
                                        val existing = tags[4] as? String
                                        tags[4] = if (existing.isNullOrBlank()) g else "$existing; $g"
                                    }
                                }
                                "covr" -> tags[5] = data
                                "trkn" -> {
                                    if (actualDataSize >= 4) {
                                        tags[6] = (data[3].toInt() and 0xFF).toString()
                                    }
                                }
                                "\u00A9lyr" -> tags[7] = String(data, Charsets.UTF_8)
                                "aART" -> tags[8] = String(data, Charsets.UTF_8)
                                "\u00A9wrt" -> tags[9] = String(data, Charsets.UTF_8)
                                "cpil" -> tags[10] = if (data[0].toInt() != 0) "1" else "0"
                            }
                        }
                    }
                }
                pos += size
            }
            raf.close()
        } catch (ignored: Exception) {}
        return tags
    }

    // The queue that the play queue files hold (queueStamp), or null before the first write
    private var savedQueueStamp: List<Int>? = null
    // A queue that the restore loaded without some of its files (queueStamp), or null: see shouldWriteQueue
    private var incompleteQueueStamp: List<Int>? = null

    fun savePlaybackState(sync: Boolean = false) {
        val main = MainActivity.instance ?: return
        if (isRestoringPlaybackState) return
        if (main.currentPlaylist.isEmpty() || main.currentIndex !in main.currentPlaylist.indices) return
        val currentFile = main.currentPlaylist[main.currentIndex]
        val pos = getCurrentPosition().toLong().coerceAtLeast(0L)
        val dur = getDuration().toLong().coerceAtLeast(0L)

        try {
            // The play queue files change only with the queue: a track change does not write them again
            val queueStamp = queueStamp(main.currentPlaylist, main.originalPlaylist)
            if (shouldWriteQueue(queueStamp, savedQueueStamp, incompleteQueueStamp)) {
                val playlistFile = File(main.filesDir, "last_playback_playlist.txt")
                val origPlaylistFile = File(main.filesDir, "last_playback_original.txt")

                val sb = java.lang.StringBuilder()
                for (f in main.currentPlaylist) {
                    sb.append(f.absolutePath).append('\n')
                }
                val temp = File(main.filesDir, "last_playback_playlist.tmp")
                temp.writeText(sb.toString())
                temp.renameTo(playlistFile)

                val sbOrig = java.lang.StringBuilder()
                for (f in main.originalPlaylist) {
                    sbOrig.append(f.absolutePath).append('\n')
                }
                val tempOrig = File(main.filesDir, "last_playback_original.tmp")
                tempOrig.writeText(sbOrig.toString())
                tempOrig.renameTo(origPlaylistFile)
                savedQueueStamp = queueStamp
            }

            val editor = main.prefs.edit()
                .putString("last_played_song_path", currentFile.absolutePath)
                .putInt("last_played_song_index", main.currentIndex)
                .putLong("last_played_position", pos)
                .putLong("last_played_duration", dur)
                .putBoolean("last_played_is_audiobook", main.isAudiobookLibraryMode)
                .putBoolean("has_saved_playback_state", true)

            if (StoragePaths.isUnderAudiobooks(currentFile.absolutePath) || currentFile.absolutePath.contains("/Audiobooks")) {
                editor.putString("last_played_audiobook_path", currentFile.absolutePath)
                // Index each audiobook file once for series resume. The separate marker also handles
                // upgrades where last_played_audiobook_path was already this file before the feature
                // was enabled; comparing only that older key would otherwise skip the first series save.
                if (main.prefs.getString("audiobook_series_indexed_path", null) != currentFile.absolutePath) {
                    // The lookup needs the scanned library. While it is still loading (or does not hold this file
                    // yet) nothing is cached, so the next save looks again; a confirmed standalone book is cached.
                    val library = MainActivity.audiobookLibrary
                    synchronized(library) {
                        if (library.any { it.file.absolutePath == currentFile.absolutePath }) {
                            val series = AudiobookSeriesIndex.seriesFolderForFile(
                                library, StoragePaths.getAudiobooksDirs(), currentFile
                            )
                            if (series != null) {
                                editor.putString("audiobook_series_last_played", series.absolutePath)
                                    .putString("audiobook_series_last_book_${series.absolutePath}", currentFile.absolutePath)
                            }
                            editor.putString("audiobook_series_indexed_path", currentFile.absolutePath)
                        }
                    }
                }
            }

            if (sync) editor.commit() else editor.apply()
        } catch (e: Exception) {
            android.util.Log.e("AudioPlayerManager", "Failed to save playback state: ${e.message}")
        }
    }

    fun savePlaybackPositionOnly(sync: Boolean = false) {
        val main = MainActivity.instance ?: return
        if (isRestoringPlaybackState) return
        if (main.currentPlaylist.isEmpty() || main.currentIndex !in main.currentPlaylist.indices) return
        val pos = getCurrentPosition().toLong().coerceAtLeast(0L)
        if (pos <= 0L) return
        val editor = main.prefs.edit().putLong("last_played_position", pos)
        val dur = getDuration().toLong().coerceAtLeast(0L)
        if (dur > 0L) editor.putLong("last_played_duration", dur)
        if (sync) editor.commit() else editor.apply()
        saveAudiobookBookmarkIfNeeded()
    }

    /** [existing]: the queue files that are known to exist (no look-up on the card for them); null = look up each one. */
    fun restoreLastPlaybackState(main: MainActivity, existing: Set<String>? = null): Boolean {
        val exists = { f: File -> existing?.contains(f.path) ?: f.exists() }
        if (!main.prefs.getBoolean("has_saved_playback_state", false)) return false
        val savedPath = main.prefs.getString("last_played_song_path", null) ?: return false
        val targetFile = File(savedPath)

        if (!targetFile.exists()) {
            if (ExternalSdMountMonitor.hasSecondarySlot() && !ExternalSdMountMonitor.isSecondaryReady() &&
                (savedPath.contains("sdcard1") || savedPath.contains("external_sd") || savedPath.contains("MicroSD"))
            ) {
                android.util.Log.i("AudioPlayerManager", "Postponing playback restore until secondary storage is ready: $savedPath")
                main.isPendingRestorePlayback = true
                return false
            }
            android.util.Log.w("AudioPlayerManager", "Saved song does not exist: $savedPath")
            return false
        }

        initPlayer(main.applicationContext)

        isRestoringPlaybackState = true
        try {
            val playlistFile = File(main.filesDir, "last_playback_playlist.txt")
            val origPlaylistFile = File(main.filesDir, "last_playback_original.txt")
            val restoredPlaylist = ArrayList<File>()
            val restoredOriginal = ArrayList<File>()
            // Lines of the play queue files whose file is not there now (for example the card is not mounted yet)
            var missing = 0

            if (playlistFile.exists()) {
                try {
                    playlistFile.forEachLine { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            val f = File(trimmed)
                            if (exists(f)) {
                                restoredPlaylist.add(f)
                            } else {
                                missing++
                            }
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("AudioPlayerManager", "Failed to read saved playlist: ${e.message}")
                }
            }

            if (restoredPlaylist.isEmpty() || !restoredPlaylist.any { it.absolutePath == targetFile.absolutePath }) {
                restoredPlaylist.clear()
                restoredPlaylist.add(targetFile)
            }

            if (origPlaylistFile.exists()) {
                try {
                    origPlaylistFile.forEachLine { line ->
                        val trimmed = line.trim()
                        if (trimmed.isNotEmpty()) {
                            val f = File(trimmed)
                            if (exists(f)) {
                                restoredOriginal.add(f)
                            } else {
                                missing++
                            }
                        }
                    }
                } catch (ignored: Exception) {}
            }
            if (restoredOriginal.isEmpty()) {
                restoredOriginal.addAll(restoredPlaylist)
            }

            val savedPos = main.prefs.getLong("last_played_position", 0L).coerceAtLeast(0L)
            val savedDur = main.prefs.getLong("last_played_duration", 0L).coerceAtLeast(0L)
            val isAudiobook = main.prefs.getBoolean("last_played_is_audiobook", false)

            if ((isAudiobook || StoragePaths.isUnderAudiobooks(targetFile.absolutePath)) && restoredPlaylist.size <= 1) {
                val parent = targetFile.parentFile
                if (parent != null && parent.exists()) {
                    val chaps = parent.listFiles()?.filter { AudiobookManager.isAudioFile(it) }?.sortedWith { f1, f2 ->
                        val t1 = MainActivity.trackNumberMap[f1.absolutePath] ?: 0
                        val t2 = MainActivity.trackNumberMap[f2.absolutePath] ?: 0
                        if (t1 != t2 && t1 > 0 && t2 > 0) t1.compareTo(t2) else f1.name.compareTo(f2.name, ignoreCase = true)
                    }
                    if (!chaps.isNullOrEmpty() && chaps.size > 1) {
                        restoredPlaylist.clear()
                        restoredPlaylist.addAll(chaps)
                        restoredOriginal.clear()
                        restoredOriginal.addAll(chaps)
                        missing = 0
                    }
                }
            }

            var savedIndex = main.prefs.getInt("last_played_song_index", 0)
            if (savedIndex !in restoredPlaylist.indices || restoredPlaylist[savedIndex].absolutePath != targetFile.absolutePath) {
                savedIndex = restoredPlaylist.indexOfFirst { it.absolutePath == targetFile.absolutePath }
                if (savedIndex == -1) savedIndex = 0
            }

            main.originalPlaylist.clear()
            main.originalPlaylist.addAll(restoredOriginal)
            main.currentPlaylist.clear()
            main.currentPlaylist.addAll(restoredPlaylist)
            main.currentIndex = savedIndex
            main.isPausedByHand = true
            main.isAudiobookLibraryMode = isAudiobook
            incompleteQueueStamp = if (missing > 0) queueStamp(main.currentPlaylist, main.originalPlaylist) else null

            val isShuffle = Prefs.SHUFFLE.get(main.prefs) && !isAudiobook
            val repeatPref = Prefs.REPEAT_MODE.get(main.prefs)
            isGaplessQueueActive = !isShuffle && shouldUseGaplessQueue(main.currentPlaylist)
            exoPlayer?.shuffleModeEnabled = isShuffle
            setRepeatMode(repeatPref)

            if (isGaplessQueueActive) {
                loadGaplessQueue(main, savedPos, repeatPref, play = false)
            }

            prepareMusicTrack(main.currentIndex, initialSeekMs = savedPos, initialDurationMs = savedDur)
            main.updatePlayerUI()
            main.refreshNowPlayingPreview()
            return true
        } finally {
            isRestoringPlaybackState = false
        }
    }

    companion object {
        @Volatile
        private var instance: AudioPlayerManager? = null
        @Synchronized
        fun getInstance(): AudioPlayerManager {
            var inst = instance
            if (inst == null) {
                inst = AudioPlayerManager()
                instance = inst
            }
            return inst
        }

        /**
         * An ExoPlayer for local audio files: the app's audio renderers with [effects] ([audioRenderersFactory]), the
         * buffer in one block ([audioLoadControl]) and the extractors of [audioExtractorsFactory]. The main player and
         * the Music Quiz clip player use it. Each player needs its own [effects] instances.
         */
        fun newAudioPlayer(context: Context, effects: List<AudioProcessor>): SimpleExoPlayer {
            val app = context.applicationContext
            return SimpleExoPlayer.Builder(app, audioRenderersFactory(app, effects))
                .setLoadControl(audioLoadControl())
                .setMediaSourceFactory(DefaultMediaSourceFactory(app, audioExtractorsFactory()))
                .build()
        }

        /**
         * The extractors of local files, also for the gapless queue: the FLAC frames go into the buffer, not PCM
         * ([withCoreFlacExtractor]), and an MP3 file with no seek data seeks at a constant bitrate.
         */
        private fun audioExtractorsFactory(): ExtractorsFactory =
            withCoreFlacExtractor(DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true))

        /**
         * The audio renderers of the app's ExoPlayer: 16-bit PCM, the [effects] processors, then a resample to
         * 48 kHz or less (Sonic), and the extension decoders (FLAC, Opus, FFmpeg) first. Each player needs its own
         * [effects] instances. The main player gives its EQ, Crossfeed and Mono Audio processors; a Music Quiz clip none.
         */
        fun audioRenderersFactory(context: Context, effects: List<AudioProcessor>): DefaultRenderersFactory {
            val factory = object : DefaultRenderersFactory(context.applicationContext) {
                override fun buildAudioRenderers(
                    ctx: Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    audioSink: AudioSink,
                    eventHandler: Handler,
                    eventListener: AudioRendererEventListener,
                    out: java.util.ArrayList<com.google.android.exoplayer2.Renderer>
                ) {
                    val procList = ArrayList<AudioProcessor>()
                    try {
                        val ctor = Class.forName("com.google.android.exoplayer2.audio.ToInt16PcmAudioProcessor")
                            .getDeclaredConstructor()
                        ctor.isAccessible = true
                        procList.add(ctor.newInstance() as AudioProcessor)
                    } catch (ignored: Exception) {}

                    val immortalSonic = object : AudioProcessor {
                        private val sonic = SonicAudioProcessor()
                        private var active = false

                        override fun configure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
                            var safeSampleRate = inputAudioFormat.sampleRate
                            if (safeSampleRate > 48000) {
                                safeSampleRate = 48000
                            }
                            sonic.setOutputSampleRateHz(safeSampleRate)
                            val outputFormat = sonic.configure(inputAudioFormat)
                            active = sonic.isActive
                            return outputFormat
                        }

                        override fun isActive(): Boolean = active
                        override fun queueInput(inputBuffer: ByteBuffer) = sonic.queueInput(inputBuffer)
                        override fun queueEndOfStream() = sonic.queueEndOfStream()
                        override fun getOutput(): ByteBuffer = sonic.output
                        override fun isEnded(): Boolean = sonic.isEnded
                        override fun flush() = sonic.flush()
                        override fun reset() = sonic.reset()
                    }

                    procList.addAll(effects)
                    procList.add(immortalSonic)

                    val processors = procList.toTypedArray()
                    val strict16BitCaps = AudioCapabilities(intArrayOf(2), 2)
                    val customSink = DefaultAudioSink(strict16BitCaps, processors)

                    val customSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                        val decoders = mediaCodecSelector.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
                        if (mimeType != null && (mimeType.contains("mp4a") || mimeType.contains("aac") || mimeType.contains("alac"))) {
                            val safeDecoders = ArrayList<MediaCodecInfo>()
                            for (info in decoders) {
                                if (info.name != null && info.name.lowercase(Locale.US).contains("mtk")) {
                                    continue
                                }
                                safeDecoders.add(info)
                            }
                            return@MediaCodecSelector safeDecoders
                        }
                        decoders
                    }

                    super.buildAudioRenderers(
                        ctx,
                        extensionRendererMode,
                        customSelector,
                        enableDecoderFallback,
                        customSink,
                        eventHandler,
                        eventListener,
                        out
                    )
                }
            }
            factory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            return factory
        }

        /** The saved speed of the audiobooks. */
        private const val AUDIOBOOK_SPEED_KEY = "audiobook_speed"

        /** After a USB storage share: the longest wait for the card before the play queue loads again. */
        private const val CARD_WAIT_MS = 60_000L

        /** The most media data that the main player loads before it stops loading: 2 MB. */
        internal const val BUFFER_TARGET_BYTES = 32 * C.DEFAULT_BUFFER_SEGMENT_SIZE

        /**
         * The buffer segments that the main player makes once, at the start: 4 MB. The loader checks the buffer after
         * each 1 MB of the file, so the buffer can go 1 MB past [BUFFER_TARGET_BYTES]: 3 MB at most, in the block.
         * This is true because the buffer holds the data of the file, not decoded PCM ([withCoreFlacExtractor]).
         */
        internal const val BUFFER_BLOCK_SEGMENTS = 64

        /**
         * The buffer of the main player: [BUFFER_TARGET_BYTES] at most, in segments of one block that the player keeps.
         * Android 4.4 (Dalvik) makes each new 64 KB array with a GC_FOR_ALLOC that stops all threads for ~80 ms when
         * its heap has no free run of 64 KB. With the default load control (up to 13 MB of new segments for each track)
         * a FLAC track on the Y2 got 60 to 80 such stops in its first seconds: the audio stopped, and the position stayed
         * at 0:00 or moved slowly. An MP3 file stops at the default 50 s as before (2 MB is 50 s at 320 kbit/s).
         */
        internal fun audioLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE, BUFFER_BLOCK_SEGMENTS))
            .setTargetBufferBytes(BUFFER_TARGET_BYTES)
            .build()

        /**
         * [base] with ExoPlayer's own FLAC extractor in place of the FLAC extension's extractor. The extension's
         * extractor decodes, so the buffer gets PCM, and between two checks of the loader (1 MB of the file) a FLAC
         * file with long digital silence can give many MB. ExoPlayer's extractor gives the FLAC frames, and the
         * extension's LibflacAudioRenderer decodes them into its own 16 output buffers.
         */
        internal fun withCoreFlacExtractor(base: ExtractorsFactory): ExtractorsFactory = object : ExtractorsFactory {
            override fun createExtractors(): Array<Extractor> = withCoreFlacExtractor(base.createExtractors())

            override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
                withCoreFlacExtractor(base.createExtractors(uri, responseHeaders))
        }

        internal fun withCoreFlacExtractor(extractors: Array<Extractor>): Array<Extractor> =
            Array(extractors.size) { i ->
                if (extractors[i] is com.google.android.exoplayer2.ext.flac.FlacExtractor) FlacExtractor() else extractors[i]
            }

        /** [jumpTo] plays only an entry of the queue: [index] in 0 until [queueSize]. */
        internal fun canJumpTo(index: Int, queueSize: Int): Boolean = index in 0 until queueSize

        /**
         * True when [errors] tracks after each other did not play and the queue has no more tracks to try ([queueSize]):
         * then the player stops, in place of a skip to the next track.
         */
        internal fun stopsAfterErrors(errors: Int, queueSize: Int): Boolean = errors >= queueSize

        /** Nothing to add to: no queue, or only a podcast stream (its queue is one file that is not on the card). */
        internal fun queueIsEmpty(queue: List<File>, index: Int): Boolean =
            queue.isEmpty() || index !in queue.indices || queue.singleOrNull()?.absolutePath?.startsWith("/PODCAST_STREAM") == true

        /** What the player does after an error of the track at [index]: see [afterTrackError]. */
        internal enum class TrackErrorAction { NEXT, STOP_AT_END, STOP_ALL_FAILED }

        /**
         * The action after [errors] tracks after each other did not play, the last one at [index] of a queue of
         * [queueSize] tracks, with the Repeat setting [repeatMode] (0 Off, 1 One, 2 All). Only Repeat All goes from
         * the last track to the first one; Repeat Off and One stop there, as at the end of a track.
         */
        internal fun afterTrackError(errors: Int, queueSize: Int, index: Int, repeatMode: Int): TrackErrorAction = when {
            stopsAfterErrors(errors, queueSize) -> TrackErrorAction.STOP_ALL_FAILED
            repeatMode != 2 && index >= queueSize - 1 -> TrackErrorAction.STOP_AT_END
            else -> TrackErrorAction.NEXT
        }

        /**
         * The play queue files are written for a new queue ([stamp] is not [saved]), but not for a queue that the
         * restore loaded without some of its files ([incomplete]): for example the restore ran while the card was
         * not mounted or was shared, and the files keep the full queue. A new queue of the user is written again.
         */
        internal fun shouldWriteQueue(stamp: List<Int>, saved: List<Int>?, incomplete: List<Int>?): Boolean =
            stamp != saved && stamp != incomplete

        /**
         * ExoPlayer's repeat mode for the Repeat setting [pref] (0 Off, 1 One, 2 All). [gapless]: ExoPlayer holds the
         * whole play queue. Otherwise ExoPlayer holds only the current track, and Repeat All must let the track end
         * (STATE_ENDED), so that handleTrackCompletion starts the next track; REPEAT_MODE_ALL would repeat the one track.
         */
        internal fun exoRepeatMode(pref: Int, gapless: Boolean): Int = when (pref) {
            1 -> Player.REPEAT_MODE_ONE
            2 -> if (gapless) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_OFF
        }
    }
}

/**
 * Shuffles [list] in place with [first] moved to the front, so a shuffled run that starts on
 * [first] reaches every other track before the list ends.
 */
internal fun <T> shuffleWithFirst(list: MutableList<T>, first: T) {
    list.remove(first)
    Collections.shuffle(list)
    list.add(0, first)
}

/**
 * Adds the value of the Vorbis comment [comment] ("MOOD=happy" or Picard's "AB:MOOD=Happy") to the moods in tags[12],
 * several moods joined by "; ". AB:MOOD (AcousticBrainz) lists a negative for each mood it does not find ("Not happy"):
 * those are left out, they would fill the Mood list with noise.
 */
internal fun appendMood(tags: Array<Any?>, comment: String) {
    val eq = comment.indexOf("=")
    val mood = comment.substring(eq + 1).trim()
    if (mood.isEmpty() || (comment.startsWith("AB:", ignoreCase = true) && mood.startsWith("not ", ignoreCase = true))) return
    tags[12] = ((tags[12] as? String)?.let { "$it; " } ?: "") + mood
}
