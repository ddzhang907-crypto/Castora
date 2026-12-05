"""Exercise both Android video engines through a physical Castora receiver and real DLNA requests."""

import argparse
import re
import socket
import subprocess
import threading
import time
import xml.etree.ElementTree as ET
from contextlib import closing
from http.client import HTTPConnection
from pathlib import Path
from urllib.parse import urlsplit
from xml.sax.saxutils import escape

from media_fixture import server, until

AV = "urn:schemas-upnp-org:service:AVTransport:1"


def discover(local, receiver):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.bind((local, 0))
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(local))
        sock.settimeout(1)
        query = (b'M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n'
                 b'MAN: "ssdp:discover"\r\nMX: 1\r\nST: upnp:rootdevice\r\n\r\n')
        for _ in range(5):
            sock.sendto(query, ("239.255.255.250", 1900))
            sock.sendto(query, (receiver, 1900))
            deadline = time.monotonic() + 1
            while time.monotonic() < deadline:
                try:
                    reply, peer = sock.recvfrom(8192)
                except TimeoutError:
                    break
                location = re.search(rb"(?im)^location:\s*(http://\S+)", reply)
                if peer[0] == receiver and location:
                    target = urlsplit(location[1].decode())
                    if target.hostname == receiver:
                        return target
    raise RuntimeError("Receiver did not return its SSDP location")


def run(args):
    def adb(*command):
        return subprocess.check_output(["adb", "-s", args.serial, *command], timeout=12)

    target = discover(args.local, args.receiver)

    def request(method, path, body=None, headers=None):
        with closing(HTTPConnection(target.hostname, target.port, timeout=5)) as conn:
            conn.request(method, path, body, headers or {})
            response = conn.getresponse()
            data = response.read()
            if response.status != 200:
                raise RuntimeError(f"{method} {path}: HTTP {response.status}: {data[:180]!r}")
            return ET.fromstring(data)

    description = request("GET", target.path)
    name = description.findtext(".//{*}friendlyName")
    service = next(s for s in description.findall(".//{*}service") if s.findtext("{*}serviceType") == AV)
    control = service.findtext("{*}controlURL")
    print(f"SSDP and AVTransport confirmed on {name}", flush=True)

    def action(label, **fields):
        args_xml = "".join(f"<{key}>{escape(value)}</{key}>" for key, value in fields.items())
        env = (f'<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:{label} xmlns:u="{AV}">'
               f'<InstanceID>0</InstanceID>{args_xml}</u:{label}></s:Body></s:Envelope>')
        return request("POST", control, env.encode(), {"SOAPAction": f'"{AV}#{label}"', "Content-Type": "text/xml"})

    def state():
        return action("GetTransportInfo").findtext(".//CurrentTransportState")

    def position():
        h, m, s = map(int, action("GetPositionInfo").findtext(".//RelTime").split(":"))
        return h * 3600 + m * 60 + s

    pid = adb("shell", "pidof", "app.castora.receiver.debug").strip().decode()

    def switches():
        logs = adb("logcat", "-d", "--pid", pid, "-s", "CastoraMedia:I", "*:S")
        return logs.count(b"Video switched to platform MediaPlayer")

    assert state() in ("NO_MEDIA_PRESENT", "STOPPED"), "Receiver has an active session"
    args.output.mkdir(parents=True, exist_ok=True)
    with server(args.folder, host=args.local, peer=args.receiver) as origin:
        thread = threading.Thread(target=origin.serve_forever, daemon=True)
        thread.start()
        try:
            for filename, fallback in [("clip.mp4", False), ("clip.m3u8", True)]:
                url = f"http://{args.local}:{origin.server_port}/{filename}"
                # A real controller can label HLS as MP4. This forces the normal extractor failure path.
                metadata = (f'<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/"><item>'
                            f'<dc:title>Castora video test</dc:title><res protocolInfo="http-get:*:video/mp4:*">'
                            f'{url}</res></item></DIDL-Lite>')
                before = switches()
                origin.requests.clear()
                action("SetAVTransportURI", CurrentURI=url, CurrentURIMetaData=metadata)
                try:
                    action("Play", Speed="1")
                    until(lambda: state() == "PLAYING" and position() >= 1)
                    assert switches() == before + int(fallback), "Unexpected player selection"
                    assert any(path == "/" + filename for path, _ in origin.requests)
                    if fallback:
                        assert any(path.endswith(".ts") for path, _ in origin.requests)
                    png = adb("exec-out", "screencap", "-p")
                    assert png.startswith(b"\x89PNG")
                    (args.output / ("platform-video.png" if fallback else "media3-video.png")).write_bytes(png)
                    action("Pause")
                    until(lambda: state() == "PAUSED_PLAYBACK")
                    action("Seek", Unit="REL_TIME", Target="0:00:06")
                    until(lambda: abs(position() - 6) <= 1)
                    action("Play", Speed="1")
                    until(lambda: state() == "PLAYING" and position() >= 7)
                finally:
                    action("Stop")
                until(lambda: state() in ("STOPPED", "NO_MEDIA_PRESENT"))
                print(f"PASS {filename}: {'MediaPlayer fallback' if fallback else 'Media3'}, play/pause/seek/resume/stop", flush=True)
        finally:
            origin.shutdown()
            thread.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("local", help="address of this computer on the receiver LAN")
    parser.add_argument("receiver")
    parser.add_argument("folder", type=Path, help="clip.mp4 and clip.m3u8 with its segments, each longer than 8 s")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    run(parser.parse_args())
