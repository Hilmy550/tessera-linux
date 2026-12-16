#!/usr/bin/env bash
# Copyright (C) 2026 Daryan Kamaran Karim
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Builds the VirGL rendering server (virglrenderer + libepoxy) for Android with the NDK and
# stages libvirgl-server.so, libvirglrenderer.so, and libepoxy.so into
# build/virgl/jniLibs/<abi>/ (bundled into the APK by app/build.gradle.kts; builds without it
# fall back to Turnip-only on Adreno or software rendering elsewhere).
#
# Runs on any Android GPU (MediaTek/Mali, Exynos, Tensor, Adreno) by forwarding guest Mesa
# virpipe OpenGL calls over a Unix socket to Android's native EGL/GLES stack.
#
#   scripts/gpu/build-virgl.sh
#   ABIS=arm64-v8a scripts/gpu/build-virgl.sh
#
# Env: ANDROID_NDK_HOME (or ANDROID_HOME + NDK_VERSION), ABIS, JOBS.
set -euo pipefail

VIRGL_VERSION=1.3.0
VIRGL_SHA256=56170f8caa1bb642a2624b649e3bcca095ec2834814e5c308efc8a85a709e4ce
EPOXY_VERSION=1.5.10
EPOXY_SHA256=a7ced37f4102b745ac86d6a70a9da399cc139ff168ba6b8002b4d8d43c900c15
API=24

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
WORK="$ROOT/build/virgl-work"
OUT="$ROOT/build/virgl/jniLibs"
ABIS="${ABIS:-arm64-v8a armeabi-v7a x86_64}"
JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || nproc 2>/dev/null || echo 4)}"

NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-}/ndk/${NDK_VERSION:-29.0.14206865}}"
[ -d "$NDK" ] || { echo "NDK not found at '$NDK'; set ANDROID_NDK_HOME" >&2; exit 1; }
command -v meson >/dev/null 2>&1 || { echo "meson is required" >&2; exit 1; }
command -v ninja >/dev/null 2>&1 || { echo "ninja is required" >&2; exit 1; }
HOST_PKGCONF=$(command -v pkg-config || command -v pkgconf || true)
[ -n "$HOST_PKGCONF" ] || { echo "pkg-config (or pkgconf) is required" >&2; exit 1; }

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64; EXE=.exe ;;
  Darwin) HOST=darwin-x86_64; EXE= ;;
  *) HOST=linux-x86_64; EXE= ;;
esac
BIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
AR="$BIN/llvm-ar$EXE"
STRIP="$BIN/llvm-strip$EXE"

sha256() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }

fetch() { # url sha256 dest-dir
  local url=$1 sum=$2 dest=$3 file="$WORK/dl/$(basename "$1")"
  mkdir -p "$WORK/dl"
  [ -f "$file" ] || curl -fsSL "$url" -o "$file"
  [ "$(sha256 "$file")" = "$sum" ] || { echo "checksum mismatch for $file" >&2; rm -f "$file"; exit 1; }
  rm -rf "$dest"
  mkdir -p "$dest"
  tar -xzf "$file" -C "$dest" --strip-components=1
}

fetch "https://github.com/anholt/libepoxy/archive/refs/tags/${EPOXY_VERSION}.tar.gz" "$EPOXY_SHA256" "$WORK/src/libepoxy"
fetch "https://gitlab.freedesktop.org/virgl/virglrenderer/-/archive/virglrenderer-${VIRGL_VERSION}/virglrenderer-virglrenderer-${VIRGL_VERSION}.tar.gz" "$VIRGL_SHA256" "$WORK/src/virglrenderer"

for p in "$HERE"/virgl-patches/*.patch; do
  [ -e "$p" ] || continue
  patch -p1 --quiet -d "$WORK/src/virglrenderer" < "$p"
done

build_abi() {
  local abi=$1 target cpu_family cpu
  case "$abi" in
    arm64-v8a)
      target=aarch64-linux-android$API
      cpu_family=aarch64
      cpu=armv8-a
      ;;
    armeabi-v7a)
      target=armv7a-linux-androideabi$API
      cpu_family=arm
      cpu=armv7-a
      ;;
    x86_64)
      target=x86_64-linux-android$API
      cpu_family=x86_64
      cpu=x86-64
      ;;
    *) echo "unsupported ABI $abi" >&2; exit 1 ;;
  esac

  local B="$WORK/build/$abi"
  local STAGE="$WORK/stage/$abi"
  local PREFIX="/opt/tessera-virgl"
  rm -rf "$B" "$STAGE"
  mkdir -p "$B" "$STAGE"
  echo "== VirGL $abi ($target)"

  local PC="$B/pkg-config"
  cat > "$PC" <<EOF
#!/bin/sh
export PKG_CONFIG_DIR=
export PKG_CONFIG_LIBDIR="$STAGE$PREFIX/lib/pkgconfig"
exec "$HOST_PKGCONF" "\$@"
EOF
  chmod +x "$PC"

  cat > "$B/android.cross" <<EOF
[binaries]
c = '$BIN/$target-clang$EXE'
cpp = '$BIN/$target-clang++$EXE'
ar = '$AR'
strip = '$STRIP'
pkg-config = '$PC'

[built-in options]
c_link_args = ['-Wl,-rpath,\$ORIGIN']
cpp_link_args = ['-Wl,-rpath,\$ORIGIN']

[host_machine]
system = 'android'
cpu_family = '$cpu_family'
cpu = '$cpu'
endian = 'little'
EOF

  meson setup "$B/epoxy" "$WORK/src/libepoxy" \
    --cross-file "$B/android.cross" \
    --prefix="$PREFIX" --libdir=lib --buildtype=release \
    -Degl=yes -Dglx=no -Dx11=false -Dtests=false
  DESTDIR="$STAGE" ninja -C "$B/epoxy" -j "$JOBS" install

  meson setup "$B/virgl" "$WORK/src/virglrenderer" \
    --cross-file "$B/android.cross" \
    --prefix="$PREFIX" --libdir=lib --buildtype=release \
    -Dplatforms=egl
  DESTDIR="$STAGE" ninja -C "$B/virgl" -j "$JOBS" install

  mkdir -p "$OUT/$abi"
  cp "$STAGE$PREFIX/bin/virgl_test_server" "$OUT/$abi/libvirgl-server.so"
  cp "$STAGE$PREFIX/lib/libvirglrenderer.so" "$OUT/$abi/libvirglrenderer.so"
  cp "$STAGE$PREFIX/lib/libepoxy.so" "$OUT/$abi/libepoxy.so"
  "$STRIP" --strip-unneeded "$OUT/$abi/"*.so
  ls -lh "$OUT/$abi/"
}

rm -rf "$OUT"
for abi in $ABIS; do build_abi "$abi"; done
