"""Publish a sender-owned DACP service and verify the real phone's conditional music controls."""

import argparse
import re
from contextlib import ExitStack
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import secrets
import socket
import struct
import subprocess
import threading
import time
from xml.etree import ElementTree

from zeroconf import IPVersion, ServiceInfo, Zeroconf
from airplay_wire import verify_discovery
from music_sender import phone_music, ui_tree


def run(args):
    ident = secrets.token_hex(8).upper()
    token = str(secrets.randbits(32))

    class Sender:
        headers = {"DACP-ID": ident, "Active-Remote": token}
        paused = False
        probes = set()
        commands = []

    sender = Sender()

    def tag(name, data):
        return name.encode() + len(data).to_bytes(4, "big") + data

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def serve(self):
            if (
                self.client_address[0] != args.receiver
                or self.headers.get("Active-Remote") != token
            ):
                self.send_error(403)
                return
            action = self.path.removeprefix("/ctrl-int/1/")
            body = b""
            if self.command == "OPTIONS" and action in ("pause", "playresume"):
                sender.probes.add(action)
                self.send_response(204)
                self.send_header("Allow", "GET, OPTIONS")
            elif self.command == "GET" and action.startswith("playstatusupdate?"):
                fields = tag("mstt", struct.pack(">I", 200)) + tag(
                    "caps", bytes([3 if sender.paused else 4])
                )
                body = tag(
                    "cmst",
                    fields
                    + tag("cast", struct.pack(">I", 90000))
                    + tag("cant", struct.pack(">I", 78000)),
                )
                self.send_response(200)
            elif self.command == "GET" and action in ("pause", "playresume"):
                sender.commands.append(action)
                sender.paused = action == "pause"
                self.send_response(204)
            else:
                self.send_error(404)
                return
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_GET = do_OPTIONS = serve

    def controls(_, __, adb, tree):
        def visible(labels):
            deadline = time.monotonic() + 9
            while time.monotonic() < deadline:
                nodes = ElementTree.fromstring(ui_tree(adb)).iter("node")
                if any(
                    n.get("content-desc") in labels and n.get("enabled") == "true"
                    for n in nodes
                ):
                    return
            raise AssertionError(
                ("missing enabled button", labels, sender.probes, sender.commands)
            )

        bounds = ElementTree.fromstring(tree).find("node").attrib["bounds"]
        _, _, w, h = map(int, re.findall(r"\d+", bounds))

        def tap():
            subprocess.check_call(
                [*adb, "shell", "input", "tap", str(w // 2), str(h // 2)]
            )

        visible(("Pause", "暂停"))
        assert sender.probes == {"pause", "playresume"} and not sender.commands
        tap()
        visible(("Play", "播放"))
        assert sender.commands == ["pause"]
        tap()
        visible(("Pause", "暂停"))
        assert sender.commands == ["pause", "playresume"]
        print(
            "PASS DACP sender verified token, distinct OPTIONS, phone pause/resume commands and reported state; duration from DACP alone"
        )

    port, _ = verify_discovery(args.local, args.receiver, True)
    with ExitStack() as stack:
        http = stack.enter_context(ThreadingHTTPServer((args.local, 0), Handler))
        threading.Thread(target=http.serve_forever, daemon=True).start()
        stack.callback(http.shutdown)
        zc = Zeroconf(interfaces=[args.local], ip_version=IPVersion.V4Only)
        stack.callback(zc.close)
        kind = "_dacp._tcp.local."
        info = ServiceInfo(
            kind,
            "iTunes_Ctrl_" + ident + "." + kind,
            addresses=[socket.inet_aton(args.local)],
            port=http.server_port,
            server="castora-test-sender.local.",
        )
        zc.register_service(info)
        stack.callback(zc.unregister_service, info)
        phone_music(
            args.local,
            args.receiver,
            port,
            args.serial,
            args.cover,
            None,
            "pcm",
            controls,
            sender,
        )


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("local")
    p.add_argument("receiver")
    p.add_argument("cover", type=Path)
    p.add_argument("--serial", required=True)
    run(p.parse_args())
