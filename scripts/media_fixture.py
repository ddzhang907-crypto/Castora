"""Serve the project's media fixtures to an emulator or one specified LAN receiver."""

import http.server
import re
import time
import subprocess
import xml.etree.ElementTree as ET
from urllib.parse import urlsplit


def until(check, seconds=22):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = check()
        if result:
            return result
        time.sleep(0.18)
    raise AssertionError("Timed out waiting for " + getattr(check, "__name__", "state"))


def restore_legacy_selection(serial, dlna, airplay):
    """Restore a pre-master-switch opt-in on the dedicated debug emulator after exercising the real switch."""
    adb = ["adb", "-s", serial]
    def read(*args):
        return subprocess.check_output(adb + list(args), timeout=20)
    assert b"1" in (read("shell", "getprop", "ro.kernel.qemu").strip(),
                     read("shell", "getprop", "ro.boot.qemu").strip())
    package = "app.castora.receiver.debug"
    read("shell", "am", "force-stop", package)
    prefs = "shared_prefs/receiver.xml"
    root = ET.fromstring(read("exec-out", "run-as", package, "cat", prefs))
    for key, value in (("dlna", dlna), ("airplay_video", airplay)):
        node = root.find(f"./boolean[@name='{key}']")
        if node is None:
            node = ET.SubElement(root, "boolean", name=key)
        node.set("value", "true" if value else "false")
    write = f"run-as {package} sh -c 'cat > {prefs}.cast-test && mv {prefs}.cast-test {prefs}'"
    subprocess.run(adb + ["shell", "-T", write], input=ET.tostring(root, encoding="utf-8"),
                   timeout=20, check=True)
    read("shell", "am", "start", "-W", "-n", package + "/app.castora.receiver.MainActivity")


def server(folder, *, host="127.0.0.1", peer=None):
    if host != "127.0.0.1" and not peer:
        raise ValueError("Specify the test receiver when serving on a LAN interface")

    class Origin(http.server.ThreadingHTTPServer):
        def verify_request(self, request, client_address):
            return peer is None or client_address[0] == peer

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_HEAD(self):
            self.serve(False)

        def do_GET(self):
            self.serve(True)

        def serve(self, send):
            formats = {"/clip.mp4": "video/mp4", "/song.wav": "audio/wav", "/photo.png": "image/png"}
            route = urlsplit(self.path).path
            if route in ("/clip.m3u8", "/stream"):
                formats[route] = "application/vnd.apple.mpegurl"
            if re.fullmatch(r"/part[0-9]{3}\.ts", route):
                formats[route] = "video/mp2t"
            path = folder / ("clip.m3u8" if route == "/stream" else route[1:])
            if route not in formats or not path.is_file():
                self.send_error(404)
                return
            total = path.stat().st_size
            begin, end = 0, total - 1
            match = re.fullmatch(r"bytes=(\d+)-(\d*)", self.headers.get("Range", ""))
            if match:
                begin = int(match[1])
                end = min(end, int(match[2])) if match[2] else end
                if begin > end:
                    self.send_error(416)
                    return
            self.send_response(206 if match else 200)
            self.send_header("Content-Type", formats[route])
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(end - begin + 1))
            if match:
                self.send_header("Content-Range", f"bytes {begin}-{end}/{total}")
            self.end_headers()
            self.server.requests.append((route, begin))
            if send:
                try:
                    with path.open("rb") as media:
                        media.seek(begin)
                        remain = end - begin + 1
                        while remain:
                            data = media.read(min(65536, remain))
                            if not data:
                                break
                            self.wfile.write(data)
                            remain -= len(data)
                except (ConnectionError, OSError):
                    pass

    httpd = Origin((host, 0), Handler)
    httpd.requests = []
    return httpd
