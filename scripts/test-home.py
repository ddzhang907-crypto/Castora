"""Smoke-test the installed Castora debug home on an explicitly selected Android device."""
import argparse
import re
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "app.castora.receiver.debug"
LABELS = {
    "guide": ("Casting guide", "投屏指南"),
    "settings": ("Settings", "设置"),
    "back": ("Back", "返回"),
    "step": ("Check receiver support", "确认接收能力"),
    "version": ("Castora version", "映界版本"),
    "system": ("Network settings", "网络设置"),
    "dlna": ("Enable DLNA receiving", "Turn off DLNA receiving", "开启 DLNA 接收", "关闭 DLNA 接收"),
    "airplay": ("Enable AirPlay video links", "Turn off AirPlay video links", "开启 AirPlay 视频链接接收", "关闭 AirPlay 视频链接接收"),
    "ready": ("Ready to receive", "等待投屏"),
    "unavailable": ("Not accepting sessions", "暂不接受投屏"),
    "offline": ("Network offline", "网络已断开"),
}


def run(serial, output):
    def adb(*args):
        result = subprocess.run(["adb", "-s", serial, *args], capture_output=True, timeout=35)
        if result.returncode:
            details = (result.stderr or result.stdout).decode("utf-8", "replace").strip()
            raise RuntimeError(f"ADB {args[0]} failed on {serial}: {details}")
        return result.stdout

    def shell(*args):
        return adb("shell", *args).decode("utf-8", "replace").strip()

    remote = "/data/local/tmp/castora-home-" + uuid.uuid4().hex + ".xml"

    def snapshot(expected):
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            shell("uiautomator", "dump", remote)
            try:
                nodes = ET.fromstring(adb("exec-out", "cat", remote))
            except ET.ParseError:
                continue
            if any(n.get("text") in LABELS[expected] and n.get("package") == PACKAGE for n in nodes.iter("node")):
                return nodes
        raise AssertionError(f"Did not reach {expected} in Castora")

    def button(tree, key):
        for n in tree.iter("node"):
            if n.get("package") == PACKAGE and n.get("clickable") == "true":
                if any(c.get("text") in LABELS[key] for c in n.iter("node")):
                    return n
        raise AssertionError(f"Missing actionable {key}")

    def capture(name):
        if output:
            output.mkdir(parents=True, exist_ok=True)
            data = adb("exec-out", "screencap", "-p")
            if not data.startswith(b"\x89PNG\r\n\x1a\n"):
                raise AssertionError("Invalid ADB screenshot")
            (output / (name + ".png")).write_bytes(data)

    def activate(key, tree):
        action = button(tree, key)
        if tv:
            assert action.get("focused") == "true", f"Missing TV focus on {key}"
            shell("input", "keyevent", "KEYCODE_DPAD_CENTER")
        else:
            left, top, right, bottom = map(int, re.findall(r"\d+", action.get("bounds")))
            shell("input", "tap", str((left + right) // 2), str((top + bottom) // 2))

    def has_label(tree, key):
        return any(n.get("package") == PACKAGE and n.get("text") in LABELS[key] for n in tree.iter("node"))

    def reach_version(tree):
        for _ in range(5):
            if has_label(tree, "version"):
                return
            if tv:
                shell("input", "keyevent", "KEYCODE_DPAD_DOWN")
            else:
                body = next(n for n in tree.iter("node") if n.get("scrollable") == "true")
                left, top, right, bottom = map(int, re.findall(r"\d+", body.get("bounds")))
                x, margin = (left + right) // 2, (bottom - top) // 6
                shell("input", "swipe", str(x), str(bottom - margin), str(x), str(top + margin), "350")
            tree = snapshot("system")
        assert has_label(tree, "version"), "Device version unreachable in settings"

    tv = "feature:android.software.leanback" in shell("pm", "list", "features").splitlines()
    category = "android.intent.category." + ("LEANBACK_LAUNCHER" if tv else "LAUNCHER")
    try:
        shell("input", "keyevent", "KEYCODE_WAKEUP")
        resolved = shell("cmd", "package", "resolve-activity", "--brief", "-a", "android.intent.action.MAIN",
                         "-c", category, "-p", PACKAGE).splitlines()[-1]
        assert resolved.startswith(PACKAGE + "/"), "Launcher entry missing"
        launch = shell("am", "start", "-S", "-W", "-a", "android.intent.action.MAIN", "-c", category, "-n", resolved)
        assert "Status: ok" in launch, launch
        home = snapshot("settings")
        text = {n.get("text") for n in home.iter("node")}
        assert text.intersection(LABELS["unavailable"] + LABELS["offline"] + LABELS["ready"]), "No truthful home state"
        if not tv:
            # Enter touch mode at the non-interactive brand. KEYCODE_WAKEUP may leave keyboard focus visible.
            brand = next(n for n in home.iter("node") if "Castora" in n.get("content-desc", ""))
            x1, y1, x2, y2 = map(int, re.findall(r"\d+", brand.get("bounds")))
            shell("input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
            time.sleep(.3)
        capture("home")
        inline = bool(text.intersection(LABELS["step"]))
        if not inline:
            activate("guide", home)
            guide = snapshot("step")
            capture("guide")
            activate("back", guide)
            home = snapshot("settings")
        if tv:
            assert button(home, "guide").get("focused") == "true", "Guide origin lost"
            shell("input", "keyevent", "KEYCODE_DPAD_RIGHT")
            home = snapshot("settings")
            capture("settings-focus")
        activate("settings", home)
        settings = snapshot("system")
        button(settings, "system")
        capture("settings")
        button(settings, "dlna")
        button(settings, "airplay")
        if tv:
            assert button(settings, "back").get("focused") == "true", "Missing dialog focus"
            for key in ("airplay", "dlna"):
                for _ in range(4):
                    if button(settings, key).get("focused") == "true":
                        break
                    shell("input", "keyevent", "KEYCODE_DPAD_UP")
                    settings = snapshot(key)
                assert button(settings, key).get("focused") == "true", f"Unreachable {key} toggle"
        reach_version(settings)
        shell("input", "keyevent", "KEYCODE_BACK")
        home = snapshot("settings")
        if tv:
            assert button(home, "settings").get("focused") == "true", "Settings origin lost"
            shell("input", "keyevent", "KEYCODE_DPAD_LEFT")
            assert button(snapshot("guide"), "guide").get("focused") == "true"
        print(f"PASS API {shell('getprop', 'ro.build.version.sdk')}, {shell('wm','size')}, "
              f"{'TV remote' if tv else 'touch'}, {'inline guide' if inline else 'guide panel'}, settings and back")
    finally:
        try:
            shell("rm", "-f", remote)
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            print(f"Temporary hierarchy cleanup: {error}", file=sys.stderr)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--screenshots", type=Path)
    opts = parser.parse_args()
    run(opts.serial, opts.screenshots)
