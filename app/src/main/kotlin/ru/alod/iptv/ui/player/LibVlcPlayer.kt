package ru.alod.iptv.ui.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import ru.alod.iptv.R

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class LibVlcPlayer(
  context: Context,
  userAgent: String? = null,
) : SimpleBasePlayer(Looper.getMainLooper()) {
  private val libVlc = LibVLC(
    context,
    arrayListOf(
      "--no-video-title-show",
      "--network-caching=1000",
      "--quiet",
    ),
  )
  private val mediaPlayer = MediaPlayer(libVlc)
  private val nativeExecutor = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
  private val fontCacheReady = SettableFuture.create<Boolean>()
  private val mainHandler = Handler(Looper.getMainLooper())
  private val mainExecutor = Executor { command -> mainHandler.post(command) }
  private var state = State.Builder()
    .setAvailableCommands(COMMANDS)
    .setContentPositionMs(0)
    .setBufferedPosition(0)
    .build()
  private var mediaItem: MediaItem? = null
  private var currentTracks = Tracks.EMPTY
  private var mediaGeneration = 0L
  private var videoLayout: VLCVideoLayout? = null
  private var durationMs = C.TIME_UNSET
  private var lastPositionMs = 0L
  private var pendingSeekPositionMs = C.TIME_UNSET
  private var isSeekable = false
  private var isPrepared = false
  private var hasVideoOutput = false
  private var firstFrameReported = false
  private var released = false

  init {
    if (!userAgent.isNullOrBlank()) {
      libVlc.setUserAgent(context.getString(R.string.app_name), userAgent)
    }
    mediaPlayer.setEventListener(::onMediaPlayerEvent)
    nativeExecutor.execute {
      try {
        libVlc.buildFontCache()
      } catch (_: Exception) {
      } catch (_: LinkageError) {
      }
      fontCacheReady.set(true)
    }
  }

  override fun getState(): State = state

  override fun handleSetMediaItems(
    mediaItems: MutableList<MediaItem>,
    startIndex: Int,
    startPositionMs: Long,
  ): ListenableFuture<*> {
    if (mediaItems.size != 1) return Futures.immediateVoidFuture()
    stopMedia()
    mediaItem = mediaItems.single()
    currentTracks = Tracks.EMPTY
    durationMs = C.TIME_UNSET
    lastPositionMs = if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs
    pendingSeekPositionMs = startPositionMs
    isSeekable = false
    hasVideoOutput = false
    firstFrameReported = false
    state = State.Builder()
      .setAvailableCommands(COMMANDS)
      .setPlayWhenReady(state.playWhenReady, state.playWhenReadyChangeReason)
      .setPlaybackState(Player.STATE_IDLE)
      .setPlaylist(listOf(mediaItemData()))
      .setContentPositionMs(lastPositionMs)
      .setBufferedPosition(lastPositionMs)
      .build()
    return Futures.immediateVoidFuture()
  }

  override fun handlePrepare(): ListenableFuture<*> {
    if (isPrepared && state.playbackState != Player.STATE_IDLE && state.playbackState != Player.STATE_ENDED) {
      return Futures.immediateVoidFuture()
    }
    val item = mediaItem ?: return Futures.immediateVoidFuture()
    val uri = item.localConfiguration?.uri
    if (uri == null) {
      showError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
      return Futures.immediateVoidFuture()
    }
    isPrepared = true
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_BUFFERING)
      .setPlayerError(null)
      .setIsLoading(true)
      .build()
    val generation = mediaGeneration
    return runAfterFontCache {
      if (!released && generation == mediaGeneration) prepareMedia(uri)
    }
  }

  private fun prepareMedia(uri: Uri) {
    val media = Media(libVlc, uri).apply {
      setHWDecoderEnabled(true, false)
    }
    mediaPlayer.media = media
    media.release()
    if (state.playWhenReady) mediaPlayer.play()
  }

  private fun runAfterFontCache(block: () -> Unit): ListenableFuture<*> {
    if (fontCacheReady.isDone) {
      block()
      return Futures.immediateVoidFuture()
    }
    return Futures.transform(fontCacheReady, { _: Boolean ->
      block()
      null
    }, mainExecutor)
  }

  override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
    state = state.buildUpon()
      .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
      .build()
    if (playWhenReady && !isPrepared && mediaItem != null && state.playerError == null) {
      handlePrepare()
    } else if (isPrepared) {
      if (playWhenReady) {
        mediaPlayer.play()
      } else {
        mediaPlayer.pause()
      }
    }
    return Futures.immediateVoidFuture()
  }

  override fun handleStop(): ListenableFuture<*> {
    val position = currentPositionMs()
    stopMedia()
    pendingSeekPositionMs = if (durationMs > 0) position else C.TIME_UNSET
    lastPositionMs = position
    hasVideoOutput = false
    firstFrameReported = false
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_IDLE)
      .setIsLoading(false)
      .setVideoSize(VideoSize.UNKNOWN)
      .setContentPositionMs(position)
      .setBufferedPosition(position)
      .build()
    currentTracks = Tracks.EMPTY
    refreshPlaylist()
    return Futures.immediateVoidFuture()
  }

  override fun handleSeek(
    mediaItemIndex: Int,
    positionMs: Long,
    seekCommand: Int,
  ): ListenableFuture<*> {
    if (positionMs == C.TIME_UNSET) return Futures.immediateVoidFuture()
    if (mediaItemIndex == C.INDEX_UNSET || mediaItemIndex == 0) {
      val canSeek = isSeekable && (seekCommand != Player.COMMAND_SEEK_TO_DEFAULT_POSITION || durationMs > 0)
      if (canSeek) {
        val duration = durationMs
        val seekPosition = if (duration > 0) positionMs.coerceIn(0, duration) else positionMs.coerceAtLeast(0)
        if (isPrepared) {
          mediaPlayer.time = seekPosition
          pendingSeekPositionMs = C.TIME_UNSET
        } else {
          pendingSeekPositionMs = seekPosition
        }
        lastPositionMs = seekPosition
        state = state.buildUpon()
          .setContentPositionMs(seekPosition)
          .setBufferedPosition(seekPosition)
          .build()
      }
    }
    return Futures.immediateVoidFuture()
  }

  override fun handleSetTrackSelectionParameters(
    parameters: TrackSelectionParameters,
  ): ListenableFuture<*> {
    val trackId = parameters.selectedAudioTrackId()
    if (trackId != null) mediaPlayer.setAudioTrack(trackId)
    state = state.buildUpon().setTrackSelectionParameters(parameters).build()
    refreshAudioTracks()
    return Futures.immediateVoidFuture()
  }

  override fun handleSetVolume(volume: Float, volumeOperationType: Int): ListenableFuture<*> {
    mediaPlayer.setVolume((volume * 100).roundToInt())
    state = state.buildUpon().setVolume(volume).build()
    return Futures.immediateVoidFuture()
  }

  fun attachVideoLayout(layout: VLCVideoLayout) {
    if (released || videoLayout === layout) return
    mediaPlayer.detachViews()
    videoLayout = layout
    mediaPlayer.attachViews(layout, null, true, false)
  }

  fun setResizeMode(resizeMode: Int) {
    mediaPlayer.setVideoScale(
      if (resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FILL) {
        MediaPlayer.ScaleType.SURFACE_FILL
      } else {
        MediaPlayer.ScaleType.SURFACE_BEST_FIT
      },
    )
  }

  fun detachVideoLayout(layout: VLCVideoLayout) {
    if (videoLayout !== layout) return
    mediaPlayer.detachViews()
    videoLayout = null
  }

  override fun handleRelease(): ListenableFuture<*> {
    released = true
    mediaGeneration++
    isPrepared = false
    mediaPlayer.setEventListener(null)
    val releaseFuture = nativeExecutor.submit(Runnable(::releaseNative))
    nativeExecutor.shutdown()
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_IDLE)
      .setIsLoading(false)
      .build()
    return releaseFuture
  }

  private fun releaseNative() {
    mediaPlayer.stop()
    mediaPlayer.detachViews()
    videoLayout = null
    mediaPlayer.release()
    libVlc.release()
  }

  private fun stopMedia() {
    mediaGeneration++
    isPrepared = false
    mediaPlayer.stop()
  }

  private fun onMediaPlayerEvent(event: MediaPlayer.Event) {
    if (released) return
    when (event.type) {
      MediaPlayer.Event.Opening -> updatePlaybackState(Player.STATE_BUFFERING, isLoading = true)
      MediaPlayer.Event.Buffering -> {
        val playbackState = if (event.buffering >= 100f) Player.STATE_READY else Player.STATE_BUFFERING
        updatePlaybackState(playbackState, isLoading = playbackState == Player.STATE_BUFFERING)
      }
      MediaPlayer.Event.Playing -> {
        if (!isPrepared) return
        updateMediaInfo()
        applyPendingSeek()
        updatePlaybackState(Player.STATE_READY, isLoading = false)
        if (!state.playWhenReady) mediaPlayer.pause()
      }
      MediaPlayer.Event.Paused -> updatePlaybackState(Player.STATE_READY, isLoading = false)
      MediaPlayer.Event.TimeChanged -> {
        updateVideoSize()
        reportFirstFrameIfPossible()
        lastPositionMs = event.timeChanged.coerceAtLeast(0)
        state = state.buildUpon()
          .setContentPositionMs(lastPositionMs)
          .setBufferedPosition(lastPositionMs)
          .build()
        invalidateState()
      }
      MediaPlayer.Event.LengthChanged -> {
        durationMs = if (event.lengthChanged > 0) event.lengthChanged else C.TIME_UNSET
        refreshPlaylist()
      }
      MediaPlayer.Event.SeekableChanged -> {
        isSeekable = event.seekable
        refreshPlaylist()
      }
      MediaPlayer.Event.EndReached -> {
        isPrepared = false
        lastPositionMs = if (durationMs > 0) durationMs else lastPositionMs
        state = state.buildUpon()
          .setPlaybackState(Player.STATE_ENDED)
          .setIsLoading(false)
          .setContentPositionMs(lastPositionMs)
          .setBufferedPosition(lastPositionMs)
          .build()
        invalidateState()
      }
      MediaPlayer.Event.EncounteredError -> {
        isPrepared = false
        showError(PlaybackException.ERROR_CODE_UNSPECIFIED)
      }
      MediaPlayer.Event.Vout -> {
        hasVideoOutput = event.voutCount > 0
        if (!hasVideoOutput) firstFrameReported = false
        if (hasVideoOutput) updatePlaybackState(Player.STATE_READY, isLoading = false)
        updateVideoSize()
        reportFirstFrameIfPossible()
      }
      MediaPlayer.Event.ESAdded,
      MediaPlayer.Event.ESDeleted,
      MediaPlayer.Event.ESSelected,
      -> refreshAudioTracks()
    }
  }

  private fun updatePlaybackState(playbackState: Int, isLoading: Boolean) {
    if (!isPrepared || state.playerError != null) return
    updatePositionFromPlayer()
    state = state.buildUpon()
      .setPlaybackState(playbackState)
      .setIsLoading(isLoading)
      .build()
    invalidateState()
  }

  private fun updateMediaInfo() {
    val length = mediaPlayer.length
    durationMs = if (length > 0) length else C.TIME_UNSET
    isSeekable = mediaPlayer.isSeekable
    refreshAudioTracks()
    updateVideoSize()
  }

  private fun refreshAudioTracks() {
    val audioTracks = mediaPlayer.audioTracks.orEmpty().filter { it.id >= 0 }
    val requestedTrackId = state.trackSelectionParameters.selectedAudioTrackId()
    if (requestedTrackId != null && mediaPlayer.audioTrack != requestedTrackId &&
      audioTracks.any { it.id == requestedTrackId }
    ) {
      mediaPlayer.setAudioTrack(requestedTrackId)
    }
    currentTracks = if (audioTracks.isEmpty()) {
      Tracks.EMPTY
    } else {
      val selectedTrackId = mediaPlayer.audioTrack
      val formats = audioTracks.map { track ->
        Format.Builder()
          .setId(track.id.toString())
          .setSampleMimeType("audio/unknown")
          .setLabel(track.name)
          .build()
      }
      Tracks(
        listOf(
          Tracks.Group(
            TrackGroup(*formats.toTypedArray()),
            false,
            IntArray(formats.size) { C.FORMAT_HANDLED },
            BooleanArray(formats.size) { audioTracks[it].id == selectedTrackId },
          ),
        ),
      )
    }
    refreshPlaylist()
  }

  private fun TrackSelectionParameters.selectedAudioTrackId(): Int? {
    val audioOverride = overrides.values.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }
    val trackIndex = audioOverride?.trackIndices?.firstOrNull()
    return trackIndex?.let { audioOverride.mediaTrackGroup.getFormat(it).id?.toIntOrNull() }
  }

  private fun refreshPlaylist() {
    if (mediaItem == null) return
    state = state.buildUpon().setPlaylist(listOf(mediaItemData())).build()
    invalidateState()
  }

  private fun mediaItemData(): SimpleBasePlayer.MediaItemData {
    val isLive = durationMs == C.TIME_UNSET
    return SimpleBasePlayer.MediaItemData.Builder(STREAM_UID)
      .setMediaItem(requireNotNull(mediaItem))
      .setTracks(currentTracks)
      .setDurationUs(if (durationMs > 0) durationMs * 1000 else C.TIME_UNSET)
      .setIsDynamic(isLive)
      .setIsSeekable(isSeekable)
      .setLiveConfiguration(if (isLive) MediaItem.LiveConfiguration.Builder().build() else null)
      .build()
  }

  private fun applyPendingSeek() {
    val position = pendingSeekPositionMs
    if (position == C.TIME_UNSET || !isSeekable || durationMs <= 0) return
    val seekPosition = position.coerceIn(0, durationMs)
    mediaPlayer.time = seekPosition
    lastPositionMs = seekPosition
    pendingSeekPositionMs = C.TIME_UNSET
    state = state.buildUpon()
      .setContentPositionMs(seekPosition)
      .setBufferedPosition(seekPosition)
      .build()
  }

  private fun updatePositionFromPlayer() {
    lastPositionMs = currentPositionMs()
    state = state.buildUpon()
      .setContentPositionMs(lastPositionMs)
      .setBufferedPosition(lastPositionMs)
      .build()
  }

  private fun currentPositionMs(): Long {
    if (released || !isPrepared) return lastPositionMs
    return mediaPlayer.time.takeIf { it >= 0 } ?: lastPositionMs
  }

  private fun updateVideoSize() {
    if (!isPrepared) return
    val track = mediaPlayer.currentVideoTrack ?: return
    if (track.width <= 0 || track.height <= 0) return
    val pixelRatio = if (track.sarNum > 0 && track.sarDen > 0) {
      track.sarNum.toFloat() / track.sarDen.toFloat()
    } else {
      1f
    }
    state = state.buildUpon()
      .setVideoSize(VideoSize(track.width, track.height, pixelRatio))
      .build()
  }

  private fun reportFirstFrameIfPossible() {
    if (!hasVideoOutput || firstFrameReported) return
    firstFrameReported = true
    state = state.buildUpon().setNewlyRenderedFirstFrame(true).build()
    invalidateState()
    state = state.buildUpon().setNewlyRenderedFirstFrame(false).build()
  }

  private fun showError(errorCode: Int) {
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_IDLE)
      .setIsLoading(false)
      .setPlayerError(PlaybackException("libVLC playback error", null, errorCode))
      .build()
    invalidateState()
  }

  private fun State.Builder.setBufferedPosition(positionMs: Long): State.Builder =
    setContentBufferedPositionMs(PositionSupplier.getConstant(positionMs))

  private companion object {
    const val STREAM_UID = "libvlc-stream"
    val COMMANDS: Player.Commands = Player.Commands.Builder()
      .addAll(
        Player.COMMAND_PLAY_PAUSE,
        Player.COMMAND_PREPARE,
        Player.COMMAND_STOP,
        Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
        Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD,
        Player.COMMAND_SET_MEDIA_ITEM,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
        Player.COMMAND_GET_TIMELINE,
        Player.COMMAND_SET_VOLUME,
        Player.COMMAND_GET_TRACKS,
        Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
        Player.COMMAND_RELEASE,
      )
      .build()
  }
}
