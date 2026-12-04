"""Check APK alignment of every native library and the release ABIs of the receiver."""
from pathlib import Path
import struct
import sys
import zipfile

def verify(apk):
    abis = {"libcastora_dlna_jni.so":set(), "libcastora_airplay_jni.so":set()}
    with zipfile.ZipFile(apk) as archive, open(apk, "rb") as raw:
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
            assert loads and min(loads) >= 16384, f"Unaligned ELF {entry.filename}: {loads}"
            print(f"{abi}/{name} LOAD alignment {min(loads)}")
    for name,found in abis.items():
        assert found == {"armeabi-v7a", "arm64-v8a", "x86", "x86_64"}, f"Missing ABI for {name}: {found}"

if __name__ == "__main__":
    verify(Path(sys.argv[1]))
