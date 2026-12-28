# Crew relay protocol (phone <-> MiniME <-> real team bots)

Relay: `relay/crew_relay.py` on MiniME, port 8765. USB: 127.0.0.1 via `adb reverse`. Wi-Fi/LAN/Tailscale: private addresses only, header `X-Crew-Token` required. The token is handed out only over USB (`POST /v1/pair`) and is stored in `~/.crew-relay/pair-token` (never in git, the APK or backups).

## Team routing (off until ~/.crew-relay/team.json exists)
```json
{ "bots": { "perseus": { "webhook_url_env": "CREW_PERSEUS_URL", "secret_env": "CREW_PERSEUS_SECRET", "auth_header": "Authorization", "auth_prefix": "Bearer " } },
  "mailbox": { "type": "github", "repo": "owner/private-repo", "path": "crew-replies", "token_env": "CREW_MAILBOX_TOKEN" } }
```
Secrets live only in environment variables on MiniME. Mailbox `type` may also be `http` (an authenticated private endpoint returning the reply JSON for `?request_id=`).

### Request the relay POSTs to a bot's webhook: crew-relay-request/v1
```json
{ "schema": "crew-relay-request/v1", "request_id": "uuid", "conversation_id": "uuid",
  "target_bot": { "id": "uuid", "slug": "perseus", "name": "Perseus" },
  "kind": "chat | photo | bot-chat | remember | look | compare | design | scan",
  "speaker": "Chris", "transcript": "final words Chris said",
  "recent_turns": [ { "speaker": "Chris", "text": "..." } ],
  "senses": { "motion": "still", "light": "dim", "battery_percent": 80 },
  "has_image": false, "driving": false, "private": false,
  "reply_to": { "mailbox": "github", "path": "crew-replies/<request_id>.json" },
  "rules": "voice is never approval for money, deletions, publishing or outside messages; keep it short",
  "sent_at": "ISO-8601" }
```
Location coordinates are never sent to team bots.

### Reply the bot writes to the mailbox: crew-relay-reply/v1
```json
{ "schema": "crew-relay-reply/v1", "request_id": "same uuid", "bot_id": "uuid",
  "reply": "what the bot says out loud",
  "mood": "calm | excited | somber | angry | thrilled (optional)",
  "action": { "type": "request_camera", "facing": "rear" },
  "signal": "success | finding | decision (optional)",
  "quiet": true,
  "cards": [ { "title": "Build log", "url": "https://..." } ],
  "design_b64": "optional JPEG/PNG to show Chris for markup",
  "at": "ISO-8601" }
```
The relay polls for up to CREW_TEAM_WAIT seconds (default 60), then falls back to the local stand-in model, which is always labeled "local stand-in, not the real <bot>". Only https links become cards.

## Phone -> relay endpoints
GET /v1/health, /v1/bots, /v1/bots/<slug>, /v1/moods, /v1/backup-status. POST /v1/pair (USB only), /v1/ask, /v1/react, /v1/remember, /v1/tts, /v1/stt (vc12: raw audio/wav -> {"ok","text","ms","engine"}; local faster-whisper, 503 when not ready). /v1/health carries "stt": {"ready","engine"}.
Ask body: bot, kind, text, speaker, request_id, conversation_id, history, senses, mood, driving, private, image_jpeg_base64 (optional), approval_request_by_voice (optional).
Reply: reply, source ("local" or "team"), model, mood, action, box ([x,y,w,h] fractions only when the vision model located the object), signal, plus team extras.
