"""Audit the Win7 baseline PE loader dependencies (no third-party Python packages).

This is a regression guard for known newer APIs, not a substitute for Win7 execution.
The optional modern capture DLL intentionally has a newer import baseline.
"""

from pathlib import Path
REPOSITORY_ROOT = Path(__file__).resolve().parents[2]

import argparse
import json
import struct
from pathlib import Path

WIN7_DLLS = {
    'kernel32.dll', 'user32.dll', 'gdi32.dll', 'gdiplus.dll', 'advapi32.dll',
    'ole32.dll', 'oleaut32.dll', 'shell32.dll', 'shlwapi.dll', 'comctl32.dll',
    'comdlg32.dll', 'uxtheme.dll', 'wtsapi32.dll', 'ws2_32.dll', 'iphlpapi.dll',
    'bcrypt.dll', 'crypt32.dll', 'secur32.dll', 'psapi.dll', 'ntdll.dll',
    'mf.dll', 'mfplat.dll', 'dxgi.dll', 'avrt.dll', 'winmm.dll', 'version.dll',
    'xmllite.dll', 'windowscodecs.dll',
}
NEWER_APIS = {
    'SetProcessDpiAwarenessContext', 'GetDpiForWindow', 'GetDpiForSystem',
    'AdjustWindowRectExForDpi', 'GetSystemMetricsForDpi', 'SetThreadDpiAwarenessContext',
    'MFCreateDXGIDeviceManager', 'MFCreateDXGISurfaceBuffer',
    'CreateDirect3D11DeviceFromDXGIDevice', 'RoInitialize', 'RoUninitialize',
    'RoGetActivationFactory', 'RoActivateInstance', 'WindowsCreateString',
    'GetSystemTimePreciseAsFileTime', 'WaitOnAddress', 'WakeByAddressSingle', 'WakeByAddressAll',
    'GetOverlappedResultEx', 'SetThreadDescription', 'GetThreadDescription',
    'GetCurrentPackageFullName', 'GetCurrentPackageId', 'GetSystemCpuSetInformation',
}


def inspect(path):
    data = Path(path).read_bytes()
    u16 = lambda offset: struct.unpack_from('<H', data, offset)[0]
    u32 = lambda offset: struct.unpack_from('<I', data, offset)[0]
    pe = u32(0x3c)
    if data[pe:pe + 4] != b'PE\0\0' or u16(pe + 4) != 0x8664:
        raise ValueError('Expected x64 PE')
    optional = pe + 24
    if u16(optional) != 0x20b:
        raise ValueError('Expected PE32+')
    section_start = optional + u16(pe + 20)
    sections = []
    for index in range(u16(pe + 6)):
        offset = section_start + 40 * index
        virtual_size, address, raw_size, raw = struct.unpack_from('<IIII', data, offset + 8)
        sections.append((address, max(virtual_size, raw_size), raw))

    def offset(rva):
        for address, size, raw in sections:
            if address <= rva < address + size:
                return raw + rva - address
        raise ValueError(f'Invalid PE address {rva:x}')

    def string(rva):
        start = offset(rva)
        return data[start:data.index(b'\0', start)].decode('ascii')

    imports = {}
    descriptor = offset(u32(optional + 112 + 8))
    while any(data[descriptor:descriptor + 20]):
        original, _, _, name, first = struct.unpack_from('<IIIII', data, descriptor)
        dll = string(name).lower()
        thunk = offset(original or first)
        symbols = []
        while True:
            entry = struct.unpack_from('<Q', data, thunk)[0]
            if not entry:
                break
            symbols.append(f'ordinal:{entry & 0xffff}' if entry >> 63 else string(entry + 2))
            thunk += 8
        imports[dll] = symbols
        descriptor += 20
    return {'subsystemVersion': [u16(optional + 48), u16(optional + 50)], 'imports': imports}


def audit(path):
    result = inspect(path)
    errors = []
    if result['subsystemVersion'] > [6, 1]:
        errors.append('Subsystem newer than Windows 7')
    for dll, symbols in result['imports'].items():
        if dll not in WIN7_DLLS:
            errors.append(f'Non-baseline DLL: {dll}')
        errors.extend(f'Newer API: {dll}!{symbol}' for symbol in symbols if symbol in NEWER_APIS)
    result['errors'] = errors
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('exe', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    result = audit(args.exe)
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, indent=2), encoding='utf-8')
    print(json.dumps({'subsystemVersion': result['subsystemVersion'],
                      'dlls': sorted(result['imports']), 'errors': result['errors']}, indent=2))
    raise SystemExit(bool(result['errors']))
