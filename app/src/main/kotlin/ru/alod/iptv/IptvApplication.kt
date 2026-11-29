package ru.alod.iptv

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory

open class IptvApplication : Application(), SingletonImageLoader.Factory {
  lateinit var container: AppContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = createContainer()
  }

  override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
    .components {
      add(OkHttpNetworkFetcherFactory(callFactory = { container.httpClient }))
    }
    .build()

  protected open fun createContainer(): AppContainer = AppContainer(this)
}
