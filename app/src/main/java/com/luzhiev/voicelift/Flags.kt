package com.luzhiev.voicelift

object Flags {
    /** Inject a test hum instead of the mic, to check routing on its own. */
    const val TONE = 1

    /** Capture with UNPROCESSED source if the phone supports it (skips the call filter on our side). */
    const val RAW = 2

    /** Prefer the bottom mic (the one next to the USB-C port). */
    const val BOTTOM_MIC = 4

    /** Mic is recorded by the VoiceLift app itself and streamed to the engine over a pipe. */
    const val APP_CAPTURE = 8

    /** Also feed apps recording with the plain MIC preset (voice notes, recorders). */
    const val ALSO_MIC = 16

    /** Experimental: switch off the phone's own noise suppression + auto gain on call recordings. */
    const val BYPASS_FILTER = 32

    /** Listening test: send the mouth mic to call apps untouched (no VoiceLift processing at all). */
    const val PASSTHROUGH = 64

    /** With PASSTHROUGH: lower room/PC sound only between your words (voice and breaths untouched). */
    const val GAPCUT = 128

    /** With PASSTHROUGH: his gold tone (less nasal, deeper, light layers + sparkle). */
    const val GOLD = 256

    /** Experimental: also feed plain-mic apps (Messenger voice messages, recorders), excluding VoiceLift itself. */
    const val VOICENOTES = 512

    /** Battery: mic and processing sleep while no app is recording with a preset VoiceLift feeds. */
    const val AUTOSLEEP = 1024

    /** Start on boot: the engine remembers it was on and starts itself the next time it's created. */
    const val BOOT_START = 2048

    /** Earpiece echo cut (part of the background cut): her voice leaking from the earpiece. */
    const val ECHO_CUT = 4096

    /** Echo canceller: gets her voice from the call (her copy) and subtracts its echo. */
    const val HER_AEC = 8192

    /**
     * Deep mic: record with UNPROCESSED. The Poco's normal mode cuts everything under ~100 Hz
     * (his base note is ~76 Hz) and part of the top; unprocessed keeps both (depth test, build 33).
     */
    const val DEEP_MIC = 32768

    /** AI background removal (DeepFilterNet3) on the pure path. */
    const val AI_DENOISE = 65536

    /**
     * Mic preset VoiceLift itself records with. Always MIC (build 10's sound, both mics work):
     * build 18 switched to VOICE_PERFORMANCE when "Everywhere" was on, and on the Poco F6 that
     * mode is ~26 dB quieter, thinner, and its two channels barely differ, which wrecked the sound.
     * So "Everywhere" never feeds MIC-preset apps (that would make VoiceLift hear itself).
     */
    fun captureSource(flags: Int, unprocessedOk: Boolean): Int = when {
        (flags and DEEP_MIC) != 0 -> android.media.MediaRecorder.AudioSource.UNPROCESSED
        (flags and RAW) != 0 && unprocessedOk && (flags and ALSO_MIC) == 0 -> android.media.MediaRecorder.AudioSource.UNPROCESSED
        else -> android.media.MediaRecorder.AudioSource.MIC
    }

    fun sourceName(src: Int): String = when (src) {
        android.media.MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        android.media.MediaRecorder.AudioSource.VOICE_PERFORMANCE -> "VOICE_PERFORMANCE"
        android.media.MediaRecorder.AudioSource.MIC -> "MIC"
        else -> "source $src"
    }
}
