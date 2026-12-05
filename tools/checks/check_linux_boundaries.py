"""Enforce Linux composition and platform-free shared XCast session/runtime boundaries."""

from pathlib import Path
REPOSITORY_ROOT = Path(__file__).resolve().parents[2]

from pathlib import Path
import re

ROOT = REPOSITORY_ROOT


def model(root=ROOT):
    app = (root / 'apps/sender-linux/CMakeLists.txt').read_text(encoding='utf-8')
    native = (root / 'native/xcast-sender/CMakeLists.txt').read_text(encoding='utf-8')
    assert re.search(r'add_subdirectory\(\.\./\.\./native/xcast-sender\s', app)
    assert re.search(r'target_link_libraries\(xcast-sender PRIVATE xcast_linux Qt6::Widgets Qt6::DBus\)', app)
    assert re.search(r'target_link_libraries\(xcast_linux PUBLIC xcast_sender_core PRIVATE opus', native)
    return {'sender-linux': 'apps/sender-linux'}, [
        ('sender-linux', 'native/xcast-sender', 'CMake / xcast_linux'),
    ]


def check():
    model()
    native = ROOT / 'native/xcast-sender'
    portable = list((native / 'src').glob('*.cpp')) + [
        path for path in (native / 'include/xcast').glob('*.h') if path.name not in ('linux.h', 'windows.h')]
    forbidden = re.compile(r'^\s*#include\s*[<"](?:windows|winsock|X11/|gst/|pulse/|gio/|Q[A-Z]|sys/|unistd|xcast/(?:linux|windows)\.h)', re.M)
    for path in portable:
        assert not forbidden.search(path.read_text(encoding='utf-8')), f'Platform dependency: {path}'
    for path in (ROOT / 'apps/sender-linux/src').glob('*.cpp'):
        assert not re.search(r'#include\s*[<"](?:gst/|pulse/|X11/)', path.read_text(encoding='utf-8')), f'Media bypasses runtime: {path}'
    print('PASS: Linux composition and portable protocol/session boundaries')


if __name__ == '__main__':
    check()
