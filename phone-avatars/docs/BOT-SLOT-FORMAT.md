# Living Icons bot slot format (living-icons-bot-slot/v1)

For Da Vinci (and anyone adding a bot). One folder per bot. The app finds every slot on its own: on screen, in the Bots menu, in voice name matching ("Ada, ...", "talk to Saxon"), and in bot chats. No code changes needed.

## Where slots live
- Bundled in the APK: `app/src/main/assets/bots/<slug>/`
- Added without a new APK: drop the folder into `relay/slots-extra/<slug>/` on MiniME. The phone picks it up from the relay (`GET /v1/bots`) and saves it on the phone.

## Folder contents
```
<slug>/
  bot.json     required
  avatar.glb   required: the 3D avatar (glTF binary, about 1.6 units tall, facing +Z, feet at y=0)
  dot.glb      required: the small dot form (about 0.18 units radius, centered at the origin)
```

## bot.json
```json
{
  "schema": "living-icons-bot-slot/v1",
  "id": "uuid of the bot",
  "slug": "da-vinci",
  "name": "Da Vinci",
  "short_name": "Da Vinci",
  "aliases": ["davinci", "da vinci", "leo"],
  "art": {
    "avatar": "avatar.glb", "dot": "dot.glb",
    "blink_parts": ["eye_l", "eye_r"],
    "mouth_part": "mouth",
    "accent": "#E8C36A",
    "provisional": true,
    "source": "where the art came from"
  },
  "personality": {
    "role": "one line: what this bot does for Chris",
    "traits": ["curious", "precise"],
    "voice_style": "how it talks: pace, warmth, humor",
    "moods": ["calm", "excited", "somber", "angry", "thrilled"],
    "default_mood": "calm",
    "living_icon_package": "living-icon-repo/packages/<slug>-happy"
  },
  "reactions": {
    "tendencies": {
      "picked_up": "tendency, not a line, e.g. 'pleased, a little playful'",
      "shaken": "...", "tilted": "...", "carried": "...", "spun": "...", "face_down": "...", "set_down": "...",
      "touched": "...", "plugged_in": "...", "unplugged": "...", "room_got_dark": "...", "room_got_bright": "...",
      "phone_running_hot": "...", "battery_low": "..."
    },
    "animation": { "style": "spin | hop | sway | lean | pulse", "energy": 0.6 },
    "cooldown_seconds": 45
  },
  "voice": {
    "neural": "en-US-AriaNeural",
    "neural_rate": "-8%",
    "pitch": 1.0,
    "rate": 1.0
  }
}
```

## Rules
- Traits and tendencies only. Never write spoken lines, scripts or fallback lines. Every reaction is made up on the spot from the personality, the motion, the conversation and the mood.
- Aliases: lower case, the ways Chris might say the name (voice matching also allows small mishearings).
- `blink_parts` / `mouth_part`: node names inside avatar.glb. Use [] / null when the model has none (the avatar then pulses while speaking).
- `provisional: true` until the bot approves its own art. Ada's approved art is never replaced.
- `voice.neural`: an edge-tts voice name used on MiniME. `pitch`/`rate` are for the phone's own voice when MiniME can't be reached.
- No secrets, keys or personal addresses in a slot.
