# Living Icons Phone Avatars (crew assistant) v0.1.3 (versionCode 4)

Sideload app, package com.skiiwa.crewassistant. Turns the phone into a body for the team bots: always listening, speaking, seeing and feeling. One universal debug APK (Moto G, tablets, Razr; all ABIs).

- Wake word: on-device Vosk (vosk-model-small-en-us-0.15, offline, no license key) hears "Hey Crew" continuously, even while the app talks. "Hey Crew" wakes the last bot Chris talked to. Mute / Privacy release the microphone completely.
- Avatars: every active bot floats as a 3D avatar above the UI. Drag to move (it stays put), tap to talk, long-press for a gentle touch, pinch to resize. The bouncing dot = Talk now.
- Voice commands: see docs/VOICE-COMMANDS.md.
- Bots: plug-in slots in app/src/main/assets/bots (format: docs/BOT-SLOT-FORMAT.md). Relay protocol and team routing: docs/RELAY-PROTOCOL.md.
- Replies come from the real team bots only when team routing is configured on MiniME; otherwise from the local stand-in model on MiniME, always labeled.

## Build
1. tools/fetch_vosk_model.ps1 (Windows) or tools/fetch_vosk_model.sh: downloads and checks the speech model into assets (not in git).
2. JAVA_HOME = JDK 22, then gradlew :app:assembleDebug.

## Relay (MiniME)
python relay/crew_relay.py. Binds 127.0.0.1 plus private LAN/Tailscale addresses. Pair once over USB (adb reverse tcp:8765 tcp:8765, then Settings > Pair). After that the phone works over Wi-Fi with the token and fails over between MiniME's addresses. Voices: edge-tts (pip install edge-tts) sends reply text to Microsoft's voice service; turn off "Bot voices from MiniME" to use the phone's voice only.
