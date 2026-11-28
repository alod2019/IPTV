package ru.alod.iptv

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.runner.AndroidJUnitRunner
import ru.alod.iptv.data.local.IptvDatabase

class TestIptvApplication : IptvApplication() {
  override fun createContainer(): AppContainer = AppContainer(
    this,
    Room.inMemoryDatabaseBuilder(this, IptvDatabase::class.java).build(),
  )
}

class TestApplicationRunner : AndroidJUnitRunner() {
  override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application =
    super.newApplication(cl, TestIptvApplication::class.java.name, context)
}
