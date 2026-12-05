#!/usr/bin/env python3
"""Guided setup for one Android TV / Google TV box (local addition, not upstream).

Usage: tools/venv/bin/python -I tools/setup_tv.py [--host <tv ip>] [--dry-run]

Asks every question first, then does the work in one pass, with the repo's own tools (tools/disable.sh,
launcher/build-and-install.sh, tools/b64push.py, launcher/ha-power.sh, tools/adb-closed.py), so their safety
checks still run:

  1. Connect   find the TV on the network (or --host), check the model, back it up to backup/ (git-ignored)
  2. Debloat?  the repo's tested list for this model if there is one, else a Google TV base list,
               plus a checklist: streaming apps, voice assistant, Chromecast, update notices, ambient mode
  3. Launcher? dock apps from the installed ones, a city for the weather line, Bing wallpapers;
               built from a temporary settings folder, installed as Home (setup wizard handled safely)
  4. Weather?  build and install the Weather add-on (addons/weather)
  5. Home Assistant power card? address + token, pick the mains breaker, push the settings
  6. Home button test, and the fix if it does nothing
  7. Finish    reboot check, close network ADB and prove the port is shut, list what is left to do by hand

Nothing personal is kept: answers live in memory and in a temporary folder deleted at the end; the backup
and the work list go to backup/ and work/, which git ignores. --dry-run asks the questions and prints what it
would do without connecting to or changing anything.
"""
import argparse
import datetime
import getpass
import ipaddress
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PY = os.path.join(ROOT, "tools", "venv", "bin", "python")
LAUNCHER_PKG = "com.gathin.tvhome"
WEATHER_PKG = "io.github.sumyabazar1.weather"

# Safe on the Google TV lists in examples/: telemetry and apps nothing on a TV uses.
BASE_LIST = [
    "com.google.android.feedback",
    "com.android.tv.feedbackconsent",
    "com.android.adservices.api",
    "com.android.ondevicepersonalization.services",
    "com.android.federatedcompute.services",
    "com.google.android.play.games",
    "com.android.printspooler",
    "com.google.android.marvin.talkback",
    "com.android.providers.calendar",
    "com.google.android.syncadapters.calendar",
    "com.android.providers.contacts",
    "com.android.providers.userdictionary",
]
# The checklist: ticked means keep. Each entry: label, packages, kept by default.
OPTIONAL = [
    ("YouTube", ["com.google.android.youtube.tv"], False),
    ("YouTube Music", ["com.google.android.youtube.tvmusic"], False),
    ("Netflix", ["com.netflix.ninja", "com.netflix.tokenmanager"], False),
    ("Google TV movies store", ["com.google.android.videos"], False),
    ("Prime Video", ["com.amazon.amazonvideo.livingroom"], False),
    ("Disney+", ["com.disney.disneyplus"], False),
    ("Voice assistant (remote mic button)", ["com.google.android.katniss"], False),
    ("Chromecast (cast from a phone)", ["com.google.android.apps.mediashell"], True),
    ("Firmware update notices", ["com.onn.updatenotification", "com.tcl.ota", "com.tcl.update"], True),
    ("Ambient mode screensaver", ["com.google.android.apps.tv.dreamx"], False),
]
STOCK_LAUNCHERS = ["com.google.android.apps.tv.launcherx", "com.google.android.tvlauncher"]
SETUP_WIZARD = "com.google.android.tungsten.setupwraith"
LIVE_TV_CANDIDATES = ["com.tcl.tv", "com.mediatek.wwtv.tvcenter", "com.google.android.tv", "com.droidlogic.tvsource"]


# ---------------------------------------------------------------------------------------------- talking to people

def say(text=""):
    print(text, flush=True)


def heading(n, title):
    say()
    say(f"== {n}. {title} " + "=" * max(0, 60 - len(title)))


def ask(question, default=""):
    hint = f" [{default}]" if default else ""
    answer = input(f"{question}{hint}: ").strip()
    return answer or default


def yes(question, default=True):
    d = "Y/n" if default else "y/N"
    while True:
        a = input(f"{question} ({d}): ").strip().lower()
        if not a:
            return default
        if a in ("y", "yes"):
            return True
        if a in ("n", "no"):
            return False
        say("  Answer y or n.")


def pick_many(question, options, preselected=()):
    """Numbered checklist; returns the chosen option indexes in the order typed (or the preselected ones)."""
    for i, label in enumerate(options, 1):
        mark = "x" if i - 1 in preselected else " "
        say(f"  [{mark}] {i:2}. {label}")
    default = " ".join(str(i + 1) for i in preselected)
    while True:
        raw = ask(question + " (numbers separated by spaces, '-' for none)", default or "-")
        if raw.strip() == "-":
            return []
        try:
            nums = [int(x) for x in raw.replace(",", " ").split()]
        except ValueError:
            say("  Type numbers like: 2 4 1")
            continue
        if all(1 <= n <= len(options) for n in nums) and len(set(nums)) == len(nums):
            return [n - 1 for n in nums]
        say(f"  Use each number from 1 to {len(options)} at most once.")


def pick_one(question, options, default=0):
    for i, label in enumerate(options, 1):
        say(f"  {i:2}. {label}")
    while True:
        raw = ask(question, str(default + 1))
        if raw.isdigit() and 1 <= int(raw) <= len(options):
            return int(raw) - 1
        say(f"  Type a number from 1 to {len(options)}.")


# ---------------------------------------------------------------------------------------------- talking to the TV

class TV:
    def __init__(self, host, dry):
        self.host, self.dry = host, dry
        self.env = dict(os.environ, TV_HOST=host)

    def sh(self, command, check=False):
        """One shell command on the TV through tools/tv.py; returns its output (empty in a dry run)."""
        if self.dry:
            say(f"  (dry run) tv: {command}")
            return ""
        r = subprocess.run([PY, "-I", os.path.join(ROOT, "tools", "tv.py"), command], cwd=ROOT, env=self.env,
                           capture_output=True, text=True, timeout=300)
        if check and r.returncode != 0:
            raise RuntimeError(f"TV command failed: {command}\n{r.stdout}{r.stderr}")
        return r.stdout

    def run(self, args, extra_env=None, check=True):
        """A repo script with TV_HOST set; output goes straight to the screen."""
        if self.dry:
            say(f"  (dry run) run: {' '.join(args)}" + (f"  env {extra_env}" if extra_env else ""))
            return 0, ""
        env = dict(self.env, **(extra_env or {}))
        r = subprocess.run(args, cwd=ROOT, env=env, capture_output=True, text=True, timeout=1800)
        out = r.stdout + r.stderr
        for line in out.splitlines():
            if not re.match(r"^chunk \d+/\d+", line):
                say("    " + line[:200])
        if check and r.returncode != 0:
            raise RuntimeError(f"{' '.join(args)} exited {r.returncode}")
        return r.returncode, out

    def packages(self, flag=""):
        return {l.split(":", 1)[1].strip() for l in self.sh(f"pm list packages {flag}").splitlines()
                if l.startswith("package:")}

    def focused(self):
        out = self.sh("dumpsys activity activities > /data/local/tmp/a.txt; "
                      "grep -m1 mFocusedApp /data/local/tmp/a.txt; rm -f /data/local/tmp/a.txt")
        m = re.search(r"u0 ([\w.]+)/", out)
        return m.group(1) if m else ""


def local_networks():
    out = subprocess.run(["ifconfig"], capture_output=True, text=True).stdout
    nets = set()
    for m in re.finditer(r"inet (\d+\.\d+\.\d+\.\d+) netmask (0x[0-9a-f]+)", out):
        ip, mask = m.group(1), int(m.group(2), 16)
        if ip.startswith("127.") or not ipaddress.ip_address(ip).is_private:
            continue
        prefix = max(bin(mask).count("1"), 22)   # never sweep more than a /22
        nets.add(ipaddress.ip_network(f"{ip}/{prefix}", strict=False))
    return sorted(nets, key=str)


def find_tvs():
    def open5555(ip):
        try:
            with socket.create_connection((str(ip), 5555), timeout=0.8):
                return str(ip)
        except OSError:
            return None
    hosts = [h for n in local_networks() for h in n.hosts()]
    with ThreadPoolExecutor(max_workers=128) as pool:
        return [h for h in pool.map(open5555, hosts) if h]


# ---------------------------------------------------------------------------------------------- the steps

def connect(args):
    heading(1, "Connect")
    say("On the TV: Settings > System > About > press Build 7 times, then Developer options > USB debugging on.")
    host = args.host
    if not host and not args.dry_run:
        say("Looking for TVs with network debugging on (port 5555)...")
        found = find_tvs()
        if not found:
            host = ask("None found. The TV's IP address")
        else:
            models = []
            for ip in found:
                out = TV(ip, False).sh("getprop ro.product.manufacturer; getprop ro.product.model")
                models.append(f"{ip}  {' '.join(out.split()) or '(did not answer)'}")
            host = found[pick_one("Which one", models)]
    host = host or "192.168.1.50"
    tv = TV(host, args.dry_run)
    say("If the TV asks 'Allow USB debugging?', tick Always allow and accept it.")
    props = {}
    for key in ("ro.product.manufacturer", "ro.product.model", "ro.product.device", "ro.build.version.sdk"):
        props[key] = tv.sh(f"getprop {key}").strip()
    if not args.dry_run and not props["ro.product.model"]:
        sys.exit(f"{host} does not answer over ADB. Check debugging is on and the prompt was accepted.")
    say(f"Connected: {props['ro.product.manufacturer']} {props['ro.product.model']} "
        f"(device {props['ro.product.device']}, SDK {props['ro.build.version.sdk']})")
    if not args.dry_run and int(props["ro.build.version.sdk"] or 0) < 26:
        say("This TV is below Android 8 (SDK 26): the launcher cannot be installed, only the debloat.")
    slug = re.sub(r"[^a-z0-9]+", "-", f"{props['ro.product.model']}-{props['ro.product.device']}".lower()).strip("-")
    slug = slug or "tv"
    backup = os.path.join(ROOT, "backup", f"{slug}-{datetime.date.today():%Y%m%d}")
    if not args.dry_run:
        os.makedirs(backup, exist_ok=True)
        for name, cmd in [("packages-all", "pm list packages -f"), ("packages-disabled", "pm list packages -d"),
                          ("packages-thirdparty", "pm list packages -3"), ("getprop", "getprop"),
                          ("settings-global", "settings list global"), ("settings-secure", "settings list secure"),
                          ("settings-system", "settings list system"),
                          ("home", "cmd package resolve-activity --brief -c android.intent.category.HOME "
                                   "-a android.intent.action.MAIN")]:
            with open(os.path.join(backup, name + ".txt"), "w") as f:
                f.write(tv.sh(cmd))
    say(f"Backup: {os.path.relpath(backup, ROOT)}/ (git-ignored)")
    return tv, props, slug


def matching_example(props):
    device, model = props.get("ro.product.device", ""), props.get("ro.product.model", "").lower()
    if not device:
        return None
    for d in sorted(os.listdir(os.path.join(ROOT, "examples"))):
        f = os.path.join(ROOT, "examples", d, "debloat.txt")
        if not os.path.isfile(f):
            continue
        head = "".join(open(f, errors="replace").readlines()[:3])
        if re.search(rf"\bdevice {re.escape(device)}\b", head, re.I) or (model and model in head.lower()):
            return f
    return None


def ask_debloat(tv, props):
    heading(2, "Debloat")
    if not yes("Switch off the TV's bloat and telemetry (disabled, never uninstalled; undo with tools/restore.sh)?"):
        return None
    installed = tv.packages() if not tv.dry else set(BASE_LIST) | {p for _, ps, _ in OPTIONAL for p in ps}
    example = matching_example(props)
    base = list(BASE_LIST)
    if example and yes(f"The repo has a tested list for this model ({os.path.relpath(example, ROOT)}). Use it too?"):
        base += [l.split("#")[0].strip() for l in open(example) if l.strip() and not l.lstrip().startswith("#")]
    base = [p for p in dict.fromkeys(base) if p in installed and p not in STOCK_LAUNCHERS + [SETUP_WIZARD]]
    present = [(label, [p for p in pkgs if p in installed], keep) for label, pkgs, keep in OPTIONAL]
    present = [x for x in present if x[1]]
    say("Which of these do you use? Ticked ones stay on, the rest are switched off.")
    keep = set(pick_many("Keep", [label for label, _, _ in present], [i for i, x in enumerate(present) if x[2]]))
    off = [p for i, (_, pkgs, _) in enumerate(present) if i not in keep for p in pkgs]
    off = [p for p in off if p not in base]
    say(f"{len(base)} packages from the list, {len(off)} from your choices.")
    return {"base": base, "choices": off}


def geocode(city):
    url = "https://geocoding-api.open-meteo.com/v1/search?" + urllib.parse.urlencode({"name": city, "count": 5})
    with urllib.request.urlopen(url, timeout=15) as r:
        return json.load(r).get("results") or []


def ask_launcher(tv):
    heading(3, "Custom launcher")
    if not yes("Replace the stock Home screen with the custom launcher?"):
        return None
    out = tv.sh("cmd package query-activities --brief -a android.intent.action.MAIN "
                "-c android.intent.category.LEANBACK_LAUNCHER")
    apps = sorted({l.strip().split("/")[0] for l in out.splitlines() if "/" in l and not l.startswith(" ")}
                  - {LAUNCHER_PKG}) or (["com.example.app.one", "com.example.app.two"] if tv.dry else [])
    say("Dock: the apps in the row at the bottom, in order (4 to 7; the rest go in the grid below).")
    dock = [apps[i] for i in pick_many("Dock apps, in order", apps)] if apps else []
    if dock and len(dock) > 7:
        dock = dock[:7]
        say("  Kept the first 7.")
    cfg = {"dock": dock, "columns": max(4, len(dock)), "lat": "", "lon": "", "bing": True, "live_tv": ""}
    city = ask("City for the weather line (empty for none)")
    while city:
        try:
            results = [] if tv.dry else geocode(city)
        except OSError as e:
            say(f"  Could not look it up ({e}).")
            results = []
        if tv.dry:
            cfg["lat"], cfg["lon"] = "0.00", "0.00"
            break
        if not results:
            city = ask("No match. Another spelling (empty to skip)")
            continue
        labels = [", ".join(x for x in (r.get("name"), r.get("admin1"), r.get("country")) if x) for r in results]
        r = results[pick_one("Which one", labels)]
        # Two decimals (about 1 km) is plenty for the weather.
        cfg["lat"], cfg["lon"] = f"{r['latitude']:.2f}", f"{r['longitude']:.2f}"
        break
    cfg["bing"] = yes("Rotate Bing's daily photos as the wallpaper?")
    installed = tv.packages() if not tv.dry else set()
    live = [p for p in LIVE_TV_CANDIDATES if p in installed]
    if live:
        cfg["live_tv"] = live[pick_one("Live TV app (for the Live TV tile and Inputs)", live + ["none"])]
        if cfg["live_tv"] == "none":
            cfg["live_tv"] = ""
    return cfg


def ask_homeassistant():
    heading(5, "Home Assistant power card")
    if not yes("Show a Home Assistant breaker box card on Home (needs Home Assistant with SonoffLAN or similar)?",
               False):
        return None
    url = ask("Home Assistant address", "http://homeassistant.local:8123").rstrip("/")
    token = getpass.getpass("Long-lived access token (input hidden): ").strip()
    try:
        req = urllib.request.Request(url + "/api/states", headers={"Authorization": "Bearer " + token})
        with urllib.request.urlopen(req, timeout=15) as r:
            states = json.load(r)
    except Exception as e:
        say(f"  Could not read Home Assistant ({e}); skipping the power card.")
        return None
    ids = {s["entity_id"]: s for s in states}
    breakers = sorted(i for i in ids if i.startswith("switch.") and "sensor." + i[7:] + "_power" in ids)
    if not breakers:
        say("  No switch with a matching _power sensor found; skipping the power card.")
        return None
    names = [ids[b].get("attributes", {}).get("friendly_name", b) for b in breakers]
    say("Mains: breakers that measure a whole supply; their reading becomes the total. None is fine.")
    mains = [breakers[i] for i in pick_many("Mains breakers", names)]
    return {"url": url, "token": token, "mains": mains}


# ---------------------------------------------------------------------------------------------- doing it

def write_list(path, header, packages):
    with open(path, "w") as f:
        f.write("".join(f"# {h}\n" for h in header) + "\n" + "\n".join(packages) + "\n")


def apply_debloat(tv, plan, slug, tmp):
    say()
    say("-- Debloat")
    # The lists go to work/ (git-ignored) so restore.sh can undo them later; a dry run keeps them in the temp folder.
    work = tmp if tv.dry else os.path.join(ROOT, "work")
    os.makedirs(work, exist_ok=True)
    full = os.path.join(work, f"{slug}-debloat.txt")
    write_list(full, [f"{slug}: written by tools/setup_tv.py on {datetime.date.today()}",
                      f"Undo: TV_HOST=<tv ip> tools/restore.sh {os.path.relpath(full, ROOT)}"],
               plan["base"] + plan["choices"])
    everything = plan["base"] + plan["choices"]
    for n, start in enumerate(range(0, len(everything), 4), 1):
        batch = everything[start:start + 4]
        path = os.path.join(work, f"{slug}-batch{n}.txt")
        write_list(path, [f"batch {n}"], batch)
        say(f"  batch {n}: {' '.join(batch)}")
        tv.run([os.path.join(ROOT, "tools", "disable.sh"), path])
        if not tv.dry and not tv.focused():
            raise RuntimeError("Nothing is in front after that batch: stopping. Undo it with tools/restore.sh "
                               f"{os.path.relpath(path, ROOT)}")
    say(f"  Full list (for restore.sh): {os.path.relpath(full, ROOT)}")


def find_jdk17():
    candidates = []
    try:
        brew = subprocess.run(["brew", "--prefix", "openjdk@17"], capture_output=True, text=True).stdout.strip()
        candidates.append(os.path.join(brew, "libexec", "openjdk.jdk", "Contents", "Home"))
    except OSError:
        pass
    candidates.append(os.environ.get("JAVA_HOME", ""))
    for c in candidates:
        if c and os.path.isfile(os.path.join(c, "bin", "java")):
            v = subprocess.run([os.path.join(c, "bin", "java"), "-version"], capture_output=True, text=True).stderr
            if re.search(r'version "17', v):
                return c
    return None


def gradle(project, tasks, props=()):
    jdk = find_jdk17()
    if not jdk:
        raise RuntimeError("JDK 17 not found (brew install openjdk@17), or use tools/docker-build.sh.")
    env = dict(os.environ, JAVA_HOME=jdk,
               ANDROID_HOME=os.environ.get("ANDROID_HOME", os.path.expanduser("~/Library/Android/sdk")))
    cmd = ["./gradlew", "--no-daemon", "-q", *[f"-P{p}" for p in props], *tasks]
    say(f"  building {os.path.relpath(project, ROOT)} ...")
    r = subprocess.run(cmd, cwd=project, env=env, capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("Build failed:\n" + (r.stdout + r.stderr)[-3000:])


def xml_escape(s):
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def write_settings(folder, cfg, top_power, home_helper):
    os.makedirs(os.path.join(folder, "values"), exist_ok=True)
    items = "".join(f"        <item>{xml_escape(p)}</item>\n" for p in cfg["dock"])
    with open(os.path.join(folder, "values", "device.xml"), "w") as f:
        f.write(f"""<?xml version="1.0" encoding="utf-8"?>
<!-- Written by tools/setup_tv.py for one build, then deleted. -->
<resources>
    <string-array name="dock_apps">
{items}    </string-array>
    <integer name="columns">{cfg['columns']}</integer>
    <string name="latitude" translatable="false">{cfg['lat']}</string>
    <string name="longitude" translatable="false">{cfg['lon']}</string>
    <bool name="top_weather">{'true' if cfg['lat'] else 'false'}</bool>
    <bool name="bing_wallpapers">{'true' if cfg['bing'] else 'false'}</bool>
    <string name="live_tv_package" translatable="false">{xml_escape(cfg['live_tv'])}</string>
    <bool name="top_power">{'true' if top_power else 'false'}</bool>
    <bool name="home_long_press_home">{'true' if home_helper else 'false'}</bool>
</resources>
""")


def wifi_owned_by_wizard(tv):
    """Saved networks the setup wizard created, and the one in use: (wizard network ids, current id)."""
    out = tv.sh("dumpsys wifi > /data/local/tmp/w.txt; grep -E '^ *ID: [0-9]+ |cname=' /data/local/tmp/w.txt; "
                "echo CUR; grep -m1 -oE 'Net ID: -?[0-9]+' /data/local/tmp/w.txt; rm -f /data/local/tmp/w.txt")
    ids, cur, last = set(), None, None
    for line in out.splitlines():
        if line.startswith("CUR"):
            continue
        m = re.search(r"ID: (\d+) ", line)
        if m:
            last = m.group(1)
        if SETUP_WIZARD in line and last is not None:
            ids.add(last)
        m = re.search(r"Net ID: (-?\d+)", line)
        if m:
            cur = m.group(1)
    return ids, cur


def install_launcher(tv, cfg, top_power, home_helper, tmp):
    say()
    say("-- Launcher")
    settings = os.path.join(tmp, "launcher-res")
    write_settings(settings, cfg, top_power, home_helper)
    if not tv.dry:
        gradle(os.path.join(ROOT, "launcher"), ["assembleRelease"], [f"deviceRes={settings}"])
    env = {"SKIP_BUILD": "1"}
    if home_helper:
        env["HOME_KEY_SERVICE"] = "1"
    code, out = tv.run([os.path.join(ROOT, "launcher", "build-and-install.sh")], env, check=False)
    if code != 0 and "RecoveryActivity" in out and SETUP_WIZARD in out:
        say("  The Google TV setup wizard claims Home. It has to be switched off.")
        wizard_nets, current = wifi_owned_by_wizard(tv)
        if current in wizard_nets:
            raise RuntimeError("The Wi-Fi network in use belongs to the setup wizard: switching it off would take "
                               "the TV off Wi-Fi. On the TV, forget that network and join it again, then rerun.")
        if wizard_nets:
            if not yes(f"  The wizard also owns {len(wizard_nets)} other saved network(s) (not the one in use). "
                       "Forget them so it can be switched off?"):
                raise RuntimeError("Left the setup wizard on; the stock Home stays.")
            for n in sorted(wizard_nets):
                tv.sh(f"cmd wifi forget-network {n}")
        os.makedirs(os.path.join(ROOT, "work"), exist_ok=True)
        path = os.path.join(ROOT, "work", "setupwraith.txt")
        write_list(path, ["the Google TV setup wizard"], [SETUP_WIZARD])
        tv.run([os.path.join(ROOT, "tools", "disable.sh"), path])
        code, out = tv.run([os.path.join(ROOT, "launcher", "build-and-install.sh")], env, check=False)
    if code != 0:
        raise RuntimeError("The launcher did not take over Home; the script put the stock one back.")


def install_weather(tv, tmp):
    say()
    say("-- Weather app")
    project = os.path.join(ROOT, "addons", "weather")
    if not tv.dry:
        gradle(project, ["assembleRelease"])
    apk = os.path.join(project, "app", "build", "outputs", "apk", "release", "app-release.apk")
    tv.run([PY, "-I", os.path.join(ROOT, "tools", "b64push.py"), apk, "/data/local/tmp/weather.apk"])
    out = tv.sh("pm install -r /data/local/tmp/weather.apk; rm -f /data/local/tmp/weather.apk")
    if not tv.dry and "Success" not in out:
        raise RuntimeError("The Weather app did not install: " + out.strip())
    say("  Installed. OK on the weather line opens it; it asks for its city once.")


def push_homeassistant(tv, ha, tmp):
    say()
    say("-- Home Assistant settings")
    path = os.path.join(tmp, "home-assistant.json")
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump({"url": ha["url"], "token": ha["token"], "mains": ha["mains"]}, f)
    tv.run([os.path.join(ROOT, "launcher", "ha-power.sh"), path])


def home_button(tv, launcher_cfg, top_power, tmp):
    heading(6, "Home button")
    if tv.dry:
        say("  (dry run) would ask you to press Home from inside an app")
        return []
    tv.sh("am start -a android.settings.SETTINGS >/dev/null 2>&1")
    input("Settings is open on the TV. Press the remote's Home button once, then press Enter here.")
    time.sleep(2)
    if tv.focused() == LAUNCHER_PKG:
        say("  Home works.")
        return []
    say("  Home did not come up: on this box the button only worked through the stock launcher.")
    choice = pick_one("Fix it how", [
        "The launcher's Home key helper (Home works; held volume then steps once per press)",
        "A remote remapper app I already use: I'll map Home to the app 'Home' myself",
        "Leave it",
    ])
    if choice == 0:
        install_launcher(tv, launcher_cfg, top_power, True, tmp)
        return []
    if choice == 1:
        return ["In your remapper app, map the remote's Home button to open the app called 'Home'."]
    return ["The remote's Home button does nothing; Back still returns to Home."]


def finish(tv, notes, had_launcher):
    heading(7, "Finish")
    if not tv.dry:
        disabled = tv.packages("-d")
        tv.sh("sync")
        say("  Waiting 15 s so Android writes the package state, then rebooting once...")
        time.sleep(15)
        tv.run([PY, "-I", os.path.join(ROOT, "tools", "tv.py"), "--reboot"], check=False)
        time.sleep(30)
        for _ in range(60):
            try:
                if tv.sh("getprop sys.boot_completed").strip() == "1":
                    break
            except Exception:
                pass
            time.sleep(5)
        time.sleep(20)
        back = disabled - tv.packages("-d")
        say("  After the reboot: " + ("nothing came back on." if not back else f"re-enabled by the firmware: {back}"))
        if had_launcher:
            say("  Home in front: " + (tv.focused() or "?"))
        tv.sh("settings put global adb_wifi_enabled 0; settings put global adb_enabled 0")
        time.sleep(5)
    tv.run([PY, "-I", os.path.join(ROOT, "tools", "adb-closed.py"), tv.host], check=False)
    say()
    say("Left for you on the TV:")
    for n in notes + ["Developer options > Revoke USB debugging authorizations."]:
        say(f"  - {n}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", help="the TV's IP address (otherwise the network is searched)")
    ap.add_argument("--dry-run", action="store_true", help="ask the questions, change nothing")
    args = ap.parse_args()

    tv, props, slug = connect(args)
    debloat = ask_debloat(tv, props)
    launcher = ask_launcher(tv)
    heading(4, "Weather app")
    weather = yes("Install the Weather app (OK on the weather line opens it)?", bool(launcher and launcher["lat"]))
    ha = ask_homeassistant() if launcher else None

    say()
    chosen = [x for x, on in [("debloat", debloat), ("launcher", launcher), ("weather app", weather),
                              ("power card", ha)] if on]
    say("Ready: " + (", ".join(chosen) or "nothing to do"))
    if not chosen:
        return
    if not yes("Go ahead?"):
        return
    tmp = tempfile.mkdtemp(prefix="setup-tv-")
    notes = []
    try:
        if debloat:
            apply_debloat(tv, debloat, slug, tmp)
        if launcher:
            install_launcher(tv, launcher, bool(ha), False, tmp)
        if weather:
            install_weather(tv, tmp)
            notes.append("Open the Weather app once and pick its city.")
        if ha:
            push_homeassistant(tv, ha, tmp)
        if launcher:
            notes += home_button(tv, launcher, bool(ha), tmp)
        finish(tv, notes, bool(launcher))
    finally:
        # The temporary settings and the Home Assistant token never outlive the run.
        shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        say("\nStopped.")
        sys.exit(1)
    except RuntimeError as e:
        say(f"\nStopped: {e}")
        sys.exit(1)
