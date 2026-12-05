"""Send our H.264 fixture and a stereo tone to one Android receiver over a real LAN."""

import argparse
from pathlib import Path
import plistlib
import re
import socket
import struct
import subprocess
import time
from contextlib import ExitStack
import av
from airplay_wire import verify_discovery
from music_sender import packets as encoded_tone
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


def audio_packets(eld):
    if not eld:
        return encoded_tone("pcm")
    with av.open(str(eld)) as container:
        track = container.streams.audio[0]
        codec = track.codec_context
        assert codec.profile == "ELD" and codec.sample_rate == 44100 and codec.channels == 2
        packets = []
        for packet in container.demux(track):
            if packet.size:
                assert packet.duration * track.time_base * 44100 == 480
                packets.append(bytes(packet))
    assert packets
    return 8, 480, packets


def expect_audio_output(serial):
    adb = ["adb", "-s", serial, "shell"]
    pid = subprocess.check_output([*adb, "pidof", "app.castora.receiver.debug"]).strip()
    assert pid.isdigit(), "The receiver must be running"
    state = subprocess.check_output([*adb, "dumpsys", "audio"])
    assert any(re.search(rb"u/pid:\d+/" + pid + rb"\b", line) and b"state:started" in line
               for line in state.splitlines()), "Castora has no active Android audio output"


def stream(local, host, port, clip, serial, output, rotate=None, receiver_key=None, eld=None, still=False):
    codec, frames, packets = audio_packets(eld)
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
        _, session = c.request(
            "SETUP",
            {
                "isScreenMirroringSession": True,
                "timingProtocol": "NTP",
                "timingPort": timing.getsockname()[1],
                **media_keys,
            },
        )
        event_port = plistlib.loads(session)["eventPort"]
        stack.enter_context(socket.create_connection((host, event_port), timeout=5))
        _, info = c.request("GET", path="/info")
        assert plistlib.loads(info)["displays"][0]["widthPixels"] > 0
        if receiver_key:
            with control(host, port) as other:
                other.request("RECORD", headers={"Session": "0"}, expected=454)
            assert c.request("RECORD", headers={"Session": "0"})[0]["audio-latency"].isdigit()
            c.request("SET_PARAMETER", b"volume: -3.0\r\n", headers={"Content-Type": "text/parameters"})
            assert b"-3." in c.request("GET_PARAMETER", b"volume\r\n")[1]
        stream_id = 12345 if receiver_key else (1 << 64) - 1
        picture = {"type": 110, "streamConnectionID": stream_id}
        _, data = c.request("SETUP", {"streams": [picture]})
        video_port = plistlib.loads(data)["streams"][0]["dataPort"]
        assert plistlib.loads(c.request("SETUP", {"streams": [picture]})[1])["streams"][0]["dataPort"] == video_port
        video = stack.enter_context(
            socket.create_connection((host, video_port), timeout=5)
        )
        media_epoch = (time.time() + 2208988800) % (1 << 32)
        if still:
            from mirror_still import verify_still
            verify_still(video, protect_video, record, clip, serial, output, media_epoch)
        sound = {"type": 96, "ct": codec, "sampleRate": 44100, "channels": 2, "spf": frames}
        _, data = c.request("SETUP", {"streams": [sound]})
        audio_port = plistlib.loads(data)["streams"][0]["dataPort"]
        audio = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        if not receiver_key:
            c.request("RECORD")
        c.request("POST", {"audioMode": "default"}, path="/audioMode")
        c.request("SET_PARAMETER", b"volume: -6.0\r\n", headers={"Content-Type": "text/parameters"})
        assert b"-6." in c.request("GET_PARAMETER", b"volume\r\n")[1]
        origin = time.monotonic()
        seq = 0
        for index, file in enumerate((clip, rotate) if rotate else (clip,)):
            with av.open(str(file)) as container:
                source = container.streams.video[0]
                offset = max(0, time.monotonic() - origin)
                video.sendall(record(1, source.codec_context.extradata, media_epoch + offset))
                for packet in container.demux(source):
                    if packet.dts is None or not packet.size:
                        continue
                    elapsed = float(packet.dts * source.time_base)
                    if elapsed > 6:
                        break
                    now = offset + elapsed
                    while seq * frames / 44100 < now:
                        audio.sendto(
                            struct.pack(">BBHII", 0x80, 96, seq % 65536, seq * frames, 77)
                            + protect_audio(packets[seq % len(packets)]),
                            (host, audio_port),
                        )
                        seq += 1
                    video.sendall(
                        record(
                            0,
                            protect_video(bytes(packet)),
                            media_epoch + max(0, offset + float(packet.pts * source.time_base)),
                        )
                    )
                    time.sleep(max(0, origin + now - time.monotonic()))
                c.request("POST", path="/feedback")
                if serial:
                    expect_audio_output(serial)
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
        c.request("TEARDOWN", {"streams": [{"type": 96}]})
        c.request("POST", path="/feedback")
        c.request("TEARDOWN", {"streams": [{"type": 110}]})
        c.request("TEARDOWN")
        c.request("RECORD", expected=454)
        print(
            f"PASS {'FairPlay, paired AES-CTR video and AES-CBC audio' if receiver_key else 'clear media'} "
            f"socket negotiation, H.264 and {'AAC-ELD' if eld else 'PCM'} stereo, track and session teardown"
        )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("local")
    parser.add_argument("receiver")
    parser.add_argument("clip", type=Path)
    parser.add_argument("--serial")
    parser.add_argument("--screenshot", type=Path)
    parser.add_argument("--eld", type=Path, help="44.1 kHz stereo AAC-ELD test tone in an MP4 container")
    parser.add_argument("--still", action="store_true", help="verify a cold start from a single keyframe with ADB")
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
    if (args.screenshot or args.still) and not args.serial:
        parser.error("--screenshot and --still require --serial")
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
        args.eld,
        args.still,
    )
