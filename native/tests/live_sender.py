"""Send our H.264 fixture and a stereo tone to one Android receiver over a real LAN."""

import argparse
import math
from pathlib import Path
import plistlib
import socket
import struct
import subprocess
import time
from contextlib import ExitStack
import av
from airplay_wire import verify_discovery
from rtsp_transport import control


def record(kind, data, seconds):
    header = bytearray(128)
    struct.pack_into("<I", header, 0, len(data))
    header[4] = kind
    struct.pack_into("<Q", header, 8, int(seconds * (1 << 32)))
    return header + data


def screenshot(serial, path):
    adb = ["adb", "-s", serial]
    current = subprocess.check_output([*adb, "shell", "dumpsys", "window"])
    assert any(
        b"mCurrentFocus=" in line and b"app.castora.receiver.debug" in line
        for line in current.splitlines()
    ), "Castora must be foreground"
    data = subprocess.check_output([*adb, "exec-out", "screencap", "-p"])
    assert data.startswith(b"\x89PNG")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def stream(local, host, port, clip, serial, output, rotate=None, receiver_key=None):
    with ExitStack() as stack:
        c = stack.enter_context(control(host, port))
        timing = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        timing.bind((local, 0))
        protect_video = protect_audio = lambda data: data
        media_keys = {}
        if receiver_key:
            from fairplay_sender import negotiate

            media_keys, protect_video, protect_audio = negotiate(c, receiver_key)
            with control(host, port) as other:
                other.request(
                    "SETUP",
                    {
                        "timingProtocol": "NTP",
                        "timingPort": timing.getsockname()[1],
                        **media_keys,
                    },
                    expected=403,
                )
        c.request(
            "SETUP",
            {
                "timingProtocol": "NTP",
                "timingPort": timing.getsockname()[1],
                **media_keys,
            },
        )
        _, data = c.request(
            "SETUP",
            {
                "streams": [
                    {"type": 110, "streamConnectionID": 12345},
                    {"type": 96, "ct": 1, "sampleRate": 44100, "channels": 2},
                ]
            },
        )
        tracks = {s["type"]: s for s in plistlib.loads(data)["streams"]}
        video = stack.enter_context(
            socket.create_connection((host, tracks[110]["dataPort"]), timeout=5)
        )
        audio = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        c.request("RECORD")
        origin = time.monotonic()
        seq = 0
        for index, file in enumerate((clip, rotate) if rotate else (clip,)):
            with av.open(str(file)) as container:
                source = container.streams.video[0]
                offset = max(0, time.monotonic() - origin)
                video.sendall(record(1, source.codec_context.extradata, offset))
                for packet in container.demux(source):
                    if packet.dts is None or not packet.size:
                        continue
                    elapsed = float(packet.dts * source.time_base)
                    if elapsed > 6:
                        break
                    now = offset + elapsed
                    while seq * 352 / 44100 < now:
                        samples = b"".join(
                            struct.pack(
                                ">hh",
                                *(
                                    2
                                    * (
                                        int(
                                            550
                                            * math.sin(
                                                2
                                                * math.pi
                                                * 440
                                                * (seq * 352 + i)
                                                / 44100
                                            )
                                        ),
                                    )
                                ),
                            )
                            for i in range(352)
                        )
                        audio.sendto(
                            struct.pack(">BBHII", 0x80, 96, seq % 65536, seq * 352, 77)
                            + protect_audio(samples),
                            (host, tracks[96]["dataPort"]),
                        )
                        seq += 1
                    video.sendall(
                        record(
                            0,
                            protect_video(bytes(packet)),
                            max(0, offset + float(packet.pts * source.time_base)),
                        )
                    )
                    time.sleep(max(0, origin + now - time.monotonic()))
                if output:
                    target = (
                        output
                        if index == 0
                        else output.with_stem(output.stem + "-rotated")
                    )
                    screenshot(serial, target)
                    print(
                        f"Captured {source.codec_context.width}x{source.codec_context.height} source on the same mirror connection"
                    )
        c.request("TEARDOWN")
        print(
            f"PASS {'FairPlay, paired AES-CTR video and AES-CBC audio' if receiver_key else 'clear media'} "
            "socket negotiation, H.264 and stereo samples sent, teardown accepted"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("local")
    parser.add_argument("receiver")
    parser.add_argument("clip", type=Path)
    parser.add_argument("--serial")
    parser.add_argument("--screenshot", type=Path)
    parser.add_argument(
        "--encrypted",
        action="store_true",
        help="use synthetic FairPlay vectors and independent AES media encryption",
    )
    parser.add_argument(
        "--rotate",
        type=Path,
        help="change to this differently oriented H.264 clip without reconnecting",
    )
    args = parser.parse_args()
    if args.screenshot and not args.serial:
        parser.error("--screenshot requires --serial")
    port, properties = verify_discovery(args.local, args.receiver, True)
    stream(
        args.local,
        args.receiver,
        port,
        args.clip,
        args.serial,
        args.screenshot,
        args.rotate,
        bytes.fromhex(properties["pk"]) if args.encrypted else None,
    )
