package com.luzhiev.voicelift

import android.app.Application
import rikka.shizuku.Shizuku

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Shizuku hands its connection to VoiceLift whenever Shizuku starts (also right after the
        // phone turns on, with an auto-starting Shizuku): that's the moment to bring the engine back.
        Shizuku.addBinderReceivedListenerSticky { AutoStart.kick(this) }
        Shizuku.addBinderDeadListener { AutoStart.shizukuGone() }
    }
}
