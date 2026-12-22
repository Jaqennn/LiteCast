#!/usr/bin/env bash
# Host-only integration test. Always start from the pinned upstream tree, even
# if Gradle previously applied patches in the submodule working directory.
set -euo pipefail
cpp=$(cd "$(dirname "$0")/.." && pwd)
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
git -C "$cpp/third_party/UxPlay" archive HEAD lib | tar -x -C "$work"
for patch in "$cpp"/patches/UxPlay/*.patch; do
    git -C "$work" apply --unidiff-zero "$patch"
done

lib="$work/lib"
plist="$cpp/third_party/libplist"
python3 "$cpp/../../../../tools/prepare_uxplay.py" "$lib" "$work/prepared"
gcc -std=gnu11 -g -fsanitize=address,undefined -ffunction-sections -fdata-sections -Wl,--gc-sections -pthread \
    -D_GNU_SOURCE -DPLIST_210 -DHAVE_STRNDUP -DPACKAGE_VERSION=\"2.6.0\" \
    -I"$cpp" -I"$work/prepared" -I"$lib" -I"$lib/llhttp" \
    -I"$plist/include" -I"$plist/src" -I"$plist/libcnary/include" \
    "$cpp/tests/airplay_session_test.c" \
    "$cpp/native_trace.c" \
    "$lib"/{airplay_video,byteutils,compat,http_request,http_response,logger,netutils,raop_ntp,utils}.c \
    "$lib"/llhttp/*.c "$plist"/src/*.c "$plist"/libcnary/node*.c -lm -o "$work/airplay-test"
"$work/airplay-test"
