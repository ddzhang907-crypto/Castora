"""Stream an owned audio file with the independent pyatv RAOP sender to a chosen physical phone."""

import argparse
import asyncio
from ipaddress import IPv4Address
from pathlib import Path
import re
import subprocess

import pyatv
from pyatv.const import Protocol
from pyatv.auth.hap_pairing import TRANSIENT_CREDENTIALS
from pyatv.settings import AirPlayVersion
from pyatv.storage.memory_storage import MemoryStorage


async def exercise(host, file, serial, version2):
    adb = ["adb", "-s", serial]
    uid = re.search(
        rb"(?:appId|userId)=(\d+)",
        subprocess.check_output(
            [*adb, "shell", "dumpsys", "package", "app.castora.receiver.debug"]
        ),
    ).group(1)
    devices = await pyatv.scan(
        asyncio.get_running_loop(), hosts=[host], protocol={Protocol.RAOP}, timeout=4
    )
    receiver = next(d for d in devices if d.address == IPv4Address(host))
    storage = MemoryStorage()
    if version2:
        settings = await storage.get_settings(receiver)
        settings.protocols.raop.protocol_version = AirPlayVersion.V2
        settings.protocols.raop.credentials = str(TRANSIENT_CREDENTIALS)
    player = await pyatv.connect(
        receiver, asyncio.get_running_loop(), protocol=Protocol.RAOP, storage=storage
    )
    active = False
    try:
        streaming = asyncio.create_task(player.stream.stream_file(str(file)))
        while not streaming.done():
            audio = await asyncio.to_thread(
                subprocess.check_output, [*adb, "shell", "dumpsys", "audio"]
            )
            active |= any(
                b"u/pid:" + uid + b"/" in line and b"state:started" in line
                for line in audio.splitlines()
            )
            await asyncio.wait({streaming}, timeout=0.4)
        await streaming
        assert active, "Castora did not open audio output"
        print(
            f"PASS independent pyatv discovered RAOP, streamed {'V2 encrypted' if version2 else 'V1'} "
            "owned audio to the phone and completed teardown"
        )
    finally:
        tasks = player.close()
        if tasks:
            await asyncio.gather(*tasks)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("receiver")
    p.add_argument("file", type=Path)
    p.add_argument("--serial", required=True)
    p.add_argument(
        "--version2",
        action="store_true",
        help="select transient pairing and encrypted realtime audio on the sender",
    )
    a = p.parse_args()
    asyncio.run(
        asyncio.wait_for(exercise(a.receiver, a.file, a.serial, a.version2), 55)
    )
