"""Check native library alignment and supported ABIs for a Castora APK."""
import argparse
import hashlib
from pathlib import Path
import struct
import zipfile

# Android uses 4 KB pages on 32-bit ABIs. Only these exact, externally built
# runtimes use that alignment. Every library we link and every 64-bit ELF
# keeps the 16 KB gate. ZIP offsets are checked independently for all ABIs.
VENDOR_32BIT = {
    ("armeabi-v7a", "libc++_shared.so"): "af383654daf4cf0829615460419a180f84edd9d8bf51aa0f81ed0db811bf8491",
    ("x86", "libc++_shared.so"): "1b9fba4282c5a043994aa023c0a274b580534c5d72916cae7b42bec4e1a27d70",
    ("armeabi-v7a", "libjingle_peerconnection_so.so"): "1ca9032de8b1e96a264c30c1bef3e9d35392a69804e66ccaa54f6b23200a7aa3",
}

def verify(apk, sender=False, variant=None):
    full = {"armeabi-v7a", "arm64-v8a", "x86", "x86_64"}
    required = {name: full for name in ("libcastora_dlna_jni.so", "libcastora_airplay_jni.so",
                                        "libxcast_udp.so", "libxcast_opus_jni.so", "libxcast_audio_output_jni.so", "liboboe.so")}
    required["libjingle_peerconnection_so.so"] = full - {"x86"}
    if variant == "system":
        required["libmiracast_udp.so"] = full
    if sender:
        required = {"libxcast_opus_jni.so": full - {"x86"}}
    abis = {name: set() for name in required}
    with zipfile.ZipFile(apk) as archive, open(apk, "rb") as raw:
        for path in archive.namelist():
            filename = path.rsplit("/", 1)[-1].lower()
            assert filename != "receiver.identity" and not ("/" + path.lower()).endswith("/hdcp/identity.bin"), "Device identity packaged in APK"
            assert not filename.endswith((".jks", ".keystore")), "Signing keystore packaged in APK"
        if variant == "standard":
            manifest = archive.read("AndroidManifest.xml")
            for permission in ("android.permission.CONFIGURE_WIFI_DISPLAY", "android.permission.NETWORK_SETTINGS",
                               "android.permission.NETWORK_STACK", "android.permission.OVERRIDE_WIFI_CONFIG",
                               "android.permission.MANAGE_WIFI_NETWORK_SELECTION"):
                assert all(permission.encode(enc) not in manifest for enc in ("utf-8", "utf-16le")), permission
            for name in archive.namelist():
                assert not name.endswith("/libmiracast_udp.so"), name
                if name.endswith(".dex"):
                    assert b"Lcom/echo/xcast/miracast/" not in archive.read(name), name
        elif variant == "system":
            for name in archive.namelist():
                if name.endswith(".dex"):
                    assert b"Lcom/echo/xcast/miracast/source/" not in archive.read(name), "Test sender packaged in receiver"
        for entry in archive.infolist():
            if not entry.filename.startswith("lib/") or not entry.filename.endswith(".so"):
                continue
            _, abi, name = entry.filename.split("/")
            if name in abis:
                abis[name].add(abi)
            if entry.compress_type == zipfile.ZIP_STORED:
                raw.seek(entry.header_offset + 26)
                name_size, extra_size = struct.unpack("<HH", raw.read(4))
                offset = entry.header_offset + 30 + name_size + extra_size
                assert offset % 16384 == 0, f"Unaligned ZIP member {entry.filename}"
            data = archive.read(entry)
            assert data[:4] == b"\x7fELF" and data[5] == 1, entry.filename
            is64 = data[4] == 2
            phoff = struct.unpack_from("<Q" if is64 else "<I", data, 32 if is64 else 28)[0]
            size, count = struct.unpack_from("<HH", data, 54 if is64 else 42)
            loads = []
            for i in range(count):
                header = phoff + size*i
                if struct.unpack_from("<I",data,header)[0] == 1:
                    loads.append(struct.unpack_from("<Q" if is64 else "<I",data,header+(48 if is64 else 28))[0])
            expected = 16384
            if not is64 and (abi, name) in VENDOR_32BIT and min(loads, default=0) < expected:
                assert hashlib.sha256(data).hexdigest() == VENDOR_32BIT[abi, name], f"Unreviewed vendor binary {entry.filename}"
                expected = 4096
            assert loads and min(loads) >= expected, f"Unaligned ELF {entry.filename}: {loads}"
            print(f"{abi}/{name} LOAD alignment {min(loads)}")
    for name,found in abis.items():
        assert found == required[name], f"Missing ABI for {name}: {found}"

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--sender", action="store_true")
    parser.add_argument("--variant", choices=("standard", "system"))
    args = parser.parse_args()
    verify(args.apk, args.sender, args.variant)
