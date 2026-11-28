package ru.alod.iptv.data.epg

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import ru.alod.iptv.domain.model.ImportError
import ru.alod.iptv.domain.model.PlaylistImportException

class EpgLoader(
  private val client: OkHttpClient,
  private val parser: XmlTvParser,
) {
  suspend fun load(url: String): List<ParsedEpgProgram> = withContext(Dispatchers.IO) {
    val request = try {
      Request.Builder().url(url).build()
    } catch (exception: IllegalArgumentException) {
      throw PlaylistImportException(ImportError.INVALID_FORMAT, exception)
    }
    try {
      client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) throw PlaylistImportException(ImportError.HTTP)
        val body = response.body ?: throw PlaylistImportException(ImportError.EMPTY)
        BufferedInputStream(LimitedInputStream(body.byteStream(), MAXIMUM_COMPRESSED_BYTES)).use { compressed ->
          val content = if (compressed.isGzip()) GZIPInputStream(compressed) else compressed
          content.use {
            parser.parse(LimitedInputStream(content, MAXIMUM_XML_BYTES))
          }
        }
      }
    } catch (exception: PlaylistImportException) {
      throw exception
    } catch (exception: SocketTimeoutException) {
      throw PlaylistImportException(ImportError.TIMEOUT, exception)
    } catch (exception: IOException) {
      throw PlaylistImportException(ImportError.NETWORK, exception)
    } catch (exception: Exception) {
      throw PlaylistImportException(ImportError.INVALID_FORMAT, exception)
    }
  }

  private fun InputStream.isGzip(): Boolean {
    mark(2)
    val first = read()
    val second = read()
    reset()
    return first == 0x1f && second == 0x8b
  }

  private companion object {
    const val MAXIMUM_COMPRESSED_BYTES = 50 * 1024 * 1024
    const val MAXIMUM_XML_BYTES = 100 * 1024 * 1024
  }
}

private class LimitedInputStream(
  private val input: InputStream,
  private val limit: Int,
) : InputStream() {
  private var total = 0

  override fun read(): Int {
    val value = input.read()
    if (value >= 0) {
      total++
      if (total > limit) throw PlaylistImportException(ImportError.TOO_LARGE)
    }
    return value
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    val count = input.read(buffer, offset, minOf(length, limit - total + 1))
    if (count > 0) {
      total += count
      if (total > limit) throw PlaylistImportException(ImportError.TOO_LARGE)
    }
    return count
  }

  override fun close() = input.close()
}
