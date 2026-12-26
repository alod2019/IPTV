package ru.alod.iptv.ui.player

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.BufferedSource
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HlsPlaybackTest {
  private lateinit var server: MockWebServer
  private var player: ExoPlayer? = null

  @Before
  fun setUp() {
    server = MockWebServer()
    val segment = InstrumentationRegistry.getInstrumentation().context.assets
      .open("hls/segment.ts").use { it.readBytes() }
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
        "/live.m3u8", "/live" -> MockResponse()
          .setHeader("Content-Type", "application/vnd.apple.mpegurl")
          .setBody(hlsManifest())
        "/manifest" -> MockResponse()
          .setHeader("Content-Type", "application/dash+xml")
          .setBody("<MPD></MPD>")
        "/body-hls" -> MockResponse()
          .setHeader("Content-Type", "application/octet-stream")
          .apply { if (request.method != "HEAD") setBody(hlsManifest()) }
        "/html-hls" -> MockResponse()
          .setHeader("Content-Type", "text/html; charset=utf-8")
          .apply { if (request.method != "HEAD") setBody(hlsManifest()) }
        "/text-hls" -> MockResponse()
          .setHeader("Content-Type", "text/x-mpegurl")
          .setBody(hlsManifest())
        "/progressive" -> MockResponse()
          .setHeader("Content-Type", "video/mp2t")
          .setBody(Buffer().write(segment))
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
      player?.release()
      player = null
    }
    server.shutdown()
  }

  @Test
  fun localHlsStream_reachesReadyState() {
    assertStreamReady(MediaItem.fromUri(server.url("/live.m3u8").toString()))
  }

  @Test
  fun extensionlessHlsStream_reachesReadyState() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/live").toString())
    }

    assertEquals(MimeTypes.APPLICATION_M3U8, mediaItem.localConfiguration?.mimeType)
    assertStreamReady(mediaItem)
  }

  @Test
  fun extensionlessDashStream_setsDashMimeType() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/manifest").toString())
    }

    assertEquals(MimeTypes.APPLICATION_MPD, mediaItem.localConfiguration?.mimeType)
  }

  @Test
  fun extensionlessHlsStream_withoutContentType_isSniffedFromBody() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/body-hls").toString())
    }

    assertEquals(2, server.requestCount)
    assertEquals(MimeTypes.APPLICATION_M3U8, mediaItem.localConfiguration?.mimeType)
  }

  @Test
  fun htmlContentType_isSniffedFromBody() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/html-hls").toString())
    }

    assertEquals(2, server.requestCount)
    assertEquals(MimeTypes.APPLICATION_M3U8, mediaItem.localConfiguration?.mimeType)
  }

  @Test
  fun textHlsContentType_isRecognized() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/text-hls").toString())
    }

    assertEquals(1, server.requestCount)
    assertEquals(MimeTypes.APPLICATION_M3U8, mediaItem.localConfiguration?.mimeType)
  }

  @Test
  fun progressiveContentType_doesNotCauseGetProbe() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/progressive").toString())
    }

    assertNull(mediaItem.localConfiguration?.mimeType)
    assertEquals(1, server.requestCount)
    val request = server.takeRequest(1, TimeUnit.SECONDS)
    assertEquals("HEAD", request?.method)
  }

  @Test
  fun knownProgressiveExtension_doesNotCauseProbe() {
    val mediaItem = runBlocking {
      StreamMediaItemFactory(OkHttpClient()).create(server.url("/segment.ts").toString())
    }

    assertNull(mediaItem.localConfiguration?.mimeType)
    assertEquals(0, server.requestCount)
  }

  @Test
  fun probe_usesConfiguredUserAgent() {
    runBlocking {
      StreamMediaItemFactory(OkHttpClient(), "IPTV-Test").create(server.url("/live").toString())
    }

    val request = server.takeRequest(1, TimeUnit.SECONDS)
    assertEquals("IPTV-Test", request?.getHeader("User-Agent"))
  }

  @Test
  fun cancelledProbe_closesDeliveredResponse() = runBlocking {
    val interceptorStarted = CountDownLatch(1)
    val deliverResponse = CountDownLatch(1)
    val responseClosed = CountDownLatch(1)
    val body = object : ResponseBody() {
      private val content = Buffer()

      override fun contentType(): MediaType? = null

      override fun contentLength(): Long = 0

      override fun source(): BufferedSource = content

      override fun close() {
        content.close()
        responseClosed.countDown()
      }
    }
    val client = OkHttpClient.Builder().addInterceptor { chain ->
      interceptorStarted.countDown()
      assertTrue(deliverResponse.await(5, TimeUnit.SECONDS))
      Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .header("Content-Type", "application/vnd.apple.mpegurl")
        .body(body)
        .build()
    }.build()
    val probe = launch(Dispatchers.Default) {
      StreamMediaItemFactory(client).create("https://streams.test/cancelled")
    }
    assertTrue(interceptorStarted.await(5, TimeUnit.SECONDS))

    probe.cancel()
    deliverResponse.countDown()
    probe.join()

    assertTrue("Response body was not closed", responseClosed.await(5, TimeUnit.SECONDS))
  }

  private fun assertStreamReady(mediaItem: MediaItem) {
    val ready = CountDownLatch(1)
    val playbackError = AtomicReference<PlaybackException>()
    val context = ApplicationProvider.getApplicationContext<Context>()

    InstrumentationRegistry.getInstrumentation().runOnMainSync {
      player = ExoPlayer.Builder(context).build().apply {
        addListener(object : Player.Listener {
          override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) ready.countDown()
          }

          override fun onPlayerError(error: PlaybackException) {
            playbackError.set(error)
            ready.countDown()
          }
        })
        setMediaItem(mediaItem)
        prepare()
      }
    }

    assertTrue("Player did not become ready", ready.await(15, TimeUnit.SECONDS))
    assertNull(playbackError.get())
    assertNotNull(player)
  }

  private fun hlsManifest(): String = """
    #EXTM3U
    #EXT-X-VERSION:3
    #EXT-X-TARGETDURATION:1
    #EXT-X-MEDIA-SEQUENCE:0
    #EXTINF:1.0,
    ${server.url("/segment.ts")}
    #EXT-X-ENDLIST
  """.trimIndent()
}
