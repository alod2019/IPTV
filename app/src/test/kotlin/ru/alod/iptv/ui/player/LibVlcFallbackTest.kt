package ru.alod.iptv.ui.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibVlcFallbackTest {
  @Test
  fun unsupportedStreamErrors_enableLibVlcFallback() {
    val errorCodes = listOf(
      PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
      PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
      PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
      PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
      PlaybackException.ERROR_CODE_DECODING_FAILED,
      PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
      PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    )

    errorCodes.forEach { errorCode ->
      assertTrue("Expected fallback for error $errorCode", errorCode.isLibVlcFallbackError())
    }
  }

  @Test
  fun networkMalformedAndGenericErrors_keepNativeErrorHandling() {
    val errorCodes = listOf(
      PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
      PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
      PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
      PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
      PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
      PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
      PlaybackException.ERROR_CODE_UNSPECIFIED,
    )

    errorCodes.forEach { errorCode ->
      assertFalse("Unexpected fallback for error $errorCode", errorCode.isLibVlcFallbackError())
    }
  }
}
