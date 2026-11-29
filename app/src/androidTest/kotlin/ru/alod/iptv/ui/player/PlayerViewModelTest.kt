package ru.alod.iptv.ui.player

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.alod.iptv.domain.model.Channel
import ru.alod.iptv.domain.model.ImportResult
import ru.alod.iptv.domain.model.Playlist
import ru.alod.iptv.domain.repository.PlaylistRepository

@RunWith(AndroidJUnit4::class)
class PlayerViewModelTest {
  private lateinit var server: MockWebServer
  private var viewModelStore: ViewModelStore? = null
  private var activeViewModel: PlayerViewModel? = null

  @Before
  fun setUp() {
    server = MockWebServer()
    val segment = InstrumentationRegistry.getInstrumentation().context.assets
      .open("hls/segment.ts").use { it.readBytes() }
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
        "/stalled.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest())
          .throttleBody(1, 1, TimeUnit.SECONDS)
        "/live.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest())
        "/slow" -> MockResponse()
          .setHeadersDelay(5, TimeUnit.SECONDS)
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest())
        "/segment.ts" -> MockResponse()
          .setHeader("Content-Type", "video/mp2t")
          .setBody(Buffer().write(segment))
        else -> MockResponse().setResponseCode(404)
      }
    }
    server.start()
  }

  @After
  fun tearDown() {
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      activeViewModel?.uiState?.value?.player?.stop()
      viewModelStore?.clear()
      viewModelStore = null
      activeViewModel = null
    }
    server.shutdown()
  }

  @Test
  fun pauseBeforeChannelLoad_keepsCreatedPlayerPaused() {
    val channelLoaded = CompletableDeferred<Unit>()
    val viewModel = createViewModel(DelayedRepository(channel(), channelLoaded))

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.pause()
      channelLoaded.complete(Unit)
    }

    val player = awaitPlayer(viewModel)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      assertFalse(player.playWhenReady)
    }
  }

  @Test
  fun resume_preservesPauseRequestedByUser() {
    val channelLoaded = CompletableDeferred<Unit>()
    val viewModel = createViewModel(DelayedRepository(channel(), channelLoaded))
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.resume()
      channelLoaded.complete(Unit)
    }
    val player = awaitPlayer(viewModel)

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      assertTrue(player.playWhenReady)
      player.pause()
      viewModel.pause()
      viewModel.resume()

      assertFalse(player.playWhenReady)
    }
  }

  @Test
  fun channelLoadingFailure_showsGenericError() {
    val viewModel = createViewModel(
      DelayedRepository(
        channel(),
        CompletableDeferred(Unit),
        failure = IllegalStateException("Database unavailable"),
      ),
    )

    assertEquals(PlayerError.GENERIC, awaitError(viewModel))
    assertFalse(viewModel.uiState.value.isLoading)
  }

  @Test
  fun stalledPlayback_showsTimeoutInsteadOfBufferingForever() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/stalled.m3u8"), CompletableDeferred(Unit)),
      bufferingTimeoutMillis = 200,
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    assertEquals(PlayerError.TIMEOUT, awaitError(viewModel))
    assertFalse(viewModel.uiState.value.isBuffering)
  }

  @Test
  fun pausedBuffering_doesNotShowTimeout() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/stalled.m3u8"), CompletableDeferred(Unit)),
      bufferingTimeoutMillis = 200,
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.resume()
      viewModel.pause()
    }
    awaitPlayer(viewModel)

    Thread.sleep(500)

    assertNull(viewModel.uiState.value.error)
  }

  @Test
  fun userPausedBuffering_doesNotShowTimeout() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/stalled.m3u8"), CompletableDeferred(Unit)),
      bufferingTimeoutMillis = 200,
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    val player = awaitPlayer(viewModel)
    InstrumentationRegistry.getInstrumentation().runOnMainSync { player.pause() }

    Thread.sleep(500)

    assertNull(viewModel.uiState.value.error)
  }

  @Test
  fun slowStreamTypeProbe_showsTimeout() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/slow"), CompletableDeferred(Unit)),
      bufferingTimeoutMillis = 200,
    )

    assertEquals(PlayerError.TIMEOUT, awaitError(viewModel))
    assertFalse(viewModel.uiState.value.isLoading)
  }

  @Test
  fun retryAfterInitializationError_createsPlayer() {
    val repository = DelayedRepository(
      channel(),
      CompletableDeferred(Unit),
      failure = IllegalStateException("Database unavailable"),
    )
    val viewModel = createViewModel(repository)
    assertEquals(PlayerError.GENERIC, awaitError(viewModel))

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      repository.failure = null
      viewModel.retry()
    }

    awaitPlayer(viewModel)
    assertNull(viewModel.uiState.value.error)
  }

  private fun createViewModel(
    repository: PlaylistRepository,
    bufferingTimeoutMillis: Long = 30_000,
  ): PlayerViewModel {
    val application = ApplicationProvider.getApplicationContext<Application>()
    val store = ViewModelStore()
    viewModelStore = store
    lateinit var viewModel: PlayerViewModel
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel = ViewModelProvider(
        store,
        object : ViewModelProvider.Factory {
          @Suppress("UNCHECKED_CAST")
          override fun <T : ViewModel> create(modelClass: Class<T>): T = PlayerViewModel(
            application,
            repository,
            CHANNEL_ID,
            StreamMediaItemFactory(OkHttpClient()),
            bufferingTimeoutMillis,
          ) as T
        },
      )[PlayerViewModel::class.java]
    }
    activeViewModel = viewModel
    return viewModel
  }

  private fun awaitPlayer(viewModel: PlayerViewModel): Player {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
      viewModel.uiState.value.player?.let { return it }
      Thread.sleep(25)
    }
    throw AssertionError("Player was not created")
  }

  private fun awaitError(viewModel: PlayerViewModel): PlayerError {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (System.nanoTime() < deadline) {
      viewModel.uiState.value.error?.let { return it }
      Thread.sleep(25)
    }
    throw AssertionError("Playback error was not shown")
  }

  private fun channel(path: String = "/live.m3u8") = Channel(
    id = CHANNEL_ID,
    playlistId = 1,
    stableKey = "channel",
    name = "Channel",
    streamUrl = server.url(path).toString(),
    logoUrl = null,
    groupName = null,
    tvgId = null,
    isFavorite = false,
  )

  private fun hlsManifest(): String = buildString {
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:1")
    appendLine("#EXT-X-MEDIA-SEQUENCE:0")
    appendLine("#EXTINF:1.0,")
    appendLine(server.url("/segment.ts"))
    appendLine("#EXT-X-ENDLIST")
  }.trimEnd()

  private companion object {
    const val CHANNEL_ID = 1L
  }
}

private class DelayedRepository(
  private val channel: Channel,
  private val channelLoaded: CompletableDeferred<Unit>,
  var failure: Throwable? = null,
) : PlaylistRepository {
  override fun observePlaylists(): Flow<List<Playlist>> = emptyFlow()

  override fun observeChannels(playlistId: Long): Flow<List<Channel>> = emptyFlow()

  override suspend fun importUrl(
    name: String,
    url: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult = throw UnsupportedOperationException()

  override suspend fun importFile(
    name: String,
    uri: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult = throw UnsupportedOperationException()

  override suspend fun refresh(playlistId: Long): ImportResult = throw UnsupportedOperationException()

  override suspend fun addEpgSource(playlistId: Long, url: String): ImportResult = throw UnsupportedOperationException()

  override suspend fun deleteEpgSource(sourceId: Long): ImportResult = throw UnsupportedOperationException()

  override suspend fun deletePlaylist(playlistId: Long) = Unit

  override suspend fun setFavorite(channelId: Long, isFavorite: Boolean) = Unit

  override suspend fun setLastChannel(playlistId: Long, channelId: Long) = Unit

  override suspend fun getChannel(channelId: Long): Channel {
    channelLoaded.await()
    failure?.let { throw it }
    return channel
  }
}
