#!/bin/bash
# Builds Debian's Vulkan driver for the phone's GPU with our patch.
# Usage: build.sh <version of Debian's mesa package> <output file>
set -euo pipefail
here="$(dirname "$(readlink -f "$0")")"
version="$1" output="$2"
tools="$(mktemp -d)"
trap 'umount -q "$tools/proc" || true; rm -rf --one-file-system "$tools"' EXIT

packages="dpkg-dev g++ patch meson ninja-build pkg-config bison flex glslang-tools python3-mako python3-yaml
  python3-packaging wayland-protocols libdrm-dev libwayland-dev libwayland-egl-backend-dev libx11-dev libx11-xcb-dev
  libxcb1-dev libxcb-dri3-dev libxcb-present-dev libxcb-randr0-dev libxcb-shm0-dev libxcb-sync-dev libxcb-xfixes0-dev
  libxshmfence-dev libxrandr-dev libexpat1-dev libudev-dev libzstd-dev zlib1g-dev"
mmdebstrap --arch=arm64 --variant=apt --include="$(echo $packages | tr ' ' ,)" \
  --keyring=/usr/share/keyrings/debian-archive-keyring.gpg \
  trixie "$tools" http://deb.debian.org/debian
mount -t proc proc "$tools/proc"
cp /etc/resolv.conf "$tools/etc/resolv.conf"

rm -f "$tools"/etc/apt/sources.list "$tools"/etc/apt/sources.list.d/*
cat > "$tools/etc/apt/sources.list.d/debian.sources" <<'END'
Types: deb deb-src
URIs: http://deb.debian.org/debian
Suites: trixie
Components: main
Signed-By: /usr/share/keyrings/debian-archive-keyring.gpg
END
chroot "$tools" apt-get update

mkdir "$tools/root/mesa"
chroot "$tools" sh -c "cd /root/mesa && apt-get source mesa=$version && mv mesa-*/ source"
patch -d "$tools/root/mesa/source" -p1 --fuzz=0 < "$here/wsi-drop-cpu-caches.patch"
chroot "$tools" meson setup /root/mesa/build /root/mesa/source -Dbuildtype=release -Db_ndebug=true \
  -Dvulkan-drivers=gfxstream -Dgallium-drivers= -Dplatforms=x11,wayland -Dopengl=false -Dgles1=disabled \
  -Dgles2=disabled -Degl=disabled -Dglx=disabled -Dgbm=disabled -Dllvm=disabled -Dvideo-codecs= -Dvulkan-layers= -Dtools=
chroot "$tools" ninja -C /root/mesa/build src/gfxstream/guest/vulkan/libvulkan_gfxstream.so
install -Dm644 "$tools/root/mesa/build/src/gfxstream/guest/vulkan/libvulkan_gfxstream.so" "$output"
strip "$output"
