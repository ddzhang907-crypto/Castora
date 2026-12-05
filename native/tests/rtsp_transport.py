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
        # An encrypted mode alone, or an envelope from an unnegotiated connection, cannot start a session.
        c.request("SETUP", {**params, "et": 32}, expected=501)
        c.request("SETUP", {**params, "et": 32, "ekey": bytes(72), "eiv": bytes(16)}, expected=403)
        c.request("SETUP", {**params, "ekey":b"unavailable"}, expected=400)
        c.request("SETUP", {**params, "timingProtocol":"PTP"}, expected=461)
        headers, data = c.request("SETUP", {**params, "sessionCorrelationID": (1 << 64) - 1})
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
            timing.sendto(bytes([0x80,0xd3,0,7])+bytes(4)+sample[24:32]+sample[24:32]+marker,peer)
            timing.settimeout(5)
            followup, _ = timing.recvfrom(64)
            assert followup[1] == 0xd2 and followup[8:16] == marker and int.from_bytes(followup[16:24],"big")
            c.request("RECORD", expected=455)
            c.request("TEARDOWN", headers={"Session":session})
            other.request("SETUP",params)
            other.request("TEARDOWN")
        with control(host, port) as interrupted:
            ports = plistlib.loads(interrupted.request("SETUP", params)[1])
            event = socket.create_connection((host, ports["eventPort"]), timeout=3)
            interrupted.request("GET_PARAMETER")
        with event:
            assert event.recv(1) == b"", "The event socket must close when its control connection disappears"
        with control(host, port) as replacement:
            replacement.request("SETUP", params)
            replacement.request("TEARDOWN")
    print("PASS real event/NTP endpoints, duplicate setup, connection ownership, teardown and reuse")
