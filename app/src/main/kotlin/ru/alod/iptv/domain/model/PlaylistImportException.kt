package ru.alod.iptv.domain.model

enum class ImportError {
  NETWORK,
  TIMEOUT,
  HTTP,
  INVALID_FORMAT,
  EMPTY,
  TOO_LARGE,
  FILE_ACCESS,
  GENERIC,
}

class PlaylistImportException(
  val error: ImportError,
  cause: Throwable? = null,
) : Exception(cause)
