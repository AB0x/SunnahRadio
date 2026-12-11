"""Checks the emulator test results: no crash, a valid Opus mono recording of >= 30 s."""
import glob, json, subprocess, sys
ok = True
log = open("out/logcat.txt", encoding="utf-8", errors="replace").read()
if "FATAL EXCEPTION" in log and "com.ab0x.sunnahradio" in log:
    print("FAIL: app crashed (see logcat)"); ok = False
files = sorted(glob.glob("out/rec/**/*.*", recursive=True))
print("recordings:", files)
if not files:
    print("FAIL: no recording file"); ok = False
for f in files:
    j = json.loads(subprocess.run(["ffprobe", "-v", "error", "-print_format", "json", "-show_format",
                                   "-show_streams", f], capture_output=True, text=True).stdout or "{}")
    st = (j.get("streams") or [{}])[0]
    dur = float(j.get("format", {}).get("duration", 0) or 0)
    print(f"{f}: codec={st.get('codec_name')} channels={st.get('channels')} rate={st.get('sample_rate')} "
          f"duration={dur:.1f}s bitrate={j.get('format', {}).get('bit_rate')}")
    if st.get("codec_name") != "opus" or st.get("channels") != 1 or dur < 30:
        print("FAIL: expected Opus mono >= 30 s"); ok = False
print("RESULT", "PASS" if ok else "FAIL")
import os
durs = []
for f in files:
    out = subprocess.run(["ffprobe", "-v", "error", "-print_format", "json", "-show_format", f],
                         capture_output=True, text=True).stdout or "{}"
    durs.append(f"{os.path.basename(f)} {float(json.loads(out).get('format', {}).get('duration', 0) or 0):.0f}s")
print("::notice title=emulator test::" + ("PASS" if ok else "FAIL") + " — " + "; ".join(durs))
if os.path.exists("out/sunnahradio.log"):
    tail = open("out/sunnahradio.log", encoding="utf-8", errors="replace").read()[-2500:]
    print("::notice title=app log::" + tail.replace("%", "%25").replace("\n", "%0A"))
sys.exit(0 if ok else 1)
