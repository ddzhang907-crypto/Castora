"""Independent RTSP/plist control point for the receiver's public NTP transport."""
from contextlib import contextmanager
import plistlib
import socket
import struct


class Rtsp:
    def __init__(self, sock, stream):
        self.sock = sock
        self.stream = stream
        self.sequence = 0

    def request(self, method, body=b"", *, expected=200, headers=None, path="rtsp://receiver/session"):
        self.sequence += 1
        if isinstance(body, dict):
            body = plistlib.dumps(body, fmt=plistlib.FMT_BINARY)
        fields = {"CSeq": str(self.sequence), "Content-Length": str(len(body)), **(headers or {})}
        wire = f"{method} {path} RTSP/1.0\r\n"
        self.sock.sendall((wire + "".join(f"{k}: {v}\r\n" for k,v in fields.items()) + "\r\n").encode() + body)
        status = self.stream.readline(256).split()
        assert len(status) >= 2 and int(status[1]) == expected, (method, status)
        response = {}
        for line in iter(lambda: self.stream.readline(4096), b"\r\n"):
            assert line
            k,v = line.decode().split(":",1)
            response[k.lower()] = v.strip()
        data = self.stream.read(int(response["content-length"]))
        assert response.get("cseq") == str(self.sequence)
        return response, data


@contextmanager
def control(host, port):
    with socket.create_connection((host, port), timeout=5) as sock, sock.makefile("rb") as stream:
        yield Rtsp(sock, stream)


def verify_transport(local, host, port):
    with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as timing, control(host,port) as c:
        timing.bind((local,0))
        timing.settimeout(5)
        params = {"timingProtocol":"NTP","timingPort":timing.getsockname()[1]}
        c.request("SETUP", {**params, "ekey":b"unavailable"}, expected=400)
        c.request("SETUP", {**params, "timingProtocol":"PTP"}, expected=461)
        headers, data = c.request("SETUP", params)
        session = headers["session"]
        ports = plistlib.loads(data)
        assert min(ports["eventPort"],ports["timingPort"]) > 0
        assert plistlib.loads(c.request("SETUP", params)[1]) == ports
        with socket.create_connection((host,ports["eventPort"]),timeout=3), control(host,port) as other:
            other.request("SETUP",params,expected=453)
            other.request("TEARDOWN",headers={"Session":session},expected=454)
            sample, peer = timing.recvfrom(64)
            assert peer == (host,ports["timingPort"]) and sample[1] == 0xd2
            marker = struct.pack(">Q", 123456789)
            timing.sendto(bytes([0x80,0xd2,0,7])+bytes(20)+marker,peer)
            reply, _ = timing.recvfrom(64)
            assert reply[1] == 0xd3 and reply[8:16] == marker and int.from_bytes(reply[24:32],"big")
            c.request("RECORD", expected=455)
            c.request("TEARDOWN", headers={"Session":session})
            other.request("SETUP",params)
            other.request("TEARDOWN")
    print("PASS real event/NTP endpoints, duplicate setup, connection ownership, teardown and reuse")
