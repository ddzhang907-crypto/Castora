#!/usr/bin/env bash
set -euo pipefail
repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ "$(uname -s)" != Linux ]]; then
    echo 'Run this script in Ubuntu.' >&2
    exit 1
fi
sudo apt-get update
sudo apt-get install -y build-essential cmake ninja-build pkg-config python3 python3-venv git dpkg-dev file \
    qt6-base-dev qt6-base-dev-tools qt6-wayland qt6-tools-dev qt6-l10n-tools \
    libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev libglib2.0-dev libpulse-dev libx11-dev libxrandr-dev \
    gstreamer1.0-tools gstreamer1.0-plugins-base gstreamer1.0-plugins-good gstreamer1.0-plugins-bad \
    gstreamer1.0-plugins-ugly gstreamer1.0-libav gstreamer1.0-pipewire xdg-desktop-portal pulseaudio-utils
# Ubuntu 22.04's packaged CMake is too old for the pinned native build.
if ! cmake --version | python3 -c 'import re,sys; v=re.search(r"(\d+)\.(\d+)",sys.stdin.read()); sys.exit(0 if v and tuple(map(int,v.groups())) >= (3,25) else 1)'; then
    python3 -m venv "$repo_dir/build/linux-tools"
    "$repo_dir/build/linux-tools/bin/python" -m pip install 'cmake==3.31.6'
fi
echo 'Dependencies installed. Run: bash tools/build/build_linux.sh --test'
echo 'For Wayland, keep your desktop portal backend installed (Ubuntu GNOME: xdg-desktop-portal-gnome).'
