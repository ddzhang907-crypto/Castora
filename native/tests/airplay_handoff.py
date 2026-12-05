"""Exercise companion audio, artwork and URL video on one physical Castora receiver."""
import argparse
from contextlib import closing, ExitStack
from http.client import HTTPConnection
from pathlib import Path
import plistlib
import socket
import struct
import subprocess
import sys
import threading
import uuid

from airplay_wire import verify_discovery
from music_sender import tag, ui_tree
from rtsp_transport import control

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from media_fixture import server, until


def verify(local, host, fixtures, serial, screenshot):
    adb = ["adb", "-s", serial]

    def home_visible():
        home = ui_tree(adb).decode()
        return any(label in home for label in ("Ready to receive", "等待投屏"))

    until(home_visible)
    port, _ = verify_discovery(local, host, True)
    device = "02:00:00:12:34:AB"
    session = str(uuid.uuid4())
    title = b"Castora companion audio fixture"

    def http(method, path, body=b"", *, expected=200, source=device):
        with closing(HTTPConnection(host, port, timeout=6)) as client:
            client.request(method, path, body, {"X-Apple-Session-ID": session, "X-Apple-Device-ID": source})
            response = client.getresponse()
            assert response.status == expected, (path, expected, response.status)
            return response.read()

    with ExitStack() as stack:
        origin = stack.enter_context(server(fixtures, host=local, peer=host))
        worker = threading.Thread(target=origin.serve_forever, daemon=True)
        worker.start()
        stack.callback(origin.shutdown)
        audio = stack.enter_context(control(host, port))
        udp = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        udp.bind((local, 0))
        _, data = audio.request("SETUP", {"timingPort": udp.getsockname()[1]},
                                headers={"X-Apple-Device-ID": device.lower().replace(":", "")})
        stack.enter_context(socket.create_connection((host, plistlib.loads(data)["eventPort"]), timeout=5))
        _, tracks = audio.request("SETUP", {"streams": [{"type": 96, "ct": 1, "spf": 352}]})
        dest = host, plistlib.loads(tracks)["streams"][0]["dataPort"]

        def cover():
            audio.request("SET_PARAMETER", (fixtures / "photo.png").read_bytes(),
                          headers={"Content-Type": "image/png"})

        def sample(index):
            udp.sendto(struct.pack(">BBHII", 0x80, 96, index, 352 * index, 35) + bytes(352 * 4), dest)

        cover()
        assert home_visible(), "Artwork opened a player"
        audio.request("SET_PARAMETER", tag("mlit", tag("minm", title)),
                      headers={"Content-Type": "application/x-dmap-tagged"})
        audio.request("RECORD")
        sample(1)
        until(lambda: title in ui_tree(adb))
        location = f"http://{local}:{origin.server_port}/clip.mp4"
        play = plistlib.dumps({"Content-Location": location}, fmt=plistlib.FMT_BINARY)
        http("POST", "/play", play, expected=409, source="02:00:00:12:34:CD")
        http("POST", "/play", b"Content-Location: http://127.0.0.1/clip.mp4\r\n", expected=422)
        assert title in ui_tree(adb), "Rejected video displaced the active audio"
        http("POST", "/play", play)
        try:
            cover()
            sample(2)
            audio.request("RECORD")
            audio.request("TEARDOWN")

            def playing():
                state = plistlib.loads(http("GET", "/playback-info"))
                return state.get("readyToPlay") and state.get("position", 0) > 0

            until(playing)
            assert ("/clip.mp4", 0) in origin.requests
            layers = subprocess.check_output([*adb, "shell", "dumpsys", "SurfaceFlinger", "--list"])
            assert any(b"SurfaceView" in line and b"app.castora.receiver" in line for line in layers.splitlines())
            if screenshot:
                screenshot.write_bytes(subprocess.check_output([*adb, "exec-out", "screencap", "-p"]))
        finally:
            http("POST", "/stop")
    print("PASS artwork alone, standalone audio, rejected foreign/invalid URLs, same-sender video and late audio teardown")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("local")
    parser.add_argument("receiver")
    parser.add_argument("fixtures", type=Path)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--screenshot", type=Path)
    args = parser.parse_args()
    verify(args.local, args.receiver, args.fixtures, args.serial, args.screenshot)
