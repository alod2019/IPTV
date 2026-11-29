package ru.alod.iptv.ui.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Util
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
    try {
      execute(Request.Builder().url(streamUrl).head().build()).use { response ->
        if (response.isSuccessful) {
          val contentType = response.header("Content-Type")
          contentType.toStreamMimeType()?.let { return@withContext it }
          if (!contentType.canContainManifest()) return@withContext null
        }
      }
    } catch (exception: CancellationException) {
      throw exception
    } catch (_: Exception) {
    }

    try {
      execute(Request.Builder().url(streamUrl).build()).use { response ->
        if (!response.isSuccessful) return@withContext null
        val contentType = response.header("Content-Type")
        contentType.toStreamMimeType()?.let { return@withContext it }
        if (!contentType.canContainManifest()) return@withContext null
        sniffMimeType(response.peekBody(MAXIMUM_SNIFF_BYTES).string())
      }
    } catch (exception: CancellationException) {
      throw exception
    } catch (_: Exception) {
      null
    }
  }

  private suspend fun execute(request: Request): Response {
    val call = client.newCall(request)
    return suspendCancellableCoroutine { continuation ->
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
          continuation.resume(response) { _, cancelledResponse, _ ->
            cancelledResponse.close()
          }
        }
      })
    }
  }

  private fun String?.toStreamMimeType(): String? = when (normalizedContentType()) {
    "application/vnd.apple.mpegurl",
    "application/x-mpegurl",
    "application/mpegurl",
    "audio/mpegurl",
    "audio/x-mpegurl",
    -> MimeTypes.APPLICATION_M3U8
    "application/dash+xml" -> MimeTypes.APPLICATION_MPD
    else -> null
  }

  private fun String?.canContainManifest(): Boolean = when (normalizedContentType()) {
    null,
    "",
    "application/octet-stream",
    "binary/octet-stream",
    "text/plain",
    "application/xml",
    "text/xml",
    -> true
    else -> false
  }

  private fun String?.normalizedContentType(): String? = this?.substringBefore(';')?.trim()?.lowercase()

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
