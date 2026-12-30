package ru.alod.iptv.ui.player

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import ru.alod.iptv.domain.model.Channel
import ru.alod.iptv.domain.repository.PlaylistRepository

class PlayerViewModel(
  application: Application,
  private val repository: PlaylistRepository,
  private val channelId: Long,
  private val mediaItemFactory: StreamMediaItemFactory,
  private val mediaSourceFactory: MediaSource.Factory? = null,
  private val nativePlayerFactory: () -> Player = {
    val builder = ExoPlayer.Builder(application)
    mediaSourceFactory?.let(builder::setMediaSourceFactory)
    builder.build()
  },
  private val libVlcPlayerFactory: () -> Player = { LibVlcPlayer(application) },
  private val bufferingTimeoutMillis: Long = DEFAULT_BUFFERING_TIMEOUT_MILLIS,
  private val backgroundStopDelayMillis: Long = DEFAULT_BACKGROUND_STOP_DELAY_MILLIS,
) : AndroidViewModel(application) {
  private val _uiState = MutableStateFlow(PlayerUiState())
  val uiState: StateFlow<PlayerUiState> = _uiState
  private var player: Player? = null
  private var currentMediaItem: MediaItem? = null
  private var isUsingLibVlc = false
  private var bufferingTimeoutJob: Job? = null
  private var backgroundStopJob: Job? = null
  private var isForeground = false
  private var userWantsPlayback = true
  private var isApplyingLifecycleState = false
  private var hasBeenInBackground = false
  private var returnToLiveWhenReady = false
  private var isRecoveringBehindLiveWindow = false
  private var isAudioFocusLost = false

  private val listener = object : Player.Listener {
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
      if (playWhenReady) {
        isAudioFocusLost = false
      } else if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) {
        isAudioFocusLost = true
      }
      if (isForeground && !isApplyingLifecycleState &&
        (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
          reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)
      ) {
        userWantsPlayback = playWhenReady
      }
      _uiState.value = _uiState.value.copy(
        isBuffering = playWhenReady && player?.playbackState == Player.STATE_BUFFERING,
        isPlaybackRequested = playWhenReady,
      )
      if (playWhenReady && isForeground && userWantsPlayback && !isAudioFocusLost &&
        player?.playbackState == Player.STATE_BUFFERING
      ) {
        scheduleBufferingTimeout()
      } else if (!playWhenReady) {
        bufferingTimeoutJob?.cancel()
      }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
      if (playbackState == Player.STATE_READY) {
        isRecoveringBehindLiveWindow = false
        player?.let(::seekToLiveIfPossible)
      }
      _uiState.value = _uiState.value.copy(
        isBuffering = playbackState == Player.STATE_BUFFERING && player?.playWhenReady == true,
        isPlaybackRequested = player?.playWhenReady == true,
        error = if (playbackState == Player.STATE_BUFFERING || playbackState == Player.STATE_READY) {
          null
        } else {
          _uiState.value.error
        },
      )
      if (playbackState == Player.STATE_BUFFERING && isForeground && userWantsPlayback && !isAudioFocusLost) {
        scheduleBufferingTimeout()
      } else {
        bufferingTimeoutJob?.cancel()
      }
    }

    override fun onTracksChanged(tracks: Tracks) {
      _uiState.value = _uiState.value.copy(audioTracks = tracks.toAudioTrackOptions())
      val hasUnsupportedTracks = tracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_VIDEO) ||
        tracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_AUDIO)
      if (!isUsingLibVlc && hasUnsupportedTracks) {
        startLibVlc()
      }
    }

    override fun onPlayerError(error: PlaybackException) {
      bufferingTimeoutJob?.cancel()
      if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW &&
        !isRecoveringBehindLiveWindow
      ) {
        recoverFromBehindLiveWindow()
      } else if (!startLibVlcOnUnsupportedError(error)) {
        isRecoveringBehindLiveWindow = false
        _uiState.value = _uiState.value.copy(
          isLoading = false,
          isBuffering = false,
          error = error.toPlayerError(),
        )
      }
    }
  }

  init {
    viewModelScope.launch { loadChannelWithTimeout() }
  }

  private suspend fun loadChannelWithTimeout() {
    try {
      withTimeout(bufferingTimeoutMillis) { loadChannel() }
    } catch (_: TimeoutCancellationException) {
      showInitializationError(PlayerError.TIMEOUT)
    }
  }

  private suspend fun loadChannel() {
    try {
      val channel = repository.getChannel(channelId)
      if (channel == null) {
        _uiState.value = PlayerUiState(isLoading = false, error = PlayerError.NOT_FOUND)
      } else {
        createPlayer(channel)
      }
    } catch (exception: CancellationException) {
      throw exception
    } catch (_: Exception) {
      showInitializationError()
    }
  }

  fun resume() {
    returnToLiveWhenReady = returnToLiveWhenReady || hasBeenInBackground
    hasBeenInBackground = false
    isForeground = true
    backgroundStopJob?.cancel()
    val player = player
    if (_uiState.value.error == null) {
      player?.let(::seekToLiveIfPossible)
      if (userWantsPlayback && !isAudioFocusLost) {
        if (player?.playbackState == Player.STATE_IDLE) player.prepare()
        player?.setPlayWhenReadyFromLifecycle(true)
        if (player?.playbackState == Player.STATE_BUFFERING) scheduleBufferingTimeout()
      }
    }
  }

  fun pause() {
    isForeground = false
    hasBeenInBackground = true
    bufferingTimeoutJob?.cancel()
    player?.setPlayWhenReadyFromLifecycle(false)
    scheduleBackgroundStop()
  }

  fun selectAudioTrack(track: AudioTrackOption) {
    val player = player ?: return
    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
      .setOverrideForType(TrackSelectionOverride(track.mediaTrackGroup, track.trackIndices))
      .build()
  }

  fun retry() {
    if (_uiState.value.error == null) return
    bufferingTimeoutJob?.cancel()
    backgroundStopJob?.cancel()
    userWantsPlayback = true
    isAudioFocusLost = false
    returnToLiveWhenReady = false
    isRecoveringBehindLiveWindow = false
    currentMediaItem = null
    releasePlayer()
    _uiState.value = _uiState.value.copy(
      player = null,
      error = null,
      isLoading = true,
      isBuffering = false,
      isPlaybackRequested = false,
    )
    viewModelScope.launch { loadChannelWithTimeout() }
  }

  private suspend fun createPlayer(channel: Channel) {
    val mediaItem = mediaItemFactory.create(channel.streamUrl)
    currentMediaItem = mediaItem
    startPlayer(channel, mediaItem, nativePlayerFactory(), useLibVlc = false)
  }

  private fun startLibVlcOnUnsupportedError(error: PlaybackException): Boolean {
    if (!error.errorCode.isLibVlcFallbackError()) return false
    return startLibVlc()
  }

  private fun startLibVlc(): Boolean {
    if (isUsingLibVlc) return false
    val channel = _uiState.value.channel ?: return false
    val mediaItem = currentMediaItem ?: return false
    val libVlcPlayer = try {
      libVlcPlayerFactory()
    } catch (_: Exception) {
      null
    } catch (_: LinkageError) {
      null
    }
    if (libVlcPlayer == null) {
      showInitializationError(PlayerError.UNSUPPORTED)
      return true
    }
    return try {
      startPlayer(channel, mediaItem, libVlcPlayer, useLibVlc = true)
      true
    } catch (_: Exception) {
      showInitializationError(PlayerError.UNSUPPORTED)
      true
    } catch (_: LinkageError) {
      showInitializationError(PlayerError.UNSUPPORTED)
      true
    }
  }

  private fun startPlayer(
    channel: Channel,
    mediaItem: MediaItem,
    player: Player,
    useLibVlc: Boolean,
  ) {
    releasePlayer()
    this.player = player
    isUsingLibVlc = useLibVlc
    isRecoveringBehindLiveWindow = false
    isAudioFocusLost = false
    _uiState.value = PlayerUiState(
      channel = channel,
      player = player,
      isLoading = false,
      isBuffering = true,
      isPlaybackRequested = isForeground && userWantsPlayback,
    )
    player.apply {
      setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(C.USAGE_MEDIA)
          .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
          .build(),
        true,
      )
      (this as? ExoPlayer)?.setHandleAudioBecomingNoisy(true)
      addListener(listener)
      setMediaItem(mediaItem)
      prepare()
      setPlayWhenReadyFromLifecycle(isForeground && userWantsPlayback)
    }
    if (!isForeground) scheduleBackgroundStop()
  }

  private fun recoverFromBehindLiveWindow() {
    val player = player ?: return
    isRecoveringBehindLiveWindow = true
    returnToLiveWhenReady = false
    try {
      player.seekToDefaultPosition()
      player.prepare()
      player.setPlayWhenReadyFromLifecycle(isForeground && userWantsPlayback && !isAudioFocusLost)
      if (!isForeground) scheduleBackgroundStop()
    } catch (_: Exception) {
      showInitializationError()
    }
  }

  private fun seekToLiveIfPossible(player: Player) {
    if (!returnToLiveWhenReady || player.currentTimeline.isEmpty) return
    returnToLiveWhenReady = false
    if (player.isCurrentMediaItemLive) player.seekToDefaultPosition()
  }

  private fun scheduleBackgroundStop() {
    backgroundStopJob?.cancel()
    backgroundStopJob = viewModelScope.launch {
      delay(backgroundStopDelayMillis)
      if (!isForeground) {
        returnToLiveWhenReady = true
        player?.stop()
        _uiState.value = _uiState.value.copy(isBuffering = false)
      }
    }
  }

  private fun scheduleBufferingTimeout() {
    bufferingTimeoutJob?.cancel()
    bufferingTimeoutJob = viewModelScope.launch {
      delay(bufferingTimeoutMillis)
      if (isForeground && userWantsPlayback && !isAudioFocusLost && player?.playWhenReady == true &&
        player?.playbackState == Player.STATE_BUFFERING && _uiState.value.error == null
      ) {
        player?.stop()
        _uiState.value = _uiState.value.copy(isBuffering = false, error = PlayerError.TIMEOUT)
      }
    }
  }

  private fun releasePlayer() {
    player?.removeListener(listener)
    player?.release()
    player = null
    isUsingLibVlc = false
  }

  private fun showInitializationError(error: PlayerError = PlayerError.GENERIC) {
    bufferingTimeoutJob?.cancel()
    backgroundStopJob?.cancel()
    currentMediaItem = null
    releasePlayer()
    _uiState.value = _uiState.value.copy(
      player = null,
      isLoading = false,
      isBuffering = false,
      isPlaybackRequested = false,
      error = error,
    )
  }

  private fun Player.setPlayWhenReadyFromLifecycle(playWhenReady: Boolean) {
    isApplyingLifecycleState = true
    try {
      this.playWhenReady = playWhenReady
    } finally {
      isApplyingLifecycleState = false
    }
  }

  private fun PlaybackException.toPlayerError(): PlayerError = when (errorCode) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
    -> PlayerError.NETWORK
    PlaybackException.ERROR_CODE_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    -> PlayerError.TIMEOUT
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    -> PlayerError.UNSUPPORTED
    else -> PlayerError.GENERIC
  }

  override fun onCleared() {
    bufferingTimeoutJob?.cancel()
    backgroundStopJob?.cancel()
    releasePlayer()
  }

  private companion object {
    const val DEFAULT_BUFFERING_TIMEOUT_MILLIS = 30_000L
    const val DEFAULT_BACKGROUND_STOP_DELAY_MILLIS = 5_000L
  }
}

data class PlayerUiState(
  val channel: Channel? = null,
  val player: Player? = null,
  val audioTracks: List<AudioTrackOption> = emptyList(),
  val isLoading: Boolean = true,
  val isBuffering: Boolean = false,
  val isPlaybackRequested: Boolean = false,
  val error: PlayerError? = null,
)

data class AudioTrackOption(
  val mediaTrackGroup: TrackGroup,
  val trackIndices: List<Int>,
  val number: Int,
  val label: String?,
  val isSelected: Boolean,
)

enum class PlayerError {
  NETWORK,
  TIMEOUT,
  UNSUPPORTED,
  NOT_FOUND,
  GENERIC,
}

internal fun Tracks.toAudioTrackOptions(): List<AudioTrackOption> {
  var trackNumber = 0
  return groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { group ->
    val supportedIndices = (0 until group.length).filter(group::isTrackSupported)
    when {
      supportedIndices.isEmpty() -> emptyList()
      group.isAdaptiveSupported -> {
        trackNumber++
        val label = supportedIndices.asSequence()
          .map(group::getTrackFormat)
          .mapNotNull { format ->
            format.label?.takeIf(String::isNotBlank) ?: format.language?.takeIf(String::isNotBlank)
          }
          .firstOrNull()
        listOf(
          AudioTrackOption(
            mediaTrackGroup = group.mediaTrackGroup,
            trackIndices = supportedIndices,
            number = trackNumber,
            label = label,
            isSelected = supportedIndices.any(group::isTrackSelected),
          ),
        )
      }
      else -> supportedIndices.map { trackIndex ->
        val format = group.getTrackFormat(trackIndex)
        trackNumber++
        AudioTrackOption(
          mediaTrackGroup = group.mediaTrackGroup,
          trackIndices = listOf(trackIndex),
          number = trackNumber,
          label = format.label?.takeIf(String::isNotBlank)
            ?: format.language?.takeIf(String::isNotBlank),
          isSelected = group.isTrackSelected(trackIndex),
        )
      }
    }
  }
}

internal fun Tracks.hasOnlyUnsupportedTracks(trackType: Int): Boolean {
  val typedGroups = groups.filter { it.type == trackType }
  return typedGroups.isNotEmpty() && typedGroups.none { it.isSupported }
}

internal fun Int.isLibVlcFallbackError(): Boolean = when (this) {
  PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
  PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
  PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
  PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
  PlaybackException.ERROR_CODE_DECODING_FAILED,
  PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
  PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
  -> true
  else -> false
}
