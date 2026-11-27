package com.luzhiev.voicelift

object Flags {
    /** Inject a test hum instead of the mic, to check routing on its own. */
    const val TONE = 1

    /** Capture with UNPROCESSED source if the phone supports it (skips the call filter on our side). */
    const val RAW = 2

    /** Prefer the bottom mic (the one next to the USB-C port). */
    const val BOTTOM_MIC = 4
}
