"""Send an owned tone, track metadata and a wrapping RTP clock to a physical Android receiver."""

import argparse
from array import array
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import math
from pathlib import Path
import plistlib
import re
import socket
import struct
import subprocess
import threading
import time
from xml.etree import ElementTree

from airplay_wire import verify_discovery
from rtsp_transport import control


def ui_tree(adb):
    path = "/data/local/tmp/castora-music-ui.xml"
    subprocess.run(
        [*adb, "shell", "uiautomator", "dump", path],
        check=True,
        stdout=subprocess.DEVNULL,
    )
    try:
        return subprocess.check_output([*adb, "shell", "cat", path])
    finally:
        subprocess.check_call([*adb, "shell", "rm", "-f", path])


def seek_from_phone(event, progress, adb, tree):
    bar = next(
        n
        for n in ElementTree.fromstring(tree).iter("node")
        if n.get("class") == "android.widget.SeekBar"
        or n.get("content-desc") in ("播放进度", "Playback position")
    )
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", bar.attrib["bounds"]))

    def tap(fraction):
        subprocess.check_call(
            [
                *adb,
                "shell",
                "input",
                "tap",
                str(round(x1 + (x2 - x1) * fraction)),
                str((y1 + y2) // 2),
            ]
        )

    def receive(stream):
        assert stream.readline() == b"POST /command RTSP/1.0\r\n"
        headers = {}
        for line in iter(stream.readline, b"\r\n"):
            assert line
            k, v = line.decode().split(":", 1)
            headers[k.lower()] = v.strip()
        body = plistlib.loads(stream.read(int(headers["content-length"])))
        assert (
            body["type"] == "sendMediaRemoteCommand"
            and body["modernMediaRemoteCommand"] == "24"
        )
        position = body["params"]["kMRMediaRemoteOptionPlaybackPosition"]
        assert isinstance(position, float)
        return headers["cseq"], position

    with event.makefile("rb") as stream:
        tap(0.65)
        seq, pos = receive(stream)
        assert 56 < pos < 61, pos
        event.sendall(
            f"RTSP/1.0 200 OK\r\nCSeq: {seq}\r\nContent-Length: 0\r\n\r\n".encode()
        )
        progress(
            32.5
        )  # The sender chooses the actual position at its next audio boundary.
        result = ui_tree(adb)
        assert re.search(rb"0:3[2-9] / 1:30", result), (
            "UI must follow sender's reported position"
        )
        tap(0.85)
        next_seq, second = receive(stream)
        assert seq != next_seq and second > 72
        event.sendall(
            f"RTSP/1.0 403 Forbidden\r\nCSeq: {next_seq}\r\nContent-Length: 0\r\n\r\n".encode()
        )
        result = ui_tree(adb)
        assert re.search(rb"0:[34][0-9] / 1:30", result), (
            "rejected seek must not move the clock"
        )
        print(
            f"PASS phone UI requested {pos:.3f}s via binary AirPlay 2 command, sender corrected to 32.5s; rejected seek held position"
        )


def tag(name, value):
    return name.encode() + struct.pack(">I", len(value)) + value


def packets(codec):
    if codec == "pcm":
        count = 352
        return (
            1,
            count,
            [
                b"".join(
                    struct.pack(">hh", *[int(900 * math.sin(i / 16))] * 2)
                    for i in range(count)
                )
            ],
        )
    import av

    ctx = av.CodecContext.create(codec, "w")
    ctx.sample_rate = 44100
    ctx.layout = "stereo"
    ctx.format = "fltp" if codec == "aac" else "s16p"
    ctx.open()
    samples = ctx.frame_size
    encoded = []
    for idx in range(5):
        frame = av.AudioFrame(format=ctx.format.name, layout="stereo", samples=samples)
        frame.sample_rate = 44100
        frame.pts = idx * samples
        sound = [
            math.sin(2 * math.pi * (i + frame.pts) * 330 / 44100) * 0.025
            for i in range(samples)
        ]
        raw = (
            array("f", sound).tobytes()
            if codec == "aac"
            else array("h", (int(x * 32767) for x in sound)).tobytes()
        )
        for plane in frame.planes:
            plane.update(raw)
        encoded.extend(bytes(p) for p in ctx.encode(frame))
    encoded.extend(bytes(p) for p in ctx.encode(None))
    assert encoded
    return (4 if codec == "aac" else 2), samples, encoded[1:]


def phone_music(
    local, host, port, serial, cover, output, codec, inspect=None, dacp=None
):
    compression, samples, payloads = packets(codec)
    adb = ["adb", "-s", serial]
    subprocess.run(
        [
            *adb,
            "shell",
            "am",
            "start",
            "-W",
            "-n",
            "app.castora.receiver.debug/app.castora.receiver.MainActivity",
        ],
        stdout=subprocess.DEVNULL,
        check=True,
    )
    package = subprocess.check_output(
        [*adb, "shell", "dumpsys", "package", "app.castora.receiver.debug"]
    )
    uid = re.search(rb"(?:appId|userId)=(\d+)", package).group(1)
    base = (1 << 32) - 44100
    with ExitStack() as stack:
        c = stack.enter_context(control(host, port))
        timing = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        timing.bind((local, 0))
        _, data = c.request(
            "SETUP",
            {"timingPort": timing.getsockname()[1]},
            headers=dacp.headers if dacp else None,
        )
        event = stack.enter_context(
            socket.create_connection(
                (host, plistlib.loads(data)["eventPort"]), timeout=6
            )
        )
        _, reply = c.request(
            "SETUP",
            {
                "streams": [
                    {
                        "type": 96,
                        "ct": compression,
                        "spf": samples,
                        "sampleRate": 44100,
                        "channels": 2,
                    }
                ]
            },
        )
        dst = (host, plistlib.loads(reply)["streams"][0]["dataPort"])
        udp = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))

        def param(body, kind="text/parameters", expected=200):
            return c.request(
                "SET_PARAMETER", body, expected=expected, headers={"Content-Type": kind}
            )

        def progress(seconds):
            values = (
                base,
                (base + round(seconds * 44100)) % (1 << 32),
                (base + 90 * 44100) % (1 << 32),
            )
            param(("progress: %d/%d/%d\r\n" % values).encode())

        def send():
            start = time.monotonic()
            seq = 0
            while not stop.is_set() and time.monotonic() - start < 40:
                header = struct.pack(
                    ">BBHII",
                    0x80,
                    96,
                    seq % 65536,
                    (base + seq * samples) % (1 << 32),
                    91,
                )
                udp.sendto(header + payloads[seq % len(payloads)], dst)
                seq += 1
                stop.wait(max(0, start + seq * samples / 44100 - time.monotonic()))

        param(
            tag(
                "mlit",
                tag("minm", b"Harbor Lights")
                + tag("asar", b"Castora Studio")
                + tag("mper", struct.pack(">Q", 17)),
            ),
            "application/x-dmap-tagged",
        )
        param(cover.read_bytes(), "image/png")
        param(b"progress: invalid\r\n", expected=400)
        if not dacp:
            progress(12)
        param(b"volume: -12.0\r\n")
        assert b"-12." in c.request("GET_PARAMETER", b"volume\r\n")[1]
        c.request("RECORD")
        stop = threading.Event()
        with ThreadPoolExecutor(max_workers=1) as pool:
            feeder = pool.submit(send)
            try:
                end = time.monotonic() + 7
                while time.monotonic() < end:
                    audio = subprocess.check_output([*adb, "shell", "dumpsys", "audio"])
                    if any(
                        b"u/pid:" + uid + b"/" in line and b"state:started" in line
                        for line in audio.splitlines()
                    ):
                        break
                    time.sleep(0.15)
                else:
                    raise AssertionError(
                        "Castora did not start an Android audio output for " + codec
                    )
                # Some phones reserve MENU for the Android task switcher. Touch the actual playback view.
                end = time.monotonic() + 16
                while time.monotonic() < end:
                    png = subprocess.check_output([*adb, "exec-out", "screencap", "-p"])
                    w, h = struct.unpack(">II", png[16:24])
                    if dacp:
                        subprocess.check_call(
                            [*adb, "shell", "input", "keyevent", "KEYCODE_DPAD_UP"]
                        )
                    else:
                        subprocess.check_call(
                            [*adb, "shell", "input", "tap", str(w // 2), str(h // 2)]
                        )
                    tree = ui_tree(adb)
                    if (
                        b"Harbor Lights" in tree
                        and b"Castora Studio" in tree
                        and b"1:30" in tree
                    ):
                        break
                else:
                    if output:
                        output.write_bytes(
                            subprocess.check_output(
                                [*adb, "exec-out", "screencap", "-p"]
                            )
                        )
                    labels = [
                        (x.get("text"), x.get("content-desc"))
                        for x in ElementTree.fromstring(tree).iter("node")
                        if x.get("package") == "app.castora.receiver.debug"
                        and (x.get("text") or x.get("content-desc"))
                    ]
                    raise AssertionError(
                        (
                            "Castora music title, artist or negotiated duration not visible",
                            labels,
                        )
                    )
                if inspect:
                    inspect(event, progress, adb, tree)
                if output:
                    output.write_bytes(
                        subprocess.check_output([*adb, "exec-out", "screencap", "-p"])
                    )
            finally:
                stop.set()
                feeder.result(timeout=3)
                c.request("TEARDOWN")
        print(
            f"PASS {codec}: visible track and 1:30 duration, volume, Android AudioTrack started and teardown"
        )


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("local")
    p.add_argument("receiver")
    p.add_argument("cover", type=Path)
    p.add_argument("--serial", required=True)
    p.add_argument("--screenshot", type=Path)
    p.add_argument("--codec", choices=["pcm", "aac", "alac"], default="pcm")
    p.add_argument("--seek", action="store_true")
    a = p.parse_args()
    port, _ = verify_discovery(a.local, a.receiver, True)
    phone_music(
        a.local,
        a.receiver,
        port,
        a.serial,
        a.cover,
        a.screenshot,
        a.codec,
        seek_from_phone if a.seek else None,
    )
