package ru.alod.iptv.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class ProgramRevision(
  val programCount: Int,
  val maxRowId: Long?,
)

@Dao
interface PlaylistDao {
  @Transaction
  @Query("SELECT * FROM playlists ORDER BY id")
  fun observePlaylists(): Flow<List<PlaylistWithEpgSources>>

  @Query("SELECT * FROM channels WHERE playlistId = :playlistId ORDER BY position")
  fun observeChannels(playlistId: Long): Flow<List<ChannelEntity>>

  @Query(
    "SELECT COUNT(*) AS programCount, MAX(rowid) AS maxRowId FROM programs WHERE playlistId = :playlistId",
  )
  fun observeProgramRevision(playlistId: Long): Flow<ProgramRevision>

  @Query(
    """
      SELECT program.*
      FROM programs AS program
      WHERE program.playlistId = :playlistId
        AND (
          (
            program.startMillis <= :now
            AND program.endMillis > :now
            AND program.startMillis = (
              SELECT MAX(currentProgram.startMillis)
              FROM programs AS currentProgram
              WHERE currentProgram.playlistId = program.playlistId
                AND currentProgram.channelTvgId = program.channelTvgId
                AND currentProgram.sourceKey = program.sourceKey
                AND currentProgram.startMillis <= :now
                AND currentProgram.endMillis > :now
            )
          )
          OR (
            program.startMillis > :now
            AND program.startMillis = (
              SELECT MIN(nextProgram.startMillis)
              FROM programs AS nextProgram
              WHERE nextProgram.playlistId = program.playlistId
                AND nextProgram.channelTvgId = program.channelTvgId
                AND nextProgram.sourceKey = program.sourceKey
                AND nextProgram.startMillis > :now
            )
          )
        )
      ORDER BY program.channelTvgId, program.startMillis
    """,
  )
  suspend fun currentAndNextPrograms(playlistId: Long, now: Long): List<ProgramEntity>

  @Query("SELECT * FROM playlists WHERE id = :playlistId")
  suspend fun playlist(playlistId: Long): PlaylistEntity?

  @Query("SELECT * FROM channels WHERE playlistId = :playlistId ORDER BY position")
  suspend fun channels(playlistId: Long): List<ChannelEntity>

  @Query("SELECT * FROM channels WHERE id = :channelId")
  suspend fun channel(channelId: Long): ChannelEntity?

  @Query("SELECT * FROM epg_sources WHERE playlistId = :playlistId ORDER BY id")
  suspend fun epgSources(playlistId: Long): List<EpgSourceEntity>

  @Query("SELECT * FROM epg_sources WHERE id = :sourceId")
  suspend fun epgSource(sourceId: Long): EpgSourceEntity?

  @Insert
  suspend fun insertPlaylist(playlist: PlaylistEntity): Long

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  suspend fun insertEpgSource(source: EpgSourceEntity): Long

  @Query("DELETE FROM epg_sources WHERE id = :sourceId")
  suspend fun deleteEpgSource(sourceId: Long)

  @Insert(onConflict = OnConflictStrategy.ABORT)
  suspend fun insertChannels(channels: List<ChannelEntity>): List<Long>

  @Update
  suspend fun updateChannel(channel: ChannelEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  suspend fun insertPrograms(programs: List<ProgramEntity>)

  @Query("DELETE FROM channels WHERE id IN (:channelIds)")
  suspend fun deleteChannels(channelIds: List<Long>)

  @Query("DELETE FROM programs WHERE playlistId = :playlistId")
  suspend fun deletePrograms(playlistId: Long)

  @Query("DELETE FROM programs WHERE playlistId = :playlistId AND sourceKey = :sourceKey")
  suspend fun deletePrograms(playlistId: Long, sourceKey: String)

  @Query("DELETE FROM playlists WHERE id = :playlistId")
  suspend fun deletePlaylist(playlistId: Long)

  @Query(
    "UPDATE playlists SET name = :name, updatedAt = :updatedAt, skippedChannels = :skippedChannels, " +
      "lastChannelId = :lastChannelId, epgUrl = :epgUrl, epgEnabled = :epgEnabled, " +
      "epgUpdatedAt = :epgUpdatedAt, epgLoadFailed = :epgLoadFailed WHERE id = :playlistId",
  )
  suspend fun updateAfterImport(
    playlistId: Long,
    name: String,
    updatedAt: Long,
    skippedChannels: Int,
    lastChannelId: Long?,
    epgUrl: String?,
    epgEnabled: Boolean,
    epgUpdatedAt: Long?,
    epgLoadFailed: Boolean,
  )

  @Query(
    "UPDATE playlists SET epgUpdatedAt = :epgUpdatedAt, epgLoadFailed = :epgLoadFailed " +
      "WHERE id = :playlistId",
  )
  suspend fun updateEpgStatus(playlistId: Long, epgUpdatedAt: Long?, epgLoadFailed: Boolean)

  @Query("UPDATE epg_sources SET loadFailed = :loadFailed WHERE id = :sourceId")
  suspend fun updateEpgSourceStatus(sourceId: Long, loadFailed: Boolean)

  @Query("UPDATE channels SET isFavorite = :isFavorite WHERE id = :channelId")
  suspend fun setFavorite(channelId: Long, isFavorite: Boolean)

  @Query(
    "UPDATE playlists SET lastChannelId = :channelId WHERE id = :playlistId " +
      "AND EXISTS (SELECT 1 FROM channels WHERE id = :channelId AND playlistId = :playlistId)",
  )
  suspend fun setLastChannel(playlistId: Long, channelId: Long)
}
