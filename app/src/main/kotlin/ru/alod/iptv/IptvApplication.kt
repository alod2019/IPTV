package ru.alod.iptv

import android.app.Application

open class IptvApplication : Application() {
  lateinit var container: AppContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = createContainer()
  }

  protected open fun createContainer(): AppContainer = AppContainer(this)
}
