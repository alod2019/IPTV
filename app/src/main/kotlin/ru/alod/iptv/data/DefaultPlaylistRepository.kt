package ru.alod.iptv.data

import androidx.room.withTransaction
import java.io.StringReader
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import ru.alod.iptv.data.epg.EpgLoader
import ru.alod.iptv.data.epg.ParsedEpgProgram
import ru.alod.iptv.data.local.ChannelEntity
import ru.alod.iptv.data.local.EpgSourceEntity
import ru.alod.iptv.data.local.IptvDatabase
import ru.alod.iptv.data.local.PlaylistEntity
import ru.alod.iptv.data.local.PlaylistWithEpgSources
import ru.alod.iptv.data.local.ProgramEntity
import ru.alod.iptv.data.m3u.M3uParser
import ru.alod.iptv.data.m3u.ParsedChannel
import ru.alod.iptv.data.m3u.ParsedPlaylist
import ru.alod.iptv.data.source.PlaylistSourceLoader
import ru.alod.iptv.domain.model.Channel
import ru.alod.iptv.domain.model.EpgSource
import ru.alod.iptv.domain.model.ImportError
import ru.alod.iptv.domain.model.ImportResult
import ru.alod.iptv.domain.model.Playlist
import ru.alod.iptv.domain.model.PlaylistImportException
import ru.alod.iptv.domain.model.PlaylistSource
import ru.alod.iptv.domain.model.Program
import ru.alod.iptv.domain.repository.PlaylistRepository

class DefaultPlaylistRepository(
  private val database: IptvDatabase,
  private val sourceLoader: PlaylistSourceLoader,
  private val parser: M3uParser,
  private val clock: () -> Long = System::currentTimeMillis,
  private val epgLoader: EpgLoader? = null,
) : PlaylistRepository {
  private val dao = database.playlistDao()

  override fun observePlaylists(): Flow<List<Playlist>> =
    dao.observePlaylists().map { playlists -> playlists.map(::toPlaylist) }

  override suspend fun addEpgSource(playlistId: Long, url: String): ImportResult {
    val playlist = dao.playlist(playlistId) ?: throw PlaylistImportException(ImportError.FILE_ACCESS)
    val sourceUrl = url.trim().toHttpUrlOrNull()?.toString()
      ?: throw PlaylistImportException(ImportError.INVALID_FORMAT)
    val insertedId = dao.insertEpgSource(EpgSourceEntity(playlistId = playlistId, url = sourceUrl))
    if (insertedId == -1L) return ImportResult(playlistId, 0, 0)
    return reloadEpg(playlist)
  }

  override suspend fun deleteEpgSource(sourceId: Long): ImportResult {
    val source = dao.epgSource(sourceId) ?: throw PlaylistImportException(ImportError.FILE_ACCESS)
    val playlist = dao.playlist(source.playlistId) ?: throw PlaylistImportException(ImportError.FILE_ACCESS)
    dao.deleteEpgSource(sourceId)
    return reloadEpg(playlist)
  }

  private suspend fun reloadEpg(playlist: PlaylistEntity): ImportResult {
    val epg = loadEpg(playlist.location, playlist.epgUrl, playlist.epgEnabled, dao.epgSources(playlist.id))
    database.withTransaction {
      if (!epg.hasSources || !epg.failed) {
        dao.deletePrograms(playlist.id)
        dao.insertPrograms(epg.programs.toEntities(playlist.id))
      }
      dao.updateEpgUpdatedAt(
        playlistId = playlist.id,
        epgUpdatedAt = when {
          !epg.hasSources -> null
          epg.failed -> playlist.epgUpdatedAt
          else -> clock()
        },
      )
    }
    return ImportResult(playlist.id, 0, 0, epg.failed)
  }

  override fun observeChannels(playlistId: Long): Flow<List<Channel>> = combine(
    dao.observeChannels(playlistId),
    clockTicks(),
  ) { channels, now ->
    val programsByChannel = dao.currentAndNextPrograms(playlistId, now)
      .groupBy(ProgramEntity::channelTvgId)
    channels.map { channel ->
      val channelPrograms = channel.tvgId?.let(programsByChannel::get).orEmpty()
      val current = channelPrograms.firstOrNull { it.startMillis <= now && it.endMillis > now }
      val next = channelPrograms.firstOrNull { it.startMillis > now }
      toChannel(channel, current, next)
    }
  }

  override suspend fun importUrl(
    name: String,
    url: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult {
    val parsed = parsePlaylist(sourceLoader.loadUrl(url))
    val epg = loadEpg(url, parsed.epgUrl, parsed.epgUrl != null && confirmEpg())
    return createPlaylist(name, PlaylistSource.URL, url.trim(), parsed, epg)
  }

  override suspend fun importFile(
    name: String,
    uri: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult {
    val parsed = parsePlaylist(sourceLoader.loadFile(uri))
    val epg = loadEpg(uri, parsed.epgUrl, parsed.epgUrl != null && confirmEpg())
    return createPlaylist(name, PlaylistSource.FILE, uri, parsed, epg)
  }

  override suspend fun refresh(playlistId: Long): ImportResult {
    val playlist = dao.playlist(playlistId) ?: throw PlaylistImportException(ImportError.FILE_ACCESS)
    val text = when (playlist.sourceType) {
      PlaylistSource.URL.name -> sourceLoader.loadUrl(playlist.location)
      PlaylistSource.FILE.name -> sourceLoader.loadFile(playlist.location)
      else -> throw PlaylistImportException(ImportError.INVALID_FORMAT)
    }
    val parsed = parsePlaylist(text)
    val epg = loadEpg(
      playlist.location,
      parsed.epgUrl ?: playlist.epgUrl,
      playlist.epgEnabled,
      dao.epgSources(playlist.id),
    )
    return replaceChannels(playlist, parsed, epg)
  }

  override suspend fun deletePlaylist(playlistId: Long) = dao.deletePlaylist(playlistId)

  override suspend fun setFavorite(channelId: Long, isFavorite: Boolean) =
    dao.setFavorite(channelId, isFavorite)

  override suspend fun setLastChannel(playlistId: Long, channelId: Long) =
    dao.setLastChannel(playlistId, channelId)

  override suspend fun getChannel(channelId: Long): Channel? = dao.channel(channelId)?.let { toChannel(it) }

  private suspend fun parsePlaylist(text: String): ParsedPlaylist = withContext(Dispatchers.Default) {
    parser.parse(StringReader(text))
  }

  private suspend fun loadEpg(
    playlistLocation: String,
    rawUrl: String?,
    enabled: Boolean,
    externalSources: List<EpgSourceEntity> = emptyList(),
  ): EpgLoadResult {
    val embeddedUrl = if (enabled) resolveEpgUrl(playlistLocation, rawUrl) else null
    val urls = listOfNotNull(embeddedUrl) + externalSources.map(EpgSourceEntity::url)
    if (urls.isEmpty()) return EpgLoadResult()
    if (epgLoader == null) return EpgLoadResult(url = embeddedUrl, hasSources = true)
    val programs = mutableListOf<ParsedEpgProgram>()
    for (url in urls) {
      try {
        programs += epgLoader.load(url)
      } catch (exception: CancellationException) {
        throw exception
      } catch (_: Exception) {
        return EpgLoadResult(url = embeddedUrl, hasSources = true, failed = true)
      }
    }
    return EpgLoadResult(url = embeddedUrl, hasSources = true, programs = programs)
  }

  private fun resolveEpgUrl(playlistLocation: String, rawUrl: String?): String? {
    val value = rawUrl?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return runCatching {
      val uri = URI(value)
      if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
        value
      } else {
        URI(playlistLocation).resolve(uri).toString().takeIf {
          it.startsWith("http://") || it.startsWith("https://")
        }
      }
    }.getOrNull()
  }

  private suspend fun createPlaylist(
    name: String,
    source: PlaylistSource,
    location: String,
    parsed: ParsedPlaylist,
    epg: EpgLoadResult,
  ): ImportResult {
    requireNotEmpty(parsed)
    return database.withTransaction {
      val playlist = PlaylistEntity(
        name = name.trim().ifBlank { DEFAULT_PLAYLIST_NAME },
        sourceType = source.name,
        location = location,
        updatedAt = clock(),
        skippedChannels = parsed.skippedChannels,
        lastChannelId = null,
        epgUrl = epg.url,
        epgEnabled = epg.url != null,
        epgUpdatedAt = if (epg.failed || epg.url == null) null else clock(),
      )
      val playlistId = dao.insertPlaylist(playlist)
      val ids = dao.insertChannels(parsed.toEntities(playlistId))
      if (epg.url != null && !epg.failed) {
        dao.insertPrograms(epg.programs.toEntities(playlistId))
      }
      ImportResult(playlistId, ids.size, parsed.skippedChannels, epg.failed)
    }
  }

  private suspend fun replaceChannels(
    playlist: PlaylistEntity,
    parsed: ParsedPlaylist,
    epg: EpgLoadResult,
  ): ImportResult {
    requireNotEmpty(parsed)
    return database.withTransaction {
      val current = dao.playlist(playlist.id) ?: throw PlaylistImportException(ImportError.FILE_ACCESS)
      val previous = dao.channels(playlist.id)
      val favorites = previous.filter { it.isFavorite }.mapTo(mutableSetOf()) { it.stableKey }
      val lastStableKey = previous.firstOrNull { it.id == current.lastChannelId }?.stableKey
      dao.deleteChannels(playlist.id)
      val entities = parsed.toEntities(playlist.id, favorites)
      val ids = dao.insertChannels(entities)
      val lastChannelId = entities.indices.firstOrNull { entities[it].stableKey == lastStableKey }?.let(ids::get)
      if (!epg.hasSources || !epg.failed) {
        dao.deletePrograms(playlist.id)
        dao.insertPrograms(epg.programs.toEntities(playlist.id))
      }
      dao.updateAfterImport(
        playlistId = playlist.id,
        name = current.name,
        updatedAt = clock(),
        skippedChannels = parsed.skippedChannels,
        lastChannelId = lastChannelId,
        epgUrl = epg.url,
        epgEnabled = epg.url != null,
        epgUpdatedAt = when {
          !epg.hasSources -> null
          epg.failed -> current.epgUpdatedAt
          else -> clock()
        },
      )
      ImportResult(playlist.id, ids.size, parsed.skippedChannels, epg.failed)
    }
  }

  private fun requireNotEmpty(parsed: ParsedPlaylist) {
    if (parsed.channels.isEmpty()) throw PlaylistImportException(ImportError.EMPTY)
  }

  private fun clockTicks(): Flow<Long> = flow {
    while (true) {
      emit(clock())
      delay(60_000)
    }
  }

  private fun List<ParsedEpgProgram>.toEntities(playlistId: Long): List<ProgramEntity> = map { program ->
    ProgramEntity(
      playlistId = playlistId,
      channelTvgId = program.channelId,
      title = program.title,
      description = program.description,
      startMillis = program.startMillis,
      endMillis = program.endMillis,
    )
  }

  private fun ParsedPlaylist.toEntities(
    playlistId: Long,
    favorites: Set<String> = emptySet(),
  ): List<ChannelEntity> {
    val baseKeys = channels.map { channel ->
      channel.tvgId?.let { "tvg:$it" } ?: "url:${channel.streamUrl.trim()}"
    }
    val duplicateBaseKeys = baseKeys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    val occurrences = mutableMapOf<String, Int>()
    return channels.mapIndexed { index, channel ->
      val baseKey = baseKeys[index]
      val identityKey = if (baseKey in duplicateBaseKeys) {
        "duplicate:${channel.duplicateKey()}"
      } else {
        baseKey
      }
      val occurrence = (occurrences[identityKey] ?: 0) + 1
      occurrences[identityKey] = occurrence
      val stableKey = if (occurrence == 1) identityKey else "$identityKey#$occurrence"
      ChannelEntity(
        playlistId = playlistId,
        stableKey = stableKey,
        name = channel.name,
        streamUrl = channel.streamUrl,
        logoUrl = channel.logoUrl,
        groupName = channel.groupName,
        tvgId = channel.tvgId,
        isFavorite = stableKey in favorites,
      )
    }
  }

  private fun ParsedChannel.duplicateKey(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    listOf(tvgId, streamUrl.trim(), name, groupName).forEach { value ->
      digest.update((value?.length?.toString() ?: "-1").toByteArray(Charsets.UTF_8))
      digest.update(':'.code.toByte())
      value?.let { digest.update(it.toByteArray(Charsets.UTF_8)) }
    }
    return digest.digest().joinToString("") { byte ->
      byte.toInt().and(0xff).toString(16).padStart(2, '0')
    }
  }

  private fun toPlaylist(entity: PlaylistWithEpgSources) = Playlist(
    id = entity.playlist.id,
    name = entity.playlist.name,
    source = PlaylistSource.valueOf(entity.playlist.sourceType),
    location = entity.playlist.location,
    updatedAt = entity.playlist.updatedAt,
    skippedChannels = entity.playlist.skippedChannels,
    lastChannelId = entity.playlist.lastChannelId,
    epgUrl = entity.playlist.epgUrl,
    epgEnabled = entity.playlist.epgEnabled,
    epgSources = entity.epgSources.sortedBy(EpgSourceEntity::id).map { source ->
      EpgSource(source.id, source.playlistId, source.url)
    },
  )

  private fun toChannel(
    entity: ChannelEntity,
    current: ProgramEntity? = null,
    next: ProgramEntity? = null,
  ) = Channel(
    id = entity.id,
    playlistId = entity.playlistId,
    stableKey = entity.stableKey,
    name = entity.name,
    streamUrl = entity.streamUrl,
    logoUrl = entity.logoUrl,
    groupName = entity.groupName,
    tvgId = entity.tvgId,
    isFavorite = entity.isFavorite,
    currentProgram = current?.toProgram(),
    nextProgram = next?.toProgram(),
  )

  private fun ProgramEntity.toProgram() = Program(
    title = title,
    description = description,
    startMillis = startMillis,
    endMillis = endMillis,
  )

  private data class EpgLoadResult(
    val url: String? = null,
    val hasSources: Boolean = url != null,
    val programs: List<ParsedEpgProgram> = emptyList(),
    val failed: Boolean = false,
  )

  private companion object {
    const val DEFAULT_PLAYLIST_NAME = "IPTV"
  }
}
