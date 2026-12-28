#!/usr/bin/env python3
"""Crew relay v0.2.3 (MiniME) for Living Icons Phone Avatars.

Reachable over:
  - USB: 127.0.0.1:8765 through "adb reverse tcp:8765 tcp:8765" (trusted: the cable is physical access)
  - Wi-Fi / Ethernet LAN and Tailscale: binds ONLY to this PC's private addresses (192.168/16, 10/8, 172.16/12, 100.64/10).
    Every non-loopback request must carry the pairing token (header X-Crew-Token) and come from a private address.
    The token lives outside the repo in ~/.crew-relay/pair-token and is handed out only over the USB loopback (/v1/pair).
Nothing is exposed to the internet. Ollama stays on 127.0.0.1.

Endpoints
  GET  /v1/health            ok, models, team bots wired, addresses
  POST /v1/pair              (loopback only) -> {"token", "endpoints"}
  POST /v1/ask               chat / photo / watch / bot-chat / remember -> {"reply","source","model","mood","action","box"}
  POST /v1/react             body reaction (motion, power, light, touch) -> {"reply","mood","animation","source"}
  POST /v1/tts               {"bot","text"} -> audio/mpeg in that bot's neural voice (edge-tts), 404 if unavailable
  POST /v1/stt               vc12: raw audio/wav (16 kHz mono 16-bit) or {"wav_b64"} -> {"ok","text","ms","engine"};
                             local faster-whisper on MiniME, 503 when the engine is not ready (phone falls back on-device)
  GET  /v1/bots              slot list (bundled + relay/slots-extra drop-ins)
  GET  /v1/bots/<slug>       {"bot", "avatar_b64", "dot_b64"}
  GET  /v1/backup-status    newest real files in CREW_BACKUP_DIRS (no estimates)
  GET  /v1/moods             each bot's Living Icon mood, read-only (CREW_MOOD_DIR) else relay state, with "stale"

Team bots (optional, off until configured): ~/.crew-relay/team.json, secrets only in environment variables.
Local model replies are always labeled "local" and the prompt forbids claiming to be the real bot.
Voice requests are never treated as approval for money, deletions, publishing or outside messages.
Standard library only (+ optional edge-tts for voices, + optional faster-whisper for /v1/stt).
"""
import base64, hmac, ipaddress, json, os, re, secrets, socket, sys, threading, time, urllib.request, uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "crew-relay 0.2.3"
PORT = int(os.environ.get("CREW_RELAY_PORT", "8765"))
OLLAMA = os.environ.get("CREW_OLLAMA", "http://127.0.0.1:11434")
TEXT_MODEL = os.environ.get("CREW_TEXT_MODEL", "llama3.2:3b")
VISION_MODEL = os.environ.get("CREW_VISION_MODEL", "gemma3:12b")
HERE = os.path.dirname(os.path.abspath(__file__))
INBOX = os.path.join(HERE, "inbox")
STATE = os.path.join(HERE, "state")
SLOT_DIRS = [os.path.join(HERE, "..", "app", "src", "main", "assets", "bots"), os.path.join(HERE, "slots-extra")]
CONF_DIR = os.path.join(os.path.expanduser("~"), ".crew-relay")
FLOOR_PATH = os.path.join(CONF_DIR, "floor-state.json")
FLOOR_LOCK = threading.Lock()
FLOOR_TTL_S = 90
TTS_CACHE = {}       # (slug, text) -> (created_ts, mp3_bytes)
TTS_INFLIGHT = {}    # (slug, text) -> threading.Event
TTS_CACHE_LOCK = threading.Lock()
TTS_TTL_S = 180
TTS_CACHE_MAX = 24
SENT_AT = {}         # request_id -> unix timestamp when sent to team
MAX_BODY = 8 * 1024 * 1024
MOODS = ["calm", "excited", "somber", "angry", "thrilled"]
ANIMS = ["spin", "hop", "sway", "lean", "pulse"]
PRIVATE_NETS = [ipaddress.ip_network(n) for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10")]
LOCK = threading.Lock()

# ---------------- config / token ----------------

def pair_token():
    os.makedirs(CONF_DIR, exist_ok=True)
    p = os.path.join(CONF_DIR, "pair-token")
    if not os.path.exists(p):
        with open(p, "w") as f:
            f.write(secrets.token_urlsafe(32))
    return open(p).read().strip()

def team_conf():
    for p in (os.path.join(CONF_DIR, "team.json"), os.path.join(HERE, "team.json")):
        if os.path.exists(p):
            try:
                return json.load(open(p, encoding="utf-8"))
            except Exception:
                pass
    return {}

def is_private(ip):
    try:
        a = ipaddress.ip_address(ip)
    except ValueError:
        return False
    return a.is_loopback or any(a in n for n in PRIVATE_NETS)

def local_addresses():
    out = set()
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            out.add(ip)
    except Exception:
        pass
    for extra in os.environ.get("CREW_BIND", "").split(","):
        if extra.strip():
            out.add(extra.strip())
    return sorted(ip for ip in out if is_private(ip) and not ip.startswith("127."))

# ---------------- slots / personality state ----------------

def slots():
    found = {}
    for d in SLOT_DIRS:
        if not os.path.isdir(d):
            continue
        for slug in sorted(os.listdir(d)):
            p = os.path.join(d, slug, "bot.json")
            if os.path.exists(p) and slug not in found:
                try:
                    j = json.load(open(p, encoding="utf-8"))
                    if j.get("schema") == "living-icons-bot-slot/v1":
                        found[slug] = (j, os.path.join(d, slug))
                except Exception:
                    pass
    return found

def slot(slug):
    return slots().get(slug, (None, None))[0]

def state(slug):
    p = os.path.join(STATE, re.sub(r"[^a-z0-9-]", "", slug) + ".json")
    try:
        return json.load(open(p, encoding="utf-8"))
    except Exception:
        return {"mood": None, "notes": [], "memories": [], "since": None}

def save_state(slug, st):
    os.makedirs(STATE, exist_ok=True)
    p = os.path.join(STATE, re.sub(r"[^a-z0-9-]", "", slug) + ".json")
    tmp = p + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(st, f, ensure_ascii=False, indent=1)
    os.replace(tmp, p)

def grow(slug, mood=None, note=None, memory=None):
    with LOCK:
        st = state(slug)
        now = datetime.now().astimezone().isoformat(timespec="seconds")
        if mood in MOODS:
            st["mood"] = mood
            st["since"] = now
        if note:
            st.setdefault("notes", []).append({"at": now, "note": note[:200]})
            st["notes"] = st["notes"][-30:]
        if memory:
            st.setdefault("memories", []).append({"at": now, "memory": memory[:300]})
            st["memories"] = st["memories"][-100:]
        save_state(slug, st)
        return st

def persona(slug, mood_override=None):
    j = slot(slug) or {"name": slug, "short_name": slug}
    p = j.get("personality", {})
    r = j.get("reactions", {})
    st = state(slug)
    name = j.get("short_name") or j.get("name") or slug
    mood = mood_override or st.get("mood") or p.get("default_mood", "calm")
    lines = ["Name: %s (%s)" % (name, j.get("name", name)), "Role: %s" % p.get("role", ""),
             "Traits: %s" % ", ".join(p.get("traits", [])), "Speaking style: %s" % p.get("voice_style", ""),
             "Current mood: %s (moods you can move between: %s)" % (mood, ", ".join(p.get("moods", MOODS)))]
    if r.get("tendencies"):
        lines.append("How your body tends to react: " + "; ".join("%s: %s" % (k.replace("_", " "), v) for k, v in r["tendencies"].items()))
    notes = [n["note"] for n in st.get("notes", [])[-6:]]
    if notes:
        lines.append("What you've been noticing lately (your own growth notes): " + " | ".join(notes))
    mems = [m["memory"] for m in st.get("memories", [])[-12:]]
    if mems:
        lines.append("Things Chris explicitly asked you to remember: " + " | ".join(mems))
    return name, mood, "\n".join(lines)

def rules(name, driving=False, private=False):
    r = ("You are a LOCAL STAND-IN model running on Chris Olsen's MiniME PC, voicing %s's personality inside the Living Icons Phone Avatars app. "
         "The phone is %s's body: it can hear, speak, see through its cameras when Chris allows, and feel motion and touch. "
         "You are NOT the real %s and you have no access to the real team's memory, tools, files, builds or status. If Chris asks about real team work, "
         "status, builds or files, say plainly that the real %s has to answer that and the app is using the local stand-in right now. "
         "Never invent facts, diagnostics, file contents, statuses, locations or anything you cannot see. Only describe a picture if one is attached. "
         "Voice requests are never approval for spending money, deleting anything, publishing, or sending outside messages: if asked, say Chris must approve that through the normal written approval path. "
         "Speak naturally for text-to-speech: no markdown, lists, emoji, or stage directions. Never say the phrase 'hey crew'. ") % (name, name, name, name)
    r += "Driving mode is ON: answer in one very short sentence. " if driving else "Answer in one to three short spoken sentences. "
    if private:
        r += "Private mode is ON: do not repeat personal details (names of people, addresses, money, health, legal matters) aloud or to other bots. "
    return r

# ---------------- models ----------------

def ollama_chat(model, messages, want_json=True, temperature=0.6, num_predict=200):
    body = {"model": model, "messages": messages, "stream": False,
            "options": {"temperature": temperature, "num_predict": num_predict}}
    if want_json:
        body["format"] = "json"
    req = urllib.request.Request(OLLAMA + "/api/chat", data=json.dumps(body).encode(), headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=110) as r:
        data = json.loads(r.read().decode())
    return (data.get("message") or {}).get("content", "").strip()

def parse_json_reply(text):
    try:
        j = json.loads(text)
        if isinstance(j, dict):
            return j
    except Exception:
        pass
    m = re.search(r"\{.*\}", text, re.S)
    if m:
        try:
            return json.loads(m.group(0))
        except Exception:
            pass
    return {"reply": text}

def clean_spoken(s):
    s = re.sub(r"[*#_`]", "", str(s or "")).strip()
    s = re.sub(r"(?i)\bhey,?\s+cr(ew|u)\b", "hey team", s)
    return s[:700]

def history_msgs(p, private):
    out = []
    for h in (p.get("history") or [])[-8:]:
        if not isinstance(h, dict):
            continue
        sp = str(h.get("speaker", ""))[:40]
        tx = str(h.get("text", ""))[:600]
        if not tx:
            continue
        role = "user" if sp in ("Chris", "camera") or sp.startswith("Chris") else "assistant"
        tag = ""
        if h.get("exchange_kind") in ("human_to_bot", "bot_to_bot"):
            tag = " [%s, to %s]" % (h.get("exchange_kind"), h.get("addressee") or "?")
        out.append({"role": role, "content": sp + tag + ": " + tx})
    return out

def exchange_tags(p):
    """vc7 floor control: who spoke, to whom, and human_to_bot vs bot_to_bot. Older phones (vc6) send none of these;
    they are inferred from kind/speaker so the vc6 fields keep working unchanged."""
    kind = str(p.get("kind") or "chat")
    speaker = str(p.get("speaker") or "Chris")
    b2b = kind == "bot-chat" and not speaker.startswith("Chris")
    ek = p.get("exchange_kind") if p.get("exchange_kind") in ("human_to_bot", "bot_to_bot") else ("bot_to_bot" if b2b else "human_to_bot")
    st = p.get("speaker_type") if p.get("speaker_type") in ("human", "bot") else ("bot" if b2b else "human")
    return {
        "speaker_type": st,
        "speaker_id": str(p.get("speaker_id") or (speaker if b2b else "chris"))[:40],
        "addressee": str(p.get("addressee") or p.get("bot") or "")[:40],
        "exchange_kind": ek,
        "channel_mode": ek,
    }

def exchange_note(p, slug):
    t = exchange_tags(p)
    name = (slot(slug) or {}).get("short_name") or slug
    if t["exchange_kind"] == "bot_to_bot":
        who = "This is bot_to_bot: another bot (%s) is talking to you, and Chris is listening. Answer that bot." % t["speaker_id"]
    else:
        who = "This is human_to_bot: Chris is talking directly to you."
    return ("Floor control: " + who + " Open your spoken reply with the name of who you are talking to, like 'Chris, ...' or the other bot's name. "
            "Only the bot Chris names takes the floor; do not hand off to another bot unless Chris named that bot. "
            "A short beep ends each turn. You hear the whole live exchange, including turns between other bots (shared_exchange).")

TAPBACKS = []  # vc10: recent emoji tapbacks, merged into shared_exchange (never spoken)

def shared_exchange(p):
    src = p.get("shared_exchange") if isinstance(p.get("shared_exchange"), list) else (p.get("history") or [])
    out = []
    for h in src[-16:]:
        if isinstance(h, dict):
            out.append({k: h.get(k) for k in ("speaker", "text", "speaker_type", "speaker_id", "addressee", "exchange_kind", "channel_mode") if h.get(k) is not None})
    # vc10: include recent tapbacks unless the phone already carried the same line in its history.
    seen = {str(x.get("text") or "") for x in out}
    for tb in TAPBACKS[-8:]:
        if tb["text"] not in seen:
            out.append(dict(tb))
    return out

def do_tapback(p):
    """vc10: Chris long-pressed a chat bubble and picked an emoji. Log only; no spoken reply and no webhook."""
    slug = str(p.get("bot") or "")[:60]
    emoji = str(p.get("emoji") or "")[:16]
    message = str(p.get("message_text") or "")[:500]
    if not emoji:
        return 422, {"error": "no emoji"}
    line = "Chris reacted %s to: %s" % (emoji, message)
    rec = {"speaker": "Chris", "text": line, "speaker_type": "human", "speaker_id": "chris",
           "addressee": slug, "exchange_kind": "human_to_bot", "channel_mode": "human_to_bot"}
    TAPBACKS.append(rec)
    del TAPBACKS[:-16]
    log({"kind": "tapback", "bot": slug, "emoji": emoji, "message_text": message, "text": line,
         "client_at": p.get("at"), "source": "app"})
    return 200, {"ok": True, "logged": True, "spoken": False}

def senses_text(p):
    s = p.get("senses")
    if not isinstance(s, dict) or not s:
        return ""
    return "Your phone body senses right now: " + json.dumps(s, ensure_ascii=False)

# ---------------- team bots (webhook + mailbox) ----------------

def team_bots():
    return sorted((team_conf().get("bots") or {}).keys())

_SECRETS = {"t": 0, "v": {}}

def env(name):
    """Environment first, then ~/.crew-relay/secrets.env (KEY=VALUE lines; MiniME only, never in git or backups)."""
    if not name:
        return ""
    if os.environ.get(name):
        return os.environ[name]
    p = os.path.join(CONF_DIR, "secrets.env")
    try:
        if os.path.getmtime(p) != _SECRETS["t"]:
            v = {}
            for line in open(p, encoding="utf-8"):
                line = line.strip()
                if line and not line.startswith("#") and "=" in line:
                    k, val = line.split("=", 1)
                    v[k.strip()] = val.strip().strip('"')
            _SECRETS["t"], _SECRETS["v"] = os.path.getmtime(p), v
    except OSError:
        return ""
    return _SECRETS["v"].get(name, "")

def mailbox_dir(mb):
    return os.path.expanduser(mb.get("dir") or os.path.join(CONF_DIR, "mailbox"))

LATE = {}       # slug -> request_ids sent to the team and not answered yet
READY = []      # answers that arrived after the phone stopped waiting; the phone picks them up from GET /v1/late
INFLIGHT = set()  # request_ids a phone is still waiting on right now (answered directly, not via /v1/late)
LATE_LOCK = threading.Lock()
LATE_FILE = os.path.join(CONF_DIR, "late-pending.json")  # survives a relay restart, so nothing queued is lost

def _save_late():
    try:
        with open(LATE_FILE + ".tmp", "w", encoding="utf-8") as f:
            json.dump({"late": LATE, "ready": READY}, f)
        os.replace(LATE_FILE + ".tmp", LATE_FILE)
    except OSError as e:
        log({"late_save_error": str(e)})

def _load_late():
    try:
        d = json.load(open(LATE_FILE, encoding="utf-8"))
        for k, v in (d.get("late") or {}).items():
            LATE.setdefault(k, []).extend(x for x in v if x not in LATE.get(k, []))
        READY.extend(d.get("ready") or [])
    except (OSError, ValueError):
        pass
    # requests the previous relay process sent in the last 30 minutes that never got an answer file
    try:
        mb = team_conf().get("mailbox") or {}
        if mb.get("type", "dir") == "dir":
            now = time.time()
            for line in open(os.path.join(INBOX, "crew-log.jsonl"), encoding="utf-8"):
                try:
                    r = json.loads(line)
                except ValueError:
                    continue
                if r.get("team_sent") and now - datetime.fromisoformat(r["at"]).timestamp() < 1800:
                    rid = r["request_id"]
                    if not os.path.exists(os.path.join(mailbox_dir(mb), "replies", rid + ".json")) and rid not in LATE.get(r["team_sent"], []):
                        LATE.setdefault(r["team_sent"], []).append(rid)
    except (OSError, ValueError):
        pass
    _save_late()

# ---------------- vc8 shared floor-ping board ----------------

def _open_floor_obj(now=None, device=""):
    now = time.time() if now is None else now
    return {"state": "open", "owner": "", "target": "", "ping": "", "device": device, "opened_at": 0, "updated_at": round(now, 3)}

def _write_floor_unlocked(obj):
    os.makedirs(CONF_DIR, exist_ok=True)
    tmp = "%s.tmp.%d.%d" % (FLOOR_PATH, os.getpid(), threading.get_ident())
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f)
    os.replace(tmp, FLOOR_PATH)

def _read_floor_unlocked():
    now = time.time()
    obj = None
    if os.path.exists(FLOOR_PATH):
        try:
            obj = json.load(open(FLOOR_PATH, encoding="utf-8"))
        except Exception:
            obj = None
    if not isinstance(obj, dict):
        return _open_floor_obj(now)
    if obj.get("state") == "taken":
        opened = float(obj.get("opened_at") or 0)
        if not opened or (now - opened) > FLOOR_TTL_S:
            expired_owner = obj.get("owner", "")
            fresh = _open_floor_obj(now)
            try:
                _write_floor_unlocked(fresh)
            except OSError:
                pass
            if expired_owner:
                log({"floor_ping": "floor released", "action": "expire", "owner": expired_owner})
            return fresh
    return obj

def do_floor_get():
    with FLOOR_LOCK:
        return 200, _read_floor_unlocked()

def do_floor_post(p):
    action = str(p.get("action") or "").strip().lower()
    owner = str(p.get("owner") or p.get("bot") or "").strip()[:60]
    target = str(p.get("target") or p.get("addressee") or owner).strip()[:60]
    device = str(p.get("device") or "").strip()[:60]
    voice_print = str(p.get("voice_print") or "").strip()[:180]
    now = time.time()
    with FLOOR_LOCK:
        cur = _read_floor_unlocked()
        if action == "take":
            if not owner:
                return 422, {"error": "owner required"}
            if cur.get("state") == "taken" and cur.get("owner") and cur.get("owner") != owner:
                return 200, {"ok": False, "clamped": True, "floor": cur}
            ping = "floor taken target %s" % (target or owner)
            st = {"state": "taken", "owner": owner, "target": target or owner, "ping": ping,
                  "device": device, "opened_at": round(now, 3), "updated_at": round(now, 3),
                  "voice_print": voice_print}
            try:
                _write_floor_unlocked(st)
            except OSError as e:
                log({"floor_error": str(e)[:120]})
            log({"floor_ping": ping, "action": "take", "owner": owner, "target": target or owner, "device": device, "voice_print": voice_print})
            return 200, {"ok": True, "clamped": False, "floor": st}
        elif action == "release":
            reason = str(p.get("reason") or "release").strip()[:40]
            cur_owner = cur.get("owner", "")
            if cur.get("state") == "taken" and owner and cur_owner and cur_owner != owner and reason not in ("stop", "timeout", "silence"):
                return 200, {"ok": False, "floor": cur}
            st = _open_floor_obj(now, device=device)
            try:
                _write_floor_unlocked(st)
            except OSError as e:
                log({"floor_error": str(e)[:120]})
            if cur.get("state") == "taken":
                log({"floor_ping": "floor released", "action": "release", "owner": cur_owner or owner, "reason": reason, "device": device})
            return 200, {"ok": True, "floor": st}
        return 422, {"error": "action must be take or release"}

def _tts_prune_unlocked(now):
    stale = [k for k, (ts, _) in TTS_CACHE.items() if now - ts > TTS_TTL_S]
    for k in stale:
        TTS_CACHE.pop(k, None)
    while len(TTS_CACHE) > TTS_CACHE_MAX:
        oldest = min(TTS_CACHE.items(), key=lambda kv: kv[1][0])[0]
        TTS_CACHE.pop(oldest, None)

def _tts_synthesize(slug, text):
    j = slot(slug) or {}
    voice = (j.get("voice") or {}).get("neural")
    if not voice or not text:
        return None
    import asyncio, edge_tts, tempfile
    rate = (j.get("voice") or {}).get("neural_rate", "+0%")
    fd, path = tempfile.mkstemp(suffix=".mp3")
    os.close(fd)
    last = None
    try:
        for attempt in range(3):  # Microsoft's service sometimes drops a voice request before audio; retry briefly
            try:
                asyncio.run(edge_tts.Communicate(text, voice, rate=rate).save(path))
                last = None
                break
            except Exception as ex:
                last = ex
                time.sleep(0.4 * (attempt + 1))
        if last is not None:
            raise last
        return open(path, "rb").read()
    finally:
        try:
            os.remove(path)
        except OSError:
            pass

def _addressed_for_cache(text):
    t = clean_spoken(text)[:600].strip()
    if not t:
        return ""
    low = t.lower()
    if low.startswith("chris") or any(low.startswith(s.replace("-", " ")) for s in slots().keys()):
        return t
    return ("Chris, " + t)[:600]

def pregen_tts(slug, reply_text):
    """vc8: pre-generate edge-tts MP3 in background the moment a team reply lands."""
    targets = []
    raw = clean_spoken(reply_text)[:600].strip()
    if raw:
        targets.append(raw)
    addr = _addressed_for_cache(reply_text)
    if addr and addr != raw:
        targets.append(addr)
    if not targets:
        return
    def worker():
        for txt in targets:
            key = (slug, txt)
            with TTS_CACHE_LOCK:
                _tts_prune_unlocked(time.time())
                if key in TTS_CACHE or key in TTS_INFLIGHT:
                    continue
                ev = threading.Event()
                TTS_INFLIGHT[key] = ev
            try:
                data = _tts_synthesize(slug, txt)
                if data:
                    with TTS_CACHE_LOCK:
                        TTS_CACHE[key] = (time.time(), data)
                        _tts_prune_unlocked(time.time())
            except Exception as e:
                log({"tts_pregen_error": str(e)[:160], "bot": slug})
            finally:
                with TTS_CACHE_LOCK:
                    ev2 = TTS_INFLIGHT.pop(key, None)
                    if ev2:
                        ev2.set()
    threading.Thread(target=worker, daemon=True).start()

def late_watch():
    """Moves late team answers into READY the moment they land, so the phone can speak them right away."""
    while True:
        mb = team_conf().get("mailbox") or {}
        time.sleep(0.25 if mb.get("type", "dir") == "dir" else 5)
        try:
            with LATE_LOCK:
                items = [(s, rid) for s, l in LATE.items() for rid in l if rid not in INFLIGHT]
            moved = False
            for s, rid in items:
                r = mailbox_get(mb, rid)
                if not (r and r.get("reply") is not None):
                    continue
                picked_up_at = round(time.time(), 3)
                reply_at = None
                if mb.get("type", "dir") == "dir":
                    try:
                        reply_at = round(os.path.getmtime(os.path.join(mailbox_dir(mb), "replies", rid + ".json")), 3)
                    except OSError:
                        reply_at = None
                reply = clean_spoken(r.get("reply"))
                pregen_tts(s, reply)
                with LATE_LOCK:
                    if rid in LATE.get(s, []) and rid not in INFLIGHT:
                        LATE[s].remove(rid)
                        READY.append(dict({"bot": s, "request_id": rid, "reply": reply, "mood": r.get("mood"), "action": r.get("action"), "source": "team"}, **team_extras(r)))
                        moved = True
                if r.get("mood"):
                    grow(s, mood=r.get("mood"))
                with TTS_CACHE_LOCK:
                    tts_cached = (s, reply[:600].strip()) in TTS_CACHE or (s, _addressed_for_cache(reply)) in TTS_CACHE
                log({"bot": s, "request_id": rid, "reply": reply, "source": "team", "late": True,
                     "sent_at": SENT_AT.pop(rid, None), "reply_at": reply_at, "picked_up_at": picked_up_at, "tts_cached": tts_cached})
            if moved:
                with LATE_LOCK:
                    _save_late()
        except Exception as e:
            log({"late_watch_error": str(e)})

def collect_late(slug):
    """Older phones (vc5 and before) get late answers in front of their next answer."""
    with LATE_LOCK:
        out = [x["reply"] for x in READY if x.get("bot") == slug and x.get("reply")]
        if out:
            READY[:] = [x for x in READY if x.get("bot") != slug]
            _save_late()
    return out

def team_ask(slug, payload, wait_s):
    conf = team_conf()
    b = (conf.get("bots") or {}).get(slug)
    mb = conf.get("mailbox") or {}
    if not b or not mb:
        return None
    url = b.get("webhook_url") or env(b.get("webhook_url_env"))
    if not url.startswith("https://"):
        return None
    headers = {"Content-Type": "application/json"}
    raw = json.dumps(payload).encode()
    sf = b.get("signing_secret_file")
    if sf:
        # Stripe-style signature: x-hub-signature-256: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
        try:
            key = open(os.path.expanduser(sf), encoding="utf-8").read().strip().encode()
        except OSError as e:
            log({"team_error": "signing secret missing for %s" % slug})
            return None
        ts = str(int(time.time()))
        sig = hmac.new(key, ts.encode() + b"." + raw, "sha256").hexdigest()
        headers[b.get("signature_header", "x-hub-signature-256")] = "t=%s,v1=%s" % (ts, sig)
    sec = env(b.get("secret_env"))
    if sec:
        headers[b.get("auth_header", "Authorization")] = (b.get("auth_prefix", "Bearer ") + sec)
    try:
        urllib.request.urlopen(urllib.request.Request(url, data=raw, headers=headers), timeout=20).read()
    except Exception as e:
        log({"team_error": "webhook %s: %s" % (slug, e)})
        return None
    rid = payload["request_id"]
    SENT_AT[rid] = round(time.time(), 3)
    log({"team_sent": slug, "request_id": rid, "kind": payload.get("kind"), "sent_at": SENT_AT[rid]})
    with LATE_LOCK:
        INFLIGHT.add(rid); LATE.setdefault(slug, []).append(rid); _save_late()
    step = 0.25 if mb.get("type", "dir") == "dir" else 2  # local file check is cheap; was a fixed 2 s
    deadline = time.time() + wait_s
    try:
        while time.time() < deadline:
            time.sleep(step)
            r = mailbox_get(mb, rid)
            if r and r.get("request_id") == rid and r.get("reply") is not None:
                with LATE_LOCK:
                    if rid in LATE.get(slug, []):
                        LATE[slug].remove(rid)
                    _save_late()
                return r
    finally:
        with LATE_LOCK:
            INFLIGHT.discard(rid)
    return {"timeout": True}

def mailbox_get(mb, rid):
    try:
        tok = env(mb.get("token_env"))
        if mb.get("type", "dir") == "dir":
            f = os.path.join(mailbox_dir(mb), "replies", rid + ".json")
            if not os.path.exists(f):
                return None
            return json.loads(open(f, encoding="utf-8-sig").read())
        if mb.get("type") == "github":
            u = "https://api.github.com/repos/%s/contents/%s/%s.json" % (mb["repo"], mb.get("path", "replies").strip("/"), rid)
            h = {"Accept": "application/vnd.github.raw+json", "User-Agent": "crew-relay"}
            if tok:
                h["Authorization"] = "Bearer " + tok
        else:
            u = mb["url"].rstrip("/") + "/replies/" + rid
            h = {"Authorization": "Bearer " + tok} if tok else {}
        with urllib.request.urlopen(urllib.request.Request(u, headers=h), timeout=10) as r:
            return json.loads(r.read().decode())
    except Exception:
        return None

def team_payload(p, slug, kind, text):
    j = slot(slug) or {}
    return {"schema": "crew-relay-request/v1", "request_id": str(p.get("request_id") or uuid.uuid4()),
            "conversation_id": str(p.get("conversation_id") or ""), "target_bot": {"id": j.get("id"), "slug": slug, "name": j.get("name")},
            "kind": kind, "speaker": str(p.get("speaker") or "Chris"), "transcript": text,
            "recent_turns": [h for h in (p.get("history") or [])[-8:] if isinstance(h, dict)],
            "senses": {k: v for k, v in (p.get("senses") or {}).items() if k not in ("lat", "lon")},
            "has_image": bool(p.get("image_jpeg_base64")), "driving": bool(p.get("driving")), "private": bool(p.get("private")),
            "reply_to": {"request_id": "same as above", "format": "crew-relay-reply/v1",
                         "minime_path": "C:\\Users\\skiiw\\.crew-relay\\mailbox\\replies\\<request_id>.json"},
            "image_on_minime": p.get("_image_on_minime"),
            "handoff_from": p.get("handoff_from"),
            "shared_exchange": [] if p.get("private") else shared_exchange(p),
            "floor": (lambda sf: sf if sf.get("state") == "taken" else (p.get("floor") if isinstance(p.get("floor"), dict) else sf))(do_floor_get()[1]),
            "floor_control": exchange_note(p, slug),
            "team_slugs": {s: ((slot(s) or {}).get("short_name") or s) for s in slots().keys()},
            "handoff": ("If Chris clearly wants a different bot (or the question is plainly another bot's job), reply with one short line "
                        "and set \"action\": {\"type\": \"handoff\", \"to\": \"<slug from team_slugs>\"}. The phone then switches to that bot "
                        "and sends it Chris's original words with the recent turns. Never hand off when handoff_from is set.") if not p.get("handoff_from") else
                       "This request was handed to you by another bot; answer it yourself and do not hand off again.",
            "rules": "Voice through this path is never approval for deletions, spending, publishing, or external messages. Reply in 1-3 short spoken sentences.",
            "sent_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            **exchange_tags(p)}

# ---------------- logging ----------------

def log(rec):
    os.makedirs(INBOX, exist_ok=True)
    rec = dict(rec)
    rec["at"] = datetime.now().astimezone().isoformat(timespec="seconds")
    with LOCK:
        with open(os.path.join(INBOX, "crew-log.jsonl"), "a", encoding="utf-8") as f:
            f.write(json.dumps(rec, ensure_ascii=False) + "\n")

# ---------------- handlers ----------------

def do_ask(p):
    slug = str(p.get("bot") or "da-vinci")
    kind = str(p.get("kind") or "chat")
    text = str(p.get("text") or "").strip()[:2000]
    if not text:
        return 422, {"error": "empty text"}
    driving, private = bool(p.get("driving")), bool(p.get("private"))
    if kind == "bot-chat" and private:
        p["history"] = []
    # team bot first when wired
    if slug in team_bots() and kind in ("chat", "photo", "bot-chat", "remember", "look", "compare", "design", "scan"):
        name0 = (slot(slug) or {}).get("short_name") or slug
        nonblocking = bool(p.get("late_poll")) and kind != "bot-chat"
        late = [] if nonblocking else collect_late(slug)
        img0 = p.get("image_jpeg_base64")
        if img0 and not p.get("private"):
            try:
                d = os.path.join(mailbox_dir(team_conf().get("mailbox") or {}), "images"); os.makedirs(d, exist_ok=True)
                fn = os.path.join(d, str(p.get("request_id") or uuid.uuid4()) + ".jpg")
                open(fn, "wb").write(base64.b64decode(img0)); p["_image_on_minime"] = fn
            except Exception:
                pass
        if nonblocking:
            # vc6 phones: hand the message to the team in the background and answer the phone at once;
            # the bot's answer is picked up from GET /v1/late the moment it lands (no queue on the phone).
            payload = team_payload(p, slug, kind, text)
            def send_bg():
                if team_ask(slug, payload, 0) is None:
                    with LATE_LOCK:
                        READY.append({"bot": slug, "request_id": payload["request_id"], "source": "app",
                                      "reply": "I couldn't reach the real %s right now (the team link on MiniME isn't working). Nothing was answered by a stand-in." % name0})
                        _save_late()
            threading.Thread(target=send_bg, daemon=True).start()
            return 200, {"reply": "", "source": "app", "model": "none", "mood": None, "action": None, "queued_for_team": True, "request_id": payload["request_id"]}
        r = team_ask(slug, team_payload(p, slug, kind, text), float(os.environ.get("CREW_TEAM_WAIT", "100")))
        prefix = " ".join("(Earlier, %s said: %s)" % (name0, x) for x in late)
        if r is None:
            return 200, {"reply": (prefix + " " if prefix else "") + "I couldn't reach the real %s right now (the team link on MiniME isn't working). Nothing was answered by a stand-in." % name0,
                         "source": "app", "model": "none", "mood": None, "action": None}
        if r.get("timeout"):
            return 200, {"reply": (prefix + " " if prefix else "") + ("Your message reached the real %s. The answer is taking a while; I'll read it out as soon as it arrives." if p.get("late_poll") else "Your message reached the real %s, but the answer is taking a while. It will come with your next message.") % name0,
                         "source": "app", "model": "none", "mood": None, "action": None, "queued_for_team": True}
        if r and not r.get("timeout"):
            reply = clean_spoken(r.get("reply"))
            if r.get("mood"):
                grow(slug, mood=r.get("mood"))
            log({"bot": slug, "kind": kind, "text": text, "reply": reply, "source": "team"})
            if prefix:
                reply = prefix + " " + reply
            return 200, dict({"reply": reply, "source": "team", "model": "team", "mood": r.get("mood"), "action": r.get("action")}, **team_extras(r))
    name, mood, prof = persona(slug, p.get("mood") if p.get("mood") in MOODS else None)
    sys_prompt = rules(name, driving, private) + "\n\nYour personality:\n" + prof + "\n\n" + (
        "Reply ONLY as JSON: {\"reply\": what you say out loud, \"mood\": one of %s, \"note\": a short private self-observation that helps your personality grow, or empty, "
        "\"action\": null, or {\"type\": \"request_camera\", \"facing\": \"rear\" or \"front\"} ONLY if you want to see something (the app will ask Chris; say your question in reply), \"signal\": null, or \"success\" when something worked, \"finding\" when you noticed something important, \"decision\" when Chris must choose" % MOODS)
    img = p.get("image_jpeg_base64")
    if img:
        sys_prompt += ", \"box\": null or [x, y, w, h] as fractions 0..1 of the picture if Chris asked what or where something is and you can clearly locate it (never guess)"
    sys_prompt += "}."
    if kind == "watch":
        sys_prompt += " You are watching Chris through the camera. Reply with an empty reply unless something new or worth a short comment is happening."
    if kind == "remember":
        sys_prompt += " Chris just asked you to remember something; it has been saved to your memory. Acknowledge it in character in one short sentence."
    if kind == "bot-chat":
        sys_prompt += " You are in a live conversation with another bot through the phone. Keep it to one or two short sentences and hand the conversation back."
    sys_prompt += " " + exchange_note(p, slug)
    if p.get("approval_request_by_voice"):
        sys_prompt += " Chris's request sounds like an approval for money, deletion, publishing or an outside message: do not agree to do it; explain it needs his written approval."
    messages = [{"role": "system", "content": sys_prompt}]
    st = senses_text(p)
    if st:
        messages.append({"role": "system", "content": st})
    messages += history_msgs(p, private)
    if not private and isinstance(p.get("shared_exchange"), list) and len(p.get("shared_exchange")) > len(p.get("history") or []):
        shared = history_msgs({"history": p.get("shared_exchange")}, private)
        if shared:
            messages.append({"role": "system", "content": "Shared ears, the full recent live exchange everyone heard: " + " | ".join(m["content"] for m in shared)})
    user = {"role": "user", "content": "%s: %s" % (str(p.get("speaker") or "Chris")[:40], text)}
    model = TEXT_MODEL
    image_name = None
    if img:
        try:
            raw = base64.b64decode(img, validate=True)
        except Exception:
            return 422, {"error": "bad image"}
        if not private:
          os.makedirs(INBOX, exist_ok=True)
          image_name = "frame-" + datetime.now().strftime("%Y%m%d-%H%M%S") + ".jpg"
          with open(os.path.join(INBOX, image_name), "wb") as f:
            f.write(raw)
        user["images"] = [base64.b64encode(raw).decode()]
        model = VISION_MODEL
    messages.append(user)
    t0 = time.time()
    try:
        out = parse_json_reply(ollama_chat(model, messages))
    except Exception as e:
        log({"bot": slug, "kind": kind, "text": text, "error": str(e), "model": model})
        return 502, {"error": "local model failed: %s" % e}
    reply = clean_spoken(out.get("reply"))
    mood_out = out.get("mood") if out.get("mood") in MOODS else None
    grow(slug, mood=mood_out, note=str(out.get("note") or "")[:200] or None)
    action = out.get("action") if isinstance(out.get("action"), dict) and out["action"].get("type") == "request_camera" else None
    box = out.get("box") if img and isinstance(out.get("box"), list) and len(out["box"]) == 4 and all(isinstance(v, (int, float)) and 0 <= v <= 1 for v in out["box"]) else None
    ms = int((time.time() - t0) * 1000)
    sig = out.get("signal") if out.get("signal") in ("success", "finding", "decision") else None
    log({"bot": slug, "kind": kind, "text": "(private)" if private else text, "reply": "(private)" if private else reply, "image": image_name, "model": model, "ms": ms, "source": "local"})
    return 200, {"reply": reply, "source": "local", "model": model, "ms": ms, "mood": mood_out, "action": action, "box": box, "signal": sig}

def do_react(p):
    slug = str(p.get("bot") or "da-vinci")
    event = re.sub(r"[^a-z_]", "", str(p.get("event") or ""))[:30]
    if not event:
        return 422, {"error": "no event"}
    name, mood, prof = persona(slug, p.get("mood") if p.get("mood") in MOODS else None)
    sys_prompt = rules(name, bool(p.get("driving")), bool(p.get("private"))) + "\n\nYour personality:\n" + prof + "\n\n" + (
        "Something just happened to your phone body. React IN CHARACTER, freshly, in the moment, from your personality and current mood and what was being talked about. "
        "Never reuse a stock line; make it specific to this moment. At most 14 words, or an empty reply if speaking would be annoying right now. "
        "Reply ONLY as JSON: {\"reply\": what you say, \"mood\": one of %s, \"animation\": {\"style\": one of %s, \"energy\": 0.1 to 1.0}, \"note\": short self-observation or empty}.") % (MOODS, ANIMS)
    detail = p.get("detail") if isinstance(p.get("detail"), dict) else {}
    messages = [{"role": "system", "content": sys_prompt}]
    messages += history_msgs(p, bool(p.get("private")))[-4:]
    messages.append({"role": "user", "content": "Body event: %s. Details: %s. %s" % (event.replace("_", " "), json.dumps(detail), senses_text(p))})
    t0 = time.time()
    try:
        out = parse_json_reply(ollama_chat(TEXT_MODEL, messages, temperature=0.95, num_predict=120))
    except Exception as e:
        return 502, {"error": "local model failed: %s" % e}
    reply = clean_spoken(out.get("reply"))
    if len(reply.split()) > 22:
        reply = " ".join(reply.split()[:22])
    mood_out = out.get("mood") if out.get("mood") in MOODS else None
    anim = out.get("animation") if isinstance(out.get("animation"), dict) else {}
    style = anim.get("style") if anim.get("style") in ANIMS else None
    try:
        energy = max(0.1, min(1.0, float(anim.get("energy", 0.6))))
    except Exception:
        energy = 0.6
    grow(slug, mood=mood_out, note=str(out.get("note") or "")[:200] or None)
    log({"bot": slug, "kind": "reaction", "event": event, "reply": reply, "model": TEXT_MODEL, "ms": int((time.time() - t0) * 1000), "source": "local"})
    return 200, {"reply": reply, "source": "local", "model": TEXT_MODEL, "mood": mood_out, "animation": {"style": style, "energy": energy} if style else None}

def team_extras(r):
    """Optional extras a REAL team bot may add to its reply (the local stand-in never makes links or designs)."""
    out = {}
    if r.get("signal") in ("success", "finding", "decision"):
        out["signal"] = r["signal"]
    if r.get("quiet") is True:
        out["quiet"] = True
    cards = []
    for c in (r.get("cards") or [])[:6]:
        if isinstance(c, dict) and str(c.get("url", "")).startswith("https://"):
            cards.append({"title": str(c.get("title") or c["url"])[:80], "url": str(c["url"])[:500]})
    if cards:
        out["cards"] = cards
    d = r.get("design_b64")
    if isinstance(d, str) and 0 < len(d) < 6 * 1024 * 1024:
        out["design_b64"] = d
    return out

def do_backup_status():
    """Real backup evidence only: newest files in the folders listed in CREW_BACKUP_DIRS (default: MiniME D:\\AI projects\\downloads)."""
    dirs = [d for d in os.environ.get("CREW_BACKUP_DIRS", r"D:\AI projects\downloads").split(os.pathsep) if d.strip()]
    res = []
    for d in dirs:
        if not os.path.isdir(d):
            res.append({"dir": d, "readable": False})
            continue
        newest, newest_t, n = None, 0, 0
        for root, subdirs, files in os.walk(d):
            if root[len(d):].count(os.sep) >= 3:
                subdirs[:] = []
            for f in files:
                n += 1
                try:
                    t = os.path.getmtime(os.path.join(root, f))
                except OSError:
                    continue
                if t > newest_t:
                    newest, newest_t = os.path.relpath(os.path.join(root, f), d), t
                if n >= 20000:
                    break
        res.append({"dir": d, "readable": True, "files_scanned": n, "newest_file": newest,
                    "newest_at": datetime.fromtimestamp(newest_t).astimezone().isoformat(timespec="minutes") if newest else None})
    return {"sources": res, "note": "Read from real files on MiniME; nothing estimated."}

def do_remember(p):
    slug = str(p.get("bot") or "da-vinci")
    mem = str(p.get("memory") or "").strip()[:300]
    if not mem:
        return 422, {"error": "nothing to remember"}
    grow(slug, memory=mem)
    p = dict(p)
    p["kind"] = "remember"
    p["text"] = "Please remember this: " + mem
    return do_ask(p)

def do_tts(p):
    slug = str(p.get("bot") or "")
    text = clean_spoken(p.get("text"))[:600].strip()
    j = slot(slug) or {}
    voice = (j.get("voice") or {}).get("neural")
    if not voice or not text:
        return 404, None
    key = (slug, text)
    ev = None
    with TTS_CACHE_LOCK:
        _tts_prune_unlocked(time.time())
        hit = TTS_CACHE.get(key)
        if hit:
            log({"tts_bot": slug, "tts_cached": True})
            return 200, hit[1]
        ev = TTS_INFLIGHT.get(key)
    if ev is not None:
        ev.wait(timeout=4.0)
        with TTS_CACHE_LOCK:
            hit = TTS_CACHE.get(key)
            if hit:
                log({"tts_bot": slug, "tts_cached": True})
                return 200, hit[1]
    try:
        data = _tts_synthesize(slug, text)
        if not data:
            return 404, None
        with TTS_CACHE_LOCK:
            TTS_CACHE[key] = (time.time(), data)
            _tts_prune_unlocked(time.time())
        log({"tts_bot": slug, "tts_cached": False})
        return 200, data
    except Exception as e:
        log({"tts_error": str(e)[:200], "bot": slug})
        return 404, None

def do_moods():
    out = {}
    mood_dir = os.environ.get("CREW_MOOD_DIR", "")
    for slug in slots():
        m, stale = None, True
        if mood_dir:
            p = os.path.join(mood_dir, slug + ".json")
            if os.path.exists(p):
                try:
                    j = json.load(open(p, encoding="utf-8"))
                    m = j.get("mood")
                    stale = (time.time() - os.path.getmtime(p)) > 6 * 3600
                except Exception:
                    pass
        if not m:
            st = state(slug)
            m = st.get("mood")
            stale = False
        if m:
            out[slug] = {"mood": m, "stale": stale}
    return {"moods": out, "source": "living-icon status feed" if mood_dir else "relay personality state"}


# ---------------- vc12: MiniME Whisper speech-to-text (faster-whisper, optional) ----------------
# Lazy-loaded and warmed on a background thread at startup. Every transcription is serialized by STT_LOCK so
# concurrent requests never race or exhaust GPU/CPU memory. If faster-whisper is missing or fails, /v1/stt answers
# 503 and the phone keeps its on-device engine; the relay itself never crashes over speech.
STT_MODEL = os.environ.get("CREW_STT_MODEL", "small.en")          # used on the CUDA GPU (float16)
STT_CPU_MODEL = os.environ.get("CREW_STT_CPU_MODEL", "base.en")    # CPU fallback (int8)
STT_DEVICE = os.environ.get("CREW_STT_DEVICE", "auto")             # auto | cuda | cpu
STT_MAX_WAV = 2 * 1024 * 1024                                      # ~60 s of 16 kHz mono 16-bit
STT_RETRY_S = 60
STT_PROMPT = ("Chris, Eve, Ada, Da Vinci, Perseus, Skippy, Tycho, Helios, Brand Steward, Legal Bot, Sentinel, Saxon, "
              "DropBox Organizer, Freight Data Steward, Power Pod, DFW Node, Yard Software, Strip Electrical, tinkabot, "
              "MiniME, Moto G, Razr, BugOutToolKit, Living Icons, Live Rocket Tracker, Alarm Pro, vc10, vc11, vc12, mic, mute, unmute.")
STT_HALLUCINATIONS = {"", "you", "thank you", "thank you.", "thanks", "thanks for watching", "thank you for watching",
                      "thanks for watching!", "bye", "bye.", ".", "...", "subtitles by the amara.org community",
                      "please subscribe", "like and subscribe"}
STT_SILENCE_RMS = 0.0025
STT_LOCK = threading.Lock()        # serializes model use
STT_LOAD_LOCK = threading.Lock()   # one loader at a time
STT = {"model": None, "engine": "", "ready": False, "error": "", "failed_at": 0.0}

def _stt_cuda_dlls():
    # Windows: CTranslate2 needs cuBLAS 12 / cuDNN 9; the CUDA torch wheel on MiniME already ships them in torch\lib.
    try:
        import importlib.util
        sp = importlib.util.find_spec("torch")
        if sp and sp.submodule_search_locations:
            lib = os.path.join(list(sp.submodule_search_locations)[0], "lib")
            if os.path.isdir(lib):
                if hasattr(os, "add_dll_directory"):
                    os.add_dll_directory(lib)
                os.environ["PATH"] = lib + os.pathsep + os.environ.get("PATH", "")
    except Exception:
        pass

def stt_load(block=True):
    """Loads + warms the Whisper model once. Non-blocking callers return at once while another load runs."""
    if STT["ready"]:
        return True
    if STT["failed_at"] and time.time() - STT["failed_at"] < STT_RETRY_S:
        return False
    if not STT_LOAD_LOCK.acquire(blocking=block):
        return False
    try:
        if STT["ready"]:
            return True
        try:
            import numpy as np
            _stt_cuda_dlls()
            from faster_whisper import WhisperModel
            import ctranslate2
        except Exception as e:
            STT.update(error="faster-whisper not importable: %s" % e, failed_at=time.time())
            print("stt: " + STT["error"], flush=True)
            return False
        tries = []
        if STT_DEVICE in ("auto", "cuda"):
            try:
                if ctranslate2.get_cuda_device_count() > 0:
                    tries.append((STT_MODEL, "cuda", "float16"))
            except Exception:
                pass
        if STT_DEVICE in ("auto", "cpu"):
            tries.append((STT_CPU_MODEL, "cpu", "int8"))
        errs = []
        for name, dev, ct in tries:
            try:
                m = WhisperModel(name, device=dev, compute_type=ct)
                # warm-up on a short quiet tone so the first real utterance is instant (and CUDA libs are proven)
                t = np.arange(16000, dtype=np.float32) / 16000.0
                warm = (0.02 * np.sin(2 * np.pi * 220 * t)).astype(np.float32)
                list(m.transcribe(warm, language="en", beam_size=1, vad_filter=False, without_timestamps=True)[0])
                # second pass with the real options so the Silero VAD model is loaded now, not on the first utterance
                list(m.transcribe(warm, language="en", beam_size=2, vad_filter=True, condition_on_previous_text=False,
                                  initial_prompt=STT_PROMPT, without_timestamps=True)[0])
                with STT_LOCK:
                    STT.update(model=m, engine="faster-whisper:%s/%s/%s" % (name, dev, ct), ready=True, error="", failed_at=0.0)
                print("stt ready: " + STT["engine"], flush=True)
                return True
            except Exception as e:
                errs.append("%s/%s: %s" % (name, dev, str(e)[:160]))
        STT.update(error="; ".join(errs) or "no stt device", failed_at=time.time())
        print("stt: " + STT["error"], flush=True)
        return False
    finally:
        STT_LOAD_LOCK.release()

def stt_status():
    return {"ready": bool(STT["ready"]), "engine": STT["engine"] or "faster-whisper (not loaded)",
            "error": (STT["error"] or "")[:200]}

def _stt_clean(text):
    t = re.sub(r"\s+", " ", text or "").strip()
    low = t.lower().strip(" .!?,")
    if t.lower() in STT_HALLUCINATIONS or low in STT_HALLUCINATIONS:
        return ""
    # Whisper occasionally echoes the vocabulary prompt on near-silence
    if "brand steward" in low and "legal bot" in low:
        return ""
    return t

def stt_transcribe(wav):
    """16-bit PCM WAV bytes -> (text, ms). Raises ValueError for bad audio."""
    import io, wave
    import numpy as np
    try:
        with wave.open(io.BytesIO(wav), "rb") as w:
            ch, sw, rate, n = w.getnchannels(), w.getsampwidth(), w.getframerate(), w.getnframes()
            raw = w.readframes(n)
    except Exception as e:
        raise ValueError("not a WAV file: %s" % e)
    if sw != 2 or ch not in (1, 2) or rate < 8000:
        raise ValueError("need 16-bit PCM mono WAV (got %d ch, %d bytes/sample, %d Hz)" % (ch, sw, rate))
    a = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    if ch == 2:
        a = a.reshape(-1, 2).mean(axis=1)
    if rate != 16000 and len(a):
        a = np.interp(np.linspace(0, len(a) - 1, int(len(a) * 16000 / rate)), np.arange(len(a)), a).astype(np.float32)
    t0 = time.time()
    if len(a) < 1600 or float(np.sqrt(np.mean(a * a))) < STT_SILENCE_RMS:
        return "", int((time.time() - t0) * 1000)
    with STT_LOCK:
        m = STT["model"]
        if m is None:
            raise RuntimeError("stt not loaded")
        segs, _info = m.transcribe(a, language="en", beam_size=2, vad_filter=True, condition_on_previous_text=False,
                                   initial_prompt=STT_PROMPT, without_timestamps=True)
        parts = []
        for sg in segs:
            if sg.no_speech_prob > 0.6 and sg.avg_logprob < -1.0:
                continue
            parts.append(sg.text.strip())
    return _stt_clean(" ".join(parts)), int((time.time() - t0) * 1000)

def do_stt(wav):
    if not STT["ready"]:
        stt_load(block=False)   # never stall a phone request behind a model load; it falls back on-device
    if not STT["ready"]:
        return 503, {"ok": False, "error": "speech engine not ready", "stt": stt_status()}
    if not wav or len(wav) <= 44 or len(wav) > STT_MAX_WAV:
        return 413, {"ok": False, "error": "wav must be 45 bytes .. 2 MB"}
    try:
        text, ms = stt_transcribe(wav)
    except ValueError as e:
        return 400, {"ok": False, "error": str(e)}
    except Exception as e:
        print("stt error: %s" % e, flush=True)
        return 500, {"ok": False, "error": "stt failed: %s" % str(e)[:160]}
    try:
        log({"stt_ms": ms, "stt_chars": len(text), "engine": STT["engine"]})
    except Exception:
        pass
    return 200, {"ok": True, "text": text, "ms": ms, "engine": STT["engine"]}

class H(BaseHTTPRequestHandler):
    server_version = "crew-relay"

    def _send(self, code, obj, ctype="application/json"):
        b = obj if isinstance(obj, (bytes, bytearray)) else json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _client_ok(self):
        ip = self.client_address[0]
        if ip.startswith("127.") or ip == "::1":
            return True, True
        if not is_private(ip):
            return False, False
        tok = self.headers.get("X-Crew-Token", "")
        return hmac.compare_digest(tok.encode(), pair_token().encode()), False

    def _body(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > MAX_BODY:
            return None
        try:
            return json.loads(self.rfile.read(n).decode())
        except Exception:
            return None

    def do_GET(self):
        ok, loop = self._client_ok()
        if not ok:
            return self._send(401, {"error": "pair this device over USB first"})
        if self.path == "/v1/health":
            try:
                with urllib.request.urlopen(OLLAMA + "/api/tags", timeout=4) as r:
                    names = [m["name"] for m in json.loads(r.read().decode()).get("models", [])]
                self._send(200, {"ok": True, "relay": VERSION, "models": names, "team_bots": team_bots(),
                                 "addresses": ["http://%s:%d" % (a, PORT) for a in BOUND if not a.startswith("127.")],
                                 "stt": stt_status()})
            except Exception as e:
                self._send(503, {"ok": False, "error": "local model not reachable: %s" % e, "relay": VERSION, "stt": stt_status()})
        elif self.path == "/v1/bots":
            self._send(200, {"bots": [{"slug": s, "name": j.get("name"), "provisional": (j.get("art") or {}).get("provisional", True)} for s, (j, _) in slots().items()]})
        elif self.path.startswith("/v1/bots/"):
            slug = self.path.rsplit("/", 1)[-1]
            s = slots().get(slug)
            if not s:
                return self._send(404, {"error": "no such bot"})
            j, d = s
            art = j.get("art") or {}
            try:
                av = open(os.path.join(d, art.get("avatar", "avatar.glb")), "rb").read()
                dt = open(os.path.join(d, art.get("dot", "dot.glb")), "rb").read()
            except Exception:
                return self._send(404, {"error": "slot files missing"})
            self._send(200, {"bot": j, "avatar_b64": base64.b64encode(av).decode(), "dot_b64": base64.b64encode(dt).decode()})
        elif self.path.split("?")[0] == "/v1/late":
            # late team answers; the phone passes ?ack=<ids> for the ones it already showed, so nothing is lost in transit
            q = self.path.partition("?")[2]
            ack = set(x for x in (q[4:] if q.startswith("ack=") else "").split(",") if x)
            with LATE_LOCK:
                if ack:
                    READY[:] = [x for x in READY if x.get("request_id") not in ack]
                    _save_late()
                items = list(READY)
                pending = sum(len(v) for v in LATE.values())
            _, fl = do_floor_get()
            self._send(200, {"late": items, "pending": pending, "floor": fl})
        elif self.path == "/v1/floor":
            code, obj = do_floor_get()
            self._send(code, obj)
        elif self.path == "/v1/moods":
            self._send(200, do_moods())
        elif self.path == "/v1/backup-status":
            self._send(200, do_backup_status())
        else:
            self._send(404, {"error": "not found"})

    def _stt_post(self):
        # vc12: raw audio/wav body (fastest) or JSON {"wav_b64": "..."}; capped before anything is read.
        try:
            n = int(self.headers.get("Content-Length") or 0)
            ctype = (self.headers.get("Content-Type") or "").lower()
            limit = STT_MAX_WAV * 4 // 3 + 4096 if "json" in ctype else STT_MAX_WAV
            if n <= 44 or n > limit:
                return self._send(413, {"ok": False, "error": "wav must be 45 bytes .. 2 MB"})
            data = self.rfile.read(n)
            if "json" in ctype:
                try:
                    data = base64.b64decode(json.loads(data.decode()).get("wav_b64") or "")
                except Exception:
                    return self._send(400, {"ok": False, "error": "bad json / wav_b64"})
            code, obj = do_stt(data)
            return self._send(code, obj)
        except Exception as e:
            try:
                return self._send(500, {"ok": False, "error": "stt failed: %s" % str(e)[:160]})
            except Exception:
                return None

    def do_POST(self):
        ok, loop = self._client_ok()
        if not ok:
            return self._send(401, {"error": "pair this device over USB first"})
        if self.path == "/v1/stt":
            return self._stt_post()
        p = self._body()
        if p is None:
            return self._send(400, {"error": "bad json or size"})
        if self.path == "/v1/pair":
            if not loop:
                return self._send(403, {"error": "pairing works only over the USB cable"})
            log({"paired": str(p.get("device", ""))[:60]})
            return self._send(200, {"token": pair_token(), "endpoints": ["http://%s:%d" % (a, PORT) for a in local_addresses()]})
        if self.path == "/v1/ask":
            code, obj = do_ask(p)
        elif self.path == "/v1/react":
            # vc10: emoji tapbacks carry "emoji"; body reactions (motion, power, light, touch) keep the old path.
            code, obj = do_tapback(p) if p.get("emoji") else do_react(p)
        elif self.path == "/v1/remember":
            code, obj = do_remember(p)
        elif self.path == "/v1/floor":
            code, obj = do_floor_post(p)
        elif self.path == "/v1/tts":
            code, data = do_tts(p)
            return self._send(code, data, "audio/mpeg") if data else self._send(404, {"error": "no voice"})
        else:
            return self._send(404, {"error": "not found"})
        self._send(code, obj)

    def log_message(self, fmt, *args):
        sys.stderr.write("%s %s %s\n" % (datetime.now().strftime("%H:%M:%S"), self.client_address[0], fmt % args))

BOUND = []

def serve(addr):
    try:
        srv = ThreadingHTTPServer((addr, PORT), H)
    except OSError as e:
        print("cannot bind %s:%d (%s)" % (addr, PORT, e), flush=True)
        return
    BOUND.append(addr)
    print("crew relay on http://%s:%d" % (addr, PORT), flush=True)
    srv.serve_forever()

if __name__ == "__main__":
    os.makedirs(INBOX, exist_ok=True)
    pair_token()
    _load_late()
    threading.Thread(target=late_watch, daemon=True).start()
    if os.environ.get("CREW_STT", "1") != "0":
        threading.Thread(target=stt_load, daemon=True).start()   # vc12: warm Whisper so the first utterance is instant
    threading.Thread(target=serve, args=("127.0.0.1",), daemon=True).start()
    if os.environ.get("CREW_LAN", "1") != "0":
        def watch_addrs():
            while True:
                for a in local_addresses():
                    if a not in BOUND:
                        threading.Thread(target=serve, args=(a,), daemon=True).start()
                time.sleep(60)
        threading.Thread(target=watch_addrs, daemon=True).start()
    try:
        while True:
            time.sleep(3600)
    except KeyboardInterrupt:
        pass
