package ru.alod.iptv

import android.content.Context
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import ru.alod.iptv.data.DefaultPlaylistRepository
import ru.alod.iptv.data.epg.EpgLoader
import ru.alod.iptv.data.epg.XmlTvParser
import ru.alod.iptv.data.local.IptvDatabase
import ru.alod.iptv.data.m3u.M3uParser
import ru.alod.iptv.data.source.PlaylistSourceLoader
import ru.alod.iptv.domain.repository.PlaylistRepository
import ru.alod.iptv.ui.player.StreamMediaItemFactory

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

  val mediaItemFactory = StreamMediaItemFactory(httpClient)

  val repository: PlaylistRepository = DefaultPlaylistRepository(
    database = this.database,
    sourceLoader = PlaylistSourceLoader(httpClient, context.contentResolver),
    parser = M3uParser(),
    epgLoader = EpgLoader(httpClient, XmlTvParser()),
  )
}
