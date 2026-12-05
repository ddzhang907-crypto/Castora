"""Use an actual installed debug receiver through DNS-SD and AirPlay video HTTP. Optional pyatv is sender-only."""

import argparse
import asyncio
import base64
from contextlib import closing
from http.client import HTTPConnection
from ipaddress import IPv4Address
from pathlib import Path
from urllib.parse import urlsplit
import plistlib
import re
import subprocess
import sys
import threading
import uuid
import xml.etree.ElementTree as ET
from media_fixture import restore_legacy_selection, server, until

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "native" / "tests"))
from airplay_wire import records

PACKAGE = "app.castora.receiver.debug"


def run(args, origin):
    args.output.mkdir(parents=True, exist_ok=True)

    def adb(*cmd):
        return subprocess.run(
            ["adb", "-s", args.serial, *cmd], capture_output=True, timeout=25, check=True
        ).stdout

    def shell(*cmd):
        return adb("shell", *cmd).decode("utf-8", "replace").strip()

    assert "1" in (shell("getprop", "ro.kernel.qemu"), shell("getprop", "ro.boot.qemu"))
    remote = "/data/local/tmp/castora-air-" + uuid.uuid4().hex
    hierarchy = remote + ".xml"

    def capture(name):
        (args.output / (name + ".png")).write_bytes(adb("exec-out", "screencap", "-p"))

    def nodes():
        if hierarchy not in shell("uiautomator", "dump", hierarchy):
            return []
        try:
            return ET.fromstring(adb("exec-out", "cat", hierarchy)).iter("node")
        except ET.ParseError:
            return []

    def find(*labels):
        return next(
            (n.attrib for n in nodes() if n.get("package") == PACKAGE and (n.get("text") in labels or n.get("content-desc") in labels)),
            None,
        )

    def press(n):
        l, t, r, b = map(int, re.findall(r"\d+", n["bounds"]))
        shell("input", "tap", str((l + r) // 2), str((t + b) // 2))

    def tap(*labels):
        press(until(lambda: find(*labels)))

    def toggle(enable, permission=None):
        tap("Settings", "设置")
        tap("Cast receiving", "投屏接收")
        if permission:
            ids = (
                ("permission_deny_button",)
                if permission == "deny"
                else ("permission_allow_button", "permission_allow_foreground_only_button")
            )

            def system_button():
                return next(
                    (
                        n.attrib
                        for n in nodes()
                        if n.get("package", "").endswith("permissioncontroller")
                        and n.get("resource-id", "").split("/")[-1] in ids
                    ),
                    None,
                )

            button = until(system_button)
            capture("lan-permission")
            press(button)
        until(lambda: (enabled() or enabled("dlna")) == (enable and permission != "deny"))
        shell("input", "keyevent", "4")

    def prefs():
        try:
            return ET.fromstring(shell("run-as", PACKAGE, "cat", "shared_prefs/receiver.xml"))
        except subprocess.CalledProcessError as error:
            if b"No such file" in (error.stderr or error.stdout):
                return ET.Element("map")
            raise

    def enabled(protocol="airplay_video"):
        return any(n.get("name") == protocol and n.get("value") == "true" for n in prefs())

    shell("am", "force-stop", PACKAGE)
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    shell("wm", "dismiss-keyguard")
    shell("am", "start", "-W", "-n", PACKAGE + "/app.castora.receiver.MainActivity")
    previous = enabled()
    previous_dlna = enabled("dlna")
    forward = None
    bridge = None
    fixture = None
    alias = None
    adb("push", str(args.peer), remote)
    shell("chmod", "700", remote)

    def background(binary, arguments, log):
        pid = shell(f"{binary} {arguments} >{log} 2>&1 </dev/null & echo $!")
        assert pid.isdigit()
        return pid

    def kill(pid, file):
        if pid and shell(f"readlink /proc/{pid}/exe || true") == file:
            shell("kill", pid)

    try:
        if args.check_permission:
            assert int(shell("getprop", "ro.build.version.sdk")) >= 37 and not previous and not previous_dlna
            permissions = shell("dumpsys", "package", PACKAGE)
            assert "android.permission.ACCESS_LOCAL_NETWORK" in permissions
            assert "android.permission.ACCESS_LOCAL_NETWORK: granted=true" not in permissions
            toggle(True, permission="deny")
            until(lambda: find("Receiving is off", "投屏接收已关闭", "Local network permission needed", "需要局域网权限"))
            assert not enabled() and not enabled("dlna")
            toggle(True, permission="allow")
            assert enabled() and enabled("dlna")
            print(
                "PASS master switch starts neither receiver after denial and both only after LAN permission grant",
                flush=True,
            )
        elif not previous or (args.coexist and not previous_dlna):
            if previous or previous_dlna:
                toggle(False)
            toggle(True)
        until(lambda: find("Ready to receive", "等待投屏", "AirPlay video ready", "AirPlay 视频接收已就绪"))
        ip = re.search(r"\bsrc ([0-9.]+)", shell("ip", "-4", "route", "get", "10.0.2.2"))[1]
        uid = next(n.text for n in prefs() if n.get("name") == "uuid")
        identifier = uid.replace("-", "")
        if args.media_peer:
            adb("push", str(args.media_peer), remote + ".media")
            shell("chmod", "700", remote + ".media")
        if args.fixture_alias:
            assert args.media_peer and shell("id", "-u") == "0" and args.fixture_alias != ip
            assert not adb("shell", "ip", "addr", "add", args.fixture_alias + "/32", "dev", "lo").strip()
            alias = args.fixture_alias
            fixture = background(
                remote + ".media", f"fixture {alias} {origin.server_port}", remote + ".media.log"
            )
            until(lambda: "READY" in shell("cat", remote + ".media.log"))

        def discover():
            try:
                data = adb("exec-out", remote, "discover", ip)
            except subprocess.CalledProcessError:
                return None
            start = data.find(b"\x43\x72\x84\x00")
            if start < 0:
                return None
            members = records(data[start:])
            host = "castora-" + identifier[:12] + ".local"
            for instance, kind, value in members:
                if kind == 33 and value[1] == host:
                    txt = next(v for n, t, v in members if n == instance and t == 16)
                    return value[0], instance, txt
            return None

        def connect():
            nonlocal bridge, forward
            if forward:
                adb("forward", "--remove", "tcp:" + str(forward))
                forward = None
            kill(bridge, remote)
            shell("rm", "-f", remote + ".port")
            port, instance, txt = until(discover)
            bridge = background(remote, f"bridge {ip} {port}", remote + ".port")
            guest = until(
                lambda: next((s for s in shell("cat", remote + ".port").splitlines() if s.isdigit()), None)
            )
            forward = int(adb("forward", "tcp:0", "tcp:" + guest))
            return instance, txt

        name, advertised = connect()
        media = f"http://{alias or '10.0.2.2'}:{origin.server_port}/"
        sid = str(uuid.uuid4())

        def req(method, route, body=b"", session=sid, expected=200):
            with closing(HTTPConnection("127.0.0.1", forward, timeout=7)) as conn:
                conn.request(
                    method,
                    route,
                    body,
                    {"X-Apple-Session-ID": session, "Content-Type": "application/x-apple-binary-plist"},
                )
                reply = conn.getresponse()
                data = reply.read()
                assert reply.status == expected, (route, reply.status, data[:160])
                return data

        info = plistlib.loads(req("GET", "/server-info"))
        assert info["features"] == int(advertised["features"], 16) == 0x527FFFF7
        assert info["model"] == advertised["model"] == "AppleTV3,2"
        details = plistlib.loads(req("GET", "/info"))
        assert details["deviceID"] == info["deviceid"] and details["features"] == info["features"]
        print(
            "PASS actual Android DNS-SD instance, SRV endpoint, self-developed HTTP connection and identity",
            flush=True,
        )

        def status():
            return plistlib.loads(req("GET", "/playback-info"))

        if args.coexist:
            assert args.media_peer
            reply = adb("exec-out", remote + ".media", "discover", ip, uid)
            endpoint = urlsplit(re.search(rb"(?im)^LOCATION:\s*(http://\S+)", reply)[1].decode())
            assert endpoint.hostname == ip

            def soap(action, fields="", expected=200):
                service = "urn:schemas-upnp-org:service:AVTransport:1"
                body = f'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:{action} xmlns:u="{service}"><InstanceID>0</InstanceID>{fields}</u:{action}></s:Body></s:Envelope>'.encode()
                header = f'POST /AVTransport/control HTTP/1.1\r\nHost: {endpoint.netloc}\r\nConnection: close\r\nSOAPACTION: "{service}#{action}"\r\nContent-Length: {len(body)}\r\n\r\n'.encode()
                packet = base64.b64encode(header + body).decode()
                raw = adb(
                    "exec-out", f"printf %s {packet} | base64 -d | {remote}.media http {ip} {endpoint.port}"
                )
                raw = raw[raw.index(b"HTTP/1.1 ") :]
                head, payload = raw.split(b"\r\n\r\n", 1)
                assert int(head.split()[1]) == expected, (action, head[:80])
                return ET.fromstring(payload)

            dlna_uri = "<CurrentURI>" + media + "clip.mp4</CurrentURI><CurrentURIMetaData/>"
        for file in (
            ["clip.mp4", "clip.m3u8", "stream"] if (args.media / "clip.m3u8").is_file() else ["clip.mp4"]
        ):
            before = len(origin.requests)
            req(
                "POST",
                "/play",
                plistlib.dumps(
                    {"Content-Location": media + file, "Start-Position": 0.2}, fmt=plistlib.FMT_BINARY
                ),
            )
            until(lambda: status().get("position", 0) > 2.8)
            fetched = [path for path, _ in origin.requests[before:]]
            assert status()["rate"] == 1 and "/" + file in fetched
            if file in ("stream", "clip.m3u8"):
                assert any(path.endswith(".ts") for path in fetched), "No HLS segment fetched for " + file
            if args.coexist and file == "clip.mp4":
                assert soap("SetAVTransportURI", dlna_uri, 500).findtext(".//{*}errorCode") == "705"
                assert status()["rate"] == 1
            req("POST", "/rate?value=0")
            until(lambda: status().get("rate") == 0)
            req("POST", "/scrub?position=6")
            until(lambda: abs(status().get("position", 0) - 6) < 0.3)
            capture("paused-" + file.split(".")[-1])
            req("POST", "/stop", session=str(uuid.uuid4()), expected=409)
            req("POST", "/rate?value=1")
            until(lambda: status().get("rate") == 1)
            capture("playing-" + file.split(".")[-1])
            req("POST", "/stop")
            req("GET", "/playback-info", expected=410)
            print(
                "PASS",
                file,
                "fetched, real seekable duration, initial position, pause/seek/resume, owner isolation and stop",
                flush=True,
            )
        if args.coexist:
            soap("SetAVTransportURI", dlna_uri)
            soap("Play", "<Speed>1</Speed>")
            until(lambda: soap("GetTransportInfo").findtext(".//CurrentTransportState") == "PLAYING")
            req(
                "POST",
                "/play",
                plistlib.dumps({"Content-Location": media + "clip.mp4"}, fmt=plistlib.FMT_BINARY),
                expected=409,
            )
            assert soap("GetTransportInfo").findtext(".//CurrentTransportState") == "PLAYING"
            soap("Stop")
            print(
                "PASS both real protocols discoverable, busy isolation and continued playback in both directions",
                flush=True,
            )
        if args.cycle_wifi:
            assert "wlan" in shell("ip", "-4", "route", "get", "10.0.2.2")
            movie = plistlib.dumps({"Content-Location": media + "clip.mp4"}, fmt=plistlib.FMT_BINARY)
            req("POST", "/play", movie)
            until(lambda: status().get("position", 0) > 0.5)
            try:
                shell("svc", "wifi", "disable")
                until(lambda: find("Waiting for a network", "等待局域网"))
                capture("network-lost")
            finally:
                shell("svc", "wifi", "enable")
            until(lambda: find("Ready to receive", "等待投屏", "AirPlay video ready", "AirPlay 视频接收已就绪"), 55)
            ip = re.search(r"\bsrc ([0-9.]+)", shell("ip", "-4", "route", "get", "10.0.2.2"))[1]
            assert connect() == (name, advertised), "Receiver identity changed on Wi-Fi recovery"
            fresh = status()
            assert fresh.get("readyToPlay") is False and "position" not in fresh
            before = len(origin.requests)
            req("POST", "/play", movie)
            until(lambda: status().get("position", 0) > 0.5)
            assert any(path == "/clip.mp4" for path, _ in origin.requests[before:])
            req("POST", "/stop")
            print("PASS Wi-Fi loss during playback, rediscovery, fresh media fetch and replay", flush=True)
        if args.pyatv:
            import pyatv
            from pyatv.conf import AppleTV, ManualService
            from pyatv.const import Protocol

            async def independent():
                device = AppleTV(IPv4Address("127.0.0.1"), name)
                device.add_service(
                    ManualService(
                        info["deviceid"],
                        Protocol.AirPlay,
                        forward,
                        advertised,
                    )
                )
                player = await pyatv.connect(device, asyncio.get_running_loop())
                before = len(origin.requests)
                try:
                    task = asyncio.create_task(player.stream.play_url(media + "clip.mp4"))
                    for _ in range(80):
                        if task.done():
                            await task
                        if len(origin.requests) > before:
                            break
                        await asyncio.sleep(0.15)
                    assert len(origin.requests) > before, "pyatv did not start a media transfer"
                    await asyncio.sleep(2)
                    capture("pyatv-video")
                    await asyncio.wait_for(task, 35)
                finally:
                    tasks = player.close()
                    if tasks:
                        await asyncio.gather(*tasks)

            asyncio.run(independent())
            print("PASS independent pyatv sender completed MP4 playback on Android", flush=True)
        req("POST", "/fp-setup", expected=501)
    finally:
        if forward:
            adb("forward", "--remove", "tcp:" + str(forward))
        kill(bridge, remote)
        kill(fixture, remote + ".media")
        if alias:
            shell("ip", "addr", "del", alias + "/32", "dev", "lo")
        if (enabled(), enabled("dlna")) != (previous, previous_dlna):
            if previous != previous_dlna:
                restore_legacy_selection(args.serial, previous_dlna, previous)
            else:
                shell("am", "force-stop", PACKAGE)
                shell("am", "start", "-W", "-n", PACKAGE + "/app.castora.receiver.MainActivity")
                toggle(previous)
            assert (enabled(), enabled("dlna")) == (previous, previous_dlna)
        shell("rm", "-f", remote, remote + ".port", remote + ".media", remote + ".media.log", hierarchy)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("serial", "peer", "media", "output"):
        parser.add_argument("--" + name, type=str if name == "serial" else Path, required=True)
    parser.add_argument("--pyatv", action="store_true")
    parser.add_argument(
        "--check-permission",
        action="store_true",
        help="Deny then allow the system LAN prompt on a fresh dedicated API 37+ emulator",
    )
    parser.add_argument("--fixture-alias", type=lambda v: str(IPv4Address(v)))
    parser.add_argument("--media-peer", type=Path)
    parser.add_argument(
        "--coexist", action="store_true", help="Enable both receivers and check contention using --media-peer"
    )
    parser.add_argument(
        "--cycle-wifi",
        action="store_true",
        help="Cycle Wi-Fi on this dedicated emulator and check rediscovery",
    )
    args = parser.parse_args()
    with server(args.media) as origin:
        worker = threading.Thread(target=origin.serve_forever, daemon=True)
        worker.start()
        try:
            run(args, origin)
        except subprocess.CalledProcessError as error:
            print((error.stderr or error.stdout).decode("utf-8", "replace").strip(), file=sys.stderr)
            raise
        finally:
            origin.shutdown()
            worker.join()
