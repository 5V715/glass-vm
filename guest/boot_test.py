#!/usr/bin/env python3
"""Boots the image in QEMU and checks the whole guest side: agent, input, desktop and video.

There is no GPU here, so this covers software rendering only.
"""
import json
import pathlib
import socket
import struct
import subprocess
import sys
import threading
import time

here = pathlib.Path(__file__).parent
sys.path.insert(0, str(here / "agent"))
import glassvm_agent as agent  # noqa: E402

OUT = here / "out"
WIDTH, HEIGHT = 960, 540


def connect(port, deadline):
    """QEMU accepts before the guest listens, so a connection only counts once data arrives."""
    while time.time() < deadline:
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=5)
            sock.settimeout(90)
            if port == agent.CONTROL_PORT:
                return sock, agent.read_msg(sock)
            agent.write_msg(sock, agent.START, struct.pack(">HHH", WIDTH, HEIGHT, 30))
            return sock, agent.read_msg(sock)
        except OSError:
            time.sleep(2)
    sys.exit(f"nothing answered on port {port}")


def snapshot(stream, name):
    path = OUT / name
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "h264", "-i", "pipe:0", "-update", "1", str(path)],
                   input=bytes(stream), check=True)
    raw = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-f", "rawvideo", "-pix_fmt", "gray", "-"],
                         capture_output=True, check=True).stdout
    assert len(raw) == WIDTH * HEIGHT, f"unexpected picture size {len(raw)}"
    return raw


def changed_share(a, b):
    return sum(abs(x - y) > 16 for x, y in zip(a, b)) / len(a)


qemu = subprocess.Popen([
    "qemu-system-aarch64", "-M", "virt", "-cpu", "cortex-a72", "-smp", "4", "-m", "3072",
    "-nographic", "-kernel", str(OUT / "vmlinuz"), "-initrd", str(OUT / "initrd.img"),
    "-drive", f"file={OUT / 'rootfs.img'},if=virtio,format=raw,snapshot=on",
    "-append", "root=/dev/vda rw console=ttyAMA0 glassvm.gpu=software glassvm.xkb=de glassvm.listen=tcp",
    "-netdev", "user,id=n,hostfwd=tcp:127.0.0.1:7000-:7000,hostfwd=tcp:127.0.0.1:7001-:7001",
    "-device", "virtio-net-pci,netdev=n",
], stdin=subprocess.DEVNULL, stdout=open(OUT / "console.log", "wb"), stderr=subprocess.STDOUT)
try:
    deadline = time.time() + 900
    control, (kind, hello) = connect(agent.CONTROL_PORT, deadline)
    assert kind == agent.HELLO
    info = json.loads(hello)
    print("HELLO", info)
    assert info["accelerated"] is False and info["renderer"] == "software (selected)"

    video, (kind, config) = connect(agent.VIDEO_PORT, deadline)
    assert kind == agent.CONFIG, (kind, config)
    stream, frames, problems = bytearray(config), [], []

    def receive():
        try:
            while True:
                message, payload = agent.read_msg(video)
                assert message == agent.FRAME, payload
                stream.extend(payload[9:])
                frames.append(time.time())
        except (OSError, AssertionError) as error:
            problems.append(error)

    threading.Thread(target=receive, daemon=True).start()

    def settle(minimum=1, quiet=6, limit=240):
        start, count = time.time(), len(frames)
        while time.time() < start + limit:
            time.sleep(1)
            assert not problems, problems
            if len(frames) >= count + minimum and time.time() - frames[-1] > quiet:
                return
        assert len(frames) >= count + minimum, "no new frames"

    def send(*events):
        agent.write_msg(control, agent.INPUT, b"".join(struct.pack(">HHi", *event) for event in events))

    settle(limit=120)
    before = snapshot(stream, "1-desktop.png")
    # Right-click on the empty desktop opens the menu: proves pointer input and damage-driven frames.
    send((agent.EV_REL, 0, -3000), (agent.EV_REL, 1, -3000))
    send((agent.EV_REL, 0, 300), (agent.EV_REL, 1, 100))
    send((agent.EV_KEY, 0x111, 1))
    send((agent.EV_KEY, 0x111, 0))
    settle()
    menu = snapshot(stream, "2-menu.png")
    share = changed_share(before, menu)
    print(f"menu changed {share:.1%} of the picture")
    assert share > 0.005, "right click did not open the menu"

    # Escape, then Super+Enter opens a terminal: proves the keyboard.
    for code, value in ((1, 1), (1, 0), (125, 1), (28, 1), (28, 0), (125, 0)):
        send((agent.EV_KEY, code, value))
        time.sleep(0.3)
    settle()
    terminal = snapshot(stream, "3-terminal.png")
    share = changed_share(before, terminal)
    print(f"terminal changed {share:.1%} of the picture")
    assert share > 0.05, "the terminal did not open"
    agent.write_msg(control, agent.TEXT, "echo Grüße aus glass-vm".encode())
    settle()
    snapshot(stream, "4-typed.png")

    agent.write_msg(control, agent.SHUTDOWN)
    qemu.wait(timeout=240)
    print("clean shutdown,", len(frames), "frames")
finally:
    if qemu.poll() is None:
        qemu.kill()
