package ru.alod.iptv.ui.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class StreamMediaItemFactory(
  private val client: OkHttpClient,
) {
  suspend fun create(streamUrl: String): MediaItem {
    val inferredType = Util.inferContentType(Uri.parse(streamUrl))
    val mimeType = when (inferredType) {
      C.CONTENT_TYPE_HLS -> MimeTypes.APPLICATION_M3U8
      C.CONTENT_TYPE_DASH -> MimeTypes.APPLICATION_MPD
      C.CONTENT_TYPE_OTHER -> probeMimeType(streamUrl)
      else -> null
    }
    return MediaItem.Builder()
      .setUri(streamUrl)
      .setMimeType(mimeType)
      .build()
  }

  private suspend fun probeMimeType(streamUrl: String): String? = withContext(Dispatchers.IO) {
    val headContentType = runCatching {
      client.newCall(Request.Builder().url(streamUrl).head().build()).execute().use { response ->
        response.header("Content-Type").toStreamMimeType()
      }
    }.getOrNull()
    if (headContentType != null) return@withContext headContentType

    runCatching {
      client.newCall(Request.Builder().url(streamUrl).build()).execute().use { response ->
        response.header("Content-Type").toStreamMimeType()
          ?: sniffMimeType(response.peekBody(MAXIMUM_SNIFF_BYTES).string())
      }
    }.getOrNull()
  }

  private fun String?.toStreamMimeType(): String? = when (
    this?.substringBefore(';')?.trim()?.lowercase()
  ) {
    "application/vnd.apple.mpegurl",
    "application/x-mpegurl",
    "application/mpegurl",
    "audio/mpegurl",
    "audio/x-mpegurl",
    -> MimeTypes.APPLICATION_M3U8
    "application/dash+xml" -> MimeTypes.APPLICATION_MPD
    else -> null
  }

  private fun sniffMimeType(content: String): String? {
    val value = content.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return when {
      value.startsWith("#EXTM3U") -> MimeTypes.APPLICATION_M3U8
      value.contains("<MPD", ignoreCase = true) -> MimeTypes.APPLICATION_MPD
      else -> null
    }
  }

  private companion object {
    const val MAXIMUM_SNIFF_BYTES = 8 * 1024L
  }
}
