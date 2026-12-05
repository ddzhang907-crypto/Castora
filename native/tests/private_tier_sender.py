"""Send generated AVC over Castora's private protocol and verify an in-session tier change on a USB-connected receiver."""

import argparse
import base64
import io
import json
import re
import socket
import struct
import subprocess
import time
from fractions import Fraction
from pathlib import Path

import av


def generate(width, height, level, color):
    codec = av.CodecContext.create("libx264", "w")
    codec.width, codec.height, codec.pix_fmt = width, height, "yuv420p"
    codec.time_base, codec.framerate = Fraction(1, 30), Fraction(30)
    codec.options = {"profile": "baseline", "level": level, "preset": "ultrafast", "tune": "zerolatency",
                     "x264-params": "keyint=30:scenecut=0:slice-max-size=850:repeat-headers=1"}
    units = []
    for index in range(90):
        frame = av.VideoFrame(width, height, "yuv420p")
        frame.pts = index
        for plane, value in zip(frame.planes, (color[0] + index % 7, *color[1:])):
            plane.update(bytes([value]) * plane.buffer_size)
        for packet in codec.encode(frame):
            units.append([nal for nal in re.split(b"\x00\x00(?:\x00)?\x01", bytes(packet)) if nal])
    assert len(units) == 90
    def csd(kind):
        return base64.b64encode(next(n for n in units[0] if n[0] & 31 == kind)).decode()
    return units, {"sps": csd(7), "pps": csd(8)}


def transmit(sock, destination, units, source, induce_gap):
    start = time.monotonic()
    sequence = 0
    for index, unit in enumerate(units):
        for j, nal in enumerate(unit):
            assert len(nal) <= 1188, "Fixture must fit the negotiated RTP datagram"
            header = struct.pack("!BBHII", 0x80, 96 | (0x80 if j == len(unit) - 1 else 0),
                                 sequence, index * 3000, source)
            if not (induce_gap and index == 12 and j == 0):
                sock.sendto(header + nal, destination)
            sequence = (sequence + 1) & 65535
        time.sleep(max(0, start + (index + 1) / 30 - time.monotonic()))


def feedback(sock):
    sock.setblocking(False)
    reports, nacks = 0, 0
    try:
        while True:
            data = sock.recv(1400)
            pos = 0
            while pos + 4 <= len(data):
                flags, kind, words = struct.unpack_from("!BBH", data, pos)
                assert flags >> 6 == 2
                reports += 1
                nacks += kind == 205 and flags & 31 == 1
                pos += (words + 1) * 4
            assert pos == len(data)
    except BlockingIOError:
        return reports, nacks
    finally:
        sock.setblocking(True)


def verify(args):
    modes = [(1920, 1080, 40, (110, 200, 75)), (1280, 720, 31, (125, 75, 185))]
    clips = [generate(w, h, str(level / 10), color) for w, h, level, color in modes]
    profiles = [dict(codec="fixture-avc", width=w, height=h, fps=30, minBitrate=500000,
                     maxBitrate=6000000, profile=66, level=level) for w, h, level, _ in modes]
    media = {"video": profiles, "aacLc48000Stereo": False}
    options = {k: True for k in ("performanceTiers", "realtimeV2", "trackUpdates", "adaptiveBitrate",
                                  "congestionFeedback", "burstTolerance", "adaptiveTransport")}
    session, counter = None, 0
    with socket.create_connection((args.host, args.port), timeout=12) as tcp, tcp.makefile("rb") as reader, \
            socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
        udp.bind((tcp.getsockname()[0], 0))
        def request(kind, body, expected):
            nonlocal counter
            counter += 1
            message = json.dumps(dict(v=1, type=kind, id=counter, sessionId=session, body=body)).encode()
            tcp.sendall(struct.pack("!I", len(message)) + message)
            length, = struct.unpack("!I", reader.read(4))
            assert 0 < length <= 65536
            reply = json.loads(reader.read(length))
            assert reply["id"] == counter and reply["type"] == expected, (kind, reply.get("body", {}).get("code"))
            if session:
                assert reply["sessionId"] == session
            return reply

        caps = request("HELLO", dict(senderId="castora-tier-fixture", name="Castora test pattern",
                       features=list(options), media=media, performanceMedia=media, realtimeMedia=media), "CAPS")
        assert caps["body"]["videoMirror"] and not caps["body"]["busy"]
        assert set(options) <= set(caps["body"]["features"])
        session = caps["sessionId"]
        endpoint = None
        args.output.mkdir(parents=True, exist_ok=True)
        try:
            for step, ((w, h, level, _), (units, csd)) in enumerate(zip(modes, clips), 1):
                ssrc = 100 + step
                video = dict(mime="video/avc", profile=66, level=level, width=w, height=h, fps=30,
                             bitrate=3_000_000 // step, ssrc=ssrc, payloadType=96, clockRate=90000,
                             rtpTimestampBase=0, csd=csd)
                config = dict(generation=step, udpPort=udp.getsockname()[1], video=video, **options)
                ready = request("CONFIG" if step == 1 else "UPDATE_TRACKS", config,
                                "READY" if step == 1 else "TRACKS_READY")["body"]
                if step == 1:
                    endpoint = (args.host, ready["udpPort"])
                    request("START", {"generation": 1}, "STARTED")
                assert endpoint[1] == ready["udpPort"] and ready["config"] == config
                transmit(udp, endpoint, units, ssrc, induce_gap=step == 1)
                reports, nacks = feedback(udp)
                assert reports and (step != 1 or nacks), (reports, nacks)
                png = subprocess.check_output(["adb", "-s", args.serial, "exec-out", "screencap", "-p"], timeout=8)
                with av.open(io.BytesIO(png)) as capture:
                    image = next(capture.decode(video=0)).reformat(format="rgb24")
                    plane = image.planes[0]
                    center = (image.height // 2) * plane.line_size + (image.width // 2) * 3
                    red, _, blue = bytes(plane)[center:center + 3]
                assert (blue - red if step == 1 else red - blue) > 65, "Receiver did not render the new color"
                (args.output / f"private-{h}p.png").write_bytes(png)
                print(f"PASS {w}x{h}, RTCP packets={reports}, loss reports={nacks}, rendered color verified", flush=True)
        finally:
            request("STOP", {}, "STOPPED")
        print("PASS same session and UDP port through tier change and stop", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("host")
    parser.add_argument("port", type=int)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    verify(parser.parse_args())
