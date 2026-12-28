# Living Icons Phone Avatars — vc12 (0.1.11)

This folder is the source snapshot of **Living Icons Phone Avatars** as verified on Dec 28, 2026. It is an update to the Living Icons system: the phone becomes a body the team bots can listen, speak, and see through.

The original project README from the source tree is kept beside this file as [SOURCE-README.md](SOURCE-README.md). Protocol and command details are in [docs/](docs/).

## What it is

Living Icons Phone Avatars is a universal sideloadable Android app, package `com.skiiwa.crewassistant`. It runs on the 2022 Moto G, tablets, and the Razr. It turns the phone into an Echo Dot-style home for Chris's bots, using the phone's own microphone, speaker, and camera.

## Current verified state

- App: **vc12 (`0.1.11`)**, `versionCode = 12`, `versionName = "0.1.11"`
- Source branch: `crew-vc1`
- Source HEAD: `6a3133241ede93a457d300b3e1db5073b8f3aec7` (`vc12 0.1.11: relay warm-up also loads the Silero VAD so the first utterance is instant`)
- MiniME relay: **crew-relay 0.2.3** (`relay/crew_relay.py`)
- Installed on the Moto G and running cleanly after Chris approved the vc12 install. Chris reported the delays are much less severe and the transcription is clean.

This snapshot was copied with `git archive` from that HEAD, so only tracked source files are included.

## System architecture

```
Android app (com.skiiwa.crewassistant)
  adaptive RMS voice-activity capture
  400 ms pre-roll, 1.25 s end-of-sentence pause
  live voice-print pill
  long-press emoji tapbacks
  mic-only mute (bots still speak)
  leading bot name kept in Chris's bubble
  offline Vosk fallback when unplugged
        |
        |  USB  adb reverse tcp:8765
        v
MiniME crew_relay.py 0.2.3
  faster-whisper small.en, CUDA float16, RTX 5070 GPU
  CPU base.en fallback
  POST /v1/stt   speech to text
  POST /v1/ask   chat
  GET  /v1/late  replies that arrived after the phone stopped waiting
  POST /v1/tts   bot neural voice
  POST /v1/react body reactions
  GET  /v1/health  includes stt ready/engine
        |
        v
Direct bot webhooks (Eve live, Da Vinci ready) + team link
```

Hands-free dictation in vc12 no longer depends on the small offline Vosk model for full sentences. The phone records the whole utterance and posts the WAV to MiniME, which transcribes it with Whisper. Vosk stays as the offline fallback and for wake-word listening.

Pairing secrets, webhook keys, and the relay pair token live only on MiniME outside this tree (`~/.crew-relay/` or `C:\Users\skiiw\.crew-relay\`). They are not in this snapshot.

## Offline Vosk model (not in git)

`app/src/main/assets/vosk-model-small-en-us/` is gitignored and was not copied here.

On the build machine that folder is about 68 MB. Its largest files are under the 25 MB limit used for this snapshot (`graph/Gr.fst` is 24,013,795 bytes, `graph/HCLr.fst` is 22,416,994 bytes), but the model is a downloaded binary and is not source.

At build time the model is bundled into the APK assets by fetching it first:

1. From the `phone-avatars` directory, run `tools/fetch_vosk_model.ps1` on Windows or `tools/fetch_vosk_model.sh` elsewhere.
2. The script downloads `vosk-model-small-en-us-0.15` from `https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip` (Apache-2.0, no key) and checks SHA-256 `30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498`.
3. It writes the model into `app/src/main/assets/vosk-model-small-en-us/`, which the debug APK then packages.

No APK is stored in this branch.

## How to build on MiniME

The Gradle wrapper scripts are not in the tracked source. Build from the MiniME Android Studio project, or with a local Gradle that matches the project.

1. Copy or sync this `phone-avatars` tree into the MiniME project.
2. Fetch the Vosk model as above.
3. Set `JAVA_HOME` to JDK 22.
4. Run `gradlew :app:assembleDebug`.
5. Stage the APK under `D:\AI projects\downloads\CrewAssistant\vc12\`.

The verified vc12 debug APK was staged as `D:\AI projects\downloads\CrewAssistant\vc12\LivingIconsPhoneAvatars-vc12-0.1.11-debug.apk`. That APK is not in this repository.

Relay on MiniME: `python relay/crew_relay.py`. USB link: `adb reverse tcp:8765 tcp:8765`.

## Next-session roadmap (Chris, Dec 28, 2026)

- Dynamic bot personalities that grow over time. This is part of Living Icons and has not been fully added or verified yet.
- Highlight the speaking bot's bubble the way Chris wants.
- Make the emoji picker bar opaque so the header does not show through.
- Direct webhooks for the remaining bots.
- Brand Steward `caminoarcher.com` page and X video.

## What this branch does not change

This branch adds `phone-avatars/` only. It does not modify `master`, and it does not touch `eve-living-icon-slot`.
