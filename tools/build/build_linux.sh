#!/usr/bin/env bash
set -euo pipefail
repo_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
configuration=Release
run_tests=false
package=false
for argument in "$@"; do
    case "$argument" in
        --debug) configuration=Debug ;;
        --test) run_tests=true ;;
        --package) package=true ;;
        *) echo "Unknown argument: $argument" >&2; exit 2 ;;
    esac
done
if [[ -x "$repo_dir/build/linux-tools/bin/cmake" ]]; then
    export PATH="$repo_dir/build/linux-tools/bin:$PATH"
fi
build_dir="$repo_dir/build/sender-linux"
cmake -S "$repo_dir/apps/sender-linux" -B "$build_dir" -G Ninja \
    -DCMAKE_BUILD_TYPE="$configuration" -DBUILD_TESTING=ON
cmake --build "$build_dir" --parallel "${XCAST_BUILD_JOBS:-4}"
if "$run_tests"; then ctest --test-dir "$build_dir" --output-on-failure; fi
if "$package"; then
    mkdir -p "$repo_dir/build/linux-release"
    cpack --config "$build_dir/CPackConfig.cmake" -B "$repo_dir/build/linux-release"
fi
