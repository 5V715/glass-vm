#!/usr/bin/env python3
"""Boots the image in QEMU and checks the guest side: agent, input, desktop and shared memory.

The VM's memory is a file here, so the picture is read the way the Android app reads it: raw
pixels from the region the guest writes. There is no GPU, so this covers software rendering only.

With "firefox" as argument it checks a web page instead. Firefox then renders like with a GPU, but
with Mesa's CPU Vulkan driver in place of the phone's.
"""
import json
import mmap
import pathlib
import socket
import struct
import subprocess
import sys
import threading
import time

import numpy as np
from PIL import Image

here = pathlib.Path(__file__).parent
sys.path.insert(0, str(here / "agent"))
import glassvm_agent as agent  # noqa: E402
import fake_phone  # noqa: E402
import glassvm_files  # noqa: E402
import tempfile  # noqa: E402

FIREFOX = sys.argv[1:] == ["firefox"]
OUT = here / "out"
CONSOLE = OUT / ("console-firefox.log" if FIREFOX else "console.log")
GRAPHICS = "lavapipe-apps glassvm.vk=safe glassvm.gputest=0 printk.devkmsg=on" if FIREFOX else "software"
MIB = 1 << 20
MEMORY, REGION, TOP_GAP = 3072 * MIB, 72 * MIB, 4 * MIB
RAM_BASE = 0x40000000  # QEMU's; crosvm uses 0x80000000
OFFSET = MEMORY - TOP_GAP - REGION
RAM_FILE = pathlib.Path("/dev/shm/glassvm-ram")


class Screen:
    def __init__(self, memory):
        self.memory = memory
        self.last = 0

    def header(self):
        """The fixed fields, then the frame number. See guest/present/scfb.h."""
        return struct.unpack_from("<9I", self.memory, OFFSET) + struct.unpack_from("<Q", self.memory, OFFSET + 256)

    def settle(self, quiet=6, limit=300):
        """Waits for a new frame and then for the picture to stay still."""
        start = time.time()
        changed = None
        while time.time() < start + limit:
            time.sleep(0.5)
            check()
            header = self.header()
            if header[0] == 0x42464353 and header[8] & 1 and header[9] != self.last:
                self.last, changed = header[9], time.time()
            elif changed and time.time() - changed > quiet:
                return
        assert changed, "no new frame in the shared memory"

    def picture(self, name, size):
        _, _, width, height, stride, fourcc, first, second, _, seq = self.header()
        assert (width, height) == size, f"the desktop is {width}x{height}, not {size}"
        assert fourcc in (0x34325258, 0x34324258), hex(fourcc)
        start = OFFSET + (second if seq & 1 else first)
        rows = np.frombuffer(self.memory[start:start + stride * height], np.uint8)
        pixels = rows.reshape(height, stride)[:, :width * 4].reshape(height, width, 4)[:, :, :3]
        if fourcc == 0x34325258:
            pixels = pixels[:, :, ::-1]
        Image.fromarray(pixels.copy()).save(OUT / name)
        return pixels.astype(int)


def changed_share(a, b):
    return float((np.abs(a - b).max(axis=2) > 16).mean())


with open(RAM_FILE, "wb") as file:
    file.truncate(MEMORY)
ram = open(RAM_FILE, "r+b")
screen = Screen(mmap.mmap(ram.fileno(), MEMORY))

qemu = subprocess.Popen([
    "qemu-system-aarch64", "-M", "virt,memory-backend=ram", "-cpu", "cortex-a72", "-smp", "4",
    "-m", str(MEMORY // MIB), "-object", f"memory-backend-file,id=ram,size={MEMORY},mem-path={RAM_FILE},share=on",
    "-nographic", "-kernel", str(OUT / "vmlinuz"), "-initrd", str(OUT / "initrd.img"),
    "-drive", f"file={OUT / 'rootfs.img'},if=virtio,format=raw,snapshot=on",
    "-append", f"root=/dev/vda rw console=ttyAMA0 mem={OFFSET // MIB}M drm_kms_helper.fbdev_emulation=0 glassvm.gpu={GRAPHICS} glassvm.xkb=de "
               f"glassvm.listen=tcp glassvm.fb={RAM_BASE + OFFSET:#x} glassvm.fbsize={REGION:#x}",
    "-netdev", f"user,id=n,hostfwd=tcp:127.0.0.1:{agent.CONTROL_PORT}-:{agent.CONTROL_PORT}"
               f",hostfwd=tcp:127.0.0.1:{agent.AUDIO_PORT}-:{agent.AUDIO_PORT}"
               f",hostfwd=tcp:127.0.0.1:{glassvm_files.FILES_PORT}-:{glassvm_files.FILES_PORT}",
    "-device", "virtio-net-pci,netdev=n",
    "-device", "virtio-gpu-pci",  # software mode on the phone also has a plain 2D device
], stdin=subprocess.DEVNULL, stdout=open(CONSOLE, "wb"), stderr=subprocess.STDOUT)
errors = []


def check():
    assert not errors, errors
    assert qemu.poll() is None, "QEMU ended"


def connect():
    """QEMU accepts before the guest listens, so a connection only counts once data arrives."""
    deadline = time.time() + 900
    while time.time() < deadline:
        check()
        try:
            sock = socket.create_connection(("127.0.0.1", agent.CONTROL_PORT), timeout=5)
            sock.settimeout(60)
            kind, hello = agent.read_msg(sock)
            assert kind == agent.HELLO
            sock.settimeout(None)
            return sock, json.loads(hello)
        except OSError:
            time.sleep(2)
    sys.exit("the guest agent did not answer")


# Plays the app's side of the shared folder with a local one.
phone_folder = tempfile.TemporaryDirectory()
pathlib.Path(phone_folder.name, "vom-telefon.txt").write_text("Grüße vom Telefon\n")


def share_folder():
    last = None
    while qemu.poll() is None:
        try:
            with socket.create_connection(("127.0.0.1", glassvm_files.FILES_PORT), timeout=5) as sock:
                sock.settimeout(None)
                fake_phone.serve(sock, phone_folder.name)  # QEMU accepts before the guest listens
                problem = "the guest closed the connection"
        except Exception as error:  # noqa: BLE001 - a broken fake phone must show up in the log
            problem = repr(error)
        if problem != last:
            print("shared folder:", problem, flush=True)
            last = problem
        time.sleep(2)


threading.Thread(target=share_folder, daemon=True).start()

try:
    control, info = connect()
    print("HELLO", info)
    assert FIREFOX or (info["accelerated"] is False and info["renderer"] == "software (selected)")

    console = CONSOLE.read_text(errors="replace")
    assert "GPU memory release: not needed" in console, "the patched GPU driver is not loaded"

    clips = []

    def receive():
        try:
            while True:
                message = agent.read_msg(control)
                (clips if message[0] == agent.GUEST_CLIPBOARD else errors).append(message)
        except OSError:
            pass

    threading.Thread(target=receive, daemon=True).start()

    def send(*events):
        agent.write_msg(control, agent.INPUT, b"".join(struct.pack(">HHi", *event) for event in events))

    def start(width, height):
        agent.write_msg(control, agent.START, struct.pack(">HHH", width, height, 60))

    def firefox():
        """Opens a page, then moves the pointer across it. The page has to stay as it is."""
        start(1280, 720)
        screen.settle()
        for code, value in ((125, 1), (28, 1), (28, 0), (125, 0)):
            send((agent.EV_KEY, code, value))
            time.sleep(0.3)
        screen.settle()
        page = ('<body style="margin:0;background:linear-gradient(90deg,#3060c0 50%,#c06030 50%)">'
                '<h1 style="color:white;font-size:90px">Glass VM</h1></body>')
        agent.write_msg(control, agent.TEXT, f"echo '{page}' > p.html; GLASSVM_VK_TRACE=firefox-esr glassvm-firefox --mode gpu file://$PWD/p.html".encode())
        time.sleep(5)
        send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))

        def page_share(pixels):
            near = lambda colour: (np.abs(pixels - colour).max(axis=2) <= 8)  # noqa: E731
            return near((0x30, 0x60, 0xC0))[:, :640].mean() / 2 + near((0xC0, 0x60, 0x30))[:, 640:].mean() / 2

        deadline = time.time() + 600
        while True:
            time.sleep(5)
            check()
            first = screen.picture("firefox-1.png", (1280, 720))
            if page_share(first) > 0.85:
                break
            assert time.time() < deadline, f"the page covers {page_share(first):.1%} of the picture"
        time.sleep(10)
        first = screen.picture("firefox-1.png", (1280, 720))
        for step in range(60):
            send((agent.EV_REL, 0, 12 if step % 20 < 10 else -10), (agent.EV_REL, 1, -6 if step < 30 else 6))
            time.sleep(0.1)
        time.sleep(5)
        second = screen.picture("firefox-2.png", (1280, 720))
        share = changed_share(first, second)
        print(f"Firefox: the page covers {page_share(second):.1%}, the pointer changed {share:.2%}")
        assert page_share(second) > 0.85 and share < 0.01, "the page or the pointer is drawn wrong"
        # The kernel log has the recorded calls.
        assert "QueuePresentKHR" in CONSOLE.read_text(errors="replace"), "Firefox did not use the GPU"

    if FIREFOX:
        firefox()
        sys.exit()

    start(960, 540)
    screen.settle()
    screen.picture("0-first-size.png", (960, 540))
    # Glasses with another resolution are plugged in.
    start(1280, 720)
    screen.settle()
    size = (1280, 720)
    before = screen.picture("1-desktop.png", size)
    # The wallpaper colour shows that rows, stride and colour order are right, not just that pixels arrive.
    wallpaper = (np.abs(before - (0x0B, 0x2A, 0x33)).max(axis=2) <= 2).mean()
    print(f"wallpaper covers {wallpaper:.1%} of the picture")
    colours, counts = np.unique(before[::4, ::4].reshape(-1, 3), axis=0, return_counts=True)
    for index in counts.argsort()[::-1][:5]:
        print("  colour", "#%02x%02x%02x" % tuple(colours[index]), f"{counts[index] / counts.sum():.1%}")
    print("  header", [hex(value) for value in screen.header()])
    assert wallpaper > 0.85, "the desktop does not look as expected"

    # Right-click on the empty desktop opens the menu: proves pointer input.
    send((agent.EV_REL, 0, -4000), (agent.EV_REL, 1, -4000))
    send((agent.EV_REL, 0, 400), (agent.EV_REL, 1, 150))
    send((agent.EV_KEY, 0x111, 1))
    send((agent.EV_KEY, 0x111, 0))
    screen.settle()
    share = changed_share(before, screen.picture("2-menu.png", size))
    print(f"menu changed {share:.1%} of the picture")
    assert share > 0.005, "right click did not open the menu"

    # Escape, then Super+Enter opens a terminal: proves the keyboard.
    for code, value in ((1, 1), (1, 0), (125, 1), (28, 1), (28, 0), (125, 0)):
        send((agent.EV_KEY, code, value))
        time.sleep(0.3)
    screen.settle()
    terminal = screen.picture("3-terminal.png", size)
    share = changed_share(before, terminal)
    print(f"terminal changed {share:.1%} of the picture")
    assert share > 0.05, "the terminal did not open"

    agent.write_msg(control, agent.TEXT, "echo Grüße aus glass-vm".encode())
    screen.settle()
    share = changed_share(terminal, screen.picture("4-typed.png", size))
    assert share > 0.0002, "typed text did not appear"

    # A program plays a 440 Hz square wave. The same tone has to arrive here.
    sound = socket.create_connection(("127.0.0.1", agent.AUDIO_PORT), timeout=60)
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    tone = "import sys;h=b'\\0\\x20'*2;l=b'\\0\\xe0'*2;sys.stdout.buffer.write((h*55+l*54)*440*20)"
    agent.write_msg(control, agent.TEXT, f'python3 -c "{tone}" | pacat --raw --rate=48000'.encode())
    time.sleep(8)
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    pcm = b""
    while len(pcm) < 48000 * 4 * 3:
        kind, payload = agent.read_msg(sound)
        if kind in (agent.MIC_ON, agent.MIC_OFF):
            continue
        assert kind == agent.AUDIO, kind
        pcm += payload
    sound.close()
    left = np.frombuffer(pcm, "<i2")[::2][48000:].astype(float)
    spectrum = np.abs(np.fft.rfft(left * np.hanning(len(left))))
    pitch = spectrum.argmax() * 48000 / len(left)
    print(f"sound: {len(pcm)} bytes, peak {np.abs(left).max():.0f}, {pitch:.1f} Hz")
    assert abs(pitch - 440.4) < 3 and np.abs(left).max() > 4000, "the sound did not arrive correctly"

    # The microphone: a program records, the "phone" hears it ask and sends a 1 kHz tone.
    mic = socket.create_connection(("127.0.0.1", agent.AUDIO_PORT), timeout=60)
    mic_events = []

    def mic_phone():
        sending = threading.Event()

        def tone():
            t = np.arange(960)
            chunk = (np.sin(2 * np.pi * 1000 * t / 48000) * 8000).astype("<i2").tobytes()  # 20 ms
            while True:
                sending.wait()
                agent.write_msg(mic, agent.MIC, chunk)
                time.sleep(0.02)

        threading.Thread(target=tone, daemon=True).start()
        try:
            while True:
                kind, _ = agent.read_msg(mic)
                if kind in (agent.MIC_ON, agent.MIC_OFF):
                    mic_events.append(kind)
                    (sending.set if kind == agent.MIC_ON else sending.clear)()
        except (OSError, ConnectionError):
            pass

    threading.Thread(target=mic_phone, daemon=True).start()
    agent.write_msg(control, agent.TEXT, ("parec --device=microphone --raw --format=s16le --rate=48000 --channels=1"
                                          " | head -c 192000 > /home/glass/Android/mic.raw").encode())
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    recorded = pathlib.Path(phone_folder.name, "mic.raw")
    deadline = time.time() + 60
    while time.time() < deadline and not (recorded.exists() and recorded.stat().st_size >= 192000):
        time.sleep(1)
    deadline = time.time() + 20
    while time.time() < deadline and mic_events[-1:] != [agent.MIC_OFF]:
        time.sleep(0.5)
    mic.close()
    heard = np.frombuffer(recorded.read_bytes() if recorded.exists() else b"", "<i2")[48000:].astype(float)
    assert len(heard) > 24000, f"the microphone recorded {len(heard)} samples, events {mic_events}"
    spectrum = np.abs(np.fft.rfft(heard * np.hanning(len(heard))))
    pitch = spectrum.argmax() * 48000 / len(heard)
    print(f"microphone: events {mic_events}, peak {np.abs(heard).max():.0f}, {pitch:.1f} Hz")
    assert abs(pitch - 1000) < 5 and np.abs(heard).max() > 4000, "the microphone sound did not arrive"
    assert mic_events[:3] == [agent.MIC_OFF, agent.MIC_ON, agent.MIC_OFF], f"wrong microphone events {mic_events}"

    # The shared folder: Linux copies the phone's file, and the copy arrives on the "phone".
    agent.write_msg(control, agent.TEXT, "cp /home/glass/Android/vom-telefon.txt /home/glass/Android/von-linux.txt".encode())
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    copy = pathlib.Path(phone_folder.name, "von-linux.txt")
    deadline = time.time() + 60
    while time.time() < deadline and not (copy.exists() and copy.stat().st_size):
        time.sleep(1)
    assert copy.exists() and copy.read_text() == "Grüße vom Telefon\n", \
        f"the shared folder did not work, the phone folder has {sorted(p.name for p in pathlib.Path(phone_folder.name).iterdir())}"
    print("shared folder: the copy arrived")

    # The clipboard, both ways. The phone's text is pasted into a file in the shared folder.
    agent.write_msg(control, agent.CLIPBOARD, "Zwischenablage vom Telefon".encode())
    time.sleep(2)
    agent.write_msg(control, agent.TEXT, "wl-paste > /home/glass/Android/clip.txt; printf 'aus Linux' | wl-copy".encode())
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    clip = pathlib.Path(phone_folder.name, "clip.txt")
    deadline = time.time() + 60
    while time.time() < deadline and not (clips and clip.exists() and clip.stat().st_size):
        time.sleep(1)
    assert clip.exists() and clip.read_text().strip() == "Zwischenablage vom Telefon", "the phone's clipboard did not arrive in Linux"
    assert (agent.GUEST_CLIPBOARD, "aus Linux".encode()) in clips, f"Linux's clipboard did not arrive, got {clips}"
    print("clipboard: both ways")

    # A controller: button A held and the left stick pushed left, then Linux reads its pad.
    agent.write_msg(control, agent.GAMEPAD, bytes([0]) + struct.pack(">HHiHHi", agent.EV_KEY, 0x130, 1, agent.EV_ABS, 0, -32767))
    time.sleep(2)
    probe = ("import evdev; d=[x for x in map(evdev.InputDevice, evdev.list_devices()) if x.name=='Microsoft X-Box 360 pad'][0];"
             " print(d.info.vendor, d.info.product, d.absinfo(0).value, d.active_keys())")
    agent.write_msg(control, agent.TEXT, f'python3 -c "{probe}" > /home/glass/Android/pad.txt'.encode())
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    pad_file = pathlib.Path(phone_folder.name, "pad.txt")
    deadline = time.time() + 60
    while time.time() < deadline and not (pad_file.exists() and pad_file.stat().st_size):
        time.sleep(1)
    pad_text = pad_file.read_text().strip() if pad_file.exists() else "nothing"
    assert pad_text == "1118 654 -32767 [304]", f"the controller did not arrive as expected: {pad_text}"
    print("controller:", pad_text)

    # The screenshot button saves into the shared folder.
    agent.write_msg(control, agent.TEXT, "glassvm-screenshot 0".encode())
    send((agent.EV_KEY, 28, 1), (agent.EV_KEY, 28, 0))
    shots = pathlib.Path(phone_folder.name, "Screenshots")
    deadline = time.time() + 60
    while time.time() < deadline and not any(p.stat().st_size for p in shots.glob("Screenshot *.png")):
        time.sleep(1)
    time.sleep(2)  # grim may still be writing
    found = sorted(shots.glob("Screenshot *.png"))
    assert found, "the screenshot did not arrive in the shared folder"
    with Image.open(found[0]) as shot:
        assert shot.size == size, f"the screenshot is {shot.size}, not {size}"
    print("screenshot:", found[0].name, "arrived")

    agent.write_msg(control, agent.SHUTDOWN)
    qemu.wait(timeout=240)
    print("clean shutdown after", screen.last, "frames")
finally:
    if qemu.poll() is None:
        qemu.kill()
    RAM_FILE.unlink()
