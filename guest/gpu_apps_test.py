#!/usr/bin/env python3
"""Boots the image in "GPU for apps" mode in QEMU, with Mesa's CPU Vulkan driver in place of gfxstream.

It proves everything above the Vulkan driver: the layer, OpenGL on top of Vulkan, and frames that
reach a desktop without GPU buffers.
"""
import pathlib
import subprocess
import sys
import time

OUT = pathlib.Path(__file__).parent / "out"
CONSOLE = OUT / "console-gpu-apps.log"

with open(CONSOLE, "wb") as console:
    qemu = subprocess.Popen([
        "qemu-system-aarch64", "-M", "virt", "-cpu", "cortex-a72", "-smp", "4", "-m", "3072", "-nographic",
        "-kernel", str(OUT / "vmlinuz"), "-initrd", str(OUT / "initrd.img"),
        "-drive", f"file={OUT / 'rootfs.img'},if=virtio,format=raw,snapshot=on",
        "-append", "root=/dev/vda rw console=ttyAMA0 drm_kms_helper.fbdev_emulation=0 "
                   "glassvm.gpu=lavapipe-apps glassvm.listen=tcp glassvm.gputest=60",
        "-device", "virtio-gpu-pci",
    ], stdin=subprocess.DEVNULL, stdout=console, stderr=subprocess.STDOUT)
try:
    deadline = time.time() + 900
    while time.time() < deadline and qemu.poll() is None:
        time.sleep(2)
        text = CONSOLE.read_text(errors="replace")
        if "GPU test survived" in text:
            break
    else:
        sys.exit("the GPU test did not finish")
finally:
    qemu.kill()
lines = [line for line in text.splitlines() if "glassvm: " in line or "renderer string" in line or "FPS" in line]
print(*lines, sep="\n")
assert any("renderer string" in line and "zink" in line for line in lines), "OpenGL does not run on Vulkan"
assert any("FPS" in line for line in lines), "no frames were drawn"
