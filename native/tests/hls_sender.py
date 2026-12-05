"""Serve an owned HLS presentation over AirPlay's sender-assisted reverse channel."""

import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.client import HTTPConnection
from pathlib import Path
import plistlib
import re
import socket
import subprocess
import threading
import time
import uuid
from urllib.parse import urlsplit

from airplay_wire import verify_discovery


def condensed_fixture(files, base):
    playlist = (files / "clip.m3u8").read_text(encoding="utf-8")
    dictionary = (
        f'#YT-EXT-CONDENSED-URL:BASE-URI="{base}",PREFIX="s/",PARAMS="seq,name"'
    )
    playlist = playlist.replace("#EXTM3U\n", f"#EXTM3U\n{dictionary}\n", 1)
    return re.sub(
        r"^part(\d{3})\.ts$", r"s/\1/part\1.ts", playlist, flags=re.M
    ).encode()


def exercise(host, port, files, serial, screenshot, ad_case=None):
    sid = str(uuid.uuid4())
    root = "mlhls://localhost/master.m3u8?item=owned&quality=source"
    seen = set()
    stopping = threading.Event()
    ended = threading.Event()
    stale = []
    intro = {"roots": 0, "probes": 0, "first_segment": None, "started": None}

    def request(path, body=None, expected=200, session=sid, method=None):
        with closing(HTTPConnection(host, port, timeout=5)) as http:
            headers = {"X-Apple-Session-ID": session}
            if body is not None:
                headers["Content-Type"] = "application/x-apple-binary-plist"
            http.request(
                method or ("GET" if body is None else "POST"),
                path,
                plistlib.dumps(body, fmt=plistlib.FMT_BINARY)
                if body is not None
                else None,
                headers,
            )
            reply = http.getresponse()
            payload = reply.read()
            assert reply.status == expected, (path, reply.status, expected)
            return plistlib.loads(payload) if payload else None

    def service(sock, stream):
        while not stopping.is_set():
            first = stream.readline()
            if not first:
                return
            assert first.startswith(b"POST /event ")
            headers = {}
            for line in iter(stream.readline, b"\r\n"):
                if not line:
                    raise EOFError("reverse closed")
                k, v = line.decode().split(":", 1)
                headers[k.lower()] = v.strip()
            event = plistlib.loads(stream.read(int(headers["content-length"])))
            assert headers["content-type"] == "text/x-apple-plist+xml"
            sock.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
            if (
                event.get("type") == "itemPlayedToEnd"
                and event.get("uuid") == "owned-intro"
            ):
                ended.set()
            if event.get("type") != "unhandledURLRequest":
                continue
            packet = event["request"]
            url = packet["FCUP_Response_URL"]
            parsed = urlsplit(url)
            name = parsed.path.rsplit("/", 1)[1]
            assert packet["FCUP_Response_Headers"]["X-Playback-Session-Id"] == sid
            probing = packet["FCUP_Response_RequestID"] >= 1 << 62
            testing_intro = ad_case and not ended.is_set()
            if testing_intro:
                intro["probes"] += int(probing)
            if url == root:
                if testing_intro:
                    intro["roots"] += 1
                    if intro["started"] is None:
                        intro["started"] = time.monotonic()
                    if probing:
                        clock = request("/playback-info")
                        assert clock["duration"] == 10 and clock["rate"] == 1, clock
                        if ad_case == "timeout":
                            continue  # Acknowledged reverse event, lost resource response.
                payload = b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=600000\nhttp://localhost/castora/clip.m3u8\n"
            elif name == "clip.m3u8":
                if testing_intro and (ad_case != "skip" or intro["roots"] < 3):
                    payload = (files / "clip.m3u8").read_bytes()
                else:
                    payload = condensed_fixture(
                        files, "http://localhost/media%2Fid?lease=a%2Bb"
                    )
            else:
                number = re.fullmatch(r"part(\d{3})\.ts", name)
                assert number, url
                if testing_intro and ad_case != "skip":
                    assert parsed.path == f"/castora/{name}" and not parsed.query, url
                else:
                    assert (
                        parsed.path == f"/media%2Fid/seq/{number[1]}/name/{name}"
                        and parsed.query == "lease=a%2Bb"
                    ), url
                if testing_intro and intro["first_segment"] is None:
                    intro["first_segment"] = time.monotonic()
                    if ad_case == "skip":
                        assert intro["roots"] == 3, intro
                payload = (files / name).read_bytes()
            params = {
                "FCUP_Response_URL": url,
                "FCUP_Response_RequestID": packet["FCUP_Response_RequestID"],
                "FCUP_Response_StatusCode": 0,
                "FCUP_Response_Data": payload,
            }
            action = {"type": "unhandledURLResponse", "params": params}
            if not seen:
                request("/action", action, expected=409, session=str(uuid.uuid4()))
                request(
                    "/action",
                    {
                        **action,
                        "params": {**params, "FCUP_Response_URL": root + "?old"},
                    },
                    expected=409,
                )
            request("/action", action)
            if not stale:
                request(
                    "/action", action
                )  # An acknowledged FCUP body may be retransmitted.
                stale.append(action)
            seen.add(name)

    with (
        socket.create_connection((host, port), timeout=10) as reverse,
        reverse.makefile("rb") as stream,
    ):
        reverse.sendall(
            (
                f"POST /reverse HTTP/1.1\r\nConnection: Upgrade\r\nUpgrade: PTTH/1.0\r\n"
                f"X-Apple-Session-ID: {sid}\r\nContent-Length: 0\r\n\r\n"
            ).encode()
        )
        assert b" 101 " in stream.readline()
        while stream.readline() != b"\r\n":
            pass
        with ThreadPoolExecutor(max_workers=1) as pool:
            task = pool.submit(service, reverse, stream)
            active_item = "owned-intro"
            try:
                request(
                    "/play",
                    {
                        "Content-Location": root,
                        "uuid": "owned-intro",
                        "Start-Position-Seconds": 15.0,
                        **(
                            {
                                "clientBundleID": "app.castora.fixture"
                                if ad_case == "other"
                                else "com.google.ios.youtube"
                            }
                            if ad_case
                            else {}
                        ),
                    },
                )
                if not ended.wait(13):
                    if task.done():
                        task.result()
                    raise AssertionError(
                        ("sender did not receive the real end-of-item event", seen)
                    )
                if ad_case:
                    elapsed = intro["first_segment"] - intro["started"]
                    if ad_case in ("disabled", "other"):
                        assert intro["probes"] == 0 and intro["roots"] == 1, intro
                    elif ad_case == "timeout":
                        assert intro["probes"] == 2 and 2.7 <= elapsed < 7, intro
                    else:
                        assert intro["roots"] == 3 and intro["probes"] == 5, intro
                    print(
                        f"PASS ad preflight {ad_case}: {intro['roots']} root reads, "
                        f"{intro['probes']} probes, first real segment at {elapsed:.2f}s"
                    )
                request("/rate?value=1", method="POST")
                assert request("/getProperty?enableTrack") is None
                assert request("/playback-info").get("readyToPlay") is False, (
                    "late rate restarted the completed intro"
                )
                request(
                    "/action",
                    {
                        "type": "playlistInsert",
                        "params": {
                            "item": {
                                "Content-Location": root,
                                "uuid": "owned-main",
                                "Start-Position-Seconds": 2.0,
                            }
                        },
                    },
                )
                active_item = "owned-main"
                request(
                    "/action",
                    {
                        "type": "playlistRemove",
                        "params": {"item": {"uuid": "owned-intro"}},
                    },
                )
                request("/action", stale[0], expected=410)
                request("/setProperty?textMarkupArray", {"value": []}, method="PUT")
                assert request("/getProperty?textMarkupArray")["value"] == []
                end = time.monotonic() + 18
                while time.monotonic() < end:
                    if task.done():
                        task.result()
                    clock = request("/playback-info")
                    if clock.get("rate") == 1 and clock.get("position", 0) >= 3:
                        break
                    time.sleep(0.2)
                else:
                    raise AssertionError(("renderer did not play", clock, seen))
                assert (
                    {"master.m3u8", "clip.m3u8", "part000.ts"}.issubset(seen)
                    and clock["duration"] >= 15
                    and clock["uuid"] == "owned-main"
                )
                if screenshot:
                    screenshot.write_bytes(
                        subprocess.check_output(
                            ["adb", "-s", serial, "exec-out", "screencap", "-p"]
                        )
                    )
                print(
                    f"PASS sender-assisted master, variant and {len(seen) - 2} signed, expanded segments; Android clock "
                    f"{clock['position']:.2f}/{clock['duration']:.2f}s; natural end, same-URL handoff, late removal and stale response isolation"
                )
            finally:
                stopping.set()
                removed = request(
                    "/action",
                    {
                        "type": "playlistRemove",
                        "params": {"item": {"uuid": active_item}},
                    },
                )
                assert removed == {"errorCode": 0}, removed
                reverse.shutdown(socket.SHUT_RDWR)
                task.result(timeout=6)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("local")
    p.add_argument("receiver")
    p.add_argument("fixtures", type=Path)
    p.add_argument("--serial")
    p.add_argument("--screenshot", type=Path)
    p.add_argument(
        "--ad-case",
        choices=("skip", "timeout", "disabled", "other"),
        help="Use owned ad/main fixtures; receiver's internal option must be enabled except for disabled",
    )
    args = p.parse_args()
    if args.screenshot and not args.serial:
        p.error("--screenshot requires --serial")
    port, _ = verify_discovery(args.local, args.receiver, True)
    exercise(
        args.receiver, port, args.fixtures, args.serial, args.screenshot, args.ad_case
    )
