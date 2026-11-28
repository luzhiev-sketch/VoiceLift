package com.luzhiev.voicelift

import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import java.util.UUID

/**
 * Experimental: switch off the phone's own call filter on call recordings.
 *
 * Every app that records with the VOICE_COMMUNICATION preset (Messenger, Instagram, Discord,
 * WhatsApp, and VoiceLift's self-test) gets the phone's default pre-processing attached by the
 * system: noise suppression (NS) and auto gain (AGC), plus echo cancelling. That filter runs
 * AFTER VoiceLift on every call; it is the same filter that flattened the voice in the first
 * place, and nothing VoiceLift did so far could change it.
 *
 * The engine (shell, MODIFY_AUDIO_SETTINGS + MODIFY_AUDIO_ROUTING) sees every active recording,
 * attaches to the same NS/AGC effects on that recording's session with the highest priority, so
 * it takes control of them, and disables them. Echo cancelling is left alone.
 * Released when the recording ends or VoiceLift stops, which gives the effects back.
 */
class FilterBypass(private val am: AudioManager, private val log: (String) -> Unit) {
    private val held = HashMap<Int, MutableList<AudioEffect>>()
    @Volatile var summary = "phone filter: untouched"
        private set

    private val targets = listOf("noise suppression" to AudioEffect.EFFECT_TYPE_NS, "auto gain" to AudioEffect.EFFECT_TYPE_AGC)

    @Synchronized
    fun poll() {
        val configs = try {
            am.activeRecordingConfigurations
        } catch (t: Throwable) {
            summary = "phone filter: can't list recordings (${t.javaClass.simpleName})"
            return
        }
        update(configs)
    }

    /** Same as poll(), with the list of active recordings already in hand. */
    @Synchronized
    fun update(configs: List<AudioRecordingConfiguration>) {
        val live = HashSet<Int>()
        for (c in configs) {
            if (c.clientAudioSource != MediaRecorder.AudioSource.VOICE_COMMUNICATION) continue
            val sid = c.clientAudioSessionId
            if (sid <= 0) continue
            live += sid
            if (held.containsKey(sid)) continue
            val list = mutableListOf<AudioEffect>()
            val parts = mutableListOf<String>()
            for ((name, type) in targets) {
                try {
                    val fx = newEffect(type, sid)
                    val r = fx.setEnabled(false)
                    val ok = fx.hasControl() && !fx.enabled
                    parts += if (ok) "$name OFF" else "$name not changed (control=${fx.hasControl()}, r=$r)"
                    list += fx
                } catch (t: Throwable) {
                    parts += "$name: ${t.javaClass.simpleName}: ${t.message?.take(60)}"
                }
            }
            held[sid] = list
            log("call recording session $sid: " + parts.joinToString(", "))
        }
        val gone = held.keys.filter { it !in live }
        for (sid in gone) held.remove(sid)?.forEach { runCatching { it.release() } }
        summary = when {
            held.isEmpty() -> "phone filter: no call recording right now"
            else -> "phone filter: bypass active on ${held.size} call recording(s)"
        }
    }

    @Synchronized
    fun releaseAll() {
        for (l in held.values) l.forEach { runCatching { it.release() } }
        held.clear()
        summary = "phone filter: untouched"
    }

    /** Hidden AudioEffect(type, uuid, priority, session): the highest priority takes control. */
    private fun newEffect(type: UUID, session: Int): AudioEffect {
        val ctor = AudioEffect::class.java.getDeclaredConstructor(
            UUID::class.java, UUID::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        ctor.isAccessible = true
        return ctor.newInstance(type, EFFECT_TYPE_NULL, Int.MAX_VALUE, session) as AudioEffect
    }

    companion object {
        private val EFFECT_TYPE_NULL: UUID = UUID.fromString("ec7178ec-e5e1-4432-a3f4-4657e6795210")
    }
}
