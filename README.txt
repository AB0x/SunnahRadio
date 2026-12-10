Sunnah Radio v2.2 — @SaudiSunnahTv YouTube Live (Audio Only) + Recorder
=====================================================================

Plays ONLY the audio of the @SaudiSunnahTv live stream, finds the current
live video automatically, and records speech to small Opus files.

No Python, no VLC needed. Everything is inside this folder.


INSTALL
───────
1. Unzip anywhere (e.g. Documents\SunnahRadio). You get SunnahRadio.exe,
   a "bin" folder (keep it next to the exe) and this README.
2. Double-click SunnahRadio.exe.
   First run: Windows SmartScreen may say "Windows protected your PC"
   → click "More info" → "Run anyway" (the app is not code-signed).


BUTTONS
───────
▶ PLAY / ■ STOP   Connect to the live stream / disconnect completely
MUTE              Silence the speakers — the stream (and recording) continue
● REC / ■ SAVE    Start / stop recording
⟳ Reconnect       Force a fresh connection (rarely needed — it's automatic)
Recordings folder Opens the folder with your recordings
Source            YouTube (@SaudiSunnahTv) or X (@sunnatvsa) — which one to try first
Auto-switch       ON = if the chosen one isn't live, use the other automatically;
                  while on the backup, it checks every 10 min and switches back
                  to your chosen source as soon as it is live again
Data saver        ON = smallest stream (recommended for speech)
Link + Use        Optional: paste a specific YouTube link or X broadcast link
                  (x.com/i/broadcasts/...) to play it.
                  Leave empty → the app finds @SaudiSunnahTv's live video by itself
                  (it also remembers the last live video that worked)


STREAM TYPES (shown at the bottom while playing)
"audio-only"               best case: sound only is downloaded
"144p, picture discarded"  only if YouTube offers no sound-only stream (fallback):
                           so the smallest (144p) stream is used and the picture
                           is thrown away. About 0.3 Mbps ≈ 130 MB per hour,
                           versus ~1.1 GB/hour for 720p.


RECORDING
─────────
• Format: Opus, mono, 24 kbps  →  about 11 MB per hour
• Saved in the "Recordings" folder, named by date and time
• A new file starts every hour (so a long recording is never one huge file)
• Works while muted: press REC, then MUTE
• Pressing REC while stopped connects automatically
• Opus plays in VLC, Windows Media Player (Win 10/11), and any phone


AUTOMATIC PROTECTION
────────────────────
• No audio for 15 s → reconnects by itself (status shows "Reconnecting…")
• YouTube link refreshed before it expires (~every 6 h)
• Channel offline → checks again every 60 s, resumes by itself
• Sound device lost (headphones unplugged) → reopens it
• PC is kept from sleeping while playing/recording (screen can still turn off)
• yt-dlp (the YouTube reader) updates itself once a day


X (TWITTER) NOTES
─────────────────
• X live streams come with picture; the smallest size is used and the picture
  is thrown away (usually ~0.3–0.5 Mbps).
• The app finds X broadcasts by reading @sunnatvsa's recent public posts.
  If the status says "X: couldn't check", open the broadcast on x.com, copy its
  link (x.com/i/broadcasts/...) into the Link box and press Use.


TROUBLESHOOTING
───────────────
Status keeps saying "retrying"  → check internet; YouTube may be changing
                                   things — the app updates yt-dlp by itself
"Channel is not live"            → the channel is off air; it will auto-resume
"No sound device" at the bottom  → plug in speakers/headphones; it retries
"YouTube bot check"              → rare on home internet (common on VPNs). Fix:
                                   - If you use Firefox and are signed in to YouTube
                                     there, it is used automatically; or
                                   - Export YouTube cookies with a browser extension
                                     ("Get cookies.txt LOCALLY") and save the file as
                                     data\cookies.txt next to SunnahRadio.exe
Anything else                    → send the file  logs\sunnahradio.log
