package ru.alod.iptv.ui.player

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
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
import org.junit.Assert.assertNotSame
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
  private val retryStreamAvailable = AtomicBoolean(false)
  private val retryHeadRequests = AtomicInteger(0)
  private var liveStartedNanos = 0L

  @Before
  fun setUp() {
    server = MockWebServer()
    liveStartedNanos = System.nanoTime()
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
        "/live-background.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(liveHlsManifest())
        "/vod.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(vodHlsManifest())
        "/broken.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody("Not an HLS manifest")
        "/unsupported.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest())
        "/retry-stream" -> {
          if (request.method == "HEAD") retryHeadRequests.incrementAndGet()
          if (retryStreamAvailable.get()) {
            MockResponse()
              .setHeader("Content-Type", "application/vnd.apple.mpegurl")
              .setBody(hlsManifest())
          } else {
            MockResponse().setResponseCode(503)
          }
        }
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

  @Test
  fun controllerRestart_clearsErrorAndRestoresTimeout() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/stalled.m3u8"), CompletableDeferred(Unit)),
      bufferingTimeoutMillis = 150,
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    assertEquals(PlayerError.TIMEOUT, awaitError(viewModel))
    val player = awaitPlayer(viewModel)

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      player.prepare()
      player.play()
      viewModel.pause()
      viewModel.resume()
    }

    awaitCondition { viewModel.uiState.value.error == null }
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      assertTrue(player.playWhenReady)
    }
    assertEquals(PlayerError.TIMEOUT, awaitError(viewModel))
  }

  @Test
  fun retry_recreatesPlayerAndProbesStreamAgain() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/retry-stream"), CompletableDeferred(Unit)),
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    assertEquals(PlayerError.NETWORK, awaitError(viewModel))
    val previousPlayer = awaitPlayer(viewModel)
    retryStreamAvailable.set(true)

    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.retry() }

    val player = awaitPlayer(viewModel)
    assertNotSame(previousPlayer, player)
    awaitReady(viewModel)
    assertNull(viewModel.uiState.value.error)
    assertEquals(2, retryHeadRequests.get())
  }

  @Test
  fun retry_twice_startsOnlyOneChannelLoad() {
    val repository = DelayedRepository(
      channel(),
      CompletableDeferred(Unit),
      failure = IllegalStateException("Database unavailable"),
    )
    val viewModel = createViewModel(repository)
    assertEquals(PlayerError.GENERIC, awaitError(viewModel))
    repository.failure = null

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.retry()
      viewModel.retry()
    }

    awaitReady(viewModel)
    assertEquals(2, repository.loadCount.get())
  }

  @Test
  fun malformedManifest_showsUnsupportedError() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/broken.m3u8"), CompletableDeferred(Unit)),
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    assertEquals(PlayerError.UNSUPPORTED, awaitError(viewModel))
  }

  @Test
  fun unsupportedStream_realLibVlcPlaysHls() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/unsupported.m3u8"), CompletableDeferred(Unit)),
      nativePlayerFactory = { FakePlayer(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    awaitCondition { viewModel.uiState.value.player is LibVlcPlayer }
    awaitReady(viewModel)

    assertNull(viewModel.uiState.value.error)
  }

  @Test
  fun unsupportedVideoTrack_switchesToLibVlc() {
    val trackGroup = TrackGroup(
      Format.Builder().setSampleMimeType("video/mpeg2").build(),
    )
    val tracks = Tracks(
      listOf(
        Tracks.Group(
          trackGroup,
          false,
          intArrayOf(C.FORMAT_UNSUPPORTED_TYPE),
          booleanArrayOf(false),
        ),
      ),
    )
    val supportedTracks = Tracks(
      listOf(
        Tracks.Group(
          trackGroup,
          false,
          intArrayOf(C.FORMAT_HANDLED),
          booleanArrayOf(false),
        ),
      ),
    )
    assertTrue(tracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_VIDEO))
    assertFalse(supportedTracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_VIDEO))
    assertFalse(Tracks.EMPTY.hasOnlyUnsupportedTracks(C.TRACK_TYPE_VIDEO))
    val nativePlayer = FakePlayer(preparedTracks = tracks)
    val libVlcPlayer = FakePlayer()
    val libVlcCreations = AtomicInteger(0)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
      libVlcPlayerFactory = {
        libVlcCreations.incrementAndGet()
        libVlcPlayer
      },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    awaitCondition { viewModel.uiState.value.player === libVlcPlayer }

    assertTrue(nativePlayer.released)
    assertEquals(1, libVlcCreations.get())
    assertNull(viewModel.uiState.value.error)
  }

  @Test
  fun unsupportedAudioTrack_switchesToLibVlc() {
    val videoGroup = TrackGroup(
      Format.Builder().setSampleMimeType("video/avc").build(),
    )
    val audioGroup = TrackGroup(
      Format.Builder().setSampleMimeType("audio/x-unsupported").build(),
    )
    val tracks = Tracks(
      listOf(
        Tracks.Group(
          videoGroup,
          false,
          intArrayOf(C.FORMAT_HANDLED),
          booleanArrayOf(true),
        ),
        Tracks.Group(
          audioGroup,
          false,
          intArrayOf(C.FORMAT_UNSUPPORTED_TYPE),
          booleanArrayOf(false),
        ),
      ),
    )
    val supportedAudioTracks = Tracks(
      listOf(
        Tracks.Group(
          audioGroup,
          false,
          intArrayOf(C.FORMAT_HANDLED),
          booleanArrayOf(true),
        ),
      ),
    )
    assertFalse(tracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_VIDEO))
    assertTrue(tracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_AUDIO))
    assertFalse(supportedAudioTracks.hasOnlyUnsupportedTracks(C.TRACK_TYPE_AUDIO))
    assertFalse(Tracks.EMPTY.hasOnlyUnsupportedTracks(C.TRACK_TYPE_AUDIO))
    val nativePlayer = FakePlayer(preparedTracks = tracks)
    val libVlcPlayer = FakePlayer()
    val libVlcCreations = AtomicInteger(0)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
      libVlcPlayerFactory = {
        libVlcCreations.incrementAndGet()
        libVlcPlayer
      },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    awaitCondition { viewModel.uiState.value.player === libVlcPlayer }

    assertTrue(nativePlayer.released)
    assertEquals(1, libVlcCreations.get())
    assertNull(viewModel.uiState.value.error)
  }

  @Test
  fun audioTrackSelection_updatesTrackOverride() {
    val trackGroup = TrackGroup(
      Format.Builder().setSampleMimeType("audio/mp4a-latm").setLabel("Russian").build(),
      Format.Builder().setSampleMimeType("audio/mp4a-latm").setLabel("English").build(),
    )
    val tracks = Tracks(
      listOf(
        Tracks.Group(
          trackGroup,
          false,
          intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED),
          booleanArrayOf(true, false),
        ),
      ),
    )
    val nativePlayer = FakePlayer(preparedTracks = tracks)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    awaitCondition { viewModel.uiState.value.audioTracks.size == 2 }

    val options = viewModel.uiState.value.audioTracks
    assertEquals(listOf("Russian", "English"), options.map { it.label })
    assertTrue(options[0].isSelected)
    assertFalse(options[1].isSelected)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.selectAudioTrack(options[1])
    }

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val override = nativePlayer.trackSelectionParameters.overrides[trackGroup]
      assertEquals(listOf(1), override?.trackIndices)
    }
  }

  @Test
  fun adaptiveAudioTrackSelection_keepsAllSupportedVariants() {
    val trackGroup = TrackGroup(
      Format.Builder().setSampleMimeType("audio/mp4a-latm").setLabel("Russian").setAverageBitrate(64_000).build(),
      Format.Builder().setSampleMimeType("audio/mp4a-latm").setLabel("Russian").setAverageBitrate(128_000).build(),
    )
    val tracks = Tracks(
      listOf(
        Tracks.Group(
          trackGroup,
          true,
          intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED),
          booleanArrayOf(true, false),
        ),
      ),
    )
    val nativePlayer = FakePlayer(preparedTracks = tracks)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    awaitCondition { viewModel.uiState.value.audioTracks.size == 1 }

    val option = viewModel.uiState.value.audioTracks.single()
    assertEquals("Russian", option.label)
    assertEquals(listOf(0, 1), option.trackIndices)
    assertTrue(option.isSelected)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.selectAudioTrack(option)
    }

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val override = nativePlayer.trackSelectionParameters.overrides[trackGroup]
      assertEquals(listOf(0, 1), override?.trackIndices)
    }
  }

  @Test
  fun unsupportedCodecError_switchesToLibVlc() {
    val nativePlayer = FakePlayer(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
    val libVlcPlayer = FakePlayer()
    val libVlcCreations = AtomicInteger(0)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
      libVlcPlayerFactory = {
        libVlcCreations.incrementAndGet()
        libVlcPlayer
      },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    awaitCondition { viewModel.uiState.value.player === libVlcPlayer }

    assertTrue(nativePlayer.released)
    assertEquals(1, libVlcCreations.get())
    assertNull(viewModel.uiState.value.error)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      assertTrue(libVlcPlayer.playWhenReady)
    }
  }

  @Test
  fun libVlcError_doesNotStartAnotherFallback() {
    val nativePlayer = FakePlayer(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
    val libVlcPlayer = FakePlayer()
    val libVlcCreations = AtomicInteger(0)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
      libVlcPlayerFactory = {
        libVlcCreations.incrementAndGet()
        libVlcPlayer
      },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    awaitCondition { viewModel.uiState.value.player === libVlcPlayer }

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      libVlcPlayer.fail(PlaybackException.ERROR_CODE_DECODING_FAILED)
    }

    assertEquals(PlayerError.UNSUPPORTED, awaitError(viewModel))
    assertEquals(1, libVlcCreations.get())
  }

  @Test
  fun networkError_doesNotStartLibVlc() {
    val nativePlayer = FakePlayer(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
    val libVlcCreations = AtomicInteger(0)
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { nativePlayer },
      libVlcPlayerFactory = {
        libVlcCreations.incrementAndGet()
        FakePlayer()
      },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    assertEquals(PlayerError.NETWORK, awaitError(viewModel))
    assertEquals(0, libVlcCreations.get())
    assertTrue(viewModel.uiState.value.player === nativePlayer)
  }

  @Test
  fun libVlcInitializationFailure_showsUnsupportedError() {
    val viewModel = createViewModel(
      DelayedRepository(channel(), CompletableDeferred(Unit)),
      nativePlayerFactory = { FakePlayer(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) },
      libVlcPlayerFactory = { throw UnsatisfiedLinkError("libvlc unavailable") },
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    assertEquals(PlayerError.UNSUPPORTED, awaitError(viewModel))
    assertNull(viewModel.uiState.value.player)
  }

  @Test
  fun backgroundStop_stopsTrafficAndResumeReturnsToLive() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/live-background.m3u8"), CompletableDeferred(Unit)),
      backgroundStopDelayMillis = 100,
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    awaitReady(viewModel)
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.pause() }
    Thread.sleep(500)
    val stoppedRequestCount = server.requestCount
    Thread.sleep(300)
    assertEquals(stoppedRequestCount, server.requestCount)

    Thread.sleep(1_500)
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    awaitReady(viewModel)
    val positionAndDefault = livePositionAndDefault(viewModel)
    assertTrue(abs(positionAndDefault.first - positionAndDefault.second) < 1_500)
    assertTrue(server.requestCount > stoppedRequestCount)
  }

  @Test
  fun backgroundStop_preservesVodPosition() {
    val viewModel = createViewModel(
      DelayedRepository(channel("/vod.m3u8"), CompletableDeferred(Unit)),
      backgroundStopDelayMillis = 100,
    )
    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }
    awaitReady(viewModel)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      viewModel.uiState.value.player?.seekTo(5_000)
      viewModel.pause()
    }
    Thread.sleep(300)

    InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.resume() }

    awaitReady(viewModel)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val position = viewModel.uiState.value.player?.currentPosition ?: 0
      assertTrue(abs(position - 5_000) < 1_000)
    }
  }

  private fun createViewModel(
    repository: PlaylistRepository,
    bufferingTimeoutMillis: Long = 30_000,
    backgroundStopDelayMillis: Long = 5_000,
    nativePlayerFactory: (Application) -> Player = { ExoPlayer.Builder(it).build() },
    libVlcPlayerFactory: (Application) -> Player = { LibVlcPlayer(it) },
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
            nativePlayerFactory = { nativePlayerFactory(application) },
            libVlcPlayerFactory = { libVlcPlayerFactory(application) },
            bufferingTimeoutMillis = bufferingTimeoutMillis,
            backgroundStopDelayMillis = backgroundStopDelayMillis,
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

  private fun awaitReady(viewModel: PlayerViewModel) {
    awaitCondition {
      var isReady = false
      InstrumentationRegistry.getInstrumentation().runOnMainSync {
        isReady = viewModel.uiState.value.player?.playbackState == Player.STATE_READY &&
          viewModel.uiState.value.error == null
      }
      isReady
    }
  }

  private fun awaitCondition(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
      if (condition()) return
      Thread.sleep(25)
    }
    throw AssertionError("Condition was not met")
  }

  private fun livePositionAndDefault(viewModel: PlayerViewModel): Pair<Long, Long> {
    var position = 0L
    var defaultPosition = 0L
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      val player = viewModel.uiState.value.player
      val timeline = player?.currentTimeline
      if (player != null && timeline != null && !timeline.isEmpty) {
        val window = timeline.getWindow(player.currentMediaItemIndex, Timeline.Window())
        position = player.currentPosition
        defaultPosition = window.defaultPositionMs
      }
    }
    return position to defaultPosition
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

  private fun liveHlsManifest(): String = buildString {
    val elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - liveStartedNanos)
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:1")
    appendLine("#EXT-X-MEDIA-SEQUENCE:${100 + elapsedSeconds}")
    repeat(8) {
      appendLine("#EXTINF:1.0,")
      appendLine(server.url("/segment.ts"))
    }
  }.trimEnd()

  private fun vodHlsManifest(): String = buildString {
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:1")
    appendLine("#EXT-X-MEDIA-SEQUENCE:0")
    repeat(30) {
      appendLine("#EXTINF:1.0,")
      appendLine(server.url("/segment.ts"))
    }
    appendLine("#EXT-X-ENDLIST")
  }.trimEnd()

  private companion object {
    const val CHANNEL_ID = 1L
  }
}

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
private class FakePlayer(
  private val prepareErrorCode: Int? = null,
  private val preparedTracks: Tracks = Tracks.EMPTY,
) : SimpleBasePlayer(Looper.getMainLooper()) {
  private var state = State.Builder()
    .setAvailableCommands(
      Player.Commands.Builder()
        .addAll(
          Player.COMMAND_PLAY_PAUSE,
          Player.COMMAND_PREPARE,
          Player.COMMAND_STOP,
          Player.COMMAND_SET_MEDIA_ITEM,
          Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
          Player.COMMAND_GET_TIMELINE,
          Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS,
          Player.COMMAND_RELEASE,
        )
        .build(),
    )
    .build()
  var released = false
    private set

  override fun getState(): State = state

  override fun handleSetMediaItems(
    mediaItems: MutableList<MediaItem>,
    startIndex: Int,
    startPositionMs: Long,
  ): ListenableFuture<*> {
    state = state.buildUpon()
      .setPlaylist(
        listOf(
          MediaItemData.Builder("test-stream")
            .setMediaItem(mediaItems.single())
            .build(),
        ),
      )
      .setPlayerError(null)
      .build()
    return Futures.immediateVoidFuture()
  }

  override fun handlePrepare(): ListenableFuture<*> {
    state = if (prepareErrorCode == null) {
      state.buildUpon()
        .setPlaybackState(Player.STATE_BUFFERING)
        .setPlaylist(state.playlist.map { it.buildUpon().setTracks(preparedTracks).build() })
        .build()
    } else {
      state.buildUpon()
        .setPlaybackState(Player.STATE_IDLE)
        .setPlayerError(PlaybackException("Native playback error", null, prepareErrorCode))
        .build()
    }
    return Futures.immediateVoidFuture()
  }

  override fun handleSetTrackSelectionParameters(
    parameters: TrackSelectionParameters,
  ): ListenableFuture<*> {
    state = state.buildUpon().setTrackSelectionParameters(parameters).build()
    return Futures.immediateVoidFuture()
  }

  override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
    state = state.buildUpon()
      .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
      .build()
    return Futures.immediateVoidFuture()
  }

  override fun handleStop(): ListenableFuture<*> {
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_IDLE)
      .setIsLoading(false)
      .build()
    return Futures.immediateVoidFuture()
  }

  override fun handleRelease(): ListenableFuture<*> {
    released = true
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_IDLE)
      .setIsLoading(false)
      .build()
    return Futures.immediateVoidFuture()
  }

  fun fail(errorCode: Int) {
    state = state.buildUpon()
      .setPlaybackState(Player.STATE_IDLE)
      .setPlayerError(PlaybackException("Playback error", null, errorCode))
      .build()
    invalidateState()
  }
}

private class DelayedRepository(
  private val channel: Channel,
  private val channelLoaded: CompletableDeferred<Unit>,
  var failure: Throwable? = null,
) : PlaylistRepository {
  val loadCount = AtomicInteger(0)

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
    loadCount.incrementAndGet()
    channelLoaded.await()
    failure?.let { throw it }
    return channel
  }
}
