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
  private val epgLoader: EpgLoader,
) : PlaylistRepository {
  private val dao = database.playlistDao()

  override fun observePlaylists(): Flow<List<Playlist>> =
    dao.observePlaylists().map { playlists -> playlists.map(::toPlaylist) }

  override suspend fun addEpgSource(playlistId: Long, url: String): ImportResult {
    val playlist = dao.playlist(playlistId) ?: throw PlaylistImportException(ImportError.GENERIC)
    val sourceUrl = url.trim().toHttpUrlOrNull()?.toString()
      ?: throw PlaylistImportException(ImportError.INVALID_FORMAT)
    val insertedId = dao.insertEpgSource(EpgSourceEntity(playlistId = playlistId, url = sourceUrl))
    if (insertedId == -1L) return ImportResult(playlistId, 0, 0)
    return reloadEpg(playlist)
  }

  override suspend fun deleteEpgSource(sourceId: Long): ImportResult {
    val source = dao.epgSource(sourceId) ?: throw PlaylistImportException(ImportError.GENERIC)
    val playlist = dao.playlist(source.playlistId) ?: throw PlaylistImportException(ImportError.GENERIC)
    database.withTransaction {
      dao.deleteEpgSource(sourceId)
      dao.deletePrograms(playlist.id, externalEpgSourceKey(sourceId))
    }
    return reloadEpg(playlist)
  }

  private suspend fun reloadEpg(playlist: PlaylistEntity): ImportResult {
    val epg = loadEpg(playlist.location, playlist.epgUrl, playlist.epgEnabled, dao.epgSources(playlist.id))
    database.withTransaction {
      applyEpg(playlist.id, epg)
      dao.updateEpgStatus(
        playlistId = playlist.id,
        epgUpdatedAt = epg.updatedAt(playlist.epgUpdatedAt),
        epgLoadFailed = epg.embeddedSource?.failed == true,
      )
    }
    return ImportResult(playlist.id, 0, 0, epg.failed)
  }

  override fun observeChannels(playlistId: Long): Flow<List<Channel>> = combine(
    dao.observeChannels(playlistId),
    dao.observeProgramRevision(playlistId),
    clockTicks(),
  ) { channels, _, _ ->
    val now = clock()
    val programsByChannel = dao.currentAndNextPrograms(playlistId, now)
      .groupBy(ProgramEntity::channelTvgId)
    channels.map { channel ->
      val channelPrograms = channel.tvgId?.let(programsByChannel::get).orEmpty()
      val current = channelPrograms
        .filter { it.startMillis <= now && it.endMillis > now }
        .minWithOrNull(programSourceComparator)
      val next = nextProgram(channelPrograms.filter { it.startMillis > now })
      toChannel(channel, current, next)
    }
  }

  override suspend fun importUrl(
    name: String,
    url: String,
    confirmEpg: suspend () -> Boolean,
  ): ImportResult {
    val loaded = sourceLoader.loadUrl(url)
    val parsed = parsePlaylist(loaded.text)
    val epg = loadEpg(loaded.baseUrl, parsed.epgUrl, parsed.epgUrl != null && confirmEpg())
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
    val playlist = dao.playlist(playlistId) ?: throw PlaylistImportException(ImportError.GENERIC)
    val (text, playlistLocation) = when (playlist.sourceType) {
      PlaylistSource.URL.name -> sourceLoader.loadUrl(playlist.location).let { it.text to it.baseUrl }
      PlaylistSource.FILE.name -> sourceLoader.loadFile(playlist.location) to playlist.location
      else -> throw PlaylistImportException(ImportError.INVALID_FORMAT)
    }
    val parsed = parsePlaylist(text)
    val epg = loadEpg(
      playlistLocation,
      parsed.epgUrl ?: playlist.epgUrl,
      playlist.epgEnabled,
      dao.epgSources(playlist.id),
      previousEmbeddedUrl = playlist.epgUrl,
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
    previousEmbeddedUrl: String? = null,
  ): EpgLoadResult {
    val hasEmbeddedUrl = !rawUrl?.trim().isNullOrEmpty()
    val embeddedUrl = if (enabled) resolveEpgUrl(playlistLocation, rawUrl) else null
    val invalidEmbeddedSource = if (enabled && hasEmbeddedUrl && embeddedUrl == null) {
      EpgSourceResult(
        EpgSourceRequest(EMBEDDED_EPG_SOURCE_KEY, rawUrl.orEmpty()),
        failed = true,
      )
    } else {
      null
    }
    val requests = listOfNotNull(
      embeddedUrl?.let { EpgSourceRequest(EMBEDDED_EPG_SOURCE_KEY, it) },
    ) + externalSources.map { source ->
      EpgSourceRequest(externalEpgSourceKey(source.id), source.url, source.id)
    }
    if (requests.isEmpty() && invalidEmbeddedSource == null) return EpgLoadResult(enabled = enabled)
    val sources = requests.map { request ->
      try {
        EpgSourceResult(request, programs = epgLoader.load(request.url))
      } catch (exception: CancellationException) {
        throw exception
      } catch (_: Exception) {
        EpgSourceResult(request, failed = true)
      }
    }
    return EpgLoadResult(
      url = embeddedUrl ?: previousEmbeddedUrl.takeIf { invalidEmbeddedSource != null },
      enabled = enabled,
      sources = listOfNotNull(invalidEmbeddedSource) + sources,
    )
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
        epgEnabled = epg.enabled,
        epgUpdatedAt = epg.updatedAt(previous = null),
        epgLoadFailed = epg.embeddedSource?.failed == true,
      )
      val playlistId = dao.insertPlaylist(playlist)
      val ids = dao.insertChannels(parsed.toEntities(playlistId))
      applyEpg(playlistId, epg)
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
      val current = dao.playlist(playlist.id) ?: throw PlaylistImportException(ImportError.GENERIC)
      val previous = dao.channels(playlist.id)
      val entities = parsed.toEntities(playlist.id, previous)
      val retainedIds = entities.mapNotNullTo(mutableSetOf()) { entity ->
        entity.id.takeIf { it != 0L }
      }
      val removedIds = previous.mapNotNull { entity -> entity.id.takeIf { it !in retainedIds } }
      removedIds.chunked(CHANNEL_DELETE_BATCH_SIZE).forEach { dao.deleteChannels(it) }
      entities.filter { it.id != 0L }.forEach { dao.updateChannel(it) }
      dao.insertChannels(entities.filter { it.id == 0L })
      val lastChannelId = current.lastChannelId?.takeIf { id -> entities.any { it.id == id } }
      applyEpg(playlist.id, epg)
      dao.updateAfterImport(
        playlistId = playlist.id,
        name = current.name,
        updatedAt = clock(),
        skippedChannels = parsed.skippedChannels,
        lastChannelId = lastChannelId,
        epgUrl = epg.url,
        epgEnabled = epg.enabled,
        epgUpdatedAt = epg.updatedAt(current.epgUpdatedAt),
        epgLoadFailed = epg.embeddedSource?.failed == true,
      )
      ImportResult(playlist.id, entities.size, parsed.skippedChannels, epg.failed)
    }
  }

  private suspend fun applyEpg(playlistId: Long, epg: EpgLoadResult) {
    if (epg.embeddedSource == null) {
      dao.deletePrograms(playlistId, EMBEDDED_EPG_SOURCE_KEY)
    }
    epg.sources.forEach { source ->
      source.request.externalSourceId?.let { sourceId ->
        dao.updateEpgSourceStatus(sourceId, source.failed)
      }
      if (!source.failed) {
        dao.deletePrograms(playlistId, source.request.key)
        dao.insertPrograms(source.programs.toEntities(playlistId, source.request.key))
      }
    }
  }

  private fun EpgLoadResult.updatedAt(previous: Long?): Long? {
    val embedded = embeddedSource
    return when {
      embedded == null -> null
      embedded.failed -> previous
      else -> clock()
    }
  }

  private fun externalEpgSourceKey(sourceId: Long) = "external:$sourceId"

  private fun requireNotEmpty(parsed: ParsedPlaylist) {
    if (parsed.channels.isEmpty()) throw PlaylistImportException(ImportError.EMPTY)
  }

  private fun clockTicks(): Flow<Unit> = flow {
    while (true) {
      emit(Unit)
      delay(60_000)
    }
  }

  private fun List<ParsedEpgProgram>.toEntities(playlistId: Long, sourceKey: String): List<ProgramEntity> =
    map { program ->
      ProgramEntity(
        playlistId = playlistId,
        channelTvgId = program.channelId,
        title = program.title,
        description = program.description,
        startMillis = program.startMillis,
        endMillis = program.endMillis,
        sourceKey = sourceKey,
      )
    }

  private fun ParsedPlaylist.toEntities(
    playlistId: Long,
    previous: List<ChannelEntity> = emptyList(),
  ): List<ChannelEntity> {
    val baseKeys = channels.map { channel ->
      channelBaseKey(channel.tvgId, channel.streamUrl)
    }
    val duplicateBaseKeys = baseKeys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    val occurrences = mutableMapOf<String, Int>()
    val entities = channels.mapIndexed { index, channel ->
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
        position = index,
        stableKey = stableKey,
        name = channel.name,
        streamUrl = channel.streamUrl,
        logoUrl = channel.logoUrl,
        groupName = channel.groupName,
        tvgId = channel.tvgId,
        isFavorite = false,
      )
    }
    if (previous.isEmpty()) return entities
    val matches = matchChannels(entities, previous)
    val usedStableKeys = matches.filterNotNull().mapTo(mutableSetOf()) { previous[it].stableKey }
    return entities.mapIndexed { index, entity ->
      val previousIndex = matches[index]
      if (previousIndex != null) {
        val old = previous[previousIndex]
        entity.copy(id = old.id, stableKey = old.stableKey, isFavorite = old.isFavorite)
      } else {
        val baseStableKey = entity.stableKey
        var stableKey = baseStableKey
        var occurrence = 2
        while (!usedStableKeys.add(stableKey)) {
          stableKey = "$baseStableKey#$occurrence"
          occurrence++
        }
        entity.copy(stableKey = stableKey)
      }
    }
  }

  private fun matchChannels(
    entities: List<ChannelEntity>,
    previous: List<ChannelEntity>,
  ): List<Int?> {
    val matches = MutableList<Int?>(entities.size) { null }
    val matchedPrevious = mutableSetOf<Int>()
    fun match(uniqueOnly: Boolean = false, uniqueAcrossAll: Boolean = false, key: (ChannelEntity) -> Any) {
      val unmatchedEntities = entities.indices.filter { matches[it] == null }
        .groupBy { key(entities[it]) }
      val unmatchedPrevious = previous.indices.filter { it !in matchedPrevious }
        .groupBy { key(previous[it]) }
      val entityGroups = if (uniqueAcrossAll) entities.indices.groupBy { key(entities[it]) } else unmatchedEntities
      val previousGroups = if (uniqueAcrossAll) previous.indices.groupBy { key(previous[it]) } else unmatchedPrevious
      unmatchedEntities.forEach { (matchKey, entityIndices) ->
        val previousIndices = unmatchedPrevious[matchKey].orEmpty()
        if (uniqueOnly && (entityGroups[matchKey]?.size != 1 || previousGroups[matchKey]?.size != 1)) {
          return@forEach
        }
        entityIndices.zip(previousIndices).forEach { (entityIndex, previousIndex) ->
          matches[entityIndex] = previousIndex
          matchedPrevious += previousIndex
        }
      }
    }
    match { it.tvgId to it.streamUrl.trim() }
    match(uniqueOnly = true) { it.tvgId to it.streamUrl.streamIdentity() }
    match { Triple(it.stableKey, it.tvgId, it.streamUrl.streamIdentity()) }
    match(uniqueOnly = true, uniqueAcrossAll = true) { channelBaseKey(it.tvgId, it.streamUrl) }
    return matches
  }

  private fun channelBaseKey(tvgId: String?, streamUrl: String): String =
    tvgId?.let { "tvg:$it" } ?: "url:${streamUrl.trim()}"

  private fun String.streamIdentity(): String {
    val url = trim().toHttpUrlOrNull() ?: return trim().substringBefore('#')
    val builder = url.newBuilder().fragment(null)
    url.queryParameterNames
      .filter { it.equals("token", ignoreCase = true) }
      .forEach(builder::removeAllQueryParameters)
    return builder.build().toString()
  }

  private fun nextProgram(upcoming: List<ProgramEntity>): ProgramEntity? {
    val earliest = upcoming.minByOrNull(ProgramEntity::startMillis) ?: return null
    return upcoming.filter { candidate ->
      candidate.startMillis < earliest.endMillis && earliest.startMillis < candidate.endMillis
    }.minWithOrNull(programSourceComparator)
  }

  private fun ParsedChannel.duplicateKey(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    listOf(tvgId, name, groupName).forEach { value ->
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
    epgLoadFailed = entity.playlist.epgLoadFailed,
    epgSources = entity.epgSources.sortedBy(EpgSourceEntity::id).map { source ->
      EpgSource(source.id, source.playlistId, source.url, source.loadFailed)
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

  private data class EpgSourceRequest(
    val key: String,
    val url: String,
    val externalSourceId: Long? = null,
  )

  private data class EpgSourceResult(
    val request: EpgSourceRequest,
    val programs: List<ParsedEpgProgram> = emptyList(),
    val failed: Boolean = false,
  )

  private data class EpgLoadResult(
    val url: String? = null,
    val enabled: Boolean = false,
    val sources: List<EpgSourceResult> = emptyList(),
  ) {
    val embeddedSource: EpgSourceResult? get() = sources.firstOrNull { it.request.key == EMBEDDED_EPG_SOURCE_KEY }
    val failed: Boolean get() = sources.any(EpgSourceResult::failed)
  }

  private companion object {
    const val DEFAULT_PLAYLIST_NAME = "IPTV"
    const val EMBEDDED_EPG_SOURCE_KEY = "embedded"
    const val CHANNEL_DELETE_BATCH_SIZE = 900
    val programSourceComparator = compareBy<ProgramEntity>(
      { it.sourceKey != EMBEDDED_EPG_SOURCE_KEY },
      { it.sourceKey.substringAfter(':').toLongOrNull() ?: Long.MAX_VALUE },
    )
  }
}
