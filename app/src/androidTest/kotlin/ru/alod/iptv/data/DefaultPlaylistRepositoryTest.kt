package ru.alod.iptv.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import ru.alod.iptv.data.local.IptvDatabase
import ru.alod.iptv.data.m3u.M3uParser
import ru.alod.iptv.data.source.PlaylistSourceLoader
import ru.alod.iptv.domain.model.PlaylistImportException

@RunWith(AndroidJUnit4::class)
class DefaultPlaylistRepositoryTest {
  private lateinit var database: IptvDatabase
  private lateinit var server: MockWebServer
  private lateinit var repository: DefaultPlaylistRepository

  @Before
  fun setUp() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    database = Room.inMemoryDatabaseBuilder(context, IptvDatabase::class.java).build()
    server = MockWebServer()
    server.start()
    repository = DefaultPlaylistRepository(
      database,
      PlaylistSourceLoader(OkHttpClient(), context.contentResolver),
      M3uParser(),
      clock = { 42L },
      epgLoader = ru.alod.iptv.data.epg.EpgLoader(OkHttpClient(), ru.alod.iptv.data.epg.XmlTvParser()),
    )
  }

  @After
  fun tearDown() {
    database.close()
    server.shutdown()
  }

  @Test
  fun refresh_preservesFavoriteLastChannelAndCacheOnFailure() = runBlocking {
    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val news = initial.single { it.name == "News" }
    repository.setFavorite(news.id, true)
    repository.setLastChannel(imported.playlistId, news.id)

    server.enqueue(MockResponse().setBody(playlist("News", "Documentary")))
    repository.refresh(imported.playlistId)
    val refreshed = repository.observeChannels(imported.playlistId).first()
    assertTrue(refreshed.single { it.name == "News" }.isFavorite)
    assertEquals(
      refreshed.single { it.name == "News" }.id,
      repository.observePlaylists().first().single().lastChannelId,
    )

    server.enqueue(MockResponse().setResponseCode(500))
    var failed = false
    try {
      repository.refresh(imported.playlistId)
    } catch (_: PlaylistImportException) {
      failed = true
    }
    assertTrue(failed)
    assertEquals(refreshed, repository.observeChannels(imported.playlistId).first())
  }

  @Test
  fun epgImport_loadsAndMapsCurrentAndNextPrograms() = runBlocking {
    val m3u = "#EXTM3U url-tvg=\"${server.url("/guide.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    val xml = """
      <tv>
        <programme start="19700101000000 +0000" stop="19700101000200 +0000" channel="News"><title>Morning</title></programme>
        <programme start="19700101000200 +0000" stop="19700101000400 +0000" channel="News"><title>Next</title></programme>
      </tv>
    """.trimIndent()
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody(xml))
    val epgRepository = DefaultPlaylistRepository(
      database,
      PlaylistSourceLoader(OkHttpClient(), ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver),
      M3uParser(),
      clock = { 60_000L },
      epgLoader = ru.alod.iptv.data.epg.EpgLoader(OkHttpClient(), ru.alod.iptv.data.epg.XmlTvParser()),
    )

    val result = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    val channel = epgRepository.observeChannels(result.playlistId).first().single()

    assertEquals("Morning", channel.currentProgram?.title)
    assertEquals("Next", channel.nextProgram?.title)
    assertTrue(epgRepository.observePlaylists().first().single().epgEnabled)
  }

  @Test
  fun relativeEpgUrl_usesRedirectedPlaylistLocation() = runBlocking {
    val epgRepository = createEpgRepository()
    server.enqueue(
      MockResponse()
        .setResponseCode(302)
        .addHeader("Location", server.url("/final/list.m3u")),
    )
    server.enqueue(
      MockResponse().setBody(
        "#EXTM3U url-tvg=\"guide.xml\"\n" +
          "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n",
      ),
    )
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))

    val imported = epgRepository.importUrl("Test", server.url("/start/list.m3u").toString(), confirmEpg = { true })

    assertEquals("/start/list.m3u", server.takeRequest(5, TimeUnit.SECONDS)?.path)
    assertEquals("/final/list.m3u", server.takeRequest(5, TimeUnit.SECONDS)?.path)
    assertEquals("/final/guide.xml", server.takeRequest(5, TimeUnit.SECONDS)?.path)
    assertEquals(server.url("/final/guide.xml").toString(), epgRepository.observePlaylists().first().single().epgUrl)
    assertEquals("Morning", epgRepository.observeChannels(imported.playlistId).first().single().currentProgram?.title)
  }

  @Test
  fun epgImport_atProgramStart_queriesOnlyCurrentAndNext() = runBlocking {
    val m3u = "#EXTM3U url-tvg=\"${server.url("/guide.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    val xml = """
      <tv>
        <programme start="19700101000000 +0000" stop="19700101000100 +0000" channel="News"><title>Past</title></programme>
        <programme start="19700101000100 +0000" stop="19700101000200 +0000" channel="News"><title>Ended</title></programme>
        <programme start="19700101000200 +0000" stop="19700101000400 +0000" channel="News"><title>Current</title></programme>
        <programme start="19700101000400 +0000" stop="19700101000600 +0000" channel="News"><title>Next</title></programme>
        <programme start="19700101000600 +0000" stop="19700101000800 +0000" channel="News"><title>Later</title></programme>
      </tv>
    """.trimIndent()
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody(xml))
    val epgRepository = DefaultPlaylistRepository(
      database,
      PlaylistSourceLoader(OkHttpClient(), ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver),
      M3uParser(),
      clock = { 120_000L },
      epgLoader = ru.alod.iptv.data.epg.EpgLoader(OkHttpClient(), ru.alod.iptv.data.epg.XmlTvParser()),
    )

    val result = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    val channel = epgRepository.observeChannels(result.playlistId).first().single()
    val selectedPrograms = database.playlistDao().currentAndNextPrograms(result.playlistId, 120_000L)

    assertEquals("Current", channel.currentProgram?.title)
    assertEquals("Next", channel.nextProgram?.title)
    assertEquals(listOf("Current", "Next"), selectedPrograms.map { it.title })
  }

  @Test
  fun epgRefresh_htmlResponsePreservesCachedPrograms() = runBlocking {
    val m3u = "#EXTM3U url-tvg=\"${server.url("/guide.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    val xml = """
      <tv>
        <programme start="19700101000000 +0000" stop="19700101000200 +0000" channel="News"><title>Morning</title></programme>
        <programme start="19700101000200 +0000" stop="19700101000400 +0000" channel="News"><title>Next</title></programme>
      </tv>
    """.trimIndent()
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody(xml))
    val epgRepository = DefaultPlaylistRepository(
      database,
      PlaylistSourceLoader(OkHttpClient(), ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver),
      M3uParser(),
      clock = { 60_000L },
      epgLoader = ru.alod.iptv.data.epg.EpgLoader(OkHttpClient(), ru.alod.iptv.data.epg.XmlTvParser()),
    )
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody("<html><body>Service unavailable</body></html>"))

    val result = epgRepository.refresh(imported.playlistId)

    val channel = epgRepository.observeChannels(imported.playlistId).first().single()
    assertTrue(result.epgError)
    assertEquals("Morning", channel.currentProgram?.title)
    assertEquals("Next", channel.nextProgram?.title)
  }

  @Test
  fun malformedEmbeddedEpgUrl_preservesConsentCacheAndRecovers() = runBlocking {
    val epgRepository = createEpgRepository()
    val guideUrl = server.url("/guide.xml").toString()
    val validM3u = "#EXTM3U url-tvg=\"$guideUrl\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    server.enqueue(MockResponse().setBody(validM3u))
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    val malformedM3u = "#EXTM3U url-tvg=\"guide%ZZ.xml\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    server.enqueue(MockResponse().setBody(malformedM3u))

    val failed = epgRepository.refresh(imported.playlistId)

    val failedPlaylist = epgRepository.observePlaylists().first().single()
    assertTrue(failed.epgError)
    assertTrue(failedPlaylist.epgEnabled)
    assertTrue(failedPlaylist.epgLoadFailed)
    assertEquals(guideUrl, failedPlaylist.epgUrl)
    assertEquals("Morning", epgRepository.observeChannels(imported.playlistId).first().single().currentProgram?.title)
    assertEquals(3, server.requestCount)

    server.enqueue(MockResponse().setBody(validM3u))
    server.enqueue(MockResponse().setBody(guide("News", "Evening")))
    val recovered = epgRepository.refresh(imported.playlistId)

    val recoveredPlaylist = epgRepository.observePlaylists().first().single()
    assertTrue(!recovered.epgError)
    assertTrue(recoveredPlaylist.epgEnabled)
    assertTrue(!recoveredPlaylist.epgLoadFailed)
    assertEquals("Evening", epgRepository.observeChannels(imported.playlistId).first().single().currentProgram?.title)
  }

  @Test
  fun ignoredEpg_doesNotRequestGuide() = runBlocking {
    val m3u = "#EXTM3U url-tvg=\"${server.url("/guide.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    server.enqueue(MockResponse().setBody(m3u))
    val epgRepository = DefaultPlaylistRepository(
      database,
      PlaylistSourceLoader(OkHttpClient(), ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver),
      M3uParser(),
      epgLoader = ru.alod.iptv.data.epg.EpgLoader(OkHttpClient(), ru.alod.iptv.data.epg.XmlTvParser()),
    )

    val result = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { false })

    assertEquals(1, server.requestCount)
    assertTrue(!epgRepository.observePlaylists().first().single().epgEnabled)
    assertEquals(null, epgRepository.observeChannels(result.playlistId).first().single().currentProgram)
  }

  @Test
  fun playlistWithoutEpg_doesNotRequestConfirmation() = runBlocking {
    server.enqueue(MockResponse().setBody(playlist("News")))
    var confirmationRequested = false

    repository.importUrl("Test", server.url("/list.m3u").toString()) {
      confirmationRequested = true
      true
    }

    assertTrue(!confirmationRequested)
  }

  @Test
  fun channels_preservePlaylistOrderAfterImportAndRefresh() = runBlocking {
    server.enqueue(MockResponse().setBody(playlist("Zulu", "Alpha", "Mike")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())

    assertEquals(
      listOf("Zulu", "Alpha", "Mike"),
      repository.observeChannels(imported.playlistId).first().map { it.name },
    )

    server.enqueue(MockResponse().setBody(playlist("Bravo", "Zulu", "Alpha")))
    repository.refresh(imported.playlistId)

    assertEquals(
      listOf("Bravo", "Zulu", "Alpha"),
      repository.observeChannels(imported.playlistId).first().map { it.name },
    )
  }

  @Test
  fun duplicateTvgIds_preserveFavoriteAndLastChannelAfterReorder() = runBlocking {
    server.enqueue(MockResponse().setBody(duplicatePlaylist("First", "Second")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val first = initial.single { it.name == "First" }
    val second = initial.single { it.name == "Second" }
    repository.setFavorite(first.id, true)
    repository.setLastChannel(imported.playlistId, second.id)

    server.enqueue(MockResponse().setBody(duplicatePlaylist("Second", "First")))
    repository.refresh(imported.playlistId)

    val refreshed = repository.observeChannels(imported.playlistId).first()
    assertTrue(refreshed.single { it.name == "First" }.isFavorite)
    assertEquals(
      refreshed.single { it.name == "Second" }.id,
      repository.observePlaylists().first().single().lastChannelId,
    )
  }

  @Test
  fun duplicateTvgIds_preserveSelectionWhenDuplicateAppearsAndDisappears() = runBlocking {
    fun playlist(vararg paths: String) = buildString {
      appendLine("#EXTM3U")
      paths.forEach { path ->
        appendLine("#EXTINF:-1 tvg-id=\"news\" group-title=\"News\",News")
        appendLine("https://streams.test/$path.m3u8")
      }
    }.trimEnd()
    server.enqueue(MockResponse().setBody(playlist("news")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val original = repository.observeChannels(imported.playlistId).first().single()
    repository.setFavorite(original.id, true)
    repository.setLastChannel(imported.playlistId, original.id)

    server.enqueue(MockResponse().setBody(playlist("news", "news-hd")))
    repository.refresh(imported.playlistId)

    val afterAddition = repository.observeChannels(imported.playlistId).first()
      .single { it.streamUrl.endsWith("/news.m3u8") }
    assertEquals(original.id, afterAddition.id)
    assertTrue(afterAddition.isFavorite)
    assertEquals(original.id, repository.observePlaylists().first().single().lastChannelId)

    server.enqueue(MockResponse().setBody(playlist("news")))
    repository.refresh(imported.playlistId)

    val afterRemoval = repository.observeChannels(imported.playlistId).first().single()
    assertEquals(original.id, afterRemoval.id)
    assertTrue(afterRemoval.isFavorite)
    assertEquals(original.id, repository.observePlaylists().first().single().lastChannelId)
  }

  @Test
  fun stableKeys_doNotCollideWithTvgIdContainingOccurrenceSuffix() = runBlocking {
    val m3u = """
      #EXTM3U
      #EXTINF:-1 tvg-id="news",First
      https://streams.test/first.m3u8
      #EXTINF:-1 tvg-id="news",Second
      https://streams.test/second.m3u8
      #EXTINF:-1 tvg-id="news#2",Third
      https://streams.test/third.m3u8
    """.trimIndent()
    server.enqueue(MockResponse().setBody(m3u))

    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())

    val channels = repository.observeChannels(imported.playlistId).first()
    assertEquals(3, channels.size)
    assertEquals(3, channels.map { it.stableKey }.distinct().size)
  }

  @Test
  fun refresh_usesLastChannelSelectedDuringDownload() = runBlocking {
    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    repository.setLastChannel(imported.playlistId, initial.single { it.name == "News" }.id)
    server.enqueue(
      MockResponse()
        .setBody(playlist("News", "Movies"))
        .setBodyDelay(1, TimeUnit.SECONDS),
    )

    val refresh = async(Dispatchers.IO) { repository.refresh(imported.playlistId) }
    assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
    val moviesId = initial.single { it.name == "Movies" }.id
    repository.setLastChannel(imported.playlistId, moviesId)
    refresh.await()

    val refreshed = repository.observeChannels(imported.playlistId).first()
    assertEquals(
      refreshed.single { it.name == "Movies" }.id,
      repository.observePlaylists().first().single().lastChannelId,
    )
  }

  @Test
  fun setLastChannel_ignoresChannelRemovedByRefresh() = runBlocking {
    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val news = initial.single { it.name == "News" }
    val removed = initial.single { it.name == "Movies" }
    repository.setLastChannel(imported.playlistId, news.id)
    server.enqueue(MockResponse().setBody(playlist("News")))
    repository.refresh(imported.playlistId)

    repository.setLastChannel(imported.playlistId, removed.id)

    assertEquals(news.id, repository.observePlaylists().first().single().lastChannelId)
    assertEquals(null, repository.getChannel(removed.id))
  }

  @Test
  fun externalEpgSources_mergePerPlaylistAndSurviveRefresh() = runBlocking {
    val epgRepository = createEpgRepository()
    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    val first = epgRepository.importUrl("First", server.url("/first.m3u").toString())
    server.enqueue(MockResponse().setBody(playlist("Other")))
    val second = epgRepository.importUrl("Second", server.url("/second.m3u").toString())
    val newsGuide = server.url("/news.xml").toString()
    val moviesGuide = server.url("/movies.xml").toString()

    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    epgRepository.addEpgSource(first.playlistId, newsGuide)
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    server.enqueue(MockResponse().setBody(guide("Movies", "Film")))
    epgRepository.addEpgSource(first.playlistId, moviesGuide)

    val playlists = epgRepository.observePlaylists().first()
    assertEquals(
      listOf(newsGuide, moviesGuide),
      playlists.single { it.id == first.playlistId }.epgSources.map { it.url },
    )
    assertTrue(playlists.single { it.id == second.playlistId }.epgSources.isEmpty())
    assertEquals(
      mapOf("News" to "Morning", "Movies" to "Film"),
      epgRepository.observeChannels(first.playlistId).first().associate { it.name to it.currentProgram?.title },
    )

    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    server.enqueue(MockResponse().setBody(guide("Movies", "Film")))
    epgRepository.refresh(first.playlistId)

    assertEquals(2, epgRepository.observePlaylists().first().single { it.id == first.playlistId }.epgSources.size)
    val newsSource = epgRepository.observePlaylists().first()
      .single { it.id == first.playlistId }.epgSources.single { it.url == newsGuide }
    server.enqueue(MockResponse().setBody(guide("Movies", "Film")))
    epgRepository.deleteEpgSource(newsSource.id)

    val channels = epgRepository.observeChannels(first.playlistId).first()
    assertEquals(null, channels.single { it.name == "News" }.currentProgram)
    assertEquals("Film", channels.single { it.name == "Movies" }.currentProgram?.title)
  }

  @Test
  fun externalEpgFailure_preservesCachedProgramsAndSavesSource() = runBlocking {
    val epgRepository = createEpgRepository()
    server.enqueue(MockResponse().setBody(playlist("News")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString())
    val goodGuide = server.url("/good.xml").toString()
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    epgRepository.addEpgSource(imported.playlistId, goodGuide)
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    server.enqueue(MockResponse().setResponseCode(500))

    val result = epgRepository.addEpgSource(imported.playlistId, server.url("/bad.xml").toString())

    assertTrue(result.epgError)
    assertEquals(2, epgRepository.observePlaylists().first().single().epgSources.size)
    assertEquals(
      "Morning",
      epgRepository.observeChannels(imported.playlistId).first().single().currentProgram?.title,
    )
  }

  @Test
  fun externalEpgFailure_appliesOtherSourcesAndPreservesFailedSourceCache() = runBlocking {
    val epgRepository = createEpgRepository()
    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString())
    val newsGuide = server.url("/news.xml").toString()
    val moviesGuide = server.url("/movies.xml").toString()
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    epgRepository.addEpgSource(imported.playlistId, newsGuide)
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    server.enqueue(MockResponse().setBody(guide("Movies", "Film")))
    epgRepository.addEpgSource(imported.playlistId, moviesGuide)
    server.enqueue(MockResponse().setBody(playlist("News", "Movies")))
    server.enqueue(MockResponse().setBody(guide("News", "Evening")))
    server.enqueue(MockResponse().setResponseCode(500))

    val result = epgRepository.refresh(imported.playlistId)

    val channels = epgRepository.observeChannels(imported.playlistId).first()
    assertTrue(result.epgError)
    assertEquals("Evening", channels.single { it.name == "News" }.currentProgram?.title)
    assertEquals("Film", channels.single { it.name == "Movies" }.currentProgram?.title)
    val sources = epgRepository.observePlaylists().first().single().epgSources
    assertEquals(false, sources.single { it.url == newsGuide }.loadFailed)
    assertEquals(true, sources.single { it.url == moviesGuide }.loadFailed)
  }

  @Test
  fun embeddedAndExternalEpgSources_areMerged() = runBlocking {
    val epgRepository = createEpgRepository()
    val m3u = "#EXTM3U url-tvg=\"${server.url("/embedded.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n" +
      "#EXTINF:-1 tvg-id=\"Movies\",Movies\nhttps://streams.test/movies.m3u8\n"
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    server.enqueue(MockResponse().setBody(guide("Movies", "Film")))

    val result = epgRepository.addEpgSource(imported.playlistId, server.url("/movies.xml").toString())

    val channels = epgRepository.observeChannels(imported.playlistId).first()
    assertTrue(!result.epgError)
    assertEquals("Morning", channels.single { it.name == "News" }.currentProgram?.title)
    assertEquals("Film", channels.single { it.name == "Movies" }.currentProgram?.title)
  }

  @Test
  fun overlappingEpgSources_keepIndependentProgramsWhenSourceIsDeleted() = runBlocking {
    val epgRepository = createEpgRepository()
    val m3u = "#EXTM3U url-tvg=\"${server.url("/embedded.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody(guide("News", "Embedded")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    server.enqueue(MockResponse().setBody(guide("News", "Embedded")))
    server.enqueue(
      MockResponse().setBody(
        guide(
          "News",
          "External",
          start = "19700101000030 +0000",
          stop = "19700101000230 +0000",
        ),
      ),
    )
    epgRepository.addEpgSource(imported.playlistId, server.url("/external.xml").toString())

    val overlappingPrograms = database.playlistDao().currentAndNextPrograms(imported.playlistId, 60_000L)

    assertEquals(2, overlappingPrograms.size)
    assertEquals(setOf("Embedded", "External"), overlappingPrograms.map { it.title }.toSet())
    assertEquals(
      "Embedded",
      epgRepository.observeChannels(imported.playlistId).first().single().currentProgram?.title,
    )
    val source = epgRepository.observePlaylists().first().single().epgSources.single()
    server.enqueue(MockResponse().setBody(guide("News", "Embedded")))
    epgRepository.deleteEpgSource(source.id)

    val remainingPrograms = database.playlistDao().currentAndNextPrograms(imported.playlistId, 60_000L)
    assertEquals(listOf("Embedded"), remainingPrograms.map { it.title })
    assertEquals(
      "Embedded",
      epgRepository.observeChannels(imported.playlistId).first().single().currentProgram?.title,
    )
  }

  @Test
  fun deletingLastExternalEpgSource_removesItsPrograms() = runBlocking {
    val epgRepository = createEpgRepository()
    server.enqueue(MockResponse().setBody(playlist("News")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString())
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    epgRepository.addEpgSource(imported.playlistId, server.url("/news.xml").toString())
    val source = epgRepository.observePlaylists().first().single().epgSources.single()

    epgRepository.deleteEpgSource(source.id)

    assertEquals(null, epgRepository.observeChannels(imported.playlistId).first().single().currentProgram)
    assertTrue(epgRepository.observePlaylists().first().single().epgSources.isEmpty())
  }

  @Test
  fun duplicateAndInvalidEpgUrls_areHandledWithoutReload() = runBlocking {
    val epgRepository = createEpgRepository()
    server.enqueue(MockResponse().setBody(playlist("News")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString())
    val guideUrl = server.url("/guide.xml").toString()
    server.enqueue(MockResponse().setBody(guide("News", "Morning")))
    epgRepository.addEpgSource(imported.playlistId, guideUrl)
    val requestCount = server.requestCount

    epgRepository.addEpgSource(imported.playlistId, guideUrl)

    assertEquals(requestCount, server.requestCount)
    assertEquals(1, epgRepository.observePlaylists().first().single().epgSources.size)
    val error = try {
      epgRepository.addEpgSource(imported.playlistId, "not a URL")
      null
    } catch (exception: PlaylistImportException) {
      exception.error
    }
    assertEquals(ru.alod.iptv.domain.model.ImportError.INVALID_FORMAT, error)
  }

  @Test
  fun duplicateChannels_preserveFavoriteWhenStreamTokenChanges() = runBlocking {
    fun playlist(token: String, reversed: Boolean = false): String {
      val paths = listOf("news", "news-hd").let { if (reversed) it.reversed() else it }
      return buildString {
        appendLine("#EXTM3U")
        paths.forEach { path ->
          appendLine("#EXTINF:-1 tvg-id=\"news\",News")
          appendLine("https://streams.test/$path.m3u8?token=$token")
        }
      }.trimEnd()
    }
    server.enqueue(MockResponse().setBody(playlist("old")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val original = initial.single { it.streamUrl.contains("/news.m3u8?") }
    repository.setFavorite(original.id, true)
    repository.setLastChannel(imported.playlistId, original.id)
    server.enqueue(MockResponse().setBody(playlist("new", reversed = true)))

    repository.refresh(imported.playlistId)

    val refreshed = repository.observeChannels(imported.playlistId).first()
    val matching = refreshed.single { it.streamUrl.contains("/news.m3u8?") }
    assertTrue(matching.isFavorite)
    assertEquals(original.id, matching.id)
    assertEquals(original.id, repository.observePlaylists().first().single().lastChannelId)
    assertTrue(!refreshed.single { it.streamUrl.contains("/news-hd.m3u8?") }.isFavorite)
  }

  @Test
  fun tokenRotation_preservesStreamSelectingQueryParametersAfterReorder() = runBlocking {
    fun playlist(token: String, reversed: Boolean = false): String {
      val channelIds = listOf(1, 2).let { if (reversed) it.reversed() else it }
      return buildString {
        appendLine("#EXTM3U")
        channelIds.forEach { channelId ->
          appendLine("#EXTINF:-1,Channel $channelId")
          appendLine("https://streams.test/play?channel=$channelId&token=$token")
        }
      }.trimEnd()
    }
    server.enqueue(MockResponse().setBody(playlist("old")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val first = initial.single { it.name == "Channel 1" }
    val second = initial.single { it.name == "Channel 2" }
    repository.setFavorite(first.id, true)
    repository.setLastChannel(imported.playlistId, first.id)
    server.enqueue(MockResponse().setBody(playlist("new", reversed = true)))

    repository.refresh(imported.playlistId)

    val refreshed = repository.observeChannels(imported.playlistId).first()
    val refreshedFirst = refreshed.single { it.name == "Channel 1" }
    assertEquals(first.id, refreshedFirst.id)
    assertTrue(refreshedFirst.isFavorite)
    assertEquals(second.id, refreshed.single { it.name == "Channel 2" }.id)
    assertEquals(first.id, repository.observePlaylists().first().single().lastChannelId)
  }

  @Test
  fun duplicateStableKeys_doNotTransferStateAcrossChangedStreams() = runBlocking {
    fun playlist(auth: String, reversed: Boolean = false): String {
      val channelIds = listOf(1, 2).let { if (reversed) it.reversed() else it }
      return buildString {
        appendLine("#EXTM3U")
        channelIds.forEach { channelId ->
          appendLine("#EXTINF:-1 tvg-id=\"news\" group-title=\"News\",News")
          appendLine("https://streams.test/play?channel=$channelId&auth=$auth")
        }
      }.trimEnd()
    }
    server.enqueue(MockResponse().setBody(playlist("old")))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val first = initial.single { it.streamUrl.contains("channel=1") }
    repository.setFavorite(first.id, true)
    repository.setLastChannel(imported.playlistId, first.id)
    server.enqueue(MockResponse().setBody(playlist("new", reversed = true)))

    repository.refresh(imported.playlistId)

    val refreshed = repository.observeChannels(imported.playlistId).first()
    assertTrue(refreshed.none { it.isFavorite })
    assertEquals(null, repository.observePlaylists().first().single().lastChannelId)
  }

  @Test
  fun replacedDuplicate_doesNotInheritRemovedChannelState() = runBlocking {
    fun playlist(vararg channelIds: Int): String = buildString {
      appendLine("#EXTM3U")
      channelIds.forEach { channelId ->
        appendLine("#EXTINF:-1 tvg-id=\"news\" group-title=\"News\",News")
        appendLine("https://streams.test/play?channel=$channelId&auth=old")
      }
    }.trimEnd()
    server.enqueue(MockResponse().setBody(playlist(1, 2)))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val initial = repository.observeChannels(imported.playlistId).first()
    val retained = initial.single { it.streamUrl.contains("channel=1") }
    val removed = initial.single { it.streamUrl.contains("channel=2") }
    repository.setFavorite(removed.id, true)
    repository.setLastChannel(imported.playlistId, removed.id)
    server.enqueue(MockResponse().setBody(playlist(1, 3)))

    repository.refresh(imported.playlistId)

    val refreshed = repository.observeChannels(imported.playlistId).first()
    assertEquals(retained.id, refreshed.single { it.streamUrl.contains("channel=1") }.id)
    val replacement = refreshed.single { it.streamUrl.contains("channel=3") }
    assertTrue(replacement.id != removed.id)
    assertTrue(!replacement.isFavorite)
    assertEquals(null, repository.observePlaylists().first().single().lastChannelId)
  }

  @Test
  fun refresh_deletesMoreThanSqliteVariableLimitInBatches() = runBlocking {
    val names = Array(1_001) { index -> "Channel$index" }
    server.enqueue(MockResponse().setBody(playlist(*names)))
    val imported = repository.importUrl("Test", server.url("/list.m3u").toString())
    val retained = repository.observeChannels(imported.playlistId).first().first()
    repository.setFavorite(retained.id, true)
    server.enqueue(MockResponse().setBody(playlist(retained.name)))

    repository.refresh(imported.playlistId)

    val refreshed = repository.observeChannels(imported.playlistId).first().single()
    assertEquals(retained.id, refreshed.id)
    assertTrue(refreshed.isFavorite)
  }

  @Test
  fun nextEpgProgram_usesEarliestNonOverlappingStartAcrossSources() = runBlocking {
    val epgRepository = createEpgRepository(clock = { 36_000_000L })
    val embeddedGuide = guide(
      "News",
      "Embedded at noon",
      start = "19700101120000 +0000",
      stop = "19700101123000 +0000",
    )
    val m3u = "#EXTM3U url-tvg=\"${server.url("/embedded.xml")}\"\n" +
      "#EXTINF:-1 tvg-id=\"News\",News\nhttps://streams.test/news.m3u8\n"
    server.enqueue(MockResponse().setBody(m3u))
    server.enqueue(MockResponse().setBody(embeddedGuide))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString(), confirmEpg = { true })
    server.enqueue(MockResponse().setBody(embeddedGuide))
    server.enqueue(
      MockResponse().setBody(
        guide(
          "News",
          "External at eleven",
          start = "19700101110000 +0000",
          stop = "19700101113000 +0000",
        ),
      ),
    )

    epgRepository.addEpgSource(imported.playlistId, server.url("/external.xml").toString())

    val channel = epgRepository.observeChannels(imported.playlistId).first().single()
    assertEquals("External at eleven", channel.nextProgram?.title)
  }

  @Test
  fun collectedChannels_useCurrentTimeWhenExternalEpgProgramsAreAdded() = runBlocking {
    var now = 59_000L
    val epgRepository = createEpgRepository(clock = { now })
    server.enqueue(MockResponse().setBody(playlist("News")))
    val imported = epgRepository.importUrl("Test", server.url("/list.m3u").toString())
    val initialObserved = CompletableDeferred<Unit>()
    val updated = async(Dispatchers.IO) {
      withTimeout(5_000) {
        epgRepository.observeChannels(imported.playlistId)
          .onEach { channels ->
            if (channels.single().currentProgram == null) initialObserved.complete(Unit)
          }
          .first { channels -> channels.single().currentProgram != null }
      }
    }
    withTimeout(5_000) { initialObserved.await() }
    now = 61_000L
    server.enqueue(
      MockResponse().setBody(
        guide(
          "News",
          "Morning",
          start = "19700101000100 +0000",
          stop = "19700101000200 +0000",
        ),
      ),
    )

    epgRepository.addEpgSource(imported.playlistId, server.url("/guide.xml").toString())

    assertEquals("Morning", updated.await().single().currentProgram?.title)
  }

  private fun createEpgRepository(clock: () -> Long = { 60_000L }): DefaultPlaylistRepository = DefaultPlaylistRepository(
    database,
    PlaylistSourceLoader(
      OkHttpClient(),
      ApplicationProvider.getApplicationContext<android.content.Context>().contentResolver,
    ),
    M3uParser(),
    clock = clock,
    epgLoader = ru.alod.iptv.data.epg.EpgLoader(OkHttpClient(), ru.alod.iptv.data.epg.XmlTvParser()),
  )

  private fun guide(
    channelId: String,
    title: String,
    start: String = "19700101000000 +0000",
    stop: String = "19700101000200 +0000",
  ): String = """
    <tv>
      <programme start="$start" stop="$stop" channel="$channelId"><title>$title</title></programme>
    </tv>
  """.trimIndent()

  private fun duplicatePlaylist(vararg names: String): String = buildString {
    append("#EXTM3U\n")
    names.forEach { name ->
      append("#EXTINF:-1 tvg-id=\"news\",$name\n")
      append("https://streams.test/$name.m3u8\n")
    }
  }

  private fun playlist(vararg names: String): String = buildString {
    append("#EXTM3U\n")
    names.forEachIndexed { index, name ->
      append("#EXTINF:-1 tvg-id=\"$name\",$name\n")
      append("https://streams.test/$name.m3u8\n")
    }
  }
}
