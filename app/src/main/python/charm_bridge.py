"""Bridge between the Android app (Kotlin) and the Muse gadget SDK's Python core.

The SDK's ``musegadget`` package (from facebookincubator/muse-gadget-sdk,
linux/src, Apache-2.0) does the protocol work: BLE pairing records, device
tokens, the Noise-encrypted link to the Muse VM, chat and voice notes. This
module only adapts it to a phone:

* state lives in the app's private files dir (``MUSEGADGET_STATE_DIR``);
* TLS trusts Android's system roots (minus the ones the SDK refuses);
* BLE goes through a Kotlin GATT server (``host.ble_*``);
* Muse gets phone-safe commands only (show text, speak, battery, a face, a timer,
  brightness, quiet), never a shell.

Kotlin calls the module-level functions below. Blocking calls (ask_*) must be
made off the Android main thread.
"""

from __future__ import annotations

import asyncio
import glob
import json
import logging
import os
import socket
import threading
import time

log = logging.getLogger("charm")

MODEL_ID = "flip-cover-charm"
MODEL_NAME = "Galaxy Z Flip5 cover charm"
DISPLAY_NAME = "Flip Charm"
ASK_WAIT_S = 120.0

GUIDE = """# Flip Charm

A Samsung Galaxy Z Flip5 whose cover screen (720x748, rectangular, touch) runs
full time as a Muse gadget, usually standing on a charger.

Controls: the owner holds the big button on the screen to record a voice note,
and releases it to send. Your reply is shown as text on the cover screen and
read aloud by the phone's text-to-speech, so keep replies short and spoken:
one to three plain sentences, no Markdown, no tables, no links.

Commands you can use any time, without being asked first:
- `charm.show` puts a short message (and optional emoji) on the cover screen.
- `charm.say` speaks a short sentence aloud and shows it.
- `charm.battery` reports the phone's battery level and charging state.
- `charm.mood` shows a face for a few seconds: happy, celebrate, love,
  surprised, sad or sleepy. Use it now and then to react (a task done, good
  news), not on every reply.
- `charm.timer` starts a countdown on the screen ("10 minutes for the tea");
  seconds 0 cancels it. It rings and speaks when it ends.
- `charm.brightness` sets the screen brightness (percent, -1 = the phone's own).
- `charm.dnd` keeps the phone silent (text only) for some minutes.

At night (quiet hours, by default 23:00-07:00) nothing is spoken aloud; the
text still shows on the screen.

The phone's main (inner) display is broken; do not suggest unfolding it.
"""

_host = None                 # Kotlin CharmHost
_loop: asyncio.AbstractEventLoop | None = None
_service = None
_thread: threading.Thread | None = None
_setup = None                # ble_setup.SetupController while pairing is open
_pair_done = threading.Event()
_started = threading.Event()


# -- Startup -----------------------------------------------------------------

def _trust_android_roots(files_dir: str) -> None:
    """Point OpenSSL at Android's system roots, minus the roots the SDK refuses."""
    from musegadget import tls

    bundle = os.path.join(files_dir, "ca-bundle.pem")
    empty_dir = os.path.join(files_dir, "ca-empty")
    os.makedirs(empty_dir, exist_ok=True)
    pems = []
    import ssl
    for path in sorted(glob.glob("/system/etc/security/cacerts/*")
                       + glob.glob("/apex/com.android.conscrypt/cacerts/*")):
        try:
            with open(path, encoding="ascii", errors="ignore") as f:
                text = f.read()
        except OSError:
            continue
        start = text.find("-----BEGIN CERTIFICATE-----")
        end = text.find("-----END CERTIFICATE-----")
        if start < 0 or end < 0:
            continue
        pem = text[start:end + len("-----END CERTIFICATE-----")] + "\n"
        try:
            der = ssl.PEM_cert_to_DER_cert(pem)
        except ValueError:
            continue
        if tls.distrusted_name(der):
            continue
        pems.append(pem)
    if not pems:
        import certifi  # fallback bundle shipped with the app
        pems.append(open(certifi.where(), encoding="ascii").read())
    with open(bundle, "w", encoding="ascii") as f:
        f.writelines(dict.fromkeys(pems))
    os.environ["SSL_CERT_FILE"] = bundle
    os.environ["SSL_CERT_DIR"] = empty_dir


def start(files_dir: str, host) -> None:
    """Start the gadget loop once per process. ``host`` is the Kotlin CharmHost."""
    global _host, _thread
    _host = host
    if _thread is not None:
        return
    logging.basicConfig(level=logging.INFO, format="%(name)s: %(message)s")
    state = os.path.join(files_dir, "musegadget")
    os.makedirs(state, mode=0o700, exist_ok=True)
    os.environ["MUSEGADGET_STATE_DIR"] = state
    os.environ.setdefault("HOME", files_dir)
    _trust_android_roots(files_dir)
    _thread = threading.Thread(target=_run, name="muse-gadget", daemon=True)
    _thread.start()
    _started.wait(10)


def _run() -> None:
    global _loop, _service
    from musegadget import config, identity

    _loop = asyncio.new_event_loop()
    asyncio.set_event_loop(_loop)
    try:
        token = config.sdk_token()
    except ValueError:
        token = None
    _service = _make_service(identity.load_or_create(), token)
    _started.set()
    while True:
        try:
            _loop.run_until_complete(_service.run())
        except Exception:
            log.exception("gadget loop failed; restarting in 10 s")
        time.sleep(10)
        _service = _make_service(identity.load_or_create(), _current_token())


def _current_token():
    from musegadget import config
    try:
        return config.sdk_token()
    except ValueError:
        return None


# -- The gadget ----------------------------------------------------------------

MOODS = ("happy", "celebrate", "love", "surprised", "sad", "sleepy")


def _int(value, default: int) -> int:
    if isinstance(value, bool):
        return default
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


class PhoneExecutor:
    """Commands Muse may run on the phone. Deliberately no shell and no files."""

    SPECS = {
        "charm.show": {
            "description": "Show a short message on the Flip's cover screen until the next reply.",
            "required": {"text": {"type": "string", "description": "At most 280 characters, plain text."}},
            "optional": {"emoji": {"type": "string", "description": "One emoji shown above the text."}},
            "timeout_ms": 5000,
        },
        "charm.say": {
            "description": "Speak a short sentence aloud on the phone (text-to-speech) and show it.",
            "required": {"text": {"type": "string", "description": "At most 280 characters, plain text."}},
            "optional": {},
            "timeout_ms": 5000,
        },
        "charm.battery": {
            "description": "The phone's battery level in percent and whether it is charging.",
            "required": {},
            "optional": {},
            "timeout_ms": 5000,
        },
        "charm.mood": {
            "description": "Show a face on the cover screen for a few seconds.",
            "required": {"mood": {"type": "string", "enum": list(MOODS),
                                  "description": "The face to show."}},
            "optional": {"seconds": {"type": "integer", "description": "1 to 60, default 6."}},
            "timeout_ms": 5000,
        },
        "charm.timer": {
            "description": "Start a visible countdown on the cover screen that rings and speaks when it ends. "
                           "A new timer replaces the running one; seconds 0 cancels it.",
            "required": {"seconds": {"type": "integer", "description": "0 to 21600."}},
            "optional": {"label": {"type": "string", "description": "What it is for, at most 40 characters (\"tea\")."}},
            "timeout_ms": 5000,
        },
        "charm.brightness": {
            "description": "Set the cover screen's brightness.",
            "required": {"percent": {"type": "integer", "description": "1 to 100, or -1 for the phone's own brightness."}},
            "optional": {},
            "timeout_ms": 5000,
        },
        "charm.dnd": {
            "description": "Do not disturb: speak nothing aloud for a while (text still shows). 0 ends it.",
            "required": {"minutes": {"type": "integer", "description": "0 to 720."}},
            "optional": {},
            "timeout_ms": 5000,
        },
    }

    def specs(self, **_kw) -> dict:
        return dict(self.SPECS)

    def run(self, command: str, params: dict, timeout_ms=None) -> dict:
        try:
            if command in ("charm.show", "charm.say"):
                text = str(params.get("text", ""))[:280]
                if not text.strip():
                    return {"ok": False, "error": "text is empty"}
                if command == "charm.show":
                    _host.show(text, str(params.get("emoji", ""))[:16])
                else:
                    _host.say(text)
                return {"ok": True, "payload": {"shown": True}}
            if command == "charm.battery":
                return {"ok": True, "payload": json.loads(_host.battery())}
            if command == "charm.mood":
                mood = str(params.get("mood", "")).strip().lower()
                if mood not in MOODS:
                    return {"ok": False, "error": f"mood must be one of {', '.join(MOODS)}"}
                why = str(_host.mood(mood, _int(params.get("seconds"), 6)))
                return {"ok": not why, "error": why} if why else {"ok": True, "payload": {"mood": mood}}
            if command == "charm.timer":
                seconds = _int(params.get("seconds"), -1)
                if not 0 <= seconds <= 21600:
                    return {"ok": False, "error": "seconds must be 0 to 21600"}
                ends = int(_host.timer(seconds, str(params.get("label", ""))[:40]))
                return {"ok": True, "payload": {"running": ends > 0, "ends_at_ms": ends}}
            if command == "charm.brightness":
                percent = _int(params.get("percent"), 0)
                if percent == 0 or percent > 100:
                    return {"ok": False, "error": "percent must be 1 to 100, or -1"}
                _host.brightness(percent)
                return {"ok": True, "payload": {"percent": percent}}
            if command == "charm.dnd":
                minutes = _int(params.get("minutes"), -1)
                if not 0 <= minutes <= 720:
                    return {"ok": False, "error": "minutes must be 0 to 720"}
                until = int(_host.dnd(minutes))
                return {"ok": True, "payload": {"quiet_until_ms": until}}
        except Exception as exc:  # report, never crash the session
            log.exception("%s failed", command)
            return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}
        return {"ok": False, "error": f"unsupported command: {command}"}


def _make_service(ident, token):
    from musegadget.service import Service

    class CharmService(Service):
        async def serve(self, session, vm, stop):
            _status("connecting", vm.get("vm_name") or "")
            watcher = asyncio.ensure_future(_report_registered(session))
            avatar = asyncio.ensure_future(_avatar_loop(session))
            try:
                return await session.run(stop)
            finally:
                watcher.cancel()
                avatar.cancel()
                _status("offline", "")

    return CharmService(
        identity=ident, executor=PhoneExecutor(), sdk_token=token,
        display_name=DISPLAY_NAME, model_id=MODEL_ID, model_name=MODEL_NAME, guide=GUIDE,
    )


async def _report_registered(session) -> None:
    await session.registered.wait()
    for _ in range(20):           # the Muse's name arrives just after registering
        if session.muse_name:
            break
        await asyncio.sleep(0.25)
    _status("online", session.muse_name or "Muse")


# -- My Muse avatar (as the ESP32 SDK's CONFIG_MUSE_AVATAR_SYNC, esp32/docs/avatar-sources.md) --

IDENTITY_PATH = "/api/gadget/identity"
AVATAR_PREFIX = "/api/gadget/identity/avatar?"
AVATAR_TARGET_PX = 466          # the cover-screen charm is ~470 px across
AVATAR_MAX_BYTES = 512 * 1024
AVATAR_PIECE = 64 * 1024
AVATAR_REFRESH_S = 15 * 60


def _files_dir() -> str:
    return os.path.dirname(os.environ["MUSEGADGET_STATE_DIR"])


def avatar_url(identity: dict) -> tuple[str, str] | None:
    """(path, revision) of the Muse's still from a /api/gadget/identity reply's ``result``, or None."""
    if not isinstance(identity, dict):
        return None
    avatar = identity.get("avatar")
    image = avatar.get("image") if isinstance(avatar, dict) else None
    if isinstance(image, dict):
        url = image.get("dark") or image.get("light")    # dark: drawn on black, like the cover screen
    else:
        url = image
    if not isinstance(url, str) or len(url) > 511:
        return None
    if url.startswith("https://"):                        # take the path of a full URL
        slash = url.find("/", len("https://"))
        url = url[slash:] if slash > 0 else ""
    if not url.startswith(AVATAR_PREFIX):
        return None
    sizes = avatar.get("still_renditions") if isinstance(avatar, dict) else None
    if isinstance(sizes, list):
        sizes = sorted(s for s in sizes if isinstance(s, int) and not isinstance(s, bool) and s > 0)
        if sizes:
            size = next((s for s in sizes if s >= AVATAR_TARGET_PX), sizes[-1])
            longer = f"{url}&size={size}&format=webp"
            if len(longer) <= 511:
                url = longer
    revision = identity.get("updated_ms")
    return url, str(revision) if revision is not None else ""


async def _raw_get(session, path: str, headers=()) -> tuple[int, bytes]:
    """GET on the Gadget API, returning the body's bytes (LinkSession.request decodes JSON)."""
    from musegadget.link_client import _Request
    from musegadget.noise import Header
    request = _Request(asyncio.get_running_loop().create_future())
    stream_id = None

    def encrypt():
        nonlocal stream_id
        encrypted = session._transport.encrypt_http_request(
            "GET", path, b"", service="gadget",
            headers=session._http_headers([Header(k, v) for k, v in headers]))
        stream_id = encrypted.stream_id
        session._requests[stream_id] = request
        return encrypted

    try:
        await session._send_encrypted(encrypt)
        return await asyncio.wait_for(request.done, 30)
    finally:
        if stream_id is not None:
            session._requests.pop(stream_id, None)


async def _download(session, path: str) -> bytes | None:
    data = bytearray()
    tries = 0
    while len(data) < AVATAR_MAX_BYTES:
        end = len(data) + AVATAR_PIECE - 1
        status, body = await _raw_get(session, path, [("Range", f"bytes={len(data)}-{end}")])
        if status == 202 and not data and tries < 3:       # the VM is still making the copy
            tries += 1
            await asyncio.sleep(5)
            continue
        if status == 200:                                  # Range ignored: the whole file
            return body if len(body) <= AVATAR_MAX_BYTES else None
        if status == 416 and data:
            break
        if status != 206:
            log.warning("avatar download: HTTP %d", status)
            return None
        data += body
        if len(body) < AVATAR_PIECE:
            break
    return bytes(data) if 0 < len(data) <= AVATAR_MAX_BYTES else None


async def sync_avatar(session) -> str:
    """Fetch the Muse's current still if it changed; returns what happened (for logs and tests)."""
    reply = await session.request("GET", IDENTITY_PATH, headers=session._http_headers(), service="gadget")
    if not reply["ok"]:
        return f"identity HTTP {reply['status']}"
    response = reply["response"]
    found = avatar_url(response.get("result") if isinstance(response, dict) else None)
    if found is None:
        return "no avatar"
    path, revision = found
    try:
        log.info("avatar clips: %s", await sync_clips(session, response.get("result")))
    except Exception as exc:
        log.warning("avatar clips failed: %s: %s", type(exc).__name__, exc)
    files = _files_dir()
    image_file = os.path.join(files, "avatar.img")
    meta_file = os.path.join(files, "avatar.json")
    try:
        with open(meta_file, encoding="utf-8") as f:
            meta = json.load(f)
    except (OSError, ValueError):
        meta = {}
    if (meta.get("path") == path and revision and meta.get("revision") == revision
            and os.path.exists(image_file)):
        _host.onAvatar(image_file)
        return "unchanged"
    data = await _download(session, path)
    if not data:
        return "download failed"
    tmp = image_file + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, image_file)
    with open(meta_file, "w", encoding="utf-8") as f:
        json.dump({"path": path, "revision": revision}, f)
    _host.onAvatar(image_file)
    return f"updated ({len(data)} bytes)"


CLIP_KINDS = ("idle", "connecting", "waking", "working", "making_something",
              "waiting_for_subagents", "milestone_level_up")
CLIP_MAX_BYTES = 8 * 1024 * 1024


def _api_path(url) -> str:
    if not isinstance(url, str) or len(url) > 1023:
        return ""
    if url.startswith("https://"):
        slash = url.find("/", len("https://"))
        url = url[slash:] if slash > 0 else ""
    return url if url.startswith(AVATAR_PREFIX) else ""


def clip_urls(identity: dict) -> dict:
    """{kind: (path, appearance)} of the avatar's MP4 clips (avatar.video_variants), dark first."""
    avatar = identity.get("avatar") if isinstance(identity, dict) else None
    variants = avatar.get("video_variants") if isinstance(avatar, dict) else None
    found = {}
    if not isinstance(variants, dict):
        return found
    for kind in CLIP_KINDS:
        entry = variants.get(kind)
        if not isinstance(entry, dict):
            continue
        for look in ("dark", "light"):
            path = _api_path(entry.get(look))
            if path:
                found[kind] = (path, look)
                break
    return found


async def _download_big(session, path: str, limit: int) -> bytes | None:
    data = bytearray()
    tries = 0
    piece = 256 * 1024
    while len(data) < limit:
        status, body = await _raw_get(session, path, [("Range", f"bytes={len(data)}-{len(data) + piece - 1}")])
        if status == 202 and not data and tries < 6:
            tries += 1
            await asyncio.sleep(5)
            continue
        if status == 200:
            return body if len(body) <= limit else None
        if status == 416 and data:
            break
        if status != 206:
            log.warning("clip download: HTTP %d", status)
            return None
        data += body
        if len(body) < piece:
            break
    return bytes(data) if 0 < len(data) <= limit else None


async def sync_clips(session, identity: dict) -> str:
    """Fetch the avatar's animation clips (MP4) that changed; tells the app which ones it has."""
    urls = clip_urls(identity)
    avatar = identity.get("avatar") if isinstance(identity, dict) else {}
    log.info("avatar clips offered: %s", sorted((avatar or {}).get("video_variants") or {}) if isinstance(avatar, dict) else "-")
    if not urls:
        return "no clips"
    files = _files_dir()
    meta_file = os.path.join(files, "clips.json")
    try:
        with open(meta_file, encoding="utf-8") as f:
            meta = json.load(f)
    except (OSError, ValueError):
        meta = {}
    revision = str(identity.get("updated_ms") or "")
    have, done = {}, []
    for kind, (path, look) in urls.items():
        target = os.path.join(files, f"clip_{kind}.mp4")
        old = meta.get(kind) or {}
        if old.get("path") == path and old.get("revision") == revision and revision and os.path.exists(target):
            have[kind] = {"file": target, "look": look}
            continue
        data = await _download_big(session, path, CLIP_MAX_BYTES)
        if not data:
            done.append(f"{kind}: failed")
            continue
        with open(target + ".tmp", "wb") as f:
            f.write(data)
        os.replace(target + ".tmp", target)
        meta[kind] = {"path": path, "revision": revision}
        have[kind] = {"file": target, "look": look}
        done.append(f"{kind}: {len(data)} B {look}")
    with open(meta_file, "w", encoding="utf-8") as f:
        json.dump(meta, f)
    with open(os.path.join(files, "clips_have.json"), "w", encoding="utf-8") as f:
        json.dump(have, f)
    _host.onClips(json.dumps(have))
    return ", ".join(done) or f"unchanged ({len(have)})"


def cached_clips() -> str:
    try:
        with open(os.path.join(_files_dir(), "clips_have.json"), encoding="utf-8") as f:
            have = json.load(f)
        return json.dumps({k: v for k, v in have.items() if os.path.exists(v.get("file", ""))})
    except (OSError, ValueError):
        return "{}"


async def _avatar_loop(session) -> None:
    await session.registered.wait()
    while True:
        try:
            log.info("avatar sync: %s", await sync_avatar(session))
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.warning("avatar sync failed: %s: %s", type(exc).__name__, exc)
        await asyncio.sleep(AVATAR_REFRESH_S)


def cached_avatar() -> str:
    """Path of the last synced still, or "" (shown offline and right after start)."""
    path = os.path.join(_files_dir(), "avatar.img")
    return path if os.path.exists(path) else ""


def _status(state: str, detail: str) -> None:
    if _host is not None:
        try:
            _host.onStatus(state, detail)
        except Exception:
            log.exception("status callback failed")


# -- Calls from Kotlin ---------------------------------------------------------

def state() -> str:
    """JSON: paired, has_token, node_id, ble_name, connected."""
    from musegadget import config, identity
    pairing = config.load_json(config.PAIRING_FILE)
    ident = identity.load_or_create()
    session = _service._routable() if _service is not None else None
    return json.dumps({
        "paired": bool(pairing) and config.pairing_problem(pairing) is None,
        "has_token": _current_token() is not None,
        "node_id": ident.node_id,
        "ble_name": ident.ble_name,
        "connected": session is not None,
        "muse_name": getattr(session, "muse_name", None) or "",
    })


def set_sdk_token(token: str) -> str:
    """Save the SDK token; returns "" or why it was refused."""
    from musegadget import config
    token = (token or "").strip()
    if not config._SDK_TOKEN.fullmatch(token):
        return "bad_token"
    path = os.path.join(config.state_dir(), config.SDK_TOKEN_FILE)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        f.write(token + "\n")
    if _service is not None:
        _service.sdk_token = token
    return ""


def _call(coro_factory, timeout: float) -> dict:
    if _loop is None:
        return {"ok": False, "error": "not started"}
    future = asyncio.run_coroutine_threadsafe(coro_factory(), _loop)
    try:
        return future.result(timeout + 5)
    except Exception as exc:
        future.cancel()
        return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}


_last_reply_ids: list[str] = []


def _capture_reply_ids() -> None:
    """Let send_and_wait report which assistant messages answered (for Muse's own TTS)."""
    from musegadget import service as svc
    if getattr(svc._reply_text, "_charm", False):
        return
    original = svc._reply_text

    def reply_text(turn):
        _last_reply_ids[:] = [r.message_id for r in turn.replies.values() if r.text.strip()]
        return original(turn)

    reply_text._charm = True
    svc._reply_text = reply_text


async def _muse_speech(session, ids: list[str]) -> str:
    """Fetch Muse's own voice (MP3) for the reply messages; returns the file path or "".

    Right after a reply finishes, the VM can answer 500 while the speech isn't ready yet,
    so each message gets a few tries with a growing pause.
    """
    audio = bytearray()
    for message_id in ids:
        for attempt in range(2):
            part = bytearray()
            try:
                async for chunk in session.stream_tts(message_id):
                    part += chunk
            except Exception as exc:
                log.warning("Muse TTS try %d failed: %s: %s", attempt + 1, type(exc).__name__, exc)
                await asyncio.sleep(0.8 * (attempt + 1))
                continue
            if part:
                audio += part
                break
    if not audio:
        log.warning("Muse TTS: no audio for %d message(s); the phone reads it", len(ids))
        return ""
    path = os.path.join(_files_dir(), "reply.mp3")
    with open(path + ".tmp", "wb") as f:
        f.write(audio)
    os.replace(path + ".tmp", path)
    log.info("Muse TTS: %d bytes for %d message(s)", len(audio), len(ids))
    return path


# -- The Flip's own conversation ----------------------------------------------
#
# A side chat (``session_id``) keeps what is said to the charm apart from the main
# Muse chat. A new id starts one; "own" is on by default and "new_chat" starts afresh.

def _chat_file() -> str:
    return os.path.join(_files_dir(), "side_chat.json")


def _chat_settings() -> dict:
    try:
        with open(_chat_file(), encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            return data
    except (OSError, ValueError):
        pass
    return {}


def _save_chat_settings(data: dict) -> None:
    with open(_chat_file() + ".tmp", "w", encoding="utf-8") as f:
        json.dump(data, f)
    os.replace(_chat_file() + ".tmp", _chat_file())


def chat_session() -> str:
    """The side chat id to send to, or "" for the main chat."""
    data = _chat_settings()
    if data.get("own", True) is False:
        return ""
    sid = data.get("id")
    if not isinstance(sid, str) or not sid:
        import uuid
        sid = str(uuid.uuid4())
        data.update(own=True, id=sid)
        _save_chat_settings(data)
    return sid


def own_chat() -> bool:
    return _chat_settings().get("own", True) is not False


def set_own_chat(on: bool) -> None:
    data = _chat_settings()
    data["own"] = bool(on)
    _save_chat_settings(data)


def new_chat() -> None:
    """Start a fresh side chat on the next message."""
    data = _chat_settings()
    data.pop("id", None)
    data["own"] = True
    _save_chat_settings(data)


def _ask(make_send, muse_voice: bool = False) -> str:
    _capture_reply_ids()
    sid = chat_session() or None

    async def go():
        session = _service._routable() if _service is not None else None
        if session is None:
            return {"ok": False, "error": "offline"}
        _last_reply_ids.clear()
        result = await _service._send_and_wait(session, lambda: make_send(session, sid), sid, ASK_WAIT_S)
        if muse_voice and result.get("ok") and result.get("reply"):
            result["audio"] = await _muse_speech(session, list(_last_reply_ids))
        return result
    return json.dumps(_call(go, ASK_WAIT_S + 60))


def ask_voice(wav: bytes, muse_voice: bool = False) -> str:
    """Send a WAV voice note; JSON with ``reply`` (text), ``audio`` (MP3 path, Muse's voice) or ``error``."""
    data = bytes(wav)
    modality = "voice" if muse_voice else None
    return _ask(lambda s, sid: s.send_voice(data, sid, device="mcu-wearable", output_modality=modality), muse_voice)


def ask_text(text: str, muse_voice: bool = False) -> str:
    modality = "voice" if muse_voice else "text"
    return _ask(lambda s, sid: s.send_chat(text, sid, device="mcu-wearable", output_modality=modality), muse_voice)


PHOTO_PROMPT = {
    "en": "A photo from the camera on the Flip's cover screen. Answer briefly, in spoken style, "
          "in one to three sentences.",
    "cs": "Fotka z kamery na vnějším displeji Flipu. Odpověz krátce a mluveně, "
          "jednou až třemi větami, česky.",
}
DEFAULT_PHOTO_QUESTION = {"en": "What's in the photo?", "cs": "Co je na fotce?"}


def ask_image(jpeg: bytes, wav=None, muse_voice: bool = False, lang: str = "en", question: str = "") -> str:
    """Send a photo, with the question as a voice note (``wav``) or, without one, a default question.

    One chat request with both items, so Muse answers the spoken question about the picture.
    """
    import base64
    from musegadget.link_client import check_image
    picture = bytes(jpeg)
    check_image(picture, "image/jpeg")
    voice = bytes(wav) if wav is not None else b""
    lang = lang if lang in PHOTO_PROMPT else "en"
    prompt = PHOTO_PROMPT[lang]
    if lang == "en":
        prompt += " Reply in the language of the question." if voice else ""
    question = (question or "").strip()[:200] or DEFAULT_PHOTO_QUESTION[lang]
    text = prompt if voice else f"{prompt} {question}"

    def send(session, sid):
        items = [{"type": "text", "text": text},
                 {"type": "image", "mime_type": "image/jpeg", "filename": "flip_cover.jpg",
                  "data_base64": base64.b64encode(picture).decode("ascii")}]
        if voice:
            items.append({"type": "file", "mime_type": "audio/wav", "filename": "question.wav",
                          "data_base64": base64.b64encode(voice).decode("ascii")})
        body = {"message": text, "device_id": session._device.node_id, "items": items,
                "device": "mcu-wearable", "output_modality": "voice" if muse_voice else "text"}
        if sid:
            body["session_id"] = sid
        return session._post_chat(body)

    return _ask(send, muse_voice)


# -- BLE pairing ---------------------------------------------------------------

class _BleTransport:
    def send_packets(self, packets):
        _host.bleSend([bytes(p) for p in packets])

    def mtu(self) -> int:
        return int(_host.bleMtu())

    def disconnect(self, delay: float) -> None:
        _host.bleDisconnect(float(delay))


class _PhoneNetwork:
    def __init__(self):
        # Optimistic until the first probe answers: the Muse app reads this within ~3 s
        # and would otherwise ask for Wi-Fi the phone already has.
        self._online = True

    def is_online(self) -> bool:
        try:
            with socket.create_connection(("api.muse.ai", 443), timeout=5):
                self._online = True
        except OSError:
            self._online = False
        return self._online

    def cached_online(self) -> bool:
        return self._online

    def current_connection_entry(self) -> dict:
        ssid = ""
        try:
            ssid = str(_host.wifiName() or "")
        except Exception:
            pass
        return {"ssid": ssid or "Flip (already online)", "rssi": -40, "secure": False}


def pairing_open() -> str:
    """Prepare a pairing session; returns the BLE name to advertise ("" if no SDK token)."""
    global _setup
    from musegadget import __version__, identity
    from musegadget.ble_setup import SetupController
    from musegadget.pair import _verify_and_save
    from musegadget.pairing import PairingSession

    token = _current_token()
    if token is None:
        return ""
    ident = identity.load_or_create()
    pairing = PairingSession(node_id=ident.setup_node_id, device_id=ident.device_id,
                             mac=ident.mac, firmware_version=__version__, sdk_token=token)
    network = _PhoneNetwork()
    threading.Thread(target=network.is_online, daemon=True).start()
    _pair_done.clear()

    def finished():
        _pair_done.set()
        _host.onPaired()

    _setup = SetupController(
        pairing=pairing, identity=ident, version=__version__,
        transport=_BleTransport(), network=network,
        provision=lambda creds, commit: _verify_and_save(creds, commit, ident.setup_node_id, token),
        on_complete=finished,
    )
    _setup.start()
    return ident.ble_name


def ble_write(packet: bytes) -> None:
    if _setup is not None:
        _setup.on_write(bytes(packet))


def ble_disconnected() -> None:
    if _setup is not None:
        _setup.on_disconnect()


def pairing_close() -> None:
    global _setup
    if _setup is not None:
        _setup.stop()
        _setup = None
