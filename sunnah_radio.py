"""
Sunnah Radio — audio-only player & recorder for the @SaudiSunnahTv YouTube live stream
======================================================================================

How it works
  yt-dlp   finds the current live video and its AUDIO-ONLY stream link (no video is downloaded)
  ffmpeg   pulls that audio stream and decodes it
  this app plays it, watches it, reconnects automatically, and records to Opus

Robustness features
  * Watchdog: if no audio arrives for 15 s, or ffmpeg exits, it reconnects by itself
    (with growing back-off) — no need to press anything.
  * Refreshes the YouTube link before it expires (links last ~6 h).
  * If the channel is not live, it keeps checking every 60 s.
  * Re-opens the sound device if it fails (e.g. headphones unplugged).
  * Keeps Windows awake while streaming/recording (screen may still turn off).
  * yt-dlp auto-updates once a day (YouTube changes often and breaks old versions).
  * All window updates happen on the main thread; background threads talk via a queue.
  * Everything is logged to logs/sunnahradio.log.

Recording
  Opus, mono, 24 kbps (~11 MB per hour), split into one file per hour.
  Works while muted. A crash never damages audio that was already saved.
"""

import collections
import ctypes
import datetime
import json
import logging
import logging.handlers
import math
import os
import queue
import re
import shutil
import subprocess
import sys
import threading
import time
import traceback

APP_NAME = "Sunnah Radio"
VERSION = "2.2.0"
CHANNEL_LIVE = "https://www.youtube.com/@SaudiSunnahTv/live"
X_HANDLE = "sunnatvsa"                                   # https://x.com/sunnatvsa
X_TIMELINE_URL = os.environ.get("SUNNAH_X_TIMELINE_URL") or \
    f"https://syndication.twitter.com/srv/timeline-profile/screen-name/{X_HANDLE}"
X_CHECK_EVERY = 180            # seconds between looks at the X profile (avoid hammering X)
PREFERRED_RECHECK = int(os.environ.get("SUNNAH_PREF_RECHECK", "600"))  # while on the backup platform
PLATFORM_NAMES = {"youtube": "YouTube", "x": "X"}

# ── Audio pipeline constants ────────────────────────────────────────────────
SAMPLE_RATE = 48000
CHANNELS = 2
BYTES_PER_FRAME = 2 * CHANNELS                 # s16le stereo
BYTES_PER_SEC = SAMPLE_RATE * BYTES_PER_FRAME
READ_BYTES = 9600                              # ~50 ms per read
PREBUFFER_SEC = 2.0                            # wait for this much audio before (re)starting output
MAX_BUFFER_SEC = 40.0                          # YouTube sends audio in bursts; keep room for them

STALL_TIMEOUT = 15                             # seconds with no audio → reconnect
FIRST_AUDIO_TIMEOUT = 30                       # allowance for the very first audio after connecting
LINK_REFRESH_MARGIN = 300                      # reconnect this many seconds before the link expires
NOT_LIVE_RETRY = 60

REC_BITRATE = "24k"
REC_SPLIT_SECONDS = 3600
YTDLP_UPDATE_EVERY = 24 * 3600

IS_WINDOWS = os.name == "nt"
CREATE_NO_WINDOW = 0x08000000 if IS_WINDOWS else 0


# ── Paths ────────────────────────────────────────────────────────────────────
def _app_dir():
    if getattr(sys, "frozen", False):
        return os.path.dirname(os.path.abspath(sys.executable))
    return os.path.dirname(os.path.abspath(__file__))


APP_DIR = _app_dir()
BIN_DIR = os.environ.get("SUNNAH_BIN") or os.path.join(APP_DIR, "bin")


def _writable(preferred, sub):
    """Return `preferred` if we can write there, else a folder under %LOCALAPPDATA%."""
    try:
        os.makedirs(preferred, exist_ok=True)
        probe = os.path.join(preferred, ".write_test")
        with open(probe, "w") as f:
            f.write("x")
        os.remove(probe)
        return preferred
    except OSError:
        base = os.environ.get("LOCALAPPDATA") or os.path.expanduser("~")
        path = os.path.join(base, "SunnahRadio", sub)
        os.makedirs(path, exist_ok=True)
        return path


DATA_DIR = _writable(os.path.join(APP_DIR, "data"), "data")
LOG_DIR = _writable(os.path.join(APP_DIR, "logs"), "logs")
DEFAULT_REC_DIR = os.path.join(APP_DIR, "Recordings")
SETTINGS_PATH = os.path.join(DATA_DIR, "settings.json")

# ── Logging ──────────────────────────────────────────────────────────────────
log = logging.getLogger("sunnah")


def setup_logging():
    log.setLevel(logging.INFO)
    fh = logging.handlers.RotatingFileHandler(
        os.path.join(LOG_DIR, "sunnahradio.log"), maxBytes=1_000_000, backupCount=3, encoding="utf-8")
    fh.setFormatter(logging.Formatter("%(asctime)s %(levelname)-7s [%(threadName)s] %(message)s"))
    log.addHandler(fh)
    # A windowed .exe has no console: sys.stdout/stderr are None. Never print in that case.
    if sys.stderr is not None and not getattr(sys, "frozen", False):
        sh = logging.StreamHandler(sys.stderr)
        sh.setFormatter(logging.Formatter("%(asctime)s %(levelname)-7s %(message)s"))
        log.addHandler(sh)

    def excepthook(t, v, tb):
        log.critical("Unhandled exception:\n%s", "".join(traceback.format_exception(t, v, tb)))

    def thread_hook(args):
        log.critical("Unhandled exception in thread %s:\n%s", args.thread.name if args.thread else "?",
                     "".join(traceback.format_exception(args.exc_type, args.exc_value, args.exc_traceback)))

    sys.excepthook = excepthook
    threading.excepthook = thread_hook


# ── Settings ─────────────────────────────────────────────────────────────────
DEFAULT_SETTINGS = {
    "volume": 80,
    "data_saver": True,          # pick the lowest-bitrate audio-only stream (speech sounds fine)
    "rec_dir": DEFAULT_REC_DIR,
    "source_url": "",            # optional: a specific YouTube or X link to try first
    "platform": "youtube",       # preferred platform: "youtube" or "x"
    "auto_fallback": True,       # if the preferred platform isn't live, use the other one
    "last_x_url": "",            # remembered automatically: the last X broadcast that worked
    "last_video_url": "",        # remembered automatically: the last live video that worked
    "last_ytdlp_update": 0,
}


class Settings(dict):
    def __init__(self):
        super().__init__(DEFAULT_SETTINGS)
        try:
            with open(SETTINGS_PATH, encoding="utf-8") as f:
                self.update(json.load(f))
        except FileNotFoundError:
            pass
        except Exception as e:
            log.warning("Could not read settings: %s", e)

    def save(self):
        try:
            tmp = SETTINGS_PATH + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self, f, indent=2, ensure_ascii=False)
            os.replace(tmp, SETTINGS_PATH)
        except Exception as e:
            log.warning("Could not save settings: %s", e)


# ── External tools ───────────────────────────────────────────────────────────
def find_tool(name):
    exe = name + (".exe" if IS_WINDOWS else "")
    for d in (BIN_DIR, APP_DIR):
        p = os.path.join(d, exe)
        if os.path.isfile(p):
            return p
    return shutil.which(name)


def ytdlp_cmd():
    """Command prefix for yt-dlp: bundled standalone exe preferred, else the pip module."""
    p = find_tool("yt-dlp")
    if p:
        return [p]
    if not getattr(sys, "frozen", False):
        try:
            import yt_dlp  # noqa: F401
            return [sys.executable, "-m", "yt_dlp"]
        except ImportError:
            pass
    return None


def tool_env():
    env = os.environ.copy()
    # Lets yt-dlp find the bundled deno.exe (needed for YouTube's JavaScript challenges).
    env["PATH"] = os.pathsep.join([BIN_DIR, APP_DIR, env.get("PATH", "")])
    env.setdefault("PYTHONIOENCODING", "utf-8")
    return env


def popen(args, **kw):
    kw.setdefault("stdin", subprocess.DEVNULL)
    return subprocess.Popen(args, creationflags=CREATE_NO_WINDOW, env=tool_env(), **kw)


def run(args, timeout):
    p = popen(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        out, err = p.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        p.kill()
        p.communicate()
        raise
    return p.returncode, out.decode("utf-8", "replace"), err.decode("utf-8", "replace")


# ── Stream discovery (yt-dlp) ────────────────────────────────────────────────
class NotLive(Exception):
    pass


class ResolveError(Exception):
    pass


class StreamInfo:
    def __init__(self, url, title, headers=None, expires=None, kbps=None, fmt="?"):
        self.url, self.title, self.headers = url, title, headers or {}
        self.expires, self.kbps, self.fmt = expires, kbps, fmt
        self.mode = "audio-only"
        self.page_url = None
        self.candidates = [self]
        self.platform = "youtube"


_NOT_LIVE_HINTS = ("not currently live", "is not live", "will begin", "premieres in",
                   "this live event will", "live event has ended", "no live")


COOKIES_PATH = os.path.join(DATA_DIR, "cookies.txt")


def _is_bot_check(err):
    low = err.lower()
    return "not a bot" in low or "sign in to confirm" in low


def _cookie_options():
    """Ways to prove to YouTube we're a normal viewer, best first."""
    opts = []
    for p in (COOKIES_PATH, os.path.join(APP_DIR, "cookies.txt")):
        if os.path.isfile(p):
            opts.append(["--cookies", p])
            break
    # Firefox cookies can be read directly (Chrome/Edge encrypt theirs on Windows).
    appdata = os.environ.get("APPDATA", "")
    if appdata and os.path.isdir(os.path.join(appdata, "Mozilla", "Firefox", "Profiles")):
        opts.append(["--cookies-from-browser", "firefox"])
    return opts


def platform_of(url):
    u = (url or "").lower()
    if "x.com/" in u or "twitter.com/" in u or "pscp.tv/" in u or "periscope.tv/" in u:
        return "x"
    return "youtube"


def _video_url(info):
    if info.get("extractor_key", "").lower().startswith("youtube") and info.get("id"):
        return f"https://www.youtube.com/watch?v={info['id']}"
    return info.get("webpage_url") or info.get("original_url")


class _XCache:
    at = 0.0
    ids = []
    note = ""


_BCAST_RE = re.compile(r"(?:x|twitter)\.com\\?/i\\?/broadcasts\\?/([A-Za-z0-9]{8,20})")
_PSCP_RE = re.compile(r"(?:pscp|periscope)\.tv\\?/w\\?/([A-Za-z0-9]{8,20})")


def find_x_broadcasts(force=False):
    """Look at @sunnatvsa's recent posts (public, no login) and return broadcast IDs, newest first."""
    if not force and time.time() - _XCache.at < X_CHECK_EVERY:
        return list(_XCache.ids)
    import urllib.request
    ids, note = [], ""
    try:
        req = urllib.request.Request(X_TIMELINE_URL, headers={
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                          "(KHTML, like Gecko) Chrome/131.0 Safari/537.36",
            "Accept-Language": "en,ar;q=0.8"})
        with urllib.request.urlopen(req, timeout=20) as r:
            body = r.read().decode("utf-8", "replace")
            status = r.status
        for m in list(_BCAST_RE.finditer(body)) + list(_PSCP_RE.finditer(body)):
            if m.group(1) not in ids:
                ids.append(m.group(1))
        note = f"HTTP {status}, {len(body)} bytes, {len(ids)} broadcast link(s)"
        if "__NEXT_DATA__" not in body:
            note += ", unexpected page format"
    except Exception as e:
        note = f"could not read X profile: {e}"
    log.info("X @%s: %s %s", X_HANDLE, note, ids[:5])
    _XCache.at, _XCache.ids, _XCache.note = time.time(), ids, note
    return ids


def _resolve_youtube(settings):
    sources = []
    custom = settings.get("source_url", "").strip()
    for s in (custom if platform_of(custom) == "youtube" else "", settings.get("last_video_url", ""), CHANNEL_LIVE):
        if s and s not in sources:
            sources.append(s)
    return _try_sources(settings, sources, "last_video_url")


def _resolve_x(settings):
    sources = []
    custom = settings.get("source_url", "").strip()
    if custom and platform_of(custom) == "x" and "/broadcasts/" in custom:
        sources.append(custom)
    if settings.get("last_x_url"):
        sources.append(settings["last_x_url"])
    for bid in find_x_broadcasts()[:3]:
        u = f"https://x.com/i/broadcasts/{bid}"
        if u not in sources:
            sources.append(u)
    if not sources:
        raise NotLive("couldn't check (see log)" if "could not" in _XCache.note else "")
    return _try_sources(settings, sources, "last_x_url")


def _try_sources(settings, sources, remember_key):
    last_exc = None
    for src in sources:
        try:
            info = _resolve_one(src, settings.get("data_saver", True))
            info.platform = platform_of(src)
            if info.page_url and info.page_url != settings.get(remember_key):
                settings[remember_key] = info.page_url
                settings.save()
            return info
        except (NotLive, ResolveError) as e:
            log.info("Source %s: %s", src, type(e).__name__ + (f" {e}" if str(e) else ""))
            last_exc = e
            if src == settings.get(remember_key):
                settings[remember_key] = ""          # that stream ended — stop trying it first
                settings.save()
    raise last_exc or NotLive()


_RESOLVERS = {"youtube": _resolve_youtube, "x": _resolve_x}


def platform_order(settings):
    pref = settings.get("platform", "youtube")
    other = "x" if pref == "youtube" else "youtube"
    order = [pref] + ([other] if settings.get("auto_fallback", True) else [])
    custom = settings.get("source_url", "").strip()
    if custom and platform_of(custom) in order:         # a pasted link's platform goes first
        order.remove(platform_of(custom))
        order.insert(0, platform_of(custom))
    return order


def resolve_stream(settings, only=None):
    """Find a live stream: preferred platform first, then (if enabled) the other one."""
    test_url = os.environ.get("SUNNAH_TEST_URL")
    if test_url:
        return StreamInfo(test_url, "Test stream", kbps=None, fmt="test")
    results, errors = [], []
    for plat in ([only] if only else platform_order(settings)):
        try:
            return _RESOLVERS[plat](settings)
        except NotLive as e:
            results.append(f"{PLATFORM_NAMES[plat]}: {str(e) or 'not live'}")
        except ResolveError as e:
            errors.append(e)
            results.append(f"{PLATFORM_NAMES[plat]}: {e}")
    summary = " · ".join(results)
    if errors and len(errors) == len(results):
        raise ResolveError(summary)
    raise NotLive(summary)


def _resolve_one(source, data_saver):
    cmd = ytdlp_cmd()
    if not cmd:
        raise ResolveError("yt-dlp not found")
    base = cmd + ["-J", "--no-playlist", "--no-warnings", "--socket-timeout", "20"]

    def attempt(extra):
        try:
            return run(base + extra + [source], timeout=120)
        except subprocess.TimeoutExpired:
            raise ResolveError("yt-dlp timed out")

    code, out, err = attempt([])
    needs_login = platform_of(source) == "x" and any(
        w in err.lower() for w in ("login", "log in", "authenticat", "guest token", "401", "403"))
    if code != 0 and (_is_bot_check(err) or needs_login):
        # YouTube's "confirm you're not a bot" check: retry with the user's cookies if provided.
        for extra in _cookie_options():
            log.info("Bot check — retrying yt-dlp with %s", extra[:2])
            code, out, err = attempt(extra)
            if code == 0 or not _is_bot_check(err):
                break
    if code != 0:
        low = err.lower()
        if any(h in low for h in _NOT_LIVE_HINTS):
            raise NotLive()
        log.warning("yt-dlp failed: %s", err.strip()[-2000:])
        if _is_bot_check(err):
            raise ResolveError("YouTube bot check (see README: cookies.txt)")
        lines = [l for l in err.strip().splitlines() if l.strip()]
        msg = lines[-1] if lines else f"yt-dlp exit code {code}"
        msg = re.sub(r"^ERROR:\s*(\[\w+\]\s*)?(\S+:\s*)?", "", msg)
        raise ResolveError(msg[:80])

    info = json.loads(out)
    if info.get("_type") == "playlist":
        entries = [e for e in (info.get("entries") or []) if e]
        info = next((e for e in entries if e.get("is_live")), None)
        if not info:
            raise NotLive()
    if not (info.get("is_live") or info.get("live_status") == "is_live"):
        raise NotLive()

    title = info.get("title") or "Live stream"
    all_fmts = [f for f in (info.get("formats") or []) if f.get("url")]
    log.info("Formats for %s: %s", info.get("id"), "; ".join(
        f"{f.get('format_id')}:{f.get('vcodec')}/{f.get('acodec')}/{f.get('height')}p/{f.get('tbr')}k/{f.get('protocol')}"
        for f in all_fmts)[:3000])

    def rate(f):
        return f.get("abr") or f.get("tbr") or 0

    def fid(f):
        try:
            return int(re.sub(r"\D", "", str(f.get("format_id"))) or 0)
        except ValueError:
            return 0

    # Audio-only = no picture. YouTube's live audio streams (itag 233/234) often have an UNKNOWN
    # audio codec in yt-dlp's data (acodec=None), so only an explicit "none" means "no sound".
    audio_only = [f for f in all_fmts
                  if f.get("vcodec") == "none" and f.get("acodec") != "none"
                  or str(f.get("format_id")) in ("233", "234")]
    if data_saver:
        audio_only.sort(key=lambda f: (rate(f) or 1e9, fid(f)))
    else:
        audio_only.sort(key=lambda f: (rate(f), fid(f)), reverse=True)

    # Fallback: streams with sound AND picture (smallest picture first; ffmpeg discards the picture).
    muxed = [f for f in all_fmts if f not in audio_only
             and f.get("vcodec") != "none" and f.get("acodec") != "none"]
    muxed.sort(key=lambda f: (f.get("height") or 9999, f.get("tbr") or 1e9, fid(f)))
    if not data_saver:
        better = [f for f in muxed if (f.get("height") or 0) >= 360]
        muxed = better + [f for f in muxed if f not in better]

    ordered = audio_only + muxed
    if not ordered:
        raise ResolveError("No playable stream offered by YouTube")

    candidates = []
    for f in ordered:
        url = f["url"]
        m = re.search(r"[/?&]expire[/=](\d+)", url)
        c = StreamInfo(url, title, f.get("http_headers") or info.get("http_headers") or {},
                       int(m.group(1)) if m else None, rate(f) or None, str(f.get("format_id")))
        c.mode = "audio-only" if f in audio_only else f"{f.get('height') or '?'}p, picture discarded"
        c.page_url = _video_url(info)
        candidates.append(c)
    si = candidates[0]
    si.candidates = candidates
    log.info("Resolved '%s' — will try formats in order: %s", title,
             ", ".join(f"{c.fmt} ({c.mode})" for c in candidates))
    return si


def update_ytdlp(settings, force=False):
    """Self-update the bundled yt-dlp.exe at most once a day (or when forced after failures)."""
    exe = find_tool("yt-dlp")
    if not exe:
        return None
    if not force and time.time() - float(settings.get("last_ytdlp_update", 0)) < YTDLP_UPDATE_EVERY:
        return None
    try:
        code, out, err = run([exe, "-U"], timeout=180)
        settings["last_ytdlp_update"] = time.time()
        settings.save()
        msg = (out + err).strip().splitlines()
        log.info("yt-dlp -U (code %s): %s", code, " | ".join(msg[-3:]))
        return msg[-1] if msg else ""
    except Exception as e:
        log.warning("yt-dlp update failed: %s", e)
        return None


# ── PCM buffer between ffmpeg and the sound card ─────────────────────────────
class PcmBuffer:
    def __init__(self):
        self.q = collections.deque()
        self.size = 0
        self.primed = False
        self.underruns = 0
        self.lock = threading.Lock()
        self.max_bytes = int(MAX_BUFFER_SEC * BYTES_PER_SEC)
        self.pre_bytes = int(PREBUFFER_SEC * BYTES_PER_SEC)

    def push(self, b):
        with self.lock:
            self.q.append(b)
            self.size += len(b)
            while self.size > self.max_bytes and self.q:
                self.size -= len(self.q.popleft())

    def pull(self, n):
        with self.lock:
            if not self.primed:
                if self.size < self.pre_bytes:
                    return b""
                self.primed = True
            out = bytearray()
            while self.q and len(out) < n:
                x = self.q[0]
                need = n - len(out)
                if len(x) <= need:
                    out += x
                    self.q.popleft()
                    self.size -= len(x)
                else:
                    out += x[:need]
                    self.q[0] = x[need:]
                    self.size -= need
            if len(out) < n:
                self.primed = False          # ran dry → re-buffer before playing again
                self.underruns += 1
            return bytes(out)

    def clear(self):
        with self.lock:
            self.q.clear()
            self.size = 0
            self.primed = False

    def seconds(self):
        return self.size / BYTES_PER_SEC


# ── Sound output ─────────────────────────────────────────────────────────────
class AudioOut:
    def __init__(self, engine):
        self.eng = engine
        self.stream = None
        self.error = None
        self.disabled = False
        self.next_try = 0.0
        self.lock = threading.RLock()
        self._np = None

    def open(self):
        with self.lock:
            if self.disabled or self.stream is not None:
                return
            try:
                import numpy as np
                import sounddevice as sd
                self._np = np
                self.stream = sd.RawOutputStream(
                    samplerate=SAMPLE_RATE, channels=CHANNELS, dtype="int16",
                    blocksize=2048, latency="high", callback=self._cb)
                self.stream.start()
                self.error = None
                log.info("Audio output opened (%s)", sd.query_devices(kind="output").get("name", "?"))
            except Exception as e:
                self.error = str(e)[:120]
                self.stream = None
                log.warning("Audio output unavailable: %s", e)

    def close(self):
        with self.lock:
            s, self.stream = self.stream, None
            if s is not None:
                try:
                    s.stop()
                    s.close()
                except Exception as e:
                    log.debug("audio close: %s", e)

    def ensure(self):
        """Called periodically: re-open the device if it died (unplugged headphones, driver reset…)."""
        if self.disabled:
            return
        with self.lock:
            healthy = self.stream is not None and self.stream.active
        if not healthy and time.monotonic() >= self.next_try:
            self.next_try = time.monotonic() + 5
            if self.stream is not None:
                log.warning("Audio stream stopped — reopening")
            self.close()
            self.open()

    def _cb(self, outdata, frames, time_info, status):
        n = frames * BYTES_PER_FRAME
        try:
            chunk = self.eng.buffer.pull(n)
            if len(chunk) < n:
                chunk += b"\0" * (n - len(chunk))
            vol = 0.0 if self.eng.muted else self.eng.gain
            if vol <= 0.0:
                outdata[:] = b"\0" * n
            elif vol >= 0.999:
                outdata[:] = chunk
            else:
                np = self._np
                a = np.frombuffer(chunk, dtype=np.int16).astype(np.float32) * vol
                outdata[:] = a.astype(np.int16).tobytes()
        except Exception:
            outdata[:] = b"\0" * n


# ── Recorder (Opus mono) ─────────────────────────────────────────────────────
class Recorder:
    def __init__(self, settings, post):
        self.settings = settings
        self.post = post
        self.lock = threading.Lock()
        self.proc = None
        self.active = False
        self.file = None
        self.file_start = 0.0
        self.files = []
        self.audio_bytes = 0          # PCM bytes actually recorded (→ recorded duration)
        self.retry_at = 0.0
        self.err_log = None

    @property
    def folder(self):
        return self.settings.get("rec_dir") or DEFAULT_REC_DIR

    def start(self):
        with self.lock:
            if self.active:
                return
            self.active = True
            self.files = []
            self.audio_bytes = 0
            self.retry_at = 0.0
            # The file is created when the first audio arrives — no empty files if the stream is down.

    def stop(self):
        with self.lock:
            self.active = False
            self._close()

    def recorded_seconds(self):
        return self.audio_bytes / BYTES_PER_SEC

    def total_size(self):
        total = 0
        for f in list(self.files):
            try:
                total += os.path.getsize(f)
            except OSError:
                pass
        return total

    def _open(self):
        ffmpeg = find_tool("ffmpeg")
        if not ffmpeg:
            self.post("error", "ffmpeg not found — cannot record")
            self.active = False
            return
        try:
            os.makedirs(self.folder, exist_ok=True)
            name = datetime.datetime.now().strftime("SunnahRadio_%Y-%m-%d_%H-%M-%S.opus")
            path = os.path.join(self.folder, name)
            args = [ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error",
                    "-f", "s16le", "-ar", str(SAMPLE_RATE), "-ac", str(CHANNELS), "-i", "pipe:0",
                    "-ac", "1", "-c:a", "libopus", "-b:a", REC_BITRATE, "-vbr", "on",
                    "-application", "voip", "-metadata", "title=Sunnah Radio " + name[12:-5],
                    "-y", path]
            self.err_log = open(os.path.join(LOG_DIR, "recorder_ffmpeg.log"), "ab")
            self.proc = popen(args, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=self.err_log)
            self.file = path
            self.file_start = time.time()
            self.files.append(path)
            log.info("Recording → %s", path)
            self.post("rec_file", path)
        except Exception as e:
            log.error("Could not start recorder: %s", e)
            self.proc = None
            self.retry_at = time.monotonic() + 10

    def _close(self):
        p, self.proc = self.proc, None
        if p is not None:
            try:
                p.stdin.close()               # lets ffmpeg finish the file cleanly
                p.wait(timeout=15)
            except Exception:
                try:
                    p.kill()
                except Exception:
                    pass
            log.info("Recording file closed: %s", self.file)
        if self.err_log:
            try:
                self.err_log.close()
            except Exception:
                pass
            self.err_log = None

    def write(self, data):
        if not self.active:
            return
        with self.lock:
            if not self.active:
                return
            if self.proc is not None and time.time() - self.file_start >= REC_SPLIT_SECONDS:
                self._close()
                self._open()
            if self.proc is None:
                if time.monotonic() < self.retry_at:
                    return
                self._open()
                if self.proc is None:
                    return
            try:
                self.proc.stdin.write(data)
                self.audio_bytes += len(data)
            except (OSError, ValueError) as e:
                log.error("Recorder pipe broke (%s) — starting a new file", e)
                self._close()
                self.retry_at = time.monotonic() + 3


# ── Engine: finds, plays, watches and reconnects the stream ──────────────────
class Engine:
    def __init__(self, settings, post, enable_audio=True):
        self.settings = settings
        self.post = post                     # thread-safe: puts a message on the UI queue
        self.buffer = PcmBuffer()
        self.audio = AudioOut(self)
        self.audio.disabled = not enable_audio
        self.recorder = Recorder(settings, post)
        self.muted = False
        self.gain = self._gain(settings.get("volume", 80))
        self.level = 0.0
        self.state = "stopped"               # stopped | connecting | waiting | playing
        self.title = ""
        self.kbps = None
        self.mode = ""
        self.platform = ""
        self.reconnects = 0
        self.bytes_received = 0
        self.last_data = 0.0
        self.want = False
        self._gen = 0
        self._wake = threading.Event()
        self._restart = threading.Event()
        self._proc = None
        self._proc_lock = threading.Lock()
        self._thread = None
        self._pref_back = threading.Event()

    @staticmethod
    def _gain(v):
        return (max(0, min(100, int(v))) / 100.0) ** 2   # perceptual curve

    def set_volume(self, v):
        self.gain = self._gain(v)

    # public controls (called from the UI thread)
    def start(self):
        if self.want:
            return
        self.want = True
        self._gen += 1
        self._wake.clear()
        self._restart.clear()
        self.buffer.clear()
        self.audio.open()
        self._thread = threading.Thread(target=self._supervise, args=(self._gen,),
                                        name="supervisor", daemon=True)
        self._thread.start()
        log.info("Engine started")

    def stop(self):
        self.want = False
        self._gen += 1
        self._wake.set()
        self._kill_proc()
        self.recorder.stop()
        self.audio.close()
        self.buffer.clear()
        self.level = 0.0
        self._set_state("stopped", "■ Stopped")
        log.info("Engine stopped")

    def reconnect(self):
        if self.want:
            self._restart.set()
            self._wake.set()

    def start_recording(self):
        if not self.want:
            self.start()
        self.recorder.start()

    def stop_recording(self):
        self.recorder.stop()

    # internals
    def _alive(self, gen):
        return self.want and gen == self._gen

    def _wait(self, seconds, gen):
        end = time.monotonic() + seconds
        while self._alive(gen) and not self._restart.is_set():
            left = end - time.monotonic()
            if left <= 0:
                return
            self._wake.wait(min(left, 1.0))
            self._wake.clear()

    def _set_state(self, state, text):
        self.state = state
        self.post("status", text)

    def _kill_proc(self):
        with self._proc_lock:
            p, self._proc = self._proc, None
        if p is not None and p.poll() is None:
            try:
                p.terminate()
                p.wait(timeout=3)
            except Exception:
                try:
                    p.kill()
                except Exception:
                    pass

    def _supervise(self, gen):
        fails = 0
        updated_after_fail = False
        while self._alive(gen):
            self._restart.clear()
            self._set_state("connecting", "⟳ Finding the live stream…")
            try:
                info = resolve_stream(self.settings)
            except NotLive as e:
                log.info("Not live: %s", e)
                where = str(e) or "Channel is not live"
                self._set_state("waiting", f"○ {where} — checking again in {NOT_LIVE_RETRY} s")
                self._wait(NOT_LIVE_RETRY, gen)
                continue
            except Exception as e:
                fails += 1
                log.warning("Resolve failed (%d): %s", fails, e)
                if fails >= 2 and not updated_after_fail:
                    updated_after_fail = True
                    self._set_state("connecting", "⟳ Updating yt-dlp (YouTube may have changed)…")
                    update_ytdlp(self.settings, force=True)
                    continue
                delay = min(60, 5 * 2 ** min(fails - 1, 4))
                self._set_state("waiting", f"⚠ {e} — retrying in {delay} s")
                self._wait(delay, gen)
                continue

            self.post("title", info.title)
            started = time.monotonic()
            reason = "no stream"
            for n, cand in enumerate(info.candidates[:4]):
                if not self._alive(gen) or self._restart.is_set():
                    break
                self.title, self.kbps, self.mode = cand.title, cand.kbps, cand.mode
                self.platform = info.platform
                log.info("Playing format %s (%s)", cand.fmt, cand.mode)
                reason = self._play(cand, gen)
                if self.last_data:          # audio flowed from this format → don't try others
                    break
                log.warning("Format %s gave no audio (%s) — trying the next one", cand.fmt, reason)
            healthy = time.monotonic() - started > 60
            if healthy:
                fails = 0
                updated_after_fail = False
            else:
                fails += 1
            if not self._alive(gen):
                break
            self.reconnects += 1
            log.warning("Stream interrupted: %s (reconnect #%d)", reason, self.reconnects)
            delay = 1 if healthy or reason == "manual reconnect" else min(30, 2 * fails)
            self._set_state("connecting", f"⟳ Reconnecting ({reason})…")
            self._wait(delay, gen)

    def _play(self, info, gen):
        ffmpeg = find_tool("ffmpeg")
        if not ffmpeg:
            self.post("error", "ffmpeg not found")
            self._wait(30, gen)
            return "ffmpeg missing"
        args = [ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "warning",
                "-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_on_network_error", "1",
                "-reconnect_delay_max", "10", "-rw_timeout", "15000000"]
        if info.headers:
            args += ["-headers", "".join(f"{k}: {v}\r\n" for k, v in info.headers.items())]
        args += ["-i", info.url, "-vn", "-map", "0:a:0",
                 "-ac", str(CHANNELS), "-ar", str(SAMPLE_RATE), "-f", "s16le", "pipe:1"]
        try:
            p = popen(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
        except Exception as e:
            log.error("Could not start ffmpeg: %s", e)
            return "ffmpeg failed to start"
        with self._proc_lock:
            self._proc = p
        connect_time = time.monotonic()
        self.last_data = 0.0
        threading.Thread(target=self._read_pcm, args=(p,), name="pcm-reader", daemon=True).start()
        threading.Thread(target=self._read_err, args=(p,), name="ffmpeg-log", daemon=True).start()

        reason = "stream ended"
        live_announced = False
        pref = self.settings.get("platform", "youtube")
        on_backup = (getattr(info, "platform", pref) != pref and self.settings.get("auto_fallback", True)
                     and not self.settings.get("source_url", "").strip())
        next_pref_check = time.monotonic() + PREFERRED_RECHECK
        self._pref_back = threading.Event()
        while True:
            if not self._alive(gen):
                reason = "stopped"
                break
            if self._restart.is_set():
                reason = "manual reconnect"
                break
            if p.poll() is not None:
                reason = f"ffmpeg exited, code {p.returncode}"
                break
            now = time.monotonic()
            if self.last_data:
                idle = now - self.last_data
                if idle > STALL_TIMEOUT:
                    reason = f"no audio for {int(idle)} s"
                    break
                if not live_announced:
                    live_announced = True
                    self._set_state("playing", f"● Live on {PLATFORM_NAMES.get(getattr(info, 'platform', ''), 'YouTube')}")
            elif now - connect_time > FIRST_AUDIO_TIMEOUT:
                reason = "no audio after connecting"
                break
            if info.expires and time.time() > info.expires - LINK_REFRESH_MARGIN:
                reason = "refreshing stream link"
                break
            if on_backup and now >= next_pref_check:
                next_pref_check = now + PREFERRED_RECHECK
                threading.Thread(target=self._check_preferred, args=(pref,), name="pref-check",
                                 daemon=True).start()
            if self._pref_back.is_set():
                reason = f"{PLATFORM_NAMES[pref]} is live again — switching back"
                break
            self.audio.ensure()
            self._wake.wait(0.5)
            self._wake.clear()
        with self._proc_lock:
            if self._proc is p:
                self._proc = None
        if p.poll() is None:
            try:
                p.terminate()
                p.wait(timeout=3)
            except Exception:
                p.kill()
        return reason

    def _check_preferred(self, pref):
        try:
            resolve_stream(self.settings, only=pref)
            log.info("Preferred platform %s is live again", pref)
            self._pref_back.set()
            self._wake.set()
        except Exception as e:
            log.info("Preferred platform %s still not available: %s", pref, e)

    def _read_pcm(self, p):
        carry = b""
        np = None
        try:
            import numpy as np  # noqa
        except ImportError:
            pass
        try:
            while True:
                data = p.stdout.read(READ_BYTES)
                if not data:
                    break
                if carry:
                    data = carry + data
                cut = len(data) - (len(data) % BYTES_PER_FRAME)
                data, carry = data[:cut], data[cut:]
                if not data:
                    continue
                self.last_data = time.monotonic()
                self.bytes_received += len(data)
                if np is not None:
                    a = np.frombuffer(data, dtype=np.int16).astype(np.float32)
                    self.level = float(np.sqrt(np.mean(a * a))) / 32768.0
                self.buffer.push(data)
                self.recorder.write(data)
        except Exception as e:
            log.warning("PCM reader stopped: %s", e)

    def _read_err(self, p):
        try:
            for raw in iter(p.stderr.readline, b""):
                line = raw.decode("utf-8", "replace").strip()
                if line:
                    log.info("ffmpeg: %s", line[:300])
        except Exception:
            pass

    def shutdown(self):
        self.stop()


# ── Keep Windows awake while streaming (system sleep kills the connection) ───
def keep_awake(on):
    if not IS_WINDOWS:
        return
    ES_CONTINUOUS, ES_SYSTEM_REQUIRED = 0x80000000, 0x00000001
    try:
        ctypes.windll.kernel32.SetThreadExecutionState(ES_CONTINUOUS | (ES_SYSTEM_REQUIRED if on else 0))
    except Exception as e:
        log.debug("SetThreadExecutionState: %s", e)


def fmt_hms(seconds):
    s = int(seconds)
    return f"{s // 3600:02d}:{(s % 3600) // 60:02d}:{s % 60:02d}"


# ── GUI ──────────────────────────────────────────────────────────────────────
BG, PANEL, GREEN, GOLD, TEXT, MUTED_TXT, DIM, RED = (
    "#0d1117", "#1e2a24", "#1a8a5a", "#c8a84b", "#e8dcc8", "#7a9e8e", "#3a5a4a", "#e0524c")


class App:
    def __init__(self, root, smoke_seconds=None):
        import tkinter as tk
        self.tk = tk
        self.root = root
        self.settings = Settings()
        self.ui_q = queue.Queue()
        self.engine = Engine(self.settings, self._post)
        self.listen_seconds = 0.0
        self._last_tick = time.monotonic()
        self._awake = False
        self._levels = collections.deque([0.0] * 32, maxlen=32)

        root.title(f"{APP_NAME} — @SaudiSunnahTv (audio only)")
        root.configure(bg=BG)
        root.resizable(False, False)
        root.report_callback_exception = self._tk_error
        root.protocol("WM_DELETE_WINDOW", self.on_close)
        self._build()
        self._poll_queue()
        self._tick()
        self._animate()
        root.after(300, self._startup_checks)
        if smoke_seconds:
            root.after(int(smoke_seconds * 1000), self.on_close)

    # thread-safe message passing
    def _post(self, kind, payload=None):
        self.ui_q.put((kind, payload))

    def _tk_error(self, exc, val, tb):
        log.error("UI callback error:\n%s", "".join(traceback.format_exception(exc, val, tb)))

    def _build(self):
        tk, root = self.tk, self.root
        root.geometry("440x730")
        tk.Frame(root, bg=GREEN, height=6).pack(fill="x")

        hdr = tk.Frame(root, bg=BG, pady=12)
        hdr.pack(fill="x")
        tk.Label(hdr, text="☽", font=("Georgia", 26), fg=GOLD, bg=BG).pack()
        tk.Label(hdr, text="SUNNAH RADIO", font=("Georgia", 19, "bold"), fg=TEXT, bg=BG).pack()
        tk.Label(hdr, text="@SaudiSunnahTv  •  YouTube Live  •  Audio Only",
                 font=("Georgia", 9, "italic"), fg=MUTED_TXT, bg=BG).pack()

        self.canvas = tk.Canvas(root, width=376, height=60, bg="#111a14",
                                highlightthickness=1, highlightbackground="#1e3828")
        self.canvas.pack(pady=(6, 0))
        self._bars = [self.canvas.create_rectangle(0, 0, 0, 0, fill="#1e3828", outline="")
                      for _ in range(32)]

        self.status_var = tk.StringVar(value="● Ready — press PLAY")
        tk.Label(root, textvariable=self.status_var, font=("Consolas", 9), fg=MUTED_TXT, bg=BG,
                 wraplength=410).pack(pady=(8, 0))
        self.title_var = tk.StringVar(value="")
        tk.Label(root, textvariable=self.title_var, font=("Segoe UI", 9), fg="#5a7a6a", bg=BG,
                 wraplength=410).pack(pady=(2, 0))

        self.time_var = tk.StringVar(value="00:00:00")
        tk.Label(root, textvariable=self.time_var, font=("Consolas", 26, "bold"), fg=GOLD, bg=BG).pack(pady=(6, 0))
        tk.Label(root, text="LISTENING TIME", font=("Consolas", 8), fg=DIM, bg=BG).pack()

        self.rec_var = tk.StringVar(value="Recording off")
        self.rec_lbl = tk.Label(root, textvariable=self.rec_var, font=("Consolas", 10, "bold"), fg=DIM, bg=BG)
        self.rec_lbl.pack(pady=(6, 4))

        vf = tk.Frame(root, bg=BG)
        vf.pack(pady=(0, 4))
        tk.Label(vf, text="VOL", font=("Consolas", 9), fg="#5a7a6a", bg=BG).pack(side="left", padx=(0, 6))
        self.vol_var = tk.IntVar(value=int(self.settings.get("volume", 80)))
        tk.Scale(vf, from_=0, to=100, orient="horizontal", variable=self.vol_var, command=self._on_volume,
                 bg=BG, fg=MUTED_TXT, troughcolor="#1e3828", activebackground=GREEN, highlightthickness=0,
                 bd=0, sliderrelief="flat", sliderlength=16, length=240, showvalue=False).pack(side="left")
        self.vol_lbl = tk.Label(vf, text=f"{self.vol_var.get()}%", font=("Consolas", 9), fg="#5a7a6a",
                                bg=BG, width=4)
        self.vol_lbl.pack(side="left", padx=(4, 0))

        def btn(parent, text, cmd, bg=PANEL, fg=TEXT, size=12, padx=14):
            return tk.Button(parent, text=text, command=cmd, font=("Consolas", size, "bold"), fg=fg, bg=bg,
                             activeforeground=fg, activebackground="#2a3a34", relief="flat",
                             padx=padx, pady=8, cursor="hand2")

        row1 = tk.Frame(root, bg=BG)
        row1.pack(pady=(8, 4))
        self.play_btn = btn(row1, "▶  PLAY", self.toggle_play, bg=GREEN, fg=BG, size=13, padx=22)
        self.play_btn.pack(side="left", padx=4)
        self.mute_btn = btn(row1, "MUTE", self.toggle_mute)
        self.mute_btn.pack(side="left", padx=4)
        self.rec_btn = btn(row1, "●  REC", self.toggle_rec, fg=RED)
        self.rec_btn.pack(side="left", padx=4)

        row2 = tk.Frame(root, bg=BG)
        row2.pack(pady=(2, 4))
        btn(row2, "⟳ Reconnect", self.engine.reconnect, size=9, padx=10).pack(side="left", padx=4)
        btn(row2, "Recordings folder", self.open_recordings, size=9, padx=10).pack(side="left", padx=4)
        self.saver_var = tk.BooleanVar(value=bool(self.settings.get("data_saver", True)))
        tk.Checkbutton(row2, text="Data saver", variable=self.saver_var, command=self._on_saver,
                       font=("Consolas", 9), fg=MUTED_TXT, bg=BG, selectcolor=PANEL,
                       activebackground=BG, activeforeground=TEXT).pack(side="left", padx=4)

        pf = tk.Frame(root, bg=BG)
        pf.pack(pady=(4, 0))
        tk.Label(pf, text="Source", font=("Consolas", 9), fg="#5a7a6a", bg=BG).pack(side="left", padx=(0, 6))
        self.plat_var = tk.StringVar(value=self.settings.get("platform", "youtube"))
        for val, label in (("youtube", "YouTube"), ("x", "X (@sunnatvsa)")):
            tk.Radiobutton(pf, text=label, value=val, variable=self.plat_var, command=self._on_platform,
                           font=("Consolas", 9), fg=MUTED_TXT, bg=BG, selectcolor=PANEL,
                           activebackground=BG, activeforeground=TEXT).pack(side="left", padx=2)
        self.fallback_var = tk.BooleanVar(value=bool(self.settings.get("auto_fallback", True)))
        tk.Checkbutton(pf, text="Auto-switch", variable=self.fallback_var, command=self._on_platform,
                       font=("Consolas", 9), fg=MUTED_TXT, bg=BG, selectcolor=PANEL,
                       activebackground=BG, activeforeground=TEXT).pack(side="left", padx=(8, 0))

        sf = tk.Frame(root, bg=BG)
        sf.pack(pady=(4, 0))
        tk.Label(sf, text="Link", font=("Consolas", 9), fg="#5a7a6a", bg=BG).pack(side="left", padx=(0, 4))
        self.src_var = tk.StringVar(value=self.settings.get("source_url", ""))
        ent = tk.Entry(sf, textvariable=self.src_var, width=36, font=("Consolas", 9), bg=PANEL, fg=TEXT,
                       insertbackground=TEXT, relief="flat")
        ent.pack(side="left", ipady=3)
        btn(sf, "Use", self._on_source, size=8, padx=8).pack(side="left", padx=4)
        ent.bind("<Return>", lambda _e: self._on_source())
        tk.Label(root, text="Optional: paste a YouTube or X broadcast link. Empty = find the live stream automatically",
                 font=("Consolas", 7), fg=DIM, bg=BG).pack()

        self.health_var = tk.StringVar(value="")
        tk.Label(root, textvariable=self.health_var, font=("Consolas", 8), fg=DIM, bg=BG).pack(pady=(4, 0))

        tk.Frame(root, bg=GOLD, height=3).pack(side="bottom", fill="x")
        tk.Label(root, text=f"v{VERSION}  •  auto-reconnect  •  Opus 24 kbps mono recording",
                 font=("Consolas", 8), fg="#2a4a3a", bg=BG).pack(side="bottom", pady=(0, 6))

    # controls
    def toggle_play(self):
        if self.engine.want:
            if self.engine.recorder.active and not self._confirm("Stop playback and recording?"):
                return
            self.engine.stop()
            self.title_var.set("")
        else:
            self.engine.start()

    def toggle_mute(self):
        self.engine.muted = not self.engine.muted

    def toggle_rec(self):
        if self.engine.recorder.active:
            self.engine.stop_recording()
            self.status_var.set(f"Saved to {self.engine.recorder.folder}")
        else:
            self.engine.start_recording()

    def open_recordings(self):
        folder = self.engine.recorder.folder
        os.makedirs(folder, exist_ok=True)
        try:
            if IS_WINDOWS:
                os.startfile(folder)
            else:
                subprocess.Popen(["xdg-open", folder])
        except Exception as e:
            log.warning("open folder: %s", e)

    def _on_volume(self, val):
        v = int(float(val))
        self.vol_lbl.config(text=f"{v}%")
        self.engine.set_volume(v)
        self.settings["volume"] = v

    def _on_source(self):
        url = self.src_var.get().strip()
        if url and not any(d in url.lower() for d in ("youtu", "x.com/", "twitter.com/", "pscp.tv/")):
            self.status_var.set("⚠ Paste a YouTube or X link")
            return
        self.settings["source_url"] = url
        self.settings.save()
        self.status_var.set("Link saved" if url else "Link cleared — finding the live stream automatically")
        self.engine.reconnect()

    def _on_platform(self):
        self.settings["platform"] = self.plat_var.get()
        self.settings["auto_fallback"] = bool(self.fallback_var.get())
        self.settings.save()
        order = " → ".join(PLATFORM_NAMES[p] for p in platform_order(self.settings))
        self.status_var.set(f"Source order: {order}")
        self.engine.reconnect()

    def _on_saver(self):
        self.settings["data_saver"] = bool(self.saver_var.get())
        self.settings.save()
        self.engine.reconnect()

    def _confirm(self, msg):
        from tkinter import messagebox
        return messagebox.askyesno(APP_NAME, msg, parent=self.root)

    def _startup_checks(self):
        missing = [n for n in ("ffmpeg",) if not find_tool(n)]
        if not ytdlp_cmd():
            missing.append("yt-dlp")
        if missing:
            from tkinter import messagebox
            messagebox.showerror(APP_NAME, "Missing helper programs: " + ", ".join(missing) +
                                 f"\n\nThey should be in:\n{BIN_DIR}\n\nRe-extract the full zip download.")
            return
        threading.Thread(target=self._bg_update, name="ytdlp-update", daemon=True).start()

    def _bg_update(self):
        msg = update_ytdlp(self.settings)
        if msg and not self.engine.want:
            self._post("status", "● Ready — yt-dlp checked for updates")

    # loops (all on the Tk main thread)
    def _poll_queue(self):
        try:
            while True:
                kind, payload = self.ui_q.get_nowait()
                if kind == "status":
                    self.status_var.set(payload)
                elif kind == "title":
                    t = payload or ""
                    self.title_var.set(t[:90] + ("…" if len(t) > 90 else ""))
                elif kind == "error":
                    self.status_var.set("⚠ " + str(payload))
                elif kind == "rec_file":
                    pass
        except queue.Empty:
            pass
        self.root.after(100, self._poll_queue)

    def _tick(self):
        now = time.monotonic()
        dt, self._last_tick = now - self._last_tick, now
        e = self.engine
        if e.state == "playing" and not e.muted:
            self.listen_seconds += dt
        self.time_var.set(fmt_hms(self.listen_seconds))

        self.play_btn.config(text="■  STOP" if e.want else "▶  PLAY")
        self.mute_btn.config(text="UNMUTE" if e.muted else "MUTE", fg=GOLD if e.muted else TEXT)
        r = e.recorder
        if r.active:
            blink = "●" if int(now * 2) % 2 == 0 else "○"
            self.rec_var.set(f"{blink} REC  {fmt_hms(r.recorded_seconds())}  •  {r.total_size() / 1e6:.1f} MB")
            self.rec_lbl.config(fg=RED)
            self.rec_btn.config(text="■  SAVE")
        else:
            self.rec_var.set("Recording off")
            self.rec_lbl.config(fg=DIM)
            self.rec_btn.config(text="●  REC")

        parts = []
        if e.want:
            if e.state == "playing" and e.platform:
                parts.append(PLATFORM_NAMES.get(e.platform, e.platform))
            if e.mode and e.state == "playing":
                parts.append(e.mode)
            parts.append(f"Buffer {e.buffer.seconds():.1f} s")
            parts.append(f"Data ≈{self._net_mb():.1f} MB")
            if e.reconnects:
                parts.append(f"Reconnects {e.reconnects}")
            if e.audio.error and not e.audio.stream:
                parts.append("No sound device")
            if e.muted:
                parts.append("MUTED")
        self.health_var.set("  •  ".join(parts))

        want_awake = e.want
        if want_awake != self._awake:
            self._awake = want_awake
            keep_awake(want_awake)
        self.root.after(500, self._tick)

    def _net_mb(self):
        # Approximate network usage from the stream bitrate (the decoded PCM is much larger).
        kbps = self.engine.kbps or 48
        return self.engine.bytes_received / BYTES_PER_SEC * kbps / 8 / 1000

    def _animate(self):
        e = self.engine
        lvl = e.level if (e.state == "playing" and e.want) else 0.0
        # map RMS to 0..1 on a dB scale (-50 dB … 0 dB)
        db = 20 * math.log10(lvl) if lvl > 1e-5 else -100
        self._levels.append(max(0.0, min(1.0, (db + 50) / 50)))
        for i, (bar, v) in enumerate(zip(self._bars, self._levels)):
            h = 2 + v * 52
            x = 6 + i * 11.6
            self.canvas.coords(bar, x, 57 - h, x + 8, 57)
            if v > 0.01:
                g = int(120 + v * 90)
                self.canvas.itemconfig(bar, fill=f"#{int(26 + v * 120):02x}{min(g, 255):02x}{int(90 - v * 40):02x}")
            else:
                self.canvas.itemconfig(bar, fill="#1e3828")
        self.root.after(90, self._animate)

    def on_close(self):
        try:
            if self.engine.recorder.active:
                self.status_var.set("Saving recording…")
                self.root.update_idletasks()
            self.engine.shutdown()
            keep_awake(False)
            self.settings.save()
        except Exception as e:
            log.error("Error on close: %s", e)
        finally:
            self.root.destroy()


# ── Headless self-test (used by the build server) ────────────────────────────
def selftest(seconds, out_path):
    """Find the live stream, receive audio and record it for `seconds`, without sound output."""
    lines = []

    def say(s):
        lines.append(s)
        log.info("SELFTEST %s", s)

    settings = Settings()
    settings["rec_dir"] = os.path.join(DATA_DIR, "selftest_rec")
    if os.environ.get("SUNNAH_PLATFORM"):
        settings["platform"] = os.environ["SUNNAH_PLATFORM"]
    msgs = []
    eng = Engine(settings, lambda k, p=None: msgs.append((k, p)), enable_audio=False)
    say(f"ffmpeg={find_tool('ffmpeg')} ytdlp={ytdlp_cmd()}")
    eng.start_recording()
    t0 = time.time()
    while time.time() - t0 < seconds:
        time.sleep(1)
    eng.stop()
    size = eng.recorder.total_size()
    say(f"title={eng.title!r} state_msgs={[p for k, p in msgs if k == 'status'][-5:]}")
    say(f"pcm_seconds={eng.bytes_received / BYTES_PER_SEC:.1f} recorded_seconds={eng.recorder.recorded_seconds():.1f} "
        f"rec_bytes={size} files={eng.recorder.files} reconnects={eng.reconnects}")
    ok = eng.bytes_received > 0 and size > 0
    say("RESULT " + ("PASS" if ok else "FAIL"))
    if out_path:
        with open(out_path, "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
    return 0 if ok else 1


def main():
    setup_logging()
    log.info("=== %s v%s starting (frozen=%s, app_dir=%s) ===", APP_NAME, VERSION,
             getattr(sys, "frozen", False), APP_DIR)
    argv = sys.argv[1:]
    if "--selftest" in argv:
        i = argv.index("--selftest")
        secs = float(argv[i + 1]) if len(argv) > i + 1 else 30
        out = argv[argv.index("--out") + 1] if "--out" in argv else None
        sys.exit(selftest(secs, out))
    smoke = None
    if "--smoke" in argv:   # open the window for N seconds and close (build check)
        smoke = float(argv[argv.index("--smoke") + 1])
    try:
        import tkinter as tk
        root = tk.Tk()
    except Exception as e:
        log.critical("Cannot open window: %s", e)
        msg = ("Sunnah Radio could not start its window.\n\n"
               "Some app files are missing or damaged. Please delete this folder and "
               "unzip SunnahRadio-win64.zip again (wait until extraction finishes).\n\n" + str(e)[:300])
        if IS_WINDOWS:
            ctypes.windll.user32.MessageBoxW(None, msg, APP_NAME, 0x10)
        sys.exit(1)
    App(root, smoke_seconds=smoke)
    root.mainloop()
    log.info("=== exit ===")


if __name__ == "__main__":
    main()
