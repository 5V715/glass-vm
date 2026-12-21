import json
import os
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest

import glassvm_agent as agent

START_1080P = struct.pack(">HHH", 1920, 1080, 60)


class FakeDevice:
    def __init__(self):
        self.events = []

    def emit(self, events):
        self.events += events


def wait_until(condition, timeout=5):
    end = time.time() + timeout
    while not condition() and time.time() < end:
        time.sleep(0.01)
    return condition()


class WireTest(unittest.TestCase):
    def test_round_trip_and_size_limit(self):
        a, b = socket.socketpair()
        with a, b:
            agent.write_msg(a, agent.TEXT, "Grüße".encode())
            self.assertEqual((agent.TEXT, "Grüße".encode()), agent.read_msg(b))
            a.sendall(struct.pack(">BI", 1, agent.MAX_MESSAGE + 1))
            with self.assertRaises(ConnectionError):
                agent.read_msg(b)


class DisplayTest(unittest.TestCase):
    def setUp(self):
        self.processes, self.modes, self.errors = [], [], []
        self.display = agent.Display(self.spawn, lambda *mode: self.modes.append(mode))
        self.addCleanup(self.display.stop)

    def spawn(self, command=("sleep", "60")):
        self.processes.append(subprocess.Popen(command))
        return self.processes[-1]

    def test_replugging_replaces_the_presenter_without_an_error(self):
        self.display.start(START_1080P, self.errors.append)
        self.display.start(struct.pack(">HHH", 1280, 720, 60), self.errors.append)
        self.assertIsNotNone(self.processes[0].poll())
        self.assertIsNone(self.processes[1].poll())
        self.display.stop()
        self.assertIsNotNone(self.processes[1].poll())
        self.assertEqual([(1920, 1080, 60), (1280, 720, 60)], self.modes)
        time.sleep(0.1)
        self.assertEqual([], self.errors)

    def test_crash_bad_mode_and_failed_start_are_reported(self):
        self.display.start_presenter = lambda: self.spawn(("false",))
        self.display.start(START_1080P, self.errors.append)
        self.assertTrue(wait_until(lambda: self.errors))
        self.assertIn("ended with code 1", self.errors.pop())
        self.display.start(struct.pack(">HHH", 1921, 1080, 60), self.errors.append)
        self.assertIn("unsupported", self.errors.pop())
        self.display.start_presenter = lambda: subprocess.Popen(["/nonexistent"])
        self.display.start(START_1080P, self.errors.append)
        self.assertIn("cannot start", self.errors.pop())


class QuietMic:
    def __init__(self, on_change):
        pass

    def start(self):
        return self

    def close(self):
        pass


class FakePad:
    def __init__(self):
        self.written = []

    def write(self, kind, code, value):
        self.written.append((kind, code, value))

    def syn(self):
        self.written.append("syn")


class GamepadTest(unittest.TestCase):
    def test_pads_appear_when_used_and_are_released(self):
        made = {}
        gamepads = agent.Gamepads(lambda number: made.setdefault(number, FakePad()))
        display = agent.Display(lambda: subprocess.Popen(["false"]), lambda *mode: None)
        session = agent.ControlSession(FakeDevice(), display, info={}, gamepads=gamepads)
        ours, theirs = socket.socketpair()
        thread = threading.Thread(target=agent.run_client, args=(theirs, session.serve))
        thread.start()
        agent.read_msg(ours)
        # Button A down, left stick left, and a code a pad does not have, which is dropped.
        agent.write_msg(ours, agent.GAMEPAD, bytes([1]) + struct.pack(">HHiHHiHHi", 1, 0x130, 1, 3, 0, -32767, 1, 30, 1))
        self.assertTrue(wait_until(lambda: 1 in made and made[1].written))
        ours.close()
        thread.join(5)
        self.assertNotIn(0, made)
        self.assertEqual([(1, 0x130, 1), (3, 0, -32767), "syn", (1, 0x130, 0), (3, 0, 0), "syn"], made[1].written)

    def test_malformed(self):
        for payload in (b"", bytes([4]) + bytes(8), bytes([0]) + bytes(7)):
            with self.assertRaises(ConnectionError):
                agent.parse_gamepad(payload)


class ClipboardTest(unittest.TestCase):
    def test_both_ways_without_echo(self):
        copied, sent = [], []
        clipboard = agent.Clipboard(copied.append)
        clipboard.connect(sent.append)
        clipboard.from_phone("vom Telefon")
        clipboard.from_linux("vom Telefon")  # wl-paste reports what we just copied
        clipboard.from_linux("aus Linux")
        clipboard.from_phone("aus Linux")  # the phone reports it back
        clipboard.from_linux("")
        clipboard.from_linux("x" * (agent.CLIPBOARD_LIMIT + 1))
        self.assertEqual((["vom Telefon"], ["aus Linux"]), (copied, sent))

    def test_only_the_current_phone_is_told(self):
        old, new = [], []
        clipboard = agent.Clipboard(lambda text: None)
        clipboard.connect(old.append)
        clipboard.connect(new.append)
        clipboard.disconnect(old.append)
        clipboard.from_linux("a")
        clipboard.disconnect(new.append)
        clipboard.from_linux("b")
        self.assertEqual(([], ["a"]), (old, new))

    def test_session_passes_texts(self):
        copied = []
        clipboard = agent.Clipboard(copied.append)
        display = agent.Display(lambda: subprocess.Popen(["false"]), lambda *mode: None)
        session = agent.ControlSession(FakeDevice(), display, info={}, clipboard=clipboard)
        ours, theirs = socket.socketpair()
        thread = threading.Thread(target=agent.run_client, args=(theirs, session.serve))
        thread.start()
        agent.read_msg(ours)
        agent.write_msg(ours, agent.CLIPBOARD, "Grüße".encode())
        self.assertTrue(wait_until(lambda: copied == ["Grüße"]))
        clipboard.from_linux("zurück")
        self.assertEqual((agent.GUEST_CLIPBOARD, "zurück".encode()), agent.read_msg(ours))
        ours.close()
        thread.join(5)
        self.assertIsNone(clipboard.phone)


class ControlTest(unittest.TestCase):
    def test_messages_and_release_on_disconnect(self):
        device, typed, off = FakeDevice(), [], []
        display = agent.Display(lambda: subprocess.Popen(["false"]), lambda *mode: None)
        session = agent.ControlSession(device, display, typed.append, lambda: off.append(1), {"renderer": "x"})
        ours, theirs = socket.socketpair()
        thread = threading.Thread(target=agent.run_client, args=(theirs, session.serve))
        thread.start()
        kind, hello = agent.read_msg(ours)
        self.assertEqual((agent.HELLO, {"renderer": "x"}), (kind, json.loads(hello)))
        agent.write_msg(ours, agent.START, START_1080P)
        self.assertEqual(agent.ERROR, agent.read_msg(ours)[0])
        agent.write_msg(ours, agent.INPUT, struct.pack(">HHiHHi", 1, 29, 1, 2, 0, -5))
        agent.write_msg(ours, agent.TEXT, "ä€".encode())
        agent.write_msg(ours, agent.SHUTDOWN)
        ours.close()
        thread.join(5)
        self.assertEqual([(1, 29, 1), (2, 0, -5), (1, 29, 0)], device.events)
        self.assertEqual((["ä€"], [1]), (typed, off))

    def test_sound_is_sent_until_it_is_silent_for_long(self):
        chunk, tone = agent.AUDIO_CHUNK, b"\x01\x02" * (agent.AUDIO_CHUNK // 2)
        quiet = agent.SILENT_CHUNKS
        pcm = bytes(chunk) * 3 + tone + bytes(chunk) * (quiet + 5) + tone
        path = self.file(pcm)
        recorder = lambda: subprocess.Popen(["cat", path], stdout=subprocess.PIPE)
        ours, theirs = socket.socketpair()
        thread = threading.Thread(target=agent.run_client,
                                  args=(theirs, lambda s: agent.stream_audio(s, recorder, mic_watch=QuietMic)))
        thread.start()
        received = []
        with ours, self.assertRaises(ConnectionError):
            while True:
                received.append(agent.read_msg(ours))
        thread.join(5)
        self.assertEqual({agent.AUDIO}, {kind for kind, _ in received})
        payloads = [payload for _, payload in received]
        self.assertEqual([b"", tone] + [bytes(chunk)] * (quiet - 1) + [b"", tone], payloads)

    def test_microphone_plays_while_a_program_listens(self):
        listeners = [0]
        watches = []

        class Watch(agent.MicWatch):
            def __init__(self, on_change):
                super().__init__(on_change, lambda: listeners[0])
                watches.append(self)

            def start(self):
                self.check()
                return self

        played = self.file(b"")
        player = lambda: subprocess.Popen(["sh", "-c", f"cat > {played}"], stdin=subprocess.PIPE)
        recorder = lambda: subprocess.Popen(["sleep", "30"], stdout=subprocess.PIPE)
        ours, theirs = socket.socketpair()
        thread = threading.Thread(target=agent.run_client,
                                  args=(theirs, lambda s: agent.stream_audio(s, recorder, player, Watch)))
        thread.start()
        self.assertEqual(agent.MIC_OFF, agent.read_msg(ours)[0])
        listeners[0] = 1
        watches[0].check()
        self.assertEqual(agent.MIC_ON, agent.read_msg(ours)[0])
        agent.write_msg(ours, agent.MIC, b"\x01\x02" * 480)
        agent.write_msg(ours, agent.MIC, b"\x03\x04" * 480)
        self.assertTrue(wait_until(lambda: os.path.getsize(played) == 1920))
        listeners[0] = 0
        watches[0].check()
        self.assertEqual(agent.MIC_OFF, agent.read_msg(ours)[0])
        ours.close()
        thread.join(40)
        with open(played, "rb") as f:
            self.assertEqual(b"\x01\x02" * 480 + b"\x03\x04" * 480, f.read())

    def file(self, content):
        file = tempfile.NamedTemporaryFile(delete=False)
        self.addCleanup(os.unlink, file.name)
        with file:
            file.write(content)
        return file.name

    def test_renderer_classification(self):
        for name in ("virgl (Mali-G715)", "zink Vulkan 1.3(Virtio-GPU GFXStream (Mali-G715))"):
            self.assertTrue(agent.classify_renderer(name), name)
        for name in ("llvmpipe (LLVM 19)", "virgl (LLVMPIPE (LLVM 19))", "zink Vulkan 1.4(llvmpipe)", "unknown", ""):
            self.assertFalse(agent.classify_renderer(name), name)


if __name__ == "__main__":
    unittest.main()
