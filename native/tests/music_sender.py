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


def phone_music(local, host, port, serial, cover, output, codec, inspect=None):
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
        _, data = c.request("SETUP", {"timingPort": timing.getsockname()[1]})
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
                    subprocess.check_call(
                        [*adb, "shell", "input", "tap", str(w // 2), str(h // 2)]
                    )
                    ui_file = "/data/local/tmp/castora-music-ui.xml"
                    subprocess.run(
                        [*adb, "shell", "uiautomator", "dump", ui_file],
                        check=True,
                        stdout=subprocess.DEVNULL,
                    )
                    tree = subprocess.check_output([*adb, "shell", "cat", ui_file])
                    subprocess.check_call([*adb, "shell", "rm", "-f", ui_file])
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
                    inspect(c, event, progress, adb)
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
    a = p.parse_args()
    port, _ = verify_discovery(a.local, a.receiver, True)
    phone_music(a.local, a.receiver, port, a.serial, a.cover, a.screenshot, a.codec)
