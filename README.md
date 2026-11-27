# VoiceLift

Makes call apps (Messenger, Discord, WhatsApp…) hear a fuller version of your voice, without root.

## How it works

- Runs an engine through **Shizuku** (adb-level access).
- Registers an Android audio policy so any app recording in *voice call mode* gets its mic audio from VoiceLift instead of the hardware mic.
- VoiceLift records the real mic raw (bottom mic by default), shapes it, and feeds the result in:
  - **Depth**: low-shelf boost at 160 Hz, keeps a deep voice deep
  - **Clarity**: presence boost at 3.2 kHz
  - **Air**: high-shelf boost at 9 kHz for breath and texture
  - **Lift**: compressor with makeup gain, brings quiet sounds like kisses up
  - **Background cut**: soft expander that turns down anything much quieter than your close voice (PC sound, room). Gentle and slow to close, so word endings and breaths survive
- Optional: also feed voice notes and recorder apps.
- **Self test**: records 8 s the way call apps do (phone filter included) and plays it back, so you can tune without calling yourself.

The call app may still run the phone's own filter on top. Your voice reaches it louder and richer, so more of it survives.

## Install

1. Open the latest **Release** of this repo on your phone and download `VoiceLift-N.apk`.
2. Install it. Updates install over the old version.
3. Start Shizuku (wireless debugging), open VoiceLift, then tap **Grant Shizuku**.

## Test

1. Tick **Test tone** and tap **Start**.
2. Call your second phone. If it hears beeping, routing works.
3. Untick **Test tone** and tap **Start** again. You're live with your processed voice.
4. Tap **Stop** to go back to the normal mic.
5. Use earpiece mode, not speaker, to avoid echo.

If anything fails, the status box at the bottom says which step failed. Copy it and send it over.

## Building

Every push to `main` builds the APK on GitHub Actions and publishes it as a release. `app/voicelift.jks` is a throwaway signing key kept in this private repo so updates install cleanly.
