"""Runs the app on an emulator against the real Mainsail and a mock printer, before a release.

Installed apps update themselves to each release, so one that can't start, connect or update
would be stuck. Usage: run.py <apk> <apk with a lower build number> <unpacked mainsail.zip> <output folder>
"""
import json
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

import mock_printer

APK, OLD_APK, MAINSAIL, OUT = sys.argv[1], sys.argv[2], pathlib.Path(sys.argv[3]), pathlib.Path(sys.argv[4])
PKG = "io.github.deoken.mainsailview"
DATA = f"/data/data/{PKG}"
PORT = 8123
MOCK, DEAD = f"10.0.2.2:{PORT}", "10.0.2.2:9"
PRINTERS = [{"id": "dead", "name": "Dead", "url": DEAD}, {"id": "mock", "name": "Mock", "url": MOCK}]
# Shown in an embedded player, like camera-streamer's /webcam/webrtc page (see mock_printer).
WEBCAM = {"name": "cam", "uid": "1", "enabled": True, "service": "iframe", "location": "printer",
          "stream_url": "/webcam/webrtc", "snapshot_url": "", "target_fps": 15, "target_fps_idle": 5,
          "aspect_ratio": "16:9", "flip_horizontal": False, "flip_vertical": False, "rotation": 0,
          "icon": "mdiWebcam", "extra_data": {}, "source": "database"}


def adb(*args, timeout=60):
    return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=timeout).stdout


def sh(command, timeout=60):
    return adb("shell", command, timeout=timeout)


def log():
    return sh(f"cat {DATA}/files/connection.log")


def pid():
    return sh(f"pidof {PKG}").strip()


def step(name):
    print(f"\n=== {name}", flush=True)


def check(what, ok):
    if ok:
        print(f"ok: {what}", flush=True)
        return
    screenshot("failed")
    print(f"\nFAILED: {what}\n--- on screen\n{sorted(ui())}\n--- connection log\n{log()}\n--- crashes\n{adb('logcat', '-b', 'crash', '-d')[-6000:]}", flush=True)
    sys.exit(1)


def wait_for(what, condition, seconds):
    end = time.time() + seconds
    while time.time() < end:
        if condition():
            return check(what, True)
        time.sleep(1)
    check(f"{what} (waited {seconds} s)", False)


def screenshot(name):
    OUT.mkdir(exist_ok=True)
    with open(OUT / f"{name}.png", "wb") as f:
        f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout)


def ui():
    """Text and descriptions on screen, with where to tap them."""
    sh("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml")
    try:
        nodes = ET.fromstring(sh("cat /sdcard/ui.xml")).iter("node")
    except ET.ParseError:
        return {}
    found = {}
    for n in nodes:
        a, b, c, d = map(int, re.findall(r"\d+", n.get("bounds")))
        for label in (n.get("text"), n.get("content-desc")):
            if label:
                found.setdefault(label, ((a + c) // 2, (b + d) // 2))
    return found


def tap(label):
    wait_for(f'"{label}" is on screen', lambda: label in ui(), 20)
    x, y = ui()[label]
    sh(f"input tap {x} {y}")
    time.sleep(1)


def restart_with(**prefs):
    """Restarts the app with these settings and an empty log."""
    prefs = {"asked_battery_exemption": True, "asked_notification_permission": True, "auto_update": False,
             "printers": json.dumps(PRINTERS), **prefs}
    lines = "".join(
        f'<boolean name="{k}" value="{str(v).lower()}" />' if isinstance(v, bool) else f'<string name="{k}">{escape(v)}</string>'
        for k, v in prefs.items()
    )
    pathlib.Path("prefs.xml").write_text(f"<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>{lines}</map>")
    sh(f"am force-stop {PKG}")
    adb("push", "prefs.xml", "/data/local/tmp/prefs.xml")
    target = f"{DATA}/shared_prefs/{PKG}_preferences.xml"
    sh(f"mkdir -p {DATA}/shared_prefs && cp /data/local/tmp/prefs.xml {target} && rm -f {DATA}/files/connection.log && "
       f"chown -R $(stat -c %u:%g {DATA}) {DATA}/shared_prefs && restorecon -R {DATA}/shared_prefs")
    open_app()


def open_app(printer=None):
    sh(f"am start -n {PKG}/.MainActivity" + (f" --es {PKG}.PRINTER_ID {printer}" if printer else ""))


def home():
    sh("input keyevent KEYCODE_HOME")


mock_printer.start(MAINSAIL, PORT)
adb("root")
time.sleep(3)
adb("wait-for-device")
sh("settings put system accelerometer_rotation 0; settings put system user_rotation 0")

step("Starts on a clean install")
print(adb("install", "-r", APK, timeout=180))
open_app()
time.sleep(8)
check("the app is running", pid())
check("it didn't crash", "CRASH" not in log())
screenshot("1-first-start")

step("Leaving an offline printer stays on the new one")
mock_printer.state["page_delay"] = 4  # longer than the 3 s between retries
restart_with(selected_printer_id="dead", kill_minutes="1")
wait_for("the offline printer is retried", lambda: f"retrying: {DEAD}" in log(), 40)
open_app("mock")
wait_for("Mainsail connected", lambda: "Connected to the printer (Mainsail" in log(), 60)
mock_printer.state["page_delay"] = 0
time.sleep(12)
check("the page is still the new printer's", f"Loading http://{DEAD}" not in log().split("Connected to the printer")[1])
screenshot("2-connected")
wait_for("the tabs show what each printer does", lambda: {"Dead, offline", "Mock, idle"} <= ui().keys(), 40)

step("Stays connected and open in the background while printing")
mock_printer.state["print"] = "printing"
wait_for("the tab shows it's printing", lambda: "Mock, printing" in ui(), 40)
screenshot("3-printing")
connections = mock_printer.state["connections"]
home()
time.sleep(105)
check("the close timer waited for the print", "Staying open past the close timer" in log() and pid())
open_app()
time.sleep(5)
check("the connection was never replaced", mock_printer.state["connections"] == connections)
check("it didn't reload", log().count("Connected to the printer") == 1)
screenshot("4-back")

step("Settings")
sh(f"am start -n {PKG}/.SettingsActivity")
time.sleep(2)
screenshot("5-settings")
labels = ui()
if "Drag to reorder" in labels:
    x, y = labels["Drag to reorder"]
    distance = labels["Mock"][1] - labels["Dead"][1]
    sh(f"input draganddrop {x} {y} {x} {y + distance + distance // 3} 1500")
    time.sleep(2)
order = sh(f"cat {DATA}/shared_prefs/{PKG}_preferences.xml")
check("dragging reorders the printers", 0 < order.find("Mock") < order.find("Dead"))
tap("Add printer")
tap("Address")
sh(f"input text {MOCK}")
sh("settings put system user_rotation 1")
time.sleep(4)
check("turning the phone keeps the dialog and its text", MOCK in ui() and "Cancel" in ui())
sh("settings put system user_rotation 0")
time.sleep(4)
tap("Test connection")
wait_for("the test finds the printer", lambda: any(t.startswith("Connected. Klipper: ready") for t in ui()), 15)
screenshot("6-add-printer")
tap("Cancel")

step("Closes itself once the print is done")
mock_printer.state["print"] = "complete"
home()
wait_for("the app closed", lambda: not pid(), 150)
check("because of the timer", "Closed: close timer" in log())

step("Cover screen and split-screen on a foldable")
restart_with(selected_printer_id="mock", fold_seen=True)  # a foldable, whose fold isn't in the window
wait_for("no fold: the cover screen", lambda: "On the cover screen" in log(), 20)
sh("settings put global enable_freeform_support 1; settings put global force_resizable_activities 1")
sh(f"am force-stop {PKG}")
sh(f"am start --windowingMode 6 -n {PKG}/.MainActivity")  # multi-window; like split-screen, not told about the fold
wait_for("a shared window: the main screen", lambda: "On the main screen, in split-screen" in log(), 20)
screenshot("7-multi-window")

step("Reloads a webcam that shows no picture")
mock_printer.state.update(webcams=[WEBCAM], cam_works=False, cam_loads=0)
restart_with(selected_printer_id="mock")
wait_for("the webcam is reloaded", lambda: "Webcam had no picture" in log(), 60)
check("its page was loaded again", mock_printer.state["cam_loads"] >= 2)
mock_printer.state["cam_works"] = True
wait_for("it shows a picture after the next reload", lambda: "Webcam is showing a picture again" in log(), 60)
screenshot("8-webcam")
mock_printer.state["webcams"] = []

step("Updates itself")
release = subprocess.run(["gh", "api", "repos/{owner}/{repo}/releases/latest", "--jq", ".tag_name"], capture_output=True, text=True)
if release.returncode != 0:
    print("skipped: nothing released yet")
else:
    latest = release.stdout.strip().removeprefix("v")
    adb("uninstall", PKG)
    print(adb("install", OLD_APK, timeout=180))
    sh(f"appops set {PKG} REQUEST_INSTALL_PACKAGES allow")
    restart_with(auto_update=True, kill_minutes="1", selected_printer_id="mock")
    wait_for(f"release {latest} is downloaded", lambda: f"Downloaded update {latest}" in log(), 90)
    home()
    wait_for(f"{latest} is installed after closing", lambda: f"versionName={latest}" in sh(f"dumpsys package {PKG}"), 150)
    open_app()
    time.sleep(8)
    check("the updated app starts", pid())
    print(log())

print("\nAll good.")
