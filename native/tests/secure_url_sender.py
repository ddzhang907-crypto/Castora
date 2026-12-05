"""Use pyatv's V2 URL player and a peer-restricted HLS origin on the physical receiver's LAN."""

import argparse
import asyncio
from ipaddress import IPv4Address
from pathlib import Path
import re
import sys
import threading

import pyatv
from pyatv.auth.hap_pairing import TRANSIENT_CREDENTIALS
from pyatv.const import Protocol
from pyatv.settings import AirPlayVersion, MrpTunnel
from pyatv.storage.memory_storage import MemoryStorage

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "scripts"))
from media_fixture import server


def use_condensed_playlist(origin, files):
    from hls_sender import condensed_fixture

    manifest = condensed_fixture(files, "/library%2Fowned?lease=A%2BB")

    class SignedOrigin(origin.RequestHandlerClass):
        def serve(self, send):
            if self.path == "/clip.m3u8":
                self.send_response(200)
                self.send_header("Content-Type", "application/vnd.apple.mpegurl")
                self.send_header("Content-Length", str(len(manifest)))
                self.end_headers()
                origin.requests.append((self.path, 0))
                if send:
                    self.wfile.write(manifest)
                return
            segment = re.fullmatch(
                r"/library%2Fowned/seq/(\d{3})/name/part\1\.ts\?lease=A%2BB", self.path
            )
            if not segment:
                self.send_error(404)
                return
            self.path = f"/part{segment[1]}.ts"
            super().serve(send)

    origin.RequestHandlerClass = SignedOrigin


async def play(args):
    receivers = await pyatv.scan(
        asyncio.get_running_loop(),
        hosts=[args.receiver],
        protocol={Protocol.AirPlay},
        timeout=4,
    )
    receiver = next(r for r in receivers if r.address == IPv4Address(args.receiver))
    storage = MemoryStorage()
    settings = await storage.get_settings(receiver)
    settings.protocols.raop.protocol_version = AirPlayVersion.V2
    settings.protocols.airplay.credentials = str(TRANSIENT_CREDENTIALS)
    settings.protocols.airplay.mrp_tunnel = MrpTunnel.Disable
    player = await pyatv.connect(
        receiver, asyncio.get_running_loop(), protocol=Protocol.AirPlay, storage=storage
    )
    origin = server(args.media, host=args.local, peer=args.receiver)
    if args.condensed:
        use_condensed_playlist(origin, args.media)
    thread = threading.Thread(target=origin.serve_forever, daemon=True)
    thread.start()
    try:
        url = f"http://{args.local}:{origin.server_port}/clip.m3u8"
        await asyncio.wait_for(player.stream.play_url(url, position=2), 45)
        paths = {name for name, _ in origin.requests}
        segments = len([p for p in paths if p.endswith(".ts")])
        assert "/clip.m3u8" in paths and segments >= 2, paths
        print(
            f"PASS independent pyatv V2 paired, pushed HLS, served {segments} "
            f"{'signed, expanded ' if args.condensed else ''}segments to Android and observed playback end"
        )
    finally:
        origin.shutdown()
        origin.server_close()
        thread.join()
        tasks = player.close()
        if tasks:
            await asyncio.gather(*tasks)
    if args.then_audio:
        from raop_sender import exercise

        await asyncio.wait_for(
            exercise(args.receiver, args.then_audio, args.serial, True), 55
        )
        print("PASS new live music session immediately after natural end of URL video")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("local")
    p.add_argument("receiver")
    p.add_argument("media", type=Path)
    p.add_argument(
        "--condensed",
        action="store_true",
        help="only serve segments at correctly expanded, signed HTTP paths",
    )
    p.add_argument(
        "--then-audio",
        type=Path,
        help="immediately stream this audio file after the video ends",
    )
    p.add_argument(
        "--serial", help="physical Android receiver for the audio output assertion"
    )
    args = p.parse_args()
    if args.then_audio and not args.serial:
        p.error("--then-audio needs --serial")
    asyncio.run(play(args))
