package ru.alod.iptv.ui.main

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.alod.iptv.domain.model.Channel
import ru.alod.iptv.domain.model.EpgSource
import ru.alod.iptv.domain.model.ImportError
import ru.alod.iptv.domain.model.ImportResult
import ru.alod.iptv.domain.model.Playlist
import ru.alod.iptv.domain.model.PlaylistImportException
import ru.alod.iptv.domain.model.PlaylistSource
import ru.alod.iptv.domain.repository.PlaylistRepository

@OptIn(ExperimentalCoroutinesApi::class)
class MainScreenViewModelTest {
  private val dispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(dispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun uiState_initiallyLoading() = runTest {
    val viewModel = MainScreenViewModel(FakePlaylistRepository(playlists = emptyFlow()))

    assertEquals(MainScreenUiState.Loading, viewModel.uiState.value)
  }

  @Test
  fun channels_areDisplayedAndFiltered() = runTest {
    val repository = FakePlaylistRepository()
    val viewModel = MainScreenViewModel(repository)

    val initial = viewModel.uiState.value as MainScreenUiState.Content
    assertEquals(listOf("News", "Film"), initial.visibleChannels.map(Channel::name))

    viewModel.setQuery("film")
    assertEquals(listOf("Film"), content(viewModel).visibleChannels.map(Channel::name))

    viewModel.setQuery("")
    viewModel.toggleFavorites()
    assertEquals(listOf("News"), content(viewModel).visibleChannels.map(Channel::name))

    viewModel.toggleFavorites()
    viewModel.selectGroup("Movies")
    assertEquals(listOf("Film"), content(viewModel).visibleChannels.map(Channel::name))
  }

  @Test
  fun favorites_clearSelectedGroupFilter() = runTest {
    val viewModel = MainScreenViewModel(FakePlaylistRepository())
    viewModel.selectGroup("Movies")

    viewModel.toggleFavorites()

    val state = content(viewModel)
    assertNull(state.selectedGroup)
    assertEquals(listOf("News"), state.visibleChannels.map(Channel::name))
  }

  @Test
  fun removingLastFavorite_disablesFavoritesFilter() = runTest {
    val viewModel = MainScreenViewModel(FakePlaylistRepository())
    viewModel.toggleFavorites()

    viewModel.setFavorite(content(viewModel).visibleChannels.single())

    val state = content(viewModel)
    assertFalse(state.favoritesOnly)
    assertEquals(listOf("News", "Film"), state.visibleChannels.map(Channel::name))
  }

  @Test
  fun successfulImport_selectsPlaylistAndShowsSkippedCount() = runTest {
    val repository = FakePlaylistRepository()
    val viewModel = MainScreenViewModel(repository)

    viewModel.importUrl("Test", "https://example.com/list.m3u")

    val state = content(viewModel)
    assertEquals(1L, state.selectedPlaylistId)
    assertEquals(2, state.skippedChannels)
    assertFalse(state.isRefreshing)
  }

  @Test
  fun refreshResult_doesNotOverridePlaylistSelectedDuringRefresh() = runTest {
    val repository = FakePlaylistRepository(
      playlists = MutableStateFlow(
        listOf(
          Playlist(1, "First", PlaylistSource.URL, "https://example.com/first.m3u", null, 0, null),
          Playlist(2, "Second", PlaylistSource.URL, "https://example.com/second.m3u", null, 0, null),
        ),
      ),
    )
    val refreshGate = CompletableDeferred<Unit>()
    repository.refreshGate = refreshGate
    val viewModel = MainScreenViewModel(repository)
    viewModel.refresh()
    viewModel.selectPlaylist(2)
    viewModel.selectGroup("Movies")

    refreshGate.complete(Unit)

    val state = content(viewModel)
    assertEquals(2L, state.selectedPlaylistId)
    assertEquals("Movies", state.selectedGroup)
    assertFalse(state.isRefreshing)
  }

  @Test
  fun importWithoutEpg_doesNotShowConfirmation() = runTest {
    val repository = FakePlaylistRepository()
    val viewModel = MainScreenViewModel(repository)

    viewModel.importUrl("Test", "https://example.com/list.m3u")

    assertFalse(content(viewModel).isEpgConfirmationVisible)
    assertEquals(0, repository.epgConfirmationRequests)
  }

  @Test
  fun importWithEpg_waitsForConfirmation() = runTest {
    val repository = FakePlaylistRepository().apply { epgAvailable = true }
    val viewModel = MainScreenViewModel(repository)

    viewModel.importUrl("Test", "https://example.com/list.m3u")

    assertTrue(content(viewModel).isEpgConfirmationVisible)
    assertFalse(repository.importCompleted)

    viewModel.resolveEpgConfirmation(true)

    assertFalse(content(viewModel).isEpgConfirmationVisible)
    assertTrue(repository.importCompleted)
    assertEquals(true, repository.confirmedEpg)
  }

  @Test
  fun failedImport_keepsContentAndExposesError() = runTest {
    val repository = FakePlaylistRepository().apply {
      importError = PlaylistImportException(ImportError.TIMEOUT)
    }
    val viewModel = MainScreenViewModel(repository)

    viewModel.refresh()

    val state = content(viewModel)
    assertEquals(ImportError.TIMEOUT, state.operationError)
    assertEquals(2, state.channels.size)
    assertFalse(state.isRefreshing)
  }

  @Test
  fun failedImport_unknownErrorDoesNotAppearAsNetworkError() = runTest {
    val repository = FakePlaylistRepository().apply {
      importError = IllegalStateException("Database unavailable")
    }
    val viewModel = MainScreenViewModel(repository)

    viewModel.refresh()

    assertEquals(ImportError.GENERIC, content(viewModel).operationError)
  }

  @Test
  fun epgSourceChanges_useSelectedPlaylist() = runTest {
    val repository = FakePlaylistRepository()
    val viewModel = MainScreenViewModel(repository)

    viewModel.addEpgSource("https://example.com/guide.xml")

    assertEquals(1L to "https://example.com/guide.xml", repository.addedEpgSource)
    val source = content(viewModel).selectedPlaylist?.epgSources?.single()
    assertEquals("https://example.com/guide.xml", source?.url)

    viewModel.deleteEpgSource(requireNotNull(source))

    assertEquals(source.id, repository.deletedEpgSourceId)
    assertTrue(content(viewModel).selectedPlaylist?.epgSources?.isEmpty() == true)
  }

  @Test
  fun deletingSelectedPlaylist_usesRepository() = runTest {
    val repository = FakePlaylistRepository()
    val viewModel = MainScreenViewModel(repository)

    viewModel.deleteSelectedPlaylist()

    assertEquals(1L, repository.deletedPlaylistId)
  }

  private fun content(viewModel: MainScreenViewModel) = viewModel.uiState.value as MainScreenUiState.Content
}

private class FakePlaylistRepository(
  playlists: Flow<List<Playlist>>? = null,
) : PlaylistRepository {
  private val playlist = Playlist(1, "Test", PlaylistSource.URL, "https://example.com/list.m3u", null, 2, null)
  private val playlistsFlow = MutableStateFlow(listOf(playlist))
  private val observablePlaylists = playlists ?: playlistsFlow
  private val channelsFlow = MutableStateFlow(
    listOf(
      Channel(1, 1, "one", "News", "https://example.com/news.m3u8", null, "News", null, true),
      Channel(2, 1, "two", "Film", "https://example.com/film.m3u8", null, "Movies", null, false),
    ),
  )
  var importError: Throwable? = null
  var deletedPlaylistId: Long? = null
  var addedEpgSource: Pair<Long, String>? = null
  var deletedEpgSourceId: Long? = null
  var epgAvailable: Boolean = false
  var epgConfirmationRequests: Int = 0
  var confirmedEpg: Boolean? = null
  var importCompleted: Boolean = false
  var refreshGate: CompletableDeferred<Unit>? = null

  override fun observePlaylists(): Flow<List<Playlist>> = observablePlaylists

  override fun observeChannels(playlistId: Long): Flow<List<Channel>> = channelsFlow

  override suspend fun importUrl(
    name: String,
    url: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult = importResult(confirmEpg)

  override suspend fun importFile(
    name: String,
    uri: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult = importResult(confirmEpg)

  override suspend fun refresh(playlistId: Long): ImportResult {
    refreshGate?.await()
    return importResult()
  }

  override suspend fun addEpgSource(playlistId: Long, url: String): ImportResult {
    addedEpgSource = playlistId to url
    playlistsFlow.value = playlistsFlow.value.map { playlist ->
      if (playlist.id == playlistId) {
        playlist.copy(epgSources = playlist.epgSources + EpgSource(10, playlistId, url))
      } else {
        playlist
      }
    }
    return ImportResult(playlistId, 0, 0)
  }

  override suspend fun deleteEpgSource(sourceId: Long): ImportResult {
    deletedEpgSourceId = sourceId
    playlistsFlow.value = playlistsFlow.value.map { playlist ->
      playlist.copy(epgSources = playlist.epgSources.filterNot { it.id == sourceId })
    }
    return ImportResult(1, 0, 0)
  }

  override suspend fun deletePlaylist(playlistId: Long) {
    deletedPlaylistId = playlistId
    playlistsFlow.value = emptyList()
  }

  override suspend fun setFavorite(channelId: Long, isFavorite: Boolean) {
    channelsFlow.value = channelsFlow.value.map {
      if (it.id == channelId) it.copy(isFavorite = isFavorite) else it
    }
  }

  override suspend fun setLastChannel(playlistId: Long, channelId: Long) = Unit

  override suspend fun getChannel(channelId: Long): Channel? = channelsFlow.value.firstOrNull { it.id == channelId }

  private suspend fun importResult(confirmEpg: suspend () -> Boolean = { true }): ImportResult {
    importError?.let { throw it }
    if (epgAvailable) {
      epgConfirmationRequests++
      confirmedEpg = confirmEpg()
    }
    importCompleted = true
    return ImportResult(1, 2, 2)
  }
}
