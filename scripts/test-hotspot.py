"""Exercise a physical Castora hotspot from a connected computer. Requires async-upnp-client for the sending side."""

import argparse
import asyncio
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from datetime import timedelta
from http.client import HTTPConnection
from ipaddress import IPv4Address
from pathlib import Path
import plistlib
import re
import socket
import subprocess
import sys
import threading
import time
from urllib.parse import urlsplit
import uuid

from async_upnp_client.aiohttp import AiohttpRequester
from async_upnp_client.client_factory import UpnpFactory
from async_upnp_client.profiles.dlna import DmrDevice
from async_upnp_client.utils import str_to_time
from media_fixture import server, until

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "native" / "tests"))
from airplay_wire import SERVICE, query, records

RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
AV = "urn:schemas-upnp-org:service:AVTransport:1"


def discover(local, receiver, protocol):
    if protocol == "DLNA":
        group = ("239.255.255.250", 1900)
        packet = (f'M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n'
                  f'MAN: "ssdp:discover"\r\nMX: 1\r\nST: {RENDERER}\r\n\r\n').encode()
    else:
        group = ("224.0.0.251", 5353)
        packet = query(SERVICE)
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind((local, 0))
        udp.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(local))
        udp.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255 if protocol == "AirPlay" else 2)
        udp.settimeout(0.4)
        deadline, retry = time.monotonic() + 8, 0
        while time.monotonic() < deadline:
            if time.monotonic() >= retry:
                udp.sendto(packet, group)
                retry = time.monotonic() + 1.3
            try:
                data, source = udp.recvfrom(9000)
            except socket.timeout:
                continue
            if source[0] != receiver:
                continue
            if protocol == "DLNA":
                location = re.search(rb"(?im)^LOCATION:\s*(http://\S+)", data)
                if location and urlsplit(location[1].decode()).hostname == receiver:
                    return location[1].decode()
            elif data[:2] == packet[:2]:
                answers = records(data)
                for instance, kind, txt in answers:
                    if kind == 16 and (SERVICE, 12, instance) in answers:
                        for name, record, value in answers:
                            if (name == instance and record == 33 and value[1].startswith("castora-")
                                    and (value[1], 1, receiver) in answers):
                                return value[0]
    raise AssertionError(f"No {protocol} multicast discovery response from {receiver} on {local}")


def capture(args, name):
    if not args.screenshot_serial:
        return
    adb = ["adb", "-s", args.screenshot_serial]
    foreground = subprocess.check_output([*adb, "shell", "dumpsys", "activity", "activities"])
    assert re.search(rb"(topResumedActivity|mResumedActivity)[^\n]*app\.castora\.receiver\.debug/", foreground)
    png = subprocess.check_output([*adb, "exec-out", "screencap", "-p"])
    assert png.startswith(b"\x89PNG")
    args.output.mkdir(parents=True, exist_ok=True)
    (args.output / (name + ".png")).write_bytes(png)


async def dlna(location, url, origin, args):
    device = await UpnpFactory(AiohttpRequester()).async_create_device(location)
    assert device.manufacturer == "Castora" and device.device_type == RENDERER
    renderer = DmrDevice(device, None)
    transport = device.service(AV)

    async def get(action, field):
        return (await transport.action(action).async_call(InstanceID=0))[field]

    async def wait_for(action, field, accepts):
        for _ in range(80):
            value = await get(action, field)
            if accepts(value):
                return value
            await asyncio.sleep(0.2)
        raise AssertionError(f"{field} did not reach the expected value (last {value})")

    assert await get("GetTransportInfo", "CurrentTransportState") in ("STOPPED", "NO_MEDIA_PRESENT")
    await renderer.async_set_transport_uri(url + "clip.mp4", "Castora hotspot test", meta_data="")
    try:
        await renderer.async_play()
        await wait_for("GetTransportInfo", "CurrentTransportState", lambda state: state == "PLAYING")
        position = await wait_for("GetPositionInfo", "RelTime", lambda t: (str_to_time(t) or timedelta()) > timedelta())
        assert any(path == "/clip.mp4" for path, _ in origin.requests)
        await renderer.async_pause()
        await wait_for("GetTransportInfo", "CurrentTransportState", lambda state: state == "PAUSED_PLAYBACK")
        await renderer.async_seek_rel_time(timedelta(seconds=6))
        await wait_for("GetPositionInfo", "RelTime", lambda t: str_to_time(t) == timedelta(seconds=6))
        await wait_for("GetTransportInfo", "CurrentTransportState", lambda state: state == "PAUSED_PLAYBACK")
        capture(args, "dlna-paused")
        await renderer.async_play()
        await wait_for("GetTransportInfo", "CurrentTransportState", lambda state: state == "PLAYING")
    finally:
        await renderer.async_stop()
    await wait_for("GetTransportInfo", "CurrentTransportState", lambda state: state in ("STOPPED", "NO_MEDIA_PRESENT"))
    print(f"PASS DLNA MP4 fetched over Wi-Fi, playback at {position}, pause, seek to 6s, resume and stop", flush=True)


def airplay(receiver, port, url, origin, args):
    session = str(uuid.uuid4())

    def request(method, path, data=b"", expected=200):
        with closing(HTTPConnection(receiver, port, timeout=4)) as conn:
            conn.request(method, path, data, {"X-Apple-Session-ID": session, "Content-Type": "application/x-apple-binary-plist"})
            reply = conn.getresponse()
            body = reply.read()
            assert reply.status == expected, (path, reply.status)
            return body

    def status():
        return plistlib.loads(request("GET", "/playback-info"))

    assert plistlib.loads(request("GET", "/server-info"))["features"] & 1
    index = len(origin.requests)
    request("POST", "/play", plistlib.dumps({"Content-Location": url + "clip.m3u8"}, fmt=plistlib.FMT_BINARY))
    try:
        until(lambda: status().get("position", 0) >= 1.0)
        paths = [path for path, _ in origin.requests[index:]]
        assert "/clip.m3u8" in paths and any(path.endswith(".ts") for path in paths)
        request("POST", "/rate?value=0")
        until(lambda: status().get("rate") == 0)
        request("POST", "/scrub?position=6")
        until(lambda: abs(status().get("position", 0) - 6) < 0.3)
        capture(args, "airplay-paused")
        request("POST", "/rate?value=1")
        until(lambda: status().get("position", 0) > 6.5)
    finally:
        request("POST", "/stop")
    request("GET", "/playback-info", expected=410)
    print("PASS AirPlay video HLS playlist and segments fetched over Wi-Fi, pause, seek to 6s, resume and stop", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local", required=True, type=IPv4Address, help="Computer's address on the hotspot")
    parser.add_argument("--receiver", required=True, type=IPv4Address, help="Phone's hotspot gateway")
    parser.add_argument("--media", required=True, type=Path, help="Folder with clip.mp4 and segmented clip.m3u8")
    parser.add_argument("--screenshot-serial", help="Optional ADB device for screenshots only")
    parser.add_argument("--output", type=Path, default=Path("build/harness/hotspot"))
    args = parser.parse_args()
    local, receiver = str(args.local), str(args.receiver)
    assert args.local != args.receiver and args.local.is_private and args.receiver.is_private
    with ThreadPoolExecutor(max_workers=2) as workers:
        location, port = workers.map(lambda p: discover(local, receiver, p), ("DLNA", "AirPlay"))
    print(f"PASS Wi-Fi multicast on {local}, DLNA {location}, AirPlay {receiver}:{port}", flush=True)
    with server(args.media, host=local, peer=receiver) as origin:
        thread = threading.Thread(target=origin.serve_forever, daemon=True)
        thread.start()
        try:
            url = f"http://{local}:{origin.server_port}/"
            capture(args, "hotspot-ready")
            asyncio.run(dlna(location, url, origin, args))
            airplay(receiver, port, url, origin, args)
        finally:
            origin.shutdown()
            thread.join()
