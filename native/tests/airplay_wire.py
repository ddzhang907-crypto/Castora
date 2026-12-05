"""An independent DNS wire encoder and plistlib/HTTP control point for Castora's own host fixture."""

from http.client import HTTPConnection
import plistlib
import re
import socket
import struct
import subprocess
import sys
import time
import uuid
from contextlib import closing
from rtsp_transport import verify_transport

SERVICE = "_airplay._tcp.local"
RAOP = "_raop._tcp.local"
ENUMERATION = "_services._dns-sd._udp.local"
MIRROR_FEATURES = 0x527FFFF7


def name(text):
    labels = text.split(".") if isinstance(text, str) else text
    return b"".join(bytes([len(x)]) + x for x in (s.encode() for s in labels)) + b"\0"


def query(label, kind=12):
    return struct.pack("!6H", 0x7263, 0, 1, 0, 0, 0) + name(label) + struct.pack("!HH", kind, 1)


def decode_txt(data):
    fields = {}
    while data:
        size = data[0]
        assert 0 < size < len(data)
        key, value = data[1:1 + size].decode().split("=", 1)
        assert key not in fields
        fields[key] = value
        data = data[1 + size:]
    return fields


def records(packet):
    def label(at):
        parts = []
        end = None
        for _ in range(64):
            size = packet[at]
            at += 1
            if not size:
                return ".".join(parts), end or at
            if size & 192:
                end = end or at + 1
                at = ((size & 63) << 8) | packet[at]
                continue
            parts.append(packet[at : at + size].decode())
            at += size
        raise ValueError("invalid name")

    _, flags, qd, an, ns, ar = struct.unpack_from("!6H", packet)
    assert flags & 0x8000
    offset = 12
    for _ in range(qd):
        _, offset = label(offset)
        offset += 4
    results = []
    for _ in range(an + ns + ar):
        n, offset = label(offset)
        kind, cl, ttl, length = struct.unpack_from("!HHIH", packet, offset)
        offset += 10
        end = offset + length
        if kind == 12:
            v = label(offset)[0]
        elif kind == 33:
            v = (struct.unpack_from("!H", packet, offset + 4)[0], label(offset + 6)[0])
        elif kind == 1:
            v = socket.inet_ntoa(packet[offset:end])
        elif kind == 16:
            v = decode_txt(packet[offset:end])
        else:
            v = packet[offset:end]
        results.append((n, kind, v))
        offset = end
    assert offset == len(packet)
    return results


def verify_discovery(local, ip, mirror, expected_port=None):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind((local, 0))
        udp.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(local))
        udp.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)

        def lookup(label, kind, match):
            for _ in range(3):
                packet = query(label, kind)
                udp.sendto(packet, ("224.0.0.251", 5353))
                end = time.monotonic() + 1
                while time.monotonic() < end:
                    udp.settimeout(max(0.001, end - time.monotonic()))
                    try:
                        payload, source = udp.recvfrom(9000)
                    except socket.timeout:
                        break
                    if source != (ip, 5353) or payload[:4] != packet[:2] + b"\x84\x00":
                        continue
                    result = records(payload)
                    if match(result):
                        return result
            raise AssertionError(f"No matching {kind} reply for {label}")

        expected = {SERVICE, RAOP} if mirror else {SERVICE}
        lookup(ENUMERATION, 12, lambda rr: {v for n, t, v in rr if (n, t) == (ENUMERATION, 12)} == expected)
        services = {}
        for label in sorted(expected):
            rr = lookup(label, 12, lambda rr: any(n == label and t == 12 for n, t, _ in rr)
                        and any(t == 33 and v[1].startswith("castora-") for _, t, v in rr))
            instance = next(v for n, t, v in rr if (n, t) == (label, 12))
            endpoint = next(v for n, t, v in rr if (n, t) == (instance, 33))
            assert (endpoint[1], 1, ip) in rr
            txt = next(v for n, t, v in rr if (n, t) == (instance, 16))
            display = instance.removesuffix("." + label)
            labels = (display, *label.split("."))
            lookup(labels, 16, lambda rr: (instance, 16, txt) in rr)
            lookup(labels, 33, lambda rr: (instance, 33, endpoint) in rr and (endpoint[1], 1, ip) in rr)
            services[label] = (display, endpoint, txt)
        display, (port, host), txt = services[SERVICE]
        assert expected_port is None or port == expected_port
        lookup(host, 1, lambda rr: (host, 1, ip) in rr)
        if expected_port is not None:  # Malformed-name regression against our host fixture only.
            udp.sendto(struct.pack("!6H", 1, 0, 1, 0, 0, 0) + b"\xc0\x0c\0\x0c\0\x01", ("224.0.0.251", 5353))

    def info(path):
        with closing(HTTPConnection(ip, port, timeout=4)) as c:
            c.request("GET", path)
            r = c.getresponse()
            assert r.status == 200
            return plistlib.loads(r.read())

    details, props = info("/info?txtAirPlay&txtRAOP"), info("/server-info")
    assert details["name"] == display and details["manufacturer"] == "Castora"
    assert details["deviceID"] == txt["deviceid"] and props["deviceid"].upper() == txt["deviceid"]
    assert details["features"] == int(txt["features"], 16)
    assert txt["model"] == details["model"] and txt["srcvers"] == details["sourceVersion"]
    if mirror:
        assert props == {"deviceid": txt["deviceid"].lower(), "macAddress": txt["deviceid"].lower(),
                         "features": 0x2A7F, "model": "AppleTV3,1", "protovers": "1.0",
                         "srcvers": "200.54", "osBuildVersion": "11D258", "vv": 2}
        audio_name, endpoint, audio = services[RAOP]
        assert endpoint == (port, host) and audio_name.startswith(txt["deviceid"].replace(":", "") + "@")
        expected_names = {display.encode()[:50].decode(errors="ignore")}
        suffix = re.search(r" \(\d+\)$", display)
        if suffix:
            ending = suffix.group()
            base = display[:suffix.start()].encode()[:50 - len(ending)].decode(errors="ignore")
            expected_names.add(base + ending)
        assert audio_name.split("@", 1)[1] in expected_names
        assert int(txt["features"], 16) == MIRROR_FEATURES
        assert txt == {"deviceid": details["deviceID"], "features": "0x527FFFF7", "srcvers": "220.68",
                       "model": "AppleTV3,2", "flags": "0x4", "vv": "2", "pw": "false",
                       "pi": str(uuid.UUID(details["pi"])), "pk": details["pk"].hex()}
        assert len(details["pk"]) == 32 and details["vv"] == 2 and details["statusFlags"] == 4
        screen, = details["displays"]
        assert uuid.UUID(screen["uuid"]) and (screen["widthPixels"], screen["heightPixels"]) == (1280, 720)
        assert (screen["width"], screen["height"]) == (screen["widthPixels"], screen["heightPixels"])
        assert screen["maxFPS"] == 30 and abs(screen["refreshRate"] * screen["maxFPS"] - 1) < 0.001
        assert details["macAddress"] == details["deviceID"] and screen["overscanned"] is False
        assert {item["type"] for item in details["audioFormats"]} == {100, 101}
        assert all(item["audioOutputFormats"] & (1 << 24) and not item["audioInputFormats"]
                   for item in details["audioFormats"])
        assert audio == {"ft": txt["features"], "pk": txt["pk"], "ch": "2", "cn": "1,2,3", "et": "0,3,5",
                         "da": "true", "vv": "2", "am": txt["model"], "pw": "false", "sr": "44100", "ss": "16",
                         "tp": "UDP", "txtvers": "1", "sf": "0x4", "vs": txt["srcvers"], "vn": "65537", "md": "0,1,2"}
        assert decode_txt(details["txtAirPlay"]) == txt and decode_txt(details["txtRAOP"]) == audio
    else:
        assert props["features"] == details["features"] and props["model"] == txt["model"]
        assert props["srcvers"] == details["sourceVersion"]
        assert txt["features"] == "0x11" and txt["model"] == "Castora1,1" and "pk" not in txt
        assert "txtRAOP" not in details and "displays" not in details
    print(f"PASS {'AirPlay + RAOP' if mirror else 'video-only'} browse, resolve, TXT and live info identity")
    return port, txt


def verify(port, mirror):
    ip = "127.0.0.1"
    _, txt = verify_discovery(ip, ip, mirror, port)
    if mirror:
        verify_transport(ip, ip, port)
    sid = str(uuid.uuid4())

    def http(method, path, body=b"", headers=None, expected=200, session=sid):
        with closing(HTTPConnection(ip, port, timeout=4)) as c:
            c.request(method, path, body, {"X-Apple-Session-ID": session, **(headers or {})})
            r = c.getresponse()
            data = r.read()
            assert r.status == expected, (path, r.status, data[:180])
            return data

    props = plistlib.loads(http("GET", "/server-info"))
    assert props["features"] == (0x2A7F if mirror else int(txt["features"], 16))
    assert props["deviceid"].upper() == txt["deviceid"]
    with socket.create_connection((ip, port), timeout=4) as conn, conn.makefile("rb") as stream:
        conn.sendall(b"OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\nGET /info RTSP/1.0\r\nCSeq: 2\r\n\r\n")
        for seq in (1, 2):
            assert stream.readline().startswith(b"RTSP/1.0 200 ")
            headers = dict(line.decode().strip().split(": ", 1) for line in iter(stream.readline, b"\r\n"))
            assert headers["CSeq"] == str(seq)
            payload = stream.read(int(headers["Content-Length"]))
            if seq == 2:
                assert payload.startswith(b"bplist00")
                peer = plistlib.loads(payload)
                assert (
                    peer["features"] == int(txt["features"], 16)
                    and peer["deviceID"] == txt["deviceid"]
                    and peer["name"] == "Castora Wire Test"
                )
    http("POST", "/fp-setup", expected=400 if mirror else 501)
    http("POST", "/fp-setup2", b"FPLY\x02", expected=421)
    http("POST", "/fp-setup2", b"short", expected=400)
    http("POST", "/pair-verify", expected=501)
    http("SETUP", "/stream", expected=501)
    with socket.create_connection((ip, port), timeout=4) as reverse, reverse.makefile("rb") as stream:
        reverse.sendall(
            f"POST /reverse HTTP/1.1\r\nConnection: Upgrade\r\nUpgrade: PTTH/1.0\r\nX-Apple-Session-ID: {sid}\r\nContent-Length: 0\r\n\r\n".encode()
        )

        def frame():
            first = stream.readline()
            headers = {}
            for line in iter(stream.readline, b"\r\n"):
                if not line:
                    raise EOFError("reverse channel closed")
                k, v = line.decode().split(":", 1)
                headers[k.lower()] = v.strip()
            return first, stream.read(int(headers.get("content-length", "0")))

        assert b"101" in frame()[0]
        blob = plistlib.dumps(
            {"Content-Location": "http://192.0.2.2/movie.mp4", "Start-Position": 0.25},
            fmt=plistlib.FMT_BINARY,
        )
        http("POST", "/play", blob, {"Content-Type": "application/x-apple-binary-plist"})
        first, body = frame()
        assert first.startswith(b"POST /event ") and plistlib.loads(body)["state"] == "playing"
        reverse.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
        info = plistlib.loads(http("GET", "/playback-info"))
        assert info["position"] == 15 and info["rate"] == 1
        http("POST", "/stop", session=str(uuid.uuid4()), expected=409)
        http("POST", "/rate?value=0")
        assert plistlib.loads(http("GET", "/playback-info"))["rate"] == 0
        http("POST", "/scrub?position=7.5")
        assert b"7.500000" in http("GET", "/scrub")
        http("POST", "/play", b"Content-Location: file:///local\r\n", expected=400)
        http("POST", "/play", blob[:20] + b"\xff" * 32, expected=400)
        http("POST", "/stop")
        http("GET", "/playback-info", expected=410)
        http("POST", "/play", b"Content-Location: http://192.0.2.2/again.m3u8\r\nStart-Position: 0\r\n")
        http("POST", "/stop")
    print(
        "PASS DNS-SD identity, real HTTP/PTTH, binary/text media, seek, isolation, invalid input and teardown"
    )


if __name__ == "__main__":
    if sys.argv[1] == "--discover":
        verify_discovery(sys.argv[2], sys.argv[3], True)
    else:
        for mode in ("mirror", "video"):
            with subprocess.Popen([sys.argv[1], "127.0.0.1", "8", mode], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, text=True) as host:
                try:
                    verify(int(host.stdout.readline()), mode == "mirror")
                finally:
                    host.stdin.close()
                    assert host.wait(timeout=6) == 0
