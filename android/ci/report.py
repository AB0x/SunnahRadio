import sys, re
lines = open(sys.argv[1], encoding="utf-8", errors="replace").read().splitlines()
keep = []
for i, l in enumerate(lines):
    if re.match(r"^(e: |w: .*error|.*FAILED$|.*Exception.*:|.*expected:<)", l) or "What went wrong" in l:
        keep.extend(lines[i:i + (25 if "What went wrong" in l else 3)])
text = "\n".join(dict.fromkeys(keep)) or "\n".join(lines[-60:])
def esc(s): return s.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
for k in range(0, min(len(text), 30000), 3000):
    print(f"::error title=gradle {k // 3000}::" + esc(text[k:k + 3000]))
