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

    /** AI background removal (DeepFilterNet) before the voice chain. */
    const val AI = 32

    /** Mic preset VoiceLift itself records with. When ALSO_MIC is on it must not be MIC, or we'd hear ourselves. */
    fun captureSource(flags: Int, unprocessedOk: Boolean): Int = when {
        (flags and RAW) != 0 && unprocessedOk -> android.media.MediaRecorder.AudioSource.UNPROCESSED
        (flags and ALSO_MIC) != 0 -> android.media.MediaRecorder.AudioSource.VOICE_PERFORMANCE
        else -> android.media.MediaRecorder.AudioSource.MIC
    }

    fun sourceName(src: Int): String = when (src) {
        android.media.MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        android.media.MediaRecorder.AudioSource.VOICE_PERFORMANCE -> "VOICE_PERFORMANCE"
        android.media.MediaRecorder.AudioSource.MIC -> "MIC"
        else -> "source $src"
    }
}
