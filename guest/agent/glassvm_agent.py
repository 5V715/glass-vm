#!/usr/bin/env python3
"""Glass VM guest agent: streams the desktop to the phone and injects its input.

Runs inside the labwc session. Wire format and message types are described in
docs/superpowers/specs/2026-12-16-glass-vm-design.md.
"""
import json
import os
import socket
import struct
import subprocess
import sys
import threading
import time

CONTROL_PORT = 7000
VIDEO_PORT = 7001
MAX_MESSAGE = 8 * 1024 * 1024
HOST_CID = 2

INPUT, TEXT, SHUTDOWN, START = 1, 2, 3, 4
HELLO, CONFIG, FRAME, ERROR = 16, 17, 18, 19

EV_SYN, EV_KEY, EV_REL = 0, 1, 2
BTN_MOUSE_FIRST, BTN_MOUSE_LAST = 0x110, 0x117
GPU_INFO = "/run/glassvm/gpu.json"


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


# ---------------------------------------------------------------- video


def avcc_to_annexb(data, length_size):
    out = bytearray()
    pos = 0
    while pos + length_size <= len(data):
        size = int.from_bytes(data[pos:pos + length_size], "big")
        pos += length_size
        if pos + size > len(data):
            raise ValueError("NAL unit runs past the end of the packet")
        out += b"\x00\x00\x00\x01" + data[pos:pos + size]
        pos += size
    return bytes(out)


class FlvDemuxer:
    """Splits an FLV/H.264 byte stream into CONFIG and FRAME payloads.

    FLV is used because each tag states its size, so a frame can be forwarded the
    moment it is complete. Raw H.264 would need the start of the next frame.
    """

    def __init__(self):
        self.buffer = bytearray()
        self.header_done = False
        self.length_size = 4

    def feed(self, data):
        self.buffer += data
        messages = []
        if not self.header_done:
            if len(self.buffer) < 13:
                return messages
            if self.buffer[:3] != b"FLV":
                raise ValueError("encoder output is not FLV")
            del self.buffer[:13]
            self.header_done = True
        while len(self.buffer) >= 11:
            size = int.from_bytes(self.buffer[1:4], "big")
            total = 11 + size + 4
            if len(self.buffer) < total:
                break
            timestamp = int.from_bytes(self.buffer[4:7], "big") | self.buffer[7] << 24
            kind, body = self.buffer[0] & 0x1F, bytes(self.buffer[11:11 + size])
            del self.buffer[:total]
            if kind == 9:
                message = self._video(body, timestamp)
                if message:
                    messages.append(message)
        return messages

    def _video(self, body, timestamp):
        if len(body) < 5 or body[0] & 0x0F != 7:
            raise ValueError("encoder output is not H.264")
        key = body[0] >> 4 == 1
        payload = body[5:]
        if body[1] == 0:
            return CONFIG, self._config(payload)
        if body[1] == 1:
            frame = avcc_to_annexb(payload, self.length_size)
            return FRAME, struct.pack(">BQ", key, timestamp * 1000) + frame
        return None

    def _config(self, record):
        self.length_size = (record[4] & 3) + 1
        out, pos = bytearray(), 5
        for mask in (0x1F, 0xFF):  # SPS list, then PPS list
            count = record[pos] & mask
            pos += 1
            for _ in range(count):
                size = int.from_bytes(record[pos:pos + 2], "big")
                out += b"\x00\x00\x00\x01" + record[pos + 2:pos + 2 + size]
                pos += 2 + size
        return bytes(out)


def set_output_mode(width, height, fps):
    outputs = json.loads(subprocess.check_output(["wlr-randr", "--json"], timeout=10))
    name = outputs[0]["name"]
    subprocess.run(
        ["wlr-randr", "--output", name, "--custom-mode", f"{width}x{height}@{fps}"],
        check=True, timeout=10)


def encoder_command(pipe_fd):
    # wf-recorder sends frames only when the screen changes, so an idle desktop costs little.
    params = ["preset=ultrafast", "tune=zerolatency", "crf=21", "g=600",
              "maxrate=40M", "bufsize=4M", "colorspace=smpte170m"]
    command = ["wf-recorder", "-y", "-m", "flv", "-c", "libx264", "-x", "yuv420p", "-b", "0",
               "-f", f"pipe:{pipe_fd}"]
    for param in params:
        command += ["-p", param]
    return command


def start_encoder(width, height, fps):
    set_output_mode(width, height, fps)
    read_fd, write_fd = os.pipe()
    try:
        process = subprocess.Popen(encoder_command(write_fd), pass_fds=[write_fd],
                                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
    except OSError:
        os.close(read_fd)
        raise
    finally:
        os.close(write_fd)
    return process, read_fd


def valid_mode(width, height, fps):
    return (320 <= width <= 3840 and 240 <= height <= 2160 and width % 2 == 0
            and height % 2 == 0 and 24 <= fps <= 120)


class VideoServer:
    """Streams to one client. A new client replaces the old one (glasses replugged)."""

    def __init__(self, start=start_encoder, nudge=lambda: None):
        self.start = start
        self.nudge = nudge
        self.lock = threading.Lock()
        self.current = None  # (socket, process)

    def _replace(self, sock, process):
        with self.lock:
            old, self.current = self.current, (sock, process)
        if old:
            self._stop(*old)

    @staticmethod
    def _stop(sock, process):
        process.kill()
        process.wait()
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    def serve(self, sock):
        sock.settimeout(10)
        kind, payload = read_msg(sock)
        if kind != START or len(payload) != 6:
            raise ConnectionError("expected START")
        width, height, fps = struct.unpack(">HHH", payload)
        if not valid_mode(width, height, fps):
            write_msg(sock, ERROR, f"unsupported mode {width}x{height}@{fps}".encode())
            return
        try:
            process, read_fd = self.start(width, height, fps)
        except (OSError, subprocess.SubprocessError, ValueError, LookupError) as error:
            write_msg(sock, ERROR, f"cannot start the encoder: {error}".encode())
            return
        self._replace(sock, process)
        first_frame = threading.Event()
        threading.Thread(target=self._nudge_until, args=(first_frame, process), daemon=True).start()
        try:
            demuxer = FlvDemuxer()
            while data := os.read(read_fd, 1 << 20):
                for message_kind, message in demuxer.feed(data):
                    write_msg(sock, message_kind, message)
                    if message_kind == FRAME:
                        first_frame.set()
            write_msg(sock, ERROR, b"the encoder stopped")
        finally:
            os.close(read_fd)
            with self.lock:
                if self.current and self.current[1] is process:
                    self.current = None
            self._stop(sock, process)

    def _nudge_until(self, first_frame, process):
        # An idle screen produces no frames, so wiggle the pointer until one arrives.
        while not first_frame.wait(0.5) and process.poll() is None:
            self.nudge()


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


def type_text(text):
    # wtype sends characters, not key codes, so it does not depend on the keyboard layout.
    subprocess.run(["wtype", "--", text], timeout=10, check=False)


def power_off():
    subprocess.run(["sudo", "-n", "systemctl", "poweroff"], timeout=10, check=False)


def parse_input(payload):
    if len(payload) % 8:
        raise ConnectionError("malformed INPUT message")
    return [event for event in struct.iter_unpack(">HHi", payload) if event[0] in (EV_KEY, EV_REL)]


class ControlSession:
    def __init__(self, device, type_text=type_text, power_off=power_off, info=None):
        self.device = device
        self.type_text = type_text
        self.power_off = power_off
        self.info = info or {}
        self.held = set()

    def serve(self, sock):
        write_msg(sock, HELLO, json.dumps(self.info).encode())
        try:
            while True:
                kind, payload = read_msg(sock)
                if kind == INPUT:
                    self._input(parse_input(payload))
                elif kind == TEXT:
                    self.type_text(payload.decode("utf-8", "replace").replace("\0", ""))
                elif kind == SHUTDOWN:
                    self.power_off()
        finally:
            # A key held while the phone disconnects would otherwise repeat forever.
            if self.held:
                self.device.emit([(EV_KEY, code, 0) for code in sorted(self.held)])
                self.held.clear()

    def _input(self, events):
        for kind, code, value in events:
            if kind == EV_KEY:
                (self.held.add if value else self.held.discard)(code)
        self.device.emit(events)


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


def main():
    with open("/proc/cmdline") as file:
        tcp = "glassvm.listen=tcp" in file.read().split()
    device = UInput()
    info = {"version": 1, **load_info()}

    def nudge():
        device.emit([(EV_REL, 0, 1)])
        time.sleep(0.02)
        device.emit([(EV_REL, 0, -1)])

    video = VideoServer(nudge=nudge)
    threading.Thread(target=accept_loop, args=(listen(VIDEO_PORT, tcp), video.serve, tcp),
                     daemon=True).start()
    log(f"ready, renderer: {info.get('renderer')}")
    accept_loop(listen(CONTROL_PORT, tcp),
                lambda sock: ControlSession(device, info=info).serve(sock), tcp)


if __name__ == "__main__":
    main()
