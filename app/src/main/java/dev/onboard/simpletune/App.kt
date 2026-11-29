package dev.onboard.simpletune

import android.app.Application
import dev.onboard.simpletune.data.Settings

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Settings.init(this)
    }
}
