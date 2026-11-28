package com.luzhiev.voicelift

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Phone turned on (or VoiceLift was updated): bring the engine back if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        AutoStart.kick(context) { runCatching { pending.finish() } }
    }
}
