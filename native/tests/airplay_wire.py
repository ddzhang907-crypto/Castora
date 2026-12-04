"""An independent DNS wire encoder and plistlib/HTTP control point for Castora's own host fixture."""

from http.client import HTTPConnection
import plistlib
import socket
import struct
import subprocess
import sys
import uuid
from contextlib import closing

SERVICE = "_airplay._tcp.local"


def name(text):
    return b"".join(bytes([len(x)]) + x for x in (s.encode() for s in text.split("."))) + b"\0"


def query(label, kind=12):
    return struct.pack("!6H", 0x7263, 0, 1, 0, 0, 0) + name(label) + struct.pack("!HH", kind, 1)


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
            m = offset
            v = {}
            while m < end:
                size = packet[m]
                m += 1
                k, value = packet[m : m + size].decode().split("=", 1)
                v[k] = value
                m += size
        else:
            v = packet[offset:end]
        results.append((n, kind, v))
        offset = end
    assert offset == len(packet)
    return results


def verify(port):
    ip = "127.0.0.1"
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind((ip, 0))
        udp.settimeout(3)
        udp.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(ip))
        udp.sendto(query(SERVICE), ("224.0.0.251", 5353))
        members = records(udp.recv(9000))
        instance = next(n for n, t, v in members if t == 33 and v[0] == port)
        assert (SERVICE, 12, instance) in members
        txt = next(v for n, t, v in members if t == 16 and n == instance)
        assert txt["features"] == "0x11" and txt["model"] == "Castora1,1" and "pk" not in txt
        assert any(t == 1 and v == ip for _, t, v in members)
        udp.sendto(struct.pack("!6H", 1, 0, 1, 0, 0, 0) + b"\xc0\x0c\0\x0c\0\x01", ("224.0.0.251", 5353))
    sid = str(uuid.uuid4())

    def http(method, path, body=b"", headers=None, expected=200, session=sid):
        with closing(HTTPConnection(ip, port, timeout=4)) as c:
            c.request(method, path, body, {"X-Apple-Session-ID": session, **(headers or {})})
            r = c.getresponse()
            data = r.read()
            assert r.status == expected, (path, r.status, data[:180])
            return data

    props = plistlib.loads(http("GET", "/server-info"))
    assert props["features"] == 17 and props["deviceid"] == txt["deviceid"]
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
                    peer["features"] == 17
                    and peer["deviceID"] == txt["deviceid"]
                    and peer["name"] == "Castora Wire Test"
                )
    http("POST", "/fp-setup", expected=501)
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
    with subprocess.Popen([sys.argv[1]], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as host:
        try:
            verify(int(host.stdout.readline()))
        finally:
            host.stdin.close()
            assert host.wait(timeout=6) == 0
