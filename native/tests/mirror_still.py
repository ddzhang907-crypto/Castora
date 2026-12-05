"""Check that a phone presents a single owned H.264 keyframe with no subsequent media."""
import socket
import subprocess
import time

import av


def sample_columns(frame, aspect, receiver=False):
    rgb = frame.reformat(format="rgb24")
    plane = rgb.planes[0]
    data = memoryview(plane)
    canvas_width = min(rgb.width, rgb.height * 16 / 9) if receiver else rgb.width
    canvas_height = canvas_width * 9 / 16 if receiver else rgb.height
    width = min(canvas_width, canvas_height * aspect)
    height = width / aspect
    columns = []
    # Include both edges and the middle so a clipped, broad flat area cannot pass.
    for x in (0.003, 0.22, 0.39, 0.5, 0.57, 0.76, 0.997):
        col = int((rgb.width - width) / 2 + width * x)
        values = []
        for y in (0.08, 0.24, 0.41, 0.62, 0.78, 0.92):
            row = int((rgb.height - height) / 2 + y * height)
            offset = row * plane.line_size + col * 3
            values.extend(data[offset:offset + 3])
        columns.append(values)
    return columns


def verify_still(video: socket.socket, protect, record, clip, serial, output, timestamp):
    with av.open(str(clip)) as src:
        picture = next(src.decode(video=0))
        aspect = picture.width / picture.height
        expected = sample_columns(picture, aspect)
    assert any(max(col) - min(col) > 55 for col in expected), "Use a colored test picture"
    with av.open(str(clip)) as src:
        track = src.streams.video[0]
        keyframe = next(p for p in src.demux(track) if p.is_keyframe and p.size)
        video.sendall(record(1, track.codec_context.extradata, timestamp) +
                      record(0, protect(bytes(keyframe)), timestamp))
    end = time.monotonic() + 6
    while time.monotonic() < end:
        png = subprocess.check_output(["adb", "-s", serial, "exec-out", "screencap", "-p"])
        screen = av.CodecContext.create("png", "r").decode(av.Packet(png))[0]
        seen = sample_columns(screen, aspect, receiver=True)
        if screen.width > screen.height and all(
            sum(abs(a - b) for a, b in zip(want, got)) / len(want) < 30
            for want, got in zip(expected, seen)
        ):
            if output:
                output.with_stem(output.stem + "-still").write_bytes(png)
            print("PASS the first keyframe appeared while the sender was idle, before audio setup")
            return
        time.sleep(0.15)
    raise AssertionError("The receiver never displayed the isolated first mirror frame")
