#!/usr/bin/env bash
set -euo pipefail

# Set UDP2RAW_SOURCE_DIR to a local checkout to build without fetching sources.
target=$1
revision=bc148ce0c736450cb52f05475122bad32f230192
here=$(cd "$(dirname "$0")" && pwd)
bin=$(find "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME}" -name aarch64-linux-android29-clang++ -print -quit)
test -x "$bin"

scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
upstream=${UDP2RAW_SOURCE_DIR:-"$scratch/upstream"}
if [[ -z ${UDP2RAW_SOURCE_DIR:-} ]]; then
    git init -q "$upstream"
    git -C "$upstream" fetch -q --depth 1 https://github.com/wangyu-/udp2raw.git "$revision"
fi
mkdir "$scratch/src"
git -C "$upstream" archive "$revision" | tar -xf - -C "$scratch/src"
cd "$scratch/src"
git apply "$here/udp2raw-android.patch"
printf 'const char *gitversion = "%s";\n' "$revision" > git_version.h
"$bin" -std=c++11 -O2 -static-libstdc++ -pthread -Wl,-z,max-page-size=16384 -I. -isystem libev \
    main.cpp lib/md5.cpp lib/pbkdf2-sha1.cpp lib/pbkdf2-sha256.cpp encrypt.cpp \
    log.cpp network.cpp common.cpp connection.cpp misc.cpp fd_manager.cpp \
    client.cpp server.cpp lib/aes_faster_c/aes.cpp lib/aes_faster_c/wrapper.cpp my_ev.cpp \
    -landroid -o udp2raw
"${bin%/*}/llvm-strip" udp2raw
mkdir -p "$(dirname "$target")"
install -m 755 udp2raw "$target"
