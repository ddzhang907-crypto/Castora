"""Exercise the installed Castora UI through its public launcher, accessibility tree and input devices."""

import argparse
from pathlib import Path
import re
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET
from media_fixture import restore_legacy_selection

PACKAGE = "app.castora.receiver.debug"
RES = Path(__file__).resolve().parents[1] / "app/src/main/res"


def run(serial, output, exercise_switch=False):
    labels = {}
    for locale in ("values", "values-zh-rCN"):
        for catalog in ("strings", "experience"):
            for entry in ET.parse(RES / locale / (catalog + ".xml")).getroot():
                labels.setdefault(entry.get("name"), set()).add(entry.text or "")

    def adb(*args):
        return subprocess.run(
            ["adb", "-s", serial, *args], check=True, timeout=35, capture_output=True
        ).stdout

    def shell(*args):
        return adb("shell", *args).decode("utf-8", "replace").strip()

    def key(value):
        shell("input", "keyevent", str(value))

    tv = (
        "feature:android.software.leanback"
        in shell("pm", "list", "features").splitlines()
    )
    remote = "/data/local/tmp/castora-home-" + uuid.uuid4().hex + ".xml"

    def tree():
        result = shell("uiautomator", "dump", remote)
        assert remote in result, result
        return ET.fromstring(adb("exec-out", "cat", remote))

    def center(node):
        l, t, r, b = map(int, re.findall(r"\d+", node.get("bounds")))
        return (l + r) // 2, (t + b) // 2

    def words(node):
        return {
            v
            for n in node.iter("node")
            for v in (n.get("text"), n.get("content-desc"))
            if v
        }

    def button(view, targets):
        return next(
            (
                n
                for n in view.iter("node")
                if n.get("package") == PACKAGE
                and n.get("clickable") == "true"
                and words(n).intersection(targets)
            ),
            None,
        )

    def capture(name):
        if output:
            output.mkdir(exist_ok=True, parents=True)
            png = adb("exec-out", "screencap", "-p")
            assert png.startswith(b"\x89PNG\r\n\x1a\n")
            (output / (name + ".png")).write_bytes(png)

    def activate(targets, remote_input=False):
        visited = set()
        last_target = None
        for attempt in range(10):
            view = tree()
            node = button(view, targets)
            if node is None and not tv:
                scroll = next(
                    (n for n in view.iter("node") if n.get("scrollable") == "true"),
                    None,
                )
                assert scroll is not None, (targets, words(view))
                x, y = center(scroll)
                _, top, _, bottom = map(int, re.findall(r"\d+", scroll.get("bounds")))
                delta = (bottom - top) // 3
                if attempt >= 3:
                    delta = -delta
                shell(
                    "input",
                    "swipe",
                    str(x),
                    str(y + delta),
                    str(x),
                    str(y - delta),
                    "300",
                )
                continue
            assert node is not None, (targets, words(view))
            if not remote_input:
                # The system settings activity can return in a different orientation.
                geometry = (view.get("rotation"), node.get("bounds"))
                if last_target != geometry:
                    last_target = geometry
                    continue
                x, y = center(node)
                shell("input", "tap", str(x), str(y))
                return
            focus = next(
                (n for n in view.iter("node") if n.get("focused") == "true"), None
            )
            assert focus is not None, "TV focus missing"
            if focus.get("bounds") == node.get("bounds") or focus in node.iter("node"):
                key(23)
                return
            x, y = center(focus)
            tx, ty = center(node)
            dx, dy = tx - x, ty - y
            horizontal, vertical = (22 if dx > 0 else 21), (20 if dy > 0 else 19)
            choices = (
                [horizontal, vertical] if abs(dx) > abs(dy) else [vertical, horizontal]
            )
            move = next((k for k in choices if (x, y, k) not in visited), None)
            assert move is not None, ("D-pad cannot reach", targets, words(focus))
            visited.add((x, y, move))
            key(move)
        raise AssertionError(("Unreachable", targets))

    def expect(label, *, clickable=False):
        end = time.monotonic() + 18
        while time.monotonic() < end:
            view = tree()
            present = (
                button(view, labels[label]) is not None
                if clickable else bool(words(view).intersection(labels[label]))
            )
            if present:
                return view
        raise AssertionError(("Missing", label, words(view)))

    def act(label, remote_input=False):
        activate(labels[label], remote_input)

    def brand_bounds(view):
        return next(
            n.get("bounds") for n in view.iter("node")
            if n.get("package") == PACKAGE and n.get("content-desc") == "Castora 映界"
        )

    try:
        key("KEYCODE_WAKEUP")
        category = "android.intent.category." + (
            "LEANBACK_LAUNCHER" if tv else "LAUNCHER"
        )
        resolved = shell(
            "cmd",
            "package",
            "resolve-activity",
            "--brief",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            category,
            "-p",
            PACKAGE,
        ).splitlines()[-1]
        assert resolved.startswith(PACKAGE + "/"), resolved
        launch = shell(
            "am",
            "start",
            "-S",
            "-W",
            "-a",
            "android.intent.action.MAIN",
            "-c",
            category,
            "-n",
            resolved,
        )
        assert "Status: ok" in launch, launch
        home = expect("guide", clickable=True)
        home_rotation, home_brand = home.get("rotation"), brand_bounds(home)

        def check_frame(view):
            if view.get("rotation") == home_rotation:
                assert brand_bounds(view) == home_brand, "Navigation moved or resized the shared header"

        states = (
            "reception_ready",
            "cast_off",
            "cast_wait",
            "cast_partial_dlna",
            "cast_partial_air",
            "cast_start",
            "cast_failed",
            "cast_denied",
            "cast_busy",
        )
        assert words(home).intersection(set().union(*(labels[k] for k in states)))
        capture("home")
        net_labels = set().union(
            *(v for k, v in labels.items() if k.startswith("network_"))
        )
        activate(net_labels, tv)
        foreground = shell("dumpsys", "activity", "activities")
        assert any(
            "settings" in l.lower()
            and PACKAGE not in l
            and "resumedactivity" in l.lower()
            for l in foreground.splitlines()
        ), "Network shortcut did not open system settings"
        for _ in range(3):
            system_view = tree()
            if button(system_view, labels["settings"]) is not None:
                break
            assert any(
                "settings" in n.get("package", "").lower()
                for n in system_view.iter("node")
            )
            key(4)
        expect("guide", clickable=True)
        act("settings", tv)
        panel = expect("cast_receiving")
        check_frame(panel)
        switches = [n for n in panel.iter("node") if n.get("checkable") == "true"]
        assert len(switches) == 1
        assert any(re.search(r"(Version |软件版本 )\d", s) for s in words(panel))
        assert not {
            "Device model",
            "设备型号",
            "Android version",
            "Android 版本",
        }.intersection(words(panel))
        capture("settings")
        if exercise_switch:
            assert "1" in (
                shell("getprop", "ro.kernel.qemu"),
                shell("getprop", "ro.boot.qemu"),
            )

            def scope():
                prefs = ET.fromstring(
                    shell("run-as", PACKAGE, "cat", "shared_prefs/receiver.xml")
                )
                return tuple(
                    any(n.get("name") == k and n.get("value") == "true" for n in prefs)
                    for k in ("dlna", "airplay_video")
                )

            previous = scope()
            try:
                for on in (not any(previous), any(previous)):
                    act("cast_receiving", tv)
                    key(4)
                    expect("reception_ready" if on else "cast_off")
                    assert scope() == (on, on)
                    capture("master-on" if on else "master-off")
                    act("settings", tv)
                    expect("cast_receiving")
            finally:
                if scope() != previous:
                    restore_legacy_selection(serial, *previous)
                    act("settings", tv)
            print(
                "PASS master switch, persisted choices, listening readiness and stopped state.",
                flush=True,
            )
        key(4)
        act("guide", tv)
        guide = expect("guide_apple_1_title")
        check_frame(guide)
        assert words(guide).intersection(labels["guide_apple_devices"])
        assert words(guide).intersection(labels["cast_localnet"])
        act("cast_next", tv)
        entry = expect("guide_apple_2_title")
        assert words(entry).intersection(labels["guide_control_center"])
        capture("guide-entry")
        act("cast_next", tv)
        picker = expect("guide_apple_3_title")
        assert words(picker).intersection(
            words(home) - set().union(*labels.values()) - {"Castora 映界"}
        )
        capture("guide")
        act("cast_next", tv)
        expect("guide_apple_4_title")
        act("cast_prev", tv)
        expect("guide_apple_3_title")
        act("cast_apps")
        expect("guide_media_1_title")
        act("cast_next")
        expect("guide_media_2_title")
        capture("guide-apps")
        act("cast_faq")
        act("guide_faq_5_question")
        expect("guide_faq_5_answer")
        capture("guide-faq")
        key(4)
        home = expect("guide", clickable=True)
        check_frame(home)
        if tv:
            assert button(home, labels["guide"]).get("focused") == "true", (
                "Guide origin lost"
            )
        print(
            f"PASS API {shell('getprop', 'ro.build.version.sdk')} {shell('wm', 'size')}, "
            f"{'TV D-pad' if tv else 'touch'}: launcher, direct system network settings, master switch, "
            "version, shared Apple steps, top-right Control Center, live receiver name, media apps, FAQ and return focus."
        )
    finally:
        shell("rm", "-f", remote)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--screenshots", type=Path)
    parser.add_argument(
        "--exercise-switch",
        action="store_true",
        help="Cycle the master switch on a dedicated emulator with LAN access granted",
    )
    opts = parser.parse_args()
    run(opts.serial, opts.screenshots, opts.exercise_switch)
