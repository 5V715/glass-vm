#!/usr/bin/env python3
"""Boots the image in "GPU for apps" mode in QEMU, with Mesa's CPU Vulkan driver in place of gfxstream.

It proves everything above the Vulkan driver: the layer, OpenGL on top of Vulkan, and frames that
reach a desktop without GPU buffers.

With "firefox" as argument it runs the comparison of Firefox's pictures, see glassvm-firefox.
"""
import base64
import pathlib
import re
import subprocess
import sys
import time

OUT = pathlib.Path(__file__).parent / "out"


def test(level, end="GPU test survived\n", limit=300):
    path = OUT / f"console-gpu-apps-{level}.log"
    with open(path, "wb") as console:
        qemu = subprocess.Popen([
            "qemu-system-aarch64", "-M", "virt", "-cpu", "cortex-a72", "-smp", "4", "-m", "3072", "-nographic",
            "-kernel", str(OUT / "vmlinuz"), "-initrd", str(OUT / "initrd.img"),
            "-drive", f"file={OUT / 'rootfs.img'},if=virtio,format=raw,snapshot=on",
            "-append", "root=/dev/vda rw console=ttyAMA0 loglevel=4 drm_kms_helper.fbdev_emulation=0 printk.devkmsg=on "
                       f"glassvm.gpu=lavapipe-apps glassvm.vk={level} glassvm.listen=tcp glassvm.gputest=25",
            "-device", "virtio-gpu-pci",
        ], stdin=subprocess.DEVNULL, stdout=console, stderr=subprocess.STDOUT)
    text = ""
    try:
        deadline = time.time() + limit
        while time.time() < deadline and qemu.poll() is None and end not in text.replace("\r", ""):
            time.sleep(2)
            text = path.read_text(errors="replace")
    finally:
        qemu.kill()
    lines = [line for line in text.splitlines() if "glassvm: " in line or "FPS" in line]
    for name in set(re.findall(r"png (\S+) 0 ", text)):
        pieces = re.findall(rf"png {name} (\d+) ([A-Za-z0-9+/=]+)", text)
        (OUT / f"way-{name}.png").write_bytes(base64.b64decode("".join(piece for _, piece in pieces) + "==="))
    if "Chromium" in end:
        print(*[line for line in lines if "Firefox" in line or "Chromium" in line or "gltest" in line], sep="\n")
        return bool(re.search(r"Firefox test: gpu: 0\.\d+% wrong\s", text)) and "Firefox test: chosen: gpu" in text \
            and "Chromium test: chosen: software" not in text and "WRONG" not in text \
            and all(f"gltest {api}: window with partial redraws: ok" in text for api in ("gles", "gl"))
    calls = [line for line in text.splitlines() if "] vk " in line]
    print(f"---- {level}", *lines, f"{len(calls)} recorded calls, for example:", *calls[:3], sep="\n")
    print(*[line for line in calls if "CreateShaderModule bytes" in line][:2], sep="\n")
    return (any("app sees: " in line and "zink" in line for line in lines) and any("FPS" in line for line in lines)
            and any("CreateSwapchainKHR" in line for line in calls))


if sys.argv[1:] == ["firefox"]:
    sys.exit(not test("safe", "Chromium test: chosen:", 2100))
failed = [level for level in ("safe", "basic", "plain") if not test(level)]
if failed:
    sys.exit(f"OpenGL does not work with: {failed}")
