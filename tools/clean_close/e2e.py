#!/usr/bin/env python3
"""
End to end on an emulator with adb root (CI: .github/workflows/clean-close.yml), with the real release APKs and VLC:
a vault is made with the released version and filled with made-up files; it is used, updated to the new version, opened
in VLC, swiped away, killed and restarted. Then: is every stored byte the same, and is any file name left anywhere on
the device outside the vault? Every made-up name and text holds the word MARK, so a trace is simply found by it.

  e2e.py OLD.apk NEW.apk VLC.apk WORKDIR [PART]

PART: use (what the old and the new version leave, the update, speed), vlc (default app, swipes, screen off, VLC open
already), kill (kills at random moments, moves cut off, restart, everything out again with the code), boxes (encrypted
folders: OLD.apk is the version before them; the update, speed, encrypting with kills in the middle, a film from one in
VLC, what is left on the device, everything out again with the code and the password), edit (files opened, changed and
saved in other apps: the stand-in editor of the test APK, WORKDIR/editor.apk, and real ones from F-Droid, WORKDIR/markor.apk and
the like; OLD.apk is the version before, 1.3.0; with Vault locked and killed meanwhile), editors (only the real ones), editspeed (start, open, memory
and idle against 1.3.0). None: use, vlc and kill.
"""
import io, os, random, re, subprocess, sys, tarfile, time, zipfile
import faulthandler, threading
import xml.etree.ElementTree as ET

OLD, NEW, VLC, WORK = sys.argv[1:5]
PART = sys.argv[5] if len(sys.argv) > 5 else ""
PKG = "com.tjshea.vault"
MARK = "zebrasecret"
VAULT = "/sdcard/Download/cache_data"
OUT = "/sdcard/Download/moved_out"
os.makedirs(f"{WORK}/shots", exist_ok=True)
T0 = time.time()
problems = []
notes = []


last_word = time.time()


def say(s):
    global last_word
    last_word = time.time()
    print(f"[{time.time() - T0:6.1f}] {s}", flush=True)


def watch(most=600):
    """Nothing said for that long: where this test and the device stand is printed, and it ends (a hang would otherwise leave no word)."""
    while time.time() - last_word < most: time.sleep(5)
    print(f"[{time.time() - T0:6.1f}] nothing for {most} s; this test stands at:", flush=True)
    faulthandler.dump_traceback(file=sys.stdout, all_threads=True)
    for c in ("dumpsys activity activities | grep -E 'ResumedActivity|ANR'", "dumpsys window | grep -E 'mCurrentFocus'", "ps -A | grep -E 'vault|videolan'", f"kill -3 $(pidof {PKG}); sleep 3; ls -t /data/anr | head -1; cat /data/anr/$(ls -t /data/anr | head -1) | head -400", "logcat -b all -d -t 300"):
        try: print(f"$ {c}\n" + subprocess.run(["adb", "shell", c], capture_output=True, timeout=60).stdout.decode("utf-8", "replace")[-20000:], flush=True)
        except Exception as x: print(f"$ {c}: {x}", flush=True)
    os._exit(3)


def check(ok, what):
    say(("OK    " if ok else "WRONG ") + what)
    if not ok:
        problems.append(what)
        shot("wrong")
    return ok


def adb(*a, timeout=120, text=True):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=timeout)
    return (r.stdout.decode("utf-8", "replace") if text else r.stdout)


def sh(cmd, timeout=120): return adb("shell", cmd, timeout=timeout).replace("\r", "")


threading.Thread(target=watch, daemon=True).start()
SDK = int(sh("getprop ro.build.version.sdk").strip() or 0)
n_shot = 0


def shot(name):
    global n_shot
    n_shot += 1
    data = adb("exec-out", "screencap", "-p", text=False)
    with open(f"{WORK}/shots/{SDK}-{n_shot:02d}-{name}.png", "wb") as f: f.write(data)


class Node:
    def __init__(self, e):
        self.text = e.get("text") or ""
        self.desc = e.get("content-desc") or ""
        self.id = (e.get("resource-id") or "").split("/")[-1]
        self.cls = (e.get("class") or "").split(".")[-1]
        self.pkg = e.get("package") or ""
        self.checked = e.get("checked") == "true"
        self.enabled = e.get("enabled") == "true"
        self.scroll = e.get("scrollable") == "true"
        b = [int(x) for x in re.findall(r"-?\d+", e.get("bounds") or "0 0 0 0")]
        self.x, self.y = (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
        self.b = b

    def __repr__(self): return f"{self.cls}:{self.id}:{self.text or self.desc}"


def ui():
    for _ in range(6):
        sh("rm -f /data/local/tmp/u.xml; uiautomator dump /data/local/tmp/u.xml >/dev/null 2>&1", timeout=40)
        x = sh("cat /data/local/tmp/u.xml 2>/dev/null")
        if "<hierarchy" in x:
            try:
                ns = [Node(e) for e in ET.fromstring(x[x.index("<?xml") if "<?xml" in x else 0:]).iter("node")]
                w = next((n for n in ns if n.id == "aerr_wait"), None)
                if not w: return ns
                # An "isn't responding" question: the slow emulator's own screens are told to wait; Vault's would be a fault.
                t = next((n.text for n in ns if n.id == "alertTitle"), "")
                say(f"      {t}: told to wait")
                if "Vault" in t: problems.append(t)
                tap_node(w); time.sleep(2)
            except ET.ParseError: pass
        time.sleep(0.5)
    return []


def find(rx, nodes=None, **kw):
    for n in (ui() if nodes is None else nodes):
        if kw.get("id") and n.id != kw["id"]: continue
        if kw.get("pkg") and n.pkg != kw["pkg"]: continue
        if rx is None or re.search(rx, n.text) or re.search(rx, n.desc): return n
    return None


def wait(rx, secs=15, **kw):
    end = time.time() + secs
    while time.time() < end:
        n = find(rx, **kw)
        if n: return n
        time.sleep(0.4)
    return None


class Lost(Exception): pass


def tap_node(n): sh(f"input tap {n.x} {n.y}")


def tap(rx, secs=15, **kw):
    n = wait(rx, secs, **kw)
    if not n:
        shot("lost")
        raise Lost(f"nothing to tap for {rx!r} {kw}; on the screen: {[str(x) for x in ui() if x.text or x.desc][:60]}")
    tap_node(n)
    return n


def size():
    w, h = [int(x) for x in re.findall(r"(\d+)x(\d+)", sh("wm size"))[-1]]
    return w, h


def scroll(up=True):
    w, h = size()
    a, b = int(h * 0.78), int(h * 0.3)
    sh(f"input swipe {w // 2} {a if up else b} {w // 2} {b if up else a} 250")


def long_press(n): sh(f"input swipe {n.x} {n.y} {n.x} {n.y} 900")


def roots():
    """How many places Vault offers other apps: 1 while it is open, 0 while it is locked."""
    return len(re.findall(r"^Row:", sh(f"content query --uri content://{PKG}.documents/root"), re.M))


def pid(p=PKG): return sh(f"pidof {p}").strip()


def logs(rx, n=25):
    """The last lines of the device's log that match."""
    for l in [l for l in adb("logcat", "-b", "all", "-d", timeout=60).splitlines() if re.search(rx, l)][-n:]: say(f"      | {l[:260]}")


def in_front(what, secs=10):
    """Waits until a screen of the app [what] is in front (much quicker than reading the screen)."""
    end = time.time() + secs
    while time.time() < end:
        if re.search(what, sh("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'")): return True
        time.sleep(0.15)
    return False


def top(): return " ".join(re.findall(r"(?:mResumedActivity|topResumedActivity|ResumedActivity).*?u0 (\S+)", sh("dumpsys activity activities")))


# ------------------------------------------------------------ made-up files

def make_files(d):
    rnd = random.Random(7)
    os.makedirs(d, exist_ok=True)
    def w(p, b):
        p = f"{d}/{p}"; os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "wb") as f: f.write(b)
    if PART in ("edit", "editors"):
        w(f"{MARK} notes.txt", (f"{MARK} text line\n" * 4).encode())
        w(f"{MARK} list.txt", f"{MARK} milk\neggs\n".encode())
        w(f"{MARK} data.bin", rnd.randbytes(3_000_000))
        w(f"{MARK} papers/{MARK} letter.txt", f"{MARK} dear all\n".encode())
        for i in range(20): w(f"{MARK} many/{MARK} {i}.dat", rnd.randbytes(rnd.randrange(1, 60_000)))
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "color=c=0x3366cc:size=800x600:duration=1", "-frames:v", "1", f"{d}/{MARK} picture.png"], check=True)
        return
    ff = ["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i"]
    os.makedirs(f"{d}/{MARK} films", exist_ok=True)
    subprocess.run(ff + ["testsrc2=size=1280x720:rate=30:duration=120", "-f", "lavfi", "-i", "sine=frequency=300:duration=120", "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "6M", "-pix_fmt", "yuv420p", "-c:a", "aac", "-movflags", "+faststart", f"{d}/{MARK} films/{MARK} film.mp4"], check=True)
    subprocess.run(ff + ["testsrc=size=640x360:rate=25:duration=20", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", f"{d}/{MARK} films/{MARK} short.mkv"], check=True)
    subprocess.run(ff + ["sine=frequency=500:duration=20", f"{d}/{MARK} song.mp3"], check=True)
    os.makedirs(f"{d}/{MARK} photos", exist_ok=True)
    for i in range(60):
        subprocess.run(ff + [f"color=c=0x{rnd.randrange(1 << 24):06x}:size=2400x1800:duration=1", "-vf", f"noise=alls=20:allf=t", "-frames:v", "1", f"{d}/{MARK} photos/{MARK} {i:02d}.jpg"], check=True)
    os.makedirs(f"{d}/{MARK} clips", exist_ok=True)
    for i in range(14):
        subprocess.run(ff + [f"testsrc2=size=1280x720:rate=30:duration=4", "-vf", f"hue=h={i * 25}", "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "5M", "-pix_fmt", "yuv420p", f"{d}/{MARK} clips/{MARK} clip {i:02d}.mp4"], check=True)
    w(f"{MARK} notes.txt", (f"{MARK} text line\n" * 400).encode())
    for n in (0, 1, 2047, 2048, 4096, (1 << 20) - 1, 1 << 20, (1 << 20) + 1, (1 << 20) + (1 << 18), 5_000_000):
        w(f"{MARK} sizes/{MARK} {n}.bin", rnd.randbytes(n))
    w(f"{MARK} big.bin", rnd.randbytes(180_000_000))
    for i in range(150): w(f"{MARK} many/{MARK} {i}.dat", rnd.randbytes(rnd.randrange(1, 60_000)))
    with zipfile.ZipFile(f"{d}/{MARK} letter.docx", "w") as z:
        z.writestr("[Content_Types].xml", '<?xml version="1.0"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>')
        z.writestr("word/document.xml", f"<x>{MARK}</x>")


# ------------------------------------------------------------ steps in the app

PIN_KEYS = {}


def start(): return sh(f"am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n {PKG}/.MainActivity")


def pin(expect=True):
    """Types the PIN on the lock screen."""
    if not PIN_KEYS or expect:
        if not wait("Enter your PIN", 20):
            shot("nopin"); raise Lost(f"no PIN screen; {[str(x) for x in ui() if x.text or x.desc][:40]}")
    if not PIN_KEYS:
        ns = ui()
        for k in "1234": PIN_KEYS[k] = next(n for n in ns if n.text == k)
        PIN_KEYS["ok"] = next(n for n in ns if n.desc == "Done")
    for k in "1234": tap_node(PIN_KEYS[k])
    tap_node(PIN_KEYS["ok"])


def opened(secs=40):
    end = time.time() + secs
    while time.time() < end:
        if roots(): return True
        time.sleep(0.3)
    return False


def unlock():
    start(); pin()
    if not opened(): shot("notopen"); raise Lost("the vault did not open")
    time.sleep(1.0)


def saf_pick(path):
    """Picks /sdcard/<path> in the system's folder picker."""
    time.sleep(2)
    parts = path.split("/")
    for attempt in range(8):
        ns = ui()
        if any(n.text == parts[0] and n.id == "title" for n in ns): break
        d = find(r"Show roots|Show navigation", ns)
        if d:
            tap_node(d); time.sleep(1.5)
            ns = ui()
            dev = [n for n in ns if n.text and re.search(r"(?i)android sdk|sdk_gphone|aosp|internal|emulator|^android$", n.text) and n.id == "title"]
            if dev:
                tap_node(dev[-1]); time.sleep(2)
                if wait(f"^{re.escape(parts[0])}$", 6): break
                say(f"      the picker did not go to the storage's top: {[str(x) for x in ui() if x.text][:12]}")
                continue
            sh("input keyevent 4"); time.sleep(1)
        elif not find("More options", ns) or SDK >= 30:  # inside a folder there is only Back, one folder up at a time
            sh("input keyevent 4"); time.sleep(1.5); continue
        o = find("More options")
        if o:
            tap_node(o); time.sleep(1)
            s = find(r"(?i)show internal storage|show SD card")
            if s: tap_node(s)
            else: sh("input keyevent 4")
            time.sleep(1.5)
    for p in parts:
        for _ in range(8):
            n = find(f"^{re.escape(p)}$")
            if n and n.id != "breadcrumb_text": break
            scroll(); time.sleep(0.7)
        else: raise Lost(f"no folder {p} in the picker: {[str(x) for x in ui() if x.text][:50]}")
        tap_node(n); time.sleep(1.8)
    tap(r"(?i)^(allow access to|use this folder|select)", 10)
    time.sleep(1.5)
    n = wait(r"(?i)^allow$", 6)
    if n: tap_node(n)
    time.sleep(1.5)


def slowly(text):
    """Types [text] a few keys at a time: a slow emulator drops some of a long row."""
    for i in range(0, len(text), 3): sh(f"input text {text[i:i + 3]}"); time.sleep(0.4)
    time.sleep(1)


def set_up():
    start()
    tap("Make a new vault"); time.sleep(1)
    tap_node(next(x for x in ui() if x.cls == "Button" and x.text == "Choose a folder"))
    saf_pick("Download/cache_data")
    c = wait(r"^[0-9A-Z]{4}(-[0-9A-Z]{4}){4}$", 20)
    if not c: shot("nocode"); raise Lost(f"no recovery code: {[str(x) for x in ui() if x.text][:40]}")
    code = c.text
    tap("I wrote it down"); tap("^Next$")
    time.sleep(1)
    tap_node(next(x for x in ui() if x.cls == "EditText")); time.sleep(0.5)
    slowly(code)
    for _ in range(4):
        tap("^Check$")
        if wait("Choose a PIN", 10): break
        e = next(x for x in ui() if x.cls == "EditText")
        if e.text.replace("-", "") != code.replace("-", ""):  # a slow emulator drops keys
            say(f"      typed again ({len(e.text)} of {len(code)} came through)")
            tap_node(e); sh("input keyevent 123; input keyevent " + " ".join(["67"] * 30)); time.sleep(1); slowly(code)
    ns = ui()
    keys = {k: next(n for n in ns if n.text == k) for k in "1234"}
    ok = next(n for n in ns if n.desc == "Done")
    for _ in range(2):
        for k in "1234": tap_node(keys[k])
        tap_node(ok); time.sleep(1.2)
    if not opened(): shot("setup"); raise Lost("the new vault did not open")
    return code


def stored():
    """Every stored file (name, size, exact bytes) as it is on the disk now."""
    r = {}
    for l in sh(f"cd {VAULT} && find . -type f -exec sha256sum {{}} +", timeout=300).splitlines():
        h, p = l.split(None, 1); r[p] = h
    return r


def unchanged(what):
    """Every stored file is there with the same bytes, and nothing else came in (but the empty test file of a killed start)."""
    now = stored()
    lost = [p for p in before if p not in now]; other = [p for p in before if p in now and now[p] != before[p]]; new = [p for p in now if p not in before]
    probe = [p for p in new if re.fullmatch(r"\./\.w-[\w-]+", p) and not sh(f"cat '{VAULT}/{p}'")]
    if probe: say(f"      an empty test file of a killed start is there: {probe}")
    new = [p for p in new if p not in probe]
    ok = check(not lost and not other and not new, what)
    if not ok: say(f"      lost {lost[:9]}, changed {other[:9]}, new {new[:9]}"); say(sh(f"ls -laR {VAULT} | grep -vE ' [0-9a-f]{{20}}$' | head -30"))
    return ok


def app_files():
    """The app's own files, without the copy of its code that Android 14+ keeps in cache/oat_primary for a faster start."""
    return [f for f in sh(f"cd /data/data/{PKG} && find . -type f | sort").split() if "/oat_primary/" not in f]


SKIP = re.compile(r"^/data/(app|dalvik-cache|local/tmp|misc/apexdata)/|^/data/media/0/(Download/(cache_data|moved_out)|src)(/|$)|^/data/misc/(logd|perfetto-traces)/")
base = None


def traces(where):
    """
    Every file on the device outside the vault (and the folder things were moved out to) that holds the word in its name
    or its content, as 8 bit text or as the 16 bit text Android keeps in parcels; and the logs, the recent tasks and the
    permissions Android holds. What was there before the vault was used (the media index of the files before they were
    moved in) is in [base] and left out.
    """
    sh("sync")
    names = [l for l in sh(f"find /data -iname '*{MARK}*' 2>/dev/null", timeout=300).splitlines() if not SKIP.search(l)]
    dirs = "/data/data /data/user_de /data/system /data/system_ce /data/system_de /data/misc /data/misc_ce /data/misc_de /data/media/0"
    hits = {l for l in sh(f"grep -rl {MARK} {dirs} 2>/dev/null", timeout=400).splitlines() if l.startswith("/") and not SKIP.search(l)}
    wide = MARK.encode("utf-16-le")
    some = f"/data/system /data/system_ce /data/system_de /data/data/{PKG} /data/data/org.videolan.vlc /data/data/com.android.documentsui /data/data/com.google.android.documentsui"
    raw = adb("exec-out", f"tar cf - {some} 2>/dev/null", timeout=300, text=False)
    try:
        with tarfile.open(fileobj=io.BytesIO(raw), mode="r|", ignore_zeros=True) as t:
            for m in t:
                if m.isfile() and wide in t.extractfile(m).read(): hits.add("/" + m.name.lstrip("/"))
    except tarfile.TarError as x: say(f"      tar: {x}")
    r = {
        "names": names, "content": sorted(hits),
        "log": [l for l in adb("logcat", "-b", "all", "-d", timeout=60).splitlines() if MARK in l],
        "recents": [l.strip()[:200] for l in sh("dumpsys activity recents").splitlines() if MARK in l],
        "grants": [l.strip()[:200] for l in sh("dumpsys activity permissions").splitlines() if MARK in l],
    }
    if base: r = {k: [x for x in v if x not in base[k]] for k, v in r.items()}
    say(f"traces {where}: " + ", ".join(f"{k} {len(v)}" for k, v in r.items()))
    for k, v in r.items():
        for x in v[:8]: say(f"      {k}: {x[:230]}")
        if k == "content":
            for x in v[:4]: say("        in it: " + repr(sh(f"strings -n 6 '{x}' | grep {MARK} | sort -u | head -6"))[:700])
    return r


def leave(most=8):
    """The Home button; answers how long it took until Vault was locked (-1: not at all)."""
    t = time.time(); sh("input keyevent 3")
    while time.time() - t < most:
        if roots() == 0:
            if time.time() - t > 2.5: say(f"      locked {time.time() - t:.1f} s after the Home button")
            return time.time() - t
        time.sleep(0.2)
    say(f"      not locked {most} s after the Home button; in front {top()}"); logs(r"tjshea.*vault|am_(stop|pause|on_stop)", 30)
    return -1


def screen_off(most=12):
    """The screen turned off; Android tells Vault a moment later (the Android 16 emulator takes seconds for it)."""
    t = time.time(); sh("input keyevent 223")
    while roots() != 0 and time.time() - t < most: time.sleep(0.2)
    ok = roots() == 0
    say(f"      locked {time.time() - t:.1f} s after the screen was turned off" if ok else f"      not locked {most} s after the screen was turned off")
    return ok


def cards():
    """The apps of the tasks Android remembers, newest first."""
    return [m for m in re.findall(r"\* Recent #\d+: .*? A=(?:\d+:)?([\w.]+)", sh("dumpsys activity recents")) if "launcher" not in m]


def recents_swipe(label):
    """Opens the recent apps and swipes Vault's card out, as a finger does."""
    if PKG not in cards(): say(f"      no card of Vault: {cards()}"); return False
    sh("input keyevent 187"); time.sleep(2.5)
    shot("recents")
    w, h = size()
    tries = swipes = 0
    for _ in range(10):
        ns = ui()
        c = [n for n in ns if n.desc.startswith(label) and (n.b[2] - n.b[0]) > w * 0.3] or [n for n in ns if n.desc.startswith(label) or n.text == label]
        if c and not w * 0.3 < c[0].x < w * 0.7:  # at the edge (behind VLC's): brought to the middle first
            tries += 1
            if tries > 2:  # Android 16 keeps a playing video's card in the middle: from the home screen its card is not there
                sh("input keyevent 3"); time.sleep(1.5); sh("input keyevent 187"); time.sleep(2.5); shot("recents-from-home"); continue
            d = int(w * 0.62) * (1 if c[0].x < w // 2 else -1)
            sh(f"input swipe {(w - d) // 2} {h // 2} {(w + d) // 2} {h // 2} 200"); time.sleep(1.5); continue
        if c: x, y = c[0].x, c[0].y
        elif find(r"(?i)^clear all$", ns): x, y = int(w * 0.66), int(h * 0.45)  # Android 10's list names no card; Vault's, the oldest, is beside "Clear all"
        else: sh(f"input swipe {w // 4} {h // 2} {w * 3 // 4} {h // 2} 250"); time.sleep(1.2); continue
        shot("recents-card")
        swipes += 1
        up = max(5, y - int(h * 0.62))
        if swipes <= 2: sh(f"input swipe {x} {y} {x} {up} {220 * swipes}")
        elif swipes <= 4:  # step by step: a slow emulator drops most of a quick swipe
            sh(f"input motionevent DOWN {x} {y}; " + "; ".join(f"input motionevent MOVE {x} {y - (y - up) * k // 6}" for k in range(1, 7)) + f"; input motionevent UP {x} {up}")
        else:  # what the recents screen itself calls when a card is swiped out
            t = re.search(r"\* Recent #\d+: Task\w*\{\w+ #(\d+).*?" + re.escape(PKG), sh("dumpsys activity recents"))
            say(f"      the swipe did not take; the task is removed by its number {t and t.group(1)}: " + (sh(f"am stack remove {t.group(1)}").strip() if t else ""))
        end = time.time() + 5
        while time.time() < end:
            if PKG not in cards(): return True
            time.sleep(0.2)
    if PKG not in cards(): return True
    say(f"      Vault's card could not be swiped out: {[str(x) for x in ui() if x.desc or x.text][:20]}")
    return False


def up_to(name):
    """Back until the folder or file [name] is in the list (Vault opens where it was left)."""
    for _ in range(4):
        if wait(f"^{re.escape(name)}$", 4): return
        sh("input keyevent 4"); time.sleep(1)
    shot("lost"); raise Lost(f"no {name}: {[str(x) for x in ui() if x.text][:40]}")


def calm(most=1.5, secs=60):
    """Waits until the device has less to do (after its start it is busy for a while)."""
    end = time.time() + secs
    while time.time() < end and float(sh("cat /proc/loadavg").split()[0]) > most: time.sleep(2)
    say(f"      load {sh('cat /proc/loadavg').strip()}")


def busy():
    """Processor time of the whole device so far, in hundredths of a second (previews of videos are made by other processes)."""
    f = [int(x) for x in sh("head -1 /proc/stat").split()[1:9]]
    return sum(f) - f[3] - f[4]


def go(folder):
    up_to(folder)
    tap(f"^{re.escape(folder)}$", 10); time.sleep(1.0)


def menu(item):
    tap("More options", 10); time.sleep(0.6); tap(f"^{item}$", 8); time.sleep(0.8)


def cpu():
    """Processor time the app used so far, in hundredths of a second."""
    p = pid()
    if not p: return 0
    f = sh(f"cat /proc/{p}/stat").rsplit(")", 1)[-1].split()
    return int(f[11]) + int(f[12])


def playing():
    """(playing, position in ms) as VLC tells the system."""
    m = re.search(r"org\.videolan\.vlc.*?state=PlaybackState \{state=(?:\w+\()?(\d+)\)?, position=(\d+)", sh("dumpsys media_session"), re.S)
    return (m.group(1) == "3", int(m.group(2))) if m else (False, -1)


def got_it():
    """Android's one-time note about full screen, over the first video."""
    n = find(r"(?i)^got it$")
    if n: tap_node(n); time.sleep(1)


def no_tips():
    """VLC's own tips over its first video: closed (the video is paused under them)."""
    for _ in range(12):
        ns = ui()
        if not find(r"(?i)player tips|player controls", ns): break
        n = find(r"(?i)^close$", ns) or next((x for x in ns if x.b[0] < 120 and x.b[1] < 160 and x.b[2] < 260 and x.cls in ("ImageView", "ImageButton", "Button")), None) or find(r"(?i)^(next|finish|done|got it)$", ns)
        if not n: say(f"      tips: {[str(x) for x in ns][:30]}"); break
        tap_node(n); time.sleep(1)
    time.sleep(1.5)


def vlc_alone():
    """VLC started by itself, its first questions skipped."""
    sh("am force-stop org.videolan.vlc; am start -n org.videolan.vlc/.StartActivity"); time.sleep(5)
    for _ in range(6):
        if "onboarding" not in top(): break
        n = find(r"(?i)^(skip|done|next)$")
        if n: tap_node(n)
        time.sleep(1.5)
        n = find(r"(?i)^(don.t allow|deny)$")
        if n: tap_node(n); time.sleep(1)
    say(f"VLC alone: {top()}")


def vlc_rounds(tag, old=False):
    """VLC is open already (its own screen); the same film is opened from Vault again and again. How often does it play?"""
    vlc_alone(); shot("vlc-alone"); sh("input keyevent 3"); time.sleep(1)
    unlock()
    good = 0
    for i in range(6):
        up_to(f"{MARK} film.mp4") if find(f"^{MARK} film.mp4$") else go(f"{MARK} films")
        sh("logcat -b all -c")
        if old:
            long_press(wait(f"^{MARK} film.mp4$")); time.sleep(1); menu("Open with…"); time.sleep(1.5)
            v = wait("^VLC$", 5)
            if v:
                tap_node(v); time.sleep(1)
                j = find("(?i)just once")
                if j: tap_node(j)
        else: tap(f"^{MARK} film.mp4$")
        if i == 0: time.sleep(5); got_it(); no_tips()
        end = time.time() + 10
        while time.time() < end and not playing()[0]: time.sleep(0.5)
        ok = "VideoPlayer" in top() and playing()[0]; good += ok; shot(f"vlc-round{i}")
        if not ok: say(f"round {i}: not playing {playing()}; in front {top()}"); logs(r"(?i)vault|grant|permission|input: (control|`)|cannot|error", 30)
        sh("input keyevent 3"); time.sleep(1); start(); time.sleep(1.5)
    line = f"{tag}: a VLC that is open already played what Vault opened in {good} of 6 rounds"
    say(line); notes.append(line)
    return good


def measure(tag):
    """Start, open, look through the photos and the clips, close: times, processor use and memory, a few rounds."""
    starts, cpus, alls, pss, opens = [], [], [], [], []
    calm()
    for _ in range(4):
        sh(f"am force-stop {PKG}"); time.sleep(1)
        b0 = busy()
        m = re.search(r"TotalTime: (\d+)", start()); starts.append(int(m.group(1)) if m else -1)
        time.sleep(1.5)
        for k in "1234": tap_node(PIN_KEYS[k])
        t = time.time(); tap_node(PIN_KEYS["ok"])
        opened(); opens.append(time.time() - t)
        time.sleep(1)
        go(f"{MARK} photos"); time.sleep(3)
        for up in (True, True, True, False, False, False): scroll(up); time.sleep(1)
        sh("input keyevent 4"); go(f"{MARK} clips"); time.sleep(8)
        cpus.append(cpu()); alls.append(busy() - b0)
        m = re.search(r"TOTAL(?: PSS)?:?\s+(\d+)", sh(f"dumpsys meminfo {PKG}")); pss.append(int(m.group(1)) // 1024 if m else -1)
        sh("input keyevent 4"); time.sleep(0.5); sh("input keyevent 3"); time.sleep(1.5)
    for _ in range(9):
        sh(f"am force-stop {PKG}"); time.sleep(1)
        m = re.search(r"TotalTime: (\d+)", start()); starts.append(int(m.group(1)) if m else -1); time.sleep(0.8)
    sh("input keyevent 3"); time.sleep(1)
    shot(f"measured-{tag}")
    med = lambda a: sorted(a)[len(a) // 2]
    line = f"{tag}: start {med(starts)} ms {starts}; open {med(opens):.2f} s; Vault's processor time {med(cpus) * 10} ms {cpus}; the device's {med(alls) * 10} ms {alls}; memory {med(pss)} MB {pss}"
    say(line); notes.append(line)
    # What it costs when nothing is done: Vault locked and in the background for a while.
    c = cpu(); time.sleep(20); line = f"{tag}: processor time in 20 s in the background: {(cpu() - c) * 10} ms"
    say(line); notes.append(line)


# ------------------------------------------------------------ the run

def prepare():
    """The files, the apps, and a vault made and filled with the released version."""
    global base, before, code, want, src, allow
    adb("root"); time.sleep(3); adb("wait-for-device")
    src = f"{WORK}/files"
    if not os.path.isdir(src): make_files(src)
    want = {os.path.relpath(os.path.join(r, f), src) for r, _, fs in os.walk(src) for f in fs}
    say(f"Android {SDK}, {len(want)} made-up files, {sum(os.path.getsize(os.path.join(src, p)) for p in want) >> 20} MB")
    for l in sh("ime list -s -a").split(): sh(f"ime disable {l}")
    sh("settings put global window_animation_scale 0; settings put global transition_animation_scale 0; settings put global animator_duration_scale 0; svc power stayon true; input keyevent 82; wm dismiss-keyguard")
    sh(f"rm -rf {VAULT} {OUT} /sdcard/src; mkdir -p {VAULT} {OUT} /sdcard/src")
    say(adb("install", "-r", VLC, timeout=300).strip()[-60:])
    say(adb("install", "-r", OLD, timeout=120).strip()[-60:])

    def allow():
        if SDK >= 30: sh(f"appops set --uid {PKG} MANAGE_EXTERNAL_STORAGE allow")
        else: sh(f"pm grant {PKG} android.permission.READ_EXTERNAL_STORAGE; pm grant {PKG} android.permission.WRITE_EXTERNAL_STORAGE")
    allow()
    calm(*((3, 200) if SDK >= 30 else ()))

    say("--- a vault made and filled with the released version")
    code = set_up()
    shot("new-vault")
    for _ in range(3):
        time.sleep(1)
        if leave() >= 0: break
    adb("push", src + "/.", "/sdcard/src", timeout=300)
    sh("cd /sdcard/src && find . -type f -exec touch -d '2026-01-05 10:00:00' {} + ; for f in /sdcard/src/* ; do mv \"$f\" " + VAULT + "/ ; done")
    start(); pin(); opened()
    tap("^HIDE THEM$|^Hide them$", 30)
    end = time.time() + 180
    while time.time() < end and sh(f"find {VAULT} -iname '*{MARK}*' | head -1").strip(): time.sleep(2)
    check(not sh(f"find {VAULT} -iname '*{MARK}*' | head -1").strip(), "the released version took all files in")
    time.sleep(2)
    sh("input keyevent 3"); time.sleep(2)
    before = stored()
    say(f"{len(before)} stored files")
    sh("rm -rf /sdcard/src; logcat -b all -c")
    base = traces("before the vault is used (the tablet's own index of the files from before)")


def used():
    say("--- used with the released version (what it leaves behind; shows that this test finds traces)")
    unlock()
    go(f"{MARK} photos"); time.sleep(6)
    go(f"{MARK} films")
    n = wait(f"^{MARK} film.mp4$"); long_press(n); time.sleep(1); menu("Open with…"); time.sleep(2)
    v = find("^VLC$")
    if v:
        tap_node(v); time.sleep(1)
        j = find("(?i)just once")
        if j: tap_node(j)
    time.sleep(6); got_it(); shot("old-vlc"); say(f"in front: {top()}")
    sh("input keyevent 3"); time.sleep(1)
    old = traces("after 1.1.1, still open in VLC")
    old_app = [f for f in app_files() if "/cache/" in f]
    say(f"1.1.1 keeps {len(old_app)} files in its cache")
    notes.append(f"1.1.1 left: {len(old_app)} files in the cache, the names in {len(old['content'])} files, {len(old['log'])} log lines, {len(old['recents'])} recents lines")
    check(len(old_app) > 5 and (old["content"] or old["log"] or old["recents"]), "the test finds the traces of the released version")
    sh(f"am force-stop org.videolan.vlc; am force-stop {PKG}")
    sh("pm clear org.videolan.vlc"); allow()
    start(); pin(); opened(); time.sleep(1); sh("input keyevent 3"); time.sleep(1)
    measure("1.1.1")
    vlc_rounds("1.1.1", old=True)
    sh("am force-stop org.videolan.vlc; pm clear org.videolan.vlc"); sh("input keyevent 3")


def updated():
    say("--- updated to the new version")
    sh("logcat -b all -c")
    say(adb("install", "-r", NEW, timeout=120).strip()[-60:])
    start(); wait("Enter your PIN", 20)
    left = [f for f in app_files() if "/cache/" in f]
    check(not left, f"the old preview pictures are gone before the PIN is typed {left[:5]}")
    unchanged("the update changed no stored byte")
    pin(expect=False); check(opened(), "the vault opens with the same PIN after the update"); time.sleep(1)
    shot("after-update-dialogless")
    check(leave() >= 0, "leaving locks it")


def vlc():
    say("--- VLC chosen for videos in the settings")
    unlock()
    menu("Settings"); shot("settings")
    tap("^Default apps$"); time.sleep(1.5); shot("default-apps")
    tap("^Videos$"); time.sleep(1.5); shot("choose-video")
    tap("^VLC$"); time.sleep(1.5); shot("default-apps-vlc")
    check(find("^VLC$") is not None, "the list says VLC for videos")
    tap("(?i)^done$")
    sh("logcat -b all -c")
    go(f"{MARK} films"); tap(f"^{MARK} film.mp4$")
    time.sleep(5); got_it(); no_tips()
    t = top(); shot("vlc-playing-1")
    check("org.videolan.vlc" in t, f"a tap on a video opens VLC (in front: {t})")
    t0 = time.time()   # VLC's very first start can take 30 s on a busy emulator (its spinning cone)
    while time.time() - t0 < 60 and not playing()[0]: time.sleep(0.5)
    if not check(playing()[0], f"the video plays {playing()}, {time.time() - t0:.0f} s after VLC's first screens"): say(sh("dumpsys media_session | grep -iE 'vlc|state=' | head -12"))
    time.sleep(20)
    check(roots() == 1 and "org.videolan.vlc" in top() and playing()[0], f"it goes on playing while Vault is in the background {playing()}")

    say("--- Vault swiped out of the recent apps while VLC plays")
    ok = recents_swipe("Vault")
    t1 = time.time()
    while time.time() - t1 < 15 and pid() and roots(): time.sleep(0.2)
    check(ok and roots() == 0, f"locked {time.time() - t1:.1f} s after the swipe")
    time.sleep(1); shot("after-swipe")
    say(f"Vault's process: {pid() or 'gone'}; VLC's: {pid('org.videolan.vlc') or 'gone'}")
    left = [f for f in app_files() if "/cache/" in f or f.endswith(("index.tmp", "parts"))]
    check(not left, f"nothing in the app's cache {left}")
    sh("input keyevent 3"); time.sleep(1)
    tr = traces("after the swipe, VLC not cleaned")
    check(not any(tr.values()), "no file name of the vault anywhere on the device")
    notes.append("new version left: " + ", ".join(f"{k} {len(v)}" for k, v in tr.items()))
    say(f"VLC after the lock: {playing()}")
    say("what VLC still has: " + repr(sh("grep -rla 'com.tjshea.vault' /data/data/org.videolan.vlc 2>/dev/null").split())[:600])
    say(sh("grep -rhao 'content://com.tjshea.vault[^\" <]*' /data/data/org.videolan.vlc 2>/dev/null | sort | uniq -c | head")[:600])
    start(); check(wait("Enter your PIN", 15) is not None, "opening Vault again asks for the PIN")
    pin(expect=False); opened(); time.sleep(1); sh("input keyevent 3"); time.sleep(1.5)
    unchanged("no stored byte changed")

    say("--- a video in VLC, then back to Vault, and the screen turned off")
    unlock()
    if not find(f"^{MARK} short.mkv$"): go(f"{MARK} films")
    tap(f"^{MARK} short.mkv$"); time.sleep(5)
    check("org.videolan.vlc" in top(), "an mkv opens in VLC too")
    sh("input keyevent 3"); time.sleep(1); sh("input keyevent 187"); time.sleep(2); shot("recents-after-vlc")
    say(f"recents cards: {[n.desc or n.text for n in ui() if (n.desc or n.text)][:12]}")
    sh("input keyevent 3"); time.sleep(1)
    check(screen_off(), "the screen turned off locks it")
    sh("input keyevent 224"); sh("input keyevent 82"); sh("wm dismiss-keyguard"); time.sleep(1)

    say("--- VLC was open already when a video is opened from Vault ")
    check(vlc_rounds("new") >= 5, "a VLC that is open already plays what Vault opens")
    sh("input keyevent 3"); time.sleep(1); sh("input keyevent 223"); time.sleep(1.5)
    sh("input keyevent 224"); sh("input keyevent 82"); sh("wm dismiss-keyguard"); time.sleep(1)
    sh("input keyevent 187"); time.sleep(2.5); shot("recents-vlc-was-open"); say(f"tasks: {cards()}"); sh("input keyevent 3"); time.sleep(1)
    tr = traces("after videos in a VLC that was open already")
    check(not any(tr.values()), "no file name of the vault anywhere on the device")
    sh("am force-stop org.videolan.vlc")


def killed():
    say("--- closed and killed many times, at random moments")
    rnd = random.Random(3)
    start(); pin(); opened(); sh("input keyevent 3"); time.sleep(1)
    was_open = 0
    for i in range(16):
        out = start()
        if not in_front(PKG + "/.MainActivity", 4): say(f"      round {i}: started before Android saw the kill; again"); out = start()
        if not in_front(PKG + "/.MainActivity"):
            check(False, f"round {i}: Vault comes up after a kill"); say(out); logs(r"am_|ActivityTaskManager|AndroidRuntime"); continue
        time.sleep(1.0)
        for k in "1234": tap_node(PIN_KEYS[k])
        tap_node(PIN_KEYS["ok"])
        if i % 2:
            time.sleep(rnd.uniform(0, 0.8))
            sh(f"kill -9 $(pidof {PKG})")
        else:
            o = opened(15); was_open += o; time.sleep(rnd.uniform(0, 1.0))
            if not o: shot(f"round{i}"); say(f"round {i} did not open: {[str(x) for x in ui() if x.text or x.desc][:12]}")
            sh(f"input keyevent 3; sleep {rnd.uniform(0, 0.25):.2f}; kill -9 $(pidof {PKG})")
        time.sleep(1)
    check(was_open >= 6, f"the vault opened again after the kills ({was_open} of 8 rounds)")
    out = start()
    if not check(wait("Enter your PIN", 15) is not None, "Vault comes up and asks for the PIN after the kills"): say(out); logs(r"am_|ActivityTaskManager|AndroidRuntime", 60)
    left = [f for f in app_files() if "/cache/" in f or f.endswith(("index.tmp", "parts"))]
    check(not left, f"nothing left after the kills {left}")
    unchanged("no stored byte changed by the kills")

    for wait_s in (0, 1):  # in the first moment (the copy is still empty), and while it is being written
        say("--- a move out killed " + ("while its copy is being written" if wait_s else "right after its copy was begun"))
        unlock()
        up_to(f"{MARK} big.bin"); long_press(find(f"^{MARK} big.bin$")); time.sleep(1)
        m = find("^Move out of Vault$")
        if m: tap_node(m)
        else: menu("Move out of Vault")
        time.sleep(1); tap("(?i)^move out$")
        # The kill comes from the device itself: from here it would be too late.
        if wait_s: until = f"s=$(stat -c %s {OUT}/.vault-part-* 2>/dev/null); [ ${{s:-0}} -lt 20000000 ]"  # 180 MB can take less than a second here
        else: until = f"[ -z \"$(ls -A {OUT})\" ]"
        killer = subprocess.Popen(["adb", "shell", f"i=0; while {until} && [ $i -lt 4000 ]; do i=$((i+1)); sleep 0.02; done; kill -9 $(pidof {PKG})"])
        saf_pick("Download/moved_out")
        killer.wait(timeout=120); time.sleep(1)  # Android needs a moment to see that it is gone; a start before that shows nothing
        half = sh(f"ls -lA {OUT}").strip()
        say("killed; in the destination: " + " | ".join(half.splitlines()))
        if not wait_s and ".vault-part-" not in half: say("      nothing there: killed before the copy was begun, or Android started Vault again and it was removed")
        else: check(".vault-part-" in half, "the kill left a half-written copy (so this tests something)")
        start(); wait("Enter your PIN", 15); time.sleep(1.5)
        check(not sh(f"ls -A {OUT}").strip(), "the next start removed the half-written copy")
        unchanged("the vault still has the file, unchanged")
        leave()

    say("--- the restart of the device")
    sh("input keyevent 3"); time.sleep(1)
    adb("reboot"); time.sleep(5)
    adb("wait-for-device", timeout=240)
    end = time.time() + 240
    while time.time() < end and sh("getprop sys.boot_completed").strip() != "1": time.sleep(2)
    time.sleep(8); adb("root"); time.sleep(3); adb("wait-for-device")
    sh("svc power stayon true; input keyevent 82; wm dismiss-keyguard"); time.sleep(2)
    unchanged("no stored byte changed by the restart")
    tr = traces("after the restart")
    check(not any(v for k, v in tr.items() if k != "log"), "no file name of the vault anywhere after the restart")
    unlock()
    go(f"{MARK} photos")
    time.sleep(3); shot("photos")
    check(leave() >= 0, "leaving locks it, also right after the restart")

    say("--- a move out that is finished")
    unlock()
    up_to(f"{MARK} notes.txt"); long_press(find(f"^{MARK} notes.txt$")); time.sleep(1)
    m = find("^Move out of Vault$")
    if m: tap_node(m)
    else: menu("Move out of Vault")
    time.sleep(1); tap("(?i)^save copies$")
    saf_pick("Download/moved_out")
    real = open(f"{src}/{MARK} notes.txt", "rb").read(); got = b""
    end = time.time() + 20
    while time.time() < end and got != real: time.sleep(1); got = adb("exec-out", f"cat '{OUT}/{MARK} notes.txt'", text=False)
    if not check(got == real, f"a copy saved out is the same, byte for byte ({len(got)} of {len(real)})"):
        say(repr(got[:200])); say(sh(f"ls -lA {OUT}")); say(f"{[str(x) for x in ui() if x.text or x.desc][:25]}")
    left = [f for f in app_files() if f.endswith("parts")]
    check(not left, "no note is left of it")
    sh("input keyevent 3"); time.sleep(1.5)

    say("--- everything taken out of the vault on a computer, with only the recovery code")
    subprocess.run(["rm", "-rf", f"{WORK}/pulled", f"{WORK}/restored"])
    adb("pull", VAULT, f"{WORK}/pulled", timeout=300)
    here = os.path.dirname(os.path.abspath(__file__))
    r = subprocess.run([sys.executable, f"{here}/../recover_vault.py", f"{WORK}/pulled", code, f"{WORK}/restored"], capture_output=True, text=True)
    say(r.stdout.strip()[-300:] + r.stderr.strip()[-300:])
    d = subprocess.run(["diff", "-r", src, f"{WORK}/restored"], capture_output=True, text=True)
    check(d.returncode == 0, f"all {len(want)} files come back byte for byte {d.stdout[:400]}")


# ------------------------------------------------------------ encrypted folders

BOX = "quokkaletter"  # in the names and contents of what goes into the encrypted folder, and nowhere else
FILM = f"{BOX} 00 film.mp4"  # first in the list, so that it is on every screen
PASSWORD = "four.random.words.here"


def make_box_files(d):
    """What goes into the encrypted folder "Papers"."""
    rnd = random.Random(11)
    p = f"{d}/Papers"
    os.makedirs(f"{p}/{BOX} deep/{BOX} deeper", exist_ok=True)
    def w(n, b):
        with open(f"{p}/{n}", "wb") as f: f.write(b)
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30:duration=90", "-f", "lavfi", "-i", "sine=frequency=300:duration=90", "-c:v", "libx264", "-preset", "ultrafast", "-b:v", "6M", "-pix_fmt", "yuv420p", "-c:a", "aac", "-movflags", "+faststart", f"{p}/{FILM}"], check=True)
    for i in range(12):
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i", f"color=c=0x{rnd.randrange(1 << 24):06x}:size=2000x1500:duration=1", "-vf", "noise=alls=20:allf=t", "-frames:v", "1", f"{p}/{BOX} {i:02d}.jpg"], check=True)
    w(f"{BOX} notes.txt", (f"{BOX} text line\n" * 300).encode())
    for n in (0, 1, 53231, 53232, 53233, 53232 + 65520, 1_000_000): w(f"{BOX} deep/{BOX} {n}.bin", (BOX.encode() * (n // len(BOX) + 1))[:n])
    for i in range(40): w(f"{BOX} deep/{BOX} deeper/{BOX} {i}.dat", rnd.randbytes(rnd.randrange(1, 90_000)))


def lines(): return [n for n in ui() if n.cls == "EditText"]


def give_password(button, *words):
    """Types the passwords into the open window and presses its button."""
    for _ in range(20):
        f = lines()
        if len(f) == len(words): break
        time.sleep(0.5)
    if len(f) != len(words): shot("nopassword"); raise Lost(f"no window with {len(words)} lines; {[str(x) for x in ui() if x.text or x.desc][:30]}")
    for n, w in zip(f, words):
        tap_node(n); time.sleep(0.4); sh("input keyevent 123; input keyevent " + " ".join(["67"] * 30)); slowly(w)
    n = find(f"(?i)^{button}$")
    if not n: sh("input keyevent 4"); n = wait(f"(?i)^{button}$", 5)
    tap_node(n)


def half_written():
    """The names of copies the vault is writing right now, or was writing when it was killed."""
    return set(sh(f"ls -A {VAULT}/.data | grep '^.t-'").split())


def kill_while_writing(known, wait_s):
    """Kills Vault from the device itself, [wait_s] after it began to write a file that is not in [known]. (The screen can't be asked: the progress window never rests.)"""
    new = f"find {VAULT}/.data -name '.t-*' -size +8k" + "".join(f" ! -name '{n}'" for n in known)
    return subprocess.Popen(["adb", "shell", f"i=0; while [ -z \"$({new} 2>/dev/null)\" ] && [ $i -lt 6000 ]; do i=$((i+1)); sleep 0.02; done; sleep {wait_s:.2f}; [ $i -lt 6000 ] && kill -9 $(pidof {PKG}) && echo killed"], stdout=subprocess.PIPE, text=True)


def written(known, most=300):
    """Waits until nothing new was being written for a while."""
    end = time.time() + most; quiet = 0
    while time.time() < end and quiet < 5: quiet = 0 if half_written() - known else quiet + 1; time.sleep(1)


def raw_marks(what):
    """Is any name or content of the encrypted folder readable in the vault's folder, as it lies on the disk?"""
    hit = sh(f"grep -rl {BOX} {VAULT} 2>/dev/null; find {VAULT} -iname '*{BOX}*'").split()
    wide = "".join(f"\\x{b:02x}" for b in BOX.encode("utf-16-le"))
    hit += sh(f"cd {VAULT} && grep -rlP '{wide}' . 2>/dev/null").split()
    return check(not hit, f"{what}: no name or content of the encrypted folder readable in the vault folder {hit[:4]}")


def boxes():
    global MARK, before
    say("--- as fast as before for everything outside (compare the two lines in the notes)")
    measure("the new version, nothing encrypted")
    say("--- a folder with papers comes in the normal way")
    box_src = f"{WORK}/box"
    if not os.path.isdir(box_src): make_box_files(box_src)
    papers = {os.path.relpath(os.path.join(r, f), box_src) for r, _, fs in os.walk(box_src) for f in fs}
    adb("push", box_src + "/.", "/sdcard/src2", timeout=300)
    sh(f"cd /sdcard/src2 && find . -type f -exec touch -d '2026-01-06 10:00:00' {{}} + ; mv /sdcard/src2/Papers {VAULT}/; rm -rf /sdcard/src2")
    outside = dict(before)
    start(); pin(); opened()
    end = time.time() + 120
    while time.time() < end and sh(f"find {VAULT} -iname '*{BOX}*' | head -1").strip(): time.sleep(2)
    check(not sh(f"find {VAULT} -iname '*{BOX}*' | head -1").strip(), f"{len(papers)} papers taken in")
    time.sleep(2)
    sh("logcat -b all -c")

    say("--- the folder is encrypted, and Vault is killed again and again in the middle of it")
    up_to("Papers"); long_press(find("^Papers$")); time.sleep(1); menu("Encrypt with a password…"); time.sleep(1)
    shot("before-the-first"); tap("(?i)^go on$"); time.sleep(1)
    rnd = random.Random(5)
    known = half_written()
    killer = kill_while_writing(known, 0.3)
    give_password("encrypt", PASSWORD, PASSWORD)
    hit = "killed" in killer.communicate(timeout=300)[0]; time.sleep(1.2)
    say(f"      killed while the first files are encrypted: {hit}")
    kills = int(hit)
    for i in range(6):
        now = stored()
        if not check(all(now.get(p) == h for p, h in outside.items()), f"kill {i}: every file outside is the same"): break
        start(); pin(); opened(); time.sleep(1)
        up_to("Papers")
        row = [n.text for n in ui() if "ncrypted" in n.text or "Not finished" in n.text]
        say(f"      after the kill: {row}")
        tap("^Papers$")
        known = half_written()  # what the last kill left there does not count
        killer = None if i == 5 else kill_while_writing(known, rnd.uniform(0, 0.4))
        give_password("open", PASSWORD)
        if not killer: break
        hit = "killed" in killer.communicate(timeout=300)[0]; time.sleep(1.2)
        say(f"      killed again: {hit}")
        if not hit: break  # it was finished before
        kills += 1
    written(known)
    check(kills >= 2, f"killed {kills} times while it was encrypting")
    n = wait("(?i)^ok$", 2)
    if n: shot("report"); say(f"      it said: {[x.text for x in ui() if x.text][:8]}"); tap_node(n)
    time.sleep(1)
    check(find(f"^{FILM}$") is not None, "the folder is open and shows its files")
    shot("open-folder")
    sh("input keyevent 4"); time.sleep(1)
    row = [n.text for n in ui() if "ncrypted" in n.text or "Not finished" in n.text]
    check(any("open" in r for r in row), f"its row says so {row}")
    now = stored()
    check(all(now.get(p) == h for p, h in outside.items()), "every file outside is the same, byte for byte")
    raw_marks("encrypted")

    say("--- a film from it in VLC, and then the lock")
    menu("Settings"); tap("^Default apps$"); time.sleep(1.5); tap("^Videos$"); time.sleep(1.5); tap("^VLC$"); time.sleep(1.5); tap("(?i)^done$")
    say("      VLC is chosen for videos")
    go("Papers"); time.sleep(4); shot("papers")
    tap(f"^{FILM}$"); say("      the film is tapped"); time.sleep(5); got_it(); no_tips(); say("      its first screens are closed")
    t0 = time.time()
    while time.time() - t0 < 60 and not playing()[0]: time.sleep(0.5)
    say(f"      it plays {time.time() - t0:.0f} s after that")
    a = playing(); time.sleep(10); b = playing(); shot("film-from-an-encrypted-folder")
    check(a[0] and b[0] and "org.videolan.vlc" in top(), f"VLC plays it on and on {a} {b}")
    sh("input keyevent 3"); time.sleep(1); start(); time.sleep(1.5); leave()
    check(screen_off(), "the screen turned off locks it")
    sh("input keyevent 224; input keyevent 82; wm dismiss-keyguard"); time.sleep(1)
    sh("am force-stop org.videolan.vlc")
    keep, MARK = MARK, BOX
    tr = traces("of the encrypted folder's files, after the lock")
    MARK = keep
    check(not any(tr.values()), "no name of the encrypted folder's files anywhere on the device")

    say("--- opened with the PIN: the folder is there, locked; a wrong password; the right one")
    unlock()
    up_to("Papers")
    ns = ui(); check(not any(BOX in n.text for n in ns) and any(n.text == "Encrypted, locked" for n in ns), "locked, with nothing of it shown")
    tap("^Papers$"); give_password("open", "not.the.password")
    check(wait("not its password", 40) is not None, "a wrong password is refused")
    give_password("open", PASSWORD); t = time.time()
    check(wait(f"^{FILM}$", 40) is not None, f"the right one opens it (seen {time.time() - t:.1f} s after the button; reading the screen takes most of a second itself)")
    m = re.search(r"TOTAL(?: PSS)?:?\s+(\d+)", sh(f"dumpsys meminfo {PKG}")); mem = int(m.group(1)) // 1024 if m else -1
    c = cpu(); time.sleep(20); line = f"an encrypted folder open: memory {mem} MB, processor time in 20 s of doing nothing {(cpu() - c) * 10} ms"
    say(line); notes.append(line)
    menu("Lock this folder"); time.sleep(1)
    ns = ui(); check(not any(BOX in n.text for n in ns) and any(n.text == "Encrypted, locked" for n in ns), "Lock this folder locks it and leaves it")
    leave()
    sh("input keyevent 3"); time.sleep(1)
    unchanged_outside = stored()
    check(all(unchanged_outside.get(p) == h for p, h in outside.items()), "every file outside is still the same, byte for byte")
    measure("the new version, with a locked encrypted folder in the vault")

    say("--- everything taken out on a computer, with the recovery code and the password")
    subprocess.run(["rm", "-rf", f"{WORK}/pulled", f"{WORK}/restored", f"{WORK}/restored2", f"{WORK}/all"])
    adb("pull", VAULT, f"{WORK}/pulled", timeout=300)
    here = os.path.dirname(os.path.abspath(__file__))
    with open(f"{WORK}/passwords.txt", "w") as f: f.write(PASSWORD + "\n")
    tool = [sys.executable, f"{here}/../recover_vault.py", f"{WORK}/pulled", code]
    r = subprocess.run(tool + [f"{WORK}/restored2"], capture_output=True, text=True, stdin=subprocess.DEVNULL)
    say(r.stdout.strip()[-500:])
    check(r.returncode == 2 and "NOT OPENED" in r.stdout and not os.path.exists(f"{WORK}/restored2/Papers") and subprocess.run(["diff", "-r", src, f"{WORK}/restored2"]).returncode == 0, "with the code alone: all the rest, and it names the folder it can't open")
    r = subprocess.run(tool + [f"{WORK}/restored", "--passwords", f"{WORK}/passwords.txt"], capture_output=True, text=True)
    say(r.stdout.strip()[-300:] + r.stderr.strip()[-300:])
    subprocess.run(f"mkdir '{WORK}/all' && cp -r '{src}/.' '{WORK}/all' && cp -r '{box_src}/.' '{WORK}/all'", shell=True, check=True)
    d = subprocess.run(["diff", "-r", f"{WORK}/all", f"{WORK}/restored"], capture_output=True, text=True)
    check(r.returncode == 0 and d.returncode == 0, f"with the password too: all {len(want) + len(papers)} files come back byte for byte {d.stdout[:400]}")


# ------------------------------------------------------------ files changed in other apps

EDITOR = "com.tjshea.vault.test"
orders = 0


def order(how, text="", wait_s=40, **more):
    """Tells the stand-in editor what to do with the file it has open, and answers what it said when it was done (None: it said nothing)."""
    global orders
    orders += 1
    x = "".join(f" --ei {k} {v}" for k, v in more.items())
    sh(f"am start -n {EDITOR}/com.tjshea.vault.TestEditorActivity --es how {how} --es text '{text}' --ei n {orders}{x}")
    end = time.time() + wait_s
    while time.time() < end:
        m = re.search(rf"end {orders} \S+ (.*)", adb("logcat", "-d", "-s", "TestEditor"))
        if m: return m.group(1).strip()
        time.sleep(0.2)
    return None


def out_of_the_vault(passwords=None):
    """Every file in the vault as a computer finds it, with the recovery code: {path: bytes}."""
    subprocess.run(["rm", "-rf", f"{WORK}/pulled", f"{WORK}/restored"])
    adb("pull", VAULT, f"{WORK}/pulled", timeout=300)
    here = os.path.dirname(os.path.abspath(__file__))
    r = subprocess.run([sys.executable, f"{here}/../recover_vault.py", f"{WORK}/pulled", code, f"{WORK}/restored"] + (["--passwords", passwords] if passwords else []), capture_output=True, text=True, stdin=subprocess.DEVNULL)
    if r.returncode not in (0, 2): say(r.stdout[-400:] + r.stderr[-400:])
    out = {}
    for d, _, fs in os.walk(f"{WORK}/restored"):
        for f in fs: out[os.path.relpath(os.path.join(d, f), f"{WORK}/restored")] = open(os.path.join(d, f), "rb").read()
    return out


def rest_is_whole(now, but, what):
    """Every made-up file is there as it was, but the ones in [but]; answers what else there is."""
    lost = [p for p in want if p not in but and now.get(p) != open(os.path.join(src, p), "rb").read()]
    check(not lost, f"{what}: every other file is the same, byte for byte {lost[:4]}")
    return [p for p in now if p not in want]


def open_with(name, app, folder=None):
    """A long press on the file, "Open with…", and the app in Android's list. Answers whether that was there."""
    if folder: go(folder)
    up_to(name); long_press(find(f"^{re.escape(name)}$")); time.sleep(1); menu("Open with…"); time.sleep(2)
    n = wait(f"^{app}$", 6)
    for _ in range(3):
        if n: break
        scroll(); time.sleep(1); n = find(f"^{app}$")
    shot(f"open-with-{re.sub('[^a-z]', '', app.lower())}")
    if not n: say(f"      no {app} in the list: {[str(x) for x in ui() if x.text][:30]}"); return False
    tap_node(n); time.sleep(1)
    j = find("(?i)^just once$")
    if j: tap_node(j)
    return True


# Without the Menu key (82) that wakes older screens: it would open the menu of a Vault that is in front.
def wake(): sh("input keyevent 224; wm dismiss-keyguard"); time.sleep(1)


def waiting(): return sh(f"ls /data/data/{PKG}/no_backup/edits/late 2>/dev/null").split()


def edit():
    notes_txt, list_txt, letter = f"{MARK} notes.txt", f"{MARK} list.txt", f"{MARK} papers/{MARK} letter.txt"
    old_text = open(f"{src}/{notes_txt}").read()
    say(adb("install", "-r", "-t", f"{WORK}/editor.apk", timeout=120).strip()[-60:])
    say("--- opened in another app, changed and saved")
    unlock()
    check(open_with(notes_txt, "Test editor"), "the editor is in Vault's Open with list")
    time.sleep(2)
    say("      " + repr(re.findall(r"TestEditor: (got.*)", adb("logcat", "-d", "-s", "TestEditor"))[-1:]))
    a = order("wt", f"{MARK} first change")
    check(a == f"ok [{MARK} first change]name=Document {a[-20:-15] if a else ''}" or bool(a and a.startswith(f"ok [{MARK} first change]")), f"it saves, and reads what it saved: {a}")
    check(bool((order("rw", "FIRST", at=len(MARK) + 1) or "").startswith(f"ok [{MARK} FIRST change]")), "it changes a part of it in place")
    start(); time.sleep(1.5); up_to(notes_txt); tap(f"^{re.escape(notes_txt)}$"); time.sleep(2)
    check(find("FIRST change") is not None, "Vault's own viewer shows the change"); shot("viewer-after-the-edit")
    sh("input keyevent 4"); time.sleep(0.5)
    now = out_of_the_vault()
    check(now.get(notes_txt) == f"{MARK} FIRST change".encode(), "that is what the vault holds")
    check(rest_is_whole(now, {notes_txt}, "after the first edits") == [], "and nothing else came in")

    say("--- Vault locked by the screen while the editor has the file")
    check(screen_off(), "the screen turned off locks it"); wake()
    check((order("read") or "").startswith("failed"), "the editor can't read it any more")
    a = order("wt", f"{MARK} typed while locked")
    say(f"      it saves, then can't read it back: {a}")
    end = time.time() + 10
    while time.time() < end and not waiting(): time.sleep(0.3)
    shot("saved-while-locked")
    check(len(waiting()) == 1, f"the save waits in Vault {waiting()}")
    hit = sh(f"grep -rl 'typed while locked' /data/data/{PKG} /data/media/0 2>/dev/null").split()
    check(not hit, f"nothing of it can be read on the device {hit}")
    start(); pin(); check(opened(), "opened with the PIN"); time.sleep(0.5); shot("delivered")
    check(not waiting(), "it is in")
    check(out_of_the_vault().get(notes_txt) == f"{MARK} typed while locked".encode(), "with what was typed")

    say("--- Vault killed by Android while the editor has the file")
    p = pid(); sh(f"kill -9 {p}"); time.sleep(1.5)
    a = order("wt", f"{MARK} typed after the kill")
    time.sleep(1)
    check(len(waiting()) == 1 and pid() != p, f"a killed Vault takes the save as well: {a}")
    start(); pin(); opened(); time.sleep(0.5)
    now = out_of_the_vault()
    check(now.get(notes_txt) == f"{MARK} typed after the kill".encode(), "and it goes in with the next PIN")
    check(rest_is_whole(now, {notes_txt}, "after that") == [], "nothing else came in")

    say("--- Vault killed and saved to at once, again and again: its first answer comes before the app itself has started")
    lost, sizes = [], []
    for i in range(30):
        text = f"{MARK} at once " + "x" * i
        old = pid()
        if old: sh(f"kill -9 {old}")
        a = order("wt", text, wait_s=15)
        end = time.time() + 5
        while time.time() < end and not waiting(): time.sleep(0.1)
        size = sh(f"stat -c %s /data/data/{PKG}/no_backup/edits/late/* 2>/dev/null").split()
        # Each save is a byte longer than the one before; it is kept with the same number of bytes around it.
        if len(size) != 1 or (sizes and int(size[0]) != sizes[0] + i): lost.append((i, a, size))
        if size and not sizes: sizes.append(int(size[0]) - i)
    check(not lost, f"30 saves to a Vault that was just killed: every one is kept {lost[:4]}")
    start(); pin(); opened(); time.sleep(0.5)
    now = out_of_the_vault()
    check(now.get(notes_txt) == text.encode(), "and the last one goes in with the PIN")
    check(rest_is_whole(now, {notes_txt}, "after those") == [], "nothing else came in")

    say("--- the editor killed in the middle of a save, and while it has the file open")
    go(f"{MARK} papers"); open_with(f"{MARK} letter.txt", "Test editor"); time.sleep(2)
    order("crash", f"{MARK} half", wait_s=3); time.sleep(3)
    now = out_of_the_vault()
    beside = letter.replace(".txt", " (unfinished save).txt")
    check(now.get(letter) == open(f"{src}/{letter}", "rb").read() and now.get(beside) == f"{MARK} half".encode(), f"the file is as it was, with the unfinished save next to it {[k for k in now if 'papers' in k]}")
    start(); time.sleep(1.5); up_to(f"{MARK} letter.txt"); open_with(f"{MARK} letter.txt", "Test editor"); time.sleep(2)
    a = order("hold", "DEAR", at=len(MARK) + 1); time.sleep(8)
    order("die", wait_s=2); time.sleep(2)
    now = out_of_the_vault()
    check(now.get(letter) == f"{MARK} DEAR all\n".encode(), f"a change in a file that stays open is stored after a moment, also when the app is killed then: {a}")
    start(); time.sleep(1); sh("input keyevent 4"); time.sleep(0.5)

    say("--- Vault swiped away while an app has a file open and has just changed it")
    go(f"{MARK} papers"); open_with(f"{MARK} letter.txt", "Test editor"); time.sleep(2)
    ed = pid(EDITOR)
    order("hold", "HEAR", at=len(MARK) + 1); swiped = recents_swipe("Vault"); time.sleep(2)
    say(f"      swiped {swiped}; Vault's process {pid() or 'gone'}, the editor's {'still there' if pid(EDITOR) == ed else 'ended by Android'}")
    left = sh(f"ls /data/data/{PKG}/no_backup/edits/going 2>/dev/null").split()
    start(); pin(); opened(); time.sleep(0.8); shot("after-the-swipe"); time.sleep(1)
    now = out_of_the_vault()
    v = now.get(letter)
    check(v in (f"{MARK} DEAR all\n".encode(), f"{MARK} HEAR all\n".encode()), f"the file is whole, with or without the last change: {v}")
    notes.append(f"Vault swiped away with a file open in another app that was changed a moment ago: {'the change is in' if b'HEAR' in v else 'the change is lost'}{', and Vault said so' if left and b'HEAR' not in v else ''}")
    check(b"HEAR" in v or bool(left), f"a lost change is not lost in silence {left}")
    time.sleep(2)
    check(not sh(f"ls /data/data/{PKG}/no_backup/edits/going 2>/dev/null").split(), "and that is said once")

    say("--- Vault killed at any moment of a save, again and again")
    rnd = random.Random(3)
    last = now[list_txt]
    hits = kept = 0
    for i in range(14):
        up_to(list_txt); 
        if not open_with(list_txt, "Test editor"): break
        time.sleep(1.5)
        body = bytes([65 + i]) * ((1 + i % 3) << 20) if i % 2 else f"{MARK} round {i}".encode()
        orders_before = orders + 1
        k = subprocess.Popen(["adb", "shell", f"i=0; while ! logcat -d -s TestEditor | grep -q 'got {orders_before} ' && [ $i -lt 400 ]; do i=$((i+1)); done; sleep {rnd.uniform(0, 0.5):.2f}; kill -9 $(pidof {PKG}) && echo killed"], stdout=subprocess.PIPE, text=True)
        a = order("big", chr(65 + i), wait_s=6, at=1 + i % 3) if i % 2 else order("wt", body.decode(), wait_s=6)
        hits += "killed" in k.communicate(timeout=60)[0]
        time.sleep(0.5)
        kept += len(waiting())
        start(); pin(); opened(); time.sleep(1)
        now = out_of_the_vault()
        got = now.get(list_txt)
        if not check(got in (last, body), f"round {i}: the old or the new version is there ({len(got or b'')} bytes; the editor said {(a or 'nothing')[:60]})"): break
        extra = [x for x in rest_is_whole(now, {notes_txt, letter, list_txt}, f"round {i}") if x != beside]
        wrong = [x for x in extra if now[x] not in (last, body) and not body.startswith(now[x][:20])]
        say(f"      the {'new' if got == body else 'old'} one; next to it: {extra}")
        check(not wrong, f"round {i}: nothing next to it but versions of it {wrong}")
        for x in extra:  # cleared away, so that the next round starts as this one did
            up_to(os.path.basename(x)); long_press(find(f"^{re.escape(os.path.basename(x))}$")); time.sleep(1)
            d = find("^Delete$"); tap_node(d) if d else menu("Delete"); time.sleep(1); tap("(?i)^delete$"); time.sleep(1.5)
        last = got
    notes.append(f"Vault killed at a random moment of {hits} saves; {kept} times the save waited for the PIN")
    say(notes[-1])
    sh("input keyevent 3"); time.sleep(1)
    left = [f for f in app_files() if "/cache/" in f]
    check(not left, f"nothing left in the cache {left}")


def real_editors():
    """Markor (text) and a painting app, from F-Droid: opened from Vault, changed by hand, saved their own way."""
    for apk, pkg, label, name, act in (("markor.apk", "net.gsantner.markor", "Markor.*", f"{MARK} notes.txt", markor), ("paint.apk", None, "(Fossify |Simple )?(Paint|Draw).*", f"{MARK} picture.png", paint)):
        if not os.path.isfile(f"{WORK}/{apk}"): notes.append(f"{apk}: not there to be tried"); continue
        say(f"--- {apk}")
        say(adb("install", "-r", "-g", f"{WORK}/{apk}", timeout=300).strip()[-60:])
        if pkg: sh(f"appops set {pkg} MANAGE_EXTERNAL_STORAGE allow")  # what it asks for first on newer Androids
        was = out_of_the_vault().get(name)
        start(); time.sleep(1)
        if roots() == 0: pin(); opened(); time.sleep(1)
        if not open_with(name, label): problems.append(f"{apk} is not in the list"); continue
        time.sleep(6); shot(apk + "-open"); say(f"      in front: {top()}; {[str(x) for x in ui() if x.text or x.desc][:40]}")
        try: act()
        except Lost as x: say(f"      {x}")
        time.sleep(3); shot(apk + "-saved")
        now = out_of_the_vault()
        ok = now.get(name) != was and now.get(name)
        check(bool(ok), f"{label}: what it saved is in the vault ({len(was)} bytes before, {len(now.get(name) or b'')} now) {(now.get(name) or b'')[:80]}")
        say(f"      more files than before: {[x for x in now if x not in want]}")
        logs(r"TestEditor|Vault  |AndroidRuntime", 12)
        notes.append(f"{label}: {'saves back into the vault' if ok else 'does NOT save back'}")
        sh("input keyevent 3"); time.sleep(1)


def markor():
    for _ in range(4):  # its first questions
        n = find(r"(?i)^(ok|close|allow|got it|skip|done|cancel)$")
        if not n: break
        tap_node(n); time.sleep(1.5)
    e = next((x for x in ui() if x.cls == "EditText"), None)
    if not e:
        n = find(r"(?i)^edit$")
        if n: tap_node(n); time.sleep(1.5)
        e = next((x for x in ui() if x.cls == "EditText"), None)
    if not e: raise Lost("no text field")
    tap_node(e); time.sleep(0.5); sh("input keyevent 123"); slowly("typedinmarkor")
    shot("markor-typed")
    n = find(r"(?i)^save$")
    if n: tap_node(n)
    else: sh("input keyevent 4"); time.sleep(1); sh("input keyevent 4")


def paint():
    w, h = size()
    sh(f"input swipe {w // 4} {h // 3} {w * 3 // 4} {h // 2} 400"); time.sleep(1); shot("painted")
    n = find(r"(?i)^save$")
    if not n: tap("More options", 5); time.sleep(1); n = find(r"(?i)^save$")
    if not n: raise Lost(f"no Save: {[str(x) for x in ui() if x.text or x.desc][:30]}")
    tap_node(n); time.sleep(2)
    n = find(r"(?i)^(ok|save|yes)$")
    if n: tap_node(n)


def first_starts(label, n=5):
    """How long a film from the vault takes to play when VLC starts for the very first time (its data wiped each time)."""
    took = []
    for i in range(n):
        sh("am force-stop org.videolan.vlc; pm clear org.videolan.vlc"); allow()
        time.sleep(3)
        try: unlock()
        except Lost: say("      once more: " + top()); time.sleep(15); unlock()   # (the launcher of the Android 16 emulator starts anew now and then)
        go(f"{MARK} films"); tap(f"^{MARK} film.mp4$"); t0 = time.time()
        time.sleep(5); got_it(); no_tips()
        while time.time() - t0 < 150 and not playing()[0]: time.sleep(0.3)
        took.append(round(time.time() - t0) if playing()[0] else 999)
        say(f"      {label}, round {i}: {took[-1]} s")
        sh("input keyevent 3"); time.sleep(1); sh(f"am force-stop org.videolan.vlc; am force-stop {PKG}")   # (it rightly stays open while another app has its file)
    notes.append(f"{label}: a film plays in a VLC that starts for the very first time after {sorted(took)[n // 2]} s {took}"); say(notes[-1])


def main():
    prepare()
    if PART == "first":
        unlock(); menu("Settings"); tap("^Default apps$"); time.sleep(1.5); tap("^Videos$"); time.sleep(1.5); tap("^VLC$"); time.sleep(1.5); tap("(?i)^done$"); leave()
        first_starts("the version before")
        updated()
        first_starts("the new version")
        return
    if PART == "boxes":
        start(); pin(); opened(); time.sleep(1); sh("input keyevent 3"); time.sleep(1)
        measure("the version before")
        unchanged("nothing changed by that")
        updated()
        boxes()
        crash = [l for l in adb("logcat", "-b", "crash", "-d").splitlines() if PKG in l]
        check(not crash, f"no crash {crash[:3]}")
        return
    if PART in ("edit", "editors"):
        start(); pin(); opened(); time.sleep(1); sh("input keyevent 3"); time.sleep(1)
        updated()
        edit() if PART == "edit" else real_editors()
        crash = [l for l in adb("logcat", "-b", "crash", "-d").splitlines() if PKG in l and EDITOR not in l]
        check(not crash, f"no crash {crash[:3]}")
        return
    if PART == "editspeed":  # what those who never edit notice of 1.4.0: nothing
        start(); pin(); opened(); time.sleep(1); sh("input keyevent 3"); time.sleep(1)
        measure("the version before")
        updated()
        measure("the new version")
        return
    if PART in ("", "use"): used()
    updated()
    if PART in ("", "use"): measure("new")
    if PART in ("", "vlc"): vlc()
    if PART in ("", "kill"): killed()
    crash = [l for l in adb("logcat", "-b", "crash", "-d").splitlines() if PKG in l]
    check(not crash, f"no crash {crash[:3]}")


try:
    main()
except Exception as x:
    import traceback
    traceback.print_exc()
    shot("stopped")
    say(f"in front: {top()}; screen: {[str(n) for n in ui() if n.text or n.desc][:40]}")
    print("\n".join(l for l in adb("logcat", "-d", "-t", "400").splitlines() if re.search(r"AndroidRuntime|FATAL|vault", l, re.I))[-6000:])
    problems.append(f"stopped: {type(x).__name__}: {str(x)[:300]}")
# The pictures, small, in the log itself (the build machine's store of files is not always within reach).
import base64
for f in sorted(os.listdir(f"{WORK}/shots")):
    j = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", f"{WORK}/shots/{f}", "-vf", "scale=400:-2", "-q:v", "7", "-f", "mjpeg", "-"], capture_output=True).stdout
    if j: print(f"PICTURE {f} {base64.b64encode(j).decode()}")
print("\n=== NOTES ===\n" + "\n".join(notes))
print("=== PROBLEMS ===\n" + ("\n".join(problems) if problems else "none"))
sys.exit(1 if problems else 0)
