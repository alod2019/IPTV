package ru.alod.iptv.data.local

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

@Entity(tableName = "playlists")
data class PlaylistEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val name: String,
  val sourceType: String,
  val location: String,
  val updatedAt: Long?,
  val skippedChannels: Int,
  val lastChannelId: Long?,
  val epgUrl: String? = null,
  val epgEnabled: Boolean = false,
  val epgUpdatedAt: Long? = null,
  val epgLoadFailed: Boolean = false,
)

@Entity(
  tableName = "channels",
  foreignKeys = [
    ForeignKey(
      entity = PlaylistEntity::class,
      parentColumns = ["id"],
      childColumns = ["playlistId"],
      onDelete = ForeignKey.CASCADE,
    ),
  ],
  indices = [
    Index("playlistId"),
    Index("groupName"),
    Index("isFavorite"),
    Index(value = ["playlistId", "stableKey"], unique = true),
    Index(value = ["playlistId", "position"]),
  ],
)
data class ChannelEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val playlistId: Long,
  val position: Int,
  val stableKey: String,
  val name: String,
  val streamUrl: String,
  val logoUrl: String?,
  val groupName: String?,
  val tvgId: String?,
  val isFavorite: Boolean,
)

@Entity(
  tableName = "programs",
  primaryKeys = ["playlistId", "sourceKey", "channelTvgId", "startMillis"],
  foreignKeys = [
    ForeignKey(
      entity = PlaylistEntity::class,
      parentColumns = ["id"],
      childColumns = ["playlistId"],
      onDelete = ForeignKey.CASCADE,
    ),
  ],
  indices = [Index("playlistId"), Index(value = ["playlistId", "channelTvgId", "startMillis"])],
)
data class ProgramEntity(
  val playlistId: Long,
  val channelTvgId: String,
  val title: String,
  val description: String?,
  val startMillis: Long,
  val endMillis: Long,
  val sourceKey: String,
)

@Entity(
  tableName = "epg_sources",
  foreignKeys = [
    ForeignKey(
      entity = PlaylistEntity::class,
      parentColumns = ["id"],
      childColumns = ["playlistId"],
      onDelete = ForeignKey.CASCADE,
    ),
  ],
  indices = [Index(value = ["playlistId", "url"], unique = true)],
)
data class EpgSourceEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val playlistId: Long,
  val url: String,
  val loadFailed: Boolean = false,
)

data class PlaylistWithEpgSources(
  @Embedded val playlist: PlaylistEntity,
  @Relation(parentColumn = "id", entityColumn = "playlistId")
  val epgSources: List<EpgSourceEntity>,
)
