#!/bin/bash
# Builds Debian's virtio_gpu driver with our patch. Usage: build.sh <kernel version> <output file>
set -euo pipefail
here="$(dirname "$(readlink -f "$0")")"
version="$1" output="$2"
tools="$(mktemp -d)"
trap 'umount -q "$tools/proc" || true; rm -rf --one-file-system "$tools"' EXIT

mmdebstrap --arch=arm64 --variant=apt --include="linux-headers-$version,linux-source-6.12,make,patch,xz-utils" \
  --keyring=/usr/share/keyrings/debian-archive-keyring.gpg \
  trixie "$tools" http://deb.debian.org/debian
mount -t proc proc "$tools/proc"

driver=linux-source-6.12/drivers/gpu/drm/virtio
chroot "$tools" tar -C /root -xf /usr/src/linux-source-6.12.tar.xz "$driver"
patch -d "$tools/root/linux-source-6.12" -p1 --fuzz=0 < "$here/virtio-gpu-release-pages.patch"
# Outside the kernel tree the trace header has to be found next to the sources.
sed -i 's|^#define TRACE_INCLUDE_PATH .*|#define TRACE_INCLUDE_PATH .|' "$tools/root/$driver/virtgpu_trace.h"
chroot "$tools" make -C "/lib/modules/$version/build" M="/root/$driver" ccflags-y="-I/root/$driver" modules
install -Dm644 "$tools/root/$driver/virtio-gpu.ko" "$output"
