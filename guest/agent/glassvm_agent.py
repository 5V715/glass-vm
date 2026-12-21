#!/usr/bin/env python3
"""Glass VM guest agent: injects the phone's input and controls the display.

Runs inside the labwc session. Wire format and message types are described in
docs/superpowers/specs/2026-12-16-glass-vm-design.md.
"""
import base64
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time

CONTROL_PORT, AUDIO_PORT = 7000, 7001
MAX_MESSAGE = 8 * 1024 * 1024
HOST_CID = 2

INPUT, TEXT, SHUTDOWN, START, STOP, CLIPBOARD, GAMEPAD, MIC = 1, 2, 3, 4, 5, 6, 7, 8
HELLO, ERROR, AUDIO = 16, 17, 18
GUEST_CLIPBOARD = 21  # 19 and 20 are the shared folder's, see glassvm_files.py
MIC_ON, MIC_OFF = 22, 23  # a program in Linux started or stopped listening

EV_SYN, EV_KEY, EV_REL, EV_ABS = 0, 1, 2, 3
BTN_MOUSE_FIRST, BTN_MOUSE_LAST = 0x110, 0x117
GPU_INFO = "/run/glassvm/gpu.json"
DESKTOP_OK = "/run/glassvm/desktop-ok"  # tells glassvm-session that the renderer works


def log(message):
    print(f"glassvm-agent: {message}", file=sys.stderr, flush=True)


# ---------------------------------------------------------------- wire format


def recv_exact(sock, count):
    data = bytearray()
    while len(data) < count:
        chunk = sock.recv(count - len(data))
        if not chunk:
            raise ConnectionError("peer closed the connection")
        data += chunk
    return bytes(data)


def read_msg(sock):
    kind, length = struct.unpack(">BI", recv_exact(sock, 5))
    if length > MAX_MESSAGE:
        raise ConnectionError(f"message of {length} bytes is too large")
    return kind, recv_exact(sock, length)


def write_msg(sock, kind, payload=b""):
    sock.sendall(struct.pack(">BI", kind, len(payload)) + payload)


# ---------------------------------------------------------------- display


def set_output_mode(width, height, fps):
    outputs = json.loads(subprocess.check_output(["wlr-randr", "--json"], timeout=10))
    subprocess.run(
        ["wlr-randr", "--output", outputs[0]["name"], "--custom-mode", f"{width}x{height}@{fps}"],
        check=True, timeout=10)


def start_presenter(address, size):
    return subprocess.Popen(
        ["sudo", "-n", "--preserve-env=WAYLAND_DISPLAY,XDG_RUNTIME_DIR",
         "/usr/local/bin/glassvm-present", address, size],
        stdin=subprocess.DEVNULL)


def valid_mode(width, height, fps):
    return (320 <= width <= 3840 and 240 <= height <= 2160 and width % 2 == 0
            and height % 2 == 0 and 24 <= fps <= 240)


class Display:
    """Runs the program that copies the desktop into the shared memory while glasses are connected."""

    def __init__(self, start_presenter, set_mode=set_output_mode):
        self.start_presenter = start_presenter
        self.set_mode = set_mode
        self.lock = threading.Lock()
        self.process = None

    def start(self, payload, on_error):
        if len(payload) != 6:
            raise ConnectionError("malformed START message")
        width, height, fps = struct.unpack(">HHH", payload)
        if not valid_mode(width, height, fps):
            on_error(f"unsupported display mode {width}x{height}@{fps}")
            return
        with self.lock:
            self._stop()
            try:
                self.set_mode(width, height, fps)
                process = self.process = self.start_presenter()
            except (OSError, subprocess.SubprocessError, ValueError, LookupError) as error:
                on_error(f"cannot start the display: {error}")
                return
        threading.Thread(target=self._watch, args=(process, on_error), daemon=True).start()

    def stop(self):
        with self.lock:
            self._stop()

    def _stop(self):
        process, self.process = self.process, None
        if process:
            process.terminate()
            try:
                process.wait(3)
            except subprocess.TimeoutExpired:
                process.kill()

    def _watch(self, process, on_error):
        code = process.wait()
        with self.lock:
            expected = self.process is not process
            if not expected:
                self.process = None
        if not expected:
            on_error(f"the display program ended with code {code}, see the log")


# ---------------------------------------------------------------- input


class UInput:
    def __init__(self):
        import evdev
        from evdev import ecodes
        keys = [code for code in range(1, 249)]
        self.keyboard = evdev.UInput({ecodes.EV_KEY: keys}, name="Glass VM keyboard")
        self.mouse = evdev.UInput({
            ecodes.EV_KEY: list(range(BTN_MOUSE_FIRST, BTN_MOUSE_LAST + 1)),
            ecodes.EV_REL: [ecodes.REL_X, ecodes.REL_Y, ecodes.REL_WHEEL, ecodes.REL_HWHEEL,
                            ecodes.REL_WHEEL_HI_RES, ecodes.REL_HWHEEL_HI_RES],
        }, name="Glass VM mouse")
        self.lock = threading.Lock()

    def emit(self, events):
        with self.lock:
            touched = set()
            for kind, code, value in events:
                is_mouse = kind == EV_REL or BTN_MOUSE_FIRST <= code <= BTN_MOUSE_LAST
                device = self.mouse if is_mouse else self.keyboard
                device.write(kind, code, value)
                touched.add(device)
            for device in touched:
                device.syn()


# What the xpad driver reports for an Xbox 360 pad. Games and browsers know this one.
PAD_BUTTONS = (0x130, 0x131, 0x133, 0x134, 0x136, 0x137, 0x13a, 0x13b, 0x13c, 0x13d, 0x13e)
PAD_STICKS = (0x00, 0x01, 0x03, 0x04)  # left x, y, right x, y
PAD_TRIGGERS = (0x02, 0x05)
PAD_HAT = (0x10, 0x11)
MAX_PADS = 4


def make_pad(number):
    import evdev
    from evdev import AbsInfo, ecodes
    stick = AbsInfo(0, -32768, 32767, 16, 128, 0)
    trigger = AbsInfo(0, 0, 255, 0, 0, 0)
    hat = AbsInfo(0, -1, 1, 0, 0, 0)
    return evdev.UInput({
        ecodes.EV_KEY: list(PAD_BUTTONS),
        ecodes.EV_ABS: [(code, stick) for code in PAD_STICKS] + [(code, trigger) for code in PAD_TRIGGERS]
                       + [(code, hat) for code in PAD_HAT],
    }, name="Microsoft X-Box 360 pad" + (f" {number + 1}" if number else ""),
        vendor=0x045e, product=0x028e, version=0x110, bustype=ecodes.BUS_USB)


def parse_gamepad(payload):
    if not payload or (len(payload) - 1) % 8 or payload[0] >= MAX_PADS:
        raise ConnectionError("malformed GAMEPAD message")
    return payload[0], [event for event in struct.iter_unpack(">HHi", payload[1:])
                        if (event[0] == EV_KEY and event[1] in PAD_BUTTONS)
                        or (event[0] == EV_ABS and event[1] in PAD_STICKS + PAD_TRIGGERS + PAD_HAT)]


class Gamepads:
    """The phone's controllers. A pad appears in Linux when its controller is first used."""

    def __init__(self, make=make_pad):
        self.make = make
        self.pads = {}
        self.held = {}  # pad: {(type, code): value} that is not at rest
        self.lock = threading.Lock()

    def emit(self, number, events):
        with self.lock:
            if number not in self.pads:
                self.pads[number] = self.make(number)
                log(f"controller {number + 1} connected")
            pad, held = self.pads[number], self.held.setdefault(number, {})
            for kind, code, value in events:
                pad.write(kind, code, value)
                if value:
                    held[(kind, code)] = value
                else:
                    held.pop((kind, code), None)
            pad.syn()

    def release(self):
        """A button held while the phone disconnects would otherwise stay down."""
        with self.lock:
            for number, held in self.held.items():
                if held:
                    for kind, code in held:
                        self.pads[number].write(kind, code, 0)
                    self.pads[number].syn()
                    held.clear()


def type_text(text):
    # wtype sends characters, not key codes, so it does not depend on the keyboard layout.
    subprocess.run(["wtype", "--", text], timeout=10, check=False)


# ---------------------------------------------------------------- clipboard

CLIPBOARD_LIMIT = 1024 * 1024
TEXT_TYPE = "text/plain;charset=utf-8"


def watch_clipboard(on_text):
    """Calls on_text with every text that is copied in Linux, until wl-paste ends."""
    # The command runs once per change; base64 keeps each text on one line.
    watcher = subprocess.Popen(["wl-paste", "--type", "text", "--watch", "sh", "-c", "base64 -w0; echo"],
                               stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)
    with watcher:
        for line in watcher.stdout:
            try:
                on_text(base64.b64decode(line.strip()).decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                pass  # not text after all


def copy_to_clipboard(text):
    # wl-copy stays in the background and offers the text until something else is copied.
    subprocess.run(["wl-copy", "--type", TEXT_TYPE], input=text.encode(), timeout=10, check=False)


class Clipboard:
    """Keeps the clipboards of Linux and the phone the same, for text.

    Both sides report every change, also the ones that came from the other side. Remembering the
    last text stops it from going back and forth forever.
    """

    def __init__(self, copy=copy_to_clipboard):
        self.copy = copy
        self.lock = threading.Lock()
        self.last = None
        self.phone = None  # sends a text to the phone

    def connect(self, send):
        with self.lock:
            self.phone = send

    def disconnect(self, send):
        with self.lock:
            if self.phone == send:
                self.phone = None

    def from_phone(self, text):
        with self.lock:
            if text == self.last:
                return
            self.last = text
        self.copy(text)

    def from_linux(self, text):
        if not text or len(text.encode()) > CLIPBOARD_LIMIT:
            return
        with self.lock:
            if text == self.last:
                return
            self.last = text
            send = self.phone
        if send:
            send(text)

    def watch(self, watcher=watch_clipboard):
        def run():
            while True:
                try:
                    watcher(self.from_linux)
                except OSError as error:
                    log(f"clipboard: {error}")
                time.sleep(2)  # wl-paste ends when the desktop restarts

        threading.Thread(target=run, daemon=True).start()


def power_off():
    subprocess.run(["sudo", "-n", "systemctl", "poweroff"], timeout=10, check=False)


def parse_input(payload):
    if len(payload) % 8:
        raise ConnectionError("malformed INPUT message")
    return [event for event in struct.iter_unpack(">HHi", payload) if event[0] in (EV_KEY, EV_REL)]


class ControlSession:
    def __init__(self, device, display, type_text=type_text, power_off=power_off, info=None, clipboard=None,
                 gamepads=None):
        self.clipboard = clipboard
        self.gamepads = gamepads
        self.device = device
        self.display = display
        self.type_text = type_text
        self.power_off = power_off
        self.info = info or {}
        self.held = set()

    def serve(self, sock):
        write_lock = threading.Lock()

        def report(message):
            log(message)
            try:
                with write_lock:
                    write_msg(sock, ERROR, message.encode())
            except OSError:
                pass  # the phone is gone

        def send_clipboard(text):
            try:
                with write_lock:
                    write_msg(sock, GUEST_CLIPBOARD, text.encode())
            except OSError:
                pass  # the phone is gone

        with write_lock:
            write_msg(sock, HELLO, json.dumps(self.info).encode())
        if self.clipboard:
            self.clipboard.connect(send_clipboard)
        try:
            while True:
                kind, payload = read_msg(sock)
                if kind == INPUT:
                    self._input(parse_input(payload))
                elif kind == TEXT:
                    self.type_text(payload.decode("utf-8", "replace").replace("\0", ""))
                elif kind == START:
                    self.display.start(payload, report)
                elif kind == STOP:
                    self.display.stop()
                elif kind == SHUTDOWN:
                    self.power_off()
                elif kind == GAMEPAD and self.gamepads:
                    self.gamepads.emit(*parse_gamepad(payload))
                elif kind == CLIPBOARD and self.clipboard:
                    self.clipboard.from_phone(payload.decode("utf-8", "replace"))
        finally:
            if self.gamepads:
                self.gamepads.release()
            if self.clipboard:
                self.clipboard.disconnect(send_clipboard)
            # A key held while the phone disconnects would otherwise repeat forever.
            if self.held:
                self.device.emit([(EV_KEY, code, 0) for code in sorted(self.held)])
                self.held.clear()

    def _input(self, events):
        for kind, code, value in events:
            if kind == EV_KEY:
                (self.held.add if value else self.held.discard)(code)
        self.device.emit(events)


# ---------------------------------------------------------------- sound

AUDIO_CHUNK = 48000 // 50 * 4  # 20 ms of 16-bit stereo
SILENT_CHUNKS = 100  # after 2 s of silence nothing is sent, so the phone's audio hardware can sleep


def start_recorder():
    return subprocess.Popen(
        ["parec", "--device=phone.monitor", "--raw", "--format=s16le", "--rate=48000", "--channels=2",
         "--latency-msec=20", "--client-name=Glass VM"],
        stdin=subprocess.DEVNULL, stdout=subprocess.PIPE)


def start_mic_player():
    return subprocess.Popen(
        ["pacat", "--playback", "--device=mic_in", "--raw", "--format=s16le", "--rate=48000", "--channels=1",
         "--latency-msec=40", "--client-name=Glass VM microphone"],
        stdin=subprocess.PIPE, stdout=subprocess.DEVNULL)


def mic_listeners():
    """How many programs record from the phone's microphone."""
    def short(kind):
        result = subprocess.run(["pactl", "list", "short", kind], capture_output=True, text=True, timeout=10)
        return [line.split("\t") for line in result.stdout.splitlines()]

    ids = {row[0] for row in short("sources") if len(row) > 1 and row[1] == "microphone"}
    return sum(1 for row in short("source-outputs") if len(row) > 1 and row[1] in ids)


class MicWatch:
    """Tells on_change(True/False) whether a program listens. The phone only records while one does."""

    def __init__(self, on_change, listeners=mic_listeners):
        self.on_change = on_change
        self.listeners = listeners
        self.listening = None
        self.events = None

    def start(self):
        self.check()
        self.events = subprocess.Popen(["pactl", "subscribe"], stdin=subprocess.DEVNULL,
                                       stdout=subprocess.PIPE, text=True)
        threading.Thread(target=self.follow, args=(self.events,), daemon=True).start()
        return self

    def follow(self, events):
        for line in events.stdout:
            if "source-output" in line:
                self.check()

    def check(self):
        try:
            listening = self.listeners() > 0
        except (OSError, subprocess.SubprocessError):
            return
        if listening != self.listening:
            self.listening = listening
            self.on_change(listening)

    def close(self):
        if self.events:
            self.events.kill()
            self.events.wait()


def stream_audio(sock, start_recorder=start_recorder, start_mic_player=start_mic_player, mic_watch=MicWatch):
    """Sends everything Linux plays, and plays the phone's microphone, until the phone disconnects."""
    lock = threading.Lock()

    def send(kind, payload=b""):
        with lock:
            write_msg(sock, kind, payload)

    def tell_phone(listening):
        try:
            send(MIC_ON if listening else MIC_OFF)
        except OSError:
            pass  # the phone is gone; the main loop notices

    def receive():
        player = None
        try:
            while True:
                kind, payload = read_msg(sock)
                if kind != MIC or not payload:
                    continue
                if player is None or player.poll() is not None:
                    player = start_mic_player()
                player.stdin.write(payload)
                player.stdin.flush()
        except (OSError, ValueError):
            pass
        finally:
            if player:
                player.kill()
                player.wait()
            recorder.kill()  # the phone is gone, so the loop below ends too

    recorder = start_recorder()
    watch = mic_watch(tell_phone).start()
    threading.Thread(target=receive, daemon=True).start()
    try:
        silence = bytes(AUDIO_CHUNK)
        silent = SILENT_CHUNKS - 1  # quiet from the start
        while True:
            chunk = recorder.stdout.read(AUDIO_CHUNK)
            if len(chunk) < AUDIO_CHUNK:
                raise ConnectionError("the sound recorder ended")
            silent = silent + 1 if chunk == silence else 0
            if silent < SILENT_CHUNKS:
                send(AUDIO, chunk)
            elif silent % SILENT_CHUNKS == 0:
                send(AUDIO)  # repeated, to notice when the phone is gone
    finally:
        watch.close()
        try:
            sock.shutdown(socket.SHUT_RDWR)  # wakes the receiving thread, and the phone sees the end
        except OSError:
            pass
        recorder.kill()
        recorder.stdout.close()
        recorder.wait()


# ---------------------------------------------------------------- GPU report


def classify_renderer(renderer):
    """True only for a renderer that is known to reach the phone's GPU."""
    name = renderer.lower()
    if any(word in name for word in ("llvmpipe", "softpipe", "swiftshader", "lavapipe", "swrast")):
        return False
    return "virgl" in name or "zink" in name


def load_info():
    try:
        with open(GPU_INFO) as file:
            return json.load(file)
    except (OSError, ValueError):
        return {"renderer": "unknown", "accelerated": False}


# ---------------------------------------------------------------- main


def listen(port, tcp):
    if tcp:  # only for the QEMU test, switched on by a kernel parameter
        server = socket.create_server(("0.0.0.0", port))
    else:
        server = socket.socket(socket.AF_VSOCK, socket.SOCK_STREAM)
        server.bind((socket.VMADDR_CID_ANY, port))
        server.listen()
    return server


def accept_loop(server, handler, tcp):
    while True:
        client, address = server.accept()
        if not tcp and address[0] != HOST_CID:
            client.close()
            continue
        threading.Thread(target=run_client, args=(client, handler), daemon=True).start()


def run_client(client, handler):
    try:
        with client:
            handler(client)
    except (OSError, ValueError, LookupError, struct.error) as error:
        log(f"connection ended: {error}")


def boot_params():
    with open("/proc/cmdline") as file:
        words = file.read().split()
    return dict(word[8:].split("=", 1) for word in words if word.startswith("glassvm.") and "=" in word)


def main():
    params = boot_params()
    tcp = params.get("listen") == "tcp"
    device = UInput()
    display = Display(lambda: start_presenter(params["fb"], params["fbsize"]))
    info = {"version": 1, **load_info()}
    log(f"ready, renderer: {info.get('renderer')}")
    server = listen(CONTROL_PORT, tcp)
    audio = listen(AUDIO_PORT, tcp)
    threading.Thread(target=accept_loop, args=(audio, stream_audio, tcp), daemon=True).start()
    open(DESKTOP_OK, "w").close()
    clipboard = Clipboard()
    clipboard.watch()
    gamepads = Gamepads()
    accept_loop(server,
                lambda sock: ControlSession(device, display, info=info, clipboard=clipboard, gamepads=gamepads).serve(sock), tcp)


if __name__ == "__main__":
    main()
