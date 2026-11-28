package com.luzhiev.voicelift;

interface IVoiceService {
    // Called by Shizuku when the service is unbound with remove=true.
    void destroy() = 16777114;

    void exit() = 1;

    // Registers the audio policy, opens the injection track and (unless test tone)
    // the raw mic, then starts the DSP thread. Returns the status text.
    String start(in float[] params, int flags) = 2;

    void stop() = 3;

    // Live slider updates while running.
    void setParams(in float[] params) = 4;

    String status() = 5;

    // Read end of a pipe carrying 48 kHz mono float PCM recorded by the app.
    void attachPipe(in ParcelFileDescriptor pfd) = 6;

    // Writes the last 15 s of raw mic input (2 ch) to Download/VoiceLift. Returns a message.
    String saveRaw() = 7;

    // Start on boot on/off while running (off deletes the saved settings).
    void setAutoStart(boolean on) = 8;

    // Depth test: records ~5 s from each mic mode and reports how much of the lowest notes (60-90 Hz)
    // each one keeps. Also saves the recordings to Download/VoiceLift. Takes ~30 s.
    String depthTest() = 9;
}
