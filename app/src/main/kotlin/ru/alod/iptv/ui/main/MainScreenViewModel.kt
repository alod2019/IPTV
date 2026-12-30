package ru.alod.iptv.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import ru.alod.iptv.domain.model.Channel
import ru.alod.iptv.domain.model.EpgSource
import ru.alod.iptv.domain.model.ImportError
import ru.alod.iptv.domain.model.ImportResult
import ru.alod.iptv.domain.model.Playlist
import ru.alod.iptv.domain.model.PlaylistImportException
import ru.alod.iptv.domain.repository.PlaylistRepository

class MainScreenViewModel(
  private val repository: PlaylistRepository,
) : ViewModel() {
  private val _uiState = MutableStateFlow<MainScreenUiState>(MainScreenUiState.Loading)
  val uiState: StateFlow<MainScreenUiState> = _uiState
  private var playlistsJob: Job? = null
  private var channelsJob: Job? = null
  private var channelsPlaylistId: Long? = null
  private var epgConfirmation: CompletableDeferred<Boolean>? = null

  init {
    observePlaylists()
  }

  fun retry() {
    channelsPlaylistId = null
    _uiState.value = MainScreenUiState.Loading
    observePlaylists()
  }

  fun selectPlaylist(playlistId: Long) {
    _uiState.value = content().copy(selectedPlaylistId = playlistId, channels = emptyList(), selectedGroup = null)
    observeChannels(playlistId)
  }

  fun setQuery(query: String) {
    _uiState.value = content().copy(query = query)
  }

  fun selectGroup(group: String?) {
    _uiState.value = content().copy(selectedGroup = group)
  }

  fun toggleFavorites() {
    _uiState.value = content().let {
      val favoritesOnly = !it.favoritesOnly
      it.copy(
        favoritesOnly = favoritesOnly,
        selectedGroup = if (favoritesOnly) null else it.selectedGroup,
      )
    }
  }

  fun importUrl(name: String, url: String) = runImport(selectPlaylistOnSuccess = true) {
    repository.importUrl(name, url, ::confirmEpg)
  }

  fun importFile(name: String, uri: String) = runImport(selectPlaylistOnSuccess = true) {
    repository.importFile(name, uri, ::confirmEpg)
  }

  fun resolveEpgConfirmation(useEpg: Boolean) {
    val confirmation = epgConfirmation ?: return
    epgConfirmation = null
    _uiState.value = content().copy(isEpgConfirmationVisible = false)
    confirmation.complete(useEpg)
  }

  private suspend fun confirmEpg(): Boolean {
    val confirmation = CompletableDeferred<Boolean>()
    epgConfirmation = confirmation
    _uiState.value = content().copy(isEpgConfirmationVisible = true)
    return confirmation.await()
  }

  fun refresh() {
    val playlistId = content().selectedPlaylistId ?: return
    runImport { repository.refresh(playlistId) }
  }

  fun addEpgSource(url: String) {
    val playlistId = content().selectedPlaylistId ?: return
    runImport { repository.addEpgSource(playlistId, url) }
  }

  fun deleteEpgSource(source: EpgSource) {
    runImport { repository.deleteEpgSource(source.id) }
  }

  fun deleteSelectedPlaylist() {
    val playlistId = content().selectedPlaylistId ?: return
    viewModelScope.launch {
      runCatching { repository.deletePlaylist(playlistId) }
        .onFailure { _uiState.value = content().copy(operationError = it.toImportError()) }
    }
  }

  fun setFavorite(channel: Channel) {
    viewModelScope.launch {
      runCatching { repository.setFavorite(channel.id, !channel.isFavorite) }
        .onFailure { _uiState.value = content().copy(operationError = it.toImportError()) }
    }
  }

  fun selectChannel(channel: Channel) {
    viewModelScope.launch {
      runCatching { repository.setLastChannel(channel.playlistId, channel.id) }.getOrDefault(Unit)
    }
  }

  fun dismissError() {
    _uiState.value = content().copy(operationError = null)
  }

  fun dismissImportMessage() {
    _uiState.value = content().copy(skippedChannels = null, epgError = false)
  }

  private fun observePlaylists() {
    playlistsJob?.cancel()
    playlistsJob = viewModelScope.launch {
      repository.observePlaylists()
        .catch { _uiState.value = MainScreenUiState.Error(it.toImportError()) }
        .collect { playlists ->
          val content = content()
          val selectedId = content.selectedPlaylistId
            ?.takeIf { id -> playlists.any { it.id == id } }
            ?: playlists.firstOrNull()?.id
          _uiState.value = content.copy(playlists = playlists, selectedPlaylistId = selectedId)
          if (selectedId != content.selectedPlaylistId || selectedId != channelsPlaylistId) {
            observeChannels(selectedId)
          }
        }
    }
  }

  private fun runImport(
    selectPlaylistOnSuccess: Boolean = false,
    import: suspend () -> ImportResult,
  ) {
    if (content().isRefreshing) return
    _uiState.value = content().copy(isRefreshing = true, operationError = null)
    viewModelScope.launch {
      runCatching { import() }
        .onSuccess { result ->
          val current = content()
          _uiState.value = current.copy(
            isRefreshing = false,
            selectedPlaylistId = if (selectPlaylistOnSuccess) result.playlistId else current.selectedPlaylistId,
            skippedChannels = result.skippedChannels.takeIf { it > 0 },
            epgError = result.epgError,
          )
          if (selectPlaylistOnSuccess) observeChannels(result.playlistId)
        }
        .onFailure {
          _uiState.value = content().copy(isRefreshing = false, operationError = it.toImportError())
        }
    }
  }

  private fun observeChannels(playlistId: Long?) {
    channelsJob?.cancel()
    channelsPlaylistId = playlistId
    if (playlistId == null) {
      _uiState.value = content().copy(channels = emptyList())
      return
    }
    channelsJob = viewModelScope.launch {
      repository.observeChannels(playlistId)
        .catch { _uiState.value = content().copy(operationError = it.toImportError()) }
        .collect { channels ->
          val current = content()
          _uiState.value = current.copy(
            channels = channels,
            favoritesOnly = current.favoritesOnly && channels.any(Channel::isFavorite),
          )
        }
    }
  }

  private fun content(): MainScreenUiState.Content = when (val state = _uiState.value) {
    is MainScreenUiState.Content -> state
    else -> MainScreenUiState.Content()
  }

  private fun Throwable.toImportError(): ImportError =
    (this as? PlaylistImportException)?.error ?: ImportError.GENERIC
}

private suspend fun <T> runCatching(block: suspend () -> T): Result<T> = try {
  Result.success(block())
} catch (exception: CancellationException) {
  throw exception
} catch (exception: Exception) {
  Result.failure(exception)
}

sealed interface MainScreenUiState {
  data object Loading : MainScreenUiState

  data class Error(val error: ImportError) : MainScreenUiState

  data class Content(
    val playlists: List<Playlist> = emptyList(),
    val selectedPlaylistId: Long? = null,
    val channels: List<Channel> = emptyList(),
    val query: String = "",
    val selectedGroup: String? = null,
    val favoritesOnly: Boolean = false,
    val isRefreshing: Boolean = false,
    val operationError: ImportError? = null,
    val skippedChannels: Int? = null,
    val epgError: Boolean = false,
    val isEpgConfirmationVisible: Boolean = false,
  ) : MainScreenUiState {
    val selectedPlaylist: Playlist? get() = playlists.firstOrNull { it.id == selectedPlaylistId }
    val groups: List<String> get() = channels.mapNotNull { it.groupName }.distinct().sorted()
    val visibleChannels: List<Channel>
      get() = channels.filter { channel ->
        (!favoritesOnly || channel.isFavorite) &&
          (selectedGroup == null || channel.groupName == selectedGroup) &&
          (query.isBlank() || channel.name.contains(query.trim(), ignoreCase = true))
      }
  }
}
