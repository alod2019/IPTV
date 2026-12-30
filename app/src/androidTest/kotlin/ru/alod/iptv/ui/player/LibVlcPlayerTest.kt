package ru.alod.iptv.ui.player

import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.videolan.libvlc.util.VLCVideoLayout

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class LibVlcPlayerTest {
  @get:Rule
  val activityRule = ActivityScenarioRule(ComponentActivity::class.java)

  private lateinit var server: MockWebServer
  private var player: LibVlcPlayer? = null
  private var playerView: PlayerView? = null

  @Before
  fun setUp() {
    server = MockWebServer()
    val segment = InstrumentationRegistry.getInstrumentation().context.assets
      .open("hls/segment.ts").use { it.readBytes() }
    val multiAudioSegment = InstrumentationRegistry.getInstrumentation().context.assets
      .open("hls/multi-audio.ts").use { it.readBytes() }
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
        "/stream.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest())
        "/multi-audio.m3u8" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest("/multi-audio.ts"))
        "/segment.ts" -> MockResponse()
          .setHeader("Content-Type", "video/mp2t")
          .setBody(Buffer().write(segment))
        "/multi-audio.ts" -> MockResponse()
          .setHeader("Content-Type", "video/mp2t")
          .setBody(Buffer().write(multiAudioSegment))
        else -> MockResponse().setResponseCode(404)
      }
    }
    server.start()
  }

  @After
  fun tearDown() {
    activityRule.scenario.onActivity {
      playerView?.player = null
      player?.release()
      playerView = null
      player = null
    }
    server.shutdown()
  }

  @Test
  fun hlsStream_rendersFirstFrameInsideMedia3PlayerView() {
    val firstFrameRendered = CountDownLatch(1)
    val streamUrl = server.url("/stream.m3u8").toString()
    activityRule.scenario.onActivity { activity ->
      val libVlcPlayer = LibVlcPlayer(activity)
      player = libVlcPlayer
      libVlcPlayer.addListener(object : Player.Listener {
        override fun onRenderedFirstFrame() {
          firstFrameRendered.countDown()
        }
      })
      playerView = PlayerView(activity).apply {
        controllerAutoShow = false
        player = libVlcPlayer
      }
      val contentFrame = playerView?.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)
      val videoLayout = VLCVideoLayout(activity)
      contentFrame?.addView(
        videoLayout,
        ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        ),
      )
      libVlcPlayer.attachVideoLayout(videoLayout)
      activity.setContentView(playerView)
      libVlcPlayer.setMediaItem(MediaItem.fromUri(streamUrl))
      libVlcPlayer.prepare()
      libVlcPlayer.play()
    }

    assertTrue("First libVLC frame was not rendered", firstFrameRendered.await(45, TimeUnit.SECONDS))
    awaitPlaybackReady()
    activityRule.scenario.onActivity {
      playerView?.showController()
    }
    awaitControllerVisible()
  }

  @Test
  fun selectedAudioTrack_survivesStopAndPrepare() {
    val streamUrl = server.url("/multi-audio.m3u8").toString()
    activityRule.scenario.onActivity { activity ->
      val libVlcPlayer = LibVlcPlayer(activity)
      player = libVlcPlayer
      playerView = PlayerView(activity).apply {
        controllerAutoShow = false
        player = libVlcPlayer
      }
      val contentFrame = playerView?.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_content_frame)
      val videoLayout = VLCVideoLayout(activity)
      contentFrame?.addView(
        videoLayout,
        ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.MATCH_PARENT,
        ),
      )
      libVlcPlayer.attachVideoLayout(videoLayout)
      activity.setContentView(playerView)
      libVlcPlayer.setMediaItem(MediaItem.fromUri(streamUrl))
      libVlcPlayer.prepare()
      libVlcPlayer.play()
    }
    awaitPlaybackReady()
    awaitAudioTrack(minimumCount = 2)

    var selectedTrackId = 0
    activityRule.scenario.onActivity {
      val currentPlayer = requireNotNull(player)
      val audioGroup = currentPlayer.currentTracks.groups.single { it.type == C.TRACK_TYPE_AUDIO }
      val trackIndex = (0 until audioGroup.length).first { !audioGroup.isTrackSelected(it) }
      selectedTrackId = audioGroup.getTrackFormat(trackIndex).id!!.toInt()
      currentPlayer.trackSelectionParameters = currentPlayer.trackSelectionParameters.buildUpon()
        .setOverrideForType(TrackSelectionOverride(audioGroup.mediaTrackGroup, trackIndex))
        .build()
    }
    awaitAudioTrackSelection(selectedTrackId)

    activityRule.scenario.onActivity {
      val currentPlayer = requireNotNull(player)
      currentPlayer.stop()
      currentPlayer.prepare()
      currentPlayer.play()
    }

    awaitPlaybackReady()
    awaitAudioTrack(minimumCount = 2)
    awaitAudioTrackSelection(selectedTrackId)
  }

  private fun awaitAudioTrack(minimumCount: Int = 1) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
      var hasEnoughAudioTracks = false
      activityRule.scenario.onActivity {
        hasEnoughAudioTracks = player?.currentTracks?.groups
          ?.filter { it.type == C.TRACK_TYPE_AUDIO }
          ?.sumOf { it.length }
          ?.let { it >= minimumCount } == true
      }
      if (hasEnoughAudioTracks) return
      Thread.sleep(25)
    }
    throw AssertionError("libVLC audio tracks were not published")
  }

  private fun awaitAudioTrackSelection(trackId: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (System.nanoTime() < deadline) {
      var isSelected = false
      activityRule.scenario.onActivity {
        isSelected = player?.currentTracks?.groups
          ?.filter { it.type == C.TRACK_TYPE_AUDIO }
          ?.any { group ->
            (0 until group.length).any { index ->
              group.getTrackFormat(index).id?.toIntOrNull() == trackId && group.isTrackSelected(index)
            }
          } == true
      }
      if (isSelected) return
      Thread.sleep(25)
    }
    throw AssertionError("libVLC audio track was not selected")
  }

  private fun awaitPlaybackReady() {
    var playbackState = Player.STATE_IDLE
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
    while (System.nanoTime() < deadline) {
      activityRule.scenario.onActivity {
        playbackState = player?.playbackState ?: Player.STATE_IDLE
      }
      if (playbackState == Player.STATE_READY) return
      Thread.sleep(25)
    }
    throw AssertionError("libVLC playback state was $playbackState instead of STATE_READY")
  }

  private fun awaitControllerVisible() {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (System.nanoTime() < deadline) {
      var visible = false
      activityRule.scenario.onActivity {
        visible = playerView?.isControllerFullyVisible == true
      }
      if (visible) return
      Thread.sleep(25)
    }
    throw AssertionError("Media3 controller did not become visible")
  }

  private fun hlsManifest(segmentPath: String = "/segment.ts"): String = buildString {
    appendLine("#EXTM3U")
    appendLine("#EXT-X-VERSION:3")
    appendLine("#EXT-X-TARGETDURATION:1")
    appendLine("#EXT-X-MEDIA-SEQUENCE:0")
    repeat(30) {
      appendLine("#EXTINF:1.0,")
      appendLine(server.url(segmentPath))
    }
    appendLine("#EXT-X-ENDLIST")
  }.trimEnd()
}
