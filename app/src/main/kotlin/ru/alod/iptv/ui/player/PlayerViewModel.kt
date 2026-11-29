package ru.alod.iptv.ui.player

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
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
  private val bufferingTimeoutMillis: Long = DEFAULT_BUFFERING_TIMEOUT_MILLIS,
) : AndroidViewModel(application) {
  private val _uiState = MutableStateFlow(PlayerUiState())
  val uiState: StateFlow<PlayerUiState> = _uiState
  private var exoPlayer: ExoPlayer? = null
  private var bufferingTimeoutJob: Job? = null
  private var isForeground = false
  private var userWantsPlayback = true
  private var isApplyingLifecycleState = false

  private val listener = object : Player.Listener {
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
      if (isForeground && !isApplyingLifecycleState &&
        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
      ) {
        userWantsPlayback = playWhenReady
      }
      if (playWhenReady && isForeground && userWantsPlayback &&
        exoPlayer?.playbackState == Player.STATE_BUFFERING
      ) {
        scheduleBufferingTimeout()
      } else if (!playWhenReady) {
        bufferingTimeoutJob?.cancel()
      }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
      _uiState.value = _uiState.value.copy(isBuffering = playbackState == Player.STATE_BUFFERING)
      if (playbackState == Player.STATE_BUFFERING && isForeground && userWantsPlayback) {
        scheduleBufferingTimeout()
      } else {
        bufferingTimeoutJob?.cancel()
      }
    }

    override fun onPlayerError(error: PlaybackException) {
      bufferingTimeoutJob?.cancel()
      _uiState.value = _uiState.value.copy(
        isLoading = false,
        isBuffering = false,
        error = error.toPlayerError(),
      )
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
    isForeground = true
    if (_uiState.value.error == null && userWantsPlayback) {
      exoPlayer?.setPlayWhenReadyFromLifecycle(true)
      if (exoPlayer?.playbackState == Player.STATE_BUFFERING) scheduleBufferingTimeout()
    }
  }

  fun pause() {
    isForeground = false
    bufferingTimeoutJob?.cancel()
    exoPlayer?.setPlayWhenReadyFromLifecycle(false)
  }

  fun retry() {
    bufferingTimeoutJob?.cancel()
    userWantsPlayback = true
    val player = exoPlayer
    if (player == null) {
      _uiState.value = _uiState.value.copy(error = null, isLoading = true, isBuffering = false)
      viewModelScope.launch { loadChannelWithTimeout() }
      return
    }
    _uiState.value = _uiState.value.copy(error = null, isBuffering = true)
    try {
      player.prepare()
      player.setPlayWhenReadyFromLifecycle(isForeground)
    } catch (_: Exception) {
      showInitializationError()
    }
  }

  private suspend fun createPlayer(channel: Channel) {
    val mediaItem = mediaItemFactory.create(channel.streamUrl)
    exoPlayer?.release()
    val player = ExoPlayer.Builder(getApplication()).build()
    exoPlayer = player
    _uiState.value = PlayerUiState(channel = channel, player = player, isLoading = false, isBuffering = true)
    player.apply {
      setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(C.USAGE_MEDIA)
          .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
          .build(),
        true,
      )
      setHandleAudioBecomingNoisy(true)
      addListener(listener)
      setMediaItem(mediaItem)
      prepare()
      setPlayWhenReadyFromLifecycle(isForeground && userWantsPlayback)
    }
  }

  private fun scheduleBufferingTimeout() {
    bufferingTimeoutJob?.cancel()
    bufferingTimeoutJob = viewModelScope.launch {
      delay(bufferingTimeoutMillis)
      if (isForeground && userWantsPlayback && exoPlayer?.playWhenReady == true &&
        exoPlayer?.playbackState == Player.STATE_BUFFERING && _uiState.value.error == null
      ) {
        exoPlayer?.stop()
        _uiState.value = _uiState.value.copy(isBuffering = false, error = PlayerError.TIMEOUT)
      }
    }
  }

  private fun showInitializationError(error: PlayerError = PlayerError.GENERIC) {
    bufferingTimeoutJob?.cancel()
    exoPlayer?.removeListener(listener)
    exoPlayer?.release()
    exoPlayer = null
    _uiState.value = _uiState.value.copy(
      player = null,
      isLoading = false,
      isBuffering = false,
      error = error,
    )
  }

  private fun ExoPlayer.setPlayWhenReadyFromLifecycle(playWhenReady: Boolean) {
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
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    -> PlayerError.UNSUPPORTED
    else -> PlayerError.GENERIC
  }

  override fun onCleared() {
    bufferingTimeoutJob?.cancel()
    exoPlayer?.removeListener(listener)
    exoPlayer?.release()
    exoPlayer = null
    super.onCleared()
  }

  private companion object {
    const val DEFAULT_BUFFERING_TIMEOUT_MILLIS = 30_000L
  }
}

data class PlayerUiState(
  val channel: Channel? = null,
  val player: Player? = null,
  val isLoading: Boolean = true,
  val isBuffering: Boolean = false,
  val error: PlayerError? = null,
)

enum class PlayerError {
  NETWORK,
  TIMEOUT,
  UNSUPPORTED,
  NOT_FOUND,
  GENERIC,
}
