package com.luzhiev.voicelift

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku

/**
 * Start on boot, app side. The engine itself remembers it was on (see VoiceService "Start on
 * boot") and starts itself as soon as it's created. All the app has to do after a restart is ask
 * Shizuku to create it: at boot (BootReceiver) and whenever Shizuku comes up (App).
 */
object AutoStart {
    const val PREF = "bootStart"

    private val main = Handler(Looper.getMainLooper())
    private var args: Shizuku.UserServiceArgs? = null
    @Volatile private var bound = false
    private var onDone: (() -> Unit)? = null

    /** The one engine description used everywhere, so Shizuku always sees the same engine. */
    fun args(ctx: Context): Shizuku.UserServiceArgs = synchronized(this) {
        args ?: Shizuku.UserServiceArgs(ComponentName(ctx.packageName, VoiceService::class.java.name))
            .daemon(true)
            .processNameSuffix("voice")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .also { args = it }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = done()
        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
        }
    }

    fun shizukuGone() {
        bound = false
    }

    /** Make sure the engine exists. [finished] runs once that's done (or can't be done now). */
    fun kick(ctx: Context, finished: (() -> Unit)? = null) {
        val c = ctx.applicationContext
        main.post {
            val on = c.getSharedPreferences("voicelift", Context.MODE_PRIVATE).getBoolean(PREF, true)
            val ready = try {
                Shizuku.pingBinder() && !Shizuku.isPreV11() &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
            if (!on || !ready || bound) {
                finished?.invoke()
                return@post
            }
            bound = true
            onDone = finished
            try {
                Shizuku.bindUserService(args(c), conn)
            } catch (_: Throwable) {
                bound = false
                done()
            }
            main.postDelayed({ done() }, 20_000)
        }
    }

    private fun done() {
        val f = onDone
        onDone = null
        f?.invoke()
    }
}
