"""Validate the declared CMake graph and enforce portable source boundaries."""

from pathlib import Path
REPOSITORY_ROOT = Path(__file__).resolve().parents[2]

from pathlib import Path
import re

ROOT = REPOSITORY_ROOT


def model(root=ROOT):
    native = (root / 'native/xcast-sender/CMakeLists.txt').read_text(encoding='utf-8')
    app = (root / 'apps/sender-windows/CMakeLists.txt').read_text(encoding='utf-8')
    media = (root / 'native/media-sender/CMakeLists.txt').read_text(encoding='utf-8')
    dlna = (root / 'native/dlna-sender/CMakeLists.txt').read_text(encoding='utf-8')
    declarations = {}
    for text in (native, app, media, dlna):
        clean = re.sub(r'#[^\n]*', '', text)
        for name, args in re.findall(r'target_link_libraries\(\s*(\w+)\s+([^)]*)\)', clean):
            declarations[name] = [v for v in args.split() if v not in ('PUBLIC', 'PRIVATE', 'INTERFACE')]
    assert declarations['xcast_protocol'] == ['nlohmann_json::nlohmann_json'], 'Protocol gained a platform dependency'
    assert declarations['xcast_sender_core'] == ['xcast_protocol'], 'Core gained a platform dependency'
    assert declarations['xcast_windows'][:2] == ['xcast_sender_core', 'opus'], 'Windows composition edge changed'
    assert declarations['XCastSender'] == ['xcast_windows', 'media_source_windows', 'dlna_sender_windows', 'comctl32', 'comdlg32', 'shell32', 'wtsapi32', 'gdiplus', 'uxtheme'], 'Composition may link only declared sender adapters and desktop libraries'
    assert 'media_sender_core' not in declarations, 'Portable media core must have no platform/protocol dependency'
    assert declarations['sender_net_windows'] == ['media_sender_core', 'ws2_32', 'iphlpapi']
    assert declarations['media_source_windows'] == ['media_sender_core', 'sender_net_windows', 'bcrypt', 'ole32', 'shell32', 'uuid', 'windowscodecs', 'gdi32', 'user32']
    assert declarations['dlna_sender_windows'] == ['media_sender_core', 'sender_net_windows', 'xmllite', 'shlwapi', 'ole32']
    assert declarations['xcast_capture_modern'] == ['d3d11', 'dxgi', 'mfplat', 'mfuuid', 'windowsapp'], 'Modern capture must depend only on OS libraries'
    assert 'windowsapp' not in declarations['xcast_windows'], 'Win7 base must not link Windows Runtime umbrella libraries'
    assert 'xcast_capture_modern' not in declarations['XCastSender'] + declarations['xcast_windows'], 'Modern capture must be loaded dynamically'
    assert re.search(r'add_subdirectory\(\.\./\.\./native/xcast-sender\s', app), 'Missing native CMake composition'
    assert re.search(r'add_subdirectory\(\.\./opus/third_party/opus-1\.6\.1\s', native), 'Unexpected Opus source'
    return {name: ("apps/" + name if name == "sender-windows" else name) for name in ('native/xcast-sender', 'sender-windows', 'native/media-sender', 'native/dlna-sender')}, [
        ('sender-windows', 'native/xcast-sender', 'CMake / xcast_windows'),
        ('native/xcast-sender', 'native/opus', 'CMake / static opus (no JNI)'),
        ('sender-windows', 'native/media-sender', 'CMake / media_source_windows'),
        ('sender-windows', 'native/dlna-sender', 'CMake / dlna_sender_windows'),
        ('native/dlna-sender', 'native/media-sender', 'CMake / contracts + sender_net_windows'),
    ]


def check():
    model()
    portable = [*(ROOT / 'native/xcast-sender/src').glob('*.cpp'),
                *(ROOT / 'native/xcast-sender/include/xcast').glob('*.h')]
    forbidden = re.compile(r'^\s*#include\s*[<\"](?:windows\.h|winsock|wrl|winrt|d3d|dxgi|mfapi|platform\.h|xcast/windows\.h)', re.M | re.I)
    for path in portable:
        assert not forbidden.search(path.read_text(encoding='utf-8')), f'Platform dependency in portable source: {path}'
    for path in [*(ROOT / 'native/media-sender/src').glob('*.cpp'), *(ROOT / 'native/media-sender/include/media_sender').glob('*.h')]:
        body = path.read_text(encoding='utf-8')
        assert not forbidden.search(body), f'Platform dependency in portable media core: {path}'
        assert not re.search(r'#include.*(?:dlna_sender|xcast/|net\.h)', body), f'Concrete sender dependency in media core: {path}'
    for directory in ('native/media-sender', 'native/dlna-sender'):
        for path in (ROOT / directory).rglob('*.cpp'):
            assert not re.search(r'#include.*(?:xcast/|sender-windows|native/dlna/)', path.read_text(encoding='utf-8')), f'Mirror or receiver dependency in file casting: {path}'
    page = (ROOT / 'apps/sender-windows/src/media_page.cpp').read_text(encoding='utf-8')
    assert not re.search(r'#include.*(?:dlna_sender|media_sender/windows|net\.h|media_composition)', page), 'Media view must receive contracts from composition'
    for path in (ROOT / 'native/xcast-sender/src/windows').glob('*.cpp'):
        if path.name != 'capture_modern.cpp':
            assert not re.search(r'#include\s*[<\"](?:winrt/|windows.graphics.)', path.read_text(encoding='utf-8')), f'WinRT leaked into baseline: {path}'
    print('PASS: Windows CMake graph and portable protocol/core boundaries')


if __name__ == '__main__':
    check()
