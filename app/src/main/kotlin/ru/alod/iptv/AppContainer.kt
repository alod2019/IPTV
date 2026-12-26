package ru.alod.iptv

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import ru.alod.iptv.data.DefaultPlaylistRepository
import ru.alod.iptv.data.epg.EpgLoader
import ru.alod.iptv.data.epg.XmlTvParser
import ru.alod.iptv.data.local.IptvDatabase
import ru.alod.iptv.data.m3u.M3uParser
import ru.alod.iptv.data.source.PlaylistSourceLoader
import ru.alod.iptv.domain.repository.PlaylistRepository
import ru.alod.iptv.ui.player.LibVlcPlayer
import ru.alod.iptv.ui.player.StreamMediaItemFactory

@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class AppContainer(
  context: Context,
  database: IptvDatabase? = null,
) {
  internal val httpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(120, TimeUnit.SECONDS)
    .build()

  private val database: IptvDatabase = database ?: IptvDatabase.create(context)

  private val streamUserAgent = Util.getUserAgent(context, context.getString(R.string.app_name))

  val mediaItemFactory = StreamMediaItemFactory(httpClient, streamUserAgent)
  val mediaSourceFactory = DefaultMediaSourceFactory(
    DefaultHttpDataSource.Factory()
      .setAllowCrossProtocolRedirects(true)
      .setUserAgent(streamUserAgent)
      .setConnectTimeoutMs(15_000)
      .setReadTimeoutMs(30_000),
  )

  val libVlcPlayerFactory: () -> Player = {
    LibVlcPlayer(context, streamUserAgent)
  }

  val repository: PlaylistRepository = DefaultPlaylistRepository(
    database = this.database,
    sourceLoader = PlaylistSourceLoader(httpClient, context.contentResolver),
    parser = M3uParser(),
    epgLoader = EpgLoader(httpClient, XmlTvParser()),
  )
}
