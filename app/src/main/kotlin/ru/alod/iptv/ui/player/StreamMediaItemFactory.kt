package ru.alod.iptv.ui.player

import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class StreamMediaItemFactory(
  private val client: OkHttpClient,
  private val userAgent: String? = null,
) {
  suspend fun create(streamUrl: String): MediaItem {
    val inferredType = Util.inferContentType(streamUrl.toUri())
    val mimeType = when (inferredType) {
      C.CONTENT_TYPE_HLS -> MimeTypes.APPLICATION_M3U8
      C.CONTENT_TYPE_DASH -> MimeTypes.APPLICATION_MPD
      C.CONTENT_TYPE_OTHER -> if (streamUrl.hasKnownProgressiveExtension()) {
        null
      } else {
        probeMimeType(streamUrl)
      }
      else -> null
    }
    return MediaItem.Builder()
      .setUri(streamUrl)
      .setMimeType(mimeType)
      .build()
  }

  private suspend fun probeMimeType(streamUrl: String): String? {
    val headResult = try {
      execute(requestBuilder(streamUrl).head().build()) { response ->
        if (!response.isSuccessful) {
          ProbeResult(probeBody = true)
        } else {
          val contentType = response.header("Content-Type")
          val mimeType = contentType.toStreamMimeType()
          ProbeResult(
            mimeType = mimeType,
            probeBody = mimeType == null && contentType.canContainManifest(),
          )
        }
      }
    } catch (exception: CancellationException) {
      throw exception
    } catch (_: Exception) {
      return null
    }
    headResult.mimeType?.let { return it }
    if (!headResult.probeBody) return null

    return try {
      execute(requestBuilder(streamUrl).build()) { response ->
        if (!response.isSuccessful) return@execute null
        val contentType = response.header("Content-Type")
        contentType.toStreamMimeType()?.let { return@execute it }
        if (!contentType.canContainManifest()) return@execute null
        sniffMimeType(response.peekBody(MAXIMUM_SNIFF_BYTES).string())
      }
    } catch (exception: CancellationException) {
      throw exception
    } catch (_: Exception) {
      null
    }
  }

  private suspend fun <T> execute(request: Request, block: (Response) -> T): T = coroutineScope {
    val call = client.newCall(request)
    val cancellationJob = launch {
      try {
        awaitCancellation()
      } finally {
        call.cancel()
      }
    }
    try {
      withContext(Dispatchers.IO) {
        call.execute().use { response -> block(response) }
      }
    } finally {
      cancellationJob.cancel()
    }
  }

  private fun requestBuilder(streamUrl: String): Request.Builder = Request.Builder()
    .url(streamUrl)
    .apply {
      if (!userAgent.isNullOrBlank()) header("User-Agent", userAgent)
    }

  private fun String?.toStreamMimeType(): String? = when (normalizedContentType()) {
    "application/vnd.apple.mpegurl",
    "application/x-mpegurl",
    "application/mpegurl",
    "audio/mpegurl",
    "audio/x-mpegurl",
    "text/vnd.apple.mpegurl",
    "text/mpegurl",
    "text/x-mpegurl",
    -> MimeTypes.APPLICATION_M3U8
    "application/dash+xml" -> MimeTypes.APPLICATION_MPD
    else -> null
  }

  private fun String?.canContainManifest(): Boolean {
    val contentType = normalizedContentType() ?: return true
    return contentType.isEmpty() || contentType.startsWith("text/") || contentType in setOf(
      "application/octet-stream",
      "binary/octet-stream",
      "application/xml",
    )
  }

  private fun String?.normalizedContentType(): String? = this?.substringBefore(';')?.trim()?.lowercase()

  private fun String.hasKnownProgressiveExtension(): Boolean {
    val extension = this.toUri()
      .lastPathSegment
      ?.substringAfterLast('.', "")
      ?.lowercase()
      ?: return false
    return extension in PROGRESSIVE_EXTENSIONS
  }

  private fun sniffMimeType(content: String): String? {
    val value = content.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return when {
      value.startsWith("#EXTM3U") -> MimeTypes.APPLICATION_M3U8
      value.contains("<MPD", ignoreCase = true) -> MimeTypes.APPLICATION_MPD
      else -> null
    }
  }

  private data class ProbeResult(
    val mimeType: String? = null,
    val probeBody: Boolean = false,
  )

  private companion object {
    const val MAXIMUM_SNIFF_BYTES = 8 * 1024L
    val PROGRESSIVE_EXTENSIONS = setOf(
      "aac",
      "ac3",
      "ec3",
      "flac",
      "flv",
      "m4a",
      "m4v",
      "mkv",
      "mp3",
      "mp4",
      "mpeg",
      "mpg",
      "oga",
      "ogg",
      "opus",
      "ts",
      "wav",
      "webm",
    )
  }
}
