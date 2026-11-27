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
}
