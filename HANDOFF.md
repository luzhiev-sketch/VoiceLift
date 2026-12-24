# VoiceLift: handoff for any agent working on this repo

Read all of this before touching code. Every rule here was learned the hard way over 38 builds.

---

## 1. What this is and who decides

- **Owner:** one person, Poco F6 (codename peridot, HyperOS, Android 14), Shizuku + rish, **no root, and he won't root**.
- **His voice:** very deep (fundamental around **76 Hz**; the male average is about 115 Hz), breathy, melodic, layered. He uses two registers, about 70–80 Hz and about 110–140 Hz. His voice matters a lot to him.
- **Goal:** his real voice reaching people intact on Messenger/Instagram calls (mainly with his girlfriend), Discord, and TikTok voice rooms. He wants **fidelity, not enhancement**. Anything that makes him sound like someone else gets rejected.
- **The judges are his ear and his girlfriend's ear.** Metrics only explain; they never decide. Several times the numbers said "better" and he heard "worse", and he was right.

## 2. Hard rules

1. **Never change the gold sound without a blind A/B he approves.** The gold chain (section 4) is what his girlfriend loved. Its quirks are part of the sound.
2. **One change per build.** Combined changes made it impossible to tell what helped. (The cleanup in build 38 was bundled only because none of it touches the sound path.)
3. **Don't build before the tuning is agreed.** Ask him first, in one clear sentence.
4. **A/B files, always in this format:**
   - Quiet beeps before each version (1 beep = version 1, 2 beeps = version 2, ...).
   - Same words in every version, cut from the same raw recording.
   - **Loudness-matched.** The louder version always wins otherwise. (A level mismatch already fooled a real-call comparison once: build 34's Deep mic was 8–11 dB quieter, and she "heard him better" without it.)
   - He listens without being told which is which.
5. **Use his latest recordings**, with normal talking. Don't use Deep mic / UNPROCESSED raws for voice tuning (section 6).
6. **Every change gets checked**: bit-identical (null test) when it shouldn't change the sound, and audibly judged when it does.
7. **One agent changes the code at a time.** GitHub `main` is the single source of truth. Read `git log` before starting.
8. **Talk to him simply.** Keep it short and lead with the answer. No jargon, no long reports. He gets confused by too many options, and frustrated fast when things go wrong. He's a French speaker who writes in English.
9. **Don't push hardware fixes, purchases or warranty talk unless asked.** Early on, an assistant told him "only root can fix it". He refused to accept that, and that's the only reason this app exists.
10. **Don't touch playback, volumes or speaker settings.** VoiceLift is capture-side only (section 8).

## 3. History in one screen

| Build | What | Verdict |
|---|---|---|
| 2–4 | First routing through Shizuku; call apps hear VoiceLift instead of the mic | Works |
| 5–9 | Tuned against a Samsung A04 recording, plus breath detection | Build 5 made the birds louder and was rejected; slowly improved after |
| 10 | Heavy processing (depth +28, clarity, lift, background cut, two-mic focus) | His "normal" for a while |
| 22 | "Phone call filter OFF" switch | Later found to do almost nothing (section 6) |
| 23 | **Bare mouth mic, no processing** | The "woah" moment: the bare mic beat all processing |
| 24–25 | Light background cut only between words (GapCut); PURE path default | Kept |
| 26–27 | **Gold** picked by ear: less nasal 6 dB, depth 9 dB, layers 35% | Kept |
| 28 | Voice messages mode (experimental) | |
| 29 | Cheaper maths (null test −100 dB) + auto-sleep | Kept |
| **30** | **Start on boot. This is the build his girlfriend loved on a call.** | Reference |
| 31 | + Earpiece echo cut (she stopped hearing herself at the ear) | Kept |
| 32–36 | Adaptive echo canceller, depth test, Deep mic, AI noise test | **All removed** (section 7) |
| 37 | App code **byte-identical to build 31** | Reset to known-good |
| **38** | Speaker step-aside + cleanup (section 4) | **Current** |

## 4. Current state: build 38

### Signal path (pure path, the only one used)
1. **Capture:** `AudioRecord` with source **MIC**, 48 kHz, **stereo = two physical mics**: **ch0 = top mic, ch1 = mouth (bottom) mic** on this phone. Captured by the shell identity (uid 2000) through a Shizuku UserService. The MIC source has **no call filter** on this phone; that's the core trick.
2. **GapCut** (`GapCut.kt`, mirrored in `tools/gapcut.py`):
   - Uses the level gap between the mics to detect him: his voice is 7–12 dB louder in the mouth mic, while room/PC sound reaches both about equally. Talking = mouth louder by more than 4.5 dB and above floor + 4 dB.
   - Lowers the sound **only between his words, by 10 dB**. It opens 10 ms *before* a word (10 ms lookahead delay) and holds 300 ms after.
   - **Earpiece echo cut** (ECHO_CUT flag): when the *top* mic is 4+ dB louder (her voice leaking from the earpiece) it ducks toward the floor (down to −30 dB, 10 ms down, 80 ms up, 0.25 s hold). When the mouth mic is 2+ dB louder (him talking), it's off. Measured on his real calls: it differs from build 30 only 27 dB below his voice.
3. **Gold** (`Gold.kt`, mirrored in `tools/gold_stream.py`), with sliders at **6 / 9 / 35%**:
   - Less nasal: −6 dB peak at 1.1 kHz, Q 1.2 (the Poco mic honks there).
   - Depth: +9 dB peak at 80 Hz, Q 1.0.
   - Layers 35%: 4 bands (<250, 250–2k, 2–6k, >6k) split by subtracting 2nd-order low-passes. Each band's loud moments are reined in on their own, downward only, gain = cbrt-law, clamped. Plus a "sparkle" exciter, `hp4500(abs(hp3000(x)))`, on vowels only.
   - Peak limiter at 0.89 (−1 dBFS), instant attack, no lookahead.
4. **Inject:** an `AudioTrack` with USAGE_VIRTUAL_SOURCE into an **AudioPolicy loopback mix**. The mix matches recordings by capture preset (VOICE_COMMUNICATION, plus camcorder / voice recognition / unprocessed with "Everywhere"). Call apps therefore record VoiceLift's output instead of the real mic.

### Around it
- **FilterBypass:** switches off the framework noise suppression effect on VOICE_COMMUNICATION recordings. On this phone `audio_effects.xml` attaches `aec` + `ns` (no `agc`) to voice_communication. With routing on, this barely matters (section 6). Locked on.
- **Auto-sleep:** the mic is off when no app records with a matched preset. AudioRecordingCallback plus a 0.7 s poll wakes it.
- **Start on boot:** `BootReceiver` + `App` binder listener. Settings persist in `/data/local/tmp/voicelift_autostart`: line 1 = flags, line 2 = params CSV, line 3 = `v38`. Older files get upgraded on read.
- **Speaker step-aside** (SPEAKER_ASIDE): when the mode is IN_COMMUNICATION/IN_CALL **and** `AudioManager.communicationDevice` is the built-in speaker for 300 ms, VoiceLift parks the mic and track and removes the policy. The call then gets the real mic plus Xiaomi's processing, which cancels her echo. It comes back at the ear. **Not yet confirmed on a real call.**
- **Start guard:** the UI ignores taps while starting and for 2 s after. The engine ignores Start with identical settings while running.
- **Self-test:** records 15 s with VOICE_COMMUNICATION, like call apps do. Save writes `Download/VoiceLift/test_*_voicelift-ON|OFF.wav` and, when ON, also `raw_*_2mic.wav` (2 channels, last 15 s of both raw mics).

### Locked or hidden in build 38
Phone filter off and PURE path are fixed on. RAW is forced off (always MIC). Test tone, Raw mic, Bottom mic and the old build-10 sliders are hidden. Only the 3 gold sliders show.

### Flags (`Flags.kt`)
TONE 1, RAW 2, BOTTOM_MIC 4, APP_CAPTURE 8, ALSO_MIC 16, BYPASS_FILTER 32, PASSTHROUGH 64, GAPCUT 128, GOLD 256, VOICENOTES 512, AUTOSLEEP 1024, BOOT_START 2048, ECHO_CUT 4096, SPEAKER_ASIDE 65536. **8192, 16384 and 32768 were used by builds 32–36. Don't reuse them.**

### Params array (`Dsp.DEFAULTS`)
Indices 0–8 are old build-10 knobs (unused on the pure path); **9 = nasal 6, 10 = depth 9, 11 = layers 35**.

### Files
- `VoiceService.kt`: the engine (policy, capture loop, sleep, autostart, speaker aside, status/log).
- `MainActivity.kt`: the UI.
- `GapCut.kt`, `Gold.kt`: the sound.
- `FilterBypass.kt`, `AutoStart.kt`, `BootReceiver.kt`, `App.kt`, `Flags.kt`.
- `CaptureService.kt`: app-capture fallback (unused).
- `Dsp.kt` + `NearField.kt`: build-10 legacy, not executed on the pure path, but still allocated.
- `tools/`: Python mirrors and analysis scripts.

### Build and release
- Push to `main` → GitHub Actions runs `gradle :app:assembleDebug` → release `build-N` with `VoiceLift-N.apk`. versionCode = run number, so installs go over the old one.
- The signing key is committed. That's acceptable **only while the repo stays private**.
- CI builds the **debug** variant. Switching to release is a planned no-sound-change win (section 9).

## 5. Testing toolkit

- **Self-test on the phone** = what call apps receive (it includes the phone's AGC). Compare loudness, spectrum and gap level.
- **Raw mics** = for diagnosis only. They're about 7 dB quieter than the self-test (no phone gain); that's normal.
- **Offline:** run raw files through `tools/gapcut.py` + `tools/gold_stream.py` to render candidates. The Kotlin and Python versions were null-tested against each other.
- **Null test** for "no sound change" refactors: the difference should be below −90 dB.
- **What's missing:** a measurement of what the **far end actually receives**. Plan: answer a call on a PC (second Messenger account at facebook.com/messages) or on the old Samsung A04, and record it.

## 6. Measured facts (trust these)

- **The phone's own call path** (VoiceLift off) cuts everything above about 8 kHz, makes gaps dead silent (−85 dB) and thins the low end. VoiceLift avoids all of it by recording with MIC.
- **The "phone call filter" toggle makes no audible difference**, even with PC birds at full blast. An early Nov 27 claim that it mattered was confounded by music in one take. With routing on, the call app's recording isn't connected to the chip's filter path.
- **Normal MIC path:** about 25 dB less below 90 Hz than UNPROCESSED.
- **UNPROCESSED (Deep mic)** keeps 60–90 Hz but arrives **quieter, with channels swapped** (mouth on ch0). On loudspeaker, channels become identical (mono), which breaks two-mic logic.
- **Background (PC birds/music):** coherence between the mics is 0.02–0.36, so a two-mic canceller can't remove it.
- **Downstream (from research, unverified on his calls):** WebRTC's high-pass was a 2nd-order filter at 100 Hz and became a sharp elliptic at 90 Hz (80 dB stopband) in Oct 2025. Meta's RTC stack is rooted in WebRTC. His 76 Hz fundamental may be cut downstream; depth then travels as overtones (150–300 Hz). Phone earpieces also roll off strongly below about 200 Hz. **Measure before acting on this.**

## 7. Tried and rejected (don't retry without a new reason)

- Boosting a recording that was already good (build 5): it made the birds louder.
- Heavy processing (build 10 era): it coloured his voice. The bare mic won.
- "Sexier" variants, pitch tricks, spatial/stereo widening: "u crazy".
- De-esser: it muffled words with s/sh, even with an LR4 split.
- AI noise removal: "completely butchered". Averaged metrics looked fine and were wrong.
- **Deep mic (UNPROCESSED):** technically more low end, but it came through quieter, and she preferred it off.
- **Adaptive echo canceller (builds 32–36):** a partitioned FDAF NLMS using a LOOP_BACK_RENDER copy of call playback. The copy arrived choppy (about 15 ms of every 60 ms), it never locked at the ear (the echo there is weak, and the earpiece echo cut handles it), it can't learn on loudspeaker (mono channels), and it was the top suspect for her voice crackling after toggling speaker. An `ECHO_REFERENCE` input port exists on this phone. Probing it is allowed **as an experiment only**.
- Two-mic background canceller: the coherence is too low (section 6).

## 8. What VoiceLift never does

No volume calls, no speakerphone or communication-device switching, no audio mode changes, no setParameters, no `settings put` / `setprop`, no output effects. The only shell commands it runs are `pm grant com.android.shell android.permission.RECORD_AUDIO` and `appops set com.android.shell RECORD_AUDIO allow`. (Checked across all 40 commits after he had an unrelated speaker-volume issue in Dec 2026.)

## 9. Open items and roadmap

**Bucket 1, no sound change** (verify each with a null test or bit-identical output):
- Release build instead of debug (less CPU and battery).
- Mic-channel sanity check plus fallback: if the mouth mic isn't louder during speech, warn or step aside instead of staying ducked.
- Clamp the GapCut noise floor so 2 s+ of continuous talking can't pull it up toward his voice.
- Smooth slider coefficient changes (no zipper clicks).
- Bluetooth / wired headset awareness (today VoiceLift keeps using the phone mics).
- **Measure** VoiceLift's added latency first, then reduce it if it's significant.
- Skip `shellPrep` when the permission is already granted. Stop allocating legacy `Dsp`/`NearField` on the pure path.

**Bucket 2, changes the sound, blind A/B only:**
- "Clean gold": oversampled or band-limited exciter, LR4 crossover, lookahead limiter, all at the same 6/9/35 settings. If he can't tell, or prefers current gold, **leave gold alone**.

**Bigger:**
- Measure the received call (section 5), then pre-compensate the losses there (for example, carry depth in overtones if the 76 Hz gets cut).
- An optional close directional mic (proximity effect). It would need an external-mic mode.

**Unexplained:**
- One self-test on Nov 29 at 03:44 came out muffled and quiet. It was recorded right after 3 Starts in 5 s. The mics read normally, and the phone filter, birds, a covered mic and doubled audio were all ruled out. The start guard was added. Not seen since. If it recurs, the raw mics saved with the self-test will explain it.

## 10. Checklist before you ship anything

- [ ] Read `git log` since build 38.
- [ ] Is it a Bucket 1 change? Null-test it. Bucket 2? Blind A/B first, then build.
- [ ] One change in this build.
- [ ] Told him in one simple sentence what changes and asked before building.
- [ ] Commit message says what changed, why, and how it was verified.
